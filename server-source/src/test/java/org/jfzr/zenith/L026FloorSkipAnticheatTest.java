/* 【模块职责】无尽裂隙 L026 红队反作弊回归测试，验证零移动跳层拦截、BOSS_READY 断言、层数封顶与奖励防溢出。
 * 【上游入口与下游输出】独立 main() 测试入口，在隔离临时 SQLite 库中驱动 EndlessRiftSessionService 协议与服务方法。
 * 【线程模型与不变量】单进程临时目录运行，验证完成后自动清理临时库，不修改生产数据或原版资源。
 * 【安全修改指南（供人类与轻量 AI 阅读）】覆盖起点跳层、中途跳层、BFS 合法通关、非法/溢出领奖与封顶层边界。
 */

package org.jfzr.zenith;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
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
import org.jfzr.protocol.PacketWriter;

public final class L026FloorSkipAnticheatTest {
  private static final int GRID = 6;
  private static final int[] DIR_DR = {-1, 0, 1, 0};
  private static final int[] DIR_DC = {0, 1, 0, -1};

  private static void check(boolean ok, String msg) {
    if (!ok) {
      throw new AssertionError("FAIL: " + msg);
    }
  }

  public static void main(String[] args) throws Exception {
    Path tmpDir = Files.createTempDirectory("l026-rift-anticheat-");
    try {
      String dbPath = tmpDir.resolve("l026_test.db").toString();
      try (Database db = new Database(dbPath, new SoloBalance(true, 0, 0, 0, 1, 150, 0))) {
        seedCharacters(db);
        testStartCellFloorSkipBlocked(db);
        testMidPathFloorSkipBlockedAndDodgePreserved(db);
        testLegitimateBfsPathClearAndReward(db);
        testRewardBoundsAndOverflowRejected(db);
        testMaxFloorCapAndPersistedBounds(db);
      }
      System.out.println("PASS L026FloorSkipAnticheatTest: startSkip=BLOCKED midSkip=BLOCKED"
          + " bfsClear=OK rewardBounds=OK maxFloorCap=OK");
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
          + " (201,1,'CheatStart',70,10000),(202,2,'CheatMid',70,10000),"
          + " (203,3,'LegitRunner',70,10000),(204,4,'CapRunner',70,10000)");
    }
  }

  private static void testStartCellFloorSkipBlocked(Database db) throws Exception {
    EndlessRiftSessionService rift = new EndlessRiftSessionService();
    Packet enter = rift.handlePacket(db, 201L,
        new Packet(EndlessRiftSessionService.OP_RIFT_ENTER, new PacketWriter().u64(424242L).toByteArray()));
    check(readStatus(enter) == 0, "OP_RIFT_ENTER must succeed");

    for (int i = 0; i < 10; i++) {
      Packet prog = rift.handlePacket(db, 201L,
          new Packet(EndlessRiftSessionService.OP_RIFT_PROGRESS, new PacketWriter().u32(0).u8(1).toByteArray()));
      check(readStatus(prog) == 1, "Zero-move OP_RIFT_PROGRESS attempt #" + (i + 1) + " must return status 1");
    }

    RiftFloorState st = rift.resumeRun(db, 201L).orElseThrow();
    check(st.floor() == 1, "Floor must remain 1 after blocked zero-move skip");
    check(st.currentCell() == 0, "Cell must remain 0");
    check(rift.floorPhase(201L) == FloorPhase.EXPLORING, "Phase must remain EXPLORING");
    check(queryLong(db, "SELECT max_cleared_floor FROM rift_sessions WHERE character_id=201") == 0L,
        "Persisted max_cleared_floor must remain 0");
  }

  private static void testMidPathFloorSkipBlockedAndDodgePreserved(Database db) throws Exception {
    EndlessRiftSessionService rift = new EndlessRiftSessionService();
    Packet enter = rift.handlePacket(db, 202L,
        new Packet(EndlessRiftSessionService.OP_RIFT_ENTER, new PacketWriter().u64(778899L).toByteArray()));
    check(readStatus(enter) == 0, "Enter succeeded for mid-path test");

    RiftFloorState initial = rift.resumeRun(db, 202L).orElseThrow();
    int openDir = Integer.numberOfTrailingZeros(initial.doorMasks()[0] & 0x0F);
    Packet moved = rift.handlePacket(db, 202L,
        new Packet(EndlessRiftSessionService.OP_RIFT_MOVE, new PacketWriter().u32(openDir).toByteArray()));
    check(readStatus(moved) == 0, "Legal single-step move must succeed");

    RiftFloorState afterMove = rift.resumeRun(db, 202L).orElseThrow();
    check(afterMove.currentCell() != afterMove.bossCell(), "One step from cell 0 cannot reach boss cell 35");
    check(rift.floorPhase(202L) == FloorPhase.EXPLORING, "Mid-path phase must remain EXPLORING");

    // Non-kill dodge observation must still succeed and preserve FisherPolicy contract.
    Packet dodgeOnly = rift.handlePacket(db, 202L,
        new Packet(EndlessRiftSessionService.OP_RIFT_PROGRESS, new PacketWriter().u32(1).u8(0).toByteArray()));
    check(readStatus(dodgeOnly) == 0, "Non-kill dodge report must return status 0");
    RiftFloorState afterDodge = rift.resumeRun(db, 202L).orElseThrow();
    check(afterDodge.floor() == 1, "Non-kill dodge must not advance floor");
    check(Double.isFinite(afterDodge.bossEntropy()) && afterDodge.bossEntropy() > 0.0,
        "FisherPolicy entropy must remain valid after dodge observation");

    // Mid-path bossDefeated=true must be rejected.
    Packet midSkip = rift.handlePacket(db, 202L,
        new Packet(EndlessRiftSessionService.OP_RIFT_PROGRESS, new PacketWriter().u32(1).u8(1).toByteArray()));
    check(readStatus(midSkip) == 1, "Mid-path OP_RIFT_PROGRESS(bossDefeated=1) must return status 1");
    check(rift.resumeRun(db, 202L).orElseThrow().floor() == 1, "Floor must stay 1 after mid-path rejection");
    check(queryLong(db, "SELECT max_cleared_floor FROM rift_sessions WHERE character_id=202") == 0L,
        "max_cleared_floor must stay 0 after mid-path rejection");
  }

  private static void testLegitimateBfsPathClearAndReward(Database db) throws Exception {
    EndlessRiftSessionService rift = new EndlessRiftSessionService();
    Packet enter = rift.handlePacket(db, 203L,
        new Packet(EndlessRiftSessionService.OP_RIFT_ENTER, new PacketWriter().u64(13579L).toByteArray()));
    check(readStatus(enter) == 0, "Legit runner enter must succeed");

    RiftFloorState state = rift.resumeRun(db, 203L).orElseThrow();
    List<Integer> path = findShortestDoorPath(state.doorMasks(), state.currentCell(), state.bossCell());
    check(!path.isEmpty(), "BFS must find a valid connected door path from cell 0 to cell 35");

    for (int dir : path) {
      Packet step = rift.handlePacket(db, 203L,
          new Packet(EndlessRiftSessionService.OP_RIFT_MOVE, new PacketWriter().u32(dir).toByteArray()));
      check(readStatus(step) == 0, "BFS step in direction " + dir + " must succeed");
    }

    RiftFloorState atBoss = rift.resumeRun(db, 203L).orElseThrow();
    check(atBoss.currentCell() == atBoss.bossCell(), "Runner must arrive at bossCell=35");
    check(rift.floorPhase(203L) == FloorPhase.BOSS_READY, "Arriving at bossCell must transition to BOSS_READY");

    Packet clearPkt = rift.handlePacket(db, 203L,
        new Packet(EndlessRiftSessionService.OP_RIFT_PROGRESS, new PacketWriter().u32(0).u8(1).toByteArray()));
    check(readStatus(clearPkt) == 0, "Boss defeat at BOSS_READY must return status 0");

    RiftFloorState floor2 = rift.resumeRun(db, 203L).orElseThrow();
    check(floor2.floor() == 2, "Legitimate clear must advance to floor 2");
    check(floor2.currentCell() == 0, "New floor must reset currentCell to 0");
    check(rift.floorPhase(203L) == FloorPhase.EXPLORING, "New floor must reset phase to EXPLORING");
    check(rift.pendingBlessingChoices(203L).size() == EndlessRiftSessionService.BLESSING_OFFER_SIZE,
        "Clearing floor 1 must offer 3 blessings");

    long goldBefore = queryLong(db, "SELECT gold FROM game_character WHERE id=203");
    RiftReward reward = rift.claimReward(db, 203L, 1);
    check(reward.claimed() && !reward.alreadyClaimed() && reward.gold() == 100 && reward.shards() == 3,
        "Floor 1 reward must settle with gold=100, shards=3");
    check(queryLong(db, "SELECT gold FROM game_character WHERE id=203") == goldBefore + 100L,
        "game_character.gold must increase by 100");
    check(queryLong(db, "SELECT count(*) FROM rift_reward_claims WHERE character_id=203") == 1L,
        "rift_reward_claims must contain 1 row for character 203");
  }

  private static void testRewardBoundsAndOverflowRejected(Database db) throws Exception {
    EndlessRiftSessionService rift = new EndlessRiftSessionService();
    // Resume character 203 who has maxClearedFloor = 1 and already claimed floor 1.
    long goldBefore = queryLong(db, "SELECT gold FROM game_character WHERE id=203");
    long claimsBefore = queryLong(db, "SELECT count(*) FROM rift_reward_claims WHERE character_id=203");

    int[] invalidFloors = {
        0, -1, Integer.MIN_VALUE, 2,
        EndlessRiftSessionService.MAX_FLOOR + 1, 21474837, Integer.MAX_VALUE
    };
    for (int floor : invalidFloors) {
      RiftReward r = rift.claimReward(db, 203L, floor);
      check(!r.claimed() && !r.alreadyClaimed() && r.gold() == 0 && r.shards() == 0,
          "claimReward must reject invalid/overflow floor=" + floor);

      Packet pkt = rift.handlePacket(db, 203L,
          new Packet(EndlessRiftSessionService.OP_RIFT_CLAIM_REWARD, new PacketWriter().u32(floor).toByteArray()));
      check(readStatus(pkt) == 1, "OP_RIFT_CLAIM_REWARD must return status 1 for floor=" + floor);
    }

    check(queryLong(db, "SELECT gold FROM game_character WHERE id=203") == goldBefore,
        "Rejected reward claims must not modify game_character.gold");
    check(queryLong(db, "SELECT count(*) FROM rift_reward_claims WHERE character_id=203") == claimsBefore,
        "Rejected reward claims must not insert into rift_reward_claims");
  }

  private static void testMaxFloorCapAndPersistedBounds(Database db) throws Exception {
    EndlessRiftSessionService rift = new EndlessRiftSessionService();
    long now = System.currentTimeMillis();

    // 1) Tampered persisted floors <= 0 or > MAX_FLOOR must be rejected on resume.
    int[] badPersistedFloors = {0, -5, EndlessRiftSessionService.MAX_FLOOR + 1, 21474837};
    for (int badFloor : badPersistedFloors) {
      upsertRawSession(db, 204L, 9001L, badFloor, 35, 0, "BOSS_READY", now);
      rift.disconnectSession(204L);
      boolean rejected = false;
      try {
        rift.resumeRun(db, 204L);
      } catch (IllegalStateException expected) {
        rejected = true;
      }
      check(rejected, "resumeRun must reject out-of-bounds persisted floor=" + badFloor);
    }

    // 2) Legitimate session at MAX_FLOOR (1000) in BOSS_READY clears floor 1000 without advancing to 1001.
    upsertRawSession(db, 204L, 9001L, EndlessRiftSessionService.MAX_FLOOR, 35, 999, "BOSS_READY", now);
    rift.disconnectSession(204L);
    RiftFloorState capState = rift.resumeRun(db, 204L).orElseThrow();
    check(capState.floor() == EndlessRiftSessionService.MAX_FLOOR, "Resumed session must be at MAX_FLOOR=1000");

    Packet clearCap = rift.handlePacket(db, 204L,
        new Packet(EndlessRiftSessionService.OP_RIFT_PROGRESS, new PacketWriter().u32(0).u8(1).toByteArray()));
    check(readStatus(clearCap) == 0, "Clearing MAX_FLOOR boss must succeed");
    RiftFloorState afterCapClear = rift.resumeRun(db, 204L).orElseThrow();
    check(afterCapClear.floor() == EndlessRiftSessionService.MAX_FLOOR,
        "Floor must not exceed MAX_FLOOR after clearing floor 1000");
    check(rift.floorPhase(204L) == FloorPhase.FLOOR_CLEARED,
        "Phase must stay FLOOR_CLEARED at MAX_FLOOR cap");

    Packet extraAdvance = rift.handlePacket(db, 204L,
        new Packet(EndlessRiftSessionService.OP_RIFT_PROGRESS, new PacketWriter().u32(0).u8(1).toByteArray()));
    check(readStatus(extraAdvance) == 1, "Advancing past MAX_FLOOR must be rejected with status 1");

    RiftReward capReward = rift.claimReward(db, 204L, EndlessRiftSessionService.MAX_FLOOR);
    check(capReward.claimed() && capReward.gold() == 100_000 && capReward.shards() == 1002,
        "MAX_FLOOR reward must settle safely without overflow");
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

  private static void upsertRawSession(
      Database db, long characterId, long seed, int floor, int cell,
      int maxCleared, String phase, long now) throws Exception {
    try (Connection conn = db.open()) {
      EndlessRiftSessionService.ensureSchema(conn);
      String sql = "INSERT INTO rift_sessions(character_id,seed,week_id,current_floor,current_cell,"
          + "max_cleared_floor,floor_phase,pending_blessings,active,updated_at) VALUES(?,?,1,?,?,?,?,'',1,?)"
          + " ON CONFLICT(character_id) DO UPDATE SET seed=excluded.seed,current_floor=excluded.current_floor,"
          + " current_cell=excluded.current_cell,max_cleared_floor=excluded.max_cleared_floor,"
          + " floor_phase=excluded.floor_phase,active=1,updated_at=excluded.updated_at";
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setLong(1, characterId);
        ps.setLong(2, seed);
        ps.setInt(3, floor);
        ps.setInt(4, cell);
        ps.setInt(5, maxCleared);
        ps.setString(6, phase);
        ps.setLong(7, now);
        ps.executeUpdate();
      }
    }
  }

  private static long queryLong(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery(sql)) {
      return rs.next() ? rs.getLong(1) : 0L;
    }
  }
}
