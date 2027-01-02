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
import java.util.List;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.data.dao.RewardInventory;
import org.jfzr.economy.TradeModels;
import org.jfzr.feature.P12BingoEventService.BoardState;
import org.jfzr.feature.P12BingoEventService.RewardGrant;
import org.jfzr.feature.P12StockSaveBridge.InventorySlotSync;

final class P12BingoBoardStore {
  static final String EVENT_CONFIG_KEY_PREFIX = "bingo:";
  private static final String TABLE_REWARD_CFG = "p12_event_reward_config";
  static final String NORMAL_TICKET_ITEM_ID = "P12_Bingo_Ticket";
  static final String SELECT_TICKET_ITEM_ID = "P12_Bingo_Select_Ticket";
  private static final Set<String> ALLOWED_TICKET_ITEM_IDS =
      Set.of(NORMAL_TICKET_ITEM_ID, SELECT_TICKET_ITEM_ID);

  private static volatile LongSupplier wallClock = System::currentTimeMillis;
  private static final AtomicLong HIGH_WATER_MILLIS = new AtomicLong(0L);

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

  static String eventConfigKey(String eventId) {
    return EVENT_CONFIG_KEY_PREFIX + eventId;
  }

  static void registerEventWindow(
      P12WaveStateDao stateDao,
      String eventId,
      boolean enabled,
      long startAtMillis,
      long endAtMillis) {
    if (eventId == null || eventId.isBlank() || !eventId.equals(eventId.strip())) {
      throw new IllegalArgumentException("Invalid bingo eventId");
    }
    if (startAtMillis > 0L && endAtMillis > 0L && endAtMillis < startAtMillis) {
      throw new IllegalArgumentException("Invalid bingo event window");
    }
    P12EventConfigStore.configureWindow(
        stateDao, eventConfigKey(eventId), enabled, startAtMillis, endAtMillis);
  }

  static RewardGrant defaultStackReward(int threshold) {
    if (threshold < 1 || threshold > P12BingoEventService.LINE_COUNT) {
      throw new IllegalArgumentException("Invalid bingo stack reward threshold: " + threshold);
    }
    return new RewardGrant(P12EventRewardSupport.DEFAULT_REWARD_ITEM, threshold);
  }

  static void configureStackReward(
      P12WaveStateDao stateDao, String eventId, int threshold, String itemId, int quantity) {
    if (eventId == null || eventId.isBlank() || !eventId.equals(eventId.strip())) {
      throw new IllegalArgumentException("Invalid bingo eventId");
    }
    if (threshold < 1 || threshold > P12BingoEventService.LINE_COUNT) {
      throw new IllegalArgumentException("Invalid bingo stack reward threshold: " + threshold);
    }
    if (itemId == null || itemId.isBlank() || !itemId.equals(itemId.strip()) || quantity <= 0) {
      throw new IllegalArgumentException("Invalid bingo stack reward config");
    }
    P12OnTimeAndPeriodEventService.configureReward(
        stateDao, eventConfigKey(eventId), threshold, itemId, quantity, 0L, 0);
  }

  static RewardGrant resolveStackRewardInTx(Connection connection, String eventId, int threshold)
      throws SQLException {
    RewardGrant configured = loadConfiguredRewardInTx(connection, eventConfigKey(eventId), threshold);
    return configured != null ? configured : defaultStackReward(threshold);
  }

  static RewardGrant resolveLineRewardInTx(Connection connection, String eventId, int line) {
    if (line < 0 || line >= P12BingoEventService.LINE_COUNT) {
      throw new IllegalArgumentException("Invalid bingo line index: " + line);
    }
    return new RewardGrant(P12EventRewardSupport.DEFAULT_REWARD_ITEM, 1);
  }

  private static RewardGrant loadConfiguredRewardInTx(
      Connection connection, String eventKey, int rewardTier) throws SQLException {
    if (!TradeModels.tableExists(connection, TABLE_REWARD_CFG)) {
      return null;
    }
    String sql =
        "SELECT item_id, item_count FROM p12_event_reward_config "
            + "WHERE event_key = ? AND reward_tier = ?";
    try (PreparedStatement query = connection.prepareStatement(sql)) {
      query.setString(1, eventKey);
      query.setInt(2, rewardTier);
      try (ResultSet rows = query.executeQuery()) {
        if (!rows.next()) {
          return null;
        }
        String itemId = rows.getString(1);
        int count = rows.getInt(2);
        if (itemId == null || itemId.isBlank() || count <= 0) {
          throw new BusinessRejectionException(
              "Invalid configured bingo reward for " + eventKey + ":" + rewardTier);
        }
        return new RewardGrant(itemId.trim(), count);
      }
    }
  }

  static void setClockForTesting(LongSupplier clock) {
    wallClock = clock != null ? clock : System::currentTimeMillis;
    HIGH_WATER_MILLIS.set(0L);
  }

  static long currentEffectiveMillis() {
    long now = wallClock.getAsLong();
    return HIGH_WATER_MILLIS.accumulateAndGet(now, Math::max);
  }

  static void requireActiveEvent(P12WaveStateDao stateDao, String eventId, long nowMillis) {
    if (!P12EventConfigStore.isEventActive(stateDao, eventConfigKey(eventId), nowMillis)) {
      throw new BusinessRejectionException("Inactive or unregistered bingo event: " + eventId);
    }
  }

  static void requireActiveEventInTx(Connection connection, String eventId, long nowMillis)
      throws SQLException {
    if (!P12EventConfigStore.isEventActiveInTx(connection, eventConfigKey(eventId), nowMillis)) {
      throw new BusinessRejectionException("Inactive or unregistered bingo event: " + eventId);
    }
  }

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

  static boolean isAllowedTicketItem(String itemId) {
    return itemId != null && ALLOWED_TICKET_ITEM_IDS.contains(itemId);
  }

  static boolean isSelectTicketItem(String itemId) {
    return SELECT_TICKET_ITEM_ID.equals(itemId);
  }

  static InventorySlotSync consumeBingoTicketInTx(
      Connection connection,
      int characterId,
      int tabIndex,
      int slotIndex,
      boolean requireSelectTicket)
      throws SQLException {
    if (tabIndex < 0 || slotIndex < 0) {
      throw new BusinessRejectionException("Invalid bingo ticket inventory slot");
    }
    if (!characterExistsInTx(connection, characterId)) {
      throw new BusinessRejectionException("Character not found for bingo draw");
    }
    boolean hasTab = StockLedgerRows.hasColumn(connection, "character_inventory", "tab");
    boolean hasExpireTime =
        StockLedgerRows.hasColumn(connection, "character_inventory", "expire_time");
    String expiryClause =
        hasExpireTime
            ? " AND (coalesce(expire_time,'')='' OR julianday(expire_time)>julianday('now'))"
            : "";
    String selectSql =
        hasTab
            ? "SELECT id, item_id, stack_count FROM character_inventory "
                + "WHERE character_id = ? AND tab = ? AND slot_index = ? AND equipped = 0"
                + expiryClause
                + " LIMIT 2"
            : "SELECT id, item_id, stack_count FROM character_inventory "
                + "WHERE character_id = ? AND slot_index = ? AND equipped = 0"
                + expiryClause
                + " LIMIT 2";
    long rowId;
    String itemId;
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
        itemId = rows.getString(2);
        stackCount = rows.getInt(3);
        if (!isAllowedTicketItem(itemId)) {
          throw new BusinessRejectionException("Item is not a valid bingo ticket: " + itemId);
        }
        if (requireSelectTicket && !isSelectTicketItem(itemId)) {
          throw new BusinessRejectionException("Client-selected bingo cell requires select ticket");
        }
        if (stackCount < 1 || rows.next()) {
          throw new BusinessRejectionException("Invalid bingo ticket stack at slot " + slotIndex);
        }
      }
    }
    deductSingleTicketInTx(connection, characterId, rowId, itemId, stackCount);
    return new InventorySlotSync(hasTab ? tabIndex : 0, slotIndex, 0);
  }

  static List<InventorySlotSync> grantRewardItemInTx(
      Connection connection, int characterId, String itemId, int quantity, long fallbackRowId)
      throws SQLException {
    if (hasItemDefinitionInTx(connection, itemId)) {
      try {
        return P12EventRewardBridge.toAcquiredSlots(
            RewardInventory.give(connection, characterId, itemId, quantity));
      } catch (RewardInventory.Full full) {
        throw new BusinessRejectionException("Inventory full for bingo reward");
      } catch (SQLException sqlFailure) {
        throw sqlFailure;
      } catch (Exception failure) {
        throw new SQLException("RewardInventory grant failed for " + itemId, failure);
      }
    }
    StockInventoryTransactions.GrantedItem granted =
        StockInventoryTransactions.grantInventoryItemWithSlotInTx(
            connection, characterId, itemId, fallbackRowId, "RARE", quantity);
    return List.of(new InventorySlotSync(granted.tab(), granted.slot(), quantity));
  }

  private static void deductSingleTicketInTx(
      Connection connection, int characterId, long rowId, String itemId, int stackCount)
      throws SQLException {
    String sql =
        stackCount > 1
            ? "UPDATE character_inventory SET stack_count = stack_count - 1 "
                + "WHERE id = ? AND character_id = ? AND item_id = ? AND equipped = 0 AND stack_count >= 1"
            : "DELETE FROM character_inventory "
                + "WHERE id = ? AND character_id = ? AND item_id = ? AND equipped = 0 AND stack_count = 1";
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setLong(1, rowId);
      statement.setInt(2, characterId);
      statement.setString(3, itemId);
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
