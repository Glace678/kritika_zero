// 【模块职责】端到端对照验证 7 个既有 L093 守卫胶囊与 L093_WiringBridgeGuard 在 c76e293b7 上的基线复现与接入归零行为。
// 【上游入口与下游输出】独立 main 入口运行于隔离临时 SQLite 库，逐项打印 6 项缺陷的“基线复现 -> 胶囊拦截归零”双对照断言结果。
// 【线程模型与不变量】所有测试在独立临时目录执行并在 finally 清理；绝不修改存量数据库或配置，静态状态均在 finally 复原。
// 【修改后的验证入口】先运行 python3 server-source/build.py，再用 javac --release 21 编译并运行本类确认退出码为 0。

package org.jfzr.loadlab;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Savepoint;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.SaveGuardianService;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.data.dao.RewardInventory;
import org.jfzr.data.dao.TransactionRollback;
import org.jfzr.economy.MailService;
import org.jfzr.economy.TradeModels.RecoveryReport;
import org.jfzr.economy.TradeTransactionService;
import org.jfzr.feature.P12SocialService;
import org.jfzr.feature.P12SocialService.TradeEscrowState;
import org.jfzr.feature.P12StockSaveBridge;
import org.jfzr.feature.P12WaveHandlers;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.feature.Phase9Auction;
import org.jfzr.feature.Phase9Auction.ExpiryReport;
import org.jfzr.feature.Phase9Endgame;
import org.jfzr.feature.Phase9GameplayRouter;
import org.jfzr.feature.WriteTxn;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.redteam.guards.L093_P12TradeEscrowGuard;
import org.jfzr.redteam.guards.L093_P12TradeEscrowGuard.EscrowMemorySnapshot;
import org.jfzr.redteam.guards.L093_P12TradeEscrowGuard.ReconciliationReport;
import org.jfzr.redteam.guards.L093_PostCommitTelemetryIsolationGuard;
import org.jfzr.redteam.guards.L093_RecoveryAndExpiryGuard;
import org.jfzr.redteam.guards.L093_RecoveryAndExpiryGuard.AuditedExpiryResult;
import org.jfzr.redteam.guards.L093_RecoveryAndExpiryGuard.AuditedRecoveryResult;
import org.jfzr.redteam.guards.L093_RecoveryAndExpiryGuard.DisconnectCleanupResult;
import org.jfzr.redteam.guards.L093_SaveGuardianAutopsyGuard;
import org.jfzr.redteam.guards.L093_SaveGuardianAutopsyGuard.AutopsyResult;
import org.jfzr.redteam.guards.L093_SavepointAutoCommitGuard;
import org.jfzr.redteam.guards.L093_StockUidSequenceGuard;
import org.jfzr.redteam.guards.L093_TxnRollbackGuard;
import org.jfzr.redteam.guards.L093_WiringBridgeGuard;
import org.jfzr.redteam.guards.L093_WiringBridgeGuard.ExtendedEscrowSnapshot;
import org.jfzr.redteam.guards.L093_WiringBridgeGuard.PersistentFaultCommitOutcome;
import org.jfzr.redteam.guards.L093_WiringBridgeGuard.RollbackOutcome;
import org.jfzr.redteam.guards.L093_WiringBridgeGuard.SafeCallbackWriteTxn;
import org.jfzr.session.Session;

/**
 * End-to-end wiring verification suite for all 7 existing {@code L093_*Guard} capsules plus {@link
 * L093_WiringBridgeGuard} against {@code c76e293b7} production contracts.
 */
public final class L093_GuardWiringVerificationTest {
  private static final int SQLITE_BUSY = 5;
  private static final int SQLITE_IOERR = 10;
  private static final long FIXED_EPOCH_SEC = 1_720_000_000L;
  private static final int OP_MARKET_BUY = 0x3356;
  private static final int CHAR_A = 93901;
  private static final int CHAR_B = 93902;
  private static final String NAME_A = "L093VerifyA";
  private static final String NAME_B = "L093VerifyB";

  private static int totalAssertions;

  private L093_GuardWiringVerificationTest() {}

  public static void main(String[] args) throws Exception {
    Path root = Files.createTempDirectory("l093-wiring-verify-");
    String prevCooldown = System.getProperty(TradeTransactionService.CONFIRM_COOLDOWN_MS_PROP);
    try {
      verifyDefect1WriteTxnAndRollbackBridge(root);
      verifyDefect2MarketSavepointAutoCommit(root);
      verifyDefect3RecoveryAndExpirySwallow(root);
      verifyDefect4StockUidSequenceDrift(root);
      verifyDefect5PostCommitSplitTelemetry(root);
      verifyDefect6P12PersistentIoTearAndAutopsy(root);
      System.out.println(
          "L093_GUARD_WIRING_VERIFICATION_ALL_PASSED (6/6 defects verified, assertions="
              + totalAssertions
              + ")");
    } finally {
      L093_PostCommitTelemetryIsolationGuard.resetForTest();
      L093_WiringBridgeGuard.clearAllPersistentIoOrphansForTest();
      restoreSystemProperty(TradeTransactionService.CONFIRM_COOLDOWN_MS_PROP, prevCooldown);
      deleteRecursively(root);
    }
  }

  // =========================================================================
  // Defect 1: WriteTxn zombie transaction + onRollback callbacks + TransactionRollback trap
  // =========================================================================
  private static void verifyDefect1WriteTxnAndRollbackBridge(Path root) throws Exception {
    Path dbPath = root.resolve("d1_writetxn.db");
    try (Database db = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
      exec(db, "CREATE TABLE t_d1 (id INTEGER PRIMARY KEY, val TEXT)");

      // --- Baseline C1: WriteTxn clears active=false in finally even when ROLLBACK fails ---
      boolean baselineNestedFailed;
      boolean baselineTxStillOpen;
      int baselineCallbackCount;
      try (Connection raw = db.open()) {
        AtomicInteger callbackHits = new AtomicInteger();
        Connection busyRollbackConn =
            wrapRollbackFault(raw, new AtomicInteger(1), SQLITE_BUSY, "SQLITE_BUSY: rollback locked");
        WriteTxn tx = new WriteTxn(busyRollbackConn);
        check(
            WriteTxn.onRollback(c -> callbackHits.incrementAndGet()),
            "Baseline WriteTxn.onRollback must register on active tx");
        boolean rollbackThrew = false;
        try {
          tx.rollback();
        } catch (SQLException expected) {
          rollbackThrew = true;
        }
        check(rollbackThrew, "Baseline WriteTxn.rollback must throw on injected SQLITE_BUSY");
        baselineTxStillOpen = L093_TxnRollbackGuard.isTransactionActive(raw);
        baselineCallbackCount = callbackHits.get();
        baselineNestedFailed = false;
        try {
          new WriteTxn(raw);
        } catch (SQLException expected) {
          baselineNestedFailed =
              expected.getMessage() != null
                  && expected.getMessage().contains("cannot start a transaction within a transaction");
        }
        // Clean up raw tx before closing.
        try (Statement st = raw.createStatement()) {
          st.execute("ROLLBACK");
        }
      }
      check(baselineTxStillOpen && baselineNestedFailed && baselineCallbackCount == 0,
          "Baseline C1 must reproduce zombie open tx and nested BEGIN failure");

      // --- Baseline C2: TransactionRollback.connection fails on autoCommit=true raw tx ---
      boolean baselineAutoCommitTrapped;
      boolean baselineC2TxOpen;
      try (Connection raw = db.open()) {
        try (Statement st = raw.createStatement()) {
          st.execute("BEGIN IMMEDIATE");
        }
        SQLException primary = new SQLException("primary domain failure");
        TransactionRollback.connection(raw, primary);
        baselineAutoCommitTrapped =
            primary.getSuppressed().length == 1
                && primary.getSuppressed()[0].getMessage() != null
                && primary.getSuppressed()[0].getMessage().contains("auto-commit");
        baselineC2TxOpen = L093_TxnRollbackGuard.isTransactionActive(raw);
        try (Statement st = raw.createStatement()) {
          st.execute("ROLLBACK");
        }
      }
      check(baselineAutoCommitTrapped && baselineC2TxOpen,
          "Baseline C2 must reproduce auto-commit trap leaving SQLite tx open");

      // --- Guarded C1a: Transient SQLITE_BUSY retries, restores autoCommit, fires onRollback ---
      try (Connection raw = db.open()) {
        AtomicInteger callbackHits = new AtomicInteger();
        Connection transientBusy =
            wrapRollbackFault(raw, new AtomicInteger(1), SQLITE_BUSY, "SQLITE_BUSY: transient");
        SafeCallbackWriteTxn guardedTx = new SafeCallbackWriteTxn(transientBusy, 3, 2L);
        check(
            SafeCallbackWriteTxn.onRollback(
                c -> {
                  check(!c.isClosed() && c.getAutoCommit(), "onRollback must see open autoCommit=true conn");
                  callbackHits.incrementAndGet();
                }),
            "Guarded SafeCallbackWriteTxn.onRollback must register");
        // Simulate autoCommit drift prior to rollback.
        Savepoint sp = raw.setSavepoint("d1_drift");
        raw.releaseSavepoint(sp);
        check(!raw.getAutoCommit(), "Simulated savepoint must flip autoCommit=false");
        guardedTx.rollback();
        RollbackOutcome outcome = guardedTx.lastRollbackOutcome();
        check(outcome != null && outcome.rolledBack() && !outcome.connectionPoisoned(),
            "Guarded transient SQLITE_BUSY must succeed on retry");
        check(outcome.callbacksExecuted() == 1 && callbackHits.get() == 1,
            "Guarded rollback must run WriteTxn.onRollback callback once after ROLLBACK succeeds");
        check(!L093_TxnRollbackGuard.isTransactionActive(raw),
            "Guarded rollback must leave zero active transaction");
        check(raw.getAutoCommit(), "Guarded rollback must restore drifted autoCommit=true");
        // Verify connection is reusable for a new WriteTxn.
        try (SafeCallbackWriteTxn nextTx = new SafeCallbackWriteTxn(raw)) {
          nextTx.commit();
        }
      }

      // --- Guarded C1b: Persistent SQLITE_IOERR poison-closes conn & skips onRollback callbacks ---
      try (Connection raw = db.open()) {
        AtomicInteger callbackHits = new AtomicInteger();
        Connection persistentIoErr =
            wrapRollbackFault(raw, new AtomicInteger(10), SQLITE_IOERR, "SQLITE_IOERR: disk dead");
        SafeCallbackWriteTxn guardedTx = new SafeCallbackWriteTxn(persistentIoErr, 2, 1L);
        SafeCallbackWriteTxn.onRollback(c -> callbackHits.incrementAndGet());
        boolean threw = false;
        try {
          guardedTx.rollback();
        } catch (SQLException expected) {
          threw = true;
        }
        check(threw, "Guarded persistent SQLITE_IOERR must propagate SQLException");
        check(guardedTx.isPoisoned() && raw.isClosed(),
            "Guarded persistent SQLITE_IOERR must poison-close connection");
        RollbackOutcome outcome = guardedTx.lastRollbackOutcome();
        check(outcome != null && outcome.callbacksExecuted() == 0 && outcome.callbacksReleasedWithoutRun(),
            "Poison-closed rollback must release onRollback callbacks without invoking them");
        check(callbackHits.get() == 0, "Callback must never run on poison-closed connection");
      }

      // --- Guarded C2: rollbackQuietly handles Error + autoCommit=true raw tx cleanly ---
      try (Connection raw = db.open()) {
        try (Statement st = raw.createStatement()) {
          st.execute("BEGIN IMMEDIATE");
        }
        AssertionError primaryError = new AssertionError("fatal invariant error");
        boolean ok = L093_TxnRollbackGuard.rollbackQuietly(raw, primaryError);
        check(ok, "rollbackQuietly must succeed on autoCommit=true raw tx");
        check(!L093_TxnRollbackGuard.isTransactionActive(raw),
            "rollbackQuietly must close active native transaction");
        check(primaryError.getSuppressed().length == 0,
            "rollbackQuietly must add zero spurious auto-commit suppressed exceptions");
      }
    }
    System.out.println(
        "[PASS] Defect 1 (ReproC1/C2 + WriteTxn.onRollback): "
            + "Baseline(zombieTx=true, autoCommitTrap=true) -> "
            + "Guarded(retryOk+callback=1, ioErrPoisonClose+callbackSkipped=true, errorSafeRollback=true)");
  }

  // =========================================================================
  // Defect 2: Phase9MarketActivities savepoint autoCommit=false leak (ReproB)
  // =========================================================================
  private static void verifyDefect2MarketSavepointAutoCommit(Path root) throws Exception {
    Path dbPath = root.resolve("d2_savepoint.db");
    try (Database db = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
      exec(db, "CREATE TABLE t_d2 (id INTEGER PRIMARY KEY, item TEXT)");

      // --- Baseline ReproB: JDBC setSavepoint inside WriteTxn leaks autoCommit=false ---
      boolean baseBefore;
      boolean baseAfterSp;
      boolean baseAfterCommit;
      try (Connection conn = db.open()) {
        baseBefore = conn.getAutoCommit();
        try (WriteTxn tx = new WriteTxn(conn)) {
          Savepoint sp = conn.setSavepoint("p9_mkt_inv");
          baseAfterSp = conn.getAutoCommit();
          try (Statement st = conn.createStatement()) {
            st.execute("INSERT INTO t_d2 VALUES(1, 'Sword')");
          }
          conn.rollback(sp);
          conn.releaseSavepoint(sp);
          tx.commit();
        }
        baseAfterCommit = conn.getAutoCommit();
      }
      check(baseBefore && !baseAfterSp && !baseAfterCommit,
          "Baseline ReproB must reproduce autoCommit drift true -> false -> false");

      // --- Guarded ReproB: raw SQL savepoint + WriteTxn exit restore keeps autoCommit=true ---
      boolean guardBefore;
      boolean guardAfterSp;
      boolean guardAfterCommit;
      try (Connection conn = db.open()) {
        guardBefore = conn.getAutoCommit();
        try (SafeCallbackWriteTxn tx = new SafeCallbackWriteTxn(conn)) {
          boolean fullRolledBack =
              !L093_SavepointAutoCommitGuard.runInRawSavepoint(
                  conn,
                  "p9_mkt_inv",
                  () -> {
                    try (Statement st = conn.createStatement()) {
                      st.execute("INSERT INTO t_d2 VALUES(2, 'RolledBackItem')");
                    }
                    throw new RewardInventory.Full();
                  },
                  RewardInventory.Full.class);
          check(fullRolledBack, "Raw savepoint must catch RewardInventory.Full and return false");
          boolean bridgeRolledBack =
              !L093_SavepointAutoCommitGuard.runInRawSavepoint(
                  conn,
                  "p9_mkt_bridge",
                  () -> {
                    try (Statement st = conn.createStatement()) {
                      st.execute("INSERT INTO t_d2 VALUES(3, 'BridgeFullItem')");
                    }
                    throw new IllegalArgumentException("INVENTORY_FULL: tab full");
                  },
                  L093_SavepointAutoCommitGuard::isInventoryFullBridgeException);
          check(bridgeRolledBack, "Raw savepoint must catch INVENTORY_FULL and return false");
          boolean granted =
              L093_SavepointAutoCommitGuard.runInRawSavepoint(
                  conn,
                  "p9_mkt_inv",
                  () -> {
                    try (Statement st = conn.createStatement()) {
                      st.execute("INSERT INTO t_d2 VALUES(4, 'DeliveredItem')");
                    }
                  },
                  RewardInventory.Full.class);
          check(granted, "Raw savepoint must return true on normal delivery");
          guardAfterSp = conn.getAutoCommit();
          tx.commit();
        }
        guardAfterCommit = conn.getAutoCommit();
      }
      check(guardBefore && guardAfterSp && guardAfterCommit,
          "Guarded ReproB must keep autoCommit=true before, during, and after commit");
      check(scalar(db, "SELECT COUNT(*) FROM t_d2") == 1L,
          "Only committed item id=4 must persist in t_d2");
    }
    System.out.println(
        "[PASS] Defect 2 (ReproB Phase9MarketActivities savepoint): "
            + "Baseline(acBefore=true, acAfterSp=false, acAfterCommit=false) -> "
            + "Guarded(acBefore=true, acAfterSp=true, acAfterCommit=true, rowsConserved=1)");
  }

  // =========================================================================
  // Defect 3: TradeTransactionService & Phase9Auction recovery/expiry swallow (ReproD1/D2)
  // =========================================================================
  private static void verifyDefect3RecoveryAndExpirySwallow(Path root) throws Exception {
    Path dbPath = root.resolve("d3_recovery.db");
    try (Database db = openEconomyFixture(dbPath)) {
      // --- D1: Trade recovery ---
      var trade = new TradeTransactionService(db, Clock.systemUTC(), 0L);
      seedEquip(db, 1L, 0, 9101L);
      var session = trade.beginOpenTrade(1L, 2L, "Bob");
      trade.putItem(1L, session.tradeId(), 0, 0, 1, 9101L);
      exec(
          db,
          "CREATE TRIGGER tr_d3_trade_ioerr BEFORE UPDATE ON trade_sessions "
              + "WHEN OLD.trade_id='" + session.tradeId() + "' "
              + "BEGIN SELECT RAISE(ABORT, 'SQLITE_IOERR: trade recover fault'); END");

      RecoveryReport baseRecover = TradeTransactionService.recoverPendingEscrows(db);
      check(new RecoveryReport(0, 0, 0L, 0L).equals(baseRecover),
          "Baseline D1 must silently return all-zero RecoveryReport");
      check(scalar(db, "SELECT COUNT(*) FROM trade_escrow_items WHERE state='HELD'") == 1L,
          "Baseline D1 must leave 1 HELD item orphan");

      boolean strictTradeThrew = false;
      try {
        L093_RecoveryAndExpiryGuard.recoverPendingEscrowsStrict(db);
      } catch (IllegalStateException expected) {
        strictTradeThrew = true;
      }
      check(strictTradeThrew, "Guarded D1 strict recovery must throw on remaining orphan");

      DisconnectCleanupResult disc =
          L093_RecoveryAndExpiryGuard.cancelActiveTradeOnDisconnectTracked(db, 1L);
      check(disc.failed() && disc.failure() != null,
          "Guarded disconnect cleanup must track I/O failure instead of swallowing");

      exec(db, "DROP TRIGGER tr_d3_trade_ioerr");
      AuditedRecoveryResult recovered = L093_RecoveryAndExpiryGuard.recoverPendingEscrowsStrict(db);
      check(recovered.isClean() && recovered.report().itemsReturned() == 1,
          "Guarded D1 retry after fault clears must return 100% assets with 0 orphans");

      // --- D2: Auction expiry ---
      seedEquip(db, 1L, 1, 9201L);
      var listing = Phase9Auction.listItem(db, 1L, 0, 1, 1, 1000L, 0L, 1, FIXED_EPOCH_SEC);
      long expiredNow = listing.expiresAt() + 10L;
      exec(
          db,
          "CREATE TRIGGER tr_d3_auc_ioerr BEFORE UPDATE ON auction_listings "
              + "WHEN OLD.listing_id=" + listing.listingId() + " "
              + "BEGIN SELECT RAISE(ABORT, 'SQLITE_IOERR: auction expiry fault'); END");

      ExpiryReport baseExpiry = Phase9Auction.settleExpiredListings(db, expiredNow);
      check(new ExpiryReport(0, 0, 0L).equals(baseExpiry),
          "Baseline D2 must silently return all-zero ExpiryReport");
      check(scalar(db, "SELECT COUNT(*) FROM auction_listings WHERE status='ACTIVE'") == 1L,
          "Baseline D2 must leave 1 expired ACTIVE listing orphan");

      boolean strictAucThrew = false;
      try {
        L093_RecoveryAndExpiryGuard.settleExpiredListingsStrict(db, expiredNow);
      } catch (IllegalStateException expected) {
        strictAucThrew = true;
      }
      check(strictAucThrew, "Guarded D2 strict expiry must throw on remaining expired listing");

      exec(db, "DROP TRIGGER tr_d3_auc_ioerr");
      AuditedExpiryResult settled =
          L093_RecoveryAndExpiryGuard.settleExpiredListingsStrict(db, expiredNow);
      check(settled.isClean() && settled.report().expiredReturned() == 1,
          "Guarded D2 retry after fault clears must settle expired listing with 0 orphans");
    }
    System.out.println(
        "[PASS] Defect 3 (ReproD1/D2 Trade & Auction recovery/expiry): "
            + "Baseline(allZeroReport+orphans=1) -> "
            + "Guarded(strictThrowsOnFault=true, retryCleanOrphans=0, disconnectTracked=true)");
  }

  // =========================================================================
  // Defect 4: StockInventoryTransactions UID_SEQUENCE rollback drift (ReproE1)
  // =========================================================================
  private static void verifyDefect4StockUidSequenceDrift(Path root) throws Exception {
    Path dbPath = root.resolve("d4_uid_drift.db");
    Class<?> stockClass = Class.forName("org.jfzr.feature.StockInventoryTransactions");
    Field seqField = stockClass.getDeclaredField("UID_SEQUENCE");
    seqField.setAccessible(true);
    AtomicLong staticSeq = (AtomicLong) seqField.get(null);
    Method grantMethod =
        stockClass.getDeclaredMethod(
            "grantInventoryItemWithSlotInTx",
            Connection.class,
            int.class,
            String.class,
            long.class,
            String.class,
            int.class,
            int.class,
            int.class);
    grantMethod.setAccessible(true);

    long savedSeq = staticSeq.getAndSet(0L);
    try (Database db = openStockP12Fixture(dbPath)) {
      P12WaveStateDao dao = new P12WaveStateDao(db);

      // --- Baseline E1: rolled-back tx still advances static UID_SEQUENCE 0 -> 1 ---
      boolean baseThrew = false;
      try {
        dao.runAtomic(
            true,
            conn -> {
              invokeReflectGrant(grantMethod, conn, CHAR_A, "Equip_Blade_01", 10L);
              throw new SQLException("injected mid-tx SQLITE_IOERR", "HY000", SQLITE_IOERR);
            });
      } catch (IllegalStateException expected) {
        baseThrew = true;
      }
      check(baseThrew, "Baseline E1 must fail with IllegalStateException");
      check(scalar(db, "SELECT COUNT(*) FROM character_inventory") == 0L,
          "Baseline E1 inventory must roll back to 0");
      check(staticSeq.get() == 1L, "Baseline E1 must reproduce UID_SEQUENCE drift 0 -> 1");

      // --- Guarded E1: L093_StockUidSequenceGuard zero drift on rollback, monotonic on commit ---
      L093_StockUidSequenceGuard guard = new L093_StockUidSequenceGuard(0L);
      boolean guardRollbackThrew = false;
      try {
        dao.runAtomic(
            true,
            conn -> {
              try (L093_StockUidSequenceGuard.Reservation uidTx = guard.beginTransaction()) {
                check(uidTx.isActive(), "UID reservation must be active inside tx");
                long uid1 = guard.reserveInCurrentTransaction(0L);
                long uid2 = guard.reserveInCurrentTransaction(0L);
                check(uid1 == 1L && uid2 == 2L, "Uncommitted reservations must be monotonic 1, 2");
                throw new SQLException("injected rollback SQLITE_IOERR", "HY000", SQLITE_IOERR);
              }
            });
      } catch (IllegalStateException expected) {
        guardRollbackThrew = true;
      }
      check(guardRollbackThrew, "Guarded E1 rollback must propagate SQLITE_IOERR");
      check(guard.committedSequence() == 0L,
          "Guarded E1 committedSequence must stay 0 after rollback (0 drift)");

      long[] allocated = new long[2];
      dao.runAtomic(
          true,
          conn -> {
            try (L093_StockUidSequenceGuard.Reservation uidTx = guard.beginTransaction()) {
              allocated[0] = guard.reserveInCurrentTransaction(0L);
              allocated[1] = guard.reserveInCurrentTransaction(0L);
              uidTx.commit();
              return null;
            }
          });
      check(allocated[0] == 1L && allocated[1] == 2L && guard.committedSequence() == 2L,
          "Guarded E1 commit must allocate 1, 2 and advance committedSequence to 2");
    } finally {
      staticSeq.set(savedSeq);
    }
    System.out.println(
        "[PASS] Defect 4 (ReproE1 StockInventoryTransactions UID_SEQUENCE): "
            + "Baseline(rollbackDrift=0->1) -> "
            + "Guarded(rollbackDrift=0->0, commitMonotonic=1,2)");
  }

  // =========================================================================
  // Defect 5: Post-commit split telemetry transaction drops S2C reply (ReproE2)
  // =========================================================================
  private static void verifyDefect5PostCommitSplitTelemetry(Path root) throws Exception {
    Path p9Dir = root.resolve("d5_p9");
    Files.createDirectories(p9Dir);
    Path dbPath = p9Dir.resolve("d5_split_tx.db");
    Clock clock = Clock.fixed(Instant.ofEpochSecond(FIXED_EPOCH_SEC), ZoneOffset.UTC);
    Properties props = new Properties();
    props.setProperty("singleplayer.rebalance.enabled", "true");
    SoloBalance balance = SoloBalance.from(props);

    try (Database db = new Database(dbPath.toString(), balance)) {
      Path sdb = Files.createDirectories(p9Dir.resolve("Common/Database"));
      Files.writeString(
          sdb.resolve("PlantInfo_CN.xml"),
          "<allm><Objects><item><Id value=\"Plant_Drogon_Egg\"/></item></Objects></allm>");
      db.applySchema();
      Phase9Endgame.install(db);
      long epoch = FIXED_EPOCH_SEC / 1800L;
      exec(db, "INSERT INTO account(id,login,password_hash) VALUES(10,'l093_d5','')");
      exec(
          db,
          "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold) "
              + "VALUES(1,10,0,'L093D5',1,60,1000000)");
      exec(db, "CREATE TABLE IF NOT EXISTS ItemInfo(row_id INTEGER PRIMARY KEY,Id TEXT)");
      exec(db, "INSERT INTO ItemInfo(Id) VALUES('Material_A')");
      exec(
          db,
          "INSERT INTO p9_market(oid,epoch,item,price,stock) VALUES(1001,"
              + epoch
              + ",'Material_A',200,10)");
      exec(
          db,
          "CREATE TRIGGER tr_d5_stats_ioerr BEFORE INSERT ON p9_wire_statistics "
              + "BEGIN SELECT RAISE(ABORT, 'SQLITE_IOERR: p9_wire_statistics fault'); END");

      Phase9Endgame game = new Phase9Endgame(db, 1L, p9Dir.toString(), clock);
      Packet buyReq = buildNativeRequest(OP_MARKET_BUY, new PacketWriter().u64(1001L).u16(1).toByteArray());

      // --- Baseline E2: Phase9GameplayRouter drops reply after market tx already committed ---
      Packet baseReply = null;
      Throwable baseCaught = null;
      try {
        baseReply = Phase9GameplayRouter.dispatch(game, buyReq, null, 1, 0L);
      } catch (Throwable t) {
        baseCaught = t;
      }
      check(baseCaught instanceof SQLException && baseReply == null,
          "Baseline E2 must throw SQLException and lose S2C reply");
      check(scalar(db, "SELECT gold FROM game_character WHERE id=1") == 999_800L,
          "Baseline E2 gold must already be committed on disk (999800)");

      // --- Guarded E2: L093_PostCommitTelemetryIsolationGuard isolates telemetry & delivers reply ---
      L093_PostCommitTelemetryIsolationGuard.resetForTest();
      game.buy(1001L, 1, UUID.randomUUID());
      Packet guardedReply =
          L093_PostCommitTelemetryIsolationGuard.guardPostCommit(
              "p9.observe.expansion",
              () -> new Packet(0x5380, new PacketWriter().u32(0).toByteArray()),
              () -> writeWireStats(db, 1L, OP_MARKET_BUY, true, FIXED_EPOCH_SEC));
      check(guardedReply != null && guardedReply.opcode() == 0x5380,
          "Guarded E2 must deliver S2C reply even when p9_wire_statistics fails");
      check(L093_PostCommitTelemetryIsolationGuard.failedTelemetryWrites() == 1L,
          "Guarded E2 must increment failedTelemetryWrites to 1");
      check(scalar(db, "SELECT gold FROM game_character WHERE id=1") == 999_600L,
          "Guarded E2 gold must be 999600 on disk");

      // Also verify P12 recordHit isolation + BusinessRejectionException pass-through.
      P12WaveStateDao p12Dao = new P12WaveStateDao(db);
      try (Connection conn = db.open()) {
        p12Dao.ensureSchema(conn);
      }
      exec(
          db,
          "CREATE TRIGGER tr_d5_p12_ioerr BEFORE INSERT ON p12_wave_audit_log "
              + "BEGIN SELECT RAISE(ABORT, 'SQLITE_IOERR: p12_wave_audit_log fault'); END");
      boolean p12Isolated =
          !L093_PostCommitTelemetryIsolationGuard.runBestEffort(
              "p12.recordHit",
              () -> p12Dao.recordHit(1, 1, "Market", OP_MARKET_BUY, 0x5380, 10));
      check(p12Isolated && L093_PostCommitTelemetryIsolationGuard.failedTelemetryWrites() == 2L,
          "Guarded P12 recordHit must isolate SQLITE_IOERR and increment failure counter to 2");

      boolean bizPropagated = false;
      try {
        L093_PostCommitTelemetryIsolationGuard.runBestEffort(
            "p12.business",
            () -> {
              throw new BusinessRejectionException("insufficient funds");
            });
      } catch (BusinessRejectionException expected) {
        bizPropagated = true;
      }
      check(bizPropagated && L093_PostCommitTelemetryIsolationGuard.failedTelemetryWrites() == 2L,
          "BusinessRejectionException must propagate untouched without incrementing counter");
    }
    System.out.println(
        "[PASS] Defect 5 (ReproE2 Phase9/P12 post-commit split telemetry): "
            + "Baseline(goldCommitted+reply=null) -> "
            + "Guarded(replyDelivered=true, failedTelemetryWrites=2, bizRejectionPassthrough=true)");
  }

  // =========================================================================
  // Defect 6: TradeSettlements cooldown gate + persistent I/O fault P12 tearing + Autopsy
  // =========================================================================
  private static void verifyDefect6P12PersistentIoTearAndAutopsy(Path root) throws Exception {
    System.setProperty(TradeTransactionService.CONFIRM_COOLDOWN_MS_PROP, "1000");
    Path baseDir = root.resolve("d6_baseline");
    Files.createDirectories(baseDir);
    Path baseDbPath = baseDir.resolve("p12_persistent_base.db");

    // --- Baseline ReproA (persistent I/O fault) + Cooldown Gate + ReproE3 ---
    try (Database db = openStockP12Fixture(baseDbPath)) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      String tradeId = driveTradeToEscrow(dao);

      // Verify c76e293b7 TradeSettlements cooldown gate rejects immediate first confirm!
      Map<String, Object> earlyConfirm =
          sendTradeOpOverrides(
              dao, CHAR_A, NAME_A, P12SocialService.OP_TRADE_FIRST_CONFIRM, u32Bytes(2));
      check(
          Integer.valueOf(1).equals(earlyConfirm.get("Result"))
              && earlyConfirm.get("CooldownMs") instanceof Long rem
              && rem > 0L,
          "c76e293b7 TradeSettlements cooldown gate must reject early confirm with CooldownMs>0: "
              + earlyConfirm);

      // Wait past MIN_CONFIRM_COOLDOWN_MS (1000ms) and send versioned first confirm (version=2).
      Thread.sleep(1_050L);
      Map<String, Object> firstConfirm =
          sendTradeOpOverrides(
              dao, CHAR_A, NAME_A, P12SocialService.OP_TRADE_FIRST_CONFIRM, u32Bytes(2));
      check(!Integer.valueOf(1).equals(firstConfirm.get("Result")),
          "Versioned first confirm after cooldown must succeed: " + firstConfirm);
      check("LOCKED".equals(dao.loadTradeEscrowState(tradeId)),
          "Trade must be LOCKED in DB after first confirm");

      // Install PERSISTENT SQLITE_IOERR on BOTH game_character AND p12_trade_escrow!
      exec(
          db,
          "CREATE TRIGGER tr_d6_char_ioerr BEFORE UPDATE ON game_character "
              + "BEGIN SELECT RAISE(ABORT, 'SQLITE_IOERR: persistent disk fault on game_character'); END");
      exec(
          db,
          "CREATE TRIGGER tr_d6_escrow_upd_ioerr BEFORE UPDATE ON p12_trade_escrow "
              + "BEGIN SELECT RAISE(ABORT, 'SQLITE_IOERR: persistent disk fault on p12_trade_escrow'); END");
      exec(
          db,
          "CREATE TRIGGER tr_d6_escrow_ins_ioerr BEFORE INSERT ON p12_trade_escrow "
              + "BEGIN SELECT RAISE(ABORT, 'SQLITE_IOERR: persistent disk fault on p12_trade_escrow'); END");

      // Send versioned second confirm (version bumped to 3 by firstConfirm).
      Map<String, Object> secondConfirm =
          sendTradeOpOverrides(
              dao, CHAR_B, NAME_B, P12SocialService.OP_TRADE_SECOND_CONFIRM, u32Bytes(3));
      exec(db, "DROP TRIGGER tr_d6_char_ioerr");
      exec(db, "DROP TRIGGER tr_d6_escrow_upd_ioerr");
      exec(db, "DROP TRIGGER tr_d6_escrow_ins_ioerr");

      check(Integer.valueOf(1).equals(secondConfirm.get("Result")),
          "Baseline second confirm under persistent I/O fault returns Result=1 (swallowed)");
      TradeEscrowState memA = P12SocialService.currentTrade(CHAR_A);
      TradeEscrowState memB = P12SocialService.currentTrade(CHAR_B);
      String dbState = dao.loadTradeEscrowState(tradeId);
      check(memA == null && memB == null && "LOCKED".equals(dbState),
          "Baseline persistent I/O fault must reproduce mem=null, db=LOCKED tear");

      ReconciliationReport tear = L093_P12TradeEscrowGuard.reconcile(baseDbPath, Map.of());
      check(!tear.consistent() && tear.dbOnlyActiveTradeIds().contains(tradeId + ":LOCKED"),
          "L093_P12TradeEscrowGuard.reconcile must detect DB-only LOCKED tear");

      // Baseline ReproE3: SaveGuardianService seals torn DB as healthy snapshot!
      SaveGuardianService guardian = new SaveGuardianService(baseDbPath, 2);
      try {
        Path manifest = guardian.snapshot();
        check(manifest != null && Files.isRegularFile(manifest),
            "Baseline ReproE3 SaveGuardianService.snapshot() seals torn DB");
        check(!guardian.recoverIfNeeded(),
            "Baseline ReproE3 SaveGuardianService.recoverIfNeeded() returns false");
      } finally {
        guardian.close();
      }
      AutopsyResult baseAutopsy = L093_SaveGuardianAutopsyGuard.inspect(baseDbPath, Set.of());
      check(baseAutopsy.physicallyHealthy() && !baseAutopsy.logicallyHealthy(),
          "L093_SaveGuardianAutopsyGuard must flag torn DB as physicallyHealthy=true, logicallyHealthy=false");
    }

    // --- Guarded ReproA + Persistent I/O Fault + Bridge Autopsy Gate ---
    L093_WiringBridgeGuard.clearAllPersistentIoOrphansForTest();
    Path guardDir = root.resolve("d6_guarded");
    Files.createDirectories(guardDir);
    Path guardDbPath = guardDir.resolve("p12_persistent_guard.db");
    try (Database db = openStockP12Fixture(guardDbPath)) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      String tradeId = "tr-l093-persist-guard-1";
      SimulatedP12Book book = new SimulatedP12Book();
      TradeEscrowState locked =
          new TradeEscrowState(
              tradeId, CHAR_A, CHAR_B, NAME_B, 100L, 0L, 50L, 0L, Set.of(), Set.of(), "LOCKED");
      book.put(locked, CHAR_A, 1000L, 3, "sha256:locked-hash-v3");
      persistTradeRow(dao, locked);

      // Install identical PERSISTENT SQLITE_IOERR on BOTH tables.
      exec(
          db,
          "CREATE TRIGGER tr_d6g_char_ioerr BEFORE UPDATE ON game_character "
              + "BEGIN SELECT RAISE(ABORT, 'SQLITE_IOERR: persistent disk fault on game_character'); END");
      exec(
          db,
          "CREATE TRIGGER tr_d6g_escrow_upd_ioerr BEFORE UPDATE ON p12_trade_escrow "
              + "BEGIN SELECT RAISE(ABORT, 'SQLITE_IOERR: persistent disk fault on p12_trade_escrow'); END");
      exec(
          db,
          "CREATE TRIGGER tr_d6g_escrow_ins_ioerr BEFORE INSERT ON p12_trade_escrow "
              + "BEGIN SELECT RAISE(ABORT, 'SQLITE_IOERR: persistent disk fault on p12_trade_escrow'); END");

      TradeEscrowState committed =
          new TradeEscrowState(
              tradeId, CHAR_A, CHAR_B, NAME_B, 50L, 0L, 100L, 0L, Set.of(), Set.of(), "COMMITTED");
      ExtendedEscrowSnapshot beforeSnap = book.snapshot(tradeId);
      PersistentFaultCommitOutcome commitOutcome =
          L093_WiringBridgeGuard.executeAtomicCommitWithPersistentFaultGuard(
              beforeSnap,
              () -> P12StockSaveBridge.commitBilateralTradeAtomic(dao, locked, committed, "", ""),
              () -> book.remove(tradeId),
              () -> persistTradeRow(dao, withStatus(locked, "ROLLED_BACK")),
              () -> book.remove(tradeId),
              book::restore);

      exec(db, "DROP TRIGGER tr_d6g_char_ioerr");
      exec(db, "DROP TRIGGER tr_d6g_escrow_upd_ioerr");
      exec(db, "DROP TRIGGER tr_d6g_escrow_ins_ioerr");

      check(!commitOutcome.committed() && !commitOutcome.rolledBackOnDisk(),
          "Guarded persistent I/O fault must report neither committed nor rolledBackOnDisk");
      check(commitOutcome.memoryRestored() && commitOutcome.hasPersistentIoOrphan(),
          "Guarded persistent I/O fault must restore memory AND emit PersistentIoOrphanSignal");
      check(
          commitOutcome.orphanSignal().commitError().contains("P12 atomic SQLite write failed")
              && commitOutcome.orphanSignal().rollbackError().contains("P12 SQLite write failed"),
          "Orphan signal must capture both commit and rollback SQLite errors: "
              + commitOutcome.orphanSignal());
      check(
          book.currentTrade(CHAR_A) != null
              && "LOCKED".equals(book.currentTrade(CHAR_A).status())
              && book.currentTrade(CHAR_B) != null
              && book.offerVersion(tradeId) == 3
              && "sha256:locked-hash-v3".equals(book.lockedHash(tradeId)),
          "Guarded persistent I/O fault must preserve full LOCKED memory + version + snapshotHash");

      ReconciliationReport afterFault = L093_P12TradeEscrowGuard.reconcile(guardDbPath, book.tradesById);
      check(afterFault.consistent(),
          "Guarded persistent I/O fault must achieve 0 mem-DB tear: " + afterFault);

      // Even though tradeId is still in memory, bridge autopsy MUST block snapshot due to orphan signal!
      AutopsyResult bridgeAutopsy =
          L093_WiringBridgeGuard.inspectSnapshotWithBridge(guardDbPath, Set.of(tradeId));
      check(bridgeAutopsy.physicallyHealthy() && !bridgeAutopsy.logicallyHealthy(),
          "Bridge autopsy must flag persistent I/O fault signal as logically unhealthy");
      boolean bridgeBlocked = false;
      try {
        L093_WiringBridgeGuard.assertSnapshotSafeWithBridge(guardDbPath, Set.of(tradeId));
      } catch (IllegalStateException expected) {
        bridgeBlocked = true;
      }
      check(bridgeBlocked, "assertSnapshotSafeWithBridge must block snapshot sealing under persistent fault");

      // Once disk I/O recovers, guarded cancel persists ROLLED_BACK, clears memory & orphan signal.
      L093_P12TradeEscrowGuard.runWithSnapshotRollback(
          book.snapshot(tradeId).base(),
          () -> book.remove(tradeId),
          () -> persistTradeRow(dao, withStatus(locked, "ROLLED_BACK")),
          snap -> book.restoreBase(snap));
      L093_WiringBridgeGuard.clearPersistentIoOrphan(tradeId);

      check("ROLLED_BACK".equals(dao.loadTradeEscrowState(tradeId)),
          "Post-recovery cancel must persist ROLLED_BACK");
      AutopsyResult cleanAutopsy =
          L093_WiringBridgeGuard.inspectSnapshotWithBridge(guardDbPath, Set.of());
      check(cleanAutopsy.healthy(),
          "Post-recovery clean DB must pass bridge autopsy with 0 false positives: " + cleanAutopsy);
    }
    System.out.println(
        "[PASS] Defect 6 (ReproA/E3 Cooldown + Persistent I/O Fault P12 Tear & Autopsy): "
            + "Baseline(cooldownGate=enforced, persistentIoTear=mem:null/db:LOCKED, snapshotSealed=true) -> "
            + "Guarded(memRestored=LOCKED, tear=0, bridgeAutopsyBlocked=true, postRecoveryHealthy=true)");
  }

  // =========================================================================
  // Helpers
  // =========================================================================

  private static Connection wrapRollbackFault(
      Connection delegate, AtomicInteger remainingFailures, int sqliteErrorCode, String message) {
    InvocationHandler handler =
        (proxy, method, args) -> {
          if ("createStatement".equals(method.getName()) && (args == null || args.length == 0)) {
            Statement realStmt = delegate.createStatement();
            return Proxy.newProxyInstance(
                Statement.class.getClassLoader(),
                new Class<?>[] {Statement.class},
                (stProxy, stMethod, stArgs) -> {
                  if ("execute".equals(stMethod.getName())
                      && stArgs != null
                      && stArgs.length == 1
                      && "ROLLBACK".equalsIgnoreCase(String.valueOf(stArgs[0]))
                      && remainingFailures.getAndDecrement() > 0) {
                    throw new SQLException(message, "HY000", sqliteErrorCode);
                  }
                  try {
                    return stMethod.invoke(realStmt, stArgs);
                  } catch (InvocationTargetException ite) {
                    throw ite.getCause();
                  }
                });
          }
          try {
            return method.invoke(delegate, args);
          } catch (InvocationTargetException ite) {
            throw ite.getCause();
          }
        };
    return (Connection)
        Proxy.newProxyInstance(
            Connection.class.getClassLoader(), new Class<?>[] {Connection.class}, handler);
  }

  private static Database openEconomyFixture(Path dbPath) throws Exception {
    Database db = new Database(dbPath.toString(), SoloBalance.VANILLA);
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE game_character (id INTEGER PRIMARY KEY, name TEXT, gold INTEGER, "
              + "dia INTEGER, level INTEGER DEFAULT 1, delete_at TEXT)");
      st.execute("CREATE TABLE inventory_tab_map (tab_value INTEGER PRIMARY KEY, code TEXT)");
      st.execute(
          "INSERT INTO inventory_tab_map VALUES "
              + "(0,'EQUIPMENT_TAB'),(1,'CONSUME_TAB'),(2,'QUEST_TAB'),(3,'MATERIAL_TAB'),(4,'AVATAR_TAB')");
      st.execute(
          "CREATE TABLE character_inventory (id INTEGER PRIMARY KEY AUTOINCREMENT, "
              + "character_id INTEGER, slot_key INTEGER, slot_index INTEGER, item_serial INTEGER, "
              + "item_serial_hi INTEGER DEFAULT 0, item_id TEXT, item_row_id INTEGER, grade TEXT, "
              + "durability REAL, stack_count INTEGER, equipped INTEGER DEFAULT 0, tab INTEGER, "
              + "enhance_level INTEGER DEFAULT 0, option_choice TEXT, expire_time TEXT)");
      st.execute(
          "CREATE TABLE ItemInfo (row_id INTEGER PRIMARY KEY, Id TEXT, BindType TEXT, "
              + "InventoryTab TEXT, MarketCategory TEXT, ItemLevel INTEGER DEFAULT 10, "
              + "Grade TEXT DEFAULT 'RARE', MaxStackCount INTEGER DEFAULT 1, "
              + "MaxPossessionLimit INTEGER DEFAULT 0, EquipInfo_MaxDurability REAL DEFAULT 100)");
      st.execute(
          "CREATE TABLE track2_mail (id INTEGER PRIMARY KEY AUTOINCREMENT, "
              + "owner INTEGER NOT NULL REFERENCES game_character(id) ON DELETE CASCADE, "
              + "milestone INTEGER NOT NULL, title TEXT NOT NULL, message TEXT NOT NULL, "
              + "sent_at INTEGER NOT NULL, gold INTEGER NOT NULL CHECK(gold>=0), item TEXT NOT NULL, "
              + "quantity INTEGER NOT NULL CHECK(quantity>=0), is_read INTEGER NOT NULL DEFAULT 0, "
              + "claimed INTEGER NOT NULL DEFAULT 0, deleted INTEGER NOT NULL DEFAULT 0, "
              + "UNIQUE(owner,milestone))");
      st.execute(
          "CREATE TABLE p4_mail_delivery (owner INTEGER NOT NULL, source_key TEXT NOT NULL, "
              + "mail_id INTEGER NOT NULL UNIQUE, PRIMARY KEY(owner,source_key))");
      st.execute(
          "INSERT INTO game_character(id,name,gold,dia,level) VALUES "
              + "(1,'Alice',5000,1000,60),(2,'Bob',5000,1000,60)");
      st.execute(
          "INSERT INTO ItemInfo(row_id,Id,BindType,InventoryTab,MarketCategory,ItemLevel,"
              + "Grade,MaxStackCount) VALUES "
              + "(10,'Equip_Blade_01','NONE','EQUIPMENT_TAB','010101',60,'RARE',1)");
      MailService.ensureSchema(conn);
    }
    TradeTransactionService.installSchema(db);
    Phase9Endgame.install(db);
    Phase9Auction.installSchema(db);
    return db;
  }

  private static Database openStockP12Fixture(Path dbPath) throws Exception {
    Database db = new Database(dbPath.toString());
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE IF NOT EXISTS game_character ("
              + "id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL, name TEXT NOT NULL, "
              + "gold INTEGER NOT NULL DEFAULT 0, dia INTEGER NOT NULL DEFAULT 0, "
              + "level INTEGER NOT NULL DEFAULT 60, updated_at TEXT NOT NULL DEFAULT '')");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_inventory ("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, "
              + "slot_key INTEGER NOT NULL DEFAULT 0, slot_index INTEGER NOT NULL DEFAULT 0, "
              + "item_serial INTEGER NOT NULL DEFAULT 0, item_serial_hi INTEGER NOT NULL DEFAULT 0, "
              + "item_id TEXT NOT NULL, item_row_id INTEGER NOT NULL DEFAULT 0, "
              + "grade TEXT NOT NULL DEFAULT 'RARE', durability REAL NOT NULL DEFAULT 100.0, "
              + "stack_count INTEGER NOT NULL DEFAULT 1, equipped INTEGER NOT NULL DEFAULT 0, "
              + "tab INTEGER NOT NULL DEFAULT 0, enhance_level INTEGER NOT NULL DEFAULT 0, "
              + "option_choice TEXT, expire_time TEXT)");
      st.execute(
          "INSERT INTO game_character(id,account_id,name,gold,dia,level) VALUES "
              + "(" + CHAR_A + ",93101,'" + NAME_A + "',10000,1000,60),"
              + "(" + CHAR_B + ",93102,'" + NAME_B + "',10000,1000,60)");
    }
    return db;
  }

  private static String driveTradeToEscrow(P12WaveStateDao dao) {
    // 1. Begin trade (A -> B), version=0
    sendTradeOpOverrides(
        dao, CHAR_A, NAME_A, P12SocialService.OP_TRADE_BEGIN, wideStringBytes(NAME_B));
    // 2. Register partner escrow (partnerGold=50), bumps version to 1
    check(
        P12SocialService.registerPartnerEscrow(dao, CHAR_A, CHAR_B, 50L, Set.of()),
        "registerPartnerEscrow must succeed");
    // 3. Party A puts gold=100, bumps version to 2 and refreshes OFFER_UPDATED_MS
    sendTradeOpOverrides(
        dao, CHAR_A, NAME_A, P12SocialService.OP_TRADE_PUT_GOLD, u32PairBytes(100, 0));
    TradeEscrowState state = P12SocialService.currentTrade(CHAR_A);
    check(state != null && "ESCROW".equals(state.status()), "Trade must be in ESCROW state");
    return state.tradeId();
  }

  private static Map<String, Object> sendTradeOpOverrides(
      P12WaveStateDao dao, int charId, String name, int opcode, byte[] body) {
    Session session = new Session("s-" + charId, null, null);
    session.account(name);
    session.characterId(charId);
    Map<String, Object> overrides = new LinkedHashMap<>();
    P12SocialService.handleWave3(
        dao, charId, session, "TradeSystem", new Packet(opcode, body), overrides);
    return overrides;
  }

  private static void persistTradeRow(P12WaveStateDao dao, TradeEscrowState state) {
    dao.upsertTradeEscrow(
        state.tradeId(),
        state.initiatorId(),
        state.partnerId(),
        state.gold(),
        state.partnerGold(),
        state.dia(),
        state.partnerDia(),
        "",
        "",
        state.status());
  }

  private static TradeEscrowState withStatus(TradeEscrowState s, String status) {
    return new TradeEscrowState(
        s.tradeId(),
        s.initiatorId(),
        s.partnerId(),
        s.targetName(),
        s.gold(),
        s.dia(),
        s.partnerGold(),
        s.partnerDia(),
        s.itemsA(),
        s.itemsB(),
        status);
  }

  private static void seedEquip(Database db, long ownerId, int slot, long uid) throws SQLException {
    exec(
        db,
        "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,item_serial_hi,"
            + "item_id,item_row_id,grade,durability,stack_count,equipped,tab,enhance_level) "
            + "VALUES(" + ownerId + "," + (400 + slot) + "," + slot + "," + uid
            + ",0,'Equip_Blade_01',10,'RARE',100.0,1,0,0,0)");
  }

  private static void invokeReflectGrant(
      Method grantMethod, Connection conn, int charId, String itemId, long rowId)
      throws SQLException {
    try {
      grantMethod.invoke(null, conn, charId, itemId, rowId, "Rare", 1, 0, 0);
    } catch (InvocationTargetException wrapped) {
      if (wrapped.getCause() instanceof SQLException sqlEx) {
        throw sqlEx;
      }
      throw new IllegalStateException("Unexpected grant failure", wrapped.getCause());
    } catch (ReflectiveOperationException reflectErr) {
      throw new IllegalStateException("Reflection invoke failed", reflectErr);
    }
  }

  private static Packet buildNativeRequest(int opcode, byte[] payload) {
    byte[] wrapped = Arrays.copyOf(payload, payload.length + 3);
    int crc = 0;
    PacketWriter header =
        new PacketWriter()
            .u16(FrameCodec.HEADER_LEN + wrapped.length)
            .u16(FrameCodec.HASH_NETSTREAM)
            .u16(opcode);
    for (byte v : header.bytes(payload).u8(0).toByteArray()) {
      crc ^= (v & 0xFF) << 8;
      for (int i = 0; i < 8; i++) {
        crc = ((crc << 1) ^ ((crc & 0x8000) != 0 ? 0x8005 : 0)) & 0xFFFF;
      }
    }
    wrapped[wrapped.length - 2] = (byte) (crc >>> 8);
    wrapped[wrapped.length - 1] = (byte) crc;
    return new Packet(opcode, wrapped);
  }

  private static void writeWireStats(
      Database db, long owner, int opcode, boolean accepted, long nowSec) throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "INSERT INTO p9_wire_statistics VALUES(?,?,?,?,?) "
                    + "ON CONFLICT(owner,op) DO UPDATE SET "
                    + "accepted=accepted+excluded.accepted,denied=denied+excluded.denied,"
                    + "last_at=excluded.last_at")) {
      ps.setLong(1, owner);
      ps.setInt(2, opcode);
      ps.setInt(3, accepted ? 1 : 0);
      ps.setInt(4, accepted ? 0 : 1);
      ps.setLong(5, nowSec);
      ps.executeUpdate();
    }
  }

  private static byte[] wideStringBytes(String text) {
    byte[] utf16 = text.getBytes(StandardCharsets.UTF_16LE);
    return new PacketWriter().u16(text.length()).bytes(utf16).toByteArray();
  }

  private static byte[] u32Bytes(int value) {
    return new PacketWriter().u32(value).toByteArray();
  }

  private static byte[] u32PairBytes(int first, int second) {
    return new PacketWriter().u32(first).u32(second).toByteArray();
  }

  private static void exec(Database db, String sql) throws SQLException {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static long scalar(Database db, String sql) throws SQLException {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery(sql)) {
      return rs.next() ? rs.getLong(1) : 0L;
    }
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("VERIFICATION FAILED: " + message);
    }
    totalAssertions++;
  }

  private static void restoreSystemProperty(String key, String previous) {
    if (previous == null) {
      System.clearProperty(key);
    } else {
      System.setProperty(key, previous);
    }
  }

  private static void deleteRecursively(Path root) {
    if (root == null || !Files.exists(root)) {
      return;
    }
    try (var walk = Files.walk(root)) {
      walk.sorted(Comparator.reverseOrder())
          .forEach(
              p -> {
                try {
                  Files.deleteIfExists(p);
                } catch (Exception ignored) {
                  // Best-effort temp cleanup.
                }
              });
    } catch (Exception ignored) {
      // Best-effort temp cleanup.
    }
  }

  /** Minimal in-memory P12 escrow book mirror for guarded Defect 6 verification. */
  private static final class SimulatedP12Book {
    final ConcurrentHashMap<String, TradeEscrowState> tradesById = new ConcurrentHashMap<>();
    final ConcurrentHashMap<Integer, String> charToTrade = new ConcurrentHashMap<>();
    final ConcurrentHashMap<String, Integer> firstApprover = new ConcurrentHashMap<>();
    final ConcurrentHashMap<String, Long> offerUpdatedMs = new ConcurrentHashMap<>();
    final ConcurrentHashMap<String, Integer> offerVersion = new ConcurrentHashMap<>();
    final ConcurrentHashMap<String, String> lockedHash = new ConcurrentHashMap<>();

    void put(TradeEscrowState state, Integer approver, Long updatedMs, int version, String hash) {
      tradesById.put(state.tradeId(), state);
      if (state.initiatorId() > 0) {
        charToTrade.put(state.initiatorId(), state.tradeId());
      }
      if (state.partnerId() > 0) {
        charToTrade.put(state.partnerId(), state.tradeId());
      }
      if (approver != null) {
        firstApprover.put(state.tradeId(), approver);
      }
      if (updatedMs != null) {
        offerUpdatedMs.put(state.tradeId(), updatedMs);
      }
      offerVersion.put(state.tradeId(), version);
      if (hash != null) {
        lockedHash.put(state.tradeId(), hash);
      }
    }

    TradeEscrowState currentTrade(int charId) {
      String id = charToTrade.get(charId);
      return id == null ? null : tradesById.get(id);
    }

    int offerVersion(String tradeId) {
      return offerVersion.getOrDefault(tradeId, 0);
    }

    String lockedHash(String tradeId) {
      return lockedHash.get(tradeId);
    }

    ExtendedEscrowSnapshot snapshot(String tradeId) {
      EscrowMemorySnapshot base =
          EscrowMemorySnapshot.capture(
              tradeId,
              tradesById.get(tradeId),
              firstApprover.get(tradeId),
              offerUpdatedMs.get(tradeId),
              Map.of(),
              null);
      return new ExtendedEscrowSnapshot(base, offerVersion(tradeId), lockedHash(tradeId));
    }

    void remove(String tradeId) {
      TradeEscrowState removed = tradesById.remove(tradeId);
      firstApprover.remove(tradeId);
      offerUpdatedMs.remove(tradeId);
      offerVersion.remove(tradeId);
      lockedHash.remove(tradeId);
      if (removed != null) {
        charToTrade.remove(removed.initiatorId(), tradeId);
        charToTrade.remove(removed.partnerId(), tradeId);
      }
    }

    void restore(ExtendedEscrowSnapshot snap) {
      restoreBase(snap.base());
      offerVersion.put(snap.tradeId(), snap.offerVersion());
      if (snap.lockedSnapshotHash() != null) {
        lockedHash.put(snap.tradeId(), snap.lockedSnapshotHash());
      }
    }

    void restoreBase(EscrowMemorySnapshot base) {
      remove(base.tradeId());
      if (base.existed()) {
        put(base.state(), base.firstApprover(), base.offerUpdatedMs(), 0, null);
      }
    }
  }
}
