// 【模块职责】拦截战令购买（0xE58D）的任意 OID 替换强买、无活跃赛季激活与跨 OID 重复解锁。
// 【上游入口与下游输出】供 P12CashShop.purchaseBattlePass 与 P12EntitlementCatalogGuard 在单写事务内一行接线调用。
// 【线程模型与不变量】在调用方已加锁的 SQLite 事务连接内执行；非官方战令 SKU、无活跃赛季或已持付费权益一律 fail-closed 拒绝。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改后运行 python3 server-source/build.py 与 org.jfzr.redteam.fuzz.L069_CashShopGachaExploitFuzzTest_PR1416。

package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Locale;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.TradeModels;
import org.jfzr.feature.BattlePassRewardService;

/** Plug-and-play guard blocking Battle Pass OID substitution and duplicate/inactive season unlocks. */
public final class L069_BattlePassGuard_PR1416 {
  private static final String ENTITLEMENT_PREFIX = "battle_pass:";

  public record VerifiedBattlePassSku(long oidProduct, String productId, String seasonId) {}

  private L069_BattlePassGuard_PR1416() {}

  /** Strict whitelist check verifying a catalog row actually represents a Battle Pass product. */
  public static boolean isOfficialBattlePassCatalogRow(String productId, String category) {
    String pid = productId == null ? "" : productId.trim().toLowerCase(Locale.ROOT);
    String cat = category == null ? "" : category.trim().toUpperCase(Locale.ROOT);
    return "BATTLE_PASS".equals(cat)
        || pid.startsWith("battle_pass_")
        || pid.startsWith("entitlement_e58d");
  }

  /**
   * Validates a 0xE58D Battle Pass purchase inside the write transaction:
   * 1) oidProduct must be positive and within signed int32 bounds.
   * 2) oidProduct must match an official Battle Pass SKU in direct_purchase_product or cash_product.
   * 3) An active Battle Pass season must exist.
   * 4) Character must not already hold any active battle_pass:* entitlement or PAID_GRADE unlock.
   */
  public static VerifiedBattlePassSku validateBattlePassPurchaseInTx(
      Connection connection, int characterId, long oidProduct, long nowMs) throws SQLException {
    if (connection == null || characterId <= 0 || oidProduct <= 0L || oidProduct > Integer.MAX_VALUE) {
      throw new BusinessRejectionException("Invalid Battle Pass purchase parameters");
    }
    String verifiedProductId = resolveVerifiedBattlePassProductId(connection, oidProduct);
    String activeSeason = requireActiveSeasonId(connection);
    if (hasAnyActiveBattlePassEntitlement(connection, characterId, nowMs)) {
      throw new BusinessRejectionException("Battle Pass paid entitlement already active");
    }
    if (hasPaidGradeUnlocked(connection, characterId, activeSeason)) {
      throw new BusinessRejectionException("Battle Pass paid grade already unlocked for season");
    }
    return new VerifiedBattlePassSku(oidProduct, verifiedProductId, activeSeason);
  }

  private static String resolveVerifiedBattlePassProductId(Connection connection, long oidProduct)
      throws SQLException {
    String fromDirect = lookupWhitelistRow(connection, "direct_purchase_product", oidProduct, "enabled = 1");
    if (fromDirect != null) {
      return fromDirect;
    }
    String fromCash = lookupWhitelistRow(connection, "cash_product", oidProduct, "on_shelf = 1");
    if (fromCash != null) {
      return fromCash;
    }
    throw new BusinessRejectionException("OID is not an official Battle Pass SKU: " + oidProduct);
  }

  private static String lookupWhitelistRow(
      Connection connection, String table, long oidProduct, String shelfClause) throws SQLException {
    if (!TradeModels.tableExists(connection, table)) {
      return null;
    }
    boolean hasCategory = TradeModels.columnExists(connection, table, "category");
    boolean hasShelf = TradeModels.columnExists(connection, table, shelfClause.split(" ")[0]);
    String catExpr = hasCategory ? "COALESCE(category, '')" : "''";
    String whereShelf = hasShelf ? " AND " + shelfClause : "";
    String sql =
        "SELECT product_id, " + catExpr + " FROM " + table
            + " WHERE oid_product = ?" + whereShelf + " LIMIT 1";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setLong(1, oidProduct);
      try (ResultSet rs = stmt.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        String pid = rs.getString(1);
        String cat = rs.getString(2);
        return isOfficialBattlePassCatalogRow(pid, cat) ? pid : null;
      }
    }
  }

  private static String requireActiveSeasonId(Connection connection) throws SQLException {
    if (!TradeModels.tableExists(connection, "battle_pass_season")) {
      throw new BusinessRejectionException("Battle Pass season table unavailable");
    }
    String sql = "SELECT season_id FROM battle_pass_season WHERE active = 1 ORDER BY updated_at DESC LIMIT 1";
    try (PreparedStatement stmt = connection.prepareStatement(sql);
        ResultSet rs = stmt.executeQuery()) {
      if (!rs.next()) {
        throw new BusinessRejectionException("No active Battle Pass season");
      }
      return rs.getString(1);
    }
  }

  private static boolean hasAnyActiveBattlePassEntitlement(
      Connection connection, int characterId, long nowMs) throws SQLException {
    if (!TradeModels.tableExists(connection, "p12_cashshop_entitlement")) {
      return false;
    }
    String sql =
        "SELECT 1 FROM p12_cashshop_entitlement WHERE character_id = ?"
            + " AND product_key LIKE ? AND quantity > 0"
            + " AND (expires_at = 0 OR expires_at > ?) LIMIT 1";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setInt(1, characterId);
      stmt.setString(2, ENTITLEMENT_PREFIX + "%");
      stmt.setLong(3, nowMs);
      try (ResultSet rs = stmt.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static boolean hasPaidGradeUnlocked(
      Connection connection, int characterId, String seasonId) throws SQLException {
    if (!TradeModels.tableExists(connection, "battle_pass_progress")) {
      return false;
    }
    String sql =
        "SELECT max_unlocked_grade, royal_unlocked FROM battle_pass_progress"
            + " WHERE character_id = ? AND season_id = ?";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setInt(1, characterId);
      stmt.setString(2, seasonId);
      try (ResultSet rs = stmt.executeQuery()) {
        if (!rs.next()) {
          return false;
        }
        return rs.getInt(1) >= BattlePassRewardService.PAID_GRADE || rs.getInt(2) > 0;
      }
    }
  }
}
