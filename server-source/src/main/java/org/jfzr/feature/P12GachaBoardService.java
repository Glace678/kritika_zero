/* 【模块职责】管理活动扭蛋翻牌板（0xE93B/0x8001/0x5F92）的独立状态机、不重复抽格、重置上限与发奖。
 * 【上游入口与下游输出】P12EventSessionService 委派查询、翻牌与重置；持久化至 p12_gacha_board 与发奖台账。
 * 【线程模型与不变量】建表在 runAtomic 事务外独立提交；查询只读不写库；翻牌与重置在单事务内原子提交或回滚。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改动后运行 python3 server-source/build.py、P12GachaBoardRegression 与 P12AllWavesRegression。
 */

package org.jfzr.feature;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.WeakHashMap;
import java.util.concurrent.ThreadLocalRandom;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.data.dao.RewardInventory;
import org.jfzr.economy.TradeModels;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.P12BinaryWireCodec.ContainerPayload;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;

/**
 * Authoritative SQLite state machine for Kritika EventSystem Gacha Board routes:
 * {@code 0xE93B} (GetGachaBoard), {@code 0x8001} (PickGachaBoard), and {@code 0x5F92}
 * (ResetGachaBoard).
 */
public final class P12GachaBoardService {
  public static final int OP_GET_GACHA_BOARD = 0xE93B;
  public static final int OP_PICK_GACHA_BOARD = 0x8001;
  public static final int OP_RESET_GACHA_BOARD = 0x5F92;

  public static final int RESULT_OK = 0;
  public static final int RESULT_INVALID_REQUEST = 1;
  public static final int RESULT_BOARD_FULL = 2;
  public static final int RESULT_CELL_ALREADY_OPENED = 3;
  public static final int RESULT_RESET_NOT_ELIGIBLE = 4;
  public static final int RESULT_RESET_LIMIT_REACHED = 5;
  public static final int RESULT_INSUFFICIENT_TICKET = 6;
  public static final int RESULT_INVENTORY_FULL = 7;
  public static final int RESULT_INVALID_CELL_INDEX = 8;

  public static final int DEFAULT_BOARD_SIZE = 16;
  public static final int DEFAULT_MAX_RESET_COUNT = 3;
  public static final String DEFAULT_EVENT_ID = "GACHA_BOARD_DEFAULT";
  public static final String DEFAULT_TICKET_ITEM_ID = "Event_GachaBoard_Ticket";

  public static final int CELL_TYPE_TAG = OpcodeHash.hash16("Apple::GachaBoardCell");
  public static final int REWARD_INFO_TYPE_TAG = OpcodeHash.hash16("Apple::GachaBoardRewardInfo");

  private static final int MAX_EVENT_ID_LENGTH = 128;
  private static final WeakHashMap<Database, SchemaGuard> SCHEMA_GUARDS = new WeakHashMap<>();

  private static final String DDL_BOARD_TABLE =
      """
      CREATE TABLE IF NOT EXISTS p12_gacha_board (
        character_id INTEGER NOT NULL,
        event_id TEXT NOT NULL,
        board_size INTEGER NOT NULL DEFAULT 16 CHECK(board_size BETWEEN 1 AND 31),
        opened_mask INTEGER NOT NULL DEFAULT 0 CHECK(opened_mask >= 0),
        grand_prize_mask INTEGER NOT NULL DEFAULT 1 CHECK(grand_prize_mask >= 0),
        reset_count INTEGER NOT NULL DEFAULT 0 CHECK(reset_count >= 0),
        max_reset_count INTEGER NOT NULL DEFAULT 3 CHECK(max_reset_count >= 0),
        cell_rewards_json TEXT NOT NULL,
        updated_at INTEGER NOT NULL,
        PRIMARY KEY (character_id, event_id)
      )
      """;

  private static final String DDL_REWARD_LEDGER_TABLE =
      """
      CREATE TABLE IF NOT EXISTS p12_gacha_board_reward_ledger (
        id INTEGER PRIMARY KEY AUTOINCREMENT,
        character_id INTEGER NOT NULL,
        event_id TEXT NOT NULL,
        reset_round INTEGER NOT NULL,
        cell_index INTEGER NOT NULL,
        reward_level INTEGER NOT NULL,
        item_id TEXT NOT NULL,
        item_stack_count INTEGER NOT NULL CHECK(item_stack_count > 0),
        delivery_mode TEXT NOT NULL,
        created_at INTEGER NOT NULL,
        UNIQUE (character_id, event_id, reset_round, cell_index)
      )
      """;

  private static final List<RewardTier> DEFAULT_REWARD_TIERS =
      List.of(
          new RewardTier(1, "Event_GachaBoard_Reward_Lv1", 1, 1),
          new RewardTier(2, "Event_GachaBoard_Reward_Lv2", 2, 2),
          new RewardTier(3, "Event_GachaBoard_Reward_Lv3", 3, 5),
          new RewardTier(4, "Event_GachaBoard_Reward_Lv4", 5, 8));

  private P12GachaBoardService() {}

  private static final class SchemaGuard {
    volatile boolean committed;
  }

  public record RewardTier(int rewardLevel, String itemId, int itemStackCount, int count) {}

  public record CellReward(int index, int rewardLevel, String itemId, int itemStackCount) {}

  public record CellState(
      int index, int rewardLevel, boolean isOpened, String itemId, int itemStackCount) {}

  public record RewardInfoState(
      int rewardLevel, String itemId, int itemStackCount, int remainingCount, int totalCount) {}

  public record BoardSnapshot(
      int characterId,
      String eventId,
      int boardSize,
      int openedMask,
      int grandPrizeMask,
      int resetCount,
      int maxResetCount,
      List<CellState> cells,
      List<RewardInfoState> rewardInfos) {}

  private record BoardRow(
      int boardSize,
      int openedMask,
      int grandPrizeMask,
      int resetCount,
      int maxResetCount,
      List<CellReward> rewards) {}

  private record PickRequest(String eventId, int requestedIndex, boolean explicitIndex) {}

  private static final class RejectionHolder {
    int resultCode = RESULT_INVALID_REQUEST;
    int resetCount;

    BusinessRejectionException reject(int code, int count, String message) {
      this.resultCode = code;
      this.resetCount = count;
      return new BusinessRejectionException(message);
    }
  }

  /**
   * Idempotently initializes {@code p12_gacha_board} and {@code p12_gacha_board_reward_ledger} in
   * an independent committed transaction outside any rollbackable business {@code runAtomic}.
   */
  public static void ensureSchema(P12WaveStateDao stateDao) {
    if (stateDao == null || stateDao.database() == null) {
      throw new IllegalArgumentException("P12WaveStateDao with Database is required");
    }
    SchemaGuard guard = guardFor(stateDao.database());
    if (guard.committed) {
      return;
    }
    synchronized (guard) {
      if (guard.committed) {
        return;
      }
      stateDao.runAtomic(
          true,
          connection -> {
            ensureSchema(connection);
            return null;
          });
      guard.committed = true;
    }
  }

  public static void ensureSchema(Database database) throws SQLException {
    if (database == null) {
      throw new IllegalArgumentException("Database is required");
    }
    SchemaGuard guard = guardFor(database);
    if (guard.committed) {
      return;
    }
    synchronized (guard) {
      if (guard.committed) {
        return;
      }
      try (Connection connection = database.open();
          WriteTxn tx = new WriteTxn(connection)) {
        ensureSchema(connection);
        tx.commit();
      }
      guard.committed = true;
    }
  }

  public static void ensureSchema(Connection connection) throws SQLException {
    try (Statement statement = connection.createStatement()) {
      statement.execute(DDL_BOARD_TABLE);
      statement.execute(DDL_REWARD_LEDGER_TABLE);
    }
  }

  private static SchemaGuard guardFor(Database database) {
    synchronized (SCHEMA_GUARDS) {
      return SCHEMA_GUARDS.computeIfAbsent(database, ignored -> new SchemaGuard());
    }
  }

  /**
   * Handles {@code 0xE93B} (GetGachaBoard). Strictly read-only: never inserts or modifies any
   * database rows.
   */
  public static void handleGetBoard(
      P12WaveStateDao stateDao,
      int characterId,
      Session clientSession,
      Packet packet,
      Map<String, Object> overrides) {
    byte[] body = packet == null ? null : packet.body();
    boolean emptyBody = body == null || body.length == 0;
    String eventId;
    if (emptyBody) {
      eventId = DEFAULT_EVENT_ID;
    } else {
      eventId = parseEventIdOnly(body);
      if (eventId == null) {
        overrides.put("Result", RESULT_INVALID_REQUEST);
        return;
      }
    }
    BoardSnapshot snapshot = queryBoard(stateDao, characterId, eventId);
    overrides.put("Result", RESULT_OK);
    overrides.put("GachaBoardResetCount", snapshot.resetCount());
    boolean liveChannel = clientSession != null && clientSession.channel() != null;
    if (!emptyBody || liveChannel) {
      overrides.put("Cells", encodeCellsContainer(snapshot.cells()));
      overrides.put("RewardInfos", encodeRewardInfosContainer(snapshot.rewardInfos()));
    }
  }

  /**
   * Read-only board query. If {@code p12_gacha_board} does not exist or has no row for
   * {@code (characterId, eventId)}, computes the deterministic initial 16-cell layout in memory
   * without writing to SQLite.
   */
  public static BoardSnapshot queryBoard(
      P12WaveStateDao stateDao, int characterId, String eventId) {
    String normalizedEventId =
        (eventId == null || eventId.isBlank()) ? DEFAULT_EVENT_ID : eventId.strip();
    BoardRow row = loadBoardReadOnly(stateDao, characterId, normalizedEventId);
    if (row == null) {
      List<CellReward> initialRewards =
          generateBoardRewards(characterId, normalizedEventId, 0, DEFAULT_BOARD_SIZE);
      int grandMask = computeGrandPrizeMask(initialRewards);
      row =
          new BoardRow(
              DEFAULT_BOARD_SIZE, 0, grandMask, 0, DEFAULT_MAX_RESET_COUNT, initialRewards);
    }
    return toSnapshot(characterId, normalizedEventId, row);
  }

  /**
   * Handles {@code 0x8001} (PickGachaBoard). Atomically validates board state, selects an unopened
   * cell, consumes ticket item when inventory exists, grants the real reward, and sets the cell bit
   * in {@code opened_mask}.
   */
  public static void handlePickCell(
      P12WaveStateDao stateDao,
      int characterId,
      Session clientSession,
      Packet packet,
      Map<String, Object> overrides) {
    PickRequest request = parsePickRequest(packet == null ? null : packet.body());
    if (request == null) {
      rejectPick(overrides, RESULT_INVALID_REQUEST);
      return;
    }
    ensureSchema(stateDao);
    long nowMillis = System.currentTimeMillis();
    RejectionHolder rejection = new RejectionHolder();
    try {
      CellState picked =
          stateDao.runAtomic(
              true,
              connection -> executePickInTx(connection, characterId, request, nowMillis, rejection));
      overrides.put("Result", RESULT_OK);
      overrides.put("Index", picked.index());
      overrides.put("RewardLevel", picked.rewardLevel());
      overrides.put("IsOpened", true);
      overrides.put("ItemId", picked.itemId());
      overrides.put("ItemStackCount", picked.itemStackCount());
    } catch (BusinessRejectionException rejected) {
      rejectPick(overrides, rejection.resultCode);
    }
  }

  /**
   * Handles {@code 0x5F92} (ResetGachaBoard). Atomically verifies reset eligibility (full board
   * clear or grand prize opened) and {@code reset_count < max_reset_count}, clears
   * {@code opened_mask}, increments {@code reset_count}, and generates a fresh board layout.
   */
  public static void handleResetBoard(
      P12WaveStateDao stateDao,
      int characterId,
      Session clientSession,
      Packet packet,
      Map<String, Object> overrides) {
    byte[] body = packet == null ? null : packet.body();
    String eventId = (body == null || body.length == 0) ? DEFAULT_EVENT_ID : parseEventIdOnly(body);
    if (eventId == null) {
      overrides.put("Result", RESULT_INVALID_REQUEST);
      overrides.put("GachaBoardResetCount", 0);
      return;
    }
    ensureSchema(stateDao);
    long nowMillis = System.currentTimeMillis();
    RejectionHolder rejection = new RejectionHolder();
    try {
      BoardSnapshot resetSnapshot =
          stateDao.runAtomic(
              true,
              connection -> executeResetInTx(connection, characterId, eventId, nowMillis, rejection));
      overrides.put("Result", RESULT_OK);
      overrides.put("Cells", encodeCellsContainer(resetSnapshot.cells()));
      overrides.put("RewardInfos", encodeRewardInfosContainer(resetSnapshot.rewardInfos()));
      overrides.put("GachaBoardResetCount", resetSnapshot.resetCount());
    } catch (BusinessRejectionException rejected) {
      overrides.put("Result", rejection.resultCode);
      overrides.put("GachaBoardResetCount", rejection.resetCount);
    }
  }

  private static CellState executePickInTx(
      Connection connection,
      int characterId,
      PickRequest request,
      long nowMillis,
      RejectionHolder rejection)
      throws SQLException {
    BoardRow board = loadBoardForUpdate(connection, characterId, request.eventId());
    if (board == null) {
      board = createInitialBoardInTx(connection, characterId, request.eventId(), nowMillis);
    }
    int fullMask = fullMaskFor(board.boardSize());
    if ((board.openedMask() & fullMask) == fullMask) {
      throw rejection.reject(
          RESULT_BOARD_FULL, board.resetCount(), "Gacha board is already completely opened");
    }
    int chosenIndex = selectUnopenedIndex(board, request, rejection);
    CellReward reward = board.rewards().get(chosenIndex);
    int nextOpenedMask = board.openedMask() | (1 << chosenIndex);

    String deliveryMode =
        consumeTicketAndGrantRewardInTx(connection, characterId, reward, rejection);
    updateOpenedMaskInTx(
        connection,
        characterId,
        request.eventId(),
        board.openedMask(),
        nextOpenedMask,
        nowMillis,
        rejection);
    recordRewardLedgerInTx(
        connection,
        characterId,
        request.eventId(),
        board.resetCount(),
        reward,
        deliveryMode,
        nowMillis);
    return new CellState(
        reward.index(), reward.rewardLevel(), true, reward.itemId(), reward.itemStackCount());
  }

  private static BoardSnapshot executeResetInTx(
      Connection connection,
      int characterId,
      String eventId,
      long nowMillis,
      RejectionHolder rejection)
      throws SQLException {
    BoardRow board = loadBoardForUpdate(connection, characterId, eventId);
    if (board == null) {
      throw rejection.reject(
          RESULT_RESET_NOT_ELIGIBLE, 0, "Gacha board has no opened cells yet");
    }
    if (board.resetCount() >= board.maxResetCount()) {
      throw rejection.reject(
          RESULT_RESET_LIMIT_REACHED,
          board.resetCount(),
          "Gacha board reset limit reached: " + board.resetCount() + "/" + board.maxResetCount());
    }
    int fullMask = fullMaskFor(board.boardSize());
    boolean fullClear = (board.openedMask() & fullMask) == fullMask;
    boolean grandPrizeOpened =
        board.grandPrizeMask() != 0
            && (board.openedMask() & board.grandPrizeMask()) == board.grandPrizeMask();
    if (!fullClear && !grandPrizeOpened) {
      throw rejection.reject(
          RESULT_RESET_NOT_ELIGIBLE,
          board.resetCount(),
          "Gacha board reset requires grand prize or full board clear");
    }
    int nextResetCount = board.resetCount() + 1;
    List<CellReward> freshRewards =
        generateBoardRewards(characterId, eventId, nextResetCount, board.boardSize());
    int nextGrandPrizeMask = computeGrandPrizeMask(freshRewards);
    String rewardsJson = serializeRewardsJson(freshRewards);

    String updateSql =
        "UPDATE p12_gacha_board "
            + "SET opened_mask = 0, grand_prize_mask = ?, reset_count = ?, "
            + "cell_rewards_json = ?, updated_at = ? "
            + "WHERE character_id = ? AND event_id = ? AND reset_count = ?";
    try (PreparedStatement statement = connection.prepareStatement(updateSql)) {
      statement.setInt(1, nextGrandPrizeMask);
      statement.setInt(2, nextResetCount);
      statement.setString(3, rewardsJson);
      statement.setLong(4, nowMillis);
      statement.setInt(5, characterId);
      statement.setString(6, eventId);
      statement.setInt(7, board.resetCount());
      if (statement.executeUpdate() != 1) {
        throw rejection.reject(
            RESULT_INVALID_REQUEST, board.resetCount(), "Concurrent gacha board reset detected");
      }
    }
    BoardRow updated =
        new BoardRow(
            board.boardSize(),
            0,
            nextGrandPrizeMask,
            nextResetCount,
            board.maxResetCount(),
            freshRewards);
    return toSnapshot(characterId, eventId, updated);
  }

  private static int selectUnopenedIndex(
      BoardRow board, PickRequest request, RejectionHolder rejection) {
    if (request.explicitIndex()) {
      int requested = request.requestedIndex();
      if (requested < 0 || requested >= board.boardSize()) {
        throw rejection.reject(
            RESULT_INVALID_CELL_INDEX, board.resetCount(), "Invalid cell index: " + requested);
      }
      if ((board.openedMask() & (1 << requested)) != 0) {
        throw rejection.reject(
            RESULT_CELL_ALREADY_OPENED,
            board.resetCount(),
            "Cell already opened: " + requested);
      }
      return requested;
    }
    List<Integer> unopened = new ArrayList<>(board.boardSize());
    for (int index = 0; index < board.boardSize(); index++) {
      if ((board.openedMask() & (1 << index)) == 0) {
        unopened.add(index);
      }
    }
    if (unopened.isEmpty()) {
      throw rejection.reject(
          RESULT_BOARD_FULL, board.resetCount(), "No unopened cells remaining");
    }
    return unopened.get(ThreadLocalRandom.current().nextInt(unopened.size()));
  }

  private static String consumeTicketAndGrantRewardInTx(
      Connection connection, int characterId, CellReward reward, RejectionHolder rejection)
      throws SQLException {
    if (hasFullRewardInventorySchema(connection)) {
      consumeTicketInTx(connection, characterId, rejection);
      try {
        RewardInventory.give(connection, characterId, reward.itemId(), reward.itemStackCount());
      } catch (RewardInventory.Full full) {
        throw rejection.reject(
            RESULT_INVENTORY_FULL, 0, "Inventory full for gacha reward: " + reward.itemId());
      } catch (SQLException sqlFailure) {
        throw sqlFailure;
      } catch (Exception failure) {
        throw new IllegalStateException(
            "Failed to grant gacha board reward via RewardInventory: " + reward.itemId(), failure);
      }
      return "REWARD_INVENTORY";
    }
    if (hasStockInventorySchema(connection)) {
      consumeTicketInTx(connection, characterId, rejection);
      try {
        StockInventoryTransactions.grantInventoryItemInTx(
            connection,
            characterId,
            reward.itemId(),
            reward.rewardLevel(),
            gradeForLevel(reward.rewardLevel()),
            reward.itemStackCount());
      } catch (BusinessRejectionException rejected) {
        throw rejection.reject(RESULT_INVENTORY_FULL, 0, rejected.getMessage());
      }
      return "STOCK_INVENTORY";
    }
    return "LEDGER";
  }

  private static void consumeTicketInTx(
      Connection connection, int characterId, RejectionHolder rejection) throws SQLException {
    try {
      long available = RewardInventory.count(connection, characterId, DEFAULT_TICKET_ITEM_ID);
      if (available < 1L) {
        throw rejection.reject(
            RESULT_INSUFFICIENT_TICKET, 0, "Missing gacha board ticket: " + DEFAULT_TICKET_ITEM_ID);
      }
      RewardInventory.remove(connection, characterId, DEFAULT_TICKET_ITEM_ID, 1);
    } catch (BusinessRejectionException rejected) {
      throw rejected;
    } catch (SQLException sqlFailure) {
      throw sqlFailure;
    } catch (Exception failure) {
      throw rejection.reject(
          RESULT_INSUFFICIENT_TICKET, 0, "Ticket consumption failed: " + failure.getMessage());
    }
  }

  private static boolean hasFullRewardInventorySchema(Connection connection) throws SQLException {
    return hasStockInventorySchema(connection)
        && TradeModels.tableExists(connection, "ItemInfo")
        && TradeModels.tableExists(connection, "inventory_tab_map");
  }

  private static boolean hasStockInventorySchema(Connection connection) throws SQLException {
    return TradeModels.tableExists(connection, "character_inventory")
        && StockLedgerRows.hasColumn(connection, "character_inventory", "slot_index")
        && StockLedgerRows.hasColumn(connection, "character_inventory", "equipped")
        && StockLedgerRows.hasColumn(connection, "character_inventory", "slot_key")
        && StockLedgerRows.hasColumn(connection, "character_inventory", "item_serial")
        && StockLedgerRows.hasColumn(connection, "character_inventory", "item_row_id")
        && StockLedgerRows.hasColumn(connection, "character_inventory", "grade")
        && StockLedgerRows.hasColumn(connection, "character_inventory", "durability")
        && StockLedgerRows.hasColumn(connection, "character_inventory", "stack_count");
  }

  private static String gradeForLevel(int rewardLevel) {
    return switch (rewardLevel) {
      case 1 -> "LEGEND";
      case 2 -> "EPIC";
      case 3 -> "RARE";
      default -> "COMMON";
    };
  }

  private static BoardRow createInitialBoardInTx(
      Connection connection, int characterId, String eventId, long nowMillis) throws SQLException {
    List<CellReward> rewards =
        generateBoardRewards(characterId, eventId, 0, DEFAULT_BOARD_SIZE);
    int grandMask = computeGrandPrizeMask(rewards);
    String rewardsJson = serializeRewardsJson(rewards);
    String insertSql =
        "INSERT INTO p12_gacha_board "
            + "(character_id, event_id, board_size, opened_mask, grand_prize_mask, "
            + "reset_count, max_reset_count, cell_rewards_json, updated_at) "
            + "VALUES (?, ?, ?, 0, ?, 0, ?, ?, ?)";
    try (PreparedStatement statement = connection.prepareStatement(insertSql)) {
      statement.setInt(1, characterId);
      statement.setString(2, eventId);
      statement.setInt(3, DEFAULT_BOARD_SIZE);
      statement.setInt(4, grandMask);
      statement.setInt(5, DEFAULT_MAX_RESET_COUNT);
      statement.setString(6, rewardsJson);
      statement.setLong(7, nowMillis);
      statement.executeUpdate();
    }
    return new BoardRow(
        DEFAULT_BOARD_SIZE, 0, grandMask, 0, DEFAULT_MAX_RESET_COUNT, rewards);
  }

  private static void updateOpenedMaskInTx(
      Connection connection,
      int characterId,
      String eventId,
      int expectedMask,
      int nextOpenedMask,
      long nowMillis,
      RejectionHolder rejection)
      throws SQLException {
    String sql =
        "UPDATE p12_gacha_board SET opened_mask = ?, updated_at = ? "
            + "WHERE character_id = ? AND event_id = ? AND opened_mask = ?";
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setInt(1, nextOpenedMask);
      statement.setLong(2, nowMillis);
      statement.setInt(3, characterId);
      statement.setString(4, eventId);
      statement.setInt(5, expectedMask);
      if (statement.executeUpdate() != 1) {
        throw rejection.reject(
            RESULT_CELL_ALREADY_OPENED, 0, "Concurrent gacha board pick detected");
      }
    }
  }

  private static void recordRewardLedgerInTx(
      Connection connection,
      int characterId,
      String eventId,
      int resetRound,
      CellReward reward,
      String deliveryMode,
      long nowMillis)
      throws SQLException {
    String sql =
        "INSERT INTO p12_gacha_board_reward_ledger "
            + "(character_id, event_id, reset_round, cell_index, reward_level, "
            + "item_id, item_stack_count, delivery_mode, created_at) "
            + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)";
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setInt(1, characterId);
      statement.setString(2, eventId);
      statement.setInt(3, resetRound);
      statement.setInt(4, reward.index());
      statement.setInt(5, reward.rewardLevel());
      statement.setString(6, reward.itemId());
      statement.setInt(7, reward.itemStackCount());
      statement.setString(8, deliveryMode);
      statement.setLong(9, nowMillis);
      if (statement.executeUpdate() != 1) {
        throw new SQLException("Failed to persist gacha board reward ledger row");
      }
    }
  }

  private static BoardRow loadBoardReadOnly(
      P12WaveStateDao stateDao, int characterId, String eventId) {
    if (stateDao == null || stateDao.database() == null) {
      return null;
    }
    try (Connection connection = stateDao.database().open()) {
      if (!TradeModels.tableExists(connection, "p12_gacha_board")) {
        return null;
      }
      return loadBoardForUpdate(connection, characterId, eventId);
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to read p12_gacha_board", failure);
    }
  }

  private static BoardRow loadBoardForUpdate(
      Connection connection, int characterId, String eventId) throws SQLException {
    String sql =
        "SELECT board_size, opened_mask, grand_prize_mask, reset_count, max_reset_count, "
            + "cell_rewards_json "
            + "FROM p12_gacha_board WHERE character_id = ? AND event_id = ?";
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setInt(1, characterId);
      statement.setString(2, eventId);
      try (ResultSet rows = statement.executeQuery()) {
        if (!rows.next()) {
          return null;
        }
        int boardSize = rows.getInt(1);
        int openedMask = rows.getInt(2);
        int grandPrizeMask = rows.getInt(3);
        int resetCount = rows.getInt(4);
        int maxResetCount = rows.getInt(5);
        String rewardsJson = rows.getString(6);
        List<CellReward> rewards = parseRewardsJson(rewardsJson, boardSize);
        return new BoardRow(
            boardSize, openedMask, grandPrizeMask, resetCount, maxResetCount, rewards);
      }
    }
  }

  private static BoardSnapshot toSnapshot(int characterId, String eventId, BoardRow row) {
    List<CellState> cells = new ArrayList<>(row.boardSize());
    Map<Integer, int[]> levelCounts = new LinkedHashMap<>();
    Map<Integer, CellReward> sampleByLevel = new LinkedHashMap<>();
    for (int index = 0; index < row.boardSize(); index++) {
      CellReward reward = row.rewards().get(index);
      boolean opened = (row.openedMask() & (1 << index)) != 0;
      cells.add(
          new CellState(
              reward.index(),
              reward.rewardLevel(),
              opened,
              reward.itemId(),
              reward.itemStackCount()));
      int[] pair = levelCounts.computeIfAbsent(reward.rewardLevel(), ignored -> new int[2]);
      pair[1]++;
      if (!opened) {
        pair[0]++;
      }
      sampleByLevel.putIfAbsent(reward.rewardLevel(), reward);
    }
    List<RewardInfoState> rewardInfos = new ArrayList<>(levelCounts.size());
    for (Map.Entry<Integer, int[]> entry : levelCounts.entrySet()) {
      CellReward sample = sampleByLevel.get(entry.getKey());
      rewardInfos.add(
          new RewardInfoState(
              sample.rewardLevel(),
              sample.itemId(),
              sample.itemStackCount(),
              entry.getValue()[0],
              entry.getValue()[1]));
    }
    return new BoardSnapshot(
        characterId,
        eventId,
        row.boardSize(),
        row.openedMask(),
        row.grandPrizeMask(),
        row.resetCount(),
        row.maxResetCount(),
        Collections.unmodifiableList(cells),
        Collections.unmodifiableList(rewardInfos));
  }

  public static ContainerPayload encodeCellsContainer(List<CellState> cells) {
    List<byte[]> items = new ArrayList<>(cells.size());
    for (CellState cell : cells) {
      items.add(
          new PacketWriter()
              .u32(cell.index())
              .u32(cell.rewardLevel())
              .u8(cell.isOpened() ? 1 : 0)
              .bytes(RoleListBuilder.wstr(cell.itemId()))
              .u32(cell.itemStackCount())
              .toByteArray());
    }
    return ContainerPayload.arrayOf(items, CELL_TYPE_TAG);
  }

  public static ContainerPayload encodeRewardInfosContainer(List<RewardInfoState> rewardInfos) {
    List<byte[]> items = new ArrayList<>(rewardInfos.size());
    for (RewardInfoState info : rewardInfos) {
      items.add(
          new PacketWriter()
              .u32(info.rewardLevel())
              .bytes(RoleListBuilder.wstr(info.itemId()))
              .u32(info.itemStackCount())
              .u32(info.remainingCount())
              .u32(info.totalCount())
              .toByteArray());
    }
    return ContainerPayload.arrayOf(items, REWARD_INFO_TYPE_TAG);
  }

  /** Decodes a {@code 0x4A37} (GetGachaBoard) or {@code 0x4511} (ResetGachaBoard) S2C body. */
  public static DecodedBoardReply decodeBoardReply(byte[] body, boolean hasResetCount) {
    PacketReader reader = new PacketReader(body);
    int result = (int) reader.u32();
    int cellsTag = reader.u16();
    int cellsArrType = reader.u16();
    if (cellsTag != OpcodeHash.hash16("Cells") || cellsArrType != 14652) {
      throw new IllegalArgumentException("Cells array header mismatch");
    }
    int cellCount = (int) reader.u32();
    List<CellState> cells = new ArrayList<>(cellCount);
    for (int i = 0; i < cellCount; i++) {
      int itemTag = reader.u16();
      int itemType = reader.u16();
      if (itemType != CELL_TYPE_TAG) {
        throw new IllegalArgumentException(
            "Unexpected GachaBoardCell type tag=" + itemType + " at " + i + " tag=" + itemTag);
      }
      int idx = (int) reader.u32();
      int level = (int) reader.u32();
      boolean opened = reader.u8() != 0;
      String itemId = readWireWideString(reader);
      int stack = (int) reader.u32();
      cells.add(new CellState(idx, level, opened, itemId, stack));
    }
    int rewardTag = reader.u16();
    int rewardArrType = reader.u16();
    if (rewardTag != OpcodeHash.hash16("RewardInfos") || rewardArrType != 14652) {
      throw new IllegalArgumentException("RewardInfos array header mismatch");
    }
    int rewardCount = (int) reader.u32();
    List<RewardInfoState> rewardInfos = new ArrayList<>(rewardCount);
    for (int i = 0; i < rewardCount; i++) {
      int itemTag = reader.u16();
      int itemType = reader.u16();
      if (itemType != REWARD_INFO_TYPE_TAG) {
        throw new IllegalArgumentException(
            "Unexpected GachaBoardRewardInfo type tag=" + itemType + " at " + i + " tag=" + itemTag);
      }
      int level = (int) reader.u32();
      String itemId = readWireWideString(reader);
      int stack = (int) reader.u32();
      int remaining = (int) reader.u32();
      int total = (int) reader.u32();
      rewardInfos.add(new RewardInfoState(level, itemId, stack, remaining, total));
    }
    int resetCount = hasResetCount ? (int) reader.u32() : 0;
    if (reader.remaining() != 0) {
      throw new IllegalArgumentException("Unread bytes in GachaBoard reply: " + reader.remaining());
    }
    return new DecodedBoardReply(
        result,
        Collections.unmodifiableList(cells),
        Collections.unmodifiableList(rewardInfos),
        resetCount);
  }

  public record DecodedBoardReply(
      int result, List<CellState> cells, List<RewardInfoState> rewardInfos, int resetCount) {}

  private static String readWireWideString(PacketReader reader) {
    int codeUnits = reader.u16();
    if (codeUnits < 1 || codeUnits * 2 > reader.remaining()) {
      throw new IllegalArgumentException("Invalid wide string length: " + codeUnits);
    }
    byte[] raw = reader.bytes(codeUnits * 2);
    if (raw[raw.length - 1] != 0 || raw[raw.length - 2] != 0) {
      throw new IllegalArgumentException("Unterminated wide string");
    }
    return new String(raw, 0, raw.length - 2, StandardCharsets.UTF_16LE);
  }

  private static void rejectPick(Map<String, Object> overrides, int resultCode) {
    overrides.put("Result", resultCode);
    overrides.put("Index", 0);
    overrides.put("RewardLevel", 0);
    overrides.put("IsOpened", false);
    overrides.put("ItemId", "");
    overrides.put("ItemStackCount", 0);
  }

  private static String parseEventIdOnly(byte[] body) {
    if (body == null || body.length == 0) {
      return DEFAULT_EVENT_ID;
    }
    ParsedWideString parsed = parseStrictWideString(body, 0);
    if (parsed == null || parsed.nextOffset() != body.length) {
      return null;
    }
    return validateEventId(parsed.text());
  }

  private static PickRequest parsePickRequest(byte[] body) {
    if (body == null || body.length == 0) {
      return new PickRequest(DEFAULT_EVENT_ID, -1, false);
    }
    if (body.length == 4) {
      int requestedIndex = P12WireDecoders.readIntAt(body, 0);
      return new PickRequest(DEFAULT_EVENT_ID, requestedIndex, true);
    }
    ParsedWideString parsed = parseStrictWideString(body, 0);
    if (parsed == null) {
      return null;
    }
    String eventId = validateEventId(parsed.text());
    if (eventId == null) {
      return null;
    }
    if (parsed.nextOffset() == body.length) {
      return new PickRequest(eventId, -1, false);
    }
    if (parsed.nextOffset() + 4 == body.length) {
      int requestedIndex = P12WireDecoders.readIntAt(body, parsed.nextOffset());
      return new PickRequest(eventId, requestedIndex, true);
    }
    return null;
  }

  private record ParsedWideString(String text, int nextOffset) {}

  private static ParsedWideString parseStrictWideString(byte[] body, int offset) {
    if (body == null || offset < 0 || offset + 4 > body.length) {
      return null;
    }
    int codeUnits = (body[offset] & 0xFF) | ((body[offset + 1] & 0xFF) << 8);
    int byteLen = codeUnits * 2;
    int end = offset + 2 + byteLen;
    if (codeUnits < 1 || end > body.length) {
      return null;
    }
    if (body[end - 2] != 0 || body[end - 1] != 0) {
      return null;
    }
    try {
      String text =
          StandardCharsets.UTF_16LE
              .newDecoder()
              .decode(ByteBuffer.wrap(body, offset + 2, byteLen - 2))
              .toString();
      if (text.indexOf('\0') >= 0) {
        return null;
      }
      return new ParsedWideString(text, end);
    } catch (CharacterCodingException malformed) {
      return null;
    }
  }

  private static String validateEventId(String raw) {
    if (raw == null || raw.isBlank() || !raw.equals(raw.strip())) {
      return null;
    }
    if (raw.length() > MAX_EVENT_ID_LENGTH) {
      return null;
    }
    if (raw.chars().anyMatch(Character::isISOControl)) {
      return null;
    }
    return raw;
  }

  private static int fullMaskFor(int boardSize) {
    return (1 << boardSize) - 1;
  }

  private static List<CellReward> generateBoardRewards(
      int characterId, String eventId, int resetRound, int boardSize) {
    List<RewardTier> pool = new ArrayList<>(boardSize);
    for (RewardTier tier : DEFAULT_REWARD_TIERS) {
      for (int i = 0; i < tier.count() && pool.size() < boardSize; i++) {
        pool.add(tier);
      }
    }
    RewardTier fallback = DEFAULT_REWARD_TIERS.get(DEFAULT_REWARD_TIERS.size() - 1);
    while (pool.size() < boardSize) {
      pool.add(fallback);
    }
    long seed =
        (characterId * 0x9E3779B97F4A7C15L)
            ^ (((long) eventId.hashCode()) << 17)
            ^ (resetRound * 0xBF58476D1CE4E5B9L);
    Collections.shuffle(pool, new Random(seed));
    List<CellReward> rewards = new ArrayList<>(boardSize);
    for (int index = 0; index < boardSize; index++) {
      RewardTier tier = pool.get(index);
      rewards.add(
          new CellReward(index, tier.rewardLevel(), tier.itemId(), tier.itemStackCount()));
    }
    return Collections.unmodifiableList(rewards);
  }

  private static int computeGrandPrizeMask(List<CellReward> rewards) {
    int mask = 0;
    for (CellReward reward : rewards) {
      if (reward.rewardLevel() == 1 && reward.index() >= 0 && reward.index() < 31) {
        mask |= (1 << reward.index());
      }
    }
    return mask == 0 ? 1 : mask;
  }

  private static String serializeRewardsJson(List<CellReward> rewards) {
    StringBuilder sb = new StringBuilder(rewards.size() * 64);
    sb.append('[');
    for (int i = 0; i < rewards.size(); i++) {
      if (i > 0) {
        sb.append(',');
      }
      CellReward reward = rewards.get(i);
      sb.append("{\"i\":")
          .append(reward.index())
          .append(",\"l\":")
          .append(reward.rewardLevel())
          .append(",\"id\":\"")
          .append(escapeJson(reward.itemId()))
          .append("\",\"c\":")
          .append(reward.itemStackCount())
          .append('}');
    }
    sb.append(']');
    return sb.toString();
  }

  private static String escapeJson(String value) {
    return value.replace("\\", "\\\\").replace("\"", "\\\"");
  }

  private static List<CellReward> parseRewardsJson(String json, int expectedSize) {
    if (json == null || json.length() < 2 || json.charAt(0) != '[') {
      throw new IllegalStateException("Corrupt cell_rewards_json payload");
    }
    List<CellReward> parsed = new ArrayList<>(expectedSize);
    int pos = 1;
    int len = json.length();
    while (pos < len) {
      while (pos < len && (json.charAt(pos) == ' ' || json.charAt(pos) == ',')) {
        pos++;
      }
      if (pos < len && json.charAt(pos) == ']') {
        break;
      }
      if (pos >= len || json.charAt(pos) != '{') {
        throw new IllegalStateException("Expected object in cell_rewards_json at " + pos);
      }
      int close = json.indexOf('}', pos);
      if (close < 0) {
        throw new IllegalStateException("Unterminated object in cell_rewards_json");
      }
      String entry = json.substring(pos + 1, close);
      int idx = extractJsonInt(entry, "\"i\":");
      int lvl = extractJsonInt(entry, "\"l\":");
      String id = extractJsonString(entry, "\"id\":\"");
      int count = extractJsonInt(entry, "\"c\":");
      parsed.add(new CellReward(idx, lvl, id, count));
      pos = close + 1;
    }
    if (parsed.size() != expectedSize) {
      throw new IllegalStateException(
          "cell_rewards_json size mismatch: expected=" + expectedSize + " got=" + parsed.size());
    }
    return Collections.unmodifiableList(parsed);
  }

  private static int extractJsonInt(String entry, String key) {
    int start = entry.indexOf(key);
    if (start < 0) {
      throw new IllegalStateException("Missing JSON key " + key);
    }
    start += key.length();
    int end = start;
    while (end < entry.length() && (Character.isDigit(entry.charAt(end)) || entry.charAt(end) == '-')) {
      end++;
    }
    return Integer.parseInt(entry.substring(start, end));
  }

  private static String extractJsonString(String entry, String key) {
    int start = entry.indexOf(key);
    if (start < 0) {
      throw new IllegalStateException("Missing JSON key " + key);
    }
    start += key.length();
    StringBuilder out = new StringBuilder();
    for (int i = start; i < entry.length(); i++) {
      char ch = entry.charAt(i);
      if (ch == '\\' && i + 1 < entry.length()) {
        out.append(entry.charAt(++i));
      } else if (ch == '"') {
        return out.toString();
      } else {
        out.append(ch);
      }
    }
    throw new IllegalStateException("Unterminated JSON string for " + key);
  }
}
