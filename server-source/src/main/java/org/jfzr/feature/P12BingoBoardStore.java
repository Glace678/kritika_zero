/* 【模块职责】封装 p12_bingo_board 与奖励台账的 SQLite 建表、读写及真实库存消耗/发奖。
 * 【上游入口与下游输出】P12BingoEventService 调用；独立提交 DDL，并在外层 runAtomic(true) 事务内操作表与库存。
 * 【线程模型与不变量】ensureSchema 按 Database 幂等提交且不进入业务回滚事务；库存扣除与发奖严格原子一致。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改表结构或库存桥接后运行 P12BingoEventRegression 与 P12AllWavesRegression。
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
  private static final Object SCHEMA_LOCK = new Object();
  private static final WeakHashMap<Database, Boolean> ENSURED_DBS = new WeakHashMap<>();

  private static final String DDL_BOARD =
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

  private static final String DDL_LEDGER =
      "CREATE TABLE IF NOT EXISTS p12_bingo_reward_ledger ("
          + "character_id INTEGER NOT NULL,"
          + "event_id TEXT NOT NULL,"
          + "board_number INTEGER NOT NULL,"
          + "reward_key TEXT NOT NULL,"
          + "reward_item_id TEXT NOT NULL,"
          + "quantity INTEGER NOT NULL,"
          + "created_at INTEGER NOT NULL,"
          + "PRIMARY KEY (character_id, event_id, board_number, reward_key))";

  private P12BingoBoardStore() {}

  static void ensureSchema(Database database) {
    if (database == null) {
      throw new IllegalArgumentException("database must not be null");
    }
    synchronized (SCHEMA_LOCK) {
      if (Boolean.TRUE.equals(ENSURED_DBS.get(database))) {
        return;
      }
      try (Connection connection = database.open();
          WriteTxn txn = new WriteTxn(connection);
          Statement statement = connection.createStatement()) {
        statement.execute(DDL_BOARD);
        statement.execute(DDL_LEDGER);
        txn.commit();
        ENSURED_DBS.put(database, Boolean.TRUE);
      } catch (SQLException failure) {
        throw new IllegalStateException("Failed to initialize p12_bingo_board schema", failure);
      }
    }
  }

  static BoardState loadBoardReadOnly(Database database, int characterId, String eventId) {
    try (Connection connection = database.open()) {
      BoardState existing = loadExistingBoardInTx(connection, characterId, eventId);
      return existing != null ? existing : new BoardState(characterId, eventId, 1, 0, 0, 0, 0);
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to read p12_bingo_board", failure);
    }
  }

  static BoardState loadBoardInTx(Connection connection, int characterId, String eventId)
      throws SQLException {
    BoardState existing = loadExistingBoardInTx(connection, characterId, eventId);
    return existing != null ? existing : new BoardState(characterId, eventId, 1, 0, 0, 0, 0);
  }

  static BoardState loadExistingBoardInTx(Connection connection, int characterId, String eventId)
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
            characterId,
            eventId,
            rows.getInt(1),
            rows.getInt(2),
            rows.getInt(3),
            rows.getInt(4),
            rows.getInt(5));
      }
    }
  }

  static void upsertBoardInTx(Connection connection, BoardState board, long nowMillis)
      throws SQLException {
    String sql =
        "INSERT INTO p12_bingo_board "
            + "(character_id, event_id, board_number, opened_mask, claimed_line_mask, "
            + "stack_reward_mask, reset_count, updated_at) "
            + "VALUES (?, ?, ?, ?, ?, ?, ?, ?) "
            + "ON CONFLICT(character_id, event_id) DO UPDATE SET "
            + "board_number = excluded.board_number, "
            + "opened_mask = excluded.opened_mask, "
            + "claimed_line_mask = excluded.claimed_line_mask, "
            + "stack_reward_mask = excluded.stack_reward_mask, "
            + "reset_count = excluded.reset_count, "
            + "updated_at = excluded.updated_at";
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setInt(1, board.characterId());
      statement.setString(2, board.eventId());
      statement.setInt(3, board.boardNumber());
      statement.setInt(4, board.openedMask());
      statement.setInt(5, board.claimedLineMask());
      statement.setInt(6, board.stackRewardMask());
      statement.setInt(7, board.resetCount());
      statement.setLong(8, nowMillis);
      statement.executeUpdate();
    }
  }

  static void recordRewardLedgerInTx(
      Connection connection,
      int characterId,
      String eventId,
      int boardNumber,
      String rewardKey,
      String rewardItemId,
      int quantity,
      long nowMillis)
      throws SQLException {
    String sql =
        "INSERT INTO p12_bingo_reward_ledger "
            + "(character_id, event_id, board_number, reward_key, reward_item_id, quantity, created_at) "
            + "VALUES (?, ?, ?, ?, ?, ?, ?)";
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setInt(1, characterId);
      statement.setString(2, eventId);
      statement.setInt(3, boardNumber);
      statement.setString(4, rewardKey);
      statement.setString(5, rewardItemId);
      statement.setInt(6, quantity);
      statement.setLong(7, nowMillis);
      statement.executeUpdate();
    }
  }

  static boolean hasStockInventory(Connection connection) throws SQLException {
    return TradeModels.tableExists(connection, "game_character")
        && TradeModels.tableExists(connection, "character_inventory");
  }

  static void consumeBingoTicketInTx(
      Connection connection, int characterId, int tabIndex, int slotIndex) throws SQLException {
    if (tabIndex < 0 || slotIndex < 0) {
      throw new BusinessRejectionException("Invalid bingo ticket inventory slot");
    }
    if (!characterExistsInTx(connection, characterId)) {
      throw new BusinessRejectionException("Character not found for bingo draw");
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
          throw new BusinessRejectionException("Missing bingo ticket at slot " + slotIndex);
        }
        rowId = rows.getLong(1);
        stackCount = rows.getInt(2);
        if (stackCount < 1 || rows.next()) {
          throw new BusinessRejectionException("Invalid bingo ticket stack at slot " + slotIndex);
        }
      }
    }
    deductSingleTicketInTx(connection, characterId, rowId, stackCount);
  }

  static void grantRewardItemInTx(
      Connection connection, int characterId, String itemId, long fallbackRowId)
      throws SQLException {
    if (hasItemDefinitionInTx(connection, itemId)) {
      try {
        RewardInventory.give(connection, characterId, itemId, 1);
        return;
      } catch (RewardInventory.Full full) {
        throw new BusinessRejectionException("Inventory full for bingo reward");
      } catch (SQLException sqlFailure) {
        throw sqlFailure;
      } catch (Exception failure) {
        throw new SQLException("RewardInventory grant failed for " + itemId, failure);
      }
    }
    StockInventoryTransactions.grantInventoryItemInTx(
        connection, characterId, itemId, fallbackRowId, "RARE", 1);
  }

  private static void deductSingleTicketInTx(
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
        throw new BusinessRejectionException("Concurrent bingo ticket consumption rejected");
      }
    }
  }

  private static boolean characterExistsInTx(Connection connection, int characterId)
      throws SQLException {
    String sql = "SELECT 1 FROM game_character WHERE id = ? LIMIT 1";
    try (PreparedStatement query = connection.prepareStatement(sql)) {
      query.setInt(1, characterId);
      try (ResultSet rows = query.executeQuery()) {
        return rows.next();
      }
    }
  }

  private static boolean hasItemDefinitionInTx(Connection connection, String itemId)
      throws SQLException {
    if (!TradeModels.tableExists(connection, "ItemInfo")
        || !TradeModels.tableExists(connection, "inventory_tab_map")) {
      return false;
    }
    String sql =
        "SELECT 1 FROM ItemInfo i JOIN inventory_tab_map m ON m.code = i.InventoryTab "
            + "AND m.code <> 'PENDING' WHERE i.Id = ? LIMIT 1";
    try (PreparedStatement query = connection.prepareStatement(sql)) {
      query.setString(1, itemId);
      try (ResultSet rows = query.executeQuery()) {
        return rows.next();
      }
    }
  }
}
