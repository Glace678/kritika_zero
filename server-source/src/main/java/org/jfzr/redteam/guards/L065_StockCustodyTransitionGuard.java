/* 【模块职责】提供 7 表托管转移前/后唯一性守卫原语（区分永久销毁 0 与单点托管转移 1）及先删票据再写回背包的恢复编排。
 * 【上游入口与下游输出】供 DisassemblyJournal、TownStackSaleJournal、SalvageRecoveryVault 与 MerchantRecoveryVault 在同一 BEGIN IMMEDIATE 写事务内调用。
 * 【线程模型与不变量】不另开连接、不自提交；严格维护 StockIdentity 7 表反双花不变量——任意非零 UID 跨 7 表活跃托管总数绝不超过 1。
 * 【安全修改指南（供人类与轻量 AI 阅读）】禁止放宽双表冲突（count>=2）或零 UID 拒绝；修改后须全量编译并运行 L065_StockCustodyTransitionFuzzTest 与 L135StockIdentityCustodyTest。
 */

package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.zenith.StockIdentity;

public final class L065_StockCustodyTransitionGuard {
  public enum CustodyOutcome {
    /** 永久销毁：背包清零且不进入任何外部活跃托管表（7 表净计 0）。 */
    PERMANENT_DESTROY,
    /** 单点托管转移：背包清零且唯一转入单张外部活跃托管表（7 表净计 1）。 */
    TRANSFER_TO_CUSTODY,
    /** 部分扣减留存背包：原槽位仍有余量且 7 表净计 1。 */
    RETAIN_IN_BAG
  }

  @FunctionalInterface
  public interface SqlStep {
    void run() throws Exception;
  }

  @FunctionalInterface
  public interface SqlDeleteStep {
    int deleteRows() throws Exception;
  }

  private static final String SERIAL_EXPR =
      "COALESCE(NULLIF(((COALESCE(item_serial_hi,0)<<32) | (item_serial & 4294967295)),0),id)";
  private static final String COUNT_BAG_BY_UID =
      "SELECT count(*) FROM character_inventory WHERE " + SERIAL_EXPR + " = ?";

  private L065_StockCustodyTransitionGuard() {}

  /** 转移前校验：确认物品唯一归属指定角色背包且跨 7 表活跃托管总数为 1。 */
  public static void verifyBeforeTransition(
      Connection connection, long owner, long uid, String itemId, int expectedStack)
      throws SQLException {
    requireIdentityArgs(connection, owner, uid, itemId);
    if (expectedStack <= 0) {
      throw new IllegalArgumentException("Pre-transition stack count must be positive");
    }
    StockIdentity.assertStack(connection, owner, uid, itemId, expectedStack);
  }

  /** 转移后校验：按目标结果区分永久销毁（0）、单点托管转移（1）与留存背包（1）。 */
  public static void verifyAfterTransition(
      Connection connection,
      long owner,
      long uid,
      String itemId,
      int remaining,
      CustodyOutcome outcome)
      throws SQLException {
    requireIdentityArgs(connection, owner, uid, itemId);
    if (outcome == null) {
      throw new IllegalArgumentException("Custody outcome is required");
    }
    if (outcome == CustodyOutcome.RETAIN_IN_BAG) {
      if (remaining <= 0) {
        throw new BusinessRejectionException("Retained bag stack must have positive remaining count");
      }
      StockIdentity.assertStack(connection, owner, uid, itemId, remaining);
      return;
    }
    if (remaining != 0) {
      throw new BusinessRejectionException("Removed bag item must have zero remaining count");
    }
    if (countInventoryByUid(connection, uid) != 0L) {
      throw new BusinessRejectionException("Stock count or owner diverged");
    }
    int expectedCustody = outcome == CustodyOutcome.TRANSFER_TO_CUSTODY ? 1 : 0;
    StockIdentity.verify(connection, uid, expectedCustody);
  }

  /** 单行接线辅助：替代 StockIdentity.assertStack，显式区分永久销毁与转入外部托管。 */
  public static void assertStackWithCustody(
      Connection connection,
      long owner,
      long uid,
      String itemId,
      int remaining,
      boolean transferredToCustody)
      throws SQLException {
    CustodyOutcome outcome = resolveOutcome(remaining, transferredToCustody);
    verifyAfterTransition(connection, owner, uid, itemId, remaining, outcome);
  }

  /** 强校验物品已离开背包，且唯一活跃托管准确落在预期外部托管表中（拒绝双表并发托管）。 */
  public static void verifyTransferredToSingleCustody(
      Connection connection, long uid, String targetTable) throws SQLException {
    requireConnectionAndUid(connection, uid);
    String predicate = targetCustodyPredicate(targetTable);
    if (countInventoryByUid(connection, uid) != 0L) {
      throw new BusinessRejectionException("Stock still present in character_inventory");
    }
    StockIdentity.verify(connection, uid, 1);
    if (!StockIdentity.table(connection, targetTable)) {
      throw new BusinessRejectionException("Target custody table missing: " + targetTable);
    }
    long inTarget = scalarLong(connection,
        "SELECT count(*) FROM " + targetTable + " WHERE " + predicate, uid);
    if (inTarget != 1L) {
      throw new BusinessRejectionException("Active custody not held exclusively in " + targetTable);
    }
  }

  /** 恢复前置校验：物品不得已在背包中，且跨 7 表活跃托管总数必须恰为 1（拒绝缺失或双表冲突）。 */
  public static void verifyPreRestoreCustody(Connection connection, long uid) throws SQLException {
    requireConnectionAndUid(connection, uid);
    if (countInventoryByUid(connection, uid) != 0L) {
      throw new BusinessRejectionException("Stock already present in character_inventory");
    }
    StockIdentity.verify(connection, uid, 1);
  }

  /** 删票据后校验：确认删除票据后跨 7 表活跃托管已净归 0，方可安全执行目标槽校验与写回背包。 */
  public static void verifyAfterTicketDeleted(Connection connection, long uid) throws SQLException {
    requireConnectionAndUid(connection, uid);
    if (countInventoryByUid(connection, uid) != 0L) {
      throw new BusinessRejectionException("Stock already present in character_inventory");
    }
    StockIdentity.verify(connection, uid, 0);
  }

  /**
   * 恢复路径原子编排：前置托管唯一性检查 -> 先删票据行 -> 校验净归 0 -> 目标槽校验 -> 写回背包 -> 校验净计 1。
   * 调用方须在调用前于内存中快照票据及子表数据，并在同一 BEGIN IMMEDIATE 事务中执行。
   */
  public static void orchestrateRestore(
      Connection connection,
      long owner,
      long uid,
      String itemId,
      int expectedStack,
      SqlDeleteStep deleteTicket,
      SqlStep checkDestination,
      SqlStep writeBackToBag)
      throws Exception {
    requireIdentityArgs(connection, owner, uid, itemId);
    if (expectedStack <= 0) {
      throw new IllegalArgumentException("Restored stack count must be positive");
    }
    if (deleteTicket == null || checkDestination == null || writeBackToBag == null) {
      throw new IllegalArgumentException("Restore orchestration steps are required");
    }
    verifyPreRestoreCustody(connection, uid);
    int deleted = deleteTicket.deleteRows();
    if (deleted != 1) {
      throw new BusinessRejectionException("Recovery ticket was not atomically deleted");
    }
    verifyAfterTicketDeleted(connection, uid);
    checkDestination.run();
    writeBackToBag.run();
    StockIdentity.assertStack(connection, owner, uid, itemId, expectedStack);
  }

  private static CustodyOutcome resolveOutcome(int remaining, boolean transferredToCustody) {
    if (remaining < 0) {
      throw new BusinessRejectionException("Stock count or owner diverged");
    }
    if (remaining > 0) {
      return CustodyOutcome.RETAIN_IN_BAG;
    }
    if (transferredToCustody) {
      return CustodyOutcome.TRANSFER_TO_CUSTODY;
    }
    return CustodyOutcome.PERMANENT_DESTROY;
  }

  private static String targetCustodyPredicate(String targetTable) {
    if (targetTable == null) {
      throw new IllegalArgumentException("Target custody table is required");
    }
    return switch (targetTable) {
      case "p14_salvage_recovery" ->
          "((COALESCE(item_serial_hi,0)<<32) | (item_serial & 4294967295)) = ?";
      case "track2_merchant_sale" ->
          "was_full = 1 AND ((COALESCE(serial_hi,0)<<32) | (serial_lo & 4294967295)) = ?";
      case "economy_auction_escrow" -> "item_uid = ?";
      case "auction_listings" -> "status = 'ACTIVE' AND item_uid = ?";
      case "mail_attachments" -> "state = 'HELD' AND item_uid = ?";
      case "trade_escrow_items" -> "state = 'HELD' AND item_uid = ?";
      default -> throw new IllegalArgumentException("Unsupported external custody table: " + targetTable);
    };
  }

  private static void requireIdentityArgs(
      Connection connection, long owner, long uid, String itemId) {
    requireConnectionAndUid(connection, uid);
    if (owner <= 0L) {
      throw new IllegalArgumentException("Invalid owner id");
    }
    if (itemId == null || itemId.isBlank()) {
      throw new IllegalArgumentException("Missing item id");
    }
  }

  private static void requireConnectionAndUid(Connection connection, long uid) {
    if (connection == null) {
      throw new IllegalArgumentException("Database connection is required");
    }
    if (uid == 0L) {
      throw new BusinessRejectionException("Non-unique or absent stock identity");
    }
  }

  private static long countInventoryByUid(Connection connection, long uid) throws SQLException {
    return scalarLong(connection, COUNT_BAG_BY_UID, uid);
  }

  private static long scalarLong(Connection connection, String sql, long param) throws SQLException {
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setLong(1, param);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }
}
