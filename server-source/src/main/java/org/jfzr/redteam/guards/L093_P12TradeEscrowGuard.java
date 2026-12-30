/* 【模块职责】为 P12 交易托管的 7 条状态迁移路径提供先落盘/失败回滚内存快照的原子守卫与账本对账。
 * 【上游入口与下游输出】供 TradeSettlements、TradeOfferEdits 与 P12SocialService 1 行接线；对账读取 p12_trade_escrow。
 * 【线程模型与不变量】无状态纯函数编排，不持有全局锁、不使用反射；任何持久化异常均恢复提交前内存快照并原样上抛。
 * 【修改后的验证入口】执行 python3 build.py --build-dir build 及 org.jfzr.loadlab.L093_ChaosMidTxCrashRecoveryTest。
 */

package org.jfzr.redteam.guards;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Supplier;
import org.jfzr.feature.P12SocialService.TradeEscrowState;
import org.jfzr.feature.P12StockSaveBridge;

/**
 * Zero-conflict production guard capsule preventing memory-to-SQLite tearing across all 7 P12 trade
 * escrow mutation paths ({@code commitAtomicTrade}, {@code handleFirstConfirm}, {@code
 * handleCancel}, {@code handleTradeBegin}, {@code handleTradeAnswer}, {@code handleTradePutGold},
 * and {@code handleTradePutItem}).
 */
public final class L093_P12TradeEscrowGuard {
  private static final Set<String> TERMINAL_STATES = Set.of("COMMITTED", "ROLLED_BACK");

  private L093_P12TradeEscrowGuard() {}

  /**
   * Immutable pre-mutation snapshot of a trade's in-memory escrow state and auxiliary indices.
   *
   * @param tradeId unique trade identifier
   * @param state previous {@link TradeEscrowState}, or {@code null} if the trade did not exist
   * @param firstApprover previous first-approver character ID, or {@code null}
   * @param offerUpdatedMs previous offer-updated timestamp in ms, or {@code null}
   * @param quantities immutable copy of item quantity overrides for this trade
   * @param pendingTargetKey pending invite target key if indexed in {@code PENDING_BY_TARGET}
   */
  public record EscrowMemorySnapshot(
      String tradeId,
      TradeEscrowState state,
      Integer firstApprover,
      Long offerUpdatedMs,
      Map<Long, Integer> quantities,
      String pendingTargetKey) {
    public EscrowMemorySnapshot {
      Objects.requireNonNull(tradeId, "tradeId");
      quantities = quantities == null ? Map.of() : Map.copyOf(quantities);
    }

    public static EscrowMemorySnapshot absent(String tradeId) {
      return new EscrowMemorySnapshot(tradeId, null, null, null, Map.of(), null);
    }

    public static EscrowMemorySnapshot capture(
        String tradeId,
        TradeEscrowState state,
        Integer firstApprover,
        Long offerUpdatedMs,
        Map<Long, Integer> quantities,
        String pendingTargetKey) {
      return new EscrowMemorySnapshot(
          tradeId, state, firstApprover, offerUpdatedMs, quantities, pendingTargetKey);
    }

    public boolean existed() {
      return state != null;
    }
  }

  /**
   * Immutable reconciliation result comparing active in-memory trades against active rows in {@code
   * p12_trade_escrow}.
   */
  public record ReconciliationReport(
      boolean consistent,
      List<String> dbOnlyActiveTradeIds,
      List<String> memoryOnlyTradeIds,
      List<String> statusMismatches) {
    public ReconciliationReport {
      dbOnlyActiveTradeIds = List.copyOf(dbOnlyActiveTradeIds);
      memoryOnlyTradeIds = List.copyOf(memoryOnlyTradeIds);
      statusMismatches = List.copyOf(statusMismatches);
    }

    public int divergenceCount() {
      return dbOnlyActiveTradeIds.size() + memoryOnlyTradeIds.size() + statusMismatches.size();
    }
  }

  /**
   * Persist-first orchestration for bilateral trade commit ({@code
   * TradeSettlements.commitAtomicTrade} / {@code finalizeTradeCommit}).
   *
   * <p>Executes {@code persistCommit} while the in-memory {@code LOCKED} state and character
   * indices remain intact. Only after {@code persistCommit} returns normally does it invoke {@code
   * finalizeMemoryOnCommit} or {@code finalizeMemoryOnReject}. On any {@link Throwable} (such as
   * {@code SQLITE_IOERR} or {@code SQLITE_BUSY}), invokes {@code restoreMemoryOnFailure} with
   * {@code beforeSnapshot} and rethrows the original failure.
   */
  public static P12StockSaveBridge.Outcome executeAtomicCommit(
      EscrowMemorySnapshot beforeSnapshot,
      Supplier<P12StockSaveBridge.Outcome> persistCommit,
      Runnable finalizeMemoryOnCommit,
      Runnable finalizeMemoryOnReject,
      Consumer<EscrowMemorySnapshot> restoreMemoryOnFailure) {
    Objects.requireNonNull(beforeSnapshot, "beforeSnapshot");
    Objects.requireNonNull(persistCommit, "persistCommit");
    Objects.requireNonNull(finalizeMemoryOnCommit, "finalizeMemoryOnCommit");
    Objects.requireNonNull(finalizeMemoryOnReject, "finalizeMemoryOnReject");
    Objects.requireNonNull(restoreMemoryOnFailure, "restoreMemoryOnFailure");
    try {
      P12StockSaveBridge.Outcome outcome = persistCommit.get();
      if (outcome == P12StockSaveBridge.Outcome.REJECTED) {
        finalizeMemoryOnReject.run();
      } else {
        finalizeMemoryOnCommit.run();
      }
      return outcome;
    } catch (Throwable failure) {
      restoreSafely(beforeSnapshot, restoreMemoryOnFailure, failure);
      throw rethrow(failure);
    }
  }

  /**
   * Generic persist-first orchestration: executes {@code persistAction} first and applies {@code
   * applyMemoryOnSuccess} only if persistence succeeds. On any {@link Throwable}, invokes {@code
   * restoreMemoryOnFailure} and rethrows.
   */
  public static <T> T commitAfterPersist(
      EscrowMemorySnapshot beforeSnapshot,
      Supplier<T> persistAction,
      Runnable applyMemoryOnSuccess,
      Consumer<EscrowMemorySnapshot> restoreMemoryOnFailure) {
    Objects.requireNonNull(beforeSnapshot, "beforeSnapshot");
    Objects.requireNonNull(persistAction, "persistAction");
    Objects.requireNonNull(applyMemoryOnSuccess, "applyMemoryOnSuccess");
    Objects.requireNonNull(restoreMemoryOnFailure, "restoreMemoryOnFailure");
    try {
      T result = persistAction.get();
      applyMemoryOnSuccess.run();
      return result;
    } catch (Throwable failure) {
      restoreSafely(beforeSnapshot, restoreMemoryOnFailure, failure);
      throw rethrow(failure);
    }
  }

  /**
   * Snapshot-rollback wrapper for void mutate-then-persist flows ({@code handleFirstConfirm},
   * {@code handleCancel}, {@code handleTradeBegin}, {@code handleTradeAnswer}, {@code
   * handleTradePutGold}, and {@code handleTradePutItem}).
   */
  public static void runWithSnapshotRollback(
      EscrowMemorySnapshot beforeSnapshot,
      Runnable mutateMemory,
      Runnable persistAction,
      Consumer<EscrowMemorySnapshot> restoreMemory) {
    Objects.requireNonNull(persistAction, "persistAction");
    runWithSnapshotRollback(
        beforeSnapshot,
        mutateMemory,
        () -> {
          persistAction.run();
          return null;
        },
        restoreMemory);
  }

  /**
   * Snapshot-rollback wrapper returning a persistence result. Executes {@code mutateMemory} then
   * {@code persistAction}; if either throws any {@link Throwable}, atomically invokes {@code
   * restoreMemory} with {@code beforeSnapshot} and rethrows the original failure.
   */
  public static <T> T runWithSnapshotRollback(
      EscrowMemorySnapshot beforeSnapshot,
      Runnable mutateMemory,
      Supplier<T> persistAction,
      Consumer<EscrowMemorySnapshot> restoreMemory) {
    Objects.requireNonNull(beforeSnapshot, "beforeSnapshot");
    Objects.requireNonNull(mutateMemory, "mutateMemory");
    Objects.requireNonNull(persistAction, "persistAction");
    Objects.requireNonNull(restoreMemory, "restoreMemory");
    try {
      mutateMemory.run();
      return persistAction.get();
    } catch (Throwable failure) {
      restoreSafely(beforeSnapshot, restoreMemory, failure);
      throw rethrow(failure);
    }
  }

  /**
   * Reconciles active in-memory trades against active rows ({@code PENDING}/{@code OPEN}/{@code
   * ESCROW}/{@code LOCKED}) in {@code p12_trade_escrow} on a read-only SQLite connection.
   */
  public static ReconciliationReport reconcile(
      Path dbFile, Map<String, TradeEscrowState> activeMemoryTrades) throws SQLException {
    Objects.requireNonNull(dbFile, "dbFile");
    String url = "jdbc:sqlite:" + dbFile.toAbsolutePath().normalize().toUri() + "?mode=ro";
    try (Connection connection = DriverManager.getConnection(url)) {
      return reconcile(connection, activeMemoryTrades);
    }
  }

  /**
   * Reconciles active in-memory trades against active rows in {@code p12_trade_escrow} using an
   * existing JDBC connection.
   */
  public static ReconciliationReport reconcile(
      Connection connection, Map<String, TradeEscrowState> activeMemoryTrades) throws SQLException {
    Objects.requireNonNull(connection, "connection");
    Map<String, String> memoryStates = extractActiveMemoryStates(activeMemoryTrades);
    Map<String, String> dbStates = loadActiveDbStates(connection);
    List<String> dbOnly = new ArrayList<>();
    List<String> memOnly = new ArrayList<>();
    List<String> mismatches = new ArrayList<>();
    for (Map.Entry<String, String> entry : dbStates.entrySet()) {
      String memStatus = memoryStates.get(entry.getKey());
      if (memStatus == null) {
        dbOnly.add(entry.getKey() + ":" + entry.getValue());
      } else if (!memStatus.equals(entry.getValue())) {
        mismatches.add(entry.getKey() + "(mem=" + memStatus + ",db=" + entry.getValue() + ")");
      }
    }
    for (Map.Entry<String, String> entry : memoryStates.entrySet()) {
      if (!dbStates.containsKey(entry.getKey())) {
        memOnly.add(entry.getKey() + ":" + entry.getValue());
      }
    }
    boolean consistent = dbOnly.isEmpty() && memOnly.isEmpty() && mismatches.isEmpty();
    return new ReconciliationReport(consistent, dbOnly, memOnly, mismatches);
  }

  private static Map<String, String> extractActiveMemoryStates(
      Map<String, TradeEscrowState> activeMemoryTrades) {
    Map<String, String> active = new LinkedHashMap<>();
    if (activeMemoryTrades == null || activeMemoryTrades.isEmpty()) {
      return active;
    }
    for (Map.Entry<String, TradeEscrowState> entry : activeMemoryTrades.entrySet()) {
      TradeEscrowState state = entry.getValue();
      if (state != null && !TERMINAL_STATES.contains(state.status())) {
        active.put(entry.getKey(), state.status());
      }
    }
    return active;
  }

  private static Map<String, String> loadActiveDbStates(Connection connection) throws SQLException {
    Map<String, String> dbStates = new LinkedHashMap<>();
    if (!tableExists(connection, "p12_trade_escrow")) {
      return dbStates;
    }
    String sql =
        "SELECT trade_id, state FROM p12_trade_escrow "
            + "WHERE state IN ('PENDING', 'OPEN', 'ESCROW', 'LOCKED') ORDER BY trade_id";
    try (PreparedStatement stmt = connection.prepareStatement(sql);
        ResultSet rows = stmt.executeQuery()) {
      while (rows.next()) {
        dbStates.put(rows.getString(1), rows.getString(2));
      }
    }
    return dbStates;
  }

  private static boolean tableExists(Connection connection, String tableName) throws SQLException {
    String sql = "SELECT 1 FROM sqlite_master WHERE type='table' AND name=? LIMIT 1";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setString(1, tableName);
      try (ResultSet rows = stmt.executeQuery()) {
        return rows.next();
      }
    }
  }

  private static void restoreSafely(
      EscrowMemorySnapshot beforeSnapshot,
      Consumer<EscrowMemorySnapshot> restoreMemory,
      Throwable originalFailure) {
    try {
      restoreMemory.accept(beforeSnapshot);
    } catch (Throwable restoreFailure) {
      originalFailure.addSuppressed(restoreFailure);
    }
  }

  private static RuntimeException rethrow(Throwable failure) {
    if (failure instanceof RuntimeException runtime) {
      return runtime;
    }
    if (failure instanceof Error error) {
      throw error;
    }
    return new IllegalStateException("P12 trade escrow guard caught checked failure", failure);
  }
}
