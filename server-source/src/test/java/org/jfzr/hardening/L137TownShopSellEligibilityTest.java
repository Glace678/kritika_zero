// 【模块职责】回归验证 TownShopSync.sell 对任务栏/暂存栏及非正卖价的拒售边界与单人模式 NULL 兜底规则。
// 【上游入口与下游输出】构造隔离临时 SQLite 库，直接驱动 TownShopSync.sell 并校验钱包、背包与回购表不变式。
// 【线程模型与不变量】单线程隔离临时库运行，不触碰生产库；所有拒售路径必须在写入钱包或回购前完整回滚。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 TownShopSync 出售准入或定价规则后须复跑本测试与 L137TownShopSoldSlotTest。
package org.jfzr.hardening;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Properties;
import org.jfzr.balance.SoloBalance;
import org.jfzr.balance.SoloEconomy;
import org.jfzr.data.Database;
import org.jfzr.data.dao.EquipmentDao;
import org.jfzr.game.TownShopSync;
import org.jfzr.protocol.InventoryItemBusiness;

public final class L137TownShopSellEligibilityTest {
  private static final String VENDOR = "Ep01VillageMerchant_L137_Elig";
  private static final long INITIAL_GOLD = 1_000L;

  private L137TownShopSellEligibilityTest() {}

  public static void main(String[] args) throws Exception {
    Path work = Files.createTempDirectory("l137-town-shop-eligibility-");
    try {
      verifySoloModeCases(work.resolve("solo.sqlite"));
      verifyVanillaModeCases(work.resolve("vanilla.sqlite"));
      verifyMinimalSchemaFallback(work.resolve("minimal.sqlite"));
    } finally {
      deleteTree(work);
    }
    System.out.println("L137TownShopSellEligibilityTest PASS");
  }

  private static void verifySoloModeCases(Path dbPath) throws Exception {
    SoloBalance solo = SoloBalance.from(new Properties());
    need(solo.enabled(), "solo mode should be enabled by default");
    try (var db = new Database(dbPath.toString(), solo)) {
      seedFullDatabase(db);
      InventoryItemBusiness.bind(db, new EquipmentDao(db));

      // 1. QUEST_TAB (tab=4 via inventory_tab_map) 和 ItemInfo.InventoryTab='quest_tab' 均须拒售
      assertRejected(db, 4, 0, 1, "Item cannot be sold", "QUEST_TAB tab=4");
      assertRejected(db, 0, 1, 1, "Item cannot be sold", "ItemInfo.InventoryTab=quest_tab");

      // 2. PENDING (ItemInfo.InventoryTab='PENDING' 以及 tab=5 映射 PENDING) 均须拒售
      assertRejected(db, 0, 2, 1, "Item cannot be sold", "ItemInfo.InventoryTab=PENDING");
      assertRejected(db, 5, 0, 1, "Item cannot be sold", "inventory_tab_map code=PENDING");

      // 3. 显式 SellPrice = -1 在单人模式下必须拒售，不得落入 SoloEconomy.sell
      assertRejected(db, 0, 3, 1, "Unsellable item", "explicit SellPrice=-1 in solo mode");

      // 4. 显式 SellPrice = 0 必须拒售
      assertRejected(db, 0, 4, 1, "Unsellable item", "explicit SellPrice=0 in solo mode");

      need(readGold(db) == INITIAL_GOLD, "gold must remain unchanged after all rejections");
      need(countBuyBackRows(db) == 0, "no buyback rows should be created on rejected sales");

      // 5. SellPrice IS NULL 在单人模式下继续走 SoloEconomy.sell 兜底
      long expectedSoloPrice = SoloEconomy.sell(50, "RARE", "EQUIPMENT");
      need(expectedSoloPrice > 0, "expected positive SoloEconomy.sell price");
      long goldAfterNullSell = TownShopSync.sell(db, 1, VENDOR, 0, 5, 1);
      need(
          goldAfterNullSell == INITIAL_GOLD + expectedSoloPrice,
          "NULL SellPrice in solo mode should credit SoloEconomy.sell price");

      // 6. 普通正卖价物品保持可售
      long goldAfterNormalSell = TownShopSync.sell(db, 1, VENDOR, 0, 6, 2);
      need(
          goldAfterNormalSell == goldAfterNullSell + 300L,
          "normal sellable item should credit 2 * 150 gold");
      need(readStack(db, 0, 6) == 3, "remaining stack count for normal item should be 3");
    }
  }

  private static void verifyVanillaModeCases(Path dbPath) throws Exception {
    try (var db = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
      seedFullDatabase(db);
      assertRejected(db, 4, 0, 1, "Item cannot be sold", "QUEST_TAB in vanilla mode");
      assertRejected(db, 0, 3, 1, "Unsellable item", "SellPrice=-1 in vanilla mode");
      assertRejected(db, 0, 4, 1, "Unsellable item", "SellPrice=0 in vanilla mode");
      assertRejected(
          db, 0, 5, 1, "No supported canonical selling price", "SellPrice=NULL in vanilla mode");
      need(readGold(db) == INITIAL_GOLD, "vanilla gold must remain unchanged after rejections");
      need(countBuyBackRows(db) == 0, "vanilla buyback table must remain empty after rejections");
    }
  }

  private static void verifyMinimalSchemaFallback(Path dbPath) throws Exception {
    SoloBalance solo = SoloBalance.from(new Properties());
    try (var db = new Database(dbPath.toString(), solo)) {
      seedMinimalDatabaseWithoutTabMap(db);
      InventoryItemBusiness.bind(db, new EquipmentDao(db));
      // 缺少 inventory_tab_map 与 ItemInfo.InventoryTab 列时，默认拦截 tab=4
      assertRejected(db, 4, 0, 1, "Item cannot be sold", "minimal schema default tab=4");
      need(readGold(db) == INITIAL_GOLD, "minimal schema gold unchanged after tab=4 rejection");
      // 正常页签普通物品仍可出售
      long goldAfter = TownShopSync.sell(db, 1, VENDOR, 0, 0, 1);
      need(goldAfter == INITIAL_GOLD + 150L, "minimal schema normal item sell should succeed");
    }
  }

  private static void assertRejected(
      Database db, int tab, int slot, int count, String expectedMessage, String label)
      throws SQLException {
    long goldBefore = readGold(db);
    int stackBefore = readStack(db, tab, slot);
    int buyBackBefore = countBuyBackRows(db);
    try {
      TownShopSync.sell(db, 1, VENDOR, tab, slot, count);
      throw new AssertionError(label + ": expected IllegalArgumentException");
    } catch (IllegalArgumentException ex) {
      need(
          expectedMessage.equals(ex.getMessage()),
          label + ": expected message '" + expectedMessage + "', got '" + ex.getMessage() + "'");
    } catch (Exception ex) {
      throw new AssertionError(label + ": unexpected exception " + ex, ex);
    }
    need(readGold(db) == goldBefore, label + ": gold mutated on rejection");
    need(readStack(db, tab, slot) == stackBefore, label + ": inventory mutated on rejection");
    need(countBuyBackRows(db) == buyBackBefore, label + ": buyback mutated on rejection");
  }

  private static void seedFullDatabase(Database db) throws Exception {
    db.applySchema();
    try (var connection = db.open(); var sql = connection.createStatement()) {
      createCommonTables(sql, true);
      ensureColumn(connection, "game_character", "dia", "dia INTEGER NOT NULL DEFAULT 0");
      sql.execute(
          "CREATE TABLE IF NOT EXISTS inventory_tab_map("
              + "tab_value INTEGER PRIMARY KEY, scope TEXT NOT NULL, code TEXT NOT NULL, "
              + "name_cn TEXT NOT NULL, evidence TEXT)");
      sql.execute(
          "INSERT OR IGNORE INTO inventory_tab_map VALUES"
              + "(0,'ROLE','EQUIP','装备',''),"
              + "(4,'ROLE','QUEST_TAB','任务',''),"
              + "(5,'ROLE','PENDING','暂存','')");
      insertBaseActorsAndVendor(sql);
      sql.execute(
          "INSERT INTO ItemInfo(row_id, Id, SellPrice, PriceCategory, Grade, ItemLevel, "
              + "CanSellTotheShop, MaxStackCount, EquipInfo_EquipPart, InventoryTab) VALUES"
              + "(201, 'QuestTabItem', 250, 'COMMON', 'COMMON', 10, 'true', 99, 'NONE', 'QUEST_TAB'),"
              + "(202, 'QuestMetaItem', 250, 'COMMON', 'COMMON', 10, 'true', 99, 'NONE', 'quest_tab'),"
              + "(203, 'PendingMetaItem', 250, 'COMMON', 'COMMON', 10, 'true', 99, 'NONE', 'PENDING'),"
              + "(204, 'PendingTabItem', 250, 'COMMON', 'COMMON', 10, 'true', 99, 'NONE', 'EQUIP'),"
              + "(205, 'NegPriceItem', -1, 'EQUIPMENT', 'RARE', 50, 'true', 1, 'WEAPON', 'EQUIP'),"
              + "(206, 'ZeroPriceItem', 0, 'EQUIPMENT', 'RARE', 50, 'true', 1, 'WEAPON', 'EQUIP'),"
              + "(207, 'NullPriceItem', NULL, 'EQUIPMENT', 'RARE', 50, 'true', 1, 'WEAPON', 'EQUIP'),"
              + "(208, 'NormalItem', 150, 'NORMAL', 'COMMON', 10, 'true', 99, 'NONE', 'EQUIP')");
      sql.execute(
          "INSERT INTO character_inventory(id, character_id, item_row_id, item_id, tab, slot_key,"
              + " slot_index, item_serial, item_serial_hi, stack_count, grade, durability,"
              + " enhance_level, equipped) VALUES"
              + "(1, 1, 201, 'QuestTabItem', 4, 0, 0, 6001, 1, 1, 'COMMON', 100.0, 0, 0),"
              + "(2, 1, 202, 'QuestMetaItem', 0, 1, 1, 6002, 1, 1, 'COMMON', 100.0, 0, 0),"
              + "(3, 1, 203, 'PendingMetaItem', 0, 2, 2, 6003, 1, 1, 'COMMON', 100.0, 0, 0),"
              + "(4, 1, 204, 'PendingTabItem', 5, 0, 0, 6004, 1, 1, 'COMMON', 100.0, 0, 0),"
              + "(5, 1, 205, 'NegPriceItem', 0, 3, 3, 6005, 1, 1, 'RARE', 100.0, 0, 0),"
              + "(6, 1, 206, 'ZeroPriceItem', 0, 4, 4, 6006, 1, 1, 'RARE', 100.0, 0, 0),"
              + "(7, 1, 207, 'NullPriceItem', 0, 5, 5, 6007, 1, 2, 'RARE', 100.0, 0, 0),"
              + "(8, 1, 208, 'NormalItem', 0, 6, 6, 6008, 1, 5, 'COMMON', 100.0, 0, 0)");
    }
  }

  private static void seedMinimalDatabaseWithoutTabMap(Database db) throws Exception {
    db.applySchema();
    try (var connection = db.open(); var sql = connection.createStatement()) {
      createCommonTables(sql, false);
      ensureColumn(connection, "game_character", "dia", "dia INTEGER NOT NULL DEFAULT 0");
      insertBaseActorsAndVendor(sql);
      sql.execute(
          "INSERT INTO ItemInfo(row_id, Id, SellPrice, PriceCategory, Grade, ItemLevel, "
              + "CanSellTotheShop) VALUES"
              + "(301, 'MinimalQuestItem', 250, 'COMMON', 'COMMON', 10, 'true'),"
              + "(302, 'MinimalNormalItem', 150, 'NORMAL', 'COMMON', 10, 'true')");
      sql.execute(
          "INSERT INTO character_inventory(id, character_id, item_row_id, item_id, tab, slot_key,"
              + " slot_index, item_serial, item_serial_hi, stack_count, grade, durability,"
              + " enhance_level, equipped) VALUES"
              + "(1, 1, 301, 'MinimalQuestItem', 4, 0, 0, 7001, 1, 1, 'COMMON', 100.0, 0, 0),"
              + "(2, 1, 302, 'MinimalNormalItem', 0, 0, 0, 7002, 1, 2, 'COMMON', 100.0, 0, 0)");
    }
  }

  private static void createCommonTables(Statement sql, boolean withInventoryTab)
      throws SQLException {
    sql.execute("CREATE TABLE IF NOT EXISTS ClassInfo(row_id INTEGER PRIMARY KEY, ClassType INTEGER, Id TEXT)");
    sql.execute("CREATE TABLE IF NOT EXISTS ShopInfo(row_id INTEGER PRIMARY KEY, IsCanonical INTEGER)");
    sql.execute(
        "CREATE TABLE IF NOT EXISTS FixedNpcInfo("
            + "row_id INTEGER PRIMARY KEY, Id TEXT, Shop_table TEXT, Shop_row_id INTEGER)");
    sql.execute(
        "CREATE TABLE IF NOT EXISTS SellItem("
            + "row_id INTEGER PRIMARY KEY, RowKind TEXT, Shop_row_id INTEGER, Id TEXT, "
            + "SellItemRef_row_id INTEGER, OutputItemId TEXT, Price_Gold INTEGER, "
            + "OutputItemStackCount INTEGER)");
    String tabCol = withInventoryTab ? ", InventoryTab TEXT DEFAULT 'EQUIP'" : "";
    sql.execute(
        "CREATE TABLE IF NOT EXISTS ItemInfo("
            + "row_id INTEGER PRIMARY KEY, Id TEXT, SellPrice INTEGER, PriceCategory TEXT, "
            + "Grade TEXT, ItemLevel INTEGER, CanSellTotheShop TEXT, "
            + "MaxStackCount INTEGER DEFAULT 99, MaxPossessionLimit INTEGER DEFAULT 0, "
            + "EquipInfo_MaxDurability REAL DEFAULT 100.0, EquipInfo_EquipPart TEXT DEFAULT 'NONE', "
            + "src_file TEXT DEFAULT '', EquipInfo_Status_key TEXT, EquipInfo_Status_value TEXT"
            + tabCol
            + ")");
    sql.execute("CREATE TABLE IF NOT EXISTS item_detail(equip_id INTEGER PRIMARY KEY, attack_power REAL DEFAULT 0.0)");
    sql.execute("CREATE TABLE IF NOT EXISTS equipment_level_status(level INTEGER, status_key TEXT, factor REAL)");
    sql.execute("CREATE TABLE IF NOT EXISTS item_status_by_level(level INTEGER PRIMARY KEY, attack_power REAL)");
    sql.execute(
        "CREATE TABLE IF NOT EXISTS character_inventory("
            + "id INTEGER PRIMARY KEY, character_id INTEGER, item_row_id INTEGER, item_id TEXT, "
            + "tab INTEGER NOT NULL DEFAULT 0, slot_key INTEGER DEFAULT 0, slot_index INTEGER, "
            + "item_serial INTEGER, item_serial_hi INTEGER DEFAULT 0, stack_count INTEGER, "
            + "grade TEXT, durability REAL, enhance_level INTEGER DEFAULT 0, "
            + "equipped INTEGER NOT NULL DEFAULT 0, option_choice TEXT, expire_time TEXT, "
            + "created_at INTEGER DEFAULT 0)");
    sql.execute(
        "CREATE TABLE IF NOT EXISTS equipment_instance_status("
            + "instance_id INTEGER, kind TEXT, status_key TEXT, value REAL, source TEXT)");
    sql.execute(
        "CREATE TABLE IF NOT EXISTS solo_enhance_blessing("
            + "instance_id INTEGER, character_id INTEGER, misses INTEGER DEFAULT 0)");
  }

  private static void insertBaseActorsAndVendor(Statement sql) throws SQLException {
    sql.execute("INSERT INTO ClassInfo(row_id, ClassType, Id) VALUES(1, 1, 'F_WARRIOR')");
    sql.execute("INSERT INTO ShopInfo(row_id, IsCanonical) VALUES(10, 1)");
    sql.execute(
        "INSERT INTO FixedNpcInfo(row_id, Id, Shop_table, Shop_row_id) "
            + "VALUES(1, '" + VENDOR + "', 'ShopInfo', 10)");
    sql.execute("INSERT INTO account(id, login, password_hash) VALUES(1, 'l137-elig', '')");
    sql.execute(
        "INSERT INTO game_character(id, account_id, slot_index, name, class_id, level, gold, dia) "
            + "VALUES(1, 1, 0, 'L137EligTester', 1, 70, " + INITIAL_GOLD + ", 0)");
  }

  private static long readGold(Database db) throws SQLException {
    try (var conn = db.open();
        var stmt = conn.prepareStatement("SELECT gold FROM game_character WHERE id=1");
        var rs = stmt.executeQuery()) {
      need(rs.next(), "character row missing");
      return rs.getLong(1);
    }
  }

  private static int readStack(Database db, int tab, int slot) throws SQLException {
    try (var conn = db.open();
        var stmt =
            conn.prepareStatement(
                "SELECT stack_count FROM character_inventory "
                    + "WHERE character_id=1 AND tab=? AND slot_index=? AND equipped=0")) {
      stmt.setInt(1, tab);
      stmt.setInt(2, slot);
      try (var rs = stmt.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static int countBuyBackRows(Database db) throws SQLException {
    try (var conn = db.open();
        var check =
            conn.prepareStatement(
                "SELECT 1 FROM sqlite_master WHERE type='table' AND name='track2_merchant_sale'")) {
      try (var exists = check.executeQuery()) {
        if (!exists.next()) {
          return 0;
        }
      }
      try (var stmt = conn.prepareStatement("SELECT count(*) FROM track2_merchant_sale");
          var rs = stmt.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static void ensureColumn(
      Connection connection, String table, String column, String declaration) throws SQLException {
    try (var query =
        connection.prepareStatement(
            "SELECT count(*) FROM pragma_table_info('" + table + "') WHERE name=?")) {
      query.setString(1, column);
      try (var rows = query.executeQuery()) {
        if (rows.next() && rows.getInt(1) == 0) {
          try (var alter = connection.createStatement()) {
            alter.execute("ALTER TABLE " + table + " ADD COLUMN " + declaration);
          }
        }
      }
    }
  }

  private static void deleteTree(Path root) throws Exception {
    if (!Files.exists(root)) {
      return;
    }
    try (var walk = Files.walk(root)) {
      for (Path path : walk.sorted((a, b) -> b.compareTo(a)).toList()) {
        Files.deleteIfExists(path);
      }
    }
  }

  private static void need(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }
}
