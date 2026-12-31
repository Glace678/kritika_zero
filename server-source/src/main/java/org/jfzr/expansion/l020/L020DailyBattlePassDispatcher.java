/* 【模块职责】为每日待办与战令红点推送提供每会话短窗口脏位合帧调度器，并支持接入统一 L020FramePrivacyGuard 受众门禁。
 * 【上游入口与下游输出】L020DailyBattlePassPushModule 入队 0x8F32/0x0E58/0x5584/0xF95E；窗口到期或显式刷出时按序经隐私门禁投递至下发回调。
 * 【线程模型与不变量】按 sessionId 隔离批次并由批次锁保护；同一会话严格先推 0x8F32/0x0E58/0x5584，最后推合并后的单帧 0xF95E，0x5584 完成 ID 不丢不乱序。
 * 【安全修改指南（供人类与轻量 AI 阅读）】调整合帧窗口或刷出顺序后运行 L020DailyBattlePassPushTest 验证 10 连完成去重与多会话隔离。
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
import java.util.function.BiConsumer;
import java.util.function.Supplier;
import org.jfzr.expansion.l020.L020FramePrivacyGuard.AudienceSubject;
import org.jfzr.feature.DailyMissionService;
import org.jfzr.protocol.DailyMissionWire;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Per-session short-window coalescing dispatcher for daily todo and battle-pass push frames. */
public final class L020DailyBattlePassDispatcher implements AutoCloseable {
  public static final long DEFAULT_WINDOW_MILLIS = 50L;
  private static final Logger LOG = LoggerFactory.getLogger(L020DailyBattlePassDispatcher.class);

  private final long windowMillis;
  private final Clock clock;
  private final BiConsumer<Session, Packet> sender;
  private final L020FramePrivacyGuard privacyGuard;
  private final ConcurrentHashMap<String, SessionBatch> batches = new ConcurrentHashMap<>();
  private final ScheduledExecutorService scheduler;

  public L020DailyBattlePassDispatcher(BiConsumer<Session, Packet> sender) {
    this(DEFAULT_WINDOW_MILLIS, Clock.systemUTC(), sender, true, null);
  }

  public L020DailyBattlePassDispatcher(
      long windowMillis, Clock clock, BiConsumer<Session, Packet> sender, boolean autoSchedule) {
    this(windowMillis, clock, sender, autoSchedule, null);
  }

  public L020DailyBattlePassDispatcher(
      long windowMillis,
      Clock clock,
      BiConsumer<Session, Packet> sender,
      boolean autoSchedule,
      L020FramePrivacyGuard privacyGuard) {
    if (windowMillis < 0L) {
      throw new IllegalArgumentException("windowMillis must be >= 0");
    }
    this.windowMillis = windowMillis;
    this.clock = Objects.requireNonNull(clock, "clock");
    this.sender = Objects.requireNonNull(sender, "sender");
    this.privacyGuard = privacyGuard;
    this.scheduler = autoSchedule ? startScheduler(Math.max(10L, windowMillis)) : null;
  }

  public long windowMillis() {
    return windowMillis;
  }

  public L020FramePrivacyGuard privacyGuard() {
    return privacyGuard;
  }

  public int pendingSessionCount() {
    return batches.size();
  }

  public void enqueueAccepted(Session session, List<DailyMissionService.State> acceptedStates) {
    if (session == null || acceptedStates == null || acceptedStates.isEmpty()) {
      return;
    }
    AudienceSubject capturedSubject = captureSubject(session);
    SessionBatch batch = batchFor(session);
    long nowMillis = clock.millis();
    synchronized (batch) {
      batch.session = session;
      batch.audienceSubject = capturedSubject;
      batch.markDirty(nowMillis);
      for (DailyMissionService.State state : acceptedStates) {
        if (state != null) {
          batch.acceptedById.put(state.id(), state);
        }
      }
    }
  }

  public void enqueueDailyChange(
      Session session,
      String playerId,
      List<DailyMissionService.State> changedStates,
      List<String> completedIds,
      Instant completedAt,
      Supplier<Packet> battlePassSupplier) {
    if (session == null) {
      return;
    }
    boolean hasChanged = changedStates != null && !changedStates.isEmpty();
    boolean hasCompleted = completedIds != null && !completedIds.isEmpty();
    boolean hasBattlePass = battlePassSupplier != null;
    if (!hasChanged && !hasCompleted && !hasBattlePass) {
      return;
    }
    AudienceSubject capturedSubject = captureSubject(session);
    SessionBatch batch = batchFor(session);
    long nowMillis = clock.millis();
    synchronized (batch) {
      batch.session = session;
      batch.audienceSubject = capturedSubject;
      batch.markDirty(nowMillis);
      applyChangeLocked(batch, playerId, changedStates, completedIds, completedAt, battlePassSupplier);
    }
  }

  public int flushSession(String sessionId) {
    if (sessionId == null || sessionId.isBlank()) {
      return 0;
    }
    SessionBatch batch = batches.remove(sessionId);
    if (batch == null) {
      return 0;
    }
    return dispatchSnapshot(batch.drain());
  }

  public int flushDue() {
    long nowMillis = clock.millis();
    int emitted = 0;
    for (String sessionId : List.copyOf(batches.keySet())) {
      SessionBatch batch = batches.get(sessionId);
      if (batch == null || !batch.isDue(nowMillis, windowMillis)) {
        continue;
      }
      if (batches.remove(sessionId, batch)) {
        emitted += dispatchSnapshot(batch.drain());
      }
    }
    return emitted;
  }

  public int flushAll() {
    int emitted = 0;
    for (String sessionId : List.copyOf(batches.keySet())) {
      emitted += flushSession(sessionId);
    }
    return emitted;
  }

  public void clearSession(String sessionId) {
    if (sessionId != null && !sessionId.isBlank()) {
      batches.remove(sessionId);
    }
  }

  @Override
  public void close() {
    if (scheduler != null) {
      scheduler.shutdownNow();
    }
    batches.clear();
  }

  private AudienceSubject captureSubject(Session session) {
    if (privacyGuard == null) {
      return null;
    }
    return privacyGuard.currentSubject(session);
  }

  private SessionBatch batchFor(Session session) {
    String key = session.id();
    if (key == null || key.isBlank()) {
      throw new IllegalArgumentException("Session id must not be blank");
    }
    return batches.computeIfAbsent(key, ignored -> new SessionBatch(session));
  }

  private void applyChangeLocked(
      SessionBatch batch,
      String playerId,
      List<DailyMissionService.State> changedStates,
      List<String> completedIds,
      Instant completedAt,
      Supplier<Packet> battlePassSupplier) {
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
      batch.completedAt = completedAt == null ? clock.instant() : completedAt;
    }
    if (battlePassSupplier != null) {
      batch.battlePassSupplier = battlePassSupplier;
    }
  }

  private int dispatchSnapshot(FlushedSnapshot snapshot) {
    if (snapshot == null || snapshot.session == null) {
      return 0;
    }
    List<Packet> orderedFrames = new ArrayList<>(4);
    if (!snapshot.acceptedStates.isEmpty()) {
      orderedFrames.add(DailyMissionWire.accepted(snapshot.acceptedStates));
    }
    if (!snapshot.changedStates.isEmpty()) {
      orderedFrames.add(ActiveDailyTodoCodec.encode(snapshot.playerId, snapshot.changedStates));
    }
    if (!snapshot.completedIds.isEmpty()) {
      orderedFrames.add(DailyMissionWire.complete(snapshot.completedIds, snapshot.completedAt));
    }
    if (snapshot.battlePassSupplier != null) {
      Packet syncPacket = snapshot.battlePassSupplier.get();
      if (syncPacket != null) {
        orderedFrames.add(syncPacket);
      }
    }
    int delivered = 0;
    for (Packet packet : orderedFrames) {
      if (privacyGuard != null) {
        if (privacyGuard.guardedSend(snapshot.session, snapshot.audienceSubject, packet, sender)) {
          delivered++;
        }
      } else {
        sender.accept(snapshot.session, packet);
        delivered++;
      }
    }
    return delivered;
  }

  private ScheduledExecutorService startScheduler(long periodMillis) {
    ScheduledExecutorService executor =
        Executors.newSingleThreadScheduledExecutor(
            runnable -> {
              Thread thread = new Thread(runnable, "l020-daily-battlepass-push");
              thread.setDaemon(true);
              return thread;
            });
    executor.scheduleAtFixedRate(this::safeFlushDue, periodMillis, periodMillis, TimeUnit.MILLISECONDS);
    return executor;
  }

  private void safeFlushDue() {
    try {
      flushDue();
    } catch (RuntimeException ex) {
      LOG.warn("L020DailyBattlePassDispatcher scheduled flush failed", ex);
    }
  }

  private record FlushedSnapshot(
      Session session,
      AudienceSubject audienceSubject,
      String playerId,
      List<DailyMissionService.State> acceptedStates,
      List<DailyMissionService.State> changedStates,
      List<String> completedIds,
      Instant completedAt,
      Supplier<Packet> battlePassSupplier) {}

  private static final class SessionBatch {
    private Session session;
    private AudienceSubject audienceSubject;
    private String playerId = "";
    private long firstDirtyAtMillis = -1L;
    private final LinkedHashMap<String, DailyMissionService.State> acceptedById =
        new LinkedHashMap<>();
    private final LinkedHashMap<String, DailyMissionService.State> changedById =
        new LinkedHashMap<>();
    private final LinkedHashSet<String> completedIds = new LinkedHashSet<>();
    private Instant completedAt = Instant.EPOCH;
    private Supplier<Packet> battlePassSupplier;

    private SessionBatch(Session session) {
      this.session = session;
    }

    private void markDirty(long nowMillis) {
      if (firstDirtyAtMillis < 0L) {
        firstDirtyAtMillis = nowMillis;
      }
    }

    private synchronized boolean isDue(long nowMillis, long windowMillis) {
      return firstDirtyAtMillis >= 0L && (nowMillis - firstDirtyAtMillis) >= windowMillis;
    }

    private synchronized FlushedSnapshot drain() {
      FlushedSnapshot snapshot =
          new FlushedSnapshot(
              session,
              audienceSubject,
              playerId,
              List.copyOf(acceptedById.values()),
              List.copyOf(changedById.values()),
              List.copyOf(completedIds),
              completedAt,
              battlePassSupplier);
      acceptedById.clear();
      changedById.clear();
      completedIds.clear();
      battlePassSupplier = null;
      audienceSubject = null;
      firstDirtyAtMillis = -1L;
      return snapshot;
    }
  }
}
