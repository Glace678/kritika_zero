/* 【模块职责】L062 商城保存箱持有上限防线胶囊的隔离 SQLite 实弹回归与模糊测试套件。
 * 【上游入口与下游输出】构造隔离临时 SQLite 库，对照验证 L062_CashStoragePossessionGuard、RewardInventory.give 与未接线基线 FeatureService.claimWithChanges。
 * 【线程模型与不变量】单线程隔离临时库执行并在 finally 清理目录；校验限内领取、合堆上限、已穿戴唯一装备、个人仓库、整数溢出、非法数量与极简旧表降级。
 * 【安全修改指南（供人类与轻量 AI 阅读）】构建 server.jar 后编译并运行本类，确保全部断言全绿。
 */

package org.jfzr.redteam.fuzz;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Statement;
import org.jfzr.data.Database;
import org.jfzr.data.dao.RewardInventory;
import org.jfzr.feature.FeatureDb;
import org.jfzr.feature.FeatureService;
import org.jfzr.redteam.guards.L062_CashStoragePossessionGuard;

public final class L062_CashStoragePossessionFuzzTest {
  private static final long ACCOUNT_ID = 7001L;
  private static final int CATEGORY_ACCOUNT = 1;
  private static int passed = 0;

  private L062_CashStoragePossessionFuzzTest() {}

  public static void main(String[] args) throws Exception {
    Path tmpDir = Files.createTempDirectory("l062-cash-possession-");
    Path fullDb = tmpDir.resolve("full.sqlite");
    Path legacyDb = tmpDir.resolve("legacy.sqlite");
    Path noBankDb = tmpDir.resolve("nobank.sqlite");
    try {
      runFullSchemaSuite(fullDb);
      runMinimalLegacySchemaSuite(legacyDb);
      runNoBankTableSuite(noBankDb);
      System.out.println("L062_CashStoragePossessionFuzzTest PASS: assertions=" + passed);
    } finally {
      deleteTempSqlite(fullDb);
      deleteTempSqlite(legacyDb);
      deleteTempSqlite(noBankDb);
      Files.deleteIfExists(tmpDir);
    }
  }

  private static void runFullSchemaSuite(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      seedFullSchema(db);
      testNormalWithinLimitClaimAndParity(db);
      testAtLimitStackMergeBlocked(db);
      testEquippedUniqueItemBlocked(db);
      testPersonalBankCountedAndOtherCategoryIgnored(db);
      testIntegerMaxAndLongOverflowBlocked(db);
      testZeroNegativeAndInvalidInputsRejected(db);
      testBaselineUnwiredFeatureServiceRegression(db);
    }
  }

  private static void testNormalWithinLimitClaimAndParity(Database db) throws Exception {
    long charId = 1001L;
    try (Connection conn = db.open()) {
      seedCharacter(conn, charId);
      insertBagRow(conn, 10001L, charId, 1, 0, 1L, "ITEM_LIMIT_5", 2, 0);
      check(
          L062_CashStoragePossessionGuard.readMaxPossessionLimit(conn, 1L) == 5,
          "ITEM_LIMIT_5 max possession limit expected 5");
      check(
          L062_CashStoragePossessionGuard.isWithinPossessionLimit(
              conn, charId, 1L, "ITEM_LIMIT_5", 3),
          "2 + 3 <= 5 should be allowed");
      RewardInventory.give(conn, charId, "ITEM_LIMIT_5", 3);
      check(
          RewardInventory.totalCount(conn, charId, "ITEM_LIMIT_5") == 5L,
          "totalCount should reach 5 after RewardInventory.give");
      check(
          !L062_CashStoragePossessionGuard.isWithinPossessionLimit(
              conn, charId, 1L, "ITEM_LIMIT_5", 1),
          "5 + 1 > 5 must be rejected by guard");
      expectRewardFull(conn, charId, "ITEM_LIMIT_5", 1, "5 + 1 > 5 RewardInventory parity");
    }
  }

  private static void testAtLimitStackMergeBlocked(Database db) throws Exception {
    long charId = 1002L;
    try (Connection conn = db.open()) {
      seedCharacter(conn, charId);
      insertBagRow(conn, 10002L, charId, 1, 0, 1L, "ITEM_LIMIT_5", 5, 0);
      check(
          !L062_CashStoragePossessionGuard.isWithinPossessionLimit(
              conn, charId, 1L, "ITEM_LIMIT_5", 1),
          "partial stack at limit 5 (< MaxStackCount 10) must block +1 merge");
      check(
          !L062_CashStoragePossessionGuard.isWithinPossessionLimit(
              conn, charId, 1L, "ITEM_LIMIT_5", 3),
          "partial stack at limit 5 must block +3 merge");
      expectRewardFull(conn, charId, "ITEM_LIMIT_5", 1, "at-limit merge RewardInventory parity");
    }
  }

  private static void testEquippedUniqueItemBlocked(Database db) throws Exception {
    long charId = 1003L;
    try (Connection conn = db.open()) {
      seedCharacter(conn, charId);
      insertBagRow(conn, 10003L, charId, 0, -1, 2L, "ITEM_UNIQUE_RING", 1, 1);
      check(
          L062_CashStoragePossessionGuard.readMaxPossessionLimit(conn, 2L) == 1,
          "ITEM_UNIQUE_RING max possession limit expected 1");
      check(
          !L062_CashStoragePossessionGuard.isWithinPossessionLimit(
              conn, charId, 2L, "ITEM_UNIQUE_RING", 1),
          "equipped unique ring must block additional claim");
      expectRewardFull(conn, charId, "ITEM_UNIQUE_RING", 1, "equipped unique ring parity");
    }
  }

  private static void testPersonalBankCountedAndOtherCategoryIgnored(Database db) throws Exception {
    long charId = 1004L;
    try (Connection conn = db.open()) {
      seedCharacter(conn, charId);
      insertBagRow(conn, 10004L, charId, 1, 0, 1L, "ITEM_LIMIT_5", 2, 0);
      insertBankRow(conn, 20001L, charId, 0, "ITEM_LIMIT_5", 3);
      check(
          !L062_CashStoragePossessionGuard.isWithinPossessionLimit(
              conn, charId, 1L, "ITEM_LIMIT_5", 1),
          "bag(2) + personalBank(3) = 5 must block +1");
      expectRewardFull(conn, charId, "ITEM_LIMIT_5", 1, "personal bank possession parity");

      long charOther = 1005L;
      seedCharacter(conn, charOther);
      insertBankRow(conn, 20002L, charOther, 1, "ITEM_LIMIT_5", 5);
      check(
          L062_CashStoragePossessionGuard.isWithinPossessionLimit(
              conn, charOther, 1L, "ITEM_LIMIT_5", 5),
          "non-personal bank category=1 must not block within-limit claim");
      RewardInventory.give(conn, charOther, "ITEM_LIMIT_5", 5);
      check(
          RewardInventory.totalCount(conn, charOther, "ITEM_LIMIT_5") == 5L,
          "RewardInventory.give agrees with guard on category=1 exclusion");
    }
  }

  private static void testIntegerMaxAndLongOverflowBlocked(Database db) throws Exception {
    long charIntMax = 1006L;
    long charLongMax = 1007L;
    try (Connection conn = db.open()) {
      seedCharacter(conn, charIntMax);
      insertBagRow(conn, 10006L, charIntMax, 1, 0, 1L, "ITEM_LIMIT_5", 1, 0);
      check(
          !L062_CashStoragePossessionGuard.isWithinPossessionLimit(
              conn, charIntMax, 1L, "ITEM_LIMIT_5", Integer.MAX_VALUE),
          "1 + Integer.MAX_VALUE must be rejected without int wraparound");
      check(
          L062_CashStoragePossessionGuard.isWithinPossessionLimit(
              conn, charIntMax, 4L, "ITEM_INT_MAX_CAP", Integer.MAX_VALUE),
          "0 + Integer.MAX_VALUE <= Integer.MAX_VALUE should be allowed");
      insertBagRow(conn, 10007L, charIntMax, 1, 1, 4L, "ITEM_INT_MAX_CAP", 1, 0);
      check(
          !L062_CashStoragePossessionGuard.isWithinPossessionLimit(
              conn, charIntMax, 4L, "ITEM_INT_MAX_CAP", Integer.MAX_VALUE),
          "1 + Integer.MAX_VALUE > Integer.MAX_VALUE must be rejected");

      seedCharacter(conn, charLongMax);
      insertRawStackRow(conn, 10008L, charLongMax, 1, 0, 1L, "ITEM_LIMIT_5", Long.MAX_VALUE, 0);
      check(
          !L062_CashStoragePossessionGuard.isWithinPossessionLimit(
              conn, charLongMax, 1L, "ITEM_LIMIT_5", 1),
          "Long.MAX_VALUE + 1 must trigger Math.addExact overflow protection and return false");
    }
  }

  private static void testZeroNegativeAndInvalidInputsRejected(Database db) throws Exception {
    long charId = 1008L;
    try (Connection conn = db.open()) {
      seedCharacter(conn, charId);
      int[] badQuantities = {0, -1, -100, Integer.MIN_VALUE};
      for (int qty : badQuantities) {
        check(
            !L062_CashStoragePossessionGuard.isWithinPossessionLimit(
                conn, charId, 1L, "ITEM_LIMIT_5", qty),
            "limited item must reject non-positive quantity " + qty);
        check(
            !L062_CashStoragePossessionGuard.isWithinPossessionLimit(
                conn, charId, 3L, "ITEM_UNLIMITED", qty),
            "unlimited item must reject non-positive quantity " + qty);
      }
      check(
          L062_CashStoragePossessionGuard.isWithinPossessionLimit(
              conn, charId, 3L, "ITEM_UNLIMITED", 99),
          "unlimited item (MaxPossessionLimit=0) must allow positive quantity");
      check(
          !L062_CashStoragePossessionGuard.isWithinPossessionLimit(
              conn, 0L, 1L, "ITEM_LIMIT_5", 1),
          "characterId<=0 must be rejected");
      check(
          !L062_CashStoragePossessionGuard.isWithinPossessionLimit(conn, charId, 1L, "  ", 1),
          "blank itemId must be rejected");
      expectIllegalArg(
          () ->
              L062_CashStoragePossessionGuard.isWithinPossessionLimit(
                  null, charId, 1L, "ITEM_LIMIT_5", 1),
          "null connection in isWithinPossessionLimit");
      expectIllegalArg(
          () -> L062_CashStoragePossessionGuard.readMaxPossessionLimit(null, 1L),
          "null connection in readMaxPossessionLimit");
    }
  }

  private static void testBaselineUnwiredFeatureServiceRegression(Database db) throws Exception {
    long charLimited = 1009L;
    long charRing = 1010L;
    try (Connection conn = db.open()) {
      seedCharacter(conn, charLimited);
      insertBagRow(conn, 10009L, charLimited, 1, 0, 1L, "ITEM_LIMIT_5", 5, 0);
      insertCashStorageOrder(conn, 9001L, charLimited, 1L, "ITEM_LIMIT_5", 3);

      seedCharacter(conn, charRing);
      insertBagRow(conn, 10010L, charRing, 0, -1, 2L, "ITEM_UNIQUE_RING", 1, 1);
      insertCashStorageOrder(conn, 9002L, charRing, 2L, "ITEM_UNIQUE_RING", 2);

      check(
          !L062_CashStoragePossessionGuard.isWithinPossessionLimit(
              conn, charLimited, 1L, "ITEM_LIMIT_5", 3),
          "guard blocks limited cash storage order 9001 before write");
      expectRewardFull(conn, charLimited, "ITEM_LIMIT_5", 3, "RewardInventory blocks limit-5 +3");
      check(
          !L062_CashStoragePossessionGuard.isWithinPossessionLimit(
              conn, charRing, 2L, "ITEM_UNIQUE_RING", 2),
          "guard blocks equipped ring cash storage order 9002 before write");
      expectRewardFull(conn, charRing, "ITEM_UNIQUE_RING", 2, "RewardInventory blocks ring +2");
    }

    FeatureService service = new FeatureService(new FeatureDb(db));
    FeatureService.ClaimResult limitedClaim =
        service.claimWithChanges(ACCOUNT_ID, charLimited, 9001L, CATEGORY_ACCOUNT);
    FeatureService.ClaimResult ringClaim =
        service.claimWithChanges(ACCOUNT_ID, charRing, 9002L, CATEGORY_ACCOUNT);

    try (Connection conn = db.open()) {
      long limitedTotal = RewardInventory.totalCount(conn, charLimited, "ITEM_LIMIT_5");
      long ringTotal = RewardInventory.totalCount(conn, charRing, "ITEM_UNIQUE_RING");
      check(
          "OK".equals(limitedClaim.result().code()) && limitedTotal == 8L,
          "unwired baseline regression: limit-5 claimed to 8, got code="
              + limitedClaim.result().code()
              + " total="
              + limitedTotal);
      check(
          "OK".equals(ringClaim.result().code()) && ringTotal == 3L,
          "unwired baseline regression: equipped limit-1 ring claimed to 3, got code="
              + ringClaim.result().code()
              + " total="
              + ringTotal);
    }
  }

  private static void runMinimalLegacySchemaSuite(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString());
        Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY,Id TEXT,MaxStackCount INT,"
              + "InventoryTab TEXT,Grade TEXT,EquipInfo_MaxDurability TEXT)");
      st.execute("INSERT INTO ItemInfo VALUES(1,'Potion',10,'BAG','LOW','100')");
      st.execute(
          "CREATE TABLE character_inventory("
              + "id INTEGER PRIMARY KEY,character_id INT,item_id TEXT,stack_count INT)");
      st.execute("INSERT INTO character_inventory VALUES(1,201,'Potion',4)");

      check(
          L062_CashStoragePossessionGuard.readMaxPossessionLimit(conn, 1L) == 0,
          "legacy schema without MaxPossessionLimit column must degrade to 0");
      check(
          L062_CashStoragePossessionGuard.isWithinPossessionLimit(conn, 201L, 1L, "Potion", 5),
          "legacy schema without MaxPossessionLimit or p8_bank_item must allow positive claim");
      check(
          !L062_CashStoragePossessionGuard.isWithinPossessionLimit(conn, 201L, 1L, "Potion", 0),
          "legacy schema must still reject quantity=0");
    }
  }

  private static void runNoBankTableSuite(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString());
        Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY,Id TEXT,MaxStackCount INT,"
              + "MaxPossessionLimit INT,InventoryTab TEXT,Grade TEXT,EquipInfo_MaxDurability TEXT)");
      st.execute("INSERT INTO ItemInfo VALUES(1,'ITEM_LIMIT_5',10,5,'BAG','LOW','100')");
      st.execute(
          "CREATE TABLE character_inventory("
              + "id INTEGER PRIMARY KEY,character_id INT,item_id TEXT,stack_count INT)");
      st.execute("INSERT INTO character_inventory VALUES(1,301,'ITEM_LIMIT_5',4)");

      check(
          L062_CashStoragePossessionGuard.isWithinPossessionLimit(
              conn, 301L, 1L, "ITEM_LIMIT_5", 1),
          "missing p8_bank_item table must still allow 4+1<=5");
      check(
          !L062_CashStoragePossessionGuard.isWithinPossessionLimit(
              conn, 301L, 1L, "ITEM_LIMIT_5", 2),
          "missing p8_bank_item table must still reject 4+2>5");
    }
  }

  private static void seedFullSchema(Database db) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE account(id INTEGER PRIMARY KEY,cash_point INT)");
      st.execute("INSERT INTO account VALUES(" + ACCOUNT_ID + ",1000)");
      st.execute(
          "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY,Id TEXT,MaxStackCount INT,"
              + "MaxPossessionLimit INT,InventoryTab TEXT,Grade TEXT,EquipInfo_MaxDurability TEXT)");
      st.execute("INSERT INTO ItemInfo VALUES(1,'ITEM_LIMIT_5',10,5,'CONSUME_TAB','LOW','100')");
      st.execute(
          "INSERT INTO ItemInfo VALUES(2,'ITEM_UNIQUE_RING',1,1,'EQUIPMENT_TAB','EPIC','100')");
      st.execute("INSERT INTO ItemInfo VALUES(3,'ITEM_UNLIMITED',99,0,'CONSUME_TAB','LOW','100')");
      st.execute(
          "INSERT INTO ItemInfo VALUES(4,'ITEM_INT_MAX_CAP',99,2147483647,'CONSUME_TAB','LOW','100')");
      st.execute("CREATE TABLE inventory_tab_map(code TEXT,tab_value INT,scope TEXT)");
      st.execute(
          "INSERT INTO inventory_tab_map VALUES"
              + "('EQUIPMENT_TAB',0,'ROLE'),('CONSUME_TAB',1,'ROLE')");
      st.execute("CREATE TABLE game_character(id INTEGER PRIMARY KEY,level INT)");
      st.execute(
          "CREATE TABLE character_inventory_expansion("
              + "character_id INTEGER PRIMARY KEY,paid_expand_level INT)");
      st.execute(
          "CREATE TABLE InventoryExtendLevelInfo("
              + "ExpandLevel INT,SlotSize INT,CashInventoryNumber INT,src_file TEXT)");
      st.execute(
          "INSERT INTO InventoryExtendLevelInfo VALUES(1,24,0,'GeneralInfo_CN.xml')");
      st.execute(
          "CREATE TABLE character_inventory("
              + "id INTEGER PRIMARY KEY,character_id INT,slot_key INT,slot_index INT,"
              + "item_serial INT,item_serial_hi INT,item_id TEXT,item_row_id INT,grade TEXT,"
              + "durability REAL,stack_count INT,equipped INT,tab INT,option_choice TEXT)");
      st.execute(
          "CREATE TABLE p8_bank_item("
              + "id INTEGER PRIMARY KEY,owner_id INT,category INT,item_id TEXT,stack_count INT)");
      st.execute(
          "CREATE TABLE character_cash_storage("
              + "id INTEGER PRIMARY KEY,character_id INT,item_row_id INT,item_id TEXT,"
              + "product_id TEXT,status TEXT,purchased_at TEXT,claimed_at TEXT,"
              + "tab TEXT,slot_index INT,stack_count INT)");
    }
  }

  private static void seedCharacter(Connection conn, long charId) throws Exception {
    try (PreparedStatement ps =
        conn.prepareStatement("INSERT INTO game_character(id,level) VALUES(?,1)")) {
      ps.setLong(1, charId);
      ps.executeUpdate();
    }
  }

  private static void insertBagRow(
      Connection conn,
      long id,
      long charId,
      int tab,
      int slot,
      long itemRowId,
      String itemId,
      int count,
      int equipped)
      throws Exception {
    insertRawStackRow(conn, id, charId, tab, slot, itemRowId, itemId, count, equipped);
  }

  private static void insertRawStackRow(
      Connection conn,
      long id,
      long charId,
      int tab,
      int slot,
      long itemRowId,
      String itemId,
      long count,
      int equipped)
      throws Exception {
    String sql =
        "INSERT INTO character_inventory("
            + "id,character_id,slot_key,slot_index,item_serial,item_serial_hi,"
            + "item_id,item_row_id,grade,durability,stack_count,equipped,tab,option_choice)"
            + " VALUES(?,?,?,?,?,0,?,?,'LOW',100,?,?,?,NULL)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, id);
      ps.setLong(2, charId);
      ps.setInt(3, Math.max(0, slot));
      ps.setInt(4, slot);
      ps.setLong(5, id);
      ps.setString(6, itemId);
      ps.setLong(7, itemRowId);
      ps.setLong(8, count);
      ps.setInt(9, equipped);
      ps.setInt(10, tab);
      ps.executeUpdate();
    }
  }

  private static void insertBankRow(
      Connection conn, long id, long ownerId, int category, String itemId, int count)
      throws Exception {
    String sql =
        "INSERT INTO p8_bank_item(id,owner_id,category,item_id,stack_count) VALUES(?,?,?,?,?)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, id);
      ps.setLong(2, ownerId);
      ps.setInt(3, category);
      ps.setString(4, itemId);
      ps.setInt(5, count);
      ps.executeUpdate();
    }
  }

  private static void insertCashStorageOrder(
      Connection conn, long orderId, long charId, long itemRowId, String itemId, int count)
      throws Exception {
    String sql =
        "INSERT INTO character_cash_storage("
            + "id,character_id,item_row_id,item_id,product_id,status,purchased_at,"
            + "claimed_at,tab,slot_index,stack_count)"
            + " VALUES(?,?,?,?,'PROD_L062','STORED','',NULL,'PURCHASE',0,?)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, orderId);
      ps.setLong(2, charId);
      ps.setLong(3, itemRowId);
      ps.setString(4, itemId);
      ps.setInt(5, count);
      ps.executeUpdate();
    }
  }

  private static void expectRewardFull(
      Connection conn, long charId, String itemId, int qty, String label) throws Exception {
    try {
      RewardInventory.give(conn, charId, itemId, qty);
    } catch (RewardInventory.Full expected) {
      passed++;
      return;
    }
    throw new AssertionError("Expected RewardInventory.Full for: " + label);
  }

  @FunctionalInterface
  private interface ThrowingAction {
    void run() throws Exception;
  }

  private static void expectIllegalArg(ThrowingAction action, String label) throws Exception {
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      passed++;
      return;
    }
    throw new AssertionError("Expected IllegalArgumentException for: " + label);
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("L062_CashStoragePossessionFuzzTest FAIL: " + message);
    }
    passed++;
  }

  private static void deleteTempSqlite(Path dbPath) throws Exception {
    Files.deleteIfExists(dbPath);
    Files.deleteIfExists(Path.of(dbPath.toString() + "-wal"));
    Files.deleteIfExists(Path.of(dbPath.toString() + "-shm"));
  }
}
