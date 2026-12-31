// 【模块职责】独立管理宠物实例全生命周期（孵化、喂食、经验升级、进化、换形、恢复原形、天赋转移、重鉴定、洗属性百分比、出战/召回）与随从乘骑状态持久化。
// 【上游入口与下游输出】按需挂载至业务层或经 P12WaveStateDao.runAtomic 同连接调用 *InTx 重载；统一读写 p19_pet_instance、p19_pet_transform_state、p19_servant_ride_state 及既有 character_inventory。
// 【线程模型与不变量】独立入口经 WriteTxn.withFiveSecondWait 执行，*InTx 入口复用调用方事务连接，双表同成同败；只读投影零写入；同角色至多一只宠物出战且与远征互斥。
// 【安全修改指南（供人类与轻量 AI 阅读）】禁止修改 p19_pet_instance 既有列、*Migration* 或 StockPetExpeditions；阈值与材料消耗须经 LifecycleRules 显式注入，改动后运行 PetAndServantLifecycleRegression。

package org.jfzr.feature;

import java.io.IOException;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Properties;
import java.util.Set;
import java.util.regex.Pattern;
import org.jfzr.data.Database;
import org.jfzr.economy.TradeModels;
import org.jfzr.economy.zenith.PetFoodSelection;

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
  /**
   * Default satiety percentage threshold below which auto-feeding triggers.
   * Repository {@code resource-minimal/} lacks static XML for this threshold.
   */
  public static final int DEFAULT_AUTO_FEED_SATIETY_PERCENT = 50;
  public static final int DEFAULT_AUTO_FEED_SATIETY_GAIN = 30;
  private static final int MAX_SHAPE_ID_LENGTH = 128;


  private static final String TABLE_PET_INSTANCE = "p19_pet_instance";
  private static final String TABLE_PET_TRANSFORM_STATE = "p19_pet_transform_state";
  private static final String TABLE_PET_INVENTORY_LINK = "p19_pet_inventory_link";
  private static final String TABLE_SERVANT_RIDE_STATE = "p19_servant_ride_state";
  private static final String TABLE_EXPLORE_PET_BINDING = "p9_explore_pet_binding";
  private static final String TABLE_PERMANENT_VEHICLE = "p14_permanent_vehicle";
  private static final String TABLE_CHARACTER_VEHICLE = "p14_character_vehicle";
  private static final Pattern SAFE_ITEM_ID_PATTERN =
      Pattern.compile("^[A-Z0-9](?:[A-Z0-9_-]*[A-Z0-9])?$");
  private static final Pattern SAFE_SHAPE_ID_PATTERN =
      Pattern.compile(SAFE_ITEM_ID_PATTERN.pattern(), Pattern.CASE_INSENSITIVE);
  private static final Pattern ALLOWED_PET_FOOD_PATTERN =
      Pattern.compile("^[A-Z0-9_-]*PET[A-Z0-9_-]*FOOD[A-Z0-9_-]*$");

  public static boolean isValidShapeId(String shapeId) {
    return shapeId != null
        && !shapeId.isEmpty()
        && shapeId.length() <= MAX_SHAPE_ID_LENGTH
        && SAFE_SHAPE_ID_PATTERN.matcher(shapeId).matches();
  }

  private static void requireValidShapeId(String shapeId, TransformRules transformRules) {
    if (!isValidShapeId(shapeId)) {
      throw new LifecycleException(
          Reason.INVALID_ARGUMENT, "Invalid pet shape ID format: " + shapeId);
    }
    if (transformRules != null && !transformRules.isShapeAllowed(shapeId)) {
      throw new LifecycleException(
          Reason.TRANSFORM_REQUIREMENT_NOT_MET, "Pet shape ID is not in allowed set: " + shapeId);
    }
  }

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
      String baseShapeId,
      String talentData,
      int statusPercentage,
      long updatedAt) {
    public String originalShapeId() {
      return baseShapeId;
    }

    public String talentId() {
      return talentData;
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
          shapeId == null ? "" : shapeId,
          shapeId == null ? "" : shapeId,
          "",
          TransformRules.DEFAULT_STATUS_PERCENTAGE,
          updatedAt);
    }
  }

  public record PetProjection(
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
      String baseShapeId,
      String talentData,
      int statusPercentage,
      boolean shapeApplied,
      boolean onExpedition,
      long updatedAt) {
    public String effectiveShapeId() {
      return shapeId != null && !shapeId.isEmpty() ? shapeId : petId;
    }

    public String originalShapeId() {
      return baseShapeId;
    }

    public String talentId() {
      return talentData;
    }

    public double statMultiplier() {
      return statusPercentage / 100.0;
    }

    public static PetProjection from(PetInstance pet) {
      return from(pet, false);
    }

    public static PetProjection from(PetInstance pet, boolean onExpedition) {
      boolean applied = !pet.shapeId().equals(pet.baseShapeId());
      return new PetProjection(
          pet.petSerial(),
          pet.characterId(),
          pet.petId(),
          pet.level(),
          pet.exp(),
          pet.satiety(),
          pet.maxSatiety(),
          pet.evolveStage(),
          pet.summoned(),
          pet.shapeId(),
          pet.baseShapeId(),
          pet.talentData(),
          pet.statusPercentage(),
          applied,
          onExpedition,
          pet.updatedAt());
    }
  }

  public record MaterialCost(String itemId, int count) {
    public MaterialCost {
      if (itemId == null || itemId.isBlank()) {
        throw new IllegalArgumentException("itemId must not be blank");
      }
      if (count <= 0) {
        throw new IllegalArgumentException("count must be positive");
      }
    }
  }

  /**
   * Explicitly injectable transform rules for shape change/restore, talent transfer/reidentify,
   * and status percentage reroll.
   */
  public record TransformRules(
      int minStatusPercentage,
      int maxStatusPercentage,
      int defaultStatusPercentage,
      int maxTalentDataLength,
      Optional<MaterialCost> changeShapeCost,
      Optional<MaterialCost> restoreShapeCost,
      Optional<MaterialCost> transferTalentCost,
      Optional<MaterialCost> reidentifyCost,
      Optional<MaterialCost> changeStatusPercentageCost,
      long talentTransferGoldCost,
      long changeShapeGoldCost,
      long restoreShapeGoldCost,
      long rerollStatGoldCost,
      boolean zeroCostAllowed,
      Set<String> allowedShapeIds) {
    public static final int DEFAULT_MIN_STATUS_PERCENTAGE = 1;
    public static final int DEFAULT_MAX_STATUS_PERCENTAGE = 100;
    public static final int DEFAULT_STATUS_PERCENTAGE = 100;
    public static final int DEFAULT_MAX_TALENT_DATA_LENGTH = 1024;

    public TransformRules(
        int minStatusPercentage,
        int maxStatusPercentage,
        int defaultStatusPercentage,
        int maxTalentDataLength,
        Optional<MaterialCost> changeShapeCost,
        Optional<MaterialCost> restoreShapeCost,
        Optional<MaterialCost> transferTalentCost,
        Optional<MaterialCost> reidentifyCost,
        Optional<MaterialCost> changeStatusPercentageCost,
        long talentTransferGoldCost,
        long changeShapeGoldCost,
        long restoreShapeGoldCost,
        long rerollStatGoldCost) {
      this(
          minStatusPercentage, maxStatusPercentage, defaultStatusPercentage, maxTalentDataLength,
          changeShapeCost, restoreShapeCost, transferTalentCost, reidentifyCost,
          changeStatusPercentageCost, talentTransferGoldCost, changeShapeGoldCost,
          restoreShapeGoldCost, rerollStatGoldCost, false, Set.of());
    }

    public TransformRules(
        int minStatusPercentage,
        int maxStatusPercentage,
        int defaultStatusPercentage,
        int maxTalentDataLength,
        Optional<MaterialCost> changeShapeCost,
        Optional<MaterialCost> restoreShapeCost,
        Optional<MaterialCost> transferTalentCost,
        Optional<MaterialCost> reidentifyCost,
        Optional<MaterialCost> changeStatusPercentageCost) {
      this(
          minStatusPercentage, maxStatusPercentage, defaultStatusPercentage, maxTalentDataLength,
          changeShapeCost, restoreShapeCost, transferTalentCost, reidentifyCost,
          changeStatusPercentageCost, 0L, 0L, 0L, 0L, false, Set.of());
    }

    public TransformRules(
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
      this(
          minStatusPercentage,
          maxStatusPercentage,
          Math.clamp(DEFAULT_STATUS_PERCENTAGE, minStatusPercentage, maxStatusPercentage),
          DEFAULT_MAX_TALENT_DATA_LENGTH,
          optionalCost("changeShape", changeShapeMaterialItemId, changeShapeMaterialCount, changeShapeGoldCost),
          optionalCost("restoreShape", restoreShapeMaterialItemId, restoreShapeMaterialCount, restoreShapeGoldCost),
          optionalCost("talentTransfer", talentTransferMaterialItemId, talentTransferMaterialCount, talentTransferGoldCost),
          Optional.empty(),
          optionalCost("rerollStat", rerollStatMaterialItemId, rerollStatMaterialCount, rerollStatGoldCost),
          talentTransferGoldCost,
          changeShapeGoldCost,
          restoreShapeGoldCost,
          rerollStatGoldCost,
          false,
          Set.of());
    }

    private static Optional<MaterialCost> optionalCost(
        String name, String itemId, int count, long gold) {
      if (count < 0 || gold < 0L) {
        throw new IllegalArgumentException(name + " cost must be non-negative");
      }
      if (count == 0) {
        return Optional.empty();
      }
      return Optional.of(new MaterialCost(itemId, count));
    }

    public TransformRules {
      if (minStatusPercentage < 0) {
        throw new IllegalArgumentException("minStatusPercentage must be non-negative");
      }
      if (maxStatusPercentage < minStatusPercentage) {
        throw new IllegalArgumentException(
            "maxStatusPercentage must be >= minStatusPercentage");
      }
      if (defaultStatusPercentage < minStatusPercentage
          || defaultStatusPercentage > maxStatusPercentage) {
        throw new IllegalArgumentException("defaultStatusPercentage out of range");
      }
      if (maxTalentDataLength <= 0) {
        throw new IllegalArgumentException("maxTalentDataLength must be positive");
      }
      Objects.requireNonNull(changeShapeCost, "changeShapeCost");
      Objects.requireNonNull(restoreShapeCost, "restoreShapeCost");
      Objects.requireNonNull(transferTalentCost, "transferTalentCost");
      Objects.requireNonNull(reidentifyCost, "reidentifyCost");
      Objects.requireNonNull(changeStatusPercentageCost, "changeStatusPercentageCost");
      Objects.requireNonNull(allowedShapeIds, "allowedShapeIds");
      if (talentTransferGoldCost < 0L
          || changeShapeGoldCost < 0L
          || restoreShapeGoldCost < 0L
          || rerollStatGoldCost < 0L) {
        throw new IllegalArgumentException("Transform gold costs must be non-negative");
      }
      Set<String> validatedShapes = new LinkedHashSet<>();
      for (String shape : allowedShapeIds) {
        if (!isValidShapeId(shape)) {
          throw new IllegalArgumentException("Invalid allowedShapeId: " + shape);
        }
        validatedShapes.add(shape);
      }
      allowedShapeIds = Set.copyOf(validatedShapes);
    }

    public String talentTransferMaterialItemId() {
      return transferTalentCost.map(MaterialCost::itemId).orElse("");
    }

    public int talentTransferMaterialCount() {
      return transferTalentCost.map(MaterialCost::count).orElse(0);
    }

    public String changeShapeMaterialItemId() {
      return changeShapeCost.map(MaterialCost::itemId).orElse("");
    }

    public int changeShapeMaterialCount() {
      return changeShapeCost.map(MaterialCost::count).orElse(0);
    }

    public String restoreShapeMaterialItemId() {
      return restoreShapeCost.map(MaterialCost::itemId).orElse("");
    }

    public int restoreShapeMaterialCount() {
      return restoreShapeCost.map(MaterialCost::count).orElse(0);
    }

    public String rerollStatMaterialItemId() {
      return changeStatusPercentageCost.map(MaterialCost::itemId).orElse("");
    }

    public int rerollStatMaterialCount() {
      return changeStatusPercentageCost.map(MaterialCost::count).orElse(0);
    }

    public boolean isCostAuthorized(long goldCost, int materialCount) {
      return zeroCostAllowed || goldCost > 0L || materialCount > 0;
    }

    public boolean isShapeAllowed(String shapeId) {
      if (!isValidShapeId(shapeId)) {
        return false;
      }
      return allowedShapeIds.isEmpty() || allowedShapeIds.contains(shapeId);
    }

    public TransformRules withZeroCostAllowed(boolean allowed) {
      return new TransformRules(
          minStatusPercentage, maxStatusPercentage, defaultStatusPercentage, maxTalentDataLength,
          changeShapeCost, restoreShapeCost, transferTalentCost, reidentifyCost,
          changeStatusPercentageCost, talentTransferGoldCost, changeShapeGoldCost,
          restoreShapeGoldCost, rerollStatGoldCost, allowed, allowedShapeIds);
    }

    public TransformRules withAllowedShapeIds(Set<String> shapes) {
      return new TransformRules(
          minStatusPercentage, maxStatusPercentage, defaultStatusPercentage, maxTalentDataLength,
          changeShapeCost, restoreShapeCost, transferTalentCost, reidentifyCost,
          changeStatusPercentageCost, talentTransferGoldCost, changeShapeGoldCost,
          restoreShapeGoldCost, rerollStatGoldCost, zeroCostAllowed, shapes);
    }

    public static TransformRules unconfiguredFailClosed() {
      return new TransformRules(
          DEFAULT_MIN_STATUS_PERCENTAGE,
          DEFAULT_MAX_STATUS_PERCENTAGE,
          DEFAULT_STATUS_PERCENTAGE,
          DEFAULT_MAX_TALENT_DATA_LENGTH,
          Optional.empty(),
          Optional.empty(),
          Optional.empty(),
          Optional.empty(),
          Optional.empty(),
          0L, 0L, 0L, 0L,
          false,
          Set.of());
    }

    public static TransformRules zeroCostAllowedForTest() {
      return unconfiguredFailClosed().withZeroCostAllowed(true);
    }

    public static TransformRules defaultRules() {
      return unconfiguredFailClosed();
    }

    private static final Set<String> KNOWN_PROPERTY_KEYS =
        Set.of(
            "transform.talentTransfer.goldCost",
            "transform.talentTransfer.materialItemId",
            "transform.talentTransfer.materialCount",
            "transform.changeShape.goldCost",
            "transform.changeShape.materialItemId",
            "transform.changeShape.materialCount",
            "transform.restoreShape.goldCost",
            "transform.restoreShape.materialItemId",
            "transform.restoreShape.materialCount",
            "transform.resetOptions.goldCost",
            "transform.resetOptions.materialItemId",
            "transform.resetOptions.materialCount",
            "transform.zeroCostAllowed",
            "transform.minStatusPercentage",
            "transform.maxStatusPercentage",
            "transform.defaultStatusPercentage",
            "transform.maxTalentDataLength",
            "transform.allowedShapeIds");

    private record ParsedOpCost(long goldCost, Optional<MaterialCost> materialCost) {}

    /**
     * Parses and strictly validates external {@link TransformRules} properties.
     *
     * <p>Because {@code resource-minimal/} lacks static XML cost tables for pet transforms,
     * operators must explicitly configure costs (or explicitly set {@code transform.zeroCostAllowed=true})
     * via external properties. Unknown keys, negative values, mismatched material fields, or
     * unconfigured zero-cost operations are rejected atomically.
     */
    public static TransformRules fromProperties(Properties properties) {
      if (properties == null) {
        throw new IllegalArgumentException("Transform rules properties must not be null");
      }
      validatePropertyKeys(properties);
      boolean zeroCostAllowed = parseStrictBoolean(properties, "transform.zeroCostAllowed", false);
      ParsedOpCost talent = parseOpCost(properties, "talentTransfer", zeroCostAllowed);
      ParsedOpCost changeShape = parseOpCost(properties, "changeShape", zeroCostAllowed);
      ParsedOpCost restoreShape = parseOpCost(properties, "restoreShape", zeroCostAllowed);
      ParsedOpCost resetOptions = parseOpCost(properties, "resetOptions", zeroCostAllowed);
      int minPct =
          parseNonNegativeInt(
              properties, "transform.minStatusPercentage", DEFAULT_MIN_STATUS_PERCENTAGE);
      int maxPct =
          parseNonNegativeInt(
              properties, "transform.maxStatusPercentage", DEFAULT_MAX_STATUS_PERCENTAGE);
      int fallbackDefaultPct =
          minPct <= maxPct ? Math.clamp(DEFAULT_STATUS_PERCENTAGE, minPct, maxPct) : minPct;
      int defaultPct =
          parseNonNegativeInt(properties, "transform.defaultStatusPercentage", fallbackDefaultPct);
      int maxTalentLen =
          parseNonNegativeInt(
              properties, "transform.maxTalentDataLength", DEFAULT_MAX_TALENT_DATA_LENGTH);
      Set<String> allowedShapes = parseAllowedShapes(properties.getProperty("transform.allowedShapeIds"));
      return new TransformRules(
          minPct,
          maxPct,
          defaultPct,
          maxTalentLen,
          changeShape.materialCost(),
          restoreShape.materialCost(),
          talent.materialCost(),
          Optional.empty(),
          resetOptions.materialCost(),
          talent.goldCost(),
          changeShape.goldCost(),
          restoreShape.goldCost(),
          resetOptions.goldCost(),
          zeroCostAllowed,
          allowedShapes);
    }

    private static void validatePropertyKeys(Properties properties) {
      if (properties.size() != properties.stringPropertyNames().size()) {
        throw new IllegalArgumentException("Transform rules properties contain non-string keys");
      }
      for (String key : properties.stringPropertyNames()) {
        if (!KNOWN_PROPERTY_KEYS.contains(key)) {
          throw new IllegalArgumentException("Unknown pet transform rules key: " + key);
        }
      }
    }

    private static ParsedOpCost parseOpCost(
        Properties properties, String opName, boolean zeroCostAllowed) {
      String prefix = "transform." + opName + ".";
      long goldCost = parseNonNegativeLong(properties, prefix + "goldCost", 0L);
      int materialCount = parseNonNegativeInt(properties, prefix + "materialCount", 0);
      String rawItemId = properties.getProperty(prefix + "materialItemId");
      String itemId = rawItemId == null ? "" : rawItemId.trim();
      if (materialCount > 0 && itemId.isEmpty()) {
        throw new IllegalArgumentException(
            prefix + "materialItemId must not be blank when materialCount > 0");
      }
      if (materialCount == 0 && !itemId.isEmpty()) {
        throw new IllegalArgumentException(
            prefix + "materialCount must be positive when materialItemId is configured");
      }
      if (!zeroCostAllowed && goldCost == 0L && materialCount == 0) {
        throw new IllegalArgumentException(
            "Zero-cost pet transform operation requires transform.zeroCostAllowed=true: " + opName);
      }
      Optional<MaterialCost> material =
          materialCount > 0 ? Optional.of(new MaterialCost(itemId, materialCount)) : Optional.empty();
      return new ParsedOpCost(goldCost, material);
    }

    private static long parseNonNegativeLong(Properties properties, String key, long defaultValue) {
      String raw = properties.getProperty(key);
      if (raw == null) {
        return defaultValue;
      }
      String trimmed = raw.trim();
      if (trimmed.isEmpty()) {
        throw new IllegalArgumentException("Empty numeric value for key: " + key);
      }
      long value;
      try {
        value = Long.parseLong(trimmed);
      } catch (NumberFormatException ex) {
        throw new IllegalArgumentException("Invalid long value for key " + key + ": " + trimmed, ex);
      }
      if (value < 0L) {
        throw new IllegalArgumentException("Negative value not allowed for key " + key + ": " + value);
      }
      return value;
    }

    private static int parseNonNegativeInt(Properties properties, String key, int defaultValue) {
      String raw = properties.getProperty(key);
      if (raw == null) {
        return defaultValue;
      }
      String trimmed = raw.trim();
      if (trimmed.isEmpty()) {
        throw new IllegalArgumentException("Empty integer value for key: " + key);
      }
      int value;
      try {
        value = Integer.parseInt(trimmed);
      } catch (NumberFormatException ex) {
        throw new IllegalArgumentException("Invalid integer value for key " + key + ": " + trimmed, ex);
      }
      if (value < 0) {
        throw new IllegalArgumentException("Negative value not allowed for key " + key + ": " + value);
      }
      return value;
    }

    private static boolean parseStrictBoolean(
        Properties properties, String key, boolean defaultValue) {
      String raw = properties.getProperty(key);
      if (raw == null) {
        return defaultValue;
      }
      String trimmed = raw.trim().toLowerCase(Locale.ROOT);
      if ("true".equals(trimmed)) {
        return true;
      }
      if ("false".equals(trimmed)) {
        return false;
      }
      throw new IllegalArgumentException("Invalid boolean value for key " + key + ": " + raw);
    }

    private static Set<String> parseAllowedShapes(String raw) {
      if (raw == null || raw.isBlank()) {
        return Set.of();
      }
      Set<String> shapes = new LinkedHashSet<>();
      for (String token : raw.split(",", -1)) {
        String shape = token.trim();
        if (!isValidShapeId(shape)) {
          throw new IllegalArgumentException("Invalid allowedShapeIds entry: " + token);
        }
        shapes.add(shape);
      }
      return Set.copyOf(shapes);
    }
  }

  public record ServantRideState(
      long characterId, String servantId, long servantSerial, boolean riding, long updatedAt) {}

  public enum AutoFeedStatus {
    FED,
    NOT_CONFIGURED,
    NO_ACTIVE_PET,
    ABOVE_THRESHOLD,
    INSUFFICIENT_FOOD
  }

  public record AutoFeedResult(
      AutoFeedStatus status, Optional<String> foodItemId, Optional<PetInstance> pet) {}

  public record AutoFeedTickResult(
      AutoFeedResult autoFeed, List<P12StockSaveBridge.InventorySlotSync> syncedSlots) {}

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
      int autoFeedSatietyPercent,
      TransformRules transformRules,
      Set<String> jackpotGrades) {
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
          DEFAULT_AUTO_FEED_SATIETY_PERCENT,
          TransformRules.defaultRules(),
          Set.of());
    }

    public LifecycleRules(
        int maxLevel,
        List<Long> levelExpThresholds,
        int defaultMaxSatiety,
        int defaultInitialSatiety,
        int maxEvolveStage,
        Map<Integer, EvolveRule> evolveRules,
        int autoFeedSatietyPercent) {
      this(
          maxLevel,
          levelExpThresholds,
          defaultMaxSatiety,
          defaultInitialSatiety,
          maxEvolveStage,
          evolveRules,
          autoFeedSatietyPercent,
          TransformRules.defaultRules(),
          Set.of());
    }

    public LifecycleRules(
        int maxLevel,
        List<Long> levelExpThresholds,
        int defaultMaxSatiety,
        int defaultInitialSatiety,
        int maxEvolveStage,
        Map<Integer, EvolveRule> evolveRules,
        TransformRules transformRules) {
      this(
          maxLevel,
          levelExpThresholds,
          defaultMaxSatiety,
          defaultInitialSatiety,
          maxEvolveStage,
          evolveRules,
          DEFAULT_AUTO_FEED_SATIETY_PERCENT,
          transformRules,
          Set.of());
    }

    public LifecycleRules(
        int maxLevel,
        List<Long> levelExpThresholds,
        int defaultMaxSatiety,
        int defaultInitialSatiety,
        int maxEvolveStage,
        Map<Integer, EvolveRule> evolveRules,
        Set<String> jackpotGrades) {
      this(
          maxLevel,
          levelExpThresholds,
          defaultMaxSatiety,
          defaultInitialSatiety,
          maxEvolveStage,
          evolveRules,
          DEFAULT_AUTO_FEED_SATIETY_PERCENT,
          TransformRules.defaultRules(),
          jackpotGrades);
    }

    public LifecycleRules(
        int maxLevel,
        List<Long> levelExpThresholds,
        int defaultMaxSatiety,
        int defaultInitialSatiety,
        int maxEvolveStage,
        Map<Integer, EvolveRule> evolveRules,
        int autoFeedSatietyPercent,
        TransformRules transformRules) {
      this(
          maxLevel,
          levelExpThresholds,
          defaultMaxSatiety,
          defaultInitialSatiety,
          maxEvolveStage,
          evolveRules,
          autoFeedSatietyPercent,
          transformRules,
          Set.of());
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
      if (autoFeedSatietyPercent < 1 || autoFeedSatietyPercent > 100) {
        throw new IllegalArgumentException("autoFeedSatietyPercent must be between 1 and 100");
      }
      Objects.requireNonNull(levelExpThresholds, "levelExpThresholds");
      Objects.requireNonNull(evolveRules, "evolveRules");
      Objects.requireNonNull(transformRules, "transformRules");
      Objects.requireNonNull(jackpotGrades, "jackpotGrades");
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
      Set<String> normalizedJackpotGrades = new LinkedHashSet<>();
      for (String grade : jackpotGrades) {
        if (grade == null || grade.isBlank()) {
          throw new IllegalArgumentException("jackpotGrades must not contain blank entries");
        }
        normalizedJackpotGrades.add(grade.trim().toUpperCase(Locale.ROOT));
      }
      levelExpThresholds = List.copyOf(levelExpThresholds);
      evolveRules = Map.copyOf(validatedRules);
      jackpotGrades = Set.copyOf(normalizedJackpotGrades);
    }

    public boolean isJackpotGrade(String grade) {
      if (grade == null || grade.isBlank() || jackpotGrades.isEmpty()) {
        return false;
      }
      return jackpotGrades.contains(grade.trim().toUpperCase(Locale.ROOT));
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
     * <p>Repository {@code resource-minimal/} has no static XML evidence for pet experience curves,
     * satiety caps, evolution costs, or pet shop jackpot grades; {@code jackpotGrades} therefore
     * defaults to an empty set ({@code IsJackpot = false}) until explicitly configured.
     */
    public LifecycleRules withTransformRules(TransformRules newTransformRules) {
      return new LifecycleRules(
          maxLevel,
          levelExpThresholds,
          defaultMaxSatiety,
          defaultInitialSatiety,
          maxEvolveStage,
          evolveRules,
          autoFeedSatietyPercent,
          Objects.requireNonNull(newTransformRules, "transformRules"),
          jackpotGrades);
    }

    /**
     * Loads external {@link TransformRules} properties while preserving built-in evolution rules
     * from {@link #defaultRules()}.
     */
    public static LifecycleRules fromProperties(Properties properties) {
      return defaultRules().withTransformRules(TransformRules.fromProperties(properties));
    }

    /**
     * Loads and validates external {@link TransformRules} from a UTF-8 {@code .properties} file
     * while preserving built-in {@code 0xF6D6} evolution stage rules.
     */
    public static LifecycleRules loadFromPath(Path path) throws IOException {
      if (path == null) {
        throw new IllegalArgumentException("Pet lifecycle rules path must not be null");
      }
      if (!Files.isRegularFile(path)) {
        throw new IOException("Pet lifecycle rules file does not exist or is not a regular file: " + path);
      }
      Properties props = new Properties();
      try (Reader reader = Files.newBufferedReader(path, StandardCharsets.UTF_8)) {
        props.load(reader);
      }
      return fromProperties(props);
    }

    public static LifecycleRules defaultRules() {
      List<Long> thresholds = List.of(100L, 250L, 500L, 900L, 1400L, 2000L, 2700L, 3500L, 4500L);
      Map<Integer, EvolveRule> stages = new LinkedHashMap<>();
      stages.put(1, new EvolveRule(1, 5, "Pet_Evolve_Stone_T1", 1));
      stages.put(2, new EvolveRule(2, 10, "Pet_Evolve_Stone_T2", 2));
      return new LifecycleRules(
          10, thresholds, 100, 100, 2, stages,
          DEFAULT_AUTO_FEED_SATIETY_PERCENT, TransformRules.defaultRules(), Set.of());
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
            updated_at INTEGER NOT NULL
          )
          """);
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
          CREATE TABLE IF NOT EXISTS p19_pet_transform_state (
            pet_serial INTEGER PRIMARY KEY,
            base_shape_id TEXT NOT NULL DEFAULT '',
            talent_data TEXT NOT NULL DEFAULT '',
            status_percentage INTEGER NOT NULL DEFAULT 100,
            updated_at INTEGER NOT NULL
          )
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
      st.execute(
          """
          CREATE TABLE IF NOT EXISTS p19_pet_inventory_link (
            pet_serial INTEGER PRIMARY KEY,
            character_id INTEGER NOT NULL,
            created_at INTEGER NOT NULL
          )
          """);
    }
  }

  public static PetInstance hatchOrAdoptPetInTx(
      Connection connection,
      long characterId,
      long petSerial,
      String petId,
      LifecycleRules rules,
      long nowEpochSeconds)
      throws SQLException {
    Objects.requireNonNull(rules, "rules");
    return hatchOrAdoptPetInTx(
        connection,
        characterId,
        petSerial,
        petId,
        rules.defaultInitialSatiety(),
        rules.defaultMaxSatiety(),
        "",
        nowEpochSeconds);
  }

  public static PetInstance hatchOrAdoptPetInTx(
      Connection connection,
      long characterId,
      long petSerial,
      String petId,
      int initialSatiety,
      int maxSatiety,
      String shapeId,
      long nowEpochSeconds)
      throws SQLException {
    Objects.requireNonNull(connection, "connection");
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
    if (petSerialExists(connection, petSerial)) {
      throw new LifecycleException(
          Reason.DUPLICATE_PET_SERIAL, "Duplicate pet_serial: " + petSerial);
    }
    String sql =
        """
        INSERT INTO p19_pet_instance (
          pet_serial, character_id, pet_id, level, exp, satiety, max_satiety,
          evolve_stage, summoned, shape_id, updated_at
        ) VALUES (?, ?, ?, 1, 0, ?, ?, 0, 0, ?, ?)
        """;
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setLong(1, petSerial);
      ps.setLong(2, characterId);
      ps.setString(3, petId);
      ps.setInt(4, initialSatiety);
      ps.setInt(5, maxSatiety);
      ps.setString(6, normalizedShape);
      ps.setLong(7, nowEpochSeconds);
      int inserted = ps.executeUpdate();
      if (inserted != 1) {
        throw new LifecycleException(
            Reason.DATABASE_ERROR, "Failed to insert pet_serial: " + petSerial);
      }
    }
    int defaultStatusPct = TransformRules.defaultRules().defaultStatusPercentage();
    if (tableExists(connection, TABLE_PET_TRANSFORM_STATE)) {
      upsertTransformStateInTx(connection, petSerial, normalizedShape, "", defaultStatusPct, nowEpochSeconds);
    }
    if (hasLivePetInventoryRowInTx(connection, characterId, petSerial)) {
      registerPetInventoryLinkInTx(connection, characterId, petSerial, nowEpochSeconds);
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
        defaultStatusPct,
        nowEpochSeconds);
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

  public PetInstance hatchOrAdoptPetInTx(
      Connection connection, long characterId, long petSerial, String petId) throws SQLException {
    return hatchOrAdoptPetInTx(
        connection,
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
    return inWriteTxn(
        connection ->
            hatchOrAdoptPetInTx(
                connection, characterId, petSerial, petId, initialSatiety, maxSatiety, shapeId));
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
    Objects.requireNonNull(connection, "connection");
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
    int defaultStatusPct = rules.transformRules().defaultStatusPercentage();
    if (petSerialExists(connection, petSerial)) {
      throw new LifecycleException(
          Reason.DUPLICATE_PET_SERIAL, "Duplicate pet_serial: " + petSerial);
    }
    String sql =
        """
        INSERT INTO p19_pet_instance (
          pet_serial, character_id, pet_id, level, exp, satiety, max_satiety,
          evolve_stage, summoned, shape_id, updated_at
        ) VALUES (?, ?, ?, 1, 0, ?, ?, 0, 0, ?, ?)
        """;
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setLong(1, petSerial);
      ps.setLong(2, characterId);
      ps.setString(3, petId);
      ps.setInt(4, initialSatiety);
      ps.setInt(5, maxSatiety);
      ps.setString(6, normalizedShape);
      ps.setLong(7, now);
      if (ps.executeUpdate() != 1) {
        throw new LifecycleException(
            Reason.DATABASE_ERROR, "Failed to insert pet_serial: " + petSerial);
      }
    }
    upsertTransformStateInTx(connection, petSerial, normalizedShape, "", defaultStatusPct, now);
    if (hasLivePetInventoryRowInTx(connection, characterId, petSerial)) {
      registerPetInventoryLinkInTx(connection, characterId, petSerial, now);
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
        defaultStatusPct,
        now);
  }

  public PetInstance feedPet(
      long characterId,
      long petSerial,
      String foodItemId,
      int foodCount,
      int satietyGain,
      long expGain) {
    validateFeedArgs(characterId, petSerial, foodItemId, foodCount, satietyGain, expGain);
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
    validateFeedArgs(characterId, petSerial, foodItemId, foodCount, satietyGain, expGain);
    long now = nowEpochSeconds();
    PetInstance current = loadOwnedPetOrThrow(connection, characterId, petSerial);
    if (isPetInExpedition(connection, characterId, current.petId(), petSerial)) {
      throw new LifecycleException(
          Reason.PET_ON_EXPEDITION,
          "Pet is currently bound to an active expedition: " + petSerial);
    }
    validatePetFoodItemInTx(connection, foodItemId);
    deductInventoryItemInTx(connection, characterId, foodItemId, foodCount);
    return applyFeedStatsInTx(connection, current, satietyGain, expGain, now);
  }

  private PetInstance applyFeedStatsInTx(
      Connection connection, PetInstance current, int satietyGain, long expGain, long now)
      throws SQLException {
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
      ps.setLong(5, current.petSerial());
      ps.setLong(6, current.characterId());
      if (ps.executeUpdate() != 1) {
        throw new LifecycleException(
            Reason.DATABASE_ERROR, "Failed to update fed pet: " + current.petSerial());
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
        current.baseShapeId(),
        current.talentData(),
        current.statusPercentage(),
        now);
  }

  public PetInstance consumeSatiety(long characterId, long petSerial, int delta) {
    return inWriteTxn(connection -> consumeSatietyInTx(connection, characterId, petSerial, delta));
  }

  public PetInstance consumeSatietyInTx(
      Connection connection, long characterId, long petSerial, int delta) throws SQLException {
    Objects.requireNonNull(connection, "connection");
    requirePositive(characterId, "characterId");
    requirePositive(petSerial, "petSerial");
    if (delta <= 0) {
      throw new LifecycleException(Reason.INVALID_ARGUMENT, "delta must be positive");
    }
    long now = nowEpochSeconds();
    PetInstance current = loadOwnedPetOrThrow(connection, characterId, petSerial);
    int nextSatiety = Math.max(0, current.satiety() - delta);
    String sql =
        """
        UPDATE p19_pet_instance
           SET satiety = ?, updated_at = ?
         WHERE pet_serial = ? AND character_id = ?
        """;
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setInt(1, nextSatiety);
      ps.setLong(2, now);
      ps.setLong(3, petSerial);
      ps.setLong(4, characterId);
      if (ps.executeUpdate() != 1) {
        throw new LifecycleException(
            Reason.DATABASE_ERROR, "Failed to update pet satiety: " + petSerial);
      }
    }
    return new PetInstance(
        current.petSerial(),
        current.characterId(),
        current.petId(),
        current.level(),
        current.exp(),
        nextSatiety,
        current.maxSatiety(),
        current.evolveStage(),
        current.summoned(),
        current.shapeId(),
        current.baseShapeId(),
        current.talentData(),
        current.statusPercentage(),
        now);
  }

  public AutoFeedResult tryAutoFeedSummonedPet(long characterId, int satietyGain, long expGain) {
    requirePositive(characterId, "characterId");
    validateGainArgs(satietyGain, expGain);
    return inWriteTxn(
        connection ->
            tryAutoFeedSummonedPetInTx(connection, characterId, null, satietyGain, expGain));
  }

  public AutoFeedResult tryAutoFeedSummonedPetInTx(
      Connection connection, long characterId, int satietyGain, long expGain) throws SQLException {
    return tryAutoFeedSummonedPetInTx(connection, characterId, null, satietyGain, expGain);
  }

  public AutoFeedResult tryAutoFeedSummonedPetInTx(
      Connection connection,
      long characterId,
      String explicitFoodItemId,
      int satietyGain,
      long expGain)
      throws SQLException {
    Objects.requireNonNull(connection, "connection");
    requirePositive(characterId, "characterId");
    validateGainArgs(satietyGain, expGain);
    Optional<String> configuredFood = resolveAutoFeedItemInTx(connection, characterId, explicitFoodItemId);
    if (configuredFood.isEmpty()) {
      return new AutoFeedResult(AutoFeedStatus.NOT_CONFIGURED, Optional.empty(), Optional.empty());
    }
    String foodItemId = configuredFood.get();
    if (!tableExists(connection, TABLE_PET_INSTANCE)) {
      return new AutoFeedResult(AutoFeedStatus.NO_ACTIVE_PET, Optional.of(foodItemId), Optional.empty());
    }
    Optional<PetInstance> activePet = findActivePet(connection, characterId);
    if (activePet.isEmpty()) {
      return new AutoFeedResult(AutoFeedStatus.NO_ACTIVE_PET, Optional.of(foodItemId), Optional.empty());
    }
    PetInstance active = activePet.get();
    if (!isBelowAutoFeedThreshold(active)) {
      return new AutoFeedResult(
          AutoFeedStatus.ABOVE_THRESHOLD, Optional.of(foodItemId), Optional.of(active));
    }
    if (!tableExists(connection, "character_inventory")
        || countAvailableInventoryInTx(connection, characterId, foodItemId) < 1L) {
      return new AutoFeedResult(
          AutoFeedStatus.INSUFFICIENT_FOOD, Optional.of(foodItemId), Optional.of(active));
    }
    PetInstance fed =
        feedPetInTx(connection, characterId, active.petSerial(), foodItemId, 1, satietyGain, expGain);
    return new AutoFeedResult(AutoFeedStatus.FED, Optional.of(foodItemId), Optional.of(fed));
  }

  public AutoFeedTickResult tickSummonedPetSatietyAndAutoFeed(
      long characterId, int satietyLoss, int satietyGain, long expGain) {
    requirePositive(characterId, "characterId");
    if (satietyLoss < 0) {
      throw new LifecycleException(Reason.INVALID_ARGUMENT, "satietyLoss must be non-negative");
    }
    validateGainArgs(satietyGain, expGain);
    return inWriteTxn(
        connection ->
            tickSummonedPetSatietyAndAutoFeedInTx(
                connection, characterId, satietyLoss, satietyGain, expGain));
  }

  public AutoFeedTickResult tickSummonedPetSatietyAndAutoFeedInTx(
      Connection connection, long characterId, int satietyLoss, int satietyGain, long expGain)
      throws SQLException {
    Objects.requireNonNull(connection, "connection");
    requirePositive(characterId, "characterId");
    if (satietyLoss < 0) {
      throw new LifecycleException(Reason.INVALID_ARGUMENT, "satietyLoss must be non-negative");
    }
    validateGainArgs(satietyGain, expGain);
    Optional<PetInstance> activePet =
        tableExists(connection, TABLE_PET_INSTANCE)
            ? findActivePet(connection, characterId)
            : Optional.empty();
    if (activePet.isEmpty()) {
      return new AutoFeedTickResult(
          new AutoFeedResult(AutoFeedStatus.NO_ACTIVE_PET, Optional.empty(), Optional.empty()),
          List.of());
    }
    PetInstance current = activePet.get();
    if (satietyLoss > 0 && current.satiety() > 0) {
      current = consumeSatietyInTx(connection, characterId, current.petSerial(), satietyLoss);
    }
    return tryAutoFeedActivePetWithSyncInTx(connection, characterId, current, satietyGain, expGain);
  }

  private AutoFeedTickResult tryAutoFeedActivePetWithSyncInTx(
      Connection connection, long characterId, PetInstance current, int satietyGain, long expGain)
      throws SQLException {
    Optional<String> configuredFood = resolveAutoFeedItemInTx(connection, characterId, null);
    if (configuredFood.isEmpty()) {
      return new AutoFeedTickResult(
          new AutoFeedResult(AutoFeedStatus.NOT_CONFIGURED, Optional.empty(), Optional.of(current)),
          List.of());
    }
    String foodItemId = configuredFood.get();
    if (!isBelowAutoFeedThreshold(current)) {
      return new AutoFeedTickResult(
          new AutoFeedResult(
              AutoFeedStatus.ABOVE_THRESHOLD, Optional.of(foodItemId), Optional.of(current)),
          List.of());
    }
    if (!tableExists(connection, "character_inventory")
        || countAvailableInventoryInTx(connection, characterId, foodItemId) < 1L) {
      return new AutoFeedTickResult(
          new AutoFeedResult(
              AutoFeedStatus.INSUFFICIENT_FOOD, Optional.of(foodItemId), Optional.of(current)),
          List.of());
    }
    if (isPetInExpedition(connection, characterId, current.petId(), current.petSerial())) {
      throw new LifecycleException(
          Reason.PET_ON_EXPEDITION,
          "Pet is currently bound to an active expedition: " + current.petSerial());
    }
    validatePetFoodItemInTx(connection, foodItemId);
    List<P12StockSaveBridge.InventorySlotSync> syncedSlots =
        deductInventoryItemInTx(connection, characterId, foodItemId, 1);
    PetInstance fed =
        applyFeedStatsInTx(connection, current, satietyGain, expGain, nowEpochSeconds());
    return new AutoFeedTickResult(
        new AutoFeedResult(AutoFeedStatus.FED, Optional.of(foodItemId), Optional.of(fed)),
        syncedSlots);
  }

  private Optional<String> resolveAutoFeedItemInTx(
      Connection connection, long characterId, String explicitFoodItemId) throws SQLException {
    if (explicitFoodItemId != null && !explicitFoodItemId.isBlank()) {
      return Optional.of(explicitFoodItemId);
    }
    if (characterId > Integer.MAX_VALUE) {
      return Optional.empty();
    }
    return PetFoodSelection.loadSelectedFoodInTx(connection, (int) characterId);
  }

  private boolean isBelowAutoFeedThreshold(PetInstance pet) {
    return (long) pet.satiety() * 100L
        < (long) pet.maxSatiety() * (long) rules.autoFeedSatietyPercent();
  }

  private static void validateFeedArgs(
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
    validateGainArgs(satietyGain, expGain);
  }

  private static void validateGainArgs(int satietyGain, long expGain) {
    if (satietyGain < 0 || expGain < 0 || (satietyGain == 0 && expGain == 0L)) {
      throw new LifecycleException(
          Reason.INVALID_ARGUMENT, "Feeding must provide positive satietyGain or expGain");
    }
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
        current.baseShapeId(),
        current.talentData(),
        current.statusPercentage(),
        now);
  }

  public PetInstance evolvePet(long characterId, long petSerial) {
    return evolvePet(characterId, petSerial, null);
  }

  public PetInstance evolvePetInTx(Connection connection, long characterId, long petSerial)
      throws SQLException {
    return evolvePetInTx(connection, characterId, petSerial, null);
  }

  public PetInstance evolvePet(long characterId, long petSerial, String newShapeId) {
    return inWriteTxn(connection -> evolvePetInTx(connection, characterId, petSerial, newShapeId));
  }

  public PetInstance evolvePetInTx(
      Connection connection, long characterId, long petSerial, String newShapeId)
      throws SQLException {
    Objects.requireNonNull(connection, "connection");
    requirePositive(characterId, "characterId");
    requirePositive(petSerial, "petSerial");
    long now = nowEpochSeconds();
    PetInstance current = loadOwnedPetOrThrow(connection, characterId, petSerial);
    if (isPetInExpedition(connection, characterId, current.petId(), petSerial)) {
      throw new LifecycleException(
          Reason.PET_ON_EXPEDITION,
          "Pet is currently bound to an active expedition: " + petSerial);
    }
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
    deductOptionalGoldInTx(
        connection, characterId, rule.goldCost(), Reason.EVOLVE_REQUIREMENT_NOT_MET);
    if (newShapeId != null && !newShapeId.isEmpty()) {
      requireValidShapeId(newShapeId, rules.transformRules());
    }
    deductInventoryItemInTx(connection, characterId, rule.materialItemId(), rule.materialCount());
    String effectiveShape = (newShapeId == null || newShapeId.isEmpty()) ? current.shapeId() : newShapeId;
    boolean updateBaseShape =
        newShapeId != null
            && (current.baseShapeId().isEmpty() || current.baseShapeId().equals(current.shapeId()));
    String effectiveBaseShape = updateBaseShape ? effectiveShape : current.baseShapeId();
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
    if (updateBaseShape) {
      upsertTransformStateInTx(
          connection,
          petSerial,
          effectiveBaseShape,
          current.talentData(),
          current.statusPercentage(),
          now);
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
        effectiveBaseShape,
        current.talentData(),
        current.statusPercentage(),
        now);
  }

  public PetInstance changePetShape(long characterId, long petSerial, String newShapeId) {
    return inWriteTxn(
        connection -> changePetShapeInTx(connection, characterId, petSerial, newShapeId));
  }

  public PetInstance changePetShapeInTx(
      Connection connection, long characterId, long petSerial, String newShapeId)
      throws SQLException {
    Objects.requireNonNull(connection, "connection");
    requirePositive(characterId, "characterId");
    requirePositive(petSerial, "petSerial");
    requireValidShapeId(newShapeId, rules.transformRules());
    long now = nowEpochSeconds();
    PetInstance current = loadOwnedPetOrThrow(connection, characterId, petSerial);
    requireNotInExpedition(connection, characterId, current.petId(), petSerial);
    if (newShapeId.equals(current.shapeId())) {
      throw new LifecycleException(
          Reason.TRANSFORM_REQUIREMENT_NOT_MET,
          "Pet already has shape_id: " + newShapeId);
    }
    deductOptionalGoldInTx(
        connection,
        characterId,
        rules.transformRules().changeShapeGoldCost(),
        Reason.TRANSFORM_REQUIREMENT_NOT_MET);
    deductOptionalMaterialInTx(
        connection, characterId, rules.transformRules().changeShapeCost(),
        rules.transformRules().zeroCostAllowed(), "changePetShape");
    updatePetShapeInTx(connection, characterId, petSerial, newShapeId, now);
    upsertTransformStateInTx(
        connection,
        petSerial,
        current.baseShapeId(),
        current.talentData(),
        current.statusPercentage(),
        now);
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
        newShapeId,
        current.baseShapeId(),
        current.talentData(),
        current.statusPercentage(),
        now);
  }

  public PetInstance restorePetShape(long characterId, long petSerial) {
    return inWriteTxn(connection -> restorePetShapeInTx(connection, characterId, petSerial));
  }

  public PetInstance restorePetShapeInTx(Connection connection, long characterId, long petSerial)
      throws SQLException {
    Objects.requireNonNull(connection, "connection");
    requirePositive(characterId, "characterId");
    requirePositive(petSerial, "petSerial");
    long now = nowEpochSeconds();
    PetInstance current = loadOwnedPetOrThrow(connection, characterId, petSerial);
    requireNotInExpedition(connection, characterId, current.petId(), petSerial);
    if (current.shapeId().equals(current.baseShapeId())) {
      throw new LifecycleException(
          Reason.TRANSFORM_REQUIREMENT_NOT_MET,
          "Pet shape already matches base_shape_id for pet_serial: " + petSerial);
    }
    deductOptionalGoldInTx(
        connection,
        characterId,
        rules.transformRules().restoreShapeGoldCost(),
        Reason.TRANSFORM_REQUIREMENT_NOT_MET);
    deductOptionalMaterialInTx(
        connection, characterId, rules.transformRules().restoreShapeCost(),
        rules.transformRules().zeroCostAllowed(), "restorePetShape");
    updatePetShapeInTx(connection, characterId, petSerial, current.baseShapeId(), now);
    upsertTransformStateInTx(
        connection,
        petSerial,
        current.baseShapeId(),
        current.talentData(),
        current.statusPercentage(),
        now);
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
        current.baseShapeId(),
        current.talentData(),
        current.statusPercentage(),
        now);
  }

  public PetInstance transferPetTalent(
      long characterId, long sourcePetSerial, long targetPetSerial) {
    return inWriteTxn(
        connection ->
            transferPetTalentInTx(connection, characterId, sourcePetSerial, targetPetSerial));
  }

  public PetInstance transferPetTalentInTx(
      Connection connection, long characterId, long sourcePetSerial, long targetPetSerial)
      throws SQLException {
    Objects.requireNonNull(connection, "connection");
    requirePositive(characterId, "characterId");
    requirePositive(sourcePetSerial, "sourcePetSerial");
    requirePositive(targetPetSerial, "targetPetSerial");
    if (sourcePetSerial == targetPetSerial) {
      throw new LifecycleException(
          Reason.INVALID_ARGUMENT, "sourcePetSerial and targetPetSerial must differ");
    }
    long now = nowEpochSeconds();
    PetInstance source = loadOwnedPetOrThrow(connection, characterId, sourcePetSerial);
    PetInstance target = loadOwnedPetOrThrow(connection, characterId, targetPetSerial);
    requireNotInExpedition(connection, characterId, source.petId(), sourcePetSerial);
    requireNotInExpedition(connection, characterId, target.petId(), targetPetSerial);
    if (source.talentData().isBlank()) {
      throw new LifecycleException(
          Reason.TRANSFORM_REQUIREMENT_NOT_MET,
          "Source pet has no talent_data to transfer: " + sourcePetSerial);
    }
    deductOptionalGoldInTx(
        connection,
        characterId,
        rules.transformRules().talentTransferGoldCost(),
        Reason.TRANSFORM_REQUIREMENT_NOT_MET);
    deductOptionalMaterialInTx(
        connection, characterId, rules.transformRules().transferTalentCost(),
        rules.transformRules().zeroCostAllowed(), "transferPetTalent");
    String transferredTalent = source.talentData();
    touchPetUpdatedAtInTx(connection, characterId, sourcePetSerial, now);
    touchPetUpdatedAtInTx(connection, characterId, targetPetSerial, now);
    upsertTransformStateInTx(
        connection,
        sourcePetSerial,
        source.baseShapeId(),
        "",
        source.statusPercentage(),
        now);
    upsertTransformStateInTx(
        connection,
        targetPetSerial,
        target.baseShapeId(),
        transferredTalent,
        target.statusPercentage(),
        now);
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
        target.baseShapeId(),
        transferredTalent,
        target.statusPercentage(),
        now);
  }

  public PetInstance reidentifyPet(long characterId, long petSerial, String newTalentData) {
    return inWriteTxn(
        connection -> reidentifyPetInTx(connection, characterId, petSerial, newTalentData));
  }

  public PetInstance reidentifyPetInTx(
      Connection connection, long characterId, long petSerial, String newTalentData)
      throws SQLException {
    Objects.requireNonNull(connection, "connection");
    requirePositive(characterId, "characterId");
    requirePositive(petSerial, "petSerial");
    requireNonBlank(newTalentData, "newTalentData");
    if (newTalentData.length() > rules.transformRules().maxTalentDataLength()) {
      throw new LifecycleException(
          Reason.INVALID_ARGUMENT,
          "newTalentData exceeds max length " + rules.transformRules().maxTalentDataLength());
    }
    long now = nowEpochSeconds();
    PetInstance current = loadOwnedPetOrThrow(connection, characterId, petSerial);
    requireNotInExpedition(connection, characterId, current.petId(), petSerial);
    deductOptionalMaterialInTx(
        connection, characterId, rules.transformRules().reidentifyCost(),
        rules.transformRules().zeroCostAllowed(), "reidentifyPet");
    touchPetUpdatedAtInTx(connection, characterId, petSerial, now);
    upsertTransformStateInTx(
        connection,
        petSerial,
        current.baseShapeId(),
        newTalentData,
        current.statusPercentage(),
        now);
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
        current.baseShapeId(),
        newTalentData,
        current.statusPercentage(),
        now);
  }

  public PetInstance changePetStatusPercentage(
      long characterId, long petSerial, int newStatusPercentage) {
    return inWriteTxn(
        connection ->
            changePetStatusPercentageInTx(connection, characterId, petSerial, newStatusPercentage));
  }

  public PetInstance changePetStatusPercentageInTx(
      Connection connection, long characterId, long petSerial, int newStatusPercentage)
      throws SQLException {
    Objects.requireNonNull(connection, "connection");
    requirePositive(characterId, "characterId");
    requirePositive(petSerial, "petSerial");
    TransformRules tr = rules.transformRules();
    if (newStatusPercentage < tr.minStatusPercentage()
        || newStatusPercentage > tr.maxStatusPercentage()) {
      throw new LifecycleException(
          Reason.INVALID_ARGUMENT,
          "newStatusPercentage must be between "
              + tr.minStatusPercentage()
              + " and "
              + tr.maxStatusPercentage());
    }
    long now = nowEpochSeconds();
    PetInstance current = loadOwnedPetOrThrow(connection, characterId, petSerial);
    requireNotInExpedition(connection, characterId, current.petId(), petSerial);
    deductOptionalGoldInTx(
        connection, characterId, tr.rerollStatGoldCost(), Reason.TRANSFORM_REQUIREMENT_NOT_MET);
    deductOptionalMaterialInTx(
        connection, characterId, tr.changeStatusPercentageCost(),
        tr.zeroCostAllowed(), "changePetStatusPercentage");
    touchPetUpdatedAtInTx(connection, characterId, petSerial, now);
    upsertTransformStateInTx(
        connection,
        petSerial,
        current.baseShapeId(),
        current.talentData(),
        newStatusPercentage,
        now);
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
        current.baseShapeId(),
        current.talentData(),
        newStatusPercentage,
        now);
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
      if (isPetInExpedition(connection, characterId, current.petId(), petSerial)) {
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
        current.baseShapeId(),
        current.talentData(),
        current.statusPercentage(),
        now);
  }

  public PetInstance setPetTalent(long characterId, long petSerial, String talentId) {
    requirePositive(characterId, "characterId");
    requirePositive(petSerial, "petSerial");
    String normalized = talentId == null ? "" : talentId.trim();
    if (normalized.length() > rules.transformRules().maxTalentDataLength()) {
      throw new LifecycleException(
          Reason.INVALID_ARGUMENT,
          "talentId exceeds max length " + rules.transformRules().maxTalentDataLength());
    }
    long now = nowEpochSeconds();
    return inWriteTxn(
        connection -> {
          PetInstance current = loadOwnedPetOrThrow(connection, characterId, petSerial);
          if (isPetInExpedition(connection, characterId, current.petId(), petSerial)) {
            throw new LifecycleException(
                Reason.PET_ON_EXPEDITION,
                "Pet is currently bound to an active expedition: " + petSerial);
          }
          touchPetUpdatedAtInTx(connection, characterId, petSerial, now);
          upsertTransformStateInTx(
              connection,
              petSerial,
              current.baseShapeId(),
              normalized,
              current.statusPercentage(),
              now);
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
              current.baseShapeId(),
              normalized,
              current.statusPercentage(),
              now);
        });
  }

  public static Optional<PetInstance> getPetInTx(
      Connection connection, long characterId, long petSerial) throws SQLException {
    Objects.requireNonNull(connection, "connection");
    if (characterId <= 0L || petSerial <= 0L || !tableExists(connection, TABLE_PET_INSTANCE)) {
      return Optional.empty();
    }
    return findOwnedPet(connection, characterId, petSerial, TransformRules.DEFAULT_STATUS_PERCENTAGE);
  }

  public static void registerPetInventoryLinkInTx(
      Connection connection, long characterId, long petSerial, long nowEpochSeconds)
      throws SQLException {
    Objects.requireNonNull(connection, "connection");
    requirePositive(characterId, "characterId");
    requirePositive(petSerial, "petSerial");
    if (!tableExists(connection, TABLE_PET_INVENTORY_LINK)) {
      return;
    }
    String sql =
        """
        INSERT INTO p19_pet_inventory_link (pet_serial, character_id, created_at)
        VALUES (?, ?, ?)
        ON CONFLICT(pet_serial) DO UPDATE SET
          character_id = excluded.character_id,
          created_at = excluded.created_at
        """;
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setLong(1, petSerial);
      ps.setLong(2, characterId);
      ps.setLong(3, Math.max(0L, nowEpochSeconds));
      ps.executeUpdate();
    }
  }

  public static boolean isPetInventoryAliveInTx(
      Connection connection, long characterId, long petSerial) throws SQLException {
    Objects.requireNonNull(connection, "connection");
    if (characterId <= 0L || petSerial <= 0L) {
      return false;
    }
    if (!tableExists(connection, "character_inventory")) {
      return true;
    }
    boolean linked = hasPetInventoryLinkInTx(connection, petSerial);
    boolean hasAnyRow = linked || hasAnyPetInventoryRowInTx(connection, petSerial);
    if (!hasAnyRow) {
      return true;
    }
    return hasLivePetInventoryRowInTx(connection, characterId, petSerial);
  }

  public static boolean deletePetInstanceInTx(
      Connection connection, long characterId, long petSerial) throws SQLException {
    Objects.requireNonNull(connection, "connection");
    if (characterId <= 0L || petSerial <= 0L) {
      return false;
    }
    int deleted = 0;
    if (tableExists(connection, TABLE_PET_INSTANCE)) {
      String sql = "DELETE FROM p19_pet_instance WHERE pet_serial = ? AND character_id = ?";
      try (PreparedStatement ps = connection.prepareStatement(sql)) {
        ps.setLong(1, petSerial);
        ps.setLong(2, characterId);
        deleted = ps.executeUpdate();
      }
    }
    if (deleted > 0 && tableExists(connection, TABLE_PET_TRANSFORM_STATE)) {
      String sql = "DELETE FROM p19_pet_transform_state WHERE pet_serial = ?";
      try (PreparedStatement ps = connection.prepareStatement(sql)) {
        ps.setLong(1, petSerial);
        ps.executeUpdate();
      }
    }
    if (tableExists(connection, TABLE_PET_INVENTORY_LINK)) {
      String sql = "DELETE FROM p19_pet_inventory_link WHERE pet_serial = ? AND character_id = ?";
      try (PreparedStatement ps = connection.prepareStatement(sql)) {
        ps.setLong(1, petSerial);
        ps.setLong(2, characterId);
        ps.executeUpdate();
      }
    }
    if (deleted > 0 && tableExists(connection, TABLE_SERVANT_RIDE_STATE)) {
      String sql =
          "UPDATE p19_servant_ride_state SET riding = 0"
              + " WHERE character_id = ? AND servant_serial = ? AND riding = 1";
      try (PreparedStatement ps = connection.prepareStatement(sql)) {
        ps.setLong(1, characterId);
        ps.setLong(2, petSerial);
        ps.executeUpdate();
      }
    }
    return deleted > 0;
  }

  public static boolean isPetInExpeditionInTx(Connection connection, long petSerial)
      throws SQLException {
    return petSerial > 0L && isPetInExpedition(connection, petSerial);
  }

  public static boolean isPetInExpeditionInTx(
      Connection connection, long characterId, String petId, long petSerial) throws SQLException {
    Objects.requireNonNull(connection, "connection");
    if (characterId <= 0L && petSerial <= 0L) {
      return false;
    }
    return isPetInExpedition(connection, characterId, petId, petSerial);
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
    PetInstance current = loadOwnedPetOrThrow(
        connection, characterId, petSerial, activeRules.transformRules().defaultStatusPercentage());
    requireNotInExpedition(connection, characterId, current.petId(), petSerial);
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
    if (newShapeId != null && !newShapeId.isEmpty()) {
      requireValidShapeId(newShapeId, activeRules.transformRules());
    }
    String effectiveShape =
        newShapeId == null || newShapeId.isEmpty() ? current.shapeId() : newShapeId;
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
    if (tableExists(connection, TABLE_PET_TRANSFORM_STATE)) {
      upsertTransformStateInTx(
          connection, petSerial, current.baseShapeId(), current.talentData(),
          current.statusPercentage(), nowEpochSeconds);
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
        current.baseShapeId(),
        current.talentData(),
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
    int defaultPct = TransformRules.DEFAULT_STATUS_PERCENTAGE;
    PetInstance source = loadOwnedPetOrThrow(connection, characterId, sourcePetSerial, defaultPct);
    PetInstance target = loadOwnedPetOrThrow(connection, characterId, targetPetSerial, defaultPct);
    requireNotInExpedition(connection, characterId, source.petId(), sourcePetSerial);
    requireNotInExpedition(connection, characterId, target.petId(), targetPetSerial);
    if (source.talentData() == null || source.talentData().isBlank()) {
      throw new LifecycleException(
          Reason.TRANSFORM_REQUIREMENT_NOT_MET,
          "Source pet has no talent to transfer: " + sourcePetSerial);
    }
    touchPetUpdatedAtInTx(connection, characterId, sourcePetSerial, nowEpochSeconds);
    touchPetUpdatedAtInTx(connection, characterId, targetPetSerial, nowEpochSeconds);
    upsertTransformStateInTx(
        connection, sourcePetSerial, source.baseShapeId(), "",
        source.statusPercentage(), nowEpochSeconds);
    upsertTransformStateInTx(
        connection, targetPetSerial, target.baseShapeId(), source.talentData(),
        target.statusPercentage(), nowEpochSeconds);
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
        target.baseShapeId(),
        source.talentData(),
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
    requireValidShapeId(newShapeId, null);
    String normalized = newShapeId;
    PetInstance current = loadOwnedPetOrThrow(
        connection, characterId, petSerial, TransformRules.DEFAULT_STATUS_PERCENTAGE);
    requireNotInExpedition(connection, characterId, current.petId(), petSerial);
    if (normalized.equals(current.shapeId())) {
      throw new LifecycleException(
          Reason.TRANSFORM_REQUIREMENT_NOT_MET,
          "Pet already has shape: " + normalized);
    }
    updatePetShapeInTx(connection, characterId, petSerial, normalized, nowEpochSeconds);
    upsertTransformStateInTx(
        connection, petSerial, current.baseShapeId(), current.talentData(),
        current.statusPercentage(), nowEpochSeconds);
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
        current.baseShapeId(),
        current.talentData(),
        current.statusPercentage(),
        nowEpochSeconds);
  }

  public static PetInstance restorePetShapeInTx(
      Connection connection, long characterId, long petSerial, long nowEpochSeconds)
      throws SQLException {
    requirePositive(characterId, "characterId");
    requirePositive(petSerial, "petSerial");
    PetInstance current = loadOwnedPetOrThrow(
        connection, characterId, petSerial, TransformRules.DEFAULT_STATUS_PERCENTAGE);
    requireNotInExpedition(connection, characterId, current.petId(), petSerial);
    String original = current.baseShapeId() == null ? "" : current.baseShapeId();
    if (original.equals(current.shapeId())) {
      throw new LifecycleException(
          Reason.TRANSFORM_REQUIREMENT_NOT_MET,
          "Pet is already in its original shape: " + petSerial);
    }
    updatePetShapeInTx(connection, characterId, petSerial, original, nowEpochSeconds);
    upsertTransformStateInTx(
        connection, petSerial, original, current.talentData(),
        current.statusPercentage(), nowEpochSeconds);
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
        current.talentData(),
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
    PetInstance current = loadOwnedPetOrThrow(
        connection, characterId, petSerial, transformRules.defaultStatusPercentage());
    requireNotInExpedition(connection, characterId, current.petId(), petSerial);
    touchPetUpdatedAtInTx(connection, characterId, petSerial, nowEpochSeconds);
    upsertTransformStateInTx(
        connection, petSerial, current.baseShapeId(), current.talentData(),
        newPercentage, nowEpochSeconds);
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
        current.baseShapeId(),
        current.talentData(),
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
    boolean hasTransform = tableExists(connection, TABLE_PET_TRANSFORM_STATE);
    String sql =
        hasTransform
            ? """
              SELECT p.pet_serial, p.character_id, p.pet_id, p.level, p.exp, p.satiety,
                     p.max_satiety, p.evolve_stage, p.summoned, p.shape_id,
                     COALESCE(t.base_shape_id, p.shape_id),
                     COALESCE(t.talent_data, ''),
                     COALESCE(t.status_percentage, ?),
                     MAX(p.updated_at, COALESCE(t.updated_at, p.updated_at))
                FROM p19_pet_instance p
                LEFT JOIN p19_pet_transform_state t ON p.pet_serial = t.pet_serial
               WHERE p.character_id = ?
               ORDER BY p.pet_serial ASC
              """
            : """
              SELECT pet_serial, character_id, pet_id, level, exp, satiety, max_satiety,
                     evolve_stage, summoned, shape_id, updated_at
                FROM p19_pet_instance
               WHERE character_id = ?
               ORDER BY pet_serial ASC
              """;
    List<PetInstance> candidates = new ArrayList<>();
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      if (hasTransform) {
        ps.setInt(1, rules.transformRules().defaultStatusPercentage());
        ps.setLong(2, characterId);
      } else {
        ps.setLong(1, characterId);
      }
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          candidates.add(readPetRow(rs, hasTransform));
        }
      }
    }
    List<PetInstance> result = new ArrayList<>(candidates.size());
    for (PetInstance pet : candidates) {
      if (isPetInventoryAliveInTx(connection, characterId, pet.petSerial())) {
        result.add(pet);
      }
    }
    return List.copyOf(result);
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
    boolean hasTransform = tableExists(connection, TABLE_PET_TRANSFORM_STATE);
    String sql =
        hasTransform
            ? """
              SELECT p.pet_serial, p.character_id, p.pet_id, p.level, p.exp, p.satiety,
                     p.max_satiety, p.evolve_stage, p.summoned, p.shape_id,
                     COALESCE(t.base_shape_id, p.shape_id),
                     COALESCE(t.talent_data, ''),
                     COALESCE(t.status_percentage, ?),
                     MAX(p.updated_at, COALESCE(t.updated_at, p.updated_at))
                FROM p19_pet_instance p
                LEFT JOIN p19_pet_transform_state t ON p.pet_serial = t.pet_serial
               WHERE p.character_id = ? AND p.summoned = 1
               LIMIT 1
              """
            : """
              SELECT pet_serial, character_id, pet_id, level, exp, satiety, max_satiety,
                     evolve_stage, summoned, shape_id, updated_at
                FROM p19_pet_instance
               WHERE character_id = ? AND summoned = 1
               LIMIT 1
              """;
    PetInstance active = null;
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      if (hasTransform) {
        ps.setInt(1, rules.transformRules().defaultStatusPercentage());
        ps.setLong(2, characterId);
      } else {
        ps.setLong(1, characterId);
      }
      try (ResultSet rs = ps.executeQuery()) {
        if (rs.next()) {
          active = readPetRow(rs, hasTransform);
        }
      }
    }
    if (active == null || !isPetInventoryAliveInTx(connection, characterId, active.petSerial())) {
      return Optional.empty();
    }
    return Optional.of(active);
  }

  public List<Long> activePetSerials(long characterId) {
    Optional<PetInstance> active = getActivePet(characterId);
    if (active.isEmpty()) {
      return List.of();
    }
    return List.of(active.get().petSerial());
  }

  public List<Long> activePetSerialsInTx(Connection connection, long characterId)
      throws SQLException {
    Optional<PetInstance> active = getActivePetInTx(connection, characterId);
    if (active.isEmpty()) {
      return List.of();
    }
    return List.of(active.get().petSerial());
  }

  public Optional<PetProjection> queryPetProjection(long characterId, long petSerial) {
    requirePositive(characterId, "characterId");
    requirePositive(petSerial, "petSerial");
    try (Connection connection = db.open()) {
      return queryPetProjectionInTx(connection, characterId, petSerial);
    } catch (SQLException ex) {
      throw new LifecycleException(
          Reason.DATABASE_ERROR, "Failed to query pet projection " + petSerial, ex);
    }
  }

  public Optional<PetProjection> queryPetProjectionInTx(
      Connection connection, long characterId, long petSerial) throws SQLException {
    Objects.requireNonNull(connection, "connection");
    requirePositive(characterId, "characterId");
    requirePositive(petSerial, "petSerial");
    if (!tableExists(connection, TABLE_PET_INSTANCE)) {
      return Optional.empty();
    }
    Optional<PetInstance> pet = findOwnedPet(connection, characterId, petSerial);
    if (pet.isEmpty()) {
      return Optional.empty();
    }
    boolean onExpedition =
        isPetInExpedition(connection, characterId, pet.get().petId(), petSerial);
    return Optional.of(PetProjection.from(pet.get(), onExpedition));
  }

  public List<PetProjection> listPetProjections(long characterId) {
    requirePositive(characterId, "characterId");
    try (Connection connection = db.open()) {
      return listPetProjectionsInTx(connection, characterId);
    } catch (SQLException ex) {
      throw new LifecycleException(
          Reason.DATABASE_ERROR,
          "Failed to list pet projections for character " + characterId,
          ex);
    }
  }

  public List<PetProjection> listPetProjectionsInTx(Connection connection, long characterId)
      throws SQLException {
    Objects.requireNonNull(connection, "connection");
    requirePositive(characterId, "characterId");
    if (!tableExists(connection, TABLE_PET_INSTANCE)) {
      return List.of();
    }
    boolean hasTransform = tableExists(connection, TABLE_PET_TRANSFORM_STATE);
    boolean hasExpedition = tableExists(connection, TABLE_EXPLORE_PET_BINDING);
    StringBuilder sql = new StringBuilder();
    sql.append(
        "SELECT p.pet_serial, p.character_id, p.pet_id, p.level, p.exp, p.satiety, "
            + "p.max_satiety, p.evolve_stage, p.summoned, p.shape_id, ");
    if (hasTransform) {
      sql.append(
          "COALESCE(t.base_shape_id, p.shape_id), COALESCE(t.talent_data, ''), "
              + "COALESCE(t.status_percentage, ?), "
              + "MAX(p.updated_at, COALESCE(t.updated_at, p.updated_at)), ");
    } else {
      sql.append("p.shape_id, '', ?, p.updated_at, ");
    }
    if (hasExpedition) {
      sql.append(expeditionExistsExpr(connection));
    } else {
      sql.append("0 ");
    }
    sql.append("FROM p19_pet_instance p ");
    if (hasTransform) {
      sql.append("LEFT JOIN p19_pet_transform_state t ON p.pet_serial = t.pet_serial ");
    }
    sql.append("WHERE p.character_id = ? ORDER BY p.pet_serial ASC");
    List<PetProjection> candidates = new ArrayList<>();
    try (PreparedStatement ps = connection.prepareStatement(sql.toString())) {
      ps.setInt(1, rules.transformRules().defaultStatusPercentage());
      ps.setLong(2, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          PetInstance pet = readMergedPetRow(rs);
          boolean onExpedition = rs.getInt(15) != 0;
          candidates.add(PetProjection.from(pet, onExpedition));
        }
      }
    }
    List<PetProjection> result = new ArrayList<>(candidates.size());
    for (PetProjection projection : candidates) {
      if (isPetInventoryAliveInTx(connection, characterId, projection.petSerial())) {
        result.add(projection);
      }
    }
    return List.copyOf(result);
  }

  public boolean canDispatchToExpedition(long characterId, long petSerial) {
    requirePositive(characterId, "characterId");
    requirePositive(petSerial, "petSerial");
    try (Connection connection = db.open()) {
      return canDispatchToExpeditionInTx(connection, characterId, petSerial);
    } catch (SQLException ex) {
      throw new LifecycleException(
          Reason.DATABASE_ERROR, "Failed to check expedition eligibility for pet " + petSerial, ex);
    }
  }

  public boolean canDispatchToExpeditionInTx(
      Connection connection, long characterId, long petSerial) throws SQLException {
    Objects.requireNonNull(connection, "connection");
    requirePositive(characterId, "characterId");
    requirePositive(petSerial, "petSerial");
    if (!tableExists(connection, TABLE_PET_INSTANCE)) {
      return false;
    }
    Optional<PetInstance> pet = findOwnedPet(connection, characterId, petSerial);
    if (pet.isEmpty() || pet.get().summoned()) {
      return false;
    }
    if (isPetRiding(connection, characterId, pet.get().petId(), petSerial)) {
      return false;
    }
    return !isPetInExpedition(connection, characterId, pet.get().petId(), petSerial);
  }

  public ServantRideState mountServant(long characterId, String servantId, long servantSerial) {
    return mountServant(characterId, servantId, servantSerial, defaultAuthorizer);
  }

  public ServantRideState mountServantInTx(
      Connection connection, long characterId, String servantId, long servantSerial)
      throws SQLException {
    return mountServantInTx(connection, characterId, servantId, servantSerial, defaultAuthorizer);
  }

  public ServantRideState mountServant(
      long characterId, String servantId, long servantSerial, ServantAuthorizer authorizer) {
    return inWriteTxn(
        connection ->
            mountServantInTx(connection, characterId, servantId, servantSerial, authorizer));
  }

  public ServantRideState mountServantInTx(
      Connection connection,
      long characterId,
      String servantId,
      long servantSerial,
      ServantAuthorizer authorizer)
      throws SQLException {
    Objects.requireNonNull(connection, "connection");
    requirePositive(characterId, "characterId");
    requireNonBlank(servantId, "servantId");
    requirePositive(servantSerial, "servantSerial");
    Objects.requireNonNull(authorizer, "authorizer");
    long now = nowEpochSeconds();
    if (isPetInExpedition(connection, characterId, servantId, servantSerial)) {
      throw new LifecycleException(
          Reason.PET_ON_EXPEDITION,
          "Servant/pet is currently bound to an active expedition: " + servantId);
    }
    if (!authorizer.isAuthorized(connection, characterId, servantId, servantSerial)) {
      throw new LifecycleException(
          Reason.SERVANT_NOT_AUTHORIZED,
          "Character " + characterId + " is not authorized to mount servant " + servantId);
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
  }

  public ServantRideState dismountServant(long characterId) {
    return inWriteTxn(connection -> dismountServantInTx(connection, characterId));
  }

  public ServantRideState dismountServantInTx(Connection connection, long characterId)
      throws SQLException {
    Objects.requireNonNull(connection, "connection");
    requirePositive(characterId, "characterId");
    long now = nowEpochSeconds();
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
    return new ServantRideState(characterId, prior.servantId(), prior.servantSerial(), false, now);
  }

  public Optional<ServantRideState> getServantRideState(long characterId) {
    requirePositive(characterId, "characterId");
    try (Connection connection = db.open()) {
      return getServantRideStateInTx(connection, characterId);
    } catch (SQLException ex) {
      throw new LifecycleException(
          Reason.DATABASE_ERROR,
          "Failed to query servant ride state for character " + characterId,
          ex);
    }
  }

  public Optional<ServantRideState> getServantRideStateInTx(
      Connection connection, long characterId) throws SQLException {
    Objects.requireNonNull(connection, "connection");
    requirePositive(characterId, "characterId");
    if (!tableExists(connection, TABLE_SERVANT_RIDE_STATE)) {
      return Optional.empty();
    }
    return findServantRideState(connection, characterId);
  }

  public MountStatus getMountStatus(long characterId, int townVehicleHash) {
    requirePositive(characterId, "characterId");
    try (Connection connection = db.open()) {
      return getMountStatusInTx(connection, characterId, townVehicleHash);
    } catch (SQLException ex) {
      throw new LifecycleException(
          Reason.DATABASE_ERROR,
          "Failed to query mount status for character " + characterId,
          ex);
    }
  }

  public MountStatus getMountStatusInTx(
      Connection connection, long characterId, int townVehicleHash) throws SQLException {
    Objects.requireNonNull(connection, "connection");
    requirePositive(characterId, "characterId");
    Optional<ServantRideState> servantRide = getServantRideStateInTx(connection, characterId);
    boolean ridingServant = servantRide.isPresent() && servantRide.get().riding();
    boolean vehicleOwned =
        townVehicleHash != 0
            && tableExists(connection, TABLE_PERMANENT_VEHICLE)
            && tableExists(connection, TABLE_CHARACTER_VEHICLE)
            && VehicleValidationService.resolveOwnedVehicleId(
                    connection, characterId, townVehicleHash, nowEpochSeconds())
                .isPresent();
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

  private record InventoryStack(long rowId, int tab, int slotIndex, int stackCount) {}

  private static long countAvailableInventoryInTx(
      Connection connection, long characterId, String itemId) throws SQLException {
    String expireClause =
        TradeModels.columnExists(connection, "character_inventory", "expire_time")
            ? " AND (COALESCE(expire_time, '') = '' OR julianday(expire_time) > julianday('now'))"
            : "";
    String sql =
        "SELECT COALESCE(SUM(stack_count), 0) FROM character_inventory"
            + " WHERE character_id = ? AND item_id = ? AND equipped = 0 AND slot_index >= 0"
            + " AND stack_count > 0"
            + expireClause;
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      ps.setString(2, itemId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private Optional<PetInstance> findActivePet(Connection connection, long characterId)
      throws SQLException {
    return getActivePetInTx(connection, characterId);
  }

  private static void validatePetFoodItemInTx(Connection connection, String foodItemId)
      throws SQLException {
    if (tableExists(connection, "ItemInfo") && hasPetFoodCatalogColumns(connection)) {
      String sql =
          """
          SELECT 1
            FROM ItemInfo
           WHERE Id = ?
             AND InventoryTab = 'PET_CONSUME_TAB'
             AND UsableInfo_CooldownCategory = 'PET_Food'
             AND UsableInfo_UseEffect = 'RESTORE_DURABILITY'
           LIMIT 1
          """;
      try (PreparedStatement ps = connection.prepareStatement(sql)) {
        ps.setString(1, foodItemId);
        try (ResultSet rs = ps.executeQuery()) {
          if (rs.next()) {
            return;
          }
        }
      }
      throw new LifecycleException(
          Reason.INVALID_ARGUMENT, "Item is not an allowed pet food template: " + foodItemId);
    }
    String normalized = foodItemId.trim().toUpperCase(Locale.ROOT);
    if (!SAFE_ITEM_ID_PATTERN.matcher(normalized).matches()
        || !ALLOWED_PET_FOOD_PATTERN.matcher(normalized).matches()) {
      throw new LifecycleException(
          Reason.INVALID_ARGUMENT, "Item is not an allowed pet food template: " + foodItemId);
    }
  }

  private static boolean hasPetFoodCatalogColumns(Connection connection) throws SQLException {
    String sql =
        """
        SELECT count(*)
          FROM pragma_table_info('ItemInfo')
         WHERE name IN ('Id', 'InventoryTab', 'UsableInfo_CooldownCategory', 'UsableInfo_UseEffect')
        """;
    try (PreparedStatement ps = connection.prepareStatement(sql);
        ResultSet rs = ps.executeQuery()) {
      return rs.next() && rs.getInt(1) == 4;
    }
  }

  private static List<P12StockSaveBridge.InventorySlotSync> deductInventoryItemInTx(
      Connection connection, long characterId, String itemId, int requiredCount) throws SQLException {
    String expireClause =
        TradeModels.columnExists(connection, "character_inventory", "expire_time")
            ? " AND (COALESCE(expire_time, '') = '' OR julianday(expire_time) > julianday('now'))"
            : "";
    String tabExpr =
        hasColumn(connection, "character_inventory", "tab") ? "tab" : "0";
    String querySql =
        "SELECT id, " + tabExpr + ", slot_index, stack_count FROM character_inventory"
            + " WHERE character_id = ? AND item_id = ? AND equipped = 0 AND slot_index >= 0"
            + " AND stack_count > 0"
            + expireClause
            + " ORDER BY slot_index ASC, id ASC";
    List<InventoryStack> stacks = new ArrayList<>();
    long totalAvailable = 0L;
    try (PreparedStatement ps = connection.prepareStatement(querySql)) {
      ps.setLong(1, characterId);
      ps.setString(2, itemId);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          int count = rs.getInt(4);
          stacks.add(new InventoryStack(rs.getLong(1), rs.getInt(2), rs.getInt(3), count));
          totalAvailable += count;
        }
      }
    }
    if (totalAvailable < requiredCount) {
      throw new LifecycleException(
          Reason.INSUFFICIENT_ITEM,
          "Insufficient item " + itemId + ": required=" + requiredCount + ", available=" + totalAvailable);
    }
    List<P12StockSaveBridge.InventorySlotSync> syncedSlots = new ArrayList<>();
    int remaining = requiredCount;
    for (InventoryStack stack : stacks) {
      if (remaining == 0) {
        break;
      }
      if (stack.stackCount() <= remaining) {
        String deleteSql =
            "DELETE FROM character_inventory"
                + " WHERE id = ? AND character_id = ? AND equipped = 0 AND slot_index >= 0"
                + " AND stack_count = ?"
                + expireClause;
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
        syncedSlots.add(new P12StockSaveBridge.InventorySlotSync(stack.tab(), stack.slotIndex(), 0));
        remaining -= stack.stackCount();
      } else {
        String updateSql =
            "UPDATE character_inventory SET stack_count = stack_count - ?"
                + " WHERE id = ? AND character_id = ? AND equipped = 0 AND slot_index >= 0"
                + " AND stack_count >= ?"
                + expireClause;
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
        syncedSlots.add(new P12StockSaveBridge.InventorySlotSync(stack.tab(), stack.slotIndex(), 0));
        remaining = 0;
      }
    }
    return List.copyOf(syncedSlots);
  }

  private static boolean defaultServantAuthorizer(
      Connection connection, long characterId, String servantId, long servantSerial)
      throws SQLException {
    if (matchesOwnedPetInstance(connection, characterId, servantId, servantSerial)) {
      return true;
    }
    if (petSerialExists(connection, servantSerial)
        || characterHasPetInstance(connection, characterId, servantId)) {
      return false;
    }
    long accountId = lookupAccountId(connection, characterId);
    if (accountId <= 0L) {
      return false;
    }
    if (hasAccountCollectionEntry(connection, accountId, servantId)) {
      return matchesInventorySerialOrCollectionOnly(
          connection, characterId, servantId, servantSerial);
    }
    return hasPermanentVehicleEntry(connection, accountId, servantId);
  }

  private static boolean matchesOwnedPetInstance(
      Connection connection, long characterId, String servantId, long servantSerial)
      throws SQLException {
    String petSql =
        """
        SELECT 1
          FROM p19_pet_instance
         WHERE pet_serial = ? AND character_id = ? AND pet_id = ?
         LIMIT 1
        """;
    boolean matched;
    try (PreparedStatement ps = connection.prepareStatement(petSql)) {
      ps.setLong(1, servantSerial);
      ps.setLong(2, characterId);
      ps.setString(3, servantId);
      try (ResultSet rs = ps.executeQuery()) {
        matched = rs.next();
      }
    }
    return matched && isPetInventoryAliveInTx(connection, characterId, servantSerial);
  }

  private static boolean characterHasPetInstance(
      Connection connection, long characterId, String petId) throws SQLException {
    String sql =
        """
        SELECT 1
          FROM p19_pet_instance
         WHERE character_id = ? AND pet_id = ?
         LIMIT 1
        """;
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      ps.setString(2, petId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static boolean hasAccountCollectionEntry(
      Connection connection, long accountId, String servantId) throws SQLException {
    if (!tableExists(connection, "p4_account_collection")) {
      return false;
    }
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
        return rs.next();
      }
    }
  }

  private static boolean matchesInventorySerialOrCollectionOnly(
      Connection connection, long characterId, String servantId, long servantSerial)
      throws SQLException {
    if (!tableExists(connection, "character_inventory")) {
      return true;
    }
    boolean hasSerialHi = TradeModels.columnExists(connection, "character_inventory", "item_serial_hi");
    String existsPredicate =
        hasSerialHi
            ? "(item_serial > 0 OR COALESCE(item_serial_hi, 0) > 0)"
            : "item_serial > 0";
    String existsSql =
        "SELECT 1 FROM character_inventory"
            + " WHERE character_id = ? AND item_id = ? AND "
            + existsPredicate
            + " LIMIT 1";
    boolean hasConcreteSerial;
    try (PreparedStatement ps = connection.prepareStatement(existsSql)) {
      ps.setLong(1, characterId);
      ps.setString(2, servantId);
      try (ResultSet rs = ps.executeQuery()) {
        hasConcreteSerial = rs.next();
      }
    }
    if (!hasConcreteSerial) {
      return true;
    }
    String serialClause =
        hasSerialHi
            ? "((COALESCE(item_serial_hi, 0) = 0 AND item_serial = ?)"
                + " OR ((COALESCE(item_serial_hi, 0) << 32) | (item_serial & 4294967295)) = ?)"
            : "item_serial = ?";
    String matchSql =
        "SELECT 1 FROM character_inventory"
            + " WHERE character_id = ? AND item_id = ? AND "
            + serialClause
            + " AND slot_index >= 0 AND stack_count > 0"
            + inventoryExpireClause(connection)
            + " LIMIT 1";
    try (PreparedStatement ps = connection.prepareStatement(matchSql)) {
      ps.setLong(1, characterId);
      ps.setString(2, servantId);
      ps.setLong(3, servantSerial);
      if (hasSerialHi) {
        ps.setLong(4, servantSerial);
      }
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static boolean hasPermanentVehicleEntry(
      Connection connection, long accountId, String servantId) throws SQLException {
    if (!tableExists(connection, "p14_permanent_vehicle")) {
      return false;
    }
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
        return rs.next();
      }
    }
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

  private static String expeditionExistsExpr(Connection connection) throws SQLException {
    if (hasColumn(connection, TABLE_EXPLORE_PET_BINDING, "owner")
        && hasColumn(connection, TABLE_EXPLORE_PET_BINDING, "pet_id")) {
      return "CASE WHEN EXISTS (SELECT 1 FROM p9_explore_pet_binding b "
          + "WHERE b.owner = p.character_id "
          + "AND (b.pet_id = p.pet_id OR (b.pet_serial > 0 AND b.pet_serial = p.pet_serial))) "
          + "THEN 1 ELSE 0 END ";
    }
    if (hasColumn(connection, TABLE_EXPLORE_PET_BINDING, "character_id")) {
      return "CASE WHEN EXISTS (SELECT 1 FROM p9_explore_pet_binding b "
          + "WHERE b.character_id = p.character_id "
          + "AND b.pet_serial > 0 AND b.pet_serial = p.pet_serial) "
          + "THEN 1 ELSE 0 END ";
    }
    return "CASE WHEN EXISTS (SELECT 1 FROM p9_explore_pet_binding b "
        + "WHERE b.pet_serial > 0 AND b.pet_serial = p.pet_serial) "
        + "THEN 1 ELSE 0 END ";
  }

  private static boolean isPetInExpedition(Connection connection, long petSerial)
      throws SQLException {
    if (petSerial <= 0L || !tableExists(connection, TABLE_EXPLORE_PET_BINDING)) {
      return false;
    }
    if (tableExists(connection, TABLE_PET_INSTANCE)) {
      String instanceSql =
          "SELECT character_id, pet_id FROM p19_pet_instance WHERE pet_serial = ? LIMIT 1";
      try (PreparedStatement ps = connection.prepareStatement(instanceSql)) {
        ps.setLong(1, petSerial);
        try (ResultSet rs = ps.executeQuery()) {
          if (rs.next()) {
            return isPetInExpedition(connection, rs.getLong(1), rs.getString(2), petSerial);
          }
        }
      }
    }
    String fallbackSql =
        "SELECT 1 FROM p9_explore_pet_binding WHERE pet_serial > 0 AND pet_serial = ? LIMIT 1";
    try (PreparedStatement ps = connection.prepareStatement(fallbackSql)) {
      ps.setLong(1, petSerial);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static boolean isPetInExpedition(
      Connection connection, long characterId, String petId, long petSerial) throws SQLException {
    if (!tableExists(connection, TABLE_EXPLORE_PET_BINDING)) {
      return false;
    }
    String activeClause =
        hasColumn(connection, TABLE_EXPLORE_PET_BINDING, "state")
            ? " AND UPPER(COALESCE(state, '')) = 'ACTIVE'"
            : "";
    boolean hasPetId =
        hasColumn(connection, TABLE_EXPLORE_PET_BINDING, "pet_id")
            && petId != null
            && !petId.isBlank();
    if (hasColumn(connection, TABLE_EXPLORE_PET_BINDING, "owner_character_id") && hasPetId) {
      return queryExpeditionMatch(
          connection,
          "SELECT 1 FROM p9_explore_pet_binding"
              + " WHERE ((pet_serial > 0 AND pet_serial = ?)"
              + " OR (pet_serial = 0 AND owner_character_id = ? AND pet_id = ?))"
              + activeClause
              + " LIMIT 1",
          petSerial,
          characterId,
          petId);
    }
    if (hasColumn(connection, TABLE_EXPLORE_PET_BINDING, "owner") && hasPetId) {
      return queryExpeditionMatch(
          connection,
          "SELECT 1 FROM p9_explore_pet_binding"
              + " WHERE ((pet_serial > 0 AND pet_serial = ?)"
              + " OR (owner = ? AND pet_id = ?))"
              + activeClause
              + " LIMIT 1",
          petSerial,
          characterId,
          petId);
    }
    if (hasColumn(connection, TABLE_EXPLORE_PET_BINDING, "character_id") && hasPetId) {
      return queryExpeditionMatch(
          connection,
          "SELECT 1 FROM p9_explore_pet_binding"
              + " WHERE ((pet_serial > 0 AND pet_serial = ?)"
              + " OR (pet_serial = 0 AND character_id = ? AND pet_id = ?))"
              + activeClause
              + " LIMIT 1",
          petSerial,
          characterId,
          petId);
    }
    if (hasColumn(connection, TABLE_EXPLORE_PET_BINDING, "character_id")) {
      String legacySql =
          "SELECT 1 FROM p9_explore_pet_binding"
              + " WHERE character_id = ? AND pet_serial > 0 AND pet_serial = ?"
              + activeClause
              + " LIMIT 1";
      try (PreparedStatement ps = connection.prepareStatement(legacySql)) {
        ps.setLong(1, characterId);
        ps.setLong(2, petSerial);
        try (ResultSet rs = ps.executeQuery()) {
          return rs.next();
        }
      }
    }
    String fallbackSql =
        "SELECT 1 FROM p9_explore_pet_binding WHERE pet_serial > 0 AND pet_serial = ?"
            + activeClause
            + " LIMIT 1";
    try (PreparedStatement ps = connection.prepareStatement(fallbackSql)) {
      ps.setLong(1, petSerial);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static boolean queryExpeditionMatch(
      Connection connection, String sql, long petSerial, long characterId, String petId)
      throws SQLException {
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setLong(1, petSerial);
      ps.setLong(2, characterId);
      ps.setString(3, petId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static boolean isPetRiding(
      Connection connection, long characterId, String petId, long petSerial) throws SQLException {
    if (!tableExists(connection, TABLE_SERVANT_RIDE_STATE)) {
      return false;
    }
    String sql =
        """
        SELECT 1
          FROM p19_servant_ride_state
         WHERE character_id = ? AND riding = 1
           AND (servant_id = ? OR (servant_serial > 0 AND servant_serial = ?))
         LIMIT 1
        """;
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      ps.setString(2, petId);
      ps.setLong(3, petSerial);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static boolean hasColumn(Connection connection, String tableName, String columnName)
      throws SQLException {
    String sql = "PRAGMA table_info(" + tableName + ")";
    try (Statement st = connection.createStatement();
        ResultSet rs = st.executeQuery(sql)) {
      while (rs.next()) {
        if (columnName.equalsIgnoreCase(rs.getString("name"))) {
          return true;
        }
      }
      return false;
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

  private static void deductOptionalGoldInTx(
      Connection connection, long characterId, long goldCost, Reason insufficientReason)
      throws SQLException {
    if (goldCost <= 0L) {
      return;
    }
    if (!tableExists(connection, "game_character")
        || !hasColumn(connection, "game_character", "gold")) {
      throw new LifecycleException(
          insufficientReason,
          "Cannot deduct gold (" + goldCost + "): game_character.gold is unavailable");
    }
    String sql =
        """
        UPDATE game_character
           SET gold = gold - ?
         WHERE id = ? AND delete_at IS NULL AND gold >= ?
        """;
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setLong(1, goldCost);
      ps.setLong(2, characterId);
      ps.setLong(3, goldCost);
      if (ps.executeUpdate() != 1) {
        throw new LifecycleException(
            insufficientReason,
            "Insufficient gold for character " + characterId + ": required=" + goldCost);
      }
    }
  }

  private static void deductOptionalMaterialInTx(
      Connection connection,
      long characterId,
      Optional<MaterialCost> cost,
      boolean zeroCostAllowed,
      String actionName)
      throws SQLException {
    if (cost.isPresent()) {
      MaterialCost material = cost.get();
      deductInventoryItemInTx(connection, characterId, material.itemId(), material.count());
      return;
    }
    if (!zeroCostAllowed) {
      throw new LifecycleException(
          Reason.TRANSFORM_REQUIREMENT_NOT_MET,
          "Transform cost not configured (fail-closed) for " + actionName);
    }
  }

  private static void upsertTransformStateInTx(
      Connection connection,
      long petSerial,
      String baseShapeId,
      String talentData,
      int statusPercentage,
      long now)
      throws SQLException {
    String sql =
        """
        INSERT INTO p19_pet_transform_state (
          pet_serial, base_shape_id, talent_data, status_percentage, updated_at
        ) VALUES (?, ?, ?, ?, ?)
        ON CONFLICT(pet_serial) DO UPDATE SET
          base_shape_id = excluded.base_shape_id,
          talent_data = excluded.talent_data,
          status_percentage = excluded.status_percentage,
          updated_at = excluded.updated_at
        """;
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setLong(1, petSerial);
      ps.setString(2, baseShapeId == null ? "" : baseShapeId);
      ps.setString(3, talentData == null ? "" : talentData);
      ps.setInt(4, statusPercentage);
      ps.setLong(5, now);
      if (ps.executeUpdate() != 1) {
        throw new LifecycleException(
            Reason.DATABASE_ERROR, "Failed to upsert transform state for pet: " + petSerial);
      }
    }
  }

  private static void updatePetShapeInTx(
      Connection connection, long characterId, long petSerial, String shapeId, long now)
      throws SQLException {
    String sql =
        """
        UPDATE p19_pet_instance
           SET shape_id = ?, updated_at = ?
         WHERE pet_serial = ? AND character_id = ?
        """;
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setString(1, shapeId);
      ps.setLong(2, now);
      ps.setLong(3, petSerial);
      ps.setLong(4, characterId);
      if (ps.executeUpdate() != 1) {
        throw new LifecycleException(
            Reason.DATABASE_ERROR, "Failed to update pet shape_id: " + petSerial);
      }
    }
  }

  private static void touchPetUpdatedAtInTx(
      Connection connection, long characterId, long petSerial, long now) throws SQLException {
    String sql =
        """
        UPDATE p19_pet_instance
           SET updated_at = ?
         WHERE pet_serial = ? AND character_id = ?
        """;
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setLong(1, now);
      ps.setLong(2, petSerial);
      ps.setLong(3, characterId);
      if (ps.executeUpdate() != 1) {
        throw new LifecycleException(
            Reason.DATABASE_ERROR, "Failed to touch pet updated_at: " + petSerial);
      }
    }
  }

  private static void requireNotInExpedition(Connection connection, long petSerial)
      throws SQLException {
    if (isPetInExpedition(connection, petSerial)) {
      throw new LifecycleException(
          Reason.PET_ON_EXPEDITION,
          "Pet is currently bound to an active expedition: " + petSerial);
    }
  }

  private static void requireNotInExpedition(
      Connection connection, long characterId, String petId, long petSerial) throws SQLException {
    if (isPetInExpedition(connection, characterId, petId, petSerial)) {
      throw new LifecycleException(
          Reason.PET_ON_EXPEDITION,
          "Pet is currently bound to an active expedition: " + petSerial);
    }
  }

  private PetInstance loadOwnedPetOrThrow(
      Connection connection, long characterId, long petSerial) throws SQLException {
    return loadOwnedPetOrThrow(
        connection, characterId, petSerial, rules.transformRules().defaultStatusPercentage());
  }

  private static PetInstance loadOwnedPetOrThrow(
      Connection connection, long characterId, long petSerial, int defaultStatusPct)
      throws SQLException {
    return findOwnedPet(connection, characterId, petSerial, defaultStatusPct)
        .orElseThrow(
            () ->
                new LifecycleException(
                    Reason.PET_NOT_FOUND,
                    "Pet not found for character " + characterId + ": " + petSerial));
  }

  private Optional<PetInstance> findOwnedPet(
      Connection connection, long characterId, long petSerial) throws SQLException {
    return findOwnedPet(
        connection, characterId, petSerial, rules.transformRules().defaultStatusPercentage());
  }

  private static Optional<PetInstance> findOwnedPet(
      Connection connection, long characterId, long petSerial, int defaultStatusPct)
      throws SQLException {
    boolean hasTransform = tableExists(connection, TABLE_PET_TRANSFORM_STATE);
    String sql =
        hasTransform
            ? """
              SELECT p.pet_serial, p.character_id, p.pet_id, p.level, p.exp, p.satiety,
                     p.max_satiety, p.evolve_stage, p.summoned, p.shape_id,
                     COALESCE(t.base_shape_id, p.shape_id),
                     COALESCE(t.talent_data, ''),
                     COALESCE(t.status_percentage, ?),
                     MAX(p.updated_at, COALESCE(t.updated_at, p.updated_at))
                FROM p19_pet_instance p
                LEFT JOIN p19_pet_transform_state t ON p.pet_serial = t.pet_serial
               WHERE p.pet_serial = ? AND p.character_id = ?
               LIMIT 1
              """
            : """
              SELECT pet_serial, character_id, pet_id, level, exp, satiety, max_satiety,
                     evolve_stage, summoned, shape_id, updated_at
                FROM p19_pet_instance
               WHERE pet_serial = ? AND character_id = ?
               LIMIT 1
              """;
    PetInstance found = null;
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      if (hasTransform) {
        ps.setInt(1, defaultStatusPct);
        ps.setLong(2, petSerial);
        ps.setLong(3, characterId);
      } else {
        ps.setLong(1, petSerial);
        ps.setLong(2, characterId);
      }
      try (ResultSet rs = ps.executeQuery()) {
        if (rs.next()) {
          found = readPetRow(rs, hasTransform, defaultStatusPct);
        }
      }
    }
    if (found == null || !isPetInventoryAliveInTx(connection, characterId, petSerial)) {
      return Optional.empty();
    }
    return Optional.of(found);
  }

  private static String inventoryExpireClause(Connection connection) throws SQLException {
    return TradeModels.columnExists(connection, "character_inventory", "expire_time")
        ? " AND (COALESCE(expire_time, '') = '' OR julianday(expire_time) > julianday('now'))"
        : "";
  }

  private static String buildPetSerialMatchClause(boolean hasSerial, boolean hasSerialHi) {
    if (!hasSerial) {
      return "id = ?";
    }
    if (hasSerialHi) {
      return "((COALESCE(item_serial_hi, 0) = 0 AND COALESCE(item_serial, 0) = 0 AND id = ?)"
          + " OR (COALESCE(item_serial_hi, 0) = 0 AND item_serial = ?)"
          + " OR ((COALESCE(item_serial_hi, 0) << 32) | (item_serial & 4294967295)) = ?)";
    }
    return "((COALESCE(item_serial, 0) = 0 AND id = ?) OR item_serial = ?)";
  }

  private static void bindPetSerialParams(
      PreparedStatement ps, int startIndex, long petSerial, boolean hasSerial, boolean hasSerialHi)
      throws SQLException {
    ps.setLong(startIndex, petSerial);
    if (hasSerial) {
      ps.setLong(startIndex + 1, petSerial);
      if (hasSerialHi) {
        ps.setLong(startIndex + 2, petSerial);
      }
    }
  }

  private static boolean hasPetInventoryLinkInTx(Connection connection, long petSerial)
      throws SQLException {
    if (!tableExists(connection, TABLE_PET_INVENTORY_LINK)) {
      return false;
    }
    String sql = "SELECT 1 FROM p19_pet_inventory_link WHERE pet_serial = ? LIMIT 1";
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setLong(1, petSerial);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static boolean hasAnyPetInventoryRowInTx(Connection connection, long petSerial)
      throws SQLException {
    boolean hasSerial = TradeModels.columnExists(connection, "character_inventory", "item_serial");
    boolean hasSerialHi =
        hasSerial && TradeModels.columnExists(connection, "character_inventory", "item_serial_hi");
    String sql =
        "SELECT 1 FROM character_inventory WHERE "
            + buildPetSerialMatchClause(hasSerial, hasSerialHi)
            + " LIMIT 1";
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      bindPetSerialParams(ps, 1, petSerial, hasSerial, hasSerialHi);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static boolean hasLivePetInventoryRowInTx(
      Connection connection, long characterId, long petSerial) throws SQLException {
    if (!tableExists(connection, "character_inventory")) {
      return false;
    }
    boolean hasSerial = TradeModels.columnExists(connection, "character_inventory", "item_serial");
    boolean hasSerialHi =
        hasSerial && TradeModels.columnExists(connection, "character_inventory", "item_serial_hi");
    String sql =
        "SELECT 1 FROM character_inventory WHERE character_id = ? AND "
            + buildPetSerialMatchClause(hasSerial, hasSerialHi)
            + " AND slot_index >= 0 AND stack_count > 0"
            + inventoryExpireClause(connection)
            + " LIMIT 1";
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      bindPetSerialParams(ps, 2, petSerial, hasSerial, hasSerialHi);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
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

  private PetInstance readPetRow(ResultSet rs, boolean hasTransform) throws SQLException {
    return readPetRow(rs, hasTransform, rules.transformRules().defaultStatusPercentage());
  }

  private static PetInstance readPetRow(
      ResultSet rs, boolean hasTransform, int defaultStatusPct) throws SQLException {
    if (hasTransform) {
      return readMergedPetRow(rs);
    }
    String shapeId = rs.getString(10);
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
        shapeId,
        shapeId,
        "",
        defaultStatusPct,
        rs.getLong(11));
  }

  private static PetInstance readMergedPetRow(ResultSet rs) throws SQLException {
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
