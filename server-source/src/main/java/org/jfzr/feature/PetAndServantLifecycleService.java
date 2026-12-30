// 【模块职责】独立管理宠物实例全生命周期（孵化、喂食、经验升级、进化、出战/召回）与随从乘骑状态持久化。
// 【上游入口与下游输出】按需挂载至业务层；统一读写 p19_pet_instance、p19_servant_ride_state 及既有 character_inventory。
// 【线程模型与不变量】所有写操作均经 WriteTxn.withFiveSecondWait 执行，异常直接抛出并自动回滚；同角色至多一只宠物出战且与远征互斥。
// 【安全修改指南（供人类与轻量 AI 阅读）】勿触碰 P12 占位服务或 *Migration*；成长/进化阈值缺乏静态 XML 依据，必须经 LifecycleRules 显式注入。

package org.jfzr.feature;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import org.jfzr.data.Database;

/**
 * Standalone transactional domain service for pet lifecycle progression and servant riding state.
 *
 * <p>Protocol field semantics align with native definitions ({@code pet_serial}/{@code RdbSerial},
 * {@code level}, {@code exp}, {@code satiety}/{@code Durability}, {@code evolve_stage}, {@code
 * shape_id}, {@code PET_TAB=6}, {@code PET_MATERIAL_TAB=8}). Because {@code resource-minimal/} does
 * not ship static XML tables for pet experience curves, satiety caps, or evolution material costs,
 * all numeric thresholds are encapsulated in the explicitly injectable {@link LifecycleRules}.
 */
public final class PetAndServantLifecycleService {
  public static final int PET_TAB = 6;
  public static final int PET_MATERIAL_TAB = 8;

  private static final String TABLE_PET_INSTANCE = "p19_pet_instance";
  private static final String TABLE_SERVANT_RIDE_STATE = "p19_servant_ride_state";
  private static final String TABLE_EXPLORE_PET_BINDING = "p9_explore_pet_binding";

  private final Database db;
  private final LifecycleRules rules;
  private final Clock clock;
  private final ServantAuthorizer defaultAuthorizer;

  public enum Reason {
    INVALID_ARGUMENT,
    DUPLICATE_PET_SERIAL,
    PET_NOT_FOUND,
    INSUFFICIENT_ITEM,
    EVOLVE_REQUIREMENT_NOT_MET,
    TRANSFORM_REQUIREMENT_NOT_MET,
    PET_ON_EXPEDITION,
    SERVANT_NOT_AUTHORIZED,
    DATABASE_ERROR
  }

  public static final class LifecycleException extends RuntimeException {
    private final Reason reason;

    public LifecycleException(Reason reason, String message) {
      super(message);
      this.reason = Objects.requireNonNull(reason, "reason");
    }

    public LifecycleException(Reason reason, String message, Throwable cause) {
      super(message, cause);
      this.reason = Objects.requireNonNull(reason, "reason");
    }

    public Reason reason() {
      return reason;
    }
  }

  public record PetInstance(
      long petSerial,
      long characterId,
      String petId,
      int level,
      long exp,
      int satiety,
      int maxSatiety,
      int evolveStage,
      boolean summoned,
      String shapeId,
      String originalShapeId,
      String talentId,
      int statusPercentage,
      long updatedAt) {
    public PetInstance(
        long petSerial,
        long characterId,
        String petId,
        int level,
        long exp,
        int satiety,
        int maxSatiety,
        int evolveStage,
        boolean summoned,
        String shapeId,
        long updatedAt) {
      this(
          petSerial,
          characterId,
          petId,
          level,
          exp,
          satiety,
          maxSatiety,
          evolveStage,
          summoned,
          shapeId,
          shapeId == null ? "" : shapeId,
          "",
          100,
          updatedAt);
    }
  }

  /** Read-only projection of pet stat multiplier and appearance for character panel/visual sync. */
  public record PetProjection(
      long petSerial,
      String petId,
      int level,
      int evolveStage,
      String effectiveShapeId,
      String originalShapeId,
      String talentId,
      int statusPercentage,
      double statMultiplier) {
    public static PetProjection from(PetInstance pet) {
      String shape =
          pet.shapeId() != null && !pet.shapeId().isEmpty() ? pet.shapeId() : pet.petId();
      return new PetProjection(
          pet.petSerial(),
          pet.petId(),
          pet.level(),
          pet.evolveStage(),
          shape,
          pet.originalShapeId(),
          pet.talentId(),
          pet.statusPercentage(),
          pet.statusPercentage() / 100.0);
    }
  }

  public record ServantRideState(
      long characterId, String servantId, long servantSerial, boolean riding, long updatedAt) {}

  public record MountStatus(
      Optional<ServantRideState> servantRide, boolean ridingServant, boolean townVehicleOwned) {}

  public record EvolveRule(
      int targetStage, int requiredLevel, String materialItemId, int materialCount, long goldCost) {
    public EvolveRule(
        int targetStage, int requiredLevel, String materialItemId, int materialCount) {
      this(targetStage, requiredLevel, materialItemId, materialCount, 0L);
    }

    public EvolveRule {
      if (targetStage <= 0) {
        throw new IllegalArgumentException("targetStage must be positive");
      }
      if (requiredLevel < 1) {
        throw new IllegalArgumentException("requiredLevel must be at least 1");
      }
      if (materialItemId == null || materialItemId.isBlank()) {
        throw new IllegalArgumentException("materialItemId must not be blank");
      }
      if (materialCount <= 0) {
        throw new IllegalArgumentException("materialCount must be positive");
      }
      if (goldCost < 0L) {
        throw new IllegalArgumentException("goldCost must be non-negative");
      }
    }
  }

  /**
   * Explicitly injectable costs and bounds for pet talent transfer, shape change/restore, and
   * status percentage reroll.
   *
   * <p>Note: {@code resource-minimal/} has no static XML tables for these costs or percentage
   * bounds; all defaults are explicitly configurable rather than hardcoded in protocol handlers.
   */
  public record TransformRules(
      String talentTransferMaterialItemId,
      int talentTransferMaterialCount,
      long talentTransferGoldCost,
      String changeShapeMaterialItemId,
      int changeShapeMaterialCount,
      long changeShapeGoldCost,
      String restoreShapeMaterialItemId,
      int restoreShapeMaterialCount,
      long restoreShapeGoldCost,
      String rerollStatMaterialItemId,
      int rerollStatMaterialCount,
      long rerollStatGoldCost,
      int minStatusPercentage,
      int maxStatusPercentage) {
    public TransformRules {
      validateMaterialRule("talentTransfer", talentTransferMaterialItemId, talentTransferMaterialCount, talentTransferGoldCost);
      validateMaterialRule("changeShape", changeShapeMaterialItemId, changeShapeMaterialCount, changeShapeGoldCost);
      validateMaterialRule("restoreShape", restoreShapeMaterialItemId, restoreShapeMaterialCount, restoreShapeGoldCost);
      validateMaterialRule("rerollStat", rerollStatMaterialItemId, rerollStatMaterialCount, rerollStatGoldCost);
      if (minStatusPercentage <= 0 || maxStatusPercentage < minStatusPercentage) {
        throw new IllegalArgumentException("Invalid status percentage bounds");
      }
    }

    private static void validateMaterialRule(String name, String itemId, int count, long gold) {
      if (count < 0 || gold < 0L) {
        throw new IllegalArgumentException(name + " cost must be non-negative");
      }
      if (count > 0 && (itemId == null || itemId.isBlank())) {
        throw new IllegalArgumentException(name + " materialItemId must not be blank");
      }
    }

    /**
     * Explicit fallback rules when no external static XML configuration is supplied.
     *
     * <p>Repository {@code resource-minimal/} has no static XML evidence for these costs or bounds.
     */
    public static TransformRules defaultRules() {
      return new TransformRules(
          "Pet_Talent_Transfer_Stone", 1, 1000L,
          "Pet_Shape_Change_Stone", 1, 500L,
          "Pet_Shape_Restore_Stone", 1, 200L,
          "Pet_Stat_Reroll_Stone", 1, 800L,
          50, 150);
    }
  }

  /**
   * Explicitly injectable progression and evolution thresholds.
   *
   * <p>Note: {@code resource-minimal/} does not contain static XML tables for pet experience
   * thresholds, satiety caps, evolution costs, or transform costs. Callers should inject
   * domain-verified values when external tables are available.
   */
  public record LifecycleRules(
      int maxLevel,
      List<Long> levelExpThresholds,
      int defaultMaxSatiety,
      int defaultInitialSatiety,
      int maxEvolveStage,
      Map<Integer, EvolveRule> evolveRules,
      TransformRules transformRules) {
    public LifecycleRules(
        int maxLevel,
        List<Long> levelExpThresholds,
        int defaultMaxSatiety,
        int defaultInitialSatiety,
        int maxEvolveStage,
        Map<Integer, EvolveRule> evolveRules) {
      this(
          maxLevel,
          levelExpThresholds,
          defaultMaxSatiety,
          defaultInitialSatiety,
          maxEvolveStage,
          evolveRules,
          TransformRules.defaultRules());
    }

    public LifecycleRules {
      if (maxLevel < 1) {
        throw new IllegalArgumentException("maxLevel must be at least 1");
      }
      if (defaultMaxSatiety <= 0) {
        throw new IllegalArgumentException("defaultMaxSatiety must be positive");
      }
      if (defaultInitialSatiety < 0 || defaultInitialSatiety > defaultMaxSatiety) {
        throw new IllegalArgumentException("defaultInitialSatiety out of range");
      }
      if (maxEvolveStage < 0) {
        throw new IllegalArgumentException("maxEvolveStage must be non-negative");
      }
      Objects.requireNonNull(levelExpThresholds, "levelExpThresholds");
      Objects.requireNonNull(evolveRules, "evolveRules");
      Objects.requireNonNull(transformRules, "transformRules");
      if (maxLevel > 1 && levelExpThresholds.size() < maxLevel - 1) {
        throw new IllegalArgumentException(
            "levelExpThresholds must have at least maxLevel - 1 entries");
      }
      for (Long threshold : levelExpThresholds) {
        if (threshold == null || threshold <= 0L) {
          throw new IllegalArgumentException("All levelExpThresholds must be positive");
        }
      }
      Map<Integer, EvolveRule> validatedRules = new LinkedHashMap<>();
      for (Map.Entry<Integer, EvolveRule> entry : evolveRules.entrySet()) {
        Integer stage = entry.getKey();
        EvolveRule rule = entry.getValue();
        if (stage == null || rule == null || stage != rule.targetStage()) {
          throw new IllegalArgumentException("EvolveRule map key must match targetStage");
        }
        if (stage < 1 || stage > maxEvolveStage) {
          throw new IllegalArgumentException("EvolveRule targetStage exceeds maxEvolveStage");
        }
        validatedRules.put(stage, rule);
      }
      levelExpThresholds = List.copyOf(levelExpThresholds);
      evolveRules = Map.copyOf(validatedRules);
    }

    public long expRequiredForNextLevel(int currentLevel) {
      if (currentLevel < 1 || currentLevel >= maxLevel) {
        throw new IllegalArgumentException("No next level threshold for level " + currentLevel);
      }
      return levelExpThresholds.get(currentLevel - 1);
    }

    public Optional<EvolveRule> evolveRuleForStage(int targetStage) {
      return Optional.ofNullable(evolveRules.get(targetStage));
    }

    /**
     * Explicit default rules used when no external static XML configuration is supplied.
     *
     * <p>Repository {@code resource-minimal/} has no static XML evidence for these thresholds.
     */
    public static LifecycleRules defaultRules() {
      List<Long> thresholds = List.of(100L, 250L, 500L, 900L, 1400L, 2000L, 2700L, 3500L, 4500L);
      Map<Integer, EvolveRule> stages = new LinkedHashMap<>();
      stages.put(1, new EvolveRule(1, 5, "Pet_Evolve_Stone_T1", 1, 1000L));
      stages.put(2, new EvolveRule(2, 10, "Pet_Evolve_Stone_T2", 2, 2500L));
      return new LifecycleRules(10, thresholds, 100, 100, 2, stages, TransformRules.defaultRules());
    }
  }

  @FunctionalInterface
  public interface ServantAuthorizer {
    boolean isAuthorized(
        Connection connection, long characterId, String servantId, long servantSerial)
        throws SQLException;
  }

  public PetAndServantLifecycleService(Database db) {
    this(db, LifecycleRules.defaultRules(), Clock.systemUTC(), PetAndServantLifecycleService::defaultServantAuthorizer);
  }

  public PetAndServantLifecycleService(Database db, LifecycleRules rules) {
    this(db, rules, Clock.systemUTC(), PetAndServantLifecycleService::defaultServantAuthorizer);
  }

  public PetAndServantLifecycleService(
      Database db, LifecycleRules rules, Clock clock, ServantAuthorizer defaultAuthorizer) {
    this.db = Objects.requireNonNull(db, "db");
    this.rules = Objects.requireNonNull(rules, "rules");
    this.clock = Objects.requireNonNull(clock, "clock");
    this.defaultAuthorizer = Objects.requireNonNull(defaultAuthorizer, "defaultAuthorizer");
  }

  public LifecycleRules rules() {
    return rules;
  }

  public static void ensureSchema(Database db) {
    Objects.requireNonNull(db, "db");
    try (Connection connection = db.open();
        WriteTxn tx = WriteTxn.withFiveSecondWait(connection)) {
      ensureSchema(connection);
      tx.commit();
    } catch (SQLException ex) {
      throw new LifecycleException(
          Reason.DATABASE_ERROR, "Failed to ensure pet and servant schema", ex);
    }
  }

  public static void ensureSchema(Connection connection) throws SQLException {
    Objects.requireNonNull(connection, "connection");
    try (Statement st = connection.createStatement()) {
      st.execute(
          """
          CREATE TABLE IF NOT EXISTS p19_pet_instance (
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
            original_shape_id TEXT NOT NULL DEFAULT '',
            talent_id TEXT NOT NULL DEFAULT '',
            status_percentage INTEGER NOT NULL DEFAULT 100,
            updated_at INTEGER NOT NULL
          )
          """);
      ensurePetColumn(connection, st, "original_shape_id", "TEXT NOT NULL DEFAULT ''");
      ensurePetColumn(connection, st, "talent_id", "TEXT NOT NULL DEFAULT ''");
      ensurePetColumn(connection, st, "status_percentage", "INTEGER NOT NULL DEFAULT 100");
      st.execute(
          """
          CREATE INDEX IF NOT EXISTS idx_p19_pet_character_summoned
            ON p19_pet_instance(character_id, summoned)
          """);
      st.execute(
          """
          CREATE UNIQUE INDEX IF NOT EXISTS uq_p19_pet_single_summoned
            ON p19_pet_instance(character_id) WHERE summoned = 1
          """);
      st.execute(
          """
          CREATE TABLE IF NOT EXISTS p19_servant_ride_state (
            character_id INTEGER PRIMARY KEY,
            servant_id TEXT NOT NULL,
            servant_serial INTEGER NOT NULL,
            riding INTEGER NOT NULL,
            updated_at INTEGER NOT NULL
          )
          """);
    }
  }

  public PetInstance hatchOrAdoptPet(long characterId, long petSerial, String petId) {
    return hatchOrAdoptPet(
        characterId,
        petSerial,
        petId,
        rules.defaultInitialSatiety(),
        rules.defaultMaxSatiety(),
        "");
  }

  public PetInstance hatchOrAdoptPet(
      long characterId,
      long petSerial,
      String petId,
      int initialSatiety,
      int maxSatiety,
      String shapeId) {
    requirePositive(characterId, "characterId");
    requirePositive(petSerial, "petSerial");
    requireNonBlank(petId, "petId");
    if (maxSatiety <= 0) {
      throw new LifecycleException(Reason.INVALID_ARGUMENT, "maxSatiety must be positive");
    }
    if (initialSatiety < 0 || initialSatiety > maxSatiety) {
      throw new LifecycleException(
          Reason.INVALID_ARGUMENT, "initialSatiety must be between 0 and maxSatiety");
    }
    String normalizedShape = shapeId == null ? "" : shapeId;
    long now = nowEpochSeconds();
    return inWriteTxn(
        connection -> {
          if (petSerialExists(connection, petSerial)) {
            throw new LifecycleException(
                Reason.DUPLICATE_PET_SERIAL, "Duplicate pet_serial: " + petSerial);
          }
          String sql =
              """
              INSERT INTO p19_pet_instance (
                pet_serial, character_id, pet_id, level, exp, satiety, max_satiety,
                evolve_stage, summoned, shape_id, original_shape_id, talent_id,
                status_percentage, updated_at
              ) VALUES (?, ?, ?, 1, 0, ?, ?, 0, 0, ?, ?, '', 100, ?)
              """;
          try (PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setLong(1, petSerial);
            ps.setLong(2, characterId);
            ps.setString(3, petId);
            ps.setInt(4, initialSatiety);
            ps.setInt(5, maxSatiety);
            ps.setString(6, normalizedShape);
            ps.setString(7, normalizedShape);
            ps.setLong(8, now);
            int inserted = ps.executeUpdate();
            if (inserted != 1) {
              throw new LifecycleException(
                  Reason.DATABASE_ERROR, "Failed to insert pet_serial: " + petSerial);
            }
          }
          return new PetInstance(
              petSerial,
              characterId,
              petId,
              1,
              0L,
              initialSatiety,
              maxSatiety,
              0,
              false,
              normalizedShape,
              normalizedShape,
              "",
              100,
              now);
        });
  }

  public PetInstance feedPet(
      long characterId,
      long petSerial,
      String foodItemId,
      int foodCount,
      int satietyGain,
      long expGain) {
    requirePositive(characterId, "characterId");
    requirePositive(petSerial, "petSerial");
    requireNonBlank(foodItemId, "foodItemId");
    if (foodCount <= 0) {
      throw new LifecycleException(Reason.INVALID_ARGUMENT, "foodCount must be positive");
    }
    if (satietyGain < 0 || expGain < 0 || (satietyGain == 0 && expGain == 0L)) {
      throw new LifecycleException(
          Reason.INVALID_ARGUMENT, "Feeding must provide positive satietyGain or expGain");
    }
    long now = nowEpochSeconds();
    return inWriteTxn(
        connection -> {
          PetInstance current = loadOwnedPetOrThrow(connection, characterId, petSerial);
          deductInventoryItemInTx(connection, characterId, foodItemId, foodCount);
          long nextSatietyLong = (long) current.satiety() + (long) satietyGain;
          int nextSatiety = (int) Math.min((long) current.maxSatiety(), nextSatietyLong);
          LevelProgress progress = applyExperience(current.level(), current.exp(), expGain);
          String sql =
              """
              UPDATE p19_pet_instance
                 SET level = ?, exp = ?, satiety = ?, updated_at = ?
               WHERE pet_serial = ? AND character_id = ?
              """;
          try (PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setInt(1, progress.level());
            ps.setLong(2, progress.exp());
            ps.setInt(3, nextSatiety);
            ps.setLong(4, now);
            ps.setLong(5, petSerial);
            ps.setLong(6, characterId);
            if (ps.executeUpdate() != 1) {
              throw new LifecycleException(
                  Reason.DATABASE_ERROR, "Failed to update fed pet: " + petSerial);
            }
          }
          return new PetInstance(
              current.petSerial(),
              current.characterId(),
              current.petId(),
              progress.level(),
              progress.exp(),
              nextSatiety,
              current.maxSatiety(),
              current.evolveStage(),
              current.summoned(),
              current.shapeId(),
              current.originalShapeId(),
              current.talentId(),
              current.statusPercentage(),
              now);
        });
  }

  public PetInstance addExperience(long characterId, long petSerial, long expGain) {
    requirePositive(characterId, "characterId");
    requirePositive(petSerial, "petSerial");
    if (expGain <= 0L) {
      throw new LifecycleException(Reason.INVALID_ARGUMENT, "expGain must be positive");
    }
    long now = nowEpochSeconds();
    return inWriteTxn(
        connection -> {
          PetInstance current = loadOwnedPetOrThrow(connection, characterId, petSerial);
          LevelProgress progress = applyExperience(current.level(), current.exp(), expGain);
          String sql =
              """
              UPDATE p19_pet_instance
                 SET level = ?, exp = ?, updated_at = ?
               WHERE pet_serial = ? AND character_id = ?
              """;
          try (PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setInt(1, progress.level());
            ps.setLong(2, progress.exp());
            ps.setLong(3, now);
            ps.setLong(4, petSerial);
            ps.setLong(5, characterId);
            if (ps.executeUpdate() != 1) {
              throw new LifecycleException(
                  Reason.DATABASE_ERROR, "Failed to update pet experience: " + petSerial);
            }
          }
          return new PetInstance(
              current.petSerial(),
              current.characterId(),
              current.petId(),
              progress.level(),
              progress.exp(),
              current.satiety(),
              current.maxSatiety(),
              current.evolveStage(),
              current.summoned(),
              current.shapeId(),
              current.originalShapeId(),
              current.talentId(),
              current.statusPercentage(),
              now);
        });
  }

  public PetInstance evolvePet(long characterId, long petSerial) {
    return evolvePet(characterId, petSerial, null);
  }

  public PetInstance evolvePet(long characterId, long petSerial, String newShapeId) {
    requirePositive(characterId, "characterId");
    requirePositive(petSerial, "petSerial");
    long now = nowEpochSeconds();
    return inWriteTxn(
        connection -> {
          PetInstance current = loadOwnedPetOrThrow(connection, characterId, petSerial);
          int nextStage = current.evolveStage() + 1;
          if (nextStage > rules.maxEvolveStage()) {
            throw new LifecycleException(
                Reason.EVOLVE_REQUIREMENT_NOT_MET,
                "Pet already at max evolve stage: " + current.evolveStage());
          }
          EvolveRule rule =
              rules
                  .evolveRuleForStage(nextStage)
                  .orElseThrow(
                      () ->
                          new LifecycleException(
                              Reason.EVOLVE_REQUIREMENT_NOT_MET,
                              "No evolve rule configured for stage " + nextStage));
          if (current.level() < rule.requiredLevel()) {
            throw new LifecycleException(
                Reason.EVOLVE_REQUIREMENT_NOT_MET,
                "Pet level " + current.level() + " below required level " + rule.requiredLevel());
          }
          deductInventoryItemInTx(
              connection, characterId, rule.materialItemId(), rule.materialCount());
          String effectiveShape = newShapeId == null ? current.shapeId() : newShapeId;
          String sql =
              """
              UPDATE p19_pet_instance
                 SET evolve_stage = ?, shape_id = ?, updated_at = ?
               WHERE pet_serial = ? AND character_id = ?
              """;
          try (PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setInt(1, nextStage);
            ps.setString(2, effectiveShape);
            ps.setLong(3, now);
            ps.setLong(4, petSerial);
            ps.setLong(5, characterId);
            if (ps.executeUpdate() != 1) {
              throw new LifecycleException(
                  Reason.DATABASE_ERROR, "Failed to update evolved pet: " + petSerial);
            }
          }
          return new PetInstance(
              current.petSerial(),
              current.characterId(),
              current.petId(),
              current.level(),
              current.exp(),
              current.satiety(),
              current.maxSatiety(),
              nextStage,
              current.summoned(),
              effectiveShape,
              current.originalShapeId(),
              current.talentId(),
              current.statusPercentage(),
              now);
        });
  }

  public PetInstance setSummoned(long characterId, long petSerial, boolean summoned) {
    requirePositive(characterId, "characterId");
    requirePositive(petSerial, "petSerial");
    long now = nowEpochSeconds();
    return inWriteTxn(
        connection -> {
          PetInstance current = loadOwnedPetOrThrow(connection, characterId, petSerial);
          if (summoned) {
            if (isPetInExpedition(connection, petSerial)) {
              throw new LifecycleException(
                  Reason.PET_ON_EXPEDITION,
                  "Pet is currently bound to an active expedition: " + petSerial);
            }
            String recallOthersSql =
                """
                UPDATE p19_pet_instance
                   SET summoned = 0, updated_at = ?
                 WHERE character_id = ? AND summoned = 1 AND pet_serial <> ?
                """;
            try (PreparedStatement ps = connection.prepareStatement(recallOthersSql)) {
              ps.setLong(1, now);
              ps.setLong(2, characterId);
              ps.setLong(3, petSerial);
              ps.executeUpdate();
            }
          }
          String updateTargetSql =
              """
              UPDATE p19_pet_instance
                 SET summoned = ?, updated_at = ?
               WHERE pet_serial = ? AND character_id = ?
              """;
          try (PreparedStatement ps = connection.prepareStatement(updateTargetSql)) {
            ps.setInt(1, summoned ? 1 : 0);
            ps.setLong(2, now);
            ps.setLong(3, petSerial);
            ps.setLong(4, characterId);
            if (ps.executeUpdate() != 1) {
              throw new LifecycleException(
                  Reason.DATABASE_ERROR, "Failed to update pet summon state: " + petSerial);
            }
          }
          return new PetInstance(
              current.petSerial(),
              current.characterId(),
              current.petId(),
              current.level(),
              current.exp(),
              current.satiety(),
              current.maxSatiety(),
              current.evolveStage(),
              summoned,
              current.shapeId(),
              current.originalShapeId(),
              current.talentId(),
              current.statusPercentage(),
              now);
        });
  }

  public PetInstance setPetTalent(long characterId, long petSerial, String talentId) {
    requirePositive(characterId, "characterId");
    requirePositive(petSerial, "petSerial");
    String normalized = talentId == null ? "" : talentId.trim();
    long now = nowEpochSeconds();
    return inWriteTxn(
        connection -> {
          PetInstance current = loadOwnedPetOrThrow(connection, characterId, petSerial);
          String sql =
              """
              UPDATE p19_pet_instance
                 SET talent_id = ?, updated_at = ?
               WHERE pet_serial = ? AND character_id = ?
              """;
          try (PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setString(1, normalized);
            ps.setLong(2, now);
            ps.setLong(3, petSerial);
            ps.setLong(4, characterId);
            if (ps.executeUpdate() != 1) {
              throw new LifecycleException(
                  Reason.DATABASE_ERROR, "Failed to update pet talent: " + petSerial);
            }
          }
          return new PetInstance(
              current.petSerial(),
              current.characterId(),
              current.petId(),
              current.level(),
              current.exp(),
              current.satiety(),
              current.maxSatiety(),
              current.evolveStage(),
              current.summoned(),
              current.shapeId(),
              current.originalShapeId(),
              normalized,
              current.statusPercentage(),
              now);
        });
  }

  public static Optional<PetInstance> getPetInTx(
      Connection connection, long characterId, long petSerial) throws SQLException {
    if (characterId <= 0L || petSerial <= 0L || !tableExists(connection, TABLE_PET_INSTANCE)) {
      return Optional.empty();
    }
    return findOwnedPet(connection, characterId, petSerial);
  }

  public static boolean isPetInExpeditionInTx(Connection connection, long petSerial)
      throws SQLException {
    return petSerial > 0L && isPetInExpedition(connection, petSerial);
  }

  public static PetInstance evolvePetInTx(
      Connection connection,
      long characterId,
      long petSerial,
      String newShapeId,
      LifecycleRules activeRules,
      long nowEpochSeconds)
      throws SQLException {
    requirePositive(characterId, "characterId");
    requirePositive(petSerial, "petSerial");
    Objects.requireNonNull(activeRules, "activeRules");
    PetInstance current = loadOwnedPetOrThrow(connection, characterId, petSerial);
    assertNotOnExpedition(connection, petSerial);
    int nextStage = current.evolveStage() + 1;
    if (nextStage > activeRules.maxEvolveStage()) {
      throw new LifecycleException(
          Reason.EVOLVE_REQUIREMENT_NOT_MET,
          "Pet already at max evolve stage: " + current.evolveStage());
    }
    EvolveRule rule =
        activeRules
            .evolveRuleForStage(nextStage)
            .orElseThrow(
                () ->
                    new LifecycleException(
                        Reason.EVOLVE_REQUIREMENT_NOT_MET,
                        "No evolve rule configured for stage " + nextStage));
    if (current.level() < rule.requiredLevel()) {
      throw new LifecycleException(
          Reason.EVOLVE_REQUIREMENT_NOT_MET,
          "Pet level " + current.level() + " below required level " + rule.requiredLevel());
    }
    String effectiveShape =
        newShapeId == null || newShapeId.isBlank() ? current.shapeId() : newShapeId.trim();
    String sql =
        """
        UPDATE p19_pet_instance
           SET evolve_stage = ?, shape_id = ?, updated_at = ?
         WHERE pet_serial = ? AND character_id = ?
        """;
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setInt(1, nextStage);
      ps.setString(2, effectiveShape);
      ps.setLong(3, nowEpochSeconds);
      ps.setLong(4, petSerial);
      ps.setLong(5, characterId);
      if (ps.executeUpdate() != 1) {
        throw new LifecycleException(
            Reason.DATABASE_ERROR, "Failed to update evolved pet: " + petSerial);
      }
    }
    return new PetInstance(
        current.petSerial(),
        current.characterId(),
        current.petId(),
        current.level(),
        current.exp(),
        current.satiety(),
        current.maxSatiety(),
        nextStage,
        current.summoned(),
        effectiveShape,
        current.originalShapeId(),
        current.talentId(),
        current.statusPercentage(),
        nowEpochSeconds);
  }

  public static PetInstance transferPetTalentInTx(
      Connection connection,
      long characterId,
      long sourcePetSerial,
      long targetPetSerial,
      long nowEpochSeconds)
      throws SQLException {
    requirePositive(characterId, "characterId");
    requirePositive(sourcePetSerial, "sourcePetSerial");
    requirePositive(targetPetSerial, "targetPetSerial");
    if (sourcePetSerial == targetPetSerial) {
      throw new LifecycleException(
          Reason.INVALID_ARGUMENT, "Source and target pet serials must differ");
    }
    PetInstance source = loadOwnedPetOrThrow(connection, characterId, sourcePetSerial);
    PetInstance target = loadOwnedPetOrThrow(connection, characterId, targetPetSerial);
    assertNotOnExpedition(connection, sourcePetSerial);
    assertNotOnExpedition(connection, targetPetSerial);
    if (source.talentId() == null || source.talentId().isBlank()) {
      throw new LifecycleException(
          Reason.TRANSFORM_REQUIREMENT_NOT_MET,
          "Source pet has no talent to transfer: " + sourcePetSerial);
    }
    String updateSql =
        """
        UPDATE p19_pet_instance
           SET talent_id = ?, updated_at = ?
         WHERE pet_serial = ? AND character_id = ?
        """;
    try (PreparedStatement clearSource = connection.prepareStatement(updateSql)) {
      clearSource.setString(1, "");
      clearSource.setLong(2, nowEpochSeconds);
      clearSource.setLong(3, sourcePetSerial);
      clearSource.setLong(4, characterId);
      if (clearSource.executeUpdate() != 1) {
        throw new LifecycleException(
            Reason.DATABASE_ERROR, "Failed to clear source pet talent: " + sourcePetSerial);
      }
    }
    try (PreparedStatement applyTarget = connection.prepareStatement(updateSql)) {
      applyTarget.setString(1, source.talentId());
      applyTarget.setLong(2, nowEpochSeconds);
      applyTarget.setLong(3, targetPetSerial);
      applyTarget.setLong(4, characterId);
      if (applyTarget.executeUpdate() != 1) {
        throw new LifecycleException(
            Reason.DATABASE_ERROR, "Failed to apply target pet talent: " + targetPetSerial);
      }
    }
    return new PetInstance(
        target.petSerial(),
        target.characterId(),
        target.petId(),
        target.level(),
        target.exp(),
        target.satiety(),
        target.maxSatiety(),
        target.evolveStage(),
        target.summoned(),
        target.shapeId(),
        target.originalShapeId(),
        source.talentId(),
        target.statusPercentage(),
        nowEpochSeconds);
  }

  public static PetInstance changePetShapeInTx(
      Connection connection,
      long characterId,
      long petSerial,
      String newShapeId,
      long nowEpochSeconds)
      throws SQLException {
    requirePositive(characterId, "characterId");
    requirePositive(petSerial, "petSerial");
    requireNonBlank(newShapeId, "newShapeId");
    String normalized = newShapeId.trim();
    PetInstance current = loadOwnedPetOrThrow(connection, characterId, petSerial);
    assertNotOnExpedition(connection, petSerial);
    if (normalized.equals(current.shapeId())) {
      throw new LifecycleException(
          Reason.TRANSFORM_REQUIREMENT_NOT_MET,
          "Pet already has shape: " + normalized);
    }
    String sql =
        """
        UPDATE p19_pet_instance
           SET shape_id = ?, updated_at = ?
         WHERE pet_serial = ? AND character_id = ?
        """;
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setString(1, normalized);
      ps.setLong(2, nowEpochSeconds);
      ps.setLong(3, petSerial);
      ps.setLong(4, characterId);
      if (ps.executeUpdate() != 1) {
        throw new LifecycleException(
            Reason.DATABASE_ERROR, "Failed to change pet shape: " + petSerial);
      }
    }
    return new PetInstance(
        current.petSerial(),
        current.characterId(),
        current.petId(),
        current.level(),
        current.exp(),
        current.satiety(),
        current.maxSatiety(),
        current.evolveStage(),
        current.summoned(),
        normalized,
        current.originalShapeId(),
        current.talentId(),
        current.statusPercentage(),
        nowEpochSeconds);
  }

  public static PetInstance restorePetShapeInTx(
      Connection connection, long characterId, long petSerial, long nowEpochSeconds)
      throws SQLException {
    requirePositive(characterId, "characterId");
    requirePositive(petSerial, "petSerial");
    PetInstance current = loadOwnedPetOrThrow(connection, characterId, petSerial);
    assertNotOnExpedition(connection, petSerial);
    String original = current.originalShapeId() == null ? "" : current.originalShapeId();
    if (original.equals(current.shapeId())) {
      throw new LifecycleException(
          Reason.TRANSFORM_REQUIREMENT_NOT_MET,
          "Pet is already in its original shape: " + petSerial);
    }
    String sql =
        """
        UPDATE p19_pet_instance
           SET shape_id = ?, updated_at = ?
         WHERE pet_serial = ? AND character_id = ?
        """;
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setString(1, original);
      ps.setLong(2, nowEpochSeconds);
      ps.setLong(3, petSerial);
      ps.setLong(4, characterId);
      if (ps.executeUpdate() != 1) {
        throw new LifecycleException(
            Reason.DATABASE_ERROR, "Failed to restore pet shape: " + petSerial);
      }
    }
    return new PetInstance(
        current.petSerial(),
        current.characterId(),
        current.petId(),
        current.level(),
        current.exp(),
        current.satiety(),
        current.maxSatiety(),
        current.evolveStage(),
        current.summoned(),
        original,
        original,
        current.talentId(),
        current.statusPercentage(),
        nowEpochSeconds);
  }

  public static PetInstance changePetStatusPercentageInTx(
      Connection connection,
      long characterId,
      long petSerial,
      int newPercentage,
      TransformRules transformRules,
      long nowEpochSeconds)
      throws SQLException {
    requirePositive(characterId, "characterId");
    requirePositive(petSerial, "petSerial");
    Objects.requireNonNull(transformRules, "transformRules");
    if (newPercentage < transformRules.minStatusPercentage()
        || newPercentage > transformRules.maxStatusPercentage()) {
      throw new LifecycleException(
          Reason.INVALID_ARGUMENT,
          "Status percentage out of configured bounds: " + newPercentage);
    }
    PetInstance current = loadOwnedPetOrThrow(connection, characterId, petSerial);
    assertNotOnExpedition(connection, petSerial);
    String sql =
        """
        UPDATE p19_pet_instance
           SET status_percentage = ?, updated_at = ?
         WHERE pet_serial = ? AND character_id = ?
        """;
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setInt(1, newPercentage);
      ps.setLong(2, nowEpochSeconds);
      ps.setLong(3, petSerial);
      ps.setLong(4, characterId);
      if (ps.executeUpdate() != 1) {
        throw new LifecycleException(
            Reason.DATABASE_ERROR, "Failed to update pet status percentage: " + petSerial);
      }
    }
    return new PetInstance(
        current.petSerial(),
        current.characterId(),
        current.petId(),
        current.level(),
        current.exp(),
        current.satiety(),
        current.maxSatiety(),
        current.evolveStage(),
        current.summoned(),
        current.shapeId(),
        current.originalShapeId(),
        current.talentId(),
        newPercentage,
        nowEpochSeconds);
  }

  public Optional<PetProjection> getPetProjection(long characterId, long petSerial) {
    return getPet(characterId, petSerial).map(PetProjection::from);
  }

  public Optional<PetProjection> getActivePetProjection(long characterId) {
    return getActivePet(characterId).map(PetProjection::from);
  }

  public List<PetInstance> listPets(long characterId) {
    requirePositive(characterId, "characterId");
    try (Connection connection = db.open()) {
      if (!tableExists(connection, TABLE_PET_INSTANCE)) {
        return List.of();
      }
      String sql =
          """
          SELECT pet_serial, character_id, pet_id, level, exp, satiety, max_satiety,
                 evolve_stage, summoned, shape_id, original_shape_id, talent_id,
                 status_percentage, updated_at
            FROM p19_pet_instance
           WHERE character_id = ?
           ORDER BY pet_serial ASC
          """;
      List<PetInstance> result = new ArrayList<>();
      try (PreparedStatement ps = connection.prepareStatement(sql)) {
        ps.setLong(1, characterId);
        try (ResultSet rs = ps.executeQuery()) {
          while (rs.next()) {
            result.add(readPetRow(rs));
          }
        }
      }
      return List.copyOf(result);
    } catch (SQLException ex) {
      throw new LifecycleException(
          Reason.DATABASE_ERROR, "Failed to list pets for character " + characterId, ex);
    }
  }

  public Optional<PetInstance> getPet(long characterId, long petSerial) {
    requirePositive(characterId, "characterId");
    requirePositive(petSerial, "petSerial");
    try (Connection connection = db.open()) {
      if (!tableExists(connection, TABLE_PET_INSTANCE)) {
        return Optional.empty();
      }
      return findOwnedPet(connection, characterId, petSerial);
    } catch (SQLException ex) {
      throw new LifecycleException(
          Reason.DATABASE_ERROR, "Failed to query pet " + petSerial, ex);
    }
  }

  public Optional<PetInstance> getActivePet(long characterId) {
    requirePositive(characterId, "characterId");
    try (Connection connection = db.open()) {
      if (!tableExists(connection, TABLE_PET_INSTANCE)) {
        return Optional.empty();
      }
      String sql =
          """
          SELECT pet_serial, character_id, pet_id, level, exp, satiety, max_satiety,
                 evolve_stage, summoned, shape_id, original_shape_id, talent_id,
                 status_percentage, updated_at
            FROM p19_pet_instance
           WHERE character_id = ? AND summoned = 1
           LIMIT 1
          """;
      try (PreparedStatement ps = connection.prepareStatement(sql)) {
        ps.setLong(1, characterId);
        try (ResultSet rs = ps.executeQuery()) {
          if (!rs.next()) {
            return Optional.empty();
          }
          return Optional.of(readPetRow(rs));
        }
      }
    } catch (SQLException ex) {
      throw new LifecycleException(
          Reason.DATABASE_ERROR, "Failed to query active pet for character " + characterId, ex);
    }
  }

  public List<Long> activePetSerials(long characterId) {
    Optional<PetInstance> active = getActivePet(characterId);
    if (active.isEmpty()) {
      return List.of();
    }
    return List.of(active.get().petSerial());
  }

  public boolean canDispatchToExpedition(long characterId, long petSerial) {
    requirePositive(characterId, "characterId");
    requirePositive(petSerial, "petSerial");
    try (Connection connection = db.open()) {
      if (!tableExists(connection, TABLE_PET_INSTANCE)) {
        return false;
      }
      Optional<PetInstance> pet = findOwnedPet(connection, characterId, petSerial);
      if (pet.isEmpty()) {
        return false;
      }
      if (pet.get().summoned()) {
        return false;
      }
      return !isPetInExpedition(connection, petSerial);
    } catch (SQLException ex) {
      throw new LifecycleException(
          Reason.DATABASE_ERROR, "Failed to check expedition eligibility for pet " + petSerial, ex);
    }
  }

  public ServantRideState mountServant(long characterId, String servantId, long servantSerial) {
    return mountServant(characterId, servantId, servantSerial, defaultAuthorizer);
  }

  public ServantRideState mountServant(
      long characterId, String servantId, long servantSerial, ServantAuthorizer authorizer) {
    requirePositive(characterId, "characterId");
    requireNonBlank(servantId, "servantId");
    requirePositive(servantSerial, "servantSerial");
    Objects.requireNonNull(authorizer, "authorizer");
    long now = nowEpochSeconds();
    return inWriteTxn(
        connection -> {
          if (!authorizer.isAuthorized(connection, characterId, servantId, servantSerial)) {
            throw new LifecycleException(
                Reason.SERVANT_NOT_AUTHORIZED,
                "Character " + characterId + " is not authorized to mount servant " + servantId);
          }
          if (isPetInExpedition(connection, servantSerial)) {
            throw new LifecycleException(
                Reason.PET_ON_EXPEDITION,
                "Servant/pet is currently bound to an active expedition: " + servantSerial);
          }
          String sql =
              """
              INSERT INTO p19_servant_ride_state (
                character_id, servant_id, servant_serial, riding, updated_at
              ) VALUES (?, ?, ?, 1, ?)
              ON CONFLICT(character_id) DO UPDATE SET
                servant_id = excluded.servant_id,
                servant_serial = excluded.servant_serial,
                riding = 1,
                updated_at = excluded.updated_at
              """;
          try (PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setLong(1, characterId);
            ps.setString(2, servantId);
            ps.setLong(3, servantSerial);
            ps.setLong(4, now);
            if (ps.executeUpdate() != 1) {
              throw new LifecycleException(
                  Reason.DATABASE_ERROR,
                  "Failed to persist servant ride state for character " + characterId);
            }
          }
          return new ServantRideState(characterId, servantId, servantSerial, true, now);
        });
  }

  public ServantRideState dismountServant(long characterId) {
    requirePositive(characterId, "characterId");
    long now = nowEpochSeconds();
    return inWriteTxn(
        connection -> {
          Optional<ServantRideState> existing = findServantRideState(connection, characterId);
          if (existing.isEmpty()) {
            return new ServantRideState(characterId, "", 0L, false, now);
          }
          String sql =
              """
              UPDATE p19_servant_ride_state
                 SET riding = 0, updated_at = ?
               WHERE character_id = ?
              """;
          try (PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setLong(1, now);
            ps.setLong(2, characterId);
            if (ps.executeUpdate() != 1) {
              throw new LifecycleException(
                  Reason.DATABASE_ERROR,
                  "Failed to dismount servant for character " + characterId);
            }
          }
          ServantRideState prior = existing.get();
          return new ServantRideState(
              characterId, prior.servantId(), prior.servantSerial(), false, now);
        });
  }

  public Optional<ServantRideState> getServantRideState(long characterId) {
    requirePositive(characterId, "characterId");
    try (Connection connection = db.open()) {
      if (!tableExists(connection, TABLE_SERVANT_RIDE_STATE)) {
        return Optional.empty();
      }
      return findServantRideState(connection, characterId);
    } catch (SQLException ex) {
      throw new LifecycleException(
          Reason.DATABASE_ERROR,
          "Failed to query servant ride state for character " + characterId,
          ex);
    }
  }

  public MountStatus getMountStatus(long characterId, int townVehicleHash) {
    requirePositive(characterId, "characterId");
    Optional<ServantRideState> servantRide = getServantRideState(characterId);
    boolean ridingServant = servantRide.isPresent() && servantRide.get().riding();
    boolean vehicleOwned =
        townVehicleHash != 0 && VehicleValidationService.ownsVehicleHash(db, characterId, townVehicleHash);
    return new MountStatus(servantRide, ridingServant, vehicleOwned);
  }

  private record LevelProgress(int level, long exp) {}

  private LevelProgress applyExperience(int startLevel, long startExp, long expGain) {
    if (expGain == 0L) {
      return new LevelProgress(startLevel, startExp);
    }
    if (startLevel >= rules.maxLevel()) {
      return new LevelProgress(rules.maxLevel(), 0L);
    }
    int level = startLevel;
    long exp;
    try {
      exp = Math.addExact(startExp, expGain);
    } catch (ArithmeticException overflow) {
      throw new LifecycleException(Reason.INVALID_ARGUMENT, "Experience arithmetic overflow", overflow);
    }
    while (level < rules.maxLevel()) {
      long required = rules.expRequiredForNextLevel(level);
      if (exp < required) {
        break;
      }
      exp -= required;
      level++;
    }
    if (level >= rules.maxLevel()) {
      return new LevelProgress(rules.maxLevel(), 0L);
    }
    return new LevelProgress(level, exp);
  }

  private record InventoryStack(long rowId, int stackCount) {}

  private static void deductInventoryItemInTx(
      Connection connection, long characterId, String itemId, int requiredCount) throws SQLException {
    String querySql =
        """
        SELECT id, stack_count
          FROM character_inventory
         WHERE character_id = ? AND item_id = ? AND equipped = 0 AND stack_count > 0
         ORDER BY slot_index ASC, id ASC
        """;
    List<InventoryStack> stacks = new ArrayList<>();
    long totalAvailable = 0L;
    try (PreparedStatement ps = connection.prepareStatement(querySql)) {
      ps.setLong(1, characterId);
      ps.setString(2, itemId);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          int count = rs.getInt(2);
          stacks.add(new InventoryStack(rs.getLong(1), count));
          totalAvailable += count;
        }
      }
    }
    if (totalAvailable < requiredCount) {
      throw new LifecycleException(
          Reason.INSUFFICIENT_ITEM,
          "Insufficient item " + itemId + ": required=" + requiredCount + ", available=" + totalAvailable);
    }
    int remaining = requiredCount;
    for (InventoryStack stack : stacks) {
      if (remaining == 0) {
        break;
      }
      if (stack.stackCount() <= remaining) {
        String deleteSql =
            """
            DELETE FROM character_inventory
             WHERE id = ? AND character_id = ? AND equipped = 0 AND stack_count = ?
            """;
        try (PreparedStatement delete = connection.prepareStatement(deleteSql)) {
          delete.setLong(1, stack.rowId());
          delete.setLong(2, characterId);
          delete.setInt(3, stack.stackCount());
          if (delete.executeUpdate() != 1) {
            throw new LifecycleException(
                Reason.INSUFFICIENT_ITEM,
                "Concurrent inventory modification while deleting stack " + stack.rowId());
          }
        }
        remaining -= stack.stackCount();
      } else {
        String updateSql =
            """
            UPDATE character_inventory
               SET stack_count = stack_count - ?
             WHERE id = ? AND character_id = ? AND equipped = 0 AND stack_count >= ?
            """;
        try (PreparedStatement update = connection.prepareStatement(updateSql)) {
          update.setInt(1, remaining);
          update.setLong(2, stack.rowId());
          update.setLong(3, characterId);
          update.setInt(4, remaining);
          if (update.executeUpdate() != 1) {
            throw new LifecycleException(
                Reason.INSUFFICIENT_ITEM,
                "Concurrent inventory modification while deducting stack " + stack.rowId());
          }
        }
        remaining = 0;
      }
    }
  }

  private static boolean defaultServantAuthorizer(
      Connection connection, long characterId, String servantId, long servantSerial)
      throws SQLException {
    String petSql =
        """
        SELECT 1
          FROM p19_pet_instance
         WHERE pet_serial = ? AND character_id = ? AND pet_id = ?
         LIMIT 1
        """;
    try (PreparedStatement ps = connection.prepareStatement(petSql)) {
      ps.setLong(1, servantSerial);
      ps.setLong(2, characterId);
      ps.setString(3, servantId);
      try (ResultSet rs = ps.executeQuery()) {
        if (rs.next()) {
          return true;
        }
      }
    }
    long accountId = lookupAccountId(connection, characterId);
    if (accountId <= 0L) {
      return false;
    }
    if (tableExists(connection, "p4_account_collection")) {
      String collectionSql =
          """
          SELECT 1
            FROM p4_account_collection
           WHERE account_id = ? AND collection_id = ? AND category IN ('SERVANT', 'PET', 'VEHICLE')
           LIMIT 1
          """;
      try (PreparedStatement ps = connection.prepareStatement(collectionSql)) {
        ps.setLong(1, accountId);
        ps.setString(2, servantId);
        try (ResultSet rs = ps.executeQuery()) {
          if (rs.next()) {
            return true;
          }
        }
      }
    }
    if (tableExists(connection, "p14_permanent_vehicle")) {
      String vehicleSql =
          """
          SELECT 1
            FROM p14_permanent_vehicle
           WHERE account_id = ? AND vehicle_id = ?
           LIMIT 1
          """;
      try (PreparedStatement ps = connection.prepareStatement(vehicleSql)) {
        ps.setLong(1, accountId);
        ps.setString(2, servantId);
        try (ResultSet rs = ps.executeQuery()) {
          if (rs.next()) {
            return true;
          }
        }
      }
    }
    return false;
  }

  private static long lookupAccountId(Connection connection, long characterId) throws SQLException {
    if (!tableExists(connection, "game_character")) {
      return -1L;
    }
    String sql = "SELECT account_id FROM game_character WHERE id = ? AND delete_at IS NULL";
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return -1L;
        }
        return rs.getLong(1);
      }
    }
  }

  private static boolean isPetInExpedition(Connection connection, long petSerial) throws SQLException {
    if (!tableExists(connection, TABLE_EXPLORE_PET_BINDING)) {
      return false;
    }
    String sql = "SELECT 1 FROM p9_explore_pet_binding WHERE pet_serial = ? LIMIT 1";
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setLong(1, petSerial);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static boolean petSerialExists(Connection connection, long petSerial) throws SQLException {
    String sql = "SELECT 1 FROM p19_pet_instance WHERE pet_serial = ? LIMIT 1";
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setLong(1, petSerial);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static PetInstance loadOwnedPetOrThrow(
      Connection connection, long characterId, long petSerial) throws SQLException {
    return findOwnedPet(connection, characterId, petSerial)
        .orElseThrow(
            () ->
                new LifecycleException(
                    Reason.PET_NOT_FOUND,
                    "Pet not found for character " + characterId + ": " + petSerial));
  }

  private static void assertNotOnExpedition(Connection connection, long petSerial)
      throws SQLException {
    if (isPetInExpedition(connection, petSerial)) {
      throw new LifecycleException(
          Reason.PET_ON_EXPEDITION,
          "Pet is currently bound to an active expedition: " + petSerial);
    }
  }

  private static void ensurePetColumn(
      Connection connection, Statement statement, String columnName, String definition)
      throws SQLException {
    if (!columnExists(connection, TABLE_PET_INSTANCE, columnName)) {
      statement.execute(
          "ALTER TABLE " + TABLE_PET_INSTANCE + " ADD COLUMN " + columnName + " " + definition);
    }
  }

  private static boolean columnExists(
      Connection connection, String tableName, String columnName) throws SQLException {
    try (PreparedStatement ps = connection.prepareStatement("PRAGMA table_info(" + tableName + ")");
        ResultSet rs = ps.executeQuery()) {
      while (rs.next()) {
        if (columnName.equalsIgnoreCase(rs.getString(2))) {
          return true;
        }
      }
      return false;
    }
  }

  private static Optional<PetInstance> findOwnedPet(
      Connection connection, long characterId, long petSerial) throws SQLException {
    String sql =
        """
        SELECT pet_serial, character_id, pet_id, level, exp, satiety, max_satiety,
               evolve_stage, summoned, shape_id, original_shape_id, talent_id,
               status_percentage, updated_at
          FROM p19_pet_instance
         WHERE pet_serial = ? AND character_id = ?
         LIMIT 1
        """;
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setLong(1, petSerial);
      ps.setLong(2, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return Optional.empty();
        }
        return Optional.of(readPetRow(rs));
      }
    }
  }

  private static Optional<ServantRideState> findServantRideState(
      Connection connection, long characterId) throws SQLException {
    String sql =
        """
        SELECT character_id, servant_id, servant_serial, riding, updated_at
          FROM p19_servant_ride_state
         WHERE character_id = ?
         LIMIT 1
        """;
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return Optional.empty();
        }
        return Optional.of(
            new ServantRideState(
                rs.getLong(1),
                rs.getString(2),
                rs.getLong(3),
                rs.getInt(4) != 0,
                rs.getLong(5)));
      }
    }
  }

  private static PetInstance readPetRow(ResultSet rs) throws SQLException {
    return new PetInstance(
        rs.getLong(1),
        rs.getLong(2),
        rs.getString(3),
        rs.getInt(4),
        rs.getLong(5),
        rs.getInt(6),
        rs.getInt(7),
        rs.getInt(8),
        rs.getInt(9) != 0,
        rs.getString(10),
        rs.getString(11),
        rs.getString(12),
        rs.getInt(13),
        rs.getLong(14));
  }

  private static boolean tableExists(Connection connection, String tableName) throws SQLException {
    String sql = "SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = ? LIMIT 1";
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setString(1, tableName);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  @FunctionalInterface
  private interface TxAction<T> {
    T run(Connection connection) throws SQLException;
  }

  private <T> T inWriteTxn(TxAction<T> action) {
    try (Connection connection = db.open();
        WriteTxn tx = WriteTxn.withFiveSecondWait(connection)) {
      ensureSchema(connection);
      T result = action.run(connection);
      tx.commit();
      return result;
    } catch (SQLException ex) {
      throw new LifecycleException(Reason.DATABASE_ERROR, "Pet/servant transaction failed", ex);
    }
  }

  private long nowEpochSeconds() {
    return clock.instant().getEpochSecond();
  }

  private static void requirePositive(long value, String fieldName) {
    if (value <= 0L) {
      throw new LifecycleException(Reason.INVALID_ARGUMENT, fieldName + " must be positive");
    }
  }

  private static void requireNonBlank(String value, String fieldName) {
    if (value == null || value.isBlank()) {
      throw new LifecycleException(Reason.INVALID_ARGUMENT, fieldName + " must not be blank");
    }
  }
}
