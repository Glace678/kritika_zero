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
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.DoubleSupplier;
import org.jfzr.combat.ChaosTowerPlanFiles;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.data.dao.StageInfoDao;
import org.jfzr.data.dao.VipEffectsDao;
import org.jfzr.game.GameContext;
import org.jfzr.handler.GameHandler;
import org.jfzr.net.WriteBatchScope;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.P12BinaryWireCodec.ContainerPayload;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.StageCombatState;
import org.jfzr.protocol.TownCombatPowerSync;
import org.jfzr.session.Session;
import org.jfzr.social.community.SocialBody;
import org.jfzr.world.stage.ParallelMazeRules;
import org.jfzr.world.stage.StageEntryResourceTxn;
import org.jfzr.world.stage.StageReferences;
import org.jfzr.world.zenithboss.WorldBossQueries;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class StageLobbyStateStore {
  private static final Logger log = LoggerFactory.getLogger(StageLobbyStateStore.class);
  public static final int MAX_CHAOS_DIFFICULTY = 10;
  public static final int MAX_DICE_ROUND_ID = 1024;
  public static final int MAX_DICE_ROLLS_PER_RUN = 16;
  public static final int MAX_DICE_ROLLS_PER_WINDOW = 6;
  public static final long DICE_ROLL_WINDOW_MS = 10_000L;
  public static final long MAX_VALID_VILLAGE_DPS = 10_000_000_000L;
  public static final long MAX_ONLINE_VILLAGE_DPS_DELTA = 100_000_000L;
  public static final String KEY_VILLAGE_DPS_PEAK = "village_dps_peak";
  public static final String KEY_VILLAGE_DPS_SESSION = "village_dps_session";
  public static final long WATCHABLE_ROOM_TTL_MS = 30L * 60L * 1000L;
  public static final int DEFAULT_RECHALLENGE_FATIGUE_COST = 1;
  public static final String INTRUSION_MISSED_DROP_ID = "__MISSED__";
  public static final int S2C_WATCH_LOAD_END = 27408;
  public static final int S2C_CHANGE_SECTOR_LOAD_END = 31622;
  public static final int S2C_STAGE_MOVE_FINISHED = 19661;
  private static final long VILLAGE_DPS_WARN_INTERVAL_MS = 30_000L;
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
  private static final ConcurrentHashMap<Integer, ReentrantLock> RECHALLENGE_LOCKS =
      new ConcurrentHashMap<>();
  private static final ConcurrentHashMap<Integer, DiceThrottleState> DICE_THROTTLE_STATE =
      new ConcurrentHashMap<>();
  private static final Map<Database, SchemaGate> SCHEMA_GATES = new WeakHashMap<>();

  private static final class SchemaGate {
    private volatile boolean committed;

    void ensure(P12WaveStateDao dao) {
      if (committed) {
        return;
      }
      synchronized (this) {
        if (committed) {
          return;
        }
        dao.runAtomic(true, conn -> {
          ensureSchema(conn);
          return null;
        });
        committed = true;
      }
    }
  }

  private static final class DiceThrottleState {
    long windowStartMs;
    int windowAttempts;
    String runKey = "";
    int runAcceptedCount;
  }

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

  public static void ensureSchemaCommitted(P12WaveStateDao dao) {
    if (dao == null || dao.database() == null) {
      return;
    }
    SchemaGate gate;
    synchronized (SCHEMA_GATES) {
      gate = SCHEMA_GATES.computeIfAbsent(dao.database(), ignored -> new SchemaGate());
    }
    gate.ensure(dao);
  }

  public static void useClock(Clock customClock) {
    clock = Objects.requireNonNull(customClock, "clock");
  }

  public static void resetClock() {
    clock = Clock.systemUTC();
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
      DICE_THROTTLE_STATE.remove(characterId);
      unregisterSpectator(characterId);
    }
  }

  public static boolean isHostSessionTracked(int characterId) {
    return characterId > 0 && TRACKED_HOST_SESSIONS.containsKey(characterId);
  }

  public static Set<Integer> spectatorsForRoom(long roomNumber) {
    Set<Integer> ids = ROOM_SPECTATORS.get(roomNumber);
    if (ids == null || ids.isEmpty()) {
      return Set.of();
    }
    return Set.copyOf(ids);
  }

  public static List<Session> spectatorSessionsForRoom(long roomNumber) {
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
        unregisterSpectator(id);
        continue;
      }
      active.add(session);
    }
    return List.copyOf(active);
  }

  public static void unregisterSpectator(int characterId) {
    if (characterId <= 0) {
      return;
    }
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
    ensureSchemaCommitted(dao);
    dao.runAtomic(true, conn -> {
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
  }

  public static void closeWatchableRoom(P12WaveStateDao dao, long roomNumber) {
    if (dao == null || roomNumber <= 0L) {
      return;
    }
    clearRoomSpectators(roomNumber);
    long now = clock.millis();
    ensureSchemaCommitted(dao);
    dao.runAtomic(true, conn -> {
      String sql =
          "UPDATE g12_watchable_stage_room SET state = 'CLOSED', updated_at = ? WHERE room_number = ?";
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setLong(1, now);
        ps.setLong(2, roomNumber);
        ps.executeUpdate();
      }
      return null;
    });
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
    byte[] body = packet == null || packet.body() == null ? new byte[0] : packet.body();
    long roomNumber = body.length >= 4 ? Integer.toUnsignedLong(P12WireDecoders.readIntAt(body, 0)) : 0L;
    if (dao == null || characterId <= 0 || roomNumber <= 0L || isInCombatDungeon(clientSession)) {
      rejectWatchStage(overrides);
      return;
    }
    long now = clock.millis();
    purgeExpiredWatchableRooms(dao, now);
    WatchableRoom room = findActiveRoom(dao, roomNumber, now);
    if (room == null || room.hostCharacterId() == characterId) {
      rejectWatchStage(overrides);
      return;
    }
    if (isHostUnavailableForWatch(room.hostCharacterId(), clientSession)) {
      closeWatchableRoom(dao, room.roomNumber());
      rejectWatchStage(overrides);
      return;
    }
    registerSpectator(room.roomNumber(), characterId, clientSession);
    dao.upsertProgressionState(
        characterId, "watching_room_number", Long.toString(room.roomNumber()),
        (int) Math.min(Integer.MAX_VALUE, room.roomNumber()));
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
    Session tracked = characterId > 0 ? TRACKED_HOST_SESSIONS.get(characterId) : null;
    handleRoleCombatSelect(dao, characterId, tracked, packet, overrides);
  }

  static void handleRoleCombatSelect(
      P12WaveStateDao dao,
      int characterId,
      Session clientSession,
      Packet packet,
      Map<String, Object> overrides) {
    byte[] body = unwrapBusinessBody(clientSession, packet);
    if (dao == null || characterId <= 0 || body == null) {
      rejectRoleCombatSelect(overrides);
      return;
    }
    String rawStageId = P12WireDecoders.tryReadWideStringAt(body, 0).trim();
    int diffOffset = P12WireDecoders.nextWideStringOffset(body, 0);
    if (diffOffset <= 0 || diffOffset + 4 > body.length) {
      rejectRoleCombatSelect(overrides);
      return;
    }
    int difficulty = P12WireDecoders.readIntAt(body, diffOffset);
    String stageId = resolveRegisteredCombatStageId(dao, rawStageId);
    if (stageId == null || !isValidStageDifficulty(difficulty)) {
      rejectRoleCombatSelect(overrides);
      return;
    }
    long now = clock.millis();
    Boolean accepted =
        dao.runAtomic(
            true,
            conn -> {
              if (loadProgressionLevelAtomic(conn, characterId, "role_change_ready", 0) != 0) {
                return false;
              }
              upsertProgressionStateAtomic(
                  conn, characterId, "role_combat_stage", stageId, difficulty, now);
              return true;
            });
    if (!Boolean.TRUE.equals(accepted)) {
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
    byte[] body = packet == null || packet.body() == null ? new byte[0] : packet.body();
    String npcId = P12WireDecoders.tryReadWideStringAt(body, 0).trim();
    int moveOffset = P12WireDecoders.nextWideStringOffset(body, 0);
    boolean movePos = moveOffset > 0 && moveOffset < body.length && (body[moveOffset] & 0xFF) != 0;
    if (dao == null
        || dao.database() == null
        || characterId <= 0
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
    ensureSchemaCommitted(dao);
    return Boolean.TRUE.equals(
        dao.runAtomic(
            true,
            conn -> {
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
    handleRequestRechallenge(null, dao, characterId, clientSession, overrides);
  }

  static void handleRequestRechallenge(
      GameContext context,
      P12WaveStateDao dao,
      int characterId,
      Session clientSession,
      Map<String, Object> overrides) {
    if (dao == null || characterId <= 0) {
      overrides.put("Result", 1);
      return;
    }
    ReentrantLock lock =
        RECHALLENGE_LOCKS.computeIfAbsent(characterId, ignored -> new ReentrantLock());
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
    String canonical = resolveRegisteredCombatStageId(dao, selected);
    return canonical == null ? "" : canonical;
  }

  static boolean hasSelectedCombatStage(P12WaveStateDao dao, int characterId) {
    if (dao == null || characterId <= 0) {
      return false;
    }
    String selected = dao.loadProgressionValue(characterId, "role_combat_stage", "").trim();
    return resolveRegisteredCombatStageId(dao, selected) != null;
  }

  static void handleRoleCombatCancel(
      P12WaveStateDao dao, int characterId, Map<String, Object> overrides) {
    if (dao == null || characterId <= 0) {
      overrides.put("Result", 1);
      return;
    }
    long now = clock.millis();
    Boolean cancelled =
        dao.runAtomic(
            true,
            conn -> {
              String selected =
                  loadProgressionValueAtomic(conn, characterId, "role_combat_stage", "").trim();
              if (selected.isEmpty()) {
                return false;
              }
              upsertProgressionStateAtomic(conn, characterId, "role_combat_stage", "", 0, now);
              upsertProgressionStateAtomic(conn, characterId, "role_change_ready", "false", 0, now);
              upsertProgressionStateAtomic(conn, characterId, "selected_role_type", "", 0, now);
              return true;
            });
    overrides.put("Result", Boolean.TRUE.equals(cancelled) ? 0 : 1);
  }

  static boolean applyRoleChangeReadyAtomic(
      P12WaveStateDao dao, int characterId, boolean ready) {
    if (dao == null || characterId <= 0) {
      return false;
    }
    long now = clock.millis();
    return Boolean.TRUE.equals(
        dao.runAtomic(
            true,
            conn -> {
              if (!ready) {
                upsertProgressionStateAtomic(
                    conn, characterId, "role_change_ready", "false", 0, now);
                return true;
              }
              String selected =
                  loadProgressionValueAtomic(conn, characterId, "role_combat_stage", "").trim();
              if (resolveRegisteredCombatStageIdOnConn(conn, selected) == null) {
                return false;
              }
              upsertProgressionStateAtomic(conn, characterId, "role_change_ready", "true", 1, now);
              return true;
            }));
  }

  record RoleSelectOutcome(boolean accepted, int roleType) {}

  static RoleSelectOutcome applyRoleSelectAtomic(
      P12WaveStateDao dao, int characterId, int requestedRoleType) {
    if (dao == null || characterId <= 0) {
      return new RoleSelectOutcome(false, 0);
    }
    long now = clock.millis();
    return dao.runAtomic(
        true,
        conn -> {
          int currentRole = loadProgressionLevelAtomic(conn, characterId, "selected_role_type", 0);
          String selected =
              loadProgressionValueAtomic(conn, characterId, "role_combat_stage", "").trim();
          boolean readyLocked =
              loadProgressionLevelAtomic(conn, characterId, "role_change_ready", 0) != 0;
          if (resolveRegisteredCombatStageIdOnConn(conn, selected) == null || readyLocked) {
            return new RoleSelectOutcome(false, currentRole);
          }
          upsertProgressionStateAtomic(
              conn, characterId, "selected_role_type", "SELECTED", requestedRoleType, now);
          return new RoleSelectOutcome(true, requestedRoleType);
        });
  }

  static void handleSelectChaosDifficulty(
      P12WaveStateDao dao, int characterId, Packet packet) {
    if (dao == null || characterId <= 0 || packet == null || packet.bodyLength() < 4) {
      return;
    }
    int difficulty = P12WireDecoders.readIntAt(packet.body(), 0);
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
    int maxUnlocked =
        dao.loadProgressionLevel(characterId, "chaos_tower_max_difficulty", minDifficulty);
    int clampedCap =
        Math.clamp(maxUnlocked <= 0 ? minDifficulty : maxUnlocked, minDifficulty, maxDifficulty);
    if (difficulty > clampedCap) {
      return;
    }
    String label = Integer.toString(difficulty);
    dao.putPreference(characterId, "chaos_tower_difficulty", label);
    dao.upsertProgressionState(characterId, "chaos_tower_difficulty", label, difficulty);
  }

  static void handleRollDice(
      P12WaveStateDao dao, int characterId, Packet packet, Map<String, Object> overrides) {
    Session tracked = characterId > 0 ? TRACKED_HOST_SESSIONS.get(characterId) : null;
    handleRollDice(dao, characterId, tracked, packet, overrides);
  }

  static void handleRollDice(
      P12WaveStateDao dao,
      int characterId,
      Session clientSession,
      Packet packet,
      Map<String, Object> overrides) {
    if (dao == null
        || characterId <= 0
        || clientSession == null
        || clientSession.villageEntry()
        || !isInCombatDungeon(clientSession)) {
      rejectRollDice(overrides);
      return;
    }
    byte[] body = unwrapBusinessBody(clientSession, packet);
    if (body == null || body.length < 4) {
      rejectRollDice(overrides);
      return;
    }
    int roundId = P12WireDecoders.readIntAt(body, 0);
    if (roundId <= 0 || roundId > MAX_DICE_ROUND_ID) {
      rejectRollDice(overrides);
      return;
    }
    long now = clock.millis();
    String runKey = resolveStageRunKey(clientSession);
    if (!tryAcquireDiceThrottle(characterId, runKey, now)) {
      rejectRollDice(overrides);
      return;
    }
    int candidate = 1 + DICE_RNG.nextInt(100);
    ensureSchemaCommitted(dao);
    DiceOutcome outcome =
        dao.runAtomic(true, conn -> recordRoundDiceAtomic(conn, characterId, roundId, candidate, now));
    overrides.put("Result", outcome.accepted() ? 0 : 1);
    overrides.put("RandomNumber", outcome.rollValue());
    if (outcome.accepted()) {
      recordDiceRunAccepted(characterId, runKey);
      dao.putPreference(characterId, "last_dice_roll", Integer.toString(outcome.rollValue()));
    }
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
    long existingPeak = loadPersistedVillageDps(dao, characterId, peakCache);
    if (dao == null || characterId <= 0 || packet == null || packet.bodyLength() < 8) {
      overrides.put("Value", existingPeak);
      return;
    }
    if (!canUpdateVillageDps(clientSession)) {
      overrides.put("Value", existingPeak);
      return;
    }
    long reported = new PacketReader(packet.body()).u64();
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
    persistVillageDpsKey(dao, characterId, KEY_VILLAGE_DPS_SESSION, authoritativePower);
    long newPeak = Math.max(existingPeak, authoritativePower);
    if (peakCache != null) {
      peakCache.put(characterId, newPeak);
    }
    persistVillageDpsKey(dao, characterId, KEY_VILLAGE_DPS_PEAK, newPeak);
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

  private static boolean isOnlineSession(Session session) {
    return session != null && session.channel() != null;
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

  private static void registerSpectator(long roomNumber, int characterId, Session session) {
    unregisterSpectator(characterId);
    ROOM_SPECTATORS.computeIfAbsent(roomNumber, ignored -> ConcurrentHashMap.newKeySet()).add(characterId);
    SPECTATOR_ROOM.put(characterId, roomNumber);
    if (session != null) {
      SPECTATOR_SESSIONS.put(characterId, session);
    }
  }

  private static void clearRoomSpectators(long roomNumber) {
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
    long cutoff = nowMs - WATCHABLE_ROOM_TTL_MS;
    List<Long> expiredRooms = findExpiredActiveRoomNumbers(dao, cutoff);
    if (expiredRooms.isEmpty()) {
      return 0;
    }
    for (Long roomNumber : expiredRooms) {
      clearRoomSpectators(roomNumber);
    }
    return dao.runAtomic(true, conn -> {
      String sql =
          "UPDATE g12_watchable_stage_room SET state = 'CLOSED', updated_at = ? "
              + "WHERE state = 'ACTIVE' AND updated_at <= ?";
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setLong(1, nowMs);
        ps.setLong(2, cutoff);
        return ps.executeUpdate();
      }
    });
  }

  private static List<Long> findExpiredActiveRoomNumbers(P12WaveStateDao dao, long cutoff) {
    try (Connection conn = dao.database().open()) {
      if (!hasWatchableTable(conn)) {
        return List.of();
      }
      List<Long> expired = new ArrayList<>();
      String sql = "SELECT room_number FROM g12_watchable_stage_room WHERE state = 'ACTIVE' AND updated_at <= ?";
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setLong(1, cutoff);
        try (ResultSet rs = ps.executeQuery()) {
          while (rs.next()) {
            expired.add(rs.getLong(1));
          }
        }
      }
      return expired;
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to query expired watchable rooms", failure);
    }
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
    ensureSchemaCommitted(dao);
    dao.runAtomic(
        true,
        conn -> {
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

  private static void rejectRollDice(Map<String, Object> overrides) {
    overrides.put("Result", 1);
    overrides.put("RandomNumber", 0);
  }

  private static byte[] unwrapBusinessBody(Session clientSession, Packet packet) {
    if (packet == null || packet.body() == null) {
      return null;
    }
    if (clientSession == null) {
      return packet.body();
    }
    try {
      Packet business = SocialBody.businessPacket(clientSession, packet);
      return business.body() == null ? new byte[0] : business.body();
    } catch (BusinessRejectionException rejected) {
      return null;
    }
  }

  private static boolean tryAcquireDiceThrottle(int characterId, String runKey, long nowMs) {
    if (DICE_THROTTLE_STATE.size() > 8192) {
      DICE_THROTTLE_STATE.clear();
    }
    DiceThrottleState state =
        DICE_THROTTLE_STATE.computeIfAbsent(characterId, ignored -> new DiceThrottleState());
    synchronized (state) {
      if (!Objects.equals(state.runKey, runKey)) {
        state.runKey = runKey;
        state.runAcceptedCount = 0;
      }
      if (state.runAcceptedCount >= MAX_DICE_ROLLS_PER_RUN) {
        return false;
      }
      if (nowMs - state.windowStartMs >= DICE_ROLL_WINDOW_MS || nowMs < state.windowStartMs) {
        state.windowStartMs = nowMs;
        state.windowAttempts = 0;
      }
      if (state.windowAttempts >= MAX_DICE_ROLLS_PER_WINDOW) {
        return false;
      }
      state.windowAttempts++;
      return true;
    }
  }

  private static void recordDiceRunAccepted(int characterId, String runKey) {
    DiceThrottleState state = DICE_THROTTLE_STATE.get(characterId);
    if (state == null) {
      return;
    }
    synchronized (state) {
      if (Objects.equals(state.runKey, runKey)) {
        state.runAcceptedCount++;
      }
    }
  }

  private static String resolveRegisteredCombatStageId(P12WaveStateDao dao, String stageId) {
    if (dao == null || !isValidStageId(stageId) || isTownStageName(stageId)) {
      return null;
    }
    if (dao.database() == null) {
      return hasNonTownStageKeyword(stageId.toLowerCase(Locale.ROOT)) ? stageId : null;
    }
    try (Connection conn = dao.database().open()) {
      return resolveRegisteredCombatStageIdOnConn(conn, stageId);
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to verify combat stage catalog for " + stageId, failure);
    }
  }

  private static String resolveRegisteredCombatStageIdOnConn(Connection conn, String stageId)
      throws SQLException {
    if (!isValidStageId(stageId) || isTownStageName(stageId)) {
      return null;
    }
    boolean hasStageInfo = tableExists(conn, "StageInfo") && hasTableColumn(conn, "StageInfo", "Id");
    if (hasStageInfo) {
      String fromStageInfo = lookupStageInfoId(conn, stageId);
      if (fromStageInfo != null) {
        return fromStageInfo;
      }
      return lookupEnabledLimitRuleStage(conn, stageId);
    }
    String fromRule = lookupEnabledLimitRuleStage(conn, stageId);
    if (fromRule != null) {
      return fromRule;
    }
    return hasNonTownStageKeyword(stageId.toLowerCase(Locale.ROOT)) ? stageId : null;
  }

  private static String lookupStageInfoId(Connection conn, String stageId) throws SQLException {
    boolean hasStageType = hasTableColumn(conn, "StageInfo", "StageType");
    String sql =
        hasStageType
            ? "SELECT Id FROM StageInfo WHERE LOWER(Id) = LOWER(?) "
                + "AND (StageType IS NULL OR UPPER(TRIM(StageType)) != 'VILLAGE') "
                + "ORDER BY CASE WHEN Id = ? THEN 0 ELSE 1 END, Id ASC LIMIT 1"
            : "SELECT Id FROM StageInfo WHERE LOWER(Id) = LOWER(?) "
                + "ORDER BY CASE WHEN Id = ? THEN 0 ELSE 1 END, Id ASC LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, stageId);
      ps.setString(2, stageId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getString(1) : null;
      }
    }
  }

  private static String lookupEnabledLimitRuleStage(Connection conn, String stageId)
      throws SQLException {
    if (!tableExists(conn, "g12_account_stage_limit_rule")) {
      return null;
    }
    String sql =
        "SELECT stage_key FROM g12_account_stage_limit_rule "
            + "WHERE LOWER(stage_key) = LOWER(?) AND enabled != 0 "
            + "ORDER BY CASE WHEN stage_key = ? THEN 0 ELSE 1 END, stage_key ASC LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, stageId);
      ps.setString(2, stageId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getString(1) : null;
      }
    }
  }

  private static String loadProgressionValueAtomic(
      Connection conn, int characterId, String stateKey, String fallback) throws SQLException {
    String sql =
        "SELECT state_value FROM p12_progression_state WHERE character_id = ? AND state_key = ? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setString(2, stateKey);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return fallback;
        }
        String value = rs.getString(1);
        return value == null ? fallback : value;
      }
    }
  }

  private static int loadProgressionLevelAtomic(
      Connection conn, int characterId, String stateKey, int fallback) throws SQLException {
    String sql =
        "SELECT level_value FROM p12_progression_state WHERE character_id = ? AND state_key = ? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setString(2, stateKey);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : fallback;
      }
    }
  }

  private static void upsertProgressionStateAtomic(
      Connection conn,
      int characterId,
      String stateKey,
      String stateValue,
      int levelValue,
      long nowMs) throws SQLException {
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
      ps.setLong(5, nowMs);
      ps.executeUpdate();
    }
  }
}
