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
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.P12EconomyService;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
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

  private static void seedIntrusionCatalog(Database db) throws Exception {
    exec(db, "CREATE TABLE direct_purchase_product(oid_product INTEGER PRIMARY KEY,"
        + " product_id TEXT NOT NULL, product_name TEXT NOT NULL, price INTEGER NOT NULL,"
        + " discount_price INTEGER NOT NULL DEFAULT 0, is_cash_usable INTEGER NOT NULL DEFAULT 1,"
        + " usable_class INTEGER NOT NULL DEFAULT 0, is_buyable_vip INTEGER NOT NULL DEFAULT 0,"
        + " limit_week TEXT NOT NULL DEFAULT '', limit_time TEXT NOT NULL DEFAULT '',"
        + " account_max_quantity INTEGER NOT NULL DEFAULT 0, purchase_interval INTEGER NOT NULL DEFAULT 0,"
        + " enabled INTEGER NOT NULL DEFAULT 1)");
    int[] tiers = {0, 100, 200, 200, 300, 300, 400, 400, 500, 500};
    for (int i = 0; i < tiers.length; i++) {
      long oid = 104100801L + i;
      int price = tiers[i];
      exec(db, "INSERT INTO direct_purchase_product(oid_product,product_id,product_name,price,"
          + "discount_price,is_cash_usable,enabled) VALUES("
          + oid + ",'#direct#','刷新列表（第" + (i + 1) + "次）'," + price + "," + price + ",1,1)");
    }
    exec(db, "INSERT INTO account VALUES(3,'Charlie',10000,0),(4,'Dana',50,0)");
    exec(db, "INSERT INTO game_character VALUES"
        + "(103,3,'Charlie',1,10000,500,NULL,'now'),"
        + "(104,4,'Dana',1,10000,500,NULL,'now')");
    exec(db, "INSERT INTO cash_product(product_id,oid_product,price_point,on_shelf,is_cash_usable)"
        + " VALUES('mystery_item_1',20001,150,1,1),('mystery_item_2',20002,250,1,1),"
        + "('mystery_item_3',20003,350,1,1),('mystery_item_4',20004,450,1,1),"
        + "('mystery_item_5',20005,550,1,1),('mystery_item_6',20006,650,1,1),"
        + "('mystery_item_7',20007,750,1,1),('mystery_item_off',20099,999,0,1)");
  }

  private static void verifySnapshotValid(String snapshot, int expectedRound, Set<Long> legalOids) {
    check(snapshot != null && snapshot.startsWith("round=" + expectedRound + ";oids="),
        "intrusion_shop_items snapshot prefix matches round=" + expectedRound);
    String oidsPart = snapshot.substring(("round=" + expectedRound + ";oids=").length());
    check(!oidsPart.isBlank(), "intrusion_shop_items oids list is non-empty");
    String[] parts = oidsPart.split(",");
    Set<Long> seen = new HashSet<>();
    for (String part : parts) {
      long oid = Long.parseLong(part);
      check(legalOids.contains(oid), "intrusion_shop_items oid " + oid + " is on-shelf legal");
      check(seen.add(oid), "intrusion_shop_items oid " + oid + " is unique");
    }
    check(seen.size() == 6, "intrusion_shop_items contains 6 shelf items");
  }

  private static void verifyIntrusionShopRenewClosure(Database db, P12WaveStateDao dao)
      throws Exception {
    seedIntrusionCatalog(db);
    Set<Long> legalOids = Set.of(20001L, 20002L, 20003L, 20004L, 20005L, 20006L, 20007L);
    Session charlie = makeSession(103, 3L, "Charlie");
    int[] tiers = {0, 100, 200, 200, 300, 300, 400, 400, 500, 500};
    long cashStart = queryLong(db, "SELECT cash_point FROM account WHERE id=3");
    long expectedCash = cashStart;
    String prevSnapshot = null;

    for (int round = 1; round <= 10; round++) {
      Map<String, Object> reply =
          dispatch(db, charlie, P12EconomyService.OP_CASHSHOP_RENEW_INTRUSION, new byte[0]);
      check(((Number) reply.get("Result")).intValue() == 0,
          "0x2184 round #" + round + " succeeds");
      check(((Number) reply.get("RenewalCount")).intValue() == round,
          "0x2184 round #" + round + " RenewalCount=" + round);
      expectedCash -= tiers[round - 1];
      check(queryLong(db, "SELECT cash_point FROM account WHERE id=3") == expectedCash,
          "0x2184 round #" + round + " deducted tier=" + tiers[round - 1]);
      String snapshot = queryString(db,
          "SELECT pref_value FROM p12_player_preferences"
              + " WHERE character_id=103 AND pref_key='intrusion_shop_items'");
      verifySnapshotValid(snapshot, round, legalOids);
      check(!snapshot.equals(prevSnapshot), "0x2184 round #" + round + " updated snapshot");
      prevSnapshot = snapshot;
    }
    check(cashStart - expectedCash == 2900L, "0x2184 rounds 1..10 total charge is 2900 cash");
    check(P12EconomyService.loadCashShopQuotaUsed(dao, 103, "intrusion_shop_renew") == 10,
        "intrusion_shop_renew quota used_count persisted as 10");

    // 11th renew rejected fail-closed; snapshot and balance stay intact
    Map<String, Object> eleventh =
        dispatch(db, charlie, P12EconomyService.OP_CASHSHOP_RENEW_INTRUSION, new byte[0]);
    check(((Number) eleventh.get("Result")).intValue() == 1,
        "0x2184 11th renew rejected at daily cap 10");
    check(queryLong(db, "SELECT cash_point FROM account WHERE id=3") == expectedCash,
        "0x2184 11th reject leaves cash untouched");
    check(prevSnapshot.equals(queryString(db,
        "SELECT pref_value FROM p12_player_preferences"
            + " WHERE character_id=103 AND pref_key='intrusion_shop_items'")),
        "0x2184 11th reject keeps previous intrusion_shop_items snapshot");

    // Insufficient cash on paid 2nd renew keeps round-1 snapshot and balance untouched
    Session dana = makeSession(104, 4L, "Dana");
    Map<String, Object> danaFree =
        dispatch(db, dana, P12EconomyService.OP_CASHSHOP_RENEW_INTRUSION, new byte[0]);
    check(((Number) danaFree.get("Result")).intValue() == 0
            && ((Number) danaFree.get("RenewalCount")).intValue() == 1,
        "Dana free 1st renew succeeds with 50 cash");
    String danaSnap1 = queryString(db,
        "SELECT pref_value FROM p12_player_preferences"
            + " WHERE character_id=104 AND pref_key='intrusion_shop_items'");
    verifySnapshotValid(danaSnap1, 1, legalOids);
    Map<String, Object> danaPoor =
        dispatch(db, dana, P12EconomyService.OP_CASHSHOP_RENEW_INTRUSION, new byte[0]);
    check(((Number) danaPoor.get("Result")).intValue() == 1,
        "Dana 2nd renew rejected when cash 50 < 100");
    check(queryLong(db, "SELECT cash_point FROM account WHERE id=4") == 50L,
        "Dana cash stays 50 after rejected 2nd renew");
    check(danaSnap1.equals(queryString(db,
        "SELECT pref_value FROM p12_player_preferences"
            + " WHERE character_id=104 AND pref_key='intrusion_shop_items'")),
        "Dana snapshot stays unchanged after insufficient balance rejection");

    // Missing/disabled official tier config fails closed
    exec(db, "UPDATE account SET cash_point=500 WHERE id=4");
    exec(db, "UPDATE direct_purchase_product SET enabled=0 WHERE oid_product=104100802");
    Map<String, Object> danaDisabled =
        dispatch(db, dana, P12EconomyService.OP_CASHSHOP_RENEW_INTRUSION, new byte[0]);
    check(((Number) danaDisabled.get("Result")).intValue() == 1,
        "0x2184 fails closed when tier 104100802 is disabled");
    check(queryLong(db, "SELECT cash_point FROM account WHERE id=4") == 500L,
        "disabled tier reject leaves Dana cash untouched");
    exec(db, "UPDATE direct_purchase_product SET enabled=1 WHERE oid_product=104100802");

    // Cross-day reset restores round 1 free refresh and resumes round 2 at 100 cash
    long yesterday = System.currentTimeMillis() - 86_400_000L;
    exec(db, "UPDATE p12_cashshop_quota SET last_purchased_at=" + yesterday
        + ", expires_at=" + (yesterday + 1_000L)
        + " WHERE character_id=103 AND quota_key='intrusion_shop_renew'");
    Map<String, Object> nextDayFree =
        dispatch(db, charlie, P12EconomyService.OP_CASHSHOP_RENEW_INTRUSION, new byte[0]);
    check(((Number) nextDayFree.get("Result")).intValue() == 0
            && ((Number) nextDayFree.get("RenewalCount")).intValue() == 1,
        "cross-day reset restores free 1st renew with RenewalCount=1");
    check(queryLong(db, "SELECT cash_point FROM account WHERE id=3") == expectedCash,
        "cross-day 1st renew is free (0 cash deducted)");
    String resetSnap = queryString(db,
        "SELECT pref_value FROM p12_player_preferences"
            + " WHERE character_id=103 AND pref_key='intrusion_shop_items'");
    verifySnapshotValid(resetSnap, 1, legalOids);
    Map<String, Object> nextDayPaid =
        dispatch(db, charlie, P12EconomyService.OP_CASHSHOP_RENEW_INTRUSION, new byte[0]);
    check(((Number) nextDayPaid.get("Result")).intValue() == 0
            && ((Number) nextDayPaid.get("RenewalCount")).intValue() == 2,
        "cross-day 2nd renew succeeds with RenewalCount=2");
    check(queryLong(db, "SELECT cash_point FROM account WHERE id=3") == expectedCash - 100L,
        "cross-day 2nd renew deducts 100 cash");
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
      verifyIntrusionShopRenewClosure(db, dao);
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
