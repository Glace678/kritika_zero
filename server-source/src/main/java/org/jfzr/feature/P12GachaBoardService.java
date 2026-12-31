/* 【模块职责】管理扭蛋翻牌板（0xE93B/0x8001/0x5F92）的独立持久化状态机、不重复抽格、重置上限与真实发奖。
 * 【上游入口与下游输出】P12EventSessionService 委派路由；经 P12WaveStateDao 读写 p12_gacha_board 及库存发奖。
 * 【线程模型与不变量】DDL 在独立幂等 ensureSchema 提交；翻牌与重置在 runAtomic(true) 事务内原子提交或完整回滚。
 * 【安全修改指南（供人类与轻量 AI 阅读）】核对 p12_wire_schemas.tsv 后运行 P12GachaBoardRegression 与 P12AllWavesRegression。
 */

package org.jfzr.feature;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.ThreadLocalRandom;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.data.dao.RewardInventory;
import org.jfzr.economy.TradeModels;
import org.jfzr.feature.P12GachaBoardCodec.EventRequest;
import org.jfzr.feature.P12GachaBoardCodec.PickRequest;
import org.jfzr.feature.P12StockSaveBridge.InventorySlotSync;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.Packet;

public final class P12GachaBoardService {
  public static final int DEFAULT_BOARD_SIZE = 16;
  public static final int DEFAULT_MAX_RESET_COUNT = 3;
  public static final String EVENT_CONFIG_KEY_PREFIX = "gacha_board:";
  public static final String DEFAULT_EVENT_ID = "P12_GACHA_DEFAULT";
  public static final String COST_ITEM_ID = "Event_GachaBoard_Ticket";

  public static final int ERR_OK = 0;
  public static final int ERR_INVALID_REQUEST = 1;
  public static final int ERR_BOARD_FULL = 2;
  public static final int ERR_CELL_ALREADY_OPENED = 3;
  public static final int ERR_INSUFFICIENT_COST_ITEM = 4;
  public static final int ERR_INVENTORY_FULL = 5;
  public static final int ERR_RESET_CONDITION_NOT_MET = 6;
  public static final int ERR_RESET_LIMIT_REACHED = 7;
  public static final int ERR_REWARD_GRANT_FAILED = 8;

  public static final int CELL_STRUCT_TYPE16 = 59843;
  public static final int REWARD_INFO_TYPE16 = OpcodeHash.hash16("Apple::GachaBoardRewardInfo");

  private static final String TABLE_BOARD = "p12_gacha_board";
  private static final String TABLE_LEDGER = "p12_gacha_board_reward_ledger";
  private static final Map<Database, Boolean> SCHEMA_READY =
      Collections.synchronizedMap(new WeakHashMap<>());

  private P12GachaBoardService() {}

  public static String eventConfigKey(String eventId) {
    if (eventId == null || eventId.isBlank()) {
      throw new IllegalArgumentException("Invalid gacha board eventId");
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
      throw new IllegalArgumentException("Invalid gacha board event window");
    }
    P12EventConfigStore.configureWindow(
        stateDao, eventConfigKey(eventId), enabled, startEpochMillis, endEpochMillis);
  }

  public record RewardTier(int rewardLevel, String itemId, int stackCount, int cellCount) {}

  public record CellEntry(int index, int rewardLevel, String itemId, int stackCount) {}

  private record PickOutcome(CellEntry cell, List<InventorySlotSync> syncedSlots) {}

  public record BoardState(
      int characterId,
      String eventId,
      int boardSize,
      int openedMask,
      int grandPrizeMask,
      int resetCount,
      int maxResetCount,
      List<CellEntry> cells) {}

  /** Idempotently creates p12_gacha_board and reward ledger tables outside business transactions. */
  public static void ensureSchema(P12WaveStateDao stateDao) {
    Database db = stateDao.database();
    if (Boolean.TRUE.equals(SCHEMA_READY.get(db))) {
      return;
    }
    synchronized (SCHEMA_READY) {
      if (Boolean.TRUE.equals(SCHEMA_READY.get(db))) {
        return;
      }
      stateDao.runAtomic(true, connection -> {
        ensureSchema(connection);
        return null;
      });
      SCHEMA_READY.put(db, Boolean.TRUE);
    }
  }

  public static void ensureSchema(Connection connection) throws SQLException {
    try (Statement stmt = connection.createStatement()) {
      stmt.execute(
          "CREATE TABLE IF NOT EXISTS " + TABLE_BOARD + " ("
              + "character_id INTEGER NOT NULL, event_id TEXT NOT NULL, "
              + "board_size INTEGER NOT NULL, opened_mask INTEGER NOT NULL DEFAULT 0, "
              + "grand_prize_mask INTEGER NOT NULL DEFAULT 0, reset_count INTEGER NOT NULL DEFAULT 0, "
              + "max_reset_count INTEGER NOT NULL DEFAULT 3, cell_rewards_json TEXT NOT NULL, "
              + "updated_at INTEGER NOT NULL, PRIMARY KEY (character_id, event_id))");
      stmt.execute(
          "CREATE TABLE IF NOT EXISTS " + TABLE_LEDGER + " ("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, "
              + "event_id TEXT NOT NULL, reset_count INTEGER NOT NULL, cell_index INTEGER NOT NULL, "
              + "reward_level INTEGER NOT NULL, item_id TEXT NOT NULL, "
              + "item_stack_count INTEGER NOT NULL, grant_mode TEXT NOT NULL, created_at INTEGER NOT NULL)");
    }
  }

  /** 0xE93B GetGachaBoard: read-only board query; never mutates the database. */
  public static void handleGetBoard(
      P12WaveStateDao stateDao, int characterId, Packet packet, Map<String, Object> overrides) {
    EventRequest req = P12GachaBoardCodec.parseEventRequest(packet.body());
    if (!req.valid()
        || !P12EventConfigStore.isEventActive(stateDao, eventConfigKey(req.eventId()))) {
      overrides.put("Result", ERR_INVALID_REQUEST);
      overrides.put("GachaBoardResetCount", 0);
      return;
    }
    BoardState state = queryBoardReadOnly(stateDao, characterId, req.eventId());
    overrides.put("Result", ERR_OK);
    overrides.put("GachaBoardResetCount", state.resetCount());
    if (!req.emptyBody()) {
      overrides.put("Cells", P12GachaBoardCodec.encodeCellsPayload(state));
      overrides.put("RewardInfos", P12GachaBoardCodec.encodeRewardInfosPayload(state));
    }
  }

  /** Read-only snapshot lookup for 0xE93B and tests. */
  public static BoardState queryBoardReadOnly(
      P12WaveStateDao stateDao, int characterId, String eventId) {
    try (Connection conn = stateDao.database().open()) {
      if (TradeModels.tableExists(conn, TABLE_BOARD)) {
        BoardState stored = loadBoard(conn, characterId, eventId);
        if (stored != null) {
          return stored;
        }
      }
      return P12GachaBoardCodec.buildDefaultPreviewBoard(characterId, eventId);
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to read gacha board state", failure);
    }
  }

  /** 0x8001 PickGachaBoard: atomically opens one unopened cell, deducts cost, and grants reward. */
  public static void handlePickCell(
      P12WaveStateDao stateDao, int characterId, Packet packet, Map<String, Object> overrides) {
    PickRequest req = P12GachaBoardCodec.parsePickRequest(packet.body());
    if (!req.valid()
        || !P12EventConfigStore.isEventActive(stateDao, eventConfigKey(req.eventId()))) {
      rejectPick(overrides, ERR_INVALID_REQUEST);
      return;
    }
    ensureSchema(stateDao);
    int[] rejection = {ERR_OK};
    try {
      PickOutcome outcome = stateDao.runAtomic(true, conn ->
          pickCellInTx(conn, characterId, req.eventId(), req.requestedIndex(), rejection));
      CellEntry opened = outcome.cell();
      overrides.put("Result", ERR_OK);
      overrides.put("Index", opened.index());
      overrides.put("RewardLevel", opened.rewardLevel());
      overrides.put("IsOpened", true);
      overrides.put("ItemId", opened.itemId());
      overrides.put("ItemStackCount", opened.stackCount());
      P12EventRewardBridge.markInventorySync(overrides, outcome.syncedSlots());
    } catch (BusinessRejectionException rejected) {
      int code = rejection[0] != ERR_OK ? rejection[0] : ERR_INVALID_REQUEST;
      rejectPick(overrides, code);
    }
  }

  /** 0x5F92 ResetGachaBoard: atomically validates reset eligibility and limit, then resets board. */
  public static void handleResetBoard(
      P12WaveStateDao stateDao, int characterId, Packet packet, Map<String, Object> overrides) {
    EventRequest req = P12GachaBoardCodec.parseEventRequest(packet.body());
    if (!req.valid()
        || !P12EventConfigStore.isEventActive(stateDao, eventConfigKey(req.eventId()))) {
      overrides.put("Result", ERR_INVALID_REQUEST);
      overrides.put("GachaBoardResetCount", 0);
      return;
    }
    ensureSchema(stateDao);
    int[] rejection = {ERR_OK, 0};
    try {
      BoardState fresh = stateDao.runAtomic(true, conn ->
          resetBoardInTx(conn, characterId, req.eventId(), rejection));
      overrides.put("Result", ERR_OK);
      overrides.put("GachaBoardResetCount", fresh.resetCount());
      overrides.put("Cells", P12GachaBoardCodec.encodeCellsPayload(fresh));
      overrides.put("RewardInfos", P12GachaBoardCodec.encodeRewardInfosPayload(fresh));
    } catch (BusinessRejectionException rejected) {
      int code = rejection[0] != ERR_OK ? rejection[0] : ERR_RESET_CONDITION_NOT_MET;
      overrides.put("Result", code);
      overrides.put("GachaBoardResetCount", rejection[1]);
    }
  }

  private static PickOutcome pickCellInTx(
      Connection conn, int characterId, String eventId, int requestedIndex, int[] rejection)
      throws SQLException {
    long now = P12EventConfigStore.monotonicNowMillis(System.currentTimeMillis());
    requireActiveEventInTx(conn, eventId, now, rejection);
    if (!hasFullInventoryTable(conn)) {
      throw new BusinessRejectionException("character inventory table missing");
    }
    BoardState board = loadOrCreateBoardInTx(conn, characterId, eventId, now);
    int fullMask = P12GachaBoardCodec.fullMaskFor(board.boardSize());
    if ((board.openedMask() & fullMask) == fullMask) {
      rejection[0] = ERR_BOARD_FULL;
      throw new BusinessRejectionException("gacha board already full");
    }
    int chosenIndex = selectUnopenedIndex(board, requestedIndex, rejection);
    CellEntry cell = board.cells().get(chosenIndex);
    List<InventorySlotSync> synced = new ArrayList<>();
    synced.addAll(deductTicketInTx(conn, characterId, rejection));
    int nextMask = board.openedMask() | (1 << chosenIndex);
    updateOpenedMaskInTx(conn, characterId, eventId, nextMask, now);
    String grantMode = grantRewardInTx(conn, characterId, cell, rejection, synced);
    recordRewardLedgerInTx(conn, characterId, eventId, board.resetCount(), cell, grantMode, now, rejection);
    return new PickOutcome(cell, synced);
  }

  private static BoardState resetBoardInTx(
      Connection conn, int characterId, String eventId, int[] rejection) throws SQLException {
    long now = P12EventConfigStore.monotonicNowMillis(System.currentTimeMillis());
    requireActiveEventInTx(conn, eventId, now, rejection);
    BoardState existing = requireResettableBoardInTx(conn, characterId, eventId, rejection);
    return commitResetBoardInTx(conn, existing, now);
  }

  static BoardState requireResettableBoardInTx(
      Connection conn, int characterId, String eventId, int[] rejection) throws SQLException {
    BoardState existing = loadBoard(conn, characterId, eventId);
    if (existing == null) {
      setRejection(rejection, 0, ERR_RESET_CONDITION_NOT_MET);
      setRejection(rejection, 1, 0);
      throw new BusinessRejectionException("no board state to reset");
    }
    setRejection(rejection, 1, existing.resetCount());
    if (existing.maxResetCount() <= 0 || existing.resetCount() >= existing.maxResetCount()) {
      setRejection(rejection, 0, ERR_RESET_LIMIT_REACHED);
      throw new BusinessRejectionException("gacha board reset limit reached");
    }
    if (!canReset(existing)) {
      setRejection(rejection, 0, ERR_RESET_CONDITION_NOT_MET);
      throw new BusinessRejectionException("reset condition not met");
    }
    return existing;
  }

  static BoardState commitResetBoardInTx(
      Connection conn, BoardState existing, long nowMillis) throws SQLException {
    int nextReset = existing.resetCount() + 1;
    BoardState fresh = P12GachaBoardCodec.buildShuffledBoard(
        existing.characterId(),
        existing.eventId(),
        existing.boardSize(),
        nextReset,
        existing.maxResetCount());
    saveBoardInTx(conn, fresh, nowMillis);
    return fresh;
  }

  private static void setRejection(int[] rejection, int index, int value) {
    if (rejection != null && index < rejection.length) {
      rejection[index] = value;
    }
  }

  private static void requireActiveEventInTx(
      Connection conn, String eventId, long nowMillis, int[] rejection) throws SQLException {
    if (!P12EventConfigStore.isEventActiveInTx(conn, eventConfigKey(eventId), nowMillis)) {
      rejection[0] = ERR_INVALID_REQUEST;
      throw new BusinessRejectionException("inactive gacha event: " + eventId);
    }
  }

  private static boolean canReset(BoardState board) {
    int fullMask = P12GachaBoardCodec.fullMaskFor(board.boardSize());
    boolean allOpened = (board.openedMask() & fullMask) == fullMask;
    boolean grandPrizeOpened =
        board.grandPrizeMask() != 0
            && (board.openedMask() & board.grandPrizeMask()) == board.grandPrizeMask();
    return allOpened || grandPrizeOpened;
  }

  private static int selectUnopenedIndex(BoardState board, int requestedIndex, int[] rejection) {
    if (requestedIndex >= 0) {
      if (requestedIndex >= board.boardSize()) {
        rejection[0] = ERR_INVALID_REQUEST;
        throw new BusinessRejectionException("cell index out of range");
      }
      if ((board.openedMask() & (1 << requestedIndex)) != 0) {
        rejection[0] = ERR_CELL_ALREADY_OPENED;
        throw new BusinessRejectionException("cell already opened");
      }
      return requestedIndex;
    }
    List<Integer> unopened = new ArrayList<>(board.boardSize());
    for (int i = 0; i < board.boardSize(); i++) {
      if ((board.openedMask() & (1 << i)) == 0) {
        unopened.add(i);
      }
    }
    return unopened.get(ThreadLocalRandom.current().nextInt(unopened.size()));
  }

  private static List<InventorySlotSync> deductTicketInTx(
      Connection conn, int characterId, int[] rejection) {
    try {
      if (RewardInventory.count(conn, characterId, COST_ITEM_ID) < 1L) {
        rejection[0] = ERR_INSUFFICIENT_COST_ITEM;
        throw new BusinessRejectionException("insufficient gacha board ticket");
      }
      return P12EventRewardBridge.toRemovedSlots(
          RewardInventory.remove(conn, characterId, COST_ITEM_ID, 1));
    } catch (BusinessRejectionException rejected) {
      throw rejected;
    } catch (Exception failure) {
      rejection[0] = ERR_INSUFFICIENT_COST_ITEM;
      throw new BusinessRejectionException("ticket deduction failed: " + failure.getMessage());
    }
  }

  private static String grantRewardInTx(
      Connection conn, int characterId, CellEntry cell,
      int[] rejection, List<InventorySlotSync> synced) {
    try {
      if (hasItemDefinition(conn, cell.itemId())) {
        synced.addAll(P12EventRewardBridge.toAcquiredSlots(
            RewardInventory.give(conn, characterId, cell.itemId(), cell.stackCount())));
        return "REWARD_INVENTORY";
      }
      StockInventoryTransactions.GrantedItem granted =
          StockInventoryTransactions.grantInventoryItemWithSlotInTx(
              conn, characterId, cell.itemId(), cell.rewardLevel(),
              P12GachaBoardCodec.gradeForLevel(cell.rewardLevel()), cell.stackCount());
      synced.add(new InventorySlotSync(granted.tab(), granted.slot(), cell.stackCount()));
      return "STOCK_INVENTORY";
    } catch (RewardInventory.Full full) {
      rejection[0] = ERR_INVENTORY_FULL;
      throw new BusinessRejectionException("inventory full");
    } catch (BusinessRejectionException rejected) {
      rejection[0] = ERR_INVENTORY_FULL;
      throw rejected;
    } catch (Exception failure) {
      rejection[0] = ERR_REWARD_GRANT_FAILED;
      throw new BusinessRejectionException("reward grant failed: " + failure.getMessage());
    }
  }

  private static void recordRewardLedgerInTx(
      Connection conn,
      int characterId,
      String eventId,
      int resetCount,
      CellEntry cell,
      String grantMode,
      long now,
      int[] rejection) {
    String sql =
        "INSERT INTO " + TABLE_LEDGER
            + " (character_id, event_id, reset_count, cell_index, reward_level,"
            + " item_id, item_stack_count, grant_mode, created_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)";
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setInt(1, characterId);
      stmt.setString(2, eventId);
      stmt.setInt(3, resetCount);
      stmt.setInt(4, cell.index());
      stmt.setInt(5, cell.rewardLevel());
      stmt.setString(6, cell.itemId());
      stmt.setInt(7, cell.stackCount());
      stmt.setString(8, grantMode);
      stmt.setLong(9, now);
      stmt.executeUpdate();
    } catch (SQLException failure) {
      rejection[0] = ERR_REWARD_GRANT_FAILED;
      throw new BusinessRejectionException("reward ledger write failed: " + failure.getMessage());
    }
  }

  private static BoardState loadOrCreateBoardInTx(
      Connection conn, int characterId, String eventId, long now) throws SQLException {
    BoardState existing = loadBoard(conn, characterId, eventId);
    if (existing != null) {
      return existing;
    }
    BoardState created = P12GachaBoardCodec.buildShuffledBoard(
        characterId, eventId, DEFAULT_BOARD_SIZE, 0, DEFAULT_MAX_RESET_COUNT);
    saveBoardInTx(conn, created, now);
    return created;
  }

  private static BoardState loadBoard(Connection conn, int characterId, String eventId)
      throws SQLException {
    String sql =
        "SELECT board_size, opened_mask, grand_prize_mask, reset_count, max_reset_count, cell_rewards_json "
            + "FROM " + TABLE_BOARD + " WHERE character_id = ? AND event_id = ?";
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setInt(1, characterId);
      stmt.setString(2, eventId);
      try (ResultSet rs = stmt.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        int size = rs.getInt(1);
        List<CellEntry> cells = P12GachaBoardCodec.parseCellsJson(rs.getString(6), size);
        return new BoardState(
            characterId, eventId, size, rs.getInt(2), rs.getInt(3), rs.getInt(4), rs.getInt(5), cells);
      }
    }
  }

  private static void saveBoardInTx(Connection conn, BoardState board, long now) throws SQLException {
    String sql =
        "INSERT INTO " + TABLE_BOARD
            + " (character_id, event_id, board_size, opened_mask, grand_prize_mask,"
            + " reset_count, max_reset_count, cell_rewards_json, updated_at) "
            + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?) "
            + "ON CONFLICT(character_id, event_id) DO UPDATE SET "
            + "board_size = excluded.board_size, opened_mask = excluded.opened_mask, "
            + "grand_prize_mask = excluded.grand_prize_mask, reset_count = excluded.reset_count, "
            + "max_reset_count = excluded.max_reset_count, cell_rewards_json = excluded.cell_rewards_json, "
            + "updated_at = excluded.updated_at";
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setInt(1, board.characterId());
      stmt.setString(2, board.eventId());
      stmt.setInt(3, board.boardSize());
      stmt.setInt(4, board.openedMask());
      stmt.setInt(5, board.grandPrizeMask());
      stmt.setInt(6, board.resetCount());
      stmt.setInt(7, board.maxResetCount());
      stmt.setString(8, P12GachaBoardCodec.encodeCellsJson(board.cells()));
      stmt.setLong(9, now);
      stmt.executeUpdate();
    }
  }

  private static void updateOpenedMaskInTx(
      Connection conn, int characterId, String eventId, int openedMask, long now) throws SQLException {
    String sql =
        "UPDATE " + TABLE_BOARD + " SET opened_mask = ?, updated_at = ? "
            + "WHERE character_id = ? AND event_id = ?";
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setInt(1, openedMask);
      stmt.setLong(2, now);
      stmt.setInt(3, characterId);
      stmt.setString(4, eventId);
      stmt.executeUpdate();
    }
  }

  private static void rejectPick(Map<String, Object> overrides, int code) {
    overrides.put("Result", code);
    overrides.put("Index", 0);
    overrides.put("RewardLevel", 0);
    overrides.put("IsOpened", false);
    overrides.put("ItemId", "");
    overrides.put("ItemStackCount", 0);
  }

  private static boolean hasFullInventoryTable(Connection conn) throws SQLException {
    return TradeModels.tableExists(conn, "character_inventory")
        && StockLedgerRows.hasColumn(conn, "character_inventory", "slot_index")
        && StockLedgerRows.hasColumn(conn, "character_inventory", "equipped");
  }

  private static boolean hasItemDefinition(Connection conn, String itemId) throws SQLException {
    if (!TradeModels.tableExists(conn, "ItemInfo")
        || !TradeModels.tableExists(conn, "inventory_tab_map")
        || !TradeModels.tableExists(conn, "game_character")
        || !TradeModels.tableExists(conn, "character_inventory_expansion")
        || !TradeModels.tableExists(conn, "InventoryExtendLevelInfo")) {
      return false;
    }
    String sql =
        "SELECT 1 FROM ItemInfo i JOIN inventory_tab_map m ON m.code = i.InventoryTab "
            + "AND m.code <> 'PENDING' WHERE i.Id = ? LIMIT 1";
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setString(1, itemId);
      try (ResultSet rs = stmt.executeQuery()) {
        return rs.next();
      }
    }
  }
}
