// 【模块职责】基于滑动窗变异系数、一阶差分熵与跨号相位聚集检测机械刷图节拍及 LOOT/QUEST 周期产金。
// 【上游入口与下游输出】接收副本结算或产金事件，输出标准 Signal 并直连 FairPlayRiskRegistry 与 FairPlayEnforcementEngine。
// 【线程模型与不变量】实例内滑动窗与相位缓存按锁串行更新且 LRU 有界；绝不凭原始掉金数额压低或误杀正常玩家。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整阈值或熵分箱后须运行 GoldFarmStudioSimulationTest 验证 100% 检出与 0% 误报。

package org.jfzr.redteam.guards;

import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.jfzr.data.Database;
import org.jfzr.fairplay.EconomyAndProtocolValidator;
import org.jfzr.fairplay.FairPlayBanStore;
import org.jfzr.fairplay.FairPlayEnforcementEngine;
import org.jfzr.fairplay.FairPlayRiskRegistry;
import org.jfzr.fairplay.Signal;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Zero-conflict defensive capsule for L091 mechanical cadence variance collapse and periodic
 * LOOT/QUEST gold-farm detection.
 */
public final class L091_CadenceAndLootGuard {
  private static final Logger LOG = LoggerFactory.getLogger(L091_CadenceAndLootGuard.class);

  public static final int DEFAULT_WINDOW_SIZE = 30;
  public static final int DEFAULT_MIN_SAMPLES = 24;
  public static final int DEFAULT_MAX_TRACKED = 10_000;
  public static final double DEFAULT_CADENCE_CV_THRESHOLD = 0.08;
  public static final double DEFAULT_LOOT_CV_THRESHOLD = 0.10;
  public static final double DEFAULT_MAX_DIFF_ENTROPY_BITS = 3.2;
  public static final long DEFAULT_PHASE_TOLERANCE_MS = 500L;
  public static final long DEFAULT_SYNC_HORIZON_MS = 120_000L;
  public static final int DEFAULT_SYNC_CLUSTER_MIN = 3;
  private static final double JOINT_CADENCE_MAX_CV = 0.11;
  private static final double PHASE_SYNC_MAX_CV = 0.12;
  private static final double HARD_PHASE_CV_CEILING = 0.04;
  private static final int MAX_PHASE_EVENTS = 2048;

  private static final L091_CadenceAndLootGuard SHARED = new L091_CadenceAndLootGuard();

  public record Config(
      int windowSize,
      int minSamples,
      int maxTracked,
      double cadenceCvThreshold,
      double lootCvThreshold,
      double maxDiffEntropyBits,
      long phaseToleranceMs,
      long syncHorizonMs,
      int syncClusterMin) {
    public Config {
      if (windowSize < 8
          || minSamples < 6
          || minSamples > windowSize
          || maxTracked <= 0
          || !(cadenceCvThreshold > 0.0 && cadenceCvThreshold < 1.0)
          || !(lootCvThreshold > 0.0 && lootCvThreshold < 1.0)
          || !(maxDiffEntropyBits > 0.0 && Double.isFinite(maxDiffEntropyBits))
          || phaseToleranceMs <= 0L
          || syncHorizonMs < phaseToleranceMs
          || syncClusterMin < 2) {
        throw new IllegalArgumentException("invalid L091 guard config");
      }
    }

    public static Config standard() {
      return new Config(
          DEFAULT_WINDOW_SIZE,
          DEFAULT_MIN_SAMPLES,
          DEFAULT_MAX_TRACKED,
          DEFAULT_CADENCE_CV_THRESHOLD,
          DEFAULT_LOOT_CV_THRESHOLD,
          DEFAULT_MAX_DIFF_ENTROPY_BITS,
          DEFAULT_PHASE_TOLERANCE_MS,
          DEFAULT_SYNC_HORIZON_MS,
          DEFAULT_SYNC_CLUSTER_MIN);
    }
  }

  public record Metrics(
      int samples,
      double intervalMeanMs,
      double intervalStddevMs,
      double intervalCv,
      double diffEntropyBits,
      int lootSamples,
      double lootRateMean,
      double lootRateCv,
      int syncClusterSize,
      boolean mechanicalCadence,
      boolean mechanicalLoot) {}

  public record Assessment(
      String identityKey,
      Metrics metrics,
      Signal signal,
      FairPlayEnforcementEngine.Decision decision) {
    public boolean flagged() {
      return signal != null && !signal.allowedEvent();
    }
  }

  private record PhaseStamp(long atMs, String identityKey) {}

  private static final class CadenceWindow {
    final double[] intervalsMs;
    final double[] lootRates;
    int intervalCount;
    int intervalCursor;
    int lootCount;
    int lootCursor;
    long lastEventMs = -1L;

    CadenceWindow(int capacity) {
      this.intervalsMs = new double[capacity];
      this.lootRates = new double[capacity];
    }

    void addInterval(double intervalMs) {
      intervalsMs[intervalCursor] = intervalMs;
      intervalCursor = (intervalCursor + 1) % intervalsMs.length;
      if (intervalCount < intervalsMs.length) {
        intervalCount++;
      }
    }

    void addLootRate(double goldPerSec) {
      lootRates[lootCursor] = goldPerSec;
      lootCursor = (lootCursor + 1) % lootRates.length;
      if (lootCount < lootRates.length) {
        lootCount++;
      }
    }

    double[] orderedIntervals() {
      return orderedCopy(intervalsMs, intervalCount, intervalCursor);
    }

    double[] orderedLootRates() {
      return orderedCopy(lootRates, lootCount, lootCursor);
    }

    private static double[] orderedCopy(double[] ring, int count, int cursor) {
      double[] out = new double[count];
      int start = count < ring.length ? 0 : cursor;
      for (int i = 0; i < count; i++) {
        out[i] = ring[(start + i) % ring.length];
      }
      return out;
    }
  }

  private final Config config;
  private final LinkedHashMap<String, CadenceWindow> windows;
  private final ArrayDeque<PhaseStamp> phaseStamps = new ArrayDeque<>();

  public L091_CadenceAndLootGuard() {
    this(Config.standard());
  }

  public L091_CadenceAndLootGuard(Config config) {
    this.config = Objects.requireNonNull(config, "config");
    this.windows =
        new LinkedHashMap<>(64, 0.75f, true) {
          @Override
          protected boolean removeEldestEntry(Map.Entry<String, CadenceWindow> eldest) {
            return size() > config.maxTracked();
          }
        };
  }

  public static L091_CadenceAndLootGuard shared() {
    return SHARED;
  }

  /** One-line wiring hook for stage clear settlement or FairPlayReportBridge currency audits. */
  public static Assessment observeStageLoot(
      Database db,
      String account,
      long characterId,
      long nowMs,
      EconomyAndProtocolValidator.Source source,
      long goldDelta,
      long explicitIntervalMs) {
    return SHARED.observe(
        db,
        account,
        characterId,
        nowMs,
        source,
        goldDelta,
        explicitIntervalMs,
        FairPlayEnforcementEngine.Policy.standard());
  }

  public Assessment observe(
      Database db,
      String account,
      long characterId,
      long nowMs,
      EconomyAndProtocolValidator.Source source,
      long goldDelta,
      long explicitIntervalMs,
      FairPlayEnforcementEngine.Policy policy) {
    if (characterId <= 0L || nowMs < 0L) {
      throw new IllegalArgumentException("invalid characterId or timestamp");
    }
    FairPlayEnforcementEngine.Policy effectivePolicy =
        policy != null ? policy : FairPlayEnforcementEngine.Policy.standard();
    String key = FairPlayRiskRegistry.identityKey(account, characterId);
    Metrics metrics = recordAndMeasure(key, nowMs, source, goldDelta, explicitIntervalMs);
    Signal signal = buildSignal(metrics);
    FairPlayEnforcementEngine.Decision decision =
        dispatchDecision(db, account, characterId, nowMs, effectivePolicy, signal);
    return new Assessment(key, metrics, signal, decision);
  }

  public synchronized int trackedCount() {
    return windows.size();
  }

  public synchronized void clear() {
    windows.clear();
    phaseStamps.clear();
  }

  private synchronized Metrics recordAndMeasure(
      String key,
      long nowMs,
      EconomyAndProtocolValidator.Source source,
      long goldDelta,
      long explicitIntervalMs) {
    CadenceWindow window = windows.computeIfAbsent(key, unused -> new CadenceWindow(config.windowSize()));
    double intervalMs = resolveIntervalMs(window, nowMs, explicitIntervalMs);
    window.lastEventMs = Math.max(window.lastEventMs, nowMs);
    if (intervalMs > 0.0 && Double.isFinite(intervalMs)) {
      window.addInterval(intervalMs);
      if (isAuditedLootSource(source) && goldDelta > 0L) {
        double goldPerSec = (goldDelta * 1000.0) / intervalMs;
        window.addLootRate(goldPerSec);
      }
    }
    int syncCluster = recordAndCountPhaseSync(key, nowMs);
    return computeMetrics(window, syncCluster);
  }

  private static double resolveIntervalMs(
      CadenceWindow window, long nowMs, long explicitIntervalMs) {
    if (explicitIntervalMs > 0L) {
      return explicitIntervalMs;
    }
    if (window.lastEventMs >= 0L && nowMs > window.lastEventMs) {
      return nowMs - window.lastEventMs;
    }
    return 0.0;
  }

  private static boolean isAuditedLootSource(EconomyAndProtocolValidator.Source source) {
    return source == EconomyAndProtocolValidator.Source.LOOT
        || source == EconomyAndProtocolValidator.Source.QUEST;
  }

  private int recordAndCountPhaseSync(String key, long nowMs) {
    long cutoff = nowMs - config.syncHorizonMs();
    while (!phaseStamps.isEmpty() && phaseStamps.peekFirst().atMs() < cutoff) {
      phaseStamps.removeFirst();
    }
    Set<String> cluster = new HashSet<>();
    cluster.add(key);
    for (PhaseStamp stamp : phaseStamps) {
      if (Math.abs(nowMs - stamp.atMs()) <= config.phaseToleranceMs()) {
        cluster.add(stamp.identityKey());
      }
    }
    phaseStamps.addLast(new PhaseStamp(nowMs, key));
    while (phaseStamps.size() > MAX_PHASE_EVENTS) {
      phaseStamps.removeFirst();
    }
    return cluster.size();
  }

  private Metrics computeMetrics(CadenceWindow window, int syncCluster) {
    double[] intervals = window.orderedIntervals();
    int n = intervals.length;
    if (n < 2) {
      return new Metrics(n, 0.0, 0.0, 1.0, Double.POSITIVE_INFINITY, window.lootCount, 0.0, 1.0, syncCluster, false, false);
    }
    double[] intervalStats = meanAndStddev(intervals);
    double mean = intervalStats[0];
    double stddev = intervalStats[1];
    double intervalCv = mean > 0.0 ? stddev / mean : 1.0;
    double diffEntropy = firstOrderDiffEntropy(intervals, mean);

    double[] lootRates = window.orderedLootRates();
    double lootMean = 0.0;
    double lootCv = 1.0;
    if (lootRates.length >= 2) {
      double[] lootStats = meanAndStddev(lootRates);
      lootMean = lootStats[0];
      lootCv = lootMean > 0.0 ? lootStats[1] / lootMean : 1.0;
    }

    boolean enoughSamples = n >= config.minSamples();
    boolean lowJitterCadence =
        enoughSamples
            && intervalCv < config.cadenceCvThreshold()
            && diffEntropy <= config.maxDiffEntropyBits();
    boolean jointCadenceLoot =
        enoughSamples
            && intervalCv < Math.max(config.cadenceCvThreshold(), JOINT_CADENCE_MAX_CV)
            && diffEntropy <= config.maxDiffEntropyBits() + 0.3
            && lootRates.length >= config.minSamples()
            && lootCv < config.lootCvThreshold();
    boolean independentPhaseSync =
        enoughSamples
            && syncCluster >= config.syncClusterMin()
            && intervalCv < Math.max(config.cadenceCvThreshold(), PHASE_SYNC_MAX_CV);
    boolean mechanicalCadence = lowJitterCadence || jointCadenceLoot || independentPhaseSync;
    boolean mechanicalLoot =
        mechanicalCadence
            && lootRates.length >= config.minSamples()
            && lootCv < config.lootCvThreshold();
    return new Metrics(
        n,
        mean,
        stddev,
        intervalCv,
        diffEntropy,
        lootRates.length,
        lootMean,
        lootCv,
        syncCluster,
        mechanicalCadence,
        mechanicalLoot);
  }

  private Signal buildSignal(Metrics metrics) {
    if (!metrics.mechanicalCadence()) {
      return Signal.OK;
    }
    boolean phaseSynced = metrics.syncClusterSize() >= config.syncClusterMin();
    int phaseBonus = phaseSynced ? 15 : 0;
    boolean hard = phaseSynced && metrics.intervalCv() < HARD_PHASE_CV_CEILING;
    if (metrics.mechanicalLoot()) {
      int weight = Math.min(100, 85 + phaseBonus);
      return new Signal(
          Signal.Kind.CURRENCY, weight, metrics.lootRateCv(), config.lootCvThreshold(), hard);
    }
    int weight = Math.min(100, 75 + phaseBonus);
    return new Signal(
        Signal.Kind.RATE, weight, metrics.intervalCv(), config.cadenceCvThreshold(), hard);
  }

  private static FairPlayEnforcementEngine.Decision dispatchDecision(
      Database db,
      String account,
      long characterId,
      long nowMs,
      FairPlayEnforcementEngine.Policy policy,
      Signal signal) {
    if (db == null || signal.allowedEvent()) {
      return null;
    }
    FairPlayEnforcementEngine engine =
        FairPlayRiskRegistry.engineFor(db, account, characterId, policy);
    FairPlayEnforcementEngine.Decision decision =
        engine.assessMonotonic(characterId, nowMs, signal);
    FairPlayRiskRegistry.persist(db, account, characterId, engine);
    enforcePersistentBanIfNeeded(db, account, decision);
    return decision;
  }

  private static void enforcePersistentBanIfNeeded(
      Database db, String account, FairPlayEnforcementEngine.Decision decision) {
    if (decision == null || db.isReadOnlySnapshot()) {
      return;
    }
    FairPlayEnforcementEngine.Grade grade = decision.grade();
    if (grade != FairPlayEnforcementEngine.Grade.AUTO_SUSPEND
        && grade != FairPlayEnforcementEngine.Grade.QUARANTINE) {
      return;
    }
    try {
      FairPlayBanStore.enforceDecision(db, null, decision, account, "", true);
    } catch (Exception failure) {
      LOG.warn(
          "[l091-cadence] Failed to persist ban decision account={} owner={} grade={}: {}",
          account, decision.owner(), grade, failure.getMessage());
    }
  }

  private static double[] meanAndStddev(double[] values) {
    double sum = 0.0;
    for (double v : values) {
      sum += v;
    }
    double mean = sum / values.length;
    double sqSum = 0.0;
    for (double v : values) {
      double d = v - mean;
      sqSum += d * d;
    }
    double variance = sqSum / (values.length - 1);
    return new double[] {mean, Math.sqrt(Math.max(0.0, variance))};
  }

  private static double firstOrderDiffEntropy(double[] intervals, double mean) {
    int diffs = intervals.length - 1;
    if (diffs <= 0) {
      return 0.0;
    }
    double binWidth = Math.max(10.0, mean * 0.03);
    Map<Long, Integer> counts = new HashMap<>();
    for (int i = 0; i < diffs; i++) {
      long bucket = Math.round((intervals[i + 1] - intervals[i]) / binWidth);
      counts.merge(bucket, 1, Integer::sum);
    }
    double entropy = 0.0;
    for (int c : counts.values()) {
      double p = (double) c / diffs;
      entropy -= p * (Math.log(p) / Math.log(2.0));
    }
    return Math.max(0.0, entropy);
  }
}
