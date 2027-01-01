// 【模块职责】L078 R2 金钻交易所防重放双维度实弹靶场，对比生产现状与守卫防护效果。
// 【上游入口与下游输出】在隔离临时 SQLite 上经 P12WaveRouter 分发真实协议，验证 32 线程部分买单、16v16 买卖撤竞态与 stockSync=false。
// 【线程模型与不变量】32 线程 CyclicBarrier 齐射；基线复现 ok=10/dia=0/notApplicable=0，防护后 ok=1/dia=90/notApplicable=1 且严格守恒。
// 【安全修改指南】仅使用临时目录库并在 finally 清理批处理线程与系统属性；运行前先执行 python3 server-source/build.py。

package org.jfzr.redteam.race;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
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
import org.jfzr.redteam.guards.L078_CashExchangeOutcomeGuard;
import org.jfzr.redteam.guards.L078_CashExchangeReplayGuard;
import org.jfzr.session.Session;

public final class L078_CashExchangeReplayR2Test {
  private static final int THREADS = 32;
  private static final int HALF_THREADS = 16;
  private static final int RACE_ROUNDS = 5;
  private static final int SELLER_CHAR_ID = 201;
  private static final int BUYER_CHAR_ID = 202;
  private static final long SELLER_ACCOUNT_ID = 1L;
  private static final long BUYER_ACCOUNT_ID = 2L;
  private static final long INITIAL_SELLER_GOLD = 10_000L;
  private static final long INITIAL_BUYER_DIA = 100L;
  private static final int PARTIAL_GOLD = 100;
  private static final int PARTIAL_DIA = 10;

  private record ReplayOutcome(int okCount, long buyerDia, long buyerGold, long sellerDia) {}

  private L078_CashExchangeReplayR2Test() {}

  public static void main(String[] args) throws Exception {
    Path workDir = Files.createTempDirectory("l078-replay-r2-");
    ReplayOutcome baseline = runProbe6ABaseline(workDir.resolve("probe6a-baseline.db"));
    ReplayOutcome guarded = runProbe6AGuarded(workDir.resolve("probe6a-guarded.db"));
    runProbe6BBuyVsCancelRace(workDir.resolve("probe6b-race.db"));
    int[] notApplicable = runProbe6CStockSyncDisabled(workDir.resolve("probe6c-stocksync.db"));

    require(baseline.okCount() == 10, "Baseline expected okCount==10, got " + baseline.okCount());
    require(baseline.buyerDia() == 0L, "Baseline expected buyerDia==0, got " + baseline.buyerDia());
    require(notApplicable[0] == 0, "Baseline expected notApplicableResult==0, got " + notApplicable[0]);

    require(guarded.okCount() == 1, "Guarded expected okCount==1, got " + guarded.okCount());
    require(guarded.buyerDia() == 90L, "Guarded expected buyerDia==90, got " + guarded.buyerDia());
    require(notApplicable[1] == 1, "Guarded expected notApplicableResult==1, got " + notApplicable[1]);

    System.out.println(
        "PASS L078_CashExchangeReplayR2Test"
            + " baseline(okCount=" + baseline.okCount()
            + ",buyerDia=" + baseline.buyerDia()
            + ",notApplicableResult=" + notApplicable[0] + ")"
            + " guarded(okCount=" + guarded.okCount()
            + ",buyerDia=" + guarded.buyerDia()
            + ",notApplicableResult=" + notApplicable[1] + ")");
  }

  private static ReplayOutcome runProbe6ABaseline(Path dbPath) throws Exception {
    Database db = new Database(dbPath.toString());
    try {
      seedStockSchema(db, INITIAL_SELLER_GOLD, INITIAL_BUYER_DIA);
      Session seller = makeSession(SELLER_CHAR_ID, SELLER_ACCOUNT_ID, "Seller");
      long orderId = registerOrder(db, seller, (int) INITIAL_SELLER_GOLD, 1000);
      byte[] buyBody = encodeBuyGold(orderId, PARTIAL_GOLD, PARTIAL_DIA);

      AtomicInteger okCount = new AtomicInteger();
      runBarrierStorm(
          THREADS,
          index -> {
            Session buyer = makeSession(BUYER_CHAR_ID, BUYER_ACCOUNT_ID, "Buyer");
            Map<String, Object> reply =
                dispatch(db, buyer, P12EconomyService.OP_CASH_EXCHANGE_BUY_GOLD, buyBody);
            if (resultCode(reply) == 0) {
              okCount.incrementAndGet();
            }
          });

      long[] buyerWallet = wallet(db, BUYER_CHAR_ID);
      long[] sellerWallet = wallet(db, SELLER_CHAR_ID);
      require(
          totalGold(db) == INITIAL_SELLER_GOLD && totalDia(db) == INITIAL_BUYER_DIA,
          "Probe 6A baseline conservation check failed");
      return new ReplayOutcome(okCount.get(), buyerWallet[1], buyerWallet[0], sellerWallet[1]);
    } finally {
      shutdownDb(db);
    }
  }

  private static ReplayOutcome runProbe6AGuarded(Path dbPath) throws Exception {
    Database db = new Database(dbPath.toString());
    try {
      seedStockSchema(db, INITIAL_SELLER_GOLD, INITIAL_BUYER_DIA);
      Session seller = makeSession(SELLER_CHAR_ID, SELLER_ACCOUNT_ID, "Seller");
      long orderId = registerOrder(db, seller, (int) INITIAL_SELLER_GOLD, 1000);
      byte[] buyBody = encodeBuyGold(orderId, PARTIAL_GOLD, PARTIAL_DIA);

      String keyA =
          L078_CashExchangeReplayGuard.buildPartialBuyKey(
              BUYER_ACCOUNT_ID, orderId, PARTIAL_GOLD, null);
      String keyB =
          L078_CashExchangeReplayGuard.buildPartialBuyKey(
              BUYER_ACCOUNT_ID, orderId, PARTIAL_GOLD, "  ");
      require(keyA.equals(keyB), "Stable partial buy key must normalize blank nonce");
      require(
          keyA.equals("partial:exchange:" + orderId + ":" + BUYER_ACCOUNT_ID + ":" + PARTIAL_GOLD),
          "Stable partial buy key must omit remGold/nextRemGold, got " + keyA);

      AtomicLong clock = new AtomicLong(1_000_000L);
      L078_CashExchangeReplayGuard guard =
          new L078_CashExchangeReplayGuard(L078_CashExchangeReplayGuard.DEFAULT_COOLDOWN_MS, clock::get);

      AtomicInteger okCount = new AtomicInteger();
      AtomicInteger dupCount = new AtomicInteger();
      runBarrierStorm(
          THREADS,
          index -> {
            Session buyer = makeSession(BUYER_CHAR_ID, BUYER_ACCOUNT_ID, "Buyer");
            int code =
                guard.executeBuyGuarded(
                    BUYER_ACCOUNT_ID,
                    orderId,
                    PARTIAL_GOLD,
                    null,
                    () -> {
                      Map<String, Object> reply =
                          dispatch(db, buyer, P12EconomyService.OP_CASH_EXCHANGE_BUY_GOLD, buyBody);
                      return resultCode(reply) == 0
                          ? L078_CashExchangeReplayGuard.STATUS_COMMITTED
                          : L078_CashExchangeReplayGuard.STATUS_REJECTED;
                    });
            if (code == L078_CashExchangeReplayGuard.RESULT_OK) {
              okCount.incrementAndGet();
            } else if (code == L078_CashExchangeReplayGuard.ERR_EXCHANGE_DUPLICATE_REQUEST) {
              dupCount.incrementAndGet();
            }
          });

      require(dupCount.get() == THREADS - 1, "Expected 31 replay rejections, got " + dupCount.get());
      long[] buyerWallet = wallet(db, BUYER_CHAR_ID);
      long[] sellerWallet = wallet(db, SELLER_CHAR_ID);
      require(
          buyerWallet[0] == PARTIAL_GOLD && buyerWallet[1] == 90L && sellerWallet[1] == PARTIAL_DIA,
          "Guarded wallet mismatch after 32-thread replay");
      require(
          totalGold(db) == INITIAL_SELLER_GOLD && totalDia(db) == INITIAL_BUYER_DIA,
          "Probe 6A guarded conservation failed");

      verifyLegitimateFollowUpPurchases(db, guard, clock, orderId, buyBody);
      return new ReplayOutcome(okCount.get(), buyerWallet[1], buyerWallet[0], sellerWallet[1]);
    } finally {
      shutdownDb(db);
    }
  }

  private static void verifyLegitimateFollowUpPurchases(
      Database db,
      L078_CashExchangeReplayGuard guard,
      AtomicLong clock,
      long orderId,
      byte[] buyBody)
      throws Exception {
    Session buyer = makeSession(BUYER_CHAR_ID, BUYER_ACCOUNT_ID, "Buyer");
    int nonceOk =
        guard.executeBuyGuarded(
            BUYER_ACCOUNT_ID,
            orderId,
            PARTIAL_GOLD,
            "client-req-2",
            () ->
                resultCode(dispatch(db, buyer, P12EconomyService.OP_CASH_EXCHANGE_BUY_GOLD, buyBody)) == 0
                    ? L078_CashExchangeReplayGuard.STATUS_COMMITTED
                    : L078_CashExchangeReplayGuard.STATUS_REJECTED);
    require(nonceOk == L078_CashExchangeReplayGuard.RESULT_OK, "Distinct nonce buy must succeed");

    int nonceReplay =
        guard.executeBuyGuarded(
            BUYER_ACCOUNT_ID,
            orderId,
            PARTIAL_GOLD,
            "client-req-2",
            () -> L078_CashExchangeReplayGuard.STATUS_COMMITTED);
    require(
        nonceReplay == L078_CashExchangeReplayGuard.ERR_EXCHANGE_DUPLICATE_REQUEST,
        "Same nonce replay must be blocked");

    clock.addAndGet(L078_CashExchangeReplayGuard.DEFAULT_COOLDOWN_MS);
    int afterCooldown =
        guard.executeBuyGuarded(
            BUYER_ACCOUNT_ID,
            orderId,
            PARTIAL_GOLD,
            null,
            () ->
                resultCode(dispatch(db, buyer, P12EconomyService.OP_CASH_EXCHANGE_BUY_GOLD, buyBody)) == 0
                    ? L078_CashExchangeReplayGuard.STATUS_COMMITTED
                    : L078_CashExchangeReplayGuard.STATUS_REJECTED);
    require(afterCooldown == L078_CashExchangeReplayGuard.RESULT_OK, "Post-cooldown buy must succeed");
    require(wallet(db, BUYER_CHAR_ID)[1] == 70L, "Expected 70 dia after 2 legitimate follow-up buys");
    require(
        totalGold(db) == INITIAL_SELLER_GOLD && totalDia(db) == INITIAL_BUYER_DIA,
        "Conservation must hold after follow-up buys");
  }

  private static void runProbe6BBuyVsCancelRace(Path dbPath) throws Exception {
    Database db = new Database(dbPath.toString());
    try {
      long startGold = 10_000L;
      long startDia = 1_000L;
      seedStockSchema(db, startGold, startDia);

      for (int round = 1; round <= RACE_ROUNDS; round++) {
        Session seller = makeSession(SELLER_CHAR_ID, SELLER_ACCOUNT_ID, "Seller");
        long orderId = registerOrder(db, seller, 1_000, 100);
        byte[] fullBuyBody = encodeBuyGold(orderId, 1_000, 100);
        byte[] cancelBody = new PacketWriter().u64(orderId).toByteArray();

        AtomicInteger buyOk = new AtomicInteger();
        AtomicInteger cancelOk = new AtomicInteger();
        runBarrierStorm(
            THREADS,
            index -> {
              if (index < HALF_THREADS) {
                Session buyer = makeSession(BUYER_CHAR_ID, BUYER_ACCOUNT_ID, "Buyer");
                Map<String, Object> reply =
                    dispatch(db, buyer, P12EconomyService.OP_CASH_EXCHANGE_BUY_GOLD, fullBuyBody);
                if (resultCode(reply) == 0) {
                  buyOk.incrementAndGet();
                }
              } else {
                Session canceller = makeSession(SELLER_CHAR_ID, SELLER_ACCOUNT_ID, "Seller");
                Map<String, Object> reply =
                    dispatch(db, canceller, P12EconomyService.OP_CASH_EXCHANGE_UNREGISTER, cancelBody);
                if (resultCode(reply) == 0) {
                  cancelOk.incrementAndGet();
                }
              }
            });

        require(
            buyOk.get() + cancelOk.get() == 1,
            "Probe 6B round " + round + " expected buyOk+cancelOk==1, got "
                + buyOk.get() + "+" + cancelOk.get());
        require(
            queryLong(db, "SELECT COALESCE(SUM(gold), 0) FROM economy_cash_escrow") == 0L,
            "Probe 6B round " + round + " escrow must be 0");
        require(
            totalGold(db) == startGold && totalDia(db) == startDia,
            "Probe 6B round " + round + " strict gold/dia conservation failed");
        long[] sellerWallet = wallet(db, SELLER_CHAR_ID);
        long[] buyerWallet = wallet(db, BUYER_CHAR_ID);
        require(
            sellerWallet[0] >= 0L && sellerWallet[1] >= 0L
                && buyerWallet[0] >= 0L && buyerWallet[1] >= 0L,
            "Probe 6B round " + round + " negative balance detected");
      }
    } finally {
      shutdownDb(db);
    }
  }

  private static int[] runProbe6CStockSyncDisabled(Path dbPath) throws Exception {
    String previousFlag = System.getProperty(P12StockSaveBridge.STOCK_SYNC_FLAG);
    System.setProperty(P12StockSaveBridge.STOCK_SYNC_FLAG, "false");
    Database db = new Database(dbPath.toString());
    try {
      require(!P12StockSaveBridge.isEnabled(), "stockSync=false must disable P12StockSaveBridge");
      seedStockSchema(db, 1_000L, INITIAL_BUYER_DIA);
      Session seller = makeSession(SELLER_CHAR_ID, SELLER_ACCOUNT_ID, "Seller");
      Session buyer = makeSession(BUYER_CHAR_ID, BUYER_ACCOUNT_ID, "Buyer");

      long orderId = registerOrder(db, seller, 1_000, 100);
      byte[] buyBody = encodeBuyGold(orderId, 1_000, 100);
      Map<String, Object> baselineReply =
          dispatch(db, buyer, P12EconomyService.OP_CASH_EXCHANGE_BUY_GOLD, buyBody);
      int baselineNotApplicableResult = resultCode(baselineReply);

      long[] buyerWallet = wallet(db, BUYER_CHAR_ID);
      require(
          buyerWallet[0] == 0L && buyerWallet[1] == INITIAL_BUYER_DIA,
          "stockSync=false must not mutate buyer stock wallet");

      int guardedNotApplicableResult =
          L078_CashExchangeOutcomeGuard.mapBuyOutcomeToResult(
              P12StockSaveBridge.Outcome.NOT_APPLICABLE);
      require(
          L078_CashExchangeOutcomeGuard.mapBuyOutcomeToResult(P12StockSaveBridge.Outcome.COMMITTED) == 0,
          "COMMITTED must map to Result=0");
      require(
          L078_CashExchangeOutcomeGuard.mapBuyOutcomeToResult(P12StockSaveBridge.Outcome.REJECTED) == 1,
          "REJECTED must map to Result=1");
      require(
          L078_CashExchangeOutcomeGuard.mapBuyOutcomeToResult(null) == 1,
          "null Outcome must map to Result=1");
      require(
          L078_CashExchangeReplayGuard.mapOutcome(P12StockSaveBridge.Outcome.NOT_APPLICABLE) != 0,
          "ReplayGuard.mapOutcome(NOT_APPLICABLE) must be non-zero");

      L078_CashExchangeReplayGuard guard = new L078_CashExchangeReplayGuard();
      int guardedFlowResult =
          L078_CashExchangeOutcomeGuard.executeBuyOutcomeGuarded(
              guard,
              BUYER_ACCOUNT_ID,
              orderId,
              1_000L,
              null,
              () -> P12StockSaveBridge.Outcome.NOT_APPLICABLE);
      require(guardedFlowResult == 1, "Guarded NOT_APPLICABLE flow must return Result=1");
      require(guard.trackedKeyCount() == 0, "Uncommitted NOT_APPLICABLE must release replay lease");

      return new int[] {baselineNotApplicableResult, guardedNotApplicableResult};
    } finally {
      shutdownDb(db);
      if (previousFlag == null) {
        System.clearProperty(P12StockSaveBridge.STOCK_SYNC_FLAG);
      } else {
        System.setProperty(P12StockSaveBridge.STOCK_SYNC_FLAG, previousFlag);
      }
    }
  }

  private static void runBarrierStorm(int threads, IntTask task) throws Exception {
    CyclicBarrier barrier = new CyclicBarrier(threads);
    ExecutorService pool = Executors.newFixedThreadPool(threads);
    try {
      List<Future<Void>> futures = new ArrayList<>(threads);
      for (int i = 0; i < threads; i++) {
        final int idx = i;
        futures.add(
            pool.submit(
                (Callable<Void>) () -> {
                  barrier.await();
                  task.run(idx);
                  return null;
                }));
      }
      for (Future<Void> future : futures) {
        future.get();
      }
    } finally {
      pool.shutdownNow();
    }
  }

  @FunctionalInterface
  private interface IntTask {
    void run(int index) throws Exception;
  }

  private static long registerOrder(Database db, Session seller, int gold, int dia) {
    byte[] body = new PacketWriter().u32(gold).u32(dia).u32(24).toByteArray();
    Map<String, Object> reply =
        dispatch(db, seller, P12EconomyService.OP_CASH_EXCHANGE_REGISTER, body);
    long orderId = ((Number) reply.get("CashExchangeSerial")).longValue();
    require(orderId > 0L, "Order registration must return positive serial");
    return orderId;
  }

  private static byte[] encodeBuyGold(long orderId, int gold, int dia) {
    return new PacketWriter().u64(orderId).u32(gold).u32(dia).toByteArray();
  }

  private static Map<String, Object> dispatch(
      Database db, Session actor, int opcode, byte[] body) {
    List<Packet> sink = new ArrayList<>();
    P12WaveRouter.dispatch(db, actor, new Packet(opcode, body), sink::add);
    require(!sink.isEmpty(), "Expected reply packet for opcode 0x" + Integer.toHexString(opcode));
    return P12BinaryWireCodec.decodeReply(P12BinaryWireCodec.route(opcode), sink.get(0).body());
  }

  private static int resultCode(Map<String, Object> reply) {
    Object raw = reply.get("Result");
    return raw instanceof Number num ? num.intValue() : -1;
  }

  private static Session makeSession(int charId, long accountId, String name) {
    Session s = new Session("l078-r2-" + charId, null, null);
    s.characterId(charId);
    s.accountId(accountId);
    s.playerSerial(charId * 10);
    s.account(name);
    return s;
  }

  private static void seedStockSchema(Database db, long sellerGold, long buyerDia)
      throws Exception {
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
            + "id INTEGER PRIMARY KEY AUTOINCREMENT, owner INTEGER NOT NULL, milestone INTEGER NOT NULL,"
            + " title TEXT NOT NULL, message TEXT NOT NULL, sent_at INTEGER NOT NULL,"
            + " gold INTEGER NOT NULL DEFAULT 0, item TEXT NOT NULL DEFAULT '',"
            + " quantity INTEGER NOT NULL DEFAULT 0, is_read INTEGER NOT NULL DEFAULT 0,"
            + " claimed INTEGER NOT NULL DEFAULT 0, deleted INTEGER NOT NULL DEFAULT 0)");
    exec(
        db,
        "CREATE TABLE IF NOT EXISTS p4_mail_delivery("
            + "owner INTEGER NOT NULL REFERENCES game_character(id) ON DELETE CASCADE,"
            + " source_key TEXT NOT NULL,"
            + " mail_id INTEGER NOT NULL UNIQUE REFERENCES track2_mail(id) ON DELETE CASCADE,"
            + " PRIMARY KEY(owner,source_key))");
    exec(db, "INSERT INTO account VALUES(1,'Seller',0,0),(2,'Buyer',0,0)");
    exec(
        db,
        "INSERT INTO game_character VALUES"
            + "(201,1,'Seller'," + sellerGold + ",0,NULL,'now'),"
            + "(202,2,'Buyer',0," + buyerDia + ",NULL,'now')");
  }

  private static long[] wallet(Database db, int charId) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement("SELECT gold, dia FROM game_character WHERE id = ?")) {
      ps.setInt(1, charId);
      try (ResultSet rs = ps.executeQuery()) {
        require(rs.next(), "Missing wallet row for character " + charId);
        return new long[] {rs.getLong(1), rs.getLong(2)};
      }
    }
  }

  private static long totalGold(Database db) throws Exception {
    long players = queryLong(db, "SELECT COALESCE(SUM(gold), 0) FROM game_character");
    long escrow = queryLong(db, "SELECT COALESCE(SUM(gold), 0) FROM economy_cash_escrow");
    return players + escrow;
  }

  private static long totalDia(Database db) throws Exception {
    return queryLong(db, "SELECT COALESCE(SUM(dia), 0) FROM game_character");
  }

  private static long queryLong(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery(sql)) {
      return rs.next() ? rs.getLong(1) : 0L;
    }
  }

  private static void exec(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static void shutdownDb(Database db) {
    try {
      P12WaveRouter.shutdownBatchEngine(db);
    } finally {
      db.close();
    }
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("L078_CashExchangeReplayR2Test failed: " + message);
    }
  }
}
