// 【模块职责】验证 GuildDao 存活谓词命中部分唯一索引 idx_character_active_name 及 delete_at 列探测缓存。
// 【上游入口与下游输出】在隔离临时 SQLite 库中校验 EXPLAIN QUERY PLAN、活跃/软删过滤、旧表回退及 PRAGMA 探测次数。
// 【线程模型与不变量】单线程独立临时库运行，不触碰真实存档；测试结束后自动清理临时目录。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 GuildDao.alivePredicate 或缓存逻辑后必须复跑本回归测试。
package org.jfzr.hardening;

import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import org.jfzr.data.Database;
import org.jfzr.data.dao.GuildDao;

public final class L132GuildAlivePredicateIndexTest {
  private L132GuildAlivePredicateIndexTest() {}

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l132-guild-alive-predicate-");
    try {
      verifyIndexPlansAndActiveFiltering(tempDir.resolve("indexed.db"));
      verifyLegacyFallbackAndMigrationDetection(tempDir.resolve("legacy.db"));
      verifyProbeCacheAndStandaloneFallback(tempDir.resolve("cache.db"));
      System.out.println("L132GuildAlivePredicateIndexTest PASS");
    } finally {
      deleteRecursively(tempDir);
    }
  }

  private static void verifyIndexPlansAndActiveFiltering(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      seedGuildSchema(db);
      seedCharactersAndGuild(db);
      GuildDao dao = new GuildDao(db);

      try (Connection conn = db.open()) {
        String predicate = invokeAlivePredicate(db, conn, "");
        require("delete_at IS NULL".equals(predicate), "Expected delete_at IS NULL, got: " + predicate);
        String aliased = invokeAlivePredicate(db, conn, "ch");
        require("ch.delete_at IS NULL".equals(aliased), "Expected ch.delete_at IS NULL, got: " + aliased);

        String appendLabelsSql =
            "WITH requested(seq,name) AS (VALUES (0,?),(1,?)) "
                + "SELECT r.name, g.id, g.guild_id, g.novice, m.title "
                + "FROM requested r JOIN game_character c ON c.id=("
                + "SELECT id FROM game_character WHERE name=r.name AND " + predicate
                + " ORDER BY id ASC LIMIT 1) "
                + "LEFT JOIN guild_member m ON m.character_id=c.id "
                + "LEFT JOIN game_guild g ON g.id=m.guild_id "
                + "WHERE c.id>0 ORDER BY r.seq";
        assertUsesActiveNameIndex(conn, "GuildDao.appendLabels", appendLabelsSql, "HeroActive", "TargetActive");

        String inviteLookupSql =
            "SELECT id FROM game_character WHERE name=? AND " + predicate + " ORDER BY id ASC LIMIT 1";
        assertUsesActiveNameIndex(conn, "GuildInvitations.invite", inviteLookupSql, "TargetActive");

        String characterLookupSql =
            "SELECT id FROM game_character WHERE name=? AND " + predicate + " ORDER BY id ASC LIMIT 1";
        assertUsesActiveNameIndex(conn, "GuildDao.character", characterLookupSql, "HeroActive");
      }

      List<GuildDao.FloatingLabel> labels =
          dao.floatingLabels(List.of("HeroActive", "HeroDeleted", "TargetActive", "TargetDeleted"));
      require(labels.size() == 2, "Expected 2 active floating labels, got: " + labels);
      require("HeroActive".equals(labels.get(0).player()), "Expected HeroActive first");
      require("AlphaGuild".equals(labels.get(0).guild()), "Expected AlphaGuild for HeroActive");
      require("Leader".equals(labels.get(0).nickname()), "Expected Leader title");
      require("TargetActive".equals(labels.get(1).player()), "Expected TargetActive second");
      require("".equals(labels.get(1).guild()), "Expected empty guild for guildless TargetActive");

      require(dao.character("HeroActive") == 101L, "character() must resolve active HeroActive");
      require(dao.character("HeroDeleted") == 0L, "character() must exclude soft-deleted HeroDeleted");
      require(dao.memberCount(10L) == 1, "memberCount() must count only active guild members");

      GuildDao.Change deletedInvite = dao.invite(101L, "AlphaGuild", "HeroActive", "TargetDeleted");
      require(deletedInvite.result() == 6 && !deletedInvite.changed(),
          "invite() must reject soft-deleted target with code 6, got: " + deletedInvite);

      GuildDao.Change activeInvite = dao.invite(101L, "AlphaGuild", "HeroActive", "TargetActive");
      require(activeInvite.result() == 0 && activeInvite.changed() && activeInvite.target() == 103L,
          "invite() must succeed for active target, got: " + activeInvite);
    }
  }

  private static void verifyLegacyFallbackAndMigrationDetection(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      exec(db, "CREATE TABLE game_character(id INTEGER PRIMARY KEY, name TEXT NOT NULL)");
      try (Connection conn = db.open()) {
        String before1 = invokeAlivePredicate(db, conn, "");
        String before2 = invokeAlivePredicate(db, conn, "ch");
        require("1=1".equals(before1), "Expected 1=1 without delete_at, got: " + before1);
        require("1=1".equals(before2), "Expected 1=1 with alias without delete_at, got: " + before2);
      }

      exec(db, "ALTER TABLE game_character ADD COLUMN delete_at TEXT");

      long probesBeforeMigrationCheck = invokeDeleteAtProbeCount();
      try (Connection conn = db.open()) {
        String afterNoAlias = invokeAlivePredicate(db, conn, "");
        String afterAliased = invokeAlivePredicate(db, conn, "ch");
        require("delete_at IS NULL".equals(afterNoAlias),
            "Expected delete_at IS NULL after ALTER TABLE, got: " + afterNoAlias);
        require("ch.delete_at IS NULL".equals(afterAliased),
            "Expected ch.delete_at IS NULL after ALTER TABLE, got: " + afterAliased);
      }
      long probesAfterMigrationCheck = invokeDeleteAtProbeCount();
      require(probesAfterMigrationCheck - probesBeforeMigrationCheck == 1L,
          "Expected exactly 1 probe after ALTER TABLE before caching true, got delta="
              + (probesAfterMigrationCheck - probesBeforeMigrationCheck));
    }
  }

  private static void verifyProbeCacheAndStandaloneFallback(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      seedGuildSchema(db);
      seedCharactersAndGuild(db);
      GuildDao dao = new GuildDao(db);

      long startProbes = invokeDeleteAtProbeCount();
      dao.floatingLabels(List.of("HeroActive", "TargetActive"));
      long afterFirstCall = invokeDeleteAtProbeCount();
      require(afterFirstCall - startProbes == 1L,
          "First call on fresh Database must execute PRAGMA table_info once, delta="
              + (afterFirstCall - startProbes));

      dao.floatingLabels(List.of("HeroActive"));
      dao.memberCount(10L);
      dao.character("HeroActive");
      dao.members(10L);
      dao.applicants(10L);
      dao.search("Alpha", 0, 0, 0, 0);
      GuildDao.Change inviteResult = dao.invite(101L, "AlphaGuild", "HeroActive", "TargetActive");
      require(inviteResult.result() == 0 && inviteResult.changed(),
          "Cached invite() call must still succeed, got: " + inviteResult);

      long afterRepeatedCalls = invokeDeleteAtProbeCount();
      require(afterRepeatedCalls == afterFirstCall,
          "Subsequent calls on same Database must not re-run PRAGMA table_info, extra probes="
              + (afterRepeatedCalls - afterFirstCall));
    }

    try (Connection memConn = DriverManager.getConnection("jdbc:sqlite::memory:")) {
      try (Statement st = memConn.createStatement()) {
        st.execute("CREATE TABLE game_character(id INTEGER PRIMARY KEY, name TEXT NOT NULL, delete_at TEXT)");
      }
      long beforeStandalone = invokeDeleteAtProbeCount();
      String p1 = invokeAlivePredicateStandalone(memConn, "");
      String p2 = invokeAlivePredicateStandalone(memConn, "ch");
      long afterStandalone = invokeDeleteAtProbeCount();
      require("delete_at IS NULL".equals(p1), "Standalone call must return delete_at IS NULL");
      require("ch.delete_at IS NULL".equals(p2), "Standalone aliased call must return ch.delete_at IS NULL");
      require(afterStandalone - beforeStandalone == 2L,
          "Standalone calls without Database context must not be cached, delta="
              + (afterStandalone - beforeStandalone));
    }
  }

  private static void assertUsesActiveNameIndex(
      Connection conn, String label, String sql, String... params) throws Exception {
    List<String> details = new ArrayList<>();
    try (PreparedStatement ps = conn.prepareStatement("EXPLAIN QUERY PLAN " + sql)) {
      for (int i = 0; i < params.length; i++) {
        ps.setString(i + 1, params[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          details.add(rs.getString("detail"));
        }
      }
    }
    String planText = String.join(" | ", details);
    require(planText.contains("USING INDEX idx_character_active_name"),
        label + " query plan must use idx_character_active_name, actual: " + planText);
    require(!planText.contains("SCAN game_character"),
        label + " query plan must not SCAN game_character, actual: " + planText);
  }

  private static void seedGuildSchema(Database db) throws Exception {
    db.applySchema();
    for (String sql : List.of(
        "CREATE TABLE IF NOT EXISTS game_guild(id INTEGER PRIMARY KEY AUTOINCREMENT,guild_id TEXT UNIQUE NOT NULL,"
            + "promotion TEXT NOT NULL DEFAULT '',master_character_id INTEGER NOT NULL DEFAULT 0,"
            + "level INTEGER NOT NULL DEFAULT 1,capacity INTEGER NOT NULL DEFAULT 20,"
            + "novice INTEGER NOT NULL DEFAULT 0,hidden INTEGER NOT NULL DEFAULT 0,"
            + "notice_title TEXT NOT NULL DEFAULT '',notice_content TEXT NOT NULL DEFAULT '',"
            + "notice_writer TEXT NOT NULL DEFAULT '',notice_time INTEGER NOT NULL DEFAULT 0)",
        "CREATE TABLE IF NOT EXISTS guild_member(character_id INTEGER PRIMARY KEY,guild_id INTEGER NOT NULL,"
            + "grade TEXT NOT NULL,title TEXT NOT NULL DEFAULT '',memo TEXT NOT NULL DEFAULT '',"
            + "joined_at INTEGER NOT NULL DEFAULT 0,contribution INTEGER NOT NULL DEFAULT 0,"
            + "coin INTEGER NOT NULL DEFAULT 0)",
        "CREATE TABLE IF NOT EXISTS guild_application(guild_id INTEGER NOT NULL,character_id INTEGER NOT NULL,"
            + "memo TEXT NOT NULL DEFAULT '',created_at INTEGER NOT NULL DEFAULT 0,"
            + "PRIMARY KEY(guild_id,character_id))",
        "CREATE TABLE IF NOT EXISTS guild_invitation(guild_id INTEGER NOT NULL,character_id INTEGER NOT NULL,"
            + "inviter_id INTEGER NOT NULL,created_at INTEGER NOT NULL DEFAULT 0,"
            + "PRIMARY KEY(guild_id,character_id))",
        "CREATE TABLE IF NOT EXISTS guild_rule(key TEXT PRIMARY KEY,value TEXT,source TEXT)",
        "CREATE TABLE IF NOT EXISTS ClassInfo(row_id INTEGER PRIMARY KEY,ClassType INTEGER,Id TEXT,BaseStatusId TEXT)",
        "CREATE TABLE IF NOT EXISTS character_protocol_identity(character_id INTEGER,player_serial INTEGER)",
        "INSERT OR REPLACE INTO ClassInfo VALUES(1,1,'WARRIOR','')",
        "INSERT OR REPLACE INTO account(id,login,password_hash) VALUES(1,'l132-test','x')")) {
      exec(db, sql);
    }
  }

  private static void seedCharactersAndGuild(Database db) throws Exception {
    exec(db, "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,delete_at)"
        + " VALUES(101,1,1,'HeroActive',1,60,NULL)");
    exec(db, "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,delete_at)"
        + " VALUES(102,1,2,'HeroDeleted',1,60,'2026-01-01T00:00:00Z')");
    exec(db, "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,delete_at)"
        + " VALUES(103,1,3,'TargetActive',1,50,NULL)");
    exec(db, "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,delete_at)"
        + " VALUES(104,1,4,'TargetDeleted',1,50,'2026-01-01T00:00:00Z')");
    exec(db, "INSERT INTO game_guild(id,guild_id,master_character_id,level,capacity,novice,hidden)"
        + " VALUES(10,'AlphaGuild',101,3,20,0,0)");
    exec(db, "INSERT INTO guild_member(character_id,guild_id,grade,title) VALUES(101,10,'MASTER','Leader')");
    exec(db, "INSERT INTO guild_member(character_id,guild_id,grade,title) VALUES(102,10,'NORMAL','Ghost')");
  }

  private static String invokeAlivePredicate(Database db, Connection conn, String alias)
      throws Exception {
    Method m = GuildDao.class.getDeclaredMethod(
        "alivePredicate", Database.class, Connection.class, String.class);
    m.setAccessible(true);
    return (String) m.invoke(null, db, conn, alias);
  }

  private static String invokeAlivePredicateStandalone(Connection conn, String alias)
      throws Exception {
    Method m = GuildDao.class.getDeclaredMethod("alivePredicate", Connection.class, String.class);
    m.setAccessible(true);
    return (String) m.invoke(null, conn, alias);
  }

  private static long invokeDeleteAtProbeCount() throws Exception {
    Method m = GuildDao.class.getDeclaredMethod("deleteAtProbeCount");
    m.setAccessible(true);
    return (Long) m.invoke(null);
  }

  private static void exec(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }

  private static void deleteRecursively(Path root) throws Exception {
    if (!Files.exists(root)) {
      return;
    }
    try (var stream = Files.walk(root)) {
      for (Path path : stream.sorted((a, b) -> b.compareTo(a)).toList()) {
        Files.deleteIfExists(path);
      }
    }
  }
}
