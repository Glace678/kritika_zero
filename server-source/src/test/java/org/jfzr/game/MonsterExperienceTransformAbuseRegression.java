// 【模块职责】验证 0xF704/0x6D54 出生不可变身份绑定、0xD509 变身篡改防护与 DAO 关卡等级上限纵深校验。
// 【上游入口与下游输出】通过真实 GameContext、P12WaveRouter、MonsterLootSync、MonsterExperienceSync 与 MonsterExperienceDao 验证端到端对抗路径。
// 【线程模型与不变量】单线程独立临时 SQLite；出生身份不可被后续 questNpc 覆写，非本关跨级 BOSS 不得按低级关卡差值发放满级经验。
// 【安全修改指南（供人类与轻量 AI 阅读）】回归验证 0xF704/0x6D54 出生后 0xD509 变身击杀、安全告警日志、掉落身份一致及 DAO 直调拦截。
package org.jfzr.game;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.MonsterExperienceDao;
import org.jfzr.feature.P12CombatStageService;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.protocol.NpcClassifier;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.protocol.WaveSpawner;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;
import org.slf4j.LoggerFactory;

public final class MonsterExperienceTransformAbuseRegression {
  private static final long CHAR_ID = 7L;
  private static final String STAGE_LV1 = "stage_lv1";
  private static final String SECTOR_MAIN = "sec1";
  private static final String SECTOR_BOSS = "sec_boss";
  private static final String MOB_GOBLIN = "weak_goblin_lv1";
  private static final String MOB_BOSS = "endgame_boss_lv70";
  private static final String MOB_MID = "mid_elite_lv6";
  private static final String MOB_CONFIGURED_BOSS = "configured_boss_lv20";

  private MonsterExperienceTransformAbuseRegression() {}

  public static void main(String[] args) throws Exception {
    Path work = Files.createTempDirectory("monster-xp-transform-abuse-");
    Path dbPath = work.resolve("fixture.sqlite");
    Path resourceRoot = Path.of("resource-minimal").toAbsolutePath().normalize();
    SoloBalance solo = new SoloBalance(false, 0, 0, 0, 1, 100, 0);
    Logger xpLogger = (Logger) LoggerFactory.getLogger(MonsterExperienceSync.class);
    Logger lootLogger = (Logger) LoggerFactory.getLogger(MonsterLootSync.class);
    ListAppender<ILoggingEvent> xpLogs = attachAppender(xpLogger);
    ListAppender<ILoggingEvent> lootLogs = attachAppender(lootLogger);
    try (var db = new Database(dbPath.toString(), solo)) {
      seedDatabase(db);
      ServerConfig config = testConfig(dbPath, resourceRoot, solo);
      try (var ctx = new GameContext(config, db, WaveSpawner.prepareResourceRoot(resourceRoot.toString()))) {
        verifyPopSpawnTransformAbuseBlocked(ctx, db, xpLogs, lootLogs);
        verifyWaveSpawnTransformAbuseBlocked(ctx, db, xpLogs, lootLogs);
        verifyDaoDirectDefenseInDepth(db);
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
        NpcClassifier.bindSources(resourceRoot.toString(), null);
      }
    } finally {
      xpLogger.detachAppender(xpLogs);
      lootLogger.detachAppender(lootLogs);
      deleteTree(work);
    }
    System.out.println("MonsterExperienceTransformAbuseRegression PASS");
  }

  private static void verifyPopSpawnTransformAbuseBlocked(
      GameContext ctx, Database db,
      ListAppender<ILoggingEvent> xpLogs, ListAppender<ILoggingEvent> lootLogs) throws Exception {
    var channel = new EmbeddedChannel();
    Session session = activeDungeonSession(ctx, channel, "run-pop-abuse", STAGE_LV1, SECTOR_MAIN);
    try {
      ctx.sendPacket(session, popSpawnPacket(0, 5001));
      need(MOB_GOBLIN.equals(MonsterLootSync.authoritativeNpcId(session, 5001)),
          "0xF704 must bind authoritativeNpcId=" + MOB_GOBLIN);
      P12WaveRouter.tryHandle(ctx, session, transformPacket(MOB_BOSS, false));
      session.questNpc(5001, MOB_BOSS);
      session.noteQuestDeath(5001);
      MonsterExperienceSync.drain(ctx, session);
      MonsterLootSync.drain(ctx, session);
      need(queryLong(db, "SELECT level FROM game_character WHERE id=7") == 1L,
          "0xF704 transform abuse must not level-jump character");
      need(queryLong(db, "SELECT exp FROM game_character WHERE id=7") == 100L,
          "0xF704 transform abuse must grant original 100 XP");
      need(MOB_GOBLIN.equals(queryString(db,
          "SELECT npc_id FROM monster_exp_death WHERE npc_serial=5001")),
          "monster_exp_death must record original goblin identity");
      need(MOB_GOBLIN.equals(queryString(db,
          "SELECT npc_id FROM monster_loot_death WHERE npc_serial=5001")),
          "monster_loot_death must record original goblin identity");
      need(hasMismatchLog(xpLogs.list, "5001", MOB_GOBLIN, MOB_BOSS),
          "MonsterExperienceSync must log spawn identity mismatch warning");
      need(hasMismatchLog(lootLogs.list, "5001", MOB_GOBLIN, MOB_BOSS),
          "MonsterLootSync must log spawn identity mismatch warning");
    } finally {
      ctx.sessions().remove(session);
      channel.finishAndReleaseAll();
    }
  }

  private static void verifyWaveSpawnTransformAbuseBlocked(
      GameContext ctx, Database db,
      ListAppender<ILoggingEvent> xpLogs, ListAppender<ILoggingEvent> lootLogs) throws Exception {
    var channel = new EmbeddedChannel();
    Session session = activeDungeonSession(ctx, channel, "run-wave-abuse", STAGE_LV1, SECTOR_MAIN);
    try {
      xpLogs.list.clear();
      lootLogs.list.clear();
      ctx.sendPacket(session, waveSpawnPacket(MOB_GOBLIN, 6001, 120f, 220f));
      need(MOB_GOBLIN.equals(MonsterLootSync.authoritativeNpcId(session, 6001)),
          "0x6D54 must bind authoritativeNpcId=" + MOB_GOBLIN);
      P12WaveRouter.tryHandle(ctx, session, transformPacket(MOB_BOSS, false));
      session.questNpc(6001, MOB_BOSS);
      session.noteQuestDeath(6001);
      MonsterExperienceSync.drain(ctx, session);
      MonsterLootSync.drain(ctx, session);
      need(queryLong(db, "SELECT level FROM game_character WHERE id=7") == 1L,
          "0x6D54 transform abuse must keep character at level 1");
      need(queryLong(db, "SELECT exp FROM game_character WHERE id=7") == 200L,
          "0x6D54 transform abuse must grant original 100 XP (total 200)");
      need(MOB_GOBLIN.equals(queryString(db,
          "SELECT npc_id FROM monster_exp_death WHERE npc_serial=6001")),
          "0x6D54 monster_exp_death must record original goblin identity");
      need(MOB_GOBLIN.equals(queryString(db,
          "SELECT npc_id FROM monster_loot_death WHERE npc_serial=6001")),
          "0x6D54 monster_loot_death must record original goblin identity");
      need(hasMismatchLog(xpLogs.list, "6001", MOB_GOBLIN, MOB_BOSS),
          "0x6D54 MonsterExperienceSync must log spawn identity mismatch warning");
      need(hasMismatchLog(lootLogs.list, "6001", MOB_GOBLIN, MOB_BOSS),
          "0x6D54 MonsterLootSync must log spawn identity mismatch warning");
    } finally {
      ctx.sessions().remove(session);
      channel.finishAndReleaseAll();
    }
  }

  private static void verifyDaoDirectDefenseInDepth(Database db) throws Exception {
    MonsterExperienceDao dao = new MonsterExperienceDao(db);
    var blocked = dao.death(CHAR_ID, "run-dao-direct", STAGE_LV1, SECTOR_MAIN, 9001, MOB_BOSS, 0.0, false);
    need(blocked.applied() && blocked.amount() == 0L && "STAGE_NPC_MISMATCH".equals(blocked.reason()),
        "Unconfigured Lv70 boss in Lv1 stage must be rejected with STAGE_NPC_MISMATCH: " + blocked);
    need(queryLong(db, "SELECT exp FROM game_character WHERE id=7") == 200L,
        "Rejected STAGE_NPC_MISMATCH must not alter character XP");
    var replay = dao.death(CHAR_ID, "run-dao-direct", STAGE_LV1, SECTOR_MAIN, 9001, MOB_BOSS, 0.0, false);
    need(!replay.applied() && replay.amount() == 0L && "REPLAY".equals(replay.reason()),
        "Rejected STAGE_NPC_MISMATCH receipt must be idempotent on replay: " + replay);

    // Lv6 NPC within +10 delta in Lv1 stage: effective level diff = max(1, 6) - 1 = 5 -> 0.2x rate (200 XP)
    var attenuated = dao.death(CHAR_ID, "run-dao-direct", STAGE_LV1, SECTOR_MAIN, 9002, MOB_MID, 0.0, false);
    need(attenuated.applied() && attenuated.amount() == 200L && "GRANTED".equals(attenuated.reason()),
        "Effective level diff max(stage, npc) - player must attenuate Lv6 NPC to 200 XP: " + attenuated);

    // Sector-configured Lv20 boss in sec_boss is allowed by roster check, still attenuated by effective diff=19 (0.1x -> 500 XP)
    var authored = dao.death(
        CHAR_ID, "run-dao-direct", STAGE_LV1, SECTOR_BOSS, 9003, MOB_CONFIGURED_BOSS, 0.0, false);
    need(authored.applied() && authored.amount() == 500L && "GRANTED".equals(authored.reason()),
        "Authored sector boss should pass roster check and attenuate via effective level diff: " + authored);
  }

  private static Session activeDungeonSession(
      GameContext ctx, EmbeddedChannel channel, String runId, String stageId, String sectorId) {
    Session session = new Session("xp-transform-test", channel, Stage.GAME);
    session.account("xp-tester");
    session.characterId((int) CHAR_ID);
    session.playerSerial(1001);
    session.villageEntry(false);
    session.dungeonRunId(runId);
    session.dungeonDifficulty(0);
    session.currentStage(stageId);
    session.combatSector(sectorId);
    session.combatPlayerHp(100.0);
    session.scenePosition(new float[] {100f, 5f, 200f});
    ctx.sessions().add(session);
    ctx.sessions().claimAccountOwnership(session);
    return session;
  }

  private static Packet popSpawnPacket(int ordinal, int serial) {
    return new Packet(63236, new PacketWriter().u32(ordinal).u32(serial).toByteArray());
  }

  private static Packet waveSpawnPacket(String npcId, int serial, float x, float z) {
    PacketWriter w = new PacketWriter();
    for (int i = 0; i < 4; i++) {
      w.bytes(RoleListBuilder.wstr(npcId));
    }
    w.u32(serial);
    for (int i = 0; i < 12; i++) {
      w.u32(0);
    }
    w.u32(Float.floatToRawIntBits(x));
    w.u32(Float.floatToRawIntBits(z));
    w.u32(0).u32(0).u32(0).u32(0);
    return new Packet(27988, w.toByteArray());
  }

  private static Packet transformPacket(String targetNpcId, boolean movePos) {
    PacketWriter w = new PacketWriter();
    w.bytes(RoleListBuilder.wstr(targetNpcId));
    w.u8(movePos ? 1 : 0);
    return new Packet(P12CombatStageService.OP_TRANSFORM_MONSTER, w.toByteArray());
  }

  private static ListAppender<ILoggingEvent> attachAppender(Logger logger) {
    ListAppender<ILoggingEvent> appender = new ListAppender<>();
    appender.start();
    logger.addAppender(appender);
    return appender;
  }

  private static boolean hasMismatchLog(
      List<ILoggingEvent> events, String serial, String expectedNpc, String spoofedNpc) {
    return events.stream()
        .map(ILoggingEvent::getFormattedMessage)
        .anyMatch(msg -> msg.contains("Spawn identity mismatch")
            && msg.contains("serial=" + serial)
            && msg.contains("authoritative=" + expectedNpc)
            && msg.contains("sessionNpc=" + spoofedNpc));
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
      seedCoreTables(st);
      seedProgressionAndStageTables(st);
      seedLootAndNpcTables(st);
    }
  }

  private static void seedCoreTables(java.sql.Statement st) throws Exception {
    st.execute("CREATE TABLE IF NOT EXISTS ClassInfo(row_id INTEGER PRIMARY KEY, ClassType INTEGER, Id TEXT, ActionListId TEXT)");
    st.execute("CREATE TABLE IF NOT EXISTS StageInfo(row_id INTEGER PRIMARY KEY, Id TEXT, StageType TEXT, "
        + "Level INTEGER, IsStageLevelByPlayer TEXT, EnableGiveExpWhenNpcDie TEXT, "
        + "ItemDropRule_Id TEXT, ItemDropRule_EquipableItemLevelRange TEXT)");
    st.execute("CREATE TABLE IF NOT EXISTS stage_difficulty_enum(wire_value INTEGER PRIMARY KEY, name TEXT)");
    st.execute("CREATE TABLE IF NOT EXISTS quest_rule_definition(quest_id TEXT, category TEXT, level INTEGER, definition_xml TEXT)");
    st.execute("CREATE TABLE IF NOT EXISTS Sector(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, "
        + "Id TEXT, SectorCenterPosition TEXT, IsBossSector TEXT)");
    st.execute("CREATE TABLE IF NOT EXISTS PopInfo(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, "
        + "_parent_type TEXT, _ordinal INTEGER, NpcId TEXT, Position TEXT, Direction TEXT, LocationId TEXT, TeamId TEXT)");
    st.execute("CREATE TABLE IF NOT EXISTS Npc(row_id INTEGER PRIMARY KEY, Id TEXT, RaceId TEXT, "
        + "ClassType TEXT, Rank TEXT, Level INTEGER, DeltaLevel INTEGER DEFAULT 0, _parent_type TEXT DEFAULT '', "
        + "Ignorable TEXT, AiScript TEXT, HpGaugeLine TEXT)");
    st.execute("CREATE TABLE IF NOT EXISTS npc_vital_default(npc_id TEXT PRIMARY KEY, "
        + "hit_counter INTEGER, absolute_hp INTEGER, hp_rate REAL, little_hp INTEGER)");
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
    st.execute("CREATE TABLE IF NOT EXISTS character_quest_title(oid INTEGER PRIMARY KEY, character_id INTEGER, title_id TEXT, expires_at INTEGER)");
    st.execute("CREATE TABLE IF NOT EXISTS quest_title_definition(title_id TEXT PRIMARY KEY, definition_xml TEXT)");
    st.execute("CREATE TABLE IF NOT EXISTS p4_selected_title(character_id INTEGER NOT NULL, slot INTEGER NOT NULL, oid INTEGER NOT NULL, PRIMARY KEY(character_id, slot))");
  }

  private static void seedProgressionAndStageTables(java.sql.Statement st) throws Exception {
    st.execute("INSERT INTO stage_combat_power_critical_requirement VALUES(1, 100.0)");
    st.execute("INSERT INTO stage_combat_power_setting VALUES('percent','100'),('attack_factor','1'),('primary_step','1'),"
        + "('primary_step_bonus','0'),('primary_linear','0'),('critical_BaseProbability','0'),"
        + "('critical_DeltaPerValueDiff','0'),('critical_Min','0'),('critical_Max','1')");
    st.execute("INSERT INTO ClassInfo(row_id, ClassType, Id, ActionListId) VALUES(1, 1, 'F_WARRIOR', '')");
    st.execute("INSERT INTO StageInfo VALUES(1, '" + STAGE_LV1
        + "', 'STAGE', 1, 'false', 'true', 'rule_goblin', '(1,10)')");
    st.execute("INSERT INTO stage_difficulty_enum VALUES(0, 'NORMAL')");
    st.execute("INSERT INTO Sector VALUES(10, 'StageInfo', '1', '" + SECTOR_MAIN + "', '(100, 5, 200)', 'false'),"
        + "(11, 'StageInfo', '1', '" + SECTOR_BOSS + "', '(100, 5, 200)', 'true')");
    st.execute("INSERT INTO PopInfo VALUES(1, 'Sector', '10', 'Apple::Sdb::Sector', 0, '" + MOB_GOBLIN
        + "', '(100, 200)', '(0, 1)', 'loc0', 'ENEMY'),"
        + "(2, 'Sector', '11', 'Apple::Sdb::Sector', 0, '" + MOB_CONFIGURED_BOSS
        + "', '(100, 200)', '(0, 1)', 'loc0', 'ENEMY')");
    st.execute("INSERT INTO monster_exp_setting VALUES('stage_default_give_exp','true'),('npc_default_give_exp','true'),"
        + "('rate_min','0'),('rate_max','2'),('grant_min','1'),('grant_max','1000000'),('dead_player_rate','0.5')");
    st.execute("INSERT INTO monster_exp_curve VALUES(1, 100),(6, 1000),(20, 5000),(70, 50000)");
    st.execute("INSERT INTO monster_exp_multiplier VALUES('CLASS','basic',1.0),('RANK','NORMAL',1.0),('RANK','BOSS',5.0)");
    st.execute("INSERT INTO monster_exp_level_diff VALUES(-200, 4, 0, 1.0),(5, 10, 0, 0.2),(11, 200, 0, 0.1)");
    st.execute("INSERT INTO gameplay_setting VALUES('progression.max_level','70'),('progression.experience_multiplier','1')");
    st.execute("INSERT INTO character_exp_curve VALUES(1, 1000),(2, 2000),(3, 4000),(4, 8000),(5, 16000),(6, 32000),(7, 64000),(8, 128000)");
    st.execute("INSERT INTO account(id, login, password_hash) VALUES(1, 'xp-tester', '')");
    st.execute("INSERT INTO game_character(id, account_id, slot_index, name, class_id, level, exp) VALUES(7, 1, 0, 'XpGuard', 1, 1, 0)");
  }

  private static void seedLootAndNpcTables(java.sql.Statement st) throws Exception {
    st.execute("CREATE TABLE IF NOT EXISTS monster_loot_import(source TEXT PRIMARY KEY)");
    st.execute("INSERT OR REPLACE INTO monster_loot_import VALUES('enabled-cn-v1')");
    st.execute("CREATE TABLE IF NOT EXISTS monster_loot_rule(rule_id TEXT, difficulty TEXT, rank TEXT, definition_xml TEXT, source TEXT)");
    st.execute("CREATE TABLE IF NOT EXISTS monster_loot_npc(npc_id TEXT PRIMARY KEY, definition_xml TEXT, source TEXT)");
    st.execute("CREATE TABLE IF NOT EXISTS monster_loot_gold(key TEXT PRIMARY KEY, value REAL)");
    st.execute("CREATE TABLE IF NOT EXISTS monster_loot_rank(rank TEXT PRIMARY KEY, wire_rank INTEGER, drop_count INTEGER)");
    st.execute("CREATE TABLE IF NOT EXISTS monster_loot_death(character_id INTEGER, run_id TEXT, sector_id TEXT, npc_serial INTEGER, npc_id TEXT, "
        + "PRIMARY KEY(character_id, run_id, sector_id, npc_serial))");
    st.execute("CREATE TABLE IF NOT EXISTS monster_ground_loot(id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER, "
        + "run_id TEXT, sector_id TEXT, npc_serial INTEGER, ordinal INTEGER, run_serial INTEGER, item_id TEXT, "
        + "quantity INTEGER, gold INTEGER, grade TEXT, status_xml TEXT, x REAL, y REAL, z REAL, "
        + "npc_rank INTEGER, enhance_level INTEGER DEFAULT 0, state TEXT DEFAULT 'GROUND', inventory_id INTEGER)");
    st.execute("CREATE TABLE IF NOT EXISTS monster_ground_status(loot_id INTEGER, status_key TEXT, value REAL)");
    st.execute("INSERT INTO monster_loot_rank VALUES('NORMAL', 0, 1),('BOSS', 2, 1)");
    st.execute("INSERT INTO monster_loot_gold VALUES('base', 10.0),('per_level', 1.0),('variance', 0.0)");
    st.execute("INSERT INTO Npc(Id, RaceId, ClassType, Rank, Level, Ignorable, AiScript) VALUES"
        + "('" + MOB_GOBLIN + "','actor','basic','NORMAL',1,'false','walk'),"
        + "('" + MOB_BOSS + "','actor','basic','BOSS',70,'false','walk'),"
        + "('" + MOB_MID + "','actor','basic','NORMAL',6,'false','walk'),"
        + "('" + MOB_CONFIGURED_BOSS + "','actor','basic','NORMAL',20,'false','walk')");
    st.execute("INSERT INTO npc_vital_default(npc_id, absolute_hp) VALUES('" + MOB_GOBLIN + "', 10)");
    st.execute("INSERT INTO monster_loot_npc_definition VALUES"
        + "('" + MOB_GOBLIN + "','<item><Level value=\"1\"/><ClassType value=\"basic\"/><Rank value=\"NORMAL\"/></item>'),"
        + "('" + MOB_BOSS + "','<item><Level value=\"70\"/><ClassType value=\"basic\"/><Rank value=\"BOSS\"/></item>'),"
        + "('" + MOB_MID + "','<item><Level value=\"6\"/><ClassType value=\"basic\"/><Rank value=\"NORMAL\"/></item>'),"
        + "('" + MOB_CONFIGURED_BOSS + "','<item><Level value=\"20\"/><ClassType value=\"basic\"/><Rank value=\"NORMAL\"/></item>')");
    st.execute("INSERT INTO monster_loot_npc VALUES"
        + "('" + MOB_GOBLIN + "','<item><DropTableId value=\"rule_goblin\"/></item>','test'),"
        + "('" + MOB_BOSS + "','<item><DropTableId value=\"rule_boss\"/></item>','test')");
    st.execute("INSERT INTO monster_loot_rule VALUES"
        + "('rule_goblin','NORMAL','NORMAL','<item><GoldRate value=\"1.0\"/></item>','test'),"
        + "('rule_boss','NORMAL','BOSS','<item><GoldRate value=\"1.0\"/></item>','test')");
  }

  private static long queryLong(Database db, String sql) throws Exception {
    try (var conn = db.open(); var st = conn.createStatement(); var rs = st.executeQuery(sql)) {
      need(rs.next(), "query returned no rows: " + sql);
      return rs.getLong(1);
    }
  }

  private static String queryString(Database db, String sql) throws Exception {
    try (var conn = db.open(); var st = conn.createStatement(); var rs = st.executeQuery(sql)) {
      need(rs.next(), "query returned no rows: " + sql);
      return rs.getString(1);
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
      for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(path);
      }
    }
  }
}
