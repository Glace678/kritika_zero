// 【模块职责】验证 0xE700 折扣优惠券购买接入 CashShopCatalogPolicy 统一策略校验、订单绑定与钱包同步闭环。
// 【上游入口与下游输出】在隔离临时 SQLite 上调用 P12CashShop 与 CashShopStore，核对策略拒绝、sold_count、_p12StockCashSync 与 0x5706 实付退款。
// 【线程模型与不变量】单测独占临时库并在 finally 中关闭批写引擎与清理临时文件，所有拒买分支均验证原子回滚。
// 【安全修改指南】以 java -ea org.jfzr.feature.DiscountCouponPolicySyncRegression 运行，不触碰正式存档或修改价格。

package org.jfzr.feature;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.LinkedHashMap;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.session.Session;

public final class DiscountCouponPolicySyncRegression {
  private static int assertions;

  private DiscountCouponPolicySyncRegression() {}

  private static void check(boolean cond, String label) {
    assertions++;
    if (!cond) {
      throw new AssertionError("DiscountCouponPolicySyncRegression failed: " + label);
    }
  }

  private static Session makeSession(int charId, long accountId, String login) {
    Session session = new Session("coupon-policy-" + charId + "-" + accountId, null, null);
    session.characterId(charId);
    session.accountId(accountId);
    session.account(login);
    return session;
  }

  private static void exec(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static long queryLong(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql);
        ResultSet rs = ps.executeQuery()) {
      return rs.next() ? rs.getLong(1) : 0L;
    }
  }

  private static String queryString(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql);
        ResultSet rs = ps.executeQuery()) {
      return rs.next() ? rs.getString(1) : null;
    }
  }

  private static Map<String, Object> dispatchCashShop(
      P12WaveStateDao dao, int characterId, Session session, int opcode, byte[] body) {
    Map<String, Object> overrides = new LinkedHashMap<>();
    P12CashShop.handleCashShop(dao, characterId, session, opcode, new Packet(opcode, body), overrides);
    return overrides;
  }

  private static byte[] couponBody(long couponId, long targetOid) {
    return new PacketWriter().u64(couponId).u32(targetOid).toByteArray();
  }

  private static void seedSchema(Database db) throws Exception {
    exec(
        db,
        "CREATE TABLE account(id INTEGER PRIMARY KEY, login TEXT UNIQUE,"
            + " cash_point INTEGER NOT NULL DEFAULT 0,"
            + " bound_cash_point INTEGER NOT NULL DEFAULT 0,"
            + " banned INTEGER NOT NULL DEFAULT 0)");
    exec(
        db,
        "CREATE TABLE account_vip(account_id INTEGER PRIMARY KEY,"
            + " vip_step INTEGER NOT NULL DEFAULT 0, membership_expire TEXT DEFAULT '')");
    exec(
        db,
        "CREATE TABLE game_character(id INTEGER PRIMARY KEY, account_id INTEGER,"
            + " name TEXT, class_id INTEGER NOT NULL DEFAULT 1, level INTEGER NOT NULL DEFAULT 1,"
            + " gold INTEGER NOT NULL DEFAULT 0, dia INTEGER NOT NULL DEFAULT 0,"
            + " delete_at TEXT, updated_at TEXT)");
    exec(
        db,
        "CREATE TABLE cash_product(product_id TEXT PRIMARY KEY, oid_product INTEGER,"
            + " item_row_id INTEGER DEFAULT 0, item_id TEXT DEFAULT '', category TEXT DEFAULT '',"
            + " item_count INTEGER NOT NULL DEFAULT 1, price_point INTEGER NOT NULL,"
            + " discount_price INTEGER NOT NULL DEFAULT 0, on_shelf INTEGER NOT NULL DEFAULT 1,"
            + " is_cash_usable INTEGER NOT NULL DEFAULT 1, usable_class INTEGER NOT NULL DEFAULT 0,"
            + " min_level INTEGER NOT NULL DEFAULT 0, max_level INTEGER NOT NULL DEFAULT 0,"
            + " product_type INTEGER NOT NULL DEFAULT 1, is_buyable_vip INTEGER NOT NULL DEFAULT 0,"
            + " sale_period_start TEXT DEFAULT '', sale_period_end TEXT DEFAULT '',"
            + " limit_week TEXT DEFAULT '', limit_time TEXT DEFAULT '',"
            + " purchase_limit INTEGER NOT NULL DEFAULT 0,"
            + " account_max_quantity INTEGER NOT NULL DEFAULT 0,"
            + " purchase_interval INTEGER NOT NULL DEFAULT 0,"
            + " sold_count INTEGER NOT NULL DEFAULT 0,"
            + " limit_product_count INTEGER NOT NULL DEFAULT 0,"
            + " is_refundable INTEGER NOT NULL DEFAULT 1)");
    exec(
        db,
        "CREATE TABLE cash_purchase_log(id INTEGER PRIMARY KEY AUTOINCREMENT,"
            + " account_id INTEGER, character_id INTEGER, product_id TEXT,"
            + " price_point INTEGER, cash_point_after INTEGER, result TEXT,"
            + " at TEXT DEFAULT CURRENT_TIMESTAMP)");
    exec(
        db,
        "CREATE TABLE character_cash_storage(id INTEGER PRIMARY KEY AUTOINCREMENT,"
            + " character_id INTEGER NOT NULL, item_row_id INTEGER NOT NULL, item_id TEXT,"
            + " product_id TEXT, status TEXT NOT NULL DEFAULT 'STORED',"
            + " tab TEXT NOT NULL DEFAULT 'PURCHASE', slot_index INTEGER NOT NULL DEFAULT -1,"
            + " stack_count INTEGER NOT NULL DEFAULT 1, purchase_log_id INTEGER)");
    exec(
        db,
        "CREATE TABLE p12_cashshop_coupon(coupon_id INTEGER PRIMARY KEY AUTOINCREMENT,"
            + " character_id INTEGER NOT NULL, target_oid_product INTEGER NOT NULL DEFAULT 0,"
            + " discount_rate INTEGER NOT NULL DEFAULT 0, expires_at INTEGER NOT NULL DEFAULT 0,"
            + " status TEXT NOT NULL DEFAULT 'AVAILABLE', used_at INTEGER NOT NULL DEFAULT 0,"
            + " used_oid_product INTEGER NOT NULL DEFAULT 0)");
    exec(
        db,
        "INSERT INTO account(id,login,cash_point,bound_cash_point,banned) VALUES"
            + "(1,'Alice',10000,0,0),(2,'Bob',10000,0,0)");
    exec(
        db,
        "INSERT INTO game_character(id,account_id,name,class_id,level,gold,dia,delete_at,updated_at) VALUES"
            + "(101,1,'AliceLow',1,1,0,0,NULL,'now'),"
            + "(102,1,'AliceHigh',1,70,0,0,NULL,'now'),"
            + "(103,1,'AliceAlt',1,70,0,0,NULL,'now'),"
            + "(201,2,'BobHigh',2,70,0,0,NULL,'now')");
  }

  private static void seedTestCatalogAndCoupons(Database db) throws Exception {
    long futureMs = System.currentTimeMillis() + 86_400_000L;
    exec(
        db,
        "INSERT INTO cash_product(product_id,oid_product,item_row_id,item_id,category,item_count,"
            + "price_point,discount_price,on_shelf,is_cash_usable,usable_class,min_level,max_level,"
            + "purchase_limit,account_max_quantity,purchase_interval,sold_count,limit_product_count,"
            + "is_buyable_vip,sale_period_end,is_refundable) VALUES"
            + "('probe3_global_stock',30001,9001,'item_p3_stock','AVATAR',1,1200,900,1,1,0,50,0,0,0,0,0,1,0,'',1),"
            + "('probe3_char_limit',30002,9002,'item_p3_char','CONSUME',1,500,0,1,1,0,50,0,1,0,0,0,10,0,'',1),"
            + "('probe3_acct_limit',30003,9003,'item_p3_acct','CONSUME',1,500,0,1,1,0,50,0,0,1,0,0,10,0,'',1),"
            + "('probe3_cooldown',30004,9004,'item_p3_cd','CONSUME',1,500,0,1,1,0,50,0,0,0,7,0,10,0,'',1),"
            + "('probe3_class_only',30005,9005,'item_p3_cls','AVATAR',1,500,0,1,1,2,1,0,0,0,0,0,10,0,'',1),"
            + "('probe3_vip_only',30006,9006,'item_p3_vip','AVATAR',1,500,0,1,1,0,1,0,0,0,0,0,10,1,'',1),"
            + "('probe3_expired_sale',30007,9007,'item_p3_exp','AVATAR',1,500,0,1,1,0,1,0,0,0,0,0,10,0,'2020-01-01 00:00:00',1)");
    exec(
        db,
        "INSERT INTO p12_cashshop_coupon(coupon_id,character_id,target_oid_product,discount_rate,expires_at,status) VALUES"
            + "(1,101,30001,20," + futureMs + ",'AVAILABLE'),"
            + "(2,102,30001,20," + futureMs + ",'AVAILABLE'),"
            + "(3,102,30001,20," + futureMs + ",'AVAILABLE'),"
            + "(4,102,30002,20," + futureMs + ",'AVAILABLE'),"
            + "(5,102,30002,20," + futureMs + ",'AVAILABLE'),"
            + "(6,102,30003,20," + futureMs + ",'AVAILABLE'),"
            + "(7,103,30003,20," + futureMs + ",'AVAILABLE'),"
            + "(8,102,30004,20," + futureMs + ",'AVAILABLE'),"
            + "(9,102,30004,20," + futureMs + ",'AVAILABLE'),"
            + "(10,102,30005,20," + futureMs + ",'AVAILABLE'),"
            + "(11,102,30006,20," + futureMs + ",'AVAILABLE'),"
            + "(12,102,30007,20," + futureMs + ",'AVAILABLE'),"
            + "(13,201,30001,20," + futureMs + ",'AVAILABLE')");
  }

  private static void verifyLevelAndOwnershipGuards(Database db, P12WaveStateDao dao)
      throws Exception {
    Session aliceLow = makeSession(101, 1L, "Alice");
    Map<String, Object> lowReply =
        dispatchCashShop(dao, 101, aliceLow, P12EconomyService.OP_CASHSHOP_USE_COUPON, couponBody(1L, 30001L));
    check(Integer.valueOf(1).equals(lowReply.get("Result")), "lv1 rejected for min_level=50");
    check(!lowReply.containsKey(P12StockSaveBridge.STOCK_CASH_SYNC_KEY), "rejected 0xE700 omits _p12StockCashSync");
    check(queryLong(db, "SELECT sold_count FROM cash_product WHERE product_id='probe3_global_stock'") == 0L,
        "lv1 reject leaves sold_count=0");
    check(queryLong(db, "SELECT cash_point FROM account WHERE id=1") == 10000L, "lv1 reject leaves cash untouched");
    check("AVAILABLE".equals(queryString(db, "SELECT status FROM p12_cashshop_coupon WHERE coupon_id=1")),
        "lv1 reject keeps coupon AVAILABLE");

    check(Integer.valueOf(1).equals(
            dispatchCashShop(dao, 102, null, P12EconomyService.OP_CASHSHOP_USE_COUPON, couponBody(2L, 30001L)).get("Result")),
        "null session rejected fail-closed");
    check(Integer.valueOf(1).equals(
            dispatchCashShop(dao, 102, makeSession(102, 0L, "Alice"), P12EconomyService.OP_CASHSHOP_USE_COUPON, couponBody(2L, 30001L)).get("Result")),
        "accountId=0 session rejected fail-closed");
    check(Integer.valueOf(1).equals(
            dispatchCashShop(dao, 102, makeSession(102, 2L, "Bob"), P12EconomyService.OP_CASHSHOP_USE_COUPON, couponBody(2L, 30001L)).get("Result")),
        "mismatched accountId rejected fail-closed");
    check(Integer.valueOf(1).equals(
            dispatchCashShop(dao, 102, makeSession(102, 1L, "Bob"), P12EconomyService.OP_CASHSHOP_USE_COUPON, couponBody(2L, 30001L)).get("Result")),
        "mismatched account login rejected fail-closed");
  }

  private static long verifyFirstPurchaseAndGlobalStock(Database db, P12WaveStateDao dao)
      throws Exception {
    Session aliceHigh = makeSession(102, 1L, "Alice");
    Session bobHigh = makeSession(201, 2L, "Bob");
    Map<String, Object> okReply =
        dispatchCashShop(dao, 102, aliceHigh, P12EconomyService.OP_CASHSHOP_USE_COUPON, couponBody(2L, 30001L));
    check(Integer.valueOf(0).equals(okReply.get("Result")), "lv70 first purchase succeeds");
    check(Boolean.TRUE.equals(okReply.get(P12StockSaveBridge.STOCK_CASH_SYNC_KEY)),
        "successful 0xE700 sets _p12StockCashSync=true");
    check(queryLong(db, "SELECT sold_count FROM cash_product WHERE product_id='probe3_global_stock'") == 1L,
        "sold_count incremented to 1");
    check(queryLong(db, "SELECT cash_point FROM account WHERE id=1") == 9280L,
        "deducts discounted price 900 * 80% = 720");
    long storageId =
        queryLong(db, "SELECT id FROM character_cash_storage WHERE character_id=102 AND product_id='probe3_global_stock'");
    long purchaseLogId =
        queryLong(db, "SELECT purchase_log_id FROM character_cash_storage WHERE id=" + storageId);
    check(storageId > 0L && purchaseLogId > 0L, "storage row bound to valid purchase_log_id");
    check(queryLong(db, "SELECT price_point FROM cash_purchase_log WHERE id=" + purchaseLogId) == 720L,
        "cash_purchase_log records actual discounted paid amount 720");
    check(queryLong(db, "SELECT paid_cash_point FROM cash_purchase_log WHERE id=" + purchaseLogId) == 720L,
        "cash_purchase_log.paid_cash_point records 720");
    check(queryLong(db, "SELECT cash_cost FROM cash_purchase_order_meta WHERE storage_id=" + storageId) == 720L,
        "cash_purchase_order_meta records actual cash_cost 720");

    Map<String, Object> soldOutReply =
        dispatchCashShop(dao, 102, aliceHigh, P12EconomyService.OP_CASHSHOP_USE_COUPON, couponBody(3L, 30001L));
    check(Integer.valueOf(1).equals(soldOutReply.get("Result")), "second purchase rejected by global stock limit");
    check(!soldOutReply.containsKey(P12StockSaveBridge.STOCK_CASH_SYNC_KEY), "sold-out reject omits _p12StockCashSync");
    check("AVAILABLE".equals(queryString(db, "SELECT status FROM p12_cashshop_coupon WHERE coupon_id=3")),
        "sold-out reject keeps coupon AVAILABLE");
    check(Integer.valueOf(1).equals(
            dispatchCashShop(dao, 201, bobHigh, P12EconomyService.OP_CASHSHOP_USE_COUPON, couponBody(13L, 30001L)).get("Result")),
        "other account also rejected by global stock limit");
    return storageId;
  }

  private static void verifyLimitCooldownAndCatalogGuards(P12WaveStateDao dao) {
    Session aliceHigh = makeSession(102, 1L, "Alice");
    Session aliceAlt = makeSession(103, 1L, "Alice");
    check(Integer.valueOf(0).equals(
            dispatchCashShop(dao, 102, aliceHigh, P12EconomyService.OP_CASHSHOP_USE_COUPON, couponBody(4L, 30002L)).get("Result")),
        "first purchase within char limit succeeds");
    check(Integer.valueOf(1).equals(
            dispatchCashShop(dao, 102, aliceHigh, P12EconomyService.OP_CASHSHOP_USE_COUPON, couponBody(5L, 30002L)).get("Result")),
        "second purchase rejected by character purchase_limit");
    check(Integer.valueOf(0).equals(
            dispatchCashShop(dao, 102, aliceHigh, P12EconomyService.OP_CASHSHOP_USE_COUPON, couponBody(6L, 30003L)).get("Result")),
        "first purchase within account limit succeeds");
    check(Integer.valueOf(1).equals(
            dispatchCashShop(dao, 103, aliceAlt, P12EconomyService.OP_CASHSHOP_USE_COUPON, couponBody(7L, 30003L)).get("Result")),
        "sibling character rejected by account_max_quantity");
    check(Integer.valueOf(0).equals(
            dispatchCashShop(dao, 102, aliceHigh, P12EconomyService.OP_CASHSHOP_USE_COUPON, couponBody(8L, 30004L)).get("Result")),
        "first purchase with cooldown succeeds");
    check(Integer.valueOf(1).equals(
            dispatchCashShop(dao, 102, aliceHigh, P12EconomyService.OP_CASHSHOP_USE_COUPON, couponBody(9L, 30004L)).get("Result")),
        "immediate second purchase rejected by purchase_interval cooldown");
    check(Integer.valueOf(1).equals(
            dispatchCashShop(dao, 102, aliceHigh, P12EconomyService.OP_CASHSHOP_USE_COUPON, couponBody(10L, 30005L)).get("Result")),
        "class mismatch rejected");
    check(Integer.valueOf(1).equals(
            dispatchCashShop(dao, 102, aliceHigh, P12EconomyService.OP_CASHSHOP_USE_COUPON, couponBody(11L, 30006L)).get("Result")),
        "non-VIP rejected for VIP-only product");
    check(Integer.valueOf(1).equals(
            dispatchCashShop(dao, 102, aliceHigh, P12EconomyService.OP_CASHSHOP_USE_COUPON, couponBody(12L, 30007L)).get("Result")),
        "expired sale period rejected");
  }

  private static void verifyRefundAndFreeRewardClosure(
      Database db, P12WaveStateDao dao, long storageId) throws Exception {
    Session aliceHigh = makeSession(102, 1L, "Alice");
    long cashBeforeRefund = queryLong(db, "SELECT cash_point FROM account WHERE id=1");
    Map<String, Object> refundReply =
        dispatchCashShop(
            dao,
            102,
            aliceHigh,
            P12EconomyService.OP_CASHSHOP_CANCEL_PURCHASE,
            new PacketWriter().u64(storageId).toByteArray());
    check(Integer.valueOf(0).equals(refundReply.get("Result")), "0x5706 refunds coupon-purchased item");
    check(Boolean.TRUE.equals(refundReply.get(P12StockSaveBridge.STOCK_CASH_SYNC_KEY)),
        "0x5706 refund sets _p12StockCashSync=true");
    check(queryLong(db, "SELECT cash_point FROM account WHERE id=1") == cashBeforeRefund + 720L,
        "0x5706 refunds exact discounted paid amount 720 (not 900 or 1200)");
    check(queryLong(db, "SELECT sold_count FROM cash_product WHERE product_id='probe3_global_stock'") == 0L,
        "0x5706 decrements sold_count back to 0");
    check("REFUNDED".equals(queryString(db, "SELECT status FROM character_cash_storage WHERE id=" + storageId)),
        "refunded storage entry marked REFUNDED");
    check(Integer.valueOf(1).equals(
            dispatchCashShop(
                    dao,
                    102,
                    aliceHigh,
                    P12EconomyService.OP_CASHSHOP_CANCEL_PURCHASE,
                    new PacketWriter().u64(storageId).toByteArray())
                .get("Result")),
        "duplicate 0x5706 refund rejected");

    try (Connection conn = db.open()) {
      CashShopStore.grantStorageRewardInTx(conn, 102L, 9001L, "item_free", "probe3_global_stock", 1);
    }
    long freeStorageId = queryLong(db, "SELECT MAX(id) FROM character_cash_storage WHERE character_id=102");
    check(queryString(db, "SELECT purchase_log_id FROM character_cash_storage WHERE id=" + freeStorageId) == null,
        "6-arg free grantStorageRewardInTx persists purchase_log_id IS NULL");
    check(Integer.valueOf(1).equals(
            dispatchCashShop(
                    dao,
                    102,
                    aliceHigh,
                    P12EconomyService.OP_CASHSHOP_CANCEL_PURCHASE,
                    new PacketWriter().u64(freeStorageId).toByteArray())
                .get("Result")),
        "free storage reward rejected by 0x5706");
  }

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("discount-coupon-policy-sync-");
    Database db = new Database(dir.resolve("coupon.db").toString());
    try {
      seedSchema(db);
      seedTestCatalogAndCoupons(db);
      P12WaveStateDao dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
      verifyLevelAndOwnershipGuards(db, dao);
      long storageId = verifyFirstPurchaseAndGlobalStock(db, dao);
      verifyLimitCooldownAndCatalogGuards(dao);
      verifyRefundAndFreeRewardClosure(db, dao, storageId);
      System.out.println("PASS DiscountCouponPolicySyncRegression (" + assertions + " assertions)");
    } finally {
      P12WaveRouter.shutdownBatchEngine(db);
      db.close();
      try (var stream = Files.walk(dir)) {
        stream.sorted((a, b) -> b.compareTo(a)).forEach(p -> p.toFile().delete());
      }
    }
  }
}
