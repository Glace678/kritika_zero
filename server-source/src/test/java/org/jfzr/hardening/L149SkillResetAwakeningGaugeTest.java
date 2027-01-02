/* 【模块职责】验证 0xBBC1 洗点后同步清零运行时觉醒槽与持久化特攻能量，并保留冷却与触发次数。
 * 【上游入口与下游输出】独立命令行回归入口，验证 SkillResetSync 与 SpecialAttackStateService.resetForSkillReset。
 * 【线程模型与不变量】单线程临时库隔离执行；失败洗点不误清状态，无记录角色空操作不插入空行。
 * 【安全修改指南（供人类与轻量 AI 阅读）】调整 SkillResetSync、SpecialAttackStateService 或觉醒槽清理逻辑后重跑本测试。
 */

package org.jfzr.hardening;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.EquipmentSnapshot;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.P12ProgressionMiscService;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.feature.Phase8GameplayRouter;
import org.jfzr.feature.SkillActions;
import org.jfzr.feature.SpecialAttackStateService;
import org.jfzr.feature.SpecialAttackStateService.SessionSnapshot;
import org.jfzr.feature.SpecialAttackStateService.State;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.ConsumableUseCodec;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.StatusBundleCodec;
import org.jfzr.protocol.WaveSpawner;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class L149SkillResetAwakeningGaugeTest {
  private static final int CHAR_ID = 1;
  private static final int UNTOUCHED_CHAR_ID = 99;
  private static final int PLAYER_SERIAL = 7101;
  private static final int MONSTER_SERIAL = 41101;
  private static final int RESET_TAB = 1;
  private static final int RESET_SLOT = 3;
  private static final String SKILL_ID = "WarriorSlash";
  private static int assertions;

  private L149SkillResetAwakeningGaugeTest() {}

  private static void check(boolean ok, String message) {
    if (!ok) {
      throw new AssertionError("FAIL: " + message);
    }
    assertions++;
  }

  public static void main(String[] args) throws Exception {
    Path tmp = Files.createTempDirectory("l149-skill-reset-awakening-");
    try {
      runAll(tmp);
      System.out.println("PASS L149SkillResetAwakeningGaugeTest assertions=" + assertions);
    } finally {
      Phase8GameplayRouter.clearAwakeningState(CHAR_ID);
      try (var stream = Files.walk(tmp)) {
        stream.sorted((a, b) -> b.compareTo(a)).forEach(p -> p.toFile().delete());
      }
    }
  }

  private static void runAll(Path root) throws Exception {
    writeFormulaFixtures(root);
    SoloBalance solo = new SoloBalance(true, 0, 0, 0, 1, 150, 0);
    ServerConfig cfg = buildConfig(root, solo);
    try (Database db = new Database(cfg.databasePath(), solo)) {
      seedDatabase(db);
      var ctor =
          GameContext.class.getDeclaredConstructor(
              ServerConfig.class, Database.class, WaveSpawner.View.class);
      ctor.setAccessible(true);
      try (GameContext ctx =
          ctor.newInstance(cfg, db, WaveSpawner.prepareResourceRoot(root.toString()))) {
        SkillActions actions = new SkillActions(ctx);
        P12WaveStateDao stateDao = new P12WaveStateDao(db);
        Session session = createSession(ctx);

        long expectedCooldown = prepareIdleWithResidualGaugeAndCooldown(stateDao, session);
        verifyDungeonResetRejectedPreservesGauges(stateDao, actions, session, expectedCooldown);
        verifyTownIdleResetClearsGaugesPreservesCooldown(
            db, stateDao, actions, session, expectedCooldown);
        verifyActivatedAndStartedResetForSkillReset(db, stateDao, session);
        verifyNoRowCharacterIsNoOp(db, stateDao);
      } finally {
        Phase8GameplayRouter.clearAwakeningState(CHAR_ID);
        P12WaveRouter.shutdownBatchEngine(db);
      }
    }
  }

  private static long prepareIdleWithResidualGaugeAndCooldown(
      P12WaveStateDao stateDao, Session session) {
    Phase8GameplayRouter.clearAwakeningState(CHAR_ID);
    long now = System.currentTimeMillis();
    session.villageEntry(false);
    session.dungeonRunId("run-l149-gauge-1");
    bindCombatRoom(session);

    SpecialAttackStateService.setAwakened(stateDao, CHAR_ID, true);
    SpecialAttackStateService.chargeGauge(stateDao, CHAR_ID, 300, now);
    SpecialAttackStateService.handle(
        stateDao,
        CHAR_ID,
        session,
        livePacket(P12ProgressionMiscService.OP_SPECIAL_ATTACK_ACTIVATE, u32(MONSTER_SERIAL), 1),
        new LinkedHashMap<>(),
        now);
    SpecialAttackStateService.handle(
        stateDao,
        CHAR_ID,
        session,
        livePacket(P12ProgressionMiscService.OP_SPECIAL_ATTACK_START, u32(MONSTER_SERIAL), 2),
        new LinkedHashMap<>(),
        now + 100L);
    check(
        SpecialAttackStateService.resetActiveSession(stateDao, CHAR_ID, now + 200L),
        "resetActiveSession transitions STARTED to IDLE while preserving gauge and cooldown");
    Phase8GameplayRouter.chargeServerAwakeningGauge(CHAR_ID, 150L);

    SessionSnapshot snap = SpecialAttackStateService.loadSnapshot(stateDao, CHAR_ID, now + 200L);
    check(snap.state() == State.IDLE, "pre-reset state is IDLE");
    check(snap.gaugeValue() == 200, "pre-reset persisted gauge is 200");
    check(snap.triggerCount() == 1, "pre-reset triggerCount is 1");
    check(snap.cooldownUntilMs() > now, "pre-reset cooldown is unexpired");
    check(
        Phase8GameplayRouter.serverAwakeningGauge(CHAR_ID) == 150L,
        "pre-reset runtime awakening gauge is 150");
    return snap.cooldownUntilMs();
  }

  private static void verifyDungeonResetRejectedPreservesGauges(
      P12WaveStateDao stateDao, SkillActions actions, Session session, long expectedCooldown) {
    session.villageEntry(false);
    boolean handled = actions.onPacket(session, useItemPacket(RESET_TAB, RESET_SLOT));
    check(handled, "illegal dungeon 0xBBC1 must be intercepted and rejected");
    List<Packet> frames = drainFrames(session);
    check(
        firstU32(frames, 0x3725) == ConsumableUseCodec.result("INVALID_DATA"),
        "illegal dungeon 0xBBC1 returns INVALID_DATA");
    check(
        Phase8GameplayRouter.serverAwakeningGauge(CHAR_ID) == 150L,
        "rejected dungeon 0xBBC1 must not clear runtime awakening gauge");
    SessionSnapshot snap = SpecialAttackStateService.loadSnapshot(stateDao, CHAR_ID);
    check(snap.state() == State.IDLE, "rejected dungeon 0xBBC1 preserves IDLE state");
    check(snap.gaugeValue() == 200, "rejected dungeon 0xBBC1 preserves persisted gauge_value");
    check(snap.cooldownUntilMs() == expectedCooldown, "rejected dungeon 0xBBC1 preserves cooldown");
    check(snap.triggerCount() == 1, "rejected dungeon 0xBBC1 preserves trigger_count");
  }

  private static void verifyTownIdleResetClearsGaugesPreservesCooldown(
      Database db,
      P12WaveStateDao stateDao,
      SkillActions actions,
      Session session,
      long expectedCooldown)
      throws Exception {
    session.leaveStageRoom();
    session.dungeonRunId(null);
    session.villageEntry(true);

    boolean handled = actions.onPacket(session, useItemPacket(RESET_TAB, RESET_SLOT));
    check(handled, "town 0xBBC1 skill reset must succeed");
    List<Packet> frames = drainFrames(session);
    int fe35Index = firstIndex(frames, 0xFE35);
    int replyIndex = firstIndex(frames, 0x3725);
    int statusIndex = firstIndex(frames, StatusBundleCodec.OPCODE);
    check(fe35Index >= 0 && replyIndex > fe35Index, "0xFE35 precedes 0x3725 on town reset");
    check(firstU32(frames, 0x3725) == ConsumableUseCodec.result("OK"), "town reset returns OK");
    check(statusIndex > replyIndex, "0x221A follows 0x3725 on town reset");

    check(
        Phase8GameplayRouter.serverAwakeningGauge(CHAR_ID) == 0L,
        "town skill reset clears runtime awakening gauge to 0");
    SessionSnapshot snap = SpecialAttackStateService.loadSnapshot(stateDao, CHAR_ID);
    check(snap.state() == State.IDLE, "town skill reset leaves state IDLE");
    check(snap.gaugeValue() == 0, "town skill reset clears persisted gauge_value to 0");
    check(snap.boundRunId().isEmpty(), "town skill reset clears boundRunId");
    check(snap.targetSerial() == 0, "town skill reset clears targetSerial");
    check(snap.activatedAtMs() == 0L && snap.expiresAtMs() == 0L, "town skill reset clears timers");
    check(snap.sectorGeneration() == 0L, "town skill reset clears sectorGeneration");
    check(
        snap.cooldownUntilMs() == expectedCooldown,
        "town skill reset preserves unexpired cooldown_until_ms");
    check(snap.triggerCount() == 1, "town skill reset preserves trigger_count");
    assertMirrorState(db, CHAR_ID, "IDLE", 1);
  }

  private static void verifyActivatedAndStartedResetForSkillReset(
      Database db, P12WaveStateDao stateDao, Session session) throws Exception {
    long baseMs = System.currentTimeMillis() + SpecialAttackStateService.COOLDOWN_MS + 10_000L;
    session.villageEntry(false);
    session.dungeonRunId("run-l149-gauge-2");
    bindCombatRoom(session);

    // 1) ACTIVATED state -> resetForSkillReset
    SpecialAttackStateService.chargeGauge(stateDao, CHAR_ID, 250, baseMs);
    SpecialAttackStateService.handle(
        stateDao,
        CHAR_ID,
        session,
        livePacket(P12ProgressionMiscService.OP_SPECIAL_ATTACK_ACTIVATE, u32(MONSTER_SERIAL), 3),
        new LinkedHashMap<>(),
        baseMs);
    SessionSnapshot activated = SpecialAttackStateService.loadSnapshot(stateDao, CHAR_ID, baseMs);
    check(activated.state() == State.ACTIVATED, "entered ACTIVATED state");

    check(
        SpecialAttackStateService.resetForSkillReset(stateDao, CHAR_ID, baseMs + 50L),
        "resetForSkillReset returns true on ACTIVATED state");
    SessionSnapshot afterAct =
        SpecialAttackStateService.loadSnapshot(stateDao, CHAR_ID, baseMs + 50L);
    check(afterAct.state() == State.IDLE && afterAct.gaugeValue() == 0,
        "ACTIVATED resetForSkillReset zeroes gauge and transitions to IDLE");
    check(afterAct.targetSerial() == 0 && afterAct.boundRunId().isEmpty(),
        "ACTIVATED resetForSkillReset clears targetSerial and boundRunId");
    check(afterAct.cooldownUntilMs() == activated.cooldownUntilMs()
        && afterAct.triggerCount() == activated.triggerCount(),
        "ACTIVATED resetForSkillReset preserves cooldown and triggerCount");
    assertMirrorState(db, CHAR_ID, "IDLE", activated.triggerCount());
    check(
        !SpecialAttackStateService.resetForSkillReset(stateDao, CHAR_ID, baseMs + 60L),
        "second resetForSkillReset on clean IDLE returns false");

    // 2) STARTED state -> resetForSkillReset
    long startBase = baseMs + 1_000L;
    SpecialAttackStateService.chargeGauge(stateDao, CHAR_ID, 350, startBase);
    SpecialAttackStateService.handle(
        stateDao,
        CHAR_ID,
        session,
        livePacket(P12ProgressionMiscService.OP_SPECIAL_ATTACK_ACTIVATE, u32(MONSTER_SERIAL), 4),
        new LinkedHashMap<>(),
        startBase);
    SpecialAttackStateService.handle(
        stateDao,
        CHAR_ID,
        session,
        livePacket(P12ProgressionMiscService.OP_SPECIAL_ATTACK_START, u32(MONSTER_SERIAL), 5),
        new LinkedHashMap<>(),
        startBase + 100L);
    SessionSnapshot started =
        SpecialAttackStateService.loadSnapshot(stateDao, CHAR_ID, startBase + 100L);
    check(started.state() == State.STARTED && started.gaugeValue() == 250,
        "entered STARTED state with remaining gauge 250");
    assertMirrorState(db, CHAR_ID, "STARTED", started.triggerCount());

    check(
        SpecialAttackStateService.resetForSkillReset(stateDao, CHAR_ID, startBase + 200L),
        "resetForSkillReset returns true on STARTED state");
    SessionSnapshot afterStart =
        SpecialAttackStateService.loadSnapshot(stateDao, CHAR_ID, startBase + 200L);
    check(afterStart.state() == State.IDLE && afterStart.gaugeValue() == 0,
        "STARTED resetForSkillReset zeroes gauge and transitions to IDLE");
    check(afterStart.targetSerial() == 0 && afterStart.boundRunId().isEmpty(),
        "STARTED resetForSkillReset clears targetSerial and boundRunId");
    check(afterStart.cooldownUntilMs() == started.cooldownUntilMs()
        && afterStart.triggerCount() == started.triggerCount(),
        "STARTED resetForSkillReset preserves cooldown and triggerCount");
    assertMirrorState(db, CHAR_ID, "IDLE", started.triggerCount());
    check(
        !SpecialAttackStateService.resetForSkillReset(stateDao, CHAR_ID, startBase + 250L),
        "second resetForSkillReset after STARTED cleanup returns false");
  }

  private static void verifyNoRowCharacterIsNoOp(Database db, P12WaveStateDao stateDao)
      throws Exception {
    boolean changed =
        SpecialAttackStateService.resetForSkillReset(
            stateDao, UNTOUCHED_CHAR_ID, System.currentTimeMillis());
    check(!changed, "resetForSkillReset returns false for character without session row");
    long rowCount =
        scalar(
            db,
            "SELECT count(*) FROM p12_special_attack_session WHERE character_id="
                + UNTOUCHED_CHAR_ID);
    check(rowCount == 0L, "resetForSkillReset must not insert empty row for untouched character");
  }

  private static void assertMirrorState(
      Database db, int characterId, String expectedState, int expectedTriggers) throws Exception {
    String sql =
        "SELECT state_value, level_value FROM p12_progression_state "
            + "WHERE character_id=? AND state_key=?";
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setString(2, SpecialAttackStateService.SPECIAL_ATTACKS_STATE_KEY);
      try (ResultSet rs = ps.executeQuery()) {
        check(rs.next(), "p12_progression_state mirror row exists");
        check(expectedState.equals(rs.getString(1)),
            "mirror state_value=" + expectedState + " actual=" + rs.getString(1));
        check(rs.getInt(2) == expectedTriggers,
            "mirror level_value=" + expectedTriggers + " actual=" + rs.getInt(2));
      }
    }
  }

  private static ServerConfig buildConfig(Path root, SoloBalance solo) {
    return new ServerConfig(
        "127.0.0.1", 39248, 39246, 39245,
        root.resolve("l149-gauge.db").toString(), root.toString(),
        ServerConfig.FrameMode.FRAMED, 4096, "TestWorld", "OK",
        "127.0.0.1", "INFO", false, 0, false, false, "",
        false, 6, 8, 30, 15, false, "", solo);
  }

  private static void writeFormulaFixtures(Path root) throws Exception {
    Path formula = Files.createDirectories(root.resolve("Common/Script/Formula"));
    Files.writeString(
        formula.resolve("PlayerStatus.lua"),
        "PlayerStatus[\"WARRIOR\"][\"MaxHp\"].Basis = 100;\n"
            + "PlayerStatus[\"WARRIOR\"][\"MaxHp\"].Increment = 10;\n"
            + "PlayerStatus[\"WARRIOR\"][\"AttackPower\"].Basis = 100;\n"
            + "PlayerStatus[\"WARRIOR\"][\"AttackPower\"].Increment = 0;\n");
    Files.writeString(
        formula.resolve("UpdateStatus.lua"),
        "local hasFloatStatusList = { \"AttackPower\" }\n"
            + "function CommonStatusInit(actor)\n"
            + "actor:SetFloat(\"AttackPower\", 100);\n"
            + "end\n"
            + "function CalculatePlayerStatus(actor)\n"
            + "actor:SetFloat(\"AttackPower\", 100);\n"
            + "end\n");
  }

  private static void seedDatabase(Database db) throws Exception {
    db.applySchema();
    for (String sql :
        List.of(
            "CREATE TABLE IF NOT EXISTS p3_status_revision(character_id INTEGER PRIMARY KEY,"
                + "revision INTEGER NOT NULL)",
            "CREATE TABLE IF NOT EXISTS p4_account_collection(account_id INTEGER NOT NULL,"
                + "category TEXT NOT NULL,collection_id TEXT NOT NULL,"
                + "PRIMARY KEY(account_id,category,collection_id))",
            "CREATE TABLE IF NOT EXISTS character_quest_title(oid INTEGER PRIMARY KEY,"
                + "character_id INTEGER,title_id TEXT,expire_time TEXT)",
            "CREATE TABLE IF NOT EXISTS quest_title_definition(title_id TEXT PRIMARY KEY,"
                + "definition_xml TEXT)",
            "CREATE TABLE IF NOT EXISTS p4_selected_title(character_id INTEGER NOT NULL,"
                + "slot INTEGER NOT NULL,oid INTEGER NOT NULL,PRIMARY KEY(character_id,slot))",
            "CREATE TABLE IF NOT EXISTS ClassInfo(row_id INTEGER PRIMARY KEY,ClassType INTEGER,"
                + "Id TEXT,BaseStatusId TEXT)",
            "CREATE TABLE IF NOT EXISTS DefaultStatusData(row_id INTEGER PRIMARY KEY,Key TEXT,"
                + "StatusType TEXT,Range TEXT)",
            "CREATE TABLE IF NOT EXISTS ItemInfo(row_id INTEGER,Id TEXT,InventoryTab TEXT,"
                + "UsableInfo_UseEffect TEXT,EquipInfo_MaxDurability INTEGER DEFAULT 0,"
                + "ItemLevel INTEGER DEFAULT 0,EquipInfo_EquipPart TEXT DEFAULT '',"
                + "src_file TEXT DEFAULT '',EquipInfo_Status_key TEXT DEFAULT '',"
                + "EquipInfo_Status_value TEXT DEFAULT '',EquipInfo_BaseStatusId TEXT DEFAULT '')",
            "CREATE TABLE IF NOT EXISTS item_detail(equip_id INTEGER PRIMARY KEY,"
                + "attack_power REAL DEFAULT 0)",
            "CREATE TABLE IF NOT EXISTS equipment_instance_status(instance_id INTEGER,"
                + "kind TEXT DEFAULT '',status_key TEXT DEFAULT '',"
                + "value REAL DEFAULT 0,source TEXT DEFAULT '')",
            "CREATE TABLE IF NOT EXISTS p3_dye(instance INTEGER,channel INTEGER,color INTEGER)",
            "CREATE TABLE IF NOT EXISTS inventory_tab_map(tab_value INTEGER,code TEXT,scope TEXT)",
            "CREATE TABLE IF NOT EXISTS consumable_item_definition(item_id TEXT,definition_xml TEXT)",
            "CREATE TABLE IF NOT EXISTS character_inventory_expansion(character_id INTEGER,"
                + "paid_expand_level INTEGER)",
            "CREATE TABLE IF NOT EXISTS InventoryExtendLevelInfo(src_file TEXT,"
                + "ExpandLevel INTEGER,SlotSize INTEGER,CashInventoryNumber INTEGER)",
            "CREATE TABLE IF NOT EXISTS character_inventory(id INTEGER PRIMARY KEY,"
                + "character_id INTEGER,item_row_id INTEGER DEFAULT 0,item_id TEXT,"
                + "stack_count INTEGER,option_choice TEXT DEFAULT '',expire_time TEXT DEFAULT '0',"
                + "tab INTEGER DEFAULT 0,slot_index INTEGER DEFAULT 0,equipped INTEGER DEFAULT 0,"
                + "item_serial INTEGER DEFAULT 0,item_serial_hi INTEGER DEFAULT 0,"
                + "grade INTEGER DEFAULT 0,durability INTEGER DEFAULT 0,enhance_level INTEGER DEFAULT 0)",
            "CREATE TABLE IF NOT EXISTS character_progression(character_id INTEGER PRIMARY KEY,"
                + "skill_points INTEGER DEFAULT 0,updated_at TEXT DEFAULT CURRENT_TIMESTAMP)",
            "CREATE TABLE IF NOT EXISTS character_skill(character_id INTEGER,skill_id TEXT,"
                + "level INTEGER,slot_order INTEGER,source TEXT DEFAULT 'paid',"
                + "created_at TEXT DEFAULT CURRENT_TIMESTAMP,"
                + "updated_at TEXT DEFAULT CURRENT_TIMESTAMP,"
                + "PRIMARY KEY(character_id,skill_id))",
            "CREATE TABLE IF NOT EXISTS character_skill_spending(id INTEGER PRIMARY KEY AUTOINCREMENT,"
                + "character_id INTEGER,skill_id TEXT,old_level INTEGER,new_level INTEGER,"
                + "sp_cost INTEGER)",
            "CREATE TABLE IF NOT EXISTS character_skill_reset_mark(character_id INTEGER PRIMARY KEY,"
                + "last_id INTEGER)",
            "CREATE TABLE IF NOT EXISTS character_skill_growth_event(character_id INTEGER,"
                + "skill_id TEXT,level INTEGER)",
            "CREATE TABLE IF NOT EXISTS skill_level_growth_rule(skill_id TEXT,enabled INTEGER)",
            "CREATE TABLE IF NOT EXISTS Skill(row_id INTEGER PRIMARY KEY,Id TEXT,"
                + "OwnerClassType TEXT,UsableClassTypeList TEXT,SkillType TEXT,"
                + "SkillDetailInfo_MaxLevel INTEGER,SkillDetailInfo_MinLevelToLearn INTEGER,"
                + "SkillDetailInfo_LearnInterval INTEGER,SkillDetailInfo_LimitedLevel INTEGER,"
                + "SkillDetailInfo_SpToLearn INTEGER,SkillDetailInfo_AutoLearnSkillLevel INTEGER DEFAULT 0,"
                + "IncompatibleSkills TEXT,"
                + "BeAwakenToLearn INTEGER DEFAULT 0,IsAwakeningSkill INTEGER DEFAULT 0,"
                + "IsDeadlySkill INTEGER DEFAULT 0,IsOvercome INTEGER DEFAULT 0,"
                + "SkillDetailInfo_AwakeningPointToLearn INTEGER DEFAULT 0,"
                + "SkillDetailInfo_TierAttackPowerToLearn INTEGER DEFAULT 0,"
                + "IsCatalapisSkill TEXT DEFAULT 'false',UseEventOptionInPvp TEXT DEFAULT 'false')",
            "CREATE TABLE IF NOT EXISTS EventOptionInfo(row_id INTEGER PRIMARY KEY,"
                + "_parent_table TEXT,_parent_row_id TEXT,SkillLevelRange TEXT,"
                + "EventOptionIds TEXT,Id TEXT)",
            "CREATE TABLE IF NOT EXISTS character_protocol_skill(oid INTEGER PRIMARY KEY AUTOINCREMENT,"
                + "character_id INTEGER,skill_id TEXT,bonus_point INTEGER DEFAULT 0,"
                + "bonus_cooldown REAL DEFAULT 0,catalapis_consume_count INTEGER,"
                + "overclock_point INTEGER DEFAULT 0,UNIQUE(character_id,skill_id))",
            "CREATE TABLE IF NOT EXISTS character_skill_event(serial INTEGER PRIMARY KEY AUTOINCREMENT,"
                + "character_id INTEGER,skill_id TEXT,event_id TEXT,"
                + "UNIQUE(character_id,skill_id,event_id))",
            "CREATE TABLE IF NOT EXISTS OverrideSkillInfo(row_id INTEGER PRIMARY KEY,"
                + "_parent_table TEXT,_parent_row_id TEXT,SkillLevelRange TEXT,SpToLearn INTEGER)",
            "CREATE TABLE IF NOT EXISTS PrecedingSkill(row_id INTEGER PRIMARY KEY,"
                + "_parent_table TEXT,_parent_row_id TEXT,SkillId TEXT,Level INTEGER)",
            "CREATE TABLE IF NOT EXISTS character_equipment(character_id INTEGER,slot TEXT,"
                + "equip_id INTEGER,instance_id INTEGER)",
            "CREATE TABLE IF NOT EXISTS character_quest_permanent_stat(character_id INTEGER,"
                + "status_key TEXT,value INTEGER)",
            "CREATE TABLE IF NOT EXISTS account_vip(account_id INTEGER,membership_expire TEXT,"
                + "vip_point INTEGER)",
            "CREATE TABLE IF NOT EXISTS vip_effect_status(status_key TEXT,status_value REAL,"
                + "vip_step TEXT,step_level INTEGER)",
            "CREATE TABLE IF NOT EXISTS vip_level_rule(level INTEGER,min_point INTEGER,tier TEXT,"
                + "sub INTEGER)",
            "CREATE TABLE IF NOT EXISTS stage_combat_power_setting(key TEXT PRIMARY KEY, value REAL)",
            "INSERT OR REPLACE INTO stage_combat_power_setting VALUES"
                + "('percent',100.0),('primary_step',20.0),('primary_linear',0.0005),"
                + "('primary_step_bonus',0.03),('attack_factor',1.0),('critical_BaseProbability',1.0),"
                + "('critical_DeltaPerValueDiff',1.0),('critical_Min',0.0),('critical_Max',6.0)",
            "CREATE TABLE IF NOT EXISTS stage_combat_power_critical_requirement("
                + "level INT PRIMARY KEY, required_rating REAL)",
            "INSERT OR REPLACE INTO stage_combat_power_critical_requirement VALUES(60, 1800.0)",
            "INSERT INTO ClassInfo VALUES(1,1,'WARRIOR','')",
            "INSERT INTO DefaultStatusData VALUES(1,'AttackPower','Float',''),"
                + "(2,'MaxHp','Int64','')",
            "INSERT INTO account(id,login,password_hash) VALUES(1,'l149_gauge_user','x')",
            "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,exp,gold)"
                + " VALUES(1,1,0,'L149GaugeHero',1,60,0,100000)",
            "INSERT INTO character_progression(character_id,skill_points) VALUES(1,15)",
            "INSERT INTO inventory_tab_map VALUES(1,'OWNED_CONSUMABLES','ROLE')",
            "INSERT INTO InventoryExtendLevelInfo VALUES('GeneralInfo_CN.xml',1,16,0)",
            "INSERT INTO ItemInfo(row_id,Id,InventoryTab,UsableInfo_UseEffect) "
                + "VALUES(101,'own-reset','OWNED_CONSUMABLES','RESET_SKILLS')",
            "INSERT INTO consumable_item_definition VALUES('own-reset',"
                + "'<item><UsableInfo><UseEffect value=\"RESET_SKILLS\"/></UsableInfo></item>')",
            "INSERT INTO character_inventory(id,character_id,item_row_id,item_id,stack_count,"
                + "option_choice,expire_time,tab,slot_index,equipped)"
                + " VALUES(501,1,101,'own-reset',2,'','1900-01-01 00:00:00',1,3,0)",
            "INSERT INTO Skill(row_id,Id,OwnerClassType,UsableClassTypeList,SkillType,"
                + "SkillDetailInfo_MaxLevel,SkillDetailInfo_MinLevelToLearn,"
                + "SkillDetailInfo_LearnInterval,SkillDetailInfo_LimitedLevel,"
                + "SkillDetailInfo_SpToLearn,IncompatibleSkills)"
                + " VALUES(1,'" + SKILL_ID + "','WARRIOR','WARRIOR','ACTIVE',10,1,1,60,2,'')",
            "INSERT INTO character_skill(character_id,skill_id,level,slot_order,source)"
                + " VALUES(1,'" + SKILL_ID + "',2,4,'paid')",
            "INSERT INTO character_skill_spending(id,character_id,skill_id,old_level,new_level,sp_cost)"
                + " VALUES(1,1,'" + SKILL_ID + "',0,1,2),(2,1,'" + SKILL_ID + "',1,2,3)")) {
      execSql(db, sql);
    }
  }

  private static Session createSession(GameContext ctx) {
    Session session = new Session("l149-gauge-session", new EmbeddedChannel(), Stage.GAME);
    session.account("l149_gauge_user");
    session.characterId(CHAR_ID);
    session.playerSerial(PLAYER_SERIAL);
    session.combatPlayerHp(500.0);
    session.equipmentSnapshot(new EquipmentSnapshot(CHAR_ID, List.of(), "equip-0", Map.of()));
    ctx.sessions().add(session);
    return session;
  }

  private static void bindCombatRoom(Session session) {
    byte[] identityFrame =
        ByteBuffer.allocate(8)
            .order(ByteOrder.LITTLE_ENDIAN)
            .putInt(0)
            .putInt(PLAYER_SERIAL)
            .array();
    session.stageRoom().combat().noteFrame(session, 0, 0x1DD9, identityFrame);
    WaveSpawner.WaveNpc npc =
        new WaveSpawner.WaveNpc(
            "GoblinFrontier_Soldier", 1, 0, 0, 0, 1, 1, "", 1, 1, 1, 10_000L);
    byte[] spawnFrame = WaveSpawner.buildCreateNpc(npc, MONSTER_SERIAL, PLAYER_SERIAL);
    session.stageRoom().combat().noteFrame(session, 1, 0x6D54, spawnFrame);
  }

  private static Packet useItemPacket(int tab, int slot) {
    byte[] body = new PacketWriter().u32(tab).u16(slot).toByteArray();
    return new Packet(0xBBC1, body);
  }

  private static byte[] u32(int value) {
    return new PacketWriter().u32(value).toByteArray();
  }

  private static Packet livePacket(int opcode, byte[] payload, int sequence) {
    byte[] body = Arrays.copyOf(payload, payload.length + 3);
    body[payload.length] = (byte) sequence;
    byte[] frame = FrameCodec.packetBuffer(FrameCodec.HASH_NETSTREAM, opcode, body);
    int checksum = 0;
    for (int offset = 0; offset < frame.length - 2; offset++) {
      checksum ^= Byte.toUnsignedInt(frame[offset]) << 8;
      for (int bit = 0; bit < Byte.SIZE; bit++) {
        int poly = (checksum & 0x8000) == 0 ? 0 : 0x8005;
        checksum = ((checksum << 1) ^ poly) & 0xFFFF;
      }
    }
    body[payload.length + 1] = (byte) (checksum >>> 8);
    body[payload.length + 2] = (byte) checksum;
    return new Packet(opcode, body);
  }

  private static List<Packet> drainFrames(Session session) {
    var channel = (EmbeddedChannel) session.channel();
    channel.runPendingTasks();
    List<Packet> packets = new ArrayList<>();
    for (Object out = channel.readOutbound(); out != null; out = channel.readOutbound()) {
      ByteBuf buf = (ByteBuf) out;
      try {
        byte[] frame = new byte[buf.readableBytes()];
        buf.readBytes(frame);
        int opcode = (frame[4] & 255) | ((frame[5] & 255) << 8);
        packets.add(new Packet(opcode, Arrays.copyOfRange(frame, 6, frame.length)));
      } finally {
        buf.release();
      }
    }
    return packets;
  }

  private static int firstIndex(List<Packet> packets, int opcode) {
    for (int i = 0; i < packets.size(); i++) {
      if (packets.get(i).opcode() == opcode) {
        return i;
      }
    }
    return -1;
  }

  private static int firstU32(List<Packet> packets, int opcode) {
    Packet found =
        packets.stream().filter(p -> p.opcode() == opcode).findFirst().orElseThrow();
    return ByteBuffer.wrap(found.body(), 0, 4).order(ByteOrder.LITTLE_ENDIAN).getInt();
  }

  private static void execSql(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static long scalar(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        var rs = st.executeQuery(sql)) {
      check(rs.next(), "scalar row exists: " + sql);
      return rs.getLong(1);
    }
  }
}
