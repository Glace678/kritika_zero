/* 【模块职责】回归验证活动宠物（KriPet）按宠物索引隔离的喂养封顶、扣卡、进化升阶、重登与事务回滚。
 * 【上游入口与下游输出】在隔离临时 SQLite 上经 P12WaveRouter 派发 0xF695/0xA5C1 并解码 S2C，输出 JSON 断言汇总。
 * 【线程模型与不变量】每组测试独占临时库并在退出前关闭批写引擎与删除临时文件；绝不访问正式存档。
 * 【安全修改指南（供人类与轻量 AI 阅读）】构建后以 java -ea org.jfzr.feature.P12KriPetEventRegression 执行验证。
 */

package org.jfzr.feature;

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
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;

public final class P12KriPetEventRegression {
  private static final int CHAR_ID = 9101;
  private static final String EXP_CARD_ITEM = "KriPet_ExpCard_Basic";
  private static int assertions;

  private P12KriPetEventRegression() {}

  private static void check(boolean condition, String label) {
    assertions++;
    if (!condition) {
      throw new AssertionError("P12KriPetEventRegression failed: " + label);
    }
  }

  private static Session makeSession(int characterId) {
    Session session = new Session("kripet-test-" + characterId, null, null);
    session.characterId(characterId);
    session.playerSerial(characterId + 1000);
    session.account("KriPetTester");
    return session;
  }

  private static Map<String, Object> sendAndDecode(
      Database database, Session session, int opcode, byte[] body) {
    List<Packet> sink = new ArrayList<>();
    boolean handled = P12WaveRouter.dispatch(database, session, new Packet(opcode, body), sink::add);
    check(handled, "route handled for 0x" + Integer.toHexString(opcode));
    check(sink.size() == 1, "single S2C reply for 0x" + Integer.toHexString(opcode));
    var route = P12BinaryWireCodec.route(opcode);
    check(sink.get(0).opcode() == route.s2cOpcode(), "S2C opcode matches schema");
    Map<String, Object> decoded = P12BinaryWireCodec.decodeReply(route, sink.get(0).body());
    check(decoded != null, "S2C decode succeeded");
    return decoded;
  }

  private static int intField(Map<String, Object> decoded, String key) {
    return ((Number) decoded.get(key)).intValue();
  }

  private static byte[] feedBody(int petIndex, int count) {
    return new PacketWriter().u32(petIndex).u32(count).toByteArray();
  }

  private static byte[] feedBodyWithItem(int petIndex, int count, String itemId) {
    return new PacketWriter()
        .u32(petIndex)
        .u32(count)
        .bytes(RoleListBuilder.wstr(itemId))
        .toByteArray();
  }

  private static byte[] evolveBody(int petIndex) {
    return new PacketWriter().u32(petIndex).toByteArray();
  }

  private static void seedInventoryTable(Database database) throws Exception {
    try (Connection connection = database.open();
        Statement statement = connection.createStatement()) {
      statement.execute(
          "CREATE TABLE IF NOT EXISTS character_inventory ("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT,"
              + "character_id INTEGER NOT NULL,"
              + "item_id TEXT NOT NULL,"
              + "stack_count INTEGER NOT NULL)");
    }
  }

  private static void grantCards(Database database, int characterId, String itemId, int count)
      throws Exception {
    String sql = "INSERT INTO character_inventory(character_id, item_id, stack_count) VALUES(?,?,?)";
    try (Connection connection = database.open();
        PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setInt(1, characterId);
      statement.setString(2, itemId);
      statement.setInt(3, count);
      statement.executeUpdate();
    }
  }

  private static int totalCards(Database database, int characterId, String itemId) throws Exception {
    String sql =
        "SELECT COALESCE(SUM(stack_count), 0) FROM character_inventory "
            + "WHERE character_id = ? AND item_id = ?";
    try (Connection connection = database.open();
        PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setInt(1, characterId);
      statement.setString(2, itemId);
      try (ResultSet rows = statement.executeQuery()) {
        return rows.next() ? rows.getInt(1) : 0;
      }
    }
  }

  private static boolean tableExists(Database database, String tableName) throws Exception {
    String sql = "SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = ?";
    try (Connection connection = database.open();
        PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setString(1, tableName);
      try (ResultSet rows = statement.executeQuery()) {
        return rows.next();
      }
    }
  }

  private static void verifyDdlSurvivesInitialRejection(Path dbPath) throws Exception {
    try (Database database = new Database(dbPath.toString())) {
      try {
        Session session = makeSession(CHAR_ID);
        Map<String, Object> rejected =
            sendAndDecode(
                database, session, P12EventSessionService.OP_EVENT_EVOLVE_KRIPET, evolveBody(1));
        check(
            intField(rejected, "Result") == P12KriPetEventService.ERR_EXP_NOT_FULL,
            "fresh pet evolve rejected with ERR_EXP_NOT_FULL");
        check(intField(rejected, "Index") == 1, "rejected evolve echoes Index=1");
        check(
            tableExists(database, "p12_kripet_growth"),
            "p12_kripet_growth DDL survives initial business rejection");
        SqliteWriteBatchEngine engine = P12WaveRouter.batchEngineFor(database);
        check(engine == null || engine.errors() == 0L, "0 batch errors after rejection");
      } finally {
        P12WaveRouter.shutdownBatchEngine(database);
      }
    }
  }

  private static void verifyIsolationCappingAndEvolution(Path dbPath) throws Exception {
    try (Database database = new Database(dbPath.toString())) {
      try {
        seedInventoryTable(database);
        Session session = makeSession(CHAR_ID);
        P12WaveStateDao stateDao =
            new P12WaveStateDao(database, P12WaveRouter.batchEngineFor(database));

        verifyInsufficientCardsAndIsolation(database, session, stateDao);
        verifyCapAndFullEvolutionCurve(database, session, stateDao);
        verifyMalformedPayloads(database, session);
      } finally {
        P12WaveRouter.shutdownBatchEngine(database);
      }
    }
  }

  private static void verifyInsufficientCardsAndIsolation(
      Database database, Session session, P12WaveStateDao stateDao) throws Exception {
    grantCards(database, CHAR_ID, EXP_CARD_ITEM, 1);
    Map<String, Object> noCards =
        sendAndDecode(
            database, session, P12EventSessionService.OP_EVENT_KRIPET_EXP, feedBody(1, 2));
    check(
        intField(noCards, "Result") == P12KriPetEventService.ERR_INSUFFICIENT_CARDS,
        "insufficient cards rejected");
    check(totalCards(database, CHAR_ID, EXP_CARD_ITEM) == 1, "rejected feed keeps inventory");
    check(
        P12KriPetEventService.loadGrowth(stateDao, CHAR_ID, 1) == null,
        "rejected feed leaves no growth row");

    grantCards(database, CHAR_ID, EXP_CARD_ITEM, 10);
    Map<String, Object> feed1 =
        sendAndDecode(
            database, session, P12EventSessionService.OP_EVENT_KRIPET_EXP, feedBody(1, 2));
    check(intField(feed1, "Result") == P12KriPetEventService.RESULT_OK, "feed PetIndex=1 ok");
    check(intField(feed1, "PetIndex") == 1, "PetIndex=1 echoed");
    check(intField(feed1, "ResultExp") == 100, "2 cards -> 100 exp");
    check(intField(feed1, "MaxExp") == 200, "stage 0 MaxExp=200");
    check(totalCards(database, CHAR_ID, EXP_CARD_ITEM) == 9, "2 cards deducted across stacks");

    check(
        P12KriPetEventService.loadGrowth(stateDao, CHAR_ID, 2) == null,
        "feeding PetIndex=1 does not touch PetIndex=2");

    Map<String, Object> earlyEvolve =
        sendAndDecode(
            database, session, P12EventSessionService.OP_EVENT_EVOLVE_KRIPET, evolveBody(1));
    check(
        intField(earlyEvolve, "Result") == P12KriPetEventService.ERR_EXP_NOT_FULL,
        "unfull pet evolve rejected");
    var pet1 = P12KriPetEventService.loadGrowth(stateDao, CHAR_ID, 1);
    check(pet1 != null && pet1.stage() == 0 && pet1.exp() == 100, "rejected evolve keeps state");

    Map<String, Object> feed2 =
        sendAndDecode(
            database,
            session,
            P12EventSessionService.OP_EVENT_KRIPET_EXP,
            feedBodyWithItem(2, 1, EXP_CARD_ITEM));
    check(intField(feed2, "Result") == P12KriPetEventService.RESULT_OK, "feed PetIndex=2 ok");
    check(intField(feed2, "ResultExp") == 50, "PetIndex=2 has independent 50 exp");
    var pet1After = P12KriPetEventService.loadGrowth(stateDao, CHAR_ID, 1);
    check(pet1After.exp() == 100, "feeding PetIndex=2 does not touch PetIndex=1");
  }

  private static void verifyCapAndFullEvolutionCurve(
      Database database, Session session, P12WaveStateDao stateDao) throws Exception {
    grantCards(database, CHAR_ID, EXP_CARD_ITEM, 100);
    int cardsBeforeCap = totalCards(database, CHAR_ID, EXP_CARD_ITEM);
    Map<String, Object> capped =
        sendAndDecode(
            database, session, P12EventSessionService.OP_EVENT_KRIPET_EXP, feedBody(1, 5));
    check(intField(capped, "Result") == P12KriPetEventService.RESULT_OK, "overflow feed ok");
    check(intField(capped, "ResultExp") == 200, "exp capped at stage 0 max_exp=200");
    check(
        totalCards(database, CHAR_ID, EXP_CARD_ITEM) == cardsBeforeCap - 5,
        "5 cards consumed for cap feed");

    Map<String, Object> alreadyFull =
        sendAndDecode(
            database, session, P12EventSessionService.OP_EVENT_KRIPET_EXP, feedBody(1, 1));
    check(
        intField(alreadyFull, "Result") == P12KriPetEventService.ERR_EXP_ALREADY_FULL,
        "feed at max exp rejected");
    check(
        totalCards(database, CHAR_ID, EXP_CARD_ITEM) == cardsBeforeCap - 5,
        "already-full rejection consumes 0 cards");

    for (int stage = 0; stage < P12KriPetEventService.MAX_STAGE; stage++) {
      Map<String, Object> evolved =
          sendAndDecode(
              database, session, P12EventSessionService.OP_EVENT_EVOLVE_KRIPET, evolveBody(1));
      check(
          intField(evolved, "Result") == P12KriPetEventService.RESULT_OK,
          "evolve stage " + stage + " -> " + (stage + 1) + " succeeded");
      check(intField(evolved, "Index") == 1, "evolve echoes Index=1");
      var state = P12KriPetEventService.loadGrowth(stateDao, CHAR_ID, 1);
      int expectedMax = P12KriPetEventService.maxExpForStage(stage + 1);
      check(
          state != null
              && state.stage() == stage + 1
              && state.exp() == 0
              && state.maxExp() == expectedMax,
          "post-evolve stage=" + (stage + 1) + " exp=0 maxExp=" + expectedMax);

      int cardsNeeded = expectedMax / P12KriPetEventService.CARD_EXP_UNIT;
      Map<String, Object> fill =
          sendAndDecode(
              database,
              session,
              P12EventSessionService.OP_EVENT_KRIPET_EXP,
              feedBody(1, cardsNeeded));
      check(intField(fill, "Result") == P12KriPetEventService.RESULT_OK, "fill next stage ok");
      check(intField(fill, "ResultExp") == expectedMax, "filled exp matches stage max");
      check(intField(fill, "MaxExp") == expectedMax, "reply MaxExp updated to stage max");
    }

    Map<String, Object> maxRejected =
        sendAndDecode(
            database, session, P12EventSessionService.OP_EVENT_EVOLVE_KRIPET, evolveBody(1));
    check(
        intField(maxRejected, "Result") == P12KriPetEventService.ERR_MAX_STAGE_REACHED,
        "evolve at MAX_STAGE rejected");
    var maxState = P12KriPetEventService.loadGrowth(stateDao, CHAR_ID, 1);
    check(
        maxState.stage() == P12KriPetEventService.MAX_STAGE
            && maxState.exp() == P12KriPetEventService.maxExpForStage(P12KriPetEventService.MAX_STAGE),
        "max-stage rejection preserves stage and exp");
  }

  private static void verifyMalformedPayloads(Database database, Session session) {
    byte[][] badFeeds = {
      new byte[0],
      new byte[] {1, 2},
      new PacketWriter().u32(-1).toByteArray(),
      new PacketWriter().u32(1).u32(0).toByteArray(),
      new PacketWriter().u32(1).u32(1).u16(99).toByteArray()
    };
    for (byte[] bad : badFeeds) {
      Map<String, Object> reply =
          sendAndDecode(database, session, P12EventSessionService.OP_EVENT_KRIPET_EXP, bad);
      check(
          intField(reply, "Result") == P12KriPetEventService.ERR_INVALID_REQUEST,
          "malformed feed rejected");
    }
    byte[][] badEvolves = {
      new byte[0],
      new byte[] {1, 2, 3},
      new PacketWriter().u32(-5).toByteArray(),
      new PacketWriter().u32(1).u32(2).toByteArray()
    };
    for (byte[] bad : badEvolves) {
      Map<String, Object> reply =
          sendAndDecode(database, session, P12EventSessionService.OP_EVENT_EVOLVE_KRIPET, bad);
      check(
          intField(reply, "Result") == P12KriPetEventService.ERR_INVALID_REQUEST,
          "malformed evolve rejected");
    }
    SqliteWriteBatchEngine engine = P12WaveRouter.batchEngineFor(database);
    check(engine == null || engine.errors() == 0L, "0 batch errors after malformed payloads");
  }

  private static void verifyReloginAndSqlRollback(Path dbPath) throws Exception {
    try (Database reopened = new Database(dbPath.toString())) {
      try {
        Session reloginSession = makeSession(CHAR_ID);
        P12WaveStateDao stateDao = new P12WaveStateDao(reopened);
        var pet1 = P12KriPetEventService.loadGrowth(stateDao, CHAR_ID, 1);
        var pet2 = P12KriPetEventService.loadGrowth(stateDao, CHAR_ID, 2);
        check(
            pet1 != null
                && pet1.stage() == P12KriPetEventService.MAX_STAGE
                && pet1.exp()
                    == P12KriPetEventService.maxExpForStage(P12KriPetEventService.MAX_STAGE),
            "re-login preserves PetIndex=1 max stage state");
        check(
            pet2 != null && pet2.stage() == 0 && pet2.exp() == 50 && pet2.maxExp() == 200,
            "re-login preserves PetIndex=2 independent state");

        int cardsBeforeFault = totalCards(reopened, CHAR_ID, EXP_CARD_ITEM);
        try (Connection connection = reopened.open();
            Statement statement = connection.createStatement()) {
          statement.execute(
              "CREATE TRIGGER fail_kripet_update BEFORE UPDATE ON p12_kripet_growth "
                  + "BEGIN SELECT RAISE(ABORT, 'injected kripet write failure'); END");
        }
        boolean threw = false;
        try {
          P12KriPetEventService.handleUseExpCard(
              stateDao,
              CHAR_ID,
              new Packet(P12EventSessionService.OP_EVENT_KRIPET_EXP, feedBody(2, 1)),
              new java.util.LinkedHashMap<>());
        } catch (IllegalStateException expected) {
          threw = true;
        }
        check(threw, "mid-transaction SQL failure surfaced explicitly");
        check(
            totalCards(reopened, CHAR_ID, EXP_CARD_ITEM) == cardsBeforeFault,
            "mid-transaction SQL failure rolled back inventory card deduction");
        var pet2AfterFault = P12KriPetEventService.loadGrowth(stateDao, CHAR_ID, 2);
        check(
            pet2AfterFault != null && pet2AfterFault.exp() == 50,
            "mid-transaction SQL failure rolled back pet exp");

        try (Connection connection = reopened.open();
            Statement statement = connection.createStatement()) {
          statement.execute("DROP TRIGGER fail_kripet_update");
        }
        Map<String, Object> recovery =
            sendAndDecode(
                reopened,
                reloginSession,
                P12EventSessionService.OP_EVENT_KRIPET_EXP,
                feedBody(2, 1));
        check(
            intField(recovery, "Result") == P12KriPetEventService.RESULT_OK
                && intField(recovery, "ResultExp") == 100,
            "feeding PetIndex=2 succeeds cleanly after trigger removal");
      } finally {
        P12WaveRouter.shutdownBatchEngine(reopened);
      }
    }
  }

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("jfzr-p12-kripet-");
    Path freshDb = tempDir.resolve("fresh-reject.db");
    Path mainDb = tempDir.resolve("kripet-main.db");
    try {
      verifyDdlSurvivesInitialRejection(freshDb);
      verifyIsolationCappingAndEvolution(mainDb);
      verifyReloginAndSqlRollback(mainDb);
      System.out.printf("{\"p12KriPetAssertions\":%d,\"status\":\"PASS\"}%n", assertions);
    } finally {
      for (Path path : List.of(freshDb, mainDb)) {
        Files.deleteIfExists(path);
        Files.deleteIfExists(Path.of(path + "-wal"));
        Files.deleteIfExists(Path.of(path + "-shm"));
      }
      Files.deleteIfExists(tempDir);
    }
  }
}
