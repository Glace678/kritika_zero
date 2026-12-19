/*
 * 【模块职责】验证生产波次权重保真与失效拒绝。
 * 【上游入口与下游输出】执行无需资产的小测试，输出接受和拒绝计数。
 * 【线程模型与不变量】不写数据库、不创建玩家、不运行波次分发网络。
 * 【安全修改指南（供人类与轻量 AI 阅读）】不要使用玩家数据库或把注册表对账当作实机过图。
 */
package org.jfzr.protocol;


public final class WaveRateRegression {
  private WaveRateRegression() {}

  public static void main(String[] args) throws Exception {
    if (args.length == 0) {
      controls();
      return;
    }
    throw new IllegalArgumentException("This regression has no database argument");
  }

  private static void controls() {
    if (SdbSectorReader.waveRate("0.076923077") != 0.076923077
        || SdbSectorReader.waveRate("3") != 3 || SdbSectorReader.waveRate("0") != 0) {
      throw new AssertionError("Authored rate changed");
    }
    reject(null);
    reject("");
    reject("NaN");
    reject("Infinity");
    reject("-0.1");
    reject("unknown");
    System.out.println("wave_rate_policy: 3 exact accepted, 6 rejected");
  }

  private static void reject(String raw) {
    try {
      SdbSectorReader.waveRate(raw);
    } catch (IllegalArgumentException expected) {
      return;
    }
    throw new AssertionError("An unmeasured rate was silently accepted");
  }
}
