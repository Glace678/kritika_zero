// 【模块职责】单人模式保护石防误耗拦截与背包/仓库/重鉴定行级 CAS 写守卫胶囊。
// 【上游入口与下游输出】供 RuneEnhancement、InventoryBagStore、InventoryActionDao、BankItemTransfers、BankService、EquipmentIdentificationValues 单行接线调用；不匹配时抛异常触发调用方事务回滚。
// 【线程模型与不变量】无状态纯静态方法，复用调用方已开启的 SQLite 即时写事务连接；严禁改动原版成功率与费用曲线，且单人模式仅拦截保护石不误拦增幅/幸运符文。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更校验或 SQL 谓词后运行 EnhanceReidentifyRaceTest 与 test.py 全量回归。

package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import org.jfzr.util.SlotKey;

/**
 * L081 defense capsule: prevents pointless protection-scroll consumption in solo mode (where
 * enhancement failure never downgrades) and enforces row-level CAS predicates on inventory, bank,
 * and reidentify material writes.
 */
public final class L081_SoloProtectAndCasGuard {
  private static final String SQL_MOVE_BAG_SLOT =
      "UPDATE character_inventory SET slot_index=?,slot_key=? "
          + "WHERE id=? AND character_id=? AND tab=? AND slot_index=? AND stack_count=? AND equipped=0";

  private static final String SQL_DELETE_BAG_STACK =
      "DELETE FROM character_inventory "
          + "WHERE id=? AND character_id=? AND tab=? AND slot_index=? AND stack_count=? AND equipped=0";

  private static final String SQL_UPDATE_BAG_STACK =
      "UPDATE character_inventory SET stack_count=? "
          + "WHERE id=? AND character_id=? AND tab=? AND slot_index=? AND stack_count=? AND equipped=0";

  private static final String SQL_DELETE_BANK_ITEM =
      "DELETE FROM p8_bank_item "
          + "WHERE id=? AND owner_id=? AND category=? AND page=? AND slot=? AND stack_count=?";

  private static final String SQL_UPDATE_BANK_ITEM =
      "UPDATE p8_bank_item SET stack_count=? "
          + "WHERE id=? AND owner_id=? AND category=? AND page=? AND slot=? AND stack_count=?";

  private L081_SoloProtectAndCasGuard() {}

  /**
   * Blocks protection-scroll consumption in solo mode because {@code EnhanceService.settleOutcome}
   * never downgrades on failure when {@code soloEnabled=true}. Lucky/bonus runes ({@code
   * hasProtectRune=false}) remain permitted.
   */
  public static void rejectUnneededProtectStoneInSolo(boolean soloEnabled, boolean hasProtectRune) {
    if (soloEnabled && hasProtectRune) {
      throw new IllegalArgumentException(
          "Solo mode never downgrades equipment; protection scroll is not needed");
    }
  }

  /**
   * Row-level CAS move for {@code InventoryBagStore.swapSlotRows}: asserts the row is still
   * unequipped in {@code expectedSlot} with {@code expectedStack} before relocating to {@code
   * targetSlot}.
   */
  public static void moveBagSlotCas(
      Connection conn,
      long rowId,
      long characterId,
      int tab,
      int expectedSlot,
      int expectedStack,
      int targetSlot)
      throws SQLException {
    requireConnection(conn);
    if (expectedSlot < 0 || targetSlot < 0 || expectedStack < 1) {
      throw new IllegalArgumentException("Invalid bag slot CAS parameters");
    }
    executeSingleRowCas(
        conn,
        SQL_MOVE_BAG_SLOT,
        "Concurrent bag slot move detected: rowId=" + rowId,
        targetSlot,
        SlotKey.of(targetSlot),
        rowId,
        characterId,
        tab,
        expectedSlot,
        expectedStack);
  }

  /**
   * Row-level CAS discard for {@code InventoryActionDao.updateDiscardedStack}: deletes or updates
   * only when {@code slot_index}, {@code stack_count}, and {@code equipped=0} still match.
   */
  public static void discardBagStackCas(
      Connection conn,
      long rowId,
      long characterId,
      int tab,
      int expectedSlot,
      int expectedStack,
      int discardQty)
      throws SQLException {
    decrementBagStackCas(
        conn,
        "discard",
        rowId,
        characterId,
        tab,
        expectedSlot,
        expectedStack,
        discardQty);
  }

  /**
   * Row-level CAS bag debit for {@code BankItemTransfers.debitBag}: deletes or updates only when
   * {@code tab}, {@code slot_index}, {@code stack_count}, and {@code equipped=0} still match.
   */
  public static void debitBagStackCas(
      Connection conn,
      long rowId,
      long characterId,
      int tab,
      int expectedSlot,
      int expectedStack,
      int debitCount)
      throws SQLException {
    decrementBagStackCas(
        conn,
        "bank deposit bag debit",
        rowId,
        characterId,
        tab,
        expectedSlot,
        expectedStack,
        debitCount);
  }

  /**
   * Row-level CAS withdrawal for {@code BankService.takeItem}: deletes or updates {@code
   * p8_bank_item} only when {@code owner_id}, {@code category}, {@code page}, {@code slot}, and
   * {@code stack_count} still match.
   */
  public static void debitBankItemCas(
      Connection conn,
      long bankRowId,
      long ownerId,
      int category,
      int page,
      int slot,
      int expectedStack,
      int takeCount)
      throws SQLException {
    requireConnection(conn);
    if (page < 0 || slot < 0 || expectedStack < 1 || takeCount < 1 || takeCount > expectedStack) {
      throw new IllegalArgumentException("Invalid bank withdrawal CAS parameters");
    }
    int left = expectedStack - takeCount;
    String errorMsg = "Concurrent bank withdrawal detected: bankRowId=" + bankRowId;
    if (left == 0) {
      executeSingleRowCas(
          conn, SQL_DELETE_BANK_ITEM, errorMsg, bankRowId, ownerId, category, page, slot, expectedStack);
      return;
    }
    executeSingleRowCas(
        conn, SQL_UPDATE_BANK_ITEM, errorMsg, left, bankRowId, ownerId, category, page, slot, expectedStack);
  }

  /**
   * Row-level CAS material decrement for {@code EquipmentIdentificationValues.decrementRow}:
   * consumes exactly 1 reidentify catalyst/protector/evaluation item when {@code tab}, {@code
   * slot_index}, {@code stack_count}, and {@code equipped=0} still match.
   */
  public static void decrementReidentifyMaterialCas(
      Connection conn,
      long rowId,
      long characterId,
      int tab,
      int expectedSlot,
      int expectedStack)
      throws SQLException {
    decrementBagStackCas(
        conn,
        "reidentify material decrement",
        rowId,
        characterId,
        tab,
        expectedSlot,
        expectedStack,
        1);
  }

  private static void decrementBagStackCas(
      Connection conn,
      String opName,
      long rowId,
      long characterId,
      int tab,
      int expectedSlot,
      int expectedStack,
      int consumeQty)
      throws SQLException {
    requireConnection(conn);
    if (expectedSlot < 0 || expectedStack < 1 || consumeQty < 1 || consumeQty > expectedStack) {
      throw new IllegalArgumentException("Invalid bag stack CAS parameters for " + opName);
    }
    int remaining = expectedStack - consumeQty;
    String errorMsg = "Concurrent " + opName + " modification detected: rowId=" + rowId;
    if (remaining == 0) {
      executeSingleRowCas(
          conn, SQL_DELETE_BAG_STACK, errorMsg, rowId, characterId, tab, expectedSlot, expectedStack);
      return;
    }
    executeSingleRowCas(
        conn,
        SQL_UPDATE_BAG_STACK,
        errorMsg,
        remaining,
        rowId,
        characterId,
        tab,
        expectedSlot,
        expectedStack);
  }

  private static void executeSingleRowCas(
      Connection conn, String sql, String conflictMessage, Object... args) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      int updated = ps.executeUpdate();
      if (updated != 1) {
        throw new IllegalStateException(conflictMessage + " (updated=" + updated + ")");
      }
    }
  }

  private static void requireConnection(Connection conn) {
    if (conn == null) {
      throw new IllegalArgumentException("Database connection is required");
    }
  }
}
