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

  private static List<String> queryShelfSnapshot(Database db, int characterId) throws Exception {
    List<String> rowsOut = new ArrayList<>();
    String sql =
        "SELECT slot_index, renewal_round, oid_product, product_id, price_point"
            + " FROM p12_intrusion_shop_shelf WHERE character_id=? ORDER BY slot_index";
    try (Connection conn = db.open(); PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          rowsOut.add(
              rs.getInt(1) + ":" + rs.getInt(2) + ":" + rs.getLong(3) + ":"
                  + rs.getString(4) + ":" + rs.getInt(5));
        }
      }
    }
    return rowsOut;
  }

  private static Set<String> queryShelfProductIds(Database db, int characterId) throws Exception {
    Set<String> ids = new HashSet<>();
    String sql = "SELECT product_id FROM p12_intrusion_shop_shelf WHERE character_id=?";
    try (Connection conn = db.open(); PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          ids.add(rs.getString(1));
        }
      }
    }
    return ids;
  }

  private static void seedIntrusionOfficialCatalog(Database db) throws Exception {
    exec(db, "CREATE TABLE account(id INTEGER PRIMARY KEY, login TEXT UNIQUE,"
        + " cash_point INTEGER NOT NULL DEFAULT 0, banned INTEGER NOT NULL DEFAULT 0)");
    exec(db, "CREATE TABLE game_character(id INTEGER PRIMARY KEY, account_id INTEGER,"
        + " name TEXT, class_id INTEGER NOT NULL DEFAULT 1, gold INTEGER NOT NULL DEFAULT 0,"
        + " dia INTEGER NOT NULL DEFAULT 0, delete_at TEXT, updated_at TEXT)");
    exec(db, "CREATE TABLE cash_product(product_id TEXT PRIMARY KEY, oid_product INTEGER,"
        + " category TEXT DEFAULT '', price_point INTEGER, discount_price INTEGER DEFAULT 0,"
        + " on_shelf INTEGER, is_cash_usable INTEGER, is_gold_usable INTEGER DEFAULT 0)");
    exec(db, "CREATE TABLE direct_purchase_product(oid_product INTEGER PRIMARY KEY,"
        + " product_id TEXT NOT NULL, product_name TEXT NOT NULL, usable_class INTEGER NOT NULL DEFAULT 0,"
        + " price INTEGER NOT NULL, discount_price INTEGER NOT NULL, is_cash_usable INTEGER NOT NULL DEFAULT 1,"
        + " account_max_quantity INTEGER NOT NULL DEFAULT 0, purchase_interval INTEGER NOT NULL DEFAULT 0,"
        + " limit_week TEXT NOT NULL DEFAULT '', limit_time TEXT NOT NULL DEFAULT '',"
        + " is_buyable_vip INTEGER NOT NULL DEFAULT 0, enabled INTEGER NOT NULL DEFAULT 1)");
    exec(db, "CREATE TABLE cash_purchase_log(id INTEGER PRIMARY KEY AUTOINCREMENT,"
        + " account_id INTEGER, character_id INTEGER, product_id TEXT,"
        + " price_point INTEGER, cash_point_after INTEGER, result TEXT)");
    exec(db, "INSERT INTO account VALUES(1,'Rich',10000,0),(2,'Poor',50,0)");
    exec(db, "INSERT INTO game_character VALUES"
        + "(201,1,'Rich',1,5000,0,NULL,'now'),(202,2,'Poor',1,5000,0,NULL,'now')");
    int[] tierPrices = {0, 100, 200, 200, 300, 300, 400, 400, 500, 500};
    for (int i = 0; i < tierPrices.length; i++) {
      long oid = 104100801L + i;
      int price = tierPrices[i];
      exec(db, "INSERT INTO direct_purchase_product(oid_product,product_id,product_name,price,"
          + "discount_price,is_cash_usable,enabled) VALUES("
          + oid + ",'#direct#','刷新列表（第" + (i + 1) + "次）'," + price + "," + price + ",1,1)");
    }
    for (int i = 1; i <= 10; i++) {
      exec(db, "INSERT INTO cash_product(product_id,oid_product,category,price_point,on_shelf,is_cash_usable)"
          + " VALUES('shop_item_" + i + "'," + (200000 + i) + ",'GENERAL'," + (100 * i) + ",1,1)");
    }
    exec(db, "INSERT INTO cash_product(product_id,oid_product,category,price_point,on_shelf,is_cash_usable)"
        + " VALUES('off_shelf_item',299991,'GENERAL',500,0,1),('free_item',299992,'GENERAL',0,1,1)");
  }

  private static void verifyIntrusionShopTieredPricingQuotaAndShelf(Path dir) throws Exception {
    Path intrusionDbPath = dir.resolve("intrusion_official.db");
    Database db = new Database(intrusionDbPath.toString());
    try {
      seedIntrusionOfficialCatalog(db);
      Session rich = makeSession(201, 1L, "Rich");
      Session poor = makeSession(202, 2L, "Poor");
      int[] expectedPrices = {0, 100, 200, 200, 300, 300, 400, 400, 500, 500};
      long expectedCash = 10000L;
      Set<String> prevProducts = Set.of();

      for (int round = 1; round <= 10; round++) {
        Map<String, Object> reply =
            dispatch(db, rich, P12EconomyService.OP_CASHSHOP_RENEW_INTRUSION, new byte[0]);
        check(((Number) reply.get("Result")).intValue() == 0, "0x2184 round #" + round + " succeeds");
        check(((Number) reply.get("RenewalCount")).intValue() == round,
            "0x2184 round #" + round + " returns RenewalCount=" + round);
        expectedCash -= expectedPrices[round - 1];
        check(queryLong(db, "SELECT cash_point FROM account WHERE id=1") == expectedCash,
            "0x2184 round #" + round + " deducted " + expectedPrices[round - 1] + " cash");
        check(queryLong(db, "SELECT COUNT(*) FROM p12_intrusion_shop_shelf"
                + " WHERE character_id=201 AND renewal_round=" + round) == 6L,
            "0x2184 round #" + round + " persisted 6 shelf items");
        Set<String> curProducts = queryShelfProductIds(db, 201);
        check(curProducts.size() == 6 && !curProducts.contains("off_shelf_item")
                && !curProducts.contains("free_item"),
            "0x2184 round #" + round + " shelf contains 6 unique on-shelf paid products");
        if (!prevProducts.isEmpty()) {
          check(!curProducts.equals(prevProducts),
              "0x2184 round #" + round + " shelf differs from previous round");
        }
        prevProducts = curProducts;
      }

      check(expectedCash == 10000L - 2900L, "rounds 1..10 total cash deduction equals 2900");
      check(queryLong(db, "SELECT used_count FROM p12_cashshop_quota"
              + " WHERE character_id=201 AND quota_key='intrusion_shop_renew'") == 10L,
          "p12_cashshop_quota used_count == 10 after 10 rounds");

      // 11th renewal in same cycle must fail-closed without mutating balance, quota, or shelf
      List<String> shelfAtCap = queryShelfSnapshot(db, 201);
      Map<String, Object> eleventh =
          dispatch(db, rich, P12EconomyService.OP_CASHSHOP_RENEW_INTRUSION, new byte[0]);
      check(((Number) eleventh.get("Result")).intValue() == 1, "11th 0x2184 rejected at daily cap");
      check(queryLong(db, "SELECT cash_point FROM account WHERE id=1") == expectedCash,
          "11th rejected 0x2184 leaves cash unchanged");
      check(queryLong(db, "SELECT used_count FROM p12_cashshop_quota"
              + " WHERE character_id=201 AND quota_key='intrusion_shop_renew'") == 10L,
          "11th rejected 0x2184 leaves used_count at 10");
      check(queryShelfSnapshot(db, 201).equals(shelfAtCap),
          "11th rejected 0x2184 leaves persisted shelf untouched");

      // Cross-day reset: move expires_at into the past -> resets to free 1st renewal
      exec(db, "UPDATE p12_cashshop_quota SET expires_at=" + (System.currentTimeMillis() - 60_000L)
          + " WHERE character_id=201 AND quota_key='intrusion_shop_renew'");
      Map<String, Object> resetReply =
          dispatch(db, rich, P12EconomyService.OP_CASHSHOP_RENEW_INTRUSION, new byte[0]);
      check(((Number) resetReply.get("Result")).intValue() == 0,
          "0x2184 succeeds after daily quota expiry");
      check(((Number) resetReply.get("RenewalCount")).intValue() == 1,
          "0x2184 resets RenewalCount to 1 after daily expiry");
      check(queryLong(db, "SELECT cash_point FROM account WHERE id=1") == expectedCash,
          "0x2184 post-reset 1st renewal is free (0 cash deducted)");
      check(queryLong(db, "SELECT used_count FROM p12_cashshop_quota"
              + " WHERE character_id=201 AND quota_key='intrusion_shop_renew'") == 1L,
          "0x2184 post-reset quota used_count reset to 1");
      check(queryLong(db, "SELECT COUNT(*) FROM p12_intrusion_shop_shelf"
              + " WHERE character_id=201 AND renewal_round=1") == 6L,
          "0x2184 post-reset shelf updated to renewal_round=1");

      // Insufficient balance on 2nd renewal (balance=50 < 100) must roll back cleanly
      Map<String, Object> poorFirst =
          dispatch(db, poor, P12EconomyService.OP_CASHSHOP_RENEW_INTRUSION, new byte[0]);
      check(((Number) poorFirst.get("Result")).intValue() == 0
              && ((Number) poorFirst.get("RenewalCount")).intValue() == 1,
          "poor player 1st free 0x2184 succeeds");
      List<String> poorShelfRound1 = queryShelfSnapshot(db, 202);
      Map<String, Object> poorSecond =
          dispatch(db, poor, P12EconomyService.OP_CASHSHOP_RENEW_INTRUSION, new byte[0]);
      check(((Number) poorSecond.get("Result")).intValue() == 1,
          "poor player 2nd 0x2184 rejected when cash_point < 100");
      check(queryLong(db, "SELECT cash_point FROM account WHERE id=2") == 50L,
          "poor player cash_point unchanged after 2nd 0x2184 rejection");
      check(queryLong(db, "SELECT used_count FROM p12_cashshop_quota"
              + " WHERE character_id=202 AND quota_key='intrusion_shop_renew'") == 1L,
          "poor player quota used_count stays 1 after 2nd 0x2184 rejection");
      check(queryShelfSnapshot(db, 202).equals(poorShelfRound1),
          "poor player round-1 shelf untouched after 2nd 0x2184 rejection");

      // Missing official tier row when direct_purchase_product exists -> fail-closed
      exec(db, "DELETE FROM direct_purchase_product WHERE oid_product=104100802");
      Map<String, Object> missingTier =
          dispatch(db, rich, P12EconomyService.OP_CASHSHOP_RENEW_INTRUSION, new byte[0]);
      check(((Number) missingTier.get("Result")).intValue() == 1,
          "0x2184 rejects fail-closed when official direct_purchase_product tier is missing");
    } finally {
      P12WaveRouter.shutdownBatchEngine(db);
      P12EconomyService.clearArbitrageCache(db);
      db.close();
      Files.deleteIfExists(intrusionDbPath);
      Files.deleteIfExists(Path.of(intrusionDbPath + "-wal"));
      Files.deleteIfExists(Path.of(intrusionDbPath + "-shm"));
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
      verifyIntrusionShopTieredPricingQuotaAndShelf(dir);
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
