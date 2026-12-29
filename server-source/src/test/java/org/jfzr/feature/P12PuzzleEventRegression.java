/* 【模块职责】验证拼图活动 0xF069 只读幂等、0xFC22 9 格位图去重、满图单次发奖、重登一致与异常回滚。
 * 【上游入口与下游输出】独立创建临时 SQLite 库并经 P12WaveRouter 派发 0xF069/0xFC22，断言线包与落库状态。
 * 【线程模型与不变量】独占临时库并清理 WAL 文件；不触碰真实玩家存档。
 * 【安全修改指南（供人类与轻量 AI 阅读）】运行 java -ea org.jfzr.feature.P12PuzzleEventRegression 验证全场景。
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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jfzr.admin.SqliteWriteBatchEngine;
import org.jfzr.data.Database;
import org.jfzr.data.dao.InventoryDao;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.RewardInventory;
import org.jfzr.economy.TradeModels;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;
import org.jfzr.util.SlotKey;

public final class P12PuzzleEventRegression {
  private static final String EVENT_ID = "EVT_PUZZLE_01";
  private static int assertions;

  private P12PuzzleEventRegression() {}

  private static void check(boolean condition, String label) {
    assertions++;
    if (!condition) {
      throw new AssertionError("P12PuzzleEventRegression failed: " + label);
    }
  }

  private static Session makeSession(int characterId, String account) {
    Session session = new Session("puzzle-test-" + characterId, null, null);
    session.characterId(characterId);
    session.playerSerial(50000 + characterId);
    session.account(account);
    return session;
  }

  private static byte[] encodeUseBody(String eventId, int boardNumber) {
    return new PacketWriter()
        .bytes(RoleListBuilder.wstr(eventId))
        .u32(boardNumber)
        .toByteArray();
  }

  private static Packet dispatchOne(Database db, Session session, int opcode, byte[] body) {
    List<Packet> sink = new ArrayList<>();
    boolean handled = P12WaveRouter.dispatch(db, session, new Packet(opcode, body), sink::add);
    check(handled && sink.size() == 1, "single reply for op=0x" + Integer.toHexString(opcode));
    return sink.get(0);
  }

  private record DecodedInfo(int result, Map<Integer, Integer> boards, long lastUpdateTime) {}

  private static DecodedInfo decodePuzzleInfo(Packet packet) {
    check(packet.opcode() == 0x73E7, "0xF069 replies 0x73E7");
    PacketReader reader = new PacketReader(packet.body());
    int result = (int) reader.u32();
    int puzzleTag = reader.u16();
    int puzzleType = reader.u16();
    check(puzzleTag == 1614 && puzzleType == 43626, "PuzzleInfo struct header");
    int mapTag = reader.u16();
    int mapType = reader.u16();
    check(mapTag == 3999 && mapType == P12BinaryWireCodec.MAP_TYPE_TAG, "BoardInfos map header");
    long count = reader.u32();
    Map<Integer, Integer> boards = new LinkedHashMap<>();
    for (int i = 0; i < count; i++) {
      int boardNumber = (int) reader.u32();
      int mask = (int) reader.u32();
      boards.put(boardNumber, mask);
    }
    int dtTag = reader.u16();
    int dtType = reader.u16();
    check(dtTag == 50607 && dtType == P12BinaryWireCodec.DATETIME_TYPE_TAG, "LastUpdateTime header");
    long lastUpdateTime = reader.u64();
    check(reader.remaining() == 0, "0x73E7 decoded with 0 unread bytes");
    return new DecodedInfo(result, boards, lastUpdateTime);
  }

  private static void seedInventoryTable(Database db) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_inventory ("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT,"
              + "character_id INTEGER NOT NULL,"
              + "slot_key INTEGER NOT NULL,"
              + "slot_index INTEGER NOT NULL,"
              + "item_serial INTEGER NOT NULL,"
              + "item_serial_hi INTEGER DEFAULT 0,"
              + "item_id TEXT NOT NULL,"
              + "item_row_id INTEGER DEFAULT 0,"
              + "grade TEXT DEFAULT 'LOW',"
              + "durability REAL DEFAULT 100,"
              + "stack_count INTEGER DEFAULT 1,"
              + "equipped INTEGER DEFAULT 0,"
              + "tab INTEGER NOT NULL DEFAULT 0,"
              + "option_choice TEXT)");
    }
  }

  private static void seedItem(Database db, int characterId, int slot, String itemId, int stack)
      throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "INSERT INTO character_inventory "
                    + "(character_id, slot_key, slot_index, item_serial, item_id, stack_count, equipped) "
                    + "VALUES (?, ?, ?, ?, ?, ?, 0)")) {
      ps.setInt(1, characterId);
      ps.setInt(2, SlotKey.of(slot));
      ps.setInt(3, slot);
      ps.setLong(4, 200000L + characterId * 100L + slot);
      ps.setString(5, itemId);
      ps.setInt(6, stack);
      ps.executeUpdate();
    }
  }

  private static long itemCount(Database db, int characterId, String itemId) throws Exception {
    try (Connection conn = db.open()) {
      return RewardInventory.count(conn, characterId, itemId);
    }
  }

  private static long[] loadBoardRow(Database db, int characterId, String eventId, int boardNumber)
      throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "SELECT piece_mask, completion_rewarded, last_update_epoch "
                    + "FROM p12_puzzle_board WHERE character_id = ? AND event_id = ? AND board_number = ?")) {
      ps.setInt(1, characterId);
      ps.setString(2, eventId);
      ps.setInt(3, boardNumber);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        return new long[] {rs.getLong(1), rs.getLong(2), rs.getLong(3)};
      }
    }
  }

  private static void verifyReadOnlyInitialInfo(Database db, Session actor) throws Exception {
    for (int i = 0; i < 3; i++) {
      Packet reply =
          dispatchOne(db, actor, P12EventSessionService.OP_EVENT_PUZZLE_INFO, RoleListBuilder.wstr(EVENT_ID));
      DecodedInfo info = decodePuzzleInfo(reply);
      check(info.result() == 0, "initial 0xF069 Result=0");
      check(info.boards().isEmpty(), "initial 0xF069 BoardInfos empty");
      check(info.lastUpdateTime() == 0L, "initial 0xF069 LastUpdateTime=0");
    }
    try (Connection conn = db.open()) {
      check(!TradeModels.tableExists(conn, "p12_puzzle_board"), "0xF069 does not write or create table");
    }
  }

  private static long verifyNinePiecesAndOneTimeCompletion(Database db, Session actor) throws Exception {
    int charId = actor.characterId();
    seedItem(db, charId, 0, P12PuzzleEventService.DEFAULT_PUZZLE_ITEM_ID, 12);
    Set<Integer> litPieces = new HashSet<>();
    for (int step = 1; step <= 9; step++) {
      Packet reply =
          dispatchOne(db, actor, P12EventSessionService.OP_EVENT_PUZZLE_USE, encodeUseBody(EVENT_ID, 1));
      check(reply.opcode() == 0x3258, "0xFC22 replies 0x3258");
      Map<String, Object> decoded =
          P12BinaryWireCodec.decodeReply(
              P12BinaryWireCodec.route(P12EventSessionService.OP_EVENT_PUZZLE_USE), reply.body());
      check(((Number) decoded.get("Result")).intValue() == 0, "step " + step + " Result=0");
      check(((Number) decoded.get("BoardNumber")).intValue() == 1, "step " + step + " BoardNumber=1");
      int piece = ((Number) decoded.get("SelectedPieceNumber")).intValue();
      check(piece >= 0 && piece < 9, "piece in 0..8");
      check(litPieces.add(piece), "no duplicate piece lit at step " + step);
      check(((Number) decoded.get("RewardItemCount")).intValue() == 1, "RewardItemCount=1");
      String expectedReward =
          step < 9
              ? P12PuzzleEventService.PIECE_REWARD_ITEM_ID
              : P12PuzzleEventService.COMPLETION_REWARD_ITEM_ID;
      check(expectedReward.equals(decoded.get("RewardItemId")), "step " + step + " RewardItemId");
      long[] row = loadBoardRow(db, charId, EVENT_ID, 1);
      check(row != null && Integer.bitCount((int) row[0]) == step, "piece_mask popcount=" + step);
      if (step < 9) {
        check(row[1] == 0L, "completion_rewarded remains 0 before 9th piece");
        check(
            itemCount(db, charId, P12PuzzleEventService.COMPLETION_REWARD_ITEM_ID) == 0L,
            "no early completion reward");
      }
    }
    check(litPieces.size() == 9, "all 9 unique pieces lit");
    long[] completed = loadBoardRow(db, charId, EVENT_ID, 1);
    check(completed != null && completed[0] == P12PuzzleEventService.FULL_BOARD_MASK, "mask == 0x1FF");
    check(completed[1] == 1L && completed[2] > 0L, "completion_rewarded=1 and epoch set");
    check(itemCount(db, charId, P12PuzzleEventService.DEFAULT_PUZZLE_ITEM_ID) == 3L, "9 items consumed");
    check(itemCount(db, charId, P12PuzzleEventService.PIECE_REWARD_ITEM_ID) == 9L, "9 piece rewards");
    check(
        itemCount(db, charId, P12PuzzleEventService.COMPLETION_REWARD_ITEM_ID) == 1L,
        "exactly 1 completion reward");

    Packet infoReply =
        dispatchOne(db, actor, P12EventSessionService.OP_EVENT_PUZZLE_INFO, RoleListBuilder.wstr(EVENT_ID));
    DecodedInfo info = decodePuzzleInfo(infoReply);
    check(info.result() == 0, "post-complete 0xF069 Result=0");
    check(
        Integer.valueOf(P12PuzzleEventService.FULL_BOARD_MASK).equals(info.boards().get(1)),
        "0xF069 returns board 1 mask 0x1FF");
    check(info.lastUpdateTime() > 0L, "0xF069 returns non-zero LastUpdateTime");

    Packet dupReply =
        dispatchOne(db, actor, P12EventSessionService.OP_EVENT_PUZZLE_USE, encodeUseBody(EVENT_ID, 1));
    Map<String, Object> dupDecoded =
        P12BinaryWireCodec.decodeReply(
            P12BinaryWireCodec.route(P12EventSessionService.OP_EVENT_PUZZLE_USE), dupReply.body());
    check(((Number) dupDecoded.get("Result")).intValue() == 1, "10th use on full board rejected");
    check(itemCount(db, charId, P12PuzzleEventService.DEFAULT_PUZZLE_ITEM_ID) == 3L, "no item consumed on dup");
    check(
        itemCount(db, charId, P12PuzzleEventService.COMPLETION_REWARD_ITEM_ID) == 1L,
        "no double completion reward");
    long[] afterDup = loadBoardRow(db, charId, EVENT_ID, 1);
    check(afterDup != null && afterDup[2] == completed[2], "last_update_epoch unchanged after dup");
    return info.lastUpdateTime();
  }

  private static void verifyRollbackScenarios(Database db) throws Exception {
    Session noItemActor = makeSession(8002, "NoItemUser");
    Packet missingReply =
        dispatchOne(db, noItemActor, P12EventSessionService.OP_EVENT_PUZZLE_USE, encodeUseBody(EVENT_ID, 1));
    Map<String, Object> missingDec =
        P12BinaryWireCodec.decodeReply(
            P12BinaryWireCodec.route(P12EventSessionService.OP_EVENT_PUZZLE_USE), missingReply.body());
    check(((Number) missingDec.get("Result")).intValue() == 1, "missing puzzle item rejected");
    check(loadBoardRow(db, 8002, EVENT_ID, 1) == null, "missing item did not write board row");

    Session fullBagActor = makeSession(8003, "FullBagUser");
    seedItem(db, 8003, 0, P12PuzzleEventService.DEFAULT_PUZZLE_ITEM_ID, 2);
    for (int slot = 1; slot < InventoryDao.SLOT_COUNT; slot++) {
      seedItem(db, 8003, slot, "Filler_Item_" + slot, 1);
    }
    Packet fullReply =
        dispatchOne(db, fullBagActor, P12EventSessionService.OP_EVENT_PUZZLE_USE, encodeUseBody(EVENT_ID, 1));
    Map<String, Object> fullDec =
        P12BinaryWireCodec.decodeReply(
            P12BinaryWireCodec.route(P12EventSessionService.OP_EVENT_PUZZLE_USE), fullReply.body());
    check(((Number) fullDec.get("Result")).intValue() == 1, "full inventory rejected");
    check(
        itemCount(db, 8003, P12PuzzleEventService.DEFAULT_PUZZLE_ITEM_ID) == 2L,
        "puzzle item consumption rolled back on full inventory");
    check(loadBoardRow(db, 8003, EVENT_ID, 1) == null, "board write rolled back on full inventory");

    Packet emptyUse = dispatchOne(db, fullBagActor, P12EventSessionService.OP_EVENT_PUZZLE_USE, new byte[0]);
    Map<String, Object> emptyUseDec =
        P12BinaryWireCodec.decodeReply(
            P12BinaryWireCodec.route(P12EventSessionService.OP_EVENT_PUZZLE_USE), emptyUse.body());
    check(((Number) emptyUseDec.get("Result")).intValue() == 1, "empty 0xFC22 rejected");

    Packet badInfo =
        dispatchOne(
            db, fullBagActor, P12EventSessionService.OP_EVENT_PUZZLE_INFO, new byte[] {(byte) 0xFF});
    DecodedInfo badInfoDec = decodePuzzleInfo(badInfo);
    check(badInfoDec.result() == 1, "malformed 0xF069 rejected cleanly");

    SqliteWriteBatchEngine engine = P12WaveRouter.batchEngineFor(db);
    check(engine != null && engine.errors() == 0L, "0 WAL batch errors");
  }

  private static void verifyReloginPersistence(Path dbPath, long expectedLastUpdate) throws Exception {
    try (Database reopened = new Database(dbPath.toString())) {
      try {
        Session reloginActor = makeSession(8001, "PuzzleHero");
        Packet reply =
            dispatchOne(
                reopened,
                reloginActor,
                P12EventSessionService.OP_EVENT_PUZZLE_INFO,
                RoleListBuilder.wstr(EVENT_ID));
        DecodedInfo info = decodePuzzleInfo(reply);
        check(info.result() == 0, "relogin 0xF069 Result=0");
        check(
            Integer.valueOf(P12PuzzleEventService.FULL_BOARD_MASK).equals(info.boards().get(1)),
            "relogin preserves piece_mask 0x1FF");
        check(info.lastUpdateTime() == expectedLastUpdate, "relogin preserves LastUpdateTime");
        P12WaveStateDao dao = new P12WaveStateDao(reopened, P12WaveRouter.batchEngineFor(reopened));
        check(
            dao.loadEventProgress(8001, "puzzle_complete_reward:" + EVENT_ID + ":1") == 1,
            "relogin preserves single completion reward progress");
      } finally {
        P12WaveRouter.shutdownBatchEngine(reopened);
      }
    }
  }

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("jfzr-p12-puzzle-");
    Path dbPath = tempDir.resolve("puzzle.db");
    long expectedLastUpdate;
    try {
      try (Database db = new Database(dbPath.toString())) {
        try {
          seedInventoryTable(db);
          Session actor = makeSession(8001, "PuzzleHero");
          verifyReadOnlyInitialInfo(db, actor);
          expectedLastUpdate = verifyNinePiecesAndOneTimeCompletion(db, actor);
          verifyRollbackScenarios(db);
        } finally {
          P12WaveRouter.shutdownBatchEngine(db);
        }
      }
      verifyReloginPersistence(dbPath, expectedLastUpdate);
      System.out.println("{\"p12PuzzleAssertions\":" + assertions + ",\"status\":\"PASS\"}");
    } finally {
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(Path.of(dbPath + "-wal"));
      Files.deleteIfExists(Path.of(dbPath + "-shm"));
      Files.deleteIfExists(tempDir);
    }
  }
}
