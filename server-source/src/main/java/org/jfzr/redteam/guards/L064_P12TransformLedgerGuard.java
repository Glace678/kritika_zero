/* 【模块职责】提供 P12 养成扣费统一双录账本与堆叠身份校验无状态防御胶囊，复用 UnifiedGameLedgerRepository 与 StockIdentity 契约。
 * 【上游入口与下游输出】供 ReforgeDiceService、StarEngraveService 及可选 JewelSocketService 在既有 runAtomic 写事务内调用；读写 economy_ledger_tx 与 economy_double_entry_journal。
 * 【线程模型与不变量】无共享可变状态，不自行开启或提交事务；账本激活时强制执行钱包后置校验、材料归属/唯一身份校验与借贷成对入账，任一失败抛 BusinessRejectionException 触发整事务回滚。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更后运行 python3 server-source/build.py 与 java -ea org.jfzr.redteam.fuzz.L064_P12TransformLedgerFuzzTest。
 */

package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.zenith.StockIdentity;
import org.jfzr.economy.zenith.UnifiedGameLedgerRepository;
import org.jfzr.feature.P12StockSaveBridge;

/**
 * Stateless double-entry ledger and {@link StockIdentity} guard capsule for Phase 12 inventory
 * transform sinks ({@code ReforgeDiceService}, {@code StarEngraveService}, and optional
 * {@code JewelSocketService}).
 */
public final class L064_P12TransformLedgerGuard {
  public static final String SINK_REFORGE_DICE = "reforge_dice";
  public static final String SINK_STAR_ENGRAVE = "star_engrave";
  public static final String SINK_JEWEL_SOCKET = "jewel_socket";

  private static final String READ_WALLET_SQL = """
      SELECT gold, dia FROM game_character
      WHERE id = ? AND typeof(gold) = 'integer' AND typeof(dia) = 'integer'
        AND gold BETWEEN 0 AND 2147483647 AND dia BETWEEN 0 AND 2147483647
      """;
  private static final String UPDATE_WALLET_WITH_TS_SQL =
      "UPDATE game_character SET gold = ?, dia = ?, updated_at = datetime('now') "
          + "WHERE id = ? AND gold = ? AND dia = ?";
  private static final String UPDATE_WALLET_PLAIN_SQL =
      "UPDATE game_character SET gold = ?, dia = ? WHERE id = ? AND gold = ? AND dia = ?";
  private static final String UPDATE_STACK_SQL =
      "UPDATE character_inventory SET stack_count = stack_count - ? "
          + "WHERE id = ? AND character_id = ? AND item_id = ? AND equipped = 0 AND stack_count = ?";
  private static final String DELETE_STACK_SQL =
      "DELETE FROM character_inventory "
          + "WHERE id = ? AND character_id = ? AND item_id = ? AND equipped = 0 AND stack_count = ?";

  private L064_P12TransformLedgerGuard() {}

  private record StackRow(long rowId, int tab, int slotIndex, int stackCount) {}

  /**
   * Opens a transaction-scoped {@link UnifiedGameLedgerRepository} when the operation incurs any
   * gold or material cost, the unified ledger is enabled, and {@code character_inventory} carries
   * {@link StockIdentity} columns. Returns {@code null} for compatible fallback on legacy mode or
   * minimal isolated test schemas.
   */
  public static UnifiedGameLedgerRepository openLedgerIfActive(
      Connection conn, int opcode, long goldCost, boolean hasMaterialCost) throws SQLException {
    requireConnection(conn);
    if (goldCost < 0L) {
      throw new BusinessRejectionException("Negative gold cost is not allowed");
    }
    if ((goldCost == 0L && !hasMaterialCost) || !UnifiedGameLedgerRepository.enabled()) {
      return null;
    }
    if (!StockIdentity.hasIdentityColumns(conn)) {
      return null;
    }
    return new UnifiedGameLedgerRepository(conn, opcode, null);
  }

  /** Convenience overload accepting an integer material count. */
  public static UnifiedGameLedgerRepository openLedgerIfActive(
      Connection conn, int opcode, long goldCost, int materialCount) throws SQLException {
    if (materialCount < 0) {
      throw new BusinessRejectionException("Negative material count is not allowed");
    }
    return openLedgerIfActive(conn, opcode, goldCost, materialCount > 0);
  }

  /**
   * Verifies post-deduction wallet state via {@link StockIdentity#assertWallet} and records the
   * paired double-entry gold consumption posting when {@code journal} is active.
   */
  public static void recordGoldConsume(
      Connection conn,
      UnifiedGameLedgerRepository journal,
      int characterId,
      String sinkAccount,
      long goldCost,
      long[] walletAfter)
      throws SQLException {
    requireConnection(conn);
    if (goldCost < 0L) {
      throw new BusinessRejectionException("Negative gold cost is not allowed");
    }
    if (journal == null || goldCost == 0L) {
      return;
    }
    requirePositiveOwner(characterId);
    requireSinkAccount(sinkAccount);
    if (walletAfter == null || walletAfter.length < 2 || walletAfter[0] < 0L || walletAfter[1] < 0L) {
      throw new BusinessRejectionException("Invalid post-deduction wallet snapshot");
    }
    StockIdentity.assertWallet(conn, characterId, walletAfter[0], walletAfter[1]);
    journal.consume(characterId, sinkAccount, "GOLD", 0L, goldCost, walletAfter[0]);
  }

  /**
   * Pure-SQL atomic gold deduction helper for standalone unit tests and callers outside
   * {@code org.jfzr.feature} that cannot import package-private {@code StockLedgerRows}.
   */
  public static long[] deductGoldAndRecord(
      Connection conn,
      UnifiedGameLedgerRepository journal,
      int characterId,
      String sinkAccount,
      long goldCost)
      throws SQLException {
    requireConnection(conn);
    if (goldCost < 0L) {
      throw new BusinessRejectionException("Negative gold cost is not allowed");
    }
    if (goldCost == 0L) {
      return null;
    }
    requirePositiveOwner(characterId);
    long[] current = readWallet(conn, characterId);
    long nextGold = computeNextGold(current[0], goldCost);
    applyWalletCasUpdate(conn, characterId, current[0], current[1], nextGold);
    long[] after = new long[] {nextGold, current[1]};
    recordGoldConsume(conn, journal, characterId, sinkAccount, goldCost, after);
    return after;
  }

  /**
   * Atomically deducts {@code take} units from a single {@code character_inventory} row, enforcing
   * {@link StockIdentity#owned} before mutation and {@link StockIdentity#assertStack} plus
   * {@link UnifiedGameLedgerRepository#consume} after mutation whenever {@code journal} is active.
   */
  public static int deductStackRowAndRecord(
      Connection conn,
      UnifiedGameLedgerRepository journal,
      int characterId,
      String sinkAccount,
      long rowId,
      String itemId,
      int currentStack,
      int take)
      throws SQLException {
    requireConnection(conn);
    requirePositiveOwner(characterId);
    if (rowId <= 0L || itemId == null || itemId.isBlank() || currentStack <= 0 || take <= 0 || take > currentStack) {
      throw new BusinessRejectionException("Invalid material stack deduction arguments");
    }
    long uid = 0L;
    if (journal != null) {
      requireSinkAccount(sinkAccount);
      uid = StockIdentity.owned(conn, characterId, rowId);
    }
    int remainingAfter = currentStack - take;
    applyStackMutation(conn, characterId, rowId, itemId, currentStack, take, remainingAfter);
    if (journal != null) {
      StockIdentity.assertStack(conn, characterId, uid, itemId, remainingAfter);
      journal.consume(
          characterId,
          sinkAccount,
          UnifiedGameLedgerRepository.item(itemId),
          uid,
          take,
          remainingAfter);
    }
    return remainingAfter;
  }

  /**
   * Deducts {@code needed} units of {@code itemId} across eligible unequipped, unexpired stacks
   * (excluding {@code excludeRowId}) and records paired double-entry ledger postings per stack.
   */
  public static List<P12StockSaveBridge.InventorySlotSync> deductMaterialStacksAndRecord(
      Connection conn,
      UnifiedGameLedgerRepository journal,
      int characterId,
      String sinkAccount,
      long excludeRowId,
      String itemId,
      int needed)
      throws SQLException {
    requireConnection(conn);
    if (needed < 0) {
      throw new BusinessRejectionException("Negative material count is not allowed");
    }
    if (needed == 0) {
      return List.of();
    }
    requirePositiveOwner(characterId);
    if (itemId == null || itemId.isBlank()) {
      throw new BusinessRejectionException("Material item ID not configured");
    }
    List<StackRow> stacks = loadEligibleStacks(conn, characterId, excludeRowId, itemId);
    Set<P12StockSaveBridge.InventorySlotSync> synced = new LinkedHashSet<>();
    int remaining = needed;
    for (StackRow stack : stacks) {
      if (remaining <= 0) {
        break;
      }
      int take = Math.min(remaining, stack.stackCount());
      deductStackRowAndRecord(
          conn, journal, characterId, sinkAccount, stack.rowId(), itemId, stack.stackCount(), take);
      synced.add(new P12StockSaveBridge.InventorySlotSync(stack.tab(), stack.slotIndex(), 0));
      remaining -= take;
    }
    if (remaining > 0) {
      throw new BusinessRejectionException("Insufficient material: " + itemId);
    }
    return List.copyOf(synced);
  }

  private static long[] readWallet(Connection conn, int characterId) throws SQLException {
    try (PreparedStatement query = conn.prepareStatement(READ_WALLET_SQL)) {
      query.setInt(1, characterId);
      try (ResultSet rows = query.executeQuery()) {
        if (!rows.next()) {
          throw new BusinessRejectionException("Unknown stock character: " + characterId);
        }
        return new long[] {rows.getLong(1), rows.getLong(2)};
      }
    }
  }

  private static long computeNextGold(long currentGold, long goldCost) {
    long nextGold;
    try {
      nextGold = Math.subtractExact(currentGold, goldCost);
    } catch (ArithmeticException overflow) {
      throw new BusinessRejectionException("Wallet arithmetic overflow");
    }
    if (nextGold < 0L || nextGold > Integer.MAX_VALUE) {
      throw new BusinessRejectionException("Insufficient funds or wallet ceiling exceeded");
    }
    return nextGold;
  }

  private static void applyWalletCasUpdate(
      Connection conn, int characterId, long currentGold, long currentDia, long nextGold)
      throws SQLException {
    String sql =
        hasColumn(conn, "game_character", "updated_at")
            ? UPDATE_WALLET_WITH_TS_SQL
            : UPDATE_WALLET_PLAIN_SQL;
    try (PreparedStatement update = conn.prepareStatement(sql)) {
      update.setLong(1, nextGold);
      update.setLong(2, currentDia);
      update.setInt(3, characterId);
      update.setLong(4, currentGold);
      update.setLong(5, currentDia);
      if (update.executeUpdate() != 1) {
        throw new BusinessRejectionException("Concurrent wallet mutation detected");
      }
    }
  }

  private static void applyStackMutation(
      Connection conn,
      int characterId,
      long rowId,
      String itemId,
      int currentStack,
      int take,
      int remainingAfter)
      throws SQLException {
    if (remainingAfter > 0) {
      try (PreparedStatement update = conn.prepareStatement(UPDATE_STACK_SQL)) {
        update.setInt(1, take);
        update.setLong(2, rowId);
        update.setInt(3, characterId);
        update.setString(4, itemId);
        update.setInt(5, currentStack);
        if (update.executeUpdate() != 1) {
          throw new BusinessRejectionException("Concurrent material stack update failed");
        }
      }
      return;
    }
    try (PreparedStatement delete = conn.prepareStatement(DELETE_STACK_SQL)) {
      delete.setLong(1, rowId);
      delete.setInt(2, characterId);
      delete.setString(3, itemId);
      delete.setInt(4, currentStack);
      if (delete.executeUpdate() != 1) {
        throw new BusinessRejectionException("Concurrent material stack delete failed");
      }
    }
  }

  private static List<StackRow> loadEligibleStacks(
      Connection conn, int characterId, long excludeRowId, String itemId) throws SQLException {
    String tabExpr = hasColumn(conn, "character_inventory", "tab") ? "tab" : "0";
    String expireClause =
        hasColumn(conn, "character_inventory", "expire_time")
            ? " AND (expire_time IS NULL OR trim(expire_time) = '' OR datetime(expire_time) > datetime('now'))"
            : "";
    String sql =
        "SELECT id, " + tabExpr + ", slot_index, stack_count FROM character_inventory "
            + "WHERE character_id = ? AND item_id = ? AND id <> ? AND equipped = 0 AND stack_count > 0"
            + expireClause
            + " ORDER BY slot_index ASC, id ASC";
    List<StackRow> rows = new ArrayList<>();
    try (PreparedStatement query = conn.prepareStatement(sql)) {
      query.setInt(1, characterId);
      query.setString(2, itemId);
      query.setLong(3, excludeRowId);
      try (ResultSet rs = query.executeQuery()) {
        while (rs.next()) {
          rows.add(new StackRow(rs.getLong(1), rs.getInt(2), rs.getInt(3), rs.getInt(4)));
        }
      }
    }
    return rows;
  }

  private static boolean hasColumn(Connection conn, String tableName, String columnName)
      throws SQLException {
    String sql = "SELECT 1 FROM pragma_table_info(?) WHERE name = ? LIMIT 1";
    try (PreparedStatement query = conn.prepareStatement(sql)) {
      query.setString(1, tableName);
      query.setString(2, columnName);
      try (ResultSet rs = query.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static void requireConnection(Connection conn) {
    if (conn == null) {
      throw new BusinessRejectionException("Missing database connection");
    }
  }

  private static void requirePositiveOwner(int characterId) {
    if (characterId <= 0) {
      throw new BusinessRejectionException("Unknown stock character: " + characterId);
    }
  }

  private static void requireSinkAccount(String sinkAccount) {
    if (sinkAccount == null || sinkAccount.isBlank()) {
      throw new BusinessRejectionException("Missing ledger sink account");
    }
  }
}
