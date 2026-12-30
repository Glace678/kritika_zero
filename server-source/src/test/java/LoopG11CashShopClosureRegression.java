// 【模块职责】验证魂槽持久化配额、0x0353 目录守卫预检一致性与 0x4977 VIP 加速顺延闭环。
// 【上游入口与下游输出】在隔离临时 SQLite 上分发 P12 商城协议并核对配额表、权益表、库存与回包字段。
// 【线程模型与不变量】单测独占临时库，验证达上限拒买、跨重启持久化、预检实买同判与有效期顺延 30 天。
// 【安全修改指南】以 java -ea LoopG11CashShopClosureRegression 运行，不触碰正式存档或修改价格。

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
import org.jfzr.feature.P12EconomyService;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.session.Session;

public final class LoopG11CashShopClosureRegression {
  private static final long MIN_THIRTY_DAYS_DELTA_MS = (29L * 24L + 23L) * 3_600_000L;
  private static int assertions;

  private LoopG11CashShopClosureRegression() {}

  private static void check(boolean cond, String label) {
    assertions++;
    if (!cond) {
      throw new AssertionError("LoopG11CashShopClosureRegression failed: " + label);
    }
  }

  private static Session makeSession(int charId, long accountId, String name) {
    Session s = new Session("g11-closure-" + charId, null, null);
    s.characterId(charId);
    s.accountId(accountId);
    s.playerSerial(charId * 10);
    s.account(name);
    return s;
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

  private static void exec(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static Map<String, Object> dispatch(Database db, Session actor, int opcode, byte[] body) {
    Packet reply = dispatchRaw(db, actor, opcode, body);
    if (reply == null) {
      return Map.of();
    }
    return P12BinaryWireCodec.decodeReply(P12BinaryWireCodec.route(opcode), reply.body());
  }

  private static Packet dispatchRaw(Database db, Session actor, int opcode, byte[] body) {
    List<Packet> sink = new ArrayList<>();
    P12WaveRouter.dispatch(db, actor, new Packet(opcode, body), sink::add);
    return sink.isEmpty() ? null : sink.get(0);
  }

  private static void seedSchema(Database db) throws Exception {
    exec(db, "CREATE TABLE account(id INTEGER PRIMARY KEY, login TEXT UNIQUE,"
        + " cash_point INTEGER NOT NULL DEFAULT 0, banned INTEGER NOT NULL DEFAULT 0)");
    exec(db, "CREATE TABLE account_vip(account_id INTEGER PRIMARY KEY,"
        + " vip_step INTEGER NOT NULL DEFAULT 0, membership_expire TEXT DEFAULT '')");
    exec(db, "CREATE TABLE game_character(id INTEGER PRIMARY KEY, account_id INTEGER,"
        + " name TEXT, class_id INTEGER NOT NULL DEFAULT 1, gold INTEGER NOT NULL DEFAULT 0,"
        + " dia INTEGER NOT NULL DEFAULT 0, delete_at TEXT, updated_at TEXT)");
    exec(db, "CREATE TABLE cash_product(product_id TEXT PRIMARY KEY, oid_product INTEGER,"
        + " category TEXT DEFAULT '', price_point INTEGER, discount_price INTEGER DEFAULT 0,"
        + " on_shelf INTEGER, is_cash_usable INTEGER, is_gold_usable INTEGER DEFAULT 0,"
        + " usable_class INTEGER DEFAULT 0, is_buyable_vip INTEGER DEFAULT 0,"
        + " sale_period_start TEXT DEFAULT '', sale_period_end TEXT DEFAULT '',"
        + " limit_week TEXT DEFAULT '', limit_time TEXT DEFAULT '',"
        + " purchase_limit INTEGER DEFAULT 0, account_max_quantity INTEGER DEFAULT 0,"
        + " sold_count INTEGER DEFAULT 0, limit_product_count INTEGER DEFAULT 0)");
    exec(db, "CREATE TABLE cash_purchase_log(id INTEGER PRIMARY KEY AUTOINCREMENT,"
        + " account_id INTEGER, character_id INTEGER, product_id TEXT,"
        + " price_point INTEGER, cash_point_after INTEGER, result TEXT)");
    exec(db, "INSERT INTO account VALUES(1,'Alice',50000,0),(2,'Bob',50000,0)");
    exec(db, "INSERT INTO game_character VALUES"
        + "(101,1,'Alice',1,10000,500,NULL,'now'),"
        + "(102,2,'Bob',1,10000,500,NULL,'now')");
    exec(db, "INSERT INTO cash_product(product_id,oid_product,price_point,on_shelf,is_cash_usable,"
        + "usable_class,is_buyable_vip,sold_count,limit_product_count) VALUES"
        + "('entitlement_5d2',1007,100,1,1,0,0,0,0),"
        + "('entitlement_40',1006,300,1,1,0,1,1,1),"
        + "('entitlement_4977',1008,500,1,1,0,0,0,0)");
  }

  private static void verifySoulQuotaClosure(Path dbPath, Database db, P12WaveStateDao dao)
      throws Exception {
    Session alice = makeSession(101, 1L, "Alice");
    long cashStart = queryLong(db, "SELECT cash_point FROM account WHERE id=1");
    for (int i = 1; i <= 8; i++) {
      Map<String, Object> reply =
          dispatch(db, alice, P12EconomyService.OP_CASHSHOP_EXPAND_SOUL, new byte[0]);
      check(((Number) reply.get("Result")).intValue() == 0, "soul expand #" + i + " succeeds");
      check(((Number) reply.get("SoulCapacity")).longValue() == 16L + 8L * i,
          "soul capacity grows to " + (16 + 8 * i));
    }
    check(P12EconomyService.loadCashShopQuotaUsed(dao, 101, "soul_capacity_expand") == 8,
        "soul_capacity_expand quota used_count persisted as 8");
    check(queryLong(db, "SELECT max_count FROM p12_cashshop_quota"
            + " WHERE character_id=101 AND quota_key='soul_capacity_expand'") == 8L,
        "soul_capacity_expand quota max_count persisted as 8");
    long cashAtCap = queryLong(db, "SELECT cash_point FROM account WHERE id=1");
    check(cashAtCap == cashStart - 800L, "8 soul expansions deducted 800 cash");

    for (int i = 9; i <= 12; i++) {
      Map<String, Object> blocked =
          dispatch(db, alice, P12EconomyService.OP_CASHSHOP_EXPAND_SOUL, new byte[0]);
      check(((Number) blocked.get("Result")).intValue() == 1,
          "soul expand #" + i + " rejected at quota cap");
    }
    check(queryLong(db, "SELECT cash_point FROM account WHERE id=1") == cashAtCap,
        "rejected soul expansions did not deduct cash");
    check(P12EconomyService.loadCashShopQuotaUsed(dao, 101, "soul_capacity_expand") == 8,
        "soul quota used_count stays 8 after rejections");

    // Simulate restart with fresh Database + DAO instance on same SQLite file.
    Database reopened = new Database(dbPath.toString());
    try {
      P12WaveStateDao freshDao = new P12WaveStateDao(reopened, P12WaveRouter.batchEngineFor(reopened));
      check(P12EconomyService.loadCashShopQuotaUsed(freshDao, 101, "soul_capacity_expand") == 8,
          "soul quota persists across restart");
      Map<String, Object> afterRestart =
          dispatch(reopened, alice, P12EconomyService.OP_CASHSHOP_EXPAND_SOUL, new byte[0]);
      check(((Number) afterRestart.get("Result")).intValue() == 1,
          "soul expand remains rejected after restart");
    } finally {
      P12WaveRouter.shutdownBatchEngine(reopened);
      reopened.close();
    }
  }

  private static void verifyCheckBuyableParity(Database db) throws Exception {
    Session alice = makeSession(101, 1L, "Alice");
    Session bob = makeSession(102, 2L, "Bob");

    // 1. VIP-restricted AND sold-out period package (baseline defect repro case)
    Map<String, Object> checkEmpty =
        dispatch(db, alice, P12EconomyService.OP_CASHSHOP_CHECK_BUYABLE, new byte[0]);
    Map<String, Object> checkByOid =
        dispatch(db, alice, P12EconomyService.OP_CASHSHOP_CHECK_BUYABLE,
            new PacketWriter().u32(1006).toByteArray());
    Map<String, Object> buyVipSoldOut =
        dispatch(db, alice, P12EconomyService.OP_CASHSHOP_PERIOD_PKG, new byte[0]);
    check(((Number) checkEmpty.get("Result")).intValue() == 1,
        "0x0353 default rejects VIP+sold-out period package");
    check(((Number) checkByOid.get("Result")).intValue() == 1,
        "0x0353 by oid rejects VIP+sold-out period package");
    check(((Number) buyVipSoldOut.get("Result")).intValue() == 1,
        "0x0040 rejects VIP+sold-out period package");

    // 2. Restock -> still VIP-restricted for non-VIP Alice
    exec(db, "UPDATE cash_product SET sold_count=0, limit_product_count=1 WHERE product_id='entitlement_40'");
    check(((Number) dispatch(db, alice, P12EconomyService.OP_CASHSHOP_CHECK_BUYABLE, new byte[0])
            .get("Result")).intValue() == 1,
        "0x0353 rejects VIP-only package for non-VIP");
    check(((Number) dispatch(db, alice, P12EconomyService.OP_CASHSHOP_PERIOD_PKG, new byte[0])
            .get("Result")).intValue() == 1,
        "0x0040 rejects VIP-only package for non-VIP");

    // 3. Grant VIP -> check class mismatch
    exec(db, "INSERT INTO account_vip(account_id,vip_step,membership_expire) VALUES(1,2,'2099-12-31 23:59:59')");
    exec(db, "UPDATE cash_product SET usable_class=99 WHERE product_id='entitlement_40'");
    check(((Number) dispatch(db, alice, P12EconomyService.OP_CASHSHOP_CHECK_BUYABLE, new byte[0])
            .get("Result")).intValue() == 1,
        "0x0353 rejects class mismatch");
    check(((Number) dispatch(db, alice, P12EconomyService.OP_CASHSHOP_PERIOD_PKG, new byte[0])
            .get("Result")).intValue() == 1,
        "0x0040 rejects class mismatch");

    // 4. Fix class -> check out-of-sale-window
    exec(db, "UPDATE cash_product SET usable_class=1, sale_period_start='2020-01-01 00:00:00',"
        + " sale_period_end='2020-01-02 00:00:00' WHERE product_id='entitlement_40'");
    check(((Number) dispatch(db, alice, P12EconomyService.OP_CASHSHOP_CHECK_BUYABLE, new byte[0])
            .get("Result")).intValue() == 1,
        "0x0353 rejects out-of-window sale");
    check(((Number) dispatch(db, alice, P12EconomyService.OP_CASHSHOP_PERIOD_PKG, new byte[0])
            .get("Result")).intValue() == 1,
        "0x0040 rejects out-of-window sale");

    // 5. Fix sale window -> check global stock sold out alone
    exec(db, "UPDATE cash_product SET sale_period_start='', sale_period_end='', sold_count=1"
        + " WHERE product_id='entitlement_40'");
    check(((Number) dispatch(db, alice, P12EconomyService.OP_CASHSHOP_CHECK_BUYABLE, new byte[0])
            .get("Result")).intValue() == 1,
        "0x0353 rejects globally sold-out offer");
    check(((Number) dispatch(db, alice, P12EconomyService.OP_CASHSHOP_PERIOD_PKG, new byte[0])
            .get("Result")).intValue() == 1,
        "0x0040 rejects globally sold-out offer");

    // 6. Restock -> buyable, then active after purchase
    exec(db, "UPDATE cash_product SET sold_count=0 WHERE product_id='entitlement_40'");
    Map<String, Object> buyableOk =
        dispatch(db, alice, P12EconomyService.OP_CASHSHOP_CHECK_BUYABLE, new byte[0]);
    check(((Number) buyableOk.get("Result")).intValue() == 0
            && ((Number) buyableOk.get("RemainDate")).longValue() == 0L,
        "0x0353 returns buyable when VIP/class/window/stock all satisfied");
    check(((Number) dispatch(db, alice, P12EconomyService.OP_CASHSHOP_PERIOD_PKG, new byte[0])
            .get("Result")).intValue() == 0,
        "0x0040 succeeds when all guards satisfied");
    Map<String, Object> afterBuy =
        dispatch(db, alice, P12EconomyService.OP_CASHSHOP_CHECK_BUYABLE, new byte[0]);
    check(((Number) afterBuy.get("Result")).intValue() == 1
            && ((Number) afterBuy.get("RemainDate")).longValue() == 30L,
        "0x0353 reports active period package with RemainDate=30");

    // 7. Target product / opcode resolution for 0x05D2 soul expansion
    byte[] soulByOid = new PacketWriter().u32(1007).toByteArray();
    byte[] soulByOp = new PacketWriter().u32(0).u32(P12EconomyService.OP_CASHSHOP_EXPAND_SOUL).toByteArray();
    check(((Number) dispatch(db, bob, P12EconomyService.OP_CASHSHOP_CHECK_BUYABLE, soulByOid)
            .get("Result")).intValue() == 0,
        "0x0353 by oid reports soul expansion buyable for Bob");
    check(((Number) dispatch(db, bob, P12EconomyService.OP_CASHSHOP_CHECK_BUYABLE, soulByOp)
            .get("Result")).intValue() == 0,
        "0x0353 by explicit opcode reports soul expansion buyable for Bob");
    check(((Number) dispatch(db, alice, P12EconomyService.OP_CASHSHOP_CHECK_BUYABLE, soulByOid)
            .get("Result")).intValue() == 1,
        "0x0353 by oid rejects soul expansion for Alice at quota cap");
    check(((Number) dispatch(db, alice, P12EconomyService.OP_CASHSHOP_CHECK_BUYABLE, soulByOp)
            .get("Result")).intValue() == 1,
        "0x0353 by explicit opcode rejects soul expansion for Alice at quota cap");
    check(((Number) dispatch(db, bob, P12EconomyService.OP_CASHSHOP_CHECK_BUYABLE,
            new PacketWriter().u32(999999).toByteArray()).get("Result")).intValue() == 1,
        "0x0353 rejects unknown oid_product");
  }

  private static void verifyVipBoostStacking(Database db) throws Exception {
    Session bob = makeSession(102, 2L, "Bob");
    long beforeFirst = System.currentTimeMillis();
    Map<String, Object> first =
        dispatch(db, bob, P12EconomyService.OP_CASHSHOP_VIP_BOOST, new byte[0]);
    check(((Number) first.get("Result")).intValue() == 0, "1st VIP boost succeeds");
    long firstReplyExp = ((Number) first.get("BoostExpiredTime")).longValue();
    check(firstReplyExp > beforeFirst + MIN_THIRTY_DAYS_DELTA_MS,
        "1st VIP boost BoostExpiredTime is ~30d ahead and non-zero");
    long firstEntExp = queryLong(db,
        "SELECT expires_at FROM p12_cashshop_entitlement"
            + " WHERE character_id=102 AND product_key='entitlement_4977'");
    long firstQuotaExp = queryLong(db,
        "SELECT expires_at FROM p12_cashshop_quota"
            + " WHERE character_id=102 AND quota_key='vip_boost'");
    check(firstEntExp == firstReplyExp && firstQuotaExp == firstReplyExp,
        "1st VIP boost reply matches entitlement and quota expires_at");

    // Repurchase immediately while active -> must stack +30d
    Map<String, Object> second =
        dispatch(db, bob, P12EconomyService.OP_CASHSHOP_VIP_BOOST, new byte[0]);
    check(((Number) second.get("Result")).intValue() == 0, "2nd VIP boost succeeds");
    long secondReplyExp = ((Number) second.get("BoostExpiredTime")).longValue();
    long deltaMs = secondReplyExp - firstReplyExp;
    check(deltaMs >= MIN_THIRTY_DAYS_DELTA_MS,
        "2nd VIP boost extends expiry by full 30 days (deltaMs=" + deltaMs + ")");
    long secondEntExp = queryLong(db,
        "SELECT expires_at FROM p12_cashshop_entitlement"
            + " WHERE character_id=102 AND product_key='entitlement_4977'");
    long secondQuotaExp = queryLong(db,
        "SELECT expires_at FROM p12_cashshop_quota"
            + " WHERE character_id=102 AND quota_key='vip_boost'");
    check(secondEntExp == secondReplyExp && secondQuotaExp == secondReplyExp,
        "2nd VIP boost reply matches entitlement and quota expires_at");

    // Insufficient cash rejects without mutating expires_at and returns BoostExpiredTime=0
    exec(db, "UPDATE account SET cash_point=100 WHERE id=2");
    Map<String, Object> poor =
        dispatch(db, bob, P12EconomyService.OP_CASHSHOP_VIP_BOOST, new byte[0]);
    check(((Number) poor.get("Result")).intValue() == 1, "poor VIP boost rejected");
    check(((Number) poor.get("BoostExpiredTime")).longValue() == 0L,
        "rejected VIP boost returns BoostExpiredTime=0");
    check(queryLong(db, "SELECT expires_at FROM p12_cashshop_entitlement"
            + " WHERE character_id=102 AND product_key='entitlement_4977'") == secondEntExp,
        "rejected VIP boost leaves entitlement expires_at untouched");
  }

  private record DecodedChargedInfo(
      long accountId,
      long totalSpent,
      long totalRebate,
      long pendingRebate,
      long claimedRebate,
      long purchaseCount) {}

  private record DecodedPointRefund(
      long ledgerId,
      long purchaseLogId,
      long oidProduct,
      long spentPoints,
      long rebatePoints,
      int statusCode,
      long createdAt,
      long claimedAt) {}

  private record DecodedRefundReply(
      int result, List<DecodedChargedInfo> chargedInfos, List<DecodedPointRefund> refunds) {}

  private record DecodedPointEntry(
      long entryId,
      int entryType,
      long oidProduct,
      long spentPoints,
      long deltaPoints,
      int statusCode,
      long eventTime) {}

  private record DecodedPointListReply(int result, List<DecodedPointEntry> entries) {}

  private static DecodedRefundReply decodePointRefundReply(Packet reply) {
    check(reply != null && reply.opcode() == 0x3E6F, "0x1BAD reply opcode must be 0x3E6F");
    PacketReader reader = new PacketReader(reply.body());
    int result = (int) reader.u32();
    check(reader.u16() == 57525 && reader.u16() == P12BinaryWireCodec.ARRAY_TYPE_TAG,
        "ChargedInfos array header matches tag=57525 type=14652");
    int chargedCount = (int) reader.u32();
    List<DecodedChargedInfo> charged = new ArrayList<>(chargedCount);
    for (int i = 0; i < chargedCount; i++) {
      check(reader.u16() == P12BinaryWireCodec.itemTag16(i)
              && reader.u16() == P12EconomyService.CHARGED_INFO_TYPE16,
          "ChargedInfos element header matches item_" + i);
      charged.add(
          new DecodedChargedInfo(
              reader.u64(),
              reader.u64(),
              reader.u64(),
              reader.u64(),
              reader.u64(),
              reader.u32()));
    }
    check(reader.u16() == 14859 && reader.u16() == P12BinaryWireCodec.ARRAY_TYPE_TAG,
        "PointRefunds array header matches tag=14859 type=14652");
    int refundCount = (int) reader.u32();
    List<DecodedPointRefund> refunds = new ArrayList<>(refundCount);
    for (int i = 0; i < refundCount; i++) {
      check(reader.u16() == P12BinaryWireCodec.itemTag16(i)
              && reader.u16() == P12EconomyService.POINT_REFUND_INFO_TYPE16,
          "PointRefunds element header matches item_" + i);
      refunds.add(
          new DecodedPointRefund(
              reader.u64(),
              reader.u64(),
              reader.u32(),
              reader.u32(),
              reader.u32(),
              reader.u8(),
              reader.u64(),
              reader.u64()));
    }
    check(reader.remaining() == 0, "0x3E6F reply fully consumed without trailing bytes");
    return new DecodedRefundReply(result, charged, refunds);
  }

  private static DecodedPointListReply decodePointListReply(Packet reply) {
    check(reply != null && reply.opcode() == 0x6F74, "0xC9FE reply opcode must be 0x6F74");
    PacketReader reader = new PacketReader(reply.body());
    int result = (int) reader.u32();
    check(reader.u16() == 39153 && reader.u16() == P12BinaryWireCodec.ARRAY_TYPE_TAG,
        "PointList array header matches tag=39153 type=14652");
    int count = (int) reader.u32();
    List<DecodedPointEntry> entries = new ArrayList<>(count);
    for (int i = 0; i < count; i++) {
      check(reader.u16() == P12BinaryWireCodec.itemTag16(i)
              && reader.u16() == P12EconomyService.POINT_LIST_ENTRY_TYPE16,
          "PointList element header matches item_" + i);
      entries.add(
          new DecodedPointEntry(
              reader.u64(),
              reader.u8(),
              reader.u32(),
              reader.u32(),
              reader.u32(),
              reader.u8(),
              reader.u64()));
    }
    check(reader.remaining() == 0, "0x6F74 reply fully consumed without trailing bytes");
    return new DecodedPointListReply(result, entries);
  }

  private static void seedRebateSchema(Database db) throws Exception {
    exec(db, "CREATE TABLE account(id INTEGER PRIMARY KEY, login TEXT UNIQUE,"
        + " cash_point INTEGER NOT NULL DEFAULT 0, bound_cash_point INTEGER NOT NULL DEFAULT 0,"
        + " banned INTEGER NOT NULL DEFAULT 0)");
    exec(db, "CREATE TABLE account_vip(account_id INTEGER PRIMARY KEY,"
        + " vip_step INTEGER NOT NULL DEFAULT 0, membership_expire TEXT DEFAULT '')");
    exec(db, "CREATE TABLE game_character(id INTEGER PRIMARY KEY, account_id INTEGER,"
        + " name TEXT, class_id INTEGER NOT NULL DEFAULT 1, level INTEGER NOT NULL DEFAULT 30,"
        + " gold INTEGER NOT NULL DEFAULT 0, dia INTEGER NOT NULL DEFAULT 0,"
        + " delete_at TEXT, updated_at TEXT)");
    exec(db, "CREATE TABLE cash_product(id INTEGER PRIMARY KEY AUTOINCREMENT,"
        + " product_id TEXT UNIQUE, oid_product INTEGER DEFAULT 0, item_row_id INTEGER DEFAULT 1,"
        + " item_id TEXT DEFAULT 'item_rebate', category TEXT DEFAULT 'GEAR',"
        + " sub_category TEXT DEFAULT '', item_count INTEGER DEFAULT 1,"
        + " price_point INTEGER DEFAULT 0, discount_price INTEGER DEFAULT 0,"
        + " on_shelf INTEGER DEFAULT 1, is_cash_usable INTEGER DEFAULT 1,"
        + " is_gold_usable INTEGER DEFAULT 0, product_type INTEGER DEFAULT 1,"
        + " usable_class INTEGER DEFAULT 0, is_buyable_vip INTEGER DEFAULT 0,"
        + " purchase_interval INTEGER DEFAULT 0, sale_period_start TEXT DEFAULT '',"
        + " sale_period_end TEXT DEFAULT '', limit_week TEXT DEFAULT '',"
        + " limit_time TEXT DEFAULT '', purchase_limit INTEGER DEFAULT 0,"
        + " account_max_quantity INTEGER DEFAULT 0, sold_count INTEGER DEFAULT 0,"
        + " limit_product_count INTEGER DEFAULT 0, featured INTEGER DEFAULT 0,"
        + " memo TEXT DEFAULT '', sort INTEGER DEFAULT 0, product_name TEXT DEFAULT '',"
        + " category_id INTEGER DEFAULT 0, expire_product INTEGER DEFAULT 0,"
        + " kpoint_limit INTEGER DEFAULT 0, is_refundable INTEGER DEFAULT 0,"
        + " is_presentable INTEGER DEFAULT 0, is_kpoint_usable INTEGER DEFAULT 1,"
        + " is_mileage_usable INTEGER DEFAULT 0, is_relation_sort_desc INTEGER DEFAULT 0,"
        + " product_tag INTEGER DEFAULT 0, order_category INTEGER DEFAULT 0,"
        + " is_new INTEGER DEFAULT 0)");
    exec(db, "CREATE TABLE character_cash_storage(id INTEGER PRIMARY KEY AUTOINCREMENT,"
        + " character_id INTEGER NOT NULL, item_row_id INTEGER NOT NULL, item_id TEXT,"
        + " product_id TEXT, status TEXT NOT NULL DEFAULT 'STORED',"
        + " tab TEXT NOT NULL DEFAULT 'PURCHASE', slot_index INTEGER NOT NULL DEFAULT -1,"
        + " stack_count INTEGER NOT NULL DEFAULT 1)");
    exec(db, "CREATE TABLE inventory_tab_map(code TEXT)");
    exec(db, "CREATE TABLE ItemInfo(row_id INTEGER, Id TEXT, InventoryTab TEXT,"
        + " Name_cn TEXT, IconPath TEXT, IconPathByGrade_value TEXT, EquipInfo_EquipPart TEXT)");
    exec(db, "CREATE TABLE cash_purchase_log(id INTEGER PRIMARY KEY AUTOINCREMENT,"
        + " account_id INTEGER, character_id INTEGER, product_id TEXT,"
        + " price_point INTEGER, cash_point_after INTEGER, result TEXT)");
    exec(db, "CREATE TRIGGER test_abort_solo_fail BEFORE INSERT ON cash_purchase_log"
        + " WHEN NEW.product_id='solo_fail_item'"
        + " BEGIN SELECT RAISE(ABORT, 'simulated purchase failure'); END");
    exec(db, "INSERT INTO account VALUES"
        + "(3,'Charlie',10000,0,0),(4,'Dave',5000,0,0),(5,'Eve',5000,0,0)");
    exec(db, "INSERT INTO game_character VALUES"
        + "(103,3,'Charlie',1,30,10000,0,NULL,'now'),"
        + "(104,4,'Dave',1,30,10000,0,NULL,'now'),"
        + "(105,5,'Eve',1,30,10000,0,NULL,'now')");
    exec(db, "INSERT INTO cash_product(product_id,oid_product,item_row_id,item_id,category,"
        + "item_count,price_point,on_shelf,is_cash_usable,product_type) VALUES"
        + "('solo_rebate_item',2001,10,'rebate_gear','GEAR',1,400,1,1,1),"
        + "('solo_fail_item',2002,11,'fail_gear','GEAR',1,400,1,1,1),"
        + "('entitlement_4977',1008,12,'vip_boost','VIP',1,600,1,1,1)");
    // Historical purchase log row for Eve with no point ledger row.
    exec(db, "INSERT INTO cash_purchase_log(account_id,character_id,product_id,price_point,"
        + "cash_point_after,result) VALUES(5,105,'legacy_item',300,4700,'OK')");
  }

  private static void verifyPointRebateLedgerClosure(Path dir) throws Exception {
    Path rebateDbPath = dir.resolve("rebate-closure.db");
    Properties props = new Properties();
    props.setProperty("singleplayer.rebalance.enabled", "true");
    Database db = new Database(rebateDbPath.toString(), SoloBalance.from(props));
    try {
      seedRebateSchema(db);
      FeatureDb featureDb = new FeatureDb(db);
      P12WaveStateDao dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
      Session charlie = makeSession(103, 3L, "Charlie");
      Session dave = makeSession(104, 4L, "Dave");
      Session eve = makeSession(105, 5L, "Eve");

      // 1. Empty account (Dave) returns Result=0 with empty arrays; claim rejected cleanly.
      Map<String, Object> daveRefund =
          dispatch(db, dave, P12EconomyService.OP_CASHSHOP_POINT_REFUND_LIST, new byte[0]);
      check(((Number) daveRefund.get("Result")).intValue() == 0
              && ((Number) daveRefund.get("ChargedInfos")).longValue() == 0L
              && ((Number) daveRefund.get("PointRefunds")).longValue() == 0L,
          "empty account 0x1BAD returns Result=0 and empty arrays");
      Map<String, Object> davePoints =
          dispatch(db, dave, P12EconomyService.OP_CASHSHOP_POINT_LIST, new byte[0]);
      check(((Number) davePoints.get("Result")).intValue() == 0
              && ((Number) davePoints.get("PointList")).longValue() == 0L,
          "empty account 0xC9FE returns Result=0 and empty PointList");
      var daveClaim = P12EconomyService.claimCashShopPointRebates(dao, 104);
      check(daveClaim.resultCode() == 1 && daveClaim.claimedPoints() == 0L && daveClaim.claimedRows() == 0,
          "empty account claim rejects with 0 points");

      // 2. Historical purchase account (Eve) remains compatible with no ledger rows.
      DecodedRefundReply eveReply =
          decodePointRefundReply(
              dispatchRaw(db, eve, P12EconomyService.OP_CASHSHOP_POINT_REFUND_LIST, new byte[0]));
      check(eveReply.result() == 0 && eveReply.chargedInfos().size() == 1
              && eveReply.chargedInfos().get(0).totalSpent() == 300L
              && eveReply.chargedInfos().get(0).totalRebate() == 0L
              && eveReply.refunds().isEmpty(),
          "historical account 0x1BAD safely reports spent without ledger rows");

      // 3. Normal CashShopStore purchase (400 pts -> 5% = 20 rebate) + failed purchase rollback.
      var soloOk = featureDb.soloPurchase(3L, 103L, "solo_rebate_item");
      check(soloOk.ok() && soloOk.cashAfter() == 9600, "soloPurchase succeeds and deducts 400");
      check(queryLong(db, "SELECT COUNT(*) FROM p12_cashshop_point_ledger WHERE account_id=3 AND status='PENDING'") == 1L,
          "soloPurchase writes 1 PENDING ledger row");
      check(queryLong(db, "SELECT rebate_points FROM p12_cashshop_point_ledger WHERE account_id=3 AND oid_product=2001") == 20L,
          "soloPurchase rebate_points matches 5% of 400 = 20");
      boolean rollbackCaught = false;
      try {
        featureDb.soloPurchase(3L, 103L, "solo_fail_item");
      } catch (IllegalStateException expected) {
        rollbackCaught = true;
      }
      check(rollbackCaught, "failing soloPurchase triggers rollback");
      check(queryLong(db, "SELECT COUNT(*) FROM p12_cashshop_point_ledger WHERE account_id=3") == 1L,
          "rolled-back soloPurchase produces zero dirty ledger rows");

      // 4. Direct entitlement purchase via 0x4977 (600 pts -> 5% = 30 rebate).
      Map<String, Object> vipOk =
          dispatch(db, charlie, P12EconomyService.OP_CASHSHOP_VIP_BOOST, new byte[0]);
      check(((Number) vipOk.get("Result")).intValue() == 0, "entitlement 0x4977 purchase succeeds");
      check(queryLong(db, "SELECT COUNT(*) FROM p12_cashshop_point_ledger WHERE account_id=3 AND status='PENDING'") == 2L,
          "entitlement purchase adds 2nd PENDING ledger row");
      check(queryLong(db, "SELECT SUM(rebate_points) FROM p12_cashshop_point_ledger WHERE account_id=3 AND status='PENDING'") == 50L,
          "total pending rebate is 20 + 30 = 50");

      // 5. Protocol query 0x1BAD -> 0x3E6F returns non-empty ChargedInfos & PointRefunds.
      DecodedRefundReply beforeClaim =
          decodePointRefundReply(
              dispatchRaw(db, charlie, P12EconomyService.OP_CASHSHOP_POINT_REFUND_LIST, new byte[0]));
      check(beforeClaim.result() == 0 && beforeClaim.chargedInfos().size() == 1,
          "0x1BAD returns Result=0 and non-empty ChargedInfos");
      DecodedChargedInfo summary = beforeClaim.chargedInfos().get(0);
      check(summary.accountId() == 3L && summary.totalSpent() == 1000L
              && summary.totalRebate() == 50L && summary.pendingRebate() == 50L
              && summary.claimedRebate() == 0L && summary.purchaseCount() == 2L,
          "ChargedInfos matches exact spent=1000, pendingRebate=50, purchases=2");
      check(beforeClaim.refunds().size() == 2
              && beforeClaim.refunds().get(0).oidProduct() == 1008L
              && beforeClaim.refunds().get(0).rebatePoints() == 30L
              && beforeClaim.refunds().get(0).statusCode() == 0
              && beforeClaim.refunds().get(1).oidProduct() == 2001L
              && beforeClaim.refunds().get(1).rebatePoints() == 20L
              && beforeClaim.refunds().get(1).statusCode() == 0,
          "PointRefunds lists both PENDING rebate rows with exact amounts");

      // 6. Protocol query 0xC9FE -> 0x6F74 returns non-empty PointList + pagination check.
      DecodedPointListReply listBefore =
          decodePointListReply(
              dispatchRaw(db, charlie, P12EconomyService.OP_CASHSHOP_POINT_LIST, new byte[0]));
      check(listBefore.result() == 0 && listBefore.entries().size() == 2
              && listBefore.entries().get(0).entryType() == 1
              && listBefore.entries().get(0).statusCode() == 0
              && listBefore.entries().get(1).entryType() == 1
              && listBefore.entries().get(1).statusCode() == 0,
          "0xC9FE returns both PENDING earned rebate entries");
      DecodedPointListReply page0 =
          decodePointListReply(
              dispatchRaw(
                  db,
                  charlie,
                  P12EconomyService.OP_CASHSHOP_POINT_LIST,
                  new PacketWriter().u32(0).u32(1).toByteArray()));
      DecodedPointListReply page1 =
          decodePointListReply(
              dispatchRaw(
                  db,
                  charlie,
                  P12EconomyService.OP_CASHSHOP_POINT_LIST,
                  new PacketWriter().u32(1).u32(1).toByteArray()));
      check(page0.entries().size() == 1 && page1.entries().size() == 1
              && page0.entries().get(0).entryId() != page1.entries().get(0).entryId(),
          "0xC9FE pagination slices results cleanly");

      // 7. Atomic idempotent claim via 0x1BAD claim trigger (u32(1)) + repeat claim rejection.
      long cashBeforeClaim = queryLong(db, "SELECT cash_point FROM account WHERE id=3");
      check(cashBeforeClaim == 9000L, "Charlie cash_point before claim is 9000");
      DecodedRefundReply claimReply =
          decodePointRefundReply(
              dispatchRaw(
                  db,
                  charlie,
                  P12EconomyService.OP_CASHSHOP_POINT_REFUND_LIST,
                  new PacketWriter().u32(1).toByteArray()));
      check(claimReply.result() == 0 && claimReply.chargedInfos().size() == 1
              && claimReply.chargedInfos().get(0).pendingRebate() == 0L
              && claimReply.chargedInfos().get(0).claimedRebate() == 50L,
          "0x1BAD claim trigger succeeds and moves 50 rebate from pending to claimed");
      check(queryLong(db, "SELECT cash_point FROM account WHERE id=3") == cashBeforeClaim + 50L,
          "account cash_point increased by exact rebate_points (50)");
      check(queryLong(db, "SELECT COUNT(*) FROM p12_cashshop_point_ledger WHERE account_id=3 AND status='CLAIMED' AND claimed_at>0") == 2L,
          "both ledger rows marked CLAIMED with claimed_at > 0");

      // Verify 0xC9FE reflects claimed settlement entry + CLAIMED status on ledger rows.
      DecodedPointListReply listAfter =
          decodePointListReply(
              dispatchRaw(db, charlie, P12EconomyService.OP_CASHSHOP_POINT_LIST, new byte[0]));
      check(listAfter.result() == 0 && listAfter.entries().size() == 3
              && listAfter.entries().get(0).entryType() == 2
              && listAfter.entries().get(0).deltaPoints() == 50L
              && listAfter.entries().get(0).statusCode() == 1
              && listAfter.entries().get(1).statusCode() == 1
              && listAfter.entries().get(2).statusCode() == 1,
          "0xC9FE reflects claimed settlement detail and CLAIMED status");

      // Repeat claim immediately -> must be rejected with zero balance change.
      DecodedRefundReply repeatReply =
          decodePointRefundReply(
              dispatchRaw(
                  db,
                  charlie,
                  P12EconomyService.OP_CASHSHOP_POINT_REFUND_LIST,
                  new PacketWriter().u32(1).toByteArray()));
      check(repeatReply.result() == 1, "repeat 0x1BAD claim returns rejection Result=1");
      var repeatApi = P12EconomyService.claimCashShopPointRebates(dao, 103);
      check(repeatApi.resultCode() == 1 && repeatApi.claimedPoints() == 0L && repeatApi.claimedRows() == 0,
          "repeat API claim returns rejection with 0 credited");
      check(queryLong(db, "SELECT cash_point FROM account WHERE id=3") == cashBeforeClaim + 50L,
          "repeat claim causes zero second balance increase");

      // 8. Static 0% rebate rate produces zero new ledger rows.
      String prevBps = System.getProperty("jfzr.cashshop.rebateBps");
      try {
        System.setProperty("jfzr.cashshop.rebateBps", "0");
        check(P12EconomyService.cashShopRebateRateBps() == 0, "rebate rate config reflects 0 bps");
        check(featureDb.soloPurchase(3L, 103L, "solo_rebate_item").ok(), "0-bps soloPurchase succeeds");
        check(queryLong(db, "SELECT COUNT(*) FROM p12_cashshop_point_ledger WHERE account_id=3") == 2L,
            "0-bps rebate rate does not insert spurious ledger rows");
      } finally {
        if (prevBps == null) {
          System.clearProperty("jfzr.cashshop.rebateBps");
        } else {
          System.setProperty("jfzr.cashshop.rebateBps", prevBps);
        }
      }
    } finally {
      P12WaveRouter.shutdownBatchEngine(db);
      P12EconomyService.clearArbitrageCache(db);
      db.close();
      Files.deleteIfExists(rebateDbPath);
      Files.deleteIfExists(Path.of(rebateDbPath + "-wal"));
      Files.deleteIfExists(Path.of(rebateDbPath + "-shm"));
    }
  }

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("jfzr-g11-cashshop-closure-");
    Path dbPath = dir.resolve("closure.db");
    Database db = new Database(dbPath.toString());
    try {
      seedSchema(db);
      P12WaveStateDao dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
      verifySoulQuotaClosure(dbPath, db, dao);
      verifyCheckBuyableParity(db);
      verifyVipBoostStacking(db);
      verifyPointRebateLedgerClosure(dir);
      System.out.printf("{\"loopG11CashShopClosureAssertions\":%d,\"status\":\"PASS\"}%n", assertions);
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
