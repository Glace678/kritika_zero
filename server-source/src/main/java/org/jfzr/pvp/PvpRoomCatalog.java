// 读取大厅房间、频道和在线邀请名单；不创建房间或玩家数据。
package org.jfzr.pvp;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.pvp.PvpMatchViews.ChannelView;
import org.jfzr.pvp.PvpMatchViews.InviteCandidate;
import org.jfzr.pvp.PvpMatchViews.RoomListEntry;
import org.jfzr.pvp.PvpMatchViews.RoomMemberView;
import org.jfzr.pvp.PvpMatchViews.RoomSnapshot;
import org.jfzr.session.Session;

final class PvpRoomCatalog {
  private PvpRoomCatalog() {}

  private static final int DEFAULT_CHANNEL_MAX_PLAYERS = 200;

  static RoomSnapshot loadRoomSnapshot(Connection conn, int roomSerial) throws SQLException {
    String sql = "SELECT room_serial, room_name, host_id, mode, battle_type, map_id, real_map_id, "
        + "max_players, fight_end_score, is_ranked, is_playing, red_score, blue_score, state, "
        + "is_secret, closed_slots_mask, channel_id, rank_limit_low, rank_limit_high "
        + "FROM pvp_room WHERE room_serial=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, roomSerial);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        List<RoomMemberView> members = loadRoomMembers(conn, roomSerial);
        return new RoomSnapshot(
            rs.getInt(1), rs.getString(2), rs.getInt(3), rs.getString(4), rs.getString(5),
            rs.getString(6), rs.getString(7), rs.getInt(8), rs.getInt(9),
            rs.getInt(10) != 0, rs.getInt(11) != 0, rs.getInt(12), rs.getInt(13), rs.getString(14),
            rs.getInt(15) != 0, rs.getInt(16), rs.getString(17), rs.getInt(18), rs.getInt(19),
            members);
      }
    }
  }

  private static List<RoomMemberView> loadRoomMembers(Connection conn, int roomSerial)
      throws SQLException {
    String sql = "SELECT character_id, player_name, team, slot_index, list_type, is_ready, "
        + "score, kills, deaths FROM pvp_room_member WHERE room_serial=? "
        + "ORDER BY list_type ASC, slot_index ASC, character_id ASC";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, roomSerial);
      return OrderedResults.read(ps, (rs, pos) -> new RoomMemberView(
          rs.getInt(1), rs.getString(2), rs.getInt(3), rs.getInt(4), rs.getInt(5),
          rs.getInt(6) != 0, rs.getInt(7), rs.getInt(8), rs.getInt(9)));
    }
  }

  static List<RoomListEntry> listRooms(
      P12WaveStateDao dao, int page, int pageSize, boolean waitingOnly, String battleTypeFilter) {
    if (dao == null) {
      return List.of();
    }
    int safePage = Math.max(0, page);
    int safeSize = Math.max(1, Math.min(50, pageSize));
    String filter = battleTypeFilter == null ? "" : battleTypeFilter.trim();
    try (Connection conn = dao.database().open()) {
      if (!PvpMatchService.hasTable(conn, "pvp_room")
          || !PvpMatchService.hasTable(conn, "pvp_room_member")) {
        return List.of();
      }
      Set<String> cols = PvpSchemaStore.existingColumns(conn, "pvp_room");
      String secretExpr = cols.contains("is_secret") ? "r.is_secret" : "0";
      String maskExpr = cols.contains("closed_slots_mask") ? "r.closed_slots_mask" : "0";
      String stateClause = waitingOnly ? "r.state='WAITING'" : "r.state IN ('WAITING','PLAYING')";
      String typeClause = filter.isEmpty() ? "" : " AND r.battle_type=?";
      String sql = "SELECT r.room_serial, r.room_name, " + secretExpr + ", r.is_playing, "
          + "r.battle_type, r.map_id, r.fight_end_score, r.max_players, r.is_ranked, "
          + maskExpr + ", (SELECT COUNT(*) FROM pvp_room_member m WHERE m.room_serial=r.room_serial) "
          + "FROM pvp_room r WHERE " + stateClause + typeClause
          + " ORDER BY r.room_serial DESC LIMIT ? OFFSET ?";
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        int idx = 1;
        if (!filter.isEmpty()) {
          ps.setString(idx++, filter);
        }
        ps.setInt(idx++, safeSize);
        ps.setInt(idx, safePage * safeSize);
        return OrderedResults.read(ps, (rs, pos) -> {
          int maxPlayers = rs.getInt(8);
          int closedMask = rs.getInt(10);
          int closed = Integer.bitCount(closedMask & ((1 << Math.min(30, maxPlayers)) - 1));
          int joinCount = rs.getInt(11);
          int totalOpen = Math.max(joinCount, maxPlayers - closed);
          return new RoomListEntry(rs.getInt(1), rs.getString(2), rs.getInt(3) != 0,
              rs.getInt(4) != 0, rs.getString(5), rs.getString(6), rs.getInt(7),
              joinCount, totalOpen, maxPlayers, rs.getInt(9) != 0);
        });
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to list PvP rooms", failure);
    }
  }

  static String playerChannel(P12WaveStateDao dao, int characterId) {
    if (dao == null || characterId <= 0) {
      return "PVP_CH_1";
    }
    try (Connection conn = dao.database().open()) {
      return PvpMatchmakingStore.readPlayerChannelId(conn, characterId);
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to read PvP player channel", failure);
    }
  }

  static List<ChannelView> listChannels(P12WaveStateDao dao) {
    if (dao == null) {
      return List.of(new ChannelView("PVP_CH_1", 1, 0, 0, DEFAULT_CHANNEL_MAX_PLAYERS));
    }
    try (Connection conn = dao.database().open()) {
      boolean hasRooms = PvpMatchService.hasTable(conn, "pvp_room")
          && PvpMatchService.hasTable(conn, "pvp_room_member");
      boolean hasChannels = PvpMatchService.hasTable(conn, "pvp_player_channel");
      if (!hasRooms && !hasChannels) {
        return List.of(new ChannelView("PVP_CH_1", 1, 0, 0, DEFAULT_CHANNEL_MAX_PLAYERS));
      }
      var channelNumbers = new java.util.LinkedHashMap<String, Integer>();
      var channelPlayers = new java.util.LinkedHashMap<String, Set<Integer>>();
      var channelRooms = new java.util.LinkedHashMap<String, Integer>();
      if (hasChannels) {
        collectChannelPlayers(conn, channelNumbers, channelPlayers);
      }
      if (hasRooms) {
        collectRoomChannels(conn, channelNumbers, channelPlayers, channelRooms);
      }
      if (channelNumbers.isEmpty()) {
        return List.of(new ChannelView("PVP_CH_1", 1, 0, 0, DEFAULT_CHANNEL_MAX_PLAYERS));
      }
      List<ChannelView> result = new ArrayList<>(channelNumbers.size());
      for (Map.Entry<String, Integer> entry : channelNumbers.entrySet()) {
        String chId = entry.getKey();
        int players = channelPlayers.getOrDefault(chId, Set.of()).size();
        int rooms = channelRooms.getOrDefault(chId, 0);
        result.add(new ChannelView(chId, entry.getValue(), players, rooms, DEFAULT_CHANNEL_MAX_PLAYERS));
      }
      result.sort((a, b) -> {
        int cmp = Integer.compare(a.channelNumber(), b.channelNumber());
        return cmp != 0 ? cmp : a.channelId().compareTo(b.channelId());
      });
      return List.copyOf(result);
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to list PvP channels", failure);
    }
  }

  private static void collectChannelPlayers(
      Connection conn, Map<String, Integer> channelNumbers, Map<String, Set<Integer>> channelPlayers)
      throws SQLException {
    String sql = "SELECT channel_id, channel_number, character_id FROM pvp_player_channel";
    try (PreparedStatement ps = conn.prepareStatement(sql); ResultSet rs = ps.executeQuery()) {
      while (rs.next()) {
        String chId = rs.getString(1);
        String safeId = chId == null || chId.isBlank() ? "PVP_CH_1" : chId;
        int chNum = Math.max(1, rs.getInt(2));
        channelNumbers.putIfAbsent(safeId, chNum);
        channelPlayers.computeIfAbsent(safeId, k -> new HashSet<>()).add(rs.getInt(3));
      }
    }
  }

  private static void collectRoomChannels(
      Connection conn, Map<String, Integer> channelNumbers,
      Map<String, Set<Integer>> channelPlayers, Map<String, Integer> channelRooms)
      throws SQLException {
    Set<String> cols = PvpSchemaStore.existingColumns(conn, "pvp_room");
    String channelExpr = cols.contains("channel_id") ? "r.channel_id" : "'PVP_CH_1'";
    String sql = "SELECT " + channelExpr + " AS ch_id, r.room_serial, m.character_id "
        + "FROM pvp_room r LEFT JOIN pvp_room_member m ON m.room_serial=r.room_serial "
        + "WHERE r.state IN ('WAITING','PLAYING')";
    var seenRooms = new java.util.LinkedHashMap<String, Set<Integer>>();
    try (PreparedStatement ps = conn.prepareStatement(sql); ResultSet rs = ps.executeQuery()) {
      while (rs.next()) {
        String chId = rs.getString(1);
        String safeId = chId == null || chId.isBlank() ? "PVP_CH_1" : chId;
        channelNumbers.putIfAbsent(safeId, parseChannelNumberFromId(safeId));
        seenRooms.computeIfAbsent(safeId, k -> new HashSet<>()).add(rs.getInt(2));
        int charId = rs.getInt(3);
        if (!rs.wasNull() && charId > 0) {
          channelPlayers.computeIfAbsent(safeId, k -> new HashSet<>()).add(charId);
        }
      }
    }
    for (Map.Entry<String, Set<Integer>> e : seenRooms.entrySet()) {
      channelRooms.put(e.getKey(), e.getValue().size());
    }
  }

  private static int parseChannelNumberFromId(String channelId) {
    int end = channelId.length();
    int start = end;
    while (start > 0 && Character.isDigit(channelId.charAt(start - 1))) {
      start--;
    }
    if (start == end) {
      return 1;
    }
    try {
      int parsed = Integer.parseInt(channelId.substring(start, end));
      return parsed > 0 ? parsed : 1;
    } catch (NumberFormatException ignored) {
      return 1;
    }
  }

  static List<InviteCandidate> listInvitablePlayers(
      P12WaveStateDao dao, int requesterId, Collection<Session> onlineSessions) {
    if (dao == null || onlineSessions == null || onlineSessions.isEmpty()) {
      return List.of();
    }
    try (Connection conn = dao.database().open()) {
      Set<Integer> busyChars = loadBusyRoomCharacters(conn);
      Map<Integer, String> players = eligibleAccounts(requesterId, onlineSessions, busyChars);
      Map<Integer, Integer> ratings = readInviteRatings(conn, List.copyOf(players.keySet()));
      List<InviteCandidate> candidates = new ArrayList<>(players.size());
      players.forEach((id, name) -> {
        int rating = ratings.getOrDefault(id, 0);
        int grade = rating > 0 ? PvpMatchService.gradeForRating(rating) : 0;
        candidates.add(new InviteCandidate(id, name, rating, grade));
      });
      return List.copyOf(candidates);
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to list invitable PvP players", failure);
    }
  }

  private static Set<Integer> loadBusyRoomCharacters(Connection conn) throws SQLException {
    Set<Integer> busy = new HashSet<>();
    if (!PvpMatchService.hasTable(conn, "pvp_room")
        || !PvpMatchService.hasTable(conn, "pvp_room_member")) {
      return busy;
    }
    String sql = "SELECT DISTINCT m.character_id FROM pvp_room_member m "
        + "JOIN pvp_room r ON r.room_serial=m.room_serial WHERE r.state<>'SETTLED'";
    try (PreparedStatement ps = conn.prepareStatement(sql); ResultSet rs = ps.executeQuery()) {
      while (rs.next()) {
        busy.add(rs.getInt(1));
      }
    }
    return busy;
  }

  private static Map<Integer, String> eligibleAccounts(
      int requesterId, Collection<Session> sessions, Set<Integer> busy) {
    Map<Integer, String> players = new LinkedHashMap<>();
    for (Session session : sessions) {
      if (session == null || session.isRevoked()) {
        continue;
      }
      int id = session.characterId();
      String name = session.account();
      if (id > 0 && id != requesterId && name != null && !name.isBlank() && !busy.contains(id)) {
        players.putIfAbsent(id, name);
      }
    }
    return players;
  }

  private static Map<Integer, Integer> readInviteRatings(Connection conn, List<Integer> players)
      throws SQLException {
    if (players.isEmpty() || !PvpMatchService.hasTable(conn, "pvp_player_rating")) {
      return Map.of();
    }
    int season = PvpSeasonStore.readActiveSeasonIdReadOnly(conn);
    Map<Integer, Integer> ratings = new HashMap<>();
    // Bound placeholders below the oldest supported SQLite variable limit; never scan offline players.
    final int page = 256;
    for (int start = 0; start < players.size(); start += page) {
      List<Integer> batch = players.subList(start, Math.min(start + page, players.size()));
      String slots = String.join(",", Collections.nCopies(batch.size(), "?"));
      String sql = "SELECT character_id,rating FROM pvp_player_rating "
          + "WHERE season_id=? AND character_id IN (" + slots + ")";
      try (PreparedStatement query = conn.prepareStatement(sql)) {
        query.setInt(1, season);
        for (int i = 0; i < batch.size(); i++) {
          query.setInt(i + 2, batch.get(i));
        }
        try (ResultSet rows = query.executeQuery()) {
          while (rows.next()) {
            ratings.put(rows.getInt(1), Math.max(0, rows.getInt(2)));
          }
        }
      }
    }
    return ratings;
  }
}
