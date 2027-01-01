// 【职责】频道切换、角色匹配与等待队列中的对手。
// 【上下游】对战业务用角色和房间记录读取已报名玩家。
// 【不变量】同账号与已进房玩家的匹配条件不变。
// 【修改指引】实跑频道切换、排队、对手选择与真实业务回归。
package org.jfzr.pvp;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import org.jfzr.pvp.PvpMatchStore.ChannelSwitchState;
import org.jfzr.pvp.PvpMatchStore.QueuedOpponent;

final class PvpMatchmakingStore {
  private PvpMatchmakingStore() {}

  static ChannelSwitchState switchPlayerChannel(
      Connection conn, int characterId, String playerName,
      String targetChannelId, int targetChannelNumber, long nowMs) throws SQLException {
    String prevChannel = readPlayerChannelId(conn, characterId);
    String safeChannel = targetChannelId == null || targetChannelId.isBlank()
        ? "PVP_CH_1" : targetChannelId.trim();
    int safeNumber = Math.max(1, targetChannelNumber);
    String sql = "INSERT INTO pvp_player_channel("
        + "character_id,player_name,channel_id,channel_number,prev_channel_id,updated_at) "
        + "VALUES(?,?,?,?,?,?) ON CONFLICT(character_id) DO UPDATE SET "
        + "player_name=excluded.player_name, channel_id=excluded.channel_id, "
        + "channel_number=excluded.channel_number, prev_channel_id=excluded.prev_channel_id, "
        + "updated_at=excluded.updated_at";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setString(2, playerName == null ? "" : playerName);
      ps.setString(3, safeChannel);
      ps.setInt(4, safeNumber);
      ps.setString(5, prevChannel);
      ps.setLong(6, nowMs);
      ps.executeUpdate();
    }
    return new ChannelSwitchState(prevChannel, safeChannel, safeNumber);
  }

  static String readPlayerChannelId(Connection conn, int characterId) throws SQLException {
    if (characterId <= 0 || !PvpMatchService.hasTable(conn, "pvp_player_channel")) {
      return "PVP_CH_1";
    }
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT channel_id FROM pvp_player_channel WHERE character_id=?")) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return "PVP_CH_1";
        }
        String ch = rs.getString(1);
        return ch == null || ch.isBlank() ? "PVP_CH_1" : ch;
      }
    }
  }

  static boolean hasCharacterAccountColumn(Connection conn) throws SQLException {
    if (!PvpMatchService.hasTable(conn, "game_character")) {
      return false;
    }
    try (Statement stmt = conn.createStatement();
        ResultSet rs = stmt.executeQuery("PRAGMA table_info(game_character)")) {
      while (rs.next()) {
        if ("account_id".equalsIgnoreCase(rs.getString("name"))) {
          return true;
        }
      }
      return false;
    }
  }

  static long resolveAccountId(Connection conn, int characterId) throws SQLException {
    if (characterId <= 0 || !hasCharacterAccountColumn(conn)) {
      return 0L;
    }
    try (PreparedStatement ps = conn.prepareStatement("SELECT account_id FROM game_character WHERE id=?")) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return 0L;
        }
        long accountId = rs.getLong(1);
        return accountId > 0L ? accountId : 0L;
      }
    }
  }

  static boolean sameAccount(Connection conn, int charA, int charB) throws SQLException {
    if (charA <= 0 || charB <= 0) {
      return false;
    }
    long accountA = resolveAccountId(conn, charA);
    if (accountA <= 0L) {
      return false;
    }
    long accountB = resolveAccountId(conn, charB);
    return accountB > 0L && accountA == accountB;
  }

  static boolean hasSameAccountActive(Connection conn, int characterId, long accountId) throws SQLException {
    String sql = "SELECT 1 WHERE EXISTS ("
        + "SELECT 1 FROM pvp_match_queue q "
        + "JOIN game_character gc ON gc.id=q.character_id "
        + "WHERE q.status='WAITING' AND q.character_id<>? AND gc.account_id=?"
        + ") OR EXISTS ("
        + "SELECT 1 FROM pvp_room r "
        + "JOIN pvp_room_member m ON m.room_serial=r.room_serial "
        + "JOIN game_character gc ON gc.id=m.character_id "
        + "WHERE r.state<>'SETTLED' AND m.character_id<>? AND gc.account_id=?)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setLong(2, accountId);
      ps.setInt(3, characterId);
      ps.setLong(4, accountId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  static boolean hasSameAccountInRoom(
      Connection conn, int roomSerial, int characterId, long accountId) throws SQLException {
    String sql = "SELECT 1 FROM pvp_room_member m "
        + "JOIN game_character gc ON gc.id=m.character_id "
        + "WHERE m.room_serial=? AND m.character_id<>? AND gc.account_id=? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, roomSerial);
      ps.setInt(2, characterId);
      ps.setLong(3, accountId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  static QueuedOpponent findQueuedOpponent(
      Connection conn, String mode, int characterId, int myRating, long accountId) throws SQLException {
    boolean filterAccount = accountId > 0L;
    String sql = filterAccount
        ? "SELECT character_id, player_name FROM pvp_match_queue "
            + "WHERE mode=? AND status='WAITING' AND character_id<>? "
            + "AND NOT EXISTS (SELECT 1 FROM game_character gc "
            + "WHERE gc.id=pvp_match_queue.character_id AND gc.account_id=?) "
            + "ORDER BY ABS(rating - ?) ASC, queued_at ASC LIMIT 1"
        : "SELECT character_id, player_name FROM pvp_match_queue "
            + "WHERE mode=? AND status='WAITING' AND character_id<>? "
            + "ORDER BY ABS(rating - ?) ASC, queued_at ASC LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, mode);
      ps.setInt(2, characterId);
      if (filterAccount) {
        ps.setLong(3, accountId);
        ps.setInt(4, myRating);
      } else {
        ps.setInt(3, myRating);
      }
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? new QueuedOpponent(rs.getInt(1), rs.getString(2)) : null;
      }
    }
  }
}
