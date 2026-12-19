// 【模块职责】用五段成长锚点计算单机白板角色的基础攻击和生命，不改角色存档。
// 【上游入口与下游输出】PlayerStatusCalculator 读取；实际装备、被动和单位转换依旧走原状态管道。
// 【线程模型与不变量】无状态纯函数；区段内严格递增；70 级以上基础值停在封顶锚点。
// 【安全修改指南（供人类与轻量 AI 阅读）】只改权威等级锚点；同步 Lua、测试地带边界和旧模式。
package org.jfzr.game;

import java.util.List;
import org.jfzr.balance.SingleplayerBalanceProfile;
import org.jfzr.balance.SoloBalance;

public final class ZenithGrowth {
  public static final String FLAG = "jfzr.p14.zenithGrowth";
  private static final int MAX_LEVEL = 70;
  private static final List<Band> BANDS =
      List.of(
          new Band(1, 15, 85, 310, 1200, 4500),
          new Band(16, 35, 350, 1280, 5000, 16500),
          new Band(36, 55, 1400, 3950, 18000, 48000),
          new Band(56, 65, 4200, 8200, 52000, 96000),
          new Band(66, 70, 8800, 14500, 105000, 168000));

  private ZenithGrowth() {}

  private record Band(int first, int last, long lowAttack, long highAttack, long lowHp, long highHp) {
    Baseline at(int level) {
      double progress = (double) (level - first) / (last - first);
      return new Baseline(
          interpolate(lowAttack, highAttack, progress, 1.68),
          interpolate(lowHp, highHp, progress, 1.75));
    }
  }

  public record Baseline(long attack, long hp) {}

  static boolean enabled(SoloBalance balance) {
    return Boolean.getBoolean(FLAG) && SingleplayerBalanceProfile.resolve(balance).active();
  }

  public static Baseline at(int level) {
    if (level < 1) {
      throw new IllegalArgumentException("Zenith growth requires a positive level");
    }
    int boundedLevel = Math.min(level, MAX_LEVEL);
    for (Band band : BANDS) {
      if (boundedLevel <= band.last()) {
        return band.at(boundedLevel);
      }
    }
    throw new IllegalStateException("Zenith growth is missing its last band");
  }

  private static long interpolate(long low, long high, double progress, double exponent) {
    double weight = (progress + StrictMath.pow(progress, exponent)) / 2;
    return Math.round(low + (high - low) * weight);
  }
}
