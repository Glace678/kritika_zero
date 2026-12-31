/* 【模块职责】提供 L022 统一主城天象门面，一站式装配天象历、平滑插值、GM 预览、v2 快照缓存、同步中心与权威网关。
 * 【上游入口与下游输出】供 ZenithPillarHub/控制面/路由单点持有；对外暴露统一快照、解析、广播与安全网关入口。
 * 【线程模型与不变量】内部组件均为不可变或无锁/并发安全实现；同源共享时钟与天象历引擎，保证全服三方 100% 确定性一致。
 * 【安全修改指南（供人类与轻量 AI 阅读）】禁止绕过 almanacEngine 或 atmosphereBlender 直采原始时钟；改后运行全部 L022*Test。
 */

package org.jfzr.expansion.l022;

import java.time.Clock;
import java.time.ZoneOffset;
import java.util.Objects;
import java.util.function.Consumer;
import org.jfzr.feature.zenith.TownWeatherClockService;

public final class L022TownWeatherCoordinator {
  private final Clock clock;
  private final TownWeatherClockService clockService;
  private final L022CelestialAlmanacEngine almanacEngine;
  private final L022SmoothAtmosphereBlender atmosphereBlender;
  private final L022GmWeatherPreviewController gmPreviewController;
  private final L022WeatherSnapshotCache snapshotCache;
  private final L022StormGuard stormGuard;
  private final L022TownWeatherSyncHub syncHub;
  private final L022AuthoritativeWeatherGateway authoritativeGateway;

  public L022TownWeatherCoordinator() {
    this(Clock.systemUTC(), new TownWeatherClockService(Clock.systemUTC()));
  }

  public L022TownWeatherCoordinator(TownWeatherClockService clockService) {
    this(Clock.systemUTC(), clockService);
  }

  public L022TownWeatherCoordinator(Clock clock, TownWeatherClockService clockService) {
    this(
        clock,
        clockService,
        L022WeatherSnapshotCache.DEFAULT_TRANSITION_DURATION_MS,
        null);
  }

  public L022TownWeatherCoordinator(
      Clock clock,
      TownWeatherClockService clockService,
      long transitionDurationMs,
      Consumer<byte[]> defaultSender) {
    this.clock = Objects.requireNonNull(clock, "clock required").withZone(ZoneOffset.UTC);
    this.clockService = Objects.requireNonNull(clockService, "clockService required");
    this.almanacEngine = new L022CelestialAlmanacEngine(this.clockService);
    long blendMs =
        transitionDurationMs > 0L
            ? transitionDurationMs
            : L022WeatherSnapshotCache.DEFAULT_TRANSITION_DURATION_MS;
    this.atmosphereBlender = new L022SmoothAtmosphereBlender(this.almanacEngine, blendMs);
    this.gmPreviewController =
        new L022GmWeatherPreviewController(
            this.clock,
            L022GmWeatherPreviewController.DEFAULT_STORM_BURST_LIMIT,
            this.clockService,
            this.almanacEngine);
    this.snapshotCache =
        new L022WeatherSnapshotCache(
            this.clockService,
            this.almanacEngine,
            transitionDurationMs > 0L ? this.atmosphereBlender : null,
            transitionDurationMs,
            this.gmPreviewController::activeOverrideAt);
    this.stormGuard = new L022StormGuard();
    this.syncHub =
        new L022TownWeatherSyncHub(
            this.clock,
            this.snapshotCache,
            this.stormGuard,
            defaultSender,
            L022TownWeatherSyncHub.DEFAULT_MAX_RECIPIENTS_PER_TICK,
            L022TownWeatherSyncHub.DEFAULT_EVICT_INTERVAL_MS);
    this.authoritativeGateway = new L022AuthoritativeWeatherGateway(this.clock);
  }

  public Clock clock() {
    return clock;
  }

  public TownWeatherClockService clockService() {
    return clockService;
  }

  public L022CelestialAlmanacEngine almanacEngine() {
    return almanacEngine;
  }

  public L022SmoothAtmosphereBlender atmosphereBlender() {
    return atmosphereBlender;
  }

  public L022GmWeatherPreviewController gmPreviewController() {
    return gmPreviewController;
  }

  public L022WeatherObservabilityView observabilityView() {
    return gmPreviewController.observabilityView();
  }

  public L022WeatherSnapshotCache snapshotCache() {
    return snapshotCache;
  }

  public L022StormGuard stormGuard() {
    return stormGuard;
  }

  public L022TownWeatherSyncHub syncHub() {
    return syncHub;
  }

  public L022AuthoritativeWeatherGateway authoritativeGateway() {
    return authoritativeGateway;
  }

  public L022WeatherSnapshotCache.CachedWindowSnapshot snapshotAt(long epochMillis) {
    return snapshotCache.getOrRefresh(epochMillis);
  }

  public L022GmWeatherPreviewController.ResolvedSkyState resolveSky(long epochMillis) {
    return gmPreviewController.resolveSky(epochMillis);
  }

  public L022ClampedAtmosphere sampleAlmanac(long epochMillis) {
    return almanacEngine.sampleAt(epochMillis);
  }

  public L022ClampedAtmosphere sampleBlended(long epochMillis) {
    return atmosphereBlender.sampleAt(epochMillis);
  }
}
