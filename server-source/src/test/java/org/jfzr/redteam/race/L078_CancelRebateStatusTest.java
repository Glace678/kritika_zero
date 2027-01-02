// 【模块职责】在独立临时 SQLite 上复现并双路径对照存量返点账本汇总误报与 L078_RebateLedgerStatusGuard 防线胶囊输出。
// 【上游入口与下游输出】驱动 FeatureDb.soloPurchase、P12WaveRouter（0x5706/0x1BAD）、存量 loadPointRefundSnapshot 与防线胶囊。
// 【线程模型与不变量】单测独占临时目录并在结束时清理；不触碰正式存档与存量源码，断言退单后汇总为 0 且终态码为 3。
// 【安全修改指南】以 python3 server-source/build.py 编译后执行 java -ea org.jfzr.redteam.race.L078_CancelRebateStatusTest。

package org.jfzr.redteam.race;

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
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.FeatureDb;
import org.jfzr.feature.FeatureService;
import org.jfzr.feature.P12EconomyService;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.redteam.guards.L078_RebateLedgerStatusGuard;
import org.jfzr.redteam.guards.L078_RebateLedgerStatusGuard.GuardedLedgerSummary;
import org.jfzr.redteam.guards.L078_RebateLedgerStatusGuard.GuardedPointRefundSnapshot;
import org.jfzr.redteam.guards.L078_RebateLedgerStatusGuard.GuardedRefundRow;
import org.jfzr.session.Session;

public final class L078_CancelRebateStatusTest {
  private static final long ACCOUNT_ID = 7801L;
  private static final int CHAR_ID = 78001;
  private static final String PRODUCT_ID = "l078_refundable_1000";
  private static final long PRODUCT_OID = 978100L;
  private static final int PRODUCT_PRICE = 1000;
  private static int assertions;

  private L078_CancelRebateStatusTest() {}

  private record LegacyChargedInfo(
      long totalSpentPoints,
      long totalRebatePoints,
      long pendingRebatePoints,
      long claimedRebatePoints,
      int purchaseCount) {}

  private record LegacySnapshotView(
      List<LegacyChargedInfo> chargedInfos, List<Integer> statusCodes) {}

  private static void check(boolean cond, String label) {
    assertions++;
    if (!cond) {
      throw new AssertionError("L078_CancelRebateStatusTest failed: " + label);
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

  private static Session makeSession() {
    Session s = new Session("l078-" + CHAR_ID, null, null);
    s.characterId(CHAR_ID);
    s.accountId(ACCOUNT_ID);
    s.playerSerial(CHAR_ID * 10);
    s.account("L078Tester");
    return s;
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

  private static LegacySnapshotView invokeLegacySnapshot(P12WaveStateDao stateDao, int characterId)
      throws Exception {
    Class<?> txClass = Class.forName("org.jfzr.feature.P12EntitlementTransactions");
    Method loadMethod =
        txClass.getDeclaredMethod("loadPointRefundSnapshot", P12WaveStateDao.class, int.class);
    loadMethod.setAccessible(true);
    Object snapshot = loadMethod.invoke(null, stateDao, characterId);

    Method chargedMethod = snapshot.getClass().getDeclaredMethod("chargedInfos");
    chargedMethod.setAccessible(true);
    List<?> rawCharged = (List<?>) chargedMethod.invoke(snapshot);
    List<LegacyChargedInfo> chargedOut = new ArrayList<>(rawCharged.size());
    for (Object item : rawCharged) {
      chargedOut.add(
          new LegacyChargedInfo(
              readRecordLong(item, "totalSpentPoints"),
              readRecordLong(item, "totalRebatePoints"),
              readRecordLong(item, "pendingRebatePoints"),
              readRecordLong(item, "claimedRebatePoints"),
              readRecordInt(item, "purchaseCount")));
    }

    Method refundsMethod = snapshot.getClass().getDeclaredMethod("pointRefunds");
    refundsMethod.setAccessible(true);
    List<?> rawRefunds = (List<?>) refundsMethod.invoke(snapshot);
    List<Integer> statusCodes = new ArrayList<>(rawRefunds.size());
    for (Object item : rawRefunds) {
      statusCodes.add(readRecordInt(item, "statusCode"));
    }
    return new LegacySnapshotView(List.copyOf(chargedOut), List.copyOf(statusCodes));
  }

  private static long readRecordLong(Object record, String accessor) throws Exception {
    Method m = record.getClass().getDeclaredMethod(accessor);
    m.setAccessible(true);
    return ((Number) m.invoke(record)).longValue();
  }

  private static int readRecordInt(Object record, String accessor) throws Exception {
    Method m = record.getClass().getDeclaredMethod(accessor);
    m.setAccessible(true);
    return ((Number) m.invoke(record)).intValue();
  }

  private static void seedMinimalLedgerSchema(Database db) throws Exception {
    exec(db, "CREATE TABLE account(id INTEGER PRIMARY KEY, login TEXT UNIQUE,"
        + " cash_point INTEGER NOT NULL DEFAULT 0, bound_cash_point INTEGER NOT NULL DEFAULT 0,"
        + " banned INTEGER NOT NULL DEFAULT 0)");
    exec(db, "CREATE TABLE game_character(id INTEGER PRIMARY KEY, account_id INTEGER,"
        + " name TEXT, class_id INTEGER NOT NULL DEFAULT 1, level INTEGER NOT NULL DEFAULT 70,"
        + " gold INTEGER NOT NULL DEFAULT 0, dia INTEGER NOT NULL DEFAULT 0,"
        + " delete_at TEXT, updated_at TEXT)");
    exec(db, "CREATE TABLE p12_cashshop_point_ledger("
        + "ledger_id INTEGER PRIMARY KEY AUTOINCREMENT,"
        + "purchase_log_id INTEGER NOT NULL UNIQUE,"
        + "account_id INTEGER NOT NULL,"
        + "character_id INTEGER NOT NULL,"
        + "oid_product INTEGER NOT NULL DEFAULT 0,"
        + "spent_points INTEGER NOT NULL,"
        + "rebate_points INTEGER NOT NULL,"
        + "status TEXT NOT NULL DEFAULT 'PENDING',"
        + "created_at INTEGER NOT NULL,"
        + "claimed_at INTEGER NOT NULL DEFAULT 0)");
    exec(db, "INSERT INTO account(id,login,cash_point,bound_cash_point,banned)"
        + " VALUES(" + ACCOUNT_ID + ",'L078Tester',5000,0,0)");
    exec(db, "INSERT INTO game_character(id,account_id,name,class_id,level,gold,dia,delete_at,updated_at)"
        + " VALUES(" + CHAR_ID + "," + ACCOUNT_ID + ",'L078Hero',1,70,10000,0,NULL,'now')");
  }

  private static void seedFullShopSchema(Database db) throws Exception {
    seedMinimalLedgerSchema(db);
    exec(db, "CREATE TABLE account_vip(account_id INTEGER PRIMARY KEY,"
        + " vip_step INTEGER NOT NULL DEFAULT 0, membership_expire TEXT DEFAULT '')");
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
    exec(db, "INSERT INTO cash_product(product_id,item_row_id,item_id,oid_product,category,"
        + "item_count,price_point,on_shelf,is_refundable,is_cash_usable,product_type,is_buyable_vip)"
        + " VALUES('" + PRODUCT_ID + "',9781,'item_l078'," + PRODUCT_OID + ",'CONSUME',1,"
        + PRODUCT_PRICE + ",1,1,1,1,0)");
  }

  private static void insertLedgerRow(
      Database db, long purchaseLogId, long spent, long rebate, String status, long createdAt)
      throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "INSERT INTO p12_cashshop_point_ledger("
                    + "purchase_log_id, account_id, character_id, oid_product,"
                    + " spent_points, rebate_points, status, created_at, claimed_at)"
                    + " VALUES(?, ?, ?, ?, ?, ?, ?, ?, 0)")) {
      ps.setLong(1, purchaseLogId);
      ps.setLong(2, ACCOUNT_ID);
      ps.setInt(3, CHAR_ID);
      ps.setLong(4, PRODUCT_OID);
      ps.setLong(5, spent);
      ps.setLong(6, rebate);
      ps.setString(7, status);
      ps.setLong(8, createdAt);
      ps.executeUpdate();
    }
  }

  private static void testStatusCodeMappingContract() {
    check(
        L078_RebateLedgerStatusGuard.EXCLUDED_TERMINAL_STATUSES.equals(
            java.util.Set.of("VOIDED", "REVOKED", "CLAWBACK")),
        "终态集合必须精确为 VOIDED/REVOKED/CLAWBACK");
    check(L078_RebateLedgerStatusGuard.mapLedgerStatusCode("PENDING") == 0, "PENDING -> 0");
    check(L078_RebateLedgerStatusGuard.mapLedgerStatusCode(" pending ") == 0, "trimmed pending -> 0");
    check(L078_RebateLedgerStatusGuard.mapLedgerStatusCode("CLAIMED") == 1, "CLAIMED -> 1");
    check(L078_RebateLedgerStatusGuard.mapLedgerStatusCode("claimed") == 1, "lowercase claimed -> 1");
    check(L078_RebateLedgerStatusGuard.mapLedgerStatusCode("VOIDED") == 3, "VOIDED -> 3");
    check(L078_RebateLedgerStatusGuard.mapLedgerStatusCode("REVOKED") == 3, "REVOKED -> 3");
    check(L078_RebateLedgerStatusGuard.mapLedgerStatusCode("CLAWBACK") == 3, "CLAWBACK -> 3");
    check(L078_RebateLedgerStatusGuard.mapLedgerStatusCode(null) == 3, "null -> fail-closed 3");
    check(L078_RebateLedgerStatusGuard.mapLedgerStatusCode("") == 3, "empty -> fail-closed 3");
    check(L078_RebateLedgerStatusGuard.mapLedgerStatusCode("   ") == 3, "blank -> fail-closed 3");
    check(L078_RebateLedgerStatusGuard.mapLedgerStatusCode("UNKNOWN") == 3, "unknown -> fail-closed 3");
  }

  /**
   * Repro 4 dual-path comparison: two 1000-point cancelled orders (1 CLAWBACK + 1 REVOKED with
   * 50 rebate_points each) -> legacy snapshot falsely reports 2000/100/2 with statusCode=0, while
   * L078_RebateLedgerStatusGuard strictly returns 0/0/0 and statusCode=3.
   */
  private static void testDualPathDirectLedgerRepro(Path tmpDir) throws Exception {
    Path dbPath = tmpDir.resolve("repro-direct.db");
    try (Database db = new Database(dbPath.toString(), SoloBalance.from(new Properties()))) {
      seedMinimalLedgerSchema(db);
      insertLedgerRow(db, 1001L, 1000L, 50L, "CLAWBACK", 1_700_000_001_000L);
      insertLedgerRow(db, 1002L, 1000L, 50L, "REVOKED", 1_700_000_002_000L);

      P12WaveStateDao dao = new P12WaveStateDao(db);
      LegacySnapshotView legacy = invokeLegacySnapshot(dao, CHAR_ID);
      check(legacy.chargedInfos().size() == 1, "存量路径对两笔退单误报 1 条汇总记录");
      LegacyChargedInfo legacyInfo = legacy.chargedInfos().get(0);
      check(legacyInfo.totalSpentPoints() == 2000L, "存量路径误报 totalSpentPoints=2000");
      check(legacyInfo.totalRebatePoints() == 100L, "存量路径误报 totalRebatePoints=100");
      check(legacyInfo.purchaseCount() == 2, "存量路径误报 purchaseCount=2");
      check(legacy.statusCodes().size() == 2, "存量路径返回 2 条明细");
      check(
          legacy.statusCodes().stream().allMatch(code -> code == 0),
          "存量路径将 CLAWBACK/REVOKED 全部误映射为 STATUS_PENDING(0)");

      try (Connection conn = db.open()) {
        GuardedLedgerSummary summary =
            L078_RebateLedgerStatusGuard.readGuardedSummary(conn, ACCOUNT_ID);
        check(summary.totalSpentPoints() == 0L, "防线胶囊汇总 totalSpentPoints=0");
        check(summary.totalRebatePoints() == 0L, "防线胶囊汇总 totalRebatePoints=0");
        check(summary.pendingRebatePoints() == 0L, "防线胶囊汇总 pendingRebatePoints=0");
        check(summary.claimedRebatePoints() == 0L, "防线胶囊汇总 claimedRebatePoints=0");
        check(summary.purchaseCount() == 0, "防线胶囊汇总 purchaseCount=0");
      }

      GuardedPointRefundSnapshot guarded =
          L078_RebateLedgerStatusGuard.loadGuardedPointRefundSnapshot(dao, CHAR_ID);
      check(guarded.chargedInfos().isEmpty(), "防线胶囊快照无有效消费时 chargedInfos 为空");
      check(guarded.pointRefunds().size() == 2, "防线胶囊保留 2 条历史明细供展示");
      check(
          guarded.pointRefunds().stream()
              .allMatch(row -> row.statusCode() == L078_RebateLedgerStatusGuard.STATUS_VOIDED),
          "防线胶囊将 CLAWBACK 与 REVOKED 全部映射为 STATUS_VOIDED(3)");
    }
  }

  private static void buyAndCancelOrder(
      Database db, FeatureDb featureDb, Session actor, boolean claimBeforeCancel, String expectedStatus)
      throws Exception {
    FeatureService.Result buy = featureDb.soloPurchase(ACCOUNT_ID, CHAR_ID, PRODUCT_ID);
    check(buy.ok(), "E2E 购买 1000 点商品成功 (" + expectedStatus + ")");
    long storageId =
        queryLong(db, "SELECT MAX(id) FROM character_cash_storage WHERE character_id = ?", CHAR_ID);
    long logId =
        queryLong(
            db, "SELECT purchase_log_id FROM cash_purchase_order_meta WHERE storage_id = ?", storageId);
    if (claimBeforeCancel) {
      int claimRes =
          dispatchResult(
              db, actor, P12EconomyService.OP_CASHSHOP_POINT_REFUND_LIST,
              new PacketWriter().u32(1).toByteArray());
      check(claimRes == 0, "E2E 领取返点成功");
    }
    int cancelRes =
        dispatchResult(
            db, actor, P12EconomyService.OP_CASHSHOP_CANCEL_PURCHASE,
            new PacketWriter().u64(storageId).toByteArray());
    check(cancelRes == 0, "E2E 撤单成功 (" + expectedStatus + ")");
    String actualStatus =
        queryString(db, "SELECT status FROM p12_cashshop_point_ledger WHERE purchase_log_id = ?", logId);
    check(expectedStatus.equals(actualStatus), "E2E 返点行置为 " + expectedStatus);
  }

  /**
   * End-to-end CashShopStore purchase + claim + cancel flow: 1 claimed-then-cancelled (CLAWBACK)
   * and 1 pending-then-cancelled (REVOKED) order of 1000 points each.
   */
  private static void testEndToEndCancelFlowDualPath(Path tmpDir) throws Exception {
    Path dbPath = tmpDir.resolve("repro-e2e.db");
    Database db = new Database(dbPath.toString(), SoloBalance.from(new Properties()));
    try {
      seedFullShopSchema(db);
      FeatureDb featureDb = new FeatureDb(db);
      Session actor = makeSession();

      buyAndCancelOrder(db, featureDb, actor, true, "CLAWBACK");
      buyAndCancelOrder(db, featureDb, actor, false, "REVOKED");

      P12WaveStateDao dao = new P12WaveStateDao(db);
      LegacySnapshotView legacy = invokeLegacySnapshot(dao, CHAR_ID);
      check(legacy.chargedInfos().size() == 1, "E2E 存量路径仍输出虚高汇总");
      check(legacy.chargedInfos().get(0).totalSpentPoints() == 2000L, "E2E 存量路径虚报 totalSpentPoints=2000");
      check(legacy.chargedInfos().get(0).totalRebatePoints() == 50L, "E2E 存量路径虚报 totalRebatePoints=50");
      check(legacy.chargedInfos().get(0).purchaseCount() == 2, "E2E 存量路径虚报 purchaseCount=2");
      check(
          legacy.statusCodes().size() == 2 && legacy.statusCodes().stream().allMatch(c -> c == 0),
          "E2E 存量路径将两笔退单状态码均误报为 0");

      try (Connection conn = db.open()) {
        long[] active = L078_RebateLedgerStatusGuard.readActiveLedgerSummary(conn, ACCOUNT_ID);
        check(active[0] == 0L && active[1] == 0L && active[2] == 0L, "E2E 防线胶囊汇总严格归零");
      }
      GuardedPointRefundSnapshot guarded =
          L078_RebateLedgerStatusGuard.loadGuardedPointRefundSnapshot(dao, CHAR_ID);
      check(guarded.chargedInfos().isEmpty(), "E2E 防线胶囊无有效订单");
      check(guarded.pointRefunds().size() == 2, "E2E 防线胶囊返回 2 条退单明细");
      check(
          guarded.pointRefunds().stream()
              .allMatch(row -> row.statusCode() == L078_RebateLedgerStatusGuard.STATUS_VOIDED),
          "E2E 防线胶囊两笔退单状态码均为 3");
    } finally {
      P12WaveRouter.shutdownBatchEngine(db);
      P12EconomyService.clearArbitrageCache(db);
      db.close();
    }
  }

  /** Verifies normal PENDING and CLAIMED orders remain accurately counted alongside all 3 terminals. */
  private static void testMixedFiveStatesPreservesActiveOrders(Path tmpDir) throws Exception {
    Path dbPath = tmpDir.resolve("repro-mixed.db");
    try (Database db = new Database(dbPath.toString(), SoloBalance.from(new Properties()))) {
      seedMinimalLedgerSchema(db);
      insertLedgerRow(db, 2001L, 1000L, 50L, "PENDING", 1_700_000_010_000L);
      insertLedgerRow(db, 2002L, 2000L, 100L, "CLAIMED", 1_700_000_020_000L);
      insertLedgerRow(db, 2003L, 400L, 20L, "VOIDED", 1_700_000_030_000L);
      insertLedgerRow(db, 2004L, 1000L, 50L, "REVOKED", 1_700_000_040_000L);
      insertLedgerRow(db, 2005L, 1000L, 50L, "CLAWBACK", 1_700_000_050_000L);

      P12WaveStateDao dao = new P12WaveStateDao(db);
      GuardedPointRefundSnapshot snapshot =
          L078_RebateLedgerStatusGuard.loadGuardedPointRefundSnapshot(dao, CHAR_ID);
      check(snapshot.chargedInfos().size() == 1, "混合五态下存在有效订单，返回 1 条汇总");
      GuardedLedgerSummary summary = snapshot.chargedInfos().get(0);
      check(summary.purchaseCount() == 2, "混合五态有效订单数仅计 PENDING+CLAIMED = 2");
      check(summary.totalSpentPoints() == 3000L, "混合五态有效消费额 = 3000");
      check(summary.totalRebatePoints() == 150L, "混合五态有效返点额 = 150 (5%)");
      check(summary.pendingRebatePoints() == 50L, "混合五态待领返点 = 50");
      check(summary.claimedRebatePoints() == 100L, "混合五态已领返点 = 100");
      check(summary.latestTimestamp() == 1_700_000_020_000L, "混合五态最新有效时间戳取有效单最大值");

      check(snapshot.pointRefunds().size() == 5, "明细列表返回全部 5 条记录");
      for (GuardedRefundRow row : snapshot.pointRefunds()) {
        if ("PENDING".equals(row.rawStatus())) {
          check(row.statusCode() == 0, "混合五态明细 PENDING -> 0");
        } else if ("CLAIMED".equals(row.rawStatus())) {
          check(row.statusCode() == 1, "混合五态明细 CLAIMED -> 1");
        } else {
          check(row.statusCode() == 3, "混合五态明细终态 " + row.rawStatus() + " -> 3");
        }
      }
    }
  }

  public static void main(String[] args) throws Exception {
    Path tmpDir = Files.createTempDirectory("l078-cancel-rebate-status-");
    try {
      testStatusCodeMappingContract();
      testDualPathDirectLedgerRepro(tmpDir);
      testEndToEndCancelFlowDualPath(tmpDir);
      testMixedFiveStatesPreservesActiveOrders(tmpDir);
      System.out.println("PASS L078_CancelRebateStatusTest (" + assertions + " assertions)");
    } finally {
      try (var stream = Files.list(tmpDir)) {
        for (Path p : stream.toList()) {
          Files.deleteIfExists(p);
        }
      }
      Files.deleteIfExists(tmpDir);
    }
  }
}
