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
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.feature.PetAndServantLifecycleService.ActivePetProjection;
import org.jfzr.feature.PetAndServantLifecycleService.EvolveRule;
import org.jfzr.feature.PetAndServantLifecycleService.LifecycleException;
import org.jfzr.feature.PetAndServantLifecycleService.LifecycleRules;
import org.jfzr.feature.PetAndServantLifecycleService.MaterialCost;
import org.jfzr.feature.PetAndServantLifecycleService.MountStatus;
import org.jfzr.feature.PetAndServantLifecycleService.PetInstance;
import org.jfzr.feature.PetAndServantLifecycleService.PetStatBonusSummary;
import org.jfzr.feature.PetAndServantLifecycleService.Reason;
import org.jfzr.feature.PetAndServantLifecycleService.ServantRideState;
import org.jfzr.feature.PetAndServantLifecycleService.StatBonusRule;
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
      verifyLegacyElevenColumnUpgrade();
      verifyInTxDomainOperationsAndProjection();
    } finally {
      Files.deleteIfExists(dbFile);
      Files.deleteIfExists(Path.of(dbFile + "-wal"));
      Files.deleteIfExists(Path.of(dbFile + "-shm"));
    }
  }

  private static void verifyLegacyElevenColumnUpgrade() throws Exception {
    Path legacyDbFile = Files.createTempFile("p19-pet-legacy-11col-", ".db");
    try (Database db = new Database(legacyDbFile.toString(), SoloBalance.VANILLA)) {
      try (Connection conn = db.open();
          Statement st = conn.createStatement()) {
        st.execute(
            """
            CREATE TABLE p19_pet_instance (
              pet_serial INTEGER PRIMARY KEY,
              character_id INTEGER NOT NULL,
              pet_id TEXT NOT NULL,
              level INTEGER NOT NULL,
              exp INTEGER NOT NULL,
              satiety INTEGER NOT NULL,
              max_satiety INTEGER NOT NULL,
              evolve_stage INTEGER NOT NULL,
              summoned INTEGER NOT NULL DEFAULT 0,
              shape_id TEXT NOT NULL DEFAULT '',
              updated_at INTEGER NOT NULL
            )
            """);
        st.execute(
            """
            INSERT INTO p19_pet_instance (
              pet_serial, character_id, pet_id, level, exp, satiety, max_satiety,
              evolve_stage, summoned, shape_id, updated_at
            ) VALUES (800001, 1001, 'Pet_Legacy_Wolf', 3, 45, 80, 100, 1, 1, 'Shape_Legacy', 1700000000)
            """);
      }

      // Idempotent ensureSchemaInTx called twice inside explicit transaction
      try (Connection conn = db.open();
          WriteTxn tx = WriteTxn.withFiveSecondWait(conn)) {
        PetAndServantLifecycleService.ensureSchemaInTx(conn);
        PetAndServantLifecycleService.ensureSchemaInTx(conn);
        tx.commit();
      }

      Set<String> columns = new HashSet<>();
      try (Connection conn = db.open();
          PreparedStatement ps =
              conn.prepareStatement("SELECT name FROM pragma_table_info('p19_pet_instance')");
          ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          columns.add(rs.getString(1));
        }
      }
      require(columns.contains("base_shape_id"), "legacy upgrade added base_shape_id");
      require(columns.contains("talent_data"), "legacy upgrade added talent_data");
      require(columns.contains("status_percentage"), "legacy upgrade added status_percentage");

      PetAndServantLifecycleService service = new PetAndServantLifecycleService(db);
      PetInstance legacy = service.getPet(CHAR_A, 800001L).orElseThrow();
      require("Pet_Legacy_Wolf".equals(legacy.petId()), "legacy petId preserved");
      require(legacy.level() == 3 && legacy.exp() == 45L, "legacy level/exp preserved");
      require(legacy.evolveStage() == 1 && legacy.summoned(), "legacy stage/summoned preserved");
      require("Shape_Legacy".equals(legacy.shapeId()), "legacy shapeId preserved");
      require("".equals(legacy.baseShapeId()), "legacy default base_shape_id");
      require("".equals(legacy.talentData()), "legacy default talent_data");
      require(legacy.statusPercentage() == 100, "legacy default status_percentage");
    } finally {
      Files.deleteIfExists(legacyDbFile);
      Files.deleteIfExists(Path.of(legacyDbFile + "-wal"));
      Files.deleteIfExists(Path.of(legacyDbFile + "-shm"));
    }
  }

  private static void verifyInTxDomainOperationsAndProjection() throws Exception {
    Path txDbFile = Files.createTempFile("p19-pet-intx-projection-", ".db");
    MutableClock clock = new MutableClock(1_765_000_000L);
    LifecycleRules customRules =
        new LifecycleRules(
            5,
            List.of(100L, 200L, 300L, 400L),
            100,
            60,
            2,
            Map.of(1, new EvolveRule(1, 2, EVOLVE_MAT_1, 1)),
            new MaterialCost("Pet_Talent_Scroll", 1),
            new MaterialCost("Pet_Shape_Stone", 1),
            new MaterialCost("Pet_Restore_Stone", 1),
            new MaterialCost("Pet_Reroll_Stone", 1),
            80,
            120,
            100,
            new StatBonusRule(20, 100, 10, 50, 80, 300));
    try {
      try (Database db = new Database(txDbFile.toString(), SoloBalance.VANILLA)) {
        bootstrapSupportingTables(db);
        PetAndServantLifecycleService service =
            new PetAndServantLifecycleService(db, customRules, clock, (c, cid, sid, s) -> false);

        // Read-only projection on fresh DB (before schema exists) returns empty without writing
        require(service.getActivePetProjection(CHAR_A).isEmpty(), "empty projection before schema");

        PetAndServantLifecycleService.ensureSchema(db);
        P12WaveStateDao waveDao = new P12WaveStateDao(db);

        // 1. Embed *InTx inside P12WaveStateDao.runAtomic and commit atomically
        insertInventoryStack(db, CHAR_A, 10, FOOD_ITEM_ID, 4);
        insertInventoryStack(db, CHAR_A, 11, "Pet_Shape_Stone", 2);
        insertInventoryStack(db, CHAR_A, 12, "Pet_Restore_Stone", 1);
        insertInventoryStack(db, CHAR_A, 13, "Pet_Talent_Scroll", 2);
        insertInventoryStack(db, CHAR_A, 14, "Pet_Reroll_Stone", 2);
        insertInventoryStack(db, CHAR_A, 15, EVOLVE_MAT_1, 1);

        PetInstance committed =
            waveDao.runAtomic(
                true,
                conn -> {
                  service.hatchOrAdoptPetInTx(
                      conn, CHAR_A, 910001L, "Pet_Source", 50, 100, "Shape_Src", "Atk_S,Crit_A", 100);
                  service.hatchOrAdoptPetInTx(
                      conn, CHAR_A, 910002L, "Pet_Target", 50, 100, "Shape_Base", "Def_B", 100);
                  service.feedPetInTx(conn, CHAR_A, 910002L, FOOD_ITEM_ID, 1, 30, 120L);
                  service.evolvePetInTx(conn, CHAR_A, 910002L);
                  return service.setSummonedInTx(conn, CHAR_A, 910002L, true);
                });
        require(committed.level() == 2 && committed.exp() == 20L, "runAtomic feed committed");
        require(committed.evolveStage() == 1, "runAtomic evolve committed");
        require(committed.summoned(), "runAtomic summon committed");
        require(countInventoryItem(db, CHAR_A, FOOD_ITEM_ID) == 3, "food deducted in runAtomic");
        require(countInventoryItem(db, CHAR_A, EVOLVE_MAT_1) == 0, "evolve mat deducted in runAtomic");

        // 2. External transaction rollback reverts both inventory and p19_pet_instance
        boolean rolledBack = false;
        try {
          waveDao.runAtomic(
              true,
              conn -> {
                service.feedPetInTx(conn, CHAR_A, 910002L, FOOD_ITEM_ID, 2, 20, 200L);
                service.changePetShapeInTx(conn, CHAR_A, 910002L, "Shape_Temp_Rollback");
                throw new BusinessRejectionException("simulated_outer_tx_abort");
              });
        } catch (BusinessRejectionException expected) {
          rolledBack = true;
        }
        require(rolledBack, "outer runAtomic threw BusinessRejectionException");
        require(countInventoryItem(db, CHAR_A, FOOD_ITEM_ID) == 3, "food restored after outer rollback");
        require(
            countInventoryItem(db, CHAR_A, "Pet_Shape_Stone") == 2,
            "shape stone restored after outer rollback");
        PetInstance afterOuterRollback = service.getPet(CHAR_A, 910002L).orElseThrow();
        require(afterOuterRollback.level() == 2, "level unchanged after outer rollback");
        require("Shape_Base".equals(afterOuterRollback.shapeId()), "shape unchanged after outer rollback");

        // 3. Talent transfer validations & atomic update
        expectFailure(
            () -> service.transferPetTalent(CHAR_A, 910001L, 910001L, 0),
            Reason.INVALID_ARGUMENT,
            "same-pet talent transfer rejected");
        expectFailure(
            () -> service.transferPetTalent(CHAR_A, 910001L, 910002L, -1),
            Reason.INVALID_ARGUMENT,
            "negative talent index rejected");
        expectFailure(
            () -> service.transferPetTalent(CHAR_B, 910001L, 910002L, 0),
            Reason.PET_NOT_FOUND,
            "unowned talent transfer rejected");
        expectFailure(
            () -> service.transferPetTalent(CHAR_A, 910001L, 910002L, 5),
            Reason.INVALID_TALENT_SLOT,
            "out-of-bounds source talent slot rejected");

        // Expedition mutex on talent transfer
        bindPetToExpedition(db, CHAR_A, 0, 910001L);
        expectFailure(
            () -> service.transferPetTalent(CHAR_A, 910001L, 910002L, 0),
            Reason.PET_ON_EXPEDITION,
            "expedition source pet cannot transfer talent");
        try (Connection conn = db.open();
            Statement st = conn.createStatement()) {
          st.execute("DELETE FROM p9_explore_pet_binding WHERE pet_serial = 910001");
        }

        PetInstance transferred = service.transferPetTalent(CHAR_A, 910001L, 910002L, 1, 1);
        require("Def_B,Crit_A".equals(transferred.talentData()), "talent transferred to slot 1");
        require(
            countInventoryItem(db, CHAR_A, "Pet_Talent_Scroll") == 1,
            "talent transfer scroll consumed");

        // 4. Shape change & restore (and SHAPE_ALREADY_BASE rejection)
        expectFailure(
            () -> service.restorePetShape(CHAR_A, 910002L),
            Reason.SHAPE_ALREADY_BASE,
            "restoring pet already in base shape rejected");
        expectFailure(
            () -> service.changePetShape(CHAR_A, 910002L, "   "),
            Reason.INVALID_ARGUMENT,
            "blank targetShapeId rejected");

        PetInstance reshaped = service.changePetShape(CHAR_A, 910002L, "Shape_Dragon_Gold");
        require("Shape_Dragon_Gold".equals(reshaped.shapeId()), "shape changed");
        require("Shape_Base".equals(reshaped.baseShapeId()), "base_shape_id preserved on change");
        require(reshaped.isShapeApplied(), "isShapeApplied true after shape change");
        require(countInventoryItem(db, CHAR_A, "Pet_Shape_Stone") == 1, "1 shape stone consumed");

        PetInstance restored = service.restorePetShape(CHAR_A, 910002L);
        require("Shape_Base".equals(restored.shapeId()), "shape restored to base_shape_id");
        require(!restored.isShapeApplied(), "isShapeApplied false after restore");
        require(countInventoryItem(db, CHAR_A, "Pet_Restore_Stone") == 0, "restore stone consumed");
        expectFailure(
            () -> service.restorePetShape(CHAR_A, 910002L),
            Reason.SHAPE_ALREADY_BASE,
            "second restore rejected");

        // Re-apply shape so reopen projection checks isShapeApplied=true
        service.changePetShape(CHAR_A, 910002L, "Shape_Phoenix_Red");

        // 5. Status percentage reroll (deterministic + out-of-range + insufficient material)
        expectFailure(
            () -> service.rerollStatusPercentage(CHAR_A, 910002L, () -> 150),
            Reason.INVALID_ARGUMENT,
            "out-of-range status percentage rejected");
        require(
            countInventoryItem(db, CHAR_A, "Pet_Reroll_Stone") == 2,
            "reroll stone untouched on invalid range");

        PetInstance rerolled = service.rerollStatusPercentage(CHAR_A, 910002L, () -> 115);
        require(rerolled.statusPercentage() == 115, "deterministic status percentage applied");
        require(countInventoryItem(db, CHAR_A, "Pet_Reroll_Stone") == 1, "1 reroll stone consumed");

        PetInstance randomRerolled = service.rerollStatusPercentage(CHAR_A, 910001L);
        require(
            randomRerolled.statusPercentage() >= 80 && randomRerolled.statusPercentage() <= 120,
            "default random reroll within [80, 120]");
        require(countInventoryItem(db, CHAR_A, "Pet_Reroll_Stone") == 0, "2nd reroll stone consumed");

        expectFailure(
            () -> service.rerollStatusPercentage(CHAR_A, 910002L, () -> 100),
            Reason.INSUFFICIENT_ITEM,
            "reroll without stone rejected");
        require(
            service.getPet(CHAR_A, 910002L).orElseThrow().statusPercentage() == 115,
            "statusPercentage unchanged after insufficient stone rollback");

        // 6. Read-only projection verification (online)
        ActivePetProjection proj = service.getActivePetProjection(CHAR_A).orElseThrow();
        verifyExpectedProjection(proj);
        require(service.getActivePetProjection(CHAR_B).isEmpty(), "no active pet projection for CHAR_B");
      }

      // 7. Reopen DB from disk and verify persisted projection matches exactly
      try (Database reopened = new Database(txDbFile.toString(), SoloBalance.VANILLA)) {
        PetAndServantLifecycleService reloaded =
            new PetAndServantLifecycleService(reopened, customRules);
        ActivePetProjection recoveredProj = reloaded.getActivePetProjection(CHAR_A).orElseThrow();
        verifyExpectedProjection(recoveredProj);
      }

      System.out.println(
          "PetAndServantLifecycleRegression PASS (extended): legacy 11-col upgrade, runAtomic *InTx"
              + " rollback, talent transfer, shape change/restore, status reroll, and reopen"
              + " projection verified");
    } finally {
      Files.deleteIfExists(txDbFile);
      Files.deleteIfExists(Path.of(txDbFile + "-wal"));
      Files.deleteIfExists(Path.of(txDbFile + "-shm"));
    }
  }

  private static void verifyExpectedProjection(ActivePetProjection proj) {
    require(proj.petSerial() == 910002L, "projection petSerial");
    require("Pet_Target".equals(proj.petId()), "projection petId");
    require(proj.level() == 2 && proj.exp() == 20L, "projection level/exp");
    require(proj.evolveStage() == 1, "projection evolveStage");
    require("Shape_Base".equals(proj.baseShapeId()), "projection baseShapeId");
    require("Shape_Phoenix_Red".equals(proj.shapeId()), "projection shapeId");
    require(proj.isShapeApplied(), "projection isShapeApplied");
    require(proj.statusPercentage() == 115, "projection statusPercentage");
    require("Def_B,Crit_A".equals(proj.talentData()), "projection talentData");
    // rawAtk = 2*20 + 1*100 = 140 -> 140*115/100 = 161
    // rawDef = 2*10 + 1*50 = 70 -> 70*115/100 = 80
    // rawHp  = 2*80 + 1*300 = 460 -> 460*115/100 = 529
    // cp = 161*2 + 80 + 529/5 = 322 + 80 + 105 = 507
    PetStatBonusSummary bonus = proj.statBonus();
    require(bonus.attackBonus() == 161, "projection attackBonus");
    require(bonus.defenseBonus() == 80, "projection defenseBonus");
    require(bonus.maxHpBonus() == 529, "projection maxHpBonus");
    require(bonus.combatPowerBonus() == 507, "projection combatPowerBonus");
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

      // Expedition binding mutex: bind pet1 in p9_explore_pet_binding -> cannot summon pet1, pet2 stays summoned
      bindPetToExpedition(db, CHAR_A, 0, PET_SERIAL_1);
      require(
          !service.canDispatchToExpedition(CHAR_A, PET_SERIAL_1),
          "already-bound pet cannot be dispatched again");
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

    System.out.println(
        "PetAndServantLifecycleRegression PASS: hatch, feed, rollback, evolve, summon/expedition"
            + " mutex, servant mount, and SQLite reopen recovery verified");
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
