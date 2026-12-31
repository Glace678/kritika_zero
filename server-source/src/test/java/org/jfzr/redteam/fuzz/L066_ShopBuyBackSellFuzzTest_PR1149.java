// 【模块职责】L066 商城购退领返利无限刷点券渗透复现与守卫拦截对比验证套件。
// 【上游入口与下游输出】在独立临时 SQLite 库上演练 0xC30D/0x5706/0x1BAD 双攻击链及边界 Fuzz，核对点券守恒与账本状态。
// 【线程模型与不变量】单测独占 /tmp 临时库并在 finally 中完整关闭连接与清理文件；挂载守卫后账号净点券增量严格 <= 0。
// 【安全修改指南（供人类与轻量 AI 阅读）】编译后以 java -ea org.jfzr.redteam.fuzz.L066_ShopBuyBackSellFuzzTest 运行，不触碰真实存档。
package org.jfzr.redteam.fuzz;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Properties;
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
import org.jfzr.redteam.guards.L066_CashShopRebateGuard;
import org.jfzr.session.Session;

/**
 * L066 红队渗透复现与防御验证套件：覆盖「购买->取消->领返利」与「购买->领返利->取消」两条攻击链，
 * 对比未挂载守卫前的 5% 净点券增发与挂载 {@link L066_CashShopRebateGuard} 后的 100% 拦截。
 */
public final class L066_ShopBuyBackSellFuzzTest_PR1149 {
  private static final long INITIAL_CASH = 10_000L;
  private static final int PRODUCT_PRICE = 1_000;
  private static final long EXPECTED_REBATE = 50L;
  private static final String PRODUCT_REFUNDABLE = "l066_avatar_1000";
  private static int assertions;

  private L066_ShopBuyBackSellFuzzTest_PR1149() {}

  public static void main(String[] args) throws Exception {
    runAll();
  }

  /** 供外部或 ShopBuyBackSellFuzzTest 联动调用的入口。 */
  public static void runAll() throws Exception {
    assertions = 0;
    Path tempDir = Files.createTempDirectory("l066-rebate-fuzz-");
    try {
      verifyExploitBeforeGuardCancelThenClaim(tempDir.resolve("exploit_a.db"));
      verifyExploitBeforeGuardClaimThenCancel(tempDir.resolve("exploit_b.db"));
      verifyGuardedCancelThenClaimBlocksArbitrage(tempDir.resolve("guarded_a.db"));
      verifyGuardedClaimThenCancelRollsBackRefund(tempDir.resolve("guarded_b.db"));
      verifyBoundaryAndMultiPurchaseFuzz(tempDir.resolve("guarded_fuzz.db"));
      System.out.println(
          "PASS L066_ShopBuyBackSellFuzzTest assertions=" + assertions);
    } finally {
      deleteDirectoryRecursively(tempDir);
    }
  }

  /** 攻击链 A（未挂载守卫基线）：购买 -> 0x5706 取消退款 -> 0x1BAD 领取返利，循环 5 轮净增 +250 点券。 */
  private static void verifyExploitBeforeGuardCancelThenClaim(Path dbPath) throws Exception {
    Database db = openIsolatedDb(dbPath);
    try {
      seedBaseSchema(db);
      FeatureDb featureDb = new FeatureDb(db);
      P12WaveStateDao dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
      Session attacker = makeSession(101, 1L, "AttackerA");

      for (int round = 1; round <= 5; round++) {
        FeatureService.Result bought = featureDb.soloPurchase(1L, 101L, PRODUCT_REFUNDABLE);
        check(bought.ok(), "baseline A round " + round + " purchase succeeds");
        long storageId = latestStoredId(db, 101);
        Map<String, Object> cancelReply =
            dispatch(db, attacker, P12EconomyService.OP_CASHSHOP_CANCEL_PURCHASE,
                new PacketWriter().u64(storageId).toByteArray());
        check(((Number) cancelReply.get("Result")).intValue() == 0,
            "baseline A round " + round + " unguarded 0x5706 cancel succeeds");

        P12EconomyService.RebateClaimResult claim =
            P12EconomyService.claimCashShopPointRebates(dao, 101);
        check(claim.claimed() && claim.claimedPoints() == EXPECTED_REBATE,
            "baseline A round " + round + " unguarded 0x1BAD claims 50 leaked rebate");
      }

      long finalCash = queryLong(db, "SELECT cash_point FROM account WHERE id = 1");
      long netGain = finalCash - INITIAL_CASH;
      check(netGain == EXPECTED_REBATE * 5L,
          "baseline A proves unguarded +250 (5% x 5) infinite cash_point exploit, got=" + netGain);
    } finally {
      closeDb(db);
    }
  }

  /** 攻击链 B（未挂载守卫基线）：购买 -> 0x1BAD 领取返利 -> 0x5706 取消退款，单轮净增 +50 点券。 */
  private static void verifyExploitBeforeGuardClaimThenCancel(Path dbPath) throws Exception {
    Database db = openIsolatedDb(dbPath);
    try {
      seedBaseSchema(db);
      FeatureDb featureDb = new FeatureDb(db);
      P12WaveStateDao dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
      Session attacker = makeSession(101, 1L, "AttackerB");

      FeatureService.Result bought = featureDb.soloPurchase(1L, 101L, PRODUCT_REFUNDABLE);
      check(bought.ok(), "baseline B purchase succeeds");
      long storageId = latestStoredId(db, 101);

      P12EconomyService.RebateClaimResult claim =
          P12EconomyService.claimCashShopPointRebates(dao, 101);
      check(claim.claimed() && claim.claimedPoints() == EXPECTED_REBATE,
          "baseline B claims 50 rebate before cancel");

      Map<String, Object> cancelReply =
          dispatch(db, attacker, P12EconomyService.OP_CASHSHOP_CANCEL_PURCHASE,
              new PacketWriter().u64(storageId).toByteArray());
      check(((Number) cancelReply.get("Result")).intValue() == 0,
          "baseline B unguarded 0x5706 still refunds full 1000 after rebate claimed");

      long netGain = queryLong(db, "SELECT cash_point FROM account WHERE id = 1") - INITIAL_CASH;
      check(netGain == EXPECTED_REBATE,
          "baseline B proves unguarded +50 net cash_point exploit, got=" + netGain);
    } finally {
      closeDb(db);
    }
  }

  /** 攻击链 A（挂载 L066 守卫后）：购买 -> 事务内带守卫取消退款 -> 0x1BAD 领返利，循环 10 轮净增严格 <= 0。 */
  private static void verifyGuardedCancelThenClaimBlocksArbitrage(Path dbPath) throws Exception {
    Database db = openIsolatedDb(dbPath);
    try {
      seedBaseSchema(db);
      FeatureDb featureDb = new FeatureDb(db);
      P12WaveStateDao dao = new P12WaveStateDao(db);

      for (int round = 1; round <= 10; round++) {
        FeatureService.Result bought = featureDb.soloPurchase(1L, 101L, PRODUCT_REFUNDABLE);
        check(bought.ok(), "guarded A round " + round + " purchase succeeds");
        long storageId = latestStoredId(db, 101);
        long purchaseLogId = latestOkPurchaseLogId(db, 1L, 101, PRODUCT_REFUNDABLE);

        boolean refunded = cancelPurchaseWithGuard(dao, 1L, 101, storageId, purchaseLogId);
        check(refunded, "guarded A round " + round + " cancel succeeds and revokes PENDING rebate");
        check("CANCELLED".equals(
                queryString(db, "SELECT status FROM p12_cashshop_point_ledger WHERE purchase_log_id = ?",
                    purchaseLogId)),
            "guarded A round " + round + " ledger transitions to CANCELLED");

        P12EconomyService.RebateClaimResult claim =
            P12EconomyService.claimCashShopPointRebates(dao, 101);
        check(!claim.claimed() && claim.claimedPoints() == 0L && claim.resultCode() == 1,
            "guarded A round " + round + " 0x1BAD claim rejected with 0 points");
      }

      long netGain = queryLong(db, "SELECT cash_point FROM account WHERE id = 1") - INITIAL_CASH;
      check(netGain <= 0L && netGain == 0L,
          "guarded A keeps net cash_point delta strictly <= 0 (exact 0), got=" + netGain);
      check(queryLong(db, "SELECT COUNT(*) FROM p12_cashshop_point_ledger WHERE status = 'CANCELLED'") == 10L,
          "guarded A records all 10 cancelled rebate rows");
    } finally {
      closeDb(db);
    }
  }

  /** 攻击链 B（挂载 L066 守卫后）：购买 -> 0x1BAD 领返利 -> 事务内带守卫取消退款，退款必须抛异常并完整回滚。 */
  private static void verifyGuardedClaimThenCancelRollsBackRefund(Path dbPath) throws Exception {
    Database db = openIsolatedDb(dbPath);
    try {
      seedBaseSchema(db);
      FeatureDb featureDb = new FeatureDb(db);
      P12WaveStateDao dao = new P12WaveStateDao(db);

      FeatureService.Result bought = featureDb.soloPurchase(1L, 101L, PRODUCT_REFUNDABLE);
      check(bought.ok(), "guarded B purchase succeeds");
      long storageId = latestStoredId(db, 101);
      long purchaseLogId = latestOkPurchaseLogId(db, 1L, 101, PRODUCT_REFUNDABLE);

      P12EconomyService.RebateClaimResult claim =
          P12EconomyService.claimCashShopPointRebates(dao, 101);
      check(claim.claimed() && claim.claimedPoints() == EXPECTED_REBATE,
          "guarded B claims 50 rebate before attempting cancel");

      long cashBeforeCancel = queryLong(db, "SELECT cash_point FROM account WHERE id = 1");
      boolean refunded = cancelPurchaseWithGuard(dao, 1L, 101, storageId, purchaseLogId);
      check(!refunded, "guarded B blocks cancel when rebate is already CLAIMED");

      check(queryLong(db, "SELECT cash_point FROM account WHERE id = 1") == cashBeforeCancel,
          "guarded B rolls back cash_point on BusinessRejectionException");
      check("STORED".equals(
              queryString(db, "SELECT status FROM character_cash_storage WHERE id = ?", storageId)),
          "guarded B rolls back character_cash_storage status to STORED");
      check(queryLong(db, "SELECT COUNT(*) FROM cash_purchase_log WHERE result = 'REFUND'") == 0L,
          "guarded B writes no REFUND log on rollback");
      long netGain = queryLong(db, "SELECT cash_point FROM account WHERE id = 1") - INITIAL_CASH;
      check(netGain <= 0L && netGain == -(PRODUCT_PRICE - EXPECTED_REBATE),
          "guarded B keeps net cash_point delta strictly <= 0, got=" + netGain);
    } finally {
      closeDb(db);
    }
  }

  /** 边界与多笔同商品 Fuzz：同商品双购依次退、纯绑定点券退款放行、跨角色隔离、无账本表旧库兼容。 */
  private static void verifyBoundaryAndMultiPurchaseFuzz(Path dbPath) throws Exception {
    Database db = openIsolatedDb(dbPath);
    try {
      seedBaseSchema(db);
      FeatureDb featureDb = new FeatureDb(db);
      P12WaveStateDao dao = new P12WaveStateDao(db);

      // 1. 同商品连续购买 2 笔，使用产品级单行接线入口依次退款，两笔 PENDING 返利均需作废
      check(featureDb.soloPurchase(1L, 101L, PRODUCT_REFUNDABLE).ok(), "multi-buy #1 succeeds");
      long storage1 = latestStoredId(db, 101);
      check(featureDb.soloPurchase(1L, 101L, PRODUCT_REFUNDABLE).ok(), "multi-buy #2 succeeds");
      long storage2 = latestStoredId(db, 101);

      check(cancelPurchaseWithProductGuard(dao, 1L, 101, storage2, PRODUCT_REFUNDABLE),
          "product-level guard cancels 2nd purchase and revokes its rebate");
      check(cancelPurchaseWithProductGuard(dao, 1L, 101, storage1, PRODUCT_REFUNDABLE),
          "product-level guard cancels 1st purchase and revokes its rebate");
      P12EconomyService.RebateClaimResult claimAfterDual =
          P12EconomyService.claimCashShopPointRebates(dao, 101);
      check(!claimAfterDual.claimed() && claimAfterDual.claimedPoints() == 0L,
          "no pending rebate remains after cancelling both purchases of same product");

      // 2. 跨账号/跨角色隔离：角色 202 不得影响角色 101 的 PENDING 返利
      check(featureDb.soloPurchase(1L, 101L, PRODUCT_REFUNDABLE).ok(), "owner purchase succeeds");
      long ownerLogId = latestOkPurchaseLogId(db, 1L, 101, PRODUCT_REFUNDABLE);
      int crossRevoked =
          dao.runAtomic(true,
              conn -> L066_CashShopRebateGuard.revokeOrBlockRebateOnCancelInTx(conn, 2L, 202, ownerLogId));
      check(crossRevoked == 0, "cross-account guard call does not revoke owner's rebate");
      check("PENDING".equals(
              queryString(db, "SELECT status FROM p12_cashshop_point_ledger WHERE purchase_log_id = ?",
                  ownerLogId)),
          "owner rebate remains PENDING after cross-account probe");

      // 3. 无返利记录的购买（如纯绑定点券购买 cashCost=0 或历史旧单）取消退款正常返回 0
      exec(db, "INSERT INTO cash_purchase_log(account_id, character_id, product_id, price_point,"
          + " cash_point_after, result) VALUES(2, 202, 'l066_bound_500', 500, 10000, 'OK')");
      long boundLogId = latestOkPurchaseLogId(db, 2L, 202, "l066_bound_500");
      int boundRevoked =
          dao.runAtomic(true,
              conn -> L066_CashShopRebateGuard.revokeOrBlockRebateOnCancelInTx(conn, 2L, 202, boundLogId));
      check(boundRevoked == 0, "bound-only purchase without ledger row returns 0 safely");

      // 4. 非法入参拒绝
      boolean rejectedInvalid = false;
      try {
        dao.runAtomic(true,
            conn -> L066_CashShopRebateGuard.revokeOrBlockRebateOnCancelInTx(conn, 0L, 101, ownerLogId));
      } catch (BusinessRejectionException expected) {
        rejectedInvalid = true;
      }
      check(rejectedInvalid, "invalid accountId=0 throws BusinessRejectionException");
    } finally {
      closeDb(db);
    }

    // 5. 无 p12_cashshop_point_ledger 表的旧库兼容验证
    Path legacyPath = dbPath.resolveSibling("legacy_no_ledger.db");
    Database legacyDb = openIsolatedDb(legacyPath);
    try {
      P12WaveStateDao legacyDao = new P12WaveStateDao(legacyDb);
      int revoked =
          legacyDao.runAtomic(true,
              conn -> L066_CashShopRebateGuard.revokeOrBlockRebateOnCancelInTx(conn, 1L, 101, 1L));
      check(revoked == 0, "legacy database without point ledger table returns 0 safely");
    } finally {
      closeDb(legacyDb);
    }
  }

  /** 在单事务内模拟挂载 L066_CashShopRebateGuard.revokeOrBlockRebateOnCancelInTx 后的取消退款流程。 */
  private static boolean cancelPurchaseWithGuard(
      P12WaveStateDao dao, long accountId, int characterId, long storageId, long purchaseLogId) {
    try {
      return dao.runAtomic(
          true,
          conn -> {
            L066_CashShopRebateGuard.revokeOrBlockRebateOnCancelInTx(
                conn, accountId, characterId, purchaseLogId);
            executeCoreCancelMutationsInTx(conn, accountId, characterId, storageId, PRODUCT_REFUNDABLE);
            return true;
          });
    } catch (BusinessRejectionException rejected) {
      return false;
    }
  }

  /** 在单事务内模拟次日 1 行挂载 revokeOrBlockLatestRebateForProductInTx 后的取消退款流程。 */
  private static boolean cancelPurchaseWithProductGuard(
      P12WaveStateDao dao, long accountId, int characterId, long storageId, String productId) {
    try {
      return dao.runAtomic(
          true,
          conn -> {
            L066_CashShopRebateGuard.revokeOrBlockLatestRebateForProductInTx(
                conn, accountId, characterId, productId);
            executeCoreCancelMutationsInTx(conn, accountId, characterId, storageId, productId);
            return true;
          });
    } catch (BusinessRejectionException rejected) {
      return false;
    }
  }

  private static void executeCoreCancelMutationsInTx(
      Connection conn, long accountId, int characterId, long storageId, String productId)
      throws SQLException {
    try (PreparedStatement ps =
        conn.prepareStatement(
            "UPDATE character_cash_storage SET status = 'REFUNDED'"
                + " WHERE id = ? AND character_id = ? AND status = 'STORED'")) {
      ps.setLong(1, storageId);
      ps.setInt(2, characterId);
      if (ps.executeUpdate() != 1) {
        throw new BusinessRejectionException("Storage item not refundable");
      }
    }
    try (PreparedStatement ps =
        conn.prepareStatement("UPDATE account SET cash_point = cash_point + ? WHERE id = ?")) {
      ps.setInt(1, PRODUCT_PRICE);
      ps.setLong(2, accountId);
      if (ps.executeUpdate() != 1) {
        throw new BusinessRejectionException("Account refund failed");
      }
    }
    int cashAfter;
    try (PreparedStatement ps = conn.prepareStatement("SELECT cash_point FROM account WHERE id = ?")) {
      ps.setLong(1, accountId);
      try (ResultSet rs = ps.executeQuery()) {
        cashAfter = rs.next() ? rs.getInt(1) : 0;
      }
    }
    try (PreparedStatement ps =
        conn.prepareStatement(
            "INSERT INTO cash_purchase_log(account_id, character_id, product_id, price_point,"
                + " cash_point_after, result) VALUES(?, ?, ?, ?, ?, 'REFUND')")) {
      ps.setLong(1, accountId);
      ps.setInt(2, characterId);
      ps.setString(3, productId);
      ps.setInt(4, -PRODUCT_PRICE);
      ps.setInt(5, cashAfter);
      ps.executeUpdate();
    }
  }

  private static Database openIsolatedDb(Path dbPath) {
    return new Database(dbPath.toString(), SoloBalance.from(new Properties()));
  }

  private static void closeDb(Database db) {
    P12WaveRouter.shutdownBatchEngine(db);
    P12EconomyService.clearArbitrageCache(db);
    db.close();
  }

  private static void seedBaseSchema(Database db) throws Exception {
    exec(db, "CREATE TABLE account(id INTEGER PRIMARY KEY, login TEXT UNIQUE,"
        + " cash_point INTEGER NOT NULL DEFAULT 0, bound_cash_point INTEGER NOT NULL DEFAULT 0,"
        + " banned INTEGER NOT NULL DEFAULT 0)");
    exec(db, "CREATE TABLE account_vip(account_id INTEGER PRIMARY KEY,"
        + " vip_step INTEGER NOT NULL DEFAULT 0, membership_expire TEXT DEFAULT '')");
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
        + " price_point INTEGER NOT NULL, cash_point_after INTEGER NOT NULL, result TEXT NOT NULL)");
    exec(db, "CREATE TABLE inventory_tab_map(tab_value INTEGER PRIMARY KEY, scope TEXT, code TEXT)");
    exec(db, "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, Name_cn TEXT,"
        + " InventoryTab TEXT, IconPath TEXT, IconPathByGrade_value TEXT, EquipInfo_EquipPart TEXT)");
    exec(db, "INSERT INTO account(id, login, cash_point, bound_cash_point, banned) VALUES"
        + " (1, 'attacker', " + INITIAL_CASH + ", 0, 0),"
        + " (2, 'bystander', " + INITIAL_CASH + ", 0, 0)");
    exec(db, "INSERT INTO game_character(id, account_id, name, class_id, level, delete_at, updated_at) VALUES"
        + " (101, 1, 'AttackerRole', 1, 70, NULL, 'now'),"
        + " (202, 2, 'BystanderRole', 1, 70, NULL, 'now')");
    exec(db, "INSERT INTO cash_product(product_id, item_row_id, item_id, oid_product,"
        + " price_point, is_kpoint_usable, is_refundable) VALUES"
        + " ('" + PRODUCT_REFUNDABLE + "', 9001, 'item_avatar_1000', 30001, " + PRODUCT_PRICE + ", 0, 1),"
        + " ('l066_bound_500', 9002, 'item_bound_500', 30002, 500, 1, 1)");
  }

  private static Session makeSession(int charId, long accountId, String name) {
    Session session = new Session("l066-" + charId, null, null);
    session.characterId(charId);
    session.accountId(accountId);
    session.playerSerial(charId * 10);
    session.account(name);
    return session;
  }

  private static Map<String, Object> dispatch(Database db, Session session, int opcode, byte[] body) {
    List<Packet> sink = new ArrayList<>();
    P12WaveRouter.dispatch(db, session, new Packet(opcode, body), sink::add);
    if (sink.isEmpty()) {
      return Map.of();
    }
    Packet reply = sink.get(0);
    return P12BinaryWireCodec.decodeReply(P12BinaryWireCodec.route(opcode), reply.body());
  }

  private static long latestStoredId(Database db, int characterId) throws Exception {
    return queryLong(db,
        "SELECT id FROM character_cash_storage WHERE character_id = ? AND status = 'STORED'"
            + " ORDER BY id DESC LIMIT 1",
        characterId);
  }

  private static long latestOkPurchaseLogId(
      Database db, long accountId, int characterId, String productId) throws Exception {
    return queryLong(db,
        "SELECT id FROM cash_purchase_log WHERE account_id = ? AND character_id = ?"
            + " AND product_id = ? AND result = 'OK' ORDER BY id DESC LIMIT 1",
        accountId, characterId, productId);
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
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static String queryString(Database db, String sql, Object... args) throws Exception {
    try (Connection conn = db.open(); PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getString(1) : "";
      }
    }
  }

  private static void check(boolean cond, String label) {
    assertions++;
    if (!cond) {
      throw new AssertionError("L066_ShopBuyBackSellFuzzTest failed: " + label);
    }
  }

  private static void deleteDirectoryRecursively(Path dir) {
    if (dir == null || !Files.exists(dir)) {
      return;
    }
    try (var stream = Files.walk(dir)) {
      stream.sorted((a, b) -> b.compareTo(a)).forEach(path -> {
        try {
          Files.deleteIfExists(path);
        } catch (Exception ignored) {
          // 临时测试目录清理失败不影响测试断言
        }
      });
    } catch (Exception ignored) {
      // 临时测试目录遍历异常不覆盖主断言
    }
  }
}
