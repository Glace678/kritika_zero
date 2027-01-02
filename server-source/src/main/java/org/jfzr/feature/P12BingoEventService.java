/* 【模块职责】管理 5x5 宾果活动协议编解码、25 格去重抽取、12 条连线单次发奖与重置流程。
 * 【上游入口与下游输出】P12EventSessionService 委派 0xF722/0x1A4A/0x06B3/0x20C3；经 P12BingoBoardStore 持久化。
 * 【线程模型与不变量】DDL 由 ensureSchema 独立提交；查询纯只读；所有变更在 runAtomic(true) 内原子提交或回滚。
 * 【安全修改指南（供人类与轻量 AI 阅读）】调整线位掩码或包体字段后运行 P12BingoEventRegression 与 P12AllWavesRegression。
 */

package org.jfzr.feature;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.LongSupplier;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.feature.P12StockSaveBridge.InventorySlotSync;
import org.jfzr.protocol.P12BinaryWireCodec.ContainerPayload;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;

/**
 * Dedicated 5x5 Bingo event service backed by the isolated {@code p12_bingo_board} SQLite table.
 */
public final class P12BingoEventService {
  public static final String DEFAULT_EVENT_ID = "BINGO_DEFAULT";
  public static final String EVENT_CONFIG_KEY_PREFIX = P12BingoBoardStore.EVENT_CONFIG_KEY_PREFIX;
  public static final String NORMAL_TICKET_ITEM_ID = P12BingoBoardStore.NORMAL_TICKET_ITEM_ID;
  public static final String SELECT_TICKET_ITEM_ID = P12BingoBoardStore.SELECT_TICKET_ITEM_ID;
  public static final String DEFAULT_REWARD_ITEM_ID = P12EventRewardSupport.DEFAULT_REWARD_ITEM;
  public static final int AUTO_SELECT = -1;
  public static final int CELL_COUNT = 25;
  public static final int LINE_COUNT = 12;
  public static final int FULL_BOARD_MASK = (1 << CELL_COUNT) - 1;
  public static final int ALL_LINES_MASK = (1 << LINE_COUNT) - 1;
  public static final int MAX_RESET_COUNT = 20;

  static final int[] LINE_MASKS = {
    // 5 rows
    0x000001F, 0x00003E0, 0x0007C00, 0x00F8000, 0x1F00000,
    // 5 columns
    0x0108421, 0x0210842, 0x0421084, 0x0842108, 0x1084210,
    // 2 diagonals (main: 0,6,12,18,24; anti: 4,8,12,16,20)
    0x1041041, 0x0111110
  };

  private P12BingoEventService() {}

  public record BoardState(
      int characterId, String eventId, int boardNumber, int openedMask,
      int claimedLineMask, int stackRewardMask, int resetCount) {}

  public record RewardGrant(String itemId, int quantity) {}

  private record ItemUseRequest(
      String eventId, int boardNumber, int tabIndex, int slotIndex, int selectedNumber) {}

  private record DrawOutcome(
      int chosenCell, int openedMask, int claimedLineMask, List<InventorySlotSync> syncedSlots) {}

  /** Idempotently commits bingo DDL outside any rollbackable business transaction. */
  public static void ensureSchema(Database database) {
    P12BingoBoardStore.ensureSchema(database);
  }

  /** Returns the namespaced {@code p12_event_config} key for a bingo event ID. */
  public static String eventConfigKey(String eventId) {
    return P12BingoBoardStore.eventConfigKey(eventId);
  }

  /** Controlled registration entry for enabling/configuring a bingo event window. */
  public static void registerEventWindow(
      P12WaveStateDao stateDao, String eventId, boolean enabled,
      long startAtMillis, long endAtMillis) {
    P12BingoBoardStore.registerEventWindow(stateDao, eventId, enabled, startAtMillis, endAtMillis);
  }

  /** Resolves the default real ItemInfo reward and ascending quantity for a stack threshold. */
  public static RewardGrant resolveStackReward(int threshold) {
    return P12BingoBoardStore.defaultStackReward(threshold);
  }

  /** Configures a per-event/per-threshold override for 0x20C3 bingo stack rewards. */
  public static void configureStackReward(
      P12WaveStateDao stateDao, String eventId, int threshold, String itemId, int quantity) {
    P12BingoBoardStore.configureStackReward(stateDao, eventId, threshold, itemId, quantity);
  }

  static void setClockForTesting(LongSupplier clock) {
    P12BingoBoardStore.setClockForTesting(clock);
  }

  /** Computes the 12-bit completed line mask for a 25-bit opened board mask. */
  public static int computeCompletedLines(int openedMask) {
    int completed = 0;
    for (int line = 0; line < LINE_MASKS.length; line++) {
      if ((openedMask & LINE_MASKS[line]) == LINE_MASKS[line]) {
        completed |= (1 << line);
      }
    }
    return completed;
  }

  public static boolean handle(
      P12WaveStateDao stateDao, int characterId, int opcode, byte[] body, Map<String, Object> overrides) {
    ensureSchema(stateDao.database());
    if (opcode == P12EventSessionService.OP_BINGO_DATA) {
      handleBingoData(stateDao, characterId, body, overrides);
      return true;
    }
    if (opcode == P12EventSessionService.OP_EVENT_BINGO_USE) {
      handleBingoItemUse(stateDao, characterId, body, overrides);
      return true;
    }
    if (opcode == P12EventSessionService.OP_EVENT_RESET_BOARD) {
      handleResetBoard(stateDao, characterId, body, overrides);
      return true;
    }
    if (opcode == P12EventSessionService.OP_EVENT_BINGO_STACK_REWARD) {
      handleStackReward(stateDao, characterId, body, overrides);
      return true;
    }
    return false;
  }

  /** Read-only query (0xF722): never writes or mutates any counter or board row. */
  private static void handleBingoData(
      P12WaveStateDao stateDao, int characterId, byte[] body, Map<String, Object> overrides) {
    boolean emptyProbe = body == null || body.length == 0;
    String eventId = emptyProbe ? DEFAULT_EVENT_ID : parseSingleEventId(body);
    P12BingoBoardStore.requireActiveEvent(
        stateDao, eventId, P12BingoBoardStore.currentEffectiveMillis());
    BoardState board = P12BingoBoardStore.loadBoardReadOnly(stateDao.database(), characterId, eventId);
    overrides.put("Result", 0);
    overrides.put("EventId", board.eventId());
    overrides.put("StackBingoCount", Integer.bitCount(board.claimedLineMask()));
    if (emptyProbe) {
      return;
    }
    overrides.put("BoardNumber", encodeSingleU32Array(board.boardNumber()));
    overrides.put("UseCheck", encodeMaskAsBoolArray(board.openedMask(), CELL_COUNT));
    overrides.put("BingoState", encodeMaskAsBoolArray(board.claimedLineMask(), LINE_COUNT));
    overrides.put("RewardedBingoCount", encodeStackRewardsArray(board.stackRewardMask()));
  }

  private static void handleBingoItemUse(
      P12WaveStateDao stateDao, int characterId, byte[] body, Map<String, Object> overrides) {
    ItemUseRequest req = parseItemUseRequest(body);
    long nowMillis = P12BingoBoardStore.currentEffectiveMillis();
    P12BingoBoardStore.requireActiveEvent(stateDao, req.eventId(), nowMillis);
    DrawOutcome outcome =
        stateDao.runAtomic(
            true, connection -> executeDrawInTx(connection, characterId, req, nowMillis));
    overrides.put("Result", 0);
    overrides.put("TabIndex", req.tabIndex());
    overrides.put("SlotIndex", req.slotIndex());
    overrides.put("SelectedNumber", outcome.chosenCell());
    overrides.put("UseCheck", encodeMaskAsBoolArray(outcome.openedMask(), CELL_COUNT));
    overrides.put("BingoState", encodeMaskAsBoolArray(outcome.claimedLineMask(), LINE_COUNT));
    overrides.put("BingoStackCount", Integer.bitCount(outcome.claimedLineMask()));
    P12EventRewardBridge.markInventorySync(overrides, outcome.syncedSlots());
  }

  private static DrawOutcome executeDrawInTx(
      Connection connection, int characterId, ItemUseRequest req, long nowMillis)
      throws SQLException {
    P12BingoBoardStore.requireActiveEventInTx(connection, req.eventId(), nowMillis);
    BoardState current = P12BingoBoardStore.loadBoardInTx(connection, characterId, req.eventId());
    if (req.boardNumber() > 0 && req.boardNumber() != current.boardNumber()) {
      throw new BusinessRejectionException("Stale bingo board number");
    }
    if (!P12BingoBoardStore.hasStockInventory(connection)) {
      throw new BusinessRejectionException("character inventory table missing");
    }
    boolean clientSelected = req.selectedNumber() != AUTO_SELECT;
    int chosenCell = resolveTargetCell(current, req.selectedNumber(), clientSelected);
    List<InventorySlotSync> synced = new ArrayList<>();
    synced.add(P12BingoBoardStore.consumeBingoTicketInTx(
        connection, characterId, req.tabIndex(), req.slotIndex(), clientSelected));
    int nextOpened = current.openedMask() | (1 << chosenCell);
    int newLines = computeCompletedLines(nextOpened) & ~current.claimedLineMask();
    int nextClaimed = current.claimedLineMask() | newLines;
    BoardState updated = new BoardState(
        characterId, current.eventId(), current.boardNumber(),
        nextOpened, nextClaimed, current.stackRewardMask(), current.resetCount());
    P12BingoBoardStore.upsertBoardInTx(connection, updated, nowMillis);
    grantNewLineRewardsInTx(
        connection, characterId, current.eventId(), current.boardNumber(),
        newLines, nowMillis, synced);
    return new DrawOutcome(chosenCell, nextOpened, nextClaimed, synced);
  }

  private static void handleStackReward(
      P12WaveStateDao stateDao, int characterId, byte[] body, Map<String, Object> overrides) {
    if (body == null || body.length == 0) {
      throw new BusinessRejectionException("Empty bingo stack reward request");
    }
    PacketReader reader = new PacketReader(body);
    String eventId = readValidEventId(reader);
    if (reader.remaining() != 4) {
      throw new BusinessRejectionException("Invalid bingo stack reward payload");
    }
    int threshold = (int) reader.u32();
    if (threshold < 1 || threshold > LINE_COUNT) {
      throw new BusinessRejectionException("Invalid bingo stack reward threshold: " + threshold);
    }
    long nowMillis = P12BingoBoardStore.currentEffectiveMillis();
    P12BingoBoardStore.requireActiveEvent(stateDao, eventId, nowMillis);
    List<InventorySlotSync> syncedSlots = stateDao.runAtomic(
        true, connection -> claimStackRewardInTx(connection, characterId, eventId, threshold, nowMillis));
    P12EventRewardBridge.markInventorySync(overrides, syncedSlots);
  }

  private static List<InventorySlotSync> claimStackRewardInTx(
      Connection connection, int characterId, String eventId, int threshold, long nowMillis)
      throws SQLException {
    P12BingoBoardStore.requireActiveEventInTx(connection, eventId, nowMillis);
    BoardState board = P12BingoBoardStore.loadExistingBoardInTx(connection, characterId, eventId);
    if (board == null || Integer.bitCount(board.claimedLineMask()) < threshold) {
      throw new BusinessRejectionException("Completed bingo lines below threshold");
    }
    int bit = 1 << (threshold - 1);
    if ((board.stackRewardMask() & bit) != 0) {
      throw new BusinessRejectionException("Bingo stack reward already claimed");
    }
    String updateSql =
        "UPDATE p12_bingo_board SET stack_reward_mask = stack_reward_mask | ?, updated_at = ? "
            + "WHERE character_id = ? AND event_id = ? AND (stack_reward_mask & ?) = 0";
    try (PreparedStatement statement = connection.prepareStatement(updateSql)) {
      statement.setInt(1, bit);
      statement.setLong(2, nowMillis);
      statement.setInt(3, characterId);
      statement.setString(4, eventId);
      statement.setInt(5, bit);
      if (statement.executeUpdate() != 1) {
        throw new BusinessRejectionException("Concurrent stack reward claim rejected");
      }
    }
    RewardGrant reward = P12BingoBoardStore.resolveStackRewardInTx(connection, eventId, threshold);
    P12BingoBoardStore.recordRewardLedgerInTx(
        connection, characterId, eventId, board.boardNumber(),
        "stack:" + threshold, reward.itemId(), reward.quantity(), nowMillis);
    return P12EventRewardBridge.grantRewardItemInTx(
        connection, characterId, reward.itemId(), reward.quantity(),
        null, "Inventory full for bingo stack reward");
  }

  private static void handleResetBoard(
      P12WaveStateDao stateDao, int characterId, byte[] body, Map<String, Object> overrides) {
    if (body == null || body.length == 0) {
      throw new BusinessRejectionException("Empty bingo reset request");
    }
    PacketReader reader = new PacketReader(body);
    String eventId = readValidEventId(reader);
    int requestedBoard = 0;
    if (reader.remaining() == 4) {
      requestedBoard = (int) reader.u32();
    } else if (reader.remaining() != 0) {
      throw new BusinessRejectionException("Invalid bingo reset payload");
    }
    int expectedBoard = requestedBoard;
    long nowMillis = P12BingoBoardStore.currentEffectiveMillis();
    P12BingoBoardStore.requireActiveEvent(stateDao, eventId, nowMillis);
    int nextBoardNumber =
        stateDao.runAtomic(
            true, connection -> resetBoardInTx(connection, characterId, eventId, expectedBoard, nowMillis));
    overrides.put("Result", 0);
    overrides.put("BoardNumber", nextBoardNumber);
  }

  private static int resetBoardInTx(
      Connection connection, int characterId, String eventId, int expectedBoard, long nowMillis)
      throws SQLException {
    P12BingoBoardStore.requireActiveEventInTx(connection, eventId, nowMillis);
    BoardState board = P12BingoBoardStore.loadExistingBoardInTx(connection, characterId, eventId);
    if (board == null || board.claimedLineMask() == 0) {
      throw new BusinessRejectionException("Bingo board is not eligible for reset");
    }
    if (expectedBoard > 0 && expectedBoard != board.boardNumber()) {
      throw new BusinessRejectionException("Stale bingo board number on reset");
    }
    if (board.resetCount() >= MAX_RESET_COUNT) {
      throw new BusinessRejectionException("Bingo board reset limit reached");
    }
    int nextBoard = board.boardNumber() + 1;
    int nextResetCount = board.resetCount() + 1;
    String sql =
        "UPDATE p12_bingo_board SET board_number = ?, opened_mask = 0, claimed_line_mask = 0, "
            + "stack_reward_mask = 0, reset_count = ?, updated_at = ? "
            + "WHERE character_id = ? AND event_id = ? AND board_number = ?";
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setInt(1, nextBoard);
      statement.setInt(2, nextResetCount);
      statement.setLong(3, nowMillis);
      statement.setInt(4, characterId);
      statement.setString(5, eventId);
      statement.setInt(6, board.boardNumber());
      if (statement.executeUpdate() != 1) {
        throw new BusinessRejectionException("Concurrent bingo board reset rejected");
      }
    }
    return nextBoard;
  }

  private static int resolveTargetCell(
      BoardState board, int selectedNumber, boolean allowClientSelection) {
    int openedMask = board.openedMask() & FULL_BOARD_MASK;
    if (openedMask == FULL_BOARD_MASK) {
      throw new BusinessRejectionException("Bingo board is already complete");
    }
    if (selectedNumber == AUTO_SELECT) {
      return selectUnopenedCell(openedMask);
    }
    if (!allowClientSelection) {
      throw new BusinessRejectionException("Client-selected bingo cell requires select ticket");
    }
    if (selectedNumber < 0 || selectedNumber >= CELL_COUNT) {
      throw new BusinessRejectionException("Bingo cell index out of range: " + selectedNumber);
    }
    if ((openedMask & (1 << selectedNumber)) != 0) {
      throw new BusinessRejectionException("Bingo cell already opened: " + selectedNumber);
    }
    return selectedNumber;
  }

  private static int selectUnopenedCell(int openedMask) {
    int unopenedCount = CELL_COUNT - Integer.bitCount(openedMask);
    int targetOrdinal = ThreadLocalRandom.current().nextInt(unopenedCount);
    int seen = 0;
    for (int cell = 0; cell < CELL_COUNT; cell++) {
      if ((openedMask & (1 << cell)) != 0) {
        continue;
      }
      if (seen == targetOrdinal) {
        return cell;
      }
      seen++;
    }
    throw new BusinessRejectionException("No unopened bingo cell available");
  }

  private static void grantNewLineRewardsInTx(
      Connection connection,
      int characterId,
      String eventId,
      int boardNumber,
      int newLinesMask,
      long nowMillis,
      List<InventorySlotSync> synced)
      throws SQLException {
    if (newLinesMask == 0) {
      return;
    }
    for (int line = 0; line < LINE_COUNT; line++) {
      if ((newLinesMask & (1 << line)) == 0) {
        continue;
      }
      RewardGrant reward = P12BingoBoardStore.resolveLineRewardInTx(connection, eventId, line);
      P12BingoBoardStore.recordRewardLedgerInTx(
          connection, characterId, eventId, boardNumber,
          "line:" + line, reward.itemId(), reward.quantity(), nowMillis);
      synced.addAll(
          P12BingoBoardStore.grantRewardItemInTx(
              connection, characterId, reward.itemId(), reward.quantity(), 1000L + line));
    }
  }

  private static String parseSingleEventId(byte[] body) {
    PacketReader reader = new PacketReader(body);
    String eventId = readValidEventId(reader);
    if (reader.remaining() != 0) {
      throw new BusinessRejectionException("Unexpected trailing bytes in RequestBingoData");
    }
    return eventId;
  }

  private static ItemUseRequest parseItemUseRequest(byte[] body) {
    if (body == null || body.length == 0) {
      throw new BusinessRejectionException("Empty bingo item use request");
    }
    PacketReader reader = new PacketReader(body);
    String eventId = readValidEventId(reader);
    if (reader.remaining() != 14) {
      throw new BusinessRejectionException("Invalid bingo item use payload length");
    }
    int boardNumber = (int) reader.u32();
    int tabIndex = (int) reader.u32();
    int slotIndex = (short) reader.u16();
    int selectedNumber = (int) reader.u32();
    if (boardNumber < 0 || tabIndex < 0 || slotIndex < 0) {
      throw new BusinessRejectionException("Negative bingo item use coordinate");
    }
    return new ItemUseRequest(eventId, boardNumber, tabIndex, slotIndex, selectedNumber);
  }

  private static String readValidEventId(PacketReader reader) {
    if (reader.remaining() < 2) {
      throw new BusinessRejectionException("Missing bingo EventId");
    }
    int codeUnits = reader.u16();
    if (codeUnits < 2 || codeUnits > 128 || reader.remaining() < codeUnits * 2) {
      throw new BusinessRejectionException("Invalid bingo EventId length");
    }
    byte[] raw = reader.bytes((codeUnits - 1) * 2);
    if (reader.u16() != 0) {
      throw new BusinessRejectionException("Unterminated bingo EventId");
    }
    try {
      String text = StandardCharsets.UTF_16LE.newDecoder().decode(ByteBuffer.wrap(raw)).toString();
      if (text.isBlank()
          || !text.equals(text.strip())
          || text.indexOf(0) >= 0
          || text.chars().anyMatch(Character::isISOControl)) {
        throw new BusinessRejectionException("Malformed bingo EventId");
      }
      return text;
    } catch (CharacterCodingException malformed) {
      throw new BusinessRejectionException("Invalid UTF-16 bingo EventId");
    }
  }

  private static ContainerPayload encodeSingleU32Array(int value) {
    return ContainerPayload.arrayOf(List.of(new PacketWriter().u32(value).toByteArray()), 0);
  }

  private static ContainerPayload encodeMaskAsBoolArray(int mask, int count) {
    List<byte[]> items = new ArrayList<>(count);
    for (int index = 0; index < count; index++) {
      items.add(new byte[] {(byte) (((mask >>> index) & 1) != 0 ? 1 : 0)});
    }
    return ContainerPayload.arrayOf(items, 0);
  }

  private static ContainerPayload encodeStackRewardsArray(int stackRewardMask) {
    List<byte[]> items = new ArrayList<>();
    for (int index = 0; index < LINE_COUNT; index++) {
      if ((stackRewardMask & (1 << index)) != 0) {
        items.add(new PacketWriter().u32(index + 1).toByteArray());
      }
    }
    return ContainerPayload.arrayOf(items, 0);
  }
}
