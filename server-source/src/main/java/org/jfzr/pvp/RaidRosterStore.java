// 【职责】团员名册、读取列表、编队与角色资料。
// 【上下游】服务端组队、重连和回包读取这里的持久化记录。
// 【不变量】保持排序、返回集合可变性及旧库可选列的零值。
// 【修改指引】用新旧成员表分别验证单人读取、完整名册与团队结算。
package org.jfzr.pvp;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;

final class RaidRosterStore {
  private RaidRosterStore() {}

  static List<Integer> loadContributingMemberIds(Connection conn, int raidSerial) throws SQLException {
    String sql = "SELECT character_id FROM raid_member "
        + "WHERE raid_serial=? AND damage_dealt > 0 AND member_state = 1 "
        + "ORDER BY character_id ASC";
    return queryMemberIds(conn, sql, raidSerial);
  }

  static boolean isMember(Connection conn, int raidSerial, int characterId) throws SQLException {
    String sql = "SELECT 1 FROM raid_member WHERE raid_serial=? AND character_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, raidSerial);
      ps.setInt(2, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  static int countMembers(Connection conn, int raidSerial) throws SQLException {
    String sql = "SELECT COUNT(*) FROM raid_member WHERE raid_serial=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, raidSerial);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  static void insertMember(
      Connection conn, int serial, int characterId, long accountId,
      String name, int classType, int level, long now) throws SQLException {
    insertMember(conn, serial, characterId, accountId, name, classType, level, now, false);
  }

  static void insertMember(
      Connection conn, int serial, int characterId, long accountId,
      String name, int classType, int level, long now, boolean isLeader) throws SQLException {
    // A retransmitted join is an acknowledgement, not a new seat or a reset of ready and waiting.
    String sql = "INSERT INTO raid_member(raid_serial,character_id,account_id,"
        + "player_name,class_type,level,party_index,is_ready,in_waiting_village,"
        + "member_state,damage_dealt,joined_at,is_leader,is_delayed,logout_time_ms,"
        + "village_dps,over_power) "
        + "VALUES(?,?,?,?,?,?,0,0,0,1,0,?,?,0,0,0,0) ON CONFLICT(raid_serial,character_id) DO NOTHING";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, serial);
      ps.setInt(2, characterId);
      ps.setLong(3, accountId);
      ps.setString(4, name == null ? "" : name);
      ps.setInt(5, classType);
      ps.setInt(6, Math.max(1, level));
      ps.setLong(7, now);
      ps.setInt(8, isLeader ? 1 : 0);
      ps.executeUpdate();
    }
  }

  record MemberProfile(
      int characterId, long accountId, String playerName, int classType, int level) {}

  static List<Integer> loadMemberIds(Connection conn, int raidSerial) throws SQLException {
    String sql = "SELECT character_id FROM raid_member WHERE raid_serial=? "
        + "ORDER BY joined_at ASC, character_id ASC";
    return List.copyOf(queryMemberIds(conn, sql, raidSerial));
  }

  private static List<Integer> queryMemberIds(Connection conn, String sql, int raidSerial)
      throws SQLException {
    List<Integer> ids = new ArrayList<>();
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, raidSerial);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          ids.add(rs.getInt(1));
        }
      }
    }
    return ids;
  }

  static MemberProfile loadMemberProfile(Connection conn, int raidSerial, int characterId)
      throws SQLException {
    String sql = "SELECT account_id, player_name, class_type, level "
        + "FROM raid_member WHERE raid_serial=? AND character_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, raidSerial);
      ps.setInt(2, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        return new MemberProfile(
            characterId, rs.getLong(1), rs.getString(2), rs.getInt(3), rs.getInt(4));
      }
    }
  }

  record MemberRow(
      int raidSerial,
      int characterId,
      long accountId,
      String playerName,
      int classType,
      int level,
      int partyIndex,
      boolean isReady,
      boolean inWaitingVillage,
      int memberState,
      long damageDealt,
      long joinedAt,
      long villageDps,
      int overPower,
      long logoutTimeMs) {
    int wireMemberState() {
      if (memberState <= 0) {
        return 0;
      }
      return isReady ? 2 : 1;
    }
  }

  // SQLite keeps the first column with a given name in a subquery. Real historical
  // fields come first; the three zero aliases fill only fields missing from old rosters.
  private static final String MEMBER_ROSTER_SELECT =
      "SELECT raid_serial,character_id,account_id,player_name,class_type,level,"
          + "party_index,is_ready,in_waiting_village,member_state,damage_dealt,joined_at,"
          + "village_dps,over_power,logout_time_ms "
          + "FROM (SELECT raid_member.*, 0 AS village_dps, 0 AS over_power,"
          + " 0 AS logout_time_ms FROM raid_member)";

  static List<MemberRow> loadMembers(Connection conn, int raidSerial) throws SQLException {
    String sql = MEMBER_ROSTER_SELECT
        + " WHERE raid_serial=? ORDER BY joined_at ASC, character_id ASC";
    List<MemberRow> members = new ArrayList<>();
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, raidSerial);
      try (ResultSet rs = ps.executeQuery()) {
        MemberColumns columns = MemberColumns.from(rs);
        while (rs.next()) {
          members.add(columns.read(rs));
        }
      }
    }
    return members;
  }

  static MemberRow loadMember(Connection conn, int raidSerial, int characterId) throws SQLException {
    String sql = MEMBER_ROSTER_SELECT
        + " WHERE raid_serial=? AND character_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, raidSerial);
      ps.setInt(2, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? MemberColumns.from(rs).read(rs) : null;
      }
    }
  }

  private record MemberColumns(boolean dps, boolean power, boolean logout) {
    static MemberColumns from(ResultSet rows) throws SQLException {
      // Old schemas matched the declared name exactly, not SQLite's case-insensitive spelling.
      var names = rows.getMetaData();
      return new MemberColumns(
          "village_dps".equals(names.getColumnLabel(13)),
          "over_power".equals(names.getColumnLabel(14)),
          "logout_time_ms".equals(names.getColumnLabel(15)));
    }

    MemberRow read(ResultSet row) throws SQLException {
      return new MemberRow(
          row.getInt(1), row.getInt(2), row.getLong(3), row.getString(4), row.getInt(5), row.getInt(6),
          row.getInt(7), row.getInt(8) != 0, row.getInt(9) != 0, row.getInt(10), row.getLong(11),
          row.getLong(12), dps ? row.getLong(13) : 0, power ? row.getInt(14) : 0,
          logout ? row.getLong(15) : 0);
    }
  }

  static boolean setMemberActive(Connection conn, int raidSerial, int characterId) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(
        "UPDATE raid_member SET member_state=1 WHERE raid_serial=? AND character_id=?")) {
      ps.setInt(1, raidSerial);
      ps.setInt(2, characterId);
      return ps.executeUpdate() == 1;
    }
  }

  static void updateMemberFlag(Connection conn, String col, int raidSerial, int characterId, boolean val)
      throws SQLException {
    String sql = "is_ready".equals(col)
        ? "UPDATE raid_member SET is_ready=? WHERE raid_serial=? AND character_id=?"
        : "UPDATE raid_member SET in_waiting_village=? WHERE raid_serial=? AND character_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, val ? 1 : 0);
      ps.setInt(2, raidSerial);
      ps.setInt(3, characterId);
      ps.executeUpdate();
    }
  }

  static void removeMember(Connection conn, int raidSerial, int characterId) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(
        "DELETE FROM raid_member WHERE raid_serial=? AND character_id=?")) {
      ps.setInt(1, raidSerial);
      ps.setInt(2, characterId);
      ps.executeUpdate();
    }
  }

  record MemberDetail(
      int raidSerial, int characterId, long accountId, String playerName, int classType,
      int level, int partyIndex, boolean isReady, boolean inWaitingVillage, int memberState,
      boolean isLeader, boolean isDelayed, long logoutTimeMs, long villageDps,
      int overPower, long damageDealt) {}

  static MemberDetail loadMemberDetail(Connection conn, int raidSerial, int characterId)
      throws SQLException {
    String sql = "SELECT raid_serial,character_id,account_id,player_name,class_type,level,"
        + "party_index,is_ready,in_waiting_village,member_state,is_leader,is_delayed,"
        + "logout_time_ms,village_dps,over_power,damage_dealt "
        + "FROM raid_member WHERE raid_serial=? AND character_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, raidSerial);
      ps.setInt(2, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? readMemberDetail(rs) : null;
      }
    }
  }

  private static MemberDetail readMemberDetail(ResultSet rs) throws SQLException {
    return new MemberDetail(
        rs.getInt(1), rs.getInt(2), rs.getLong(3), rs.getString(4), rs.getInt(5),
        rs.getInt(6), rs.getInt(7), rs.getInt(8) != 0, rs.getInt(9) != 0, rs.getInt(10),
        rs.getInt(11) != 0, rs.getInt(12) != 0, rs.getLong(13), rs.getLong(14),
        rs.getInt(15), rs.getLong(16));
  }

  static boolean setMemberParty(Connection conn, int raidSerial, int targetId, int partyIndex)
      throws SQLException {
    String sql = "UPDATE raid_member SET party_index=? WHERE raid_serial=? AND character_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, partyIndex);
      ps.setInt(2, raidSerial);
      ps.setInt(3, targetId);
      return ps.executeUpdate() == 1;
    }
  }

  static boolean updateMemberProfile(
      Connection conn, int raidSerial, int characterId, int level,
      long villageDps, int overPower, Boolean isReady, Boolean inWaitingVillage)
      throws SQLException {
    MemberDetail current = loadMemberDetail(conn, raidSerial, characterId);
    if (current == null) {
      return false;
    }
    int nextLevel = level > 0 ? level : current.level();
    long nextDps = villageDps >= 0L ? villageDps : current.villageDps();
    int nextOverPower = overPower >= 0 ? overPower : current.overPower();
    boolean readyFlag = isReady != null ? isReady : current.isReady();
    boolean waitingFlag = inWaitingVillage != null ? inWaitingVillage : current.inWaitingVillage();
    String sql = "UPDATE raid_member SET level=?, village_dps=?, over_power=?, "
        + "is_ready=?, in_waiting_village=? WHERE raid_serial=? AND character_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, nextLevel);
      ps.setLong(2, nextDps);
      ps.setInt(3, nextOverPower);
      ps.setInt(4, readyFlag ? 1 : 0);
      ps.setInt(5, waitingFlag ? 1 : 0);
      ps.setInt(6, raidSerial);
      ps.setInt(7, characterId);
      return ps.executeUpdate() == 1;
    }
  }
}
