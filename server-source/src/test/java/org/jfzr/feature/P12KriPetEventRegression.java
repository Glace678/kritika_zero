/* 【模块职责】回归验证活动宠物 p12_kripet_growth 的多宠隔离、喂养封顶、扣卡、升阶、满阶拒绝、重登保持与事务回滚。
 * 【上游入口与下游输出】创建隔离临时 SQLite 库，经 P12WaveRouter 派发 0xF695/0xA5C1 并解码 S2C 回包校验状态。
 * 【线程模型与不变量】每次运行独占临时目录并在 finally 清理；异常回滚测试验证库存与成长表原子一致。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改成长曲线或错误码后同步更新断言，以 java -ea 运行本类 main。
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
import org.jfzr.feature.P12KriPetEventService.GrowthState;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.session.Session;

public final class P12KriPetEventRegression {
  private static final int OP_FEED = P12EventSessionService.OP_EVENT_KRIPET_EXP;
  private static final int OP_EVOLVE = P12EventSessionService.OP_EVENT_EVOLVE_KRIPET;
  private static int assertions;

  private P12KriPetEventRegression() {}

  private static void check(boolean condition, String message) {
    assertions++;
    if (!condition) {
      throw new AssertionError("P12KriPetEventRegression failed: " + message);
    }
  }

  private static Session makeSession(int characterId, String account) {
    Session session = new Session("kripet-test-" + characterId, null, null);
    session.characterId(characterId);
    session.account(account);
    session.playerSerial(5000 + characterId);
    return session;
  }

  private static Map<String, Object> dispatchAndDecode(
      Database database, Session session, int opcode, byte[] body) {
    List<Packet> emitted = new ArrayList<>();
    boolean handled = P12WaveRouter.dispatch(database, session, new Packet(opcode, body), emitted::add);
    check(handled, "route handled for 0x" + Integer.toHexString(opcode));
    check(emitted.size() == 1, "single S2C reply for 0x" + Integer.toHexString(opcode));
    var route = P12BinaryWireCodec.route(opcode);
    check(emitted.get(0).opcode() == route.s2cOpcode(), "S2C opcode matches schema");
    Map<String, Object> decoded = P12BinaryWireCodec.decodeReply(route, emitted.get(0).body());
    check(decoded != null, "S2C reply decodes cleanly");
    return decoded;
  }

  private static int asInt(Map<String, Object> map, String key) {
    return ((Number) map.get(key)).intValue();
  }

  private static byte[] feedBody(int petIndex, int cardCount) {
    return new PacketWriter().u32(petIndex).u32(cardCount).toByteArray();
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
              + "stack_count INTEGER NOT NULL,"
              + "equipped INTEGER NOT NULL DEFAULT 0)");
    }
  }

  private static void addExpCards(Database database, int characterId, int count) throws Exception {
    try (Connection connection = database.open();
        PreparedStatement statement =
            connection.prepareStatement(
                "INSERT INTO character_inventory(character_id, item_id, stack_count, equipped) "
                    + "VALUES (?, ?, ?, 0)")) {
      statement.setInt(1, characterId);
      statement.setString(2, P12KriPetEventService.DEFAULT_EXP_CARD_ITEM_ID);
      statement.setInt(3, count);
      statement.executeUpdate();
    }
  }

  private static int countExpCards(Database database, int characterId) throws Exception {
    try (Connection connection = database.open();
        PreparedStatement statement =
            connection.prepareStatement(
                "SELECT COALESCE(SUM(stack_count), 0) FROM character_inventory "
                    + "WHERE character_id = ? AND item_id = ?")) {
      statement.setInt(1, characterId);
      statement.setString(2, P12KriPetEventService.DEFAULT_EXP_CARD_ITEM_ID);
      try (ResultSet rows = statement.executeQuery()) {
        return rows.next() ? rows.getInt(1) : 0;
      }
    }
  }

  private static void verifyMalformedInputs(Database database, Session alice) {
    byte[][] badFeeds = {
      new byte[0],
      new byte[] {1},
      new byte[] {1, 0, 0, 0, 1},
      feedBody(-1, 1),
      feedBody(1, 0),
      feedBody(1, -5),
    };
    for (byte[] body : badFeeds) {
      Map<String, Object> reply = dispatchAndDecode(database, alice, OP_FEED, body);
      check(
          asInt(reply, "Result") == P12KriPetEventService.RESULT_INVALID_REQUEST,
          "malformed 0xF695 rejected with RESULT_INVALID_REQUEST");
    }
    byte[][] badEvolves = {
      new byte[0],
      new byte[] {1, 2},
      evolveBody(-1),
      feedBody(1, 1),
    };
    for (byte[] body : badEvolves) {
      Map<String, Object> reply = dispatchAndDecode(database, alice, OP_EVOLVE, body);
      check(
          asInt(reply, "Result") == P12KriPetEventService.RESULT_INVALID_REQUEST,
          "malformed 0xA5C1 rejected with RESULT_INVALID_REQUEST");
    }
    SqliteWriteBatchEngine engine = P12WaveRouter.batchEngineFor(database);
    check(engine != null && engine.errors() == 0L, "malformed requests cause 0 WAL errors");
  }

  private static void verifyFeedIsolationAndCapping(
      Database database, P12WaveStateDao dao, Session alice, Session bob) throws Exception {
    addExpCards(database, alice.characterId(), 2);
    addExpCards(database, alice.characterId(), 1);
    check(countExpCards(database, alice.characterId()) == 3, "seeded 3 exp cards across 2 stacks");

    // Insufficient cards rejected without state change
    Map<String, Object> lack = dispatchAndDecode(database, alice, OP_FEED, feedBody(1, 5));
    check(
        asInt(lack, "Result") == P12KriPetEventService.RESULT_INSUFFICIENT_EXP_CARD,
        "insufficient exp cards rejected");
    check(countExpCards(database, alice.characterId()) == 3, "cards unchanged on insufficient reject");
    check(dao.loadEventProgress(alice.characterId(), "kripet_exp") == 0, "legacy kripet_exp unused");

    // Feed PetIndex=1 with 1 card -> 50/100; PetIndex=2 and Bob remain untouched
    Map<String, Object> feed1 = dispatchAndDecode(database, alice, OP_FEED, feedBody(1, 1));
    check(asInt(feed1, "Result") == P12KriPetEventService.RESULT_OK, "feed PetIndex=1 succeeds");
    check(asInt(feed1, "PetIndex") == 1, "reply PetIndex=1");
    check(asInt(feed1, "ResultExp") == 50, "PetIndex=1 exp=50");
    check(asInt(feed1, "MaxExp") == 100, "PetIndex=1 maxExp=100");
    check(countExpCards(database, alice.characterId()) == 2, "1 card deducted (3 -> 2)");

    GrowthState pet2 = P12KriPetEventService.loadGrowthState(dao, alice.characterId(), 2);
    check(pet2.stage() == 0 && pet2.exp() == 0 && pet2.maxExp() == 100, "PetIndex=2 isolated");
    GrowthState bobPet1 = P12KriPetEventService.loadGrowthState(dao, bob.characterId(), 1);
    check(bobPet1.stage() == 0 && bobPet1.exp() == 0, "other character isolated");

    // Premature evolve on PetIndex=1 (50 < 100) rejected
    Map<String, Object> early = dispatchAndDecode(database, alice, OP_EVOLVE, evolveBody(1));
    check(
        asInt(early, "Result") == P12KriPetEventService.RESULT_EXP_NOT_FULL,
        "premature evolve rejected");
    GrowthState afterEarly = P12KriPetEventService.loadGrowthState(dao, alice.characterId(), 1);
    check(afterEarly.stage() == 0 && afterEarly.exp() == 50, "state unchanged after premature evolve");

    // Overfeed PetIndex=1 with 2 cards (50 + 100 -> capped at 100)
    Map<String, Object> feedCap = dispatchAndDecode(database, alice, OP_FEED, feedBody(1, 2));
    check(asInt(feedCap, "Result") == P12KriPetEventService.RESULT_OK, "overfeed succeeds and caps");
    check(asInt(feedCap, "ResultExp") == 100, "exp capped at stage max_exp=100");
    check(asInt(feedCap, "MaxExp") == 100, "max_exp stays 100");
    check(countExpCards(database, alice.characterId()) == 0, "remaining 2 cards deducted across stacks");

    // Feeding when already full rejected without consuming cards
    addExpCards(database, alice.characterId(), 2);
    Map<String, Object> alreadyFull = dispatchAndDecode(database, alice, OP_FEED, feedBody(1, 1));
    check(
        asInt(alreadyFull, "Result") == P12KriPetEventService.RESULT_EXP_ALREADY_FULL,
        "feeding full pet rejected");
    check(countExpCards(database, alice.characterId()) == 2, "cards not consumed when exp already full");
  }

  private static void verifyEvolutionCurveAndMaxStage(
      Database database, P12WaveStateDao dao, Session alice) throws Exception {
    // Stage 0 (100/100) -> Stage 1 (0/250)
    Map<String, Object> evo1 = dispatchAndDecode(database, alice, OP_EVOLVE, evolveBody(1));
    check(asInt(evo1, "Result") == P12KriPetEventService.RESULT_OK, "evolve stage 0->1 succeeds");
    check(asInt(evo1, "Index") == 1, "evolve reply Index=1");
    GrowthState s1 = P12KriPetEventService.loadGrowthState(dao, alice.characterId(), 1);
    check(s1.stage() == 1 && s1.exp() == 0 && s1.maxExp() == 250, "stage 1 state (0/250)");
    check(
        dao.loadEventProgress(alice.characterId(), "kripet_evolve_reward:pet_1:stage_1") == 1,
        "stage 1 reward recorded");

    // Feed PetIndex=2 once so relogin can verify two distinct pets
    Map<String, Object> feedPet2 = dispatchAndDecode(database, alice, OP_FEED, feedBody(2, 1));
    check(asInt(feedPet2, "Result") == P12KriPetEventService.RESULT_OK, "feed PetIndex=2 succeeds");
    check(asInt(feedPet2, "ResultExp") == 50, "PetIndex=2 exp=50");

    // Stage 1 -> Stage 2 (0/500) -> Stage 3 (MAX_STAGE, 0/1000)
    addExpCards(database, alice.characterId(), 30);
    Map<String, Object> fill1 = dispatchAndDecode(database, alice, OP_FEED, feedBody(1, 5));
    check(asInt(fill1, "ResultExp") == 250 && asInt(fill1, "MaxExp") == 250, "stage 1 filled");
    Map<String, Object> evo2 = dispatchAndDecode(database, alice, OP_EVOLVE, evolveBody(1));
    check(asInt(evo2, "Result") == P12KriPetEventService.RESULT_OK, "evolve stage 1->2 succeeds");
    GrowthState s2 = P12KriPetEventService.loadGrowthState(dao, alice.characterId(), 1);
    check(s2.stage() == 2 && s2.exp() == 0 && s2.maxExp() == 500, "stage 2 state (0/500)");

    Map<String, Object> fill2 = dispatchAndDecode(database, alice, OP_FEED, feedBody(1, 10));
    check(asInt(fill2, "ResultExp") == 500 && asInt(fill2, "MaxExp") == 500, "stage 2 filled");
    Map<String, Object> evo3 = dispatchAndDecode(database, alice, OP_EVOLVE, evolveBody(1));
    check(asInt(evo3, "Result") == P12KriPetEventService.RESULT_OK, "evolve stage 2->3 succeeds");
    GrowthState s3 = P12KriPetEventService.loadGrowthState(dao, alice.characterId(), 1);
    check(
        s3.stage() == P12KriPetEventService.MAX_STAGE && s3.exp() == 0 && s3.maxExp() == 1000,
        "max stage state (0/1000)");

    // Evolve at max stage rejected even before or after filling exp
    Map<String, Object> maxRejectEmpty = dispatchAndDecode(database, alice, OP_EVOLVE, evolveBody(1));
    check(
        asInt(maxRejectEmpty, "Result") == P12KriPetEventService.RESULT_MAX_STAGE_REACHED,
        "max stage evolve rejected at 0 exp");
    addExpCards(database, alice.characterId(), 20);
    Map<String, Object> fillMax = dispatchAndDecode(database, alice, OP_FEED, feedBody(1, 20));
    check(asInt(fillMax, "ResultExp") == 1000 && asInt(fillMax, "MaxExp") == 1000, "max stage filled");
    Map<String, Object> maxRejectFull = dispatchAndDecode(database, alice, OP_EVOLVE, evolveBody(1));
    check(
        asInt(maxRejectFull, "Result") == P12KriPetEventService.RESULT_MAX_STAGE_REACHED,
        "max stage evolve rejected at full exp");
    GrowthState stillMax = P12KriPetEventService.loadGrowthState(dao, alice.characterId(), 1);
    check(
        stillMax.stage() == P12KriPetEventService.MAX_STAGE && stillMax.exp() == 1000,
        "max stage state preserved after rejection");
  }

  private static void verifyReloginAndRollback(Path dbPath) throws Exception {
    try (Database reopened = new Database(dbPath.toString())) {
      try {
        Session reloginAlice = makeSession(201, "KriPetAlice");
        P12WaveStateDao dao = new P12WaveStateDao(reopened, P12WaveRouter.batchEngineFor(reopened));
        GrowthState pet1 = P12KriPetEventService.loadGrowthState(dao, 201, 1);
        GrowthState pet2 = P12KriPetEventService.loadGrowthState(dao, 201, 2);
        check(
            pet1.stage() == P12KriPetEventService.MAX_STAGE
                && pet1.exp() == 1000
                && pet1.maxExp() == 1000,
            "PetIndex=1 persisted across relogin");
        check(
            pet2.stage() == 0 && pet2.exp() == 50 && pet2.maxExp() == 100,
            "PetIndex=2 persisted across relogin");

        Map<String, Object> stillMax =
            dispatchAndDecode(reopened, reloginAlice, OP_EVOLVE, evolveBody(1));
        check(
            asInt(stillMax, "Result") == P12KriPetEventService.RESULT_MAX_STAGE_REACHED,
            "relogin max stage still rejects evolve");

        // Fault injection: abort update on p12_kripet_growth after inventory deduction
        int cardsBefore = countExpCards(reopened, 201);
        check(cardsBefore >= 1, "cards available before rollback test");
        try (Connection connection = reopened.open();
            Statement statement = connection.createStatement()) {
          statement.execute(
              "CREATE TRIGGER trg_kripet_fail_update BEFORE UPDATE ON p12_kripet_growth "
                  + "WHEN NEW.pet_index = 2 BEGIN SELECT RAISE(ABORT, 'simulated_growth_fault'); END");
        }
        boolean feedThrew = false;
        try {
          dispatchAndDecode(reopened, reloginAlice, OP_FEED, feedBody(2, 1));
        } catch (IllegalStateException expected) {
          feedThrew = true;
        }
        check(feedThrew, "mid-transaction SQL fault is surfaced and not swallowed");
        check(
            countExpCards(reopened, 201) == cardsBefore,
            "inventory card deduction rolled back on growth write failure");
        GrowthState pet2AfterRollback = P12KriPetEventService.loadGrowthState(dao, 201, 2);
        check(
            pet2AfterRollback.stage() == 0 && pet2AfterRollback.exp() == 50,
            "PetIndex=2 growth rolled back cleanly");

        // Drop feed fault trigger, fill PetIndex=2, then test evolve rollback on reward insert fault
        try (Connection connection = reopened.open();
            Statement statement = connection.createStatement()) {
          statement.execute("DROP TRIGGER trg_kripet_fail_update");
        }
        Map<String, Object> finishPet2 =
            dispatchAndDecode(reopened, reloginAlice, OP_FEED, feedBody(2, 1));
        check(asInt(finishPet2, "ResultExp") == 100, "PetIndex=2 reaches 100 after trigger removed");

        try (Connection connection = reopened.open();
            Statement statement = connection.createStatement()) {
          statement.execute(
              "CREATE TRIGGER trg_kripet_fail_reward BEFORE INSERT ON p12_event_progress "
                  + "WHEN NEW.event_key = 'kripet_evolve_reward:pet_2:stage_1' "
                  + "BEGIN SELECT RAISE(ABORT, 'simulated_reward_fault'); END");
        }
        boolean evolveThrew = false;
        try {
          dispatchAndDecode(reopened, reloginAlice, OP_EVOLVE, evolveBody(2));
        } catch (IllegalStateException expected) {
          evolveThrew = true;
        }
        check(evolveThrew, "evolve mid-transaction SQL fault surfaced");
        GrowthState pet2AfterEvolveRollback = P12KriPetEventService.loadGrowthState(dao, 201, 2);
        check(
            pet2AfterEvolveRollback.stage() == 0
                && pet2AfterEvolveRollback.exp() == 100
                && pet2AfterEvolveRollback.maxExp() == 100,
            "PetIndex=2 stage transition rolled back on reward write failure");
      } finally {
        P12WaveRouter.shutdownBatchEngine(reopened);
      }
    }
  }

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("jfzr-p12-kripet-regression-");
    Path dbPath = tempDir.resolve("kripet.db");
    try {
      try (Database database = new Database(dbPath.toString())) {
        try {
          seedInventoryTable(database);
          Session alice = makeSession(201, "KriPetAlice");
          Session bob = makeSession(202, "KriPetBob");
          verifyMalformedInputs(database, alice);
          P12WaveStateDao dao =
              new P12WaveStateDao(database, P12WaveRouter.batchEngineFor(database));
          verifyFeedIsolationAndCapping(database, dao, alice, bob);
          verifyEvolutionCurveAndMaxStage(database, dao, alice);
          SqliteWriteBatchEngine engine = P12WaveRouter.batchEngineFor(database);
          check(engine != null && engine.errors() == 0L, "0 WAL errors across normal and reject paths");
        } finally {
          P12WaveRouter.shutdownBatchEngine(database);
        }
      }
      verifyReloginAndRollback(dbPath);
      System.out.println("{\"p12KriPetAssertions\":" + assertions + ",\"status\":\"PASS\"}");
    } finally {
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(Path.of(dbPath + "-wal"));
      Files.deleteIfExists(Path.of(dbPath + "-shm"));
      Files.deleteIfExists(tempDir);
    }
  }
}
