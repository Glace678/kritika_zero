/* 【模块职责】定向回归拼图活动 0xF069 只读查询、0xFC22 九格位图去重、一次性满图奖励、重登持久化与异常回滚。
 * 【上游入口与下游输出】在隔离临时 SQLite 库中通过 P12WaveRouter 派发拼图路由并校验 S2C 与表状态。
 * 【线程模型与不变量】单测独占临时库并在退出前关闭批引擎与删临时文件，不触碰任何玩家存档。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更拼图状态机或协议编码后运行 java -ea org.jfzr.feature.P12PuzzleEventRegression。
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
import org.jfzr.economy.TradeModels;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;
import org.jfzr.util.SlotKey;

public final class P12PuzzleEventRegression {
  private static final String EVENT_ID = "EVT_SPRING_PUZZLE";
  private static final String PUZZLE_ITEM_ID = "Event_Puzzle_Piece";
  private static final int ACTOR_ID = 9101;
  private static final int ROLLBACK_ACTOR_ID = 9102;
  private static int assertions;

  private record DecodedPuzzleInfo(
      int result, Map<Integer, P12PuzzleEventService.BoardState> boards, long lastUpdateMicros) {}

  private P12PuzzleEventRegression() {}

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("jfzr-p12-puzzle-");
    Path dbPath = tempDir.resolve("puzzle-isolated.db");
    try {
      long savedMicros = runPrimaryLifecycle(dbPath);
      verifyReloginPersistence(dbPath, savedMicros);
      verifyAtomicRollbacks(dbPath);
      verifyMalformedRejection(dbPath);
      System.out.println("{\"p12PuzzleAssertions\":" + assertions + ",\"status\":\"PASS\"}");
    } finally {
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(Path.of(dbPath + "-wal"));
      Files.deleteIfExists(Path.of(dbPath + "-shm"));
      Files.deleteIfExists(tempDir);
    }
  }

  private static long runPrimaryLifecycle(Path dbPath) throws Exception {
    try (Database database = new Database(dbPath.toString())) {
      try {
        seedInventorySchema(database);
        Session session = makeSession(ACTOR_ID, 5101, "PuzzleHero");
        verifyReadOnlyQueryBeforeAnyWrite(database, session);
        seedItem(database, ACTOR_ID, 0, PUZZLE_ITEM_ID, 12);
        long latestMicros = verifyNineDistinctPiecesAndCompletionReward(database, session);
        verifyDuplicateCompletionRejected(database, session);
        verifyZeroBatchErrors(database);
        return latestMicros;
      } finally {
        P12WaveRouter.shutdownBatchEngine(database);
      }
    }
  }

  private static void verifyReadOnlyQueryBeforeAnyWrite(Database database, Session session)
      throws Exception {
    for (int round = 0; round < 3; round++) {
      byte[] body = round == 0 ? new byte[0] : RoleListBuilder.wstr(EVENT_ID);
      Packet reply = dispatchSingle(database, session, P12EventSessionService.OP_EVENT_PUZZLE_INFO, body);
      DecodedPuzzleInfo decoded = decodePuzzleEventInfo(reply.body());
      check(decoded.result() == 0, "0xF069 read-only query Result=0");
      check(decoded.boards().isEmpty(), "0xF069 returns empty BoardInfos before any use");
      check(decoded.lastUpdateMicros() == 0L, "0xF069 LastUpdateTime=0 before any use");
    }
    try (Connection conn = database.open()) {
      check(!TradeModels.tableExists(conn, "p12_puzzle_board"), "0xF069 must not create p12_puzzle_board");
    }
  }

  private static long verifyNineDistinctPiecesAndCompletionReward(
      Database database, Session session) throws Exception {
    Set<Integer> litPieces = new HashSet<>();
    int expectedMask = 0;
    long latestMicros = 0L;
    for (int step = 1; step <= P12PuzzleEventService.PIECE_COUNT; step++) {
      Map<String, Object> useReply = usePuzzle(database, session, EVENT_ID, 1, PUZZLE_ITEM_ID);
      check(asInt(useReply.get("Result")) == 0, "0xFC22 step " + step + " Result=0");
      check(asInt(useReply.get("BoardNumber")) == 1, "0xFC22 BoardNumber=1");
      int piece = asInt(useReply.get("SelectedPieceNumber"));
      check(piece >= 0 && piece < P12PuzzleEventService.PIECE_COUNT, "piece in 0..8");
      check(litPieces.add(piece), "piece " + piece + " not duplicated at step " + step);
      expectedMask |= (1 << piece);

      boolean isFinal = step == P12PuzzleEventService.PIECE_COUNT;
      String expectedReward =
          isFinal
              ? P12PuzzleEventService.COMPLETE_REWARD_ITEM_ID
              : P12PuzzleEventService.PIECE_REWARD_ITEM_ID;
      check(expectedReward.equals(useReply.get("RewardItemId")), "RewardItemId matches step " + step);
      check(asInt(useReply.get("RewardItemCount")) == 1, "RewardItemCount=1 at step " + step);

      check(itemCount(database, ACTOR_ID, PUZZLE_ITEM_ID) == 12 - step, "puzzle item deducted");
      check(
          itemCount(database, ACTOR_ID, P12PuzzleEventService.PIECE_REWARD_ITEM_ID) == step,
          "piece reward granted at step " + step);
      check(
          itemCount(database, ACTOR_ID, P12PuzzleEventService.COMPLETE_REWARD_ITEM_ID) == (isFinal ? 1 : 0),
          "completion reward granted only on 9th piece");

      latestMicros = verifyReadOnlyInfoMatches(database, session, expectedMask, isFinal);
    }
    check(expectedMask == P12PuzzleEventService.FULL_BOARD_MASK, "all 9 bits set (0x1FF)");
    return latestMicros;
  }

  private static long verifyReadOnlyInfoMatches(
      Database database, Session session, int expectedMask, boolean expectedRewarded)
      throws Exception {
    long beforeEpoch = readLastUpdateEpoch(database, ACTOR_ID, EVENT_ID, 1);
    Packet reply1 =
        dispatchSingle(
            database,
            session,
            P12EventSessionService.OP_EVENT_PUZZLE_INFO,
            RoleListBuilder.wstr(EVENT_ID));
    Packet reply2 =
        dispatchSingle(
            database,
            session,
            P12EventSessionService.OP_EVENT_PUZZLE_INFO,
            RoleListBuilder.wstr(EVENT_ID));
    DecodedPuzzleInfo info1 = decodePuzzleEventInfo(reply1.body());
    DecodedPuzzleInfo info2 = decodePuzzleEventInfo(reply2.body());
    check(info1.result() == 0 && info2.result() == 0, "repeated 0xF069 Result=0");
    P12PuzzleEventService.BoardState board = info1.boards().get(1);
    check(board != null, "board 1 present in BoardInfos");
    check(board.pieceMask() == expectedMask, "BoardInfos piece_mask matches");
    check(board.completionRewarded() == expectedRewarded, "BoardInfos completion_rewarded matches");
    check(info1.lastUpdateMicros() > 0L, "LastUpdateTime populated");
    check(info1.lastUpdateMicros() == info2.lastUpdateMicros(), "repeated 0xF069 LastUpdateTime stable");
    check(
        readLastUpdateEpoch(database, ACTOR_ID, EVENT_ID, 1) == beforeEpoch,
        "0xF069 did not mutate last_update_epoch");
    return info1.lastUpdateMicros();
  }

  private static void verifyDuplicateCompletionRejected(Database database, Session session)
      throws Exception {
    Map<String, Object> dup = usePuzzle(database, session, EVENT_ID, 1, PUZZLE_ITEM_ID);
    check(asInt(dup.get("Result")) == 1, "10th 0xFC22 on completed board rejected");
    check(itemCount(database, ACTOR_ID, PUZZLE_ITEM_ID) == 3, "no item consumed on rejected 10th use");
    check(
        itemCount(database, ACTOR_ID, P12PuzzleEventService.PIECE_REWARD_ITEM_ID) == 9,
        "no extra piece reward on rejected 10th use");
    check(
        itemCount(database, ACTOR_ID, P12PuzzleEventService.COMPLETE_REWARD_ITEM_ID) == 1,
        "completion reward never granted twice");
  }

  private static void verifyReloginPersistence(Path dbPath, long expectedMicros) throws Exception {
    try (Database reopened = new Database(dbPath.toString())) {
      try {
        Session reloginSession = makeSession(ACTOR_ID, 5199, "PuzzleHero");
        Packet reply =
            dispatchSingle(
                reopened,
                reloginSession,
                P12EventSessionService.OP_EVENT_PUZZLE_INFO,
                RoleListBuilder.wstr(EVENT_ID));
        DecodedPuzzleInfo info = decodePuzzleEventInfo(reply.body());
        check(info.result() == 0, "relogin 0xF069 Result=0");
        P12PuzzleEventService.BoardState board = info.boards().get(1);
        check(board != null && board.pieceMask() == P12PuzzleEventService.FULL_BOARD_MASK,
            "relogin preserved 0x1FF mask");
        check(board.completionRewarded(), "relogin preserved completion_rewarded=1");
        check(info.lastUpdateMicros() == expectedMicros, "relogin preserved LastUpdateTime");

        Map<String, Object> dup = usePuzzle(reopened, reloginSession, EVENT_ID, 1, PUZZLE_ITEM_ID);
        check(asInt(dup.get("Result")) == 1, "relogin duplicate completion rejected");
        check(
            itemCount(reopened, ACTOR_ID, P12PuzzleEventService.COMPLETE_REWARD_ITEM_ID) == 1,
            "relogin completion reward still 1");
        verifyZeroBatchErrors(reopened);
      } finally {
        P12WaveRouter.shutdownBatchEngine(reopened);
      }
    }
  }

  private static void verifyAtomicRollbacks(Path dbPath) throws Exception {
    try (Database database = new Database(dbPath.toString())) {
      try {
        Session actor = makeSession(ROLLBACK_ACTOR_ID, 5202, "RollbackTester");
        Map<String, Object> missingItem = usePuzzle(database, actor, EVENT_ID, 1, PUZZLE_ITEM_ID);
        check(asInt(missingItem.get("Result")) == 1, "0xFC22 rejects when puzzle item missing");
        check(readBoardRowCount(database, ROLLBACK_ACTOR_ID) == 0, "no board row created on missing item");

        seedItem(database, ROLLBACK_ACTOR_ID, 0, PUZZLE_ITEM_ID, 2);
        for (int slot = 1; slot < InventoryDao.SLOT_COUNT; slot++) {
          seedItem(database, ROLLBACK_ACTOR_ID, slot, "DUMMY_FILLER_" + slot, 1);
        }
        Map<String, Object> fullBag = usePuzzle(database, actor, EVENT_ID, 1, PUZZLE_ITEM_ID);
        check(asInt(fullBag.get("Result")) == 1, "0xFC22 rejects when inventory full for reward");
        check(
            itemCount(database, ROLLBACK_ACTOR_ID, PUZZLE_ITEM_ID) == 2,
            "puzzle item deduction rolled back on reward failure");
        check(
            readBoardRowCount(database, ROLLBACK_ACTOR_ID) == 0,
            "p12_puzzle_board insert rolled back on reward failure");
        check(
            itemCount(database, ROLLBACK_ACTOR_ID, P12PuzzleEventService.PIECE_REWARD_ITEM_ID) == 0,
            "no partial reward persisted on rollback");
        verifyZeroBatchErrors(database);
      } finally {
        P12WaveRouter.shutdownBatchEngine(database);
      }
    }
  }

  private static void verifyMalformedRejection(Path dbPath) throws Exception {
    try (Database database = new Database(dbPath.toString())) {
      try {
        Session actor = makeSession(ACTOR_ID, 5101, "PuzzleHero");
        byte[][] badPayloads = {
          new byte[] {(byte) 0xFF},
          new byte[] {(byte) 0xFF, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF}
        };
        for (byte[] bad : badPayloads) {
          Packet infoReply =
              dispatchSingle(database, actor, P12EventSessionService.OP_EVENT_PUZZLE_INFO, bad);
          check(decodePuzzleEventInfo(infoReply.body()).result() == 1, "malformed 0xF069 rejected");
          Packet useReply =
              dispatchSingle(database, actor, P12EventSessionService.OP_EVENT_PUZZLE_USE, bad);
          Map<String, Object> decodedUse =
              P12BinaryWireCodec.decodeReply(
                  P12BinaryWireCodec.route(P12EventSessionService.OP_EVENT_PUZZLE_USE),
                  useReply.body());
          check(asInt(decodedUse.get("Result")) == 1, "malformed 0xFC22 rejected");
        }
        verifyZeroBatchErrors(database);
      } finally {
        P12WaveRouter.shutdownBatchEngine(database);
      }
    }
  }

  private static Map<String, Object> usePuzzle(
      Database database, Session session, String eventId, int boardNumber, String itemId) {
    byte[] body =
        new PacketWriter()
            .bytes(RoleListBuilder.wstr(eventId))
            .u32(boardNumber)
            .bytes(RoleListBuilder.wstr(itemId))
            .toByteArray();
    Packet reply = dispatchSingle(database, session, P12EventSessionService.OP_EVENT_PUZZLE_USE, body);
    return P12BinaryWireCodec.decodeReply(
        P12BinaryWireCodec.route(P12EventSessionService.OP_EVENT_PUZZLE_USE), reply.body());
  }

  private static Packet dispatchSingle(
      Database database, Session session, int opcode, byte[] body) {
    List<Packet> emitted = new ArrayList<>();
    boolean handled = P12WaveRouter.dispatch(database, session, new Packet(opcode, body), emitted::add);
    check(handled, "dispatched opcode 0x" + Integer.toHexString(opcode));
    check(emitted.size() == 1, "single reply for opcode 0x" + Integer.toHexString(opcode));
    return emitted.get(0);
  }

  private static void seedInventorySchema(Database database) throws Exception {
    try (Connection conn = database.open();
        Statement stmt = conn.createStatement()) {
      stmt.execute(
          "CREATE TABLE IF NOT EXISTS character_inventory("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT,"
              + "character_id INTEGER NOT NULL,"
              + "slot_key INTEGER NOT NULL,"
              + "slot_index INTEGER NOT NULL,"
              + "item_serial INTEGER NOT NULL,"
              + "item_serial_hi INTEGER DEFAULT 0,"
              + "item_id TEXT NOT NULL,"
              + "item_row_id INTEGER DEFAULT 0,"
              + "grade TEXT DEFAULT 'NORMAL',"
              + "durability REAL DEFAULT 100,"
              + "stack_count INTEGER DEFAULT 1,"
              + "equipped INTEGER DEFAULT 0,"
              + "tab INTEGER NOT NULL DEFAULT 0)");
    }
  }

  private static void seedItem(
      Database database, int characterId, int slotIndex, String itemId, int stackCount)
      throws Exception {
    String sql =
        "INSERT INTO character_inventory "
            + "(character_id, slot_key, slot_index, item_serial, item_serial_hi, item_id, "
            + "item_row_id, grade, durability, stack_count, equipped, tab) "
            + "VALUES (?, ?, ?, ?, 0, ?, 0, 'NORMAL', 100, ?, 0, 0)";
    try (Connection conn = database.open();
        PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setInt(1, characterId);
      stmt.setInt(2, SlotKey.of(slotIndex));
      stmt.setInt(3, slotIndex);
      stmt.setLong(4, characterId * 1000L + slotIndex + 1L);
      stmt.setString(5, itemId);
      stmt.setInt(6, stackCount);
      stmt.executeUpdate();
    }
  }

  private static int itemCount(Database database, int characterId, String itemId) throws Exception {
    String sql =
        "SELECT COALESCE(SUM(stack_count), 0) FROM character_inventory "
            + "WHERE character_id = ? AND item_id = ? AND equipped = 0";
    try (Connection conn = database.open();
        PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setInt(1, characterId);
      stmt.setString(2, itemId);
      try (ResultSet rows = stmt.executeQuery()) {
        return rows.next() ? rows.getInt(1) : 0;
      }
    }
  }

  private static long readLastUpdateEpoch(
      Database database, int characterId, String eventId, int boardNumber) throws Exception {
    String sql =
        "SELECT last_update_epoch FROM p12_puzzle_board "
            + "WHERE character_id = ? AND event_id = ? AND board_number = ?";
    try (Connection conn = database.open();
        PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setInt(1, characterId);
      stmt.setString(2, eventId);
      stmt.setInt(3, boardNumber);
      try (ResultSet rows = stmt.executeQuery()) {
        return rows.next() ? rows.getLong(1) : -1L;
      }
    }
  }

  private static int readBoardRowCount(Database database, int characterId) throws Exception {
    String sql = "SELECT COUNT(*) FROM p12_puzzle_board WHERE character_id = ?";
    try (Connection conn = database.open();
        PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setInt(1, characterId);
      try (ResultSet rows = stmt.executeQuery()) {
        return rows.next() ? rows.getInt(1) : 0;
      }
    }
  }

  private static void verifyZeroBatchErrors(Database database) {
    SqliteWriteBatchEngine engine = P12WaveRouter.batchEngineFor(database);
    check(engine != null && engine.errors() == 0L, "WAL batch engine 0 errors");
  }

  private static Session makeSession(int characterId, int serial, String account) {
    Session session = new Session("p12-puzzle-" + characterId, null, null);
    session.characterId(characterId);
    session.playerSerial(serial);
    session.account(account);
    return session;
  }

  private static int asInt(Object value) {
    return ((Number) value).intValue();
  }

  private static DecodedPuzzleInfo decodePuzzleEventInfo(byte[] body) {
    PacketReader reader = new PacketReader(body);
    int result = (int) reader.u32();
    check(reader.u16() == 1614 && reader.u16() == 43626, "PuzzleInfo struct header");
    check(reader.u16() == 3999 && reader.u16() == P12BinaryWireCodec.MAP_TYPE_TAG, "BoardInfos map header");
    int count = (int) reader.u32();
    LinkedHashMap<Integer, P12PuzzleEventService.BoardState> boards = new LinkedHashMap<>();
    for (int index = 0; index < count; index++) {
      int boardNum = (int) reader.u32();
      int mask = (int) reader.u32();
      boolean rewarded = reader.u8() == 1;
      boards.put(boardNum, new P12PuzzleEventService.BoardState(boardNum, mask, rewarded, 0L));
    }
    check(
        reader.u16() == 50607 && reader.u16() == P12BinaryWireCodec.DATETIME_TYPE_TAG,
        "LastUpdateTime header");
    long lastUpdateMicros = reader.u64();
    check(reader.remaining() == 0, "PuzzleEventInfo 0 unread bytes");
    return new DecodedPuzzleInfo(result, Map.copyOf(boards), lastUpdateMicros);
  }

  private static void check(boolean condition, String label) {
    assertions++;
    if (!condition) {
      throw new AssertionError("P12PuzzleEventRegression failed: " + label);
    }
  }
}
