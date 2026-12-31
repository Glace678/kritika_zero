/* 【模块职责】无尽裂隙 L026 在线倒计时淘汰反作弊回归测试，验证在线超时扣减、原子淘汰落库与正常局兼容。
 * 【上游入口与下游输出】独立 main() 回归测试，在隔离临时 SQLite 库中驱动 EndlessRiftSessionService 在线与纯内存入口。
 * 【线程模型与不变量】单进程临时目录运行，验证完成后自动清理临时库，严禁触碰线上数据库或原版资源。
 * 【安全修改指南（供人类与轻量 AI 阅读）】覆盖在线超时拦截（移动/推进/查询/祝福/领奖/续打/重入）与未超时正常通关领奖。
 */

package org.jfzr.zenith;

import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.feature.zenith.EndlessRiftSessionService;
import org.jfzr.feature.zenith.EndlessRiftSessionService.RiftFloorState;
import org.jfzr.feature.zenith.EndlessRiftSessionService.RiftReward;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;

public final class L026OnlineTimerAnticheatTest {
  private static final int GRID = 6;
  private static final int[] DIR_DR = {-1, 0, 1, 0};
  private static final int[] DIR_DC = {0, 1, 0, -1};
  private static final long EXPIRE_SHIFT_MS = EndlessRiftSessionService.DEFAULT_RUN_DURATION_MS + 1_000L;

  private static void check(boolean ok, String msg) {
    if (!ok) {
      throw new AssertionError("FAIL: " + msg);
    }
  }

  public static void main(String[] args) throws Exception {
    Path tmpDir = Files.createTempDirectory("l026-online-timer-");
    try {
      String dbPath = tmpDir.resolve("l026_online_timer.db").toString();
      try (Database db = new Database(dbPath, new SoloBalance(true, 0, 0, 0, 1, 150, 0))) {
        seedCharacters(db);
        testExpiredOnlineMoveBlocked(db);
        testExpiredOnlineProgressBlocked(db);
        testExpiredOnlineQueryStatusBlocked(db);
        testExpiredOnlineClaimRewardAndBlessingBlocked(db);
        testExpiredOnlineResumeAndReenter(db);
        testActiveOnlineTenSecondsNormalClearAndReward(db);
        testPureInMemoryOnlineExpiration();
      }
      System.out.println("PASS L026OnlineTimerAnticheatTest: move=BLOCKED progress=BLOCKED"
          + " status=BLOCKED claimAndBlessing=BLOCKED resumeReenter=OK normal10s=OK inMemory=OK");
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
          + " (401,1,'ExpireMoveHero',70,10000),"
          + " (402,2,'ExpireProgressHero',70,10000),"
          + " (403,3,'ExpireStatusHero',70,10000),"
          + " (404,4,'ExpireRewardHero',70,10000),"
          + " (405,5,'ExpireBlessHero',70,10000),"
          + " (406,6,'ExpireResumeHero',70,10000),"
          + " (407,7,'NormalOnlineHero',70,10000)");
    }
  }

  private static void testExpiredOnlineMoveBlocked(Database db) throws Exception {
    EndlessRiftSessionService rift = new EndlessRiftSessionService();
    check(readStatus(rift.handleEnter(db, 401L, 10001L, 5001L)) == 0, "Enter 401 succeeded");
    RiftFloorState st = rift.resumeRun(db, 401L).orElseThrow();
    int openDir = Integer.numberOfTrailingZeros(st.doorMasks()[0] & 0x0F);

    rewindSessionLastUpdatedAt(rift, 401L, EXPIRE_SHIFT_MS);
    Packet moveResp = rift.handleMove(db, 401L, openDir);
    check(readStatus(moveResp) == 1, "Expired online handleMove must return status=1");
    assertEvictedFromMemoryAndDb(rift, db, 401L);
  }

  private static void testExpiredOnlineProgressBlocked(Database db) throws Exception {
    EndlessRiftSessionService rift = new EndlessRiftSessionService();
    check(readStatus(rift.handleEnter(db, 402L, 10002L, 5001L)) == 0, "Enter 402 succeeded");
    walkToBoss(rift, db, 402L);

    rewindSessionLastUpdatedAt(rift, 402L, EXPIRE_SHIFT_MS);
    Packet progResp = rift.handleProgressFloor(db, 402L, 0, true);
    check(readStatus(progResp) == 1, "Expired online handleProgressFloor must return status=1");
    assertEvictedFromMemoryAndDb(rift, db, 402L);
    check(queryLong(db, "SELECT max_cleared_floor FROM rift_sessions WHERE character_id=402") == 0L,
        "Expired online boss clear must not advance max_cleared_floor");
  }

  private static void testExpiredOnlineQueryStatusBlocked(Database db) throws Exception {
    EndlessRiftSessionService rift = new EndlessRiftSessionService();
    check(readStatus(rift.handleEnter(db, 403L, 10003L, 5001L)) == 0, "Enter 403 succeeded");

    rewindSessionLastUpdatedAt(rift, 403L, EXPIRE_SHIFT_MS);
    Packet statusResp = rift.handleQueryStatus(db, 403L);
    check(readStatus(statusResp) == 1, "Expired online handleQueryStatus must return status=1");
    assertEvictedFromMemoryAndDb(rift, db, 403L);
  }

  private static void testExpiredOnlineClaimRewardAndBlessingBlocked(Database db) throws Exception {
    // Case A: cleared floor 1 while active, then expired before claimReward(1)
    EndlessRiftSessionService rift = new EndlessRiftSessionService();
    check(readStatus(rift.handleEnter(db, 404L, 10004L, 5001L)) == 0, "Enter 404 succeeded");
    clearCurrentFloor(rift, db, 404L);

    long goldBefore = queryLong(db, "SELECT gold FROM game_character WHERE id=404");
    rewindSessionLastUpdatedAt(rift, 404L, EXPIRE_SHIFT_MS);
    RiftReward reward = rift.claimReward(db, 404L, 1);
    check(!reward.claimed() && !reward.alreadyClaimed(),
        "Expired online claimReward(1) must return claimed=false");
    assertEvictedFromMemoryAndDb(rift, db, 404L);
    check(queryLong(db, "SELECT gold FROM game_character WHERE id=404") == goldBefore,
        "Expired online claimReward must not credit gold");

    // Case B: cleared floor 1 while active, then expired before chooseBlessing
    check(readStatus(rift.handleEnter(db, 405L, 10005L, 5001L)) == 0, "Enter 405 succeeded");
    clearCurrentFloor(rift, db, 405L);
    List<String> pending = rift.pendingBlessingChoices(405L);
    check(!pending.isEmpty(), "Pending blessings offered after floor 1 clear");

    rewindSessionLastUpdatedAt(rift, 405L, EXPIRE_SHIFT_MS);
    boolean rejected = false;
    try {
      rift.chooseBlessing(db, 405L, pending.get(0));
    } catch (IllegalStateException expected) {
      rejected = true;
    }
    check(rejected, "Expired online chooseBlessing must throw IllegalStateException");
    assertEvictedFromMemoryAndDb(rift, db, 405L);
    check(queryLong(db, "SELECT count(*) FROM rift_session_blessings WHERE character_id=405") == 0L,
        "Expired online chooseBlessing must not persist blessing");
  }

  private static void testExpiredOnlineResumeAndReenter(Database db) throws Exception {
    EndlessRiftSessionService rift = new EndlessRiftSessionService();
    check(readStatus(rift.handleEnter(db, 406L, 10006L, 5001L)) == 0, "Enter 406 succeeded");

    rewindSessionLastUpdatedAt(rift, 406L, EXPIRE_SHIFT_MS);
    Optional<RiftFloorState> resumed = rift.resumeRun(db, 406L);
    check(resumed.isEmpty(), "resumeRun on expired online session must return Optional.empty()");
    assertEvictedFromMemoryAndDb(rift, db, 406L);

    // Re-enter after expiration must create a fresh active session with positive remaining_ms
    check(readStatus(rift.handleEnter(db, 406L, 10006L, 5001L)) == 0, "Re-enter 406 succeeded");
    rewindSessionLastUpdatedAt(rift, 406L, EXPIRE_SHIFT_MS);
    // Directly calling handleEnter while expired session is still in memory must evict and start fresh
    check(readStatus(rift.handleEnter(db, 406L, 10006L, 5001L)) == 0,
        "handleEnter over expired in-memory session must evict and start a fresh run");
    check(rift.remainingMs(406L) > 0L, "Fresh run after expired online re-enter must have remainingMs > 0");
    check(queryLong(db, "SELECT active FROM rift_sessions WHERE character_id=406") == 1L,
        "Fresh run must be active=1 in DB");
    check(queryLong(db, "SELECT remaining_ms FROM rift_sessions WHERE character_id=406") > 0L,
        "Fresh run must have remaining_ms > 0 in DB");
  }

  private static void testActiveOnlineTenSecondsNormalClearAndReward(Database db) throws Exception {
    EndlessRiftSessionService rift = new EndlessRiftSessionService();
    check(readStatus(rift.handleEnter(db, 407L, 10007L, 5001L)) == 0, "Enter 407 succeeded");
    long initialRemaining = rift.remainingMs(407L);
    check(initialRemaining > 0L, "Initial remainingMs must be positive");

    // Simulate 10 seconds elapsed online
    rewindSessionLastUpdatedAt(rift, 407L, 10_000L);
    Packet statusResp = rift.handleQueryStatus(db, 407L);
    check(readStatus(statusResp) == 0, "Non-expired handleQueryStatus must return status=0");
    long afterTenSecRemaining = rift.remainingMs(407L);
    check(afterTenSecRemaining > 0L && afterTenSecRemaining <= initialRemaining - 9_000L,
        "remainingMs must decrease monotonically after 10s: initial=" + initialRemaining
            + " after=" + afterTenSecRemaining);

    // Move along BFS path to boss and clear floor 1
    clearCurrentFloor(rift, db, 407L);
    long afterClearRemaining = rift.remainingMs(407L);
    check(afterClearRemaining > 0L && afterClearRemaining <= afterTenSecRemaining,
        "remainingMs must remain > 0 and non-increasing after floor 1 clear");

    // Choose blessing and claim floor 1 reward
    List<String> pending = rift.pendingBlessingChoices(407L);
    check(!pending.isEmpty(), "Pending blessings offered for 407");
    List<String> owned = rift.chooseBlessing(db, 407L, pending.get(0));
    check(owned.size() == 1, "Blessing chosen successfully");

    long goldBefore = queryLong(db, "SELECT gold FROM game_character WHERE id=407");
    RiftReward reward = rift.claimReward(db, 407L, 1);
    check(reward.claimed() && !reward.alreadyClaimed() && reward.gold() == 100 && reward.shards() == 3,
        "Non-expired floor 1 reward claim must succeed");
    check(queryLong(db, "SELECT gold FROM game_character WHERE id=407") == goldBefore + 100L,
        "Gold credited for non-expired floor 1 clear");
    check(queryLong(db, "SELECT active FROM rift_sessions WHERE character_id=407") == 1L,
        "Active non-expired session must stay active=1 in DB");
    check(queryLong(db, "SELECT remaining_ms FROM rift_sessions WHERE character_id=407") > 0L,
        "Active non-expired session must have remaining_ms > 0 in DB");
  }

  private static void testPureInMemoryOnlineExpiration() throws Exception {
    EndlessRiftSessionService rift = new EndlessRiftSessionService();
    RiftFloorState st = rift.startRun(501L, 20001L, 5001L);
    int openDir = Integer.numberOfTrailingZeros(st.doorMasks()[0] & 0x0F);

    rewindSessionLastUpdatedAt(rift, 501L, EXPIRE_SHIFT_MS);
    boolean moveRejected = false;
    try {
      rift.moveDirection(501L, openDir);
    } catch (IllegalStateException expected) {
      moveRejected = true;
    }
    check(moveRejected, "Pure in-memory moveDirection must throw on expiration");
    check(!getSessionsMap(rift).containsKey(501L), "Expired in-memory session removed after moveDirection");

    rift.startRun(502L, 20002L, 5001L);
    rewindSessionLastUpdatedAt(rift, 502L, EXPIRE_SHIFT_MS);
    boolean progressRejected = false;
    try {
      rift.observePlayerDodgeAndAdvance(502L, 0, false);
    } catch (IllegalStateException expected) {
      progressRejected = true;
    }
    check(progressRejected, "Pure in-memory observePlayerDodgeAndAdvance must throw on expiration");
    check(!getSessionsMap(rift).containsKey(502L),
        "Expired in-memory session removed after observePlayerDodgeAndAdvance");
  }

  private static void walkToBoss(EndlessRiftSessionService rift, Database db, long characterId) {
    RiftFloorState state = rift.resumeRun(db, characterId).orElseThrow();
    List<Integer> path = findShortestDoorPath(state.doorMasks(), state.currentCell(), state.bossCell());
    check(!path.isEmpty(), "BFS path to boss cell must exist");
    for (int dir : path) {
      check(readStatus(rift.handleMove(db, characterId, dir)) == 0, "BFS step must succeed");
    }
  }

  private static void clearCurrentFloor(EndlessRiftSessionService rift, Database db, long characterId) {
    walkToBoss(rift, db, characterId);
    check(readStatus(rift.handleProgressFloor(db, characterId, 0, true)) == 0,
        "Boss clear at BOSS_READY must succeed");
  }

  private static void assertEvictedFromMemoryAndDb(
      EndlessRiftSessionService rift, Database db, long characterId) throws Exception {
    check(!getSessionsMap(rift).containsKey(characterId),
        "Expired character " + characterId + " must be removed from in-memory sessions");
    check(queryLong(db, "SELECT active FROM rift_sessions WHERE character_id=" + characterId) == 0L,
        "Expired character " + characterId + " must have active=0 in DB");
    check(queryLong(db, "SELECT remaining_ms FROM rift_sessions WHERE character_id=" + characterId) == 0L,
        "Expired character " + characterId + " must have remaining_ms=0 in DB");
    check("EXITED".equals(
        queryString(db, "SELECT floor_phase FROM rift_sessions WHERE character_id=" + characterId)),
        "Expired character " + characterId + " must have floor_phase=EXITED in DB");
  }

  private static void rewindSessionLastUpdatedAt(
      EndlessRiftSessionService rift, long characterId, long deltaMs) throws Exception {
    Object session = getSessionsMap(rift).get(characterId);
    check(session != null, "Expected active in-memory session for character " + characterId);
    Field lastUpdatedField = session.getClass().getDeclaredField("lastUpdatedAt");
    lastUpdatedField.setAccessible(true);
    long current = lastUpdatedField.getLong(session);
    lastUpdatedField.setLong(session, current - deltaMs);
  }

  @SuppressWarnings("unchecked")
  private static Map<Long, Object> getSessionsMap(EndlessRiftSessionService rift) throws Exception {
    Field sessionsField = EndlessRiftSessionService.class.getDeclaredField("sessions");
    sessionsField.setAccessible(true);
    return (Map<Long, Object>) sessionsField.get(rift);
  }

  private static List<Integer> findShortestDoorPath(byte[] doorMasks, int start, int target) {
    int total = GRID * GRID;
    int[] prevCell = new int[total];
    int[] prevDir = new int[total];
    Arrays.fill(prevCell, -1);
    Arrays.fill(prevDir, -1);

    ArrayDeque<Integer> queue = new ArrayDeque<>();
    queue.add(start);
    prevCell[start] = start;

    while (!queue.isEmpty()) {
      int cur = queue.removeFirst();
      if (cur == target) {
        break;
      }
      int r = cur / GRID;
      int c = cur % GRID;
      for (int dir = 0; dir < 4; dir++) {
        if ((doorMasks[cur] & (1 << dir)) == 0) {
          continue;
        }
        int next = (r + DIR_DR[dir]) * GRID + (c + DIR_DC[dir]);
        if (prevCell[next] == -1) {
          prevCell[next] = cur;
          prevDir[next] = dir;
          queue.add(next);
        }
      }
    }

    if (prevCell[target] == -1) {
      return List.of();
    }
    List<Integer> dirs = new ArrayList<>();
    for (int cur = target; cur != start; cur = prevCell[cur]) {
      dirs.add(prevDir[cur]);
    }
    Collections.reverse(dirs);
    return dirs;
  }

  private static int readStatus(Packet packet) {
    return (int) new PacketReader(packet.body()).u32();
  }

  private static long queryLong(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery(sql)) {
      check(rs.next(), "Expected row for " + sql);
      return rs.getLong(1);
    }
  }

  private static String queryString(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery(sql)) {
      check(rs.next(), "Expected row for " + sql);
      return rs.getString(1);
    }
  }
}
