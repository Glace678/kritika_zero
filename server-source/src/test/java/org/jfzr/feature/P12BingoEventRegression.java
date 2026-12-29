/* 【模块职责】验证 5x5 宾果活动状态表、只读幂等、25 格去重、12 线单次发奖、重登一致、清盘与异常回滚。
 * 【上游入口与下游输出】独立 main 入口创建隔离 SQLite 库，经 P12WaveRouter 驱动 0xF722/0x1A4A/0x06B3/0x20C3。
 * 【线程模型与不变量】每个用例独占临时库并在退出前关闭批引擎与清理文件；断言失败立即抛出 AssertionError。
 * 【安全修改指南（供人类与轻量 AI 阅读）】以 java -ea org.jfzr.feature.P12BingoEventRegression 运行本回归。
 */

package org.jfzr.feature;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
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
    session.account("BingoTester" + characterId);
    return session;
  }

  private static Packet dispatchOne(Database db, Session session, int opcode, byte[] body) {
    List<Packet> sink = new ArrayList<>();
    boolean handled = P12WaveRouter.dispatch(db, session, new Packet(opcode, body), sink::add);
    check(handled, "route handled op=0x" + Integer.toHexString(opcode));
    return sink.isEmpty() ? null : sink.get(0);
  }

  private static byte[] itemUseBody(
      String eventId, int boardNumber, int tabIndex, int slotIndex, int selectedNumber) {
    return new PacketWriter()
        .bytes(RoleListBuilder.wstr(eventId))
        .u32(boardNumber)
        .u32(tabIndex)
        .u16(slotIndex)
        .u32(selectedNumber)
        .toByteArray();
  }

  private static byte[] stackRewardBody(String eventId, int targetCount) {
    return new PacketWriter()
        .bytes(RoleListBuilder.wstr(eventId))
        .u32(targetCount)
        .toByteArray();
  }

  private static byte[] resetBoardBody(String eventId, int boardNumber) {
    return new PacketWriter()
        .bytes(RoleListBuilder.wstr(eventId))
        .u32(boardNumber)
        .toByteArray();
  }

  private record DecodedBingoData(
      int result,
      String eventId,
      List<Integer> boardNumbers,
      byte[] useCheck,
      byte[] bingoState,
      int stackBingoCount,
      List<Integer> rewardedLines) {}

  private record DecodedItemUse(
      int result,
      int tabIndex,
      int slotIndex,
      int selectedNumber,
      byte[] useCheck,
      byte[] bingoState,
      int bingoStackCount) {}

  private static DecodedBingoData decodeBingoData(byte[] body) {
    PacketReader r = new PacketReader(body);
    int result = (int) r.u32();
    String eventId = readWstr(r);
    List<Integer> boards = readU32Array(r, 4114);
    byte[] useCheck = readU8Array(r, 14593);
    byte[] bingoState = readU8Array(r, 29442);
    int stackCount = (int) r.u32();
    List<Integer> rewarded = readU32Array(r, 8559);
    check(r.remaining() == 0, "BingoDataResult zero unread bytes");
    return new DecodedBingoData(result, eventId, boards, useCheck, bingoState, stackCount, rewarded);
  }

  private static DecodedItemUse decodeItemUse(byte[] body) {
    PacketReader r = new PacketReader(body);
    int result = (int) r.u32();
    int tab = (int) r.u32();
    int slot = (short) r.u16();
    int selected = (int) r.u32();
    byte[] useCheck = readU8Array(r, 14593);
    byte[] bingoState = readU8Array(r, 29442);
    int stackCount = (int) r.u32();
    check(r.remaining() == 0, "BingoItemUseResult zero unread bytes");
    return new DecodedItemUse(result, tab, slot, selected, useCheck, bingoState, stackCount);
  }

  private static String readWstr(PacketReader r) {
    int units = r.u16();
    byte[] raw = r.bytes(units * 2);
    return new String(raw, 0, (units - 1) * 2, java.nio.charset.StandardCharsets.UTF_16LE);
  }

  private static List<Integer> readU32Array(PacketReader r, int expectedTag) {
    check(r.u16() == expectedTag, "array tag matches " + expectedTag);
    check(r.u16() == P12BinaryWireCodec.ARRAY_TYPE_TAG, "array type tag matches");
    int count = (int) r.u32();
    List<Integer> values = new ArrayList<>(count);
    for (int i = 0; i < count; i++) {
      values.add((int) r.u32());
    }
    return values;
  }

  private static byte[] readU8Array(PacketReader r, int expectedTag) {
    check(r.u16() == expectedTag, "u8 array tag matches " + expectedTag);
    check(r.u16() == P12BinaryWireCodec.ARRAY_TYPE_TAG, "u8 array type tag matches");
    int count = (int) r.u32();
    return r.bytes(count);
  }

  private static int scalarInt(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery(sql)) {
      return rs.next() ? rs.getInt(1) : -1;
    }
  }

  private static void verifyCoreLifecycle(Path dir) throws Exception {
    Path dbPath = dir.resolve("bingo-core.db");
    try (Database db = new Database(dbPath.toString())) {
      try {
        Session session = makeSession(8101);
        // 1. Business rejection on fresh DB must NOT roll back p12_bingo_board DDL.
        Packet rejectedFirst =
            dispatchOne(db, session, P12EventSessionService.OP_EVENT_BINGO_USE, new byte[0]);
        check(decodeItemUse(rejectedFirst.body()).result() == 1, "empty 0x1A4A rejected");
        check(
            scalarInt(
                    db,
                    "SELECT count(*) FROM sqlite_master WHERE type='table' AND name='p12_bingo_board'")
                == 1,
            "p12_bingo_board persists after first business rejection");

        // 2. Two consecutive 0xF722 queries are strictly read-only.
        byte[] queryBody = RoleListBuilder.wstr("BINGO_SPRING");
        DecodedBingoData q1 =
            decodeBingoData(
                dispatchOne(db, session, P12EventSessionService.OP_BINGO_DATA, queryBody).body());
        DecodedBingoData q2 =
            decodeBingoData(
                dispatchOne(db, session, P12EventSessionService.OP_BINGO_DATA, queryBody).body());
        check(q1.result() == 0 && q2.result() == 0, "0xF722 succeeds");
        check("BINGO_SPRING".equals(q1.eventId()), "0xF722 preserves real EventId");
        check(q1.boardNumbers().equals(List.of(1)), "initial board number is 1");
        check(q1.bingoState().length == 25 && q1.useCheck().length == 25, "25-cell arrays returned");
        check(q1.stackBingoCount() == 0 && q1.rewardedLines().isEmpty(), "initial lines zero");
        check(scalarInt(db, "SELECT count(*) FROM p12_bingo_board") == 0, "0xF722 inserts 0 rows");
        check(
            scalarInt(
                    db,
                    "SELECT count(*) FROM p12_event_progress WHERE event_key='bingo_opens'")
                == 0,
            "0xF722 does not touch bingo_opens");

        // 3. Auto-draw 25 cells with zero duplicates, 26th draw rejected.
        verifyFullAutoDraw(db, session);

        // 4. Explicit lines (row, col, main diag, anti-diag), single-claim rewards, stack rewards.
        verifyLinesAndStackRewards(db, session);

        // 5. Relog persistence via fresh P12WaveStateDao instance.
        verifyRelogAndReset(db, session);
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
      }
    }
  }

  private static void verifyFullAutoDraw(Database db, Session session) throws Exception {
    Set<Integer> drawn = new HashSet<>();
    for (int step = 0; step < 25; step++) {
      Packet reply =
          dispatchOne(
              db,
              session,
              P12EventSessionService.OP_EVENT_BINGO_USE,
              itemUseBody("BINGO_AUTO", 1, 1, 0, P12BingoEventService.AUTO_DRAW_CELL));
      DecodedItemUse use = decodeItemUse(reply.body());
      check(use.result() == 0, "auto draw step " + step + " accepted");
      check(use.selectedNumber() >= 0 && use.selectedNumber() < 25, "cell in 0..24");
      check(drawn.add(use.selectedNumber()), "no duplicate cell drawn: " + use.selectedNumber());
    }
    check(drawn.size() == 25, "all 25 cells covered");
    P12BingoEventService.BoardState full =
        P12BingoEventService.loadBoard(db, session.characterId(), "BINGO_AUTO");
    check(full.openedMask() == P12BingoEventService.FULL_BOARD_MASK, "all 25 bits set");
    check(full.claimedLineMask() == 0xFFF, "all 12 lines claimed");
    check(
        scalarInt(
                db,
                "SELECT count(*) FROM p12_idempotency_ledger "
                    + "WHERE operation='BINGO_LINE_REWARD' AND idem_key LIKE 'bingo_line:BINGO_AUTO:1:%'")
            == 12,
        "exactly 12 line rewards recorded");

    Packet extra =
        dispatchOne(
            db,
            session,
            P12EventSessionService.OP_EVENT_BINGO_USE,
            itemUseBody("BINGO_AUTO", 1, 1, 0, P12BingoEventService.AUTO_DRAW_CELL));
    check(decodeItemUse(extra.body()).result() == 1, "26th draw rejected on full board");
  }

  private static void verifyLinesAndStackRewards(Database db, Session session) throws Exception {
    String ev = "BINGO_LINES";
    // Row 0: cells 0,1,2,3 -> 0 lines.
    for (int cell = 0; cell < 4; cell++) {
      DecodedItemUse use =
          decodeItemUse(
              dispatchOne(
                      db,
                      session,
                      P12EventSessionService.OP_EVENT_BINGO_USE,
                      itemUseBody(ev, 1, 1, 0, cell))
                  .body());
      check(use.result() == 0 && use.bingoStackCount() == 0, "partial row 0 no line yet");
    }
    // Duplicate explicit cell 2 rejected.
    DecodedItemUse dup =
        decodeItemUse(
            dispatchOne(
                    db, session, P12EventSessionService.OP_EVENT_BINGO_USE, itemUseBody(ev, 1, 1, 0, 2))
                .body());
    check(dup.result() == 1, "duplicate cell 2 rejected");

    // Complete row 0 with cell 4 -> 1 line.
    DecodedItemUse row0 =
        decodeItemUse(
            dispatchOne(
                    db, session, P12EventSessionService.OP_EVENT_BINGO_USE, itemUseBody(ev, 1, 1, 0, 4))
                .body());
    check(row0.result() == 0 && row0.bingoStackCount() == 1, "row 0 yields 1 line");

    // Stack reward for 2 lines rejected; for 1 line accepted once; repeat rejected.
    dispatchOne(db, session, P12EventSessionService.OP_EVENT_BINGO_STACK_REWARD, stackRewardBody(ev, 2));
    check(
        scalarInt(
                db,
                "SELECT count(*) FROM p12_idempotency_ledger WHERE operation='BINGO_STACK_REWARD'")
            == 0,
        "unmet stack reward rejected");
    dispatchOne(db, session, P12EventSessionService.OP_EVENT_BINGO_STACK_REWARD, stackRewardBody(ev, 1));
    dispatchOne(db, session, P12EventSessionService.OP_EVENT_BINGO_STACK_REWARD, stackRewardBody(ev, 1));
    check(
        scalarInt(
                db,
                "SELECT count(*) FROM p12_idempotency_ledger WHERE operation='BINGO_STACK_REWARD'")
            == 1,
        "stack reward granted exactly once");

    // Complete col 0 (5,10,15,20), main diag (6,12,18,24), anti-diag (8,16).
    int[] moreCells = {5, 10, 15, 20, 6, 12, 18, 24, 8, 16};
    for (int cell : moreCells) {
      DecodedItemUse use =
          decodeItemUse(
              dispatchOne(
                      db,
                      session,
                      P12EventSessionService.OP_EVENT_BINGO_USE,
                      itemUseBody(ev, 1, 1, 0, cell))
                  .body());
      check(use.result() == 0, "cell " + cell + " opened");
    }
    DecodedBingoData state =
        decodeBingoData(
            dispatchOne(
                    db, session, P12EventSessionService.OP_BINGO_DATA, RoleListBuilder.wstr(ev))
                .body());
    check(state.stackBingoCount() == 4, "row + col + 2 diagonals = 4 lines");
    check(state.rewardedLines().size() == 4, "RewardedBingoCount has 4 entries");
    check(
        scalarInt(
                db,
                "SELECT count(*) FROM p12_idempotency_ledger "
                    + "WHERE operation='BINGO_LINE_REWARD' AND idem_key LIKE 'bingo_line:BINGO_LINES:1:%'")
            == 4,
        "exactly 4 line rewards in ledger");
  }

  private static void verifyRelogAndReset(Database db, Session session) throws Exception {
    String ev = "BINGO_LINES";
    P12BingoEventService.BoardState beforeRelog =
        P12BingoEventService.loadBoard(db, session.characterId(), ev);
    // Simulate relog with fresh P12WaveStateDao instance.
    P12WaveStateDao freshDao = new P12WaveStateDao(db);
    Map<String, Object> overrides = new java.util.LinkedHashMap<>();
    P12BingoEventService.handle(
        freshDao,
        session.characterId(),
        P12EventSessionService.OP_BINGO_DATA,
        RoleListBuilder.wstr(ev),
        overrides);
    check(((Number) overrides.get("StackBingoCount")).intValue() == 4, "relog preserves 4 lines");
    P12BingoEventService.BoardState afterRelog =
        P12BingoEventService.loadBoard(db, session.characterId(), ev);
    check(beforeRelog.equals(afterRelog), "relog board state identical");

    // Reset board 1 -> board 2.
    Packet resetReply =
        dispatchOne(db, session, P12EventSessionService.OP_EVENT_RESET_BOARD, resetBoardBody(ev, 1));
    Map<String, Object> resetDecoded =
        P12BinaryWireCodec.decodeReply(
            P12BinaryWireCodec.route(P12EventSessionService.OP_EVENT_RESET_BOARD),
            resetReply.body());
    check(((Number) resetDecoded.get("Result")).intValue() == 0, "reset succeeds");
    check(((Number) resetDecoded.get("BoardNumber")).intValue() == 2, "board incremented to 2");

    P12BingoEventService.BoardState cleared =
        P12BingoEventService.loadBoard(db, session.characterId(), ev);
    check(
        cleared.boardNumber() == 2
            && cleared.openedMask() == 0
            && cleared.claimedLineMask() == 0
            && cleared.stackRewardMask() == 0
            && cleared.resetCount() == 1,
        "reset cleared masks and incremented counters");

    // Resetting untouched board 2 must be rejected.
    Packet secondReset =
        dispatchOne(db, session, P12EventSessionService.OP_EVENT_RESET_BOARD, resetBoardBody(ev, 2));
    Map<String, Object> secondDecoded =
        P12BinaryWireCodec.decodeReply(
            P12BinaryWireCodec.route(P12EventSessionService.OP_EVENT_RESET_BOARD),
            secondReset.body());
    check(((Number) secondDecoded.get("Result")).intValue() == 1, "empty board reset rejected");
  }

  private static void verifyStockInventoryRollback(Path dir) throws Exception {
    Path dbPath = dir.resolve("bingo-stock.db");
    try (Database db = new Database(dbPath.toString())) {
      try {
        seedStockInventory(db, 8201);
        Session session = makeSession(8201);
        String ev = "BINGO_STOCK";
        // Open cells 0..3 -> consumes 4 of 6 tickets (2 remaining in slot 0).
        for (int cell = 0; cell < 4; cell++) {
          DecodedItemUse use =
              decodeItemUse(
                  dispatchOne(
                          db,
                          session,
                          P12EventSessionService.OP_EVENT_BINGO_USE,
                          itemUseBody(ev, 1, 1, 0, cell))
                      .body());
          check(use.result() == 0, "stock draw cell " + cell + " succeeds");
        }
        check(
            scalarInt(
                    db,
                    "SELECT stack_count FROM character_inventory WHERE character_id=8201 AND slot_index=0")
                == 2,
            "4 tickets consumed, 2 remaining");

        // Fill slot 1 so bag capacity (2) is full -> RewardInventory.give throws Full -> rollback!
        try (Connection conn = db.open();
            Statement st = conn.createStatement()) {
          st.execute(
              "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,"
                  + "item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,tab) "
                  + "VALUES(8201,1,1,1002,0,'Filler_Item',2,'COMMON',0,1,0,1)");
        }
        DecodedItemUse rolledBack =
            decodeItemUse(
                dispatchOne(
                        db,
                        session,
                        P12EventSessionService.OP_EVENT_BINGO_USE,
                        itemUseBody(ev, 1, 1, 0, 4))
                    .body());
        check(rolledBack.result() == 1, "reward failure rejects draw");
        P12BingoEventService.BoardState afterFail =
            P12BingoEventService.loadBoard(db, 8201, ev);
        check(afterFail.openedMask() == 0x0F, "opened_mask rolled back on reward failure");
        check(afterFail.claimedLineMask() == 0, "claimed_line_mask rolled back on reward failure");
        check(
            scalarInt(
                    db,
                    "SELECT stack_count FROM character_inventory WHERE character_id=8201 AND slot_index=0")
                == 2,
            "ticket stack_count rolled back on reward failure");
        check(
            scalarInt(db, "SELECT count(*) FROM p12_idempotency_ledger WHERE character_id=8201")
                == 0,
            "reward ledger rolled back on reward failure");

        // Free slot 1 and retry cell 4 -> succeeds, ticket drops 2 -> 1, line reward granted!
        try (Connection conn = db.open();
            Statement st = conn.createStatement()) {
          st.execute("DELETE FROM character_inventory WHERE character_id=8201 AND slot_index=1");
        }
        DecodedItemUse committed =
            decodeItemUse(
                dispatchOne(
                        db,
                        session,
                        P12EventSessionService.OP_EVENT_BINGO_USE,
                        itemUseBody(ev, 1, 1, 0, 4))
                    .body());
        check(committed.result() == 0 && committed.bingoStackCount() == 1, "retry succeeds");
        check(
            scalarInt(
                    db,
                    "SELECT stack_count FROM character_inventory WHERE character_id=8201 AND item_id='Event_Bingo_Ticket'")
                == 1,
            "ticket consumed down to 1");
        check(
            scalarInt(
                    db,
                    "SELECT COALESCE(SUM(stack_count),0) FROM character_inventory "
                        + "WHERE character_id=8201 AND item_id='"
                        + P12BingoEventService.LINE_REWARD_ITEM_ID
                        + "'")
                == 1,
            "real line reward granted to character_inventory");
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
      }
    }
  }

  private static void seedStockInventory(Database db, int characterId) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE game_character(id INTEGER PRIMARY KEY, account_id INTEGER, name TEXT, level INTEGER)");
      st.execute(
          "INSERT INTO game_character VALUES(" + characterId + ", 1, 'BingoStockTester', 60)");
      st.execute(
          "CREATE TABLE character_inventory_expansion(character_id INTEGER PRIMARY KEY, paid_expand_level INTEGER)");
      st.execute(
          "CREATE TABLE InventoryExtendLevelInfo(ExpandLevel INTEGER, SlotSize INTEGER, "
              + "CashInventoryNumber INTEGER, src_file TEXT)");
      st.execute("INSERT INTO InventoryExtendLevelInfo VALUES(1, 2, 0, 'GeneralInfo_CN.xml')");
      st.execute("CREATE TABLE inventory_tab_map(code TEXT PRIMARY KEY, tab_value INTEGER, scope TEXT)");
      st.execute("INSERT INTO inventory_tab_map VALUES('CONSUME', 1, 'ROLE')");
      st.execute(
          "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, InventoryTab TEXT, "
              + "MaxStackCount INTEGER, MaxPossessionLimit INTEGER, Grade TEXT, EquipInfo_MaxDurability REAL)");
      st.execute(
          "INSERT INTO ItemInfo VALUES(101, '"
              + P12BingoEventService.LINE_REWARD_ITEM_ID
              + "', 'CONSUME', 99, 0, 'RARE', 0.0)");
      st.execute(
          "CREATE TABLE character_inventory("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, "
              + "slot_key INTEGER NOT NULL, slot_index INTEGER NOT NULL, "
              + "item_serial INTEGER NOT NULL, item_serial_hi INTEGER NOT NULL DEFAULT 0, "
              + "item_id TEXT NOT NULL, item_row_id INTEGER NOT NULL, grade TEXT, "
              + "durability REAL DEFAULT 0, stack_count INTEGER NOT NULL, "
              + "equipped INTEGER NOT NULL DEFAULT 0, tab INTEGER NOT NULL DEFAULT 1, "
              + "option_choice TEXT)");
      st.execute(
          "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,"
              + "item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,tab) "
              + "VALUES(" + characterId + ", 0, 0, 1001, 0, 'Event_Bingo_Ticket', 1, 'COMMON', 0, 6, 0, 1)");
    }
  }

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("jfzr-p12-bingo-regression-");
    try {
      verifyCoreLifecycle(dir);
      verifyStockInventoryRollback(dir);
      System.out.println("{\"p12BingoAssertions\":" + assertions + ",\"status\":\"PASS\"}");
    } finally {
      try (var walk = Files.walk(dir)) {
        walk.sorted(java.util.Comparator.reverseOrder())
            .forEach(
                p -> {
                  try {
                    Files.deleteIfExists(p);
                  } catch (Exception ignored) {
                  }
                });
      }
    }
  }
}
