// 【模块职责】集中提供网络帧与度量诊断的启用状态。
// 【上游入口与下游输出】连接和度量路径查询显式设置决定是否记录统计。
// 【线程模型与不变量】读取开关不应改变分派顺序、消息字节或默认运行。
// 【安全修改指南（供人类与轻量 AI 阅读）】只在正常回环夹具核对开关前后业务一致性。
package org.jfzr.net;

/** Expensive per-frame logging is opt-in; lifecycle summaries and errors remain synchronous. */
public final class WireDiagnostics {
  private static final boolean FRAMES = Boolean.getBoolean("jfzr.diagnostics.frames");
  private static final boolean METRICS = Boolean.getBoolean("jfzr.phase4.metrics");

  private WireDiagnostics() {}

  public static boolean frames() {
    return FRAMES;
  }

  public static boolean metrics() {
    return METRICS;
  }
}
