// 【模块职责】验证 L071 组队掉落归属防线：D-02 离场/断线分赃拦截、D-03 活跃集清理、跨队抢劫及并发防双花。
// 【上游入口与下游输出】独立 main 入口驱动 L071_PartyLootOwnershipGuard、PartyDungeonSync 与 MonsterLootDao。
// 【线程模型与不变量】所有 SQLite 压测运行于独立临时库；断言离场分赃 0%、跨队拦截 100%、并发拾取严格守恒。
// 【安全修改指南（供人类与轻量 AI 阅读）】仅使用合成测试数据与临时库，不修改生产表结构或存量回归用例。

package org.jfzr.redteam;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.jfzr.data.Database;
import org.jfzr.data.dao.MonsterLootDao;
import org.jfzr.party.PartyDungeonSync;
import org.jfzr.party.PartyModels.LootRule;
import org.jfzr.party.PartyModels.MemberSnapshot;
import org.jfzr.party.PartyModels.PartySnapshot;
import org.jfzr.protocol.NpcClassifier;
import org.jfzr.redteam.guards.L071_PartyLootOwnershipGuard;
import org.jfzr.redteam.guards.L071_PartyLootOwnershipGuard.ClaimVerification;
import org.jfzr.redteam.guards.L071_PartyLootOwnershipGuard.CleanupResult;
import org.jfzr.redteam.guards.L071_PartyLootOwnershipGuard.DropResolution;

public final class PartyRaidDungeonFuzzTest_PR1348 {
  private PartyRaidDungeonFuzzTest_PR1348() {}

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l071_party_loot_fuzz_");
    try {
      verifyD02DepartedAndDisconnectedExcluded();
      verifyD02LeaderMasterFallbackAndKillerGuard();
      verifyD02BaselineSyncIdempotencyAndCrossPartyKiller();
      verifyD03MemberRemovalCleansAllSetsAndAutoCompletes();
      verifyD03RandomTransitionInvariants();
      verifyCrossPartyAndCrossInstanceTripleGuardFuzz();
      verifyRealDaoCrossPartyStealBlocked(tempDir.resolve("cross_party.db"));
      verifyRealDaoConcurrentIdempotentDoubleSpend(tempDir.resolve("concurrent_claim.db"));
      System.out.println("PASS: PartyRaidDungeonFuzzTest all L071 security assertions passed");
    } finally {
      NpcClassifier.bindDatabase(null);
      deleteRecursively(tempDir);
    }
  }

  private static void verifyD02DepartedAndDisconnectedExcluded() {
    List<Integer> memberOrder = List.of(3001, 3002, 3003, 3004);
    Set<Integer> inDungeon = Set.of(3001, 3002, 3003);
    Set<Integer> disconnected = Set.of(3003);

    List<Integer> eligible =
        L071_PartyLootOwnershipGuard.filterEligibleInDungeonMembers(
            memberOrder, inDungeon, disconnected);
    check(eligible.equals(List.of(3001, 3002)), "eligible list must exclude returned 3004 and dc 3003");

    int cursor = 0;
    int departedOrDcHits = 0;
    Random rng = new Random(2026071L);
    for (int i = 0; i < 1000; i++) {
      DropResolution rr = L071_PartyLootOwnershipGuard.resolveEligibleDropOwner(
          LootRule.ROUND_ROBIN, memberOrder, inDungeon, disconnected, 3001, 3001, cursor, rng);
      check(rr.allowed(), "ROUND_ROBIN must allow legitimate killer");
      int expected = (i % 2 == 0) ? 3001 : 3002;
      check(rr.ownerCharId() == expected, "ROUND_ROBIN order mismatch at iter " + i);
      if (rr.ownerCharId() == 3003 || rr.ownerCharId() == 3004) {
        departedOrDcHits++;
      }
      cursor = rr.nextRoundRobinCursor();

      DropResolution rand = L071_PartyLootOwnershipGuard.resolveEligibleDropOwner(
          LootRule.RANDOM, memberOrder, inDungeon, disconnected, 3001, 3002, cursor, rng);
      check(rand.allowed(), "RANDOM must allow legitimate killer");
      if (rand.ownerCharId() == 3003 || rand.ownerCharId() == 3004) {
        departedOrDcHits++;
      }
      check(rand.ownerCharId() == 3001 || rand.ownerCharId() == 3002, "RANDOM owner must be eligible");
    }
    check(departedOrDcHits == 0, "departed/disconnected loot grant count must be 0");
    System.out.println("  [OK] D-02 ROUND_ROBIN/RANDOM 2000 drops: 0% granted to returned/dc members");
  }

  private static void verifyD02LeaderMasterFallbackAndKillerGuard() {
    List<Integer> memberOrder = List.of(3001, 3002, 3003, 3004);
    Set<Integer> inDungeon = Set.of(3002, 3003);
    Set<Integer> disconnected = Set.of(3003);

    DropResolution leaderFallback = L071_PartyLootOwnershipGuard.resolveEligibleDropOwner(
        LootRule.LEADER_MASTER, memberOrder, inDungeon, disconnected, 3001, 3002, 0, null);
    check(leaderFallback.allowed(), "LEADER_MASTER must succeed with fallback");
    check(leaderFallback.ownerCharId() == 3002, "LEADER_MASTER must fall back to in-dungeon killer");

    DropResolution departedKiller = L071_PartyLootOwnershipGuard.resolveEligibleDropOwner(
        LootRule.ROUND_ROBIN, memberOrder, inDungeon, disconnected, 3001, 3004, 0, null);
    check(!departedKiller.allowed(), "returned-to-town killer must be rejected");
    check("KILLER_NOT_ELIGIBLE".equals(departedKiller.rejectReason()), "unexpected reject reason");

    DropResolution dcKiller = L071_PartyLootOwnershipGuard.resolveEligibleDropOwner(
        LootRule.ROUND_ROBIN, memberOrder, inDungeon, disconnected, 3001, 3003, 0, null);
    check(!dcKiller.allowed(), "disconnected killer must be rejected");

    DropResolution ffa = L071_PartyLootOwnershipGuard.resolveEligibleDropOwner(
        LootRule.FREE_FOR_ALL, memberOrder, inDungeon, disconnected, 3001, 3002, 0, null);
    check(ffa.allowed() && ffa.freeForAll() && ffa.ownerCharId() == 0, "FREE_FOR_ALL contract");
    System.out.println("  [OK] D-02 LEADER_MASTER fallback, killer eligibility, and FREE_FOR_ALL passed");
  }

  private static void verifyD02BaselineSyncIdempotencyAndCrossPartyKiller() {
    PartyDungeonSync sync = new PartyDungeonSync();
    PartySnapshot party = makePartySnapshot(71, 3001, LootRule.ROUND_ROBIN, List.of(3001, 3002));
    PartyDungeonSync.RunSnapshot run = sync.beginRun(party, "St1", "S1", 1, 0);
    check(run != null, "beginRun must succeed");

    PartyDungeonSync.DropAssignment first = sync.assignDrop(71, "drop-1", "TestGem", 1, 3001);
    PartyDungeonSync.DropAssignment replay = sync.assignDrop(71, "drop-1", "TestGem", 1, 3002);
    check(first != null && replay != null, "assignDrop must return assignment");
    check(first.equals(replay), "duplicate dropId must be idempotent");

    PartyDungeonSync.DropAssignment outsider = sync.assignDrop(71, "drop-2", "TestGem", 1, 9999);
    check(outsider == null, "cross-party killer must be rejected by PartyDungeonSync");
    System.out.println("  [OK] Baseline PartyDungeonSync dropId idempotency & outsider killer rejected");
  }

  private static void verifyD03MemberRemovalCleansAllSetsAndAutoCompletes() {
    List<Integer> memberOrder = new ArrayList<>(List.of(4001, 4002));
    Set<Integer> inDungeon = new LinkedHashSet<>(List.of(4002));
    Map<Integer, Long> disconnected = new LinkedHashMap<>();
    disconnected.put(4002, 123_456L);

    CleanupResult result = L071_PartyLootOwnershipGuard.cleanupRemovedMemberState(
        memberOrder, inDungeon, disconnected, 4002);
    check(result.removedFromOrder(), "4002 must be removed from memberOrder");
    check(result.removedFromInDungeon(), "4002 must be removed from inDungeon");
    check(result.removedFromDisconnected(), "4002 must be removed from disconnected");
    check(result.shouldCompleteRun(), "run must auto-complete once inDungeon becomes empty");
    check(memberOrder.equals(List.of(4001)), "remaining town member stays in memberOrder");
    check(inDungeon.isEmpty(), "inDungeon must be empty");
    check(disconnected.isEmpty(), "disconnected must be empty");
    System.out.println("  [OK] D-03 member removal cleans all sets and signals run auto-completion");
  }

  private static void verifyD03RandomTransitionInvariants() {
    Random rng = new Random(7103L);
    for (int trial = 0; trial < 200; trial++) {
      List<Integer> order = new ArrayList<>(List.of(5001, 5002, 5003, 5004));
      Set<Integer> inDungeon = new LinkedHashSet<>(order);
      Map<Integer, Long> disconnected = new LinkedHashMap<>();
      runSingleD03FuzzTrial(rng, order, inDungeon, disconnected);
    }
    System.out.println("  [OK] D-03 200 random state-transition fuzz trials: 0 active-set leaks");
  }

  private static void runSingleD03FuzzTrial(
      Random rng, List<Integer> order, Set<Integer> inDungeon, Map<Integer, Long> disconnected) {
    for (int step = 0; step < 12 && !order.isEmpty(); step++) {
      int target = order.get(rng.nextInt(order.size()));
      int action = rng.nextInt(3);
      if (action == 0) {
        inDungeon.remove(target);
      } else if (action == 1) {
        disconnected.put(target, (long) step);
      } else {
        CleanupResult res = L071_PartyLootOwnershipGuard.cleanupRemovedMemberState(
            order, inDungeon, disconnected, target);
        check(!order.contains(target), "removed target leaked in memberOrder");
        check(!inDungeon.contains(target), "removed target leaked in inDungeon");
        check(!disconnected.containsKey(target), "removed target leaked in disconnected");
        check(res.shouldCompleteRun() == (order.isEmpty() || inDungeon.isEmpty()),
            "shouldCompleteRun mismatch");
      }
      Set<Integer> orderSet = new HashSet<>(order);
      check(orderSet.containsAll(inDungeon), "inDungeon must be subset of memberOrder");
      check(orderSet.containsAll(disconnected.keySet()), "disconnected must be subset of memberOrder");
    }
  }

  private static void verifyCrossPartyAndCrossInstanceTripleGuardFuzz() {
    String partyARunId = "run-party-A-uuid";
    String partyBRunId = "run-party-B-uuid";
    Set<Integer> partyAEligible = Set.of(1001, 1002);
    Set<Integer> partyAVisibleSerials = Set.of(MonsterLootDao.SERIAL_BASE + 1);
    int validSerial = MonsterLootDao.SERIAL_BASE + 1;
    int unseenSerial = MonsterLootDao.SERIAL_BASE + 99;

    Random rng = new Random(7199L);
    int attackTotal = 0;
    int attackRejected = 0;
    for (int i = 0; i < 500; i++) {
      attackTotal += 4;
      ClaimVerification crossParty = L071_PartyLootOwnershipGuard.verifyLootClaimOwnership(
          partyARunId, partyBRunId, 2001 + rng.nextInt(50), partyAEligible,
          partyAVisibleSerials, validSerial);
      if (!crossParty.allowed()) {
        attackRejected++;
      }
      ClaimVerification forgedRun = L071_PartyLootOwnershipGuard.verifyLootClaimOwnership(
          partyARunId, partyARunId, 2001 + rng.nextInt(50), partyAEligible,
          partyAVisibleSerials, validSerial);
      if (!forgedRun.allowed()) {
        attackRejected++;
      }
      ClaimVerification unseenDrop = L071_PartyLootOwnershipGuard.verifyLootClaimOwnership(
          partyARunId, partyARunId, 1001, partyAEligible, partyAVisibleSerials, unseenSerial);
      if (!unseenDrop.allowed()) {
        attackRejected++;
      }
      ClaimVerification departedMember = L071_PartyLootOwnershipGuard.verifyLootClaimOwnership(
          partyARunId, partyARunId, 1003, partyAEligible, partyAVisibleSerials, validSerial);
      if (!departedMember.allowed()) {
        attackRejected++;
      }
    }
    check(attackRejected == attackTotal, "cross-party/cross-instance rejection must be 100%");

    ClaimVerification legit = L071_PartyLootOwnershipGuard.verifyLootClaimOwnership(
        partyARunId, partyARunId, 1001, partyAEligible, partyAVisibleSerials, validSerial);
    check(legit.allowed(), "legitimate in-dungeon owner claim must pass");
    System.out.println("  [OK] Triple-layer guard fuzz: " + attackRejected + "/" + attackTotal
        + " attacks rejected (100%)");
  }

  private static void verifyRealDaoCrossPartyStealBlocked(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      seedLootSchema(db);
      exec(db,
          "INSERT INTO game_character VALUES(101, 1000)",
          "INSERT INTO game_character VALUES(202, 1000)");
      int dropSerial = seedGroundGoldDrop(db, 101L, "run-party-A", "S1", 1, 500L);

      MonsterLootDao dao = new MonsterLootDao(db, new Random(71));
      MonsterLootDao.Claim stealDiffRun = dao.claim(202L, "run-party-B", "S1", dropSerial);
      check(stealDiffRun.result() == 2, "cross-party different run claim must be rejected");

      MonsterLootDao.Claim stealForgedRun = dao.claim(202L, "run-party-A", "S1", dropSerial);
      check(stealForgedRun.result() == 2, "cross-party forged runId claim must be rejected");

      MonsterLootDao.Claim wrongRunOwner = dao.claim(101L, "run-party-B", "S1", dropSerial);
      check(wrongRunOwner.result() == 2, "owner with wrong runId must be rejected");
      check(scalar(db, "SELECT gold FROM game_character WHERE id=202") == 1000L,
          "attacker gold must remain unchanged");

      MonsterLootDao.Claim legit = dao.claim(101L, "run-party-A", "S1", dropSerial);
      check(legit.result() == 0 && !legit.replay(), "legitimate owner claim must succeed");
      check(scalar(db, "SELECT gold FROM game_character WHERE id=101") == 1500L,
          "owner gold must increase by 500");
      System.out.println("  [OK] Real SQLite GroundLootClaims: cross-party/cross-run steal 100% blocked");
    }
  }

  private static void verifyRealDaoConcurrentIdempotentDoubleSpend(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      seedLootSchema(db);
      exec(db,
          "INSERT INTO game_character VALUES(101, 1000)",
          "INSERT INTO game_character VALUES(202, 1000)");
      int dropSerial = seedGroundGoldDrop(db, 101L, "run-race", "S1", 1, 500L);

      int legitThreads = 12;
      int attackerThreads = 4;
      ExecutorService pool = Executors.newFixedThreadPool(legitThreads + attackerThreads);
      CountDownLatch startGate = new CountDownLatch(1);
      List<Future<MonsterLootDao.Claim>> legitFutures = new ArrayList<>();
      List<Future<MonsterLootDao.Claim>> attackerFutures = new ArrayList<>();
      try {
        for (int i = 0; i < legitThreads; i++) {
          legitFutures.add(pool.submit(claimTask(db, startGate, 101L, "run-race", dropSerial)));
        }
        for (int i = 0; i < attackerThreads; i++) {
          attackerFutures.add(pool.submit(claimTask(db, startGate, 202L, "run-race", dropSerial)));
        }
        startGate.countDown();
        assertConcurrentRaceResults(db, legitFutures, attackerFutures);
      } finally {
        pool.shutdownNow();
        pool.awaitTermination(5, TimeUnit.SECONDS);
      }
      System.out.println("  [OK] 16-thread concurrent GroundLootClaims race: 1 fresh, 0 double-spend");
    }
  }

  private static Callable<MonsterLootDao.Claim> claimTask(
      Database db, CountDownLatch gate, long charId, String runId, int dropSerial) {
    return () -> {
      gate.await();
      return new MonsterLootDao(db, new Random(charId)).claim(charId, runId, "S1", dropSerial);
    };
  }

  private static void assertConcurrentRaceResults(
      Database db,
      List<Future<MonsterLootDao.Claim>> legitFutures,
      List<Future<MonsterLootDao.Claim>> attackerFutures)
      throws Exception {
    int freshCount = 0;
    int replayCount = 0;
    for (Future<MonsterLootDao.Claim> f : legitFutures) {
      MonsterLootDao.Claim claim = f.get(15, TimeUnit.SECONDS);
      check(claim.result() == 0, "legit concurrent claim failed with code " + claim.result());
      if (claim.replay()) {
        replayCount++;
      } else {
        freshCount++;
      }
    }
    for (Future<MonsterLootDao.Claim> f : attackerFutures) {
      MonsterLootDao.Claim claim = f.get(15, TimeUnit.SECONDS);
      check(claim.result() == 2, "concurrent attacker must be rejected with code 2");
    }
    check(freshCount == 1, "expected exactly 1 fresh claim, got " + freshCount);
    check(replayCount == legitFutures.size() - 1, "remaining legit threads must be idempotent replays");
    check(scalar(db, "SELECT gold FROM game_character WHERE id=101") == 1500L,
        "owner gold conservation violated (double-spend detected)");
    check(scalar(db, "SELECT gold FROM game_character WHERE id=202") == 1000L,
        "attacker gold must remain 1000");
  }

  private static PartySnapshot makePartySnapshot(
      int partySerial, int leaderId, LootRule rule, List<Integer> memberIds) {
    List<MemberSnapshot> members = new ArrayList<>();
    for (int id : memberIds) {
      members.add(new MemberSnapshot(
          id, 1000 + id, "Hero" + id, 1, 60, 1000L, 1000L, 500, 500,
          "TownA", true, false, "", 0L, 0, 100));
    }
    return new PartySnapshot(
        partySerial, "ROOM71", "L071Party", "TownA", 101, "St1", 1, 4, false, false,
        rule, leaderId, "Hero" + leaderId, false, 0, members);
  }

  private static int seedGroundGoldDrop(
      Database db, long charId, String runId, String sector, int runSerial, long goldAmount)
      throws Exception {
    exec(db,
        "INSERT INTO monster_ground_loot(character_id,run_id,sector_id,npc_serial,ordinal,"
            + "run_serial,item_id,quantity,gold,grade,status_xml,x,y,z,npc_rank,enhance_level,state)"
            + " VALUES(" + charId + ",'" + runId + "','" + sector + "',500,0," + runSerial
            + ",'Gold',1," + goldAmount + ",'LOW','',10,0,10,0,0,'GROUND')");
    return MonsterLootDao.SERIAL_BASE + runSerial;
  }

  private static void seedLootSchema(Database db) throws Exception {
    exec(db,
        "CREATE TABLE game_character(id INTEGER PRIMARY KEY,gold INTEGER)",
        "CREATE TABLE character_quest(character_id INTEGER,quest_id TEXT,state TEXT)",
        "CREATE TABLE quest_rule_definition(quest_id TEXT,category TEXT,level INTEGER,definition_xml TEXT)",
        "CREATE TABLE monster_ground_loot(id INTEGER PRIMARY KEY AUTOINCREMENT,"
            + "character_id INTEGER NOT NULL,run_id TEXT NOT NULL,sector_id TEXT NOT NULL,"
            + "npc_serial INTEGER NOT NULL,ordinal INTEGER NOT NULL,run_serial INTEGER,"
            + "item_id TEXT NOT NULL,quantity INTEGER NOT NULL,gold INTEGER NOT NULL,"
            + "grade TEXT NOT NULL,status_xml TEXT NOT NULL,x REAL NOT NULL,y REAL NOT NULL,"
            + "z REAL NOT NULL,npc_rank INTEGER NOT NULL,enhance_level INTEGER NOT NULL DEFAULT 0,"
            + "state TEXT NOT NULL DEFAULT 'GROUND',inventory_id INTEGER,"
            + "UNIQUE(character_id,run_id,sector_id,npc_serial,ordinal),"
            + "UNIQUE(character_id,run_id,run_serial))",
        "CREATE TABLE monster_ground_status(loot_id INTEGER NOT NULL REFERENCES"
            + " monster_ground_loot(id) ON DELETE CASCADE,status_key TEXT NOT NULL,"
            + "value REAL NOT NULL,PRIMARY KEY(loot_id,status_key))");
  }

  private static void exec(Database db, String... sqls) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      for (String sql : sqls) {
        st.execute(sql);
      }
    }
  }

  private static long scalar(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery(sql)) {
      check(rs.next(), "scalar query returned no rows: " + sql);
      return rs.getLong(1);
    }
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("L071 ASSERTION FAILED: " + message);
    }
  }

  private static void deleteRecursively(Path root) throws Exception {
    if (root == null || !Files.exists(root)) {
      return;
    }
    try (var stream = Files.walk(root)) {
      List<Path> paths = stream.sorted((a, b) -> b.compareTo(a)).toList();
      for (Path p : paths) {
        Files.deleteIfExists(p);
      }
    }
  }
}
