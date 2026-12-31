// 【模块职责】封装 P12 战斗上行 OP_DETACH_*、OP_PROJ_BOUND 与 OP_ADD_FLOOR/OP_CHANGE_FLOOR 的权威守卫胶囊。
// 【上游入口与下游输出】供 P12CombatReports 战斗分发与 BuffTickScheduler 广播收敛单行调用，输出结构化拦截裁决与审计指标。
// 【线程模型与不变量】并发容器加细粒度会话锁保证线程安全；提供 clearSession 显式回收入口，单会话投射物恒定 O(1) 有界且禁止跨玩家驱逐地板。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改阈值或策略后须运行 python3 server-source/build.py 与 L058_P12CombatUplinkAbuseTest 全量验证。

package org.jfzr.redteam.guards;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import org.jfzr.combat.BuffTickScheduler;
import org.jfzr.combat.BuffTickScheduler.BuffSnapshot;
import org.jfzr.combat.BuffTickScheduler.BuffSpec;
import org.jfzr.combat.BuffTickScheduler.FloorEffect;
import org.jfzr.feature.CombatReportValues;
import org.jfzr.feature.P12CombatReports;
import org.jfzr.feature.P12CombatReports.ActorReportState;
import org.jfzr.protocol.PacketReader;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.session.Stage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** L058 authoritative guard capsule for P12 combat uplinks (detach, projectile bound, floor). */
public final class L058_P12CombatUplinkGuard {
  private static final Logger log = LoggerFactory.getLogger(L058_P12CombatUplinkGuard.class);

  public static final int MAX_ACTIVE_PROJECTILES_PER_SESSION = 256;
  public static final long DEFAULT_PROJECTILE_TTL_MS = 30_000L;
  public static final int MAX_PROJ_OPS_PER_WINDOW = 512;
  public static final long PROJ_RATE_WINDOW_MS = 1_000L;
  public static final int MAX_DETACH_OPS_PER_WINDOW = 10;
  public static final long DETACH_RATE_WINDOW_MS = 1_000L;
  public static final int MAX_ACTIVE_FLOORS_PER_PLAYER =
      P12CombatReports.MAX_ACTIVE_FLOORS_PER_PLAYER;
  public static final int GLOBAL_FLOOR_HARD_CAP = 4096;
  public static final float MAX_FLOOR_DURATION_SEC = 600.0F;
  public static final float MAX_FLOOR_HORIZONTAL_RANGE = 800.0F;
  public static final float MAX_FLOOR_VERTICAL_DELTA = 300.0F;
  public static final int MAX_FLOOR_INFO_ID_LENGTH = 128;
  public static final int MAX_BUFF_TOKEN_LENGTH = 128;

  private static final int MAX_BATCH_ENTRIES = 256;
  private static final Pattern FLOOR_INFO_ID_PATTERN = Pattern.compile("[A-Za-z0-9_./:-]{1,128}");
  private static final Set<String> CANCELABLE_CATS =
      Set.of("BUFF_SELF_TOGGLE", "AURA_TOGGLE", "SELF_BUFF");
  private static final Set<String> DEBUFF_HINTS =
      Set.of("DEBUFF", "CURSE", "CC", "STUN", "SLOW", "DOT", "POISON", "BLEED", "BOSS_DEBUFF");

  public enum BroadcastScope { NONE, ROOM_AOI }

  public enum RejectReason {
    NONE, INVALID_INPUT, OWNERSHIP_MISMATCH, ACTOR_DEAD, DEBUFF_PROTECTED,
    GLOBAL_BUFF_PROTECTED, NON_CANCELABLE_BUFF, BUFF_NOT_FOUND, RATE_LIMITED,
    INVALID_PROJECTILE_SERIAL, FLOOR_QUOTA_EXCEEDED, GLOBAL_FLOOR_CAP_REACHED,
    FLOOR_OUT_OF_RANGE, INVALID_FLOOR_COORDS, INVALID_FLOOR_DURATION,
    INVALID_FLOOR_INFO_ID, FLOOR_NOT_FOUND
  }

  public record BuffPolicy(boolean debuff, boolean global, boolean clientCancelable) {}

  public record DetachGuardResult(
      boolean allowed, int removedCount, int blockedCount,
      BroadcastScope broadcastScope, RejectReason reason) {}

  public record ProjectileTrackResult(
      int acceptedCount, int rejectedCount, int evictedCount,
      int expiredCount, int activeCount, boolean rateLimited) {}

  public record FloorGuardResult(boolean allowed, int ownerFloorCount, RejectReason reason) {}

  public record AuditMetrics(
      long detachRejected, long detachRateLimited, long projSerialRejected,
      long projEvicted, long projExpired, long projRateLimited, long floorRejected) {}

  private static final class RateWindow {
    long windowStartMs;
    int count;

    synchronized boolean tryAcquire(long nowMs, long windowMs, int maxOps) {
      if (count == 0 || nowMs - windowStartMs >= windowMs || nowMs < windowStartMs) {
        windowStartMs = nowMs;
        count = 1;
        return true;
      }
      if (count >= maxOps) {
        return false;
      }
      count++;
      return true;
    }
  }

  private static final class ProjectileTracker {
    final LinkedHashMap<Integer, Long> entries = new LinkedHashMap<>(64, 0.75F, true);
    final RateWindow rateWindow = new RateWindow();

    synchronized ProjectileTrackResult applyBatch(
        int[] serials, boolean add, long nowMs, int maxCapacity, long ttlMs) {
      int expired = pruneExpired(nowMs, ttlMs);
      int accepted = 0;
      int rejected = 0;
      int evicted = 0;
      boolean limited = false;
      for (int serial : serials) {
        if (serial <= 0) {
          rejected++;
          continue;
        }
        if (add && !rateWindow.tryAcquire(nowMs, PROJ_RATE_WINDOW_MS, MAX_PROJ_OPS_PER_WINDOW)) {
          rejected++;
          limited = true;
          continue;
        }
        if (add) {
          evicted += putBounded(serial, nowMs, maxCapacity);
        } else {
          entries.remove(serial);
        }
        accepted++;
      }
      return new ProjectileTrackResult(accepted, rejected, evicted, expired, entries.size(), limited);
    }

    synchronized List<Integer> snapshot(long nowMs, long ttlMs) {
      pruneExpired(nowMs, ttlMs);
      return List.copyOf(entries.keySet());
    }

    synchronized int size(long nowMs, long ttlMs) {
      pruneExpired(nowMs, ttlMs);
      return entries.size();
    }

    private int putBounded(int serial, long nowMs, int maxCapacity) {
      int evicted = 0;
      if (!entries.containsKey(serial) && entries.size() >= maxCapacity) {
        Iterator<Integer> oldest = entries.keySet().iterator();
        oldest.next();
        oldest.remove();
        evicted = 1;
      }
      entries.put(serial, nowMs);
      return evicted;
    }

    private int pruneExpired(long nowMs, long ttlMs) {
      int removed = 0;
      Iterator<Map.Entry<Integer, Long>> it = entries.entrySet().iterator();
      while (it.hasNext()) {
        if (nowMs - it.next().getValue() >= ttlMs) {
          it.remove();
          removed++;
        }
      }
      return removed;
    }
  }

  private static final ConcurrentHashMap<String, BuffPolicy> BUFF_POLICIES = new ConcurrentHashMap<>();
  private static final ConcurrentHashMap<Integer, RateWindow> DETACH_RATES = new ConcurrentHashMap<>();
  private static final ConcurrentHashMap<String, ProjectileTracker> PROJ_TRACKERS =
      new ConcurrentHashMap<>();
  private static final AtomicLong DETACH_REJECTED = new AtomicLong();
  private static final AtomicLong DETACH_RATE_LIMITED = new AtomicLong();
  private static final AtomicLong PROJ_SERIAL_REJECTED = new AtomicLong();
  private static final AtomicLong PROJ_EVICTED = new AtomicLong();
  private static final AtomicLong PROJ_EXPIRED = new AtomicLong();
  private static final AtomicLong PROJ_RATE_LIMITED = new AtomicLong();
  private static final AtomicLong FLOOR_REJECTED = new AtomicLong();

  private L058_P12CombatUplinkGuard() {}

  public static void registerBuffPolicy(
      String buffId, boolean debuff, boolean global, boolean clientCancelable) {
    if (isValidToken(buffId, MAX_BUFF_TOKEN_LENGTH)) {
      BUFF_POLICIES.put(
          normalize(buffId), new BuffPolicy(debuff, global, clientCancelable && !debuff && !global));
    }
  }

  public static void registerBuffSpec(BuffSpec spec, boolean clientCancelable) {
    if (spec != null && isValidToken(spec.buffId(), MAX_BUFF_TOKEN_LENGTH)) {
      registerBuffPolicy(spec.buffId(), isDebuffSpec(spec), spec.global(), clientCancelable);
    }
  }

  public static void registerBuffSpec(BuffSpec spec) {
    if (spec != null) {
      registerBuffSpec(spec, !isDebuffSpec(spec) && !spec.global() && isCancelableCat(spec.category()));
    }
  }

  public static DetachGuardResult guardedDetachAll(
      Session session, ActorReportState state, BuffTickScheduler scheduler,
      int targetSerial, boolean clientRequestedGlobal, long nowMs) {
    RejectReason pre = checkDetachPreconditions(session, state, scheduler, targetSerial, nowMs);
    if (pre != RejectReason.NONE) {
      return rejectDetach(pre, 0);
    }
    RejectReason fallback = clientRequestedGlobal ? RejectReason.GLOBAL_BUFF_PROTECTED : RejectReason.NONE;
    return detachFiltered(scheduler, targetSerial, snap -> true, nowMs, fallback);
  }

  public static DetachGuardResult guardedDetachById(
      Session session, ActorReportState state, BuffTickScheduler scheduler,
      int targetSerial, String buffId, int count, long nowMs) {
    RejectReason pre = checkDetachPreconditions(session, state, scheduler, targetSerial, nowMs);
    if (pre != RejectReason.NONE) {
      return rejectDetach(pre, 0);
    }
    if (!isValidToken(buffId, MAX_BUFF_TOKEN_LENGTH) || count <= 0) {
      return rejectDetach(RejectReason.INVALID_INPUT, 0);
    }
    return detachSingle(scheduler, targetSerial, nowMs, s -> buffId.equalsIgnoreCase(s.buffId()), count);
  }

  public static DetachGuardResult guardedDetachBySerial(
      Session session, ActorReportState state, BuffTickScheduler scheduler,
      int targetSerial, int buffSerial, long nowMs) {
    RejectReason pre = checkDetachPreconditions(session, state, scheduler, targetSerial, nowMs);
    if (pre != RejectReason.NONE) {
      return rejectDetach(pre, 0);
    }
    if (buffSerial <= 0) {
      return rejectDetach(RejectReason.INVALID_INPUT, 0);
    }
    return detachSingle(scheduler, targetSerial, nowMs, s -> s.buffSerial() == buffSerial, 0);
  }

  public static DetachGuardResult guardedDetachByCategory(
      Session session, ActorReportState state, BuffTickScheduler scheduler,
      int targetSerial, String category, long nowMs) {
    RejectReason pre = checkDetachPreconditions(session, state, scheduler, targetSerial, nowMs);
    if (pre != RejectReason.NONE) {
      return rejectDetach(pre, 0);
    }
    if (!isValidToken(category, MAX_BUFF_TOKEN_LENGTH)) {
      return rejectDetach(RejectReason.INVALID_INPUT, 0);
    }
    return detachFiltered(
        scheduler, targetSerial, snap -> category.equalsIgnoreCase(snap.category()),
        nowMs, RejectReason.BUFF_NOT_FOUND);
  }

  public static List<Session> resolveRoomBroadcastTargets(Session source, SessionManager manager) {
    if (source == null || manager == null) {
      return List.of();
    }
    List<Session> recipients = new ArrayList<>();
    for (Session candidate : manager.byStage(Stage.GAME)) {
      if (isSameRoomOrSelf(source, candidate)) {
        recipients.add(candidate);
      }
    }
    return List.copyOf(recipients);
  }

  public static ProjectileTrackResult trackProjectileSerials(
      String sessionKey, byte[] body, ActorReportState state, boolean add, long nowMs) {
    if (sessionKey == null || sessionKey.isBlank() || body == null || body.length < 8) {
      return new ProjectileTrackResult(0, 0, 0, 0, 0, false);
    }
    PacketReader reader = new PacketReader(body);
    reader.u32();
    int available = Math.min((int) Math.min(MAX_BATCH_ENTRIES, reader.u32()), reader.remaining() / 4);
    int[] serials = new int[available];
    for (int i = 0; i < available; i++) {
      serials[i] = (int) reader.u32();
    }
    ProjectileTrackResult res = trackProjectileBatch(
        sessionKey, serials, add, nowMs, MAX_ACTIVE_PROJECTILES_PER_SESSION,
        DEFAULT_PROJECTILE_TTL_MS);
    if (state != null) {
      state.activeProjectiles.clear();
      state.activeProjectiles.addAll(activeProjectiles(sessionKey, nowMs, DEFAULT_PROJECTILE_TTL_MS));
    }
    return res;
  }

  public static ProjectileTrackResult trackProjectileBatch(
      String sessionKey, int[] serials, boolean add, long nowMs, int maxCapacity, long ttlMs) {
    if (sessionKey == null || sessionKey.isBlank() || serials == null) {
      return new ProjectileTrackResult(0, 0, 0, 0, 0, false);
    }
    ProjectileTracker tracker =
        PROJ_TRACKERS.computeIfAbsent(sessionKey, ignored -> new ProjectileTracker());
    ProjectileTrackResult res =
        tracker.applyBatch(serials, add, nowMs, Math.max(1, maxCapacity), Math.max(1L, ttlMs));
    PROJ_SERIAL_REJECTED.addAndGet(res.rejectedCount());
    PROJ_EVICTED.addAndGet(res.evictedCount());
    PROJ_EXPIRED.addAndGet(res.expiredCount());
    if (res.rateLimited()) {
      PROJ_RATE_LIMITED.incrementAndGet();
    }
    return res;
  }

  public static List<Integer> activeProjectiles(String sessionKey, long nowMs, long ttlMs) {
    ProjectileTracker tracker = sessionKey == null ? null : PROJ_TRACKERS.get(sessionKey);
    return tracker == null ? List.of() : tracker.snapshot(nowMs, Math.max(1L, ttlMs));
  }

  public static int activeProjectileCount(String sessionKey, long nowMs, long ttlMs) {
    ProjectileTracker tracker = sessionKey == null ? null : PROJ_TRACKERS.get(sessionKey);
    return tracker == null ? 0 : tracker.size(nowMs, Math.max(1L, ttlMs));
  }

  public static FloorGuardResult guardedAddFloor(
      Session session, ActorReportState state, BuffTickScheduler scheduler,
      int creator, int floorSerial, String infoId, float[] pos, float[] dir,
      float durationSec, long nowMs) {
    RejectReason base = checkFloorCommon(session, state, scheduler, creator, floorSerial, pos, dir);
    if (base != RejectReason.NONE) {
      return rejectFloor(base, 0);
    }
    if (!isValidFloorInfoId(infoId)) {
      return rejectFloor(RejectReason.INVALID_FLOOR_INFO_ID, 0);
    }
    if (!Float.isFinite(durationSec) || durationSec <= 0.0F || durationSec > MAX_FLOOR_DURATION_SEC) {
      return rejectFloor(RejectReason.INVALID_FLOOR_DURATION, 0);
    }
    List<FloorEffect> allFloors = scheduler.activeFloors(nowMs);
    int ownerCount = 0;
    boolean exists = false;
    for (FloorEffect f : allFloors) {
      if (f.ownerSerial() == creator) {
        ownerCount++;
        exists = exists || f.floorSerial() == floorSerial;
      }
    }
    if (!exists && ownerCount >= MAX_ACTIVE_FLOORS_PER_PLAYER) {
      return rejectFloor(RejectReason.FLOOR_QUOTA_EXCEEDED, ownerCount);
    }
    if (!exists && allFloors.size() >= GLOBAL_FLOOR_HARD_CAP) {
      return rejectFloor(RejectReason.GLOBAL_FLOOR_CAP_REACHED, ownerCount);
    }
    long durMs = Math.max(1L, Math.round(durationSec * 1000.0D));
    long endMs = nowMs > Long.MAX_VALUE - durMs ? Long.MAX_VALUE - 1L : nowMs + durMs;
    boolean added = scheduler.tryAddFloor(new FloorEffect(
        creator, floorSerial, infoId, pos[0], pos[1], pos[2], dir[0], dir[1], dir[2], endMs, true));
    if (!added) {
      return rejectFloor(RejectReason.INVALID_INPUT, ownerCount);
    }
    return new FloorGuardResult(true, exists ? ownerCount : ownerCount + 1, RejectReason.NONE);
  }

  public static FloorGuardResult guardedChangeFloor(
      Session session, ActorReportState state, BuffTickScheduler scheduler,
      int creator, int floorSerial, float[] pos, float[] dir, long nowMs) {
    RejectReason base = checkFloorCommon(session, state, scheduler, creator, floorSerial, pos, dir);
    if (base != RejectReason.NONE) {
      return rejectFloor(base, 0);
    }
    if (!scheduler.updateFloor(creator, floorSerial, pos[0], pos[1], pos[2], dir[0], dir[1], dir[2])) {
      return rejectFloor(RejectReason.FLOOR_NOT_FOUND, 0);
    }
    int count = (int) scheduler.activeFloors(nowMs).stream()
        .filter(f -> f.ownerSerial() == creator).count();
    return new FloorGuardResult(true, count, RejectReason.NONE);
  }

  public static void clearSession(String sessionKey) {
    if (sessionKey != null && !sessionKey.isBlank()) {
      PROJ_TRACKERS.remove(sessionKey);
    }
  }

  public static void clearSession(int actorSerial) {
    if (actorSerial > 0) {
      DETACH_RATES.remove(actorSerial);
    }
  }

  public static void clearSession(Session session) {
    if (session != null) {
      clearSession(session.id());
      clearSession(session.playerSerial());
    }
  }

  public static AuditMetrics metricsSnapshot() {
    return new AuditMetrics(
        DETACH_REJECTED.get(), DETACH_RATE_LIMITED.get(), PROJ_SERIAL_REJECTED.get(),
        PROJ_EVICTED.get(), PROJ_EXPIRED.get(), PROJ_RATE_LIMITED.get(), FLOOR_REJECTED.get());
  }

  public static void resetForTests() {
    BUFF_POLICIES.clear();
    DETACH_RATES.clear();
    PROJ_TRACKERS.clear();
    DETACH_REJECTED.set(0L);
    DETACH_RATE_LIMITED.set(0L);
    PROJ_SERIAL_REJECTED.set(0L);
    PROJ_EVICTED.set(0L);
    PROJ_EXPIRED.set(0L);
    PROJ_RATE_LIMITED.set(0L);
    FLOOR_REJECTED.set(0L);
  }

  public static boolean isValidFloorInfoId(String infoId) {
    return infoId != null && FLOOR_INFO_ID_PATTERN.matcher(infoId).matches();
  }

  private static DetachGuardResult detachSingle(
      BuffTickScheduler scheduler, int targetSerial, long nowMs,
      Predicate<BuffSnapshot> matcher, int countById) {
    BuffSnapshot match = null;
    for (BuffSnapshot snap : scheduler.activeBuffs(targetSerial, nowMs)) {
      if (matcher.test(snap)) {
        match = snap;
        break;
      }
    }
    if (match == null) {
      return rejectDetach(RejectReason.BUFF_NOT_FOUND, 0);
    }
    RejectReason buffCheck = checkBuffDetachable(match);
    if (buffCheck != RejectReason.NONE) {
      return rejectDetach(buffCheck, 1);
    }
    int removed = countById > 0
        ? scheduler.detachById(targetSerial, match.buffId(), countById, nowMs)
        : (scheduler.detachBySerial(targetSerial, match.buffSerial(), nowMs) ? 1 : 0);
    if (removed <= 0) {
      return rejectDetach(RejectReason.BUFF_NOT_FOUND, 0);
    }
    return new DetachGuardResult(true, removed, 0, BroadcastScope.ROOM_AOI, RejectReason.NONE);
  }

  private static DetachGuardResult detachFiltered(
      BuffTickScheduler scheduler, int targetSerial,
      Predicate<BuffSnapshot> selector, long nowMs, RejectReason emptyReason) {
    int removed = 0;
    int blocked = 0;
    RejectReason firstBlock = RejectReason.NONE;
    for (BuffSnapshot snap : scheduler.activeBuffs(targetSerial, nowMs)) {
      if (!selector.test(snap)) {
        continue;
      }
      RejectReason check = checkBuffDetachable(snap);
      if (check != RejectReason.NONE) {
        blocked++;
        firstBlock = firstBlock == RejectReason.NONE ? check : firstBlock;
        continue;
      }
      if (scheduler.detachBySerial(targetSerial, snap.buffSerial(), nowMs)) {
        removed++;
      }
    }
    if (removed == 0 && (blocked > 0 || emptyReason != RejectReason.NONE)) {
      return rejectDetach(firstBlock != RejectReason.NONE ? firstBlock : emptyReason, blocked);
    }
    return new DetachGuardResult(true, removed, blocked, BroadcastScope.ROOM_AOI, RejectReason.NONE);
  }

  private static RejectReason checkDetachPreconditions(
      Session session, ActorReportState state, BuffTickScheduler scheduler,
      int targetSerial, long nowMs) {
    if (session == null || scheduler == null || targetSerial <= 0
        || session.playerSerial() != targetSerial) {
      return RejectReason.OWNERSHIP_MISMATCH;
    }
    if (!isActorAlive(session, state)) {
      return RejectReason.ACTOR_DEAD;
    }
    RateWindow rate = DETACH_RATES.computeIfAbsent(targetSerial, ignored -> new RateWindow());
    if (!rate.tryAcquire(nowMs, DETACH_RATE_WINDOW_MS, MAX_DETACH_OPS_PER_WINDOW)) {
      DETACH_RATE_LIMITED.incrementAndGet();
      return RejectReason.RATE_LIMITED;
    }
    return RejectReason.NONE;
  }

  private static RejectReason checkBuffDetachable(BuffSnapshot snap) {
    BuffPolicy policy = BUFF_POLICIES.get(normalize(snap.buffId()));
    if (policy != null) {
      if (policy.global()) {
        return RejectReason.GLOBAL_BUFF_PROTECTED;
      }
      if (policy.debuff()) {
        return RejectReason.DEBUFF_PROTECTED;
      }
      return policy.clientCancelable() ? RejectReason.NONE : RejectReason.NON_CANCELABLE_BUFF;
    }
    if (isDebuffCategory(snap.category())) {
      return RejectReason.DEBUFF_PROTECTED;
    }
    return isCancelableCat(snap.category()) ? RejectReason.NONE : RejectReason.NON_CANCELABLE_BUFF;
  }

  private static RejectReason checkFloorCommon(
      Session session, ActorReportState state, BuffTickScheduler scheduler,
      int creator, int floorSerial, float[] pos, float[] dir) {
    if (session == null || scheduler == null || creator <= 0 || session.playerSerial() != creator) {
      return RejectReason.OWNERSHIP_MISMATCH;
    }
    if (!isActorAlive(session, state)) {
      return RejectReason.ACTOR_DEAD;
    }
    if (floorSerial <= 0) {
      return RejectReason.INVALID_INPUT;
    }
    float[] origin = session.scenePosition();
    if (!CombatReportValues.isFiniteVec3(pos) || !CombatReportValues.isFiniteVec3(dir)
        || !CombatReportValues.isFiniteVec3(origin)) {
      return RejectReason.INVALID_FLOOR_COORDS;
    }
    double horiz = Math.hypot((double) pos[0] - origin[0], (double) pos[2] - origin[2]);
    double vert = Math.abs((double) pos[1] - origin[1]);
    if (horiz > MAX_FLOOR_HORIZONTAL_RANGE || vert > MAX_FLOOR_VERTICAL_DELTA) {
      return RejectReason.FLOOR_OUT_OF_RANGE;
    }
    return RejectReason.NONE;
  }

  private static boolean isActorAlive(Session session, ActorReportState state) {
    if (state != null && state.dead) {
      return false;
    }
    double hp = session.combatPlayerHp();
    return hp < 0.0 || hp > 0.0;
  }

  private static boolean isSameRoomOrSelf(Session source, Session candidate) {
    if (candidate == source) {
      return true;
    }
    if (source.stageRoom() != null && candidate.stageRoom() != null
        && source.stageInstanceId() > 0L
        && source.stageInstanceId() == candidate.stageInstanceId()) {
      return true;
    }
    String runId = source.dungeonRunId();
    return runId != null && !runId.isBlank() && Objects.equals(runId, candidate.dungeonRunId());
  }

  private static DetachGuardResult rejectDetach(RejectReason reason, int blockedCount) {
    DETACH_REJECTED.incrementAndGet();
    log.debug("[L058] Rejected OP_DETACH_* reason={} blocked={}", reason, blockedCount);
    return new DetachGuardResult(false, 0, blockedCount, BroadcastScope.NONE, reason);
  }

  private static FloorGuardResult rejectFloor(RejectReason reason, int ownerCount) {
    FLOOR_REJECTED.incrementAndGet();
    log.debug("[L058] Rejected OP_FLOOR_* reason={} ownerCount={}", reason, ownerCount);
    return new FloorGuardResult(false, ownerCount, reason);
  }

  private static boolean isDebuffSpec(BuffSpec spec) {
    return spec.dotPerStack() > 0.0 || isDebuffCategory(spec.category())
        || spec.statDeltas().values().stream().anyMatch(v -> v < 0.0);
  }

  private static boolean isDebuffCategory(String category) {
    if (category == null || category.isBlank()) {
      return false;
    }
    String upper = category.trim().toUpperCase(Locale.ROOT);
    return DEBUFF_HINTS.stream().anyMatch(upper::contains);
  }

  private static boolean isCancelableCat(String category) {
    return category != null && CANCELABLE_CATS.contains(category.trim().toUpperCase(Locale.ROOT));
  }

  private static boolean isValidToken(String value, int maxLen) {
    return value != null && !value.isBlank() && value.length() <= maxLen
        && value.chars().noneMatch(Character::isISOControl);
  }

  private static String normalize(String value) {
    return value == null ? "" : value.trim().toLowerCase(Locale.ROOT);
  }
}
