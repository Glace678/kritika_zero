// 【模块职责】验证 L012 同品级重抽隔离（INV-03）、三轨制卡守卫（INV-04）、账号级三轨账本与回包（INV-05）及幂等迁移。
// 【上下游】使用独立临时 SQLite 与合成只读目录验证 L012AccountPointLedger 与 L012CardEconomyGuard，不触碰生产库。
// 【线程模型与不变量】单线程确定性断言；覆盖跨级重抽为 0/50、普通积分造神卡拒单、跨角同步与非零三轨回包及幂等迁移。
// 【修改后的验证入口】运行 python3 server-source/build.py 后编译执行 org.jfzr.expansion.L012EconomyAndLedgerTest。
package org.jfzr.expansion;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.List;
import java.util.Map;
import java.util.Random;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.LoginProtocolMigration;
import org.jfzr.expansion.l012.L012AccountPointLedger;
import org.jfzr.expansion.l012.L012AccountPointLedger.PointBalance;
import org.jfzr.expansion.l012.L012AccountPointLedger.PointTrack;
import org.jfzr.expansion.l012.L012CardEconomyGuard;
import org.jfzr.feature.Phase9Endgame;
import org.jfzr.feature.WriteTxn;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.Phase9Wire;

public final class L012EconomyAndLedgerTest {
  private static int assertions;

  private record WireCardPointReply(
      int result, int normalPoint, int goldPoint, int mythPoint) {}

  public static void main(String[] args) throws Exception {
    Path tmpDir = Files.createTempDirectory("l012-economy-test-");
    try {
      String dbPath = tmpDir.resolve("l012.db").toString();
      try (Database db = new Database(dbPath, new SoloBalance(true, 0, 0, 0, 1, 150, 0))) {
        seedSchema(db);
        testInv03RedrawSameGradeIsolation(db);
        testInv04MakeCardTrackValidation(db);
        testInv05AccountSharedThreeTrackLedgerAndWireReply(db);
        testLegacyTraitsIdempotentMigration(db);
        testReadOnlyXmlCatalogAndRollback(db, tmpDir.resolve("res"));
        testMakeRandomCardBoundsAndOverflowGuards(db);
        testLedgerMinValueNegationOverflowGuard(db);
      }
      System.out.println("PASS L012EconomyAndLedgerTest assertions=" + assertions);
    } finally {
      try (var stream = Files.walk(tmpDir)) {
        stream.sorted((a, b) -> b.compareTo(a)).forEach(p -> p.toFile().delete());
      }
    }
  }

  private static void testInv03RedrawSameGradeIsolation(Database db) throws Exception {
    L012CardEconomyGuard guard = L012CardEconomyGuard.defaultGuard();
    long accountId = 10L;
    long charId = 101L;
    L012AccountPointLedger.adjust(db, accountId, PointTrack.NORMAL, 50);

    for (long oid = 1; oid <= 10; oid++) {
      execSql(
          db,
          "INSERT INTO account_login_redraw_card(account_id,oid_card,card_hash,redraw_count)"
              + " VALUES(" + accountId + "," + oid + "," + OpcodeHash.hash("Card_Low_01") + ",0)");
    }

    Random rng = new Random(20261230L);
    int totalRedraws = 0;
    int crossGradeHits = 0;
    for (long oid = 1; oid <= 10; oid++) {
      for (int attempt = 0; attempt < 5; attempt++) {
        var res = guard.redrawCard(db, accountId, oid, rng);
        totalRedraws++;
        if (!"LOW".equals(res.grade())) {
          crossGradeHits++;
        }
        String dbGrade = resolvePendingCardGrade(db, accountId, oid);
        if (!"LOW".equals(dbGrade)) {
          crossGradeHits++;
        }
        check(!res.newCardId().equals(res.previousCardId()), "redraw excludes current card when alternatives exist");
      }
    }
    check(totalRedraws == 50, "executed 50 consecutive 0xB5E2 redraws");
    check(crossGradeHits == 0, "INV-03: zero cross-grade hits out of 50 redraws");
    check(
        L012AccountPointLedger.readBalance(db, accountId).normalPoint() == 0,
        "50 LOW redraws deducted exactly 50 normal points");

    // 6th redraw on oid=1 must reject even if points are available
    L012AccountPointLedger.adjust(db, accountId, PointTrack.NORMAL, 5);
    Packet rejectedCap = guard.dispatchWire(db, charId, wireRequest(0xB5E2, 1L));
    check(readU32(rejectedCap.body(), 0) != 0, "6th redraw rejected at redraw_count cap");
    check(
        L012AccountPointLedger.readBalance(db, accountId).normalPoint() == 5,
        "rejected redraw does not deduct points");
  }

  private static void testInv04MakeCardTrackValidation(Database db) throws Exception {
    L012CardEconomyGuard guard = L012CardEconomyGuard.defaultGuard();
    long accountId = 11L;
    long charId = 111L;

    // Seed only 3 normal points, 0 gold, 0 myth
    L012AccountPointLedger.adjust(db, accountId, PointTrack.NORMAL, 3);

    // 0x7151 MakeCard Card_Myth_01 with only 3 normal points -> must reject atomically
    Packet mythReject = guard.dispatchWire(db, charId, wireRequest(0x7151, "Card_Myth_01", 1));
    WireCardPointReply mythRejectDecoded = decodeCardPointReply(mythReject, true);
    check(mythRejectDecoded.result() != 0, "INV-04: MakeCard MYTH rejected with only 3 normal points");
    check(
        scalar(db, "SELECT count(*) FROM account_login_card WHERE account_id=11 AND card_id='Card_Myth_01'")
            == 0,
        "INV-04: account_login_card unchanged after rejected MYTH craft");
    check(mythRejectDecoded.normalPoint() == 3 && mythRejectDecoded.mythPoint() == 0,
        "INV-04: normal points preserved and myth points 0 in rejection reply");

    // 0x7151 MakeCard Card_Rare_01 with only 3 normal points -> must also reject (needs gold points)
    Packet rareReject = guard.dispatchWire(db, charId, wireRequest(0x7151, "Card_Rare_01", 1));
    check(decodeCardPointReply(rareReject, true).result() != 0, "RARE card rejected without gold points");

    // Invalid card_id -> rejected atomically
    Packet unknownReject = guard.dispatchWire(db, charId, wireRequest(0x7151, "Card_Invalid_999", 1));
    check(decodeCardPointReply(unknownReject, true).result() != 0, "unknown card_id rejected");

    // Now credit 5 myth points and craft Card_Myth_01 -> must succeed and deduct 3 myth points
    L012AccountPointLedger.adjust(db, accountId, PointTrack.MYTH, 5);
    Packet mythOk = guard.dispatchWire(db, charId, wireRequest(0x7151, "Card_Myth_01", 1));
    WireCardPointReply mythOkDecoded = decodeCardPointReply(mythOk, true);
    check(mythOkDecoded.result() == 0, "INV-04: MakeCard MYTH succeeds with sufficient myth points");
    check(
        scalar(db, "SELECT count FROM account_login_card WHERE account_id=11 AND card_id='Card_Myth_01'")
            == 1,
        "INV-04: Card_Myth_01 minted into account_login_card");
    check(
        mythOkDecoded.normalPoint() == 3
            && mythOkDecoded.goldPoint() == 0
            && mythOkDecoded.mythPoint() == 2,
        "INV-04: myth points deducted accurately (5 -> 2) and reflected in reply");
  }

  private static void testInv05AccountSharedThreeTrackLedgerAndWireReply(Database db)
      throws Exception {
    L012CardEconomyGuard guard = L012CardEconomyGuard.defaultGuard();
    long accountId = 20L;
    long charA = 201L;
    long charB = 202L;

    execSql(
        db,
        "INSERT INTO account_login_card(account_id,card_id,count) VALUES"
            + " (20,'Card_Low_01',3),(20,'Card_Rare_01',2),(20,'Card_Myth_01',2)");

    // Char A disassembles 2 LOW (+2 normal), 1 RARE (+1 gold), 1 MYTH (+1 myth)
    Packet pLow = guard.dispatchWire(db, charA, wireRequest(0x9510, "Card_Low_01", 2));
    check(decodeCardPointReply(pLow, false).result() == 0, "Char A disassemble LOW succeeds");

    Packet pRare = guard.dispatchWire(db, charA, wireRequest(0x9510, "Card_Rare_01", 1));
    WireCardPointReply rareReply = decodeCardPointReply(pRare, false);
    check(rareReply.result() == 0 && rareReply.goldPoint() == 1,
        "Char A disassemble RARE credits GoldPoint=1 in wire reply");

    Packet pMyth = guard.dispatchWire(db, charA, wireRequest(0x9510, "Card_Myth_01", 1));
    WireCardPointReply mythReply = decodeCardPointReply(pMyth, false);
    check(
        mythReply.result() == 0
            && mythReply.normalPoint() == 2
            && mythReply.goldPoint() == 1
            && mythReply.mythPoint() == 1,
        "INV-05: wire reply carries real non-zero Point=2, GoldPoint=1, MythPoint=1");

    // Char B (same account) queries balance and matches account_login_profile exactly
    PointBalance charBView = L012AccountPointLedger.readBalanceForCharacter(db, charB);
    long dbNormal = scalar(db, "SELECT card_collection_point FROM account_login_profile WHERE account_id=20");
    long dbGold = scalar(db, "SELECT card_collection_gold_point FROM account_login_profile WHERE account_id=20");
    long dbMyth = scalar(db, "SELECT card_collection_myth_point FROM account_login_profile WHERE account_id=20");
    check(
        charBView.normalPoint() == 2
            && charBView.goldPoint() == 1
            && charBView.mythPoint() == 1
            && dbNormal == 2
            && dbGold == 1
            && dbMyth == 1,
        "INV-05: Char B and account_login_profile match Char A three-track balances");

    // Also test 0xF3B8 DisassembleAllCard on RARE (gradeIndex=3) from Char B
    execSql(db, "UPDATE account_login_card SET count=4 WHERE account_id=20 AND card_id='Card_Rare_01'");
    Packet pAllRare = guard.dispatchWire(db, charB, wireRequest(0xF3B8, 3));
    WireCardPointReply allRareReply = decodeCardPointReply(pAllRare, false);
    check(
        allRareReply.result() == 0
            && allRareReply.normalPoint() == 2
            && allRareReply.goldPoint() == 4
            && allRareReply.mythPoint() == 1,
        "0xF3B8 DisassembleAllCard RARE credits 3 gold points and keeps other tracks intact");
  }

  private static void testLegacyTraitsIdempotentMigration(Database db) throws Exception {
    long accountId = 30L;
    long charC = 301L;
    long charD = 302L;

    execSql(db, "INSERT INTO p9_traits(owner,k,v) VALUES (301,'points',7),(302,'points',5)");

    PointBalance firstRead = L012AccountPointLedger.readBalanceForCharacter(db, charC);
    check(
        firstRead.normalPoint() == 12 && firstRead.goldPoint() == 0 && firstRead.mythPoint() == 0,
        "legacy p9_traits(k='points') across characters summed into account_login_profile");
    check(
        scalar(db, "SELECT coalesce(sum(v),0) FROM p9_traits WHERE owner IN (301,302) AND k='points'")
            == 0,
        "legacy p9_traits rows zeroed after migration");

    // Repeated reads and explicit migration calls must be strictly idempotent
    PointBalance secondRead = L012AccountPointLedger.readBalanceForCharacter(db, charD);
    check(secondRead.normalPoint() == 12, "second read does not double-count legacy points");
    try (Connection conn = db.open();
        WriteTxn tx = new WriteTxn(conn)) {
      int migratedAgain = L012AccountPointLedger.migrateLegacyPointsInTxn(conn, accountId);
      tx.commit();
      check(migratedAgain == 0, "explicit re-migration returns 0");
    }
    check(
        scalar(db, "SELECT card_collection_point FROM account_login_profile WHERE account_id=30")
            == 12,
        "account_login_profile remains 12 after repeated migrations");
  }

  private static void testReadOnlyXmlCatalogAndRollback(Database db, Path resRoot)
      throws Exception {
    Path dbDir = Files.createDirectories(resRoot.resolve("Common/Database"));
    Files.writeString(
        dbDir.resolve("Cards.xml"),
        """
        <Cards>
          <GradeRule grade="MYTH" track="MYTH" disassembleYield="1" redrawCost="2" makeCost="5" makeRandomCost="5"/>
        </Cards>
        """);
    L012CardEconomyGuard xmlGuard = L012CardEconomyGuard.fromResourceRoot(resRoot);
    check(xmlGuard.ruleForGrade("MYTH").makeCost() == 5, "loaded MYTH makeCost=5 from read-only Cards.xml");

    long accountId = 31L;
    L012AccountPointLedger.adjust(db, accountId, PointTrack.MYTH, 4);
    boolean rejected = false;
    try {
      xmlGuard.makeCard(db, accountId, "Card_Myth_01", 1);
    } catch (IllegalStateException expected) {
      rejected = true;
    }
    check(rejected, "XML-overridden MYTH makeCost=5 rejects balance of 4");
    check(
        L012AccountPointLedger.readBalance(db, accountId).mythPoint() == 4,
        "balance rolled back cleanly on rejection");

    L012AccountPointLedger.adjust(db, accountId, PointTrack.MYTH, 1);
    var ok = xmlGuard.makeCard(db, accountId, "Card_Myth_01", 1);
    check(ok.totalCost() == 5 && ok.balance().mythPoint() == 0, "XML-overridden MYTH craft deducts 5");
  }

  private static void testMakeRandomCardBoundsAndOverflowGuards(Database db) throws Exception {
    L012CardEconomyGuard guard = L012CardEconomyGuard.defaultGuard();
    long accountId = 32L;
    long charId = 321L;
    L012AccountPointLedger.adjust(db, accountId, PointTrack.NORMAL, 10);
    L012AccountPointLedger.adjust(db, accountId, PointTrack.GOLD, 20);
    L012AccountPointLedger.adjust(db, accountId, PointTrack.MYTH, 30);

    int[] invalidCounts = {-100, 0, L012CardEconomyGuard.MAX_MAKE_COUNT + 1, Integer.MAX_VALUE};
    for (int badCount : invalidCounts) {
      Packet reject = guard.dispatchWire(db, charId, wireRequest(0x135B, "MYTH", badCount));
      WireCardPointReply decoded = decodeCardPointReply(reject, true);
      check(decoded.result() == 1, "0x135B rejects invalid count=" + badCount + " with status=1");
      check(
          decoded.normalPoint() == 10 && decoded.goldPoint() == 20 && decoded.mythPoint() == 30,
          "0x135B invalid count=" + badCount + " leaves three-track points unchanged");
    }
    check(
        scalar(db, "SELECT count(*) FROM account_login_card WHERE account_id=32") == 0,
        "0x135B invalid counts write zero rows to account_login_card");

    // Verify ArithmeticException from Math.multiplyExact is caught as status=1 in executeWireInTxn
    L012CardEconomyGuard overflowGuard =
        new L012CardEconomyGuard(
            Map.of(
                "MYTH",
                new L012CardEconomyGuard.GradeRule(
                    "MYTH", PointTrack.MYTH, 1, 1, 3, Integer.MAX_VALUE / 2)));
    Packet overflowReject = overflowGuard.dispatchWire(db, charId, wireRequest(0x135B, "MYTH", 3));
    WireCardPointReply overflowDecoded = decodeCardPointReply(overflowReject, true);
    check(overflowDecoded.result() == 1, "0x135B multiplyExact overflow returns status=1");
    check(
        overflowDecoded.normalPoint() == 10
            && overflowDecoded.goldPoint() == 20
            && overflowDecoded.mythPoint() == 30,
        "0x135B multiplyExact overflow leaves three-track points unchanged");
    check(
        scalar(db, "SELECT count(*) FROM account_login_card WHERE account_id=32") == 0,
        "0x135B multiplyExact overflow writes zero rows to account_login_card");

    // Direct *InTxn entry points must also reject invalid count / null rng without wrapper
    try (Connection conn = db.open();
        WriteTxn tx = new WriteTxn(conn)) {
      boolean negRejected = false;
      try {
        guard.makeRandomCardInTxn(conn, accountId, "MYTH", -100, new Random(1L));
      } catch (IllegalArgumentException expected) {
        negRejected = true;
      }
      check(negRejected, "makeRandomCardInTxn directly rejects negative count");

      boolean nullRngRejected = false;
      try {
        guard.makeRandomCardInTxn(conn, accountId, "MYTH", 1, null);
      } catch (IllegalArgumentException expected) {
        nullRngRejected = true;
      }
      check(nullRngRejected, "makeRandomCardInTxn directly rejects null rng");
    }
  }

  private static void testLedgerMinValueNegationOverflowGuard(Database db) throws Exception {
    long accountId = 32L;
    PointBalance before = L012AccountPointLedger.readBalance(db, accountId);

    boolean wrapperRejected = false;
    try {
      L012AccountPointLedger.adjust(db, accountId, PointTrack.GOLD, Integer.MIN_VALUE);
    } catch (IllegalArgumentException | ArithmeticException expected) {
      wrapperRejected = true;
    }
    check(wrapperRejected, "adjust(Integer.MIN_VALUE) throws controlled exception");

    boolean inTxnRejected = false;
    try (Connection conn = db.open();
        WriteTxn tx = new WriteTxn(conn)) {
      try {
        L012AccountPointLedger.adjustInTxn(conn, accountId, PointTrack.GOLD, Integer.MIN_VALUE);
      } catch (IllegalArgumentException | ArithmeticException expected) {
        inTxnRejected = true;
      }
    }
    check(inTxnRejected, "adjustInTxn(Integer.MIN_VALUE) throws controlled exception");

    PointBalance after = L012AccountPointLedger.readBalance(db, accountId);
    check(
        after.equals(before) && after.goldPoint() == 20,
        "account_login_profile gold balance remains unchanged after Integer.MIN_VALUE rejection");
  }

  private static void seedSchema(Database db) throws Exception {
    execSql(db, "CREATE TABLE account (id INTEGER PRIMARY KEY, login TEXT UNIQUE NOT NULL)");
    execSql(
        db,
        "CREATE TABLE game_character (id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL,"
            + " name TEXT UNIQUE NOT NULL)");
    LoginProtocolMigration.apply(db, "local-world");
    Phase9Endgame.install(db);
    execSql(db, "CREATE TABLE RandomCardInfo (Id TEXT, Grade TEXT)");
    execSql(
        db,
        "INSERT INTO RandomCardInfo(Id,Grade) VALUES"
            + " ('Card_Low_01','LOW'),('Card_Low_02','LOW'),('Card_Low_03','LOW'),"
            + " ('Card_Mid_01','MIDDLE'),('Card_High_01','HIGH'),"
            + " ('Card_Rare_01','RARE'),('Card_Rare_02','RARE'),"
            + " ('Card_Myth_01','MYTH'),('Card_Myth_02','MYTH')");
    execSql(
        db,
        "INSERT INTO account(id,login) VALUES"
            + " (10,'acc10'),(11,'acc11'),(20,'acc20'),(30,'acc30'),(31,'acc31'),(32,'acc32')");
    execSql(
        db,
        "INSERT INTO game_character(id,account_id,name) VALUES"
            + " (101,10,'Char10A'),(111,11,'Char11A'),"
            + " (201,20,'Char20A'),(202,20,'Char20B'),"
            + " (301,30,'Char30A'),(302,30,'Char30B'),(311,31,'Char31A'),(321,32,'Char32A')");
  }

  private static String resolvePendingCardGrade(Database db, long accountId, long oidCard)
      throws Exception {
    long hash =
        scalar(
            db,
            "SELECT card_hash FROM account_login_redraw_card WHERE account_id="
                + accountId + " AND oid_card=" + oidCard);
    try (Connection conn = db.open();
        var ps = conn.prepareStatement("SELECT Id, Grade FROM RandomCardInfo");
        var rs = ps.executeQuery()) {
      while (rs.next()) {
        if (OpcodeHash.hash(rs.getString(1)) == hash) {
          return rs.getString(2);
        }
      }
    }
    throw new AssertionError("No RandomCardInfo matches card_hash=" + hash);
  }

  private static Phase9Wire.Request wireRequest(int opcode, Object... fields) {
    var shape =
        Phase9Wire.shapes().stream()
            .filter(s -> s.opcode() == opcode)
            .findFirst()
            .orElseThrow();
    return new Phase9Wire.Request(shape, List.of(fields));
  }

  private static WireCardPointReply decodeCardPointReply(Packet packet, boolean hasRedrawArray) {
    ByteBuffer buf = ByteBuffer.wrap(packet.body()).order(ByteOrder.LITTLE_ENDIAN);
    int result = buf.getInt();
    // Skip Cards map: tag(u16) + MAP_TAG(u16) + count(u32)
    buf.getShort();
    buf.getShort();
    int cardCount = buf.getInt();
    for (int i = 0; i < cardCount; i++) {
      int wideLen = buf.getShort() & 0xFFFF;
      buf.position(buf.position() + wideLen * 2);
      buf.getShort(); // item_second_i
      buf.getShort(); // pair
      buf.getInt(); // count
      buf.getInt(); // level
    }
    if (hasRedrawArray) {
      buf.getShort();
      buf.getShort();
      int redrawCount = buf.getInt();
      for (int i = 0; i < redrawCount; i++) {
        buf.getShort(); // item_i
        buf.getShort(); // Apple::RedrawCardCollectionCardInfo
        buf.getLong(); // oid_card
        buf.getInt(); // card_hash
        buf.getShort(); // ExpirationTime
        buf.getShort(); // Apple::DateTime
        buf.getLong(); // micros
        buf.getInt(); // redraw_count
      }
    }
    int normalPoint = buf.getInt();
    int goldPoint = buf.getInt();
    int mythPoint = buf.getInt();
    check(buf.remaining() == 0, "wire card point reply fully consumed with no trailing bytes");
    return new WireCardPointReply(result, normalPoint, goldPoint, mythPoint);
  }

  private static int readU32(byte[] body, int offset) {
    return ByteBuffer.wrap(body, offset, 4).order(ByteOrder.LITTLE_ENDIAN).getInt();
  }

  private static long scalar(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        var rs = st.executeQuery(sql)) {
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

  private static void check(boolean ok, String message) {
    if (!ok) {
      throw new AssertionError("FAIL: " + message);
    }
    assertions++;
  }
}
