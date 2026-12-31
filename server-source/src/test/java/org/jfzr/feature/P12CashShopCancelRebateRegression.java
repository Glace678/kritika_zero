// 【模块职责】回归验证商城退单（0x5706）与消费返点账本（0x1BAD/0xC9FE）的原子核销与查询过滤一致性。
// 【上游入口与下游输出】在隔离临时 SQLite 上调用 FeatureDb.soloPurchase、P12WaveRouter.dispatch 与 P12EntitlementTransactions 只读快照。
// 【线程模型与不变量】单测独占临时库与虚拟角色，不触碰正式存档；已核销返点（REVOKED/CLAWBACK/VOIDED）不得被重复领取、计入统计或映射为待领。
// 【安全修改指南】在 server-source 编译后以 java -ea org.jfzr.feature.P12CashShopCancelRebateRegression 运行。
package org.jfzr.feature;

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
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.session.Session;

public final class P12CashShopCancelRebateRegression {
  private static final String REFUNDABLE_PRODUCT = "p12_refundable_1000";
  private static final String NON_REFUNDABLE_PRODUCT = "p12_non_refundable_1000";
  private static final long REFUNDABLE_OID = 910101L;
  private static final long NON_REFUNDABLE_OID = 910102L;
  private static int assertions;

  private P12CashShopCancelRebateRegression() {}

  private static void check(boolean cond, String label) {
    assertions++;
    if (!cond) {
      throw new AssertionError("P12CashShopCancelRebateRegression failed: " + label);
    }
  }

  private static Session makeSession(int charId, long accountId, String name) {
    Session s = new Session("p12-cancel-rebate-" + charId, null, null);
    s.characterId(charId);
    s.accountId(accountId);
    s.playerSerial(charId * 10);
    s.account(name);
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

  private static int dispatchResult(Database db, Session actor, int opcode, byte[] body) {
    List<Packet> sink = new ArrayList<>();
    P12WaveRouter.dispatch(db, actor, new Packet(opcode, body), sink::add);
    check(!sink.isEmpty(), "协议 0x" + Integer.toHexString(opcode) + " 必须返回回包");
    Packet reply = sink.get(0);
    if (opcode == P12EconomyService.OP_CASHSHOP_POINT_REFUND_LIST) {
      check(reply.opcode() == 0x3E6F, "0x1BAD 必须回包 0x3E6F");
      return (int) new PacketReader(reply.body()).u32();
    }
    Map<String, Object> decoded =
        P12BinaryWireCodec.decodeReply(P12BinaryWireCodec.route(opcode), reply.body());
    return ((Number) decoded.get("Result")).intValue();
  }

  private static void seedSchema(Database db) throws Exception {
    exec(db, "CREATE TABLE account(id INTEGER PRIMARY KEY, login TEXT UNIQUE,"
        + " cash_point INTEGER NOT NULL DEFAULT 0, bound_cash_point INTEGER NOT NULL DEFAULT 0,"
        + " banned INTEGER NOT NULL DEFAULT 0)");
    exec(db, "CREATE TABLE account_vip(account_id INTEGER PRIMARY KEY,"
        + " vip_step INTEGER NOT NULL DEFAULT 0, membership_expire TEXT DEFAULT '')");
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
    exec(db, "CREATE TABLE cash_purchase_log(id INTEGER PRIMARY KEY AUTOINCREMENT,"
        + " account_id INTEGER, character_id INTEGER, product_id TEXT,"
        + " price_point INTEGER, cash_point_after INTEGER, result TEXT)");
    exec(db, "CREATE TABLE character_cash_storage(id INTEGER PRIMARY KEY AUTOINCREMENT,"
        + " character_id INTEGER NOT NULL, item_row_id INTEGER NOT NULL, item_id TEXT,"
        + " product_id TEXT, status TEXT NOT NULL DEFAULT 'STORED',"
        + " purchased_at TEXT DEFAULT CURRENT_TIMESTAMP, claimed_at TEXT,"
        + " tab TEXT NOT NULL DEFAULT 'PURCHASE', slot_index INTEGER NOT NULL DEFAULT -1,"
        + " stack_count INTEGER NOT NULL DEFAULT 1)");
    exec(db, "CREATE TABLE inventory_tab_map(tab_value INTEGER PRIMARY KEY, scope TEXT, code TEXT)");
    exec(db, "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, Name_cn TEXT,"
        + " InventoryTab TEXT, IconPath TEXT, IconPathByGrade_value TEXT, EquipInfo_EquipPart TEXT)");
    seedAccountsAndProducts(db);
  }

  private static void seedAccountsAndProducts(Database db) throws Exception {
    exec(db, "INSERT INTO account(id,login,cash_point,bound_cash_point,banned) VALUES"
        + "(1,'CancelBeforeClaim',5000,0,0),"
        + "(2,'CancelAfterClaim',5000,0,0),"
        + "(3,'MultiOrder',5000,0,0),"
        + "(4,'FailedCancel',5000,0,0),"
        + "(5,'LegacyVoided',5000,0,0)");
    exec(db, "INSERT INTO game_character(id,account_id,name,class_id,level,gold,dia,delete_at,updated_at) VALUES"
        + "(101,1,'Hero1',1,70,10000,0,NULL,'now'),"
        + "(102,2,'Hero2',1,70,10000,0,NULL,'now'),"
        + "(103,3,'Hero3',1,70,10000,0,NULL,'now'),"
        + "(104,4,'Hero4',1,70,10000,0,NULL,'now'),"
        + "(105,5,'Hero5',1,70,10000,0,NULL,'now')");
    exec(db, "INSERT INTO cash_product(product_id,item_row_id,item_id,oid_product,category,"
        + "item_count,price_point,on_shelf,is_refundable,is_cash_usable,product_type,is_buyable_vip) VALUES"
        + "('" + REFUNDABLE_PRODUCT + "',9201,'item_ref_1000'," + REFUNDABLE_OID
        + ",'CONSUME',1,1000,1,1,1,1,0),"
        + "('" + NON_REFUNDABLE_PRODUCT + "',9202,'item_nonref_1000'," + NON_REFUNDABLE_OID
        + ",'CONSUME',1,1000,1,0,1,1,0)");
  }

  private static void verifyCancelBeforeClaimExcludesRevoked(
      Database db, FeatureDb featureDb, P12WaveStateDao dao) throws Exception {
    Session actor = makeSession(101, 1L, "CancelBeforeClaim");
    FeatureService.Result buy = featureDb.soloPurchase(1L, 101L, REFUNDABLE_PRODUCT);
    check(buy.ok() && buy.cashAfter() == 4000, "场景1：购入 1000 点券可退商品后余额为 4000");

    long storageId = queryLong(db, "SELECT MAX(id) FROM character_cash_storage WHERE character_id=?", 101);
    long logId = queryLong(db, "SELECT purchase_log_id FROM character_cash_storage WHERE id=?", storageId);
    check(dispatchResult(db, actor, P12EconomyService.OP_CASHSHOP_CANCEL_PURCHASE,
        new PacketWriter().u64(storageId).toByteArray()) == 0, "场景1：0x5706 退单成功");
    check(queryLong(db, "SELECT cash_point FROM account WHERE id=1") == 5000L,
        "场景1：未领返点退单后点券全额恢复 5000");
    check("REVOKED".equals(queryString(db,
        "SELECT status FROM p12_cashshop_point_ledger WHERE purchase_log_id=?", logId)),
        "场景1：退单后返点状态原子置为 REVOKED");

    check(dispatchResult(db, actor, P12EconomyService.OP_CASHSHOP_POINT_REFUND_LIST,
        new PacketWriter().u32(1).toByteArray()) == 1, "场景1：退单后 0x1BAD 领返点被拒绝");
    check(queryLong(db, "SELECT cash_point FROM account WHERE id=1") == 5000L,
        "场景1：退单再领返点后净增严格为 0");

    P12EntitlementTransactions.PointRefundSnapshot snapshot =
        P12EntitlementTransactions.loadPointRefundSnapshot(dao, 101);
    check(snapshot.chargedInfos().isEmpty() && snapshot.pointRefunds().isEmpty(),
        "场景1：REVOKED 订单不得出现在 0x1BAD 汇总与返点列表中");
    List<P12EntitlementTransactions.PointListRow> pointList =
        P12EntitlementTransactions.loadPointListEntries(dao, 101, 0, 50);
    check(pointList.isEmpty(), "场景1：REVOKED 订单不得出现在 0xC9FE 返点流水中");
  }

  private static void verifyCancelAfterClaimExcludesClawback(
      Database db, FeatureDb featureDb, P12WaveStateDao dao) throws Exception {
    Session actor = makeSession(102, 2L, "CancelAfterClaim");
    FeatureService.Result buy = featureDb.soloPurchase(2L, 102L, REFUNDABLE_PRODUCT);
    check(buy.ok() && buy.cashAfter() == 4000, "场景2：购入 1000 点券可退商品后余额为 4000");

    long storageId = queryLong(db, "SELECT MAX(id) FROM character_cash_storage WHERE character_id=?", 102);
    long logId = queryLong(db, "SELECT purchase_log_id FROM character_cash_storage WHERE id=?", storageId);
    check(dispatchResult(db, actor, P12EconomyService.OP_CASHSHOP_POINT_REFUND_LIST,
        new PacketWriter().u32(1).toByteArray()) == 0, "场景2：0x1BAD 领取 50 返点成功");
    check(queryLong(db, "SELECT cash_point FROM account WHERE id=2") == 4050L,
        "场景2：领返点后余额为 4050");

    check(dispatchResult(db, actor, P12EconomyService.OP_CASHSHOP_CANCEL_PURCHASE,
        new PacketWriter().u64(storageId).toByteArray()) == 0,
        "场景2：已领返点订单退单按扣回返点净退 950 结算");
    check(queryLong(db, "SELECT cash_point FROM account WHERE id=2") == 5000L,
        "场景2：购买-领返点-退单闭环后点券净增严格为 0");
    check("CLAWBACK".equals(queryString(db,
        "SELECT status FROM p12_cashshop_point_ledger WHERE purchase_log_id=?", logId)),
        "场景2：返点账本状态置为 CLAWBACK");

    P12EntitlementTransactions.PointRefundSnapshot snapshot =
        P12EntitlementTransactions.loadPointRefundSnapshot(dao, 102);
    check(snapshot.chargedInfos().isEmpty() && snapshot.pointRefunds().isEmpty(),
        "场景2：CLAWBACK 订单不得计入 0x1BAD 消费/返点统计或伪装为 STATUS_PENDING");
    List<P12EntitlementTransactions.PointListRow> pointList =
        P12EntitlementTransactions.loadPointListEntries(dao, 102, 0, 50);
    boolean hasNonPayoutRow = pointList.stream()
        .anyMatch(row -> row.statusCode() != P12EntitlementTransactions.STATUS_CLAIM_PAYOUT);
    check(!hasNonPayoutRow, "场景2：0xC9FE 返点流水不得将 CLAWBACK 订单映射为 STATUS_PENDING");
  }

  private static void verifyMultiOrderPartialCancelKeepsOtherPending(
      Database db, FeatureDb featureDb, P12WaveStateDao dao) throws Exception {
    Session actor = makeSession(103, 3L, "MultiOrder");
    check(featureDb.soloPurchase(3L, 103L, REFUNDABLE_PRODUCT).ok(), "场景3：第 1 笔购入成功");
    long storage1 = queryLong(db, "SELECT MAX(id) FROM character_cash_storage WHERE character_id=?", 103);
    long log1 = queryLong(db, "SELECT purchase_log_id FROM character_cash_storage WHERE id=?", storage1);

    check(featureDb.soloPurchase(3L, 103L, REFUNDABLE_PRODUCT).ok(), "场景3：第 2 笔同商品购入成功");
    long storage2 = queryLong(db, "SELECT MAX(id) FROM character_cash_storage WHERE character_id=?", 103);
    long log2 = queryLong(db, "SELECT purchase_log_id FROM character_cash_storage WHERE id=?", storage2);
    check(storage2 > storage1 && log2 > log1, "场景3：两笔订单绑定独立 storage_id 与 purchase_log_id");

    check(dispatchResult(db, actor, P12EconomyService.OP_CASHSHOP_CANCEL_PURCHASE,
        new PacketWriter().u64(storage1).toByteArray()) == 0, "场景3：仅退第 1 笔订单成功");
    check("REVOKED".equals(queryString(db,
        "SELECT status FROM p12_cashshop_point_ledger WHERE purchase_log_id=?", log1)),
        "场景3：第 1 笔返点置为 REVOKED");
    check("PENDING".equals(queryString(db,
        "SELECT status FROM p12_cashshop_point_ledger WHERE purchase_log_id=?", log2)),
        "场景3：第 2 笔返点仍为 PENDING");

    P12EntitlementTransactions.PointRefundSnapshot snapshot =
        P12EntitlementTransactions.loadPointRefundSnapshot(dao, 103);
    check(snapshot.chargedInfos().size() == 1
            && snapshot.chargedInfos().get(0).totalSpentPoints() == 1000L
            && snapshot.chargedInfos().get(0).pendingRebatePoints() == 50L
            && snapshot.chargedInfos().get(0).purchaseCount() == 1,
        "场景3：0x1BAD 汇总仅统计未退单的第 2 笔订单（spent=1000, pending=50, count=1）");
    check(snapshot.pointRefunds().size() == 1
            && snapshot.pointRefunds().get(0).purchaseLogId() == log2,
        "场景3：0x1BAD 列表仅保留第 2 笔有效 PENDING 记录");

    check(dispatchResult(db, actor, P12EconomyService.OP_CASHSHOP_POINT_REFUND_LIST,
        new PacketWriter().u32(1).toByteArray()) == 0, "场景3：第 2 笔有效返点正常领取成功");
    check(queryLong(db, "SELECT cash_point FROM account WHERE id=3") == 4050L,
        "场景3：余额为 5000 - 1000(第2笔) + 50(第2笔返点) = 4050");
  }

  private static void verifyFailedCancelPreservesPendingRebate(
      Database db, FeatureDb featureDb, P12WaveStateDao dao) throws Exception {
    Session actor = makeSession(104, 4L, "FailedCancel");
    check(featureDb.soloPurchase(4L, 104L, NON_REFUNDABLE_PRODUCT).ok(),
        "场景4a：购入不可退单商品成功");
    long nonRefStorage = queryLong(db, "SELECT MAX(id) FROM character_cash_storage WHERE character_id=?", 104);
    long nonRefLog = queryLong(db, "SELECT purchase_log_id FROM character_cash_storage WHERE id=?", nonRefStorage);
    check(dispatchResult(db, actor, P12EconomyService.OP_CASHSHOP_CANCEL_PURCHASE,
        new PacketWriter().u64(nonRefStorage).toByteArray()) == 1,
        "场景4a：不可退单商品 0x5706 返回 Result=1");
    check("PENDING".equals(queryString(db,
        "SELECT status FROM p12_cashshop_point_ledger WHERE purchase_log_id=?", nonRefLog)),
        "场景4a：退单失败回滚后原 PENDING 返点保持不变");

    check(featureDb.soloPurchase(4L, 104L, REFUNDABLE_PRODUCT).ok(),
        "场景4b：购入可退单商品成功");
    long claimedStorage = queryLong(db, "SELECT MAX(id) FROM character_cash_storage WHERE character_id=?", 104);
    long claimedLog = queryLong(db, "SELECT purchase_log_id FROM character_cash_storage WHERE id=?", claimedStorage);
    exec(db, "UPDATE character_cash_storage SET status='CLAIMED' WHERE id=" + claimedStorage);
    check(dispatchResult(db, actor, P12EconomyService.OP_CASHSHOP_CANCEL_PURCHASE,
        new PacketWriter().u64(claimedStorage).toByteArray()) == 1,
        "场景4b：已领取物品 0x5706 返回 Result=1");
    check("PENDING".equals(queryString(db,
        "SELECT status FROM p12_cashshop_point_ledger WHERE purchase_log_id=?", claimedLog)),
        "场景4b：已领取物品退单失败后原 PENDING 返点保持不变");

    P12EntitlementTransactions.PointRefundSnapshot snapshot =
        P12EntitlementTransactions.loadPointRefundSnapshot(dao, 104);
    check(snapshot.pointRefunds().size() == 2
            && snapshot.chargedInfos().get(0).pendingRebatePoints() == 100L,
        "场景4：两笔有效订单的 100 点 PENDING 返点均完整保留");
  }

  private static void verifyLegacyVoidedRowFiltered(Database db, P12WaveStateDao dao)
      throws Exception {
    P12EntitlementTransactions.ensurePointLedgerSchema(dao);
    exec(db, "INSERT INTO p12_cashshop_point_ledger("
        + "purchase_log_id, account_id, character_id, oid_product, spent_points, rebate_points,"
        + " status, created_at, claimed_at, updated_at)"
        + " VALUES(888001, 5, 105, " + REFUNDABLE_OID + ", 1000, 50, 'VOIDED', 1000, 0, 2000)");
    P12EntitlementTransactions.PointRefundSnapshot snapshot =
        P12EntitlementTransactions.loadPointRefundSnapshot(dao, 105);
    check(snapshot.chargedInfos().isEmpty() && snapshot.pointRefunds().isEmpty(),
        "场景5：历史 VOIDED 返点记录从 0x1BAD 汇总与列表中过滤");
    List<P12EntitlementTransactions.PointListRow> pointList =
        P12EntitlementTransactions.loadPointListEntries(dao, 105, 0, 50);
    check(pointList.isEmpty(), "场景5：历史 VOIDED 返点记录从 0xC9FE 返点流水中过滤");
  }

  public static void main(String[] args) throws Exception {
    Path tmpDir = Files.createTempDirectory("p12-cancel-rebate-reg-");
    Path dbPath = tmpDir.resolve("p12_cancel_rebate.db");
    Database db = new Database(dbPath.toString(), SoloBalance.from(new Properties()));
    try {
      seedSchema(db);
      FeatureDb featureDb = new FeatureDb(db);
      P12WaveStateDao dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
      verifyCancelBeforeClaimExcludesRevoked(db, featureDb, dao);
      verifyCancelAfterClaimExcludesClawback(db, featureDb, dao);
      verifyMultiOrderPartialCancelKeepsOtherPending(db, featureDb, dao);
      verifyFailedCancelPreservesPendingRebate(db, featureDb, dao);
      verifyLegacyVoidedRowFiltered(db, dao);
      System.out.println("P12CashShopCancelRebateRegression PASSED (" + assertions + " assertions)");
    } finally {
      P12WaveRouter.shutdownBatchEngine(db);
      P12EconomyService.clearArbitrageCache(db);
      db.close();
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(Path.of(dbPath + "-wal"));
      Files.deleteIfExists(Path.of(dbPath + "-shm"));
      Files.deleteIfExists(tmpDir);
    }
  }
}
