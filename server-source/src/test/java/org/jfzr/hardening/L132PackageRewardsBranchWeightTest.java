/* 【模块职责】回归验证多钥匙礼包按持有钥匙筛选分支及随机抽样 lastPositive 尾项兜底。
 * 【上游入口与下游输出】在隔离临时 SQLite 库中直跑 ConsumableUseDao/PackageClaims 与 PackageRewards 反射单测。
 * 【线程模型与不变量】不触碰真实存档；每次运行独立建库并在结束时清理临时文件。
 * 【安全修改指南（供人类与轻量 AI 阅读）】保持多分支钥匙匹配、不足回滚与零权重尾项边界断言，不可弱化。
 */
package org.jfzr.hardening;

import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.ToIntFunction;
import java.util.random.RandomGenerator;
import org.jfzr.data.Database;
import org.jfzr.data.dao.ConsumableUseDao;
import org.jfzr.data.dao.QuestRulesDao;

public final class L132PackageRewardsBranchWeightTest {
  private static final String MULTI_KEY_PACKAGE_XML =
      "<item type=\"Apple::Sdb::ItemPackageInfo\">"
          + "<ItemPackageType type=\"wstring\" value=\"NORMAL\"/>"
          + "<ItemPackageOpenType type=\"wstring\" value=\"NORMAL\"/>"
          + "<PackageLists type=\"array\">"
          + "<item>"
          + "<LevelRange type=\"int2\" value=\"(1, 60)\"/>"
          + "<RequireItemIds type=\"array\"><item type=\"wstring\" value=\"KEY_A\"/></RequireItemIds>"
          + "<RequireItemCount type=\"int\" value=\"1\"/>"
          + "<RequiredGold type=\"int\" value=\"100\"/>"
          + "<ContainedItems type=\"array\"><item>"
          + "<InfoType type=\"wstring\" value=\"DEFAULT\"/><Probability type=\"double\" value=\"1\"/>"
          + "<ItemList type=\"array\"><item>"
          + "<Id type=\"wstring\" value=\"REWARD_1\"/><Count type=\"int\" value=\"1\"/>"
          + "</item></ItemList></item></ContainedItems>"
          + "</item>"
          + "<item>"
          + "<LevelRange type=\"int2\" value=\"(1, 60)\"/>"
          + "<RequireItemIds type=\"array\"><item type=\"wstring\" value=\"KEY_B\"/></RequireItemIds>"
          + "<RequireItemCount type=\"int\" value=\"2\"/>"
          + "<RequiredGold type=\"int\" value=\"150\"/>"
          + "<ContainedItems type=\"array\"><item>"
          + "<InfoType type=\"wstring\" value=\"DEFAULT\"/><Probability type=\"double\" value=\"1\"/>"
          + "<ItemList type=\"array\"><item>"
          + "<Id type=\"wstring\" value=\"REWARD_2\"/><Count type=\"int\" value=\"1\"/>"
          + "</item></ItemList></item></ContainedItems>"
          + "</item>"
          + "</PackageLists></item>";

  private static final String KEYLESS_PRIORITY_PACKAGE_XML =
      "<item type=\"Apple::Sdb::ItemPackageInfo\">"
          + "<ItemPackageType type=\"wstring\" value=\"NORMAL\"/>"
          + "<ItemPackageOpenType type=\"wstring\" value=\"NORMAL\"/>"
          + "<PackageLists type=\"array\">"
          + "<item>"
          + "<LevelRange type=\"int2\" value=\"(1, 60)\"/>"
          + "<RequireItemIds type=\"array\"><item type=\"wstring\" value=\"KEY_A\"/></RequireItemIds>"
          + "<RequireItemCount type=\"int\" value=\"1\"/>"
          + "<ContainedItems type=\"array\"><item>"
          + "<InfoType type=\"wstring\" value=\"DEFAULT\"/><Probability type=\"double\" value=\"1\"/>"
          + "<ItemList type=\"array\"><item>"
          + "<Id type=\"wstring\" value=\"REWARD_1\"/><Count type=\"int\" value=\"1\"/>"
          + "</item></ItemList></item></ContainedItems>"
          + "</item>"
          + "<item>"
          + "<LevelRange type=\"int2\" value=\"(1, 60)\"/>"
          + "<RequireItemIds type=\"array\"/>"
          + "<ContainedItems type=\"array\"><item>"
          + "<InfoType type=\"wstring\" value=\"DEFAULT\"/><Probability type=\"double\" value=\"1\"/>"
          + "<ItemList type=\"array\"><item>"
          + "<Id type=\"wstring\" value=\"REWARD_2\"/><Count type=\"int\" value=\"1\"/>"
          + "</item></ItemList></item></ContainedItems>"
          + "</item>"
          + "</PackageLists></item>";

  private L132PackageRewardsBranchWeightTest() {}

  public static void main(String[] args) throws Exception {
    testSecondBranchSelectedWhenHoldingOnlyKeyB();
    testInsufficientKeyBRejectedAndRolledBack();
    testMissingBothKeysRejectedAndRolledBack();
    testDeclarationOrderWhenHoldingBothKeys();
    testKeylessBranchStillTakesPriority();
    testMultiplyOverflowTreatedAsUnsatisfied();
    testWeightedDrawFallbackHitsLastPositiveNeverZeroTail();
    System.out.println("PASS L132PackageRewardsBranchWeightTest");
  }

  private static void testSecondBranchSelectedWhenHoldingOnlyKeyB() throws Exception {
    runWithDb(db -> {
      seedInventory(db, 5, 0, 4);
      ConsumableUseDao dao = new ConsumableUseDao(db);
      ConsumableUseDao.Outcome out =
          dao.open(1, 1, 0, false, false, "BOX_MULTI", 2, Map.of());
      check(out.ok(), "Expected OK when holding KEY_B x 4 for openCount=2, got: " + out.code());
      check(itemCount(db, "REWARD_2") == 2, "Expected REWARD_2 x 2");
      check(itemCount(db, "REWARD_1") == 0, "Expected REWARD_1 x 0");
      check(itemCount(db, "KEY_B") == 0, "Expected KEY_B x 4 fully debited");
      check(itemCount(db, "BOX_MULTI") == 3, "Expected BOX_MULTI remaining 3");
      check(goldOf(db) == 50000L - 300L, "Expected gold debited by 150*2=300");
    });
  }

  private static void testInsufficientKeyBRejectedAndRolledBack() throws Exception {
    runWithDb(db -> {
      seedInventory(db, 5, 0, 1);
      ConsumableUseDao dao = new ConsumableUseDao(db);
      ConsumableUseDao.Outcome out =
          dao.open(1, 1, 0, false, false, "BOX_MULTI", 2, Map.of());
      check(!out.ok() && "MISSING_KEY_ITEM".equals(out.code()),
          "Expected MISSING_KEY_ITEM when KEY_B x 1 < 4, got: " + out.code());
      check(itemCount(db, "KEY_B") == 1, "KEY_B must not be debited on rollback");
      check(itemCount(db, "BOX_MULTI") == 5, "BOX_MULTI must not be debited on rollback");
      check(itemCount(db, "REWARD_1") == 0 && itemCount(db, "REWARD_2") == 0,
          "No rewards may be granted on rollback");
      check(goldOf(db) == 50000L, "Gold must not be debited on rollback");
    });
  }

  private static void testMissingBothKeysRejectedAndRolledBack() throws Exception {
    runWithDb(db -> {
      seedInventory(db, 5, 0, 0);
      ConsumableUseDao dao = new ConsumableUseDao(db);
      ConsumableUseDao.Outcome out =
          dao.open(1, 1, 0, false, false, "BOX_MULTI", 1, Map.of());
      check(!out.ok() && "MISSING_KEY_ITEM".equals(out.code()),
          "Expected MISSING_KEY_ITEM when holding neither key, got: " + out.code());
      check(itemCount(db, "BOX_MULTI") == 5, "BOX_MULTI must remain untouched");
      check(itemCount(db, "REWARD_1") == 0 && itemCount(db, "REWARD_2") == 0,
          "No rewards may be granted");
      check(goldOf(db) == 50000L, "Gold must remain untouched");
    });
  }

  private static void testDeclarationOrderWhenHoldingBothKeys() throws Exception {
    runWithDb(db -> {
      seedInventory(db, 5, 2, 4);
      ConsumableUseDao dao = new ConsumableUseDao(db);
      ConsumableUseDao.Outcome out =
          dao.open(1, 1, 0, false, false, "BOX_MULTI", 2, Map.of());
      check(out.ok(), "Expected OK when holding both KEY_A and KEY_B, got: " + out.code());
      check(itemCount(db, "REWARD_1") == 2, "Expected branch 1 reward REWARD_1 x 2");
      check(itemCount(db, "REWARD_2") == 0, "Expected branch 2 reward REWARD_2 x 0");
      check(itemCount(db, "KEY_A") == 0, "Expected KEY_A x 2 debited");
      check(itemCount(db, "KEY_B") == 4, "Expected KEY_B x 4 untouched");
      check(goldOf(db) == 50000L - 200L, "Expected gold debited by 100*2=200");
    });
  }

  private static void testKeylessBranchStillTakesPriority() throws Exception {
    runWithDb(db -> {
      exec(db, "UPDATE consumable_package_definition SET definition_xml='"
          + KEYLESS_PRIORITY_PACKAGE_XML.replace("'", "''")
          + "' WHERE package_id='BOX_MULTI'");
      seedInventory(db, 3, 2, 0);
      ConsumableUseDao dao = new ConsumableUseDao(db);
      ConsumableUseDao.Outcome out =
          dao.open(1, 1, 0, false, false, "BOX_MULTI", 1, Map.of());
      check(out.ok(), "Expected OK for keyless-priority package, got: " + out.code());
      check(itemCount(db, "REWARD_2") == 1, "Expected keyless branch reward REWARD_2");
      check(itemCount(db, "REWARD_1") == 0, "Expected keyed branch reward REWARD_1 not granted");
      check(itemCount(db, "KEY_A") == 2, "Expected KEY_A untouched when keyless branch chosen");
    });
  }

  private static void testMultiplyOverflowTreatedAsUnsatisfied() throws Exception {
    String overflowXml = MULTI_KEY_PACKAGE_XML.replace(
        "<RequireItemCount type=\"int\" value=\"1\"/>",
        "<RequireItemCount type=\"int\" value=\"" + Integer.MAX_VALUE + "\"/>");
    QuestRulesDao.Value rule = QuestRulesDao.parse(overflowXml);
    Class<?> pkgRewards = Class.forName("org.jfzr.data.dao.PackageRewards");
    Method method = pkgRewards.getDeclaredMethod(
        "packageItems",
        QuestRulesDao.Value.class, String.class, int.class, int.class,
        Map.class, boolean.class, Map.class, ToIntFunction.class);
    method.setAccessible(true);
    Map<String, Integer> pending = new LinkedHashMap<>();
    ToIntFunction<String> counter = key -> "KEY_B".equals(key) ? 4 : Integer.MAX_VALUE;
    method.invoke(null, rule, "WARRIOR", 40, 2, Map.of(), true, pending, counter);
    check(Integer.valueOf(2).equals(pending.get("REWARD_2")) && !pending.containsKey("REWARD_1"),
        "Overflow on branch 1 must fall through to satisfied branch 2, got: " + pending);
  }

  private static void testWeightedDrawFallbackHitsLastPositiveNeverZeroTail() throws Exception {
    Class<?> pkgRewards = Class.forName("org.jfzr.data.dao.PackageRewards");
    Method drawMethod = pkgRewards.getDeclaredMethod(
        "rewardRandomPackageDraws",
        int.class, Map.class, List.class, List.class, double.class, RandomGenerator.class);
    drawMethod.setAccessible(true);

    List<Map<String, Integer>> pools = List.of(
        Map.of("POOL_0", 1), Map.of("POOL_1_LAST_POS", 1), Map.of("POOL_2_ZERO", 1));
    List<Double> weights = List.of(0.1, 0.2, 0.0);
    double sum = 0.1 + 0.2; // 0.30000000000000004

    // Case A: deterministic RandomGenerator returning exact bound so nextDouble >= currentAmount
    RandomGenerator exactBoundRandom = new RandomGenerator() {
      @Override
      public long nextLong() {
        return Long.MAX_VALUE;
      }

      @Override
      public double nextDouble(double bound) {
        return bound;
      }
    };
    Map<String, Integer> pendingA = new LinkedHashMap<>();
    drawMethod.invoke(null, 5, pendingA, pools, weights, sum, exactBoundRandom);
    check(Integer.valueOf(5).equals(pendingA.get("POOL_1_LAST_POS")),
        "Fallback must select index 1 (lastPositive), got: " + pendingA);
    check(pendingA.getOrDefault("POOL_2_ZERO", 0) == 0,
        "Zero-weight tail must never be selected, got: " + pendingA);

    // Case B: JDK default nextDouble(bound) with floating-point rounding boundary Math.nextUp(sum)
    RandomGenerator nearOneRandom = new RandomGenerator() {
      @Override
      public long nextLong() {
        return Long.MAX_VALUE;
      }

      @Override
      public double nextDouble() {
        return Math.nextDown(1.0);
      }
    };
    Map<String, Integer> pendingB = new LinkedHashMap<>();
    drawMethod.invoke(null, 3, pendingB, pools, weights, Math.nextUp(sum), nearOneRandom);
    check(Integer.valueOf(3).equals(pendingB.get("POOL_1_LAST_POS")),
        "Rounding boundary fallback must select index 1 (lastPositive), got: " + pendingB);
    check(pendingB.getOrDefault("POOL_2_ZERO", 0) == 0,
        "Zero-weight tail must never be selected at rounding boundary, got: " + pendingB);

    // Case C: multiple trailing zero weights
    List<Map<String, Integer>> poolsMultiZero = List.of(
        Map.of("POOL_0", 1), Map.of("POOL_1_LAST_POS", 1),
        Map.of("POOL_2_ZERO", 1), Map.of("POOL_3_ZERO", 1));
    List<Double> weightsMultiZero = List.of(0.1, 0.2, 0.0, 0.0);
    Map<String, Integer> pendingC = new LinkedHashMap<>();
    drawMethod.invoke(null, 2, pendingC, poolsMultiZero, weightsMultiZero, sum, exactBoundRandom);
    check(Integer.valueOf(2).equals(pendingC.get("POOL_1_LAST_POS")),
        "Multi-zero tail fallback must select index 1 (lastPositive), got: " + pendingC);
    check(pendingC.getOrDefault("POOL_2_ZERO", 0) == 0
            && pendingC.getOrDefault("POOL_3_ZERO", 0) == 0,
        "No zero-weight tail entry may be selected, got: " + pendingC);
  }

  private interface DbCase {
    void run(Database db) throws Exception;
  }

  private static void runWithDb(DbCase testCase) throws Exception {
    Path tempDir = Files.createTempDirectory("l132-pkg-test-");
    Path dbPath = tempDir.resolve("test.db");
    try (Database db = new Database(dbPath.toString())) {
      seedSchema(db);
      testCase.run(db);
    } finally {
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(tempDir);
    }
  }

  private static void seedSchema(Database db) throws Exception {
    exec(db, "CREATE TABLE game_character(id INTEGER PRIMARY KEY, class_id INT, level INT, gold INT)");
    exec(db, "CREATE TABLE ClassInfo(row_id INTEGER PRIMARY KEY, Id TEXT, ClassType INT)");
    exec(db, "CREATE TABLE character_inventory_expansion(character_id INT, paid_expand_level INT)");
    exec(db, "CREATE TABLE InventoryExtendLevelInfo(ExpandLevel INT, SlotSize INT, CashInventoryNumber INT, src_file TEXT)");
    exec(db, "CREATE TABLE inventory_tab_map(code TEXT, tab_value INT, scope TEXT)");
    exec(db, "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, InventoryTab TEXT, MaxStackCount INT, MaxPossessionLimit INT, Grade TEXT, EquipInfo_MaxDurability REAL, EquipInfo_EquipPart TEXT, ItemLevel TEXT, UsableInfo_UseEffect TEXT, EquipInfo_InitialEnhanceLevel TEXT, EnhanceInfo_InitialEnhanceLevel TEXT, EnhanceInfo_Enable TEXT)");
    exec(db, "CREATE TABLE character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INT, slot_key INT, slot_index INT, item_serial INT, item_serial_hi INT, item_id TEXT, item_row_id INT, grade TEXT, durability REAL, stack_count INT, equipped INT, tab INT, enhance_level INT DEFAULT 0, option_choice TEXT, UNIQUE(character_id, tab, slot_index))");
    exec(db, "CREATE TABLE gameplay_setting(key TEXT, value TEXT)");
    exec(db, "CREATE TABLE consumable_item_definition(item_id TEXT PRIMARY KEY, definition_xml TEXT)");
    exec(db, "CREATE TABLE consumable_package_definition(package_id TEXT PRIMARY KEY, definition_xml TEXT)");
    exec(db, "CREATE TABLE character_item_cooldown(character_id INT, category TEXT, expires_ms INT)");
    exec(db, "CREATE TABLE character_item_use_event(event_id TEXT, character_id INT, item_id TEXT, inventory_id INT, effect TEXT, result_detail TEXT)");

    exec(db, "INSERT INTO game_character VALUES(1,1,40,50000)");
    exec(db, "INSERT INTO ClassInfo VALUES(1,'WARRIOR',1)");
    exec(db, "INSERT INTO InventoryExtendLevelInfo VALUES(1,32,0,'GeneralInfo_CN.xml')");
    exec(db, "INSERT INTO gameplay_setting VALUES('consumable.max_package_open','10')");
    exec(db, "INSERT INTO inventory_tab_map VALUES('EQUIPMENT_TAB',0,'ROLE'),('CONSUME_TAB',1,'ROLE'),('MATERIAL_TAB',3,'ROLE')");
    exec(db, "INSERT INTO ItemInfo VALUES"
        + "(1,'BOX_MULTI','CONSUME_TAB',99,0,'HIGH',0.0,'','1','OPEN_ITEMPACKAGE','0','0',''),"
        + "(2,'KEY_A','CONSUME_TAB',99,0,'LOW',0.0,'','1','','0','0',''),"
        + "(3,'KEY_B','CONSUME_TAB',99,0,'LOW',0.0,'','1','','0','0',''),"
        + "(4,'REWARD_1','MATERIAL_TAB',99,0,'RARE',0.0,'','1','','0','0',''),"
        + "(5,'REWARD_2','MATERIAL_TAB',99,0,'RARE',0.0,'','1','','0','0','')");

    String openXml = "<item><UsableInfo><UseEffect type=\"wstring\" value=\"OPEN_ITEMPACKAGE\"/>"
        + "<CooldownCategory type=\"wstring\" value=\"NONE\"/>"
        + "<CanUseInVillage type=\"bool\" value=\"true\"/>"
        + "<Params type=\"associative_array\"><item type=\"pair\">"
        + "<key type=\"wstring\" value=\"ItemPackageId\"/>"
        + "<value type=\"wstring\" value=\"BOX_MULTI\"/></item></Params></UsableInfo></item>";
    exec(db, "INSERT INTO consumable_item_definition VALUES('BOX_MULTI','"
        + openXml.replace("'", "''") + "')");
    exec(db, "INSERT INTO consumable_package_definition VALUES('BOX_MULTI','"
        + MULTI_KEY_PACKAGE_XML.replace("'", "''") + "')");
  }

  private static void seedInventory(Database db, int boxCount, int keyACount, int keyBCount)
      throws Exception {
    exec(db, "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,tab) VALUES"
        + "(10,1,0,0,7001,0,'BOX_MULTI',1,'HIGH',0," + boxCount + ",0,1)");
    if (keyACount > 0) {
      exec(db, "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,tab) VALUES"
          + "(11,1,1,1,7002,0,'KEY_A',2,'LOW',0," + keyACount + ",0,1)");
    }
    if (keyBCount > 0) {
      exec(db, "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,tab) VALUES"
          + "(12,1,2,2,7003,0,'KEY_B',3,'LOW',0," + keyBCount + ",0,1)");
    }
  }

  private static void exec(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static long itemCount(Database db, String itemId) throws Exception {
    try (Connection conn = db.open();
        var ps = conn.prepareStatement(
            "SELECT COALESCE(SUM(stack_count),0) FROM character_inventory WHERE character_id=1 AND item_id=?")) {
      ps.setString(1, itemId);
      try (var rs = ps.executeQuery()) {
        rs.next();
        return rs.getLong(1);
      }
    }
  }

  private static long goldOf(Database db) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        var rs = st.executeQuery("SELECT gold FROM game_character WHERE id=1")) {
      rs.next();
      return rs.getLong(1);
    }
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAIL: " + message);
    }
  }
}
