// 【模块职责】计算一次已确认命中的原生韧性消耗或反馈倍率。
// 【上游入口与下游输出】ToughnessEngine 提供只读目标属性与命中，返回数值。
// 【线程模型与不变量】纯函数不取得房间锁，也不修改受击、免疫或计时器状态。
// 【安全修改指南（供人类与轻量 AI 阅读）】保留乘法、护甲、阈值与上限的运算顺序；回归比较逐击快照。

package org.jfzr.combat;

import java.util.Locale;
import java.util.Map;
import org.jfzr.balance.SingleplayerBalanceProfile.FeedbackTuning;
import org.jfzr.combat.ToughnessEngine.Hit;
import org.jfzr.combat.ToughnessEngine.HitType;

final class ToughnessDamageFormula {
  private ToughnessDamageFormula() {}

  static double typeFactor(FeedbackTuning feedbackTuning, HitType type) {
    return switch (type) {
      case CRASH -> feedbackTuning.crash();
      case GRAB -> feedbackTuning.grab();
      case EX -> feedbackTuning.ex();
      default -> 1;
    };
  }

  private static double attributeRate(Map<String, String> values, String prefix, String names) {
    if (names == null || names.isBlank()) {
      return 1;
    }
    double rate = 1;
    for (String token : names.trim().split("\\s+")) {
      if (token.isEmpty() || token.equalsIgnoreCase("NONE")) {
        continue;
      }
      rate *= ToughnessCatalog.number(values, prefix + token.toUpperCase(Locale.ROOT), 1);
    }
    return rate;
  }

  static double nativeLoss(Map<String, String> values, Hit hit) {
    double amount = hit.skillRate() * 100;
    amount *= attributeRate(values, "TG_ElementalDmgRate_", hit.element());
    amount *= attributeRate(values, "TG_PhysicalDmgRate_", hit.physical());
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
