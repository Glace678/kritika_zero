// 【模块职责】验证魂槽持久化配额、0x0353 目录守卫预检一致性与 0x4977 VIP 加速顺延闭环。
// 【上游入口与下游输出】在隔离临时 SQLite 上分发 P12 商城协议并核对配额表、权益表、库存与回包字段。
// 【线程模型与不变量】单测独占临时库，验证达上限拒买、跨重启持久化、预检实买同判与有效期顺延 30 天。
// 【安全修改指南】以 java -ea LoopG11CashShopClosureRegression 运行，不触碰正式存档或修改价格。

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.data.DirectPurchaseMigration;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.P12EconomyService;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleProtocolDefaults;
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

  private static void verifyDirectCatalogClosure(Path dir) throws Exception {
    Path dbPath = dir.resolve("direct_catalog.db");
    Database db = new Database(dbPath.toString());
    try {
      exec(db, "CREATE TABLE account(id INTEGER PRIMARY KEY, login TEXT UNIQUE,"
          + " cash_point INTEGER NOT NULL DEFAULT 0, banned INTEGER NOT NULL DEFAULT 0)");
      exec(db, "CREATE TABLE account_vip(account_id INTEGER PRIMARY KEY,"
          + " vip_step INTEGER NOT NULL DEFAULT 0, membership_expire TEXT DEFAULT '')");
      exec(db, "CREATE TABLE game_character(id INTEGER PRIMARY KEY, account_id INTEGER,"
          + " name TEXT, class_id INTEGER NOT NULL DEFAULT 1, gold INTEGER NOT NULL DEFAULT 0,"
          + " dia INTEGER NOT NULL DEFAULT 0, soul_capacity INTEGER NOT NULL DEFAULT 16,"
          + " delete_at TEXT, updated_at TEXT)");
      exec(db, "CREATE TABLE cash_purchase_log(id INTEGER PRIMARY KEY AUTOINCREMENT,"
          + " account_id INTEGER, character_id INTEGER, product_id TEXT,"
          + " price_point INTEGER, cash_point_after INTEGER, result TEXT)");
      exec(db, "INSERT INTO account VALUES(1,'DirectAlice',100000,0)");
      exec(db, "INSERT INTO game_character VALUES(201,1,'DirectAlice',1,10000,500,16,NULL,'now')");
      seedOfficialDirectCatalog(db);

      Session alice = makeSession(201, 1L, "DirectAlice");
      P12WaveStateDao dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));

      // 0x05D2 灵魂保管箱第 1 行 (600) 与第 2 行 (700)
      Map<String, Object> soul1 = dispatch(db, alice, P12EconomyService.OP_CASHSHOP_EXPAND_SOUL, new byte[0]);
      check(((Number) soul1.get("Result")).intValue() == 0, "direct 0x05D2 #1 succeeds");
      check(((Number) soul1.get("SoulCapacity")).longValue() == 24L, "direct 0x05D2 #1 SoulCapacity=24");
      check(((Number) soul1.get("BlockExpiration")).longValue() > 0L, "direct 0x05D2 #1 BlockExpiration non-zero");
      check(queryLong(db, "SELECT cash_point FROM account WHERE id=1") == 99400L, "direct 0x05D2 #1 debits 600");

      Map<String, Object> soul2 = dispatch(db, alice, P12EconomyService.OP_CASHSHOP_EXPAND_SOUL, new byte[0]);
      check(((Number) soul2.get("Result")).intValue() == 0, "direct 0x05D2 #2 succeeds");
      check(((Number) soul2.get("SoulCapacity")).longValue() == 32L, "direct 0x05D2 #2 SoulCapacity=32");
      long exp2 = ((Number) soul2.get("BlockExpiration")).longValue();
      check(exp2 > 0L, "direct 0x05D2 #2 BlockExpiration non-zero");
      check(queryLong(db, "SELECT cash_point FROM account WHERE id=1") == 98700L, "direct 0x05D2 #2 debits 700");
      check(queryLong(db, "SELECT soul_capacity FROM game_character WHERE id=201") == 32L,
          "direct 0x05D2 syncs game_character.soul_capacity=32");
      check(dao.loadProgressionLevel(201, "soul_capacity", 0) == 32,
          "direct 0x05D2 persists soul_capacity progression sync=32");
      check("32".equals(queryString(db, "SELECT pref_value FROM p12_player_preferences"
              + " WHERE character_id=201 AND pref_key='soul_capacity'")),
          "direct 0x05D2 persists soul_capacity preference=32");
      check(Long.toString(exp2).equals(queryString(db, "SELECT pref_value FROM p12_player_preferences"
              + " WHERE character_id=201 AND pref_key='soul_capacity_block_expiration'")),
          "direct 0x05D2 persists BlockExpiration preference");
      check(queryLong(db, "SELECT COUNT(*) FROM cash_purchase_log WHERE character_id=201"
              + " AND product_id IN('direct_104000115','direct_104000116') AND result='OK'") == 2L,
          "direct 0x05D2 logs official direct product ids");

      // 协议字段精确对齐：0x05D2 与 0xFD93 overrides 断言
      Map<String, Object> soulRawOut = new LinkedHashMap<>();
      P12EconomyService.handleWave2(dao, 201, alice, "CashShopSystem",
          new Packet(P12EconomyService.OP_CASHSHOP_EXPAND_SOUL, new byte[0]), soulRawOut);
      check(Integer.valueOf(0).equals(soulRawOut.get("Result"))
              && Long.valueOf(40L).equals(soulRawOut.get("SoulCapacity"))
              && ((Number) soulRawOut.get("BlockExpiration")).longValue() > 0L
              && soulRawOut.size() == 3,
          "0x05D2 overrides contain exact Result/SoulCapacity/BlockExpiration");
      check(queryLong(db, "SELECT cash_point FROM account WHERE id=1") == 97800L, "direct 0x05D2 #3 debits 900");

      Map<String, Object> avatarRawOut = new LinkedHashMap<>();
      P12EconomyService.handleWave2(dao, 201, alice, "CashShopSystem",
          new Packet(P12EconomyService.OP_CASHSHOP_EXPAND_AVATAR_QS, new byte[0]), avatarRawOut);
      check(!avatarRawOut.containsKey("Capacity"), "0xFD93 overrides must not contain undefined Capacity");
      check(Integer.valueOf(0).equals(avatarRawOut.get("Result"))
              && ((Number) avatarRawOut.get("BlockExpiration")).longValue() > 0L
              && avatarRawOut.size() == 2,
          "0xFD93 overrides contain only Result and BlockExpiration");
      check(queryLong(db, "SELECT cash_point FROM account WHERE id=1") == 97700L, "direct 0xFD93 #1 debits 100");

      // 其余官方直购路由按官方定价扣费成交
      check(((Number) dispatch(db, alice, P12EconomyService.OP_CASHSHOP_ADD_PLAYER_SLOT, new byte[0])
              .get("Result")).intValue() == 0
              && queryLong(db, "SELECT cash_point FROM account WHERE id=1") == 96200L,
          "direct 0xE2C7 player slot debits 1500");
      check(((Number) dispatch(db, alice, P12EconomyService.OP_CASHSHOP_VIP_BOOST, new byte[0])
              .get("Result")).intValue() == 0
              && queryLong(db, "SELECT cash_point FROM account WHERE id=1") == 95750L,
          "direct 0x4977 VIP boost debits 450");
      dispatch(db, alice, P12EconomyService.OP_CASHSHOP_BANK_EXPAND, new byte[0]);
      check(P12EconomyService.loadCashShopQuotaUsed(dao, 201, "bank_expand") == 1
              && queryLong(db, "SELECT cash_point FROM account WHERE id=1") == 95550L,
          "direct 0x7E88 bank expand debits 200 and persists quota");
      check(((Number) dispatch(db, alice, P12EconomyService.OP_CASHSHOP_PLANT_SLOT, new byte[0])
              .get("Result")).intValue() == 0
              && queryLong(db, "SELECT cash_point FROM account WHERE id=1") == 94662L,
          "direct 0xC6C4 plant slot debits 888");
      check(((Number) dispatch(db, alice, P12EconomyService.OP_CASHSHOP_MULTI_PET, new byte[0])
              .get("Result")).intValue() == 0
              && queryLong(db, "SELECT cash_point FROM account WHERE id=1") == 81862L,
          "direct 0xC6D4 multi pet debits 12800");
      check(((Number) dispatch(db, alice, P12EconomyService.OP_CASHSHOP_RENEW_INTRUSION, new byte[0])
              .get("Result")).intValue() == 0
              && queryLong(db, "SELECT cash_point FROM account WHERE id=1") == 81762L,
          "direct 0x2184 intrusion renew debits 100");
      check(((Number) dispatch(db, alice, P12EconomyService.OP_CASHSHOP_PERIOD_PKG, new byte[0])
              .get("Result")).intValue() == 0
              && queryLong(db, "SELECT cash_point FROM account WHERE id=1") == 80262L,
          "direct 0x0040 period package debits 1500");
      check("OK".equals(dispatch(db, alice, P12EconomyService.OP_CASHSHOP_BUY_CUSTOM, new byte[0]).get("Result"))
              && queryLong(db, "SELECT cash_point FROM account WHERE id=1") == 66462L,
          "direct 0xE0E9 custom package debits discount 13800");
      check(((Number) dispatch(db, alice, P12EconomyService.OP_CASHSHOP_CHECK_BUYABLE,
              new PacketWriter().u32(104100301).toByteArray()).get("Result")).intValue() == 0,
          "0x0353 recognizes official direct oid 104100301");
    } finally {
      P12WaveRouter.shutdownBatchEngine(db);
      P12EconomyService.clearArbitrageCache(db);
      db.close();
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(Path.of(dbPath + "-wal"));
      Files.deleteIfExists(Path.of(dbPath + "-shm"));
    }
  }

  private static void verifyStockDiscountAndWindowGuards(Path dir) throws Exception {
    Path dbPath = dir.resolve("guard_checks.db");
    Database db = new Database(dbPath.toString());
    try {
      exec(db, "CREATE TABLE account(id INTEGER PRIMARY KEY, login TEXT UNIQUE,"
          + " cash_point INTEGER NOT NULL DEFAULT 0, banned INTEGER NOT NULL DEFAULT 0)");
      exec(db, "CREATE TABLE game_character(id INTEGER PRIMARY KEY, account_id INTEGER,"
          + " name TEXT, class_id INTEGER NOT NULL DEFAULT 1, gold INTEGER NOT NULL DEFAULT 0,"
          + " dia INTEGER NOT NULL DEFAULT 0, delete_at TEXT, updated_at TEXT)");
      exec(db, "CREATE TABLE direct_purchase_product(oid_product INTEGER PRIMARY KEY,"
          + " product_id TEXT, price INTEGER, discount_price INTEGER, is_cash_usable INTEGER,"
          + " is_gold_usable INTEGER DEFAULT 0, usable_class INTEGER DEFAULT 0,"
          + " is_buyable_vip INTEGER DEFAULT 0, sale_period_start TEXT DEFAULT '',"
          + " sale_period_end TEXT DEFAULT '', sale_period_micros INTEGER DEFAULT 0,"
          + " limit_week TEXT DEFAULT '', limit_time TEXT DEFAULT '',"
          + " purchase_limit INTEGER DEFAULT 0, account_max_quantity INTEGER DEFAULT 0,"
          + " purchase_interval INTEGER DEFAULT 0, limit_product_count INTEGER DEFAULT 0,"
          + " sold_count INTEGER, enabled INTEGER DEFAULT 1)");
      exec(db, "INSERT INTO account VALUES(1,'GuardAlice',50000,0)");
      exec(db, "INSERT INTO game_character VALUES(301,1,'GuardAlice',1,10000,500,NULL,'now')");
      // sold_count IS NULL 且 limit_product_count = 1
      exec(db, "INSERT INTO direct_purchase_product(oid_product,product_id,price,discount_price,"
          + "is_cash_usable,limit_product_count,sold_count,enabled) VALUES"
          + "(104100301,'#direct#',1500,1500,1,1,NULL,1),"
          + "(121002365,'#direct#',888,-10,1,0,0,1),"
          + "(122000569,'#direct#',12800,12801,1,0,0,1)");

      Session alice = makeSession(301, 1L, "GuardAlice");
      check(((Number) dispatch(db, alice, P12EconomyService.OP_CASHSHOP_ADD_PLAYER_SLOT, new byte[0])
              .get("Result")).intValue() == 0,
          "sold_count=NULL with limit=1 succeeds on 1st purchase");
      check(queryLong(db, "SELECT sold_count FROM direct_purchase_product WHERE oid_product=104100301") == 1L,
          "sold_count=NULL increments to 1");
      long cashAfterStock1 = queryLong(db, "SELECT cash_point FROM account WHERE id=1");
      check(cashAfterStock1 == 48500L, "1st purchase deducted 1500");
      check(((Number) dispatch(db, alice, P12EconomyService.OP_CASHSHOP_ADD_PLAYER_SLOT, new byte[0])
              .get("Result")).intValue() == 1,
          "2nd purchase rejected when sold_count reached limit=1");
      check(queryLong(db, "SELECT cash_point FROM account WHERE id=1") == cashAfterStock1,
          "sold-out reject does not deduct cash");

      // 异常折扣 fail-closed：discount_price < 0 与 discount_price > price
      check(((Number) dispatch(db, alice, P12EconomyService.OP_CASHSHOP_PLANT_SLOT, new byte[0])
              .get("Result")).intValue() == 1,
          "negative discount_price rejected fail-closed");
      check(((Number) dispatch(db, alice, P12EconomyService.OP_CASHSHOP_MULTI_PET, new byte[0])
              .get("Result")).intValue() == 1,
          "discount_price > price rejected fail-closed");
      check(queryLong(db, "SELECT cash_point FROM account WHERE id=1") == cashAfterStock1,
          "invalid discount rejections leave cash untouched");

      // 星期/时段/档期/纯日期截止边界校验
      LocalDateTime now = LocalDateTime.now();
      DayOfWeek otherDay = now.getDayOfWeek().plus(1);
      LocalTime offStart = now.toLocalTime().plusHours(2);
      LocalTime offEnd = offStart.plusMinutes(10);
      DateTimeFormatter hm = DateTimeFormatter.ofPattern("HH:mm");
      exec(db, "UPDATE direct_purchase_product SET discount_price=888, limit_week='"
          + otherDay.getValue() + "' WHERE oid_product=121002365");
      check(((Number) dispatch(db, alice, P12EconomyService.OP_CASHSHOP_PLANT_SLOT, new byte[0])
              .get("Result")).intValue() == 1,
          "wrong limit_week rejected");
      exec(db, "UPDATE direct_purchase_product SET limit_week='', limit_time='"
          + offStart.format(hm) + "-" + offEnd.format(hm) + "' WHERE oid_product=121002365");
      check(((Number) dispatch(db, alice, P12EconomyService.OP_CASHSHOP_PLANT_SLOT, new byte[0])
              .get("Result")).intValue() == 1,
          "outside limit_time rejected");
      long expiredMicros = RoleProtocolDefaults.micros(now.minusHours(1));
      exec(db, "UPDATE direct_purchase_product SET limit_time='', sale_period_micros="
          + expiredMicros + " WHERE oid_product=121002365");
      check(((Number) dispatch(db, alice, P12EconomyService.OP_CASHSHOP_PLANT_SLOT, new byte[0])
              .get("Result")).intValue() == 1,
          "expired sale_period_micros rejected");
      String todayDateOnly = LocalDate.now().toString();
      exec(db, "UPDATE direct_purchase_product SET sale_period_micros=0, sale_period_end='"
          + todayDateOnly + "' WHERE oid_product=121002365");
      check(((Number) dispatch(db, alice, P12EconomyService.OP_CASHSHOP_PLANT_SLOT, new byte[0])
              .get("Result")).intValue() == 0,
          "date-only today sale_period_end remains buyable until 23:59:59");
      check(queryLong(db, "SELECT cash_point FROM account WHERE id=1") == cashAfterStock1 - 888L,
          "valid date-only end deducted 888");
    } finally {
      P12WaveRouter.shutdownBatchEngine(db);
      P12EconomyService.clearArbitrageCache(db);
      db.close();
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(Path.of(dbPath + "-wal"));
      Files.deleteIfExists(Path.of(dbPath + "-shm"));
    }

    // 缺少 sold_count 列且 limit_product_count > 0 时 fail-closed
    Path noSoldPath = dir.resolve("missing_sold_col.db");
    Database noSoldDb = new Database(noSoldPath.toString());
    try {
      exec(noSoldDb, "CREATE TABLE account(id INTEGER PRIMARY KEY, login TEXT UNIQUE,"
          + " cash_point INTEGER NOT NULL DEFAULT 0, banned INTEGER NOT NULL DEFAULT 0)");
      exec(noSoldDb, "CREATE TABLE game_character(id INTEGER PRIMARY KEY, account_id INTEGER,"
          + " name TEXT, class_id INTEGER NOT NULL DEFAULT 1, gold INTEGER NOT NULL DEFAULT 0,"
          + " dia INTEGER NOT NULL DEFAULT 0, delete_at TEXT, updated_at TEXT)");
      exec(noSoldDb, "CREATE TABLE direct_purchase_product(oid_product INTEGER PRIMARY KEY,"
          + " product_id TEXT, price INTEGER, discount_price INTEGER, is_cash_usable INTEGER,"
          + " is_gold_usable INTEGER DEFAULT 0, limit_product_count INTEGER DEFAULT 0,"
          + " enabled INTEGER DEFAULT 1)");
      exec(noSoldDb, "INSERT INTO account VALUES(1,'NoSoldAlice',50000,0)");
      exec(noSoldDb, "INSERT INTO game_character VALUES(401,1,'NoSoldAlice',1,10000,500,NULL,'now')");
      exec(noSoldDb, "INSERT INTO direct_purchase_product VALUES(104100301,'#direct#',1500,1500,1,0,5,1)");

      Session alice = makeSession(401, 1L, "NoSoldAlice");
      check(((Number) dispatch(noSoldDb, alice, P12EconomyService.OP_CASHSHOP_CHECK_BUYABLE,
              new PacketWriter().u32(104100301).toByteArray()).get("Result")).intValue() == 1,
          "0x0353 rejects global_limit>0 when sold_count column missing");
      check(((Number) dispatch(noSoldDb, alice, P12EconomyService.OP_CASHSHOP_ADD_PLAYER_SLOT, new byte[0])
              .get("Result")).intValue() == 1,
          "purchase rejects fail-closed when global_limit>0 and sold_count column missing");
      check(queryLong(noSoldDb, "SELECT cash_point FROM account WHERE id=1") == 50000L,
          "missing sold_count fail-closed does not deduct cash");
    } finally {
      P12WaveRouter.shutdownBatchEngine(noSoldDb);
      P12EconomyService.clearArbitrageCache(noSoldDb);
      noSoldDb.close();
      Files.deleteIfExists(noSoldPath);
      Files.deleteIfExists(Path.of(noSoldPath + "-wal"));
      Files.deleteIfExists(Path.of(noSoldPath + "-shm"));
    }
  }

  private static void seedOfficialDirectCatalog(Database db) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE IF NOT EXISTS direct_purchase_product(oid_product INTEGER PRIMARY KEY,"
              + "product_id TEXT NOT NULL,product_name TEXT NOT NULL,item_count INTEGER NOT NULL,"
              + "usable_class INTEGER NOT NULL,price INTEGER NOT NULL,discount_price INTEGER NOT NULL,"
              + "category INTEGER NOT NULL,expire_product INTEGER NOT NULL,kpoint_limit INTEGER NOT NULL,"
              + "account_max_quantity INTEGER NOT NULL,purchase_interval INTEGER NOT NULL,"
              + "sale_period_micros INTEGER NOT NULL,is_refundable INTEGER NOT NULL,"
              + "is_presentable INTEGER NOT NULL,is_cash_usable INTEGER NOT NULL,"
              + "is_kpoint_usable INTEGER NOT NULL,is_mileage_usable INTEGER NOT NULL,"
              + "is_gold_usable INTEGER NOT NULL,is_relation_sort_desc INTEGER NOT NULL,"
              + "product_type INTEGER NOT NULL,product_tag INTEGER NOT NULL,"
              + "limit_product_count INTEGER NOT NULL,sold_count INTEGER NOT NULL,"
              + "order_category INTEGER NOT NULL,limit_week TEXT NOT NULL,limit_time TEXT NOT NULL,"
              + "is_buyable_vip INTEGER NOT NULL,enabled INTEGER NOT NULL DEFAULT 1,"
              + "source_sha256 TEXT NOT NULL,source TEXT NOT NULL)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS direct_purchase_catalog_entry("
              + "ordinal INTEGER PRIMARY KEY,oid_product INTEGER NOT NULL)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS direct_purchase_package(parent_oid_product INTEGER NOT NULL,"
              + "ordinal INTEGER NOT NULL,oid_product INTEGER NOT NULL,product_id TEXT NOT NULL,"
              + "product_name TEXT NOT NULL,grade TEXT NOT NULL,expire_product INTEGER NOT NULL,"
              + "item_count INTEGER NOT NULL,PRIMARY KEY(parent_oid_product,ordinal))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS direct_purchase_relation(parent_oid_product INTEGER NOT NULL,"
              + "ordinal INTEGER NOT NULL,oid_product INTEGER NOT NULL,product_id TEXT NOT NULL,"
              + "product_name TEXT NOT NULL,expire_product INTEGER NOT NULL,item_count INTEGER NOT NULL,"
              + "price INTEGER NOT NULL,discount_price INTEGER NOT NULL,discount_rate INTEGER NOT NULL,"
              + "PRIMARY KEY(parent_oid_product,ordinal))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS direct_purchase_seed_source(source_sha256 TEXT PRIMARY KEY,"
              + "source_body_sha256 TEXT NOT NULL,entry_count INTEGER NOT NULL,"
              + "product_count INTEGER NOT NULL,imported_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP)");
      try (var in = DirectPurchaseMigration.class.getResourceAsStream("/direct_purchase_business_defaults.sql")) {
        check(in != null, "direct_purchase_business_defaults.sql resource available");
        String sql = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        for (String line : sql.split("\\R")) {
          String trimmed = line.trim();
          if (!trimmed.isEmpty() && !trimmed.startsWith("--")) {
            st.execute(trimmed);
          }
        }
      }
    }
  }

  private static String queryString(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(sql)) {
      return rs.next() ? rs.getString(1) : null;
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
      verifyDirectCatalogClosure(dir);
      verifyStockDiscountAndWindowGuards(dir);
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
