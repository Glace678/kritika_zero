/* 【模块职责】提供主城天气不可变窗口快照与预编码只读帧的单槽原子缓存，消除高并发重复采样与序列化。
 * 【上游入口与下游输出】由 L022TownWeatherSyncHub 调用；只读委托 TownWeatherClockService 并输出预编码字节帧。
 * 【线程模型与不变量】单槽 AtomicReference 无锁快路径，同窗口/同过渡秒桶引用复用；不回退已前进的热槽。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更帧编码字段须保持大端/小端确定性，改后运行 L022TownWeatherSyncTest。
 */

package org.jfzr.expansion.l022;

import java.nio.ByteBuffer;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongFunction;
import org.jfzr.feature.zenith.TownWeatherClockService;
import org.jfzr.feature.zenith.TownWeatherClockService.DayPhase;
import org.jfzr.feature.zenith.TownWeatherClockService.TownAtmosphere;
import org.jfzr.feature.zenith.TownWeatherClockService.Weather;
import org.jfzr.protocol.PacketWriter;

public final class L022WeatherSnapshotCache {
  public static final long WEATHER_WINDOW_MS = 900_000L;
  public static final long TRANSITION_BUCKET_MS = 1_000L;
  public static final long DEFAULT_TRANSITION_DURATION_MS = 15_000L;
  public static final int FRAME_MAGIC = 0x4C303232; // "L022"
  public static final int FRAME_PROTOCOL_VERSION = 2;
  public static final int FRAME_V2_PAYLOAD_LENGTH = 95;
  public static final long NO_PREVIEW_VERSION = 0L;

  public record PreviewOverride(
      long previewVersion, Weather weather, CelestialEvent celestialEvent, long expiresAtEpochMs) {
    public PreviewOverride {
      Objects.requireNonNull(weather, "weather required");
      celestialEvent = celestialEvent == null ? CelestialEvent.NONE : celestialEvent;
      if (previewVersion <= 0L) {
        throw new IllegalArgumentException("previewVersion must be positive");
      }
    }

    public PreviewOverride(long previewVersion, Weather weather, long expiresAtEpochMs) {
      this(previewVersion, weather, CelestialEvent.NONE, expiresAtEpochMs);
    }

    public boolean isActiveAt(long epochMillis) {
      return epochMillis < expiresAtEpochMs;
    }
  }

  public static final class CachedWindowSnapshot {
    private final long windowIndex;
    private final long cacheBucket;
    private final boolean inTransition;
    private final long previewVersion;
    private final long snapshotVersion;
    private final long canonicalEpochMs;
    private final TownAtmosphere atmosphere;
    private final L022ClampedAtmosphere clampedAtmosphere;
    private final Weather previousWeather;
    private final DayPhase dayPhase;
    private final float transitionProgress;
    private final byte[] encodedPayload;

    CachedWindowSnapshot(
        long windowIndex,
        long cacheBucket,
        boolean inTransition,
        long previewVersion,
        long snapshotVersion,
        long canonicalEpochMs,
        L022ClampedAtmosphere clampedAtmosphere,
        Weather previousWeather,
        DayPhase dayPhase,
        float transitionProgress,
        byte[] encodedPayload) {
      this.windowIndex = windowIndex;
      this.cacheBucket = cacheBucket;
      this.inTransition = inTransition;
      this.previewVersion = previewVersion;
      this.snapshotVersion = snapshotVersion;
      this.canonicalEpochMs = canonicalEpochMs;
      this.clampedAtmosphere =
          Objects.requireNonNull(clampedAtmosphere, "clampedAtmosphere required");
      this.atmosphere = toTownAtmosphere(clampedAtmosphere);
      this.previousWeather = Objects.requireNonNull(previousWeather, "previousWeather required");
      this.dayPhase = Objects.requireNonNull(dayPhase, "dayPhase required");
      this.transitionProgress = transitionProgress;
      this.encodedPayload = Objects.requireNonNull(encodedPayload, "encodedPayload required");
    }

    public long windowIndex() {
      return windowIndex;
    }

    public long cacheBucket() {
      return cacheBucket;
    }

    public boolean inTransition() {
      return inTransition;
    }

    public long previewVersion() {
      return previewVersion;
    }

    public long snapshotVersion() {
      return snapshotVersion;
    }

    public long canonicalEpochMs() {
      return canonicalEpochMs;
    }

    public TownAtmosphere atmosphere() {
      return atmosphere;
    }

    public L022ClampedAtmosphere clampedAtmosphere() {
      return clampedAtmosphere;
    }

    public CelestialEvent celestialEvent() {
      return clampedAtmosphere.celestialEvent();
    }

    public Weather previousWeather() {
      return previousWeather;
    }

    public DayPhase dayPhase() {
      return dayPhase;
    }

    public float transitionProgress() {
      return transitionProgress;
    }

    public int payloadLength() {
      return encodedPayload.length;
    }

    public ByteBuffer readOnlyPayload() {
      return ByteBuffer.wrap(encodedPayload).asReadOnlyBuffer();
    }

    public byte[] payloadCopy() {
      return encodedPayload.clone();
    }

    byte[] sharedEncodedPayload() {
      return encodedPayload;
    }

    boolean matches(boolean targetTransition, long targetBucket, long targetPreviewVersion) {
      return this.inTransition == targetTransition
          && this.cacheBucket == targetBucket
          && this.previewVersion == targetPreviewVersion;
    }

    boolean shouldReplace(CachedWindowSnapshot current) {
      if (current == null) {
        return true;
      }
      if (this.previewVersion != current.previewVersion) {
        return true;
      }
      if (this.windowIndex != current.windowIndex) {
        return this.windowIndex > current.windowIndex;
      }
      if (this.inTransition != current.inTransition) {
        return !this.inTransition;
      }
      return this.cacheBucket > current.cacheBucket;
    }
  }

  private final TownWeatherClockService clockService;
  private final L022CelestialAlmanacEngine almanacEngine;
  private final L022SmoothAtmosphereBlender atmosphereBlender;
  private final long transitionDurationMs;
  private final LongFunction<PreviewOverride> previewProvider;
  private final AtomicReference<CachedWindowSnapshot> slot = new AtomicReference<>();
  private final AtomicLong cacheHits = new AtomicLong();
  private final AtomicLong cacheRefreshes = new AtomicLong();

  public L022WeatherSnapshotCache(TownWeatherClockService clockService) {
    this(clockService, DEFAULT_TRANSITION_DURATION_MS, null);
  }

  public L022WeatherSnapshotCache(
      TownWeatherClockService clockService,
      long transitionDurationMs,
      LongFunction<PreviewOverride> previewProvider) {
    this(
        clockService,
        new L022CelestialAlmanacEngine(Objects.requireNonNull(clockService, "clockService required")),
        null,
        transitionDurationMs,
        previewProvider);
  }

  public L022WeatherSnapshotCache(
      TownWeatherClockService clockService,
      L022CelestialAlmanacEngine almanacEngine,
      L022SmoothAtmosphereBlender atmosphereBlender,
      long transitionDurationMs,
      LongFunction<PreviewOverride> previewProvider) {
    this.clockService = Objects.requireNonNull(clockService, "clockService required");
    this.almanacEngine = Objects.requireNonNull(almanacEngine, "almanacEngine required");
    if (transitionDurationMs < 0L || transitionDurationMs > WEATHER_WINDOW_MS) {
      throw new IllegalArgumentException("transitionDurationMs must be in [0, WEATHER_WINDOW_MS]");
    }
    this.transitionDurationMs = transitionDurationMs;
    if (atmosphereBlender != null) {
      this.atmosphereBlender = atmosphereBlender;
    } else if (transitionDurationMs > 0L) {
      this.atmosphereBlender = new L022SmoothAtmosphereBlender(almanacEngine, transitionDurationMs);
    } else {
      this.atmosphereBlender = null;
    }
    this.previewProvider = previewProvider;
  }

  public CachedWindowSnapshot getOrRefresh(long epochMillis) {
    long windowIndex = Math.floorDiv(epochMillis, WEATHER_WINDOW_MS);
    long offsetInWindow = Math.floorMod(epochMillis, WEATHER_WINDOW_MS);
    boolean inTransition = transitionDurationMs > 0L && offsetInWindow < transitionDurationMs;
    long cacheBucket = inTransition ? Math.floorDiv(epochMillis, TRANSITION_BUCKET_MS) : windowIndex;
    PreviewOverride activePreview = resolveActivePreview(epochMillis);
    long previewVersion = activePreview == null ? NO_PREVIEW_VERSION : activePreview.previewVersion();

    CachedWindowSnapshot existing = slot.get();
    if (existing != null && existing.matches(inTransition, cacheBucket, previewVersion)) {
      cacheHits.incrementAndGet();
      return existing;
    }

    CachedWindowSnapshot computed =
        buildSnapshot(windowIndex, cacheBucket, inTransition, activePreview);
    return publishForward(computed, inTransition, cacheBucket, previewVersion);
  }

  public CachedWindowSnapshot currentCached() {
    return slot.get();
  }

  public long cacheHits() {
    return cacheHits.get();
  }

  public long cacheRefreshes() {
    return cacheRefreshes.get();
  }

  private PreviewOverride resolveActivePreview(long epochMillis) {
    if (previewProvider == null) {
      return null;
    }
    PreviewOverride candidate = previewProvider.apply(epochMillis);
    if (candidate == null || !candidate.isActiveAt(epochMillis)) {
      return null;
    }
    return candidate;
  }

  private CachedWindowSnapshot publishForward(
      CachedWindowSnapshot computed,
      boolean inTransition,
      long cacheBucket,
      long previewVersion) {
    while (true) {
      CachedWindowSnapshot current = slot.get();
      if (current != null && current.matches(inTransition, cacheBucket, previewVersion)) {
        cacheHits.incrementAndGet();
        return current;
      }
      if (!computed.shouldReplace(current)) {
        return computed;
      }
      if (slot.compareAndSet(current, computed)) {
        cacheRefreshes.incrementAndGet();
        return computed;
      }
    }
  }

  private CachedWindowSnapshot buildSnapshot(
      long windowIndex,
      long cacheBucket,
      boolean inTransition,
      PreviewOverride activePreview) {
    long canonicalEpochMs = inTransition
        ? cacheBucket * TRANSITION_BUCKET_MS
        : windowIndex * WEATHER_WINDOW_MS + transitionDurationMs;
    L022ClampedAtmosphere baseClamped = sampleAuthoritativeAt(canonicalEpochMs);
    L022ClampedAtmosphere effectiveClamped = applyPreviewIfPresent(baseClamped, activePreview);
    Weather rawPrevWeather = clockService.weatherForWindow(windowIndex - 1L);
    Weather prevWeather =
        almanacEngine.gateWeather(rawPrevWeather, windowIndex - 1L, baseClamped.solarElevationDeg());
    DayPhase dayPhase = clockService.dayPhaseAt(effectiveClamped.gameHour());
    float progress = computeTransitionProgress(canonicalEpochMs, inTransition);
    long previewVersion = activePreview == null ? NO_PREVIEW_VERSION : activePreview.previewVersion();
    long snapshotVersion = computeSnapshotVersion(windowIndex, cacheBucket, inTransition, previewVersion);
    byte[] payload = encodeFrame(
        windowIndex,
        cacheBucket,
        inTransition,
        previewVersion,
        snapshotVersion,
        effectiveClamped,
        prevWeather,
        dayPhase,
        progress);
    return new CachedWindowSnapshot(
        windowIndex,
        cacheBucket,
        inTransition,
        previewVersion,
        snapshotVersion,
        canonicalEpochMs,
        effectiveClamped,
        prevWeather,
        dayPhase,
        progress,
        payload);
  }

  private L022ClampedAtmosphere sampleAuthoritativeAt(long canonicalEpochMs) {
    if (atmosphereBlender != null) {
      return atmosphereBlender.sampleAt(canonicalEpochMs);
    }
    return almanacEngine.sampleAt(canonicalEpochMs);
  }

  private static L022ClampedAtmosphere applyPreviewIfPresent(
      L022ClampedAtmosphere base, PreviewOverride preview) {
    if (preview == null) {
      return base;
    }
    return L022CelestialAlmanacEngine.computeAtmosphere(
        base.gameHour(), base.solarElevationDeg(), preview.weather(), preview.celestialEvent());
  }

  private static TownAtmosphere toTownAtmosphere(L022ClampedAtmosphere clamped) {
    return new TownAtmosphere(
        clamped.gameHour(),
        clamped.solarElevationDeg(),
        clamped.weather(),
        clamped.surfaceWetness(),
        clamped.ambientR(),
        clamped.ambientG(),
        clamped.ambientB());
  }

  public static CelestialEvent decodeCelestialEvent(byte[] payload) {
    if (payload == null || payload.length < FRAME_V2_PAYLOAD_LENGTH) {
      return CelestialEvent.NONE;
    }
    return CelestialEvent.fromId(payload[FRAME_V2_PAYLOAD_LENGTH - 1] & 0xFF);
  }

  private float computeTransitionProgress(long canonicalEpochMs, boolean inTransition) {
    if (!inTransition || transitionDurationMs <= 0L) {
      return 1.0f;
    }
    long offset = Math.floorMod(canonicalEpochMs, WEATHER_WINDOW_MS);
    double ratio = (double) offset / (double) transitionDurationMs;
    return (float) Math.max(0.0, Math.min(1.0, ratio));
  }

  static long computeSnapshotVersion(
      long windowIndex, long cacheBucket, boolean inTransition, long previewVersion) {
    long mixed = mix64(windowIndex ^ 0x9E3779B97F4A7C15L);
    mixed = mix64(mixed ^ cacheBucket);
    mixed = mix64(mixed ^ (inTransition ? 0xD1B54A32D192ED03L : 0x94D049BB133111EBL));
    mixed = mix64(mixed ^ previewVersion);
    return mixed == 0L ? 1L : mixed;
  }

  private static long mix64(long z) {
    long v = z;
    v = (v ^ (v >>> 30)) * 0xBF58476D1CE4E5B9L;
    v = (v ^ (v >>> 27)) * 0x94D049BB133111EBL;
    return v ^ (v >>> 31);
  }

  private static byte[] encodeFrame(
      long windowIndex,
      long cacheBucket,
      boolean inTransition,
      long previewVersion,
      long snapshotVersion,
      L022ClampedAtmosphere atmosphere,
      Weather previousWeather,
      DayPhase dayPhase,
      float transitionProgress) {
    int flags = 0;
    if (inTransition) {
      flags |= 1;
    }
    if (previewVersion != NO_PREVIEW_VERSION) {
      flags |= 2;
    }
    PacketWriter writer = new PacketWriter();
    writer.u32(FRAME_MAGIC);
    writer.u16(FRAME_PROTOCOL_VERSION);
    writer.u8(flags);
    writer.u8(atmosphere.weather().ordinal());
    writer.u8(previousWeather.ordinal());
    writer.u8(dayPhase.ordinal());
    writer.u64(snapshotVersion);
    writer.u64(windowIndex);
    writer.u64(cacheBucket);
    writer.u64(previewVersion);
    writer.f64(atmosphere.gameHour());
    writer.f64(atmosphere.solarElevationDeg());
    writer.f64(atmosphere.surfaceWetness());
    writer.f64(atmosphere.ambientR());
    writer.f64(atmosphere.ambientG());
    writer.f64(atmosphere.ambientB());
    writer.f32(transitionProgress);
    writer.u8(atmosphere.celestialEvent().ordinal());
    return writer.toByteArray();
  }
}
