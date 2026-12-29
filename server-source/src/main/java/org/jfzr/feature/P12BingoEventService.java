/* 【模块职责】维护 5x5 宾果活动棋盘位图、12 条连线单次发奖、累计奖励与清盘重置。
 * 【上游入口与下游输出】P12EventSessionService 派发 0xF722/0x1A4A/0x06B3/0x20C3；委派 P12BingoBoardStore 落库。
 * 【线程模型与不变量】建表在独立提交的 ensureSchema 完成；只读查询零写入，抽格/发奖/重置在 runAtomic 事务内原子回滚。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改协议字段或掩码后运行 P12BingoEventRegression 与 P12AllWavesRegression。
 */

package org.jfzr.feature;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.protocol.P12BinaryWireCodec.ContainerPayload;
import org.jfzr.protocol.PacketWriter;

/**
 * Authoritative 5x5 Bingo event state machine for opcodes 0xF722, 0x1A4A, 0x06B3, and 0x20C3.
 */
public final class P12BingoEventService {
  public static final String DEFAULT_EVENT_ID = "BINGO_DEFAULT";
  public static final String LINE_REWARD_ITEM_ID = "Event_Bingo_Line_Reward";
  public static final String STACK_REWARD_ITEM_ID = "Event_Bingo_Stack_Reward";
  public static final int BOARD_CELL_COUNT = 25;
  public static final int LINE_COUNT = 12;
  public static final int FULL_BOARD_MASK = (1 << BOARD_CELL_COUNT) - 1;
  public static final int AUTO_DRAW_CELL = -1;
  public static final int MAX_BOARD_RESETS = 99;

  // 5x5 board bitmasks: 5 rows + 5 columns + 2 diagonals (bit i = row * 5 + col).
  static final int[] LINE_MASKS = {
    0x000001F, 0x00003E0, 0x0007C00, 0x00F8000, 0x1F00000,
    0x0108421, 0x0210842, 0x0421084, 0x0842108, 0x1084210,
    0x1041041, 0x0111110
  };

  private P12BingoEventService() {}

  public record BoardState(
      int boardNumber,
      int openedMask,
      int claimedLineMask,
      int stackRewardMask,
      int resetCount) {}

  private record ItemUseRequest(
      String eventId, int boardNumber, int tabIndex, int slotIndex, int selectedNumber) {}

  private record StackRewardRequest(String eventId, int targetStackCount) {}

  private record ResetBoardRequest(String eventId, int boardNumber) {}

  private record UseOutcome(int selectedCell, BoardState board) {}

  public static void ensureSchema(Database database) {
    P12BingoBoardStore.ensureSchema(database);
  }

  public static void ensureSchema(Connection connection) throws SQLException {
    P12BingoBoardStore.ensureSchema(connection);
  }

  public static BoardState loadBoard(Database database, int characterId, String eventId) {
    P12BingoBoardStore.ensureSchemaOnce(database);
    return P12BingoBoardStore.loadBoardReadOnly(database, characterId, eventId);
  }

  public static int computeCompletedLines(int openedMask) {
    int completed = 0;
    for (int index = 0; index < LINE_MASKS.length; index++) {
      if ((openedMask & LINE_MASKS[index]) == LINE_MASKS[index]) {
        completed |= (1 << index);
      }
    }
    return completed;
  }

  public static void handle(
      P12WaveStateDao stateDao,
      int characterId,
      int opcode,
      byte[] body,
      Map<String, Object> overrides) {
    if (stateDao == null || characterId <= 0) {
      throw new BusinessRejectionException("missing bingo actor or stateDao");
    }
    P12BingoBoardStore.ensureSchemaOnce(stateDao.database());
    if (opcode == P12EventSessionService.OP_BINGO_DATA) {
      handleBingoData(stateDao, characterId, body, overrides);
      return;
    }
    if (opcode == P12EventSessionService.OP_EVENT_BINGO_USE) {
      handleBingoItemUse(stateDao, characterId, body, overrides);
      return;
    }
    if (opcode == P12EventSessionService.OP_EVENT_RESET_BOARD) {
      handleResetBoard(stateDao, characterId, body, overrides);
      return;
    }
    if (opcode == P12EventSessionService.OP_EVENT_BINGO_STACK_REWARD) {
      handleStackReward(stateDao, characterId, body);
      return;
    }
    throw new BusinessRejectionException("unsupported bingo opcode: " + opcode);
  }

  private static void handleBingoData(
      P12WaveStateDao stateDao, int characterId, byte[] body, Map<String, Object> overrides) {
    boolean emptyBody = body == null || body.length == 0;
    String eventId = emptyBody ? DEFAULT_EVENT_ID : parseSingleEventId(body);
    BoardState board = P12BingoBoardStore.loadBoardReadOnly(stateDao.database(), characterId, eventId);
    overrides.put("Result", 0);
    overrides.put("EventId", eventId);
    if (board == null && emptyBody) {
      overrides.put("StackBingoCount", 0);
      return;
    }
    BoardState effective = board != null ? board : new BoardState(1, 0, 0, 0, 0);
    overrides.put("BoardNumber", encodeSingleU32Array(effective.boardNumber()));
    overrides.put("UseCheck", encodeCellFlags(effective.openedMask()));
    overrides.put("BingoState", encodeCellFlags(effective.openedMask()));
    overrides.put("StackBingoCount", Integer.bitCount(effective.claimedLineMask()));
    overrides.put("RewardedBingoCount", encodeClaimedLines(effective.claimedLineMask()));
  }

  private static void handleBingoItemUse(
      P12WaveStateDao stateDao, int characterId, byte[] body, Map<String, Object> overrides) {
    ItemUseRequest req = parseItemUseRequest(body);
    long nowMillis = System.currentTimeMillis();
    UseOutcome outcome =
        stateDao.runAtomic(
            true, connection -> applyItemUseInTx(connection, characterId, req, nowMillis));
    BoardState board = outcome.board();
    overrides.put("Result", 0);
    overrides.put("TabIndex", req.tabIndex());
    overrides.put("SlotIndex", req.slotIndex());
    overrides.put("SelectedNumber", outcome.selectedCell());
    overrides.put("UseCheck", encodeCellFlags(board.openedMask()));
    overrides.put("BingoState", encodeCellFlags(board.openedMask()));
    overrides.put("BingoStackCount", Integer.bitCount(board.claimedLineMask()));
  }

  private static UseOutcome applyItemUseInTx(
      Connection connection, int characterId, ItemUseRequest req, long nowMillis)
      throws SQLException {
    BoardState current = P12BingoBoardStore.loadBoardInTx(connection, characterId, req.eventId());
    BoardState base = current != null ? current : new BoardState(1, 0, 0, 0, 0);
    if (req.boardNumber() > 0 && req.boardNumber() != base.boardNumber()) {
      throw new BusinessRejectionException("bingo board number mismatch");
    }
    int cellIndex = resolveTargetCell(characterId, req, base);
    P12BingoBoardStore.consumeBingoTicketIfStockPresent(
        connection, characterId, req.tabIndex(), req.slotIndex());
    int nextOpenedMask = base.openedMask() | (1 << cellIndex);
    int completedLines = computeCompletedLines(nextOpenedMask);
    int newLines = completedLines & ~base.claimedLineMask();
    int nextClaimedMask = base.claimedLineMask() | newLines;
    BoardState updated =
        new BoardState(
            base.boardNumber(), nextOpenedMask, nextClaimedMask, base.stackRewardMask(), base.resetCount());
    P12BingoBoardStore.upsertBoardInTx(connection, characterId, req.eventId(), updated, nowMillis);
    if (newLines != 0) {
      grantNewLineRewardsInTx(
          connection, characterId, req.eventId(), updated.boardNumber(), newLines, nowMillis);
    }
    return new UseOutcome(cellIndex, updated);
  }

  private static int resolveTargetCell(int characterId, ItemUseRequest req, BoardState base) {
    int openedMask = base.openedMask();
    if ((openedMask & FULL_BOARD_MASK) == FULL_BOARD_MASK) {
      throw new BusinessRejectionException("bingo board is already complete");
    }
    if (req.selectedNumber() == AUTO_DRAW_CELL) {
      return pickUnopenedCell(characterId, req.eventId(), base.boardNumber(), openedMask);
    }
    if (req.selectedNumber() < 0 || req.selectedNumber() >= BOARD_CELL_COUNT) {
      throw new BusinessRejectionException("bingo cell out of range: " + req.selectedNumber());
    }
    if ((openedMask & (1 << req.selectedNumber())) != 0) {
      throw new BusinessRejectionException("bingo cell already opened: " + req.selectedNumber());
    }
    return req.selectedNumber();
  }

  private static int pickUnopenedCell(
      int characterId, String eventId, int boardNumber, int openedMask) {
    int[] unopened = new int[BOARD_CELL_COUNT];
    int count = 0;
    for (int cell = 0; cell < BOARD_CELL_COUNT; cell++) {
      if ((openedMask & (1 << cell)) == 0) {
        unopened[count++] = cell;
      }
    }
    int seed = characterId * 31 + eventId.hashCode() * 17 + boardNumber * 13 + count * 7;
    return unopened[Math.floorMod(seed, count)];
  }

  private static void grantNewLineRewardsInTx(
      Connection connection,
      int characterId,
      String eventId,
      int boardNumber,
      int newLinesMask,
      long nowMillis)
      throws SQLException {
    for (int lineIndex = 0; lineIndex < LINE_COUNT; lineIndex++) {
      if ((newLinesMask & (1 << lineIndex)) == 0) {
        continue;
      }
      String idemKey = "bingo_line:" + eventId + ":" + boardNumber + ":" + lineIndex;
      P12BingoBoardStore.recordAndGrantRewardInTx(
          connection, characterId, idemKey, "BINGO_LINE_REWARD", LINE_REWARD_ITEM_ID, nowMillis);
    }
  }

  private static void handleStackReward(P12WaveStateDao stateDao, int characterId, byte[] body) {
    StackRewardRequest req = parseStackRewardRequest(body);
    long nowMillis = System.currentTimeMillis();
    stateDao.runAtomic(
        true,
        connection -> {
          BoardState board = P12BingoBoardStore.loadBoardInTx(connection, characterId, req.eventId());
          if (board == null) {
            throw new BusinessRejectionException("bingo board not initialized");
          }
          if (Integer.bitCount(board.claimedLineMask()) < req.targetStackCount()) {
            throw new BusinessRejectionException("insufficient bingo lines for stack reward");
          }
          int tierBit = 1 << (req.targetStackCount() - 1);
          if ((board.stackRewardMask() & tierBit) != 0) {
            throw new BusinessRejectionException("bingo stack reward already claimed");
          }
          BoardState updated =
              new BoardState(
                  board.boardNumber(),
                  board.openedMask(),
                  board.claimedLineMask(),
                  board.stackRewardMask() | tierBit,
                  board.resetCount());
          P12BingoBoardStore.upsertBoardInTx(connection, characterId, req.eventId(), updated, nowMillis);
          String idemKey =
              "bingo_stack:" + req.eventId() + ":" + board.boardNumber() + ":" + req.targetStackCount();
          P12BingoBoardStore.recordAndGrantRewardInTx(
              connection, characterId, idemKey, "BINGO_STACK_REWARD", STACK_REWARD_ITEM_ID, nowMillis);
          return true;
        });
  }

  private static void handleResetBoard(
      P12WaveStateDao stateDao, int characterId, byte[] body, Map<String, Object> overrides) {
    ResetBoardRequest req = parseResetBoardRequest(body);
    long nowMillis = System.currentTimeMillis();
    int nextBoardNumber =
        stateDao.runAtomic(
            true,
            connection -> {
              BoardState board = P12BingoBoardStore.loadBoardInTx(connection, characterId, req.eventId());
              if (board == null || board.openedMask() == 0) {
                throw new BusinessRejectionException("bingo board cannot be reset before play");
              }
              if (req.boardNumber() > 0 && req.boardNumber() != board.boardNumber()) {
                throw new BusinessRejectionException("bingo reset board number mismatch");
              }
              if (board.resetCount() >= MAX_BOARD_RESETS) {
                throw new BusinessRejectionException("bingo board reset limit reached");
              }
              BoardState reset =
                  new BoardState(board.boardNumber() + 1, 0, 0, 0, board.resetCount() + 1);
              P12BingoBoardStore.upsertBoardInTx(connection, characterId, req.eventId(), reset, nowMillis);
              return reset.boardNumber();
            });
    overrides.put("Result", 0);
    overrides.put("BoardNumber", nextBoardNumber);
  }

  private static String parseSingleEventId(byte[] body) {
    int nextOff = strictWideStringEnd(body, 0);
    if (nextOff != body.length) {
      throw new BusinessRejectionException("malformed bingo EventId payload");
    }
    return readStrictWideString(body, 0, nextOff);
  }

  private static ItemUseRequest parseItemUseRequest(byte[] body) {
    if (body == null || body.length == 0) {
      throw new BusinessRejectionException("empty bingo item use payload");
    }
    int nextOff = strictWideStringEnd(body, 0);
    if (nextOff > 0) {
      int tail = body.length - nextOff;
      if (tail != 10 && tail != 14) {
        throw new BusinessRejectionException("malformed bingo item use fields");
      }
      String eventId = readStrictWideString(body, 0, nextOff);
      int boardNumber = P12WireDecoders.readIntAt(body, nextOff);
      int tabIndex = P12WireDecoders.readIntAt(body, nextOff + 4);
      int slotIndex = readI16At(body, nextOff + 8);
      int selected = tail == 14 ? P12WireDecoders.readIntAt(body, nextOff + 10) : AUTO_DRAW_CELL;
      validateSlotBounds(tabIndex, slotIndex);
      return new ItemUseRequest(eventId, boardNumber, tabIndex, slotIndex, selected);
    }
    if (body.length == 10) {
      int selected = P12WireDecoders.readIntAt(body, 0);
      int tabIndex = P12WireDecoders.readIntAt(body, 4);
      int slotIndex = readI16At(body, 8);
      validateSlotBounds(tabIndex, slotIndex);
      return new ItemUseRequest(DEFAULT_EVENT_ID, 0, tabIndex, slotIndex, selected);
    }
    throw new BusinessRejectionException("malformed bingo item use payload");
  }

  private static StackRewardRequest parseStackRewardRequest(byte[] body) {
    if (body == null || body.length == 0) {
      throw new BusinessRejectionException("empty bingo stack reward payload");
    }
    int nextOff = strictWideStringEnd(body, 0);
    String eventId = DEFAULT_EVENT_ID;
    int targetOffset = 0;
    if (nextOff > 0) {
      eventId = readStrictWideString(body, 0, nextOff);
      targetOffset = nextOff;
    }
    if (body.length - targetOffset != 4) {
      throw new BusinessRejectionException("malformed bingo stack reward payload");
    }
    int targetCount = P12WireDecoders.readIntAt(body, targetOffset);
    if (targetCount < 1 || targetCount > LINE_COUNT) {
      throw new BusinessRejectionException("invalid bingo stack reward target: " + targetCount);
    }
    return new StackRewardRequest(eventId, targetCount);
  }

  private static ResetBoardRequest parseResetBoardRequest(byte[] body) {
    if (body == null || body.length == 0) {
      throw new BusinessRejectionException("empty bingo reset board payload");
    }
    int nextOff = strictWideStringEnd(body, 0);
    if (nextOff < 0) {
      throw new BusinessRejectionException("malformed bingo reset board EventId");
    }
    int tail = body.length - nextOff;
    if (tail != 0 && tail != 4) {
      throw new BusinessRejectionException("malformed bingo reset board tail");
    }
    String eventId = readStrictWideString(body, 0, nextOff);
    int boardNumber = tail == 4 ? P12WireDecoders.readIntAt(body, nextOff) : 0;
    return new ResetBoardRequest(eventId, boardNumber);
  }

  private static void validateSlotBounds(int tabIndex, int slotIndex) {
    if (tabIndex < 0 || slotIndex < 0) {
      throw new BusinessRejectionException("negative inventory tab or slot");
    }
  }

  private static int strictWideStringEnd(byte[] body, int offset) {
    if (body == null || offset < 0 || offset + 4 > body.length) {
      return -1;
    }
    int codeUnits = (body[offset] & 0xFF) | ((body[offset + 1] & 0xFF) << 8);
    int end = offset + 2 + codeUnits * 2;
    if (codeUnits < 1 || end > body.length) {
      return -1;
    }
    if (body[end - 2] != 0 || body[end - 1] != 0) {
      return -1;
    }
    return end;
  }

  private static String readStrictWideString(byte[] body, int offset, int end) {
    int byteLen = end - offset - 4;
    String value = byteLen > 0 ? new String(body, offset + 2, byteLen, StandardCharsets.UTF_16LE) : "";
    if (value.isBlank() || value.indexOf('\0') >= 0) {
      throw new BusinessRejectionException("invalid bingo EventId");
    }
    return value;
  }

  private static int readI16At(byte[] body, int offset) {
    return (short) ((body[offset] & 0xFF) | ((body[offset + 1] & 0xFF) << 8));
  }

  private static ContainerPayload encodeSingleU32Array(int value) {
    return ContainerPayload.arrayOf(List.of(new PacketWriter().u32(value).toByteArray()), 0);
  }

  private static ContainerPayload encodeCellFlags(int openedMask) {
    List<byte[]> items = new ArrayList<>(BOARD_CELL_COUNT);
    for (int cell = 0; cell < BOARD_CELL_COUNT; cell++) {
      byte flag = (openedMask & (1 << cell)) != 0 ? (byte) 1 : (byte) 0;
      items.add(new byte[] {flag});
    }
    return ContainerPayload.arrayOf(items, 0);
  }

  private static ContainerPayload encodeClaimedLines(int claimedLineMask) {
    List<byte[]> items = new ArrayList<>();
    for (int line = 0; line < LINE_COUNT; line++) {
      if ((claimedLineMask & (1 << line)) != 0) {
        items.add(new PacketWriter().u32(line + 1).toByteArray());
      }
    }
    return ContainerPayload.arrayOf(items, 0);
  }
}
