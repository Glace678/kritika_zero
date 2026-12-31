// 【模块职责】提供合成材料托管与穿戴交叉校验、合成双式账本入账、重鉴定保护符/锁定石入账包装与 0xD73C 协议同步判定。
// 【上游入口与下游输出】供 CraftingService、EquipmentIdentificationValues 与 EconomyPacketRouter 单行接线，写入 economy_double_entry_journal。
// 【线程模型与不变量】无状态纯静态方法，在调用方 BEGIN IMMEDIATE 写事务内执行；兼容 UnifiedGameLedgerRepository.enabled()==false 降级模式。
// 【安全修改指南】保持与 StockIdentity、ReforgeCatalystJournal 及 0xE45E/0x3234/60812 契约一致，修改后运行 L065_CraftAndReidentifyLedgerFuzzTest。
package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.data.dao.RewardInventory;
import org.jfzr.economy.TradeModels;
import org.jfzr.economy.zenith.ReforgeCatalystJournal;
import org.jfzr.economy.zenith.StockIdentity;
import org.jfzr.economy.zenith.UnifiedGameLedgerRepository;
import org.jfzr.feature.FeatureDb;
import org.jfzr.protocol.P12ConditionalS2cCodec;

public final class L065_CraftAndReidentifyLedgerGuard {
  public static final int CRAFT_OPCODE = 0xE4E4;
  public static final int OP_REASSIGN_C2S = 0xCA0C;
  public static final int OP_REIDENTIFY_C2S = 0xDAFF;
  public static final int OP_REIDENTIFY_ALL_IN_ONE_C2S = 0xD73C;
  public static final int OP_REIDENTIFY_RESULT_S2C = 0x3234;
  public static final int OP_REIDENTIFY_ALL_IN_ONE_S2C =
      P12ConditionalS2cCodec.OP_REIDENTIFY_ALL_IN_ONE;
  public static final int OP_BACKPACK_SYNC_S2C = 60812;

  private static final String CRAFT_SYSTEM_ACCOUNT = "craft";
  private static final String CHECK_BAG_ROW_SQL =
      "SELECT equipped, slot_index, stack_count FROM character_inventory "
          + "WHERE id=? AND character_id=? LIMIT 1";
  private static final String DELETE_INVENTORY_ROW_SQL =
      "DELETE FROM character_inventory WHERE id=? AND character_id=?";
  private static final String DECREMENT_INVENTORY_ROW_SQL =
      "UPDATE character_inventory SET stack_count=stack_count-1 WHERE id=? AND character_id=?";

  public record ReidentifyReplyPlan(
      int replyOpcode, boolean useAllInOneReply, boolean pushBackpackSync60812) {}

  private L065_CraftAndReidentifyLedgerGuard() {}

  /** Returns true if the inventory row is referenced in character_equipment or p3_worn. */
  public static boolean isWornInEquipmentTables(Connection connection, long owner, long rowId)
      throws SQLException {
    requireConnectionAndOwner(connection, owner);
    if (rowId <= 0L) {
      return false;
    }
    if (hasRowMatch(
        connection,
        "character_equipment",
        "instance_id",
        "SELECT 1 FROM character_equipment WHERE instance_id=? LIMIT 1",
        rowId)) {
      return true;
    }
    return hasRowMatch(
        connection,
        "p3_worn",
        "instance",
        "SELECT 1 FROM p3_worn WHERE instance=? LIMIT 1",
        rowId);
  }

  /**
   * Verifies that a craft material/base-equipment row is unequipped in character_inventory,
   * absent from character_equipment and p3_worn, and has unique active custody via StockIdentity.
   * Returns the verified non-zero stock UID for double-entry ledger settlement.
   */
  public static long verifyCraftMaterialCustody(Connection connection, long owner, long rowId)
      throws SQLException {
    requireConnectionAndOwner(connection, owner);
    if (rowId <= 0L) {
      throw new IllegalArgumentException("Invalid craft material row id");
    }
    assertBagRowConsumable(connection, owner, rowId);
    if (isWornInEquipmentTables(connection, owner, rowId)) {
      throw new BusinessRejectionException("Craft material is currently equipped");
    }
    return resolveOwnedUid(connection, owner, rowId);
  }

  /**
   * Verifies custody and worn-table exclusions for all candidate rows required to satisfy
   * {@code requiredQuantity}, returning a map of inventory rowId to verified stock UID.
   */
  public static Map<Long, Long> verifyAndCaptureMaterialUids(
      Connection connection, long owner, List<FeatureDb.InvRow> candidates, int requiredQuantity)
      throws SQLException {
    requireConnectionAndOwner(connection, owner);
    if (requiredQuantity < 0) {
      throw new IllegalArgumentException("Invalid craft material quantity");
    }
    var captured = new LinkedHashMap<Long, Long>();
    if (requiredQuantity == 0) {
      return captured;
    }
    if (candidates == null || candidates.isEmpty()) {
      throw new IllegalArgumentException("Required craft material missing");
    }
    int remaining = requiredQuantity;
    for (var row : candidates) {
      if (remaining == 0) {
        break;
      }
      if (row == null || row.count() <= 0) {
        throw new IllegalArgumentException("Invalid craft material stack");
      }
      captured.put(row.id(), verifyCraftMaterialCustody(connection, owner, row.id()));
      remaining -= Math.min(remaining, row.count());
    }
    if (remaining != 0) {
      throw new IllegalArgumentException("Required craft material missing");
    }
    return captured;
  }

  /**
   * Records gold fee, all consumed materials/base equipment, and all crafted output grants in one
   * 0xE4E4 double-entry ledger transaction. No-ops cleanly when UnifiedGameLedgerRepository is
   * disabled (legacy fallback mode).
   */
  public static void recordCraftLedger(
      Connection connection,
      long owner,
      int fee,
      long wallet,
      List<RewardInventory.Removed> consumed,
      Map<Long, Long> consumedUids,
      List<FeatureDb.InventoryChange> grants)
      throws SQLException {
    requireConnectionAndOwner(connection, owner);
    if (fee < 0 || wallet < 0L) {
      throw new IllegalArgumentException("Invalid craft fee or wallet balance");
    }
    if (!UnifiedGameLedgerRepository.enabled()) {
      return;
    }
    List<RewardInventory.Removed> safeConsumed = consumed == null ? List.of() : consumed;
    List<FeatureDb.InventoryChange> safeGrants = grants == null ? List.of() : grants;
    if (fee == 0 && safeConsumed.isEmpty() && safeGrants.isEmpty()) {
      return;
    }
    boolean verifyStacks = StockIdentity.hasIdentityColumns(connection);
    var ledger = new UnifiedGameLedgerRepository(connection, CRAFT_OPCODE, null);
    if (fee > 0) {
      ledger.consume(owner, CRAFT_SYSTEM_ACCOUNT, "GOLD", 0L, fee, wallet);
    }
    recordConsumedItems(connection, ledger, owner, safeConsumed, consumedUids, verifyStacks);
    recordGrantedItems(connection, ledger, owner, safeGrants, verifyStacks);
  }

  /** Returns true when modifier consumption should write to UnifiedGameLedgerRepository. */
  public static boolean shouldJournalModifier(boolean requestedJournal) {
    return requestedJournal && UnifiedGameLedgerRepository.enabled();
  }

  /** Validates that the opcode is an accepted reforge/reidentify opcode for modifier journaling. */
  public static int requireReidentifyOpcode(int opcode) {
    if (opcode != OP_REASSIGN_C2S
        && opcode != OP_REIDENTIFY_C2S
        && opcode != OP_REIDENTIFY_ALL_IN_ONE_C2S) {
      throw new IllegalArgumentException("Unsupported reidentify journal opcode: " + opcode);
    }
    return opcode;
  }

  /**
   * Atomically decrements a reidentify protector or lock stone row and journals the consumption via
   * ReforgeCatalystJournal when {@code journal && UnifiedGameLedgerRepository.enabled()}.
   */
  public static RewardInventory.Removed consumeReidentifyModifierRow(
      Connection connection, long owner, FeatureDb.InvRow before, boolean journal, int opcode)
      throws SQLException {
    requireConnectionAndOwner(connection, owner);
    if (before == null || before.id() <= 0L || before.count() <= 0) {
      throw new IllegalArgumentException("Invalid reidentify modifier row");
    }
    boolean activeJournal = shouldJournalModifier(journal);
    ReforgeCatalystJournal proof = activeJournal
        ? ReforgeCatalystJournal.begin(connection, owner, before, requireReidentifyOpcode(opcode))
        : null;
    FeatureDb.InvRow after = buildAfterDecrement(before);
    String sql = after == null ? DELETE_INVENTORY_ROW_SQL : DECREMENT_INVENTORY_ROW_SQL;
    if (executeUpdate(connection, sql, before.id(), owner) != 1) {
      throw new SQLException("Reidentify modifier was not consumed");
    }
    if (proof != null) {
      int remaining = after == null ? 0 : after.count();
      proof.consumed(connection, remaining);
    }
    return new RewardInventory.Removed(before, after);
  }

  /** Resolves the exact S2C reply opcode for 0xDAFF (0x3234) or 0xD73C (0xE45E). */
  public static int resolveReidentifyReplyOpcode(int requestOpcode) {
    if (requestOpcode == OP_REIDENTIFY_ALL_IN_ONE_C2S) {
      return OP_REIDENTIFY_ALL_IN_ONE_S2C;
    }
    if (requestOpcode == OP_REIDENTIFY_C2S) {
      return OP_REIDENTIFY_RESULT_S2C;
    }
    throw new IllegalArgumentException("Unsupported reidentify request opcode: " + requestOpcode);
  }

  /**
   * Returns true when the server must push packet 60812 (backpack item update) after reidentify.
   * Any non-pending commit (no modifiers, or lock-stone without protector) must sync 60812.
   */
  public static boolean shouldPushBackpackSync(int requestOpcode, boolean pending) {
    resolveReidentifyReplyOpcode(requestOpcode);
    return !pending;
  }

  /** Computes the complete reply opcode and 60812 backpack sync plan for a reidentify request. */
  public static ReidentifyReplyPlan planReidentifyReply(
      int requestOpcode, boolean hasModifiers, boolean pending) {
    if (!hasModifiers && pending) {
      throw new IllegalArgumentException("Pending reidentify requires modifiers");
    }
    int replyOpcode = resolveReidentifyReplyOpcode(requestOpcode);
    boolean useAllInOne = requestOpcode == OP_REIDENTIFY_ALL_IN_ONE_C2S;
    return new ReidentifyReplyPlan(replyOpcode, useAllInOne, !pending);
  }

  private static void recordConsumedItems(
      Connection connection,
      UnifiedGameLedgerRepository ledger,
      long owner,
      List<RewardInventory.Removed> consumed,
      Map<Long, Long> consumedUids,
      boolean verifyStacks)
      throws SQLException {
    for (var removed : consumed) {
      if (removed == null || removed.before() == null) {
        throw new IllegalArgumentException("Missing consumed craft item record");
      }
      var before = removed.before();
      int remaining = removed.after() == null ? 0 : removed.after().count();
      int taken = before.count() - remaining;
      if (taken <= 0 || remaining < 0) {
        throw new IllegalArgumentException("Invalid consumed craft item delta");
      }
      long uid = requireCapturedUid(consumedUids, before.id());
      if (verifyStacks) {
        StockIdentity.assertStack(connection, owner, uid, before.itemId(), remaining);
      }
      ledger.consume(
          owner,
          CRAFT_SYSTEM_ACCOUNT,
          UnifiedGameLedgerRepository.item(before.itemId()),
          uid,
          taken,
          remaining);
    }
  }

  private static void recordGrantedItems(
      Connection connection,
      UnifiedGameLedgerRepository ledger,
      long owner,
      List<FeatureDb.InventoryChange> grants,
      boolean verifyStacks)
      throws SQLException {
    for (var change : grants) {
      if (change == null || change.item() == null) {
        throw new IllegalArgumentException("Missing crafted output record");
      }
      var output = change.item();
      int added = change.added();
      if (added <= 0 || added > output.count()) {
        throw new IllegalArgumentException("Invalid crafted output grant count");
      }
      long uid = resolveOwnedUid(connection, owner, output.id());
      if (verifyStacks) {
        StockIdentity.assertStack(connection, owner, uid, output.itemId(), output.count());
      }
      ledger.grant(
          owner,
          CRAFT_SYSTEM_ACCOUNT,
          UnifiedGameLedgerRepository.item(output.itemId()),
          uid,
          added,
          output.count());
    }
  }

  private static long resolveOwnedUid(Connection connection, long owner, long rowId)
      throws SQLException {
    if (StockIdentity.hasIdentityColumns(connection)) {
      return StockIdentity.owned(connection, owner, rowId);
    }
    return rowId;
  }

  private static long requireCapturedUid(Map<Long, Long> consumedUids, long rowId) {
    Long uid = consumedUids == null ? null : consumedUids.get(rowId);
    if (uid == null || uid <= 0L) {
      throw new BusinessRejectionException("Missing verified craft material stock identity");
    }
    return uid;
  }

  private static void assertBagRowConsumable(Connection connection, long owner, long rowId)
      throws SQLException {
    try (PreparedStatement stmt = connection.prepareStatement(CHECK_BAG_ROW_SQL)) {
      stmt.setLong(1, rowId);
      stmt.setLong(2, owner);
      try (ResultSet rows = stmt.executeQuery()) {
        if (!rows.next()) {
          throw new BusinessRejectionException("Craft material not found in inventory");
        }
        int equipped = rows.getInt(1);
        int slotIndex = rows.getInt(2);
        int stackCount = rows.getInt(3);
        if (equipped != 0 || slotIndex < 0 || stackCount <= 0) {
          throw new BusinessRejectionException("Craft material is not an unequipped bag stack");
        }
      }
    }
  }

  private static boolean hasRowMatch(
      Connection connection, String table, String column, String sql, long rowId)
      throws SQLException {
    if (!TradeModels.tableExists(connection, table)
        || !TradeModels.columnExists(connection, table, column)) {
      return false;
    }
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setLong(1, rowId);
      try (ResultSet rows = stmt.executeQuery()) {
        return rows.next();
      }
    }
  }

  private static FeatureDb.InvRow buildAfterDecrement(FeatureDb.InvRow before) {
    if (before.count() == 1) {
      return null;
    }
    return new FeatureDb.InvRow(
        before.id(),
        before.slot(),
        before.tab(),
        before.itemRowId(),
        before.itemId(),
        before.count() - 1,
        false,
        before.optionChoice());
  }

  private static int executeUpdate(Connection connection, String sql, long rowId, long owner)
      throws SQLException {
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setLong(1, rowId);
      stmt.setLong(2, owner);
      return stmt.executeUpdate();
    }
  }

  private static void requireConnectionAndOwner(Connection connection, long owner) {
    if (connection == null) {
      throw new IllegalArgumentException("Database connection is required");
    }
    if (owner <= 0L) {
      throw new IllegalArgumentException("Invalid owner id");
    }
  }
}
