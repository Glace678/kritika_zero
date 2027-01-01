// 【模块职责】管理观战房间状态、角色战斗选择/取消、混沌塔难度校验、掷骰防重摇与城镇木桩峰值持久状态机。
// 【上游入口与下游输出】StageVisitRequests 与 P12CombatStageService 委派调用；读写 g12_* 与 p12_progression_state。
// 【线程模型与不变量】所有状态迁移均先校验合法性与前置状态，非法或截断报文不落库；木桩峰值跨重启单调递增。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更状态机或边界后运行 LoopG12StageRankingEventRegression 与 P12AllWavesRegression。

package org.jfzr.feature;

import io.netty.channel.Channel;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.NavigableSet;
import java.util.Objects;
import java.util.OptionalLong;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.DoubleSupplier;
import org.jfzr.combat.ChaosTowerPlanFiles;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.StageInfoDao;
import org.jfzr.data.dao.VipEffectsDao;
import org.jfzr.game.GameContext;
import org.jfzr.handler.GameHandler;
import org.jfzr.net.WriteBatchScope;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.NativeRequestEnvelope;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.P12BinaryWireCodec.ContainerPayload;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.StageCombatState;
import org.jfzr.protocol.TownCombatPowerSync;
import org.jfzr.session.Session;
import org.jfzr.world.stage.ParallelMazeRules;
import org.jfzr.world.stage.StageEntryResourceTxn;
import org.jfzr.world.stage.StageReferences;
import org.jfzr.world.zenithboss.WorldBossQueries;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class StageLobbyStateStore {
  private static final Logger log = LoggerFactory.getLogger(StageLobbyStateStore.class);
  public static final int MAX_CHAOS_DIFFICULTY = 10;
  public static final long MAX_VALID_VILLAGE_DPS = 10_000_000_000L;
  public static final long MAX_ONLINE_VILLAGE_DPS_DELTA = 100_000_000L;
  public static final String KEY_VILLAGE_DPS_PEAK = "village_dps_peak";
  public static final String KEY_VILLAGE_DPS_SESSION = "village_dps_session";
  public static final long WATCHABLE_ROOM_TTL_MS = 30L * 60L * 1000L;
  public static final int MAX_SPECTATORS_PER_ROOM = 32;
  public static final long DEFAULT_DICE_ROUND_TTL_MS = 120_000L;
  public static final int DEFAULT_RECHALLENGE_FATIGUE_COST = 1;
  public static final String INTRUSION_MISSED_DROP_ID = "__MISSED__";
  public static final int S2C_WATCH_LOAD_END = 27408;
  public static final int S2C_CHANGE_SECTOR_LOAD_END = 31622;
  public static final int S2C_STAGE_MOVE_FINISHED = 19661;
  private static final long VILLAGE_DPS_WARN_INTERVAL_MS = 30_000L;
  private static final long WATCHABLE_PURGE_MIN_INTERVAL_MS = 5_000L;
  private static final int LOBBY_LOCK_STRIPES = 64;
  private static final int MAX_RATE_LIMIT_CHARACTERS = 8192;
  private static final int MAX_ACTIVE_DICE_ROUNDS_PER_CHAR = 16;
  private static final int MAX_DICE_ROUND_TRACKED_CHARS = 8192;
  private static final int MAX_OFFLINE_UNREGISTERED_DICE_ROLLS = 64;
  private static final long OFFLINE_DICE_QUOTA_WINDOW_MS = 60_000L;
  private static final long RATE_WINDOW_MS = 10_000L;
  static final RateLimitPolicy RATE_WATCH_STAGE = new RateLimitPolicy(6, RATE_WINDOW_MS);
  static final RateLimitPolicy RATE_ROLE_COMBAT_SELECT = new RateLimitPolicy(16, RATE_WINDOW_MS);
  static final RateLimitPolicy RATE_TRANSFORM_MONSTER = new RateLimitPolicy(12, RATE_WINDOW_MS);
  static final RateLimitPolicy RATE_REQUEST_RECHALLENGE = new RateLimitPolicy(4, RATE_WINDOW_MS);
  static final RateLimitPolicy RATE_ROLE_COMBAT_CANCEL = new RateLimitPolicy(16, RATE_WINDOW_MS);
  static final RateLimitPolicy RATE_SELECT_CHAOS_DIFFICULTY = new RateLimitPolicy(10, RATE_WINDOW_MS);
  static final RateLimitPolicy RATE_ROLL_DICE = new RateLimitPolicy(8, RATE_WINDOW_MS);
  static final RateLimitPolicy RATE_CHANGE_VILLAGE_DPS = new RateLimitPolicy(10, RATE_WINDOW_MS);
  static final RateLimitPolicy RATE_AVAILABLE_START_STAGE = new RateLimitPolicy(10, RATE_WINDOW_MS);
  static final RateLimitPolicy RATE_ROLE_CHANGE_READY = new RateLimitPolicy(16, RATE_WINDOW_MS);
  static final RateLimitPolicy RATE_STAGE_RESTART_READY = new RateLimitPolicy(10, RATE_WINDOW_MS);
  static final RateLimitPolicy RATE_REQUEST_ROLE_SELECT = new RateLimitPolicy(16, RATE_WINDOW_MS);
  static final RateLimitPolicy RATE_ADD_ACTION_COMMAND = new RateLimitPolicy(10, RATE_WINDOW_MS);
  static final RateLimitPolicy RATE_JOIN_TEST_VILLAGE = new RateLimitPolicy(10, RATE_WINDOW_MS);
  static final RateLimitPolicy RATE_JOIN_TEST_STAGE = new RateLimitPolicy(10, RATE_WINDOW_MS);
  static final RateLimitPolicy RATE_RENEW_PRACTICE = new RateLimitPolicy(10, RATE_WINDOW_MS);
  static final RateLimitPolicy RATE_TELEPORT_GUIDE_POPUP = new RateLimitPolicy(3, RATE_WINDOW_MS);
  static final RateLimitPolicy RATE_INTRUSION_NPC_POP = new RateLimitPolicy(60, RATE_WINDOW_MS);
  static final RateLimitPolicy RATE_RENEW_NPC_SUMMON = new RateLimitPolicy(3, RATE_WINDOW_MS);
  private static final ConcurrentHashMap<Integer, Long> VILLAGE_DPS_WARN_AT =
      new ConcurrentHashMap<>();
  private static final SecureRandom DICE_RNG = new SecureRandom();
  private static volatile DoubleSupplier intrusionRollOverride;
  private static volatile Clock clock = Clock.systemUTC();
  private static final ConcurrentHashMap<Integer, Session> TRACKED_HOST_SESSIONS =
      new ConcurrentHashMap<>();
  private static final ConcurrentHashMap<Long, Set<Integer>> ROOM_SPECTATORS =
      new ConcurrentHashMap<>();
  private static final ConcurrentHashMap<Integer, Long> SPECTATOR_ROOM =
      new ConcurrentHashMap<>();
  private static final ConcurrentHashMap<Integer, Session> SPECTATOR_SESSIONS =
      new ConcurrentHashMap<>();
  private static final ReentrantLock WATCH_ROOM_LOCK = new ReentrantLock();
  private static volatile long lastWatchablePurgeAtMs = Long.MIN_VALUE;
  private static final ReentrantLock[] LOBBY_CHAR_LOCKS = createLobbyLocks();
  private static final ConcurrentHashMap<Integer, ConcurrentHashMap<Integer, RateWindow>>
      RATE_LIMIT_WINDOWS = new ConcurrentHashMap<>();
  private static final ConcurrentHashMap<Integer, ConcurrentHashMap<Integer, Long>>
      ACTIVE_DICE_ROUNDS = new ConcurrentHashMap<>();
  private static final ConcurrentHashMap<Integer, RateWindow> OFFLINE_DICE_QUOTA =
      new ConcurrentHashMap<>();

  private static final String[] SCHEMA_DDL = {
    "CREATE TABLE IF NOT EXISTS g12_watchable_stage_room ("
        + "room_number INTEGER PRIMARY KEY, "
        + "host_character_id INTEGER NOT NULL, "
        + "stage_hash INTEGER NOT NULL, "
        + "sector_id TEXT NOT NULL, "
        + "difficulty INTEGER NOT NULL, "
        + "route_index INTEGER NOT NULL DEFAULT 0, "
        + "is_pvp INTEGER NOT NULL DEFAULT 0, "
        + "classes_csv TEXT NOT NULL DEFAULT '', "
        + "state TEXT NOT NULL DEFAULT 'ACTIVE', "
        + "updated_at INTEGER NOT NULL)",
    "CREATE TABLE IF NOT EXISTS g12_dice_roll_log ("
        + "character_id INTEGER NOT NULL, "
        + "round_id INTEGER NOT NULL, "
        + "roll_value INTEGER NOT NULL, "
        + "rolled_at INTEGER NOT NULL, "
        + "PRIMARY KEY (character_id, round_id))",
    "CREATE TABLE IF NOT EXISTS g12_stage_intrusion_run ("
        + "character_id INTEGER NOT NULL, "
        + "run_key TEXT NOT NULL, "
        + "stage_id TEXT NOT NULL, "
        + "npc_id TEXT NOT NULL, "
        + "drop_id TEXT NOT NULL DEFAULT '', "
        + "triggered_at INTEGER NOT NULL, "
        + "PRIMARY KEY (character_id, run_key))",
    "CREATE TABLE IF NOT EXISTS g12_stage_transform_state ("
        + "character_id INTEGER NOT NULL, "
        + "run_key TEXT NOT NULL, "
        + "stage_id TEXT NOT NULL, "
        + "target_serial INTEGER NOT NULL, "
        + "npc_id TEXT NOT NULL, "
        + "source_table TEXT NOT NULL DEFAULT '', "
        + "base_npc_id TEXT NOT NULL DEFAULT '', "
        + "npc_rank TEXT NOT NULL DEFAULT '', "
        + "npc_level INTEGER NOT NULL DEFAULT 0, "
        + "move_position INTEGER NOT NULL DEFAULT 0, "
        + "updated_at INTEGER NOT NULL, "
        + "PRIMARY KEY (character_id, run_key))"
  };

  private static final String[] STATIC_NPC_TABLES = {"Npc", "NamedNpc", "NpcInfo"};
  private static final String[] TRANSFORM_WHITELIST_TABLES = {
    "NpcTransformInfo", "MonsterTransformWhitelist", "NpcTransformMap"
  };

  private StageLobbyStateStore() {}

  public static void setIntrusionRollSupplierForTest(DoubleSupplier supplier) {
    intrusionRollOverride = supplier;
  }

  static double nextIntrusionRoll(SecureRandom fallback) {
    DoubleSupplier override = intrusionRollOverride;
    return override != null ? override.getAsDouble() : fallback.nextDouble();
  }

  public record WatchableRoom(
      long roomNumber,
      int hostCharacterId,
      int stageHash,
      String sectorId,
      int difficulty,
      int routeIndex,
      boolean pvp,
      List<Integer> classes) {}

  private record DiceOutcome(boolean accepted, int rollValue) {}

  record RateLimitPolicy(int maxPermits, long windowMs) {}

  record GuardedRequest(boolean allowed, Packet payloadPacket, String rejectReason) {
    static GuardedRequest ok(Packet packet) {
      return new GuardedRequest(true, packet, "");
    }

    static GuardedRequest reject(String reason) {
      return new GuardedRequest(false, null, reason);
    }
  }

  private static final class RateWindow {
    private final long[] timestamps;
    private int count;

    RateWindow(int maxPermits) {
      this.timestamps = new long[Math.max(1, maxPermits)];
    }

    synchronized boolean tryAcquire(long nowMs, long windowMs) {
      int writeIdx = 0;
      for (int i = 0; i < count; i++) {
        long ts = timestamps[i];
        if (ts <= nowMs && nowMs - ts < windowMs) {
          timestamps[writeIdx++] = ts;
        }
      }
      count = writeIdx;
      if (count >= timestamps.length) {
        return false;
      }
      timestamps[count++] = nowMs;
      return true;
    }
  }

  private static ReentrantLock[] createLobbyLocks() {
    ReentrantLock[] locks = new ReentrantLock[LOBBY_LOCK_STRIPES];
    for (int i = 0; i < locks.length; i++) {
      locks[i] = new ReentrantLock();
    }
    return locks;
  }

  static ReentrantLock lobbyLockFor(int characterId) {
    return LOBBY_CHAR_LOCKS[Math.floorMod(characterId, LOBBY_LOCK_STRIPES)];
  }

  static GuardedRequest guardClientRequest(
      Session clientSession,
      int characterId,
      Packet packet,
      int opcode,
      RateLimitPolicy policy) {
    if (characterId <= 0) {
      return GuardedRequest.reject("invalid_character");
    }
    if (clientSession != null && clientSession.characterId() != characterId) {
      return GuardedRequest.reject("character_mismatch");
    }
    Packet effectivePacket;
    if (isOnlineSession(clientSession)) {
      if (!clientSession.channel().isActive() || clientSession.isRevoked()) {
        return GuardedRequest.reject("inactive_or_revoked");
      }
      String account = clientSession.account();
      if (account == null || account.isBlank()) {
        return GuardedRequest.reject("unbound_account");
      }
      if (packet == null) {
        return GuardedRequest.reject("missing_packet");
      }
      try {
        byte[] payload = NativeRequestEnvelope.payload(packet, 0, 65526);
        effectivePacket = new Packet(opcode, payload);
      } catch (IllegalArgumentException invalid) {
        return GuardedRequest.reject("invalid_envelope");
      }
    } else {
      if (clientSession != null && clientSession.isRevoked()) {
        return GuardedRequest.reject("revoked_session");
      }
      effectivePacket = packet == null ? new Packet(opcode, new byte[0]) : packet;
    }
    if (policy != null && policy.maxPermits() > 0 && policy.windowMs() > 0L) {
      if (!tryConsumeRateLimit(characterId, opcode, policy, clock.millis())) {
        return GuardedRequest.reject("rate_limited");
      }
    }
    return GuardedRequest.ok(effectivePacket);
  }

  private static boolean tryConsumeRateLimit(
      int characterId, int opcode, RateLimitPolicy policy, long nowMs) {
    if (RATE_LIMIT_WINDOWS.size() >= MAX_RATE_LIMIT_CHARACTERS
        && !RATE_LIMIT_WINDOWS.containsKey(characterId)) {
      RATE_LIMIT_WINDOWS.clear();
    }
    ConcurrentHashMap<Integer, RateWindow> byOpcode =
        RATE_LIMIT_WINDOWS.computeIfAbsent(characterId, ignored -> new ConcurrentHashMap<>());
    RateWindow window =
        byOpcode.computeIfAbsent(opcode, ignored -> new RateWindow(policy.maxPermits()));
    return window.tryAcquire(nowMs, policy.windowMs());
  }

  public static void openDiceRound(int characterId, int roundId, long ttlMs) {
    if (characterId <= 0 || roundId <= 0) {
      return;
    }
    long now = clock.millis();
    long effectiveTtl = ttlMs > 0L ? ttlMs : DEFAULT_DICE_ROUND_TTL_MS;
    if (ACTIVE_DICE_ROUNDS.size() >= MAX_DICE_ROUND_TRACKED_CHARS
        && !ACTIVE_DICE_ROUNDS.containsKey(characterId)) {
      ACTIVE_DICE_ROUNDS.clear();
    }
    ConcurrentHashMap<Integer, Long> rounds =
        ACTIVE_DICE_ROUNDS.computeIfAbsent(characterId, ignored -> new ConcurrentHashMap<>());
    synchronized (rounds) {
      pruneExpiredDiceRoundsLocked(rounds, now);
      if (rounds.size() >= MAX_ACTIVE_DICE_ROUNDS_PER_CHAR && !rounds.containsKey(roundId)) {
        evictOldestDiceRoundLocked(rounds);
      }
      rounds.put(roundId, now + effectiveTtl);
    }
  }

  public static void closeDiceRound(int characterId, int roundId) {
    if (characterId <= 0 || roundId <= 0) {
      return;
    }
    ConcurrentHashMap<Integer, Long> rounds = ACTIVE_DICE_ROUNDS.get(characterId);
    if (rounds == null) {
      return;
    }
    synchronized (rounds) {
      rounds.remove(roundId);
      if (rounds.isEmpty()) {
        ACTIVE_DICE_ROUNDS.remove(characterId, rounds);
      }
    }
  }

  public static void clearDiceRounds(int characterId) {
    if (characterId <= 0) {
      return;
    }
    ACTIVE_DICE_ROUNDS.remove(characterId);
    OFFLINE_DICE_QUOTA.remove(characterId);
  }

  private static void pruneExpiredDiceRoundsLocked(
      ConcurrentHashMap<Integer, Long> rounds, long now) {
    rounds.entrySet().removeIf(entry -> entry.getValue() == null || entry.getValue() <= now);
  }

  private static void evictOldestDiceRoundLocked(ConcurrentHashMap<Integer, Long> rounds) {
    Integer oldestKey = null;
    long oldestExp = Long.MAX_VALUE;
    for (Map.Entry<Integer, Long> entry : rounds.entrySet()) {
      long exp = entry.getValue() == null ? 0L : entry.getValue();
      if (exp < oldestExp) {
        oldestExp = exp;
        oldestKey = entry.getKey();
      }
    }
    if (oldestKey != null) {
      rounds.remove(oldestKey);
    }
  }

  private static boolean isDiceRoundActive(int characterId, int roundId, long now) {
    ConcurrentHashMap<Integer, Long> rounds = ACTIVE_DICE_ROUNDS.get(characterId);
    if (rounds == null) {
      return false;
    }
    synchronized (rounds) {
      pruneExpiredDiceRoundsLocked(rounds, now);
      if (rounds.isEmpty()) {
        ACTIVE_DICE_ROUNDS.remove(characterId, rounds);
        return false;
      }
      Long expiresAt = rounds.get(roundId);
      return expiresAt != null && expiresAt > now;
    }
  }

  private static boolean hasRegisteredDiceRounds(int characterId, long now) {
    ConcurrentHashMap<Integer, Long> rounds = ACTIVE_DICE_ROUNDS.get(characterId);
    if (rounds == null) {
      return false;
    }
    synchronized (rounds) {
      pruneExpiredDiceRoundsLocked(rounds, now);
      if (rounds.isEmpty()) {
        ACTIVE_DICE_ROUNDS.remove(characterId, rounds);
        return false;
      }
      return true;
    }
  }

  private static boolean tryConsumeOfflineDiceQuota(int characterId, long now) {
    if (OFFLINE_DICE_QUOTA.size() >= MAX_DICE_ROUND_TRACKED_CHARS
        && !OFFLINE_DICE_QUOTA.containsKey(characterId)) {
      OFFLINE_DICE_QUOTA.clear();
    }
    RateWindow quota =
        OFFLINE_DICE_QUOTA.computeIfAbsent(
            characterId, ignored -> new RateWindow(MAX_OFFLINE_UNREGISTERED_DICE_ROLLS));
    return quota.tryAcquire(now, OFFLINE_DICE_QUOTA_WINDOW_MS);
  }

  public record IntrusionRunRecord(
      int characterId, String runKey, String stageId, String npcId, String dropId, long triggeredAt) {
    public boolean triggered() {
      return npcId != null && !npcId.isBlank() && !INTRUSION_MISSED_DROP_ID.equals(dropId);
    }
  }

  public record TransformState(
      int characterId,
      String runKey,
      String stageId,
      int targetSerial,
      String npcId,
      String sourceTable,
      String baseNpcId,
      String npcRank,
      int npcLevel,
      boolean movePosition,
      long updatedAt) {}

  private record NpcTransformProfile(
      String npcId, String sourceTable, String baseNpcId, String rank, int level, double maxHp) {}

  private record StaticNpcLookup(boolean catalogPresent, NpcTransformProfile profile) {}

  public static void ensureSchema(Connection conn) throws SQLException {
    try (Statement stmt = conn.createStatement()) {
      for (String ddl : SCHEMA_DDL) {
        stmt.execute(ddl);
      }
      if (!hasWatchableClassesColumn(conn)) {
        stmt.execute("ALTER TABLE g12_watchable_stage_room ADD COLUMN classes_csv TEXT NOT NULL DEFAULT ''");
      }
    }
  }

  public static void useClock(Clock customClock) {
    clock = Objects.requireNonNull(customClock, "clock");
    lastWatchablePurgeAtMs = Long.MIN_VALUE;
  }

  public static void resetClock() {
    clock = Clock.systemUTC();
    lastWatchablePurgeAtMs = Long.MIN_VALUE;
  }

  public static void observeSession(Session session) {
    if (session != null && session.characterId() > 0) {
      TRACKED_HOST_SESSIONS.put(session.characterId(), session);
    }
  }

  public static void forgetSession(int characterId) {
    if (characterId > 0) {
      TRACKED_HOST_SESSIONS.remove(characterId);
      VILLAGE_DPS_WARN_AT.remove(characterId);
      RATE_LIMIT_WINDOWS.remove(characterId);
      clearDiceRounds(characterId);
      unregisterSpectator(characterId);
    }
  }

  public static boolean isHostSessionTracked(int characterId) {
    return characterId > 0 && TRACKED_HOST_SESSIONS.containsKey(characterId);
  }

  public static Set<Integer> spectatorsForRoom(long roomNumber) {
    WATCH_ROOM_LOCK.lock();
    try {
      Set<Integer> ids = ROOM_SPECTATORS.get(roomNumber);
      if (ids == null || ids.isEmpty()) {
        return Set.of();
      }
      return Set.copyOf(ids);
    } finally {
      WATCH_ROOM_LOCK.unlock();
    }
  }

  public static List<Session> spectatorSessionsForRoom(long roomNumber) {
    WATCH_ROOM_LOCK.lock();
    try {
      Set<Integer> ids = ROOM_SPECTATORS.get(roomNumber);
      if (ids == null || ids.isEmpty()) {
        return List.of();
      }
      List<Session> active = new ArrayList<>();
      for (Integer id : List.copyOf(ids)) {
        Session session = SPECTATOR_SESSIONS.get(id);
        if (session == null
            || session.isRevoked()
            || (session.channel() != null && !session.channel().isActive())) {
          unregisterSpectatorLocked(id);
          continue;
        }
        active.add(session);
      }
      return List.copyOf(active);
    } finally {
      WATCH_ROOM_LOCK.unlock();
    }
  }

  public static void unregisterSpectator(int characterId) {
    if (characterId <= 0) {
      return;
    }
    WATCH_ROOM_LOCK.lock();
    try {
      unregisterSpectatorLocked(characterId);
    } finally {
      WATCH_ROOM_LOCK.unlock();
    }
  }

  private static void unregisterSpectatorLocked(int characterId) {
    Long previousRoom = SPECTATOR_ROOM.remove(characterId);
    SPECTATOR_SESSIONS.remove(characterId);
    if (previousRoom != null) {
      Set<Integer> members = ROOM_SPECTATORS.get(previousRoom);
      if (members != null) {
        members.remove(characterId);
        if (members.isEmpty()) {
          ROOM_SPECTATORS.remove(previousRoom, members);
        }
      }
    }
  }

  public static void registerWatchableRoom(
      P12WaveStateDao dao, long roomNumber, int hostCharacterId, int stageHash,
      String sectorId, int difficulty, int routeIndex, boolean pvp) {
    List<Integer> hostClasses = resolveHostClasses(dao, hostCharacterId);
    registerWatchableRoom(
        dao, roomNumber, hostCharacterId, stageHash, sectorId, difficulty, routeIndex, pvp, hostClasses);
  }

  public static void registerWatchableRoom(
      P12WaveStateDao dao,
      long roomNumber,
      int hostCharacterId,
      int stageHash,
      String sectorId,
      int difficulty,
      int routeIndex,
      boolean pvp,
      List<Integer> classes) {
    if (dao == null || roomNumber <= 0L || hostCharacterId <= 0 || sectorId == null || sectorId.isBlank()) {
      return;
    }
    List<Integer> effectiveClasses =
        classes == null || classes.isEmpty() ? resolveHostClasses(dao, hostCharacterId) : classes;
    String classesCsv = encodeClassesCsv(effectiveClasses);
    long now = clock.millis();
    WATCH_ROOM_LOCK.lock();
    try {
      dao.runAtomic(true, conn -> {
        ensureSchema(conn);
        String sql =
            "INSERT INTO g12_watchable_stage_room "
                + "(room_number, host_character_id, stage_hash, sector_id, difficulty, route_index, "
                + "is_pvp, classes_csv, state, updated_at) "
                + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, 'ACTIVE', ?) "
                + "ON CONFLICT(room_number) DO UPDATE SET host_character_id = excluded.host_character_id, "
                + "stage_hash = excluded.stage_hash, sector_id = excluded.sector_id, "
                + "difficulty = excluded.difficulty, route_index = excluded.route_index, "
                + "is_pvp = excluded.is_pvp, classes_csv = excluded.classes_csv, "
                + "state = 'ACTIVE', updated_at = excluded.updated_at";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
          ps.setLong(1, roomNumber);
          ps.setInt(2, hostCharacterId);
          ps.setInt(3, stageHash);
          ps.setString(4, sectorId.trim());
          ps.setInt(5, difficulty);
          ps.setInt(6, routeIndex);
          ps.setInt(7, pvp ? 1 : 0);
          ps.setString(8, classesCsv);
          ps.setLong(9, now);
          ps.executeUpdate();
        }
        return null;
      });
    } finally {
      WATCH_ROOM_LOCK.unlock();
    }
  }

  public static void closeWatchableRoom(P12WaveStateDao dao, long roomNumber) {
    if (dao == null || roomNumber <= 0L) {
      return;
    }
    long now = clock.millis();
    WATCH_ROOM_LOCK.lock();
    try {
      clearRoomSpectatorsLocked(roomNumber);
      dao.runAtomic(true, conn -> {
        ensureSchema(conn);
        String sql =
            "UPDATE g12_watchable_stage_room SET state = 'CLOSED', updated_at = ? WHERE room_number = ?";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
          ps.setLong(1, now);
          ps.setLong(2, roomNumber);
          ps.executeUpdate();
        }
        return null;
      });
    } finally {
      WATCH_ROOM_LOCK.unlock();
    }
  }

  static void handleWatchStage(
      P12WaveStateDao dao, int characterId, Packet packet, Map<String, Object> overrides) {
    handleWatchStage(dao, characterId, null, packet, overrides);
  }

  static void handleWatchStage(
      P12WaveStateDao dao,
      int characterId,
      Session clientSession,
      Packet packet,
      Map<String, Object> overrides) {
    GuardedRequest guard =
        guardClientRequest(
            clientSession, characterId, packet, P12CombatStageService.OP_WATCH_STAGE, RATE_WATCH_STAGE);
    if (!guard.allowed()) {
      rejectWatchStage(overrides);
      return;
    }
    byte[] body = guard.payloadPacket().body();
    long roomNumber = body.length >= 4 ? Integer.toUnsignedLong(P12WireDecoders.readIntAt(body, 0)) : 0L;
    if (dao == null || roomNumber <= 0L || isInCombatDungeon(clientSession)) {
      rejectWatchStage(overrides);
      return;
    }
    long now = clock.millis();
    WatchableRoom room;
    WATCH_ROOM_LOCK.lock();
    try {
      purgeExpiredWatchableRoomsIfDueLocked(dao, now);
      room = findActiveRoom(dao, roomNumber, now);
      if (room == null || room.hostCharacterId() == characterId) {
        rejectWatchStage(overrides);
        return;
      }
      if (isHostUnavailableForWatch(room.hostCharacterId(), clientSession)) {
        closeWatchableRoom(dao, room.roomNumber());
        rejectWatchStage(overrides);
        return;
      }
      Set<Integer> currentSpectators = ROOM_SPECTATORS.get(room.roomNumber());
      if (currentSpectators != null
          && !currentSpectators.contains(characterId)
          && currentSpectators.size() >= MAX_SPECTATORS_PER_ROOM) {
        rejectWatchStage(overrides);
        return;
      }
      registerSpectatorLocked(room.roomNumber(), characterId, clientSession);
      try {
        dao.upsertProgressionState(
            characterId, "watching_room_number", Long.toString(room.roomNumber()),
            (int) Math.min(Integer.MAX_VALUE, room.roomNumber()));
      } catch (RuntimeException failure) {
        unregisterSpectatorLocked(characterId);
        throw failure;
      }
    } finally {
      WATCH_ROOM_LOCK.unlock();
    }
    overrides.put("StageHash", room.stageHash());
    overrides.put("SectorId", room.sectorId());
    overrides.put("Difficulty", room.difficulty());
    overrides.put("SelectedRouteIndex", room.routeIndex());
    overrides.put("IsPvp", room.pvp());
    overrides.put("RoomNumber", room.roomNumber());
    if (!room.classes().isEmpty()) {
      overrides.put("Classes", encodeClassesPayload(room.classes()));
    }
    if (isOnlineSession(clientSession) && clientSession.channel().isActive()) {
      Packet watchLoadEnd = buildWatchLoadEndPacket(room.hostCharacterId());
      if (watchLoadEnd != null) {
        overrides.put(WorldBossQueries.PUSH_PACKETS_KEY, List.of(watchLoadEnd));
      }
    }
  }

  static void handleRoleCombatSelect(
      P12WaveStateDao dao, int characterId, Packet packet, Map<String, Object> overrides) {
    handleRoleCombatSelect(dao, characterId, null, packet, overrides);
  }

  static void handleRoleCombatSelect(
      P12WaveStateDao dao,
      int characterId,
      Session clientSession,
      Packet packet,
      Map<String, Object> overrides) {
    GuardedRequest guard =
        guardClientRequest(
            clientSession,
            characterId,
            packet,
            P12CombatStageService.OP_ROLE_COMBAT_SELECT,
            RATE_ROLE_COMBAT_SELECT);
    if (!guard.allowed()) {
      rejectRoleCombatSelect(overrides);
      return;
    }
    byte[] body = guard.payloadPacket().body();
    String stageId = P12WireDecoders.tryReadWideStringAt(body, 0).trim();
    int diffOffset = P12WireDecoders.nextWideStringOffset(body, 0);
    int difficulty =
        diffOffset > 0 && diffOffset + 4 <= body.length ? P12WireDecoders.readIntAt(body, diffOffset) : 1;
    if (dao == null || !isValidStageId(stageId) || !isValidStageDifficulty(difficulty)) {
      rejectRoleCombatSelect(overrides);
      return;
    }
    long now = clock.millis();
    ReentrantLock lock = lobbyLockFor(characterId);
    lock.lock();
    boolean accepted;
    try {
      accepted =
          Boolean.TRUE.equals(
              dao.runAtomic(
                  true,
                  conn -> {
                    if (loadProgressionLevelTx(conn, characterId, "role_change_ready", 0) != 0) {
                      return false;
                    }
                    upsertProgressionStateTx(
                        conn, characterId, "role_combat_stage", stageId, difficulty, now);
                    return true;
                  }));
    } finally {
      lock.unlock();
    }
    if (!accepted) {
      rejectRoleCombatSelect(overrides);
      return;
    }
    overrides.put("Result", 0);
    overrides.put("StageId", stageId);
    overrides.put("DifficultyType", difficulty);
  }

  static void handleTransformMonster(
      P12WaveStateDao dao,
      int characterId,
      Session clientSession,
      Packet packet,
      Map<String, Object> overrides) {
    GuardedRequest guard =
        guardClientRequest(
            clientSession,
            characterId,
            packet,
            P12CombatStageService.OP_TRANSFORM_MONSTER,
            RATE_TRANSFORM_MONSTER);
    if (!guard.allowed()) {
      rejectTransformMonster(overrides);
      return;
    }
    byte[] body = guard.payloadPacket().body();
    String npcId = P12WireDecoders.tryReadWideStringAt(body, 0).trim();
    int moveOffset = P12WireDecoders.nextWideStringOffset(body, 0);
    boolean movePos = moveOffset > 0 && moveOffset < body.length && (body[moveOffset] & 0xFF) != 0;
    if (dao == null
        || dao.database() == null
        || !isInCombatDungeon(clientSession)
        || !isValidStageId(npcId)) {
      rejectTransformMonster(overrides);
      return;
    }
    StaticNpcLookup staticLookup = lookupStaticNpcProfile(dao, npcId);
    boolean liveSession = clientSession.channel() != null;
    if (staticLookup.catalogPresent() && staticLookup.profile() == null) {
      rejectTransformMonster(overrides);
      return;
    }
    if (!staticLookup.catalogPresent() && liveSession) {
      rejectTransformMonster(overrides);
      return;
    }
    int targetSerial =
        resolveTransformTargetSerial(dao, clientSession, npcId, staticLookup, liveSession);
    if (targetSerial < 0) {
      rejectTransformMonster(overrides);
      return;
    }
    applyTransformMonster(dao, characterId, clientSession, targetSerial, npcId, staticLookup.profile(), movePos);
    overrides.put("IsValiationPass", true);
    overrides.put("IsMovePosition", movePos);
    overrides.put("NpcId", npcId);
  }

  public static String resolveCombatTransformNpcId(
      P12WaveStateDao dao, int characterId, Session clientSession, int serial) {
    if (serial > 0 && isCombatReadable(clientSession)) {
      String liveForm = clientSession.stageRoom().combat().transformedForm(serial);
      if (liveForm != null && !liveForm.isBlank()) {
        return liveForm;
      }
    }
    TransformState state = loadActiveTransform(dao, characterId, clientSession);
    if (state != null && state.targetSerial() == serial && state.npcId() != null && !state.npcId().isBlank()) {
      return state.npcId();
    }
    return clientSession == null ? null : clientSession.questNpcId(serial);
  }

  public static TransformState loadActiveTransform(
      P12WaveStateDao dao, int characterId, Session clientSession) {
    if (dao == null || dao.database() == null || characterId <= 0 || !isInCombatDungeon(clientSession)) {
      return null;
    }
    String runKey = resolveStageRunKey(clientSession);
    try (Connection conn = dao.database().open()) {
      if (!tableExists(conn, "g12_stage_transform_state")) {
        return null;
      }
      String sql =
          "SELECT character_id, run_key, stage_id, target_serial, npc_id, source_table, "
              + "base_npc_id, npc_rank, npc_level, move_position, updated_at "
              + "FROM g12_stage_transform_state WHERE character_id = ? AND run_key = ? LIMIT 1";
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setInt(1, characterId);
        ps.setString(2, runKey);
        try (ResultSet rs = ps.executeQuery()) {
          if (!rs.next()) {
            return null;
          }
          return new TransformState(
              rs.getInt(1), rs.getString(2), rs.getString(3), rs.getInt(4), rs.getString(5),
              rs.getString(6), rs.getString(7), rs.getString(8), rs.getInt(9), rs.getInt(10) != 0,
              rs.getLong(11));
        }
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to load active transform state", failure);
    }
  }

  public static IntrusionRunRecord loadRunIntrusionRecord(
      P12WaveStateDao dao, int characterId, Session clientSession) {
    if (dao == null || dao.database() == null || characterId <= 0 || !isInCombatDungeon(clientSession)) {
      return null;
    }
    String runKey = resolveStageRunKey(clientSession);
    try (Connection conn = dao.database().open()) {
      if (!tableExists(conn, "g12_stage_intrusion_run")) {
        return null;
      }
      String sql =
          "SELECT character_id, run_key, stage_id, npc_id, drop_id, triggered_at "
              + "FROM g12_stage_intrusion_run WHERE character_id = ? AND run_key = ? LIMIT 1";
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setInt(1, characterId);
        ps.setString(2, runKey);
        try (ResultSet rs = ps.executeQuery()) {
          if (!rs.next()) {
            return null;
          }
          return new IntrusionRunRecord(
              rs.getInt(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getString(5),
              rs.getLong(6));
        }
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to load run intrusion record", failure);
    }
  }

  static boolean claimAndRollRunIntrusion(
      P12WaveStateDao dao,
      int characterId,
      String runKey,
      String stageId,
      String npcId,
      String dropId,
      double probability,
      DoubleSupplier rollSupplier) {
    long now = System.currentTimeMillis();
    String safeDropId = dropId == null ? "" : dropId;
    return Boolean.TRUE.equals(
        dao.runAtomic(
            true,
            conn -> {
              ensureSchema(conn);
              if (hasRunIntrusionRow(conn, characterId, runKey)) {
                return false;
              }
              boolean hit = probability >= 1.0 || rollSupplier.getAsDouble() < probability;
              String persistedNpc = hit ? npcId : "";
              String persistedDrop = hit ? safeDropId : INTRUSION_MISSED_DROP_ID;
              String sql =
                  "INSERT OR IGNORE INTO g12_stage_intrusion_run "
                      + "(character_id, run_key, stage_id, npc_id, drop_id, triggered_at) "
                      + "VALUES (?, ?, ?, ?, ?, ?)";
              try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setInt(1, characterId);
                ps.setString(2, runKey);
                ps.setString(3, stageId);
                ps.setString(4, persistedNpc);
                ps.setString(5, persistedDrop);
                ps.setLong(6, now);
                return ps.executeUpdate() == 1 && hit;
              }
            }));
  }

  private static boolean hasRunIntrusionRow(Connection conn, int characterId, String runKey)
      throws SQLException {
    String sql =
        "SELECT 1 FROM g12_stage_intrusion_run WHERE character_id = ? AND run_key = ? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setString(2, runKey);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  public static String consumeRunIntrusionDrop(
      P12WaveStateDao dao, int characterId, Session clientSession, String defeatedNpcId) {
    if (defeatedNpcId == null || defeatedNpcId.isBlank()) {
      return "";
    }
    IntrusionRunRecord record = loadRunIntrusionRecord(dao, characterId, clientSession);
    if (record == null
        || !record.triggered()
        || !defeatedNpcId.equals(record.npcId())
        || record.dropId() == null
        || record.dropId().isBlank()) {
      return "";
    }
    String expectedDrop = record.dropId();
    Boolean consumed =
        dao.runAtomic(
            true,
            conn -> {
              String sql =
                  "UPDATE g12_stage_intrusion_run SET drop_id = '' "
                      + "WHERE character_id = ? AND run_key = ? AND npc_id = ? AND drop_id = ?";
              try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setInt(1, characterId);
                ps.setString(2, record.runKey());
                ps.setString(3, defeatedNpcId);
                ps.setString(4, expectedDrop);
                return ps.executeUpdate() == 1;
              }
            });
    return Boolean.TRUE.equals(consumed) ? expectedDrop : "";
  }

  static boolean recordRunIntrusion(
      P12WaveStateDao dao, int characterId, String runKey, String stageId, String npcId, String dropId) {
    return claimAndRollRunIntrusion(dao, characterId, runKey, stageId, npcId, dropId, 1.0, () -> 0.0);
  }

  static void handleRequestRechallenge(
      P12WaveStateDao dao, int characterId, Session clientSession, Map<String, Object> overrides) {
    handleRequestRechallenge(null, dao, characterId, clientSession, null, overrides);
  }

  static void handleRequestRechallenge(
      GameContext context,
      P12WaveStateDao dao,
      int characterId,
      Session clientSession,
      Map<String, Object> overrides) {
    handleRequestRechallenge(context, dao, characterId, clientSession, null, overrides);
  }

  static void handleRequestRechallenge(
      GameContext context,
      P12WaveStateDao dao,
      int characterId,
      Session clientSession,
      Packet packet,
      Map<String, Object> overrides) {
    GuardedRequest guard =
        guardClientRequest(
            clientSession,
            characterId,
            packet,
            P12CombatStageService.OP_REQUEST_RECHALLENGE,
            RATE_REQUEST_RECHALLENGE);
    if (!guard.allowed() || dao == null) {
      overrides.put("Result", 1);
      return;
    }
    ReentrantLock lock = lobbyLockFor(characterId);
    lock.lock();
    try {
      handleRequestRechallengeLocked(context, dao, characterId, clientSession, overrides);
    } finally {
      lock.unlock();
    }
  }

  private static void handleRequestRechallengeLocked(
      GameContext context,
      P12WaveStateDao dao,
      int characterId,
      Session clientSession,
      Map<String, Object> overrides) {
    if (!passesOnlineRechallengeGate(dao, characterId, clientSession)) {
      overrides.put("Result", 1);
      return;
    }
    String stageContext = resolveStageContext(dao, characterId, clientSession);
    if (stageContext.isEmpty() || dao.loadProgressionLevel(characterId, "role_change_ready", 0) != 0) {
      overrides.put("Result", 1);
      return;
    }
    String oldRunKey = resolveStageRunKey(clientSession);
    if (!tryConsumeRechallengeResources(context, dao, characterId, clientSession, stageContext)) {
      overrides.put("Result", 1);
      return;
    }
    resetSessionCombatRoomForRechallenge(dao, characterId, clientSession, oldRunKey);
    dao.upsertProgressionState(characterId, "stage_restart_ready", "RESET", 0);
    dao.incrementProgressionLevel(characterId, "stage_rechallenges", stageContext, 1);
    overrides.put("Result", 0);
  }

  private static boolean passesOnlineRechallengeGate(
      P12WaveStateDao dao, int characterId, Session clientSession) {
    if (!isOnlineSession(clientSession)) {
      return true;
    }
    if (!isInCombatDungeon(clientSession)) {
      return false;
    }
    var room = clientSession.stageRoom();
    StageCombatState combat = room == null ? null : room.combat();
    if (combat != null && combat.settlementDone()) {
      return true;
    }
    return dao.loadProgressionLevel(characterId, "stage_restart_ready", 0) > 0;
  }

  private static boolean tryConsumeRechallengeResources(
      GameContext context,
      P12WaveStateDao dao,
      int characterId,
      Session clientSession,
      String stageContext) {
    boolean online = isOnlineSession(clientSession);
    Database db = dao.database();
    if (db == null) {
      return !online;
    }
    FatiguePrecheck precheck = inspectFatigueTables(dao, characterId, clientSession, stageContext);
    if (!precheck.shouldEnforce()) {
      return true;
    }
    if (!precheck.characterValid()) {
      return false;
    }
    return executeUnifiedRechallengeTxn(
        context, dao, db, characterId, clientSession, stageContext, precheck);
  }

  private static boolean executeUnifiedRechallengeTxn(
      GameContext context,
      P12WaveStateDao dao,
      Database db,
      int characterId,
      Session clientSession,
      String stageContext,
      FatiguePrecheck precheck) {
    StageInfoDao stageInfos = context == null ? null : context.stageInfos();
    StageReferences.Maze maze =
        stageInfos == null ? null : stageInfos.catalog().references().maze();
    ParallelMazeRules.EntryCheck mazeCheck =
        verifyRechallengeMaze(context, clientSession, characterId, stageContext, maze);
    if (!mazeCheck.allowed()) {
      return false;
    }
    int maxDaily = resolveMaxDailyPlayCount(db, stageContext);
    SoloEndgamePolicy.Mode endgameMode = db.solo().enabled()
        ? SoloEndgamePolicy.modeForStage(stageContext, maze == null ? null : maze.id())
        : null;
    if (precheck.cost() <= 0 && maxDaily <= 0 && endgameMode == null && mazeCheck.step() == null) {
      return true;
    }
    VipEffectsDao.Active vip = precheck.cost() > 0
        ? resolveVipForFatigue(dao, characterId, precheck.hasCharacterTable())
        : null;
    String resourceRoot = context != null && context.config() != null
        ? context.config().effectiveResourceRoot()
        : "";
    StageEntryResourceTxn.Request req = new StageEntryResourceTxn.Request(
        characterId,
        stageContext,
        resolveDifficultyLabel(clientSession),
        "",
        null,
        DailyGrants.businessDay(),
        precheck.cost(),
        vip,
        maxDaily,
        endgameMode,
        resourceRoot,
        maze,
        mazeCheck);
    try {
      return StageEntryResourceTxn.execute(db, stageInfos, req, null) != null;
    } catch (SQLException | RuntimeException failure) {
      log.warn(
          "[rechallenge] resource transaction rejected char={} stage={}: {}",
          characterId,
          stageContext,
          failure.getMessage());
      return false;
    }
  }

  private static ParallelMazeRules.EntryCheck verifyRechallengeMaze(
      GameContext context,
      Session clientSession,
      int characterId,
      String stageContext,
      StageReferences.Maze maze) {
    if (maze == null || !maze.id().equals(stageContext)) {
      return new ParallelMazeRules.EntryCheck(true, "non-maze", null, 0, 0, false);
    }
    int requestedStep = resolveRechallengeMazeStep(clientSession, maze);
    long combatPower = computeRechallengeCombatPower(context, clientSession, characterId);
    return ParallelMazeRules.verifyEntry(
        maze, stageContext, requestedStep, 0, false, combatPower);
  }

  private static int resolveRechallengeMazeStep(Session clientSession, StageReferences.Maze maze) {
    int diff = clientSession == null ? 0 : clientSession.dungeonDifficulty();
    if (diff > 0 && maze.steps().contains(diff)) {
      return diff;
    }
    int minStep = Integer.MAX_VALUE;
    for (int step : maze.steps()) {
      if (step < minStep) {
        minStep = step;
      }
    }
    return minStep == Integer.MAX_VALUE ? 1 : minStep;
  }

  private static long computeRechallengeCombatPower(
      GameContext context, Session clientSession, int characterId) {
    if (context == null || clientSession == null) {
      return 0L;
    }
    try {
      var character = context.characters().findById((long) characterId);
      if (character == null) {
        return 0L;
      }
      return TownCombatPowerSync.computeAuthoritativeCombatPower(
              context, clientSession, character)
          .orElse(0L);
    } catch (RuntimeException failure) {
      log.warn("[rechallenge] combat power check failed char={}: {}", characterId, failure.getMessage());
      return 0L;
    }
  }

  private static int resolveMaxDailyPlayCount(Database db, String stageId) {
    try (Connection conn = db.open()) {
      if (!tableExists(conn, "StageInfo")
          || !tableColumns(conn, "StageInfo").contains("maxdailyplaycount")) {
        return 0;
      }
      String raw = StageEntryResourceTxn.readStageColumn(db, "MaxDailyPlayCount", stageId);
      return StageEntryResourceTxn.parsePositiveInt(raw);
    } catch (SQLException | RuntimeException failure) {
      log.warn("[rechallenge] StageInfo daily limit lookup failed stage={}: {}", stageId, failure.getMessage());
      return 0;
    }
  }

  private static String resolveDifficultyLabel(Session clientSession) {
    int diff = clientSession == null ? 0 : clientSession.dungeonDifficulty();
    return diff > 0 ? "DIFF_" + diff : "NORMAL";
  }

  private record FatiguePrecheck(
      boolean shouldEnforce, boolean characterValid, boolean hasCharacterTable, int cost) {}

  private static FatiguePrecheck inspectFatigueTables(
      P12WaveStateDao dao, int characterId, Session clientSession, String stageContext) {
    boolean online = isOnlineSession(clientSession);
    Database db = dao.database();
    try (Connection conn = db.open()) {
      boolean hasFatigue =
          tableExists(conn, "character_fatigue")
              && tableExists(conn, "fatigue_rule")
              && hasFatigueRuleRow(conn);
      if (!hasFatigue) {
        return online
            ? new FatiguePrecheck(true, false, false, 0)
            : new FatiguePrecheck(false, true, false, 0);
      }
      boolean hasCharTable = tableExists(conn, "game_character");
      boolean charValid = !online || !hasCharTable || characterExists(conn, characterId);
      boolean enforceFatigue = !db.solo().enabled() || isSoloFatigueEnforced(conn);
      int cost = enforceFatigue ? resolveRechallengeFatigueCost(conn, stageContext) : 0;
      return new FatiguePrecheck(true, charValid, hasCharTable, cost);
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to inspect fatigue tables for rechallenge", failure);
    }
  }

  private static boolean isSoloFatigueEnforced(Connection conn) throws SQLException {
    if (Boolean.getBoolean("jfzr.dungeon.enforceFatigueInSolo")) {
      return true;
    }
    if (!tableExists(conn, "gameplay_setting")) {
      return false;
    }
    String setting = readGameplaySetting(conn, "dungeon_entry.enforce_fatigue_in_solo");
    return setting != null && Boolean.parseBoolean(setting.trim());
  }

  private static VipEffectsDao.Active resolveVipForFatigue(
      P12WaveStateDao dao, int characterId, boolean hasCharacterTable) {
    if (!hasCharacterTable) {
      return new VipEffectsDao.Active(1, "BRONZE", false, Map.of());
    }
    return new VipEffectsDao(dao.database()).activeForCharacter(characterId);
  }

  private static int resolveRechallengeFatigueCost(Connection conn, String stageContext)
      throws SQLException {
    if (!tableExists(conn, "gameplay_setting")) {
      return DEFAULT_RECHALLENGE_FATIGUE_COST;
    }
    String specific = readGameplaySetting(conn, "stage.fatigue_cost." + stageContext);
    if (specific != null && !specific.isBlank()) {
      return (int) Math.min(Integer.MAX_VALUE, parseNonNegativeLong(specific));
    }
    String fallback = readGameplaySetting(conn, "dungeon_entry.default_fatigue_cost");
    if (fallback != null && !fallback.isBlank()) {
      return (int) Math.min(Integer.MAX_VALUE, parseNonNegativeLong(fallback));
    }
    return DEFAULT_RECHALLENGE_FATIGUE_COST;
  }

  private static void resetSessionCombatRoomForRechallenge(
      P12WaveStateDao dao, int characterId, Session clientSession, String oldRunKey) {
    long nowMs = System.currentTimeMillis();
    if (clientSession != null) {
      clearRechallengeTransfersAndGate(clientSession);
      clientSession.pendingSectorName(null);
      clientSession.pendingSectorTail(null);
      clientSession.pendingReopenGate(null);
      clientSession.pendingLoadEndBody(null);
      clientSession.pendingSpawnBodies(null);
      clientSession.entrySector(null);
      clientSession.changeSectorLoadEndSent(false);
      clientSession.loadRound(0);
      clientSession.tutorialASent(false);
      clientSession.round1TailSent(false);
      clientSession.postEnterSent(false);
      GameHandler.clearStageLoadedMark(clientSession);
      clientSession.resetQuestActors();
      clientSession.leaveStageRoom();
      clientSession.clearWaveAckCounts();
      clientSession.clearedSectors().clear();
      clientSession.combatPlayerHp(-1.0);
      clientSession.combatPlayerMp(-1.0);
      clientSession.combatHits(0);
      clientSession.monsterDeathOpenedDoor(false);
      clientSession.combatBossSector(false);
      clientSession.dungeonRunId("rechallenge:" + characterId + ":" + UUID.randomUUID());
      clientSession.dungeonRunStartedAtMillis(nowMs);
      P12CombatReports.clearSessionBuffsAndFloors(clientSession, nowMs);
    }
    StageEventLimitStore.abortActiveHuntingSessionIfPresent(dao, characterId, nowMs);
    clearTransformStateForRechallenge(dao, characterId, oldRunKey);
  }

  private static void clearTransformStateForRechallenge(
      P12WaveStateDao dao, int characterId, String oldRunKey) {
    if (dao == null || characterId <= 0) {
      return;
    }
    if (dao.database() != null && oldRunKey != null && !oldRunKey.isBlank()) {
      dao.runAtomic(
          true,
          conn -> {
            if (!tableExists(conn, "g12_stage_transform_state")) {
              return null;
            }
            String sql =
                "DELETE FROM g12_stage_transform_state WHERE character_id = ? AND run_key = ?";
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
              ps.setInt(1, characterId);
              ps.setString(2, oldRunKey);
              ps.executeUpdate();
            }
            return null;
          });
    }
    dao.upsertProgressionState(characterId, "active_transform_monster", "", 0);
  }

  private static void clearRechallengeTransfersAndGate(Session clientSession) {
    var room = clientSession.stageRoom();
    if (room == null) {
      return;
    }
    var channel = clientSession.channel();
    if (channel != null && channel.isActive() && channel.eventLoop().inEventLoop()) {
      room.transfers().resetRun(clientSession);
      return;
    }
    room.transfers().cancel();
    if (channel != null && channel.eventLoop().inEventLoop()) {
      room.waves().reset(clientSession);
    }
    if (clientSession.gate() != null) {
      clientSession.gate().discard("rechallenge reset");
    }
  }

  static String resolveStageContext(
      P12WaveStateDao dao, int characterId, Session clientSession) {
    if (isInCombatDungeon(clientSession)) {
      return clientSession.currentStage().trim();
    }
    if (dao == null || characterId <= 0) {
      return "";
    }
    String selected = dao.loadProgressionValue(characterId, "role_combat_stage", "").trim();
    return isValidStageId(selected) ? selected : "";
  }

  static boolean hasSelectedCombatStage(P12WaveStateDao dao, int characterId) {
    if (dao == null || characterId <= 0) {
      return false;
    }
    return isValidStageId(dao.loadProgressionValue(characterId, "role_combat_stage", "").trim());
  }

  static void handleRoleCombatCancel(
      P12WaveStateDao dao, int characterId, Map<String, Object> overrides) {
    handleRoleCombatCancel(dao, characterId, null, null, overrides);
  }

  static void handleRoleCombatCancel(
      P12WaveStateDao dao,
      int characterId,
      Session clientSession,
      Packet packet,
      Map<String, Object> overrides) {
    GuardedRequest guard =
        guardClientRequest(
            clientSession,
            characterId,
            packet,
            P12CombatStageService.OP_ROLE_COMBAT_CANCEL,
            RATE_ROLE_COMBAT_CANCEL);
    if (!guard.allowed() || dao == null) {
      overrides.put("Result", 1);
      return;
    }
    long now = clock.millis();
    ReentrantLock lock = lobbyLockFor(characterId);
    lock.lock();
    boolean cancelled;
    try {
      cancelled =
          Boolean.TRUE.equals(
              dao.runAtomic(
                  true,
                  conn -> {
                    String selected = loadProgressionValueTx(conn, characterId, "role_combat_stage", "");
                    if (selected == null || selected.isBlank()) {
                      return false;
                    }
                    upsertProgressionStateTx(conn, characterId, "role_combat_stage", "", 0, now);
                    upsertProgressionStateTx(conn, characterId, "role_change_ready", "false", 0, now);
                    return true;
                  }));
    } finally {
      lock.unlock();
    }
    overrides.put("Result", cancelled ? 0 : 1);
  }

  static boolean updateRoleChangeReadyAtomic(
      P12WaveStateDao dao, int characterId, boolean ready) {
    if (dao == null || characterId <= 0) {
      return false;
    }
    long now = clock.millis();
    ReentrantLock lock = lobbyLockFor(characterId);
    lock.lock();
    try {
      return Boolean.TRUE.equals(
          dao.runAtomic(
              true,
              conn -> {
                if (!ready) {
                  upsertProgressionStateTx(conn, characterId, "role_change_ready", "false", 0, now);
                  return true;
                }
                String selected =
                    loadProgressionValueTx(conn, characterId, "role_combat_stage", "").trim();
                if (!isValidStageId(selected)) {
                  return false;
                }
                upsertProgressionStateTx(conn, characterId, "role_change_ready", "true", 1, now);
                return true;
              }));
    } finally {
      lock.unlock();
    }
  }

  static int[] updateRoleSelectAtomic(
      P12WaveStateDao dao, int characterId, int roleType, int maxRoleType) {
    if (dao == null || characterId <= 0) {
      return new int[] {1, 0};
    }
    long now = clock.millis();
    ReentrantLock lock = lobbyLockFor(characterId);
    lock.lock();
    try {
      return dao.runAtomic(
          true,
          conn -> {
            boolean readyLocked =
                loadProgressionLevelTx(conn, characterId, "role_change_ready", 0) != 0;
            if (roleType <= 0 || roleType > maxRoleType || readyLocked) {
              int currentRole =
                  loadProgressionLevelTx(conn, characterId, "selected_role_type", 0);
              return new int[] {1, currentRole};
            }
            upsertProgressionStateTx(
                conn, characterId, "selected_role_type", "SELECTED", roleType, now);
            return new int[] {0, roleType};
          });
    } finally {
      lock.unlock();
    }
  }

  static void handleSelectChaosDifficulty(
      P12WaveStateDao dao, int characterId, Packet packet) {
    handleSelectChaosDifficulty(dao, characterId, null, packet);
  }

  static void handleSelectChaosDifficulty(
      P12WaveStateDao dao, int characterId, Session clientSession, Packet packet) {
    GuardedRequest guard =
        guardClientRequest(
            clientSession,
            characterId,
            packet,
            P12CombatStageService.OP_SELECT_CHAOS_DIFFICULTY,
            RATE_SELECT_CHAOS_DIFFICULTY);
    if (!guard.allowed() || dao == null) {
      return;
    }
    Packet payloadPacket = guard.payloadPacket();
    if (payloadPacket.bodyLength() < 4) {
      return;
    }
    int difficulty = P12WireDecoders.readIntAt(payloadPacket.body(), 0);
    NavigableSet<Integer> configured = ChaosTowerPlanFiles.validDifficulties();
    int minDifficulty = configured.isEmpty() ? 1 : configured.first();
    int maxDifficulty = configured.isEmpty() ? MAX_CHAOS_DIFFICULTY : configured.last();
    if (configured.isEmpty()) {
      log.warn(
          "[chaos-tower] Using fallback difficulty range [1..{}] because ChaosTowerInfo_CN.xml is unavailable",
          MAX_CHAOS_DIFFICULTY);
      if (difficulty < 1 || difficulty > MAX_CHAOS_DIFFICULTY) {
        return;
      }
    } else if (!configured.contains(difficulty)) {
      return;
    }
    long now = clock.millis();
    String label = Integer.toString(difficulty);
    ReentrantLock lock = lobbyLockFor(characterId);
    lock.lock();
    try {
      dao.runAtomic(
          true,
          conn -> {
            int maxUnlocked =
                loadProgressionLevelTx(conn, characterId, "chaos_tower_max_difficulty", minDifficulty);
            int clampedCap =
                Math.clamp(
                    maxUnlocked <= 0 ? minDifficulty : maxUnlocked, minDifficulty, maxDifficulty);
            if (difficulty > clampedCap) {
              return null;
            }
            putPreferenceTx(conn, characterId, "chaos_tower_difficulty", label, now);
            upsertProgressionStateTx(
                conn, characterId, "chaos_tower_difficulty", label, difficulty, now);
            return null;
          });
    } finally {
      lock.unlock();
    }
  }

  static void handleRollDice(
      P12WaveStateDao dao, int characterId, Packet packet, Map<String, Object> overrides) {
    Session tracked = characterId > 0 ? TRACKED_HOST_SESSIONS.get(characterId) : null;
    handleRollDice(dao, characterId, tracked, packet, overrides);
  }

  public static void handleRollDice(
      P12WaveStateDao dao,
      int characterId,
      Session clientSession,
      Packet packet,
      Map<String, Object> overrides) {
    GuardedRequest guard =
        guardClientRequest(
            clientSession,
            characterId,
            packet,
            P12CombatStageService.OP_ROLL_DICE,
            RATE_ROLL_DICE);
    if (!guard.allowed() || dao == null) {
      rejectRollDice(overrides);
      return;
    }
    byte[] body = guard.payloadPacket().body();
    int roundId = body.length >= 4 ? P12WireDecoders.readIntAt(body, 0) : 0;
    if (roundId <= 0) {
      rejectRollDice(overrides);
      return;
    }
    long now = clock.millis();
    if (isOnlineSession(clientSession)) {
      if (!isInCombatDungeon(clientSession) || !isDiceRoundActive(characterId, roundId, now)) {
        rejectRollDice(overrides);
        return;
      }
    } else if (hasRegisteredDiceRounds(characterId, now)) {
      if (!isDiceRoundActive(characterId, roundId, now)) {
        rejectRollDice(overrides);
        return;
      }
    } else if (!tryConsumeOfflineDiceQuota(characterId, now)) {
      rejectRollDice(overrides);
      return;
    }
    int candidate = 1 + DICE_RNG.nextInt(100);
    DiceOutcome outcome =
        dao.runAtomic(
            true,
            conn -> {
              ensureSchema(conn);
              DiceOutcome recorded =
                  recordRoundDiceAtomic(conn, characterId, roundId, candidate, now);
              if (recorded.accepted()) {
                putPreferenceTx(
                    conn, characterId, "last_dice_roll", Integer.toString(recorded.rollValue()), now);
              }
              return recorded;
            });
    overrides.put("Result", outcome.accepted() ? 0 : 1);
    overrides.put("RandomNumber", outcome.rollValue());
  }

  private static void rejectRollDice(Map<String, Object> overrides) {
    overrides.put("Result", 1);
    overrides.put("RandomNumber", 0);
  }

  static void handleChangeVillageDps(
      P12WaveStateDao dao,
      int characterId,
      Session clientSession,
      Packet packet,
      ConcurrentHashMap<Integer, Long> peakCache,
      Map<String, Object> overrides) {
    handleChangeVillageDps(null, dao, characterId, clientSession, packet, peakCache, overrides);
  }

  static void handleChangeVillageDps(
      GameContext context,
      P12WaveStateDao dao,
      int characterId,
      Session clientSession,
      Packet packet,
      ConcurrentHashMap<Integer, Long> peakCache,
      Map<String, Object> overrides) {
    GuardedRequest guard =
        guardClientRequest(
            clientSession,
            characterId,
            packet,
            P12CombatStageService.OP_CHANGE_VILLAGE_DPS,
            RATE_CHANGE_VILLAGE_DPS);
    if (!guard.allowed()) {
      boolean safeRead =
          dao != null
              && characterId > 0
              && (clientSession == null || clientSession.characterId() == characterId);
      long fallbackPeak = safeRead ? loadPersistedVillageDps(dao, characterId, peakCache) : 0L;
      overrides.put("Value", fallbackPeak);
      return;
    }
    long existingPeak = loadPersistedVillageDps(dao, characterId, peakCache);
    Packet payloadPacket = guard.payloadPacket();
    if (dao == null || payloadPacket.bodyLength() < 8) {
      overrides.put("Value", existingPeak);
      return;
    }
    if (!canUpdateVillageDps(clientSession)) {
      overrides.put("Value", existingPeak);
      return;
    }
    long reported = new PacketReader(payloadPacket.body()).u64();
    OptionalLong authoritativeOpt =
        context != null
            ? TownCombatPowerSync.computeAuthoritativeCombatPower(
                context, clientSession, context.characters().findById((long) characterId))
            : TownCombatPowerSync.computeAuthoritativeCombatPower(
                dao.database(), clientSession, characterId);
    if (authoritativeOpt.isEmpty()) {
      warnVillageDpsAnomaly(characterId, reported, existingPeak, -1L, "authoritative_unavailable");
      overrides.put("Value", existingPeak);
      return;
    }
    long authoritativePower = authoritativeOpt.getAsLong();
    if (authoritativePower < 0L || authoritativePower > MAX_VALID_VILLAGE_DPS) {
      warnVillageDpsAnomaly(characterId, reported, existingPeak, authoritativePower, "out_of_range");
      overrides.put("Value", existingPeak);
      return;
    }
    if (reported != authoritativePower) {
      warnVillageDpsAnomaly(characterId, reported, existingPeak, authoritativePower, "client_mismatch");
    }
    long now = clock.millis();
    ReentrantLock lock = lobbyLockFor(characterId);
    lock.lock();
    try {
      long newPeak =
          dao.runAtomic(
              true,
              conn -> {
                long currentPeak =
                    parseNonNegativeLong(
                        loadProgressionValueTx(conn, characterId, KEY_VILLAGE_DPS_PEAK, "0"));
                long updatedPeak = Math.max(currentPeak, authoritativePower);
                upsertProgressionStateTx(
                    conn,
                    characterId,
                    KEY_VILLAGE_DPS_SESSION,
                    Long.toString(authoritativePower),
                    (int) Math.min(Integer.MAX_VALUE, authoritativePower),
                    now);
                upsertProgressionStateTx(
                    conn,
                    characterId,
                    KEY_VILLAGE_DPS_PEAK,
                    Long.toString(updatedPeak),
                    (int) Math.min(Integer.MAX_VALUE, updatedPeak),
                    now);
                return updatedPeak;
              });
      if (peakCache != null) {
        peakCache.put(characterId, newPeak);
      }
    } finally {
      lock.unlock();
    }
    overrides.put("Value", authoritativePower);
  }

  private static void warnVillageDpsAnomaly(
      int characterId, long reported, long existingPeak, long authoritative, String reason) {
    long now = System.currentTimeMillis();
    Long last = VILLAGE_DPS_WARN_AT.get(characterId);
    if (last != null && now - last < VILLAGE_DPS_WARN_INTERVAL_MS) {
      return;
    }
    if (VILLAGE_DPS_WARN_AT.size() > 4096) {
      VILLAGE_DPS_WARN_AT.clear();
    }
    VILLAGE_DPS_WARN_AT.put(characterId, now);
    log.warn(
        "[village-dps] ignored client-reported 0x140C value char={} reason={} reported={} authoritative={} existingPeak={}",
        characterId,
        reason,
        reported,
        authoritative,
        existingPeak);
  }

  public static long loadPersistedVillageDps(
      P12WaveStateDao dao, int characterId, ConcurrentHashMap<Integer, Long> peakCache) {
    if (characterId <= 0) {
      return 0L;
    }
    long persisted = loadVillageDpsKey(dao, characterId, KEY_VILLAGE_DPS_PEAK);
    if (peakCache != null) {
      if (persisted > 0L) {
        peakCache.put(characterId, persisted);
      } else {
        peakCache.remove(characterId);
      }
    }
    return persisted;
  }

  public static long loadCurrentVillageDps(P12WaveStateDao dao, int characterId) {
    if (characterId <= 0) {
      return 0L;
    }
    return loadVillageDpsKey(dao, characterId, KEY_VILLAGE_DPS_SESSION);
  }

  public static void resetVillageDpsSession(P12WaveStateDao dao, int characterId) {
    if (dao == null || characterId <= 0) {
      return;
    }
    persistVillageDpsKey(dao, characterId, KEY_VILLAGE_DPS_SESSION, 0L);
  }

  public static void resetVillageDpsAll(P12WaveStateDao dao, int characterId) {
    if (dao == null || characterId <= 0) {
      return;
    }
    persistVillageDpsKey(dao, characterId, KEY_VILLAGE_DPS_SESSION, 0L);
    persistVillageDpsKey(dao, characterId, KEY_VILLAGE_DPS_PEAK, 0L);
  }

  private static long loadVillageDpsKey(P12WaveStateDao dao, int characterId, String key) {
    if (dao == null) {
      return 0L;
    }
    return parseNonNegativeLong(dao.loadProgressionValue(characterId, key, "0"));
  }

  private static void persistVillageDpsKey(
      P12WaveStateDao dao, int characterId, String key, long value) {
    dao.upsertProgressionState(
        characterId, key, Long.toString(value), (int) Math.min(Integer.MAX_VALUE, value));
  }

  static boolean isOnlineSession(Session session) {
    return session != null && session.channel() != null;
  }

  private static int loadProgressionLevelTx(
      Connection conn, int characterId, String stateKey, int fallback) throws SQLException {
    String sql =
        "SELECT level_value FROM p12_progression_state WHERE character_id = ? AND state_key = ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setString(2, stateKey);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : fallback;
      }
    }
  }

  private static String loadProgressionValueTx(
      Connection conn, int characterId, String stateKey, String fallback) throws SQLException {
    String sql =
        "SELECT state_value FROM p12_progression_state WHERE character_id = ? AND state_key = ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setString(2, stateKey);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getString(1) : fallback;
      }
    }
  }

  private static void upsertProgressionStateTx(
      Connection conn,
      int characterId,
      String stateKey,
      String stateValue,
      int levelValue,
      long nowMillis)
      throws SQLException {
    String sql =
        "INSERT INTO p12_progression_state "
            + "(character_id, state_key, state_value, level_value, updated_at) "
            + "VALUES (?, ?, ?, ?, ?) "
            + "ON CONFLICT(character_id, state_key) DO UPDATE SET "
            + "state_value = excluded.state_value, level_value = excluded.level_value, "
            + "updated_at = excluded.updated_at";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setString(2, stateKey);
      ps.setString(3, stateValue == null ? "" : stateValue);
      ps.setInt(4, levelValue);
      ps.setLong(5, nowMillis);
      ps.executeUpdate();
    }
  }

  private static void putPreferenceTx(
      Connection conn, int characterId, String prefKey, String prefValue, long nowMillis)
      throws SQLException {
    String sql =
        "INSERT INTO p12_player_preferences (character_id, pref_key, pref_value, updated_at) "
            + "VALUES (?, ?, ?, ?) "
            + "ON CONFLICT(character_id, pref_key) DO UPDATE SET "
            + "pref_value = excluded.pref_value, updated_at = excluded.updated_at";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setString(2, prefKey);
      ps.setString(3, prefValue == null ? "" : prefValue);
      ps.setLong(4, nowMillis);
      ps.executeUpdate();
    }
  }

  public static boolean isValidStageDifficulty(int difficulty) {
    if (difficulty >= 1 && difficulty <= 9) {
      return true;
    }
    if (difficulty >= 100 && difficulty <= 110) {
      return true;
    }
    return difficulty >= 1000 && difficulty <= 1010;
  }

  private static DiceOutcome recordRoundDiceAtomic(
      Connection conn, int characterId, int roundId, int candidate, long now) throws SQLException {
    String insertSql =
        "INSERT OR IGNORE INTO g12_dice_roll_log (character_id, round_id, roll_value, rolled_at) "
            + "VALUES (?, ?, ?, ?)";
    try (PreparedStatement ps = conn.prepareStatement(insertSql)) {
      ps.setInt(1, characterId);
      ps.setInt(2, roundId);
      ps.setInt(3, candidate);
      ps.setLong(4, now);
      if (ps.executeUpdate() == 1) {
        return new DiceOutcome(true, candidate);
      }
    }
    String querySql =
        "SELECT roll_value FROM g12_dice_roll_log WHERE character_id = ? AND round_id = ? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(querySql)) {
      ps.setInt(1, characterId);
      ps.setInt(2, roundId);
      try (ResultSet rs = ps.executeQuery()) {
        int existing = rs.next() ? rs.getInt(1) : 0;
        return new DiceOutcome(false, existing);
      }
    }
  }

  private static void registerSpectatorLocked(long roomNumber, int characterId, Session session) {
    unregisterSpectatorLocked(characterId);
    ROOM_SPECTATORS.computeIfAbsent(roomNumber, ignored -> ConcurrentHashMap.newKeySet()).add(characterId);
    SPECTATOR_ROOM.put(characterId, roomNumber);
    if (session != null) {
      SPECTATOR_SESSIONS.put(characterId, session);
    }
  }

  private static void clearRoomSpectatorsLocked(long roomNumber) {
    Set<Integer> removed = ROOM_SPECTATORS.remove(roomNumber);
    if (removed == null || removed.isEmpty()) {
      return;
    }
    for (Integer spectatorId : removed) {
      if (SPECTATOR_ROOM.remove(spectatorId, roomNumber)) {
        SPECTATOR_SESSIONS.remove(spectatorId);
      }
    }
  }

  private static boolean isHostUnavailableForWatch(int hostCharacterId, Session clientSession) {
    Session host = TRACKED_HOST_SESSIONS.get(hostCharacterId);
    if (host == null) {
      return isOnlineSession(clientSession);
    }
    if (host.isRevoked() || host.villageEntry() || isInTownScene(host)) {
      return true;
    }
    return host.channel() != null && !host.channel().isActive();
  }

  static Packet buildWatchLoadEndPacket(int hostCharacterId) {
    if (!P12BinaryWireCodec.supportsS2c(S2C_WATCH_LOAD_END)) {
      return null;
    }
    Session host = TRACKED_HOST_SESSIONS.get(hostCharacterId);
    float[] startPos = copyVec3OrZero(host == null ? null : host.scenePosition());
    float[] startDir = copyVec3OrZero(host == null ? null : host.sceneDirection());
    return P12BinaryWireCodec.encodeS2c(
        S2C_WATCH_LOAD_END, Map.of("StartPosition", startPos, "StartDirection", startDir));
  }

  static Packet buildChangeSectorLoadEndPacket(Session host) {
    if (host == null || !P12BinaryWireCodec.supportsS2c(S2C_CHANGE_SECTOR_LOAD_END)) {
      return null;
    }
    float[] pos = copyVec3OrZero(host.scenePosition());
    float[] dir = copyVec3OrZero(host.sceneDirection());
    return P12BinaryWireCodec.encodeS2c(
        S2C_CHANGE_SECTOR_LOAD_END,
        Map.of("Serial", host.playerSerial(), "Position", pos, "Direction", dir));
  }

  static Packet buildStageMoveFinishedPacket(boolean removeStage) {
    if (!P12BinaryWireCodec.supportsS2c(S2C_STAGE_MOVE_FINISHED)) {
      return null;
    }
    return P12BinaryWireCodec.encodeS2c(
        S2C_STAGE_MOVE_FINISHED, Map.of("RemoveStage", removeStage));
  }

  static void broadcastToSpectators(long roomNumber, Packet packet) {
    if (roomNumber <= 0L || packet == null) {
      return;
    }
    for (Session spectator : spectatorSessionsForRoom(roomNumber)) {
      sendDirectS2c(spectator, packet);
    }
  }

  private static float[] copyVec3OrZero(float[] source) {
    if (source != null && source.length == 3) {
      return new float[] {source[0], source[1], source[2]};
    }
    return new float[] {0.0F, 0.0F, 0.0F};
  }

  private static void sendDirectS2c(Session target, Packet packet) {
    if (target == null || target.isRevoked() || target.channel() == null || !target.channel().isActive()) {
      return;
    }
    Channel channel = target.channel();
    Runnable sendTask =
        () -> {
          if (!channel.isActive()) {
            return;
          }
          byte[] frame =
              FrameCodec.packetBuffer(FrameCodec.HASH_NETSTREAM, packet.opcode(), packet.body());
          if (target.cryptEnabled()) {
            target
                .enc()
                .encodeInPlace(frame, FrameCodec.CRYPT_OFFSET, frame.length - FrameCodec.CRYPT_OFFSET);
          }
          target.countTx(frame.length);
          target.countTxFrame();
          WriteBatchScope.write(channel, frame);
        };
    if (channel.eventLoop() == null || channel.eventLoop().inEventLoop()) {
      sendTask.run();
    } else {
      channel.eventLoop().execute(sendTask);
    }
  }

  private static List<Integer> resolveHostClasses(P12WaveStateDao dao, int hostCharacterId) {
    if (dao == null || dao.database() == null || hostCharacterId <= 0) {
      return List.of();
    }
    try (Connection conn = dao.database().open()) {
      if (!tableExists(conn, "game_character") || !hasTableColumn(conn, "game_character", "class_id")) {
        return List.of();
      }
      String sql = "SELECT class_id FROM game_character WHERE id = ? LIMIT 1";
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setInt(1, hostCharacterId);
        try (ResultSet rs = ps.executeQuery()) {
          int classId = rs.next() ? rs.getInt(1) : 0;
          return classId > 0 ? List.of(classId) : List.of();
        }
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to resolve host class for character " + hostCharacterId, failure);
    }
  }

  public static int purgeExpiredWatchableRooms(P12WaveStateDao dao, long nowMs) {
    if (dao == null || dao.database() == null) {
      return 0;
    }
    WATCH_ROOM_LOCK.lock();
    try {
      return purgeExpiredWatchableRoomsLocked(dao, nowMs);
    } finally {
      WATCH_ROOM_LOCK.unlock();
    }
  }

  private static void purgeExpiredWatchableRoomsIfDueLocked(P12WaveStateDao dao, long nowMs) {
    long lastPurge = lastWatchablePurgeAtMs;
    if (lastPurge != Long.MIN_VALUE
        && nowMs >= lastPurge
        && nowMs - lastPurge < WATCHABLE_PURGE_MIN_INTERVAL_MS) {
      return;
    }
    purgeExpiredWatchableRoomsLocked(dao, nowMs);
  }

  private static int purgeExpiredWatchableRoomsLocked(P12WaveStateDao dao, long nowMs) {
    lastWatchablePurgeAtMs = nowMs;
    long cutoff = nowMs - WATCHABLE_ROOM_TTL_MS;
    List<Long> expiredRooms = new ArrayList<>();
    int updated =
        dao.runAtomic(
            true,
            conn -> {
              if (!hasWatchableTable(conn)) {
                return 0;
              }
              String selectSql =
                  "SELECT room_number FROM g12_watchable_stage_room "
                      + "WHERE state = 'ACTIVE' AND updated_at <= ?";
              try (PreparedStatement ps = conn.prepareStatement(selectSql)) {
                ps.setLong(1, cutoff);
                try (ResultSet rs = ps.executeQuery()) {
                  while (rs.next()) {
                    expiredRooms.add(rs.getLong(1));
                  }
                }
              }
              if (expiredRooms.isEmpty()) {
                return 0;
              }
              String updateSql =
                  "UPDATE g12_watchable_stage_room SET state = 'CLOSED', updated_at = ? "
                      + "WHERE state = 'ACTIVE' AND updated_at <= ?";
              try (PreparedStatement ps = conn.prepareStatement(updateSql)) {
                ps.setLong(1, nowMs);
                ps.setLong(2, cutoff);
                return ps.executeUpdate();
              }
            });
    for (Long roomNumber : expiredRooms) {
      clearRoomSpectatorsLocked(roomNumber);
    }
    return updated;
  }

  private static WatchableRoom findActiveRoom(P12WaveStateDao dao, long roomNumber, long nowMs) {
    try (Connection conn = dao.database().open()) {
      if (!hasWatchableTable(conn)) {
        return null;
      }
      String classesCol = hasWatchableClassesColumn(conn) ? "classes_csv" : "''";
      String sql =
          "SELECT room_number, host_character_id, stage_hash, sector_id, difficulty, "
              + "route_index, is_pvp, " + classesCol + ", updated_at"
              + " FROM g12_watchable_stage_room WHERE room_number = ? AND state = 'ACTIVE' LIMIT 1";
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setLong(1, roomNumber);
        try (ResultSet rs = ps.executeQuery()) {
          if (!rs.next()) {
            return null;
          }
          long updatedAt = rs.getLong(9);
          if (updatedAt <= nowMs - WATCHABLE_ROOM_TTL_MS) {
            return null;
          }
          return new WatchableRoom(
              rs.getLong(1), rs.getInt(2), rs.getInt(3), rs.getString(4),
              rs.getInt(5), rs.getInt(6), rs.getInt(7) != 0, parseClassesCsv(rs.getString(8)));
        }
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to query watchable stage room " + roomNumber, failure);
    }
  }

  private static String encodeClassesCsv(List<Integer> classes) {
    if (classes == null || classes.isEmpty()) {
      return "";
    }
    return classes.stream()
        .filter(id -> id != null && id > 0)
        .map(String::valueOf)
        .collect(java.util.stream.Collectors.joining(","));
  }

  private static List<Integer> parseClassesCsv(String raw) {
    if (raw == null || raw.isBlank()) {
      return List.of();
    }
    List<Integer> result = new ArrayList<>();
    for (String part : raw.split(",")) {
      int value = (int) Math.min(Integer.MAX_VALUE, parseNonNegativeLong(part));
      if (value > 0) {
        result.add(value);
      }
    }
    return List.copyOf(result);
  }

  private static ContainerPayload encodeClassesPayload(List<Integer> classes) {
    List<byte[]> items = new ArrayList<>(classes.size());
    for (int classId : classes) {
      items.add(new PacketWriter().u32(classId).toByteArray());
    }
    return ContainerPayload.arrayOf(items, 0);
  }

  private static boolean hasWatchableClassesColumn(Connection conn) throws SQLException {
    try (Statement stmt = conn.createStatement();
        ResultSet rs = stmt.executeQuery("PRAGMA table_info(g12_watchable_stage_room)")) {
      while (rs.next()) {
        if ("classes_csv".equalsIgnoreCase(rs.getString(2))) {
          return true;
        }
      }
      return false;
    }
  }

  private static boolean hasWatchableTable(Connection conn) throws SQLException {
    return tableExists(conn, "g12_watchable_stage_room");
  }

  static boolean tableExists(Connection conn, String tableName) throws SQLException {
    String sql = "SELECT 1 FROM sqlite_master WHERE type='table' AND name=? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, tableName);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static boolean hasTableColumn(Connection conn, String tableName, String columnName)
      throws SQLException {
    try (Statement stmt = conn.createStatement();
        ResultSet rs = stmt.executeQuery("PRAGMA table_info(" + tableName + ")")) {
      while (rs.next()) {
        if (columnName.equalsIgnoreCase(rs.getString(2))) {
          return true;
        }
      }
      return false;
    }
  }

  private static boolean hasFatigueRuleRow(Connection conn) throws SQLException {
    String sql = "SELECT 1 FROM fatigue_rule WHERE id = 1 LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql); ResultSet rs = ps.executeQuery()) {
      return rs.next();
    }
  }

  private static boolean characterExists(Connection conn, int characterId) throws SQLException {
    String sql = "SELECT 1 FROM game_character WHERE id = ? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static String readGameplaySetting(Connection conn, String key) throws SQLException {
    String sql = "SELECT value FROM gameplay_setting WHERE key = ? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, key);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getString(1) : null;
      }
    }
  }

  static boolean canShowTeleportGuidePopup(Session session) {
    if (session == null || session.isRevoked()) {
      return false;
    }
    if (session.channel() != null) {
      return session.channel().isActive() && isInTownScene(session);
    }
    return !isInCombatDungeon(session);
  }

  static String resolveTeleportGuideContext(Session session) {
    if (session != null && session.currentStage() != null && !session.currentStage().isBlank()) {
      return session.currentStage().trim();
    }
    return "TOWN_GUIDE";
  }

  static Set<String> tableColumns(Connection conn, String tableName) throws SQLException {
    Set<String> cols = new LinkedHashSet<>();
    try (Statement stmt = conn.createStatement();
        ResultSet rs = stmt.executeQuery("PRAGMA table_info(" + tableName + ")")) {
      while (rs.next()) {
        String name = rs.getString(2);
        if (name != null && !name.isBlank()) {
          cols.add(name.toLowerCase(Locale.ROOT));
        }
      }
    }
    return cols;
  }

  private static StaticNpcLookup lookupStaticNpcProfile(P12WaveStateDao dao, String npcId) {
    try (Connection conn = dao.database().open()) {
      boolean anyTable = false;
      for (String table : STATIC_NPC_TABLES) {
        if (!tableExists(conn, table)) {
          continue;
        }
        anyTable = true;
        NpcTransformProfile found = queryStaticNpcRow(conn, table, npcId);
        if (found != null) {
          return new StaticNpcLookup(true, found);
        }
      }
      return new StaticNpcLookup(anyTable, null);
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to verify static NPC catalog for " + npcId, failure);
    }
  }

  private static NpcTransformProfile queryStaticNpcRow(Connection conn, String table, String npcId)
      throws SQLException {
    Set<String> cols = tableColumns(conn, table);
    String idCol = "";
    if (cols.contains("id")) {
      idCol = "Id";
    } else if (cols.contains("npc_id")) {
      idCol = "npc_id";
    }
    if (idCol.isEmpty()) {
      return null;
    }
    String baseExpr = cols.contains("basenpcid") ? "COALESCE(BaseNpcId, '')" : "''";
    String rankExpr = cols.contains("rank") ? "COALESCE(Rank, '')" : "''";
    String levelExpr = cols.contains("level") ? "COALESCE(Level, 0)" : "0";
    String hpExpr = "0";
    if (cols.contains("maxhp")) {
      hpExpr = "COALESCE(MaxHp, 0)";
    } else if (cols.contains("max_hp")) {
      hpExpr = "COALESCE(max_hp, 0)";
    } else if (cols.contains("hp")) {
      hpExpr = "COALESCE(Hp, 0)";
    }
    String sql =
        "SELECT " + idCol + ", " + baseExpr + ", " + rankExpr + ", " + levelExpr + ", " + hpExpr
            + " FROM " + table + " WHERE " + idCol + " = ? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, npcId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        return new NpcTransformProfile(
            rs.getString(1), table, rs.getString(2), rs.getString(3), rs.getInt(4), rs.getDouble(5));
      }
    }
  }

  private static int resolveTransformTargetSerial(
      P12WaveStateDao dao,
      Session clientSession,
      String npcId,
      StaticNpcLookup staticLookup,
      boolean liveSession) {
    List<Integer> alive = collectAliveCombatSerials(clientSession);
    if (!alive.isEmpty()) {
      try (Connection conn = dao.database().open()) {
        for (int serial : alive) {
          String sourceNpcId = clientSession.questNpcId(serial);
          if (isAllowedTransformMapping(conn, sourceNpcId, npcId, staticLookup.profile())) {
            return serial;
          }
        }
        return -1;
      } catch (SQLException failure) {
        throw new IllegalStateException("Failed to verify monster transform mapping", failure);
      }
    }
    boolean roomHasTrackedMonsters = hasTrackedCombatMonsters(clientSession);
    if (liveSession || staticLookup.catalogPresent() || roomHasTrackedMonsters) {
      return -1;
    }
    return 0;
  }

  private static boolean isAllowedTransformMapping(
      Connection conn, String sourceNpcId, String targetNpcId, NpcTransformProfile targetProfile)
      throws SQLException {
    if (sourceNpcId == null || sourceNpcId.isBlank() || targetNpcId == null || targetNpcId.isBlank()) {
      return false;
    }
    if (sourceNpcId.equals(targetNpcId)) {
      return true;
    }
    String targetBase = targetProfile == null ? "" : targetProfile.baseNpcId();
    if (!targetBase.isBlank() && sourceNpcId.equals(targetBase)) {
      return true;
    }
    NpcTransformProfile sourceProfile = lookupStaticNpcProfileOnConn(conn, sourceNpcId);
    if (sourceProfile != null && !sourceProfile.baseNpcId().isBlank()) {
      if (targetNpcId.equals(sourceProfile.baseNpcId())
          || (!targetBase.isBlank() && sourceProfile.baseNpcId().equals(targetBase))) {
        return true;
      }
    }
    return hasExplicitTransformWhitelist(conn, sourceNpcId, targetNpcId);
  }

  private static NpcTransformProfile lookupStaticNpcProfileOnConn(Connection conn, String npcId)
      throws SQLException {
    for (String table : STATIC_NPC_TABLES) {
      if (!tableExists(conn, table)) {
        continue;
      }
      NpcTransformProfile found = queryStaticNpcRow(conn, table, npcId);
      if (found != null) {
        return found;
      }
    }
    return null;
  }

  private static boolean hasExplicitTransformWhitelist(
      Connection conn, String sourceNpcId, String targetNpcId) throws SQLException {
    for (String table : TRANSFORM_WHITELIST_TABLES) {
      if (!tableExists(conn, table)) {
        continue;
      }
      Set<String> cols = tableColumns(conn, table);
      String srcCol = firstMatchingColumn(cols, "source_npc_id", "sourcenpcid", "from_npc_id", "fromnpcid");
      String dstCol = firstMatchingColumn(cols, "target_npc_id", "targetnpcid", "to_npc_id", "tonpcid");
      if (srcCol.isEmpty() || dstCol.isEmpty()) {
        continue;
      }
      String sql =
          "SELECT 1 FROM " + table + " WHERE " + srcCol + " = ? AND " + dstCol + " = ? LIMIT 1";
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setString(1, sourceNpcId);
        ps.setString(2, targetNpcId);
        try (ResultSet rs = ps.executeQuery()) {
          if (rs.next()) {
            return true;
          }
        }
      }
    }
    return false;
  }

  private static String firstMatchingColumn(Set<String> cols, String... candidates) {
    for (String candidate : candidates) {
      if (cols.contains(candidate)) {
        return candidate;
      }
    }
    return "";
  }

  private static void applyTransformMonster(
      P12WaveStateDao dao,
      int characterId,
      Session clientSession,
      int targetSerial,
      String npcId,
      NpcTransformProfile profile,
      boolean movePos) {
    double profileMaxHp = profile == null ? 0.0 : profile.maxHp();
    int npcLevel = profile == null ? 0 : profile.level();
    if (targetSerial > 0 && isCombatReadable(clientSession)) {
      clientSession.stageRoom().combat().applyMonsterTransform(targetSerial, npcId, profileMaxHp, npcLevel);
    }
    String stageId = clientSession.currentStage().trim();
    String runKey = resolveStageRunKey(clientSession);
    String sourceTable = profile == null ? "" : profile.sourceTable();
    String baseNpcId = profile == null ? "" : profile.baseNpcId();
    String npcRank = profile == null ? "" : profile.rank();
    long now = System.currentTimeMillis();
    dao.runAtomic(
        true,
        conn -> {
          ensureSchema(conn);
          String sql =
              "INSERT INTO g12_stage_transform_state "
                  + "(character_id, run_key, stage_id, target_serial, npc_id, source_table, "
                  + "base_npc_id, npc_rank, npc_level, move_position, updated_at) "
                  + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) "
                  + "ON CONFLICT(character_id, run_key) DO UPDATE SET stage_id = excluded.stage_id, "
                  + "target_serial = excluded.target_serial, npc_id = excluded.npc_id, "
                  + "source_table = excluded.source_table, base_npc_id = excluded.base_npc_id, "
                  + "npc_rank = excluded.npc_rank, npc_level = excluded.npc_level, "
                  + "move_position = excluded.move_position, updated_at = excluded.updated_at";
          try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setInt(1, characterId);
            ps.setString(2, runKey);
            ps.setString(3, stageId);
            ps.setInt(4, targetSerial);
            ps.setString(5, npcId);
            ps.setString(6, sourceTable);
            ps.setString(7, baseNpcId);
            ps.setString(8, npcRank);
            ps.setInt(9, npcLevel);
            ps.setInt(10, movePos ? 1 : 0);
            ps.setLong(11, now);
            ps.executeUpdate();
          }
          return null;
        });
    dao.upsertProgressionState(characterId, "active_transform_monster", npcId, movePos ? 1 : 0);
  }

  static boolean isCombatReadable(Session session) {
    if (session == null || session.stageRoom() == null || session.stageRoom().combat() == null) {
      return false;
    }
    var channel = session.channel();
    return channel == null || (channel.isRegistered() && channel.eventLoop().inEventLoop());
  }

  static List<Integer> collectAliveCombatSerials(Session session) {
    if (!isCombatReadable(session)) {
      return List.of();
    }
    StageCombatState combat = session.stageRoom().combat();
    int playerSerial = session.playerSerial();
    LinkedHashSet<Integer> result = new LinkedHashSet<>();
    for (int serial : combat.aliveSerials()) {
      if (serial > 0 && serial != playerSerial) {
        result.add(serial);
      }
    }
    for (Integer serial : combat.monsterSerials().keySet()) {
      if (serial != null && serial > 0 && serial != playerSerial && combat.monsterHp(serial) > 0.0) {
        result.add(serial);
      }
    }
    return List.copyOf(result);
  }

  private static boolean hasTrackedCombatMonsters(Session session) {
    if (!isCombatReadable(session)) {
      return false;
    }
    StageCombatState combat = session.stageRoom().combat();
    return !combat.monsterSerials().isEmpty();
  }

  public static String resolveStageRunKey(Session session) {
    String runId = session == null ? null : session.dungeonRunId();
    if (runId != null && !runId.isBlank()) {
      return runId.trim();
    }
    String stage = session == null || session.currentStage() == null ? "" : session.currentStage().trim();
    long generation = isCombatReadable(session) ? session.stageRoom().combat().sectorEntryGeneration() : 0L;
    return stage + "#" + generation;
  }

  private static boolean canUpdateVillageDps(Session session) {
    if (session != null && session.channel() != null) {
      return isInTownScene(session);
    }
    return !isInCombatDungeon(session);
  }

  private static boolean isInTownScene(Session session) {
    return session != null && isTownStageName(session.currentStage());
  }

  private static boolean isTownStageName(String stage) {
    if (stage == null || stage.isBlank()) {
      return false;
    }
    String trimmed = stage.trim();
    if (!isValidStageId(trimmed)) {
      return false;
    }
    String lower = trimmed.toLowerCase(Locale.ROOT);
    if (hasNonTownStageKeyword(lower)) {
      return false;
    }
    return lower.contains("village") || lower.contains("town") || lower.contains("lobby");
  }

  private static boolean hasNonTownStageKeyword(String lowerStage) {
    return lowerStage.contains("stage")
        || lowerStage.contains("dungeon")
        || lowerStage.contains("arena")
        || lowerStage.contains("raid")
        || lowerStage.contains("wave")
        || lowerStage.contains("boss")
        || lowerStage.contains("pvp")
        || lowerStage.contains("tower")
        || lowerStage.contains("chaos")
        || lowerStage.contains("event")
        || lowerStage.contains("sector");
  }

  static boolean isInCombatDungeon(Session session) {
    if (session == null) {
      return false;
    }
    String stage = session.currentStage();
    if (stage == null || stage.isBlank()) {
      return false;
    }
    return !isTownStageName(stage);
  }

  private static boolean isValidStageId(String stageId) {
    if (stageId == null || stageId.isEmpty() || stageId.length() > 64) {
      return false;
    }
    for (int i = 0; i < stageId.length(); i++) {
      char ch = stageId.charAt(i);
      boolean ok = Character.isLetterOrDigit(ch) || ch == '_' || ch == '-' || ch == '.';
      if (!ok) {
        return false;
      }
    }
    return true;
  }

  private static long parseNonNegativeLong(String raw) {
    if (raw == null || raw.isBlank()) {
      return 0L;
    }
    try {
      long value = Long.parseLong(raw.trim());
      return Math.max(0L, value);
    } catch (NumberFormatException ignored) {
      return 0L;
    }
  }

  private static void rejectWatchStage(Map<String, Object> overrides) {
    overrides.put("StageHash", 0);
    overrides.put("SectorId", "");
    overrides.put("Difficulty", 0);
    overrides.put("SelectedRouteIndex", 0);
    overrides.put("IsPvp", false);
    overrides.put("RoomNumber", 0L);
    overrides.put("zenith.suppressUnresolvedReply", true);
  }

  private static void rejectRoleCombatSelect(Map<String, Object> overrides) {
    overrides.put("Result", 1);
    overrides.put("StageId", "");
    overrides.put("DifficultyType", 0);
  }

  private static void rejectTransformMonster(Map<String, Object> overrides) {
    overrides.put("IsValiationPass", false);
    overrides.put("IsMovePosition", false);
    overrides.put("NpcId", "");
  }
}
