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
import org.jfzr.feature.FeatureService;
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
      long accountId, long totalSpent, long totalRebate, long pendingRebate,
      long claimedRebate, long purchaseCount, long latestTs) {}

  private record DecodedPointRefund(
      long ledgerId, long purchaseLogId, long oidProduct, long spentPoints,
      long rebatePoints, int statusCode, long createdAt, long claimedAt) {}

  private record DecodedPointRefundReply(
      int result, List<DecodedChargedInfo> chargedInfos, List<DecodedPointRefund> pointRefunds) {}

  private record DecodedPointListEntry(
      long entryId, long oidProduct, long spentPoints, long rebatePoints,
      int statusCode, long timestamp, long balanceAfter) {}

  private record DecodedPointListReply(int result, List<DecodedPointListEntry> entries) {}

  private static DecodedPointRefundReply decodePointRefundReply(Packet reply) {
    check(reply != null && reply.opcode() == 0x3E6F, "0x1BAD reply opcode is 0x3E6F");
    PacketReader r = new PacketReader(reply.body());
    int result = (int) r.u32();
    check(r.u16() == 57525 && r.u16() == P12BinaryWireCodec.ARRAY_TYPE_TAG,
        "0x3E6F ChargedInfos header matches 57525|14652");
    int chargedCount = (int) r.u32();
    List<DecodedChargedInfo> charged = new ArrayList<>(chargedCount);
    for (int i = 0; i < chargedCount; i++) {
      check(r.u16() == P12BinaryWireCodec.itemTag16(i)
              && r.u16() == P12EconomyService.CHARGED_INFO_ENTRY_TYPE16,
          "0x3E6F ChargedInfos[" + i + "] item header matches");
      charged.add(new DecodedChargedInfo(
          r.u64(), r.u64(), r.u64(), r.u64(), r.u64(), r.u32(), r.u64()));
    }
    check(r.u16() == 14859 && r.u16() == P12BinaryWireCodec.ARRAY_TYPE_TAG,
        "0x3E6F PointRefunds header matches 14859|14652");
    int refundCount = (int) r.u32();
    List<DecodedPointRefund> refunds = new ArrayList<>(refundCount);
    for (int i = 0; i < refundCount; i++) {
      check(r.u16() == P12BinaryWireCodec.itemTag16(i)
              && r.u16() == P12EconomyService.POINT_REFUND_ENTRY_TYPE16,
          "0x3E6F PointRefunds[" + i + "] item header matches");
      refunds.add(new DecodedPointRefund(
          r.u64(), r.u64(), r.u32(), r.u32(), r.u32(), r.u8(), r.u64(), r.u64()));
    }
    check(r.remaining() == 0, "0x3E6F reply has zero unread trailing bytes");
    return new DecodedPointRefundReply(result, charged, refunds);
  }

  private static DecodedPointListReply decodePointListReply(Packet reply) {
    check(reply != null && reply.opcode() == 0x6F74, "0xC9FE reply opcode is 0x6F74");
    PacketReader r = new PacketReader(reply.body());
    int result = (int) r.u32();
    check(r.u16() == 39153 && r.u16() == P12BinaryWireCodec.ARRAY_TYPE_TAG,
        "0x6F74 PointList header matches 39153|14652");
    int count = (int) r.u32();
    List<DecodedPointListEntry> entries = new ArrayList<>(count);
    for (int i = 0; i < count; i++) {
      check(r.u16() == P12BinaryWireCodec.itemTag16(i)
              && r.u16() == P12EconomyService.POINT_LIST_ENTRY_TYPE16,
          "0x6F74 PointList[" + i + "] item header matches");
      entries.add(new DecodedPointListEntry(
          r.u64(), r.u32(), r.u32(), r.u32(), r.u8(), r.u64(), r.u64()));
    }
    check(r.remaining() == 0, "0x6F74 reply has zero unread trailing bytes");
    return new DecodedPointListReply(result, entries);
  }

  private static void seedRebateLedgerSchema(Database db) throws Exception {
    exec(db, "CREATE TABLE account(id INTEGER PRIMARY KEY, login TEXT UNIQUE,"
        + " cash_point INTEGER NOT NULL DEFAULT 0, bound_cash_point INTEGER NOT NULL DEFAULT 0,"
        + " banned INTEGER NOT NULL DEFAULT 0)");
    exec(db, "CREATE TABLE account_vip(account_id INTEGER PRIMARY KEY,"
        + " vip_step INTEGER NOT NULL DEFAULT 0, membership_expire TEXT DEFAULT '')");
    exec(db, "CREATE TABLE game_character(id INTEGER PRIMARY KEY, account_id INTEGER,"
        + " name TEXT, class_id INTEGER NOT NULL DEFAULT 1, level INTEGER NOT NULL DEFAULT 70,"
        + " gold INTEGER NOT NULL DEFAULT 0, dia INTEGER NOT NULL DEFAULT 0,"
        + " delete_at TEXT, updated_at TEXT)");
    exec(db, "CREATE TABLE character_cash_storage(id INTEGER PRIMARY KEY AUTOINCREMENT,"
        + " character_id INTEGER NOT NULL, item_row_id INTEGER NOT NULL, item_id TEXT,"
        + " product_id TEXT, status TEXT NOT NULL DEFAULT 'STORED',"
        + " tab TEXT NOT NULL DEFAULT 'PURCHASE', slot_index INTEGER NOT NULL DEFAULT -1,"
        + " stack_count INTEGER NOT NULL DEFAULT 1)");
    exec(db, "CREATE TABLE cash_product(id INTEGER PRIMARY KEY AUTOINCREMENT,"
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
        + " is_refundable INTEGER NOT NULL DEFAULT 0, is_presentable INTEGER NOT NULL DEFAULT 0,"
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
    exec(db, "CREATE TABLE inventory_tab_map(tab_value INTEGER PRIMARY KEY, scope TEXT, code TEXT)");
    exec(db, "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, Name_cn TEXT,"
        + " InventoryTab TEXT, IconPath TEXT, IconPathByGrade_value TEXT, EquipInfo_EquipPart TEXT)");
    exec(db, "INSERT INTO account(id,login,cash_point,bound_cash_point,banned) VALUES"
        + "(3,'Charlie',10000,0,0),(4,'LegacyUser',5000,0,0),(5,'EmptyUser',5000,0,0)");
    exec(db, "INSERT INTO game_character(id,account_id,name,class_id,level,gold,dia,delete_at,updated_at) VALUES"
        + "(301,3,'Charlie',1,70,10000,0,NULL,'now'),"
        + "(401,4,'LegacyUser',1,70,10000,0,NULL,'now'),"
        + "(501,5,'EmptyUser',1,70,10000,0,NULL,'now')");
    exec(db, "INSERT INTO cash_product(product_id,item_row_id,item_id,oid_product,category,"
        + "item_count,price_point,on_shelf,is_cash_usable,product_type,is_buyable_vip) VALUES"
        + "('solo_potion_1000',9001,'item_potion',2001,'CONSUME',1,1000,1,1,1,0),"
        + "('solo_expensive_99999',9002,'item_luxury',2002,'CONSUME',1,99999,1,1,1,0),"
        + "('entitlement_4977',0,'',1008,'ENTITLEMENT',1,500,1,1,1,0),"
        + "('entitlement_40',0,'',1006,'ENTITLEMENT',1,300,1,1,1,1)");
    exec(db, "INSERT INTO cash_purchase_log(account_id,character_id,product_id,price_point,cash_point_after,result)"
        + " VALUES(4,401,'legacy_item',400,4600,'OK')");
  }

  private static void verifyPointRebateLedgerClosure(Path dir) throws Exception {
    Path rebateDbPath = dir.resolve("rebate.db");
    Database db = new Database(rebateDbPath.toString(), SoloBalance.from(new Properties()));
    try {
      seedRebateLedgerSchema(db);
      FeatureDb featureDb = new FeatureDb(db);
      P12WaveStateDao dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
      Session charlie = makeSession(301, 3L, "Charlie");
      Session legacy = makeSession(401, 4L, "LegacyUser");
      Session emptyUser = makeSession(501, 5L, "EmptyUser");

      // 1. Empty account & historical purchase-log compatibility
      Map<String, Object> emptyRefund =
          dispatch(db, emptyUser, P12EconomyService.OP_CASHSHOP_POINT_REFUND_LIST, new byte[0]);
      Map<String, Object> emptyList =
          dispatch(db, emptyUser, P12EconomyService.OP_CASHSHOP_POINT_LIST, new byte[0]);
      check(((Number) emptyRefund.get("Result")).intValue() == 0
              && ((Number) emptyRefund.get("ChargedInfos")).longValue() == 0L
              && ((Number) emptyRefund.get("PointRefunds")).longValue() == 0L,
          "empty account 0x1BAD returns Result=0 and empty arrays");
      check(((Number) emptyList.get("Result")).intValue() == 0
              && ((Number) emptyList.get("PointList")).longValue() == 0L,
          "empty account 0xC9FE returns Result=0 and empty PointList");

      DecodedPointRefundReply legacyReply = decodePointRefundReply(
          dispatchRaw(db, legacy, P12EconomyService.OP_CASHSHOP_POINT_REFUND_LIST, new byte[0]));
      check(legacyReply.result() == 0
              && legacyReply.chargedInfos().size() == 1
              && legacyReply.chargedInfos().get(0).totalSpent() == 400L
              && legacyReply.chargedInfos().get(0).totalRebate() == 0L
              && legacyReply.pointRefunds().isEmpty(),
          "legacy cash_purchase_log without ledger rows returns safe ChargedInfos summary");

      // 2. Regular cashshop purchase + rollback check
      FeatureService.Result soloOk = featureDb.soloPurchase(3L, 301L, "solo_potion_1000");
      check(soloOk.ok() && soloOk.cashAfter() == 9000,
          "CashShopStore soloPurchase succeeds and debits 1000 cash");
      check(queryLong(db, "SELECT COUNT(*) FROM p12_cashshop_point_ledger WHERE account_id=3 AND status='PENDING'") == 1L,
          "soloPurchase creates 1 PENDING rebate ledger row");
      check(queryLong(db, "SELECT rebate_points FROM p12_cashshop_point_ledger WHERE account_id=3 AND oid_product=2001") == 50L,
          "soloPurchase rebate_points equals 5% of 1000 = 50");

      FeatureService.Result soloFail = featureDb.soloPurchase(3L, 301L, "solo_expensive_99999");
      check(!soloFail.ok(), "insufficient cash soloPurchase fails");
      check(queryLong(db, "SELECT COUNT(*) FROM p12_cashshop_point_ledger WHERE account_id=3") == 1L,
          "failed soloPurchase rolls back without dirty ledger rows");

      // 3. Direct entitlement purchase + rollback check
      Map<String, Object> vipOk = dispatch(db, charlie, P12EconomyService.OP_CASHSHOP_VIP_BOOST, new byte[0]);
      check(((Number) vipOk.get("Result")).intValue() == 0, "direct entitlement purchase succeeds");
      check(queryLong(db, "SELECT cash_point FROM account WHERE id=3") == 8500L,
          "entitlement purchase debits 500 cash");
      check(queryLong(db, "SELECT COUNT(*) FROM p12_cashshop_point_ledger WHERE account_id=3 AND status='PENDING'") == 2L,
          "entitlement purchase creates 2nd PENDING rebate ledger row");
      check(queryLong(db, "SELECT rebate_points FROM p12_cashshop_point_ledger WHERE account_id=3 AND oid_product=1008") == 25L,
          "entitlement purchase rebate_points equals 5% of 500 = 25");

      Map<String, Object> vipFail = dispatch(db, charlie, P12EconomyService.OP_CASHSHOP_PERIOD_PKG, new byte[0]);
      check(((Number) vipFail.get("Result")).intValue() == 1, "VIP-restricted entitlement purchase rejected");
      check(queryLong(db, "SELECT COUNT(*) FROM p12_cashshop_point_ledger WHERE account_id=3") == 2L,
          "rejected entitlement purchase creates no dirty ledger rows");

      // 4. Protocol query assertions: 0x1BAD -> 0x3E6F & 0xC9FE -> 0x6F74
      DecodedPointRefundReply queryBeforeClaim = decodePointRefundReply(
          dispatchRaw(db, charlie, P12EconomyService.OP_CASHSHOP_POINT_REFUND_LIST, new byte[0]));
      check(queryBeforeClaim.result() == 0, "0x1BAD query returns Result=0");
      check(queryBeforeClaim.chargedInfos().size() == 1, "0x3E6F ChargedInfos non-empty");
      DecodedChargedInfo summaryBefore = queryBeforeClaim.chargedInfos().get(0);
      check(summaryBefore.totalSpent() == 1500L
              && summaryBefore.totalRebate() == 75L
              && summaryBefore.pendingRebate() == 75L
              && summaryBefore.claimedRebate() == 0L
              && summaryBefore.purchaseCount() == 2L,
          "0x3E6F ChargedInfos aggregates spent=1500, rebate=75, pending=75, count=2");
      check(queryBeforeClaim.pointRefunds().size() == 2, "0x3E6F PointRefunds has 2 ledger entries");
      long sumRefundRebates = queryBeforeClaim.pointRefunds().stream()
          .mapToLong(DecodedPointRefund::rebatePoints).sum();
      check(sumRefundRebates == 75L
              && queryBeforeClaim.pointRefunds().stream().allMatch(row -> row.statusCode() == 0),
          "0x3E6F PointRefunds match PENDING status and sum to 75");

      DecodedPointListReply listBeforeClaim = decodePointListReply(
          dispatchRaw(db, charlie, P12EconomyService.OP_CASHSHOP_POINT_LIST, new byte[0]));
      check(listBeforeClaim.result() == 0 && listBeforeClaim.entries().size() == 2,
          "0x6F74 PointList returns Result=0 with 2 PENDING rebate entries");
      DecodedPointListReply pagedList = decodePointListReply(
          dispatchRaw(db, charlie, P12EconomyService.OP_CASHSHOP_POINT_LIST,
              new PacketWriter().u32(1).toByteArray()));
      check(pagedList.result() == 0 && pagedList.entries().size() == 1,
          "0xC9FE respects bounded limit=1 pagination");

      // 5. Idempotent atomic rebate claim via 0x1BAD action=1 + duplicate rejection
      DecodedPointRefundReply claimReply = decodePointRefundReply(
          dispatchRaw(db, charlie, P12EconomyService.OP_CASHSHOP_POINT_REFUND_LIST,
              new PacketWriter().u32(1).toByteArray()));
      check(claimReply.result() == 0, "first rebate claim returns Result=0");
      check(queryLong(db, "SELECT cash_point FROM account WHERE id=3") == 8575L,
          "account cash_point increases by exact 75 rebate points to 8575");
      check(queryLong(db, "SELECT COUNT(*) FROM p12_cashshop_point_ledger WHERE account_id=3 AND status='CLAIMED'") == 2L,
          "both ledger rows transition to CLAIMED");
      check(claimReply.chargedInfos().size() == 1
              && claimReply.chargedInfos().get(0).pendingRebate() == 0L
              && claimReply.chargedInfos().get(0).claimedRebate() == 75L,
          "post-claim 0x3E6F reflects pending=0 and claimed=75");

      DecodedPointListReply listAfterClaim = decodePointListReply(
          dispatchRaw(db, charlie, P12EconomyService.OP_CASHSHOP_POINT_LIST, new byte[0]));
      check(listAfterClaim.result() == 0 && listAfterClaim.entries().size() == 3,
          "post-claim 0x6F74 PointList includes CLAIM_PAYOUT detail plus 2 CLAIMED ledger rows");
      check(listAfterClaim.entries().get(0).statusCode() == 2
              && listAfterClaim.entries().get(0).rebatePoints() == 75L
              && listAfterClaim.entries().get(0).balanceAfter() == 8575L,
          "post-claim 0x6F74 top entry reflects CLAIMED payout of 75 with balanceAfter=8575");

      DecodedPointRefundReply dupClaimReply = decodePointRefundReply(
          dispatchRaw(db, charlie, P12EconomyService.OP_CASHSHOP_POINT_REFUND_LIST,
              new PacketWriter().u32(1).toByteArray()));
      check(dupClaimReply.result() == 1, "immediate repeat 0x1BAD claim rejected with Result=1");
      check(queryLong(db, "SELECT cash_point FROM account WHERE id=3") == 8575L,
          "repeat claim does not increase account cash_point");
      P12EconomyService.RebateClaimResult dupApi =
          P12EconomyService.claimCashShopPointRebates(dao, 301);
      check(!dupApi.claimed() && dupApi.resultCode() == 1 && dupApi.claimedPoints() == 0L
              && dupApi.cashPointAfter() == 8575L,
          "direct API repeat claim returns rejected with 0 points credited");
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
