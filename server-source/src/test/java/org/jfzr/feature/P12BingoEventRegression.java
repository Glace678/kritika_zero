/* 【模块职责】定向回归 5x5 宾果独立表状态机：只读幂等、25 格去重、12 线单次发奖、重登、重置与回滚。
 * 【上游入口与下游输出】创建隔离临时 SQLite 库，经 P12WaveRouter 派发 0xF722/0x1A4A/0x06B3/0x20C3 并解码 S2C。
 * 【线程模型与不变量】每次运行独占临时目录；验证事务回滚时同时核对位图、台账与库存表一致性。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改 P12BingoEventService 后直接执行本类 main 并全绿通过。
 */

package org.jfzr.feature;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.jfzr.data.Database;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;

public final class P12BingoEventRegression {
  private static int assertions;

  private P12BingoEventRegression() {}

  private record DecodedBingoData(
      int result,
      String eventId,
      List<Integer> boardNumbers,
      boolean[] useCheck,
      boolean[] bingoState,
      int stackBingoCount,
      List<Integer> rewardedBingoCounts) {}

  private record DecodedItemUse(
      int result,
      int tabIndex,
      int slotIndex,
      int selectedNumber,
      boolean[] useCheck,
      boolean[] bingoState,
      int bingoStackCount) {}

  private record DecodedReset(int result, int boardNumber) {}

  private static void check(boolean condition, String label) {
    assertions++;
    if (!condition) {
      throw new AssertionError("P12BingoEventRegression failed: " + label);
    }
  }

  private static Session makeSession(int characterId) {
    Session session = new Session("bingo-test-" + characterId, null, null);
    session.characterId(characterId);
    session.playerSerial(50000 + characterId);
    session.account("BingoTester");
    return session;
  }

  private static byte[] encodeBingoDataReq(String eventId) {
    return RoleListBuilder.wstr(eventId);
  }

  private static byte[] encodeItemUseReq(
      String eventId, int boardNumber, int tabIndex, int slotIndex, int selectedNumber) {
    return new PacketWriter()
        .bytes(RoleListBuilder.wstr(eventId))
        .u32(boardNumber)
        .u32(tabIndex)
        .u16(slotIndex)
        .u32(selectedNumber)
        .toByteArray();
  }

  private static byte[] encodeResetReq(String eventId, int boardNumber) {
    return new PacketWriter()
        .bytes(RoleListBuilder.wstr(eventId))
        .u32(boardNumber)
        .toByteArray();
  }

  private static byte[] encodeStackRewardReq(String eventId, int threshold) {
    return new PacketWriter()
        .bytes(RoleListBuilder.wstr(eventId))
        .u32(threshold)
        .toByteArray();
  }

  private static DecodedBingoData queryBingoData(Database db, Session session, String eventId) {
    List<Packet> sink = new ArrayList<>();
    boolean handled =
        P12WaveRouter.dispatch(
            db,
            session,
            new Packet(P12EventSessionService.OP_BINGO_DATA, encodeBingoDataReq(eventId)),
            sink::add);
    check(handled && sink.size() == 1, "0xF722 emitted single reply");
    check(sink.get(0).opcode() == 25823, "0xF722 reply opcode is BingoDataResult");
    return decodeBingoDataResult(sink.get(0).body());
  }

  private static DecodedItemUse useBingoItem(
      Database db,
      Session session,
      String eventId,
      int boardNumber,
      int tabIndex,
      int slotIndex,
      int selectedNumber) {
    List<Packet> sink = new ArrayList<>();
    byte[] body = encodeItemUseReq(eventId, boardNumber, tabIndex, slotIndex, selectedNumber);
    boolean handled =
        P12WaveRouter.dispatch(
            db,
            session,
            new Packet(P12EventSessionService.OP_EVENT_BINGO_USE, body),
            sink::add);
    check(handled && sink.size() == 1, "0x1A4A emitted single reply");
    check(sink.get(0).opcode() == 52275, "0x1A4A reply opcode is BingoItemUseResult");
    return decodeItemUseResult(sink.get(0).body());
  }

  private static DecodedReset resetBoard(
      Database db, Session session, String eventId, int boardNumber) {
    List<Packet> sink = new ArrayList<>();
    boolean handled =
        P12WaveRouter.dispatch(
            db,
            session,
            new Packet(P12EventSessionService.OP_EVENT_RESET_BOARD, encodeResetReq(eventId, boardNumber)),
            sink::add);
    check(handled && sink.size() == 1, "0x06B3 emitted single reply");
    check(sink.get(0).opcode() == 51938, "0x06B3 reply opcode is ResetBoardResult");
    PacketReader reader = new PacketReader(sink.get(0).body());
    int result = (int) reader.u32();
    int nextBoard = (int) reader.u32();
    check(reader.remaining() == 0, "ResetBoardResult 0 unread bytes");
    return new DecodedReset(result, nextBoard);
  }

  private static void claimStackReward(
      Database db, Session session, String eventId, int threshold) {
    List<Packet> sink = new ArrayList<>();
    boolean handled =
        P12WaveRouter.dispatch(
            db,
            session,
            new Packet(
                P12EventSessionService.OP_EVENT_BINGO_STACK_REWARD,
                encodeStackRewardReq(eventId, threshold)),
            sink::add);
    check(handled && sink.isEmpty(), "0x20C3 stateful_ack emits no reply");
  }

  private static DecodedBingoData decodeBingoDataResult(byte[] body) {
    PacketReader reader = new PacketReader(body);
    int result = (int) reader.u32();
    String eventId = readWideString(reader);
    List<Integer> boardNumbers = readU32Array(reader, 4114);
    boolean[] useCheck = readBoolArray(reader, 14593);
    boolean[] bingoState = readBoolArray(reader, 29442);
    int stackCount = (int) reader.u32();
    List<Integer> rewarded = readU32Array(reader, 8559);
    check(reader.remaining() == 0, "BingoDataResult 0 unread bytes");
    return new DecodedBingoData(result, eventId, boardNumbers, useCheck, bingoState, stackCount, rewarded);
  }

  private static DecodedItemUse decodeItemUseResult(byte[] body) {
    PacketReader reader = new PacketReader(body);
    int result = (int) reader.u32();
    int tabIndex = (int) reader.u32();
    int slotIndex = (short) reader.u16();
    int selected = (int) reader.u32();
    boolean[] useCheck = readBoolArray(reader, 14593);
    boolean[] bingoState = readBoolArray(reader, 29442);
    int stackCount = (int) reader.u32();
    check(reader.remaining() == 0, "BingoItemUseResult 0 unread bytes");
    return new DecodedItemUse(result, tabIndex, slotIndex, selected, useCheck, bingoState, stackCount);
  }

  private static String readWideString(PacketReader reader) {
    int units = reader.u16();
    byte[] raw = reader.bytes(units * 2);
    return new String(raw, 0, raw.length - 2, StandardCharsets.UTF_16LE);
  }

  private static List<Integer> readU32Array(PacketReader reader, int expectedTag) {
    check(reader.u16() == expectedTag, "array tag mismatch expected=" + expectedTag);
    check(reader.u16() == P12BinaryWireCodec.ARRAY_TYPE_TAG, "array type tag mismatch");
    int count = (int) reader.u32();
    List<Integer> values = new ArrayList<>(count);
    for (int index = 0; index < count; index++) {
      values.add((int) reader.u32());
    }
    return values;
  }

  private static boolean[] readBoolArray(PacketReader reader, int expectedTag) {
    check(reader.u16() == expectedTag, "bool array tag mismatch expected=" + expectedTag);
    check(reader.u16() == P12BinaryWireCodec.ARRAY_TYPE_TAG, "bool array type tag mismatch");
    int count = (int) reader.u32();
    boolean[] values = new boolean[count];
    for (int index = 0; index < count; index++) {
      values[index] = reader.u8() != 0;
    }
    return values;
  }

  private static int queryInt(Database db, String sql) throws Exception {
    try (Connection connection = db.open();
        Statement statement = connection.createStatement();
        ResultSet rows = statement.executeQuery(sql)) {
      check(rows.next(), "scalar query returned row: " + sql);
      return rows.getInt(1);
    }
  }

  private static void verifyReadOnlyIdempotency(Database db, Session session) throws Exception {
    DecodedBingoData first = queryBingoData(db, session, "EVT_READONLY");
    DecodedBingoData second = queryBingoData(db, session, "EVT_READONLY");
    check(first.result() == 0 && second.result() == 0, "0xF722 succeeds read-only");
    check("EVT_READONLY".equals(first.eventId()), "0xF722 preserves real EventId");
    check(first.boardNumbers().equals(List.of(1)), "initial BoardNumber is [1]");
    check(first.useCheck().length == 25, "UseCheck encodes 25 cells");
    check(first.bingoState().length == 12, "BingoState encodes 12 lines");
    check(first.stackBingoCount() == 0 && second.stackBingoCount() == 0, "StackBingoCount stays 0");
    check(
        queryInt(db, "SELECT count(*) FROM p12_bingo_board WHERE event_id='EVT_READONLY'") == 0,
        "0xF722 does not create board row");
    check(
        queryInt(db, "SELECT count(*) FROM p12_event_progress WHERE event_key='bingo_opens'") == 0,
        "0xF722 does not touch legacy bingo_opens counter");
  }

  private static void verify25DrawsDeduplication(Database db, Session session) throws Exception {
    String eventId = "EVT_AUTO_25";
    Set<Integer> drawn = new HashSet<>();
    for (int step = 0; step < 25; step++) {
      DecodedItemUse res = useBingoItem(db, session, eventId, 1, 0, 0, P12BingoEventService.AUTO_SELECT);
      check(res.result() == 0, "auto draw step " + step + " succeeds");
      check(res.selectedNumber() >= 0 && res.selectedNumber() < 25, "selected cell in 0..24");
      check(drawn.add(res.selectedNumber()), "drawn cell unique: " + res.selectedNumber());
      check(res.useCheck().length == 25 && res.useCheck()[res.selectedNumber()], "UseCheck bit set");
    }
    check(drawn.size() == 25, "all 25 cells covered without duplicate");
    check(
        queryInt(db, "SELECT opened_mask FROM p12_bingo_board WHERE event_id='EVT_AUTO_25'")
            == P12BingoEventService.FULL_BOARD_MASK,
        "opened_mask has all 25 bits set");
    check(
        queryInt(db, "SELECT claimed_line_mask FROM p12_bingo_board WHERE event_id='EVT_AUTO_25'")
            == P12BingoEventService.ALL_LINES_MASK,
        "claimed_line_mask has all 12 lines");
    check(
        queryInt(db, "SELECT count(*) FROM p12_bingo_reward_ledger WHERE event_id='EVT_AUTO_25'")
            == 12,
        "exact 12 line rewards granted once");
    DecodedItemUse overflow =
        useBingoItem(db, session, eventId, 1, 0, 0, P12BingoEventService.AUTO_SELECT);
    check(overflow.result() != 0, "26th draw on full board rejected");
  }

  private static void verifyLinesAndStackRewards(Database db, Session session) throws Exception {
    String eventId = "EVT_LINES";
    // Open row 0 cells 0,1,2,3 -> 0 lines
    for (int cell : new int[] {0, 1, 2, 3}) {
      DecodedItemUse res = useBingoItem(db, session, eventId, 1, 0, 0, cell);
      check(res.result() == 0 && res.bingoStackCount() == 0, "row 0 partial cell " + cell);
    }
    // Cell 4 completes row 0 (line 0)
    DecodedItemUse row0 = useBingoItem(db, session, eventId, 1, 0, 0, 4);
    check(row0.result() == 0 && row0.bingoStackCount() == 1 && row0.bingoState()[0], "row 0 completed");
    // Duplicate cell 4 rejected
    DecodedItemUse dupCell = useBingoItem(db, session, eventId, 1, 0, 0, 4);
    check(dupCell.result() != 0, "duplicate cell 4 rejected");
    // Complete col 0 (5,10,15,20) -> line 5
    for (int cell : new int[] {5, 10, 15, 20}) {
      check(useBingoItem(db, session, eventId, 1, 0, 0, cell).result() == 0, "col 0 cell " + cell);
    }
    // Complete main diagonal (6,12,18,24) -> line 10
    for (int cell : new int[] {6, 12, 18, 24}) {
      check(useBingoItem(db, session, eventId, 1, 0, 0, cell).result() == 0, "main diag cell " + cell);
    }
    // Complete anti-diagonal (8,16; 4,12,20 already opened) -> line 11
    check(useBingoItem(db, session, eventId, 1, 0, 0, 8).result() == 0, "anti diag cell 8");
    DecodedItemUse antiDiag = useBingoItem(db, session, eventId, 1, 0, 0, 16);
    check(
        antiDiag.result() == 0
            && antiDiag.bingoStackCount() == 4
            && antiDiag.bingoState()[0]
            && antiDiag.bingoState()[5]
            && antiDiag.bingoState()[10]
            && antiDiag.bingoState()[11],
        "row 0 + col 0 + both diagonals detected");
    check(
        queryInt(db, "SELECT count(*) FROM p12_bingo_reward_ledger WHERE event_id='EVT_LINES'") == 4,
        "exact 4 line rewards in ledger");

    // Stack rewards (0x20C3): threshold 5 rejected, threshold 1 granted once, duplicate rejected
    claimStackReward(db, session, eventId, 5);
    check(
        queryInt(db, "SELECT stack_reward_mask FROM p12_bingo_board WHERE event_id='EVT_LINES'") == 0,
        "threshold 5 rejected when only 4 lines completed");
    claimStackReward(db, session, eventId, 1);
    claimStackReward(db, session, eventId, 1);
    claimStackReward(db, session, eventId, 4);
    DecodedBingoData afterStack = queryBingoData(db, session, eventId);
    check(afterStack.rewardedBingoCounts().equals(List.of(1, 4)), "RewardedBingoCount reflects [1, 4]");
    check(
        queryInt(
                db,
                "SELECT count(*) FROM p12_bingo_reward_ledger "
                    + "WHERE event_id='EVT_LINES' AND reward_key LIKE 'stack:%'")
            == 2,
        "stack rewards granted once per threshold");
  }

  private static void verifyReloginAndReset(Path dbPath, Session session) throws Exception {
    try (Database reopened = new Database(dbPath.toString())) {
      try {
        DecodedBingoData state = queryBingoData(reopened, session, "EVT_LINES");
        check(state.result() == 0 && state.stackBingoCount() == 4, "relogin preserves 4 lines");
        check(state.rewardedBingoCounts().equals(List.of(1, 4)), "relogin preserves stack rewards");
        check(state.useCheck()[0] && state.useCheck()[24] && !state.useCheck()[7], "relogin preserves bitmap");

        // Reset on unstarted event rejected
        check(resetBoard(reopened, session, "EVT_EMPTY_NO_RESET", 1).result() != 0, "empty board reset rejected");
        // Reset with stale boardNumber rejected
        check(resetBoard(reopened, session, "EVT_LINES", 99).result() != 0, "stale board reset rejected");
        // Valid reset increments board_number and clears masks
        DecodedReset resetOk = resetBoard(reopened, session, "EVT_LINES", 1);
        check(resetOk.result() == 0 && resetOk.boardNumber() == 2, "reset increments board_number to 2");
        DecodedBingoData afterReset = queryBingoData(reopened, session, "EVT_LINES");
        check(afterReset.boardNumbers().equals(List.of(2)), "0xF722 shows BoardNumber [2]");
        check(afterReset.stackBingoCount() == 0, "reset clears StackBingoCount");
        check(afterReset.rewardedBingoCounts().isEmpty(), "reset clears RewardedBingoCount");
        check(
            queryInt(reopened, "SELECT reset_count FROM p12_bingo_board WHERE event_id='EVT_LINES'") == 1,
            "reset_count incremented to 1");
        // Stale boardNumber draw rejected; new boardNumber=2 accepted
        check(useBingoItem(reopened, session, "EVT_LINES", 1, 0, 0, 0).result() != 0, "stale board draw rejected");
        check(useBingoItem(reopened, session, "EVT_LINES", 2, 0, 0, 0).result() == 0, "board 2 draw succeeds");
      } finally {
        P12WaveRouter.shutdownBatchEngine(reopened);
      }
    }
  }

  private static void verifyStockInventoryAndAtomicRollback(Path stockDbPath) throws Exception {
    try (Database db = new Database(stockDbPath.toString())) {
      try {
        seedStockInventory(db, 7001);
        Session session = makeSession(7001);
        String eventId = "EVT_STOCK_ROLLBACK";
        for (int cell = 0; cell < 4; cell++) {
          DecodedItemUse res = useBingoItem(db, session, eventId, 1, 0, 0, cell);
          check(res.result() == 0, "stock draw cell " + cell + " succeeds");
        }
        check(
            queryInt(db, "SELECT stack_count FROM character_inventory WHERE character_id=7001 AND slot_index=0")
                == 6,
            "4 draws consumed 4 bingo tickets");
        // Empty slot rejected without mutating board
        check(useBingoItem(db, session, eventId, 1, 0, 9, 4).result() != 0, "missing ticket slot rejected");
        check(
            queryInt(db, "SELECT opened_mask FROM p12_bingo_board WHERE event_id='EVT_STOCK_ROLLBACK'")
                == 0x0F,
            "missing ticket did not mutate opened_mask");

        // Simulate reward-grant failure mid-transaction using a SQLite trigger
        try (Connection connection = db.open();
            Statement statement = connection.createStatement()) {
          statement.execute(
              "CREATE TRIGGER fail_bingo_reward BEFORE INSERT ON p12_bingo_reward_ledger "
                  + "BEGIN SELECT RAISE(ABORT, 'simulated_reward_failure'); END");
        }
        boolean threw = false;
        try {
          useBingoItem(db, session, eventId, 1, 0, 0, 4);
        } catch (IllegalStateException expected) {
          threw = true;
        }
        check(threw, "simulated reward failure aborted transaction");
        check(
            queryInt(db, "SELECT opened_mask FROM p12_bingo_board WHERE event_id='EVT_STOCK_ROLLBACK'")
                == 0x0F,
            "rollback restored opened_mask");
        check(
            queryInt(db, "SELECT claimed_line_mask FROM p12_bingo_board WHERE event_id='EVT_STOCK_ROLLBACK'")
                == 0,
            "rollback restored claimed_line_mask");
        check(
            queryInt(db, "SELECT stack_count FROM character_inventory WHERE character_id=7001 AND slot_index=0")
                == 6,
            "rollback restored ticket stack_count");
        check(
            queryInt(
                    db,
                    "SELECT count(*) FROM character_inventory "
                        + "WHERE character_id=7001 AND item_id='P12_Bingo_Line_Reward_0'")
                == 0,
            "rollback prevented orphan reward item");

        // Drop failure trigger and retry cell 4 -> commits ticket deduction + line reward item
        try (Connection connection = db.open();
            Statement statement = connection.createStatement()) {
          statement.execute("DROP TRIGGER fail_bingo_reward");
        }
        DecodedItemUse committed = useBingoItem(db, session, eventId, 1, 0, 0, 4);
        check(committed.result() == 0 && committed.bingoStackCount() == 1, "retry cell 4 commits cleanly");
        check(
            queryInt(db, "SELECT stack_count FROM character_inventory WHERE character_id=7001 AND slot_index=0")
                == 5,
            "committed draw consumed 1 ticket");
        check(
            queryInt(
                    db,
                    "SELECT count(*) FROM character_inventory "
                        + "WHERE character_id=7001 AND item_id='P12_Bingo_Line_Reward_0'")
                == 1,
            "committed line granted real reward item in character_inventory");
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
      }
    }
  }

  private static void seedStockInventory(Database db, int characterId) throws Exception {
    try (Connection connection = db.open();
        Statement statement = connection.createStatement()) {
      statement.execute(
          "CREATE TABLE game_character(id INTEGER PRIMARY KEY, account_id INTEGER, name TEXT)");
      statement.execute(
          "CREATE TABLE character_inventory("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT,"
              + "character_id INTEGER NOT NULL,"
              + "slot_key INTEGER NOT NULL,"
              + "slot_index INTEGER NOT NULL,"
              + "item_serial INTEGER NOT NULL,"
              + "item_serial_hi INTEGER NOT NULL DEFAULT 0,"
              + "item_id TEXT NOT NULL,"
              + "item_row_id INTEGER NOT NULL DEFAULT 1,"
              + "grade TEXT NOT NULL DEFAULT 'NORMAL',"
              + "durability REAL NOT NULL DEFAULT 100.0,"
              + "stack_count INTEGER NOT NULL DEFAULT 1,"
              + "equipped INTEGER NOT NULL DEFAULT 0,"
              + "tab INTEGER NOT NULL DEFAULT 0)");
      try (PreparedStatement insertChar =
          connection.prepareStatement("INSERT INTO game_character VALUES (?, 1001, 'BingoHero')")) {
        insertChar.setInt(1, characterId);
        insertChar.executeUpdate();
      }
      try (PreparedStatement insertTicket =
          connection.prepareStatement(
              "INSERT INTO character_inventory "
                  + "(character_id, slot_key, slot_index, item_serial, item_id, stack_count, equipped, tab) "
                  + "VALUES (?, 100, 0, 9001, 'P12_Bingo_Ticket', 10, 0, 0)")) {
        insertTicket.setInt(1, characterId);
        insertTicket.executeUpdate();
      }
    }
  }

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("jfzr-p12-bingo-reg-");
    Path minimalDbPath = tempDir.resolve("bingo-minimal.db");
    Path stockDbPath = tempDir.resolve("bingo-stock.db");
    Session session = makeSession(7001);
    try {
      try (Database db = new Database(minimalDbPath.toString())) {
        try {
          verifyReadOnlyIdempotency(db, session);
          verify25DrawsDeduplication(db, session);
          verifyLinesAndStackRewards(db, session);
        } finally {
          P12WaveRouter.shutdownBatchEngine(db);
        }
      }
      verifyReloginAndReset(minimalDbPath, session);
      verifyStockInventoryAndAtomicRollback(stockDbPath);
      System.out.println("{\"p12BingoAssertions\":" + assertions + ",\"status\":\"PASS\"}");
    } finally {
      for (Path path : List.of(minimalDbPath, stockDbPath)) {
        Files.deleteIfExists(path);
        Files.deleteIfExists(Path.of(path + "-wal"));
        Files.deleteIfExists(Path.of(path + "-shm"));
      }
      Files.deleteIfExists(tempDir);
    }
  }
}
