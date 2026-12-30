// 【模块职责】验证金钻交易所多次部分撮合、部分成交后撤单与过期清理终态保护闭环。
// 【上游入口与下游输出】在隔离临时 SQLite 上分发 P12CashExchange 协议，核对角色钱包、托管、元数据与复式账本。
// 【线程模型与不变量】单测独占临时库，验证总金币与总点券零偏差守恒、复式借贷平衡、终态不被过期覆写。
// 【安全修改指南】以 java -ea org.jfzr.economy.zenith.LoopG11CashExchangeClosureRegression 运行，不改原版费率。

package org.jfzr.economy.zenith;

import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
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
    exec(db, "CREATE TABLE IF NOT EXISTS track2_mail("
        + "id INTEGER PRIMARY KEY AUTOINCREMENT, owner INTEGER NOT NULL, milestone INTEGER NOT NULL,"
        + " title TEXT NOT NULL, message TEXT NOT NULL, sent_at INTEGER NOT NULL,"
        + " gold INTEGER NOT NULL DEFAULT 0, item TEXT NOT NULL DEFAULT '',"
        + " quantity INTEGER NOT NULL DEFAULT 0, is_read INTEGER NOT NULL DEFAULT 0,"
        + " claimed INTEGER NOT NULL DEFAULT 0, deleted INTEGER NOT NULL DEFAULT 0)");
    exec(db, "CREATE TABLE IF NOT EXISTS p4_mail_delivery("
        + "owner INTEGER NOT NULL REFERENCES game_character(id) ON DELETE CASCADE,"
        + " source_key TEXT NOT NULL,"
        + " mail_id INTEGER NOT NULL UNIQUE REFERENCES track2_mail(id) ON DELETE CASCADE,"
        + " PRIMARY KEY(owner,source_key))");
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
      // Fallback BuyGold for non-existent order must also return Result=1 (not 0)
      Map<String, Object> missBuy = dispatch(db, seller, P12EconomyService.OP_CASH_EXCHANGE_BUY_GOLD,
          new PacketWriter().u64(9999L).u32(1000).u32(100).toByteArray());
      check(((Number) missBuy.get("Result")).intValue() == 1,
          "fallback BuyGold for missing order returns Result=1");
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

  private static void assertLedgerBalanced(Database db, String label) throws Exception {
    check(queryLong(db, "SELECT COUNT(*) FROM (SELECT tx_id,pair_no FROM economy_double_entry_journal"
        + " GROUP BY tx_id,pair_no HAVING count(*)<>2 OR sum(delta_amount)<>0)") == 0L, label);
  }

  private static void verifyUnregisterOverflowFallsBackToMail() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-g11-unreg-mail-");
    Path dbPath = dir.resolve("unreg-mail.db");
    Database db = new Database(dbPath.toString());
    try {
      seedStockSchema(db);
      Session seller = makeSession(201, 1L, "Seller");
      Map<String, Object> reg = dispatch(db, seller, P12EconomyService.OP_CASH_EXCHANGE_REGISTER,
          new PacketWriter().u32(1000).u32(100).u32(24).toByteArray());
      long orderId = ((Number) reg.get("CashExchangeSerial")).longValue();
      check(orderId > 0L, "overflow-unregister order created");

      long nearCapGold = (long) Integer.MAX_VALUE - 10L;
      exec(db, "UPDATE game_character SET gold=" + nearCapGold + " WHERE id=201");

      Map<String, Object> cancel = dispatch(db, seller, P12EconomyService.OP_CASH_EXCHANGE_UNREGISTER,
          new PacketWriter().u64(orderId).toByteArray());
      check(((Number) cancel.get("Result")).intValue() == 0,
          "0x057A full-wallet unregister returns Result=0 via mail fallback");
      check(wallet(db, 201)[0] == nearCapGold, "seller wallet unchanged on full-wallet unregister");
      check(queryLong(db, "SELECT COUNT(*) FROM economy_cash_escrow WHERE order_id=?", orderId) == 0L,
          "escrow cleared after full-wallet unregister");
      long mailId = queryLong(db,
          "SELECT id FROM track2_mail WHERE owner=201 AND gold=1000 ORDER BY id DESC LIMIT 1");
      check(mailId > 0L, "track2_mail created 1000-gold refund mail on unregister overflow");
      String mailAcct = "escrow:mail:201:" + mailId;
      check(queryLong(db,
          "SELECT COUNT(*) FROM economy_double_entry_journal"
              + " WHERE source_account=? AND sink_account=? AND asset_type='GOLD' AND delta_amount=1000",
          "exchange:" + orderId, mailAcct) == 1L,
          "ledger recorded exchange:<orderId> -> escrow:mail:<sellerId>:<mailId> GOLD transfer");
      assertLedgerBalanced(db, "double-entry journal balanced after full-wallet unregister");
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

  private static void verifySoftDeletedSellerForfeitAndBuyRejection() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-g11-softdel-");
    Path dbPath = dir.resolve("softdel.db");
    Database db = new Database(dbPath.toString());
    try {
      seedStockSchema(db);
      P12WaveStateDao dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
      Session seller = makeSession(201, 1L, "Seller");
      Session buyer = makeSession(202, 2L, "BuyerA");

      Map<String, Object> reg = dispatch(db, seller, P12EconomyService.OP_CASH_EXCHANGE_REGISTER,
          new PacketWriter().u32(1000).u32(100).u32(1).toByteArray());
      long orderId = ((Number) reg.get("CashExchangeSerial")).longValue();
      check(orderId > 0L, "order created before seller soft-delete");

      long sellerGoldBefore = wallet(db, 201)[0];
      long[] buyerBefore = wallet(db, 202);
      exec(db, "UPDATE game_character SET delete_at='2026-01-01T00:00:00Z' WHERE id=201");

      // (b) Buyer attempting full or partial 0xCB21 against soft-deleted seller must be rejected
      Map<String, Object> partialBuy = dispatch(db, buyer, P12EconomyService.OP_CASH_EXCHANGE_BUY_GOLD,
          new PacketWriter().u64(orderId).u32(500).u32(50).toByteArray());
      check(((Number) partialBuy.get("Result")).intValue() == 1,
          "partial 0xCB21 against soft-deleted seller returns Result=1");
      Map<String, Object> fullBuy = dispatch(db, buyer, P12EconomyService.OP_CASH_EXCHANGE_BUY_GOLD,
          new PacketWriter().u64(orderId).u32(1000).u32(100).toByteArray());
      check(((Number) fullBuy.get("Result")).intValue() == 1,
          "full 0xCB21 against soft-deleted seller returns Result=1");
      long[] buyerAfter = wallet(db, 202);
      check(buyerAfter[0] == buyerBefore[0] && buyerAfter[1] == buyerBefore[1],
          "buyer wallet unchanged after soft-deleted seller buy rejection");

      // (a) Expiry sweep triggers CashEscrow.forfeitOrphan with no mail and no wallet credit
      long futureMs = System.currentTimeMillis() + 100_000_000L;
      int swept = P12EconomyService.expireCashExchangeOrders(dao, futureMs);
      check(swept == 1, "expired soft-deleted seller order swept");
      check(wallet(db, 201)[0] == sellerGoldBefore, "soft-deleted seller gold unchanged after expiry");
      check(queryLong(db, "SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name='track2_mail'") == 0L
          || queryLong(db, "SELECT COUNT(*) FROM track2_mail WHERE owner=201") == 0L,
          "no mail delivered to soft-deleted seller on expiry");
      check(queryLong(db, "SELECT COUNT(*) FROM economy_cash_escrow WHERE order_id=?", orderId) == 0L,
          "escrow cleared after orphan forfeiture");
      check(queryLong(db,
          "SELECT balance FROM economy_system_account WHERE account='system:orphan_escrow' AND asset='GOLD'")
          == 1000L, "system:orphan_escrow credited 1000 GOLD for soft-deleted seller");
      assertLedgerBalanced(db, "double-entry journal balanced after soft-deleted seller orphan forfeiture");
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

  private static void verifyExpiredFullBuyDirectTxRejection() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-g11-exp-buy-");
    Path dbPath = dir.resolve("exp-buy.db");
    Database db = new Database(dbPath.toString());
    try {
      seedStockSchema(db);
      P12WaveStateDao dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
      Session seller = makeSession(201, 1L, "Seller");
      Session buyer = makeSession(202, 2L, "BuyerA");

      Map<String, Object> reg = dispatch(db, seller, P12EconomyService.OP_CASH_EXCHANGE_REGISTER,
          new PacketWriter().u32(1000).u32(100).u32(1).toByteArray());
      long orderId = ((Number) reg.get("CashExchangeSerial")).longValue();
      long pastExpiry = System.currentTimeMillis() - 60_000L;
      exec(db, "UPDATE p12_cash_exchange_meta SET expires_at=" + pastExpiry + " WHERE order_id=" + orderId);

      long[] buyerBefore = wallet(db, 202);
      // Directly invoke P12CashExchange.buyFullOrderAtomic to test TOCTOU window without prior sweep
      Class<?> ceClass = Class.forName("org.jfzr.feature.P12CashExchange");
      Method buyFull = ceClass.getDeclaredMethod(
          "buyFullOrderAtomic",
          P12WaveStateDao.class, int.class, long.class, String.class, long.class, long.class, long.class);
      buyFull.setAccessible(true);
      Object outcome = buyFull.invoke(
          null, dao, 202, orderId, "buy_gold:" + orderId, 1000L, 100L, System.currentTimeMillis());
      check(outcome == P12StockSaveBridge.Outcome.REJECTED,
          "direct buyFullOrderAtomic rejects expired order in-tx");
      check(queryLong(db, "SELECT COUNT(*) FROM economy_cash_escrow WHERE order_id=?", orderId) == 1L,
          "escrow preserved after expired full-buy tx rollback");

      // Dispatching 0xCB21 on expired order also returns Result=1
      Map<String, Object> res = dispatch(db, buyer, P12EconomyService.OP_CASH_EXCHANGE_BUY_GOLD,
          new PacketWriter().u64(orderId).u32(1000).u32(100).toByteArray());
      check(((Number) res.get("Result")).intValue() == 1, "0xCB21 on expired order returns Result=1");
      long[] buyerAfter = wallet(db, 202);
      check(buyerAfter[0] == buyerBefore[0] && buyerAfter[1] == buyerBefore[1],
          "buyer wallet unchanged after expired order buy rejection");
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

  private static void verifySellerDiaOverflowBuyFallsBackToMail() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-g11-dia-mail-");
    Path dbPath = dir.resolve("dia-mail.db");
    Database db = new Database(dbPath.toString());
    try {
      seedStockSchema(db);
      Session seller = makeSession(201, 1L, "Seller");
      Session buyerA = makeSession(202, 2L, "BuyerA");
      Session buyerB = makeSession(203, 3L, "BuyerB");

      // Full buy when seller dia is Integer.MAX_VALUE - 10
      Map<String, Object> reg1 = dispatch(db, seller, P12EconomyService.OP_CASH_EXCHANGE_REGISTER,
          new PacketWriter().u32(1000).u32(100).u32(24).toByteArray());
      long order1 = ((Number) reg1.get("CashExchangeSerial")).longValue();
      long nearCapDia = (long) Integer.MAX_VALUE - 10L;
      exec(db, "UPDATE game_character SET dia=" + nearCapDia + " WHERE id=201");

      long[] buyerABefore = wallet(db, 202);
      Map<String, Object> fullBuy = dispatch(db, buyerA, P12EconomyService.OP_CASH_EXCHANGE_BUY_GOLD,
          new PacketWriter().u64(order1).u32(1000).u32(100).toByteArray());
      check(((Number) fullBuy.get("Result")).intValue() == 0,
          "full 0xCB21 succeeds via mail fallback when seller dia near cap");
      long[] buyerAAfter = wallet(db, 202);
      check(buyerAAfter[0] == buyerABefore[0] + 1000L && buyerAAfter[1] == buyerABefore[1] - 100L,
          "buyerA received 1000 gold and paid 100 dia");
      check(wallet(db, 201)[1] == nearCapDia, "seller dia wallet unchanged when overflowed to mail");
      long fullMailId = queryLong(db,
          "SELECT m.id FROM track2_mail m JOIN mail_currency_meta c ON c.mail_id=m.id"
              + " WHERE m.owner=201 AND m.gold=0 AND c.dia=100 AND c.mail_kind='CASH_EXCHANGE'"
              + " ORDER BY m.id DESC LIMIT 1");
      check(fullMailId > 0L, "mail_currency_meta recorded dia=100 CASH_EXCHANGE mail on full buy");
      check(queryLong(db,
          "SELECT COUNT(*) FROM economy_double_entry_journal"
              + " WHERE source_account='character:202' AND sink_account=? AND asset_type='DIA' AND delta_amount=100",
          "escrow:mail:201:" + fullMailId) == 1L,
          "full buy ledger recorded character:buyer -> escrow:mail:seller:mailId DIA transfer");

      // Partial buy when seller dia is Integer.MAX_VALUE - 10
      Map<String, Object> reg2 = dispatch(db, seller, P12EconomyService.OP_CASH_EXCHANGE_REGISTER,
          new PacketWriter().u32(1000).u32(100).u32(24).toByteArray());
      long order2 = ((Number) reg2.get("CashExchangeSerial")).longValue();
      long[] buyerBBefore = wallet(db, 203);
      Map<String, Object> partialBuy = dispatch(db, buyerB, P12EconomyService.OP_CASH_EXCHANGE_BUY_GOLD,
          new PacketWriter().u64(order2).u32(400).u32(40).toByteArray());
      check(((Number) partialBuy.get("Result")).intValue() == 0,
          "partial 0xCB21 succeeds via mail fallback when seller dia near cap");
      long[] buyerBAfter = wallet(db, 203);
      check(buyerBAfter[0] == buyerBBefore[0] + 400L && buyerBAfter[1] == buyerBBefore[1] - 40L,
          "buyerB received 400 gold and paid 40 dia");
      long partialMailId = queryLong(db,
          "SELECT m.id FROM track2_mail m JOIN mail_currency_meta c ON c.mail_id=m.id"
              + " WHERE m.owner=201 AND m.gold=0 AND c.dia=40 AND c.mail_kind='CASH_EXCHANGE'"
              + " ORDER BY m.id DESC LIMIT 1");
      check(partialMailId > 0L, "mail_currency_meta recorded dia=40 CASH_EXCHANGE mail on partial buy");
      check(queryLong(db,
          "SELECT COUNT(*) FROM economy_double_entry_journal"
              + " WHERE source_account='character:203' AND sink_account=? AND asset_type='DIA' AND delta_amount=40",
          "escrow:mail:201:" + partialMailId) == 1L,
          "partial buy ledger recorded character:buyer -> escrow:mail:seller:mailId DIA transfer");
      assertLedgerBalanced(db, "double-entry journal balanced after seller dia mail fallback");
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
      verifyUnregisterOverflowFallsBackToMail();
      verifySoftDeletedSellerForfeitAndBuyRejection();
      verifyExpiredFullBuyDirectTxRejection();
      verifySellerDiaOverflowBuyFallsBackToMail();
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
