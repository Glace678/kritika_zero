/* 【模块职责】将主武器 +13、+14、+15 的攻击增量从单件线性倍率改为一次完整面板的荣誉增量。
 * 【上游入口与下游输出】PlayerStatusCalculator 在原生 AttackPower 整数转换后计算；城镇和战斗读取同一张表。
 * 【线程模型与不变量】纯计算；步数进入属性缓存键。非主武器、没有攻击贡献、关闭单机或旧公式时不调幅。
 * 【安全修改指南（供人类与轻量 AI 阅读）】不要再次乘 DamagePlus 等固定词条，也不要将道具倍率和整表倍率重复叠加。
 */

package org.jfzr.game;

import org.jfzr.balance.SingleplayerBalanceProfile;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.dao.EquipmentSnapshot;

final class ZenithWeaponCurve {
  private static final int FIRST_HONOR = 13;
  private static final int LAST_HONOR = 15;
  private static final int LEGACY_CAP = 20;
  private static final int STEP_DIVISOR = 40;

  private ZenithWeaponCurve() {}

  static int steps(SoloBalance balance, EquipmentSnapshot equipment) {
    if (!balance.enabled() || balance.enhanceBasisPoints() == 0 || !Boolean.getBoolean("jfzr.p14.zenithDamage")) {
      return 0;
    }
    var weapon = equipment.mainWeapon();
    if (weapon == null || weapon.enhanceLevel() < FIRST_HONOR || !contributes(weapon)) {
      return 0;
    }
    if (!SingleplayerBalanceProfile.resolve(balance).active()) {
      return 0;
    }
    long weapons = equipment.items().stream().filter(item -> "MAIN_WEAPON".equals(item.slot())).count();
    if (weapons != 1) {
      throw new IllegalArgumentException("Duplicate main weapons in equipment snapshot");
    }
    return Math.min(LAST_HONOR, weapon.enhanceLevel()) - FIRST_HONOR + 1;
  }

  private static boolean contributes(EquipmentSnapshot.Item weapon) {
    if (weapon.maxDurability() > 0.0F && weapon.durability() <= 0.0F) {
      return false;
    }
    if (weapon.baseStatus().getOrDefault("AttackPower", 0f) > 0) {
      return true;
    }
    if (weapon.panelAttackPower() != null) {
      return weapon.panelAttackPower() > 0;
    }
    return weapon.status().getOrDefault("AttackPower", 0f) > 0;
  }

  static int primaryRank(EquipmentSnapshot.Item item, int steps) {
    if (steps == 0 || !"MAIN_WEAPON".equals(item.slot())) {
      return item.enhanceLevel();
    }
    // A legacy +16 keeps one ordinary increment above +12, then the three honor steps.
    return Math.min(item.enhanceLevel(), LEGACY_CAP) - steps;
  }

  static int statRank(EquipmentSnapshot.Item item, Object key, int primaryRank) {
    if ("AttackPower".equals(key)) {
      return primaryRank;
    }
    return item.enhanceLevel();
  }

  /** Native AttackPower is integral. Carry only an unrepresentable remainder on the percentage channel. */
  record Projection(long attack, double exact) {
    double correctedRate(double rate) {
      if (!Double.isFinite(rate) || rate < -1) {
        throw new IllegalArgumentException("Invalid base damage rate");
      }
      if (attack == 0 || exact == attack) {
        return rate;
      }
      return rate + (1 + rate) * ((exact - attack) / attack);
    }
  }

  static Projection promote(double wirePower, int steps) {
    if (!Double.isFinite(wirePower) || wirePower != Math.rint(wirePower)
        || wirePower < 0 || wirePower > Integer.MAX_VALUE || steps < 0 || steps > LAST_HONOR - FIRST_HONOR + 1) {
      throw new IllegalArgumentException("Invalid integral attack or honor step count");
    }
    double value = wirePower;
    for (int step = 0; step < steps; step++) {
      double target = value + value / STEP_DIVISOR;
      long nearest = Math.round(target);
      double delta = (nearest - value) * 1000;
      if (delta >= 22 * value && delta <= 28 * value) {
        value = nearest;
      } else {
        // No integer is inside the permitted band; 139 -> 142.475 is one real starter-weapon case.
        value = target;
      }
    }
    return new Projection((long) value, value);
  }
}
