/* 【模块职责】验证 0x5D04 迷你老虎机、0x9869 答题箱与 0x6DC1 答题的缺表 fail-closed、正向闭环、重登一致与异常回滚。
 * 【上游入口与下游输出】通过 P12WaveRouter 与 P12WaveHandlers 驱动 P12TownConvenienceService，交叉核验 SQLite 库存、会话表与 60812 同步。
 * 【线程模型与不变量】独占临时 SQLite 库与临时外部 XML 目录；每条异常路径均需完整回滚且共享 WAL 引擎 errors()==0。
 * 【安全修改指南（供人类与轻量 AI 阅读）】以 java -ea P12MinigameLoopRegression 运行全部 3 组专项回归用例。
 */

import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.jfzr.admin.SqliteWriteBatchEngine;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.P12InventoryTransformService;
import org.jfzr.feature.P12StockSaveBridge;
import org.jfzr.feature.P12TownConvenienceService;
import org.jfzr.feature.P12WaveHandlers;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.session.Session;

public final class P12MinigameLoopRegression {
  private static final int CHAR_ID = 9201;
  private static final String SLOT_TOKEN_ID = "Item_MiniSlot_Token_01";
  private static final String SLOT_REWARD_ID = "Item_MiniSlot_Prize_01";
  private static final String QUIZ_BOX_ID = "Item_Quiz_Box_01";
  private static final String QUIZ_REWARD_ID = "Item_Quiz_Prize_Jackpot";
  private static final String QUIZ_ID = "QUIZ_CN_0001";
  private static final String QUIZ_ANSWER = "2";
  private static final String QUIZ_TTL_PROP = "jfzr.quiz.sessionTtlMs";
  private static final long SLOT_REWARD_ROW_ID = 42001L;
  private static int assertions;

  private P12MinigameLoopRegression() {}

  public static void main(String[] args) throws Exception {
    String previousDir = System.getProperty(P12TownConvenienceService.RESOURCE_DIR_PROP);
    String previousTtl = System.getProperty(QUIZ_TTL_PROP);
    Path tempDir = Files.createTempDirectory("jfzr-minigame-loop-");
    Path resourceDir = tempDir.resolve("resources");
    Files.createDirectories(resourceDir.resolve("Common/Database"));
    try {
      verifyCase1MissingSdbFailClosed(tempDir.resolve("case1-missing.db"));
      writeTestExternalSdbXmls(resourceDir);
      System.setProperty(P12TownConvenienceService.RESOURCE_DIR_PROP, resourceDir.toString());
      verifyCase2PositiveLoopAndRelogin(tempDir.resolve("case2-positive.db"));
      verifyCase3InvalidAndRollback(tempDir.resolve("case3-rollback.db"));
      verifyCase4MalformedPackets(tempDir.resolve("case4-malformed.db"));
      verifyCase5MetadataStackMergeAndGold(tempDir.resolve("case5-meta-gold.db"), tempDir.resolve("resources-gold"));
      System.setProperty(P12TownConvenienceService.RESOURCE_DIR_PROP, resourceDir.toString());
      verifyCase6QuizTtlAndOnlineTownAliveGate(tempDir.resolve("case6-ttl-gate.db"));
      verifyCase7ExpiredItemRejection(tempDir.resolve("case7-expired.db"));
      System.out.println("{\"minigameLoopAssertions\":" + assertions + ",\"status\":\"PASS\"}");
    } finally {
      restoreProperty(P12TownConvenienceService.RESOURCE_DIR_PROP, previousDir);
      restoreProperty(QUIZ_TTL_PROP, previousTtl);
      deleteRecursively(tempDir);
    }
  }

  private static void verifyCase1MissingSdbFailClosed(Path dbPath) throws Exception {
    System.clearProperty(P12TownConvenienceService.RESOURCE_DIR_PROP);
    try (Database db = new Database(dbPath.toString());
        SqliteWriteBatchEngine engine = new SqliteWriteBatchEngine(db, 5, 2)) {
      try {
        seedStockDatabase(db);
        Session session = makeSession(CHAR_ID);

        Map<String, Object> slotReply =
            dispatchAndDecode(db, engine, session, P12InventoryTransformService.OP_PLAY_MINI_SLOT_GAME, encodeSlot(0, 0));
        check(intField(slotReply, "ValidateResult") != 0 && intField(slotReply, "Result") != 0,
            "Case1: 0xA108 must return non-zero ValidateResult and Result when SDB missing");
        check(!slotReply.containsKey("QuizId") && !slotReply.containsKey("IsJackpot"),
            "Case1: 0xA108 must only contain ValidateResult and Result");

        Map<String, Object> openReply =
            dispatchAndDecode(db, engine, session, P12InventoryTransformService.OP_OPEN_QUIZ_BOX, encodeSlot(0, 1));
        check(intField(openReply, "Result") != 0, "Case1: 0x71B9 must fail closed when SDB missing");
        check("".equals(openReply.get("QuizId")), "Case1: 0x71B9 QuizId must be empty string on failure");
        check(Boolean.FALSE.equals(openReply.get("IsJackpot")), "Case1: 0x71B9 IsJackpot must be false on failure");

        Map<String, Object> answerReply =
            dispatchAndDecode(db, engine, session, P12InventoryTransformService.OP_ANSWER_QUIZ, encodeAnswer(QUIZ_ID, QUIZ_ANSWER));
        check(intField(answerReply, "Result") != 0, "Case1: 0x1503 must fail closed when SDB missing");
        check("".equals(answerReply.get("QuizId")), "Case1: 0x1503 QuizId must be empty string on failure");
        check(Boolean.FALSE.equals(answerReply.get("IsJackpot")), "Case1: 0x1503 IsJackpot must be false on failure");

        check(countItem(db, CHAR_ID, SLOT_TOKEN_ID) == 3, "Case1: slot token count must remain 3");
        check(countItem(db, CHAR_ID, QUIZ_BOX_ID) == 2, "Case1: quiz box count must remain 2");
        check(countMiniGameFakeProgress(db) == 0, "Case1: no inventory_minigames progression rows written");
        check(engine.errors() == 0L, "Case1: shared WAL engine errors must be 0");
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
      }
    }
  }

  private static void verifyCase2PositiveLoopAndRelogin(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString());
        SqliteWriteBatchEngine engine = new SqliteWriteBatchEngine(db, 5, 2)) {
      try {
        seedStockDatabase(db);
        Session session = makeSession(CHAR_ID);

        // 1) PlayMiniSlotGame (0x5D04): verify token deduction, reward grant, and 60812 sync list.
        P12WaveStateDao dao = new P12WaveStateDao(db, engine);
        P12BinaryWireCodec.RouteSchema slotSchema =
            P12BinaryWireCodec.route(P12InventoryTransformService.OP_PLAY_MINI_SLOT_GAME);
        Map<String, Object> slotOverrides =
            P12WaveHandlers.applyBusinessLogic(
                dao, session, slotSchema, new Packet(slotSchema.c2sOpcode(), encodeSlot(0, 0)));
        check(intField(slotOverrides, "ValidateResult") == 0 && intField(slotOverrides, "Result") == 0,
            "Case2: 0x5D04 must succeed with ValidateResult=0, Result=0");
        Object syncObj = slotOverrides.get(P12StockSaveBridge.STOCK_INVENTORY_SYNC_KEY);
        check(syncObj instanceof List<?> list && list.size() == 2,
            "Case2: 0x5D04 must produce non-empty 60812 slot sync list for token + reward");
        Packet encodedSlot = P12BinaryWireCodec.encodeReply(slotSchema, slotOverrides);
        Map<String, Object> decodedSlot = P12BinaryWireCodec.decodeReply(slotSchema, encodedSlot.body());
        check(intField(decodedSlot, "ValidateResult") == 0 && intField(decodedSlot, "Result") == 0,
            "Case2: 0xA108 wire round-trip decode succeeds");
        check(countItem(db, CHAR_ID, SLOT_TOKEN_ID) == 2, "Case2: slot token deducted 3 -> 2");
        check(countItem(db, CHAR_ID, SLOT_REWARD_ID) == 2, "Case2: slot reward granted (count=2)");

        // 2) OpenQuizBox (0x9869): verify box deducted by 1 and QuizId decodes as exact non-empty String.
        Map<String, Object> openReply =
            dispatchAndDecode(db, engine, session, P12InventoryTransformService.OP_OPEN_QUIZ_BOX, encodeSlot(0, 1));
        check(intField(openReply, "Result") == 0, "Case2: 0x9869 must succeed with Result=0");
        check(QUIZ_ID.equals(openReply.get("QuizId")),
            "Case2: 0x71B9 decoded QuizId must equal exact String " + QUIZ_ID + ", got=" + openReply.get("QuizId"));
        check(Boolean.FALSE.equals(openReply.get("IsJackpot")), "Case2: 0x71B9 IsJackpot must be false");
        check(countItem(db, CHAR_ID, QUIZ_BOX_ID) == 1, "Case2: quiz box deducted 2 -> 1");

        // Re-opening while session is OPEN returns existing QuizId without deducting another box.
        Map<String, Object> reopenReply =
            dispatchAndDecode(db, engine, session, P12InventoryTransformService.OP_OPEN_QUIZ_BOX, encodeSlot(0, 1));
        check(intField(reopenReply, "Result") == 0 && QUIZ_ID.equals(reopenReply.get("QuizId")),
            "Case2: repeat 0x9869 returns existing open QuizId");
        check(countItem(db, CHAR_ID, QUIZ_BOX_ID) == 1, "Case2: repeat 0x9869 must not deduct another box");
        check(engine.errors() == 0L, "Case2 phase A: WAL errors must be 0");
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
      }
    }

    // 3) Close & reopen Database + new Session to simulate relogin, then AnswerQuiz (0x6DC1).
    try (Database reopened = new Database(dbPath.toString());
        SqliteWriteBatchEngine engine = new SqliteWriteBatchEngine(reopened, 5, 2)) {
      try {
        Session reloginSession = makeSession(CHAR_ID);
        Map<String, Object> answerReply =
            dispatchAndDecode(
                reopened, engine, reloginSession, P12InventoryTransformService.OP_ANSWER_QUIZ, encodeAnswer(QUIZ_ID, QUIZ_ANSWER));
        check(intField(answerReply, "Result") == 0, "Case2: 0x6DC1 must succeed after relogin");
        check(QUIZ_ID.equals(answerReply.get("QuizId")),
            "Case2: 0x1503 decoded QuizId must equal exact String " + QUIZ_ID);
        check(Boolean.TRUE.equals(answerReply.get("IsJackpot")),
            "Case2: 0x1503 IsJackpot must reflect real XML jackpot=true");
        check(countItem(reopened, CHAR_ID, QUIZ_REWARD_ID) == 1, "Case2: quiz reward granted into inventory");
        check("COMPLETED".equals(queryQuizStatus(reopened, CHAR_ID)), "Case2: quiz session marked COMPLETED");

        // Duplicate submit must be rejected and grant no extra reward.
        Map<String, Object> replayReply =
            dispatchAndDecode(
                reopened, engine, reloginSession, P12InventoryTransformService.OP_ANSWER_QUIZ, encodeAnswer(QUIZ_ID, QUIZ_ANSWER));
        check(intField(replayReply, "Result") != 0 && "".equals(replayReply.get("QuizId")),
            "Case2: duplicate 0x6DC1 must be rejected");
        check(countItem(reopened, CHAR_ID, QUIZ_REWARD_ID) == 1, "Case2: duplicate 0x6DC1 grants no extra reward");
        check(engine.errors() == 0L, "Case2 phase B: WAL errors must be 0");
      } finally {
        P12WaveRouter.shutdownBatchEngine(reopened);
      }
    }

    // 4) Reopen once more to confirm persisted inventory & COMPLETED status survive restart.
    try (Database verifyDb = new Database(dbPath.toString())) {
      check(countItem(verifyDb, CHAR_ID, SLOT_TOKEN_ID) == 2, "Case2 restart: slot token persists as 2");
      check(countItem(verifyDb, CHAR_ID, SLOT_REWARD_ID) == 2, "Case2 restart: slot reward persists as 2");
      check(countItem(verifyDb, CHAR_ID, QUIZ_BOX_ID) == 1, "Case2 restart: quiz box persists as 1");
      check(countItem(verifyDb, CHAR_ID, QUIZ_REWARD_ID) == 1, "Case2 restart: quiz reward persists as 1");
      check("COMPLETED".equals(queryQuizStatus(verifyDb, CHAR_ID)), "Case2 restart: COMPLETED status persists");
    }
  }

  private static void verifyCase3InvalidAndRollback(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString());
        SqliteWriteBatchEngine engine = new SqliteWriteBatchEngine(db, 5, 2)) {
      try {
        seedStockDatabase(db);
        Session session = makeSession(CHAR_ID);

        // 3a) AnswerQuiz without opening any box -> rejected, no reward.
        Map<String, Object> noSession =
            dispatchAndDecode(db, engine, session, P12InventoryTransformService.OP_ANSWER_QUIZ, encodeAnswer(QUIZ_ID, QUIZ_ANSWER));
        check(intField(noSession, "Result") != 0 && "".equals(noSession.get("QuizId")),
            "Case3a: 0x6DC1 without open session must be rejected");
        check(countItem(db, CHAR_ID, QUIZ_REWARD_ID) == 0, "Case3a: no reward granted without session");

        // 3b) Zero-count item / empty slot -> rejected, no state mutated.
        execSql(db, "UPDATE character_inventory SET stack_count = 0 WHERE character_id = " + CHAR_ID + " AND slot_index = 0");
        Map<String, Object> zeroToken =
            dispatchAndDecode(db, engine, session, P12InventoryTransformService.OP_PLAY_MINI_SLOT_GAME, encodeSlot(0, 0));
        check(intField(zeroToken, "ValidateResult") != 0 && intField(zeroToken, "Result") != 0,
            "Case3b: 0-count slot token must be rejected");
        check(countItem(db, CHAR_ID, SLOT_REWARD_ID) == 0, "Case3b: no reward granted on 0-count token");

        // 3c) Full inventory rollback: restore token stack=3 at slot 0, fill remaining 79 slots (0..79).
        execSql(db, "UPDATE character_inventory SET stack_count = 3 WHERE character_id = " + CHAR_ID + " AND slot_index = 0");
        fillRemainingSlots(db, CHAR_ID, 2, 80);
        Map<String, Object> fullBag =
            dispatchAndDecode(db, engine, session, P12InventoryTransformService.OP_PLAY_MINI_SLOT_GAME, encodeSlot(0, 0));
        check(intField(fullBag, "ValidateResult") != 0 && intField(fullBag, "Result") != 0,
            "Case3c: full inventory must reject 0x5D04");
        check(countItem(db, CHAR_ID, SLOT_TOKEN_ID) == 3,
            "Case3c: token deduction must roll back atomically when reward grant fails on full bag");
        check(countItem(db, CHAR_ID, SLOT_REWARD_ID) == 0, "Case3c: no reward inserted when bag full");

        // 3d) Wrong answer: free a slot, open quiz box, submit wrong answer -> rejected, session stays OPEN, no reward.
        execSql(db, "DELETE FROM character_inventory WHERE character_id = " + CHAR_ID + " AND slot_index >= 2");
        Map<String, Object> opened =
            dispatchAndDecode(db, engine, session, P12InventoryTransformService.OP_OPEN_QUIZ_BOX, encodeSlot(0, 1));
        check(intField(opened, "Result") == 0 && QUIZ_ID.equals(opened.get("QuizId")),
            "Case3d: open quiz box succeeds before wrong answer test");
        Map<String, Object> wrongAns =
            dispatchAndDecode(db, engine, session, P12InventoryTransformService.OP_ANSWER_QUIZ, encodeAnswer(QUIZ_ID, "999"));
        check(intField(wrongAns, "Result") != 0 && "".equals(wrongAns.get("QuizId")) && Boolean.FALSE.equals(wrongAns.get("IsJackpot")),
            "Case3d: wrong quiz answer must be rejected");
        check(countItem(db, CHAR_ID, QUIZ_REWARD_ID) == 0, "Case3d: wrong answer grants no reward");
        check("OPEN".equals(queryQuizStatus(db, CHAR_ID)), "Case3d: session remains OPEN after wrong answer");
        check(engine.errors() == 0L, "Case3: shared WAL engine errors must be 0");
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
      }
    }
  }

  private static void verifyCase4MalformedPackets(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString());
        SqliteWriteBatchEngine engine = new SqliteWriteBatchEngine(db, 5, 2)) {
      try {
        seedStockDatabase(db);
        Session session = makeSession(CHAR_ID);
        int[] badLengths = {5, 7, 9};
        for (int len : badLengths) {
          byte[] payload = new byte[len];
          Map<String, Object> slotReply =
              dispatchAndDecode(db, engine, session, P12InventoryTransformService.OP_PLAY_MINI_SLOT_GAME, payload);
          check(intField(slotReply, "ValidateResult") != 0 && intField(slotReply, "Result") != 0,
              "Case4: 0x5D04 must safely reject malformed payload length=" + len);

          Map<String, Object> openReply =
              dispatchAndDecode(db, engine, session, P12InventoryTransformService.OP_OPEN_QUIZ_BOX, payload);
          check(intField(openReply, "Result") != 0
                  && "".equals(openReply.get("QuizId"))
                  && Boolean.FALSE.equals(openReply.get("IsJackpot")),
              "Case4: 0x9869 must safely reject malformed payload length=" + len);
        }
        check(countItem(db, CHAR_ID, SLOT_TOKEN_ID) == 3, "Case4: malformed packets must not deduct slot tokens");
        check(countItem(db, CHAR_ID, QUIZ_BOX_ID) == 2, "Case4: malformed packets must not deduct quiz boxes");
        check(engine.errors() == 0L, "Case4: shared WAL engine errors must be 0");
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
      }
    }
  }

  private static void verifyCase5MetadataStackMergeAndGold(Path dbPath, Path goldResourceDir) throws Exception {
    Files.createDirectories(goldResourceDir.resolve("Common/Database"));
    writeGoldAndMergeSdbXmls(goldResourceDir);
    System.setProperty(P12TownConvenienceService.RESOURCE_DIR_PROP, goldResourceDir.toString());
    try (Database db = new Database(dbPath.toString());
        SqliteWriteBatchEngine engine = new SqliteWriteBatchEngine(db, 5, 2)) {
      try {
        seedFullMetadataStockDatabase(db);
        Session session = makeSession(CHAR_ID);
        P12WaveStateDao dao = new P12WaveStateDao(db, engine);
        P12BinaryWireCodec.RouteSchema slotSchema =
            P12BinaryWireCodec.route(P12InventoryTransformService.OP_PLAY_MINI_SLOT_GAME);

        // 5a) First slot play: real ItemInfo.row_id + Gold sync key + wallet update.
        Map<String, Object> firstPlay =
            P12WaveHandlers.applyBusinessLogic(
                dao, session, slotSchema, new Packet(slotSchema.c2sOpcode(), encodeSlot(0, 0)));
        check(intField(firstPlay, "ValidateResult") == 0 && intField(firstPlay, "Result") == 0,
            "Case5a: 0x5D04 with ItemInfo + Gold must succeed");
        check(Boolean.TRUE.equals(firstPlay.get(P12StockSaveBridge.STOCK_GOLD_SYNC_KEY)),
            "Case5a: 0x5D04 with Gold reward must set STOCK_GOLD_SYNC_KEY");
        check(queryItemRowId(db, CHAR_ID, SLOT_REWARD_ID) == SLOT_REWARD_ROW_ID,
            "Case5a: granted reward must persist real ItemInfo.row_id");
        check(countItem(db, CHAR_ID, SLOT_REWARD_ID) == 2, "Case5a: reward count must be 2");
        check(countItemRows(db, CHAR_ID, SLOT_REWARD_ID) == 1, "Case5a: single reward stack row created");
        check(queryGold(db, CHAR_ID) == 51500L, "Case5a: wallet gold must increase 50000 -> 51500");

        // 5b) Fill all remaining slots in tab 0 (0..79 full), then play again -> stack merge must succeed!
        fillRemainingSlots(db, CHAR_ID, 3, 80);
        Map<String, Object> mergedPlay =
            P12WaveHandlers.applyBusinessLogic(
                dao, session, slotSchema, new Packet(slotSchema.c2sOpcode(), encodeSlot(0, 0)));
        check(intField(mergedPlay, "ValidateResult") == 0 && intField(mergedPlay, "Result") == 0,
            "Case5b: full bag must still succeed when merging into existing stack with spare room");
        check(countItem(db, CHAR_ID, SLOT_REWARD_ID) == 4, "Case5b: merged reward stack count must be 4");
        check(countItemRows(db, CHAR_ID, SLOT_REWARD_ID) == 1, "Case5b: merged reward must stay in 1 slot");
        check(queryGold(db, CHAR_ID) == 53000L, "Case5b: wallet gold must increase 51500 -> 53000");

        // 5c) Reach MaxPossessionLimit (6), then exceed (6 + 2 > 6) -> reject & rollback token + gold.
        Map<String, Object> limitPlay =
            P12WaveHandlers.applyBusinessLogic(
                dao, session, slotSchema, new Packet(slotSchema.c2sOpcode(), encodeSlot(0, 0)));
        check(intField(limitPlay, "Result") == 0 && countItem(db, CHAR_ID, SLOT_REWARD_ID) == 6,
            "Case5c: play reaching exact MaxPossessionLimit=6 must succeed");
        int tokensBeforeOverflow = countItem(db, CHAR_ID, SLOT_TOKEN_ID);
        long goldBeforeOverflow = queryGold(db, CHAR_ID);
        Map<String, Object> overflowPlay =
            P12WaveHandlers.applyBusinessLogic(
                dao, session, slotSchema, new Packet(slotSchema.c2sOpcode(), encodeSlot(0, 0)));
        check(intField(overflowPlay, "ValidateResult") != 0 && intField(overflowPlay, "Result") != 0,
            "Case5c: exceeding MaxPossessionLimit must reject 0x5D04");
        check(countItem(db, CHAR_ID, SLOT_TOKEN_ID) == tokensBeforeOverflow,
            "Case5c: token deduction must roll back on MaxPossessionLimit rejection");
        check(queryGold(db, CHAR_ID) == goldBeforeOverflow,
            "Case5c: gold reward must not be applied on MaxPossessionLimit rejection");

        // 5d) Pure-gold quiz reward (no RewardItemId): succeeds even with full bag, sets STOCK_GOLD_SYNC_KEY.
        Map<String, Object> openReply =
            dispatchAndDecode(db, engine, session, P12InventoryTransformService.OP_OPEN_QUIZ_BOX, encodeSlot(0, 1));
        check(intField(openReply, "Result") == 0 && QUIZ_ID.equals(openReply.get("QuizId")),
            "Case5d: open quiz box for pure-gold reward succeeds");
        P12BinaryWireCodec.RouteSchema answerSchema =
            P12BinaryWireCodec.route(P12InventoryTransformService.OP_ANSWER_QUIZ);
        Map<String, Object> answerOverrides =
            P12WaveHandlers.applyBusinessLogic(
                dao, session, answerSchema, new Packet(answerSchema.c2sOpcode(), encodeAnswer(QUIZ_ID, QUIZ_ANSWER)));
        check(intField(answerOverrides, "Result") == 0 && Boolean.TRUE.equals(answerOverrides.get("IsJackpot")),
            "Case5d: pure-gold quiz answer succeeds");
        check(Boolean.TRUE.equals(answerOverrides.get(P12StockSaveBridge.STOCK_GOLD_SYNC_KEY)),
            "Case5d: pure-gold quiz reward must set STOCK_GOLD_SYNC_KEY");
        check(!answerOverrides.containsKey(P12StockSaveBridge.STOCK_INVENTORY_SYNC_KEY),
            "Case5d: pure-gold quiz reward must not emit inventory slot sync");
        check(queryGold(db, CHAR_ID) == goldBeforeOverflow + 2500L,
            "Case5d: wallet gold must increase by 2500 on pure-gold quiz reward");
        check(engine.errors() == 0L, "Case5: shared WAL engine errors must be 0");
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
      }
    }
  }

  private static void verifyCase6QuizTtlAndOnlineTownAliveGate(Path dbPath) throws Exception {
    System.setProperty(QUIZ_TTL_PROP, "5000");
    EmbeddedChannel channel = new EmbeddedChannel();
    try (Database db = new Database(dbPath.toString());
        SqliteWriteBatchEngine engine = new SqliteWriteBatchEngine(db, 5, 2)) {
      try {
        seedStockDatabase(db);
        execSql(db, "UPDATE character_inventory SET stack_count = 4 WHERE character_id = " + CHAR_ID + " AND slot_index = 1");
        Session offlineSession = makeSession(CHAR_ID);

        // 6a) Expired OPEN session: answerQuiz rejects and marks EXPIRED; openQuizBox allows new box.
        Map<String, Object> open1 =
            dispatchAndDecode(db, engine, offlineSession, P12InventoryTransformService.OP_OPEN_QUIZ_BOX, encodeSlot(0, 1));
        check(intField(open1, "Result") == 0 && QUIZ_ID.equals(open1.get("QuizId")), "Case6a: first open succeeds");
        execSql(db, "UPDATE p12_quiz_session SET updated_at = updated_at - 10000 WHERE character_id = " + CHAR_ID);
        Map<String, Object> expiredAnswer =
            dispatchAndDecode(db, engine, offlineSession, P12InventoryTransformService.OP_ANSWER_QUIZ, encodeAnswer(QUIZ_ID, QUIZ_ANSWER));
        check(intField(expiredAnswer, "Result") != 0 && "".equals(expiredAnswer.get("QuizId")),
            "Case6a: answering expired OPEN session must be rejected");
        check("EXPIRED".equals(queryQuizStatus(db, CHAR_ID)),
            "Case6a: answering expired OPEN session must mark status=EXPIRED");
        check(countItem(db, CHAR_ID, QUIZ_REWARD_ID) == 0, "Case6a: expired session grants no reward");

        // Open new box after EXPIRED -> succeeds, then backdate while OPEN and verify 0x9869 overwrites it.
        Map<String, Object> open2 =
            dispatchAndDecode(db, engine, offlineSession, P12InventoryTransformService.OP_OPEN_QUIZ_BOX, encodeSlot(0, 1));
        check(intField(open2, "Result") == 0 && countItem(db, CHAR_ID, QUIZ_BOX_ID) == 2,
            "Case6a: opening new box after EXPIRED succeeds (4->3->2)");
        execSql(db, "UPDATE p12_quiz_session SET updated_at = updated_at - 10000 WHERE character_id = " + CHAR_ID);
        Map<String, Object> open3 =
            dispatchAndDecode(db, engine, offlineSession, P12InventoryTransformService.OP_OPEN_QUIZ_BOX, encodeSlot(0, 1));
        check(intField(open3, "Result") == 0 && countItem(db, CHAR_ID, QUIZ_BOX_ID) == 1,
            "Case6a: expired OPEN session allows overwriting with new box (2->1)");
        // Unexpired wrong answer still keeps session OPEN.
        Map<String, Object> wrongFresh =
            dispatchAndDecode(db, engine, offlineSession, P12InventoryTransformService.OP_ANSWER_QUIZ, encodeAnswer(QUIZ_ID, "999"));
        check(intField(wrongFresh, "Result") != 0 && "OPEN".equals(queryQuizStatus(db, CHAR_ID)),
            "Case6a: unexpired wrong answer still keeps session OPEN");

        // 6b) Online town-alive gate: reject when not in town or dead, allow when alive in town.
        Session onlineSession = makeOnlineSession(CHAR_ID, channel, false, 500.0);
        assertOnlineGateRejected(db, engine, onlineSession, "not-in-town");

        onlineSession.villageEntry(true);
        onlineSession.combatPlayerHp(0.0);
        assertOnlineGateRejected(db, engine, onlineSession, "dead");

        onlineSession.combatPlayerHp(500.0);
        Map<String, Object> aliveSlot =
            dispatchAndDecode(db, engine, onlineSession, P12InventoryTransformService.OP_PLAY_MINI_SLOT_GAME, encodeSlot(0, 0));
        check(intField(aliveSlot, "ValidateResult") == 0 && intField(aliveSlot, "Result") == 0,
            "Case6b: alive online town session must pass 0x5D04 gate");
        check(engine.errors() == 0L, "Case6: shared WAL engine errors must be 0");
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
      }
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void assertOnlineGateRejected(
      Database db, SqliteWriteBatchEngine engine, Session session, String label) throws Exception {
    int tokensBefore = countItem(db, CHAR_ID, SLOT_TOKEN_ID);
    int boxesBefore = countItem(db, CHAR_ID, QUIZ_BOX_ID);
    Map<String, Object> slotReply =
        dispatchAndDecode(db, engine, session, P12InventoryTransformService.OP_PLAY_MINI_SLOT_GAME, encodeSlot(0, 0));
    check(intField(slotReply, "ValidateResult") == 1 && intField(slotReply, "Result") == 1,
        "Case6b(" + label + "): 0x5D04 must reject with ValidateResult=1, Result=1");
    Map<String, Object> openReply =
        dispatchAndDecode(db, engine, session, P12InventoryTransformService.OP_OPEN_QUIZ_BOX, encodeSlot(0, 1));
    check(intField(openReply, "Result") == 1
            && "".equals(openReply.get("QuizId"))
            && Boolean.FALSE.equals(openReply.get("IsJackpot")),
        "Case6b(" + label + "): 0x9869 must reject with Result=1, QuizId='', IsJackpot=false");
    Map<String, Object> ansReply =
        dispatchAndDecode(db, engine, session, P12InventoryTransformService.OP_ANSWER_QUIZ, encodeAnswer(QUIZ_ID, QUIZ_ANSWER));
    check(intField(ansReply, "Result") == 1
            && "".equals(ansReply.get("QuizId"))
            && Boolean.FALSE.equals(ansReply.get("IsJackpot")),
        "Case6b(" + label + "): 0x6DC1 must reject with Result=1, QuizId='', IsJackpot=false");
    check(countItem(db, CHAR_ID, SLOT_TOKEN_ID) == tokensBefore && countItem(db, CHAR_ID, QUIZ_BOX_ID) == boxesBefore,
        "Case6b(" + label + "): gated requests must not mutate inventory");
  }

  private static void verifyCase7ExpiredItemRejection(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString());
        SqliteWriteBatchEngine engine = new SqliteWriteBatchEngine(db, 5, 2)) {
      try {
        seedExpireTimeStockDatabase(db);
        Session session = makeSession(CHAR_ID);

        // 7a) Expired slot token (slot 0) and malformed expire_time token (slot 2) must be rejected.
        Map<String, Object> expiredSlot =
            dispatchAndDecode(db, engine, session, P12InventoryTransformService.OP_PLAY_MINI_SLOT_GAME, encodeSlot(0, 0));
        check(intField(expiredSlot, "ValidateResult") != 0 && intField(expiredSlot, "Result") != 0,
            "Case7a: expired slot token must be rejected by 0x5D04");
        check(countSlotStack(db, CHAR_ID, 0) == 3, "Case7a: expired slot token stack must remain 3");

        Map<String, Object> malformedSlot =
            dispatchAndDecode(db, engine, session, P12InventoryTransformService.OP_PLAY_MINI_SLOT_GAME, encodeSlot(0, 2));
        check(intField(malformedSlot, "ValidateResult") != 0 && intField(malformedSlot, "Result") != 0,
            "Case7a: malformed expire_time slot token must fail closed on 0x5D04");
        check(countSlotStack(db, CHAR_ID, 2) == 2, "Case7a: malformed expire_time token stack must remain 2");
        check(countItem(db, CHAR_ID, SLOT_REWARD_ID) == 0 && queryGold(db, CHAR_ID) == 50000L,
            "Case7a: rejected expired/malformed tokens must grant no reward or gold");

        // 7b) Expired quiz box (slot 1) must be rejected with no session created and no deduction.
        Map<String, Object> expiredBox =
            dispatchAndDecode(db, engine, session, P12InventoryTransformService.OP_OPEN_QUIZ_BOX, encodeSlot(0, 1));
        check(intField(expiredBox, "Result") != 0
                && "".equals(expiredBox.get("QuizId"))
                && Boolean.FALSE.equals(expiredBox.get("IsJackpot")),
            "Case7b: expired quiz box must be rejected by 0x9869");
        check(countSlotStack(db, CHAR_ID, 1) == 2, "Case7b: expired quiz box stack must remain 2");
        check(queryQuizStatus(db, CHAR_ID) == null, "Case7b: expired quiz box must not create p12_quiz_session");
        check(countItem(db, CHAR_ID, QUIZ_REWARD_ID) == 0 && queryGold(db, CHAR_ID) == 50000L,
            "Case7b: expired quiz box must grant no reward or gold");

        // 7c) Unexpired (slot 3), empty-string (slot 5), and NULL (slot 6) tokens must still succeed.
        assertValidSlotPlay(db, engine, session, 3, 2, 2, "future expire_time");
        assertValidSlotPlay(db, engine, session, 5, 1, 4, "empty expire_time");
        assertValidSlotPlay(db, engine, session, 6, 1, 6, "null expire_time");

        // 7d) Unexpired quiz box (slot 4) must still open normally.
        Map<String, Object> validBox =
            dispatchAndDecode(db, engine, session, P12InventoryTransformService.OP_OPEN_QUIZ_BOX, encodeSlot(0, 4));
        check(intField(validBox, "Result") == 0 && QUIZ_ID.equals(validBox.get("QuizId")),
            "Case7d: unexpired quiz box must succeed on 0x9869");
        check(countSlotStack(db, CHAR_ID, 4) == 1, "Case7d: unexpired quiz box stack deducted 2 -> 1");
        check("OPEN".equals(queryQuizStatus(db, CHAR_ID)), "Case7d: unexpired quiz box creates OPEN session");
        check(engine.errors() == 0L, "Case7: shared WAL engine errors must be 0");
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
      }
    }
  }

  private static void assertValidSlotPlay(
      Database db,
      SqliteWriteBatchEngine engine,
      Session session,
      int slotIndex,
      int expectedRemaining,
      int expectedRewardTotal,
      String label)
      throws Exception {
    Map<String, Object> reply =
        dispatchAndDecode(db, engine, session, P12InventoryTransformService.OP_PLAY_MINI_SLOT_GAME, encodeSlot(0, slotIndex));
    check(intField(reply, "ValidateResult") == 0 && intField(reply, "Result") == 0,
        "Case7c(" + label + "): valid slot token must succeed on 0x5D04");
    check(countSlotStack(db, CHAR_ID, slotIndex) == expectedRemaining,
        "Case7c(" + label + "): token stack must deduct to " + expectedRemaining);
    check(countItem(db, CHAR_ID, SLOT_REWARD_ID) == expectedRewardTotal,
        "Case7c(" + label + "): reward total must reach " + expectedRewardTotal);
  }

  private static void writeTestExternalSdbXmls(Path resourceDir) throws Exception {
    Path dbDir = resourceDir.resolve("Common/Database");
    Files.writeString(
        dbDir.resolve("MiniSlotGameInfo.xml"),
        "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
            + "<allm version=\"(0,0)\">\n"
            + "  <MiniSlotGameInfo>\n"
            + "    <ItemId value=\"" + SLOT_TOKEN_ID + "\"/>\n"
            + "    <ConsumeCount value=\"1\"/>\n"
            + "    <Rewards>\n"
            + "      <Reward RewardItemId=\"" + SLOT_REWARD_ID + "\" Count=\"2\" Weight=\"100\" Grade=\"RARE\" Tab=\"0\"/>\n"
            + "    </Rewards>\n"
            + "  </MiniSlotGameInfo>\n"
            + "</allm>\n",
        StandardCharsets.UTF_8);
    Files.writeString(
        dbDir.resolve("QuizTableInfo.xml"),
        "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
            + "<allm version=\"(0,0)\">\n"
            + "  <QuizTableInfo>\n"
            + "    <BoxItemId value=\"" + QUIZ_BOX_ID + "\"/>\n"
            + "    <TableId value=\"QUIZ_TABLE_01\"/>\n"
            + "    <RewardTableId value=\"QUIZ_REWARD_01\"/>\n"
            + "    <LevelTableId value=\"QUIZ_LEVEL_01\"/>\n"
            + "    <QuizList><QuizId value=\"" + QUIZ_ID + "\"/></QuizList>\n"
            + "  </QuizTableInfo>\n"
            + "</allm>\n",
        StandardCharsets.UTF_8);
    Files.writeString(
        dbDir.resolve("QuizInfo_CN.xml"),
        "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
            + "<allm version=\"(0,0)\">\n"
            + "  <QuizInfo>\n"
            + "    <QuizId value=\"" + QUIZ_ID + "\"/>\n"
            + "    <Answer value=\"" + QUIZ_ANSWER + "\"/>\n"
            + "  </QuizInfo>\n"
            + "</allm>\n",
        StandardCharsets.UTF_8);
    Files.writeString(
        dbDir.resolve("QuizBoxRewardInfo.xml"),
        "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
            + "<allm version=\"(0,0)\">\n"
            + "  <QuizBoxRewardInfo>\n"
            + "    <RewardId value=\"QUIZ_REWARD_01\"/>\n"
            + "    <RewardItemId value=\"" + QUIZ_REWARD_ID + "\"/>\n"
            + "    <Count value=\"1\"/>\n"
            + "    <Grade value=\"LEGEND\"/>\n"
            + "    <Tab value=\"0\"/>\n"
            + "    <IsJackpot value=\"true\"/>\n"
            + "  </QuizBoxRewardInfo>\n"
            + "</allm>\n",
        StandardCharsets.UTF_8);
    Files.writeString(
        dbDir.resolve("QuizTableLevelInfo.xml"),
        "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
            + "<allm version=\"(0,0)\">\n"
            + "  <QuizTableLevelInfo>\n"
            + "    <LevelTableId value=\"QUIZ_LEVEL_01\"/>\n"
            + "    <MinLevel value=\"1\"/>\n"
            + "    <MaxLevel value=\"99\"/>\n"
            + "  </QuizTableLevelInfo>\n"
            + "</allm>\n",
        StandardCharsets.UTF_8);
  }

  private static void writeGoldAndMergeSdbXmls(Path resourceDir) throws Exception {
    writeTestExternalSdbXmls(resourceDir);
    Path dbDir = resourceDir.resolve("Common/Database");
    Files.writeString(
        dbDir.resolve("MiniSlotGameInfo.xml"),
        "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
            + "<allm version=\"(0,0)\">\n"
            + "  <MiniSlotGameInfo>\n"
            + "    <ItemId value=\"" + SLOT_TOKEN_ID + "\"/>\n"
            + "    <ConsumeCount value=\"1\"/>\n"
            + "    <Rewards>\n"
            + "      <Reward RewardItemId=\"" + SLOT_REWARD_ID + "\" Count=\"2\" Weight=\"100\" Grade=\"RARE\" Tab=\"0\" Gold=\"1500\"/>\n"
            + "    </Rewards>\n"
            + "  </MiniSlotGameInfo>\n"
            + "</allm>\n",
        StandardCharsets.UTF_8);
    Files.writeString(
        dbDir.resolve("QuizBoxRewardInfo.xml"),
        "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
            + "<allm version=\"(0,0)\">\n"
            + "  <QuizBoxRewardInfo>\n"
            + "    <RewardId value=\"QUIZ_REWARD_01\"/>\n"
            + "    <Gold value=\"2500\"/>\n"
            + "    <IsJackpot value=\"true\"/>\n"
            + "  </QuizBoxRewardInfo>\n"
            + "</allm>\n",
        StandardCharsets.UTF_8);
  }

  private static void seedFullMetadataStockDatabase(Database db) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE IF NOT EXISTS game_character ("
              + "id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL DEFAULT 1, name TEXT NOT NULL DEFAULT 'Hero', "
              + "level INTEGER NOT NULL DEFAULT 60, gold INTEGER NOT NULL DEFAULT 10000, dia INTEGER NOT NULL DEFAULT 0, "
              + "updated_at TEXT)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_inventory ("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, "
              + "slot_key INTEGER NOT NULL DEFAULT 0, slot_index INTEGER NOT NULL, "
              + "item_serial INTEGER NOT NULL DEFAULT 0, item_serial_hi INTEGER NOT NULL DEFAULT 0, "
              + "item_id TEXT NOT NULL, item_row_id INTEGER NOT NULL DEFAULT 0, "
              + "grade TEXT NOT NULL DEFAULT 'COMMON', durability REAL NOT NULL DEFAULT 100.0, "
              + "stack_count INTEGER NOT NULL DEFAULT 1, equipped INTEGER NOT NULL DEFAULT 0, "
              + "tab INTEGER NOT NULL DEFAULT 0, option_choice TEXT)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS ItemInfo ("
              + "row_id INTEGER PRIMARY KEY, Id TEXT NOT NULL, InventoryTab TEXT NOT NULL, "
              + "MaxStackCount INTEGER NOT NULL, MaxPossessionLimit INTEGER NOT NULL, "
              + "Grade TEXT NOT NULL, EquipInfo_MaxDurability REAL NOT NULL)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS inventory_tab_map ("
              + "code TEXT PRIMARY KEY, tab_value INTEGER NOT NULL, scope TEXT NOT NULL)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_inventory_expansion ("
              + "character_id INTEGER PRIMARY KEY, paid_expand_level INTEGER NOT NULL DEFAULT 0)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS InventoryExtendLevelInfo ("
              + "src_file TEXT NOT NULL, ExpandLevel INTEGER NOT NULL, "
              + "SlotSize INTEGER NOT NULL, CashInventoryNumber INTEGER NOT NULL)");
      st.execute("INSERT INTO inventory_tab_map(code, tab_value, scope) VALUES ('NORMAL', 0, 'ROLE')");
      st.execute(
          "INSERT INTO InventoryExtendLevelInfo(src_file, ExpandLevel, SlotSize, CashInventoryNumber) "
              + "VALUES ('GeneralInfo_CN.xml', 1, 80, 0)");
      st.execute(
          "INSERT INTO ItemInfo(row_id, Id, InventoryTab, MaxStackCount, MaxPossessionLimit, Grade, EquipInfo_MaxDurability) "
              + "VALUES (" + SLOT_REWARD_ROW_ID + ", '" + SLOT_REWARD_ID + "', 'NORMAL', 10, 6, 'RARE', 100.0)");
      st.execute("INSERT INTO game_character(id, name, level, gold, dia) VALUES (" + CHAR_ID + ", 'MiniHero', 60, 50000, 0)");
      st.execute(
          "INSERT INTO character_inventory(character_id, slot_key, slot_index, item_serial, item_id, stack_count, equipped, tab) "
              + "VALUES (" + CHAR_ID + ", 1, 0, 1001, '" + SLOT_TOKEN_ID + "', 10, 0, 0)");
      st.execute(
          "INSERT INTO character_inventory(character_id, slot_key, slot_index, item_serial, item_id, stack_count, equipped, tab) "
              + "VALUES (" + CHAR_ID + ", 2, 1, 1002, '" + QUIZ_BOX_ID + "', 2, 0, 0)");
    }
  }

  private static void seedStockDatabase(Database db) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE IF NOT EXISTS game_character ("
              + "id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL DEFAULT 1, name TEXT NOT NULL DEFAULT 'Hero', "
              + "level INTEGER NOT NULL DEFAULT 60, gold INTEGER NOT NULL DEFAULT 10000, dia INTEGER NOT NULL DEFAULT 0)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_inventory ("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, "
              + "slot_key INTEGER NOT NULL DEFAULT 0, slot_index INTEGER NOT NULL, "
              + "item_serial INTEGER NOT NULL DEFAULT 0, item_serial_hi INTEGER NOT NULL DEFAULT 0, "
              + "item_id TEXT NOT NULL, item_row_id INTEGER NOT NULL DEFAULT 0, "
              + "grade TEXT NOT NULL DEFAULT 'COMMON', durability REAL NOT NULL DEFAULT 100.0, "
              + "stack_count INTEGER NOT NULL DEFAULT 1, equipped INTEGER NOT NULL DEFAULT 0, "
              + "tab INTEGER NOT NULL DEFAULT 0)");
      st.execute("INSERT INTO game_character(id, name, level, gold, dia) VALUES (" + CHAR_ID + ", 'MiniHero', 60, 50000, 0)");
      st.execute(
          "INSERT INTO character_inventory(character_id, slot_key, slot_index, item_serial, item_id, stack_count, equipped, tab) "
              + "VALUES (" + CHAR_ID + ", 1, 0, 1001, '" + SLOT_TOKEN_ID + "', 3, 0, 0)");
      st.execute(
          "INSERT INTO character_inventory(character_id, slot_key, slot_index, item_serial, item_id, stack_count, equipped, tab) "
              + "VALUES (" + CHAR_ID + ", 2, 1, 1002, '" + QUIZ_BOX_ID + "', 2, 0, 0)");
    }
  }

  private static void seedExpireTimeStockDatabase(Database db) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE IF NOT EXISTS game_character ("
              + "id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL DEFAULT 1, name TEXT NOT NULL DEFAULT 'Hero', "
              + "level INTEGER NOT NULL DEFAULT 60, gold INTEGER NOT NULL DEFAULT 10000, dia INTEGER NOT NULL DEFAULT 0)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_inventory ("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, "
              + "slot_key INTEGER NOT NULL DEFAULT 0, slot_index INTEGER NOT NULL, "
              + "item_serial INTEGER NOT NULL DEFAULT 0, item_serial_hi INTEGER NOT NULL DEFAULT 0, "
              + "item_id TEXT NOT NULL, item_row_id INTEGER NOT NULL DEFAULT 0, "
              + "grade TEXT NOT NULL DEFAULT 'COMMON', durability REAL NOT NULL DEFAULT 100.0, "
              + "stack_count INTEGER NOT NULL DEFAULT 1, equipped INTEGER NOT NULL DEFAULT 0, "
              + "tab INTEGER NOT NULL DEFAULT 0, expire_time TEXT)");
      st.execute("INSERT INTO game_character(id, name, level, gold, dia) VALUES (" + CHAR_ID + ", 'MiniHero', 60, 50000, 0)");
      st.execute(
          "INSERT INTO character_inventory(character_id, slot_key, slot_index, item_serial, item_id, stack_count, equipped, tab, expire_time) "
              + "VALUES (" + CHAR_ID + ", 1, 0, 1001, '" + SLOT_TOKEN_ID + "', 3, 0, 0, datetime('now', '-1 hour'))");
      st.execute(
          "INSERT INTO character_inventory(character_id, slot_key, slot_index, item_serial, item_id, stack_count, equipped, tab, expire_time) "
              + "VALUES (" + CHAR_ID + ", 2, 1, 1002, '" + QUIZ_BOX_ID + "', 2, 0, 0, datetime('now', '-1 hour'))");
      st.execute(
          "INSERT INTO character_inventory(character_id, slot_key, slot_index, item_serial, item_id, stack_count, equipped, tab, expire_time) "
              + "VALUES (" + CHAR_ID + ", 3, 2, 1003, '" + SLOT_TOKEN_ID + "', 2, 0, 0, 'not-a-date')");
      st.execute(
          "INSERT INTO character_inventory(character_id, slot_key, slot_index, item_serial, item_id, stack_count, equipped, tab, expire_time) "
              + "VALUES (" + CHAR_ID + ", 4, 3, 1004, '" + SLOT_TOKEN_ID + "', 3, 0, 0, datetime('now', '+1 day'))");
      st.execute(
          "INSERT INTO character_inventory(character_id, slot_key, slot_index, item_serial, item_id, stack_count, equipped, tab, expire_time) "
              + "VALUES (" + CHAR_ID + ", 5, 4, 1005, '" + QUIZ_BOX_ID + "', 2, 0, 0, datetime('now', '+1 day'))");
      st.execute(
          "INSERT INTO character_inventory(character_id, slot_key, slot_index, item_serial, item_id, stack_count, equipped, tab, expire_time) "
              + "VALUES (" + CHAR_ID + ", 6, 5, 1006, '" + SLOT_TOKEN_ID + "', 2, 0, 0, '')");
      st.execute(
          "INSERT INTO character_inventory(character_id, slot_key, slot_index, item_serial, item_id, stack_count, equipped, tab, expire_time) "
              + "VALUES (" + CHAR_ID + ", 7, 6, 1007, '" + SLOT_TOKEN_ID + "', 2, 0, 0, NULL)");
    }
  }

  private static void fillRemainingSlots(Database db, int charId, int fromSlot, int limit) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "INSERT INTO character_inventory(character_id, slot_key, slot_index, item_serial, item_id, stack_count, equipped, tab) "
                    + "VALUES (?, ?, ?, ?, 'Item_Filler', 1, 0, 0)")) {
      for (int slot = fromSlot; slot < limit; slot++) {
        ps.setInt(1, charId);
        ps.setInt(2, slot + 1);
        ps.setInt(3, slot);
        ps.setInt(4, 2000 + slot);
        ps.addBatch();
      }
      ps.executeBatch();
    }
  }

  private static Map<String, Object> dispatchAndDecode(
      Database db, SqliteWriteBatchEngine engine, Session session, int c2sOpcode, byte[] body) {
    List<Packet> emitted = new ArrayList<>();
    boolean handled = P12WaveRouter.dispatch(db, engine, session, new Packet(c2sOpcode, body), emitted::add);
    check(handled && emitted.size() == 1, "Expected single S2C reply for opcode 0x" + Integer.toHexString(c2sOpcode));
    P12BinaryWireCodec.RouteSchema schema = P12BinaryWireCodec.route(c2sOpcode);
    Map<String, Object> decoded = P12BinaryWireCodec.decodeReply(schema, emitted.get(0).body());
    check(decoded != null, "Wire decode must succeed for " + schema.s2cMessage());
    return decoded;
  }

  private static byte[] encodeSlot(int tab, int slot) {
    return new PacketWriter().u32(tab).u32(slot).toByteArray();
  }

  private static byte[] encodeAnswer(String quizId, String answer) {
    return new PacketWriter()
        .bytes(org.jfzr.protocol.RoleListBuilder.wstr(quizId))
        .bytes(org.jfzr.protocol.RoleListBuilder.wstr(answer))
        .toByteArray();
  }

  private static Session makeSession(int charId) {
    Session s = new Session("minigame-test-" + charId, null, null);
    s.account("minigame_tester");
    s.characterId(charId);
    s.playerSerial(charId);
    return s;
  }

  private static Session makeOnlineSession(int charId, EmbeddedChannel channel, boolean inTown, double hp) {
    Session s = new Session("minigame-online-" + charId, channel, null);
    s.account("minigame_tester");
    s.characterId(charId);
    s.playerSerial(charId);
    s.villageEntry(inTown);
    s.combatPlayerHp(hp);
    return s;
  }

  private static long queryItemRowId(Database db, int charId, String itemId) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "SELECT item_row_id FROM character_inventory WHERE character_id = ? AND item_id = ? LIMIT 1")) {
      ps.setInt(1, charId);
      ps.setString(2, itemId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : -1L;
      }
    }
  }

  private static int countItemRows(Database db, int charId, String itemId) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "SELECT COUNT(*) FROM character_inventory WHERE character_id = ? AND item_id = ? AND equipped = 0")) {
      ps.setInt(1, charId);
      ps.setString(2, itemId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static long queryGold(Database db, int charId) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement("SELECT gold FROM game_character WHERE id = ?")) {
      ps.setInt(1, charId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : -1L;
      }
    }
  }

  private static int countItem(Database db, int charId, String itemId) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "SELECT COALESCE(SUM(stack_count), 0) FROM character_inventory WHERE character_id = ? AND item_id = ? AND equipped = 0")) {
      ps.setInt(1, charId);
      ps.setString(2, itemId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static int countSlotStack(Database db, int charId, int slotIndex) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "SELECT COALESCE(SUM(stack_count), 0) FROM character_inventory WHERE character_id = ? AND slot_index = ? AND equipped = 0")) {
      ps.setInt(1, charId);
      ps.setInt(2, slotIndex);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static int countMiniGameFakeProgress(Database db) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement("SELECT COUNT(*) FROM p12_progression_state WHERE state_key = 'inventory_minigames'")) {
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static String queryQuizStatus(Database db, int charId) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement("SELECT status FROM p12_quiz_session WHERE character_id = ?")) {
      ps.setInt(1, charId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getString(1) : null;
      }
    }
  }

  private static void execSql(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static int intField(Map<String, Object> map, String key) {
    Object val = map.get(key);
    return val instanceof Number n ? n.intValue() : -1;
  }

  private static void check(boolean cond, String message) {
    if (!cond) {
      throw new AssertionError(message);
    }
    assertions++;
  }

  private static void restoreProperty(String key, String previous) {
    if (previous == null) {
      System.clearProperty(key);
    } else {
      System.setProperty(key, previous);
    }
  }

  private static void deleteRecursively(Path root) throws Exception {
    if (!Files.exists(root)) {
      return;
    }
    try (var walk = Files.walk(root)) {
      walk.sorted((a, b) -> b.compareTo(a)).forEach(p -> {
        try {
          Files.deleteIfExists(p);
        } catch (Exception ignored) {
          // Best-effort temp cleanup in test harness.
        }
      });
    }
  }
}
