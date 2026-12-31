// 【模块职责】按原始条件查询公会、规则、成员、申请与角色。
// 【上游入口与下游输出】同一原版业务接口读取原有 SQLite 表；不改变表结构、返回码或客户端协议。
// 【线程模型与不变量】沿用每次调用的数据库连接和事务边界，不能越过角色与账号归属。
// 【安全修改指南（供人类与轻量 AI 阅读）】改结算或查询同时检查成功、拒绝和回滚路径，不使用真实存档。
package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

final class GuildDirectory {
  static String rule(GuildDao owner, String ruleKey) {
    try (Connection connection = owner.db.open()) {
      return rule(connection, ruleKey);
    } catch (Exception failure) {
      throw new IllegalStateException(failure);
    }
  }

  static String rule(Connection connection, String ruleKey) throws Exception {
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

  static int number(Connection connection, String numberKey) throws Exception {
    return Integer.parseInt(rule(connection, numberKey));
  }

  static GuildDao.Guild current(GuildDao owner, long currentId) {
    try (Connection connection = owner.db.open()) {
      return current(connection, currentId);
    } catch (Exception failure) {
      throw new IllegalStateException(failure);
    }
  }

  static GuildDao.Guild current(Connection connection, long currentId) throws Exception {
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

  static GuildDao.Guild find(GuildDao owner, long findId, String findKey) {
    try (Connection connection = owner.db.open()) {
      return find(connection, findId, findKey);
    } catch (Exception failure) {
      throw new IllegalStateException(failure);
    }
  }

  static GuildDao.Guild find(Connection connection, long findId, String findKey)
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

  static GuildDao.Guild read(ResultSet rows) throws Exception {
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

  static List<GuildDao.Guild> search(GuildDao owner,
      String term,
      int searchMode,
      int minLevel,
      int maxLevel,
      int sortMode) {
    String searchColumn = switch (searchMode) {
      case 1 -> "g.promotion";
      case 2 -> "COALESCE(ch.name,'')";
      default -> "g.guild_id";
    };
    try (Connection connection = owner.db.open();
        PreparedStatement findGameGuild =
          connection.prepareStatement(
              "SELECT g.* FROM game_guild g LEFT JOIN game_character ch ON ch.id=g.master_character_id WHERE g.hidden=0 AND g.novice=0 AND g.level>=? AND (?<=0 OR g.level<=?) AND "
                  + (searchColumn)
                  + " LIKE ? ORDER BY "
                  + switch (sortMode) {
                    case 1 -> "g.guild_id DESC";
                    case 2 -> "COALESCE(ch.name,'') ASC";
                    case 3 -> "COALESCE(ch.name,'') DESC";
                    case 4 -> "g.level ASC";
                    case 5 -> "g.level DESC";
                    case 6 -> "(SELECT count(*) FROM guild_member WHERE guild_id=g.id) ASC";
                    case 7 -> "(SELECT count(*) FROM guild_member WHERE guild_id=g.id) DESC";
                    default -> "g.guild_id ASC";
                  })) {
      findGameGuild.setInt(1, Math.max(0, minLevel));
      findGameGuild.setInt(2, maxLevel);
      findGameGuild.setInt(3, maxLevel);
      findGameGuild.setString(4, "%" + Objects.toString(term, "") + "%");
      var matches = new ArrayList<GuildDao.Guild>();

      try (ResultSet rows = findGameGuild.executeQuery()) {
        while (rows.next()) {
          matches.add(read(rows));
        }
      }

      return matches;
    } catch (Exception failure) {
      throw new IllegalStateException(failure);
    }
  }

  static List<GuildDao.FloatingLabel> floatingLabels(GuildDao owner, List<String> names) {
    if (names.isEmpty()) {
      return List.of();
    }
    try (var connection = owner.db.open()) {
      connection.setAutoCommit(false);
      var labels = new ArrayList<GuildDao.FloatingLabel>();
      for (int start = 0; start < names.size(); start += 200) {
        int end = Math.min(names.size(), start + 200);
        appendLabels(connection, names.subList(start, end), labels);
      }
      connection.commit();
      return List.copyOf(labels);
    } catch (Exception failure) {
      throw new IllegalStateException("Cannot read guild labels", failure);
    }
  }

  private static void appendLabels(Connection connection, List<String> names,
      List<GuildDao.FloatingLabel> labels) throws Exception {
    var values = new java.util.StringJoiner(",");
    for (int index = 0; index < names.size(); index++) {
      values.add("(" + index + ",?)");
    }
    // Name is not unique in the schema. Keep the same first match as character(name).
    String sql = "WITH requested(seq,name) AS (VALUES " + values + ") " + """
        SELECT r.name, g.id, g.guild_id, g.novice, m.title
        FROM requested r JOIN game_character c ON c.id=(
          SELECT id FROM game_character WHERE name=r.name LIMIT 1)
        LEFT JOIN guild_member m ON m.character_id=c.id
        LEFT JOIN game_guild g ON g.id=m.guild_id
        WHERE c.id>0 ORDER BY r.seq
        """;
    try (var query = connection.prepareStatement(sql)) {
      for (int index = 0; index < names.size(); index++) {
        query.setString(index + 1, names.get(index));
      }
      readLabels(connection, query, labels);
    }
  }

  private static void readLabels(Connection connection, PreparedStatement query,
      List<GuildDao.FloatingLabel> labels) throws Exception {
    int maxTitle = GuildTextPolicy.maxMemberTitle(connection);
    String noviceName = null;
    try (var rows = query.executeQuery()) {
      while (rows.next()) {
        String player = rows.getString(1);
        if (rows.getObject(2) == null) {
          labels.add(new GuildDao.FloatingLabel(player, "", ""));
          continue;
        }
        String guild = rows.getString(3);
        if (rows.getInt(4) != 0) {
          if (noviceName == null) {
            noviceName = rule(connection, "novice_name");
          }
          guild = noviceName;
        }
        labels.add(
            new GuildDao.FloatingLabel(
                player, guild, GuildTextPolicy.clampForWire(rows.getString(5), maxTitle)));
      }
    }
  }

  static List<GuildDao.Member> members(GuildDao owner, long membersId) {
    try (Connection connection = owner.db.open();
        PreparedStatement findGuildMember =
            connection.prepareStatement(
                "SELECT m.*,ch.name,ch.level,ci.Id AS class_code,COALESCE(ri.player_serial,ch.id) AS oid_player FROM guild_member m JOIN game_character ch ON ch.id=m.character_id LEFT JOIN ClassInfo ci ON CAST(ci.ClassType AS INTEGER)=ch.class_id LEFT JOIN character_protocol_identity ri ON ri.character_id=ch.id WHERE m.guild_id=? GROUP BY ch.id ORDER BY CASE m.grade WHEN 'MASTER' THEN 0 WHEN 'MANAGER' THEN 1 ELSE 2 END,ch.id"); ) {
      int maxTitle = GuildTextPolicy.maxMemberTitle(connection);
      int maxMemo = GuildTextPolicy.maxMemberMemo(connection);
      findGuildMember.setLong(1, membersId);
      var matches = new ArrayList<GuildDao.Member>();

      try (ResultSet rows = findGuildMember.executeQuery()) {
        while (rows.next()) {
          matches.add(
              new GuildDao.Member(
                  rows.getLong("character_id"),
                  rows.getLong("guild_id"),
                  rows.getString("name"),
                  rows.getInt("level"),
                  rows.getString("class_code"),
                  rows.getString("grade"),
                  GuildTextPolicy.clampForWire(rows.getString("title"), maxTitle),
                  GuildTextPolicy.clampForWire(rows.getString("memo"), maxMemo),
                  rows.getLong("joined_at"),
                  rows.getLong("contribution"),
                  rows.getLong("coin"),
                  rows.getLong("oid_player")));
        }
      }
      return matches;
    } catch (Exception failure) {
      throw new IllegalStateException("Guild members read failed", failure);
    }
  }

  static List<GuildDao.Applicant> applicants(GuildDao owner, long applicantsId) {
    try (Connection connection = owner.db.open();
        PreparedStatement findGuildApplication =
            connection.prepareStatement(
                "SELECT a.character_id,ch.name,ch.level,ci.Id AS class_code,a.memo,COALESCE(ri.player_serial,ch.id) AS oid_player FROM guild_application a JOIN game_character ch ON ch.id=a.character_id LEFT JOIN ClassInfo ci ON CAST(ci.ClassType AS INTEGER)=ch.class_id LEFT JOIN character_protocol_identity ri ON ri.character_id=ch.id WHERE a.guild_id=? GROUP BY ch.id ORDER BY a.created_at,ch.id"); ) {
      int maxMemo = GuildTextPolicy.maxApplicationMemo(connection);
      findGuildApplication.setLong(1, applicantsId);
      var matches = new ArrayList<GuildDao.Applicant>();

      try (ResultSet rows = findGuildApplication.executeQuery()) {
        while (rows.next()) {
          matches.add(
              new GuildDao.Applicant(
                  rows.getLong(1),
                  rows.getString(2),
                  rows.getString(4),
                  rows.getInt(3),
                  GuildTextPolicy.clampForWire(rows.getString(5), maxMemo),
                  rows.getLong(6)));
        }
      }
      return matches;
    } catch (Exception failure) {
      throw new IllegalStateException(failure);
    }
  }

  static int available(GuildDao owner, long availableId, String availableKey) {
    GuildDao.Guild currentGuild = find(owner, 0L, availableKey);
    GuildDao.Guild localGuild = current(owner, availableId);
    if (currentGuild == null || currentGuild.novice()) {
      return 1;
    }
    if (localGuild != null) {
      return 3;
    }
    if (owner.memberCount(currentGuild.oid()) >= currentGuild.capacity()) {
      return 6;
    }
    return 0;
  }

  static long character(GuildDao owner, String characterKey) {
    try (Connection connection = owner.db.open();
        PreparedStatement findGameCharacter =
            connection.prepareStatement("SELECT id FROM game_character WHERE name=?"); ) {
      findGameCharacter.setString(1, characterKey);

      try (ResultSet rows = findGameCharacter.executeQuery()) {
        return rows.next() ? rows.getLong(1) : 0L;
      }
    } catch (Exception failure) {
      throw new IllegalStateException(failure);
    }
  }

  static long identity(Connection connection, long identityId) throws Exception {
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
}
