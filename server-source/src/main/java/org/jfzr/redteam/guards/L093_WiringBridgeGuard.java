// 【模块职责】补齐 c76e293b7 下 WriteTxn.onRollback 回调释放、autoCommit 恢复及持续 I/O 故障 P12 交易孤儿信号桥接。
// 【上游入口与下游输出】供 WriteTxn、TradeSettlements 与 SaveGuardianService 1 行接线委托，协同既有 L093 守卫胶囊。
// 【线程模型与不变量】无全局锁；毒化关闭连接时绝不执行 onRollback 回调；持续 I/O 故障恢复内存快照并暴露尸检孤儿信号。
// 【修改后的验证入口】执行 python3 server-source/build.py 并运行 org.jfzr.loadlab.L093_GuardWiringVerificationTest。

package org.jfzr.redteam.guards;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.function.Supplier;
import org.jfzr.feature.P12SocialService.TradeEscrowState;
import org.jfzr.feature.P12StockSaveBridge;
import org.jfzr.feature.WriteTxn;
import org.jfzr.redteam.guards.L093_P12TradeEscrowGuard.EscrowMemorySnapshot;
import org.jfzr.redteam.guards.L093_SaveGuardianAutopsyGuard.AutopsyResult;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Incremental zero-conflict bridge capsule for {@code c76e293b7} production contracts:
 *
 * <ol>
 *   <li>Coordinates {@link L093_TxnRollbackGuard} poison-close, {@link
 *       L093_SavepointAutoCommitGuard} autoCommit restoration, and {@link WriteTxn#onRollback}
 *       post-rollback callbacks without executing callbacks on poison-closed connections.
 *   <li>Guards {@code TradeSettlements.finalizeTradeCommit} under persistent disk I/O faults where
 *       both primary commit and fallback {@code ROLLED_BACK} persistence fail, restoring extended
 *       in-memory snapshots (including {@code offerVersion} and {@code lockedSnapshotHash}) and
 *       exposing an explicit logical orphan signal to {@link L093_SaveGuardianAutopsyGuard}.
 * </ol>
 */
public final class L093_WiringBridgeGuard {
  private static final Logger LOG = LoggerFactory.getLogger(L093_WiringBridgeGuard.class);
  private static final ConcurrentHashMap<String, PersistentIoOrphanSignal> PERSISTENT_IO_ORPHANS =
      new ConcurrentHashMap<>();

  private L093_WiringBridgeGuard() {}

  /** Outcome of a guarded {@code WriteTxn.rollback()} coordinating poison-close and callbacks. */
  public record RollbackOutcome(
      boolean rolledBack,
      boolean connectionPoisoned,
      int callbacksExecuted,
      int callbacksFailed,
      boolean callbacksReleasedWithoutRun) {}

  /**
   * Extended P12 trade memory snapshot capturing {@code c76e293b7}'s {@code OFFER_VERSION} and
   * {@code LOCKED_SNAPSHOT_HASH} alongside {@link EscrowMemorySnapshot}.
   */
  public record ExtendedEscrowSnapshot(
      EscrowMemorySnapshot base, int offerVersion, String lockedSnapshotHash) {
    public ExtendedEscrowSnapshot {
      Objects.requireNonNull(base, "base");
    }

    public String tradeId() {
      return base.tradeId();
    }
  }

  /** Explicit logical orphan signal raised when both commit and rollback persistence fail. */
  public record PersistentIoOrphanSignal(
      String tradeId,
      int initiatorId,
      int partnerId,
      String commitError,
      String rollbackError,
      long detectedAtMs) {
    public String diagnosticReason() {
      return "persistent_io_fault_orphan trade_id="
          + tradeId
          + " initiator="
          + initiatorId
          + " partner="
          + partnerId
          + " commitError="
          + commitError
          + " rollbackError="
          + rollbackError;
    }
  }

  /** Result of {@link #executeAtomicCommitWithPersistentFaultGuard}. */
  public record PersistentFaultCommitOutcome(
      P12StockSaveBridge.Outcome stockOutcome,
      boolean rolledBackOnDisk,
      boolean memoryRestored,
      PersistentIoOrphanSignal orphanSignal) {
    public boolean committed() {
      return stockOutcome == P12StockSaveBridge.Outcome.COMMITTED
          || stockOutcome == P12StockSaveBridge.Outcome.NOT_APPLICABLE;
    }

    public boolean hasPersistentIoOrphan() {
      return orphanSignal != null;
    }
  }

  /** Restores drifted {@code autoCommit} after {@code WriteTxn.commit()} finishes {@code COMMIT}. */
  public static void restoreAutoCommitOnCommit(Connection connection, boolean initialAutoCommit)
      throws SQLException {
    L093_SavepointAutoCommitGuard.restoreAutoCommitIfDrifted(connection, initialAutoCommit);
  }

  /**
   * Rolls back {@code connection} via {@link L093_TxnRollbackGuard#rollbackOrPoisonClose}, restores
   * drifted {@code autoCommit}, and runs {@code callbacks} only if rollback succeeded on an open
   * connection. On poison-close or rollback failure, callbacks are released without invocation.
   */
  public static RollbackOutcome rollbackWithCallbacksAndAutoCommitRestore(
      Connection connection,
      boolean initialAutoCommit,
      List<WriteTxn.SqlConnectionConsumer> callbacks,
      int maxRetries,
      long retryBackoffMs)
      throws SQLException {
    boolean rolledBack =
        L093_TxnRollbackGuard.rollbackOrPoisonClose(
            connection, null, maxRetries, retryBackoffMs);
    if (!rolledBack || connection == null || isClosedQuietly(connection)) {
      boolean hasCallbacks = callbacks != null && !callbacks.isEmpty();
      return new RollbackOutcome(rolledBack, isClosedQuietly(connection), 0, 0, hasCallbacks);
    }
    L093_SavepointAutoCommitGuard.restoreAutoCommitIfDrifted(connection, initialAutoCommit);
    return invokeCallbacks(connection, callbacks);
  }

  /**
   * Executes P12 bilateral trade commit while keeping pre-commit memory intact until persistence
   * resolves. Under a persistent disk I/O fault (both {@code persistCommit} and {@code
   * persistRollbackOnFailure} fail), restores the full in-memory snapshot to prevent silent {@code
   * mem=null, db=LOCKED} tearing and records a {@link PersistentIoOrphanSignal} for save autopsy.
   */
  public static PersistentFaultCommitOutcome executeAtomicCommitWithPersistentFaultGuard(
      ExtendedEscrowSnapshot beforeSnapshot,
      Supplier<P12StockSaveBridge.Outcome> persistCommit,
      Runnable finalizeMemoryOnCommit,
      Runnable persistRollbackOnFailure,
      Runnable finalizeMemoryOnRollbackPersist,
      Consumer<ExtendedEscrowSnapshot> restoreMemoryOnPersistentFault) {
    Objects.requireNonNull(beforeSnapshot, "beforeSnapshot");
    Objects.requireNonNull(persistCommit, "persistCommit");
    Objects.requireNonNull(finalizeMemoryOnCommit, "finalizeMemoryOnCommit");
    Objects.requireNonNull(persistRollbackOnFailure, "persistRollbackOnFailure");
    Objects.requireNonNull(finalizeMemoryOnRollbackPersist, "finalizeMemoryOnRollbackPersist");
    Objects.requireNonNull(restoreMemoryOnPersistentFault, "restoreMemoryOnPersistentFault");

    try {
      P12StockSaveBridge.Outcome outcome = persistCommit.get();
      if (outcome == P12StockSaveBridge.Outcome.REJECTED) {
        persistRollbackOnFailure.run();
        finalizeMemoryOnRollbackPersist.run();
        PERSISTENT_IO_ORPHANS.remove(beforeSnapshot.tradeId());
        return new PersistentFaultCommitOutcome(outcome, true, false, null);
      }
      finalizeMemoryOnCommit.run();
      PERSISTENT_IO_ORPHANS.remove(beforeSnapshot.tradeId());
      return new PersistentFaultCommitOutcome(outcome, false, false, null);
    } catch (Throwable commitFailure) {
      PersistentFaultCommitOutcome handled =
          handleCommitFailure(
              beforeSnapshot,
              commitFailure,
              persistRollbackOnFailure,
              finalizeMemoryOnRollbackPersist,
              restoreMemoryOnPersistentFault);
      if (commitFailure instanceof Error fatal) {
        throw fatal;
      }
      return handled;
    }
  }

  /**
   * Combined snapshot autopsy combining {@link L093_SaveGuardianAutopsyGuard#inspect} with active
   * {@link PersistentIoOrphanSignal} records raised under persistent disk I/O faults.
   */
  public static AutopsyResult inspectSnapshotWithBridge(
      Path dbFile, Set<String> activeMemoryTradeIds) throws Exception {
    AutopsyResult base = L093_SaveGuardianAutopsyGuard.inspect(dbFile, activeMemoryTradeIds);
    if (PERSISTENT_IO_ORPHANS.isEmpty()) {
      return base;
    }
    List<String> mergedReasons = new ArrayList<>(base.orphanReasons());
    for (PersistentIoOrphanSignal signal : PERSISTENT_IO_ORPHANS.values()) {
      mergedReasons.add(signal.diagnosticReason());
    }
    return new AutopsyResult(base.physicallyHealthy(), false, mergedReasons);
  }

  /** One-line gate for {@code SaveGuardianService.snapshot()} including persistent I/O signals. */
  public static void assertSnapshotSafeWithBridge(Path dbFile, Set<String> activeMemoryTradeIds)
      throws Exception {
    AutopsyResult result = inspectSnapshotWithBridge(dbFile, activeMemoryTradeIds);
    if (!result.healthy()) {
      throw new IllegalStateException(
          "Snapshot blocked by L093 bridge autopsy: " + result.diagnosticSummary());
    }
  }

  public static Map<String, PersistentIoOrphanSignal> persistentIoOrphans() {
    return Map.copyOf(PERSISTENT_IO_ORPHANS);
  }

  public static boolean clearPersistentIoOrphan(String tradeId) {
    return tradeId != null && PERSISTENT_IO_ORPHANS.remove(tradeId) != null;
  }

  public static void clearAllPersistentIoOrphansForTest() {
    PERSISTENT_IO_ORPHANS.clear();
  }

  private static PersistentFaultCommitOutcome handleCommitFailure(
      ExtendedEscrowSnapshot beforeSnapshot,
      Throwable commitFailure,
      Runnable persistRollbackOnFailure,
      Runnable finalizeMemoryOnRollbackPersist,
      Consumer<ExtendedEscrowSnapshot> restoreMemoryOnPersistentFault) {
    try {
      persistRollbackOnFailure.run();
      finalizeMemoryOnRollbackPersist.run();
      PERSISTENT_IO_ORPHANS.remove(beforeSnapshot.tradeId());
      return new PersistentFaultCommitOutcome(null, true, false, null);
    } catch (Throwable rollbackFailure) {
      if (rollbackFailure != commitFailure) {
        commitFailure.addSuppressed(rollbackFailure);
      }
      restoreSafely(beforeSnapshot, restoreMemoryOnPersistentFault, commitFailure);
      PersistentIoOrphanSignal signal = recordOrphanSignal(beforeSnapshot, commitFailure, rollbackFailure);
      return new PersistentFaultCommitOutcome(null, false, true, signal);
    }
  }

  private static PersistentIoOrphanSignal recordOrphanSignal(
      ExtendedEscrowSnapshot beforeSnapshot, Throwable commitFailure, Throwable rollbackFailure) {
    TradeEscrowState state = beforeSnapshot.base().state();
    int initiatorId = state == null ? 0 : state.initiatorId();
    int partnerId = state == null ? 0 : state.partnerId();
    PersistentIoOrphanSignal signal =
        new PersistentIoOrphanSignal(
            beforeSnapshot.tradeId(),
            initiatorId,
            partnerId,
            summarize(commitFailure),
            summarize(rollbackFailure),
            System.currentTimeMillis());
    PERSISTENT_IO_ORPHANS.put(beforeSnapshot.tradeId(), signal);
    LOG.error("[L093-bridge] persistent I/O fault left trade in LOCKED memory+DB: {}",
        signal.diagnosticReason(), commitFailure);
    return signal;
  }

  private static void restoreSafely(
      ExtendedEscrowSnapshot beforeSnapshot,
      Consumer<ExtendedEscrowSnapshot> restoreMemory,
      Throwable primaryFailure) {
    try {
      restoreMemory.accept(beforeSnapshot);
    } catch (Throwable restoreFailure) {
      if (restoreFailure != primaryFailure) {
        primaryFailure.addSuppressed(restoreFailure);
      }
    }
  }

  private static RollbackOutcome invokeCallbacks(
      Connection connection, List<WriteTxn.SqlConnectionConsumer> callbacks) {
    if (callbacks == null || callbacks.isEmpty()) {
      return new RollbackOutcome(true, false, 0, 0, false);
    }
    int executed = 0;
    int failed = 0;
    for (WriteTxn.SqlConnectionConsumer callback : callbacks) {
      if (callback == null) {
        continue;
      }
      try {
        callback.accept(connection);
        executed++;
      } catch (Throwable failure) {
        failed++;
        LOG.warn("[L093-bridge] WriteTxn post-rollback callback failed", failure);
      }
    }
    return new RollbackOutcome(true, false, executed, failed, false);
  }

  private static boolean isClosedQuietly(Connection connection) {
    try {
      return connection == null || connection.isClosed();
    } catch (Throwable ignored) {
      return true;
    }
  }

  private static String summarize(Throwable failure) {
    if (failure == null) {
      return "none";
    }
    String message = failure.getMessage();
    return failure.getClass().getSimpleName() + (message == null ? "" : "(" + message + ")");
  }

  /**
   * Reference {@link WriteTxn} replacement demonstrating exact {@code c76e293b7} wired behavior:
   * records {@code initialAutoCommit}, supports {@code onRollback} callbacks, poison-closes on
   * rollback failure without invoking callbacks, and restores {@code autoCommit} on clean exit.
   */
  public static final class SafeCallbackWriteTxn implements AutoCloseable {
    private static final ThreadLocal<SafeCallbackWriteTxn> CURRENT = new ThreadLocal<>();

    private final Connection connection;
    private final boolean initialAutoCommit;
    private final SafeCallbackWriteTxn previous;
    private final int maxRetries;
    private final long retryBackoffMs;
    private List<WriteTxn.SqlConnectionConsumer> rollbackCallbacks;
    private boolean active;
    private boolean poisoned;
    private RollbackOutcome lastRollbackOutcome;

    public SafeCallbackWriteTxn(Connection connection) throws SQLException {
      this(
          connection,
          L093_TxnRollbackGuard.DEFAULT_MAX_RETRIES,
          L093_TxnRollbackGuard.DEFAULT_RETRY_BACKOFF_MS);
    }

    public SafeCallbackWriteTxn(Connection connection, int maxRetries, long retryBackoffMs)
        throws SQLException {
      this.connection = Objects.requireNonNull(connection, "connection");
      this.initialAutoCommit = connection.getAutoCommit();
      this.maxRetries = maxRetries;
      this.retryBackoffMs = retryBackoffMs;
      executeSql("BEGIN IMMEDIATE");
      this.active = true;
      this.previous = CURRENT.get();
      CURRENT.set(this);
    }

    public static boolean onRollback(WriteTxn.SqlConnectionConsumer callback) {
      SafeCallbackWriteTxn current = CURRENT.get();
      if (callback == null || current == null || !current.active) {
        return false;
      }
      if (current.rollbackCallbacks == null) {
        current.rollbackCallbacks = new ArrayList<>(2);
      }
      current.rollbackCallbacks.add(callback);
      return true;
    }

    public boolean isActive() {
      return active;
    }

    public boolean isPoisoned() {
      return poisoned;
    }

    public RollbackOutcome lastRollbackOutcome() {
      return lastRollbackOutcome;
    }

    public void commit() throws SQLException {
      if (!active) {
        throw new SQLException("Already finished");
      }
      try {
        executeSql("COMMIT");
        active = false;
        rollbackCallbacks = null;
        restoreAutoCommitOnCommit(connection, initialAutoCommit);
      } finally {
        if (!active) {
          restoreCurrent();
        }
      }
    }

    public void rollback() throws SQLException {
      if (!active || poisoned) {
        return;
      }
      List<WriteTxn.SqlConnectionConsumer> callbacks = rollbackCallbacks;
      rollbackCallbacks = null;
      try {
        lastRollbackOutcome =
            rollbackWithCallbacksAndAutoCommitRestore(
                connection, initialAutoCommit, callbacks, maxRetries, retryBackoffMs);
        active = false;
      } catch (SQLException failure) {
        poisoned = isClosedQuietly(connection);
        boolean hadCallbacks = callbacks != null && !callbacks.isEmpty();
        lastRollbackOutcome = new RollbackOutcome(false, poisoned, 0, 0, hadCallbacks);
        if (L093_TxnRollbackGuard.isNoActiveTransaction(failure)) {
          active = false;
        }
        throw failure;
      } finally {
        restoreCurrent();
      }
    }

    @Override
    public void close() throws SQLException {
      if (active && !poisoned) {
        rollback();
      }
    }

    private void restoreCurrent() {
      if (CURRENT.get() != this) {
        return;
      }
      if (previous == null) {
        CURRENT.remove();
      } else {
        CURRENT.set(previous);
      }
    }

    private void executeSql(String sql) throws SQLException {
      try (Statement statement = connection.createStatement()) {
        statement.execute(sql);
      }
    }
  }
}
