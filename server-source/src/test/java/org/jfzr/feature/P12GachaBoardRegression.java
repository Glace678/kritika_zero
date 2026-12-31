/* 【模块职责】定向回归扭蛋翻牌板（0xE93B/0x8001/0x5F92）的不重复抽满、满格拒绝、重置上限、重登保持与异常回滚。
 * 【上游入口与下游输出】创建隔离临时 SQLite 库，通过 P12WaveRouter 派发协议并解码 S2C 验证持久化与发奖一致性。
 * 【线程模型与不变量】所有用例独占临时数据库并在 finally 清理，不读写玩家正式存档。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改 P12GachaBoardService 后以 java -ea 运行本类 main。
 */

package org.jfzr.feature;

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
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.RewardInventory;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;

public final class P12GachaBoardRegression {
  private static int assertions;

  private P12GachaBoardRegression() {}

  private static void check(boolean condition, String label) {
    assertions++;
    if (!condition) {
      throw new AssertionError("P12GachaBoardRegression failed: " + label);
    }
  }

  private static Session makeSession(int characterId, String account) {
    Session session = new Session("gacha-test-" + characterId, null, null);
    session.characterId(characterId);
    session.playerSerial(characterId + 1000);
    session.account(account);
    return session;
  }

  private static Packet dispatchOne(Database db, Session session, int opcode, byte[] body) {
    List<Packet> sink = new ArrayList<>();
    boolean handled = P12WaveRouter.dispatch(db, session, new Packet(opcode, body), sink::add);
    check(handled, "route handled op=0x" + Integer.toHexString(opcode));
    check(sink.size() == 1, "single reply op=0x" + Integer.toHexString(opcode));
    P12BinaryWireCodec.RouteSchema schema = P12BinaryWireCodec.route(opcode);
    check(sink.get(0).opcode() == schema.s2cOpcode(), "s2c opcode matches schema");
    return sink.get(0);
  }

  private static Map<String, Object> pick(Database db, Session session, byte[] body) {
    Packet reply = dispatchOne(db, session, P12EventSessionService.OP_EVENT_GACHA_PICK, body);
    return P12BinaryWireCodec.decodeReply(
        P12BinaryWireCodec.route(P12EventSessionService.OP_EVENT_GACHA_PICK), reply.body());
  }

  private record WireCell(int index, int rewardLevel, boolean opened, String itemId, int stackCount) {}

  private record WireRewardInfo(int rewardLevel, String itemId, int stackCount, int total, int remaining) {}

  private record WireBoardReply(int result, List<WireCell> cells, List<WireRewardInfo> rewardInfos, int resetCount) {}

  private static WireBoardReply decodeBoardReply(byte[] body, boolean hasResetCount) {
    PacketReader reader = new PacketReader(body);
    int result = (int) reader.u32();
    check(reader.u16() == 21171 && reader.u16() == P12BinaryWireCodec.ARRAY_TYPE_TAG, "Cells array header");
    int cellCount = (int) reader.u32();
    List<WireCell> cells = new ArrayList<>(cellCount);
    for (int i = 0; i < cellCount; i++) {
      check(reader.u16() == P12BinaryWireCodec.itemTag16(i), "Cells item tag " + i);
      check(reader.u16() == P12GachaBoardService.CELL_STRUCT_TYPE16, "Cells struct type16");
      int idx = (int) reader.u32();
      int lvl = (int) reader.u32();
      boolean opened = reader.u8() == 1;
      String itemId = readWstr(reader);
      int stack = (int) reader.u32();
      cells.add(new WireCell(idx, lvl, opened, itemId, stack));
    }
    check(reader.u16() == 54071 && reader.u16() == P12BinaryWireCodec.ARRAY_TYPE_TAG, "RewardInfos array header");
    int infoCount = (int) reader.u32();
    List<WireRewardInfo> infos = new ArrayList<>(infoCount);
    for (int i = 0; i < infoCount; i++) {
      check(reader.u16() == P12BinaryWireCodec.itemTag16(i), "RewardInfos item tag " + i);
      check(reader.u16() == P12GachaBoardService.REWARD_INFO_TYPE16, "RewardInfos struct type16");
      int lvl = (int) reader.u32();
      String itemId = readWstr(reader);
      int stack = (int) reader.u32();
      int total = (int) reader.u32();
      int remaining = (int) reader.u32();
      infos.add(new WireRewardInfo(lvl, itemId, stack, total, remaining));
    }
    int resetCount = hasResetCount ? (int) reader.u32() : 0;
    check(reader.remaining() == 0, "board reply 0 unread bytes");
    return new WireBoardReply(result, cells, infos, resetCount);
  }

  private static String readWstr(PacketReader reader) {
    int units = reader.u16();
    byte[] raw = reader.bytes(units * 2);
    return new String(raw, 0, raw.length - 2, java.nio.charset.StandardCharsets.UTF_16LE);
  }

  private static int scalarInt(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement stmt = conn.createStatement();
        ResultSet rs = stmt.executeQuery(sql)) {
      check(rs.next(), "scalar query returned row: " + sql);
      return rs.getInt(1);
    }
  }

  private static void activateEvent(Database db, String eventId) {
    P12WaveStateDao dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
    P12GachaBoardService.configureEventWindow(dao, eventId, true, 0L, 0L);
  }

  private static void assertUnopenedCellsMasked(List<WireCell> cells, String label) {
    for (WireCell cell : cells) {
      if (!cell.opened()) {
        check(
            cell.rewardLevel() == 0 && cell.itemId().isEmpty() && cell.stackCount() == 0,
            label + " unopened cell #" + cell.index() + " masked");
      } else {
        check(
            cell.rewardLevel() >= 1
                && cell.rewardLevel() <= 4
                && !cell.itemId().isEmpty()
                && cell.stackCount() > 0,
            label + " opened cell #" + cell.index() + " reveals real reward");
      }
    }
  }

  private static void verifyReadOnlyAndFull16PickAndResetLimits(Database db) throws Exception {
    seedInventoryTables(db);
    seedGachaTickets(db, 9001, 50);
    Session session = makeSession(9001, "GachaTester");
    String eventId = "EVT_SPRING_GACHA";
    activateEvent(db, P12GachaBoardService.DEFAULT_EVENT_ID);
    activateEvent(db, eventId);
    byte[] eventBody = RoleListBuilder.wstr(eventId);

    // 1. Read-only 0xE93B (empty body and explicit eventId) must not write DB.
    Packet emptyGet = dispatchOne(db, session, P12EventSessionService.OP_EVENT_GACHA_GET, new byte[0]);
    Map<String, Object> emptyDec = P12BinaryWireCodec.decodeReply(
        P12BinaryWireCodec.route(P12EventSessionService.OP_EVENT_GACHA_GET), emptyGet.body());
    check(((Number) emptyDec.get("Result")).intValue() == 0, "0xE93B empty body returns Result=0");

    Packet fullGet = dispatchOne(db, session, P12EventSessionService.OP_EVENT_GACHA_GET, eventBody);
    WireBoardReply initialBoard = decodeBoardReply(fullGet.body(), false);
    check(initialBoard.result() == 0 && initialBoard.cells().size() == 16, "0xE93B returns 16 cells");
    check(initialBoard.cells().stream().noneMatch(WireCell::opened), "0xE93B all 16 cells unopened");
    assertUnopenedCellsMasked(initialBoard.cells(), "initial 0xE93B");
    check(initialBoard.rewardInfos().size() == 4, "0xE93B returns 4 reward tiers");
    check(
        initialBoard.rewardInfos().stream().mapToInt(WireRewardInfo::remaining).sum() == 16,
        "0xE93B RewardInfos aggregate remaining == 16");
    check(
        scalarInt(db, "SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name='p12_gacha_board'") == 0,
        "0xE93B read-only did not mutate database");

    // 2. Reset before any pick must be rejected.
    Packet earlyReset = dispatchOne(db, session, P12EventSessionService.OP_EVENT_GACHA_RESET, eventBody);
    WireBoardReply earlyResetDec = decodeBoardReply(earlyReset.body(), true);
    check(
        earlyResetDec.result() == P12GachaBoardService.ERR_RESET_CONDITION_NOT_MET
            && earlyResetDec.resetCount() == 0,
        "0x5F92 rejected before opening any cell");

    // 3. Pick all 16 cells via 0x8001: must produce 16 unique indices 0..15 with real rewards.
    Set<Integer> seenIndices = new HashSet<>();
    for (int step = 0; step < 16; step++) {
      Map<String, Object> picked = pick(db, session, eventBody);
      check(((Number) picked.get("Result")).intValue() == 0, "pick #" + step + " succeeded");
      check(Boolean.TRUE.equals(picked.get("IsOpened")), "pick #" + step + " IsOpened=true");
      int idx = ((Number) picked.get("Index")).intValue();
      int lvl = ((Number) picked.get("RewardLevel")).intValue();
      String itemId = (String) picked.get("ItemId");
      int count = ((Number) picked.get("ItemStackCount")).intValue();
      check(idx >= 0 && idx < 16, "pick index in range 0..15");
      check(seenIndices.add(idx), "pick index unique (no duplicate): " + idx);
      check(lvl >= 1 && lvl <= 4 && !itemId.isEmpty() && count > 0, "real reward item returned");
    }
    check(seenIndices.size() == 16, "all 16 unique cells opened");
    check(
        scalarInt(db, "SELECT opened_mask FROM p12_gacha_board WHERE character_id=9001 AND event_id='" + eventId + "'")
            == 0xFFFF,
        "persisted opened_mask == 0xFFFF");
    check(
        scalarInt(db, "SELECT COUNT(*) FROM p12_gacha_board_reward_ledger WHERE character_id=9001") == 16,
        "16 reward ledger rows recorded");

    // 4. 17th pick on full board must be rejected.
    Map<String, Object> pick17 = pick(db, session, eventBody);
    check(
        ((Number) pick17.get("Result")).intValue() == P12GachaBoardService.ERR_BOARD_FULL
            && Boolean.FALSE.equals(pick17.get("IsOpened")),
        "17th pick rejected with ERR_BOARD_FULL");
    check(
        scalarInt(db, "SELECT COUNT(*) FROM p12_gacha_board_reward_ledger WHERE character_id=9001") == 16,
        "rejected 17th pick did not write reward ledger");

    // 5. Reset after full clear succeeds up to max_reset_count (3), then rejects.
    for (int resetNum = 1; resetNum <= P12GachaBoardService.DEFAULT_MAX_RESET_COUNT; resetNum++) {
      Packet resetPkt = dispatchOne(db, session, P12EventSessionService.OP_EVENT_GACHA_RESET, eventBody);
      WireBoardReply resetReply = decodeBoardReply(resetPkt.body(), true);
      check(resetReply.result() == 0 && resetReply.resetCount() == resetNum, "reset #" + resetNum + " succeeded");
      check(resetReply.cells().size() == 16 && resetReply.cells().stream().noneMatch(WireCell::opened),
          "reset #" + resetNum + " cleared all 16 cells");
      assertUnopenedCellsMasked(resetReply.cells(), "reset #" + resetNum);
      check(
          scalarInt(db, "SELECT opened_mask FROM p12_gacha_board WHERE character_id=9001 AND event_id='" + eventId + "'")
              == 0,
          "reset #" + resetNum + " persisted opened_mask=0");

      // Pick a non-grand-prize cell and verify early reset is rejected before grand prize / full clear.
      P12WaveStateDao dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
      P12GachaBoardService.BoardState board = P12GachaBoardService.queryBoardReadOnly(dao, 9001, eventId);
      int nonGrandIdx = board.cells().stream().filter(c -> c.rewardLevel() != 1).findFirst().orElseThrow().index();
      int grandIdx = board.cells().stream().filter(c -> c.rewardLevel() == 1).findFirst().orElseThrow().index();

      byte[] pickNonGrand = new PacketWriter().bytes(eventBody).u32(nonGrandIdx).toByteArray();
      Map<String, Object> nonGrandRes = pick(db, session, pickNonGrand);
      check(((Number) nonGrandRes.get("Result")).intValue() == 0
          && ((Number) nonGrandRes.get("Index")).intValue() == nonGrandIdx, "explicit non-grand pick succeeded");

      // Picking same cell again must be rejected.
      Map<String, Object> dupRes = pick(db, session, pickNonGrand);
      check(((Number) dupRes.get("Result")).intValue() == P12GachaBoardService.ERR_CELL_ALREADY_OPENED,
          "duplicate explicit cell pick rejected");

      // Reset before grand prize must be rejected without modifying reset_count.
      Packet midReset = dispatchOne(db, session, P12EventSessionService.OP_EVENT_GACHA_RESET, eventBody);
      WireBoardReply midResetDec = decodeBoardReply(midReset.body(), true);
      int expectedMidCode = resetNum >= P12GachaBoardService.DEFAULT_MAX_RESET_COUNT
          ? P12GachaBoardService.ERR_RESET_LIMIT_REACHED
          : P12GachaBoardService.ERR_RESET_CONDITION_NOT_MET;
      check(
          midResetDec.result() == expectedMidCode
              && midResetDec.resetCount() == resetNum,
          "reset rejected when only non-grand cell opened");

      // Pick grand prize cell so next reset is eligible.
      byte[] pickGrand = new PacketWriter().bytes(eventBody).u32(grandIdx).toByteArray();
      Map<String, Object> grandRes = pick(db, session, pickGrand);
      check(((Number) grandRes.get("Result")).intValue() == 0
          && ((Number) grandRes.get("RewardLevel")).intValue() == 1, "grand prize cell picked");
    }

    // 6. 4th reset exceeds max_reset_count=3 and must be rejected without altering state.
    int maskBeforeLimit = scalarInt(
        db, "SELECT opened_mask FROM p12_gacha_board WHERE character_id=9001 AND event_id='" + eventId + "'");
    Packet overLimit = dispatchOne(db, session, P12EventSessionService.OP_EVENT_GACHA_RESET, eventBody);
    WireBoardReply overLimitDec = decodeBoardReply(overLimit.body(), true);
    check(
        overLimitDec.result() == P12GachaBoardService.ERR_RESET_LIMIT_REACHED
            && overLimitDec.resetCount() == P12GachaBoardService.DEFAULT_MAX_RESET_COUNT,
        "4th reset rejected with ERR_RESET_LIMIT_REACHED");
    check(
        scalarInt(db, "SELECT opened_mask FROM p12_gacha_board WHERE character_id=9001 AND event_id='" + eventId + "'")
            == maskBeforeLimit,
        "rejected over-limit reset did not alter opened_mask");

    // 6b. Switching to a forged unregistered eventId cannot bypass DEFAULT_MAX_RESET_COUNT=3.
    byte[] fakeEventBody = RoleListBuilder.wstr("EVT_GACHA_FAKE_2");
    Packet fakeGet = dispatchOne(db, session, P12EventSessionService.OP_EVENT_GACHA_GET, fakeEventBody);
    Map<String, Object> fakeGetDec = P12BinaryWireCodec.decodeReply(
        P12BinaryWireCodec.route(P12EventSessionService.OP_EVENT_GACHA_GET), fakeGet.body());
    check(
        ((Number) fakeGetDec.get("Result")).intValue() == P12GachaBoardService.ERR_INVALID_REQUEST,
        "forged eventId rejected on 0xE93B");
    Map<String, Object> fakePick = pick(db, session, fakeEventBody);
    check(
        ((Number) fakePick.get("Result")).intValue() == P12GachaBoardService.ERR_INVALID_REQUEST
            && Boolean.FALSE.equals(fakePick.get("IsOpened")),
        "forged eventId rejected on 0x8001");
    Packet fakeReset = dispatchOne(db, session, P12EventSessionService.OP_EVENT_GACHA_RESET, fakeEventBody);
    WireBoardReply fakeResetDec = decodeBoardReply(fakeReset.body(), true);
    check(
        fakeResetDec.result() == P12GachaBoardService.ERR_INVALID_REQUEST,
        "forged eventId rejected on 0x5F92");
    check(
        scalarInt(db, "SELECT COUNT(*) FROM p12_gacha_board WHERE event_id='EVT_GACHA_FAKE_2'") == 0,
        "forged eventId did not create board row");

    // 7. Relogin persistence: fresh Session queries 0xE93B and sees exact persisted state.
    Session reloginSession = makeSession(9001, "GachaTester");
    Packet reloginGet = dispatchOne(db, reloginSession, P12EventSessionService.OP_EVENT_GACHA_GET, eventBody);
    WireBoardReply reloginBoard = decodeBoardReply(reloginGet.body(), false);
    assertUnopenedCellsMasked(reloginBoard.cells(), "relogin 0xE93B");
    int wireMask = 0;
    for (WireCell cell : reloginBoard.cells()) {
      if (cell.opened()) {
        wireMask |= (1 << cell.index());
      }
    }
    check(wireMask == maskBeforeLimit, "relogin 0xE93B matches persisted opened_mask");
    P12WaveStateDao dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
    check(
        P12GachaBoardService.queryBoardReadOnly(dao, 9001, eventId).resetCount()
            == P12GachaBoardService.DEFAULT_MAX_RESET_COUNT,
        "relogin reset_count persisted");
  }

  private static void verifyInventoryCostRewardAndRollback() throws Exception {
    Path tempDir = Files.createTempDirectory("jfzr-gacha-inv-");
    Path dbPath = tempDir.resolve("gacha-inv.db");
    Database db = new Database(dbPath.toString());
    try {
      seedInventoryTables(db);
      activateEvent(db, "EVT_INV_GACHA");
      Session session = makeSession(9101, "InvTester");
      byte[] eventBody = RoleListBuilder.wstr("EVT_INV_GACHA");

      // 1. With 0 tickets, 0x8001 must reject with ERR_INSUFFICIENT_COST_ITEM and not mutate board.
      P12WaveStateDao dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
      Map<String, Object> getOverrides = new HashMap<>();
      P12GachaBoardService.handleGetBoard(
          dao, 9101, new Packet(P12EventSessionService.OP_EVENT_GACHA_GET, eventBody), getOverrides);
      check(
          !getOverrides.containsKey(P12StockSaveBridge.STOCK_INVENTORY_SYNC_KEY),
          "0xE93B read-only does not set STOCK_INVENTORY_SYNC_KEY");

      Map<String, Object> noTicketOverrides = new HashMap<>();
      P12GachaBoardService.handlePickCell(
          dao, 9101, new Packet(P12EventSessionService.OP_EVENT_GACHA_PICK, eventBody), noTicketOverrides);
      check(
          ((Number) noTicketOverrides.get("Result")).intValue()
              == P12GachaBoardService.ERR_INSUFFICIENT_COST_ITEM,
          "0x8001 rejects when ticket missing");
      check(
          !noTicketOverrides.containsKey(P12StockSaveBridge.STOCK_INVENTORY_SYNC_KEY),
          "rejected 0x8001 does not set STOCK_INVENTORY_SYNC_KEY");
      check(
          scalarInt(db, "SELECT COUNT(*) FROM p12_gacha_board WHERE character_id=9101") == 0,
          "insufficient ticket rolled back board creation");

      // 2. Grant 2 tickets and pick 1 cell: ticket drops to 1, reward item appears in character_inventory.
      try (Connection conn = db.open();
          PreparedStatement stmt = conn.prepareStatement(
              "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,item_serial_hi,"
                  + "item_id,item_row_id,grade,durability,stack_count,equipped,tab) "
                  + "VALUES(9101,100,0,1,0,?,1,'NORMAL',100.0,2,0,0)")) {
        stmt.setString(1, P12GachaBoardService.COST_ITEM_ID);
        stmt.executeUpdate();
      }
      Map<String, Object> okPick = new HashMap<>();
      P12GachaBoardService.handlePickCell(
          dao, 9101, new Packet(P12EventSessionService.OP_EVENT_GACHA_PICK, eventBody), okPick);
      check(((Number) okPick.get("Result")).intValue() == 0, "0x8001 succeeds with ticket");
      check(
          okPick.get(P12StockSaveBridge.STOCK_INVENTORY_SYNC_KEY) instanceof List<?> list && list.size() >= 2,
          "committed 0x8001 sets STOCK_INVENTORY_SYNC_KEY for ticket + reward");
      String rewardItem = (String) okPick.get("ItemId");
      int rewardStack = ((Number) okPick.get("ItemStackCount")).intValue();
      try (Connection conn = db.open()) {
        check(RewardInventory.count(conn, 9101, P12GachaBoardService.COST_ITEM_ID) == 1L,
            "ticket deducted from 2 to 1");
        check(RewardInventory.count(conn, 9101, rewardItem) == rewardStack,
            "real reward item credited to character_inventory");
      }
      int maskBeforeFail = scalarInt(db, "SELECT opened_mask FROM p12_gacha_board WHERE character_id=9101");
      int invCountBeforeFail = scalarInt(db, "SELECT COUNT(*) FROM character_inventory WHERE character_id=9101");

      // 3. Inject SQLite trigger failure during reward ledger insert -> full atomic rollback.
      try (Connection conn = db.open(); Statement stmt = conn.createStatement()) {
        stmt.execute(
            "CREATE TRIGGER fail_gacha_ledger BEFORE INSERT ON p12_gacha_board_reward_ledger "
                + "BEGIN SELECT RAISE(ABORT, 'simulated_grant_failure'); END");
      }
      Map<String, Object> failedPick = new HashMap<>();
      P12GachaBoardService.handlePickCell(
          dao, 9101, new Packet(P12EventSessionService.OP_EVENT_GACHA_PICK, eventBody), failedPick);
      check(
          ((Number) failedPick.get("Result")).intValue() == P12GachaBoardService.ERR_REWARD_GRANT_FAILED,
          "reward failure returns ERR_REWARD_GRANT_FAILED");
      check(
          !failedPick.containsKey(P12StockSaveBridge.STOCK_INVENTORY_SYNC_KEY),
          "rolled-back 0x8001 does not set STOCK_INVENTORY_SYNC_KEY");
      check(
          scalarInt(db, "SELECT opened_mask FROM p12_gacha_board WHERE character_id=9101") == maskBeforeFail,
          "rollback preserved opened_mask");
      check(
          scalarInt(db, "SELECT COUNT(*) FROM character_inventory WHERE character_id=9101") == invCountBeforeFail,
          "rollback preserved character_inventory rows");
      try (Connection conn = db.open()) {
        check(RewardInventory.count(conn, 9101, P12GachaBoardService.COST_ITEM_ID) == 1L,
            "rollback restored ticket count to 1");
      }
    } finally {
      P12WaveRouter.shutdownBatchEngine(db);
      db.close();
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(Path.of(dbPath + "-wal"));
      Files.deleteIfExists(Path.of(dbPath + "-shm"));
      Files.deleteIfExists(tempDir);
    }
  }

  private static void seedInventoryTables(Database db) throws Exception {
    try (Connection conn = db.open(); Statement stmt = conn.createStatement()) {
      stmt.execute(
          "CREATE TABLE character_inventory ("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, "
              + "slot_key INTEGER NOT NULL, slot_index INTEGER NOT NULL, "
              + "item_serial INTEGER NOT NULL, item_serial_hi INTEGER NOT NULL DEFAULT 0, "
              + "item_id TEXT NOT NULL, item_row_id INTEGER NOT NULL DEFAULT 0, "
              + "grade TEXT, durability REAL DEFAULT 100.0, stack_count INTEGER NOT NULL DEFAULT 1, "
              + "equipped INTEGER NOT NULL DEFAULT 0, tab INTEGER NOT NULL DEFAULT 0, option_choice TEXT)");
    }
  }

  private static void seedGachaTickets(Database db, int characterId, int count) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement stmt = conn.prepareStatement(
            "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,item_serial_hi,"
                + "item_id,item_row_id,grade,durability,stack_count,equipped,tab) "
                + "VALUES(?,100,0,1,0,?,1,'NORMAL',100.0,?,0,0)")) {
      stmt.setInt(1, characterId);
      stmt.setString(2, P12GachaBoardService.COST_ITEM_ID);
      stmt.setInt(3, count);
      stmt.executeUpdate();
    }
  }

  private static void verifyMissingInventoryTableFailClosed() throws Exception {
    Path tempDir = Files.createTempDirectory("jfzr-gacha-noinv-");
    Path dbPath = tempDir.resolve("gacha-noinv.db");
    Database db = new Database(dbPath.toString());
    try {
      String eventId = "EVT_GACHA_NO_INV";
      activateEvent(db, eventId);
      Session session = makeSession(9401, "NoInvTester");
      byte[] eventBody = RoleListBuilder.wstr(eventId);
      Map<String, Object> res = pick(db, session, eventBody);
      check(
          ((Number) res.get("Result")).intValue() != P12GachaBoardService.ERR_OK
              && Boolean.FALSE.equals(res.get("IsOpened")),
          "missing character_inventory table fails closed on 0x8001");
      check(
          scalarInt(db, "SELECT COUNT(*) FROM p12_gacha_board WHERE character_id=9401") == 0,
          "missing character_inventory creates 0 p12_gacha_board rows");
      check(
          scalarInt(db, "SELECT COUNT(*) FROM p12_gacha_board_reward_ledger WHERE character_id=9401")
              == 0,
          "missing character_inventory creates 0 reward ledger rows");
    } finally {
      P12WaveRouter.shutdownBatchEngine(db);
      db.close();
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(Path.of(dbPath + "-wal"));
      Files.deleteIfExists(Path.of(dbPath + "-shm"));
      Files.deleteIfExists(tempDir);
    }
  }

  private static void verifyEventWhitelistAndExpiration() throws Exception {
    Path tempDir = Files.createTempDirectory("jfzr-gacha-evt-");
    Path dbPath = tempDir.resolve("gacha-evt.db");
    Database db = new Database(dbPath.toString());
    try {
      Session session = makeSession(9201, "EventTester");
      P12WaveStateDao dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));

      // 1. Unregistered eventId when p12_event_config does not exist yet -> fail-closed.
      byte[] missingBody = RoleListBuilder.wstr("EVT_UNREGISTERED");
      assertEventRejectedAllOps(db, session, missingBody, "unregistered event");
      check(
          scalarInt(db, "SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name='p12_gacha_board'") == 0,
          "unregistered event did not create p12_gacha_board");

      // 2. Disabled and expired events -> fail-closed.
      long now = System.currentTimeMillis();
      P12GachaBoardService.configureEventWindow(dao, "EVT_DISABLED", false, 0L, 0L);
      P12GachaBoardService.configureEventWindow(dao, "EVT_EXPIRED", true, now - 120_000L, now - 60_000L);
      assertEventRejectedAllOps(db, session, RoleListBuilder.wstr("EVT_DISABLED"), "disabled event");
      assertEventRejectedAllOps(db, session, RoleListBuilder.wstr("EVT_EXPIRED"), "expired event");

      // 3. Active event works, then rejects all operations once expired.
      seedInventoryTables(db);
      seedGachaTickets(db, 9201, 5);
      String expiringId = "EVT_EXPIRING_LIVE";
      byte[] expiringBody = RoleListBuilder.wstr(expiringId);
      P12GachaBoardService.configureEventWindow(dao, expiringId, true, now - 60_000L, now + 60_000L);
      Map<String, Object> okPick = pick(db, session, expiringBody);
      check(((Number) okPick.get("Result")).intValue() == 0, "active event pick succeeds");
      int maskBeforeExpire = scalarInt(
          db, "SELECT opened_mask FROM p12_gacha_board WHERE character_id=9201 AND event_id='" + expiringId + "'");
      check(maskBeforeExpire != 0, "active event persisted opened_mask");

      P12GachaBoardService.configureEventWindow(dao, expiringId, true, now - 120_000L, now - 1_000L);
      assertEventRejectedAllOps(db, session, expiringBody, "newly expired event");
      check(
          scalarInt(
              db, "SELECT opened_mask FROM p12_gacha_board WHERE character_id=9201 AND event_id='" + expiringId + "'")
              == maskBeforeExpire,
          "expired event did not mutate opened_mask");
    } finally {
      P12WaveRouter.shutdownBatchEngine(db);
      db.close();
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(Path.of(dbPath + "-wal"));
      Files.deleteIfExists(Path.of(dbPath + "-shm"));
      Files.deleteIfExists(tempDir);
    }
  }

  private static void assertEventRejectedAllOps(
      Database db, Session session, byte[] eventBody, String label) {
    Packet getPkt = dispatchOne(db, session, P12EventSessionService.OP_EVENT_GACHA_GET, eventBody);
    Map<String, Object> getDec = P12BinaryWireCodec.decodeReply(
        P12BinaryWireCodec.route(P12EventSessionService.OP_EVENT_GACHA_GET), getPkt.body());
    check(
        ((Number) getDec.get("Result")).intValue() == P12GachaBoardService.ERR_INVALID_REQUEST,
        label + " rejected on 0xE93B");
    Map<String, Object> pickDec = pick(db, session, eventBody);
    check(
        ((Number) pickDec.get("Result")).intValue() == P12GachaBoardService.ERR_INVALID_REQUEST
            && Boolean.FALSE.equals(pickDec.get("IsOpened")),
        label + " rejected on 0x8001");
    Packet resetPkt = dispatchOne(db, session, P12EventSessionService.OP_EVENT_GACHA_RESET, eventBody);
    WireBoardReply resetDec = decodeBoardReply(resetPkt.body(), true);
    check(
        resetDec.result() == P12GachaBoardService.ERR_INVALID_REQUEST,
        label + " rejected on 0x5F92");
  }

  private static void verifyConcurrentPickAndResetAtomicity() throws Exception {
    Path tempDir = Files.createTempDirectory("jfzr-gacha-conc-");
    Path dbPath = tempDir.resolve("gacha-conc.db");
    Database db = new Database(dbPath.toString());
    ExecutorService pool = Executors.newFixedThreadPool(6);
    try {
      seedInventoryTables(db);
      String eventId = "EVT_CONCURRENT_GACHA";
      activateEvent(db, eventId);
      byte[] eventBody = RoleListBuilder.wstr(eventId);
      Session session = makeSession(9301, "ConcTester");
      try (Connection conn = db.open();
          PreparedStatement stmt = conn.prepareStatement(
              "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,item_serial_hi,"
                  + "item_id,item_row_id,grade,durability,stack_count,equipped,tab) "
                  + "VALUES(9301,100,0,1,0,?,1,'NORMAL',100.0,10,0,0)")) {
        stmt.setString(1, P12GachaBoardService.COST_ITEM_ID);
        stmt.executeUpdate();
      }

      // 1. Concurrent picks on the exact same cell index 5: only 1 succeeds, 1 ticket deducted.
      byte[] pickCell5 = new PacketWriter().bytes(eventBody).u32(5).toByteArray();
      CountDownLatch pickGate = new CountDownLatch(1);
      List<Future<Integer>> pickFutures = new ArrayList<>();
      for (int i = 0; i < 6; i++) {
        pickFutures.add(pool.submit(() -> {
          pickGate.await();
          Map<String, Object> res = pick(db, makeSession(9301, "ConcTester"), pickCell5);
          return ((Number) res.get("Result")).intValue();
        }));
      }
      pickGate.countDown();
      int pickOk = 0;
      int pickAlreadyOpened = 0;
      for (Future<Integer> f : pickFutures) {
        int code = f.get();
        if (code == P12GachaBoardService.ERR_OK) {
          pickOk++;
        } else if (code == P12GachaBoardService.ERR_CELL_ALREADY_OPENED) {
          pickAlreadyOpened++;
        }
      }
      check(pickOk == 1 && pickAlreadyOpened == 5, "concurrent same-cell pick: 1 ok, 5 already opened");
      try (Connection conn = db.open()) {
        check(
            RewardInventory.count(conn, 9301, P12GachaBoardService.COST_ITEM_ID) == 9L,
            "concurrent same-cell pick deducted exactly 1 ticket");
      }
      check(
          scalarInt(db, "SELECT COUNT(*) FROM p12_gacha_board_reward_ledger WHERE character_id=9301 AND cell_index=5")
              == 1,
          "concurrent same-cell pick recorded exactly 1 ledger row");

      // 2. Advance to reset_count=2 and open grand prize so only 1 reset quota remains.
      P12WaveStateDao dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
      for (int r = 0; r < 2; r++) {
        P12GachaBoardService.BoardState board = P12GachaBoardService.queryBoardReadOnly(dao, 9301, eventId);
        int grandIdx = board.cells().stream().filter(c -> c.rewardLevel() == 1).findFirst().orElseThrow().index();
        if ((board.openedMask() & (1 << grandIdx)) == 0) {
          Map<String, Object> gp = pick(db, session, new PacketWriter().bytes(eventBody).u32(grandIdx).toByteArray());
          check(((Number) gp.get("Result")).intValue() == 0, "open grand prize before reset #" + (r + 1));
        }
        Packet resetPkt = dispatchOne(db, session, P12EventSessionService.OP_EVENT_GACHA_RESET, eventBody);
        WireBoardReply resetDec = decodeBoardReply(resetPkt.body(), true);
        check(resetDec.result() == 0 && resetDec.resetCount() == r + 1, "setup reset #" + (r + 1));
      }
      P12GachaBoardService.BoardState boardBeforeFinal = P12GachaBoardService.queryBoardReadOnly(dao, 9301, eventId);
      int finalGrandIdx =
          boardBeforeFinal.cells().stream().filter(c -> c.rewardLevel() == 1).findFirst().orElseThrow().index();
      Map<String, Object> finalGp =
          pick(db, session, new PacketWriter().bytes(eventBody).u32(finalGrandIdx).toByteArray());
      check(((Number) finalGp.get("Result")).intValue() == 0, "open grand prize before final concurrent reset");

      // 3. Concurrent resets on final quota (2 -> 3): exactly 1 succeeds, 5 hit ERR_RESET_LIMIT_REACHED.
      CountDownLatch resetGate = new CountDownLatch(1);
      List<Future<WireBoardReply>> resetFutures = new ArrayList<>();
      for (int i = 0; i < 6; i++) {
        resetFutures.add(pool.submit(() -> {
          resetGate.await();
          Packet pkt = dispatchOne(
              db, makeSession(9301, "ConcTester"), P12EventSessionService.OP_EVENT_GACHA_RESET, eventBody);
          return decodeBoardReply(pkt.body(), true);
        }));
      }
      resetGate.countDown();
      int resetOk = 0;
      int resetLimit = 0;
      for (Future<WireBoardReply> f : resetFutures) {
        WireBoardReply reply = f.get();
        if (reply.result() == P12GachaBoardService.ERR_OK) {
          resetOk++;
          check(reply.resetCount() == P12GachaBoardService.DEFAULT_MAX_RESET_COUNT, "winning reset has count=3");
          assertUnopenedCellsMasked(reply.cells(), "winning concurrent reset");
        } else if (reply.result() == P12GachaBoardService.ERR_RESET_LIMIT_REACHED) {
          resetLimit++;
        }
      }
      check(resetOk == 1 && resetLimit == 5, "concurrent final reset: 1 ok, 5 limit reached");
      check(
          scalarInt(db, "SELECT reset_count FROM p12_gacha_board WHERE character_id=9301 AND event_id='" + eventId + "'")
              == P12GachaBoardService.DEFAULT_MAX_RESET_COUNT,
          "persisted reset_count == 3 after concurrent reset");
    } finally {
      pool.shutdownNow();
      P12WaveRouter.shutdownBatchEngine(db);
      db.close();
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(Path.of(dbPath + "-wal"));
      Files.deleteIfExists(Path.of(dbPath + "-shm"));
      Files.deleteIfExists(tempDir);
    }
  }

  private static void verifyCrossNamespaceIsolation() throws Exception {
    Path tempDir = Files.createTempDirectory("jfzr-gacha-ns-");
    Path dbPath = tempDir.resolve("gacha-ns.db");
    Database db = new Database(dbPath.toString());
    try {
      Session session = makeSession(9251, "NamespaceTester");
      P12WaveStateDao dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
      check(
          "gacha_board:fatigue_event".equals(P12GachaBoardService.eventConfigKey("fatigue_event")),
          "gacha eventConfigKey prefixes fatigue_event");
      check(
          "gacha_board:bingo:EVT_1".equals(P12GachaBoardService.eventConfigKey("bingo:EVT_1")),
          "gacha eventConfigKey does not bypass existing prefix");
      String[] foreignKeys = {
          P12EventConfigStore.EVENT_KEY_FATIGUE,
          "minigame:paper_airplane",
          "bingo:EVT_1",
          "EVT_BARE_GACHA",
          P12GachaBoardService.DEFAULT_EVENT_ID
      };
      for (String key : foreignKeys) {
        P12EventConfigStore.configureWindow(dao, key, true, 0L, 0L);
      }
      for (String key : foreignKeys) {
        assertEventRejectedAllOps(db, session, RoleListBuilder.wstr(key), "cross-ns " + key);
      }
      assertEventRejectedAllOps(db, session, new byte[0], "bare default empty body");
      check(
          scalarInt(db, "SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name='p12_gacha_board'") == 0,
          "cross-namespace rejections did not create p12_gacha_board");
      check(
          scalarInt(
              db, "SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name='p12_gacha_board_reward_ledger'")
              == 0,
          "cross-namespace rejections did not create p12_gacha_board_reward_ledger");
    } finally {
      P12WaveRouter.shutdownBatchEngine(db);
      db.close();
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(Path.of(dbPath + "-wal"));
      Files.deleteIfExists(Path.of(dbPath + "-shm"));
      Files.deleteIfExists(tempDir);
    }
  }

  private static void verifyCashShopResetWindowAndLimitContract() throws Exception {
    Path tempDir = Files.createTempDirectory("jfzr-gacha-cash-reset-");
    Path dbPath = tempDir.resolve("gacha-cash-reset.db");
    Database db = new Database(dbPath.toString());
    try {
      seedInventoryTables(db);
      try (Connection conn = db.open(); Statement stmt = conn.createStatement()) {
        stmt.execute(
            "CREATE TABLE account(id INTEGER PRIMARY KEY, login TEXT UNIQUE,"
                + " cash_point INTEGER NOT NULL DEFAULT 0, banned INTEGER NOT NULL DEFAULT 0)");
        stmt.execute(
            "CREATE TABLE game_character(id INTEGER PRIMARY KEY, account_id INTEGER,"
                + " name TEXT, class_id INTEGER NOT NULL DEFAULT 1, gold INTEGER NOT NULL DEFAULT 0,"
                + " dia INTEGER NOT NULL DEFAULT 0, delete_at TEXT, updated_at TEXT)");
        stmt.execute(
            "CREATE TABLE cash_purchase_log(id INTEGER PRIMARY KEY AUTOINCREMENT,"
                + " account_id INTEGER, character_id INTEGER, product_id TEXT,"
                + " price_point INTEGER, cash_point_after INTEGER, result TEXT,"
                + " created_at TEXT DEFAULT CURRENT_TIMESTAMP)");
        stmt.execute(
            "CREATE TABLE direct_purchase_product(oid_product INTEGER PRIMARY KEY,"
                + " product_id TEXT, price INTEGER, discount_price INTEGER, is_cash_usable INTEGER,"
                + " is_gold_usable INTEGER DEFAULT 0, usable_class INTEGER DEFAULT 0,"
                + " is_buyable_vip INTEGER DEFAULT 0, sale_period_start TEXT DEFAULT '',"
                + " sale_period_end TEXT DEFAULT '', sale_period_micros INTEGER DEFAULT 0,"
                + " limit_week TEXT DEFAULT '', limit_time TEXT DEFAULT '',"
                + " purchase_limit INTEGER DEFAULT 0, account_max_quantity INTEGER DEFAULT 0,"
                + " purchase_interval INTEGER DEFAULT 0, limit_product_count INTEGER DEFAULT 0,"
                + " sold_count INTEGER DEFAULT 0, enabled INTEGER DEFAULT 1)");
        stmt.execute("INSERT INTO account VALUES(1,'CashResetTester',2000,0)");
        stmt.execute(
            "INSERT INTO game_character VALUES(9501,1,'CashResetTester',1,10000,500,NULL,'now')");
        stmt.execute(
            "INSERT INTO direct_purchase_product(oid_product,product_id,price,discount_price,"
                + "is_cash_usable,is_gold_usable,limit_product_count,sold_count,enabled) VALUES"
                + "(104100901,'#direct#',500,500,1,0,5,0,1)");
      }
      seedGachaTickets(db, 9501, 10);
      P12WaveStateDao dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
      String eventId = "EVT_CASH_RESET_0X8A88";
      long oidProduct = 104100901L;
      long now = System.currentTimeMillis();

      // 1. 活动未开启 / 已过期时调用 resetGachaBoardAtomic 必须拒绝且点券、全服库存与棋盘零变更。
      check(
          !P12EntitlementTransactions.resetGachaBoardAtomic(
              dao, 9501, oidProduct, eventId, "CashResetTester"),
          "0x8A88 rejects unconfigured event");
      check(scalarInt(db, "SELECT cash_point FROM account WHERE id=1") == 2000,
          "unconfigured event cash unchanged");
      check(scalarInt(db, "SELECT sold_count FROM direct_purchase_product WHERE oid_product=104100901") == 0,
          "unconfigured event sold_count unchanged");
      check(scalarInt(db, "SELECT COUNT(*) FROM p12_gacha_board WHERE character_id=9501") == 0,
          "unconfigured event board row count == 0");

      P12GachaBoardService.configureEventWindow(dao, eventId, true, now - 120_000L, now - 60_000L);
      check(
          !P12EntitlementTransactions.resetGachaBoardAtomic(
              dao, 9501, oidProduct, eventId, "CashResetTester"),
          "0x8A88 rejects expired event");
      check(scalarInt(db, "SELECT cash_point FROM account WHERE id=1") == 2000,
          "expired event cash unchanged");
      check(scalarInt(db, "SELECT sold_count FROM direct_purchase_product WHERE oid_product=104100901") == 0,
          "expired event sold_count unchanged");
      check(scalarInt(db, "SELECT COUNT(*) FROM p12_gacha_board WHERE character_id=9501") == 0,
          "expired event board row count == 0");

      // 2. 活动生效但棋盘不存在或未满足 canReset（仅开非大奖格）时拒绝且不扣款。
      P12GachaBoardService.configureEventWindow(dao, eventId, true, now - 60_000L, now + 300_000L);
      check(
          !P12EntitlementTransactions.resetGachaBoardAtomic(
              dao, 9501, oidProduct, eventId, "CashResetTester"),
          "0x8A88 rejects when board row does not exist");
      check(scalarInt(db, "SELECT cash_point FROM account WHERE id=1") == 2000,
          "missing board cash unchanged");
      check(scalarInt(db, "SELECT sold_count FROM direct_purchase_product WHERE oid_product=104100901") == 0,
          "missing board sold_count unchanged");

      Session session = makeSession(9501, "CashResetTester");
      byte[] eventBody = RoleListBuilder.wstr(eventId);
      // 首次翻开一个非大奖格，创建棋盘行但不满足 canReset。
      P12GachaBoardService.BoardState preview =
          P12GachaBoardService.queryBoardReadOnly(dao, 9501, eventId);
      int firstPickIdx =
          preview.cells().stream().filter(c -> c.rewardLevel() != 1).findFirst().orElseThrow().index();
      Map<String, Object> firstPick =
          pick(db, session, new PacketWriter().bytes(eventBody).u32(firstPickIdx).toByteArray());
      check(((Number) firstPick.get("Result")).intValue() == 0, "seed pick created board row");
      P12GachaBoardService.BoardState seededBoard =
          P12GachaBoardService.queryBoardReadOnly(dao, 9501, eventId);
      if ((seededBoard.openedMask() & seededBoard.grandPrizeMask()) != 0) {
        // 若洗牌后恰好抽中大奖格，重置 opened_mask 为单个非大奖格以确保精确覆盖未满足 canReset 路径。
        int nonGrandIdx =
            seededBoard.cells().stream().filter(c -> c.rewardLevel() != 1).findFirst().orElseThrow().index();
        try (Connection conn = db.open();
            PreparedStatement stmt = conn.prepareStatement(
                "UPDATE p12_gacha_board SET opened_mask = ? WHERE character_id = 9501 AND event_id = ?")) {
          stmt.setInt(1, 1 << nonGrandIdx);
          stmt.setString(2, eventId);
          stmt.executeUpdate();
        }
      }
      int maskBeforeConditionReject = scalarInt(
          db, "SELECT opened_mask FROM p12_gacha_board WHERE character_id=9501 AND event_id='" + eventId + "'");
      check(
          !P12EntitlementTransactions.resetGachaBoardAtomic(
              dao, 9501, oidProduct, eventId, "CashResetTester"),
          "0x8A88 rejects when grand prize not opened and board not full");
      check(scalarInt(db, "SELECT cash_point FROM account WHERE id=1") == 2000,
          "canReset-unmet cash unchanged");
      check(scalarInt(db, "SELECT sold_count FROM direct_purchase_product WHERE oid_product=104100901") == 0,
          "canReset-unmet sold_count unchanged");
      check(
          scalarInt(db, "SELECT opened_mask FROM p12_gacha_board WHERE character_id=9501 AND event_id='" + eventId + "'")
              == maskBeforeConditionReject,
          "canReset-unmet opened_mask unchanged");

      // 3. 打开大奖格后，在 reset_count < max_reset_count 条件下合法点券重置成功且不抬高 max_reset_count。
      P12GachaBoardService.BoardState liveBoard =
          P12GachaBoardService.queryBoardReadOnly(dao, 9501, eventId);
      int grandIdx =
          liveBoard.cells().stream().filter(c -> c.rewardLevel() == 1).findFirst().orElseThrow().index();
      Map<String, Object> gpPick =
          pick(db, session, new PacketWriter().bytes(eventBody).u32(grandIdx).toByteArray());
      check(((Number) gpPick.get("Result")).intValue() == 0, "opened grand prize cell");
      check(
          P12EntitlementTransactions.resetGachaBoardAtomic(
              dao, 9501, oidProduct, eventId, "CashResetTester"),
          "0x8A88 succeeds when active, canReset, and under max_reset_count");
      check(scalarInt(db, "SELECT cash_point FROM account WHERE id=1") == 1500,
          "successful 0x8A88 deducted 500 cash");
      check(scalarInt(db, "SELECT sold_count FROM direct_purchase_product WHERE oid_product=104100901") == 1,
          "successful 0x8A88 incremented sold_count to 1");
      check(
          scalarInt(db, "SELECT reset_count FROM p12_gacha_board WHERE character_id=9501 AND event_id='" + eventId + "'")
              == 1,
          "successful 0x8A88 incremented reset_count to 1");
      check(
          scalarInt(
              db, "SELECT max_reset_count FROM p12_gacha_board WHERE character_id=9501 AND event_id='" + eventId + "'")
              == P12GachaBoardService.DEFAULT_MAX_RESET_COUNT,
          "successful 0x8A88 preserved max_reset_count");
      check(
          scalarInt(db, "SELECT opened_mask FROM p12_gacha_board WHERE character_id=9501 AND event_id='" + eventId + "'")
              == 0,
          "successful 0x8A88 cleared opened_mask to 0");

      // 4. 达到 reset_count == max_reset_count 且满足 canReset 时必须拒绝，且严禁抬高 max_reset_count。
      try (Connection conn = db.open();
          PreparedStatement stmt = conn.prepareStatement(
              "UPDATE p12_gacha_board SET reset_count = max_reset_count, opened_mask = grand_prize_mask"
                  + " WHERE character_id = 9501 AND event_id = ?")) {
        stmt.setString(1, eventId);
        stmt.executeUpdate();
      }
      check(
          !P12EntitlementTransactions.resetGachaBoardAtomic(
              dao, 9501, oidProduct, eventId, "CashResetTester"),
          "0x8A88 rejects when reset_count == max_reset_count");
      check(scalarInt(db, "SELECT cash_point FROM account WHERE id=1") == 1500,
          "over-limit 0x8A88 cash unchanged");
      check(scalarInt(db, "SELECT sold_count FROM direct_purchase_product WHERE oid_product=104100901") == 1,
          "over-limit 0x8A88 sold_count unchanged");
      check(
          scalarInt(db, "SELECT reset_count FROM p12_gacha_board WHERE character_id=9501 AND event_id='" + eventId + "'")
              == P12GachaBoardService.DEFAULT_MAX_RESET_COUNT,
          "over-limit 0x8A88 reset_count unchanged");
      check(
          scalarInt(
              db, "SELECT max_reset_count FROM p12_gacha_board WHERE character_id=9501 AND event_id='" + eventId + "'")
              == P12GachaBoardService.DEFAULT_MAX_RESET_COUNT,
          "over-limit 0x8A88 did not inflate max_reset_count");

      // 5. 异常存量数据 max_reset_count <= 0 时按 fail-closed 一律拒绝。
      try (Connection conn = db.open();
          PreparedStatement stmt = conn.prepareStatement(
              "UPDATE p12_gacha_board SET reset_count = 0, max_reset_count = 0, opened_mask = grand_prize_mask"
                  + " WHERE character_id = 9501 AND event_id = ?")) {
        stmt.setString(1, eventId);
        stmt.executeUpdate();
      }
      check(
          !P12EntitlementTransactions.resetGachaBoardAtomic(
              dao, 9501, oidProduct, eventId, "CashResetTester"),
          "0x8A88 fails closed when max_reset_count <= 0");
      check(scalarInt(db, "SELECT cash_point FROM account WHERE id=1") == 1500,
          "zero-max-reset 0x8A88 cash unchanged");
      check(
          scalarInt(
              db, "SELECT max_reset_count FROM p12_gacha_board WHERE character_id=9501 AND event_id='" + eventId + "'")
              == 0,
          "zero-max-reset 0x8A88 did not inflate max_reset_count");
    } finally {
      P12WaveRouter.shutdownBatchEngine(db);
      P12EconomyService.clearArbitrageCache(db);
      db.close();
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(Path.of(dbPath + "-wal"));
      Files.deleteIfExists(Path.of(dbPath + "-shm"));
      Files.deleteIfExists(tempDir);
    }
  }

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("jfzr-gacha-board-");
    Path dbPath = tempDir.resolve("gacha.db");
    Database db = new Database(dbPath.toString());
    try {
      verifyReadOnlyAndFull16PickAndResetLimits(db);
      verifyInventoryCostRewardAndRollback();
      verifyMissingInventoryTableFailClosed();
      verifyEventWhitelistAndExpiration();
      verifyCrossNamespaceIsolation();
      verifyConcurrentPickAndResetAtomicity();
      verifyCashShopResetWindowAndLimitContract();
      System.out.println("{\"p12GachaBoardAssertions\":" + assertions + ",\"status\":\"PASS\"}");
    } finally {
      P12WaveRouter.shutdownBatchEngine(db);
      db.close();
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(Path.of(dbPath + "-wal"));
      Files.deleteIfExists(Path.of(dbPath + "-shm"));
      Files.deleteIfExists(tempDir);
    }
  }
}
