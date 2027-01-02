// 【模块职责】提供主城移动流空坐标前置校验、O(1)脏空间增量追踪与统一唤醒冷却门控防御胶囊。
// 【上游入口与下游输出】供 VillagePositionStream 索引/同步/唤醒入口及 Session 空间写端接入；输出索引决策、脏会话集与统计快照。
// 【线程模型与不变量】内部状态全部采用并发安全容器与原子计数；仅依赖 Session 与 VillageMotionFields 公开 API，绝不解引用空坐标。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整边界校验、兜底巡检周期或冷却门控后运行 L095_VillageStreamSafetyGuardTest 验证全量用例。
package org.jfzr.redteam.guards;

import io.netty.channel.Channel;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.net.aoi.VillageMotionFields;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class L095_VillageStreamSafetyGuard {
  public static final long DEFAULT_FALLBACK_SWEEP_INTERVAL_NANOS = 250_000_000L;
  public static final long DEFAULT_WAKE_COOLDOWN_NANOS = 50_000_000L;

  public enum IndexAction {
    INDEX,
    REMOVE_AND_PENDING,
    SKIP_PENDING
  }

  public record SpaceSignature(
      boolean villageEntry,
      String stage,
      String sector,
      Object stageRoom) {
    public SpaceSignature {
      sector = sector == null ? "" : sector;
      if (villageEntry) {
        stageRoom = null;
      }
    }

    public static SpaceSignature fromSession(Session session) {
      Objects.requireNonNull(session, "session");
      Object room = session.villageEntry() ? null : session.stageRoom();
      return new SpaceSignature(
          session.villageEntry(),
          session.currentStage(),
          session.combatSector(),
          room);
    }

    public static SpaceSignature fromSession(Session session, Object stageRoomOverride) {
      Objects.requireNonNull(session, "session");
      Object room = session.villageEntry() ? null : stageRoomOverride;
      return new SpaceSignature(
          session.villageEntry(),
          session.currentStage(),
          session.combatSector(),
          room);
    }
  }

  public record PeerIndexDecision(
      IndexAction action,
      double mx,
      double mz,
      SpaceSignature spaceSignature,
      String reason) {
    public boolean shouldIndex() {
      return action == IndexAction.INDEX;
    }

    public boolean shouldRemoveAndPending() {
      return action == IndexAction.REMOVE_AND_PENDING;
    }
  }

  public record GuardStats(
      long nullPosBlockedCount,
      long dirtyRelocateCount,
      long fallbackSweepCount,
      long fullScanAvoidedCount,
      long wakeAllowedCount,
      long wakeThrottledCount) {}

  public static final class DirtySpaceTracker {
    private final long fallbackSweepIntervalNanos;
    private final ConcurrentHashMap<Session, SpaceSignature> indexedSpaces =
        new ConcurrentHashMap<>();
    private final Set<Session> dirtyPeers = ConcurrentHashMap.newKeySet();
    private final AtomicLong lastFallbackSweepNanos = new AtomicLong(Long.MIN_VALUE);
    private final AtomicLong dirtyRelocateCount;
    private final AtomicLong fallbackSweepCount;
    private final AtomicLong fullScanAvoidedCount;

    public DirtySpaceTracker(long fallbackSweepIntervalNanos) {
      this(
          fallbackSweepIntervalNanos,
          new AtomicLong(),
          new AtomicLong(),
          new AtomicLong());
    }

    DirtySpaceTracker(
        long fallbackSweepIntervalNanos,
        AtomicLong dirtyRelocateCount,
        AtomicLong fallbackSweepCount,
        AtomicLong fullScanAvoidedCount) {
      if (fallbackSweepIntervalNanos < 0L) {
        throw new IllegalArgumentException("fallbackSweepIntervalNanos must be >= 0");
      }
      this.fallbackSweepIntervalNanos = fallbackSweepIntervalNanos;
      this.dirtyRelocateCount = dirtyRelocateCount;
      this.fallbackSweepCount = fallbackSweepCount;
      this.fullScanAvoidedCount = fullScanAvoidedCount;
    }

    public long fallbackSweepIntervalNanos() {
      return fallbackSweepIntervalNanos;
    }

    public void markSpaceDirty(Session session) {
      if (session != null) {
        dirtyPeers.add(session);
      }
    }

    public void recordIndexedSpace(Session session, SpaceSignature signature) {
      if (session == null || signature == null) {
        return;
      }
      indexedSpaces.put(session, signature);
    }

    public SpaceSignature indexedSpace(Session session) {
      return session == null ? null : indexedSpaces.get(session);
    }

    public boolean hasSpaceDrifted(Session session, SpaceSignature currentSignature) {
      if (session == null || currentSignature == null) {
        return false;
      }
      SpaceSignature recorded = indexedSpaces.get(session);
      return recorded != null && !recorded.equals(currentSignature);
    }

    public List<Session> drainDirtyPeers() {
      fullScanAvoidedCount.incrementAndGet();
      if (dirtyPeers.isEmpty()) {
        return List.of();
      }
      List<Session> drained = new ArrayList<>();
      Iterator<Session> iterator = dirtyPeers.iterator();
      while (iterator.hasNext()) {
        Session peer = iterator.next();
        if (dirtyPeers.remove(peer)) {
          drained.add(peer);
        }
      }
      if (!drained.isEmpty()) {
        dirtyRelocateCount.addAndGet(drained.size());
      }
      return drained;
    }

    public boolean shouldRunFallbackDriftSweep(long nowNanos) {
      if (fallbackSweepIntervalNanos <= 0L) {
        fallbackSweepCount.incrementAndGet();
        return true;
      }
      while (true) {
        long last = lastFallbackSweepNanos.get();
        if (last != Long.MIN_VALUE && nowNanos - last < fallbackSweepIntervalNanos) {
          return false;
        }
        if (lastFallbackSweepNanos.compareAndSet(last, nowNanos)) {
          fallbackSweepCount.incrementAndGet();
          return true;
        }
      }
    }

    public void onColdSyncComplete(long nowNanos) {
      dirtyPeers.clear();
      lastFallbackSweepNanos.set(nowNanos);
    }

    public void forget(Session session) {
      if (session == null) {
        return;
      }
      dirtyPeers.remove(session);
      indexedSpaces.remove(session);
    }

    public int trackedSpaceCount() {
      return indexedSpaces.size();
    }

    public int pendingDirtyCount() {
      return dirtyPeers.size();
    }
  }

  public static final class WakeCooldownGate {
    private final long defaultCooldownNanos;
    private final ConcurrentHashMap<Session, Long> lastWakeNanos = new ConcurrentHashMap<>();
    private final AtomicLong wakeAllowedCount;
    private final AtomicLong wakeThrottledCount;

    public WakeCooldownGate(long defaultCooldownNanos) {
      this(defaultCooldownNanos, new AtomicLong(), new AtomicLong());
    }

    WakeCooldownGate(
        long defaultCooldownNanos,
        AtomicLong wakeAllowedCount,
        AtomicLong wakeThrottledCount) {
      if (defaultCooldownNanos < 0L) {
        throw new IllegalArgumentException("defaultCooldownNanos must be >= 0");
      }
      this.defaultCooldownNanos = defaultCooldownNanos;
      this.wakeAllowedCount = wakeAllowedCount;
      this.wakeThrottledCount = wakeThrottledCount;
    }

    public long defaultCooldownNanos() {
      return defaultCooldownNanos;
    }

    public boolean tryAcquireWake(Session session, long nowNanos) {
      return tryAcquireWake(session, nowNanos, defaultCooldownNanos);
    }

    public boolean tryAcquireWake(Session session, long nowNanos, long cooldownNanos) {
      if (session == null) {
        return false;
      }
      if (cooldownNanos <= 0L) {
        lastWakeNanos.put(session, nowNanos);
        wakeAllowedCount.incrementAndGet();
        return true;
      }
      boolean[] acquired = new boolean[1];
      lastWakeNanos.compute(
          session,
          (ignored, prev) -> {
            if (prev != null && nowNanos - prev < cooldownNanos) {
              return prev;
            }
            acquired[0] = true;
            return nowNanos;
          });
      if (acquired[0]) {
        wakeAllowedCount.incrementAndGet();
        return true;
      }
      wakeThrottledCount.incrementAndGet();
      return false;
    }

    public boolean shouldSkipPreFanoutChanged(boolean willPrepareFanout) {
      return willPrepareFanout;
    }

    public void forget(Session session) {
      if (session != null) {
        lastWakeNanos.remove(session);
      }
    }

    public int trackedWakeCount() {
      return lastWakeNanos.size();
    }
  }

  private final AtomicLong nullPosBlockedCount = new AtomicLong();
  private final AtomicLong dirtyRelocateCount = new AtomicLong();
  private final AtomicLong fallbackSweepCount = new AtomicLong();
  private final AtomicLong fullScanAvoidedCount = new AtomicLong();
  private final AtomicLong wakeAllowedCount = new AtomicLong();
  private final AtomicLong wakeThrottledCount = new AtomicLong();

  private final DirtySpaceTracker dirtySpaceTracker;
  private final WakeCooldownGate wakeCooldownGate;

  public L095_VillageStreamSafetyGuard() {
    this(DEFAULT_FALLBACK_SWEEP_INTERVAL_NANOS, DEFAULT_WAKE_COOLDOWN_NANOS);
  }

  public L095_VillageStreamSafetyGuard(
      long fallbackSweepIntervalNanos, long defaultWakeCooldownNanos) {
    this.dirtySpaceTracker =
        new DirtySpaceTracker(
            fallbackSweepIntervalNanos,
            dirtyRelocateCount,
            fallbackSweepCount,
            fullScanAvoidedCount);
    this.wakeCooldownGate =
        new WakeCooldownGate(
            defaultWakeCooldownNanos, wakeAllowedCount, wakeThrottledCount);
  }

  public DirtySpaceTracker dirtySpaceTracker() {
    return dirtySpaceTracker;
  }

  public WakeCooldownGate wakeCooldownGate() {
    return wakeCooldownGate;
  }

  public PeerIndexDecision evaluatePeerForIndex(Session session, double unitsPerMetre) {
    return evaluatePeerForIndex(
        session, unitsPerMetre, VillageMotionFields.DEFAULT_MAX_WORLD_COORD);
  }

  public PeerIndexDecision evaluatePeerForIndex(
      Session session, double unitsPerMetre, double maxWorldCoord) {
    if (session == null) {
      return skipDecision("null_session");
    }
    Object stageRoom = session.villageEntry() ? null : session.stageRoom();
    return evaluatePeerForIndex(
        session, session.scenePosition(), stageRoom, unitsPerMetre, maxWorldCoord);
  }

  public PeerIndexDecision evaluatePeerForIndex(
      Session session,
      float[] pos,
      Object stageRoom,
      double unitsPerMetre,
      double maxWorldCoord) {
    requirePositiveFinite(unitsPerMetre, "unitsPerMetre");
    requirePositiveFinite(maxWorldCoord, "maxWorldCoord");
    if (session == null) {
      return skipDecision("null_session");
    }
    if (!canBroadcast(session)) {
      return removeDecision("cannot_broadcast");
    }
    if (!session.villageEntry() && stageRoom == null) {
      return removeDecision("missing_stage_room");
    }
    if (pos == null) {
      nullPosBlockedCount.incrementAndGet();
      return removeDecision("null_position");
    }
    if (!isPositionWithinBounds(pos, maxWorldCoord)) {
      return removeDecision("invalid_position");
    }
    double mx = pos[0] / unitsPerMetre;
    double mz = pos[2] / unitsPerMetre;
    if (!Double.isFinite(mx) || !Double.isFinite(mz)) {
      return removeDecision("nonfinite_metric_coord");
    }
    SpaceSignature sig = SpaceSignature.fromSession(session, stageRoom);
    return new PeerIndexDecision(IndexAction.INDEX, mx, mz, sig, "ok");
  }

  public void markSpaceDirty(Session session) {
    dirtySpaceTracker.markSpaceDirty(session);
  }

  public void recordIndexedSpace(Session session, SpaceSignature signature) {
    dirtySpaceTracker.recordIndexedSpace(session, signature);
  }

  public List<Session> drainDirtyPeers() {
    return dirtySpaceTracker.drainDirtyPeers();
  }

  public boolean shouldRunFallbackDriftSweep(long nowNanos) {
    return dirtySpaceTracker.shouldRunFallbackDriftSweep(nowNanos);
  }

  public void onColdSyncComplete(long nowNanos) {
    dirtySpaceTracker.onColdSyncComplete(nowNanos);
  }

  public boolean tryAcquireWake(Session session, long nowNanos, long cooldownNanos) {
    return wakeCooldownGate.tryAcquireWake(session, nowNanos, cooldownNanos);
  }

  public boolean tryAcquireWake(Session session, long nowNanos) {
    return wakeCooldownGate.tryAcquireWake(session, nowNanos);
  }

  public boolean shouldSkipPreFanoutChanged(boolean willPrepareFanout) {
    return wakeCooldownGate.shouldSkipPreFanoutChanged(willPrepareFanout);
  }

  public void forget(Session session) {
    dirtySpaceTracker.forget(session);
    wakeCooldownGate.forget(session);
  }

  public GuardStats stats() {
    return new GuardStats(
        nullPosBlockedCount.get(),
        dirtyRelocateCount.get(),
        fallbackSweepCount.get(),
        fullScanAvoidedCount.get(),
        wakeAllowedCount.get(),
        wakeThrottledCount.get());
  }

  public static boolean canBroadcast(Session session) {
    if (session == null || session.stage() != Stage.GAME || !session.identityFrameSent()) {
      return false;
    }
    if (session.characterId() <= 0 || session.playerSerial() == 0) {
      return false;
    }
    String stage = session.currentStage();
    Channel channel = session.channel();
    return stage != null && !stage.isBlank() && channel != null && channel.isActive();
  }

  private static boolean isPositionWithinBounds(float[] pos, double maxWorldCoord) {
    if (maxWorldCoord == VillageMotionFields.DEFAULT_MAX_WORLD_COORD) {
      return VillageMotionFields.isWithinWorldBounds(pos);
    }
    return isValidPoint(pos, maxWorldCoord);
  }

  private static boolean isValidPoint(float[] pos, double maxWorldCoord) {
    return pos != null
        && pos.length == 3
        && Float.isFinite(pos[0])
        && Float.isFinite(pos[1])
        && Float.isFinite(pos[2])
        && Math.abs(pos[0]) <= maxWorldCoord
        && Math.abs(pos[1]) <= maxWorldCoord
        && Math.abs(pos[2]) <= maxWorldCoord;
  }

  private static PeerIndexDecision removeDecision(String reason) {
    return new PeerIndexDecision(IndexAction.REMOVE_AND_PENDING, Double.NaN, Double.NaN, null, reason);
  }

  private static PeerIndexDecision skipDecision(String reason) {
    return new PeerIndexDecision(IndexAction.SKIP_PENDING, Double.NaN, Double.NaN, null, reason);
  }

  private static void requirePositiveFinite(double value, String name) {
    if (!Double.isFinite(value) || value <= 0.0) {
      throw new IllegalArgumentException(name + " must be finite and > 0");
    }
  }
}
