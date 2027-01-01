/* 【模块职责】将普通副本实际到账的正金币记入主账。
 * 【上游入口与下游输出】StageSettlementDao 核验完整关卡收据后调用；金币由 system:stage_clear 转给角色。
 * 【线程模型与不变量】必须使用原领奖写事务；同一角色和副本运行仅有一次到账，不另行变更钱包。
 * 【安全修改指南】不为经验、付费点数或物品记假金币；历史、重领、零额度及回退模式不补录。
 */

package org.jfzr.economy.zenith;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.protocol.StageSettlementCodec;

public final class StageGoldJournal {
  private static final int CLEAR_OPCODE = 0x3BBF;

  private StageGoldJournal() {}

  public static void record(
      Connection connection, long owner, String run, long before, long after, long expected)
      throws SQLException {
    post(connection, StageSettlementCodec.REQUEST, "stage:ordinary-gold:", owner, run, before, after, expected);
  }

  public static void recordClear(
      Connection connection, long owner, String run, long before, long after, long expected)
      throws SQLException {
    post(connection, CLEAR_OPCODE, "stage:clear-gold:", owner, run, before, after, expected);
  }

  public static void recordSoloCash(
      Connection connection,
      long accountId,
      long owner,
      String run,
      long before,
      long after,
      long expected)
      throws SQLException {
    postAccount(
        connection,
        StageSettlementCodec.REQUEST,
        "stage:solo-cash:",
        accountId,
        owner,
        run,
        "CASH_POINT",
        before,
        after,
        expected);
  }

  public static void recordSoloBoundCash(
      Connection connection,
      long accountId,
      long owner,
      String run,
      long before,
      long after,
      long expected)
      throws SQLException {
    postAccount(
        connection,
        StageSettlementCodec.REQUEST,
        "stage:solo-bound:",
        accountId,
        owner,
        run,
        "BOUND_CASH",
        before,
        after,
        expected);
  }

  private static void post(
      Connection connection,
      int opcode,
      String keyPrefix,
      long owner,
      String run,
      long before,
      long after,
      long expected)
      throws SQLException {
    if (owner <= 0L || run == null || run.isBlank() || before < 0L || after < 0L) {
      throw new SQLException("Invalid unified stage gold parameters");
    }
    long actual;
    try {
      actual = Math.subtractExact(after, before);
    } catch (ArithmeticException overflow) {
      throw new SQLException("Stage gold delta overflow", overflow);
    }
    if (actual != expected || actual <= 0L) {
      throw new SQLException("Unbalanced unified stage gold");
    }
    String requestKey = keyPrefix + owner + ":" + run;
    if (StockIdentity.table(connection, "economy_ledger_tx")
        && UnifiedGameLedgerRepository.scalar(
            connection, "SELECT COUNT(*) FROM economy_ledger_tx WHERE request_key=?", requestKey)
            != 0L) {
      throw new BusinessRejectionException("Duplicate settlement");
    }
    assertCharacterGold(connection, owner, after);
    var ledger = new UnifiedGameLedgerRepository(connection, opcode, requestKey);
    ledger.grant(owner, "stage_clear", "GOLD", 0, actual, after);
  }

  private static void postAccount(
      Connection connection,
      int opcode,
      String keyPrefix,
      long accountId,
      long owner,
      String run,
      String asset,
      long before,
      long after,
      long expected)
      throws SQLException {
    if (accountId <= 0L || owner <= 0L || run == null || run.isBlank() || before < 0L || after < 0L) {
      throw new SQLException("Invalid unified stage " + asset + " parameters");
    }
    long actual;
    try {
      actual = Math.subtractExact(after, before);
    } catch (ArithmeticException overflow) {
      throw new SQLException("Stage " + asset + " delta overflow", overflow);
    }
    if (actual != expected || actual <= 0L) {
      throw new SQLException("Unbalanced unified stage " + asset);
    }
    String requestKey = keyPrefix + owner + ":" + run;
    if (StockIdentity.table(connection, "economy_ledger_tx")
        && UnifiedGameLedgerRepository.scalar(
            connection, "SELECT COUNT(*) FROM economy_ledger_tx WHERE request_key=?", requestKey)
            != 0L) {
      throw new BusinessRejectionException("Duplicate settlement");
    }
    assertAccountBalance(connection, accountId, asset, after);
    var ledger = new UnifiedGameLedgerRepository(connection, opcode, requestKey);
    ledger.grantAccount(accountId, "stage_clear", asset, actual, after);
  }

  private static void assertCharacterGold(Connection connection, long owner, long expectedGold)
      throws SQLException {
    long realGold;
    try (var statement = connection.prepareStatement("SELECT gold FROM game_character WHERE id=?")) {
      statement.setLong(1, owner);
      realGold = readRequiredBalance(
          statement, "Stage gold character missing", "Stage gold wallet value is null");
    }
    if (realGold != expectedGold) {
      throw new SQLException("Stage gold wallet postcondition mismatch");
    }
  }

  private static void assertAccountBalance(
      Connection connection, long accountId, String asset, long expectedBalance)
      throws SQLException {
    long realBalance;
    try (var statement = connection.prepareStatement(accountBalanceQuery(asset))) {
      statement.setLong(1, accountId);
      realBalance = readRequiredBalance(
          statement,
          "Stage " + asset + " account missing",
          "Stage " + asset + " wallet value is null");
    }
    if (realBalance != expectedBalance) {
      throw new SQLException("Stage " + asset + " wallet postcondition mismatch");
    }
  }

  private static String accountBalanceQuery(String asset) throws SQLException {
    if ("CASH_POINT".equals(asset)) {
      return "SELECT cash_point FROM account WHERE id=?";
    }
    if ("BOUND_CASH".equals(asset)) {
      return "SELECT bound_cash_point FROM account WHERE id=?";
    }
    throw new SQLException("Unsupported unified stage account asset: " + asset);
  }

  private static long readRequiredBalance(
      PreparedStatement statement, String missingMessage, String nullMessage) throws SQLException {
    try (var rows = statement.executeQuery()) {
      if (!rows.next()) {
        throw new SQLException(missingMessage);
      }
      long realBalance = rows.getLong(1);
      if (rows.wasNull()) {
        throw new SQLException(nullMessage);
      }
      return realBalance;
    }
  }
}
