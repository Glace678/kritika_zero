// 【模块职责】验证商城撤单（0x5706）原子作废待领返利（REVOKED）与扣回已领返利（CLAWBACK）的闭环守恒。
// 【上游入口与下游输出】在隔离临时 SQLite 上调用 FeatureDb.soloPurchase 与 P12WaveRouter.dispatch 驱动 0x5706 / 0x1BAD。
// 【线程模型与不变量】单测独占临时库，验证购买-撤单-领返利、购买-领返利-撤单循环、异常返利倒挂拒退及 0 净退边界。
// 【安全修改指南（供人类与轻量 AI 阅读）】以 java -ea org.jfzr.hardening.L146CancelRebateClosureTest 运行，不触碰正式存档。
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
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.session.Session;

public final class L146CancelRebateClosureTest {
  private static final long ACCOUNT_ID = 10L;
  private static final int CHAR_ID = 1001;
  private static final String PRODUCT_ID = "l146_refundable_200";
  private static final long PRODUCT_OID = 900201L;
  private static final int PRODUCT_PRICE = 200;
  private static int assertions;

  private L146CancelRebateClosureTest() {}

  private static void check(boolean cond, String label) {
    assertions++;
    if (!cond) {
      throw new AssertionError("L146CancelRebateClosureTest failed: " + label);
    }
  }

  private static Session makeSession(int charId, long accountId, String name) {
    Session s = new Session("l146-" + charId, null, null);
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

    exec(db, "INSERT INTO account(id,login,cash_point,bound_cash_point,banned)"
        + " VALUES(" + ACCOUNT_ID + ",'L146Tester',1000,0,0)");
    exec(db, "INSERT INTO game_character(id,account_id,name,class_id,level,gold,dia,delete_at,updated_at)"
        + " VALUES(" + CHAR_ID + "," + ACCOUNT_ID + ",'L146Hero',1,70,10000,0,NULL,'now')");
    exec(db, "INSERT INTO cash_product(product_id,item_row_id,item_id,oid_product,category,"
        + "item_count,price_point,on_shelf,is_refundable,is_cash_usable,product_type,is_buyable_vip)"
        + " VALUES('" + PRODUCT_ID + "',9101,'item_l146', " + PRODUCT_OID + ",'CONSUME',1,"
        + PRODUCT_PRICE + ",1,1,1,1,0)");
  }

  private static void verifyBuyCancelThenClaim(Database db, FeatureDb featureDb, Session actor)
      throws Exception {
    exec(db, "UPDATE account SET cash_point = 1000 WHERE id = " + ACCOUNT_ID);
    FeatureService.Result buy = featureDb.soloPurchase(ACCOUNT_ID, CHAR_ID, PRODUCT_ID);
    check(buy.ok() && buy.cashAfter() == 800, "用例1：购买 200 点商品后余额为 800");

    long storageId = queryLong(db,
        "SELECT MAX(id) FROM character_cash_storage WHERE character_id = ?", CHAR_ID);
    long purchaseLogId = queryLong(db,
        "SELECT purchase_log_id FROM cash_purchase_order_meta WHERE storage_id = ?", storageId);
    check(storageId > 0L && purchaseLogId > 0L, "用例1：cash_purchase_order_meta 精确记录映射");
    check("PENDING".equals(queryString(db,
            "SELECT status FROM p12_cashshop_point_ledger WHERE purchase_log_id = ?", purchaseLogId)),
        "用例1：购买后返利记录状态为 PENDING");
    check(queryLong(db,
            "SELECT rebate_points FROM p12_cashshop_point_ledger WHERE purchase_log_id = ?",
            purchaseLogId) == 10L,
        "用例1：购买 200 点生成 5% 返利 10 点");

    int cancelRes = dispatchResult(
        db, actor, P12EconomyService.OP_CASHSHOP_CANCEL_PURCHASE,
        new PacketWriter().u64(storageId).toByteArray());
    check(cancelRes == 0, "用例1：0x5706 撤单成功");
    check(queryLong(db, "SELECT cash_point FROM account WHERE id = ?", ACCOUNT_ID) == 1000L,
        "用例1：未领返利撤单后全额恢复 1000 点券");
    check("REVOKED".equals(queryString(db,
            "SELECT status FROM p12_cashshop_point_ledger WHERE purchase_log_id = ?", purchaseLogId)),
        "用例1：撤单后返利记录状态原子置为 REVOKED");
    check(queryLong(db,
            "SELECT rebate_points FROM p12_cashshop_point_ledger WHERE purchase_log_id = ?",
            purchaseLogId) == 0L,
        "用例1：作废返利记录的 rebate_points 已清零");

    int claimRes = dispatchResult(
        db, actor, P12EconomyService.OP_CASHSHOP_POINT_REFUND_LIST,
        new PacketWriter().u32(1).toByteArray());
    check(claimRes == 1, "用例1：撤单后再执行 0x1BAD 领返利必须返回失败");
    check(queryLong(db, "SELECT cash_point FROM account WHERE id = ?", ACCOUNT_ID) == 1000L,
        "用例1：撤单后领返利余额保持 1000，净变化严格为 0");
  }

  private static void verifyBuyClaimThenCancelLoop(Database db, FeatureDb featureDb, Session actor)
      throws Exception {
    exec(db, "UPDATE account SET cash_point = 1000 WHERE id = " + ACCOUNT_ID);
    for (int round = 1; round <= 5; round++) {
      FeatureService.Result buy = featureDb.soloPurchase(ACCOUNT_ID, CHAR_ID, PRODUCT_ID);
      check(buy.ok() && buy.cashAfter() == 800,
          "用例2 第" + round + "轮：购买后余额应为 800");
      long storageId = queryLong(db,
          "SELECT MAX(id) FROM character_cash_storage WHERE character_id = ?", CHAR_ID);
      long purchaseLogId = queryLong(db,
          "SELECT purchase_log_id FROM cash_purchase_order_meta WHERE storage_id = ?", storageId);

      int claimRes = dispatchResult(
          db, actor, P12EconomyService.OP_CASHSHOP_POINT_REFUND_LIST,
          new PacketWriter().u32(1).toByteArray());
      check(claimRes == 0, "用例2 第" + round + "轮：0x1BAD 领返利成功");
      check(queryLong(db, "SELECT cash_point FROM account WHERE id = ?", ACCOUNT_ID) == 810L,
          "用例2 第" + round + "轮：领返利后余额为 810");

      int cancelRes = dispatchResult(
          db, actor, P12EconomyService.OP_CASHSHOP_CANCEL_PURCHASE,
          new PacketWriter().u64(storageId).toByteArray());
      check(cancelRes == 0, "用例2 第" + round + "轮：0x5706 撤单成功");
      check(queryLong(db, "SELECT cash_point FROM account WHERE id = ?", ACCOUNT_ID) == 1000L,
          "用例2 第" + round + "轮：净退 190 后余额恒为 1000");
      check("CLAWBACK".equals(queryString(db,
              "SELECT status FROM p12_cashshop_point_ledger WHERE purchase_log_id = ?",
              purchaseLogId)),
          "用例2 第" + round + "轮：已领返利状态变更为 CLAWBACK");
      check(queryLong(db,
              "SELECT rebate_settled_points FROM cash_purchase_order_meta WHERE storage_id = ?",
              storageId) == 10L,
          "用例2 第" + round + "轮：cash_purchase_order_meta 记录扣回额 10");
      check(queryLong(db,
              "SELECT price_point FROM cash_purchase_log WHERE id = (SELECT MAX(id) FROM cash_purchase_log)")
              == -190L,
          "用例2 第" + round + "轮：退款日志记录净退款 -190");
    }
  }

  private static void verifyExcessiveRebateRejected(Database db, FeatureDb featureDb, Session actor)
      throws Exception {
    exec(db, "UPDATE account SET cash_point = 1000 WHERE id = " + ACCOUNT_ID);
    FeatureService.Result buy = featureDb.soloPurchase(ACCOUNT_ID, CHAR_ID, PRODUCT_ID);
    check(buy.ok() && buy.cashAfter() == 800, "用例3：购买后余额为 800");
    long storageId = queryLong(db,
        "SELECT MAX(id) FROM character_cash_storage WHERE character_id = ?", CHAR_ID);
    long purchaseLogId = queryLong(db,
        "SELECT purchase_log_id FROM cash_purchase_order_meta WHERE storage_id = ?", storageId);

    exec(db, "UPDATE p12_cashshop_point_ledger SET status = 'CLAIMED', rebate_points = 300"
        + " WHERE purchase_log_id = " + purchaseLogId);

    int cancelRes = dispatchResult(
        db, actor, P12EconomyService.OP_CASHSHOP_CANCEL_PURCHASE,
        new PacketWriter().u64(storageId).toByteArray());
    check(cancelRes == 1, "用例3：已领返利 300 > 可退 200 时 0x5706 返回 Result=1");
    check("STORED".equals(queryString(db,
            "SELECT status FROM character_cash_storage WHERE id = ?", storageId)),
        "用例3：撤单拒绝并回滚后存储箱仍为 STORED");
    check(queryLong(db, "SELECT cash_point FROM account WHERE id = ?", ACCOUNT_ID) == 800L,
        "用例3：撤单拒绝后余额保持 800 不变");
    check("CLAIMED".equals(queryString(db,
            "SELECT status FROM p12_cashshop_point_ledger WHERE purchase_log_id = ?", purchaseLogId)),
        "用例3：撤单回滚后返利账本状态保持 CLAIMED");
  }

  private static void verifyZeroNetRefundAndLegacyFallback(
      Database db, FeatureDb featureDb, Session actor) throws Exception {
    // 1. 极端 100% 返利已全额领出 -> netCashRefund == 0 正常撤单且写入 price_point = 0 日志
    exec(db, "UPDATE account SET cash_point = 1000 WHERE id = " + ACCOUNT_ID);
    FeatureService.Result buyFullRebate = featureDb.soloPurchase(ACCOUNT_ID, CHAR_ID, PRODUCT_ID);
    check(buyFullRebate.ok(), "用例4a：购买成功");
    long fullStorageId = queryLong(db,
        "SELECT MAX(id) FROM character_cash_storage WHERE character_id = ?", CHAR_ID);
    long fullLogId = queryLong(db,
        "SELECT purchase_log_id FROM cash_purchase_order_meta WHERE storage_id = ?", fullStorageId);
    exec(db, "UPDATE p12_cashshop_point_ledger SET status = 'CLAIMED', rebate_points = 200"
        + " WHERE purchase_log_id = " + fullLogId);

    int zeroRefundRes = dispatchResult(
        db, actor, P12EconomyService.OP_CASHSHOP_CANCEL_PURCHASE,
        new PacketWriter().u64(fullStorageId).toByteArray());
    check(zeroRefundRes == 0, "用例4a：100% 返利已领出时 0 净退撤单成功");
    check("REFUNDED".equals(queryString(db,
            "SELECT status FROM character_cash_storage WHERE id = ?", fullStorageId)),
        "用例4a：存储箱状态变更为 REFUNDED");
    check(queryLong(db, "SELECT cash_point FROM account WHERE id = ?", ACCOUNT_ID) == 800L,
        "用例4a：0 净退不重复入账，余额保持 800");
    check(queryLong(db,
            "SELECT price_point FROM cash_purchase_log WHERE id = (SELECT MAX(id) FROM cash_purchase_log)")
            == 0L,
        "用例4a：写入 price_point = 0 的 REFUND 日志");
    check("CLAWBACK".equals(queryString(db,
            "SELECT status FROM p12_cashshop_point_ledger WHERE purchase_log_id = ?", fullLogId)),
        "用例4a：返利记录置为 CLAWBACK");

    // 2. 升级前历史存量单（无 cash_purchase_order_meta 映射）按 account/character/oid 回溯核销
    exec(db, "UPDATE account SET cash_point = 1000 WHERE id = " + ACCOUNT_ID);
    FeatureService.Result buyLegacy = featureDb.soloPurchase(ACCOUNT_ID, CHAR_ID, PRODUCT_ID);
    check(buyLegacy.ok(), "用例4b：历史存量模拟购买成功");
    long legacyStorageId = queryLong(db,
        "SELECT MAX(id) FROM character_cash_storage WHERE character_id = ?", CHAR_ID);
    long legacyLogId = queryLong(db,
        "SELECT purchase_log_id FROM cash_purchase_order_meta WHERE storage_id = ?",
        legacyStorageId);
    exec(db, "DELETE FROM cash_purchase_order_meta WHERE storage_id = " + legacyStorageId);

    int legacyCancelRes = dispatchResult(
        db, actor, P12EconomyService.OP_CASHSHOP_CANCEL_PURCHASE,
        new PacketWriter().u64(legacyStorageId).toByteArray());
    check(legacyCancelRes == 0, "用例4b：历史存量单撤单成功");
    check("REVOKED".equals(queryString(db,
            "SELECT status FROM p12_cashshop_point_ledger WHERE purchase_log_id = ?", legacyLogId)),
        "用例4b：历史存量单回溯匹配并原子作废 PENDING 返利");
    check(queryLong(db, "SELECT cash_point FROM account WHERE id = ?", ACCOUNT_ID) == 1000L,
        "用例4b：历史存量单撤单后余额恢复 1000");
  }

  public static void main(String[] args) throws Exception {
    Path tmpDir = Files.createTempDirectory("l146-cancel-rebate-");
    Path dbPath = tmpDir.resolve("l146.db");
    Database db = new Database(dbPath.toString(), SoloBalance.from(new Properties()));
    try {
      seedSchema(db);
      FeatureDb featureDb = new FeatureDb(db);
      Session actor = makeSession(CHAR_ID, ACCOUNT_ID, "L146Tester");

      verifyBuyCancelThenClaim(db, featureDb, actor);
      verifyBuyClaimThenCancelLoop(db, featureDb, actor);
      verifyExcessiveRebateRejected(db, featureDb, actor);
      verifyZeroNetRefundAndLegacyFallback(db, featureDb, actor);

      System.out.println("L146CancelRebateClosureTest PASSED (" + assertions + " assertions)");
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
