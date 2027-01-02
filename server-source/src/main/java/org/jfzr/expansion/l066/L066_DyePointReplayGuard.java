// 【模块职责】L066 染色点数购买(0xE036)短窗防重放、业务异常安全拦截与统一复式总账补写守卫。
// 【上游入口与下游输出】供 0xE036 路由或回归测试调用；下游委托 SessionValuesDao 四参 buyDye 与 UnifiedGameLedgerRepository。
// 【线程模型与不变量】ReplayKeyWindow 线程安全；写事务采用 WriteTxn.withFiveSecondWait，同一短窗同人同商品至多扣款一次。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改防重放键或总账记账后，运行 L066_DyePointReplayFuzzTest 验证全场景与并发。

package org.jfzr.expansion.l066;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Objects;
import java.util.function.LongSupplier;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.data.dao.SessionValuesDao;
import org.jfzr.economy.zenith.CashPointJournal;
import org.jfzr.economy.zenith.UnifiedGameLedgerRepository;
import org.jfzr.feature.WriteTxn;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class L066_DyePointReplayGuard {
  public static final int OPCODE_DYE_PURCHASE = 0xE036;
  public static final String LEDGER_SINK = "dye_point";
  public static final String LEDGER_ASSET_CASH_POINT = "CASH_POINT";

  public static final String CODE_OK = "OK";
  public static final String CODE_DUPLICATE = "DUPLICATE";
  public static final String CODE_REJECTED = "REJECTED";

  private static final Logger LOG = LoggerFactory.getLogger(L066_DyePointReplayGuard.class);
  private static final String SQL_READ_CASH = "SELECT cash_point FROM account WHERE id=?";
  private static final String SQL_READ_DYE = "SELECT points FROM account_dye_point WHERE account_id=?";

  private final CashPointJournal.ReplayKeyWindow replayWindow;

  public L066_DyePointReplayGuard() {
    this(CashPointJournal.DEFAULT_REPLAY_WINDOW_MS, System::currentTimeMillis);
  }

  public L066_DyePointReplayGuard(long windowMs, LongSupplier clockMs) {
    this(new CashPointJournal.ReplayKeyWindow(windowMs, clockMs));
  }

  public L066_DyePointReplayGuard(CashPointJournal.ReplayKeyWindow replayWindow) {
    this.replayWindow = Objects.requireNonNull(replayWindow, "replayWindow must not be null");
  }

  public record PurchaseResult(
      boolean success,
      String code,
      String message,
      String requestKey,
      SessionValuesDao.DyePurchase purchase,
      boolean unifiedLedgerWritten) {}

  public CashPointJournal.ReplayKeyWindow replayWindow() {
    return this.replayWindow;
  }

  public String resolveRequestKey(long accountId, long characterId, long product) {
    return SessionValuesDao.resolveDyeRequestKey(this.replayWindow, accountId, characterId, product);
  }

  public PurchaseResult purchase(Database db, long accountId, long characterId, long product) {
    validatePurchaseArgs(db, accountId, product);
    String requestKey = resolveRequestKey(accountId, characterId, product);
    SessionValuesDao.DyePurchase buyResult;
    try {
      buyResult = new SessionValuesDao(db).buyDye(accountId, characterId, product, requestKey);
    } catch (BusinessRejectionException rejected) {
      LOG.warn(
          "[l066-dye] 0xE036 replay/business rejection account={} char={} product={} key={}: {}",
          accountId,
          characterId,
          product,
          requestKey,
          rejected.getMessage());
      SessionValuesDao.DyePurchase snapshot = readWalletSnapshot(db, accountId);
      String reason = rejected.getMessage() == null ? "Duplicate dye purchase" : rejected.getMessage();
      return new PurchaseResult(false, CODE_DUPLICATE, reason, requestKey, snapshot, false);
    }

    if (!buyResult.success()) {
      return new PurchaseResult(false, CODE_REJECTED, "Dye purchase rejected", requestKey, buyResult, false);
    }

    boolean ledgerWritten = recordUnifiedLedgerIfEnabled(db, accountId, requestKey, buyResult);
    return new PurchaseResult(true, CODE_OK, CODE_OK, requestKey, buyResult, ledgerWritten);
  }

  private static void validatePurchaseArgs(Database db, long accountId, long product) {
    if (db == null) {
      throw new IllegalArgumentException("Database must not be null");
    }
    if (accountId <= 0L) {
      throw new IllegalArgumentException("Invalid accountId: " + accountId);
    }
    if (product <= 0L) {
      throw new IllegalArgumentException("Invalid product: " + product);
    }
  }

  private static boolean recordUnifiedLedgerIfEnabled(
      Database db, long accountId, String requestKey, SessionValuesDao.DyePurchase purchase) {
    if (!UnifiedGameLedgerRepository.enabled()) {
      return false;
    }
    try (Connection connection = db.open();
        WriteTxn tx = WriteTxn.withFiveSecondWait(connection)) {
      UnifiedGameLedgerRepository ledger =
          new UnifiedGameLedgerRepository(connection, OPCODE_DYE_PURCHASE, requestKey);
      ledger.consumeAccount(
          accountId, LEDGER_SINK, LEDGER_ASSET_CASH_POINT, purchase.price(), purchase.cash());
      tx.commit();
      return true;
    } catch (BusinessRejectionException duplicateLedger) {
      LOG.warn(
          "[l066-dye] unified ledger already recorded key={}: {}",
          requestKey,
          duplicateLedger.getMessage());
      return false;
    } catch (SQLException failure) {
      throw new IllegalStateException("Record unified dye purchase ledger failed", failure);
    }
  }

  private static SessionValuesDao.DyePurchase readWalletSnapshot(Database db, long accountId) {
    try (Connection connection = db.open()) {
      int cash = queryIntOrDefault(connection, SQL_READ_CASH, accountId, 0);
      int dyePoints = queryIntOrDefault(connection, SQL_READ_DYE, accountId, 0);
      return new SessionValuesDao.DyePurchase(false, dyePoints, dyePoints, 0, cash);
    } catch (SQLException failure) {
      throw new IllegalStateException("Read dye wallet snapshot failed", failure);
    }
  }

  private static int queryIntOrDefault(
      Connection connection, String sql, long accountId, int fallback) throws SQLException {
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setLong(1, accountId);
      try (ResultSet rows = stmt.executeQuery()) {
        if (!rows.next()) {
          return fallback;
        }
        return rows.getInt(1);
      }
    }
  }
}
