/* 【模块职责】建立公会规则和新手公会基础配置。
 * 【上游入口与下游输出】GameplayMigration 读 GuildInfo.xml 与 locale_text，输出 guild_rule 并核对新手公会。
 * 【线程模型与不变量】单事务建立结构与规则，必要配置缺失则回滚。
 * 【安全修改指南（供人类与轻量 AI 阅读）】用空库测重跑和缺键，不连接真实玩家库。
 */

package org.jfzr.data;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import org.jfzr.data.dao.QuestRulesDao;
import org.jfzr.data.dao.TransactionRollback;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

public final class GuildMigration {
  private static final List<String> GUILD_FIELDS = List.of(
      "DefaultMaxGuildMember", "CostToCreateGuild", "GuildCreatableLevel", "MaxGuildIdLength",
      "MaxPromotion", "MaxApplicantCount", "MaxNoticeTitle", "MaxNoticeContent");

  private GuildMigration() {}

  public static void apply(Database database, String applyKey) {
    Path path =
        (applyKey != null && !applyKey.isBlank()
                ? Path.of(applyKey)
                : database.file().getParent().resolve("../../Resource"))
            .toAbsolutePath()
            .normalize();

    try (Connection connection = database.open();
        Statement statement = connection.createStatement()) {
      connection.setAutoCommit(false);

      try {
        createGuildTables(statement);
        loadGuildRules(connection, path);
        reconcileNoviceGuild(statement);
        connection.commit();
      } catch (Exception failure) {
        TransactionRollback.connection(connection, failure);
        throw failure;
      }
    } catch (Exception currentFailure) {
      throw new IllegalStateException("Guild migration failed", currentFailure);
    }
  }

  private record Rule(String key, String value, String source) {
    Rule {
      if (value == null || value.isBlank()) {
        throw new IllegalStateException("Missing guild rule " + key);
      }
    }
  }

  private static void saveMissingRules(Connection connection, List<Rule> rules) throws SQLException {
    var existing = new HashSet<String>();
    try (Statement query = connection.createStatement();
        ResultSet keys = query.executeQuery("SELECT key FROM guild_rule")) {
      while (keys.next()) {
        existing.add(keys.getString(1));
      }
    }
    List<Rule> missing = rules.stream().filter(rule -> !existing.contains(rule.key())).toList();
    if (missing.isEmpty()) {
      return;
    }
    String sql = "INSERT OR IGNORE INTO guild_rule(key,value,source) VALUES(?,?,?)";
    try (PreparedStatement insert = connection.prepareStatement(sql)) {
      for (Rule rule : missing) {
        insert.setString(1, rule.key());
        insert.setString(2, rule.value());
        insert.setString(3, rule.source());
        insert.addBatch();
      }
      insert.executeBatch();
    }
    requireNewRules(connection, missing);
  }

  private static void requireNewRules(Connection connection, List<Rule> missing) throws SQLException {
    // Existing local customization is preserved; only newly authored rows must match the input.
    var stored = new HashMap<String, List<String>>();
    try (var query = connection.createStatement();
        var rows = query.executeQuery("SELECT key,value,source FROM guild_rule")) {
      while (rows.next()) {
        stored.put(rows.getString(1), Arrays.asList(rows.getString(2), rows.getString(3)));
      }
    }
    for (Rule rule : missing) {
      if (!List.of(rule.value(), rule.source()).equals(stored.get(rule.key()))) {
        throw new SQLException("New guild rule not stored: " + rule.key());
      }
    }
  }

  private static String locale(Connection connection, Path root, String localeKey) throws SQLException {
    try (PreparedStatement find = connection.prepareStatement("SELECT zh FROM locale_text WHERE key=?")) {
      find.setString(1, localeKey);
      try (ResultSet rows = find.executeQuery()) {
        if (rows.next()) {
          return rows.getString(1);
        }
      }

      // A nonempty administrator-maintained catalog may omit a required original guild key.
      String translation = Locale.loadEntries(root.toString()).get(localeKey);
      if (translation == null || translation.isBlank()) {
        throw new IllegalStateException("Missing guild locale " + localeKey);
      }
      try (PreparedStatement insert = connection.prepareStatement("INSERT INTO locale_text(key,zh) VALUES(?,?)")) {
        insert.setString(1, localeKey);
        insert.setString(2, translation);
        if (insert.executeUpdate() != 1) {
          throw new SQLException("Required guild locale not inserted: " + localeKey);
        }
      }
      try (ResultSet rows = find.executeQuery()) {
        if (!rows.next() || !translation.equals(rows.getString(1))) {
          throw new SQLException("Required guild locale differs after insert: " + localeKey);
        }
      }
      return translation;
    }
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

    QuestRulesDao.Value guild = QuestRulesDao.read((Element) nodeList.item(0));
    List<Rule> rules = new ArrayList<>();
    for (String field : GUILD_FIELDS) {
      rules.add(new Rule(field, guild.value(field), "GuildInfo.xml"));
    }
    QuestRulesDao.Value novice = guild.child("NoviceGuild");
    String source = "GuildInfo.xml/NoviceGuild";
    String translated = source + "+locale_text";
    rules.add(new Rule("novice_id", novice.value("GuildId"), source));
    rules.add(new Rule("novice_capacity", novice.value("MaxGuildMember"), source));
    rules.add(new Rule("novice_level", novice.value("DefaultLevel"), source));
    rules.add(new Rule("novice_name", locale(connection, path, novice.value("GuildName")), translated));
    rules.add(new Rule("novice_master", locale(connection, path, novice.value("GuildMasterName")), translated));
    rules.add(new Rule("novice_notice_title", locale(connection, path, novice.value("NoticeTitle")), translated));
    rules.add(new Rule("novice_notice_content", locale(connection, path, novice.value("NoticeDesc")), translated));
    rules.add(new Rule("novice_join_level", "1", "user/T10 (overrides client minimum 3)"));
    rules.add(new Rule("novice_leave_level", "50", "user/T10"));
    saveMissingRules(connection, rules);
  }

  private static void requireNoviceGuild(Statement statement) throws SQLException {
    String sql = "SELECT 1 FROM game_guild WHERE novice=1"
        + " AND guild_id=(SELECT value FROM guild_rule WHERE key='novice_id')";
    try (var rows = statement.executeQuery(sql)) {
      if (!rows.next()) {
        throw new SQLException("Configured novice guild not stored");
      }
    }
  }

  private static final String ELIGIBLE_NOVICES = """
      FROM game_character ch JOIN game_guild g ON g.novice=1
       AND g.guild_id=(SELECT value FROM guild_rule WHERE key='novice_id')
      WHERE ch.level>=CAST((SELECT value FROM guild_rule WHERE key='novice_join_level') AS INTEGER)
       AND ch.level<CAST((SELECT value FROM guild_rule WHERE key='novice_leave_level') AS INTEGER)
       AND NOT EXISTS(SELECT 1 FROM guild_member m WHERE m.character_id=ch.id)
       AND NOT EXISTS(SELECT 1 FROM character_novice_guild n
                      WHERE n.character_id=ch.id AND n.state='LEAVED')
      """;

  private static void reconcileNoviceGuild(Statement statement) throws SQLException {
    // A conflicting INSERT still advances SQLite AUTOINCREMENT. Select no row when the guild exists.
    statement.executeUpdate("""
        INSERT OR IGNORE INTO game_guild(guild_id,level,capacity,novice,hidden,notice_title,notice_content,notice_writer)
        SELECT (SELECT value FROM guild_rule WHERE key='novice_id'),
               (SELECT value FROM guild_rule WHERE key='novice_level'),
               (SELECT value FROM guild_rule WHERE key='novice_capacity'),1,1,
               (SELECT value FROM guild_rule WHERE key='novice_notice_title'),
               (SELECT value FROM guild_rule WHERE key='novice_notice_content'),
               (SELECT value FROM guild_rule WHERE key='novice_master')
        WHERE NOT EXISTS (
          SELECT 1 FROM game_guild WHERE guild_id=(SELECT value FROM guild_rule WHERE key='novice_id')
        )
        """);
    requireNoviceGuild(statement);
    clearNoviceRequests(statement);
    graduateNovices(statement);
    enrollNovices(statement);
  }

  private static void clearNoviceRequests(Statement statement) throws SQLException {
    for (String table : List.of("guild_application", "guild_invitation")) {
      String pending = table + " WHERE guild_id IN (SELECT id FROM game_guild WHERE novice=1)";
      statement.executeUpdate("DELETE FROM " + pending);
      requireNoRows(statement, "SELECT 1 FROM " + pending + " LIMIT 1", "Novice requests remain: " + table);
    }
  }

  private static void graduateNovices(Statement statement) throws SQLException {
    // Match the ordinary runtime transition: JOINED becomes LEAVED, while an old LEAVED timestamp stays.
    statement.executeUpdate("""
        INSERT INTO character_novice_guild(character_id,state,updated_at)
        SELECT id,'LEAVED',strftime('%s','now') FROM game_character
        WHERE level>=CAST((SELECT value FROM guild_rule WHERE key='novice_leave_level') AS INTEGER)
        ON CONFLICT(character_id) DO UPDATE SET state=excluded.state,updated_at=excluded.updated_at
        WHERE character_novice_guild.state<>'LEAVED'
        """);
    statement.executeUpdate("""
        DELETE FROM guild_member WHERE guild_id IN (SELECT id FROM game_guild WHERE novice=1)
         AND character_id IN (SELECT id FROM game_character WHERE
          level>=CAST((SELECT value FROM guild_rule WHERE key='novice_leave_level') AS INTEGER))
        """);
    requireNoRows(statement, """
        SELECT 1 FROM game_character ch
        WHERE ch.level>=CAST((SELECT value FROM guild_rule WHERE key='novice_leave_level') AS INTEGER)
          AND (NOT EXISTS(SELECT 1 FROM character_novice_guild n
                          WHERE n.character_id=ch.id AND n.state='LEAVED')
            OR EXISTS(SELECT 1 FROM guild_member m JOIN game_guild g ON g.id=m.guild_id
                      WHERE m.character_id=ch.id AND g.novice=1)) LIMIT 1
        """, "Novice graduation was not persisted");
  }

  private static void enrollNovices(Statement statement) throws SQLException {
    var expected = new HashSet<Long>();
    try (var rows = statement.executeQuery("SELECT ch.id " + ELIGIBLE_NOVICES)) {
      while (rows.next()) {
        expected.add(rows.getLong(1));
      }
    }
    if (!expected.isEmpty()) {
      statement.executeUpdate("INSERT OR IGNORE INTO guild_member(character_id,guild_id,grade,joined_at) "
          + "SELECT ch.id,g.id,'NORMAL',strftime('%s','now') " + ELIGIBLE_NOVICES);
    }
    statement.executeUpdate("""
        INSERT OR IGNORE INTO character_novice_guild(character_id,state,updated_at)
        SELECT m.character_id,'JOINED',strftime('%s','now') FROM guild_member m
        JOIN game_guild g ON g.id=m.guild_id AND g.novice=1
        """);
    requireNoRows(statement, """
        SELECT 1 FROM guild_member m JOIN game_guild g ON g.id=m.guild_id AND g.novice=1
        WHERE NOT EXISTS(SELECT 1 FROM character_novice_guild n WHERE n.character_id=m.character_id)
        LIMIT 1
        """, "Novice membership state was not persisted");
    verifyEnrollment(statement, expected);
  }

  private static void verifyEnrollment(Statement statement, HashSet<Long> expected) throws SQLException {
    if (expected.isEmpty()) {
      return;
    }
    try (var rows = statement.executeQuery("""
        SELECT m.character_id FROM guild_member m JOIN game_guild g ON g.id=m.guild_id
        JOIN character_novice_guild n ON n.character_id=m.character_id
        WHERE g.novice=1 AND g.guild_id=(SELECT value FROM guild_rule WHERE key='novice_id')
          AND m.grade='NORMAL' AND n.state='JOINED'
        """)) {
      while (rows.next()) {
        expected.remove(rows.getLong(1));
      }
    }
    if (!expected.isEmpty()) {
      throw new SQLException("New novice memberships were not persisted");
    }
  }

  private static void requireNoRows(Statement statement, String sql, String reason) throws SQLException {
    try (var rows = statement.executeQuery(sql)) {
      if (rows.next()) {
        throw new SQLException(reason);
      }
    }
  }

}
