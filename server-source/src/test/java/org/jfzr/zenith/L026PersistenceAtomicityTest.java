/* 【模块职责】无尽裂隙 L026 持久化原子性红队回归测试，验证写库失败时内存脏会话驱逐与幽灵发奖防护。
 * 【上游入口与下游输出】独立 main() 测试入口，使用隔离临时 SQLite 库与触发器故障注入验证 EndlessRiftSessionService。
 * 【线程模型与不变量】单进程临时目录运行，验证 handleProgressFloor、handleMove、handleEnter 写库失败后内存与数据库严格一致。
 * 【安全修改指南（供人类与轻量 AI 阅读）】仅覆盖持久化失败回滚/驱逐契约，运行结束后自动清理临时目录。
 */

package org.jfzr.zenith;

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
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.feature.zenith.EndlessRiftSessionService;
import org.jfzr.feature.zenith.EndlessRiftSessionService.FloorPhase;
import org.jfzr.feature.zenith.EndlessRiftSessionService.RiftFloorState;
import org.jfzr.feature.zenith.EndlessRiftSessionService.RiftReward;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;

public final class L026PersistenceAtomicityTest {
  private static final int GRID = 6;
  private static final int[] DIR_DR = {-1, 0, 1, 0};
  private static final int[] DIR_DC = {0, 1, 0, -1};
  private static final String FAIL_UPDATE_TRIGGER = "trg_fail_rift_update";
  private static final String FAIL_INSERT_TRIGGER = "trg_fail_rift_insert";

  private static void check(boolean ok, String msg) {
    if (!ok) {
      throw new AssertionError("FAIL: " + msg);
    }
  }

  public static void main(String[] args) throws Exception {
    Path tmpDir = Files.createTempDirectory("l026-rift-atomicity-");
    try {
      String dbPath = tmpDir.resolve("l026_atomicity.db").toString();
      try (Database db = new Database(dbPath, new SoloBalance(true, 0, 0, 0, 1, 150, 0))) {
        seedCharacters(db);
        EndlessRiftSessionService.ensureSchema(db);
        testProgressFloorPersistFailureEvictsDirtySession(db);
        testMovePersistFailureEvictsDirtyPosition(db);
        testEnterPersistFailureLeavesNoGhostSession(db);
      }
      System.out.println("PASS L026PersistenceAtomicityTest: progressFailEvict=OK"
          + " moveFailEvict=OK enterFailEvict=OK");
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
          + " (301,1,'ProgressFailHero',70,10000),"
          + " (302,2,'MoveFailHero',70,10000),"
          + " (303,3,'EnterFailHero',70,10000)");
    }
  }

  private static void testProgressFloorPersistFailureEvictsDirtySession(Database db) throws Exception {
    long cid = 301L;
    EndlessRiftSessionService rift = new EndlessRiftSessionService();
    Packet enter = rift.handleEnter(db, cid, 54321L, 4100L);
    check(readStatus(enter) == 0, "Character 301 enter must succeed");

    RiftFloorState initial = rift.resumeRun(db, cid).orElseThrow();
    List<Integer> path = findShortestDoorPath(initial.doorMasks(), initial.currentCell(), initial.bossCell());
    check(!path.isEmpty(), "BFS must find path from cell 0 to boss cell 35");
    for (int dir : path) {
      Packet step = rift.handleMove(db, cid, dir);
      check(readStatus(step) == 0, "Legal move to boss cell must succeed");
    }
    check(rift.floorPhase(cid) == FloorPhase.BOSS_READY, "Character 301 must be BOSS_READY");

    execSql(db, "CREATE TRIGGER " + FAIL_UPDATE_TRIGGER
        + " BEFORE UPDATE ON rift_sessions BEGIN"
        + " SELECT RAISE(ABORT, 'simulated rift_sessions update failure'); END");
    try {
      Packet failedClear = rift.handleProgressFloor(db, cid, 0, true);
      check(readStatus(failedClear) == 1, "handleProgressFloor must return status=1 on persist failure");
      check(readStatus(rift.handleQueryStatus(cid)) == 1,
          "Dirty in-memory session must be evicted immediately after persist failure");
    } finally {
      execSql(db, "DROP TRIGGER IF EXISTS " + FAIL_UPDATE_TRIGGER);
    }

    check(queryLong(db, "SELECT current_floor FROM rift_sessions WHERE character_id=301") == 1L,
        "DB current_floor must remain 1 after failed clear persist");
    check(queryLong(db, "SELECT max_cleared_floor FROM rift_sessions WHERE character_id=301") == 0L,
        "DB max_cleared_floor must remain 0 after failed clear persist");

    Packet statusAfter = rift.handleQueryStatus(db, cid);
    PacketReader sr = new PacketReader(statusAfter.body());
    check(sr.u32() == 0L, "handleQueryStatus(db, cid) must resume authoritative DB session");
    check(sr.u32() == 1L, "Resumed floor must remain 1, not dirty floor 2");
    check(sr.u32() == 35L, "Resumed cell must remain boss cell 35");

    RiftReward ghostReward = rift.claimReward(db, cid, 1);
    check(!ghostReward.claimed() && !ghostReward.alreadyClaimed(),
        "claimReward(db, cid, 1) must reject unpersisted ghost clear");
    check(queryLong(db, "SELECT count(*) FROM rift_reward_claims WHERE character_id=301") == 0L,
        "rift_reward_claims must have 0 rows after failed persist");

    Packet retryClear = rift.handleProgressFloor(db, cid, 0, true);
    PacketReader rr = new PacketReader(retryClear.body());
    check(rr.u32() == 0L, "Retry handleProgressFloor after trigger removal must return status=0");
    check(rr.u32() == 2L, "Retry handleProgressFloor must advance to floor 2");

    RiftReward legitReward = rift.claimReward(db, cid, 1);
    check(legitReward.claimed() && !legitReward.alreadyClaimed()
        && legitReward.gold() == 100 && legitReward.shards() == 3,
        "Floor 1 reward must be claimable after legitimate persisted clear");
    check(queryLong(db, "SELECT count(*) FROM rift_reward_claims WHERE character_id=301") == 1L,
        "rift_reward_claims must have 1 row after legitimate claim");
  }

  private static void testMovePersistFailureEvictsDirtyPosition(Database db) throws Exception {
    long cid = 302L;
    EndlessRiftSessionService rift = new EndlessRiftSessionService();
    check(readStatus(rift.handleEnter(db, cid, 65432L, 4100L)) == 0, "Character 302 enter must succeed");

    RiftFloorState initial = rift.resumeRun(db, cid).orElseThrow();
    int openDir = Integer.numberOfTrailingZeros(initial.doorMasks()[0] & 0x0F);

    execSql(db, "CREATE TRIGGER " + FAIL_UPDATE_TRIGGER
        + " BEFORE UPDATE ON rift_sessions BEGIN"
        + " SELECT RAISE(ABORT, 'simulated rift_sessions move update failure'); END");
    try {
      Packet failedMove = rift.handleMove(db, cid, openDir);
      check(readStatus(failedMove) == 1, "handleMove must return status=1 on persist failure");
      check(readStatus(rift.handleQueryStatus(cid)) == 1,
          "Dirty in-memory session must be evicted after handleMove persist failure");
    } finally {
      execSql(db, "DROP TRIGGER IF EXISTS " + FAIL_UPDATE_TRIGGER);
    }

    check(queryLong(db, "SELECT current_cell FROM rift_sessions WHERE character_id=302") == 0L,
        "DB current_cell must remain 0 after failed move persist");

    Packet statusAfter = rift.handleQueryStatus(db, cid);
    PacketReader sr = new PacketReader(statusAfter.body());
    check(sr.u32() == 0L, "handleQueryStatus(db, cid) must reload authoritative DB row");
    check(sr.u32() == 1L, "Floor must remain 1 after move rollback");
    check(sr.u32() == 0L, "In-memory currentCell must roll back to authoritative DB cell 0");

    Packet retryMove = rift.handleMove(db, cid, openDir);
    PacketReader mr = new PacketReader(retryMove.body());
    check(mr.u32() == 0L, "Retry handleMove after trigger removal must succeed");
    check(mr.u32() == 1L, "Floor must remain 1 after valid step");
    check(mr.u32() != 0L, "currentCell must advance from cell 0 after retry move");
  }

  private static void testEnterPersistFailureLeavesNoGhostSession(Database db) throws Exception {
    long cid = 303L;
    EndlessRiftSessionService rift = new EndlessRiftSessionService();

    execSql(db, "CREATE TRIGGER " + FAIL_INSERT_TRIGGER
        + " BEFORE INSERT ON rift_sessions BEGIN"
        + " SELECT RAISE(ABORT, 'simulated rift_sessions insert failure'); END");
    boolean threw = false;
    try {
      rift.handleEnter(db, cid, 76543L, 4100L);
    } catch (IllegalStateException expected) {
      threw = true;
    } finally {
      execSql(db, "DROP TRIGGER IF EXISTS " + FAIL_INSERT_TRIGGER);
    }
    check(threw, "handleEnter must throw IllegalStateException when initial persist fails");
    check(readStatus(rift.handleQueryStatus(cid)) == 1,
        "No ghost session may remain in memory after failed handleEnter");
    check(readStatus(rift.handleQueryStatus(db, cid)) == 1,
        "No active session may exist in memory or DB after failed handleEnter");
    check(rift.resumeRun(db, cid).isEmpty(), "resumeRun must be empty after failed handleEnter");
    check(queryLong(db, "SELECT count(*) FROM rift_sessions WHERE character_id=303") == 0L,
        "rift_sessions must have 0 rows for character 303 after failed handleEnter");

    Packet retryEnter = rift.handleEnter(db, cid, 76543L, 4100L);
    check(readStatus(retryEnter) == 0, "Retry handleEnter after trigger removal must succeed");
    check(queryLong(db, "SELECT count(*) FROM rift_sessions WHERE character_id=303") == 1L,
        "rift_sessions must have 1 row after successful retry handleEnter");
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

  private static void execSql(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static long queryLong(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery(sql)) {
      check(rs.next(), "Expected row for " + sql);
      return rs.getLong(1);
    }
  }
}
