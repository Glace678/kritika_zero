// 【模块职责】验证金钻交易所多次部分撮合、部分成交后撤单与过期清理终态保护闭环。
// 【上游入口与下游输出】在隔离临时 SQLite 上分发 P12CashExchange 协议，核对角色钱包、托管、元数据与复式账本。
// 【线程模型与不变量】单测独占临时库，验证总金币与总点券零偏差守恒、复式借贷平衡、终态不被过期覆写。
// 【安全修改指南】以 java -ea org.jfzr.economy.zenith.LoopG11CashExchangeClosureRegression 运行，不改原版费率。

package org.jfzr.economy.zenith;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.economy.MailService;
import org.jfzr.economy.TradeModels;
import org.jfzr.feature.P12EconomyService;
import org.jfzr.feature.P12StockSaveBridge;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.session.Session;

public final class LoopG11CashExchangeClosureRegression {
  private static int assertions;

  private LoopG11CashExchangeClosureRegression() {}

  private static void check(boolean cond, String label) {
    assertions++;
    if (!cond) {
      throw new AssertionError("LoopG11CashExchangeClosureRegression failed: " + label);
    }
  }

  private static Session makeSession(int charId, long accountId, String name) {
    Session s = new Session("g11-ce-" + charId, null, null);
    s.characterId(charId);
    s.accountId(accountId);
    s.playerSerial(charId * 10);
    s.account(name);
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

  private static long[] wallet(Database db, int charId) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement("SELECT gold, dia FROM game_character WHERE id=?")) {
      ps.setInt(1, charId);
      try (ResultSet rs = ps.executeQuery()) {
        rs.next();
        return new long[] {rs.getLong(1), rs.getLong(2)};
      }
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

  private static void seedStockSchema(Database db) throws Exception {
    exec(db, "CREATE TABLE account(id INTEGER PRIMARY KEY, login TEXT UNIQUE,"
        + " cash_point INTEGER NOT NULL DEFAULT 0, banned INTEGER NOT NULL DEFAULT 0)");
    exec(db, "CREATE TABLE game_character(id INTEGER PRIMARY KEY, account_id INTEGER,"
        + " name TEXT, gold INTEGER NOT NULL DEFAULT 0, dia INTEGER NOT NULL DEFAULT 0,"
        + " delete_at TEXT, updated_at TEXT)");
    exec(db, "INSERT INTO account VALUES(1,'Seller',0,0),(2,'BuyerA',0,0),(3,'BuyerB',0,0),(4,'BuyerC',0,0)");
    exec(db, "INSERT INTO game_character VALUES"
        + "(201,1,'Seller',10000,500,NULL,'now'),"
        + "(202,2,'BuyerA',10000,500,NULL,'now'),"
        + "(203,3,'BuyerB',10000,500,NULL,'now'),"
        + "(204,4,'BuyerC',10000,500,NULL,'now')");
  }

  private static long totalGold(Database db) throws Exception {
    long players = queryLong(db, "SELECT COALESCE(SUM(gold), 0) FROM game_character");
    long escrow = queryLong(db, "SELECT COALESCE(SUM(gold), 0) FROM economy_cash_escrow");
    return players + escrow;
  }

  private static long totalDia(Database db) throws Exception {
    return queryLong(db, "SELECT COALESCE(SUM(dia), 0) FROM game_character");
  }

  private static void verifyMultiPartialFillsToCompletion(Database db, P12WaveStateDao dao) throws Exception {
    Session seller = makeSession(201, 1L, "Seller");
    Session buyerA = makeSession(202, 2L, "BuyerA");
    Session buyerB = makeSession(203, 3L, "BuyerB");
    Session buyerC = makeSession(204, 4L, "BuyerC");
    long goldStart = 40_000L;
    long diaStart = 2_000L;

    Map<String, Object> reg = dispatch(db, seller, P12EconomyService.OP_CASH_EXCHANGE_REGISTER,
        new PacketWriter().u32(1000).u32(100).u32(24).toByteArray());
    long orderId = ((Number) reg.get("CashExchangeSerial")).longValue();
    check(orderId > 0L, "register 1000 gold / 100 dia creates order");
    check(wallet(db, 201)[0] == 9000L, "seller escrowed 1000 gold");
    check("LISTED".equals(queryString(db, "SELECT status FROM p12_cash_exchange_meta WHERE order_id=?", orderId)),
        "meta recorded LISTED atomically on register");

    // 1st partial buy: Buyer A buys 300 gold / 30 dia
    Map<String, Object> buy1 = dispatch(db, buyerA, P12EconomyService.OP_CASH_EXCHANGE_BUY_GOLD,
        new PacketWriter().u64(orderId).u32(300).u32(30).toByteArray());
    check(((Number) buy1.get("Result")).intValue() == 0, "1st partial buy (300/30) succeeds");
    check(wallet(db, 202)[0] == 10300L && wallet(db, 202)[1] == 470L, "Buyer A wallet updated after 1st partial");
    check(wallet(db, 201)[1] == 530L, "Seller received 30 dia after 1st partial");
    check(queryLong(db, "SELECT remaining_gold FROM p12_cash_exchange_meta WHERE order_id=?", orderId) == 700L,
        "meta remaining_gold=700 after 1st partial");
    check(totalGold(db) == goldStart && totalDia(db) == diaStart, "conservation holds after 1st partial");

    // 2nd partial buy: Buyer B buys 300 gold / 30 dia (previously failed with Duplicate settlement)
    Map<String, Object> buy2 = dispatch(db, buyerB, P12EconomyService.OP_CASH_EXCHANGE_BUY_GOLD,
        new PacketWriter().u64(orderId).u32(300).u32(30).toByteArray());
    check(((Number) buy2.get("Result")).intValue() == 0, "2nd partial buy (300/30) succeeds with unique ledger key");
    check(wallet(db, 203)[0] == 10300L && wallet(db, 203)[1] == 470L, "Buyer B wallet updated after 2nd partial");
    check(wallet(db, 201)[1] == 560L, "Seller received 60 dia cumulative after 2nd partial");
    check(queryLong(db, "SELECT remaining_gold FROM p12_cash_exchange_meta WHERE order_id=?", orderId) == 400L,
        "meta remaining_gold=400 after 2nd partial");
    check(queryLong(db, "SELECT gold FROM economy_cash_escrow WHERE order_id=?", orderId) == 400L,
        "escrow gold=400 after 2nd partial");
    check(totalGold(db) == goldStart && totalDia(db) == diaStart, "conservation holds after 2nd partial");

    // 3rd buy: Buyer C clears remaining 400 gold / 40 dia
    Map<String, Object> buy3 = dispatch(db, buyerC, P12EconomyService.OP_CASH_EXCHANGE_BUY_GOLD,
        new PacketWriter().u64(orderId).u32(400).u32(40).toByteArray());
    check(((Number) buy3.get("Result")).intValue() == 0, "final buy (400/40) clears remaining order");
    check(wallet(db, 204)[0] == 10400L && wallet(db, 204)[1] == 460L, "Buyer C wallet updated after final buy");
    check(wallet(db, 201)[0] == 9000L && wallet(db, 201)[1] == 600L, "Seller final wallet exact (9000 gold, 600 dia)");
    check("MATCHED".equals(queryString(db, "SELECT status FROM p12_cash_exchange_order WHERE order_id=?", orderId)),
        "order status is MATCHED after final buy");
    check("MATCHED".equals(queryString(db, "SELECT status FROM p12_cash_exchange_meta WHERE order_id=?", orderId)),
        "meta status is MATCHED after final buy");
    check(queryLong(db, "SELECT COUNT(*) FROM economy_cash_escrow WHERE order_id=?", orderId) == 0L,
        "escrow cleared after final buy");
    check(totalGold(db) == goldStart && totalDia(db) == diaStart, "strict total gold & dia conservation after full fill");

    // Expired sweep must not overwrite MATCHED terminal meta
    long futureMs = System.currentTimeMillis() + 100_000_000L;
    check(P12EconomyService.expireCashExchangeOrders(dao, futureMs) == 0, "expire sweep skips MATCHED order");
    check("MATCHED".equals(queryString(db, "SELECT status FROM p12_cash_exchange_meta WHERE order_id=?", orderId)),
        "MATCHED meta preserved after expire sweep");

    // Even if meta were stale LISTED/PARTIAL while order is already MATCHED, expire sweep must NOT overwrite it
    exec(db, "UPDATE p12_cash_exchange_meta SET status='PARTIAL', expires_at=1 WHERE order_id=" + orderId);
    check(P12EconomyService.expireCashExchangeOrders(dao, futureMs) == 0,
        "expire sweep returns 0 when order row already MATCHED");
    check("PARTIAL".equals(queryString(db, "SELECT status FROM p12_cash_exchange_meta WHERE order_id=?", orderId)),
        "expire sweep does NOT overwrite meta to EXPIRED when order update affects 0 rows");
    exec(db, "UPDATE p12_cash_exchange_meta SET status='MATCHED' WHERE order_id=" + orderId);
  }

  private static void verifyPartialThenCancelAndExpirySafety(Database db, P12WaveStateDao dao) throws Exception {
    Session seller = makeSession(201, 1L, "Seller");
    Session buyerA = makeSession(202, 2L, "BuyerA");
    long goldTotalBefore = totalGold(db);
    long diaTotalBefore = totalDia(db);

    // Register 1000/100 -> partial buy 300/30 -> cancel refunds exact 700
    Map<String, Object> reg = dispatch(db, seller, P12EconomyService.OP_CASH_EXCHANGE_REGISTER,
        new PacketWriter().u32(1000).u32(100).u32(24).toByteArray());
    long order2 = ((Number) reg.get("CashExchangeSerial")).longValue();
    check(((Number) dispatch(db, buyerA, P12EconomyService.OP_CASH_EXCHANGE_BUY_GOLD,
        new PacketWriter().u64(order2).u32(300).u32(30).toByteArray()).get("Result")).intValue() == 0,
        "partial 300/30 before cancel succeeds");
    long sellerGoldBeforeCancel = wallet(db, 201)[0];
    Map<String, Object> cancel = dispatch(db, seller, P12EconomyService.OP_CASH_EXCHANGE_UNREGISTER,
        new PacketWriter().u64(order2).toByteArray());
    check(((Number) cancel.get("Result")).intValue() == 0, "cancel after partial succeeds");
    check(wallet(db, 201)[0] == sellerGoldBeforeCancel + 700L, "cancel refunds exact remaining 700 gold");
    check("CANCELLED".equals(queryString(db, "SELECT status FROM p12_cash_exchange_order WHERE order_id=?", order2)),
        "order2 status is CANCELLED");
    check("CANCELLED".equals(queryString(db, "SELECT status FROM p12_cash_exchange_meta WHERE order_id=?", order2)),
        "order2 meta status is CANCELLED");

    // Expire sweep must not overwrite CANCELLED order
    long futureMs = System.currentTimeMillis() + 100_000_000L;
    check(P12EconomyService.expireCashExchangeOrders(dao, futureMs) == 0, "expire sweep skips CANCELLED order");
    check("CANCELLED".equals(queryString(db, "SELECT status FROM p12_cash_exchange_meta WHERE order_id=?", order2)),
        "CANCELLED meta preserved after expire sweep");

    // Register 1000/100 -> partial buy 400/40 -> expire sweeps exact remaining 600 (not 1000)
    Map<String, Object> reg3 = dispatch(db, seller, P12EconomyService.OP_CASH_EXCHANGE_REGISTER,
        new PacketWriter().u32(1000).u32(100).u32(1).toByteArray());
    long order3 = ((Number) reg3.get("CashExchangeSerial")).longValue();
    check(((Number) dispatch(db, buyerA, P12EconomyService.OP_CASH_EXCHANGE_BUY_GOLD,
        new PacketWriter().u64(order3).u32(400).u32(40).toByteArray()).get("Result")).intValue() == 0,
        "partial 400/40 before expiry succeeds");
    // Simulate stale remaining_gold in meta to prove expiry re-reads authoritative escrow balance in tx
    exec(db, "UPDATE p12_cash_exchange_meta SET remaining_gold=1000 WHERE order_id=" + order3);
    long sellerGoldBeforeExpire = wallet(db, 201)[0];
    int swept = P12EconomyService.expireCashExchangeOrders(dao, futureMs);
    check(swept == 1, "expired 1 partial stale order");
    check(wallet(db, 201)[0] == sellerGoldBeforeExpire + 600L,
        "expiry refunds authoritative 600 escrowed gold, ignoring stale meta remaining_gold");
    check("EXPIRED".equals(queryString(db, "SELECT status FROM p12_cash_exchange_order WHERE order_id=?", order3)),
        "order3 status is EXPIRED");
    check("EXPIRED".equals(queryString(db, "SELECT status FROM p12_cash_exchange_meta WHERE order_id=?", order3)),
        "order3 meta status is EXPIRED");
    check(totalGold(db) == goldTotalBefore && totalDia(db) == diaTotalBefore,
        "strict total gold & dia conservation after cancel + partial expiry");
    check(queryLong(db, "SELECT COUNT(*) FROM economy_cash_escrow") == 0L, "all escrow rows settled");
    check(queryLong(db, "SELECT COUNT(*) FROM (SELECT tx_id,pair_no FROM economy_double_entry_journal"
        + " GROUP BY tx_id,pair_no HAVING count(*)<>2 OR sum(delta_amount)<>0)") == 0L,
        "double-entry journal strictly balanced");
  }

  private static void verifyFallbackUnregisterRejectsMissingOrder() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-g11-fallback-");
    Path dbPath = dir.resolve("fallback.db");
    Database db = new Database(dbPath.toString());
    try {
      Session seller = makeSession(301, 10L, "FallbackSeller");
      // Without game_character table, unregister enters fallback path
      Map<String, Object> miss = dispatch(db, seller, P12EconomyService.OP_CASH_EXCHANGE_UNREGISTER,
          new PacketWriter().u64(9999L).toByteArray());
      check(((Number) miss.get("Result")).intValue() == 1,
          "fallback unregister for missing order explicitly sets Result=1");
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

  private static long accountGoldNet(Database db, String account) throws Exception {
    return queryLong(db,
        "SELECT COALESCE(SUM(CASE WHEN sink_account=? AND side=1 THEN delta_amount"
            + " WHEN source_account=? AND side=-1 THEN delta_amount ELSE 0 END), 0)"
            + " FROM economy_double_entry_journal WHERE asset_type='GOLD' AND item_uid=0",
        account, account);
  }

  private static void verifyExpiryMailEscrowSettlement() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-g11-mail-escrow-");
    Path dbPath = dir.resolve("mail-escrow.db");
    Database db = new Database(dbPath.toString());
    try {
      seedStockSchema(db);
      exec(db, "CREATE TABLE track2_mail (id INTEGER PRIMARY KEY AUTOINCREMENT,"
          + " owner INTEGER NOT NULL REFERENCES game_character(id) ON DELETE CASCADE,"
          + " milestone INTEGER NOT NULL, title TEXT NOT NULL, message TEXT NOT NULL,"
          + " sent_at INTEGER NOT NULL, gold INTEGER NOT NULL CHECK(gold>=0),"
          + " item TEXT NOT NULL, quantity INTEGER NOT NULL CHECK(quantity>=0),"
          + " is_read INTEGER NOT NULL DEFAULT 0, claimed INTEGER NOT NULL DEFAULT 0,"
          + " deleted INTEGER NOT NULL DEFAULT 0, UNIQUE(owner,milestone))");
      exec(db, "CREATE TABLE p4_mail_delivery (owner INTEGER NOT NULL, source_key TEXT NOT NULL,"
          + " mail_id INTEGER NOT NULL UNIQUE, PRIMARY KEY(owner,source_key))");
      exec(db, "UPDATE game_character SET gold=20000 WHERE id=201");
      P12WaveStateDao dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
      MailService mail = new MailService(db);
      Session seller = makeSession(201, 1L, "Seller");
      long futureMs = System.currentTimeMillis() + 100_000_000L;

      // Case A: expired order overflows to mail -> seller makes room and claims -> escrow & seller ledger balanced
      Map<String, Object> regA = dispatch(db, seller, P12EconomyService.OP_CASH_EXCHANGE_REGISTER,
          new PacketWriter().u32(5000).u32(500).u32(1).toByteArray());
      long orderA = ((Number) regA.get("CashExchangeSerial")).longValue();
      check(orderA > 0L && wallet(db, 201)[0] == 15000L, "case A: seller escrowed 5000 gold");
      exec(db, "UPDATE game_character SET gold=" + (Integer.MAX_VALUE - 1000) + " WHERE id=201");
      check(P12EconomyService.expireCashExchangeOrders(dao, futureMs) == 1,
          "case A: expired order routed to mail on wallet overflow");
      long mailA = queryLong(db,
          "SELECT mail_id FROM p4_mail_delivery WHERE owner=201 AND source_key=?",
          "cash_exchange:expire:" + orderA);
      check(mailA > 0L, "case A: expiry mail delivered");
      check(accountGoldNet(db, "escrow:mail:201:" + mailA) == 5000L,
          "case A: mail escrow holds +5000 before claim");
      exec(db, "UPDATE game_character SET gold=15000 WHERE id=201");
      mail.claimDetailed(201L, mailA);
      long walletNetA = wallet(db, 201)[0] - 20000L;
      long ledgerNetA = accountGoldNet(db, "character:201");
      check(walletNetA == 0L && ledgerNetA == walletNetA,
          "case A: seller wallet net change equals character:201 ledger net change (0)");
      check(accountGoldNet(db, "escrow:mail:201:" + mailA) == 0L,
          "case A: escrow:mail:<seller>:<mailId> net zeroed after claim");
      check(queryLong(db, "SELECT COUNT(*) FROM economy_ledger_tx WHERE request_key=?",
          "ordinary-mail:claim:201:" + mailA) == 1L,
          "case A: ordinary-mail:claim ledger tx recorded");

      // Case B: expired order overflows to mail -> unclaimed liquidation forfeits real escrow to orphan_escrow
      Map<String, Object> regB = dispatch(db, seller, P12EconomyService.OP_CASH_EXCHANGE_REGISTER,
          new PacketWriter().u32(5000).u32(500).u32(1).toByteArray());
      long orderB = ((Number) regB.get("CashExchangeSerial")).longValue();
      check(orderB > 0L, "case B: seller escrowed 5000 gold");
      exec(db, "UPDATE game_character SET gold=" + (Integer.MAX_VALUE - 1000) + " WHERE id=201");
      check(P12EconomyService.expireCashExchangeOrders(dao, futureMs) == 1,
          "case B: expired order routed to mail on wallet overflow");
      long mailB = queryLong(db,
          "SELECT mail_id FROM p4_mail_delivery WHERE owner=201 AND source_key=?",
          "cash_exchange:expire:" + orderB);
      check(mailB > 0L && accountGoldNet(db, "escrow:mail:201:" + mailB) == 5000L,
          "case B: mail escrow holds +5000 before liquidation");
      long orphanBefore = accountGoldNet(db, "system:orphan_escrow");
      int liquidated = TradeModels.runImmediate(
          db, conn -> MailService.returnUnclaimedPlayerMailForCharacter(conn, 201L));
      check(liquidated == 1, "case B: liquidated 1 unclaimed exchange expiry mail");
      check(accountGoldNet(db, "escrow:mail:201:" + mailB) == 0L,
          "case B: escrow:mail:<seller>:<mailId> net zeroed after liquidation");
      check(accountGoldNet(db, "system:orphan_escrow") - orphanBefore == 5000L,
          "case B: system:orphan_escrow increased by +5000");
      check(queryLong(db,
          "SELECT COUNT(*) FROM economy_double_entry_journal WHERE source_account=?",
          "escrow:mail:orphan:201:" + mailB) == 0L,
          "case B: did not use mismatched escrow:mail:orphan account");

      // Case C: unbooked normal system gold mail claims without error and without escrow journal
      exec(db, "UPDATE game_character SET gold=10000 WHERE id=201");
      long journalBeforeC = queryLong(db, "SELECT COUNT(*) FROM economy_double_entry_journal");
      long sysMailId = mail.deliver(201L, "sys:reward:plain-1", "SystemReward", "Plain gold", 777, "", 0);
      mail.claimDetailed(201L, sysMailId);
      check(wallet(db, 201)[0] == 10777L, "case C: unbooked system mail credited wallet");
      check(queryLong(db, "SELECT COUNT(*) FROM economy_double_entry_journal") == journalBeforeC,
          "case C: unbooked system mail wrote no spurious escrow settlement");

      // Case D: already-settled or untrusted-opcode escrow proof is rejected
      try (Connection conn = db.open()) {
        MailService.Message alreadyClaimed = new MailService.Message(
            mailA, "t", "c", 0L, 5000, "", 0, true, true);
        boolean rejectedSettled = false;
        try {
          OrdinaryMailJournal.bookedEscrow(conn, 201L, alreadyClaimed);
        } catch (SQLException expected) {
          rejectedSettled = "Invalid booked ordinary mail settlement".equals(expected.getMessage());
        }
        check(rejectedSettled, "case D: already-settled system escrow rejected by bookedEscrow");
      }
      long badMailId = mail.deliver(201L, "sys:bad-escrow:1", "BadEscrow", "Untrusted opcode", 300, "", 0);
      TradeModels.runImmediate(db, conn -> {
        var ledger = new UnifiedGameLedgerRepository(conn, 0x1234, "bad:escrow:" + badMailId);
        ledger.transfer("exchange:99999", "escrow:mail:201:" + badMailId, "GOLD", 0, 300, 0, 300);
        return null;
      });
      long walletBeforeBad = wallet(db, 201)[0];
      boolean rejectedBad = false;
      try {
        mail.claimDetailed(201L, badMailId);
      } catch (SQLException expected) {
        rejectedBad = "Invalid booked ordinary mail settlement".equals(expected.getMessage());
      }
      check(rejectedBad, "case D: untrusted-opcode escrow proof blocks claim");
      check(wallet(db, 201)[0] == walletBeforeBad, "case D: blocked claim rolled back wallet");
      check(queryLong(db, "SELECT COUNT(*) FROM (SELECT tx_id,pair_no FROM economy_double_entry_journal"
          + " GROUP BY tx_id,pair_no HAVING count(*)<>2 OR sum(delta_amount)<>0)") == 0L,
          "all mail-escrow journal pairs strictly balanced");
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

  public static void main(String[] args) throws Exception {
    String prevStockSync = System.getProperty(P12StockSaveBridge.STOCK_SYNC_FLAG);
    System.setProperty(P12StockSaveBridge.STOCK_SYNC_FLAG, "true");
    Path dir = Files.createTempDirectory("jfzr-loop-g11-ce-");
    Path dbPath = dir.resolve("g11-ce.db");
    Database db = new Database(dbPath.toString());
    try {
      seedStockSchema(db);
      P12WaveStateDao dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
      verifyMultiPartialFillsToCompletion(db, dao);
      verifyPartialThenCancelAndExpirySafety(db, dao);
      verifyFallbackUnregisterRejectsMissingOrder();
      verifyExpiryMailEscrowSettlement();
      System.out.printf("{\"loopG11CashExchangeClosureAssertions\":%d,\"status\":\"PASS\"}%n", assertions);
    } finally {
      if (prevStockSync == null) {
        System.clearProperty(P12StockSaveBridge.STOCK_SYNC_FLAG);
      } else {
        System.setProperty(P12StockSaveBridge.STOCK_SYNC_FLAG, prevStockSync);
      }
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
