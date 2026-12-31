// 【模块职责】基于总伤害守恒区间与理论暴击上限执行只读伤害取证核验，并在降级样本上零误报跳过。
// 【上游入口与下游输出】接收 L118StageClearSample 与可选 DamageFormulaEngine 上限参数；输出不可变 CheckResult 证据。
// 【线程模型与不变量】无状态线程安全；只读调用 DamageFormulaEngine/CombatConsistencyValidator，绝不修改战斗或数据库状态。
// 【安全修改指南（供人类与轻量 AI 阅读）】暴击上限阈值须严于 CombatConsistencyValidator 1.15x/10x；改动后跑 L118StageClearOutlierDetectorTest。

package org.jfzr.forensics;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.OptionalDouble;
import org.jfzr.combat.DamageFormulaEngine;
import org.jfzr.fairplay.CombatConsistencyValidator;
import org.jfzr.fairplay.Signal;

/**
 * 副本通关伤害守恒与单次暴击上限核验器。
 *
 * <p>对齐并严于 {@link CombatConsistencyValidator#damage(double, double)} 的单帧 1.15x/10x 逻辑：
 * 默认以 1.05x 作为单次命中软告警阈值、2.00x 作为硬违规阈值；同时核验总伤害与关卡怪物总 HP
 * 的守恒区间，识别低伤害却通关的秒杀/跳血外挂与异常高溢出伤害。
 */
public final class L118DamageConservationChecker {
  public static final double DEFAULT_MIN_CONSERVATION_RATIO = 0.90;
  public static final double DEFAULT_HARD_MIN_CONSERVATION_RATIO = 0.50;
  public static final double DEFAULT_MAX_CONSERVATION_RATIO = 3.00;
  public static final double DEFAULT_SOFT_CRIT_CEILING_RATIO = 1.05;
  public static final double DEFAULT_HARD_CRIT_CEILING_RATIO = 2.00;

  public enum Status {
    PASS,
    SUSPECT,
    HARD_VIOLATION,
    SKIPPED_PARTIAL_TELEMETRY,
    SKIPPED_MISSING_REFERENCE
  }

  public enum ViolationKind {
    UNDER_DAMAGE_CONSERVATION,
    OVER_DAMAGE_CONSERVATION,
    SINGLE_HIT_EXCEEDS_CRIT_CEILING
  }

  public record Thresholds(
      double minConservationRatio,
      double hardMinConservationRatio,
      double maxConservationRatio,
      double softCritCeilingRatio,
      double hardCritCeilingRatio) {

    public static final Thresholds STRICT_DEFAULT =
        new Thresholds(
            DEFAULT_MIN_CONSERVATION_RATIO,
            DEFAULT_HARD_MIN_CONSERVATION_RATIO,
            DEFAULT_MAX_CONSERVATION_RATIO,
            DEFAULT_SOFT_CRIT_CEILING_RATIO,
            DEFAULT_HARD_CRIT_CEILING_RATIO);

    public Thresholds {
      validateRatio(hardMinConservationRatio, "hardMinConservationRatio");
      validateRatio(minConservationRatio, "minConservationRatio");
      validateRatio(maxConservationRatio, "maxConservationRatio");
      validateRatio(softCritCeilingRatio, "softCritCeilingRatio");
      validateRatio(hardCritCeilingRatio, "hardCritCeilingRatio");
      if (hardMinConservationRatio > minConservationRatio
          || minConservationRatio > maxConservationRatio) {
        throw new IllegalArgumentException("Invalid conservation ratio ordering");
      }
      if (softCritCeilingRatio > 1.15 || hardCritCeilingRatio > 10.0) {
        throw new IllegalArgumentException(
            "Crit ceiling thresholds must be at least as strict as CombatConsistencyValidator");
      }
      if (softCritCeilingRatio > hardCritCeilingRatio) {
        throw new IllegalArgumentException("softCritCeilingRatio exceeds hardCritCeilingRatio");
      }
    }

    private static void validateRatio(double value, String name) {
      if (!Double.isFinite(value) || value <= 0.0) {
        throw new IllegalArgumentException(name + " must be finite and positive");
      }
    }
  }

  public record Violation(
      ViolationKind kind, boolean hard, double observed, double threshold, String detail) {
    public Violation {
      Objects.requireNonNull(kind, "kind");
      Objects.requireNonNull(detail, "detail");
      if (!Double.isFinite(observed) || !Double.isFinite(threshold)) {
        throw new IllegalArgumentException("Violation metrics must be finite");
      }
    }
  }

  public record CheckResult(
      Status status,
      boolean flagged,
      boolean hardViolation,
      List<Violation> violations,
      OptionalDouble effectiveDps,
      OptionalDouble conservationRatio,
      OptionalDouble critCeilingRatio,
      Signal baselineDamageSignal,
      String summary) {

    public CheckResult {
      Objects.requireNonNull(status, "status");
      violations = List.copyOf(Objects.requireNonNull(violations, "violations"));
      Objects.requireNonNull(effectiveDps, "effectiveDps");
      Objects.requireNonNull(conservationRatio, "conservationRatio");
      Objects.requireNonNull(critCeilingRatio, "critCeilingRatio");
      Objects.requireNonNull(baselineDamageSignal, "baselineDamageSignal");
      Objects.requireNonNull(summary, "summary");
    }
  }

  private final Thresholds thresholds;

  public L118DamageConservationChecker() {
    this(Thresholds.STRICT_DEFAULT);
  }

  public L118DamageConservationChecker(Thresholds thresholds) {
    this.thresholds = Objects.requireNonNull(thresholds, "thresholds");
  }

  public Thresholds thresholds() {
    return thresholds;
  }

  /** 只读对接 DamageFormulaEngine 与 CombatConsistencyValidator.ceiling 计算理论单次暴击上限。 */
  public static double computeTheoreticalCritCeiling(
      DamageFormulaEngine engine,
      DamageFormulaEngine.Actor attacker,
      DamageFormulaEngine.Actor target,
      DamageFormulaEngine.Attack maxSkillAttack,
      double externalMultiplier) {
    Objects.requireNonNull(engine, "engine");
    Objects.requireNonNull(attacker, "attacker");
    Objects.requireNonNull(target, "target");
    Objects.requireNonNull(maxSkillAttack, "maxSkillAttack");
    return CombatConsistencyValidator.ceiling(
        engine, attacker, target, maxSkillAttack, externalMultiplier);
  }

  public CheckResult evaluate(L118StageClearSample sample) {
    return evaluate(sample, null, null);
  }

  public CheckResult evaluate(
      L118StageClearSample sample, Long monsterTotalHpOverride, Double critCeilingOverride) {
    Objects.requireNonNull(sample, "sample");
    if (!sample.hasDamageTelemetry()) {
      return skippedResult(
          Status.SKIPPED_PARTIAL_TELEMETRY,
          sample.effectiveDps(),
          "跳过伤害与暴击校验：存量样本处于 PARTIAL_TELEMETRY 且缺失伤害遥测");
    }

    Long monsterHp = resolveMonsterHp(sample, monsterTotalHpOverride);
    Double critCeiling = resolveCritCeiling(sample, critCeilingOverride);
    List<Violation> violations = new ArrayList<>();
    OptionalDouble conservationRatio = evaluateConservation(sample, monsterHp, violations);
    CritEvaluation critEval = evaluateCritCeiling(sample, critCeiling, violations);

    if (conservationRatio.isEmpty() && critEval.ratio().isEmpty()) {
      return skippedResult(
          Status.SKIPPED_MISSING_REFERENCE,
          sample.effectiveDps(),
          "跳过伤害与暴击校验：缺少怪物总 HP 与理论暴击上限参考值");
    }
    return buildResult(sample.effectiveDps(), conservationRatio, critEval, violations);
  }

  private OptionalDouble evaluateConservation(
      L118StageClearSample sample, Long monsterHp, List<Violation> violations) {
    if (sample.totalDamage().isEmpty() || monsterHp == null) {
      return OptionalDouble.empty();
    }
    long totalDamage = sample.totalDamage().getAsLong();
    double ratio = totalDamage / (double) monsterHp;
    if (ratio < thresholds.minConservationRatio()) {
      boolean hard = totalDamage == 0L || ratio < thresholds.hardMinConservationRatio();
      violations.add(
          new Violation(
              ViolationKind.UNDER_DAMAGE_CONSERVATION,
              hard,
              totalDamage,
              monsterHp * thresholds.minConservationRatio(),
              "通关总伤害显著低于关卡怪物总 HP，疑似秒杀/跳血异常"));
    } else if (ratio > thresholds.maxConservationRatio()) {
      violations.add(
          new Violation(
              ViolationKind.OVER_DAMAGE_CONSERVATION,
              false,
              totalDamage,
              monsterHp * thresholds.maxConservationRatio(),
              "通关总伤害异常高于怪物总 HP 守恒上界"));
    }
    return OptionalDouble.of(ratio);
  }

  private record CritEvaluation(OptionalDouble ratio, Signal baselineSignal) {}

  private CritEvaluation evaluateCritCeiling(
      L118StageClearSample sample, Double critCeiling, List<Violation> violations) {
    if (sample.maxSingleHit().isEmpty() || critCeiling == null) {
      return new CritEvaluation(OptionalDouble.empty(), Signal.OK);
    }
    long maxHit = sample.maxSingleHit().getAsLong();
    double ratio = maxHit / critCeiling;
    Signal baseline = CombatConsistencyValidator.damage(maxHit, critCeiling);
    if (ratio > thresholds.softCritCeilingRatio()) {
      boolean hard = ratio >= thresholds.hardCritCeilingRatio() || baseline.hard();
      violations.add(
          new Violation(
              ViolationKind.SINGLE_HIT_EXCEEDS_CRIT_CEILING,
              hard,
              maxHit,
              critCeiling * thresholds.softCritCeilingRatio(),
              "单次最大命中超过理论暴击上限"));
    }
    return new CritEvaluation(OptionalDouble.of(ratio), baseline);
  }

  private static CheckResult buildResult(
      OptionalDouble effectiveDps,
      OptionalDouble conservationRatio,
      CritEvaluation critEval,
      List<Violation> violations) {
    boolean hasHard = violations.stream().anyMatch(Violation::hard);
    if (hasHard) {
      return new CheckResult(
          Status.HARD_VIOLATION,
          true,
          true,
          violations,
          effectiveDps,
          conservationRatio,
          critEval.ratio(),
          critEval.baselineSignal(),
          "检测到强违规伤害或暴击异常");
    }
    if (!violations.isEmpty()) {
      return new CheckResult(
          Status.SUSPECT,
          true,
          false,
          violations,
          effectiveDps,
          conservationRatio,
          critEval.ratio(),
          critEval.baselineSignal(),
          "检测到可疑伤害守恒或暴击上限偏离");
    }
    return new CheckResult(
        Status.PASS,
        false,
        false,
        violations,
        effectiveDps,
        conservationRatio,
        critEval.ratio(),
        critEval.baselineSignal(),
        "伤害守恒与单次暴击上限核验通过");
  }

  private static CheckResult skippedResult(
      Status status, OptionalDouble effectiveDps, String summary) {
    return new CheckResult(
        status,
        false,
        false,
        List.of(),
        effectiveDps,
        OptionalDouble.empty(),
        OptionalDouble.empty(),
        Signal.OK,
        summary);
  }

  private static Long resolveMonsterHp(L118StageClearSample sample, Long override) {
    if (override != null) {
      if (override <= 0L) {
        throw new IllegalArgumentException("monsterTotalHpOverride must be positive");
      }
      return override;
    }
    return sample.stageMonsterTotalHp().isPresent()
        ? sample.stageMonsterTotalHp().getAsLong()
        : null;
  }

  private static Double resolveCritCeiling(L118StageClearSample sample, Double override) {
    if (override != null) {
      if (!Double.isFinite(override) || override <= 0.0) {
        throw new IllegalArgumentException("critCeilingOverride must be finite and positive");
      }
      return override;
    }
    return sample.theoreticalCritCeiling().isPresent()
        ? sample.theoreticalCritCeiling().getAsDouble()
        : null;
  }
}
