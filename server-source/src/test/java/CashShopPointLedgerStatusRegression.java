// 【模块职责】验证商城退单返点汇总过滤（有效态白名单、退单购买日志排除）与线协议状态码 fail-closed 映射。
// 【上游入口与下游输出】通过隔离临时 SQLite 分发 0x5706、0x1BAD、0xC9FE 协议并校验 ChargedInfos/PointRefunds/PointList。
// 【线程模型与不变量】单测独占临时库并在 finally 清理批量引擎与临时文件；退单不虚高累计消费/返点且非有效态均编码为 3。
// 【安全修改指南】先执行 python3 build.py 构建 server.jar，再以 java -ea CashShopPointLedgerStatusRegression 运行。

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
import org.jfzr.feature.P12EconomyService;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.session.Session;

public final class CashShopPointLedgerStatusRegression {
  private static final int STATUS_PENDING = 0;
  private static final int STATUS_CLAIMED = 1;
  private static final int STATUS_CLAIM_PAYOUT = 2;
  private static final int STATUS_VOIDED = 3;
  private static int assertions;

  private record ChargedInfo(
      long accountId, long totalSpent, long totalRebate, long pendingRebate,
      long claimedRebate, long purchaseCount, long latestTimestamp) {}

  private record PointRefund(
      long ledgerId, long purchaseLogId, long oidProduct, long spentPoints,
      long rebatePoints, int statusCode, long createdAt, long claimedAt) {}

  private record PointRefundReply(
      int result, List<ChargedInfo> chargedInfos, List<PointRefund> pointRefunds) {}

  private record PointListEntry(
      long entryId, long oidProduct, long spentPoints, long rebatePoints,
      int statusCode, long timestamp, long balanceAfter) {}

  private record PointListReply(int result, List<PointListEntry> entries) {}

  private CashShopPointLedgerStatusRegression() {}

  public static void main(String[] args) throws Exception {
    verifyActivePurchaseAndClaim();
    verifyFullRefundRevokedAndClawback();
    verifyMixedActiveAndRefundedOrders();
    verifyLegacyPurchaseLogWithoutRefundColumns();
    verifyFailClosedUnknownAndCaseStatuses();
    System.out.println(
        "CashShopPointLedgerStatusRegression passed (" + assertions + " assertions)");
  }

  private static void verifyActivePurchaseAndClaim() throws Exception {
    Path dbPath = Files.createTempFile("kz-point-active-", ".db");
    Database db = openSoloDb(dbPath);
    try {
      seedBaseSchema(db, true);
      FeatureDb featureDb = new FeatureDb(db);
      Session actor = makeSession(101, 1L, "ActiveUser");

      check(featureDb.soloPurchase(1L, 101L, "refund_potion_1000").ok(), "有效购买应成功");
      PointRefundReply before = queryRefundSnapshot(db, actor);
      check(before.result() == 0 && before.chargedInfos().size() == 1, "未领返点汇总应存在");
      assertCharged(before.chargedInfos().get(0), 1000L, 50L, 50L, 0L, 1L, "PENDING 汇总");
      check(
          before.pointRefunds().size() == 1
              && before.pointRefunds().get(0).statusCode() == STATUS_PENDING,
          "PENDING 返点明细状态码应为 0");

      PointRefundReply claimed = claimRebates(db, actor);
      check(claimed.result() == 0 && claimed.chargedInfos().size() == 1, "领取返点应成功");
      assertCharged(claimed.chargedInfos().get(0), 1000L, 50L, 0L, 50L, 1L, "CLAIMED 汇总");
      check(claimed.pointRefunds().get(0).statusCode() == STATUS_CLAIMED, "CLAIMED 状态码应为 1");

      PointListReply list = queryPointList(db, actor);
      check(list.result() == 0 && list.entries().size() == 2, "PointList 应含发奖与账本两行");
      check(
          countByStatus(list.entries(), STATUS_CLAIM_PAYOUT) == 1
              && countByStatus(list.entries(), STATUS_CLAIMED) == 1,
          "PointList 应保留 STATUS_CLAIM_PAYOUT(2) 与 STATUS_CLAIMED(1)");
    } finally {
      cleanup(db, dbPath);
    }
  }

  private static void verifyFullRefundRevokedAndClawback() throws Exception {
    Path dbPath = Files.createTempFile("kz-point-full-refund-", ".db");
    Database db = openSoloDb(dbPath);
    try {
      seedBaseSchema(db, true);
      FeatureDb featureDb = new FeatureDb(db);
      Session actor = makeSession(101, 1L, "RefundAllUser");

      // 订单1：未领返点直接退单 -> REVOKED；订单2：领返点后退单 -> CLAWBACK
      check(featureDb.soloPurchase(1L, 101L, "refund_potion_1000").ok(), "订单1购买应成功");
      check(cancelPurchase(db, actor, queryLatestStorageId(db, 101)) == 0, "订单1退单应成功");
      check(featureDb.soloPurchase(1L, 101L, "refund_potion_1000").ok(), "订单2购买应成功");
      long storage2 = queryLatestStorageId(db, 101);
      check(claimRebates(db, actor).result() == 0, "订单2领返点应成功");
      check(cancelPurchase(db, actor, storage2) == 0, "订单2退单应成功");

      check(
          queryLong(db, "SELECT COUNT(*) FROM p12_cashshop_point_ledger WHERE status='REVOKED'") == 1L
              && queryLong(db, "SELECT COUNT(*) FROM p12_cashshop_point_ledger WHERE status='CLAWBACK'") == 1L,
          "退单账本应分别落库为 REVOKED 与 CLAWBACK");
      check(
          queryLong(
                  db,
                  "SELECT COUNT(*) FROM cash_purchase_log"
                      + " WHERE account_id=1 AND result='OK'"
                      + " AND refund_storage_id IS NOT NULL AND refunded_at IS NOT NULL")
              == 2L,
          "退单日志保留 result='OK' 且写入退单列");

      PointRefundReply snapshot = queryRefundSnapshot(db, actor);
      check(snapshot.result() == 0 && snapshot.chargedInfos().isEmpty(), "全额退单 ChargedInfos 应为空");
      check(snapshot.pointRefunds().size() == 2, "PointRefunds 应保留两笔退单明细");
      check(
          countRefundByStatus(snapshot.pointRefunds(), STATUS_VOIDED) == 2,
          "PointRefunds 中 REVOKED/CLAWBACK 均应编码为 STATUS_VOIDED(3)");

      PointListReply list = queryPointList(db, actor);
      check(
          list.result() == 0
              && countByStatus(list.entries(), STATUS_VOIDED) == 2
              && countByStatus(list.entries(), STATUS_PENDING) == 0
              && countByStatus(list.entries(), STATUS_CLAIMED) == 0,
          "PointList 中两笔退单账本均应编码为 STATUS_VOIDED(3) 且无误显 PENDING");
    } finally {
      cleanup(db, dbPath);
    }
  }

  private static void verifyMixedActiveAndRefundedOrders() throws Exception {
    Path dbPath = Files.createTempFile("kz-point-mixed-", ".db");
    Database db = openSoloDb(dbPath);
    try {
      seedBaseSchema(db, true);
      FeatureDb featureDb = new FeatureDb(db);
      Session actor = makeSession(101, 1L, "MixedUser");

      check(featureDb.soloPurchase(1L, 101L, "refund_potion_1000").ok(), "混合-退单1购买应成功");
      check(cancelPurchase(db, actor, queryLatestStorageId(db, 101)) == 0, "混合-退单1应成功");

      check(featureDb.soloPurchase(1L, 101L, "refund_potion_1000").ok(), "混合-退单2购买应成功");
      long storage2 = queryLatestStorageId(db, 101);
      check(claimRebates(db, actor).result() == 0, "混合-退单2领返点应成功");
      check(cancelPurchase(db, actor, storage2) == 0, "混合-退单2应成功");

      check(featureDb.soloPurchase(1L, 101L, "refund_potion_1000").ok(), "混合-有效已领购买应成功");
      check(claimRebates(db, actor).result() == 0, "混合-有效已领领返点应成功");
      check(featureDb.soloPurchase(1L, 101L, "refund_potion_1000").ok(), "混合-有效待领购买应成功");

      PointRefundReply snapshot = queryRefundSnapshot(db, actor);
      check(snapshot.result() == 0 && snapshot.chargedInfos().size() == 1, "混合场景应返回1条汇总");
      assertCharged(snapshot.chargedInfos().get(0), 2000L, 100L, 50L, 50L, 2L, "混合有效订单汇总");
      check(
          snapshot.pointRefunds().size() == 4
              && countRefundByStatus(snapshot.pointRefunds(), STATUS_PENDING) == 1
              && countRefundByStatus(snapshot.pointRefunds(), STATUS_CLAIMED) == 1
              && countRefundByStatus(snapshot.pointRefunds(), STATUS_VOIDED) == 2,
          "混合场景 PointRefunds 状态分布应为 1 PENDING / 1 CLAIMED / 2 VOIDED");
    } finally {
      cleanup(db, dbPath);
    }
  }

  private static void verifyLegacyPurchaseLogWithoutRefundColumns() throws Exception {
    Path dbPath = Files.createTempFile("kz-point-legacy-", ".db");
    Database db = openSoloDb(dbPath);
    try {
      seedBaseSchema(db, false);
      exec(
          db,
          "INSERT INTO cash_purchase_log(account_id,character_id,product_id,price_point,"
              + "cash_point_after,result) VALUES(1,101,'legacy_pkg',600,4400,'OK')");
      Session actor = makeSession(101, 1L, "LegacyUser");
      PointRefundReply snapshot = queryRefundSnapshot(db, actor);
      check(snapshot.result() == 0 && snapshot.chargedInfos().size() == 1, "旧库结构查询不报错");
      assertCharged(snapshot.chargedInfos().get(0), 600L, 0L, 0L, 0L, 1L, "旧库历史消费汇总");
    } finally {
      cleanup(db, dbPath);
    }
  }

  private static void verifyFailClosedUnknownAndCaseStatuses() throws Exception {
    Path dbPath = Files.createTempFile("kz-point-failclosed-", ".db");
    Database db = openSoloDb(dbPath);
    try {
      seedBaseSchema(db, true);
      exec(
          db,
          "CREATE TABLE p12_cashshop_point_ledger("
              + "ledger_id INTEGER PRIMARY KEY AUTOINCREMENT, account_id INTEGER NOT NULL,"
              + " character_id INTEGER NOT NULL, purchase_log_id INTEGER NOT NULL DEFAULT 0,"
              + " oid_product INTEGER NOT NULL DEFAULT 0, spent_points INTEGER NOT NULL DEFAULT 0,"
              + " rebate_points INTEGER NOT NULL DEFAULT 0, status TEXT,"
              + " created_at INTEGER NOT NULL DEFAULT 0, claimed_at INTEGER NOT NULL DEFAULT 0)");
      exec(
          db,
          "INSERT INTO p12_cashshop_point_ledger(account_id,character_id,purchase_log_id,"
              + "oid_product,spent_points,rebate_points,status,created_at,claimed_at) VALUES"
              + "(1,101,1,2001,1000,50,'VOIDED',1000,0),"
              + "(1,101,2,2001,1000,50,'revoked',1001,0),"
              + "(1,101,3,2001,1000,50,'ClawBack',1002,0),"
              + "(1,101,4,2001,1000,50,'FUTURE_CANCELLED',1003,0),"
              + "(1,101,5,2001,1000,50,'',1004,0),"
              + "(1,101,6,2001,1000,50,NULL,1005,0)");
      Session actor = makeSession(101, 1L, "EdgeUser");

      PointRefundReply snapshot = queryRefundSnapshot(db, actor);
      check(snapshot.result() == 0 && snapshot.chargedInfos().isEmpty(), "异常作废态不应计入有效汇总");
      check(
          snapshot.pointRefunds().size() == 6
              && countRefundByStatus(snapshot.pointRefunds(), STATUS_VOIDED) == 6,
          "PointRefunds 中6条异常作废态均应 fail-closed 为 STATUS_VOIDED(3)");

      PointListReply list = queryPointList(db, actor);
      check(
          list.result() == 0 && countByStatus(list.entries(), STATUS_VOIDED) == 6,
          "PointList 中6条异常作废态均应 fail-closed 为 STATUS_VOIDED(3)");
    } finally {
      cleanup(db, dbPath);
    }
  }

  private static void seedBaseSchema(Database db, boolean withRefundColumns) throws Exception {
    exec(
        db,
        "CREATE TABLE account(id INTEGER PRIMARY KEY, login TEXT UNIQUE,"
            + " cash_point INTEGER NOT NULL DEFAULT 0,"
            + " bound_cash_point INTEGER NOT NULL DEFAULT 0, banned INTEGER NOT NULL DEFAULT 0)");
    exec(
        db,
        "CREATE TABLE game_character(id INTEGER PRIMARY KEY, account_id INTEGER, name TEXT,"
            + " class_id INTEGER NOT NULL DEFAULT 1, level INTEGER NOT NULL DEFAULT 70,"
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
            + " cash_option_id TEXT, item_row_id INTEGER NOT NULL DEFAULT 0,"
            + " item_id TEXT DEFAULT '', oid_product INTEGER NOT NULL DEFAULT 0,"
            + " product_name TEXT DEFAULT '', category TEXT NOT NULL DEFAULT 'CONSUME',"
            + " sub_category TEXT NOT NULL DEFAULT '', item_count INTEGER NOT NULL DEFAULT 1,"
            + " price_point INTEGER NOT NULL DEFAULT 1, discount_price INTEGER NOT NULL DEFAULT 0,"
            + " on_shelf INTEGER NOT NULL DEFAULT 1, purchase_limit INTEGER NOT NULL DEFAULT 0,"
            + " featured INTEGER NOT NULL DEFAULT 0, memo TEXT DEFAULT '',"
            + " sort INTEGER NOT NULL DEFAULT 0, usable_class INTEGER NOT NULL DEFAULT 0,"
            + " category_id INTEGER NOT NULL DEFAULT 0, expire_product INTEGER NOT NULL DEFAULT 0,"
            + " kpoint_limit INTEGER NOT NULL DEFAULT 0, account_max_quantity INTEGER NOT NULL DEFAULT 0,"
            + " purchase_interval INTEGER NOT NULL DEFAULT 0,"
            + " sale_period_start TEXT DEFAULT '', sale_period_end TEXT DEFAULT '',"
            + " is_refundable INTEGER NOT NULL DEFAULT 1, is_presentable INTEGER NOT NULL DEFAULT 0,"
            + " is_cash_usable INTEGER NOT NULL DEFAULT 1, is_kpoint_usable INTEGER NOT NULL DEFAULT 0,"
            + " is_mileage_usable INTEGER NOT NULL DEFAULT 0, is_gold_usable INTEGER NOT NULL DEFAULT 0,"
            + " is_relation_sort_desc INTEGER NOT NULL DEFAULT 0, product_type INTEGER NOT NULL DEFAULT 1,"
            + " product_tag INTEGER NOT NULL DEFAULT 0, limit_product_count INTEGER NOT NULL DEFAULT 0,"
            + " sold_count INTEGER NOT NULL DEFAULT 0, order_category INTEGER NOT NULL DEFAULT 0,"
            + " limit_week TEXT DEFAULT '', limit_time TEXT DEFAULT '',"
            + " is_buyable_vip INTEGER NOT NULL DEFAULT 0, is_new INTEGER NOT NULL DEFAULT 0)");
    String refundCols =
        withRefundColumns
            ? ", refund_storage_id INTEGER DEFAULT NULL, refunded_at INTEGER DEFAULT NULL"
            : "";
    exec(
        db,
        "CREATE TABLE cash_purchase_log(id INTEGER PRIMARY KEY AUTOINCREMENT,"
            + " account_id INTEGER, character_id INTEGER, product_id TEXT,"
            + " price_point INTEGER, cash_point_after INTEGER, result TEXT"
            + refundCols
            + ")");
    exec(db, "CREATE TABLE inventory_tab_map(tab_value INTEGER PRIMARY KEY, scope TEXT, code TEXT)");
    exec(
        db,
        "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, Name_cn TEXT,"
            + " InventoryTab TEXT, IconPath TEXT, IconPathByGrade_value TEXT,"
            + " EquipInfo_EquipPart TEXT)");
    exec(db, "INSERT INTO account(id,login,cash_point,bound_cash_point,banned) VALUES(1,'Tester',10000,0,0)");
    exec(
        db,
        "INSERT INTO game_character(id,account_id,name,class_id,level,gold,dia,delete_at,updated_at)"
            + " VALUES(101,1,'Tester',1,70,10000,0,NULL,'now')");
    exec(
        db,
        "INSERT INTO cash_product(product_id,item_row_id,item_id,oid_product,category,"
            + "item_count,price_point,on_shelf,is_refundable,is_cash_usable,product_type)"
            + " VALUES('refund_potion_1000',9001,'item_potion',2001,'CONSUME',1,1000,1,1,1,1)");
  }

  private static Database openSoloDb(Path dbPath) {
    return new Database(dbPath.toString(), SoloBalance.from(new Properties()));
  }

  private static Session makeSession(int charId, long accountId, String name) {
    Session s = new Session("cashshop-ledger-status-" + charId, null, null);
    s.characterId(charId);
    s.accountId(accountId);
    s.playerSerial(charId * 10);
    s.account(name);
    return s;
  }

  private static int cancelPurchase(Database db, Session actor, long storageId) {
    Packet reply =
        dispatchRaw(
            db,
            actor,
            P12EconomyService.OP_CASHSHOP_CANCEL_PURCHASE,
            new PacketWriter().u64(storageId).toByteArray());
    check(reply != null, "0x5706 退单应返回回包");
    Map<String, Object> decoded =
        P12BinaryWireCodec.decodeReply(
            P12BinaryWireCodec.route(P12EconomyService.OP_CASHSHOP_CANCEL_PURCHASE), reply.body());
    return ((Number) decoded.get("Result")).intValue();
  }

  private static PointRefundReply queryRefundSnapshot(Database db, Session actor) {
    return decodePointRefundReply(
        dispatchRaw(db, actor, P12EconomyService.OP_CASHSHOP_POINT_REFUND_LIST, new byte[0]));
  }

  private static PointRefundReply claimRebates(Database db, Session actor) {
    return decodePointRefundReply(
        dispatchRaw(
            db,
            actor,
            P12EconomyService.OP_CASHSHOP_POINT_REFUND_LIST,
            new PacketWriter().u32(1).toByteArray()));
  }

  private static PointListReply queryPointList(Database db, Session actor) {
    return decodePointListReply(
        dispatchRaw(db, actor, P12EconomyService.OP_CASHSHOP_POINT_LIST, new byte[0]));
  }

  private static Packet dispatchRaw(Database db, Session actor, int opcode, byte[] body) {
    List<Packet> sink = new ArrayList<>();
    P12WaveRouter.dispatch(db, actor, new Packet(opcode, body), sink::add);
    return sink.isEmpty() ? null : sink.get(0);
  }

  private static PointRefundReply decodePointRefundReply(Packet reply) {
    check(reply != null && reply.opcode() == 0x3E6F, "0x1BAD 回包 opcode 应为 0x3E6F");
    PacketReader r = new PacketReader(reply.body());
    int result = (int) r.u32();
    check(r.u16() == 57525 && r.u16() == P12BinaryWireCodec.ARRAY_TYPE_TAG, "ChargedInfos 头匹配");
    int chargedCount = (int) r.u32();
    List<ChargedInfo> charged = new ArrayList<>(chargedCount);
    for (int i = 0; i < chargedCount; i++) {
      check(
          r.u16() == P12BinaryWireCodec.itemTag16(i)
              && r.u16() == P12EconomyService.CHARGED_INFO_ENTRY_TYPE16,
          "ChargedInfos 项头匹配");
      charged.add(new ChargedInfo(r.u64(), r.u64(), r.u64(), r.u64(), r.u64(), r.u32(), r.u64()));
    }
    check(r.u16() == 14859 && r.u16() == P12BinaryWireCodec.ARRAY_TYPE_TAG, "PointRefunds 头匹配");
    int refundCount = (int) r.u32();
    List<PointRefund> refunds = new ArrayList<>(refundCount);
    for (int i = 0; i < refundCount; i++) {
      check(
          r.u16() == P12BinaryWireCodec.itemTag16(i)
              && r.u16() == P12EconomyService.POINT_REFUND_ENTRY_TYPE16,
          "PointRefunds 项头匹配");
      refunds.add(
          new PointRefund(r.u64(), r.u64(), r.u32(), r.u32(), r.u32(), r.u8(), r.u64(), r.u64()));
    }
    check(r.remaining() == 0, "0x3E6F 无尾部多余字节");
    return new PointRefundReply(result, charged, refunds);
  }

  private static PointListReply decodePointListReply(Packet reply) {
    check(reply != null && reply.opcode() == 0x6F74, "0xC9FE 回包 opcode 应为 0x6F74");
    PacketReader r = new PacketReader(reply.body());
    int result = (int) r.u32();
    check(r.u16() == 39153 && r.u16() == P12BinaryWireCodec.ARRAY_TYPE_TAG, "PointList 头匹配");
    int count = (int) r.u32();
    List<PointListEntry> entries = new ArrayList<>(count);
    for (int i = 0; i < count; i++) {
      check(
          r.u16() == P12BinaryWireCodec.itemTag16(i)
              && r.u16() == P12EconomyService.POINT_LIST_ENTRY_TYPE16,
          "PointList 项头匹配");
      entries.add(new PointListEntry(r.u64(), r.u32(), r.u32(), r.u32(), r.u8(), r.u64(), r.u64()));
    }
    check(r.remaining() == 0, "0x6F74 无尾部多余字节");
    return new PointListReply(result, entries);
  }

  private static void assertCharged(
      ChargedInfo info,
      long spent,
      long rebate,
      long pending,
      long claimed,
      long count,
      String label) {
    check(
        info.totalSpent() == spent
            && info.totalRebate() == rebate
            && info.pendingRebate() == pending
            && info.claimedRebate() == claimed
            && info.purchaseCount() == count,
        label
            + " 不匹配: actual="
            + info);
  }

  private static long countByStatus(List<PointListEntry> entries, int statusCode) {
    return entries.stream().filter(e -> e.statusCode() == statusCode).count();
  }

  private static long countRefundByStatus(List<PointRefund> rows, int statusCode) {
    return rows.stream().filter(r -> r.statusCode() == statusCode).count();
  }

  private static long queryLatestStorageId(Database db, int characterId) throws Exception {
    return queryLong(
        db, "SELECT MAX(id) FROM character_cash_storage WHERE character_id=?", characterId);
  }

  private static long queryLong(Database db, String sql, Object... args) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static void exec(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static void cleanup(Database db, Path dbPath) throws Exception {
    P12WaveRouter.shutdownBatchEngine(db);
    P12EconomyService.clearArbitrageCache(db);
    db.close();
    Files.deleteIfExists(dbPath);
    Files.deleteIfExists(Path.of(dbPath + "-wal"));
    Files.deleteIfExists(Path.of(dbPath + "-shm"));
  }

  private static void check(boolean cond, String label) {
    assertions++;
    if (!cond) {
      throw new AssertionError("CashShopPointLedgerStatusRegression failed: " + label);
    }
  }
}
