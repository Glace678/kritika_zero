// 【模块职责】依原有权限处理退出、解散、编辑公告、成员职级与移交。
// 【上游入口与下游输出】同一原版业务接口读取原有 SQLite 表；不改变表结构、返回码或客户端协议。
// 【线程模型与不变量】沿用每次调用的数据库连接和事务边界，不能越过角色与账号归属。
// 【安全修改指南（供人类与轻量 AI 阅读）】改结算或查询同时检查成功、拒绝和回滚路径，不使用真实存档。
package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;

final class GuildGovernance {
  static GuildDao.Change leave(GuildDao owner, long role, String guildKey) {
    return owner.transaction(connection -> {
      GuildDao.Guild guild = GuildDirectory.current(connection, role);
      if (guild == null || !guild.id().equals(guildKey)) {
        return new GuildDao.Change(2, guild, role, false);
      }
      if (guild.novice() && !owner.db.solo().enabled()) {
        return new GuildDao.Change(4, guild, role, false);
      }
      if (!guild.novice() && guild.master() == role) {
        return new GuildDao.Change(3, guild, role, false);
      }
      GuildMembership.remove(connection, role);
      if (guild.novice()) {
        // Explicit solo withdrawal prevents the next login from enrolling the same member.
        GuildMembership.markLeft(connection, role, true);
      }
      GuildMembership.clearPending(connection, role);
      return new GuildDao.Change(0, guild, role, true);
    });
  }

  static GuildDao.Change breakup(GuildDao owner, long role, String guildKey) {
    return owner.transaction(connection -> {
      GuildDao.Guild guild = GuildDirectory.current(connection, role);
      if (guild == null || !guild.id().equals(guildKey)) {
        return new GuildDao.Change(1, guild, role, false);
      }
      if (guild.novice() || guild.master() != role) {
        return new GuildDao.Change(2, guild, role, false);
      }
      for (String table : List.of("guild_member", "guild_application", "guild_invitation")) {
        deleteGuildRows(connection, table, "guild_id", guild.oid());
      }
      deleteGuildRows(connection, "game_guild", "id", guild.oid());
      requireDissolved(connection, guild.oid());
      return new GuildDao.Change(0, guild, role, true);
    });
  }

  private static void deleteGuildRows(Connection connection, String table, String column, long id)
      throws SQLException {
    try (PreparedStatement delete = connection.prepareStatement(
        "DELETE FROM " + table + " WHERE " + column + "=?")) {
      delete.setLong(1, id);
      delete.executeUpdate();
    }
  }

  private static void requireDissolved(Connection connection, long id) throws SQLException {
    String sql = "SELECT EXISTS(SELECT 1 FROM game_guild WHERE id=?)"
        + " OR EXISTS(SELECT 1 FROM guild_member WHERE guild_id=?)"
        + " OR EXISTS(SELECT 1 FROM guild_application WHERE guild_id=?)"
        + " OR EXISTS(SELECT 1 FROM guild_invitation WHERE guild_id=?)";
    try (PreparedStatement query = connection.prepareStatement(sql)) {
      for (int parameter = 1; parameter <= 4; parameter++) {
        query.setLong(parameter, id);
      }
      try (ResultSet rows = query.executeQuery()) {
        if (!rows.next() || rows.getBoolean(1)) {
          throw new SQLException("Guild dissolution left persisted rows");
        }
      }
    }
  }

  private record NamedMember(long role, String grade) {}

  private static NamedMember memberByName(Connection connection, long guild, String name)
      throws SQLException {
    String sql = "SELECT m.character_id,m.grade FROM guild_member m "
        + "JOIN game_character ch ON ch.id=m.character_id WHERE m.guild_id=? AND ch.name=?";
    try (var query = connection.prepareStatement(sql)) {
      query.setLong(1, guild);
      query.setString(2, name);
      try (var rows = query.executeQuery()) {
        return rows.next() ? new NamedMember(rows.getLong(1), rows.getString(2)) : null;
      }
    }
  }

  static GuildDao.Change kick(GuildDao owner, long role, String guildKey, String name) {
    return owner.transaction(connection -> {
      GuildDao.Guild guild = GuildDirectory.current(connection, role);
      if (guild == null || !guild.id().equals(guildKey)) {
        return new GuildDao.Change(1, guild, 0L, false);
      }
      if (guild.novice()) {
        return new GuildDao.Change(5, guild, 0L, false);
      }
      String grade = GuildMembership.grade(connection, role, guild.oid());
      if (!List.of("MASTER", "MANAGER").contains(grade)) {
        return new GuildDao.Change(5, guild, 0L, false);
      }
      NamedMember target = memberByName(connection, guild.oid(), name);
      if (target == null || target.role() == 0) {
        return new GuildDao.Change(2, guild, 0L, false);
      }
      if (target.role() == role || target.grade().equals("MASTER")
          || (grade.equals("MANAGER") && target.grade().equals("MANAGER"))) {
        return new GuildDao.Change(5, guild, target.role(), false);
      }
      GuildMembership.remove(connection, target.role());
      return new GuildDao.Change(0, guild, target.role(), true);
    });
  }

  static int cancel(GuildDao owner, long cancelId, long inputCancelId, String cancelKey) {
    return owner.transaction(
        connection -> {
          GuildDao.Guild currentGuild = GuildDirectory.find(connection, inputCancelId, cancelKey);
          if (currentGuild != null && !currentGuild.novice()) {
            try (PreparedStatement deleteGuildApplication =
                connection.prepareStatement(
                    "DELETE FROM guild_application WHERE guild_id=? AND character_id=?")) {
              deleteGuildApplication.setLong(1, currentGuild.oid());
              deleteGuildApplication.setLong(2, cancelId);
              deleteGuildApplication.executeUpdate();
            }

            return 0;
          } else {
            return 1;
          }
        });
  }

  static Map<String, Object> dynamic(GuildDao owner, long role) {
    GuildMembership.reconcile(owner, role);
    // The guild ID, grade and novice state belong to the same SQLite read snapshot.
    String sql = "SELECT COALESCE(g.id,0),"
        + " CASE WHEN g.id IS NULL OR ch.id IS NULL THEN 'UNKNOWN' ELSE COALESCE(m.grade,'UNKNOWN') END,"
        + " CASE WHEN n.character_id IS NULL THEN 'NONE' ELSE n.state END"
        + " FROM (SELECT ? AS character_id) r"
        + " LEFT JOIN guild_member m ON m.character_id=r.character_id"
        + " LEFT JOIN game_guild g ON g.id=m.guild_id"
        + " LEFT JOIN game_character ch ON ch.id=r.character_id"
        + " LEFT JOIN character_novice_guild n ON n.character_id=r.character_id";
    try (Connection connection = owner.db.open();
        PreparedStatement query = connection.prepareStatement(sql)) {
      query.setLong(1, role);
      try (ResultSet rows = query.executeQuery()) {
        if (!rows.next()) {
          throw new SQLException("Guild dynamic view missing");
        }
        return Map.of("OidGuild", rows.getLong(1), "GradeInGuild", rows.getString(2),
            "NoviceGuildJoin", rows.getString(3));
      }
    } catch (Exception failure) {
      throw new IllegalStateException(failure);
    }
  }

  static GuildDao.Change edit(
      GuildDao owner,
      long editId,
      String editKey,
      String inputEditKey,
      String inputKey,
      String localEditKey,
      String editKey2) {
    return owner.transaction(
        connection -> {
          GuildDao.Guild currentGuild = GuildDirectory.current(connection, editId);
          if (!(currentGuild != null
              && currentGuild.id().equals(editKey)
              && !currentGuild.novice())) {
            return new GuildDao.Change(3, currentGuild, 0L, false);
          }

          String currentGrade = GuildMembership.grade(connection, editId, currentGuild.oid());
          boolean enabled = currentGrade.equals("MASTER");
          boolean currentEnabled = enabled || currentGrade.equals("MANAGER");
          if (inputKey.equals("notice")) {
            return editGuildNotice(
                connection, editId, currentGuild, currentEnabled, localEditKey, editKey2);
          }
          if (inputKey.equals("promotion")) {
            return editGuildPromotion(
                connection, editId, currentGuild, currentEnabled, localEditKey);
          }
          return editGuildMember(
              connection,
              editId,
              inputEditKey,
              inputKey,
              localEditKey,
              editKey2,
              currentGuild,
              enabled,
              currentEnabled);
        });
  }

  static GuildDao.Change delegate(GuildDao owner, long role, String guildKey,
      String currentName, String targetName) {
    return owner.transaction(connection -> {
      GuildDao.Guild guild = GuildDirectory.current(connection, role);
      if (guild == null || guild.novice() || !guild.id().equals(guildKey) || guild.master() != role) {
        return new GuildDao.Change(1, guild, 0L, false);
      }
      NamedMember target = memberByName(connection, guild.oid(), targetName);
      long next = target == null ? 0L : target.role();
      if (!sameCharacterName(connection, role, currentName) || next == 0L || next == role) {
        return new GuildDao.Change(1, guild, next, false);
      }
      transferMaster(connection, guild.oid(), role, next);
      return new GuildDao.Change(0, GuildDirectory.find(connection, guild.oid(), ""), next, true);
    });
  }

  private static boolean sameCharacterName(Connection connection, long role, String name) throws SQLException {
    String actual = characterName(connection, role);
    return actual != null && actual.equals(name);
  }

  private static String characterName(Connection connection, long role) throws SQLException {
    try (var query = connection.prepareStatement("SELECT name FROM game_character WHERE id=?")) {
      query.setLong(1, role);
      try (var row = query.executeQuery()) {
        return row.next() ? row.getString(1) : null;
      }
    }
  }

  private static void transferMaster(Connection connection, long guild, long former, long next)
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
  }

  static GuildDao.Change editGuildNotice(Connection connection, long role, GuildDao.Guild guild,
      boolean allowed, String title, String content) throws Exception {
    if (!allowed || title.length() > GuildDirectory.number(connection, "MaxNoticeTitle")
        || content.length() > GuildDirectory.number(connection, "MaxNoticeContent")) {
      return new GuildDao.Change(3, guild, 0L, false);
    }
    String writer = characterName(connection, role);
    if (writer == null) {
      throw new SQLException("Missing guild notice writer");
    }
    long timestamp = GuildMembership.now();
    String sql = "UPDATE game_guild SET notice_title=?,notice_content=?,notice_time=?,notice_writer=? WHERE id=?";
    try (var update = connection.prepareStatement(sql)) {
      update.setString(1, title);
      update.setString(2, content);
      update.setLong(3, timestamp);
      update.setString(4, writer);
      update.setLong(5, guild.oid());
      if (update.executeUpdate() != 1) {
        throw new SQLException("Guild notice was not saved");
      }
    }
    GuildDao.Guild refreshed = GuildDirectory.find(connection, guild.oid(), "");
    if (refreshed == null || !title.equals(refreshed.noticeTitle()) || !content.equals(refreshed.noticeContent())
        || timestamp != refreshed.noticeTime() || !writer.equals(refreshed.noticeWriter())) {
      throw new SQLException("Guild notice differs from the saved request");
    }
    return new GuildDao.Change(0, refreshed, role, true);
  }

  static GuildDao.Change editGuildPromotion(Connection connection, long role, GuildDao.Guild guild,
      boolean allowed, String promotion) throws Exception {
    if (!allowed || promotion.length() > GuildDirectory.number(connection, "MaxPromotion")) {
      return new GuildDao.Change(3, guild, 0L, false);
    }
    try (var update = connection.prepareStatement("UPDATE game_guild SET promotion=? WHERE id=?")) {
      update.setString(1, promotion);
      update.setLong(2, guild.oid());
      if (update.executeUpdate() != 1) {
        throw new SQLException("Guild promotion was not saved");
      }
    }
    GuildDao.Guild refreshed = GuildDirectory.find(connection, guild.oid(), "");
    if (refreshed == null || !promotion.equals(refreshed.promotion())) {
      throw new SQLException("Guild promotion differs from the saved request");
    }
    return new GuildDao.Change(0, refreshed, role, true);
  }

  static GuildDao.Change editGuildMember(Connection connection, long role, String name, String action,
      String value, String title, GuildDao.Guild guild, boolean master, boolean manager)
      throws Exception {
    NamedMember target = memberByName(connection, guild.oid(), name);
    if (target == null || target.role() == 0) {
      return new GuildDao.Change(2, guild, 0L, false);
    }
    long member = target.role();
    if (action.equals("memo")) {
      if (member != role && !manager) {
        return new GuildDao.Change(3, guild, member, false);
      }
      writeMemo(connection, guild.oid(), member, value);
      return new GuildDao.Change(0, guild, member, true);
    }
    if (!action.equals("grade")) {
      throw new IllegalArgumentException("Unknown guild edit");
    }
    if (!master || member == role || target.grade().equals("MASTER")
        || !List.of("NORMAL", "MANAGER").contains(value)) {
      return new GuildDao.Change(3, guild, member, false);
    }
    writeGrade(connection, guild.oid(), member, value, title);
    return new GuildDao.Change(0, guild, member, true);
  }

  private static void writeMemo(Connection connection, long guild, long role, String memo) throws SQLException {
    try (var update = connection.prepareStatement("UPDATE guild_member SET memo=? WHERE character_id=?")) {
      update.setString(1, memo);
      update.setLong(2, role);
      if (update.executeUpdate() != 1) {
        throw new SQLException("Guild member memo was not saved");
      }
    }
    try (var query = connection.prepareStatement("SELECT memo FROM guild_member WHERE character_id=? AND guild_id=?")) {
      query.setLong(1, role);
      query.setLong(2, guild);
      try (var row = query.executeQuery()) {
        if (!row.next() || !java.util.Objects.equals(memo, row.getString(1))) {
          throw new SQLException("Guild member memo differs from the saved request");
        }
      }
    }
  }

  private static void writeGrade(Connection connection, long guild, long role, String grade, String title)
      throws SQLException {
    try (var update = connection.prepareStatement("UPDATE guild_member SET grade=?,title=? WHERE character_id=?")) {
      update.setString(1, grade);
      update.setString(2, title);
      update.setLong(3, role);
      if (update.executeUpdate() != 1) {
        throw new SQLException("Guild member grade was not saved");
      }
    }
    try (var query = connection.prepareStatement(
        "SELECT grade,title FROM guild_member WHERE character_id=? AND guild_id=?")) {
      query.setLong(1, role);
      query.setLong(2, guild);
      try (var row = query.executeQuery()) {
        if (!row.next() || !grade.equals(row.getString(1)) || !java.util.Objects.equals(title, row.getString(2))) {
          throw new SQLException("Guild member grade differs from the saved request");
        }
      }
    }
  }
}
