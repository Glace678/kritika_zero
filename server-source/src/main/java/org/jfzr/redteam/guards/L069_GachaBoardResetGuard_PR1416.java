// 【模块职责】拦截商城付费扭蛋板重置（0x8A88）的超限重置、上限篡改、未开奖强刷与活动未开启绕过。
// 【上游入口与下游输出】供 P12EntitlementTransactions.resetGachaBoardInTx 在单写事务内一行接线调用，校验 p12_gacha_board 与活动窗。
// 【线程模型与不变量】在调用方已加锁的 SQLite 事务连接内执行；严禁抬高 max_reset_count，保底与翻牌进度严格单调不回滚。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改后运行 python3 server-source/build.py 与 org.jfzr.redteam.fuzz.L069_CashShopGachaExploitFuzzTest_PR1416。

package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.TradeModels;
import org.jfzr.feature.P12EventConfigStore;
import org.jfzr.feature.P12GachaBoardService;

/** Plug-and-play guard enforcing bounded resets and pity monotonicity for 0x8A88 Gacha Board reset. */
public final class L069_GachaBoardResetGuard_PR1416 {
  public static final long GACHA_RESET_TIER_1_OID = 104100901L;
  public static final long GACHA_RESET_TIER_2_OID = 104100902L;

  public record ResetPermit(int boardSize, int nextResetCount, int maxResetCount) {}

  private record BoardSnapshot(
      int boardSize, int openedMask, int grandPrizeMask, int resetCount, int maxResetCount) {}

  private L069_GachaBoardResetGuard_PR1416() {}

  /**
   * Validates 0x8A88 paid gacha board reset inside the write transaction without ever inflating
   * max_reset_count: verifies tier OID, active event window, existing board, reset cap, and reset
   * eligibility (all cells opened or grand prize opened).
   */
  public static ResetPermit validatePaidResetInTx(
      Connection connection, int characterId, String eventId, long oidProduct, long nowMs)
      throws SQLException {
    if (connection == null || characterId <= 0 || eventId == null || eventId.isBlank()) {
      throw new BusinessRejectionException("Invalid gacha board reset parameters");
    }
    validateResetTierSkuInTx(connection, oidProduct);
    String configKey = P12GachaBoardService.eventConfigKey(eventId);
    if (!P12EventConfigStore.isEventActiveInTx(connection, configKey, nowMs)) {
      throw new BusinessRejectionException("Gacha board event is not active: " + eventId);
    }
    BoardSnapshot board = loadBoardSnapshot(connection, characterId, eventId.trim());
    if (board.resetCount() >= board.maxResetCount()) {
      throw new BusinessRejectionException(
          "Gacha board reset limit reached: " + board.resetCount() + "/" + board.maxResetCount());
    }
    if (!isResetEligible(board)) {
      throw new BusinessRejectionException("Gacha board reset condition not met (no grand prize/full clear)");
    }
    return new ResetPermit(board.boardSize(), board.resetCount() + 1, board.maxResetCount());
  }

  /** Verifies pity/opened-cell monotonicity within a board and bounded monotonic reset counts. */
  public static void verifyBoardPityMonotonicity(
      int prevOpenedMask,
      int nextOpenedMask,
      int prevResetCount,
      int nextResetCount,
      int maxResetCount) {
    if (maxResetCount <= 0 || prevResetCount < 0 || nextResetCount < prevResetCount) {
      throw new BusinessRejectionException("Reset count regressed or max_reset_count invalid");
    }
    if (nextResetCount > maxResetCount) {
      throw new BusinessRejectionException("Reset count exceeded max_reset_count");
    }
    if (nextResetCount == prevResetCount && (prevOpenedMask & nextOpenedMask) != prevOpenedMask) {
      throw new BusinessRejectionException("Opened cell mask regressed within same gacha board");
    }
  }

  private static void validateResetTierSkuInTx(Connection connection, long oidProduct)
      throws SQLException {
    if (oidProduct != GACHA_RESET_TIER_1_OID && oidProduct != GACHA_RESET_TIER_2_OID) {
      throw new BusinessRejectionException("Unauthorized gacha reset SKU OID: " + oidProduct);
    }
    if (!TradeModels.tableExists(connection, "direct_purchase_product")) {
      throw new BusinessRejectionException("direct_purchase_product table unavailable");
    }
    boolean hasEnabled = TradeModels.columnExists(connection, "direct_purchase_product", "enabled");
    String enabledClause = hasEnabled ? " AND COALESCE(enabled, 1) = 1" : "";
    String sql =
        "SELECT price, COALESCE(discount_price, 0), COALESCE(is_cash_usable, 0)"
            + " FROM direct_purchase_product WHERE oid_product = ?" + enabledClause + " LIMIT 1";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setLong(1, oidProduct);
      try (ResultSet rs = stmt.executeQuery()) {
        if (!rs.next() || rs.getInt(3) != 1) {
          throw new BusinessRejectionException("Gacha reset SKU disabled or non-cash: " + oidProduct);
        }
        L069_DirectPurchaseCatalogGuard_PR1416.resolveSafeDirectEffectivePrice(rs.getLong(1), rs.getLong(2));
      }
    }
  }

  private static BoardSnapshot loadBoardSnapshot(
      Connection connection, int characterId, String eventId) throws SQLException {
    if (!TradeModels.tableExists(connection, "p12_gacha_board")) {
      throw new BusinessRejectionException("Gacha board table unavailable");
    }
    String sql =
        "SELECT board_size, opened_mask, grand_prize_mask, reset_count, max_reset_count"
            + " FROM p12_gacha_board WHERE character_id = ? AND event_id = ?";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setInt(1, characterId);
      stmt.setString(2, eventId);
      try (ResultSet rs = stmt.executeQuery()) {
        if (!rs.next()) {
          throw new BusinessRejectionException("No active gacha board exists to reset");
        }
        return new BoardSnapshot(
            rs.getInt(1), rs.getInt(2), rs.getInt(3), rs.getInt(4), rs.getInt(5));
      }
    }
  }

  private static boolean isResetEligible(BoardSnapshot board) {
    if (board.boardSize() <= 0 || board.boardSize() > 30) {
      return false;
    }
    int fullMask = (1 << board.boardSize()) - 1;
    boolean allOpened = (board.openedMask() & fullMask) == fullMask;
    boolean grandPrizeOpened =
        board.grandPrizeMask() != 0
            && (board.openedMask() & board.grandPrizeMask()) == board.grandPrizeMask();
    return allOpened || grandPrizeOpened;
  }
}
