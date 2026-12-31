// 【模块职责】基于服务端单调时钟维护每会话辅助坐标位移令牌桶，阻断 0ms 连发与超速率辅助坐标步进。
// 【上游入口与下游输出】供 VillageReturnSync.acceptAuxiliaryPosition 写入前接入；输出不可变 Decision 与 FairPlay Signal。
// 【线程模型与不变量】WeakHashMap 按会话隔离并同步锁保护，超额拒收绝不修改 session.scenePosition，断线/切图自动或显式清理防泄漏。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整速率或突发阈值后须与 VillageMotionFields 对齐，并复跑 build.py 与 L057_AuxiliaryOpcodeSteppingTest。

package org.jfzr.redteam.guards;

import java.util.Iterator;
import java.util.List;
import java.util.Objects;
import java.util.WeakHashMap;
import java.util.function.LongSupplier;
import org.jfzr.data.dao.StageLicenseDao;
import org.jfzr.fairplay.Signal;
import org.jfzr.net.aoi.VillageMotionFields;
import org.jfzr.protocol.LootPositionCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.RoleBusinessFrames;
import org.jfzr.session.Session;

/**
 * L057 辅助坐标单调时钟速率预算守卫胶囊。
 *
 * <p>针对 {@code VillageReturnSync.acceptAuxiliaryPosition} 仅校验单包步长（水平 <= 150、上升 <= 60）而缺少
 * 时间间隔与速率预算的缺陷（N01：0ms 内连发 20 包 {@code 0xF8A2} 推进至 {@code (2800, 0, 0)}），
 * 基于服务端单调时钟（{@code System.nanoTime()}）为每个会话维护水平/垂直令牌桶与 1 秒窗口位移硬顶。
 */
public final class L057_AuxiliaryStepBudgetGuard {
  public static final String ENABLED_PROP = "jfzr.l057.auxStepBudget.enabled";

  public static final double DEFAULT_MAX_HORIZ_RATE_UPS = 1280.0;
  public static final double DEFAULT_HORIZ_BURST_UNITS = 150.0;
  public static final double DEFAULT_MAX_CLIMB_RATE_UPS = 120.0;
  public static final double DEFAULT_CLIMB_BURST_UNITS = 60.0;
  public static final double DEFAULT_MAX_FALL_RATE_UPS = 450.0;
  public static final double DEFAULT_FALL_BURST_UNITS = 150.0;
  public static final double DEFAULT_WINDOW_MAX_HORIZ_UNITS = 1280.0;
  public static final long WINDOW_NANOS = 1_000_000_000L;
  public static final long DEFAULT_IDLE_TTL_NANOS = 30L * 60L * 1_000_000_000L;
  public static final int DEFAULT_MAX_SESSIONS = 10_000;

  private static final int WEIGHT_GEOMETRY = 85;
  private static final int WEIGHT_RATE_BURST = 75;
  private static final int WEIGHT_RATE_SEVERE = 100;
  private static final int SEVERE_REJECT_STREAK = 3;
  private static final double EPSILON = 1e-6;

  private static final L057_AuxiliaryStepBudgetGuard DEFAULT =
      new L057_AuxiliaryStepBudgetGuard(System::nanoTime);

  private final LongSupplier nanoClock;
  private final BudgetConfig config;
  private final WeakHashMap<Session, SessionBucket> buckets = new WeakHashMap<>();

  public record BudgetConfig(
      double maxHorizRateUps,
      double horizBurstUnits,
      double maxClimbRateUps,
      double climbBurstUnits,
      double maxFallRateUps,
      double fallBurstUnits,
      double windowMaxHorizUnits,
      long idleTtlNanos,
      int maxSessions) {
    public BudgetConfig {
      requirePositiveFinite(maxHorizRateUps, "maxHorizRateUps");
      requirePositiveFinite(horizBurstUnits, "horizBurstUnits");
      requirePositiveFinite(maxClimbRateUps, "maxClimbRateUps");
      requirePositiveFinite(climbBurstUnits, "climbBurstUnits");
      requirePositiveFinite(maxFallRateUps, "maxFallRateUps");
      requirePositiveFinite(fallBurstUnits, "fallBurstUnits");
      requirePositiveFinite(windowMaxHorizUnits, "windowMaxHorizUnits");
      if (idleTtlNanos <= 0L || maxSessions <= 0) {
        throw new IllegalArgumentException("invalid retention bounds");
      }
    }

    public static BudgetConfig standard() {
      return new BudgetConfig(
          DEFAULT_MAX_HORIZ_RATE_UPS,
          DEFAULT_HORIZ_BURST_UNITS,
          DEFAULT_MAX_CLIMB_RATE_UPS,
          DEFAULT_CLIMB_BURST_UNITS,
          DEFAULT_MAX_FALL_RATE_UPS,
          DEFAULT_FALL_BURST_UNITS,
          DEFAULT_WINDOW_MAX_HORIZ_UNITS,
          DEFAULT_IDLE_TTL_NANOS,
          DEFAULT_MAX_SESSIONS);
    }

    private static void requirePositiveFinite(double value, String name) {
      if (!Double.isFinite(value) || value <= 0.0) {
        throw new IllegalArgumentException("invalid " + name);
      }
    }
  }

  public record Decision(
      boolean allowed,
      String reason,
      Signal signal,
      double remainingHorizBudget,
      double windowHorizAccumulated) {}

  private static final class SessionBucket {
    int characterId;
    boolean villageEntry;
    String stage;
    String sector;
    RoleBusinessFrames.Scene sceneIdentity;
    long lastNanos;
    long windowStartNanos;
    double horizTokens;
    double climbTokens;
    double fallTokens;
    double windowHorizUsed;
    int rejectStreak;

    boolean matches(Session session) {
      return characterId == session.characterId()
          && villageEntry == session.villageEntry()
          && Objects.equals(stage, session.currentStage())
          && Objects.equals(sector, session.combatSector())
          && sceneIdentity == session.sceneIdentity();
    }

    void reset(Session session, BudgetConfig cfg, long nowNanos) {
      characterId = session.characterId();
      villageEntry = session.villageEntry();
      stage = session.currentStage();
      sector = session.combatSector();
      sceneIdentity = session.sceneIdentity();
      lastNanos = nowNanos;
      windowStartNanos = nowNanos;
      horizTokens = cfg.horizBurstUnits();
      climbTokens = cfg.climbBurstUnits();
      fallTokens = cfg.fallBurstUnits();
      windowHorizUsed = 0.0;
      rejectStreak = 0;
    }

    void refill(BudgetConfig cfg, long nowNanos) {
      long dtNanos = nowNanos - lastNanos;
      if (dtNanos > 0L) {
        double dtSec = dtNanos / 1_000_000_000.0;
        horizTokens = Math.min(cfg.horizBurstUnits(), horizTokens + dtSec * cfg.maxHorizRateUps());
        climbTokens = Math.min(cfg.climbBurstUnits(), climbTokens + dtSec * cfg.maxClimbRateUps());
        fallTokens = Math.min(cfg.fallBurstUnits(), fallTokens + dtSec * cfg.maxFallRateUps());
        lastNanos = nowNanos;
      }
      if (nowNanos - windowStartNanos >= WINDOW_NANOS) {
        windowStartNanos = nowNanos;
        windowHorizUsed = 0.0;
      }
    }
  }

  public L057_AuxiliaryStepBudgetGuard(LongSupplier nanoClock) {
    this(nanoClock, BudgetConfig.standard());
  }

  public L057_AuxiliaryStepBudgetGuard(LongSupplier nanoClock, BudgetConfig config) {
    this.nanoClock = Objects.requireNonNull(nanoClock, "nanoClock");
    this.config = Objects.requireNonNull(config, "config");
  }

  public static L057_AuxiliaryStepBudgetGuard defaultGuard() {
    return DEFAULT;
  }

  public static boolean isGuardEnabled() {
    return Boolean.parseBoolean(System.getProperty(ENABLED_PROP, "true"));
  }

  /**
   * 供 {@code VillageReturnSync.acceptAuxiliaryPosition} 在写回 {@code scenePosition} 前调用的单行门控入口。
   */
  public static boolean allowStep(
      Session session, int opcode, float[] anchor, LootPositionCodec.Position position) {
    if (!isGuardEnabled()) {
      return true;
    }
    return DEFAULT.evaluate(session, opcode, anchor, position).allowed();
  }

  public static void clearDefaultSession(Session session) {
    DEFAULT.clearSession(session);
  }

  public static void onDefaultSceneTransition(Session session) {
    DEFAULT.onSceneTransition(session);
  }

  public void clearSession(Session session) {
    if (session == null) {
      return;
    }
    synchronized (buckets) {
      buckets.remove(session);
    }
  }

  public void onSceneTransition(Session session) {
    clearSession(session);
  }

  public int trackedSessionCount() {
    synchronized (buckets) {
      return buckets.size();
    }
  }

  public Decision evaluate(
      Session session, int opcode, float[] anchor, LootPositionCodec.Position position) {
    if (session == null || position == null) {
      return geometryReject("NULL_INPUT", 0.0, 0.0);
    }
    return evaluateCoordinates(session, opcode, anchor, position.x(), position.y(), position.z());
  }

  public Decision evaluateCoordinates(
      Session session, int opcode, float[] anchor, float x, float y, float z) {
    if (session == null || anchor == null || anchor.length != 3) {
      return geometryReject("MISSING_ANCHOR", 0.0, 0.0);
    }
    if (!VillageMotionFields.isWithinWorldBounds(anchor)
        || !VillageMotionFields.isWithinWorldBounds(x, y, z)) {
      return geometryReject("OUT_OF_WORLD_BOUNDS", 0.0, VillageMotionFields.DEFAULT_MAX_WORLD_COORD);
    }
    double horiz = Math.hypot((double) x - anchor[0], (double) z - anchor[2]);
    double dy = (double) y - anchor[1];
    double climb = Math.max(0.0, dy);
    double fall = Math.max(0.0, -dy);
    if (!isWithinSingleStep(horiz, climb, fall)) {
      return geometryReject("SINGLE_STEP_EXCEEDED", horiz, config.horizBurstUnits());
    }
    return consumeBudget(session, opcode, horiz, climb, fall);
  }

  /**
   * 端到端解析辅助坐标报文并在预算放行时同步更新 {@code session.scenePosition} 与回城点。
   */
  public Decision applyAuxiliaryPacket(Session session, Packet packet) {
    if (session == null || packet == null || !LootPositionCodec.supports(packet.opcode())) {
      return geometryReject("UNSUPPORTED_PACKET", 0.0, 0.0);
    }
    List<LootPositionCodec.Position> entries;
    try {
      entries = LootPositionCodec.read(packet.opcode(), packet.body());
    } catch (IllegalArgumentException badWire) {
      return geometryReject("INVALID_WIRE_PAYLOAD", 0.0, 0.0);
    }
    Decision last = new Decision(true, "NO_MATCHING_SERIAL", Signal.OK, 0.0, 0.0);
    for (LootPositionCodec.Position pos : entries) {
      if (pos.serial() != session.playerSerial()) {
        continue;
      }
      last = evaluate(session, packet.opcode(), session.scenePosition(), pos);
      if (!last.allowed()) {
        return last;
      }
      commitAcceptedPosition(session, pos);
    }
    return last;
  }

  private boolean isWithinSingleStep(double horiz, double climb, double fall) {
    return Double.isFinite(horiz)
        && Double.isFinite(climb)
        && Double.isFinite(fall)
        && horiz <= config.horizBurstUnits() + EPSILON
        && climb <= config.climbBurstUnits() + EPSILON
        && fall <= config.fallBurstUnits() + EPSILON;
  }

  private Decision consumeBudget(
      Session session, int opcode, double horiz, double climb, double fall) {
    long nowNanos = nanoClock.getAsLong();
    synchronized (buckets) {
      evictIfNeededLocked(nowNanos);
      SessionBucket bucket = resolveBucketLocked(session, nowNanos);
      bucket.refill(config, nowNanos);

      if (horiz > bucket.horizTokens + EPSILON) {
        return rateReject(bucket, "HORIZ_BUDGET_EXCEEDED", horiz, bucket.horizTokens);
      }
      if (bucket.windowHorizUsed + horiz > config.windowMaxHorizUnits() + EPSILON) {
        return rateReject(
            bucket,
            "WINDOW_HORIZ_CAP_EXCEEDED",
            bucket.windowHorizUsed + horiz,
            config.windowMaxHorizUnits());
      }
      if (climb > bucket.climbTokens + EPSILON) {
        return rateReject(bucket, "CLIMB_BUDGET_EXCEEDED", climb, bucket.climbTokens);
      }
      if (fall > bucket.fallTokens + EPSILON) {
        return rateReject(bucket, "FALL_BUDGET_EXCEEDED", fall, bucket.fallTokens);
      }

      bucket.horizTokens = Math.max(0.0, bucket.horizTokens - horiz);
      bucket.climbTokens = Math.max(0.0, bucket.climbTokens - climb);
      bucket.fallTokens = Math.max(0.0, bucket.fallTokens - fall);
      bucket.windowHorizUsed += horiz;
      bucket.rejectStreak = 0;
      return new Decision(
          true,
          "ALLOWED_0x" + Integer.toHexString(opcode),
          Signal.OK,
          bucket.horizTokens,
          bucket.windowHorizUsed);
    }
  }

  private SessionBucket resolveBucketLocked(Session session, long nowNanos) {
    SessionBucket bucket = buckets.get(session);
    if (bucket == null) {
      bucket = new SessionBucket();
      bucket.reset(session, config, nowNanos);
      buckets.put(session, bucket);
      return bucket;
    }
    if (!bucket.matches(session)) {
      bucket.reset(session, config, nowNanos);
    }
    return bucket;
  }

  private void evictIfNeededLocked(long nowNanos) {
    if (buckets.size() < config.maxSessions()) {
      return;
    }
    Iterator<SessionBucket> it = buckets.values().iterator();
    while (it.hasNext()) {
      SessionBucket candidate = it.next();
      if (nowNanos - candidate.lastNanos > config.idleTtlNanos()) {
        it.remove();
      }
    }
    if (buckets.size() >= config.maxSessions()) {
      evictOldestLocked();
    }
  }

  private void evictOldestLocked() {
    Session oldestKey = null;
    long oldestNanos = Long.MAX_VALUE;
    for (var entry : buckets.entrySet()) {
      if (entry.getValue().lastNanos < oldestNanos) {
        oldestNanos = entry.getValue().lastNanos;
        oldestKey = entry.getKey();
      }
    }
    if (oldestKey != null) {
      buckets.remove(oldestKey);
    }
  }

  private Decision rateReject(
      SessionBucket bucket, String reason, double observed, double allowed) {
    bucket.rejectStreak++;
    boolean severe = bucket.rejectStreak >= SEVERE_REJECT_STREAK;
    int weight = severe ? WEIGHT_RATE_SEVERE : WEIGHT_RATE_BURST;
    Signal signal = new Signal(Signal.Kind.RATE, weight, observed, Math.max(0.0, allowed), severe);
    return new Decision(false, reason, signal, bucket.horizTokens, bucket.windowHorizUsed);
  }

  private static Decision geometryReject(String reason, double observed, double allowed) {
    double safeObserved = Double.isFinite(observed) ? observed : 0.0;
    double safeAllowed = Double.isFinite(allowed) ? allowed : 0.0;
    Signal signal = new Signal(Signal.Kind.GEOMETRY, WEIGHT_GEOMETRY, safeObserved, safeAllowed, false);
    return new Decision(false, reason, signal, 0.0, 0.0);
  }

  private static void commitAcceptedPosition(Session session, LootPositionCodec.Position position) {
    if (session.characterId() > 0
        && session.currentStage() != null
        && session.combatSector() != null) {
      session.recordVillagePosition(
          new StageLicenseDao.ReturnPoint(
              (long) session.characterId(),
              session.currentStage(),
              session.combatSector(),
              position.x(),
              position.y(),
              position.z()));
    }
    session.scenePosition(position.vector());
  }
}
