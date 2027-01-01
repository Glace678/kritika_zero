// 【职责】团队副本报名和邀请的存储及只读列表。
// 【上下游】报名、撤回与邀约流程同事务更新或查询这两类记录。
// 【不变量】指定副本查询和按角色查最新报名的零值含义不同。
// 【修改指引】联测按副本报名、按地区筛选、接受邀请及取消。
package org.jfzr.pvp;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;

final class RaidApplicationStore {
  private RaidApplicationStore() {}

  record RequesterRow(
      int raidSerial,
      int characterId,
      long accountId,
      String playerName,
      String regionId,
      int level,
      int classType,
      long requestedAt) {}

  static void deleteJoinRequester(Connection conn, int characterId) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement("DELETE FROM raid_join_requester WHERE character_id=?")) {
      ps.setInt(1, characterId);
      ps.executeUpdate();
    }
  }

  static int deleteJoinRequester(Connection conn, int characterId, int raidSerial, String regionId)
      throws SQLException {
    if (raidSerial > 0) {
      try (PreparedStatement ps = conn.prepareStatement(
          "DELETE FROM raid_join_requester WHERE character_id=? AND raid_serial=?")) {
        ps.setInt(1, characterId);
        ps.setInt(2, raidSerial);
        return ps.executeUpdate();
      }
    }
    if (regionId != null && !regionId.isBlank()) {
      try (PreparedStatement ps = conn.prepareStatement(
          "DELETE FROM raid_join_requester WHERE character_id=? AND region_id=?")) {
        ps.setInt(1, characterId);
        ps.setString(2, regionId);
        return ps.executeUpdate();
      }
    }
    try (PreparedStatement ps = conn.prepareStatement("DELETE FROM raid_join_requester WHERE character_id=?")) {
      ps.setInt(1, characterId);
      return ps.executeUpdate();
    }
  }

  static void upsertJoinRequester(
      Connection conn, int raidSerial, int characterId, long accountId, String playerName,
      String regionId, int level, int classType, long now) throws SQLException {
    String sql = "INSERT INTO raid_join_requester(raid_serial,character_id,account_id,"
        + "player_name,region_id,level,class_type,requested_at) VALUES(?,?,?,?,?,?,?,?) "
        + "ON CONFLICT(raid_serial,character_id) DO UPDATE SET "
        + "account_id=excluded.account_id, player_name=excluded.player_name, "
        + "region_id=excluded.region_id, level=excluded.level, class_type=excluded.class_type, "
        + "requested_at=excluded.requested_at";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, Math.max(0, raidSerial));
      ps.setInt(2, characterId);
      ps.setLong(3, accountId);
      ps.setString(4, playerName == null ? "" : playerName);
      ps.setString(5, regionId == null ? "" : regionId);
      ps.setInt(6, Math.max(1, level));
      ps.setInt(7, classType);
      ps.setLong(8, now);
      ps.executeUpdate();
    }
  }

  static RequesterRow loadRequester(Connection conn, int raidSerial, int characterId) throws SQLException {
    String sql = raidSerial > 0
        ? "SELECT raid_serial,character_id,account_id,player_name,region_id,level,class_type,requested_at "
            + "FROM raid_join_requester WHERE raid_serial=? AND character_id=? LIMIT 1"
        : "SELECT raid_serial,character_id,account_id,player_name,region_id,level,class_type,requested_at "
            + "FROM raid_join_requester WHERE character_id=? ORDER BY requested_at DESC LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      if (raidSerial > 0) {
        ps.setInt(1, raidSerial);
        ps.setInt(2, characterId);
      } else {
        ps.setInt(1, characterId);
      }
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? readRequesterRow(rs) : null;
      }
    }
  }

  static int countRequestersReadOnly(Connection conn, int raidSerial, String regionId) throws SQLException {
    if (!PvpMatchService.hasTable(conn, "raid_join_requester")) {
      return 0;
    }
    boolean hasRegion = regionId != null && !regionId.isBlank();
    StringBuilder sql = new StringBuilder("SELECT COUNT(*) FROM raid_join_requester WHERE 1=1");
    if (raidSerial > 0) {
      sql.append(" AND raid_serial=?");
    }
    if (hasRegion) {
      sql.append(" AND region_id=?");
    }
    try (PreparedStatement ps = conn.prepareStatement(sql.toString())) {
      int idx = 1;
      if (raidSerial > 0) {
        ps.setInt(idx++, raidSerial);
      }
      if (hasRegion) {
        ps.setString(idx, regionId);
      }
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  static List<RequesterRow> listRequestersReadOnly(
      Connection conn, int raidSerial, String regionId, int offset, int limit) throws SQLException {
    if (!PvpMatchService.hasTable(conn, "raid_join_requester") || limit <= 0) {
      return List.of();
    }
    boolean hasRegion = regionId != null && !regionId.isBlank();
    StringBuilder sql = new StringBuilder(
        "SELECT raid_serial,character_id,account_id,player_name,region_id,level,class_type,requested_at "
            + "FROM raid_join_requester WHERE 1=1");
    if (raidSerial > 0) {
      sql.append(" AND raid_serial=?");
    }
    if (hasRegion) {
      sql.append(" AND region_id=?");
    }
    sql.append(" ORDER BY requested_at ASC, character_id ASC LIMIT ? OFFSET ?");
    List<RequesterRow> rows = new ArrayList<>();
    try (PreparedStatement ps = conn.prepareStatement(sql.toString())) {
      int idx = 1;
      if (raidSerial > 0) {
        ps.setInt(idx++, raidSerial);
      }
      if (hasRegion) {
        ps.setString(idx++, regionId);
      }
      ps.setInt(idx++, Math.min(100, limit));
      ps.setInt(idx, Math.max(0, offset));
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          rows.add(readRequesterRow(rs));
        }
      }
    }
    return rows;
  }

  private static RequesterRow readRequesterRow(ResultSet rs) throws SQLException {
    return new RequesterRow(
        rs.getInt(1), rs.getInt(2), rs.getLong(3), rs.getString(4),
        rs.getString(5), rs.getInt(6), rs.getInt(7), rs.getLong(8));
  }

  record InviteRecord(
      int raidSerial, int targetCharacterId, int inviterId, long inviterAccountId,
      String inviterName, String regionId, String status, long createdAt, long expiresAt) {}

  static RequesterRow loadJoinRequester(Connection conn, int raidSerial, int characterId)
      throws SQLException {
    String sql = "SELECT raid_serial,character_id,account_id,player_name,region_id,level,"
        + "class_type,requested_at FROM raid_join_requester WHERE raid_serial=? AND character_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, raidSerial);
      ps.setInt(2, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? readRequesterRow(rs) : null;
      }
    }
  }

  static int deleteJoinRequesterCount(Connection conn, int characterId, int raidSerial)
      throws SQLException {
    String sql = raidSerial >= 0
        ? "DELETE FROM raid_join_requester WHERE character_id=? AND raid_serial=?"
        : "DELETE FROM raid_join_requester WHERE character_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      if (raidSerial >= 0) {
        ps.setInt(2, raidSerial);
      }
      return ps.executeUpdate();
    }
  }

  static void upsertJoinInvite(
      Connection conn, int raidSerial, int targetId, int inviterId, long inviterAccountId,
      String inviterName, String regionId, long now, long expiresAt) throws SQLException {
    String sql = "INSERT INTO raid_join_invite(raid_serial,target_character_id,inviter_id,"
        + "inviter_account_id,inviter_name,region_id,status,created_at,expires_at) "
        + "VALUES(?,?,?,?,?,?,'PENDING',?,?) ON CONFLICT(raid_serial,target_character_id) "
        + "DO UPDATE SET inviter_id=excluded.inviter_id,inviter_account_id=excluded.inviter_account_id,"
        + "inviter_name=excluded.inviter_name,region_id=excluded.region_id,status='PENDING',"
        + "created_at=excluded.created_at,expires_at=excluded.expires_at";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, raidSerial);
      ps.setInt(2, targetId);
      ps.setInt(3, inviterId);
      ps.setLong(4, inviterAccountId);
      ps.setString(5, inviterName == null ? "" : inviterName);
      ps.setString(6, regionId);
      ps.setLong(7, now);
      ps.setLong(8, expiresAt);
      ps.executeUpdate();
    }
  }

  static InviteRecord loadJoinInvite(Connection conn, int raidSerial, int targetId)
      throws SQLException {
    String sql = "SELECT raid_serial,target_character_id,inviter_id,inviter_account_id,"
        + "inviter_name,region_id,status,created_at,expires_at "
        + "FROM raid_join_invite WHERE raid_serial=? AND target_character_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, raidSerial);
      ps.setInt(2, targetId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        return new InviteRecord(
            rs.getInt(1), rs.getInt(2), rs.getInt(3), rs.getLong(4), rs.getString(5),
            rs.getString(6), rs.getString(7), rs.getLong(8), rs.getLong(9));
      }
    }
  }

  static void deleteJoinInvite(Connection conn, int raidSerial, int targetId) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(
        "DELETE FROM raid_join_invite WHERE raid_serial=? AND target_character_id=?")) {
      ps.setInt(1, raidSerial);
      ps.setInt(2, targetId);
      ps.executeUpdate();
    }
  }

  static void deleteAllInvitesForCharacter(Connection conn, int targetId) throws SQLException {
    if (!PvpMatchService.hasTable(conn, "raid_join_invite")) {
      return;
    }
    try (PreparedStatement ps = conn.prepareStatement(
        "DELETE FROM raid_join_invite WHERE target_character_id=?")) {
      ps.setInt(1, targetId);
      ps.executeUpdate();
    }
  }
}
