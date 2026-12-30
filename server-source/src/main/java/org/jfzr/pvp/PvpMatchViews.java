// 【模块职责】从竞技数据库读取排行榜、本人积分和对局历史，不创建玩家记录。
// 【上游入口与下游输出】大厅和服务查询共用实际评分；个人积分独立于榜单页长。
// 【线程模型与不变量】读取不加写锁；榜单页数与个人摘要来自同一 SQLite 语句。
// 【安全修改指南】榜单展示顺序与既有积分规则保持不变，未参与玩家的积分及段位为零。
package org.jfzr.pvp;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.P12BinaryWireCodec.ContainerPayload;
import org.jfzr.protocol.P12BinaryWireCodec.FieldSpec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.pvp.PvpMatchService.MatchHistoryRow;
import org.jfzr.pvp.PvpMatchService.PvpRankRow;
import org.jfzr.session.Session;

final class PvpMatchViews {
  private static final int PACKET_PAGE_SIZE = 100;
  private static final int DEFAULT_CHANNEL_MAX_PLAYERS = 200;
  static final int PLAYER_INFO_TYPE16 = OpcodeHash.hash16("Apple::Pvp::RoomPlayerInfo");
  static final int INVITE_PLAYER_TYPE16 = OpcodeHash.hash16("Apple::Pvp::InvitePlayerInfo");
  static final int ROOM_LIST_ENTRY_TYPE16 = OpcodeHash.hash16("Apple::Pvp::RoomListEntry");
  static final int CHANNEL_INFO_TYPE16 = OpcodeHash.hash16("Apple::Pvp::ChannelInfo");

  record Summary(int shown, int rating, int grade) {}

  record RoomMemberView(
      int characterId, String playerName, int team, int slotIndex, int listType,
      boolean ready, int score, int kills, int deaths) {}

  record RoomSnapshot(
      int roomSerial, String roomName, int hostId, String mode, String battleType,
      String mapId, String realMapId, int maxPlayers, int fightEndScore,
      boolean isRanked, boolean isPlaying, int redScore, int blueScore, String state,
      boolean isSecret, int closedSlotsMask, String channelId, int rankLimitLow, int rankLimitHigh,
      List<RoomMemberView> members) {
    int openCapacity() {
      int closed = Integer.bitCount(closedSlotsMask & ((1 << Math.min(30, maxPlayers)) - 1));
      return Math.max(0, maxPlayers - closed);
    }

    int participantCount() {
      int count = 0;
      for (RoomMemberView m : members) {
        if (m.listType() == 0) {
          count++;
        }
      }
      return count;
    }

    String hostName() {
      for (RoomMemberView m : members) {
        if (m.characterId() == hostId) {
          return m.playerName();
        }
      }
      return "";
    }
  }

  record RoomListEntry(
      int roomSerial, String roomName, boolean isSecret, boolean isPlaying,
      String battleType, String mapId, int fightEndScore, int joinPlayerCount,
      int totalPlayerCount, int maxPlayers, boolean isRanked) {}

  record ChannelView(
      String channelId, int channelNumber, int activePlayers, int activeRooms, int maxPlayers) {}

  record InviteCandidate(int characterId, String playerName, int rating, int grade) {}

  private PvpMatchViews() {}

  static Summary summary(P12WaveStateDao dao, int player) {
    String sql = "SELECT (SELECT count(*) FROM (SELECT 1 FROM pvp_player_rating LIMIT ?)), "
        + "(SELECT rating FROM pvp_player_rating WHERE character_id=?)";
    try (Connection conn = dao.database().open()) {
      if (!PvpMatchService.hasTable(conn, "pvp_player_rating")) {
        return new Summary(0, 0, 0);
      }
      try (PreparedStatement query = conn.prepareStatement(sql)) {
        query.setInt(1, PACKET_PAGE_SIZE);
        query.setInt(2, player);
        return readSummary(query);
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to read PvP lobby ranking", failure);
    }
  }

  private static Summary readSummary(PreparedStatement query) throws SQLException {
    try (ResultSet row = query.executeQuery()) {
      row.next();
      int rawRating = row.getInt(2);
      if (row.wasNull()) {
        return new Summary(row.getInt(1), 0, 0);
      }
      int rating = Math.max(0, rawRating);
      return new Summary(row.getInt(1), rating, PvpMatchService.gradeForRating(rating));
    }
  }

  static List<PvpRankRow> leaderboard(P12WaveStateDao dao, int limit) {
    if (dao == null || limit <= 0) {
      return List.of();
    }
    try (Connection conn = dao.database().open()) {
      if (!PvpMatchService.hasTable(conn, "pvp_player_rating")) {
        return List.of();
      }
      String sql = "SELECT character_id, player_name, rating, wins, losses, draws, streak, tier "
          + "FROM pvp_player_rating ORDER BY rating DESC, wins DESC, character_id ASC LIMIT ?";
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setInt(1, Math.min(200, limit));
        return OrderedResults.read(ps, (row, rank) -> {
          int rating = Math.max(0, row.getInt(3));
          return new PvpRankRow(rank, row.getInt(1), row.getString(2), rating,
              row.getInt(4), row.getInt(5), row.getInt(6), row.getInt(7),
              row.getString(8), PvpMatchService.gradeForRating(rating));
        });
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to load PvP leaderboard", failure);
    }
  }

  static List<MatchHistoryRow> history(P12WaveStateDao dao, int characterId, int limit) {
    if (dao == null || limit <= 0) {
      return List.of();
    }
    try (Connection conn = dao.database().open()) {
      if (!PvpMatchService.hasTable(conn, "pvp_match_history")) {
        return List.of();
      }
      String sql = "SELECT match_id,room_serial,season_id,mode,winner_id,loser_id,is_draw,"
          + "winner_rating_before,winner_rating_after,loser_rating_before,loser_rating_after,settled_at "
          + "FROM pvp_match_history WHERE winner_id=? OR loser_id=? ORDER BY match_id DESC LIMIT ?";
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setInt(1, characterId);
        ps.setInt(2, characterId);
        ps.setInt(3, Math.min(100, limit));
        return OrderedResults.read(ps, (row, ordinal) -> new MatchHistoryRow(
            row.getLong(1), row.getInt(2), row.getInt(3), row.getString(4),
            row.getInt(5), row.getInt(6), row.getInt(7) != 0, row.getInt(8), row.getInt(9),
            row.getInt(10), row.getInt(11), row.getLong(12)));
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to load PvP match history", failure);
    }
  }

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
      Set<String> cols = PvpMatchStore.existingColumns(conn, "pvp_room");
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

  static List<ChannelView> listChannels(P12WaveStateDao dao) {
    if (dao == null) {
      return List.of(new ChannelView("PVP_CH_1", 1, 0, 0, DEFAULT_CHANNEL_MAX_PLAYERS));
    }
    try (Connection conn = dao.database().open()) {
      if (!PvpMatchService.hasTable(conn, "pvp_room")
          || !PvpMatchService.hasTable(conn, "pvp_room_member")) {
        return List.of(new ChannelView("PVP_CH_1", 1, 0, 0, DEFAULT_CHANNEL_MAX_PLAYERS));
      }
      Set<String> cols = PvpMatchStore.existingColumns(conn, "pvp_room");
      String channelExpr = cols.contains("channel_id") ? "r.channel_id" : "'PVP_CH_1'";
      String sql = "SELECT " + channelExpr + " AS ch_id, COUNT(DISTINCT r.room_serial), "
          + "COUNT(m.character_id) FROM pvp_room r "
          + "LEFT JOIN pvp_room_member m ON m.room_serial=r.room_serial "
          + "WHERE r.state IN ('WAITING','PLAYING') GROUP BY ch_id ORDER BY ch_id ASC";
      List<ChannelView> result = new ArrayList<>();
      try (PreparedStatement ps = conn.prepareStatement(sql); ResultSet rs = ps.executeQuery()) {
        int ordinal = 1;
        while (rs.next()) {
          String chId = rs.getString(1);
          String safeId = chId == null || chId.isBlank() ? "PVP_CH_" + ordinal : chId;
          result.add(new ChannelView(safeId, ordinal++, rs.getInt(3), rs.getInt(2),
              DEFAULT_CHANNEL_MAX_PLAYERS));
        }
      }
      if (result.isEmpty()) {
        result.add(new ChannelView("PVP_CH_1", 1, 0, 0, DEFAULT_CHANNEL_MAX_PLAYERS));
      }
      return List.copyOf(result);
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to list PvP channels", failure);
    }
  }

  static List<InviteCandidate> listInvitablePlayers(
      P12WaveStateDao dao, int requesterId, Collection<Session> onlineSessions) {
    if (dao == null || onlineSessions == null || onlineSessions.isEmpty()) {
      return List.of();
    }
    try (Connection conn = dao.database().open()) {
      Set<Integer> busyChars = loadBusyRoomCharacters(conn);
      boolean hasRatings = PvpMatchService.hasTable(conn, "pvp_player_rating");
      List<InviteCandidate> candidates = new ArrayList<>();
      Set<Integer> seen = new HashSet<>();
      for (Session s : onlineSessions) {
        if (s == null || s.isRevoked()) {
          continue;
        }
        int cid = s.characterId();
        String account = s.account();
        if (cid <= 0 || cid == requesterId || account == null || account.isBlank()
            || busyChars.contains(cid) || !seen.add(cid)) {
          continue;
        }
        int rating = hasRatings ? readOptionalRating(conn, cid) : 0;
        int grade = rating > 0 ? PvpMatchService.gradeForRating(rating) : 0;
        candidates.add(new InviteCandidate(cid, account, rating, grade));
      }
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

  private static int readOptionalRating(Connection conn, int characterId) throws SQLException {
    String sql = "SELECT rating FROM pvp_player_rating WHERE character_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? Math.max(0, rs.getInt(1)) : 0;
      }
    }
  }

  static void populateRoomInfo(RoomSnapshot room, Map<String, Object> overrides) {
    if (room == null) {
      return;
    }
    int joinCount = room.members().size();
    int totalCount = Math.max(joinCount, room.openCapacity());
    String realMap = room.realMapId() == null || room.realMapId().isBlank()
        ? room.mapId() : room.realMapId();
    overrides.put("RoomSerial", room.roomSerial());
    overrides.put("RoomNumber", (long) room.roomSerial());
    overrides.put("RoomName", room.roomName());
    overrides.put("IsSecret", room.isSecret());
    overrides.put("IsPlaying", room.isPlaying());
    overrides.put("RequestEntry", false);
    overrides.put("RedTeamScore", (long) room.redScore());
    overrides.put("BlueTeamScore", (long) room.blueScore());
    overrides.put("BattleType", room.battleType());
    overrides.put("FightEndScore", (long) room.fightEndScore());
    overrides.put("RoomMaxPlayerCount", (long) room.maxPlayers());
    overrides.put("RoomMaxTeamPlayerCount", (long) Math.max(1, room.maxPlayers() / 2));
    overrides.put("JoinPlayerCount", (long) joinCount);
    overrides.put("TotalPlayerCount", (long) totalCount);
    overrides.put("IsRankGame", room.isRanked());
    overrides.put("RankLimitLow", (long) room.rankLimitLow());
    overrides.put("RankLimitHigh", (long) room.rankLimitHigh());
    overrides.put("MapId", room.mapId());
    overrides.put("RealMapId", realMap);
    overrides.put("PlayerList", encodePlayerList(room));
    overrides.put("PlayerId", room.hostName());
  }

  static ContainerPayload encodePlayerList(RoomSnapshot room) {
    List<byte[]> items = new ArrayList<>(room.members().size());
    for (RoomMemberView m : room.members()) {
      PacketWriter w = new PacketWriter();
      w.u32(m.characterId());
      w.bytes(RoleListBuilder.wstr(m.playerName()));
      w.u32(m.team());
      w.u32(Math.max(0, m.slotIndex()));
      w.u32(m.listType());
      w.u8(m.ready() ? 1 : 0);
      w.u8(m.characterId() == room.hostId() ? 1 : 0);
      w.u32(m.score());
      w.u32(m.kills());
      w.u32(m.deaths());
      items.add(w.toByteArray());
    }
    return ContainerPayload.arrayOf(items, PLAYER_INFO_TYPE16);
  }

  static Packet encodeRoomListAppending(List<RoomListEntry> rooms, boolean isFirstPacket) {
    List<byte[]> items = new ArrayList<>(rooms.size());
    for (RoomListEntry r : rooms) {
      PacketWriter w = new PacketWriter();
      w.u32(r.roomSerial());
      w.u32(r.roomSerial());
      w.bytes(RoleListBuilder.wstr(r.roomName()));
      w.u8(r.isSecret() ? 1 : 0);
      w.u8(r.isPlaying() ? 1 : 0);
      w.bytes(RoleListBuilder.wstr(r.battleType()));
      w.bytes(RoleListBuilder.wstr(r.mapId()));
      w.u32(r.fightEndScore());
      w.u32(r.joinPlayerCount());
      w.u32(r.totalPlayerCount());
      w.u32(r.maxPlayers());
      w.u8(r.isRanked() ? 1 : 0);
      items.add(w.toByteArray());
    }
    return P12BinaryWireCodec.encodeS2c(
        PvpMatchService.OP_S2C_ROOM_LIST_APPENDING,
        Map.of(
            "IsFirstPacket", isFirstPacket,
            "RoomList", ContainerPayload.arrayOf(items, ROOM_LIST_ENTRY_TYPE16)));
  }

  static ContainerPayload encodeChannelList(List<ChannelView> channels) {
    List<byte[]> items = new ArrayList<>(channels.size());
    for (ChannelView ch : channels) {
      PacketWriter w = new PacketWriter();
      w.bytes(RoleListBuilder.wstr(ch.channelId()));
      w.u32(ch.channelNumber());
      w.u32(ch.activePlayers());
      w.u32(ch.activeRooms());
      w.u32(ch.maxPlayers());
      items.add(w.toByteArray());
    }
    return ContainerPayload.arrayOf(items, CHANNEL_INFO_TYPE16);
  }

  static ContainerPayload encodeInvitePlayerList(List<InviteCandidate> candidates) {
    List<byte[]> items = new ArrayList<>(candidates.size());
    for (InviteCandidate c : candidates) {
      PacketWriter w = new PacketWriter();
      w.u32(c.characterId());
      w.bytes(RoleListBuilder.wstr(c.playerName()));
      w.u32(c.rating());
      w.u32(c.grade());
      items.add(w.toByteArray());
    }
    return ContainerPayload.arrayOf(items, INVITE_PLAYER_TYPE16);
  }

  static Map<String, Object> decodeTypedFields(List<FieldSpec> fields, byte[] body) {
    PacketReader reader = new PacketReader(body);
    var out = new java.util.LinkedHashMap<String, Object>(fields.size() * 2);
    for (FieldSpec field : fields) {
      Object value = readTypedField(reader, field);
      String key = out.containsKey(field.name()) ? field.indexedKey() : field.name();
      out.put(key, value);
    }
    if (reader.remaining() != 0) {
      throw new IllegalArgumentException("Unread PVP wire bytes remaining=" + reader.remaining());
    }
    return java.util.Collections.unmodifiableMap(out);
  }

  private static Object readTypedField(PacketReader reader, FieldSpec field) {
    return switch (field.type()) {
      case "bool" -> reader.u8() != 0;
      case "u8", "i8" -> reader.u8();
      case "u16", "i16" -> reader.u16();
      case "u32", "i32" -> reader.u32();
      case "u64", "i64" -> reader.u64();
      case "f32" -> Float.intBitsToFloat((int) reader.u32());
      case "f64" -> Double.longBitsToDouble(reader.u64());
      case "wstring" -> readWstr(reader);
      case "string" -> readNarrowString(reader);
      case "vec2f" -> readVec(reader, 2);
      case "vec3f" -> readVec(reader, 3);
      case "vec4f" -> readVec(reader, 4);
      case "date_time" -> {
        if (reader.u16() != field.tag16() || reader.u16() != P12BinaryWireCodec.DATETIME_TYPE_TAG) {
          throw new IllegalArgumentException("DateTime header mismatch: " + field.name());
        }
        yield reader.u64();
      }
      case "struct_hdr" -> {
        int tag = reader.u16();
        int type = reader.u16();
        if (tag != field.tag16() || type != field.type16()) {
          throw new IllegalArgumentException("Struct header mismatch: " + field.name());
        }
        yield tag + ":" + type;
      }
      case "map" -> {
        if (reader.u16() != field.tag16() || reader.u16() != P12BinaryWireCodec.MAP_TYPE_TAG) {
          throw new IllegalArgumentException("Map header mismatch: " + field.name());
        }
        long count = reader.u32();
        if (count > 0L) {
          throw new IllegalArgumentException("Unexpected non-empty map in PVP reply: " + field.name());
        }
        yield count;
      }
      case "array" -> readTypedArray(reader, field);
      default -> throw new IllegalArgumentException("Unsupported PVP field type: " + field.type());
    };
  }

  private static List<Map<String, Object>> readTypedArray(PacketReader reader, FieldSpec field) {
    if (reader.u16() != field.tag16() || reader.u16() != P12BinaryWireCodec.ARRAY_TYPE_TAG) {
      throw new IllegalArgumentException("Array header mismatch: " + field.name());
    }
    int count = (int) reader.u32();
    List<Map<String, Object>> list = new ArrayList<>(count);
    for (int i = 0; i < count; i++) {
      if (reader.u16() != P12BinaryWireCodec.itemTag16(i)) {
        throw new IllegalArgumentException("Array item tag mismatch at " + i);
      }
      int elemType = reader.u16();
      list.add(readTypedElement(reader, field.name(), elemType));
    }
    return List.copyOf(list);
  }

  private static Map<String, Object> readTypedElement(
      PacketReader reader, String fieldName, int elemType) {
    if (elemType == CHANNEL_INFO_TYPE16) {
      return Map.of(
          "ChannelId", readWstr(reader),
          "ChannelNumber", reader.u32(),
          "ActivePlayers", reader.u32(),
          "ActiveRooms", reader.u32(),
          "MaxPlayers", reader.u32());
    }
    if (elemType == ROOM_LIST_ENTRY_TYPE16) {
      var m = new java.util.LinkedHashMap<String, Object>();
      m.put("RoomSerial", reader.u32());
      m.put("RoomNumber", reader.u32());
      m.put("RoomName", readWstr(reader));
      m.put("IsSecret", reader.u8() != 0);
      m.put("IsPlaying", reader.u8() != 0);
      m.put("BattleType", readWstr(reader));
      m.put("MapId", readWstr(reader));
      m.put("FightEndScore", reader.u32());
      m.put("JoinPlayerCount", reader.u32());
      m.put("TotalPlayerCount", reader.u32());
      m.put("RoomMaxPlayerCount", reader.u32());
      m.put("IsRankGame", reader.u8() != 0);
      return m;
    }
    if (elemType == PLAYER_INFO_TYPE16) {
      var m = new java.util.LinkedHashMap<String, Object>();
      m.put("CharacterId", reader.u32());
      m.put("PlayerName", readWstr(reader));
      m.put("Team", reader.u32());
      m.put("SlotIndex", reader.u32());
      m.put("ListType", reader.u32());
      m.put("IsReady", reader.u8() != 0);
      m.put("IsHost", reader.u8() != 0);
      m.put("Score", reader.u32());
      m.put("Kills", reader.u32());
      m.put("Deaths", reader.u32());
      return m;
    }
    if (elemType == INVITE_PLAYER_TYPE16) {
      return Map.of(
          "CharacterId", reader.u32(),
          "PlayerName", readWstr(reader),
          "Rating", reader.u32(),
          "Grade", reader.u32());
    }
    throw new IllegalArgumentException("Unknown PVP array element type: " + elemType);
  }

  private static String readWstr(PacketReader reader) {
    int units = reader.u16();
    if (units < 1 || units * 2 > reader.remaining()) {
      throw new IllegalArgumentException("Invalid wstring length: " + units);
    }
    byte[] raw = reader.bytes(units * 2);
    return new String(raw, 0, raw.length - 2, java.nio.charset.StandardCharsets.UTF_16LE);
  }

  private static String readNarrowString(PacketReader reader) {
    int count = reader.u16();
    if (count < 1 || count > reader.remaining()) {
      throw new IllegalArgumentException("Invalid narrow string length: " + count);
    }
    byte[] raw = reader.bytes(count);
    return new String(raw, 0, raw.length - 1, java.nio.charset.StandardCharsets.ISO_8859_1);
  }

  private static List<Float> readVec(PacketReader reader, int dims) {
    List<Float> vals = new ArrayList<>(dims);
    for (int i = 0; i < dims; i++) {
      vals.add(Float.intBitsToFloat((int) reader.u32()));
    }
    return List.copyOf(vals);
  }
}
