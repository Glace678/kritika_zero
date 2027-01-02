// 【模块职责】拥有观战房间的登记、过期、查询和加入；保留旧版没有职业列的数据库。
// 【上下游】StageLobbyStateStore 接受原公开请求，StageWatchRoster 保存当次会话成员。
// 【线程模型】SQLite 事务确认成功后再改变内存成员，过期处理使用实际提交更新的房间编号。
// 【修改提示】房间不存在、无职业列、真正 SQL 失败是三种结果；不能都当成空房间。
package org.jfzr.feature;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.StageLobbyStateStore.WatchableRoom;
import org.jfzr.protocol.P12BinaryWireCodec.ContainerPayload;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.session.Session;
import org.jfzr.world.zenithboss.WorldBossQueries;
import static org.jfzr.feature.StageLobbyStateStore.WATCHABLE_ROOM_TTL_MS;
import static org.jfzr.feature.StageLobbyStateStore.buildWatchLoadEndPacket;
import static org.jfzr.feature.StageLobbyStateStore.ensureSchema;
import static org.jfzr.feature.StageLobbyStateStore.hasTableColumn;
import static org.jfzr.feature.StageLobbyStateStore.isHostUnavailableForWatch;
import static org.jfzr.feature.StageLobbyStateStore.isInCombatDungeon;
import static org.jfzr.feature.StageLobbyStateStore.isOnlineSession;
import static org.jfzr.feature.StageLobbyStateStore.parseNonNegativeLong;
import static org.jfzr.feature.StageLobbyStateStore.tableExists;

final class StageWatchRooms {
  static final StageWatchRoster spectators = new StageWatchRoster();
  private StageWatchRooms() {}

  static void register(
      P12WaveStateDao dao, long roomNumber, int hostCharacterId, int stageHash,
      String sectorId, int difficulty, int routeIndex, boolean pvp) {
    List<Integer> hostClasses = resolveHostClasses(dao, hostCharacterId);
    register(
        dao, roomNumber, hostCharacterId, stageHash, sectorId, difficulty, routeIndex, pvp, hostClasses);
  }

  static void register(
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
    long now = StageLobbyStateStore.now();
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

  static List<Session> close(P12WaveStateDao dao, long roomNumber) {
    if (dao == null || roomNumber <= 0L) {
      return List.of();
    }
    long now = StageLobbyStateStore.now();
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
    return spectators.close(roomNumber);
  }

  static void watch(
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
    long now = StageLobbyStateStore.now();
    purgeExpired(dao, now);
    WatchableRoom room = findActiveRoom(dao, roomNumber, now);
    if (room == null || room.hostCharacterId() == characterId) {
      rejectWatchStage(overrides);
      return;
    }
    if (isHostUnavailableForWatch(room.hostCharacterId(), clientSession)) {
      close(dao, room.roomNumber());
      rejectWatchStage(overrides);
      return;
    }
    dao.upsertProgressionState(
        characterId, "watching_room_number", Long.toString(room.roomNumber()),
        (int) Math.min(Integer.MAX_VALUE, room.roomNumber()));
    spectators.join(room.roomNumber(), characterId, clientSession);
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

  static int purgeExpired(P12WaveStateDao dao, long nowMs) {
    if (dao == null || dao.database() == null) {
      return 0;
    }
    long cutoff = nowMs - WATCHABLE_ROOM_TTL_MS;
    if (!hasExpired(dao, cutoff)) {
      return 0;
    }
    // RETURNING names only rooms the committed update actually closed, not a stale earlier scan.
    List<Long> closed = dao.runAtomic(true, conn -> {
      List<Long> rooms = new ArrayList<>();
      String sql = "UPDATE g12_watchable_stage_room SET state='CLOSED', updated_at=? "
          + "WHERE state='ACTIVE' AND updated_at<=? RETURNING room_number";
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setLong(1, nowMs);
        ps.setLong(2, cutoff);
        try (ResultSet rs = ps.executeQuery()) {
          while (rs.next()) {
            rooms.add(rs.getLong(1));
          }
        }
      }
      return rooms;
    });
    closed.forEach(spectators::close);
    return closed.size();
  }

  private static boolean hasExpired(P12WaveStateDao dao, long cutoff) {
    try (Connection conn = dao.database().open()) {
      if (!hasWatchableTable(conn)) {
        return false;
      }
      String sql = "SELECT 1 FROM g12_watchable_stage_room WHERE state='ACTIVE' AND updated_at<=? LIMIT 1";
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setLong(1, cutoff);
        try (ResultSet rs = ps.executeQuery()) {
          return rs.next();
        }
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to query expired watchable rooms", failure);
    }
  }

  private static WatchableRoom findActiveRoom(P12WaveStateDao dao, long roomNumber, long nowMs) {
    try (Connection conn = dao.database().open()) {
      WatchLayout layout = layoutForRead(conn);
      if (layout == WatchLayout.MISSING) {
        return null;
      }
      String classesCol = layout == WatchLayout.CLASSES ? "classes_csv" : "''";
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

  private enum WatchLayout { MISSING, LEGACY, CLASSES }

  private static WatchLayout layoutForRead(Connection conn) throws SQLException {
    String sql = "SELECT EXISTS(SELECT 1 FROM pragma_table_info('g12_watchable_stage_room') "
        + "WHERE name='classes_csv' COLLATE NOCASE) FROM sqlite_master "
        + "WHERE type='table' AND name='g12_watchable_stage_room'";
    try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(sql)) {
      if (!rs.next()) {
        return WatchLayout.MISSING;
      }
      return rs.getBoolean(1) ? WatchLayout.CLASSES : WatchLayout.LEGACY;
    }
  }

  static boolean hasWatchableClassesColumn(Connection conn) throws SQLException {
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

  private static void rejectWatchStage(Map<String, Object> overrides) {
    overrides.put("StageHash", 0);
    overrides.put("SectorId", "");
    overrides.put("Difficulty", 0);
    overrides.put("SelectedRouteIndex", 0);
    overrides.put("IsPvp", false);
    overrides.put("RoomNumber", 0L);
    overrides.put("zenith.suppressUnresolvedReply", true);
  }

}
