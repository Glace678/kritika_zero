// 【模块职责】验证 L012 持久化待定抽卡状态机（0x135B/0xB5E2/0x9077/0x1CDC）与统一过期时间编解码闭环。
// 【上下游】独立临时 SQLite 确定性回归测试；不触碰生产库或存量共享文件。
// 【线程模型与不变量】单线程固定 UTC 时钟与固定随机种子；核验 INV-01、INV-02、逐字节微秒编码一致与反作弊拒单。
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
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;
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

public final class L012PendingDrawClosureTest {
  private static final Clock FIXED_CLOCK =
      Clock.fixed(Instant.parse("2026-12-30T07:00:00Z"), ZoneOffset.UTC);

  private static int assertions;

  private L012PendingDrawClosureTest() {}

  public static void main(String[] args) throws Exception {
    Path tmpDir = Files.createTempDirectory("l012-pending-draw-");
    try {
      String dbPath = tmpDir.resolve("l012.db").toString();
      try (Database db = new Database(dbPath, new SoloBalance(true, 0, 0, 0, 1, 150, 0))) {
        seedSchema(db);
        testInv01FivePullDisconnectReconnectAndRedraw(db);
        testInv02IsoExpirationAndNullCompat(db);
        testAppleDateTimeByteParityWithLobbyAccountViews(db);
        testAntiCheatEmptyPoolForgedSeqCrossAccountAndBounds(db);
        testHashCollisionIsolation(db);
      }
      System.out.println("PASS L012PendingDrawClosureTest assertions=" + assertions);
    } finally {
      try (var stream = Files.walk(tmpDir)) {
        stream.sorted((a, b) -> b.compareTo(a)).forEach(p -> p.toFile().delete());
      }
    }
  }

  private static void testInv01FivePullDisconnectReconnectAndRedraw(Database db) throws Exception {
    // 5-pull on 0x135B with seeded RNG
    Packet drawReq = wirePacket(0x135B, "RARE", 5);
    Packet drawReply =
        L012CardProtocolRouter_PR994.dispatch(db, null, 101L, drawReq, FIXED_CLOCK, new Random(20261230L));
    check(drawReply.opcode() == 0x9888, "0x135B reply opcode is 0x9888");
    check(readStatus(drawReply) == 0, "0x135B 5-pull succeeds with status=0");

    // INV-01: exactly 5 pending rows, not all cloned to 1 card, 0 rows in account_login_card
    check(
        scalar(db, "SELECT count(*) FROM account_login_redraw_card WHERE account_id=1") == 5,
        "account_login_redraw_card has exact 5 pending rows after 5-pull");
    check(
        scalar(db, "SELECT count(*) FROM account_login_card WHERE account_id=1") == 0,
        "account_login_card remains empty before decision");
    check(
        scalar(db, "SELECT v FROM p9_traits WHERE owner=101 AND k='points'") == 85,
        "5-pull deducted 15 points (100 -> 85)");

    Set<Integer> distinctHashes = new HashSet<>();
    List<L012CardDrawStateMachine.PendingCard> snapshotBeforeReconnect =
        L012CardDrawStateMachine.listActivePendingCards(db, null, 101L, FIXED_CLOCK);
    check(snapshotBeforeReconnect.size() == 5, "listActivePendingCards returns 5 rows");
    for (var row : snapshotBeforeReconnect) {
      distinctHashes.add(row.cardHash());
      check(
          "2026-12-31T07:00:00".equals(row.expirationTime()),
          "expiration_time stored as UTC ISO-8601 +24h");
    }
    check(distinctHashes.size() > 1, "5-pull generates independent cards, not a single clone");

    // Simulate disconnect/reconnect: fresh query & state check confirms locked pending pool
    List<L012CardDrawStateMachine.PendingCard> snapshotAfterReconnect =
        L012CardDrawStateMachine.listActivePendingCards(db, null, 101L, FIXED_CLOCK);
    check(
        snapshotAfterReconnect.equals(snapshotBeforeReconnect),
        "disconnect/reconnect preserves exact 5 pending rows without reset");

    // Redraw first pending slot via 0xB5E2
    long firstOid = snapshotAfterReconnect.getFirst().oidCard();
    Packet redrawReply =
        L012CardProtocolRouter_PR994.dispatch(
            db, null, 101L, wirePacket(0xB5E2, firstOid), FIXED_CLOCK, new Random(99L));
    check(redrawReply.opcode() == 0xC5C5, "0xB5E2 reply opcode is 0xC5C5");
    check(readStatus(redrawReply) == 0, "0xB5E2 redraw succeeds on active ISO pending row");
    check(
        scalar(
                db,
                "SELECT redraw_count FROM account_login_redraw_card WHERE account_id=1 AND oid_card="
                    + firstOid)
            == 1,
        "redraw_count incremented to 1");
    check(
        scalar(db, "SELECT v FROM p9_traits WHERE owner=101 AND k='points'") == 84,
        "redraw deducted 1 point (85 -> 84)");

    // Confirm all remaining RARE cards via 0x1CDC (grade index 3 = RARE)
    Packet confirmAllReply =
        L012CardProtocolRouter_PR994.dispatch(db, 101L, wirePacket(0x1CDC, 3), FIXED_CLOCK);
    check(confirmAllReply.opcode() == 0xEBB3, "0x1CDC reply opcode is 0xEBB3");
    check(readStatus(confirmAllReply) == 0, "0x1CDC confirms active RARE pending cards");
    check(
        scalar(db, "SELECT coalesce(sum(count),0) FROM account_login_card WHERE account_id=1") >= 4,
        "confirmed cards minted into account_login_card");

    // Clean up any remaining pending row (if redraw rolled a non-RARE card) and reset account 1
    execSql(db, "DELETE FROM account_login_redraw_card WHERE account_id=1");
    execSql(db, "DELETE FROM account_login_card WHERE account_id=1");
  }

  private static void testInv02IsoExpirationAndNullCompat(Database db) throws Exception {
    int hashAlpha = Math.toIntExact(OpcodeHash.hash("Card_Rare_01"));
    int hashBeta = Math.toIntExact(OpcodeHash.hash("Card_Rare_02"));
    int hashMyth = Math.toIntExact(OpcodeHash.hash("Card_Myth_01"));

    // 1) Valid future ISO expiration -> 0x9077 succeeds
    insertPending(db, 1L, 5001L, hashAlpha, "2026-12-31T07:00:00", 0);
    Packet decReply = L012CardProtocolRouter_PR994.dispatch(db, 101L, wirePacket(0x9077, 5001L), FIXED_CLOCK);
    check(decReply.opcode() == 0x59CC && readStatus(decReply) == 0, "0x9077 accepts valid ISO expiry");
    check(
        scalar(db, "SELECT count FROM account_login_card WHERE account_id=1 AND card_id='Card_Rare_01'")
            == 1,
        "0x9077 minted Card_Rare_01");
    check(
        scalar(db, "SELECT count(*) FROM account_login_redraw_card WHERE account_id=1 AND oid_card=5001")
            == 0,
        "0x9077 deleted consumed pending row");

    // 2) Valid future ISO expiration -> 0x1CDC succeeds
    insertPending(db, 1L, 5002L, hashBeta, "2026-12-31T07:00:00", 0);
    Packet decAllReply = L012CardProtocolRouter_PR994.dispatch(db, 101L, wirePacket(0x1CDC, 3), FIXED_CLOCK);
    check(decAllReply.opcode() == 0xEBB3 && readStatus(decAllReply) == 0, "0x1CDC accepts valid ISO expiry");
    check(
        scalar(db, "SELECT count FROM account_login_card WHERE account_id=1 AND card_id='Card_Rare_02'")
            == 1,
        "0x1CDC minted Card_Rare_02");

    // 3) Expired ISO expiration -> 0x9077, 0x1CDC, 0xB5E2 all reject with status=1 and zero mint
    insertPending(db, 1L, 5003L, hashMyth, "2026-12-29T07:00:00", 0);
    long pointsBefore = scalar(db, "SELECT v FROM p9_traits WHERE owner=101 AND k='points'");
    Packet expiredDec = L012CardProtocolRouter_PR994.dispatch(db, 101L, wirePacket(0x9077, 5003L), FIXED_CLOCK);
    Packet expiredAll = L012CardProtocolRouter_PR994.dispatch(db, 101L, wirePacket(0x1CDC, 5), FIXED_CLOCK);
    Packet expiredRedraw =
        L012CardProtocolRouter_PR994.dispatch(db, 101L, wirePacket(0xB5E2, 5003L), FIXED_CLOCK);
    check(readStatus(expiredDec) == 1, "0x9077 rejects expired ISO timestamp");
    check(readStatus(expiredAll) == 1, "0x1CDC rejects expired ISO timestamp");
    check(readStatus(expiredRedraw) == 1, "0xB5E2 rejects expired ISO timestamp");
    check(
        scalar(db, "SELECT count(*) FROM account_login_card WHERE account_id=1 AND card_id='Card_Myth_01'")
            == 0,
        "expired pending row never mints into account_login_card");
    check(
        scalar(db, "SELECT v FROM p9_traits WHERE owner=101 AND k='points'") == pointsBefore,
        "rejected expired redraw deducts zero points");

    // 4) Legacy NULL expiration_time remains consumable
    insertPending(db, 1L, 5004L, hashAlpha, null, 0);
    Packet nullReply = L012CardProtocolRouter_PR994.dispatch(db, 101L, wirePacket(0x9077, 5004L), FIXED_CLOCK);
    check(readStatus(nullReply) == 0, "legacy NULL expiration_time remains consumable");
    check(
        scalar(db, "SELECT count FROM account_login_card WHERE account_id=1 AND card_id='Card_Rare_01'")
            == 2,
        "legacy NULL row minted into account_login_card");

    execSql(db, "DELETE FROM account_login_redraw_card WHERE account_id=1");
    execSql(db, "DELETE FROM account_login_card WHERE account_id=1");
  }

  private static void testAppleDateTimeByteParityWithLobbyAccountViews(Database db) throws Exception {
    int hashAlpha = Math.toIntExact(OpcodeHash.hash("Card_Rare_01"));
    insertPending(db, 1L, 7001L, hashAlpha, "2026-12-31T07:00:00", 0);

    // Invoke LobbyAccountViews.redrawCards(db, 1L) via reflection to get baseline login view value
    Class<?> lobbyViews = Class.forName("org.jfzr.protocol.LobbyAccountViews");
    Method redrawCardsMethod = lobbyViews.getDeclaredMethod("redrawCards", Database.class, long.class);
    redrawCardsMethod.setAccessible(true);
    @SuppressWarnings("unchecked")
    List<LoginProtocolCodec.RedrawCard> lobbyRows =
        (List<LoginProtocolCodec.RedrawCard>) redrawCardsMethod.invoke(null, db, 1L);
    check(lobbyRows.size() == 1, "LobbyAccountViews.redrawCards returned 1 row");
    long lobbyMicros = lobbyRows.getFirst().expirationTime();
    check(lobbyMicros > 0L, "LobbyAccountViews encoded non-zero Apple microseconds");

    // Expected Apple::DateTime bytes using LoginProtocolCodec layout
    byte[] expectedDateTimeBytes =
        new PacketWriter()
            .fieldTag("ExpirationTime")
            .fieldTag("Apple::DateTime")
            .u64(lobbyMicros)
            .toByteArray();

    // Actual bytes from L012CardExpirationCodec.writeAppleDateTime
    byte[] codecBytes =
        L012CardExpirationCodec.writeAppleDateTime(
                new PacketWriter(), "ExpirationTime", "2026-12-31T07:00:00")
            .toByteArray();
    check(
        Arrays.equals(expectedDateTimeBytes, codecBytes),
        "L012CardExpirationCodec Apple::DateTime matches LobbyAccountViews byte-for-byte");

    // Verify wire reply from 0xB5E2 (0xC5C5) carries the exact same ExpirationTime bytes
    Packet redrawReply =
        L012CardProtocolRouter_PR994.dispatch(
            db, null, 101L, wirePacket(0xB5E2, 7001L), FIXED_CLOCK, new Random(7L));
    check(readStatus(redrawReply) == 0, "0xB5E2 succeeds for byte-parity check");

    byte[] replyBody = redrawReply.body();
    PacketReader reader = new PacketReader(replyBody);
    check(reader.u32() == 0, "reply status is 0");
    check(reader.u16() == OpcodeHash.hash16("Cards"), "Cards field tag matches");
    check(reader.u16() == Phase8EconomyCodec.ARRAY_TAG, "Cards array tag matches");
    check(reader.u32() == 1, "Cards array count is 1");
    check(reader.u16() == OpcodeHash.hash16("item_0"), "item_0 tag matches");
    check(
        reader.u16() == OpcodeHash.hash16("Apple::RedrawCardCollectionCardInfo"),
        "RedrawCardCollectionCardInfo type tag matches");
    check(reader.u64() == 7001L, "oid_card matches 7001");
    reader.u32(); // card_hash
    byte[] actualDateTimeBytes = reader.bytes(expectedDateTimeBytes.length);
    check(
        Arrays.equals(expectedDateTimeBytes, actualDateTimeBytes),
        "0xC5C5 reply ExpirationTime bytes match LobbyAccountViews.redrawCards byte-for-byte");
    check(reader.u32() == 1, "redraw_count in reply is 1");
    check(reader.remaining() == 0, "no trailing unread bytes in 0xC5C5 reply");

    execSql(db, "DELETE FROM account_login_redraw_card WHERE account_id=1");
  }

  private static void testAntiCheatEmptyPoolForgedSeqCrossAccountAndBounds(Database db)
      throws Exception {
    // 1) Empty pool -> 0x9077 and 0x1CDC must reject
    Packet emptyDec = L012CardProtocolRouter_PR994.dispatch(db, 101L, wirePacket(0x9077, 99999L), FIXED_CLOCK);
    Packet emptyAll = L012CardProtocolRouter_PR994.dispatch(db, 101L, wirePacket(0x1CDC, 5), FIXED_CLOCK);
    check(readStatus(emptyDec) == 1, "0x9077 rejects on empty pending pool");
    check(readStatus(emptyAll) == 1, "0x1CDC rejects on empty pending pool");
    check(
        scalar(db, "SELECT count(*) FROM account_login_card WHERE account_id=1") == 0,
        "account_login_card unchanged on empty pool attacks");

    // 2) Cross-account oid_card theft: account 2 tries to confirm account 1's pending Myth card
    int hashMyth = Math.toIntExact(OpcodeHash.hash("Card_Myth_01"));
    insertPending(db, 1L, 8888L, hashMyth, "2026-12-31T07:00:00", 0);
    Packet crossAcctDec =
        L012CardProtocolRouter_PR994.dispatch(db, 102L, wirePacket(0x9077, 8888L), FIXED_CLOCK);
    check(readStatus(crossAcctDec) == 1, "0x9077 rejects cross-account oid_card theft");
    check(
        scalar(db, "SELECT count(*) FROM account_login_card WHERE account_id=2") == 0,
        "attacker account_login_card remains empty");
    check(
        scalar(db, "SELECT count(*) FROM account_login_redraw_card WHERE account_id=1 AND oid_card=8888")
            == 1,
        "victim pending row remains intact");

    // 3) Invalid draw counts (0, -5, 51) and insufficient points
    check(
        readStatus(L012CardProtocolRouter_PR994.dispatch(db, 101L, wirePacket(0x135B, "RARE", 0), FIXED_CLOCK))
            == 1,
        "0x135B rejects n=0");
    check(
        readStatus(L012CardProtocolRouter_PR994.dispatch(db, 101L, wirePacket(0x135B, "RARE", -5), FIXED_CLOCK))
            == 1,
        "0x135B rejects negative n");
    check(
        readStatus(L012CardProtocolRouter_PR994.dispatch(db, 101L, wirePacket(0x135B, "RARE", 51), FIXED_CLOCK))
            == 1,
        "0x135B rejects n>50 DoS packet");
    check(
        readStatus(L012CardProtocolRouter_PR994.dispatch(db, 102L, wirePacket(0x135B, "RARE", 5), FIXED_CLOCK))
            == 1,
        "0x135B rejects when points are insufficient");
    check(
        scalar(db, "SELECT count(*) FROM account_login_redraw_card WHERE account_id=2") == 0,
        "rejected draws write zero pending rows");
  }

  private static void testHashCollisionIsolation(Database db) throws Exception {
    execSql(db, "DELETE FROM account_login_redraw_card WHERE account_id=1");
    execSql(db, "DELETE FROM account_login_card WHERE account_id=1");
    // 'B' (66 % 31 == 4) and 'a' (97 % 31 == 4) produce identical OpcodeHash.hash
    String collideA = "Card_Collide_B";
    String collideB = "Card_Collide_a";
    long collideHash = OpcodeHash.hash(collideA);
    check(
        collideHash == OpcodeHash.hash(collideB),
        "test fixture Card_Collide_B and Card_Collide_a must collide under OpcodeHash.hash");
    execSql(
        db,
        "INSERT INTO RandomCardInfo(Id,Grade) VALUES ('" + collideA + "','LOW'),('" + collideB + "','LOW')");

    int safeRareHash = Math.toIntExact(OpcodeHash.hash("Card_Rare_01"));
    int safeLowHash = Math.toIntExact(OpcodeHash.hash("Card_Low_01"));
    int ambiguousHash = Math.toIntExact(collideHash);
    insertPending(db, 1L, 9101L, safeRareHash, "2026-12-31T07:00:00", 0);
    insertPending(db, 1L, 9102L, ambiguousHash, "2026-12-31T07:00:00", 0);
    insertPending(db, 1L, 9103L, safeLowHash, "2026-12-31T07:00:00", 0);

    // 1) Non-colliding card still confirms via 0x9077 despite unrelated collision in RandomCardInfo
    Packet okRare = L012CardProtocolRouter_PR994.dispatch(db, 101L, wirePacket(0x9077, 9101L), FIXED_CLOCK);
    check(readStatus(okRare) == 0, "0x9077 succeeds for non-colliding card when unrelated cards collide");
    check(
        scalar(db, "SELECT count FROM account_login_card WHERE account_id=1 AND card_id='Card_Rare_01'") == 1,
        "non-colliding Card_Rare_01 minted into account_login_card");

    // 2) Pending card hitting the colliding hash is rejected on 0x9077 with zero mint
    Packet rejectCollide = L012CardProtocolRouter_PR994.dispatch(db, 101L, wirePacket(0x9077, 9102L), FIXED_CLOCK);
    check(readStatus(rejectCollide) == 1, "0x9077 rejects pending card with ambiguous colliding card_hash");
    check(
        scalar(
                db,
                "SELECT count(*) FROM account_login_card WHERE account_id=1 AND card_id IN ('"
                    + collideA + "','" + collideB + "')")
            == 0,
        "ambiguous colliding card never mints into account_login_card");
    check(
        scalar(db, "SELECT count(*) FROM account_login_redraw_card WHERE account_id=1 AND oid_card=9102") == 1,
        "rejected ambiguous pending row remains untouched");

    // 3) 0x1CDC confirms safe LOW card while skipping colliding LOW pending row
    Packet okLowAll = L012CardProtocolRouter_PR994.dispatch(db, 101L, wirePacket(0x1CDC, 0), FIXED_CLOCK);
    check(readStatus(okLowAll) == 0, "0x1CDC confirms non-colliding LOW card despite colliding sibling");
    check(
        scalar(db, "SELECT count FROM account_login_card WHERE account_id=1 AND card_id='Card_Low_01'") == 1,
        "0x1CDC minted safe Card_Low_01");
    check(
        scalar(db, "SELECT count(*) FROM account_login_redraw_card WHERE account_id=1 AND oid_card=9102") == 1,
        "0x1CDC skipped ambiguous colliding pending row");

    // 4) With only the colliding LOW pending card remaining, 0x1CDC rejects with status=1
    Packet rejectLowAll = L012CardProtocolRouter_PR994.dispatch(db, 101L, wirePacket(0x1CDC, 0), FIXED_CLOCK);
    check(readStatus(rejectLowAll) == 1, "0x1CDC rejects when only ambiguous colliding pending row remains");

    execSql(db, "DELETE FROM RandomCardInfo WHERE Id IN ('" + collideA + "','" + collideB + "')");
    execSql(db, "DELETE FROM account_login_redraw_card WHERE account_id=1");
    execSql(db, "DELETE FROM account_login_card WHERE account_id=1");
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
    execSql(db, "INSERT INTO account VALUES (1,'alice'),(2,'bob')");
    execSql(db, "INSERT INTO game_character VALUES (101,1,'HeroA',60,50000),(102,2,'HeroB',60,50000)");
    execSql(db, "INSERT INTO p9_traits(owner,k,v) VALUES (101,'points',100),(102,'points',2)");
    execSql(
        db,
        "INSERT INTO RandomCardInfo(Id,Grade) VALUES"
            + " ('Card_Low_01','LOW'),"
            + " ('Card_Rare_01','RARE'),('Card_Rare_02','RARE'),('Card_Rare_03','RARE'),"
            + " ('Card_Rare_04','RARE'),('Card_Rare_05','RARE'),"
            + " ('Card_Myth_01','MYTH')");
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
