/*
 * 【模块职责】建立公会规则和新手公会基础配置。
 * 【上游入口与下游输出】GameplayMigration 读 GuildInfo.xml 与 locale_text，输出 guild_rule 并核对新手公会。
 * 【线程模型与不变量】单事务建立结构与规则，必要配置缺失则回滚。
 * 【安全修改指南（供人类与轻量 AI 阅读）】用空库测重跑和缺键，不连接真实玩家库。
 */
package org.jfzr.data;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import org.jfzr.data.dao.QuestRulesDao;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

public final class GuildMigration {
  private GuildMigration() {}

  public static void apply(Database database, String applyKey) {
    Path path =
        (applyKey != null && !applyKey.isBlank()
                ? Path.of(applyKey)
                : database.file().getParent().resolve("../../Resource"))
            .toAbsolutePath()
            .normalize();

    try (Connection connection = database.open();
        Statement statement = connection.createStatement(); ) {
      connection.setAutoCommit(false);

      try {
        createGuildTables(statement);
        loadGuildRules(connection, path);
        reconcileNoviceGuild(connection, statement);
        connection.commit();
      } catch (Exception failure) {
        connection.rollback();
        throw failure;
      }
    } catch (Exception currentFailure) {
      throw new IllegalStateException("Guild migration failed", currentFailure);
    }
  }

  private static void seed(
      Connection connection, String seedKey, String inputSeedKey, String localSeedKey)
      throws Exception {
    if (inputSeedKey != null && !inputSeedKey.isBlank()) {
      try (PreparedStatement insertGuildRule =
          connection.prepareStatement("INSERT OR IGNORE INTO guild_rule VALUES(?,?,?)")) {
        insertGuildRule.setString(1, seedKey);
        insertGuildRule.setString(2, inputSeedKey);
        insertGuildRule.setString(3, localSeedKey);
        insertGuildRule.executeUpdate();
      }
    } else {
      throw new IllegalStateException("Missing guild rule " + seedKey);
    }
  }

  private static String locale(Connection connection, String localeKey) throws Exception {
    try (PreparedStatement findLocaleText =
        connection.prepareStatement("SELECT zh FROM locale_text WHERE key=?")) {
      findLocaleText.setString(1, localeKey);

      try (ResultSet rows = findLocaleText.executeQuery()) {
        if (rows.next()) {
          return rows.getString(1);
        }
      }
    }

    throw new IllegalStateException("Missing guild locale " + localeKey);
  }

  private static void createGuildTables(Statement statement) throws Exception {
    statement.execute(
        "CREATE TABLE IF NOT EXISTS guild_rule(key TEXT PRIMARY KEY,value TEXT NOT NULL,source"
            + " TEXT NOT NULL)");
    statement.execute(
        "CREATE TABLE IF NOT EXISTS game_guild(id INTEGER PRIMARY KEY AUTOINCREMENT,guild_id"
            + " TEXT NOT NULL UNIQUE,promotion TEXT NOT NULL DEFAULT '',master_character_id"
            + " INTEGER,level INTEGER NOT NULL DEFAULT 1,capacity INTEGER NOT NULL,novice"
            + " INTEGER NOT NULL DEFAULT 0,hidden INTEGER NOT NULL DEFAULT 0,notice_title TEXT"
            + " NOT NULL DEFAULT '',notice_content TEXT NOT NULL DEFAULT '',notice_writer TEXT"
            + " NOT NULL DEFAULT '',notice_time INTEGER NOT NULL DEFAULT 0,created_at TEXT NOT"
            + " NULL DEFAULT CURRENT_TIMESTAMP)");
    statement.execute(
        "CREATE TABLE IF NOT EXISTS guild_member(character_id INTEGER PRIMARY KEY,guild_id"
            + " INTEGER NOT NULL,grade TEXT NOT NULL,memo TEXT NOT NULL DEFAULT '',title TEXT"
            + " NOT NULL DEFAULT '',contribution INTEGER NOT NULL DEFAULT 0,coin INTEGER NOT"
            + " NULL DEFAULT 0,joined_at INTEGER NOT NULL)");
    statement.execute(
        "CREATE INDEX IF NOT EXISTS idx_guild_member_guild ON guild_member(guild_id)");
    statement.execute(
        "CREATE TABLE IF NOT EXISTS guild_application(guild_id INTEGER NOT NULL,character_id"
            + " INTEGER NOT NULL,memo TEXT NOT NULL DEFAULT '',created_at INTEGER NOT"
            + " NULL,PRIMARY KEY(guild_id,character_id))");
    statement.execute(
        "CREATE TABLE IF NOT EXISTS guild_invitation(guild_id INTEGER NOT NULL,character_id"
            + " INTEGER NOT NULL,inviter_id INTEGER NOT NULL,created_at INTEGER NOT"
            + " NULL,PRIMARY KEY(guild_id,character_id))");
    statement.execute(
        "CREATE TABLE IF NOT EXISTS character_novice_guild(character_id INTEGER PRIMARY"
            + " KEY,state TEXT NOT NULL CHECK(state IN ('JOINED','LEAVED')),updated_at INTEGER"
            + " NOT NULL)");
  }

  private static void loadGuildRules(Connection connection, Path path) throws Exception {
    NodeList nodeList =
        QuestRulesDao.document(path.resolve("Common/Database/GuildInfo.xml"))
            .getElementsByTagName("GuildInfo");
    if (nodeList.getLength() != 1) {
      throw new IllegalStateException("Missing native GuildInfo configuration");
    }

    QuestRulesDao.Value currentValue = QuestRulesDao.read((Element) nodeList.item(0));

    for (String text :
        new String[] {
          "DefaultMaxGuildMember",
          "CostToCreateGuild",
          "GuildCreatableLevel",
          "MaxGuildIdLength",
          "MaxPromotion",
          "MaxApplicantCount",
          "MaxNoticeTitle",
          "MaxNoticeContent"
        }) {
      seed(connection, text, currentValue.value(text), "GuildInfo.xml");
    }

    QuestRulesDao.Value localValue = currentValue.child("NoviceGuild");
    seed(connection, "novice_id", localValue.value("GuildId"), "GuildInfo.xml/NoviceGuild");
    seed(
        connection,
        "novice_capacity",
        localValue.value("MaxGuildMember"),
        "GuildInfo.xml/NoviceGuild");
    seed(connection, "novice_level", localValue.value("DefaultLevel"), "GuildInfo.xml/NoviceGuild");
    seed(
        connection,
        "novice_name",
        locale(connection, localValue.value("GuildName")),
        "GuildInfo.xml/NoviceGuild+locale_text");
    seed(
        connection,
        "novice_master",
        locale(connection, localValue.value("GuildMasterName")),
        "GuildInfo.xml/NoviceGuild+locale_text");
    seed(
        connection,
        "novice_notice_title",
        locale(connection, localValue.value("NoticeTitle")),
        "GuildInfo.xml/NoviceGuild+locale_text");
    seed(
        connection,
        "novice_notice_content",
        locale(connection, localValue.value("NoticeDesc")),
        "GuildInfo.xml/NoviceGuild+locale_text");
    seed(connection, "novice_join_level", "1", "user/T10 (overrides client minimum 3)");
    seed(connection, "novice_leave_level", "50", "user/T10");
  }

  private static void reconcileNoviceGuild(Connection connection, Statement statement)
      throws Exception {
    try (PreparedStatement insertGameGuild =
        connection.prepareStatement(
            "INSERT OR IGNORE INTO"
                + " game_guild(guild_id,level,capacity,novice,hidden,notice_title,notice_content,notice_writer)"
                + " SELECT (SELECT value FROM guild_rule WHERE key='novice_id'),(SELECT value"
                + " FROM guild_rule WHERE key='novice_level'),(SELECT value FROM guild_rule"
                + " WHERE key='novice_capacity'),1,1,(SELECT value FROM guild_rule WHERE"
                + " key='novice_notice_title'),(SELECT value FROM guild_rule WHERE"
                + " key='novice_notice_content'),(SELECT value FROM guild_rule WHERE"
                + " key='novice_master')")) {
      insertGameGuild.executeUpdate();
    }

    statement.execute(
        "DELETE FROM guild_application WHERE guild_id IN (SELECT id FROM game_guild WHERE"
            + " novice=1)");
    statement.execute(
        "DELETE FROM guild_invitation WHERE guild_id IN (SELECT id FROM game_guild WHERE"
            + " novice=1)");
    statement.execute(
        "INSERT OR IGNORE INTO character_novice_guild(character_id,state,updated_at) SELECT"
            + " id,'LEAVED',strftime('%s','now') FROM game_character WHERE level>=CAST((SELECT"
            + " value FROM guild_rule WHERE key='novice_leave_level') AS INTEGER)");
    statement.execute(
        "DELETE FROM guild_member WHERE guild_id IN (SELECT id FROM game_guild WHERE novice=1)"
            + " AND character_id IN (SELECT id FROM game_character WHERE level>=CAST((SELECT"
            + " value FROM guild_rule WHERE key='novice_leave_level') AS INTEGER))");
    statement.execute(
        "INSERT OR IGNORE INTO guild_member(character_id,guild_id,grade,joined_at) SELECT"
            + " ch.id,g.id,'NORMAL',strftime('%s','now') FROM game_character ch JOIN game_guild"
            + " g ON g.novice=1 WHERE ch.level>=CAST((SELECT value FROM guild_rule WHERE"
            + " key='novice_join_level') AS INTEGER) AND ch.level<CAST((SELECT value FROM"
            + " guild_rule WHERE key='novice_leave_level') AS INTEGER) AND NOT EXISTS(SELECT 1"
            + " FROM character_novice_guild n WHERE n.character_id=ch.id AND"
            + " n.state='LEAVED')");
    statement.execute(
        "INSERT OR IGNORE INTO character_novice_guild(character_id,state,updated_at) SELECT"
            + " m.character_id,'JOINED',strftime('%s','now') FROM guild_member m JOIN"
            + " game_guild g ON g.id=m.guild_id AND g.novice=1");
  }
}
