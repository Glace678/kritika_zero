// 【模块职责】从攻击段与双方属性计算命中概率、伤害、暴击及背击结果。
// 【上游入口与下游输出】StageCombatState 传入 Actor、Attack 和随机值；读取 FormulaTables 与单机档位，不修改 HP。
// 【线程模型与不变量】不持有房间战斗状态；几何与动作实例的证据由调用者提供。
// 【安全修改指南（供人类与轻量 AI 阅读）】HandShot 等段倍率只是上游技能候选，不证明原生发射或碰撞；改公式跑 Phase4BalanceAndFeatureChecks。

package org.jfzr.combat;

import java.util.Map;
import java.util.Objects;

/**
 * Server-owned ordinary PvE strike. Does not accept a client damage amount, critical bit or combo
 * count.
 */
public final class DamageFormulaEngine {
  public record Actor(int level, boolean player, String rank, Map<String, Double> stats) {
    public Actor {
      if (level < 1) {
        throw new IllegalArgumentException("level");
      }
      rank = Objects.requireNonNull(rank);
      stats = Map.copyOf(stats);
    }

    double get(String key, double missing) {
      double v = stats.getOrDefault(key, missing);
      if (!Double.isFinite(v)) {
        throw new IllegalArgumentException("Nonfinite " + key);
      }

      return v;
    }
  }

  public record Attack(double powerRate, boolean backAttack, boolean guard, String elemental,
      String physical, boolean superArmor, boolean counter, boolean reduce, boolean postureBroken) {
    public Attack(double powerRate, boolean backAttack, boolean guard, String elemental,
        String physical, boolean superArmor, boolean counter, boolean reduce) {
      this(powerRate, backAttack, guard, elemental, physical, superArmor, counter, reduce, false);
    }

    public Attack(double power, boolean back, boolean guard) {
      this(power, back, guard, "", "", false, false, false);
    }

    public static final Attack ORDINARY = new Attack(1, false, false);

    public Attack {
      if (!Double.isFinite(powerRate) || powerRate <= 0) {
        throw new IllegalArgumentException("powerRate");
      }
    }
  }

  public record Damage(long amount, boolean critical, boolean backAttack) {}

  private static boolean superior(String inputKey) {
    return inputKey.equals("ELITE") || inputKey.equals("NAMED") || inputKey.equals("CHAMPION");
  }

  private static String monsterRankSuffix(String rank) {
    if (superior(rank)) {
      return "SuperiorMonster";
    }
    return "BOSS".equals(rank) ? "BossMonster" : "";
  }

  private static double draw(double u) {
    if (!Double.isFinite(u) || u < 0 || u > 1) {
      throw new IllegalArgumentException("RNG draw");
    }
    return u;
  }

  private final boolean zenith;
  private final FormulaTables tables;
  private final org.jfzr.balance.SingleplayerBalanceProfile profile;

  public DamageFormulaEngine(FormulaTables formulaTables) {
    this(formulaTables, org.jfzr.balance.SingleplayerBalanceProfile.VANILLA);
  }

  public DamageFormulaEngine(FormulaTables formulaTables,
      org.jfzr.balance.SingleplayerBalanceProfile singleplayerBalanceProfile) {
    this(formulaTables, singleplayerBalanceProfile, false);
  }

  /** 新结算按房间绑定，旧构造与关闭单机重平衡的角色不改变既有公式。 */
  public DamageFormulaEngine(FormulaTables formulaTables,
      org.jfzr.balance.SingleplayerBalanceProfile balance, boolean useZenith) {
    tables = Objects.requireNonNull(formulaTables);
    profile = Objects.requireNonNull(balance);
    zenith = useZenith && profile.active();
  }

  public boolean usesZenith() {
    return zenith;
  }

  /**
   * The CN VerifyHitRating script calculates this curve, but its random graze/rejection branch is
   * commented out. Preserve the native always-contact policy rather than injecting extra misses.
   */
  public double hitChance(Actor actor, Actor inputActor) {
    double chance = tables.rating("HitRating", (long) actor.get("HitRating", 0), inputActor.level)
        - (tables.rating("EvadeRating", (long) inputActor.get("EvadeRating", 0), actor.level)
            + inputActor.get("EvadeRatingProbabilityBonus", 0)
            - actor.get("ReduceDefenderEvadeRatingProbability", 0))
        + actor.get("MinusGrazeRate", 0);
    if (!Double.isFinite(chance)) {
      throw new ArithmeticException("Hit chance out of range");
    }
    return chance;
  }

  /** VerifyHitType stance and server-owned protection checks, independent of the graze curve. */
  public boolean canContact(
      String shield, String stance, String defence, String height, String effect) {
    if ("UNHITABLE".equals(shield) || ("CATCHED".equals(defence) && "CATCH".equals(effect))) {
      return false;
    }

    return switch (height) {
      case "HIGH" -> !"DOWN".equals(stance);
      case "MIDDLE" -> !"AIR".equals(stance);
      case "MIDDLEONLY" -> !"AIR".equals(stance) && !"DOWN".equals(stance);
      case "HIGHONLY" -> !"STAND".equals(stance) && !"DOWN".equals(stance);
      case "LOWONLY" -> !"STAND".equals(stance) && !"AIR".equals(stance);
      case "CATCHONLY" -> "CATCHED".equals(defence);
      case "NONE" -> false;
      default -> true;
    };
  }

  private static final double MAX_ATTRIBUTE_DELTA = 1_000_000.0;
  private static final double MAX_ATTRIBUTE_BONUS_MULTIPLIER = 100.0;

  private static double attributes(
      double damage, Actor actor, Actor inputActor, String names, boolean elemental) {
    if (names == null || names.isBlank()) {
      return damage;
    }

    for (String attr : names.trim().split("\\s+")) {
      if (attr.isEmpty() || attr.equalsIgnoreCase("none")) {
        continue;
      }

      String key;
      if (elemental) {
        if (actor.player) {
          key = "ElementalEnchant" + attr + "Level";
        } else {
          key = "ElementalEnchantLevel";
        }
      } else {
        key = "PhysicalEnchant" + attr + "Level";
      }

      double enchantLevel = !elemental && inputActor.player ? 0.0 : actor.get(key, 0);
      double resist = inputActor.get("Resist_" + attr, 0);
      double delta = enchantLevel - resist;
      if (delta <= 0.0) {
        continue;
      }
      if (!Double.isFinite(delta) || delta > MAX_ATTRIBUTE_DELTA) {
        delta = MAX_ATTRIBUTE_DELTA;
      }

      double rate =
          elemental ? Math.clamp(actor.get("ElementalEnchantDamageBonus", .003), 0.0, .1) : .003;
      double bonusMultiplier = Math.clamp(delta * rate, 0.0, MAX_ATTRIBUTE_BONUS_MULTIPLIER);
      damage += Math.max(0.0, damage * bonusMultiplier);
      if (!Double.isFinite(damage)) {
        throw new ArithmeticException("Damage out of range");
      }
    }
    return damage;
  }

  private record AdjustedDamage(double amount, double criticalRate) {}

  private static AdjustedDamage adjustPlayerDamage(
      Actor actor, Actor inputActor, Attack attack, double amount) {
    amount *= Math.max(0.0, 1.0 + actor.get("DamagePlusRate", 0));
    double minusRate = inputActor.get("DamageMinusRate", 0);
    if (minusRate > 1e-10) {
      amount *= Math.max(0.0, 1.0 - minusRate);
    }

    String target = monsterRankSuffix(inputActor.rank);

    if (!target.isEmpty()) {
      amount = amount * Math.max(0.0, 1.0 + actor.get("DamagePlusRateTo" + target, 0))
          + actor.get("DamagePlusTo" + target, 0);
    }

    amount = Math.max(0.0, amount + (long) actor.get("DamagePlus", 0));
    if (attack.superArmor) {
      amount *= Math.max(0.0, 1.0 + actor.get("DamagePlusRateToSuperArmor", 0));
    }

    if (attack.counter) {
      amount *= Math.max(0.0, 1.0 + actor.get("DamagePlusRateForCounter", 0));
    }

    double criticalRate = actor.get("CriticalDamageRate", 1.5)
        + actor.get("CriticalDamageRatePlusToMonster", 0)
        + (target.isEmpty() ? 0 : actor.get("CriticalDamageRatePlusTo" + target, 0));
    return new AdjustedDamage(amount, criticalRate);
  }

  private static AdjustedDamage adjustNpcDamage(
      Actor actor, Actor inputActor, double armor, boolean doom, double amount) {
    double penalty = actor.rank.equals("NORMAL") ? inputActor.get("OverPowerPenaltyRate", 0) : 0;
    amount *= Math.max(0.0, 1.0 - inputActor.get("DamageMinusRate", 0) - penalty);
    String src = monsterRankSuffix(actor.rank);

    if (!src.isEmpty()) {
      amount = amount * Math.max(0.0, 1.0 - inputActor.get("DamageMinusRateFrom" + src, 0))
          - inputActor.get("DamageMinusFrom" + src, 0);
    }

    amount -= (long) inputActor.get("DamageMinus", 0) + (doom ? armor * .01 : 0);
    double criticalRate = actor.get("CriticalDamageRate", 1.5)
        - inputActor.get("CriticalDamageRateMinusFromMonster", 0);
    return new AdjustedDamage(amount, criticalRate);
  }

  private static double applyIceShield(Actor inputActor, double amount) {
    double floored = Math.floor(amount);
    if (floored < 1) {
      return 1;
    }
    long remain = (long) inputActor.get("IceShield_RemainArmor", 0);
    if (remain <= 0L) {
      return amount;
    }
    if (remain >= floored - 1) {
      return 1;
    }
    return amount - remain;
  }

  private static double baseDamage(
      Actor actor, Attack attack, double power, double reduction, double spreadDraw) {
    double minimumDamageFactor = Math.clamp(
        .7 + .0002 * actor.get("HitRating", 0) - actor.get("DamageFloatingRange", 0), .1, .95);
    double tierPower = actor.get("TierAttackPower", 0) * actor.get("TierAdjustmentRate", 1);
    double totalPower = power + tierPower;
    if (!Double.isFinite(tierPower) || !Double.isFinite(totalPower)) {
      throw new ArithmeticException("Damage out of range");
    }
    double effectivePower = Math.max(0.0, totalPower);
    double base = Math.max(0.0, 1.0 - reduction) * attack.powerRate * effectivePower;
    if (!Double.isFinite(base)) {
      throw new ArithmeticException("Damage out of range");
    }
    double min = base * minimumDamageFactor;
    double amount = Math.max(0.0, min + (base - min) * draw(spreadDraw));
    if (!Double.isFinite(amount)) {
      throw new ArithmeticException("Damage out of range");
    }
    return amount;
  }

  public Damage roll(
      Actor actor, Actor inputActor, Attack attack, double spreadDraw, double criticalDraw) {
    if (actor.player == inputActor.player) {
      throw new IllegalArgumentException("PvE actors required");
    }

    double power = actor.get("AttackPower", 0);
    if (power <= 0) {
      throw new IllegalArgumentException("Missing authoritative attack power");
    }

    if (zenith && actor.player) {
      draw(spreadDraw);
      var result = ZenithImpact.evaluate(tables, actor, inputActor, attack, draw(criticalDraw));
      return new Damage(result.amount(), result.critical(), attack.backAttack());
    }

    double armor = Math.max(0, inputActor.get("Armor", 0)),
           reduction = tables.rating("Armor", armor, actor.level);
    boolean doom = actor.get("IsDoomDesert", 0) != 0 || inputActor.get("IsDoomDesert", 0) != 0;
    if (doom) {
      reduction = 1 - tables.armorBasis(actor.level) / (armor + tables.armorBasis(actor.level));
    } else {
      reduction =
          profile.armorReduction(actor.level, armor, tables.armorBasis(actor.level), reduction);
    }

    double amount = baseDamage(actor, attack, power, reduction, spreadDraw);
    amount = attributes(attributes(amount, actor, inputActor, attack.elemental, true), actor,
        inputActor, attack.physical, false);
    AdjustedDamage adjusted = actor.player ? adjustPlayerDamage(actor, inputActor, attack, amount)
                                           : adjustNpcDamage(actor, inputActor, armor, doom, amount);
    amount = adjusted.amount();
    double criticalRate = adjusted.criticalRate();
    if (inputActor.get("PlayerRageModeValue", 0) > 0) {
      amount *= inputActor.get("PlayerRageModeValue", 0);
    }

    if (inputActor.player) {
      amount = applyIceShield(inputActor, amount);
    }

    return finishDamage(actor, inputActor, attack, amount, criticalRate, criticalDraw);
  }

  /** 与玩家命中结算共享同一阈值与 0..1 夹限；仅用于只读诊断。 */
  public double ordinaryCriticalChance(Actor actor, Actor inputActor) {
    return Math.clamp(ordinaryUncappedCriticalChance(actor, inputActor), 0d, 1d);
  }

  public double ordinaryUncappedCriticalChance(Actor actor, Actor inputActor) {
    return tables.rating("CriticalRating", (long) actor.get("CriticalRating", 0), inputActor.level)
        - tables.rating(
            "EvadeCriticalRating", (long) inputActor.get("EvadeCriticalRating", 0), actor.level)
        + actor.get("CriticalBonusRate", 0);
  }

  private Damage finishDamage(Actor actor, Actor inputActor, Attack attack, double amount,
      double criticalRate, double criticalDraw) {
    double chance = ordinaryCriticalChance(actor, inputActor);
    boolean critical = draw(criticalDraw) < chance;
    // Native GetDamage adds the extra portions, not the product of the full bonuses.
    double effCrit = profile.effectiveCriticalRate(criticalRate);
    double effBack = profile.effectiveBackAttackRate(actor.get("BackAtkDmgRate", 1.5));
    if (!Double.isFinite(effBack)) {
      throw new ArithmeticException("Back attack rate out of range");
    }
    effBack = Math.clamp(effBack, 1.0, 25.0);
    double criticalExtra = critical ? effCrit - 1 : 0;
    double backExtra = attack.backAttack ? effBack - 1 : 0;
    double multiplier = 1 + criticalExtra + backExtra;
    double reductionFactor = attack.reduce ? .1 : 1;
    double raw = amount * multiplier * reductionFactor;
    if (!Double.isFinite(raw)) {
      throw new ArithmeticException("Damage out of range");
    }
    double preGuard = Math.max(1.0, raw);
    double guardFactor = attack.guard ? .01 : 1;
    double result = preGuard * guardFactor;
    if (!Double.isFinite(result) || result >= 0x1p63) {
      throw new ArithmeticException("Damage out of range");
    }

    return new Damage(Math.max(1L, (long) Math.floor(result)), critical, attack.backAttack);
  }
}
