// 【模块职责】验证 0x4977 贵族加速在官方直购目录、关系子商品、旧版配置与异常输入下的时长校准与防套利不变量。
// 【上游入口与下游输出】在隔离临时 SQLite 上分发 P12WaveRouter 0x4977 请求，核对点券扣款、权益/配额到期时间、account_vip 同步与双录流水。
// 【线程模型与不变量】单测独占临时库；直购 0/空包体仅发 3 天、104100401/402/403 精准发 3/7/14 天、旧版 cash_product 维持 30 天、非法输入零扣款。
// 【安全修改指南】以 java -ea LoopG11VipBoostArbitrageRegression 运行，不触碰正式存档或修改官方定价。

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
import org.jfzr.data.DirectPurchaseMigration;
import org.jfzr.feature.FeatureConfig;
import org.jfzr.feature.P12EconomyService;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.session.Session;

public final class LoopG11VipBoostArbitrageRegression {
  private static final long DAY_MS = 86_400_000L;
  private static final long TOLERANCE_MS = 10_000L;
  private static final ZoneId SERVER_ZONE = ZoneId.of("Asia/Shanghai");
  private static int assertions;

  private LoopG11VipBoostArbitrageRegression() {}

  private static void check(boolean cond, String label) {
    assertions++;
    if (!cond) {
      throw new AssertionError("LoopG11VipBoostArbitrageRegression failed: " + label);
    }
  }

  private static Session makeSession(int charId, long accountId, String name) {
    Session s = new Session("g11-vip-boost-" + charId, null, null);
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

  private static long expectedAppleMicros(long epochMillis) {
    return ChronoUnit.MICROS.between(
        FeatureConfig.MEMBERSHIP_EPOCH,
        Instant.ofEpochMilli(epochMillis).atZone(SERVER_ZONE).toLocalDateTime());
  }

  private static Map<String, Object> dispatchVipBoost(Database db, Session actor, byte[] body) {
    List<Packet> sink = new ArrayList<>();
    P12WaveRouter.dispatch(
        db, actor, new Packet(P12EconomyService.OP_CASHSHOP_VIP_BOOST, body), sink::add);
    check(!sink.isEmpty(), "expected reply packet for 0x4977");
    return P12BinaryWireCodec.decodeReply(
        P12BinaryWireCodec.route(P12EconomyService.OP_CASHSHOP_VIP_BOOST), sink.get(0).body());
  }

  private static void seedBaseSchema(Database db) throws Exception {
    exec(db, "CREATE TABLE account(id INTEGER PRIMARY KEY, login TEXT UNIQUE,"
        + " cash_point INTEGER NOT NULL DEFAULT 0, banned INTEGER NOT NULL DEFAULT 0)");
    exec(db, "CREATE TABLE account_vip(account_id INTEGER PRIMARY KEY,"
        + " vip_step INTEGER NOT NULL DEFAULT 0, membership_expire TEXT DEFAULT '',"
        + " noble_ticket_expire TEXT DEFAULT '')");
    exec(db, "CREATE TABLE game_character(id INTEGER PRIMARY KEY, account_id INTEGER,"
        + " name TEXT, class_id INTEGER NOT NULL DEFAULT 1, gold INTEGER NOT NULL DEFAULT 0,"
        + " dia INTEGER NOT NULL DEFAULT 0, delete_at TEXT, updated_at TEXT)");
    exec(db, "CREATE TABLE cash_purchase_log(id INTEGER PRIMARY KEY AUTOINCREMENT,"
        + " account_id INTEGER, character_id INTEGER, product_id TEXT,"
        + " price_point INTEGER, cash_point_after INTEGER, result TEXT)");
    exec(db, "INSERT INTO account VALUES"
        + "(1,'Alice',10000,0),(2,'Bob',10000,0),(3,'Carol',10000,0),(4,'Dave',100,0)");
    exec(db, "INSERT INTO game_character VALUES"
        + "(101,1,'Alice',1,0,0,NULL,'now'),"
        + "(102,2,'Bob',1,0,0,NULL,'now'),"
        + "(103,3,'Carol',1,0,0,NULL,'now'),"
        + "(104,4,'Dave',1,0,0,NULL,'now')");
  }

  private static void verifyZeroAndEmptyBodyNoArbitrage(Database db) throws Exception {
    Session alice = makeSession(101, 1L, "Alice");
    long beforeFirst = System.currentTimeMillis();
    Map<String, Object> first =
        dispatchVipBoost(db, alice, new PacketWriter().u32(0).toByteArray());
    check(((Number) first.get("Result")).intValue() == 0, "oid=0 purchase succeeds");
    check(queryLong(db, "SELECT cash_point FROM account WHERE id=1") == 9550L,
        "oid=0 deducts 450 cash points");
    long firstExp = queryLong(db,
        "SELECT expires_at FROM p12_cashshop_entitlement"
            + " WHERE character_id=101 AND product_key='entitlement_4977'");
    long firstQuotaExp = queryLong(db,
        "SELECT expires_at FROM p12_cashshop_quota"
            + " WHERE character_id=101 AND quota_key='vip_boost'");
    long firstDelta = firstExp - beforeFirst;
    check(firstDelta >= 3L * DAY_MS - TOLERANCE_MS && firstDelta <= 3L * DAY_MS + TOLERANCE_MS,
        "oid=0 grants exactly 3 days, not 30 days (deltaMs=" + firstDelta + ")");
    check(firstExp == firstQuotaExp, "entitlement and quota expires_at match for oid=0");
    check(((Number) first.get("BoostExpiredTime")).longValue() == expectedAppleMicros(firstExp),
        "BoostExpiredTime matches Apple::DateTime micros for oid=0");
    check(!queryString(db, "SELECT noble_ticket_expire FROM account_vip WHERE account_id=1").isBlank(),
        "oid=0 syncs account_vip.noble_ticket_expire");

    Map<String, Object> second = dispatchVipBoost(db, alice, new byte[0]);
    check(((Number) second.get("Result")).intValue() == 0, "empty-body repeat succeeds");
    check(queryLong(db, "SELECT cash_point FROM account WHERE id=1") == 9100L,
        "empty-body repeat deducts another 450 (900 total)");
    long secondExp = queryLong(db,
        "SELECT expires_at FROM p12_cashshop_entitlement"
            + " WHERE character_id=101 AND product_key='entitlement_4977'");
    long stackDelta = secondExp - firstExp;
    check(stackDelta == 3L * DAY_MS,
        "empty-body repeat stacks exactly +3 days onto existing expiry (stackDelta=" + stackDelta + ")");
    long totalDelta = secondExp - beforeFirst;
    check(totalDelta >= 6L * DAY_MS - TOLERANCE_MS && totalDelta <= 6L * DAY_MS + TOLERANCE_MS,
        "900 cash points yields 6 days total, not 60 days (totalDelta=" + totalDelta + ")");
  }

  private static void verifyExplicitTiersAndRelations(Database db) throws Exception {
    Session bob = makeSession(102, 2L, "Bob");
    long before = System.currentTimeMillis();
    Map<String, Object> buy3d =
        dispatchVipBoost(db, bob, new PacketWriter().u32(104100401).toByteArray());
    check(((Number) buy3d.get("Result")).intValue() == 0, "104100401 (3d) succeeds");
    check(queryLong(db, "SELECT cash_point FROM account WHERE id=2") == 9550L,
        "104100401 deducts 450");
    long exp3d = queryLong(db,
        "SELECT expires_at FROM p12_cashshop_entitlement"
            + " WHERE character_id=102 AND product_key='entitlement_4977'");
    long delta3d = exp3d - before;
    check(delta3d >= 3L * DAY_MS - TOLERANCE_MS && delta3d <= 3L * DAY_MS + TOLERANCE_MS,
        "104100401 grants 3 days");

    Map<String, Object> buy7d =
        dispatchVipBoost(db, bob, new PacketWriter().u32(104100402).toByteArray());
    check(((Number) buy7d.get("Result")).intValue() == 0, "104100402 (7d relation) succeeds");
    check(queryLong(db, "SELECT cash_point FROM account WHERE id=2") == 8500L,
        "104100402 deducts 1050");
    long exp7d = queryLong(db,
        "SELECT expires_at FROM p12_cashshop_entitlement"
            + " WHERE character_id=102 AND product_key='entitlement_4977'");
    check(exp7d - exp3d == 7L * DAY_MS,
        "104100402 extends by full 7 days without degrading to 3 days (delta=" + (exp7d - exp3d) + ")");

    Map<String, Object> buy14d =
        dispatchVipBoost(db, bob, new PacketWriter().u32(104100403).toByteArray());
    check(((Number) buy14d.get("Result")).intValue() == 0, "104100403 (14d relation) succeeds");
    check(queryLong(db, "SELECT cash_point FROM account WHERE id=2") == 6400L,
        "104100403 deducts 2100");
    long exp14d = queryLong(db,
        "SELECT expires_at FROM p12_cashshop_entitlement"
            + " WHERE character_id=102 AND product_key='entitlement_4977'");
    check(exp14d - exp7d == 14L * DAY_MS,
        "104100403 extends by full 14 days without degrading to 3 days (delta=" + (exp14d - exp7d) + ")");
  }

  private static void verifyFailClosedRejections(Database db) throws Exception {
    Session bob = makeSession(102, 2L, "Bob");
    long bobCashBefore = queryLong(db, "SELECT cash_point FROM account WHERE id=2");
    long bobExpBefore = queryLong(db,
        "SELECT expires_at FROM p12_cashshop_entitlement"
            + " WHERE character_id=102 AND product_key='entitlement_4977'");
    Map<String, Object> unknown =
        dispatchVipBoost(db, bob, new PacketWriter().u32(999999).toByteArray());
    check(((Number) unknown.get("Result")).intValue() == 1
            && ((Number) unknown.get("BoostExpiredTime")).longValue() == 0L,
        "unknown positive oidProduct fails closed");
    check(queryLong(db, "SELECT cash_point FROM account WHERE id=2") == bobCashBefore,
        "unknown oidProduct deducts zero cash");
    check(queryLong(db,
        "SELECT expires_at FROM p12_cashshop_entitlement"
            + " WHERE character_id=102 AND product_key='entitlement_4977'") == bobExpBefore,
        "unknown oidProduct leaves expiry untouched");

    Session dave = makeSession(104, 4L, "Dave");
    long journalBefore = queryLong(db, "SELECT count(*) FROM economy_cash_double_entry_journal");
    Map<String, Object> poor = dispatchVipBoost(db, dave, new byte[0]);
    check(((Number) poor.get("Result")).intValue() == 1
            && ((Number) poor.get("BoostExpiredTime")).longValue() == 0L,
        "insufficient cash fails closed");
    check(queryLong(db, "SELECT cash_point FROM account WHERE id=4") == 100L,
        "insufficient cash deducts zero");
    check(queryLong(db,
        "SELECT expires_at FROM p12_cashshop_entitlement"
            + " WHERE character_id=104 AND product_key='entitlement_4977'") == 0L,
        "insufficient cash writes no entitlement expiry");
    check(queryLong(db, "SELECT count(*) FROM economy_cash_double_entry_journal") == journalBefore,
        "insufficient cash writes zero journal rows");
  }

  private static void verifyLegacyCashProductCompat(Path dir) throws Exception {
    Path legacyPath = dir.resolve("legacy-vip-boost.db");
    Database db = new Database(legacyPath.toString());
    try {
      seedBaseSchema(db);
      exec(db, "CREATE TABLE cash_product(product_id TEXT PRIMARY KEY, oid_product INTEGER,"
          + " category TEXT DEFAULT '', price_point INTEGER, discount_price INTEGER DEFAULT 0,"
          + " on_shelf INTEGER, is_cash_usable INTEGER, is_gold_usable INTEGER DEFAULT 0,"
          + " usable_class INTEGER DEFAULT 0, is_buyable_vip INTEGER DEFAULT 0,"
          + " sale_period_start TEXT DEFAULT '', sale_period_end TEXT DEFAULT '',"
          + " limit_week TEXT DEFAULT '', limit_time TEXT DEFAULT '',"
          + " purchase_limit INTEGER DEFAULT 0, account_max_quantity INTEGER DEFAULT 0,"
          + " sold_count INTEGER DEFAULT 0, limit_product_count INTEGER DEFAULT 0)");
      exec(db, "INSERT INTO cash_product(product_id,oid_product,price_point,on_shelf,"
          + "is_cash_usable) VALUES('entitlement_4977',1008,500,1,1)");
      Session carol = makeSession(103, 3L, "Carol");
      long before = System.currentTimeMillis();
      Map<String, Object> reply = dispatchVipBoost(db, carol, new byte[0]);
      check(((Number) reply.get("Result")).intValue() == 0, "legacy entitlement_4977 succeeds");
      check(queryLong(db, "SELECT cash_point FROM account WHERE id=3") == 9500L,
          "legacy entitlement_4977 deducts 500");
      long exp = queryLong(db,
          "SELECT expires_at FROM p12_cashshop_entitlement"
              + " WHERE character_id=103 AND product_key='entitlement_4977'");
      long delta = exp - before;
      check(delta >= 30L * DAY_MS - TOLERANCE_MS && delta <= 30L * DAY_MS + TOLERANCE_MS,
          "legacy entitlement_4977 preserves 30-day duration (deltaMs=" + delta + ")");
    } finally {
      P12WaveRouter.shutdownBatchEngine(db);
      P12EconomyService.clearArbitrageCache(db);
      db.close();
    }
  }

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("g11-vip-boost-arbitrage-");
    Path officialPath = dir.resolve("official-vip-boost.db");
    Database db = new Database(officialPath.toString());
    try {
      seedBaseSchema(db);
      DirectPurchaseMigration.apply(db);
      verifyZeroAndEmptyBodyNoArbitrage(db);
      verifyExplicitTiersAndRelations(db);
      verifyFailClosedRejections(db);
    } finally {
      P12WaveRouter.shutdownBatchEngine(db);
      P12EconomyService.clearArbitrageCache(db);
      db.close();
    }
    verifyLegacyCashProductCompat(dir);
    System.out.println("LoopG11VipBoostArbitrageRegression PASSED (" + assertions + " assertions)");
  }
}
