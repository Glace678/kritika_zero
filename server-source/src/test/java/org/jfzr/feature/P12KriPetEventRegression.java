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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.admin.SqliteWriteBatchEngine;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.RewardInventory;
import org.jfzr.feature.P12KriPetEventService.GrowthState;
import org.jfzr.feature.P12StockSaveBridge.InventorySlotSync;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.session.Session;

public final class P12KriPetEventRegression {
  private static final int OP_FEED = P12EventSessionService.OP_EVENT_KRIPET_EXP;
  private static final int OP_EVOLVE = P12EventSessionService.OP_EVENT_EVOLVE_KRIPET;
  private static final long ALICE_BASE_SERIAL = 9_000_000_2010L;
  private static final long ALICE_PET1_SERIAL = ALICE_BASE_SERIAL + 1L;
  private static final long ALICE_PET2_SERIAL = ALICE_BASE_SERIAL + 2L;
  private static final long DAVE_BASE_SERIAL = 9_000_000_2030L;
  private static final long RACE_BASE_SERIAL = 9_000_000_2040L;
  private static final long RACE_PET1_SERIAL = RACE_BASE_SERIAL + 1L;
  private static final long STOCK_BASE_SERIAL = 9_000_000_3010L;
  private static final long STOCK_PET1_SERIAL = STOCK_BASE_SERIAL + 1L;
  private static final long EVE_BASE_SERIAL = 9_000_000_2050L;
  private static final long EVE_PET1_SERIAL = EVE_BASE_SERIAL + 1L;
  private static final AtomicInteger assertions = new AtomicInteger();

  private P12KriPetEventRegression() {}

  private static void check(boolean condition, String message) {
    assertions.incrementAndGet();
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

  private static byte[] feedBodyWithItem(int petIndex, int cardCount, String itemId) {
    int codeUnits = itemId.length() + 1;
    return new PacketWriter()
        .u32(petIndex)
        .u32(cardCount)
        .u16(codeUnits)
        .fixedUtf16(itemId, codeUnits)
        .toByteArray();
  }

  private static byte[] evolveBody(int petIndex) {
    return new PacketWriter().u32(petIndex).toByteArray();
  }

  private static void seedInventoryTable(Database database) throws Exception {
    try (Connection connection = database.open();
        Statement statement = connection.createStatement()) {
      statement.execute(
          "CREATE TABLE IF NOT EXISTS game_character("
              + "id INTEGER PRIMARY KEY, name TEXT NOT NULL, level INTEGER NOT NULL DEFAULT 60, "
              + "gold INTEGER NOT NULL DEFAULT 0, dia INTEGER NOT NULL DEFAULT 0)");
      statement.execute(
          "CREATE TABLE IF NOT EXISTS character_inventory ("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT,"
              + "character_id INTEGER NOT NULL,"
              + "slot_key INTEGER NOT NULL DEFAULT 0,"
              + "slot_index INTEGER NOT NULL DEFAULT 0,"
              + "item_serial INTEGER NOT NULL DEFAULT 0,"
              + "item_serial_hi INTEGER NOT NULL DEFAULT 0,"
              + "tab INTEGER NOT NULL DEFAULT 2,"
              + "item_row_id INTEGER NOT NULL DEFAULT 201,"
              + "item_id TEXT NOT NULL,"
              + "stack_count INTEGER NOT NULL,"
              + "equipped INTEGER NOT NULL DEFAULT 0,"
              + "enhance_level INTEGER NOT NULL DEFAULT 0,"
              + "durability REAL NOT NULL DEFAULT 100,"
              + "grade TEXT NOT NULL DEFAULT 'NORMAL',"
              + "option_choice TEXT NOT NULL DEFAULT '')");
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
          "INSERT OR IGNORE INTO ItemInfo VALUES (101, '"
              + P12KriPetEventService.EVOLUTION_REWARD_ITEM_ID
              + "', 'MATERIAL', 99, 99, 'RARE', 100.0)");
      PetAndServantLifecycleService.ensureSchema(connection);
    }
  }

  private static void addOwnedPet(
      Database database, int characterId, long petSerial, String petId) throws Exception {
    try (Connection connection = database.open()) {
      PetAndServantLifecycleService.ensureSchema(connection);
      try (PreparedStatement statement =
          connection.prepareStatement(
              "INSERT INTO p19_pet_instance("
                  + "pet_serial, character_id, pet_id, level, exp, satiety, max_satiety, "
                  + "evolve_stage, summoned, shape_id, updated_at) "
                  + "VALUES (?, ?, ?, 1, 0, 100, 100, 0, 0, '', ?)")) {
        statement.setLong(1, petSerial);
        statement.setInt(2, characterId);
        statement.setString(3, petId);
        statement.setLong(4, System.currentTimeMillis());
        statement.executeUpdate();
      }
    }
  }

  private static void seedOwnedPets(
      Database database, int characterId, long baseSerial, int count, String prefix)
      throws Exception {
    for (int i = 0; i < count; i++) {
      addOwnedPet(database, characterId, baseSerial + i, prefix + i);
    }
  }

  private static int countGrowthRows(Database database, int characterId) throws Exception {
    try (Connection connection = database.open();
        PreparedStatement statement =
            connection.prepareStatement(
                "SELECT COUNT(*) FROM p12_kripet_growth WHERE character_id = ?")) {
      statement.setInt(1, characterId);
      try (ResultSet rows = statement.executeQuery()) {
        return rows.next() ? rows.getInt(1) : 0;
      }
    }
  }

  private static int countAllEventProgressRows(Database database, int characterId)
      throws Exception {
    try (Connection connection = database.open();
        PreparedStatement statement =
            connection.prepareStatement(
                "SELECT COUNT(*) FROM p12_event_progress WHERE character_id = ?")) {
      statement.setInt(1, characterId);
      try (ResultSet rows = statement.executeQuery()) {
        return rows.next() ? rows.getInt(1) : 0;
      }
    }
  }

  private static void addExpCards(Database database, int characterId, int count) throws Exception {
    addItem(database, characterId, P12KriPetEventService.DEFAULT_EXP_CARD_ITEM_ID, count);
  }

  private static void addItem(Database database, int characterId, String itemId, int count)
      throws Exception {
    try (Connection connection = database.open()) {
      try (PreparedStatement ensureChar =
          connection.prepareStatement(
              "INSERT OR IGNORE INTO game_character(id, name, level, gold, dia) "
                  + "VALUES (?, 'KriPetHero', 60, 0, 0)")) {
        ensureChar.setInt(1, characterId);
        ensureChar.executeUpdate();
      }
      try (PreparedStatement statement =
          connection.prepareStatement(
              "INSERT INTO character_inventory(character_id, item_id, stack_count, equipped) "
                  + "VALUES (?, ?, ?, 0)")) {
        statement.setInt(1, characterId);
        statement.setString(2, itemId);
        statement.setInt(3, count);
        statement.executeUpdate();
      }
    }
  }

  private static int countExpCards(Database database, int characterId) throws Exception {
    return countItem(database, characterId, P12KriPetEventService.DEFAULT_EXP_CARD_ITEM_ID);
  }

  private static int countItem(Database database, int characterId, String itemId) throws Exception {
    try (Connection connection = database.open();
        PreparedStatement statement =
            connection.prepareStatement(
                "SELECT COALESCE(SUM(stack_count), 0) FROM character_inventory "
                    + "WHERE character_id = ? AND item_id = ?")) {
      statement.setInt(1, characterId);
      statement.setString(2, itemId);
      try (ResultSet rows = statement.executeQuery()) {
        return rows.next() ? rows.getInt(1) : 0;
      }
    }
  }

  private static int countEventProgressRows(Database database, int characterId, String eventKey)
      throws Exception {
    try (Connection connection = database.open();
        PreparedStatement statement =
            connection.prepareStatement(
                "SELECT COUNT(*) FROM p12_event_progress "
                    + "WHERE character_id = ? AND event_key = ?")) {
      statement.setInt(1, characterId);
      statement.setString(2, eventKey);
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
        dao.loadEventProgress(
                alice.characterId(),
                "kripet_evolve_reward:serial_" + ALICE_PET1_SERIAL + ":stage_1")
            == 1,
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
          dispatchAndDecode(
              reopened,
              reloginAlice,
              OP_FEED,
              feedBodyWithItem(2, 1, P12KriPetEventService.DEFAULT_EXP_CARD_ITEM_ID));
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
                  + "WHEN NEW.event_key = 'kripet_evolve_reward:serial_"
                  + ALICE_PET2_SERIAL
                  + ":stage_1' "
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
        check(
            countEventProgressRows(
                    reopened, 201, "kripet_evolve_reward:serial_" + ALICE_PET2_SERIAL + ":stage_1")
                == 0,
            "reward row absent after evolve rollback");
      } finally {
        P12WaveRouter.shutdownBatchEngine(reopened);
      }
    }
  }

  private static void verifyExpCardWhitelistAndLegalVariants(
      Database database, P12WaveStateDao dao) throws Exception {
    Session dave = makeSession(203, "KriPetDave");
    seedOwnedPets(database, dave.characterId(), DAVE_BASE_SERIAL, 2, "Pet_Dave_");
    addItem(database, dave.characterId(), "HP_POTION_SMALL", 50);
    addItem(database, dave.characterId(), "MAT_IRON_ORE", 20);
    addItem(database, dave.characterId(), "%KRIPET%EXP%CARD%", 10);
    addItem(database, dave.characterId(), "_KRIPET_EXP_CARD_", 5);

    String[] disallowed = {
      "HP_POTION_SMALL",
      "MAT_IRON_ORE",
      "%KRIPET%EXP%CARD%",
      "EV_KRIPET_EXP_CARD%",
      "_KRIPET_EXP_CARD_",
      "_",
      "KRIPET_CARD_EXP",
      "EV_KRIPET_EXP_CARD' OR '1'='1",
    };
    for (String badItem : disallowed) {
      check(!P12KriPetEventService.isAllowedExpCardItemId(badItem), "whitelist rejects " + badItem);
      Map<String, Object> reply =
          dispatchAndDecode(database, dave, OP_FEED, feedBodyWithItem(1, 1, badItem));
      check(
          asInt(reply, "Result") == P12KriPetEventService.RESULT_INVALID_REQUEST,
          "non-exp-card rejected: " + badItem);
    }
    check(countItem(database, dave.characterId(), "HP_POTION_SMALL") == 50, "potion unchanged");
    check(countItem(database, dave.characterId(), "MAT_IRON_ORE") == 20, "material unchanged");
    check(countItem(database, dave.characterId(), "%KRIPET%EXP%CARD%") == 10, "wildcard item kept");
    check(countItem(database, dave.characterId(), "_KRIPET_EXP_CARD_") == 5, "underscore item kept");
    GrowthState untouched = P12KriPetEventService.loadGrowthState(dao, dave.characterId(), 1);
    check(untouched.stage() == 0 && untouched.exp() == 0, "pet growth untouched on rejected items");

    // Legal explicit, whitespace/case variant, empty/blank fallback, and controlled variant
    addExpCards(database, dave.characterId(), 4);
    addItem(database, dave.characterId(), "EV_KRIPET_SUPER_EXP_CARD", 1);
    Map<String, Object> explicit =
        dispatchAndDecode(
            database, dave, OP_FEED, feedBodyWithItem(1, 1, "EV_KRIPET_EXP_CARD"));
    check(asInt(explicit, "Result") == P12KriPetEventService.RESULT_OK, "explicit card succeeds");
    Map<String, Object> caseTrim =
        dispatchAndDecode(
            database, dave, OP_FEED, feedBodyWithItem(1, 1, "  ev_kripet_exp_card  "));
    check(asInt(caseTrim, "Result") == P12KriPetEventService.RESULT_OK, "trimmed lower succeeds");
    check(asInt(caseTrim, "ResultExp") == 100, "pet 1 reaches 100 exp via explicit cards");
    Map<String, Object> evolve = dispatchAndDecode(database, dave, OP_EVOLVE, evolveBody(1));
    check(asInt(evolve, "Result") == P12KriPetEventService.RESULT_OK, "evolve succeeds after feed");
    Map<String, Object> emptyFallback =
        dispatchAndDecode(database, dave, OP_FEED, feedBodyWithItem(1, 1, ""));
    check(asInt(emptyFallback, "Result") == P12KriPetEventService.RESULT_OK, "empty falls back");
    Map<String, Object> blankFallback =
        dispatchAndDecode(database, dave, OP_FEED, feedBodyWithItem(1, 1, "   "));
    check(asInt(blankFallback, "Result") == P12KriPetEventService.RESULT_OK, "blank falls back");
    Map<String, Object> superCard =
        dispatchAndDecode(
            database, dave, OP_FEED, feedBodyWithItem(1, 1, "EV_KRIPET_SUPER_EXP_CARD"));
    check(asInt(superCard, "Result") == P12KriPetEventService.RESULT_OK, "variant card succeeds");
    check(countExpCards(database, dave.characterId()) == 0, "all default exp cards consumed");
    check(
        countItem(database, dave.characterId(), "EV_KRIPET_SUPER_EXP_CARD") == 0,
        "variant exp card consumed");
    check(countItem(database, dave.characterId(), "HP_POTION_SMALL") == 50, "cheap item untouched");
  }

  private static List<Integer> runConcurrentOpcode(
      Database database, int characterId, int opcode, byte[] body, int threads) throws Exception {
    ExecutorService pool = Executors.newFixedThreadPool(threads);
    CountDownLatch ready = new CountDownLatch(threads);
    CountDownLatch start = new CountDownLatch(1);
    List<Future<Integer>> futures = new ArrayList<>();
    try {
      for (int i = 0; i < threads; i++) {
        int workerId = i;
        futures.add(
            pool.submit(
                () -> {
                  Session session = makeSession(characterId, "KriPetRace-" + workerId);
                  ready.countDown();
                  start.await(5, TimeUnit.SECONDS);
                  Map<String, Object> reply = dispatchAndDecode(database, session, opcode, body);
                  return asInt(reply, "Result");
                }));
      }
      check(ready.await(5, TimeUnit.SECONDS), "concurrent workers ready");
      start.countDown();
      List<Integer> results = new ArrayList<>(threads);
      for (Future<Integer> future : futures) {
        results.add(future.get(10, TimeUnit.SECONDS));
      }
      return results;
    } finally {
      pool.shutdownNow();
    }
  }

  private static void verifyConcurrentLastCardAndRewardDedup(
      Database database, P12WaveStateDao dao) throws Exception {
    int charId = 204;
    int threads = 6;
    seedOwnedPets(database, charId, RACE_BASE_SERIAL, 2, "Pet_Race_");
    addExpCards(database, charId, 1);
    byte[] feedLast = feedBodyWithItem(1, 1, P12KriPetEventService.DEFAULT_EXP_CARD_ITEM_ID);
    List<Integer> feedResults = runConcurrentOpcode(database, charId, OP_FEED, feedLast, threads);
    AtomicInteger feedOk = new AtomicInteger();
    AtomicInteger feedLack = new AtomicInteger();
    for (int code : feedResults) {
      if (code == P12KriPetEventService.RESULT_OK) {
        feedOk.incrementAndGet();
      } else if (code == P12KriPetEventService.RESULT_INSUFFICIENT_EXP_CARD) {
        feedLack.incrementAndGet();
      }
    }
    check(feedOk.get() == 1, "exactly 1 concurrent feed succeeds for last exp card");
    check(feedLack.get() == threads - 1, "remaining concurrent feeds rejected for insufficient card");
    check(countExpCards(database, charId) == 0, "last exp card stock is exactly 0");
    GrowthState afterRace = P12KriPetEventService.loadGrowthState(dao, charId, 1);
    check(afterRace.stage() == 0 && afterRace.exp() == 50, "pet exp incremented exactly once");

    // Fill to 100/100 then race OP_EVOLVE across threads to verify milestone reward dedup
    addExpCards(database, charId, 1);
    Session filler = makeSession(charId, "KriPetRaceFiller");
    Map<String, Object> fill = dispatchAndDecode(database, filler, OP_FEED, feedBody(1, 1));
    check(asInt(fill, "ResultExp") == 100, "race pet reaches 100/100 before concurrent evolve");

    List<Integer> evoResults =
        runConcurrentOpcode(database, charId, OP_EVOLVE, evolveBody(1), threads);
    int evoOk = 0;
    int evoNotFull = 0;
    for (int code : evoResults) {
      if (code == P12KriPetEventService.RESULT_OK) {
        evoOk++;
      } else if (code == P12KriPetEventService.RESULT_EXP_NOT_FULL) {
        evoNotFull++;
      }
    }
    check(evoOk == 1, "exactly 1 concurrent evolve succeeds");
    check(evoNotFull == threads - 1, "remaining concurrent evolves rejected");
    String rewardKey = "kripet_evolve_reward:serial_" + RACE_PET1_SERIAL + ":stage_1";
    check(dao.loadEventProgress(charId, rewardKey) == 1, "milestone reward value stays 1");
    check(countEventProgressRows(database, charId, rewardKey) == 1, "single milestone reward row");
  }

  private static void verifyEventWindowGate(
      Database database, P12WaveStateDao dao, Session alice) throws Exception {
    addExpCards(database, alice.characterId(), 2);
    Map<String, Object> feedInactive = new LinkedHashMap<>();
    P12KriPetEventService.useExpCard(
        dao, alice.characterId(), new Packet(OP_FEED, feedBody(1, 1)), feedInactive);
    check(
        asInt(feedInactive, "Result") == P12KriPetEventService.RESULT_EVENT_INACTIVE,
        "0xF695 rejected when kripet event is inactive");
    check(
        !feedInactive.containsKey(P12StockSaveBridge.STOCK_INVENTORY_SYNC_KEY),
        "inactive 0xF695 must not emit STOCK_INVENTORY_SYNC_KEY");
    check(countExpCards(database, alice.characterId()) == 2, "inactive 0xF695 keeps exp cards");

    Map<String, Object> evolveInactive = new LinkedHashMap<>();
    P12KriPetEventService.evolvePet(
        dao, alice.characterId(), new Packet(OP_EVOLVE, evolveBody(1)), evolveInactive);
    check(
        asInt(evolveInactive, "Result") == P12KriPetEventService.RESULT_EVENT_INACTIVE,
        "0xA5C1 rejected when kripet event is inactive");
    check(
        !evolveInactive.containsKey(P12StockSaveBridge.STOCK_INVENTORY_SYNC_KEY),
        "inactive 0xA5C1 must not emit STOCK_INVENTORY_SYNC_KEY");

    P12EventConfigStore.configureWindow(dao, P12KriPetEventService.EVENT_KEY, false, 0L, 0L);
    Map<String, Object> feedDisabled = dispatchAndDecode(database, alice, OP_FEED, feedBody(1, 1));
    check(
        asInt(feedDisabled, "Result") == P12KriPetEventService.RESULT_EVENT_INACTIVE,
        "explicitly disabled kripet event rejects 0xF695");
    Map<String, Object> evolveDisabled = dispatchAndDecode(database, alice, OP_EVOLVE, evolveBody(1));
    check(
        asInt(evolveDisabled, "Result") == P12KriPetEventService.RESULT_EVENT_INACTIVE,
        "explicitly disabled kripet event rejects 0xA5C1");
    check(countExpCards(database, alice.characterId()) == 2, "disabled event keeps exp cards");

    try (Connection connection = database.open();
        PreparedStatement delete =
            connection.prepareStatement("DELETE FROM character_inventory WHERE character_id = ?")) {
      delete.setInt(1, alice.characterId());
      delete.executeUpdate();
    }
    P12EventConfigStore.configureWindow(dao, P12KriPetEventService.EVENT_KEY, true, 0L, 0L);
  }

  private static void verifyRealEvolutionRewardAndFullBagRollback(Path tempDir) throws Exception {
    Path stockDbPath = tempDir.resolve("kripet-stock-reward.db");
    try (Database database = new Database(stockDbPath.toString())) {
      try {
        seedFullRewardSchema(database, 301);
        P12WaveStateDao dao =
            new P12WaveStateDao(database, P12WaveRouter.batchEngineFor(database));
        P12EventConfigStore.configureWindow(dao, P12KriPetEventService.EVENT_KEY, true, 0L, 0L);

        // 喂养 2 张经验卡至 100/100，校验扣卡后 overrides 含 STOCK_INVENTORY_SYNC_KEY
        Map<String, Object> feedOv = new LinkedHashMap<>();
        P12KriPetEventService.useExpCard(dao, 301, new Packet(OP_FEED, feedBody(1, 2)), feedOv);
        check(asInt(feedOv, "Result") == P12KriPetEventService.RESULT_OK, "stock feed succeeds");
        check(
            feedOv.get(P12StockSaveBridge.STOCK_INVENTORY_SYNC_KEY) instanceof List<?> slots
                && !slots.isEmpty()
                && slots.get(0) instanceof InventorySlotSync,
            "stock 0xF695 writes STOCK_INVENTORY_SYNC_KEY");

        // 0 -> 1 进化发放 1 个 Event_Bind_EnhanceStone，且 overrides 含同步槽位
        Map<String, Object> evo1Ov = new LinkedHashMap<>();
        P12KriPetEventService.evolvePet(dao, 301, new Packet(OP_EVOLVE, evolveBody(1)), evo1Ov);
        check(asInt(evo1Ov, "Result") == P12KriPetEventService.RESULT_OK, "stock evolve 0->1 ok");
        check(
            evo1Ov.get(P12StockSaveBridge.STOCK_INVENTORY_SYNC_KEY) instanceof List<?> evoSlots
                && !evoSlots.isEmpty()
                && evoSlots.get(0) instanceof InventorySlotSync sync
                && sync.acquiredDelta() == P12KriPetEventService.evolutionRewardCountForStage(1),
            "stock 0xA5C1 writes STOCK_INVENTORY_SYNC_KEY with acquiredDelta=1");
        try (Connection conn = database.open()) {
          check(
              RewardInventory.count(conn, 301, P12KriPetEventService.EVOLUTION_REWARD_ITEM_ID) == 1L,
              "stage 1 evolution grants 1 real item via RewardInventory");
        }

        // 1 -> 2 进化需要 2 个（上限为 3，刚好成功，总数 1 + 2 = 3）
        Map<String, Object> feed2Ov = new LinkedHashMap<>();
        P12KriPetEventService.useExpCard(dao, 301, new Packet(OP_FEED, feedBody(1, 5)), feed2Ov);
        check(asInt(feed2Ov, "ResultExp") == 250, "stage 1 filled to 250");
        Map<String, Object> evo2Ov = new LinkedHashMap<>();
        P12KriPetEventService.evolvePet(dao, 301, new Packet(OP_EVOLVE, evolveBody(1)), evo2Ov);
        check(asInt(evo2Ov, "Result") == P12KriPetEventService.RESULT_OK, "stock evolve 1->2 ok");
        try (Connection conn = database.open()) {
          check(
              RewardInventory.count(conn, 301, P12KriPetEventService.EVOLUTION_REWARD_ITEM_ID) == 3L,
              "stage 2 evolution grants 2 real items (total=3)");
        }

        // 2 -> 3 进化发放 3 个，超过 MaxPossessionLimit=3 触发 RewardInventory.Full 整单回滚
        Map<String, Object> feed3Ov = new LinkedHashMap<>();
        P12KriPetEventService.useExpCard(dao, 301, new Packet(OP_FEED, feedBody(1, 10)), feed3Ov);
        check(asInt(feed3Ov, "ResultExp") == 500, "stage 2 filled to 500");
        Map<String, Object> evoFullOv = new LinkedHashMap<>();
        P12KriPetEventService.evolvePet(dao, 301, new Packet(OP_EVOLVE, evolveBody(1)), evoFullOv);
        check(
            asInt(evoFullOv, "Result") == P12KriPetEventService.RESULT_INVENTORY_FULL,
            "full bag 0xA5C1 rejected with RESULT_INVENTORY_FULL");
        check(
            !evoFullOv.containsKey(P12StockSaveBridge.STOCK_INVENTORY_SYNC_KEY),
            "full bag 0xA5C1 must not emit STOCK_INVENTORY_SYNC_KEY");
        GrowthState rolledBack = P12KriPetEventService.loadGrowthState(dao, 301, 1);
        check(
            rolledBack.stage() == 2 && rolledBack.exp() == 500 && rolledBack.maxExp() == 500,
            "full bag 0xA5C1 rolls back stage transition");
        check(
            countEventProgressRows(
                    database, 301, "kripet_evolve_reward:serial_" + STOCK_PET1_SERIAL + ":stage_3")
                == 0,
            "full bag 0xA5C1 rolls back p12_event_progress row");
        try (Connection conn = database.open()) {
          check(
              RewardInventory.count(conn, 301, P12KriPetEventService.EVOLUTION_REWARD_ITEM_ID) == 3L,
              "full bag 0xA5C1 leaves inventory count unchanged");
        }
      } finally {
        P12WaveRouter.shutdownBatchEngine(database);
      }
    } finally {
      Files.deleteIfExists(stockDbPath);
      Files.deleteIfExists(Path.of(stockDbPath + "-wal"));
      Files.deleteIfExists(Path.of(stockDbPath + "-shm"));
    }
  }

  private static void verifySlotExpireAndExpeditionHardening(Path tempDir) throws Exception {
    Path hardenedDbPath = tempDir.resolve("kripet-hardened.db");
    try (Database database = new Database(hardenedDbPath.toString())) {
      try {
        try (Connection connection = database.open();
            Statement statement = connection.createStatement()) {
          statement.execute(
              "CREATE TABLE IF NOT EXISTS character_inventory ("
                  + "id INTEGER PRIMARY KEY AUTOINCREMENT,"
                  + "character_id INTEGER NOT NULL,"
                  + "slot_index INTEGER NOT NULL DEFAULT 0,"
                  + "item_id TEXT NOT NULL,"
                  + "stack_count INTEGER NOT NULL,"
                  + "equipped INTEGER NOT NULL DEFAULT 0,"
                  + "expire_time TEXT)");
          statement.execute(
              "CREATE TABLE IF NOT EXISTS p9_explore_pet_binding ("
                  + "owner INTEGER NOT NULL,"
                  + "slot INTEGER NOT NULL,"
                  + "pet_id TEXT NOT NULL,"
                  + "pet_serial INTEGER NOT NULL,"
                  + "repeat_count INTEGER NOT NULL DEFAULT 0,"
                  + "PRIMARY KEY(owner, slot))");
          PetAndServantLifecycleService.ensureSchema(connection);
        }
        Session eve = makeSession(205, "KriPetEve");
        seedOwnedPets(database, eve.characterId(), EVE_BASE_SERIAL, 3, "Pet_Kri_");
        P12WaveStateDao dao =
            new P12WaveStateDao(database, P12WaveRouter.batchEngineFor(database));
        P12EventConfigStore.configureWindow(dao, P12KriPetEventService.EVENT_KEY, true, 0L, 0L);

        // Seed only invalid stacks: expired, negative slot, expired+negative slot, and equipped
        try (Connection connection = database.open();
            PreparedStatement ps =
                connection.prepareStatement(
                    "INSERT INTO character_inventory"
                        + "(character_id, slot_index, item_id, stack_count, equipped, expire_time) "
                        + "VALUES (?, ?, ?, ?, ?, ?)")) {
          // 1) Expired card in normal slot
          ps.setInt(1, eve.characterId());
          ps.setInt(2, 0);
          ps.setString(3, P12KriPetEventService.DEFAULT_EXP_CARD_ITEM_ID);
          ps.setInt(4, 5);
          ps.setInt(5, 0);
          ps.setString(6, "2020-01-01 00:00:00");
          ps.executeUpdate();
          // 2) Negative slot card (permanent)
          ps.setInt(2, -1);
          ps.setInt(4, 5);
          ps.setInt(5, 0);
          ps.setString(6, null);
          ps.executeUpdate();
          // 3) Expired + negative slot card (V1_EXPIRED_NEG_SLOT_KRIPET_FEED)
          ps.setInt(2, -2);
          ps.setInt(4, 5);
          ps.setInt(5, 0);
          ps.setString(6, "2020-01-01 00:00:00");
          ps.executeUpdate();
          // 4) Equipped card in normal slot
          ps.setInt(2, 1);
          ps.setInt(4, 5);
          ps.setInt(5, 1);
          ps.setString(6, null);
          ps.executeUpdate();
        }

        Map<String, Object> rejectInvalid =
            dispatchAndDecode(database, eve, OP_FEED, feedBody(1, 1));
        check(
            asInt(rejectInvalid, "Result") == P12KriPetEventService.RESULT_INSUFFICIENT_EXP_CARD,
            "expired/neg-slot/equipped kripet exp cards rejected");
        check(asInt(rejectInvalid, "ResultExp") == 0, "exp gain is 0 on invalid cards");
        check(countExpCards(database, eve.characterId()) == 20, "invalid stacks untouched");

        // Add valid stacks: NULL, empty string, and future expire_time
        try (Connection connection = database.open();
            PreparedStatement ps =
                connection.prepareStatement(
                    "INSERT INTO character_inventory"
                        + "(character_id, slot_index, item_id, stack_count, equipped, expire_time) "
                        + "VALUES (?, ?, ?, ?, 0, ?)")) {
          ps.setInt(1, eve.characterId());
          ps.setInt(2, 2);
          ps.setString(3, P12KriPetEventService.DEFAULT_EXP_CARD_ITEM_ID);
          ps.setInt(4, 1);
          ps.setString(5, null);
          ps.executeUpdate();
          ps.setInt(2, 3);
          ps.setInt(4, 1);
          ps.setString(5, "");
          ps.executeUpdate();
          ps.setInt(2, 4);
          ps.setInt(4, 1);
          ps.setString(5, "2099-12-31 23:59:59");
          ps.executeUpdate();
        }

        Map<String, Object> feedNullAndEmpty =
            dispatchAndDecode(database, eve, OP_FEED, feedBody(1, 2));
        check(
            asInt(feedNullAndEmpty, "Result") == P12KriPetEventService.RESULT_OK,
            "valid NULL/empty expire_time kripet exp cards succeed");
        check(asInt(feedNullAndEmpty, "ResultExp") == 100, "pet 1 reaches 100 exp");
        check(countExpCards(database, eve.characterId()) == 21, "only 2 valid cards consumed");

        // Bind pet 1 to expedition -> both feed (pet 2 unaffected) and evolve (pet 1) must reject
        try (Connection connection = database.open();
            PreparedStatement ps =
                connection.prepareStatement(
                    "INSERT INTO p9_explore_pet_binding(owner, slot, pet_id, pet_serial, repeat_count) "
                        + "VALUES (?, 0, 'Pet_Kri_1', ?, 0)")) {
          ps.setInt(1, eve.characterId());
          ps.setLong(2, EVE_PET1_SERIAL);
          ps.executeUpdate();
        }
        Map<String, Object> evolveOnExpedition =
            dispatchAndDecode(database, eve, OP_EVOLVE, evolveBody(1));
        check(
            asInt(evolveOnExpedition, "Result") == P12KriPetEventService.RESULT_PET_ON_EXPEDITION,
            "evolve rejected while pet on expedition");
        Map<String, Object> feedOnExpedition =
            dispatchAndDecode(database, eve, OP_FEED, feedBody(1, 1));
        check(
            asInt(feedOnExpedition, "Result") == P12KriPetEventService.RESULT_PET_ON_EXPEDITION,
            "feed rejected while pet on expedition");
        // Pet 2 is not on expedition -> future expire_time card succeeds
        Map<String, Object> feedFuture =
            dispatchAndDecode(database, eve, OP_FEED, feedBody(2, 1));
        check(
            asInt(feedFuture, "Result") == P12KriPetEventService.RESULT_OK,
            "valid future expire_time kripet exp card succeeds");
        check(asInt(feedFuture, "ResultExp") == 50, "pet 2 reaches 50 exp");
        check(countExpCards(database, eve.characterId()) == 20, "invalid stacks still untouched");
      } finally {
        P12WaveRouter.shutdownBatchEngine(database);
      }
    } finally {
      Files.deleteIfExists(hardenedDbPath);
      Files.deleteIfExists(Path.of(hardenedDbPath + "-wal"));
      Files.deleteIfExists(Path.of(hardenedDbPath + "-shm"));
    }
  }

  private static void seedFullRewardSchema(Database database, int characterId) throws Exception {
    try (Connection conn = database.open();
        Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE game_character("
              + "id INTEGER PRIMARY KEY, name TEXT NOT NULL, level INTEGER NOT NULL DEFAULT 60, "
              + "gold INTEGER NOT NULL DEFAULT 0, dia INTEGER NOT NULL DEFAULT 0)");
      st.execute("INSERT INTO game_character(id, name, level, gold, dia) VALUES (" + characterId + ", 'PetHero', 60, 0, 0)");
      st.execute(
          "CREATE TABLE character_inventory("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, "
              + "slot_key INTEGER NOT NULL DEFAULT 0, slot_index INTEGER NOT NULL, "
              + "item_serial INTEGER NOT NULL DEFAULT 0, item_serial_hi INTEGER NOT NULL DEFAULT 0, "
              + "tab INTEGER NOT NULL, item_row_id INTEGER NOT NULL, "
              + "item_id TEXT NOT NULL, stack_count INTEGER NOT NULL, equipped INTEGER NOT NULL DEFAULT 0, "
              + "enhance_level INTEGER NOT NULL DEFAULT 0, durability REAL NOT NULL DEFAULT 100, "
              + "grade TEXT NOT NULL DEFAULT 'NORMAL', option_choice TEXT NOT NULL DEFAULT '')");
      st.execute(
          "CREATE TABLE character_inventory_expansion("
              + "character_id INTEGER PRIMARY KEY, paid_expand_level INTEGER NOT NULL DEFAULT 0)");
      st.execute(
          "CREATE TABLE InventoryExtendLevelInfo("
              + "src_file TEXT, ExpandLevel INTEGER, SlotSize INTEGER, CashInventoryNumber INTEGER)");
      st.execute("INSERT INTO InventoryExtendLevelInfo VALUES ('GeneralInfo_CN.xml', 1, 24, 0)");
      st.execute(
          "CREATE TABLE inventory_tab_map("
              + "code TEXT PRIMARY KEY, tab_value INTEGER NOT NULL, scope TEXT NOT NULL)");
      st.execute("INSERT INTO inventory_tab_map VALUES ('MATERIAL', 2, 'ROLE')");
      st.execute(
          "CREATE TABLE ItemInfo("
              + "row_id INTEGER PRIMARY KEY, Id TEXT NOT NULL, InventoryTab TEXT NOT NULL, "
              + "MaxStackCount INTEGER NOT NULL, MaxPossessionLimit INTEGER NOT NULL, "
              + "Grade TEXT NOT NULL, EquipInfo_MaxDurability REAL NOT NULL)");
      st.execute(
          "INSERT INTO ItemInfo VALUES (101, '"
              + P12KriPetEventService.EVOLUTION_REWARD_ITEM_ID
              + "', 'MATERIAL', 99, 3, 'RARE', 100.0)");
      st.execute(
          "INSERT INTO character_inventory(character_id, slot_key, slot_index, item_serial, tab, "
              + "item_row_id, item_id, stack_count, equipped) VALUES ("
              + characterId
              + ", 100, 0, 1, 2, 201, '"
              + P12KriPetEventService.DEFAULT_EXP_CARD_ITEM_ID
              + "', 30, 0)");
      PetAndServantLifecycleService.ensureSchema(conn);
    }
    seedOwnedPets(database, characterId, STOCK_BASE_SERIAL, 2, "Pet_Stock_");
  }

  private static void verifyOwnershipExpeditionLockAndSerialRewardDedup(Path tempDir)
      throws Exception {
    Path guardDbPath = tempDir.resolve("kripet-ownership-guard.db");
    try (Database database = new Database(guardDbPath.toString())) {
      try {
        seedInventoryTable(database);
        try (Connection conn = database.open();
            Statement st = conn.createStatement()) {
          st.execute(
              "CREATE TABLE IF NOT EXISTS p9_explore_pet_binding ("
                  + "owner INTEGER NOT NULL,"
                  + "slot INTEGER NOT NULL,"
                  + "pet_id TEXT NOT NULL,"
                  + "pet_serial INTEGER NOT NULL,"
                  + "repeat_count INTEGER NOT NULL DEFAULT 0,"
                  + "PRIMARY KEY(owner, slot))");
        }
        P12WaveStateDao dao =
            new P12WaveStateDao(database, P12WaveRouter.batchEngineFor(database));
        P12EventConfigStore.configureWindow(dao, P12KriPetEventService.EVENT_KEY, true, 0L, 0L);

        // 1) Zero-pet character must be rejected across all indices with zero side effects
        Session zeroPet = makeSession(401, "KriPetZero");
        addExpCards(database, zeroPet.characterId(), 10);
        for (int idx : new int[] {0, 1, P12KriPetEventService.MAX_PET_INDEX}) {
          Map<String, Object> feedReject =
              dispatchAndDecode(database, zeroPet, OP_FEED, feedBody(idx, 1));
          check(
              asInt(feedReject, "Result") == P12KriPetEventService.RESULT_INVALID_REQUEST,
              "zero-pet 0xF695 rejected for petIndex=" + idx);
          Map<String, Object> evolveReject =
              dispatchAndDecode(database, zeroPet, OP_EVOLVE, evolveBody(idx));
          check(
              asInt(evolveReject, "Result") == P12KriPetEventService.RESULT_INVALID_REQUEST,
              "zero-pet 0xA5C1 rejected for petIndex=" + idx);
        }
        check(countExpCards(database, zeroPet.characterId()) == 10, "zero-pet exp cards intact");
        check(countGrowthRows(database, zeroPet.characterId()) == 0, "zero-pet growth table empty");
        check(
            countAllEventProgressRows(database, zeroPet.characterId()) == 0,
            "zero-pet progress table empty");
        try (Connection conn = database.open()) {
          check(
              RewardInventory.count(
                      conn, zeroPet.characterId(), P12KriPetEventService.EVOLUTION_REWARD_ITEM_ID)
                  == 0L,
              "zero-pet receives 0 evolution rewards");
        }

        // 2) Single owned pet: out-of-bounds index rejected; 64-bit pet_serial expedition blocks
        Session owner = makeSession(402, "KriPetOwner");
        long serial0 = 9_000_000_001L;
        long serial1 = 9_000_000_002L;
        addOwnedPet(database, owner.characterId(), serial0, "Pet_Lock_0");
        addExpCards(database, owner.characterId(), 10);

        Map<String, Object> oobFeed = dispatchAndDecode(database, owner, OP_FEED, feedBody(1, 1));
        check(
            asInt(oobFeed, "Result") == P12KriPetEventService.RESULT_INVALID_REQUEST,
            "out-of-bounds petIndex=1 rejected on 0xF695");
        Map<String, Object> oobEvolve =
            dispatchAndDecode(database, owner, OP_EVOLVE, evolveBody(1));
        check(
            asInt(oobEvolve, "Result") == P12KriPetEventService.RESULT_INVALID_REQUEST,
            "out-of-bounds petIndex=1 rejected on 0xA5C1");
        check(countExpCards(database, owner.characterId()) == 10, "oob reject keeps exp cards");

        addOwnedPet(database, owner.characterId(), serial1, "Pet_Lock_1");
        Map<String, Object> fill0 = dispatchAndDecode(database, owner, OP_FEED, feedBody(0, 2));
        check(asInt(fill0, "Result") == P12KriPetEventService.RESULT_OK, "owned petIndex=0 fed");
        check(asInt(fill0, "ResultExp") == 100, "owned petIndex=0 reaches 100/100");

        try (Connection conn = database.open();
            PreparedStatement ps =
                conn.prepareStatement(
                    "INSERT INTO p9_explore_pet_binding(owner, slot, pet_id, pet_serial, repeat_count) "
                        + "VALUES (?, 0, 'Pet_Lock_0', ?, 0)")) {
          ps.setInt(1, owner.characterId());
          ps.setLong(2, serial0);
          ps.executeUpdate();
        }
        Map<String, Object> feedLocked =
            dispatchAndDecode(database, owner, OP_FEED, feedBody(0, 1));
        check(
            asInt(feedLocked, "Result") == P12KriPetEventService.RESULT_PET_ON_EXPEDITION,
            "64-bit pet_serial expedition blocks 0xF695 on petIndex=0");
        Map<String, Object> evolveLocked =
            dispatchAndDecode(database, owner, OP_EVOLVE, evolveBody(0));
        check(
            asInt(evolveLocked, "Result") == P12KriPetEventService.RESULT_PET_ON_EXPEDITION,
            "64-bit pet_serial expedition blocks 0xA5C1 on petIndex=0");
        Map<String, Object> siblingFeed =
            dispatchAndDecode(database, owner, OP_FEED, feedBody(1, 1));
        check(
            asInt(siblingFeed, "Result") == P12KriPetEventService.RESULT_OK,
            "idle sibling petIndex=1 unaffected by petIndex=0 expedition");

        // 3) Release expedition, evolve serial0 once, then shift serial0 to petIndex=1: no dup reward
        try (Connection conn = database.open();
            PreparedStatement ps =
                conn.prepareStatement("DELETE FROM p9_explore_pet_binding WHERE owner = ?")) {
          ps.setInt(1, owner.characterId());
          ps.executeUpdate();
        }
        Map<String, Object> evolveFirst =
            dispatchAndDecode(database, owner, OP_EVOLVE, evolveBody(0));
        check(
            asInt(evolveFirst, "Result") == P12KriPetEventService.RESULT_OK,
            "petIndex=0 evolves 0->1 after expedition ends");
        String canonicalKey = "kripet_evolve_reward:serial_" + serial0 + ":stage_1";
        check(
            countEventProgressRows(database, owner.characterId(), canonicalKey) == 1,
            "canonical serial reward key recorded once");
        try (Connection conn = database.open()) {
          check(
              RewardInventory.count(
                      conn, owner.characterId(), P12KriPetEventService.EVOLUTION_REWARD_ITEM_ID)
                  == 1L,
              "first stage 1 evolution grants 1 Event_Bind_EnhanceStone");
        }

        // Insert a pet with smaller serial so serial0 shifts from petIndex=0 -> petIndex=1
        addOwnedPet(database, owner.characterId(), serial0 - 2L, "Pet_Lock_Earlier");
        Map<String, Object> fillShifted =
            dispatchAndDecode(database, owner, OP_FEED, feedBody(1, 1));
        check(asInt(fillShifted, "ResultExp") == 100, "shifted petIndex=1 reaches 100/100");
        Map<String, Object> evolveShifted =
            dispatchAndDecode(database, owner, OP_EVOLVE, evolveBody(1));
        check(
            asInt(evolveShifted, "Result") == P12KriPetEventService.RESULT_OK,
            "shifted petIndex=1 evolves without error");
        check(
            countEventProgressRows(database, owner.characterId(), canonicalKey) == 1,
            "canonical serial reward row stays unique after slot shift");
        try (Connection conn = database.open()) {
          check(
              RewardInventory.count(
                      conn, owner.characterId(), P12KriPetEventService.EVOLUTION_REWARD_ITEM_ID)
                  == 1L,
              "same pet does not receive duplicate Event_Bind_EnhanceStone after slot shift");
        }
      } finally {
        P12WaveRouter.shutdownBatchEngine(database);
      }
    } finally {
      Files.deleteIfExists(guardDbPath);
      Files.deleteIfExists(Path.of(guardDbPath + "-wal"));
      Files.deleteIfExists(Path.of(guardDbPath + "-shm"));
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
          seedOwnedPets(database, alice.characterId(), ALICE_BASE_SERIAL, 3, "Pet_Alice_");
          verifyMalformedInputs(database, alice);
          P12WaveStateDao dao =
              new P12WaveStateDao(database, P12WaveRouter.batchEngineFor(database));
          verifyEventWindowGate(database, dao, alice);
          verifyFeedIsolationAndCapping(database, dao, alice, bob);
          verifyEvolutionCurveAndMaxStage(database, dao, alice);
          verifyExpCardWhitelistAndLegalVariants(database, dao);
          verifyConcurrentLastCardAndRewardDedup(database, dao);
          SqliteWriteBatchEngine engine = P12WaveRouter.batchEngineFor(database);
          check(engine != null && engine.errors() == 0L, "0 WAL errors across normal and reject paths");
        } finally {
          P12WaveRouter.shutdownBatchEngine(database);
        }
      }
      verifyReloginAndRollback(dbPath);
      verifyRealEvolutionRewardAndFullBagRollback(tempDir);
      verifySlotExpireAndExpeditionHardening(tempDir);
      verifyOwnershipExpeditionLockAndSerialRewardDedup(tempDir);
      System.out.println("{\"p12KriPetAssertions\":" + assertions.get() + ",\"status\":\"PASS\"}");
    } finally {
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(Path.of(dbPath + "-wal"));
      Files.deleteIfExists(Path.of(dbPath + "-shm"));
      Files.deleteIfExists(tempDir);
    }
  }
}
