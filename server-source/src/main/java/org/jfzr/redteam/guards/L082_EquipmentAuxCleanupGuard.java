// 【模块职责】提供装备整行删除时的 9 张附属表统一事务级联清理胶囊，消除出售、锻造与分解路径孤儿记录。
// 【上游入口与下游输出】供 StockInventoryTransactions、CraftingService 等删除路径在既有事务内调用，输出 9 表清理行数审计报告。
// 【线程模型与不变量】无状态纯静态工具；严格复用调用方事务连接，按表存在性检查执行 DELETE，任何 SQL 异常向上传播触发整事务回滚。
// 【安全修改指南（供人类与轻量 AI 阅读）】新增装备附属表时须同步补齐清理项，改后编译并运行 JewelImprintCraftRaceTest_PR1245 回归。

package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import org.jfzr.economy.TradeModels;

/**
 * Unified transactional cascade cleanup guard for all nine equipment auxiliary tables.
 *
 * <p>Designed as a zero-conflict defense capsule for L082 so full-row equipment deletion paths
 * (batch shop sale, crafting consumption, etc.) clean all nine auxiliary tables atomically inside
 * the caller's transaction without failing on minimal test databases that omit optional tables.
 */
public final class L082_EquipmentAuxCleanupGuard {
  public static final String TABLE_EQUIPMENT_STATUS = "equipment_instance_status";
  public static final String TABLE_SOLO_BLESSING = "solo_enhance_blessing";
  public static final String TABLE_ITEM_ENCHANTS = "character_item_enchants";
  public static final String TABLE_JEWEL_SOCKETS = "p12_item_jewel_sockets";
  public static final String TABLE_STAR_ENGRAVE = "p12_item_star_engrave";
  public static final String TABLE_STAR_ENGRAVE_PIECES = "p12_item_star_engrave_pieces";
  public static final String TABLE_BASE_STATUS_STATE = "p12_base_status_state";
  public static final String TABLE_DICE_REFORGE_STATE = "p12_dice_reforge_state";
  public static final String TABLE_PENDING_REIDENTIFY_OPTIONS = "pending_reidentify_options";

  private static final String SQL_DELETE_EQUIPMENT_STATUS =
      "DELETE FROM equipment_instance_status WHERE instance_id = ?";
  private static final String SQL_DELETE_SOLO_BLESSING =
      "DELETE FROM solo_enhance_blessing WHERE instance_id = ? AND character_id = ?";
  private static final String SQL_DELETE_ITEM_ENCHANTS =
      "DELETE FROM character_item_enchants WHERE inventory_id = ?";
  private static final String SQL_DELETE_JEWEL_SOCKETS =
      "DELETE FROM p12_item_jewel_sockets WHERE character_id = ? AND item_row_id = ?";
  private static final String SQL_DELETE_STAR_ENGRAVE =
      "DELETE FROM p12_item_star_engrave WHERE character_id = ? AND item_row_id = ?";
  private static final String SQL_DELETE_STAR_ENGRAVE_PIECES =
      "DELETE FROM p12_item_star_engrave_pieces WHERE character_id = ? AND item_row_id = ?";
  private static final String SQL_DELETE_BASE_STATUS_STATE =
      "DELETE FROM p12_base_status_state WHERE character_id = ? AND instance_id = ?";
  private static final String SQL_DELETE_DICE_REFORGE_STATE =
      "DELETE FROM p12_dice_reforge_state WHERE character_id = ? AND instance_id = ?";
  private static final String SQL_DELETE_PENDING_REIDENTIFY_OPTIONS =
      "DELETE FROM pending_reidentify_options WHERE character_id = ? AND instance_id = ?";

  private L082_EquipmentAuxCleanupGuard() {}

  /** Per-table deleted row counts returned for audit logging and regression assertions. */
  public record CleanupReport(
      int equipmentInstanceStatusDeleted,
      int soloEnhanceBlessingDeleted,
      int characterItemEnchantsDeleted,
      int jewelSocketsDeleted,
      int starEngraveDeleted,
      int starEngravePiecesDeleted,
      int baseStatusStateDeleted,
      int diceReforgeStateDeleted,
      int pendingReidentifyOptionsDeleted) {

    /** Backward-compatible 6-table constructor for legacy callers. */
    public CleanupReport(
        int equipmentInstanceStatusDeleted,
        int soloEnhanceBlessingDeleted,
        int characterItemEnchantsDeleted,
        int jewelSocketsDeleted,
        int starEngraveDeleted,
        int starEngravePiecesDeleted) {
      this(
          equipmentInstanceStatusDeleted,
          soloEnhanceBlessingDeleted,
          characterItemEnchantsDeleted,
          jewelSocketsDeleted,
          starEngraveDeleted,
          starEngravePiecesDeleted,
          0,
          0,
          0);
    }

    public int totalDeleted() {
      return equipmentInstanceStatusDeleted
          + soloEnhanceBlessingDeleted
          + characterItemEnchantsDeleted
          + jewelSocketsDeleted
          + starEngraveDeleted
          + starEngravePiecesDeleted
          + baseStatusStateDeleted
          + diceReforgeStateDeleted
          + pendingReidentifyOptionsDeleted;
    }

    public Map<String, Integer> countsByTable() {
      Map<String, Integer> counts = new LinkedHashMap<>();
      counts.put(TABLE_EQUIPMENT_STATUS, equipmentInstanceStatusDeleted);
      counts.put(TABLE_SOLO_BLESSING, soloEnhanceBlessingDeleted);
      counts.put(TABLE_ITEM_ENCHANTS, characterItemEnchantsDeleted);
      counts.put(TABLE_JEWEL_SOCKETS, jewelSocketsDeleted);
      counts.put(TABLE_STAR_ENGRAVE, starEngraveDeleted);
      counts.put(TABLE_STAR_ENGRAVE_PIECES, starEngravePiecesDeleted);
      counts.put(TABLE_BASE_STATUS_STATE, baseStatusStateDeleted);
      counts.put(TABLE_DICE_REFORGE_STATE, diceReforgeStateDeleted);
      counts.put(TABLE_PENDING_REIDENTIFY_OPTIONS, pendingReidentifyOptionsDeleted);
      return Collections.unmodifiableMap(counts);
    }
  }

  /**
   * Cleans all nine equipment auxiliary tables inside the caller's active transaction.
   *
   * <p>Each table is guarded by {@link TradeModels#tableExists(Connection, String)} so minimal test
   * schemas without optional tables complete cleanly with zero deleted rows. Any {@link
   * SQLException} is propagated to ensure atomic rollback with the parent equipment deletion.
   */
  public static CleanupReport cleanupAllInTx(
      Connection connection, long characterId, long inventoryRowId) throws SQLException {
    validateArgs(connection, characterId, inventoryRowId);

    int status = deleteOne(connection, TABLE_EQUIPMENT_STATUS, SQL_DELETE_EQUIPMENT_STATUS, inventoryRowId);
    int blessing = deleteTwo(connection, TABLE_SOLO_BLESSING, SQL_DELETE_SOLO_BLESSING, inventoryRowId, characterId);
    int enchants = deleteOne(connection, TABLE_ITEM_ENCHANTS, SQL_DELETE_ITEM_ENCHANTS, inventoryRowId);
    int sockets = deleteTwo(connection, TABLE_JEWEL_SOCKETS, SQL_DELETE_JEWEL_SOCKETS, characterId, inventoryRowId);
    int star = deleteTwo(connection, TABLE_STAR_ENGRAVE, SQL_DELETE_STAR_ENGRAVE, characterId, inventoryRowId);
    int pieces = deleteTwo(connection, TABLE_STAR_ENGRAVE_PIECES, SQL_DELETE_STAR_ENGRAVE_PIECES, characterId, inventoryRowId);
    int baseStatus = deleteTwo(connection, TABLE_BASE_STATUS_STATE, SQL_DELETE_BASE_STATUS_STATE, characterId, inventoryRowId);
    int diceReforge = deleteTwo(connection, TABLE_DICE_REFORGE_STATE, SQL_DELETE_DICE_REFORGE_STATE, characterId, inventoryRowId);
    int pendingReidentify = deleteTwo(connection, TABLE_PENDING_REIDENTIFY_OPTIONS, SQL_DELETE_PENDING_REIDENTIFY_OPTIONS, characterId, inventoryRowId);

    return new CleanupReport(
        status, blessing, enchants, sockets, star, pieces, baseStatus, diceReforge, pendingReidentify);
  }

  private static void validateArgs(Connection connection, long characterId, long inventoryRowId) {
    if (connection == null) {
      throw new IllegalArgumentException("connection must not be null");
    }
    if (characterId <= 0L) {
      throw new IllegalArgumentException("characterId must be positive: " + characterId);
    }
    if (inventoryRowId <= 0L) {
      throw new IllegalArgumentException("inventoryRowId must be positive: " + inventoryRowId);
    }
  }

  private static int deleteOne(Connection connection, String tableName, String sql, long key)
      throws SQLException {
    if (!TradeModels.tableExists(connection, tableName)) {
      return 0;
    }
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setLong(1, key);
      return stmt.executeUpdate();
    }
  }

  private static int deleteTwo(
      Connection connection, String tableName, String sql, long firstKey, long secondKey)
      throws SQLException {
    if (!TradeModels.tableExists(connection, tableName)) {
      return 0;
    }
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setLong(1, firstKey);
      stmt.setLong(2, secondKey);
      return stmt.executeUpdate();
    }
  }
}
