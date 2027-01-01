// 【职责】32 线程并发压测复现材料托管过期撤单抢占并验证 L077_AuctionEscrowExpiryGuard 防线与物品守恒。
// 【上下游】在隔离临时 SQLite 库中驱动 AuctionEscrow、MailService 与 L077_AuctionEscrowExpiryGuard。
// 【线程与不变量】32 线程 CyclicBarrier 齐射下守卫路径满足 cancelWinsAfterExpiry=0、doubleTerminal=0、qtyDelta=0 与账本配平。
// 【验证入口】编译后运行 java -ea -cp "/tmp/kz_test_classes:/tmp/kz_build/server.jar:app/lib/*" org.jfzr.redteam.race.L077_AuctionEscrowExpiryRaceTest。

package org.jfzr.redteam.race;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.TradeModels;
import org.jfzr.economy.zenith.AuctionEscrow;
import org.jfzr.redteam.guards.L077_AuctionEscrowExpiryGuard;
import org.jfzr.util.SlotKey;

/**
 * 32-thread concurrency harness reproducing AuctionEscrow cancel-after-expiry hijacking
 * and proving conservation + zero hijacks under L077_AuctionEscrowExpiryGuard.
 */
public final class L077_AuctionEscrowExpiryRaceTest {
  private static final String MATERIAL = "Material_Accessory_01";
  private static final int THREADS = 32;
  private static final int HALF_THREADS = 16;
  private static final int ROUNDS = 10;
  private static final long SELLER_ID = 1L;
  private static final long BASE_EXPIRES = 1_740_000_000L;
  private static final int LOT_QTY = 5;

  private record RoundStats(
      int cancelWins, int expireWins, int expectedRejects, int busyErrors, int unexpectedErrors) {}

  private L077_AuctionEscrowExpiryRaceTest() {}

  public static void main(String[] args) throws Exception {
    L077_AuctionEscrowExpiryGuard.selfTest();
    System.out.println("PASS [SelfTest] L077_AuctionEscrowExpiryGuard.selfTest");

    int baselineHijacks = runBaselineExpiredCancelProbe();
    int[] guardedMetrics = runGuardedExpiredCancelRace();
    int sqlCasHijacks = runGuardedSqlAtomicDeleteRace();
    runGuardedUnexpiredCancelRace();

    int totalCancelWinsAfterExpiry = guardedMetrics[0] + sqlCasHijacks;
    int totalDoubleTerminal = guardedMetrics[1];
    int totalQtyDelta = guardedMetrics[2];
    check(totalCancelWinsAfterExpiry == 0, "cancelWinsAfterExpiry must be 0");
    check(totalDoubleTerminal == 0, "doubleTerminal must be 0");
    check(totalQtyDelta == 0, "qtyDelta must be 0");

    System.out.printf(
        "PASS L077_AuctionEscrowExpiryRaceTest baselineHijacks=%d/%d cancelWinsAfterExpiry=%d doubleTerminal=%d qtyDelta=%d%n",
        baselineHijacks, ROUNDS, totalCancelWinsAfterExpiry, totalDoubleTerminal, totalQtyDelta);
  }

  /** Reproduces unwired baseline AuctionEscrow.settle(cancel=true) hijacking expired lots. */
  private static int runBaselineExpiredCancelProbe() throws Exception {
    int baselineCancelWins = 0;
    int doubleTerminal = 0;
    int maxQtyDelta = 0;
    try (var fx = new IsolatedDb("l077-escrow-baseline-")) {
      for (int round = 0; round < ROUNDS; round++) {
        long uid = 80_000L + round;
        long expires = BASE_EXPIRES + round * 100L;
        long now = expires + (round % 2);
        long oid = registerMaterialLot(fx, round, uid, LOT_QTY, expires);

        RoundStats stats = runCancelVsExpireRound(fx.db, oid, now, false);
        assertCleanErrors(stats, "Baseline round " + round);
        int terminalCount = stats.cancelWins() + stats.expireWins();
        if (terminalCount != 1) {
          doubleTerminal++;
        }
        baselineCancelWins += stats.cancelWins();
        int delta = Math.abs(totalQtyForUid(fx, uid) - LOT_QTY);
        maxQtyDelta = Math.max(maxQtyDelta, delta);
        fx.assertJournalBalanced();
      }
    }
    check(doubleTerminal == 0, "Baseline doubleTerminal must be 0");
    check(maxQtyDelta == 0, "Baseline qtyDelta must be 0");
    System.out.printf(
        "PROBE [Baseline Unwired] rounds=%d baselineCancelWinsAfterExpiry=%d/%d doubleTerminal=%d qtyDelta=%d%n",
        ROUNDS, baselineCancelWins, ROUNDS, doubleTerminal, maxQtyDelta);
    return baselineCancelWins;
  }

  /** Verifies guarded 32-thread race at/after expires holds cancelWinsAfterExpiry == 0. */
  private static int[] runGuardedExpiredCancelRace() throws Exception {
    int cancelWinsAfterExpiry = 0;
    int doubleTerminal = 0;
    int maxQtyDelta = 0;
    try (var fx = new IsolatedDb("l077-escrow-guarded-")) {
      for (int round = 0; round < ROUNDS; round++) {
        long uid = 81_000L + round;
        long expires = BASE_EXPIRES + round * 100L;
        long now = expires + (round % 2);
        long oid = registerMaterialLot(fx, round, uid, LOT_QTY, expires);

        RoundStats stats = runCancelVsExpireRound(fx.db, oid, now, true);
        assertCleanErrors(stats, "Guarded round " + round);
        cancelWinsAfterExpiry += stats.cancelWins();
        if (stats.cancelWins() + stats.expireWins() != 1) {
          doubleTerminal++;
        }
        check(stats.cancelWins() == 0, "Guarded cancel hijacked expired lot in round " + round);
        check(stats.expireWins() == 1, "expireListings must settle once in round " + round);
        check(fx.scalar("SELECT count(*) FROM p9_trades WHERE oid=?", oid) == 0L, "p9_trades cleared");
        check(fx.scalar("SELECT count(*) FROM economy_auction_escrow WHERE oid=?", oid) == 0L, "escrow cleared");
        check(
            fx.scalar(
                    "SELECT count(*) FROM p4_mail_delivery WHERE owner=? AND source_key=?",
                    SELLER_ID,
                    "auction:material-expire:" + oid)
                == 1L,
            "EXPIRED mail missing for oid=" + oid);
        int delta = Math.abs(totalQtyForUid(fx, uid) - LOT_QTY);
        maxQtyDelta = Math.max(maxQtyDelta, delta);
        check(delta == 0, "Item conservation violated in guarded round " + round);
        fx.assertJournalBalanced();
      }
    }
    System.out.printf(
        "PASS [Guarded 32T Expired] rounds=%d cancelWinsAfterExpiry=%d doubleTerminal=%d qtyDelta=%d%n",
        ROUNDS, cancelWinsAfterExpiry, doubleTerminal, maxQtyDelta);
    return new int[] {cancelWinsAfterExpiry, doubleTerminal, maxQtyDelta};
  }

  /** Verifies SQL-level AND expires > ? delete guard directly under 32-thread contention. */
  private static int runGuardedSqlAtomicDeleteRace() throws Exception {
    int sqlCancelWins = 0;
    try (var fx = new IsolatedDb("l077-escrow-sqlcas-")) {
      for (int round = 0; round < ROUNDS; round++) {
        long uid = 82_000L + round;
        long expires = BASE_EXPIRES + round * 100L;
        long now = expires + (round % 2);
        long oid = registerMaterialLot(fx, round, uid, LOT_QTY, expires);

        RoundStats stats =
            runBarrierRound(
                idx -> {
                  if (idx < HALF_THREADS) {
                    return TradeModels.runImmediate(
                        fx.db,
                        conn ->
                            L077_AuctionEscrowExpiryGuard.tryDeleteUnexpiredEscrowRows(
                                conn, oid, LOT_QTY, now));
                  }
                  return AuctionEscrow.expireListings(fx.db, now, 10) > 0;
                });
        assertCleanErrors(stats, "SQL-CAS round " + round);
        sqlCancelWins += stats.cancelWins();
        check(stats.cancelWins() == 0, "SQL expires>? delete must reject expired lot");
        check(stats.expireWins() == 1, "expireListings must win SQL-CAS round " + round);
        check(totalQtyForUid(fx, uid) == LOT_QTY, "SQL-CAS item conservation violated");
        fx.assertJournalBalanced();
      }
    }
    System.out.printf("PASS [Guarded SQL CAS] rounds=%d sqlCancelWinsAfterExpiry=%d%n", ROUNDS, sqlCancelWins);
    return sqlCancelWins;
  }

  /** Verifies unexpired window (now < expires) allows exactly 1 cancel under 32-thread race. */
  private static void runGuardedUnexpiredCancelRace() throws Exception {
    try (var fx = new IsolatedDb("l077-escrow-unexpired-")) {
      for (int round = 0; round < 3; round++) {
        long uid = 83_001L + round;
        long expires = BASE_EXPIRES + round * 100L;
        long oid = registerMaterialLot(fx, round, uid, LOT_QTY, expires);
        RoundStats res = runBarrierRound(idx -> guardedCancel(fx.db, SELLER_ID, oid, expires - 1L));
        assertCleanErrors(res, "Unexpired cancel round " + round);
        int wins = res.cancelWins() + res.expireWins();
        check(wins == 1, "Unexpired cancel must succeed exactly once, got " + wins);
        check(fx.scalar("SELECT count(*) FROM p9_trades WHERE oid=?", oid) == 0L, "p9_trades cleared");
        check(fx.scalar("SELECT count(*) FROM economy_auction_escrow WHERE oid=?", oid) == 0L, "escrow cleared");
        check(totalQtyForUid(fx, uid) == LOT_QTY, "Unexpired cancel qty conserved");
        fx.assertJournalBalanced();
      }
    }
    System.out.println("PASS [Guarded Unexpired] rounds=3 wins=1/round qtyDelta=0");
  }

  private static RoundStats runCancelVsExpireRound(Database db, long oid, long now, boolean guarded)
      throws Exception {
    return runBarrierRound(
        idx -> {
          if (idx < HALF_THREADS) {
            if (guarded) {
              return guardedCancel(db, SELLER_ID, oid, now);
            }
            return TradeModels.runImmediate(
                    db, conn -> AuctionEscrow.settle(conn, SELLER_ID, oid, LOT_QTY, now, true))
                > 0;
          }
          return AuctionEscrow.expireListings(db, now, 10) > 0;
        });
  }

  /** Simulates the wired L167 + L375-376 guard before delegating unexpired cancel to AuctionEscrow. */
  private static boolean guardedCancel(Database db, long sellerId, long oid, long now) throws Exception {
    return TradeModels.runImmediate(
        db,
        conn -> {
          long expires = readEscrowExpires(conn, oid);
          L077_AuctionEscrowExpiryGuard.assertCancelableBeforeExpiry(now, expires);
          return AuctionEscrow.settle(conn, sellerId, oid, LOT_QTY, now, true) > 0;
        });
  }

  private static long readEscrowExpires(Connection conn, long oid) throws SQLException {
    String sql =
        "SELECT e.expires FROM economy_auction_escrow e "
            + "JOIN p9_trades t ON t.oid=e.oid AND t.qty=e.qty AND t.expires=e.expires WHERE e.oid=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, oid);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          throw new IllegalArgumentException("Invalid or expired player listing");
        }
        return rs.getLong(1);
      }
    }
  }

  private static long registerMaterialLot(
      IsolatedDb fx, int slot, long uid, int qty, long expires) throws Exception {
    long rowId = fx.insertMaterial(SELLER_ID, slot, uid, qty);
    TradeModels.runImmediate(
        fx.db, conn -> AuctionEscrow.register(conn, SELLER_ID, rowId, qty, 500L, expires));
    return fx.scalar("SELECT oid FROM economy_auction_escrow WHERE item_uid=?", uid);
  }

  private static int totalQtyForUid(IsolatedDb fx, long uid) throws SQLException {
    long lo = uid & 0xFFFFFFFFL;
    long hi = uid >>> 32;
    long invQty =
        fx.scalar(
            "SELECT coalesce(sum(stack_count),0) FROM character_inventory "
                + "WHERE item_serial=? AND item_serial_hi=?",
            lo,
            hi);
    long escrowQty =
        fx.scalar("SELECT coalesce(sum(qty),0) FROM economy_auction_escrow WHERE item_uid=?", uid);
    long mailQty = 0L;
    if (fx.scalar("SELECT count(*) FROM sqlite_master WHERE type='table' AND name='mail_attachments'") > 0L) {
      mailQty =
          fx.scalar(
              "SELECT coalesce(sum(stack_count),0) FROM mail_attachments "
                  + "WHERE item_uid=? AND state='HELD'",
              uid);
    }
    return Math.toIntExact(invQty + escrowQty + mailQty);
  }

  @FunctionalInterface
  private interface WorkerOp {
    boolean run(int threadIdx) throws Exception;
  }

  private static RoundStats runBarrierRound(WorkerOp op) throws Exception {
    ExecutorService pool = Executors.newFixedThreadPool(THREADS);
    CyclicBarrier barrier = new CyclicBarrier(THREADS);
    AtomicInteger[] counters = {
      new AtomicInteger(),
      new AtomicInteger(),
      new AtomicInteger(),
      new AtomicInteger(),
      new AtomicInteger()
    };
    try {
      List<Callable<Void>> jobs = new ArrayList<>(THREADS);
      for (int i = 0; i < THREADS; i++) {
        final int idx = i;
        jobs.add(() -> runWorker(barrier, op, idx, counters));
      }
      for (Future<Void> future : pool.invokeAll(jobs)) {
        future.get();
      }
      return new RoundStats(
          counters[0].get(),
          counters[1].get(),
          counters[2].get(),
          counters[3].get(),
          counters[4].get());
    } finally {
      pool.shutdownNow();
    }
  }

  private static Void runWorker(
      CyclicBarrier barrier, WorkerOp op, int idx, AtomicInteger[] counters) throws Exception {
    barrier.await();
    try {
      if (op.run(idx)) {
        counters[idx < HALF_THREADS ? 0 : 1].incrementAndGet();
      }
    } catch (IllegalArgumentException | BusinessRejectionException expected) {
      counters[2].incrementAndGet();
    } catch (SQLException sqlEx) {
      counters[isBusy(sqlEx) ? 3 : 4].incrementAndGet();
    } catch (Exception other) {
      counters[4].incrementAndGet();
    }
    return null;
  }

  private static boolean isBusy(SQLException sqlEx) {
    int code = sqlEx.getErrorCode();
    if (code == 5 || code == 6) {
      return true;
    }
    String msg = sqlEx.getMessage();
    return msg != null && (msg.contains("SQLITE_BUSY") || msg.contains("database is locked"));
  }

  private static void assertCleanErrors(RoundStats stats, String label) {
    check(stats.busyErrors() == 0, label + " hit SQLITE_BUSY=" + stats.busyErrors());
    check(stats.unexpectedErrors() == 0, label + " unexpectedErrors=" + stats.unexpectedErrors());
  }

  private static void check(boolean ok, String label) {
    if (!ok) {
      throw new AssertionError("L077_AuctionEscrowExpiryRaceTest failed: " + label);
    }
  }

  private static final class IsolatedDb implements AutoCloseable {
    final Path dir;
    final Path dbPath;
    final Database db;

    IsolatedDb(String prefix) throws Exception {
      dir = Files.createTempDirectory(prefix);
      dbPath = dir.resolve("l077.db");
      db = new Database(dbPath.toString());
      seedSchema();
    }

    private void seedSchema() throws SQLException {
      seedCoreTables();
      seedMailTables();
    }

    private void seedCoreTables() throws SQLException {
      exec(
          "CREATE TABLE game_character("
              + "id INTEGER PRIMARY KEY, name TEXT, account_id INTEGER NOT NULL,"
              + " gold INTEGER NOT NULL, dia INTEGER NOT NULL, delete_at TEXT, updated_at TEXT)");
      exec(
          "INSERT INTO game_character(id,name,account_id,gold,dia) VALUES"
              + " (1,'Seller',101,1000000,10000),(2,'Buyer',102,1000000,10000)");
      exec(
          """
          CREATE TABLE character_inventory (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            character_id INTEGER REFERENCES game_character(id),
            slot_key INTEGER NOT NULL, slot_index INTEGER NOT NULL,
            item_serial INTEGER NOT NULL, item_serial_hi INTEGER NOT NULL DEFAULT 0,
            item_id TEXT NOT NULL, item_row_id INTEGER,
            grade TEXT NOT NULL DEFAULT 'MIDDLE', durability REAL NOT NULL DEFAULT 80.25,
            stack_count INTEGER NOT NULL, equipped INTEGER NOT NULL DEFAULT 0,
            tab INTEGER NOT NULL, enhance_level INTEGER NOT NULL DEFAULT 0,
            expire_time TEXT, option_choice TEXT
          )
          """);
      exec(
          """
          CREATE TABLE ItemInfo(
            row_id INTEGER PRIMARY KEY, Id TEXT NOT NULL, InventoryTab TEXT,
            BindType TEXT DEFAULT 'NONE', MarketCategory TEXT DEFAULT '050200',
            ItemLevel INTEGER DEFAULT 30, Grade TEXT DEFAULT 'MIDDLE',
            MaxStackCount INTEGER DEFAULT 9999, MaxPossessionLimit INTEGER DEFAULT 29997
          )
          """);
      exec("INSERT INTO ItemInfo(row_id,Id,InventoryTab) VALUES (1,'" + MATERIAL + "','MATERIAL_TAB')");
      exec(
          """
          CREATE TABLE p9_trades (
            oid INTEGER PRIMARY KEY AUTOINCREMENT,
            owner INTEGER NOT NULL, item TEXT NOT NULL,
            qty INTEGER NOT NULL, price INTEGER NOT NULL, expires INTEGER NOT NULL
          )
          """);
    }

    private void seedMailTables() throws SQLException {
      exec(
          """
          CREATE TABLE track2_mail (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            owner INTEGER NOT NULL REFERENCES game_character(id) ON DELETE CASCADE,
            milestone INTEGER NOT NULL, title TEXT NOT NULL, message TEXT NOT NULL,
            sent_at INTEGER NOT NULL, gold INTEGER NOT NULL CHECK(gold>=0),
            item TEXT NOT NULL, quantity INTEGER NOT NULL CHECK(quantity>=0),
            is_read INTEGER NOT NULL DEFAULT 0, claimed INTEGER NOT NULL DEFAULT 0,
            deleted INTEGER NOT NULL DEFAULT 0, UNIQUE(owner,milestone)
          )
          """);
      exec(
          """
          CREATE TABLE p4_mail_delivery (
            owner INTEGER NOT NULL REFERENCES game_character(id) ON DELETE CASCADE,
            source_key TEXT NOT NULL,
            mail_id INTEGER NOT NULL UNIQUE REFERENCES track2_mail(id) ON DELETE CASCADE,
            PRIMARY KEY(owner,source_key)
          )
          """);
    }

    long insertMaterial(long owner, int slot, long uid, int qty) throws SQLException {
      String sql =
          """
          INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,item_serial_hi,
            item_id,item_row_id,grade,durability,stack_count,equipped,tab)
          VALUES(?,?,?,?,?, ?,1,'MIDDLE',80.25,?,0,3) RETURNING id
          """;
      try (Connection conn = db.open();
          PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setLong(1, owner);
        ps.setLong(2, SlotKey.of(slot));
        ps.setInt(3, slot);
        ps.setLong(4, uid & 0xFFFFFFFFL);
        ps.setLong(5, uid >>> 32);
        ps.setString(6, MATERIAL);
        ps.setInt(7, qty);
        try (ResultSet rs = ps.executeQuery()) {
          rs.next();
          return rs.getLong(1);
        }
      }
    }

    void exec(String sql) throws SQLException {
      try (Connection conn = db.open();
          Statement st = conn.createStatement()) {
        st.execute(sql);
      }
    }

    long scalar(String sql, Object... args) throws SQLException {
      try (Connection conn = db.open();
          PreparedStatement ps = conn.prepareStatement(sql)) {
        for (int i = 0; i < args.length; i++) {
          ps.setObject(i + 1, args[i]);
        }
        try (ResultSet rs = ps.executeQuery()) {
          return rs.next() ? rs.getLong(1) : 0L;
        }
      }
    }

    void assertJournalBalanced() throws SQLException {
      long unbalanced =
          scalar(
              """
              SELECT count(*) FROM (
                SELECT tx_id, pair_no FROM economy_double_entry_journal
                GROUP BY tx_id, pair_no
                HAVING count(*) <> 2 OR sum(delta_amount) <> 0
              )
              """);
      check(unbalanced == 0L, "Double-entry ledger unbalanced: " + unbalanced);
    }

    @Override
    public void close() throws Exception {
      db.close();
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(Path.of(dbPath + "-wal"));
      Files.deleteIfExists(Path.of(dbPath + "-shm"));
      Files.deleteIfExists(dir);
    }
  }
}
