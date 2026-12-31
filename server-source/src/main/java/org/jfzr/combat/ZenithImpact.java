/* 【模块职责】单机玩家打怪的六乘区结算。怪物反击和旧房间仍由原版引擎计算。
 * 【上游入口与下游输出】DamageFormulaEngine.roll 输入服务端面板、已认领技能段与破韧窗，输出最终整数。
 * 【线程模型与不变量】无共享状态。使用一次暴击抽样，不读客户端伤害；附加元素按最优净值只算一次。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改动后跑 Java/Lua 对账、普通旅程和破韧回归，检查双重加成。
 */

package org.jfzr.combat;

import org.jfzr.game.PlayerStatusCalculator;

import java.util.HashMap;
import java.util.Map;
import org.jfzr.combat.DamageFormulaEngine.Actor;
import org.jfzr.combat.DamageFormulaEngine.Attack;

final class ZenithImpact {
  private static final double MIN_DAMAGE_PLUS_RATE = -0.99;
  record Result(
      double power,
      double skill,
      double defense,
      double criticalScale,
      double element,
      double tactical,
      double chance,
      double criticalLimit,
      boolean critical,
      long amount) {}

  private ZenithImpact() {}

  private static double finite(double value) {
    if (!Double.isFinite(value)) {
      throw new ArithmeticException("Non-finite Zenith strike");
    }
    return value;
  }

  private static double armorScale(FormulaTables tables, Actor source, Actor target) {
    double level = source.level();
    double half = 450 + 38 * level + 1.45 * level * level;
    // 总纲未给 K_pen 数表。以施招者当前等级原表 RequiredArmorList 为穿透半效点。
    double basis = finite(tables.armorBasis(source.level()));
    if (basis <= 0) {
      throw new IllegalArgumentException("RequiredArmorList");
    }
    double penetration = Math.max(0, source.get("PenetrationRating", 0));
    double armor = Math.max(0, target.get("Armor", 0));
    double reduced = armor * (basis / finite(basis + penetration));
    return half / finite(half + reduced);
  }

  private static double probability(FormulaTables tables, Actor source, Actor target) {
    double rating = tables.rating("CriticalRating", source.get("CriticalRating", 0), target.level());
    double evade = tables.rating("EvadeCriticalRating", target.get("EvadeCriticalRating", 0), source.level());
    return Math.max(0, finite(rating - evade + source.get("CriticalBonusRate", 0)));
  }

  private static double chance(double raw) {
    if (raw <= 0.65) {
      return raw;
    }
    double value = 0.65 + 0.25 * StrictMath.tanh((raw - 0.65) / 0.30);
    return Math.min(value, Math.nextDown(0.90));
  }

  private static double criticalScale(Actor source, double excess) {
    double bonus = source.get("CriticalDamageRate", 1.5) - 1.5;
    bonus += source.get("CriticalDamageRatePlusToMonster", 0);
    double total = Math.max(0, finite(bonus + 1.5 * excess));
    double value = 1.50 + 1.15 * (total / (total + 1.40));
    return Math.min(value, Math.nextDown(2.65));
  }

  private static double elementScale(Actor source, Actor target, String names) {
    if (names == null || names.isBlank()) {
      return 1;
    }
    double best = 0;
    boolean found = false;
    for (String key : names.trim().split("\\s+")) {
      if ("none".equalsIgnoreCase(key)) {
        continue;
      }
      double attack = source.get("ElementalEnchant" + key + "Level", 0);
      double delta = finite(attack - target.get("Resist_" + key, 0));
      if (!found || delta > best) {
        best = delta;
        found = true;
      }
    }
    if (best < 0) {
      return 240 / (240 - best);
    }
    return 1 + best / (240 + 0.45 * best);
  }

  private static double tactics(Actor target, Attack attack) {
    double multiplier = 1;
    if (attack.backAttack()) {
      multiplier += 0.14;
    }
    if (attack.counter()) {
      multiplier += 0.18;
    }
    if (target.get("Airborne", 0) > 0) {
      multiplier += 0.10;
    }
    if (attack.postureBroken()) {
      multiplier += 0.40;
    }
    return multiplier;
  }

  private static double safeZenithPower(Actor source) {
    Map<String, Double> stats = source.stats();
    double base = source.get("AttackPower", 0);
    double physical = source.get("PhysicalAttackPower", 0);
    double magical = source.get("MagicAttackPower", 0);
    if (physical > 0 && magical > 0) {
      base = Math.max(physical, magical) + 0.15 * Math.min(physical, magical);
    }
    if (!Double.isFinite(base) || base <= 0) {
      return PlayerStatusCalculator.zenithPower(stats);
    }
    double rate = source.get("DamagePlusRate", 0);
    double tier = source.get("TierAttackPower", 0) * source.get("TierAdjustmentRate", 1);
    double plus = source.get("DamagePlus", 0);
    double effective = base * (1 + rate) + tier + plus;
    if ((Double.isFinite(effective) && effective > 0)
        || effective == Double.POSITIVE_INFINITY
        || Double.isNaN(effective)) {
      return PlayerStatusCalculator.zenithPower(stats);
    }
    double clampedRate = Math.max(MIN_DAMAGE_PLUS_RATE, rate);
    double adjusted = base * (1 + clampedRate) + tier + plus;
    if (Double.isFinite(adjusted) && adjusted > 0) {
      Map<String, Double> safeStats = new HashMap<>(stats);
      safeStats.put("DamagePlusRate", clampedRate);
      return PlayerStatusCalculator.zenithPower(safeStats);
    }
    if (adjusted == Double.POSITIVE_INFINITY || Double.isNaN(adjusted)) {
      return PlayerStatusCalculator.zenithPower(stats);
    }
    return Math.max(Double.MIN_NORMAL, base * (1 + MIN_DAMAGE_PLUS_RATE));
  }

  static Result evaluate(FormulaTables tables, Actor source, Actor target, Attack attack, double draw) {
    if (!source.player() || target.player() || !Double.isFinite(draw) || draw < 0 || draw > 1) {
      throw new IllegalArgumentException("Zenith PvE strike");
    }
    double power = safeZenithPower(source);
    double skill = attack.powerRate();
    double defense = armorScale(tables, source, target);
    double raw = probability(tables, source, target);
    double chance = chance(raw);
    double criticalLimit = criticalScale(source, raw - chance);
    boolean critical = draw < chance;
    double criticalFactor = 1;
    if (critical) {
      criticalFactor = criticalLimit;
    }
    double element = elementScale(source, target, attack.elemental());
    double tactical = tactics(target, attack);
    double value = finite(power * skill * defense * criticalFactor * element * tactical);
    double minusRate = finite(target.get("DamageMinusRate", 0));
    if (minusRate > 1e-10) {
      value = finite(value * Math.max(0.0, 1.0 - minusRate));
    }
    if (attack.reduce()) {
      value *= 0.1;
    }
    if (attack.guard()) {
      value *= 0.01;
    }
    if (value < 0 || value >= 0x1p53) {
      throw new ArithmeticException("Zenith damage outside exact integer domain");
    }
    long amount = Math.max(1L, (long) Math.floor(value));
    return new Result(power, skill, defense, criticalFactor, element, tactical, chance, criticalLimit,
        critical, amount);
  }
}
