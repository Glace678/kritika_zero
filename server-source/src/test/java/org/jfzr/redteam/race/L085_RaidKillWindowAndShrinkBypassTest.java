// 【模块职责】32 线程独占实弹回归套件：验证 L085_RaidKillWindowLootV2Guard 斩杀期防黑奖池、4 转 2 缩编作废投票、超时清票与并发不变量。
// 【上游入口与下游输出】独立 main 入口在临时 SQLite 库上调用 L085_RaidKillWindowLootV2Guard 与 RaidInstanceService，输出各用例实测断言摘要。
// 【线程模型与不变量】32 线程 CyclicBarrier 同步起跑；临时目录在 finally 彻底清理；零 JUnit 依赖，不修改任何存量生产/测试类。
// 【安全修改指南（供人类与轻量 AI 阅读）】先构建 server.jar，再用 javac/java 运行本类，确认 4 组实弹断言全部 PASS 且退出码为 0。
package org.jfzr.redteam.race;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.pvp.RaidInstanceService;
import org.jfzr.pvp.RaidInstanceService.RaidClearOutcome;
import org.jfzr.pvp.RaidInstanceService.RaidLootGrant;
import org.jfzr.redteam.guards.L085_RaidKillWindowKickGuard;
import org.jfzr.redteam.guards.L085_RaidKillWindowKickGuard.ContributorSnapshot;
import org.jfzr.redteam.guards.L085_RaidKillWindowKickGuard.KickDecision;
import org.jfzr.redteam.guards.L085_RaidKillWindowLootV2Guard;

public final class L085_RaidKillWindowAndShrinkBypassTest {
  private static final int THREADS = 32;
  private static final String WEEK_KEY =
      RaidInstanceService.weekKey(Instant.parse("2026-12-22T12:00:00Z"));

  private L085_RaidKillWindowAndShrinkBypassTest() {}

  public static void main(String[] args) throws Exception {
    Path tmpDir = Files.createTempDirectory("l085-v2-raid-guard-");
    try {
      verifyKillWindowDualGateAndLootFairness(tmpDir);
      verifyShrinkFourToTwoVoidsVoteAndBlocksAnswer(tmpDir);
      verifyTimeoutRemovalShrinkVoidsVoteAndProtectsContributors(tmpDir);
      verifyConcurrent32ThreadVoteExitTimeoutClearRace(tmpDir);
      System.out.println("PASS L085_RaidKillWindowAndShrinkBypassTest: all 4 live suites passed");
    } finally {
      deleteTree(tmpDir);
    }
  }

  private static void verifyKillWindowDualGateAndLootFairness(Path tmpDir) throws Exception {
    try (Database db = new Database(tmpDir.resolve("case1.db").toString())) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      seedCharactersAndItems(dao, new int[] {111, 112, 113});
      int raid = createStartedRaid(dao, "RAID_C1", new int[] {111, 112, 113}, 3);

      // 阶段 1 零伤害提前开票 -> 113 打出 90% 伤害 -> 阶段 2 结算被拒 -> 阶段 3 斩杀期双入口被拒
      KickDecision earlyKick = L085_RaidKillWindowLootV2Guard.handleGuardedKickMember(
          dao, 111, encodeU64(113L), new HashMap<>());
      check(earlyKick.allowed() && countVotes(dao, raid) == 1, "early phase-1 zero-dmg vote persisted");
      recordThreeMemberDamage(dao, raid, 111, 112, 113);
      check(RaidInstanceService.advancePhase(dao, raid, 100) == 2, "advance to phase 2/3");

      KickDecision midAnswer = L085_RaidKillWindowLootV2Guard.handleGuardedAnswerKick(
          dao, 112, new byte[] {1}, new HashMap<>());
      check(!midAnswer.allowed()
          && L085_RaidKillWindowKickGuard.REASON_CONTRIBUTOR_PROTECTED.equals(midAnswer.reason())
          && countVotes(dao, raid) == 0, "mid-phase contributor answer kick must be rejected and voided");

      check(RaidInstanceService.advancePhase(dao, raid, 100) == 3, "advance to phase 3/3");
      assertKillWindowBlocksBothEntries(dao, raid, 111, 112, 113);

      ContributorSnapshot snapshot = assertFairThreeWayLootAndSnapshot(db, dao, raid);
      verifySnapshotSurvivesLegacyDelete(db, raid, snapshot);
      System.out.println("Case 1 (3-member phase 3/3 kill-window dual gate + fair loot): PASS"
          + " [carry113present=1, grants=3, eachGold=1000, eachDia=100]");
    }
  }

  private static void assertKillWindowBlocksBothEntries(
      P12WaveStateDao dao, int raid, int leaderId, int voterId, int carryId) {
    seedRawKickVote(dao, raid, leaderId, carryId);
    Map<String, Object> answerOv = new HashMap<>();
    KickDecision kwAnswer = L085_RaidKillWindowLootV2Guard.handleGuardedAnswerKick(
        dao, voterId, new byte[] {1}, answerOv);
    check(!kwAnswer.allowed() && Integer.valueOf(1).equals(answerOv.get("Result"))
        && L085_RaidKillWindowKickGuard.REASON_KILL_WINDOW_LOCKED.equals(kwAnswer.reason())
        && countVotes(dao, raid) == 0, "kill-window answer kick must reject and void vote");

    Map<String, Object> initOv = new HashMap<>();
    KickDecision kwInit = L085_RaidKillWindowLootV2Guard.handleGuardedKickMember(
        dao, leaderId, encodeU64(carryId), initOv);
    check(!kwInit.allowed() && Integer.valueOf(1).equals(initOv.get("Result"))
        && L085_RaidKillWindowKickGuard.REASON_KILL_WINDOW_LOCKED.equals(kwInit.reason()),
        "kill-window initiate kick must reject");
    check(isMemberPresent(dao, raid, carryId), "carry 113 must remain in raid");
  }

  private static ContributorSnapshot assertFairThreeWayLootAndSnapshot(
      Database db, P12WaveStateDao dao, int raid) throws Exception {
    ContributorSnapshot snapshot;
    try (Connection conn = db.open()) {
      snapshot = L085_RaidKillWindowLootV2Guard.captureContributors(conn, raid);
      List<Integer> protectedIds =
          L085_RaidKillWindowLootV2Guard.resolveProtectedLootRecipients(conn, raid, snapshot);
      check(List.of(111, 112, 113).equals(protectedIds), "protected recipients must be [111,112,113]");
    }
    RaidClearOutcome outcome = RaidInstanceService.completeRaidClear(
        dao, raid, WEEK_KEY, 3000L, 300L, "BossChest", 1);
    check(outcome.grants().size() == 3, "expected 3 loot grants, got " + outcome.grants().size());
    for (RaidLootGrant grant : outcome.grants()) {
      check(grant.goldReward() == 1000L && grant.diaReward() == 100L,
          "expected 1000G/100Dia per member, got " + grant);
    }
    return snapshot;
  }

  private static void verifySnapshotSurvivesLegacyDelete(
      Database db, int raid, ContributorSnapshot snapshot) throws Exception {
    try (Connection conn = db.open();
         PreparedStatement ps = conn.prepareStatement(
             "DELETE FROM raid_member WHERE raid_serial=? AND character_id=113")) {
      ps.setInt(1, raid);
      ps.executeUpdate();
      List<Integer> rescued =
          L085_RaidKillWindowLootV2Guard.resolveProtectedLootRecipients(conn, raid, snapshot);
      check(rescued.contains(113) && rescued.size() == 3,
          "snapshot must protect carry 113 after physical delete: " + rescued);
    }
  }

  private static void verifyShrinkFourToTwoVoidsVoteAndBlocksAnswer(Path tmpDir) throws Exception {
    try (Database db = new Database(tmpDir.resolve("case2.db").toString())) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      seedCharactersAndItems(dao, new int[] {121, 122, 123, 124});
      int raid = createStartedRaid(dao, "RAID_C2", new int[] {121, 122, 123, 124}, 3);

      KickDecision init = L085_RaidKillWindowLootV2Guard.handleGuardedKickMember(
          dao, 121, encodeU64(124L), new HashMap<>());
      check(init.allowed() && countVotes(dao, raid) == 1, "4-member kick vote started");

      simulateMemberExitWithPrune(dao, raid, 122);
      check(countMembers(dao, raid) == 3 && countVotes(dao, raid) == 1, "3 members keeps vote");
      simulateMemberExitWithPrune(dao, raid, 123);

      int membersBeforeVote = countMembers(dao, raid);
      int votesPersisted = countVotes(dao, raid);
      check(membersBeforeVote == 2 && votesPersisted == 0,
          "expected membersBeforeVote=2 and votesPersisted=0");

      seedRawKickVote(dao, raid, 122, 124);
      Map<String, Object> answerOv = new HashMap<>();
      KickDecision answer = L085_RaidKillWindowLootV2Guard.handleGuardedAnswerKick(
          dao, 121, new byte[] {1}, answerOv);
      check(!answer.allowed() && Integer.valueOf(1).equals(answerOv.get("Result"))
          && L085_RaidKillWindowLootV2Guard.REASON_SHRINK_BELOW_MIN_MEMBERS.equals(answer.reason())
          && countVotes(dao, raid) == 0, "2-member answer kick must reject and delete stale vote");

      int target124present = isMemberPresent(dao, raid, 124) ? 1 : 0;
      int membersAfter = countMembers(dao, raid);
      check(target124present == 1 && membersAfter == 2, "target 124 present and membersAfter=2");
      System.out.println("Case 2 (4->2 shrink voids vote & blocks single-vote kick): PASS"
          + " [membersBeforeVote=" + membersBeforeVote + ", votesPersisted=" + votesPersisted
          + ", target124present=" + target124present + ", membersAfter=" + membersAfter + "]");
    }
  }

  private static void verifyTimeoutRemovalShrinkVoidsVoteAndProtectsContributors(Path tmpDir)
      throws Exception {
    try (Database db = new Database(tmpDir.resolve("case3.db").toString())) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      seedCharactersAndItems(dao, new int[] {131, 132, 133, 134, 135, 141, 142, 143, 144});
      long now = System.currentTimeMillis();

      int raid = createStartedRaid(dao, "RAID_C3", new int[] {131, 132, 133, 134, 135}, 3);
      check(RaidInstanceService.recordMemberDamage(dao, raid, 135, 4500L), "dmg 135");
      check(RaidInstanceService.markMemberDelayed(dao, raid, 132, now - 5_000L), "delay 132 5s");
      Map<String, Object> forgedOv = new HashMap<>();
      L085_RaidKillWindowLootV2Guard.handleGuardedRemoveTimeout(dao, 131, encodeU64(1L), forgedOv);
      check(Integer.valueOf(0).equals(forgedOv.get("RemovedCount"))
          && Long.valueOf(L085_RaidKillWindowLootV2Guard.MIN_DISCONNECT_GRACE_MS)
              .equals(forgedOv.get("EffectiveThresholdMs")), "forged 1ms clamps to 180000ms");

      check(RaidInstanceService.markMemberDelayed(dao, raid, 132, now - 200_000L), "delay 132 200s");
      check(RaidInstanceService.markMemberDelayed(dao, raid, 133, now - 200_000L), "delay 133 200s");
      check(RaidInstanceService.markMemberDelayed(dao, raid, 135, now - 200_000L), "delay 135 200s");
      Map<String, Object> realOv = new HashMap<>();
      L085_RaidKillWindowLootV2Guard.handleGuardedRemoveTimeout(dao, 131, encodeU64(180_000L), realOv);
      check(Integer.valueOf(2).equals(realOv.get("RemovedCount")) && isMemberPresent(dao, raid, 135),
          "only zero-dmg 132/133 removed; contributor 135 protected");

      int raidShrink = createStartedRaid(dao, "RAID_C3B", new int[] {141, 142, 143, 144}, 3);
      check(L085_RaidKillWindowLootV2Guard.handleGuardedKickMember(
          dao, 141, encodeU64(144L), new HashMap<>()).allowed(), "4-member vote started");
      check(RaidInstanceService.markMemberDelayed(dao, raidShrink, 142, now - 200_000L), "delay 142");
      check(RaidInstanceService.markMemberDelayed(dao, raidShrink, 143, now - 200_000L), "delay 143");
      Map<String, Object> shrinkOv = new HashMap<>();
      L085_RaidKillWindowLootV2Guard.handleGuardedRemoveTimeout(dao, 141, encodeU64(1L), shrinkOv);
      int votesAfter = countVotes(dao, raidShrink);
      check(Integer.valueOf(2).equals(shrinkOv.get("RemovedCount")) && votesAfter == 0
          && countMembers(dao, raidShrink) == 2 && isMemberPresent(dao, raidShrink, 144),
          "timeout shrink to 2 must void vote and keep target 144");
      System.out.println("Case 3 (timeout removal shrink voids vote + 180s floor + contributor guard): PASS"
          + " [votesPersisted=" + votesAfter + ", contributor135present=1, target144present=1]");
    }
  }

  private static void verifyConcurrent32ThreadVoteExitTimeoutClearRace(Path tmpDir) throws Exception {
    ExecutorService pool = Executors.newFixedThreadPool(THREADS);
    try (Database db = new Database(tmpDir.resolve("case4.db").toString())) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      seedCharactersAndItems(dao, new int[] {201, 202, 203, 204});
      int raid = createStartedRaid(dao, "RAID_C4", new int[] {201, 202, 203, 204}, 3);
      recordThreeMemberDamage(dao, raid, 201, 202, 203);
      check(RaidInstanceService.advancePhase(dao, raid, 100) == 2, "phase 2");
      check(RaidInstanceService.advancePhase(dao, raid, 100) == 3, "phase 3");
      seedRawKickVote(dao, raid, 201, 203);
      check(RaidInstanceService.markMemberDelayed(dao, raid, 204, System.currentTimeMillis() - 250_000L),
          "delay zero-dmg 204");

      AtomicInteger illegalKickPassed = new AtomicInteger();
      AtomicInteger clearSuccess = new AtomicInteger();
      runBarrierRound(pool, idx -> runInProgressRaceWorker(dao, raid, idx, illegalKickPassed));
      check(illegalKickPassed.get() == 0 && countVotes(dao, raid) == 0 && isMemberPresent(dao, raid, 203),
          "in-progress 32-thread race must void vote and protect carry 203");

      runBarrierRound(pool, idx -> runClearRaceWorker(dao, raid, idx, clearSuccess, illegalKickPassed));
      check(illegalKickPassed.get() == 0 && clearSuccess.get() == 1 && isMemberPresent(dao, raid, 203),
          "clear 32-thread race must succeed once with 0 illegal kicks");
      check(queryLong(dao, "SELECT gold FROM game_character WHERE id=203") == 1000L,
          "carry 203 must receive fair 1000G clear reward");
      System.out.println("Case 4 (32-thread CyclicBarrier vote/exit/timeout/clear race): PASS"
          + " [threads=32, clearSuccess=" + clearSuccess.get()
          + ", illegalKickPassed=" + illegalKickPassed.get() + ", carry203present=1, carry203Gold=1000]");
    } finally {
      pool.shutdownNow();
    }
  }

  private interface IndexedTask {
    void run(int idx) throws Exception;
  }

  private static void runBarrierRound(ExecutorService pool, IndexedTask task) throws Exception {
    CyclicBarrier barrier = new CyclicBarrier(THREADS);
    List<Future<Void>> futures = new ArrayList<>(THREADS);
    for (int i = 0; i < THREADS; i++) {
      final int idx = i;
      futures.add(pool.submit(() -> {
        barrier.await();
        task.run(idx);
        return null;
      }));
    }
    for (Future<Void> future : futures) {
      future.get();
    }
  }

  private static void runInProgressRaceWorker(
      P12WaveStateDao dao, int raid, int idx, AtomicInteger illegalKickPassed) {
    if (idx < 10) {
      if (L085_RaidKillWindowLootV2Guard.handleGuardedKickMember(
          dao, 201, encodeU64(203L), new HashMap<>()).allowed()) {
        illegalKickPassed.incrementAndGet();
      }
      return;
    }
    if (idx < 22) {
      Map<String, Object> ov = new HashMap<>();
      KickDecision d = L085_RaidKillWindowLootV2Guard.handleGuardedAnswerKick(dao, 202, new byte[] {1}, ov);
      if (d.allowed() && Integer.valueOf(1).equals(ov.get("VoteResult"))) {
        illegalKickPassed.incrementAndGet();
      }
      return;
    }
    if (idx < 28) {
      L085_RaidKillWindowLootV2Guard.handleGuardedRemoveTimeout(dao, 201, encodeU64(1L), new HashMap<>());
      return;
    }
    dao.runAtomic(true, conn -> {
      L085_RaidKillWindowLootV2Guard.pruneOrVoidKickVoteOnExit(conn, raid, 204);
      return null;
    });
  }

  private static void runClearRaceWorker(
      P12WaveStateDao dao, int raid, int idx,
      AtomicInteger clearSuccess, AtomicInteger illegalKickPassed) {
    if (idx < 16) {
      Map<String, Object> ov = new HashMap<>();
      KickDecision d = L085_RaidKillWindowLootV2Guard.handleGuardedAnswerKick(dao, 202, new byte[] {1}, ov);
      if (d.allowed() && Integer.valueOf(1).equals(ov.get("VoteResult"))) {
        illegalKickPassed.incrementAndGet();
      }
      return;
    }
    try {
      RaidInstanceService.completeRaidClear(dao, raid, WEEK_KEY, 3000L, 300L, "BossChest", 1);
      clearSuccess.incrementAndGet();
    } catch (BusinessRejectionException expected) {
      // Concurrent losing clear threads are rejected by CLEARED state guard
    }
  }

  private static void recordThreeMemberDamage(P12WaveStateDao dao, int raid, int m1, int m2, int carry) {
    check(RaidInstanceService.recordMemberDamage(dao, raid, m1, 500L), "dmg " + m1);
    check(RaidInstanceService.recordMemberDamage(dao, raid, m2, 500L), "dmg " + m2);
    check(RaidInstanceService.recordMemberDamage(dao, raid, carry, 9000L), "dmg " + carry);
  }

  private static int createStartedRaid(P12WaveStateDao dao, String region, int[] members, int maxPhases) {
    int leader = members[0];
    int raid = RaidInstanceService.createRaid(dao, leader, leader, "P" + leader, region, region, maxPhases);
    for (int i = 1; i < members.length; i++) {
      check(RaidInstanceService.joinRaid(dao, raid, members[i], members[i], "P" + members[i], 1, WEEK_KEY),
          "join " + members[i]);
    }
    check(RaidInstanceService.startRaid(dao, raid, leader, WEEK_KEY), "start " + region);
    return raid;
  }

  private static void simulateMemberExitWithPrune(P12WaveStateDao dao, int raidSerial, int memberId) {
    dao.runAtomic(true, conn -> {
      try (PreparedStatement ps = conn.prepareStatement(
          "DELETE FROM raid_member WHERE raid_serial=? AND character_id=?")) {
        ps.setInt(1, raidSerial);
        ps.setInt(2, memberId);
        ps.executeUpdate();
      }
      L085_RaidKillWindowLootV2Guard.pruneOrVoidKickVoteOnExit(conn, raidSerial, memberId);
      return null;
    });
  }

  private static void seedRawKickVote(P12WaveStateDao dao, int raidSerial, int initiatorId, int targetId) {
    long now = System.currentTimeMillis();
    dao.runAtomic(true, conn -> {
      String sql = "INSERT OR REPLACE INTO raid_kick_vote("
          + "raid_serial,initiator_id,target_id,yes_voters,no_voters,started_at,expires_at) "
          + "VALUES(?,?,?,?,?,?,?)";
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setInt(1, raidSerial);
        ps.setInt(2, initiatorId);
        ps.setInt(3, targetId);
        ps.setString(4, String.valueOf(initiatorId));
        ps.setString(5, "");
        ps.setLong(6, now);
        ps.setLong(7, now + RaidInstanceService.KICK_VOTE_TTL_MS);
        ps.executeUpdate();
      }
      return null;
    });
  }

  private static void seedCharactersAndItems(P12WaveStateDao dao, int[] charIds) throws Exception {
    try (Connection conn = dao.database().open(); Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE IF NOT EXISTS game_character("
          + "id INTEGER PRIMARY KEY, level INTEGER NOT NULL DEFAULT 60,"
          + " gold INTEGER NOT NULL DEFAULT 0, dia INTEGER NOT NULL DEFAULT 0)");
      for (int id : charIds) {
        st.execute("INSERT OR IGNORE INTO game_character(id, level, gold, dia) VALUES(" + id + ",60,0,0)");
      }
      st.execute("CREATE TABLE IF NOT EXISTS character_inventory_expansion("
          + "character_id INTEGER PRIMARY KEY, paid_expand_level INTEGER NOT NULL DEFAULT 0)");
      st.execute("CREATE TABLE IF NOT EXISTS InventoryExtendLevelInfo("
          + "ExpandLevel INTEGER, SlotSize INTEGER, CashInventoryNumber INTEGER, src_file TEXT)");
      st.execute("INSERT INTO InventoryExtendLevelInfo VALUES(1, 32, 0, 'GeneralInfo_CN.xml')");
      st.execute("CREATE TABLE IF NOT EXISTS inventory_tab_map(code TEXT, tab_value INTEGER, scope TEXT)");
      st.execute("INSERT INTO inventory_tab_map VALUES('CONSUME_TAB', 1, 'ROLE')");
      st.execute("CREATE TABLE IF NOT EXISTS ItemInfo("
          + "row_id INTEGER PRIMARY KEY, Id TEXT, InventoryTab TEXT,"
          + " MaxStackCount INTEGER, MaxPossessionLimit INTEGER, Grade TEXT, EquipInfo_MaxDurability REAL)");
      st.execute("INSERT OR REPLACE INTO ItemInfo VALUES(301,'BossChest','CONSUME_TAB',99,0,'HIGH',0)");
      st.execute("CREATE TABLE IF NOT EXISTS character_inventory("
          + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL,"
          + " slot_key INTEGER NOT NULL, slot_index INTEGER NOT NULL, item_serial INTEGER NOT NULL,"
          + " item_serial_hi INTEGER NOT NULL DEFAULT 0, item_id TEXT NOT NULL,"
          + " item_row_id INTEGER NOT NULL DEFAULT 0, grade TEXT DEFAULT 'LOW',"
          + " durability REAL NOT NULL DEFAULT 0, stack_count INTEGER DEFAULT 1,"
          + " equipped INTEGER DEFAULT 0, tab INTEGER NOT NULL DEFAULT 0, option_choice TEXT)");
    }
  }

  private static byte[] encodeU64(long value) {
    PacketWriter writer = new PacketWriter();
    writer.u64(value);
    return writer.toByteArray();
  }

  private static boolean isMemberPresent(P12WaveStateDao dao, int raidSerial, int charId) {
    return queryLong(dao, "SELECT COUNT(*) FROM raid_member WHERE raid_serial="
        + raidSerial + " AND character_id=" + charId) == 1L;
  }

  private static int countMembers(P12WaveStateDao dao, int raidSerial) {
    return (int) queryLong(dao, "SELECT COUNT(*) FROM raid_member WHERE raid_serial=" + raidSerial);
  }

  private static int countVotes(P12WaveStateDao dao, int raidSerial) {
    return (int) queryLong(dao, "SELECT COUNT(*) FROM raid_kick_vote WHERE raid_serial=" + raidSerial);
  }

  private static long queryLong(P12WaveStateDao dao, String sql) {
    try (Connection conn = dao.database().open();
         Statement st = conn.createStatement();
         ResultSet rs = st.executeQuery(sql)) {
      return rs.next() ? rs.getLong(1) : 0L;
    } catch (Exception e) {
      throw new IllegalStateException("Query failed: " + sql, e);
    }
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("Assertion failed: " + message);
    }
  }

  private static void deleteTree(Path dir) throws Exception {
    if (dir == null || !Files.exists(dir)) {
      return;
    }
    try (var stream = Files.walk(dir)) {
      stream.sorted((a, b) -> b.compareTo(a)).forEach(p -> {
        try {
          Files.deleteIfExists(p);
        } catch (Exception e) {
          System.err.println("Warn: failed to cleanup temp path " + p + ": " + e.getMessage());
        }
      });
    }
  }
}
