/* 【模块职责】管理有状态的无尽裂隙闯关会话，集成 WFC+AC-3 连通地牢拓扑与 Fisher 自然梯度首领自适应。
 * 【上游入口与下游输出】直接调用 RiftPreview.generateTopology 与 FisherPolicy，输出房间导航与楼层奖励。
 * 【线程模型与不变量】每个会话按 characterId 独立隔离并加同步锁，楼层拓扑保持全连通且熵不低于下界。
 * 【安全修改指南（供人类与轻量 AI 阅读）】楼层推进须经合法房间连通校验，严禁跳层或无种子随机。
 */

package org.jfzr.feature.zenith;

import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.SplittableRandom;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;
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

  public static final int MAX_BLESSINGS = 6;
  public static final int BLESSING_OFFER_SIZE = 3;
  public static final int MAX_FLOOR = RiftPreview.MAX_FLOOR;
  public static final long RESUME_TIMEOUT_MS = 15L * 60L * 1000L;
  public static final long DEFAULT_RUN_DURATION_MS = 30L * 60L * 1000L;
  private static final int MAX_DODGE_HISTORY = 64;

  private static final List<String> BLESSING_POOL = List.of(
      "BLESS_CRIT_SURGE", "BLESS_ARMOR_PIERCE", "BLESS_HASTE_STEP",
      "BLESS_LIFE_SIPHON", "BLESS_COOLDOWN_FLOW", "BLESS_SUPER_BREAKER",
      "BLESS_AEGIS_WARD", "BLESS_ELEMENTAL_ECHO", "BLESS_EXECUTIONER");

  private static final int GRID = 6;
  private static final int[] DIR_DR = {-1, 0, 1, 0};
  private static final int[] DIR_DC = {0, 1, 0, -1};

  public enum FloorPhase { EXPLORING, BOSS_READY, FLOOR_CLEARED, EXITED }

  public enum RiftAffix {
    VOLCANIC(1), FROSTBOUND(1),
    BERSERK_SPEED(2), IRON_FORTRESS(2),
    VAMPIRIC(3), NECROTIC_DECAY(3),
    TYRANNICAL(4), FORTIFIED(4);

    final int conflictGroup;

    RiftAffix(int conflictGroup) {
      this.conflictGroup = conflictGroup;
    }

    public boolean conflictsWith(RiftAffix other) {
      return other != null && this.conflictGroup == other.conflictGroup;
    }
  }

  public record RiftReward(boolean claimed, boolean alreadyClaimed, int floor, int gold, int shards) {}

  public record RiftLeaderboardEntry(long characterId, int bestFloor, long totalScore, long updatedAt) {}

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
    final long weekId;
    final FisherPolicy bossPolicy = new FisherPolicy();
    int floor;
    int currentCell;
    int bossCell;
    byte[] doorMasks;
    double lastEntropy = Math.log(3.0);
    boolean cleared;
    int maxClearedFloor;
    FloorPhase phase = FloorPhase.EXPLORING;
    List<RiftAffix> affixes = List.of();
    List<String> pendingBlessings = List.of();
    final Set<String> ownedBlessings = new LinkedHashSet<>();
    final Set<Integer> claimedFloors = ConcurrentHashMap.newKeySet();
    final ArrayDeque<Integer> dodgeHistory = new ArrayDeque<>(MAX_DODGE_HISTORY);
    long startedAt;
    long remainingMs;
    int deathCount;
    long lastUpdatedAt;

    MutableSession(long characterId, long seed, long weekId) {
      this(characterId, seed, weekId, RiftPreview.MIN_FLOOR);
    }

    MutableSession(long characterId, long seed, long weekId, int initialFloor) {
      this.characterId = characterId;
      this.seed = seed;
      this.weekId = weekId;
      long now = System.currentTimeMillis();
      this.startedAt = now;
      this.remainingMs = DEFAULT_RUN_DURATION_MS;
      this.deathCount = 0;
      this.lastUpdatedAt = now;
      loadFloorLocked(initialFloor);
    }

    void recordDodgeLocked(int dodgeLane) {
      if (dodgeHistory.size() >= MAX_DODGE_HISTORY) {
        dodgeHistory.removeFirst();
      }
      dodgeHistory.addLast(dodgeLane);
    }

    long deductElapsedLocked(long now) {
      long elapsed = Math.max(0L, now - lastUpdatedAt);
      remainingMs = Math.max(0L, remainingMs - elapsed);
      lastUpdatedAt = now;
      return remainingMs;
    }

    void advanceFloorLocked() {
      int nextFloor = this.floor + 1;
      if (nextFloor <= 0 || nextFloor > MAX_FLOOR) {
        throw new IllegalStateException("Rift floor out of bounds: " + nextFloor);
      }
      loadFloorLocked(nextFloor);
    }

    void loadFloorLocked(int targetFloor) {
      long floorSeed = RiftPreview.deriveFloorSeed(seed, targetFloor);
      this.floor = targetFloor;
      this.doorMasks = RiftPreview.generateTopology(floorSeed);
      this.currentCell = 0;
      this.bossCell = GRID * GRID - 1;
      this.cleared = false;
      this.phase = FloorPhase.EXPLORING;
      this.affixes = resolveAffixes(weekId, seed, targetFloor);
    }

    RiftFloorState snapshot() {
      return new RiftFloorState(
          characterId, seed, floor, currentCell, bossCell,
          doorMasks.clone(), bossPolicy.current(), lastEntropy, cleared);
    }
  }

  private record LockedRunSeed(long weekId, long seed) {}

  private static final SecureRandom SECURE_RANDOM = new SecureRandom();
  private final Map<Long, MutableSession> sessions = new ConcurrentHashMap<>();
  private final Map<Long, LockedRunSeed> unclearedExitedSeeds = new ConcurrentHashMap<>();
  private final ConcurrentHashMap<Long, Object> characterLocks = new ConcurrentHashMap<>();

  private <T> T withCharacterLock(long characterId, Supplier<T> action) {
    while (true) {
      Object lock = characterLocks.computeIfAbsent(characterId, ignored -> new Object());
      synchronized (lock) {
        if (characterLocks.get(characterId) == lock) {
          return action.get();
        }
      }
    }
  }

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
              + "week_id INTEGER NOT NULL DEFAULT 0,"
              + "current_floor INTEGER NOT NULL, current_cell INTEGER NOT NULL,"
              + "max_cleared_floor INTEGER NOT NULL DEFAULT 0,"
              + "floor_phase TEXT NOT NULL DEFAULT 'EXPLORING',"
              + "pending_blessings TEXT NOT NULL DEFAULT '',"
              + "active INTEGER NOT NULL DEFAULT 1, updated_at INTEGER NOT NULL,"
              + "started_at INTEGER NOT NULL DEFAULT 0,"
              + "remaining_ms INTEGER NOT NULL DEFAULT " + DEFAULT_RUN_DURATION_MS + ","
              + "death_count INTEGER NOT NULL DEFAULT 0,"
              + "boss_policy_csv TEXT NOT NULL DEFAULT '',"
              + "dodge_history_csv TEXT NOT NULL DEFAULT '')");
      ensureRiftSessionColumns(conn);
      st.execute(
          "CREATE TABLE IF NOT EXISTS rift_reward_claims ("
              + "character_id INTEGER NOT NULL, floor INTEGER NOT NULL,"
              + "gold_reward INTEGER NOT NULL, shard_reward INTEGER NOT NULL,"
              + "claimed_at INTEGER NOT NULL, PRIMARY KEY(character_id, floor))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS rift_session_blessings ("
              + "character_id INTEGER NOT NULL, blessing_id TEXT NOT NULL,"
              + "floor_acquired INTEGER NOT NULL, acquired_at INTEGER NOT NULL,"
              + "PRIMARY KEY(character_id, blessing_id))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS rift_leaderboard ("
              + "character_id INTEGER PRIMARY KEY, best_floor INTEGER NOT NULL,"
              + "total_score INTEGER NOT NULL, best_seed INTEGER NOT NULL,"
              + "updated_at INTEGER NOT NULL)");
    }
  }

  private static void ensureRiftSessionColumns(Connection conn) throws SQLException {
    Set<String> columns = new HashSet<>();
    try (Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery("PRAGMA table_info(rift_sessions)")) {
      while (rs.next()) {
        columns.add(rs.getString("name").toLowerCase(Locale.ROOT));
      }
    }
    try (Statement st = conn.createStatement()) {
      addMissingColumn(st, columns, "started_at", "INTEGER NOT NULL DEFAULT 0");
      addMissingColumn(st, columns, "remaining_ms",
          "INTEGER NOT NULL DEFAULT " + DEFAULT_RUN_DURATION_MS);
      addMissingColumn(st, columns, "death_count", "INTEGER NOT NULL DEFAULT 0");
      addMissingColumn(st, columns, "boss_policy_csv", "TEXT NOT NULL DEFAULT ''");
      addMissingColumn(st, columns, "dodge_history_csv", "TEXT NOT NULL DEFAULT ''");
    }
  }

  private static void addMissingColumn(
      Statement st, Set<String> columns, String name, String definition) throws SQLException {
    if (!columns.contains(name)) {
      st.execute("ALTER TABLE rift_sessions ADD COLUMN " + name + " " + definition);
    }
  }

  public static List<RiftAffix> resolveAffixes(long weekId, long runSeed, int floor) {
    if (floor <= 0 || floor > MAX_FLOOR) {
      throw new IllegalArgumentException("Rift floor must be within 1.." + MAX_FLOOR + ": " + floor);
    }
    int targetCount = 1;
    if (floor >= 6) {
      targetCount = 3;
    } else if (floor >= 3) {
      targetCount = 2;
    }
    RiftAffix[] all = RiftAffix.values();
    List<RiftAffix> chosen = new ArrayList<>(targetCount);
    SplittableRandom weeklyRng = new SplittableRandom(weekId * 0x9E3779B97F4A7C15L ^ 0x517CC1B727220A95L);
    chosen.add(all[weeklyRng.nextInt(all.length)]);
    SplittableRandom floorRng = new SplittableRandom(
        (weekId * 31L) ^ (runSeed * 0xBF58476D1CE4E5B9L) ^ (floor * 0x94D049BB133111EBL));
    for (int tries = 0; tries < 32 && chosen.size() < targetCount; tries++) {
      RiftAffix candidate = all[floorRng.nextInt(all.length)];
      if (!conflictsWithAny(chosen, candidate)) {
        chosen.add(candidate);
      }
    }
    return List.copyOf(chosen);
  }

  private static boolean conflictsWithAny(List<RiftAffix> chosen, RiftAffix candidate) {
    for (RiftAffix existing : chosen) {
      if (existing == candidate || existing.conflictsWith(candidate)) {
        return true;
      }
    }
    return false;
  }

  public RiftFloorState startRun(long characterId, long seed) {
    return startRun(characterId, seed, 0L);
  }

  public RiftFloorState startRun(long characterId, long seed, long weekId) {
    return withCharacterLock(characterId, () -> {
      MutableSession s = new MutableSession(characterId, seed, weekId);
      sessions.put(characterId, s);
      return s.snapshot();
    });
  }

  public RiftFloorState startDeterministicRunForTest(long characterId, long seed, long weekId) {
    return startRun(characterId, seed, weekId);
  }

  public FloorPhase floorPhase(long characterId) {
    return withCharacterLock(characterId, () -> {
      MutableSession s = require(characterId);
      synchronized (s) {
        return s.phase;
      }
    });
  }

  public static RiftPreview.FloorScaling floorScaling(int floor) {
    return RiftPreview.floorScaling(floor);
  }

  public RiftPreview.FloorScaling currentFloorScaling(long characterId) {
    MutableSession s = require(characterId);
    synchronized (s) {
      return RiftPreview.floorScaling(s.floor);
    }
  }

  public List<RiftAffix> currentAffixes(long characterId) {
    return withCharacterLock(characterId, () -> {
      MutableSession s = require(characterId);
      synchronized (s) {
        return s.affixes;
      }
    });
  }

  public List<String> pendingBlessingChoices(long characterId) {
    return withCharacterLock(characterId, () -> {
      MutableSession s = require(characterId);
      synchronized (s) {
        return s.pendingBlessings;
      }
    });
  }

  public List<String> ownedBlessings(long characterId) {
    return withCharacterLock(characterId, () -> {
      MutableSession s = require(characterId);
      synchronized (s) {
        return List.copyOf(s.ownedBlessings);
      }
    });
  }

  public long remainingMs(long characterId) {
    return withCharacterLock(characterId, () -> {
      MutableSession s = require(characterId);
      synchronized (s) {
        long elapsed = Math.max(0L, System.currentTimeMillis() - s.lastUpdatedAt);
        return Math.max(0L, s.remainingMs - elapsed);
      }
    });
  }

  public int deathCount(long characterId) {
    return withCharacterLock(characterId, () -> {
      MutableSession s = require(characterId);
      synchronized (s) {
        return s.deathCount;
      }
    });
  }

  public int recordDeath(long characterId) {
    return recordDeath(null, characterId);
  }

  public int recordDeath(Database db, long characterId) {
    return withCharacterLock(characterId, () -> {
      if (db != null && !sessions.containsKey(characterId)) {
        resumeRunLocked(db, characterId);
      }
      MutableSession s = require(characterId);
      ensureNotExpiredLocked(db, characterId, s);
      int updatedDeaths;
      synchronized (s) {
        if (s.phase == FloorPhase.EXITED) {
          throw new IllegalStateException("Rift session already exited");
        }
        s.deathCount++;
        updatedDeaths = s.deathCount;
      }
      persistSession(db, s, true, false);
      return updatedDeaths;
    });
  }

  public RiftFloorState moveDirection(long characterId, int dir) {
    return withCharacterLock(characterId, () -> {
      MutableSession s = require(characterId);
      ensureNotExpiredLocked(null, characterId, s);
      synchronized (s) {
        if (s.phase == FloorPhase.EXITED || s.phase == FloorPhase.FLOOR_CLEARED) {
          throw new IllegalStateException("Rift session cannot move in phase " + s.phase);
        }
        if (dir < 0 || dir > 3 || (s.doorMasks[s.currentCell] & (1 << dir)) == 0) {
          throw new IllegalArgumentException("Door closed in direction " + dir);
        }
        int r = s.currentCell / GRID + DIR_DR[dir];
        int c = s.currentCell % GRID + DIR_DC[dir];
        s.currentCell = r * GRID + c;
        if (s.currentCell == s.bossCell) {
          s.phase = FloorPhase.BOSS_READY;
        } else if (s.phase == FloorPhase.BOSS_READY) {
          s.phase = FloorPhase.EXPLORING;
        }
        return s.snapshot();
      }
    });
  }

  public RiftFloorState observePlayerDodgeAndAdvance(long characterId, int dodgeLane, boolean bossDefeated) {
    return withCharacterLock(characterId, () -> {
      MutableSession s = require(characterId);
      ensureNotExpiredLocked(null, characterId, s);
      synchronized (s) {
        if (s.phase == FloorPhase.EXITED) {
          throw new IllegalStateException("Rift session already exited");
        }
        if (bossDefeated && (s.phase != FloorPhase.BOSS_READY || s.currentCell != s.bossCell)) {
          throw new IllegalStateException(
              "Cannot clear rift floor before reaching boss cell: phase=" + s.phase + ", cell=" + s.currentCell);
        }
        FisherPolicy.Update u = s.bossPolicy.observe(dodgeLane);
        s.lastEntropy = u.entropy();
        s.recordDodgeLocked(dodgeLane);
        if (bossDefeated) {
          int clearedFloor = s.floor;
          s.cleared = true;
          s.phase = FloorPhase.FLOOR_CLEARED;
          s.maxClearedFloor = Math.max(s.maxClearedFloor, clearedFloor);
          s.pendingBlessings = rollBlessingChoices(s.seed, clearedFloor, s.ownedBlessings);
          if (clearedFloor < MAX_FLOOR) {
            s.advanceFloorLocked();
          }
        }
        return s.snapshot();
      }
    });
  }

  public List<String> chooseBlessing(Database db, long characterId, String blessingId) {
    return withCharacterLock(characterId, () -> {
      MutableSession s = require(characterId);
      ensureNotExpiredLocked(db, characterId, s);
      synchronized (s) {
        if (blessingId == null || !s.pendingBlessings.contains(blessingId)) {
          throw new IllegalArgumentException("Blessing not in current 3-pick-1 offer: " + blessingId);
        }
        if (s.ownedBlessings.contains(blessingId)) {
          throw new IllegalStateException("Duplicate blessing rejected: " + blessingId);
        }
        if (s.ownedBlessings.size() >= MAX_BLESSINGS) {
          throw new IllegalStateException("Blessing capacity limit reached");
        }
        int acquiredFloor = Math.max(1, s.maxClearedFloor);
        persistBlessingChoice(db, s, blessingId, acquiredFloor);
        s.ownedBlessings.add(blessingId);
        s.pendingBlessings = List.of();
        return List.copyOf(s.ownedBlessings);
      }
    });
  }

  public void disconnectSession(long characterId) {
    withCharacterLock(characterId, () -> {
      sessions.remove(characterId);
      return null;
    });
  }

  public Optional<RiftFloorState> resumeRun(Database db, long characterId) {
    if (characterId <= 0L) {
      return Optional.empty();
    }
    return withCharacterLock(characterId, () -> resumeRunLocked(db, characterId));
  }

  private Optional<RiftFloorState> resumeRunLocked(Database db, long characterId) {
    MutableSession active = sessions.get(characterId);
    if (active != null) {
      if (expireIfTimedOutLocked(db, characterId, active)) {
        return Optional.empty();
      }
      synchronized (active) {
        return Optional.of(active.snapshot());
      }
    }
    if (db == null || characterId <= 0L) {
      return Optional.empty();
    }
    MutableSession restored = loadActiveSession(db, characterId);
    if (restored == null) {
      return Optional.empty();
    }
    sessions.put(characterId, restored);
    return Optional.of(restored.snapshot());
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
      case OP_RIFT_ENTER -> handleEnterPacket(db, characterId);
      case OP_RIFT_MOVE -> handleMove(db, characterId, reader.remaining() >= 4 ? (int) reader.u32() : -1);
      case OP_RIFT_PROGRESS -> handleProgressFloor(
          db, characterId,
          reader.remaining() >= 4 ? (int) reader.u32() : 0,
          reader.remaining() >= 1 && reader.u8() != 0);
      case OP_RIFT_CLAIM_REWARD -> handleClaimReward(
          db, characterId, reader.remaining() >= 4 ? (int) reader.u32() : 0);
      case OP_RIFT_STATUS -> handleQueryStatus(db, characterId);
      case OP_RIFT_EXIT -> handleExit(db, characterId);
      default -> throw new IllegalArgumentException("Unsupported EndlessRift opcode");
    };
  }

  private Packet handleEnterPacket(Database db, long characterId) {
    return handleEnter(db, characterId, SECURE_RANDOM.nextLong(), currentUtcWeekId());
  }

  private static long currentUtcWeekId() {
    return Math.max(1L, Instant.now().getEpochSecond() / (7L * 86400L));
  }

  public Packet handleEnter(Database db, long characterId, long seed) {
    return handleEnter(db, characterId, seed, currentUtcWeekId());
  }

  public Packet handleEnter(Database db, long characterId, long seed, long weekId) {
    if (characterId <= 0L) {
      return statusPacket(S2C_RIFT_ENTER, 1, null);
    }
    return withCharacterLock(characterId, () -> {
      if (db != null && !characterExists(db, characterId)) {
        return statusPacket(S2C_RIFT_ENTER, 1, null);
      }
      long authoritativeWeekId = weekId > 0L ? weekId : currentUtcWeekId();
      RiftFloorState existing = findActiveSessionForWeek(db, characterId, authoritativeWeekId);
      if (existing != null) {
        return statusPacket(S2C_RIFT_ENTER, 0, existing);
      }
      long resolvedSeed = resolveRunSeed(db, characterId, seed, authoritativeWeekId);
      RiftFloorState state = startRun(characterId, resolvedSeed, authoritativeWeekId);
      unclearedExitedSeeds.remove(characterId);
      persistSession(db, sessions.get(characterId), true, true);
      return statusPacket(S2C_RIFT_ENTER, 0, state);
    });
  }

  private static boolean characterExists(Database db, long characterId) {
    String sql = "SELECT 1 FROM game_character WHERE id=?";
    try (Connection conn = db.open(); PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("EndlessRift character lookup failed", failure);
    }
  }

  private RiftFloorState findActiveSessionForWeek(Database db, long characterId, long weekId) {
    MutableSession active = sessions.get(characterId);
    if (active != null && !expireIfTimedOutLocked(db, characterId, active)) {
      synchronized (active) {
        if (active.phase != FloorPhase.EXITED && active.weekId == weekId) {
          return active.snapshot();
        }
      }
    }
    if (db == null) {
      return null;
    }
    MutableSession restored = loadActiveSession(db, characterId);
    if (restored != null && restored.phase != FloorPhase.EXITED && restored.weekId == weekId) {
      sessions.put(characterId, restored);
      return restored.snapshot();
    }
    return null;
  }

  private long resolveRunSeed(Database db, long characterId, long candidateSeed, long weekId) {
    if (db != null) {
      Long lockedDbSeed = findLockedUnclearedSeedDb(db, characterId, weekId);
      if (lockedDbSeed != null) {
        return lockedDbSeed;
      }
    }
    LockedRunSeed lockedMem = unclearedExitedSeeds.get(characterId);
    if (lockedMem != null && lockedMem.weekId() == weekId) {
      return lockedMem.seed();
    }
    return candidateSeed;
  }

  private static Long findLockedUnclearedSeedDb(Database db, long characterId, long weekId) {
    String sql = "SELECT seed FROM rift_sessions"
        + " WHERE character_id=? AND active=0 AND week_id=? AND max_cleared_floor=0";
    try (Connection conn = db.open()) {
      ensureSchema(conn);
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setLong(1, characterId);
        ps.setLong(2, weekId);
        try (ResultSet rs = ps.executeQuery()) {
          return rs.next() ? rs.getLong(1) : null;
        }
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("EndlessRift locked seed lookup failed", failure);
    }
  }

  public Packet handleMove(Database db, long characterId, int dir) {
    return withCharacterLock(characterId, () -> {
      try {
        if (db != null && !sessions.containsKey(characterId)) {
          resumeRunLocked(db, characterId);
        }
        MutableSession active = sessions.get(characterId);
        if (active != null) {
          ensureNotExpiredLocked(db, characterId, active);
        }
        RiftFloorState state = moveDirection(characterId, dir);
        persistSession(db, sessions.get(characterId), true, false);
        return statusPacket(S2C_RIFT_MOVE, 0, state);
      } catch (IllegalArgumentException | IllegalStateException rejected) {
        return statusPacket(S2C_RIFT_MOVE, 1, null);
      }
    });
  }

  public Packet handleProgressFloor(Database db, long characterId, int dodgeLane, boolean bossDefeated) {
    return withCharacterLock(characterId, () -> {
      try {
        if (db != null && !sessions.containsKey(characterId)) {
          resumeRunLocked(db, characterId);
        }
        MutableSession active = sessions.get(characterId);
        if (active != null) {
          ensureNotExpiredLocked(db, characterId, active);
        }
        RiftFloorState state = observePlayerDodgeAndAdvance(characterId, dodgeLane, bossDefeated);
        persistSession(db, sessions.get(characterId), true, false);
        return statusPacket(S2C_RIFT_PROGRESS, 0, state);
      } catch (IllegalArgumentException | IllegalStateException rejected) {
        return statusPacket(S2C_RIFT_PROGRESS, 1, null);
      }
    });
  }

  public RiftReward claimReward(Database db, long characterId, int floor) {
    if (characterId <= 0L || floor < 1 || floor > MAX_FLOOR) {
      return new RiftReward(false, false, floor, 0, 0);
    }
    return withCharacterLock(characterId, () -> {
      MutableSession s = sessions.get(characterId);
      if (s == null && db != null) {
        resumeRunLocked(db, characterId);
        s = sessions.get(characterId);
      }
      if (s == null) {
        return new RiftReward(false, false, floor, 0, 0);
      }
      if (expireIfTimedOutLocked(db, characterId, s)) {
        return new RiftReward(false, false, floor, 0, 0);
      }
      int maxCleared;
      long seed;
      synchronized (s) {
        maxCleared = s.maxClearedFloor;
        seed = s.seed;
      }
      if (floor > maxCleared) {
        return new RiftReward(false, false, floor, 0, 0);
      }
      int gold;
      int shards;
      try {
        gold = Math.multiplyExact(100, floor);
        shards = Math.addExact(2, floor);
      } catch (ArithmeticException overflow) {
        return new RiftReward(false, false, floor, 0, 0);
      }
      if (db != null) {
        RiftReward reward = claimRewardDb(db, characterId, seed, floor, gold, shards);
        if (reward.claimed() || reward.alreadyClaimed()) {
          s.claimedFloors.add(floor);
        }
        return reward;
      }
      if (!s.claimedFloors.add(floor)) {
        return new RiftReward(false, true, floor, 0, 0);
      }
      return new RiftReward(true, false, floor, gold, shards);
    });
  }

  private RiftReward claimRewardDb(
      Database db, long characterId, long seed, int floor, int gold, int shards) {
    long now = System.currentTimeMillis();
    try (Connection conn = db.open(); WriteTxn tx = WriteTxn.withFiveSecondWait(conn)) {
      ensureSchema(conn);
      String sql = "INSERT INTO rift_reward_claims"
          + "(character_id,floor,gold_reward,shard_reward,claimed_at) VALUES(?,?,?,?,?)"
          + " ON CONFLICT(character_id,floor) DO NOTHING";
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setLong(1, characterId);
        ps.setInt(2, floor);
        ps.setInt(3, gold);
        ps.setInt(4, shards);
        ps.setLong(5, now);
        if (ps.executeUpdate() == 0) {
          requireExistingClaim(conn, characterId, floor);
          tx.commit();
          return new RiftReward(false, true, floor, 0, 0);
        }
      }
      creditRiftGold(conn, characterId, gold);
      upsertLeaderboard(conn, characterId, floor, floor * 1000L + gold + shards * 50L, seed, now);
      tx.commit();
      return new RiftReward(true, false, floor, gold, shards);
    } catch (SQLException failure) {
      throw new IllegalStateException("EndlessRift reward claim failed", failure);
    }
  }

  private static void upsertLeaderboard(
      Connection conn, long characterId, int floor, long score, long seed, long now)
      throws SQLException {
    String sql = "INSERT INTO rift_leaderboard(character_id,best_floor,total_score,best_seed,updated_at)"
        + " VALUES(?,?,?,?,?) ON CONFLICT(character_id) DO UPDATE SET"
        + " best_floor=max(best_floor,excluded.best_floor),"
        + " total_score=max(total_score,excluded.total_score),"
        + " best_seed=CASE WHEN excluded.best_floor>=best_floor THEN excluded.best_seed ELSE best_seed END,"
        + " updated_at=excluded.updated_at";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      ps.setInt(2, floor);
      ps.setLong(3, score);
      ps.setLong(4, seed);
      ps.setLong(5, now);
      ps.executeUpdate();
    }
  }

  public List<RiftLeaderboardEntry> leaderboard(Database db, int limit) {
    if (db == null || limit <= 0) {
      return List.of();
    }
    String sql = "SELECT character_id,best_floor,total_score,updated_at FROM rift_leaderboard"
        + " ORDER BY best_floor DESC, total_score DESC, updated_at ASC, character_id ASC LIMIT ?";
    List<RiftLeaderboardEntry> rows = new ArrayList<>();
    try (Connection conn = db.open()) {
      ensureSchema(conn);
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setInt(1, Math.min(limit, 500));
        readLeaderboardRows(ps, rows);
      }
      return List.copyOf(rows);
    } catch (SQLException failure) {
      throw new IllegalStateException("EndlessRift leaderboard query failed", failure);
    }
  }

  private static void readLeaderboardRows(PreparedStatement ps, List<RiftLeaderboardEntry> rows)
      throws SQLException {
    try (ResultSet rs = ps.executeQuery()) {
      while (rs.next()) {
        rows.add(new RiftLeaderboardEntry(
            rs.getLong(1), rs.getInt(2), rs.getLong(3), rs.getLong(4)));
      }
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
    return handleQueryStatus(null, characterId);
  }

  public Packet handleQueryStatus(Database db, long characterId) {
    return withCharacterLock(characterId, () -> {
      MutableSession s = sessions.get(characterId);
      if (s == null && db != null) {
        resumeRunLocked(db, characterId);
        s = sessions.get(characterId);
      }
      if (s == null) {
        return statusPacket(S2C_RIFT_STATUS, 1, null);
      }
      try {
        if (expireIfTimedOutLocked(db, characterId, s)) {
          return statusPacket(S2C_RIFT_STATUS, 1, null);
        }
      } catch (IllegalStateException failure) {
        log.warn("Unable to persist expired rift status for character {}", characterId, failure);
        return statusPacket(S2C_RIFT_STATUS, 1, null);
      }
      synchronized (s) {
        return statusPacket(S2C_RIFT_STATUS, 0, s.snapshot());
      }
    });
  }

  public Packet handleExit(Database db, long characterId) {
    while (true) {
      Object lock = characterLocks.computeIfAbsent(characterId, ignored -> new Object());
      synchronized (lock) {
        if (characterLocks.get(characterId) != lock) {
          continue;
        }
        try {
          return handleExitLocked(db, characterId);
        } finally {
          if (!sessions.containsKey(characterId)) {
            characterLocks.remove(characterId, lock);
          }
        }
      }
    }
  }

  private Packet handleExitLocked(Database db, long characterId) {
    if (db != null && !sessions.containsKey(characterId)) {
      resumeRunLocked(db, characterId);
    }
    MutableSession removed = sessions.remove(characterId);
    if (removed == null) {
      return new Packet(S2C_RIFT_EXIT, new PacketWriter().u32(1).u32(0).toByteArray());
    }
    int maxCleared;
    long exitWeekId;
    long exitSeed;
    synchronized (removed) {
      removed.phase = FloorPhase.EXITED;
      maxCleared = removed.maxClearedFloor;
      exitWeekId = removed.weekId;
      exitSeed = removed.seed;
    }
    if (maxCleared == 0) {
      unclearedExitedSeeds.put(characterId, new LockedRunSeed(exitWeekId, exitSeed));
    } else {
      unclearedExitedSeeds.remove(characterId);
    }
    persistSession(db, removed, false, false);
    return new Packet(S2C_RIFT_EXIT, new PacketWriter().u32(0).u32(maxCleared).toByteArray());
  }

  private void persistSession(Database db, MutableSession s, boolean active, boolean resetRun) {
    if (db == null || s == null) {
      return;
    }
    try (Connection conn = db.open(); WriteTxn tx = WriteTxn.withFiveSecondWait(conn)) {
      ensureSchema(conn);
      if (resetRun) {
        try (PreparedStatement del = conn.prepareStatement(
            "DELETE FROM rift_session_blessings WHERE character_id=?")) {
          del.setLong(1, s.characterId);
          del.executeUpdate();
        }
      }
      writeSessionRow(conn, s, active, resetRun, null);
      tx.commit();
    } catch (SQLException failure) {
      throw new IllegalStateException("EndlessRift session persist failed", failure);
    }
  }

  private static void writeSessionRow(
      Connection conn, MutableSession s, boolean active, boolean resetRun, String pendingCsvOverride)
      throws SQLException {
    long now = System.currentTimeMillis();
    RiftFloorState st;
    int maxCleared;
    String phaseName;
    String pendingCsv;
    long startedAt;
    long remainingMs;
    int deathCount;
    String bossPolicyCsv;
    String dodgeHistoryCsv;
    synchronized (s) {
      remainingMs = s.deductElapsedLocked(now);
      st = s.snapshot();
      maxCleared = s.maxClearedFloor;
      phaseName = s.phase.name();
      pendingCsv = pendingCsvOverride != null ? pendingCsvOverride : String.join(",", s.pendingBlessings);
      startedAt = s.startedAt;
      deathCount = s.deathCount;
      bossPolicyCsv = formatPolicyCsv(st.bossPolicy());
      dodgeHistoryCsv = formatDodgeHistoryCsv(s.dodgeHistory);
    }
    String maxClearedExpr = resetRun
        ? "max_cleared_floor=excluded.max_cleared_floor"
        : "max_cleared_floor=max(max_cleared_floor,excluded.max_cleared_floor)";
    String sql = "INSERT INTO rift_sessions"
        + "(character_id,seed,week_id,current_floor,current_cell,max_cleared_floor,"
        + "floor_phase,pending_blessings,active,updated_at,started_at,remaining_ms,"
        + "death_count,boss_policy_csv,dodge_history_csv)"
        + " VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)"
        + " ON CONFLICT(character_id) DO UPDATE SET"
        + " seed=excluded.seed,week_id=excluded.week_id,current_floor=excluded.current_floor,"
        + " current_cell=excluded.current_cell,"
        + " " + maxClearedExpr + ","
        + " floor_phase=excluded.floor_phase,pending_blessings=excluded.pending_blessings,"
        + " active=excluded.active,updated_at=excluded.updated_at,"
        + " started_at=excluded.started_at,remaining_ms=excluded.remaining_ms,"
        + " death_count=excluded.death_count,boss_policy_csv=excluded.boss_policy_csv,"
        + " dodge_history_csv=excluded.dodge_history_csv";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, st.characterId());
      ps.setLong(2, st.seed());
      ps.setLong(3, s.weekId);
      ps.setInt(4, st.floor());
      ps.setInt(5, st.currentCell());
      ps.setInt(6, maxCleared);
      ps.setString(7, phaseName);
      ps.setString(8, pendingCsv);
      ps.setInt(9, active ? 1 : 0);
      ps.setLong(10, now);
      ps.setLong(11, startedAt);
      ps.setLong(12, remainingMs);
      ps.setInt(13, deathCount);
      ps.setString(14, bossPolicyCsv);
      ps.setString(15, dodgeHistoryCsv);
      ps.executeUpdate();
    }
  }

  private void persistBlessingChoice(Database db, MutableSession s, String blessingId, int floor) {
    if (db == null) {
      return;
    }
    String sql = "INSERT INTO rift_session_blessings(character_id,blessing_id,floor_acquired,acquired_at)"
        + " VALUES(?,?,?,?)";
    try (Connection conn = db.open(); WriteTxn tx = WriteTxn.withFiveSecondWait(conn)) {
      ensureSchema(conn);
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setLong(1, s.characterId);
        ps.setString(2, blessingId);
        ps.setInt(3, floor);
        ps.setLong(4, System.currentTimeMillis());
        ps.executeUpdate();
      }
      writeSessionRow(conn, s, true, false, "");
      tx.commit();
    } catch (SQLException failure) {
      throw new IllegalStateException("EndlessRift blessing persist failed", failure);
    }
  }

  private MutableSession loadActiveSession(Database db, long characterId) {
    String sql = "SELECT seed,week_id,current_floor,current_cell,max_cleared_floor,"
        + "floor_phase,pending_blessings,updated_at,started_at,remaining_ms,"
        + "death_count,dodge_history_csv FROM rift_sessions WHERE character_id=? AND active=1";
    long now = System.currentTimeMillis();
    try (Connection conn = db.open(); WriteTxn tx = WriteTxn.withFiveSecondWait(conn)) {
      ensureSchema(conn);
      MutableSession restored = readSessionRow(conn, sql, characterId, now);
      if (restored == null) {
        tx.commit();
        return null;
      }
      loadBlessingsAndClaims(conn, characterId, restored);
      refreshResumedSessionRow(conn, characterId, restored.remainingMs, now);
      tx.commit();
      return restored;
    } catch (SQLException failure) {
      throw new IllegalStateException("EndlessRift session resume failed", failure);
    }
  }

  private static MutableSession readSessionRow(
      Connection conn, String sql, long characterId, long now) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        long updatedAt = rs.getLong(8);
        long savedRemainingMs = rs.getLong(10);
        long offlineMs = Math.max(0L, now - updatedAt);
        long remainingAfterOffline = savedRemainingMs - offlineMs;
        if (offlineMs > RESUME_TIMEOUT_MS || remainingAfterOffline <= 0L) {
          expireSessionRow(conn, characterId, now);
          return null;
        }
        int savedFloor = rs.getInt(3);
        if (savedFloor <= 0 || savedFloor > MAX_FLOOR) {
          throw new IllegalStateException("Invalid persisted rift floor: " + savedFloor);
        }
        int savedMaxCleared = rs.getInt(5);
        if (savedMaxCleared < 0 || savedMaxCleared > MAX_FLOOR) {
          throw new IllegalStateException("Invalid persisted max cleared rift floor: " + savedMaxCleared);
        }
        MutableSession s = new MutableSession(characterId, rs.getLong(1), rs.getLong(2), savedFloor);
        s.currentCell = Math.clamp(rs.getInt(4), 0, GRID * GRID - 1);
        s.maxClearedFloor = savedMaxCleared;
        s.phase = parsePhase(rs.getString(6));
        s.pendingBlessings = parseCsv(rs.getString(7));
        long savedStartedAt = rs.getLong(9);
        s.startedAt = savedStartedAt > 0L ? savedStartedAt : updatedAt;
        s.remainingMs = remainingAfterOffline;
        s.deathCount = Math.max(0, rs.getInt(11));
        s.lastUpdatedAt = now;
        replayDodgeHistory(s, rs.getString(12));
        return s;
      }
    }
  }

  private static void expireSessionRow(Connection conn, long characterId, long now)
      throws SQLException {
    String sql = "UPDATE rift_sessions SET active=0, floor_phase='EXITED', remaining_ms=0,"
        + " updated_at=? WHERE character_id=? AND active=1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, now);
      ps.setLong(2, characterId);
      ps.executeUpdate();
    }
  }

  private void ensureNotExpiredLocked(Database db, long characterId, MutableSession s) {
    if (expireIfTimedOutLocked(db, characterId, s)) {
      throw new IllegalStateException("Rift session expired");
    }
  }

  private boolean expireIfTimedOutLocked(Database db, long characterId, MutableSession s) {
    long now = System.currentTimeMillis();
    int maxCleared;
    long exitWeekId;
    long exitSeed;
    synchronized (s) {
      if (s.deductElapsedLocked(now) > 0L) {
        return false;
      }
      s.phase = FloorPhase.EXITED;
      s.remainingMs = 0L;
      maxCleared = s.maxClearedFloor;
      exitWeekId = s.weekId;
      exitSeed = s.seed;
    }
    sessions.remove(characterId, s);
    if (maxCleared == 0) {
      unclearedExitedSeeds.put(characterId, new LockedRunSeed(exitWeekId, exitSeed));
    } else {
      unclearedExitedSeeds.remove(characterId);
    }
    if (db != null) {
      expireSessionDb(db, characterId, now);
    }
    return true;
  }

  private static void expireSessionDb(Database db, long characterId, long now) {
    try (Connection conn = db.open(); WriteTxn tx = WriteTxn.withFiveSecondWait(conn)) {
      ensureSchema(conn);
      expireSessionRow(conn, characterId, now);
      tx.commit();
    } catch (SQLException failure) {
      throw new IllegalStateException("EndlessRift session timeout persist failed", failure);
    }
  }

  private static void refreshResumedSessionRow(
      Connection conn, long characterId, long remainingMs, long now) throws SQLException {
    String sql = "UPDATE rift_sessions SET remaining_ms=?, updated_at=?"
        + " WHERE character_id=? AND active=1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, remainingMs);
      ps.setLong(2, now);
      ps.setLong(3, characterId);
      ps.executeUpdate();
    }
  }

  private static void replayDodgeHistory(MutableSession s, String dodgeHistoryCsv) {
    if (dodgeHistoryCsv == null || dodgeHistoryCsv.isBlank()) {
      return;
    }
    for (String part : dodgeHistoryCsv.split(",")) {
      String trimmed = part.trim();
      if (trimmed.isEmpty()) {
        continue;
      }
      try {
        int lane = Integer.parseInt(trimmed);
        if (lane >= 0 && lane < 3) {
          FisherPolicy.Update u = s.bossPolicy.observe(lane);
          s.lastEntropy = u.entropy();
          s.recordDodgeLocked(lane);
        }
      } catch (NumberFormatException ignored) {
        log.warn("Ignoring malformed dodge history token '{}' for character {}", trimmed, s.characterId);
      }
    }
  }

  private static String formatPolicyCsv(double[] policy) {
    if (policy == null || policy.length == 0) {
      return "";
    }
    StringBuilder sb = new StringBuilder();
    for (int i = 0; i < policy.length; i++) {
      if (i > 0) {
        sb.append(',');
      }
      sb.append(String.format(Locale.ROOT, "%.17g", policy[i]));
    }
    return sb.toString();
  }

  private static String formatDodgeHistoryCsv(ArrayDeque<Integer> dodgeHistory) {
    if (dodgeHistory.isEmpty()) {
      return "";
    }
    StringBuilder sb = new StringBuilder(dodgeHistory.size() * 2);
    boolean first = true;
    for (int lane : dodgeHistory) {
      if (!first) {
        sb.append(',');
      }
      sb.append(lane);
      first = false;
    }
    return sb.toString();
  }

  private static void loadBlessingsAndClaims(Connection conn, long characterId, MutableSession s)
      throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT blessing_id FROM rift_session_blessings WHERE character_id=? ORDER BY acquired_at ASC")) {
      ps.setLong(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next() && s.ownedBlessings.size() < MAX_BLESSINGS) {
          s.ownedBlessings.add(rs.getString(1));
        }
      }
    }
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT floor FROM rift_reward_claims WHERE character_id=?")) {
      ps.setLong(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          s.claimedFloors.add(rs.getInt(1));
        }
      }
    }
  }

  private static List<String> rollBlessingChoices(long seed, int clearedFloor, Set<String> owned) {
    if (owned.size() >= MAX_BLESSINGS) {
      return List.of();
    }
    List<String> available = new ArrayList<>();
    for (String id : BLESSING_POOL) {
      if (!owned.contains(id)) {
        available.add(id);
      }
    }
    SplittableRandom rng = new SplittableRandom(
        (seed * 0x9E3779B97F4A7C15L) ^ (clearedFloor * 0xBF58476D1CE4E5B9L) ^ 0x424C455353L);
    List<String> offer = new ArrayList<>(BLESSING_OFFER_SIZE);
    while (!available.isEmpty() && offer.size() < BLESSING_OFFER_SIZE) {
      offer.add(available.remove(rng.nextInt(available.size())));
    }
    return List.copyOf(offer);
  }

  private static FloorPhase parsePhase(String name) {
    if (name == null || name.isBlank()) {
      return FloorPhase.EXPLORING;
    }
    try {
      return FloorPhase.valueOf(name);
    } catch (IllegalArgumentException invalid) {
      return FloorPhase.EXPLORING;
    }
  }

  private static List<String> parseCsv(String csv) {
    if (csv == null || csv.isBlank()) {
      return List.of();
    }
    List<String> items = new ArrayList<>();
    for (String part : csv.split(",")) {
      if (!part.isBlank()) {
        items.add(part);
      }
    }
    return List.copyOf(items);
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
