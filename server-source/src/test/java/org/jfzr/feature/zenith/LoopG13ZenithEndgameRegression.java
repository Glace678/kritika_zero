/* 【模块职责】Loop G13 终局玩法精准回归测试，覆盖无尽裂隙、Boss 化身、跨等级天平、风格导演与时空黑匣。
 * 【上游入口与下游输出】独立 main() 回归入口，使用隔离临时 SQLite 库验证全部正反例不变量。
 * 【线程模型与不变量】单测试进程隔离运行，绝不触碰线上数据库或修改原版资源文件。
 * 【安全修改指南（供人类与轻量 AI 阅读）】仅验证 G13 五大终局服务的契约边界，运行后自动清理临时库。
 */

package org.jfzr.feature.zenith;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;

public final class LoopG13ZenithEndgameRegression {
  private static void check(boolean ok, String msg) {
    if (!ok) {
      throw new AssertionError("FAIL: " + msg);
    }
  }

  private static void checkThrowsIae(Runnable action, String msg) {
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      return;
    }
    throw new AssertionError("FAIL: " + msg);
  }

  public static void main(String[] args) throws Exception {
    Path tmpDir = Files.createTempDirectory("loop-g13-reg-");
    try {
      String dbPath = tmpDir.resolve("g13_test.db").toString();
      try (Database db = new Database(dbPath, new SoloBalance(true, 0, 0, 0, 1, 150, 0))) {
        seedCharacters(db);
        testEndlessRiftAffixesAndStateMachine();
        testEndlessRiftBlessingsAndResume(db);
        testEndlessRiftAtomicRewardAndLeaderboard(db);
        testEndlessRiftSessionHardening(db);
        testEndlessRiftOnlineTimeout(db);
      }
      testBossAvatarPhasesMechanicsAndQuota();
      testBossAvatarPersistenceAndGuards(dbPath);
      testCrossLevelBalanceBoundaries();
      testStyleDirectorDecayAndCaps();
      testBlackboxCapacityAndReadOnlyReplay();
      System.out.println("PASS LoopG13ZenithEndgameRegression: rift=OK bossAvatar=OK"
          + " crossLevel=OK style=OK blackbox=OK");
    } finally {
      try (var stream = Files.walk(tmpDir)) {
        stream.sorted((a, b) -> b.compareTo(a)).forEach(p -> p.toFile().delete());
      }
    }
  }

  private static void seedCharacters(Database db) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE IF NOT EXISTS game_character ("
          + "id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL,"
          + "name TEXT UNIQUE NOT NULL, level INTEGER NOT NULL DEFAULT 70,"
          + "gold INTEGER NOT NULL DEFAULT 10000)");
      st.execute("INSERT INTO game_character(id,account_id,name,level,gold) VALUES"
          + " (101,1,'RiftHeroA',70,10000),(102,2,'RiftHeroB',70,10000),(103,3,'RiftHeroC',70,10000)");
    }
  }

  private static void testEndlessRiftAffixesAndStateMachine() {
    for (long week = 1; week <= 12; week++) {
      for (int floor = 1; floor <= 8; floor++) {
        List<EndlessRiftSessionService.RiftAffix> a1 =
            EndlessRiftSessionService.resolveAffixes(week, 77777L, floor);
        List<EndlessRiftSessionService.RiftAffix> a2 =
            EndlessRiftSessionService.resolveAffixes(week, 77777L, floor);
        check(a1.equals(a2), "Affixes must be deterministic for same week/seed/floor");
        int expectedCount = floor >= 6 ? 3 : (floor >= 3 ? 2 : 1);
        check(a1.size() == expectedCount, "Expected affix count " + expectedCount + " at floor " + floor);
        for (int i = 0; i < a1.size(); i++) {
          for (int j = i + 1; j < a1.size(); j++) {
            check(a1.get(i) != a1.get(j) && !a1.get(i).conflictsWith(a1.get(j)),
                "Conflicting or duplicate affixes: " + a1);
          }
        }
      }
    }

    EndlessRiftSessionService rift = new EndlessRiftSessionService();
    var s1 = rift.startRun(501L, 999L, 2026L);
    check(s1.floor() == 1 && rift.floorPhase(501L) == EndlessRiftSessionService.FloorPhase.EXPLORING,
        "Run starts in EXPLORING on floor 1");
    check(rift.currentAffixes(501L).equals(EndlessRiftSessionService.resolveAffixes(2026L, 999L, 1)),
        "Session affixes match deterministic week/seed/floor");
    int closedDir = -1;
    for (int d = 0; d < 4; d++) {
      if ((s1.doorMasks()[0] & (1 << d)) == 0) {
        closedDir = d;
        break;
      }
    }
    if (closedDir >= 0) {
      boolean rejected = false;
      try {
        rift.moveDirection(501L, closedDir);
      } catch (IllegalArgumentException expected) {
        rejected = true;
      }
      check(rejected, "Closed door move must throw");
    }
    var s2 = rift.observePlayerDodgeAndAdvance(501L, 0, true);
    check(s2.floor() == 2 && rift.pendingBlessingChoices(501L).size() == 3,
        "Clearing floor 1 advances to floor 2 and offers 3 blessings");
    rift.handleExit(null, 501L);
    boolean postExitRejected = false;
    try {
      rift.observePlayerDodgeAndAdvance(501L, 0, false);
    } catch (IllegalStateException expected) {
      postExitRejected = true;
    }
    check(postExitRejected, "Progress after exit must be rejected");
  }

  private static void testEndlessRiftBlessingsAndResume(Database db) throws Exception {
    EndlessRiftSessionService rift = new EndlessRiftSessionService();
    Packet enter = rift.handlePacket(db, 101L,
        new Packet(EndlessRiftSessionService.OP_RIFT_ENTER, new PacketWriter().u64(123456L).toByteArray()));
    check(enter.body()[0] == 0, "Rift enter succeeded");
    var beforeDisconnect = rift.resumeRun(db, 101L).orElseThrow();
    int openDir = Integer.numberOfTrailingZeros(beforeDisconnect.doorMasks()[0] & 0x0F);
    Packet moved = rift.handlePacket(db, 101L,
        new Packet(EndlessRiftSessionService.OP_RIFT_MOVE, new PacketWriter().u32(openDir).toByteArray()));
    check(moved.body()[0] == 0, "Move before clear succeeded");

    for (int clear = 1; clear <= 7; clear++) {
      Packet prog = rift.handlePacket(db, 101L,
          new Packet(EndlessRiftSessionService.OP_RIFT_PROGRESS, new PacketWriter().u32(clear % 3).u8(1).toByteArray()));
      check(prog.body()[0] == 0, "Floor clear " + clear + " succeeded");
      List<String> offer = rift.pendingBlessingChoices(101L);
      if (clear <= EndlessRiftSessionService.MAX_BLESSINGS) {
        check(offer.size() == 3, "Expected 3 blessing choices at clear " + clear);
        boolean badRejected = false;
        try {
          rift.chooseBlessing(db, 101L, "BLESS_NOT_IN_OFFER");
        } catch (IllegalArgumentException expected) {
          badRejected = true;
        }
        check(badRejected, "Non-offered blessing must be rejected");
        String picked = offer.getFirst();
        List<String> owned = rift.chooseBlessing(db, 101L, picked);
        check(owned.size() == clear && owned.contains(picked), "Blessing persisted and owned");
        check(rift.pendingBlessingChoices(101L).isEmpty(), "Pending offer cleared after pick");
      } else {
        check(offer.isEmpty(), "No blessings offered once MAX_BLESSINGS reached");
      }
    }

    var preSnap = rift.resumeRun(db, 101L).orElseThrow();
    var preAffixes = rift.currentAffixes(101L);
    var preOwned = rift.ownedBlessings(101L);
    check(preOwned.size() == EndlessRiftSessionService.MAX_BLESSINGS, "Blessing cap enforced at 6");

    // Simulate mid-run disconnect and full DB resume
    rift.disconnectSession(101L);
    var resumed = rift.resumeRun(db, 101L).orElseThrow();
    check(resumed.floor() == preSnap.floor()
        && resumed.currentCell() == preSnap.currentCell()
        && Arrays.equals(resumed.doorMasks(), preSnap.doorMasks()),
        "Resumed session reproduces exact floor, cell, and WFC door topology");
    check(rift.currentAffixes(101L).equals(preAffixes), "Resumed affixes match pre-disconnect");
    check(rift.ownedBlessings(101L).equals(preOwned), "Resumed owned blessings match DB");
  }

  private static void testEndlessRiftAtomicRewardAndLeaderboard(Database db) throws Exception {
    EndlessRiftSessionService rift = new EndlessRiftSessionService();
    rift.handlePacket(db, 102L,
        new Packet(EndlessRiftSessionService.OP_RIFT_ENTER, new PacketWriter().u64(8888L).toByteArray()));
    rift.handlePacket(db, 102L,
        new Packet(EndlessRiftSessionService.OP_RIFT_PROGRESS, new PacketWriter().u32(1).u8(1).toByteArray()));
    rift.handlePacket(db, 102L,
        new Packet(EndlessRiftSessionService.OP_RIFT_PROGRESS, new PacketWriter().u32(2).u8(1).toByteArray()));

    long goldBefore = queryLong(db, "SELECT gold FROM game_character WHERE id=102");
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      EndlessRiftSessionService.ensureSchema(conn);
      st.execute("CREATE TRIGGER rift_fail_board BEFORE INSERT ON rift_leaderboard"
          + " BEGIN SELECT RAISE(ABORT,'board offline'); END");
    }
    Packet failed = rift.handleClaimReward(db, 102L, 2);
    check(failed.body()[0] == 1, "Leaderboard failure must abort reward settlement");
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("DROP TRIGGER rift_fail_board");
    }
    check(queryLong(db, "SELECT gold FROM game_character WHERE id=102") == goldBefore,
        "Gold must roll back when leaderboard write fails");
    check(queryLong(db, "SELECT count(*) FROM rift_reward_claims WHERE character_id=102") == 0,
        "Claim receipt must roll back when leaderboard write fails");
    check(queryLong(db, "SELECT count(*) FROM rift_leaderboard WHERE character_id=102") == 0,
        "No partial leaderboard row after rollback");

    // Now settle normally and verify atomic commit + leaderboard ordering
    Packet ok2 = rift.handleClaimReward(db, 102L, 2);
    check(ok2.body()[0] == 0, "Floor 2 settlement succeeds");
    Packet dup2 = rift.handleClaimReward(db, 102L, 2);
    check(dup2.body()[0] == 2, "Duplicate floor 2 settlement returns code 2");
    check(queryLong(db, "SELECT gold FROM game_character WHERE id=102") == goldBefore + 200,
        "Gold credited exactly once for floor 2");

    // Character 101 claims floor 1 (lower than 102's floor 2)
    Packet ok1 = rift.handleClaimReward(db, 101L, 1);
    check(ok1.body()[0] == 0, "Character 101 floor 1 settlement succeeds");
    var board = rift.leaderboard(db, 10);
    check(board.size() == 2 && board.get(0).characterId() == 102L && board.get(0).bestFloor() == 2
        && board.get(1).characterId() == 101L && board.get(1).bestFloor() == 1,
        "Leaderboard sorted descending by best_floor and atomically committed");
  }

  private static void testEndlessRiftSessionHardening(Database db) throws Exception {
    EndlessRiftSessionService rift = new EndlessRiftSessionService();
    verifyCrossRunIsolationAndDefaultWeek(db, rift);
    verifyDisconnectAutoResumeStatusAndExit(db, rift);
    verifyExplicitWeekAndAtomicBlessingWrite(db, rift);
  }

  private static void verifyCrossRunIsolationAndDefaultWeek(
      Database db, EndlessRiftSessionService rift) throws Exception {
    rift.handlePacket(db, 103L,
        new Packet(EndlessRiftSessionService.OP_RIFT_ENTER, new PacketWriter().u64(55555L).toByteArray()));
    long defaultWeekId = queryLong(db, "SELECT week_id FROM rift_sessions WHERE character_id=103");
    check(defaultWeekId > 0L, "OP_RIFT_ENTER without weekId must persist non-zero UTC week_id");
    check(rift.currentAffixes(103L).equals(EndlessRiftSessionService.resolveAffixes(defaultWeekId, 55555L, 1)),
        "OP_RIFT_ENTER affixes must match persisted non-zero week_id");

    rift.handlePacket(db, 103L,
        new Packet(EndlessRiftSessionService.OP_RIFT_PROGRESS, new PacketWriter().u32(0).u8(1).toByteArray()));
    rift.handlePacket(db, 103L,
        new Packet(EndlessRiftSessionService.OP_RIFT_PROGRESS, new PacketWriter().u32(1).u8(1).toByteArray()));
    check(queryLong(db, "SELECT max_cleared_floor FROM rift_sessions WHERE character_id=103") == 2L,
        "Run 1 persisted max_cleared_floor=2");
    Packet exitRun1 = rift.handlePacket(db, 103L,
        new Packet(EndlessRiftSessionService.OP_RIFT_EXIT, new byte[0]));
    check(new PacketReader(exitRun1.body()).u32() == 0L, "Run 1 exit succeeded");

    rift.handlePacket(db, 103L,
        new Packet(EndlessRiftSessionService.OP_RIFT_ENTER, new PacketWriter().u64(66666L).toByteArray()));
    check(queryLong(db, "SELECT max_cleared_floor FROM rift_sessions WHERE character_id=103") == 0L,
        "New run must reset persisted max_cleared_floor to 0");
    rift.disconnectSession(103L);
    var resumedRun2 = rift.resumeRun(db, 103L).orElseThrow();
    check(resumedRun2.floor() == 1, "Resumed run 2 starts on floor 1");
    var blockedReward = rift.claimReward(db, 103L, 2);
    check(!blockedReward.claimed() && !blockedReward.alreadyClaimed(),
        "New run on floor 1 must not claim floor 2 reward after disconnect resume");
  }

  private static void verifyDisconnectAutoResumeStatusAndExit(
      Database db, EndlessRiftSessionService rift) throws Exception {
    rift.handlePacket(db, 103L,
        new Packet(EndlessRiftSessionService.OP_RIFT_PROGRESS, new PacketWriter().u32(2).u8(1).toByteArray()));
    rift.disconnectSession(103L);
    Packet statusAfterDisconnect = rift.handlePacket(db, 103L,
        new Packet(EndlessRiftSessionService.OP_RIFT_STATUS, new byte[0]));
    PacketReader statusReader = new PacketReader(statusAfterDisconnect.body());
    check(statusReader.u32() == 0L && statusReader.u32() == 2L,
        "OP_RIFT_STATUS must auto-resume active session after disconnect");

    rift.disconnectSession(103L);
    Packet exitAfterDisconnect = rift.handlePacket(db, 103L,
        new Packet(EndlessRiftSessionService.OP_RIFT_EXIT, new byte[0]));
    PacketReader exitReader = new PacketReader(exitAfterDisconnect.body());
    check(exitReader.u32() == 0L && exitReader.u32() == 1L,
        "OP_RIFT_EXIT must auto-resume and return cleared floor count after disconnect");
    check(queryLong(db, "SELECT active FROM rift_sessions WHERE character_id=103") == 0L,
        "OP_RIFT_EXIT after disconnect must mark DB session active=0");
    check(rift.resumeRun(db, 103L).isEmpty(), "Exited session must not resume");
    Packet statusAfterExit = rift.handlePacket(db, 103L,
        new Packet(EndlessRiftSessionService.OP_RIFT_STATUS, new byte[0]));
    check(new PacketReader(statusAfterExit.body()).u32() == 1L,
        "OP_RIFT_STATUS after exit must return status 1");
  }

  private static void verifyExplicitWeekAndAtomicBlessingWrite(
      Database db, EndlessRiftSessionService rift) throws Exception {
    Packet enterWithWeek = rift.handlePacket(db, 103L,
        new Packet(EndlessRiftSessionService.OP_RIFT_ENTER,
            new PacketWriter().u64(77777L).u64(3001L).toByteArray()));
    check(new PacketReader(enterWithWeek.body()).u32() == 0L, "OP_RIFT_ENTER with explicit weekId succeeded");
    check(queryLong(db, "SELECT week_id FROM rift_sessions WHERE character_id=103") == 3001L,
        "OP_RIFT_ENTER with explicit weekId must persist week_id=3001");
    check(rift.currentAffixes(103L).equals(EndlessRiftSessionService.resolveAffixes(3001L, 77777L, 1)),
        "OP_RIFT_ENTER with explicit weekId must drive affix resolution");

    rift.handlePacket(db, 103L,
        new Packet(EndlessRiftSessionService.OP_RIFT_PROGRESS, new PacketWriter().u32(0).u8(1).toByteArray()));
    List<String> pendingBefore = rift.pendingBlessingChoices(103L);
    check(pendingBefore.size() == 3, "Expected 3 pending blessings before DB failure test");
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("CREATE TRIGGER rift_fail_blessing BEFORE INSERT ON rift_session_blessings"
          + " BEGIN SELECT RAISE(ABORT,'blessing store offline'); END");
    }
    boolean blessingWriteFailed = false;
    try {
      rift.chooseBlessing(db, 103L, pendingBefore.getFirst());
    } catch (IllegalStateException expected) {
      blessingWriteFailed = true;
    } finally {
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute("DROP TRIGGER IF EXISTS rift_fail_blessing");
      }
    }
    check(blessingWriteFailed, "Blessing DB trigger failure must throw IllegalStateException");
    check(rift.ownedBlessings(103L).isEmpty(), "Failed blessing write must not mutate ownedBlessings");
    check(rift.pendingBlessingChoices(103L).equals(pendingBefore),
        "Failed blessing write must keep pendingBlessings intact");
    check(queryLong(db, "SELECT count(*) FROM rift_session_blessings WHERE character_id=103") == 0L,
        "Failed blessing write must not persist blessing row");

    List<String> ownedAfterRetry = rift.chooseBlessing(db, 103L, pendingBefore.getFirst());
    check(ownedAfterRetry.equals(List.of(pendingBefore.getFirst()))
        && rift.pendingBlessingChoices(103L).isEmpty(),
        "Blessing retry after DB recovery succeeds and clears pending offer");
    check(queryLong(db, "SELECT count(*) FROM rift_session_blessings WHERE character_id=103") == 1L,
        "Blessing retry persisted exactly one row");
  }

  private static void testBossAvatarPhasesMechanicsAndQuota() {
    var def = new BossAvatarEncounterService.RoleCombatDefinition(
        "Boss_Test", Map.of("ROLE_ATTACKER_NEAR", "BossSlash", "ROLE_DEFENDER_NEAR", "BossGuard"));
    var svc = BossAvatarEncounterService.fromDefinitions(Map.of("Boss_Test", def));

    // Solo vs multiplayer scaling
    var solo = BossAvatarEncounterService.scalingFor(1);
    var quad = BossAvatarEncounterService.scalingFor(4);
    check(solo.soloMode() && solo.hpMultiplier() == 1.0 && solo.damageMultiplier() == 1.0,
        "Solo scaling must be 1.0x");
    check(!quad.soloMode() && Math.abs(quad.hpMultiplier() - 2.95) < 1e-9 && quad.damageMultiplier() > 1.0,
        "4-player scaling must scale HP and damage");

    // Invalid parameters must not consume daily attempts
    boolean badParams = false;
    try {
      svc.startTrackedEncounter("", "Boss_Test", 101L, 1, 1000.0, "2026-12-28");
    } catch (IllegalArgumentException expected) {
      badParams = true;
    }
    check(badParams && svc.remainingAttempts(101L, "Boss_Test", "2026-12-28") == 3,
        "Blank sessionId must not consume daily attempt");
    badParams = false;
    try {
      svc.startTrackedEncounter("sess-bad", "Boss_Test", 101L, 0, -5.0, "2026-12-28");
    } catch (IllegalArgumentException expected) {
      badParams = true;
    }
    check(badParams && svc.remainingAttempts(null, 101L, "Boss_Test", "2026-12-28") == 3,
        "Invalid challengerCount/HP must not consume daily attempt and db==null falls back");

    // Multi-phase HP thresholds & mechanic state machine
    var s = svc.startTrackedEncounter("sess-a", "Boss_Test", 101L, 1, 1000.0, "2026-12-28");
    check(s.phase() == BossAvatarEncounterService.BossPhase.PHASE_1_NORMAL
        && s.mechanic() == BossAvatarEncounterService.PhaseMechanic.STANDARD_ASSAULT,
        "Initial phase 1 and standard assault");
    check(svc.remainingAttempts(101L, "Boss_Test", "2026-12-28") == 2, "Attempt count decremented");

    // Illegal mechanic in Phase 1 rejected
    boolean badMech = false;
    try {
      svc.transitionMechanic(s, BossAvatarEncounterService.PhaseMechanic.BERSERK_BARRAGE);
    } catch (IllegalStateException expected) {
      badMech = true;
    }
    check(badMech, "BERSERK_BARRAGE must be rejected in Phase 1");

    // Drop to 65% HP -> Phase 2
    s = svc.applyDamage(s, 350.0, 0.0);
    check(s.phase() == BossAvatarEncounterService.BossPhase.PHASE_2_PRESSURE
        && s.mechanic() == BossAvatarEncounterService.PhaseMechanic.SHIELD_SURGE && !s.enraged(),
        "HP <= 70% triggers PHASE_2_PRESSURE and SHIELD_SURGE");
    s = svc.transitionMechanic(s, BossAvatarEncounterService.PhaseMechanic.STANDARD_ASSAULT);
    check(s.mechanic() == BossAvatarEncounterService.PhaseMechanic.STANDARD_ASSAULT,
        "Legal Phase 2 mechanic transition succeeded");

    // Same-phase hit (65% -> 60% HP) must preserve manually transitioned mechanic
    s = svc.applyDamage(s, 50.0, 0.0);
    check(s.phase() == BossAvatarEncounterService.BossPhase.PHASE_2_PRESSURE
        && s.mechanic() == BossAvatarEncounterService.PhaseMechanic.STANDARD_ASSAULT,
        "Same-phase damage must preserve manually transitioned mechanic");

    // Drop to 30% HP -> Phase 3 Enraged
    s = svc.applyDamage(s, 300.0, 0.0);
    check(s.phase() == BossAvatarEncounterService.BossPhase.PHASE_3_ENRAGED
        && s.mechanic() == BossAvatarEncounterService.PhaseMechanic.BERSERK_BARRAGE && s.enraged(),
        "HP <= 40% triggers PHASE_3_ENRAGED and BERSERK_BARRAGE");

    // Active encounter cannot claim reward
    check(!svc.claimEncounterReward(s, 101L).claimed(), "Active encounter cannot claim reward");

    // Defeat boss -> claim reward once, dedup second claim, reject unrelated player above challengerCount
    s = svc.applyDamage(s, 500.0, 300.0);
    check(!s.active() && s.phase() == BossAvatarEncounterService.BossPhase.DEFEATED
        && s.mechanic() == BossAvatarEncounterService.PhaseMechanic.TERMINATED,
        "Lethal hit transitions to DEFEATED / TERMINATED");
    var r1 = svc.claimEncounterReward(s, 101L);
    var r2 = svc.claimEncounterReward(s, 101L);
    var rOther = svc.claimEncounterReward(null, s, 202L);
    check(r1.claimed() && r1.gold() > 0 && r1.tokens() == 2, "First defeat reward claimed");
    check(!r2.claimed() && r2.alreadyClaimed() && r2.gold() == 0, "Duplicate reward claim deduplicated");
    check(!rOther.claimed() && !rOther.alreadyClaimed() && rOther.gold() == 0,
        "Solo defeated session must reject second unrelated claimant");

    // Abandoned encounter cannot claim reward
    var ab = svc.startTrackedEncounter(null, "sess-b", "Boss_Test", 101L, 2, 1000.0, "2026-12-28");
    ab = svc.endEncounter(ab);
    check(ab.phase() == BossAvatarEncounterService.BossPhase.ABANDONED
        && !svc.claimEncounterReward(ab, 101L).claimed(), "Abandoned encounter cannot claim reward");

    // Quota exhaustion on 4th attempt
    svc.startTrackedEncounter("sess-c", "Boss_Test", 101L, 1, 1000.0, "2026-12-28");
    check(svc.remainingAttempts(101L, "Boss_Test", "2026-12-28") == 0, "Zero attempts remaining");
    boolean quotaBlocked = false;
    try {
      svc.startTrackedEncounter("sess-d", "Boss_Test", 101L, 1, 1000.0, "2026-12-28");
    } catch (IllegalStateException expected) {
      quotaBlocked = true;
    }
    check(quotaBlocked, "4th daily attempt must be rejected");
  }

  private static void testBossAvatarPersistenceAndGuards(String dbPath) throws Exception {
    var def = new BossAvatarEncounterService.RoleCombatDefinition(
        "Boss_Test", Map.of("ROLE_ATTACKER_NEAR", "BossSlash"));
    var svc1 = BossAvatarEncounterService.fromDefinitions(Map.of("Boss_Test", def));
    BossAvatarEncounterService.AvatarSession defeatedSolo;
    try (Database db1 = new Database(dbPath, new SoloBalance(true, 0, 0, 0, 1, 150, 0))) {
      boolean badRejected = false;
      try {
        svc1.startTrackedEncounter(db1, " ", "Boss_Test", 101L, 1, 1000.0, "2026-12-29");
      } catch (IllegalArgumentException expected) {
        badRejected = true;
      }
      check(badRejected && svc1.remainingAttempts(db1, 101L, "Boss_Test", "2026-12-29") == 3,
          "DB tracked encounter invalid params must not consume daily attempt");

      var s1 = svc1.startTrackedEncounter(db1, "sess-db-1", "Boss_Test", 101L, 1, 1000.0, "2026-12-29");
      defeatedSolo = svc1.applyDamage(s1, 1200.0, 300.0);
      var c1 = svc1.claimEncounterReward(db1, defeatedSolo, 101L);
      check(c1.claimed() && c1.gold() == 500 && c1.tokens() == 2, "DB solo reward claim succeeded");
      var cOther = svc1.claimEncounterReward(db1, defeatedSolo, 102L);
      check(!cOther.claimed() && !cOther.alreadyClaimed(),
          "DB solo reward rejects unrelated player above challengerCount");

      var s2 = svc1.startTrackedEncounter(db1, "sess-db-2", "Boss_Test", 101L, 2, 1000.0, "2026-12-29");
      var abandoned = svc1.endEncounter(s2);
      var cAb = svc1.claimEncounterReward(db1, abandoned, 101L);
      check(!cAb.claimed() && !cAb.alreadyClaimed(), "DB abandoned encounter rejects reward claim");
      check(svc1.remainingAttempts(db1, 101L, "Boss_Test", "2026-12-29") == 1,
          "DB remaining attempts persisted at 1");
    }

    // New service instance connected to the same SQLite file simulates server restart
    var svc2 = BossAvatarEncounterService.fromDefinitions(Map.of("Boss_Test", def));
    try (Database db2 = new Database(dbPath, new SoloBalance(true, 0, 0, 0, 1, 150, 0))) {
      check(svc2.remainingAttempts(db2, 101L, "Boss_Test", "2026-12-29") == 1,
          "Restarted service observes persisted remaining attempts");
      var dupAfterRestart = svc2.claimEncounterReward(db2, defeatedSolo, 101L);
      check(!dupAfterRestart.claimed() && dupAfterRestart.alreadyClaimed(),
          "Restarted service deduplicates already-claimed reward");
      var capAfterRestart = svc2.claimEncounterReward(db2, defeatedSolo, 102L);
      check(!capAfterRestart.claimed() && !capAfterRestart.alreadyClaimed(),
          "Restarted service enforces challengerCount reward cap");

      svc2.startTrackedEncounter(db2, "sess-db-3", "Boss_Test", 101L, 1, 1000.0, "2026-12-29");
      check(svc2.remainingAttempts(db2, 101L, "Boss_Test", "2026-12-29") == 0,
          "3rd persisted attempt exhausts quota");
      boolean fourthBlocked = false;
      try {
        svc2.startTrackedEncounter(db2, "sess-db-4", "Boss_Test", 101L, 1, 1000.0, "2026-12-29");
      } catch (IllegalStateException expected) {
        fourthBlocked = true;
      }
      check(fourthBlocked, "4th persisted attempt blocked across restart");

      // Concurrent attempts must never exceed MAX_DAILY_ATTEMPTS
      int workers = 8;
      CountDownLatch startGate = new CountDownLatch(1);
      AtomicInteger okCount = new AtomicInteger();
      AtomicInteger blockedCount = new AtomicInteger();
      ExecutorService pool = Executors.newFixedThreadPool(workers);
      try {
        for (int i = 0; i < workers; i++) {
          int idx = i;
          pool.submit(() -> {
            try {
              startGate.await();
              svc2.startTrackedEncounter(
                  db2, "sess-conc-" + idx, "Boss_Test", 303L, 1, 1000.0, "2026-12-29");
              okCount.incrementAndGet();
            } catch (IllegalStateException limitReached) {
              blockedCount.incrementAndGet();
            } catch (InterruptedException interrupted) {
              Thread.currentThread().interrupt();
            }
          });
        }
        startGate.countDown();
        pool.shutdown();
        check(pool.awaitTermination(15, TimeUnit.SECONDS), "Concurrency pool finished");
      } finally {
        pool.shutdownNow();
      }
      check(okCount.get() == BossAvatarEncounterService.MAX_DAILY_ATTEMPTS
          && blockedCount.get() == workers - BossAvatarEncounterService.MAX_DAILY_ATTEMPTS
          && svc2.remainingAttempts(db2, 303L, "Boss_Test", "2026-12-29") == 0,
          "Concurrent DB tracked encounters must cap strictly at MAX_DAILY_ATTEMPTS");
    }
  }

  private static void testCrossLevelBalanceBoundaries() {
    var zeroSrc = new CrossLevelBalanceEngine.LevelCurve(
        15, 0.0, -5.0, Double.NaN, 100.0, 10.0, 1.0, 1.0, 0.0, 0.0, 1.0, 1.0, 0.01, 0.01);
    var hugeDst = new CrossLevelBalanceEngine.LevelCurve(
        75, 1_000_000.0, 50_000.0, 900_000.0, 50_000.0, 900.0, 1.0, 1.0, 0.0, 0.0, 1.0, 1.0, 99.0, 99.0);
    var engine = CrossLevelBalanceEngine.fromCurves(Map.of(15, zeroSrc, 75, hugeDst));

    // Safe ratio guards zero/negative/NaN divisors
    check(CrossLevelBalanceEngine.safeRatio(100.0, 0.0, 0.05, 35.0) == 1.0, "Div-by-zero falls back to 1.0");
    check(CrossLevelBalanceEngine.safeRatio(100.0, -5.0, 0.10, 10.0) == 1.0, "Negative divisor falls back to 1.0");
    check(CrossLevelBalanceEngine.safeRatio(Double.NaN, 10.0, 0.10, 10.0) == 1.0, "NaN falls back to 1.0");

    // Extreme level gaps + negative/NaN base stats + unclamped speed curves
    var scaled = engine.scaleMember(
        77L, Integer.MIN_VALUE, Integer.MAX_VALUE, -100.0, Double.NaN, 1000.0, 500.0, 50.0, 1.0, 1.0);
    check(scaled.anchorLevel() == CrossLevelBalanceEngine.MAX_LEVEL, "Anchor level clamped to MAX_LEVEL");
    check(scaled.dropProtected(), "Overflow-safe extreme level diff enables drop protection");
    check(scaled.attackPower() == 0.0 && scaled.armor() == 0.0, "Negative/NaN base stats sanitized to 0");
    check(Double.isFinite(scaled.maxHp()) && scaled.maxHp() > 0.0, "Scaled HP finite and positive");
    check(scaled.attackSpeed() <= 2.0 && scaled.attackSpeed() >= 0.5, "Attack speed ratio clamped");
    check(scaled.moveSpeed() <= 2.0 && scaled.moveSpeed() >= 0.5, "Move speed ratio clamped");
    check(scaled.contributionWeight() >= 0.35 && scaled.contributionWeight() <= 1.50, "Weight bounded");

    // Both Lv1 and Lv10 clamp to MIN_LEVEL (15): 1.0x scaling must not enable drop protection
    var clampedSame = engine.scaleMember(78L, 1, 10, 100.0, 50.0, 1000.0, 500.0, 50.0, 1.0, 1.0);
    check(clampedSame.anchorLevel() == CrossLevelBalanceEngine.MIN_LEVEL,
        "Lv10 anchor clamped to MIN_LEVEL");
    check(!clampedSame.dropProtected(),
        "Lv1->Lv10 double-clamped to Lv15 must not enable drop protection");
  }

  private static void testStyleDirectorDecayAndCaps() {
    var style = new StyleDirectorEngine();
    var empty = style.evaluateStyle(null, 5, 5, 5);
    check(empty.score() == 0.0 && empty.rank() == StyleDirectorEngine.StyleRank.D, "Null skills -> D/0");

    var capped = style.evaluateStyle(
        List.of(1, 2, 3, 4, 5, 6, 7, 8), Integer.MAX_VALUE, Integer.MAX_VALUE, Integer.MAX_VALUE);
    check(capped.score() == StyleDirectorEngine.MAX_SCORE
        && capped.rank() == StyleDirectorEngine.StyleRank.SSS, "Score strictly capped at 100.0");

    // Within grace window: no decay
    var grace = style.applyDecay(capped, StyleDirectorEngine.DECAY_GRACE_MS);
    check(grace.score() == StyleDirectorEngine.MAX_SCORE, "No decay within grace period");

    // Beyond grace window: decays monotonically and downgrades rank
    var midDecay = style.applyDecay(capped, 4500L);
    check(midDecay.score() < capped.score() && midDecay.score() > 0.0
        && midDecay.rank().ordinal() < StyleDirectorEngine.StyleRank.SSS.ordinal(),
        "Score decays and rank downgrades after idle");

    var fullDecay = style.applyDecay(capped, 60_000L);
    check(fullDecay.score() == 0.0 && fullDecay.rank() == StyleDirectorEngine.StyleRank.D,
        "Score floors cleanly at 0.0 / D");

    var hit = style.applyDamagePenalty(capped, 25.0);
    check(hit.score() == 75.0 && hit.rank() == StyleDirectorEngine.StyleRank.S,
        "Damage penalty deducts and re-ranks");

    // Null elements inside recentSkillIds must not NPE
    var withNulls = style.evaluateStyle(Arrays.asList(1, null, 2), 0, 0, 0);
    check(Double.isFinite(withNulls.score()) && withNulls.distinctSkills() == 2,
        "Skill list containing null skips null without NPE and yields finite score");
    var allNulls = style.evaluateStyle(Arrays.asList(null, null), 5, 5, 5);
    check(allNulls.score() == 0.0 && allNulls.rank() == StyleDirectorEngine.StyleRank.D
        && allNulls.distinctSkills() == 0, "All-null skill list safely returns D/0");

    // SDF distance rejects null hazard, NaN/Inf coordinates, and negative radii
    var validCircle = new StyleDirectorEngine.TelegraphHazard(
        StyleDirectorEngine.SdfShape.CIRCLE, 0.0, 0.0, 1.0, 0.0, 5.0, 0.0, 0.0);
    checkThrowsIae(() -> style.evaluateSdfDistance(validCircle, Double.NaN, 0.0),
        "evaluateSdfDistance must reject NaN coordinates");
    checkThrowsIae(() -> style.evaluateSdfDistance(null, 0.0, 0.0),
        "evaluateSdfDistance must reject null hazard");
    var negRadius = new StyleDirectorEngine.TelegraphHazard(
        StyleDirectorEngine.SdfShape.CIRCLE, 0.0, 0.0, 1.0, 0.0, -1.0, 0.0, 0.0);
    checkThrowsIae(() -> style.evaluateSdfDistance(negRadius, 0.0, 0.0),
        "evaluateSdfDistance must reject negative outerRadius");
  }

  private static void testBlackboxCapacityAndReadOnlyReplay() {
    var bb = new TimeTravelBlackboxService(16, 3);
    for (long t = 1; t <= 40; t++) {
      bb.record("s1", new TimeTravelBlackboxService.TickFrame(t, t, 0.0, 1000, 5000 - (int) t, (int) t, t * 7));
    }
    check(bb.frameCount("s1") == 16, "Per-session ring buffer caps at 16 frames");
    var tape1 = bb.exportGhostTape("s1");
    check(TimeTravelBlackboxService.verifyTapeConsistency(tape1)
        && tape1.startTick() == 25L && tape1.endTick() == 40L,
        "Oldest frames evicted cleanly and tape consistent");

    // Read-only replay isolation from live mutations
    var replay = bb.openReadOnlyReplay("s1");
    long origDigest = replay.digest();
    bb.rewind("s1", 30L);
    bb.record("s1", new TimeTravelBlackboxService.TickFrame(31L, 99.0, 99.0, 1, 1, 999, 999L));
    check(replay.size() == 16 && replay.frameAtOrBefore(40L).tick() == 40L
        && replay.digest() == origDigest,
        "ReadOnlyReplay remains immutable and consistent after live rewind/record");

    // Global session capacity cap (maxSessions = 3)
    bb.record("s2", new TimeTravelBlackboxService.TickFrame(1L, 0, 0, 100, 100, 1, 1L));
    bb.record("s3", new TimeTravelBlackboxService.TickFrame(1L, 0, 0, 100, 100, 1, 2L));
    bb.record("s4", new TimeTravelBlackboxService.TickFrame(1L, 0, 0, 100, 100, 1, 3L));
    check(bb.sessionCount() == 3, "Global session count capped at maxSessions=3");
    boolean s1Evicted = false;
    try {
      bb.exportGhostTape("s1");
    } catch (IllegalStateException expected) {
      s1Evicted = true;
    }
    check(s1Evicted, "Oldest session s1 evicted when capacity exceeded");

    // Corrupted tape rejected by consistency verifier
    var badTape = new TimeTravelBlackboxService.GhostTape("bad", 10L, 5L, List.of(
        new TimeTravelBlackboxService.TickFrame(10L, 0, 0, 1, 1, 0, 0),
        new TimeTravelBlackboxService.TickFrame(5L, 0, 0, 1, 1, 0, 0)));
    check(!TimeTravelBlackboxService.verifyTapeConsistency(badTape),
        "Non-monotonic tape rejected by verifyTapeConsistency");

    // Tape containing null elements returns false instead of throwing NPE
    var nullElemTape = new TimeTravelBlackboxService.GhostTape("null-elem", 1L, 3L, Arrays.asList(
        new TimeTravelBlackboxService.TickFrame(1L, 0, 0, 1, 1, 0, 0),
        null,
        new TimeTravelBlackboxService.TickFrame(3L, 0, 0, 1, 1, 0, 0)));
    check(!TimeTravelBlackboxService.verifyTapeConsistency(nullElemTape),
        "Tape containing null frame must return false without NPE");

    // record rejects NaN/Infinity coordinates and negative HP, while allowing 0 HP and negative finite coords
    checkThrowsIae(() -> bb.record("s2",
        new TimeTravelBlackboxService.TickFrame(2L, Double.NaN, 0.0, 100, 100, 0, 0L)),
        "record must reject NaN coordinates");
    checkThrowsIae(() -> bb.record("s2",
        new TimeTravelBlackboxService.TickFrame(2L, 0.0, Double.POSITIVE_INFINITY, 100, 100, 0, 0L)),
        "record must reject Infinity coordinates");
    checkThrowsIae(() -> bb.record("s2",
        new TimeTravelBlackboxService.TickFrame(2L, 0.0, 0.0, -1, 100, 0, 0L)),
        "record must reject negative HP");

    bb.record("s2", new TimeTravelBlackboxService.TickFrame(2L, -12.5, -3.25, 0, 0, 0, 0L));
    check(bb.frameCount("s2") == 2, "record allows 0 HP and valid negative coordinates");
  }

  private static void testEndlessRiftOnlineTimeout(Database db) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("INSERT OR IGNORE INTO game_character(id,account_id,name,level,gold) VALUES"
          + " (601,601,'TimeoutMoveHero',70,10000),(602,602,'TimeoutProgressHero',70,10000),"
          + " (603,603,'TimeoutRewardHero',70,10000),(604,604,'TimeoutReenterHero',70,10000),"
          + " (605,605,'TimeoutDbFailHero',70,10000)");
    }
    EndlessRiftSessionService rift = new EndlessRiftSessionService();
    verifyOnlineTimeoutMoveAndProgressDb(db, rift);
    verifyOnlineTimeoutBlessingDeathRewardDb(db, rift);
    verifyOnlineTimeoutReenterSeedLockAndStatusDb(db, rift);
    verifyOnlineTimeoutDbFailureStillEvictsMemory(db, rift);
    verifyOnlineTimeoutInMemoryDirectCalls(rift);
  }

  private static void verifyOnlineTimeoutMoveAndProgressDb(
      Database db, EndlessRiftSessionService rift) throws Exception {
    // 1) OP_RIFT_MOVE blocked and closed in DB when remainingMs == 0
    Packet enterMove = rift.handleEnter(db, 601L, 71001L, 5001L);
    check(new PacketReader(enterMove.body()).u32() == 0L, "Char 601 enter succeeded");
    var stMove = rift.resumeRun(db, 601L).orElseThrow();
    int openDir = Integer.numberOfTrailingZeros(stMove.doorMasks()[0] & 0x0F);
    expireInMemorySession(rift, 601L, true);
    check(rift.remainingMs(601L) == 0L, "remainingMs snapshot reports 0 without mutating DB");
    check(queryLong(db, "SELECT active FROM rift_sessions WHERE character_id=601") == 1L,
        "remainingMs must stay read-only and not write DB");

    Packet moveResp = rift.handleMove(db, 601L, openDir);
    check(new PacketReader(moveResp.body()).u32() == 1L, "Timed-out OP_RIFT_MOVE must return status 1");
    assertClosedInDbAndMemory(db, rift, 601L);

    // 2) OP_RIFT_PROGRESS blocked when lastUpdatedAt exceeded DEFAULT_RUN_DURATION_MS
    Packet enterProg = rift.handleEnter(db, 602L, 71002L, 5001L);
    check(new PacketReader(enterProg.body()).u32() == 0L, "Char 602 enter succeeded");
    walkToBossForTimeoutTest(rift, db, 602L);
    expireInMemorySession(rift, 602L, false);

    Packet progResp = rift.handleProgressFloor(db, 602L, 0, true);
    check(new PacketReader(progResp.body()).u32() == 1L, "Timed-out OP_RIFT_PROGRESS must return status 1");
    check(queryLong(db, "SELECT current_floor FROM rift_sessions WHERE character_id=602") == 1L
        && queryLong(db, "SELECT max_cleared_floor FROM rift_sessions WHERE character_id=602") == 0L,
        "Timed-out OP_RIFT_PROGRESS must not advance floor");
    check(queryText(db, "SELECT pending_blessings FROM rift_sessions WHERE character_id=602").isEmpty(),
        "Timed-out OP_RIFT_PROGRESS must not grant pending blessings");
    assertClosedInDbAndMemory(db, rift, 602L);
  }

  private static void verifyOnlineTimeoutBlessingDeathRewardDb(
      Database db, EndlessRiftSessionService rift) throws Exception {
    // Clear floor 1 legally so pendingBlessings & maxClearedFloor=1 exist, then expire online.
    Packet enter = rift.handleEnter(db, 603L, 71003L, 5001L);
    check(new PacketReader(enter.body()).u32() == 0L, "Char 603 enter succeeded");
    walkToBossForTimeoutTest(rift, db, 603L);
    Packet clear1 = rift.handleProgressFloor(db, 603L, 1, true);
    check(new PacketReader(clear1.body()).u32() == 0L, "Char 603 floor 1 clear succeeded");
    String pendingPick = rift.pendingBlessingChoices(603L).getFirst();

    // Expire and verify chooseBlessing throws IllegalStateException and closes session
    expireInMemorySession(rift, 603L, false);
    checkThrowsIse(() -> rift.chooseBlessing(db, 603L, pendingPick),
        "Timed-out chooseBlessing must throw IllegalStateException");
    check(queryLong(db, "SELECT count(*) FROM rift_session_blessings WHERE character_id=603") == 0L,
        "Timed-out chooseBlessing must not persist blessing");
    assertClosedInDbAndMemory(db, rift, 603L);

    // Start another run, clear floor 1, expire, and verify claimReward & handleClaimReward reject
    Packet enter2 = rift.handleEnter(db, 603L, 71004L, 5001L);
    check(new PacketReader(enter2.body()).u32() == 0L, "Char 603 re-enter succeeded");
    walkToBossForTimeoutTest(rift, db, 603L);
    check(new PacketReader(rift.handleProgressFloor(db, 603L, 0, true).body()).u32() == 0L,
        "Char 603 second run floor 1 clear succeeded");
    long goldBefore = queryLong(db, "SELECT gold FROM game_character WHERE id=603");
    expireInMemorySession(rift, 603L, true);

    Packet claimPkt = rift.handleClaimReward(db, 603L, 1);
    check(new PacketReader(claimPkt.body()).u32() == 1L, "Timed-out OP_RIFT_CLAIM_REWARD must return status 1");
    var directClaim = rift.claimReward(db, 603L, 1);
    check(!directClaim.claimed() && !directClaim.alreadyClaimed(),
        "Timed-out claimReward must return claimed=false");
    check(queryLong(db, "SELECT gold FROM game_character WHERE id=603") == goldBefore,
        "Timed-out claimReward must not credit gold");
    check(queryLong(db, "SELECT count(*) FROM rift_reward_claims WHERE character_id=603") == 0L,
        "Timed-out claimReward must not write rift_reward_claims");
    check(queryLong(db, "SELECT count(*) FROM rift_leaderboard WHERE character_id=603") == 0L,
        "Timed-out claimReward must not write rift_leaderboard");
    assertClosedInDbAndMemory(db, rift, 603L);

    // Verify recordDeath throws IllegalStateException and closes session on timeout
    check(new PacketReader(rift.handleEnter(db, 603L, 71005L, 5001L).body()).u32() == 0L,
        "Char 603 third run enter succeeded");
    expireInMemorySession(rift, 603L, false);
    checkThrowsIse(() -> rift.recordDeath(db, 603L),
        "Timed-out recordDeath must throw IllegalStateException");
    assertClosedInDbAndMemory(db, rift, 603L);
  }

  private static void verifyOnlineTimeoutReenterSeedLockAndStatusDb(
      Database db, EndlessRiftSessionService rift) throws Exception {
    // Uncleared run (maxClearedFloor==0) times out online -> OP_RIFT_ENTER same week locks seed
    Packet enter1 = rift.handleEnter(db, 604L, 88001L, 5002L);
    check(new PacketReader(enter1.body()).u32() == 0L, "Char 604 enter succeeded");
    long initialSeed = queryLong(db, "SELECT seed FROM rift_sessions WHERE character_id=604");
    expireInMemorySession(rift, 604L, false);

    // Direct re-enter without prior move/status must expire old session and open new run with locked seed
    Packet reenterSameWeek = rift.handleEnter(db, 604L, 99002L, 5002L);
    check(new PacketReader(reenterSameWeek.body()).u32() == 0L, "Char 604 re-enter after timeout succeeded");
    check(queryLong(db, "SELECT seed FROM rift_sessions WHERE character_id=604") == initialSeed,
        "Uncleared timed-out run must keep locked seed on same-week re-enter");
    check(rift.remainingMs(604L) > EndlessRiftSessionService.DEFAULT_RUN_DURATION_MS - 30_000L,
        "Re-entered run after timeout must have fresh remainingMs");

    // Verify OP_RIFT_STATUS directly expires timed-out in-memory session and updates DB
    expireInMemorySession(rift, 604L, true);
    Packet status = rift.handleQueryStatus(db, 604L);
    check(new PacketReader(status.body()).u32() == 1L, "Timed-out OP_RIFT_STATUS must return status 1");
    assertClosedInDbAndMemory(db, rift, 604L);
  }

  private static void verifyOnlineTimeoutDbFailureStillEvictsMemory(
      Database db, EndlessRiftSessionService rift) throws Exception {
    check(new PacketReader(rift.handleEnter(db, 605L, 71006L, 5001L).body()).u32() == 0L,
        "Char 605 enter succeeded");
    var st = rift.resumeRun(db, 605L).orElseThrow();
    int openDir = Integer.numberOfTrailingZeros(st.doorMasks()[0] & 0x0F);
    expireInMemorySession(rift, 605L, true);

    try (Connection conn = db.open(); Statement s = conn.createStatement()) {
      s.execute("CREATE TRIGGER rift_fail_timeout_update BEFORE UPDATE ON rift_sessions"
          + " BEGIN SELECT RAISE(ABORT,'timeout db write offline'); END");
    }
    Packet moveWhileDbDown;
    try {
      moveWhileDbDown = rift.handleMove(db, 605L, openDir);
    } finally {
      try (Connection conn = db.open(); Statement s = conn.createStatement()) {
        s.execute("DROP TRIGGER IF EXISTS rift_fail_timeout_update");
      }
    }
    check(new PacketReader(moveWhileDbDown.body()).u32() == 1L,
        "Timeout DB failure in handleMove must still return status 1");
    checkThrowsIse(() -> rift.floorPhase(605L),
        "Expired session must be evicted from memory even when DB timeout write fails");
  }

  private static void verifyOnlineTimeoutInMemoryDirectCalls(EndlessRiftSessionService rift) throws Exception {
    // 1) moveDirection throws ISE & evicts
    var s1 = rift.startRun(9601L, 12345L, 5003L);
    int openDir = Integer.numberOfTrailingZeros(s1.doorMasks()[0] & 0x0F);
    expireInMemorySession(rift, 9601L, true);
    checkThrowsIse(() -> rift.moveDirection(9601L, openDir),
        "In-memory timed-out moveDirection must throw IllegalStateException");
    check(rift.resumeRun(null, 9601L).isEmpty(), "In-memory timed-out session must not resume");

    // 2) observePlayerDodgeAndAdvance throws ISE & does not advance
    var s2 = rift.startRun(9602L, 12346L, 5003L);
    for (int dir : shortestPathForTimeoutTest(s2.doorMasks(), s2.currentCell(), s2.bossCell())) {
      rift.moveDirection(9602L, dir);
    }
    expireInMemorySession(rift, 9602L, false);
    checkThrowsIse(() -> rift.observePlayerDodgeAndAdvance(9602L, 0, true),
        "In-memory timed-out observePlayerDodgeAndAdvance must throw IllegalStateException");
    check(new PacketReader(rift.handleQueryStatus(9602L).body()).u32() == 1L,
        "In-memory timed-out status must return 1");

    // 3) recordDeath, chooseBlessing, claimReward in pure memory mode
    var s3 = rift.startRun(9603L, 12347L, 5003L);
    for (int dir : shortestPathForTimeoutTest(s3.doorMasks(), s3.currentCell(), s3.bossCell())) {
      rift.moveDirection(9603L, dir);
    }
    rift.observePlayerDodgeAndAdvance(9603L, 0, true);
    String pick = rift.pendingBlessingChoices(9603L).getFirst();
    expireInMemorySession(rift, 9603L, true);
    checkThrowsIse(() -> rift.chooseBlessing(null, 9603L, pick),
        "In-memory timed-out chooseBlessing must throw IllegalStateException");

    rift.startRun(9604L, 12348L, 5003L);
    expireInMemorySession(rift, 9604L, false);
    checkThrowsIse(() -> rift.recordDeath(9604L),
        "In-memory timed-out recordDeath must throw IllegalStateException");

    var s5 = rift.startRun(9605L, 12349L, 5003L);
    for (int dir : shortestPathForTimeoutTest(s5.doorMasks(), s5.currentCell(), s5.bossCell())) {
      rift.moveDirection(9605L, dir);
    }
    rift.observePlayerDodgeAndAdvance(9605L, 0, true);
    expireInMemorySession(rift, 9605L, true);
    var memClaim = rift.claimReward(null, 9605L, 1);
    check(!memClaim.claimed() && !memClaim.alreadyClaimed(),
        "In-memory timed-out claimReward must return claimed=false");
  }

  private static void assertClosedInDbAndMemory(
      Database db, EndlessRiftSessionService rift, long characterId) throws Exception {
    check(new PacketReader(rift.handleQueryStatus(db, characterId).body()).u32() == 1L,
        "OP_RIFT_STATUS after timeout must return status 1 for char " + characterId);
    check(rift.resumeRun(db, characterId).isEmpty(),
        "resumeRun after timeout must return empty for char " + characterId);
    check(queryLong(db, "SELECT active FROM rift_sessions WHERE character_id=" + characterId) == 0L,
        "DB active must be 0 after timeout for char " + characterId);
    check("EXITED".equals(queryText(db, "SELECT floor_phase FROM rift_sessions WHERE character_id=" + characterId)),
        "DB floor_phase must be EXITED after timeout for char " + characterId);
    check(queryLong(db, "SELECT remaining_ms FROM rift_sessions WHERE character_id=" + characterId) == 0L,
        "DB remaining_ms must be 0 after timeout for char " + characterId);
  }

  private static void expireInMemorySession(
      EndlessRiftSessionService rift, long characterId, boolean zeroRemainingDirectly) throws Exception {
    java.lang.reflect.Field sessionsField = EndlessRiftSessionService.class.getDeclaredField("sessions");
    sessionsField.setAccessible(true);
    Map<?, ?> sessionsMap = (Map<?, ?>) sessionsField.get(rift);
    Object session = sessionsMap.get(characterId);
    check(session != null, "Expected active in-memory session for char " + characterId);
    if (zeroRemainingDirectly) {
      java.lang.reflect.Field remField = session.getClass().getDeclaredField("remainingMs");
      remField.setAccessible(true);
      remField.setLong(session, 0L);
    } else {
      java.lang.reflect.Field updatedField = session.getClass().getDeclaredField("lastUpdatedAt");
      updatedField.setAccessible(true);
      updatedField.setLong(session,
          System.currentTimeMillis() - EndlessRiftSessionService.DEFAULT_RUN_DURATION_MS - 1_000L);
    }
  }

  private static void walkToBossForTimeoutTest(
      EndlessRiftSessionService rift, Database db, long characterId) {
    var st = rift.resumeRun(db, characterId).orElseThrow();
    for (int dir : shortestPathForTimeoutTest(st.doorMasks(), st.currentCell(), st.bossCell())) {
      Packet step = rift.handleMove(db, characterId, dir);
      check(new PacketReader(step.body()).u32() == 0L, "Timeout test BFS move must succeed");
    }
  }

  private static List<Integer> shortestPathForTimeoutTest(byte[] doorMasks, int start, int target) {
    int[] dr = {-1, 0, 1, 0};
    int[] dc = {0, 1, 0, -1};
    int[] prevCell = new int[doorMasks.length];
    int[] prevDir = new int[doorMasks.length];
    Arrays.fill(prevCell, -1);
    Arrays.fill(prevDir, -1);
    java.util.ArrayDeque<Integer> queue = new java.util.ArrayDeque<>();
    prevCell[start] = start;
    queue.add(start);
    while (!queue.isEmpty()) {
      int cur = queue.removeFirst();
      if (cur == target) {
        break;
      }
      int r = cur / 6;
      int c = cur % 6;
      for (int dir = 0; dir < 4; dir++) {
        if ((doorMasks[cur] & (1 << dir)) == 0) {
          continue;
        }
        int next = (r + dr[dir]) * 6 + (c + dc[dir]);
        if (prevCell[next] == -1) {
          prevCell[next] = cur;
          prevDir[next] = dir;
          queue.addLast(next);
        }
      }
    }
    check(prevCell[target] != -1, "Boss cell must be reachable via WFC doors");
    List<Integer> path = new java.util.ArrayList<>();
    for (int cur = target; cur != start; cur = prevCell[cur]) {
      path.add(prevDir[cur]);
    }
    java.util.Collections.reverse(path);
    return path;
  }

  private static void checkThrowsIse(Runnable action, String msg) {
    try {
      action.run();
    } catch (IllegalStateException expected) {
      return;
    }
    throw new AssertionError("FAIL: " + msg);
  }

  private static String queryText(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement(); var rs = st.executeQuery(sql)) {
      check(rs.next(), "Expected row for " + sql);
      return rs.getString(1);
    }
  }

  private static long queryLong(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement(); var rs = st.executeQuery(sql)) {
      check(rs.next(), "Expected row for " + sql);
      return rs.getLong(1);
    }
  }
}
