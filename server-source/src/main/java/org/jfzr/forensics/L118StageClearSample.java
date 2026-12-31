// 【模块职责】定义不可变 L118 副本通关只读取证样本契约，封装 10 项取证字段、不变量校验与完备度标记。
// 【上游入口与下游输出】由全量取证采集端或 L118ReadOnlySettlementAdapter 构造；供 L118DamageConservationChecker 与异常检测流水线只读消费。
// 【线程模型与不变量】全程不可变且线程安全；拒绝负值、非正耗时、单次命中超总伤害、分段耗时超总耗时及非有限参考上限。
// 【安全修改指南（供人类与轻量 AI 阅读）】严禁将奖励分伪 DPS 写入 totalDamage；改不变量后运行 L118StageClearOutlierDetectorTest 验证。

package org.jfzr.forensics;

import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.Set;

/**
 * 标准化只读副本通关取证样本。
 *
 * <p>10 项取证字段分为存量旧表可得的 4 项基础维度（账号/关卡/难度/职业+通关耗时）
 * 与存量旧表缺失的 6 项扩展遥测（combatPower、totalDamage、maxSingleHit、skillCastCount、
 * sectorTransitTimes、reviveCount）。缺失项以 Optional 显式表达，绝不以 0 或伪 DPS 填充。
 */
public record L118StageClearSample(
    long accountId,
    String stageId,
    String difficulty,
    int classType,
    OptionalLong combatPower,
    long clearTimeMs,
    OptionalLong totalDamage,
    OptionalLong maxSingleHit,
    OptionalInt skillCastCount,
    Optional<List<Long>> sectorTransitTimes,
    OptionalInt reviveCount,
    OptionalLong stageMonsterTotalHp,
    OptionalDouble theoreticalCritCeiling,
    String sourceTag) {

  public static final int TOTAL_CORE_FIELDS = 10;
  public static final int LEGACY_BASE_FIELDS = 4;

  public enum TelemetryCompleteness {
    FULL_TELEMETRY,
    PARTIAL_TELEMETRY
  }

  public L118StageClearSample {
    stageId = requireNonBlank(stageId, "stageId");
    difficulty = requireNonBlank(difficulty, "difficulty");
    sourceTag = requireNonBlank(sourceTag, "sourceTag");
    validateBaseNumbers(accountId, classType, clearTimeMs);
    combatPower = requireNonNegativeLong(combatPower, "combatPower");
    totalDamage = requireNonNegativeLong(totalDamage, "totalDamage");
    maxSingleHit = requireNonNegativeLong(maxSingleHit, "maxSingleHit");
    skillCastCount = requireNonNegativeInt(skillCastCount, "skillCastCount");
    reviveCount = requireNonNegativeInt(reviveCount, "reviveCount");
    sectorTransitTimes = validateSectorTransitTimes(sectorTransitTimes, clearTimeMs);
    stageMonsterTotalHp = requirePositiveLong(stageMonsterTotalHp, "stageMonsterTotalHp");
    theoreticalCritCeiling =
        requirePositiveFiniteDouble(theoreticalCritCeiling, "theoreticalCritCeiling");
    validateCrossFieldInvariants(totalDamage, maxSingleHit);
  }

  public static L118StageClearSample full(
      long accountId,
      String stageId,
      String difficulty,
      int classType,
      long combatPower,
      long clearTimeMs,
      long totalDamage,
      long maxSingleHit,
      int skillCastCount,
      List<Long> sectorTransitTimes,
      int reviveCount,
      Long stageMonsterTotalHp,
      Double theoreticalCritCeiling) {
    Objects.requireNonNull(sectorTransitTimes, "sectorTransitTimes");
    return new L118StageClearSample(
        accountId,
        stageId,
        difficulty,
        classType,
        OptionalLong.of(combatPower),
        clearTimeMs,
        OptionalLong.of(totalDamage),
        OptionalLong.of(maxSingleHit),
        OptionalInt.of(skillCastCount),
        Optional.of(sectorTransitTimes),
        OptionalInt.of(reviveCount),
        stageMonsterTotalHp == null ? OptionalLong.empty() : OptionalLong.of(stageMonsterTotalHp),
        theoreticalCritCeiling == null
            ? OptionalDouble.empty()
            : OptionalDouble.of(theoreticalCritCeiling),
        "FULL_INGEST");
  }

  public static L118StageClearSample partialLegacy(
      long accountId,
      String stageId,
      String difficulty,
      int classType,
      long clearTimeMs,
      String sourceTag) {
    return new L118StageClearSample(
        accountId,
        stageId,
        difficulty,
        classType,
        OptionalLong.empty(),
        clearTimeMs,
        OptionalLong.empty(),
        OptionalLong.empty(),
        OptionalInt.empty(),
        Optional.empty(),
        OptionalInt.empty(),
        OptionalLong.empty(),
        OptionalDouble.empty(),
        sourceTag);
  }

  public L118StageClearSample withReferenceBounds(
      Long monsterTotalHp, Double critCeiling) {
    OptionalLong nextMonsterHp =
        monsterTotalHp == null ? OptionalLong.empty() : OptionalLong.of(monsterTotalHp);
    OptionalDouble nextCritCeiling =
        critCeiling == null ? OptionalDouble.empty() : OptionalDouble.of(critCeiling);
    return new L118StageClearSample(
        accountId,
        stageId,
        difficulty,
        classType,
        combatPower,
        clearTimeMs,
        totalDamage,
        maxSingleHit,
        skillCastCount,
        sectorTransitTimes,
        reviveCount,
        nextMonsterHp,
        nextCritCeiling,
        sourceTag);
  }

  public TelemetryCompleteness completeness() {
    boolean allPresent =
        combatPower.isPresent()
            && totalDamage.isPresent()
            && maxSingleHit.isPresent()
            && skillCastCount.isPresent()
            && sectorTransitTimes.isPresent()
            && reviveCount.isPresent();
    return allPresent
        ? TelemetryCompleteness.FULL_TELEMETRY
        : TelemetryCompleteness.PARTIAL_TELEMETRY;
  }

  public boolean isFullTelemetry() {
    return completeness() == TelemetryCompleteness.FULL_TELEMETRY;
  }

  public boolean isPartialTelemetry() {
    return completeness() == TelemetryCompleteness.PARTIAL_TELEMETRY;
  }

  public boolean hasDamageTelemetry() {
    return totalDamage.isPresent() || maxSingleHit.isPresent();
  }

  public boolean hasSectorTransitTimes() {
    return sectorTransitTimes.isPresent() && !sectorTransitTimes.get().isEmpty();
  }

  /** 按真实总伤害与通关秒数计算有效 DPS；缺失 totalDamage 时返回空，绝不回退至伪 DPS。 */
  public OptionalDouble effectiveDps() {
    if (totalDamage.isEmpty()) {
      return OptionalDouble.empty();
    }
    double clearSeconds = clearTimeMs / 1000.0;
    return OptionalDouble.of(totalDamage.getAsLong() / clearSeconds);
  }

  public Set<String> missingFields() {
    Set<String> missing = new LinkedHashSet<>();
    if (combatPower.isEmpty()) {
      missing.add("combatPower");
    }
    if (totalDamage.isEmpty()) {
      missing.add("totalDamage");
    }
    if (maxSingleHit.isEmpty()) {
      missing.add("maxSingleHit");
    }
    if (skillCastCount.isEmpty()) {
      missing.add("skillCastCount");
    }
    if (sectorTransitTimes.isEmpty()) {
      missing.add("sectorTransitTimes");
    }
    if (reviveCount.isEmpty()) {
      missing.add("reviveCount");
    }
    return Collections.unmodifiableSet(missing);
  }

  public int availableFieldCount() {
    return TOTAL_CORE_FIELDS - missingFields().size();
  }

  public double fieldCoverageRatio() {
    return availableFieldCount() / (double) TOTAL_CORE_FIELDS;
  }

  private static String requireNonBlank(String value, String name) {
    if (value == null || value.isBlank()) {
      throw new IllegalArgumentException(name + " must be non-blank");
    }
    return value.trim();
  }

  private static void validateBaseNumbers(long accountId, int classType, long clearTimeMs) {
    if (accountId < 0L) {
      throw new IllegalArgumentException("accountId must be non-negative");
    }
    if (classType < 0) {
      throw new IllegalArgumentException("classType must be non-negative");
    }
    if (clearTimeMs <= 0L) {
      throw new IllegalArgumentException("clearTimeMs must be positive");
    }
  }

  private static OptionalLong requireNonNegativeLong(OptionalLong value, String name) {
    Objects.requireNonNull(value, name);
    if (value.isPresent() && value.getAsLong() < 0L) {
      throw new IllegalArgumentException(name + " must be non-negative");
    }
    return value;
  }

  private static OptionalLong requirePositiveLong(OptionalLong value, String name) {
    Objects.requireNonNull(value, name);
    if (value.isPresent() && value.getAsLong() <= 0L) {
      throw new IllegalArgumentException(name + " must be positive");
    }
    return value;
  }

  private static OptionalInt requireNonNegativeInt(OptionalInt value, String name) {
    Objects.requireNonNull(value, name);
    if (value.isPresent() && value.getAsInt() < 0) {
      throw new IllegalArgumentException(name + " must be non-negative");
    }
    return value;
  }

  private static OptionalDouble requirePositiveFiniteDouble(OptionalDouble value, String name) {
    Objects.requireNonNull(value, name);
    if (value.isPresent()) {
      double numeric = value.getAsDouble();
      if (!Double.isFinite(numeric) || numeric <= 0.0) {
        throw new IllegalArgumentException(name + " must be finite and positive");
      }
    }
    return value;
  }

  private static Optional<List<Long>> validateSectorTransitTimes(
      Optional<List<Long>> raw, long clearTimeMs) {
    Objects.requireNonNull(raw, "sectorTransitTimes");
    if (raw.isEmpty()) {
      return Optional.empty();
    }
    List<Long> copy = List.copyOf(raw.get());
    long sum = 0L;
    for (Long transit : copy) {
      if (transit == null || transit < 0L) {
        throw new IllegalArgumentException("sectorTransitTimes elements must be non-negative");
      }
      if (transit > clearTimeMs - sum) {
        throw new IllegalArgumentException("sectorTransitTimes sum exceeds clearTimeMs");
      }
      sum += transit;
    }
    return Optional.of(copy);
  }

  private static void validateCrossFieldInvariants(
      OptionalLong totalDamage, OptionalLong maxSingleHit) {
    if (totalDamage.isPresent() && maxSingleHit.isPresent()) {
      if (maxSingleHit.getAsLong() > totalDamage.getAsLong()) {
        throw new IllegalArgumentException("maxSingleHit cannot exceed totalDamage");
      }
    }
  }
}
