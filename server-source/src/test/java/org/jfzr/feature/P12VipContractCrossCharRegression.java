// 【模块职责】回归验证账号级 VIP 加速（0x4977）与贵族契约（0x2263）跨角色续费按 account_vip 顺延及普通契约角色隔离。
// 【上游入口与下游输出】在隔离临时 SQLite 上分发 P12 商城协议，核对 account_vip、e2_contracts、p12_cashshop_entitlement 与回包字段。
// 【线程模型与不变量】单测独占临时库，验证跨角色顺延误差 <= 2s、历史/非法到期兜底 now 起算、普通契约不串号、缺列对称回退。
// 【安全修改指南】以 java -ea org.jfzr.feature.P12VipContractCrossCharRegression 运行，不触碰正式存档或 ContractStore。

package org.jfzr.feature;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.session.Session;

public final class P12VipContractCrossCharRegression {
  private static final long DAY_MS = 86_400_000L;
  private static final long TOLERANCE_MS = 2_000L;
  private static final DateTimeFormatter VIP_FMT =
      DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
  private static int assertions;

  private P12VipContractCrossCharRegression() {}

  private static void check(boolean cond, String label) {
    assertions++;
    if (!cond) {
      throw new AssertionError("P12VipContractCrossCharRegression failed: " + label);
    }
  }

  private static Session makeSession(int charId, long accountId, String accountLogin) {
    Session s = new Session("vip-cross-char-" + charId, null, null);
    s.characterId(charId);
    s.accountId(accountId);
    s.playerSerial(charId * 10);
    s.account(accountLogin);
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

  private static long parseVipExpireMs(String raw) {
    check(raw != null && !raw.isBlank(), "account_vip expire text is non-blank");
    return LocalDateTime.parse(raw, VIP_FMT).atZone(DailyGrants.ZONE).toInstant().toEpochMilli();
  }

  private static long expectedAppleMicros(long epochMillis) {
    return ChronoUnit.MICROS.between(
        FeatureConfig.MEMBERSHIP_EPOCH,
        Instant.ofEpochMilli(epochMillis).atZone(DailyGrants.ZONE).toLocalDateTime());
  }

  private static Map<String, Object> dispatch(Database db, Session actor, int opcode, long oid) {
    byte[] body = new PacketWriter().u32(oid).toByteArray();
    List<Packet> sink = new ArrayList<>();
    P12WaveRouter.dispatch(db, actor, new Packet(opcode, body), sink::add);
    check(!sink.isEmpty(), "expected reply for opcode 0x" + Integer.toHexString(opcode));
    return P12BinaryWireCodec.decodeReply(P12BinaryWireCodec.route(opcode), sink.get(0).body());
  }

  private static Map<String, Object> dispatchContractExtend(Database db, Session actor, long oid) {
    P12WaveStateDao dao = new P12WaveStateDao(db);
    Map<String, Object> overrides = new LinkedHashMap<>();
    byte[] body = new PacketWriter().u32(oid).toByteArray();
    P12EconomyService.handleWave2(
        dao, actor.characterId(), actor, "CashShopSystem",
        new Packet(P12EconomyService.OP_CASHSHOP_CONTRACT_EXTEND, body), overrides);
    return overrides;
  }

  private static void seedSchema(Database db, boolean includeNobleTicketCol) throws Exception {
    exec(db, "CREATE TABLE account(id INTEGER PRIMARY KEY, login TEXT UNIQUE,"
        + " cash_point INTEGER NOT NULL DEFAULT 0, banned INTEGER NOT NULL DEFAULT 0)");
    String vipCols = includeNobleTicketCol
        ? "vip_step INTEGER NOT NULL DEFAULT 0, membership_expire TEXT DEFAULT '',"
            + " noble_ticket_expire TEXT DEFAULT ''"
        : "vip_step INTEGER NOT NULL DEFAULT 0, membership_expire TEXT DEFAULT ''";
    exec(db, "CREATE TABLE account_vip(account_id INTEGER PRIMARY KEY, " + vipCols + ")");
    exec(db, "CREATE TABLE game_character(id INTEGER PRIMARY KEY, account_id INTEGER,"
        + " name TEXT, class_id INTEGER NOT NULL DEFAULT 1, gold INTEGER NOT NULL DEFAULT 0,"
        + " dia INTEGER NOT NULL DEFAULT 0, delete_at TEXT, updated_at TEXT)");
    exec(db, "CREATE TABLE cash_purchase_log(id INTEGER PRIMARY KEY AUTOINCREMENT,"
        + " account_id INTEGER, character_id INTEGER, product_id TEXT,"
        + " price_point INTEGER, cash_point_after INTEGER, result TEXT)");
    exec(db, "CREATE TABLE direct_purchase_product(oid_product INTEGER PRIMARY KEY,"
        + " product_id TEXT NOT NULL, product_name TEXT NOT NULL, item_count INTEGER NOT NULL DEFAULT 1,"
        + " price INTEGER NOT NULL, discount_price INTEGER NOT NULL DEFAULT 0,"
        + " category INTEGER NOT NULL DEFAULT 0, expire_product INTEGER NOT NULL DEFAULT 0,"
        + " usable_class INTEGER NOT NULL DEFAULT 0, is_cash_usable INTEGER NOT NULL DEFAULT 1,"
        + " is_gold_usable INTEGER NOT NULL DEFAULT 0, is_buyable_vip INTEGER NOT NULL DEFAULT 0,"
        + " account_max_quantity INTEGER NOT NULL DEFAULT 0, purchase_interval INTEGER NOT NULL DEFAULT 0,"
        + " limit_week TEXT NOT NULL DEFAULT '', limit_time TEXT NOT NULL DEFAULT '',"
        + " sale_period_start TEXT NOT NULL DEFAULT '', sale_period_end TEXT NOT NULL DEFAULT '',"
        + " limit_product_count INTEGER NOT NULL DEFAULT 0, sold_count INTEGER NOT NULL DEFAULT 0,"
        + " enabled INTEGER NOT NULL DEFAULT 1)");
    exec(db, "CREATE TABLE direct_purchase_relation(parent_oid_product INTEGER NOT NULL,"
        + " ordinal INTEGER NOT NULL, oid_product INTEGER NOT NULL, product_id TEXT NOT NULL,"
        + " product_name TEXT NOT NULL, expire_product INTEGER NOT NULL DEFAULT 0,"
        + " item_count INTEGER NOT NULL DEFAULT 1, price INTEGER NOT NULL,"
        + " discount_price INTEGER NOT NULL DEFAULT 0, discount_rate INTEGER NOT NULL DEFAULT 0,"
        + " PRIMARY KEY(parent_oid_product, ordinal))");
    exec(db, "INSERT INTO account VALUES(1,'Acc1',100000,0),(2,'Acc2',100000,0),"
        + "(3,'Acc3',100000,0),(4,'Acc4',100000,0)");
    exec(db, "INSERT INTO game_character VALUES"
        + "(101,1,'Char1A',1,10000,0,NULL,'now'),(102,1,'Char1B',1,10000,0,NULL,'now'),"
        + "(201,2,'Char2A',1,10000,0,NULL,'now'),(202,2,'Char2B',1,10000,0,NULL,'now'),"
        + "(301,3,'Char3A',1,10000,0,NULL,'now'),(302,3,'Char3B',1,10000,0,NULL,'now'),"
        + "(401,4,'Char4A',1,10000,0,NULL,'now'),(402,4,'Char4B',1,10000,0,NULL,'now')");
    exec(db, "INSERT INTO direct_purchase_product(oid_product,product_id,product_name,price,"
        + "discount_price,expire_product) VALUES"
        + "(104100211,'#direct#','超导技能仪（3天）',198,198,3),"
        + "(104100401,'#direct#','疾风贵族加速秘药（3天）',450,450,0),"
        + "(105000023,'CN_Membership30days_01_Bind','疾风贵族（30天）',1500,1500,0)");
    exec(db, "INSERT INTO direct_purchase_relation(parent_oid_product,ordinal,oid_product,"
        + "product_id,product_name,price,discount_price) VALUES"
        + "(104100401,0,104100403,'#direct#','疾风贵族加速秘药（14天）',2100,2100),"
        + "(104100401,1,104100402,'#direct#','疾风贵族加速秘药（7天）',1050,1050)");
  }

  private static void verifyVipBoostCrossCharStacking(Database db) throws Exception {
    Session char1A = makeSession(101, 1L, "Acc1");
    Session char1B = makeSession(102, 1L, "Acc1");
    long startMs = System.currentTimeMillis();

    Map<String, Object> buy14d = dispatch(db, char1A, P12EconomyService.OP_CASHSHOP_VIP_BOOST, 104100403L);
    check(((Number) buy14d.get("Result")).intValue() == 0, "Char1A 14d VIP boost succeeds");
    long exp14dMs = parseVipExpireMs(
        queryString(db, "SELECT noble_ticket_expire FROM account_vip WHERE account_id=1"));
    check(Math.abs(exp14dMs - (startMs + 14L * DAY_MS)) <= TOLERANCE_MS,
        "Char1A 14d noble_ticket_expire matches now + 14d within 2s");

    Map<String, Object> buy7d = dispatch(db, char1B, P12EconomyService.OP_CASHSHOP_VIP_BOOST, 104100402L);
    check(((Number) buy7d.get("Result")).intValue() == 0, "Char1B 7d VIP boost succeeds");
    long exp21dMs = parseVipExpireMs(
        queryString(db, "SELECT noble_ticket_expire FROM account_vip WHERE account_id=1"));
    check(Math.abs(exp21dMs - (startMs + 21L * DAY_MS)) <= TOLERANCE_MS,
        "Char1B 7d noble_ticket_expire extends accurately to now + 21d within 2s");
    long char1BEntExp = queryLong(db,
        "SELECT expires_at FROM p12_cashshop_entitlement WHERE character_id=102 AND product_key='entitlement_4977'");
    check(Math.abs(char1BEntExp - exp21dMs) <= TOLERANCE_MS,
        "Char1B entitlement expires_at aligns with account_vip.noble_ticket_expire");
    long replyMicros = ((Number) buy7d.get("BoostExpiredTime")).longValue();
    check(replyMicros == expectedAppleMicros(char1BEntExp),
        "Char1B reply BoostExpiredTime matches persisted stacked expiry");
    check(Math.abs(replyMicros - expectedAppleMicros(exp21dMs)) <= TOLERANCE_MS * 1_000L,
        "Char1B reply BoostExpiredTime aligns with account_vip.noble_ticket_expire within 2s");
  }

  private static void verifyNobleContractCrossCharStacking(Database db) throws Exception {
    Session char2A = makeSession(201, 2L, "Acc2");
    Session char2B = makeSession(202, 2L, "Acc2");
    long startMs = System.currentTimeMillis();

    Map<String, Object> buyA = dispatchContractExtend(db, char2A, 105000023L);
    check(((Number) buyA.get("Result")).intValue() == 0, "Char2A 30d noble contract succeeds");
    long exp30dMs = parseVipExpireMs(
        queryString(db, "SELECT membership_expire FROM account_vip WHERE account_id=2"));
    check(Math.abs(exp30dMs - (startMs + 30L * DAY_MS)) <= TOLERANCE_MS,
        "Char2A 30d membership_expire matches now + 30d within 2s");

    Map<String, Object> buyB = dispatchContractExtend(db, char2B, 105000023L);
    check(((Number) buyB.get("Result")).intValue() == 0, "Char2B 30d noble contract succeeds");
    long exp60dMs = parseVipExpireMs(
        queryString(db, "SELECT membership_expire FROM account_vip WHERE account_id=2"));
    check(Math.abs(exp60dMs - (startMs + 60L * DAY_MS)) <= TOLERANCE_MS,
        "Char2B 30d membership_expire extends accurately to now + 60d within 2s");

    Map<String, Object> buyA2 = dispatchContractExtend(db, char2A, 105000023L);
    check(((Number) buyA2.get("Result")).intValue() == 0, "Char2A second 30d noble contract succeeds");
    long exp90dMs = parseVipExpireMs(
        queryString(db, "SELECT membership_expire FROM account_vip WHERE account_id=2"));
    check(Math.abs(exp90dMs - (startMs + 90L * DAY_MS)) <= TOLERANCE_MS,
        "Char2A repeat renewal extends membership_expire accurately to now + 90d within 2s");
  }

  private static void verifyExpiredAndMalformedVipBaseline(Database db) throws Exception {
    Session char3B = makeSession(302, 3L, "Acc3");
    String pastTime = Instant.ofEpochMilli(System.currentTimeMillis() - 10L * DAY_MS)
        .atZone(DailyGrants.ZONE).toLocalDateTime().format(VIP_FMT);
    exec(db, "INSERT INTO account_vip(account_id,vip_step,membership_expire,noble_ticket_expire)"
        + " VALUES(3,1,'','" + pastTime + "')");

    long beforeMs = System.currentTimeMillis();
    Map<String, Object> buy7d = dispatch(db, char3B, P12EconomyService.OP_CASHSHOP_VIP_BOOST, 104100402L);
    check(((Number) buy7d.get("Result")).intValue() == 0, "Char3B 7d boost after expired VIP succeeds");
    long exp7dMs = parseVipExpireMs(
        queryString(db, "SELECT noble_ticket_expire FROM account_vip WHERE account_id=3"));
    check(Math.abs(exp7dMs - (beforeMs + 7L * DAY_MS)) <= TOLERANCE_MS,
        "Expired account_vip baseline resets to now + 7d instead of past timestamp");

    exec(db, "UPDATE account_vip SET noble_ticket_expire='not-a-valid-date' WHERE account_id=3");
    exec(db, "DELETE FROM p12_cashshop_entitlement WHERE character_id=301");
    Session char3A = makeSession(301, 3L, "Acc3");
    long beforeMalformedMs = System.currentTimeMillis();
    Map<String, Object> buyAfterBad = dispatch(db, char3A, P12EconomyService.OP_CASHSHOP_VIP_BOOST, 104100402L);
    check(((Number) buyAfterBad.get("Result")).intValue() == 0, "Malformed account_vip date falls back safely");
    long expAfterBadMs = parseVipExpireMs(
        queryString(db, "SELECT noble_ticket_expire FROM account_vip WHERE account_id=3"));
    check(Math.abs(expAfterBadMs - (beforeMalformedMs + 7L * DAY_MS)) <= TOLERANCE_MS,
        "Malformed account_vip date resets cleanly to now + 7d");
  }

  private static void verifyNormalContractCharacterIsolation(Database db) throws Exception {
    Session char4A = makeSession(401, 4L, "Acc4");
    Session char4B = makeSession(402, 4L, "Acc4");
    long startMs = System.currentTimeMillis();

    Map<String, Object> buyA = dispatchContractExtend(db, char4A, 104100211L);
    check(((Number) buyA.get("Result")).intValue() == 0, "Char4A 3d skill instrument contract succeeds");
    Map<String, Object> buyB = dispatchContractExtend(db, char4B, 104100211L);
    check(((Number) buyB.get("Result")).intValue() == 0, "Char4B 3d skill instrument contract succeeds");

    long entA = queryLong(db,
        "SELECT expires_at FROM p12_cashshop_entitlement WHERE character_id=401 AND product_key='contract_skill_instrument'");
    long entB = queryLong(db,
        "SELECT expires_at FROM p12_cashshop_entitlement WHERE character_id=402 AND product_key='contract_skill_instrument'");
    check(Math.abs(entA - (startMs + 3L * DAY_MS)) <= TOLERANCE_MS,
        "Char4A normal contract expires at now + 3d");
    check(Math.abs(entB - (startMs + 3L * DAY_MS)) <= TOLERANCE_MS,
        "Char4B normal contract stays isolated at now + 3d (not stacked to 6d)");
    check(queryLong(db, "SELECT COUNT(*) FROM account_vip WHERE account_id=4") == 0L,
        "Normal character contract does not write account_vip");
  }

  private static void verifyCompactSchemaFallback(Path dir) throws Exception {
    Path dbPath = dir.resolve("compact_vip_fallback.db");
    Database db = new Database(dbPath.toString(), SoloBalance.from(new Properties()));
    try {
      seedSchema(db, false);
      Session char1A = makeSession(101, 1L, "Acc1");
      Session char1B = makeSession(102, 1L, "Acc1");
      long startMs = System.currentTimeMillis();

      Map<String, Object> buy14d = dispatch(db, char1A, P12EconomyService.OP_CASHSHOP_VIP_BOOST, 104100403L);
      check(((Number) buy14d.get("Result")).intValue() == 0, "Compact schema Char1A 14d boost succeeds");
      Map<String, Object> buy7d = dispatch(db, char1B, P12EconomyService.OP_CASHSHOP_VIP_BOOST, 104100402L);
      check(((Number) buy7d.get("Result")).intValue() == 0, "Compact schema Char1B 7d boost succeeds");
      long exp21dMs = parseVipExpireMs(
          queryString(db, "SELECT membership_expire FROM account_vip WHERE account_id=1"));
      check(Math.abs(exp21dMs - (startMs + 21L * DAY_MS)) <= TOLERANCE_MS,
          "Compact schema without noble_ticket_expire symmetrically stacks membership_expire to 21d");
    } finally {
      cleanupDb(db, dbPath);
    }
  }

  private static void cleanupDb(Database db, Path dbPath) throws Exception {
    P12WaveRouter.shutdownBatchEngine(db);
    P12EconomyService.clearArbitrageCache(db);
    db.close();
    Files.deleteIfExists(dbPath);
    Files.deleteIfExists(Path.of(dbPath + "-wal"));
    Files.deleteIfExists(Path.of(dbPath + "-shm"));
  }

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("p12-vip-cross-char-");
    Path dbPath = dir.resolve("vip_cross_char.db");
    Database db = new Database(dbPath.toString(), SoloBalance.from(new Properties()));
    try {
      seedSchema(db, true);
      verifyVipBoostCrossCharStacking(db);
      verifyNobleContractCrossCharStacking(db);
      verifyExpiredAndMalformedVipBaseline(db);
      verifyNormalContractCharacterIsolation(db);
    } finally {
      cleanupDb(db, dbPath);
    }
    verifyCompactSchemaFallback(dir);
    Files.deleteIfExists(dir);
    System.out.println("P12VipContractCrossCharRegression PASSED (" + assertions + " assertions)");
  }
}
