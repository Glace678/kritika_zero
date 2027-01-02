// 【模块职责】定向验证官方周期礼包 0x0040/0x0353 售卖截止窗一致性和 0x3287 过期权益过滤。
// 【上游入口与下游输出】在隔离临时 SQLite 与城镇会话上分发 P12 商城协议，校验回包、扣款、排期与入库状态。
// 【线程模型与不变量】单测独占临时库，验证过期/负值窗零扣款、有效窗正常写入及 oidProduct=0 跳过过期礼包。
// 【安全修改指南】以 javac 编译并以 java -ea PeriodPackageSaleWindowAndExpiredClaimRegression 运行，不改原版数据。

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.feature.P12EconomyService;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleProtocolDefaults;
import org.jfzr.session.Session;

public final class PeriodPackageSaleWindowAndExpiredClaimRegression {
  private static final int S2C_PERIOD_PKG_REWARD_RESULT = 0x7E09;
  private static final long OID_HEAVEN_MEMORY = 121008446L;
  private static final long OID_PET_FINANCE = 121008689L;
  private static final int CLAIM_OK = 0;
  private static final int CLAIM_ERR_NOT_OWNED = 1;
  private static final int CLAIM_ERR_NO_PENDING_PERIOD = 2;
  private static final int CLAIM_ERR_EXPIRED = 3;
  private static int assertions;

  private PeriodPackageSaleWindowAndExpiredClaimRegression() {}

  private static void check(boolean cond, String label) {
    assertions++;
    if (!cond) {
      throw new AssertionError("PeriodPackageSaleWindowAndExpiredClaimRegression failed: " + label);
    }
  }

  private static Session makeTownSession(
      int charId, long accountId, String name, EmbeddedChannel channel) {
    Session s = new Session("period-pkg-reg-" + charId, channel, null);
    s.characterId(charId);
    s.accountId(accountId);
    s.playerSerial(charId * 10);
    s.account(name);
    s.villageEntry(true);
    return s;
  }

  private static Map<String, Object> dispatch(Database db, Session actor, int opcode, byte[] body) {
    List<Packet> sink = new ArrayList<>();
    P12WaveRouter.dispatch(db, actor, new Packet(opcode, body), sink::add);
    if (sink.isEmpty()) {
      return Map.of();
    }
    return P12BinaryWireCodec.decodeReply(P12BinaryWireCodec.route(opcode), sink.get(0).body());
  }

  private static Map<String, Object> readSingleS2c(EmbeddedChannel channel, int expectedOpcode) {
    ByteBuf buf = channel.readOutbound();
    check(buf != null, "channel received S2C frame for 0x" + Integer.toHexString(expectedOpcode));
    byte[] frame = new byte[buf.readableBytes()];
    buf.readBytes(frame);
    buf.release();
    check(frame.length >= FrameCodec.HEADER_LEN, "outbound frame has valid header length");
    check(
        FrameCodec.peekOpcode(frame) == expectedOpcode,
        "outbound frame opcode matches 0x" + Integer.toHexString(expectedOpcode));
    byte[] body = Arrays.copyOfRange(frame, FrameCodec.HEADER_LEN, frame.length);
    return P12BinaryWireCodec.decodeS2c(expectedOpcode, body);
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

  private static void seedSchema(Database db) throws Exception {
    exec(db, "CREATE TABLE account(id INTEGER PRIMARY KEY, login TEXT UNIQUE,"
        + " cash_point INTEGER NOT NULL DEFAULT 0, banned INTEGER NOT NULL DEFAULT 0)");
    exec(db, "CREATE TABLE account_vip(account_id INTEGER PRIMARY KEY,"
        + " vip_step INTEGER NOT NULL DEFAULT 0, membership_expire TEXT DEFAULT '')");
    exec(db, "CREATE TABLE game_character(id INTEGER PRIMARY KEY, account_id INTEGER,"
        + " name TEXT, class_id INTEGER NOT NULL DEFAULT 1, level INTEGER NOT NULL DEFAULT 70,"
        + " gold INTEGER NOT NULL DEFAULT 0, dia INTEGER NOT NULL DEFAULT 0,"
        + " delete_at TEXT, updated_at TEXT)");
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
        + " sale_period_micros INTEGER NOT NULL DEFAULT 0,"
        + " limit_product_count INTEGER NOT NULL DEFAULT 0, sold_count INTEGER NOT NULL DEFAULT 0,"
        + " enabled INTEGER NOT NULL DEFAULT 1)");
    exec(db, "CREATE TABLE character_cash_storage(id INTEGER PRIMARY KEY AUTOINCREMENT,"
        + " character_id INTEGER NOT NULL, item_row_id INTEGER NOT NULL, item_id TEXT,"
        + " product_id TEXT, status TEXT NOT NULL DEFAULT 'STORED',"
        + " purchased_at TEXT DEFAULT CURRENT_TIMESTAMP, claimed_at TEXT,"
        + " tab TEXT NOT NULL DEFAULT 'PURCHASE', slot_index INTEGER NOT NULL DEFAULT -1,"
        + " stack_count INTEGER NOT NULL DEFAULT 1, purchase_log_id INTEGER)");
    exec(db, "INSERT INTO account VALUES(1,'Alice',50000,0),(2,'Bob',50000,0),"
        + "(3,'Carol',50000,0),(4,'Dave',50000,0),(5,'Erin',50000,0)");
    exec(db, "INSERT INTO game_character VALUES"
        + "(101,1,'Alice',1,70,0,0,NULL,'now'),(102,2,'Bob',1,70,0,0,NULL,'now'),"
        + "(103,3,'Carol',1,70,0,0,NULL,'now'),(104,4,'Dave',1,70,0,0,NULL,'now'),"
        + "(105,5,'Erin',1,70,0,0,NULL,'now')");
    exec(db, "INSERT INTO direct_purchase_product(oid_product,product_id,product_name,price,"
        + "discount_price,sale_period_micros) VALUES"
        + "(121008446,'#direct#','天界の记忆理财礼包',11600,5800,0),"
        + "(121008689,'#direct#','宠物必买理财礼包',18800,6800,0)");
  }

  private static byte[] oidBody(long oid) {
    return new PacketWriter().u32((int) oid).toByteArray();
  }

  private static int resultOf(Map<String, Object> reply) {
    return ((Number) reply.get("Result")).intValue();
  }

  private static void verifySaleWindowCases(Database db) throws Exception {
    EmbeddedChannel ch1 = new EmbeddedChannel();
    EmbeddedChannel ch2 = new EmbeddedChannel();
    try {
      Session alice = makeTownSession(101, 1L, "Alice", ch1);
      Session bob = makeTownSession(102, 2L, "Bob", ch2);
      long nowMicros = RoleProtocolDefaults.micros(LocalDateTime.now(ZoneId.of("Asia/Shanghai")));

      // Case 1: expired positive sale_period_micros rejects both 0x0353 and 0x0040
      exec(db, "UPDATE direct_purchase_product SET sale_period_micros=" + (nowMicros - 1_000_000L)
          + " WHERE oid_product=" + OID_HEAVEN_MEMORY);
      long cashBefore = queryLong(db, "SELECT cash_point FROM account WHERE id=1");
      check(resultOf(dispatch(db, alice, P12EconomyService.OP_CASHSHOP_CHECK_BUYABLE,
          oidBody(OID_HEAVEN_MEMORY))) == 1, "case1: 0x0353 rejects expired positive sale_period_micros");
      check(resultOf(dispatch(db, alice, P12EconomyService.OP_CASHSHOP_PERIOD_PKG,
          oidBody(OID_HEAVEN_MEMORY))) == 1, "case1: 0x0040 rejects expired positive sale_period_micros");
      check(queryLong(db, "SELECT cash_point FROM account WHERE id=1") == cashBefore,
          "case1: expired positive window deducts zero cash");
      check(queryLong(db, "SELECT COUNT(*) FROM p12_period_package_schedule WHERE character_id=101") == 0L,
          "case1: expired positive window writes zero schedule rows");

      // Case 2: negative sale_period_micros=-1 rejects both 0x0353 and 0x0040
      exec(db, "UPDATE direct_purchase_product SET sale_period_micros=-1"
          + " WHERE oid_product=" + OID_PET_FINANCE);
      check(resultOf(dispatch(db, alice, P12EconomyService.OP_CASHSHOP_CHECK_BUYABLE,
          oidBody(OID_PET_FINANCE))) == 1, "case2: 0x0353 rejects negative sale_period_micros");
      check(resultOf(dispatch(db, alice, P12EconomyService.OP_CASHSHOP_PERIOD_PKG,
          oidBody(OID_PET_FINANCE))) == 1, "case2: 0x0040 rejects negative sale_period_micros");
      check(queryLong(db, "SELECT cash_point FROM account WHERE id=1") == cashBefore,
          "case2: negative window deducts zero cash");
      check(queryLong(db, "SELECT COUNT(*) FROM p12_period_package_schedule WHERE character_id=101") == 0L,
          "case2: negative window writes zero schedule rows");

      // Case 3: permanent (0) and future sale_period_micros allow 0x0040 with normalized product_id
      exec(db, "UPDATE direct_purchase_product SET sale_period_micros=0"
          + " WHERE oid_product=" + OID_HEAVEN_MEMORY);
      check(resultOf(dispatch(db, alice, P12EconomyService.OP_CASHSHOP_PERIOD_PKG,
          oidBody(OID_HEAVEN_MEMORY))) == 0, "case3: 0x0040 allows sale_period_micros=0");
      check(queryLong(db, "SELECT cash_point FROM account WHERE id=1") == cashBefore - 5800L,
          "case3: permanent window deducts exact discount price 5800");
      check(queryLong(db, "SELECT COUNT(*) FROM p12_period_package_schedule"
          + " WHERE character_id=101 AND oid_product=121008446") == 7L,
          "case3: permanent window writes 7 schedule rows");
      check(queryLong(db, "SELECT COUNT(*) FROM cash_purchase_log"
          + " WHERE character_id=101 AND product_id='period_package:121008446'") == 1L,
          "case3: permanent window logs normalized product_id");

      long bobCashBefore = queryLong(db, "SELECT cash_point FROM account WHERE id=2");
      exec(db, "UPDATE direct_purchase_product SET sale_period_micros=" + (nowMicros + 3_600_000_000L)
          + " WHERE oid_product=" + OID_HEAVEN_MEMORY);
      check(resultOf(dispatch(db, bob, P12EconomyService.OP_CASHSHOP_PERIOD_PKG,
          oidBody(OID_HEAVEN_MEMORY))) == 0, "case3: 0x0040 allows future sale_period_micros");
      check(queryLong(db, "SELECT cash_point FROM account WHERE id=2") == bobCashBefore - 5800L,
          "case3: future window deducts exact discount price 5800");
      check(queryLong(db, "SELECT COUNT(*) FROM p12_period_package_schedule"
          + " WHERE character_id=102 AND oid_product=121008446") == 7L,
          "case3: future window writes 7 schedule rows");
      check(queryLong(db, "SELECT COUNT(*) FROM cash_purchase_log"
          + " WHERE character_id=102 AND product_id='period_package:121008446'") == 1L,
          "case3: future window logs normalized product_id");
    } finally {
      ch1.finishAndReleaseAll();
      ch2.finishAndReleaseAll();
    }
  }

  private static void verifyDefaultClaimSkipsExpired(Database db) throws Exception {
    EmbeddedChannel ch3 = new EmbeddedChannel();
    try {
      Session carol = makeTownSession(103, 3L, "Carol", ch3);
      exec(db, "UPDATE direct_purchase_product SET sale_period_micros=0"
          + " WHERE oid_product IN (121008446, 121008689)");

      // Case 4: buy A (121008446) and B (121008689), expire A, default claim 0x3287(0) claims B
      check(resultOf(dispatch(db, carol, P12EconomyService.OP_CASHSHOP_PERIOD_PKG,
          oidBody(OID_HEAVEN_MEMORY))) == 0, "case4: Carol buys package A");
      check(resultOf(dispatch(db, carol, P12EconomyService.OP_CASHSHOP_PERIOD_PKG,
          oidBody(OID_PET_FINANCE))) == 0, "case4: Carol buys package B");
      exec(db, "UPDATE p12_cashshop_entitlement SET expires_at=1"
          + " WHERE character_id=103 AND product_key='period_package:121008446'");

      dispatch(db, carol, P12EconomyService.OP_CASHSHOP_PERIOD_PKG_REWARD, oidBody(0L));
      check(resultOf(readSingleS2c(ch3, S2C_PERIOD_PKG_REWARD_RESULT)) == CLAIM_OK,
          "case4: 0x3287(oidProduct=0) skips expired A and claims active B");
      check(queryLong(db, "SELECT COUNT(*) FROM p12_period_package_schedule"
          + " WHERE character_id=103 AND oid_product=121008689 AND period_index=1 AND claimed_at > 0") == 1L,
          "case4: package B period 1 marked claimed");
      check(queryLong(db, "SELECT COUNT(*) FROM character_cash_storage"
          + " WHERE character_id=103 AND item_id='period_pkg_pet_finance' AND status='STORED'") == 1L,
          "case4: package B reward granted into cash storage");
      check(queryLong(db, "SELECT COUNT(*) FROM p12_period_package_schedule"
          + " WHERE character_id=103 AND oid_product=121008446 AND claimed_at IS NOT NULL") == 0L,
          "case4: expired package A remains unclaimed");

      // Second default claim same day: B period 2 locked, A still expired & unclaimed -> CLAIM_ERR_EXPIRED(3)
      dispatch(db, carol, P12EconomyService.OP_CASHSHOP_PERIOD_PKG_REWARD, oidBody(0L));
      check(resultOf(readSingleS2c(ch3, S2C_PERIOD_PKG_REWARD_RESULT)) == CLAIM_ERR_EXPIRED,
          "case4: repeat 0x3287(0) returns CLAIM_ERR_EXPIRED when only expired A remains unlocked");
      check(queryLong(db, "SELECT COUNT(*) FROM character_cash_storage WHERE character_id=103") == 1L,
          "case4: repeat 0x3287(0) grants zero duplicate rewards");

      // After A is cleaned (claimed_at=-1), default claim returns CLAIM_ERR_NO_PENDING_PERIOD(2)
      exec(db, "UPDATE p12_period_package_schedule SET claimed_at=-1"
          + " WHERE character_id=103 AND oid_product=121008446 AND claimed_at IS NULL");
      dispatch(db, carol, P12EconomyService.OP_CASHSHOP_PERIOD_PKG_REWARD, oidBody(0L));
      check(resultOf(readSingleS2c(ch3, S2C_PERIOD_PKG_REWARD_RESULT)) == CLAIM_ERR_NO_PENDING_PERIOD,
          "case4: after expired A cleaned, 0x3287(0) returns CLAIM_ERR_NO_PENDING_PERIOD");
      check(queryLong(db, "SELECT COUNT(*) FROM character_cash_storage WHERE character_id=103") == 1L,
          "case4: no-pending 0x3287(0) grants zero duplicate rewards");
    } finally {
      ch3.finishAndReleaseAll();
    }
  }

  private static void verifyExplicitAndAdjacentCases(Database db) throws Exception {
    EmbeddedChannel ch4 = new EmbeddedChannel();
    EmbeddedChannel ch5 = new EmbeddedChannel();
    try {
      Session dave = makeTownSession(104, 4L, "Dave", ch4);
      Session erin = makeTownSession(105, 5L, "Erin", ch5);

      // Case 5a: unowned character returns CLAIM_ERR_NOT_OWNED(1)
      dispatch(db, erin, P12EconomyService.OP_CASHSHOP_PERIOD_PKG_REWARD, oidBody(0L));
      check(resultOf(readSingleS2c(ch5, S2C_PERIOD_PKG_REWARD_RESULT)) == CLAIM_ERR_NOT_OWNED,
          "case5: unowned 0x3287(0) returns CLAIM_ERR_NOT_OWNED");
      dispatch(db, erin, P12EconomyService.OP_CASHSHOP_PERIOD_PKG_REWARD, oidBody(OID_HEAVEN_MEMORY));
      check(resultOf(readSingleS2c(ch5, S2C_PERIOD_PKG_REWARD_RESULT)) == CLAIM_ERR_NOT_OWNED,
          "case5: unowned 0x3287(explicit) returns CLAIM_ERR_NOT_OWNED");

      // Case 5b: explicit 0x3287 on expired package returns CLAIM_ERR_EXPIRED(3)
      check(resultOf(dispatch(db, dave, P12EconomyService.OP_CASHSHOP_PERIOD_PKG,
          oidBody(OID_HEAVEN_MEMORY))) == 0, "case5: Dave buys 121008446");
      String oldPurchaseId = queryString(db,
          "SELECT purchase_id FROM p12_period_package_schedule"
              + " WHERE character_id=104 AND oid_product=121008446 LIMIT 1");
      exec(db, "UPDATE p12_cashshop_entitlement SET expires_at=1"
          + " WHERE character_id=104 AND product_key='period_package:121008446'");
      dispatch(db, dave, P12EconomyService.OP_CASHSHOP_PERIOD_PKG_REWARD, oidBody(OID_HEAVEN_MEMORY));
      check(resultOf(readSingleS2c(ch4, S2C_PERIOD_PKG_REWARD_RESULT)) == CLAIM_ERR_EXPIRED,
          "case5: explicit 0x3287 on expired package returns CLAIM_ERR_EXPIRED");
      check(queryLong(db, "SELECT COUNT(*) FROM character_cash_storage WHERE character_id=104") == 0L,
          "case5: expired explicit 0x3287 grants zero rewards");

      // Case 5c: repurchase after expiry invalidates old purchase_id (-1) and claims only new purchase_id
      exec(db, "UPDATE p12_cashshop_quota SET expires_at=1"
          + " WHERE character_id=104 AND quota_key='period_package:121008446'");
      check(resultOf(dispatch(db, dave, P12EconomyService.OP_CASHSHOP_PERIOD_PKG,
          oidBody(OID_HEAVEN_MEMORY))) == 0, "case5: Dave repurchases 121008446 after expiry");
      check(queryLong(db, "SELECT COUNT(*) FROM p12_period_package_schedule"
          + " WHERE purchase_id=? AND claimed_at=-1", oldPurchaseId) == 7L,
          "case5: repurchase marks all 7 old rows claimed_at=-1");
      String newPurchaseId = queryString(db,
          "SELECT purchase_id FROM p12_period_package_schedule"
              + " WHERE character_id=104 AND oid_product=121008446"
              + " ORDER BY created_at DESC, id DESC LIMIT 1");
      check(!newPurchaseId.equals(oldPurchaseId), "case5: repurchase creates distinct purchase_id");
      dispatch(db, dave, P12EconomyService.OP_CASHSHOP_PERIOD_PKG_REWARD, oidBody(OID_HEAVEN_MEMORY));
      check(resultOf(readSingleS2c(ch4, S2C_PERIOD_PKG_REWARD_RESULT)) == CLAIM_OK,
          "case5: 0x3287 after repurchase returns CLAIM_OK");
      check(queryLong(db, "SELECT COUNT(*) FROM p12_period_package_schedule"
          + " WHERE purchase_id=? AND period_index=1 AND claimed_at > 0", newPurchaseId) == 1L,
          "case5: new purchase_id period 1 claimed");
      check(queryLong(db, "SELECT COUNT(*) FROM p12_period_package_schedule"
          + " WHERE purchase_id=? AND claimed_at > 0", oldPurchaseId) == 0L,
          "case5: old purchase_id never claimed");
    } finally {
      ch4.finishAndReleaseAll();
      ch5.finishAndReleaseAll();
    }
  }

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("period-pkg-reg-");
    Path dbPath = tempDir.resolve("test.db");
    Database db = new Database(dbPath.toString());
    try {
      seedSchema(db);
      verifySaleWindowCases(db);
      verifyDefaultClaimSkipsExpired(db);
      verifyExplicitAndAdjacentCases(db);
      System.out.println("PASS PeriodPackageSaleWindowAndExpiredClaimRegression (" + assertions + " assertions)");
    } finally {
      P12WaveRouter.shutdownBatchEngine(db);
      db.close();
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(tempDir);
    }
  }
}
