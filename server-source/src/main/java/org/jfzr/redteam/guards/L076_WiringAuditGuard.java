// 【模块职责】统一组合 L076 三枚既有防御胶囊，提供无副作用的生产热路径接线自检与双模式断言门面。
// 【上游入口与下游输出】供红队门禁测试与后续统一接线窗口调用；只读扫描 5 处生产热路径源码状态并输出胶囊就绪态与主路径生效态。
// 【线程模型与不变量】所有方法无全局可变状态且线程安全；数据库校验严格复用调用方事务连接，绝不伪造生产主路径已生效结论。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整热路径清单或门面契约后，运行 L076_HotPathWiringAuditTest 与既有 5 个 TradeDoubleSpendRaceTest* 类验证。

package org.jfzr.redteam.guards;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import org.jfzr.data.Database;

/**
 * Unified zero-conflict wiring audit facade for L076 trade concurrency defense capsules.
 *
 * <p>Composes {@link L076TradeSlotIsolationGuard}, {@link L076DisconnectCancelGuard}, and
 * {@link L076SqliteContentionGuard} while providing side-effect-free hot-path wiring audits
 * and dual-mode (baseline vs guarded) parity assertions.
 */
public final class L076_WiringAuditGuard {
  public static final String BASELINE_COMMIT = "c76e293b7";
  public static final long DEFAULT_MAX_ROUND_MS = 3000L;

  private static final List<HotPathHookSpec> HOOK_SPECS =
      List.of(
          new HotPathHookSpec(
              "HP-1",
              "server-source/src/main/java/org/jfzr/data/dao/InventoryActionDao.java",
              "InventoryActionDao.remove",
              131,
              162,
              "L076TradeSlotIsolationGuard",
              "L076TradeSlotIsolationGuard.requireNoActiveTradeOrHeldEscrow(connection, characterId);",
              List.of("L076TradeSlotIsolationGuard", "L076_WiringAuditGuard")),
          new HotPathHookSpec(
              "HP-2",
              "server-source/src/main/java/org/jfzr/economy/BankItemTransfers.java",
              "BankItemTransfers.readBagSlot",
              126,
              170,
              "L076TradeSlotIsolationGuard",
              "L076TradeSlotIsolationGuard.requireNoActiveTradeOrHeldEscrow(connection, characterId);",
              List.of("L076TradeSlotIsolationGuard", "L076_WiringAuditGuard")),
          new HotPathHookSpec(
              "HP-3",
              "server-source/src/main/java/org/jfzr/feature/P12SocialService.java",
              "P12SocialService.onCharacterDisconnect / dispatchLiveTradeOp",
              265,
              347,
              "L076DisconnectCancelGuard + L076TradeSlotIsolationGuard",
              "L076DisconnectCancelGuard.onDisconnectWithCompensation(db, characterId); / L076TradeSlotIsolationGuard.parseExpectedUid(body)",
              List.of("L076DisconnectCancelGuard", "L076_WiringAuditGuard")),
          new HotPathHookSpec(
              "HP-4",
              "server-source/src/main/java/org/jfzr/economy/TradeTransactionService.java",
              "TradeTransactionService.ensureSchema / secondConfirmInternal / findActiveTradeId",
              106,
              640,
              "L076SqliteContentionGuard + L076DisconnectCancelGuard",
              "L076SqliteContentionGuard.ensureSchemaOnce(db, TradeTransactionService::installSchema); / L076DisconnectCancelGuard.requireBothParticipantsOnline(...)",
              List.of("L076SqliteContentionGuard", "L076_WiringAuditGuard")),
          new HotPathHookSpec(
              "HP-5",
              "server-source/src/main/java/org/jfzr/economy/TradeModels.java",
              "TradeModels.isBusy",
              623,
              630,
              "L076SqliteContentionGuard",
              "return L076SqliteContentionGuard.isSqliteBusyOrLocked(error);",
              List.of("L076SqliteContentionGuard", "L076_WiringAuditGuard")));

  private L076_WiringAuditGuard() {}

  /** Metadata for one production hot-path wiring point. */
  public record HotPathHookSpec(
      String id,
      String filePath,
      String symbol,
      int startLine,
      int endLine,
      String guardCapsule,
      String oneLinePatch,
      List<String> expectedTokens) {}

  /** Read-only audit status for one hot-path wiring point. */
  public record HotPathHookStatus(
      HotPathHookSpec spec, boolean fileExists, boolean wired, String diagnostic) {}

  /** Aggregated read-only audit report distinguishing capsule readiness from hot-path wiring. */
  public record WiringAuditReport(
      String baselineCommit,
      List<HotPathHookStatus> hooks,
      int totalHotPaths,
      int wiredCount,
      int pendingCount,
      boolean capsulesReady,
      boolean hotPathsWired) {

    public double hotPathWiringRatio() {
      return totalHotPaths == 0 ? 0.0 : (double) wiredCount / (double) totalHotPaths;
    }

    public String deploymentStateLabel() {
      if (hotPathsWired) {
        return "HOT_PATH_WIRED (主路径已生效)";
      }
      if (capsulesReady) {
        return "CAPSULES_READY_PENDING_WIRING (胶囊已就绪待接线)";
      }
      return "CAPSULES_NOT_READY";
    }

    public String formatSummary() {
      return String.format(
          Locale.ROOT,
          "[L076-WIRING-AUDIT] baseline=%s state=%s wired=%d/%d pending=%d capsulesReady=%s hotPathsWired=%s",
          baselineCommit,
          deploymentStateLabel(),
          wiredCount,
          totalHotPaths,
          pendingCount,
          capsulesReady,
          hotPathsWired);
    }
  }

  /** Dual-mode (baseline vs guarded) metrics for L076 live-fire verification. */
  public record DualModeMetrics(
      int rounds,
      int baselineToctouHits,
      int guardedToctouHits,
      int baselineDisconnectViolations,
      int guardedDisconnectViolations,
      long maxRoundMs,
      double avgRoundMs,
      long conservationErrorCount,
      int duplicateSerialCount,
      int negativeGoldCount) {

    public double guardedBlockRate() {
      int baselineFailures = baselineToctouHits + baselineDisconnectViolations;
      int guardedFailures = guardedToctouHits + guardedDisconnectViolations;
      if (baselineFailures <= 0) {
        return guardedFailures == 0 ? 1.0 : 0.0;
      }
      double blocked = Math.max(0, baselineFailures - guardedFailures);
      return blocked / (double) baselineFailures;
    }

    public String formatSummary(WiringAuditReport auditReport) {
      String state = auditReport == null ? "UNKNOWN" : auditReport.deploymentStateLabel();
      return String.format(
          Locale.ROOT,
          "[L076-DUAL-MODE] state=%s rounds=%d baselineToctou=%d guardedToctou=%d "
              + "baselineDisconnect=%d guardedDisconnect=%d guardedBlockRate=%.2f%% "
              + "conservationErrors=%d dupSerial=%d negGold=%d maxRoundMs=%d avgRoundMs=%.2f",
          state,
          rounds,
          baselineToctouHits,
          guardedToctouHits,
          baselineDisconnectViolations,
          guardedDisconnectViolations,
          guardedBlockRate() * 100.0,
          conservationErrorCount,
          duplicateSerialCount,
          negativeGoldCount,
          maxRoundMs,
          avgRoundMs);
    }
  }

  // ---- Unified Facade: Slot TOCTOU Isolation ----

  public static void requireNoActiveTradeOrHeldEscrow(Connection conn, long characterId)
      throws SQLException {
    L076TradeSlotIsolationGuard.requireNoActiveTradeOrHeldEscrow(conn, characterId);
  }

  public static long requireSlotUidMatch(
      Connection conn, long characterId, String tab, int slotIndex, long expectedUid)
      throws SQLException {
    return L076TradeSlotIsolationGuard.requireSlotUidMatch(
        conn, characterId, tab, slotIndex, expectedUid);
  }

  public static long requireSlotUidMatch(
      Connection conn, long characterId, int tabNumber, int slotIndex, long expectedUid)
      throws SQLException {
    return L076TradeSlotIsolationGuard.requireSlotUidMatch(
        conn, characterId, tabNumber, slotIndex, expectedUid);
  }

  public static long parseExpectedUid(byte[] body) {
    return L076TradeSlotIsolationGuard.parseExpectedUid(body);
  }

  /** Composes active-trade isolation and canonical slot UID verification inside the caller's tx. */
  public static long guardSlotMutation(
      Connection conn, long characterId, String tab, int slotIndex, long expectedUid)
      throws SQLException {
    L076TradeSlotIsolationGuard.requireNoActiveTradeOrHeldEscrow(conn, characterId);
    return L076TradeSlotIsolationGuard.requireSlotUidMatch(
        conn, characterId, tab, slotIndex, expectedUid);
  }

  /** Numeric-tab overload composing active-trade isolation and slot UID verification. */
  public static long guardSlotMutation(
      Connection conn, long characterId, int tabNumber, int slotIndex, long expectedUid)
      throws SQLException {
    L076TradeSlotIsolationGuard.requireNoActiveTradeOrHeldEscrow(conn, characterId);
    return L076TradeSlotIsolationGuard.requireSlotUidMatch(
        conn, characterId, tabNumber, slotIndex, expectedUid);
  }

  // ---- Unified Facade: Disconnect Fence & Bounded Compensation ----

  public static boolean onDisconnectWithCompensation(Database db, long characterId) {
    return L076DisconnectCancelGuard.onDisconnectWithCompensation(db, characterId);
  }

  public static boolean onDisconnectWithCompensation(
      Database db, long characterId, L076DisconnectCancelGuard.CancelAction action) {
    return L076DisconnectCancelGuard.onDisconnectWithCompensation(db, characterId, action);
  }

  public static void requireBothParticipantsOnline(long initiatorId, long partnerId) {
    L076DisconnectCancelGuard.requireBothParticipantsOnline(initiatorId, partnerId);
  }

  public static boolean onReconnectClearFence(long characterId) {
    return L076DisconnectCancelGuard.onReconnectClearFence(characterId);
  }

  public static boolean isDisconnectFenced(long characterId) {
    return L076DisconnectCancelGuard.isFenced(characterId);
  }

  // ---- Unified Facade: SQLite Single-DDL Cache & Extended Busy Retry ----

  public static void ensureSchemaOnce(
      Database db, L076SqliteContentionGuard.SqlConsumer initializer) throws Exception {
    L076SqliteContentionGuard.ensureSchemaOnce(db, initializer);
  }

  public static boolean isSchemaInitialized(Database db) {
    return L076SqliteContentionGuard.isSchemaInitialized(db);
  }

  public static boolean isSqliteBusyOrLocked(Throwable throwable) {
    return L076SqliteContentionGuard.isSqliteBusyOrLocked(throwable);
  }

  public static <T> T runWithBusyRetry(L076SqliteContentionGuard.SqlSupplier<T> action)
      throws Exception {
    return L076SqliteContentionGuard.runWithBusyRetry(action);
  }

  public static <T> T runWithBusyRetry(
      int maxAttempts,
      long baseBackoffMs,
      long maxBackoffMs,
      L076SqliteContentionGuard.SqlSupplier<T> action)
      throws Exception {
    return L076SqliteContentionGuard.runWithBusyRetry(
        maxAttempts, baseBackoffMs, maxBackoffMs, action);
  }

  /** Ensures schema once per Database instance, then executes the action with full-jitter retry. */
  public static <T> T runGuardedWithBusyRetry(
      Database db,
      L076SqliteContentionGuard.SqlConsumer schemaInit,
      L076SqliteContentionGuard.SqlSupplier<T> action)
      throws Exception {
    L076SqliteContentionGuard.ensureSchemaOnce(db, schemaInit);
    return L076SqliteContentionGuard.runWithBusyRetry(action);
  }

  // ---- Side-Effect-Free Hot-Path Wiring Self-Check ----

  public static List<HotPathHookSpec> canonicalHookPoints() {
    return HOOK_SPECS;
  }

  /**
   * Performs a strictly read-only audit of the 5 production hot-path source files under {@code
   * repoRoot}. Never modifies files or database state.
   */
  public static WiringAuditReport auditHotPathWiring(Path repoRoot) {
    Objects.requireNonNull(repoRoot, "repoRoot");
    List<HotPathHookStatus> statuses = new ArrayList<>(HOOK_SPECS.size());
    int wiredCount = 0;
    for (HotPathHookSpec spec : HOOK_SPECS) {
      HotPathHookStatus status = inspectSingleHook(repoRoot, spec);
      statuses.add(status);
      if (status.wired()) {
        wiredCount++;
      }
    }
    int total = HOOK_SPECS.size();
    int pending = total - wiredCount;
    boolean capsulesReady = verifyCapsulesPresent();
    return new WiringAuditReport(
        BASELINE_COMMIT,
        List.copyOf(statuses),
        total,
        wiredCount,
        pending,
        capsulesReady,
        wiredCount == total);
  }

  /**
   * Verifies dual-mode parity invariants: zero guarded TOCTOU hits, zero guarded disconnect
   * violations, zero asset conservation errors, zero duplicate serials, zero negative gold, and
   * round latency strictly under {@code maxRoundMsLimit}.
   */
  public static void assertDualModeParity(
      DualModeMetrics metrics, WiringAuditReport auditReport, long maxRoundMsLimit) {
    Objects.requireNonNull(metrics, "metrics");
    if (maxRoundMsLimit <= 0L) {
      throw new IllegalArgumentException("maxRoundMsLimit must be > 0");
    }
    if (metrics.rounds() <= 0) {
      throw new IllegalStateException("Dual-mode rounds must be > 0: " + metrics.rounds());
    }
    if (metrics.guardedToctouHits() != 0) {
      throw new IllegalStateException(
          "Guarded mode must have 0 TOCTOU hits, got " + metrics.guardedToctouHits());
    }
    if (metrics.guardedDisconnectViolations() != 0) {
      throw new IllegalStateException(
          "Guarded mode must have 0 disconnect violations, got "
              + metrics.guardedDisconnectViolations());
    }
    if (metrics.conservationErrorCount() != 0L) {
      throw new IllegalStateException(
          "Asset conservation error must be 0, got " + metrics.conservationErrorCount());
    }
    if (metrics.duplicateSerialCount() != 0) {
      throw new IllegalStateException(
          "Duplicate item serial count must be 0, got " + metrics.duplicateSerialCount());
    }
    if (metrics.negativeGoldCount() != 0) {
      throw new IllegalStateException(
          "Negative gold count must be 0, got " + metrics.negativeGoldCount());
    }
    if (metrics.maxRoundMs() >= maxRoundMsLimit) {
      throw new IllegalStateException(
          "Max round latency " + metrics.maxRoundMs() + "ms >= limit " + maxRoundMsLimit + "ms");
    }
    if (auditReport != null && !auditReport.hotPathsWired()) {
      assertUnwiredBaselineReproduces(metrics);
    }
  }

  private static void assertUnwiredBaselineReproduces(DualModeMetrics metrics) {
    if (metrics.baselineToctouHits() <= 0) {
      throw new IllegalStateException(
          "Unwired baseline must reproduce TOCTOU hits (> 0), got " + metrics.baselineToctouHits());
    }
    if (metrics.baselineDisconnectViolations() <= 0) {
      throw new IllegalStateException(
          "Unwired baseline must reproduce disconnect swallow violation (> 0), got "
              + metrics.baselineDisconnectViolations());
    }
  }

  private static HotPathHookStatus inspectSingleHook(Path repoRoot, HotPathHookSpec spec) {
    Path target = repoRoot.resolve(spec.filePath());
    if (!Files.isRegularFile(target)) {
      return new HotPathHookStatus(spec, false, false, "file_missing:" + target);
    }
    try {
      String content = Files.readString(target, StandardCharsets.UTF_8);
      for (String token : spec.expectedTokens()) {
        if (content.contains(token)) {
          return new HotPathHookStatus(spec, true, true, "wired_token=" + token);
        }
      }
      return new HotPathHookStatus(
          spec, true, false, "pending_wiring_capsule=" + spec.guardCapsule());
    } catch (IOException readError) {
      return new HotPathHookStatus(
          spec, true, false, "read_error=" + readError.getMessage());
    }
  }

  private static boolean verifyCapsulesPresent() {
    return L076TradeSlotIsolationGuard.class != null
        && L076DisconnectCancelGuard.class != null
        && L076SqliteContentionGuard.class != null;
  }
}
