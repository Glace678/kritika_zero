// 【模块职责】验证魂槽持久化配额、0x0353 目录守卫预检一致性与 0x4977 VIP 加速顺延闭环。
// 【上游入口与下游输出】在隔离临时 SQLite 上分发 P12 商城协议并核对配额表、权益表、库存与回包字段。
// 【线程模型与不变量】单测独占临时库，验证达上限拒买、跨重启持久化、预检实买同判与有效期顺延 30 天。
// 【安全修改指南】以 java -ea LoopG11CashShopClosureRegression 运行，不触碰正式存档或修改价格。

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.DailyGrants;
import org.jfzr.feature.P12EconomyService;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.session.Session;

public final class LoopG11CashShopClosureRegression {
  private static final long MIN_THIRTY_DAYS_DELTA_MS = (29L * 24L + 23L) * 3_600_000L;
  private static final int S2C_PERIOD_PKG_REWARD_RESULT = 0x7E09;
  private static final long OID_HEAVEN_MEMORY = 121008446L;
  private static final long OID_PET_FINANCE = 121008689L;
  private static final long OID_NON_PERIOD_DIRECT = 104000002L;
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

  private static Session makeChannelSession(
      int charId, long accountId, String name, EmbeddedChannel channel) {
    Session s = new Session("g11-channel-" + charId, channel, null);
    s.characterId(charId);
    s.accountId(accountId);
    s.playerSerial(charId * 10);
    s.account(name);
    return s;
  }

  private static Map<String, Object> readSingleS2c(EmbeddedChannel channel, int expectedOpcode) {
    ByteBuf buf = channel.readOutbound();
    check(buf != null, "channel received outbound S2C frame for 0x" + Integer.toHexString(expectedOpcode));
    byte[] frame = new byte[buf.readableBytes()];
    buf.readBytes(frame);
    buf.release();
    check(frame.length >= FrameCodec.HEADER_LEN, "outbound frame has valid header length");
    check(FrameCodec.peekOpcode(frame) == expectedOpcode,
        "outbound frame opcode matches 0x" + Integer.toHexString(expectedOpcode));
    byte[] body = Arrays.copyOfRange(frame, FrameCodec.HEADER_LEN, frame.length);
    return P12BinaryWireCodec.decodeS2c(expectedOpcode, body);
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
    exec(db, "CREATE TABLE direct_purchase_product(oid_product INTEGER PRIMARY KEY,"
        + " product_id TEXT NOT NULL, product_name TEXT NOT NULL, item_count INTEGER NOT NULL DEFAULT 1,"
        + " usable_class INTEGER NOT NULL DEFAULT 0, price INTEGER NOT NULL, discount_price INTEGER NOT NULL,"
        + " category INTEGER NOT NULL DEFAULT 0, account_max_quantity INTEGER NOT NULL DEFAULT 0,"
        + " purchase_interval INTEGER NOT NULL DEFAULT 0, is_cash_usable INTEGER NOT NULL DEFAULT 1,"
        + " is_gold_usable INTEGER NOT NULL DEFAULT 0, limit_product_count INTEGER NOT NULL DEFAULT 0,"
        + " sold_count INTEGER NOT NULL DEFAULT 0, limit_week TEXT NOT NULL DEFAULT '',"
        + " limit_time TEXT NOT NULL DEFAULT '', sale_period_start TEXT NOT NULL DEFAULT '',"
        + " sale_period_end TEXT NOT NULL DEFAULT '', is_buyable_vip INTEGER NOT NULL DEFAULT 0,"
        + " enabled INTEGER NOT NULL DEFAULT 1)");
    exec(db, "CREATE TABLE character_cash_storage(id INTEGER PRIMARY KEY AUTOINCREMENT,"
        + " character_id INTEGER NOT NULL, item_row_id INTEGER NOT NULL, item_id TEXT,"
        + " product_id TEXT, status TEXT NOT NULL DEFAULT 'STORED',"
        + " purchased_at TEXT DEFAULT CURRENT_TIMESTAMP, claimed_at TEXT,"
        + " tab TEXT NOT NULL DEFAULT 'PURCHASE', slot_index INTEGER NOT NULL DEFAULT -1,"
        + " stack_count INTEGER NOT NULL DEFAULT 1)");
    exec(db, "INSERT INTO account VALUES(1,'Alice',50000,0),(2,'Bob',50000,0),(3,'Charlie',50000,0)");
    exec(db, "INSERT INTO game_character VALUES"
        + "(101,1,'Alice',1,10000,500,NULL,'now'),"
        + "(102,2,'Bob',1,10000,500,NULL,'now'),"
        + "(103,3,'Charlie',1,10000,500,NULL,'now')");
    exec(db, "INSERT INTO cash_product(product_id,oid_product,price_point,on_shelf,is_cash_usable,"
        + "usable_class,is_buyable_vip,sold_count,limit_product_count) VALUES"
        + "('entitlement_5d2',1007,100,1,1,0,0,0,0),"
        + "('entitlement_4977',1008,500,1,1,0,0,0,0)");
    exec(db, "INSERT INTO direct_purchase_product(oid_product,product_id,product_name,price,discount_price,"
        + "usable_class,is_buyable_vip,sold_count,limit_product_count) VALUES"
        + "(121008436,'#direct#','[辅助&特殊装备]熔丝理财礼包',150000,28800,0,0,0,0),"
        + "(121008440,'#direct#','[主装备]熔丝理财礼包',150000,28800,0,0,0,0),"
        + "(121008446,'#direct#','天界の记忆理财礼包',11600,5800,0,1,1,1),"
        + "(121008689,'#direct#','宠物必买理财礼包',18800,6800,0,0,0,0),"
        + "(122000401,'#direct#','理财专家礼包',18800,18800,0,0,0,0),"
        + "(104000002,'#direct#','个人金库扩展（第1行）',200,200,0,0,0,0)");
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
    byte[] heavenOidBody = new PacketWriter().u32((int) OID_HEAVEN_MEMORY).toByteArray();

    // 1. VIP-restricted AND sold-out official period package (121008446)
    Map<String, Object> checkEmpty =
        dispatch(db, alice, P12EconomyService.OP_CASHSHOP_CHECK_BUYABLE, new byte[0]);
    Map<String, Object> checkByOid =
        dispatch(db, alice, P12EconomyService.OP_CASHSHOP_CHECK_BUYABLE, heavenOidBody);
    Map<String, Object> buyVipSoldOut =
        dispatch(db, alice, P12EconomyService.OP_CASHSHOP_PERIOD_PKG, heavenOidBody);
    check(((Number) checkEmpty.get("Result")).intValue() == 1,
        "0x0353 empty oid rejects period package without valid oid");
    check(((Number) checkByOid.get("Result")).intValue() == 1,
        "0x0353 by oid rejects VIP+sold-out period package");
    check(((Number) buyVipSoldOut.get("Result")).intValue() == 1,
        "0x0040 rejects VIP+sold-out period package");

    // 2. Restock -> still VIP-restricted for non-VIP Alice
    exec(db, "UPDATE direct_purchase_product SET sold_count=0, limit_product_count=1 WHERE oid_product=121008446");
    check(((Number) dispatch(db, alice, P12EconomyService.OP_CASHSHOP_CHECK_BUYABLE, heavenOidBody)
            .get("Result")).intValue() == 1,
        "0x0353 rejects VIP-only package for non-VIP");
    check(((Number) dispatch(db, alice, P12EconomyService.OP_CASHSHOP_PERIOD_PKG, heavenOidBody)
            .get("Result")).intValue() == 1,
        "0x0040 rejects VIP-only package for non-VIP");

    // 3. Grant VIP -> check class mismatch
    exec(db, "INSERT INTO account_vip(account_id,vip_step,membership_expire) VALUES(1,2,'2099-12-31 23:59:59')");
    exec(db, "UPDATE direct_purchase_product SET usable_class=99 WHERE oid_product=121008446");
    check(((Number) dispatch(db, alice, P12EconomyService.OP_CASHSHOP_CHECK_BUYABLE, heavenOidBody)
            .get("Result")).intValue() == 1,
        "0x0353 rejects class mismatch");
    check(((Number) dispatch(db, alice, P12EconomyService.OP_CASHSHOP_PERIOD_PKG, heavenOidBody)
            .get("Result")).intValue() == 1,
        "0x0040 rejects class mismatch");

    // 4. Fix class -> check out-of-sale-window
    exec(db, "UPDATE direct_purchase_product SET usable_class=1, sale_period_start='2020-01-01 00:00:00',"
        + " sale_period_end='2020-01-02 00:00:00' WHERE oid_product=121008446");
    check(((Number) dispatch(db, alice, P12EconomyService.OP_CASHSHOP_CHECK_BUYABLE, heavenOidBody)
            .get("Result")).intValue() == 1,
        "0x0353 rejects out-of-window sale");
    check(((Number) dispatch(db, alice, P12EconomyService.OP_CASHSHOP_PERIOD_PKG, heavenOidBody)
            .get("Result")).intValue() == 1,
        "0x0040 rejects out-of-window sale");

    // 5. Fix sale window -> check global stock sold out alone
    exec(db, "UPDATE direct_purchase_product SET sale_period_start='', sale_period_end='', sold_count=1"
        + " WHERE oid_product=121008446");
    check(((Number) dispatch(db, alice, P12EconomyService.OP_CASHSHOP_CHECK_BUYABLE, heavenOidBody)
            .get("Result")).intValue() == 1,
        "0x0353 rejects globally sold-out offer");
    check(((Number) dispatch(db, alice, P12EconomyService.OP_CASHSHOP_PERIOD_PKG, heavenOidBody)
            .get("Result")).intValue() == 1,
        "0x0040 rejects globally sold-out offer");

    // 6. Restock -> buyable, then active after purchase (7 days configured for 121008446)
    exec(db, "UPDATE direct_purchase_product SET sold_count=0, limit_product_count=0, is_buyable_vip=0, usable_class=0"
        + " WHERE oid_product=121008446");
    Map<String, Object> buyableOk =
        dispatch(db, alice, P12EconomyService.OP_CASHSHOP_CHECK_BUYABLE, heavenOidBody);
    check(((Number) buyableOk.get("Result")).intValue() == 0
            && ((Number) buyableOk.get("RemainDate")).longValue() == 0L,
        "0x0353 returns buyable when VIP/class/window/stock all satisfied");
    long aliceCashBefore = queryLong(db, "SELECT cash_point FROM account WHERE id=1");
    check(((Number) dispatch(db, alice, P12EconomyService.OP_CASHSHOP_PERIOD_PKG, heavenOidBody)
            .get("Result")).intValue() == 0,
        "0x0040 succeeds for official 121008446 when all guards satisfied");
    check(queryLong(db, "SELECT cash_point FROM account WHERE id=1") == aliceCashBefore - 5800L,
        "0x0040 deducted exact official discount_price 5800 for 121008446");
    Map<String, Object> afterBuy =
        dispatch(db, alice, P12EconomyService.OP_CASHSHOP_CHECK_BUYABLE, heavenOidBody);
    check(((Number) afterBuy.get("Result")).intValue() == 1
            && ((Number) afterBuy.get("RemainDate")).longValue() == 7L,
        "0x0353 reports active period package with configured RemainDate=7");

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

  private static void verifyOfficialPeriodPackageAndRewardClosure(Path dbPath, Database db)
      throws Exception {
    EmbeddedChannel aliceCh = new EmbeddedChannel();
    EmbeddedChannel charlieCh = new EmbeddedChannel();
    try {
      Session alice = makeChannelSession(101, 1L, "Alice", aliceCh);
      Session charlie = makeChannelSession(103, 3L, "Charlie", charlieCh);
      byte[] heavenBody = new PacketWriter().u32((int) OID_HEAVEN_MEMORY).toByteArray();
      byte[] petBody = new PacketWriter().u32((int) OID_PET_FINANCE).toByteArray();

      // 1. Reject unknown oid, non-period direct purchase oid, and empty body with zero deduction
      long charlieCash0 = queryLong(db, "SELECT cash_point FROM account WHERE id=3");
      check(((Number) dispatch(db, charlie, P12EconomyService.OP_CASHSHOP_PERIOD_PKG,
              new PacketWriter().u32(999999).toByteArray()).get("Result")).intValue() == 1,
          "0x0040 rejects unknown oidProduct");
      check(((Number) dispatch(db, charlie, P12EconomyService.OP_CASHSHOP_PERIOD_PKG,
              new PacketWriter().u32((int) OID_NON_PERIOD_DIRECT).toByteArray()).get("Result")).intValue() == 1,
          "0x0040 rejects non-period direct_purchase_product oidProduct");
      check(((Number) dispatch(db, charlie, P12EconomyService.OP_CASHSHOP_PERIOD_PKG,
              new byte[0]).get("Result")).intValue() == 1,
          "0x0040 rejects empty payload");
      check(queryLong(db, "SELECT cash_point FROM account WHERE id=3") == charlieCash0,
          "rejected 0x0040 purchases deduct zero cash");

      // 2. Unowned character calling 0x3287 gets non-zero 0x7E09 and zero storage rewards
      dispatch(db, charlie, P12EconomyService.OP_CASHSHOP_PERIOD_PKG_REWARD, heavenBody);
      Map<String, Object> unownedS2c = readSingleS2c(charlieCh, S2C_PERIOD_PKG_REWARD_RESULT);
      check(((Number) unownedS2c.get("Result")).intValue() != 0,
          "0x3287 rejects unowned character via S2C 0x7E09");
      check(queryLong(db, "SELECT COUNT(*) FROM character_cash_storage WHERE character_id=103") == 0L,
          "unowned 0x3287 grants zero storage rewards");

      // 3. Verify Alice's 121008446 schedule persisted 7 periods & purchase log recorded
      check(queryLong(db, "SELECT COUNT(*) FROM p12_period_package_schedule"
              + " WHERE character_id=101 AND oid_product=121008446 AND claimed_at IS NULL") == 7L,
          "0x0040 persisted 7 unclaimed schedule rows for 121008446");
      check(queryLong(db, "SELECT COUNT(*) FROM cash_purchase_log"
              + " WHERE character_id=101 AND product_id='period_package:121008446' AND price_point=5800") == 1L,
          "0x0040 logged official discount purchase in cash_purchase_log");

      // 4. Immediately claim period 1 via 0x3287 -> S2C 0x7E09 Result=0 + storage row inserted
      dispatch(db, alice, P12EconomyService.OP_CASHSHOP_PERIOD_PKG_REWARD, heavenBody);
      Map<String, Object> claim1 = readSingleS2c(aliceCh, S2C_PERIOD_PKG_REWARD_RESULT);
      check(((Number) claim1.get("Result")).intValue() == 0,
          "0x3287 period 1 claim emits S2C 0x7E09 Result=0");
      check(queryLong(db, "SELECT COUNT(*) FROM character_cash_storage"
              + " WHERE character_id=101 AND item_id='period_pkg_heaven_memory' AND status='STORED'") == 1L,
          "0x3287 period 1 granted reward into character_cash_storage");
      check(queryLong(db, "SELECT COUNT(*) FROM p12_period_package_schedule"
              + " WHERE character_id=101 AND oid_product=121008446 AND period_index=1 AND claimed_at IS NOT NULL") == 1L,
          "period 1 marked claimed_at IS NOT NULL");

      // 5. Same-day duplicate 0x3287 claim -> S2C 0x7E09 Result!=0 + no duplicate reward
      dispatch(db, alice, P12EconomyService.OP_CASHSHOP_PERIOD_PKG_REWARD, heavenBody);
      Map<String, Object> dupClaim = readSingleS2c(aliceCh, S2C_PERIOD_PKG_REWARD_RESULT);
      check(((Number) dupClaim.get("Result")).intValue() != 0,
          "same-day duplicate 0x3287 emits non-zero S2C 0x7E09");
      check(queryLong(db, "SELECT COUNT(*) FROM character_cash_storage"
              + " WHERE character_id=101 AND item_id='period_pkg_heaven_memory'") == 1L,
          "same-day duplicate 0x3287 grants zero extra rewards");

      // 6. Simulate restart + next-day unlock for period 2 -> claim succeeds
      String today = DailyGrants.businessDay().toString();
      exec(db, "UPDATE p12_period_package_schedule SET unlock_day='" + today + "'"
          + " WHERE character_id=101 AND oid_product=121008446 AND period_index=2");
      Database reopened = new Database(dbPath.toString());
      try {
        dispatch(reopened, alice, P12EconomyService.OP_CASHSHOP_PERIOD_PKG_REWARD, heavenBody);
        Map<String, Object> claim2 = readSingleS2c(aliceCh, S2C_PERIOD_PKG_REWARD_RESULT);
        check(((Number) claim2.get("Result")).intValue() == 0,
            "after restart and date advance, 0x3287 period 2 claim emits 0x7E09 Result=0");
        check(queryLong(reopened, "SELECT COUNT(*) FROM character_cash_storage"
                + " WHERE character_id=101 AND item_id='period_pkg_heaven_memory'") == 2L,
            "period 2 claim granted 2nd reward into character_cash_storage");
      } finally {
        P12WaveRouter.shutdownBatchEngine(reopened);
        reopened.close();
      }

      // 7. Unlock and claim remaining periods 3..7, then verify fully-claimed rejection
      exec(db, "UPDATE p12_period_package_schedule SET unlock_day='" + today + "'"
          + " WHERE character_id=101 AND oid_product=121008446 AND period_index >= 3");
      for (int p = 3; p <= 7; p++) {
        dispatch(db, alice, P12EconomyService.OP_CASHSHOP_PERIOD_PKG_REWARD, heavenBody);
        Map<String, Object> c = readSingleS2c(aliceCh, S2C_PERIOD_PKG_REWARD_RESULT);
        check(((Number) c.get("Result")).intValue() == 0,
            "0x3287 period " + p + " claim succeeds");
      }
      check(queryLong(db, "SELECT COUNT(*) FROM character_cash_storage"
              + " WHERE character_id=101 AND item_id='period_pkg_heaven_memory'") == 7L,
          "all 7 periods granted into character_cash_storage");
      dispatch(db, alice, P12EconomyService.OP_CASHSHOP_PERIOD_PKG_REWARD, heavenBody);
      Map<String, Object> exhausted = readSingleS2c(aliceCh, S2C_PERIOD_PKG_REWARD_RESULT);
      check(((Number) exhausted.get("Result")).intValue() != 0,
          "fully-claimed period package rejects further 0x3287 claims");
      check(queryLong(db, "SELECT COUNT(*) FROM character_cash_storage"
              + " WHERE character_id=101 AND item_id='period_pkg_heaven_memory'") == 7L,
          "fully-claimed rejection grants zero extra rewards");

      // 8. Purchase 121008689 (discount 6800, 14 periods), expire it, verify 0x3287 rejects expired
      long aliceCashBeforePet = queryLong(db, "SELECT cash_point FROM account WHERE id=1");
      check(((Number) dispatch(db, alice, P12EconomyService.OP_CASHSHOP_PERIOD_PKG, petBody)
              .get("Result")).intValue() == 0,
          "0x0040 succeeds for official 121008689");
      check(queryLong(db, "SELECT cash_point FROM account WHERE id=1") == aliceCashBeforePet - 6800L,
          "0x0040 deducted exact official discount_price 6800 for 121008689");
      check(queryLong(db, "SELECT COUNT(*) FROM p12_period_package_schedule"
              + " WHERE character_id=101 AND oid_product=121008689") == 14L,
          "0x0040 persisted 14 schedule rows for 121008689");
      exec(db, "UPDATE p12_cashshop_entitlement SET expires_at=1"
          + " WHERE character_id=101 AND product_key='period_package:121008689'");
      dispatch(db, alice, P12EconomyService.OP_CASHSHOP_PERIOD_PKG_REWARD, petBody);
      Map<String, Object> expiredClaim = readSingleS2c(aliceCh, S2C_PERIOD_PKG_REWARD_RESULT);
      check(((Number) expiredClaim.get("Result")).intValue() != 0,
          "expired period package rejects 0x3287 via non-zero S2C 0x7E09");
      check(queryLong(db, "SELECT COUNT(*) FROM character_cash_storage"
              + " WHERE character_id=101 AND item_id='period_pkg_pet_finance'") == 0L,
          "expired 0x3287 grants zero rewards");
    } finally {
      aliceCh.finishAndReleaseAll();
      charlieCh.finishAndReleaseAll();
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
      verifyOfficialPeriodPackageAndRewardClosure(dbPath, db);
      verifyVipBoostStacking(db);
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
