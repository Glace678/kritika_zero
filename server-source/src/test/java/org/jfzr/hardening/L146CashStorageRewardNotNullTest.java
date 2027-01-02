// 【模块职责】验证商城无单据发货（grantStorageRewardInTx / grantCustomPackageItemsInTx）在 purchase_log_id NOT NULL 约束下稳定落盘，且与撤单退款隔离。
// 【上游入口与下游输出】在隔离临时 SQLite 上驱动 FeatureDb.soloPurchase、CashShopStore 发货方法与 P12WaveRouter 0x5706 撤单。
// 【线程模型与不变量】各场景独占临时库；无论 soloPurchase 与 grantStorageRewardInTx 谁先执行，purchase_log_id 列均为 NOT NULL DEFAULT 0，奖励行写入 0 且撤单必拒。
// 【安全修改指南（供人类与轻量 AI 阅读）】以 java -ea org.jfzr.hardening.L146CashStorageRewardNotNullTest 运行，不触碰正式存档。
package org.jfzr.hardening;

import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.feature.FeatureDb;
import org.jfzr.feature.FeatureService;
import org.jfzr.feature.P12EconomyService;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.session.Session;

public final class L146CashStorageRewardNotNullTest {
  private static final long ACCOUNT_ID = 1L;
  private static final int CHAR_ID = 101;
  private static final String PRODUCT_ID = "l146_notnull_prod";
  private static int assertions;

  private L146CashStorageRewardNotNullTest() {}

  private static void check(boolean cond, String label) {
    assertions++;
    if (!cond) {
      throw new AssertionError("L146CashStorageRewardNotNullTest failed: " + label);
    }
  }

  private static Session makeSession() {
    Session s = new Session("l146-notnull-" + CHAR_ID, null, null);
    s.characterId(CHAR_ID);
    s.accountId(ACCOUNT_ID);
    s.playerSerial(CHAR_ID * 10);
    s.account("L146NotNullTester");
    return s;
  }

  private static void exec(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static long queryLong(Database db, String sql, Object... args) throws Exception {
    try (Connection conn = db.open(); PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : -1L;
      }
    }
  }

  private static String queryString(Database db, String sql, Object... args) throws Exception {
    try (Connection conn = db.open(); PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getString(1) : null;
      }
    }
  }

  private static void assertPurchaseLogIdColumnNotNullDefaultZero(Database db, String label)
      throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery("PRAGMA table_info(character_cash_storage)")) {
      boolean found = false;
      while (rs.next()) {
        if ("purchase_log_id".equalsIgnoreCase(rs.getString("name"))) {
          found = true;
          check(rs.getInt("notnull") == 1, label + ": purchase_log_id must be NOT NULL");
          check("0".equals(rs.getString("dflt_value")), label + ": purchase_log_id default must be 0");
        }
      }
      check(found, label + ": purchase_log_id column must exist");
    }
  }

  private static void invokeGrantStorageReward(
      Database db, long characterId, long fallbackRowId, String itemId, String productId, int qty)
      throws Exception {
    Class<?> storeClass = Class.forName("org.jfzr.feature.CashShopStore");
    Method method =
        storeClass.getDeclaredMethod(
            "grantStorageRewardInTx",
            Connection.class,
            long.class,
            long.class,
            String.class,
            String.class,
            int.class);
    method.setAccessible(true);
    try (Connection conn = db.open()) {
      method.invoke(null, conn, characterId, fallbackRowId, itemId, productId, qty);
    } catch (InvocationTargetException ex) {
      Throwable cause = ex.getCause();
      if (cause instanceof Exception e) {
        throw e;
      }
      throw ex;
    }
  }

  private static void invokeGrantCustomPackageItems(
      Database db, int characterId, long parentOid, long itemOid, String itemId, int qty)
      throws Exception {
    Class<?> storeClass = Class.forName("org.jfzr.feature.CashShopStore");
    Class<?> itemClass = Class.forName("org.jfzr.feature.CashShopStore$CustomPackageItem");
    Constructor<?> ctor = itemClass.getDeclaredConstructor(long.class, String.class, int.class);
    ctor.setAccessible(true);
    Object item = ctor.newInstance(itemOid, itemId, qty);
    Method method =
        storeClass.getDeclaredMethod(
            "grantCustomPackageItemsInTx", Connection.class, int.class, long.class, List.class);
    method.setAccessible(true);
    try (Connection conn = db.open()) {
      method.invoke(null, conn, characterId, parentOid, List.of(item));
    } catch (InvocationTargetException ex) {
      Throwable cause = ex.getCause();
      if (cause instanceof Exception e) {
        throw e;
      }
      throw ex;
    }
  }

  private static int dispatchCancel(Database db, Session actor, long storageId) {
    List<Packet> sink = new ArrayList<>();
    byte[] body = new PacketWriter().u64(storageId).toByteArray();
    P12WaveRouter.dispatch(
        db, actor, new Packet(P12EconomyService.OP_CASHSHOP_CANCEL_PURCHASE, body), sink::add);
    check(!sink.isEmpty(), "0x5706 emitted a reply packet");
    Map<String, Object> decoded =
        P12BinaryWireCodec.decodeReply(
            P12BinaryWireCodec.route(P12EconomyService.OP_CASHSHOP_CANCEL_PURCHASE),
            sink.get(0).body());
    return ((Number) decoded.get("Result")).intValue();
  }

  private static void seedSchema(Database db) throws Exception {
    exec(db, "CREATE TABLE account(id INTEGER PRIMARY KEY, login TEXT UNIQUE,"
        + " cash_point INTEGER NOT NULL DEFAULT 0, bound_cash_point INTEGER NOT NULL DEFAULT 0,"
        + " banned INTEGER NOT NULL DEFAULT 0)");
    exec(db, "CREATE TABLE game_character(id INTEGER PRIMARY KEY, account_id INTEGER,"
        + " name TEXT, class_id INTEGER NOT NULL DEFAULT 1, level INTEGER NOT NULL DEFAULT 70,"
        + " gold INTEGER NOT NULL DEFAULT 0, dia INTEGER NOT NULL DEFAULT 0,"
        + " delete_at TEXT, updated_at TEXT)");
    exec(db, "CREATE TABLE cash_product(id INTEGER PRIMARY KEY AUTOINCREMENT,"
        + " product_id TEXT NOT NULL UNIQUE, source TEXT NOT NULL DEFAULT 'CashOptionTable',"
        + " cash_option_id TEXT, item_row_id INTEGER NOT NULL DEFAULT 0, item_id TEXT DEFAULT '',"
        + " oid_product INTEGER NOT NULL DEFAULT 0, product_name TEXT DEFAULT '',"
        + " category TEXT NOT NULL DEFAULT 'CONSUME', sub_category TEXT NOT NULL DEFAULT '',"
        + " item_count INTEGER NOT NULL DEFAULT 1, price_point INTEGER NOT NULL DEFAULT 1,"
        + " discount_price INTEGER NOT NULL DEFAULT 0, on_shelf INTEGER NOT NULL DEFAULT 1,"
        + " purchase_limit INTEGER NOT NULL DEFAULT 0, featured INTEGER NOT NULL DEFAULT 0,"
        + " memo TEXT DEFAULT '', sort INTEGER NOT NULL DEFAULT 0,"
        + " usable_class INTEGER NOT NULL DEFAULT 0, category_id INTEGER NOT NULL DEFAULT 0,"
        + " expire_product INTEGER NOT NULL DEFAULT 0, kpoint_limit INTEGER NOT NULL DEFAULT 0,"
        + " account_max_quantity INTEGER NOT NULL DEFAULT 0,"
        + " purchase_interval INTEGER NOT NULL DEFAULT 0,"
        + " sale_period_start TEXT DEFAULT '', sale_period_end TEXT DEFAULT '',"
        + " is_refundable INTEGER NOT NULL DEFAULT 1, is_presentable INTEGER NOT NULL DEFAULT 0,"
        + " is_cash_usable INTEGER NOT NULL DEFAULT 1, is_kpoint_usable INTEGER NOT NULL DEFAULT 0,"
        + " is_mileage_usable INTEGER NOT NULL DEFAULT 0, is_gold_usable INTEGER NOT NULL DEFAULT 0,"
        + " is_relation_sort_desc INTEGER NOT NULL DEFAULT 0,"
        + " product_type INTEGER NOT NULL DEFAULT 1, product_tag INTEGER NOT NULL DEFAULT 0,"
        + " limit_product_count INTEGER NOT NULL DEFAULT 0, sold_count INTEGER NOT NULL DEFAULT 0,"
        + " order_category INTEGER NOT NULL DEFAULT 0, limit_week TEXT DEFAULT '',"
        + " limit_time TEXT DEFAULT '', is_buyable_vip INTEGER NOT NULL DEFAULT 0,"
        + " is_new INTEGER NOT NULL DEFAULT 0)");
    exec(db, "CREATE TABLE inventory_tab_map(tab_value INTEGER PRIMARY KEY, scope TEXT, code TEXT)");
    exec(db, "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, Name_cn TEXT,"
        + " InventoryTab TEXT, IconPath TEXT, IconPathByGrade_value TEXT, EquipInfo_EquipPart TEXT)");
    exec(db, "CREATE TABLE character_cash_storage(id INTEGER PRIMARY KEY AUTOINCREMENT,"
        + " character_id INTEGER NOT NULL, item_row_id INTEGER NOT NULL, item_id TEXT,"
        + " product_id TEXT, status TEXT NOT NULL DEFAULT 'STORED',"
        + " purchased_at TEXT DEFAULT CURRENT_TIMESTAMP, claimed_at TEXT,"
        + " tab TEXT NOT NULL DEFAULT 'PURCHASE', slot_index INTEGER NOT NULL DEFAULT -1,"
        + " stack_count INTEGER NOT NULL DEFAULT 1)");
    exec(db, "CREATE TABLE cash_purchase_log(id INTEGER PRIMARY KEY AUTOINCREMENT,"
        + " account_id INTEGER, character_id INTEGER, product_id TEXT,"
        + " price_point INTEGER, cash_point_after INTEGER, result TEXT,"
        + " at TEXT DEFAULT CURRENT_TIMESTAMP)");
    exec(db, "INSERT INTO account(id,login,cash_point,bound_cash_point,banned)"
        + " VALUES(" + ACCOUNT_ID + ",'L146NotNullTester',1000,0,0)");
    exec(db, "INSERT INTO game_character(id,account_id,name,class_id,level,gold,dia,delete_at,updated_at)"
        + " VALUES(" + CHAR_ID + "," + ACCOUNT_ID + ",'L146Hero',1,70,0,0,NULL,'now')");
    exec(db, "INSERT INTO cash_product(product_id,oid_product,item_row_id,item_id,category,"
        + "price_point,on_shelf,is_cash_usable,is_refundable,item_count)"
        + " VALUES('" + PRODUCT_ID + "',51001,2001,'ITEM_BASE','CONSUME',100,1,1,1,1)");
  }

  private static Database openTempDb(Path dbPath) {
    Properties props = new Properties();
    props.setProperty("singleplayer.rebalance.enabled", "true");
    return new Database(dbPath.toString(), SoloBalance.from(props));
  }

  private static void cleanupDb(Database db, Path dbPath, Path dir) throws Exception {
    P12WaveRouter.shutdownBatchEngine(db);
    P12EconomyService.clearArbitrageCache(db);
    db.close();
    Files.deleteIfExists(dbPath);
    Files.deleteIfExists(Path.of(dbPath + "-wal"));
    Files.deleteIfExists(Path.of(dbPath + "-shm"));
    Files.deleteIfExists(dir);
  }

  private static void testCase1And3SoloFirstThenRewardAndCancelGuard() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-l146-notnull-c1-");
    Path dbPath = dir.resolve("c1.db");
    Database db = openTempDb(dbPath);
    try {
      seedSchema(db);
      FeatureDb featureDb = new FeatureDb(db);

      FeatureService.Result buy = featureDb.soloPurchase(ACCOUNT_ID, CHAR_ID, PRODUCT_ID);
      check(buy.ok() && buy.cashAfter() == 900, "case1 soloPurchase succeeds");
      assertPurchaseLogIdColumnNotNullDefaultZero(db, "case1 after soloPurchase");

      invokeGrantStorageReward(db, CHAR_ID, 2002L, "ITEM_REWARD", PRODUCT_ID, 1);
      long rewardStorageId = queryLong(
          db, "SELECT id FROM character_cash_storage WHERE item_id = 'ITEM_REWARD'");
      check(rewardStorageId > 0L, "case1 grantStorageRewardInTx persisted row");
      check(queryLong(
              db,
              "SELECT COUNT(*) FROM character_cash_storage"
                  + " WHERE id = ? AND purchase_log_id IS NOT NULL AND purchase_log_id = 0",
              rewardStorageId) == 1L,
          "case1 grantStorageRewardInTx wrote non-null purchase_log_id = 0");

      invokeGrantCustomPackageItems(db, CHAR_ID, 77001L, 77002L, "ITEM_CUSTOM_PKG", 3);
      long customPkgStorageId = queryLong(
          db, "SELECT id FROM character_cash_storage WHERE item_id = 'ITEM_CUSTOM_PKG'");
      check(customPkgStorageId > 0L, "case1 grantCustomPackageItemsInTx persisted row");
      check(queryLong(
              db,
              "SELECT COUNT(*) FROM character_cash_storage"
                  + " WHERE id = ? AND purchase_log_id IS NOT NULL AND purchase_log_id = 0",
              customPkgStorageId) == 1L,
          "case1 grantCustomPackageItemsInTx wrote non-null purchase_log_id = 0");

      Session actor = makeSession();
      int cancelReward = dispatchCancel(db, actor, rewardStorageId);
      check(cancelReward == 1, "case3 cancelPurchase rejects grantStorageRewardInTx row");
      check("STORED".equals(queryString(
              db, "SELECT status FROM character_cash_storage WHERE id = ?", rewardStorageId)),
          "case3 reward row remains STORED after rejected cancel");
      check(queryLong(db, "SELECT cash_point FROM account WHERE id = ?", ACCOUNT_ID) == 900L,
          "case3 rejected cancel leaves cash_point unchanged at 900");
    } finally {
      cleanupDb(db, dbPath, dir);
    }
  }

  private static void testCase2RewardFirstThenSoloPurchase() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-l146-notnull-c2-");
    Path dbPath = dir.resolve("c2.db");
    Database db = openTempDb(dbPath);
    try {
      seedSchema(db);
      invokeGrantStorageReward(db, CHAR_ID, 3001L, "ITEM_FIRST", "coupon:3001", 2);
      assertPurchaseLogIdColumnNotNullDefaultZero(db, "case2 after grantStorageRewardInTx");

      long rewardId = queryLong(
          db, "SELECT id FROM character_cash_storage WHERE item_id = 'ITEM_FIRST'");
      check(rewardId > 0L, "case2 grantStorageRewardInTx persisted row before soloPurchase");
      check(queryLong(
              db,
              "SELECT COUNT(*) FROM character_cash_storage"
                  + " WHERE id = ? AND purchase_log_id IS NOT NULL AND purchase_log_id = 0",
              rewardId) == 1L,
          "case2 reward row has non-null purchase_log_id = 0");

      FeatureDb featureDb = new FeatureDb(db);
      FeatureService.Result buy = featureDb.soloPurchase(ACCOUNT_ID, CHAR_ID, PRODUCT_ID);
      check(buy.ok() && buy.cashAfter() == 900, "case2 soloPurchase succeeds after reward grant");

      long purchasedLogId = queryLong(
          db, "SELECT purchase_log_id FROM character_cash_storage WHERE item_id = 'ITEM_BASE'");
      check(purchasedLogId > 0L, "case2 soloPurchase row binds positive purchase_log_id");
    } finally {
      cleanupDb(db, dbPath, dir);
    }
  }

  public static void main(String[] args) throws Exception {
    testCase1And3SoloFirstThenRewardAndCancelGuard();
    testCase2RewardFirstThenSoloPurchase();
    System.out.printf("{\"l146CashStorageRewardNotNullAssertions\":%d,\"status\":\"PASS\"}%n", assertions);
  }
}
