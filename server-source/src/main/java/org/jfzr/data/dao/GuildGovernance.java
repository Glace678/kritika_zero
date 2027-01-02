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
  static GuildDao.Change leave(GuildDao owner, long leaveId, String leaveKey) {
    return owner.transaction(
        connection -> {
          GuildDao.Guild currentGuild = GuildDirectory.current(connection, leaveId);
          if (currentGuild == null || !currentGuild.id().equals(leaveKey)) {
            return new GuildDao.Change(2, currentGuild, leaveId, false);
          } else if (currentGuild.novice()) {
            if (!owner.db.solo().enabled()) {
              return new GuildDao.Change(4, currentGuild, leaveId, false);
            }

            // Explicit solo withdrawal from the automatic novice guild; prevents rejoining on the
            // next login.
            GuildMembership.remove(connection, leaveId);
            try (var insertCharacterNoviceGuild =
                connection.prepareStatement(
                    "INSERT INTO character_novice_guild VALUES(?,'LEAVED',?) ON CONFLICT(character_id) DO UPDATE SET state='LEAVED',updated_at=excluded.updated_at")) {
              insertCharacterNoviceGuild.setLong(1, leaveId);
              insertCharacterNoviceGuild.setLong(2, GuildMembership.now());
              insertCharacterNoviceGuild.executeUpdate();
            }
            GuildMembership.clearPending(connection, leaveId);
            return new GuildDao.Change(0, currentGuild, leaveId, true);
          } else {
            currentGuild = prepareOrdinary(connection, currentGuild);
            if (currentGuild == null) {
              return new GuildDao.Change(2, null, leaveId, false);
            }
            if (currentGuild.master() == leaveId) {
              return new GuildDao.Change(3, currentGuild, leaveId, false);
            }
            GuildMembership.remove(connection, leaveId);
            GuildMembership.clearPending(connection, leaveId);
            GuildInvitations.revokeByInviter(connection, currentGuild.oid(), leaveId);
            return new GuildDao.Change(0, currentGuild, leaveId, true);
          }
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

  private static GuildDao.Guild prepareOrdinary(Connection connection, GuildDao.Guild guild)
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

  private static final List<String> EXTENDED_GUILD_ID_TABLES = List.of(
      "guild_siege_bid",
      "guild_boss_spawn",
      "guild_treasury_dia",
      "guild_management_authority",
      "guild_siege_stats",
      "guild_expedition_run",
      "guild_boss_member_progress",
      "guild_siege_member_progress",
      "guild_siege_ban_skill");

  private static void dissolveGuild(Connection connection, long guildId) throws SQLException {
    for (String table : List.of("guild_member", "guild_application", "guild_invitation")) {
      deleteGuildRows(connection, table, "guild_id", guildId);
    }
    for (String optionalTable : List.of("guild_skill_state", "guild_rename_cooldown")) {
      if (GuildDao.hasTable(connection, optionalTable)) {
        deleteGuildRows(connection, optionalTable, "guild_id", guildId);
      }
    }
    purgeExtendedGuildTables(connection, guildId);
    deleteGuildRows(connection, "game_guild", "id", guildId);
    requireDissolved(connection, guildId);
  }

  private static void purgeExtendedGuildTables(Connection connection, long guildId)
      throws SQLException {
    purgeExpeditionContrib(connection, guildId);
    for (String table : EXTENDED_GUILD_ID_TABLES) {
      if (GuildDao.hasTable(connection, table) && GuildDao.hasColumn(connection, table, "guild_id")) {
        deleteGuildRows(connection, table, "guild_id", guildId);
      }
    }
    purgeCompEntry(connection, guildId);
    purgeSiegeZone(connection, guildId);
  }

  private static void purgeExpeditionContrib(Connection connection, long guildId)
      throws SQLException {
    if (!GuildDao.hasTable(connection, "guild_expedition_contrib")) {
      return;
    }
    if (GuildDao.hasColumn(connection, "guild_expedition_contrib", "guild_id")) {
      deleteGuildRows(connection, "guild_expedition_contrib", "guild_id", guildId);
      return;
    }
    if (!GuildDao.hasColumn(connection, "guild_expedition_contrib", "run_id")
        || !GuildDao.hasTable(connection, "guild_expedition_run")
        || !GuildDao.hasColumn(connection, "guild_expedition_run", "run_id")
        || !GuildDao.hasColumn(connection, "guild_expedition_run", "guild_id")) {
      return;
    }
    String sql = "DELETE FROM guild_expedition_contrib"
        + " WHERE run_id IN (SELECT run_id FROM guild_expedition_run WHERE guild_id=?)";
    try (PreparedStatement delete = connection.prepareStatement(sql)) {
      delete.setLong(1, guildId);
      delete.executeUpdate();
    }
  }

  private static void purgeCompEntry(Connection connection, long guildId) throws SQLException {
    if (!GuildDao.hasTable(connection, "guild_comp_entry")) {
      return;
    }
    if (GuildDao.hasColumn(connection, "guild_comp_entry", "opponent_guild_id")) {
      String clearOpponentSql = GuildDao.hasColumn(connection, "guild_comp_entry", "is_no_opponent")
          ? "UPDATE guild_comp_entry SET opponent_guild_id=0, is_no_opponent=1"
              + " WHERE opponent_guild_id=?"
          : "UPDATE guild_comp_entry SET opponent_guild_id=0 WHERE opponent_guild_id=?";
      try (PreparedStatement update = connection.prepareStatement(clearOpponentSql)) {
        update.setLong(1, guildId);
        update.executeUpdate();
      }
    }
    if (GuildDao.hasColumn(connection, "guild_comp_entry", "guild_id")) {
      deleteGuildRows(connection, "guild_comp_entry", "guild_id", guildId);
    }
  }

  private static void purgeSiegeZone(Connection connection, long guildId) throws SQLException {
    if (!GuildDao.hasTable(connection, "guild_siege_zone")) {
      return;
    }
    String column = resolveSiegeZoneGuildColumn(connection);
    if (column != null) {
      deleteGuildRows(connection, "guild_siege_zone", column, guildId);
    }
  }

  private static String resolveSiegeZoneGuildColumn(Connection connection) throws SQLException {
    if (GuildDao.hasColumn(connection, "guild_siege_zone", "owner_guild_id")) {
      return "owner_guild_id";
    }
    if (GuildDao.hasColumn(connection, "guild_siege_zone", "guild_id")) {
      return "guild_id";
    }
    return null;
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
      if (GuildDao.hasTable(connection, optionalTable)
          && hasGuildRow(connection, optionalTable, "guild_id", id)) {
        throw new SQLException("Guild dissolution left persisted rows in " + optionalTable);
      }
    }
    requireExtendedTablesDissolved(connection, id);
  }

  private static void requireExtendedTablesDissolved(Connection connection, long id)
      throws SQLException {
    for (String table : EXTENDED_GUILD_ID_TABLES) {
      if (GuildDao.hasTable(connection, table)
          && GuildDao.hasColumn(connection, table, "guild_id")
          && hasGuildRow(connection, table, "guild_id", id)) {
        throw new SQLException("Guild dissolution left persisted rows in " + table);
      }
    }
    if (GuildDao.hasTable(connection, "guild_expedition_contrib")
        && GuildDao.hasColumn(connection, "guild_expedition_contrib", "guild_id")
        && hasGuildRow(connection, "guild_expedition_contrib", "guild_id", id)) {
      throw new SQLException("Guild dissolution left persisted rows in guild_expedition_contrib");
    }
    if (GuildDao.hasTable(connection, "guild_comp_entry")) {
      if (GuildDao.hasColumn(connection, "guild_comp_entry", "guild_id")
          && hasGuildRow(connection, "guild_comp_entry", "guild_id", id)) {
        throw new SQLException("Guild dissolution left persisted rows in guild_comp_entry");
      }
      if (GuildDao.hasColumn(connection, "guild_comp_entry", "opponent_guild_id")
          && hasGuildRow(connection, "guild_comp_entry", "opponent_guild_id", id)) {
        throw new SQLException("Guild dissolution left opponent reference in guild_comp_entry");
      }
    }
    if (GuildDao.hasTable(connection, "guild_siege_zone")) {
      String zoneColumn = resolveSiegeZoneGuildColumn(connection);
      if (zoneColumn != null && hasGuildRow(connection, "guild_siege_zone", zoneColumn, id)) {
        throw new SQLException("Guild dissolution left persisted rows in guild_siege_zone");
      }
    }
  }

  private static boolean hasGuildRow(
      Connection connection, String table, String column, long id) throws SQLException {
    try (PreparedStatement query = connection.prepareStatement(
        "SELECT 1 FROM " + table + " WHERE " + column + "=? LIMIT 1")) {
      query.setLong(1, id);
      try (ResultSet rows = query.executeQuery()) {
        return rows.next();
      }
    }
  }

  static GuildDao.Change kick(GuildDao owner, long kickId, String kickKey, String inputKickKey) {
    return owner.transaction(
        connection -> {
          GuildDao.Guild currentGuild = GuildDirectory.current(connection, kickId);
          if (!(currentGuild != null && currentGuild.id().equals(kickKey))) {
            return new GuildDao.Change(1, currentGuild, 0L, false);
          }

          if (!currentGuild.novice()) {
            currentGuild = prepareOrdinary(connection, currentGuild);
            if (currentGuild == null) {
              return new GuildDao.Change(1, null, 0L, false);
            }
          }
          String actorGrade = GuildMembership.grade(connection, kickId, currentGuild.oid());
          if (!currentGuild.novice()
              && hasAuthority(connection, currentGuild.oid(), actorGrade, "KICK", true)) {
            long identifier = 0L;
            String currentKey = "";

            try (PreparedStatement findGuildMember =
                connection.prepareStatement(
                    "SELECT m.character_id,m.grade FROM guild_member m JOIN game_character ch ON ch.id=m.character_id WHERE m.guild_id=? AND ch.name=? AND "
                        + GuildDao.alivePredicate(connection, "ch")
                        + " ORDER BY ch.id DESC LIMIT 1")) {
              findGuildMember.setLong(1, currentGuild.oid());
              findGuildMember.setString(2, inputKickKey);

              try (ResultSet rows = findGuildMember.executeQuery()) {
                if (rows.next()) {
                  identifier = rows.getLong(1);
                  currentKey = rows.getString(2);
                }
              }
            }

            if (identifier == 0L) {
              return new GuildDao.Change(2, currentGuild, 0L, false);
            } else if (identifier != kickId
                && !currentKey.equals("MASTER")
                && ("MASTER".equals(actorGrade) || !currentKey.equals("MANAGER"))) {
              GuildMembership.remove(connection, identifier);
              GuildInvitations.revokeByInviter(connection, currentGuild.oid(), identifier);
              return new GuildDao.Change(0, currentGuild, identifier, true);
            } else {
              return new GuildDao.Change(5, currentGuild, identifier, false);
            }
          } else {
            return new GuildDao.Change(5, currentGuild, 0L, false);
          }
        });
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
          return editGuildMember(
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

  static GuildDao.Change delegate(
      GuildDao owner,
      long delegateId,
      String delegateKey,
      String inputDelegateKey,
      String localDelegateKey) {
    return owner.transaction(
        connection -> {
          GuildDao.Guild currentGuild = GuildDirectory.current(connection, delegateId);
          if (currentGuild != null && !currentGuild.novice() && currentGuild.id().equals(delegateKey)) {
            currentGuild = prepareOrdinary(connection, currentGuild);
          }
          if (currentGuild != null
              && !currentGuild.novice()
              && currentGuild.id().equals(delegateKey)
              && currentGuild.master() == delegateId) {
            long identifier = 0L;

            try (PreparedStatement findGuildMember =
                connection.prepareStatement(
                    "SELECT ch.id FROM guild_member m JOIN game_character ch ON ch.id=m.character_id WHERE m.guild_id=? AND ch.name=? AND "
                        + GuildDao.alivePredicate(connection, "ch")
                        + " ORDER BY ch.id DESC LIMIT 1")) {
              findGuildMember.setLong(1, currentGuild.oid());
              findGuildMember.setString(2, localDelegateKey);

              try (ResultSet rows = findGuildMember.executeQuery()) {
                if (rows.next()) {
                  identifier = rows.getLong(1);
                }
              }
            }

            try (PreparedStatement findGameCharacter =
                connection.prepareStatement(
                    "SELECT name FROM game_character WHERE id=? AND "
                        + GuildDao.alivePredicate(connection, ""))) {
              findGameCharacter.setLong(1, delegateId);

              try (ResultSet currentRows = findGameCharacter.executeQuery()) {
                if (!currentRows.next()
                    || !currentRows.getString(1).equals(inputDelegateKey)
                    || identifier == 0L
                    || identifier == delegateId) {
                  return new GuildDao.Change(1, currentGuild, identifier, false);
                }
              }
            }

            try (PreparedStatement updateGuildMember =
                connection.prepareStatement(
                    "UPDATE guild_member SET grade=CASE WHEN character_id=? THEN 'MASTER' ELSE 'NORMAL' END WHERE character_id IN (?,?) AND guild_id=?")) {
              updateGuildMember.setLong(1, identifier);
              updateGuildMember.setLong(2, identifier);
              updateGuildMember.setLong(3, delegateId);
              updateGuildMember.setLong(4, currentGuild.oid());
              updateGuildMember.executeUpdate();
            }

            try (PreparedStatement updateGameGuild =
                connection.prepareStatement(
                    "UPDATE game_guild SET master_character_id=? WHERE id=?")) {
              updateGameGuild.setLong(1, identifier);
              updateGameGuild.setLong(2, currentGuild.oid());
              updateGameGuild.executeUpdate();
            }

            GuildInvitations.revokeByInviter(connection, currentGuild.oid(), delegateId);

            return new GuildDao.Change(
                0, GuildDirectory.find(connection, currentGuild.oid(), ""), identifier, true);
          } else {
            return new GuildDao.Change(1, currentGuild, 0L, false);
          }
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
    try (PreparedStatement updateGameGuild =
        connection.prepareStatement(
            "UPDATE game_guild SET notice_title=?,notice_content=?,notice_time=?,notice_writer=(SELECT name FROM game_character WHERE id=?) WHERE id=?")) {
      updateGameGuild.setString(1, title);
      updateGameGuild.setString(2, content);
      updateGameGuild.setLong(3, GuildMembership.now());
      updateGameGuild.setLong(4, editId);
      updateGameGuild.setLong(5, currentGuild.oid());
      updateGameGuild.executeUpdate();
    }
    return new GuildDao.Change(
        0, GuildDirectory.find(connection, currentGuild.oid(), ""), editId, true);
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
    try (PreparedStatement currentUpdateGameGuild =
        connection.prepareStatement("UPDATE game_guild SET promotion=? WHERE id=?")) {
      currentUpdateGameGuild.setString(1, promotion);
      currentUpdateGameGuild.setLong(2, currentGuild.oid());
      currentUpdateGameGuild.executeUpdate();
    }
    return new GuildDao.Change(
        0, GuildDirectory.find(connection, currentGuild.oid(), ""), editId, true);
  }

  static GuildDao.Change editGuildMember(
      Connection connection,
      long editId,
      String inputEditKey,
      String inputKey,
      String localEditKey,
      String editKey2,
      GuildDao.Guild currentGuild,
      boolean enabled,
      boolean currentEnabled)
      throws Exception {
    long identifier = 0L;
    String currentKey = "";
    String currentMemo = "";

    try (PreparedStatement findGuildMember =
        connection.prepareStatement(
            "SELECT ch.id,m.grade,m.memo FROM guild_member m JOIN game_character ch ON ch.id=m.character_id WHERE m.guild_id=? AND ch.name=? AND "
                + GuildDao.alivePredicate(connection, "ch")
                + " ORDER BY ch.id DESC LIMIT 1")) {
      findGuildMember.setLong(1, currentGuild.oid());
      findGuildMember.setString(2, inputEditKey);

      try (ResultSet rows = findGuildMember.executeQuery()) {
        if (rows.next()) {
          identifier = rows.getLong(1);
          currentKey = rows.getString(2);
          currentMemo = Objects.toString(rows.getString(3), "");
        }
      }
    }

    if (identifier == 0L) {
      return new GuildDao.Change(2, currentGuild, 0L, false);
    }
    if (inputKey.equals("memo")) {
      return editMemberMemo(
          connection, editId, identifier, currentKey, currentMemo, localEditKey,
          currentGuild, enabled, currentEnabled);
    }
    if (!inputKey.equals("grade")) {
      throw new IllegalArgumentException("Unknown guild edit");
    }
    return editMemberGrade(
        connection, editId, identifier, currentKey, localEditKey, editKey2, currentGuild, enabled);
  }

  private static GuildDao.Change editMemberMemo(
      Connection connection,
      long editId,
      long identifier,
      String targetGrade,
      String currentMemo,
      String rawMemo,
      GuildDao.Guild currentGuild,
      boolean isMaster,
      boolean isOfficer)
      throws SQLException {
    if (!canEditMemo(editId, identifier, targetGrade, isMaster, isOfficer)) {
      return new GuildDao.Change(3, currentGuild, identifier, false);
    }
    int maxMemo = GuildTextPolicy.maxMemberMemo(connection);
    String sanitizedMemo = sanitizeText(rawMemo, maxMemo, false);
    if (sanitizedMemo == null || !GuildTextPolicy.isValid(sanitizedMemo, maxMemo)) {
      return new GuildDao.Change(3, currentGuild, identifier, false);
    }
    if (sanitizedMemo.equals(currentMemo)) {
      return new GuildDao.Change(0, currentGuild, identifier, false);
    }
    try (PreparedStatement updateGuildMember =
        connection.prepareStatement("UPDATE guild_member SET memo=? WHERE character_id=?")) {
      updateGuildMember.setString(1, sanitizedMemo);
      updateGuildMember.setLong(2, identifier);
      updateGuildMember.executeUpdate();
    }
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
    String sanitizedTitle = sanitizeText(rawTitle, maxTitle, false);
    if (sanitizedTitle == null || !GuildTextPolicy.isValid(sanitizedTitle, maxTitle)) {
      return new GuildDao.Change(3, currentGuild, identifier, false);
    }
    try (PreparedStatement currentUpdateGuildMember =
        connection.prepareStatement(
            "UPDATE guild_member SET grade=?,title=? WHERE character_id=?")) {
      currentUpdateGuildMember.setString(1, nextGrade);
      currentUpdateGuildMember.setString(2, sanitizedTitle);
      currentUpdateGuildMember.setLong(3, identifier);
      currentUpdateGuildMember.executeUpdate();
    }
    if (nextGrade.equals("NORMAL")) {
      GuildInvitations.revokeByInviter(connection, currentGuild.oid(), identifier);
    }
    return new GuildDao.Change(0, currentGuild, identifier, true);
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
