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
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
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
    return queryBingoDataRaw(db, session, encodeBingoDataReq(eventId));
  }

  private static DecodedBingoData queryEmptyBingoData(Database db, Session session) {
    return queryBingoDataRaw(db, session, new byte[0]);
  }

  private static DecodedBingoData queryBingoDataRaw(Database db, Session session, byte[] body) {
    List<Packet> sink = new ArrayList<>();
    boolean handled =
        P12WaveRouter.dispatch(
            db,
            session,
            new Packet(P12EventSessionService.OP_BINGO_DATA, body),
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

  private static void registerActiveEvents(Database db, String... eventIds) {
    P12WaveStateDao dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
    long now = System.currentTimeMillis();
    for (String eventId : eventIds) {
      P12BingoEventService.registerEventWindow(dao, eventId, true, now - 60_000L, now + 600_000L);
    }
  }

  private static void verifyEmptyProbeWindowGate(Database db, Session session) throws Exception {
    DecodedBingoData unconfigured = queryEmptyBingoData(db, session);
    check(unconfigured.result() != 0, "empty 0xF722 rejected when bingo:BINGO_DEFAULT unconfigured");
    check(
        queryInt(
                db,
                "SELECT count(*) FROM p12_bingo_board WHERE event_id='"
                    + P12BingoEventService.DEFAULT_EVENT_ID
                    + "'")
            == 0,
        "rejected empty 0xF722 does not create board row");
    registerActiveEvents(db, P12BingoEventService.DEFAULT_EVENT_ID);
    DecodedBingoData active = queryEmptyBingoData(db, session);
    check(active.result() == 0, "empty 0xF722 succeeds when bingo:BINGO_DEFAULT active");
    check(
        P12BingoEventService.DEFAULT_EVENT_ID.equals(active.eventId()),
        "active empty 0xF722 returns BINGO_DEFAULT EventId");
    check(
        queryInt(
                db,
                "SELECT count(*) FROM p12_bingo_board WHERE event_id='"
                    + P12BingoEventService.DEFAULT_EVENT_ID
                    + "'")
            == 0,
        "active empty 0xF722 remains read-only without creating board row");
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
    // Normal ticket in slot 0 must reject client-specified selectedNumber
    DecodedItemUse forgedCell = useBingoItem(db, session, "EVT_READONLY", 1, 0, 0, 0);
    check(forgedCell.result() != 0, "normal ticket rejects client-specified selectedNumber");
    check(
        queryInt(db, "SELECT count(*) FROM p12_bingo_board WHERE event_id='EVT_READONLY'") == 0,
        "rejected client-specified draw does not create board row");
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
    check(
        queryInt(db, "SELECT stack_count FROM character_inventory WHERE character_id=7001 AND slot_index=0")
            == 5,
        "25 auto draws consumed exactly 25 normal tickets");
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
    check(
        queryInt(
                db,
                "SELECT quantity FROM p12_bingo_reward_ledger "
                    + "WHERE event_id='EVT_LINES' AND reward_key='stack:1' "
                    + "AND reward_item_id='" + P12BingoEventService.DEFAULT_REWARD_ITEM_ID + "'")
            == 1,
        "stack:1 ledger records real Event_Bind_EnhanceStone qty=1");
    check(
        queryInt(
                db,
                "SELECT quantity FROM p12_bingo_reward_ledger "
                    + "WHERE event_id='EVT_LINES' AND reward_key='stack:4' "
                    + "AND reward_item_id='" + P12BingoEventService.DEFAULT_REWARD_ITEM_ID + "'")
            == 4,
        "stack:4 ledger records real Event_Bind_EnhanceStone qty=4");
    check(
        queryInt(
                db,
                "SELECT COALESCE(SUM(stack_count), 0) FROM character_inventory "
                    + "WHERE character_id=7001 AND item_id='"
                    + P12BingoEventService.DEFAULT_REWARD_ITEM_ID
                    + "'")
            == 9,
        "inventory received 4 line + 1 stack:1 + 4 stack:4 real Event_Bind_EnhanceStone");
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
        registerActiveEvents(db, "EVT_STOCK_ROLLBACK", "EVT_LINES", "EVT_EMPTY_NO_RESET", "EVT_RESET_CAP");
        Session session = makeSession(7001);
        String eventId = "EVT_STOCK_ROLLBACK";
        for (int cell = 0; cell < 4; cell++) {
          DecodedItemUse res = useBingoItem(db, session, eventId, 1, 0, 0, cell);
          check(res.result() == 0, "stock draw cell " + cell + " succeeds");
        }
        check(
            queryInt(db, "SELECT stack_count FROM character_inventory WHERE character_id=7001 AND slot_index=0")
                == 6,
            "4 draws consumed 4 select bingo tickets");
        // Empty slot rejected without mutating board
        check(useBingoItem(db, session, eventId, 1, 0, 9, 4).result() != 0, "missing ticket slot rejected");
        check(
            queryInt(db, "SELECT opened_mask FROM p12_bingo_board WHERE event_id='EVT_STOCK_ROLLBACK'")
                == 0x0F,
            "missing ticket did not mutate opened_mask");

        verifyTicketWhitelistAndServerDraw(db, session, eventId);
        verifyEventWhitelistAndResetCap(db, session);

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
                        + "WHERE character_id=7001 AND item_id='"
                        + P12BingoEventService.DEFAULT_REWARD_ITEM_ID
                        + "'")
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
                        + "WHERE character_id=7001 AND item_id='"
                        + P12BingoEventService.DEFAULT_REWARD_ITEM_ID
                        + "'")
                == 1,
            "committed line granted real reward item in character_inventory");
        verifyStockSyncMarkers(db, session, eventId);
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
      }
    }
  }

  private static void verifyStockSyncMarkers(Database db, Session session, String eventId) {
    P12WaveStateDao dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
    Map<String, Object> readOnlyOverrides = new HashMap<>();
    P12BingoEventService.handle(
        dao, session.characterId(), P12EventSessionService.OP_BINGO_DATA,
        encodeBingoDataReq(eventId), readOnlyOverrides);
    check(
        !readOnlyOverrides.containsKey(P12StockSaveBridge.STOCK_INVENTORY_SYNC_KEY),
        "0xF722 read-only does not set STOCK_INVENTORY_SYNC_KEY");

    Map<String, Object> rejectedOverrides = new HashMap<>();
    boolean rejected = false;
    try {
      P12BingoEventService.handle(
          dao, session.characterId(), P12EventSessionService.OP_EVENT_BINGO_USE,
          encodeItemUseReq(eventId, 1, 0, 0, 4), rejectedOverrides);
    } catch (P12WaveStateDao.BusinessRejectionException expected) {
      rejected = true;
    }
    check(rejected, "duplicate cell 4 rejected");
    check(
        !rejectedOverrides.containsKey(P12StockSaveBridge.STOCK_INVENTORY_SYNC_KEY),
        "rejected 0x1A4A does not set STOCK_INVENTORY_SYNC_KEY");

    Map<String, Object> drawOverrides = new HashMap<>();
    P12BingoEventService.handle(
        dao, session.characterId(), P12EventSessionService.OP_EVENT_BINGO_USE,
        encodeItemUseReq(eventId, 1, 0, 0, 5), drawOverrides);
    Object drawSync = drawOverrides.get(P12StockSaveBridge.STOCK_INVENTORY_SYNC_KEY);
    check(
        drawSync instanceof List<?> list && !list.isEmpty(),
        "committed 0x1A4A sets STOCK_INVENTORY_SYNC_KEY");

    Map<String, Object> stackOverrides = new HashMap<>();
    P12BingoEventService.handle(
        dao, session.characterId(), P12EventSessionService.OP_EVENT_BINGO_STACK_REWARD,
        encodeStackRewardReq(eventId, 1), stackOverrides);
    Object stackSync = stackOverrides.get(P12StockSaveBridge.STOCK_INVENTORY_SYNC_KEY);
    check(
        stackSync instanceof List<?> list && !list.isEmpty(),
        "committed 0x20C3 sets STOCK_INVENTORY_SYNC_KEY");

    Map<String, Object> dupStackOverrides = new HashMap<>();
    boolean dupRejected = false;
    try {
      P12BingoEventService.handle(
          dao, session.characterId(), P12EventSessionService.OP_EVENT_BINGO_STACK_REWARD,
          encodeStackRewardReq(eventId, 1), dupStackOverrides);
    } catch (P12WaveStateDao.BusinessRejectionException expected) {
      dupRejected = true;
    }
    check(dupRejected, "duplicate 0x20C3 rejected");
    check(
        !dupStackOverrides.containsKey(P12StockSaveBridge.STOCK_INVENTORY_SYNC_KEY),
        "rejected 0x20C3 does not set STOCK_INVENTORY_SYNC_KEY");
  }

  private static void verifyTicketWhitelistAndServerDraw(
      Database db, Session session, String eventId) throws Exception {
    int maskBefore =
        queryInt(db, "SELECT opened_mask FROM p12_bingo_board WHERE event_id='" + eventId + "'");
    // Slot 2 holds Cheap_Potion -> must be rejected without deducting stack or opening cell
    DecodedItemUse potionAttempt =
        useBingoItem(db, session, eventId, 1, 0, 2, P12BingoEventService.AUTO_SELECT);
    check(potionAttempt.result() != 0, "non-bingo item slot rejected");
    check(
        queryInt(db, "SELECT stack_count FROM character_inventory WHERE character_id=7001 AND slot_index=2")
            == 50,
        "non-bingo item stack_count unchanged");
    check(
        queryInt(db, "SELECT opened_mask FROM p12_bingo_board WHERE event_id='" + eventId + "'")
            == maskBefore,
        "non-bingo item did not mutate board");

    // Slot 3 holds equipped bingo ticket -> must be rejected
    DecodedItemUse equippedAttempt =
        useBingoItem(db, session, eventId, 1, 0, 3, P12BingoEventService.AUTO_SELECT);
    check(equippedAttempt.result() != 0, "equipped bingo ticket rejected");
    check(
        queryInt(db, "SELECT stack_count FROM character_inventory WHERE character_id=7001 AND slot_index=3")
            == 2,
        "equipped bingo ticket stack_count unchanged");

    // Slot 1 holds normal P12_Bingo_Ticket -> client-specified selectedNumber must be rejected
    DecodedItemUse forcedCellAttempt = useBingoItem(db, session, eventId, 1, 0, 1, 12);
    check(forcedCellAttempt.result() != 0, "normal ticket rejects client-specified selectedNumber");
    check(
        queryInt(db, "SELECT stack_count FROM character_inventory WHERE character_id=7001 AND slot_index=1")
            == 5,
        "rejected client-specified draw kept normal ticket stack intact");
    check(
        queryInt(db, "SELECT opened_mask FROM p12_bingo_board WHERE event_id='" + eventId + "'")
            == maskBefore,
        "rejected client-specified draw did not mutate board");

    // Normal P12_Bingo_Ticket with AUTO_SELECT succeeds on an active event
    String normalEventId = "EVT_NORMAL_DRAW";
    registerActiveEvents(db, normalEventId);
    DecodedItemUse randomDraw =
        useBingoItem(db, session, normalEventId, 1, 0, 1, P12BingoEventService.AUTO_SELECT);
    check(randomDraw.result() == 0, "normal ticket AUTO_SELECT succeeds");
    check(
        randomDraw.selectedNumber() >= 0 && randomDraw.selectedNumber() < 25,
        "normal ticket AUTO_SELECT picked valid cell");
    check(
        queryInt(db, "SELECT stack_count FROM character_inventory WHERE character_id=7001 AND slot_index=1")
            == 4,
        "normal ticket AUTO_SELECT deducted 1 ticket");
  }

  private static void verifyEventWhitelistAndResetCap(Database db, Session session) throws Exception {
    P12WaveStateDao dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
    long now = System.currentTimeMillis();
    // Unregistered eventId rejected across query/draw/reset/stack
    check(queryBingoData(db, session, "EVT_FAKE_999").result() != 0, "unregistered 0xF722 rejected");
    check(
        useBingoItem(db, session, "EVT_FAKE_999", 1, 0, 1, P12BingoEventService.AUTO_SELECT).result()
            != 0,
        "unregistered 0x1A4A rejected");
    check(resetBoard(db, session, "EVT_FAKE_999", 1).result() != 0, "unregistered 0x06B3 rejected");
    claimStackReward(db, session, "EVT_FAKE_999", 1);
    check(
        queryInt(db, "SELECT count(*) FROM p12_bingo_board WHERE event_id='EVT_FAKE_999'") == 0,
        "unregistered eventId created no board row");

    // Non-bingo event config key (fatigue_event) must not authorize bingo eventId
    P12EventConfigStore.configureWindow(
        dao, P12EventConfigStore.EVENT_KEY_FATIGUE, true, now - 60_000L, now + 60_000L);
    check(
        useBingoItem(
                db,
                session,
                P12EventConfigStore.EVENT_KEY_FATIGUE,
                1,
                0,
                1,
                P12BingoEventService.AUTO_SELECT)
            .result()
            != 0,
        "fatigue_event key does not authorize bingo draw");

    // Disabled / future / expired windows rejected
    P12BingoEventService.registerEventWindow(dao, "EVT_DISABLED", false, now - 60_000L, now + 60_000L);
    P12BingoEventService.registerEventWindow(dao, "EVT_FUTURE", true, now + 60_000L, now + 120_000L);
    P12BingoEventService.registerEventWindow(dao, "EVT_EXPIRED", true, now - 120_000L, now - 60_000L);
    for (String inactiveId : List.of("EVT_DISABLED", "EVT_FUTURE", "EVT_EXPIRED")) {
      check(queryBingoData(db, session, inactiveId).result() != 0, inactiveId + " query rejected");
      check(
          useBingoItem(db, session, inactiveId, 1, 0, 1, P12BingoEventService.AUTO_SELECT).result()
              != 0,
          inactiveId + " draw rejected");
      check(
          queryInt(db, "SELECT count(*) FROM p12_bingo_board WHERE event_id='" + inactiveId + "'")
              == 0,
          inactiveId + " created no board row");
    }

    // MAX_RESET_COUNT = 20 cannot be bypassed by resetting again or switching to a forged eventId
    try (Connection connection = db.open();
        PreparedStatement insertCap =
            connection.prepareStatement(
                "INSERT INTO p12_bingo_board "
                    + "(character_id, event_id, board_number, opened_mask, claimed_line_mask, "
                    + "stack_reward_mask, reset_count, updated_at) "
                    + "VALUES (7001, 'EVT_RESET_CAP', 21, 31, 1, 0, ?, ?)")) {
      insertCap.setInt(1, P12BingoEventService.MAX_RESET_COUNT);
      insertCap.setLong(2, now);
      insertCap.executeUpdate();
    }
    check(
        resetBoard(db, session, "EVT_RESET_CAP", 21).result() != 0,
        "reset rejected at MAX_RESET_COUNT = 20");
    check(
        useBingoItem(db, session, "EVT_FAKE_BYPASS_21", 1, 0, 1, P12BingoEventService.AUTO_SELECT)
            .result()
            != 0,
        "forged eventId cannot bypass MAX_RESET_COUNT");
    check(
        queryInt(db, "SELECT count(*) FROM p12_bingo_board WHERE event_id='EVT_FAKE_BYPASS_21'")
            == 0,
        "forged bypass eventId created no board row");
  }

  private static void verifyConcurrentLastTicketDraw(Path concurrentDbPath) throws Exception {
    try (Database db = new Database(concurrentDbPath.toString())) {
      try {
        seedStockInventory(db, 7002);
        try (Connection connection = db.open();
            Statement statement = connection.createStatement()) {
          statement.execute(
              "UPDATE character_inventory SET stack_count = 1 "
                  + "WHERE character_id = 7002 AND slot_index = 1");
        }
        registerActiveEvents(db, "EVT_CONCURRENT");
        Session session = makeSession(7002);
        int threads = 6;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<Integer>> futures = new ArrayList<>();
        try {
          for (int i = 0; i < threads; i++) {
            futures.add(
                pool.submit(
                    () -> {
                      ready.countDown();
                      start.await();
                      return useBingoItem(
                              db, session, "EVT_CONCURRENT", 1, 0, 1, P12BingoEventService.AUTO_SELECT)
                          .result();
                    }));
          }
          check(ready.await(5, TimeUnit.SECONDS), "concurrent workers ready");
          start.countDown();
          int successes = 0;
          int rejections = 0;
          for (Future<Integer> future : futures) {
            if (future.get(10, TimeUnit.SECONDS) == 0) {
              successes++;
            } else {
              rejections++;
            }
          }
          check(successes == 1 && rejections == threads - 1, "only 1 concurrent draw consumes last ticket");
        } finally {
          pool.shutdownNow();
        }
        check(
            queryInt(
                    db,
                    "SELECT count(*) FROM character_inventory WHERE character_id=7002 AND slot_index=1")
                == 0,
            "last ticket row deleted after single winning draw");
        int openedMask =
            queryInt(db, "SELECT opened_mask FROM p12_bingo_board WHERE event_id='EVT_CONCURRENT'");
        check(Integer.bitCount(openedMask) == 1, "exactly 1 cell opened across concurrent draws");
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
      }
    }
  }

  private static void verifyWindowSwitchAndClockRollback(Path clockDbPath) throws Exception {
    long base = 1_800_000_000_000L;
    AtomicLong fakeNow = new AtomicLong(base + 5_000L);
    P12BingoEventService.setClockForTesting(fakeNow::get);
    try (Database db = new Database(clockDbPath.toString())) {
      try {
        seedStockInventory(db, 7003);
        P12WaveStateDao dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
        P12BingoEventService.registerEventWindow(dao, "EVT_WIN_A", true, base, base + 10_000L);
        P12BingoEventService.registerEventWindow(
            dao, "EVT_WIN_B", true, base + 20_000L, base + 30_000L);
        Session session = makeSession(7003);

        // At base + 5s: EVT_WIN_A active, EVT_WIN_B not yet started
        check(
            useBingoItem(db, session, "EVT_WIN_A", 1, 0, 1, P12BingoEventService.AUTO_SELECT).result()
                == 0,
            "EVT_WIN_A active at +5s");
        check(
            useBingoItem(db, session, "EVT_WIN_B", 1, 0, 1, P12BingoEventService.AUTO_SELECT).result()
                != 0,
            "EVT_WIN_B rejected before start at +5s");

        // Advance to base + 15s (between windows): both rejected
        fakeNow.set(base + 15_000L);
        check(
            useBingoItem(db, session, "EVT_WIN_A", 1, 0, 1, P12BingoEventService.AUTO_SELECT).result()
                != 0,
            "EVT_WIN_A rejected after end_at at +15s");
        check(
            useBingoItem(db, session, "EVT_WIN_B", 1, 0, 1, P12BingoEventService.AUTO_SELECT).result()
                != 0,
            "EVT_WIN_B rejected before start at +15s");

        // Advance to base + 25s: EVT_WIN_B active, EVT_WIN_A expired
        fakeNow.set(base + 25_000L);
        check(
            useBingoItem(db, session, "EVT_WIN_B", 1, 0, 1, P12BingoEventService.AUTO_SELECT).result()
                == 0,
            "EVT_WIN_B active at +25s");
        check(
            useBingoItem(db, session, "EVT_WIN_A", 1, 0, 1, P12BingoEventService.AUTO_SELECT).result()
                != 0,
            "EVT_WIN_A stays expired at +25s");

        // Clock rollback to base + 5s must NOT reopen expired EVT_WIN_A
        fakeNow.set(base + 5_000L);
        check(
            useBingoItem(db, session, "EVT_WIN_A", 1, 0, 1, P12BingoEventService.AUTO_SELECT).result()
                != 0,
            "clock rollback to +5s cannot bypass EVT_WIN_A end_at");

        // Advance to base + 35s (EVT_WIN_B expired), then roll back to +25s -> must remain rejected
        fakeNow.set(base + 35_000L);
        check(
            useBingoItem(db, session, "EVT_WIN_B", 1, 0, 1, P12BingoEventService.AUTO_SELECT).result()
                != 0,
            "EVT_WIN_B rejected at +35s");
        fakeNow.set(base + 25_000L);
        check(
            useBingoItem(db, session, "EVT_WIN_B", 1, 0, 1, P12BingoEventService.AUTO_SELECT).result()
                != 0,
            "clock rollback to +25s cannot bypass EVT_WIN_B end_at");
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
      }
    } finally {
      P12BingoEventService.setClockForTesting(null);
    }
  }

  private static void seedStockInventory(Database db, int characterId) throws Exception {
    try (Connection connection = db.open();
        Statement statement = connection.createStatement()) {
      statement.execute(
          "CREATE TABLE IF NOT EXISTS game_character("
              + "id INTEGER PRIMARY KEY, account_id INTEGER, name TEXT, level INTEGER NOT NULL DEFAULT 60)");
      statement.execute(
          "CREATE TABLE IF NOT EXISTS character_inventory("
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
              + "enhance_level INTEGER NOT NULL DEFAULT 0,"
              + "option_choice TEXT NOT NULL DEFAULT '',"
              + "tab INTEGER NOT NULL DEFAULT 0)");
      statement.execute(
          "CREATE TABLE IF NOT EXISTS character_inventory_expansion("
              + "character_id INTEGER PRIMARY KEY, paid_expand_level INTEGER NOT NULL DEFAULT 0)");
      statement.execute(
          "CREATE TABLE IF NOT EXISTS InventoryExtendLevelInfo("
              + "src_file TEXT, ExpandLevel INTEGER, SlotSize INTEGER, CashInventoryNumber INTEGER)");
      statement.execute(
          "INSERT OR IGNORE INTO InventoryExtendLevelInfo VALUES ('GeneralInfo_CN.xml', 1, 24, 0)");
      statement.execute(
          "CREATE TABLE IF NOT EXISTS inventory_tab_map("
              + "code TEXT PRIMARY KEY, tab_value INTEGER NOT NULL, scope TEXT NOT NULL)");
      statement.execute("INSERT OR IGNORE INTO inventory_tab_map VALUES ('MATERIAL', 2, 'ROLE')");
      statement.execute(
          "CREATE TABLE IF NOT EXISTS ItemInfo("
              + "row_id INTEGER PRIMARY KEY, Id TEXT NOT NULL, InventoryTab TEXT NOT NULL, "
              + "MaxStackCount INTEGER NOT NULL, MaxPossessionLimit INTEGER NOT NULL, "
              + "Grade TEXT NOT NULL, EquipInfo_MaxDurability REAL NOT NULL)");
      statement.execute(
          "INSERT OR IGNORE INTO ItemInfo VALUES "
              + "(101, 'Event_Bind_EnhanceStone', 'MATERIAL', 99, 99, 'RARE', 100.0), "
              + "(102, 'Event_OnTime_Box', 'MATERIAL', 99, 99, 'RARE', 100.0)");
      try (PreparedStatement insertChar =
          connection.prepareStatement(
              "INSERT OR IGNORE INTO game_character(id, account_id, name) VALUES (?, 1001, 'BingoHero')")) {
        insertChar.setInt(1, characterId);
        insertChar.executeUpdate();
      }
      insertInventoryRow(
          connection, characterId, 100, 0, 9001, P12BingoEventService.SELECT_TICKET_ITEM_ID, 10, 0);
      insertInventoryRow(
          connection, characterId, 101, 1, 9002, P12BingoEventService.NORMAL_TICKET_ITEM_ID, 5, 0);
      insertInventoryRow(connection, characterId, 102, 2, 9003, "Cheap_Potion", 50, 0);
      insertInventoryRow(
          connection, characterId, 103, 3, 9004, P12BingoEventService.NORMAL_TICKET_ITEM_ID, 2, 1);
    }
  }

  private static void insertInventoryRow(
      Connection connection,
      int characterId,
      int slotKey,
      int slotIndex,
      int serial,
      String itemId,
      int stackCount,
      int equipped)
      throws Exception {
    try (PreparedStatement insertItem =
        connection.prepareStatement(
            "INSERT INTO character_inventory "
                + "(character_id, slot_key, slot_index, item_serial, item_id, stack_count, equipped, tab) "
                + "VALUES (?, ?, ?, ?, ?, ?, ?, 0)")) {
      insertItem.setInt(1, characterId);
      insertItem.setInt(2, slotKey);
      insertItem.setInt(3, slotIndex);
      insertItem.setInt(4, serial);
      insertItem.setString(5, itemId);
      insertItem.setInt(6, stackCount);
      insertItem.setInt(7, equipped);
      insertItem.executeUpdate();
    }
  }

  private static void verifyMissingInventoryTableFailClosed(Path missingInvDbPath) throws Exception {
    try (Database db = new Database(missingInvDbPath.toString())) {
      try {
        registerActiveEvents(db, "EVT_NO_INV");
        Session session = makeSession(7004);
        DecodedItemUse autoRes =
            useBingoItem(db, session, "EVT_NO_INV", 1, 0, 0, P12BingoEventService.AUTO_SELECT);
        check(autoRes.result() != 0, "missing character_inventory rejects AUTO_SELECT draw");
        DecodedItemUse selectRes = useBingoItem(db, session, "EVT_NO_INV", 1, 0, 0, 0);
        check(selectRes.result() != 0, "missing character_inventory rejects client-selected draw");
        check(
            queryInt(db, "SELECT count(*) FROM p12_bingo_board WHERE event_id='EVT_NO_INV'") == 0,
            "missing character_inventory creates 0 board rows");
        check(
            queryInt(db, "SELECT count(*) FROM p12_bingo_reward_ledger WHERE event_id='EVT_NO_INV'")
                == 0,
            "missing character_inventory creates 0 reward ledger rows");

        // Pre-seed a board with 1 completed line and verify 0x20C3 fails closed without mutating mask/ledger.
        try (Connection connection = db.open();
            Statement statement = connection.createStatement()) {
          statement.execute(
              "INSERT INTO p12_bingo_board "
                  + "(character_id, event_id, board_number, opened_mask, claimed_line_mask, stack_reward_mask, reset_count, updated_at) "
                  + "VALUES (7004, 'EVT_NO_INV', 1, 31, 1, 0, 0, 1000)");
        }
        P12WaveStateDao dao = new P12WaveStateDao(db);
        boolean stackRejected = false;
        try {
          P12BingoEventService.handle(
              dao,
              session.characterId(),
              P12EventSessionService.OP_EVENT_BINGO_STACK_REWARD,
              encodeStackRewardReq("EVT_NO_INV", 1),
              new HashMap<>());
        } catch (P12WaveStateDao.BusinessRejectionException expected) {
          stackRejected = true;
        }
        check(stackRejected, "missing character_inventory rejects 0x20C3 stack reward");
        check(
            queryInt(
                    db,
                    "SELECT stack_reward_mask FROM p12_bingo_board "
                        + "WHERE character_id=7004 AND event_id='EVT_NO_INV'")
                == 0,
            "missing character_inventory rolls back stack_reward_mask");
        check(
            queryInt(db, "SELECT count(*) FROM p12_bingo_reward_ledger WHERE event_id='EVT_NO_INV'")
                == 0,
            "missing character_inventory rolls back 0x20C3 reward ledger");
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
      }
    }
  }

  private static void verifyExpiredTicketAndConfigHardening(Path expiryDbPath) throws Exception {
    try (Database db = new Database(expiryDbPath.toString())) {
      try {
        P12WaveStateDao dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
        // 1. isEventActiveInTx on DB without p12_event_config returns false without creating table
        try (Connection connection = db.open()) {
          check(
              !P12EventConfigStore.isEventActiveInTx(connection, "bingo:EVT_NO_TBL", System.currentTimeMillis()),
              "isEventActiveInTx returns false when p12_event_config missing");
          check(
              queryInt(db, "SELECT count(*) FROM sqlite_master WHERE type='table' AND name='p12_event_config'")
                  == 0,
              "isEventActiveInTx does not create p12_event_config table");
        }

        // 2. configureWindow rejects inverted startAt > endAt
        long now = System.currentTimeMillis();
        boolean invertedRejected = false;
        try {
          P12EventConfigStore.configureWindow(dao, "bingo:EVT_INVERTED", true, now + 60_000L, now - 60_000L);
        } catch (IllegalArgumentException expected) {
          invertedRejected = expected.getMessage().contains("invalid inverted event window");
        }
        check(invertedRejected, "configureWindow rejects inverted event window");

        // 3. Seed inventory with expire_time column: expired ticket rejected, valid/permanent accepted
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
                  + "tab INTEGER NOT NULL DEFAULT 0,"
                  + "expire_time TEXT DEFAULT '')");
          statement.execute("INSERT INTO game_character VALUES (7005, 1005, 'ExpiryHero')");
          statement.execute(
              "INSERT INTO character_inventory "
                  + "(character_id, slot_key, slot_index, item_serial, item_id, stack_count, equipped, tab, expire_time) "
                  + "VALUES (7005, 100, 0, 9101, '" + P12BingoEventService.NORMAL_TICKET_ITEM_ID
                  + "', 3, 0, 0, '2000-01-01 00:00:00')");
          statement.execute(
              "INSERT INTO character_inventory "
                  + "(character_id, slot_key, slot_index, item_serial, item_id, stack_count, equipped, tab, expire_time) "
                  + "VALUES (7005, 101, 1, 9102, '" + P12BingoEventService.NORMAL_TICKET_ITEM_ID
                  + "', 2, 0, 0, '2099-01-01 00:00:00')");
          statement.execute(
              "INSERT INTO character_inventory "
                  + "(character_id, slot_key, slot_index, item_serial, item_id, stack_count, equipped, tab, expire_time) "
                  + "VALUES (7005, 102, 2, 9103, '" + P12BingoEventService.SELECT_TICKET_ITEM_ID
                  + "', 1, 0, 0, '')");
        }
        registerActiveEvents(db, "EVT_EXPIRY");
        Session session = makeSession(7005);

        DecodedItemUse expiredAttempt =
            useBingoItem(db, session, "EVT_EXPIRY", 1, 0, 0, P12BingoEventService.AUTO_SELECT);
        check(expiredAttempt.result() != 0, "expired bingo ticket rejected");
        check(
            queryInt(db, "SELECT stack_count FROM character_inventory WHERE character_id=7005 AND slot_index=0")
                == 3,
            "expired bingo ticket stack unchanged");
        check(
            queryInt(db, "SELECT count(*) FROM p12_bingo_board WHERE event_id='EVT_EXPIRY'") == 0,
            "expired bingo ticket creates no board row");

        DecodedItemUse futureValid =
            useBingoItem(db, session, "EVT_EXPIRY", 1, 0, 1, P12BingoEventService.AUTO_SELECT);
        check(futureValid.result() == 0, "unexpired future bingo ticket accepted");
        check(
            queryInt(db, "SELECT stack_count FROM character_inventory WHERE character_id=7005 AND slot_index=1")
                == 1,
            "unexpired future bingo ticket decremented");

        int targetCell = futureValid.selectedNumber() == 0 ? 1 : 0;
        DecodedItemUse permanentSelect = useBingoItem(db, session, "EVT_EXPIRY", 1, 0, 2, targetCell);
        check(permanentSelect.result() == 0, "permanent select bingo ticket accepted");
        check(
            queryInt(db, "SELECT count(*) FROM character_inventory WHERE character_id=7005 AND slot_index=2")
                == 0,
            "permanent select bingo ticket deleted after last use");

        // 4. Directly inserted inverted row rejected by isEventActiveInTx
        try (Connection connection = db.open();
            PreparedStatement insertInv =
                connection.prepareStatement(
                    "INSERT INTO p12_event_config(event_key, enabled, start_at, end_at, updated_at) "
                        + "VALUES ('bingo:EVT_DB_INVERTED', 1, ?, ?, ?)")) {
          insertInv.setLong(1, now + 60_000L);
          insertInv.setLong(2, now - 60_000L);
          insertInv.setLong(3, now);
          insertInv.executeUpdate();
          check(
              !P12EventConfigStore.isEventActiveInTx(connection, "bingo:EVT_DB_INVERTED", now),
              "isEventActiveInTx rejects inverted DB row");
        }

        // 5. Process-level monotonic high-water prevents clock rollback from reopening expired window
        try {
          P12EventConfigStore.configureWindow(dao, "EVT_HWM", true, now - 60_000L, now + 60_000L);
          check(P12EventConfigStore.isEventActive(dao, "EVT_HWM"), "EVT_HWM active before high-water jump");
          long jumped = P12EventConfigStore.monotonicNowMillis(now + 120_000L);
          check(jumped >= now + 120_000L, "monotonicNowMillis advances high-water mark");
          check(
              !P12EventConfigStore.isEventActive(dao, "EVT_HWM"),
              "isEventActive respects monotonic high-water after simulated clock rollback");
        } finally {
          P12EventConfigStore.resetHighWaterForTesting();
        }
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
      }
    }
  }

  private static void verifyStackRewardConfigOverrideAndFailClosed(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      try {
        seedStockInventory(db, 7006);
        registerActiveEvents(db, "EVT_CFG_STACK");
        P12WaveStateDao dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
        P12BingoEventService.ensureSchema(db);
        // Seed board with 4 completed lines (mask 0x0F -> 4 bits)
        try (Connection connection = db.open();
            Statement statement = connection.createStatement()) {
          statement.execute(
              "INSERT INTO p12_bingo_board "
                  + "(character_id, event_id, board_number, opened_mask, claimed_line_mask, "
                  + "stack_reward_mask, reset_count, updated_at) "
                  + "VALUES (7006, 'EVT_CFG_STACK', 1, 31, 15, 0, 0, 1000)");
        }
        // 1. Configure override for threshold 2 -> Event_OnTime_Box x3
        P12BingoEventService.configureStackReward(dao, "EVT_CFG_STACK", 2, "Event_OnTime_Box", 3);
        Map<String, Object> overrideOut = new HashMap<>();
        P12BingoEventService.handle(
            dao,
            7006,
            P12EventSessionService.OP_EVENT_BINGO_STACK_REWARD,
            encodeStackRewardReq("EVT_CFG_STACK", 2),
            overrideOut);
        check(
            queryInt(
                    db,
                    "SELECT COALESCE(SUM(stack_count), 0) FROM character_inventory "
                        + "WHERE character_id=7006 AND item_id='Event_OnTime_Box'")
                == 3,
            "configured stack:2 override granted Event_OnTime_Box x3");
        check(
            queryInt(
                    db,
                    "SELECT quantity FROM p12_bingo_reward_ledger "
                        + "WHERE character_id=7006 AND event_id='EVT_CFG_STACK' "
                        + "AND reward_key='stack:2' AND reward_item_id='Event_OnTime_Box'")
                == 3,
            "configured stack:2 override recorded in ledger");

        // 2. Unconfigured threshold 1 falls back to default Event_Bind_EnhanceStone x1
        P12BingoEventService.handle(
            dao,
            7006,
            P12EventSessionService.OP_EVENT_BINGO_STACK_REWARD,
            encodeStackRewardReq("EVT_CFG_STACK", 1),
            new HashMap<>());
        check(
            queryInt(
                    db,
                    "SELECT COALESCE(SUM(stack_count), 0) FROM character_inventory "
                        + "WHERE character_id=7006 AND item_id='Event_Bind_EnhanceStone'")
                == 1,
            "default stack:1 granted Event_Bind_EnhanceStone x1");

        // 3. Configured missing catalog item fails closed and rolls back mask & ledger
        P12BingoEventService.configureStackReward(dao, "EVT_CFG_STACK", 3, "Missing_Catalog_Item", 2);
        int maskBeforeMissing =
            queryInt(db, "SELECT stack_reward_mask FROM p12_bingo_board WHERE event_id='EVT_CFG_STACK'");
        boolean missingCfgRejected = false;
        try {
          P12BingoEventService.handle(
              dao,
              7006,
              P12EventSessionService.OP_EVENT_BINGO_STACK_REWARD,
              encodeStackRewardReq("EVT_CFG_STACK", 3),
              new HashMap<>());
        } catch (P12WaveStateDao.BusinessRejectionException expected) {
          missingCfgRejected = true;
        }
        check(missingCfgRejected, "missing catalog override item rejects 0x20C3");
        check(
            queryInt(db, "SELECT stack_reward_mask FROM p12_bingo_board WHERE event_id='EVT_CFG_STACK'")
                == maskBeforeMissing,
            "missing catalog override rolls back stack_reward_mask");
        check(
            queryInt(
                    db,
                    "SELECT count(*) FROM p12_bingo_reward_ledger "
                        + "WHERE event_id='EVT_CFG_STACK' AND reward_key='stack:3'")
                == 0,
            "missing catalog override rolls back ledger");

        // 4. Removing default Event_Bind_EnhanceStone from ItemInfo fails closed on threshold 4
        try (Connection connection = db.open();
            Statement statement = connection.createStatement()) {
          statement.execute("DELETE FROM ItemInfo WHERE Id = 'Event_Bind_EnhanceStone'");
        }
        boolean missingDefaultRejected = false;
        try {
          P12BingoEventService.handle(
              dao,
              7006,
              P12EventSessionService.OP_EVENT_BINGO_STACK_REWARD,
              encodeStackRewardReq("EVT_CFG_STACK", 4),
              new HashMap<>());
        } catch (P12WaveStateDao.BusinessRejectionException expected) {
          missingDefaultRejected = true;
        }
        check(missingDefaultRejected, "missing Event_Bind_EnhanceStone in ItemInfo rejects 0x20C3");
        check(
            queryInt(db, "SELECT stack_reward_mask FROM p12_bingo_board WHERE event_id='EVT_CFG_STACK'")
                == maskBeforeMissing,
            "missing default ItemInfo rolls back stack_reward_mask");
        check(
            queryInt(
                    db,
                    "SELECT count(*) FROM p12_bingo_reward_ledger "
                        + "WHERE event_id='EVT_CFG_STACK' AND reward_key='stack:4'")
                == 0,
            "missing default ItemInfo rolls back ledger");

        // 5. Full inventory fails closed and rolls back mask & ledger
        try (Connection connection = db.open();
            Statement statement = connection.createStatement()) {
          statement.execute(
              "INSERT INTO ItemInfo VALUES "
                  + "(101, 'Event_Bind_EnhanceStone', 'MATERIAL', 99, 99, 'RARE', 100.0)");
          statement.execute("UPDATE InventoryExtendLevelInfo SET SlotSize = 1");
          statement.execute(
              "UPDATE character_inventory SET stack_count = 99 "
                  + "WHERE character_id = 7006 AND item_id = 'Event_Bind_EnhanceStone'");
        }
        boolean fullRejected = false;
        try {
          P12BingoEventService.handle(
              dao,
              7006,
              P12EventSessionService.OP_EVENT_BINGO_STACK_REWARD,
              encodeStackRewardReq("EVT_CFG_STACK", 4),
              new HashMap<>());
        } catch (P12WaveStateDao.BusinessRejectionException expected) {
          fullRejected = true;
        }
        check(fullRejected, "full inventory rejects 0x20C3");
        check(
            queryInt(db, "SELECT stack_reward_mask FROM p12_bingo_board WHERE event_id='EVT_CFG_STACK'")
                == maskBeforeMissing,
            "full inventory rolls back stack_reward_mask");
        check(
            queryInt(
                    db,
                    "SELECT count(*) FROM p12_bingo_reward_ledger "
                        + "WHERE event_id='EVT_CFG_STACK' AND reward_key='stack:4'")
                == 0,
            "full inventory rolls back ledger");
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
      }
    }
  }

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("jfzr-p12-bingo-reg-");
    Path minimalDbPath = tempDir.resolve("bingo-minimal.db");
    Path linesDbPath = tempDir.resolve("bingo-lines.db");
    Path stockDbPath = tempDir.resolve("bingo-stock.db");
    Path concurrentDbPath = tempDir.resolve("bingo-concurrent.db");
    Path clockDbPath = tempDir.resolve("bingo-clock.db");
    Path missingInvDbPath = tempDir.resolve("bingo-noinv.db");
    Path expiryDbPath = tempDir.resolve("bingo-expiry.db");
    Path stackCfgDbPath = tempDir.resolve("bingo-stack-cfg.db");
    Session session = makeSession(7001);
    try {
      try (Database db = new Database(minimalDbPath.toString())) {
        try {
          seedStockInventory(db, 7001);
          try (Connection connection = db.open();
              Statement statement = connection.createStatement()) {
            statement.execute(
                "UPDATE character_inventory SET item_id = '"
                    + P12BingoEventService.NORMAL_TICKET_ITEM_ID
                    + "', stack_count = 30 WHERE character_id = 7001 AND slot_index = 0");
          }
          registerActiveEvents(db, "EVT_READONLY", "EVT_AUTO_25");
          verifyReadOnlyIdempotency(db, session);
          verifyEmptyProbeWindowGate(db, session);
          verify25DrawsDeduplication(db, session);
        } finally {
          P12WaveRouter.shutdownBatchEngine(db);
        }
      }
      try (Database db = new Database(linesDbPath.toString())) {
        try {
          seedStockInventory(db, 7001);
          try (Connection connection = db.open();
              Statement statement = connection.createStatement()) {
            statement.execute(
                "UPDATE character_inventory SET stack_count = 30 "
                    + "WHERE character_id = 7001 AND slot_index = 0");
          }
          registerActiveEvents(db, "EVT_LINES", "EVT_EMPTY_NO_RESET");
          verifyLinesAndStackRewards(db, session);
        } finally {
          P12WaveRouter.shutdownBatchEngine(db);
        }
      }
      verifyReloginAndReset(linesDbPath, session);
      verifyStockInventoryAndAtomicRollback(stockDbPath);
      verifyConcurrentLastTicketDraw(concurrentDbPath);
      verifyWindowSwitchAndClockRollback(clockDbPath);
      verifyMissingInventoryTableFailClosed(missingInvDbPath);
      verifyExpiredTicketAndConfigHardening(expiryDbPath);
      verifyStackRewardConfigOverrideAndFailClosed(stackCfgDbPath);
      System.out.println("{\"p12BingoAssertions\":" + assertions + ",\"status\":\"PASS\"}");
    } finally {
      for (Path path :
          List.of(
              minimalDbPath,
              linesDbPath,
              stockDbPath,
              concurrentDbPath,
              clockDbPath,
              missingInvDbPath,
              expiryDbPath,
              stackCfgDbPath)) {
        Files.deleteIfExists(path);
        Files.deleteIfExists(Path.of(path + "-wal"));
        Files.deleteIfExists(Path.of(path + "-shm"));
      }
      Files.deleteIfExists(tempDir);
    }
  }
}
