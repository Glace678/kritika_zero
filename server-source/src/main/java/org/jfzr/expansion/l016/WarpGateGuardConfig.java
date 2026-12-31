// 【模块职责】集中读取并校验 L016 传送门距离拦截器与踏门缓存的只读系统属性配置。
// 【上游入口与下游输出】供 WarpGateGeometryChecker、WarpPresenceMemoryCache 与 WarpGateGuardInterceptor 读取。
// 【线程模型与不变量】配置快照不可变；非法或负数值回退至安全默认值并记录日志。
// 【安全修改指南】变更默认值或开关名后运行 L016WarpGateGuardTest 验证边界行为。
package org.jfzr.expansion.l016;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public record WarpGateGuardConfig(
    double planarTolerance,
    double verticalTolerance,
    double defaultGateRadius,
    boolean rejectMissingRadius,
    boolean rejectUnavailableGeometry,
    long stepInThrottleMs,
    boolean requireStepIn,
    long stepInTtlMs) {

  private static final Logger log = LoggerFactory.getLogger(WarpGateGuardConfig.class);

  public static final String PROP_PLANAR_TOLERANCE = "jfzr.l016.planarTolerance";
  public static final String PROP_VERTICAL_TOLERANCE = "jfzr.l016.verticalTolerance";
  public static final String PROP_DEFAULT_GATE_RADIUS = "jfzr.l016.defaultGateRadius";
  public static final String PROP_REJECT_MISSING_RADIUS = "jfzr.l016.rejectMissingRadius";
  public static final String PROP_REJECT_UNAVAILABLE_GEOMETRY =
      "jfzr.l016.rejectUnavailableGeometry";
  public static final String PROP_STEP_IN_THROTTLE_MS = "jfzr.l016.stepInThrottleMs";
  public static final String PROP_REQUIRE_STEP_IN = "jfzr.l016.requireStepIn";
  public static final String PROP_STEP_IN_TTL_MS = "jfzr.l016.stepInTtlMs";

  public static final double DEFAULT_PLANAR_TOLERANCE = 4.5;
  public static final double DEFAULT_VERTICAL_TOLERANCE = 6.0;
  public static final double DEFAULT_GATE_RADIUS = 3.0;
  public static final boolean DEFAULT_REJECT_MISSING_RADIUS = false;
  public static final boolean DEFAULT_REJECT_UNAVAILABLE_GEOMETRY = false;
  public static final long DEFAULT_STEP_IN_THROTTLE_MS = 500L;
  public static final boolean DEFAULT_REQUIRE_STEP_IN = false;
  public static final long DEFAULT_STEP_IN_TTL_MS = 15_000L;

  public WarpGateGuardConfig {
    planarTolerance = sanitizeNonNegativeDouble(planarTolerance, DEFAULT_PLANAR_TOLERANCE);
    verticalTolerance = sanitizeNonNegativeDouble(verticalTolerance, DEFAULT_VERTICAL_TOLERANCE);
    defaultGateRadius = sanitizeNonNegativeDouble(defaultGateRadius, DEFAULT_GATE_RADIUS);
    stepInThrottleMs = Math.max(0L, stepInThrottleMs);
    stepInTtlMs = Math.max(0L, stepInTtlMs);
  }

  public static WarpGateGuardConfig defaults() {
    return new WarpGateGuardConfig(
        DEFAULT_PLANAR_TOLERANCE,
        DEFAULT_VERTICAL_TOLERANCE,
        DEFAULT_GATE_RADIUS,
        DEFAULT_REJECT_MISSING_RADIUS,
        DEFAULT_REJECT_UNAVAILABLE_GEOMETRY,
        DEFAULT_STEP_IN_THROTTLE_MS,
        DEFAULT_REQUIRE_STEP_IN,
        DEFAULT_STEP_IN_TTL_MS);
  }

  public static WarpGateGuardConfig fromSystemProperties() {
    return new WarpGateGuardConfig(
        readNonNegativeDouble(PROP_PLANAR_TOLERANCE, DEFAULT_PLANAR_TOLERANCE),
        readNonNegativeDouble(PROP_VERTICAL_TOLERANCE, DEFAULT_VERTICAL_TOLERANCE),
        readNonNegativeDouble(PROP_DEFAULT_GATE_RADIUS, DEFAULT_GATE_RADIUS),
        readBoolean(PROP_REJECT_MISSING_RADIUS, DEFAULT_REJECT_MISSING_RADIUS),
        readBoolean(PROP_REJECT_UNAVAILABLE_GEOMETRY, DEFAULT_REJECT_UNAVAILABLE_GEOMETRY),
        readNonNegativeLong(PROP_STEP_IN_THROTTLE_MS, DEFAULT_STEP_IN_THROTTLE_MS),
        readBoolean(PROP_REQUIRE_STEP_IN, DEFAULT_REQUIRE_STEP_IN),
        readNonNegativeLong(PROP_STEP_IN_TTL_MS, DEFAULT_STEP_IN_TTL_MS));
  }

  private static double sanitizeNonNegativeDouble(double value, double fallback) {
    if (!Double.isFinite(value) || value < 0.0) {
      return fallback;
    }
    return value;
  }

  private static double readNonNegativeDouble(String key, double fallback) {
    String raw = System.getProperty(key);
    if (raw == null || raw.isBlank()) {
      return fallback;
    }
    try {
      double parsed = Double.parseDouble(raw.trim());
      if (Double.isFinite(parsed) && parsed >= 0.0) {
        return parsed;
      }
      log.warn("[l016] Ignoring negative or non-finite {}='{}', using {}", key, raw, fallback);
    } catch (NumberFormatException ex) {
      log.warn("[l016] Ignoring invalid {}='{}': {}", key, raw, ex.getMessage());
    }
    return fallback;
  }

  private static long readNonNegativeLong(String key, long fallback) {
    String raw = System.getProperty(key);
    if (raw == null || raw.isBlank()) {
      return fallback;
    }
    try {
      long parsed = Long.parseLong(raw.trim());
      if (parsed >= 0L) {
        return parsed;
      }
      log.warn("[l016] Ignoring negative {}='{}', using {}", key, raw, fallback);
    } catch (NumberFormatException ex) {
      log.warn("[l016] Ignoring invalid {}='{}': {}", key, raw, ex.getMessage());
    }
    return fallback;
  }

  private static boolean readBoolean(String key, boolean fallback) {
    String raw = System.getProperty(key);
    if (raw == null || raw.isBlank()) {
      return fallback;
    }
    return Boolean.parseBoolean(raw.trim());
  }
}
