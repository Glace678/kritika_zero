// 【模块职责】验证 L012 待定抽卡 64 槽硬上限拒单、写前惰性清理防登录帧溢出与过期时间 SQL/Java 统一契约。
// 【上下游】由 L012PendingDrawClosureTest 串联执行，也可独立运行；依赖独立临时 SQLite，不触碰共享类。
// 【线程模型与不变量】单线程固定 UTC 时钟与确定性种子；核验 0 截断丢卡、0 扣分副作用与非负微秒钳位。
// 【安全修改指南（供人类与轻量 AI 阅读）】运行前先执行 JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py。
package org.jfzr.expansion;

import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.expansion.l012.L012CardDrawStateMachine;
import org.jfzr.expansion.l012.L012CardExpirationCodec;
import org.jfzr.expansion.l012.L012CardProtocolRouter_PR994;
import org.jfzr.feature.Phase9Endgame;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.LoginProtocolCodec;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.Phase8EconomyCodec;
import org.jfzr.protocol.Phase9Wire;

public final class L012PendingDrawCapAndExpiryTest {
  private static final Clock FIXED_CLOCK =
      Clock.fixed(Instant.parse("2026-12-30T07:00:00Z"), ZoneOffset.UTC);
  private static final Instant FIXED_NOW = FIXED_CLOCK.instant();

  private static int assertions;

  private L012PendingDrawCapAndExpiryTest() {}

  public static void main(String[] args) throws Exception {
    int passed = runAll();
    System.out.println("PASS L012PendingDrawCapAndExpiryTest assertions=" + passed);
  }

  static int runAll() throws Exception {
    assertions = 0;
    Path tmpDir = Files.createTempDirectory("l012-cap-expiry-");
    try {
      String dbPath = tmpDir.resolve("l012_cap.db").toString();
      try (Database db = new Database(dbPath, new SoloBalance(true, 0, 0, 0, 1, 150, 0))) {
        seedSchema(db);
        testHardCap64SlotsAndAtomicRejectBeforeDeduction(db);
        testLazyCleanupOf2100ExpiredRowsPreventsLobbyFrameOverflow(db);
        testBlankExpirationParityAcrossQueryRedrawAndDecision(db);
        testMalformedExpirationDoesNotStarveValidPendingCard(db);
        testTimezoneOffsetAndPre1400MicrosClamp(db);
      }
      return assertions;
    } finally {
      try (var stream = Files.walk(tmpDir)) {
        stream.sorted((a, b) -> b.compareTo(a)).forEach(p -> p.toFile().delete());
      }
    }
  }

  private static void testHardCap64SlotsAndAtomicRejectBeforeDeduction(Database db)
      throws Exception {
    resetAccount1(db, 1000L);
    Packet draw50 =
        L012CardProtocolRouter_PR994.dispatch(
            db, null, 101L, wirePacket(0x135B, "RARE", 50), FIXED_CLOCK, new Random(1L));
    check(readStatus(draw50) == 0, "50 连抽成功");
    Packet draw14 =
        L012CardProtocolRouter_PR994.dispatch(
            db, null, 101L, wirePacket(0x135B, "RARE", 14), FIXED_CLOCK, new Random(2L));
    check(readStatus(draw14) == 0, "14 连抽成功达到 64 槽上限");

    long dbCount = scalar(db, "SELECT count(*) FROM account_login_redraw_card WHERE account_id=1");
    List<L012CardDrawStateMachine.PendingCard> active =
        L012CardDrawStateMachine.listActivePendingCards(db, null, 101L, FIXED_CLOCK);
    check(dbCount == 64, "数据库待定行数为 64");
    check(active.size() == 64, "列表查询完整返回 64 张待定卡（0 截断）");
    long pointsAt64 = scalar(db, "SELECT v FROM p9_traits WHERE owner=101 AND k='points'");
    check(pointsAt64 == 1000L - 64L * 3L, "64 连抽精确扣减 192 积分");

    // 满 64 槽后再抽 1 张：必须在扣分前原子拒单
    Packet drawOverCap =
        L012CardProtocolRouter_PR994.dispatch(
            db, null, 101L, wirePacket(0x135B, "RARE", 1), FIXED_CLOCK, new Random(3L));
    check(readStatus(drawOverCap) == 1, "满 64 槽后再次 1 连抽原子拒单");
    check(
        scalar(db, "SELECT v FROM p9_traits WHERE owner=101 AND k='points'") == pointsAt64,
        "满槽拒单发生在扣分前，积分不变");
    check(
        scalar(db, "SELECT count(*) FROM account_login_redraw_card WHERE account_id=1") == 64,
        "满槽拒单不新增待定行，总数仍为 64");

    // 验证 64 槽对应大厅登录包序列化长度远低于 2500 字节
    byte[] frame64 = assembleLobbyRedrawFrame(db, 1L);
    check(frame64.length < 2500, "64 槽待定卡大厅登录帧长 < 2500 字节，实测=" + frame64.length);
  }

  private static void testLazyCleanupOf2100ExpiredRowsPreventsLobbyFrameOverflow(Database db)
      throws Exception {
    resetAccount1(db, 1000L);
    int cardHash = Math.toIntExact(OpcodeHash.hash("Card_Rare_01"));
    insertBatchPending(db, 1L, 1L, 2100, cardHash, "2026-12-29T07:00:00");
    check(
        scalar(db, "SELECT count(*) FROM account_login_redraw_card WHERE account_id=1") == 2100,
        "预置 2100 条已过期待定行");

    // 清理前 2100 行必然触发 FrameCodec 65535 字节帧长越界
    boolean overflowBeforeCleanup = false;
    try {
      assembleLobbyRedrawFrame(db, 1L);
    } catch (IllegalArgumentException expected) {
      overflowBeforeCleanup = true;
    }
    check(overflowBeforeCleanup, "清理前 2100 条历史行触发 FrameCodec 帧长越界异常");

    // 单次合法 1 连抽触发写前惰性清理
    Packet draw1 =
        L012CardProtocolRouter_PR994.dispatch(
            db, null, 101L, wirePacket(0x135B, "RARE", 1), FIXED_CLOCK, new Random(11L));
    check(readStatus(draw1) == 0, "预置 2100 条过期行后单次合法抽卡成功");
    check(
        scalar(db, "SELECT count(*) FROM account_login_redraw_card WHERE account_id=1") == 1,
        "写前惰性清理后数据库仅剩本次 1 条合法待定行");

    byte[] frameAfterCleanup = assembleLobbyRedrawFrame(db, 1L);
    check(
        frameAfterCleanup.length < 2500,
        "清理后大厅登录帧封装成功且远小于 65535 字节，实测=" + frameAfterCleanup.length);
  }

  private static void testBlankExpirationParityAcrossQueryRedrawAndDecision(Database db)
      throws Exception {
    resetAccount1(db, 500L);
    int hashAlpha = Math.toIntExact(OpcodeHash.hash("Card_Rare_01"));
    int hashBeta = Math.toIntExact(OpcodeHash.hash("Card_Rare_02"));
    int hashGamma = Math.toIntExact(OpcodeHash.hash("Card_Rare_03"));
    insertPending(db, 1L, 3001L, hashAlpha, "", 0);
    insertPending(db, 1L, 3002L, hashBeta, "   ", 0);
    insertPending(db, 1L, 3003L, hashGamma, "\t\n", 0);

    check(L012CardExpirationCodec.isActive("", FIXED_NOW), "Java isActive 放行空串");
    check(L012CardExpirationCodec.isActive("   ", FIXED_NOW), "Java isActive 放行空格串");
    check(L012CardExpirationCodec.isActive("\t\n", FIXED_NOW), "Java isActive 放行制表换行空白串");

    List<L012CardDrawStateMachine.PendingCard> active =
        L012CardDrawStateMachine.listActivePendingCards(db, null, 101L, FIXED_CLOCK);
    check(active.size() == 3, "SQL 列表查询完整返回 3 条空白过期时间待定行");

    Packet redrawBlank =
        L012CardProtocolRouter_PR994.dispatch(
            db, null, 101L, wirePacket(0xB5E2, 3001L), FIXED_CLOCK, new Random(21L));
    check(readStatus(redrawBlank) == 0, "空串过期时间待定行可正常重抽");

    Packet decBlank =
        L012CardProtocolRouter_PR994.dispatch(db, 101L, wirePacket(0x9077, 3002L), FIXED_CLOCK);
    check(readStatus(decBlank) == 0, "空格串过期时间待定行可正常定卡");
    Packet decTab =
        L012CardProtocolRouter_PR994.dispatch(db, 101L, wirePacket(0x9077, 3003L), FIXED_CLOCK);
    check(readStatus(decTab) == 0, "制表换行空白串过期时间待定行可正常定卡");
    check(
        scalar(db, "SELECT coalesce(sum(count),0) FROM account_login_card WHERE account_id=1") == 2,
        "空白过期时间定卡后正确入库");
  }

  private static void testMalformedExpirationDoesNotStarveValidPendingCard(Database db)
      throws Exception {
    resetAccount1(db, 500L);
    int hashRare = Math.toIntExact(OpcodeHash.hash("Card_Rare_01"));
    int hashMyth = Math.toIntExact(OpcodeHash.hash("Card_Myth_01"));
    String[] malformedSamples = {"not-a-date", "zzzz", "now", "2026-12-31T07:00:00GARBAGE"};
    for (int i = 0; i < 64; i++) {
      insertPending(db, 1L, 4000L + i, hashRare, malformedSamples[i % malformedSamples.length], 0);
    }
    insertPending(db, 1L, 4999L, hashMyth, "2026-12-31T07:00:00", 0);

    List<L012CardDrawStateMachine.PendingCard> active =
        L012CardDrawStateMachine.listActivePendingCards(db, null, 101L, FIXED_CLOCK);
    check(active.size() == 1 && active.getFirst().oidCard() == 4999L, "64 条非法文本行不饿死第 65 条合法待定行");

    Packet decValid =
        L012CardProtocolRouter_PR994.dispatch(db, 101L, wirePacket(0x9077, 4999L), FIXED_CLOCK);
    check(readStatus(decValid) == 0, "合法待定行 4999 正常完成定卡");
    check(
        scalar(db, "SELECT count FROM account_login_card WHERE account_id=1 AND card_id='Card_Myth_01'")
            == 1,
        "合法待定行 Card_Myth_01 成功入库");
    check(
        scalar(db, "SELECT count(*) FROM account_login_redraw_card WHERE account_id=1") == 0,
        "定卡写前惰性清理同步清除 64 条非法文本行");
  }

  private static void testTimezoneOffsetAndPre1400MicrosClamp(Database db) throws Exception {
    resetAccount1(db, 500L);
    int hashAlpha = Math.toIntExact(OpcodeHash.hash("Card_Rare_01"));
    int hashBeta = Math.toIntExact(OpcodeHash.hash("Card_Rare_02"));

    // 2026-12-30T10:00:00+08:00 == 2026-12-30T02:00:00Z < 2026-12-30T07:00:00Z（已过期）
    check(
        !L012CardExpirationCodec.isActive("2026-12-30T10:00:00+08:00", FIXED_NOW),
        "+08:00 换算 UTC 后已过期");
    // 2026-12-30T05:00:00-05:00 == 2026-12-30T10:00:00Z > 2026-12-30T07:00:00Z（活跃）
    check(
        L012CardExpirationCodec.isActive("2026-12-30T05:00:00-05:00", FIXED_NOW),
        "-05:00 换算 UTC 后仍活跃");
    // 1400 年前日期转换为 Apple 微秒应钳位为 0 而非负数
    check(
        L012CardExpirationCodec.toAppleMicroseconds("1300-01-01T00:00:00") == 0L,
        "1300 年时间戳钳位返回 0L 而非负微秒");
    check(
        L012CardExpirationCodec.toAppleMicroseconds("1399-12-31T23:59:59Z") == 0L,
        "1399 年带 Z 时间戳钳位返回 0L");

    insertPending(db, 1L, 6001L, hashAlpha, "2026-12-30T10:00:00+08:00", 0);
    insertPending(db, 1L, 6002L, hashBeta, "2026-12-30T05:00:00-05:00", 0);

    List<L012CardDrawStateMachine.PendingCard> active =
        L012CardDrawStateMachine.listActivePendingCards(db, null, 101L, FIXED_CLOCK);
    check(active.size() == 1 && active.getFirst().oidCard() == 6002L, "SQL/Java 时区偏移判定 100% 一致");

    Packet expiredTz =
        L012CardProtocolRouter_PR994.dispatch(db, 101L, wirePacket(0x9077, 6001L), FIXED_CLOCK);
    check(readStatus(expiredTz) == 1, "+08:00 已过期行定卡被拒单");
    Packet activeTz =
        L012CardProtocolRouter_PR994.dispatch(db, 101L, wirePacket(0x9077, 6002L), FIXED_CLOCK);
    check(readStatus(activeTz) == 0, "-05:00 活跃行定卡成功");
    check(
        scalar(db, "SELECT count(*) FROM account_login_redraw_card WHERE account_id=1") == 0,
        "+08:00 过期行已在成功写事务中被惰性清理");
  }

  private static byte[] assembleLobbyRedrawFrame(Database db, long accountId) throws Exception {
    Class<?> lobbyViews = Class.forName("org.jfzr.protocol.LobbyAccountViews");
    Method redrawCardsMethod = lobbyViews.getDeclaredMethod("redrawCards", Database.class, long.class);
    redrawCardsMethod.setAccessible(true);
    @SuppressWarnings("unchecked")
    List<LoginProtocolCodec.RedrawCard> rows =
        (List<LoginProtocolCodec.RedrawCard>) redrawCardsMethod.invoke(null, db, accountId);

    PacketWriter writer = new PacketWriter();
    writer.fieldTag("RedrawCardCollectionCards").u16(Phase8EconomyCodec.ARRAY_TAG).u32(rows.size());
    for (int i = 0; i < rows.size(); i++) {
      LoginProtocolCodec.RedrawCard row = rows.get(i);
      writer
          .fieldTag("item_" + i)
          .fieldTag("Apple::RedrawCardCollectionCardInfo")
          .u64(row.oidCard())
          .u32(row.cardHash())
          .fieldTag("ExpirationTime")
          .fieldTag("Apple::DateTime")
          .u64(row.expirationTime())
          .u32(row.redrawCount());
    }
    byte[] body = writer.toByteArray();
    byte[] tail = new PacketWriter().u16(0x0001).bytes(body).toByteArray();
    return FrameCodec.assemble(FrameCodec.HASH_NETSTREAM, 0x0001, tail);
  }

  private static void seedSchema(Database db) throws Exception {
    execSql(db, "CREATE TABLE account (id INTEGER PRIMARY KEY, login TEXT UNIQUE NOT NULL)");
    execSql(
        db,
        "CREATE TABLE game_character (id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL,"
            + " name TEXT UNIQUE NOT NULL, level INTEGER NOT NULL DEFAULT 60,"
            + " gold INTEGER NOT NULL DEFAULT 50000)");
    execSql(
        db,
        "CREATE TABLE account_login_card (account_id INTEGER NOT NULL, card_id TEXT NOT NULL,"
            + " count INTEGER NOT NULL DEFAULT 0, level INTEGER NOT NULL DEFAULT 0,"
            + " win_count INTEGER NOT NULL DEFAULT 0, draw_count INTEGER NOT NULL DEFAULT 0,"
            + " lose_count INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(account_id,card_id))");
    execSql(
        db,
        "CREATE TABLE account_login_redraw_card (account_id INTEGER NOT NULL,"
            + " oid_card INTEGER NOT NULL, card_hash INTEGER NOT NULL, expiration_time TEXT,"
            + " redraw_count INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(account_id,oid_card))");
    execSql(db, "CREATE TABLE RandomCardInfo (Id TEXT, Grade TEXT)");
    Phase9Endgame.install(db);
    execSql(db, "INSERT INTO account VALUES (1,'alice')");
    execSql(db, "INSERT INTO game_character VALUES (101,1,'HeroA',60,50000)");
    execSql(db, "INSERT INTO p9_traits(owner,k,v) VALUES (101,'points',1000)");
    execSql(
        db,
        "INSERT INTO RandomCardInfo(Id,Grade) VALUES"
            + " ('Card_Rare_01','RARE'),('Card_Rare_02','RARE'),('Card_Rare_03','RARE'),"
            + " ('Card_Myth_01','MYTH')");
  }

  private static void resetAccount1(Database db, long points) throws Exception {
    execSql(db, "DELETE FROM account_login_redraw_card WHERE account_id=1");
    execSql(db, "DELETE FROM account_login_card WHERE account_id=1");
    execSql(db, "UPDATE p9_traits SET v=" + points + " WHERE owner=101 AND k='points'");
  }

  private static void insertPending(
      Database db, long accountId, long oidCard, int cardHash, String expiry, int redrawCount)
      throws Exception {
    String sql =
        "INSERT INTO account_login_redraw_card"
            + "(account_id,oid_card,card_hash,expiration_time,redraw_count) VALUES(?,?,?,?,?)";
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, accountId);
      ps.setLong(2, oidCard);
      ps.setInt(3, cardHash);
      ps.setString(4, expiry);
      ps.setInt(5, redrawCount);
      ps.executeUpdate();
    }
  }

  private static void insertBatchPending(
      Database db, long accountId, long startOid, int count, int cardHash, String expiry)
      throws Exception {
    String sql =
        "INSERT INTO account_login_redraw_card"
            + "(account_id,oid_card,card_hash,expiration_time,redraw_count) VALUES(?,?,?,?,0)";
    try (Connection conn = db.open()) {
      conn.setAutoCommit(false);
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        for (int i = 0; i < count; i++) {
          ps.setLong(1, accountId);
          ps.setLong(2, startOid + i);
          ps.setInt(3, cardHash);
          ps.setString(4, expiry);
          ps.addBatch();
        }
        ps.executeBatch();
      }
      conn.commit();
    }
  }

  private static long readStatus(Packet packet) {
    return new PacketReader(packet.body()).u32();
  }

  private static Packet wirePacket(int op, Object... fields) {
    var shape =
        Phase9Wire.shapes().stream().filter(s -> s.opcode() == op).findFirst().orElseThrow();
    byte[] payload = Phase9Wire.encode(new Phase9Wire.Request(shape, List.of(fields)));
    byte[] current = Arrays.copyOf(payload, payload.length + 3);
    int crc = 0;
    var header =
        new PacketWriter()
            .u16(FrameCodec.HEADER_LEN + current.length)
            .u16(FrameCodec.HASH_NETSTREAM)
            .u16(op);
    for (byte v : header.bytes(payload).u8(0).toByteArray()) {
      crc ^= (v & 255) << 8;
      for (int i = 0; i < 8; i++) {
        crc = ((crc << 1) ^ ((crc & 32768) != 0 ? 0x8005 : 0)) & 65535;
      }
    }
    current[current.length - 2] = (byte) (crc >>> 8);
    current[current.length - 1] = (byte) crc;
    return new Packet(op, current);
  }

  private static long scalar(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery(sql)) {
      check(rs.next(), "missing row for " + sql);
      return rs.getLong(1);
    }
  }

  private static void execSql(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static void check(boolean ok, String msg) {
    if (!ok) {
      throw new AssertionError("FAIL: " + msg);
    }
    assertions++;
  }
}
