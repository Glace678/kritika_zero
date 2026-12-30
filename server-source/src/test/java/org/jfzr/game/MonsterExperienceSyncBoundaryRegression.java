// 【模块职责】验证 MonsterExperienceSync 的持久化与发包异常边界、参数异常丢弃与跨扇区重试幂等。
// 【上游入口与下游输出】通过真实 GameContext、EmbeddedChannel 与隔离 SQLite 调用 MonsterExperienceSync.drain。
// 【线程模型与不变量】单线程独立临时库；发包失败与参数异常严禁重入死亡队列，瞬态库错可安全跨扇区重试一次。
// 【安全修改指南（供人类与轻量 AI 阅读）】保留发包失败不重入、配置缺失丢弃及跨扇区重试幂等三类回归断言。
package org.jfzr.game;

import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.protocol.WaveSpawner;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class MonsterExperienceSyncBoundaryRegression {
  private MonsterExperienceSyncBoundaryRegression() {}

  public static void main(String[] args) throws Exception {
    Path work = Files.createTempDirectory("monster-xp-sync-boundary-");
    Path dbPath = work.resolve("fixture.sqlite");
    Path resourceRoot = Path.of("resource-minimal").toAbsolutePath().normalize();
    SoloBalance solo = new SoloBalance(false, 0, 0, 0, 1, 100, 0);
    try (var db = new Database(dbPath.toString(), solo)) {
      seedDatabase(db);
      ServerConfig config = testConfig(dbPath, resourceRoot, solo);
      try (var ctx = new GameContext(config, db, WaveSpawner.prepareResourceRoot(resourceRoot.toString()))) {
        verifyPublishFailureDoesNotRequeue(ctx, db);
        verifyInvalidArgumentDroppedWithoutRetry(ctx, db);
        verifyTransientFailureRetriesOnceAcrossSectorSwitch(ctx, db);
      }
    } finally {
      deleteTree(work);
    }
    System.out.println("MonsterExperienceSyncBoundaryRegression PASS");
  }

  private static void verifyPublishFailureDoesNotRequeue(GameContext ctx, Database db) throws Exception {
    Session session = activeDungeonSession(null, "run-pub-fail", "stage_ok", "sec1");
    session.questNpc(5001, "poc2_mob");
    session.noteQuestDeath(5001);
    MonsterExperienceSync.drain(ctx, session);
    need(session.takeExperienceDeaths().isEmpty(),
        "publish failure must not re-queue actorSerial via retryExperienceDeath");
    need(queryLong(db, "SELECT exp FROM game_character WHERE id=7") == 100L,
        "XP must stay committed once after publish failure");
    need(queryLong(db, "SELECT COUNT(*) FROM monster_exp_death WHERE npc_serial=5001") == 1L,
        "single monster_exp_death row expected");
    need(queryLong(db, "SELECT COUNT(*) FROM character_exp_event") == 1L,
        "single character_exp_event row expected");
    session.combatSector("sec2");
    session.questNpc(5001, "poc2_mob");
    session.noteQuestDeath(5001);
    MonsterExperienceSync.drain(ctx, session);
    need(queryLong(db, "SELECT exp FROM game_character WHERE id=7") == 100L,
        "sector switch replay must not double-credit");
  }

  private static void verifyInvalidArgumentDroppedWithoutRetry(GameContext ctx, Database db) throws Exception {
    var channel = new EmbeddedChannel();
    try {
      Session session = activeDungeonSession(channel, "run-bad-arg", "stage_ok", "sec1");
      session.questNpc(6001, "missing_def_mob");
      session.noteQuestDeath(6001);
      MonsterExperienceSync.drain(ctx, session);
      need(session.takeExperienceDeaths().isEmpty(),
          "Missing XP NPC definition must be dropped without retry");

      session.currentStage("unknown_stage");
      session.questNpc(6002, "poc2_mob");
      session.noteQuestDeath(6002);
      MonsterExperienceSync.drain(ctx, session);
      need(session.takeExperienceDeaths().isEmpty(),
          "Unknown XP stage must be dropped without retry");
      need(queryLong(db, "SELECT exp FROM game_character WHERE id=7") == 100L,
          "invalid argument deaths must not mutate exp");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void verifyTransientFailureRetriesOnceAcrossSectorSwitch(GameContext ctx, Database db)
      throws Exception {
    var channel = new EmbeddedChannel();
    try {
      exec(db, "CREATE TRIGGER xp_transient_fault BEFORE INSERT ON monster_exp_death "
          + "WHEN NEW.npc_serial=7001 BEGIN SELECT RAISE(ROLLBACK,'transient-lock'); END");
      Session session = activeDungeonSession(channel, "run-retry", "stage_ok", "sec1");
      session.questNpc(7001, "poc2_mob");
      session.noteQuestDeath(7001);
      MonsterExperienceSync.drain(ctx, session);
      List<Integer> queued = session.takeExperienceDeaths();
      need(queued.equals(List.of(7001)), "transient DB error must re-queue actorSerial: " + queued);
      need(queryLong(db, "SELECT COUNT(*) FROM monster_exp_death WHERE npc_serial=7001") == 0L,
          "failed transaction must not leave death row");

      exec(db, "DROP TRIGGER xp_transient_fault");
      session.combatSector("sec2");
      session.questNpc(7001, "poc2_mob");
      session.retryExperienceDeath(7001);
      MonsterExperienceSync.drain(ctx, session);
      need(session.takeExperienceDeaths().isEmpty(), "retry must drain cleanly after recovery");
      need(queryLong(db, "SELECT COUNT(*) FROM monster_exp_death WHERE npc_serial=7001") == 1L,
          "recovered retry must persist exactly once");
      need(queryLong(db, "SELECT exp FROM game_character WHERE id=7") == 200L,
          "recovered retry must credit 100 XP once");

      session.combatSector("sec3");
      session.questNpc(7001, "poc2_mob");
      session.retryExperienceDeath(7001);
      MonsterExperienceSync.drain(ctx, session);
      need(queryLong(db, "SELECT exp FROM game_character WHERE id=7") == 200L,
          "further cross-sector replay must not grant extra XP");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static Session activeDungeonSession(
      EmbeddedChannel channel, String runId, String stageId, String sectorId) {
    Session session = new Session("xp-boundary", channel, Stage.GAME);
    session.account("xp-tester");
    session.characterId(7);
    session.villageEntry(false);
    session.dungeonRunId(runId);
    session.currentStage(stageId);
    session.combatSector(sectorId);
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
      st.execute("CREATE TABLE IF NOT EXISTS character_quest_title(oid INTEGER PRIMARY KEY, character_id INTEGER, title_id TEXT, expires_at INTEGER)");
      st.execute("CREATE TABLE IF NOT EXISTS quest_title_definition(title_id TEXT PRIMARY KEY, definition_xml TEXT)");
      st.execute("CREATE TABLE IF NOT EXISTS p4_selected_title(character_id INTEGER NOT NULL, slot INTEGER NOT NULL, oid INTEGER NOT NULL, PRIMARY KEY(character_id, slot))");
      st.execute("CREATE TABLE IF NOT EXISTS ClassInfo(row_id INTEGER PRIMARY KEY, ClassType INTEGER, Id TEXT, ActionListId TEXT)");
      st.execute("CREATE TABLE IF NOT EXISTS StageInfo(row_id INTEGER PRIMARY KEY, Id TEXT, StageType TEXT, "
          + "Level INTEGER, IsStageLevelByPlayer TEXT, EnableGiveExpWhenNpcDie TEXT)");
      st.execute("CREATE TABLE IF NOT EXISTS Npc(row_id INTEGER PRIMARY KEY, Id TEXT, RaceId TEXT, "
          + "Ignorable TEXT, AiScript TEXT, HpGaugeLine TEXT)");
      st.execute("CREATE TABLE IF NOT EXISTS NamedNpc(row_id INTEGER PRIMARY KEY, Id TEXT, BaseNpcId TEXT, Rank TEXT, Ignorable TEXT)");
      st.execute("CREATE TABLE IF NOT EXISTS monster_loot_npc_definition(npc_id TEXT PRIMARY KEY, definition_xml TEXT)");
      st.execute("CREATE TABLE IF NOT EXISTS monster_exp_setting(key TEXT PRIMARY KEY, value TEXT)");
      st.execute("CREATE TABLE IF NOT EXISTS monster_exp_curve(level INTEGER PRIMARY KEY, base_exp INTEGER)");
      st.execute("CREATE TABLE IF NOT EXISTS monster_exp_multiplier(kind TEXT, name TEXT, multiplier REAL)");
      st.execute("CREATE TABLE IF NOT EXISTS monster_exp_level_diff(min_difference INTEGER, max_difference INTEGER, slope REAL, intercept REAL)");
      st.execute("CREATE TABLE IF NOT EXISTS monster_exp_death(character_id INTEGER NOT NULL, run_id TEXT NOT NULL, "
          + "stage_id TEXT NOT NULL, sector_id TEXT NOT NULL, npc_serial INTEGER NOT NULL, npc_id TEXT NOT NULL, "
          + "npc_level INTEGER NOT NULL, amount INTEGER NOT NULL, reason TEXT NOT NULL, "
          + "PRIMARY KEY(character_id, run_id, stage_id, npc_serial))");
      st.execute("CREATE TABLE IF NOT EXISTS character_progression(character_id INTEGER PRIMARY KEY, skill_points INTEGER, updated_at TEXT)");
      st.execute("CREATE TABLE IF NOT EXISTS character_exp_event(character_id INTEGER, event_key TEXT, amount INTEGER, source TEXT, "
          + "old_level INTEGER, new_level INTEGER, old_exp INTEGER, new_exp INTEGER, old_sp INTEGER, new_sp INTEGER, "
          + "base_amount INTEGER, multiplier REAL, UNIQUE(character_id, event_key))");
      st.execute("CREATE TABLE IF NOT EXISTS gameplay_setting(key TEXT PRIMARY KEY, value TEXT)");
      st.execute("CREATE TABLE IF NOT EXISTS character_exp_curve(level INTEGER PRIMARY KEY, required_exp INTEGER)");
      st.execute("CREATE TABLE IF NOT EXISTS skill_level_growth_rule(skill_id TEXT, enabled INTEGER)");
      st.execute("CREATE TABLE IF NOT EXISTS Skill(Id TEXT, OwnerClassType TEXT, UsableClassTypeList TEXT, SkillType TEXT, "
          + "SkillDetailInfo_MinLevelToLearn INTEGER, SkillDetailInfo_LearnInterval INTEGER, SkillDetailInfo_MaxLevel INTEGER, "
          + "SkillDetailInfo_AutoLearnSkillLevel INTEGER, SkillDetailInfo_LimitedLevel INTEGER, SkillDetailInfo_SpToLearn INTEGER)");
      st.execute("CREATE TABLE IF NOT EXISTS SkillPointInfo(row_id INTEGER, Id TEXT)");
      st.execute("CREATE TABLE IF NOT EXISTS SkillPointPerLevelInfo(row_id INTEGER, LevelRange TEXT, GainSkillPoint INTEGER, _parent_table TEXT, _parent_row_id TEXT)");
      st.execute("CREATE TABLE IF NOT EXISTS character_inventory(id INTEGER PRIMARY KEY, character_id INTEGER, item_row_id INTEGER, "
          + "item_id TEXT, tab INTEGER DEFAULT 0, slot_key INTEGER, slot_index INTEGER, item_serial INTEGER, item_serial_hi INTEGER DEFAULT 0, "
          + "stack_count INTEGER, grade TEXT, durability REAL, enhance_level INTEGER DEFAULT 0, equipped INTEGER DEFAULT 0, option_choice TEXT)");
      st.execute("CREATE TABLE IF NOT EXISTS character_equipment(character_id INTEGER NOT NULL, slot TEXT NOT NULL, "
          + "equip_id INTEGER NOT NULL, source TEXT, note TEXT, updated_at TEXT DEFAULT CURRENT_TIMESTAMP, "
          + "instance_id INTEGER, PRIMARY KEY(character_id, slot))");
      st.execute("CREATE TABLE IF NOT EXISTS equipment_instance_status(instance_id INTEGER, kind TEXT, status_key TEXT, value REAL, source TEXT)");
      st.execute("CREATE TABLE IF NOT EXISTS DefaultStatusData(row_id INTEGER PRIMARY KEY, Key TEXT, StatusType TEXT, Range TEXT)");
      st.execute("CREATE TABLE IF NOT EXISTS class_actor_status_default(class_code TEXT, status_key TEXT, value REAL, source TEXT)");
      st.execute("CREATE TABLE IF NOT EXISTS stage_combat_power_setting(key TEXT, value TEXT)");
      st.execute("CREATE TABLE IF NOT EXISTS stage_combat_power_critical_requirement(level INTEGER, required_rating REAL)");
      st.execute("CREATE TABLE IF NOT EXISTS character_quest_permanent_stat(character_id INTEGER, status_key TEXT, value INTEGER)");
      st.execute("CREATE TABLE IF NOT EXISTS vip_effect_status(status_key TEXT, status_value REAL, vip_step TEXT, step_level INTEGER)");
      st.execute("CREATE TABLE IF NOT EXISTS vip_level_rule(level INTEGER, min_point INTEGER, tier TEXT, sub INTEGER)");
      st.execute("CREATE TABLE IF NOT EXISTS account_vip(account_id INTEGER, membership_expire INTEGER, vip_point INTEGER)");
      st.execute("INSERT INTO stage_combat_power_critical_requirement VALUES(1, 100.0)");
      st.execute("INSERT INTO stage_combat_power_setting VALUES('percent','100'),('attack_factor','1'),('primary_step','1'),"
          + "('primary_step_bonus','0'),('primary_linear','0'),('critical_BaseProbability','0'),"
          + "('critical_DeltaPerValueDiff','0'),('critical_Min','0'),('critical_Max','1')");

      st.execute("INSERT INTO ClassInfo(row_id, ClassType, Id, ActionListId) VALUES(1, 1, 'F_WARRIOR', '')");
      st.execute("INSERT INTO StageInfo VALUES(1, 'stage_ok', 'STAGE', 1, 'true', 'true')");
      st.execute("INSERT INTO Npc(Id, RaceId, Ignorable, AiScript) VALUES('poc2_mob','actor','false','walk'),('missing_def_mob','actor','false','walk')");
      st.execute("INSERT INTO monster_loot_npc_definition VALUES('poc2_mob',"
          + "'<item><Level value=\"1\"/><ClassType value=\"basic\"/><DefaultStatus><item type=\"pair\"><key value=\"Exp\"/><value value=\"100\"/></item></DefaultStatus></item>')");
      st.execute("INSERT INTO monster_exp_setting VALUES('stage_default_give_exp','true'),('npc_default_give_exp','true'),"
          + "('rate_min','0'),('rate_max','2'),('grant_min','1'),('grant_max','10000'),('dead_player_rate','0.5')");
      st.execute("INSERT INTO monster_exp_curve VALUES(1, 100)");
      st.execute("INSERT INTO monster_exp_multiplier VALUES('CLASS','basic',1.0),('RANK','NORMAL',1.0)");
      st.execute("INSERT INTO monster_exp_level_diff VALUES(-200, 200, 0, 1)");
      st.execute("INSERT INTO gameplay_setting VALUES('progression.max_level','70'),('progression.experience_multiplier','1')");
      st.execute("INSERT INTO character_exp_curve VALUES(1, 1000),(2, 2000)");
      st.execute("INSERT INTO account(id, login, password_hash) VALUES(1, 'xp-tester', '')");
      st.execute("INSERT INTO game_character(id, account_id, slot_index, name, class_id, level, exp) VALUES(7, 1, 0, 'XpGuard', 1, 1, 0)");
    }
  }

  private static void exec(Database db, String sql) throws Exception {
    try (var conn = db.open(); var st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static long queryLong(Database db, String sql) throws Exception {
    try (var conn = db.open(); var st = conn.createStatement(); var rs = st.executeQuery(sql)) {
      need(rs.next(), "query returned no rows: " + sql);
      return rs.getLong(1);
    }
  }

  private static void need(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }

  private static void deleteTree(Path root) throws Exception {
    if (!Files.exists(root)) {
      return;
    }
    try (var paths = Files.walk(root)) {
      paths.sorted(java.util.Comparator.reverseOrder()).forEach(path -> {
        try {
          Files.deleteIfExists(path);
        } catch (Exception ignored) {
          // best-effort temp cleanup
        }
      });
    }
  }
}
