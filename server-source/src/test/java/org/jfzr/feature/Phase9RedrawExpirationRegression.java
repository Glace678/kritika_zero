// 【模块职责】验证 Phase9Payloads.redrawn 按文本读取 account_login_redraw_card.expiration_time 并换算为 Apple::DateTime 微秒时间戳。
// 【上下游】直接覆盖 Phase9Replies 编码的 0x1DF1、0x6FF0、0x9888、0xC5C5 四个 S2C 回包，并与 LobbyAccountViews.redrawCards 逐字节对账。
// 【不变量】仅使用临时隔离 SQLite 库；不修改生产数据，保持 ExpirationTime 标签与 Apple::DateTime 类型标签 30425 不变。
// 【修改指南】若调整重抽过期时间格式或微秒换算，同步验证本回归与 Phase9RoundTwoRegression；运行前先执行 python3 server-source/build.py。
package org.jfzr.feature;

import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.protocol.LoginProtocolCodec;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.Phase8EconomyCodec;
import org.jfzr.protocol.Phase9Wire;

public final class Phase9RedrawExpirationRegression {
  private static final int APPLE_DATE_TIME_TYPE_TAG = 30425;
  private static final String SAMPLE_ISO = "2026-12-31T23:59:59";
  private static final long SAMPLE_OID = 77001L;
  private static final int SAMPLE_CARD_HASH = 123456;
  private static final int SAMPLE_REDRAW_COUNT = 2;
  private static int assertions;

  private Phase9RedrawExpirationRegression() {}

  private static void check(boolean ok, String label) {
    if (!ok) {
      throw new AssertionError("Phase9RedrawExpirationRegression failed: " + label);
    }
    assertions++;
  }

  private static Phase9Wire.Request request(int op, Object... fields) {
    var shape =
        Phase9Wire.shapes().stream()
            .filter(s -> s.opcode() == op)
            .findFirst()
            .orElseThrow();
    return new Phase9Wire.Request(shape, List.of(fields));
  }

  private static void seedSchema(Database db) throws Exception {
    db.applySchema();
    Phase9Endgame.install(db);
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute("INSERT INTO account(id,login,password_hash) VALUES(10,'redraw_tester','')");
      st.execute(
          "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold)"
              + " VALUES(1,10,0,'CardHero',1,70,1000)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS account_login_card ("
              + "account_id INTEGER NOT NULL, card_id TEXT NOT NULL,"
              + " count INTEGER NOT NULL DEFAULT 0, level INTEGER NOT NULL DEFAULT 0,"
              + " PRIMARY KEY(account_id,card_id))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS account_login_redraw_card ("
              + "account_id INTEGER NOT NULL, oid_card INTEGER NOT NULL,"
              + " card_hash INTEGER NOT NULL, expiration_time TEXT,"
              + " redraw_count INTEGER NOT NULL DEFAULT 0,"
              + " PRIMARY KEY(account_id,oid_card))");
    }
  }

  private static void setRedrawExpiration(Database db, String expirationTime) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement clear =
            conn.prepareStatement("DELETE FROM account_login_redraw_card WHERE account_id=10");
        PreparedStatement insert =
            conn.prepareStatement(
                "INSERT INTO account_login_redraw_card"
                    + "(account_id,oid_card,card_hash,expiration_time,redraw_count)"
                    + " VALUES(10,?,?,?,?)")) {
      clear.executeUpdate();
      insert.setLong(1, SAMPLE_OID);
      insert.setInt(2, SAMPLE_CARD_HASH);
      insert.setString(3, expirationTime);
      insert.setInt(4, SAMPLE_REDRAW_COUNT);
      insert.executeUpdate();
    }
  }

  private static long readRedrawExpirationMicros(
      Packet packet, int expectedOpcode, String expectedListKey, boolean hasCardsPrefix, boolean hasTrailingPoints) {
    check(packet != null && packet.opcode() == expectedOpcode, "opcode matches 0x" + Integer.toHexString(expectedOpcode));
    PacketReader reader = new PacketReader(packet.body());
    check(reader.u32() == 0L, "status == 0 for 0x" + Integer.toHexString(expectedOpcode));

    if (hasCardsPrefix) {
      check(reader.u16() == OpcodeHash.hash16("Cards"), "Cards field tag");
      check(reader.u16() == Phase8EconomyCodec.MAP_TAG, "Cards map tag");
      check(reader.u32() == 0L, "Cards map empty");
    }

    check(reader.u16() == OpcodeHash.hash16(expectedListKey), expectedListKey + " field tag");
    check(reader.u16() == Phase8EconomyCodec.ARRAY_TAG, expectedListKey + " array tag");
    check(reader.u32() == 1L, expectedListKey + " count == 1");

    check(reader.u16() == OpcodeHash.hash16("item_0"), "item_0 tag");
    check(
        reader.u16() == OpcodeHash.hash16("Apple::RedrawCardCollectionCardInfo"),
        "Apple::RedrawCardCollectionCardInfo type tag");
    check(reader.u64() == SAMPLE_OID, "oid_card matches");
    check(reader.u32() == Integer.toUnsignedLong(SAMPLE_CARD_HASH), "card_hash matches");

    check(reader.u16() == OpcodeHash.hash16("ExpirationTime"), "ExpirationTime field tag");
    int typeTag = reader.u16();
    check(typeTag == APPLE_DATE_TIME_TYPE_TAG, "Apple::DateTime typeTag == 30425");
    check(typeTag == OpcodeHash.hash16("Apple::DateTime"), "Apple::DateTime hash matches");
    long micros = reader.u64();

    check(reader.u32() == SAMPLE_REDRAW_COUNT, "redraw_count matches");
    if (hasTrailingPoints) {
      reader.u32();
      reader.u32();
      reader.u32();
    }
    check(reader.remaining() == 0, "packet fully consumed for 0x" + Integer.toHexString(expectedOpcode));
    return micros;
  }

  private static long lobbyRedrawExpirationMicros(Database db, long accountId) throws Exception {
    Class<?> lobbyViews = Class.forName("org.jfzr.protocol.LobbyAccountViews");
    Method redrawCards = lobbyViews.getDeclaredMethod("redrawCards", Database.class, long.class);
    redrawCards.setAccessible(true);
    @SuppressWarnings("unchecked")
    List<LoginProtocolCodec.RedrawCard> rows =
        (List<LoginProtocolCodec.RedrawCard>) redrawCards.invoke(null, db, accountId);
    check(rows.size() == 1, "LobbyAccountViews.redrawCards returns 1 row");
    return rows.getFirst().expirationTime();
  }

  private static void verifyAllFourOpcodes(Phase9Endgame game, long expectedMicros, String scenario)
      throws Exception {
    Phase9ResponseData emptyData = new Phase9ResponseData();

    Packet makeCard =
        Phase9Replies.encode(game, request(0x7151, "Card_A", 1), 1, 0, 0, emptyData);
    long m1 = readRedrawExpirationMicros(makeCard, 0x1DF1, "RedrawCardCollectionCards", true, true);
    check(m1 == expectedMicros, scenario + " 0x1DF1 ExpirationTime == " + expectedMicros + " (got " + m1 + ")");

    Packet useCardItem =
        Phase9Replies.encode(game, request(0x4FBB, 1, 0), 1, 0, 0, emptyData);
    long m2 = readRedrawExpirationMicros(useCardItem, 0x6FF0, "RedrawCardCollectionCards", true, false);
    check(m2 == expectedMicros, scenario + " 0x6FF0 ExpirationTime == " + expectedMicros + " (got " + m2 + ")");

    Packet makeRandomCard =
        Phase9Replies.encode(game, request(0x135B, "Card_A", 1), 1, 0, 0, emptyData);
    long m3 = readRedrawExpirationMicros(makeRandomCard, 0x9888, "RedrawCardCollectionCards", true, true);
    check(m3 == expectedMicros, scenario + " 0x9888 ExpirationTime == " + expectedMicros + " (got " + m3 + ")");

    Packet redrawCard =
        Phase9Replies.encode(game, request(0xB5E2, SAMPLE_OID), 1, 0, 0, emptyData);
    long m4 = readRedrawExpirationMicros(redrawCard, 0xC5C5, "Cards", false, false);
    check(m4 == expectedMicros, scenario + " 0xC5C5 ExpirationTime == " + expectedMicros + " (got " + m4 + ")");
  }

  public static void main(String[] args) throws Exception {
    Path tmpDir = Files.createTempDirectory("phase9-redraw-expiration-");
    try {
      String dbPath = tmpDir.resolve("redraw.db").toString();
      try (Database db = new Database(dbPath, new SoloBalance(true, 0, 0, 0, 1, 150, 0))) {
        seedSchema(db);
        Phase9Endgame game =
            new Phase9Endgame(
                db,
                1,
                tmpDir.toString(),
                Clock.fixed(Instant.ofEpochSecond(1_730_000_000L), ZoneOffset.UTC));

        long expectedIsoMicros =
            LoginProtocolCodec.appleMicroseconds(LocalDateTime.parse(SAMPLE_ISO));
        check(expectedIsoMicros != 2026L, "expected Apple microseconds != truncated year 2026");

        // 1. Standard UTC ISO-8601 text
        setRedrawExpiration(db, SAMPLE_ISO);
        long lobbyMicros = lobbyRedrawExpirationMicros(db, 10L);
        check(
            lobbyMicros == expectedIsoMicros,
            "LobbyAccountViews.redrawCards matches LoginProtocolCodec.appleMicroseconds");
        verifyAllFourOpcodes(game, expectedIsoMicros, "ISO-8601");

        // 2. Space-separated UTC timestamp text
        setRedrawExpiration(db, "2026-12-31 23:59:59");
        verifyAllFourOpcodes(game, expectedIsoMicros, "space-separated");

        // 3. NULL, empty, and blank values -> 0L
        setRedrawExpiration(db, null);
        verifyAllFourOpcodes(game, 0L, "null");

        setRedrawExpiration(db, "");
        verifyAllFourOpcodes(game, 0L, "empty");

        setRedrawExpiration(db, "   ");
        verifyAllFourOpcodes(game, 0L, "blank");

        // 4. Legacy pure numeric microseconds string -> preserved via Long.parseLong
        setRedrawExpiration(db, Long.toString(expectedIsoMicros));
        verifyAllFourOpcodes(game, expectedIsoMicros, "numeric-legacy");
      }
      System.out.println("PASS Phase9RedrawExpirationRegression assertions=" + assertions);
    } finally {
      try (var stream = Files.walk(tmpDir)) {
        stream.sorted((a, b) -> b.compareTo(a)).forEach(p -> p.toFile().delete());
      }
    }
  }
}
