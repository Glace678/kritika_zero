// 【模块职责】拍卖与材料托管活跃角色及实例绑定防线胶囊：统一拦截软删除/硬删除角色与 is_bound=1 实例绑定材料。
// 【上游入口与下游输出】供 Phase9Auction、Phase9Endgame 与 AuctionEscrow 在 SQLite 写事务内单行调用；下游复用 TradeModels.columnExists 探测旧库列。
// 【线程模型与不变量】仅在调用方事务连接上执行只读校验，不自行提交或修改状态；缺少 delete_at/is_bound 列的轻量库自动退化为行存在校验。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改校验条件或退化逻辑后，运行 L077_SoftDeletedAuctionBypassTest 并确认 build.py 零错误编译。

package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Objects;
import org.jfzr.economy.TradeModels;

/**
 * Zero-conflict lifecycle and instance-binding guard capsule for auction and escrow entry points.
 */
public final class L077_AuctionActorLifecycleGuard {
  private static final String TABLE_CHARACTER = "game_character";
  private static final String COL_DELETE_AT = "delete_at";
  private static final String TABLE_INVENTORY = "character_inventory";
  private static final String COL_IS_BOUND = "is_bound";

  private static final String SQL_ACTIVE_CHARACTER =
      "SELECT 1 FROM game_character WHERE id=? AND delete_at IS NULL LIMIT 1";
  private static final String SQL_EXISTING_CHARACTER =
      "SELECT 1 FROM game_character WHERE id=? LIMIT 1";
  private static final String SQL_MATERIAL_BOUND_FLAG =
      "SELECT COALESCE(is_bound, 0) FROM character_inventory WHERE character_id=? AND id=? LIMIT 1";
  private static final String SQL_MATERIAL_EXISTS =
      "SELECT 1 FROM character_inventory WHERE character_id=? AND id=? LIMIT 1";

  private L077_AuctionActorLifecycleGuard() {}

  /**
   * Returns true iff {@code characterId} exists in {@code game_character} and is not soft-deleted
   * ({@code delete_at IS NULL}). When {@code delete_at} is absent in lightweight SQLite schemas,
   * degrades to checking row existence only.
   */
  public static boolean isCharacterActive(Connection conn, long characterId) throws SQLException {
    Objects.requireNonNull(conn, "conn");
    if (characterId <= 0L) {
      return false;
    }
    boolean hasDeleteAt = TradeModels.columnExists(conn, TABLE_CHARACTER, COL_DELETE_AT);
    String sql = hasDeleteAt ? SQL_ACTIVE_CHARACTER : SQL_EXISTING_CHARACTER;
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setLong(1, characterId);
      try (ResultSet rows = stmt.executeQuery()) {
        return rows.next();
      }
    }
  }

  /**
   * Atomically enforces inside the caller's transaction that {@code characterId} exists and is not
   * soft-deleted. Throws {@link IllegalArgumentException} if inactive, soft-deleted, or missing.
   */
  public static void requireActiveCharacter(Connection conn, long characterId) throws SQLException {
    if (!isCharacterActive(conn, characterId)) {
      throw new IllegalArgumentException("Character is not active or has been deleted: " + characterId);
    }
  }

  /**
   * Atomically enforces inside the caller's transaction that the inventory row belongs to
   * {@code ownerId} and is not instance-bound ({@code COALESCE(is_bound, 0) == 0}). When
   * {@code is_bound} is absent in lightweight SQLite schemas, degrades to checking row existence.
   */
  public static void requireUnboundMaterialRow(Connection conn, long ownerId, long rowId)
      throws SQLException {
    Objects.requireNonNull(conn, "conn");
    if (ownerId <= 0L || rowId <= 0L) {
      throw new IllegalArgumentException("Invalid material owner or row id");
    }
    boolean hasIsBound = TradeModels.columnExists(conn, TABLE_INVENTORY, COL_IS_BOUND);
    String sql = hasIsBound ? SQL_MATERIAL_BOUND_FLAG : SQL_MATERIAL_EXISTS;
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setLong(1, ownerId);
      stmt.setLong(2, rowId);
      try (ResultSet rows = stmt.executeQuery()) {
        if (!rows.next()) {
          throw new IllegalArgumentException(
              "Material row not found for owner=" + ownerId + " rowId=" + rowId);
        }
        if (hasIsBound && rows.getInt(1) != 0) {
          throw new IllegalArgumentException(
              "Instance-bound material cannot be listed: owner=" + ownerId + " rowId=" + rowId);
        }
      }
    }
  }

  /** Alias for {@link #requireUnboundMaterialRow(Connection, long, long)}. */
  public static void requireUnboundInventoryRow(Connection conn, long ownerId, long rowId)
      throws SQLException {
    requireUnboundMaterialRow(conn, ownerId, rowId);
  }
}
