// 【模块职责】验证 L078_CashExchangeReplayGuard 在 32 线程齐射与 16 买+16 撤混合竞态下的防重放与双账本守恒。
// 【上游入口与下游输出】在隔离临时 SQLite 上驱动 P12WaveRouter 与 L078_CashExchangeReplayGuard，核对钱包、托管与复式账本。
// 【线程模型与不变量】32 线程 CyclicBarrier 并发验证：同包齐射仅成交 1 笔、买卖严格互斥、总金币=10000、总钻石=1000、终态托管=0。
// 【安全修改指南】以 java -ea org.jfzr.economy.zenith.CashExchangePointRaceTest 运行，不修改生产源码或既有基线测试。

package org.jfzr.economy.zenith;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.data.Database;
import org.jfzr.feature.P12EconomyService;
import org.jfzr.feature.P12StockSaveBridge;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.redteam.guards.L078_CashExchangeReplayGuard;
import org.jfzr.session.Session;

public final class CashExchangePointRaceTest {
  private static final int SELLER_CHAR_ID = 301;
  private static final long SELLER_ACCOUNT_ID = 11L;
  private static final int BUYER_CHAR_ID = 302;
  private static final long BUYER_ACCOUNT_ID = 12L;
  private static final long INITIAL_GOLD = 10_000L;
  private static final long INITIAL_DIA = 1_000L;
  private static final int PROBE_6A_THREADS = 32;
  private static final int PROBE_6B_BUY_THREADS = 16;
  private static final int PROBE_6B_CANCEL_THREADS = 16;
  private static final int PROBE_6B_ROUNDS = 5;

  private static int assertions;

  private CashExchangePointRaceTest() {}

  private static void check(boolean cond, String label) {
    assertions++;
    if (!cond) {
      throw new AssertionError("CashExchangePointRaceTest failed: " + label);
    }
  }

  private static Session makeSession(int charId, long accountId, String name) {
    Session session = new Session("l078-ce-" + charId, null, null);
    session.characterId(charId);
    session.accountId(accountId);
    session.playerSerial(charId * 10);
    session.account(name);
    return session;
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

  private static long[] wallet(Database db, int charId) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement("SELECT gold, dia FROM game_character WHERE id=?")) {
      ps.setInt(1, charId);
      try (ResultSet rs = ps.executeQuery()) {
        check(rs.next(), "character row exists for id=" + charId);
        return new long[] {rs.getLong(1), rs.getLong(2)};
      }
    }
  }

  private static long escrowGold(Database db) throws Exception {
    return queryLong(db, "SELECT COALESCE(SUM(gold), 0) FROM economy_cash_escrow");
  }

  private static long totalGold(Database db) throws Exception {
    long players = queryLong(db, "SELECT COALESCE(SUM(gold), 0) FROM game_character");
    return players + escrowGold(db);
  }

  private static long totalDia(Database db) throws Exception {
    return queryLong(db, "SELECT COALESCE(SUM(dia), 0) FROM game_character");
  }

  private static long unbalancedJournalPairs(Database db) throws Exception {
    return queryLong(
        db,
        "SELECT COUNT(*) FROM ("
            + "SELECT tx_id, pair_no FROM economy_double_entry_journal "
            + "GROUP BY tx_id, pair_no HAVING count(*) <> 2 OR sum(delta_amount) <> 0)");
  }

  private static void seedSchema(Database db) throws Exception {
    exec(
        db,
        "CREATE TABLE account(id INTEGER PRIMARY KEY, login TEXT UNIQUE,"
            + " cash_point INTEGER NOT NULL DEFAULT 0, banned INTEGER NOT NULL DEFAULT 0)");
    exec(
        db,
        "CREATE TABLE game_character(id INTEGER PRIMARY KEY, account_id INTEGER,"
            + " name TEXT, gold INTEGER NOT NULL DEFAULT 0, dia INTEGER NOT NULL DEFAULT 0,"
            + " delete_at TEXT, updated_at TEXT)");
    exec(
        db,
        "CREATE TABLE IF NOT EXISTS track2_mail("
            + "id INTEGER PRIMARY KEY AUTOINCREMENT, owner INTEGER NOT NULL,"
            + " milestone INTEGER NOT NULL, title TEXT NOT NULL, message TEXT NOT NULL,"
            + " sent_at INTEGER NOT NULL, gold INTEGER NOT NULL DEFAULT 0,"
            + " item TEXT NOT NULL DEFAULT '', quantity INTEGER NOT NULL DEFAULT 0,"
            + " is_read INTEGER NOT NULL DEFAULT 0, claimed INTEGER NOT NULL DEFAULT 0,"
            + " deleted INTEGER NOT NULL DEFAULT 0)");
    exec(
        db,
        "CREATE TABLE IF NOT EXISTS p4_mail_delivery("
            + "owner INTEGER NOT NULL REFERENCES game_character(id) ON DELETE CASCADE,"
            + " source_key TEXT NOT NULL,"
            + " mail_id INTEGER NOT NULL UNIQUE REFERENCES track2_mail(id) ON DELETE CASCADE,"
            + " PRIMARY KEY(owner,source_key))");
    exec(db, "INSERT INTO account VALUES(11,'SellerL078',0,0),(12,'BuyerL078',0,0)");
    exec(
        db,
        "INSERT INTO game_character VALUES"
            + "(301,11,'SellerL078'," + INITIAL_GOLD + ",0,NULL,'now'),"
            + "(302,12,'BuyerL078',0," + INITIAL_DIA + ",NULL,'now')");
  }

  private static Map<String, Object> dispatch(
      Database db, Session actor, int opcode, byte[] body) {
    List<Packet> sink = new ArrayList<>();
    P12WaveRouter.dispatch(db, actor, new Packet(opcode, body), sink::add);
    if (sink.isEmpty()) {
      return Map.of();
    }
    return P12BinaryWireCodec.decodeReply(P12BinaryWireCodec.route(opcode), sink.get(0).body());
  }

  private static long registerOrder(Database db, Session seller, long gold, long dia) {
    byte[] req = new PacketWriter().u32(gold).u32(dia).u32(24).toByteArray();
    Map<String, Object> reg = dispatch(db, seller, P12EconomyService.OP_CASH_EXCHANGE_REGISTER, req);
    long orderId = ((Number) reg.get("CashExchangeSerial")).longValue();
    check(orderId > 0L, "register order returned valid orderId");
    return orderId;
  }

  private static String dispatchBuyStatus(
      Database db, Session buyer, long orderId, long gold, long dia) {
    byte[] req = new PacketWriter().u64(orderId).u32(gold).u32(dia).toByteArray();
    Map<String, Object> reply =
        dispatch(db, buyer, P12EconomyService.OP_CASH_EXCHANGE_BUY_GOLD, req);
    int rawResult = ((Number) reply.getOrDefault("Result", 1)).intValue();
    return rawResult == 0
        ? L078_CashExchangeReplayGuard.STATUS_OK
        : L078_CashExchangeReplayGuard.STATUS_REJECTED;
  }

  private static int dispatchCancelResult(Database db, Session seller, long orderId) {
    byte[] req = new PacketWriter().u64(orderId).toByteArray();
    Map<String, Object> reply =
        dispatch(db, seller, P12EconomyService.OP_CASH_EXCHANGE_UNREGISTER, req);
    return ((Number) reply.getOrDefault("Result", 0)).intValue();
  }

  private static void verifyGuardContractUnitChecks() {
    String keyA = L078_CashExchangeReplayGuard.buildPartialBuyKey(12L, 1L, 100L, null);
    String keyB = L078_CashExchangeReplayGuard.buildPartialBuyKey(12L, 1L, 100L, "   ");
    check(keyA.equals(keyB), "blank nonce normalizes to stable composite key");
    check(!keyA.contains("9900") && !keyA.contains("10000"), "partial key omits volatile remGold");

    String nonce1 = L078_CashExchangeReplayGuard.buildPartialBuyKey(12L, 1L, 100L, "req-001");
    String nonce2 = L078_CashExchangeReplayGuard.buildPartialBuyKey(12L, 1L, 100L, "req-002");
    check(!nonce1.equals(nonce2), "distinct requestNonce yields distinct partial key");

    check(
        L078_CashExchangeReplayGuard.mapExchangeResultCode("OK") == 0,
        "OK maps to Result 0");
    check(
        L078_CashExchangeReplayGuard.mapExchangeResultCode("COMMITTED") == 0,
        "COMMITTED maps to Result 0");
    int notApplicable = L078_CashExchangeReplayGuard.mapExchangeResultCode("NOT_APPLICABLE");
    check(
        notApplicable == L078_CashExchangeReplayGuard.ERR_EXCHANGE_NOT_APPLICABLE
            && notApplicable != 0,
        "NOT_APPLICABLE maps to non-zero ERR_EXCHANGE_NOT_APPLICABLE");
    int replay = L078_CashExchangeReplayGuard.mapExchangeResultCode("REPLAY_REJECTED");
    check(
        replay == L078_CashExchangeReplayGuard.ERR_EXCHANGE_DUPLICATE_REQUEST && replay != 0,
        "REPLAY_REJECTED maps to non-zero ERR_EXCHANGE_DUPLICATE_REQUEST");
    check(
        L078_CashExchangeReplayGuard.mapOutcome(P12StockSaveBridge.Outcome.NOT_APPLICABLE)
            == L078_CashExchangeReplayGuard.ERR_EXCHANGE_NOT_APPLICABLE,
        "Outcome.NOT_APPLICABLE never returns Result 0");
    check(
        L078_CashExchangeReplayGuard.mapExchangeResultCode(null) != 0
            && L078_CashExchangeReplayGuard.mapExchangeResultCode("UNKNOWN") != 0,
        "null/unknown status fails closed with non-zero code");
  }

  private static void verifyProbe6A32ThreadReplayBurst() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-l078-probe6a-");
    Database db = new Database(dir.resolve("probe6a.db").toString());
    ExecutorService pool = Executors.newFixedThreadPool(PROBE_6A_THREADS);
    try {
      seedSchema(db);
      Session seller = makeSession(SELLER_CHAR_ID, SELLER_ACCOUNT_ID, "SellerL078");
      Session buyer = makeSession(BUYER_CHAR_ID, BUYER_ACCOUNT_ID, "BuyerL078");
      long orderId = registerOrder(db, seller, INITIAL_GOLD, INITIAL_DIA);

      AtomicLong fakeClock = new AtomicLong(10_000L);
      var guard =
          new L078_CashExchangeReplayGuard(
              L078_CashExchangeReplayGuard.DEFAULT_COOLDOWN_MS, fakeClock::get);

      int[] counts = runProbe6ABurst(db, buyer, guard, orderId, pool);
      int ok = counts[0];
      int fail = counts[1];
      int replayRejected = counts[2];
      check(ok == 1, "Probe 6A: exactly 1 of 32 concurrent buys commits (actual ok=" + ok + ")");
      check(fail == 31, "Probe 6A: remaining 31 concurrent buys rejected (actual fail=" + fail + ")");
      check(replayRejected == 31, "Probe 6A: all 31 failures carry ERR_EXCHANGE_DUPLICATE_REQUEST");

      long[] buyerWallet = wallet(db, BUYER_CHAR_ID);
      long[] sellerWallet = wallet(db, SELLER_CHAR_ID);
      check(buyerWallet[0] == 100L && buyerWallet[1] == 990L, "Probe 6A: buyer wallet (100g, 990d)");
      check(sellerWallet[0] == 0L && sellerWallet[1] == 10L, "Probe 6A: seller wallet (0g, 10d)");
      check(escrowGold(db) == 9_900L, "Probe 6A: escrow reduced by single 100 gold fill");
      check(totalGold(db) == INITIAL_GOLD && totalDia(db) == INITIAL_DIA, "Probe 6A: mid-trade conservation");

      verifyProbe6ACooldownAndLegitFollowUp(db, seller, buyer, guard, fakeClock, orderId);
    } finally {
      pool.shutdownNow();
      P12WaveRouter.shutdownBatchEngine(db);
      P12EconomyService.clearArbitrageCache(db);
      db.close();
      deleteTree(dir);
    }
  }

  private static int[] runProbe6ABurst(
      Database db,
      Session buyer,
      L078_CashExchangeReplayGuard guard,
      long orderId,
      ExecutorService pool)
      throws Exception {
    CyclicBarrier barrier = new CyclicBarrier(PROBE_6A_THREADS);
    AtomicInteger ok = new AtomicInteger();
    AtomicInteger fail = new AtomicInteger();
    AtomicInteger replayRejected = new AtomicInteger();
    List<Future<?>> futures = new ArrayList<>(PROBE_6A_THREADS);
    for (int i = 0; i < PROBE_6A_THREADS; i++) {
      futures.add(
          pool.submit(
              () -> {
                awaitQuietly(barrier);
                int code =
                    guard.executeBuyGuarded(
                        BUYER_ACCOUNT_ID,
                        orderId,
                        100L,
                        null,
                        () -> dispatchBuyStatus(db, buyer, orderId, 100L, 10L));
                if (code == L078_CashExchangeReplayGuard.RESULT_OK) {
                  ok.incrementAndGet();
                  return;
                }
                fail.incrementAndGet();
                if (code == L078_CashExchangeReplayGuard.ERR_EXCHANGE_DUPLICATE_REQUEST) {
                  replayRejected.incrementAndGet();
                }
              }));
    }
    for (Future<?> future : futures) {
      future.get();
    }
    return new int[] {ok.get(), fail.get(), replayRejected.get()};
  }

  private static void verifyProbe6ACooldownAndLegitFollowUp(
      Database db,
      Session seller,
      Session buyer,
      L078_CashExchangeReplayGuard guard,
      AtomicLong fakeClock,
      long orderId)
      throws Exception {
    fakeClock.addAndGet(500L);
    int withinCooldown =
        guard.executeBuyGuarded(
            BUYER_ACCOUNT_ID,
            orderId,
            100L,
            null,
            () -> dispatchBuyStatus(db, buyer, orderId, 100L, 10L));
    check(
        withinCooldown == L078_CashExchangeReplayGuard.ERR_EXCHANGE_DUPLICATE_REQUEST,
        "Probe 6A: same-amount replay inside 1500ms cooldown is blocked");

    int withExplicitNonce =
        guard.executeBuyGuarded(
            BUYER_ACCOUNT_ID,
            orderId,
            100L,
            "client-req-2",
            () -> dispatchBuyStatus(db, buyer, orderId, 100L, 10L));
    check(
        withExplicitNonce == L078_CashExchangeReplayGuard.RESULT_OK,
        "Probe 6A: explicit client requestNonce permits legitimate 2nd partial buy");

    int replaySameNonce =
        guard.executeBuyGuarded(
            BUYER_ACCOUNT_ID,
            orderId,
            100L,
            "client-req-2",
            () -> dispatchBuyStatus(db, buyer, orderId, 100L, 10L));
    check(
        replaySameNonce == L078_CashExchangeReplayGuard.ERR_EXCHANGE_DUPLICATE_REQUEST,
        "Probe 6A: replaying same explicit requestNonce is rejected");

    fakeClock.addAndGet(L078_CashExchangeReplayGuard.DEFAULT_COOLDOWN_MS);
    int afterCooldown =
        guard.executeBuyGuarded(
            BUYER_ACCOUNT_ID,
            orderId,
            100L,
            null,
            () -> dispatchBuyStatus(db, buyer, orderId, 100L, 10L));
    check(
        afterCooldown == L078_CashExchangeReplayGuard.RESULT_OK,
        "Probe 6A: legitimate serial partial buy succeeds after cooldown window");

    check(dispatchCancelResult(db, seller, orderId) == 0, "Probe 6A: cancel remaining escrow");
    long[] buyerFinal = wallet(db, BUYER_CHAR_ID);
    long[] sellerFinal = wallet(db, SELLER_CHAR_ID);
    check(buyerFinal[0] == 300L && buyerFinal[1] == 970L, "Probe 6A: final buyer wallet exact");
    check(sellerFinal[0] == 9_700L && sellerFinal[1] == 30L, "Probe 6A: final seller wallet exact");
    check(escrowGold(db) == 0L, "Probe 6A: escrow == 0 after order closure");
    check(totalGold(db) == INITIAL_GOLD, "Probe 6A: totalGold == 10000");
    check(totalDia(db) == INITIAL_DIA, "Probe 6A: totalDia == 1000");
    check(unbalancedJournalPairs(db) == 0L, "Probe 6A: double-entry journal strictly balanced");
  }

  private static void verifyProbe6BMixedBuyCancelRace() throws Exception {
    for (int round = 1; round <= PROBE_6B_ROUNDS; round++) {
      runProbe6BRound(round);
    }
  }

  private static void runProbe6BRound(int round) throws Exception {
    Path dir = Files.createTempDirectory("jfzr-l078-probe6b-r" + round + "-");
    Database db = new Database(dir.resolve("probe6b.db").toString());
    int totalThreads = PROBE_6B_BUY_THREADS + PROBE_6B_CANCEL_THREADS;
    ExecutorService pool = Executors.newFixedThreadPool(totalThreads);
    try {
      seedSchema(db);
      Session seller = makeSession(SELLER_CHAR_ID, SELLER_ACCOUNT_ID, "SellerL078");
      Session buyer = makeSession(BUYER_CHAR_ID, BUYER_ACCOUNT_ID, "BuyerL078");
      long orderId = registerOrder(db, seller, INITIAL_GOLD, INITIAL_DIA);
      var guard = new L078_CashExchangeReplayGuard();

      int[] counts = executeProbe6BRace(db, seller, buyer, guard, orderId, pool, totalThreads);
      int buyOk = counts[0];
      int cancelOk = counts[1];
      check(
          buyOk + cancelOk == 1,
          "Probe 6B round " + round + ": strict buy/cancel mutual exclusion (buyOk="
              + buyOk + ", cancelOk=" + cancelOk + ")");
      check(escrowGold(db) == 0L, "Probe 6B round " + round + ": escrow == 0");
      check(totalGold(db) == INITIAL_GOLD, "Probe 6B round " + round + ": totalGold == 10000");
      check(totalDia(db) == INITIAL_DIA, "Probe 6B round " + round + ": totalDia == 1000");
      assertProbe6BFinalWallets(db, round, buyOk);
      check(
          unbalancedJournalPairs(db) == 0L,
          "Probe 6B round " + round + ": double-entry journal strictly balanced");
    } finally {
      pool.shutdownNow();
      P12WaveRouter.shutdownBatchEngine(db);
      P12EconomyService.clearArbitrageCache(db);
      db.close();
      deleteTree(dir);
    }
  }

  private static int[] executeProbe6BRace(
      Database db,
      Session seller,
      Session buyer,
      L078_CashExchangeReplayGuard guard,
      long orderId,
      ExecutorService pool,
      int totalThreads)
      throws Exception {
    CyclicBarrier barrier = new CyclicBarrier(totalThreads);
    AtomicInteger buyOk = new AtomicInteger();
    AtomicInteger cancelOk = new AtomicInteger();
    List<Future<?>> futures = new ArrayList<>(totalThreads);
    for (int i = 0; i < PROBE_6B_BUY_THREADS; i++) {
      futures.add(
          pool.submit(
              () -> {
                awaitQuietly(barrier);
                int code =
                    guard.executeBuyGuarded(
                        BUYER_ACCOUNT_ID,
                        orderId,
                        INITIAL_GOLD,
                        null,
                        () -> dispatchBuyStatus(db, buyer, orderId, INITIAL_GOLD, INITIAL_DIA));
                if (code == L078_CashExchangeReplayGuard.RESULT_OK) {
                  buyOk.incrementAndGet();
                }
              }));
    }
    for (int i = 0; i < PROBE_6B_CANCEL_THREADS; i++) {
      futures.add(
          pool.submit(
              () -> {
                awaitQuietly(barrier);
                if (dispatchCancelResult(db, seller, orderId) == 0) {
                  cancelOk.incrementAndGet();
                }
              }));
    }
    for (Future<?> future : futures) {
      future.get();
    }
    return new int[] {buyOk.get(), cancelOk.get()};
  }

  private static void assertProbe6BFinalWallets(Database db, int round, int buyOk)
      throws Exception {
    long[] buyerFinal = wallet(db, BUYER_CHAR_ID);
    long[] sellerFinal = wallet(db, SELLER_CHAR_ID);
    if (buyOk == 1) {
      check(
          buyerFinal[0] == INITIAL_GOLD && buyerFinal[1] == 0L,
          "Probe 6B round " + round + ": buyer received 10000g / paid 1000d");
      check(
          sellerFinal[0] == 0L && sellerFinal[1] == INITIAL_DIA,
          "Probe 6B round " + round + ": seller received 1000d");
      return;
    }
    check(
        buyerFinal[0] == 0L && buyerFinal[1] == INITIAL_DIA,
        "Probe 6B round " + round + ": buyer untouched after cancel");
    check(
        sellerFinal[0] == INITIAL_GOLD && sellerFinal[1] == 0L,
        "Probe 6B round " + round + ": seller refunded 10000g after cancel");
  }

  private static void awaitQuietly(CyclicBarrier barrier) {
    try {
      barrier.await();
    } catch (Exception failure) {
      throw new IllegalStateException("Barrier synchronization failed", failure);
    }
  }

  private static void deleteTree(Path root) throws Exception {
    if (root == null || !Files.exists(root)) {
      return;
    }
    try (var stream = Files.walk(root)) {
      stream.sorted((a, b) -> b.compareTo(a)).forEach(path -> path.toFile().delete());
    }
  }

  public static void main(String[] args) throws Exception {
    verifyGuardContractUnitChecks();
    verifyProbe6A32ThreadReplayBurst();
    verifyProbe6BMixedBuyCancelRace();
    System.out.println(
        "{\"cashExchangePointRaceAssertions\":" + assertions + ",\"status\":\"PASS\"}");
  }
}
