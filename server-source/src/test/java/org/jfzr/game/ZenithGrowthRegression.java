// 【模块职责】逐级验证五段白板曲线、十个端点和封顶行为，并导出可与 Lua 5.1 核对的整数表。
// 【上游入口与下游输出】显式 JDK 21 执行测试类；每级一行，等级、攻击和生命三列。
// 【线程模型与不变量】只读测试；不访问玩家库和商业文件，不从生产锚点反推独立的期望值。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改要求时核对原始规格，不能只更改测试来跳过失配。
package org.jfzr.game;

public final class ZenithGrowthRegression {
  private static final int[][] ANCHORS = {
    {1, 85, 1200}, {15, 310, 4500}, {16, 350, 5000}, {35, 1280, 16500},
    {36, 1400, 18000}, {55, 3950, 48000}, {56, 4200, 52000}, {65, 8200, 96000},
    {66, 8800, 105000}, {70, 14500, 168000}
  };

  private ZenithGrowthRegression() {}

  public static void main(String[] args) {
    verifyAnchors();
    verifyDegrees();
    verifyInvalid();
    for (int level = 1; level <= 150; level++) {
      ZenithGrowth.Baseline row = ZenithGrowth.at(level);
      System.out.printf("%d,%d,%d%n", level, row.attack(), row.hp());
    }
  }

  private static void verifyAnchors() {
    for (int[] input : ANCHORS) {
      ZenithGrowth.Baseline actual = ZenithGrowth.at(input[0]);
      require(actual.attack() == input[1] && actual.hp() == input[2], "anchor " + input[0]);
    }
  }

  private static void verifyDegrees() {
    ZenithGrowth.Baseline previous = ZenithGrowth.at(1);
    for (int level = 2; level <= 70; level++) {
      ZenithGrowth.Baseline current = ZenithGrowth.at(level);
      require(previous.attack() < current.attack() && previous.hp() < current.hp(), "growth " + level);
      previous = current;
    }
    for (int level = 71; level <= 150; level++) {
      require(previous.equals(ZenithGrowth.at(level)), "cap " + level);
    }
    require(previous.equals(ZenithGrowth.at(Integer.MAX_VALUE)), "integer upper bound");
  }

  private static void verifyInvalid() {
    for (int level : new int[] {0, -1, Integer.MIN_VALUE}) {
      try {
        ZenithGrowth.at(level);
        throw new AssertionError("Invalid level was accepted: " + level);
      } catch (IllegalArgumentException expected) {
        require(expected.getMessage().contains("positive"), "invalid-level reason");
      }
    }
  }

  private static void require(boolean normal, String detail) {
    if (!normal) {
      throw new AssertionError(detail);
    }
  }
}
