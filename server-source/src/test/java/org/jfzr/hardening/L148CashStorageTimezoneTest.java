// 【职责】验证保存箱多时区 UTC 过期判定、畸形时间 fail-closed 与全页签过期过滤一致性。
// 【上下游】隔离临时 SQLite 夹具 -> FeatureDb.claimToInventory / InventoryStorageStore.page；不触碰真实存档。
// 【不变量】在 UTC/Asia/Shanghai/America/Los_Angeles 时区下 20h 未过期可领、25h 已过期拒领，畸形时间 fail-closed，PURCHASE 页签过期 EVENT 商品分页 total==0。
// 【验证入口】构建 server.jar 后编译并运行 org.jfzr.hardening.L148CashStorageTimezoneTest。
package org.jfzr.hardening;

import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.TimeZone;
import org.jfzr.data.Database;
import org.jfzr.feature.FeatureDb;

public final class L148CashStorageTimezoneTest {
  private static final int CATEGORY_ACCOUNT = 1;
  private static final int CATEGORY_EVENT = 3;
  private static final DateTimeFormatter SQLITE_UTC_FMT =
      DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneOffset.UTC);
  private static final List<String> TIMEZONES =
      List.of("UTC", "Asia/Shanghai", "America/Los_Angeles");

  private L148CashStorageTimezoneTest() {}

  public static void main(String[] args) throws Exception {
    Path root = args.length > 0
        ? Files.createDirectories(Path.of(args[0]))
        : Files.createTempDirectory("l148-cash-storage-tz-");
    TimeZone original = TimeZone.getDefault();
    try {
      for (int i = 0; i < TIMEZONES.size(); i++) {
        String tzId = TIMEZONES.get(i);
        TimeZone.setDefault(TimeZone.getTimeZone(tzId));
        String safeName = tzId.replace('/', '_');
        verifyPurchasedWindowBoundaries(root.resolve("window-" + safeName + ".sqlite"), tzId);
        verifyIsoOffsetTimestamps(root.resolve("iso-offset-" + safeName + ".sqlite"), tzId);
        verifyMalformedTimestampsFailClosed(root.resolve("malformed-" + safeName + ".sqlite"), tzId);
        verifyPurchaseTabEventExpiryFilter(root.resolve("purchase-tab-" + safeName + ".sqlite"), tzId);
      }
    } finally {
      TimeZone.setDefault(original);
    }
    System.out.println("PASS L148CashStorageTimezoneTest");
  }

  private static void verifyPurchasedWindowBoundaries(Path dbPath, String tzId) throws Exception {
    try (var db = new Database(dbPath.toString())) {
      seedBaseSchema(db);
      var featureDb = new FeatureDb(db);
      long characterId = 401L;
      Instant now = Instant.now();
      String bought20hAgo = SQLITE_UTC_FMT.format(now.minus(Duration.ofHours(20)));
      String bought25hAgo = SQLITE_UTC_FMT.format(now.minus(Duration.ofHours(25)));
      try (var conn = db.open(); var sql = conn.createStatement()) {
        sql.execute("INSERT INTO game_character VALUES(401,2)");
        sql.execute("INSERT INTO cash_product(product_id,category,expire_product) VALUES('P_1D','EVENT',1)");
      }
      insertStorageRow(db, 8001L, characterId, "P_1D", bought20hAgo, "EVENT", 0, 2, "");
      insertStorageRow(db, 8002L, characterId, "P_1D", bought25hAgo, "EVENT", 1, 3, "");

      PageSnapshot eventPage = queryPage(featureDb, characterId, "EVENT");
      require(eventPage.total() == 1 && eventPage.ids().equals(List.of(8001L)),
          "[" + tzId + "] EVENT 分页应仅包含 20h 未过期条目，实际: " + eventPage);

      var expiredClaim = featureDb.claimToInventory(characterId, 8002L, CATEGORY_EVENT);
      require("NO_ITEM".equals(expiredClaim.code()) && expiredClaim.changes().isEmpty(),
          "[" + tzId + "] 25h 已过期活动商品必须拒领(NO_ITEM)，实际: " + expiredClaim);
      require("STORED".equals(storageStatus(db, 8002L)),
          "[" + tzId + "] 拒领后状态应保持 STORED");

      var validClaim = featureDb.claimToInventory(characterId, 8001L, CATEGORY_EVENT);
      require("OK".equals(validClaim.code()) && !validClaim.changes().isEmpty(),
          "[" + tzId + "] 20h 未过期活动商品必须正常领取(OK)，实际: " + validClaim);
      require("CLAIMED".equals(storageStatus(db, 8001L)),
          "[" + tzId + "] 领取后状态应为 CLAIMED");
    }
  }

  private static void verifyIsoOffsetTimestamps(Path dbPath, String tzId) throws Exception {
    try (var db = new Database(dbPath.toString())) {
      seedBaseSchema(db);
      var featureDb = new FeatureDb(db);
      long characterId = 402L;
      Instant now = Instant.now();
      String expireFutureSh = now.plus(Duration.ofHours(2))
          .atOffset(ZoneOffset.ofHours(8)).toString();
      String expirePastLa = now.minus(Duration.ofHours(2))
          .atOffset(ZoneOffset.ofHours(-8)).toString();
      String bought20hSh = now.minus(Duration.ofHours(20))
          .atOffset(ZoneOffset.ofHours(8)).toString();
      String bought25hLa = now.minus(Duration.ofHours(25))
          .atOffset(ZoneOffset.ofHours(-8)).toString();
      try (var conn = db.open(); var sql = conn.createStatement()) {
        sql.execute("INSERT INTO game_character VALUES(402,2)");
        sql.execute("INSERT INTO cash_product(product_id,category,expire_product) VALUES('P_1D','EVENT',1)");
      }
      insertStorageRow(db, 8101L, characterId, "P_ISO_OK", "", "EVENT", 0, 1, expireFutureSh);
      insertStorageRow(db, 8102L, characterId, "P_ISO_EXP", "", "EVENT", 1, 1, expirePastLa);
      insertStorageRow(db, 8103L, characterId, "P_1D", bought20hSh, "EVENT", 2, 1, "");
      insertStorageRow(db, 8104L, characterId, "P_1D", bought25hLa, "EVENT", 3, 1, "");

      PageSnapshot eventPage = queryPage(featureDb, characterId, "EVENT");
      require(eventPage.total() == 2 && eventPage.ids().equals(List.of(8101L, 8103L)),
          "[" + tzId + "] 带偏移量 ISO-8601 分页结果不符，实际: " + eventPage);

      require("OK".equals(featureDb.claimToInventory(characterId, 8101L, CATEGORY_EVENT).code()),
          "[" + tzId + "] +08:00 未来 expire_at 应可领");
      require("NO_ITEM".equals(featureDb.claimToInventory(characterId, 8102L, CATEGORY_EVENT).code()),
          "[" + tzId + "] -08:00 过期 expire_at 应拒领");
      require("OK".equals(featureDb.claimToInventory(characterId, 8103L, CATEGORY_EVENT).code()),
          "[" + tzId + "] +08:00 20h 前 purchased_at 应可领");
      require("NO_ITEM".equals(featureDb.claimToInventory(characterId, 8104L, CATEGORY_EVENT).code()),
          "[" + tzId + "] -08:00 25h 前 purchased_at 应拒领");
    }
  }

  private static void verifyMalformedTimestampsFailClosed(Path dbPath, String tzId) throws Exception {
    try (var db = new Database(dbPath.toString())) {
      seedBaseSchema(db);
      var featureDb = new FeatureDb(db);
      long characterId = 403L;
      try (var conn = db.open(); var sql = conn.createStatement()) {
        sql.execute("INSERT INTO game_character VALUES(403,2)");
        sql.execute("INSERT INTO cash_product(product_id,category,expire_product) VALUES('P_1D','EVENT',1)");
      }
      insertStorageRow(db, 8201L, characterId, "P_BAD_EXP", "", "EVENT", 0, 1, "not-a-valid-date");
      insertStorageRow(db, 8202L, characterId, "P_BAD_SHORT", "", "EVENT", 1, 1, "bad");
      insertStorageRow(db, 8203L, characterId, "P_1D", "2026-99-99 00:00:00", "EVENT", 2, 1, "");

      PageSnapshot eventPage = queryPage(featureDb, characterId, "EVENT");
      require(eventPage.total() == 0 && eventPage.ids().isEmpty(),
          "[" + tzId + "] 损坏时间条目应 fail-closed 且分页 total==0，实际: " + eventPage);

      for (long orderId : List.of(8201L, 8202L, 8203L)) {
        var claim = featureDb.claimToInventory(characterId, orderId, CATEGORY_EVENT);
        require("NO_ITEM".equals(claim.code()) && claim.changes().isEmpty(),
            "[" + tzId + "] 损坏时间条目 " + orderId + " 必须 fail-closed 拒领，实际: " + claim);
        require("STORED".equals(storageStatus(db, orderId)),
            "[" + tzId + "] 拒领后条目 " + orderId + " 状态应保持 STORED");
      }
      require(featureDb.inventory(characterId).isEmpty(),
          "[" + tzId + "] 损坏时间条目拒领后背包必须为空");
    }
  }

  private static void verifyPurchaseTabEventExpiryFilter(Path dbPath, String tzId) throws Exception {
    try (var db = new Database(dbPath.toString())) {
      seedBaseSchema(db);
      var featureDb = new FeatureDb(db);
      long characterId = 404L;
      Instant now = Instant.now();
      String bought25hAgo = SQLITE_UTC_FMT.format(now.minus(Duration.ofHours(25)));
      String bought20hAgo = SQLITE_UTC_FMT.format(now.minus(Duration.ofHours(20)));
      try (var conn = db.open(); var sql = conn.createStatement()) {
        sql.execute("INSERT INTO game_character VALUES(404,2)");
        sql.execute("""
            INSERT INTO cash_product(product_id,category,expire_product)
            VALUES('P_EVT_1D','EVENT',1),('P_NORMAL','NORMAL',1)
            """);
      }
      // PROBE-3 scenario: PURCHASE tab with expired category='EVENT' product -> must not appear in ACCOUNT page
      insertStorageRow(db, 8301L, characterId, "P_EVT_1D", bought25hAgo, "PURCHASE", 0, 1, "");

      PageSnapshot expiredOnlyPage = queryPage(featureDb, characterId, "ACCOUNT");
      require(expiredOnlyPage.total() == 0 && expiredOnlyPage.ids().isEmpty(),
          "[" + tzId + "] PURCHASE 页签已过期 EVENT 商品在 ACCOUNT 分页应为 total==0，实际: "
              + expiredOnlyPage);

      var ghostClaim = featureDb.claimToInventory(characterId, 8301L, CATEGORY_ACCOUNT);
      require("NO_ITEM".equals(ghostClaim.code()) && ghostClaim.changes().isEmpty(),
          "[" + tzId + "] PURCHASE 页签已过期 EVENT 商品领取应返回 NO_ITEM，实际: " + ghostClaim);

      // Add a valid 20h EVENT item and a NORMAL item on PURCHASE tab -> both must be visible and claimable
      insertStorageRow(db, 8302L, characterId, "P_EVT_1D", bought20hAgo, "PURCHASE", 1, 1, "");
      insertStorageRow(db, 8303L, characterId, "P_NORMAL", bought25hAgo, "PURCHASE", 2, 1, "");

      PageSnapshot mixedPage = queryPage(featureDb, characterId, "ACCOUNT");
      require(mixedPage.total() == 2 && mixedPage.ids().equals(List.of(8302L, 8303L)),
          "[" + tzId + "] ACCOUNT 分页应仅过滤过期 EVENT 商品并保留有效项，实际: " + mixedPage);
      require("OK".equals(featureDb.claimToInventory(characterId, 8302L, CATEGORY_ACCOUNT).code()),
          "[" + tzId + "] PURCHASE 页签 20h 未过期 EVENT 商品应正常领取");
      require("OK".equals(featureDb.claimToInventory(characterId, 8303L, CATEGORY_ACCOUNT).code()),
          "[" + tzId + "] PURCHASE 页签非 EVENT 商品应正常领取");
    }
  }

  private record PageSnapshot(int total, List<Long> ids) {}

  @SuppressWarnings("unchecked")
  private static PageSnapshot queryPage(FeatureDb featureDb, long characterId, String tabName)
      throws Exception {
    Class<?> storeClass = Class.forName("org.jfzr.feature.InventoryStorageStore");
    Class<?> tabClass = Class.forName("org.jfzr.feature.StorageTab");
    Object tab = Enum.valueOf((Class<Enum>) tabClass, tabName);
    Method pageMethod = storeClass.getDeclaredMethod(
        "page", FeatureDb.class, long.class, tabClass, long.class, int.class);
    pageMethod.setAccessible(true);
    Object page = pageMethod.invoke(null, featureDb, characterId, tab, 0L, 50);
    Method entriesMethod = page.getClass().getDeclaredMethod("entries");
    entriesMethod.setAccessible(true);
    List<FeatureDb.StorageRow> rows = (List<FeatureDb.StorageRow>) entriesMethod.invoke(page);
    Method totalMethod = page.getClass().getDeclaredMethod("total");
    totalMethod.setAccessible(true);
    int total = (Integer) totalMethod.invoke(page);
    List<Long> ids = rows.stream().map(FeatureDb.StorageRow::id).toList();
    require(total == ids.size(), "分页 total 应与返回条目数一致: total=" + total + " ids=" + ids);
    return new PageSnapshot(total, ids);
  }

  private static void insertStorageRow(
      Database db, long id, long characterId, String productId, String purchasedAt,
      String tab, int slotIndex, int stackCount, String expireAt) throws SQLException {
    String sql = """
        INSERT INTO character_cash_storage(
          id,character_id,item_row_id,item_id,product_id,status,purchased_at,claimed_at,
          tab,slot_index,stack_count,expire_at)
        VALUES(?,?,1,'EventBox',?,'STORED',?,NULL,?,?,?,?)
        """;
    try (var conn = db.open(); PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setLong(1, id);
      stmt.setLong(2, characterId);
      stmt.setString(3, productId);
      stmt.setString(4, purchasedAt);
      stmt.setString(5, tab);
      stmt.setInt(6, slotIndex);
      stmt.setInt(7, stackCount);
      stmt.setString(8, expireAt);
      stmt.executeUpdate();
    }
  }

  private static void seedBaseSchema(Database db) throws SQLException {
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
      sql.execute("CREATE TABLE cash_product(product_id TEXT PRIMARY KEY,category TEXT,expire_product INT)");
      sql.execute("""
          CREATE TABLE character_inventory(
            id INTEGER PRIMARY KEY,character_id INT,slot_key INT,slot_index INT,
            item_serial INT,item_serial_hi INT,item_id TEXT,item_row_id INT,grade TEXT,
            durability REAL,stack_count INT,equipped INT,tab INT,option_choice TEXT,
            UNIQUE(character_id,tab,slot_index))
          """);
      sql.execute("""
          CREATE TABLE character_cash_storage(
            id INTEGER PRIMARY KEY,character_id INT,item_row_id INT,item_id TEXT,product_id TEXT,
            status TEXT,purchased_at TEXT,claimed_at TEXT,tab TEXT,slot_index INT,stack_count INT,
            expire_at TEXT)
          """);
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
