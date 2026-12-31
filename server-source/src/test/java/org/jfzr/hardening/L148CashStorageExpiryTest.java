// 【职责】验证保存箱 EVENT 道具在领取与分页路径上的服务端过期校验与旧表兼容行为。
// 【上下游】隔离临时 SQLite 夹具 -> FeatureDb.claimToInventory / InventoryStorageStore.page；不触碰真实存档。
// 【不变量】已过期 EVENT 条目必被拒绝（NO_ITEM）且背包零新增、分页不可见；有效与永久及旧表条目领取保持正常。
// 【验证入口】构建 server.jar 后编译并运行 org.jfzr.hardening.L148CashStorageExpiryTest。
package org.jfzr.hardening;

import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.List;
import org.jfzr.data.Database;
import org.jfzr.feature.FeatureDb;

public final class L148CashStorageExpiryTest {
  private static final int CATEGORY_EVENT = 3;

  private L148CashStorageExpiryTest() {}

  public static void main(String[] args) throws Exception {
    Path root = args.length > 0
        ? Files.createDirectories(Path.of(args[0]))
        : Files.createTempDirectory("l148-cash-storage-expiry-");
    verifyExpireAtCases(root.resolve("expire-at.sqlite"));
    verifyExpiredAtAndProductWindowCases(root.resolve("expired-at-product.sqlite"));
    verifyLegacySchemaWithoutExpireColumns(root.resolve("legacy-no-expire.sqlite"));
    System.out.println("PASS L148CashStorageExpiryTest");
  }

  private static void verifyExpireAtCases(Path dbPath) throws Exception {
    try (var db = new Database(dbPath.toString())) {
      seedBaseSchema(db, ",expire_at TEXT", true);
      var featureDb = new FeatureDb(db);
      long characterId = 301L;
      try (var conn = db.open(); var sql = conn.createStatement()) {
        sql.execute("INSERT INTO game_character VALUES(301,2)");
        sql.execute("""
            INSERT INTO character_cash_storage(
              id,character_id,item_row_id,item_id,product_id,status,purchased_at,claimed_at,tab,slot_index,stack_count,expire_at)
            VALUES
              (7001,301,1,'EventBox','P_EXP','STORED','',NULL,'EVENT',0,1,'2020-01-01 00:00:00'),
              (7002,301,1,'EventBox','P_FUT','STORED','',NULL,'EVENT',1,2,'2099-01-01 00:00:00'),
              (7003,301,1,'EventBox','P_PERM_NULL','STORED','',NULL,'EVENT',2,3,NULL),
              (7004,301,1,'EventBox','P_PERM_EMPTY','STORED','',NULL,'EVENT',3,4,'')
            """);
      }

      List<Long> visibleIds = queryEventPageIds(featureDb, characterId);
      require(visibleIds.equals(List.of(7002L, 7003L, 7004L)),
          "分页应过滤已过期 EVENT 条目，实际返回: " + visibleIds);

      var expiredClaim = featureDb.claimToInventory(characterId, 7001L, CATEGORY_EVENT);
      require("NO_ITEM".equals(expiredClaim.code()) && expiredClaim.changes().isEmpty(),
          "已过期 EVENT 道具必须返回 NO_ITEM 且无变更，实际: " + expiredClaim);
      require(featureDb.inventory(characterId).isEmpty(), "已过期 EVENT 道具拒绝后背包必须为零新增");
      require("STORED".equals(storageStatus(db, 7001L)), "回滚后保存箱状态应保持 STORED");

      var futureClaim = featureDb.claimToInventory(characterId, 7002L, CATEGORY_EVENT);
      require("OK".equals(futureClaim.code()) && !futureClaim.changes().isEmpty(),
          "未过期 EVENT 道具应正常领取，实际: " + futureClaim);

      var permNullClaim = featureDb.claimToInventory(characterId, 7003L, CATEGORY_EVENT);
      require("OK".equals(permNullClaim.code()) && !permNullClaim.changes().isEmpty(),
          "空 expire_at(NULL) 永久道具应正常领取，实际: " + permNullClaim);

      var permEmptyClaim = featureDb.claimToInventory(characterId, 7004L, CATEGORY_EVENT);
      require("OK".equals(permEmptyClaim.code()) && !permEmptyClaim.changes().isEmpty(),
          "空 expire_at('') 永久道具应正常领取，实际: " + permEmptyClaim);

      int totalInBag = featureDb.inventory(characterId).stream()
          .mapToInt(FeatureDb.InvRow::count).sum();
      require(totalInBag == 9, "背包总数量应仅包含有效与永久道具(2+3+4=9)，实际: " + totalInBag);
      require(queryEventPageIds(featureDb, characterId).isEmpty(), "领取完有效项后分页应为空");
    }
  }

  private static void verifyExpiredAtAndProductWindowCases(Path dbPath) throws Exception {
    try (var db = new Database(dbPath.toString())) {
      seedBaseSchema(db, ",expired_at TEXT", true);
      var featureDb = new FeatureDb(db);
      long characterId = 302L;
      try (var conn = db.open(); var sql = conn.createStatement()) {
        sql.execute("INSERT INTO game_character VALUES(302,2)");
        sql.execute("CREATE TABLE cash_product(product_id TEXT PRIMARY KEY,category TEXT,expire_product INT)");
        sql.execute("""
            INSERT INTO cash_product(product_id,category,expire_product)
            VALUES('P_WIN_EXP','EVENT',7),('P_WIN_OK','EVENT',36500)
            """);
        sql.execute("""
            INSERT INTO character_cash_storage(
              id,character_id,item_row_id,item_id,product_id,status,purchased_at,claimed_at,tab,slot_index,stack_count,expired_at)
            VALUES
              (7101,302,1,'EventBox','P_LEGACY_COL','STORED','',NULL,'EVENT',0,1,'2020-01-01 00:00:00'),
              (7102,302,1,'EventBox','P_WIN_EXP','STORED','2020-01-01 00:00:00',NULL,'EVENT',1,1,''),
              (7103,302,1,'EventBox','P_WIN_OK','STORED','2026-01-01 00:00:00',NULL,'EVENT',2,2,'')
            """);
      }

      List<Long> visibleIds = queryEventPageIds(featureDb, characterId);
      require(visibleIds.equals(List.of(7103L)),
          "分页应过滤 expired_at 与 purchased_at+expire_product 过期项，实际: " + visibleIds);

      var expiredColClaim = featureDb.claimToInventory(characterId, 7101L, CATEGORY_EVENT);
      require("NO_ITEM".equals(expiredColClaim.code()) && expiredColClaim.changes().isEmpty(),
          "expired_at 已过期条目应被拒绝，实际: " + expiredColClaim);

      var expiredWinClaim = featureDb.claimToInventory(characterId, 7102L, CATEGORY_EVENT);
      require("NO_ITEM".equals(expiredWinClaim.code()) && expiredWinClaim.changes().isEmpty(),
          "purchased_at+expire_product 已过期条目应被拒绝，实际: " + expiredWinClaim);

      var validWinClaim = featureDb.claimToInventory(characterId, 7103L, CATEGORY_EVENT);
      require("OK".equals(validWinClaim.code()) && !validWinClaim.changes().isEmpty(),
          "未过期 product 窗口条目应正常领取，实际: " + validWinClaim);
    }
  }

  private static void verifyLegacySchemaWithoutExpireColumns(Path dbPath) throws Exception {
    try (var db = new Database(dbPath.toString())) {
      seedBaseSchema(db, "", false);
      var featureDb = new FeatureDb(db);
      long characterId = 303L;
      try (var conn = db.open(); var sql = conn.createStatement()) {
        sql.execute("INSERT INTO game_character VALUES(303,2)");
        sql.execute("""
            INSERT INTO character_cash_storage(
              id,character_id,item_row_id,item_id,product_id,status,purchased_at,claimed_at,tab,slot_index,stack_count)
            VALUES(7201,303,1,'EventBox','','STORED','',NULL,'EVENT',0,5)
            """);
      }

      List<Long> visibleIds = queryEventPageIds(featureDb, characterId);
      require(visibleIds.equals(List.of(7201L)),
          "无 expire_at 列的旧表分页应正常返回，实际: " + visibleIds);

      var claim = featureDb.claimToInventory(characterId, 7201L, CATEGORY_EVENT);
      require("OK".equals(claim.code()) && !claim.changes().isEmpty(),
          "无 expire_at 列的旧表应正常领取，实际: " + claim);
      require("CLAIMED".equals(storageStatus(db, 7201L)), "旧表领取后状态应为 CLAIMED");
    }
  }

  @SuppressWarnings("unchecked")
  private static List<Long> queryEventPageIds(FeatureDb featureDb, long characterId)
      throws Exception {
    Class<?> storeClass = Class.forName("org.jfzr.feature.InventoryStorageStore");
    Class<?> tabClass = Class.forName("org.jfzr.feature.StorageTab");
    Object eventTab = Enum.valueOf((Class<Enum>) tabClass, "EVENT");
    Method pageMethod = storeClass.getDeclaredMethod(
        "page", FeatureDb.class, long.class, tabClass, long.class, int.class);
    pageMethod.setAccessible(true);
    Object page = pageMethod.invoke(null, featureDb, characterId, eventTab, 0L, 50);
    Method entriesMethod = page.getClass().getDeclaredMethod("entries");
    entriesMethod.setAccessible(true);
    List<FeatureDb.StorageRow> rows = (List<FeatureDb.StorageRow>) entriesMethod.invoke(page);
    Method totalMethod = page.getClass().getDeclaredMethod("total");
    totalMethod.setAccessible(true);
    int total = (Integer) totalMethod.invoke(page);
    require(total == rows.size(), "分页 total 应与未过期条目数量一致: total=" + total);
    return rows.stream().map(FeatureDb.StorageRow::id).toList();
  }

  private static void seedBaseSchema(
      Database db, String extraStorageCols, boolean withInventoryExpireTime) throws SQLException {
    try (var conn = db.open(); var sql = conn.createStatement()) {
      sql.execute("PRAGMA journal_mode=WAL");
      sql.execute("CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY,Id TEXT,MaxStackCount INT,"
          + "InventoryTab TEXT,Grade TEXT,EquipInfo_MaxDurability TEXT)");
      sql.execute("INSERT INTO ItemInfo VALUES(1,'EventBox',10,'BAG','LOW','100')");
      sql.execute("CREATE TABLE inventory_tab_map(code TEXT,tab_value INT,scope TEXT)");
      sql.execute("INSERT INTO inventory_tab_map VALUES('BAG',1,'ROLE')");
      sql.execute("CREATE TABLE game_character(id INTEGER PRIMARY KEY,level INT)");
      sql.execute("CREATE TABLE character_inventory_expansion(character_id INTEGER PRIMARY KEY,paid_expand_level INT)");
      sql.execute("CREATE TABLE InventoryExtendLevelInfo(ExpandLevel INT,SlotSize INT,CashInventoryNumber INT,src_file TEXT)");
      sql.execute("INSERT INTO InventoryExtendLevelInfo VALUES(1,2,0,'GeneralInfo_CN.xml'),(2,8,0,'GeneralInfo_CN.xml')");
      String invExpireCol = withInventoryExpireTime ? ",expire_time TEXT" : "";
      sql.execute("CREATE TABLE character_inventory("
          + "id INTEGER PRIMARY KEY,character_id INT,slot_key INT,slot_index INT,"
          + "item_serial INT,item_serial_hi INT,item_id TEXT,item_row_id INT,grade TEXT,"
          + "durability REAL,stack_count INT,equipped INT,tab INT,option_choice TEXT"
          + invExpireCol
          + ",UNIQUE(character_id,tab,slot_index))");
      sql.execute("CREATE TABLE character_cash_storage("
          + "id INTEGER PRIMARY KEY,character_id INT,item_row_id INT,item_id TEXT,product_id TEXT,"
          + "status TEXT,purchased_at TEXT,claimed_at TEXT,tab TEXT,slot_index INT,stack_count INT"
          + extraStorageCols + ")");
    }
  }

  private static String storageStatus(Database db, long orderId) throws SQLException {
    try (var conn = db.open();
        var query = conn.prepareStatement("SELECT status FROM character_cash_storage WHERE id=?")) {
      query.setLong(1, orderId);
      try (var rows = query.executeQuery()) {
        require(rows.next(), "缺少保存箱记录: " + orderId);
        return rows.getString(1);
      }
    }
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }
}
