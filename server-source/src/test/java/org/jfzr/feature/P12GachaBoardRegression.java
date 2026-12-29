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
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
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

  private static void verifyReadOnlyAndFull16PickAndResetLimits(Database db) throws Exception {
    Session session = makeSession(9001, "GachaTester");
    String eventId = "EVT_SPRING_GACHA";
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
    check(initialBoard.rewardInfos().size() == 4, "0xE93B returns 4 reward tiers");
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

    // 7. Relogin persistence: fresh Session queries 0xE93B and sees exact persisted state.
    Session reloginSession = makeSession(9001, "GachaTester");
    Packet reloginGet = dispatchOne(db, reloginSession, P12EventSessionService.OP_EVENT_GACHA_GET, eventBody);
    WireBoardReply reloginBoard = decodeBoardReply(reloginGet.body(), false);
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
      Session session = makeSession(9101, "InvTester");
      byte[] eventBody = RoleListBuilder.wstr("EVT_INV_GACHA");

      // 1. With 0 tickets, 0x8001 must reject with ERR_INSUFFICIENT_COST_ITEM and not mutate board.
      Map<String, Object> noTicket = pick(db, session, eventBody);
      check(
          ((Number) noTicket.get("Result")).intValue() == P12GachaBoardService.ERR_INSUFFICIENT_COST_ITEM,
          "0x8001 rejects when ticket missing");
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
      Map<String, Object> okPick = pick(db, session, eventBody);
      check(((Number) okPick.get("Result")).intValue() == 0, "0x8001 succeeds with ticket");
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
      Map<String, Object> failedPick = pick(db, session, eventBody);
      check(
          ((Number) failedPick.get("Result")).intValue() == P12GachaBoardService.ERR_REWARD_GRANT_FAILED,
          "reward failure returns ERR_REWARD_GRANT_FAILED");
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

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("jfzr-gacha-board-");
    Path dbPath = tempDir.resolve("gacha.db");
    Database db = new Database(dbPath.toString());
    try {
      verifyReadOnlyAndFull16PickAndResetLimits(db);
      verifyInventoryCostRewardAndRollback();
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
