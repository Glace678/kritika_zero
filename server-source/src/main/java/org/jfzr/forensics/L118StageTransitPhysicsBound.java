// 【模块职责】基于 StageGraph 房门拓扑与最大合法移速，只读计算副本最小跑图物理下界并审计通关样本。
// 【上游入口与下游输出】上游传入不可变 StageGraph、Authority 与通关样本；输出 PhysicsBound 与只读 AuditVerdict 证据。
// 【线程模型与不变量】无状态算法配 ConcurrentHashMap 缓存，线程安全；绝不改写排行榜或抛出未捕获几何异常，缺坐标/断图显式退化为 UNAVAILABLE。
// 【安全修改指南（供人类与轻量 AI 阅读）】保持只读与保守下界（扣双门半径、向下取整）；变更后运行 build.py、L118StageClearOutlierDetectorTest 与 StageRankingHardeningRegression。

package org.jfzr.forensics;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.jfzr.fairplay.MovementConsistencyValidator;
import org.jfzr.world.stage.StageGraph;

public final class L118StageTransitPhysicsBound {

  public enum Status {
    AVAILABLE,
    UNAVAILABLE
  }

  public enum UnavailableReason {
    NONE,
    NULL_STAGE,
    EMPTY_SECTORS,
    MISSING_START_SECTOR,
    NO_BOSS_SECTOR,
    MISSING_GATE_POSITION,
    INVALID_GATE_RADIUS,
    DISCONNECTED_GRAPH
  }

  public enum ViolationReason {
    CLEAR_TIME_BELOW_PHYSICS_BOUND,
    SECTOR_HOPS_BELOW_MINIMUM,
    MISSING_MANDATORY_SECTOR,
    SEGMENT_TRANSIT_BELOW_PHYSICS_BOUND
  }

  public record TransitConfig(
      double skillDisplacementAllowance,
      double speedToleranceFactor,
      long minGateTransitionMs,
      long minSpawnAnimationMs) {
    public static final TransitConfig DEFAULT = new TransitConfig(0.0, 1.0, 250L, 200L);

    public TransitConfig {
      if (!Double.isFinite(skillDisplacementAllowance) || skillDisplacementAllowance < 0.0) {
        throw new IllegalArgumentException("skillDisplacementAllowance must be finite and >= 0");
      }
      if (!Double.isFinite(speedToleranceFactor) || speedToleranceFactor < 1.0) {
        throw new IllegalArgumentException("speedToleranceFactor must be finite and >= 1.0");
      }
      if (minGateTransitionMs < 0L || minSpawnAnimationMs < 0L) {
        throw new IllegalArgumentException("animation buffers must be >= 0");
      }
    }
  }

  public record PhysicsBound(
      String stageId,
      Status status,
      UnavailableReason unavailableReason,
      double minDistanceUnits,
      int minSectorHops,
      long minClearTimeMs,
      Map<String, Long> minSegmentTransitMs,
      Set<String> mandatorySectors,
      List<String> shortestSectorPath) {
    public PhysicsBound {
      stageId = stageId == null ? "" : stageId;
      minSegmentTransitMs = Collections.unmodifiableMap(new LinkedHashMap<>(minSegmentTransitMs));
      mandatorySectors = Collections.unmodifiableSet(new LinkedHashSet<>(mandatorySectors));
      shortestSectorPath = List.copyOf(shortestSectorPath);
    }

    public boolean available() {
      return status == Status.AVAILABLE;
    }

    public static PhysicsBound unavailable(String stageId, UnavailableReason reason) {
      return new PhysicsBound(
          stageId, Status.UNAVAILABLE, reason, 0.0, 0, 0L, Map.of(), Set.of(), List.of());
    }
  }

  public record ClearSample(
      String stageId,
      long clearTimeMs,
      int reportedSectorHops,
      Map<String, Long> sectorTransitTimes) {
    public ClearSample {
      stageId = stageId == null ? "" : stageId;
      sectorTransitTimes =
          sectorTransitTimes == null
              ? Map.of()
              : Collections.unmodifiableMap(new LinkedHashMap<>(sectorTransitTimes));
    }
  }

  public record ViolationDetail(
      ViolationReason reason,
      String sectorId,
      long observedValue,
      long lowerBoundValue,
      long deficitValue) {}

  public record AuditVerdict(
      String stageId,
      Status boundStatus,
      UnavailableReason unavailableReason,
      boolean physicsViolated,
      boolean fallbackToStatisticalBaseline,
      long observedClearTimeMs,
      long minClearTimeMs,
      long clearTimeDeficitMs,
      List<ViolationDetail> violations) {
    public AuditVerdict {
      stageId = stageId == null ? "" : stageId;
      violations = List.copyOf(violations);
    }
  }

  private record CacheKey(String stageId, double speedLimit, TransitConfig config) {}

  private record FastCacheEntry(double speedLimit, TransitConfig config, PhysicsBound bound) {
    boolean matches(double speed, TransitConfig cfg) {
      return Double.doubleToLongBits(speedLimit) == Double.doubleToLongBits(speed)
          && config.equals(cfg);
    }
  }

  private final ConcurrentHashMap<String, FastCacheEntry> primaryCache = new ConcurrentHashMap<>();
  private final ConcurrentHashMap<CacheKey, PhysicsBound> cache = new ConcurrentHashMap<>();

  public PhysicsBound computeBound(
      StageGraph stage, MovementConsistencyValidator.Authority authority) {
    return computeBound(stage, authority, TransitConfig.DEFAULT);
  }

  public PhysicsBound computeBound(
      StageGraph stage,
      MovementConsistencyValidator.Authority authority,
      TransitConfig config) {
    if (authority == null || config == null) {
      throw new IllegalArgumentException("authority and config must not be null");
    }
    if (stage == null) {
      return PhysicsBound.unavailable("", UnavailableReason.NULL_STAGE);
    }
    double maxSpeed = authority.limit();
    if (!Double.isFinite(maxSpeed) || maxSpeed <= 0.0) {
      throw new IllegalArgumentException("authority.limit() must be finite and > 0");
    }
    String stageId = stage.id() == null ? "" : stage.id();
    FastCacheEntry fast = primaryCache.get(stageId);
    if (fast != null && fast.matches(maxSpeed, config)) {
      return fast.bound();
    }
    var key = new CacheKey(stageId, maxSpeed, config);
    PhysicsBound cached = cache.get(key);
    if (cached == null) {
      cached =
          cache.computeIfAbsent(
              key, ignored -> L118StageGraphTopologySolver.solve(stage, stageId, maxSpeed, config));
    }
    primaryCache.put(stageId, new FastCacheEntry(maxSpeed, config, cached));
    return cached;
  }

  public AuditVerdict evaluate(
      StageGraph stage,
      MovementConsistencyValidator.Authority authority,
      ClearSample sample) {
    return evaluate(stage, authority, TransitConfig.DEFAULT, sample);
  }

  public AuditVerdict evaluate(
      StageGraph stage,
      MovementConsistencyValidator.Authority authority,
      TransitConfig config,
      ClearSample sample) {
    if (sample == null) {
      throw new IllegalArgumentException("sample must not be null");
    }
    PhysicsBound bound = computeBound(stage, authority, config);
    return evaluate(bound, sample);
  }

  public AuditVerdict evaluate(PhysicsBound bound, ClearSample sample) {
    if (bound == null || sample == null) {
      throw new IllegalArgumentException("bound and sample must not be null");
    }
    if (!bound.available()) {
      return new AuditVerdict(
          bound.stageId(),
          Status.UNAVAILABLE,
          bound.unavailableReason(),
          false,
          true,
          sample.clearTimeMs(),
          0L,
          0L,
          List.of());
    }
    List<ViolationDetail> violations = collectViolations(bound, sample);
    long deficit = Math.max(0L, bound.minClearTimeMs() - sample.clearTimeMs());
    return new AuditVerdict(
        bound.stageId(),
        Status.AVAILABLE,
        UnavailableReason.NONE,
        !violations.isEmpty(),
        false,
        sample.clearTimeMs(),
        bound.minClearTimeMs(),
        deficit,
        violations);
  }

  public int cachedStageCount() {
    return cache.size();
  }

  public void clearCache() {
    primaryCache.clear();
    cache.clear();
  }

  private static List<ViolationDetail> collectViolations(PhysicsBound bound, ClearSample sample) {
    boolean clearShort = sample.clearTimeMs() < bound.minClearTimeMs();
    boolean hopShort =
        sample.reportedSectorHops() >= 0 && sample.reportedSectorHops() < bound.minSectorHops();
    boolean hasTransits = !sample.sectorTransitTimes().isEmpty();
    if (!clearShort && !hopShort && !hasTransits) {
      return List.of();
    }
    var violations = new ArrayList<ViolationDetail>(4);
    if (clearShort) {
      long deficit = bound.minClearTimeMs() - sample.clearTimeMs();
      violations.add(
          new ViolationDetail(
              ViolationReason.CLEAR_TIME_BELOW_PHYSICS_BOUND,
              "",
              sample.clearTimeMs(),
              bound.minClearTimeMs(),
              deficit));
    }
    if (hopShort) {
      long deficit = bound.minSectorHops() - sample.reportedSectorHops();
      violations.add(
          new ViolationDetail(
              ViolationReason.SECTOR_HOPS_BELOW_MINIMUM,
              "",
              sample.reportedSectorHops(),
              bound.minSectorHops(),
              deficit));
    }
    if (hasTransits) {
      checkSectorTransits(bound, sample, violations);
    }
    return violations;
  }

  private static void checkSectorTransits(
      PhysicsBound bound, ClearSample sample, List<ViolationDetail> violations) {
    Map<String, Long> transits = sample.sectorTransitTimes();
    for (String mandatorySector : bound.mandatorySectors()) {
      if (!transits.containsKey(mandatorySector)) {
        long minSeg = bound.minSegmentTransitMs().getOrDefault(mandatorySector, 0L);
        violations.add(
            new ViolationDetail(
                ViolationReason.MISSING_MANDATORY_SECTOR, mandatorySector, 0L, minSeg, minSeg));
      }
    }
    for (var entry : transits.entrySet()) {
      Long minSeg = bound.minSegmentTransitMs().get(entry.getKey());
      long observed = entry.getValue() == null ? 0L : entry.getValue();
      if (minSeg != null && observed < minSeg) {
        violations.add(
            new ViolationDetail(
                ViolationReason.SEGMENT_TRANSIT_BELOW_PHYSICS_BOUND,
                entry.getKey(),
                observed,
                minSeg,
                minSeg - observed));
      }
    }
  }
}
