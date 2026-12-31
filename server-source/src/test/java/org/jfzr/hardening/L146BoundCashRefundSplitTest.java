// 【模块职责】验证双币商城购买的支付构成持久化、0x5706 原路分币退回及复式账本反向分录闭环。
// 【上游入口与下游输出】通过公开入口 FeatureDb.soloPurchase 与 P12WaveRouter.dispatch 驱动 0x5706，校验余额、订单元表与 economy_cash_* 账本。
// 【线程模型与不变量】在隔离临时 SQLite 库中串行执行，断言纯绑点与混合支付撤单不洗白真点券、复式分录借贷配平且缺失拆分记录 fail-closed。
// 【安全修改指南（供人类与轻量 AI 阅读）】以 java -ea org.jfzr.hardening.L146BoundCashRefundSplitTest 运行，不触碰正式存档。

package org.jfzr.hardening;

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

public final class L146BoundCashRefundSplitTest {
  private static int assertions;

  private L146BoundCashRefundSplitTest() {}

  private static void check(boolean cond, String label) {
    assertions++;
    if (!cond) {
      throw new AssertionError("L146BoundCashRefundSplitTest 断言失败: " + label);
    }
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

  private static Session makeSession(int charId, long accountId, String name) {
    Session session = new Session("l146-refund-" + charId, null, null);
    session.characterId(charId);
    session.accountId(accountId);
    session.playerSerial(charId * 10);
    session.account(name);
    return session;
  }

  private static Map<String, Object> dispatchCancel(Database db, Session actor, long storageId) {
    byte[] body = new PacketWriter().u64(storageId).toByteArray();
    List<Packet> sink = new ArrayList<>();
    P12WaveRouter.dispatch(
        db, actor, new Packet(P12EconomyService.OP_CASHSHOP_CANCEL_PURCHASE, body), sink::add);
    check(!sink.isEmpty(), "0x5706 撤单必须返回响应包");
    return P12BinaryWireCodec.decodeReply(
        P12BinaryWireCodec.route(P12EconomyService.OP_CASHSHOP_CANCEL_PURCHASE),
        sink.get(0).body());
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
            + " name TEXT, class_id INTEGER NOT NULL DEFAULT 1, level INTEGER NOT NULL DEFAULT 70,"
            + " gold INTEGER NOT NULL DEFAULT 0, dia INTEGER NOT NULL DEFAULT 0,"
            + " delete_at TEXT, updated_at TEXT)");
    exec(
        db,
        "CREATE TABLE character_cash_storage(id INTEGER PRIMARY KEY AUTOINCREMENT,"
            + " character_id INTEGER NOT NULL, item_row_id INTEGER NOT NULL, item_id TEXT,"
            + " product_id TEXT, status TEXT NOT NULL DEFAULT 'STORED',"
            + " tab TEXT NOT NULL DEFAULT 'PURCHASE', slot_index INTEGER NOT NULL DEFAULT -1,"
            + " stack_count INTEGER NOT NULL DEFAULT 1)");
    exec(
        db,
        "CREATE TABLE cash_product(id INTEGER PRIMARY KEY AUTOINCREMENT,"
            + " product_id TEXT NOT NULL UNIQUE, source TEXT NOT NULL DEFAULT 'CashOptionTable',"
            + " cash_option_id TEXT, item_row_id INTEGER NOT NULL DEFAULT 0, item_id TEXT DEFAULT '',"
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
    exec(
        db,
        "CREATE TABLE cash_purchase_log(id INTEGER PRIMARY KEY AUTOINCREMENT,"
            + " account_id INTEGER, character_id INTEGER, product_id TEXT,"
            + " price_point INTEGER, cash_point_after INTEGER, result TEXT)");
    exec(
        db,
        "CREATE TABLE inventory_tab_map(tab_value INTEGER PRIMARY KEY, scope TEXT, code TEXT)");
    exec(
        db,
        "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, Name_cn TEXT,"
            + " InventoryTab TEXT, IconPath TEXT, IconPathByGrade_value TEXT,"
            + " EquipInfo_EquipPart TEXT)");

    exec(
        db,
        "INSERT INTO inventory_tab_map(tab_value, scope, code) VALUES (1, 'NORMAL', 'CONSUME_TAB')");
    exec(
        db,
        "INSERT INTO ItemInfo(row_id, Id, Name_cn, InventoryTab, IconPath, IconPathByGrade_value,"
            + " EquipInfo_EquipPart) VALUES"
            + " (5001, 'item_refund_pkg', '可退测试礼包', 'CONSUME_TAB', 'icon/pkg.png', '', '')");
    exec(
        db,
        "INSERT INTO account(id, login, cash_point, bound_cash_point, banned) VALUES"
            + " (1, 'BoundOnly', 0, 500, 0),"
            + " (2, 'MixedBuyer', 300, 80, 0),"
            + " (3, 'LegacyBuyer', 100, 400, 0)");
    exec(
        db,
        "INSERT INTO game_character(id, account_id, name, class_id, level, gold, dia, delete_at, updated_at) VALUES"
            + " (101, 1, 'BoundOnly', 1, 70, 0, 0, NULL, 'now'),"
            + " (102, 2, 'MixedBuyer', 1, 70, 0, 0, NULL, 'now'),"
            + " (103, 3, 'LegacyBuyer', 1, 70, 0, 0, NULL, 'now')");
    exec(
        db,
        "INSERT INTO cash_product(product_id, item_row_id, item_id, oid_product, product_name,"
            + " category, item_count, price_point, on_shelf, is_refundable, is_cash_usable,"
            + " product_type) VALUES"
            + " ('refundable_pkg', 5001, 'item_refund_pkg', 5001, '可退测试礼包', 'PACKAGE', 1,"
            + " 200, 0, 1, 1, 1)");
  }

  private static void verifyPureBoundPurchaseRefund(Database db, FeatureDb featureDb)
      throws Exception {
    Session buyer = makeSession(101, 1L, "BoundOnly");
    FeatureService.Result buy = featureDb.soloPurchase(1L, 101L, "refundable_pkg");
    check(buy.ok(), "用例 1：纯绑点购买应成功，实际=" + buy.code() + ":" + buy.message());
    check(queryLong(db, "SELECT cash_point FROM account WHERE id = 1") == 0L,
        "用例 1：购买后真点券余额应为 0");
    check(queryLong(db, "SELECT bound_cash_point FROM account WHERE id = 1") == 392L,
        "用例 1：购买后绑定点券余额应为 392 (500 - 108)");

    long storageId =
        queryLong(
            db,
            "SELECT id FROM character_cash_storage WHERE character_id = 101 AND product_id = 'refundable_pkg'");
    check(storageId > 0L, "用例 1：应生成有效存储箱 storage_id");
    check(queryLong(db, "SELECT cash_cost FROM cash_purchase_order_meta WHERE storage_id = ?", storageId)
            == 0L,
        "用例 1：订单元表 cash_cost 应为 0");
    check(queryLong(db, "SELECT bound_cost FROM cash_purchase_order_meta WHERE storage_id = ?", storageId)
            == 108L,
        "用例 1：订单元表 bound_cost 应为 108");

    Map<String, Object> reply = dispatchCancel(db, buyer, storageId);
    check(((Number) reply.get("Result")).intValue() == 0, "用例 1：0x5706 撤单应返回 Result=0");
    check(queryLong(db, "SELECT cash_point FROM account WHERE id = 1") == 0L,
        "用例 1：撤单后真点券余额必须仍为 0（严禁绑点洗白）");
    check(queryLong(db, "SELECT bound_cash_point FROM account WHERE id = 1") == 500L,
        "用例 1：撤单后绑定点券余额应原额恢复为 500");
    check("REFUNDED".equals(
            queryString(db, "SELECT status FROM character_cash_storage WHERE id = ?", storageId)),
        "用例 1：存储箱状态应更新为 REFUNDED");
    check(queryLong(
            db,
            "SELECT COUNT(*) FROM cash_purchase_order_meta WHERE storage_id = ? AND refunded_at IS NOT NULL",
            storageId) == 1L,
        "用例 1：订单元表应标记 refunded_at 核销时间戳");

    String requestKey = "cashshop_refund:" + storageId;
    check(queryLong(
            db,
            "SELECT COUNT(*) FROM economy_cash_ledger_tx WHERE reason_opcode = ? AND request_key = ?",
            P12EconomyService.OP_CASHSHOP_CANCEL_PURCHASE,
            requestKey) == 1L,
        "用例 1：economy_cash_ledger_tx 应记录 0x5706 幂等退款事务");
    check(queryLong(
            db,
            "SELECT COUNT(*) FROM economy_cash_double_entry_journal"
                + " WHERE reason_opcode = ? AND source_account = 'system:cash_shop'"
                + " AND sink_account = 'account:1' AND asset_type = 'BOUND_CASH'"
                + " AND ABS(delta_amount) = 108",
            P12EconomyService.OP_CASHSHOP_CANCEL_PURCHASE) == 2L,
        "用例 1：复式账本应写入 BOUND_CASH ±108 配平分录");
    check(queryLong(
            db,
            "SELECT COALESCE(SUM(delta_amount), 999) FROM economy_cash_double_entry_journal"
                + " WHERE reason_opcode = ? AND sink_account = 'account:1'"
                + " AND asset_type = 'BOUND_CASH'",
            P12EconomyService.OP_CASHSHOP_CANCEL_PURCHASE) == 0L,
        "用例 1：BOUND_CASH 退款分录借贷之和必须为 0");
    check(queryLong(
            db,
            "SELECT COUNT(*) FROM economy_cash_double_entry_journal"
                + " WHERE reason_opcode = ? AND sink_account = 'account:1' AND asset_type = 'CASH'",
            P12EconomyService.OP_CASHSHOP_CANCEL_PURCHASE) == 0L,
        "用例 1：纯绑点撤单不得写入 CASH 退款分录");
    check(queryLong(
            db,
            "SELECT balance FROM economy_cash_system_account"
                + " WHERE account = 'system:cash_shop' AND asset = 'BOUND_CASH'") == 0L,
        "用例 1：system:cash_shop 的 BOUND_CASH 买卖相抵净额应归 0");

    Map<String, Object> replay = dispatchCancel(db, buyer, storageId);
    check(((Number) replay.get("Result")).intValue() == 1, "用例 1：重复撤单必须被拒绝");
    check(queryLong(db, "SELECT bound_cash_point FROM account WHERE id = 1") == 500L,
        "用例 1：重复撤单不得二次入账绑定点券");
  }

  private static void verifyMixedPaymentRefund(Database db, FeatureDb featureDb) throws Exception {
    Session buyer = makeSession(102, 2L, "MixedBuyer");
    FeatureService.Result buy = featureDb.soloPurchase(2L, 102L, "refundable_pkg");
    check(buy.ok(), "用例 2：混合支付购买应成功，实际=" + buy.code() + ":" + buy.message());
    check(queryLong(db, "SELECT cash_point FROM account WHERE id = 2") == 272L,
        "用例 2：购买后真点券余额应为 272 (300 - 28)");
    check(queryLong(db, "SELECT bound_cash_point FROM account WHERE id = 2") == 0L,
        "用例 2：购买后绑定点券余额应为 0 (80 - 80)");

    long storageId =
        queryLong(
            db,
            "SELECT id FROM character_cash_storage WHERE character_id = 102 AND product_id = 'refundable_pkg'");
    check(storageId > 0L, "用例 2：应生成有效存储箱 storage_id");
    check(queryLong(db, "SELECT cash_cost FROM cash_purchase_order_meta WHERE storage_id = ?", storageId)
            == 28L,
        "用例 2：订单元表 cash_cost 应为 28");
    check(queryLong(db, "SELECT bound_cost FROM cash_purchase_order_meta WHERE storage_id = ?", storageId)
            == 80L,
        "用例 2：订单元表 bound_cost 应为 80");

    Map<String, Object> reply = dispatchCancel(db, buyer, storageId);
    check(((Number) reply.get("Result")).intValue() == 0, "用例 2：0x5706 混合支付撤单应成功");
    check(queryLong(db, "SELECT cash_point FROM account WHERE id = 2") == 300L,
        "用例 2：撤单后真点券余额应精确恢复为 300");
    check(queryLong(db, "SELECT bound_cash_point FROM account WHERE id = 2") == 80L,
        "用例 2：撤单后绑定点券余额应精确恢复为 80");

    check(queryLong(
            db,
            "SELECT COUNT(*) FROM economy_cash_double_entry_journal"
                + " WHERE reason_opcode = ? AND source_account = 'system:cash_shop'"
                + " AND sink_account = 'account:2' AND asset_type = 'CASH'"
                + " AND ABS(delta_amount) = 28",
            P12EconomyService.OP_CASHSHOP_CANCEL_PURCHASE) == 2L,
        "用例 2：复式账本应写入 CASH ±28 配平分录");
    check(queryLong(
            db,
            "SELECT COUNT(*) FROM economy_cash_double_entry_journal"
                + " WHERE reason_opcode = ? AND source_account = 'system:cash_shop'"
                + " AND sink_account = 'account:2' AND asset_type = 'BOUND_CASH'"
                + " AND ABS(delta_amount) = 80",
            P12EconomyService.OP_CASHSHOP_CANCEL_PURCHASE) == 2L,
        "用例 2：复式账本应写入 BOUND_CASH ±80 配平分录");
    check(queryLong(
            db,
            "SELECT balance FROM economy_cash_system_account"
                + " WHERE account = 'system:cash_shop' AND asset = 'CASH'") == 0L,
        "用例 2：system:cash_shop 的 CASH 买卖相抵净额应归 0");
    check(queryLong(
            db,
            "SELECT balance FROM economy_cash_system_account"
                + " WHERE account = 'system:cash_shop' AND asset = 'BOUND_CASH'") == 0L,
        "用例 2：system:cash_shop 的 BOUND_CASH 买卖相抵净额应归 0");
    check(queryLong(
            db,
            "SELECT COUNT(*) FROM (SELECT tx_id, pair_no FROM economy_cash_double_entry_journal"
                + " GROUP BY tx_id, pair_no HAVING COUNT(*) <> 2 OR SUM(delta_amount) <> 0)")
            == 0L,
        "用例 2：全局点券复式账本所有分录对必须严格借贷配平");
  }

  private static void verifyMissingMetaLegacyOrderRejected(Database db) throws Exception {
    Session legacy = makeSession(103, 3L, "LegacyBuyer");
    exec(
        db,
        "INSERT INTO cash_purchase_log(account_id, character_id, product_id, price_point,"
            + " cash_point_after, result) VALUES (3, 103, 'refundable_pkg', 108, 100, 'OK')");
    exec(
        db,
        "INSERT INTO character_cash_storage(id, character_id, item_row_id, item_id, product_id,"
            + " status, tab, slot_index, stack_count)"
            + " VALUES (9001, 103, 5001, 'item_refund_pkg', 'refundable_pkg', 'STORED', 'PURCHASE', 0, 1)");

    long journalRowsBefore =
        queryLong(db, "SELECT COUNT(*) FROM economy_cash_double_entry_journal");
    Map<String, Object> reply = dispatchCancel(db, legacy, 9001L);
    check(((Number) reply.get("Result")).intValue() == 1,
        "用例 3：缺失 cash_purchase_order_meta 的历史单必须 fail-closed 返回 Result=1");
    check(queryLong(db, "SELECT cash_point FROM account WHERE id = 3") == 100L,
        "用例 3：被拒撤单不得增加真点券余额");
    check(queryLong(db, "SELECT bound_cash_point FROM account WHERE id = 3") == 400L,
        "用例 3：被拒撤单不得改动绑定点券余额");
    check("STORED".equals(
            queryString(db, "SELECT status FROM character_cash_storage WHERE id = 9001")),
        "用例 3：被拒撤单存储箱状态应保持 STORED");
    check(queryLong(db, "SELECT COUNT(*) FROM economy_cash_double_entry_journal")
            == journalRowsBefore,
        "用例 3：被拒撤单不得写入任何点券复式账本分录");
  }

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("jfzr-l146-bound-refund-");
    Path dbPath = dir.resolve("l146.db");
    Database db = new Database(dbPath.toString(), SoloBalance.from(new Properties()));
    try {
      seedSchema(db);
      FeatureDb featureDb = new FeatureDb(db);
      verifyPureBoundPurchaseRefund(db, featureDb);
      verifyMixedPaymentRefund(db, featureDb);
      verifyMissingMetaLegacyOrderRejected(db);
      System.out.printf("{\"l146BoundCashRefundSplitAssertions\":%d,\"status\":\"PASS\"}%n", assertions);
    } finally {
      P12WaveRouter.shutdownBatchEngine(db);
      P12EconomyService.clearArbitrageCache(db);
      db.close();
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(Path.of(dbPath + "-wal"));
      Files.deleteIfExists(Path.of(dbPath + "-shm"));
      Files.deleteIfExists(dir);
    }
  }
}
