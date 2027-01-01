// 【模块职责】定向回归验证 CraftingMaterialInventory 的穿戴/绑定表排除、页签对齐、正堆叠守卫与轻量固件兼容。
// 【上游入口与下游输出】直接调用 CraftingService.craft 与 CraftingService.removeUnexpiredMaterials，使用临时 SQLite 库验证。
// 【线程模型与不变量】每次运行使用独立临时目录并在结束时清理，不触碰生产数据库。
// 【安全修改指南（供人类与轻量 AI 阅读）】新增材料守卫条件时在此补充正反例断言并复跑隔离构建。

package org.jfzr.economy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import org.jfzr.data.Database;

public final class CraftingMaterialInventoryRegression {
  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("craft-material-guards-");
    try {
      Path res = writeCraftResources(tempDir);
      testWornAndBoundDesyncProtection(tempDir, res);
      testMisplacedTabProtection(tempDir, res);
      testNegativeAndZeroStackProtection(tempDir, res);
      testLightweightFixtureCompatibility(tempDir, res);
      System.out.println("ALL CRAFTING MATERIAL INVENTORY GUARD CHECKS PASSED!");
    } finally {
      deleteRecursive(tempDir);
    }
  }

  private static void testWornAndBoundDesyncProtection(Path tempDir, Path res) throws Exception {
    Path dbPath = tempDir.resolve("scenario-a-worn.db");
    try (Database db = new Database(dbPath.toString())) {
      seedCraftBase(db, true);
      exec(
          db,
          "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,tab,expire_time) VALUES"
              + "(301,1,0,0,9301,0,'Sword_CraftIn',1,'RARE',100.0,1,0,0,NULL),"
              + "(302,1,1,1,9302,0,'Sword_CraftIn',1,'RARE',100.0,1,0,0,NULL),"
              + "(303,1,2,2,9303,0,'Sword_CraftIn',1,'RARE',100.0,1,0,0,NULL)");
      exec(db, "INSERT INTO character_equipment VALUES(1, 'MAIN_WEAPON', 301)");
      exec(db, "INSERT INTO p3_worn VALUES(1, 'MAIN_WEAPON', 302)");
      exec(db, "INSERT INTO p8_imprinting_slot VALUES(1, 0, 303)");

      CraftingService crafting = new CraftingService(db, res);
      long goldBefore = queryLong(db, "SELECT gold FROM game_character WHERE id=1");
      expectIllegalArg(
          () -> crafting.craft(1, "NPC_Smith", 2, 1, 0.0),
          "worn/bound desynced instances must not be consumed by craft");
      check(
          queryLong(db, "SELECT gold FROM game_character WHERE id=1") == goldBefore,
          "gold must roll back when only worn/bound instances exist");
      check(
          queryLong(db, "SELECT count(*) FROM character_inventory WHERE id IN (301,302,303)") == 3,
          "all three worn/bound instances must remain untouched in character_inventory");
    }
  }

  private static void testMisplacedTabProtection(Path tempDir, Path res) throws Exception {
    Path dbPath = tempDir.resolve("scenario-b-tab.db");
    try (Database db = new Database(dbPath.toString())) {
      seedCraftBase(db, true);
      exec(
          db,
          "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,tab,expire_time) VALUES"
              + "(401,1,0,0,9401,0,'Material_Ore',2,'LOW',0.0,5,0,6,NULL)");

      CraftingService crafting = new CraftingService(db, res);
      long goldBefore = queryLong(db, "SELECT gold FROM game_character WHERE id=1");
      expectIllegalArg(
          () -> crafting.craft(1, "NPC_Smith", 1, 1, 0.0),
          "misplaced PET_TAB material must be rejected");
      check(
          queryLong(db, "SELECT gold FROM game_character WHERE id=1") == goldBefore
              && queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=401") == 5,
          "misplaced tab rejection must preserve gold and PET_TAB stack");

      exec(
          db,
          "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,tab,expire_time) VALUES"
              + "(402,1,0,0,9402,0,'Material_Ore',2,'LOW',0.0,3,0,3,NULL)");
      crafting.craft(1, "NPC_Smith", 1, 1, 0.0);
      check(
          queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=402") == 2
              && queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=401") == 5,
          "valid MATERIAL_TAB stack must be consumed while PET_TAB row stays untouched");
    }
  }

  private static void testNegativeAndZeroStackProtection(Path tempDir, Path res) throws Exception {
    Path dbPath = tempDir.resolve("scenario-c-neg-stack.db");
    try (Database db = new Database(dbPath.toString())) {
      seedCraftBase(db, true);
      exec(
          db,
          "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,tab,expire_time) VALUES"
              + "(501,1,0,0,9501,0,'Material_Ore',2,'LOW',0.0,-5,0,3,NULL),"
              + "(502,1,1,1,9502,0,'Material_Ore',2,'LOW',0.0,0,0,3,NULL)");

      CraftingService crafting = new CraftingService(db, res);
      long goldBefore = queryLong(db, "SELECT gold FROM game_character WHERE id=1");
      expectIllegalArg(
          () -> crafting.craft(1, "NPC_Smith", 1, 1, 0.0),
          "only non-positive material stacks must be rejected");
      check(
          queryLong(db, "SELECT gold FROM game_character WHERE id=1") == goldBefore
              && queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=501") == -5
              && queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=502") == 0,
          "non-positive rejection must preserve gold and corrupted rows");

      exec(
          db,
          "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,tab,expire_time) VALUES"
              + "(503,1,2,2,9503,0,'Material_Ore',2,'LOW',0.0,10,0,3,NULL)");
      crafting.craft(1, "NPC_Smith", 1, 1, 0.0);
      check(
          queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=503") == 9
              && queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=501") == -5
              && queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=502") == 0,
          "crafting 1 material must deduct exactly 1 from normal row and leave corrupted rows untouched");
    }
  }

  private static void testLightweightFixtureCompatibility(Path tempDir, Path res) throws Exception {
    Path craftDbPath = tempDir.resolve("scenario-d-light-craft.db");
    try (Database db = new Database(craftDbPath.toString())) {
      seedCraftBase(db, false);
      exec(
          db,
          "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,tab,expire_time) VALUES"
              + "(601,1,0,0,9601,0,'Material_Ore',0,'LOW',0.0,3,0,3,NULL)");
      CraftingService crafting = new CraftingService(db, res);
      crafting.craft(1, "NPC_Smith", 1, 1, 0.0);
      check(
          queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=601") == 2,
          "lightweight craft fixture without auxiliary worn tables and item_row_id=0 must succeed");
    }

    Path directDbPath = tempDir.resolve("scenario-d-no-tab-map.db");
    try (Database db = new Database(directDbPath.toString())) {
      exec(
          db,
          "CREATE TABLE character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INT, slot_key INT, slot_index INT, item_serial INT, item_serial_hi INT, item_id TEXT, item_row_id INT, grade TEXT, durability REAL, stack_count INT, equipped INT, tab INT, option_choice TEXT)");
      exec(
          db,
          "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,tab,option_choice) VALUES"
              + "(701,1,0,0,9701,0,'Material_Ore',0,'LOW',0.0,4,0,3,'')");
      try (Connection connection = db.open()) {
        var removed = CraftingService.removeUnexpiredMaterials(connection, 1L, "Material_Ore", 2);
        check(
            removed.size() == 1 && removed.get(0).after().count() == 2,
            "direct removeUnexpiredMaterials without inventory_tab_map or expire_time must succeed");
      }
      check(
          queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=701") == 2,
          "direct removeUnexpiredMaterials must persist updated stack count");
    }
  }

  private static void seedCraftBase(Database db, boolean withAuxiliaryTables) throws Exception {
    exec(db, "CREATE TABLE game_character(id INTEGER PRIMARY KEY, level INT, gold INT)");
    exec(db, "CREATE TABLE character_inventory_expansion(character_id INT, paid_expand_level INT)");
    exec(
        db,
        "CREATE TABLE InventoryExtendLevelInfo(ExpandLevel INT, SlotSize INT, CashInventoryNumber INT, src_file TEXT)");
    exec(db, "CREATE TABLE inventory_tab_map(code TEXT, tab_value INT, scope TEXT)");
    exec(db, "CREATE TABLE FixedNpcInfo(Id TEXT, Shop_table TEXT, Shop_row_id INT)");
    exec(db, "CREATE TABLE ShopInfo(row_id INT, Id TEXT, IsCanonical INT)");
    exec(
        db,
        "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, InventoryTab TEXT, MaxStackCount INT, MaxPossessionLimit INT, Grade TEXT, EquipInfo_MaxDurability REAL)");
    exec(
        db,
        "CREATE TABLE character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INT, slot_key INT, slot_index INT, item_serial INT, item_serial_hi INT, item_id TEXT, item_row_id INT, grade TEXT, durability REAL, stack_count INT, equipped INT, tab INT, enhance_level INT DEFAULT 0, option_choice TEXT, expire_time TEXT)");
    exec(db, "CREATE TABLE equipment_instance_status(instance_id INT)");
    exec(db, "CREATE TABLE solo_enhance_blessing(instance_id INT PRIMARY KEY, character_id INT, misses INT)");
    if (withAuxiliaryTables) {
      exec(db, "CREATE TABLE character_equipment(character_id INT, slot TEXT, instance_id INT)");
      exec(db, "CREATE TABLE p3_worn(character_id INT, slot TEXT, instance INT)");
      exec(db, "CREATE TABLE p8_imprinting_slot(character_id INT, slot_index INT, instance_id INT)");
    }
    exec(db, "INSERT INTO game_character VALUES(1, 40, 50000)");
    exec(db, "INSERT INTO InventoryExtendLevelInfo VALUES(1, 32, 0, 'GeneralInfo_CN.xml')");
    exec(
        db,
        "INSERT INTO inventory_tab_map VALUES('EQUIPMENT_TAB',0,'ROLE'),('CONSUME_TAB',1,'ROLE'),('MATERIAL_TAB',3,'ROLE'),('PET_TAB',6,'PET')");
    exec(db, "INSERT INTO FixedNpcInfo VALUES('NPC_Smith','ShopInfo',1)");
    exec(db, "INSERT INTO ShopInfo VALUES(1,'SHOP_GUARD',1)");
    exec(
        db,
        "INSERT INTO ItemInfo VALUES"
            + "(1,'Sword_CraftIn','EQUIPMENT_TAB',1,0,'RARE',100.0),"
            + "(2,'Material_Ore','MATERIAL_TAB',99,0,'LOW',0.0),"
            + "(3,'Event_Bind_EnhanceStone','CONSUME_TAB',99,0,'MIDDLE',0.0)");
  }

  private static Path writeCraftResources(Path tempDir) throws Exception {
    Path res = tempDir.resolve("res");
    Path dbDir = res.resolve("Common/Database");
    Files.createDirectories(dbDir);
    Files.writeString(
        dbDir.resolve("GeneralInfo_CN.xml"),
        "<root><item><MaxCraftAndBuyCount value=\"10\"/></item></root>");
    Files.writeString(
        dbDir.resolve("ShopInfoList.xml"),
        "<root><item><item value=\"/Database/Shop_Guard.xml\"/></item></root>");
    Files.writeString(
        dbDir.resolve("Shop_Guard.xml"),
        "<root><list><item><Id value=\"SHOP_GUARD\"/><CraftItems>"
            + "<item><key value=\"1\"/><value type=\"Apple::Sdb::ShopInfo::CraftItem\">"
            + "<OutputItemId value=\"Event_Bind_EnhanceStone\"/><OutputItemStackCount value=\"1\"/>"
            + "<Order value=\"1\"/><RequiredGold value=\"500\"/>"
            + "<RequiredLevelRange value=\"(1, 100)\"/><RequiredTierAttackPowerRange value=\"(0, 999999)\"/>"
            + "<RequiredItems type=\"associative_array\"><item>"
            + "<key value=\"Material_Ore\"/><value value=\"1\"/></item></RequiredItems>"
            + "</value></item>"
            + "<item><key value=\"2\"/><value type=\"Apple::Sdb::ShopInfo::CraftItem\">"
            + "<OutputItemId value=\"Event_Bind_EnhanceStone\"/><OutputItemStackCount value=\"1\"/>"
            + "<Order value=\"2\"/><RequiredGold value=\"500\"/>"
            + "<RequiredLevelRange value=\"(1, 100)\"/><RequiredTierAttackPowerRange value=\"(0, 999999)\"/>"
            + "<RequiredItems type=\"associative_array\"><item>"
            + "<key value=\"Sword_CraftIn\"/><value value=\"1\"/></item></RequiredItems>"
            + "</value></item>"
            + "</CraftItems></item></list></root>");
    return res;
  }

  @FunctionalInterface
  private interface ThrowingAction {
    void run() throws Exception;
  }

  private static void expectIllegalArg(ThrowingAction action, String message) throws Exception {
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      return;
    }
    throw new AssertionError("FAIL: expected IllegalArgumentException: " + message);
  }

  private static void check(boolean ok, String message) {
    if (!ok) {
      throw new AssertionError("FAIL: " + message);
    }
  }

  private static void exec(Database db, String sql) throws Exception {
    try (Connection connection = db.open();
        Statement statement = connection.createStatement()) {
      statement.execute(sql);
    }
  }

  private static long queryLong(Database db, String sql) throws Exception {
    try (Connection connection = db.open();
        Statement statement = connection.createStatement();
        var rows = statement.executeQuery(sql)) {
      rows.next();
      return rows.getLong(1);
    }
  }

  private static void deleteRecursive(Path root) throws Exception {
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
