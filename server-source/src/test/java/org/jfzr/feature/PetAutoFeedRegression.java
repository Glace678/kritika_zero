/* 【模块职责】端到端回归与对抗验证 PetFoodSelection、0xC452 协议桥接与 PetAndServantLifecycleService 自动喂食闭环。
 * 【上游入口与下游输出】通过 P12InventoryTransformService/P12PetTransformBridge 与 PetAndServantLifecycleService 读写独立临时 SQLite 库。
 * 【线程模型与不变量】所有测试在隔离临时库执行；0 字节空包/截断/非零尾字节/异主/非口粮一律拒绝，口粮耗尽不透支不抛未捕获异常。
 * 【安全修改指南（供人类与轻量 AI 阅读）】仅使用临时 SQLite 文件，与 ZenithLedgerRegression、PetAndServantLifecycleRegression 联合回归。
 */

package org.jfzr.feature;

import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.economy.zenith.PetFoodSelection;
import org.jfzr.feature.P12StockSaveBridge.InventorySlotSync;
import org.jfzr.feature.PetAndServantLifecycleService.AutoFeedResult;
import org.jfzr.feature.PetAndServantLifecycleService.AutoFeedStatus;
import org.jfzr.feature.PetAndServantLifecycleService.AutoFeedTickResult;
import org.jfzr.feature.PetAndServantLifecycleService.EvolveRule;
import org.jfzr.feature.PetAndServantLifecycleService.LifecycleRules;
import org.jfzr.feature.PetAndServantLifecycleService.PetInstance;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;

public final class PetAutoFeedRegression {
  private static final int CHAR_ALICE = 1;
  private static final int CHAR_BOB = 2;
  private static final long PET_SERIAL = 910001L;
  private static final String FOOD_ID = "Pet_Consume_Food";
  private static final String BLADE_ID = "Blade";
  private static final int[] CHECKSUM_TABLE = buildChecksumTable();

  private PetAutoFeedRegression() {}

  public static void main(String[] args) throws Exception {
    Path dbFile = Files.createTempFile("p19-pet-autofeed-", ".db");
    try {
      runAll(dbFile);
    } finally {
      Files.deleteIfExists(dbFile);
      Files.deleteIfExists(Path.of(dbFile + "-wal"));
      Files.deleteIfExists(Path.of(dbFile + "-shm"));
    }
  }

  private static void runAll(Path dbFile) throws Exception {
    Clock clock = Clock.fixed(Instant.ofEpochSecond(1_760_000_000L), ZoneOffset.UTC);
    LifecycleRules rules =
        new LifecycleRules(
            5,
            List.of(100L, 200L, 300L, 400L),
            100,
            60,
            1,
            Map.of(1, new EvolveRule(1, 2, "Pet_Evolve_Stone_T1", 1)),
            40);

    try (Database db = new Database(dbFile.toString(), SoloBalance.VANILLA)) {
      bootstrapTables(db);
      P12WaveStateDao stateDao = new P12WaveStateDao(db);
      PetAndServantLifecycleService service = new PetAndServantLifecycleService(db, rules, clock, (c, cid, s, ser) -> false);
      PetAndServantLifecycleService.ensureSchema(db);

      Session alice = testSession(CHAR_ALICE, "Alice");
      Session bob = testSession(CHAR_BOB, "Bob");

      // 1. Seed inventory: Alice owns 2 Pet_Consume_Food + 1 Blade; Bob owns nothing
      insertItem(db, CHAR_ALICE, 0, FOOD_ID, 5, 2, 9);
      insertItem(db, CHAR_ALICE, 1, BLADE_ID, 3, 1, 0);

      // 2. Adversarial 0xC452 wire tests: empty, truncated, non-zero tail, wrong owner, wrong category
      assertDispatch(stateDao, alice, new byte[0], 1, "", "0-byte empty packet rejected");
      assertDispatch(stateDao, alice, new byte[] {0x00}, 1, "", "1-byte truncated packet rejected");
      assertDispatch(stateDao, alice, new byte[] {0x00, 0x00, 0x00}, 1, "", "3-byte truncated packet rejected");
      assertDispatch(stateDao, alice, new byte[] {0x00, 0x00, 0x01, 0x00}, 1, "", "4-byte non-zero tail rejected");
      assertDispatch(stateDao, alice, new byte[] {0x01, 0x00, 0x41, 0x00}, 1, "", "4-byte non-zero wide char rejected");
      assertDispatch(stateDao, alice, new byte[] {0x02, 0x00, 0x00, 0x00}, 1, "", "4-byte truncated len=2 rejected");

      byte[] validFood = RoleListBuilder.wstr(FOOD_ID);
      byte[] extraByte = Arrays.copyOf(validFood, validFood.length + 2);
      assertDispatch(stateDao, alice, extraByte, 1, "", "trailing extra bytes rejected");
      byte[] badTerm = Arrays.copyOf(validFood, validFood.length);
      badTerm[badTerm.length - 2] = 0x20;
      assertDispatch(stateDao, alice, badTerm, 1, "", "non-zero terminator rejected");

      assertDispatch(stateDao, bob, validFood, 1, "", "wrong owner rejected");
      assertDispatch(stateDao, alice, RoleListBuilder.wstr(BLADE_ID), 1, "", "non-food item rejected");
      require(PetFoodSelection.loadSelectedFood(stateDao, CHAR_ALICE).isEmpty(), "no food configured after rejections");

      // 3. Hatch & summon pet, verify NOT_CONFIGURED before setting auto food
      service.hatchOrAdoptPet(CHAR_ALICE, PET_SERIAL, "Pet_Wolf_Auto");
      service.setSummoned(CHAR_ALICE, PET_SERIAL, true);
      AutoFeedResult unconfigured = service.tryAutoFeedSummonedPet(CHAR_ALICE, 30, 50L);
      require(unconfigured.status() == AutoFeedStatus.NOT_CONFIGURED, "not configured before 0xC452");

      // 4. Valid 0xC452 set -> persisted & readable via loadSelectedFood
      assertDispatch(stateDao, alice, validFood, 0, FOOD_ID, "valid owned food accepted");
      require(
          Optional.of(FOOD_ID).equals(PetFoodSelection.loadSelectedFood(stateDao, CHAR_ALICE)),
          "loadSelectedFood returns persisted food");

      // 5. Above threshold (60 >= 40) and exact threshold (40 >= 40) do NOT feed
      AutoFeedResult above = service.tryAutoFeedSummonedPet(CHAR_ALICE, 30, 50L);
      require(above.status() == AutoFeedStatus.ABOVE_THRESHOLD, "60 satiety above 40% threshold");
      require(countItem(db, CHAR_ALICE, FOOD_ID) == 2, "inventory untouched when above threshold");

      service.consumeSatiety(CHAR_ALICE, PET_SERIAL, 20); // 60 -> 40
      AutoFeedResult atThreshold = service.tryAutoFeedSummonedPet(CHAR_ALICE, 30, 50L);
      require(atThreshold.status() == AutoFeedStatus.ABOVE_THRESHOLD, "40 satiety at threshold does not feed");

      // 6. Below threshold (39 < 40) triggers auto-feed, deducts 1 food, restores satiety + exp
      service.consumeSatiety(CHAR_ALICE, PET_SERIAL, 1); // 40 -> 39
      AutoFeedResult fed1 = service.tryAutoFeedSummonedPet(CHAR_ALICE, 30, 50L);
      require(fed1.status() == AutoFeedStatus.FED, "auto-feed triggered below threshold");
      require(fed1.pet().orElseThrow().satiety() == 69, "satiety restored 39 + 30 = 69");
      require(fed1.pet().orElseThrow().exp() == 50L, "exp gained from auto-feed");
      require(countItem(db, CHAR_ALICE, FOOD_ID) == 1, "1 food deducted");

      // 7. Trigger second auto-feed via tryAutoFeedSummonedPetInTx (uses last food unit -> 0 remaining)
      service.consumeSatiety(CHAR_ALICE, PET_SERIAL, 44); // 69 -> 25
      try (Connection conn = db.open();
          WriteTxn tx = WriteTxn.withFiveSecondWait(conn)) {
        AutoFeedResult fed2 = service.tryAutoFeedSummonedPetInTx(conn, CHAR_ALICE, null, 30, 20L);
        tx.commit();
        require(fed2.status() == AutoFeedStatus.FED, "in-tx auto-feed succeeded with last food");
        require(fed2.pet().orElseThrow().satiety() == 55, "satiety restored 25 + 30 = 55");
      }
      require(countItem(db, CHAR_ALICE, FOOD_ID) == 0, "food stack exhausted to 0");

      // 8. Exhausted food: satiety drops to 20 -> returns INSUFFICIENT_FOOD, no negative stack, no exception
      service.consumeSatiety(CHAR_ALICE, PET_SERIAL, 35); // 55 -> 20
      AutoFeedResult exhausted = service.tryAutoFeedSummonedPet(CHAR_ALICE, 30, 10L);
      require(exhausted.status() == AutoFeedStatus.INSUFFICIENT_FOOD, "exhausted food returns INSUFFICIENT_FOOD");
      require(countItem(db, CHAR_ALICE, FOOD_ID) == 0, "no negative food stack");
      require(service.getActivePet(CHAR_ALICE).orElseThrow().satiety() == 20, "pet satiety intact when out of food");

      // 9. Restock food and test controlled disable via 0xC452 (both len=0+i16(0) and wstr(""))
      insertItem(db, CHAR_ALICE, 0, FOOD_ID, 5, 2, 9);
      byte[] explicitZeroLenClose = new byte[] {0x00, 0x00, 0x00, 0x00};
      assertDispatch(stateDao, alice, explicitZeroLenClose, 0, "", "len=0+i16(0) close frame accepted");
      require(PetFoodSelection.loadSelectedFood(stateDao, CHAR_ALICE).isEmpty(), "auto_pet_food cleared");
      AutoFeedResult afterDisable = service.tryAutoFeedSummonedPet(CHAR_ALICE, 30, 10L);
      require(afterDisable.status() == AutoFeedStatus.NOT_CONFIGURED, "auto-feed stops after controlled disable");
      require(countItem(db, CHAR_ALICE, FOOD_ID) == 2, "restocked food untouched after disable");

      // Also verify RoleListBuilder.wstr("") close frame
      assertDispatch(stateDao, alice, validFood, 0, FOOD_ID, "re-select food before wstr('') close");
      assertDispatch(stateDao, alice, RoleListBuilder.wstr(""), 0, "", "wstr('') close frame accepted");
      require(PetFoodSelection.loadSelectedFood(stateDao, CHAR_ALICE).isEmpty(), "wstr('') cleared auto_pet_food");

      // 9b. Online EmbeddedChannel + NativeRequestEnvelope gate & positive round-trip
      verifyOnlineAutoFeedGate(stateDao, validFood);

      // 10. Re-enable via 0xC452, auto-feed once (satiety 20 -> 50, inventory 2 -> 1), then reopen DB
      assertDispatch(stateDao, alice, validFood, 0, FOOD_ID, "re-select food for relogin check");
      AutoFeedResult fedBeforeRelogin = service.tryAutoFeedSummonedPet(CHAR_ALICE, 30, 0L);
      require(fedBeforeRelogin.status() == AutoFeedStatus.FED, "fed before relogin");
      require(fedBeforeRelogin.pet().orElseThrow().satiety() == 50, "satiety 50 before relogin");
      require(countItem(db, CHAR_ALICE, FOOD_ID) == 1, "1 food left before relogin");
    }

    // 11. Simulate relogin by reopening SQLite file from disk
    try (Database reopened = new Database(dbFile.toString(), SoloBalance.VANILLA)) {
      P12WaveStateDao reopenedDao = new P12WaveStateDao(reopened);
      PetAndServantLifecycleService reopenedService =
          new PetAndServantLifecycleService(reopened, rules);
      require(
          Optional.of(FOOD_ID).equals(PetFoodSelection.loadSelectedFood(reopenedDao, CHAR_ALICE)),
          "relogin reads back auto_pet_food consistently");
      PetInstance active = reopenedService.getActivePet(CHAR_ALICE).orElseThrow();
      require(active.satiety() == 50, "relogin reads back pet satiety consistently");
      require(countItem(reopened, CHAR_ALICE, FOOD_ID) == 1, "relogin reads back food stack consistently");
    }

    verifyCombinedTickEntry(rules);

    System.out.println(
        "PetAutoFeedRegression PASS: PetFoodSelection CRUD, 0xC452 wire/close contracts, "
            + "auto-feed threshold/exhaustion/disable, combined tick, and relogin consistency verified");
  }

  private static void verifyCombinedTickEntry(LifecycleRules rules) throws Exception {
    Path tickDb = Files.createTempFile("p19-pet-autofeed-tick-", ".db");
    P12PetTransformBridge.setRulesForTest(rules);
    try (Database db = new Database(tickDb.toString(), SoloBalance.VANILLA)) {
      bootstrapTables(db);
      P12WaveStateDao stateDao = new P12WaveStateDao(db);
      PetAndServantLifecycleService service = new PetAndServantLifecycleService(db, rules);
      PetAndServantLifecycleService.ensureSchema(db);
      Session alice = testSession(CHAR_ALICE, "Alice");

      // Expired food in slot 0, negative-slot food in slot -1, valid food in slot 2 (tab=9, count=1)
      insertItemWithExpire(db, CHAR_ALICE, 0, FOOD_ID, 5, 5, 9, "2000-01-01 00:00:00");
      insertItemWithExpire(db, CHAR_ALICE, -1, FOOD_ID, 5, 5, 9, "");
      insertItemWithExpire(db, CHAR_ALICE, 2, FOOD_ID, 5, 1, 9, "");

      service.hatchOrAdoptPet(CHAR_ALICE, PET_SERIAL, "Pet_Wolf_Tick");
      service.setSummoned(CHAR_ALICE, PET_SERIAL, true);
      assertDispatch(stateDao, alice, RoleListBuilder.wstr(FOOD_ID), 0, FOOD_ID, "tick select food");

      // 1. Above threshold: 60 -> 45 (>= 40%)
      AutoFeedTickResult above =
          P12PetTransformBridge.tickSummonedPetSatietyAndAutoFeed(stateDao, CHAR_ALICE, 15);
      require(above.autoFeed().status() == AutoFeedStatus.ABOVE_THRESHOLD, "tick above threshold");
      require(above.autoFeed().pet().orElseThrow().satiety() == 45, "tick deducted 60 -> 45");
      require(above.syncedSlots().isEmpty(), "no synced slots above threshold");

      // 2. Below threshold: 45 -> 35 (< 40%) -> consumes valid slot 2, skips expired/negative slots -> 35 + 30 = 65
      AutoFeedTickResult fed =
          P12PetTransformBridge.tickSummonedPetSatietyAndAutoFeed(stateDao, CHAR_ALICE, 10);
      require(fed.autoFeed().status() == AutoFeedStatus.FED, "tick auto-fed below threshold");
      require(fed.autoFeed().pet().orElseThrow().satiety() == 65, "tick restored 35 + 30 = 65");
      require(
          fed.syncedSlots().equals(List.of(new InventorySlotSync(9, 2, 0))),
          "tick synced exact valid food slot (tab=9, slot=2)");

      // 3. Idempotent re-tick with 0 loss does not double-feed
      AutoFeedTickResult idempotent =
          P12PetTransformBridge.tickSummonedPetSatietyAndAutoFeed(stateDao, CHAR_ALICE, 0);
      require(idempotent.autoFeed().status() == AutoFeedStatus.ABOVE_THRESHOLD, "idempotent 0-loss tick");
      require(idempotent.autoFeed().pet().orElseThrow().satiety() == 65, "satiety unchanged on idempotent tick");
      require(idempotent.syncedSlots().isEmpty(), "no synced slots on idempotent tick");

      // 4. Exhausted valid food (only expired & negative-slot rows remain): 65 -> 30 -> INSUFFICIENT_FOOD
      AutoFeedTickResult insufficient =
          P12PetTransformBridge.tickSummonedPetSatietyAndAutoFeed(stateDao, CHAR_ALICE, 35);
      require(
          insufficient.autoFeed().status() == AutoFeedStatus.INSUFFICIENT_FOOD,
          "tick returns INSUFFICIENT_FOOD when only expired/negative slots remain");
      require(insufficient.autoFeed().pet().orElseThrow().satiety() == 30, "satiety 65 -> 30 persisted");
      require(insufficient.syncedSlots().isEmpty(), "no synced slots on insufficient food");

      // 5. Restock valid food & clear auto-feed config -> NOT_CONFIGURED, restocked food untouched
      insertItemWithExpire(db, CHAR_ALICE, 3, FOOD_ID, 5, 2, 9, "");
      assertDispatch(stateDao, alice, RoleListBuilder.wstr(""), 0, "", "tick clear auto food");
      AutoFeedTickResult cleared =
          P12PetTransformBridge.tickSummonedPetSatietyAndAutoFeed(stateDao, CHAR_ALICE, 5);
      require(cleared.autoFeed().status() == AutoFeedStatus.NOT_CONFIGURED, "tick returns NOT_CONFIGURED after clear");
      require(cleared.autoFeed().pet().orElseThrow().satiety() == 25, "satiety 30 -> 25 persisted");
      require(cleared.syncedSlots().isEmpty(), "no synced slots after clear");
    } finally {
      P12PetTransformBridge.resetRulesForTest();
      Files.deleteIfExists(tickDb);
      Files.deleteIfExists(Path.of(tickDb + "-wal"));
      Files.deleteIfExists(Path.of(tickDb + "-shm"));
    }
  }

  private static void verifyOnlineAutoFeedGate(P12WaveStateDao stateDao, byte[] validFood) {
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      int op = P12InventoryTransformService.OP_SET_AUTO_PET_FOOD;
      byte[] framedFood = wrapNativeEnvelope(op, validFood, 11);
      byte[] badCrc = framedFood.clone();
      badCrc[badCrc.length - 1] ^= (byte) 0xFF;

      Session alive = onlineSession(channel, CHAR_ALICE, "Alice", true, 100.0);
      Session dead = onlineSession(channel, CHAR_ALICE, "Alice", true, 0.0);
      Session nonTown = onlineSession(channel, CHAR_ALICE, "Alice", false, 100.0);
      Session unselected = onlineSession(channel, 0, "Alice", true, 100.0);

      assertDispatch(stateDao, alive, validFood, 1, "", "online raw 0xC452 rejected");
      assertDispatch(stateDao, alive, badCrc, 1, "", "online bad CRC 0xC452 rejected");
      assertDispatch(stateDao, dead, framedFood, 1, "", "online dead 0xC452 rejected");
      assertDispatch(stateDao, nonTown, framedFood, 1, "", "online non-town 0xC452 rejected");

      Map<String, Object> unselectedOverrides = new LinkedHashMap<>();
      P12InventoryTransformService.handle(
          stateDao, CHAR_ALICE, unselected, "InventorySystem", new Packet(op, framedFood), unselectedOverrides);
      require(
          ((Number) unselectedOverrides.getOrDefault("Result", 0)).intValue() == 1,
          "online unselected char 0xC452 rejected");
      require(
          "".equals(String.valueOf(unselectedOverrides.getOrDefault("PetFoodItemId", ""))),
          "online unselected char PetFoodItemId empty");
      require(
          PetFoodSelection.loadSelectedFood(stateDao, CHAR_ALICE).isEmpty(),
          "online rejections leave auto_pet_food untouched");

      // Valid online town-alive framed set
      assertDispatch(stateDao, alive, framedFood, 0, FOOD_ID, "online town-alive 0xC452 set accepted");
      require(
          Optional.of(FOOD_ID).equals(PetFoodSelection.loadSelectedFood(stateDao, CHAR_ALICE)),
          "online 0xC452 persisted selected food");

      // Dead / non-town cannot clear configured food
      byte[] framedClear = wrapNativeEnvelope(op, RoleListBuilder.wstr(""), 12);
      assertDispatch(stateDao, dead, framedClear, 1, "", "online dead 0xC452 clear rejected");
      assertDispatch(stateDao, nonTown, framedClear, 1, "", "online non-town 0xC452 clear rejected");
      require(
          Optional.of(FOOD_ID).equals(PetFoodSelection.loadSelectedFood(stateDao, CHAR_ALICE)),
          "rejected online clears leave persisted food intact");

      // Valid online town-alive framed clear
      assertDispatch(stateDao, alive, framedClear, 0, "", "online town-alive 0xC452 clear accepted");
      require(
          PetFoodSelection.loadSelectedFood(stateDao, CHAR_ALICE).isEmpty(),
          "online 0xC452 cleared persisted food");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static Session onlineSession(
      EmbeddedChannel channel, int characterId, String account, boolean villageEntry, double hp) {
    Session session = new Session("autofeed-online-" + characterId, channel, null);
    session.account(account);
    session.characterId(characterId);
    session.playerSerial(characterId + 500);
    session.villageEntry(villageEntry);
    session.combatPlayerHp(hp);
    return session;
  }

  private static byte[] wrapNativeEnvelope(int opcode, byte[] payload, int sequence) {
    byte[] body = new byte[payload.length + 3];
    System.arraycopy(payload, 0, body, 0, payload.length);
    body[payload.length] = (byte) (sequence & 0xFF);
    int total = FrameCodec.HEADER_LEN + body.length;
    int stream = FrameCodec.HASH_NETSTREAM;
    int crc =
        crcStep(
            crcStep(
                crcStep(
                    crcStep(crcStep(crcStep(0, total), total >>> 8), stream), stream >>> 8),
                opcode),
            opcode >>> 8);
    for (int i = 0; i < body.length - 2; i++) {
      crc = crcStep(crc, body[i]);
    }
    body[body.length - 2] = (byte) ((crc >>> 8) & 0xFF);
    body[body.length - 1] = (byte) (crc & 0xFF);
    return body;
  }

  private static int crcStep(int value, int input) {
    return ((value << 8) & 0xFFFF) ^ CHECKSUM_TABLE[(value >>> 8) ^ (input & 0xFF)];
  }

  private static int[] buildChecksumTable() {
    int[] table = new int[256];
    for (int i = 0; i < table.length; i++) {
      int value = i << 8;
      for (int bit = 0; bit < 8; bit++) {
        value = ((value << 1) ^ ((value & 0x8000) != 0 ? 0x8005 : 0)) & 0xFFFF;
      }
      table[i] = value;
    }
    return table;
  }

  private static void assertDispatch(
      P12WaveStateDao stateDao,
      Session session,
      byte[] body,
      int expectedResult,
      String expectedFood,
      String context) {
    Map<String, Object> overrides = new LinkedHashMap<>();
    Packet packet = new Packet(P12InventoryTransformService.OP_SET_AUTO_PET_FOOD, body);
    boolean handled =
        P12InventoryTransformService.handle(
            stateDao, session.characterId(), session, "InventorySystem", packet, overrides);
    require(handled, context + ": route handled");
    int actualResult = ((Number) overrides.getOrDefault("Result", 0)).intValue();
    String actualFood = String.valueOf(overrides.getOrDefault("PetFoodItemId", ""));
    require(
        actualResult == expectedResult,
        context + ": expected Result=" + expectedResult + " but got " + actualResult);
    require(
        expectedFood.equals(actualFood),
        context + ": expected PetFoodItemId='" + expectedFood + "' but got '" + actualFood + "'");
  }

  private static Session testSession(int characterId, String account) {
    Session session = new Session("autofeed-" + characterId, null, null);
    session.account(account);
    session.characterId(characterId);
    session.playerSerial(characterId + 500);
    return session;
  }

  private static void bootstrapTables(Database db) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(
          """
          CREATE TABLE IF NOT EXISTS character_inventory (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            character_id INTEGER NOT NULL,
            slot_key INTEGER NOT NULL DEFAULT 0,
            slot_index INTEGER NOT NULL,
            item_serial INTEGER NOT NULL DEFAULT 0,
            item_serial_hi INTEGER NOT NULL DEFAULT 0,
            item_id TEXT NOT NULL,
            item_row_id INTEGER NOT NULL DEFAULT 0,
            grade TEXT NOT NULL DEFAULT 'MIDDLE',
            durability REAL NOT NULL DEFAULT 100.0,
            stack_count INTEGER NOT NULL,
            equipped INTEGER NOT NULL DEFAULT 0,
            tab INTEGER NOT NULL DEFAULT 0,
            expire_time TEXT DEFAULT ''
          )
          """);
      st.execute(
          """
          CREATE TABLE IF NOT EXISTS ItemInfo (
            row_id INTEGER PRIMARY KEY,
            Id TEXT NOT NULL,
            InventoryTab TEXT,
            UsableInfo_CooldownCategory TEXT,
            UsableInfo_UseEffect TEXT
          )
          """);
      st.execute(
          """
          INSERT INTO ItemInfo(row_id, Id, InventoryTab, UsableInfo_CooldownCategory, UsableInfo_UseEffect)
          VALUES
            (3, 'Blade', 'EQUIPMENT_TAB', NULL, NULL),
            (5, 'Pet_Consume_Food', 'PET_CONSUME_TAB', 'PET_Food', 'RESTORE_DURABILITY')
          """);
    }
  }

  private static void insertItem(
      Database db, int characterId, int slotIndex, String itemId, int itemRowId, int count, int tab)
      throws Exception {
    insertItemWithExpire(db, characterId, slotIndex, itemId, itemRowId, count, tab, "");
  }

  private static void insertItemWithExpire(
      Database db,
      int characterId,
      int slotIndex,
      String itemId,
      int itemRowId,
      int count,
      int tab,
      String expireTime)
      throws Exception {
    String sql =
        """
        INSERT INTO character_inventory(character_id, slot_index, item_id, item_row_id, stack_count, equipped, tab, expire_time)
        VALUES (?, ?, ?, ?, ?, 0, ?, ?)
        """;
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setInt(2, slotIndex);
      ps.setString(3, itemId);
      ps.setInt(4, itemRowId);
      ps.setInt(5, count);
      ps.setInt(6, tab);
      ps.setString(7, expireTime);
      ps.executeUpdate();
    }
  }

  private static int countItem(Database db, int characterId, String itemId) throws Exception {
    String sql =
        """
        SELECT COALESCE(SUM(stack_count), 0)
          FROM character_inventory
         WHERE character_id = ? AND item_id = ? AND equipped = 0
        """;
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setString(2, itemId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("Assertion failed: " + message);
    }
  }
}
