/* 【模块职责】32 线程转职与穿戴并发实弹压测及 L089 防御胶囊契约验证套件。
 * 【上游入口与下游输出】独立运行于临时隔离 SQLite 库，直接调用 CharacterPromotionDao、EquipmentActionDao、Phase3Gear 与 L089_PromotionEquipmentGuard。
 * 【线程模型与不变量】32 线程通过 CyclicBarrier 同时起跑，每组用例使用独立临时目录并在 finally 清理，不触碰真实存档。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改后使用 javac --release 21 编译并直接运行本类及嵌套 ClassChangeSkillResetRaceTest 入口。
 */

package org.jfzr.redteam.race;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.data.Database;
import org.jfzr.data.dao.CharacterPromotionDao;
import org.jfzr.data.dao.EquipmentActionDao;
import org.jfzr.data.dao.InventoryCapacityDao;
import org.jfzr.data.dao.QuestRulesDao;
import org.jfzr.feature.Phase3Gear;
import org.jfzr.feature.WriteTxn;
import org.jfzr.protocol.EquipmentActionCodec;
import org.jfzr.redteam.guards.L089_PromotionEquipmentGuard;
import org.jfzr.util.SlotKey;

public final class L089_ClassChangeSkillResetRaceTest_PR1228 {
  private static final long CHAR_ID = 1001L;
  private static final int CLASS_WARRIOR = 1;
  private static final int CLASS_BERSERKER = 4;
  private static final long WEAPON_INSTANCE_ID = 5001L;
  private static final long ALT_WEAPON_INSTANCE_ID = 5002L;
  private static final long AVATAR_INSTANCE_ID = 6001L;
  private static final String PROMO_QUEST_ID = "Q_PROMO_BERSERKER";
  private static final int PROMO_THREADS = 16;
  private static final int EQUIP_THREADS = 16;

  private static final String PROMO_RULE_XML =
      """
      <item>
        <AcceptCondition>
          <Classes><item value="WARRIOR"/></Classes>
        </AcceptCondition>
        <CompleteReward>
          <ChangeClass value="BERSERKER"/>
        </CompleteReward>
      </item>
      """;

  private L089_ClassChangeSkillResetRaceTest_PR1228() {}

  public static final class ClassChangeSkillResetRaceTest {
    private ClassChangeSkillResetRaceTest() {}

    public static void main(String[] args) throws Exception {
      L089_ClassChangeSkillResetRaceTest_PR1228.main(args);
    }
  }

  private record RaceMetrics(
      int promoOk,
      int promoFail,
      int finalClass,
      int residualBasicEquip,
      int residualP3Worn,
      Map<String, Double> rawAvatarBonus,
      Map<String, Double> filteredAvatarBonus) {}

  public static void main(String[] args) throws Exception {
    runBaselineDefectReproduction();
    runGuardedConcurrentRace();
    runFullBagRollbackBoundary();
    System.out.println("[L089] ALL_SCENARIOS_PASSED");
  }

  private static void runBaselineDefectReproduction() throws Exception {
    Path workDir = Files.createTempDirectory("l089-baseline-");
    try {
      Path dbPath = workDir.resolve("baseline.db");
      seedFixtureDatabase(dbPath, 8, false, false);
      RaceMetrics metrics = execute32ThreadRace(dbPath, false);
      System.out.printf(
          "[L089][BASELINE] promoOk=%d promoFail=%d finalClass=%d residualBasicEquip=%d"
              + " residualP3Worn=%d leakedAvatarBonus=%s filteredBonus=%s%n",
          metrics.promoOk(),
          metrics.promoFail(),
          metrics.finalClass(),
          metrics.residualBasicEquip(),
          metrics.residualP3Worn(),
          metrics.rawAvatarBonus(),
          metrics.filteredAvatarBonus());
      assertEqual(1, metrics.promoOk(), "基线用例应恰好成功转职 1 次");
      assertEqual(PROMO_THREADS - 1, metrics.promoFail(), "基线用例其余 15 个并发转职线程应失败");
      assertEqual(CLASS_BERSERKER, metrics.finalClass(), "基线用例最终职业应为 BERSERKER(4)");
      assertEqual(1, metrics.residualBasicEquip(), "基线未接线时应稳定复现 residualBasicEquip=1");
      assertEqual(1, metrics.residualP3Worn(), "基线未接线时应稳定复现 residualP3Worn=1");
      assertDoubleEqual(
          500.0,
          metrics.rawAvatarBonus().getOrDefault("AttackPower", 0.0),
          "基线未接线时应复现前职业时装 AttackPower=500.0 泄漏");
      assertDoubleEqual(
          0.0,
          metrics.filteredAvatarBonus().getOrDefault("AttackPower", 0.0),
          "即使库中存在残留时装，读侧过滤 filterCompatibleWorn 后 AttackPower 应归零");
    } finally {
      deleteRecursively(workDir);
    }
  }

  private static void runGuardedConcurrentRace() throws Exception {
    Path workDir = Files.createTempDirectory("l089-guarded-");
    try {
      Path dbPath = workDir.resolve("guarded.db");
      seedFixtureDatabase(dbPath, 8, false, false);
      RaceMetrics metrics = execute32ThreadRace(dbPath, true);
      System.out.printf(
          "[L089][GUARDED] promoOk=%d promoFail=%d finalClass=%d residualBasicEquip=%d"
              + " residualP3Worn=%d rawAvatarBonus=%s filteredBonus=%s%n",
          metrics.promoOk(),
          metrics.promoFail(),
          metrics.finalClass(),
          metrics.residualBasicEquip(),
          metrics.residualP3Worn(),
          metrics.rawAvatarBonus(),
          metrics.filteredAvatarBonus());
      assertEqual(1, metrics.promoOk(), "防御胶囊并发用例应恰好成功转职 1 次");
      assertEqual(PROMO_THREADS - 1, metrics.promoFail(), "防御胶囊并发用例其余 15 线程应失败");
      assertEqual(CLASS_BERSERKER, metrics.finalClass(), "防御胶囊并发用例最终职业应为 BERSERKER(4)");
      assertEqual(0, metrics.residualBasicEquip(), "防御胶囊生效后 residualBasicEquip 必须为 0");
      assertEqual(0, metrics.residualP3Worn(), "防御胶囊生效后 residualP3Worn 必须为 0");
      assertDoubleEqual(
          0.0,
          metrics.rawAvatarBonus().getOrDefault("AttackPower", 0.0),
          "防御胶囊卸载后 Phase3Gear.bonuses 攻击力泄漏必须为 0.0");
      assertDoubleEqual(
          0.0,
          metrics.filteredAvatarBonus().getOrDefault("AttackPower", 0.0),
          "读侧过滤后 AttackPower 必须为 0.0");
      verifyReturnedInventoryIntegrity(dbPath);
    } finally {
      deleteRecursively(workDir);
    }
  }

  private static void runFullBagRollbackBoundary() throws Exception {
    verifyFullBagRollback("EQUIPMENT_TAB", true, false);
    verifyFullBagRollback("AVATAR_TAB", false, true);
  }

  private static void verifyFullBagRollback(String label, boolean fillEquipBag, boolean fillAvatarBag)
      throws Exception {
    Path workDir = Files.createTempDirectory("l089-fullbag-");
    try {
      Path dbPath = workDir.resolve("fullbag.db");
      seedFixtureDatabase(dbPath, 2, fillEquipBag, fillAvatarBag);
      boolean threw = false;
      try (Database db = new Database(dbPath.toString());
          Connection conn = db.open();
          WriteTxn tx = WriteTxn.withFiveSecondWait(conn)) {
        QuestRulesDao.Rule rule = QuestRulesDao.find(conn, PROMO_QUEST_ID);
        CharacterPromotionDao.Change change = CharacterPromotionDao.grant(conn, CHAR_ID, rule);
        L089_PromotionEquipmentGuard.unequipIncompatibleGear(conn, CHAR_ID, change.newType());
        tx.commit();
      } catch (IllegalStateException expected) {
        threw = expected.getMessage() != null && expected.getMessage().contains("Insufficient");
      }
      assertTrue(threw, "背包满载(" + label + ")时必须抛出容量不足异常并阻断转职");
      verifyRollbackIntact(dbPath, label);
      System.out.printf("[L089][FULL_BAG_%s] rollback verified with zero item loss%n", label);
    } finally {
      deleteRecursively(workDir);
    }
  }

  private static RaceMetrics execute32ThreadRace(Path dbPath, boolean withGuard) throws Exception {
    int totalThreads = PROMO_THREADS + EQUIP_THREADS;
    CyclicBarrier barrier = new CyclicBarrier(totalThreads);
    AtomicInteger promoOk = new AtomicInteger();
    AtomicInteger promoFail = new AtomicInteger();
    ExecutorService pool = Executors.newFixedThreadPool(totalThreads);
    try (Database db = new Database(dbPath.toString())) {
      List<Future<?>> futures = new ArrayList<>(totalThreads);
      for (int i = 0; i < PROMO_THREADS; i++) {
        futures.add(pool.submit(() -> runPromoWorker(db, barrier, withGuard, promoOk, promoFail)));
      }
      for (int i = 0; i < EQUIP_THREADS; i++) {
        futures.add(pool.submit(() -> runEquipWorker(db, barrier)));
      }
      for (Future<?> future : futures) {
        future.get();
      }
      return collectMetrics(db, promoOk.get(), promoFail.get());
    } finally {
      pool.shutdownNow();
    }
  }

  private static void runPromoWorker(
      Database db,
      CyclicBarrier barrier,
      boolean withGuard,
      AtomicInteger promoOk,
      AtomicInteger promoFail) {
    try {
      barrier.await();
      try (Connection conn = db.open();
          WriteTxn tx = WriteTxn.withFiveSecondWait(conn)) {
        QuestRulesDao.Rule rule = QuestRulesDao.find(conn, PROMO_QUEST_ID);
        CharacterPromotionDao.Change change = CharacterPromotionDao.grant(conn, CHAR_ID, rule);
        if (withGuard && change != null) {
          L089_PromotionEquipmentGuard.unequipIncompatibleGear(conn, CHAR_ID, change.newType());
        }
        tx.commit();
        promoOk.incrementAndGet();
      }
    } catch (Exception expected) {
      promoFail.incrementAndGet();
    }
  }

  private static void runEquipWorker(Database db, CyclicBarrier barrier) {
    try {
      barrier.await();
      EquipmentActionDao dao = new EquipmentActionDao(db);
      EquipmentActionCodec.Request swapWeapon =
          new EquipmentActionCodec.Request("BASIC", 0, "EQUIPMENT_TAB", 0);
      dao.change(CHAR_ID, swapWeapon, true);
    } catch (Exception ignoredAfterPromotion) {
      // 转职完成后前职业武器穿戴会被 EquipmentActionDao 正常拒绝
    }
  }

  private static RaceMetrics collectMetrics(Database db, int promoOk, int promoFail)
      throws Exception {
    try (Connection conn = db.open()) {
      int finalClass = queryInt(conn, "SELECT class_id FROM game_character WHERE id=" + CHAR_ID);
      int residualBasic =
          queryInt(conn, "SELECT count(*) FROM character_equipment WHERE character_id=" + CHAR_ID);
      int residualP3 =
          queryInt(conn, "SELECT count(*) FROM p3_worn WHERE character_id=" + CHAR_ID);
      List<Phase3Gear.Worn> rawWorn = Phase3Gear.worn(db, CHAR_ID);
      Map<String, Double> rawBonus = Phase3Gear.bonuses(conn, rawWorn);
      List<Phase3Gear.Worn> filteredWorn =
          L089_PromotionEquipmentGuard.filterCompatibleWorn(conn, CHAR_ID, rawWorn);
      Map<String, Double> filteredBonus = Phase3Gear.bonuses(conn, filteredWorn);
      return new RaceMetrics(
          promoOk, promoFail, finalClass, residualBasic, residualP3, rawBonus, filteredBonus);
    }
  }

  private static void verifyReturnedInventoryIntegrity(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString());
        Connection conn = db.open()) {
      assertInventoryRowReturned(conn, WEAPON_INSTANCE_ID, 0);
      assertInventoryRowReturned(conn, ALT_WEAPON_INSTANCE_ID, 0);
      assertInventoryRowReturned(conn, AVATAR_INSTANCE_ID, 4);
      assertNoDuplicateBagSlots(conn, 0);
      assertNoDuplicateBagSlots(conn, 4);
    }
  }

  private static void assertInventoryRowReturned(Connection conn, long instanceId, int expectedTab)
      throws Exception {
    String sql =
        "SELECT equipped,tab,slot_index,slot_key FROM character_inventory"
            + " WHERE id=? AND character_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, instanceId);
      ps.setLong(2, CHAR_ID);
      try (ResultSet rs = ps.executeQuery()) {
        assertTrue(rs.next(), "实例 " + instanceId + " 不应丢失");
        assertEqual(0, rs.getInt(1), "实例 " + instanceId + " 卸载后 equipped 必须为 0");
        assertEqual(expectedTab, rs.getInt(2), "实例 " + instanceId + " 应回退到目标背包页");
        int slotIndex = rs.getInt(3);
        assertTrue(slotIndex >= 0, "实例 " + instanceId + " 槽位索引必须合法非负");
        assertEqual(SlotKey.of(slotIndex), rs.getInt(4), "实例 " + instanceId + " slot_key 必须匹配");
      }
    }
  }

  private static void assertNoDuplicateBagSlots(Connection conn, int tab) throws Exception {
    String sql =
        "SELECT slot_index FROM character_inventory"
            + " WHERE character_id=? AND tab=? AND equipped=0";
    Set<Integer> seen = new HashSet<>();
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, CHAR_ID);
      ps.setInt(2, tab);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          assertTrue(seen.add(rs.getInt(1)), "背包页 " + tab + " 出现重复槽位索引");
        }
      }
    }
  }

  private static void verifyRollbackIntact(Path dbPath, String label) throws Exception {
    try (Database db = new Database(dbPath.toString());
        Connection conn = db.open()) {
      assertEqual(
          CLASS_WARRIOR,
          queryInt(conn, "SELECT class_id FROM game_character WHERE id=" + CHAR_ID),
          label + " 回滚后职业必须保持 WARRIOR(1)");
      assertEqual(
          1,
          queryInt(conn, "SELECT count(*) FROM character_equipment WHERE character_id=" + CHAR_ID),
          label + " 回滚后普通装备行不能丢失");
      assertEqual(
          1,
          queryInt(conn, "SELECT count(*) FROM p3_worn WHERE character_id=" + CHAR_ID),
          label + " 回滚后 P3 时装行不能丢失");
      assertEqual(
          1,
          queryInt(conn, "SELECT equipped FROM character_inventory WHERE id=" + WEAPON_INSTANCE_ID),
          label + " 回滚后武器实例应保持 equipped=1");
      assertEqual(
          1,
          queryInt(conn, "SELECT equipped FROM character_inventory WHERE id=" + AVATAR_INSTANCE_ID),
          label + " 回滚后时装实例应保持 equipped=1");
    }
  }

  private static void seedFixtureDatabase(
      Path dbPath, int bagCapacity, boolean fillEquipBag, boolean fillAvatarBag) throws Exception {
    try (Database db = new Database(dbPath.toString());
        Connection conn = db.open();
        Statement sql = conn.createStatement()) {
      createSchema(sql);
      insertStaticData(sql, bagCapacity);
      insertCharacterAndGear(conn, sql, bagCapacity, fillEquipBag, fillAvatarBag);
    }
  }

  private static void createSchema(Statement sql) throws Exception {
    String ddl =
        """
        CREATE TABLE game_character(id INTEGER PRIMARY KEY,class_id INTEGER NOT NULL,level INTEGER NOT NULL,exp INTEGER NOT NULL DEFAULT 0,updated_at TEXT);
        CREATE TABLE ClassInfo(row_id INTEGER PRIMARY KEY,Id TEXT NOT NULL,ClassType TEXT NOT NULL,ActionListId TEXT NOT NULL,IsCreateableClass TEXT NOT NULL,DefaultSkills TEXT,EquipCategories TEXT);
        CREATE TABLE Skill(Id TEXT PRIMARY KEY,OwnerClassType TEXT,UsableClassTypeList TEXT,SkillType TEXT,SkillDetailInfo_SpToLearn TEXT,SkillDetailInfo_MinLevelToLearn INTEGER,SkillDetailInfo_LearnInterval INTEGER,SkillDetailInfo_MaxLevel INTEGER,SkillDetailInfo_AutoLearnSkillLevel INTEGER,SkillDetailInfo_LimitedLevel INTEGER);
        CREATE TABLE skill_level_growth_rule(skill_id TEXT PRIMARY KEY,enabled INTEGER NOT NULL);
        CREATE TABLE SkillPointInfo(row_id INTEGER PRIMARY KEY,Id TEXT NOT NULL);
        CREATE TABLE SkillPointPerLevelInfo(row_id INTEGER PRIMARY KEY,_parent_table TEXT NOT NULL,_parent_row_id TEXT NOT NULL,LevelRange TEXT NOT NULL,GainSkillPoint INTEGER NOT NULL);
        CREATE TABLE character_progression(character_id INTEGER PRIMARY KEY,skill_points INTEGER NOT NULL,updated_at TEXT);
        CREATE TABLE character_skill(character_id INTEGER NOT NULL,skill_id TEXT NOT NULL,level INTEGER NOT NULL,source TEXT,slot_order INTEGER,created_at TEXT,updated_at TEXT,PRIMARY KEY(character_id,skill_id));
        CREATE TABLE character_promotion_skill_backup(character_id INTEGER NOT NULL,quest_id TEXT NOT NULL,skill_id TEXT NOT NULL,level INTEGER NOT NULL,source TEXT,slot_order INTEGER);
        CREATE TABLE character_promotion_sp_backup(character_id INTEGER NOT NULL,quest_id TEXT NOT NULL,old_sp INTEGER NOT NULL,new_sp INTEGER NOT NULL);
        CREATE TABLE character_class_change(character_id INTEGER NOT NULL,quest_id TEXT NOT NULL,old_class TEXT NOT NULL,new_class TEXT NOT NULL);
        CREATE TABLE promotion_default_quick_slot(class_id TEXT NOT NULL,slot INTEGER NOT NULL,skill_id TEXT NOT NULL);
        CREATE TABLE character_item_quick_slot(character_id INTEGER NOT NULL,skill_tab INTEGER NOT NULL,slot INTEGER NOT NULL);
        CREATE TABLE character_quest(character_id INTEGER NOT NULL,quest_id TEXT NOT NULL,state TEXT NOT NULL);
        CREATE TABLE quest_rule_definition(quest_id TEXT PRIMARY KEY,category TEXT NOT NULL,level INTEGER NOT NULL,definition_xml TEXT NOT NULL);
        CREATE TABLE inventory_tab_map(tab_value INTEGER PRIMARY KEY,scope TEXT NOT NULL,code TEXT NOT NULL,name_cn TEXT NOT NULL,evidence TEXT);
        CREATE TABLE equipment_slot_map(slot TEXT PRIMARY KEY,equip_tab TEXT NOT NULL,slot_index INTEGER NOT NULL,tab_index INTEGER NOT NULL,inventory_tab TEXT NOT NULL,required_unlock TEXT,enabled INTEGER NOT NULL);
        CREATE TABLE InventoryExtendLevelInfo(src_file TEXT NOT NULL,ExpandLevel INTEGER NOT NULL,SlotSize INTEGER NOT NULL,CashInventoryNumber INTEGER NOT NULL);
        CREATE TABLE character_inventory_expansion(character_id INTEGER PRIMARY KEY,paid_expand_level INTEGER NOT NULL DEFAULT 0);
        CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY,Id TEXT NOT NULL,EquipInfo_EquipPart TEXT,EquipInfo_EquipCategory TEXT,EquipInfo_LimitLevel TEXT,StatusCondition_key TEXT,EquipInfo_PetInfoId TEXT,EquipInfo_EquipmentSetInfoId TEXT,EquipInfo_Status_key TEXT,EquipInfo_Status_value TEXT,InventoryTab TEXT);
        CREATE TABLE character_inventory(id INTEGER PRIMARY KEY,character_id INTEGER NOT NULL,tab INTEGER NOT NULL DEFAULT 0,slot_index INTEGER NOT NULL,slot_key INTEGER NOT NULL DEFAULT 0,item_row_id INTEGER NOT NULL,item_id TEXT NOT NULL,stack_count INTEGER NOT NULL DEFAULT 1,equipped INTEGER NOT NULL DEFAULT 0,grade TEXT DEFAULT 'RARE',durability REAL DEFAULT 100.0,item_serial INTEGER DEFAULT 1,item_serial_hi INTEGER DEFAULT 0,enhance_level INTEGER DEFAULT 0,option_choice TEXT,expire_time TEXT);
        CREATE TABLE character_equipment(character_id INTEGER NOT NULL,slot TEXT NOT NULL,equip_id INTEGER NOT NULL,instance_id INTEGER NOT NULL,source TEXT,updated_at TEXT,PRIMARY KEY(character_id,slot));
        CREATE TABLE p3_worn(character_id INTEGER NOT NULL,tab INTEGER NOT NULL,slot INTEGER NOT NULL,instance INTEGER NOT NULL UNIQUE,visible INTEGER NOT NULL DEFAULT 1,PRIMARY KEY(character_id,tab,slot));
        CREATE TABLE p4_avatar_visibility(character_id INTEGER NOT NULL,tab INTEGER NOT NULL,slot INTEGER NOT NULL,visible INTEGER NOT NULL,PRIMARY KEY(character_id,tab,slot));
        CREATE TABLE EquipmentSetInfo(row_id INTEGER PRIMARY KEY,Id TEXT,src_file TEXT,EquipParts TEXT);
        CREATE TABLE EquipEffectInfo(row_id INTEGER PRIMARY KEY,_parent_table TEXT,_parent_row_id TEXT,MinEquipedCount INTEGER);
        CREATE TABLE IncreaseStatus(row_id INTEGER PRIMARY KEY,_parent_table TEXT,_parent_row_id TEXT,Id TEXT,IncreaseType TEXT,Value REAL);
        """;
    for (String stmt : ddl.split(";")) {
      if (!stmt.isBlank()) {
        sql.execute(stmt);
      }
    }
  }

  private static void insertStaticData(Statement sql, int bagCapacity) throws Exception {
    sql.execute(
        "INSERT INTO ClassInfo VALUES(1,'WARRIOR','1','WARRIOR_BASE','true','Skill_W1','WARRIOR_SWORD|WARRIOR_AVATAR')");
    sql.execute(
        "INSERT INTO ClassInfo VALUES(2,'BERSERKER','4','WARRIOR_BASE','false','Skill_B1','BERSERKER_GREATSWORD|BERSERKER_AVATAR')");
    sql.execute("INSERT INTO Skill(Id,SkillType,SkillDetailInfo_SpToLearn) VALUES('Skill_W1','ACTIVE','1')");
    sql.execute("INSERT INTO Skill(Id,SkillType,SkillDetailInfo_SpToLearn) VALUES('Skill_B1','ACTIVE','1')");
    sql.execute("INSERT INTO SkillPointInfo VALUES(1,'WARRIOR'),(2,'BERSERKER')");
    sql.execute("INSERT INTO SkillPointPerLevelInfo VALUES(1,'SkillPointInfo','1','(2, 60)',2)");
    sql.execute("INSERT INTO SkillPointPerLevelInfo VALUES(2,'SkillPointInfo','2','(2, 60)',3)");
    sql.execute(
        "INSERT INTO quest_rule_definition VALUES('"
            + PROMO_QUEST_ID + "','CLASS',15,'" + PROMO_RULE_XML.replace("'", "''") + "')");
    sql.execute("INSERT INTO inventory_tab_map VALUES(0,'ROLE','EQUIPMENT_TAB','装备','test')");
    sql.execute("INSERT INTO inventory_tab_map VALUES(4,'AVATAR','AVATAR_TAB','时装','test')");
    sql.execute("INSERT INTO inventory_tab_map VALUES(7,'PET','PET_TAB','宠物','test')");
    sql.execute(
        "INSERT INTO equipment_slot_map VALUES('MAIN_WEAPON','BASIC',0,0,'EQUIPMENT_TAB','',1)");
    sql.execute(
        "INSERT INTO InventoryExtendLevelInfo VALUES('GeneralInfo_CN.xml',1," + bagCapacity + ",0)");
    sql.execute(
        "INSERT INTO ItemInfo VALUES(101,'ITEM_WARRIOR_SWORD','MAIN_WEAPON','WARRIOR_SWORD','(1, 60)','','','','AttackPower','120.0','EQUIPMENT_TAB')");
    sql.execute(
        "INSERT INTO ItemInfo VALUES(102,'ITEM_WARRIOR_AVATAR','HEAD','WARRIOR_AVATAR','(1, 60)','','','','AttackPower','500.0','AVATAR_TAB')");
    sql.execute(
        "INSERT INTO ItemInfo VALUES(103,'ITEM_FILLER','MAIN_WEAPON','WARRIOR_SWORD','(1, 60)','','','','','','EQUIPMENT_TAB')");
  }

  private static void insertCharacterAndGear(
      Connection conn, Statement sql, int bagCapacity, boolean fillEquipBag, boolean fillAvatarBag)
      throws Exception {
    sql.execute("INSERT INTO game_character VALUES(" + CHAR_ID + "," + CLASS_WARRIOR + ",15,0,CURRENT_TIMESTAMP)");
    sql.execute("INSERT INTO character_progression VALUES(" + CHAR_ID + ",30,CURRENT_TIMESTAMP)");
    sql.execute(
        "INSERT INTO character_skill VALUES(" + CHAR_ID + ",'Skill_W1',1,'init',1,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)");
    sql.execute(
        "INSERT INTO character_inventory(id,character_id,tab,slot_index,slot_key,item_row_id,item_id,stack_count,equipped,item_serial)"
            + " VALUES(" + WEAPON_INSTANCE_ID + "," + CHAR_ID + ",0,-1,0,101,'ITEM_WARRIOR_SWORD',1,1,10001)");
    sql.execute(
        "INSERT INTO character_equipment VALUES(" + CHAR_ID + ",'MAIN_WEAPON',101," + WEAPON_INSTANCE_ID + ",'init',CURRENT_TIMESTAMP)");
    sql.execute(
        "INSERT INTO character_inventory(id,character_id,tab,slot_index,slot_key,item_row_id,item_id,stack_count,equipped,item_serial)"
            + " VALUES(" + ALT_WEAPON_INSTANCE_ID + "," + CHAR_ID + ",0,0," + SlotKey.of(0) + ",101,'ITEM_WARRIOR_SWORD',1,0,10002)");
    sql.execute(
        "INSERT INTO character_inventory(id,character_id,tab,slot_index,slot_key,item_row_id,item_id,stack_count,equipped,item_serial)"
            + " VALUES(" + AVATAR_INSTANCE_ID + "," + CHAR_ID + ",4,-1,0,102,'ITEM_WARRIOR_AVATAR',1,1,20001)");
    sql.execute("INSERT INTO p3_worn VALUES(" + CHAR_ID + ",1,1," + AVATAR_INSTANCE_ID + ",1)");
    if (fillEquipBag) {
      for (int slot = 1; slot < bagCapacity; slot++) {
        long id = 8000L + slot;
        sql.execute(
            "INSERT INTO character_inventory(id,character_id,tab,slot_index,slot_key,item_row_id,item_id,stack_count,equipped,item_serial)"
                + " VALUES(" + id + "," + CHAR_ID + ",0," + slot + "," + SlotKey.of(slot) + ",103,'ITEM_FILLER',1,0," + id + ")");
      }
    }
    if (fillAvatarBag) {
      int avatarCap = InventoryCapacityDao.capacity(conn, CHAR_ID, 4);
      for (int slot = 0; slot < avatarCap; slot++) {
        long id = 9000L + slot;
        sql.execute(
            "INSERT INTO character_inventory(id,character_id,tab,slot_index,slot_key,item_row_id,item_id,stack_count,equipped,item_serial)"
                + " VALUES(" + id + "," + CHAR_ID + ",4," + slot + "," + SlotKey.of(slot) + ",102,'ITEM_WARRIOR_AVATAR',1,0," + id + ")");
      }
    }
  }

  private static int queryInt(Connection conn, String query) throws Exception {
    try (Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery(query)) {
      assertTrue(rs.next(), "查询结果为空: " + query);
      return rs.getInt(1);
    }
  }

  private static void assertTrue(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }

  private static void assertEqual(int expected, int actual, String message) {
    if (expected != actual) {
      throw new AssertionError(message + " (expected=" + expected + ", actual=" + actual + ")");
    }
  }

  private static void assertDoubleEqual(double expected, double actual, String message) {
    if (Math.abs(expected - actual) > 1e-6) {
      throw new AssertionError(message + " (expected=" + expected + ", actual=" + actual + ")");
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
          // 临时测试目录清理失败不影响测试判定
        }
      });
    }
  }
}
