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
import org.jfzr.feature.P12EconomyService;
import org.jfzr.feature.P12StockSaveBridge;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.feature.Phase9Auction;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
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
    if (opcode == P12EconomyService.OP_CASH_EXCHANGE_MY_LIST) {
      return decodeMyGoldListReply(sink.get(0).body());
    }
    return P12BinaryWireCodec.decodeReply(P12BinaryWireCodec.route(opcode), sink.get(0).body());
  }

  private static int readGoldListArrayCount(PacketReader reader) {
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
    return count;
  }

  private static Map<String, Object> decodeGoldListReply(byte[] body) {
    PacketReader reader = new PacketReader(body);
    Map<String, Object> out = new LinkedHashMap<>();
    out.put("Result", (int) reader.u32());
    out.put("TotalPage", (int) reader.u32());
    out.put("MaxRate", Float.intBitsToFloat((int) reader.u32()));
    out.put("MinRate", Float.intBitsToFloat((int) reader.u32()));
    out.put("TotalGoldCount", (int) reader.u32());
    out.put("GoldListCount", readGoldListArrayCount(reader));
    return out;
  }

  private static Map<String, Object> decodeMyGoldListReply(byte[] body) {
    PacketReader reader = new PacketReader(body);
    Map<String, Object> out = new LinkedHashMap<>();
    out.put("Result", (int) reader.u32());
    out.put("MaxRate", Float.intBitsToFloat((int) reader.u32()));
    out.put("MinRate", Float.intBitsToFloat((int) reader.u32()));
    out.put("AvgRate", Float.intBitsToFloat((int) reader.u32()));
    out.put("GoldListCount", readGoldListArrayCount(reader));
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

    // 5. Player read-only list & buy-info queries succeed and never leak the expired bad order.
    Session viewer = makeSession(205, 5L, "Buyer");
    Session badSeller = makeSession(201, 1L, "BadSeller");
    Map<String, Object> listReply =
        dispatch(db, viewer, P12EconomyService.OP_CASH_EXCHANGE_GOLD_LIST, new byte[0]);
    check(((Number) listReply.get("TotalGoldCount")).intValue() == 0
        && ((Number) listReply.get("GoldListCount")).intValue() == 0,
        "0xE583 excludes poisoned expired order in failure cooldown");
    Map<String, Object> myListReply =
        dispatch(db, badSeller, P12EconomyService.OP_CASH_EXCHANGE_MY_LIST, new byte[0]);
    check(((Number) myListReply.get("GoldListCount")).intValue() == 0
        && ((Number) myListReply.get("MaxRate")).floatValue() == 0.0F,
        "0xB13B excludes poisoned expired order in failure cooldown");
    Map<String, Object> buyInfoReply =
        dispatch(db, viewer, P12EconomyService.OP_CASH_EXCHANGE_BUY_INFO, new byte[0]);
    check(((Number) buyInfoReply.get("SalePrice")).longValue() == 0L
        && ((Number) buyInfoReply.get("Gold")).longValue() == 0L
        && ((Number) buyInfoReply.get("Rate")).floatValue() == 0.0F,
        "0xC843 excludes poisoned expired order in failure cooldown");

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

  private static void verifyOver64ExpiredOrdersNeverLeak(Database db, P12WaveStateDao dao)
      throws Exception {
    exec(db, "UPDATE game_character SET gold = 500000 WHERE id = 202");
    long expiredAt = System.currentTimeMillis() - 60_000L;
    for (int i = 0; i < 66; i++) {
      var reg = P12StockSaveBridge.registerQuotedGoldAtomic(dao, 202, 100L, 10L, expiredAt + i);
      check(reg.applied(), "expired order #" + i + " registered");
    }
    Session seller = makeSession(202, 2L, "NormalSeller");
    Session buyer = makeSession(205, 5L, "Buyer");

    // First read only sweeps up to 64 orders; remaining 2 LISTED expired orders must never leak.
    Map<String, Object> goldList =
        dispatch(db, buyer, P12EconomyService.OP_CASH_EXCHANGE_GOLD_LIST, new byte[0]);
    check(((Number) goldList.get("TotalGoldCount")).intValue() == 0
        && ((Number) goldList.get("GoldListCount")).intValue() == 0
        && ((Number) goldList.get("MaxRate")).floatValue() == 0.0F
        && ((Number) goldList.get("MinRate")).floatValue() == 0.0F,
        "first 0xE583 after 66 expired orders returns TotalGoldCount=0 and count=0");

    // Re-seed 66 more expired orders so 0xB13B and 0xC843 each hit the >64-expired boundary first.
    for (int i = 0; i < 66; i++) {
      var reg = P12StockSaveBridge.registerQuotedGoldAtomic(dao, 202, 100L, 10L, expiredAt + i);
      check(reg.applied(), "batch-2 expired order #" + i + " registered");
    }
    Map<String, Object> myList =
        dispatch(db, seller, P12EconomyService.OP_CASH_EXCHANGE_MY_LIST, new byte[0]);
    check(((Number) myList.get("GoldListCount")).intValue() == 0
        && ((Number) myList.get("MaxRate")).floatValue() == 0.0F
        && ((Number) myList.get("AvgRate")).floatValue() == 0.0F,
        "first 0xB13B after 66 expired orders returns count=0 and zero rates");

    for (int i = 0; i < 66; i++) {
      var reg = P12StockSaveBridge.registerQuotedGoldAtomic(dao, 202, 100L, 10L, expiredAt + i);
      check(reg.applied(), "batch-3 expired order #" + i + " registered");
    }
    Map<String, Object> buyInfo =
        dispatch(db, buyer, P12EconomyService.OP_CASH_EXCHANGE_BUY_INFO, new byte[0]);
    check(((Number) buyInfo.get("Gold")).longValue() == 0L
        && ((Number) buyInfo.get("SalePrice")).longValue() == 0L
        && ((Number) buyInfo.get("Rate")).floatValue() == 0.0F
        && ((Number) buyInfo.get("AverageRate")).floatValue() == 0.0F,
        "first 0xC843 after 66 expired orders returns zero totals and zero rates");

    check(P12EconomyService.listActiveCashExchangeOrders(dao, 202, true).isEmpty(),
        "listActiveCashExchangeOrders(all=true) excludes residual expired orders");
    check(P12EconomyService.listActiveCashExchangeOrders(dao, 202, false).isEmpty(),
        "listActiveCashExchangeOrders(all=false) excludes residual expired orders");

    while (P12EconomyService.expireCashExchangeOrders(dao, System.currentTimeMillis()) > 0) {
      // Drain remaining expired orders so subsequent tests start with a clean book.
    }
    check(queryLong(db, "SELECT COUNT(*) FROM economy_cash_escrow") == 0L,
        "all 66x3 expired orders drained cleanly");
  }

  private static void verifyBuyInfoBestRateAndMixedExpirySnapshot(Database db, P12WaveStateDao dao)
      throws Exception {
    exec(db, "UPDATE game_character SET gold = 500000 WHERE id = 202");
    long now = System.currentTimeMillis();
    long future = now + 3_600_000L;
    long expiredAt = now - 60_000L;

    // 3 active orders with rates 10.0, 25.0, 40.0 (avg = 25.0, total gold = 7500, total dia = 300).
    var low = P12StockSaveBridge.registerQuotedGoldAtomic(dao, 202, 1000L, 100L, future);
    var mid = P12StockSaveBridge.registerQuotedGoldAtomic(dao, 202, 2500L, 100L, future);
    var high = P12StockSaveBridge.registerQuotedGoldAtomic(dao, 202, 4000L, 100L, future);
    check(low.applied() && mid.applied() && high.applied(), "3 multi-rate active orders registered");

    // 66 expired orders including a 90.0 rate order that must NOT influence MAX(exchange_rate).
    for (int i = 0; i < 66; i++) {
      long gold = i == 65 ? 9000L : 100L;
      long dia = i == 65 ? 100L : 10L;
      var reg = P12StockSaveBridge.registerQuotedGoldAtomic(dao, 202, gold, dia, expiredAt + i);
      check(reg.applied(), "mixed expired order #" + i + " registered");
    }

    Session seller = makeSession(202, 2L, "NormalSeller");
    Session buyer = makeSession(205, 5L, "Buyer");
    Map<String, Object> buyInfo =
        dispatch(db, buyer, P12EconomyService.OP_CASH_EXCHANGE_BUY_INFO, new byte[0]);
    check(((Number) buyInfo.get("Gold")).longValue() == 7500L
        && ((Number) buyInfo.get("SalePrice")).longValue() == 300L,
        "0xC843 sums only active unexpired orders");
    check(Math.abs(((Number) buyInfo.get("Rate")).floatValue() - 40.0F) < 0.001F,
        "0xC843 Rate returns MAX(exchange_rate)=40.0 for buyers");
    check(Math.abs(((Number) buyInfo.get("AverageRate")).floatValue() - 25.0F) < 0.001F,
        "0xC843 AverageRate returns 25.0 across active orders");

    Map<String, Object> goldList =
        dispatch(db, buyer, P12EconomyService.OP_CASH_EXCHANGE_GOLD_LIST, new byte[0]);
    check(((Number) goldList.get("TotalGoldCount")).intValue() == 7500
        && ((Number) goldList.get("GoldListCount")).intValue() == 3
        && Math.abs(((Number) goldList.get("MaxRate")).floatValue() - 40.0F) < 0.001F
        && Math.abs(((Number) goldList.get("MinRate")).floatValue() - 10.0F) < 0.001F,
        "0xE583 list and summary match single consistent snapshot of 3 active orders");

    Map<String, Object> myList =
        dispatch(db, seller, P12EconomyService.OP_CASH_EXCHANGE_MY_LIST, new byte[0]);
    check(((Number) myList.get("GoldListCount")).intValue() == 3
        && Math.abs(((Number) myList.get("MaxRate")).floatValue() - 40.0F) < 0.001F
        && Math.abs(((Number) myList.get("MinRate")).floatValue() - 10.0F) < 0.001F
        && Math.abs(((Number) myList.get("AvgRate")).floatValue() - 25.0F) < 0.001F,
        "0xB13B returns only 3 active orders with matching rates");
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
      verifyOver64ExpiredOrdersNeverLeak(db, dao);
      verifyBuyInfoBestRateAndMixedExpirySnapshot(db, dao);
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
