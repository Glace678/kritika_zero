// 【模块职责】提供 L096 0xA6B8 投射物命中与丢命中审计的分片无锁会话索引胶囊，消除全局 WeakHashMap 监视器争用。
// 【上游入口与下游输出】供 CombatActionRouter（命中限频/丢命中审计）与 SessionGatewayRouter（断线回收）1 行委托调用。
// 【线程模型与不变量】64 分片 ConcurrentHashMap + 分片独立 ReferenceQueue 惰性驱逐；保持 claimPair 限频、FairPlayReportBridge 阈值与空/非法会话安全语义一致。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改后编译全服并运行 L096_ProjectileHitIndexGuardTest 验证 200 会话 16 线程并发零误杀、低尾延迟与零残留回收。
package org.jfzr.redteam.guards;

import java.lang.ref.ReferenceQueue;
import java.lang.ref.WeakReference;
import java.util.concurrent.ConcurrentHashMap;
import org.jfzr.combat.HitFeedbackValidator;
import org.jfzr.combat.ai.MonsterAiScheduler;
import org.jfzr.data.Database;
import org.jfzr.fairplay.EconomyAndProtocolValidator;
import org.jfzr.fairplay.FairPlayReportBridge;
import org.jfzr.handler.CombatActionRouter;
import org.jfzr.protocol.StageCombatState;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Sharded lock-free session index capsule for {@code OP_REQUEST_PROJECTILE_HIT} ({@code 0xA6B8})
 * rate limiting and hit-drop auditing, replacing global {@code synchronized(WeakHashMap)} locks.
 */
public final class L096_ProjectileHitIndexGuard {
  private static final Logger log = LoggerFactory.getLogger(L096_ProjectileHitIndexGuard.class);

  private static final int SHARD_COUNT = 64;
  private static final int SHARD_MASK = SHARD_COUNT - 1;
  private static final int MAX_EXPUNGE_PER_CALL = 16;

  private static final int PROJECTILE_HIT_MAGIC = 960267203;
  private static final int PROJECTILE_HIT_HEADER_BYTES = 8;
  private static final int PROJECTILE_HIT_ENTRY_BYTES = 109;
  private static final int PROJECTILE_HIT_TAIL_BYTES = 3;

  private static final Shard[] SHARDS = initShards();

  private L096_ProjectileHitIndexGuard() {}

  /** Per-session mutable audit state mirroring {@code CombatActionRouter.IncomingHitAuditState}. */
  public static final class IncomingHitAuditState {
    WeakReference<Object> roomRef = new WeakReference<>(null);
    long baselineAttackCount;
    long baselineWindowMs;
    long fromPlayerSinceReset;
    long reportedFromPlayer;
    long reportedToPlayer;
    long alertCount;
    long lastAlertMs = Long.MIN_VALUE;
    boolean hitDropBlocked;

    synchronized void reset() {
      roomRef = new WeakReference<>(null);
      baselineAttackCount = 0L;
      baselineWindowMs = 0L;
      fromPlayerSinceReset = 0L;
      reportedFromPlayer = 0L;
      reportedToPlayer = 0L;
      alertCount = 0L;
      lastAlertMs = Long.MIN_VALUE;
      hitDropBlocked = false;
    }

    void resetRoomWindow(Object room) {
      roomRef = new WeakReference<>(room);
      baselineAttackCount = 0L;
      baselineWindowMs = 0L;
      fromPlayerSinceReset = 0L;
      lastAlertMs = Long.MIN_VALUE;
      hitDropBlocked = false;
    }
  }

  /** Returns the per-session {@link HitFeedbackValidator} without global lock contention. */
  public static HitFeedbackValidator hitGuard(Session session) {
    SessionSlot slot = getOrCreateSlot(session);
    return slot == null ? null : slot.hitGuard;
  }

  /** Claims a projectile hit pair for {@code session} using its lock-free indexed validator. */
  public static boolean claimHitPair(
      Session session, int attackerSerial, int targetSerial, long nowNanos) {
    HitFeedbackValidator guard = hitGuard(session);
    if (guard == null) {
      return false;
    }
    return guard.claimPair(attackerSerial, targetSerial, nowNanos);
  }

  /**
   * Lock-free drop-in replacement for {@link CombatActionRouter#filterProjectileHitRate}, preserving
   * null/early-packet pass-through, room entity checks, and {@link HitFeedbackValidator#claimPair}.
   */
  public static byte[] filterProjectileHitRate(Session session, byte[] body, long nowNanos) {
    if (session == null || body == null || body.length < 12
        || StageCombatState.readU32Static(body, 0) != PROJECTILE_HIT_MAGIC) {
      return body;
    }
    long claimedHits = Integer.toUnsignedLong(StageCombatState.readU32Static(body, 4));
    int payloadBytes = body.length - PROJECTILE_HIT_HEADER_BYTES - PROJECTILE_HIT_TAIL_BYTES;
    int availableHits = Math.max(0, payloadBytes / PROJECTILE_HIT_ENTRY_BYTES);
    long cappedHits = Math.min(claimedHits, CombatActionRouter.MAX_HITS_PER_PACKET);
    int inspectHits = (int) Math.min(cappedHits, availableHits);
    if (inspectHits <= 0) {
      return body;
    }
    HitFeedbackValidator guard = hitGuard(session);
    int playerSerial = session.playerSerial();
    var room = session.stageRoom();
    StageCombatState combat = room == null ? null : room.combat();
    boolean hasRoomEntities = combat != null && combat.hasAnyKnownCombatEntity();
    boolean[] keep = new boolean[inspectHits];
    int keptHits =
        collectKeptHits(body, inspectHits, guard, combat, hasRoomEntities, playerSerial, nowNanos, keep);
    if (keptHits == inspectHits) {
      return body;
    }
    log.warn("[combat] 0xA6B8 会话同目标高频命中过滤 hits={} → 保留 {} 条", inspectHits, keptHits);
    return repackProjectileHits(body, inspectHits, keep, keptHits);
  }

  /** Returns (or creates) the per-session {@link IncomingHitAuditState} slot. */
  public static IncomingHitAuditState auditState(Session session) {
    SessionSlot slot = getOrCreateSlot(session);
    return slot == null ? null : slot.auditState;
  }

  /** Returns the per-session {@link IncomingHitAuditState} if present without allocating a slot. */
  public static IncomingHitAuditState peekAuditState(Session session) {
    SessionSlot slot = peekSlot(session);
    return slot == null ? null : slot.auditState;
  }

  /** Lock-free overload mirroring {@link CombatActionRouter#auditProjectileHit(Session, byte[], MonsterAiScheduler.AttackWindowSnapshot)}. */
  public static CombatActionRouter.HitDropAuditSnapshot auditProjectileHit(
      Session clientSession,
      byte[] payload,
      MonsterAiScheduler.AttackWindowSnapshot attackWindow) {
    if (clientSession == null) {
      return CombatActionRouter.HitDropAuditSnapshot.EMPTY;
    }
    CombatActionRouter.ProjectileHitCounts counts =
        CombatActionRouter.parseProjectileHitCounts(payload, clientSession.playerSerial());
    return auditProjectileHit(
        null, clientSession, counts.fromPlayer(), counts.toPlayer(), attackWindow);
  }

  /**
   * Lock-free drop-in replacement for {@link CombatActionRouter#auditProjectileHit}, preserving
   * per-session audit state and {@link FairPlayReportBridge#checkProtocolMessage} thresholds.
   */
  public static CombatActionRouter.HitDropAuditSnapshot auditProjectileHit(
      Database db,
      Session clientSession,
      int fromPlayer,
      int verifiedToPlayer,
      MonsterAiScheduler.AttackWindowSnapshot attackWindow) {
    if (clientSession == null) {
      return CombatActionRouter.HitDropAuditSnapshot.EMPTY;
    }
    CombatActionRouter.ProjectileHitCounts counts =
        new CombatActionRouter.ProjectileHitCounts(
            Math.max(0, fromPlayer), Math.max(0, verifiedToPlayer));
    MonsterAiScheduler.AttackWindowSnapshot window =
        attackWindow == null ? MonsterAiScheduler.AttackWindowSnapshot.EMPTY : attackWindow;
    IncomingHitAuditState state = auditState(clientSession);
    CombatActionRouter.HitDropAuditSnapshot snapshot;
    boolean alerted;
    synchronized (state) {
      long alertsBefore = state.alertCount;
      snapshot = updateHitDropAudit(clientSession, state, counts, window);
      alerted = snapshot.alertCount() > alertsBefore;
    }
    if (alerted) {
      FairPlayReportBridge.checkProtocolMessage(
          db,
          clientSession,
          EconomyAndProtocolValidator.Scene.STAGE,
          EconomyAndProtocolValidator.Scene.STAGE,
          snapshot.unreportedAttackWindows(),
          CombatActionRouter.HIT_DROP_MIN_ATTACK_WINDOWS - 1L);
    }
    return snapshot;
  }

  /** Lock-free read-only check mirroring {@link CombatActionRouter#isHitDropBlocked(Session)}. */
  public static boolean isHitDropBlocked(Session clientSession) {
    IncomingHitAuditState state = peekAuditState(clientSession);
    if (state == null) {
      return false;
    }
    synchronized (state) {
      if (state.roomRef.get() != clientSession.stageRoom()) {
        state.hitDropBlocked = false;
        return false;
      }
      return state.hitDropBlocked;
    }
  }

  /** Resets the hit-drop audit state for {@code clientSession} without evicting its hit guard. */
  public static void clearHitDropAudit(Session clientSession) {
    IncomingHitAuditState state = peekAuditState(clientSession);
    if (state != null) {
      state.reset();
    }
  }

  /** Explicitly reclaims all slots for a closed session so active residue drops strictly to 0. */
  public static boolean onSessionClosed(Session session) {
    if (session == null) {
      return false;
    }
    int hash = System.identityHashCode(session);
    return shardFor(hash).remove(session, hash);
  }

  /** Drains all GC'd session weak keys across all shards and returns the evicted entry count. */
  public static int expungeStaleEntries() {
    int removed = 0;
    for (Shard shard : SHARDS) {
      removed += shard.expungeAll();
    }
    return removed;
  }

  /** Returns the current number of active session slots after expunging GC'd keys. */
  public static int activeSessionCount() {
    int total = 0;
    for (Shard shard : SHARDS) {
      shard.expungeAll();
      total += shard.size();
    }
    return total;
  }

  /** Returns the fixed shard count used to partition session lookups and stale queues. */
  public static int shardCount() {
    return SHARD_COUNT;
  }

  /** Clears all shards and drains stale reference queues (primarily for test isolation). */
  public static void clearAll() {
    for (Shard shard : SHARDS) {
      shard.clear();
    }
  }

  private static SessionSlot peekSlot(Session session) {
    if (session == null) {
      return null;
    }
    int hash = System.identityHashCode(session);
    return shardFor(hash).peek(session, hash);
  }

  private static SessionSlot getOrCreateSlot(Session session) {
    if (session == null) {
      return null;
    }
    int hash = System.identityHashCode(session);
    return shardFor(hash).getOrCreate(session, hash);
  }

  private static Shard[] initShards() {
    Shard[] shards = new Shard[SHARD_COUNT];
    for (int i = 0; i < SHARD_COUNT; i++) {
      shards[i] = new Shard();
    }
    return shards;
  }

  private static Shard shardFor(int identityHash) {
    int spread = identityHash ^ (identityHash >>> 16);
    return SHARDS[spread & SHARD_MASK];
  }

  private static int collectKeptHits(
      byte[] body,
      int inspectHits,
      HitFeedbackValidator guard,
      StageCombatState combat,
      boolean hasRoomEntities,
      int playerSerial,
      long nowNanos,
      boolean[] keep) {
    int keptHits = 0;
    for (int i = 0; i < inspectHits; i++) {
      int hitOffset = PROJECTILE_HIT_HEADER_BYTES + i * PROJECTILE_HIT_ENTRY_BYTES;
      int targetSerial = StageCombatState.readU32Static(body, hitOffset + 8);
      int attackerSerial = StageCombatState.readU32Static(body, hitOffset + 12);
      if (isEligibleProjectileHitPair(combat, hasRoomEntities, playerSerial, attackerSerial, targetSerial)
          && guard.claimPair(attackerSerial, targetSerial, nowNanos)) {
        keep[i] = true;
        keptHits++;
      }
    }
    return keptHits;
  }

  private static boolean isEligibleProjectileHitPair(
      StageCombatState combat,
      boolean hasRoomEntities,
      int playerSerial,
      int attackerSerial,
      int targetSerial) {
    if (attackerSerial <= 0 || targetSerial <= 0 || attackerSerial == targetSerial) {
      return false;
    }
    if (playerSerial > 0) {
      boolean fromPlayer = attackerSerial == playerSerial;
      boolean toPlayer = targetSerial == playerSerial;
      if (fromPlayer == toPlayer) {
        return false;
      }
      int peerSerial = fromPlayer ? targetSerial : attackerSerial;
      return !hasRoomEntities || combat.hasKnownCombatEntity(peerSerial);
    }
    return !hasRoomEntities
        || combat.hasKnownCombatEntity(attackerSerial)
        || combat.hasKnownCombatEntity(targetSerial);
  }

  private static byte[] repackProjectileHits(
      byte[] body, int inspectHits, boolean[] keep, int keptHits) {
    int outLen =
        PROJECTILE_HIT_HEADER_BYTES
            + keptHits * PROJECTILE_HIT_ENTRY_BYTES
            + PROJECTILE_HIT_TAIL_BYTES;
    byte[] out = new byte[outLen];
    System.arraycopy(body, 0, out, 0, 4);
    writeU32(out, 4, keptHits);
    int dstOffset = PROJECTILE_HIT_HEADER_BYTES;
    for (int i = 0; i < inspectHits; i++) {
      if (keep[i]) {
        int srcOffset = PROJECTILE_HIT_HEADER_BYTES + i * PROJECTILE_HIT_ENTRY_BYTES;
        System.arraycopy(body, srcOffset, out, dstOffset, PROJECTILE_HIT_ENTRY_BYTES);
        dstOffset += PROJECTILE_HIT_ENTRY_BYTES;
      }
    }
    int tailSrc = body.length - PROJECTILE_HIT_TAIL_BYTES;
    System.arraycopy(body, tailSrc, out, dstOffset, PROJECTILE_HIT_TAIL_BYTES);
    return out;
  }

  private static void writeU32(byte[] out, int offset, int value) {
    out[offset] = (byte) (value & 0xFF);
    out[offset + 1] = (byte) ((value >>> 8) & 0xFF);
    out[offset + 2] = (byte) ((value >>> 16) & 0xFF);
    out[offset + 3] = (byte) ((value >>> 24) & 0xFF);
  }

  private static CombatActionRouter.HitDropAuditSnapshot updateHitDropAudit(
      Session session,
      IncomingHitAuditState state,
      CombatActionRouter.ProjectileHitCounts counts,
      MonsterAiScheduler.AttackWindowSnapshot window) {
    Object room = session.stageRoom();
    if (state.roomRef.get() != room || window.hitWindowCount() < state.baselineAttackCount) {
      state.resetRoomWindow(room);
    }
    state.reportedFromPlayer += counts.fromPlayer();
    state.reportedToPlayer += counts.toPlayer();
    if (counts.toPlayer() > 0) {
      state.baselineAttackCount = window.hitWindowCount();
      state.baselineWindowMs = window.lastWindowMs();
      state.fromPlayerSinceReset = 0L;
      state.lastAlertMs = Long.MIN_VALUE;
      state.hitDropBlocked = false;
      return new CombatActionRouter.HitDropAuditSnapshot(
          state.alertCount, state.reportedFromPlayer, state.reportedToPlayer, 0L);
    }
    state.fromPlayerSinceReset += counts.fromPlayer();
    long unreported = Math.max(0L, window.hitWindowCount() - state.baselineAttackCount);
    long originMs =
        state.baselineAttackCount == 0L ? window.firstWindowMs() : state.baselineWindowMs;
    long spanMs = Math.max(0L, window.lastWindowMs() - originMs);
    boolean cooled =
        state.lastAlertMs == Long.MIN_VALUE
            || window.lastWindowMs() - state.lastAlertMs
                >= CombatActionRouter.HIT_DROP_ALERT_COOLDOWN_MS;
    if (counts.fromPlayer() > 0
        && unreported >= CombatActionRouter.HIT_DROP_MIN_ATTACK_WINDOWS
        && spanMs >= CombatActionRouter.HIT_DROP_MIN_WINDOW_SPAN_MS
        && cooled) {
      recordHitDropAlert(session, state, window, unreported, spanMs);
    }
    return new CombatActionRouter.HitDropAuditSnapshot(
        state.alertCount, state.reportedFromPlayer, state.reportedToPlayer, unreported);
  }

  private static void recordHitDropAlert(
      Session session,
      IncomingHitAuditState state,
      MonsterAiScheduler.AttackWindowSnapshot window,
      long unreported,
      long spanMs) {
    state.alertCount++;
    state.lastAlertMs = window.lastWindowMs();
    if (FairPlayReportBridge.enforceReportsEnabled()) {
      state.hitDropBlocked = true;
    }
    log.warn(
        "[combat][audit] 0xA6B8 疑似受击掉包免伤 session={} charId={} serial={} attackWindows={} "
            + "fromPlayer={} toPlayer={} spanMs={} alerts={}",
        session.id(),
        session.characterId(),
        session.playerSerial(),
        unreported,
        state.fromPlayerSinceReset,
        state.reportedToPlayer,
        spanMs,
        state.alertCount);
  }

  private static final class SessionSlot {
    final HitFeedbackValidator hitGuard = new HitFeedbackValidator();
    final IncomingHitAuditState auditState = new IncomingHitAuditState();
  }

  private sealed interface IdentityKey permits LookupKey, WeakIdentityKey {
    int identityHash();

    Session referent();
  }

  private static final class LookupKey implements IdentityKey {
    private final Session ref;
    private final int hash;

    LookupKey(Session ref, int hash) {
      this.ref = ref;
      this.hash = hash;
    }

    @Override
    public int identityHash() { return hash; }

    @Override
    public Session referent() { return ref; }

    @Override
    public int hashCode() { return hash; }

    @Override
    public boolean equals(Object other) {
      if (this == other) {
        return true;
      }
      return other instanceof IdentityKey key && hash == key.identityHash() && ref == key.referent();
    }
  }

  private static final class WeakIdentityKey extends WeakReference<Session> implements IdentityKey {
    private final int hash;

    WeakIdentityKey(Session referent, int hash, ReferenceQueue<Session> queue) {
      super(referent, queue);
      this.hash = hash;
    }

    @Override
    public int identityHash() { return hash; }

    @Override
    public Session referent() { return get(); }

    @Override
    public int hashCode() { return hash; }

    @Override
    public boolean equals(Object other) {
      if (this == other) {
        return true;
      }
      if (!(other instanceof IdentityKey key) || hash != key.identityHash()) {
        return false;
      }
      Session current = get();
      return current != null && current == key.referent();
    }
  }

  private static final class Shard {
    private final ConcurrentHashMap<IdentityKey, SessionSlot> slots = new ConcurrentHashMap<>(16);
    private final ReferenceQueue<Session> staleQueue = new ReferenceQueue<>();

    SessionSlot peek(Session session, int hash) {
      return slots.get(new LookupKey(session, hash));
    }

    SessionSlot getOrCreate(Session session, int hash) {
      SessionSlot existing = slots.get(new LookupKey(session, hash));
      if (existing != null) {
        return existing;
      }
      expunge(MAX_EXPUNGE_PER_CALL);
      return slots.computeIfAbsent(
          new WeakIdentityKey(session, hash, staleQueue), ignored -> new SessionSlot());
    }

    boolean remove(Session session, int hash) {
      expunge(MAX_EXPUNGE_PER_CALL);
      return slots.remove(new LookupKey(session, hash)) != null;
    }

    int expungeAll() {
      return expunge(Integer.MAX_VALUE);
    }

    int expunge(int limit) {
      int removed = 0;
      for (int i = 0; i < limit; i++) {
        Object ref = staleQueue.poll();
        if (ref == null) {
          break;
        }
        if (slots.remove(ref) != null) {
          removed++;
        }
      }
      return removed;
    }

    int size() { return slots.size(); }

    void clear() {
      slots.clear();
      while (staleQueue.poll() != null) {
        // Drain cleared weak references after explicit reset.
      }
    }
  }
}
