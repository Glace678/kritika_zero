// 【模块职责】基于 Session 累计收包增量实现 0x38F0 发包统计漂移与 0xD9D9 丢包异常检测。
// 【上游入口与下游输出】接收 Session 与安全统计报文指标，输出定量 Signal 供风控引擎计分。
// 【线程模型与不变量】会话基线按 session.id 分桶存储且单会话同步更新，不修改 Session 或限流器内部状态。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整阈值或预热窗口后运行 L001DriftAndWhitelistTest 验证零误报与检出。

package org.jfzr.expansion.l001;

import java.util.Objects;
import java.util.Optional;
import org.jfzr.fairplay.Signal;
import org.jfzr.fairplay.Signal.Kind;
import org.jfzr.session.Session;

/**
 * Lock-free cross-layer drift validator built on public {@link Session#receivedFrames()},
 * {@link Session#receivedBytes()}, and {@link Session#connectedAt()} counters.
 */
public final class PacketDriftCrossValidator {
  public static final int OPCODE_PACKET_SEND_STATISTICS = 0x38F0;
  public static final int OPCODE_DISCARDED_PACKETS = 0xD9D9;
  public static final int DEFAULT_MAX_SESSIONS = 16_384;
  public static final long DEFAULT_IDLE_TTL_MS = 30L * 60L * 1000L;

  public record Config(
      long warmupMs,
      long minSampleIntervalMs,
      long allowedDropMargin,
      double dropRatioThreshold,
      double speedhackRatio,
      double clockSpeedupThreshold,
      long allowedDiscardedMargin,
      double discardedRateThreshold,
      int sequenceWeight,
      int rateWeight,
      int clockWeight,
      int discardedWeight) {

    public Config {
      if (warmupMs < 0
          || minSampleIntervalMs <= 0
          || allowedDropMargin < 0
          || !Double.isFinite(dropRatioThreshold)
          || dropRatioThreshold <= 0.0
          || dropRatioThreshold >= 1.0
          || !Double.isFinite(speedhackRatio)
          || speedhackRatio <= 1.0
          || !Double.isFinite(clockSpeedupThreshold)
          || clockSpeedupThreshold <= 1.0
          || allowedDiscardedMargin < 0
          || !Double.isFinite(discardedRateThreshold)
          || discardedRateThreshold <= 0.0
          || discardedRateThreshold >= 1.0
          || sequenceWeight <= 0
          || rateWeight <= 0
          || clockWeight <= 0
          || discardedWeight <= 0) {
        throw new IllegalArgumentException("invalid drift validator config");
      }
    }

    public static Config standard() {
      return new Config(
          5_000L, 1_000L, 16L, 0.35, 1.8, 1.5, 10L, 0.25, 60, 60, 60, 45);
    }
  }

  public record SampleSnapshot(
      long lastServerMs,
      long lastServerRxFrames,
      long lastServerRxBytes,
      long lastClientSentCount,
      long lastDiscardedRxFrames,
      long connectionEpochMs) {}

  private static final class SessionState {
    boolean statsInitialized;
    long lastServerMs;
    long lastServerRxFrames;
    long lastServerRxBytes;
    long lastClientSentCount;
    long lastDiscardedRxFrames;
    long connectionEpochMs;

    SessionState(long connectionEpochMs) {
      this.connectionEpochMs = connectionEpochMs;
    }

    void resetForConnection(long newConnectionEpochMs) {
      this.statsInitialized = false;
      this.lastServerMs = 0L;
      this.lastServerRxFrames = 0L;
      this.lastServerRxBytes = 0L;
      this.lastClientSentCount = 0L;
      this.lastDiscardedRxFrames = 0L;
      this.connectionEpochMs = newConnectionEpochMs;
    }

    void recordStatsSample(long serverMs, long rxFrames, long rxBytes, long clientSent) {
      this.statsInitialized = true;
      this.lastServerMs = serverMs;
      this.lastServerRxFrames = rxFrames;
      this.lastServerRxBytes = rxBytes;
      this.lastClientSentCount = clientSent;
    }

    SampleSnapshot toSnapshot() {
      return new SampleSnapshot(
          lastServerMs,
          lastServerRxFrames,
          lastServerRxBytes,
          lastClientSentCount,
          lastDiscardedRxFrames,
          connectionEpochMs);
    }
  }

  private final Config config;
  private final BoundedLruTtlMap<String, SessionState> states;

  public PacketDriftCrossValidator() {
    this(Config.standard());
  }

  public PacketDriftCrossValidator(Config config) {
    this(config, DEFAULT_MAX_SESSIONS, DEFAULT_IDLE_TTL_MS);
  }

  public PacketDriftCrossValidator(Config config, int maxSessions, long idleTtlMs) {
    this.config = Objects.requireNonNull(config, "config");
    this.states = new BoundedLruTtlMap<>(maxSessions, idleTtlMs);
  }

  public Config config() {
    return config;
  }

  public Signal onPacketSendStatistics(Session session, long clientSentCount) {
    return onPacketSendStatistics(session, System.currentTimeMillis(), clientSentCount, 0L);
  }

  public Signal onPacketSendStatistics(
      Session session, long nowServerMs, long clientSentCount) {
    return onPacketSendStatistics(session, nowServerMs, clientSentCount, 0L);
  }

  public Signal onPacketSendStatistics(
      Session session, long nowServerMs, long clientSentCount, long clientReportedPeriodMs) {
    String sessionId = requireSessionId(session);
    if (nowServerMs < 0L) {
      throw new IllegalArgumentException("nowServerMs must be non-negative");
    }
    if (clientSentCount < 0L) {
      return new Signal(Kind.SEQUENCE, config.sequenceWeight, clientSentCount, 0.0, false);
    }
    if (clientReportedPeriodMs < 0L) {
      return new Signal(Kind.CLOCK, config.clockWeight, clientReportedPeriodMs, 0.0, false);
    }

    long connectedMs = session.connectedAt().toEpochMilli();
    long rxFrames = session.receivedFrames();
    long rxBytes = session.receivedBytes();
    SessionState state = states.getOrCreate(sessionId, nowServerMs, () -> new SessionState(connectedMs));

    synchronized (state) {
      return evaluateStatistics(
          state, connectedMs, nowServerMs, rxFrames, rxBytes, clientSentCount, clientReportedPeriodMs);
    }
  }

  public Signal onDiscardedPackets(Session session, long nowServerMs, long discardedCount) {
    String sessionId = requireSessionId(session);
    if (nowServerMs < 0L) {
      throw new IllegalArgumentException("nowServerMs must be non-negative");
    }
    if (discardedCount < 0L) {
      return new Signal(Kind.SEQUENCE, config.sequenceWeight, discardedCount, 0.0, false);
    }

    long connectedMs = session.connectedAt().toEpochMilli();
    long rxFrames = session.receivedFrames();
    SessionState state = states.getOrCreate(sessionId, nowServerMs, () -> new SessionState(connectedMs));

    synchronized (state) {
      if (isConnectionReset(state, connectedMs, rxFrames)) {
        state.resetForConnection(connectedMs);
      }
      long deltaServerFrames = Math.max(0L, rxFrames - state.lastDiscardedRxFrames);
      state.lastDiscardedRxFrames = rxFrames;
      if (discardedCount == 0L || isInConnectionWarmup(nowServerMs, connectedMs)) {
        return Signal.OK;
      }
      return evaluateDiscardedRate(deltaServerFrames, discardedCount);
    }
  }

  public void clearSession(Session session) {
    if (session != null && session.id() != null) {
      states.remove(session.id());
    }
  }

  public void clearSession(String sessionId) {
    if (sessionId != null) {
      states.remove(sessionId);
    }
  }

  public int trackedSessionCount() {
    return states.size();
  }

  public int evictExpired(long nowServerMs) {
    return states.evictExpired(nowServerMs);
  }

  public Optional<SampleSnapshot> snapshot(String sessionId) {
    if (sessionId == null) {
      return Optional.empty();
    }
    SessionState state = states.peek(sessionId);
    if (state == null) {
      return Optional.empty();
    }
    synchronized (state) {
      return Optional.of(state.toSnapshot());
    }
  }

  private Signal evaluateStatistics(
      SessionState state,
      long connectedMs,
      long nowServerMs,
      long rxFrames,
      long rxBytes,
      long clientSentCount,
      long clientReportedPeriodMs) {
    if (isConnectionReset(state, connectedMs, rxFrames)) {
      state.resetForConnection(connectedMs);
    }
    if (!state.statsInitialized || isInConnectionWarmup(nowServerMs, connectedMs)) {
      state.recordStatsSample(nowServerMs, rxFrames, rxBytes, clientSentCount);
      return Signal.OK;
    }
    if (clientSentCount < state.lastClientSentCount) {
      return new Signal(
          Kind.SEQUENCE, config.sequenceWeight, clientSentCount, state.lastClientSentCount, false);
    }

    long deltaServerFrames = Math.max(0L, rxFrames - state.lastServerRxFrames);
    long deltaClientSent = clientSentCount - state.lastClientSentCount;
    long deltaServerMs = Math.max(0L, nowServerMs - state.lastServerMs);
    state.recordStatsSample(nowServerMs, rxFrames, rxBytes, clientSentCount);

    Signal clockSignal =
        detectSpeedhack(deltaServerFrames, deltaClientSent, deltaServerMs, clientReportedPeriodMs);
    if (!clockSignal.allowedEvent()) {
      return clockSignal;
    }
    return detectInterceptDrop(deltaServerFrames, deltaClientSent);
  }

  private Signal detectSpeedhack(
      long deltaServerFrames,
      long deltaClientSent,
      long deltaServerMs,
      long clientReportedPeriodMs) {
    double maxAllowedFrames = deltaClientSent * config.speedhackRatio;
    if (deltaServerFrames > config.allowedDropMargin && deltaServerFrames > maxAllowedFrames) {
      double bound = Math.max(1.0, maxAllowedFrames);
      return new Signal(Kind.CLOCK, config.clockWeight, deltaServerFrames, bound, false);
    }
    if (clientReportedPeriodMs > 0L && deltaServerMs >= config.minSampleIntervalMs) {
      double maxAllowedPeriod = deltaServerMs * config.clockSpeedupThreshold;
      if (clientReportedPeriodMs > maxAllowedPeriod) {
        return new Signal(
            Kind.CLOCK, config.clockWeight, clientReportedPeriodMs, maxAllowedPeriod, false);
      }
    }
    return Signal.OK;
  }

  private Signal detectInterceptDrop(long deltaServerFrames, long deltaClientSent) {
    long missingFrames = deltaClientSent - deltaServerFrames;
    if (deltaClientSent <= 0L || missingFrames <= config.allowedDropMargin) {
      return Signal.OK;
    }
    double dropRatio = (double) missingFrames / (double) deltaClientSent;
    if (dropRatio > config.dropRatioThreshold) {
      return new Signal(Kind.RATE, config.rateWeight, dropRatio, config.dropRatioThreshold, false);
    }
    return Signal.OK;
  }

  private Signal evaluateDiscardedRate(long deltaServerFrames, long discardedCount) {
    if (discardedCount <= config.allowedDiscardedMargin) {
      return Signal.OK;
    }
    long totalObserved = deltaServerFrames + discardedCount;
    if (totalObserved <= 0L) {
      return Signal.OK;
    }
    double discardRate = (double) discardedCount / (double) totalObserved;
    if (discardRate > config.discardedRateThreshold) {
      return new Signal(
          Kind.RATE, config.discardedWeight, discardRate, config.discardedRateThreshold, false);
    }
    return Signal.OK;
  }

  private boolean isConnectionReset(SessionState state, long connectedMs, long rxFrames) {
    if (state.connectionEpochMs != connectedMs) {
      return true;
    }
    return state.statsInitialized && rxFrames < state.lastServerRxFrames;
  }

  private boolean isInConnectionWarmup(long nowServerMs, long connectedMs) {
    return nowServerMs >= connectedMs && (nowServerMs - connectedMs) < config.warmupMs;
  }

  private static String requireSessionId(Session session) {
    Objects.requireNonNull(session, "session");
    String id = session.id();
    if (id == null || id.isBlank()) {
      throw new IllegalArgumentException("session id must not be blank");
    }
    return id;
  }
}
