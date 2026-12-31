// 【模块职责】验证点券过期批处理的单条 RuntimeException 隔离、冷却限流、终态过滤与周期驱动闭环。
// 【上游入口与下游输出】在隔离临时 SQLite 上驱动 P12EconomyService、P12WaveRouter 与 Phase9Auction，核对钱包、邮件、孤儿托管与复式账本。
// 【线程模型与不变量】单测独占临时库，验证坏单不中断整批且不被误标终态、满钱包邮件与已删卖家没收双防线完整保留。
// 【安全修改指南】以 java -ea org.jfzr.economy.zenith.CashExchangeExpiryIsolationRegression 运行，不修改 Trade/MailService/CashShop。

package org.jfzr.economy.zenith;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.economy.MailService;
import org.jfzr.feature.P12EconomyService;
import org.jfzr.feature.P12StockSaveBridge;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.feature.Phase9Auction;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.session.Session;

public final class CashExchangeExpiryIsolationRegression {
  private static final long NEAR_CAP_GOLD = 2_147_483_147L;
  private static int assertions;

  private CashExchangeExpiryIsolationRegression() {}

  private static void check(boolean cond, String label) {
    assertions++;
    if (!cond) {
      throw new AssertionError("CashExchangeExpiryIsolationRegression failed: " + label);
    }
  }

  private static Session makeSession(int charId, long accountId, String name) {
    Session s = new Session("ce-iso-" + charId, null, null);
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

  private static Map<String, Object> dispatch(Database db, Session actor, int opcode, byte[] body) {
    List<Packet> sink = new ArrayList<>();
    P12WaveRouter.dispatch(db, actor, new Packet(opcode, body), sink::add);
    if (sink.isEmpty()) {
      return Map.of();
    }
    if (opcode == P12EconomyService.OP_CASH_EXCHANGE_GOLD_LIST) {
      return decodeGoldListReply(sink.get(0).body());
    }
    return P12BinaryWireCodec.decodeReply(P12BinaryWireCodec.route(opcode), sink.get(0).body());
  }

  private static Map<String, Object> decodeGoldListReply(byte[] body) {
    PacketReader reader = new PacketReader(body);
    Map<String, Object> out = new LinkedHashMap<>();
    out.put("Result", (int) reader.u32());
    out.put("TotalPage", (int) reader.u32());
    out.put("MaxRate", Float.intBitsToFloat((int) reader.u32()));
    out.put("MinRate", Float.intBitsToFloat((int) reader.u32()));
    out.put("TotalGoldCount", (int) reader.u32());
    check(reader.u16() == 20800 && reader.u16() == P12BinaryWireCodec.ARRAY_TYPE_TAG, "GoldList header");
    int count = (int) reader.u32();
    for (int i = 0; i < count; i++) {
      check(reader.u16() == P12BinaryWireCodec.itemTag16(i) && reader.u16() == 36591, "GoldList elem#" + i);
      reader.u64();
      int codeUnits = reader.u16();
      reader.bytes(codeUnits * 2);
      reader.u32();
      reader.u32();
      check(reader.u16() == 52239 && reader.u16() == 24877, "GoldInfo Date header");
      reader.u32();
      reader.u32();
      reader.u32();
    }
    check(reader.remaining() == 0, "GoldList reply fully consumed");
    out.put("GoldListCount", count);
    return out;
  }

  private static void seedSchema(Database db) throws Exception {
    exec(db, "CREATE TABLE account(id INTEGER PRIMARY KEY, login TEXT UNIQUE,"
        + " cash_point INTEGER NOT NULL DEFAULT 0, banned INTEGER NOT NULL DEFAULT 0)");
    exec(db, "CREATE TABLE game_character(id INTEGER PRIMARY KEY, account_id INTEGER,"
        + " name TEXT, gold INTEGER NOT NULL DEFAULT 0, dia INTEGER NOT NULL DEFAULT 0,"
        + " delete_at TEXT, updated_at TEXT)");
    exec(db, "CREATE TABLE track2_mail("
        + " id INTEGER PRIMARY KEY AUTOINCREMENT,"
        + " owner INTEGER NOT NULL REFERENCES game_character(id) ON DELETE CASCADE,"
        + " milestone INTEGER NOT NULL, title TEXT NOT NULL, message TEXT NOT NULL,"
        + " sent_at INTEGER NOT NULL, gold INTEGER NOT NULL CHECK(gold>=0),"
        + " item TEXT NOT NULL, quantity INTEGER NOT NULL CHECK(quantity>=0),"
        + " is_read INTEGER NOT NULL DEFAULT 0, claimed INTEGER NOT NULL DEFAULT 0,"
        + " deleted INTEGER NOT NULL DEFAULT 0, UNIQUE(owner,milestone))");
    exec(db, "CREATE TABLE p4_mail_delivery("
        + " owner INTEGER NOT NULL, source_key TEXT NOT NULL,"
        + " mail_id INTEGER NOT NULL UNIQUE, PRIMARY KEY(owner,source_key))");
    exec(db, "INSERT INTO account VALUES"
        + "(1,'BadSeller',0,0),(2,'NormalSeller',0,0),(3,'FullWalletSeller',0,0),"
        + "(4,'OrphanSeller',0,0),(5,'Buyer',0,0)");
    exec(db, "INSERT INTO game_character VALUES"
        + "(201,1,'BadSeller',50000,500,NULL,'now'),"
        + "(202,2,'NormalSeller',50000,500,NULL,'now'),"
        + "(203,3,'FullWalletSeller'," + NEAR_CAP_GOLD + ",500,NULL,'now'),"
        + "(204,4,'OrphanSeller',50000,500,NULL,'now'),"
        + "(205,5,'Buyer',50000,5000,NULL,'now')");
  }

  private static void verifyMixedBatchIsolationAndDefenses(Database db, P12WaveStateDao dao)
      throws Exception {
    long baseMs = System.currentTimeMillis();
    long expiredAt = baseMs - 60_000L;

    var badOrder = P12StockSaveBridge.registerQuotedGoldAtomic(dao, 201, 500L, 50L, expiredAt);
    var normalOrder = P12StockSaveBridge.registerQuotedGoldAtomic(dao, 202, 700L, 70L, expiredAt + 1L);
    var fullOrder = P12StockSaveBridge.registerQuotedGoldAtomic(dao, 203, 1000L, 100L, expiredAt + 2L);
    var orphanOrder = P12StockSaveBridge.registerQuotedGoldAtomic(dao, 204, 1200L, 120L, expiredAt + 3L);
    check(badOrder.applied() && normalOrder.applied() && fullOrder.applied() && orphanOrder.applied(),
        "all 4 orders registered");

    long badId = badOrder.primaryId();
    long normalId = normalOrder.primaryId();
    long fullId = fullOrder.primaryId();
    long orphanId = orphanOrder.primaryId();

    // Refill full-wallet seller to near cap so 1000 gold refund must take MailService fallback.
    exec(db, "UPDATE game_character SET gold=" + NEAR_CAP_GOLD + " WHERE id=203");
    // Delete orphan seller so expiry must take CashEscrow.forfeitOrphan path.
    exec(db, "DELETE FROM game_character WHERE id=204");
    // Poison badOrder with a trigger that causes runAtomic to throw IllegalStateException.
    exec(db, "CREATE TRIGGER poison_bad_cash_order BEFORE UPDATE ON p12_cash_exchange_order"
        + " WHEN NEW.order_id = " + badId + " AND NEW.status = 'EXPIRED'"
        + " BEGIN SELECT RAISE(ABORT, 'simulated poisoned cash exchange order'); END");

    long orphanBefore = queryLong(db,
        "SELECT COALESCE(SUM(balance), 0) FROM economy_system_account"
            + " WHERE account='system:orphan_escrow' AND asset='GOLD'");

    int expired = P12EconomyService.expireCashExchangeOrders(dao, baseMs);
    check(expired == 3, "bad order isolated; all 3 healthy orders expired in same batch");

    // 1. Bad order remained LISTED with escrow untouched (not silently marked terminal).
    check("LISTED".equals(queryString(db, "SELECT status FROM p12_cash_exchange_order WHERE order_id=?", badId)),
        "bad order remains LISTED");
    check("LISTED".equals(queryString(db, "SELECT status FROM p12_cash_exchange_meta WHERE order_id=?", badId)),
        "bad order meta remains LISTED");
    check(queryLong(db, "SELECT gold FROM economy_cash_escrow WHERE order_id=?", badId) == 500L,
        "bad order escrow intact");

    // 2. Normal expired order refunded directly to wallet.
    check("EXPIRED".equals(queryString(db, "SELECT status FROM p12_cash_exchange_order WHERE order_id=?", normalId)),
        "normal order marked EXPIRED");
    check("EXPIRED".equals(queryString(db, "SELECT status FROM p12_cash_exchange_meta WHERE order_id=?", normalId)),
        "normal meta marked EXPIRED");
    check(queryLong(db, "SELECT gold FROM game_character WHERE id=202") == 50_000L,
        "normal seller wallet refunded 700 gold");

    // 3. Full-wallet seller expired order fell back to MailService.
    check("EXPIRED".equals(queryString(db, "SELECT status FROM p12_cash_exchange_order WHERE order_id=?", fullId)),
        "full-wallet order marked EXPIRED");
    check(queryLong(db, "SELECT gold FROM game_character WHERE id=203") == NEAR_CAP_GOLD,
        "full-wallet seller gold stayed capped");
    check(queryLong(db, "SELECT COUNT(*) FROM track2_mail WHERE owner=203 AND gold=1000 AND claimed=0") == 1L,
        "full-wallet seller received unclaimed 1000 gold mail");

    // 4. Deleted seller expired order forfeited via CashEscrow.forfeitOrphan.
    check("EXPIRED".equals(queryString(db, "SELECT status FROM p12_cash_exchange_order WHERE order_id=?", orphanId)),
        "orphan order marked EXPIRED");
    check(queryLong(db, "SELECT COUNT(*) FROM economy_cash_escrow WHERE order_id=?", orphanId) == 0L,
        "orphan escrow removed");
    long orphanAfter = queryLong(db,
        "SELECT COALESCE(SUM(balance), 0) FROM economy_system_account"
            + " WHERE account='system:orphan_escrow' AND asset='GOLD'");
    check(orphanAfter - orphanBefore == 1200L, "orphan escrow credited 1200 gold to system:orphan_escrow");

    // 5. Player read-only list & buy-info queries succeed without uncaught RuntimeException.
    Session viewer = makeSession(205, 5L, "Buyer");
    Map<String, Object> listReply =
        dispatch(db, viewer, P12EconomyService.OP_CASH_EXCHANGE_GOLD_LIST, new byte[0]);
    check(listReply.containsKey("TotalGoldCount"), "read-only gold list succeeds despite bad order");
    Map<String, Object> buyInfoReply =
        dispatch(db, viewer, P12EconomyService.OP_CASH_EXCHANGE_BUY_INFO, new byte[0]);
    check(buyInfoReply.containsKey("SalePrice"), "read-only buy info succeeds despite bad order");

    // 6. Cooldown prevents immediate retry storm, then recovers once cooldown elapses.
    exec(db, "DROP TRIGGER poison_bad_cash_order");
    check(P12EconomyService.expireCashExchangeOrders(dao, baseMs + 100L) == 0,
        "bad order skipped while inside failure cooldown window");
    check(P12EconomyService.expireCashExchangeOrders(dao, baseMs + 2_000L) == 1,
        "bad order expires cleanly after root cause fixed and cooldown elapsed");
    check(queryLong(db, "SELECT gold FROM game_character WHERE id=201") == 50_000L,
        "bad order seller refunded 500 gold after recovery");
    check(queryLong(db, "SELECT COUNT(*) FROM economy_cash_escrow") == 0L,
        "all escrow rows cleared");
    check(queryLong(db, "SELECT COUNT(*) FROM (SELECT tx_id,pair_no FROM economy_double_entry_journal"
        + " GROUP BY tx_id,pair_no HAVING count(*)<>2 OR sum(delta_amount)<>0)") == 0L,
        "double-entry journal strictly balanced");
  }

  private static void verifyTerminalBridgeOrdersExcludedWithoutWriteTx(
      Database db, P12WaveStateDao dao) throws Exception {
    long expiresAt = System.currentTimeMillis() + 60_000L;
    var toCancel = P12StockSaveBridge.registerQuotedGoldAtomic(dao, 202, 300L, 30L, expiresAt);
    var toBuy = P12StockSaveBridge.registerQuotedGoldAtomic(dao, 202, 400L, 40L, expiresAt + 1L);
    check(toCancel.applied() && toBuy.applied(), "bridge orders registered");
    long cancelId = toCancel.primaryId();
    long buyId = toBuy.primaryId();

    check(P12StockSaveBridge.unregisterCashExchangeGoldAtomic(dao, 202, cancelId).applied(),
        "bridge unregister settled order");
    check(P12StockSaveBridge.buyCashExchangeGoldAtomic(
        dao, 205, buyId, "bridge-buy:" + buyId, 40L).applied(),
        "bridge buy settled order");
    // Confirm stale LISTED meta rows exist from legacy bridge path.
    check("LISTED".equals(queryString(db, "SELECT status FROM p12_cash_exchange_meta WHERE order_id=?", cancelId)),
        "legacy bridge cancel left meta LISTED");
    check("LISTED".equals(queryString(db, "SELECT status FROM p12_cash_exchange_meta WHERE order_id=?", buyId)),
        "legacy bridge buy left meta LISTED");

    // Any write attempt against p12_cash_exchange_order during sweep must fail if candidates were not filtered.
    exec(db, "CREATE TRIGGER forbid_terminal_order_write BEFORE UPDATE ON p12_cash_exchange_order"
        + " BEGIN SELECT RAISE(ABORT, 'unexpected write tx on terminal order'); END");
    try {
      int swept = P12EconomyService.expireCashExchangeOrders(dao, expiresAt + 60_000L);
      check(swept == 0, "terminal bridge orders excluded by candidate query without write tx");
    } finally {
      exec(db, "DROP TRIGGER IF EXISTS forbid_terminal_order_write");
    }
  }

  private static void verifyPeriodicAuctionTickDriver(Database db, P12WaveStateDao dao)
      throws Exception {
    long baseSec = (System.currentTimeMillis() / 1_000L) + 10_000L;
    var first = P12StockSaveBridge.registerQuotedGoldAtomic(dao, 202, 250L, 25L, baseSec * 1_000L);
    check(first.applied(), "periodic test order 1 registered");
    long firstId = first.primaryId();
    long goldBeforeFirst = queryLong(db, "SELECT gold FROM game_character WHERE id=202");

    Phase9Auction.settleExpiredListings(db, baseSec + 10L);
    check("EXPIRED".equals(queryString(db, "SELECT status FROM p12_cash_exchange_order WHERE order_id=?", firstId)),
        "Phase9Auction periodic tick expired stale cash exchange order");
    check(queryLong(db, "SELECT gold FROM game_character WHERE id=202") == goldBeforeFirst + 250L,
        "periodic tick refunded 250 gold to seller");

    // Second order within 5s rate-limit window should wait until interval elapses.
    var second = P12StockSaveBridge.registerQuotedGoldAtomic(dao, 202, 350L, 35L, baseSec * 1_000L);
    check(second.applied(), "periodic test order 2 registered");
    long secondId = second.primaryId();
    Phase9Auction.settleExpiredListings(db, baseSec + 11L);
    check("LISTED".equals(queryString(db, "SELECT status FROM p12_cash_exchange_order WHERE order_id=?", secondId)),
        "periodic sweep rate-limited within 5s interval");

    Phase9Auction.settleExpiredListings(db, baseSec + 20L);
    check("EXPIRED".equals(queryString(db, "SELECT status FROM p12_cash_exchange_order WHERE order_id=?", secondId)),
        "periodic sweep runs again after 5s interval elapses");
  }

  private static long totalServerGold(Database db) throws Exception {
    long walletGold = queryLong(db, "SELECT COALESCE(SUM(gold), 0) FROM game_character");
    long escrowGold = queryLong(db, "SELECT COALESCE(SUM(gold), 0) FROM economy_cash_escrow");
    long mailGold = queryLong(db,
        "SELECT COALESCE(SUM(gold), 0) FROM track2_mail WHERE claimed=0 AND deleted=0");
    long orphanGold = queryLong(db,
        "SELECT COALESCE(SUM(balance), 0) FROM economy_system_account"
            + " WHERE account='system:orphan_escrow' AND asset='GOLD'");
    return walletGold + escrowGold + mailGold + orphanGold;
  }

  private static void verifySoftDeletedSellerActiveTradeRejected(
      Database db, long softOrderId) throws Exception {
    Session softSeller = makeSession(302, 12L, "SoftDelSellerB");
    Session buyer = makeSession(304, 14L, "ActiveBuyerD");
    long[] buyerBefore = new long[] {
        queryLong(db, "SELECT gold FROM game_character WHERE id=304"),
        queryLong(db, "SELECT dia FROM game_character WHERE id=304")
    };
    Map<String, Object> cancelReply = dispatch(db, softSeller,
        P12EconomyService.OP_CASH_EXCHANGE_UNREGISTER, new PacketWriter().u64(softOrderId).toByteArray());
    check(((Number) cancelReply.get("Result")).intValue() == 1,
        "soft-deleted seller active cancel rejected");
    Map<String, Object> partialBuyReply = dispatch(db, buyer, P12EconomyService.OP_CASH_EXCHANGE_BUY_GOLD,
        new PacketWriter().u64(softOrderId).u32(10_000).u32(1_000).toByteArray());
    check(((Number) partialBuyReply.get("Result")).intValue() == 1,
        "active buyer partial purchase of soft-deleted seller order rejected");
    Map<String, Object> buyReply = dispatch(db, buyer, P12EconomyService.OP_CASH_EXCHANGE_BUY_GOLD,
        new PacketWriter().u64(softOrderId).u32(25_000).u32(2_500).toByteArray());
    check(((Number) buyReply.get("Result")).intValue() == 1,
        "active buyer full purchase of soft-deleted seller order rejected");
    check(queryLong(db, "SELECT gold FROM game_character WHERE id=304") == buyerBefore[0]
        && queryLong(db, "SELECT dia FROM game_character WHERE id=304") == buyerBefore[1],
        "buyer wallet unchanged after soft-deleted buy rejection");
    check(queryLong(db, "SELECT gold FROM economy_cash_escrow WHERE order_id=?", softOrderId) == 25_000L,
        "soft-deleted seller escrow intact after rejected cancel and buy");
  }

  private static void verifySoftDeletedSellerMailRefundAndConservation() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-ce-softdel-conserv-");
    Path dbPath = dir.resolve("ce-softdel-conserv.db");
    Database db = new Database(dbPath.toString());
    try {
      seedSchema(db);
      exec(db, "INSERT INTO account VALUES(11,'ActiveSellerA',0,0),(12,'SoftDelSellerB',0,0),"
          + "(13,'HardDelSellerC',0,0),(14,'ActiveBuyerD',0,0)");
      exec(db, "INSERT INTO game_character VALUES"
          + "(301,11,'ActiveSellerA',100000,500,NULL,'now'),"
          + "(302,12,'SoftDelSellerB',100000,500,NULL,'now'),"
          + "(303,13,'HardDelSellerC',100000,500,NULL,'now'),"
          + "(304,14,'ActiveBuyerD',50000,50000,NULL,'now')");
      P12WaveStateDao dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
      long nowMs = System.currentTimeMillis();
      long expiresAt = nowMs + 60_000L;
      var orderA = P12StockSaveBridge.registerQuotedGoldAtomic(dao, 301, 25_000L, 2_500L, expiresAt);
      var orderB = P12StockSaveBridge.registerQuotedGoldAtomic(dao, 302, 25_000L, 2_500L, expiresAt + 1L);
      var orderC = P12StockSaveBridge.registerQuotedGoldAtomic(dao, 303, 25_000L, 2_500L, expiresAt + 2L);
      check(orderA.applied() && orderB.applied() && orderC.applied(), "3 conservation orders registered");

      exec(db, "UPDATE game_character SET delete_at='2026-12-31T00:00:00Z' WHERE id=302");
      exec(db, "DELETE FROM game_character WHERE id=303");
      verifySoftDeletedSellerActiveTradeRejected(db, orderB.primaryId());

      long orphanBefore = queryLong(db,
          "SELECT COALESCE(SUM(balance), 0) FROM economy_system_account"
              + " WHERE account='system:orphan_escrow' AND asset='GOLD'");
      long serverGoldBefore = totalServerGold(db);
      int swept = P12EconomyService.expireCashExchangeOrders(dao, expiresAt + 60_000L);
      check(swept == 3, "all 3 orders (active, soft-deleted, hard-deleted) expired");
      check(totalServerGold(db) == serverGoldBefore, "server gold strictly conserved after expiry");
      check(queryLong(db, "SELECT COUNT(*) FROM economy_cash_escrow") == 0L,
          "all 3 expired escrow rows cleared");

      // Active seller A: refunded directly to wallet.
      check("EXPIRED".equals(queryString(db,
          "SELECT status FROM p12_cash_exchange_order WHERE order_id=?", orderA.primaryId())),
          "active seller A order EXPIRED");
      check(queryLong(db, "SELECT gold FROM game_character WHERE id=301") == 100_000L,
          "active seller A wallet restored to 100000");

      // Soft-deleted seller B: wallet untouched, refunded via CASH_EXCHANGE mail, then restored & claimed.
      long softOrderId = orderB.primaryId();
      check("EXPIRED".equals(queryString(db,
          "SELECT status FROM p12_cash_exchange_order WHERE order_id=?", softOrderId)),
          "soft-deleted seller B order EXPIRED");
      check(queryLong(db, "SELECT gold FROM game_character WHERE id=302") == 75_000L,
          "soft-deleted seller B wallet not directly mutated");
      check(queryLong(db,
          "SELECT COUNT(*) FROM track2_mail WHERE owner=302 AND gold=25000 AND claimed=0 AND deleted=0") == 1L,
          "soft-deleted seller B received 1 unclaimed 25000-gold mail");
      long mailId = queryLong(db,
          "SELECT mail_id FROM p4_mail_delivery WHERE owner=302 AND source_key=?",
          "cash_exchange:expire:" + softOrderId);
      check(mailId > 0L, "p4_mail_delivery recorded cash_exchange:expire idempotency key for B");
      exec(db, "UPDATE game_character SET delete_at=NULL WHERE id=302");
      new MailService(db).claim(302L, mailId);
      check(queryLong(db, "SELECT gold FROM game_character WHERE id=302") == 100_000L,
          "restored seller B wallet exactly 100000 after claiming mail");
      check(totalServerGold(db) == serverGoldBefore, "server gold strictly conserved after B claims mail");

      // Hard-deleted seller C: forfeited to system:orphan_escrow with no mail.
      check("EXPIRED".equals(queryString(db,
          "SELECT status FROM p12_cash_exchange_order WHERE order_id=?", orderC.primaryId())),
          "hard-deleted seller C order EXPIRED");
      check(queryLong(db, "SELECT COUNT(*) FROM track2_mail WHERE owner=303") == 0L,
          "hard-deleted seller C received no mail");
      long orphanAfter = queryLong(db,
          "SELECT COALESCE(SUM(balance), 0) FROM economy_system_account"
              + " WHERE account='system:orphan_escrow' AND asset='GOLD'");
      check(orphanAfter - orphanBefore == 25_000L,
          "system:orphan_escrow increased by exactly 25000 for hard-deleted seller C only");
      check(queryLong(db, "SELECT COUNT(*) FROM (SELECT tx_id,pair_no FROM economy_double_entry_journal"
          + " GROUP BY tx_id,pair_no HAVING count(*)<>2 OR sum(delta_amount)<>0)") == 0L,
          "conservation test double-entry journal strictly balanced");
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
    Path dir = Files.createTempDirectory("jfzr-ce-expiry-iso-");
    Path dbPath = dir.resolve("ce-expiry-iso.db");
    Database db = new Database(dbPath.toString());
    try {
      seedSchema(db);
      P12WaveStateDao dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
      verifyMixedBatchIsolationAndDefenses(db, dao);
      verifyTerminalBridgeOrdersExcludedWithoutWriteTx(db, dao);
      verifyPeriodicAuctionTickDriver(db, dao);
      verifySoftDeletedSellerMailRefundAndConservation();
      System.out.printf("{\"cashExchangeExpiryIsolationAssertions\":%d,\"status\":\"PASS\"}%n", assertions);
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
