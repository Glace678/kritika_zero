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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.P12EconomyService;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.protocol.CashProductCodec;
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
    List<Packet> sink = new ArrayList<>();
    P12WaveRouter.dispatch(db, actor, new Packet(opcode, body), sink::add);
    if (sink.isEmpty()) {
      return Map.of();
    }
    return P12BinaryWireCodec.decodeReply(P12BinaryWireCodec.route(opcode), sink.get(0).body());
  }

  private static byte[] dispatchRaw(Database db, Session actor, int opcode, byte[] body) {
    List<Packet> sink = new ArrayList<>();
    P12WaveRouter.dispatch(db, actor, new Packet(opcode, body), sink::add);
    check(!sink.isEmpty(), "expected reply packet for 0x" + Integer.toHexString(opcode));
    return sink.get(0).body();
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

  private static List<CashProductCodec.Element> decodeProductArray(
      byte[] body, int offset, int expectedFieldTag, int[] nextOffset) {
    PacketReader r = new PacketReader(body);
    if (offset > 0) {
      r.bytes(offset);
    }
    int tag = r.u16();
    int type = r.u16();
    check(tag == expectedFieldTag && type == P12BinaryWireCodec.ARRAY_TYPE_TAG,
        "product array header matches tag=" + expectedFieldTag);
    int count = (int) r.u32();
    int pos = offset + 8;
    List<CashProductCodec.Element> out = new ArrayList<>(count);
    int[] cursor = new int[1];
    for (int i = 0; i < count; i++) {
      int itemTag = (body[pos] & 0xFF) | ((body[pos + 1] & 0xFF) << 8);
      check(itemTag == P12BinaryWireCodec.itemTag16(i), "item tag matches index " + i);
      pos += 2;
      CashProductCodec.Element el = CashProductCodec.decode(body, pos, cursor);
      out.add(el);
      pos += cursor[0];
    }
    if (nextOffset != null && nextOffset.length > 0) {
      nextOffset[0] = pos;
    }
    return out;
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

  private static void seedExtendedClosureSchema(Database db) throws Exception {
    exec(db, "ALTER TABLE cash_product ADD COLUMN is_refundable INTEGER NOT NULL DEFAULT 0");
    exec(db, "ALTER TABLE cash_product ADD COLUMN category_id INTEGER NOT NULL DEFAULT 0");
    exec(db, "ALTER TABLE cash_product ADD COLUMN featured INTEGER NOT NULL DEFAULT 0");
    exec(db, "ALTER TABLE cash_product ADD COLUMN product_name TEXT DEFAULT ''");
    exec(db, "ALTER TABLE cash_product ADD COLUMN item_count INTEGER NOT NULL DEFAULT 1");
    exec(db, "ALTER TABLE cash_product ADD COLUMN expire_product INTEGER NOT NULL DEFAULT 0");
    exec(db, "CREATE TABLE character_cash_storage(id INTEGER PRIMARY KEY AUTOINCREMENT,"
        + " character_id INTEGER NOT NULL, item_row_id INTEGER NOT NULL DEFAULT 1,"
        + " item_id TEXT DEFAULT '', product_id TEXT NOT NULL, status TEXT NOT NULL DEFAULT 'STORED',"
        + " purchased_at TEXT DEFAULT '2026-01-01 00:00:00', claimed_at TEXT,"
        + " tab TEXT NOT NULL DEFAULT 'PURCHASE', slot_index INTEGER NOT NULL DEFAULT 0,"
        + " stack_count INTEGER NOT NULL DEFAULT 1, expire_at TEXT DEFAULT '')");
    exec(db, "CREATE TABLE direct_purchase_product(oid_product INTEGER PRIMARY KEY,"
        + " product_id TEXT, product_name TEXT, price INTEGER NOT NULL,"
        + " discount_price INTEGER NOT NULL DEFAULT 0, is_cash_usable INTEGER NOT NULL DEFAULT 1)");
    exec(db, "INSERT INTO direct_purchase_product VALUES"
        + "(104100901,'#direct#','刷新抽奖池（1次）',500,500,1),"
        + "(104100902,'#direct#','刷新抽奖池（2次）',1000,1000,1)");
    exec(db, "INSERT INTO cash_product(product_id,oid_product,category,product_name,price_point,"
        + "discount_price,on_shelf,is_cash_usable,usable_class,is_buyable_vip,sold_count,"
        + "limit_product_count,is_refundable,category_id,featured,item_count,expire_product) VALUES"
        + "('CN_Avatar_01',20001,'AVATAR','星穹时装箱',1200,900,1,1,0,0,5,0,1,10,1,1,0),"
        + "('CN_Consumable_01',20002,'CONSUME','强化保护券',600,0,1,1,0,0,2,0,0,20,0,5,0),"
        + "('CN_OffShelf_01',20003,'AVATAR','下架测试装',800,0,0,1,0,0,0,0,1,10,0,1,0),"
        + "('CN_Event_01',20004,'EVENT','限时活动礼盒',100,0,1,1,0,0,0,0,0,30,0,1,7)");
  }

  private static void verifyCancelPurchaseClosure(Database db) throws Exception {
    Session alice = makeSession(101, 1L, "Alice");
    Session bob = makeSession(102, 2L, "Bob");
    exec(db, "UPDATE account SET cash_point=10000 WHERE id=1");
    exec(db, "INSERT INTO cash_purchase_log(account_id,character_id,product_id,price_point,"
        + "cash_point_after,result) VALUES"
        + "(1,101,'CN_Avatar_01',900,10000,'OK'),"
        + "(1,101,'CN_Consumable_01',600,10000,'OK')");
    exec(db, "INSERT INTO character_cash_storage(id,character_id,product_id,status,tab,stack_count)"
        + " VALUES"
        + "(501,101,'CN_Avatar_01','STORED','PURCHASE',1),"
        + "(502,101,'CN_Avatar_01','CLAIMED','PURCHASE',1),"
        + "(503,101,'CN_Consumable_01','STORED','PURCHASE',5)");

    // 1. Cross-owner cancel rejected
    Map<String, Object> crossOwner =
        dispatch(db, bob, P12EconomyService.OP_CASHSHOP_CANCEL_PURCHASE,
            new PacketWriter().u64(501L).toByteArray());
    check(((Number) crossOwner.get("Result")).intValue() != 0, "0x5706 rejects cross-owner cancel");

    // 2. Refundable + STORED cancel succeeds atomically
    long soldBefore = queryLong(db, "SELECT sold_count FROM cash_product WHERE product_id='CN_Avatar_01'");
    Map<String, Object> okCancel =
        dispatch(db, alice, P12EconomyService.OP_CASHSHOP_CANCEL_PURCHASE,
            new PacketWriter().u64(501L).toByteArray());
    check(((Number) okCancel.get("Result")).intValue() == 0, "0x5706 refundable STORED cancel succeeds");
    check("REFUNDED".equals(queryString(db, "SELECT status FROM character_cash_storage WHERE id=501")),
        "0x5706 updates storage status to REFUNDED");
    check(queryLong(db, "SELECT cash_point FROM account WHERE id=1") == 10900L,
        "0x5706 refunds exact original paid cash_point");
    check(queryLong(db, "SELECT sold_count FROM cash_product WHERE product_id='CN_Avatar_01'")
            == soldBefore - 1L,
        "0x5706 decrements sold_count by 1");
    check(queryLong(db, "SELECT COUNT(*) FROM cash_purchase_log WHERE account_id=1"
            + " AND product_id='CN_Avatar_01' AND result='REFUND'") == 1L,
        "0x5706 writes REFUND reversal log");

    // 3. Replay cancel rejected without double refund
    Map<String, Object> replay =
        dispatch(db, alice, P12EconomyService.OP_CASHSHOP_CANCEL_PURCHASE,
            new PacketWriter().u64(501L).toByteArray());
    check(((Number) replay.get("Result")).intValue() != 0, "0x5706 rejects replay cancel");
    check(queryLong(db, "SELECT cash_point FROM account WHERE id=1") == 10900L,
        "0x5706 replay does not double-refund cash_point");

    // 4. CLAIMED item rejected
    Map<String, Object> claimed =
        dispatch(db, alice, P12EconomyService.OP_CASHSHOP_CANCEL_PURCHASE,
            new PacketWriter().u64(502L).toByteArray());
    check(((Number) claimed.get("Result")).intValue() != 0, "0x5706 rejects CLAIMED item");

    // 5. Non-refundable (is_refundable=0) rejected
    Map<String, Object> nonRefundable =
        dispatch(db, alice, P12EconomyService.OP_CASHSHOP_CANCEL_PURCHASE,
            new PacketWriter().u64(503L).toByteArray());
    check(((Number) nonRefundable.get("Result")).intValue() != 0,
        "0x5706 rejects is_refundable=0 product");
    check("STORED".equals(queryString(db, "SELECT status FROM character_cash_storage WHERE id=503")),
        "0x5706 leaves non-refundable storage status STORED");
    check(queryLong(db, "SELECT cash_point FROM account WHERE id=1") == 10900L,
        "0x5706 failed cancels leave cash_point unchanged");
  }

  private static void verifyCatalogAndProductInfoClosure(Database db) throws Exception {
    Session alice = makeSession(101, 1L, "Alice");

    // 0x535C RequestHotList (category=10)
    byte[] hotRaw =
        dispatchRaw(db, alice, P12EconomyService.OP_CASHSHOP_HOT_LIST,
            new PacketWriter().u32(10).toByteArray());
    PacketReader hotReader = new PacketReader(hotRaw);
    long hotOnPage = hotReader.u32();
    int hotResult = (int) hotReader.u32();
    int hotCategory = (int) hotReader.u32();
    List<CashProductCodec.Element> hotProducts = decodeProductArray(hotRaw, 12, 7344, null);
    check(hotResult == 0 && hotCategory == 10 && hotOnPage > 0 && hotProducts.size() == hotOnPage,
        "0x535C returns Result=0, Category=10, OnPageProductCount>0 and matching ProductList");
    check(hotProducts.stream().anyMatch(e -> e.oidProduct == 20001L),
        "0x535C includes on-shelf category 10 product 20001");
    check(hotProducts.stream().noneMatch(e -> e.oidProduct == 20003L),
        "0x535C excludes off-shelf product 20003");

    // 0x8A49 RequestMainHotList
    byte[] mainRaw = dispatchRaw(db, alice, P12EconomyService.OP_CASHSHOP_MAIN_HOT_LIST, new byte[0]);
    PacketReader mainReader = new PacketReader(mainRaw);
    long mainOnPage = mainReader.u32();
    int mainResult = (int) mainReader.u32();
    List<CashProductCodec.Element> mainProducts = decodeProductArray(mainRaw, 8, 7344, null);
    check(mainResult == 0 && mainOnPage > 0 && mainProducts.size() == mainOnPage,
        "0x8A49 returns Result=0, OnPageProductCount>0 and non-empty ProductList");

    // 0xF2AC RequestRealtimeHotList
    byte[] rtRaw = dispatchRaw(db, alice, P12EconomyService.OP_CASHSHOP_REALTIME_HOT_LIST, new byte[0]);
    int rtResult = (int) new PacketReader(rtRaw).u32();
    List<CashProductCodec.Element> rtProducts = decodeProductArray(rtRaw, 4, 7344, null);
    check(rtResult == 0 && !rtProducts.isEmpty(),
        "0xF2AC returns Result=0 and non-empty realtime ProductList");

    // 0x40FF RequestProductInfo (on-shelf promotion product 20001)
    byte[] detailRaw =
        dispatchRaw(db, alice, P12EconomyService.OP_CASHSHOP_PRODUCT_INFO,
            new PacketWriter().u32(20001).toByteArray());
    int detailResult = (int) new PacketReader(detailRaw).u32();
    int[] afterDetail = new int[1];
    List<CashProductCodec.Element> detailItems = decodeProductArray(detailRaw, 4, 28721, afterDetail);
    boolean isPromo = detailRaw[afterDetail[0]] != 0;
    check(detailResult == 0 && detailItems.size() == 1 && detailItems.get(0).oidProduct == 20001L
            && isPromo,
        "0x40FF returns Result=0, single product 20001 and IsPromotion=true");

    // 0x40FF RequestProductInfo (off-shelf and unknown products rejected)
    Map<String, Object> offShelf =
        dispatch(db, alice, P12EconomyService.OP_CASHSHOP_PRODUCT_INFO,
            new PacketWriter().u32(20003).toByteArray());
    Map<String, Object> missing =
        dispatch(db, alice, P12EconomyService.OP_CASHSHOP_PRODUCT_INFO,
            new PacketWriter().u32(999999).toByteArray());
    check(((Number) offShelf.get("Result")).intValue() != 0, "0x40FF rejects off-shelf product");
    check(((Number) missing.get("Result")).intValue() != 0, "0x40FF rejects missing product");
  }

  private static void verifyCouponAndCleanupAndGachaClosure(Database db, P12WaveStateDao dao)
      throws Exception {
    Session alice = makeSession(101, 1L, "Alice");

    // 0x4B54 RequestDiscountCouponProductList
    byte[] couponListRaw =
        dispatchRaw(db, alice, P12EconomyService.OP_CASHSHOP_DISCOUNT_COUPON_LIST, new byte[0]);
    int clResult = (int) new PacketReader(couponListRaw).u32();
    int[] afterCl = new int[1];
    List<CashProductCodec.Element> clProducts = decodeProductArray(couponListRaw, 4, 7344, afterCl);
    PacketReader tail = new PacketReader(couponListRaw);
    tail.bytes(afterCl[0]);
    long totalCount = tail.u32();
    check(clResult == 0 && !clProducts.isEmpty() && totalCount >= clProducts.size(),
        "0x4B54 returns Result=0, eligible products and accurate TotalCount");

    // 0xE700 RequestUseDiscountCoupon
    check(((Number) dispatch(db, alice, P12EconomyService.OP_CASHSHOP_USE_COUPON,
            new PacketWriter().u32(777).u32(20001).toByteArray()).get("Result")).intValue() == 1,
        "0xE700 rejects when coupon does not exist");
    long futureMs = System.currentTimeMillis() + 86_400_000L;
    long pastMs = System.currentTimeMillis() - 60_000L;
    exec(db, "INSERT INTO p12_cashshop_coupon(coupon_id,character_id,target_oid_product,"
        + "discount_rate,expires_at,status) VALUES"
        + "(701,101,20001,20," + futureMs + ",'AVAILABLE'),"
        + "(702,101,20001,20," + pastMs + ",'AVAILABLE')");
    check(((Number) dispatch(db, alice, P12EconomyService.OP_CASHSHOP_USE_COUPON,
            new PacketWriter().u32(702).u32(20001).toByteArray()).get("Result")).intValue() == 1,
        "0xE700 rejects expired coupon");
    check(((Number) dispatch(db, alice, P12EconomyService.OP_CASHSHOP_USE_COUPON,
            new PacketWriter().u32(701).u32(20002).toByteArray()).get("Result")).intValue() == 1,
        "0xE700 rejects mismatched product coupon");
    check(((Number) dispatch(db, alice, P12EconomyService.OP_CASHSHOP_USE_COUPON,
            new PacketWriter().u32(701).u32(20001).toByteArray()).get("Result")).intValue() == 0,
        "0xE700 consumes valid held coupon");
    check("USED".equals(queryString(db, "SELECT status FROM p12_cashshop_coupon WHERE coupon_id=701")),
        "0xE700 marks coupon USED in DB");
    check(((Number) dispatch(db, alice, P12EconomyService.OP_CASHSHOP_USE_COUPON,
            new PacketWriter().u32(701).u32(20001).toByteArray()).get("Result")).intValue() == 1,
        "0xE700 rejects replay of consumed coupon");

    // 0x762E RequestDeleteExpiredEventProductList
    exec(db, "INSERT INTO character_cash_storage(id,character_id,product_id,status,tab,expire_at)"
        + " VALUES"
        + "(601,101,'CN_Event_01','STORED','EVENT','" + pastMs + "'),"
        + "(602,101,'CN_Event_01','STORED','EVENT','" + futureMs + "'),"
        + "(603,101,'CN_Avatar_01','STORED','PURCHASE','" + pastMs + "')");
    dispatch(db, alice, P12EconomyService.OP_CASHSHOP_DELETE_EXPIRED_EVENT, new byte[0]);
    check(queryLong(db, "SELECT COUNT(*) FROM character_cash_storage WHERE id=601") == 0L,
        "0x762E deletes expired STORED event product");
    check(queryLong(db, "SELECT COUNT(*) FROM character_cash_storage WHERE id=602") == 1L,
        "0x762E preserves unexpired event product");
    check(queryLong(db, "SELECT COUNT(*) FROM character_cash_storage WHERE id=603") == 1L,
        "0x762E preserves normal paid product");

    // 0x8A88 ResetGachaBoard (104100901=500, 104100902=1000)
    exec(db, "UPDATE account SET cash_point=1600 WHERE id=1");
    dispatch(db, alice, P12EconomyService.OP_CASHSHOP_RESET_GACHA_BOARD,
        new PacketWriter().u32(999999).toByteArray());
    check(queryLong(db, "SELECT cash_point FROM account WHERE id=1") == 1600L,
        "0x8A88 rejects unknown tier without deducting cash");
    dispatch(db, alice, P12EconomyService.OP_CASHSHOP_RESET_GACHA_BOARD,
        new PacketWriter().u32(104100901).toByteArray());
    check(queryLong(db, "SELECT cash_point FROM account WHERE id=1") == 1100L,
        "0x8A88 tier 104100901 deducts exact 500 cash");
    check(queryLong(db, "SELECT reset_count FROM p12_gacha_board WHERE character_id=101") == 1L,
        "0x8A88 tier 104100901 refreshes gacha board reset_count=1");
    dispatch(db, alice, P12EconomyService.OP_CASHSHOP_RESET_GACHA_BOARD,
        new PacketWriter().u32(104100902).toByteArray());
    check(queryLong(db, "SELECT cash_point FROM account WHERE id=1") == 100L,
        "0x8A88 tier 104100902 deducts exact 1000 cash");
    check(queryLong(db, "SELECT reset_count FROM p12_gacha_board WHERE character_id=101") == 2L,
        "0x8A88 tier 104100902 refreshes gacha board reset_count=2");
    dispatch(db, alice, P12EconomyService.OP_CASHSHOP_RESET_GACHA_BOARD,
        new PacketWriter().u32(104100901).toByteArray());
    check(queryLong(db, "SELECT cash_point FROM account WHERE id=1") == 100L,
        "0x8A88 rejects insufficient balance without deducting cash");
    check(queryLong(db, "SELECT reset_count FROM p12_gacha_board WHERE character_id=101") == 2L,
        "0x8A88 insufficient balance leaves board reset_count untouched");

    // Fail-closed extended routes (0x890F, 0xD433, 0xFA3F, 0x2446, 0x5829, 0x321F, 0xCC79, 0x5824, 0xD5B9, default 0x1BAD)
    long cashBeforeCharge = queryLong(db, "SELECT cash_point FROM account WHERE id=1");
    Map<String, Object> chargeReply =
        dispatch(db, alice, P12EconomyService.OP_CASHSHOP_CHARGE_CASH,
            new PacketWriter().u32(1000).toByteArray());
    check(((Number) chargeReply.get("Result")).intValue() == 1
            && ((Number) chargeReply.get("ProductNumber")).longValue() == 0L,
        "0x890F fails closed with Result=1, ProductNumber=0");
    dispatch(db, alice, P12EconomyService.OP_CASHSHOP_FINALIZE_CHARGE_CASH,
        new PacketWriter().u32(1000).toByteArray());
    check(queryLong(db, "SELECT cash_point FROM account WHERE id=1") == cashBeforeCharge,
        "0x890F and 0xD433 never credit cash_point");

    Map<String, Object> combo =
        dispatch(db, alice, P12EconomyService.OP_CASHSHOP_COMBO_PACKAGE_LIST, new byte[0]);
    check(((Number) combo.get("Result")).intValue() == 1,
        "0xFA3F fails closed with Result=1 when no combo seeds exist");
    Map<String, Object> autoPost =
        dispatch(db, alice, P12EconomyService.OP_CASHSHOP_AUTO_POST_REWARD_LIST, new byte[0]);
    check(((Number) autoPost.get("PurchaseCount")).longValue() == 0L
            && ((Number) autoPost.get("TargetOidProduct")).longValue() == 0L,
        "0x2446 returns 0 counts and empty ProductList");
    Map<String, Object> popupList =
        dispatch(db, alice, P12EconomyService.OP_CASHSHOP_POPUP_PRODUCT_LIST, new byte[0]);
    check(((Number) popupList.get("ProductList")).longValue() == 0L,
        "0x5829 returns empty ProductList");

    int[] disabledStatefulOps = {
      P12EconomyService.OP_CASHSHOP_FINALIZE_CHARGE_CASH,
      P12EconomyService.OP_CASHSHOP_LIST_CUSTOM_PACKAGE,
      P12EconomyService.OP_CASHSHOP_POPUP_OPEN,
      P12EconomyService.OP_CASHSHOP_POPUP_CLOSE,
      P12EconomyService.OP_CASHSHOP_ACTIVE_POPUP
    };
    for (int op : disabledStatefulOps) {
      Map<String, Object> ov = new LinkedHashMap<>();
      ov.put("Result", 0);
      P12EconomyService.handleWave2(dao, 101, alice, "CashShopSystem", new Packet(op, new byte[0]), ov);
      check(((Number) ov.get("Result")).intValue() == 1,
          "disabled CashShopSystem route 0x" + Integer.toHexString(op) + " overrides Result=1");
    }
    // Unimplemented reply route 0x1BAD RequestPointRefundList must NOT leak P12WaveHandlers default Result=0
    Map<String, Object> unimplReply = dispatch(db, alice, 0x1BAD, new byte[0]);
    check(((Number) unimplReply.get("Result")).intValue() == 1,
        "unimplemented CashShopSystem reply route 0x1BAD fails closed with Result=1");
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
      seedExtendedClosureSchema(db);
      verifyCancelPurchaseClosure(db);
      verifyCatalogAndProductInfoClosure(db);
      verifyCouponAndCleanupAndGachaClosure(db, dao);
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
