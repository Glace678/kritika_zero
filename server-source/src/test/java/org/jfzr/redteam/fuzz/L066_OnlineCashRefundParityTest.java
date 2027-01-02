// 【模块职责】验证在线商城落账守卫胶囊（L066_OnlineCashOrderBindingGuard）与 CashShopStore.cancelPurchase 的退货及返点对等闭环。
// 【上游入口与下游输出】在隔离临时 SQLite 库（非单机模式 SoloBalance.VANILLA）中对比基线 FeatureLedger.purchase 拒退与守卫落账后 0x5706 退货/返点撤销/返点扣回/会员续费/回滚。
// 【线程模型与不变量】所有用例独占独立临时目录并在 finally 中关闭资源与清理文件；不触碰正式存档或存量业务代码。
// 【安全修改指南（供人类与轻量 AI 阅读）】编译 server.jar 后以 java org.jfzr.redteam.fuzz.L066_OnlineCashRefundParityTest 运行验证。
package org.jfzr.redteam.fuzz;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.feature.FeatureDb;
import org.jfzr.feature.FeatureService;
import org.jfzr.feature.P12EconomyService;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.redteam.guards.L066_OnlineCashOrderBindingGuard;
import org.jfzr.redteam.guards.L066_OnlineCashOrderBindingGuard.BoundOrderReceipt;
import org.jfzr.session.Session;

/**
 * L066 在线商城落账守卫对等回归测试：
 * 1) 基线 FeatureLedger.purchase 购买可退商品后 0x5706 100% 拒退且无返点；
 * 2) 守卫落账后 0x5706 待领返点全额退货并原子撤销返点（REVOKED）；
 * 3) 守卫落账后先领 5% 返点再 0x5706 退货，自动扣回返点（CLAWBACK）并回填 rebate_settled_points；
 * 4) 会员商品仅写购买日志与 5% 返点，不插暂存箱与订单元表；
 * 5) 事务异常回滚 4 张表零残留 + 入参校验拦截。
 */
public final class L066_OnlineCashRefundParityTest {
  private static final long ACCOUNT_ID = 1L;
  private static final int CHARACTER_ID = 101;
  private static final int INITIAL_CASH = 10_000;
  private static final int PRODUCT_PRICE = 1_000;
  private static final long EXPECTED_REBATE = 50L;
  private static final long NOW_MS = 1_735_689_600_000L;
  private static final String PRODUCT_REFUNDABLE = "l066_online_avatar_1000";
  private static final String PRODUCT_MEMBERSHIP = "l066_online_vip_30d";
  private static int assertions;

  private L066_OnlineCashRefundParityTest() {}

  public static void main(String[] args) throws Exception {
    assertions = 0;
    Path tempDir = Files.createTempDirectory("l066-online-cash-parity-");
    try {
      verifyBaselineOnlinePurchaseRejectedOnCancel(tempDir.resolve("baseline.sqlite"));
      verifyGuardedOnlinePurchasePendingRebateRefund(tempDir.resolve("guarded_pending.sqlite"));
      verifyGuardedOnlinePurchaseClaimedRebateClawback(tempDir.resolve("guarded_claimed.sqlite"));
      verifyMembershipPurchaseWritesLogAndRebateOnly(tempDir.resolve("membership.sqlite"));
      verifyTransactionRollbackAndInvalidArgs(tempDir.resolve("rollback.sqlite"));
      System.out.println("PASS L066_OnlineCashRefundParityTest assertions=" + assertions);
    } finally {
      deleteRecursively(tempDir);
    }
  }

  /** 用例 1：基线 FeatureLedger.purchase 购买可退商品后，0x5706 退货被拒且无返点行。 */
  private static void verifyBaselineOnlinePurchaseRejectedOnCancel(Path dbPath) throws Exception {
    Database db = openOnlineDb(dbPath);
    try {
      seedLegacyOnlineSchema(db);
      FeatureService service = new FeatureService(new FeatureDb(db));
      FeatureService.Result bought = service.purchase(ACCOUNT_ID, CHARACTER_ID, PRODUCT_REFUNDABLE);
      check(bought.ok() && bought.cashAfter() == INITIAL_CASH - PRODUCT_PRICE,
          "baseline online purchase should debit cash_point");

      long storageId =
          queryLong(db, "SELECT id FROM character_cash_storage WHERE character_id = ? LIMIT 1",
              CHARACTER_ID);
      check(storageId > 0L, "baseline online purchase should create storage row");
      check(!tableExists(db, "cash_purchase_order_meta"),
          "baseline online purchase does not create cash_purchase_order_meta");
      check(!tableExists(db, "p12_cashshop_point_ledger"),
          "baseline online purchase does not create p12_cashshop_point_ledger");

      Session townSession = makeTownSession(CHARACTER_ID, ACCOUNT_ID, "OnlineBaseline");
      boolean refunded = dispatchCancelPurchase(db, townSession, storageId);
      check(!refunded, "baseline online order must be rejected by 0x5706 due to missing purchase_log_id");
      check(queryLong(db, "SELECT cash_point FROM account WHERE id = ?", ACCOUNT_ID)
              == INITIAL_CASH - PRODUCT_PRICE,
          "rejected baseline cancel must leave cash_point unchanged");
      check(queryLong(db, "SELECT COUNT(*) FROM p12_cashshop_point_ledger WHERE account_id = ?",
              ACCOUNT_ID) == 0L,
          "baseline online purchase must have 0 rebate ledger rows");
    } finally {
      closeDb(db);
    }
  }

  /** 用例 2：守卫落账后待领返点退货，0x5706 全额退款并将返点原子置为 REVOKED。 */
  private static void verifyGuardedOnlinePurchasePendingRebateRefund(Path dbPath) throws Exception {
    Database db = openOnlineDb(dbPath);
    try {
      seedLegacyOnlineSchema(db);
      BoundOrderReceipt receipt =
          executeGuardedOnlinePurchase(db, PRODUCT_REFUNDABLE, 9001L, "item_online_avatar", 0, 1,
              PRODUCT_PRICE, INITIAL_CASH - PRODUCT_PRICE);

      check(receipt.purchaseLogId() > 0L, "guard must return positive purchaseLogId");
      check(receipt.storageId() > 0L, "guard must return positive storageId");
      check(receipt.rebatePoints() == EXPECTED_REBATE,
          "guard must compute 5% rebate (50), got=" + receipt.rebatePoints());

      verifyBoundRowsMatch(db, receipt);

      Session townSession = makeTownSession(CHARACTER_ID, ACCOUNT_ID, "OnlinePending");
      boolean refunded = dispatchCancelPurchase(db, townSession, receipt.storageId());
      check(refunded, "guarded online order must succeed on 0x5706 cancel");

      check(queryLong(db, "SELECT cash_point FROM account WHERE id = ?", ACCOUNT_ID) == INITIAL_CASH,
          "pending rebate cancel must refund full cash_point");
      check("REFUNDED".equals(queryString(db,
              "SELECT status FROM character_cash_storage WHERE id = ?", receipt.storageId())),
          "storage row must transition to REFUNDED");
      check("REVOKED".equals(queryString(db,
              "SELECT status FROM p12_cashshop_point_ledger WHERE purchase_log_id = ?",
              receipt.purchaseLogId())),
          "pending rebate must transition to REVOKED on cancel");
      check(queryLong(db, "SELECT refund_storage_id FROM cash_purchase_log WHERE id = ?",
              receipt.purchaseLogId()) == receipt.storageId(),
          "cash_purchase_log.refund_storage_id must link back to storageId");

      P12WaveStateDao dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
      P12EconomyService.RebateClaimResult claimAfterCancel =
          P12EconomyService.claimCashShopPointRebates(dao, CHARACTER_ID);
      check(!claimAfterCancel.claimed() && claimAfterCancel.claimedPoints() == 0L,
          "revoked rebate must not be claimable after cancel");
    } finally {
      closeDb(db);
    }
  }

  /** 用例 3：守卫落账后先领 5% 返点再 0x5706 退货，净退 price - rebate，返点置 CLAWBACK。 */
  private static void verifyGuardedOnlinePurchaseClaimedRebateClawback(Path dbPath)
      throws Exception {
    Database db = openOnlineDb(dbPath);
    try {
      seedLegacyOnlineSchema(db);
      BoundOrderReceipt receipt =
          executeGuardedOnlinePurchase(db, PRODUCT_REFUNDABLE, 9001L, "item_online_avatar", 0, 1,
              PRODUCT_PRICE, INITIAL_CASH - PRODUCT_PRICE);

      P12WaveStateDao dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
      P12EconomyService.RebateClaimResult claim =
          P12EconomyService.claimCashShopPointRebates(dao, CHARACTER_ID);
      check(claim.claimed() && claim.claimedPoints() == EXPECTED_REBATE,
          "player should claim 50 pending rebate before cancel");
      check(queryLong(db, "SELECT cash_point FROM account WHERE id = ?", ACCOUNT_ID)
              == INITIAL_CASH - PRODUCT_PRICE + EXPECTED_REBATE,
          "cash_point should reflect claimed rebate before cancel");
      check("CLAIMED".equals(queryString(db,
              "SELECT status FROM p12_cashshop_point_ledger WHERE purchase_log_id = ?",
              receipt.purchaseLogId())),
          "rebate ledger status should be CLAIMED");

      Session townSession = makeTownSession(CHARACTER_ID, ACCOUNT_ID, "OnlineClaimed");
      boolean refunded = dispatchCancelPurchase(db, townSession, receipt.storageId());
      check(refunded, "cancel after claimed rebate should succeed with net clawback");

      check(queryLong(db, "SELECT cash_point FROM account WHERE id = ?", ACCOUNT_ID) == INITIAL_CASH,
          "net refund (price - rebate) must restore exact initial cash_point with zero arbitrage");
      check("CLAWBACK".equals(queryString(db,
              "SELECT status FROM p12_cashshop_point_ledger WHERE purchase_log_id = ?",
              receipt.purchaseLogId())),
          "claimed rebate must transition to CLAWBACK on cancel");
      check(queryLong(db,
              "SELECT rebate_settled_points FROM cash_purchase_order_meta WHERE storage_id = ?",
              receipt.storageId()) == EXPECTED_REBATE,
          "order_meta.rebate_settled_points must record clawed-back rebate points");
    } finally {
      closeDb(db);
    }
  }

  /** 用例 4：会员商品仅写购买日志与 5% 返点，不写入暂存箱与订单元表。 */
  private static void verifyMembershipPurchaseWritesLogAndRebateOnly(Path dbPath) throws Exception {
    Database db = openOnlineDb(dbPath);
    try {
      seedLegacyOnlineSchema(db);
      int vipPrice = 2_000;
      int cashAfter = INITIAL_CASH - vipPrice;
      BoundOrderReceipt receipt;
      try (Connection conn = db.open()) {
        conn.setAutoCommit(false);
        debitAccountCash(conn, ACCOUNT_ID, vipPrice);
        receipt =
            L066_OnlineCashOrderBindingGuard.recordMembershipPurchaseAndRebateInTx(
                conn, ACCOUNT_ID, CHARACTER_ID, PRODUCT_MEMBERSHIP, vipPrice, cashAfter, NOW_MS);
        conn.commit();
      }
      check(receipt.purchaseLogId() > 0L, "membership purchase must return positive purchaseLogId");
      check(receipt.storageId() == 0L, "membership purchase must return storageId == 0");
      check(receipt.rebatePoints() == 100L, "membership 2000 cash must accrue 100 rebate points");
      check(queryLong(db, "SELECT COUNT(*) FROM character_cash_storage") == 0L,
          "membership purchase must not insert character_cash_storage");
      check(queryLong(db, "SELECT COUNT(*) FROM cash_purchase_order_meta") == 0L,
          "membership purchase must not insert cash_purchase_order_meta");
      check(queryLong(db, "SELECT paid_cash_point FROM cash_purchase_log WHERE id = ?",
              receipt.purchaseLogId()) == vipPrice,
          "membership purchase_log must record paid_cash_point");
      check(queryLong(db, "SELECT paid_bound_cash_point FROM cash_purchase_log WHERE id = ?",
              receipt.purchaseLogId()) == 0L,
          "membership purchase_log must record paid_bound_cash_point = 0");
      check("PENDING".equals(queryString(db,
              "SELECT status FROM p12_cashshop_point_ledger WHERE purchase_log_id = ?",
              receipt.purchaseLogId())),
          "membership rebate ledger must be PENDING");
      check(queryLong(db,
              "SELECT oid_product FROM p12_cashshop_point_ledger WHERE purchase_log_id = ?",
              receipt.purchaseLogId()) == 30099L,
          "membership rebate ledger must resolve cash_product.oid_product");
    } finally {
      closeDb(db);
    }
  }

  /** 用例 5：事务异常回滚 4 张表零残留 + 非法参数拦截。 */
  private static void verifyTransactionRollbackAndInvalidArgs(Path dbPath) throws Exception {
    Database db = openOnlineDb(dbPath);
    try {
      seedLegacyOnlineSchema(db);
      try (Connection conn = db.open()) {
        L066_OnlineCashOrderBindingGuard.ensureSchema(conn);
        conn.setAutoCommit(false);
        debitAccountCash(conn, ACCOUNT_ID, PRODUCT_PRICE);
        BoundOrderReceipt receipt =
            L066_OnlineCashOrderBindingGuard.recordBoundOnlinePurchaseInTx(
                conn, ACCOUNT_ID, CHARACTER_ID, PRODUCT_REFUNDABLE, 9001L, "item_online_avatar",
                0, 1, PRODUCT_PRICE, INITIAL_CASH - PRODUCT_PRICE, NOW_MS);
        check(receipt.purchaseLogId() > 0L && receipt.storageId() > 0L,
            "pre-rollback insert should succeed inside open transaction");
        conn.rollback();
      }
      check(queryLong(db, "SELECT cash_point FROM account WHERE id = ?", ACCOUNT_ID) == INITIAL_CASH,
          "rollback must restore account.cash_point");
      check(queryLong(db, "SELECT COUNT(*) FROM cash_purchase_log") == 0L,
          "rollback must leave 0 rows in cash_purchase_log");
      check(queryLong(db, "SELECT COUNT(*) FROM character_cash_storage") == 0L,
          "rollback must leave 0 rows in character_cash_storage");
      check(queryLong(db, "SELECT COUNT(*) FROM cash_purchase_order_meta") == 0L,
          "rollback must leave 0 rows in cash_purchase_order_meta");
      check(queryLong(db, "SELECT COUNT(*) FROM p12_cashshop_point_ledger") == 0L,
          "rollback must leave 0 rows in p12_cashshop_point_ledger");

      try (Connection conn = db.open()) {
        expectRejection(
            () -> L066_OnlineCashOrderBindingGuard.recordBoundOnlinePurchaseInTx(
                null, ACCOUNT_ID, CHARACTER_ID, PRODUCT_REFUNDABLE, 9001L, "x", 0, 1, 100, 0,
                NOW_MS),
            "null connection must reject");
        expectRejection(
            () -> L066_OnlineCashOrderBindingGuard.recordBoundOnlinePurchaseInTx(
                conn, 0L, CHARACTER_ID, PRODUCT_REFUNDABLE, 9001L, "x", 0, 1, 100, 0, NOW_MS),
            "non-positive accountId must reject");
        expectRejection(
            () -> L066_OnlineCashOrderBindingGuard.recordBoundOnlinePurchaseInTx(
                conn, ACCOUNT_ID, 0L, PRODUCT_REFUNDABLE, 9001L, "x", 0, 1, 100, 0, NOW_MS),
            "non-positive characterId must reject");
        expectRejection(
            () -> L066_OnlineCashOrderBindingGuard.recordBoundOnlinePurchaseInTx(
                conn, ACCOUNT_ID, CHARACTER_ID, " ", 9001L, "x", 0, 1, 100, 0, NOW_MS),
            "blank productId must reject");
        expectRejection(
            () -> L066_OnlineCashOrderBindingGuard.recordBoundOnlinePurchaseInTx(
                conn, ACCOUNT_ID, CHARACTER_ID, PRODUCT_REFUNDABLE, 0L, "x", 0, 1, 100, 0, NOW_MS),
            "non-positive itemRowId must reject");
        expectRejection(
            () -> L066_OnlineCashOrderBindingGuard.recordBoundOnlinePurchaseInTx(
                conn, ACCOUNT_ID, CHARACTER_ID, PRODUCT_REFUNDABLE, 9001L, "x", -1, 1, 100, 0,
                NOW_MS),
            "negative slotIndex must reject");
        expectRejection(
            () -> L066_OnlineCashOrderBindingGuard.recordBoundOnlinePurchaseInTx(
                conn, ACCOUNT_ID, CHARACTER_ID, PRODUCT_REFUNDABLE, 9001L, "x", 0, 0, 100, 0,
                NOW_MS),
            "non-positive stackCount must reject");
        expectRejection(
            () -> L066_OnlineCashOrderBindingGuard.recordBoundOnlinePurchaseInTx(
                conn, ACCOUNT_ID, CHARACTER_ID, PRODUCT_REFUNDABLE, 9001L, "x", 0, 1, 0, 0, NOW_MS),
            "non-positive pricePoint must reject");
        expectRejection(
            () -> L066_OnlineCashOrderBindingGuard.recordBoundOnlinePurchaseInTx(
                conn, ACCOUNT_ID, CHARACTER_ID, PRODUCT_REFUNDABLE, 9001L, "x", 0, 1, 100, -1,
                NOW_MS),
            "negative cashAfter must reject");
      }
    } finally {
      closeDb(db);
    }
  }

  private static void verifyBoundRowsMatch(Database db, BoundOrderReceipt receipt)
      throws Exception {
    check(queryLong(db, "SELECT purchase_log_id FROM character_cash_storage WHERE id = ?",
            receipt.storageId()) == receipt.purchaseLogId(),
        "character_cash_storage.purchase_log_id must equal cash_purchase_log.id");
    check(queryLong(db, "SELECT paid_cash_point FROM cash_purchase_log WHERE id = ?",
            receipt.purchaseLogId()) == PRODUCT_PRICE,
        "cash_purchase_log.paid_cash_point must equal price");
    check(queryLong(db, "SELECT paid_bound_cash_point FROM cash_purchase_log WHERE id = ?",
            receipt.purchaseLogId()) == 0L,
        "cash_purchase_log.paid_bound_cash_point must be 0");
    check(queryLong(db, "SELECT purchase_log_id FROM cash_purchase_order_meta WHERE storage_id = ?",
            receipt.storageId()) == receipt.purchaseLogId(),
        "order_meta.purchase_log_id must match");
    check(queryLong(db, "SELECT cash_cost FROM cash_purchase_order_meta WHERE storage_id = ?",
            receipt.storageId()) == PRODUCT_PRICE,
        "order_meta.cash_cost must equal price");
    check(queryLong(db, "SELECT bound_cost FROM cash_purchase_order_meta WHERE storage_id = ?",
            receipt.storageId()) == 0L,
        "order_meta.bound_cost must be 0");
    check("PENDING".equals(queryString(db,
            "SELECT status FROM p12_cashshop_point_ledger WHERE purchase_log_id = ?",
            receipt.purchaseLogId())),
        "p12_cashshop_point_ledger row must be PENDING");
    check(queryLong(db,
            "SELECT rebate_points FROM p12_cashshop_point_ledger WHERE purchase_log_id = ?",
            receipt.purchaseLogId()) == EXPECTED_REBATE,
        "p12_cashshop_point_ledger.rebate_points must be 50");
    check(queryLong(db,
            "SELECT oid_product FROM p12_cashshop_point_ledger WHERE purchase_log_id = ?",
            receipt.purchaseLogId()) == 30001L,
        "p12_cashshop_point_ledger.oid_product must resolve from cash_product");
  }

  private static BoundOrderReceipt executeGuardedOnlinePurchase(
      Database db,
      String productId,
      long itemRowId,
      String itemId,
      int slotIndex,
      int stackCount,
      int pricePoint,
      int cashAfter)
      throws Exception {
    try (Connection conn = db.open()) {
      conn.setAutoCommit(false);
      debitAccountCash(conn, ACCOUNT_ID, pricePoint);
      BoundOrderReceipt receipt =
          L066_OnlineCashOrderBindingGuard.recordBoundOnlinePurchaseInTx(
              conn, ACCOUNT_ID, CHARACTER_ID, productId, itemRowId, itemId, slotIndex, stackCount,
              pricePoint, cashAfter, NOW_MS);
      conn.commit();
      return receipt;
    }
  }

  private static void debitAccountCash(Connection conn, long accountId, int price)
      throws Exception {
    try (PreparedStatement ps =
        conn.prepareStatement(
            "UPDATE account SET cash_point = cash_point - ? WHERE id = ? AND cash_point >= ?")) {
      ps.setInt(1, price);
      ps.setLong(2, accountId);
      ps.setInt(3, price);
      check(ps.executeUpdate() == 1, "debit account cash_point");
    }
  }

  private static boolean dispatchCancelPurchase(Database db, Session session, long storageId) {
    List<Packet> sink = new ArrayList<>();
    byte[] body = new PacketWriter().u64(storageId).toByteArray();
    P12WaveRouter.dispatch(
        db, session, new Packet(P12EconomyService.OP_CASHSHOP_CANCEL_PURCHASE, body), sink::add);
    check(!sink.isEmpty(), "0x5706 cancel must produce a reply packet");
    Packet reply = sink.get(0);
    Map<String, Object> decoded =
        P12BinaryWireCodec.decodeReply(
            P12BinaryWireCodec.route(P12EconomyService.OP_CASHSHOP_CANCEL_PURCHASE), reply.body());
    return ((Number) decoded.get("Result")).intValue() == 0;
  }

  private static Session makeTownSession(int charId, long accountId, String name) {
    Session session = new Session("l066-online-" + charId, null, null);
    session.characterId(charId);
    session.accountId(accountId);
    session.playerSerial(charId * 10);
    session.account(name);
    session.villageEntry(true);
    return session;
  }

  private static Database openOnlineDb(Path dbPath) {
    return new Database(dbPath.toString(), SoloBalance.VANILLA);
  }

  private static void closeDb(Database db) {
    P12WaveRouter.shutdownBatchEngine(db);
    P12EconomyService.clearArbitrageCache(db);
    db.close();
  }

  /**
   * 仅创建 FeatureStorageLayout 基础表结构（不含 purchase_log_id、paid_cash_point、
   * cash_purchase_order_meta、p12_cashshop_point_ledger），验证守卫在旧库上的幂等补齐能力。
   */
  private static void seedLegacyOnlineSchema(Database db) throws Exception {
    exec(db, "CREATE TABLE account(id INTEGER PRIMARY KEY, login TEXT UNIQUE,"
        + " cash_point INTEGER NOT NULL DEFAULT 0, bound_cash_point INTEGER NOT NULL DEFAULT 0,"
        + " banned INTEGER NOT NULL DEFAULT 0)");
    exec(db, "CREATE TABLE account_vip(account_id INTEGER PRIMARY KEY,"
        + " vip_point INTEGER NOT NULL DEFAULT 0, vip_step INTEGER NOT NULL DEFAULT 1,"
        + " last_daily_grant TEXT, membership_expire TEXT DEFAULT '',"
        + " updated_at TEXT DEFAULT CURRENT_TIMESTAMP)");
    exec(db, "CREATE TABLE game_character(id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL,"
        + " name TEXT NOT NULL, class_id INTEGER NOT NULL DEFAULT 1, level INTEGER NOT NULL DEFAULT 70,"
        + " gold INTEGER NOT NULL DEFAULT 0, dia INTEGER NOT NULL DEFAULT 0,"
        + " delete_at TEXT, updated_at TEXT)");
    exec(db, "CREATE TABLE character_cash_storage(id INTEGER PRIMARY KEY AUTOINCREMENT,"
        + " character_id INTEGER NOT NULL, item_row_id INTEGER NOT NULL DEFAULT 1,"
        + " item_id TEXT NOT NULL DEFAULT '', product_id TEXT NOT NULL,"
        + " status TEXT NOT NULL DEFAULT 'STORED', tab TEXT NOT NULL DEFAULT 'PURCHASE',"
        + " slot_index INTEGER NOT NULL DEFAULT -1, stack_count INTEGER NOT NULL DEFAULT 1)");
    exec(db, "CREATE TABLE cash_product(id INTEGER PRIMARY KEY AUTOINCREMENT,"
        + " product_id TEXT NOT NULL UNIQUE, source TEXT NOT NULL DEFAULT 'CashOptionTable',"
        + " cash_option_id TEXT, item_row_id INTEGER NOT NULL DEFAULT 1, item_id TEXT DEFAULT '',"
        + " oid_product INTEGER NOT NULL DEFAULT 0, product_name TEXT DEFAULT '',"
        + " category TEXT NOT NULL DEFAULT 'AVATAR', sub_category TEXT NOT NULL DEFAULT '',"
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
    exec(db, "CREATE TABLE cash_purchase_log(id INTEGER PRIMARY KEY AUTOINCREMENT,"
        + " account_id INTEGER NOT NULL, character_id INTEGER NOT NULL, product_id TEXT NOT NULL,"
        + " price_point INTEGER NOT NULL, cash_point_after INTEGER NOT NULL, result TEXT NOT NULL,"
        + " at TEXT DEFAULT CURRENT_TIMESTAMP)");
    exec(db, "INSERT INTO account(id, login, cash_point, bound_cash_point, banned) VALUES"
        + " (" + ACCOUNT_ID + ", 'online_player', " + INITIAL_CASH + ", 0, 0)");
    exec(db, "INSERT INTO game_character(id, account_id, name, class_id, level, delete_at, updated_at)"
        + " VALUES (" + CHARACTER_ID + ", " + ACCOUNT_ID + ", 'OnlineHero', 1, 70, NULL, 'now')");
    exec(db, "INSERT INTO cash_product(product_id, item_row_id, item_id, oid_product, category,"
        + " price_point, is_kpoint_usable, is_refundable, memo) VALUES"
        + " ('" + PRODUCT_REFUNDABLE + "', 9001, 'item_online_avatar', 30001, 'AVATAR', "
        + PRODUCT_PRICE + ", 0, 1, ''),"
        + " ('" + PRODUCT_MEMBERSHIP + "', 9002, 'item_vip_30d', 30099, 'MEMBERSHIP', "
        + "2000, 0, 0, '30')");
  }

  private static void exec(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static boolean tableExists(Database db, String table) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement("SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = ?")) {
      ps.setString(1, table);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static long queryLong(Database db, String sql, Object... args) throws Exception {
    try (Connection conn = db.open(); PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        check(rs.next(), "expected scalar long row for: " + sql);
        return rs.getLong(1);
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

  @FunctionalInterface
  private interface ThrowingRunnable {
    void run() throws Exception;
  }

  private static void expectRejection(ThrowingRunnable action, String message) throws Exception {
    try {
      action.run();
    } catch (BusinessRejectionException expected) {
      assertions++;
      return;
    }
    throw new AssertionError("Expected BusinessRejectionException: " + message);
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAILED: " + message);
    }
    assertions++;
  }

  private static void deleteRecursively(Path root) {
    if (root == null || !Files.exists(root)) {
      return;
    }
    try (var walk = Files.walk(root)) {
      walk.sorted((a, b) -> b.compareTo(a)).forEach(path -> {
        try {
          Files.deleteIfExists(path);
        } catch (Exception ignored) {
          // temp cleanup best effort
        }
      });
    } catch (Exception ignored) {
      // temp cleanup best effort
    }
  }
}
