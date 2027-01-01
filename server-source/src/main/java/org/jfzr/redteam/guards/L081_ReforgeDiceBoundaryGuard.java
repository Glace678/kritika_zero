/* 【模块职责】提供 L081 骰子词条洗练（0xC843/0xC844）五维边界、活跃交易锁、版本乐观 CAS 与复式账本双录守卫胶囊。
 * 【上游入口与下游输出】供 ReforgeDiceService.executeReforgeAtomic 单事务内调用；只读校验角色/背包/交易状态并可选写入 UnifiedGameLedgerRepository。
 * 【线程模型与不变量】无状态纯静态方法，严格复用调用方事务连接，不自行提交或回滚；任何非法边界或版本冲突一律抛出 BusinessRejectionException。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改边界或账本逻辑后运行 python3 server-source/build.py 与 L081_ReforgeDiceRaceTest，严禁改动原版词条权重。
 */

package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.TradeModels;
import org.jfzr.economy.zenith.UnifiedGameLedgerRepository;

/**
 * Drop-in transaction guard capsule for L081 dice reforge five-dimensional boundaries, active trade
 * lock checks, optimistic revision CAS, and double-entry ledger posting.
 */
public final class L081_ReforgeDiceBoundaryGuard {
  public static final int OP_REFORGE_DICE = 0xC844;
  private static final String LEDGER_SINK = "dice_reforge";

  private L081_ReforgeDiceBoundaryGuard() {}

  /** Material consumption entry recorded into {@link UnifiedGameLedgerRepository}. */
  public record ConsumedMat(long rowId, String itemId, int consumedCount, int remainingCount) {
    public ConsumedMat {
      if (rowId <= 0L) {
        throw new BusinessRejectionException("Invalid consumed material rowId: " + rowId);
      }
      if (itemId == null || itemId.isBlank()) {
        throw new BusinessRejectionException("Missing consumed material itemId");
      }
      if (consumedCount <= 0 || remainingCount < 0) {
        throw new BusinessRejectionException(
            "Invalid material ledger quantities: consumed="
                + consumedCount
                + ", remaining="
                + remainingCount);
      }
    }
  }

  /**
   * Single-line convenience gate for {@code ReforgeDiceService.executeReforgeAtomic} combining
   * character/trade checks, target dice item boundary checks, and revision CAS.
   */
  public static void assertAllBeforeReforge(
      Connection connection,
      int characterId,
      long instanceId,
      int actualMaxReforgeCount,
      int expectedReforgeCount)
      throws SQLException {
    assertAliveCharacterAndNoActiveTrade(connection, characterId);
    assertValidDiceItem(connection, characterId, instanceId);
    assertReforgeRevisionCas(actualMaxReforgeCount, expectedReforgeCount);
  }

  /**
   * Verifies that {@code characterId} exists, is not soft-deleted ({@code delete_at IS NULL}), and
   * has no active trade in {@code p12_trade_escrow} or {@code trade_sessions}.
   */
  public static void assertAliveCharacterAndNoActiveTrade(Connection connection, int characterId)
      throws SQLException {
    requireConnectionAndCharacter(connection, characterId);
    if (!TradeModels.tableExists(connection, "game_character")) {
      throw new BusinessRejectionException("Character table unavailable");
    }
    assertCharacterAlive(connection, characterId);
    assertNoActiveP12TradeEscrow(connection, characterId);
    assertNoActiveLiveTradeSession(connection, characterId);
  }

  /**
   * Verifies that the target dice row in {@code character_inventory} belongs to {@code characterId}
   * and satisfies {@code stack_count = 1 AND equipped = 0 AND (durability > 0 OR
   * EquipInfo_MaxDurability <= 0)}.
   */
  public static void assertValidDiceItem(Connection connection, int characterId, long instanceId)
      throws SQLException {
    requireConnectionAndCharacter(connection, characterId);
    if (instanceId <= 0L) {
      throw new BusinessRejectionException("Invalid dice instanceId: " + instanceId);
    }
    if (!TradeModels.tableExists(connection, "character_inventory")) {
      throw new BusinessRejectionException("Inventory table unavailable");
    }
    boolean hasDurability = TradeModels.columnExists(connection, "character_inventory", "durability");
    boolean hasItemRowId = TradeModels.columnExists(connection, "character_inventory", "item_row_id");
    DiceItemRow row = loadDiceItemRow(connection, characterId, instanceId, hasDurability, hasItemRowId);
    if (row.stackCount() != 1) {
      throw new BusinessRejectionException(
          "Dice item must be single stack (stack_count=1), actual=" + row.stackCount());
    }
    if (row.equipped() != 0) {
      throw new BusinessRejectionException("Equipped dice item cannot be reforged: " + instanceId);
    }
    if (hasDurability) {
      assertDiceDurabilityHealthy(connection, row);
    }
  }

  /**
   * Optimistic revision CAS guard for {@code lockedSlots} concurrency.
   *
   * <p>When {@code expectedReforgeCount < 0}, compatibility mode is active for legacy {@code 0xC844}
   * packets that do not carry an explicit revision field.
   */
  public static void assertReforgeRevisionCas(int actualMaxReforgeCount, int expectedReforgeCount) {
    if (actualMaxReforgeCount < 0) {
      throw new BusinessRejectionException(
          "Invalid actual reforge revision: " + actualMaxReforgeCount);
    }
    if (expectedReforgeCount < 0) {
      return;
    }
    if (actualMaxReforgeCount != expectedReforgeCount) {
      throw new BusinessRejectionException(
          "Reforge revision CAS mismatch: expected="
              + expectedReforgeCount
              + ", actual="
              + actualMaxReforgeCount);
    }
  }

  /**
   * Posts gold and consumed material entries to {@link UnifiedGameLedgerRepository} inside the
   * caller's active transaction when the unified ledger is enabled.
   */
  public static void recordDiceReforgeLedgerIfEnabled(
      Connection connection,
      int characterId,
      long instanceId,
      long goldCost,
      List<ConsumedMat> consumedMats)
      throws SQLException {
    if (!UnifiedGameLedgerRepository.enabled()) {
      return;
    }
    requireConnectionAndCharacter(connection, characterId);
    if (instanceId <= 0L || goldCost < 0L) {
      throw new BusinessRejectionException(
          "Invalid dice reforge ledger arguments: instanceId=" + instanceId + ", goldCost=" + goldCost);
    }
    List<ConsumedMat> materials = consumedMats == null ? List.of() : consumedMats;
    if (goldCost == 0L && materials.isEmpty()) {
      return;
    }
    UnifiedGameLedgerRepository ledger =
        new UnifiedGameLedgerRepository(connection, OP_REFORGE_DICE, null);
    if (goldCost > 0L) {
      long remainingGold = readRemainingGold(connection, characterId);
      ledger.consume(characterId, LEDGER_SINK, "GOLD", 0L, goldCost, remainingGold);
    }
    for (ConsumedMat mat : materials) {
      if (mat == null) {
        throw new BusinessRejectionException("Null consumed material entry");
      }
      ledger.consume(
          characterId,
          LEDGER_SINK,
          UnifiedGameLedgerRepository.item(mat.itemId()),
          mat.rowId(),
          mat.consumedCount(),
          mat.remainingCount());
    }
  }

  private record DiceItemRow(
      long instanceId,
      String itemId,
      long itemRowId,
      int stackCount,
      int equipped,
      double durability) {}

  private static void requireConnectionAndCharacter(Connection connection, int characterId) {
    if (connection == null || characterId <= 0) {
      throw new BusinessRejectionException(
          "Invalid connection or characterId: " + characterId);
    }
  }

  private static void assertCharacterAlive(Connection connection, int characterId)
      throws SQLException {
    boolean hasDeleteAt = TradeModels.columnExists(connection, "game_character", "delete_at");
    String sql =
        hasDeleteAt
            ? "SELECT 1 FROM game_character WHERE id = ? AND (delete_at IS NULL OR trim(delete_at) = '') LIMIT 1"
            : "SELECT 1 FROM game_character WHERE id = ? LIMIT 1";
    try (PreparedStatement query = connection.prepareStatement(sql)) {
      query.setInt(1, characterId);
      try (ResultSet rows = query.executeQuery()) {
        if (!rows.next()) {
          throw new BusinessRejectionException(
              "Character does not exist or is soft-deleted: " + characterId);
        }
      }
    }
  }

  private static void assertNoActiveP12TradeEscrow(Connection connection, int characterId)
      throws SQLException {
    if (!TradeModels.tableExists(connection, "p12_trade_escrow")) {
      return;
    }
    String sql =
        "SELECT 1 FROM p12_trade_escrow "
            + "WHERE (initiator_id = ? OR partner_id = ?) "
            + "AND state IN ('OPEN','ESCROW','LOCKED') LIMIT 1";
    try (PreparedStatement query = connection.prepareStatement(sql)) {
      query.setInt(1, characterId);
      query.setInt(2, characterId);
      try (ResultSet rows = query.executeQuery()) {
        if (rows.next()) {
          throw new BusinessRejectionException(
              "Active p12_trade_escrow blocks dice reforge for character: " + characterId);
        }
      }
    }
  }

  private static void assertNoActiveLiveTradeSession(Connection connection, int characterId)
      throws SQLException {
    if (!TradeModels.tableExists(connection, "trade_sessions")) {
      return;
    }
    String sql =
        "SELECT 1 FROM trade_sessions "
            + "WHERE (initiator_id = ? OR partner_id = ?) "
            + "AND status IN ('PENDING','OPEN','FIRST_CONFIRMED') LIMIT 1";
    try (PreparedStatement query = connection.prepareStatement(sql)) {
      query.setInt(1, characterId);
      query.setInt(2, characterId);
      try (ResultSet rows = query.executeQuery()) {
        if (rows.next()) {
          throw new BusinessRejectionException(
              "Active trade_sessions blocks dice reforge for character: " + characterId);
        }
      }
    }
    if (!TradeModels.columnExists(connection, "trade_sessions", "target_name")
        || !TradeModels.columnExists(connection, "game_character", "name")) {
      return;
    }
    String pendingInviteSql =
        "SELECT 1 FROM trade_sessions t JOIN game_character c ON c.id = ? "
            + "WHERE t.status = 'PENDING' AND TRIM(t.target_name) = TRIM(c.name) LIMIT 1";
    try (PreparedStatement query = connection.prepareStatement(pendingInviteSql)) {
      query.setInt(1, characterId);
      try (ResultSet rows = query.executeQuery()) {
        if (rows.next()) {
          throw new BusinessRejectionException(
              "Pending trade invite blocks dice reforge for character: " + characterId);
        }
      }
    }
  }

  private static DiceItemRow loadDiceItemRow(
      Connection connection,
      int characterId,
      long instanceId,
      boolean hasDurability,
      boolean hasItemRowId)
      throws SQLException {
    String durExpr = hasDurability ? "COALESCE(durability, 0.0)" : "1.0";
    String rowIdExpr = hasItemRowId ? "COALESCE(item_row_id, 0)" : "0";
    String sql =
        "SELECT item_id, "
            + rowIdExpr
            + ", stack_count, equipped, "
            + durExpr
            + " FROM character_inventory WHERE id = ? AND character_id = ? LIMIT 1";
    try (PreparedStatement query = connection.prepareStatement(sql)) {
      query.setLong(1, instanceId);
      query.setInt(2, characterId);
      try (ResultSet rows = query.executeQuery()) {
        if (!rows.next()) {
          throw new BusinessRejectionException(
              "Target dice not owned by character: instanceId="
                  + instanceId
                  + ", characterId="
                  + characterId);
        }
        return new DiceItemRow(
            instanceId,
            rows.getString(1),
            rows.getLong(2),
            rows.getInt(3),
            rows.getInt(4),
            rows.getDouble(5));
      }
    }
  }

  private static void assertDiceDurabilityHealthy(Connection connection, DiceItemRow row)
      throws SQLException {
    double durability = row.durability();
    if (!Double.isFinite(durability)) {
      throw new BusinessRejectionException("Non-finite dice durability: " + durability);
    }
    if (durability > 0.0) {
      return;
    }
    double maxDurability = resolveMaxDurability(connection, row.itemRowId(), row.itemId());
    if (!Double.isFinite(maxDurability) || maxDurability > 0.0) {
      throw new BusinessRejectionException(
          "Broken dice item cannot be reforged: durability="
              + durability
              + ", maxDurability="
              + maxDurability);
    }
  }

  private static double resolveMaxDurability(
      Connection connection, long itemRowId, String itemId) throws SQLException {
    if (!TradeModels.tableExists(connection, "ItemInfo")
        || !TradeModels.columnExists(connection, "ItemInfo", "EquipInfo_MaxDurability")) {
      return 1.0;
    }
    String sql =
        "SELECT COALESCE("
            + "(SELECT NULLIF(TRIM(CAST(i1.EquipInfo_MaxDurability AS TEXT)), '') "
            + " FROM ItemInfo i1 WHERE i1.row_id = ? AND i1.Id = ? LIMIT 1), "
            + "(SELECT NULLIF(TRIM(CAST(i2.EquipInfo_MaxDurability AS TEXT)), '') "
            + " FROM ItemInfo i2 WHERE i2.Id = ? ORDER BY i2.row_id LIMIT 1), "
            + "'0')";
    try (PreparedStatement query = connection.prepareStatement(sql)) {
      query.setLong(1, itemRowId);
      query.setString(2, itemId);
      query.setString(3, itemId);
      try (ResultSet rows = query.executeQuery()) {
        if (!rows.next()) {
          return 0.0;
        }
        return parseDoubleOrZero(rows.getString(1));
      }
    }
  }

  private static double parseDoubleOrZero(String raw) {
    if (raw == null || raw.isBlank()) {
      return 0.0;
    }
    try {
      return Double.parseDouble(raw.trim());
    } catch (NumberFormatException invalid) {
      throw new BusinessRejectionException("Malformed EquipInfo_MaxDurability: " + raw);
    }
  }

  private static long readRemainingGold(Connection connection, int characterId) throws SQLException {
    String sql = "SELECT gold FROM game_character WHERE id = ? LIMIT 1";
    try (PreparedStatement query = connection.prepareStatement(sql)) {
      query.setInt(1, characterId);
      try (ResultSet rows = query.executeQuery()) {
        if (!rows.next()) {
          throw new BusinessRejectionException("Unknown character for ledger gold read: " + characterId);
        }
        long gold = rows.getLong(1);
        if (gold < 0L) {
          throw new BusinessRejectionException("Negative gold balance after deduction: " + gold);
        }
        return gold;
      }
    }
  }
}
