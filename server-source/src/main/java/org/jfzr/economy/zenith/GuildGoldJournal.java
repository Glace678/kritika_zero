/* 【模块职责】把真实普通公会创建费记入统一金币双录。
 * 【上游入口与下游输出】GuildDao 成功建公会并插入 MASTER 后调用，转入 system:guild_creation。
 * 【线程模型与不变量】仅使用创建公会的原写事务；钱包实读与费用一致才记账。
 * 【安全修改指南】不能将预览、已有公会、失败请求、免费创建或新手公会调和当作付费创建。
 */

package org.jfzr.economy.zenith;

import static org.jfzr.economy.zenith.UnifiedGameLedgerRepository.scalar;

import java.sql.Connection;
import java.sql.SQLException;

public final class GuildGoldJournal {
  private static final int CREATE_GUILD = 0x1080;

  private GuildGoldJournal() {}

  public static void record(Connection connection, long owner, long guild, long before, long cost)
      throws SQLException {
    String sql = "SELECT gold FROM game_character WHERE id=? AND typeof(gold)='integer'";
    long after = scalar(connection, sql, owner);
    if (guild <= 0 || cost <= 0 || after < 0 || Math.subtractExact(before, after) != cost) {
      throw new SQLException("Unbalanced ordinary guild creation fee");
    }
    var ledger = new UnifiedGameLedgerRepository(connection, CREATE_GUILD, "guild:creation:gold:" + guild);
    ledger.consume(owner, "guild_creation", "GOLD", 0, cost, after);
  }

  public static void recordExpense(
      Connection connection, long owner, int opcode, String sink, String requestKey, long cost)
      throws SQLException {
    if (!UnifiedGameLedgerRepository.enabled() || cost <= 0L) {
      return;
    }
    String sql = "SELECT gold FROM game_character WHERE id=? AND typeof(gold)='integer'";
    long after = scalar(connection, sql, owner);
    if (after < 0L) {
      throw new SQLException("Unbalanced guild gold expense");
    }
    var ledger = new UnifiedGameLedgerRepository(connection, opcode, requestKey);
    ledger.consume(owner, sink, "GOLD", 0L, cost, after);
  }
}
