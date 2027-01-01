/* 【模块职责】管理拼图活动的 9 格位图状态机、只读查询、真实道具消耗与一次性满图奖励发放。
 * 【上游入口与下游输出】P12EventSessionService 分派 0xF069/0xFC22，读写 p12_puzzle_board 与 character_inventory。
 * 【线程模型与不变量】建表在独立幂等 ensureSchema 提交；0xF069 严禁写库，0xFC22 在 runAtomic(true) 内原子回滚。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更位图、发奖或编解码后运行 P12PuzzleEventRegression 与 P12AllWavesRegression。
 */

package org.jfzr.feature;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.ThreadLocalRandom;
import org.jfzr.data.Database;
import org.jfzr.data.dao.InventoryDao;
import org.jfzr.data.dao.InventorySerialAllocator;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.data.dao.RewardInventory;
import org.jfzr.economy.TradeModels;
import org.jfzr.feature.P12StockSaveBridge.InventorySlotSync;
import org.jfzr.protocol.P12BinaryWireCodec.ContainerPayload;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.social.community.SocialBody;
import org.jfzr.util.SlotKey;

/**
 * Real 9-piece bitmask state machine for P12 Puzzle Event routes ({@code 0xF069} and {@code
 * 0xFC22}).
 */
public final class P12PuzzleEventService {
  public static final int PIECE_COUNT = 9;
  public static final int FULL_BOARD_MASK = 0x1FF;
  public static final int MAX_BOARD_NUMBER = 10;
  public static final String EVENT_CONFIG_KEY_PREFIX = "puzzle:";
  public static final String DEFAULT_EVENT_ID = "P12_PUZZLE_DEFAULT";
  public static final Set<String> ALLOWED_PUZZLE_ITEM_IDS = Set.of("Event_Puzzle_Piece");
  public static final String PIECE_REWARD_ITEM_ID = "P12_PUZZLE_PIECE_REWARD";
  public static final int PIECE_REWARD_COUNT = 1;
  public static final String COMPLETE_REWARD_ITEM_ID = "P12_PUZZLE_COMPLETE_REWARD";
  public static final int COMPLETE_REWARD_COUNT = 1;
  public static final String ATTENDANCE_REWARD_ITEM_ID = "Event_Puzzle_Piece";

  private static final String BOARD_TABLE = "p12_puzzle_board";
  private static final String SCHEMA_SQL =
      "CREATE TABLE IF NOT EXISTS p12_puzzle_board ("
          + "character_id INTEGER NOT NULL,"
          + "event_id TEXT NOT NULL,"
          + "board_number INTEGER NOT NULL CHECK(board_number >= 1),"
          + "piece_mask INTEGER NOT NULL DEFAULT 0 CHECK(piece_mask >= 0 AND piece_mask <= 511),"
          + "completion_rewarded INTEGER NOT NULL DEFAULT 0 CHECK(completion_rewarded IN (0, 1)),"
          + "last_update_epoch INTEGER NOT NULL DEFAULT 0,"
          + "PRIMARY KEY (character_id, event_id, board_number))";
  private static final String ATTENDANCE_SCHEMA_SQL =
      "CREATE TABLE IF NOT EXISTS p12_puzzle_attendance ("
          + "character_id INTEGER NOT NULL,"
          + "event_id TEXT NOT NULL,"
          + "business_day TEXT NOT NULL,"
          + "reward_item_id TEXT NOT NULL,"
          + "reward_count INTEGER NOT NULL CHECK(reward_count > 0),"
          + "claimed_at INTEGER NOT NULL,"
          + "PRIMARY KEY (character_id, event_id, business_day))";

  private static final WeakHashMap<Database, Boolean> SCHEMA_READY = new WeakHashMap<>();

  private P12PuzzleEventService() {}

  public static String eventConfigKey(String eventId) {
    if (eventId == null || eventId.isBlank()) {
      throw new IllegalArgumentException("Invalid puzzle eventId");
    }
    return EVENT_CONFIG_KEY_PREFIX + eventId.trim();
  }

  public static void configureEventWindow(
      P12WaveStateDao stateDao,
      String eventId,
      boolean enabled,
      long startEpochMillis,
      long endEpochMillis) {
    if (startEpochMillis > 0L && endEpochMillis > 0L && endEpochMillis < startEpochMillis) {
      throw new IllegalArgumentException("Invalid puzzle event window");
    }
    P12EventConfigStore.configureWindow(
        stateDao, eventConfigKey(eventId), enabled, startEpochMillis, endEpochMillis);
  }

  public record BoardState(
      int boardNumber, int pieceMask, boolean completionRewarded, long lastUpdateEpoch) {}

  private record UseRequest(String eventId, int boardNumber, String itemId) {}

  private record UseOutcome(
      int boardNumber, int selectedPiece, String rewardItemId, int rewardItemCount,
      List<InventorySlotSync> syncedSlots) {}

  /** Idempotently creates {@code p12_puzzle_board} on an open SQLite connection. */
  public static void ensureSchema(Connection connection) throws SQLException {
    try (Statement statement = connection.createStatement()) {
      statement.execute(SCHEMA_SQL);
      statement.execute(ATTENDANCE_SCHEMA_SQL);
    }
  }

  /**
   * Commits {@code p12_puzzle_board} DDL in its own independent transaction so business rollbacks
   * never undo schema initialization.
   */
  public static void ensureSchema(P12WaveStateDao stateDao) {
    if (stateDao == null || stateDao.database() == null) {
      throw new BusinessRejectionException("Missing puzzle state database");
    }
    Database database = stateDao.database();
    synchronized (SCHEMA_READY) {
      if (Boolean.TRUE.equals(SCHEMA_READY.get(database))) {
        return;
      }
    }
    stateDao.runAtomic(
        true,
        connection -> {
          ensureSchema(connection);
          return null;
        });
    synchronized (SCHEMA_READY) {
      SCHEMA_READY.put(database, Boolean.TRUE);
    }
  }

  /** Handles {@code 0xF069} ({@code RequestPuzzleEventInfo}) as a strictly read-only query. */
  public static void handlePuzzleInfo(
      P12WaveStateDao stateDao, int characterId, Packet packet, Map<String, Object> overrides) {
    SocialBody.require(stateDao != null && stateDao.database() != null, "missing database");
    SocialBody.require(characterId > 0, "missing character");
    boolean emptyProbe = packet.bodyLength() == 0;
    String eventId = parseInfoEventId(packet);
    List<BoardState> boards;
    if (emptyProbe) {
      boards =
          P12EventConfigStore.isEventActive(stateDao, eventConfigKey(eventId))
              ? loadBoardsReadOnly(stateDao.database(), characterId, eventId)
              : List.of();
    } else {
      SocialBody.require(
          P12EventConfigStore.isEventActive(stateDao, eventConfigKey(eventId)),
          "inactive puzzle event: " + eventId);
      boards = loadBoardsReadOnly(stateDao.database(), characterId, eventId);
    }
    List<Map.Entry<byte[], byte[]>> entries = new ArrayList<>(boards.size());
    long latestEpoch = 0L;
    for (BoardState board : boards) {
      byte[] key = new PacketWriter().u32(board.boardNumber()).toByteArray();
      byte[] value =
          new PacketWriter()
              .u32(board.pieceMask())
              .u8(board.completionRewarded() ? 1 : 0)
              .toByteArray();
      entries.add(Map.entry(key, value));
      if (board.lastUpdateEpoch() > latestEpoch) {
        latestEpoch = board.lastUpdateEpoch();
      }
    }
    overrides.put("Result", 0);
    overrides.put("BoardInfos", ContainerPayload.mapOf(entries));
    overrides.put("LastUpdateTime", Phase9Payloads.micros(latestEpoch));
  }

  /** Handles {@code 0xFC22} ({@code UsePuzzleItem}) atomically with 9-bit deduplication. */
  public static void handleUsePuzzleItem(
      P12WaveStateDao stateDao, int characterId, Packet packet, Map<String, Object> overrides) {
    SocialBody.require(stateDao != null && stateDao.database() != null, "missing database");
    SocialBody.require(characterId > 0, "missing character");
    UseRequest request = parseUseRequest(packet);
    SocialBody.require(
        P12EventConfigStore.isEventActive(stateDao, eventConfigKey(request.eventId())),
        "inactive puzzle event: " + request.eventId());
    ensureSchema(stateDao);
    UseOutcome outcome =
        stateDao.runAtomic(
            true, connection -> executeUseInTx(connection, characterId, request));
    overrides.put("Result", 0);
    overrides.put("BoardNumber", outcome.boardNumber());
    overrides.put("SelectedPieceNumber", outcome.selectedPiece());
    overrides.put("RewardItemId", outcome.rewardItemId());
    overrides.put("RewardItemCount", outcome.rewardItemCount());
    P12EventRewardBridge.markInventorySync(overrides, outcome.syncedSlots());
  }

  /** Handles {@code 0xA5C7} ({@code RequestActivePuzzleAttendanceEvent}) with 06:00 CST dedup. */
  public static void handleActivePuzzleAttendance(
      P12WaveStateDao stateDao, int characterId, Packet packet, Map<String, Object> overrides) {
    handleActivePuzzleAttendance(
        stateDao, characterId, packet, overrides, System.currentTimeMillis());
  }

  static void handleActivePuzzleAttendance(
      P12WaveStateDao stateDao,
      int characterId,
      Packet packet,
      Map<String, Object> overrides,
      long nowMillis) {
    SocialBody.require(stateDao != null && stateDao.database() != null, "missing database");
    SocialBody.require(characterId > 0 && packet != null, "missing character");
    String eventId = parseInfoEventId(packet);
    SocialBody.require(
        P12EventConfigStore.isEventActive(stateDao, eventId, nowMillis),
        "inactive puzzle attendance event: " + eventId);
    ensureSchema(stateDao);
    String businessDay = DailyGrants.businessDay(Instant.ofEpochMilli(nowMillis)).toString();
    List<InventorySlotSync> syncedSlots =
        stateDao.runAtomic(
            true,
            connection ->
                claimPuzzleAttendanceInTx(connection, characterId, eventId, businessDay, nowMillis));
    overrides.put("Result", 0);
    P12EventRewardBridge.markInventorySync(overrides, syncedSlots);
  }

  private static List<InventorySlotSync> claimPuzzleAttendanceInTx(
      Connection connection, int characterId, String eventId, String businessDay, long nowMillis)
      throws SQLException {
    String sql =
        "INSERT OR IGNORE INTO p12_puzzle_attendance "
            + "(character_id, event_id, business_day, reward_item_id, reward_count, claimed_at) "
            + "VALUES (?, ?, ?, ?, 1, ?)";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setInt(1, characterId);
      stmt.setString(2, eventId);
      stmt.setString(3, businessDay);
      stmt.setString(4, ATTENDANCE_REWARD_ITEM_ID);
      stmt.setLong(5, nowMillis);
      if (stmt.executeUpdate() != 1) {
        throw new BusinessRejectionException("puzzle attendance already claimed today");
      }
    }
    if (TradeModels.tableExists(connection, "character_inventory")) {
      return grantRewardInTx(connection, characterId, ATTENDANCE_REWARD_ITEM_ID, 1);
    }
    return List.of();
  }

  private static String parseInfoEventId(Packet packet) {
    if (packet.bodyLength() == 0) {
      return DEFAULT_EVENT_ID;
    }
    SocialBody body = new SocialBody(packet);
    String eventId = body.id();
    body.done();
    return eventId;
  }

  private static UseRequest parseUseRequest(Packet packet) {
    SocialBody body = new SocialBody(packet);
    String eventId = body.id();
    int boardNumber = body.positive();
    SocialBody.require(
        boardNumber <= MAX_BOARD_NUMBER, "puzzle board number out of range: " + boardNumber);
    String itemId = body.id();
    SocialBody.require(
        ALLOWED_PUZZLE_ITEM_IDS.contains(itemId), "invalid puzzle item: " + itemId);
    body.done();
    return new UseRequest(eventId, boardNumber, itemId);
  }

  private static List<BoardState> loadBoardsReadOnly(
      Database database, int characterId, String eventId) {
    try (Connection connection = database.open()) {
      if (!TradeModels.tableExists(connection, BOARD_TABLE)) {
        return List.of();
      }
      String sql =
          "SELECT board_number, piece_mask, completion_rewarded, last_update_epoch "
              + "FROM p12_puzzle_board WHERE character_id = ? AND event_id = ? "
              + "ORDER BY board_number ASC";
      List<BoardState> boards = new ArrayList<>();
      try (PreparedStatement stmt = connection.prepareStatement(sql)) {
        stmt.setInt(1, characterId);
        stmt.setString(2, eventId);
        try (ResultSet rows = stmt.executeQuery()) {
          while (rows.next()) {
            boards.add(
                new BoardState(
                    rows.getInt(1), rows.getInt(2), rows.getInt(3) == 1, rows.getLong(4)));
          }
        }
      }
      return boards;
    } catch (SQLException failure) {
      throw new IllegalStateException("Read-only puzzle board query failed", failure);
    }
  }

  private static UseOutcome executeUseInTx(
      Connection connection, int characterId, UseRequest request) throws SQLException {
    long nowMillis = P12EventConfigStore.monotonicNowMillis(System.currentTimeMillis());
    if (!P12EventConfigStore.isEventActiveInTx(
        connection, eventConfigKey(request.eventId()), nowMillis)) {
      throw new BusinessRejectionException("inactive puzzle event: " + request.eventId());
    }
    BoardState current = loadSingleBoardInTx(connection, characterId, request);
    SocialBody.require(current.pieceMask() != FULL_BOARD_MASK, "puzzle board already completed");
    List<InventorySlotSync> synced = new ArrayList<>();
    synced.add(consumePuzzleItemInTx(connection, characterId, request.itemId()));
    int selectedPiece = pickUnlitPiece(current.pieceMask());
    int newMask = current.pieceMask() | (1 << selectedPiece);
    boolean completedNow = newMask == FULL_BOARD_MASK && !current.completionRewarded();
    int nextRewarded = (current.completionRewarded() || completedNow) ? 1 : 0;
    long nowEpoch = nowMillis / 1000L;
    upsertBoardInTx(connection, characterId, request, newMask, nextRewarded, nowEpoch);
    synced.addAll(grantRewardInTx(connection, characterId, PIECE_REWARD_ITEM_ID, PIECE_REWARD_COUNT));
    if (completedNow) {
      synced.addAll(
          grantRewardInTx(connection, characterId, COMPLETE_REWARD_ITEM_ID, COMPLETE_REWARD_COUNT));
      return new UseOutcome(
          request.boardNumber(), selectedPiece, COMPLETE_REWARD_ITEM_ID, COMPLETE_REWARD_COUNT,
          synced);
    }
    return new UseOutcome(
        request.boardNumber(), selectedPiece, PIECE_REWARD_ITEM_ID, PIECE_REWARD_COUNT, synced);
  }

  private static BoardState loadSingleBoardInTx(
      Connection connection, int characterId, UseRequest request) throws SQLException {
    if (request.boardNumber() > 1) {
      requirePreviousBoardCompletedInTx(
          connection, characterId, request.eventId(), request.boardNumber() - 1);
    }
    String sql =
        "SELECT piece_mask, completion_rewarded, last_update_epoch FROM p12_puzzle_board "
            + "WHERE character_id = ? AND event_id = ? AND board_number = ?";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setInt(1, characterId);
      stmt.setString(2, request.eventId());
      stmt.setInt(3, request.boardNumber());
      try (ResultSet rows = stmt.executeQuery()) {
        if (!rows.next()) {
          return new BoardState(request.boardNumber(), 0, false, 0L);
        }
        return new BoardState(
            request.boardNumber(), rows.getInt(1), rows.getInt(2) == 1, rows.getLong(3));
      }
    }
  }

  private static void requirePreviousBoardCompletedInTx(
      Connection connection, int characterId, String eventId, int previousBoardNumber)
      throws SQLException {
    String sql =
        "SELECT piece_mask, completion_rewarded FROM p12_puzzle_board "
            + "WHERE character_id = ? AND event_id = ? AND board_number = ?";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setInt(1, characterId);
      stmt.setString(2, eventId);
      stmt.setInt(3, previousBoardNumber);
      try (ResultSet rows = stmt.executeQuery()) {
        boolean completed =
            rows.next() && rows.getInt(1) == FULL_BOARD_MASK && rows.getInt(2) == 1;
        SocialBody.require(
            completed, "previous puzzle board not completed: " + previousBoardNumber);
      }
    }
  }

  private static int pickUnlitPiece(int currentMask) {
    int[] unlit = new int[PIECE_COUNT];
    int count = 0;
    for (int bit = 0; bit < PIECE_COUNT; bit++) {
      if ((currentMask & (1 << bit)) == 0) {
        unlit[count++] = bit;
      }
    }
    SocialBody.require(count > 0, "no unlit puzzle piece available");
    return unlit[ThreadLocalRandom.current().nextInt(count)];
  }

  private static void upsertBoardInTx(
      Connection connection,
      int characterId,
      UseRequest request,
      int pieceMask,
      int completionRewarded,
      long lastUpdateEpoch)
      throws SQLException {
    String sql =
        "INSERT INTO p12_puzzle_board "
            + "(character_id, event_id, board_number, piece_mask, completion_rewarded, last_update_epoch) "
            + "VALUES (?, ?, ?, ?, ?, ?) "
            + "ON CONFLICT(character_id, event_id, board_number) DO UPDATE SET "
            + "piece_mask = excluded.piece_mask, "
            + "completion_rewarded = excluded.completion_rewarded, "
            + "last_update_epoch = excluded.last_update_epoch";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setInt(1, characterId);
      stmt.setString(2, request.eventId());
      stmt.setInt(3, request.boardNumber());
      stmt.setInt(4, pieceMask);
      stmt.setInt(5, completionRewarded);
      stmt.setLong(6, lastUpdateEpoch);
      if (stmt.executeUpdate() != 1) {
        throw new BusinessRejectionException("Failed to persist puzzle board state");
      }
    }
  }

  private static InventorySlotSync consumePuzzleItemInTx(
      Connection connection, int characterId, String itemId) throws SQLException {
    if (!TradeModels.tableExists(connection, "character_inventory")) {
      throw new BusinessRejectionException("Inventory table unavailable");
    }
    long rowId;
    int stackCount;
    int tab;
    int slotIndex;
    boolean hasExpireTime =
        StockLedgerRows.hasColumn(connection, "character_inventory", "expire_time");
    String expiryClause =
        hasExpireTime
            ? " AND (coalesce(expire_time,'')='' OR julianday(expire_time)>julianday('now'))"
            : "";
    String selectSql =
        "SELECT id, stack_count, tab, slot_index FROM character_inventory "
            + "WHERE character_id = ? AND item_id = ? AND equipped = 0 AND slot_index >= 0 "
            + "AND stack_count > 0"
            + expiryClause
            + " ORDER BY tab, slot_index, id LIMIT 1";
    try (PreparedStatement query = connection.prepareStatement(selectSql)) {
      query.setInt(1, characterId);
      query.setString(2, itemId);
      try (ResultSet rows = query.executeQuery()) {
        if (!rows.next()) {
          throw new BusinessRejectionException("Insufficient puzzle item: " + itemId);
        }
        rowId = rows.getLong(1);
        stackCount = rows.getInt(2);
        tab = rows.getInt(3);
        slotIndex = rows.getInt(4);
      }
    }
    if (stackCount == 1) {
      deleteInventoryRowInTx(connection, rowId, characterId);
    } else {
      decrementInventoryRowInTx(connection, rowId, characterId, stackCount);
    }
    return new InventorySlotSync(tab, slotIndex, 0);
  }

  private static void deleteInventoryRowInTx(Connection connection, long rowId, int characterId)
      throws SQLException {
    String sql = "DELETE FROM character_inventory WHERE id = ? AND character_id = ? AND stack_count = 1";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setLong(1, rowId);
      stmt.setInt(2, characterId);
      if (stmt.executeUpdate() != 1) {
        throw new BusinessRejectionException("Concurrent inventory mutation");
      }
    }
  }

  private static void decrementInventoryRowInTx(
      Connection connection, long rowId, int characterId, int expectedStack) throws SQLException {
    String sql =
        "UPDATE character_inventory SET stack_count = stack_count - 1 "
            + "WHERE id = ? AND character_id = ? AND stack_count = ?";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setLong(1, rowId);
      stmt.setInt(2, characterId);
      stmt.setInt(3, expectedStack);
      if (stmt.executeUpdate() != 1) {
        throw new BusinessRejectionException("Concurrent inventory mutation");
      }
    }
  }

  private static List<InventorySlotSync> grantRewardInTx(
      Connection connection, int characterId, String itemId, int quantity) throws SQLException {
    if (hasItemDefinitionInTx(connection, itemId)) {
      try {
        return P12EventRewardBridge.toAcquiredSlots(
            RewardInventory.give(connection, characterId, itemId, quantity));
      } catch (RewardInventory.Full full) {
        throw new BusinessRejectionException("Inventory full for puzzle reward");
      } catch (SQLException sqlFailure) {
        throw sqlFailure;
      } catch (Exception failure) {
        throw new BusinessRejectionException("Reward grant rejected: " + failure.getMessage());
      }
    }
    InventorySlotSync stacked = stackExistingRewardInTx(connection, characterId, itemId, quantity);
    if (stacked != null) {
      return List.of(stacked);
    }
    return List.of(insertNewRewardStackInTx(connection, characterId, itemId, quantity));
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
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setString(1, itemId);
      try (ResultSet rows = stmt.executeQuery()) {
        return rows.next();
      }
    }
  }

  private static InventorySlotSync stackExistingRewardInTx(
      Connection connection, int characterId, String itemId, int quantity) throws SQLException {
    if (quantity <= 0) {
      throw new BusinessRejectionException("Invalid puzzle reward quantity");
    }
    int maxStack = resolveMaxStackCountInTx(connection, itemId);
    if (quantity > maxStack) {
      return null;
    }
    int maxBefore = maxStack - quantity;
    String findSql =
        "SELECT id, tab, slot_index FROM character_inventory "
            + "WHERE character_id = ? AND item_id = ? AND equipped = 0 AND slot_index >= 0 "
            + "AND stack_count >= 0 AND stack_count <= ? "
            + "ORDER BY tab, slot_index, id LIMIT 1";
    long rowId = -1L;
    int tab = 0;
    int slotIndex = -1;
    try (PreparedStatement query = connection.prepareStatement(findSql)) {
      query.setInt(1, characterId);
      query.setString(2, itemId);
      query.setInt(3, maxBefore);
      try (ResultSet rows = query.executeQuery()) {
        if (rows.next()) {
          rowId = rows.getLong(1);
          tab = rows.getInt(2);
          slotIndex = rows.getInt(3);
        }
      }
    }
    if (rowId < 0L) {
      return null;
    }
    String updateSql =
        "UPDATE character_inventory SET stack_count = stack_count + ? "
            + "WHERE id = ? AND character_id = ? AND stack_count >= 0 AND stack_count <= ?";
    try (PreparedStatement update = connection.prepareStatement(updateSql)) {
      update.setInt(1, quantity);
      update.setLong(2, rowId);
      update.setInt(3, characterId);
      update.setInt(4, maxBefore);
      return update.executeUpdate() == 1 ? new InventorySlotSync(tab, slotIndex, quantity) : null;
    }
  }

  private static int resolveMaxStackCountInTx(Connection connection, String itemId)
      throws SQLException {
    if (itemId == null
        || itemId.isBlank()
        || !TradeModels.tableExists(connection, "ItemInfo")
        || !TradeModels.columnExists(connection, "ItemInfo", "MaxStackCount")
        || !TradeModels.columnExists(connection, "ItemInfo", "Id")) {
      return Integer.MAX_VALUE;
    }
    String sql = "SELECT MaxStackCount FROM ItemInfo WHERE Id = ? LIMIT 1";
    try (PreparedStatement query = connection.prepareStatement(sql)) {
      query.setString(1, itemId);
      try (ResultSet rows = query.executeQuery()) {
        if (!rows.next()) {
          return Integer.MAX_VALUE;
        }
        long raw = rows.getLong(1);
        if (raw <= 0L) {
          return 1;
        }
        return (int) Math.min(raw, (long) Integer.MAX_VALUE);
      }
    }
  }

  private static InventorySlotSync insertNewRewardStackInTx(
      Connection connection, int characterId, String itemId, int quantity) throws SQLException {
    int maxStack = resolveMaxStackCountInTx(connection, itemId);
    if (quantity <= 0 || quantity > maxStack) {
      throw new BusinessRejectionException("Puzzle reward quantity exceeds max stack count");
    }
    Set<Integer> used = loadUsedSlotsInTx(connection, characterId, 0);
    int freeSlot = -1;
    for (int slot = 0; slot < InventoryDao.SLOT_COUNT; slot++) {
      if (!used.contains(slot)) {
        freeSlot = slot;
        break;
      }
    }
    if (freeSlot < 0) {
      throw new BusinessRejectionException("Inventory full for puzzle reward");
    }
    long nextSerial = InventorySerialAllocator.nextLowSerial(connection);
    String insertSql =
        "INSERT INTO character_inventory "
            + "(character_id, slot_key, slot_index, item_serial, item_serial_hi, item_id, "
            + "item_row_id, grade, durability, stack_count, equipped, tab) "
            + "VALUES (?, ?, ?, ?, 0, ?, 0, 'NORMAL', 100, ?, 0, 0)";
    try (PreparedStatement stmt = connection.prepareStatement(insertSql)) {
      stmt.setInt(1, characterId);
      stmt.setInt(2, SlotKey.of(freeSlot));
      stmt.setInt(3, freeSlot);
      stmt.setLong(4, nextSerial);
      stmt.setString(5, itemId);
      stmt.setInt(6, quantity);
      if (stmt.executeUpdate() != 1) {
        throw new BusinessRejectionException("Failed to insert puzzle reward item");
      }
    }
    return new InventorySlotSync(0, freeSlot, quantity);
  }

  private static Set<Integer> loadUsedSlotsInTx(Connection connection, int characterId, int tab)
      throws SQLException {
    Set<Integer> used = new HashSet<>();
    String sql =
        "SELECT slot_index FROM character_inventory "
            + "WHERE character_id = ? AND tab = ? AND equipped = 0";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setInt(1, characterId);
      stmt.setInt(2, tab);
      try (ResultSet rows = stmt.executeQuery()) {
        while (rows.next()) {
          used.add(rows.getInt(1));
        }
      }
    }
    return used;
  }
}
