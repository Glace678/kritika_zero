// 【模块职责】依原有权限处理退出、解散、编辑公告、成员职级与移交。
// 【上游入口与下游输出】同一原版业务接口读取原有 SQLite 表；不改变表结构、返回码或客户端协议。
// 【线程模型与不变量】沿用每次调用的数据库连接和事务边界，不能越过角色与账号归属。
// 【安全修改指南（供人类与轻量 AI 阅读）】改结算或查询同时检查成功、拒绝和回滚路径，不使用真实存档。
package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;

final class GuildGovernance {
  static final int MAX_MEMBER_MEMO_CODE_POINTS = 64;
  static final int MAX_MEMBER_TITLE_CODE_POINTS = 16;
  static final int MAX_APPLICATION_MEMO_CODE_POINTS = 120;

  static String sanitizeText(String raw, int maxCodePoints, boolean allowNewline) {
    String text = raw == null ? "" : raw;
    if (maxCodePoints < 0 || text.length() > (long) maxCodePoints * 2L) {
      return null;
    }
    if (allowNewline) {
      text = text.replace("\r\n", "\n").replace('\r', '\n');
    }
    if (text.codePointCount(0, text.length()) > maxCodePoints
        || hasInvalidCodePoint(text, allowNewline)) {
      return null;
    }
    return text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
  }

  private static boolean hasInvalidCodePoint(String value, boolean allowNewline) {
    return value.codePoints().anyMatch(c -> {
      if (allowNewline && c == '\n') {
        return false;
      }
      return Character.isISOControl(c)
          || Character.getType(c) == Character.FORMAT
          || Character.getType(c) == Character.SURROGATE
          || c == 0x2028
          || c == 0x2029;
    });
  }

  static GuildDao.Change leave(GuildDao owner, long role, String guildKey) {
    return owner.transaction(connection -> {
      GuildDao.Guild guild = GuildDirectory.current(connection, role);
      if (guild == null || !guild.id().equals(guildKey)) {
        return new GuildDao.Change(2, guild, role, false);
      }
      if (guild.novice() && !owner.db.solo().enabled()) {
        return new GuildDao.Change(4, guild, role, false);
      }
      if (!guild.novice()) {
        guild = prepareOrdinary(connection, guild);
        if (guild == null) return new GuildDao.Change(2, null, role, false);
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
      if (!guild.novice()) GuildInvitations.revokeByInviter(connection, guild.oid(), role);
      return new GuildDao.Change(0, guild, role, true);
    });
  }

  static GuildDao.Dissolution breakup(GuildDao owner, long role, String guildKey) {
    return owner.transaction(connection -> {
      GuildDao.Guild guild = GuildDirectory.current(connection, role);
      if (guild == null || !guild.id().equals(guildKey)) {
        return new GuildDao.Dissolution(1, guild, role, false, List.of());
      }
      if (guild.novice()) {
        return new GuildDao.Dissolution(2, guild, role, false, List.of());
      }
      guild = prepareOrdinary(connection, guild);
      if (guild == null) {
        return new GuildDao.Dissolution(1, null, role, false, List.of());
      }
      if (guild.master() != role) {
        return new GuildDao.Dissolution(2, guild, role, false, List.of());
      }
      List<GuildDao.DissolvedMember> members = dissolvedMembers(connection, guild.oid());
      dissolveGuild(connection, guild.oid());
      return new GuildDao.Dissolution(0, guild, role, true, members);
    });
  }

  private static List<GuildDao.DissolvedMember> dissolvedMembers(
      Connection connection, long guildId) throws SQLException {
    String sql = "SELECT m.character_id, ch.name FROM guild_member m"
        + " JOIN game_character ch ON ch.id=m.character_id"
        + " WHERE m.guild_id=? AND " + GuildDao.alivePredicate(connection, "ch")
        + " ORDER BY CASE m.grade WHEN 'MASTER' THEN 0 WHEN 'MANAGER' THEN 1 ELSE 2 END, ch.id";
    var members = new ArrayList<GuildDao.DissolvedMember>();
    try (PreparedStatement query = connection.prepareStatement(sql)) {
      query.setLong(1, guildId);
      try (ResultSet rows = query.executeQuery()) {
        while (rows.next()) {
          members.add(new GuildDao.DissolvedMember(rows.getLong(1), rows.getString(2)));
        }
      }
    }
    return List.copyOf(members);
  }

  static GuildDao.Guild prepareOrdinary(Connection connection, GuildDao.Guild guild)
      throws Exception {
    GuildMembership.pruneOrphanRows(connection, guild.oid());
    return healMasterIfMissing(connection, guild);
  }

  static GuildDao.Guild healMasterIfMissing(Connection connection, GuildDao.Guild guild)
      throws Exception {
    if (guild == null || guild.novice()
        || GuildDao.hasValidMaster(connection, guild.oid(), guild.master())) {
      return guild;
    }
    GuildMembership.pruneOrphanRows(connection, guild.oid());
    long successor = GuildDao.findSuccessor(connection, guild.oid());
    if (successor > 0L) {
      GuildDao.promoteSuccessor(connection, guild.oid(), successor, guild.master());
      return GuildDirectory.find(connection, guild.oid(), "");
    }
    if (GuildDao.hasAnyMember(connection, guild.oid())) {
      return guild;
    }
    dissolveGuild(connection, guild.oid());
    return null;
  }

  private static void dissolveGuild(Connection connection, long guildId) throws SQLException {
    for (String table : List.of("guild_member", "guild_application", "guild_invitation")) {
      deleteGuildRows(connection, table, "guild_id", guildId);
    }
    for (String optionalTable : List.of("guild_skill_state", "guild_rename_cooldown")) {
      if (GuildDao.hasTable(connection, optionalTable)) {
        deleteGuildRows(connection, optionalTable, "guild_id", guildId);
      }
    }
    deleteGuildRows(connection, "game_guild", "id", guildId);
    requireDissolved(connection, guildId);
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
    for (String optionalTable : List.of("guild_skill_state", "guild_rename_cooldown")) {
      if (GuildDao.hasTable(connection, optionalTable) && hasGuildRow(connection, optionalTable, id)) {
        throw new SQLException("Guild dissolution left persisted rows in " + optionalTable);
      }
    }
  }

  private static boolean hasGuildRow(Connection connection, String table, long id) throws SQLException {
    try (PreparedStatement query = connection.prepareStatement(
        "SELECT 1 FROM " + table + " WHERE guild_id=? LIMIT 1")) {
      query.setLong(1, id);
      try (ResultSet rows = query.executeQuery()) {
        return rows.next();
      }
    }
  }

  static GuildDao.Change cancel(
      GuildDao owner, long cancelId, long inputCancelId, String cancelKey) {
    return owner.transaction(
        connection -> {
          GuildDao.Guild currentGuild = GuildDirectory.find(connection, inputCancelId, cancelKey);
          if (currentGuild == null || currentGuild.novice()) {
            return new GuildDao.Change(1, currentGuild, cancelId, false);
          }
          if (cancelKey != null && !cancelKey.isBlank() && !currentGuild.id().equals(cancelKey)) {
            return new GuildDao.Change(1, currentGuild, cancelId, false);
          }
          int deleted;
          try (PreparedStatement deleteGuildApplication =
              connection.prepareStatement(
                  "DELETE FROM guild_application WHERE guild_id=? AND character_id=?")) {
            deleteGuildApplication.setLong(1, currentGuild.oid());
            deleteGuildApplication.setLong(2, cancelId);
            deleted = deleteGuildApplication.executeUpdate();
          }
          if (deleted > 0) {
            return new GuildDao.Change(0, currentGuild, cancelId, true);
          }
          return new GuildDao.Change(1, currentGuild, cancelId, false);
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
          currentGuild = prepareOrdinary(connection, currentGuild);
          if (currentGuild == null) {
            return new GuildDao.Change(3, null, 0L, false);
          }

          String currentGrade = GuildMembership.grade(connection, editId, currentGuild.oid());
          boolean enabled = currentGrade.equals("MASTER");
          if (inputKey.equals("notice")) {
            boolean canNotice =
                hasAuthority(connection, currentGuild.oid(), currentGrade, "NOTICE", true);
            return editGuildNotice(
                connection, editId, currentGuild, canNotice, localEditKey, editKey2);
          }
          if (inputKey.equals("promotion")) {
            boolean canPromotion =
                hasAuthority(connection, currentGuild.oid(), currentGrade, "PROMOTION", true);
            return editGuildPromotion(
                connection, editId, currentGuild, canPromotion, localEditKey);
          }
          boolean canMemo =
              hasAuthority(connection, currentGuild.oid(), currentGrade, "MEMO", true);
          return GuildMemberEdits.editGuildMember(
              connection,
              editId,
              inputEditKey,
              inputKey,
              localEditKey,
              editKey2,
              currentGuild,
              enabled,
              canMemo);
        });
  }

  static GuildDao.Change editGuildNotice(
      Connection connection,
      long editId,
      GuildDao.Guild currentGuild,
      boolean currentEnabled,
      String localEditKey,
      String editKey2)
      throws Exception {
    if (!currentEnabled) {
      return new GuildDao.Change(3, currentGuild, 0L, false);
    }
    String title =
        sanitizeText(localEditKey, GuildDirectory.number(connection, "MaxNoticeTitle"), false);
    String content =
        sanitizeText(editKey2, GuildDirectory.number(connection, "MaxNoticeContent"), true);
    if (title == null || content == null) {
      return new GuildDao.Change(3, currentGuild, 0L, false);
    }
    String writer = GuildMemberEdits.characterName(connection, editId);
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
      update.setLong(5, currentGuild.oid());
      if (update.executeUpdate() != 1) {
        throw new SQLException("Guild notice was not saved");
      }
    }
    GuildDao.Guild refreshed = GuildDirectory.find(connection, currentGuild.oid(), "");
    if (refreshed == null || !title.equals(refreshed.noticeTitle()) || !content.equals(refreshed.noticeContent())
        || timestamp != refreshed.noticeTime() || !writer.equals(refreshed.noticeWriter())) {
      throw new SQLException("Guild notice differs from the saved request");
    }
    return new GuildDao.Change(0, refreshed, editId, true);
  }

  static GuildDao.Change editGuildPromotion(
      Connection connection,
      long editId,
      GuildDao.Guild currentGuild,
      boolean currentEnabled,
      String localEditKey)
      throws Exception {
    if (!currentEnabled) {
      return new GuildDao.Change(3, currentGuild, 0L, false);
    }
    String promotion =
        sanitizeText(localEditKey, GuildDirectory.number(connection, "MaxPromotion"), false);
    if (promotion == null) {
      return new GuildDao.Change(3, currentGuild, 0L, false);
    }
    try (var update = connection.prepareStatement("UPDATE game_guild SET promotion=? WHERE id=?")) {
      update.setString(1, promotion);
      update.setLong(2, currentGuild.oid());
      if (update.executeUpdate() != 1) {
        throw new SQLException("Guild promotion was not saved");
      }
    }
    GuildDao.Guild refreshed = GuildDirectory.find(connection, currentGuild.oid(), "");
    if (refreshed == null || !promotion.equals(refreshed.promotion())) {
      throw new SQLException("Guild promotion differs from the saved request");
    }
    return new GuildDao.Change(0, refreshed, editId, true);
  }



  static boolean hasAuthority(
      Connection connection,
      long guildId,
      String grade,
      String authorityKey,
      boolean defaultManagerAllowed)
      throws SQLException {
    return GuildDao.hasAuthority(connection, guildId, grade, authorityKey, defaultManagerAllowed);
  }
}
