// 【模块职责】验证魂槽持久化配额、0x0353 目录守卫预检一致性与 0x4977 VIP 加速顺延闭环。
// 【上游入口与下游输出】在隔离临时 SQLite 上分发 P12 商城协议并核对配额表、权益表、库存与回包字段。
// 【线程模型与不变量】单测独占临时库，验证达上限拒买、跨重启持久化、预检实买同判与有效期顺延 30 天。
// 【安全修改指南】以 java -ea LoopG11CashShopClosureRegression 运行，不触碰正式存档或修改价格。

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.DirectPurchaseMigration;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.DailyGrants;
import org.jfzr.feature.FeatureConfig;
import org.jfzr.feature.FeatureDb;
import org.jfzr.feature.FeatureService;
import org.jfzr.feature.P12EconomyService;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.protocol.CashProductCodec;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleProtocolDefaults;
import org.jfzr.session.Session;

public final class LoopG11CashShopClosureRegression {
  private static final long MIN_THIRTY_DAYS_DELTA_MS = (29L * 24L + 23L) * 3_600_000L;
  private static final ZoneId SERVER_ZONE = ZoneId.of("Asia/Shanghai");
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

  private static byte[] dispatchRawBody(Database db, Session actor, int opcode, byte[] body) {
    List<Packet> sink = new ArrayList<>();
    P12WaveRouter.dispatch(db, actor, new Packet(opcode, body), sink::add);
    check(!sink.isEmpty(), "expected reply packet for 0x" + Integer.toHexString(opcode));
    return sink.get(0).body();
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
    exec(db, "CREATE TABLE character_cash_storage(id INTEGER PRIMARY KEY AUTOINCREMENT,"
        + " character_id INTEGER NOT NULL, item_row_id INTEGER NOT NULL, item_id TEXT,"
        + " product_id TEXT, status TEXT NOT NULL DEFAULT 'STORED',"
        + " purchased_at TEXT DEFAULT CURRENT_TIMESTAMP, claimed_at TEXT,"
        + " tab TEXT NOT NULL DEFAULT 'PURCHASE', slot_index INTEGER NOT NULL DEFAULT -1,"
        + " stack_count INTEGER NOT NULL DEFAULT 1)");
    exec(db, "INSERT INTO account VALUES(1,'Alice',50000,0),(2,'Bob',50000,0),"
        + "(3,'Carol',200000,0),(4,'Dave',1000,0),(5,'Charlie',50000,0)");
    exec(db, "INSERT INTO game_character VALUES"
        + "(101,1,'Alice',1,10000,500,NULL,'now'),"
        + "(102,2,'Bob',1,10000,500,NULL,'now'),"
        + "(103,3,'Carol',1,10000,500,NULL,'now'),"
        + "(104,4,'Dave',1,10000,500,NULL,'now'),"
        + "(105,5,'Charlie',1,10000,500,NULL,'now')");
    exec(db, "INSERT INTO cash_product(product_id,oid_product,price_point,on_shelf,is_cash_usable,"
        + "usable_class,is_buyable_vip,sold_count,limit_product_count) VALUES"
        + "('entitlement_5d2',1007,100,1,1,0,0,0,0),"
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
    exec(db, "INSERT INTO direct_purchase_product(oid_product,product_id,product_name,price,discount_price,"
        + "usable_class,is_buyable_vip,sold_count,limit_product_count) VALUES"
        + "(121008436,'#direct#','[辅助&特殊装备]熔丝理财礼包',150000,28800,0,0,0,0),"
        + "(121008440,'#direct#','[主装备]熔丝理财礼包',150000,28800,0,0,0,0),"
        + "(121008446,'#direct#','天界の记忆理财礼包',11600,5800,0,1,1,1),"
        + "(121008689,'#direct#','宠物必买理财礼包',18800,6800,0,0,0,0),"
        + "(122000401,'#direct#','理财专家礼包',18800,18800,0,0,0,0),"
        + "(104000002,'#direct#','个人金库扩展（第1行）',200,200,0,0,0,0)");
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
    check(queryLong(db, "SELECT count(*) FROM economy_cash_double_entry_journal"
            + " WHERE source_account='account:1' AND sink_account='system:p12_cashshop'"
            + " AND asset_type='CASH' AND reason_opcode=?",
            P12EconomyService.OP_CASHSHOP_EXPAND_SOUL) == 16L,
        "8 soul expansions wrote 16 CASH double-entry rows");
    check(queryLong(db, "SELECT coalesce(sum(delta_amount),0) FROM economy_cash_double_entry_journal"
            + " WHERE source_account='account:1' AND asset_type='CASH' AND side=-1 AND reason_opcode=?",
            P12EconomyService.OP_CASHSHOP_EXPAND_SOUL) == -800L,
        "8 soul expansions net -800 CASH on account:1");

    long cashJournalBeforeReject = queryLong(db, "SELECT count(*) FROM economy_cash_double_entry_journal");
    for (int i = 9; i <= 12; i++) {
      Map<String, Object> blocked =
          dispatch(db, alice, P12EconomyService.OP_CASHSHOP_EXPAND_SOUL, new byte[0]);
      check(((Number) blocked.get("Result")).intValue() == 1,
          "soul expand #" + i + " rejected at quota cap");
    }
    check(queryLong(db, "SELECT cash_point FROM account WHERE id=1") == cashAtCap,
        "rejected soul expansions did not deduct cash");
    check(queryLong(db, "SELECT count(*) FROM economy_cash_double_entry_journal") == cashJournalBeforeReject,
        "rejected soul expansions wrote 0 cash journal rows");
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
    byte[] heavenOidBody = new PacketWriter().u32((int) OID_HEAVEN_MEMORY).toByteArray();
    // Before 0x4977, Bob has no VIP -> VIP-only period package (0x0353) rejects.
    exec(db, "UPDATE direct_purchase_product SET sold_count=0, limit_product_count=10,"
        + " is_buyable_vip=1, usable_class=1, sale_period_start='', sale_period_end=''"
        + " WHERE oid_product=" + OID_HEAVEN_MEMORY);
    check(((Number) dispatch(db, bob, P12EconomyService.OP_CASHSHOP_CHECK_BUYABLE, heavenOidBody)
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
    check(((Number) dispatch(db, bob, P12EconomyService.OP_CASHSHOP_CHECK_BUYABLE, heavenOidBody)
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
    check(((Number) dispatch(db, bob, P12EconomyService.OP_CASHSHOP_CHECK_BUYABLE, heavenOidBody)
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
    long cashJournalBeforePoor = queryLong(db, "SELECT count(*) FROM economy_cash_double_entry_journal");
    exec(db, "UPDATE account SET cash_point=100 WHERE id=2");
    Map<String, Object> poor =
        dispatch(db, bob, P12EconomyService.OP_CASHSHOP_VIP_BOOST, new byte[0]);
    check(((Number) poor.get("Result")).intValue() == 1, "poor VIP boost rejected");
    check(((Number) poor.get("BoostExpiredTime")).longValue() == 0L,
        "rejected VIP boost returns BoostExpiredTime=0");
    check(queryLong(db, "SELECT expires_at FROM p12_cashshop_entitlement"
            + " WHERE character_id=102 AND product_key='entitlement_4977'") == beforePoorEntExp,
        "rejected VIP boost leaves entitlement expires_at untouched");
    check(queryLong(db, "SELECT count(*) FROM economy_cash_double_entry_journal") == cashJournalBeforePoor,
        "rejected poor VIP boost wrote 0 cash journal rows");
  }

  private static void verifyCashJournalAudit(Database db) throws Exception {
    check(queryLong(db, "SELECT count(*) FROM (SELECT tx_id,pair_no FROM economy_cash_double_entry_journal"
            + " GROUP BY tx_id,pair_no HAVING count(*)<>2 OR sum(delta_amount)<>0)") == 0L,
        "cash double-entry journal pairs strictly balanced");
    long systemCredit = queryLong(db, "SELECT coalesce(sum(delta_amount),0) FROM economy_cash_double_entry_journal"
        + " WHERE sink_account='system:p12_cashshop' AND asset_type='CASH' AND side=1");
    long systemAccount = queryLong(db, "SELECT balance FROM economy_cash_system_account"
        + " WHERE account='system:p12_cashshop' AND asset='CASH'");
    check(systemCredit == 9100L && systemAccount == systemCredit,
        "p12_cashshop system account matches total cash debits (8*100 + 5800 + 2*500 + 450 + 1050 = 9100)");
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

      // Before 1st daily renewal, 0x0353(104100801) must return buyable=true (official free tier)
      Map<String, Object> freePrecheckBefore =
          dispatch(db, rich, P12EconomyService.OP_CASHSHOP_CHECK_BUYABLE,
              new PacketWriter().u32(104100801).toByteArray());
      check(((Number) freePrecheckBefore.get("Result")).intValue() == 0,
          "0x0353(104100801) returns buyable=true before 1st daily renewal");

      // Other 0-price direct products must remain strictly rejected
      exec(db, "INSERT INTO direct_purchase_product(oid_product,product_id,product_name,price,"
          + "discount_price,is_cash_usable,enabled) VALUES(104100999,'#direct#','非法0元直购',0,0,1,1)");
      Map<String, Object> illegalZeroPrecheck =
          dispatch(db, rich, P12EconomyService.OP_CASHSHOP_CHECK_BUYABLE,
              new PacketWriter().u32(104100999).toByteArray());
      check(((Number) illegalZeroPrecheck.get("Result")).intValue() == 1,
          "0x0353 rejects non-104100801 0-price direct product");

      for (int round = 1; round <= 10; round++) {
        Map<String, Object> reply =
            dispatch(db, rich, P12EconomyService.OP_CASHSHOP_RENEW_INTRUSION, new byte[0]);
        check(((Number) reply.get("Result")).intValue() == 0, "0x2184 round #" + round + " succeeds");
        if (round == 1) {
          Map<String, Object> freePrecheckAfter =
              dispatch(db, rich, P12EconomyService.OP_CASHSHOP_CHECK_BUYABLE,
                  new PacketWriter().u32(104100801).toByteArray());
          check(((Number) freePrecheckAfter.get("Result")).intValue() == 1,
              "0x0353(104100801) rejects after 1st daily renewal is already consumed");
        }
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

  private record DecodedConstraintEntry(
      long oidProduct, int reasonCode, int remainQuantity, long remainDays, boolean buyable) {}

  private record DecodedConstraintReply(int result, List<DecodedConstraintEntry> entries) {}

  private static DecodedConstraintReply decodeConstraintReply(Packet packet) {
    check(packet != null && packet.opcode() == 0x9F6B, "0x279C replies with 0x9F6B");
    PacketReader reader = new PacketReader(packet.body());
    int result = (int) reader.u32();
    int tag16 = reader.u16();
    int type16 = reader.u16();
    check(tag16 == 48233 && type16 == P12BinaryWireCodec.ARRAY_TYPE_TAG,
        "0x9F6B CheckList array header matches 48233|14652");
    int count = (int) reader.u32();
    List<DecodedConstraintEntry> entries = new ArrayList<>(count);
    for (int i = 0; i < count; i++) {
      int itemTag = reader.u16();
      int elemType = reader.u16();
      check(itemTag == P12BinaryWireCodec.itemTag16(i),
          "0x9F6B CheckList item_" + i + " tag matches");
      check(elemType == P12EconomyService.CASHSHOP_CONSTRAINT_ENTRY_TYPE16,
          "0x9F6B CheckList item_" + i + " elemType16 matches");
      long oid = reader.u32();
      int reason = (int) reader.u32();
      int remainQty = (int) reader.u32();
      long remainDays = reader.u32();
      boolean buyable = reader.u8() != 0;
      entries.add(new DecodedConstraintEntry(oid, reason, remainQty, remainDays, buyable));
    }
    check(reader.remaining() == 0, "0x9F6B reply has no trailing unread bytes");
    return new DecodedConstraintReply(result, entries);
  }

  private static byte[] encodeAllmOidArray(long... oids) {
    PacketWriter writer = new PacketWriter()
        .u16(48233)
        .u16(P12BinaryWireCodec.ARRAY_TYPE_TAG)
        .u32(oids.length);
    for (long oid : oids) {
      writer.u32(oid);
    }
    return writer.toByteArray();
  }

  private static void seedUnifiedPrecheckSchema(Database db) throws Exception {
    exec(db, "CREATE TABLE account(id INTEGER PRIMARY KEY, login TEXT UNIQUE,"
        + " cash_point INTEGER NOT NULL DEFAULT 0, banned INTEGER NOT NULL DEFAULT 0)");
    exec(db, "CREATE TABLE account_vip(account_id INTEGER PRIMARY KEY,"
        + " vip_step INTEGER NOT NULL DEFAULT 0, membership_expire TEXT DEFAULT '')");
    exec(db, "CREATE TABLE game_character(id INTEGER PRIMARY KEY, account_id INTEGER,"
        + " name TEXT, class_id INTEGER NOT NULL DEFAULT 1, level INTEGER NOT NULL DEFAULT 1,"
        + " gold INTEGER NOT NULL DEFAULT 0, dia INTEGER NOT NULL DEFAULT 0,"
        + " delete_at TEXT, updated_at TEXT)");
    exec(db, "CREATE TABLE cash_product(product_id TEXT PRIMARY KEY, oid_product INTEGER,"
        + " category TEXT DEFAULT '', price_point INTEGER, discount_price INTEGER DEFAULT 0,"
        + " on_shelf INTEGER, is_cash_usable INTEGER, is_gold_usable INTEGER DEFAULT 0,"
        + " usable_class INTEGER DEFAULT 0, min_level INTEGER DEFAULT 0, max_level INTEGER DEFAULT 0,"
        + " is_buyable_vip INTEGER DEFAULT 0, sale_period_start TEXT DEFAULT '',"
        + " sale_period_end TEXT DEFAULT '', limit_week TEXT DEFAULT '', limit_time TEXT DEFAULT '',"
        + " purchase_limit INTEGER DEFAULT 0, account_max_quantity INTEGER DEFAULT 0,"
        + " purchase_interval INTEGER DEFAULT 0, sold_count INTEGER DEFAULT 0,"
        + " limit_product_count INTEGER DEFAULT 0)");
    exec(db, "CREATE TABLE cash_purchase_log(id INTEGER PRIMARY KEY AUTOINCREMENT,"
        + " account_id INTEGER, character_id INTEGER, product_id TEXT,"
        + " price_point INTEGER, cash_point_after INTEGER, result TEXT,"
        + " at TEXT DEFAULT CURRENT_TIMESTAMP)");
    DirectPurchaseMigration.apply(db);
    exec(db, "INSERT INTO account VALUES(1,'LowLvl',50000,0),(2,'HighLvl',50000,0)");
    exec(db, "INSERT INTO game_character VALUES"
        + "(201,1,'LowLvl',1,10,10000,500,NULL,'now'),"
        + "(202,2,'HighLvl',1,25,10000,500,NULL,'now')");
    exec(db, "INSERT INTO cash_product(product_id,oid_product,category,price_point,on_shelf,"
        + "is_cash_usable,usable_class,min_level,max_level,purchase_limit,account_max_quantity,"
        + "purchase_interval,sold_count,limit_product_count) VALUES"
        + "('normal_avatar_20001',20001,'AVATAR',200,1,1,0,0,0,5,0,0,0,10),"
        + "('normal_offshelf_20002',20002,'AVATAR',200,0,1,0,0,0,0,0,0,0,0),"
        + "('normal_limited_20003',20003,'CONSUME',100,1,1,0,0,0,1,0,0,0,0),"
        + "('level_gated_20004',20004,'CONSUME',150,1,1,0,20,30,0,0,0,0,0),"
        + "('entitlement_5d2',20005,'ENTITLEMENT',100,1,1,0,0,0,0,0,7,0,0)");
    exec(db, "INSERT INTO cash_purchase_log(account_id,character_id,product_id,price_point,"
        + "cash_point_after,result) VALUES(2,202,'normal_limited_20003',100,49900,'OK')");
  }

  private static void verifyUnifiedPrecheckAndBatchConstraints(Database db) throws Exception {
    Session lowChar = makeSession(201, 1L, "LowLvl");
    Session highChar = makeSession(202, 2L, "HighLvl");

    long cashBefore = queryLong(db, "SELECT cash_point FROM account WHERE id=2");
    long soldBefore = queryLong(db, "SELECT sold_count FROM cash_product WHERE oid_product=20001");
    long directSoldBefore = queryLong(db,
        "SELECT sold_count FROM direct_purchase_product WHERE oid_product=104000115");
    long logCountBefore = queryLong(db, "SELECT COUNT(*) FROM cash_purchase_log");

    // 1. Unified 0x0353 across normal cash_product, official direct_purchase_product, and entitlement
    Map<String, Object> normalCheck =
        dispatch(db, highChar, P12EconomyService.OP_CASHSHOP_CHECK_BUYABLE,
            new PacketWriter().u32(20001).toByteArray());
    check(((Number) normalCheck.get("Result")).intValue() == 0,
        "0x0353 accepts on-shelf normal cash_product 20001");
    Map<String, Object> directCheck =
        dispatch(db, highChar, P12EconomyService.OP_CASHSHOP_CHECK_BUYABLE,
            new PacketWriter().u32(104000115).toByteArray());
    check(((Number) directCheck.get("Result")).intValue() == 0,
        "0x0353 accepts official direct_purchase_product 104000115");
    Map<String, Object> entCheck =
        dispatch(db, highChar, P12EconomyService.OP_CASHSHOP_CHECK_BUYABLE,
            new PacketWriter().u32(20005).toByteArray());
    check(((Number) entCheck.get("Result")).intValue() == 0,
        "0x0353 accepts eligible entitlement product 20005");
    Map<String, Object> offShelfCheck =
        dispatch(db, highChar, P12EconomyService.OP_CASHSHOP_CHECK_BUYABLE,
            new PacketWriter().u32(20002).toByteArray());
    check(((Number) offShelfCheck.get("Result")).intValue() == 1,
        "0x0353 rejects off-shelf normal cash_product 20002");

    // 2. Character level gate (min_level=20, max_level=30)
    Map<String, Object> lowLvlCheck =
        dispatch(db, lowChar, P12EconomyService.OP_CASHSHOP_CHECK_BUYABLE,
            new PacketWriter().u32(20004).toByteArray());
    check(((Number) lowLvlCheck.get("Result")).intValue() == 1,
        "0x0353 rejects level 10 character for min_level=20 product");
    Map<String, Object> highLvlCheck =
        dispatch(db, highChar, P12EconomyService.OP_CASHSHOP_CHECK_BUYABLE,
            new PacketWriter().u32(20004).toByteArray());
    check(((Number) highLvlCheck.get("Result")).intValue() == 0,
        "0x0353 accepts level 25 character for min_level=20..max_level=30 product");
    exec(db, "UPDATE game_character SET level=35 WHERE id=202");
    check(((Number) dispatch(db, highChar, P12EconomyService.OP_CASHSHOP_CHECK_BUYABLE,
            new PacketWriter().u32(20004).toByteArray()).get("Result")).intValue() == 1,
        "0x0353 rejects level 35 character for max_level=30 product");
    exec(db, "UPDATE game_character SET level=25 WHERE id=202");

    // 3. Batch constraint check 0x279C -> 0x9F6B (buyable normal + over-limit + unknown)
    DecodedConstraintReply batchReply =
        decodeConstraintReply(
            dispatchRaw(db, highChar, P12EconomyService.OP_CASHSHOP_CHECK_CONSTRAINT,
                encodeAllmOidArray(20001L, 20003L, 999999L)));
    check(batchReply.result() == 0, "0x279C returns Result=0 for valid 3-item batch");
    check(batchReply.entries().size() == 3, "0x9F6B CheckList returns 3 entries matching input");
    DecodedConstraintEntry e0 = batchReply.entries().get(0);
    DecodedConstraintEntry e1 = batchReply.entries().get(1);
    DecodedConstraintEntry e2 = batchReply.entries().get(2);
    check(e0.oidProduct() == 20001L && e0.buyable() && e0.reasonCode() == 0 && e0.remainQuantity() == 5,
        "0x9F6B entry 0 reports normal product 20001 buyable with remainQty=5");
    check(e1.oidProduct() == 20003L && !e1.buyable() && e1.reasonCode() == 9 && e1.remainQuantity() == 0,
        "0x9F6B entry 1 reports over-limit product 20003 rejected with reason=LIMIT_REACHED");
    check(e2.oidProduct() == 999999L && !e2.buyable() && e2.reasonCode() == 1 && e2.remainQuantity() == 0,
        "0x9F6B entry 2 reports unknown product 999999 rejected with reason=NOT_FOUND");

    // Verify duplicate + direct purchase + off-shelf in a single batch
    DecodedConstraintReply mixedReply =
        decodeConstraintReply(
            dispatchRaw(db, highChar, P12EconomyService.OP_CASHSHOP_CHECK_CONSTRAINT,
                new PacketWriter().u32(4).u32(104000115).u32(20002).u32(20001).u32(20001).toByteArray()));
    check(mixedReply.result() == 0 && mixedReply.entries().size() == 4,
        "0x279C handles direct purchase, off-shelf, and duplicate OIDs");
    check(mixedReply.entries().get(0).buyable() && mixedReply.entries().get(0).oidProduct() == 104000115L,
        "0x9F6B reports official direct_purchase_product 104000115 buyable");
    check(!mixedReply.entries().get(1).buyable() && mixedReply.entries().get(1).reasonCode() == 2,
        "0x9F6B reports off-shelf product 20002 rejected with reason=OFF_SHELF");
    check(mixedReply.entries().get(2).buyable() && mixedReply.entries().get(3).buyable(),
        "0x9F6B preserves duplicate OIDs without dropping items");

    // Verify empty and oversized batch rejection
    DecodedConstraintReply emptyReply =
        decodeConstraintReply(
            dispatchRaw(db, highChar, P12EconomyService.OP_CASHSHOP_CHECK_CONSTRAINT, new byte[0]));
    check(emptyReply.result() == 1 && emptyReply.entries().isEmpty(),
        "0x279C rejects empty list with Result=1 and empty CheckList");
    PacketWriter oversized = new PacketWriter().u32(257);
    for (int i = 0; i < 257; i++) {
      oversized.u32(20001);
    }
    DecodedConstraintReply oversizedReply =
        decodeConstraintReply(
            dispatchRaw(db, highChar, P12EconomyService.OP_CASHSHOP_CHECK_CONSTRAINT, oversized.toByteArray()));
    check(oversizedReply.result() == 1 && oversizedReply.entries().isEmpty(),
        "0x279C rejects oversized batch (>256) with Result=1");

    // Verify zero side effects from all 0x0353 and 0x279C read-only queries
    check(queryLong(db, "SELECT cash_point FROM account WHERE id=2") == cashBefore,
        "0x0353/0x279C leave cash_point unchanged");
    check(queryLong(db, "SELECT sold_count FROM cash_product WHERE oid_product=20001") == soldBefore,
        "0x0353/0x279C leave cash_product.sold_count unchanged");
    check(queryLong(db, "SELECT sold_count FROM direct_purchase_product WHERE oid_product=104000115")
            == directSoldBefore,
        "0x0353/0x279C leave direct_purchase_product.sold_count unchanged");
    check(queryLong(db, "SELECT COUNT(*) FROM cash_purchase_log") == logCountBefore,
        "0x0353/0x279C do not insert cash_purchase_log rows");

    // 4. Purchase interval cooldown (purchase_interval = 7 on official direct product 104100301)
    exec(db, "UPDATE direct_purchase_product SET purchase_interval=7 WHERE oid_product=104100301");
    Map<String, Object> firstBuy =
        dispatch(db, highChar, P12EconomyService.OP_CASHSHOP_ADD_PLAYER_SLOT, new byte[0]);
    check(((Number) firstBuy.get("Result")).intValue() == 0,
        "First purchase of purchase_interval=7 product succeeds");
    Map<String, Object> cooldownPrecheck =
        dispatch(db, highChar, P12EconomyService.OP_CASHSHOP_CHECK_BUYABLE,
            new PacketWriter().u32(104100301).toByteArray());
    check(((Number) cooldownPrecheck.get("Result")).intValue() == 1
            && ((Number) cooldownPrecheck.get("RemainDate")).longValue() == 7L,
        "Immediate 0x0353 after purchase returns cooldown rejection with RemainDate=7");
    Map<String, Object> cooldownRebuy =
        dispatch(db, highChar, P12EconomyService.OP_CASHSHOP_ADD_PLAYER_SLOT, new byte[0]);
    check(((Number) cooldownRebuy.get("Result")).intValue() == 1,
        "Immediate repurchase during purchase_interval cooldown is rejected");
    DecodedConstraintReply cooldownBatch =
        decodeConstraintReply(
            dispatchRaw(db, highChar, P12EconomyService.OP_CASHSHOP_CHECK_CONSTRAINT,
                encodeAllmOidArray(104100301L)));
    check(cooldownBatch.result() == 0
            && !cooldownBatch.entries().get(0).buyable()
            && cooldownBatch.entries().get(0).reasonCode() == 7
            && cooldownBatch.entries().get(0).remainDays() == 7L,
        "0x279C reports cooldown active with reason=7 and remainDays=7");

    String eightDaysAgo =
        LocalDateTime.now(ZoneId.of("Asia/Shanghai"))
            .minusDays(8)
            .format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "UPDATE cash_purchase_log SET at=? WHERE character_id=202 AND product_id='direct_104100301'")) {
      ps.setString(1, eightDaysAgo);
      ps.executeUpdate();
    }
    Map<String, Object> afterCooldownCheck =
        dispatch(db, highChar, P12EconomyService.OP_CASHSHOP_CHECK_BUYABLE,
            new PacketWriter().u32(104100301).toByteArray());
    check(((Number) afterCooldownCheck.get("Result")).intValue() == 0
            && ((Number) afterCooldownCheck.get("RemainDate")).longValue() == 0L,
        "0x0353 returns buyable again after backdating purchase timestamp by 8 days");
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

    // 2. 0xA2CB 5-tier VIP step-up: precheck 0x0353 parity + reject skip-tier, accept sequential 1->2->3->4->5->6
    check(((Number) dispatch(db, carol, P12EconomyService.OP_CASHSHOP_CHECK_BUYABLE,
            new PacketWriter().u32(104100501).toByteArray()).get("Result")).intValue() == 0,
        "0x0353(104100501) allows next VIP step-up (1->2) for Carol");
    check(((Number) dispatch(db, carol, P12EconomyService.OP_CASHSHOP_CHECK_BUYABLE,
            new PacketWriter().u32(104100502).toByteArray()).get("Result")).intValue() == 1,
        "0x0353(104100502) rejects skip-tier VIP step-up (1->3) for Carol");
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
    byte[] heavenOidBody = new PacketWriter().u32((int) OID_HEAVEN_MEMORY).toByteArray();
    check(((Number) dispatch(db, carol, P12EconomyService.OP_CASHSHOP_CHECK_BUYABLE, heavenOidBody)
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
    check(((Number) dispatch(db, carol, P12EconomyService.OP_CASHSHOP_CHECK_BUYABLE, heavenOidBody)
            .get("Result")).intValue() == 0,
        "0x2263 noble membership activates CashShopCatalogPolicy.hasActiveVip");
    check(((Number) dispatch(db, carol, P12EconomyService.OP_CASHSHOP_CHECK_BUYABLE,
            new PacketWriter().u32(105000023).toByteArray()).get("Result")).intValue() == 0,
        "active noble membership 0x0353(105000023) returns buyable=true for renewal stacking");
    check(((Number) dispatch(db, carol, P12EconomyService.OP_CASHSHOP_CHECK_BUYABLE,
            new PacketWriter().u32(104100211).toByteArray()).get("Result")).intValue() == 0,
        "active skill instrument 0x0353(104100211) returns buyable=true for contract stacking");
    check(((Number) dispatch(db, carol, P12EconomyService.OP_CASHSHOP_CHECK_BUYABLE,
            new PacketWriter().u32(104100501).toByteArray()).get("Result")).intValue() == 1,
        "0x0353(104100501) rejects already-owned VIP step-up at step 6");
  }

  private static void verifyOfficialPeriodPackageAndRewardClosure(Path dbPath, Database db)
      throws Exception {
    EmbeddedChannel aliceCh = new EmbeddedChannel();
    EmbeddedChannel charlieCh = new EmbeddedChannel();
    try {
      Session alice = makeChannelSession(101, 1L, "Alice", aliceCh);
      Session charlie = makeChannelSession(105, 5L, "Charlie", charlieCh);
      byte[] heavenBody = new PacketWriter().u32((int) OID_HEAVEN_MEMORY).toByteArray();
      byte[] petBody = new PacketWriter().u32((int) OID_PET_FINANCE).toByteArray();

      // 1. Reject unknown oid, non-period direct purchase oid, and empty body with zero deduction
      long charlieCash0 = queryLong(db, "SELECT cash_point FROM account WHERE id=5");
      check(((Number) dispatch(db, charlie, P12EconomyService.OP_CASHSHOP_PERIOD_PKG,
              new PacketWriter().u32(999999).toByteArray()).get("Result")).intValue() == 1,
          "0x0040 rejects unknown oidProduct");
      check(((Number) dispatch(db, charlie, P12EconomyService.OP_CASHSHOP_PERIOD_PKG,
              new PacketWriter().u32((int) OID_NON_PERIOD_DIRECT).toByteArray()).get("Result")).intValue() == 1,
          "0x0040 rejects non-period direct_purchase_product oidProduct");
      check(((Number) dispatch(db, charlie, P12EconomyService.OP_CASHSHOP_PERIOD_PKG,
              new byte[0]).get("Result")).intValue() == 1,
          "0x0040 rejects empty payload");
      check(queryLong(db, "SELECT cash_point FROM account WHERE id=5") == charlieCash0,
          "rejected 0x0040 purchases deduct zero cash");

      // 2. Unowned character calling 0x3287 gets non-zero 0x7E09 and zero storage rewards
      dispatch(db, charlie, P12EconomyService.OP_CASHSHOP_PERIOD_PKG_REWARD, heavenBody);
      Map<String, Object> unownedS2c = readSingleS2c(charlieCh, S2C_PERIOD_PKG_REWARD_RESULT);
      check(((Number) unownedS2c.get("Result")).intValue() != 0,
          "0x3287 rejects unowned character via S2C 0x7E09");
      check(queryLong(db, "SELECT COUNT(*) FROM character_cash_storage WHERE character_id=105") == 0L,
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

      // 9. Expire quota & repurchase 121008689 -> old unclaimed schedule rows invalidated,
      //    0x3287 only claims latest purchase_id
      String oldPurchaseId = queryString(db,
          "SELECT purchase_id FROM p12_period_package_schedule"
              + " WHERE character_id=101 AND oid_product=121008689 LIMIT 1");
      exec(db, "UPDATE p12_cashshop_quota SET expires_at=1"
          + " WHERE character_id=101 AND quota_key='period_package:121008689'");
      check(((Number) dispatch(db, alice, P12EconomyService.OP_CASHSHOP_PERIOD_PKG, petBody)
              .get("Result")).intValue() == 0,
          "0x0040 repurchase succeeds after period package expiry");
      check(queryLong(db, "SELECT COUNT(*) FROM p12_period_package_schedule"
              + " WHERE purchase_id=? AND claimed_at IS NULL", oldPurchaseId) == 0L,
          "0x0040 marks old purchase_id unclaimed rows expired (claimed_at=-1)");
      check(queryLong(db, "SELECT COUNT(*) FROM p12_period_package_schedule"
              + " WHERE purchase_id=? AND claimed_at=-1", oldPurchaseId) == 14L,
          "0x0040 marks all 14 old unclaimed rows with claimed_at=-1");
      String newPurchaseId = queryString(db,
          "SELECT purchase_id FROM p12_period_package_schedule"
              + " WHERE character_id=101 AND oid_product=121008689"
              + " ORDER BY created_at DESC, id DESC LIMIT 1");
      check(!newPurchaseId.equals(oldPurchaseId), "repurchase generated a new purchase_id");
      dispatch(db, alice, P12EconomyService.OP_CASHSHOP_PERIOD_PKG_REWARD, petBody);
      Map<String, Object> repurchasedClaim = readSingleS2c(aliceCh, S2C_PERIOD_PKG_REWARD_RESULT);
      check(((Number) repurchasedClaim.get("Result")).intValue() == 0,
          "0x3287 after repurchase succeeds via S2C 0x7E09 Result=0");
      check(queryLong(db, "SELECT COUNT(*) FROM p12_period_package_schedule"
              + " WHERE purchase_id=? AND period_index=1 AND claimed_at > 0", newPurchaseId) == 1L,
          "0x3287 claimed period 1 of latest purchase_id");
      check(queryLong(db, "SELECT COUNT(*) FROM p12_period_package_schedule"
              + " WHERE purchase_id=? AND claimed_at > 0", oldPurchaseId) == 0L,
          "old purchase_id was never claimed after repurchase");

      // 10. Direct isolation check: even if old_purchase_1 has claimed_at IS NULL alongside new_purchase_2,
      //     0x3287 must only claim new_purchase_2
      long nowMs = System.currentTimeMillis();
      long futureExp = nowMs + 7L * 86_400_000L;
      exec(db, "INSERT OR REPLACE INTO p12_cashshop_entitlement(character_id,product_key,quantity,expires_at,updated_at)"
          + " VALUES(105,'period_package:121008436',2," + futureExp + "," + nowMs + ")");
      exec(db, "INSERT INTO p12_period_package_schedule(purchase_id,account_id,character_id,oid_product,"
          + "period_index,unlock_day,reward_spec,claimed_at,created_at) VALUES"
          + "('old_purchase_1',5,105,121008436,1,'" + today + "','CASH_STORAGE:period_pkg_fuse_sub:1',NULL,1000),"
          + "('new_purchase_2',5,105,121008436,1,'" + today + "','CASH_STORAGE:period_pkg_fuse_sub:1',NULL,2000)");
      dispatch(db, charlie, P12EconomyService.OP_CASHSHOP_PERIOD_PKG_REWARD,
          new PacketWriter().u32(121008436).toByteArray());
      Map<String, Object> isoClaim = readSingleS2c(charlieCh, S2C_PERIOD_PKG_REWARD_RESULT);
      check(((Number) isoClaim.get("Result")).intValue() == 0,
          "0x3287 claims new_purchase_2 when old_purchase_1 has unclaimed row");
      check(queryLong(db, "SELECT COUNT(*) FROM p12_period_package_schedule"
              + " WHERE purchase_id='new_purchase_2' AND claimed_at > 0") == 1L,
          "new_purchase_2 period 1 was claimed");
      check(queryLong(db, "SELECT COUNT(*) FROM p12_period_package_schedule"
              + " WHERE purchase_id='old_purchase_1' AND claimed_at IS NULL") == 1L,
          "old_purchase_1 remained unclaimed and isolated");
    } finally {
      aliceCh.finishAndReleaseAll();
      charlieCh.finishAndReleaseAll();
    }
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
      check(queryLong(db, "SELECT COUNT(*) FROM economy_cash_double_entry_journal"
              + " WHERE source_account='system:p12_cashshop_rebate' AND sink_account='account:3'"
              + " AND asset_type='CASH' AND reason_opcode=?",
              P12EconomyService.OP_CASHSHOP_POINT_REFUND_LIST) == 2L,
          "0x1BAD rebate claim wrote 2 double-entry journal rows from system:p12_cashshop_rebate");
      check(queryLong(db, "SELECT count(*) FROM (SELECT tx_id,pair_no FROM economy_cash_double_entry_journal"
              + " GROUP BY tx_id,pair_no HAVING count(*)<>2 OR sum(delta_amount)<>0)") == 0L,
          "rebate DB cash double-entry journal pairs strictly balanced");
    } finally {
      P12WaveRouter.shutdownBatchEngine(db);
      P12EconomyService.clearArbitrageCache(db);
      db.close();
      Files.deleteIfExists(rebateDbPath);
      Files.deleteIfExists(Path.of(rebateDbPath + "-wal"));
      Files.deleteIfExists(Path.of(rebateDbPath + "-shm"));
    }
  }

  private static void seedExtendedClosureSchema(Database db) throws Exception {
    exec(db, "ALTER TABLE cash_product ADD COLUMN is_refundable INTEGER NOT NULL DEFAULT 0");
    exec(db, "ALTER TABLE cash_product ADD COLUMN category_id INTEGER NOT NULL DEFAULT 0");
    exec(db, "ALTER TABLE cash_product ADD COLUMN featured INTEGER NOT NULL DEFAULT 0");
    exec(db, "ALTER TABLE cash_product ADD COLUMN product_name TEXT DEFAULT ''");
    exec(db, "ALTER TABLE cash_product ADD COLUMN item_count INTEGER NOT NULL DEFAULT 1");
    exec(db, "ALTER TABLE cash_product ADD COLUMN expire_product INTEGER NOT NULL DEFAULT 0");
    exec(db, "ALTER TABLE character_cash_storage ADD COLUMN expire_at TEXT DEFAULT ''");
    exec(db, "INSERT OR REPLACE INTO direct_purchase_product"
        + "(oid_product,product_id,product_name,price,discount_price,is_cash_usable) VALUES"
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
    exec(db, "INSERT INTO cash_purchase_log(id,account_id,character_id,product_id,price_point,"
        + "cash_point_after,result) VALUES"
        + "(9501,1,101,'CN_Avatar_01',900,10000,'OK'),"
        + "(9502,1,101,'CN_Avatar_01',900,10000,'OK'),"
        + "(9503,1,101,'CN_Consumable_01',600,10000,'OK')");
    exec(db, "INSERT INTO character_cash_storage(id,character_id,item_row_id,product_id,status,tab,stack_count,purchase_log_id)"
        + " VALUES"
        + "(501,101,1,'CN_Avatar_01','STORED','PURCHASE',1,9501),"
        + "(502,101,1,'CN_Avatar_01','CLAIMED','PURCHASE',1,9502),"
        + "(503,101,1,'CN_Consumable_01','STORED','PURCHASE',5,9503)");
    exec(db, "CREATE TABLE IF NOT EXISTS cash_purchase_order_meta("
        + "storage_id INTEGER PRIMARY KEY, purchase_log_id INTEGER NOT NULL UNIQUE,"
        + " account_id INTEGER NOT NULL, character_id INTEGER NOT NULL,"
        + " product_id TEXT NOT NULL, price_point INTEGER NOT NULL,"
        + " cash_cost INTEGER NOT NULL DEFAULT 0, bound_cost INTEGER NOT NULL DEFAULT 0,"
        + " refunded_at TEXT)");
    exec(db, "INSERT INTO cash_purchase_order_meta("
        + "storage_id,purchase_log_id,account_id,character_id,product_id,price_point,cash_cost,bound_cost)"
        + " VALUES"
        + "(501,9501,1,101,'CN_Avatar_01',900,900,0),"
        + "(502,9502,1,101,'CN_Avatar_01',900,900,0),"
        + "(503,9503,1,101,'CN_Consumable_01',600,600,0)");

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
        dispatchRawBody(db, alice, P12EconomyService.OP_CASHSHOP_HOT_LIST,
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
    byte[] mainRaw = dispatchRawBody(db, alice, P12EconomyService.OP_CASHSHOP_MAIN_HOT_LIST, new byte[0]);
    PacketReader mainReader = new PacketReader(mainRaw);
    long mainOnPage = mainReader.u32();
    int mainResult = (int) mainReader.u32();
    List<CashProductCodec.Element> mainProducts = decodeProductArray(mainRaw, 8, 7344, null);
    check(mainResult == 0 && mainOnPage > 0 && mainProducts.size() == mainOnPage,
        "0x8A49 returns Result=0, OnPageProductCount>0 and non-empty ProductList");

    // 0xF2AC RequestRealtimeHotList
    byte[] rtRaw = dispatchRawBody(db, alice, P12EconomyService.OP_CASHSHOP_REALTIME_HOT_LIST, new byte[0]);
    int rtResult = (int) new PacketReader(rtRaw).u32();
    List<CashProductCodec.Element> rtProducts = decodeProductArray(rtRaw, 4, 7344, null);
    check(rtResult == 0 && !rtProducts.isEmpty(),
        "0xF2AC returns Result=0 and non-empty realtime ProductList");

    // 0x40FF RequestProductInfo (on-shelf promotion product 20001)
    byte[] detailRaw =
        dispatchRawBody(db, alice, P12EconomyService.OP_CASHSHOP_PRODUCT_INFO,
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

    // 0x4B54 RequestDiscountCouponProductList (no held coupons -> empty list)
    byte[] emptyCouponListRaw =
        dispatchRawBody(db, alice, P12EconomyService.OP_CASHSHOP_DISCOUNT_COUPON_LIST, new byte[0]);
    int emptyClResult = (int) new PacketReader(emptyCouponListRaw).u32();
    int[] afterEmptyCl = new int[1];
    List<CashProductCodec.Element> emptyClProducts =
        decodeProductArray(emptyCouponListRaw, 4, 7344, afterEmptyCl);
    PacketReader emptyTail = new PacketReader(emptyCouponListRaw);
    emptyTail.bytes(afterEmptyCl[0]);
    long emptyTotalCount = emptyTail.u32();
    check(emptyClResult == 0 && emptyClProducts.isEmpty() && emptyTotalCount == 0L,
        "0x4B54 returns empty ProductList and TotalCount=0 when character holds no valid coupon");

    // 0xE700 RequestUseDiscountCoupon
    check(((Number) dispatch(db, alice, P12EconomyService.OP_CASHSHOP_USE_COUPON,
            new PacketWriter().u32(777).u32(20001).toByteArray()).get("Result")).intValue() == 1,
        "0xE700 rejects when coupon does not exist");
    long futureMs = System.currentTimeMillis() + 86_400_000L;
    long pastMs = System.currentTimeMillis() - 60_000L;
    exec(db, "INSERT INTO p12_cashshop_coupon(coupon_id,character_id,target_oid_product,"
        + "discount_rate,expires_at,status) VALUES"
        + "(701,101,20001,20," + futureMs + ",'AVAILABLE'),"
        + "(702,101,20002,20," + pastMs + ",'AVAILABLE'),"
        + "(703,102,20002,20," + futureMs + ",'AVAILABLE')");

    // 0x4B54 with valid coupon 701 (for 20001) + expired 702 + other char 703 -> only 20001 returned
    byte[] couponListRaw =
        dispatchRawBody(db, alice, P12EconomyService.OP_CASHSHOP_DISCOUNT_COUPON_LIST, new byte[0]);
    int clResult = (int) new PacketReader(couponListRaw).u32();
    int[] afterCl = new int[1];
    List<CashProductCodec.Element> clProducts = decodeProductArray(couponListRaw, 4, 7344, afterCl);
    PacketReader tail = new PacketReader(couponListRaw);
    tail.bytes(afterCl[0]);
    long totalCount = tail.u32();
    check(clResult == 0 && clProducts.size() == 1 && clProducts.get(0).oidProduct == 20001L
            && totalCount == 1L,
        "0x4B54 returns only visible products matching character held valid coupons");

    long aliceCashBeforeCoupon = queryLong(db, "SELECT cash_point FROM account WHERE id=1");
    long avatarStorageBefore = queryLong(db, "SELECT COUNT(*) FROM character_cash_storage"
        + " WHERE character_id=101 AND product_id='CN_Avatar_01' AND status='STORED'");
    check(((Number) dispatch(db, alice, P12EconomyService.OP_CASHSHOP_USE_COUPON,
            new PacketWriter().u32(702).u32(20002).toByteArray()).get("Result")).intValue() == 1,
        "0xE700 rejects expired coupon");
    check(((Number) dispatch(db, alice, P12EconomyService.OP_CASHSHOP_USE_COUPON,
            new PacketWriter().u32(701).u32(20002).toByteArray()).get("Result")).intValue() == 1,
        "0xE700 rejects mismatched product coupon");
    check(queryLong(db, "SELECT cash_point FROM account WHERE id=1") == aliceCashBeforeCoupon,
        "rejected 0xE700 leaves cash_point unchanged");

    // Valid coupon 701: 20001 effective price 900, discount_rate=20 -> pays 720 and delivers to storage
    check(((Number) dispatch(db, alice, P12EconomyService.OP_CASHSHOP_USE_COUPON,
            new PacketWriter().u32(701).u32(20001).toByteArray()).get("Result")).intValue() == 0,
        "0xE700 consumes valid held coupon");
    check("USED".equals(queryString(db, "SELECT status FROM p12_cashshop_coupon WHERE coupon_id=701")),
        "0xE700 marks coupon USED in DB");
    check(queryLong(db, "SELECT cash_point FROM account WHERE id=1") == aliceCashBeforeCoupon - 720L,
        "0xE700 deducts exact discounted cash price (900 * 80% = 720)");
    check(queryLong(db, "SELECT COUNT(*) FROM character_cash_storage"
            + " WHERE character_id=101 AND product_id='CN_Avatar_01' AND status='STORED'")
            == avatarStorageBefore + 1L,
        "0xE700 delivers target product into character_cash_storage");
    check(((Number) dispatch(db, alice, P12EconomyService.OP_CASHSHOP_USE_COUPON,
            new PacketWriter().u32(701).u32(20001).toByteArray()).get("Result")).intValue() == 1,
        "0xE700 rejects replay of consumed coupon");

    // After consuming 701, 0x4B54 returns empty list again
    byte[] postUseRaw =
        dispatchRawBody(db, alice, P12EconomyService.OP_CASHSHOP_DISCOUNT_COUPON_LIST, new byte[0]);
    List<CashProductCodec.Element> postUseProducts = decodeProductArray(postUseRaw, 4, 7344, null);
    check(postUseProducts.isEmpty(), "0x4B54 returns empty list after last valid coupon is consumed");

    // 100% discount coupon enforces minimum 1 cash point floor (no zero-cost purchase)
    exec(db, "INSERT INTO p12_cashshop_coupon(coupon_id,character_id,target_oid_product,"
        + "discount_rate,expires_at,status) VALUES"
        + "(704,101,20002,100," + futureMs + ",'AVAILABLE'),"
        + "(705,101,20001,20," + futureMs + ",'AVAILABLE')");
    long cashBeforeFloor = queryLong(db, "SELECT cash_point FROM account WHERE id=1");
    long consumeStorageBefore = queryLong(db, "SELECT COUNT(*) FROM character_cash_storage"
        + " WHERE character_id=101 AND product_id='CN_Consumable_01' AND status='STORED'");
    check(((Number) dispatch(db, alice, P12EconomyService.OP_CASHSHOP_USE_COUPON,
            new PacketWriter().u32(704).u32(20002).toByteArray()).get("Result")).intValue() == 0,
        "0xE700 100% discount coupon succeeds with 1-cash floor");
    check(queryLong(db, "SELECT cash_point FROM account WHERE id=1") == cashBeforeFloor - 1L,
        "0xE700 enforces minimum 1 cash point floor (no 0-cost purchase)");
    check(queryLong(db, "SELECT COUNT(*) FROM character_cash_storage"
            + " WHERE character_id=101 AND product_id='CN_Consumable_01' AND status='STORED'")
            == consumeStorageBefore + 1L,
        "0xE700 delivers consumable product into character_cash_storage");

    // Insufficient balance rolls back coupon use atomically
    exec(db, "UPDATE account SET cash_point=100 WHERE id=1");
    long avatarStorageBeforePoor = queryLong(db, "SELECT COUNT(*) FROM character_cash_storage"
        + " WHERE character_id=101 AND product_id='CN_Avatar_01' AND status='STORED'");
    check(((Number) dispatch(db, alice, P12EconomyService.OP_CASHSHOP_USE_COUPON,
            new PacketWriter().u32(705).u32(20001).toByteArray()).get("Result")).intValue() == 1,
        "0xE700 rejects when cash_point is below discounted price");
    check("AVAILABLE".equals(queryString(db, "SELECT status FROM p12_cashshop_coupon WHERE coupon_id=705")),
        "0xE700 insufficient balance preserves coupon AVAILABLE status");
    check(queryLong(db, "SELECT cash_point FROM account WHERE id=1") == 100L,
        "0xE700 insufficient balance leaves cash_point untouched");
    check(queryLong(db, "SELECT COUNT(*) FROM character_cash_storage"
            + " WHERE character_id=101 AND product_id='CN_Avatar_01' AND status='STORED'")
            == avatarStorageBeforePoor,
        "0xE700 insufficient balance grants zero storage items");

    // 0x762E RequestDeleteExpiredEventProductList
    exec(db, "INSERT INTO character_cash_storage(id,character_id,item_row_id,product_id,status,tab,expire_at)"
        + " VALUES"
        + "(601,101,1,'CN_Event_01','STORED','EVENT','" + pastMs + "'),"
        + "(602,101,1,'CN_Event_01','STORED','EVENT','" + futureMs + "'),"
        + "(603,101,1,'CN_Avatar_01','STORED','PURCHASE','" + pastMs + "')");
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
    // Unimplemented CashShopSystem route must fail closed with Result=1
    Map<String, Object> unimplOv = new LinkedHashMap<>();
    unimplOv.put("Result", 0);
    P12EconomyService.handleWave2(dao, 101, alice, "CashShopSystem", new Packet(0xFFFF, new byte[0]), unimplOv);
    check(((Number) unimplOv.get("Result")).intValue() == 1,
        "unimplemented CashShopSystem route fails closed with Result=1");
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
      exec(db, "CREATE TABLE character_cash_storage(id INTEGER PRIMARY KEY AUTOINCREMENT,"
          + " character_id INTEGER NOT NULL, item_row_id INTEGER NOT NULL, item_id TEXT,"
          + " product_id TEXT, status TEXT NOT NULL DEFAULT 'STORED',"
          + " purchased_at TEXT DEFAULT CURRENT_TIMESTAMP, claimed_at TEXT,"
          + " tab TEXT NOT NULL DEFAULT 'PURCHASE', slot_index INTEGER NOT NULL DEFAULT -1,"
          + " stack_count INTEGER NOT NULL DEFAULT 1)");
      exec(db, "CREATE TABLE cash_product(product_id TEXT PRIMARY KEY, oid_product INTEGER,"
          + " price_point INTEGER NOT NULL DEFAULT 0, discount_price INTEGER NOT NULL DEFAULT 0,"
          + " is_cash_usable INTEGER NOT NULL DEFAULT 1, is_gold_usable INTEGER NOT NULL DEFAULT 0,"
          + " on_shelf INTEGER NOT NULL DEFAULT 1)");
      exec(db, "INSERT INTO cash_product(product_id,oid_product,price_point,on_shelf) VALUES"
          + "('intrusion_cand_1',90001,500,1),('intrusion_cand_2',90002,600,1),"
          + "('intrusion_cand_3',90003,700,1),('intrusion_cand_4',90004,800,1),"
          + "('intrusion_cand_5',90005,900,1),('intrusion_cand_6',90006,1000,1),"
          + "('intrusion_cand_7',90007,1100,1),('intrusion_cand_8',90008,1200,1)");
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
              && queryLong(db, "SELECT cash_point FROM account WHERE id=1") == 81862L,
          "direct 0x2184 intrusion renew #1 is official free tier (debits 0)");
      check(((Number) dispatch(db, alice, P12EconomyService.OP_CASHSHOP_RENEW_INTRUSION, new byte[0])
              .get("Result")).intValue() == 0
              && queryLong(db, "SELECT cash_point FROM account WHERE id=1") == 81762L,
          "direct 0x2184 intrusion renew #2 debits 100");
      check(((Number) dispatch(db, alice, P12EconomyService.OP_CASHSHOP_PERIOD_PKG,
              new PacketWriter().u32((int) OID_HEAVEN_MEMORY).toByteArray()).get("Result")).intValue() == 0
              && queryLong(db, "SELECT cash_point FROM account WHERE id=1") == 75962L,
          "direct 0x0040 official period package 121008446 debits 5800");
      // 0xE0E9 must reject period package OID and fail-closed when direct_purchase_package has no items
      check("PAYMENT_REQUIRED".equals(dispatch(db, alice, P12EconomyService.OP_CASHSHOP_BUY_CUSTOM,
              new PacketWriter().u32((int) OID_HEAVEN_MEMORY).toByteArray()).get("Result"))
              && queryLong(db, "SELECT cash_point FROM account WHERE id=1") == 75962L,
          "0xE0E9 rejects period package OID 121008446 without deducting cash");
      check("PAYMENT_REQUIRED".equals(dispatch(db, alice, P12EconomyService.OP_CASHSHOP_BUY_CUSTOM,
              new PacketWriter().u32(121003953).toByteArray()).get("Result"))
              && queryLong(db, "SELECT cash_point FROM account WHERE id=1") == 75962L
              && queryLong(db, "SELECT COUNT(*) FROM character_cash_storage WHERE character_id=201") == 0L,
          "0xE0E9 fails closed without deducting cash when direct_purchase_package has no items");
      exec(db, "INSERT INTO direct_purchase_package(parent_oid_product,ordinal,oid_product,"
          + "product_id,product_name,grade,expire_product,item_count) VALUES"
          + "(121003953,0,501,'CN_Custom_Sub_01','冒险家礼包子项1','RARE',0,1),"
          + "(121003953,1,502,'CN_Custom_Sub_02','冒险家礼包子项2','RARE',0,5),"
          + "(121003953,2,503,'CN_Custom_Sub_03','冒险家礼包子项3','EPIC',0,2)");
      check("OK".equals(dispatch(db, alice, P12EconomyService.OP_CASHSHOP_BUY_CUSTOM,
              new PacketWriter().u32(121003953).toByteArray()).get("Result"))
              && queryLong(db, "SELECT cash_point FROM account WHERE id=1") == 62162L,
          "direct 0xE0E9 custom package 121003953 debits discount 13800");
      check(queryLong(db, "SELECT COUNT(*) FROM character_cash_storage"
              + " WHERE character_id=201 AND product_id='custom_package:121003953' AND status='STORED'") == 3L,
          "direct 0xE0E9 delivers all 3 direct_purchase_package items into character_cash_storage");
      check(queryLong(db, "SELECT SUM(stack_count) FROM character_cash_storage"
              + " WHERE character_id=201 AND product_id='custom_package:121003953'") == 8L,
          "direct 0xE0E9 preserves exact item_count (1+5+2=8) in character_cash_storage");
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

  private static void verifyGachaResetCatalogGuardStockAndLedger(Path dir) throws Exception {
    Path dbPath = dir.resolve("gacha_reset_guard_ledger.db");
    Database db = new Database(dbPath.toString());
    try {
      exec(db, "CREATE TABLE account(id INTEGER PRIMARY KEY, login TEXT UNIQUE,"
          + " cash_point INTEGER NOT NULL DEFAULT 0, banned INTEGER NOT NULL DEFAULT 0)");
      exec(db, "CREATE TABLE game_character(id INTEGER PRIMARY KEY, account_id INTEGER,"
          + " name TEXT, class_id INTEGER NOT NULL DEFAULT 1, gold INTEGER NOT NULL DEFAULT 0,"
          + " dia INTEGER NOT NULL DEFAULT 0, delete_at TEXT, updated_at TEXT)");
      exec(db, "CREATE TABLE cash_purchase_log(id INTEGER PRIMARY KEY AUTOINCREMENT,"
          + " account_id INTEGER, character_id INTEGER, product_id TEXT,"
          + " price_point INTEGER, cash_point_after INTEGER, result TEXT,"
          + " created_at TEXT DEFAULT CURRENT_TIMESTAMP)");
      exec(db, "CREATE TABLE direct_purchase_product(oid_product INTEGER PRIMARY KEY,"
          + " product_id TEXT, price INTEGER, discount_price INTEGER, is_cash_usable INTEGER,"
          + " is_gold_usable INTEGER DEFAULT 0, usable_class INTEGER DEFAULT 0,"
          + " is_buyable_vip INTEGER DEFAULT 0, sale_period_start TEXT DEFAULT '',"
          + " sale_period_end TEXT DEFAULT '', sale_period_micros INTEGER DEFAULT 0,"
          + " limit_week TEXT DEFAULT '', limit_time TEXT DEFAULT '',"
          + " purchase_limit INTEGER DEFAULT 0, account_max_quantity INTEGER DEFAULT 0,"
          + " purchase_interval INTEGER DEFAULT 0, limit_product_count INTEGER DEFAULT 0,"
          + " sold_count INTEGER DEFAULT 0, enabled INTEGER DEFAULT 1)");
      exec(db, "INSERT INTO account VALUES(1,'GachaGuardAlice',2000,0)");
      exec(db, "INSERT INTO game_character VALUES(501,1,'GachaGuardAlice',1,10000,500,NULL,'now')");
      exec(db, "INSERT INTO direct_purchase_product(oid_product,product_id,price,discount_price,"
          + "is_cash_usable,is_gold_usable,limit_product_count,sold_count,enabled) VALUES"
          + "(104100901,'#direct#',500,500,1,0,2,0,0),"
          + "(104100902,'#direct#',1000,1000,0,1,0,0,1)");

      P12WaveStateDao dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
      Session alice = makeSession(501, 1L, "GachaGuardAlice");
      byte[] tier1Req = new PacketWriter().u32(104100901).toByteArray();
      byte[] tier2Req = new PacketWriter().u32(104100902).toByteArray();

      // 1. 下架反例：enabled = 0
      check(dispatchWave2Result(dao, alice, P12EconomyService.OP_CASHSHOP_RESET_GACHA_BOARD, tier1Req) == 1,
          "0x8A88 拒绝已下架(enabled=0)扭蛋重置档位");
      check(queryLong(db, "SELECT cash_point FROM account WHERE id=1") == 2000L,
          "0x8A88 下架拦截不扣点券");
      check(queryLong(db, "SELECT COALESCE(MAX(reset_count),0) FROM p12_gacha_board WHERE character_id=501") == 0L,
          "0x8A88 下架拦截不刷新扭蛋盘");

      // 2. 档期反例：sale_period_micros 为过去时间
      long expiredMicros = RoleProtocolDefaults.micros(LocalDateTime.now(SERVER_ZONE).minusHours(1));
      exec(db, "UPDATE direct_purchase_product SET enabled=1, sale_period_micros="
          + expiredMicros + " WHERE oid_product=104100901");
      check(dispatchWave2Result(dao, alice, P12EconomyService.OP_CASHSHOP_RESET_GACHA_BOARD, tier1Req) == 1,
          "0x8A88 拒绝过期档期(sale_period_micros)扭蛋重置档位");
      check(queryLong(db, "SELECT cash_point FROM account WHERE id=1") == 2000L,
          "0x8A88 过期档期拦截不扣点券");

      // 3. 限量反例：limit_product_count = 1, sold_count = 1
      exec(db, "UPDATE direct_purchase_product SET sale_period_micros=0,"
          + " limit_product_count=1, sold_count=1 WHERE oid_product=104100901");
      check(dispatchWave2Result(dao, alice, P12EconomyService.OP_CASHSHOP_RESET_GACHA_BOARD, tier1Req) == 1,
          "0x8A88 拒绝售罄(limit_product_count=1,sold_count=1)扭蛋重置档位");
      check(queryLong(db, "SELECT cash_point FROM account WHERE id=1") == 2000L,
          "0x8A88 售罄拦截不扣点券");

      // 4. 非点券反例：is_cash_usable = 0, is_gold_usable = 1
      check(dispatchWave2Result(dao, alice, P12EconomyService.OP_CASHSHOP_RESET_GACHA_BOARD, tier2Req) == 1,
          "0x8A88 拒绝非点券支付档位");
      check(queryLong(db, "SELECT cash_point FROM account WHERE id=1") == 2000L,
          "0x8A88 非点券拦截不扣点券");

      // 5. 正例与账本核验：启售且有库存
      exec(db, "UPDATE direct_purchase_product SET limit_product_count=2, sold_count=0,"
          + " account_max_quantity=1 WHERE oid_product=104100901");
      check(dispatchWave2Result(dao, alice, P12EconomyService.OP_CASHSHOP_RESET_GACHA_BOARD, tier1Req) == 0,
          "0x8A88 启售有库存档位重置成功");
      check(queryLong(db, "SELECT cash_point FROM account WHERE id=1") == 1500L,
          "0x8A88 正常重置扣除 500 点券");
      check(queryLong(db, "SELECT reset_count FROM p12_gacha_board WHERE character_id=501") == 1L,
          "0x8A88 正常重置刷新扭蛋盘 reset_count=1");
      check(queryLong(db, "SELECT sold_count FROM direct_purchase_product WHERE oid_product=104100901") == 1L,
          "0x8A88 正常重置递增 direct_purchase_product.sold_count=1");
      check(queryLong(db, "SELECT COUNT(*) FROM cash_purchase_log WHERE account_id=1"
              + " AND character_id=501 AND product_id='direct_104100901'"
              + " AND price_point=500 AND result='OK'") == 1L,
          "0x8A88 购买流水写入归一化 product_id=direct_104100901");
      if (org.jfzr.economy.zenith.UnifiedGameLedgerRepository.enabled()) {
        check(queryLong(db, "SELECT COUNT(*) FROM economy_cash_double_entry_journal"
                + " WHERE reason_opcode=? AND source_account='account:1'"
                + " AND sink_account='system:p12_cashshop' AND asset_type='CASH'"
                + " AND delta_amount=-500 AND balance_after=1500 AND side=-1",
                P12EconomyService.OP_CASHSHOP_RESET_GACHA_BOARD) == 1L,
            "0x8A88 写入 CashPointJournal 点券消耗借方分录(-500)");
        check(queryLong(db, "SELECT COUNT(*) FROM economy_cash_double_entry_journal"
                + " WHERE reason_opcode=? AND source_account='account:1'"
                + " AND sink_account='system:p12_cashshop' AND asset_type='CASH'"
                + " AND delta_amount=500 AND side=1",
                P12EconomyService.OP_CASHSHOP_RESET_GACHA_BOARD) == 1L,
            "0x8A88 写入 CashPointJournal 点券消耗贷方分录(+500)");
      }

      // 6. 账号限购键一致性反例：account_max_quantity=1 已购 1 次，再次重置必须被拦截
      check(dispatchWave2Result(dao, alice, P12EconomyService.OP_CASHSHOP_RESET_GACHA_BOARD, tier1Req) == 1,
          "0x8A88 复用 direct_104100901 统计拦截超账号限购重置");
      check(queryLong(db, "SELECT cash_point FROM account WHERE id=1") == 1500L,
          "0x8A88 账号限购拦截不扣点券");
      check(queryLong(db, "SELECT sold_count FROM direct_purchase_product WHERE oid_product=104100901") == 1L,
          "0x8A88 账号限购拦截不递增 sold_count");
    } finally {
      P12WaveRouter.shutdownBatchEngine(db);
      P12EconomyService.clearArbitrageCache(db);
      db.close();
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(Path.of(dbPath + "-wal"));
      Files.deleteIfExists(Path.of(dbPath + "-shm"));
    }
  }

  private static void verifyDirectOfferUnifiedFailClosedGuards(Path dir) throws Exception {
    Path dbPath = dir.resolve("direct_offer_unified_guards.db");
    Database db = new Database(dbPath.toString());
    try {
      seedUnifiedDirectGuardDb(db);
      P12WaveStateDao dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
      Session alice = makeSession(501, 1L, "DirectGuardAlice");
      verifyDirectGuardExpiredMicrosAndSoldOut(db, dao, alice);
      verifyDirectGuardInvalidDiscountAndHappyPath(db, dao, alice);
    } finally {
      P12WaveRouter.shutdownBatchEngine(db);
      P12EconomyService.clearArbitrageCache(db);
      db.close();
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(Path.of(dbPath + "-wal"));
      Files.deleteIfExists(Path.of(dbPath + "-shm"));
    }
  }

  private static int dispatchWave2Result(
      P12WaveStateDao dao, Session actor, int opcode, byte[] body) {
    Map<String, Object> overrides = new LinkedHashMap<>();
    P12EconomyService.handleWave2(
        dao, actor.characterId(), actor, "CashShopSystem", new Packet(opcode, body), overrides);
    return ((Number) overrides.get("Result")).intValue();
  }

  private static Map<String, Object> callDirectWave2(
      P12WaveStateDao dao, Session actor, int opcode, long oidProduct) {
    byte[] body = oidProduct > 0L ? new PacketWriter().u32((int) oidProduct).toByteArray() : new byte[0];
    Map<String, Object> out = new LinkedHashMap<>();
    P12EconomyService.handleWave2(dao, actor.characterId(), actor, "CashShopSystem", new Packet(opcode, body), out);
    return out;
  }

  private static void seedUnifiedDirectGuardDb(Database db) throws Exception {
    exec(db, "CREATE TABLE account(id INTEGER PRIMARY KEY, login TEXT UNIQUE,"
        + " cash_point INTEGER NOT NULL DEFAULT 0, banned INTEGER NOT NULL DEFAULT 0)");
    exec(db, "CREATE TABLE account_vip(account_id INTEGER PRIMARY KEY,"
        + " vip_step INTEGER NOT NULL DEFAULT 1, membership_expire TEXT DEFAULT '')");
    exec(db, "CREATE TABLE game_character(id INTEGER PRIMARY KEY, account_id INTEGER,"
        + " name TEXT, class_id INTEGER NOT NULL DEFAULT 1, level INTEGER NOT NULL DEFAULT 60,"
        + " gold INTEGER NOT NULL DEFAULT 0, dia INTEGER NOT NULL DEFAULT 0,"
        + " delete_at TEXT, updated_at TEXT)");
    exec(db, "CREATE TABLE cash_product(product_id TEXT PRIMARY KEY, oid_product INTEGER,"
        + " category TEXT DEFAULT '', price_point INTEGER, discount_price INTEGER DEFAULT 0,"
        + " on_shelf INTEGER, is_cash_usable INTEGER, is_gold_usable INTEGER DEFAULT 0)");
    exec(db, "CREATE TABLE cash_purchase_log(id INTEGER PRIMARY KEY AUTOINCREMENT,"
        + " account_id INTEGER, character_id INTEGER, product_id TEXT,"
        + " price_point INTEGER, cash_point_after INTEGER, result TEXT)");
    exec(db, "CREATE TABLE direct_purchase_product(oid_product INTEGER PRIMARY KEY,"
        + " product_id TEXT NOT NULL, product_name TEXT NOT NULL, price INTEGER NOT NULL,"
        + " discount_price INTEGER NOT NULL DEFAULT 0, is_cash_usable INTEGER NOT NULL DEFAULT 1,"
        + " is_gold_usable INTEGER NOT NULL DEFAULT 0, usable_class INTEGER NOT NULL DEFAULT 0,"
        + " min_level INTEGER NOT NULL DEFAULT 0, max_level INTEGER NOT NULL DEFAULT 0,"
        + " is_buyable_vip INTEGER NOT NULL DEFAULT 0, sale_period_start TEXT NOT NULL DEFAULT '',"
        + " sale_period_end TEXT NOT NULL DEFAULT '', sale_period_micros INTEGER NOT NULL DEFAULT 0,"
        + " limit_week TEXT NOT NULL DEFAULT '', limit_time TEXT NOT NULL DEFAULT '',"
        + " purchase_limit INTEGER NOT NULL DEFAULT 0, account_max_quantity INTEGER NOT NULL DEFAULT 0,"
        + " purchase_interval INTEGER NOT NULL DEFAULT 0, limit_product_count INTEGER NOT NULL DEFAULT 0,"
        + " sold_count INTEGER NOT NULL DEFAULT 0, enabled INTEGER NOT NULL DEFAULT 1)");
    exec(db, "CREATE TABLE direct_purchase_relation(parent_oid_product INTEGER NOT NULL,"
        + " ordinal INTEGER NOT NULL, oid_product INTEGER NOT NULL, product_id TEXT NOT NULL,"
        + " product_name TEXT NOT NULL, expire_product INTEGER NOT NULL DEFAULT 0,"
        + " item_count INTEGER NOT NULL DEFAULT 1, price INTEGER NOT NULL,"
        + " discount_price INTEGER NOT NULL DEFAULT 0, discount_rate INTEGER NOT NULL DEFAULT 0,"
        + " PRIMARY KEY(parent_oid_product, ordinal))");
    exec(db, "INSERT INTO account VALUES(1,'DirectGuardAlice',100000,0)");
    exec(db, "INSERT INTO game_character VALUES(501,1,'DirectGuardAlice',1,60,10000,500,NULL,'now')");
    for (int i = 1; i <= 8; i++) {
      exec(db, "INSERT INTO cash_product VALUES('guard_cand_" + i + "'," + (91000 + i)
          + ",'GENERAL'," + (100 * i) + ",0,1,1,0)");
    }
    exec(db, "INSERT INTO direct_purchase_product(oid_product,product_id,product_name,price,"
        + "discount_price,is_cash_usable,enabled) VALUES"
        + "(105000023,'CN_Membership30days_01_Bind','疾风贵族（30天）',1500,1200,1,1),"
        + "(104100501,'#direct#','疾风贵族白银座升级券',5800,5000,1,1),"
        + "(104100401,'#direct#','疾风贵族加速秘药（3天）',450,400,1,1),"
        + "(104100801,'#direct#','刷新列表（第1次）',0,0,1,1),"
        + "(104100802,'#direct#','刷新列表（第2次）',100,80,1,1)");
    exec(db, "INSERT INTO direct_purchase_relation(parent_oid_product,ordinal,oid_product,"
        + "product_id,product_name,price,discount_price) VALUES"
        + "(104100401,1,104100402,'#direct#','疾风贵族加速秘药（7天）',1050,900)");
  }

  private static void assertAllDirectOffersRejected(
      Database db, P12WaveStateDao dao, Session alice, long expectedCash, String phaseLabel)
      throws Exception {
    check(Integer.valueOf(1).equals(callDirectWave2(
            dao, alice, P12EconomyService.OP_CASHSHOP_CONTRACT_EXTEND, 105000023L).get("Result")),
        phaseLabel + " rejects 0x2263(105000023)");
    check(Integer.valueOf(1).equals(callDirectWave2(
            dao, alice, P12EconomyService.OP_CASHSHOP_VIP_STEP_UP, 104100501L).get("Result")),
        phaseLabel + " rejects 0xA2CB(104100501)");
    check(Integer.valueOf(1).equals(callDirectWave2(
            dao, alice, P12EconomyService.OP_CASHSHOP_VIP_BOOST, 104100401L).get("Result")),
        phaseLabel + " rejects 0x4977(104100401)");
    check(Integer.valueOf(1).equals(callDirectWave2(
            dao, alice, P12EconomyService.OP_CASHSHOP_VIP_BOOST, 104100402L).get("Result")),
        phaseLabel + " rejects 0x4977(104100402)");
    check(Integer.valueOf(1).equals(callDirectWave2(
            dao, alice, P12EconomyService.OP_CASHSHOP_RENEW_INTRUSION, 0L).get("Result")),
        phaseLabel + " rejects 0x2184(104100802)");
    check(queryLong(db, "SELECT cash_point FROM account WHERE id=1") == expectedCash,
        phaseLabel + " deducts zero cash");
  }

  private static void verifyDirectGuardExpiredMicrosAndSoldOut(
      Database db, P12WaveStateDao dao, Session alice) throws Exception {
    // 正例：0x2184 第 1 次免费刷新（104100801，price=0, discount_price=0）放行且不扣费
    Map<String, Object> freeFirst =
        callDirectWave2(dao, alice, P12EconomyService.OP_CASHSHOP_RENEW_INTRUSION, 0L);
    check(Integer.valueOf(0).equals(freeFirst.get("Result"))
            && Integer.valueOf(1).equals(freeFirst.get("RenewalCount")),
        "unified guard keeps 0x2184 free 1st renewal working");
    check(queryLong(db, "SELECT cash_point FROM account WHERE id=1") == 100000L,
        "0x2184 free 1st renewal deducts 0 cash");

    // 反例 1：过期 sale_period_micros 全部按 fail-closed 拒绝
    long expiredMicros = RoleProtocolDefaults.micros(LocalDateTime.now(SERVER_ZONE).minusHours(1));
    exec(db, "UPDATE direct_purchase_product SET sale_period_micros=" + expiredMicros
        + " WHERE oid_product IN(105000023,104100501,104100401,104100802)");
    assertAllDirectOffersRejected(db, dao, alice, 100000L, "expired sale_period_micros");

    // 反例 2：全服限量售罄（limit_product_count=1, sold_count=1；104100402 挂接父行 104100401）
    exec(db, "UPDATE direct_purchase_product SET sale_period_micros=0,"
        + " limit_product_count=1, sold_count=1"
        + " WHERE oid_product IN(105000023,104100501,104100401,104100802)");
    assertAllDirectOffersRejected(db, dao, alice, 100000L, "global sold-out limit_product_count");
  }

  private static void verifyDirectGuardInvalidDiscountAndHappyPath(
      Database db, P12WaveStateDao dao, Session alice) throws Exception {
    // 反例 3：异常折扣 discount_price = price + 100 按 fail-closed 拒绝（不得回退原价）
    exec(db, "UPDATE direct_purchase_product SET limit_product_count=5, sold_count=0,"
        + " discount_price=price+100 WHERE oid_product IN(105000023,104100501,104100401,104100802)");
    exec(db, "UPDATE direct_purchase_relation SET discount_price=price+100 WHERE oid_product=104100402");
    assertAllDirectOffersRejected(db, dao, alice, 100000L, "invalid discount_price > price");

    // 反例 4：min_level 约束在 direct_purchase_product 存在该列时生效
    long validMicros = RoleProtocolDefaults.micros(LocalDateTime.now(SERVER_ZONE).plusHours(2));
    exec(db, "UPDATE direct_purchase_product SET sale_period_micros=" + validMicros
        + ", discount_price=1200, min_level=70 WHERE oid_product=105000023");
    check(Integer.valueOf(1).equals(callDirectWave2(
            dao, alice, P12EconomyService.OP_CASHSHOP_CONTRACT_EXTEND, 105000023L).get("Result")),
        "min_level=70 rejects level-60 character on 0x2263");
    check(queryLong(db, "SELECT cash_point FROM account WHERE id=1") == 100000L,
        "min_level reject deducts zero cash");

    // 正例：恢复合法折扣、有效档期与余量，全部协议正常扣折扣价并扣减库存
    exec(db, "UPDATE direct_purchase_product SET min_level=0 WHERE oid_product=105000023");
    exec(db, "UPDATE direct_purchase_product SET sale_period_micros=" + validMicros
        + ", discount_price=5000 WHERE oid_product=104100501");
    exec(db, "UPDATE direct_purchase_product SET sale_period_micros=" + validMicros
        + ", discount_price=400 WHERE oid_product=104100401");
    exec(db, "UPDATE direct_purchase_product SET sale_period_micros=" + validMicros
        + ", discount_price=80 WHERE oid_product=104100802");
    exec(db, "UPDATE direct_purchase_relation SET discount_price=900 WHERE oid_product=104100402");

    check(Integer.valueOf(0).equals(callDirectWave2(
            dao, alice, P12EconomyService.OP_CASHSHOP_CONTRACT_EXTEND, 105000023L).get("Result")),
        "valid 0x2263(105000023) succeeds");
    check(Integer.valueOf(0).equals(callDirectWave2(
            dao, alice, P12EconomyService.OP_CASHSHOP_VIP_STEP_UP, 104100501L).get("Result")),
        "valid 0xA2CB(104100501) succeeds");
    check(Integer.valueOf(0).equals(callDirectWave2(
            dao, alice, P12EconomyService.OP_CASHSHOP_VIP_BOOST, 104100401L).get("Result")),
        "valid 0x4977(104100401) succeeds");
    check(Integer.valueOf(0).equals(callDirectWave2(
            dao, alice, P12EconomyService.OP_CASHSHOP_VIP_BOOST, 104100402L).get("Result")),
        "valid 0x4977(104100402) succeeds");
    Map<String, Object> renew2 =
        callDirectWave2(dao, alice, P12EconomyService.OP_CASHSHOP_RENEW_INTRUSION, 0L);
    check(Integer.valueOf(0).equals(renew2.get("Result"))
            && Integer.valueOf(2).equals(renew2.get("RenewalCount")),
        "valid 0x2184(104100802) succeeds");
    check(queryLong(db, "SELECT cash_point FROM account WHERE id=1")
            == 100000L - 1200L - 5000L - 400L - 900L - 80L,
        "all 5 valid direct offers deducted exact discount prices");
    check(queryLong(db, "SELECT sold_count FROM direct_purchase_product WHERE oid_product=104100401") == 2L,
        "relation offer 104100402 incremented parent 104100401 sold_count to 2");
    check(queryLong(db, "SELECT COUNT(*) FROM cash_purchase_log WHERE character_id=501"
            + " AND product_id='direct_104100402' AND result='OK'") == 1L,
        "relation offer 104100402 preserves child product_id in cash_purchase_log");
    check(queryLong(db, "SELECT sold_count FROM direct_purchase_product WHERE oid_product=104100802") == 1L,
        "0x2184(104100802) incremented sold_count to 1");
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

  private static void verifyBattlePassDirectOfferWhitelist(Path dir) throws Exception {
    Path dbPath = dir.resolve("battle_pass_direct_whitelist.db");
    Database db = new Database(dbPath.toString());
    try {
      seedBattlePassDirectWhitelistDb(db);
      P12WaveStateDao dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
      Session alice = makeSession(501, 1L, "BpAlice");
      Session bob = makeSession(502, 2L, "BpBob");

      // 反例：非战令直购商品（含关联表 104100402 及同 OID 碰撞的 cash_product 行）均必须 fail-closed 拒绝
      for (long badOid : new long[] {104100701L, 104100101L, 104100802L, 104100402L}) {
        Map<String, Object> out = new LinkedHashMap<>();
        P12EconomyService.handleWave2(dao, 501, alice, "CashShopSystem",
            new Packet(P12EconomyService.OP_CASHSHOP_BUY_BATTLE_PASS,
                new PacketWriter().u32(badOid).toByteArray()), out);
        check(Integer.valueOf(1).equals(out.get("Result")),
            "0xE58D 拒绝非战令直购商品 oid=" + badOid);
        check(Integer.valueOf(0).equals(out.get("OidProduct")),
            "0xE58D 拒绝时返回 OidProduct=0 (oid=" + badOid + ")");
      }
      check(queryLong(db, "SELECT cash_point FROM account WHERE id=1") == 1000L,
          "0xE58D 拒绝非战令直购商品后点券余额保持 1000");
      check(dao.countTableRows("p12_cashshop_entitlement", 501) == 0,
          "0xE58D 拒绝非战令直购商品后不写入权益表");
      check(queryLong(db, "SELECT COUNT(*) FROM battle_pass_progress WHERE character_id=501") == 0L,
          "0xE58D 拒绝非战令直购商品后不解锁战令进度");

      // 正例 1：direct_purchase_product 无该 OID 时回退至 cash_product 白名单战令商品
      Map<String, Object> cashOk = new LinkedHashMap<>();
      P12EconomyService.handleWave2(dao, 501, alice, "CashShopSystem",
          new Packet(P12EconomyService.OP_CASHSHOP_BUY_BATTLE_PASS,
              new PacketWriter().u32(9051L).toByteArray()), cashOk);
      check(Integer.valueOf(9051).equals(cashOk.get("OidProduct")),
          "0xE58D 回退 cash_product 合法战令商品成功返回 OidProduct=9051");
      check(queryLong(db, "SELECT cash_point FROM account WHERE id=1") == 320L,
          "0xE58D 回退 cash_product 按原价 680 扣款");
      check(dao.countTableRows("p12_cashshop_entitlement", 501) == 1,
          "0xE58D 回退 cash_product 写入 1 条战令权益");
      check(queryLong(db, "SELECT max_unlocked_grade FROM battle_pass_progress WHERE character_id=501 AND season_id='S1'") == 2L,
          "0xE58D 回退 cash_product 解锁付费战令档位");
      check(queryLong(db, "SELECT royal_unlocked FROM battle_pass_progress WHERE character_id=501 AND season_id='S1'") == 1L,
          "0xE58D 回退 cash_product 解锁皇家战令");

      // 正例 2：direct_purchase_product 显式标注 BATTLE_PASS / battle_pass_* 白名单的直购战令商品
      Map<String, Object> directOk = new LinkedHashMap<>();
      P12EconomyService.handleWave2(dao, 502, bob, "CashShopSystem",
          new Packet(P12EconomyService.OP_CASHSHOP_BUY_BATTLE_PASS,
              new PacketWriter().u32(9052L).toByteArray()), directOk);
      check(Integer.valueOf(9052).equals(directOk.get("OidProduct")),
          "0xE58D 直购白名单战令商品成功返回 OidProduct=9052");
      check(queryLong(db, "SELECT cash_point FROM account WHERE id=2") == 120L,
          "0xE58D 直购白名单战令按原价 880 扣款");
      check(dao.countTableRows("p12_cashshop_entitlement", 502) == 1,
          "0xE58D 直购白名单战令写入 1 条战令权益");
      check(queryLong(db, "SELECT max_unlocked_grade FROM battle_pass_progress WHERE character_id=502 AND season_id='S1'") == 2L,
          "0xE58D 直购白名单战令解锁付费档位");
      check(queryLong(db, "SELECT royal_unlocked FROM battle_pass_progress WHERE character_id=502 AND season_id='S1'") == 1L,
          "0xE58D 直购白名单战令解锁皇家战令");
    } finally {
      P12WaveRouter.shutdownBatchEngine(db);
      P12EconomyService.clearArbitrageCache(db);
      db.close();
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(Path.of(dbPath + "-wal"));
      Files.deleteIfExists(Path.of(dbPath + "-shm"));
    }
  }

  private static Map<String, Object> dispatchCashShopOverrides(
      P12WaveStateDao dao, Session actor, int opcode, byte[] body) {
    Map<String, Object> overrides = new LinkedHashMap<>();
    P12EconomyService.handleWave2(
        dao, actor.characterId(), actor, "CashShopSystem", new Packet(opcode, body), overrides);
    return overrides;
  }

  private static void verifyDirectPurchaseGuardParityAndAccountBoostStacking(Path dir)
      throws Exception {
    Path dbPath = dir.resolve("direct_guard_and_boost_stack.db");
    Database db = new Database(dbPath.toString());
    try {
      exec(db, "CREATE TABLE account(id INTEGER PRIMARY KEY, login TEXT UNIQUE,"
          + " cash_point INTEGER NOT NULL DEFAULT 0, banned INTEGER NOT NULL DEFAULT 0)");
      exec(db, "CREATE TABLE account_vip(account_id INTEGER PRIMARY KEY,"
          + " vip_step INTEGER NOT NULL DEFAULT 1, membership_expire TEXT DEFAULT '',"
          + " noble_ticket_expire TEXT DEFAULT '')");
      exec(db, "CREATE TABLE game_character(id INTEGER PRIMARY KEY, account_id INTEGER,"
          + " name TEXT, class_id INTEGER NOT NULL DEFAULT 1, level INTEGER NOT NULL DEFAULT 1,"
          + " gold INTEGER NOT NULL DEFAULT 0, dia INTEGER NOT NULL DEFAULT 0,"
          + " delete_at TEXT, updated_at TEXT)");
      exec(db, "CREATE TABLE cash_purchase_log(id INTEGER PRIMARY KEY AUTOINCREMENT,"
          + " account_id INTEGER, character_id INTEGER, product_id TEXT,"
          + " price_point INTEGER, cash_point_after INTEGER, result TEXT,"
          + " at TEXT DEFAULT CURRENT_TIMESTAMP)");
      exec(db, "CREATE TABLE direct_purchase_product(oid_product INTEGER PRIMARY KEY,"
          + " product_id TEXT NOT NULL, product_name TEXT NOT NULL, item_count INTEGER NOT NULL DEFAULT 1,"
          + " price INTEGER NOT NULL, discount_price INTEGER NOT NULL DEFAULT 0,"
          + " category INTEGER NOT NULL DEFAULT 0, expire_product INTEGER NOT NULL DEFAULT 0,"
          + " usable_class INTEGER NOT NULL DEFAULT 0, min_level INTEGER NOT NULL DEFAULT 0,"
          + " max_level INTEGER NOT NULL DEFAULT 0, is_cash_usable INTEGER NOT NULL DEFAULT 1,"
          + " is_gold_usable INTEGER NOT NULL DEFAULT 0, is_buyable_vip INTEGER NOT NULL DEFAULT 0,"
          + " purchase_limit INTEGER NOT NULL DEFAULT 0, account_max_quantity INTEGER NOT NULL DEFAULT 0,"
          + " purchase_interval INTEGER NOT NULL DEFAULT 0, limit_week TEXT NOT NULL DEFAULT '',"
          + " limit_time TEXT NOT NULL DEFAULT '', sale_period_start TEXT NOT NULL DEFAULT '',"
          + " sale_period_end TEXT NOT NULL DEFAULT '', sale_period_micros INTEGER NOT NULL DEFAULT 0,"
          + " limit_product_count INTEGER NOT NULL DEFAULT 0, sold_count INTEGER NOT NULL DEFAULT 0,"
          + " enabled INTEGER NOT NULL DEFAULT 1)");
      exec(db, "CREATE TABLE direct_purchase_relation(parent_oid_product INTEGER NOT NULL,"
          + " ordinal INTEGER NOT NULL, oid_product INTEGER NOT NULL, product_id TEXT NOT NULL,"
          + " product_name TEXT NOT NULL, expire_product INTEGER NOT NULL DEFAULT 0,"
          + " item_count INTEGER NOT NULL DEFAULT 1, price INTEGER NOT NULL,"
          + " discount_price INTEGER NOT NULL DEFAULT 0, discount_rate INTEGER NOT NULL DEFAULT 0,"
          + " PRIMARY KEY(parent_oid_product, ordinal))");

      exec(db, "INSERT INTO account VALUES(10,'GuardAcct',100000,0),(20,'StackAcct',100000,0)");
      exec(db, "INSERT INTO game_character VALUES"
          + "(501,10,'LowChar',1,10,10000,0,NULL,'now'),"
          + "(502,10,'HighChar',1,60,10000,0,NULL,'now'),"
          + "(101,20,'StackCharA',1,60,10000,0,NULL,'now'),"
          + "(102,20,'StackCharB',1,60,10000,0,NULL,'now')");
      exec(db, "INSERT INTO direct_purchase_product(oid_product,product_id,product_name,price,"
          + "discount_price,min_level,max_level,sale_period_end,purchase_limit,limit_product_count,sold_count)"
          + " VALUES"
          + "(105000023,'CN_Membership30days_01_Bind','疾风贵族（30天）',1500,1500,50,0,'',0,0,0),"
          + "(104100501,'#direct#','疾风贵族白银座升级券',5800,5800,50,0,'',0,0,0),"
          + "(104100401,'#direct#','疾风贵族加速秘药（3天）',450,450,50,0,'',0,0,0)");
      exec(db, "INSERT INTO direct_purchase_relation(parent_oid_product,ordinal,oid_product,"
          + "product_id,product_name,price,discount_price) VALUES"
          + "(104100401,0,104100403,'#direct#','疾风贵族加速秘药（14天）',2100,2100)");

      P12WaveStateDao dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
      Session low = makeSession(501, 10L, "LowChar");
      Session high = makeSession(502, 10L, "HighChar");
      byte[] nobleBody = new PacketWriter().u32(105000023).toByteArray();
      byte[] step2Body = new PacketWriter().u32(104100501).toByteArray();
      byte[] boost3dBody = new PacketWriter().u32(104100401).toByteArray();
      byte[] boost14dBody = new PacketWriter().u32(104100403).toByteArray();

      // 1. min_level=50 blocks Lv.10 across 0x0353, 0x2263, 0xA2CB, 0x4977 (direct & relation) with 0 debit
      check(((Number) dispatch(db, low, P12EconomyService.OP_CASHSHOP_CHECK_BUYABLE, nobleBody).get("Result")).intValue() == 1,
          "0x0353 rejects 105000023 for Lv.10 when min_level=50");
      check(((Number) dispatchCashShopOverrides(dao, low, P12EconomyService.OP_CASHSHOP_CONTRACT_EXTEND, nobleBody).get("Result")).intValue() == 1,
          "0x2263 rejects 105000023 for Lv.10 when min_level=50");
      check(((Number) dispatch(db, low, P12EconomyService.OP_CASHSHOP_CHECK_BUYABLE, step2Body).get("Result")).intValue() == 1,
          "0x0353 rejects 104100501 for Lv.10 when min_level=50");
      check(((Number) dispatchCashShopOverrides(dao, low, P12EconomyService.OP_CASHSHOP_VIP_STEP_UP, step2Body).get("Result")).intValue() == 1,
          "0xA2CB rejects 104100501 for Lv.10 when min_level=50");
      check(((Number) dispatch(db, low, P12EconomyService.OP_CASHSHOP_CHECK_BUYABLE, boost14dBody).get("Result")).intValue() == 1,
          "0x0353 rejects relation 104100403 for Lv.10 when parent min_level=50");
      check(((Number) dispatch(db, low, P12EconomyService.OP_CASHSHOP_VIP_BOOST, boost14dBody).get("Result")).intValue() == 1,
          "0x4977 rejects relation 104100403 for Lv.10 when parent min_level=50");
      check(queryLong(db, "SELECT cash_point FROM account WHERE id=10") == 100000L,
          "min_level rejections deduct zero cash");

      // 2. Expired sale_period_end blocks Lv.60 across 0x0353 and 0x2263 with 0 debit
      exec(db, "UPDATE direct_purchase_product SET sale_period_end='2020-01-01 00:00:00' WHERE oid_product=105000023");
      check(((Number) dispatch(db, high, P12EconomyService.OP_CASHSHOP_CHECK_BUYABLE, nobleBody).get("Result")).intValue() == 1,
          "0x0353 rejects 105000023 when sale_period_end expired");
      check(((Number) dispatchCashShopOverrides(dao, high, P12EconomyService.OP_CASHSHOP_CONTRACT_EXTEND, nobleBody).get("Result")).intValue() == 1,
          "0x2263 rejects 105000023 when sale_period_end expired");
      check(queryLong(db, "SELECT cash_point FROM account WHERE id=10") == 100000L,
          "expired sale_period_end rejection deducts zero cash");

      // 3. Global stock & purchase_limit enforced on 0x2263 and 0x4977 relation
      exec(db, "UPDATE direct_purchase_product SET sale_period_end='', purchase_limit=1 WHERE oid_product=105000023");
      check(((Number) dispatchCashShopOverrides(dao, high, P12EconomyService.OP_CASHSHOP_CONTRACT_EXTEND, nobleBody).get("Result")).intValue() == 0,
          "0x2263 succeeds for Lv.60 within purchase_limit=1");
      check(((Number) dispatch(db, high, P12EconomyService.OP_CASHSHOP_CHECK_BUYABLE, nobleBody).get("Result")).intValue() == 1,
          "0x0353 rejects 105000023 after purchase_limit=1 reached");
      check(((Number) dispatchCashShopOverrides(dao, high, P12EconomyService.OP_CASHSHOP_CONTRACT_EXTEND, nobleBody).get("Result")).intValue() == 1,
          "0x2263 rejects 105000023 after purchase_limit=1 reached");
      check(queryLong(db, "SELECT cash_point FROM account WHERE id=10") == 98500L,
          "purchase_limit rejection deducts zero cash");

      exec(db, "UPDATE direct_purchase_product SET limit_product_count=1, sold_count=1 WHERE oid_product=104100401");
      check(((Number) dispatch(db, high, P12EconomyService.OP_CASHSHOP_CHECK_BUYABLE, boost14dBody).get("Result")).intValue() == 1,
          "0x0353 rejects relation 104100403 when parent global stock is sold out");
      check(((Number) dispatch(db, high, P12EconomyService.OP_CASHSHOP_VIP_BOOST, boost14dBody).get("Result")).intValue() == 1,
          "0x4977 rejects relation 104100403 when parent global stock is sold out");
      check(queryLong(db, "SELECT cash_point FROM account WHERE id=10") == 98500L,
          "relation sold-out rejection deducts zero cash");

      // 4. Cross-character same-account 0x4977 stacking: Char 101 buys 14d, Char 102 buys 3d -> +17d total
      exec(db, "UPDATE direct_purchase_product SET min_level=0, limit_product_count=0, sold_count=0 WHERE oid_product=104100401");
      Session charA = makeSession(101, 20L, "StackCharA");
      Session charB = makeSession(102, 20L, "StackCharB");
      DateTimeFormatter vipFmt = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
      long beforeStackMs = System.currentTimeMillis();

      Map<String, Object> buy14d = dispatch(db, charA, P12EconomyService.OP_CASHSHOP_VIP_BOOST, boost14dBody);
      check(((Number) buy14d.get("Result")).intValue() == 0, "Char 101 0x4977 14d boost succeeds");
      String expAfter14dStr = queryString(db, "SELECT noble_ticket_expire FROM account_vip WHERE account_id=20");
      long expAfter14dMs = LocalDateTime.parse(expAfter14dStr, vipFmt).atZone(SERVER_ZONE).toInstant().toEpochMilli();
      long dayMs = 86_400_000L;
      check(expAfter14dMs >= beforeStackMs + 14L * dayMs - 5_000L,
          "account_vip.noble_ticket_expire is ~14d ahead after Char 101 purchase");

      Map<String, Object> buy3d = dispatch(db, charB, P12EconomyService.OP_CASHSHOP_VIP_BOOST, boost3dBody);
      check(((Number) buy3d.get("Result")).intValue() == 0, "Char 102 0x4977 3d boost succeeds");
      String expAfter17dStr = queryString(db, "SELECT noble_ticket_expire FROM account_vip WHERE account_id=20");
      long expAfter17dMs = LocalDateTime.parse(expAfter17dStr, vipFmt).atZone(SERVER_ZONE).toInstant().toEpochMilli();
      long stackedDeltaMs = expAfter17dMs - expAfter14dMs;
      check(stackedDeltaMs >= 3L * dayMs - 5_000L && stackedDeltaMs <= 3L * dayMs + 5_000L,
          "Char 102 3d boost extends account_vip.noble_ticket_expire by +3d (deltaMs=" + stackedDeltaMs + ")");
      check(expAfter17dMs >= beforeStackMs + 17L * dayMs - 5_000L,
          "account_vip.noble_ticket_expire reaches ~17d total after cross-character stacking");
      long charBEntExp = queryLong(db,
          "SELECT expires_at FROM p12_cashshop_entitlement WHERE character_id=102 AND product_key='entitlement_4977'");
      check(Math.abs(charBEntExp - expAfter17dMs) < 2_000L,
          "Char 102 entitlement expires_at matches stacked account_vip.noble_ticket_expire");
      check(((Number) buy3d.get("BoostExpiredTime")).longValue() == expectedAppleMicros(charBEntExp),
          "Char 102 0x4977 reply BoostExpiredTime reflects stacked ~17d expiry");
    } finally {
      P12WaveRouter.shutdownBatchEngine(db);
      P12EconomyService.clearArbitrageCache(db);
      db.close();
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(Path.of(dbPath + "-wal"));
      Files.deleteIfExists(Path.of(dbPath + "-shm"));
    }
  }

  private static void verifyOrderBoundRefundAndRebateVoidClosure(Path dir) throws Exception {
    Path dbPath = dir.resolve("order_bound_refund.db");
    Database db = new Database(dbPath.toString(), SoloBalance.from(new Properties()));
    try {
      seedRebateLedgerSchema(db);
      exec(db, "UPDATE cash_product SET is_refundable=1 WHERE product_id='solo_potion_1000'");
      exec(db, "INSERT INTO inventory_tab_map(tab_value,scope,code) VALUES(1,'ROLE','BAG')");
      exec(db, "INSERT INTO ItemInfo(row_id,Id,Name_cn,InventoryTab,IconPath,IconPathByGrade_value,EquipInfo_EquipPart)"
          + " VALUES(9004,'item_solo_pkg','单机可退礼包','BAG','icon/pkg.dds','','')");
      exec(db, "INSERT INTO cash_product(product_id,item_row_id,item_id,oid_product,category,"
          + "item_count,price_point,on_shelf,is_cash_usable,product_type,is_buyable_vip,is_refundable)"
          + " VALUES('solo_refundable_flex',9003,'item_flex',2003,'CONSUME',1,500,1,1,1,0,1)");
      exec(db, "INSERT INTO cash_product(product_id,item_row_id,item_id,oid_product,product_name,category,"
          + "item_count,price_point,on_shelf,is_cash_usable,product_type,is_buyable_vip,is_refundable)"
          + " VALUES('solo_bound_pkg_108',9004,'item_solo_pkg',2004,'单机可退礼包','PACKAGE',1,108,0,1,1,0,1)");
      exec(db, "INSERT INTO account(id,login,cash_point,bound_cash_point,banned) VALUES"
          + "(11,'RefundRebate',5000,0,0),"
          + "(12,'ClaimThenCancel',5000,0,0),"
          + "(13,'BoundOnly',1000,108,0),"
          + "(14,'MixedPay',2000,48,0),"
          + "(15,'CrossOrder',5000,0,0),"
          + "(16,'LegacyOrder',5000,0,0),"
          + "(17,'Bound500',1000,0,0)");
      exec(db, "INSERT INTO game_character(id,account_id,name,class_id,level,gold,dia,delete_at,updated_at) VALUES"
          + "(1101,11,'RefundRebate',1,70,10000,0,NULL,'now'),"
          + "(1201,12,'ClaimThenCancel',1,70,10000,0,NULL,'now'),"
          + "(1301,13,'BoundOnly',1,70,10000,0,NULL,'now'),"
          + "(1401,14,'MixedPay',1,70,10000,0,NULL,'now'),"
          + "(1501,15,'CrossOrder',1,70,10000,0,NULL,'now'),"
          + "(1601,16,'LegacyOrder',1,70,10000,0,NULL,'now'),"
          + "(1701,17,'Bound500',1,70,10000,0,NULL,'now')");

      FeatureDb featureDb = new FeatureDb(db);
      Session sRefund = makeSession(1101, 11L, "RefundRebate");
      Session sClaimFirst = makeSession(1201, 12L, "ClaimThenCancel");
      Session sBound = makeSession(1301, 13L, "BoundOnly");
      Session sMixed = makeSession(1401, 14L, "MixedPay");
      Session sCross = makeSession(1501, 15L, "CrossOrder");
      Session sLegacy = makeSession(1601, 16L, "LegacyOrder");
      Session sBound500 = makeSession(1701, 17L, "Bound500");

      // 1. 买 1000 可退商品(产生 50 PENDING 返点) -> 0x5706 撤单 -> 0x1BAD(action=1) 领返点
      FeatureService.Result buy1 = featureDb.soloPurchase(11L, 1101L, "solo_potion_1000");
      check(buy1.ok() && buy1.cashAfter() == 4000, "order-bound buy 1000 succeeds");
      long storage1 = queryLong(db, "SELECT id FROM character_cash_storage WHERE character_id=1101");
      long log1 = queryLong(db, "SELECT purchase_log_id FROM character_cash_storage WHERE id=?", storage1);
      check(log1 > 0L, "character_cash_storage persists purchase_log_id");
      check(queryLong(db, "SELECT paid_cash_point FROM cash_purchase_log WHERE id=?", log1) == 1000L
              && queryLong(db, "SELECT paid_bound_cash_point FROM cash_purchase_log WHERE id=?", log1) == 0L,
          "cash_purchase_log persists paid_cash_point=1000 and paid_bound_cash_point=0");
      check("PENDING".equals(queryString(db,
              "SELECT status FROM p12_cashshop_point_ledger WHERE purchase_log_id=?", log1)),
          "buy 1000 creates PENDING rebate row bound to purchase_log_id");

      Map<String, Object> cancel1 = dispatch(db, sRefund, P12EconomyService.OP_CASHSHOP_CANCEL_PURCHASE,
          new PacketWriter().u64(storage1).toByteArray());
      check(((Number) cancel1.get("Result")).intValue() == 0, "0x5706 cancel succeeds before rebate claim");
      check("VOIDED".equals(queryString(db,
              "SELECT status FROM p12_cashshop_point_ledger WHERE purchase_log_id=?", log1)),
          "0x5706 atomically transitions PENDING rebate to VOIDED");
      check(queryLong(db, "SELECT updated_at FROM p12_cashshop_point_ledger WHERE purchase_log_id=?", log1) > 0L,
          "0x5706 records updated_at timestamp on VOIDED rebate");
      DecodedPointRefundReply claimAfterVoid = decodePointRefundReply(
          dispatchRaw(db, sRefund, P12EconomyService.OP_CASHSHOP_POINT_REFUND_LIST,
              new PacketWriter().u32(1).toByteArray()));
      check(claimAfterVoid.result() == 1, "0x1BAD(action=1) after cancel rejects with 0 claimable rebate");
      check(queryLong(db, "SELECT cash_point FROM account WHERE id=11") == 5000L,
          "buy -> cancel -> claim leaves account cash_point strictly equal to initial 5000");
      check(queryLong(db, "SELECT COUNT(*) FROM economy_cash_double_entry_journal"
              + " WHERE source_account='account:11' AND sink_account='system:cash_shop'"
              + " AND asset_type='CASH' AND reason_opcode=0xC30D") == 2L,
          "CashPointJournal recorded purchase debit pair for account:11");
      check(queryLong(db, "SELECT COUNT(*) FROM economy_cash_double_entry_journal"
              + " WHERE source_account='system:cash_shop' AND sink_account='account:11'"
              + " AND asset_type='CASH' AND reason_opcode=?",
              P12EconomyService.OP_CASHSHOP_CANCEL_PURCHASE) == 2L,
          "CashPointJournal recorded refund credit pair for account:11");

      // 2. 买 1000 -> 先 0x1BAD(action=1) 领返点 -> 再 0x5706 撤单被拒(Result=1)
      FeatureService.Result buy2 = featureDb.soloPurchase(12L, 1201L, "solo_potion_1000");
      check(buy2.ok() && buy2.cashAfter() == 4000, "claim-first buy 1000 succeeds");
      long storage2 = queryLong(db, "SELECT id FROM character_cash_storage WHERE character_id=1201");
      DecodedPointRefundReply claim2 = decodePointRefundReply(
          dispatchRaw(db, sClaimFirst, P12EconomyService.OP_CASHSHOP_POINT_REFUND_LIST,
              new PacketWriter().u32(1).toByteArray()));
      check(claim2.result() == 0 && queryLong(db, "SELECT cash_point FROM account WHERE id=12") == 4050L,
          "0x1BAD(action=1) claims 50 rebate points before cancel");
      check(queryLong(db, "SELECT COUNT(*) FROM economy_cash_double_entry_journal"
              + " WHERE source_account='system:p12_cashshop_rebate' AND sink_account='account:12'"
              + " AND asset_type='CASH' AND reason_opcode=?",
              P12EconomyService.OP_CASHSHOP_POINT_REFUND_LIST) == 2L,
          "CashPointJournal recorded 0x1BAD rebate payout pair for account:12");
      Map<String, Object> cancelBlocked = dispatch(db, sClaimFirst, P12EconomyService.OP_CASHSHOP_CANCEL_PURCHASE,
          new PacketWriter().u64(storage2).toByteArray());
      check(((Number) cancelBlocked.get("Result")).intValue() == 1,
          "0x5706 rejects cancel with Result=1 once rebate is CLAIMED");
      check("STORED".equals(queryString(db, "SELECT status FROM character_cash_storage WHERE id=?", storage2)),
          "blocked cancel keeps storage status STORED");
      check(queryLong(db, "SELECT cash_point FROM account WHERE id=12") == 4050L,
          "blocked cancel does not refund cash_point");

      // 3. 绑点购买(108)与混合支付(绑点 48 + 真点 60)撤单严格原路退回，以及 bound_cash_point=500 精确退回
      FeatureService.Result buyBound = featureDb.soloPurchase(13L, 1301L, "solo_bound_pkg_108");
      check(buyBound.ok()
              && queryLong(db, "SELECT cash_point FROM account WHERE id=13") == 1000L
              && queryLong(db, "SELECT bound_cash_point FROM account WHERE id=13") == 0L,
          "pure bound purchase spends 108 bound_cash_point and 0 cash_point");
      long storageBound = queryLong(db, "SELECT id FROM character_cash_storage WHERE character_id=1301");
      Map<String, Object> cancelBound = dispatch(db, sBound, P12EconomyService.OP_CASHSHOP_CANCEL_PURCHASE,
          new PacketWriter().u64(storageBound).toByteArray());
      check(((Number) cancelBound.get("Result")).intValue() == 0, "pure bound 0x5706 cancel succeeds");
      check(queryLong(db, "SELECT bound_cash_point FROM account WHERE id=13") == 108L
              && queryLong(db, "SELECT cash_point FROM account WHERE id=13") == 1000L,
          "pure bound cancel restores bound_cash_point=108 with cash_point delta 0");

      FeatureService.Result buyMixed = featureDb.soloPurchase(14L, 1401L, "solo_bound_pkg_108");
      check(buyMixed.ok()
              && queryLong(db, "SELECT cash_point FROM account WHERE id=14") == 1940L
              && queryLong(db, "SELECT bound_cash_point FROM account WHERE id=14") == 0L,
          "mixed purchase spends 48 bound_cash_point + 60 cash_point");
      long storageMixed = queryLong(db, "SELECT id FROM character_cash_storage WHERE character_id=1401");
      Map<String, Object> cancelMixed = dispatch(db, sMixed, P12EconomyService.OP_CASHSHOP_CANCEL_PURCHASE,
          new PacketWriter().u64(storageMixed).toByteArray());
      check(((Number) cancelMixed.get("Result")).intValue() == 0, "mixed payment 0x5706 cancel succeeds");
      check(queryLong(db, "SELECT cash_point FROM account WHERE id=14") == 2000L
              && queryLong(db, "SELECT bound_cash_point FROM account WHERE id=14") == 48L,
          "mixed payment cancel restores exact 60 cash_point and 48 bound_cash_point");
      check("VOIDED".equals(queryString(db,
              "SELECT status FROM p12_cashshop_point_ledger WHERE account_id=14")),
          "mixed payment cancel voids the 3-point rebate earned on the 60 cash leg");

      exec(db, "INSERT INTO cash_purchase_log(id,account_id,character_id,product_id,price_point,"
          + "cash_point_after,result,paid_cash_point,paid_bound_cash_point)"
          + " VALUES(97001,17,1701,'solo_refundable_flex',500,1000,'OK',0,500)");
      exec(db, "INSERT INTO character_cash_storage(id,character_id,item_row_id,product_id,status,tab,stack_count,purchase_log_id)"
          + " VALUES(9701,1701,9003,'solo_refundable_flex','STORED','PURCHASE',1,97001)");
      Map<String, Object> cancelBound500 = dispatch(db, sBound500, P12EconomyService.OP_CASHSHOP_CANCEL_PURCHASE,
          new PacketWriter().u64(9701L).toByteArray());
      check(((Number) cancelBound500.get("Result")).intValue() == 0, "bound_cash_point=500 cancel succeeds");
      check(queryLong(db, "SELECT bound_cash_point FROM account WHERE id=17") == 500L
              && queryLong(db, "SELECT cash_point FROM account WHERE id=17") == 1000L,
          "bound_cash_point=500 cancel restores bound_cash_point=500 with cash_point delta 0");

      // 4. 同商品低价单(500)与高价单(1000)并存，撤低价单严格退 500
      FeatureService.Result buyLow = featureDb.soloPurchase(15L, 1501L, "solo_refundable_flex");
      check(buyLow.ok() && buyLow.cashAfter() == 4500, "cross-order low-price 500 buy succeeds");
      long lowStorage = queryLong(db, "SELECT id FROM character_cash_storage WHERE character_id=1501");
      long lowLogId = queryLong(db, "SELECT purchase_log_id FROM character_cash_storage WHERE id=?", lowStorage);
      exec(db, "UPDATE cash_product SET price_point=1000 WHERE product_id='solo_refundable_flex'");
      FeatureService.Result buyHigh = featureDb.soloPurchase(15L, 1501L, "solo_refundable_flex");
      check(buyHigh.ok() && buyHigh.cashAfter() == 3500, "cross-order high-price 1000 buy succeeds");
      long highStorage = queryLong(db, "SELECT MAX(id) FROM character_cash_storage WHERE character_id=1501");
      long highLogId = queryLong(db, "SELECT purchase_log_id FROM character_cash_storage WHERE id=?", highStorage);
      check(lowLogId > 0L && highLogId > lowLogId, "two orders have distinct purchase_log_id");

      Map<String, Object> cancelLow = dispatch(db, sCross, P12EconomyService.OP_CASHSHOP_CANCEL_PURCHASE,
          new PacketWriter().u64(lowStorage).toByteArray());
      check(((Number) cancelLow.get("Result")).intValue() == 0, "cancel low-price order succeeds");
      check(queryLong(db, "SELECT cash_point FROM account WHERE id=15") == 4000L,
          "canceling 500 order refunds exact 500 (not 1000 from latest order)");
      check("VOIDED".equals(queryString(db,
              "SELECT status FROM p12_cashshop_point_ledger WHERE purchase_log_id=?", lowLogId)),
          "low-price order rebate is VOIDED");
      check("PENDING".equals(queryString(db,
              "SELECT status FROM p12_cashshop_point_ledger WHERE purchase_log_id=?", highLogId)),
          "high-price order rebate remains PENDING");

      // 5. 历史无 purchase_log_id 旧数据：有待领返点时阻断；无待领返点时保守退 MIN(price_point)
      exec(db, "INSERT INTO cash_purchase_log(account_id,character_id,product_id,price_point,"
          + "cash_point_after,result) VALUES"
          + "(16,1601,'solo_refundable_flex',500,4500,'OK'),"
          + "(16,1601,'solo_refundable_flex',1000,3500,'OK')");
      exec(db, "INSERT INTO character_cash_storage(id,character_id,item_row_id,product_id,status,tab,stack_count,purchase_log_id)"
          + " VALUES(9601,1601,9003,'solo_refundable_flex','STORED','PURCHASE',1,0)");
      exec(db, "INSERT INTO p12_cashshop_point_ledger(purchase_log_id,account_id,character_id,"
          + "oid_product,spent_points,rebate_points,status,created_at,claimed_at,updated_at)"
          + " VALUES(999991,16,1601,2003,500,25,'PENDING',1000,0,0)");
      Map<String, Object> legacyBlocked = dispatch(db, sLegacy, P12EconomyService.OP_CASHSHOP_CANCEL_PURCHASE,
          new PacketWriter().u64(9601L).toByteArray());
      check(((Number) legacyBlocked.get("Result")).intValue() == 1,
          "legacy unlinked cancel rejected while account has PENDING rebate");
      exec(db, "UPDATE p12_cashshop_point_ledger SET status='VOIDED' WHERE purchase_log_id=999991");
      Map<String, Object> legacyOk = dispatch(db, sLegacy, P12EconomyService.OP_CASHSHOP_CANCEL_PURCHASE,
          new PacketWriter().u64(9601L).toByteArray());
      check(((Number) legacyOk.get("Result")).intValue() == 0,
          "legacy unlinked cancel succeeds when no PENDING rebate exists");
      check(queryLong(db, "SELECT cash_point FROM account WHERE id=16") == 5500L,
          "legacy unlinked cancel conservatively refunds MIN(price_point)=500");

      // 全库复式账本配平审计
      check(queryLong(db, "SELECT count(*) FROM (SELECT tx_id,pair_no FROM economy_cash_double_entry_journal"
              + " GROUP BY tx_id,pair_no HAVING count(*)<>2 OR sum(delta_amount)<>0)") == 0L,
          "all order-bound refund & rebate cash journal pairs are strictly balanced");
    } finally {
      P12WaveRouter.shutdownBatchEngine(db);
      P12EconomyService.clearArbitrageCache(db);
      db.close();
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(Path.of(dbPath + "-wal"));
      Files.deleteIfExists(Path.of(dbPath + "-shm"));
    }
  }

  private static void seedBattlePassDirectWhitelistDb(Database db) throws Exception {
    exec(db, "CREATE TABLE account(id INTEGER PRIMARY KEY, login TEXT UNIQUE,"
        + " cash_point INTEGER NOT NULL DEFAULT 0, banned INTEGER NOT NULL DEFAULT 0)");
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
    exec(db, "CREATE TABLE battle_pass_progress(character_id INTEGER NOT NULL, season_id TEXT NOT NULL,"
        + " current_level INTEGER NOT NULL DEFAULT 1, current_exp INTEGER NOT NULL DEFAULT 0,"
        + " unlocked_step INTEGER NOT NULL DEFAULT 1, max_unlocked_grade INTEGER NOT NULL DEFAULT 1,"
        + " royal_unlocked INTEGER NOT NULL DEFAULT 0, updated_at TEXT DEFAULT CURRENT_TIMESTAMP,"
        + " PRIMARY KEY(character_id, season_id))");
    seedOfficialDirectCatalog(db);
    exec(db, "INSERT INTO account VALUES(1,'BpAlice',1000,0),(2,'BpBob',1000,0)");
    exec(db, "INSERT INTO game_character VALUES"
        + "(501,1,'BpAlice',1,10000,0,NULL,'now'),(502,2,'BpBob',1,10000,0,NULL,'now')");
    // cash_product 同时放置碰撞 OID(104100701) 与合法战令 OID(9051)，验证直购命中非白名单时不回退
    exec(db, "INSERT INTO cash_product(product_id,oid_product,category,price_point,on_shelf,is_cash_usable) VALUES"
        + "('battle_pass_shadow_104100701',104100701,'BATTLE_PASS',100,1,1),"
        + "('battle_pass_s1_official',9051,'BATTLE_PASS',680,1,1)");
    exec(db, "INSERT INTO direct_purchase_product(oid_product,product_id,product_name,item_count,usable_class,"
        + "price,discount_price,category,expire_product,kpoint_limit,account_max_quantity,purchase_interval,"
        + "sale_period_micros,is_refundable,is_presentable,is_cash_usable,is_kpoint_usable,is_mileage_usable,"
        + "is_gold_usable,is_relation_sort_desc,product_type,product_tag,limit_product_count,sold_count,"
        + "order_category,limit_week,limit_time,is_buyable_vip,enabled,source_sha256,source) VALUES"
        + "(9052,'battle_pass_direct_s1','赛季战令直购包',1,0,880,880,'BATTLE_PASS',0,0,0,0,"
        + "271389657600000000,0,0,1,0,0,0,0,1,0,0,0,1,'','',0,1,'test-sha','test')");
  }

  private static void verifyDiscountCouponPolicyOwnershipAndOrderBindingClosure(Path dir)
      throws Exception {
    Path dbPath = dir.resolve("coupon_policy_ownership_order_binding.db");
    Database db = new Database(dbPath.toString());
    try {
      exec(db, "CREATE TABLE account(id INTEGER PRIMARY KEY, login TEXT UNIQUE,"
          + " cash_point INTEGER NOT NULL DEFAULT 0, bound_cash_point INTEGER NOT NULL DEFAULT 0,"
          + " banned INTEGER NOT NULL DEFAULT 0)");
      exec(db, "CREATE TABLE account_vip(account_id INTEGER PRIMARY KEY,"
          + " vip_step INTEGER NOT NULL DEFAULT 0, membership_expire TEXT DEFAULT '',"
          + " noble_ticket_expire TEXT DEFAULT '')");
      exec(db, "CREATE TABLE game_character(id INTEGER PRIMARY KEY, account_id INTEGER,"
          + " name TEXT, class_id INTEGER NOT NULL DEFAULT 1, level INTEGER NOT NULL DEFAULT 1,"
          + " gold INTEGER NOT NULL DEFAULT 0, dia INTEGER NOT NULL DEFAULT 0,"
          + " delete_at TEXT, updated_at TEXT)");
      exec(db, "CREATE TABLE cash_product(product_id TEXT PRIMARY KEY, oid_product INTEGER,"
          + " item_row_id INTEGER DEFAULT 1, item_id TEXT DEFAULT '',"
          + " category TEXT DEFAULT '', product_name TEXT DEFAULT '',"
          + " price_point INTEGER, discount_price INTEGER DEFAULT 0,"
          + " on_shelf INTEGER DEFAULT 1, is_cash_usable INTEGER DEFAULT 1,"
          + " is_gold_usable INTEGER DEFAULT 0, usable_class INTEGER DEFAULT 0,"
          + " min_level INTEGER DEFAULT 0, max_level INTEGER DEFAULT 0,"
          + " is_buyable_vip INTEGER DEFAULT 0, is_refundable INTEGER DEFAULT 0,"
          + " item_count INTEGER DEFAULT 1, sale_period_start TEXT DEFAULT '',"
          + " sale_period_end TEXT DEFAULT '', limit_week TEXT DEFAULT '',"
          + " limit_time TEXT DEFAULT '', purchase_limit INTEGER DEFAULT 0,"
          + " account_max_quantity INTEGER DEFAULT 0, purchase_interval INTEGER DEFAULT 0,"
          + " sold_count INTEGER DEFAULT 0, limit_product_count INTEGER DEFAULT 0)");
      exec(db, "CREATE TABLE cash_purchase_log(id INTEGER PRIMARY KEY AUTOINCREMENT,"
          + " account_id INTEGER, character_id INTEGER, product_id TEXT,"
          + " price_point INTEGER, cash_point_after INTEGER, result TEXT,"
          + " at TEXT DEFAULT CURRENT_TIMESTAMP)");
      exec(db, "CREATE TABLE character_cash_storage(id INTEGER PRIMARY KEY AUTOINCREMENT,"
          + " character_id INTEGER, item_row_id INTEGER, item_id TEXT DEFAULT '',"
          + " product_id TEXT, status TEXT, tab TEXT, slot_index INTEGER DEFAULT 0,"
          + " stack_count INTEGER DEFAULT 1, purchase_log_id INTEGER)");

      exec(db, "INSERT INTO account(id,login,cash_point,bound_cash_point,banned) VALUES"
          + "(1,'CouponOwner',50000,0,0),(2,'CouponOther',50000,0,0)");
      exec(db, "INSERT INTO game_character(id,account_id,name,class_id,level,gold,dia,delete_at,updated_at) VALUES"
          + "(101,1,'CharLv30A',1,30,1000,0,NULL,'now'),"
          + "(102,1,'CharLv30B',1,30,1000,0,NULL,'now'),"
          + "(201,2,'OtherChar',1,30,1000,0,NULL,'now')");

      long hugeOverflowPrice = (1L << 60) + 1000L;
      long overIntPrice = (1L << 32) + 1000L;
      long nearMaxDiv10 = Long.MAX_VALUE / 10L;
      exec(db, "INSERT INTO cash_product(product_id,oid_product,item_row_id,item_id,category,"
          + "product_name,price_point,discount_price,on_shelf,is_cash_usable,min_level,max_level,"
          + "is_refundable,item_count,purchase_limit,account_max_quantity,purchase_interval,"
          + "sold_count,limit_product_count) VALUES"
          + "('cp_role_lim',30001,301,'item_role_lim','AVATAR','RoleLim',1000,0,1,1,0,0,0,1,1,0,0,0,0),"
          + "('cp_acct_lim',30002,302,'item_acct_lim','AVATAR','AcctLim',1000,0,1,1,0,0,0,1,0,1,0,0,0),"
          + "('cp_cooldown',30003,303,'item_cooldown','AVATAR','Cooldown',1000,0,1,1,0,0,0,1,0,0,7,0,0),"
          + "('cp_min_lv50',30004,304,'item_min_lv50','AVATAR','MinLv50',1000,0,1,1,50,0,0,1,0,0,0,0,0),"
          + "('cp_max_lv10',30005,305,'item_max_lv10','AVATAR','MaxLv10',1000,0,1,1,0,10,0,1,0,0,0,0,0),"
          + "('cp_stock_1',30006,306,'item_stock_1','AVATAR','Stock1',1000,0,1,1,0,0,0,1,0,0,0,0,1),"
          + "('cp_overflow_mul',30007,307,'item_ovf_mul','AVATAR','OvfMul'," + hugeOverflowPrice + ",0,1,1,0,0,0,1,0,0,0,0,0),"
          + "('cp_overflow_int',30008,308,'item_ovf_int','AVATAR','OvfInt'," + overIntPrice + ",0,1,1,0,0,0,1,0,0,0,0,0),"
          + "('cp_overflow_max10',30009,309,'item_ovf_max10','AVATAR','OvfMax10'," + nearMaxDiv10 + ",0,1,1,0,0,0,1,0,0,0,0,0),"
          + "('cp_refundable',30010,310,'item_refund','AVATAR','Refundable',1000,0,1,1,0,0,1,1,0,0,0,0,5)");

      P12WaveStateDao dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
      Session ownerA = makeSession(101, 1L, "CouponOwner");
      Session ownerB = makeSession(102, 1L, "CouponOwner");
      Session wrongAccount = makeSession(101, 1L, "CouponOther");
      long futureMs = System.currentTimeMillis() + 86_400_000L;

      // Seed coupon table via first rejected call or explicit schema creation
      exec(db, "CREATE TABLE IF NOT EXISTS p12_cashshop_coupon("
          + "coupon_id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL,"
          + " target_oid_product INTEGER NOT NULL DEFAULT 0, discount_rate INTEGER NOT NULL DEFAULT 0,"
          + " expires_at INTEGER NOT NULL DEFAULT 0, status TEXT NOT NULL DEFAULT 'AVAILABLE',"
          + " used_at INTEGER NOT NULL DEFAULT 0, used_oid_product INTEGER NOT NULL DEFAULT 0)");
      exec(db, "INSERT INTO p12_cashshop_coupon(coupon_id,character_id,target_oid_product,"
          + "discount_rate,expires_at,status) VALUES"
          + "(801,101,30001,20," + futureMs + ",'AVAILABLE'),"
          + "(802,101,30001,20," + futureMs + ",'AVAILABLE'),"
          + "(803,101,30002,20," + futureMs + ",'AVAILABLE'),"
          + "(804,102,30002,20," + futureMs + ",'AVAILABLE'),"
          + "(805,101,30003,20," + futureMs + ",'AVAILABLE'),"
          + "(806,101,30003,20," + futureMs + ",'AVAILABLE'),"
          + "(807,101,30004,20," + futureMs + ",'AVAILABLE'),"
          + "(808,101,30005,20," + futureMs + ",'AVAILABLE'),"
          + "(809,101,30006,20," + futureMs + ",'AVAILABLE'),"
          + "(810,101,30006,20," + futureMs + ",'AVAILABLE'),"
          + "(811,101,30010,20," + futureMs + ",'AVAILABLE'),"
          + "(812,101,30007,20," + futureMs + ",'AVAILABLE'),"
          + "(813,101,30008,20," + futureMs + ",'AVAILABLE'),"
          + "(814,101,30009,20," + futureMs + ",'AVAILABLE'),"
          + "(815,101,30010,25," + futureMs + ",'AVAILABLE'),"
          + "(816,101,30010,100," + futureMs + ",'AVAILABLE'),"
          + "(817,101,30010,20," + futureMs + ",'AVAILABLE')");

      // 1. Role purchase_limit=1: first succeeds, second rejected with full rollback
      check(((Number) dispatchCashShopOverrides(dao, ownerA, P12EconomyService.OP_CASHSHOP_USE_COUPON,
              new PacketWriter().u32(801).u32(30001).toByteArray()).get("Result")).intValue() == 0,
          "0xE700 first purchase within role purchase_limit=1 succeeds");
      long cashAfterRole1 = queryLong(db, "SELECT cash_point FROM account WHERE id=1");
      long storageAfterRole1 = queryLong(db, "SELECT COUNT(*) FROM character_cash_storage WHERE character_id=101");
      check(((Number) dispatchCashShopOverrides(dao, ownerA, P12EconomyService.OP_CASHSHOP_USE_COUPON,
              new PacketWriter().u32(802).u32(30001).toByteArray()).get("Result")).intValue() == 1,
          "0xE700 rejects second coupon purchase exceeding role purchase_limit=1");
      check("AVAILABLE".equals(queryString(db, "SELECT status FROM p12_cashshop_coupon WHERE coupon_id=802")),
          "role limit rejection preserves second coupon AVAILABLE");
      check(queryLong(db, "SELECT cash_point FROM account WHERE id=1") == cashAfterRole1
              && queryLong(db, "SELECT COUNT(*) FROM character_cash_storage WHERE character_id=101") == storageAfterRole1,
          "role limit rejection leaves cash_point and storage count unchanged");

      // 2. Account account_max_quantity=1: first succeeds on char 101, second rejected on char 102
      check(((Number) dispatchCashShopOverrides(dao, ownerA, P12EconomyService.OP_CASHSHOP_USE_COUPON,
              new PacketWriter().u32(803).u32(30002).toByteArray()).get("Result")).intValue() == 0,
          "0xE700 first purchase within account_max_quantity=1 succeeds");
      long cashAfterAcct1 = queryLong(db, "SELECT cash_point FROM account WHERE id=1");
      check(((Number) dispatchCashShopOverrides(dao, ownerB, P12EconomyService.OP_CASHSHOP_USE_COUPON,
              new PacketWriter().u32(804).u32(30002).toByteArray()).get("Result")).intValue() == 1,
          "0xE700 rejects second coupon purchase across account exceeding account_max_quantity=1");
      check("AVAILABLE".equals(queryString(db, "SELECT status FROM p12_cashshop_coupon WHERE coupon_id=804")),
          "account limit rejection preserves coupon 804 AVAILABLE");
      check(queryLong(db, "SELECT cash_point FROM account WHERE id=1") == cashAfterAcct1
              && queryLong(db, "SELECT COUNT(*) FROM character_cash_storage WHERE character_id=102") == 0L,
          "account limit rejection leaves cash_point and char 102 storage unchanged");

      // 3. Purchase cooldown purchase_interval=7: first succeeds, immediate second rejected
      check(((Number) dispatchCashShopOverrides(dao, ownerA, P12EconomyService.OP_CASHSHOP_USE_COUPON,
              new PacketWriter().u32(805).u32(30003).toByteArray()).get("Result")).intValue() == 0,
          "0xE700 first purchase on purchase_interval=7 succeeds");
      long cashAfterCd1 = queryLong(db, "SELECT cash_point FROM account WHERE id=1");
      check(((Number) dispatchCashShopOverrides(dao, ownerA, P12EconomyService.OP_CASHSHOP_USE_COUPON,
              new PacketWriter().u32(806).u32(30003).toByteArray()).get("Result")).intValue() == 1,
          "0xE700 rejects immediate second coupon purchase during 7-day cooldown");
      check("AVAILABLE".equals(queryString(db, "SELECT status FROM p12_cashshop_coupon WHERE coupon_id=806"))
              && queryLong(db, "SELECT cash_point FROM account WHERE id=1") == cashAfterCd1,
          "cooldown rejection rolls back coupon and cash_point");

      // 4. Level range min_level=50 and max_level=10 reject Lv.30 character
      check(((Number) dispatchCashShopOverrides(dao, ownerA, P12EconomyService.OP_CASHSHOP_USE_COUPON,
              new PacketWriter().u32(807).u32(30004).toByteArray()).get("Result")).intValue() == 1,
          "0xE700 rejects Lv.30 character when min_level=50");
      check(((Number) dispatchCashShopOverrides(dao, ownerA, P12EconomyService.OP_CASHSHOP_USE_COUPON,
              new PacketWriter().u32(808).u32(30005).toByteArray()).get("Result")).intValue() == 1,
          "0xE700 rejects Lv.30 character when max_level=10");
      check("AVAILABLE".equals(queryString(db, "SELECT status FROM p12_cashshop_coupon WHERE coupon_id=807"))
              && "AVAILABLE".equals(queryString(db, "SELECT status FROM p12_cashshop_coupon WHERE coupon_id=808"))
              && queryLong(db, "SELECT cash_point FROM account WHERE id=1") == cashAfterCd1,
          "level gate rejections roll back coupons and cash_point");

      // 5. Global stock limit_product_count=1: first increments sold_count to 1, second rejected
      check(((Number) dispatchCashShopOverrides(dao, ownerA, P12EconomyService.OP_CASHSHOP_USE_COUPON,
              new PacketWriter().u32(809).u32(30006).toByteArray()).get("Result")).intValue() == 0,
          "0xE700 first purchase on limit_product_count=1 succeeds");
      check(queryLong(db, "SELECT sold_count FROM cash_product WHERE product_id='cp_stock_1'") == 1L,
          "0xE700 atomically increments cash_product.sold_count to 1");
      long cashAfterStock1 = queryLong(db, "SELECT cash_point FROM account WHERE id=1");
      check(((Number) dispatchCashShopOverrides(dao, ownerA, P12EconomyService.OP_CASHSHOP_USE_COUPON,
              new PacketWriter().u32(810).u32(30006).toByteArray()).get("Result")).intValue() == 1,
          "0xE700 rejects second coupon purchase when global stock is exhausted");
      check(queryLong(db, "SELECT sold_count FROM cash_product WHERE product_id='cp_stock_1'") == 1L
              && "AVAILABLE".equals(queryString(db, "SELECT status FROM p12_cashshop_coupon WHERE coupon_id=810"))
              && queryLong(db, "SELECT cash_point FROM account WHERE id=1") == cashAfterStock1,
          "sold-out rejection keeps sold_count=1, coupon AVAILABLE, and cash_point unchanged");

      // 6. Session account ownership mismatch rejected with zero state changes
      long soldBeforeMismatch = queryLong(db, "SELECT sold_count FROM cash_product WHERE product_id='cp_refundable'");
      check(((Number) dispatchCashShopOverrides(dao, wrongAccount, P12EconomyService.OP_CASHSHOP_USE_COUPON,
              new PacketWriter().u32(811).u32(30010).toByteArray()).get("Result")).intValue() == 1,
          "0xE700 rejects mismatched session account login");
      check("AVAILABLE".equals(queryString(db, "SELECT status FROM p12_cashshop_coupon WHERE coupon_id=811"))
              && queryLong(db, "SELECT cash_point FROM account WHERE id=1") == cashAfterStock1
              && queryLong(db, "SELECT sold_count FROM cash_product WHERE product_id='cp_refundable'") == soldBeforeMismatch,
          "ownership mismatch leaves coupon, cash_point, and sold_count untouched");

      // 7. Discounted price overflow protection (both via 0xE700 and direct useDiscountCouponInTx)
      check(((Number) dispatchCashShopOverrides(dao, ownerA, P12EconomyService.OP_CASHSHOP_USE_COUPON,
              new PacketWriter().u32(812).u32(30007).toByteArray()).get("Result")).intValue() == 1,
          "0xE700 rejects multiplication-overflow price_point ((1<<60)+1000)");
      check(((Number) dispatchCashShopOverrides(dao, ownerA, P12EconomyService.OP_CASHSHOP_USE_COUPON,
              new PacketWriter().u32(813).u32(30008).toByteArray()).get("Result")).intValue() == 1,
          "0xE700 rejects >Integer.MAX_VALUE price_point ((1<<32)+1000)");
      check(((Number) dispatchCashShopOverrides(dao, ownerA, P12EconomyService.OP_CASHSHOP_USE_COUPON,
              new PacketWriter().u32(814).u32(30009).toByteArray()).get("Result")).intValue() == 1,
          "0xE700 rejects Long.MAX_VALUE/10 price_point");
      var inTxMethod = Class.forName("org.jfzr.feature.P12EntitlementTransactions")
          .getDeclaredMethod("useDiscountCouponInTx",
              Connection.class, int.class, long.class, long.class, String.class, long.class);
      inTxMethod.setAccessible(true);
      boolean directOverflowRejected = false;
      try (Connection conn = db.open()) {
        inTxMethod.invoke(null, conn, 101, 812L, 30007L, "CouponOwner", System.currentTimeMillis());
      } catch (java.lang.reflect.InvocationTargetException wrapped) {
        directOverflowRejected = wrapped.getCause() instanceof P12WaveStateDao.BusinessRejectionException;
      }
      check(directOverflowRejected,
          "direct useDiscountCouponInTx throws BusinessRejectionException on overflow price_point");
      check("AVAILABLE".equals(queryString(db, "SELECT status FROM p12_cashshop_coupon WHERE coupon_id=812"))
              && "AVAILABLE".equals(queryString(db, "SELECT status FROM p12_cashshop_coupon WHERE coupon_id=813"))
              && "AVAILABLE".equals(queryString(db, "SELECT status FROM p12_cashshop_coupon WHERE coupon_id=814"))
              && queryLong(db, "SELECT cash_point FROM account WHERE id=1") == cashAfterStock1,
          "overflow rejections preserve coupons AVAILABLE and cash_point unchanged");

      // 8. Order binding & end-to-end cancelPurchase refund + sold_count decrement + rebate void
      long cashBeforeRefundable = queryLong(db, "SELECT cash_point FROM account WHERE id=1");
      check(((Number) dispatchCashShopOverrides(dao, ownerA, P12EconomyService.OP_CASHSHOP_USE_COUPON,
              new PacketWriter().u32(815).u32(30010).toByteArray()).get("Result")).intValue() == 0,
          "0xE700 refundable product purchase with 25% coupon succeeds (pays 750)");
      check(queryLong(db, "SELECT cash_point FROM account WHERE id=1") == cashBeforeRefundable - 750L,
          "0xE700 deducts exact discounted price 750");
      check(queryLong(db, "SELECT sold_count FROM cash_product WHERE product_id='cp_refundable'") == 1L,
          "0xE700 increments sold_count to 1 on refundable product");
      long storageId = queryLong(db, "SELECT id FROM character_cash_storage"
          + " WHERE character_id=101 AND product_id='cp_refundable' AND status='STORED'");
      long purchaseLogId = queryLong(db, "SELECT purchase_log_id FROM character_cash_storage WHERE id=?", storageId);
      check(storageId > 0L && purchaseLogId > 0L,
          "0xE700 writes non-null purchase_log_id onto character_cash_storage");
      check(queryLong(db, "SELECT paid_cash_point FROM cash_purchase_log WHERE id=?", purchaseLogId) == 750L
              && queryLong(db, "SELECT paid_bound_cash_point FROM cash_purchase_log WHERE id=?", purchaseLogId) == 0L,
          "0xE700 records paid_cash_point=750 and paid_bound_cash_point=0 on cash_purchase_log");
      check(queryLong(db, "SELECT cash_cost FROM cash_purchase_order_meta WHERE storage_id=? AND purchase_log_id=?",
              storageId, purchaseLogId) == 750L
              && queryLong(db, "SELECT bound_cost FROM cash_purchase_order_meta WHERE storage_id=? AND purchase_log_id=?",
              storageId, purchaseLogId) == 0L,
          "0xE700 writes matching cash_purchase_order_meta row with cash_cost=750, bound_cost=0");
      check("PENDING".equals(queryString(db,
              "SELECT status FROM p12_cashshop_point_ledger WHERE purchase_log_id=?", purchaseLogId)),
          "0xE700 binds PENDING rebate ledger row to purchase_log_id");

      check(((Number) dispatchCashShopOverrides(dao, ownerA, P12EconomyService.OP_CASHSHOP_CANCEL_PURCHASE,
              new PacketWriter().u64(storageId).toByteArray()).get("Result")).intValue() == 0,
          "0x5706 CashShopStore.cancelPurchase succeeds for 0xE700 coupon order");
      check(queryLong(db, "SELECT cash_point FROM account WHERE id=1") == cashBeforeRefundable,
          "cancelPurchase refunds exact discounted paid amount (750)");
      check(queryLong(db, "SELECT sold_count FROM cash_product WHERE product_id='cp_refundable'") == 0L,
          "cancelPurchase decrements cash_product.sold_count back to 0");
      check("REVOKED".equals(queryString(db,
              "SELECT status FROM p12_cashshop_point_ledger WHERE purchase_log_id=?", purchaseLogId))
              && queryLong(db, "SELECT rebate_points FROM p12_cashshop_point_ledger WHERE purchase_log_id=?",
                  purchaseLogId) == 0L,
          "cancelPurchase revokes PENDING point rebate bound to purchase_log_id");

      // 9. Preserved contracts: 100% discount 1-cash floor, replay rejection, insufficient balance rollback
      long cashBeforeFloor = queryLong(db, "SELECT cash_point FROM account WHERE id=1");
      check(((Number) dispatchCashShopOverrides(dao, ownerA, P12EconomyService.OP_CASHSHOP_USE_COUPON,
              new PacketWriter().u32(816).u32(30010).toByteArray()).get("Result")).intValue() == 0,
          "0xE700 100% discount coupon succeeds with 1-cash minimum floor");
      check(queryLong(db, "SELECT cash_point FROM account WHERE id=1") == cashBeforeFloor - 1L
              && queryLong(db, "SELECT sold_count FROM cash_product WHERE product_id='cp_refundable'") == 1L,
          "0xE700 100% discount deducts 1 cash and increments sold_count");
      check(((Number) dispatchCashShopOverrides(dao, ownerA, P12EconomyService.OP_CASHSHOP_USE_COUPON,
              new PacketWriter().u32(816).u32(30010).toByteArray()).get("Result")).intValue() == 1,
          "0xE700 rejects replay of consumed coupon 816");
      exec(db, "UPDATE account SET cash_point=100 WHERE id=1");
      check(((Number) dispatchCashShopOverrides(dao, ownerA, P12EconomyService.OP_CASHSHOP_USE_COUPON,
              new PacketWriter().u32(817).u32(30010).toByteArray()).get("Result")).intValue() == 1,
          "0xE700 rejects when balance is below discounted price");
      check("AVAILABLE".equals(queryString(db, "SELECT status FROM p12_cashshop_coupon WHERE coupon_id=817"))
              && queryLong(db, "SELECT cash_point FROM account WHERE id=1") == 100L
              && queryLong(db, "SELECT sold_count FROM cash_product WHERE product_id='cp_refundable'") == 1L,
          "insufficient balance rolls back coupon status, cash_point, and sold_count atomically");
    } finally {
      P12WaveRouter.shutdownBatchEngine(db);
      P12EconomyService.clearArbitrageCache(db);
      db.close();
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(Path.of(dbPath + "-wal"));
      Files.deleteIfExists(Path.of(dbPath + "-shm"));
    }
  }

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("jfzr-g11-cashshop-closure-");
    Path dbPath = dir.resolve("closure.db");
    Path unifiedDbPath = dir.resolve("unified.db");
    Database db = new Database(dbPath.toString());
    Database unifiedDb = new Database(unifiedDbPath.toString());
    try {
      if (args != null && args.length > 0 && "--coupon-only".equals(args[0])) {
        seedSchema(db);
        P12WaveStateDao dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
        seedExtendedClosureSchema(db);
        verifyDiscountCouponPolicyOwnershipAndOrderBindingClosure(dir);
        System.out.printf("{\"loopG11CouponClosureAssertions\":%d,\"status\":\"PASS\"}%n", assertions);
        return;
      }
      seedSchema(db);
      P12WaveStateDao dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
      verifySoulQuotaClosure(dbPath, db, dao);
      verifyCheckBuyableParity(db);
      verifyVipBoostStacking(db);
      verifyCashJournalAudit(db);
      verifyOfficialPeriodPackageAndRewardClosure(dbPath, db);
      seedExtendedClosureSchema(db);
      verifyCancelPurchaseClosure(db);
      verifyCatalogAndProductInfoClosure(db);
      verifyCouponAndCleanupAndGachaClosure(db, dao);
      verifyIntrusionShopTieredPricingQuotaAndShelf(dir);
      verifyContractExtendAndVipStepUp(db);
      verifyDirectCatalogClosure(dir);
      verifyStockDiscountAndWindowGuards(dir);
      verifyGachaResetCatalogGuardStockAndLedger(dir);
      verifyDirectOfferUnifiedFailClosedGuards(dir);
      verifyPointRebateLedgerClosure(dir);
      verifyBattlePassDirectOfferWhitelist(dir);
      verifyOrderBoundRefundAndRebateVoidClosure(dir);
      verifyDirectPurchaseGuardParityAndAccountBoostStacking(dir);
      verifyDiscountCouponPolicyOwnershipAndOrderBindingClosure(dir);

      seedUnifiedPrecheckSchema(unifiedDb);
      verifyUnifiedPrecheckAndBatchConstraints(unifiedDb);
      System.out.printf("{\"loopG11CashShopClosureAssertions\":%d,\"status\":\"PASS\"}%n", assertions);
    } finally {
      P12WaveRouter.shutdownBatchEngine(db);
      P12EconomyService.clearArbitrageCache(db);
      db.close();
      P12WaveRouter.shutdownBatchEngine(unifiedDb);
      P12EconomyService.clearArbitrageCache(unifiedDb);
      unifiedDb.close();
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(Path.of(dbPath + "-wal"));
      Files.deleteIfExists(Path.of(dbPath + "-shm"));
      Files.deleteIfExists(unifiedDbPath);
      Files.deleteIfExists(Path.of(unifiedDbPath + "-wal"));
      Files.deleteIfExists(Path.of(unifiedDbPath + "-shm"));
      Files.deleteIfExists(dir);
    }
  }
}
