/* 【模块职责】管理有状态的无尽裂隙闯关会话，集成 WFC+AC-3 连通地牢拓扑与 Fisher 自然梯度首领自适应。
 * 【上游入口与下游输出】直接调用 RiftPreview.generateTopology 与 FisherPolicy，输出房间导航与楼层奖励。
 * 【线程模型与不变量】每个会话按 characterId 独立隔离并加同步锁，楼层拓扑保持全连通且熵不低于下界。
 * 【安全修改指南（供人类与轻量 AI 阅读）】楼层推进须经合法房间连通校验，严禁跳层或无种子随机。
 */

package org.jfzr.feature.zenith;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Map;
import java.util.Set;
import java.util.SplittableRandom;
import java.util.concurrent.ConcurrentHashMap;
import org.jfzr.data.Database;
import org.jfzr.feature.WriteTxn;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.pvp.arena.FisherPolicy;
import org.jfzr.stage.RiftPreview;

public final class EndlessRiftSessionService {
  private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(EndlessRiftSessionService.class);
  public static final int OP_RIFT_ENTER = 0xF901;
  public static final int OP_RIFT_MOVE = 0xF902;
  public static final int OP_RIFT_PROGRESS = 0xF903;
  public static final int OP_RIFT_CLAIM_REWARD = 0xF904;
  public static final int OP_RIFT_STATUS = 0xF905;
  public static final int OP_RIFT_EXIT = 0xF906;

  public static final int S2C_RIFT_ENTER = 0xF911;
  public static final int S2C_RIFT_MOVE = 0xF912;
  public static final int S2C_RIFT_PROGRESS = 0xF913;
  public static final int S2C_RIFT_CLAIM_REWARD = 0xF914;
  public static final int S2C_RIFT_STATUS = 0xF915;
  public static final int S2C_RIFT_EXIT = 0xF916;

  public static final Set<Integer> SUPPORTED_OPCODES = Set.of(
      OP_RIFT_ENTER, OP_RIFT_MOVE, OP_RIFT_PROGRESS,
      OP_RIFT_CLAIM_REWARD, OP_RIFT_STATUS, OP_RIFT_EXIT);

  private static final int GRID = 6;
  private static final int[] DIR_DR = {-1, 0, 1, 0};
  private static final int[] DIR_DC = {0, 1, 0, -1};

  public record RiftReward(boolean claimed, boolean alreadyClaimed, int floor, int gold, int shards) {}

  public record RiftFloorState(
      long characterId,
      long seed,
      int floor,
      int currentCell,
      int bossCell,
      byte[] doorMasks,
      double[] bossPolicy,
      double bossEntropy,
      boolean floorCleared) {}

  private static final class MutableSession {
    final long characterId;
    final long seed;
    final SplittableRandom floorRng;
    final FisherPolicy bossPolicy = new FisherPolicy();
    int floor;
    int currentCell;
    int bossCell;
    byte[] doorMasks;
    double lastEntropy = Math.log(3.0);
    boolean cleared;
    int maxClearedFloor;
    final Set<Integer> claimedFloors = ConcurrentHashMap.newKeySet();

    MutableSession(long characterId, long seed) {
      this.characterId = characterId;
      this.seed = seed;
      this.floorRng = new SplittableRandom(seed);
      advanceFloorLocked();
    }

    void advanceFloorLocked() {
      this.floor++;
      this.doorMasks = RiftPreview.generateTopology(floorRng.nextLong());
      this.currentCell = 0;
      this.bossCell = GRID * GRID - 1;
      this.cleared = false;
    }

    RiftFloorState snapshot() {
      return new RiftFloorState(
          characterId, seed, floor, currentCell, bossCell,
          doorMasks.clone(), bossPolicy.current(), lastEntropy, cleared);
    }
  }

  private final Map<Long, MutableSession> sessions = new ConcurrentHashMap<>();

  public static boolean supports(int opcode) {
    return SUPPORTED_OPCODES.contains(opcode);
  }

  public static void ensureSchema(Database db) throws SQLException {
    try (Connection conn = db.open(); WriteTxn tx = new WriteTxn(conn)) {
      ensureSchema(conn);
      tx.commit();
    }
  }

  public static void ensureSchema(Connection conn) throws SQLException {
    try (Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE IF NOT EXISTS rift_sessions ("
              + "character_id INTEGER PRIMARY KEY, seed INTEGER NOT NULL,"
              + "current_floor INTEGER NOT NULL, current_cell INTEGER NOT NULL,"
              + "max_cleared_floor INTEGER NOT NULL DEFAULT 0,"
              + "active INTEGER NOT NULL DEFAULT 1, updated_at INTEGER NOT NULL)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS rift_reward_claims ("
              + "character_id INTEGER NOT NULL, floor INTEGER NOT NULL,"
              + "gold_reward INTEGER NOT NULL, shard_reward INTEGER NOT NULL,"
              + "claimed_at INTEGER NOT NULL, PRIMARY KEY(character_id, floor))");
    }
  }

  public RiftFloorState startRun(long characterId, long seed) {
    MutableSession s = new MutableSession(characterId, seed);
    sessions.put(characterId, s);
    return s.snapshot();
  }

  public RiftFloorState moveDirection(long characterId, int dir) {
    MutableSession s = require(characterId);
    synchronized (s) {
      if (dir < 0 || dir > 3 || (s.doorMasks[s.currentCell] & (1 << dir)) == 0) {
        throw new IllegalArgumentException("Door closed in direction " + dir);
      }
      int r = s.currentCell / GRID + DIR_DR[dir];
      int c = s.currentCell % GRID + DIR_DC[dir];
      s.currentCell = r * GRID + c;
      return s.snapshot();
    }
  }

  public RiftFloorState observePlayerDodgeAndAdvance(long characterId, int dodgeLane, boolean bossDefeated) {
    MutableSession s = require(characterId);
    synchronized (s) {
      FisherPolicy.Update u = s.bossPolicy.observe(dodgeLane);
      s.lastEntropy = u.entropy();
      if (bossDefeated) {
        s.cleared = true;
        s.maxClearedFloor = Math.max(s.maxClearedFloor, s.floor);
        s.advanceFloorLocked();
      }
      return s.snapshot();
    }
  }

  public Packet handlePacket(long characterId, Packet packet) {
    return handlePacket(null, characterId, packet);
  }

  public Packet handlePacket(Database db, long characterId, Packet packet) {
    if (packet == null || !supports(packet.opcode())) {
      throw new IllegalArgumentException("Unsupported EndlessRift opcode");
    }
    PacketReader reader = new PacketReader(packet.body() == null ? new byte[0] : packet.body());
    return switch (packet.opcode()) {
      case OP_RIFT_ENTER -> handleEnter(db, characterId,
          reader.remaining() >= 8 ? reader.u64() : System.nanoTime());
      case OP_RIFT_MOVE -> handleMove(db, characterId, reader.remaining() >= 4 ? (int) reader.u32() : -1);
      case OP_RIFT_PROGRESS -> handleProgressFloor(
          db, characterId,
          reader.remaining() >= 4 ? (int) reader.u32() : 0,
          reader.remaining() >= 1 && reader.u8() != 0);
      case OP_RIFT_CLAIM_REWARD -> handleClaimReward(
          db, characterId, reader.remaining() >= 4 ? (int) reader.u32() : 0);
      case OP_RIFT_STATUS -> handleQueryStatus(characterId);
      case OP_RIFT_EXIT -> handleExit(db, characterId);
      default -> throw new IllegalArgumentException("Unsupported EndlessRift opcode");
    };
  }

  public Packet handleEnter(Database db, long characterId, long seed) {
    if (characterId <= 0L) {
      return statusPacket(S2C_RIFT_ENTER, 1, null);
    }
    RiftFloorState state = startRun(characterId, seed);
    persistSession(db, state, 0, true);
    return statusPacket(S2C_RIFT_ENTER, 0, state);
  }

  public Packet handleMove(Database db, long characterId, int dir) {
    try {
      RiftFloorState state = moveDirection(characterId, dir);
      MutableSession s = sessions.get(characterId);
      persistSession(db, state, s == null ? 0 : s.maxClearedFloor, true);
      return statusPacket(S2C_RIFT_MOVE, 0, state);
    } catch (IllegalArgumentException | IllegalStateException rejected) {
      return statusPacket(S2C_RIFT_MOVE, 1, null);
    }
  }

  public Packet handleProgressFloor(Database db, long characterId, int dodgeLane, boolean bossDefeated) {
    try {
      RiftFloorState state = observePlayerDodgeAndAdvance(characterId, dodgeLane, bossDefeated);
      MutableSession s = sessions.get(characterId);
      persistSession(db, state, s == null ? 0 : s.maxClearedFloor, true);
      return statusPacket(S2C_RIFT_PROGRESS, 0, state);
    } catch (IllegalArgumentException | IllegalStateException rejected) {
      return statusPacket(S2C_RIFT_PROGRESS, 1, null);
    }
  }

  public RiftReward claimReward(Database db, long characterId, int floor) {
    MutableSession s = sessions.get(characterId);
    if (s == null || floor <= 0 || floor > s.maxClearedFloor) {
      return new RiftReward(false, false, floor, 0, 0);
    }
    int gold = 100 * floor;
    int shards = 2 + floor;
    if (db != null) {
      return claimRewardDb(db, characterId, floor, gold, shards);
    }
    if (!s.claimedFloors.add(floor)) {
      return new RiftReward(false, true, floor, 0, 0);
    }
    return new RiftReward(true, false, floor, gold, shards);
  }

  private RiftReward claimRewardDb(Database db, long characterId, int floor, int gold, int shards) {
    try (Connection conn = db.open(); WriteTxn tx = new WriteTxn(conn)) {
      ensureSchema(conn);
      String sql = "INSERT INTO rift_reward_claims"
          + "(character_id,floor,gold_reward,shard_reward,claimed_at) VALUES(?,?,?,?,?)"
          + " ON CONFLICT(character_id,floor) DO NOTHING";
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setLong(1, characterId);
        ps.setInt(2, floor);
        ps.setInt(3, gold);
        ps.setInt(4, shards);
        ps.setLong(5, System.currentTimeMillis());
        if (ps.executeUpdate() == 0) {
          requireExistingClaim(conn, characterId, floor);
          tx.commit();
          return new RiftReward(false, true, floor, 0, 0);
        }
      }
      creditRiftGold(conn, characterId, gold);
      tx.commit();
      return new RiftReward(true, false, floor, gold, shards);
    } catch (SQLException failure) {
      throw new IllegalStateException("EndlessRift reward claim failed", failure);
    }
  }

  private static void requireExistingClaim(Connection conn, long characterId, int floor) throws SQLException {
    String sql = "SELECT 1 FROM rift_reward_claims WHERE character_id=? AND floor=?";
    try (var claim = conn.prepareStatement(sql)) {
      claim.setLong(1, characterId);
      claim.setInt(2, floor);
      try (var rows = claim.executeQuery()) {
        if (!rows.next()) {
          throw new SQLException("Rift reward receipt was not persisted");
        }
      }
    }
  }

  // Same signed-32-bit wallet limit as ordinary progression rewards. This claim and its
  // existing shard entitlement are committed only if the named character actually receives gold.
  private static void creditRiftGold(Connection conn, long characterId, int gold) throws SQLException {
    String sql = "UPDATE game_character SET gold=gold+? WHERE id=? AND gold BETWEEN 0 AND ?";
    try (var wallet = conn.prepareStatement(sql)) {
      wallet.setInt(1, gold);
      wallet.setLong(2, characterId);
      wallet.setLong(3, (long) Integer.MAX_VALUE - gold);
      if (wallet.executeUpdate() != 1) {
        throw new SQLException("Rift reward could not credit the character wallet");
      }
    }
  }

  public Packet handleClaimReward(Database db, long characterId, int floor) {
    RiftReward r;
    try {
      r = claimReward(db, characterId, floor);
    } catch (IllegalStateException failure) {
      log.warn("Unable to settle rift floor {} for character {}", floor, characterId, failure);
      r = new RiftReward(false, false, floor, 0, 0);
    }
    int code = 1;
    if (r.claimed()) {
      code = 0;
    } else if (r.alreadyClaimed()) {
      code = 2;
    }
    return new Packet(S2C_RIFT_CLAIM_REWARD,
        new PacketWriter().u32(code).u32(r.floor()).u32(r.gold()).u32(r.shards()).toByteArray());
  }

  public Packet handleQueryStatus(long characterId) {
    MutableSession s = sessions.get(characterId);
    if (s == null) {
      return statusPacket(S2C_RIFT_STATUS, 1, null);
    }
    synchronized (s) {
      return statusPacket(S2C_RIFT_STATUS, 0, s.snapshot());
    }
  }

  public Packet handleExit(Database db, long characterId) {
    MutableSession removed = sessions.remove(characterId);
    if (removed == null) {
      return new Packet(S2C_RIFT_EXIT, new PacketWriter().u32(1).u32(0).toByteArray());
    }
    persistSession(db, removed.snapshot(), removed.maxClearedFloor, false);
    return new Packet(S2C_RIFT_EXIT, new PacketWriter().u32(0).u32(removed.maxClearedFloor).toByteArray());
  }

  private void persistSession(Database db, RiftFloorState st, int maxCleared, boolean active) {
    if (db == null || st == null) {
      return;
    }
    try (Connection conn = db.open(); WriteTxn tx = new WriteTxn(conn)) {
      ensureSchema(conn);
      String sql = "INSERT INTO rift_sessions(character_id,seed,current_floor,current_cell,max_cleared_floor,active,updated_at)"
          + " VALUES(?,?,?,?,?,?,?) ON CONFLICT(character_id) DO UPDATE SET"
          + " seed=excluded.seed,current_floor=excluded.current_floor,current_cell=excluded.current_cell,"
          + "max_cleared_floor=max(max_cleared_floor,excluded.max_cleared_floor),"
          + "active=excluded.active,updated_at=excluded.updated_at";
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setLong(1, st.characterId());
        ps.setLong(2, st.seed());
        ps.setInt(3, st.floor());
        ps.setInt(4, st.currentCell());
        ps.setInt(5, maxCleared);
        ps.setInt(6, active ? 1 : 0);
        ps.setLong(7, System.currentTimeMillis());
        ps.executeUpdate();
      }
      tx.commit();
    } catch (SQLException failure) {
      throw new IllegalStateException("EndlessRift session persist failed", failure);
    }
  }

  private static Packet statusPacket(int s2cOp, int status, RiftFloorState st) {
    PacketWriter w = new PacketWriter().u32(status);
    if (st == null) {
      return new Packet(s2cOp, w.u32(0).u32(0).u32(0).toByteArray());
    }
    w.u32(st.floor()).u32(st.currentCell()).u32(st.bossCell()).u8(st.floorCleared() ? 1 : 0)
        .u32(st.doorMasks().length).bytes(st.doorMasks()).f64(st.bossEntropy());
    return new Packet(s2cOp, w.toByteArray());
  }

  private MutableSession require(long characterId) {
    MutableSession s = sessions.get(characterId);
    if (s == null) {
      throw new IllegalStateException("No active rift run for character " + characterId);
    }
    return s;
  }
}
