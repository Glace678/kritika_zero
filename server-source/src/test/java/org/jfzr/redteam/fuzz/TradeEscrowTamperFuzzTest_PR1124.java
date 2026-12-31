// 【模块职责】验证 L067 交易反作弊胶囊的跨容器 OID 分身检出、缺表降级、协议频控场景拦截与货币守恒校验。
// 【上游入口与下游输出】独立 main 入口运行内存 SQLite 用例，输出断言统计并在任一回归失败时抛出 AssertionError。
// 【线程模型与不变量】单线程隔离内存库执行，每次测试前后清理状态，不写入仓库或外部文件。
// 【安全修改指南（供人类与轻量 AI 阅读）】仅测试公开契约；通过 javac + java 直接执行全量验证。

package org.jfzr.redteam.fuzz;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import org.jfzr.fairplay.EconomyAndProtocolValidator.Container;
import org.jfzr.fairplay.EconomyAndProtocolValidator.Scene;
import org.jfzr.fairplay.Signal;
import org.jfzr.redteam.guards.L067_TradeFairPlayAuditGuard;
import org.jfzr.redteam.guards.L067_TradeFairPlayAuditGuard.Decision;

/**
 * L067 交易托管分身、高频刷包、非城镇发包与货币守恒模糊/回归测试。
 */
public final class TradeEscrowTamperFuzzTest_PR1124 {
  private static int assertions;

  private TradeEscrowTamperFuzzTest_PR1124() {}

  public static void main(String[] args) throws Exception {
    L067_TradeFairPlayAuditGuard.resetAllStates();
    testBagAndTradeEscrowHeldDuplicateOid();
    testBagAndAuctionEscrowDuplicateOid();
    testBagAndMailAttachmentHeldDuplicateOid();
    testZeroOidFallbackIdDuplicateOid();
    testMissingTablesGracefulDegradation();
    testTradeProtocolSceneAndSequenceGuard();
    testTradeProtocolHighFrequencyFloodBlocked();
    testTradeCurrencyConservationAndRateGuard();
    System.out.println(
        "[L067] TradeEscrowTamperFuzzTest PASS (assertions=" + assertions + ")");
  }

  private static void check(boolean condition, String label) {
    if (!condition) {
      throw new AssertionError("L067 assertion failed: " + label);
    }
    assertions++;
  }

  private static Connection openMemoryDb() throws SQLException {
    return DriverManager.getConnection("jdbc:sqlite::memory:");
  }

  private static void createInventoryTable(Connection conn) throws SQLException {
    try (Statement stmt = conn.createStatement()) {
      stmt.execute(
          "CREATE TABLE character_inventory ("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT,"
              + "character_id INTEGER NOT NULL,"
              + "item_serial INTEGER NOT NULL,"
              + "item_serial_hi INTEGER DEFAULT 0)");
    }
  }

  private static void createTradeEscrowTable(Connection conn) throws SQLException {
    try (Statement stmt = conn.createStatement()) {
      stmt.execute(
          "CREATE TABLE trade_escrow_items ("
              + "escrow_id INTEGER PRIMARY KEY AUTOINCREMENT,"
              + "trade_id TEXT NOT NULL,"
              + "owner_id INTEGER NOT NULL,"
              + "item_uid INTEGER NOT NULL,"
              + "state TEXT NOT NULL)");
    }
  }

  private static void createAuctionEscrowTable(Connection conn) throws SQLException {
    try (Statement stmt = conn.createStatement()) {
      stmt.execute(
          "CREATE TABLE economy_auction_escrow ("
              + "oid INTEGER PRIMARY KEY,"
              + "seller INTEGER NOT NULL,"
              + "item_uid INTEGER NOT NULL)");
    }
  }

  private static void createMailTables(Connection conn) throws SQLException {
    try (Statement stmt = conn.createStatement()) {
      stmt.execute(
          "CREATE TABLE track2_mail ("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT,"
              + "owner INTEGER NOT NULL)");
      stmt.execute(
          "CREATE TABLE mail_attachments ("
              + "attach_id INTEGER PRIMARY KEY AUTOINCREMENT,"
              + "mail_id INTEGER NOT NULL,"
              + "item_uid INTEGER NOT NULL,"
              + "state TEXT NOT NULL)");
    }
  }

  private static void testBagAndTradeEscrowHeldDuplicateOid() throws Exception {
    try (Connection conn = openMemoryDb();
        Statement stmt = conn.createStatement()) {
      createInventoryTable(conn);
      createTradeEscrowTable(conn);
      stmt.execute(
          "INSERT INTO character_inventory(id, character_id, item_serial, item_serial_hi) "
              + "VALUES (10, 1001, 50001, 0)");
      stmt.execute(
          "INSERT INTO trade_escrow_items(escrow_id, trade_id, owner_id, item_uid, state) "
              + "VALUES (20, 'tr-1', 1001, 50001, 'SETTLED')");
      Decision settledOk = L067_TradeFairPlayAuditGuard.auditCrossContainerDuplicates(conn);
      check(!settledOk.blocked(), "SETTLED escrow row must not trigger duplicate");

      stmt.execute(
          "INSERT INTO trade_escrow_items(escrow_id, trade_id, owner_id, item_uid, state) "
              + "VALUES (21, 'tr-2', 1002, 50001, 'HELD')");
      Decision dup = L067_TradeFairPlayAuditGuard.auditCrossContainerDuplicates(conn);
      check(dup.blocked(), "BAG + trade_escrow_items(HELD) duplicate must block");
      check(dup.signal().kind() == Signal.Kind.DUPLICATE_OID, "signal kind must be DUPLICATE_OID");
      check(dup.collisions().size() == 1, "expected exactly 1 cross-container collision");
      check(dup.collisions().get(0).oid() == 50001L, "colliding OID must be 50001");
      check(
          dup.collisions().get(0).first().location() == Container.ESCROW
              || dup.collisions().get(0).second().location() == Container.ESCROW,
          "collision must include ESCROW container");
    }
  }

  private static void testBagAndAuctionEscrowDuplicateOid() throws Exception {
    try (Connection conn = openMemoryDb();
        Statement stmt = conn.createStatement()) {
      createInventoryTable(conn);
      createAuctionEscrowTable(conn);
      long hi = 2L;
      long lo = 9001L;
      long fullUid = (hi << 32) | lo;
      stmt.execute(
          "INSERT INTO character_inventory(id, character_id, item_serial, item_serial_hi) "
              + "VALUES (11, 2001, " + lo + ", " + hi + ")");
      stmt.execute(
          "INSERT INTO economy_auction_escrow(oid, seller, item_uid) "
              + "VALUES (301, 2001, " + fullUid + ")");
      Decision dup = L067_TradeFairPlayAuditGuard.auditCrossContainerDuplicates(conn);
      check(dup.blocked(), "BAG + economy_auction_escrow duplicate must block");
      check(dup.signal().kind() == Signal.Kind.DUPLICATE_OID, "auction collision DUPLICATE_OID");
      check(dup.collisions().get(0).oid() == fullUid, "64-bit OID must match exactly");
    }
  }

  private static void testBagAndMailAttachmentHeldDuplicateOid() throws Exception {
    try (Connection conn = openMemoryDb();
        Statement stmt = conn.createStatement()) {
      createInventoryTable(conn);
      createMailTables(conn);
      stmt.execute(
          "INSERT INTO character_inventory(id, character_id, item_serial, item_serial_hi) "
              + "VALUES (12, 3001, 88001, 0)");
      stmt.execute("INSERT INTO track2_mail(id, owner) VALUES (50, 3002)");
      stmt.execute(
          "INSERT INTO mail_attachments(attach_id, mail_id, item_uid, state) "
              + "VALUES (60, 50, 88001, 'CLAIMED')");
      check(
          !L067_TradeFairPlayAuditGuard.auditCrossContainerDuplicates(conn).blocked(),
          "CLAIMED mail attachment must not trigger duplicate");

      stmt.execute(
          "INSERT INTO mail_attachments(attach_id, mail_id, item_uid, state) "
              + "VALUES (61, 50, 88001, 'HELD')");
      Decision dup = L067_TradeFairPlayAuditGuard.auditCrossContainerDuplicates(conn);
      check(dup.blocked(), "BAG + mail_attachments(HELD) duplicate must block");
      check(dup.signal().kind() == Signal.Kind.DUPLICATE_OID, "mail collision DUPLICATE_OID");
      check(
          dup.collisions().get(0).first().location() == Container.MAIL
              || dup.collisions().get(0).second().location() == Container.MAIL,
          "collision must include MAIL container");
    }
  }

  private static void testZeroOidFallbackIdDuplicateOid() throws Exception {
    try (Connection conn = openMemoryDb();
        Statement stmt = conn.createStatement()) {
      createInventoryTable(conn);
      createTradeEscrowTable(conn);
      stmt.execute(
          "INSERT INTO character_inventory(id, character_id, item_serial, item_serial_hi) "
              + "VALUES (777, 4001, 0, 0)");
      stmt.execute(
          "INSERT INTO trade_escrow_items(escrow_id, trade_id, owner_id, item_uid, state) "
              + "VALUES (99, 'tr-fallback', 4002, 777, 'HELD')");
      Decision dup = L067_TradeFairPlayAuditGuard.auditCrossContainerDuplicates(conn);
      check(dup.blocked(), "oid==0 fallback to id=777 must detect cross-container duplicate");
      check(dup.signal().kind() == Signal.Kind.DUPLICATE_OID, "fallback signal must be DUPLICATE_OID");
      check(dup.collisions().get(0).oid() == 777L, "fallback colliding OID must equal row id 777");
    }
  }

  private static void testMissingTablesGracefulDegradation() throws Exception {
    try (Connection conn = openMemoryDb();
        Statement stmt = conn.createStatement()) {
      createInventoryTable(conn);
      stmt.execute(
          "INSERT INTO character_inventory(id, character_id, item_serial, item_serial_hi) "
              + "VALUES (1, 5001, 90001, 0)");
      Decision ok = L067_TradeFairPlayAuditGuard.auditCrossContainerDuplicates(conn);
      check(!ok.blocked(), "missing escrow/auction/mail tables must degrade cleanly");
      check(ok.collisions().isEmpty(), "no collisions expected on clean inventory");
    }
  }

  private static void testTradeProtocolSceneAndSequenceGuard() {
    L067_TradeFairPlayAuditGuard.resetAllStates();
    long actor = 6001L;
    Decision ok =
        L067_TradeFairPlayAuditGuard.checkTradeProtocolRateAndScene(
            actor, 1000L, 1L, Scene.TOWN, 16L, 256L);
    check(!ok.blocked(), "valid TOWN trade packet must pass");

    Decision stageRejected =
        L067_TradeFairPlayAuditGuard.checkTradeProtocolRateAndScene(
            actor, 1010L, 2L, Scene.STAGE, 16L, 256L);
    check(stageRejected.blocked(), "STAGE trade packet must be blocked");
    check(stageRejected.signal().kind() == Signal.Kind.PHASE, "STAGE must emit PHASE");

    Decision anyRejected =
        L067_TradeFairPlayAuditGuard.checkTradeProtocolRateAndScene(
            actor, 1020L, 3L, Scene.ANY, 16L, 256L);
    check(anyRejected.blocked(), "Scene.ANY trade packet must be blocked");
    check(anyRejected.signal().kind() == Signal.Kind.PHASE, "ANY must emit PHASE");

    Decision clockRollback =
        L067_TradeFairPlayAuditGuard.checkTradeProtocolRateAndScene(
            actor, 900L, 4L, Scene.TOWN, 16L, 256L);
    check(clockRollback.blocked(), "timestamp rollback must be blocked");
    check(clockRollback.signal().kind() == Signal.Kind.PHASE, "rollback must emit PHASE");

    Decision seqReplay =
        L067_TradeFairPlayAuditGuard.checkTradeProtocolRateAndScene(
            actor, 1030L, 1L, Scene.TOWN, 16L, 256L);
    check(seqReplay.blocked(), "replayed sequence must be blocked");
    check(seqReplay.signal().kind() == Signal.Kind.SEQUENCE, "replay must emit SEQUENCE");
  }

  private static void testTradeProtocolHighFrequencyFloodBlocked() {
    L067_TradeFairPlayAuditGuard.resetAllStates();
    long actor = 6002L;
    int blockedCount = 0;
    for (int i = 1; i <= 100; i++) {
      Decision d =
          L067_TradeFairPlayAuditGuard.checkTradeProtocolRateAndScene(
              actor, 2000L, i, Scene.TOWN, 16L, 256L);
      if (d.blocked()) {
        check(d.signal().kind() == Signal.Kind.RATE, "flood block must emit RATE");
        blockedCount++;
      }
    }
    check(blockedCount == 20, "100 packets in 0ms should block exactly 20 after 80 burst credits");
  }

  private static void testTradeCurrencyConservationAndRateGuard() {
    L067_TradeFairPlayAuditGuard.resetAllStates();
    Decision validPair =
        L067_TradeFairPlayAuditGuard.auditTradeCurrencyConservation(
            7001L, 7002L, 3000L, 1000L, -250L, 750L, 500L, 250L, 750L);
    check(!validPair.blocked(), "valid zero-sum trade currency must pass");

    Decision tamperedAfter =
        L067_TradeFairPlayAuditGuard.auditTradeCurrencyDelta(7001L, 3010L, 750L, -100L, 750L);
    check(tamperedAfter.blocked(), "before + delta != after must block");
    check(tamperedAfter.signal().kind() == Signal.Kind.CURRENCY, "mismatch must emit CURRENCY");

    Decision nonZeroSum =
        L067_TradeFairPlayAuditGuard.auditTradeCurrencyConservation(
            7003L, 7004L, 3020L, 1000L, -100L, 900L, 500L, 500L, 1000L);
    check(nonZeroSum.blocked(), "non-zero-sum gold inflation must block");
    check(nonZeroSum.signal().kind() == Signal.Kind.CURRENCY, "inflation must emit CURRENCY");

    long floodActor = 7005L;
    int currencyBlocked = 0;
    for (int i = 0; i < 40; i++) {
      Decision d =
          L067_TradeFairPlayAuditGuard.auditTradeCurrencyDelta(
              floodActor, 4000L, 1000L + i, 1L, 1001L + i);
      if (d.blocked()) {
        check(d.signal().kind() == Signal.Kind.CURRENCY, "currency flood must emit CURRENCY");
        currencyBlocked++;
      }
    }
    check(currencyBlocked == 10, "40 trade currency ops in 0ms must block 10 after 30 burst");
  }
}
