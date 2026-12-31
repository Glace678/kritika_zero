// 【模块职责】提供无副作用的运行时遥测只读快照，禁止 GET 请求启动 JFR 采样流。
// 【上游入口与下游输出】供 ConsoleData.view 的 telemetry 分支调用，返回只读指标 Map。
// 【线程模型与不变量】委托 RuntimeTelemetry.snapshot() 同步读取，绝不触发 startIfRequested() 或注册关闭钩子。
// 【修改后的验证入口】运行 org.jfzr.redteam.fuzz.AdminHttpControlFuzzTest 验证 GET 遥测无状态变更。
package org.jfzr.redteam.guards;

import java.util.Map;
import org.jfzr.runtime.p18.RuntimeTelemetry;

/**
 * Defense capsule for L075-F09 (state-mutating GET /api/view?view=telemetry triggering JFR
 * RecordingStream startup and shutdown hook registration).
 */
public final class L075_TelemetryReadOnlyGuard {
  private L075_TelemetryReadOnlyGuard() {}

  /** Returns the current JVM telemetry snapshot without starting background JFR recording. */
  public static Map<String, Object> readOnlySnapshot() {
    return RuntimeTelemetry.snapshot();
  }
}
