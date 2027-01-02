// 【模块职责】验证怪物经验同步对确定性异常立即丢弃、仅对瞬态数据库锁冲突有限次重试并按上限止损。
// 【上游入口与下游输出】通过临时 SQLite、离线 GameContext 与 Session 触发 MonsterExperienceSync.drain 核验重试队列与计数清理。
// 【线程模型与不变量】独立临时库单线程校验；缺失曲线、32 位经验越界与非瞬态 SQL 错误首次即丢弃，瞬态锁冲突达上限后丢弃并清零计数。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整 MonsterExperienceSync 异常白名单或重试上限后运行本回归确认所有断言通过。

package org.jfzr.game;

import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.SQLTransactionRollbackException;
import java.util.Comparator;
import java.util.List;
import java.util.Properties;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.protocol.NpcClassifier;
import org.jfzr.protocol.WaveSpawner;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class MonsterExperienceRetryCapRegression {
  private static final long CHAR_NORMAL = 11L;
  private static final long CHAR_OVERFLOW = 12L;
  private static final String RUN_ID = "run-xp-retry-cap";
  private static final String STAGE_ID = "stage_retry_cap";

  private MonsterExperienceRetryCapRegression() {}

  public static void main(String[] args) throws Exception {
    verifyTransientClassifierWhitelist();
    Path work = Files.createTempDirectory("monster-xp-retry-cap-");
    Path dbPath = work.resolve("fixture.sqlite");
    Path resourceRoot = Path.of("resource-minimal").toAbsolutePath().normalize();
    Properties props = new Properties();
    props.setProperty("singleplayer.rebalance.enabled", "false");
    SoloBalance solo = SoloBalance.from(props);

    try (var db = new Database(dbPath.toString(), solo)) {
      seedDatabase(db);
      ServerConfig config = testConfig(dbPath, resourceRoot, solo);
      try (var ctx = new GameContext(config, db, WaveSpawner.prepareResourceRoot(resourceRoot.toString()))) {
        verifyMissingExpCurveDroppedImmediately(ctx, db);
        verifyGameXpOverflowDroppedImmediately(ctx, db);
        verifyRealSqliteBusyRequeuesThenRecovers(ctx, db);
        verifyTransientLockStopsAtRetryCap(ctx, db);
      } finally {
        NpcClassifier.bindSources(resourceRoot.toString(), null);
      }
    } finally {
      deleteTree(work);
    }
    System.out.println("MonsterExperienceRetryCapRegression PASS");
  }

  private static void verifyTransientClassifierWhitelist() {
    need(MonsterExperienceSync.isTransientDatabaseFailure(
            new IllegalStateException("wrapped", new SQLException("busy", null, 5))),
        "SQLITE_BUSY(5) 应允许重试");
    need(MonsterExperienceSync.isTransientDatabaseFailure(
            new IllegalStateException("wrapped", new SQLException("snapshot", null, 517))),
        "SQLITE_BUSY_SNAPSHOT(517) 扩展码应允许重试");
    need(MonsterExperienceSync.isTransientDatabaseFailure(
            new IllegalStateException("wrapped", new SQLException("locked", null, 6))),
        "SQLITE_LOCKED(6) 应允许重试");
    need(MonsterExperienceSync.isTransientDatabaseFailure(
            new IllegalStateException("wrapped", new SQLException("shared cache", null, 262))),
        "SQLITE_LOCKED_SHAREDCACHE(262) 扩展码应允许重试");
    need(MonsterExperienceSync.isTransientDatabaseFailure(
            new IllegalStateException("wrapped", new SQLException("ioerr", null, 10))),
        "SQLITE_IOERR(10) 应允许重试");
    need(MonsterExperienceSync.isTransientDatabaseFailure(
            new IllegalStateException("wrapped", new SQLTransactionRollbackException("rollback"))),
        "SQLTransientException 应允许重试");
    need(!MonsterExperienceSync.isTransientDatabaseFailure(
            new IllegalStateException("Grant failed", new IllegalStateException("Missing NPC XP level 99"))),
        "确定性配置缺失 IllegalStateException 不得重试");
    need(!MonsterExperienceSync.isTransientDatabaseFailure(
            new IllegalStateException("Grant failed", new IllegalStateException("GameXp exceeds the native signed 32-bit field"))),
        "32 位经验上限越界 IllegalStateException 不得重试");
    need(!MonsterExperienceSync.isTransientDatabaseFailure(
            new IllegalStateException("wrapped", new SQLException("no such table", null, 1))),
        "非瞬态 SQLITE_ERROR 不得重试");
    need(!MonsterExperienceSync.isTransientDatabaseFailure(
            new IllegalArgumentException("bad arg")),
        "IllegalArgumentException 不得重试");
  }

  private static void verifyMissingExpCurveDroppedImmediately(GameContext ctx, Database db) throws Exception {
    long eventsBefore = count(db, "SELECT COUNT(*) FROM character_exp_event");
    Session session = newDungeonSession(null, CHAR_NORMAL, "sector_missing_curve");
    session.questNpc(1001, "mob_missing_curve");
    session.noteQuestDeath(1001);

    MonsterExperienceSync.drain(ctx, session);

    need(session.takeExperienceDeaths().isEmpty(),
        "缺失 monster_exp_curve 配置行应在第 1 次失败后立即出队不再重试");
    need(MonsterExperienceSync.pendingRetryCount(session, 1001) == 0,
        "确定性失败丢弃后不应残留重试计数");
    need(count(db, "SELECT COUNT(*) FROM character_exp_event") == eventsBefore,
        "缺失曲线失败不得写入经验事件");
  }

  private static void verifyGameXpOverflowDroppedImmediately(GameContext ctx, Database db) throws Exception {
    long eventsBefore = count(db, "SELECT COUNT(*) FROM character_exp_event");
    Session session = newDungeonSession(null, CHAR_OVERFLOW, "sector_overflow");
    session.questNpc(1002, "mob_valid");
    session.noteQuestDeath(1002);

    MonsterExperienceSync.drain(ctx, session);

    need(session.takeExperienceDeaths().isEmpty(),
        "GameXp > Integer.MAX_VALUE 应在第 1 次失败后立即出队不再重试");
    need(MonsterExperienceSync.pendingRetryCount(session, 1002) == 0,
        "经验上限越界丢弃后不应残留重试计数");
    need(count(db, "SELECT COUNT(*) FROM character_exp_event") == eventsBefore,
        "经验上限越界失败不得写入经验事件");
  }

  private static void verifyRealSqliteBusyRequeuesThenRecovers(GameContext ctx, Database db) throws Exception {
    var channel = new EmbeddedChannel();
    try {
      Session session = newDungeonSession(channel, CHAR_NORMAL, "sector_busy");
      session.questNpc(2001, "mob_valid");
      session.noteQuestDeath(2001);

      try (Connection locker = db.open(); var lockStmt = locker.createStatement()) {
        lockStmt.execute("BEGIN IMMEDIATE");
        try {
          MonsterExperienceSync.drain(ctx, session);
        } finally {
          lockStmt.execute("ROLLBACK");
        }
      }

      need(MonsterExperienceSync.pendingRetryCount(session, 2001) == 1,
          "真实 SQLITE_BUSY 首次失败后重试计数应为 1");
      List<Integer> queued = session.takeExperienceDeaths();
      need(queued.equals(List.of(2001)),
          "真实 SQLITE_BUSY 应重新入队等待重试，实际=" + queued);

      session.retryExperienceDeath(2001);
      MonsterExperienceSync.drain(ctx, session);

      need(count(db, "SELECT COUNT(*) FROM monster_exp_death WHERE npc_serial=2001") == 1,
          "锁释放后重试应成功落库一次");
      need(session.takeExperienceDeaths().isEmpty(),
          "重试成功后队列应为空");
      need(MonsterExperienceSync.pendingRetryCount(session, 2001) == 0,
          "重试成功后应清理重试计数条目");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void verifyTransientLockStopsAtRetryCap(GameContext ctx, Database db) throws Exception {
    var channel = new EmbeddedChannel();
    try {
      Session session = newDungeonSession(channel, CHAR_NORMAL, "sector_cap");
      session.questNpc(3001, "mob_valid");
      session.noteQuestDeath(3001);

      exec(db, "CREATE TRIGGER xp_persistent_busy BEFORE INSERT ON monster_exp_death"
          + " WHEN NEW.npc_serial=3001"
          + " BEGIN SELECT RAISE(ROLLBACK,'SQLITE_BUSY: simulated persistent lock'); END");
      try {
        for (int attempt = 1; attempt <= MonsterExperienceSync.MAX_TRANSIENT_RETRIES; attempt++) {
          MonsterExperienceSync.drain(ctx, session);
          need(MonsterExperienceSync.pendingRetryCount(session, 3001) == attempt,
              "第 " + attempt + " 次瞬态失败后重试计数应为 " + attempt);
          List<Integer> queued = session.takeExperienceDeaths();
          need(queued.equals(List.of(3001)),
              "第 " + attempt + " 次瞬态失败仍在上限内，应重入队，实际=" + queued);
          session.retryExperienceDeath(3001);
        }

        // 超出上限的最后一次失败应丢弃并清理计数。
        MonsterExperienceSync.drain(ctx, session);
        need(session.takeExperienceDeaths().isEmpty(),
            "超过重试上限后必须丢弃，不得继续重入队");
        need(MonsterExperienceSync.pendingRetryCount(session, 3001) == 0,
            "超限丢弃后必须移除对应 actorSerial 计数条目");
        need(count(db, "SELECT COUNT(*) FROM monster_exp_death WHERE npc_serial=3001") == 0,
            "持续失败超限丢弃后不应写入死亡记录");
      } finally {
        exec(db, "DROP TRIGGER xp_persistent_busy");
      }
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static Session newDungeonSession(EmbeddedChannel channel, long charId, String sector) {
    Session session = new Session("xp-retry-cap-test", channel, Stage.GAME);
    session.characterId((int) charId);
    session.villageEntry(false);
    session.dungeonRunId(RUN_ID);
    session.currentStage(STAGE_ID);
    session.combatSector(sector);
    session.combatPlayerHp(100.0);
    return session;
  }

  private static ServerConfig testConfig(Path dbPath, Path resourceRoot, SoloBalance solo) {
    return new ServerConfig(
        "127.0.0.1", 39138, 39136, 39135, dbPath.toString(), resourceRoot.toString(),
        ServerConfig.FrameMode.FRAMED, 4096, "test", "COMFORTABLE", "127.0.0.1", "WARN",
        false, 65389, false, false, "13", false, 1, 1, 1, 60, false, "", solo);
  }

  private static void seedDatabase(Database db) throws Exception {
    db.applySchema();
    try (var conn = db.open(); var st = conn.createStatement()) {
      st.execute("INSERT OR IGNORE INTO account(id, login, password_hash) VALUES(1, 'xp_cap_acc', '')");
      st.execute("INSERT INTO game_character(id, account_id, slot_index, name, class_id, level, exp) "
          + "VALUES(" + CHAR_NORMAL + ", 1, 0, 'CapNormal', 1, 1, 0),"
          + "(" + CHAR_OVERFLOW + ", 1, 1, 'CapOverflow', 1, 70, " + Integer.MAX_VALUE + ")");
      st.execute("CREATE TABLE IF NOT EXISTS DefaultStatusData("
          + "row_id INTEGER PRIMARY KEY, Key TEXT, StatusType TEXT, Range TEXT)");
      st.execute("CREATE TABLE IF NOT EXISTS vip_effect_status("
          + "vip_step TEXT, step_level INTEGER, status_key TEXT, status_value REAL)");
      st.execute("CREATE TABLE IF NOT EXISTS vip_level_rule("
          + "level INTEGER PRIMARY KEY, tier TEXT, sub INTEGER, min_point INTEGER DEFAULT 0)");
      st.execute("CREATE TABLE IF NOT EXISTS account_vip("
          + "account_id INTEGER PRIMARY KEY, membership_expire INTEGER, vip_point INTEGER DEFAULT 0)");
      st.execute("CREATE TABLE IF NOT EXISTS character_quest_permanent_stat("
          + "character_id INTEGER, status_key TEXT, value REAL)");
      st.execute("CREATE TABLE IF NOT EXISTS character_equipment("
          + "character_id INTEGER, instance_id INTEGER, equip_id INTEGER, slot_key INTEGER)");
      st.execute("CREATE TABLE IF NOT EXISTS character_inventory("
          + "id INTEGER PRIMARY KEY, character_id INTEGER, item_row_id INTEGER, item_id TEXT, "
          + "tab INTEGER DEFAULT 0, slot_key INTEGER, slot_index INTEGER, item_serial INTEGER, "
          + "item_serial_hi INTEGER DEFAULT 0, stack_count INTEGER, grade TEXT, durability REAL, "
          + "enhance_level INTEGER DEFAULT 0, equipped INTEGER DEFAULT 0)");
      st.execute("CREATE TABLE IF NOT EXISTS character_progression("
          + "character_id INTEGER PRIMARY KEY, skill_points INTEGER, updated_at TEXT)");
      st.execute("INSERT OR REPLACE INTO character_progression(character_id, skill_points) "
          + "VALUES(" + CHAR_OVERFLOW + ", 0)");
      st.execute("CREATE TABLE IF NOT EXISTS character_exp_event("
          + "character_id INTEGER, event_key TEXT, amount INTEGER, source TEXT, "
          + "old_level INTEGER, new_level INTEGER, old_exp INTEGER, new_exp INTEGER, "
          + "old_sp INTEGER, new_sp INTEGER, base_amount INTEGER, multiplier REAL, "
          + "UNIQUE(character_id, event_key))");
      st.execute("CREATE TABLE IF NOT EXISTS gameplay_setting(key TEXT PRIMARY KEY, value TEXT)");
      st.execute("INSERT OR REPLACE INTO gameplay_setting(key, value) VALUES('progression.max_level', '70')");
      st.execute("INSERT OR REPLACE INTO gameplay_setting(key, value) VALUES('progression.experience_multiplier', '1')");
      st.execute("CREATE TABLE IF NOT EXISTS character_exp_curve(level INTEGER PRIMARY KEY, required_exp INTEGER)");
      st.execute("INSERT OR REPLACE INTO character_exp_curve(level, required_exp) "
          + "VALUES(1, 10000), (2, 20000), (70, 3000000000)");
      st.execute("CREATE TABLE IF NOT EXISTS skill_level_growth_rule(skill_id TEXT, enabled INTEGER)");
      st.execute("CREATE TABLE IF NOT EXISTS Skill("
          + "Id TEXT, OwnerClassType TEXT, UsableClassTypeList TEXT, SkillType TEXT, "
          + "SkillDetailInfo_MinLevelToLearn INTEGER, SkillDetailInfo_LearnInterval INTEGER, "
          + "SkillDetailInfo_MaxLevel INTEGER, SkillDetailInfo_AutoLearnSkillLevel INTEGER, "
          + "SkillDetailInfo_LimitedLevel INTEGER, SkillDetailInfo_SpToLearn INTEGER)");
      st.execute("CREATE TABLE IF NOT EXISTS SkillPointInfo(row_id INTEGER, Id TEXT)");
      st.execute("CREATE TABLE IF NOT EXISTS SkillPointPerLevelInfo("
          + "row_id INTEGER, LevelRange TEXT, GainSkillPoint INTEGER, _parent_table TEXT, _parent_row_id TEXT)");
      st.execute("CREATE TABLE IF NOT EXISTS ClassInfo(row_id INTEGER PRIMARY KEY, Id TEXT, ClassType INTEGER)");
      st.execute("INSERT OR REPLACE INTO ClassInfo(row_id, Id, ClassType) VALUES(1, 'WARRIOR', 1)");
      st.execute("CREATE TABLE IF NOT EXISTS StageInfo("
          + "row_id INTEGER PRIMARY KEY, Id TEXT, StageType TEXT, Level INTEGER, "
          + "IsStageLevelByPlayer TEXT, EnableGiveExpWhenNpcDie TEXT)");
      st.execute("INSERT OR REPLACE INTO StageInfo VALUES(1, '" + STAGE_ID + "', 'STAGE', 1, 'true', 'true')");
      st.execute("CREATE TABLE IF NOT EXISTS monster_exp_setting(key TEXT PRIMARY KEY, value TEXT)");
      st.execute("INSERT OR REPLACE INTO monster_exp_setting(key, value) VALUES"
          + "('stage_default_give_exp','true'),('npc_default_give_exp','true'),"
          + "('rate_min','0'),('rate_max','2'),('grant_min','1'),('grant_max','10000'),('dead_player_rate','0.5')");
      st.execute("CREATE TABLE IF NOT EXISTS monster_exp_curve(level INTEGER PRIMARY KEY, base_exp INTEGER)");
      st.execute("INSERT OR REPLACE INTO monster_exp_curve(level, base_exp) VALUES(1, 25)");
      st.execute("CREATE TABLE IF NOT EXISTS monster_exp_multiplier(kind TEXT, name TEXT, multiplier REAL)");
      st.execute("INSERT OR REPLACE INTO monster_exp_multiplier(kind, name, multiplier) VALUES"
          + "('CLASS','basic',1.0),('RANK','NORMAL',1.0)");
      st.execute("CREATE TABLE IF NOT EXISTS monster_exp_level_diff("
          + "min_difference INTEGER, max_difference INTEGER, slope REAL, intercept REAL)");
      st.execute("INSERT OR REPLACE INTO monster_exp_level_diff(min_difference, max_difference, slope, intercept) "
          + "VALUES(-200, 200, 0, 1)");
      st.execute("CREATE TABLE IF NOT EXISTS monster_exp_death("
          + "character_id INTEGER, run_id TEXT, stage_id TEXT, sector_id TEXT, npc_serial INTEGER, "
          + "npc_id TEXT, npc_level INTEGER, amount INTEGER, reason TEXT, "
          + "PRIMARY KEY(character_id, run_id, stage_id, npc_serial))");
      st.execute("CREATE TABLE IF NOT EXISTS monster_loot_npc_definition(npc_id TEXT PRIMARY KEY, definition_xml TEXT)");
      st.execute("INSERT OR REPLACE INTO monster_loot_npc_definition VALUES"
          + "('mob_valid', '<item><Level value=\"1\"/><ClassType value=\"basic\"/></item>'),"
          + "('mob_missing_curve', '<item><Level value=\"99\"/><ClassType value=\"basic\"/></item>')");
      st.execute("CREATE TABLE IF NOT EXISTS NamedNpc("
          + "row_id INTEGER PRIMARY KEY, Id TEXT, BaseNpcId TEXT, Rank TEXT, Ignorable TEXT)");
      st.execute("CREATE TABLE IF NOT EXISTS Npc("
          + "row_id INTEGER PRIMARY KEY, Id TEXT, RaceId TEXT, Ignorable TEXT, AiScript TEXT, HpGaugeLine TEXT)");
      st.execute("INSERT OR REPLACE INTO Npc(row_id, Id, RaceId, Ignorable, AiScript) VALUES"
          + "(1, 'mob_valid', 'actor', 'false', 'walk'),"
          + "(2, 'mob_missing_curve', 'actor', 'false', 'walk')");
    }
  }

  private static void exec(Database db, String sql) throws Exception {
    try (var conn = db.open(); var st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static long count(Database db, String sql) throws Exception {
    try (var conn = db.open(); var st = conn.createStatement(); var rs = st.executeQuery(sql)) {
      need(rs.next(), "count query returned no row");
      return rs.getLong(1);
    }
  }

  private static void need(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }

  private static void deleteTree(Path dir) throws Exception {
    if (!Files.exists(dir)) {
      return;
    }
    try (var walk = Files.walk(dir)) {
      for (Path p : walk.sorted(Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(p);
      }
    }
  }
}
