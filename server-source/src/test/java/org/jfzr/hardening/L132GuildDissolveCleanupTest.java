// 【模块职责】验证 GuildGovernance.dissolveGuild 同事务原子清理 12 张公会扩展域表与事务回滚一致性。
// 【上游入口与下游输出】在隔离临时 SQLite 库中校验主动解散、自动解散、最小库兼容、列变体适配与异常回滚。
// 【线程模型与不变量】单线程独立临时库运行，不触碰真实存档；测试结束后自动清理临时目录。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 GuildGovernance.dissolveGuild 或扩展表清理逻辑后必须复跑本回归测试。
package org.jfzr.hardening;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.List;
import org.jfzr.data.Database;
import org.jfzr.data.dao.GuildDao;

public final class L132GuildDissolveCleanupTest {
  private static final long TARGET_GUILD_ID = 10L;
  private static final long RIVAL_GUILD_ID = 20L;
  private static final long TARGET_RUN_ID = 1001L;
  private static final long RIVAL_RUN_ID = 2001L;

  private L132GuildDissolveCleanupTest() {}

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l132-guild-dissolve-cleanup-");
    try {
      verifyBreakupCleansAllTwelveExtensionTables(tempDir.resolve("breakup-full.db"));
      verifyAutoDissolveViaHealMasterCleansAllTwelveTables(tempDir.resolve("autodissolve.db"));
      verifyMinimalSchemaBreakupSucceedsWithoutExtensionTables(tempDir.resolve("minimal.db"));
      verifyColumnVariantSchemaCompatibility(tempDir.resolve("column-variants.db"));
      verifyRollbackAtomicityOnMidTransactionFailure(tempDir.resolve("rollback.db"));
      System.out.println("L132GuildDissolveCleanupTest PASS");
    } finally {
      deleteRecursively(tempDir);
    }
  }

  private static void verifyBreakupCleansAllTwelveExtensionTables(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      seedBaseGuildSchema(db);
      seedAllTwelveExtensionTables(db);
      seedGuildAndExtensionData(db);

      GuildDao dao = new GuildDao(db);
      GuildDao.Dissolution result = dao.breakup(101L, "AlphaGuild");
      require(result.result() == 0 && result.changed(),
          "主动解散应成功，实际结果: " + result);

      assertGuildCompletelyCleaned(db, TARGET_GUILD_ID, TARGET_RUN_ID);
      assertRivalGuildPreservedAndUnpaired(db, RIVAL_GUILD_ID, RIVAL_RUN_ID);
    }
  }

  private static void verifyAutoDissolveViaHealMasterCleansAllTwelveTables(Path dbPath)
      throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      seedBaseGuildSchema(db);
      seedAllTwelveExtensionTables(db);
      seedGuildAndExtensionData(db);

      // 模拟最后一名成员（会长）角色记录缺失，触发 reconcile -> pruneOrphanRows -> healMasterIfMissing -> dissolveGuild
      exec(db, "DELETE FROM game_character WHERE id=101");

      GuildDao dao = new GuildDao(db);
      GuildDao.Transition transition = dao.reconcile(101L);
      require(transition.before() != null && transition.after() == null && transition.changed(),
          "自动解散应清空目标公会，实际转换: " + transition);

      assertGuildCompletelyCleaned(db, TARGET_GUILD_ID, TARGET_RUN_ID);
      assertRivalGuildPreservedAndUnpaired(db, RIVAL_GUILD_ID, RIVAL_RUN_ID);
    }
  }

  private static void verifyMinimalSchemaBreakupSucceedsWithoutExtensionTables(Path dbPath)
      throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      seedBaseGuildSchema(db);
      exec(db, "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,delete_at)"
          + " VALUES(101,1,1,'MinimalMaster',1,60,NULL)");
      exec(db, "INSERT INTO game_guild(id,guild_id,master_character_id,level,capacity,novice,hidden)"
          + " VALUES(10,'MiniGuild',101,1,20,0,0)");
      exec(db, "INSERT INTO guild_member(character_id,guild_id,grade,title)"
          + " VALUES(101,10,'MASTER','Master')");

      GuildDao dao = new GuildDao(db);
      GuildDao.Dissolution result = dao.breakup(101L, "MiniGuild");
      require(result.result() == 0 && result.changed(),
          "最小库主动解散不应抛异常，实际结果: " + result);
      require(countByColumn(db, "game_guild", "id", 10L) == 0,
          "最小库解散后 game_guild 应为 0 行");
    }
  }

  private static void verifyColumnVariantSchemaCompatibility(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      seedBaseGuildSchema(db);
      exec(db, "CREATE TABLE guild_siege_zone(zone_id INTEGER PRIMARY KEY, guild_id INTEGER NOT NULL)");
      exec(db, "CREATE TABLE guild_comp_entry(season_key TEXT NOT NULL, guild_id INTEGER NOT NULL,"
          + " opponent_guild_id INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(season_key, guild_id))");
      exec(db, "CREATE TABLE guild_expedition_contrib(guild_id INTEGER NOT NULL, character_id INTEGER NOT NULL)");

      exec(db, "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,delete_at)"
          + " VALUES(101,1,1,'VariantMaster',1,60,NULL)");
      exec(db, "INSERT INTO game_guild(id,guild_id,master_character_id,level,capacity,novice,hidden)"
          + " VALUES(10,'VarGuild',101,2,20,0,0)");
      exec(db, "INSERT INTO guild_member(character_id,guild_id,grade,title)"
          + " VALUES(101,10,'MASTER','Master')");
      exec(db, "INSERT INTO guild_siege_zone(zone_id,guild_id) VALUES(1,10),(2,20)");
      exec(db, "INSERT INTO guild_comp_entry(season_key,guild_id,opponent_guild_id)"
          + " VALUES('CURRENT',10,20),('CURRENT',20,10)");
      exec(db, "INSERT INTO guild_expedition_contrib(guild_id,character_id) VALUES(10,101),(20,201)");

      GuildDao dao = new GuildDao(db);
      GuildDao.Dissolution result = dao.breakup(101L, "VarGuild");
      require(result.result() == 0 && result.changed(),
          "列变体表结构下解散应成功，实际结果: " + result);
      require(countByColumn(db, "guild_siege_zone", "guild_id", 10L) == 0,
          "guild_siege_zone(guild_id 变体) 目标公会应清空");
      require(countByColumn(db, "guild_siege_zone", "guild_id", 20L) == 1,
          "guild_siege_zone(guild_id 变体) 其他公会应保留");
      require(countByColumn(db, "guild_comp_entry", "guild_id", 10L) == 0,
          "guild_comp_entry(无 is_no_opponent 变体) 目标公会应清空");
      require(countByColumn(db, "guild_comp_entry", "opponent_guild_id", 10L) == 0,
          "guild_comp_entry(无 is_no_opponent 变体) 对手引用应清零");
      require(countByColumn(db, "guild_expedition_contrib", "guild_id", 10L) == 0,
          "guild_expedition_contrib(guild_id 变体) 目标公会应清空");
      require(countByColumn(db, "guild_expedition_contrib", "guild_id", 20L) == 1,
          "guild_expedition_contrib(guild_id 变体) 其他公会应保留");
    }
  }

  private static void verifyRollbackAtomicityOnMidTransactionFailure(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      seedBaseGuildSchema(db);
      seedAllTwelveExtensionTables(db);
      seedGuildAndExtensionData(db);

      // 在 game_guild 删除时触发 SQLite 异常，验证此前 12 张扩展表与基础子表的删除/更新全部回滚
      exec(db, "CREATE TRIGGER trg_abort_guild_delete BEFORE DELETE ON game_guild "
          + "BEGIN SELECT RAISE(ABORT, 'simulated_dissolve_failure'); END");

      GuildDao dao = new GuildDao(db);
      boolean threw = false;
      try {
        dao.breakup(101L, "AlphaGuild");
      } catch (IllegalStateException expected) {
        threw = true;
      }
      require(threw, "game_guild 删除被触发器中止时 breakup 必须抛出异常");

      require(countByColumn(db, "game_guild", "id", TARGET_GUILD_ID) == 1,
          "回滚后 game_guild 必须完整保留");
      require(countByColumn(db, "guild_member", "guild_id", TARGET_GUILD_ID) == 1,
          "回滚后 guild_member 必须完整保留");
      for (String table : List.of(
          "guild_siege_bid",
          "guild_comp_entry",
          "guild_boss_spawn",
          "guild_treasury_dia",
          "guild_management_authority",
          "guild_siege_stats",
          "guild_expedition_run",
          "guild_boss_member_progress",
          "guild_siege_member_progress",
          "guild_siege_ban_skill")) {
        require(countByColumn(db, table, "guild_id", TARGET_GUILD_ID) == 1,
            "回滚后 " + table + " 目标公会数据必须完整保留");
      }
      require(countByColumn(db, "guild_expedition_contrib", "run_id", TARGET_RUN_ID) == 1,
          "回滚后 guild_expedition_contrib 目标公会贡献记录必须完整保留");
      require(countByColumn(db, "guild_siege_zone", "owner_guild_id", TARGET_GUILD_ID) == 1,
          "回滚后 guild_siege_zone 目标公会占领记录必须完整保留");
      require(countByColumn(db, "guild_comp_entry", "opponent_guild_id", TARGET_GUILD_ID) == 1,
          "回滚后对手公会的 opponent_guild_id 配对关系必须完整保留");
    }
  }

  private static void assertGuildCompletelyCleaned(Database db, long guildId, long runId)
      throws Exception {
    require(countByColumn(db, "game_guild", "id", guildId) == 0, "game_guild 残留");
    require(countByColumn(db, "guild_member", "guild_id", guildId) == 0, "guild_member 残留");
    for (String table : List.of(
        "guild_siege_bid",
        "guild_comp_entry",
        "guild_boss_spawn",
        "guild_treasury_dia",
        "guild_management_authority",
        "guild_siege_stats",
        "guild_expedition_run",
        "guild_boss_member_progress",
        "guild_siege_member_progress",
        "guild_siege_ban_skill")) {
      require(countByColumn(db, table, "guild_id", guildId) == 0,
          table + " 不应残留已解散公会数据");
    }
    require(countByColumn(db, "guild_expedition_contrib", "run_id", runId) == 0,
        "guild_expedition_contrib 不应残留已解散公会远征贡献记录");
    require(countByColumn(db, "guild_siege_zone", "owner_guild_id", guildId) == 0,
        "guild_siege_zone 不应残留已解散公会占领记录");
    require(countQuery(db,
        "SELECT COUNT(*) FROM guild_siege_zone WHERE owner_guild_id=? AND state='OCCUPIED'",
        guildId) == 0,
        "guild_siege_zone 不应继续将已解散公会列为 OCCUPIED 防守方");
    require(countByColumn(db, "guild_comp_entry", "opponent_guild_id", guildId) == 0,
        "guild_comp_entry 不应残留指向已解散公会的 opponent_guild_id 引用");
  }

  private static void assertRivalGuildPreservedAndUnpaired(
      Database db, long rivalGuildId, long rivalRunId) throws Exception {
    require(countByColumn(db, "game_guild", "id", rivalGuildId) == 1, "对手公会 game_guild 应保留");
    for (String table : List.of(
        "guild_siege_bid",
        "guild_comp_entry",
        "guild_boss_spawn",
        "guild_treasury_dia",
        "guild_management_authority",
        "guild_siege_stats",
        "guild_expedition_run",
        "guild_boss_member_progress",
        "guild_siege_member_progress",
        "guild_siege_ban_skill")) {
      require(countByColumn(db, table, "guild_id", rivalGuildId) == 1,
          "对手公会在 " + table + " 中的数据应完整保留");
    }
    require(countByColumn(db, "guild_expedition_contrib", "run_id", rivalRunId) == 1,
        "对手公会在 guild_expedition_contrib 中的数据应完整保留");
    require(countByColumn(db, "guild_siege_zone", "owner_guild_id", rivalGuildId) == 1,
        "对手公会在 guild_siege_zone 中的占领记录应完整保留");
    require(countQuery(db,
        "SELECT COUNT(*) FROM guild_comp_entry"
            + " WHERE guild_id=? AND opponent_guild_id=0 AND is_no_opponent=1",
        rivalGuildId) == 1,
        "对手公会在 guild_comp_entry 中应解除配对并置 is_no_opponent=1");
  }

  private static void seedBaseGuildSchema(Database db) throws Exception {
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
        "CREATE TABLE IF NOT EXISTS guild_application(guild_id INTEGER NOT NULL,"
            + "character_id INTEGER NOT NULL,memo TEXT NOT NULL DEFAULT '',"
            + "created_at INTEGER NOT NULL DEFAULT 0,PRIMARY KEY(guild_id,character_id))",
        "CREATE TABLE IF NOT EXISTS guild_invitation(guild_id INTEGER NOT NULL,"
            + "character_id INTEGER NOT NULL,inviter_id INTEGER NOT NULL,"
            + "created_at INTEGER NOT NULL DEFAULT 0,PRIMARY KEY(guild_id,character_id))",
        "CREATE TABLE IF NOT EXISTS guild_rule(key TEXT PRIMARY KEY,value TEXT,source TEXT)",
        "INSERT OR REPLACE INTO account(id,login,password_hash) VALUES(1,'l132-dissolve','x')")) {
      exec(db, sql);
    }
  }

  private static void seedAllTwelveExtensionTables(Database db) throws Exception {
    for (String ddl : List.of(
        "CREATE TABLE IF NOT EXISTS guild_siege_zone("
            + "zone_id INTEGER PRIMARY KEY, owner_guild_id INTEGER NOT NULL,"
            + " occupied_at INTEGER NOT NULL, state TEXT NOT NULL)",
        "CREATE TABLE IF NOT EXISTS guild_siege_bid("
            + "cycle_key TEXT NOT NULL, zone_id INTEGER NOT NULL, guild_id INTEGER NOT NULL,"
            + " bid_point INTEGER NOT NULL, updated_at INTEGER NOT NULL,"
            + " PRIMARY KEY (cycle_key, zone_id, guild_id))",
        "CREATE TABLE IF NOT EXISTS guild_comp_entry("
            + "season_key TEXT NOT NULL, guild_id INTEGER NOT NULL,"
            + " applied INTEGER NOT NULL DEFAULT 0, rating_point INTEGER NOT NULL DEFAULT 1000,"
            + " war_point INTEGER NOT NULL DEFAULT 0, ban_skills_json TEXT NOT NULL DEFAULT '[]',"
            + " opponent_guild_id INTEGER NOT NULL DEFAULT 0,"
            + " is_no_opponent INTEGER NOT NULL DEFAULT 1, state INTEGER NOT NULL DEFAULT 0,"
            + " updated_at INTEGER NOT NULL, PRIMARY KEY (season_key, guild_id))",
        "CREATE TABLE IF NOT EXISTS guild_boss_spawn("
            + "guild_id INTEGER PRIMARY KEY, stage_level INTEGER NOT NULL DEFAULT 1,"
            + " boss_id TEXT NOT NULL DEFAULT '', boss_max_hp INTEGER NOT NULL DEFAULT 0,"
            + " boss_remaining_hp INTEGER NOT NULL DEFAULT 0, state TEXT NOT NULL DEFAULT 'IDLE',"
            + " playing_character_id INTEGER NOT NULL DEFAULT 0,"
            + " playing_player_id TEXT NOT NULL DEFAULT '',"
            + " lock_expires_at INTEGER NOT NULL DEFAULT 0, spawned_at INTEGER NOT NULL DEFAULT 0)",
        "CREATE TABLE IF NOT EXISTS guild_treasury_dia("
            + "guild_id INTEGER PRIMARY KEY, balance INTEGER NOT NULL DEFAULT 0,"
            + " updated_at INTEGER NOT NULL)",
        "CREATE TABLE IF NOT EXISTS guild_management_authority("
            + "guild_id INTEGER NOT NULL, authority_key TEXT NOT NULL,"
            + " granted_mask INTEGER NOT NULL, updated_at INTEGER NOT NULL,"
            + " PRIMARY KEY(guild_id, authority_key))",
        "CREATE TABLE IF NOT EXISTS guild_siege_stats("
            + "guild_id INTEGER PRIMARY KEY, point INTEGER NOT NULL DEFAULT 0,"
            + " attack_win_count INTEGER NOT NULL DEFAULT 0,"
            + " defence_win_count INTEGER NOT NULL DEFAULT 0)",
        "CREATE TABLE IF NOT EXISTS guild_expedition_run("
            + "run_id INTEGER PRIMARY KEY, guild_id INTEGER NOT NULL, guild_name TEXT NOT NULL,"
            + " stage_hash INTEGER NOT NULL, boss_max_hp INTEGER NOT NULL,"
            + " boss_remaining_hp INTEGER NOT NULL, state TEXT NOT NULL,"
            + " started_at INTEGER NOT NULL)",
        "CREATE TABLE IF NOT EXISTS guild_expedition_contrib("
            + "run_id INTEGER NOT NULL, character_id INTEGER NOT NULL,"
            + " player_name TEXT NOT NULL, damage_dealt INTEGER NOT NULL DEFAULT 0,"
            + " clear_points INTEGER NOT NULL DEFAULT 0, diamonds_awarded INTEGER NOT NULL DEFAULT 0,"
            + " updated_at INTEGER NOT NULL, PRIMARY KEY (run_id, character_id))",
        "CREATE TABLE IF NOT EXISTS guild_boss_member_progress("
            + "guild_id INTEGER NOT NULL, character_id INTEGER NOT NULL,"
            + " boss_point INTEGER NOT NULL DEFAULT 0, updated_at INTEGER NOT NULL DEFAULT 0,"
            + " PRIMARY KEY (guild_id, character_id))",
        "CREATE TABLE IF NOT EXISTS guild_siege_member_progress("
            + "guild_id INTEGER NOT NULL, character_id INTEGER NOT NULL,"
            + " siege_coin INTEGER NOT NULL DEFAULT 0, total_siege_point INTEGER NOT NULL DEFAULT 0,"
            + " PRIMARY KEY (guild_id, character_id))",
        "CREATE TABLE IF NOT EXISTS guild_siege_ban_skill("
            + "guild_id INTEGER NOT NULL, cycle_key TEXT NOT NULL,"
            + " skill_list TEXT NOT NULL, updated_at INTEGER NOT NULL,"
            + " PRIMARY KEY (guild_id, cycle_key))")) {
      exec(db, ddl);
    }
  }

  private static void seedGuildAndExtensionData(Database db) throws Exception {
    for (String sql : List.of(
        "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,delete_at)"
            + " VALUES(101,1,1,'AlphaMaster',1,60,NULL)",
        "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,delete_at)"
            + " VALUES(201,1,2,'BetaMaster',1,60,NULL)",
        "INSERT INTO game_guild(id,guild_id,master_character_id,level,capacity,novice,hidden)"
            + " VALUES(10,'AlphaGuild',101,5,20,0,0),(20,'BetaGuild',201,5,20,0,0)",
        "INSERT INTO guild_member(character_id,guild_id,grade,title)"
            + " VALUES(101,10,'MASTER','AlphaLeader'),(201,20,'MASTER','BetaLeader')",
        "INSERT INTO guild_siege_zone(zone_id,owner_guild_id,occupied_at,state)"
            + " VALUES(1,10,1700000000,'OCCUPIED'),(2,20,1700000000,'OCCUPIED')",
        "INSERT INTO guild_siege_bid(cycle_key,zone_id,guild_id,bid_point,updated_at)"
            + " VALUES('2026W01',1,10,9999,1700000001),('2026W01',1,20,5000,1700000002)",
        "INSERT INTO guild_comp_entry(season_key,guild_id,applied,rating_point,war_point,"
            + "opponent_guild_id,is_no_opponent,state,updated_at)"
            + " VALUES('CURRENT',10,1,1200,50,20,0,2,1700000001),"
            + " ('CURRENT',20,1,1150,40,10,0,2,1700000002)",
        "INSERT INTO guild_boss_spawn(guild_id,stage_level,boss_id,boss_max_hp,boss_remaining_hp,state)"
            + " VALUES(10,2,'GuildBoss_Stage02',10000,5000,'ACTIVE'),"
            + " (20,1,'GuildBoss_Stage01',8000,8000,'ACTIVE')",
        "INSERT INTO guild_treasury_dia(guild_id,balance,updated_at)"
            + " VALUES(10,500,1700000001),(20,300,1700000002)",
        "INSERT INTO guild_management_authority(guild_id,authority_key,granted_mask,updated_at)"
            + " VALUES(10,'SIEGE',3,1700000001),(20,'SIEGE',3,1700000002)",
        "INSERT INTO guild_siege_stats(guild_id,point,attack_win_count,defence_win_count)"
            + " VALUES(10,300,2,1),(20,200,1,1)",
        "INSERT INTO guild_expedition_run(run_id,guild_id,guild_name,stage_hash,boss_max_hp,"
            + "boss_remaining_hp,state,started_at)"
            + " VALUES(1001,10,'AlphaGuild',101,50000,10000,'ACTIVE',1700000001),"
            + " (2001,20,'BetaGuild',101,50000,20000,'ACTIVE',1700000002)",
        "INSERT INTO guild_expedition_contrib(run_id,character_id,player_name,damage_dealt,"
            + "clear_points,diamonds_awarded,updated_at)"
            + " VALUES(1001,101,'AlphaMaster',40000,100,10,1700000001),"
            + " (2001,201,'BetaMaster',30000,80,8,1700000002)",
        "INSERT INTO guild_boss_member_progress(guild_id,character_id,boss_point,updated_at)"
            + " VALUES(10,101,250,1700000001),(20,201,180,1700000002)",
        "INSERT INTO guild_siege_member_progress(guild_id,character_id,siege_coin,total_siege_point)"
            + " VALUES(10,101,50,120),(20,201,40,90)",
        "INSERT INTO guild_siege_ban_skill(guild_id,cycle_key,skill_list,updated_at)"
            + " VALUES(10,'2026W01','[101,102]',1700000001),(20,'2026W01','[201]',1700000002)")) {
      exec(db, sql);
    }
  }

  private static int countByColumn(Database db, String table, String column, long id)
      throws Exception {
    return countQuery(db, "SELECT COUNT(*) FROM " + table + " WHERE " + column + "=?", id);
  }

  private static int countQuery(Database db, String sql, long param) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, param);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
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
