// 【模块职责】独立管理宠物实例全生命周期（孵化、喂食、经验升级、进化、天赋转移、换形/复原、属性重洗、出战/召回、战力投影）与随从乘骑状态持久化。
// 【上游入口与下游输出】支持独立事务或经 *InTx 嵌入外层 SQLite 事务（如 P12WaveStateDao.runAtomic）；统一读写 p19_pet_instance、p19_servant_ride_state 及既有 character_inventory。
// 【线程模型与不变量】独立写操作经 WriteTxn.withFiveSecondWait 执行，*InTx 复用调用方 Connection，异常直接抛出并触发回滚；同角色至多一只宠物出战且与远征互斥。
// 【安全修改指南（供人类与轻量 AI 阅读）】勿触碰 *Migration*、StockPetExpeditions 或角色主编码器；成长/进化/天赋/换形/重洗/属性投影规则缺乏静态 XML 依据，必须经 LifecycleRules 显式注入。

package org.jfzr.feature;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.IntSupplier;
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
    PET_ON_EXPEDITION,
    SERVANT_NOT_AUTHORIZED,
    INVALID_TALENT_SLOT,
    SHAPE_ALREADY_BASE,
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
      long updatedAt,
      String baseShapeId,
      String talentData,
      int statusPercentage) {
    public PetInstance {
      shapeId = shapeId == null ? "" : shapeId;
      baseShapeId = baseShapeId == null ? "" : baseShapeId;
      talentData = talentData == null ? "" : talentData;
    }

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
          updatedAt,
          shapeId == null ? "" : shapeId,
          "",
          100);
    }

    public boolean isShapeApplied() {
      return !shapeId.equals(baseShapeId);
    }
  }

  public record PetStatBonusSummary(
      int attackBonus, int defenseBonus, int maxHpBonus, int combatPowerBonus) {}

  public record ActivePetProjection(
      long petSerial,
      String petId,
      int level,
      long exp,
      int evolveStage,
      String baseShapeId,
      String shapeId,
      boolean isShapeApplied,
      int statusPercentage,
      String talentData,
      PetStatBonusSummary statBonus) {}

  /**
   * Explicit material consumption rule for pet lifecycle operations.
   *
   * <p>Note ({@code CUSTOM}): {@code resource-minimal/} does not ship static XML tables for pet
   * talent transfer, shape change/restore, or status percentage reroll costs. Callers should inject
   * domain-verified costs when external tables are available. A {@code count} of {@code 0} denotes
   * a zero-material operation.
   */
  public record MaterialCost(String itemId, int count) {
    public MaterialCost {
      if (count < 0) {
        throw new IllegalArgumentException("count must be non-negative");
      }
      if (count > 0 && (itemId == null || itemId.isBlank())) {
        throw new IllegalArgumentException("itemId must not be blank when count > 0");
      }
      itemId = itemId == null ? "" : itemId;
    }

    public static MaterialCost free() {
      return new MaterialCost("", 0);
    }
  }

  /**
   * Explicit stat bonus projection coefficients for active pets.
   *
   * <p>Note ({@code CUSTOM}): {@code resource-minimal/} does not ship static XML tables for pet
   * stat bonus curves. Coefficients are injected explicitly via {@link LifecycleRules}.
   */
  public record StatBonusRule(
      int attackPerLevel,
      int attackPerEvolveStage,
      int defensePerLevel,
      int defensePerEvolveStage,
      int maxHpPerLevel,
      int maxHpPerEvolveStage) {
    public StatBonusRule {
      if (attackPerLevel < 0
          || attackPerEvolveStage < 0
          || defensePerLevel < 0
          || defensePerEvolveStage < 0
          || maxHpPerLevel < 0
          || maxHpPerEvolveStage < 0) {
        throw new IllegalArgumentException("StatBonusRule coefficients must be non-negative");
      }
    }

    public static StatBonusRule defaultRule() {
      return new StatBonusRule(25, 120, 15, 80, 100, 400);
    }

    public PetStatBonusSummary compute(int level, int evolveStage, int statusPercentage) {
      long rawAtk = (long) level * attackPerLevel + (long) evolveStage * attackPerEvolveStage;
      long rawDef = (long) level * defensePerLevel + (long) evolveStage * defensePerEvolveStage;
      long rawHp = (long) level * maxHpPerLevel + (long) evolveStage * maxHpPerEvolveStage;
      int atk = (int) (rawAtk * statusPercentage / 100L);
      int def = (int) (rawDef * statusPercentage / 100L);
      int hp = (int) (rawHp * statusPercentage / 100L);
      int combatPower = atk * 2 + def + hp / 5;
      return new PetStatBonusSummary(atk, def, hp, combatPower);
    }
  }

  public record ServantRideState(
      long characterId, String servantId, long servantSerial, boolean riding, long updatedAt) {}

  public record MountStatus(
      Optional<ServantRideState> servantRide, boolean ridingServant, boolean townVehicleOwned) {}

  public record EvolveRule(
      int targetStage, int requiredLevel, String materialItemId, int materialCount) {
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
    }
  }

  /**
   * Explicitly injectable progression, evolution, talent, shape, status-reroll, and stat-projection
   * rules.
   *
   * <p>Note ({@code CUSTOM}): {@code resource-minimal/} does not contain static XML tables for pet
   * experience thresholds, satiety caps, evolution costs, talent transfer materials, shape
   * change/restore materials, status percentage bounds/reroll materials, or stat bonus curves.
   * Callers should inject domain-verified values when external tables are available.
   */
  public record LifecycleRules(
      int maxLevel,
      List<Long> levelExpThresholds,
      int defaultMaxSatiety,
      int defaultInitialSatiety,
      int maxEvolveStage,
      Map<Integer, EvolveRule> evolveRules,
      MaterialCost talentTransferCost,
      MaterialCost shapeChangeCost,
      MaterialCost shapeRestoreCost,
      MaterialCost statusRerollCost,
      int minStatusPercentage,
      int maxStatusPercentage,
      int defaultStatusPercentage,
      StatBonusRule statBonusRule) {
    private static final MaterialCost DEFAULT_TALENT_TRANSFER_COST =
        new MaterialCost("Pet_Talent_Transfer_Scroll", 1);
    private static final MaterialCost DEFAULT_SHAPE_CHANGE_COST =
        new MaterialCost("Pet_Shape_Change_Stone", 1);
    private static final MaterialCost DEFAULT_SHAPE_RESTORE_COST =
        new MaterialCost("Pet_Shape_Restore_Stone", 1);
    private static final MaterialCost DEFAULT_STATUS_REROLL_COST =
        new MaterialCost("Pet_Status_Reroll_Stone", 1);
    private static final int DEFAULT_MIN_STATUS_PERCENTAGE = 80;
    private static final int DEFAULT_MAX_STATUS_PERCENTAGE = 120;
    private static final int DEFAULT_STATUS_PERCENTAGE = 100;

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
      Objects.requireNonNull(talentTransferCost, "talentTransferCost");
      Objects.requireNonNull(shapeChangeCost, "shapeChangeCost");
      Objects.requireNonNull(shapeRestoreCost, "shapeRestoreCost");
      Objects.requireNonNull(statusRerollCost, "statusRerollCost");
      Objects.requireNonNull(statBonusRule, "statBonusRule");
      if (minStatusPercentage <= 0) {
        throw new IllegalArgumentException("minStatusPercentage must be positive");
      }
      if (maxStatusPercentage < minStatusPercentage) {
        throw new IllegalArgumentException("maxStatusPercentage must be >= minStatusPercentage");
      }
      if (defaultStatusPercentage < minStatusPercentage
          || defaultStatusPercentage > maxStatusPercentage) {
        throw new IllegalArgumentException("defaultStatusPercentage out of range");
      }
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

    /** Backward-compatible 6-argument constructor using explicit CUSTOM defaults for new rules. */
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
          DEFAULT_TALENT_TRANSFER_COST,
          DEFAULT_SHAPE_CHANGE_COST,
          DEFAULT_SHAPE_RESTORE_COST,
          DEFAULT_STATUS_REROLL_COST,
          DEFAULT_MIN_STATUS_PERCENTAGE,
          DEFAULT_MAX_STATUS_PERCENTAGE,
          DEFAULT_STATUS_PERCENTAGE,
          StatBonusRule.defaultRule());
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
      stages.put(1, new EvolveRule(1, 5, "Pet_Evolve_Stone_T1", 1));
      stages.put(2, new EvolveRule(2, 10, "Pet_Evolve_Stone_T2", 2));
      return new LifecycleRules(10, thresholds, 100, 100, 2, stages);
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
      ensureSchemaInTx(connection);
      tx.commit();
    } catch (SQLException ex) {
      throw new LifecycleException(
          Reason.DATABASE_ERROR, "Failed to ensure pet and servant schema", ex);
    }
  }

  public static void ensureSchema(Connection connection) throws SQLException {
    ensureSchemaInTx(connection);
  }

  public static void ensureSchemaInTx(Connection connection) throws SQLException {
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
            updated_at INTEGER NOT NULL,
            base_shape_id TEXT NOT NULL DEFAULT '',
            talent_data TEXT NOT NULL DEFAULT '',
            status_percentage INTEGER NOT NULL DEFAULT 100
          )
          """);
      ensurePetInstanceColumns(connection, st);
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

  private static void ensurePetInstanceColumns(Connection connection, Statement st)
      throws SQLException {
    Set<String> columns = new HashSet<>();
    try (PreparedStatement ps =
            connection.prepareStatement("SELECT name FROM pragma_table_info('p19_pet_instance')");
        ResultSet rs = ps.executeQuery()) {
      while (rs.next()) {
        columns.add(rs.getString(1));
      }
    }
    if (!columns.contains("base_shape_id")) {
      st.execute("ALTER TABLE p19_pet_instance ADD COLUMN base_shape_id TEXT NOT NULL DEFAULT ''");
    }
    if (!columns.contains("talent_data")) {
      st.execute("ALTER TABLE p19_pet_instance ADD COLUMN talent_data TEXT NOT NULL DEFAULT ''");
    }
    if (!columns.contains("status_percentage")) {
      st.execute(
          "ALTER TABLE p19_pet_instance ADD COLUMN status_percentage INTEGER NOT NULL DEFAULT 100");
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
    return hatchOrAdoptPet(
        characterId,
        petSerial,
        petId,
        initialSatiety,
        maxSatiety,
        shapeId,
        "",
        rules.defaultStatusPercentage());
  }

  public PetInstance hatchOrAdoptPet(
      long characterId,
      long petSerial,
      String petId,
      int initialSatiety,
      int maxSatiety,
      String shapeId,
      String talentData,
      int statusPercentage) {
    return inWriteTxn(
        connection ->
            hatchOrAdoptPetInTx(
                connection,
                characterId,
                petSerial,
                petId,
                initialSatiety,
                maxSatiety,
                shapeId,
                talentData,
                statusPercentage));
  }

  public PetInstance hatchOrAdoptPetInTx(
      Connection connection, long characterId, long petSerial, String petId) throws SQLException {
    return hatchOrAdoptPetInTx(
        connection,
        characterId,
        petSerial,
        petId,
        rules.defaultInitialSatiety(),
        rules.defaultMaxSatiety(),
        "",
        "",
        rules.defaultStatusPercentage());
  }

  public PetInstance hatchOrAdoptPetInTx(
      Connection connection,
      long characterId,
      long petSerial,
      String petId,
      int initialSatiety,
      int maxSatiety,
      String shapeId)
      throws SQLException {
    return hatchOrAdoptPetInTx(
        connection,
        characterId,
        petSerial,
        petId,
        initialSatiety,
        maxSatiety,
        shapeId,
        "",
        rules.defaultStatusPercentage());
  }

  public PetInstance hatchOrAdoptPetInTx(
      Connection connection,
      long characterId,
      long petSerial,
      String petId,
      int initialSatiety,
      int maxSatiety,
      String shapeId,
      String talentData,
      int statusPercentage)
      throws SQLException {
    Objects.requireNonNull(connection, "connection");
    requirePositive(characterId, "characterId");
    requirePositive(petSerial, "petSerial");
    requireNonBlank(petId, "petId");
    validateSatiety(initialSatiety, maxSatiety);
    validateStatusPercentage(statusPercentage);
    String normalizedShape = shapeId == null ? "" : shapeId;
    String normalizedTalent = talentData == null ? "" : talentData;
    long now = nowEpochSeconds();
    if (petSerialExists(connection, petSerial)) {
      throw new LifecycleException(
          Reason.DUPLICATE_PET_SERIAL, "Duplicate pet_serial: " + petSerial);
    }
    String sql =
        """
        INSERT INTO p19_pet_instance (
          pet_serial, character_id, pet_id, level, exp, satiety, max_satiety,
          evolve_stage, summoned, shape_id, updated_at,
          base_shape_id, talent_data, status_percentage
        ) VALUES (?, ?, ?, 1, 0, ?, ?, 0, 0, ?, ?, ?, ?, ?)
        """;
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setLong(1, petSerial);
      ps.setLong(2, characterId);
      ps.setString(3, petId);
      ps.setInt(4, initialSatiety);
      ps.setInt(5, maxSatiety);
      ps.setString(6, normalizedShape);
      ps.setLong(7, now);
      ps.setString(8, normalizedShape);
      ps.setString(9, normalizedTalent);
      ps.setInt(10, statusPercentage);
      if (ps.executeUpdate() != 1) {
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
        now,
        normalizedShape,
        normalizedTalent,
        statusPercentage);
  }

  public PetInstance feedPet(
      long characterId,
      long petSerial,
      String foodItemId,
      int foodCount,
      int satietyGain,
      long expGain) {
    return inWriteTxn(
        connection ->
            feedPetInTx(
                connection, characterId, petSerial, foodItemId, foodCount, satietyGain, expGain));
  }

  public PetInstance feedPetInTx(
      Connection connection,
      long characterId,
      long petSerial,
      String foodItemId,
      int foodCount,
      int satietyGain,
      long expGain)
      throws SQLException {
    Objects.requireNonNull(connection, "connection");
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
        now,
        current.baseShapeId(),
        current.talentData(),
        current.statusPercentage());
  }

  public PetInstance addExperience(long characterId, long petSerial, long expGain) {
    return inWriteTxn(connection -> addExperienceInTx(connection, characterId, petSerial, expGain));
  }

  public PetInstance addExperienceInTx(
      Connection connection, long characterId, long petSerial, long expGain) throws SQLException {
    Objects.requireNonNull(connection, "connection");
    requirePositive(characterId, "characterId");
    requirePositive(petSerial, "petSerial");
    if (expGain <= 0L) {
      throw new LifecycleException(Reason.INVALID_ARGUMENT, "expGain must be positive");
    }
    long now = nowEpochSeconds();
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
        now,
        current.baseShapeId(),
        current.talentData(),
        current.statusPercentage());
  }

  public PetInstance evolvePet(long characterId, long petSerial) {
    return evolvePet(characterId, petSerial, null);
  }

  public PetInstance evolvePet(long characterId, long petSerial, String newShapeId) {
    return inWriteTxn(connection -> evolvePetInTx(connection, characterId, petSerial, newShapeId));
  }

  public PetInstance evolvePetInTx(Connection connection, long characterId, long petSerial)
      throws SQLException {
    return evolvePetInTx(connection, characterId, petSerial, null);
  }

  public PetInstance evolvePetInTx(
      Connection connection, long characterId, long petSerial, String newShapeId)
      throws SQLException {
    Objects.requireNonNull(connection, "connection");
    requirePositive(characterId, "characterId");
    requirePositive(petSerial, "petSerial");
    long now = nowEpochSeconds();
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
    deductInventoryItemInTx(connection, characterId, rule.materialItemId(), rule.materialCount());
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
        now,
        current.baseShapeId(),
        current.talentData(),
        current.statusPercentage());
  }

  public PetInstance transferPetTalent(
      long characterId, long sourcePetSerial, long targetPetSerial, int sourceTalentIndex) {
    return transferPetTalent(
        characterId, sourcePetSerial, targetPetSerial, sourceTalentIndex, sourceTalentIndex);
  }

  public PetInstance transferPetTalent(
      long characterId,
      long sourcePetSerial,
      long targetPetSerial,
      int sourceTalentIndex,
      int targetTalentIndex) {
    return inWriteTxn(
        connection ->
            transferPetTalentInTx(
                connection,
                characterId,
                sourcePetSerial,
                targetPetSerial,
                sourceTalentIndex,
                targetTalentIndex));
  }

  public PetInstance transferPetTalentInTx(
      Connection connection,
      long characterId,
      long sourcePetSerial,
      long targetPetSerial,
      int sourceTalentIndex)
      throws SQLException {
    return transferPetTalentInTx(
        connection,
        characterId,
        sourcePetSerial,
        targetPetSerial,
        sourceTalentIndex,
        sourceTalentIndex);
  }

  public PetInstance transferPetTalentInTx(
      Connection connection,
      long characterId,
      long sourcePetSerial,
      long targetPetSerial,
      int sourceTalentIndex,
      int targetTalentIndex)
      throws SQLException {
    Objects.requireNonNull(connection, "connection");
    requirePositive(characterId, "characterId");
    requirePositive(sourcePetSerial, "sourcePetSerial");
    requirePositive(targetPetSerial, "targetPetSerial");
    if (sourcePetSerial == targetPetSerial) {
      throw new LifecycleException(
          Reason.INVALID_ARGUMENT, "Source and target pets must be distinct");
    }
    if (sourceTalentIndex < 0 || targetTalentIndex < 0) {
      throw new LifecycleException(Reason.INVALID_ARGUMENT, "Talent slot index must be >= 0");
    }
    PetInstance source = loadOwnedPetOrThrow(connection, characterId, sourcePetSerial);
    PetInstance target = loadOwnedPetOrThrow(connection, characterId, targetPetSerial);
    if (isPetInExpedition(connection, sourcePetSerial)
        || isPetInExpedition(connection, targetPetSerial)) {
      throw new LifecycleException(
          Reason.PET_ON_EXPEDITION, "Pets on active expedition cannot transfer talents");
    }
    String transferredTalent = extractTalentAt(source.talentData(), sourceTalentIndex);
    deductMaterialCostInTx(connection, characterId, rules.talentTransferCost());
    String updatedTargetTalentData =
        replaceTalentAt(target.talentData(), targetTalentIndex, transferredTalent);
    long now = nowEpochSeconds();
    updateSingleColumnInTx(
        connection,
        "UPDATE p19_pet_instance SET talent_data = ?, updated_at = ? WHERE pet_serial = ? AND character_id = ?",
        updatedTargetTalentData,
        now,
        targetPetSerial,
        characterId,
        "Failed to update target pet talent: " + targetPetSerial);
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
        now,
        target.baseShapeId(),
        updatedTargetTalentData,
        target.statusPercentage());
  }

  public PetInstance changePetShape(long characterId, long petSerial, String targetShapeId) {
    return inWriteTxn(
        connection -> changePetShapeInTx(connection, characterId, petSerial, targetShapeId));
  }

  public PetInstance changePetShapeInTx(
      Connection connection, long characterId, long petSerial, String targetShapeId)
      throws SQLException {
    Objects.requireNonNull(connection, "connection");
    requirePositive(characterId, "characterId");
    requirePositive(petSerial, "petSerial");
    requireNonBlank(targetShapeId, "targetShapeId");
    String normalizedTarget = targetShapeId.trim();
    PetInstance current = loadOwnedPetOrThrow(connection, characterId, petSerial);
    deductMaterialCostInTx(connection, characterId, rules.shapeChangeCost());
    long now = nowEpochSeconds();
    updateSingleColumnInTx(
        connection,
        "UPDATE p19_pet_instance SET shape_id = ?, updated_at = ? WHERE pet_serial = ? AND character_id = ?",
        normalizedTarget,
        now,
        petSerial,
        characterId,
        "Failed to change pet shape: " + petSerial);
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
        normalizedTarget,
        now,
        current.baseShapeId(),
        current.talentData(),
        current.statusPercentage());
  }

  public PetInstance restorePetShape(long characterId, long petSerial) {
    return inWriteTxn(connection -> restorePetShapeInTx(connection, characterId, petSerial));
  }

  public PetInstance restorePetShapeInTx(Connection connection, long characterId, long petSerial)
      throws SQLException {
    Objects.requireNonNull(connection, "connection");
    requirePositive(characterId, "characterId");
    requirePositive(petSerial, "petSerial");
    PetInstance current = loadOwnedPetOrThrow(connection, characterId, petSerial);
    if (!current.isShapeApplied()) {
      throw new LifecycleException(
          Reason.SHAPE_ALREADY_BASE, "Pet is already in its base shape: " + petSerial);
    }
    deductMaterialCostInTx(connection, characterId, rules.shapeRestoreCost());
    long now = nowEpochSeconds();
    updateSingleColumnInTx(
        connection,
        "UPDATE p19_pet_instance SET shape_id = ?, updated_at = ? WHERE pet_serial = ? AND character_id = ?",
        current.baseShapeId(),
        now,
        petSerial,
        characterId,
        "Failed to restore pet shape: " + petSerial);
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
        current.baseShapeId(),
        now,
        current.baseShapeId(),
        current.talentData(),
        current.statusPercentage());
  }

  public PetInstance rerollStatusPercentage(long characterId, long petSerial) {
    return rerollStatusPercentage(characterId, petSerial, this::nextRandomStatusPercentage);
  }

  public PetInstance rerollStatusPercentage(
      long characterId, long petSerial, IntSupplier percentageSupplier) {
    return inWriteTxn(
        connection ->
            rerollStatusPercentageInTx(connection, characterId, petSerial, percentageSupplier));
  }

  public PetInstance rerollStatusPercentageInTx(
      Connection connection, long characterId, long petSerial) throws SQLException {
    return rerollStatusPercentageInTx(
        connection, characterId, petSerial, this::nextRandomStatusPercentage);
  }

  public PetInstance rerollStatusPercentageInTx(
      Connection connection, long characterId, long petSerial, IntSupplier percentageSupplier)
      throws SQLException {
    Objects.requireNonNull(connection, "connection");
    requirePositive(characterId, "characterId");
    requirePositive(petSerial, "petSerial");
    if (percentageSupplier == null) {
      throw new LifecycleException(Reason.INVALID_ARGUMENT, "percentageSupplier must not be null");
    }
    PetInstance current = loadOwnedPetOrThrow(connection, characterId, petSerial);
    int nextPercentage = percentageSupplier.getAsInt();
    validateStatusPercentage(nextPercentage);
    deductMaterialCostInTx(connection, characterId, rules.statusRerollCost());
    long now = nowEpochSeconds();
    String sql =
        """
        UPDATE p19_pet_instance
           SET status_percentage = ?, updated_at = ?
         WHERE pet_serial = ? AND character_id = ?
        """;
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setInt(1, nextPercentage);
      ps.setLong(2, now);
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
        now,
        current.baseShapeId(),
        current.talentData(),
        nextPercentage);
  }

  public PetInstance setSummoned(long characterId, long petSerial, boolean summoned) {
    return inWriteTxn(connection -> setSummonedInTx(connection, characterId, petSerial, summoned));
  }

  public PetInstance setSummonedInTx(
      Connection connection, long characterId, long petSerial, boolean summoned)
      throws SQLException {
    Objects.requireNonNull(connection, "connection");
    requirePositive(characterId, "characterId");
    requirePositive(petSerial, "petSerial");
    long now = nowEpochSeconds();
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
        now,
        current.baseShapeId(),
        current.talentData(),
        current.statusPercentage());
  }

  public List<PetInstance> listPets(long characterId) {
    requirePositive(characterId, "characterId");
    try (Connection connection = db.open()) {
      return listPetsInTx(connection, characterId);
    } catch (SQLException ex) {
      throw new LifecycleException(
          Reason.DATABASE_ERROR, "Failed to list pets for character " + characterId, ex);
    }
  }

  public List<PetInstance> listPetsInTx(Connection connection, long characterId)
      throws SQLException {
    Objects.requireNonNull(connection, "connection");
    requirePositive(characterId, "characterId");
    if (!tableExists(connection, TABLE_PET_INSTANCE)) {
      return List.of();
    }
    String sql =
        """
        SELECT pet_serial, character_id, pet_id, level, exp, satiety, max_satiety,
               evolve_stage, summoned, shape_id, updated_at,
               base_shape_id, talent_data, status_percentage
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
  }

  public Optional<PetInstance> getPet(long characterId, long petSerial) {
    requirePositive(characterId, "characterId");
    requirePositive(petSerial, "petSerial");
    try (Connection connection = db.open()) {
      return getPetInTx(connection, characterId, petSerial);
    } catch (SQLException ex) {
      throw new LifecycleException(
          Reason.DATABASE_ERROR, "Failed to query pet " + petSerial, ex);
    }
  }

  public Optional<PetInstance> getPetInTx(Connection connection, long characterId, long petSerial)
      throws SQLException {
    Objects.requireNonNull(connection, "connection");
    requirePositive(characterId, "characterId");
    requirePositive(petSerial, "petSerial");
    if (!tableExists(connection, TABLE_PET_INSTANCE)) {
      return Optional.empty();
    }
    return findOwnedPet(connection, characterId, petSerial);
  }

  public Optional<PetInstance> getActivePet(long characterId) {
    requirePositive(characterId, "characterId");
    try (Connection connection = db.open()) {
      return getActivePetInTx(connection, characterId);
    } catch (SQLException ex) {
      throw new LifecycleException(
          Reason.DATABASE_ERROR, "Failed to query active pet for character " + characterId, ex);
    }
  }

  public Optional<PetInstance> getActivePetInTx(Connection connection, long characterId)
      throws SQLException {
    Objects.requireNonNull(connection, "connection");
    requirePositive(characterId, "characterId");
    if (!tableExists(connection, TABLE_PET_INSTANCE)) {
      return Optional.empty();
    }
    String sql =
        """
        SELECT pet_serial, character_id, pet_id, level, exp, satiety, max_satiety,
               evolve_stage, summoned, shape_id, updated_at,
               base_shape_id, talent_data, status_percentage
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
  }

  public Optional<ActivePetProjection> getActivePetProjection(long characterId) {
    return getActivePet(characterId).map(this::projectPet);
  }

  public Optional<ActivePetProjection> getActivePetProjectionInTx(
      Connection connection, long characterId) throws SQLException {
    return getActivePetInTx(connection, characterId).map(this::projectPet);
  }

  public ActivePetProjection projectPet(PetInstance pet) {
    Objects.requireNonNull(pet, "pet");
    PetStatBonusSummary bonus =
        rules.statBonusRule().compute(pet.level(), pet.evolveStage(), pet.statusPercentage());
    return new ActivePetProjection(
        pet.petSerial(),
        pet.petId(),
        pet.level(),
        pet.exp(),
        pet.evolveStage(),
        pet.baseShapeId(),
        pet.shapeId(),
        pet.isShapeApplied(),
        pet.statusPercentage(),
        pet.talentData(),
        bonus);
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

  private static Optional<PetInstance> findOwnedPet(
      Connection connection, long characterId, long petSerial) throws SQLException {
    String sql =
        """
        SELECT pet_serial, character_id, pet_id, level, exp, satiety, max_satiety,
               evolve_stage, summoned, shape_id, updated_at,
               base_shape_id, talent_data, status_percentage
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
        rs.getLong(11),
        rs.getString(12),
        rs.getString(13),
        rs.getInt(14));
  }

  private static void deductMaterialCostInTx(
      Connection connection, long characterId, MaterialCost cost) throws SQLException {
    if (cost.count() > 0) {
      deductInventoryItemInTx(connection, characterId, cost.itemId(), cost.count());
    }
  }

  private static void updateSingleColumnInTx(
      Connection connection,
      String sql,
      String value,
      long now,
      long petSerial,
      long characterId,
      String errorMessage)
      throws SQLException {
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setString(1, value);
      ps.setLong(2, now);
      ps.setLong(3, petSerial);
      ps.setLong(4, characterId);
      if (ps.executeUpdate() != 1) {
        throw new LifecycleException(Reason.DATABASE_ERROR, errorMessage);
      }
    }
  }

  private static String extractTalentAt(String talentData, int index) {
    if (talentData == null || talentData.isEmpty()) {
      throw new LifecycleException(
          Reason.INVALID_TALENT_SLOT, "Source pet has no talent at slot " + index);
    }
    String[] parts = talentData.split(",", -1);
    if (index >= parts.length || parts[index].isBlank()) {
      throw new LifecycleException(
          Reason.INVALID_TALENT_SLOT, "Source pet has no talent at slot " + index);
    }
    return parts[index].trim();
  }

  private static String replaceTalentAt(String talentData, int index, String newTalent) {
    List<String> slots = new ArrayList<>();
    if (talentData != null && !talentData.isEmpty()) {
      for (String part : talentData.split(",", -1)) {
        slots.add(part.trim());
      }
    }
    while (slots.size() <= index) {
      slots.add("");
    }
    slots.set(index, newTalent);
    return String.join(",", slots);
  }

  private void validateSatiety(int initialSatiety, int maxSatiety) {
    if (maxSatiety <= 0) {
      throw new LifecycleException(Reason.INVALID_ARGUMENT, "maxSatiety must be positive");
    }
    if (initialSatiety < 0 || initialSatiety > maxSatiety) {
      throw new LifecycleException(
          Reason.INVALID_ARGUMENT, "initialSatiety must be between 0 and maxSatiety");
    }
  }

  private void validateStatusPercentage(int statusPercentage) {
    if (statusPercentage < rules.minStatusPercentage()
        || statusPercentage > rules.maxStatusPercentage()) {
      throw new LifecycleException(
          Reason.INVALID_ARGUMENT,
          "statusPercentage "
              + statusPercentage
              + " out of range ["
              + rules.minStatusPercentage()
              + ", "
              + rules.maxStatusPercentage()
              + "]");
    }
  }

  private int nextRandomStatusPercentage() {
    return ThreadLocalRandom.current()
        .nextInt(rules.minStatusPercentage(), rules.maxStatusPercentage() + 1);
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
      ensureSchemaInTx(connection);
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
