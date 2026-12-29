/* 【模块职责】管理 p12_bingo_board 建表、棋盘读写、库存扣券与连线发奖台账。
 * 【上游入口与下游输出】供 P12BingoEventService 在 runAtomic 事务内外调用；复用 RewardInventory 发奖。
 * 【线程模型与不变量】ensureSchema 在独立 WriteTxn 中幂等提交；事务内任一步失败均随外层回滚。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改表结构或扣券发奖后运行 P12BingoEventRegression 与 P12AllWavesRegression。
 */

package org.jfzr.feature;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.WeakHashMap;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.data.dao.RewardInventory;
import org.jfzr.economy.TradeModels;
import org.jfzr.feature.P12BingoEventService.BoardState;

final class P12BingoBoardStore {
  private static final String CREATE_TABLE_SQL =
      "CREATE TABLE IF NOT EXISTS p12_bingo_board ("
          + "character_id INTEGER NOT NULL,"
          + "event_id TEXT NOT NULL,"
          + "board_number INTEGER NOT NULL DEFAULT 1,"
          + "opened_mask INTEGER NOT NULL DEFAULT 0,"
          + "claimed_line_mask INTEGER NOT NULL DEFAULT 0,"
          + "stack_reward_mask INTEGER NOT NULL DEFAULT 0,"
          + "reset_count INTEGER NOT NULL DEFAULT 0,"
          + "updated_at INTEGER NOT NULL,"
          + "PRIMARY KEY (character_id, event_id))";

  private static final WeakHashMap<Database, Boolean> SCHEMA_READY = new WeakHashMap<>();

  private P12BingoBoardStore() {}

  static void ensureSchema(Database database) {
    if (database == null) {
      throw new IllegalArgumentException("database must not be null");
    }
    synchronized (SCHEMA_READY) {
      try (Connection connection = database.open();
          WriteTxn txn = WriteTxn.withFiveSecondWait(connection)) {
        ensureSchema(connection);
        txn.commit();
        SCHEMA_READY.put(database, Boolean.TRUE);
      } catch (SQLException failure) {
        throw new IllegalStateException("Failed to initialize p12_bingo_board schema", failure);
      }
    }
  }

  static void ensureSchema(Connection connection) throws SQLException {
    try (Statement statement = connection.createStatement()) {
      statement.execute(CREATE_TABLE_SQL);
    }
  }

  static void ensureSchemaOnce(Database database) {
    synchronized (SCHEMA_READY) {
      if (Boolean.TRUE.equals(SCHEMA_READY.get(database))) {
        return;
      }
    }
    ensureSchema(database);
  }

  static BoardState loadBoardReadOnly(Database database, int characterId, String eventId) {
    try (Connection connection = database.open()) {
      return loadBoardInTx(connection, characterId, eventId);
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to read p12_bingo_board", failure);
    }
  }

  static BoardState loadBoardInTx(Connection connection, int characterId, String eventId)
      throws SQLException {
    String sql =
        "SELECT board_number, opened_mask, claimed_line_mask, stack_reward_mask, reset_count "
            + "FROM p12_bingo_board WHERE character_id = ? AND event_id = ?";
    try (PreparedStatement query = connection.prepareStatement(sql)) {
      query.setInt(1, characterId);
      query.setString(2, eventId);
      try (ResultSet rows = query.executeQuery()) {
        if (!rows.next()) {
          return null;
        }
        return new BoardState(
            rows.getInt(1), rows.getInt(2), rows.getInt(3), rows.getInt(4), rows.getInt(5));
      }
    }
  }

  static void upsertBoardInTx(
      Connection connection, int characterId, String eventId, BoardState board, long nowMillis)
      throws SQLException {
    String sql =
        "INSERT INTO p12_bingo_board "
            + "(character_id, event_id, board_number, opened_mask, claimed_line_mask, "
            + "stack_reward_mask, reset_count, updated_at) "
            + "VALUES (?, ?, ?, ?, ?, ?, ?, ?) "
            + "ON CONFLICT(character_id, event_id) DO UPDATE SET "
            + "board_number = excluded.board_number, opened_mask = excluded.opened_mask, "
            + "claimed_line_mask = excluded.claimed_line_mask, "
            + "stack_reward_mask = excluded.stack_reward_mask, "
            + "reset_count = excluded.reset_count, updated_at = excluded.updated_at";
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setInt(1, characterId);
      statement.setString(2, eventId);
      statement.setInt(3, board.boardNumber());
      statement.setInt(4, board.openedMask());
      statement.setInt(5, board.claimedLineMask());
      statement.setInt(6, board.stackRewardMask());
      statement.setInt(7, board.resetCount());
      statement.setLong(8, nowMillis);
      statement.executeUpdate();
    }
  }

  static void consumeBingoTicketIfStockPresent(
      Connection connection, int characterId, int tabIndex, int slotIndex) throws SQLException {
    if (!hasStockCharacterInventory(connection, characterId)) {
      return;
    }
    boolean hasTab = StockLedgerRows.hasColumn(connection, "character_inventory", "tab");
    String selectSql =
        hasTab
            ? "SELECT id, stack_count FROM character_inventory "
                + "WHERE character_id = ? AND tab = ? AND slot_index = ? AND equipped = 0 LIMIT 2"
            : "SELECT id, stack_count FROM character_inventory "
                + "WHERE character_id = ? AND slot_index = ? AND equipped = 0 LIMIT 2";
    long rowId;
    int stackCount;
    try (PreparedStatement query = connection.prepareStatement(selectSql)) {
      query.setInt(1, characterId);
      if (hasTab) {
        query.setInt(2, tabIndex);
        query.setInt(3, slotIndex);
      } else {
        query.setInt(2, slotIndex);
      }
      try (ResultSet rows = query.executeQuery()) {
        if (!rows.next()) {
          throw new BusinessRejectionException("missing bingo ticket at slot " + slotIndex);
        }
        rowId = rows.getLong(1);
        stackCount = rows.getInt(2);
        if (stackCount < 1 || rows.next()) {
          throw new BusinessRejectionException("invalid bingo ticket stack at slot " + slotIndex);
        }
      }
    }
    deductSingleTicketRow(connection, characterId, rowId, stackCount);
  }

  private static void deductSingleTicketRow(
      Connection connection, int characterId, long rowId, int stackCount) throws SQLException {
    String sql =
        stackCount > 1
            ? "UPDATE character_inventory SET stack_count = stack_count - 1 "
                + "WHERE id = ? AND character_id = ? AND equipped = 0 AND stack_count >= 1"
            : "DELETE FROM character_inventory WHERE id = ? AND character_id = ? AND equipped = 0";
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setLong(1, rowId);
      statement.setInt(2, characterId);
      if (statement.executeUpdate() != 1) {
        throw new BusinessRejectionException("concurrent bingo ticket deduction failed");
      }
    }
  }

  static void recordAndGrantRewardInTx(
      Connection connection,
      int characterId,
      String idemKey,
      String operation,
      String rewardItemId,
      long nowMillis)
      throws SQLException {
    String sql =
        "INSERT INTO p12_idempotency_ledger "
            + "(character_id, idem_key, operation, result_code, created_at) "
            + "VALUES (?, ?, ?, 0, ?)";
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setInt(1, characterId);
      statement.setString(2, idemKey);
      statement.setString(3, operation);
      statement.setLong(4, nowMillis);
      statement.executeUpdate();
    }
    if (!hasRewardCatalogItem(connection, characterId, rewardItemId)) {
      return;
    }
    try {
      RewardInventory.give(connection, characterId, rewardItemId, 1);
    } catch (RewardInventory.Full full) {
      throw new BusinessRejectionException("inventory full for bingo reward");
    } catch (SQLException failure) {
      throw failure;
    } catch (Exception failure) {
      throw new SQLException("bingo reward grant failed", failure);
    }
  }

  private static boolean hasStockCharacterInventory(Connection connection, int characterId)
      throws SQLException {
    if (!TradeModels.tableExists(connection, "game_character")
        || !TradeModels.tableExists(connection, "character_inventory")) {
      return false;
    }
    try (PreparedStatement query =
        connection.prepareStatement("SELECT 1 FROM game_character WHERE id = ? LIMIT 1")) {
      query.setInt(1, characterId);
      try (ResultSet rows = query.executeQuery()) {
        return rows.next();
      }
    }
  }

  private static boolean hasRewardCatalogItem(
      Connection connection, int characterId, String itemId) throws SQLException {
    if (!hasStockCharacterInventory(connection, characterId)
        || !TradeModels.tableExists(connection, "ItemInfo")
        || !TradeModels.tableExists(connection, "inventory_tab_map")
        || !TradeModels.tableExists(connection, "InventoryExtendLevelInfo")) {
      return false;
    }
    String sql =
        "SELECT 1 FROM ItemInfo i JOIN inventory_tab_map m ON m.code = i.InventoryTab "
            + "WHERE m.code <> 'PENDING' AND i.Id = ? LIMIT 1";
    try (PreparedStatement query = connection.prepareStatement(sql)) {
      query.setString(1, itemId);
      try (ResultSet rows = query.executeQuery()) {
        return rows.next();
      }
    }
  }
}
