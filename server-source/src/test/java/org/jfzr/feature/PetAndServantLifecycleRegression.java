/* 【模块职责】回归验证宠物养成全生命周期、背包原子扣减回滚、远征互斥及随从乘骑持久化与重开库恢复。
 * 【上游入口与下游输出】直接调用 PetAndServantLifecycleService 公开事务接口，并在独立临时 SQLite 库中核对落库与重启恢复。
 * 【线程模型与不变量】所有失败路径必须触发 WriteTxn 完整回滚，保证 character_inventory 与宠物/随从表零部分写入。
 * 【安全修改指南（供人类与轻量 AI 阅读）】仅使用临时 SQLite 文件，禁止触碰真实存档或修改禁改基线文件。 */

package org.jfzr.feature;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.feature.PetAndServantLifecycleService.EvolveRule;
import org.jfzr.feature.PetAndServantLifecycleService.LifecycleException;
import org.jfzr.feature.PetAndServantLifecycleService.LifecycleRules;
import org.jfzr.feature.PetAndServantLifecycleService.MountStatus;
import org.jfzr.feature.PetAndServantLifecycleService.PetInstance;
import org.jfzr.feature.PetAndServantLifecycleService.Reason;
import org.jfzr.feature.PetAndServantLifecycleService.ServantRideState;
import org.jfzr.protocol.OpcodeHash;

public final class PetAndServantLifecycleRegression {
  private static final long ACCOUNT_ID = 7001L;
  private static final long CHAR_A = 1001L;
  private static final long CHAR_B = 1002L;
  private static final long PET_SERIAL_1 = 900001L;
  private static final long PET_SERIAL_2 = 900002L;
  private static final String FOOD_ITEM_ID = "Pet_Food_Basic";
  private static final String EVOLVE_MAT_1 = "Pet_Evolve_Stone_T1";
  private static final String EVOLVE_MAT_2 = "Pet_Evolve_Stone_T2";
  private static final String VEHICLE_ID = "Vehicle_Wolf_Mount";

  private static final class MutableClock extends Clock {
    private long epochSeconds;

    MutableClock(long initialEpochSeconds) {
      this.epochSeconds = initialEpochSeconds;
    }

    void advance(long seconds) {
      this.epochSeconds += seconds;
    }

    @Override
    public ZoneId getZone() {
      return ZoneOffset.UTC;
    }

    @Override
    public Clock withZone(ZoneId zone) {
      return this;
    }

    @Override
    public Instant instant() {
      return Instant.ofEpochSecond(epochSeconds);
    }
  }

  private PetAndServantLifecycleRegression() {}

  public static void main(String[] args) throws Exception {
    Path dbFile = Files.createTempFile("p19-pet-servant-lifecycle-", ".db");
    try {
      runAll(dbFile);
    } finally {
      Files.deleteIfExists(dbFile);
      Files.deleteIfExists(Path.of(dbFile + "-wal"));
      Files.deleteIfExists(Path.of(dbFile + "-shm"));
    }
  }

  private static void runAll(Path dbFile) throws Exception {
    MutableClock clock = new MutableClock(1_760_000_000L);
    LifecycleRules rules =
        new LifecycleRules(
            5,
            List.of(100L, 200L, 300L, 400L),
            100,
            60,
            2,
            Map.of(
                1, new EvolveRule(1, 2, EVOLVE_MAT_1, 3),
                2, new EvolveRule(2, 5, EVOLVE_MAT_2, 2)));

    try (Database db = new Database(dbFile.toString(), SoloBalance.VANILLA)) {
      bootstrapSupportingTables(db);
      PetAndServantLifecycleService service =
          new PetAndServantLifecycleService(db, rules, clock, (conn, cid, sid, serial) -> false);
      PetAndServantLifecycleService defaultAuthService =
          new PetAndServantLifecycleService(db, rules);

      // 1. Idempotent schema creation
      PetAndServantLifecycleService.ensureSchema(db);
      PetAndServantLifecycleService.ensureSchema(db);
      require(PetAndServantLifecycleService.PET_TAB == 6, "PET_TAB alignment");
      require(PetAndServantLifecycleService.PET_MATERIAL_TAB == 8, "PET_MATERIAL_TAB alignment");

      // 2. Hatch / adopt + duplicate & invalid rejections
      PetInstance pet1 = service.hatchOrAdoptPet(CHAR_A, PET_SERIAL_1, "Pet_Wolf_Alpha");
      require(pet1.level() == 1, "initial level");
      require(pet1.exp() == 0L, "initial exp");
      require(pet1.satiety() == 60, "initial satiety");
      require(pet1.maxSatiety() == 100, "max satiety");
      require(pet1.evolveStage() == 0, "initial evolve stage");
      require(!pet1.summoned(), "initially unsummoned");
      require("".equals(pet1.shapeId()), "initial empty shape");

      expectFailure(
          () -> service.hatchOrAdoptPet(CHAR_A, PET_SERIAL_1, "Pet_Wolf_Alpha"),
          Reason.DUPLICATE_PET_SERIAL,
          "duplicate pet_serial rejected");
      expectFailure(
          () -> service.hatchOrAdoptPet(0L, 900099L, "Pet_Wolf_Alpha"),
          Reason.INVALID_ARGUMENT,
          "invalid character_id rejected");
      expectFailure(
          () -> service.hatchOrAdoptPet(CHAR_A, 0L, "Pet_Wolf_Alpha"),
          Reason.INVALID_ARGUMENT,
          "invalid pet_serial rejected");
      expectFailure(
          () -> service.hatchOrAdoptPet(CHAR_A, 900099L, "  "),
          Reason.INVALID_ARGUMENT,
          "blank pet_id rejected");

      PetInstance pet2 =
          service.hatchOrAdoptPet(CHAR_A, PET_SERIAL_2, "Pet_Fox_Beta", 40, 120, "Shape_Fox_01");
      require(pet2.satiety() == 40 && pet2.maxSatiety() == 120, "custom satiety");
      require("Shape_Fox_01".equals(pet2.shapeId()), "custom shape");

      // 3. Feed pet: multi-stack deduction + satiety cap + exp level-up
      insertInventoryStack(db, CHAR_A, 0, FOOD_ITEM_ID, 2);
      insertInventoryStack(db, CHAR_A, 1, FOOD_ITEM_ID, 3);
      clock.advance(10);
      PetInstance fed = service.feedPet(CHAR_A, PET_SERIAL_1, FOOD_ITEM_ID, 3, 55, 130L);
      require(fed.satiety() == 100, "satiety capped at max_satiety");
      require(fed.level() == 2, "leveled up from 1 to 2");
      require(fed.exp() == 30L, "remaining exp after level-up");
      require(countInventoryItem(db, CHAR_A, FOOD_ITEM_ID) == 2, "3 food deducted across stacks");

      // 4. Feed failure rollback: insufficient food -> zero partial write
      expectFailure(
          () -> service.feedPet(CHAR_A, PET_SERIAL_1, FOOD_ITEM_ID, 5, 10, 50L),
          Reason.INSUFFICIENT_ITEM,
          "insufficient food rejected");
      require(countInventoryItem(db, CHAR_A, FOOD_ITEM_ID) == 2, "food untouched on rollback");
      PetInstance afterFailedFeed = service.getPet(CHAR_A, PET_SERIAL_1).orElseThrow();
      require(afterFailedFeed.level() == 2 && afterFailedFeed.exp() == 30L, "pet untouched on rollback");

      // Owner isolation check
      expectFailure(
          () -> service.feedPet(CHAR_B, PET_SERIAL_1, FOOD_ITEM_ID, 1, 10, 10L),
          Reason.PET_NOT_FOUND,
          "other character cannot feed pet");

      // Mid-transaction failure rollback proof (inventory deducted then pet update aborts)
      verifyMidTxRollbackOnPetUpdateFailure(db, service);

      // 5. Evolve pet: level check, material insufficiency rollback, then valid evolution
      expectFailure(
          () -> service.evolvePet(CHAR_A, PET_SERIAL_2),
          Reason.EVOLVE_REQUIREMENT_NOT_MET,
          "level 1 pet cannot evolve to stage 1 (requires level 2)");

      insertInventoryStack(db, CHAR_A, 2, EVOLVE_MAT_1, 2);
      expectFailure(
          () -> service.evolvePet(CHAR_A, PET_SERIAL_1),
          Reason.INSUFFICIENT_ITEM,
          "insufficient evolve material rejected");
      require(countInventoryItem(db, CHAR_A, EVOLVE_MAT_1) == 2, "evolve mat untouched on rollback");
      require(
          service.getPet(CHAR_A, PET_SERIAL_1).orElseThrow().evolveStage() == 0,
          "evolve stage untouched on rollback");

      insertInventoryStack(db, CHAR_A, 3, EVOLVE_MAT_1, 2);
      clock.advance(15);
      PetInstance evolved1 = service.evolvePet(CHAR_A, PET_SERIAL_1, "Shape_Wolf_Evolved1");
      require(evolved1.evolveStage() == 1, "evolved to stage 1");
      require("Shape_Wolf_Evolved1".equals(evolved1.shapeId()), "shape updated on evolve");
      require(countInventoryItem(db, CHAR_A, EVOLVE_MAT_1) == 1, "3 evolve materials deducted");

      // Experience progression to max level (level 5) + second evolution + max stage rejection
      clock.advance(20);
      PetInstance maxLevelPet = service.addExperience(CHAR_A, PET_SERIAL_1, 1500L);
      require(maxLevelPet.level() == 5, "reached max level 5");
      require(maxLevelPet.exp() == 0L, "exp capped at 0 on max level");

      insertInventoryStack(db, CHAR_A, 4, EVOLVE_MAT_2, 2);
      PetInstance evolved2 = service.evolvePet(CHAR_A, PET_SERIAL_1, "Shape_Wolf_Evolved2");
      require(evolved2.evolveStage() == 2, "evolved to stage 2");
      require(countInventoryItem(db, CHAR_A, EVOLVE_MAT_2) == 0, "stage 2 evolve material consumed");
      expectFailure(
          () -> service.evolvePet(CHAR_A, PET_SERIAL_1),
          Reason.EVOLVE_REQUIREMENT_NOT_MET,
          "cannot evolve past max stage");

      // 6. Summon / recall switching + expedition mutex
      clock.advance(5);
      PetInstance summoned1 = service.setSummoned(CHAR_A, PET_SERIAL_1, true);
      require(summoned1.summoned(), "pet1 summoned");
      require(
          service.activePetSerials(CHAR_A).equals(List.of(PET_SERIAL_1)),
          "activePetSerials reports pet1");
      require(
          !service.canDispatchToExpedition(CHAR_A, PET_SERIAL_1),
          "summoned pet cannot be dispatched to expedition");
      require(
          service.canDispatchToExpedition(CHAR_A, PET_SERIAL_2),
          "idle pet can be dispatched to expedition");

      // Switch active pet to pet2 -> pet1 auto-recalled
      PetInstance summoned2 = service.setSummoned(CHAR_A, PET_SERIAL_2, true);
      require(summoned2.summoned(), "pet2 summoned");
      require(
          !service.getPet(CHAR_A, PET_SERIAL_1).orElseThrow().summoned(),
          "pet1 automatically recalled when pet2 summoned");
      require(
          service.getActivePet(CHAR_A).orElseThrow().petSerial() == PET_SERIAL_2,
          "active pet is now pet2");

      // Expedition binding mutex: bind pet1 in p9_explore_pet_binding -> cannot summon, feed, or evolve pet1
      bindPetToExpedition(db, CHAR_A, 0, PET_SERIAL_1);
      require(
          !service.canDispatchToExpedition(CHAR_A, PET_SERIAL_1),
          "already-bound pet cannot be dispatched again");
      expectFailure(
          () -> service.feedPet(CHAR_A, PET_SERIAL_1, FOOD_ITEM_ID, 1, 10, 10L),
          Reason.PET_ON_EXPEDITION,
          "expedition pet cannot be fed");
      expectFailure(
          () -> service.evolvePet(CHAR_A, PET_SERIAL_1),
          Reason.PET_ON_EXPEDITION,
          "expedition pet cannot be evolved");
      expectFailure(
          () -> service.setSummoned(CHAR_A, PET_SERIAL_1, true),
          Reason.PET_ON_EXPEDITION,
          "expedition pet cannot be summoned");
      require(
          service.getActivePet(CHAR_A).orElseThrow().petSerial() == PET_SERIAL_2,
          "pet2 remains summoned after expedition summon rejection rollback");
      require(
          !service.getPet(CHAR_A, PET_SERIAL_1).orElseThrow().summoned(),
          "pet1 remains unsummoned");

      // Recall pet2 -> no active pet
      PetInstance recalled2 = service.setSummoned(CHAR_A, PET_SERIAL_2, false);
      require(!recalled2.summoned(), "pet2 recalled");
      require(service.getActivePet(CHAR_A).isEmpty(), "no active pet after recall");

      // Re-summon pet2 so reopened-DB check verifies active pet persistence too
      service.setSummoned(CHAR_A, PET_SERIAL_2, true);

      // 7. Servant ride state persistence, authorization, expedition mutex, vehicle status, dismount
      expectFailure(
          () -> defaultAuthService.mountServant(CHAR_A, "Servant_Unowned", 777777L),
          Reason.SERVANT_NOT_AUTHORIZED,
          "unauthorized servant rejected");
      require(
          defaultAuthService.getServantRideState(CHAR_A).isEmpty(),
          "no servant ride state persisted after rejection");

      // Pet1 is bound to expedition -> mounting pet1 must fail with PET_ON_EXPEDITION
      expectFailure(
          () -> defaultAuthService.mountServant(CHAR_A, "Pet_Wolf_Alpha", PET_SERIAL_1),
          Reason.PET_ON_EXPEDITION,
          "pet on expedition cannot be mounted");

      // Pet2 is owned and not on expedition -> default authorizer allows mount
      clock.advance(30);
      ServantRideState riding =
          defaultAuthService.mountServant(CHAR_A, "Pet_Fox_Beta", PET_SERIAL_2);
      require(riding.riding(), "riding state true");
      require("Pet_Fox_Beta".equals(riding.servantId()), "servant id persisted");
      require(riding.servantSerial() == PET_SERIAL_2, "servant serial persisted");

      // Unified mount status with town vehicle ownership
      int vehicleHash = (int) OpcodeHash.hash(VEHICLE_ID);
      MountStatus beforeVehicle = defaultAuthService.getMountStatus(CHAR_A, vehicleHash);
      require(beforeVehicle.ridingServant() && !beforeVehicle.townVehicleOwned(), "vehicle not yet owned");
      grantPermanentVehicle(db, ACCOUNT_ID, VEHICLE_ID, 55501L);
      MountStatus withVehicle = defaultAuthService.getMountStatus(CHAR_A, vehicleHash);
      require(withVehicle.ridingServant() && withVehicle.townVehicleOwned(), "unified mount status sees vehicle");

      // Dismount persists riding=false, and dismounting a character without state is idempotent
      clock.advance(10);
      ServantRideState dismounted = defaultAuthService.dismountServant(CHAR_A);
      require(!dismounted.riding(), "dismounted riding=false");
      ServantRideState idleDismount = defaultAuthService.dismountServant(CHAR_B);
      require(!idleDismount.riding(), "idempotent dismount for character with no prior state");

      // Re-mount via explicit authorizer so reload test verifies riding=true recovery
      clock.advance(5);
      ServantRideState explicitMount =
          service.mountServant(
              CHAR_A,
              "Servant_Royal_Griffin",
              888001L,
              (conn, cid, sid, serial) -> cid == CHAR_A && "Servant_Royal_Griffin".equals(sid));
      require(explicitMount.riding(), "explicit authorizer mount succeeded");
    }

    // 8. Reopen SQLite file from disk and verify full state recovery
    try (Database reopened = new Database(dbFile.toString(), SoloBalance.VANILLA)) {
      PetAndServantLifecycleService reloadedService =
          new PetAndServantLifecycleService(reopened, rules);

      List<PetInstance> pets = reloadedService.listPets(CHAR_A);
      require(pets.size() == 2, "2 pets recovered after DB reopen");

      PetInstance recovered1 = reloadedService.getPet(CHAR_A, PET_SERIAL_1).orElseThrow();
      require(recovered1.level() == 5, "pet1 level recovered");
      require(recovered1.exp() == 0L, "pet1 exp recovered");
      require(recovered1.satiety() == 100, "pet1 satiety recovered");
      require(recovered1.evolveStage() == 2, "pet1 evolve stage recovered");
      require("Shape_Wolf_Evolved2".equals(recovered1.shapeId()), "pet1 shape recovered");
      require(!recovered1.summoned(), "pet1 unsummoned recovered");

      PetInstance recoveredActive = reloadedService.getActivePet(CHAR_A).orElseThrow();
      require(recoveredActive.petSerial() == PET_SERIAL_2, "pet2 active summon recovered");
      require(recoveredActive.summoned(), "pet2 summoned=true recovered");

      require(countInventoryItem(reopened, CHAR_A, FOOD_ITEM_ID) == 2, "remaining food recovered");
      require(countInventoryItem(reopened, CHAR_A, EVOLVE_MAT_1) == 1, "remaining evolve mat recovered");
      require(countInventoryItem(reopened, CHAR_A, EVOLVE_MAT_2) == 0, "consumed evolve mat recovered");

      Optional<ServantRideState> recoveredRide = reloadedService.getServantRideState(CHAR_A);
      require(recoveredRide.isPresent(), "servant ride state recovered");
      require(recoveredRide.get().riding(), "servant riding=true recovered");
      require(
          "Servant_Royal_Griffin".equals(recoveredRide.get().servantId()),
          "servant id recovered");
      require(recoveredRide.get().servantSerial() == 888001L, "servant serial recovered");
    }

    verifyHardenedItemPredicates(rules, clock);

    System.out.println(
        "PetAndServantLifecycleRegression PASS: hatch, feed, rollback, evolve, summon/expedition"
            + " mutex, servant mount, item validation hardening, and SQLite reopen recovery verified");
  }

  private static void verifyHardenedItemPredicates(LifecycleRules rules, MutableClock clock)
      throws Exception {
    Path hardenedDb = Files.createTempFile("p19-pet-item-hardening-", ".db");
    try (Database db = new Database(hardenedDb.toString(), SoloBalance.VANILLA)) {
      bootstrapSupportingTables(db);
      try (Connection conn = db.open();
          Statement st = conn.createStatement()) {
        st.execute("ALTER TABLE character_inventory ADD COLUMN expire_time TEXT");
        st.execute(
            """
            CREATE TABLE ItemInfo (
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
              (1, 'Pet_Food_Basic', 'PET_CONSUME_TAB', 'PET_Food', 'RESTORE_DURABILITY'),
              (2, 'Blade', 'EQUIPMENT_TAB', NULL, NULL),
              (3, 'Pet_Evolve_Stone_T1', 'PET_MATERIAL_TAB', NULL, NULL)
            """);
      }
      PetAndServantLifecycleService service = new PetAndServantLifecycleService(db, rules, clock,
          (conn, cid, sid, serial) -> false);
      service.hatchOrAdoptPet(CHAR_A, PET_SERIAL_1, "Pet_Wolf_Alpha");

      // Non-food templates rejected by ItemInfo whitelist
      insertInventoryStackWithMeta(db, CHAR_A, 0, "Blade", 5, 0, null);
      insertInventoryStackWithMeta(db, CHAR_A, 1, EVOLVE_MAT_1, 5, 0, null);
      expectFailure(
          () -> service.feedPet(CHAR_A, PET_SERIAL_1, "Blade", 1, 10, 10L),
          Reason.INVALID_ARGUMENT,
          "non-food equipment template rejected in feedPet");
      expectFailure(
          () -> service.feedPet(CHAR_A, PET_SERIAL_1, EVOLVE_MAT_1, 1, 10, 10L),
          Reason.INVALID_ARGUMENT,
          "evolve material rejected as food in feedPet");
      expectFailure(
          () -> service.feedPet(CHAR_A, PET_SERIAL_1, "Pet_Food_Fake", 1, 10, 10L),
          Reason.INVALID_ARGUMENT,
          "unregistered food template rejected when ItemInfo exists");

      // Expired, negative-slot, and equipped food rejected in feedPet
      insertInventoryStackWithMeta(db, CHAR_A, 2, FOOD_ITEM_ID, 3, 0, "2020-01-01 00:00:00");
      insertInventoryStackWithMeta(db, CHAR_A, -1, FOOD_ITEM_ID, 3, 0, null);
      insertInventoryStackWithMeta(db, CHAR_A, 3, FOOD_ITEM_ID, 3, 1, null);
      expectFailure(
          () -> service.feedPet(CHAR_A, PET_SERIAL_1, FOOD_ITEM_ID, 1, 10, 10L),
          Reason.INSUFFICIENT_ITEM,
          "expired, negative-slot, and equipped food stacks ignored in feedPet");

      // Valid NULL, empty string, and future expire_time food succeed
      insertInventoryStackWithMeta(db, CHAR_A, 4, FOOD_ITEM_ID, 1, 0, null);
      insertInventoryStackWithMeta(db, CHAR_A, 5, FOOD_ITEM_ID, 1, 0, "");
      insertInventoryStackWithMeta(db, CHAR_A, 6, FOOD_ITEM_ID, 1, 0, "2099-12-31 23:59:59");
      PetInstance fed = service.feedPet(CHAR_A, PET_SERIAL_1, FOOD_ITEM_ID, 3, 40, 120L);
      require(fed.level() == 2 && fed.exp() == 20L, "valid unexpired food leveled pet to 2");

      // Evolve: clear valid evolve mat from slot 1, seed only invalid stacks -> rejected
      try (Connection conn = db.open();
          Statement st = conn.createStatement()) {
        st.execute("DELETE FROM character_inventory WHERE item_id = '" + EVOLVE_MAT_1 + "'");
      }
      insertInventoryStackWithMeta(db, CHAR_A, 10, EVOLVE_MAT_1, 3, 0, "2020-01-01 00:00:00");
      insertInventoryStackWithMeta(db, CHAR_A, -2, EVOLVE_MAT_1, 3, 0, null);
      insertInventoryStackWithMeta(db, CHAR_A, 11, EVOLVE_MAT_1, 3, 1, null);
      expectFailure(
          () -> service.evolvePet(CHAR_A, PET_SERIAL_1),
          Reason.INSUFFICIENT_ITEM,
          "expired, negative-slot, and equipped evolve material rejected");

      // Seed valid future-expiring evolve material -> succeeds
      insertInventoryStackWithMeta(db, CHAR_A, 12, EVOLVE_MAT_1, 3, 0, "2099-12-31 23:59:59");
      PetInstance evolved = service.evolvePet(CHAR_A, PET_SERIAL_1);
      require(evolved.evolveStage() == 1, "valid unexpired evolve material succeeded");
    } finally {
      Files.deleteIfExists(hardenedDb);
      Files.deleteIfExists(Path.of(hardenedDb + "-wal"));
      Files.deleteIfExists(Path.of(hardenedDb + "-shm"));
    }
  }

  private static void insertInventoryStackWithMeta(
      Database db,
      long characterId,
      int slotIndex,
      String itemId,
      int stackCount,
      int equipped,
      String expireTime)
      throws Exception {
    String sql =
        """
        INSERT INTO character_inventory (
          character_id, slot_index, item_id, stack_count, equipped, tab, expire_time
        ) VALUES (?, ?, ?, ?, ?, ?, ?)
        """;
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      ps.setInt(2, slotIndex);
      ps.setString(3, itemId);
      ps.setInt(4, stackCount);
      ps.setInt(5, equipped);
      ps.setInt(6, PetAndServantLifecycleService.PET_MATERIAL_TAB);
      ps.setString(7, expireTime);
      ps.executeUpdate();
    }
  }

  private static void verifyMidTxRollbackOnPetUpdateFailure(
      Database db, PetAndServantLifecycleService service) throws Exception {
    int foodBefore = countInventoryItem(db, CHAR_A, FOOD_ITEM_ID);
    PetInstance petBefore = service.getPet(CHAR_A, PET_SERIAL_2).orElseThrow();
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(
          """
          CREATE TRIGGER trg_fail_pet_update_test
          BEFORE UPDATE ON p19_pet_instance
          WHEN NEW.pet_serial = 900002
          BEGIN
            SELECT RAISE(ABORT, 'simulated_pet_update_failure');
          END
          """);
    }
    try {
      expectFailure(
          () -> service.feedPet(CHAR_A, PET_SERIAL_2, FOOD_ITEM_ID, 1, 20, 50L),
          Reason.DATABASE_ERROR,
          "simulated mid-tx failure must throw DATABASE_ERROR");
      require(
          countInventoryItem(db, CHAR_A, FOOD_ITEM_ID) == foodBefore,
          "inventory deduction rolled back when pet update failed");
      PetInstance petAfter = service.getPet(CHAR_A, PET_SERIAL_2).orElseThrow();
      require(
          petAfter.satiety() == petBefore.satiety()
              && petAfter.level() == petBefore.level()
              && petAfter.exp() == petBefore.exp(),
          "pet state unchanged after mid-tx rollback");
    } finally {
      try (Connection conn = db.open();
          Statement st = conn.createStatement()) {
        st.execute("DROP TRIGGER IF EXISTS trg_fail_pet_update_test");
      }
    }
  }

  private static void bootstrapSupportingTables(Database db) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(
          """
          CREATE TABLE IF NOT EXISTS game_character (
            id INTEGER PRIMARY KEY,
            account_id INTEGER NOT NULL,
            delete_at TEXT
          )
          """);
      st.execute(
          """
          INSERT INTO game_character(id, account_id, delete_at) VALUES (1001, 7001, NULL)
          """);
      st.execute(
          """
          INSERT INTO game_character(id, account_id, delete_at) VALUES (1002, 7002, NULL)
          """);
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
            grade TEXT NOT NULL DEFAULT 'LOW',
            durability REAL NOT NULL DEFAULT 100.0,
            stack_count INTEGER NOT NULL,
            equipped INTEGER NOT NULL DEFAULT 0,
            tab INTEGER NOT NULL DEFAULT 0
          )
          """);
    }
  }

  private static void insertInventoryStack(
      Database db, long characterId, int slotIndex, String itemId, int stackCount) throws Exception {
    String sql =
        """
        INSERT INTO character_inventory (character_id, slot_index, item_id, stack_count, equipped, tab)
        VALUES (?, ?, ?, ?, 0, ?)
        """;
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      ps.setInt(2, slotIndex);
      ps.setString(3, itemId);
      ps.setInt(4, stackCount);
      ps.setInt(5, PetAndServantLifecycleService.PET_MATERIAL_TAB);
      ps.executeUpdate();
    }
  }

  private static int countInventoryItem(Database db, long characterId, String itemId)
      throws Exception {
    String sql =
        """
        SELECT COALESCE(SUM(stack_count), 0)
          FROM character_inventory
         WHERE character_id = ? AND item_id = ? AND equipped = 0
        """;
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      ps.setString(2, itemId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static void bindPetToExpedition(Database db, long characterId, int slot, long petSerial)
      throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(
          """
          CREATE TABLE IF NOT EXISTS p9_explore_pet_binding (
            character_id INTEGER NOT NULL,
            slot INTEGER NOT NULL,
            pet_serial INTEGER NOT NULL UNIQUE,
            PRIMARY KEY (character_id, slot)
          )
          """);
      try (PreparedStatement ps =
          conn.prepareStatement(
              "INSERT INTO p9_explore_pet_binding(character_id, slot, pet_serial) VALUES (?, ?, ?)")) {
        ps.setLong(1, characterId);
        ps.setInt(2, slot);
        ps.setLong(3, petSerial);
        ps.executeUpdate();
      }
    }
  }

  private static void grantPermanentVehicle(
      Database db, long accountId, String vehicleId, long sourceUid) throws Exception {
    try (Connection conn = db.open()) {
      VehicleValidationService.ensureSchema(conn);
      try (PreparedStatement ps =
          conn.prepareStatement(
              "INSERT INTO p14_permanent_vehicle(account_id, vehicle_id, source_uid) VALUES (?, ?, ?)")) {
        ps.setLong(1, accountId);
        ps.setString(2, vehicleId);
        ps.setLong(3, sourceUid);
        ps.executeUpdate();
      }
    }
  }

  private static void expectFailure(Runnable action, Reason expectedReason, String context) {
    try {
      action.run();
    } catch (LifecycleException ex) {
      require(
          ex.reason() == expectedReason,
          context + ": expected " + expectedReason + " but got " + ex.reason() + " (" + ex.getMessage() + ")");
      return;
    }
    throw new AssertionError("Expected LifecycleException(" + expectedReason + ") for: " + context);
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("Assertion failed: " + message);
    }
  }
}
