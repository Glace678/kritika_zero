// 【模块职责】定向回归公会待审清理（clearPending）行为、character_id 二级索引命中与事务回滚隔离。
// 【上游入口与下游输出】构造独立临时 SQLite 库驱动 GuildDao，校验待审记录清理、EXPLAIN QUERY PLAN 与幂等建索引。
// 【线程模型与不变量】隔离临时目录运行，不触碰真实存档；索引初始化在独立 WriteTxn 提交，不受业务回滚污染。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 GuildDao.transaction 或 GuildMembership.clearPending 后需复跑本测试。
package org.jfzr.hardening;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import org.jfzr.data.Database;
import org.jfzr.data.dao.GuildDao;

public final class L132GuildPendingClearIndexTest {
  private L132GuildPendingClearIndexTest() {}

  public static void main(String[] args) throws Exception {
    verifyClearPendingAndQueryPlan();
    verifyMultiDaoIdempotencyAndRollbackIsolation();
    verifySlimDatabaseDeferredIndexCreation();
    System.out.println("L132GuildPendingClearIndexTest: ALL PASSED");
  }

  private static void verifyClearPendingAndQueryPlan() throws Exception {
    Path dir = Files.createTempDirectory("l132-guild-clear-");
    Database db = new Database(dir.resolve("guild.db").toString());
    try {
      seedBaseSchema(db, true);
      addCharacter(db, 101L, 1, "MasterA", 50, 5000L);
      addCharacter(db, 102L, 2, "CreatorB", 50, 5000L);
      addCharacter(db, 103L, 3, "JoinerC", 50, 5000L);
      addCharacter(db, 104L, 4, "BystanderD", 50, 5000L);

      GuildDao dao = new GuildDao(db);
      GuildDao.Change createdA = dao.create(101L, "GuildAlpha", "AlphaPromo");
      require(createdA.result() == 0 && createdA.changed(), "创建 GuildAlpha 失败");
      long guildAlphaId = createdA.guild().oid();

      // 为角色 102/103/104 写入申请与邀请记录
      insertPending(db, guildAlphaId, 102L, 101L);
      insertPending(db, guildAlphaId, 103L, 101L);
      insertPending(db, guildAlphaId, 104L, 101L);

      // 场景 1a：角色 102 创建公会触发 insertMember -> clearPending
      GuildDao.Change createdB = dao.create(102L, "GuildBeta", "BetaPromo");
      require(createdB.result() == 0 && createdB.changed(), "创建 GuildBeta 失败");
      assertPendingCounts(db, 102L, 0, 0, "创建公会后角色 102 待审记录未清空");
      assertPendingCounts(db, 103L, 1, 1, "角色 102 创建公会不应误删角色 103 待审记录");
      assertPendingCounts(db, 104L, 1, 1, "角色 102 创建公会不应误删角色 104 待审记录");

      // 场景 1b：角色 103 被批准加入 GuildAlpha 触发 insertMember -> clearPending
      GuildDao.Change approved = dao.approve(101L, "GuildAlpha", 103L, true);
      require(approved.result() == 0 && approved.changed(), "批准角色 103 加入失败");
      assertPendingCounts(db, 103L, 0, 0, "加入公会后角色 103 待审记录未清空");
      assertPendingCounts(db, 104L, 1, 1, "角色 103 加入公会不应误删角色 104 待审记录");

      // 场景 1c：为已在会角色 103 人工补入待审残留后退出公会触发 leave -> clearPending
      insertPending(db, createdB.guild().oid(), 103L, 102L);
      assertPendingCounts(db, 103L, 1, 1, "角色 103 退会前待审前置数据缺失");
      GuildDao.Change left = dao.leave(103L, "GuildAlpha");
      require(left.result() == 0 && left.changed(), "角色 103 退出 GuildAlpha 失败");
      assertPendingCounts(db, 103L, 0, 0, "退出公会后角色 103 待审记录未清空");
      assertPendingCounts(db, 104L, 1, 1, "角色 103 退出公会不应误删角色 104 待审记录");

      // 场景 2：EXPLAIN QUERY PLAN 命中二级索引而非全表 SCAN
      assertDeleteUsesIndex(
          db,
          "DELETE FROM guild_application WHERE character_id=?",
          "idx_guild_application_character");
      assertDeleteUsesIndex(
          db,
          "DELETE FROM guild_invitation WHERE character_id=?",
          "idx_guild_invitation_character");
    } finally {
      cleanupDir(dir);
    }
  }

  private static void verifyMultiDaoIdempotencyAndRollbackIsolation() throws Exception {
    Path dir = Files.createTempDirectory("l132-guild-rollback-");
    Database db = new Database(dir.resolve("guild.db").toString());
    try {
      seedBaseSchema(db, true);
      addCharacter(db, 201L, 1, "RollbackUser", 50, 5000L);
      addCharacter(db, 202L, 2, "SecondUser", 50, 5000L);

      // 在首次业务写前安装触发器，强制业务 WriteTxn 回滚
      exec(db, "CREATE TRIGGER trg_abort_guild_insert BEFORE INSERT ON game_guild "
          + "BEGIN SELECT RAISE(ABORT, 'forced business rollback'); END");

      GuildDao firstDao = new GuildDao(db);
      boolean threw = false;
      try {
        firstDao.create(201L, "RollbackGuild", "Promo");
      } catch (IllegalStateException expected) {
        threw = true;
      }
      require(threw, "预期首次业务事务应因触发器而抛出异常并回滚");
      require(firstDao.find(0L, "RollbackGuild") == null, "业务回滚后不应残留 RollbackGuild");

      // 独立事务提交的索引必须已落盘，不受业务回滚影响
      require(indexExists(db, "idx_guild_application_character"), "业务回滚后申请表索引丢失");
      require(indexExists(db, "idx_guild_invitation_character"), "业务回滚后邀请表索引丢失");

      // 移除触发器，使用同一 Database 的第二个 GuildDao 实例执行写操作，验证幂等且正常提交
      exec(db, "DROP TRIGGER trg_abort_guild_insert");
      GuildDao secondDao = new GuildDao(db);
      GuildDao.Change created = secondDao.create(202L, "HealthyGuild", "Promo");
      require(created.result() == 0 && created.changed(), "第二 GuildDao 实例创建公会失败");
      assertDeleteUsesIndex(
          db,
          "DELETE FROM guild_application WHERE character_id=?",
          "idx_guild_application_character");
      assertDeleteUsesIndex(
          db,
          "DELETE FROM guild_invitation WHERE character_id=?",
          "idx_guild_invitation_character");
    } finally {
      cleanupDir(dir);
    }
  }

  private static void verifySlimDatabaseDeferredIndexCreation() throws Exception {
    Path dir = Files.createTempDirectory("l132-guild-slim-");
    Database db = new Database(dir.resolve("guild.db").toString());
    try {
      // 精简库初始化时不创建 guild_application / guild_invitation
      seedBaseSchema(db, false);
      addCharacter(db, 301L, 1, "SlimUser", 50, 5000L);

      GuildDao dao = new GuildDao(db);
      GuildDao.Transition transition = dao.reconcile(301L);
      require(transition != null, "精简库 reconcile 不应失败");
      require(!indexExists(db, "idx_guild_application_character"), "缺表时不应存在申请表索引");
      require(!indexExists(db, "idx_guild_invitation_character"), "缺表时不应存在邀请表索引");

      // 后续补建两张待审表后，再次通过同一 Database 触发 transaction 应自动补建索引
      createPendingTables(db);
      GuildDao secondDao = new GuildDao(db);
      GuildDao.Change created = secondDao.create(301L, "SlimGuild", "Promo");
      require(created.result() == 0 && created.changed(), "补表后创建公会失败");
      require(indexExists(db, "idx_guild_application_character"), "补表后未创建申请表索引");
      require(indexExists(db, "idx_guild_invitation_character"), "补表后未创建邀请表索引");
    } finally {
      cleanupDir(dir);
    }
  }

  private static void assertDeleteUsesIndex(Database db, String deleteSql, String expectedIndex)
      throws Exception {
    List<String> details = new ArrayList<>();
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement("EXPLAIN QUERY PLAN " + deleteSql)) {
      ps.setLong(1, 104L);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          details.add(rs.getString("detail"));
        }
      }
    }
    String plan = String.join(" | ", details);
    require(plan.contains("SEARCH") && plan.contains(expectedIndex),
        "执行计划未命中索引 " + expectedIndex + "，实际计划: " + plan);
    require(!plan.contains("SCAN"),
        "执行计划仍包含全表/全索引 SCAN，实际计划: " + plan);
  }

  private static void seedBaseSchema(Database db, boolean includePendingTables) throws Exception {
    db.applySchema();
    for (String sql : List.of(
        "CREATE TABLE IF NOT EXISTS game_guild(id INTEGER PRIMARY KEY AUTOINCREMENT,"
            + "guild_id TEXT UNIQUE NOT NULL,promotion TEXT NOT NULL DEFAULT '',"
            + "master_character_id INTEGER NOT NULL DEFAULT 0,level INTEGER NOT NULL DEFAULT 1,"
            + "capacity INTEGER NOT NULL DEFAULT 20,novice INTEGER NOT NULL DEFAULT 0,"
            + "hidden INTEGER NOT NULL DEFAULT 0,notice_title TEXT NOT NULL DEFAULT '',"
            + "notice_content TEXT NOT NULL DEFAULT '',notice_writer TEXT NOT NULL DEFAULT '',"
            + "notice_time INTEGER NOT NULL DEFAULT 0)",
        "CREATE TABLE IF NOT EXISTS guild_member(character_id INTEGER PRIMARY KEY,"
            + "guild_id INTEGER NOT NULL,grade TEXT NOT NULL,title TEXT NOT NULL DEFAULT '',"
            + "memo TEXT NOT NULL DEFAULT '',joined_at INTEGER NOT NULL DEFAULT 0,"
            + "contribution INTEGER NOT NULL DEFAULT 0,coin INTEGER NOT NULL DEFAULT 0)",
        "CREATE TABLE IF NOT EXISTS character_novice_guild(character_id INTEGER PRIMARY KEY,"
            + "state TEXT,updated_at INTEGER)",
        "CREATE TABLE IF NOT EXISTS guild_rule(key TEXT PRIMARY KEY,value TEXT,source TEXT)",
        "CREATE TABLE IF NOT EXISTS character_protocol_identity(character_id INTEGER,player_serial INTEGER)",
        "INSERT OR REPLACE INTO account(id,login,password_hash) VALUES(1,'l132-test','x')",
        "INSERT OR REPLACE INTO guild_rule(key,value,source) VALUES"
            + "('novice_leave_level','20','test'),"
            + "('novice_join_level','1','test'),"
            + "('MaxApplicantCount','10','test'),"
            + "('DefaultMaxGuildMember','20','test'),"
            + "('GuildCreatableLevel','15','test'),"
            + "('CostToCreateGuild','100','test'),"
            + "('MaxGuildIdLength','24','test'),"
            + "('MaxPromotion','64','test')")) {
      exec(db, sql);
    }
    if (includePendingTables) {
      createPendingTables(db);
    }
  }

  private static void createPendingTables(Database db) throws Exception {
    exec(db, "CREATE TABLE IF NOT EXISTS guild_application(guild_id INTEGER NOT NULL,"
        + "character_id INTEGER NOT NULL,memo TEXT NOT NULL DEFAULT '',"
        + "created_at INTEGER NOT NULL DEFAULT 0,PRIMARY KEY(guild_id,character_id))");
    exec(db, "CREATE TABLE IF NOT EXISTS guild_invitation(guild_id INTEGER NOT NULL,"
        + "character_id INTEGER NOT NULL,inviter_id INTEGER NOT NULL,"
        + "created_at INTEGER NOT NULL DEFAULT 0,PRIMARY KEY(guild_id,character_id))");
  }

  private static void addCharacter(Database db, long id, int slot, String name, int level, long gold)
      throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,exp,gold)"
                + " VALUES(?,1,?,?,1,?,0,?)")) {
      ps.setLong(1, id);
      ps.setInt(2, slot);
      ps.setString(3, name);
      ps.setInt(4, level);
      ps.setLong(5, gold);
      ps.executeUpdate();
    }
  }

  private static void insertPending(Database db, long guildId, long characterId, long inviterId)
      throws Exception {
    try (Connection conn = db.open()) {
      try (PreparedStatement app = conn.prepareStatement(
          "INSERT OR REPLACE INTO guild_application(guild_id,character_id,memo,created_at) VALUES(?,?,'m',1)")) {
        app.setLong(1, guildId);
        app.setLong(2, characterId);
        app.executeUpdate();
      }
      try (PreparedStatement inv = conn.prepareStatement(
          "INSERT OR REPLACE INTO guild_invitation(guild_id,character_id,inviter_id,created_at) VALUES(?,?,?,1)")) {
        inv.setLong(1, guildId);
        inv.setLong(2, characterId);
        inv.setLong(3, inviterId);
        inv.executeUpdate();
      }
    }
  }

  private static void assertPendingCounts(
      Database db, long characterId, int expectedApps, int expectedInvs, String message)
      throws Exception {
    int apps = countByCharacter(db, "guild_application", characterId);
    int invs = countByCharacter(db, "guild_invitation", characterId);
    require(apps == expectedApps && invs == expectedInvs,
        message + " (expected app=" + expectedApps + ", inv=" + expectedInvs
            + "; actual app=" + apps + ", inv=" + invs + ")");
  }

  private static int countByCharacter(Database db, String table, long characterId)
      throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "SELECT count(*) FROM " + table + " WHERE character_id=?")) {
      ps.setLong(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        require(rs.next(), "count 查询无返回行");
        return rs.getInt(1);
      }
    }
  }

  private static boolean indexExists(Database db, String indexName) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "SELECT 1 FROM sqlite_master WHERE type='index' AND name=? LIMIT 1")) {
      ps.setString(1, indexName);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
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

  private static void cleanupDir(Path dir) throws Exception {
    if (!Files.exists(dir)) {
      return;
    }
    try (var stream = Files.walk(dir)) {
      List<Path> paths = stream.sorted((a, b) -> b.compareTo(a)).toList();
      for (Path path : paths) {
        Files.deleteIfExists(path);
      }
    }
  }
}
