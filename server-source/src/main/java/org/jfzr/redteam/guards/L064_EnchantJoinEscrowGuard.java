/* 【模块职责】提供附魔物品目录联合校验与市场托管业务拒绝分级的零冲突只读防御胶囊。
 * 【上游入口与下游输出】供 EnchantService.commitEnchant 次日 1 行接线调用；只读查询 game_character、character_inventory、ItemInfo 与 character_item_enchants。
 * 【线程模型与不变量】无状态纯只读参数化 SQL，复用调用方 WriteTxn 连接与事务边界；零 DDL，阻断 item_row_id/item_id 错配与非归属/软删槽位，市场托管统一抛 IllegalArgumentException 对齐 EconomyPacketRouter REJECT 分级。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更校验规则后运行 server-source/build.py 与 org.jfzr.redteam.fuzz.L064_EnchantJoinEscrowTest，次日接线后补跑 EnchantIsolationRegression。
 */

package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import org.jfzr.economy.EconomyTransaction;
import org.jfzr.economy.TradeModels;

/**
 * Zero-conflict read-only guard capsule enforcing strict {@code ItemInfo} catalog join integrity
 * ({@code i.row_id=v.item_row_id AND i.Id=v.item_id}) and deterministic {@code REJECT} exception
 * classification ({@link IllegalArgumentException}) for market-escrowed enchant targets.
 */
public final class L064_EnchantJoinEscrowGuard {
  private static final String VERIFY_OWNED_ITEM_CATALOG_JOIN_SQL =
      "SELECT 1 FROM character_inventory v "
          + "JOIN ItemInfo i ON i.row_id=v.item_row_id AND i.Id=v.item_id "
          + "WHERE v.id=? AND v.character_id=? AND (v.equipped!=0 OR v.slot_index>=0) "
          + "LIMIT 1";

  private static final String CHECK_MARKET_ESCROW_SQL =
      "SELECT 1 FROM character_item_enchants "
          + "WHERE inventory_id=? AND market_product_id!=0 "
          + "LIMIT 1";

  private L064_EnchantJoinEscrowGuard() {}

  /**
   * Verifies that {@code characterId} is active (reusing {@link
   * EconomyTransaction#requireActiveCharacter}) and owns an active inventory row {@code
   * inventoryId} whose {@code item_row_id} and {@code item_id} strictly match the same {@code
   * ItemInfo} catalog entry.
   *
   * @throws IllegalArgumentException if arguments are invalid, character is inactive/missing, row
   *     is not owned, slot is soft-deleted ({@code equipped==0 && slot_index<0}), or {@code
   *     item_row_id}/{@code item_id} do not match the catalog entry
   */
  public static void verifyOwnedItemCatalogJoin(
      Connection conn, long characterId, long inventoryId) throws SQLException {
    if (conn == null || characterId <= 0L || inventoryId <= 0L) {
      throw new IllegalArgumentException(
          "Invalid enchant catalog join guard parameters: char="
              + characterId
              + ", inv="
              + inventoryId);
    }
    EconomyTransaction.requireActiveCharacter(conn, characterId);
    try (PreparedStatement ps = conn.prepareStatement(VERIFY_OWNED_ITEM_CATALOG_JOIN_SQL)) {
      ps.setLong(1, inventoryId);
      ps.setLong(2, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          throw new IllegalArgumentException(
              "Item not owned or catalog join mismatch: " + inventoryId);
        }
      }
    }
  }

  /**
   * Verifies that {@code inventoryId} has no market-escrowed enchant record ({@code
   * market_product_id != 0}). Throws {@link IllegalArgumentException} instead of {@link
   * IllegalStateException} so {@code EconomyPacketRouter} deterministically classifies the denial
   * as {@code REJECT} rather than {@code TRANSIENT_FAILURE} with an {@code ERROR} stack trace.
   *
   * @throws IllegalArgumentException if arguments are invalid or the item is market-escrowed
   */
  public static void ensureNotMarketEscrowedAsReject(Connection conn, long inventoryId)
      throws SQLException {
    if (conn == null || inventoryId <= 0L) {
      throw new IllegalArgumentException(
          "Invalid market escrow guard parameters: inv=" + inventoryId);
    }
    if (!TradeModels.tableExists(conn, "character_item_enchants")) {
      return;
    }
    try (PreparedStatement ps = conn.prepareStatement(CHECK_MARKET_ESCROW_SQL)) {
      ps.setLong(1, inventoryId);
      try (ResultSet rs = ps.executeQuery()) {
        if (rs.next()) {
          throw new IllegalArgumentException(
              "Item is market-escrowed and read-only: " + inventoryId);
        }
      }
    }
  }
}
