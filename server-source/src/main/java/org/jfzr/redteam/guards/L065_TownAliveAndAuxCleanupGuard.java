/* 【模块职责】提供 L065 城镇存活角色绑定门禁与出售装备 P12 三张附表事务级联清理的零冲突防御胶囊。
 * 【上游入口与下游输出】供 Phase8GameplayRouter、P12InventoryTransformService 与 StockInventoryTransactions 单行接线调用；输出布尔放行判定与清理行数。
 * 【线程模型与不变量】无状态纯静态守卫，线程安全；空会话/非法角色 fail-closed，无 channel 离线测试会话保持兼容；SQL 清理复用调用方事务并向上抛出 SQLException 保障原子回滚。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更校验语义或清理表集合后，编译并运行 org.jfzr.redteam.fuzz.L065_TownAliveAndAuxCleanupFuzzTest。
 */

package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import org.jfzr.economy.TradeModels;
import org.jfzr.session.Session;

/**
 * Zero-conflict defense capsule for L065 (F3 town-alive character gate & F4 P12 equipment aux
 * table cleanup).
 *
 * <p>Covers three production gaps without touching existing files during concurrent write-lock
 * windows:
 *
 * <ul>
 *   <li>{@code Phase8GameplayRouter.isSceneAllowed} missing alive check on imprinting opcodes
 *       ({@code 0x2D1E/0xD823/0xDE4F/0x1C9A});
 *   <li>{@code P12InventoryTransformService.handleInventoryQuickSlotsAndStatus} forwarding {@code
 *       0x3028/0x3161/0xEF6B/0x5722} without {@code isOnlineTownAlive};
 *   <li>{@code StockInventoryTransactions.cleanupEquipmentAuxTablesInTx} omitting {@code
 *       p12_item_jewel_sockets}, {@code p12_item_star_engrave}, and {@code
 *       p12_item_star_engrave_pieces} on {@code 0xFA1F} full-stack equipment sale.
 * </ul>
 */
public final class L065_TownAliveAndAuxCleanupGuard {
  public static final int OP_IMP_EQUIP_C2S = 0x2D1E;
  public static final int OP_IMP_UNEQUIP_C2S = 0xD823;
  public static final int OP_IMP_COMPOSE_C2S = 0xDE4F;
  public static final int OP_IMP_DISASM_C2S = 0x1C9A;

  public static final int OP_INCREASE_BASE_STATUS = 0x3028;
  public static final int OP_OVERRIDE_BASE_STATUS = 0x3161;
  public static final int OP_CHANGE_BASE_STATUS = 0xEF6B;
  public static final int OP_UNLOCK_EQUIP_SLOT = 0x5722;

  public static final String TABLE_JEWEL_SOCKETS = "p12_item_jewel_sockets";
  public static final String TABLE_STAR_ENGRAVE = "p12_item_star_engrave";
  public static final String TABLE_STAR_ENGRAVE_PIECES = "p12_item_star_engrave_pieces";

  private static final String[][] P12_AUX_DELETE_SPECS = {
    {
      TABLE_JEWEL_SOCKETS,
      "DELETE FROM p12_item_jewel_sockets WHERE character_id = ? AND item_row_id = ?"
    },
    {
      TABLE_STAR_ENGRAVE,
      "DELETE FROM p12_item_star_engrave WHERE character_id = ? AND item_row_id = ?"
    },
    {
      TABLE_STAR_ENGRAVE_PIECES,
      "DELETE FROM p12_item_star_engrave_pieces WHERE character_id = ? AND item_row_id = ?"
    }
  };

  private L065_TownAliveAndAuxCleanupGuard() {}

  /**
   * Unified town-alive and character-ownership gate.
   *
   * <p>Semantics align with {@code P12InventoryTransformService.isOnlineTownAlive}:
   *
   * <ul>
   *   <li>Returns {@code false} if {@code session == null}, {@code expectedCharacterId <= 0}, or
   *       {@code session.isRevoked()}.
   *   <li>For offline/unit-test sessions ({@code session.channel() == null}), allows the request
   *       when the session has no bound character ({@code characterId <= 0}) or matches {@code
   *       expectedCharacterId}, rejecting explicit cross-character mismatches.
   *   <li>For online sessions ({@code session.channel() != null}), enforces {@code
   *       session.villageEntry() && Double.isFinite(hp) && hp > 0.0 && session.characterId() ==
   *       expectedCharacterId}.
   * </ul>
   */
  public static boolean isOnlineTownAliveForCharacter(Session session, long expectedCharacterId) {
    if (session == null || expectedCharacterId <= 0L || session.isRevoked()) {
      return false;
    }
    int boundCharacterId = session.characterId();
    if (session.channel() == null) {
      return boundCharacterId <= 0 || (long) boundCharacterId == expectedCharacterId;
    }
    double hp = session.combatPlayerHp();
    return session.villageEntry()
        && boundCharacterId > 0
        && (long) boundCharacterId == expectedCharacterId
        && Double.isFinite(hp)
        && hp > 0.0;
  }

  /** Returns true if {@code opcode} is one of the 4 Phase 8 imprinting opcodes. */
  public static boolean isPhase8ImprintingOpcode(int opcode) {
    return opcode == OP_IMP_EQUIP_C2S
        || opcode == OP_IMP_UNEQUIP_C2S
        || opcode == OP_IMP_COMPOSE_C2S
        || opcode == OP_IMP_DISASM_C2S;
  }

  /** Returns true if {@code opcode} is one of the 4 P12 base-status / equip-slot-unlock opcodes. */
  public static boolean isP12StatusOrSlotUnlockOpcode(int opcode) {
    return opcode == OP_INCREASE_BASE_STATUS
        || opcode == OP_OVERRIDE_BASE_STATUS
        || opcode == OP_CHANGE_BASE_STATUS
        || opcode == OP_UNLOCK_EQUIP_SLOT;
  }

  /** Returns true if {@code opcode} requires the L065 F3 town-alive character gate. */
  public static boolean requiresTownAliveGate(int opcode) {
    return isPhase8ImprintingOpcode(opcode) || isP12StatusOrSlotUnlockOpcode(opcode);
  }

  /**
   * Atomically deletes rows for {@code (characterId, itemRowId)} from the 3 P12 equipment
   * auxiliary tables inside the caller's active SQLite transaction.
   *
   * <p>Each table is guarded by {@link TradeModels#tableExists(Connection, String)} so minimal
   * SQLite test databases missing P12 auxiliary tables skip the corresponding {@code DELETE}
   * without raising a SQL error. Any {@link SQLException} on an existing table propagates to roll
   * back the caller's transaction atomically.
   *
   * @return total number of deleted rows across the 3 P12 auxiliary tables
   */
  public static int cleanupP12EquipmentAuxTablesInTx(
      Connection connection, long characterId, long itemRowId) throws SQLException {
    if (connection == null) {
      throw new IllegalArgumentException("connection must not be null");
    }
    if (characterId <= 0L) {
      throw new IllegalArgumentException("characterId must be positive: " + characterId);
    }
    if (itemRowId <= 0L) {
      throw new IllegalArgumentException("itemRowId must be positive: " + itemRowId);
    }
    int deletedTotal = 0;
    for (String[] spec : P12_AUX_DELETE_SPECS) {
      deletedTotal += deleteIfTableExists(connection, spec[0], spec[1], characterId, itemRowId);
    }
    return deletedTotal;
  }

  private static int deleteIfTableExists(
      Connection connection, String tableName, String deleteSql, long characterId, long itemRowId)
      throws SQLException {
    if (!TradeModels.tableExists(connection, tableName)) {
      return 0;
    }
    try (PreparedStatement stmt = connection.prepareStatement(deleteSql)) {
      stmt.setLong(1, characterId);
      stmt.setLong(2, itemRowId);
      return stmt.executeUpdate();
    }
  }
}
