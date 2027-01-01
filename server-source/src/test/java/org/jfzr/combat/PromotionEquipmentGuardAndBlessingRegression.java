/* 【模块职责】定向回归验证转职接入 L089_PromotionEquipmentGuard 与 ClassPromotionSync 祝福清理。
 * 【上游入口与下游输出】在隔离临时 SQLite 与 EmbeddedChannel 中直接调用 CharacterPromotionDao.grant 与 ClassPromotionSync.publish。
 * 【线程模型与不变量】单线程隔离库；验证不兼容装备/时装回包、兼容装备保留、满包事务回滚、生效祝福解除与卸装差异包下发。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改转职事务或同步推包后运行 build.py 及本类 main 核验全部断言。
 */

package org.jfzr.combat;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Constructor;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.StageCombatPowerMigration;
import org.jfzr.data.dao.CharacterPromotionDao;
import org.jfzr.data.dao.EquipmentSnapshot;
import org.jfzr.data.dao.InventoryCapacityDao;
import org.jfzr.data.dao.QuestRulesDao;
import org.jfzr.feature.WriteTxn;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.ClassPromotionSync;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.StageCombatState;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;
import org.jfzr.util.SlotKey;

public final class PromotionEquipmentGuardAndBlessingRegression {
  private static final int CHAR_ID = 2001;
  private static final int CLASS_WARRIOR = 1;
  private static final int CLASS_BERSERKER = 4;
  private static final long WEAPON_INST = 5101L;
  private static final long RING_INST = 5102L;
  private static final long AVATAR_INST = 6101L;
  private static final String PROMO_QUEST = "Q_PROMO_BZK";
  private static final String BLESSING_SKILL = "Skill_W1";
  private static final String STAGE_ID = "TestPromoStage";
  private static final String STAT_KEY = "ElementalEnchantFireLevel";
  private static final double STAT_DELTA = 25.0;

  private static final String PROMO_RULE_XML =
      """
      <item>
        <AcceptCondition><Classes><item value="WARRIOR"/></Classes></AcceptCondition>
        <CompleteReward><ChangeClass value="BERSERKER"/></CompleteReward>
      </item>
      """;

  private PromotionEquipmentGuardAndBlessingRegression() {}

  public static void main(String[] args) throws Exception {
    verifyPromotionUnequipsIncompatibleAndKeepsCompatible();
    verifyFullBagRollsBackEntirePromotion("EQUIPMENT_TAB", true, false);
    verifyFullBagRollsBackEntirePromotion("AVATAR_TAB", false, true);
    verifyPublishClearsBlessingAndRefreshesEquipmentDeltas();
    System.out.println("PASS PromotionEquipmentGuardAndBlessingRegression: all 4 scenarios passed");
  }

  private static void verifyPromotionUnequipsIncompatibleAndKeepsCompatible() throws Exception {
    Path dir = Files.createTempDirectory("promo-equip-guard-ok-");
    try {
      Path dbPath = dir.resolve("promo-ok.db");
      seedFixtureDatabase(dbPath, 8, false, false);
      try (Database db = openSoloDatabase(dbPath)) {
        CharacterPromotionDao.Change change = executePromotion(db);
        require(change != null && "BERSERKER".equals(change.newClass()), "应成功转职为 BERSERKER");
        try (Connection conn = db.open()) {
          assertInt(CLASS_BERSERKER, queryInt(conn, "SELECT class_id FROM game_character WHERE id=" + CHAR_ID), "职业应更新为 BERSERKER");
          assertInt(0, queryInt(conn, "SELECT count(*) FROM character_equipment WHERE character_id=" + CHAR_ID + " AND slot='MAIN_WEAPON'"), "不兼容武器应从 character_equipment 移除");
          assertInt(1, queryInt(conn, "SELECT count(*) FROM character_equipment WHERE character_id=" + CHAR_ID + " AND slot='RING_1'"), "兼容戒指应保持穿戴");
          assertInt(0, queryInt(conn, "SELECT count(*) FROM p3_worn WHERE character_id=" + CHAR_ID), "不兼容 P3 时装应从 p3_worn 移除");
          assertReturnedToBag(conn, WEAPON_INST, 0);
          assertReturnedToBag(conn, AVATAR_INST, 4);
          assertInt(1, queryInt(conn, "SELECT equipped FROM character_inventory WHERE id=" + RING_INST), "兼容戒指 equipped 应保持 1");
        }
      }
    } finally {
      deleteRecursively(dir);
    }
  }

  private static void verifyFullBagRollsBackEntirePromotion(
      String label, boolean fillEquipBag, boolean fillAvatarBag) throws Exception {
    Path dir = Files.createTempDirectory("promo-equip-guard-full-");
    try {
      Path dbPath = dir.resolve("promo-full.db");
      seedFixtureDatabase(dbPath, 2, fillEquipBag, fillAvatarBag);
      boolean threwCapacity = false;
      try (Database db = openSoloDatabase(dbPath);
          Connection conn = db.open();
          WriteTxn tx = WriteTxn.withFiveSecondWait(conn)) {
        QuestRulesDao.Rule rule = QuestRulesDao.find(conn, PROMO_QUEST);
        CharacterPromotionDao.grant(conn, CHAR_ID, rule);
        tx.commit();
      } catch (IllegalStateException expected) {
        threwCapacity = expected.getMessage() != null && expected.getMessage().contains("Insufficient");
      }
      require(threwCapacity, label + " 满载时 CharacterPromotionDao.grant 必须抛出容量不足异常");
      assertRollbackIntact(dbPath, label);
    } finally {
      deleteRecursively(dir);
    }
  }

  private static void verifyPublishClearsBlessingAndRefreshesEquipmentDeltas() throws Exception {
    Path dir = Files.createTempDirectory("promo-publish-blessing-");
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Path dbPath = dir.resolve("promo-publish.db");
      seedFixtureDatabase(dbPath, 8, false, false);
      try (Database db = openSoloDatabase(dbPath);
          GameContext ctx = newGameContext(dir, db)) {
        Session session = makeDungeonSession(channel);
        EquipmentSnapshot before = ctx.equipment().snapshot(CHAR_ID);
        require(before.item("MAIN_WEAPON") != null && before.item("RING_1") != null, "转职前快照应包含武器与戒指");
        session.equipmentSnapshot(before);
        session.equipmentPublishedRevision(before.revision());

        StageCombatState room = session.stageRoom().combat();
        SkillBlessings blessings = new SkillBlessings(room, session);
        List<Packet> blessingPackets = new ArrayList<>();
        SkillBlessingBook book = buildBlessingBook(db, dir);
        SkillCast.Contact contact = new SkillCast.Contact(1.0, "NONE", "STRIKE", BLESSING_SKILL, 1L, 0);
        blessings.paid(db, dir, session, contact, book, System.nanoTime(), blessingPackets::add);
        pumpChannel(channel, 100L);
        require(blessings.panel(session, System.nanoTime()).get(STAT_KEY) == 35.0, "转职前旧职业祝福应已生效");
        blessingPackets.clear();

        CharacterPromotionDao.Change change = executePromotion(db);
        drainOutboundOpcodes(channel);
        ClassPromotionSync.publish(ctx, session, change);
        pumpChannel(channel, 40L);

        double baseAfter = session.actorStatusValues().getOrDefault(STAT_KEY, 0.0);
        double panelAfter = blessings.panel(session, System.nanoTime()).getOrDefault(STAT_KEY, 0.0);
        require(Double.compare(panelAfter, baseAfter) == 0, "转职发布后旧职业祝福加成必须立即清除");
        require(SkillBlessings.activeCount(CHAR_ID) == 0, "转职发布后 SkillBlessings 注册表计数必须归零");
        require(blessingPackets.stream().anyMatch(p -> p.opcode() == 0x77F7), "应下发祝福摘除徽章 0x77F7");
        EquipmentSnapshot after = session.equipmentSnapshot();
        require(after != null && after.item("MAIN_WEAPON") == null, "会话装备快照应已移除不兼容武器");
        require(after.item("RING_1") != null, "会话装备快照应保留兼容戒指");

        List<Integer> sentOpcodes = drainOutboundOpcodes(channel);
        require(sentOpcodes.contains(9317), "应下发转职与 SP 变更包 9317");
        require(sentOpcodes.contains(60812), "应下发回包物品定义 60812");
        require(sentOpcodes.contains(19427), "应下发装备卸载差异包 19427");
        require(sentOpcodes.contains(8730), "应下发刷新后的角色状态束 8730");
      }
    } finally {
      channel.finishAndReleaseAll();
      deleteRecursively(dir);
    }
  }

  private static CharacterPromotionDao.Change executePromotion(Database db) throws Exception {
    try (Connection conn = db.open();
        WriteTxn tx = WriteTxn.withFiveSecondWait(conn)) {
      QuestRulesDao.Rule rule = QuestRulesDao.find(conn, PROMO_QUEST);
      CharacterPromotionDao.Change change = CharacterPromotionDao.grant(conn, CHAR_ID, rule);
      tx.commit();
      return change;
    }
  }

  private static void assertRollbackIntact(Path dbPath, String label) throws Exception {
    try (Database db = openSoloDatabase(dbPath);
        Connection conn = db.open()) {
      assertInt(CLASS_WARRIOR, queryInt(conn, "SELECT class_id FROM game_character WHERE id=" + CHAR_ID), label + " 回滚后职业应保持 WARRIOR");
      assertInt(2, queryInt(conn, "SELECT count(*) FROM character_equipment WHERE character_id=" + CHAR_ID), label + " 回滚后普通装备不能丢失");
      assertInt(1, queryInt(conn, "SELECT count(*) FROM p3_worn WHERE character_id=" + CHAR_ID), label + " 回滚后 P3 时装不能丢失");
      assertInt(1, queryInt(conn, "SELECT equipped FROM character_inventory WHERE id=" + WEAPON_INST), label + " 回滚后武器应保持 equipped=1");
      assertInt(1, queryInt(conn, "SELECT equipped FROM character_inventory WHERE id=" + AVATAR_INST), label + " 回滚后时装应保持 equipped=1");
      assertInt(30, queryInt(conn, "SELECT skill_points FROM character_progression WHERE character_id=" + CHAR_ID), label + " 回滚后 SP 应保持 30");
      assertInt(1, queryInt(conn, "SELECT count(*) FROM character_skill WHERE character_id=" + CHAR_ID + " AND skill_id='Skill_W1'"), label + " 回滚后原职业技能应保留");
      assertInt(0, queryInt(conn, "SELECT count(*) FROM character_skill WHERE character_id=" + CHAR_ID + " AND skill_id='Skill_B1'"), label + " 回滚后新职业技能不能脏写");
      assertInt(0, queryInt(conn, "SELECT count(*) FROM character_class_change WHERE character_id=" + CHAR_ID), label + " 回滚后转职记录不能脏写");
    }
  }

  private static void assertReturnedToBag(Connection conn, long instanceId, int expectedTab) throws Exception {
    String sql = "SELECT equipped,tab,slot_index,slot_key FROM character_inventory WHERE id=? AND character_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, instanceId);
      ps.setLong(2, CHAR_ID);
      try (ResultSet rs = ps.executeQuery()) {
        require(rs.next(), "回包实例缺失: " + instanceId);
        assertInt(0, rs.getInt(1), "回包后 equipped 必须为 0");
        assertInt(expectedTab, rs.getInt(2), "回包目标页不匹配");
        int slotIndex = rs.getInt(3);
        require(slotIndex >= 0, "回包槽位必须非负");
        assertInt(SlotKey.of(slotIndex), rs.getInt(4), "slot_key 必须与槽位匹配");
      }
    }
  }

  private static Database openSoloDatabase(Path dbPath) {
    Properties props = new Properties();
    props.setProperty("singleplayer.rebalance.enabled", "true");
    return new Database(dbPath.toString(), SoloBalance.from(props));
  }

  private static Path resolveResourceRoot() {
    return Files.isDirectory(Path.of("resource-minimal"))
        ? Path.of("resource-minimal").toAbsolutePath().normalize()
        : Path.of("../resource-minimal").toAbsolutePath().normalize();
  }

  private static GameContext newGameContext(Path workDir, Database db) throws Exception {
    Path resourceRoot = resolveResourceRoot();
    Path cfgPath = workDir.resolve("test-config.properties");
    Files.writeString(cfgPath, "resource.root=" + resourceRoot.toString().replace("\\", "/") + "\n");
    String prevCfg = System.getProperty("jfzr.config");
    System.setProperty("jfzr.config", cfgPath.toString());
    try {
      Constructor<GameContext> ctor =
          GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
      ctor.setAccessible(true);
      return ctor.newInstance(ServerConfig.load(), db);
    } finally {
      if (prevCfg == null) {
        System.clearProperty("jfzr.config");
      } else {
        System.setProperty("jfzr.config", prevCfg);
      }
    }
  }

  private static Session makeDungeonSession(EmbeddedChannel channel) {
    Session session = new Session("promo-publish-test", channel, Stage.GAME);
    session.account("promo_tester");
    session.accountId(10L);
    session.characterId(CHAR_ID);
    session.playerSerial(32001);
    session.currentStage(STAGE_ID);
    session.dungeonRunId(UUID.randomUUID().toString());
    session.dungeonDifficulty(0);
    session.villageEntry(false);
    session.actorStatusValues(Map.of(STAT_KEY, 10.0, "MaxHp", 1000.0));
    session.combatPlayerHp(1000.0);
    return session;
  }

  private static SkillBlessingBook buildBlessingBook(Database db, Path root) throws Exception {
    var row = new SkillBlessingBook.Row(
        BLESSING_SKILL, "Skill.xml", "WARRIOR", "Act1", 1, 1, 10, CLASS_WARRIOR, "Hero", "Act1",
        0.02, 5.0, "BuffPromoTest", "Buff.xml", "icon.dds", "Test", "DeltaTest",
        STAT_KEY, STAT_DELTA);
    var entry = new SkillBlessingBook.Entry(row, Map.of(STAT_KEY, STAT_DELTA));
    Constructor<SkillBlessingBook> ctor = SkillBlessingBook.class.getDeclaredConstructor(
        Database.class, Path.class, Map.class);
    ctor.setAccessible(true);
    return ctor.newInstance(db, root.toAbsolutePath().normalize(), Map.of(BLESSING_SKILL, entry));
  }

  private static void pumpChannel(EmbeddedChannel channel, long waitMillis) throws Exception {
    long deadline = System.nanoTime() + waitMillis * 1_000_000L;
    while (System.nanoTime() < deadline) {
      channel.runPendingTasks();
      channel.runScheduledPendingTasks();
      Thread.sleep(10L);
    }
    channel.runPendingTasks();
    channel.runScheduledPendingTasks();
  }

  private static List<Integer> drainOutboundOpcodes(EmbeddedChannel channel) {
    List<Integer> opcodes = new ArrayList<>();
    Object msg;
    while ((msg = channel.readOutbound()) != null) {
      byte[] frame = toBytes(msg);
      if (frame != null && frame.length >= 6) {
        int opcode = (frame[4] & 0xFF) | ((frame[5] & 0xFF) << 8);
        opcodes.add(opcode);
      }
    }
    return opcodes;
  }

  private static byte[] toBytes(Object msg) {
    if (msg instanceof byte[] raw) {
      return raw;
    }
    if (msg instanceof ByteBuf buf) {
      try {
        byte[] raw = new byte[buf.readableBytes()];
        buf.getBytes(buf.readerIndex(), raw);
        return raw;
      } finally {
        buf.release();
      }
    }
    return null;
  }

  private static void seedFixtureDatabase(
      Path dbPath, int bagCapacity, boolean fillEquipBag, boolean fillAvatarBag) throws Exception {
    try (Database db = openSoloDatabase(dbPath)) {
      db.applySchema();
      StageCombatPowerMigration.apply(db, resolveResourceRoot().toString());
      try (Connection conn = db.open();
          Statement sql = conn.createStatement()) {
        createSchema(sql);
        insertStaticData(sql, bagCapacity);
        insertCharacterAndGear(conn, sql, bagCapacity, fillEquipBag, fillAvatarBag);
      }
    }
  }

  private static void createSchema(Statement sql) throws Exception {
    String ddl =
        """
        CREATE TABLE IF NOT EXISTS StageInfo(Id TEXT PRIMARY KEY,StageType TEXT,IsPractice TEXT,Practice_Enable TEXT);
        CREATE TABLE IF NOT EXISTS ClassInfo(row_id INTEGER PRIMARY KEY,Id TEXT NOT NULL,ClassType TEXT NOT NULL,ActionListId TEXT NOT NULL,IsCreateableClass TEXT NOT NULL,DefaultSkills TEXT,EquipCategories TEXT,BaseStatusId TEXT DEFAULT 'STR');
        CREATE TABLE IF NOT EXISTS Skill(row_id INTEGER PRIMARY KEY,Id TEXT NOT NULL,OwnerClassType TEXT,UsableClassTypeList TEXT,SkillType TEXT,SkillDetailInfo_SpToLearn TEXT,SkillDetailInfo_MinLevelToLearn INTEGER,SkillDetailInfo_LearnInterval INTEGER,SkillDetailInfo_MaxLevel INTEGER,SkillDetailInfo_AutoLearnSkillLevel INTEGER,SkillDetailInfo_LimitedLevel INTEGER,IsCatalapisSkill TEXT DEFAULT 'false',UseEventOptionInPvp TEXT DEFAULT 'true');
        CREATE TABLE IF NOT EXISTS skill_level_growth_rule(skill_id TEXT PRIMARY KEY,enabled INTEGER NOT NULL);
        CREATE TABLE IF NOT EXISTS SkillPointInfo(row_id INTEGER PRIMARY KEY,Id TEXT NOT NULL);
        CREATE TABLE IF NOT EXISTS SkillPointPerLevelInfo(row_id INTEGER PRIMARY KEY,_parent_table TEXT NOT NULL,_parent_row_id TEXT NOT NULL,LevelRange TEXT NOT NULL,GainSkillPoint INTEGER NOT NULL);
        CREATE TABLE IF NOT EXISTS gameplay_setting(key TEXT PRIMARY KEY,value TEXT,source TEXT);
        CREATE TABLE IF NOT EXISTS character_progression(character_id INTEGER PRIMARY KEY,skill_points INTEGER NOT NULL,updated_at TEXT);
        CREATE TABLE IF NOT EXISTS character_skill(character_id INTEGER NOT NULL,skill_id TEXT NOT NULL,level INTEGER NOT NULL,source TEXT,slot_order INTEGER,created_at TEXT,updated_at TEXT,PRIMARY KEY(character_id,skill_id));
        CREATE TABLE IF NOT EXISTS character_protocol_skill(oid INTEGER PRIMARY KEY,character_id INTEGER NOT NULL,skill_id TEXT NOT NULL,catalapis_consume_count INTEGER DEFAULT 0,bonus_point INTEGER DEFAULT 0,bonus_cooldown REAL DEFAULT 0,overclock_point INTEGER DEFAULT 0,UNIQUE(character_id,skill_id));
        CREATE TABLE IF NOT EXISTS character_skill_event(serial INTEGER PRIMARY KEY AUTOINCREMENT,character_id INTEGER NOT NULL,skill_id TEXT NOT NULL,event_id TEXT NOT NULL,UNIQUE(character_id,skill_id,event_id));
        CREATE TABLE IF NOT EXISTS EventOptionInfo(row_id INT,_parent_table TEXT,_parent_row_id TEXT,SkillLevelRange TEXT,EventOptionIds TEXT,Id TEXT);
        CREATE TABLE IF NOT EXISTS character_promotion_skill_backup(character_id INTEGER NOT NULL,quest_id TEXT NOT NULL,skill_id TEXT NOT NULL,level INTEGER NOT NULL,source TEXT,slot_order INTEGER);
        CREATE TABLE IF NOT EXISTS character_promotion_sp_backup(character_id INTEGER NOT NULL,quest_id TEXT NOT NULL,old_sp INTEGER NOT NULL,new_sp INTEGER NOT NULL);
        CREATE TABLE IF NOT EXISTS character_class_change(character_id INTEGER NOT NULL,quest_id TEXT NOT NULL,old_class TEXT NOT NULL,new_class TEXT NOT NULL);
        CREATE TABLE IF NOT EXISTS promotion_default_quick_slot(class_id TEXT NOT NULL,slot INTEGER NOT NULL,skill_id TEXT NOT NULL);
        CREATE TABLE IF NOT EXISTS character_item_quick_slot(character_id INTEGER NOT NULL,skill_tab INTEGER NOT NULL,slot INTEGER NOT NULL);
        CREATE TABLE IF NOT EXISTS character_quest(character_id INTEGER NOT NULL,quest_id TEXT NOT NULL,state TEXT NOT NULL);
        CREATE TABLE IF NOT EXISTS quest_rule_definition(quest_id TEXT PRIMARY KEY,category TEXT NOT NULL,level INTEGER NOT NULL,definition_xml TEXT NOT NULL);
        CREATE TABLE IF NOT EXISTS inventory_tab_map(tab_value INTEGER PRIMARY KEY,scope TEXT NOT NULL,code TEXT NOT NULL,name_cn TEXT NOT NULL,evidence TEXT);
        CREATE TABLE IF NOT EXISTS equipment_slot_map(slot TEXT PRIMARY KEY,equip_tab TEXT NOT NULL,slot_index INTEGER NOT NULL,tab_index INTEGER NOT NULL,inventory_tab TEXT NOT NULL,required_unlock TEXT,enabled INTEGER NOT NULL);
        CREATE TABLE IF NOT EXISTS InventoryExtendLevelInfo(src_file TEXT NOT NULL,ExpandLevel INTEGER NOT NULL,SlotSize INTEGER NOT NULL,CashInventoryNumber INTEGER NOT NULL);
        CREATE TABLE IF NOT EXISTS character_inventory_expansion(character_id INTEGER PRIMARY KEY,paid_expand_level INTEGER NOT NULL DEFAULT 0);
        CREATE TABLE IF NOT EXISTS ItemInfo(row_id INTEGER PRIMARY KEY,Id TEXT NOT NULL,ItemLevel INTEGER DEFAULT 15,src_file TEXT DEFAULT '',EquipInfo_EquipPart TEXT,EquipInfo_EquipCategory TEXT,EquipInfo_LimitLevel TEXT,StatusCondition_key TEXT,EquipInfo_PetInfoId TEXT,EquipInfo_EquipmentSetInfoId TEXT,EquipInfo_Status_key TEXT,EquipInfo_Status_value TEXT,EquipInfo_BaseStatusId TEXT DEFAULT '',EquipInfo_MaxDurability REAL DEFAULT 100.0,InventoryTab TEXT,Grade TEXT DEFAULT 'RARE',MaxStackCount INTEGER DEFAULT 1,SellPrice INTEGER DEFAULT 0);
        CREATE TABLE IF NOT EXISTS item_detail(equip_id INTEGER PRIMARY KEY,item_def_id TEXT NOT NULL,item_level INTEGER DEFAULT 15,grade TEXT DEFAULT 'RARE',attack_power REAL DEFAULT 0.0,src_file TEXT DEFAULT '');
        CREATE TABLE IF NOT EXISTS weapon_display_config(equip_id INTEGER PRIMARY KEY,panel_attack_power REAL DEFAULT 0.0);
        CREATE TABLE IF NOT EXISTS equipment_level_status(level INTEGER,status_key TEXT,factor REAL);
        CREATE TABLE IF NOT EXISTS item_status_by_level(level INTEGER PRIMARY KEY,attack_power REAL);
        CREATE TABLE IF NOT EXISTS equipment_instance_status(instance_id INTEGER,kind TEXT,status_key TEXT,value REAL,source TEXT);
        CREATE TABLE IF NOT EXISTS character_inventory(id INTEGER PRIMARY KEY,character_id INTEGER NOT NULL,tab INTEGER NOT NULL DEFAULT 0,slot_index INTEGER NOT NULL,slot_key INTEGER NOT NULL DEFAULT 0,item_row_id INTEGER NOT NULL,item_id TEXT NOT NULL,stack_count INTEGER NOT NULL DEFAULT 1,equipped INTEGER NOT NULL DEFAULT 0,grade TEXT DEFAULT 'RARE',durability REAL DEFAULT 100.0,item_serial INTEGER DEFAULT 1,item_serial_hi INTEGER DEFAULT 0,enhance_level INTEGER DEFAULT 0,option_choice TEXT,expire_time TEXT);
        CREATE TABLE IF NOT EXISTS character_equipment(character_id INTEGER NOT NULL,slot TEXT NOT NULL,equip_id INTEGER NOT NULL,instance_id INTEGER NOT NULL,source TEXT,updated_at TEXT,PRIMARY KEY(character_id,slot));
        CREATE TABLE IF NOT EXISTS p3_worn(character_id INTEGER NOT NULL,tab INTEGER NOT NULL,slot INTEGER NOT NULL,instance INTEGER NOT NULL UNIQUE,visible INTEGER NOT NULL DEFAULT 1,PRIMARY KEY(character_id,tab,slot));
        CREATE TABLE IF NOT EXISTS p4_selected_title(character_id INTEGER NOT NULL,slot INTEGER NOT NULL,oid INTEGER NOT NULL DEFAULT 0,PRIMARY KEY(character_id,slot));
        CREATE TABLE IF NOT EXISTS character_quest_title(oid INTEGER PRIMARY KEY,character_id INTEGER NOT NULL,title_id TEXT NOT NULL);
        CREATE TABLE IF NOT EXISTS quest_title_definition(title_id TEXT PRIMARY KEY,definition_xml TEXT NOT NULL);
        CREATE TABLE IF NOT EXISTS character_quest_permanent_stat(character_id INTEGER NOT NULL,status_key TEXT NOT NULL,value INTEGER NOT NULL,PRIMARY KEY(character_id,status_key));
        CREATE TABLE IF NOT EXISTS role_protocol_status_type(status_key TEXT PRIMARY KEY,status_type TEXT);
        CREATE TABLE IF NOT EXISTS role_protocol_actor_status_default(status_key TEXT PRIMARY KEY,status_type TEXT,value TEXT);
        CREATE TABLE IF NOT EXISTS class_actor_status_default(class_id TEXT,status_key TEXT,status_type TEXT,value TEXT);
        CREATE TABLE IF NOT EXISTS DefaultStatusData(row_id INTEGER PRIMARY KEY,Key TEXT,StatusType TEXT,Range TEXT);
        """;
    for (String stmt : ddl.split(";")) {
      if (!stmt.isBlank()) {
        sql.execute(stmt);
      }
    }
  }

  private static void insertStaticData(Statement sql, int bagCapacity) throws Exception {
    sql.execute("INSERT OR IGNORE INTO account(id,login,password_hash) VALUES(10,'promo_tester','hash')");
    sql.execute("INSERT OR IGNORE INTO StageInfo VALUES('" + STAGE_ID + "','STAGE','false','false')");
    sql.execute("INSERT OR REPLACE INTO gameplay_setting VALUES('promotion.skill_tab_index','0','test')");
    sql.execute("INSERT OR REPLACE INTO role_protocol_status_type VALUES('MaxHp','Int64'),('AttackPower','Float')");
    sql.execute("INSERT OR REPLACE INTO role_protocol_actor_status_default VALUES('MaxHp','Int64','1000'),('AttackPower','Float','100.0')");
    sql.execute("INSERT OR REPLACE INTO DefaultStatusData VALUES(1,'MaxHp','Int64',''),(2,'AttackPower','Float','')");
    sql.execute("INSERT OR REPLACE INTO ClassInfo(row_id,Id,ClassType,ActionListId,IsCreateableClass,DefaultSkills,EquipCategories) VALUES(1,'WARRIOR','1','WARRIOR_BASE','true','Skill_W1','BASE_SWORD|COMMON_RING|WARRIOR_AVATAR')");
    sql.execute("INSERT OR REPLACE INTO ClassInfo(row_id,Id,ClassType,ActionListId,IsCreateableClass,DefaultSkills,EquipCategories) VALUES(2,'BERSERKER','4','WARRIOR_BASE','false','Skill_B1','GREAT_SWORD|COMMON_RING|BERSERKER_AVATAR')");
    sql.execute("INSERT OR REPLACE INTO Skill(row_id,Id,OwnerClassType,SkillType,SkillDetailInfo_SpToLearn) VALUES(1,'Skill_W1','WARRIOR','ACTIVE','1')");
    sql.execute("INSERT OR REPLACE INTO Skill(row_id,Id,OwnerClassType,SkillType,SkillDetailInfo_SpToLearn) VALUES(2,'Skill_B1','BERSERKER','ACTIVE','1')");
    sql.execute("INSERT OR REPLACE INTO SkillPointInfo VALUES(1,'WARRIOR'),(2,'BERSERKER')");
    sql.execute("INSERT OR REPLACE INTO SkillPointPerLevelInfo VALUES(1,'SkillPointInfo','1','(2, 60)',2),(2,'SkillPointInfo','2','(2, 60)',3)");
    sql.execute("INSERT OR REPLACE INTO quest_rule_definition VALUES('" + PROMO_QUEST + "','CLASS',15,'" + PROMO_RULE_XML.replace("'", "''") + "')");
    sql.execute("INSERT OR REPLACE INTO inventory_tab_map VALUES(0,'ROLE','EQUIPMENT_TAB','装备','test'),(4,'AVATAR','AVATAR_TAB','时装','test'),(7,'PET','PET_TAB','宠物','test')");
    sql.execute("INSERT OR REPLACE INTO equipment_slot_map VALUES('MAIN_WEAPON','BASIC',0,0,'EQUIPMENT_TAB','',1),('RING_1','BASIC',6,0,'EQUIPMENT_TAB','',1)");
    sql.execute("INSERT OR REPLACE INTO InventoryExtendLevelInfo VALUES('GeneralInfo_CN.xml',1," + bagCapacity + ",0)");
    sql.execute("INSERT OR REPLACE INTO ItemInfo(row_id,Id,EquipInfo_EquipPart,EquipInfo_EquipCategory,EquipInfo_LimitLevel,EquipInfo_Status_key,EquipInfo_Status_value,InventoryTab) VALUES(101,'ITEM_BASE_SWORD','MAIN_WEAPON','BASE_SWORD','(1, 60)','AttackPower','120.0','EQUIPMENT_TAB')");
    sql.execute("INSERT OR REPLACE INTO ItemInfo(row_id,Id,EquipInfo_EquipPart,EquipInfo_EquipCategory,EquipInfo_LimitLevel,EquipInfo_Status_key,EquipInfo_Status_value,InventoryTab) VALUES(102,'ITEM_COMMON_RING','RING_1','COMMON_RING','(1, 60)','AttackPower','35.0','EQUIPMENT_TAB')");
    sql.execute("INSERT OR REPLACE INTO ItemInfo(row_id,Id,EquipInfo_EquipPart,EquipInfo_EquipCategory,EquipInfo_LimitLevel,EquipInfo_Status_key,EquipInfo_Status_value,InventoryTab) VALUES(103,'ITEM_WARRIOR_AVATAR','HEAD','WARRIOR_AVATAR','(1, 60)','AttackPower','500.0','AVATAR_TAB')");
    sql.execute("INSERT OR REPLACE INTO ItemInfo(row_id,Id,EquipInfo_EquipPart,EquipInfo_EquipCategory,EquipInfo_LimitLevel,InventoryTab) VALUES(104,'ITEM_FILLER','MAIN_WEAPON','BASE_SWORD','(1, 60)','EQUIPMENT_TAB')");
    sql.execute("INSERT OR REPLACE INTO item_detail VALUES(101,'ITEM_BASE_SWORD',15,'RARE',120.0,''),(102,'ITEM_COMMON_RING',15,'RARE',35.0,'')");
  }

  private static void insertCharacterAndGear(
      Connection conn, Statement sql, int bagCapacity, boolean fillEquipBag, boolean fillAvatarBag)
      throws Exception {
    sql.execute("INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,updated_at) VALUES(" + CHAR_ID + ",10,0,'PromoHero'," + CLASS_WARRIOR + ",15,CURRENT_TIMESTAMP)");
    sql.execute("INSERT INTO character_progression(character_id,skill_points,updated_at) VALUES(" + CHAR_ID + ",30,CURRENT_TIMESTAMP)");
    sql.execute("INSERT INTO character_skill VALUES(" + CHAR_ID + ",'Skill_W1',1,'init',1,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)");
    sql.execute("INSERT INTO character_inventory(id,character_id,tab,slot_index,slot_key,item_row_id,item_id,stack_count,equipped,item_serial) VALUES(" + WEAPON_INST + "," + CHAR_ID + ",0,-1,0,101,'ITEM_BASE_SWORD',1,1,10001)");
    sql.execute("INSERT INTO character_equipment VALUES(" + CHAR_ID + ",'MAIN_WEAPON',101," + WEAPON_INST + ",'init',CURRENT_TIMESTAMP)");
    sql.execute("INSERT INTO character_inventory(id,character_id,tab,slot_index,slot_key,item_row_id,item_id,stack_count,equipped,item_serial) VALUES(" + RING_INST + "," + CHAR_ID + ",0,-1,0,102,'ITEM_COMMON_RING',1,1,10002)");
    sql.execute("INSERT INTO character_equipment VALUES(" + CHAR_ID + ",'RING_1',102," + RING_INST + ",'init',CURRENT_TIMESTAMP)");
    sql.execute("INSERT INTO character_inventory(id,character_id,tab,slot_index,slot_key,item_row_id,item_id,stack_count,equipped,item_serial) VALUES(" + AVATAR_INST + "," + CHAR_ID + ",4,-1,0,103,'ITEM_WARRIOR_AVATAR',1,1,20001)");
    sql.execute("INSERT INTO p3_worn VALUES(" + CHAR_ID + ",1,1," + AVATAR_INST + ",1)");
    if (fillEquipBag) {
      for (int slot = 0; slot < bagCapacity; slot++) {
        long id = 8000L + slot;
        sql.execute("INSERT INTO character_inventory(id,character_id,tab,slot_index,slot_key,item_row_id,item_id,stack_count,equipped,item_serial) VALUES(" + id + "," + CHAR_ID + ",0," + slot + "," + SlotKey.of(slot) + ",104,'ITEM_FILLER',1,0," + id + ")");
      }
    }
    if (fillAvatarBag) {
      int avatarCap = InventoryCapacityDao.capacity(conn, CHAR_ID, 4);
      for (int slot = 0; slot < avatarCap; slot++) {
        long id = 9000L + slot;
        sql.execute("INSERT INTO character_inventory(id,character_id,tab,slot_index,slot_key,item_row_id,item_id,stack_count,equipped,item_serial) VALUES(" + id + "," + CHAR_ID + ",4," + slot + "," + SlotKey.of(slot) + ",103,'ITEM_WARRIOR_AVATAR',1,0," + id + ")");
      }
    }
  }

  private static int queryInt(Connection conn, String query) throws Exception {
    try (Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery(query)) {
      require(rs.next(), "查询结果为空: " + query);
      return rs.getInt(1);
    }
  }

  private static void assertInt(int expected, int actual, String message) {
    if (expected != actual) {
      throw new AssertionError(message + " (expected=" + expected + ", actual=" + actual + ")");
    }
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }

  private static void deleteRecursively(Path dir) throws Exception {
    if (!Files.exists(dir)) {
      return;
    }
    try (var stream = Files.walk(dir)) {
      stream.sorted(Comparator.reverseOrder()).forEach(path -> {
        try {
          Files.deleteIfExists(path);
        } catch (Exception ignored) {
          // 临时测试目录清理失败不影响断言
        }
      });
    }
  }
}
