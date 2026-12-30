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
import java.util.NavigableSet;
import java.util.concurrent.ConcurrentHashMap;
import org.jfzr.combat.ChaosTowerPlanFiles;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.protocol.P12BinaryWireCodec.ContainerPayload;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class StageLobbyStateStore {
  private static final Logger log = LoggerFactory.getLogger(StageLobbyStateStore.class);
  public static final int MAX_CHAOS_DIFFICULTY = 10;
  public static final long MAX_VALID_VILLAGE_DPS = 10_000_000_000L;
  public static final long MAX_ONLINE_VILLAGE_DPS_DELTA = 100_000_000L;
  public static final String KEY_VILLAGE_DPS_PEAK = "village_dps_peak";
  public static final String KEY_VILLAGE_DPS_SESSION = "village_dps_session";
  private static final SecureRandom DICE_RNG = new SecureRandom();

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

  static void handleWatchStage(
      P12WaveStateDao dao, int characterId, Packet packet, Map<String, Object> overrides) {
    byte[] body = packet == null || packet.body() == null ? new byte[0] : packet.body();
    long roomNumber = body.length >= 4 ? Integer.toUnsignedLong(P12WireDecoders.readIntAt(body, 0)) : 0L;
    if (dao == null || characterId <= 0 || roomNumber <= 0L) {
      rejectWatchStage(overrides);
      return;
    }
    WatchableRoom room = findActiveRoom(dao, roomNumber);
    if (room == null || room.hostCharacterId() == characterId) {
      rejectWatchStage(overrides);
      return;
    }
    dao.upsertProgressionState(
        characterId, "watching_room_number", Long.toString(room.roomNumber()), (int) Math.min(Integer.MAX_VALUE, room.roomNumber()));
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
      P12WaveStateDao dao, int characterId, Packet packet, Map<String, Object> overrides) {
    byte[] body = packet == null || packet.body() == null ? new byte[0] : packet.body();
    String stageId = P12WireDecoders.tryReadWideStringAt(body, 0).trim();
    int diffOffset = P12WireDecoders.nextWideStringOffset(body, 0);
    int difficulty =
        diffOffset > 0 && diffOffset + 4 <= body.length ? P12WireDecoders.readIntAt(body, diffOffset) : 1;
    if (dao == null || characterId <= 0 || !isValidStageId(stageId) || !isValidStageDifficulty(difficulty)) {
      rejectRoleCombatSelect(overrides);
      return;
    }
    boolean readyLocked = dao.loadProgressionLevel(characterId, "role_change_ready", 0) != 0;
    if (readyLocked) {
      rejectRoleCombatSelect(overrides);
      return;
    }
    dao.upsertProgressionState(characterId, "role_combat_stage", stageId, difficulty);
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
      P12WaveStateDao dao, int characterId, Session clientSession, Map<String, Object> overrides) {
    String stageContext = resolveStageContext(dao, characterId, clientSession);
    if (dao == null || characterId <= 0 || stageContext.isEmpty()) {
      overrides.put("Result", 1);
      return;
    }
    if (dao.loadProgressionLevel(characterId, "role_change_ready", 0) != 0) {
      overrides.put("Result", 1);
      return;
    }
    dao.incrementProgressionLevel(characterId, "stage_rechallenges", stageContext, 1);
    overrides.put("Result", 0);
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
    if (dao == null || characterId <= 0) {
      overrides.put("Result", 1);
      return;
    }
    String selected = dao.loadProgressionValue(characterId, "role_combat_stage", "");
    if (selected == null || selected.isBlank()) {
      overrides.put("Result", 1);
      return;
    }
    dao.upsertProgressionState(characterId, "role_combat_stage", "", 0);
    dao.upsertProgressionState(characterId, "role_change_ready", "false", 0);
    overrides.put("Result", 0);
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
    if (reported < 0L || reported > MAX_VALID_VILLAGE_DPS) {
      overrides.put("Value", existingPeak);
      return;
    }
    if (reported == 0L) {
      resetVillageDpsSession(dao, characterId);
      overrides.put("Value", 0L);
      return;
    }
    if (isOnlineSession(clientSession)) {
      long existingSession = loadCurrentVillageDps(dao, characterId);
      if (reported - existingSession > MAX_ONLINE_VILLAGE_DPS_DELTA) {
        overrides.put("Value", existingPeak);
        return;
      }
    }
    persistVillageDpsKey(dao, characterId, KEY_VILLAGE_DPS_SESSION, reported);
    long newPeak = Math.max(existingPeak, reported);
    if (peakCache != null) {
      peakCache.put(characterId, newPeak);
    }
    persistVillageDpsKey(dao, characterId, KEY_VILLAGE_DPS_PEAK, newPeak);
    overrides.put("Value", reported);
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

  private static WatchableRoom findActiveRoom(P12WaveStateDao dao, long roomNumber) {
    try (Connection conn = dao.database().open()) {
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
}
