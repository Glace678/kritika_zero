// 【模块职责】验证 MonsterExperienceSync.publishDeath 入账与下发异常隔离及不可重试参数异常丢弃。
// 【上游入口与下游输出】通过临时 SQLite 与离线 GameContext/Session 触发 drain，核验数据库与重试队列状态。
// 【线程模型与不变量】单线程独立临时库，不触碰生产库；已入账下发失败和参数异常不得重新入队。
// 【安全修改指南（供人类与轻量 AI 阅读）】保留下发抛错、包装与直抛 IllegalArgumentException、可恢复 DB 失败重试与正常下发断言。
package org.jfzr.game;

import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.file.Files;
import java.nio.file.Path;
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

public final class MonsterExperienceSyncExceptionIsolationRegression {
  private static final long CHAR_ID = 7L;
  private static final String RUN_ID = "run-xp-isolation";
  private static final String STAGE_ON = "stage_xp_on";

  private MonsterExperienceSyncExceptionIsolationRegression() {}

  public static void main(String[] args) throws Exception {
    Path work = Files.createTempDirectory("monster-xp-sync-isolation-");
    Path dbPath = work.resolve("fixture.sqlite");
    Path resourceRoot = Path.of("resource-minimal").toAbsolutePath().normalize();
    Properties props = new Properties();
    props.setProperty("singleplayer.rebalance.enabled", "false");
    SoloBalance solo = SoloBalance.from(props);

    try (var db = new Database(dbPath.toString(), solo)) {
      seedDatabase(db);
      ServerConfig config = testConfig(dbPath, resourceRoot, solo);
      try (var ctx = new GameContext(config, db, WaveSpawner.prepareResourceRoot(resourceRoot.toString()))) {
        verifyPublicationFailureDoesNotRequeue(ctx, db);
        verifyWrappedIllegalArgumentDoesNotRequeue(ctx, db);
        verifyDirectIllegalArgumentDoesNotRequeue(ctx, db);
        verifyRecoverableDbFailureRequeuesAndRetries(ctx, db);
        verifyHappyPathPublishesPackets(ctx, db);
      } finally {
        NpcClassifier.bindSources(resourceRoot.toString(), null);
      }
    } finally {
      deleteTree(work);
    }
    System.out.println("MonsterExperienceSyncExceptionIsolationRegression PASS");
  }

  private static void verifyPublicationFailureDoesNotRequeue(GameContext ctx, Database db) throws Exception {
    Session session = newDungeonSession(null, "sector_1");
    session.questNpc(101, "hostile_base");
    session.noteQuestDeath(101);

    MonsterExperienceSync.drain(ctx, session);

    need(count(db, "SELECT COUNT(*) FROM monster_exp_death WHERE npc_serial=101") == 1,
        "XP death should be persisted even when publication fails");
    need(count(db, "SELECT COUNT(*) FROM character_exp_event") == 1,
        "XP event should be committed once");
    long expAfterFirst = count(db, "SELECT SUM(amount) FROM character_exp_event");
    need(expAfterFirst > 0, "XP amount should be positive");
    need(session.takeExperienceDeaths().isEmpty(),
        "Publication failure must NOT requeue actor via retryExperienceDeath");

    session.combatSector("sector_2");
    MonsterExperienceSync.drain(ctx, session);
    need(count(db, "SELECT COUNT(*) FROM monster_exp_death WHERE npc_serial=101") == 1,
        "Sector switch after publication failure must NOT cause duplicate death row");
    need(count(db, "SELECT SUM(amount) FROM character_exp_event") == expAfterFirst,
        "Sector switch after publication failure must NOT grant double XP");
  }

  private static void verifyWrappedIllegalArgumentDoesNotRequeue(GameContext ctx, Database db) throws Exception {
    long eventsBefore = count(db, "SELECT COUNT(*) FROM character_exp_event");

    // Missing NPC definition -> MonsterExperienceDao.grantDeath throws IllegalArgumentException,
    // wrapped by MonsterExperienceDao.death in IllegalStateException.
    Session missingNpcSession = newDungeonSession(null, "sector_1");
    missingNpcSession.questNpc(102, "hostile_missing_def");
    missingNpcSession.noteQuestDeath(102);
    MonsterExperienceSync.drain(ctx, missingNpcSession);
    need(missingNpcSession.takeExperienceDeaths().isEmpty(),
        "Wrapped IllegalArgumentException (missing NPC definition) must NOT requeue");

    // Unknown stage -> MonsterExperienceDao.stage throws IllegalArgumentException,
    // wrapped by MonsterExperienceDao.death in IllegalStateException.
    Session unknownStageSession = newDungeonSession(null, "sector_1");
    unknownStageSession.currentStage("stage_unknown_404");
    unknownStageSession.questNpc(103, "hostile_base");
    unknownStageSession.noteQuestDeath(103);
    MonsterExperienceSync.drain(ctx, unknownStageSession);
    need(unknownStageSession.takeExperienceDeaths().isEmpty(),
        "Wrapped IllegalArgumentException (unknown stage) must NOT requeue");

    need(count(db, "SELECT COUNT(*) FROM character_exp_event") == eventsBefore,
        "Invalid config deaths must not grant XP");
  }

  private static void verifyDirectIllegalArgumentDoesNotRequeue(GameContext ctx, Database db) throws Exception {
    long eventsBefore = count(db, "SELECT COUNT(*) FROM character_exp_event");
    // Null combatSector -> MonsterExperienceDao.death directly throws IllegalArgumentException.
    Session session = newDungeonSession(null, null);
    session.questNpc(104, "hostile_base");
    session.noteQuestDeath(104);

    MonsterExperienceSync.drain(ctx, session);

    need(session.takeExperienceDeaths().isEmpty(),
        "Direct IllegalArgumentException (null sector) must NOT requeue");
    need(count(db, "SELECT COUNT(*) FROM character_exp_event") == eventsBefore,
        "Direct IllegalArgumentException must not grant XP");
  }

  private static void verifyRecoverableDbFailureRequeuesAndRetries(GameContext ctx, Database db) throws Exception {
    var channel = new EmbeddedChannel();
    try {
      Session session = newDungeonSession(channel, "sector_retry");
      session.questNpc(202, "hostile_base");
      session.noteQuestDeath(202);

      exec(db, "CREATE TRIGGER xp_transient_fault BEFORE INSERT ON monster_exp_death"
          + " BEGIN SELECT RAISE(ROLLBACK,'transient-db-lock'); END");
      try {
        MonsterExperienceSync.drain(ctx, session);
      } finally {
        exec(db, "DROP TRIGGER xp_transient_fault");
      }

      need(count(db, "SELECT COUNT(*) FROM monster_exp_death WHERE npc_serial=202") == 0,
          "Rolled-back transaction must not persist death");
      List<Integer> requeued = session.takeExperienceDeaths();
      need(requeued.equals(List.of(202)),
          "Recoverable DB failure must requeue actor 202, got " + requeued);

      // Re-enqueue and verify retry succeeds once fault clears.
      session.retryExperienceDeath(202);
      MonsterExperienceSync.drain(ctx, session);
      need(count(db, "SELECT COUNT(*) FROM monster_exp_death WHERE npc_serial=202") == 1,
          "Retry after transient DB fault must persist death once");
      need(session.takeExperienceDeaths().isEmpty(),
          "Queue must be empty after successful retry");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void verifyHappyPathPublishesPackets(GameContext ctx, Database db) throws Exception {
    var channel = new EmbeddedChannel();
    try {
      Session session = newDungeonSession(channel, "sector_happy");
      session.questNpc(303, "hostile_base");
      session.noteQuestDeath(303);

      MonsterExperienceSync.drain(ctx, session);

      need(count(db, "SELECT COUNT(*) FROM monster_exp_death WHERE npc_serial=303") == 1,
          "Happy path must persist death");
      need(session.takeExperienceDeaths().isEmpty(),
          "Happy path must leave retry queue empty");
      need(!channel.outboundMessages().isEmpty(),
          "Happy path must publish progression packets");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static Session newDungeonSession(EmbeddedChannel channel, String sector) {
    Session session = new Session("xp-iso-test", channel, Stage.GAME);
    session.characterId((int) CHAR_ID);
    session.villageEntry(false);
    session.dungeonRunId(RUN_ID);
    session.currentStage(STAGE_ON);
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
      st.execute("INSERT OR IGNORE INTO account(id, login, password_hash) VALUES(1, 'xp_iso_acc', '')");
      st.execute("INSERT INTO game_character(id, account_id, slot_index, name, class_id, level, exp) "
          + "VALUES(" + CHAR_ID + ", 1, 0, 'XpIsoHero', 1, 1, 0)");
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
      st.execute("CREATE TABLE IF NOT EXISTS character_exp_event("
          + "character_id INTEGER, event_key TEXT, amount INTEGER, source TEXT, "
          + "old_level INTEGER, new_level INTEGER, old_exp INTEGER, new_exp INTEGER, "
          + "old_sp INTEGER, new_sp INTEGER, base_amount INTEGER, multiplier REAL, "
          + "UNIQUE(character_id, event_key))");
      st.execute("CREATE TABLE IF NOT EXISTS gameplay_setting(key TEXT PRIMARY KEY, value TEXT)");
      st.execute("INSERT OR REPLACE INTO gameplay_setting(key, value) VALUES('progression.max_level', '70')");
      st.execute("INSERT OR REPLACE INTO gameplay_setting(key, value) VALUES('progression.experience_multiplier', '1')");
      st.execute("CREATE TABLE IF NOT EXISTS character_exp_curve(level INTEGER PRIMARY KEY, required_exp INTEGER)");
      st.execute("INSERT OR REPLACE INTO character_exp_curve(level, required_exp) VALUES(1, 10000), (2, 20000)");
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
      st.execute("INSERT OR REPLACE INTO StageInfo VALUES(1, '" + STAGE_ON + "', 'STAGE', 1, 'true', 'true')");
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
          + "PRIMARY KEY(character_id, run_id, stage_id, sector_id, npc_serial))");
      st.execute("CREATE TABLE IF NOT EXISTS monster_loot_npc_definition(npc_id TEXT PRIMARY KEY, definition_xml TEXT)");
      st.execute("INSERT OR REPLACE INTO monster_loot_npc_definition VALUES("
          + "'hostile_base', '<item><Level value=\"1\"/><ClassType value=\"basic\"/></item>')");
      st.execute("CREATE TABLE IF NOT EXISTS NamedNpc("
          + "row_id INTEGER PRIMARY KEY, Id TEXT, BaseNpcId TEXT, Rank TEXT, Ignorable TEXT)");
      st.execute("CREATE TABLE IF NOT EXISTS Npc("
          + "row_id INTEGER PRIMARY KEY, Id TEXT, RaceId TEXT, Ignorable TEXT, AiScript TEXT, HpGaugeLine TEXT)");
      st.execute("INSERT OR REPLACE INTO Npc(row_id, Id, RaceId, Ignorable, AiScript) VALUES"
          + "(1, 'hostile_base', 'actor', 'false', 'walk'),"
          + "(2, 'hostile_missing_def', 'actor', 'false', 'walk')");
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
