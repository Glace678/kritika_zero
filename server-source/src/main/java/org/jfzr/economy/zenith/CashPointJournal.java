/* 【模块职责】维护点券与绑定点券的统一复式账本门面，复用 v2 主账本与余额断言。
 * 【上游入口与下游输出】主商城、特色商店、P12 权益商城与直购事务调用；经 UnifiedGameLedgerRepository 写 economy_double_entry_journal。
 * 【线程模型与不变量】仅在调用方既有 BEGIN IMMEDIATE 写事务内执行；借贷互引与扣/入后余额必须配平。
 * 【安全修改指南（供人类与轻量 AI 阅读）】不修改 LedgerSchema，改动后须复测 LedgerSchemaV2CashBoundRegression 与 ZenithLedgerRegression。
 */

package org.jfzr.economy.zenith;

import static org.jfzr.economy.zenith.UnifiedGameLedgerRepository.scalar;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;

public final class CashPointJournal {
  public static final long DEFAULT_REPLAY_WINDOW_MS = 3_000L;
  private static final int MAX_REPLAY_ENTRIES = 1024;
  private static final String ASSET_CASH_POINT = "CASH_POINT";
  private static final String ASSET_BOUND_CASH = "BOUND_CASH";

  private CashPointJournal() {}

  public static void consume(
      Connection connection,
      int opcode,
      String requestKey,
      long accountId,
      String sink,
      long cashCost,
      long boundCost,
      long cashAfter,
      long boundAfter)
      throws SQLException {
    if (!UnifiedGameLedgerRepository.enabled()) {
      return;
    }
    validateArgs(opcode, accountId, sink, cashCost, boundCost, cashAfter, boundAfter);
    assertAccountBalances(connection, accountId, cashCost, boundCost, cashAfter, boundAfter);
    UnifiedGameLedgerRepository ledger = new UnifiedGameLedgerRepository(connection, opcode, requestKey);
    if (cashCost > 0) {
      ledger.consumeAccount(accountId, sink, ASSET_CASH_POINT, cashCost, cashAfter);
    }
    if (boundCost > 0) {
      ledger.consumeAccount(accountId, sink, ASSET_BOUND_CASH, boundCost, boundAfter);
    }
  }

  public static void credit(
      Connection connection,
      int opcode,
      String requestKey,
      long accountId,
      String sourceSystem,
      long cashCredit,
      long boundCredit,
      long cashAfter,
      long boundAfter)
      throws SQLException {
    if (!UnifiedGameLedgerRepository.enabled()) {
      return;
    }
    validateCreditArgs(opcode, accountId, sourceSystem, cashCredit, boundCredit, cashAfter, boundAfter);
    assertAccountBalances(connection, accountId, cashCredit, boundCredit, cashAfter, boundAfter);
    UnifiedGameLedgerRepository ledger = new UnifiedGameLedgerRepository(connection, opcode, requestKey);
    if (cashCredit > 0) {
      ledger.grantAccount(accountId, sourceSystem, ASSET_CASH_POINT, cashCredit, cashAfter);
    }
    if (boundCredit > 0) {
      ledger.grantAccount(accountId, sourceSystem, ASSET_BOUND_CASH, boundCredit, boundAfter);
    }
  }

  private static void validateCreditArgs(
      int opcode,
      long accountId,
      String sourceSystem,
      long cashCredit,
      long boundCredit,
      long cashAfter,
      long boundAfter) {
    if (opcode < 1 || opcode > 65535 || accountId <= 0 || sourceSystem == null || sourceSystem.isBlank()) {
      throw new BusinessRejectionException("Invalid cash journal metadata");
    }
    if (cashCredit < 0 || boundCredit < 0 || (cashCredit == 0 && boundCredit == 0)
        || cashCredit > Integer.MAX_VALUE || boundCredit > Integer.MAX_VALUE) {
      throw new BusinessRejectionException("Invalid cash journal credit amount");
    }
    if ((cashCredit > 0 && (cashAfter < 0 || cashAfter > Integer.MAX_VALUE))
        || (boundCredit > 0 && (boundAfter < 0 || boundAfter > Integer.MAX_VALUE))) {
      throw new BusinessRejectionException("Cash balance out of range after credit");
    }
  }

  private static void validateArgs(
      int opcode, long accountId, String sink, long cashCost, long boundCost, long cashAfter, long boundAfter) {
    if (opcode < 1 || opcode > 65535 || accountId <= 0 || sink == null || sink.isBlank()) {
      throw new BusinessRejectionException("Invalid cash journal metadata");
    }
    if (cashCost < 0 || boundCost < 0 || (cashCost == 0 && boundCost == 0)
        || cashCost > Integer.MAX_VALUE || boundCost > Integer.MAX_VALUE) {
      throw new BusinessRejectionException("Invalid cash journal debit amount");
    }
    if ((cashCost > 0 && cashAfter < 0) || (boundCost > 0 && boundAfter < 0)) {
      throw new BusinessRejectionException("Negative cash balance after debit");
    }
  }

  private static void assertAccountBalances(
      Connection connection, long accountId, long cashCost, long boundCost, long cashAfter, long boundAfter)
      throws SQLException {
    if (cashCost > 0) {
      long matched = scalar(connection, """
          SELECT count(*) FROM account WHERE id=? AND typeof(cash_point)='integer' AND cash_point=?
          """, accountId, cashAfter);
      if (matched != 1) {
        throw new BusinessRejectionException("Cash point postcondition failed");
      }
    }
    if (boundCost > 0) {
      long matched = scalar(connection, """
          SELECT count(*) FROM account WHERE id=? AND typeof(bound_cash_point)='integer' AND bound_cash_point=?
          """, accountId, boundAfter);
      if (matched != 1) {
        throw new BusinessRejectionException("Bound cash point postcondition failed");
      }
    }
  }

  public static final class ReplayKeyWindow {
    private record Entry(String scope, String fingerprint, String requestKey, long expiresAtMs) {}

    private final long windowMs;
    private final LongSupplier clockMs;
    private final ConcurrentHashMap<String, Entry> entries = new ConcurrentHashMap<>();

    public ReplayKeyWindow() {
      this(DEFAULT_REPLAY_WINDOW_MS, System::currentTimeMillis);
    }

    public ReplayKeyWindow(long windowMs, LongSupplier clockMs) {
      this.windowMs = Math.max(1L, windowMs);
      this.clockMs = clockMs == null ? System::currentTimeMillis : clockMs;
    }

    public String resolve(String prefix, String actorKey, String scope, String fingerprint) {
      long nowMs = this.clockMs.getAsLong();
      if (this.entries.size() > MAX_REPLAY_ENTRIES) {
        this.entries.entrySet().removeIf(entry -> nowMs >= entry.getValue().expiresAtMs());
      }
      String safeScope = scope == null ? "" : scope;
      String safeFingerprint = fingerprint == null ? "" : fingerprint;
      String mapKey = prefix + ":" + actorKey;
      long bucket = Math.floorDiv(nowMs, this.windowMs);
      Entry active =
          this.entries.compute(
              mapKey,
              (id, previous) -> {
                if (previous != null
                    && nowMs < previous.expiresAtMs()
                    && previous.scope().equals(safeScope)
                    && previous.fingerprint().equals(safeFingerprint)) {
                  return previous;
                }
                String key =
                    prefix + ":" + safeScope + ":" + actorKey + ":" + safeFingerprint + ":" + bucket;
                return new Entry(safeScope, safeFingerprint, key, nowMs + this.windowMs);
              });
      return active.requestKey();
    }
  }
}
