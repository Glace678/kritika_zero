// 【模块职责】回归测试 0x5706 撤单的页签隔离、订单一对一实付绑定、拆单非正数堆叠拦截与 32 位余额防溢出守卫。
// 【上游入口与下游输出】调用公开入口 FeatureDb.soloPurchase 与 P12WaveRouter.dispatch，在隔离临时 SQLite 上校验资产守恒与回包。
// 【线程模型与不变量】单测独占临时库与角色，不触碰真实存档；失败撤单必须完整回滚，不产生套利、赠品变现或整型回绕。
// 【安全修改指南】以 java -ea org.jfzr.hardening.L146CancelTabOrderGuardTest 运行，校验全部 4 组守卫断言。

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

public final class L146CancelTabOrderGuardTest {
  private static int assertions;

  private L146CancelTabOrderGuardTest() {}

  private static void check(boolean cond, String label) {
    assertions++;
    if (!cond) {
      throw new AssertionError("L146CancelTabOrderGuardTest failed: " + label);
    }
  }

  private static Session makeSession(int charId, long accountId, String name) {
    Session s = new Session("l146-guard-" + charId, null, null);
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
        return rs.next() ? rs.getString(1) : null;
      }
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
        + " name TEXT, class_id INTEGER NOT NULL DEFAULT 1, level INTEGER NOT NULL DEFAULT 40,"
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
        + " VALUES(1,'L146Tester',10000,0,0)");
    exec(db, "INSERT INTO game_character(id,account_id,name,class_id,level,gold,dia,delete_at,updated_at)"
        + " VALUES(101,1,'L146Hero',1,40,0,0,NULL,'now')");
    exec(db, "INSERT INTO cash_product(product_id,oid_product,item_row_id,item_id,category,"
        + "price_point,on_shelf,is_cash_usable,is_refundable,item_count) VALUES"
        + "('prod_price_shift',50001,1001,'ITEM_SHIFT','CONSUME',100,1,1,1,1),"
        + "('prod_stack5',50002,1002,'ITEM_STACK5','CONSUME',250,1,1,1,5),"
        + "('prod_overflow',50003,1003,'ITEM_OVERFLOW','CONSUME',100,1,1,1,1)");
  }

  private static void testCase1NonPurchaseTabAndUnboundReward(Database db, FeatureDb featureDb, Session actor)
      throws Exception {
    FeatureService.Result paid = featureDb.soloPurchase(1L, 101L, "prod_price_shift");
    check(paid.ok(), "case1 prerequisite soloPurchase succeeds");
    long cashAfterBuy = queryLong(db, "SELECT cash_point FROM account WHERE id=1");

    // Insert an EVENT-tab gift with the same product_id while an OK purchase log exists.
    exec(db, "INSERT INTO character_cash_storage(id,character_id,item_row_id,item_id,product_id,"
        + "status,tab,slot_index,stack_count) VALUES(8001,101,1001,'ITEM_SHIFT','prod_price_shift',"
        + "'STORED','EVENT',0,1)");
    int eventResult = dispatchCancel(db, actor, 8001L);
    check(eventResult == 1, "case1 EVENT tab storage item cancel returns Result=1");
    check("STORED".equals(queryString(db, "SELECT status FROM character_cash_storage WHERE id=8001")),
        "case1 EVENT tab item remains STORED");
    check(queryLong(db, "SELECT cash_point FROM account WHERE id=1") == cashAfterBuy,
        "case1 EVENT tab cancel leaves balance unchanged");

    // Insert a PURCHASE-tab reward item with no cash_purchase_order_meta row (simulates grantStorageRewardInTx).
    exec(db, "INSERT INTO character_cash_storage(id,character_id,item_row_id,item_id,product_id,"
        + "status,tab,slot_index,stack_count) VALUES(8002,101,1001,'ITEM_SHIFT','prod_price_shift',"
        + "'STORED','PURCHASE',99,1)");
    int rewardResult = dispatchCancel(db, actor, 8002L);
    check(rewardResult == 1, "case1 unmapped PURCHASE reward cancel returns Result=1");
    check("STORED".equals(queryString(db, "SELECT status FROM character_cash_storage WHERE id=8002")),
        "case1 unmapped reward item remains STORED");
    check(queryLong(db, "SELECT cash_point FROM account WHERE id=1") == cashAfterBuy,
        "case1 unmapped reward cancel leaves balance unchanged");
  }

  private static void testCase2CrossPriceArbitrageBlocked(Database db, FeatureDb featureDb, Session actor)
      throws Exception {
    exec(db, "UPDATE account SET cash_point=10000 WHERE id=1");
    exec(db, "UPDATE cash_product SET price_point=100 WHERE product_id='prod_price_shift'");

    FeatureService.Result buy1 = featureDb.soloPurchase(1L, 101L, "prod_price_shift");
    check(buy1.ok() && buy1.cashAfter() == 9900, "case2 buy S1 at 100 succeeds");
    long s1 = queryLong(db, "SELECT MAX(id) FROM character_cash_storage WHERE character_id=101 AND tab='PURCHASE'");

    exec(db, "UPDATE cash_product SET price_point=500 WHERE product_id='prod_price_shift'");
    FeatureService.Result buy2 = featureDb.soloPurchase(1L, 101L, "prod_price_shift");
    check(buy2.ok() && buy2.cashAfter() == 9400, "case2 buy S2 at 500 succeeds");
    long s2 = queryLong(db, "SELECT MAX(id) FROM character_cash_storage WHERE character_id=101 AND tab='PURCHASE'");
    check(s2 > s1, "case2 S2 has distinct storage_id > S1");

    // Cancel S1 first -> must refund exactly 100, NOT 500.
    check(dispatchCancel(db, actor, s1) == 0, "case2 cancel S1 succeeds");
    check(queryLong(db, "SELECT cash_point FROM account WHERE id=1") == 9500L,
        "case2 cancel S1 refunded exact paid 100");
    check("REFUNDED".equals(queryString(db, "SELECT status FROM character_cash_storage WHERE id=?", s1)),
        "case2 S1 status is REFUNDED");

    // Cancel S2 -> must refund exactly 500, returning balance to 10000 (net change = 0).
    check(dispatchCancel(db, actor, s2) == 0, "case2 cancel S2 succeeds");
    check(queryLong(db, "SELECT cash_point FROM account WHERE id=1") == 10000L,
        "case2 cancel S2 refunded exact paid 500 with zero net arbitrage");

    // Replay cancel S1 -> must fail without changing balance.
    check(dispatchCancel(db, actor, s1) == 1, "case2 replay cancel S1 returns Result=1");
    check(queryLong(db, "SELECT cash_point FROM account WHERE id=1") == 10000L,
        "case2 replay cancel S1 leaves balance unchanged");
  }

  private static void testCase3StackCountGuard(Database db, FeatureDb featureDb, Session actor)
      throws Exception {
    exec(db, "UPDATE account SET cash_point=10000 WHERE id=1");
    FeatureService.Result buy = featureDb.soloPurchase(1L, 101L, "prod_stack5");
    check(buy.ok() && buy.cashAfter() == 9750, "case3 buy prod_stack5 (item_count=5) succeeds");
    long storageId = queryLong(db, "SELECT MAX(id) FROM character_cash_storage WHERE product_id='prod_stack5'");

    for (int badStack : new int[] {0, -1, 3}) {
      exec(db, "UPDATE character_cash_storage SET stack_count=" + badStack + " WHERE id=" + storageId);
      check(dispatchCancel(db, actor, storageId) == 1,
          "case3 stack_count=" + badStack + " rejected with Result=1");
      check("STORED".equals(queryString(db, "SELECT status FROM character_cash_storage WHERE id=?", storageId)),
          "case3 stack_count=" + badStack + " keeps status STORED");
      check(queryLong(db, "SELECT cash_point FROM account WHERE id=1") == 9750L,
          "case3 stack_count=" + badStack + " leaves balance unchanged");
    }

    exec(db, "UPDATE character_cash_storage SET stack_count=5 WHERE id=" + storageId);
    check(dispatchCancel(db, actor, storageId) == 0, "case3 full stack_count=5 allowed");
    check(queryLong(db, "SELECT cash_point FROM account WHERE id=1") == 10000L,
        "case3 full stack_count=5 refunds exact 250");
    check("REFUNDED".equals(queryString(db, "SELECT status FROM character_cash_storage WHERE id=?", storageId)),
        "case3 full stack_count=5 updates status to REFUNDED");
  }

  private static void testCase4CashOverflowGuard(Database db, FeatureDb featureDb, Session actor)
      throws Exception {
    exec(db, "UPDATE account SET cash_point=10000 WHERE id=1");
    FeatureService.Result buy = featureDb.soloPurchase(1L, 101L, "prod_overflow");
    check(buy.ok(), "case4 buy prod_overflow (price=100) succeeds");
    long storageId = queryLong(db, "SELECT MAX(id) FROM character_cash_storage WHERE product_id='prod_overflow'");

    long nearMax = (long) Integer.MAX_VALUE - 50L;
    exec(db, "UPDATE account SET cash_point=" + nearMax + " WHERE id=1");
    check(dispatchCancel(db, actor, storageId) == 1,
        "case4 cancel causing 32-bit cash_point overflow returns Result=1");
    check(queryLong(db, "SELECT cash_point FROM account WHERE id=1") == nearMax,
        "case4 cash_point remains Integer.MAX_VALUE - 50 after rollback");
    check("STORED".equals(queryString(db, "SELECT status FROM character_cash_storage WHERE id=?", storageId)),
        "case4 storage status remains STORED after rollback");
    check(queryString(db, "SELECT refunded_at FROM cash_purchase_order_meta WHERE storage_id=?", storageId) == null,
        "case4 cash_purchase_order_meta.refunded_at remains NULL after rollback");
  }

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("jfzr-l146-cancel-guard-");
    Path dbPath = dir.resolve("l146.db");
    Properties props = new Properties();
    props.setProperty("singleplayer.rebalance.enabled", "true");
    Database db = new Database(dbPath.toString(), SoloBalance.from(props));
    try {
      seedSchema(db);
      FeatureDb featureDb = new FeatureDb(db);
      Session actor = makeSession(101, 1L, "L146Tester");
      testCase1NonPurchaseTabAndUnboundReward(db, featureDb, actor);
      testCase2CrossPriceArbitrageBlocked(db, featureDb, actor);
      testCase3StackCountGuard(db, featureDb, actor);
      testCase4CashOverflowGuard(db, featureDb, actor);
      System.out.printf("{\"l146CancelTabOrderGuardAssertions\":%d,\"status\":\"PASS\"}%n", assertions);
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
