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
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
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
          + " (101,1,'RiftHeroA',70,10000),(102,2,'RiftHeroB',70,10000),(103,3,'RiftHeroC',70,10000),"
          + " (104,4,'RiftHeroD',70,10000),(105,5,'RiftHeroE',70,10000)");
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
    walkToBossCellInMemory(rift, 501L, s1);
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
      walkToBossCell(rift, db, 101L);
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
    walkToBossCell(rift, db, 102L);
    rift.handlePacket(db, 102L,
        new Packet(EndlessRiftSessionService.OP_RIFT_PROGRESS, new PacketWriter().u32(1).u8(1).toByteArray()));
    walkToBossCell(rift, db, 102L);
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
    verifyPersistFailureEvictsDirtySession(db, rift);
    verifyChooseBlessingAutoResumesAfterDisconnect(db, rift);
  }

  private static void verifyCrossRunIsolationAndDefaultWeek(
      Database db, EndlessRiftSessionService rift) throws Exception {
    rift.handlePacket(db, 103L,
        new Packet(EndlessRiftSessionService.OP_RIFT_ENTER, new PacketWriter().u64(55555L).toByteArray()));
    long defaultWeekId = queryLong(db, "SELECT week_id FROM rift_sessions WHERE character_id=103");
    long actualSeed = queryLong(db, "SELECT seed FROM rift_sessions WHERE character_id=103");
    check(defaultWeekId > 0L, "OP_RIFT_ENTER without weekId must persist non-zero UTC week_id");
    check(rift.currentAffixes(103L).equals(EndlessRiftSessionService.resolveAffixes(defaultWeekId, actualSeed, 1)),
        "OP_RIFT_ENTER affixes must match persisted non-zero week_id");

    walkToBossCell(rift, db, 103L);
    rift.handlePacket(db, 103L,
        new Packet(EndlessRiftSessionService.OP_RIFT_PROGRESS, new PacketWriter().u32(0).u8(1).toByteArray()));
    walkToBossCell(rift, db, 103L);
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
    walkToBossCell(rift, db, 103L);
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
    Packet enterWithWeek = rift.handleEnter(db, 103L, 77777L, 3001L);
    check(new PacketReader(enterWithWeek.body()).u32() == 0L, "handleEnter with explicit weekId succeeded");
    check(queryLong(db, "SELECT week_id FROM rift_sessions WHERE character_id=103") == 3001L,
        "handleEnter with explicit weekId must persist week_id=3001");
    check(rift.currentAffixes(103L).equals(EndlessRiftSessionService.resolveAffixes(3001L, 77777L, 1)),
        "handleEnter with explicit weekId must drive affix resolution");

    walkToBossCell(rift, db, 103L);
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

  private static void verifyPersistFailureEvictsDirtySession(
      Database db, EndlessRiftSessionService rift) throws Exception {
    Packet enter = rift.handlePacket(db, 104L,
        new Packet(EndlessRiftSessionService.OP_RIFT_ENTER, new byte[0]));
    check(new PacketReader(enter.body()).u32() == 0L, "Character 104 rift enter succeeded");
    walkToBossCell(rift, db, 104L);

    // Invalid move input must NOT evict valid session
    Packet badMove = rift.handleMove(db, 104L, 99);
    check(new PacketReader(badMove.body()).u32() == 1L, "Invalid move direction returns status 1");
    check(rift.floorPhase(104L) == EndlessRiftSessionService.FloorPhase.BOSS_READY,
        "Invalid move direction must not evict valid in-memory session");

    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("CREATE TRIGGER rift_fail_session_update BEFORE UPDATE ON rift_sessions"
          + " BEGIN SELECT RAISE(ABORT,'session store offline'); END");
    }
    Packet failedProgress;
    try {
      failedProgress = rift.handlePacket(db, 104L,
          new Packet(EndlessRiftSessionService.OP_RIFT_PROGRESS, new PacketWriter().u32(0).u8(1).toByteArray()));
    } finally {
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute("DROP TRIGGER IF EXISTS rift_fail_session_update");
      }
    }
    check(new PacketReader(failedProgress.body()).u32() == 1L,
        "OP_RIFT_PROGRESS must return status 1 when rift_sessions UPDATE fails");
    check(queryLong(db, "SELECT current_floor FROM rift_sessions WHERE character_id=104") == 1L
        && queryLong(db, "SELECT max_cleared_floor FROM rift_sessions WHERE character_id=104") == 0L,
        "DB must remain at current_floor=1 and max_cleared_floor=0 after failed persist");

    Packet statusAfterFailure = rift.handlePacket(db, 104L,
        new Packet(EndlessRiftSessionService.OP_RIFT_STATUS, new byte[0]));
    PacketReader statusReader = new PacketReader(statusAfterFailure.body());
    check(statusReader.u32() == 0L && statusReader.u32() == 1L,
        "OP_RIFT_STATUS after persist failure must reload committed floor=1 from DB");
    check(rift.pendingBlessingChoices(104L).isEmpty(),
        "Reloaded session after persist failure must have 0 pending blessings");
    var unearnedReward = rift.claimReward(db, 104L, 1);
    check(!unearnedReward.claimed() && !unearnedReward.alreadyClaimed(),
        "claimReward must reject uncommitted floor 1 after persist failure eviction");
  }

  private static void verifyChooseBlessingAutoResumesAfterDisconnect(
      Database db, EndlessRiftSessionService rift) throws Exception {
    Packet enter = rift.handlePacket(db, 105L,
        new Packet(EndlessRiftSessionService.OP_RIFT_ENTER, new byte[0]));
    check(new PacketReader(enter.body()).u32() == 0L, "Character 105 rift enter succeeded");
    walkToBossCell(rift, db, 105L);
    Packet clear1 = rift.handlePacket(db, 105L,
        new Packet(EndlessRiftSessionService.OP_RIFT_PROGRESS, new PacketWriter().u32(1).u8(1).toByteArray()));
    check(new PacketReader(clear1.body()).u32() == 0L, "Character 105 floor 1 clear succeeded");
    List<String> offer = rift.pendingBlessingChoices(105L);
    check(offer.size() == EndlessRiftSessionService.BLESSING_OFFER_SIZE,
        "Character 105 must have 3 pending blessings after floor 1 clear");
    String expectedOfferFirst = offer.getFirst();

    rift.disconnectSession(105L);
    List<String> owned = rift.chooseBlessing(db, 105L, expectedOfferFirst);
    check(owned.equals(List.of(expectedOfferFirst)),
        "Direct chooseBlessing after disconnect must auto-resume and persist chosen blessing");
    check(rift.pendingBlessingChoices(105L).isEmpty(),
        "Pending blessings must be cleared in memory after post-disconnect chooseBlessing");
    check(queryLong(db, "SELECT count(*) FROM rift_session_blessings WHERE character_id=105") == 1L,
        "rift_session_blessings must contain 1 row after post-disconnect chooseBlessing");
    check(queryString(db, "SELECT pending_blessings FROM rift_sessions WHERE character_id=105").isEmpty(),
        "rift_sessions.pending_blessings must be empty after post-disconnect chooseBlessing");
  }

  private static void walkToBossCell(EndlessRiftSessionService rift, Database db, long characterId) {
    var st = rift.resumeRun(db, characterId).orElseThrow();
    List<Integer> path = findShortestDoorPath(st.doorMasks(), st.currentCell(), st.bossCell());
    for (int dir : path) {
      Packet step = rift.handlePacket(db, characterId,
          new Packet(EndlessRiftSessionService.OP_RIFT_MOVE, new PacketWriter().u32(dir).toByteArray()));
      check(new PacketReader(step.body()).u32() == 0L, "BFS move step must succeed");
    }
  }

  private static void walkToBossCellInMemory(
      EndlessRiftSessionService rift, long characterId, EndlessRiftSessionService.RiftFloorState st) {
    List<Integer> path = findShortestDoorPath(st.doorMasks(), st.currentCell(), st.bossCell());
    for (int dir : path) {
      rift.moveDirection(characterId, dir);
    }
  }

  private static List<Integer> findShortestDoorPath(byte[] doorMasks, int startCell, int targetCell) {
    int grid = 6;
    int[] dr = {-1, 0, 1, 0};
    int[] dc = {0, 1, 0, -1};
    int[] prevCell = new int[doorMasks.length];
    int[] prevDir = new int[doorMasks.length];
    Arrays.fill(prevCell, -1);
    Arrays.fill(prevDir, -1);
    ArrayDeque<Integer> queue = new ArrayDeque<>();
    prevCell[startCell] = startCell;
    queue.add(startCell);
    while (!queue.isEmpty()) {
      int cur = queue.removeFirst();
      if (cur == targetCell) {
        break;
      }
      int r = cur / grid;
      int c = cur % grid;
      for (int dir = 0; dir < 4; dir++) {
        if ((doorMasks[cur] & (1 << dir)) == 0) {
          continue;
        }
        int next = (r + dr[dir]) * grid + (c + dc[dir]);
        if (prevCell[next] != -1) {
          continue;
        }
        prevCell[next] = cur;
        prevDir[next] = dir;
        queue.addLast(next);
      }
    }
    check(prevCell[targetCell] != -1, "Boss cell must be reachable via WFC doors");
    List<Integer> path = new ArrayList<>();
    for (int cur = targetCell; cur != startCell; cur = prevCell[cur]) {
      path.add(prevDir[cur]);
    }
    Collections.reverse(path);
    return path;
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

  private static long queryLong(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement(); var rs = st.executeQuery(sql)) {
      check(rs.next(), "Expected row for " + sql);
      return rs.getLong(1);
    }
  }

  private static String queryString(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement(); var rs = st.executeQuery(sql)) {
      check(rs.next(), "Expected row for " + sql);
      return rs.getString(1);
    }
  }
}
