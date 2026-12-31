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
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.jfzr.admin.SqliteWriteBatchEngine;
import org.jfzr.data.Database;
import org.jfzr.data.dao.InventoryDao;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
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
  private static final String FAKE_EVENT_ID = "FAKE_EVT";
  private static final String PUZZLE_ITEM_ID = "Event_Puzzle_Piece";
  private static final String NON_PUZZLE_ITEM_ID = "Common_HP_Potion";
  private static final int ACTOR_ID = 9101;
  private static final int ROLLBACK_ACTOR_ID = 9102;
  private static final int SECURITY_ACTOR_ID = 9103;
  private static final int RACE_ACTOR_ID = 9104;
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
      verifySecurityAndBoundaryRejections(dbPath);
      verifyConcurrencyIdempotency(dbPath);
      verifyExpiredWindowRejection(dbPath);
      verifyCrossNamespaceIsolation();
      verifyExpiredPuzzleItemFiltering(tempDir.resolve("puzzle-expiry.db"));
      verifyAtomicRollbacks(dbPath);
      verifyMalformedRejection(dbPath);
      verifyPuzzleAttendance0xA5C7SecurityAndSync();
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
        configureEventWindow(database, EVENT_ID, true, -60_000L, 60_000L);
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
        verifyBoardTwoUnlockedAfterBoardOneComplete(reopened, reloginSession);
        verifyStockSyncMarkers(reopened, reloginSession);
        verifyZeroBatchErrors(reopened);
      } finally {
        P12WaveRouter.shutdownBatchEngine(reopened);
      }
    }
  }

  private static void verifyStockSyncMarkers(Database database, Session session) {
    P12WaveStateDao dao = new P12WaveStateDao(database, P12WaveRouter.batchEngineFor(database));
    Map<String, Object> infoOverrides = new HashMap<>();
    P12PuzzleEventService.handlePuzzleInfo(
        dao,
        session.characterId(),
        new Packet(P12EventSessionService.OP_EVENT_PUZZLE_INFO, RoleListBuilder.wstr(EVENT_ID)),
        infoOverrides);
    check(
        !infoOverrides.containsKey(P12StockSaveBridge.STOCK_INVENTORY_SYNC_KEY),
        "0xF069 read-only does not set STOCK_INVENTORY_SYNC_KEY");

    byte[] completedBoardBody =
        new PacketWriter()
            .bytes(RoleListBuilder.wstr(EVENT_ID))
            .u32(1)
            .bytes(RoleListBuilder.wstr(PUZZLE_ITEM_ID))
            .toByteArray();
    Map<String, Object> rejectedOverrides = new HashMap<>();
    boolean rejected = false;
    try {
      P12PuzzleEventService.handleUsePuzzleItem(
          dao,
          session.characterId(),
          new Packet(P12EventSessionService.OP_EVENT_PUZZLE_USE, completedBoardBody),
          rejectedOverrides);
    } catch (P12WaveStateDao.BusinessRejectionException expected) {
      rejected = true;
    }
    check(rejected, "rejected 0xFC22 throws BusinessRejectionException");
    check(
        !rejectedOverrides.containsKey(P12StockSaveBridge.STOCK_INVENTORY_SYNC_KEY),
        "rejected 0xFC22 does not set STOCK_INVENTORY_SYNC_KEY");

    byte[] boardTwoBody =
        new PacketWriter()
            .bytes(RoleListBuilder.wstr(EVENT_ID))
            .u32(2)
            .bytes(RoleListBuilder.wstr(PUZZLE_ITEM_ID))
            .toByteArray();
    Map<String, Object> useOverrides = new HashMap<>();
    P12PuzzleEventService.handleUsePuzzleItem(
        dao,
        session.characterId(),
        new Packet(P12EventSessionService.OP_EVENT_PUZZLE_USE, boardTwoBody),
        useOverrides);
    check(asInt(useOverrides.get("Result")) == 0, "committed 0xFC22 Result=0");
    check(
        useOverrides.get(P12StockSaveBridge.STOCK_INVENTORY_SYNC_KEY) instanceof List<?> list
            && list.size() >= 2,
        "committed 0xFC22 sets STOCK_INVENTORY_SYNC_KEY for cost + reward");
  }

  private static void verifyBoardTwoUnlockedAfterBoardOneComplete(
      Database database, Session session) throws Exception {
    Map<String, Object> board2Use = usePuzzle(database, session, EVENT_ID, 2, PUZZLE_ITEM_ID);
    check(asInt(board2Use.get("Result")) == 0, "board 2 unlocked after board 1 completed");
    check(asInt(board2Use.get("BoardNumber")) == 2, "0xFC22 BoardNumber=2");
    check(itemCount(database, ACTOR_ID, PUZZLE_ITEM_ID) == 2, "board 2 consumed 1 puzzle item");
  }

  private static void verifySecurityAndBoundaryRejections(Path dbPath) throws Exception {
    try (Database database = new Database(dbPath.toString())) {
      try {
        Session attacker = makeSession(SECURITY_ACTOR_ID, 5303, "SecurityTester");
        seedItem(database, SECURITY_ACTOR_ID, 0, NON_PUZZLE_ITEM_ID, 5);
        seedItem(database, SECURITY_ACTOR_ID, 1, PUZZLE_ITEM_ID, 5);

        // 1. Non-whitelisted consumable item rejected with zero inventory/board mutation.
        Map<String, Object> badItem =
            usePuzzle(database, attacker, EVENT_ID, 1, NON_PUZZLE_ITEM_ID);
        check(asInt(badItem.get("Result")) == 1, "non-whitelisted itemId rejected");
        check(
            itemCount(database, SECURITY_ACTOR_ID, NON_PUZZLE_ITEM_ID) == 5,
            "non-whitelisted item count unchanged");
        check(
            readBoardRowCount(database, SECURITY_ACTOR_ID) == 0,
            "non-whitelisted item must not create board row");

        // 2. Unregistered eventId rejected on both 0xF069 and 0xFC22 with zero board rows.
        Packet fakeInfo =
            dispatchSingle(
                database,
                attacker,
                P12EventSessionService.OP_EVENT_PUZZLE_INFO,
                RoleListBuilder.wstr(FAKE_EVENT_ID));
        check(decodePuzzleEventInfo(fakeInfo.body()).result() == 1, "unregistered 0xF069 rejected");
        Map<String, Object> fakeUse =
            usePuzzle(database, attacker, FAKE_EVENT_ID, 1, PUZZLE_ITEM_ID);
        check(asInt(fakeUse.get("Result")) == 1, "unregistered eventId 0xFC22 rejected");
        check(
            itemCount(database, SECURITY_ACTOR_ID, PUZZLE_ITEM_ID) == 5,
            "unregistered eventId must not deduct puzzle item");
        check(
            readBoardRowCount(database, SECURITY_ACTOR_ID) == 0,
            "unregistered eventId must not create board row");

        // 3. Out-of-range boardNumber (0, MAX+1, 99999) and skipping incomplete board 1 rejected.
        int[] invalidBoards = {0, P12PuzzleEventService.MAX_BOARD_NUMBER + 1, 99999, 2};
        for (int boardNum : invalidBoards) {
          Map<String, Object> badBoard =
              usePuzzle(database, attacker, EVENT_ID, boardNum, PUZZLE_ITEM_ID);
          check(
              asInt(badBoard.get("Result")) == 1,
              "invalid/skipped boardNumber=" + boardNum + " rejected");
        }
        check(
            itemCount(database, SECURITY_ACTOR_ID, PUZZLE_ITEM_ID) == 5,
            "invalid/skipped boardNumber must not deduct puzzle item");
        check(
            readBoardRowCount(database, SECURITY_ACTOR_ID) == 0,
            "invalid/skipped boardNumber must not create board row");

        // Partially progress board 1 (1/9) and verify board 2 is still rejected.
        Map<String, Object> board1Step1 = usePuzzle(database, attacker, EVENT_ID, 1, PUZZLE_ITEM_ID);
        check(asInt(board1Step1.get("Result")) == 0, "board 1 first piece succeeds");
        Map<String, Object> skipIncomplete =
            usePuzzle(database, attacker, EVENT_ID, 2, PUZZLE_ITEM_ID);
        check(asInt(skipIncomplete.get("Result")) == 1, "board 2 rejected while board 1 incomplete");
        check(
            itemCount(database, SECURITY_ACTOR_ID, PUZZLE_ITEM_ID) == 4,
            "rejected board 2 skip must not deduct puzzle item");
        check(
            readBoardRowCount(database, SECURITY_ACTOR_ID) == 1,
            "rejected board 2 skip must not create board 2 row");
        verifyZeroBatchErrors(database);
      } finally {
        P12WaveRouter.shutdownBatchEngine(database);
      }
    }
  }

  private static void verifyConcurrencyIdempotency(Path dbPath) throws Exception {
    try (Database database = new Database(dbPath.toString())) {
      ExecutorService pool = Executors.newFixedThreadPool(6);
      try {
        // A. Concurrent submission with only 1 puzzle item left -> exactly 1 thread succeeds.
        Session raceActor = makeSession(RACE_ACTOR_ID, 5404, "RaceTester");
        seedItem(database, RACE_ACTOR_ID, 0, PUZZLE_ITEM_ID, 1);
        int singleItemWins = runConcurrentUse(database, pool, raceActor, EVENT_ID, 1, 6);
        check(singleItemWins == 1, "concurrent last-item submit succeeds once, got " + singleItemWins);
        check(itemCount(database, RACE_ACTOR_ID, PUZZLE_ITEM_ID) == 0, "last puzzle item deducted once");
        check(
            itemCount(database, RACE_ACTOR_ID, P12PuzzleEventService.PIECE_REWARD_ITEM_ID) == 1,
            "piece reward granted once under concurrency");

        // B. Bring board 1 to 8/9 lit pieces, give 5 items, and submit 6 concurrent completion calls.
        seedItem(database, RACE_ACTOR_ID, 0, PUZZLE_ITEM_ID, 12);
        for (int i = 0; i < P12PuzzleEventService.PIECE_COUNT - 2; i++) {
          Map<String, Object> reply = usePuzzle(database, raceActor, EVENT_ID, 1, PUZZLE_ITEM_ID);
          check(asInt(reply.get("Result")) == 0, "setup piece " + (i + 2) + " succeeds");
        }
        int completionWins = runConcurrentUse(database, pool, raceActor, EVENT_ID, 1, 6);
        check(
            completionWins == 1,
            "concurrent board completion succeeds once, got " + completionWins);
        check(
            itemCount(database, RACE_ACTOR_ID, P12PuzzleEventService.COMPLETE_REWARD_ITEM_ID) == 1,
            "completion reward granted strictly once under concurrency");
        check(
            itemCount(database, RACE_ACTOR_ID, PUZZLE_ITEM_ID) == 4,
            "concurrent completion consumes exactly 1 final item");
        verifyZeroBatchErrors(database);
      } finally {
        pool.shutdownNow();
        P12WaveRouter.shutdownBatchEngine(database);
      }
    }
  }

  private static int runConcurrentUse(
      Database database,
      ExecutorService pool,
      Session actor,
      String eventId,
      int boardNumber,
      int threads)
      throws Exception {
    CountDownLatch ready = new CountDownLatch(threads);
    CountDownLatch start = new CountDownLatch(1);
    List<Future<Boolean>> futures = new ArrayList<>(threads);
    for (int i = 0; i < threads; i++) {
      futures.add(
          pool.submit(
              () -> {
                ready.countDown();
                start.await();
                Map<String, Object> reply =
                    usePuzzle(database, actor, eventId, boardNumber, PUZZLE_ITEM_ID);
                return asInt(reply.get("Result")) == 0;
              }));
    }
    ready.await();
    start.countDown();
    int successes = 0;
    for (Future<Boolean> future : futures) {
      if (future.get()) {
        successes++;
      }
    }
    return successes;
  }

  private static void verifyExpiredWindowRejection(Path dbPath) throws Exception {
    try (Database database = new Database(dbPath.toString())) {
      try {
        Session actor = makeSession(ACTOR_ID, 5101, "PuzzleHero");
        int itemsBefore = itemCount(database, ACTOR_ID, PUZZLE_ITEM_ID);
        configureEventWindow(database, EVENT_ID, true, -120_000L, -60_000L);
        Packet expiredInfo =
            dispatchSingle(
                database,
                actor,
                P12EventSessionService.OP_EVENT_PUZZLE_INFO,
                RoleListBuilder.wstr(EVENT_ID));
        check(decodePuzzleEventInfo(expiredInfo.body()).result() == 1, "expired 0xF069 rejected");
        Map<String, Object> expiredUse = usePuzzle(database, actor, EVENT_ID, 2, PUZZLE_ITEM_ID);
        check(asInt(expiredUse.get("Result")) == 1, "expired 0xFC22 rejected");
        check(
            itemCount(database, ACTOR_ID, PUZZLE_ITEM_ID) == itemsBefore,
            "expired window must not deduct puzzle item");
        configureEventWindow(database, EVENT_ID, true, -60_000L, 60_000L);
        verifyZeroBatchErrors(database);
      } finally {
        P12WaveRouter.shutdownBatchEngine(database);
      }
    }
  }

  private static void verifyExpiredPuzzleItemFiltering(Path expiryDbPath) throws Exception {
    try (Database database = new Database(expiryDbPath.toString())) {
      try {
        try (Connection conn = database.open();
            Statement stmt = conn.createStatement()) {
          stmt.execute(
              "CREATE TABLE character_inventory("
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
                  + "tab INTEGER NOT NULL DEFAULT 0,"
                  + "expire_time TEXT DEFAULT '')");
          stmt.execute(
              "INSERT INTO character_inventory "
                  + "(character_id, slot_key, slot_index, item_serial, item_id, stack_count, equipped, tab, expire_time) "
                  + "VALUES (9105, 100, 0, 910501, '" + PUZZLE_ITEM_ID
                  + "', 2, 0, 0, '2000-01-01 00:00:00')");
          stmt.execute(
              "INSERT INTO character_inventory "
                  + "(character_id, slot_key, slot_index, item_serial, item_id, stack_count, equipped, tab, expire_time) "
                  + "VALUES (9105, 101, 1, 910502, '" + PUZZLE_ITEM_ID
                  + "', 1, 0, 0, '2099-01-01 00:00:00')");
        }
        configureEventWindow(database, EVENT_ID, true, -60_000L, 60_000L);
        Session actor = makeSession(9105, 5505, "ExpiryPuzzleTester");

        // Mixed expired (slot 0) + valid (slot 1): skips expired row and consumes valid row.
        Map<String, Object> validUse = usePuzzle(database, actor, EVENT_ID, 1, PUZZLE_ITEM_ID);
        check(asInt(validUse.get("Result")) == 0, "mixed expiry consumes valid puzzle piece");
        check(itemCount(database, 9105, PUZZLE_ITEM_ID) == 2, "expired row untouched, valid row consumed");
        check(
            itemCount(database, 9105, P12PuzzleEventService.PIECE_REWARD_ITEM_ID) == 1,
            "valid piece granted 1 piece reward");

        // Only expired row remains: must reject without mutating board or inventory.
        Map<String, Object> expiredUse = usePuzzle(database, actor, EVENT_ID, 1, PUZZLE_ITEM_ID);
        check(asInt(expiredUse.get("Result")) == 1, "expired-only puzzle piece rejected");
        check(itemCount(database, 9105, PUZZLE_ITEM_ID) == 2, "expired puzzle piece stack unchanged");
        check(
            itemCount(database, 9105, P12PuzzleEventService.PIECE_REWARD_ITEM_ID) == 1,
            "rejected expired puzzle piece grants no reward");
        verifyZeroBatchErrors(database);
      } finally {
        P12WaveRouter.shutdownBatchEngine(database);
      }
    } finally {
      Files.deleteIfExists(expiryDbPath);
      Files.deleteIfExists(Path.of(expiryDbPath + "-wal"));
      Files.deleteIfExists(Path.of(expiryDbPath + "-shm"));
    }
  }

  private static void configureEventWindow(
      Database database, String eventKey, boolean enabled, long startOffsetMs, long endOffsetMs) {
    long now = System.currentTimeMillis();
    P12WaveStateDao dao = new P12WaveStateDao(database, P12WaveRouter.batchEngineFor(database));
    P12PuzzleEventService.configureEventWindow(
        dao, eventKey, enabled, now + startOffsetMs, now + endOffsetMs);
  }

  private static void verifyCrossNamespaceIsolation() throws Exception {
    Path tempDir = Files.createTempDirectory("jfzr-p12-puzzle-ns-");
    Path dbPath = tempDir.resolve("puzzle-ns.db");
    try (Database database = new Database(dbPath.toString())) {
      try {
        seedInventorySchema(database);
        int actorId = 9199;
        seedItem(database, actorId, 0, PUZZLE_ITEM_ID, 5);
        Session session = makeSession(actorId, 5999, "PuzzleNsTester");
        P12WaveStateDao dao = new P12WaveStateDao(database, P12WaveRouter.batchEngineFor(database));
        check(
            "puzzle:fatigue_event".equals(P12PuzzleEventService.eventConfigKey("fatigue_event")),
            "puzzle eventConfigKey prefixes fatigue_event");
        check(
            "puzzle:bingo:EVT_1".equals(P12PuzzleEventService.eventConfigKey("bingo:EVT_1")),
            "puzzle eventConfigKey does not bypass existing prefix");
        String[] foreignKeys = {
          P12EventConfigStore.EVENT_KEY_FATIGUE,
          "attendance_roulette:DEFAULT",
          "minigame:paper_airplane",
          "bingo:B1",
          "bingo:EVT_1",
          "EVT_BARE_PUZZLE",
          P12PuzzleEventService.DEFAULT_EVENT_ID
        };
        for (String key : foreignKeys) {
          P12EventConfigStore.configureWindow(dao, key, true, 0L, 0L);
        }
        for (String key : foreignKeys) {
          assertCrossNamespaceRejected(database, dao, session, actorId, key);
        }
        Packet emptyProbe =
            dispatchSingle(database, session, P12EventSessionService.OP_EVENT_PUZZLE_INFO, new byte[0]);
        DecodedPuzzleInfo probeInfo = decodePuzzleEventInfo(emptyProbe.body());
        check(probeInfo.result() == 0 && probeInfo.boards().isEmpty(), "bare default empty probe empty");
        check(itemCount(database, actorId, PUZZLE_ITEM_ID) == 5, "cross-ns never consumes puzzle item");
        check(
            itemCount(database, actorId, P12PuzzleEventService.PIECE_REWARD_ITEM_ID) == 0,
            "cross-ns never grants piece reward");
        try (Connection conn = database.open()) {
          check(!TradeModels.tableExists(conn, "p12_puzzle_board"), "cross-ns never creates board table");
          check(
              !TradeModels.tableExists(conn, "p12_puzzle_attendance"),
              "cross-ns 0xA5C7 never creates attendance table");
        }
        verifyZeroBatchErrors(database);
      } finally {
        P12WaveRouter.shutdownBatchEngine(database);
      }
    } finally {
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(Path.of(dbPath + "-wal"));
      Files.deleteIfExists(Path.of(dbPath + "-shm"));
      Files.deleteIfExists(tempDir);
    }
  }

  private static void assertCrossNamespaceRejected(
      Database database, P12WaveStateDao dao, Session session, int actorId, String key) {
    byte[] infoBody = RoleListBuilder.wstr(key);
    boolean infoRejected = false;
    try {
      P12PuzzleEventService.handlePuzzleInfo(
          dao, actorId, new Packet(P12EventSessionService.OP_EVENT_PUZZLE_INFO, infoBody), new HashMap<>());
    } catch (BusinessRejectionException expected) {
      infoRejected = true;
    }
    check(infoRejected, "direct handlePuzzleInfo throws BusinessRejectionException for " + key);
    Packet infoReply =
        dispatchSingle(database, session, P12EventSessionService.OP_EVENT_PUZZLE_INFO, infoBody);
    check(decodePuzzleEventInfo(infoReply.body()).result() == 1, "0xF069 rejected for " + key);

    byte[] useBody =
        new PacketWriter()
            .bytes(infoBody)
            .u32(1)
            .bytes(RoleListBuilder.wstr(PUZZLE_ITEM_ID))
            .toByteArray();
    boolean useRejected = false;
    try {
      P12PuzzleEventService.handleUsePuzzleItem(
          dao, actorId, new Packet(P12EventSessionService.OP_EVENT_PUZZLE_USE, useBody), new HashMap<>());
    } catch (BusinessRejectionException expected) {
      useRejected = true;
    }
    check(useRejected, "direct handleUsePuzzleItem throws BusinessRejectionException for " + key);
    Map<String, Object> useReply = usePuzzle(database, session, key, 1, PUZZLE_ITEM_ID);
    check(asInt(useReply.get("Result")) == 1, "0xFC22 rejected for " + key);

    Map<String, Object> attendOverrides = new HashMap<>();
    boolean attendRejected = false;
    try {
      P12PuzzleEventService.handleActivePuzzleAttendance(
          dao,
          actorId,
          new Packet(P12EventSessionService.OP_EVENT_PUZZLE_ATTENDANCE, infoBody),
          attendOverrides);
    } catch (BusinessRejectionException expected) {
      attendRejected = true;
    }
    check(
        attendRejected,
        "direct handleActivePuzzleAttendance throws BusinessRejectionException for " + key);
    check(
        !attendOverrides.containsKey(P12StockSaveBridge.STOCK_INVENTORY_SYNC_KEY),
        "rejected 0xA5C7 does not set STOCK_INVENTORY_SYNC_KEY for " + key);
    Packet attendReply =
        dispatchSingle(database, session, P12EventSessionService.OP_EVENT_PUZZLE_ATTENDANCE, infoBody);
    Map<String, Object> decodedAttend =
        P12BinaryWireCodec.decodeReply(
            P12BinaryWireCodec.route(P12EventSessionService.OP_EVENT_PUZZLE_ATTENDANCE),
            attendReply.body());
    check(asInt(decodedAttend.get("Result")) == 1, "0xA5C7 wire rejected for " + key);
  }

  private static void verifyPuzzleAttendance0xA5C7SecurityAndSync() throws Exception {
    verifyAttendanceCrossNamespaceAndDoublePrefixBlocked();
    verifyAttendanceWindowExpiryAndClockRollback();
    verifyAttendanceMissingInventoryFailClosed();
  }

  private static void verifyAttendanceCrossNamespaceAndDoublePrefixBlocked() throws Exception {
    Path tempDir = Files.createTempDirectory("jfzr-p12-puzzle-att-ns-");
    Path dbPath = tempDir.resolve("puzzle-att-ns.db");
    try (Database database = new Database(dbPath.toString())) {
      try {
        seedInventorySchema(database);
        int actorId = 9211;
        Session session = makeSession(actorId, 6211, "AttendNsTester");
        P12WaveStateDao dao = new P12WaveStateDao(database, P12WaveRouter.batchEngineFor(database));
        P12EventConfigStore.configureWindow(dao, "attendance_roulette:DEFAULT", true, 0L, 0L);
        P12EventConfigStore.configureWindow(dao, "bingo:B1", true, 0L, 0L);
        P12PuzzleEventService.configureEventWindow(dao, "EVT_1", true, 0L, 0L);

        String[] forgedKeys = {
          "attendance_roulette:DEFAULT", "bingo:B1", "puzzle:EVT_1", "EVT_UNREGISTERED"
        };
        for (String forged : forgedKeys) {
          Packet reply =
              dispatchSingle(
                  database,
                  session,
                  P12EventSessionService.OP_EVENT_PUZZLE_ATTENDANCE,
                  RoleListBuilder.wstr(forged));
          Map<String, Object> decoded =
              P12BinaryWireCodec.decodeReply(
                  P12BinaryWireCodec.route(P12EventSessionService.OP_EVENT_PUZZLE_ATTENDANCE),
                  reply.body());
          check(asInt(decoded.get("Result")) == 1, "0xA5C7 rejects forged key " + forged);
        }
        check(
            itemCount(database, actorId, PUZZLE_ITEM_ID) == 0,
            "forged 0xA5C7 keys grant zero Event_Puzzle_Piece");
        try (Connection conn = database.open()) {
          check(
              !TradeModels.tableExists(conn, "p12_puzzle_attendance"),
              "forged 0xA5C7 keys do not create p12_puzzle_attendance");
        }
        verifyZeroBatchErrors(database);
      } finally {
        P12WaveRouter.shutdownBatchEngine(database);
      }
    } finally {
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(Path.of(dbPath + "-wal"));
      Files.deleteIfExists(Path.of(dbPath + "-shm"));
      Files.deleteIfExists(tempDir);
    }
  }

  private static void verifyAttendanceWindowExpiryAndClockRollback() throws Exception {
    Path tempDir = Files.createTempDirectory("jfzr-p12-puzzle-att-clk-");
    Path dbPath = tempDir.resolve("puzzle-att-clk.db");
    ZoneId shanghai = ZoneId.of("Asia/Shanghai");
    try (Database database = new Database(dbPath.toString())) {
      try {
        seedInventorySchema(database);
        int actorId = 9212;
        P12WaveStateDao dao = new P12WaveStateDao(database);
        long day1 = ZonedDateTime.of(2026, 7, 10, 10, 0, 0, 0, shanghai).toInstant().toEpochMilli();
        long day2 = ZonedDateTime.of(2026, 7, 11, 10, 0, 0, 0, shanghai).toInstant().toEpochMilli();
        long day3Expired =
            ZonedDateTime.of(2026, 7, 12, 10, 0, 0, 0, shanghai).toInstant().toEpochMilli();
        P12PuzzleEventService.configureEventWindow(
            dao, "EVT_ATTEND", true, day1 - 60_000L, day2 + 60_000L);
        byte[] body = RoleListBuilder.wstr("EVT_ATTEND");

        P12EventConfigStore.resetHighWaterForTesting();
        Map<String, Object> first = new LinkedHashMap<>();
        P12PuzzleEventService.handleActivePuzzleAttendance(
            dao, actorId, new Packet(P12EventSessionService.OP_EVENT_PUZZLE_ATTENDANCE, body),
            first, day1);
        check(asInt(first.get("Result")) == 0, "0xA5C7 day1 claim Result=0");
        check(totalAcquiredDelta(first) == 1, "0xA5C7 day1 sets STOCK_INVENTORY_SYNC_KEY delta=1");
        check(itemCount(database, actorId, PUZZLE_ITEM_ID) == 1, "0xA5C7 day1 granted 1 piece");

        Map<String, Object> dupSameDay = new LinkedHashMap<>();
        boolean dupRejected = false;
        try {
          P12PuzzleEventService.handleActivePuzzleAttendance(
              dao, actorId, new Packet(P12EventSessionService.OP_EVENT_PUZZLE_ATTENDANCE, body),
              dupSameDay, day1 + 5_000L);
        } catch (BusinessRejectionException expected) {
          dupRejected = true;
        }
        check(dupRejected, "0xA5C7 same-day duplicate rejected");
        check(
            !dupSameDay.containsKey(P12StockSaveBridge.STOCK_INVENTORY_SYNC_KEY),
            "0xA5C7 duplicate does not set STOCK_INVENTORY_SYNC_KEY");

        Map<String, Object> second = new LinkedHashMap<>();
        P12PuzzleEventService.handleActivePuzzleAttendance(
            dao, actorId, new Packet(P12EventSessionService.OP_EVENT_PUZZLE_ATTENDANCE, body),
            second, day2);
        check(asInt(second.get("Result")) == 0, "0xA5C7 day2 claim Result=0");
        check(totalAcquiredDelta(second) == 1, "0xA5C7 day2 sets STOCK_INVENTORY_SYNC_KEY delta=1");
        check(itemCount(database, actorId, PUZZLE_ITEM_ID) == 2, "0xA5C7 day2 granted 2nd piece");

        // Clock rollback to day1 (with high-water reset to simulate process restart) must be blocked
        // by MAX(business_day).
        P12EventConfigStore.resetHighWaterForTesting();
        Map<String, Object> rollbackDay = new LinkedHashMap<>();
        boolean rollbackDayRejected = false;
        try {
          P12PuzzleEventService.handleActivePuzzleAttendance(
              dao, actorId, new Packet(P12EventSessionService.OP_EVENT_PUZZLE_ATTENDANCE, body),
              rollbackDay, day1 - 30_000L);
        } catch (BusinessRejectionException expected) {
          rollbackDayRejected = true;
        }
        check(rollbackDayRejected, "0xA5C7 historical business_day rollback rejected by MAX(business_day)");
        check(itemCount(database, actorId, PUZZLE_ITEM_ID) == 2, "rollback grants no extra piece");

        // Advance monotonic high-water past window end, then attempt clock rollback into window.
        P12EventConfigStore.monotonicNowMillis(day3Expired);
        Map<String, Object> expiredRollback = new LinkedHashMap<>();
        boolean expiredRejected = false;
        try {
          P12PuzzleEventService.handleActivePuzzleAttendance(
              dao, actorId, new Packet(P12EventSessionService.OP_EVENT_PUZZLE_ATTENDANCE, body),
              expiredRollback, day2 + 10_000L);
        } catch (BusinessRejectionException expected) {
          expiredRejected = true;
        }
        check(
            expiredRejected,
            "0xA5C7 clock rollback into expired window rejected by monotonicNowMillis");
        check(
            !expiredRollback.containsKey(P12StockSaveBridge.STOCK_INVENTORY_SYNC_KEY),
            "0xA5C7 expired rejection sets no inventory sync");
        check(itemCount(database, actorId, PUZZLE_ITEM_ID) == 2, "expired rollback grants no piece");
      } finally {
        P12EventConfigStore.resetHighWaterForTesting();
        P12WaveRouter.shutdownBatchEngine(database);
      }
    } finally {
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(Path.of(dbPath + "-wal"));
      Files.deleteIfExists(Path.of(dbPath + "-shm"));
      Files.deleteIfExists(tempDir);
    }
  }

  private static void verifyAttendanceMissingInventoryFailClosed() throws Exception {
    Path tempDir = Files.createTempDirectory("jfzr-p12-puzzle-att-noinv-");
    Path dbPath = tempDir.resolve("puzzle-att-noinv.db");
    try (Database database = new Database(dbPath.toString())) {
      try {
        int actorId = 9213;
        P12WaveStateDao dao = new P12WaveStateDao(database);
        P12PuzzleEventService.configureEventWindow(dao, "EVT_NOINV", true, 0L, 0L);
        byte[] body = RoleListBuilder.wstr("EVT_NOINV");

        Map<String, Object> failedOverrides = new LinkedHashMap<>();
        boolean missingInvRejected = false;
        try {
          P12PuzzleEventService.handleActivePuzzleAttendance(
              dao,
              actorId,
              new Packet(P12EventSessionService.OP_EVENT_PUZZLE_ATTENDANCE, body),
              failedOverrides);
        } catch (BusinessRejectionException expected) {
          missingInvRejected = true;
        }
        check(missingInvRejected, "0xA5C7 fails closed when character_inventory table is missing");
        check(
            !failedOverrides.containsKey(P12StockSaveBridge.STOCK_INVENTORY_SYNC_KEY),
            "0xA5C7 missing inventory sets no sync marker");
        check(
            readAttendanceRowCount(database, actorId, "EVT_NOINV") == 0,
            "0xA5C7 missing inventory rolls back p12_puzzle_attendance row");

        // After inventory table becomes available, the same-day quota must still be claimable.
        seedInventorySchema(database);
        Map<String, Object> recoveredOverrides = new LinkedHashMap<>();
        P12PuzzleEventService.handleActivePuzzleAttendance(
            dao,
            actorId,
            new Packet(P12EventSessionService.OP_EVENT_PUZZLE_ATTENDANCE, body),
            recoveredOverrides);
        check(asInt(recoveredOverrides.get("Result")) == 0, "0xA5C7 succeeds after inventory restored");
        check(
            totalAcquiredDelta(recoveredOverrides) == 1,
            "0xA5C7 restored claim sets STOCK_INVENTORY_SYNC_KEY delta=1");
        check(
            readAttendanceRowCount(database, actorId, "EVT_NOINV") == 1,
            "0xA5C7 persisted 1 attendance row after recovery");
        check(itemCount(database, actorId, PUZZLE_ITEM_ID) == 1, "0xA5C7 granted 1 piece after recovery");
      } finally {
        P12WaveRouter.shutdownBatchEngine(database);
      }
    } finally {
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(Path.of(dbPath + "-wal"));
      Files.deleteIfExists(Path.of(dbPath + "-shm"));
      Files.deleteIfExists(tempDir);
    }
  }

  private static int readAttendanceRowCount(Database database, int characterId, String eventId)
      throws Exception {
    try (Connection conn = database.open()) {
      if (!TradeModels.tableExists(conn, "p12_puzzle_attendance")) {
        return 0;
      }
      String sql =
          "SELECT COUNT(*) FROM p12_puzzle_attendance WHERE character_id = ? AND event_id = ?";
      try (PreparedStatement stmt = conn.prepareStatement(sql)) {
        stmt.setInt(1, characterId);
        stmt.setString(2, eventId);
        try (ResultSet rows = stmt.executeQuery()) {
          return rows.next() ? rows.getInt(1) : 0;
        }
      }
    }
  }

  private static int totalAcquiredDelta(Map<String, Object> overrides) {
    if (!(overrides.get(P12StockSaveBridge.STOCK_INVENTORY_SYNC_KEY) instanceof List<?> slots)) {
      return 0;
    }
    int total = 0;
    for (Object entry : slots) {
      if (entry instanceof P12StockSaveBridge.InventorySlotSync sync) {
        total += sync.acquiredDelta();
      }
    }
    return total;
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
