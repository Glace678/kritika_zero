/* 【模块职责】为每日待办与战令红点推送提供基于 ConcurrentHashMap.compute 的无竞态会话合帧器与隐私门禁投递。
 * 【上游入口与下游输出】L020DailyBattlePassPushModule 入队 0x8F32/0x0E58/0x5584 与预构建 0xF95E；到期或显式刷出时经 L020FramePrivacyGuard 校验后投递。
 * 【线程模型与不变量】所有入队、刷出与清理均在 batches.compute 同桶临界区内原子执行，零孤儿批次丢帧；单会话严格保持 0x8F32 -> 0x0E58 -> 0x5584 -> 0xF95E，刷出线程零 SQLite I/O。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改合帧逻辑、受众校验或刷出隔离策略后，运行 L020DailyBattlePassPushTest 与 build.py 验证。
 */

package org.jfzr.expansion.l020;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import org.jfzr.expansion.l020.L020FramePrivacyGuard.OutgoingFrame;
import org.jfzr.expansion.l020.L020FramePrivacyGuard.SessionAudience;
import org.jfzr.feature.DailyMissionService;
import org.jfzr.protocol.DailyMissionWire;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Race-free per-session short-window coalescer for daily todo (0x8F32/0x0E58/0x5584) and
 * pre-built battle-pass (0xF95E) push frames with fail-closed {@link L020FramePrivacyGuard} checks.
 */
public final class L020DailyBattlePassCoalescer implements AutoCloseable {
  public static final long DEFAULT_WINDOW_MILLIS = 50L;
  private static final Logger LOG = LoggerFactory.getLogger(L020DailyBattlePassCoalescer.class);

  private final long windowMillis;
  private final Clock clock;
  private final BiConsumer<Session, Packet> sender;
  private final L020FramePrivacyGuard privacyGuard;
  private final ConcurrentHashMap<String, SessionBatch> batches = new ConcurrentHashMap<>();
  private final ConcurrentHashMap<String, Object> sessionSendLocks = new ConcurrentHashMap<>();
  private final AtomicLong eventSeqGenerator = new AtomicLong(0L);
  private final AtomicLong battlePassSeqGenerator = new AtomicLong(0L);
  private final ScheduledExecutorService scheduler;

  public L020DailyBattlePassCoalescer(BiConsumer<Session, Packet> sender) {
    this(DEFAULT_WINDOW_MILLIS, Clock.systemUTC(), sender, new L020FramePrivacyGuard(), false);
  }

  public L020DailyBattlePassCoalescer(
      long windowMillis, Clock clock, BiConsumer<Session, Packet> sender, boolean autoSchedule) {
    this(windowMillis, clock, sender, new L020FramePrivacyGuard(), autoSchedule);
  }

  public L020DailyBattlePassCoalescer(
      long windowMillis,
      Clock clock,
      BiConsumer<Session, Packet> sender,
      L020FramePrivacyGuard privacyGuard,
      boolean autoSchedule) {
    if (windowMillis < 0L) {
      throw new IllegalArgumentException("windowMillis must be >= 0");
    }
    this.windowMillis = windowMillis;
    this.clock = Objects.requireNonNull(clock, "clock");
    this.sender = Objects.requireNonNull(sender, "sender");
    this.privacyGuard = Objects.requireNonNull(privacyGuard, "privacyGuard");
    this.scheduler = autoSchedule ? startScheduler(Math.max(10L, windowMillis)) : null;
  }

  public long windowMillis() {
    return windowMillis;
  }

  public int pendingSessionCount() {
    return batches.size();
  }

  public L020FramePrivacyGuard privacyGuard() {
    return privacyGuard;
  }

  public long nextBattlePassSeq() {
    return battlePassSeqGenerator.incrementAndGet();
  }

  public SessionAudience bindSession(Session session) {
    Objects.requireNonNull(session, "session");
    return bindSession(session.id(), session.accountId(), session.characterId());
  }

  public SessionAudience bindSession(String sessionId, long accountOid, int characterOid) {
    return privacyGuard.bind(sessionId, accountOid, characterOid);
  }

  public SessionAudience onCharacterSwitch(Session session) {
    Objects.requireNonNull(session, "session");
    return onCharacterSwitch(session.id(), session.accountId(), session.characterId());
  }

  public SessionAudience onCharacterSwitch(
      String sessionId, long newAccountOid, int newCharacterOid) {
    clearSession(sessionId);
    return privacyGuard.bind(sessionId, newAccountOid, newCharacterOid);
  }

  public void onSessionUnbind(String sessionId) {
    privacyGuard.unbind(sessionId);
    clearSession(sessionId);
    if (sessionId != null && !sessionId.isBlank()) {
      sessionSendLocks.remove(sessionId);
    }
  }

  public SessionAudience captureActiveAudience(Session session) {
    if (session == null || session.isRevoked() || session.id() == null || session.id().isBlank()) {
      privacyGuard.recordRejected();
      return null;
    }
    SessionAudience bound = privacyGuard.currentAudience(session.id());
    if (bound == null
        || bound.accountOid() != session.accountId()
        || bound.characterOid() != session.characterId()) {
      privacyGuard.recordRejected();
      return null;
    }
    return bound;
  }

  public boolean enqueueAccepted(Session session, List<DailyMissionService.State> acceptedStates) {
    if (acceptedStates == null || acceptedStates.isEmpty()) {
      return false;
    }
    SessionAudience audience = captureActiveAudience(session);
    if (audience == null) {
      return false;
    }
    long nowMillis = clock.millis();
    batches.compute(
        audience.sessionId(),
        (key, existing) -> {
          SessionBatch batch = prepareBatch(existing, session, audience, nowMillis);
          for (DailyMissionService.State state : acceptedStates) {
            if (state != null) {
              batch.acceptedById.put(state.id(), state);
            }
          }
          return batch;
        });
    return true;
  }

  public boolean enqueueDailyChange(
      Session session,
      String playerId,
      List<DailyMissionService.State> changedStates,
      List<String> completedIds,
      Instant completedAt,
      Packet prebuiltBattlePassPacket) {
    return enqueueDailyChange(
        session,
        captureActiveAudience(session),
        playerId,
        changedStates,
        completedIds,
        completedAt,
        prebuiltBattlePassPacket,
        prebuiltBattlePassPacket != null ? nextBattlePassSeq() : 0L);
  }

  public boolean enqueueDailyChange(
      Session session,
      SessionAudience audience,
      String playerId,
      List<DailyMissionService.State> changedStates,
      List<String> completedIds,
      Instant completedAt,
      Packet prebuiltBattlePassPacket,
      long battlePassSeq) {
    if (session == null || audience == null) {
      return false;
    }
    boolean hasChanged = changedStates != null && !changedStates.isEmpty();
    boolean hasCompleted = completedIds != null && !completedIds.isEmpty();
    boolean hasBattlePass = prebuiltBattlePassPacket != null;
    if (!hasChanged && !hasCompleted && !hasBattlePass) {
      return false;
    }
    long nowMillis = clock.millis();
    Instant effectiveCompletedAt = completedAt == null ? clock.instant() : completedAt;
    batches.compute(
        audience.sessionId(),
        (key, existing) -> {
          SessionBatch batch = prepareBatch(existing, session, audience, nowMillis);
          applyChange(
              batch,
              playerId,
              changedStates,
              completedIds,
              effectiveCompletedAt,
              prebuiltBattlePassPacket,
              battlePassSeq);
          return batch;
        });
    return true;
  }

  public boolean enqueueBattlePassPacket(
      Session session, SessionAudience expectedAudience, Packet packet, long battlePassSeq) {
    if (session == null || expectedAudience == null || packet == null) {
      return false;
    }
    SessionAudience live = captureActiveAudience(session);
    if (live == null || live.bindingEpoch() != expectedAudience.bindingEpoch()) {
      if (live != null) {
        privacyGuard.recordRejected();
      }
      return false;
    }
    return enqueueDailyChange(
        session, expectedAudience, "", List.of(), List.of(), null, packet, battlePassSeq);
  }

  public int flushSession(String sessionId) {
    if (sessionId == null || sessionId.isBlank()) {
      return 0;
    }
    AtomicReference<FlushedSnapshot> drained = new AtomicReference<>();
    batches.compute(
        sessionId,
        (key, existing) -> {
          if (existing == null || !existing.isDirty()) {
            return null;
          }
          drained.set(existing.toSnapshot());
          return null;
        });
    FlushedSnapshot snapshot = drained.get();
    return snapshot == null ? 0 : dispatchSnapshot(snapshot);
  }

  public int flushDue() {
    long nowMillis = clock.millis();
    int emitted = 0;
    for (String sessionId : batches.keySet()) {
      AtomicReference<FlushedSnapshot> drained = new AtomicReference<>();
      batches.computeIfPresent(
          sessionId,
          (key, existing) -> {
            if (!existing.isDue(nowMillis, windowMillis)) {
              return existing;
            }
            drained.set(existing.toSnapshot());
            return null;
          });
      FlushedSnapshot snapshot = drained.get();
      if (snapshot != null) {
        emitted += dispatchSnapshot(snapshot);
      }
    }
    return emitted;
  }

  public int flushAll() {
    int emitted = 0;
    for (String sessionId : batches.keySet()) {
      emitted += flushSession(sessionId);
    }
    return emitted;
  }

  public void clearSession(String sessionId) {
    if (sessionId != null && !sessionId.isBlank()) {
      batches.compute(sessionId, (key, existing) -> null);
    }
  }

  @Override
  public void close() {
    if (scheduler != null) {
      scheduler.shutdownNow();
    }
    batches.clear();
    sessionSendLocks.clear();
  }

  private static SessionBatch prepareBatch(
      SessionBatch existing, Session session, SessionAudience audience, long nowMillis) {
    if (existing == null || !existing.matchesAudience(audience)) {
      return new SessionBatch(session, audience, nowMillis);
    }
    existing.session = session;
    return existing;
  }

  private static void applyChange(
      SessionBatch batch,
      String playerId,
      List<DailyMissionService.State> changedStates,
      List<String> completedIds,
      Instant completedAt,
      Packet prebuiltBattlePassPacket,
      long battlePassSeq) {
    if (changedStates != null && !changedStates.isEmpty()) {
      batch.playerId = playerId == null ? "" : playerId;
      for (DailyMissionService.State state : changedStates) {
        if (state != null) {
          batch.changedById.put(state.id(), state);
        }
      }
    }
    if (completedIds != null && !completedIds.isEmpty()) {
      for (String id : completedIds) {
        if (id != null && !id.isBlank()) {
          batch.completedIds.add(id);
        }
      }
      batch.completedAt = completedAt;
    }
    if (prebuiltBattlePassPacket != null && battlePassSeq >= batch.battlePassSeq) {
      batch.battlePassPacket = prebuiltBattlePassPacket;
      batch.battlePassSeq = battlePassSeq;
    }
  }

  private int dispatchSnapshot(FlushedSnapshot snapshot) {
    if (snapshot == null || snapshot.session() == null || snapshot.audience() == null) {
      return 0;
    }
    List<Packet> orderedFrames = buildOrderedFrames(snapshot);
    if (orderedFrames.isEmpty()) {
      return 0;
    }
    Object lock =
        sessionSendLocks.computeIfAbsent(snapshot.audience().sessionId(), ignored -> new Object());
    synchronized (lock) {
      return sendGuardedFrames(snapshot.session(), snapshot.audience(), orderedFrames);
    }
  }

  private List<Packet> buildOrderedFrames(FlushedSnapshot snapshot) {
    List<Packet> frames = new ArrayList<>(4);
    if (!snapshot.acceptedStates().isEmpty()) {
      frames.add(DailyMissionWire.accepted(snapshot.acceptedStates()));
    }
    if (!snapshot.changedStates().isEmpty()) {
      frames.add(ActiveDailyTodoCodec.encode(snapshot.playerId(), snapshot.changedStates()));
    }
    if (!snapshot.completedIds().isEmpty()) {
      frames.add(DailyMissionWire.complete(snapshot.completedIds(), snapshot.completedAt()));
    }
    if (snapshot.battlePassPacket() != null) {
      frames.add(snapshot.battlePassPacket());
    }
    return frames;
  }

  private int sendGuardedFrames(
      Session session, SessionAudience audience, List<Packet> orderedFrames) {
    int emitted = 0;
    for (Packet packet : orderedFrames) {
      OutgoingFrame frame =
          new OutgoingFrame(
              audience.sessionId(),
              audience.accountOid(),
              audience.characterOid(),
              audience.bindingEpoch(),
              eventSeqGenerator.incrementAndGet(),
              packet);
      if (!privacyGuard.authorize(session, frame)) {
        continue;
      }
      if (sendSingleFrameIsolated(session, packet)) {
        emitted++;
      }
    }
    return emitted;
  }

  private boolean sendSingleFrameIsolated(Session session, Packet packet) {
    try {
      sender.accept(session, packet);
      return true;
    } catch (RuntimeException ex) {
      LOG.warn(
          "L020 daily/battle-pass frame dispatch failed session={} opcode=0x{}",
          session.id(),
          Integer.toHexString(packet.opcode()),
          ex);
      return false;
    }
  }

  private ScheduledExecutorService startScheduler(long periodMillis) {
    ScheduledExecutorService executor =
        Executors.newSingleThreadScheduledExecutor(
            runnable -> {
              Thread thread = new Thread(runnable, "l020-social-badge-push");
              thread.setDaemon(true);
              return thread;
            });
    executor.scheduleAtFixedRate(
        this::safeFlushDue, periodMillis, periodMillis, TimeUnit.MILLISECONDS);
    return executor;
  }

  private void safeFlushDue() {
    try {
      flushDue();
    } catch (RuntimeException ex) {
      LOG.warn("L020DailyBattlePassCoalescer scheduled flush failed", ex);
    }
  }

  private record FlushedSnapshot(
      Session session,
      SessionAudience audience,
      String playerId,
      List<DailyMissionService.State> acceptedStates,
      List<DailyMissionService.State> changedStates,
      List<String> completedIds,
      Instant completedAt,
      Packet battlePassPacket) {}

  private static final class SessionBatch {
    private Session session;
    private final SessionAudience audience;
    private String playerId = "";
    private long firstDirtyAtMillis;
    private final LinkedHashMap<String, DailyMissionService.State> acceptedById =
        new LinkedHashMap<>();
    private final LinkedHashMap<String, DailyMissionService.State> changedById =
        new LinkedHashMap<>();
    private final LinkedHashSet<String> completedIds = new LinkedHashSet<>();
    private Instant completedAt = Instant.EPOCH;
    private Packet battlePassPacket;
    private long battlePassSeq = 0L;

    private SessionBatch(Session session, SessionAudience audience, long nowMillis) {
      this.session = session;
      this.audience = audience;
      this.firstDirtyAtMillis = nowMillis;
    }

    private boolean matchesAudience(SessionAudience other) {
      return other != null
          && audience.accountOid() == other.accountOid()
          && audience.characterOid() == other.characterOid()
          && audience.bindingEpoch() == other.bindingEpoch();
    }

    private boolean isDirty() {
      return !acceptedById.isEmpty()
          || !changedById.isEmpty()
          || !completedIds.isEmpty()
          || battlePassPacket != null;
    }

    private boolean isDue(long nowMillis, long windowMillis) {
      return isDirty() && (nowMillis - firstDirtyAtMillis) >= windowMillis;
    }

    private FlushedSnapshot toSnapshot() {
      return new FlushedSnapshot(
          session,
          audience,
          playerId,
          List.copyOf(acceptedById.values()),
          List.copyOf(changedById.values()),
          List.copyOf(completedIds),
          completedAt,
          battlePassPacket);
    }
  }
}
