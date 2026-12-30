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
import java.time.Instant;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.FeatureConfig;
import org.jfzr.feature.P12EconomyService;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.session.Session;

public final class LoopG11CashShopClosureRegression {
  private static final long MIN_THIRTY_DAYS_DELTA_MS = (29L * 24L + 23L) * 3_600_000L;
  private static final ZoneId SERVER_ZONE = ZoneId.of("Asia/Shanghai");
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
        return rs.next() ? rs.getString(1) : "";
      }
    }
  }

  private static long expectedAppleMicros(long epochMillis) {
    return ChronoUnit.MICROS.between(
        FeatureConfig.MEMBERSHIP_EPOCH,
        Instant.ofEpochMilli(epochMillis).atZone(SERVER_ZONE).toLocalDateTime());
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
    exec(db, "CREATE TABLE direct_purchase_product(oid_product INTEGER PRIMARY KEY,"
        + " product_id TEXT NOT NULL, product_name TEXT NOT NULL, price INTEGER NOT NULL,"
        + " discount_price INTEGER NOT NULL DEFAULT 0, expire_product INTEGER NOT NULL DEFAULT 0,"
        + " usable_class INTEGER NOT NULL DEFAULT 0, is_cash_usable INTEGER NOT NULL DEFAULT 1,"
        + " is_gold_usable INTEGER NOT NULL DEFAULT 0, is_buyable_vip INTEGER NOT NULL DEFAULT 0,"
        + " account_max_quantity INTEGER NOT NULL DEFAULT 0, purchase_interval INTEGER NOT NULL DEFAULT 0,"
        + " limit_week TEXT NOT NULL DEFAULT '', limit_time TEXT NOT NULL DEFAULT '',"
        + " limit_product_count INTEGER NOT NULL DEFAULT 0, sold_count INTEGER NOT NULL DEFAULT 0,"
        + " enabled INTEGER NOT NULL DEFAULT 1)");
    exec(db, "CREATE TABLE direct_purchase_relation(parent_oid_product INTEGER NOT NULL,"
        + " ordinal INTEGER NOT NULL, oid_product INTEGER NOT NULL, product_id TEXT NOT NULL,"
        + " product_name TEXT NOT NULL, expire_product INTEGER NOT NULL DEFAULT 0,"
        + " item_count INTEGER NOT NULL DEFAULT 1, price INTEGER NOT NULL,"
        + " discount_price INTEGER NOT NULL DEFAULT 0, discount_rate INTEGER NOT NULL DEFAULT 0,"
        + " PRIMARY KEY(parent_oid_product, ordinal))");
    exec(db, "INSERT INTO account VALUES(1,'Alice',50000,0),(2,'Bob',50000,0),"
        + "(3,'Carol',200000,0),(4,'Dave',1000,0)");
    exec(db, "INSERT INTO game_character VALUES"
        + "(101,1,'Alice',1,10000,500,NULL,'now'),"
        + "(102,2,'Bob',1,10000,500,NULL,'now'),"
        + "(103,3,'Carol',1,10000,500,NULL,'now'),"
        + "(104,4,'Dave',1,10000,500,NULL,'now')");
    exec(db, "INSERT INTO cash_product(product_id,oid_product,price_point,on_shelf,is_cash_usable,"
        + "usable_class,is_buyable_vip,sold_count,limit_product_count) VALUES"
        + "('entitlement_5d2',1007,100,1,1,0,0,0,0),"
        + "('entitlement_40',1006,300,1,1,0,1,1,1),"
        + "('entitlement_4977',1008,500,1,1,0,0,0,0)");
    exec(db, "INSERT INTO direct_purchase_product(oid_product,product_id,product_name,price,"
        + "discount_price,expire_product) VALUES"
        + "(104100211,'#direct#','超导技能仪（3天）',198,198,3),"
        + "(104100212,'#direct#','超导技能仪（7天）',398,398,7),"
        + "(104100213,'#direct#','超导技能仪（14天）',698,698,14),"
        + "(104100401,'#direct#','疾风贵族加速秘药（3天）',450,450,0),"
        + "(104100501,'#direct#','疾风贵族白银座升级券',5800,5800,0),"
        + "(104100502,'#direct#','疾风贵族黄金座升级券',15800,15800,0),"
        + "(104100503,'#direct#','疾风贵族钻石座升级券',25800,25800,0),"
        + "(104100504,'#direct#','疾风贵族大师座升级券',25800,25800,0),"
        + "(121002688,'#direct#','超凡贵族升级券',25800,25800,0),"
        + "(105000023,'CN_Membership30days_01_Bind','疾风贵族（30天）',1500,1500,0),"
        + "(105000024,'CN_Membership180days_01_Bind','疾风贵族（180天）',8000,8000,0),"
        + "(105000025,'CN_Membership365days_01_Bind','疾风贵族（365天）',15000,15000,0)");
    exec(db, "INSERT INTO direct_purchase_relation(parent_oid_product,ordinal,oid_product,"
        + "product_id,product_name,price,discount_price) VALUES"
        + "(104100401,0,104100403,'#direct#','疾风贵族加速秘药（14天）',2100,2100),"
        + "(104100401,1,104100402,'#direct#','疾风贵族加速秘药（7天）',1050,1050)");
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
    // Before 0x4977, Bob has no VIP -> VIP-only period package (0x0353) rejects.
    exec(db, "UPDATE cash_product SET sold_count=0, limit_product_count=10 WHERE product_id='entitlement_40'");
    check(((Number) dispatch(db, bob, P12EconomyService.OP_CASHSHOP_CHECK_BUYABLE, new byte[0])
            .get("Result")).intValue() == 1,
        "non-VIP Bob fails VIP-gated 0x0353 before 0x4977");

    long beforeFirst = System.currentTimeMillis();
    Map<String, Object> first =
        dispatch(db, bob, P12EconomyService.OP_CASHSHOP_VIP_BOOST, new byte[0]);
    check(((Number) first.get("Result")).intValue() == 0, "1st VIP boost succeeds");
    long firstReplyMicros = ((Number) first.get("BoostExpiredTime")).longValue();
    long firstEntExp = queryLong(db,
        "SELECT expires_at FROM p12_cashshop_entitlement"
            + " WHERE character_id=102 AND product_key='entitlement_4977'");
    long firstQuotaExp = queryLong(db,
        "SELECT expires_at FROM p12_cashshop_quota"
            + " WHERE character_id=102 AND quota_key='vip_boost'");
    check(firstEntExp > beforeFirst + MIN_THIRTY_DAYS_DELTA_MS && firstEntExp == firstQuotaExp,
        "1st VIP boost entitlement & quota expires_at are ~30d ahead");
    check(firstReplyMicros == expectedAppleMicros(firstEntExp),
        "1st VIP boost BoostExpiredTime matches Apple::DateTime microseconds");
    String bobVipExp = queryString(db, "SELECT membership_expire FROM account_vip WHERE account_id=2");
    check(bobVipExp != null && !bobVipExp.isBlank(),
        "1st VIP boost syncs account_vip.membership_expire on minimal schema");
    check(((Number) dispatch(db, bob, P12EconomyService.OP_CASHSHOP_CHECK_BUYABLE, new byte[0])
            .get("Result")).intValue() == 0,
        "CashShopCatalogPolicy.hasActiveVip returns true immediately after 0x4977");

    // Repurchase immediately while active -> must stack +30d
    Map<String, Object> second =
        dispatch(db, bob, P12EconomyService.OP_CASHSHOP_VIP_BOOST, new byte[0]);
    check(((Number) second.get("Result")).intValue() == 0, "2nd VIP boost succeeds");
    long secondReplyMicros = ((Number) second.get("BoostExpiredTime")).longValue();
    long secondEntExp = queryLong(db,
        "SELECT expires_at FROM p12_cashshop_entitlement"
            + " WHERE character_id=102 AND product_key='entitlement_4977'");
    long secondQuotaExp = queryLong(db,
        "SELECT expires_at FROM p12_cashshop_quota"
            + " WHERE character_id=102 AND quota_key='vip_boost'");
    long deltaMs = secondEntExp - firstEntExp;
    check(deltaMs >= MIN_THIRTY_DAYS_DELTA_MS && secondEntExp == secondQuotaExp,
        "2nd VIP boost extends expiry by full 30 days (deltaMs=" + deltaMs + ")");
    check(secondReplyMicros == expectedAppleMicros(secondEntExp),
        "2nd VIP boost BoostExpiredTime matches Apple::DateTime microseconds");

    // Add noble_ticket_expire column and buy official 3-day (104100401) + 7-day relation (104100402)
    exec(db, "ALTER TABLE account_vip ADD COLUMN noble_ticket_expire TEXT DEFAULT ''");
    long cashBeforeElixir = queryLong(db, "SELECT cash_point FROM account WHERE id=2");
    Map<String, Object> elixir3d = dispatch(db, bob, P12EconomyService.OP_CASHSHOP_VIP_BOOST,
        new PacketWriter().u32(104100401).toByteArray());
    check(((Number) elixir3d.get("Result")).intValue() == 0, "0x4977 official 3d elixir succeeds");
    check(queryLong(db, "SELECT cash_point FROM account WHERE id=2") == cashBeforeElixir - 450L,
        "0x4977 official 3d elixir deducts 450");
    String nobleExp = queryString(db, "SELECT noble_ticket_expire FROM account_vip WHERE account_id=2");
    check(nobleExp != null && !nobleExp.isBlank(),
        "0x4977 syncs noble_ticket_expire when column exists");

    Map<String, Object> elixir7d = dispatch(db, bob, P12EconomyService.OP_CASHSHOP_VIP_BOOST,
        new PacketWriter().u32(104100402).toByteArray());
    check(((Number) elixir7d.get("Result")).intValue() == 0, "0x4977 official 7d relation elixir succeeds");
    check(queryLong(db, "SELECT cash_point FROM account WHERE id=2") == cashBeforeElixir - 1500L,
        "0x4977 official 7d relation elixir deducts 1050");

    // Expire both VIP columns -> hasActiveVip must fail-closed
    exec(db, "UPDATE account_vip SET membership_expire='2020-01-01 00:00:00',"
        + " noble_ticket_expire='2020-01-01 00:00:00' WHERE account_id=2");
    check(((Number) dispatch(db, bob, P12EconomyService.OP_CASHSHOP_CHECK_BUYABLE, new byte[0])
            .get("Result")).intValue() == 1,
        "CashShopCatalogPolicy.hasActiveVip returns false after expiry (fail-closed)");

    // Unknown oidProduct rejected
    Map<String, Object> badOid = dispatch(db, bob, P12EconomyService.OP_CASHSHOP_VIP_BOOST,
        new PacketWriter().u32(999999).toByteArray());
    check(((Number) badOid.get("Result")).intValue() == 1
            && ((Number) badOid.get("BoostExpiredTime")).longValue() == 0L,
        "0x4977 rejects unknown oidProduct");

    // Insufficient cash rejects without mutating expires_at and returns BoostExpiredTime=0
    long beforePoorEntExp = queryLong(db,
        "SELECT expires_at FROM p12_cashshop_entitlement"
            + " WHERE character_id=102 AND product_key='entitlement_4977'");
    exec(db, "UPDATE account SET cash_point=100 WHERE id=2");
    Map<String, Object> poor =
        dispatch(db, bob, P12EconomyService.OP_CASHSHOP_VIP_BOOST, new byte[0]);
    check(((Number) poor.get("Result")).intValue() == 1, "poor VIP boost rejected");
    check(((Number) poor.get("BoostExpiredTime")).longValue() == 0L,
        "rejected VIP boost returns BoostExpiredTime=0");
    check(queryLong(db, "SELECT expires_at FROM p12_cashshop_entitlement"
            + " WHERE character_id=102 AND product_key='entitlement_4977'") == beforePoorEntExp,
        "rejected VIP boost leaves entitlement expires_at untouched");
  }

  private static void verifyContractExtendAndVipStepUp(Database db) throws Exception {
    Session carol = makeSession(103, 3L, "Carol");
    Session dave = makeSession(104, 4L, "Dave");

    // 1. 0x2263 skill instrument 3d (198) + 7d (398) stacks e2_contracts.expires_at
    long cash0 = queryLong(db, "SELECT cash_point FROM account WHERE id=3");
    dispatch(db, carol, P12EconomyService.OP_CASHSHOP_CONTRACT_EXTEND,
        new PacketWriter().u32(104100211).toByteArray());
    long exp1 = queryLong(db,
        "SELECT expires_at FROM e2_contracts WHERE character_id=103 AND contract_id='contract_skill_instrument'");
    check(exp1 > System.currentTimeMillis() / 1000L + 2L * 86_400L,
        "0x2263 104100211 creates active 3d skill instrument contract");
    check(queryLong(db, "SELECT cash_point FROM account WHERE id=3") == cash0 - 198L,
        "0x2263 104100211 deducts 198 cash");

    dispatch(db, carol, P12EconomyService.OP_CASHSHOP_CONTRACT_EXTEND,
        new PacketWriter().u32(104100212).toByteArray());
    long exp2 = queryLong(db,
        "SELECT expires_at FROM e2_contracts WHERE character_id=103 AND contract_id='contract_skill_instrument'");
    check(exp2 == exp1 + 7L * 86_400L,
        "0x2263 104100212 stacks +7d onto active contract");
    check(queryLong(db, "SELECT cash_point FROM account WHERE id=3") == cash0 - 596L,
        "0x2263 104100212 deducts 398 cash");

    // Unregistered oidProduct rejected with zero deduction
    dispatch(db, carol, P12EconomyService.OP_CASHSHOP_CONTRACT_EXTEND,
        new PacketWriter().u32(999999).toByteArray());
    check(queryLong(db, "SELECT cash_point FROM account WHERE id=3") == cash0 - 596L,
        "0x2263 rejects unregistered oidProduct");

    // 2. 0xA2CB 5-tier VIP step-up: reject skip-tier, accept sequential 1->2->3->4->5->6, reject downgrade
    long cashBeforeStep = queryLong(db, "SELECT cash_point FROM account WHERE id=3");
    dispatch(db, carol, P12EconomyService.OP_CASHSHOP_VIP_STEP_UP,
        new PacketWriter().u32(104100502).toByteArray());
    check(queryLong(db, "SELECT cash_point FROM account WHERE id=3") == cashBeforeStep,
        "0xA2CB rejects skipping from step 1 to step 3");

    int[] stepOids = {104100501, 104100502, 104100503, 104100504, 121002688};
    long[] stepPrices = {5800L, 15800L, 25800L, 25800L, 25800L};
    long expectedCash = cashBeforeStep;
    for (int i = 0; i < stepOids.length; i++) {
      dispatch(db, carol, P12EconomyService.OP_CASHSHOP_VIP_STEP_UP,
          new PacketWriter().u32(stepOids[i]).toByteArray());
      expectedCash -= stepPrices[i];
      check(queryLong(db, "SELECT vip_step FROM account_vip WHERE account_id=3") == i + 2L,
          "0xA2CB upgrades Carol vip_step to " + (i + 2));
      check(queryLong(db, "SELECT cash_point FROM account WHERE id=3") == expectedCash,
          "0xA2CB deducts exact official price " + stepPrices[i]);
    }
    // Step-up does NOT forge membership_expire / noble_ticket_expire -> VIP remains fail-closed
    check(((Number) dispatch(db, carol, P12EconomyService.OP_CASHSHOP_CHECK_BUYABLE, new byte[0])
            .get("Result")).intValue() == 1,
        "0xA2CB keeps VIP fail-closed when membership_expire is unset");

    // Reject downgrade / repeat at step 6
    dispatch(db, carol, P12EconomyService.OP_CASHSHOP_VIP_STEP_UP,
        new PacketWriter().u32(104100501).toByteArray());
    check(queryLong(db, "SELECT vip_step FROM account_vip WHERE account_id=3") == 6L
            && queryLong(db, "SELECT cash_point FROM account WHERE id=3") == expectedCash,
        "0xA2CB rejects downgrade/repeat at step 6");

    // Reject insufficient balance for Dave (cash=1000 < 5800)
    dispatch(db, dave, P12EconomyService.OP_CASHSHOP_VIP_STEP_UP,
        new PacketWriter().u32(104100501).toByteArray());
    check(queryLong(db, "SELECT cash_point FROM account WHERE id=4") == 1000L
            && queryLong(db, "SELECT COUNT(*) FROM account_vip WHERE account_id=4") == 0L,
        "0xA2CB rejects insufficient balance without mutating account_vip");

    // 3. 0x2263 noble membership (105000023, 30d, 1500) extends e2_contracts & syncs account_vip.membership_expire
    dispatch(db, carol, P12EconomyService.OP_CASHSHOP_CONTRACT_EXTEND,
        new PacketWriter().u32(105000023).toByteArray());
    check(queryLong(db, "SELECT cash_point FROM account WHERE id=3") == expectedCash - 1500L,
        "0x2263 105000023 deducts 1500 cash");
    String carolMemExp = queryString(db, "SELECT membership_expire FROM account_vip WHERE account_id=3");
    check(carolMemExp != null && !carolMemExp.isBlank(),
        "0x2263 noble membership syncs account_vip.membership_expire");
    check(((Number) dispatch(db, carol, P12EconomyService.OP_CASHSHOP_CHECK_BUYABLE, new byte[0])
            .get("Result")).intValue() == 0,
        "0x2263 noble membership activates CashShopCatalogPolicy.hasActiveVip");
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
      verifyContractExtendAndVipStepUp(db);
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
