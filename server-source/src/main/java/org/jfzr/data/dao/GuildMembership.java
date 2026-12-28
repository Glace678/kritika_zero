// 【模块职责】处理加入、创建、登记、批准与原版新手公会归属。
// 【上游入口与下游输出】同一原版业务接口读取原有 SQLite 表；不改变表结构、返回码或客户端协议。
// 【线程模型与不变量】沿用每次调用的数据库连接和事务边界，不能越过角色与账号归属。
// 【安全修改指南（供人类与轻量 AI 阅读）】改结算或查询同时检查成功、拒绝和回滚路径，不使用真实存档。
package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Instant;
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
        throw new java.sql.SQLException("Guild membership was not removed");
      }
    }
    try (PreparedStatement check = connection.prepareStatement(
        "SELECT 1 FROM guild_member WHERE character_id=?")) {
      check.setLong(1, removeId);
      try (ResultSet rows = check.executeQuery()) {
        if (rows.next()) {
          throw new java.sql.SQLException("Guild membership still exists after removal");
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
      insertGuildMember.executeUpdate();
    }

    clearPending(connection, insertMemberId);
  }

  static GuildDao.Transition reconcile(GuildDao owner, long reconcileId) {
    return owner.transaction(
        connection -> {
          GuildDao.Guild currentGuild = GuildDirectory.current(connection, reconcileId);

          int currentNumber;
          try (PreparedStatement findGameCharacter =
              connection.prepareStatement("SELECT level FROM game_character WHERE id=?")) {
            findGameCharacter.setLong(1, reconcileId);

            try (ResultSet rows = findGameCharacter.executeQuery()) {
              if (!rows.next()) {
                return new GuildDao.Transition(currentGuild, currentGuild, false);
              }

              currentNumber = rows.getInt(1);
            }
          }

          int localNumber = GuildDirectory.number(connection, "novice_leave_level");
          int number2 = GuildDirectory.number(connection, "novice_join_level");
          if (currentNumber >= localNumber) {
            if (currentGuild != null && currentGuild.novice()) {
              remove(connection, reconcileId);
            }

            try (PreparedStatement insertCharacterNoviceGuild =
                connection.prepareStatement(
                    "INSERT INTO character_novice_guild VALUES(?,'LEAVED',?) ON CONFLICT(character_id) DO UPDATE SET state='LEAVED',updated_at=excluded.updated_at WHERE state<>'LEAVED'")) {
              insertCharacterNoviceGuild.setLong(1, reconcileId);
              insertCharacterNoviceGuild.setLong(2, now());
              insertCharacterNoviceGuild.executeUpdate();
            }
          } else if (currentNumber >= number2 && currentGuild == null) {
            boolean enabled = false;

            try (PreparedStatement findCharacterNoviceGuild =
                connection.prepareStatement(
                    "SELECT state FROM character_novice_guild WHERE character_id=?")) {
              findCharacterNoviceGuild.setLong(1, reconcileId);

              try (ResultSet currentRows = findCharacterNoviceGuild.executeQuery()) {
                enabled = currentRows.next() && currentRows.getString(1).equals("LEAVED");
              }
            }

            if (!enabled) {
              GuildDao.Guild localGuild =
                  GuildDirectory.find(connection, 0L, GuildDirectory.rule(connection, "novice_id"));
              if (localGuild == null) {
                org.slf4j.LoggerFactory.getLogger(GuildDao.class)
                    .warn("Configured novice guild missing; enrollment deferred");
                return new GuildDao.Transition(currentGuild, currentGuild, false);
              }
              insertMember(connection, reconcileId, localGuild, "NORMAL");

              try (PreparedStatement currentInsertCharacterNoviceGuild =
                  connection.prepareStatement(
                      "INSERT OR IGNORE INTO character_novice_guild VALUES(?,'JOINED',?)")) {
                currentInsertCharacterNoviceGuild.setLong(1, reconcileId);
                currentInsertCharacterNoviceGuild.setLong(2, now());
                currentInsertCharacterNoviceGuild.executeUpdate();
              }
            }
          }

          GuildDao.Guild guild2 = GuildDirectory.current(connection, reconcileId);
          return new GuildDao.Transition(
              currentGuild, guild2, !Objects.equals(currentGuild, guild2));
        });
  }

  static GuildDao.Change create(
      GuildDao owner, long createId, String createKey, String inputCreateKey) {
    return owner.transaction(
        connection -> {
          GuildDao.Guild currentGuild = GuildDirectory.current(connection, createId);
          if (currentGuild != null) {
            return new GuildDao.Change(8, currentGuild, createId, false);
          }
          if (createKey == null
              || createKey.isBlank()
              || !createKey.equals(createKey.strip())
              || createKey
                  .codePoints()
                  .anyMatch(createIndex -> !Character.isLetterOrDigit(createIndex))) {
            return new GuildDao.Change(3, null, createId, false);
          }
          if (createKey.length() > GuildDirectory.number(connection, "MaxGuildIdLength")) {
            return new GuildDao.Change(10, null, createId, false);
          }
          if (inputCreateKey.length() > GuildDirectory.number(connection, "MaxPromotion")) {
            return new GuildDao.Change(11, null, createId, false);
          }
          if (GuildDirectory.find(connection, 0L, createKey) != null) {
            return new GuildDao.Change(4, null, createId, false);
          }
          int currentNumber;
          long identifier;
          try (PreparedStatement findGameCharacter =
              connection.prepareStatement("SELECT level,gold FROM game_character WHERE id=?")) {
            findGameCharacter.setLong(1, createId);

            try (ResultSet rows = findGameCharacter.executeQuery()) {
              if (!rows.next()) {
                return new GuildDao.Change(1, null, createId, false);
              }

              currentNumber = rows.getInt(1);
              identifier = rows.getLong(2);
            }
          }

          if (currentNumber < GuildDirectory.number(connection, "GuildCreatableLevel")) {
            return new GuildDao.Change(6, null, createId, false);
          }

          long localNumber = (long) GuildDirectory.number(connection, "CostToCreateGuild");
          if (identifier < localNumber) {
            return new GuildDao.Change(5, null, createId, false);
          }
          try (PreparedStatement updateGameCharacter =
              connection.prepareStatement(
                  "UPDATE game_character SET gold=gold-? WHERE id=? AND gold>=?")) {
            updateGameCharacter.setLong(1, localNumber);
            updateGameCharacter.setLong(2, createId);
            updateGameCharacter.setLong(3, localNumber);
            if (updateGameCharacter.executeUpdate() != 1) {
              throw new IllegalStateException("Guild create gold changed");
            }
          }

          try (PreparedStatement insertGameGuild =
              connection.prepareStatement(
                  "INSERT INTO game_guild(guild_id,promotion,master_character_id,capacity) VALUES(?,?,?,?)")) {
            insertGameGuild.setString(1, createKey);
            insertGameGuild.setString(2, inputCreateKey);
            insertGameGuild.setLong(3, createId);
            insertGameGuild.setInt(4, GuildDirectory.number(connection, "DefaultMaxGuildMember"));
            insertGameGuild.executeUpdate();
          }

          GuildDao.Guild localGuild = GuildDirectory.find(connection, 0L, createKey);
          insertMember(connection, createId, localGuild, "MASTER");
          if (owner.db.solo().enabled()
              && UnifiedGameLedgerRepository.enabled()
              && localNumber > 0) {
            GuildGoldJournal.record(
                connection, createId, localGuild.oid(), identifier, localNumber);
          }
          return new GuildDao.Change(0, localGuild, createId, true);
        });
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
          if (GuildDirectory.current(connection, applyId) != null) {
            return new GuildDao.Change(3, currentGuild, applyId, false);
          }
          if (count(connection, "guild_member", currentGuild.oid()) >= currentGuild.capacity()) {
            return new GuildDao.Change(6, currentGuild, applyId, false);
          }
          if (count(connection, "guild_application", currentGuild.oid())
              >= GuildDirectory.number(connection, "MaxApplicantCount")) {
            return new GuildDao.Change(4, currentGuild, applyId, false);
          }
          try (PreparedStatement insertGuildApplication =
              connection.prepareStatement(
                  "INSERT INTO guild_application VALUES(?,?,?,?) ON CONFLICT(guild_id,character_id) DO UPDATE SET memo=excluded.memo")) {
            insertGuildApplication.setLong(1, currentGuild.oid());
            insertGuildApplication.setLong(2, applyId);
            insertGuildApplication.setString(3, inputApplyKey);
            insertGuildApplication.setLong(4, now());
            insertGuildApplication.executeUpdate();
          }

          return new GuildDao.Change(0, currentGuild, applyId, true);
        });
  }

  static int count(Connection connection, String countKey, long countId) throws Exception {
    int currentNumber;
    try (PreparedStatement statement =
        connection.prepareStatement("SELECT count(*) FROM " + countKey + " WHERE guild_id=?")) {
      statement.setLong(1, countId);

      try (ResultSet rows = statement.executeQuery()) {
        rows.next();
        currentNumber = rows.getInt(1);
      }
    }

    return currentNumber;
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

          if (!List.of("MASTER", "MANAGER")
              .contains(grade(connection, approveId, currentGuild.oid()))) {
            return new GuildDao.Change(5, currentGuild, 0L, false);
          }
          long identifier = 0L;

          try (PreparedStatement findGuildApplication =
              connection.prepareStatement(
                  "SELECT a.character_id FROM guild_application a LEFT JOIN character_protocol_identity ri ON ri.character_id=a.character_id WHERE a.guild_id=? AND COALESCE(ri.player_serial,a.character_id)=?")) {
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
              deleteGuildApplication.executeUpdate();
            }
          }

          return new GuildDao.Change(0, currentGuild, identifier, true);
        });
  }
}
