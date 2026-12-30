// 【模块职责】管理观战房间状态、角色战斗选择/取消、混沌塔难度校验、掷骰防重摇与城镇木桩峰值持久状态机。
// 【上游入口与下游输出】StageVisitRequests 与 P12CombatStageService 委派调用；读写 g12_* 与 p12_progression_state。
// 【线程模型与不变量】所有状态迁移均先校验合法性与前置状态，非法或截断报文不落库；木桩峰值跨重启单调递增。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更状态机或边界后运行 LoopG12StageRankingEventRegression 与 P12AllWavesRegression。

package org.jfzr.feature;

import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Locale;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.protocol.P12BinaryWireCodec.ContainerPayload;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.session.Session;
import org.jfzr.social.community.SocialBody;

public final class StageLobbyStateStore {
  public static final int MAX_CHAOS_DIFFICULTY = 10;
  public static final long MAX_VALID_VILLAGE_DPS = 10_000_000_000L;
  static final long RATE_LIMIT_WINDOW_MS = 1000L;
  static final int MAX_COUNTER_PER_WINDOW = 3;
  static final int MAX_RECHALLENGE_PER_WINDOW = 4;
  static final int MAX_DPS_PER_WINDOW = 10;
  private static final int MAX_RATE_LIMITER_ENTRIES = 8192;
  private static final SecureRandom DICE_RNG = new SecureRandom();
  private static final ConcurrentHashMap<Long, RateWindow> RATE_LIMITER = new ConcurrentHashMap<>();

  private static final class RateWindow {
    long windowStartMs;
    int count;

    RateWindow(long startMs) {
      this.windowStartMs = startMs;
    }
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
        + "PRIMARY KEY (character_id, round_id))"
  };

  private StageLobbyStateStore() {}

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

  public static void registerWatchableRoom(
      P12WaveStateDao dao, long roomNumber, int hostCharacterId, int stageHash,
      String sectorId, int difficulty, int routeIndex, boolean pvp) {
    registerWatchableRoom(
        dao, roomNumber, hostCharacterId, stageHash, sectorId, difficulty, routeIndex, pvp, List.of());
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
    String classesCsv = encodeClassesCsv(classes);
    long now = System.currentTimeMillis();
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
  }

  public static void closeWatchableRoom(P12WaveStateDao dao, long roomNumber) {
    if (dao == null || roomNumber <= 0L) {
      return;
    }
    long now = System.currentTimeMillis();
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
  }

  static Packet unwrapBusinessPacket(Session clientSession, int characterId, Packet packet) {
    if (packet == null) {
      return null;
    }
    if (clientSession == null || clientSession.channel() == null) {
      return packet;
    }
    if (characterId <= 0 || clientSession.characterId() != characterId) {
      return null;
    }
    try {
      return SocialBody.businessPacket(clientSession, packet);
    } catch (BusinessRejectionException rejected) {
      return null;
    }
  }

  static boolean allowRateLimited(int characterId, int opcode, int maxPerWindow, long windowMs) {
    if (characterId <= 0 || maxPerWindow <= 0 || windowMs <= 0L) {
      return false;
    }
    long now = System.currentTimeMillis();
    pruneRateLimiterIfNeeded(now, windowMs);
    long key = (((long) characterId) << 32) | (opcode & 0xFFFFFFFFL);
    RateWindow bucket = RATE_LIMITER.computeIfAbsent(key, ignored -> new RateWindow(now));
    synchronized (bucket) {
      if (now - bucket.windowStartMs >= windowMs) {
        bucket.windowStartMs = now;
        bucket.count = 1;
        return true;
      }
      if (bucket.count >= maxPerWindow) {
        return false;
      }
      bucket.count++;
      return true;
    }
  }

  private static void pruneRateLimiterIfNeeded(long now, long windowMs) {
    if (RATE_LIMITER.size() < MAX_RATE_LIMITER_ENTRIES) {
      return;
    }
    RATE_LIMITER.entrySet().removeIf(entry -> {
      RateWindow bucket = entry.getValue();
      synchronized (bucket) {
        return now - bucket.windowStartMs >= windowMs;
      }
    });
    if (RATE_LIMITER.size() >= MAX_RATE_LIMITER_ENTRIES) {
      RATE_LIMITER.clear();
    }
  }

  static void handleWatchStage(
      P12WaveStateDao dao,
      int characterId,
      Session clientSession,
      Packet packet,
      Map<String, Object> overrides) {
    Packet decoded = unwrapBusinessPacket(clientSession, characterId, packet);
    if (decoded == null) {
      rejectWatchStage(overrides);
      return;
    }
    byte[] body = decoded.body() == null ? new byte[0] : decoded.body();
    long roomNumber = body.length >= 4 ? Integer.toUnsignedLong(P12WireDecoders.readIntAt(body, 0)) : 0L;
    if (dao == null || characterId <= 0 || roomNumber <= 0L) {
      rejectWatchStage(overrides);
      return;
    }
    WatchableRoom room = dao.runAtomic(true, conn -> {
      WatchableRoom active = findActiveRoom(conn, roomNumber);
      if (active == null || active.hostCharacterId() == characterId) {
        return null;
      }
      upsertProgressionState(
          conn,
          characterId,
          "watching_room_number",
          Long.toString(active.roomNumber()),
          (int) Math.min(Integer.MAX_VALUE, active.roomNumber()),
          System.currentTimeMillis());
      return active;
    });
    if (room == null) {
      rejectWatchStage(overrides);
      return;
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
  }

  static void handleRoleCombatSelect(
      P12WaveStateDao dao,
      int characterId,
      Session clientSession,
      Packet packet,
      Map<String, Object> overrides) {
    Packet decoded = unwrapBusinessPacket(clientSession, characterId, packet);
    if (decoded == null) {
      rejectRoleCombatSelect(overrides);
      return;
    }
    byte[] body = decoded.body() == null ? new byte[0] : decoded.body();
    String stageId = P12WireDecoders.tryReadWideStringAt(body, 0).trim();
    int diffOffset = P12WireDecoders.nextWideStringOffset(body, 0);
    int difficulty =
        diffOffset > 0 && diffOffset + 4 <= body.length ? P12WireDecoders.readIntAt(body, diffOffset) : 1;
    if (dao == null || characterId <= 0 || !isValidStageId(stageId) || !isValidStageDifficulty(difficulty)) {
      rejectRoleCombatSelect(overrides);
      return;
    }
    boolean accepted = dao.runAtomic(true, conn -> {
      if (loadProgressionLevel(conn, characterId, "role_change_ready", 0) != 0) {
        return false;
      }
      upsertProgressionState(
          conn, characterId, "role_combat_stage", stageId, difficulty, System.currentTimeMillis());
      return true;
    });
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
    Packet decoded = unwrapBusinessPacket(clientSession, characterId, packet);
    if (decoded == null) {
      overrides.put("IsValiationPass", false);
      overrides.put("IsMovePosition", false);
      overrides.put("NpcId", "");
      return;
    }
    byte[] body = decoded.body() == null ? new byte[0] : decoded.body();
    String npcId = P12WireDecoders.tryReadWideStringAt(body, 0).trim();
    int moveOffset = P12WireDecoders.nextWideStringOffset(body, 0);
    boolean movePos = moveOffset > 0 && moveOffset < body.length && (body[moveOffset] & 0xFF) != 0;
    if (dao == null || characterId <= 0 || !isInCombatDungeon(clientSession) || !isValidStageId(npcId)) {
      overrides.put("IsValiationPass", false);
      overrides.put("IsMovePosition", false);
      overrides.put("NpcId", "");
      return;
    }
    dao.upsertProgressionState(characterId, "active_transform_monster", npcId, movePos ? 1 : 0);
    overrides.put("IsValiationPass", true);
    overrides.put("IsMovePosition", movePos);
    overrides.put("NpcId", npcId);
  }

  static void handleRequestRechallenge(
      P12WaveStateDao dao,
      int characterId,
      Session clientSession,
      Packet packet,
      Map<String, Object> overrides) {
    if (dao == null
        || characterId <= 0
        || unwrapBusinessPacket(clientSession, characterId, packet) == null
        || !allowRateLimited(
            characterId,
            P12CombatStageService.OP_REQUEST_RECHALLENGE,
            MAX_RECHALLENGE_PER_WINDOW,
            RATE_LIMIT_WINDOW_MS)) {
      overrides.put("Result", 1);
      return;
    }
    boolean accepted = dao.runAtomic(true, conn -> {
      String stageContext = resolveStageContext(conn, characterId, clientSession);
      if (stageContext.isEmpty()) {
        return false;
      }
      if (loadProgressionLevel(conn, characterId, "role_change_ready", 0) != 0) {
        return false;
      }
      incrementProgressionLevel(
          conn, characterId, "stage_rechallenges", stageContext, 1, System.currentTimeMillis());
      return true;
    });
    overrides.put("Result", accepted ? 0 : 1);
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

  static String resolveStageContext(
      Connection conn, int characterId, Session clientSession) throws SQLException {
    if (isInCombatDungeon(clientSession)) {
      return clientSession.currentStage().trim();
    }
    if (characterId <= 0) {
      return "";
    }
    String selected = loadProgressionValue(conn, characterId, "role_combat_stage", "").trim();
    return isValidStageId(selected) ? selected : "";
  }

  static boolean hasSelectedCombatStage(Connection conn, int characterId) throws SQLException {
    if (characterId <= 0) {
      return false;
    }
    return isValidStageId(loadProgressionValue(conn, characterId, "role_combat_stage", "").trim());
  }

  static void handleRoleCombatCancel(
      P12WaveStateDao dao,
      int characterId,
      Session clientSession,
      Packet packet,
      Map<String, Object> overrides) {
    if (dao == null
        || characterId <= 0
        || unwrapBusinessPacket(clientSession, characterId, packet) == null) {
      overrides.put("Result", 1);
      return;
    }
    boolean cancelled = dao.runAtomic(true, conn -> {
      String selected = loadProgressionValue(conn, characterId, "role_combat_stage", "");
      if (selected == null || selected.isBlank()) {
        return false;
      }
      long now = System.currentTimeMillis();
      upsertProgressionState(conn, characterId, "role_combat_stage", "", 0, now);
      upsertProgressionState(conn, characterId, "role_change_ready", "false", 0, now);
      return true;
    });
    overrides.put("Result", cancelled ? 0 : 1);
  }

  static void handleSelectChaosDifficulty(
      P12WaveStateDao dao, int characterId, Session clientSession, Packet packet) {
    Packet decoded = unwrapBusinessPacket(clientSession, characterId, packet);
    if (dao == null || characterId <= 0 || decoded == null || decoded.bodyLength() < 4) {
      return;
    }
    int difficulty = P12WireDecoders.readIntAt(decoded.body(), 0);
    if (difficulty < 1 || difficulty > MAX_CHAOS_DIFFICULTY) {
      return;
    }
    dao.runAtomic(true, conn -> {
      int maxUnlocked = loadProgressionLevel(
          conn, characterId, "chaos_tower_max_difficulty", MAX_CHAOS_DIFFICULTY);
      int clampedCap = Math.clamp(maxUnlocked <= 0 ? 1 : maxUnlocked, 1, MAX_CHAOS_DIFFICULTY);
      if (difficulty > clampedCap) {
        return null;
      }
      long now = System.currentTimeMillis();
      String label = Integer.toString(difficulty);
      putPreference(conn, characterId, "chaos_tower_difficulty", label, now);
      upsertProgressionState(conn, characterId, "chaos_tower_difficulty", label, difficulty, now);
      return null;
    });
  }

  static void handleRollDice(
      P12WaveStateDao dao, int characterId, Packet packet, Map<String, Object> overrides) {
    if (dao == null || characterId <= 0) {
      overrides.put("Result", 1);
      overrides.put("RandomNumber", 0);
      return;
    }
    byte[] body = packet == null || packet.body() == null ? new byte[0] : packet.body();
    int roundId = body.length >= 4 ? P12WireDecoders.readIntAt(body, 0) : 0;
    if (roundId <= 0) {
      overrides.put("Result", 1);
      overrides.put("RandomNumber", 0);
      return;
    }
    int candidate = 1 + DICE_RNG.nextInt(100);
    long now = System.currentTimeMillis();
    DiceOutcome outcome = dao.runAtomic(true, conn -> {
      ensureSchema(conn);
      return recordRoundDiceAtomic(conn, characterId, roundId, candidate, now);
    });
    overrides.put("Result", outcome.accepted() ? 0 : 1);
    overrides.put("RandomNumber", outcome.rollValue());
    if (outcome.accepted()) {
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
    if (dao == null || characterId <= 0) {
      overrides.put("Value", 0L);
      return;
    }
    Packet decoded = unwrapBusinessPacket(clientSession, characterId, packet);
    if (decoded == null
        || !allowRateLimited(
            characterId,
            P12CombatStageService.OP_CHANGE_VILLAGE_DPS,
            MAX_DPS_PER_WINDOW,
            RATE_LIMIT_WINDOW_MS)) {
      overrides.put("Value", peakCache.getOrDefault(characterId, 0L));
      return;
    }
    long existingPeak = loadPersistedVillageDps(dao, characterId, peakCache);
    if (decoded.bodyLength() < 8 || !canUpdateVillageDps(clientSession)) {
      overrides.put("Value", existingPeak);
      return;
    }
    long reported = new PacketReader(decoded.body()).u64();
    if (reported < 0L || reported > MAX_VALID_VILLAGE_DPS) {
      overrides.put("Value", existingPeak);
      return;
    }
    long committedPeak = dao.runAtomic(true, conn -> upsertVillageDpsPeakAtomic(conn, characterId, reported));
    peakCache.merge(characterId, committedPeak, Math::max);
    overrides.put("Value", reported);
  }

  private static long upsertVillageDpsPeakAtomic(Connection conn, int characterId, long reported)
      throws SQLException {
    long now = System.currentTimeMillis();
    String upsertSql =
        "INSERT INTO p12_progression_state "
            + "(character_id, state_key, state_value, level_value, updated_at) "
            + "VALUES (?, 'village_dps_peak', ?, ?, ?) "
            + "ON CONFLICT(character_id, state_key) DO UPDATE SET "
            + "state_value = CAST(MAX(CAST(state_value AS INTEGER), CAST(excluded.state_value AS INTEGER)) AS TEXT), "
            + "level_value = MAX(level_value, excluded.level_value), "
            + "updated_at = excluded.updated_at "
            + "RETURNING state_value";
    try (PreparedStatement ps = conn.prepareStatement(upsertSql)) {
      ps.setInt(1, characterId);
      ps.setString(2, Long.toString(reported));
      ps.setInt(3, (int) Math.min(Integer.MAX_VALUE, reported));
      ps.setLong(4, now);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? parseNonNegativeLong(rs.getString(1)) : reported;
      }
    }
  }

  static int loadProgressionLevel(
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

  static String loadProgressionValue(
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

  static void upsertProgressionState(
      Connection conn, int characterId, String stateKey, String stateValue, int levelValue, long now)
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
      ps.setLong(5, now);
      ps.executeUpdate();
    }
  }

  static int incrementProgressionLevel(
      Connection conn, int characterId, String stateKey, String stateValue, int delta, long now)
      throws SQLException {
    String sql =
        "INSERT INTO p12_progression_state "
            + "(character_id, state_key, state_value, level_value, updated_at) "
            + "VALUES (?, ?, ?, ?, ?) "
            + "ON CONFLICT(character_id, state_key) DO UPDATE SET "
            + "state_value = excluded.state_value, "
            + "level_value = level_value + excluded.level_value, "
            + "updated_at = excluded.updated_at RETURNING level_value";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setString(2, stateKey);
      ps.setString(3, stateValue == null ? "" : stateValue);
      ps.setInt(4, delta);
      ps.setLong(5, now);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : delta;
      }
    }
  }

  static void putPreference(
      Connection conn, int characterId, String prefKey, String prefValue, long now)
      throws SQLException {
    String sql =
        "INSERT INTO p12_player_preferences (character_id, pref_key, pref_value, updated_at) "
            + "VALUES (?, ?, ?, ?) "
            + "ON CONFLICT(character_id, pref_key) DO UPDATE SET "
            + "pref_value = excluded.pref_value, updated_at = excluded.updated_at";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setString(2, prefKey);
      ps.setString(3, prefValue);
      ps.setLong(4, now);
      ps.executeUpdate();
    }
  }

  public static long loadPersistedVillageDps(
      P12WaveStateDao dao, int characterId, ConcurrentHashMap<Integer, Long> peakCache) {
    if (characterId <= 0) {
      return 0L;
    }
    long persisted = 0L;
    if (dao != null) {
      String raw = dao.loadProgressionValue(characterId, "village_dps_peak", "0");
      persisted = parseNonNegativeLong(raw);
    }
    if (persisted > 0L) {
      peakCache.merge(characterId, persisted, Math::max);
    }
    return persisted;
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

  private static WatchableRoom findActiveRoom(Connection conn, long roomNumber) throws SQLException {
    if (!hasWatchableTable(conn)) {
      return null;
    }
    String classesCol = hasWatchableClassesColumn(conn) ? "classes_csv" : "''";
    String sql =
        "SELECT room_number, host_character_id, stage_hash, sector_id, difficulty, "
            + "route_index, is_pvp, " + classesCol
            + " FROM g12_watchable_stage_room WHERE room_number = ? AND state = 'ACTIVE' LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, roomNumber);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        return new WatchableRoom(
            rs.getLong(1), rs.getInt(2), rs.getInt(3), rs.getString(4),
            rs.getInt(5), rs.getInt(6), rs.getInt(7) != 0, parseClassesCsv(rs.getString(8)));
      }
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
    String sql =
        "SELECT 1 FROM sqlite_master WHERE type='table' AND name='g12_watchable_stage_room' LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql); ResultSet rs = ps.executeQuery()) {
      return rs.next();
    }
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
    String lower = stage.trim().toLowerCase(Locale.ROOT);
    if (lower.contains("stage") || lower.contains("dungeon")) {
      return false;
    }
    return lower.contains("village") || lower.contains("town") || lower.contains("lobby");
  }

  private static boolean isInCombatDungeon(Session session) {
    if (session == null) {
      return false;
    }
    String stage = session.currentStage();
    if (stage == null || stage.isBlank()) {
      return false;
    }
    return !isTownStageName(stage);
  }

  static boolean isValidStageId(String stageId) {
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
}
