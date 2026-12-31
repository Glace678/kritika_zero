// 【模块职责】公会成员的踢出、移交、职级和备注。
// 【输入与输出】由 GuildDao、GuildGovernance 调用，沿用 Change 的既有返回码。
// 【事务边界】同一连接检查权限、变更成员、回读关键字段；不一致即回滚。
// 【维护提示】调整成员状态时同时验证原会长、目标成员及邀请状态。
package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.Objects;

final class GuildMemberEdits {
  private GuildMemberEdits() {}

  private record NamedMember(long role, String grade) {}

  static GuildDao.Change kick(GuildDao owner, long role, String guildKey, String name) {
    return owner.transaction(connection -> {
      GuildDao.Guild guild = GuildDirectory.current(connection, role);
      if (guild == null || !guild.id().equals(guildKey)) {
        return new GuildDao.Change(1, guild, 0L, false);
      }
      if (guild.novice()) {
        return new GuildDao.Change(5, guild, 0L, false);
      }
      guild = GuildGovernance.prepareOrdinary(connection, guild);
      if (guild == null) return new GuildDao.Change(1, null, 0L, false);
      String grade = GuildMembership.grade(connection, role, guild.oid());
      if (!GuildGovernance.hasAuthority(connection, guild.oid(), grade, "KICK", true)) {
        return new GuildDao.Change(5, guild, 0L, false);
      }
      NamedMember target = memberByName(connection, guild.oid(), name);
      if (target == null || target.role() == 0) {
        return new GuildDao.Change(2, guild, 0L, false);
      }
      if (target.role() == role || target.grade().equals("MASTER")
          || (!"MASTER".equals(grade) && "MANAGER".equals(target.grade()))) {
        return new GuildDao.Change(5, guild, target.role(), false);
      }
      GuildMembership.remove(connection, target.role());
      GuildInvitations.revokeByInviter(connection, guild.oid(), target.role());
      return new GuildDao.Change(0, guild, target.role(), true);
    });
  }

  static GuildDao.Change delegate(GuildDao owner, long role, String guildKey,
      String currentName, String targetName) {
    return owner.transaction(connection -> {
      GuildDao.Guild guild = GuildDirectory.current(connection, role);
      if (guild == null || guild.novice() || !guild.id().equals(guildKey)) {
        return new GuildDao.Change(1, guild, 0L, false);
      }
      guild = GuildGovernance.prepareOrdinary(connection, guild);
      if (guild == null || guild.master() != role) {
        return new GuildDao.Change(1, guild, 0L, false);
      }
      NamedMember target = memberByName(connection, guild.oid(), targetName);
      long next = target == null ? 0L : target.role();
      if (!sameCharacterName(connection, role, currentName) || next == 0L || next == role) {
        return new GuildDao.Change(1, guild, next, false);
      }
      GuildDao.Guild refreshed = transferMaster(connection, guild.oid(), role, next);
      GuildInvitations.revokeByInviter(connection, guild.oid(), role);
      return new GuildDao.Change(0, refreshed, next, true);
    });
  }

  static GuildDao.Change editGuildMember(Connection connection, long actor, String targetName,
      String action, String value, String title, GuildDao.Guild guild, boolean master, boolean officer)
      throws Exception {
    NamedMember target = memberByName(connection, guild.oid(), targetName);
    if (target == null) return new GuildDao.Change(2, guild, 0L, false);
    return switch (action) {
      case "memo" -> editMemberMemo(connection, actor, target.role(), target.grade(), value,
          guild, master, officer);
      case "grade" -> editMemberGrade(connection, actor, target.role(), target.grade(), value,
          title, guild, master);
      default -> throw new IllegalArgumentException("Unknown guild edit");
    };
  }

  private static GuildDao.Change editMemberMemo(
      Connection connection,
      long editId,
      long identifier,
      String targetGrade,
      String rawMemo,
      GuildDao.Guild currentGuild,
      boolean isMaster,
      boolean isOfficer)
      throws SQLException {
    if (!canEditMemo(editId, identifier, targetGrade, isMaster, isOfficer)) {
      return new GuildDao.Change(3, currentGuild, identifier, false);
    }
    int maxMemo = GuildTextPolicy.maxMemberMemo(connection);
    String sanitizedMemo = GuildGovernance.sanitizeText(rawMemo, maxMemo, false);
    if (sanitizedMemo == null || !GuildTextPolicy.isValid(sanitizedMemo, maxMemo)) {
      return new GuildDao.Change(3, currentGuild, identifier, false);
    }
    if (sanitizedMemo.equals(Objects.toString(readMemo(connection, currentGuild.oid(), identifier), ""))) {
      return new GuildDao.Change(0, currentGuild, identifier, false);
    }
    writeMemo(connection, currentGuild.oid(), identifier, sanitizedMemo);
    return new GuildDao.Change(0, currentGuild, identifier, true);
  }

  private static GuildDao.Change editMemberGrade(
      Connection connection,
      long editId,
      long identifier,
      String targetGrade,
      String nextGrade,
      String rawTitle,
      GuildDao.Guild currentGuild,
      boolean isMaster)
      throws Exception {
    if (!isMaster
        || identifier == editId
        || targetGrade.equals("MASTER")
        || !List.of("NORMAL", "MANAGER").contains(nextGrade)) {
      return new GuildDao.Change(3, currentGuild, identifier, false);
    }
    int maxTitle = GuildTextPolicy.maxMemberTitle(connection);
    String sanitizedTitle = GuildGovernance.sanitizeText(rawTitle, maxTitle, false);
    if (sanitizedTitle == null || !GuildTextPolicy.isValid(sanitizedTitle, maxTitle)) {
      return new GuildDao.Change(3, currentGuild, identifier, false);
    }
    writeGrade(connection, currentGuild.oid(), identifier, nextGrade, sanitizedTitle);
    if (nextGrade.equals("NORMAL")) {
      GuildInvitations.revokeByInviter(connection, currentGuild.oid(), identifier);
    }
    return new GuildDao.Change(0, currentGuild, identifier, true);
  }

  private static boolean canEditMemo(
      long editId, long targetId, String targetGrade, boolean isMaster, boolean isOfficer) {
    if (targetId == editId) {
      return true;
    }
    if (!isOfficer || "MASTER".equals(targetGrade)) {
      return false;
    }
    return isMaster || !"MANAGER".equals(targetGrade);
  }

  private static NamedMember memberByName(Connection connection, long guild, String name)
      throws SQLException {
    String sql = "SELECT m.character_id,m.grade FROM guild_member m "
        + "JOIN game_character ch ON ch.id=m.character_id WHERE m.guild_id=? AND ch.name=? AND "
        + GuildDao.alivePredicate(connection, "ch") + " ORDER BY ch.id DESC LIMIT 1";
    try (var query = connection.prepareStatement(sql)) {
      query.setLong(1, guild);
      query.setString(2, name);
      try (var rows = query.executeQuery()) {
        return rows.next() ? new NamedMember(rows.getLong(1), rows.getString(2)) : null;
      }
    }
  }

  static String characterName(Connection connection, long role) throws SQLException {
    try (var query = connection.prepareStatement("SELECT name FROM game_character WHERE id=? AND " + GuildDao.alivePredicate(connection, ""))) {
      query.setLong(1, role);
      try (var row = query.executeQuery()) {
        return row.next() ? row.getString(1) : null;
      }
    }
  }

  private static boolean sameCharacterName(Connection connection, long role, String name) throws SQLException {
    String actual = characterName(connection, role);
    return actual != null && actual.equals(name);
  }

  private static GuildDao.Guild transferMaster(Connection connection, long guild, long former, long next)
      throws Exception {
    String sql = "UPDATE guild_member SET grade=CASE WHEN character_id=? THEN 'MASTER' ELSE 'NORMAL' END "
        + "WHERE character_id IN (?,?) AND guild_id=?";
    try (var update = connection.prepareStatement(sql)) {
      update.setLong(1, next);
      update.setLong(2, next);
      update.setLong(3, former);
      update.setLong(4, guild);
      if (update.executeUpdate() != 2) {
        throw new SQLException("Guild master transfer did not update both members");
      }
    }
    try (var update = connection.prepareStatement("UPDATE game_guild SET master_character_id=? WHERE id=?")) {
      update.setLong(1, next);
      update.setLong(2, guild);
      if (update.executeUpdate() != 1) {
        throw new SQLException("Guild master transfer was not persisted");
      }
    }
    GuildDao.Guild current = GuildDirectory.find(connection, guild, "");
    if (current == null || current.master() != next
        || !"MASTER".equals(GuildMembership.grade(connection, next, guild))
        || !"NORMAL".equals(GuildMembership.grade(connection, former, guild))) {
      throw new SQLException("Guild master transfer differs from persisted members");
    }
    return current;
  }

  private static void writeMemo(Connection connection, long guild, long role, String memo) throws SQLException {
    try (var update = connection.prepareStatement("UPDATE guild_member SET memo=? WHERE character_id=? AND guild_id=?")) {
      update.setString(1, memo);
      update.setLong(2, role);
      update.setLong(3, guild);
      if (update.executeUpdate() != 1) {
        throw new SQLException("Guild member memo was not saved");
      }
    }
    if (!memo.equals(readMemo(connection, guild, role))) {
      throw new SQLException("Guild member memo differs from the saved request");
    }
  }

  private static String readMemo(Connection connection, long guild, long role) throws SQLException {
    try (var query = connection.prepareStatement(
        "SELECT memo FROM guild_member WHERE character_id=? AND guild_id=?")) {
      query.setLong(1, role);
      query.setLong(2, guild);
      try (var row = query.executeQuery()) {
        return row.next() ? row.getString(1) : null;
      }
    }
  }

  private static void writeGrade(Connection connection, long guild, long role, String grade, String title)
      throws SQLException {
    try (var update = connection.prepareStatement("UPDATE guild_member SET grade=?,title=? WHERE character_id=? AND guild_id=?")) {
      update.setString(1, grade);
      update.setString(2, title);
      update.setLong(3, role);
      update.setLong(4, guild);
      if (update.executeUpdate() != 1) {
        throw new SQLException("Guild member grade was not saved");
      }
    }
    try (var query = connection.prepareStatement(
        "SELECT grade,title FROM guild_member WHERE character_id=? AND guild_id=?")) {
      query.setLong(1, role);
      query.setLong(2, guild);
      try (var row = query.executeQuery()) {
        if (!row.next() || !grade.equals(row.getString(1)) || !Objects.equals(title, row.getString(2))) {
          throw new SQLException("Guild member grade differs from the saved request");
        }
      }
    }
  }
}
