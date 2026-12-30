// 【模块职责】L067 交易钻石向上取整计税（防零税拆单）与同账号跨角色交易阻断独立防护胶囊。
// 【上游入口与下游输出】供 TradeTransactionService 计税与目标校验 1 行委托调用，只读查询 game_character.account_id。
// 【线程模型与不变量】无状态纯函数与只读 SQL 校验，遵循调用方事务连接；1..20 钻最低收 1 钻税，同账号或异常角色一律 fail-closed 拒绝。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整税率分母或账号校验后，必须编译 server.jar 并复跑 org.jfzr.redteam.fuzz.TradeEscrowTamperFuzzTest。

package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;

public final class L067_TradeTaxAndAccountGuard {
  public static final long DIA_FEE_DIVISOR = 20L;

  private static final String QUERY_ACTIVE_ACCOUNT_SQL =
      "SELECT account_id FROM game_character WHERE id = ? AND delete_at IS NULL LIMIT 1";

  private L067_TradeTaxAndAccountGuard() {}

  /** 防溢出向上取整钻石税计算：0 钻免税，负数 fail-closed 拒绝，正数按 ceil(diaAmount / 20) 计税。 */
  public static long calculateDiaFeeCeil(long diaAmount) {
    if (diaAmount < 0L) {
      throw new IllegalArgumentException("Diamond amount must be non-negative: " + diaAmount);
    }
    if (diaAmount == 0L) {
      return 0L;
    }
    return (diaAmount - 1L) / DIA_FEE_DIVISOR + 1L;
  }

  /** 校验正数钻石报价扣税后净得大于 0，避免 1 钻交易税后净得 0 钻的空净得报价。 */
  public static void assertPositiveNetDiaOffer(long diaAmount) {
    long fee = calculateDiaFeeCeil(diaAmount);
    if (diaAmount > 0L && diaAmount - fee <= 0L) {
      throw new IllegalArgumentException(
          "Diamond trade offer yields zero net amount after fee: amount="
              + diaAmount
              + ", fee="
              + fee);
    }
  }

  /** 校验交易发起方与目标方为不同账号的活跃角色（int 角色 ID 重载）。 */
  public static void assertDistinctAccounts(Connection connection, int initiatorId, int targetId)
      throws SQLException {
    assertDistinctAccounts(connection, (long) initiatorId, (long) targetId);
  }

  /** 校验交易发起方与目标方为不同账号的活跃角色（long 角色 ID 重载，适配 TradeTransactionService）。 */
  public static void assertDistinctAccounts(Connection connection, long initiatorId, long targetId)
      throws SQLException {
    if (connection == null) {
      throw new IllegalArgumentException("Database connection is required");
    }
    if (initiatorId <= 0L || targetId <= 0L) {
      throw new IllegalArgumentException(
          "Invalid trade character ids: initiatorId=" + initiatorId + ", targetId=" + targetId);
    }
    if (initiatorId == targetId) {
      throw new IllegalArgumentException("Cannot initiate trade with self: " + initiatorId);
    }
    long initiatorAccountId = requireActiveAccountId(connection, initiatorId);
    long targetAccountId = requireActiveAccountId(connection, targetId);
    if (initiatorAccountId == targetAccountId) {
      throw new IllegalArgumentException(
          "Same-account cross-character trade is forbidden: accountId=" + initiatorAccountId);
    }
  }

  private static long requireActiveAccountId(Connection connection, long characterId)
      throws SQLException {
    try (PreparedStatement stmt = connection.prepareStatement(QUERY_ACTIVE_ACCOUNT_SQL)) {
      stmt.setLong(1, characterId);
      try (ResultSet rows = stmt.executeQuery()) {
        if (!rows.next()) {
          throw new IllegalArgumentException("Inactive or unknown character: " + characterId);
        }
        long accountId = rows.getLong(1);
        if (rows.wasNull()) {
          throw new IllegalArgumentException("Character missing account_id: " + characterId);
        }
        return accountId;
      }
    }
  }
}
