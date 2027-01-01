// 【模块职责】计算一次已确认命中的原生韧性消耗或反馈倍率。
// 【上游入口与下游输出】ToughnessEngine 提供只读目标属性与命中，返回数值。
// 【线程模型与不变量】纯函数不取得房间锁，也不修改受击、免疫或计时器状态。
// 【安全修改指南（供人类与轻量 AI 阅读）】保留乘法、护甲、阈值与上限的运算顺序；回归比较逐击快照。

package org.jfzr.combat;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.jfzr.balance.SingleplayerBalanceProfile.FeedbackTuning;
import org.jfzr.combat.ToughnessEngine.Hit;
import org.jfzr.combat.ToughnessEngine.HitType;

final class ToughnessDamageFormula {
  private static final String ELEMENTAL_PREFIX = "TG_ElementalDmgRate_";
  private static final String PHYSICAL_PREFIX = "TG_PhysicalDmgRate_";
  private static final List<String> ELEMENTAL_KEYS =
      List.of(
          "TG_ElementalDmgRate_DARK",
          "TG_ElementalDmgRate_ICE",
          "TG_ElementalDmgRate_FIRE",
          "TG_ElementalDmgRate_POISON",
          "TG_ElementalDmgRate_ELEC");
  private static final List<String> PHYSICAL_KEYS =
      List.of(
          "TG_PhysicalDmgRate_SLASH",
          "TG_PhysicalDmgRate_SMASH",
          "TG_PhysicalDmgRate_PIERCE");

  private ToughnessDamageFormula() {}

  static double typeFactor(FeedbackTuning feedbackTuning, HitType type) {
    return switch (type) {
      case CRASH -> feedbackTuning.crash();
      case GRAB -> feedbackTuning.grab();
      case EX -> feedbackTuning.ex();
      default -> 1;
    };
  }

  private static double emptyAttributeRate(Map<String, String> values, String prefix) {
    if (values == null || values.isEmpty()) {
      return 1.0;
    }
    List<String> requiredKeys;
    if (ELEMENTAL_PREFIX.equals(prefix)) {
      requiredKeys = ELEMENTAL_KEYS;
    } else if (PHYSICAL_PREFIX.equals(prefix)) {
      requiredKeys = PHYSICAL_KEYS;
    } else {
      return 1.0;
    }
    for (String key : requiredKeys) {
      String raw = values.get(key);
      if (raw == null || raw.isBlank()) {
        return 1.0;
      }
      if (ToughnessCatalog.number(values, key, 1.0) > 0.0) {
        return 1.0;
      }
    }
    for (Map.Entry<String, String> entry : values.entrySet()) {
      if (!entry.getKey().startsWith(prefix)) {
        continue;
      }
      String raw = entry.getValue();
      if (raw == null || raw.isBlank()) {
        continue;
      }
      if (ToughnessCatalog.number(values, entry.getKey(), 1.0) > 0.0) {
        return 1.0;
      }
    }
    return 0.0;
  }

  private static double attributeRate(Map<String, String> values, String prefix, String names) {
    if (names == null || names.isBlank()) {
      return emptyAttributeRate(values, prefix);
    }
    double rate = 1.0;
    boolean hasAttribute = false;
    for (String token : names.trim().split("\\s+")) {
      if (token.isEmpty() || token.equalsIgnoreCase("NONE")) {
        continue;
      }
      hasAttribute = true;
      double factor = ToughnessCatalog.number(values, prefix + token.toUpperCase(Locale.ROOT), 1.0);
      if (!Double.isFinite(factor) || factor <= 0.0) {
        return 0.0;
      }
      rate *= factor;
    }
    if (!hasAttribute) {
      return emptyAttributeRate(values, prefix);
    }
    return rate;
  }

  static double nativeLoss(Map<String, String> values, Hit hit) {
    double amount = hit.skillRate() * 100;
    amount *= attributeRate(values, ELEMENTAL_PREFIX, hit.element());
    amount *= attributeRate(values, PHYSICAL_PREFIX, hit.physical());
    if (!Double.isFinite(amount) || amount <= 0) {
      return 0;
    }

    double armor = ToughnessCatalog.number(values, "TG_SetArmor", 0);
    if (armor > 0) {
      amount = Math.max(.1, amount - armor);
    }

    double ignored = ToughnessCatalog.number(values, "TG_SetIgnoreLessDmg", 0);
    if (ignored > 0 && amount <= ignored) {
      amount = 0;
    }

    double max = ToughnessCatalog.number(values, "TG_SetMaxDmg", 0);
    if (max > 0) {
      amount = Math.min(amount, max);
    }

    if (hit.type() == HitType.CRASH) {
      amount *= ToughnessCatalog.number(values, "TG_SuperArmorCrashRate", 1);
    }

    return amount;
  }
}
