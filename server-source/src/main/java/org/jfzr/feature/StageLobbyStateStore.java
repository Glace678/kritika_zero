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
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.protocol.P12BinaryWireCodec.ContainerPayload;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.StageCombatState;
import org.jfzr.session.Session;

public final class StageLobbyStateStore {
  public static final int MAX_CHAOS_DIFFICULTY = 10;
  public static final long MAX_VALID_VILLAGE_DPS = 10_000_000_000L;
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

  public record IntrusionRunRecord(
      int characterId, String runKey, String stageId, String npcId, String dropId, long triggeredAt) {}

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
      String npcId, String sourceTable, String baseNpcId, String rank, int level) {}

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
    int targetSerial = resolveTransformTargetSerial(clientSession, npcId, staticLookup.catalogPresent(), liveSession);
    if (targetSerial < 0) {
      rejectTransformMonster(overrides);
      return;
    }
    applyTransformMonster(dao, characterId, clientSession, targetSerial, npcId, staticLookup.profile(), movePos);
    overrides.put("IsValiationPass", true);
    overrides.put("IsMovePosition", movePos);
    overrides.put("NpcId", npcId);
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

  static boolean recordRunIntrusion(
      P12WaveStateDao dao, int characterId, String runKey, String stageId, String npcId, String dropId) {
    long now = System.currentTimeMillis();
    return Boolean.TRUE.equals(
        dao.runAtomic(
            true,
            conn -> {
              ensureSchema(conn);
              String sql =
                  "INSERT OR IGNORE INTO g12_stage_intrusion_run "
                      + "(character_id, run_key, stage_id, npc_id, drop_id, triggered_at) "
                      + "VALUES (?, ?, ?, ?, ?, ?)";
              try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setInt(1, characterId);
                ps.setString(2, runKey);
                ps.setString(3, stageId);
                ps.setString(4, npcId);
                ps.setString(5, dropId == null ? "" : dropId);
                ps.setLong(6, now);
                return ps.executeUpdate() == 1;
              }
            }));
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
    if (difficulty < 1 || difficulty > MAX_CHAOS_DIFFICULTY) {
      return;
    }
    int maxUnlocked = dao.loadProgressionLevel(characterId, "chaos_tower_max_difficulty", MAX_CHAOS_DIFFICULTY);
    int clampedCap = Math.clamp(maxUnlocked <= 0 ? 1 : maxUnlocked, 1, MAX_CHAOS_DIFFICULTY);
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
    long newPeak = Math.max(existingPeak, reported);
    peakCache.put(characterId, newPeak);
    dao.upsertProgressionState(
        characterId,
        "village_dps_peak",
        Long.toString(newPeak),
        (int) Math.min(Integer.MAX_VALUE, newPeak));
    overrides.put("Value", reported);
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
    String sql =
        "SELECT " + idCol + ", " + baseExpr + ", " + rankExpr + ", " + levelExpr
            + " FROM " + table + " WHERE " + idCol + " = ? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, npcId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        return new NpcTransformProfile(
            rs.getString(1), table, rs.getString(2), rs.getString(3), rs.getInt(4));
      }
    }
  }

  private static int resolveTransformTargetSerial(
      Session clientSession, String npcId, boolean catalogPresent, boolean liveSession) {
    List<Integer> alive = collectAliveCombatSerials(clientSession);
    if (!alive.isEmpty()) {
      for (int serial : alive) {
        if (npcId.equals(clientSession.questNpcId(serial))) {
          return serial;
        }
      }
      return alive.get(0);
    }
    boolean roomHasTrackedMonsters = hasTrackedCombatMonsters(clientSession);
    if (liveSession || catalogPresent || roomHasTrackedMonsters) {
      return -1;
    }
    return 0;
  }

  private static void applyTransformMonster(
      P12WaveStateDao dao,
      int characterId,
      Session clientSession,
      int targetSerial,
      String npcId,
      NpcTransformProfile profile,
      boolean movePos) {
    if (targetSerial > 0) {
      clientSession.questNpc(targetSerial, npcId);
    }
    String stageId = clientSession.currentStage().trim();
    String runKey = resolveStageRunKey(clientSession);
    String sourceTable = profile == null ? "" : profile.sourceTable();
    String baseNpcId = profile == null ? "" : profile.baseNpcId();
    String npcRank = profile == null ? "" : profile.rank();
    int npcLevel = profile == null ? 0 : profile.level();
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

  static String resolveStageRunKey(Session session) {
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
    String lower = stage.trim().toLowerCase(Locale.ROOT);
    if (lower.contains("stage") || lower.contains("dungeon")) {
      return false;
    }
    return lower.contains("village") || lower.contains("town") || lower.contains("lobby");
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
