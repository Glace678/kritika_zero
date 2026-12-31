/* 【模块职责】验证副本内禁止 0xBBC1 洗点、城镇洗点清理特攻激活态与洗点/学技能后立即推送 0x221A 面板重算。
 * 【上游入口与下游输出】独立命令行回归入口，通过真实 GameContext、SkillActions 与 SQLite 校验包序、账本与面板零偏差。
 * 【线程模型与不变量】单线程临时库隔离执行；副本内拒绝不得扣石或改技能，城镇洗点保持 0xFE35 -> 0x3725 包序。
 * 【安全修改指南（供人类与轻量 AI 阅读）】调整 SkillResetSync、SkillActions 或状态重算触发逻辑后重新运行本测试。
 */

package org.jfzr.hardening;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.EquipmentSnapshot;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.SkillInstanceDao;
import org.jfzr.feature.P12ProgressionMiscService;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.feature.SkillActions;
import org.jfzr.feature.SpecialAttackStateService;
import org.jfzr.feature.SpecialAttackStateService.State;
import org.jfzr.game.GameContext;
import org.jfzr.game.PlayerStatusCalculator;
import org.jfzr.protocol.ActorEquipmentStatusSync;
import org.jfzr.protocol.ConsumableUseCodec;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.SkillActionCodec;
import org.jfzr.protocol.StatusBundleCodec;
import org.jfzr.protocol.WaveSpawner;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class L149SkillResetSyncTest {
  private static final int CHAR_ID = 1;
  private static final int PLAYER_SERIAL = 7001;
  private static final int MONSTER_SERIAL = 41001;
  private static final int RESET_TAB = 1;
  private static final int RESET_SLOT = 3;
  private static final String SKILL_ID = "WarriorSlash";
  private static int assertions;

  private L149SkillResetSyncTest() {}

  private static void check(boolean ok, String message) {
    if (!ok) {
      throw new AssertionError("FAIL: " + message);
    }
    assertions++;
  }

  public static void main(String[] args) throws Exception {
    Path tmp = Files.createTempDirectory("l149-skill-reset-sync-");
    try {
      runEndToEnd(tmp);
      System.out.println("PASS L149SkillResetSyncTest assertions=" + assertions);
    } finally {
      try (var stream = Files.walk(tmp)) {
        stream.sorted((a, b) -> b.compareTo(a)).forEach(p -> p.toFile().delete());
      }
    }
  }

  private static void runEndToEnd(Path root) throws Exception {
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

        verifyBaselineStatus(ctx, session);
        activateSpecialAttack(stateDao, session);
        verifyDungeonResetRejected(db, stateDao, actions, session);
        verifyBoundStageRoomResetRejected(db, stateDao, actions, session);
        verifyDungeonNonResetFallsThrough(actions, session);
        verifyTownResetClearsSpecialAttackAndPublishesStatus(db, stateDao, ctx, actions, session);
        verifyTownSkillLearnPublishesStatus(db, ctx, actions, session);
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
      }
    }
  }

  private static void verifyBaselineStatus(GameContext ctx, Session session) {
    session.villageEntry(true);
    ActorEquipmentStatusSync.publish(ctx, session);
    List<Packet> baseline = drainFrames(session);
    check(countOpcode(baseline, StatusBundleCodec.OPCODE) == 1, "baseline 0x221A published");
    assertZeroDriftFromColdStatus(ctx, session, "baseline");
  }

  private static void activateSpecialAttack(P12WaveStateDao stateDao, Session session) {
    session.villageEntry(false);
    session.dungeonRunId("run-l149-1");
    bindCombatRoom(session);
    SpecialAttackStateService.setAwakened(stateDao, CHAR_ID, true);
    SpecialAttackStateService.chargeGauge(stateDao, CHAR_ID, 200, System.currentTimeMillis());
    SpecialAttackStateService.handle(
        stateDao,
        CHAR_ID,
        session,
        livePacket(P12ProgressionMiscService.OP_SPECIAL_ATTACK_ACTIVATE, u32(MONSTER_SERIAL), 1),
        new java.util.LinkedHashMap<>());
    check(
        SpecialAttackStateService.loadSnapshot(stateDao, CHAR_ID).state() == State.ACTIVATED,
        "special attack entered ACTIVATED state");
  }

  private static void verifyDungeonResetRejected(
      Database db, P12WaveStateDao stateDao, SkillActions actions, Session session)
      throws Exception {
    session.villageEntry(false);
    boolean handled = actions.onPacket(session, useItemPacket(RESET_TAB, RESET_SLOT));
    check(handled, "0xBBC1 reset stone in dungeon must be consumed and rejected");
    List<Packet> frames = drainFrames(session);
    check(countOpcode(frames, 0x3725) == 1, "dungeon rejection emits 0x3725");
    check(firstU32(frames, 0x3725) == ConsumableUseCodec.result("INVALID_DATA"),
        "dungeon rejection returns INVALID_DATA");
    check(countOpcode(frames, 0xFE35) == 0, "dungeon rejection must not emit 0xFE35");
    check(countOpcode(frames, StatusBundleCodec.OPCODE) == 0,
        "dungeon rejection must not emit 0x221A");
    check(scalar(db, "SELECT stack_count FROM character_inventory WHERE id=501") == 2,
        "reset stone count unchanged on dungeon rejection");
    check(scalar(db, "SELECT level FROM character_skill WHERE character_id=1 AND skill_id='"
        + SKILL_ID + "'") == 2, "skill level unchanged on dungeon rejection");
    check(scalar(db, "SELECT skill_points FROM character_progression WHERE character_id=1") == 15,
        "SP unchanged on dungeon rejection");
    check(SpecialAttackStateService.loadSnapshot(stateDao, CHAR_ID).state() == State.ACTIVATED,
        "special attack state untouched on rejected reset");
  }

  private static void verifyBoundStageRoomResetRejected(
      Database db, P12WaveStateDao stateDao, SkillActions actions, Session session)
      throws Exception {
    // Even if villageEntry is toggled true while still bound to an active combat room, reject.
    session.villageEntry(true);
    session.dungeonRunId(null);
    boolean handled = actions.onPacket(session, useItemPacket(RESET_TAB, RESET_SLOT));
    check(handled, "0xBBC1 reset stone with bound StageRoom must be rejected");
    List<Packet> frames = drainFrames(session);
    check(countOpcode(frames, 0x3725) == 1, "bound room rejection emits 0x3725");
    check(firstU32(frames, 0x3725) == ConsumableUseCodec.result("INVALID_DATA"),
        "bound room rejection returns INVALID_DATA");
    check(countOpcode(frames, 0xFE35) == 0, "bound room rejection must not emit 0xFE35");
    check(scalar(db, "SELECT stack_count FROM character_inventory WHERE id=501") == 2,
        "reset stone count unchanged when StageRoom is bound");
    check(scalar(db, "SELECT level FROM character_skill WHERE character_id=1 AND skill_id='"
        + SKILL_ID + "'") == 2, "skill level unchanged when StageRoom is bound");
    check(SpecialAttackStateService.loadSnapshot(stateDao, CHAR_ID).state() == State.ACTIVATED,
        "special attack remains ACTIVATED when StageRoom reset is rejected");
  }

  private static void verifyDungeonNonResetFallsThrough(SkillActions actions, Session session) {
    session.villageEntry(false);
    boolean handled = actions.onPacket(session, useItemPacket(RESET_TAB, 6));
    check(!handled, "non-reset 0xBBC1 consumable in dungeon must fall through");
    check(drainFrames(session).isEmpty(), "non-reset fallthrough emits no packets");
  }

  private static void verifyTownResetClearsSpecialAttackAndPublishesStatus(
      Database db,
      P12WaveStateDao stateDao,
      GameContext ctx,
      SkillActions actions,
      Session session)
      throws Exception {
    session.leaveStageRoom();
    session.dungeonRunId(null);
    session.villageEntry(true);

    boolean handled = actions.onPacket(session, useItemPacket(RESET_TAB, RESET_SLOT));
    check(handled, "town 0xBBC1 skill reset must be accepted");
    List<Packet> frames = drainFrames(session);

    int fe35Index = firstIndex(frames, 0xFE35);
    int replyIndex = firstIndex(frames, 0x3725);
    int statusIndex = firstIndex(frames, StatusBundleCodec.OPCODE);
    check(fe35Index >= 0 && replyIndex > fe35Index,
        "0xFE35 must precede 0x3725 on successful town skill reset");
    check(firstU32(frames, 0x3725) == ConsumableUseCodec.result("OK"),
        "town skill reset 0x3725 returns OK");
    check(statusIndex > replyIndex,
        "0x221A status sync must be published after 0x3725 on town skill reset");

    check(scalar(db, "SELECT stack_count FROM character_inventory WHERE id=501") == 1,
        "reset stone decremented in town");
    check(scalar(db, "SELECT count(*) FROM character_skill WHERE character_id=1 AND skill_id='"
        + SKILL_ID + "'") == 0, "paid skill removed on reset");
    check(scalar(db, "SELECT skill_points FROM character_progression WHERE character_id=1") == 20,
        "SP refunded accurately (15 + 5 = 20)");
    check(SpecialAttackStateService.loadSnapshot(stateDao, CHAR_ID).state() == State.IDLE,
        "SpecialAttackStateService reset to IDLE after town skill reset");
    assertZeroDriftFromColdStatus(ctx, session, "after town skill reset");
  }

  private static void verifyTownSkillLearnPublishesStatus(
      Database db, GameContext ctx, SkillActions actions, Session session) throws Exception {
    int skillHash = SkillInstanceDao.hash(SKILL_ID);
    byte[] learnBody =
        new PacketWriter().u32(Integer.toUnsignedLong(skillHash)).bytes(new byte[3]).toByteArray();
    boolean handled = actions.onPacket(session, new Packet(SkillActionCodec.LEARN, learnBody));
    check(handled, "town skill learn packet handled");
    List<Packet> frames = drainFrames(session);

    int learnReplyIndex = firstIndex(frames, SkillActionCodec.LEARN_RESULT);
    int statusIndex = firstIndex(frames, StatusBundleCodec.OPCODE);
    check(learnReplyIndex >= 0 && firstU32(frames, SkillActionCodec.LEARN_RESULT) == 0,
        "skill learn reply 16799 returned OK");
    check(statusIndex > learnReplyIndex,
        "skill learn immediately publishes 0x221A status sync");
    check(scalar(db, "SELECT level FROM character_skill WHERE character_id=1 AND skill_id='"
        + SKILL_ID + "'") == 1, "skill learned at level 1");
    check(scalar(db, "SELECT skill_points FROM character_progression WHERE character_id=1") == 18,
        "SP deducted (20 - 2 = 18)");
    assertZeroDriftFromColdStatus(ctx, session, "after town skill learn");
  }

  private static void assertZeroDriftFromColdStatus(
      GameContext ctx, Session session, String phase) {
    PlayerStatusCalculator.Result cold =
        ctx.playerStatuses().calculate("WARRIOR", 60, session.equipmentSnapshot());
    Map<String, Double> live = session.actorStatusValues();
    check(!live.isEmpty(), "session.actorStatusValues populated " + phase);
    for (var entry : cold.values().entrySet()) {
      double actual = live.getOrDefault(entry.getKey(), Double.NaN);
      check(
          Double.isFinite(actual) && Math.abs(actual - entry.getValue()) < 1e-9,
          "status drift on " + entry.getKey() + " " + phase
              + ": expected=" + entry.getValue() + " actual=" + actual);
    }
  }

  private static ServerConfig buildConfig(Path root, SoloBalance solo) {
    return new ServerConfig(
        "127.0.0.1", 39148, 39146, 39145,
        root.resolve("l149.db").toString(), root.toString(),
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
            "INSERT INTO account(id,login,password_hash) VALUES(1,'l149_user','x')",
            "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,exp,gold)"
                + " VALUES(1,1,0,'L149Hero',1,60,0,100000)",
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
    Session session = new Session("l149-session", new EmbeddedChannel(), Stage.GAME);
    session.account("l149_user");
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

  private static int countOpcode(List<Packet> packets, int opcode) {
    return (int) packets.stream().filter(p -> p.opcode() == opcode).count();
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
