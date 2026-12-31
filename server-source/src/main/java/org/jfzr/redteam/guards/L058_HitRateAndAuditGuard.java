// 【模块职责】拦截 0xA6B8 多目标全图并发打击，并将受击掉包免伤审计结果闭环转换为 FairPlay 风险信号与裁决。
// 【上游入口与下游输出】供 CombatActionRouter.filterProjectileHitRate 与 auditProjectileHit 单行接线；复用 HitFeedbackValidator 与 FairPlayEnforcementEngine 输出裁决。
// 【线程模型与不变量】按 Session WeakHashMap 隔离并同步窗口与无敌帧状态；不改变单目标 100ms claimPair 节奏，不修改存量类或数据库。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整技能簇直径或无敌帧宽限上限后，须重跑 L058_CombatHitSpoofFuzzTest。

package org.jfzr.redteam.guards;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import org.jfzr.combat.HitFeedbackValidator;
import org.jfzr.fairplay.FairPlayEnforcementEngine;
import org.jfzr.fairplay.Signal;
import org.jfzr.handler.CombatActionRouter;
import org.jfzr.physics.Vec;
import org.jfzr.protocol.StageCombatState;
import org.jfzr.session.Session;

/**
 * L058 defense capsule closing VULN-3 (single-frame full-map multi-target 0xA6B8 burst) and
 * bridging incoming-hit drop audit alerts into FairPlayEnforcementEngine with bounded i-frame grace.
 */
public final class L058_HitRateAndAuditGuard {
  public static final int PROJECTILE_HIT_MAGIC = 960267203;
  private static final int HEADER_BYTES = 8;
  private static final int ENTRY_BYTES = 109;
  private static final int TAIL_BYTES = 3;
  public static final long WINDOW_NANOS = HitFeedbackValidator.BASIC_MIN_INTERVAL_NANOS;
  public static final int MAX_GRACE_WINDOWS = 4;
  public static final long GRACE_TTL_MS = 10_000L;

  public enum AttackProfile {
    BASIC_MELEE(6, 8, 5.0),
    SKILL_AOE(16, 20, 12.0),
    AWAKENING_ULTIMATE(24, 28, 18.0);

    private final int maxTargetsPerPacket;
    private final int maxTargetsPerWindow;
    private final double maxClusterDiameter;

    AttackProfile(int maxTargetsPerPacket, int maxTargetsPerWindow, double maxClusterDiameter) {
      this.maxTargetsPerPacket = maxTargetsPerPacket;
      this.maxTargetsPerWindow = maxTargetsPerWindow;
      this.maxClusterDiameter = maxClusterDiameter;
    }

    public int maxTargetsPerPacket() { return maxTargetsPerPacket; }
    public int maxTargetsPerWindow() { return maxTargetsPerWindow; }
    public double maxClusterDiameter() { return maxClusterDiameter; }
  }

  public record HitFilterResult(
      byte[] filteredBody,
      boolean intercepted,
      int originalHits,
      int keptHits,
      double clusterDiameter,
      Signal signal,
      String reason) {
    public static HitFilterResult passThrough(byte[] body, int hits, double diameter) {
      return new HitFilterResult(body, false, hits, hits, diameter, Signal.OK, "OK");
    }
  }

  public record AuditEnforcementResult(
      Signal signal,
      FairPlayEnforcementEngine.Decision decision,
      long effectiveUnreportedWindows,
      int appliedGraceWindows,
      boolean blockOutgoingDamage) {
    public static final AuditEnforcementResult OK =
        new AuditEnforcementResult(Signal.OK, null, 0L, 0, false);
  }

  private record WindowHit(int targetSerial, long atNanos) {}

  private static final class SessionGuardState {
    final HitFeedbackValidator pairValidator = new HitFeedbackValidator();
    final ArrayDeque<WindowHit> recentOutgoing = new ArrayDeque<>();
    final ArrayDeque<Long> graceTimestampsMs = new ArrayDeque<>();
    final FairPlayEnforcementEngine fallbackEngine =
        new FairPlayEnforcementEngine(FairPlayEnforcementEngine.Policy.standard());
  }

  private static final Map<Session, SessionGuardState> STATES =
      Collections.synchronizedMap(new WeakHashMap<>());

  private L058_HitRateAndAuditGuard() {}

  public static void clearSession(Session session) {
    if (session != null) {
      STATES.remove(session);
    }
  }

  /** One-line wiring entry for CombatActionRouter.filterProjectileHitRate:363 (default SKILL_AOE). */
  public static byte[] filterProjectileHitRate(
      Session session, byte[] body, long nowNanos, Map<Integer, Vec> targetPositions) {
    return evaluateProjectileHitPacket(
            session, body, AttackProfile.SKILL_AOE, targetPositions, nowNanos)
        .filteredBody();
  }

  /** Full diagnostic filter evaluating per-pair 100ms rate, multi-target budget, and cluster span. */
  public static HitFilterResult evaluateProjectileHitPacket(
      Session session,
      byte[] body,
      AttackProfile profile,
      Map<Integer, Vec> targetPositions,
      long nowNanos) {
    if (session == null || body == null || body.length < 12
        || StageCombatState.readU32Static(body, 0) != PROJECTILE_HIT_MAGIC) {
      return HitFilterResult.passThrough(body, 0, 0.0);
    }
    int inspectHits = inspectableHitCount(body);
    if (inspectHits <= 0) {
      return HitFilterResult.passThrough(body, 0, 0.0);
    }
    AttackProfile effectiveProfile = profile == null ? AttackProfile.SKILL_AOE : profile;
    SessionGuardState state = STATES.computeIfAbsent(session, ignored -> new SessionGuardState());
    synchronized (state) {
      return evaluateLocked(session, state, body, inspectHits, effectiveProfile, targetPositions, nowNanos);
    }
  }

  /** Records a verified dodge or super-armor invincibility frame window (bounded per cycle). */
  public static int recordInvincibleFrame(Session session, long nowMs) {
    if (session == null || nowMs < 0L) {
      return 0;
    }
    SessionGuardState state = STATES.computeIfAbsent(session, ignored -> new SessionGuardState());
    synchronized (state) {
      pruneGrace(state, nowMs);
      if (state.graceTimestampsMs.size() < MAX_GRACE_WINDOWS) {
        state.graceTimestampsMs.addLast(nowMs);
      }
      return state.graceTimestampsMs.size();
    }
  }

  /** One-line wiring entry for CombatActionRouter.auditProjectileHit:329. */
  public static AuditEnforcementResult escalateHitDropAudit(
      Session session,
      CombatActionRouter.HitDropAuditSnapshot snapshot,
      FairPlayEnforcementEngine engine,
      long nowMs) {
    if (session == null || snapshot == null) {
      return AuditEnforcementResult.OK;
    }
    SessionGuardState state = STATES.computeIfAbsent(session, ignored -> new SessionGuardState());
    synchronized (state) {
      return evaluateAuditLocked(session, state, snapshot, engine, Math.max(0L, nowMs));
    }
  }

  public static double computeClusterDiameter(List<Vec> positions) {
    if (positions == null || positions.size() < 2) {
      return 0.0;
    }
    double maxDist = 0.0;
    int size = positions.size();
    for (int i = 0; i < size; i++) {
      Vec a = positions.get(i);
      for (int j = i + 1; j < size; j++) {
        maxDist = Math.max(maxDist, a.minus(positions.get(j)).length());
      }
    }
    return maxDist;
  }

  private static HitFilterResult evaluateLocked(
      Session session,
      SessionGuardState state,
      byte[] body,
      int inspectHits,
      AttackProfile profile,
      Map<Integer, Vec> positions,
      long nowNanos) {
    pruneWindow(state, nowNanos);
    int playerSerial = session.playerSerial();
    List<Integer> outgoingTargets = collectDistinctOutgoingTargets(body, inspectHits, playerSerial);
    double diameter = computeClusterDiameter(resolvePositions(outgoingTargets, positions));
    boolean countExceeded = outgoingTargets.size() > profile.maxTargetsPerPacket();
    boolean diameterExceeded = diameter > profile.maxClusterDiameter();
    if (countExceeded && diameterExceeded) {
      return buildFullMapRejection(body, inspectHits, playerSerial, diameter, profile);
    }

    Set<Integer> allowedTargets =
        selectAllowedTargets(state, outgoingTargets, positions, profile, diameterExceeded);
    Signal riskSignal =
        resolveBatchSignal(state, outgoingTargets.size(), allowedTargets.size(), diameter, profile, diameterExceeded);
    return applyPairAndRepack(
        state, body, inspectHits, playerSerial, allowedTargets, diameter, riskSignal, nowNanos);
  }

  private static HitFilterResult buildFullMapRejection(
      byte[] body, int inspectHits, int playerSerial, double diameter, AttackProfile profile) {
    boolean[] keep = new boolean[inspectHits];
    int keptHits = 0;
    for (int i = 0; i < inspectHits; i++) {
      int offset = HEADER_BYTES + i * ENTRY_BYTES;
      int target = StageCombatState.readU32Static(body, offset + 8);
      int attacker = StageCombatState.readU32Static(body, offset + 12);
      if (!isOutgoingHit(attacker, target, playerSerial)) {
        keep[i] = true;
        keptHits++;
      }
    }
    byte[] repacked = repackHits(body, inspectHits, keep, keptHits);
    Signal signal = new Signal(Signal.Kind.RANGE, 100, diameter, profile.maxClusterDiameter(), true);
    return new HitFilterResult(
        repacked, true, inspectHits, keptHits, diameter, signal, "FULL_MAP_DISPERSED_BURST");
  }

  private static Set<Integer> selectAllowedTargets(
      SessionGuardState state,
      List<Integer> outgoingTargets,
      Map<Integer, Vec> positions,
      AttackProfile profile,
      boolean diameterExceeded) {
    List<Integer> candidates =
        diameterExceeded
            ? filterDensestCluster(outgoingTargets, positions, profile.maxClusterDiameter())
            : outgoingTargets;
    Set<Integer> activeWindow = collectActiveWindowTargets(state);
    int remainingWindow = Math.max(0, profile.maxTargetsPerWindow() - activeWindow.size());
    Set<Integer> allowed = new HashSet<>();
    int addedNew = 0;
    for (int target : candidates) {
      if (allowed.size() >= profile.maxTargetsPerPacket()) {
        break;
      }
      boolean inWindow = activeWindow.contains(target);
      if (!inWindow && addedNew >= remainingWindow) {
        continue;
      }
      allowed.add(target);
      if (!inWindow) {
        addedNew++;
      }
    }
    return allowed;
  }

  private static List<Integer> filterDensestCluster(
      List<Integer> targets, Map<Integer, Vec> positions, double maxDiameter) {
    if (positions == null || positions.isEmpty()) {
      return targets;
    }
    Vec anchor = null;
    int bestNeighbors = -1;
    for (int candidate : targets) {
      Vec pos = positions.get(candidate);
      if (pos == null) {
        continue;
      }
      int neighbors = countNeighbors(targets, positions, pos, maxDiameter);
      if (neighbors > bestNeighbors) {
        bestNeighbors = neighbors;
        anchor = pos;
      }
    }
    if (anchor == null) {
      return targets;
    }
    List<Integer> kept = new ArrayList<>();
    for (int target : targets) {
      Vec pos = positions.get(target);
      if (pos == null || pos.minus(anchor).length() <= maxDiameter) {
        kept.add(target);
      }
    }
    return kept;
  }

  private static int countNeighbors(
      List<Integer> targets, Map<Integer, Vec> positions, Vec center, double maxDiameter) {
    int count = 0;
    for (int other : targets) {
      Vec pos = positions.get(other);
      if (pos != null && pos.minus(center).length() <= maxDiameter) {
        count++;
      }
    }
    return count;
  }

  private static Signal resolveBatchSignal(
      SessionGuardState state,
      int distinctOutgoing,
      int allowedCount,
      double diameter,
      AttackProfile profile,
      boolean diameterExceeded) {
    if (diameterExceeded) {
      return new Signal(Signal.Kind.RANGE, 65, diameter, profile.maxClusterDiameter(), false);
    }
    if (distinctOutgoing > profile.maxTargetsPerPacket()) {
      return new Signal(Signal.Kind.RATE, 60, distinctOutgoing, profile.maxTargetsPerPacket(), false);
    }
    if (allowedCount < distinctOutgoing) {
      int observed = collectActiveWindowTargets(state).size() + distinctOutgoing;
      return new Signal(Signal.Kind.RATE, 60, observed, profile.maxTargetsPerWindow(), false);
    }
    return Signal.OK;
  }

  private static HitFilterResult applyPairAndRepack(
      SessionGuardState state,
      byte[] body,
      int inspectHits,
      int playerSerial,
      Set<Integer> allowedTargets,
      double diameter,
      Signal riskSignal,
      long nowNanos) {
    boolean[] keep = new boolean[inspectHits];
    int keptHits = 0;
    for (int i = 0; i < inspectHits; i++) {
      int offset = HEADER_BYTES + i * ENTRY_BYTES;
      int target = StageCombatState.readU32Static(body, offset + 8);
      int attacker = StageCombatState.readU32Static(body, offset + 12);
      if (evaluateEntry(state, attacker, target, playerSerial, allowedTargets, nowNanos)) {
        keep[i] = true;
        keptHits++;
      }
    }
    if (keptHits == inspectHits && riskSignal.allowedEvent()) {
      return HitFilterResult.passThrough(body, inspectHits, diameter);
    }
    byte[] repacked = keptHits == inspectHits ? body : repackHits(body, inspectHits, keep, keptHits);
    String reason = riskSignal.allowedEvent() ? "PAIR_RATE_LIMIT" : riskSignal.kind().name();
    return new HitFilterResult(repacked, true, inspectHits, keptHits, diameter, riskSignal, reason);
  }

  private static boolean evaluateEntry(
      SessionGuardState state,
      int attacker,
      int target,
      int playerSerial,
      Set<Integer> allowedTargets,
      long nowNanos) {
    if (target == 0 && attacker == 0) {
      return true;
    }
    boolean outgoing = isOutgoingHit(attacker, target, playerSerial);
    if (outgoing && !allowedTargets.contains(target)) {
      return false;
    }
    if (!state.pairValidator.claimPair(attacker, target, nowNanos, WINDOW_NANOS)) {
      return false;
    }
    if (outgoing) {
      state.recentOutgoing.addLast(new WindowHit(target, nowNanos));
    }
    return true;
  }

  private static AuditEnforcementResult evaluateAuditLocked(
      Session session,
      SessionGuardState state,
      CombatActionRouter.HitDropAuditSnapshot snapshot,
      FairPlayEnforcementEngine externalEngine,
      long nowMs) {
    pruneGrace(state, nowMs);
    if (snapshot.unreportedAttackWindows() <= 0L || snapshot.reportedFromPlayer() <= 0L) {
      return AuditEnforcementResult.OK;
    }
    int activeGrace = state.graceTimestampsMs.size();
    long effectiveUnreported = Math.max(0L, snapshot.unreportedAttackWindows() - activeGrace);
    long threshold = CombatActionRouter.HIT_DROP_MIN_ATTACK_WINDOWS;
    if (effectiveUnreported < threshold) {
      return new AuditEnforcementResult(Signal.OK, null, effectiveUnreported, activeGrace, false);
    }
    Signal signal = buildHitDropSignal(snapshot.alertCount(), effectiveUnreported, threshold);
    FairPlayEnforcementEngine engine = externalEngine == null ? state.fallbackEngine : externalEngine;
    FairPlayEnforcementEngine.Decision decision =
        engine.assessMonotonic(resolveOwnerId(session), nowMs, signal);
    boolean blockOutgoing =
        !decision.accept()
            && decision.grade().ordinal() >= FairPlayEnforcementEngine.Grade.CORRECT.ordinal();
    return new AuditEnforcementResult(signal, decision, effectiveUnreported, activeGrace, blockOutgoing);
  }

  private static Signal buildHitDropSignal(long alertCount, long effectiveUnreported, long threshold) {
    boolean hard = alertCount >= 3L || effectiveUnreported >= threshold * 3L;
    int weight = 65;
    if (hard) {
      weight = 100;
    } else if (alertCount >= 2L || effectiveUnreported >= threshold * 2L) {
      weight = 90;
    }
    return new Signal(Signal.Kind.HP, weight, effectiveUnreported, threshold, hard);
  }

  private static List<Integer> collectDistinctOutgoingTargets(
      byte[] body, int inspectHits, int playerSerial) {
    List<Integer> targets = new ArrayList<>();
    Set<Integer> seen = new HashSet<>();
    for (int i = 0; i < inspectHits; i++) {
      int offset = HEADER_BYTES + i * ENTRY_BYTES;
      int target = StageCombatState.readU32Static(body, offset + 8);
      int attacker = StageCombatState.readU32Static(body, offset + 12);
      if (isOutgoingHit(attacker, target, playerSerial) && seen.add(target)) {
        targets.add(target);
      }
    }
    return targets;
  }

  private static boolean isOutgoingHit(int attacker, int target, int playerSerial) {
    if (attacker <= 0 || target <= 0 || attacker == target) {
      return false;
    }
    return playerSerial <= 0 || attacker == playerSerial;
  }

  private static List<Vec> resolvePositions(List<Integer> targets, Map<Integer, Vec> positions) {
    if (positions == null || positions.isEmpty()) {
      return List.of();
    }
    List<Vec> resolved = new ArrayList<>();
    for (int target : targets) {
      Vec pos = positions.get(target);
      if (pos != null) {
        resolved.add(pos);
      }
    }
    return resolved;
  }

  private static Set<Integer> collectActiveWindowTargets(SessionGuardState state) {
    Set<Integer> active = new HashSet<>();
    for (WindowHit hit : state.recentOutgoing) {
      active.add(hit.targetSerial());
    }
    return active;
  }

  private static void pruneWindow(SessionGuardState state, long nowNanos) {
    while (!state.recentOutgoing.isEmpty()
        && nowNanos - state.recentOutgoing.peekFirst().atNanos() >= WINDOW_NANOS) {
      state.recentOutgoing.removeFirst();
    }
  }

  private static void pruneGrace(SessionGuardState state, long nowMs) {
    while (!state.graceTimestampsMs.isEmpty()
        && nowMs - state.graceTimestampsMs.peekFirst() > GRACE_TTL_MS) {
      state.graceTimestampsMs.removeFirst();
    }
  }

  private static long resolveOwnerId(Session session) {
    if (session.characterId() > 0) {
      return session.characterId();
    }
    long hash = Math.abs((long) session.id().hashCode());
    return hash == 0L ? 1L : hash;
  }

  private static int inspectableHitCount(byte[] body) {
    long claimed = Integer.toUnsignedLong(StageCombatState.readU32Static(body, 4));
    int available = Math.max(0, (body.length - HEADER_BYTES - TAIL_BYTES) / ENTRY_BYTES);
    return (int) Math.min(Math.min(claimed, CombatActionRouter.MAX_HITS_PER_PACKET), available);
  }

  private static byte[] repackHits(byte[] body, int inspectHits, boolean[] keep, int keptHits) {
    byte[] out = new byte[HEADER_BYTES + keptHits * ENTRY_BYTES + TAIL_BYTES];
    System.arraycopy(body, 0, out, 0, 4);
    out[4] = (byte) (keptHits & 0xFF);
    out[5] = (byte) ((keptHits >>> 8) & 0xFF);
    out[6] = (byte) ((keptHits >>> 16) & 0xFF);
    out[7] = (byte) ((keptHits >>> 24) & 0xFF);
    int dst = HEADER_BYTES;
    for (int i = 0; i < inspectHits; i++) {
      if (keep[i]) {
        System.arraycopy(body, HEADER_BYTES + i * ENTRY_BYTES, out, dst, ENTRY_BYTES);
        dst += ENTRY_BYTES;
      }
    }
    System.arraycopy(body, body.length - TAIL_BYTES, out, dst, TAIL_BYTES);
    return out;
  }
}
