// 【模块职责】提供天气预览控制器的只读天象观测快照与 SHA-256 审计日志导出视图。
// 【上游入口与下游输出】供 AdminControlPlane / ConsoleData 只读查询；输出不可变状态 Map 与不可变审计列表。
// 【线程模型与不变量】无独立可变状态，所有读取委托至控制器原子快照并包装为不可变集合，绝不执行写操作。
// 【安全修改指南】禁止在只读视图中添加任何修改预览状态的方法；修改后需运行 L022GmPreviewRbacTest。
package org.jfzr.expansion.l022;

import java.time.Instant;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

public final class L022WeatherObservabilityView {
  private final L022GmWeatherPreviewController controller;

  public L022WeatherObservabilityView(L022GmWeatherPreviewController controller) {
    this.controller = Objects.requireNonNull(controller, "controller required");
  }

  public Map<String, Object> snapshotStatusNow() {
    return snapshotStatus(controller.nowEpochMs());
  }

  public Map<String, Object> snapshotStatus(long nowEpochMs) {
    L022GmWeatherPreviewController.ResolvedSkyState sky = controller.resolveSky(nowEpochMs);
    L022ClampedAtmosphere_PR1052 atmosphere = sky.atmosphere();
    Map<String, Object> snapshot = new LinkedHashMap<>();
    snapshot.put("authoritativeUtcEpochMs", sky.authoritativeUtcEpochMs());
    snapshot.put("authoritativeUtcIso", Instant.ofEpochMilli(sky.authoritativeUtcEpochMs()).toString());
    snapshot.put("dayPhase", sky.dayPhase().name());
    snapshot.put("solarElevationDeg", sky.solarElevationDeg());
    snapshot.put("baseWeather", sky.baseWeather().name());
    snapshot.put("effectiveWeather", sky.effectiveWeather().name());
    snapshot.put("activeCelestialEvent", sky.activeCelestialEvent().name());
    snapshot.put("canonicalCelestialEvent", sky.canonicalCelestialEvent().name());
    snapshot.put("wetness", atmosphere.wetness());
    snapshot.put("tintR", atmosphere.tintR());
    snapshot.put("tintG", atmosphere.tintG());
    snapshot.put("tintB", atmosphere.tintB());
    snapshot.put("gmPreviewActive", sky.gmPreviewActive());
    snapshot.put("remainingTtlSeconds", sky.remainingTtlSeconds());
    snapshot.put("stormInterceptCount", controller.stormInterceptCount());
    snapshot.put("unauthorizedAttemptCount", controller.unauthorizedAttemptCount());
    snapshot.put("auditEntryCount", controller.auditChain().size());
    snapshot.put("auditChainValid", controller.auditChain().verifyChain());
    return Collections.unmodifiableMap(snapshot);
  }

  public List<Map<String, Object>> exportAuditLog() {
    return controller.auditChain().exportReadOnlyMaps();
  }

  public boolean verifyAuditChain() {
    return controller.auditChain().verifyChain();
  }
}
