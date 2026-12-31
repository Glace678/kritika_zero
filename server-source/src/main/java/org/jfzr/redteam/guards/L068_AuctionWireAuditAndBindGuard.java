// 【模块职责】提供拍卖行 Wire 事务外拦截审计落盘执行器与实例级绑定材料 fail-closed 校验器。
// 【上游入口与下游输出】供 AuctionMarket/AuctionEscrow 次日 1 行挂载调用；经由 P12MarketAudit 独立写审计并校验 character_inventory.is_bound。
// 【线程模型与不变量】无共享可变状态；事务内拦截异常回滚后再独立写审计，审计失败不吞原安全异常；缺失列或异常值一律 fail-closed 拒绝。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改后运行 L068_AuctionWireGuardTest 与 P12MarketAuditAntiWashRegression，严禁弱化 fail-closed 判定。

package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import org.jfzr.data.Database;
import org.jfzr.economy.TradeModels;
import org.jfzr.feature.P12MarketAudit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class L068_AuctionWireAuditAndBindGuard {
  private static final Logger LOG =
      LoggerFactory.getLogger(L068_AuctionWireAuditAndBindGuard.class);
  private static final String INVENTORY_TABLE = "character_inventory";
  private static final String IS_BOUND_COLUMN = "is_bound";
  private static final String QUERY_IS_BOUND_SQL =
      "SELECT typeof(is_bound), is_bound FROM character_inventory WHERE character_id=? AND id=?";

  @FunctionalInterface
  public interface AuditWork<T> {
    T run() throws Exception;
  }

  private L068_AuctionWireAuditAndBindGuard() {}

  /**
   * 包裹包含业务事务的调用：若业务事务因同账号对倒或异常价硬拦截而回滚并抛出安全异常，
   * 在独立事务中补记 p12_market_audit_log 审计行，并始终向上重抛原始安全异常。
   */
  public static <T> T runWithOutOfTxAudit(Database db, AuditWork<T> txWork) throws Exception {
    return runWithOutOfTxAudit(db, null, txWork);
  }

  /**
   * 包裹处于未提交事务内的业务动作：捕获同账号或异常价拦截异常后，先回滚 activeTxConn
   * 释放 SQLite 写锁，再于独立连接/事务落盘审计行，并始终向上重抛原始安全异常。
   */
  public static <T> T runWithOutOfTxAudit(
      Database db, Connection activeTxConn, AuditWork<T> work) throws Exception {
    if (work == null) {
      throw new IllegalArgumentException("Auction audit work must not be null");
    }
    try {
      return work.run();
    } catch (P12MarketAudit.SameAccountTradeException blocked) {
      rollbackQuietly(activeTxConn);
      persistSameAccountAudit(db, blocked);
      throw blocked;
    } catch (P12MarketAudit.AbnormalPriceBlockedException blocked) {
      rollbackQuietly(activeTxConn);
      persistAbnormalPriceAudit(db, blocked);
      throw blocked;
    }
  }

  /**
   * 针对 character_inventory 指定 (character_id, id) 行执行实例级绑定校验。
   * 仅当表与 is_bound 列存在、目标行存在且 is_bound 为整型 0 时放行；缺失列、NULL 或非 0 值一律 fail-closed 拒绝。
   */
  public static void assertMaterialUnbound(Connection connection, long ownerId, long rowId)
      throws SQLException {
    if (connection == null || ownerId <= 0L || rowId <= 0L) {
      throw new IllegalArgumentException(
          "Fail-closed: invalid connection or inventory coordinates for material bind check");
    }
    if (!TradeModels.tableExists(connection, INVENTORY_TABLE)
        || !TradeModels.columnExists(connection, INVENTORY_TABLE, IS_BOUND_COLUMN)) {
      throw new IllegalArgumentException(
          "Fail-closed: character_inventory.is_bound column is missing");
    }
    verifyRowUnbound(connection, ownerId, rowId);
  }

  private static void verifyRowUnbound(Connection connection, long ownerId, long rowId)
      throws SQLException {
    try (PreparedStatement ps = connection.prepareStatement(QUERY_IS_BOUND_SQL)) {
      ps.setLong(1, ownerId);
      ps.setLong(2, rowId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          throw new IllegalArgumentException(
              "Fail-closed: material inventory row not found (rowId=" + rowId + ")");
        }
        String valueType = rs.getString(1);
        long isBound = rs.getLong(2);
        if (!"integer".equalsIgnoreCase(valueType) || isBound != 0L) {
          throw new IllegalArgumentException(
              "Bound or invalid material cannot be listed on auction (rowId="
                  + rowId + ", type=" + valueType + ", isBound=" + isBound + ")");
        }
      }
    }
  }

  private static void rollbackQuietly(Connection activeTxConn) {
    if (activeTxConn == null) {
      return;
    }
    try {
      if (activeTxConn.isClosed()) {
        return;
      }
      if (!activeTxConn.getAutoCommit()) {
        activeTxConn.rollback();
        return;
      }
      rollbackRawSqliteTx(activeTxConn);
    } catch (SQLException rollbackError) {
      LOG.warn(
          "[l068-audit-guard] Failed to rollback business tx before out-of-tx audit: {}",
          rollbackError.getMessage());
    }
  }

  private static void rollbackRawSqliteTx(Connection activeTxConn) {
    try (Statement st = activeTxConn.createStatement()) {
      st.execute("ROLLBACK");
    } catch (SQLException noActiveTx) {
      LOG.debug(
          "[l068-audit-guard] No active raw SQLite tx to rollback: {}",
          noActiveTx.getMessage());
    }
  }

  private static void persistSameAccountAudit(
      Database db, P12MarketAudit.SameAccountTradeException blocked) {
    if (db == null) {
      LOG.warn(
          "[l068-audit-guard] Cannot persist SAME_ACCOUNT_BLOCK audit (db=null, channel={}, refId={})",
          blocked.channel(), blocked.refId());
      return;
    }
    try {
      P12MarketAudit.recordAuditEvent(
          db,
          "SAME_ACCOUNT_BLOCK",
          blocked.channel(),
          blocked.refId(),
          blocked.sellerId(),
          blocked.buyerId(),
          "",
          0L,
          0L,
          0.0,
          true,
          "same-account auction buyout blocked");
    } catch (RuntimeException auditFailure) {
      LOG.warn(
          "[l068-audit-guard] Out-of-tx SAME_ACCOUNT_BLOCK audit write failed (channel={}, refId={}): {}",
          blocked.channel(), blocked.refId(), auditFailure.getMessage());
    }
  }

  private static void persistAbnormalPriceAudit(
      Database db, P12MarketAudit.AbnormalPriceBlockedException blocked) {
    if (db == null) {
      LOG.warn(
          "[l068-audit-guard] Cannot persist ABNORMAL_PRICE audit (db=null, channel={}, refId={})",
          blocked.channel(), blocked.refId());
      return;
    }
    try {
      P12MarketAudit.recordAuditEvent(
          db,
          "ABNORMAL_PRICE",
          blocked.channel(),
          blocked.refId(),
          blocked.sellerId(),
          blocked.buyerId(),
          blocked.itemId(),
          blocked.unitPrice(),
          blocked.referencePrice(),
          blocked.deviationRatio(),
          true,
          "hard-blocked by price deviation threshold");
    } catch (RuntimeException auditFailure) {
      LOG.warn(
          "[l068-audit-guard] Out-of-tx ABNORMAL_PRICE audit write failed (channel={}, refId={}): {}",
          blocked.channel(), blocked.refId(), auditFailure.getMessage());
    }
  }
}
