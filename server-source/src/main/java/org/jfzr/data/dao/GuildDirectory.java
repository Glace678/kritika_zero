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
    try {
      String text;
      try (Connection connection = owner.db.open()) {
        text = rule(connection, ruleKey);
      }

      return text;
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
    try {
      GuildDao.Guild currentGuild;
      try (Connection connection = owner.db.open()) {
        currentGuild = current(connection, currentId);
      }

      return currentGuild;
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
    try {
      GuildDao.Guild currentGuild;
      try (Connection connection = owner.db.open()) {
        currentGuild = find(connection, findId, findKey);
      }

      return currentGuild;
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
      String searchKey,
      int searchIndex,
      int inputSearchIndex,
      int localSearchIndex,
      int searchIndex2) {
    try (Connection connection = owner.db.open()) {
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

  static List<GuildDao.Member> members(GuildDao owner, long membersId) {
    try {
      ArrayList entries;
      try (Connection connection = owner.db.open();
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

  static List<GuildDao.Applicant> applicants(GuildDao owner, long applicantsId) {
    try {
      ArrayList entries;
      try (Connection connection = owner.db.open();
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

  static int available(GuildDao owner, long availableId, String availableKey) {
    GuildDao.Guild currentGuild = find(owner, 0L, availableKey);
    GuildDao.Guild localGuild = current(owner, availableId);
    if (currentGuild == null || currentGuild.novice()) {
      return 1;
    } else {
      if (localGuild != null) {
        return 3;
      } else {
        if (members(owner, currentGuild.oid()).size() >= currentGuild.capacity()) {
          return 6;
        } else {
          return 0;
        }
      }
    }
  }

  static long character(GuildDao owner, String characterKey) {
    try {
      long identifier;
      try (Connection connection = owner.db.open();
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
