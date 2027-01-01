// 【模块职责】提供交易终态回滚 CAS、银行扣包 stack_count CAS、背包丢弃 CAS 与内存交易索引 CAS 清理守卫。
// 【上游入口与下游输出】供 TradeSettlement、BankItemTransfers、InventoryActionDao、TradeEscrowBook 单行接线调用。
// 【线程模型与不变量】纯静态无共享可变状态；DB 写操作运行于调用方事务内，CAS 冲突立即抛出异常阻断静默覆写。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更终态语义或 SQL 谓词后必须复跑 L076_TerminalAndDebitCasTest。

package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.concurrent.ConcurrentMap;

/**
 * L076 零冲突终态与扣包 CAS 防御胶囊。
 *
 * <p>集中收敛四类并发覆写缺口：
 * <ul>
 *   <li>{@link #markRolledBackWithTerminalCas}：禁止将已 {@code COMMITTED} 交易篡改为 {@code ROLLED_BACK}，
 *       同时对已 {@code ROLLED_BACK} 交易保持幂等返回 {@code 0}；</li>
 *   <li>{@link #debitBagWithStackCas}：银行存仓扣包强制 {@code AND stack_count=? AND equipped=0}；</li>
 *   <li>{@link #updateDiscardedStackWithCas}：背包丢弃强制 {@code AND stack_count=? AND equipped=0}；</li>
 *   <li>{@link #removeTradeCas} 与 {@link #removeCharTradeIndexCas}：仅在主表 CAS 移除成功或预期匹配时清理角色索引。</li>
 * </ul>
 */
public final class L076_TerminalAndDebitCasGuard {
  private static final String STATUS_COMMITTED = "COMMITTED";
  private static final String STATUS_ROLLED_BACK = "ROLLED_BACK";

  private static final String ROLLBACK_TERMINAL_CAS_SQL =
      "UPDATE trade_sessions SET status='ROLLED_BACK',version=version+1,updated_at=? "
          + "WHERE trade_id=? AND status NOT IN ('COMMITTED','ROLLED_BACK')";
  private static final String QUERY_TRADE_STATUS_SQL =
      "SELECT status FROM trade_sessions WHERE trade_id=?";

  private static final String DEBIT_BAG_DELETE_CAS_SQL =
      "DELETE FROM character_inventory "
          + "WHERE id=? AND character_id=? AND stack_count=? AND equipped=0";
  private static final String DEBIT_BAG_UPDATE_CAS_SQL =
      "UPDATE character_inventory SET stack_count=? "
          + "WHERE id=? AND character_id=? AND stack_count=? AND equipped=0";

  private static final String DISCARD_DELETE_CAS_SQL =
      "DELETE FROM character_inventory "
          + "WHERE id=? AND character_id=? AND tab=? AND equipped=0 AND stack_count=?";
  private static final String DISCARD_UPDATE_CAS_SQL =
      "UPDATE character_inventory SET stack_count=? "
          + "WHERE id=? AND character_id=? AND tab=? AND equipped=0 AND stack_count=?";

  private L076_TerminalAndDebitCasGuard() {}

  /**
   * 以终态 CAS 谓词将活跃交易推进至 {@code ROLLED_BACK}。
   *
   * <p>语义区分：
   * <ul>
   *   <li>原状态为非终态（如 {@code PENDING}/{@code OPEN}/{@code FIRST_CONFIRMED}）：更新成功并返回 {@code 1}；</li>
   *   <li>原状态已为 {@code ROLLED_BACK}：幂等重试安全返回 {@code 0}，不递增 {@code version}；</li>
   *   <li>原状态已为 {@code COMMITTED} 或交易不存在：立即抛出 {@link IllegalStateException} 阻断覆写。</li>
   * </ul>
   */
  public static int markRolledBackWithTerminalCas(
      Connection conn, String tradeId, long updatedAtEpochSec) throws SQLException {
    if (conn == null || tradeId == null || tradeId.isBlank() || updatedAtEpochSec < 0L) {
      throw new IllegalArgumentException(
          "Invalid rollback CAS args: tradeId=" + tradeId + ", updatedAt=" + updatedAtEpochSec);
    }
    int affected = executeRollbackCasUpdate(conn, tradeId, updatedAtEpochSec);
    if (affected == 1) {
      return 1;
    }
    if (affected != 0) {
      throw new IllegalStateException(
          "Unexpected rollback CAS affected rows=" + affected + " for tradeId=" + tradeId);
    }
    String currentStatus = queryTradeStatus(conn, tradeId);
    if (STATUS_ROLLED_BACK.equals(currentStatus)) {
      return 0;
    }
    if (STATUS_COMMITTED.equals(currentStatus)) {
      throw new IllegalStateException(
          "Refused to roll back terminal COMMITTED trade: tradeId=" + tradeId);
    }
    throw new IllegalStateException(
        "Trade rollback CAS failed: tradeId=" + tradeId + ", currentStatus=" + currentStatus);
  }

  /**
   * 以 {@code stack_count} 与 {@code equipped=0} 乐观并发谓词扣减背包物品（供 {@code BankItemTransfers.debitBag} 调用）。
   *
   * @return 扣减后剩余堆叠数（全量删除返回 {@code 0}，部分扣减返回 {@code expectedStack - debitCount}）
   */
  public static int debitBagWithStackCas(
      Connection conn, long characterId, long rowId, int expectedStack, int debitCount)
      throws SQLException {
    validateDebitBagArgs(conn, characterId, rowId, expectedStack, debitCount);
    int remaining = expectedStack - debitCount;
    int affected =
        remaining == 0
            ? executeDebitDelete(conn, rowId, characterId, expectedStack)
            : executeDebitUpdate(conn, remaining, rowId, characterId, expectedStack);
    if (affected != 1) {
      throw new IllegalStateException(
          "Bag debit stack_count CAS conflict: characterId="
              + characterId
              + ", rowId="
              + rowId
              + ", expectedStack="
              + expectedStack
              + ", debitCount="
              + debitCount);
    }
    return remaining;
  }

  /**
   * 以 {@code tab}、{@code equipped=0} 与 {@code stack_count} 乐观并发谓词执行背包丢弃扣减
   * （供 {@code InventoryActionDao.updateDiscardedStack} 调用）。
   *
   * @return 丢弃后剩余堆叠数（全量删除返回 {@code 0}，部分丢弃返回 {@code remaining}）
   */
  public static int updateDiscardedStackWithCas(
      Connection conn,
      long characterId,
      long rowId,
      int tab,
      int expectedStack,
      int remaining)
      throws SQLException {
    validateDiscardArgs(conn, characterId, rowId, tab, expectedStack, remaining);
    int affected =
        remaining == 0
            ? executeDiscardDelete(conn, rowId, characterId, tab, expectedStack)
            : executeDiscardUpdate(conn, remaining, rowId, characterId, tab, expectedStack);
    if (affected != 1) {
      throw new IllegalStateException(
          "Discard stack_count CAS conflict: characterId="
              + characterId
              + ", rowId="
              + rowId
              + ", tab="
              + tab
              + ", expectedStack="
              + expectedStack
              + ", remaining="
              + remaining);
    }
    return remaining;
  }

  /**
   * 仅在 {@code tradesById.remove(tradeId, expectedEscrow)} CAS 返回 {@code true} 时，
   * 以严格 CAS 方式移除 {@code initiatorId}/{@code partnerId} 对应的 {@code charToTrade} 映射。
   *
   * @return {@code true} 表示本次调用赢得了主表 CAS 移除并完成了角色索引清理；{@code false} 表示未命中或已变更
   */
  public static <V> boolean removeTradeCas(
      ConcurrentMap<String, V> tradesById,
      ConcurrentMap<Integer, String> charToTrade,
      String tradeId,
      V expectedEscrow,
      int initiatorId,
      int partnerId) {
    if (tradesById == null || tradeId == null || tradeId.isEmpty() || expectedEscrow == null) {
      return false;
    }
    if (!tradesById.remove(tradeId, expectedEscrow)) {
      return false;
    }
    if (charToTrade != null) {
      removeCharTradeIndexCas(charToTrade, initiatorId, tradeId);
      removeCharTradeIndexCas(charToTrade, partnerId, tradeId);
    }
    return true;
  }

  /**
   * 以严格值匹配 CAS 移除单条角色到交易号映射，避免断线清理误删并发新开交易（供 {@code TradeEscrowBook.cancelInMemoryForCharacter} 调用）。
   */
  public static boolean removeCharTradeIndexCas(
      ConcurrentMap<Integer, String> charToTrade, int charId, String expectedTradeId) {
    if (charToTrade == null || charId <= 0
        || expectedTradeId == null || expectedTradeId.isEmpty()) {
      return false;
    }
    return charToTrade.remove(charId, expectedTradeId);
  }

  private static int executeRollbackCasUpdate(
      Connection conn, String tradeId, long updatedAtEpochSec) throws SQLException {
    try (PreparedStatement stmt = conn.prepareStatement(ROLLBACK_TERMINAL_CAS_SQL)) {
      stmt.setLong(1, updatedAtEpochSec);
      stmt.setString(2, tradeId);
      return stmt.executeUpdate();
    }
  }

  private static String queryTradeStatus(Connection conn, String tradeId) throws SQLException {
    try (PreparedStatement stmt = conn.prepareStatement(QUERY_TRADE_STATUS_SQL)) {
      stmt.setString(1, tradeId);
      try (ResultSet rows = stmt.executeQuery()) {
        return rows.next() ? rows.getString(1) : null;
      }
    }
  }

  private static void validateDebitBagArgs(
      Connection conn, long characterId, long rowId, int expectedStack, int debitCount) {
    if (conn == null || characterId <= 0L || rowId <= 0L) {
      throw new IllegalArgumentException(
          "Invalid debitBag target: characterId=" + characterId + ", rowId=" + rowId);
    }
    if (expectedStack <= 0 || debitCount <= 0 || debitCount > expectedStack) {
      throw new IllegalArgumentException(
          "Invalid debitBag count: expectedStack=" + expectedStack + ", debitCount=" + debitCount);
    }
  }

  private static int executeDebitDelete(
      Connection conn, long rowId, long characterId, int expectedStack) throws SQLException {
    try (PreparedStatement stmt = conn.prepareStatement(DEBIT_BAG_DELETE_CAS_SQL)) {
      stmt.setLong(1, rowId);
      stmt.setLong(2, characterId);
      stmt.setInt(3, expectedStack);
      return stmt.executeUpdate();
    }
  }

  private static int executeDebitUpdate(
      Connection conn, int remaining, long rowId, long characterId, int expectedStack)
      throws SQLException {
    try (PreparedStatement stmt = conn.prepareStatement(DEBIT_BAG_UPDATE_CAS_SQL)) {
      stmt.setInt(1, remaining);
      stmt.setLong(2, rowId);
      stmt.setLong(3, characterId);
      stmt.setInt(4, expectedStack);
      return stmt.executeUpdate();
    }
  }

  private static void validateDiscardArgs(
      Connection conn, long characterId, long rowId, int tab, int expectedStack, int remaining) {
    if (conn == null || characterId <= 0L || rowId <= 0L || tab < 0) {
      throw new IllegalArgumentException(
          "Invalid discard target: characterId="
              + characterId
              + ", rowId="
              + rowId
              + ", tab="
              + tab);
    }
    if (expectedStack <= 0 || remaining < 0 || remaining >= expectedStack) {
      throw new IllegalArgumentException(
          "Invalid discard stack transition: expectedStack="
              + expectedStack
              + ", remaining="
              + remaining);
    }
  }

  private static int executeDiscardDelete(
      Connection conn, long rowId, long characterId, int tab, int expectedStack)
      throws SQLException {
    try (PreparedStatement stmt = conn.prepareStatement(DISCARD_DELETE_CAS_SQL)) {
      stmt.setLong(1, rowId);
      stmt.setLong(2, characterId);
      stmt.setInt(3, tab);
      stmt.setInt(4, expectedStack);
      return stmt.executeUpdate();
    }
  }

  private static int executeDiscardUpdate(
      Connection conn, int remaining, long rowId, long characterId, int tab, int expectedStack)
      throws SQLException {
    try (PreparedStatement stmt = conn.prepareStatement(DISCARD_UPDATE_CAS_SQL)) {
      stmt.setInt(1, remaining);
      stmt.setLong(2, rowId);
      stmt.setLong(3, characterId);
      stmt.setInt(4, tab);
      stmt.setInt(5, expectedStack);
      return stmt.executeUpdate();
    }
  }
}
