// 【模块职责】处理加入、创建、登记、批准与原版新手公会归属。
// 【上游入口与下游输出】同一原版业务接口读取原有 SQLite 表；不改变表结构、返回码或客户端协议。
// 【线程模型与不变量】沿用每次调用的数据库连接和事务边界，不能越过角色与账号归属。
// 【安全修改指南（供人类与轻量 AI 阅读）】改结算或查询同时检查成功、拒绝和回滚路径，不使用真实存档。
package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Objects;
import org.jfzr.economy.zenith.GuildGoldJournal;
import org.jfzr.economy.zenith.UnifiedGameLedgerRepository;

final class GuildMembership {
  static long now() {
    return Instant.now().getEpochSecond();
  }

  static void remove(Connection connection, long removeId) throws Exception {
    try (PreparedStatement deleteGuildMember =
        connection.prepareStatement("DELETE FROM guild_member WHERE character_id=?")) {
      deleteGuildMember.setLong(1, removeId);
      if (deleteGuildMember.executeUpdate() != 1) {
        throw new SQLException("Guild membership was not removed");
      }
    }
    try (PreparedStatement check = connection.prepareStatement(
        "SELECT 1 FROM guild_member WHERE character_id=?")) {
      check.setLong(1, removeId);
      try (ResultSet rows = check.executeQuery()) {
        if (rows.next()) {
          throw new SQLException("Guild membership still exists after removal");
        }
      }
    }
  }

  static void clearPending(Connection connection, long clearPendingId) throws Exception {
    for (String text : List.of("guild_application", "guild_invitation")) {
      try (PreparedStatement statement =
          connection.prepareStatement("DELETE FROM " + text + " WHERE character_id=?")) {
        statement.setLong(1, clearPendingId);
        statement.executeUpdate();
      }
    }
  }

  static void insertMember(
      Connection connection, long insertMemberId, GuildDao.Guild inputGuild, String insertMemberKey)
      throws Exception {
    try (PreparedStatement insertGuildMember =
        connection.prepareStatement(
            "INSERT INTO guild_member(character_id,guild_id,grade,joined_at) VALUES(?,?,?,?)")) {
      insertGuildMember.setLong(1, insertMemberId);
      insertGuildMember.setLong(2, inputGuild.oid());
      insertGuildMember.setString(3, insertMemberKey);
      insertGuildMember.setLong(4, now());
      if (insertGuildMember.executeUpdate() != 1) {
        throw new SQLException("Guild member was not inserted");
      }
    }
    verifyMembership(connection, insertMemberId, inputGuild.oid(), insertMemberKey);
    clearPending(connection, insertMemberId);
  }

  private static void verifyMembership(Connection connection, long role, long guild, String grade)
      throws SQLException {
    try (PreparedStatement query = connection.prepareStatement(
        "SELECT guild_id,grade FROM guild_member WHERE character_id=?")) {
      query.setLong(1, role);
      try (ResultSet rows = query.executeQuery()) {
        if (!rows.next() || rows.getLong(1) != guild || !grade.equals(rows.getString(2))) {
          throw new SQLException("Guild member differs from the committed request");
        }
      }
    }
  }

  static void pruneOrphanRows(Connection connection, long guildId) throws SQLException {
    if (guildId <= 0L || !GuildDao.hasTable(connection, "game_character")) {
      return;
    }
    for (String table : List.of("guild_member", "guild_application")) {
      if (!GuildDao.hasTable(connection, table)) {
        continue;
      }
      String sql = "DELETE FROM " + table + " WHERE guild_id=?"
          + " AND character_id NOT IN (SELECT id FROM game_character)";
      executeGuildDelete(connection, sql, guildId);
    }
    if (GuildDao.hasTable(connection, "guild_invitation")
        && GuildDao.hasColumn(connection, "guild_invitation", "guild_id")) {
      String inviteSql = GuildDao.hasColumn(connection, "guild_invitation", "inviter_id")
          ? "DELETE FROM guild_invitation WHERE guild_id=? AND (character_id NOT IN (SELECT id FROM game_character)"
              + " OR inviter_id NOT IN (SELECT id FROM game_character))"
          : "DELETE FROM guild_invitation WHERE guild_id=? AND character_id NOT IN (SELECT id FROM game_character)";
      executeGuildDelete(connection, inviteSql, guildId);
    }
    pruneExpiredSoftDeletedRows(connection, guildId);
  }

  private static void pruneExpiredSoftDeletedRows(Connection connection, long guildId)
      throws SQLException {
    String expired = GuildDao.expiredDeletedPredicate(connection, "");
    if (expired.indexOf('?') < 0) {
      return;
    }
    String nowText = LocalDateTime.now().toString();
    String expiredIds = "SELECT id FROM game_character WHERE " + expired;
    for (String table : List.of("guild_member", "guild_application")) {
      if (!GuildDao.hasTable(connection, table)) {
        continue;
      }
      String sql = "DELETE FROM " + table + " WHERE guild_id=? AND character_id IN ("
          + expiredIds + ")";
      executeGuildDeleteWithTimestamps(connection, sql, guildId, nowText);
    }
    if (!GuildDao.hasTable(connection, "guild_invitation")
        || !GuildDao.hasColumn(connection, "guild_invitation", "guild_id")) {
      return;
    }
    if (GuildDao.hasColumn(connection, "guild_invitation", "inviter_id")) {
      String inviteSql = "DELETE FROM guild_invitation WHERE guild_id=? AND ("
          + "character_id IN (" + expiredIds + ") OR inviter_id IN (" + expiredIds + "))";
      executeGuildDeleteWithTimestamps(connection, inviteSql, guildId, nowText, nowText);
    } else {
      String inviteSql = "DELETE FROM guild_invitation WHERE guild_id=?"
          + " AND character_id IN (" + expiredIds + ")";
      executeGuildDeleteWithTimestamps(connection, inviteSql, guildId, nowText);
    }
  }

  private static void executeGuildDelete(Connection connection, String sql, long guildId)
      throws SQLException {
    try (PreparedStatement delete = connection.prepareStatement(sql)) {
      delete.setLong(1, guildId);
      delete.executeUpdate();
    }
  }

  private static void executeGuildDeleteWithTimestamps(
      Connection connection, String sql, long guildId, String... timestamps) throws SQLException {
    try (PreparedStatement delete = connection.prepareStatement(sql)) {
      delete.setLong(1, guildId);
      for (int index = 0; index < timestamps.length; index++) {
        delete.setString(index + 2, timestamps[index]);
      }
      delete.executeUpdate();
    }
  }

  static GuildDao.Transition reconcile(GuildDao owner, long role) {
    return owner.transaction(connection -> {
      GuildDao.Guild before = GuildDirectory.current(connection, role);
      if (before != null && !before.novice()) {
        pruneOrphanRows(connection, before.oid());
        GuildGovernance.healMasterIfMissing(connection, before);
      }
      Integer level = roleLevel(connection, role);
      if (level == null) {
        GuildDao.Guild after = GuildDirectory.current(connection, role);
        return new GuildDao.Transition(before, after, !Objects.equals(before, after));
      }
      int leaveLevel = GuildDirectory.number(connection, "novice_leave_level");
      int joinLevel = GuildDirectory.number(connection, "novice_join_level");
      if (level >= leaveLevel) {
        leaveNovice(connection, role, before);
      } else if (level >= joinLevel && before == null && !previouslyLeft(connection, role)) {
        if (!joinNovice(connection, role)) {
          return new GuildDao.Transition(before, before, false);
        }
      }
      GuildDao.Guild after = GuildDirectory.current(connection, role);
      return new GuildDao.Transition(before, after, !Objects.equals(before, after));
    });
  }

  private static Integer roleLevel(Connection connection, long role) throws SQLException {
    try (PreparedStatement query = connection.prepareStatement("SELECT level FROM game_character WHERE id=?")) {
      query.setLong(1, role);
      try (ResultSet rows = query.executeQuery()) {
        return rows.next() ? rows.getInt(1) : null;
      }
    }
  }

  private static void leaveNovice(Connection connection, long role, GuildDao.Guild guild) throws Exception {
    if (guild != null && guild.novice()) {
      remove(connection, role);
    }
    try (PreparedStatement mark = connection.prepareStatement(
        "INSERT INTO character_novice_guild VALUES(?,'LEAVED',?) ON CONFLICT(character_id)"
            + " DO UPDATE SET state='LEAVED',updated_at=excluded.updated_at WHERE state<>'LEAVED'")) {
      mark.setLong(1, role);
      mark.setLong(2, now());
      mark.executeUpdate();
    }
  }

  private static boolean previouslyLeft(Connection connection, long role) throws SQLException {
    try (PreparedStatement query = connection.prepareStatement(
        "SELECT state FROM character_novice_guild WHERE character_id=?")) {
      query.setLong(1, role);
      try (ResultSet rows = query.executeQuery()) {
        return rows.next() && rows.getString(1).equals("LEAVED");
      }
    }
  }

  private static boolean joinNovice(Connection connection, long role) throws Exception {
    GuildDao.Guild guild = GuildDirectory.find(connection, 0L, GuildDirectory.rule(connection, "novice_id"));
    if (guild == null) {
      org.slf4j.LoggerFactory.getLogger(GuildDao.class)
          .warn("Configured novice guild missing; enrollment deferred");
      return false;
    }
    insertMember(connection, role, guild, "NORMAL");
    try (PreparedStatement mark = connection.prepareStatement(
        "INSERT OR IGNORE INTO character_novice_guild VALUES(?,'JOINED',?)")) {
      mark.setLong(1, role);
      mark.setLong(2, now());
      mark.executeUpdate();
    }
    return true;
  }

  static GuildDao.Change create(GuildDao owner, long role, String name, String promotion) {
    return owner.transaction(connection -> {
      GuildDao.Guild current = GuildDirectory.current(connection, role);
      if (current != null) {
        return new GuildDao.Change(8, current, role, false);
      }
      int nameError = creationNameError(connection, name);
      if (nameError != 0) {
        return new GuildDao.Change(nameError, null, role, false);
      }
      String cleanPromotion = GuildGovernance.sanitizeText(
          promotion, GuildDirectory.number(connection, "MaxPromotion"), false);
      if (cleanPromotion == null) {
        return new GuildDao.Change(11, null, role, false);
      }
      GuildDao.Guild existing = GuildDirectory.find(connection, 0L, name);
      if (existing != null && !existing.novice()) {
        existing = GuildGovernance.healMasterIfMissing(connection, existing);
      }
      if (existing != null) {
        return new GuildDao.Change(4, null, role, false);
      }
      CreationFunds funds = creationFunds(connection, role);
      if (funds == null) {
        return new GuildDao.Change(1, null, role, false);
      }
      if (funds.level() < GuildDirectory.number(connection, "GuildCreatableLevel")) {
        return new GuildDao.Change(6, null, role, false);
      }
      long cost = GuildDirectory.number(connection, "CostToCreateGuild");
      if (funds.gold() < cost) {
        return new GuildDao.Change(5, null, role, false);
      }
      debitCreation(connection, role, funds.gold(), cost);
      GuildDao.Guild guild = insertGuild(connection, role, name, cleanPromotion);
      insertMember(connection, role, guild, "MASTER");
      if (UnifiedGameLedgerRepository.enabled() && cost > 0) {
        GuildGoldJournal.record(connection, role, guild.oid(), funds.gold(), cost);
      }
      return new GuildDao.Change(0, guild, role, true);
    });
  }

  private static int creationNameError(Connection db, String name) throws Exception {
    if (name == null || name.isBlank() || !name.equals(name.strip())
        || name.codePoints().anyMatch(codePoint -> !Character.isLetterOrDigit(codePoint))) {
      return 3;
    }
    if (name.length() > GuildDirectory.number(db, "MaxGuildIdLength")) {
      return 10;
    }
    return 0;
  }

  private record CreationFunds(int level, long gold) {}

  private static CreationFunds creationFunds(Connection db, long role) throws SQLException {
    try (var query = db.prepareStatement("SELECT level,gold FROM game_character WHERE id=?")) {
      query.setLong(1, role);
      try (var rows = query.executeQuery()) {
        return rows.next() ? new CreationFunds(rows.getInt(1), rows.getLong(2)) : null;
      }
    }
  }

  private static void debitCreation(Connection db, long role, long before, long cost)
      throws SQLException {
    try (var update = db.prepareStatement("UPDATE game_character SET gold=gold-? WHERE id=? AND gold>=?")) {
      update.setLong(1, cost);
      update.setLong(2, role);
      update.setLong(3, cost);
      if (update.executeUpdate() != 1) {
        throw new SQLException("Guild creation fee was not debited");
      }
    }
    CreationFunds after = creationFunds(db, role);
    if (after == null || after.gold() != Math.subtractExact(before, cost)) {
      throw new SQLException("Guild creation fee balance differs");
    }
  }

  private static GuildDao.Guild insertGuild(Connection db, long role, String name, String promotion)
      throws Exception {
    int capacity = GuildDirectory.number(db, "DefaultMaxGuildMember");
    try (var insert = db.prepareStatement(
        "INSERT INTO game_guild(guild_id,promotion,master_character_id,capacity) VALUES(?,?,?,?)")) {
      insert.setString(1, name);
      insert.setString(2, promotion);
      insert.setLong(3, role);
      insert.setInt(4, capacity);
      if (insert.executeUpdate() != 1) {
        throw new SQLException("Ordinary guild was not created");
      }
    }
    GuildDao.Guild guild = GuildDirectory.find(db, 0L, name);
    if (guild == null || !promotion.equals(guild.promotion())
        || guild.master() != role || guild.capacity() != capacity) {
      throw new SQLException("Created guild differs from the request");
    }
    return guild;
  }

  static GuildDao.Change apply(
      GuildDao owner, long applyId, long inputApplyId, String applyKey, String inputApplyKey) {
    return owner.transaction(
        connection -> {
          GuildDao.Guild currentGuild = GuildDirectory.find(connection, inputApplyId, applyKey);
          if (currentGuild == null || currentGuild.novice() || currentGuild.hidden()) {
            return new GuildDao.Change(1, currentGuild, applyId, false);
          }
          if (!applyKey.isBlank() && !currentGuild.id().equals(applyKey)) {
            return new GuildDao.Change(1, currentGuild, applyId, false);
          }
          pruneOrphanRows(connection, currentGuild.oid());
          currentGuild = GuildGovernance.healMasterIfMissing(connection, currentGuild);
          if (currentGuild == null) {
            return new GuildDao.Change(1, null, applyId, false);
          }
          if (GuildDirectory.current(connection, applyId) != null) {
            return new GuildDao.Change(3, currentGuild, applyId, false);
          }
          int maxMemo = GuildTextPolicy.maxApplicationMemo(connection);
          String sanitizedMemo = GuildGovernance.sanitizeText(inputApplyKey, maxMemo, false);
          if (sanitizedMemo == null || !GuildTextPolicy.isValid(sanitizedMemo, maxMemo)) {
            return new GuildDao.Change(1, currentGuild, applyId, false);
          }
          if (count(connection, "guild_member", currentGuild.oid()) >= currentGuild.capacity()) {
            return new GuildDao.Change(6, currentGuild, applyId, false);
          }
          String existingMemo = existingApplicationMemo(connection, currentGuild.oid(), applyId);
          if (existingMemo != null && existingMemo.equals(sanitizedMemo)) {
            return new GuildDao.Change(0, currentGuild, applyId, false);
          }
          if (existingMemo == null
              && count(connection, "guild_application", currentGuild.oid())
                  >= GuildDirectory.number(connection, "MaxApplicantCount")) {
            return new GuildDao.Change(4, currentGuild, applyId, false);
          }
          try (PreparedStatement insertGuildApplication =
              connection.prepareStatement(
                  "INSERT INTO guild_application VALUES(?,?,?,?) ON CONFLICT(guild_id,character_id) DO UPDATE SET memo=excluded.memo")) {
            insertGuildApplication.setLong(1, currentGuild.oid());
            insertGuildApplication.setLong(2, applyId);
            insertGuildApplication.setString(3, sanitizedMemo);
            insertGuildApplication.setLong(4, now());
            if (insertGuildApplication.executeUpdate() != 1) {
              throw new SQLException("Guild application was not saved");
            }
          }
          verifyApplicationMemo(connection, currentGuild.oid(), applyId, sanitizedMemo);
          return new GuildDao.Change(0, currentGuild, applyId, true);
        });
  }

  private static String existingApplicationMemo(Connection db, long guild, long role)
      throws SQLException {
    String sql = "SELECT memo FROM guild_application WHERE guild_id=? AND character_id=?";
    try (var query = db.prepareStatement(sql)) {
      query.setLong(1, guild);
      query.setLong(2, role);
      try (var rows = query.executeQuery()) {
        return rows.next() ? Objects.toString(rows.getString(1), "") : null;
      }
    }
  }

  private static void verifyApplicationMemo(Connection db, long guild, long role, String memo)
      throws SQLException {
    String sql = "SELECT memo FROM guild_application WHERE guild_id=? AND character_id=?";
    try (var query = db.prepareStatement(sql)) {
      query.setLong(1, guild);
      query.setLong(2, role);
      try (var rows = query.executeQuery()) {
        if (!rows.next() || !Objects.equals(memo, rows.getString(1))) {
          throw new SQLException("Saved guild application differs from the request");
        }
      }
    }
  }

  static int count(Connection connection, String countKey, long countId) throws Exception {
    boolean hasCharacterTable = GuildDao.hasTable(connection, "game_character");
    String occupying = hasCharacterTable ? GuildDao.occupyingPredicate(connection, "ch") : null;
    String sql = hasCharacterTable
        ? "SELECT count(*) FROM " + countKey + " t JOIN game_character ch ON ch.id=t.character_id"
            + " WHERE t.guild_id=? AND " + occupying
        : "SELECT count(*) FROM " + countKey + " t WHERE t.guild_id=?";
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setLong(1, countId);
      if (occupying != null && occupying.indexOf('?') >= 0) {
        statement.setString(2, LocalDateTime.now().toString());
      }
      try (ResultSet rows = statement.executeQuery()) {
        rows.next();
        return rows.getInt(1);
      }
    }
  }

  static String grade(Connection connection, long gradeId, long inputGradeId) throws Exception {
    String text;
    try (PreparedStatement findGuildMember =
        connection.prepareStatement(
            "SELECT grade FROM guild_member WHERE character_id=? AND guild_id=?")) {
      findGuildMember.setLong(1, gradeId);
      findGuildMember.setLong(2, inputGradeId);

      try (ResultSet rows = findGuildMember.executeQuery()) {
        text = rows.next() ? rows.getString(1) : "";
      }
    }

    return text;
  }

  static GuildDao.Change approve(
      GuildDao owner, long approveId, String approveKey, long inputApproveId, boolean enabled) {
    return owner.transaction(
        connection -> {
          GuildDao.Guild currentGuild = GuildDirectory.find(connection, 0L, approveKey);
          if (!(currentGuild != null && !currentGuild.novice())) {
            return new GuildDao.Change(1, currentGuild, 0L, false);
          }
          pruneOrphanRows(connection, currentGuild.oid());
          currentGuild = GuildGovernance.healMasterIfMissing(connection, currentGuild);
          if (currentGuild == null) {
            return new GuildDao.Change(1, null, 0L, false);
          }

          String approverGrade = grade(connection, approveId, currentGuild.oid());
          if (!GuildGovernance.hasAuthority(
              connection, currentGuild.oid(), approverGrade, "RECRUIT", true)) {
            return new GuildDao.Change(5, currentGuild, 0L, false);
          }
          long identifier = 0L;

          String findApplicationSql = GuildDao.hasTable(connection, "game_character")
              ? "SELECT a.character_id FROM guild_application a"
                  + " JOIN game_character ch ON ch.id=a.character_id"
                  + " LEFT JOIN character_protocol_identity ri ON ri.character_id=a.character_id"
                  + " WHERE a.guild_id=? AND COALESCE(ri.player_serial,a.character_id)=? AND "
                  + GuildDao.alivePredicate(connection, "ch")
              : "SELECT a.character_id FROM guild_application a"
                  + " LEFT JOIN character_protocol_identity ri ON ri.character_id=a.character_id"
                  + " WHERE a.guild_id=? AND COALESCE(ri.player_serial,a.character_id)=?";
          try (PreparedStatement findGuildApplication =
              connection.prepareStatement(findApplicationSql)) {
            findGuildApplication.setLong(1, currentGuild.oid());
            findGuildApplication.setLong(2, inputApproveId);

            try (ResultSet rows = findGuildApplication.executeQuery()) {
              if (rows.next()) {
                identifier = rows.getLong(1);
              }
            }
          }

          if (identifier == 0L) {
            return new GuildDao.Change(2, currentGuild, 0L, false);
          }
          if (enabled && GuildDirectory.current(connection, identifier) != null) {
            return new GuildDao.Change(3, currentGuild, identifier, false);
          }
          if (enabled
              && count(connection, "guild_member", currentGuild.oid()) >= currentGuild.capacity()) {
            return new GuildDao.Change(6, currentGuild, identifier, false);
          }
          if (enabled) {
            insertMember(connection, identifier, currentGuild, "NORMAL");
          } else {
            try (PreparedStatement deleteGuildApplication =
                connection.prepareStatement(
                    "DELETE FROM guild_application WHERE guild_id=? AND character_id=?")) {
              deleteGuildApplication.setLong(1, currentGuild.oid());
              deleteGuildApplication.setLong(2, identifier);
              if (deleteGuildApplication.executeUpdate() != 1) {
                throw new SQLException("Guild application rejection did not delete the request");
              }
            }
            requireApplicationAbsent(connection, currentGuild.oid(), identifier);
          }

          return new GuildDao.Change(0, currentGuild, identifier, true);
        });
  }

  private static void requireApplicationAbsent(Connection connection, long guild, long role)
      throws SQLException {
    try (PreparedStatement query = connection.prepareStatement(
        "SELECT 1 FROM guild_application WHERE guild_id=? AND character_id=?")) {
      query.setLong(1, guild);
      query.setLong(2, role);
      try (ResultSet rows = query.executeQuery()) {
        if (rows.next()) {
          throw new SQLException("Rejected guild application still exists");
        }
      }
    }
  }
}
