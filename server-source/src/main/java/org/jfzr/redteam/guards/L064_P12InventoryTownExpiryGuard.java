/* 【模块职责】提供 P12 背包 8 条养成/便利路由的主城存活门禁与 character_inventory 未过期槽位查询守卫。
 * 【上游入口与下游输出】供 P12InventoryTransformService.handleInventory 与 P12TownParcelSupportService 在收敛窗口 1 行接线调用。
 * 【线程模型与不变量】无共享可变状态，线程安全；在线会话严格 fail-closed，离线无通道且非 Stage.GAME 单测放行，过期或已穿戴槽位一律抛出 BusinessRejectionException。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更白名单或过期 SQL 子句后运行 python3 server-source/build.py 与 java -ea org.jfzr.redteam.fuzz.L064_P12InventoryTownExpiryTest。
 */

package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Map;
import java.util.Set;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.TradeModels;
import org.jfzr.feature.P12InventoryTransformService;
import org.jfzr.session.Session;

/**
 * Self-contained zero-conflict guard capsule enforcing online town+alive gating across the 8
 * progression/convenience {@code InventorySystem} opcodes and unexpired {@code character_inventory}
 * slot lookup (L064).
 */
public final class L064_P12InventoryTownExpiryGuard {
  private static final String UNEXPIRED_SQL =
      " AND (COALESCE(trim(expire_time), '') = '' OR julianday(expire_time) > julianday('now'))";

  private static final Set<Integer> TOWN_ALIVE_GATED_OPCODES =
      Set.of(
          P12InventoryTransformService.OP_INCREASE_BASE_STATUS,
          P12InventoryTransformService.OP_OVERRIDE_BASE_STATUS,
          P12InventoryTransformService.OP_CHANGE_BASE_STATUS,
          P12InventoryTransformService.OP_UNLOCK_EQUIP_SLOT,
          P12InventoryTransformService.OP_SEND_PARCEL_BOX,
          P12InventoryTransformService.OP_EXP_SUPPORT_ITEM,
          P12InventoryTransformService.OP_SUMMON_NPC_PREPARE,
          P12InventoryTransformService.OP_SUMMON_NPC_BY_ITEM);

  /** Immutable snapshot of a validated, unequipped, unexpired inventory slot row. */
  public record SlotSnapshot(long rowId, String itemId, int stackCount, int tab) {}

  private L064_P12InventoryTownExpiryGuard() {}

  /**
   * Returns {@code true} only for the 8 {@code InventorySystem} opcodes that require an online
   * player to be inside a town and alive. Read-only or combat-safe opcodes (e.g. {@code 0x0F06},
   * {@code 0xC7FE}, {@code 0xC452}) return {@code false}.
   */
  public static boolean requiresTownAliveGate(int opcode) {
    return TOWN_ALIVE_GATED_OPCODES.contains(opcode);
  }

  /**
   * Rejects gated {@code InventorySystem} opcodes when an online session is outside town, dead
   * ({@code hp <= 0.0} or non-finite), missing, or bound to an invalid character ID. Writes
   * {@code Result = 1} into {@code overrides} and returns {@code true} on rejection. Offline
   * unit-test sessions without channel and not in {@code Stage.GAME} are allowed through.
   */
  public static boolean rejectIfNotOnlineTownAlive(
      Session session, int opcode, Map<String, Object> overrides) {
    if (!requiresTownAliveGate(opcode)) {
      return false;
    }
    boolean missingOnlineChar =
        session != null && session.channel() != null && session.characterId() <= 0;
    if (!L064_P12EntryGateGuard.requireTownAndAlive(session) || missingOnlineChar) {
      if (overrides != null) {
        overrides.put("Result", 1);
      }
      return true;
    }
    return false;
  }

  /**
   * Returns the SQLite {@code AND ...} clause filtering out expired {@code character_inventory}
   * rows when the {@code expire_time} column exists, or an empty string on legacy schemas without
   * {@code expire_time}.
   */
  public static String unexpiredSqlClause(Connection conn) throws SQLException {
    if (conn == null) {
      throw new BusinessRejectionException("Database connection unavailable");
    }
    if (TradeModels.columnExists(conn, "character_inventory", "expire_time")) {
      return UNEXPIRED_SQL;
    }
    return "";
  }

  /**
   * Loads a single unequipped, unexpired {@code character_inventory} slot owned by {@code
   * characterId}. Rejects missing rows, expired rows, equipped rows, blank item IDs, non-positive
   * stacks, or ambiguous duplicate rows via {@code LIMIT 2} by throwing {@link
   * BusinessRejectionException}.
   */
  public static SlotSnapshot requireUnexpiredInventorySlot(
      Connection conn, int characterId, int tabIndex, int slotIndex) throws SQLException {
    if (conn == null) {
      throw new BusinessRejectionException("Database connection unavailable");
    }
    boolean hasTab = TradeModels.columnExists(conn, "character_inventory", "tab");
    String expireClause = unexpiredSqlClause(conn);
    String sql = buildSlotQuerySql(hasTab, expireClause);
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      bindSlotQueryParams(ps, hasTab, characterId, tabIndex, slotIndex);
      try (ResultSet rs = ps.executeQuery()) {
        return readSingleSlotSnapshot(rs, tabIndex, slotIndex);
      }
    }
  }

  private static String buildSlotQuerySql(boolean hasTab, String expireClause) {
    if (hasTab) {
      return "SELECT id, item_id, stack_count, tab FROM character_inventory "
          + "WHERE character_id = ? AND tab = ? AND slot_index = ? AND equipped = 0"
          + expireClause
          + " LIMIT 2";
    }
    return "SELECT id, item_id, stack_count, 0 FROM character_inventory "
        + "WHERE character_id = ? AND slot_index = ? AND equipped = 0"
        + expireClause
        + " LIMIT 2";
  }

  private static void bindSlotQueryParams(
      PreparedStatement ps, boolean hasTab, int characterId, int tabIndex, int slotIndex)
      throws SQLException {
    ps.setInt(1, characterId);
    if (hasTab) {
      ps.setInt(2, tabIndex);
      ps.setInt(3, slotIndex);
    } else {
      ps.setInt(2, slotIndex);
    }
  }

  private static SlotSnapshot readSingleSlotSnapshot(ResultSet rs, int tabIndex, int slotIndex)
      throws SQLException {
    if (!rs.next()) {
      throw new BusinessRejectionException(
          "No unexpired unequipped item at tab=" + tabIndex + ", slot=" + slotIndex);
    }
    long rowId = rs.getLong(1);
    String itemId = rs.getString(2);
    int stackCount = rs.getInt(3);
    int tab = rs.getInt(4);
    if (itemId == null || itemId.isBlank() || stackCount <= 0 || rs.next()) {
      throw new BusinessRejectionException("Invalid or ambiguous inventory slot");
    }
    return new SlotSnapshot(rowId, itemId.trim(), stackCount, tab);
  }
}
