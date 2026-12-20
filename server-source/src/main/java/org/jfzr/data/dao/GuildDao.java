/*
 * 【模块职责】管理公会规则、成员、申请与公会状态变更。
 * 【上游入口与下游输出】GuildHandler 发起事务，GuildSync 读取成员和公会展示状态。
 * 【线程模型与不变量】变更经 DAO 事务提交或回滚，成员身份与角色键绑定。
 * 【安全修改指南（供人类与轻量 AI 阅读）】用虚拟公会测试权限不足、申请过期或成员变更；不写真实公会。
 */
package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.jfzr.data.Database;
import org.jfzr.economy.zenith.GuildGoldJournal;
import org.jfzr.economy.zenith.UnifiedGameLedgerRepository;

public final class GuildDao {
  private final Database db;

  public GuildDao(Database inputDb) {
    this.db = inputDb;
  }

  private <T> T transaction(GuildDao.Work<T> work) {
    try {
      Object currentValue;
      try (Connection connection = this.db.open();
          org.jfzr.feature.WriteTxn tx = new org.jfzr.feature.WriteTxn(connection)) {
        try {
          Object currentRun = work.run(connection);
          tx.commit();
          currentValue = currentRun;
        } catch (Exception failure) {
          tx.rollback();
          throw failure;
        }
      }

      return (T) currentValue;
    } catch (Exception currentFailure) {
      throw new IllegalStateException("Guild transaction failed", currentFailure);
    }
  }

  public String rule(String ruleKey) {
    try {
      String text;
      try (Connection connection = this.db.open()) {
        text = rule(connection, ruleKey);
      }

      return text;
    } catch (Exception failure) {
      throw new IllegalStateException(failure);
    }
  }

  private static String rule(Connection connection, String ruleKey) throws Exception {
    try (PreparedStatement findGuildRule =
        connection.prepareStatement("SELECT value FROM guild_rule WHERE key=?")) {
      findGuildRule.setString(1, ruleKey);

      try (ResultSet rows = findGuildRule.executeQuery()) {
        if (rows.next()) {
          return rows.getString(1);
        }
      }
    }

    throw new IllegalStateException("Missing guild rule " + ruleKey);
  }

  private static int number(Connection connection, String numberKey) throws Exception {
    return Integer.parseInt(rule(connection, numberKey));
  }

  public GuildDao.Guild current(long currentId) {
    try {
      GuildDao.Guild currentGuild;
      try (Connection connection = this.db.open()) {
        currentGuild = current(connection, currentId);
      }

      return currentGuild;
    } catch (Exception failure) {
      throw new IllegalStateException(failure);
    }
  }

  private static GuildDao.Guild current(Connection connection, long currentId) throws Exception {
    GuildDao.Guild currentGuild;
    try (PreparedStatement findGameGuild =
        connection.prepareStatement(
            "SELECT g.* FROM game_guild g JOIN guild_member m ON m.guild_id=g.id WHERE m.character_id=?")) {
      findGameGuild.setLong(1, currentId);

      try (ResultSet rows = findGameGuild.executeQuery()) {
        currentGuild = rows.next() ? read(rows) : null;
      }
    }

    return currentGuild;
  }

  public GuildDao.Guild find(long findId, String findKey) {
    try {
      GuildDao.Guild currentGuild;
      try (Connection connection = this.db.open()) {
        currentGuild = find(connection, findId, findKey);
      }

      return currentGuild;
    } catch (Exception failure) {
      throw new IllegalStateException(failure);
    }
  }

  private static GuildDao.Guild find(Connection connection, long findId, String findKey)
      throws Exception {
    GuildDao.Guild currentGuild;
    try (PreparedStatement findGameGuild =
        connection.prepareStatement(
            "SELECT * FROM game_guild WHERE " + (findId > 0L ? "id=?" : "guild_id=?"))) {
      if (findId > 0L) {
        findGameGuild.setLong(1, findId);
      } else {
        findGameGuild.setString(1, findKey);
      }

      try (ResultSet rows = findGameGuild.executeQuery()) {
        currentGuild = rows.next() ? read(rows) : null;
      }
    }

    return currentGuild;
  }

  private static GuildDao.Guild read(ResultSet rows) throws Exception {
    return new GuildDao.Guild(
        rows.getLong("id"),
        rows.getString("guild_id"),
        rows.getString("promotion"),
        rows.getLong("master_character_id"),
        rows.getInt("level"),
        rows.getInt("capacity"),
        rows.getInt("novice") != 0,
        rows.getInt("hidden") != 0,
        rows.getString("notice_title"),
        rows.getString("notice_content"),
        rows.getString("notice_writer"),
        rows.getLong("notice_time"));
  }

  private static long now() {
    return Instant.now().getEpochSecond();
  }

  private static void remove(Connection connection, long removeId) throws Exception {
    try (PreparedStatement deleteGuildMember =
        connection.prepareStatement("DELETE FROM guild_member WHERE character_id=?")) {
      deleteGuildMember.setLong(1, removeId);
      deleteGuildMember.executeUpdate();
    }
  }

  private static void clearPending(Connection connection, long clearPendingId) throws Exception {
    for (String text : List.of("guild_application", "guild_invitation")) {
      try (PreparedStatement statement =
          connection.prepareStatement("DELETE FROM " + text + " WHERE character_id=?")) {
        statement.setLong(1, clearPendingId);
        statement.executeUpdate();
      }
    }
  }

  private static void insertMember(
      Connection connection, long insertMemberId, GuildDao.Guild inputGuild, String insertMemberKey)
      throws Exception {
    try (PreparedStatement insertGuildMember =
        connection.prepareStatement(
            "INSERT INTO guild_member(character_id,guild_id,grade,joined_at) VALUES(?,?,?,?)")) {
      insertGuildMember.setLong(1, insertMemberId);
      insertGuildMember.setLong(2, inputGuild.oid);
      insertGuildMember.setString(3, insertMemberKey);
      insertGuildMember.setLong(4, now());
      insertGuildMember.executeUpdate();
    }

    clearPending(connection, insertMemberId);
  }

  public GuildDao.Transition reconcile(long reconcileId) {
    return this.transaction(
        connection -> {
          GuildDao.Guild currentGuild = current(connection, reconcileId);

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

          int localNumber = number(connection, "novice_leave_level");
          int number2 = number(connection, "novice_join_level");
          if (currentNumber >= localNumber) {
            if (currentGuild != null && currentGuild.novice) {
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
              GuildDao.Guild localGuild = find(connection, 0L, rule(connection, "novice_id"));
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

          GuildDao.Guild guild2 = current(connection, reconcileId);
          return new GuildDao.Transition(
              currentGuild, guild2, !Objects.equals(currentGuild, guild2));
        });
  }

  public List<GuildDao.Guild> search(
      String searchKey,
      int searchIndex,
      int inputSearchIndex,
      int localSearchIndex,
      int searchIndex2) {
    try (Connection connection = this.db.open()) {
      ArrayList entries;

      String searchColumn;
      if (searchIndex == 1) {
        searchColumn = "g.promotion";
      } else {
        if (searchIndex == 2) {
          searchColumn = "COALESCE(ch.name,'')";
        } else {
          searchColumn = "g.guild_id";
        }
      }
      try (PreparedStatement findGameGuild =
          connection.prepareStatement(
              "SELECT g.* FROM game_guild g LEFT JOIN game_character ch ON ch.id=g.master_character_id WHERE g.hidden=0 AND g.novice=0 AND g.level>=? AND (?<=0 OR g.level<=?) AND "
                  + (searchColumn)
                  + " LIKE ? ORDER BY "
                  + switch (searchIndex2) {
                    case 1 -> "g.guild_id DESC";
                    case 2 -> "COALESCE(ch.name,'') ASC";
                    case 3 -> "COALESCE(ch.name,'') DESC";
                    case 4 -> "g.level ASC";
                    case 5 -> "g.level DESC";
                    case 6 -> "(SELECT count(*) FROM guild_member WHERE guild_id=g.id) ASC";
                    case 7 -> "(SELECT count(*) FROM guild_member WHERE guild_id=g.id) DESC";
                    default -> "g.guild_id ASC";
                  })) {
        findGameGuild.setInt(1, Math.max(0, inputSearchIndex));
        findGameGuild.setInt(2, localSearchIndex);
        findGameGuild.setInt(3, localSearchIndex);
        findGameGuild.setString(4, "%" + Objects.toString(searchKey, "") + "%");
        ArrayList currentEntries = new ArrayList();

        try (ResultSet rows = findGameGuild.executeQuery()) {
          while (rows.next()) {
            currentEntries.add(read(rows));
          }
        }

        entries = currentEntries;
      }

      return entries;
    } catch (Exception failure) {
      throw new IllegalStateException(failure);
    }
  }

  public List<GuildDao.Member> members(long membersId) {
    try {
      ArrayList entries;
      try (Connection connection = this.db.open();
          PreparedStatement findGuildMember =
              connection.prepareStatement(
                  "SELECT m.*,ch.name,ch.level,ci.Id AS class_code,COALESCE(ri.player_serial,ch.id) AS oid_player FROM guild_member m JOIN game_character ch ON ch.id=m.character_id LEFT JOIN ClassInfo ci ON CAST(ci.ClassType AS INTEGER)=ch.class_id LEFT JOIN character_protocol_identity ri ON ri.character_id=ch.id WHERE m.guild_id=? GROUP BY ch.id ORDER BY CASE m.grade WHEN 'MASTER' THEN 0 WHEN 'MANAGER' THEN 1 ELSE 2 END,ch.id"); ) {
        findGuildMember.setLong(1, membersId);
        ArrayList currentEntries = new ArrayList();

        try (ResultSet rows = findGuildMember.executeQuery()) {
          while (rows.next()) {
            currentEntries.add(
                new GuildDao.Member(
                    rows.getLong("character_id"),
                    rows.getLong("guild_id"),
                    rows.getString("name"),
                    rows.getInt("level"),
                    rows.getString("class_code"),
                    rows.getString("grade"),
                    rows.getString("title"),
                    rows.getString("memo"),
                    rows.getLong("joined_at"),
                    rows.getLong("contribution"),
                    rows.getLong("coin"),
                    rows.getLong("oid_player")));
          }
        }

        entries = currentEntries;
      }

      return entries;
    } catch (Exception failure) {
      throw new IllegalStateException("Guild members read failed", failure);
    }
  }

  public List<GuildDao.Applicant> applicants(long applicantsId) {
    try {
      ArrayList entries;
      try (Connection connection = this.db.open();
          PreparedStatement findGuildApplication =
              connection.prepareStatement(
                  "SELECT a.character_id,ch.name,ch.level,ci.Id AS class_code,a.memo,COALESCE(ri.player_serial,ch.id) AS oid_player FROM guild_application a JOIN game_character ch ON ch.id=a.character_id LEFT JOIN ClassInfo ci ON CAST(ci.ClassType AS INTEGER)=ch.class_id LEFT JOIN character_protocol_identity ri ON ri.character_id=ch.id WHERE a.guild_id=? GROUP BY ch.id ORDER BY a.created_at,ch.id"); ) {
        findGuildApplication.setLong(1, applicantsId);
        ArrayList currentEntries = new ArrayList();

        try (ResultSet rows = findGuildApplication.executeQuery()) {
          while (rows.next()) {
            currentEntries.add(
                new GuildDao.Applicant(
                    rows.getLong(1),
                    rows.getString(2),
                    rows.getString(4),
                    rows.getInt(3),
                    rows.getString(5),
                    rows.getLong(6)));
          }
        }

        entries = currentEntries;
      }

      return entries;
    } catch (Exception failure) {
      throw new IllegalStateException(failure);
    }
  }

  public GuildDao.Change create(long createId, String createKey, String inputCreateKey) {
    return this.transaction(
        connection -> {
          GuildDao.Guild currentGuild = current(connection, createId);
          if (currentGuild != null) {
            return new GuildDao.Change(8, currentGuild, createId, false);
          } else if (createKey == null
              || createKey.isBlank()
              || !createKey.equals(createKey.strip())
              || createKey
                  .codePoints()
                  .anyMatch(createIndex -> !Character.isLetterOrDigit(createIndex))) {
            return new GuildDao.Change(3, null, createId, false);
          } else if (createKey.length() > number(connection, "MaxGuildIdLength")) {
            return new GuildDao.Change(10, null, createId, false);
          } else if (inputCreateKey.length() > number(connection, "MaxPromotion")) {
            return new GuildDao.Change(11, null, createId, false);
          } else if (find(connection, 0L, createKey) != null) {
            return new GuildDao.Change(4, null, createId, false);
          } else {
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

            if (currentNumber < number(connection, "GuildCreatableLevel")) {
              return new GuildDao.Change(6, null, createId, false);
            }

            long localNumber = (long) number(connection, "CostToCreateGuild");
            if (identifier < localNumber) {
              return new GuildDao.Change(5, null, createId, false);
            } else {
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
                insertGameGuild.setInt(4, number(connection, "DefaultMaxGuildMember"));
                insertGameGuild.executeUpdate();
              }

              GuildDao.Guild localGuild = find(connection, 0L, createKey);
              insertMember(connection, createId, localGuild, "MASTER");
              if (db.solo().enabled() && UnifiedGameLedgerRepository.enabled() && localNumber > 0) {
                GuildGoldJournal.record(connection, createId, localGuild.oid(), identifier, localNumber);
              }
              return new GuildDao.Change(0, localGuild, createId, true);
            }
          }
        });
  }

  public int available(long availableId, String availableKey) {
    GuildDao.Guild currentGuild = this.find(0L, availableKey);
    GuildDao.Guild localGuild = this.current(availableId);
    if (currentGuild == null || currentGuild.novice) {
      return 1;
    } else {
      if (localGuild != null) {
        return 3;
      } else {
        if (this.members(currentGuild.oid).size() >= currentGuild.capacity) {
          return 6;
        } else {
          return 0;
        }
      }
    }
  }

  public GuildDao.Change apply(
      long applyId, long inputApplyId, String applyKey, String inputApplyKey) {
    return this.transaction(
        connection -> {
          GuildDao.Guild currentGuild = find(connection, inputApplyId, applyKey);
          if (currentGuild == null || currentGuild.novice || currentGuild.hidden) {
            return new GuildDao.Change(1, currentGuild, applyId, false);
          } else if (!applyKey.isBlank() && !currentGuild.id.equals(applyKey)) {
            return new GuildDao.Change(1, currentGuild, applyId, false);
          } else if (current(connection, applyId) != null) {
            return new GuildDao.Change(3, currentGuild, applyId, false);
          } else if (count(connection, "guild_member", currentGuild.oid) >= currentGuild.capacity) {
            return new GuildDao.Change(6, currentGuild, applyId, false);
          } else if (count(connection, "guild_application", currentGuild.oid)
              >= number(connection, "MaxApplicantCount")) {
            return new GuildDao.Change(4, currentGuild, applyId, false);
          } else {
            try (PreparedStatement insertGuildApplication =
                connection.prepareStatement(
                    "INSERT INTO guild_application VALUES(?,?,?,?) ON CONFLICT(guild_id,character_id) DO UPDATE SET memo=excluded.memo")) {
              insertGuildApplication.setLong(1, currentGuild.oid);
              insertGuildApplication.setLong(2, applyId);
              insertGuildApplication.setString(3, inputApplyKey);
              insertGuildApplication.setLong(4, now());
              insertGuildApplication.executeUpdate();
            }

            return new GuildDao.Change(0, currentGuild, applyId, true);
          }
        });
  }

  private static int count(Connection connection, String countKey, long countId) throws Exception {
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

  private static String grade(Connection connection, long gradeId, long inputGradeId)
      throws Exception {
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

  public GuildDao.Change approve(
      long approveId, String approveKey, long inputApproveId, boolean enabled) {
    return this.transaction(
        connection -> {
          GuildDao.Guild currentGuild = find(connection, 0L, approveKey);
          if (!(currentGuild != null && !currentGuild.novice)) {
            return new GuildDao.Change(1, currentGuild, 0L, false);
          }

          if (!List.of("MASTER", "MANAGER")
              .contains(grade(connection, approveId, currentGuild.oid))) {
            return new GuildDao.Change(5, currentGuild, 0L, false);
          } else {
            long identifier = 0L;

            try (PreparedStatement findGuildApplication =
                connection.prepareStatement(
                    "SELECT a.character_id FROM guild_application a LEFT JOIN character_protocol_identity ri ON ri.character_id=a.character_id WHERE a.guild_id=? AND COALESCE(ri.player_serial,a.character_id)=?")) {
              findGuildApplication.setLong(1, currentGuild.oid);
              findGuildApplication.setLong(2, inputApproveId);

              try (ResultSet rows = findGuildApplication.executeQuery()) {
                if (rows.next()) {
                  identifier = rows.getLong(1);
                }
              }
            }

            if (identifier == 0L) {
              return new GuildDao.Change(2, currentGuild, 0L, false);
            } else if (enabled && current(connection, identifier) != null) {
              return new GuildDao.Change(3, currentGuild, identifier, false);
            } else if (enabled
                && count(connection, "guild_member", currentGuild.oid) >= currentGuild.capacity) {
              return new GuildDao.Change(6, currentGuild, identifier, false);
            } else {
              if (enabled) {
                insertMember(connection, identifier, currentGuild, "NORMAL");
              } else {
                try (PreparedStatement deleteGuildApplication =
                    connection.prepareStatement(
                        "DELETE FROM guild_application WHERE guild_id=? AND character_id=?")) {
                  deleteGuildApplication.setLong(1, currentGuild.oid);
                  deleteGuildApplication.setLong(2, identifier);
                  deleteGuildApplication.executeUpdate();
                }
              }

              return new GuildDao.Change(0, currentGuild, identifier, true);
            }
          }
        });
  }

  public GuildDao.Change leave(long leaveId, String leaveKey) {
    return this.transaction(
        connection -> {
          GuildDao.Guild currentGuild = current(connection, leaveId);
          if (currentGuild == null || !currentGuild.id.equals(leaveKey)) {
            return new GuildDao.Change(2, currentGuild, leaveId, false);
          } else if (currentGuild.novice) {
            if (!db.solo().enabled()) {
              return new GuildDao.Change(4, currentGuild, leaveId, false);
            }

            // Explicit solo withdrawal from the automatic novice guild; prevents rejoining on the
            // next login.
            remove(connection, leaveId);
            try (var insertCharacterNoviceGuild =
                connection.prepareStatement(
                    "INSERT INTO character_novice_guild VALUES(?,'LEAVED',?) ON CONFLICT(character_id) DO UPDATE SET state='LEAVED',updated_at=excluded.updated_at")) {
              insertCharacterNoviceGuild.setLong(1, leaveId);
              insertCharacterNoviceGuild.setLong(2, now());
              insertCharacterNoviceGuild.executeUpdate();
            }
            clearPending(connection, leaveId);
            return new GuildDao.Change(0, currentGuild, leaveId, true);
          } else if (currentGuild.master == leaveId) {
            return new GuildDao.Change(3, currentGuild, leaveId, false);
          } else {
            remove(connection, leaveId);
            clearPending(connection, leaveId);
            return new GuildDao.Change(0, currentGuild, leaveId, true);
          }
        });
  }

  public GuildDao.Change breakup(long breakupId, String breakupKey) {
    return this.transaction(
        connection -> {
          GuildDao.Guild currentGuild = current(connection, breakupId);
          if (currentGuild == null || !currentGuild.id.equals(breakupKey)) {
            return new GuildDao.Change(1, currentGuild, breakupId, false);
          } else if (!currentGuild.novice && currentGuild.master == breakupId) {
            for (String text : List.of("guild_member", "guild_application", "guild_invitation")) {
              try (PreparedStatement statement =
                  connection.prepareStatement("DELETE FROM " + text + " WHERE guild_id=?")) {
                statement.setLong(1, currentGuild.oid);
                statement.executeUpdate();
              }
            }

            try (PreparedStatement deleteGameGuild =
                connection.prepareStatement("DELETE FROM game_guild WHERE id=?")) {
              deleteGameGuild.setLong(1, currentGuild.oid);
              deleteGameGuild.executeUpdate();
            }

            return new GuildDao.Change(0, currentGuild, breakupId, true);
          } else {
            return new GuildDao.Change(2, currentGuild, breakupId, false);
          }
        });
  }

  public GuildDao.Change kick(long kickId, String kickKey, String inputKickKey) {
    return this.transaction(
        connection -> {
          GuildDao.Guild currentGuild = current(connection, kickId);
          if (!(currentGuild != null && currentGuild.id.equals(kickKey))) {
            return new GuildDao.Change(1, currentGuild, 0L, false);
          }

          if (!currentGuild.novice
              && List.of("MASTER", "MANAGER")
                  .contains(grade(connection, kickId, currentGuild.oid))) {
            long identifier = 0L;
            String currentKey = "";

            try (PreparedStatement findGuildMember =
                connection.prepareStatement(
                    "SELECT m.character_id,m.grade FROM guild_member m JOIN game_character ch ON ch.id=m.character_id WHERE m.guild_id=? AND ch.name=?")) {
              findGuildMember.setLong(1, currentGuild.oid);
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
                && (!grade(connection, kickId, currentGuild.oid).equals("MANAGER")
                    || !currentKey.equals("MANAGER"))) {
              remove(connection, identifier);
              return new GuildDao.Change(0, currentGuild, identifier, true);
            } else {
              return new GuildDao.Change(5, currentGuild, identifier, false);
            }
          } else {
            return new GuildDao.Change(5, currentGuild, 0L, false);
          }
        });
  }

  public int cancel(long cancelId, long inputCancelId, String cancelKey) {
    return this.transaction(
        connection -> {
          GuildDao.Guild currentGuild = find(connection, inputCancelId, cancelKey);
          if (currentGuild != null && !currentGuild.novice) {
            try (PreparedStatement deleteGuildApplication =
                connection.prepareStatement(
                    "DELETE FROM guild_application WHERE guild_id=? AND character_id=?")) {
              deleteGuildApplication.setLong(1, currentGuild.oid);
              deleteGuildApplication.setLong(2, cancelId);
              deleteGuildApplication.executeUpdate();
            }

            return 0;
          } else {
            return 1;
          }
        });
  }

  public Map<String, Object> dynamic(long dynamicId) {
    this.reconcile(dynamicId);
    GuildDao.Guild currentGuild = this.current(dynamicId);
    String text =
        currentGuild == null
            ? "UNKNOWN"
            : this.members(currentGuild.oid).stream()
                .filter(member -> member.character == dynamicId)
                .findFirst()
                .map(GuildDao.Member::grade)
                .orElse("UNKNOWN");
    String currentText = "NONE";

    try (Connection connection = this.db.open();
        PreparedStatement findCharacterNoviceGuild =
            connection.prepareStatement(
                "SELECT state FROM character_novice_guild WHERE character_id=?"); ) {
      findCharacterNoviceGuild.setLong(1, dynamicId);

      try (ResultSet rows = findCharacterNoviceGuild.executeQuery()) {
        if (rows.next()) {
          currentText = rows.getString(1);
        }
      }
    } catch (Exception failure) {
      throw new IllegalStateException(failure);
    }

    return Map.of(
        "OidGuild",
        currentGuild == null ? 0L : currentGuild.oid,
        "GradeInGuild",
        text,
        "NoviceGuildJoin",
        currentText);
  }

  public GuildDao.Change edit(
      long editId,
      String editKey,
      String inputEditKey,
      String inputKey,
      String localEditKey,
      String editKey2) {
    return this.transaction(
        connection -> {
          GuildDao.Guild currentGuild = current(connection, editId);
          if (!(currentGuild != null && currentGuild.id.equals(editKey) && !currentGuild.novice)) {
            return new GuildDao.Change(3, currentGuild, 0L, false);
          }

          String currentGrade = grade(connection, editId, currentGuild.oid);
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

  public long character(String characterKey) {
    try {
      long identifier;
      try (Connection connection = this.db.open();
          PreparedStatement findGameCharacter =
              connection.prepareStatement("SELECT id FROM game_character WHERE name=?"); ) {
        findGameCharacter.setString(1, characterKey);

        try (ResultSet rows = findGameCharacter.executeQuery()) {
          identifier = rows.next() ? rows.getLong(1) : 0L;
        }
      }

      return identifier;
    } catch (Exception failure) {
      throw new IllegalStateException(failure);
    }
  }

  private static long identity(Connection connection, long identityId) throws Exception {
    long identifier;
    try (PreparedStatement findCharacterProtocolIdentity =
        connection.prepareStatement(
            "SELECT player_serial FROM character_protocol_identity WHERE character_id=?")) {
      findCharacterProtocolIdentity.setLong(1, identityId);

      try (ResultSet rows = findCharacterProtocolIdentity.executeQuery()) {
        identifier = rows.next() ? rows.getLong(1) : identityId;
      }
    }

    return identifier;
  }

  public GuildDao.Change invite(
      long inviteId, String inviteKey, String inputInviteKey, String localInviteKey) {
    return this.transaction(
        connection -> {
          GuildDao.Guild currentGuild = current(connection, inviteId);
          if (!(currentGuild != null
              && currentGuild.id.equals(inviteKey)
              && !currentGuild.novice)) {
            return new GuildDao.Change(3, currentGuild, 0L, false);
          }

          if (!List.of("MASTER", "MANAGER")
              .contains(grade(connection, inviteId, currentGuild.oid))) {
            return new GuildDao.Change(5, currentGuild, 0L, false);
          } else {
            long identifier = 0L;

            try (PreparedStatement findGameCharacter =
                connection.prepareStatement("SELECT id FROM game_character WHERE name=?")) {
              findGameCharacter.setString(1, localInviteKey);

              try (ResultSet rows = findGameCharacter.executeQuery()) {
                if (rows.next()) {
                  identifier = rows.getLong(1);
                }
              }
            }

            if (identifier == 0L) {
              return new GuildDao.Change(6, currentGuild, 0L, false);
            } else if (current(connection, identifier) != null) {
              return new GuildDao.Change(11, currentGuild, identifier, false);
            } else {
              if (!matchesInviterName(connection, inviteId, inputInviteKey)) {
                return new GuildDao.Change(5, currentGuild, identifier, false);
              }

              if (count(connection, "guild_member", currentGuild.oid) >= currentGuild.capacity) {
                return new GuildDao.Change(8, currentGuild, identifier, false);
              } else {
                try (PreparedStatement insertGuildInvitation =
                    connection.prepareStatement(
                        "INSERT INTO guild_invitation VALUES(?,?,?,?) ON CONFLICT(guild_id,character_id) DO UPDATE SET inviter_id=excluded.inviter_id,created_at=excluded.created_at")) {
                  insertGuildInvitation.setLong(1, currentGuild.oid);
                  insertGuildInvitation.setLong(2, identifier);
                  insertGuildInvitation.setLong(3, inviteId);
                  insertGuildInvitation.setLong(4, now());
                  insertGuildInvitation.executeUpdate();
                }

                return new GuildDao.Change(0, currentGuild, identifier, true);
              }
            }
          }
        });
  }

  public GuildDao.Change acceptInvite(
      long acceptInviteId,
      String acceptInviteKey,
      long inputAcceptInviteId,
      String inputAcceptInviteKey,
      long localAcceptInviteId,
      String localAcceptInviteKey,
      boolean enabled) {
    return this.transaction(
        connection -> {
          GuildDao.Guild currentGuild = find(connection, inputAcceptInviteId, acceptInviteKey);
          if (currentGuild != null
              && !currentGuild.novice
              && currentGuild.id.equals(acceptInviteKey)) {
            try (PreparedStatement findGameCharacter =
                connection.prepareStatement(
                    "SELECT ch.name,i.inviter_id,(SELECT name FROM game_character WHERE id=i.inviter_id) AS inviter FROM guild_invitation i JOIN game_character ch ON ch.id=i.character_id WHERE i.guild_id=? AND i.character_id=?")) {
              findGameCharacter.setLong(1, currentGuild.oid);
              findGameCharacter.setLong(2, acceptInviteId);

              try (ResultSet rows = findGameCharacter.executeQuery()) {
                if (!rows.next()
                    || !rows.getString(1).equals(localAcceptInviteKey)
                    || !rows.getString(3).equals(inputAcceptInviteKey)
                    || identity(connection, rows.getLong(2)) != localAcceptInviteId) {
                  return new GuildDao.Change(5, currentGuild, acceptInviteId, false);
                }
              }
            }

            if (enabled && current(connection, acceptInviteId) != null) {
              return new GuildDao.Change(3, currentGuild, acceptInviteId, false);
            } else if (enabled
                && count(connection, "guild_member", currentGuild.oid) >= currentGuild.capacity) {
              return new GuildDao.Change(6, currentGuild, acceptInviteId, false);
            } else {
              if (enabled) {
                insertMember(connection, acceptInviteId, currentGuild, "NORMAL");
              } else {
                try (PreparedStatement deleteGuildInvitation =
                    connection.prepareStatement(
                        "DELETE FROM guild_invitation WHERE guild_id=? AND character_id=?")) {
                  deleteGuildInvitation.setLong(1, currentGuild.oid);
                  deleteGuildInvitation.setLong(2, acceptInviteId);
                  deleteGuildInvitation.executeUpdate();
                }
              }

              return new GuildDao.Change(enabled ? 0 : 8, currentGuild, acceptInviteId, true);
            }
          } else {
            return new GuildDao.Change(1, currentGuild, acceptInviteId, false);
          }
        });
  }

  public GuildDao.Change delegate(
      long delegateId, String delegateKey, String inputDelegateKey, String localDelegateKey) {
    return this.transaction(
        connection -> {
          GuildDao.Guild currentGuild = current(connection, delegateId);
          if (currentGuild != null
              && !currentGuild.novice
              && currentGuild.id.equals(delegateKey)
              && currentGuild.master == delegateId) {
            long identifier = 0L;

            try (PreparedStatement findGuildMember =
                connection.prepareStatement(
                    "SELECT ch.id FROM guild_member m JOIN game_character ch ON ch.id=m.character_id WHERE m.guild_id=? AND ch.name=?")) {
              findGuildMember.setLong(1, currentGuild.oid);
              findGuildMember.setString(2, localDelegateKey);

              try (ResultSet rows = findGuildMember.executeQuery()) {
                if (rows.next()) {
                  identifier = rows.getLong(1);
                }
              }
            }

            try (PreparedStatement findGameCharacter =
                connection.prepareStatement("SELECT name FROM game_character WHERE id=?")) {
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
              updateGuildMember.setLong(4, currentGuild.oid);
              updateGuildMember.executeUpdate();
            }

            try (PreparedStatement updateGameGuild =
                connection.prepareStatement(
                    "UPDATE game_guild SET master_character_id=? WHERE id=?")) {
              updateGameGuild.setLong(1, identifier);
              updateGameGuild.setLong(2, currentGuild.oid);
              updateGameGuild.executeUpdate();
            }

            return new GuildDao.Change(0, find(connection, currentGuild.oid, ""), identifier, true);
          } else {
            return new GuildDao.Change(1, currentGuild, 0L, false);
          }
        });
  }

  public static record Applicant(
      long character, String name, String classCode, int level, String memo, long oidPlayer) {}

  public static record Change(int result, GuildDao.Guild guild, long target, boolean changed) {}

  public static record Guild(
      long oid,
      String id,
      String promotion,
      long master,
      int level,
      int capacity,
      boolean novice,
      boolean hidden,
      String noticeTitle,
      String noticeContent,
      String noticeWriter,
      long noticeTime) {}

  public static record Member(
      long character,
      long guild,
      String name,
      int level,
      String classCode,
      String grade,
      String title,
      String memo,
      long joined,
      long contribution,
      long coin,
      long oidPlayer) {}

  public static record Transition(GuildDao.Guild before, GuildDao.Guild after, boolean changed) {}

  @FunctionalInterface
  private interface Work<T> {
    T run(Connection connection) throws Exception;
  }

  private static boolean matchesInviterName(
      Connection connection, long inviteId, String inputInviteKey) throws java.sql.SQLException {
    try (PreparedStatement currentFindGameCharacter =
        connection.prepareStatement("SELECT name FROM game_character WHERE id=?")) {
      currentFindGameCharacter.setLong(1, inviteId);

      try (ResultSet currentRows = currentFindGameCharacter.executeQuery()) {
        return currentRows.next() && currentRows.getString(1).equals(inputInviteKey);
      }
    }
  }

  private static GuildDao.Change editGuildNotice(
      Connection connection,
      long editId,
      GuildDao.Guild currentGuild,
      boolean currentEnabled,
      String localEditKey,
      String editKey2)
      throws Exception {
    if (currentEnabled
        && localEditKey.length() <= number(connection, "MaxNoticeTitle")
        && editKey2.length() <= number(connection, "MaxNoticeContent")) {
      try (PreparedStatement updateGameGuild =
          connection.prepareStatement(
              "UPDATE game_guild SET notice_title=?,notice_content=?,notice_time=?,notice_writer=(SELECT name FROM game_character WHERE id=?) WHERE id=?")) {
        updateGameGuild.setString(1, localEditKey);
        updateGameGuild.setString(2, editKey2);
        updateGameGuild.setLong(3, now());
        updateGameGuild.setLong(4, editId);
        updateGameGuild.setLong(5, currentGuild.oid);
        updateGameGuild.executeUpdate();
      }

      return new GuildDao.Change(0, find(connection, currentGuild.oid, ""), editId, true);
    } else {
      return new GuildDao.Change(3, currentGuild, 0L, false);
    }
  }

  private static GuildDao.Change editGuildPromotion(
      Connection connection,
      long editId,
      GuildDao.Guild currentGuild,
      boolean currentEnabled,
      String localEditKey)
      throws Exception {
    if (currentEnabled && localEditKey.length() <= number(connection, "MaxPromotion")) {
      try (PreparedStatement currentUpdateGameGuild =
          connection.prepareStatement("UPDATE game_guild SET promotion=? WHERE id=?")) {
        currentUpdateGameGuild.setString(1, localEditKey);
        currentUpdateGameGuild.setLong(2, currentGuild.oid);
        currentUpdateGameGuild.executeUpdate();
      }

      return new GuildDao.Change(0, find(connection, currentGuild.oid, ""), editId, true);
    } else {
      return new GuildDao.Change(3, currentGuild, 0L, false);
    }
  }

  private static GuildDao.Change editGuildMember(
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

    try (PreparedStatement findGuildMember =
        connection.prepareStatement(
            "SELECT ch.id,m.grade FROM guild_member m JOIN game_character ch ON ch.id=m.character_id WHERE m.guild_id=? AND ch.name=?")) {
      findGuildMember.setLong(1, currentGuild.oid);
      findGuildMember.setString(2, inputEditKey);

      try (ResultSet rows = findGuildMember.executeQuery()) {
        if (rows.next()) {
          identifier = rows.getLong(1);
          currentKey = rows.getString(2);
        }
      }
    }

    if (identifier == 0L) {
      return new GuildDao.Change(2, currentGuild, 0L, false);
    } else {
      if (inputKey.equals("memo")) {
        if (identifier != editId && !currentEnabled) {
          return new GuildDao.Change(3, currentGuild, identifier, false);
        }

        try (PreparedStatement updateGuildMember =
            connection.prepareStatement("UPDATE guild_member SET memo=? WHERE character_id=?")) {
          updateGuildMember.setString(1, localEditKey);
          updateGuildMember.setLong(2, identifier);
          updateGuildMember.executeUpdate();
        }
      } else {
        if (!inputKey.equals("grade")) {
          throw new IllegalArgumentException("Unknown guild edit");
        }

        if (!enabled
            || identifier == editId
            || currentKey.equals("MASTER")
            || !List.of("NORMAL", "MANAGER").contains(localEditKey)) {
          return new GuildDao.Change(3, currentGuild, identifier, false);
        }

        try (PreparedStatement currentUpdateGuildMember =
            connection.prepareStatement(
                "UPDATE guild_member SET grade=?,title=? WHERE character_id=?")) {
          currentUpdateGuildMember.setString(1, localEditKey);
          currentUpdateGuildMember.setString(2, editKey2);
          currentUpdateGuildMember.setLong(3, identifier);
          currentUpdateGuildMember.executeUpdate();
        }
      }

      return new GuildDao.Change(0, currentGuild, identifier, true);
    }
  }
}
