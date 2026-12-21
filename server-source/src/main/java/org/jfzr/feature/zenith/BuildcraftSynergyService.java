/*
 * 【模块职责】12 维 Buildcraft 配装属性汇总引擎，严格保证幻化外观与 Oklab 染色和战斗数值彻底解耦。
 * 【上游入口与下游输出】接收角色 12 维配装槽与外观染色通道，输出纯战斗数值快照与外观通道校验结果。
 * 【线程模型与不变量】无状态纯函数；修改 transmogId 或 Oklab (L,a,b) 绝不可改变任何战斗面板值。
 * 【安全修改指南（供人类与轻量 AI 阅读）】新增养成维度时只放进前 11 战斗维，严禁将第 12 外观维并入数值。
 */
package org.jfzr.feature.zenith;

import java.util.EnumMap;
import java.util.Map;

public final class BuildcraftSynergyService {
  public enum Dimension {
    EQUIPMENT(true),
    ENHANCE(true),
    IMPRINT(true),
    GEM(true),
    CREST(true),
    TALISMAN(true),
    ARTIFACT(true),
    EMBLEM(true),
    CARD(true),
    TITLE(true),
    PET(true),
    TRANSMOG_OKLAB_DYE(false);

    public final boolean affectsCombatStats;

    Dimension(boolean affectsCombatStats) {
      this.affectsCombatStats = affectsCombatStats;
    }
  }

  public record StatDelta(double attackPower, double critRate, double critDamage, double hp) {
    public static final StatDelta ZERO = new StatDelta(0.0, 0.0, 0.0, 0.0);
  }

  public record OklabDye(double l, double a, double b) {
    public boolean inSafeGamut() {
      return Double.isFinite(l) && Double.isFinite(a) && Double.isFinite(b)
          && l >= 0.0 && l <= 1.0 && Math.abs(a) <= 0.4 && Math.abs(b) <= 0.4;
    }
  }

  public record AppearanceSpec(String transmogItemId, OklabDye primaryDye, OklabDye accentDye) {}

  public record BuildSnapshot(
      double totalAttackPower,
      double totalCritRate,
      double totalCritDamage,
      double totalHp,
      int activeCombatDimensions,
      boolean appearanceDecoupled,
      boolean dyeGamutValid) {}

  public BuildSnapshot evaluate(Map<Dimension, StatDelta> inputs, AppearanceSpec appearance) {
    double atk = 0.0;
    double crit = 0.0;
    double critDmg = 1.5;
    double hp = 0.0;
    int activeDims = 0;
    EnumMap<Dimension, StatDelta> map = new EnumMap<>(Dimension.class);
    map.putAll(inputs);
    for (Map.Entry<Dimension, StatDelta> e : map.entrySet()) {
      // Strictly ignore TRANSMOG_OKLAB_DYE even if caller mistakenly supplies non-zero StatDelta.
      if (!e.getKey().affectsCombatStats || e.getValue() == null) {
        continue;
      }
      StatDelta d = e.getValue();
      atk += Math.max(0.0, d.attackPower());
      crit += Math.max(0.0, d.critRate());
      critDmg += Math.max(0.0, d.critDamage());
      hp += Math.max(0.0, d.hp());
      activeDims++;
    }
    double cappedCrit = Math.min(1.0, crit);
    boolean dyeValid = appearance == null
        || (appearance.primaryDye() != null && appearance.primaryDye().inSafeGamut()
            && appearance.accentDye() != null && appearance.accentDye().inSafeGamut());
    return new BuildSnapshot(atk, cappedCrit, critDmg, hp, activeDims, true, dyeValid);
  }
}
