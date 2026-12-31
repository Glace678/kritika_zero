// 【模块职责】提供 L018 确定性过场去重队列、FIFO 串行派发与断线重连安全恢复，联动演出锁防残留。
// 【上游入口与下游输出】上游承接 QuestCinematicDispatcher/Sink 事件与断线重连钩子；下游按序交付 Consumer 或 QuestCinematicSink。
// 【线程模型与不变量】按 characterId 分桶加锁；同局内相同 CueKey 仅入队一次，同时最多 1 个在途过场，断线必释锁。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整去重键或重连策略后运行 L018CueQueueAndTimelineTest 验证去重与解锁。

package org.jfzr.expansion.l018;

import java.time.Clock;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.function.Function;
import org.jfzr.world.quest.QuestCinematicDispatcher.DispatchCue;
import org.jfzr.world.quest.QuestCinematicSink;
import org.jfzr.world.quest.QuestSceneIndex.When;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class L018CueQueueManager {
  private static final Logger log = LoggerFactory.getLogger(L018CueQueueManager.class);
  public static final long DEFAULT_RECOVERABLE_TTL_MS = 300_000L;
  public static final long DEFAULT_TOWN_SEEN_TTL_MS = 10_000L;
  public static final int DEFAULT_MAX_PENDING_PER_CHARACTER = 32;
  private static final int MAX_SEEN_KEYS_PER_CHARACTER = 256;

  public record CueKey(
      long characterId, String dungeonRunId, String questId, When phase, String scriptId) {
    public CueKey {
      if (characterId <= 0L) {
        throw new IllegalArgumentException("characterId must be positive");
      }
      dungeonRunId = dungeonRunId == null ? "" : dungeonRunId;
      if (questId == null || questId.isBlank()) {
        throw new IllegalArgumentException("Missing questId");
      }
      Objects.requireNonNull(phase, "phase");
      if (scriptId == null || scriptId.isBlank()) {
        throw new IllegalArgumentException("Missing scriptId");
      }
    }
  }

  public enum CueStatus {
    QUEUED, DISPATCHED, COMPLETED, RECOVERABLE, DISCARDED
  }

  public enum EnqueueOutcome {
    DISPATCHED, QUEUED, DUPLICATE, QUEUED_DISCONNECTED, QUEUE_FULL
  }

  public record QueuedCue(
      CueKey key, DispatchCue cue, boolean combatScene, long enqueuedAtMs, CueStatus status) {
    public QueuedCue {
      Objects.requireNonNull(key, "key");
      Objects.requireNonNull(cue, "cue");
      Objects.requireNonNull(status, "status");
    }

    public QueuedCue withStatus(CueStatus nextStatus) {
      return new QueuedCue(key, cue, combatScene, enqueuedAtMs, nextStatus);
    }
  }

  public record ReconnectSummary(
      long characterId, boolean lockReleased, int discardedCount, List<QueuedCue> recoveredCues) {
    public ReconnectSummary {
      recoveredCues = List.copyOf(recoveredCues);
    }
  }

  private record PendingEntry(QueuedCue queuedCue, Consumer<QueuedCue> deliveryCallback) {
    private PendingEntry withStatus(CueStatus nextStatus) {
      return new PendingEntry(queuedCue.withStatus(nextStatus), deliveryCallback);
    }
  }

  private static final class CharacterQueueState {
    private final LinkedHashMap<CueKey, Long> seenKeys = new LinkedHashMap<>();
    private final Deque<PendingEntry> pendingQueue = new ArrayDeque<>();
    private PendingEntry inFlight;
    private long inFlightSinceMs;
    private boolean disconnected;
    private boolean evicted;
  }

  private final L018CutsceneLockManager_PR874 lockManager;
  private final Consumer<QueuedCue> dispatcher;
  private final Clock clock;
  private final long recoverableTtlMs;
  private final long townSeenTtlMs;
  private final int maxPendingPerCharacter;
  private final ConcurrentHashMap<Long, CharacterQueueState> states = new ConcurrentHashMap<>();

  public L018CueQueueManager(
      L018CutsceneLockManager_PR874 lockManager, Consumer<QueuedCue> dispatcher) {
    this(lockManager, dispatcher, Clock.systemUTC(), DEFAULT_RECOVERABLE_TTL_MS);
  }

  public L018CueQueueManager(
      L018CutsceneLockManager_PR874 lockManager,
      Consumer<QueuedCue> dispatcher,
      Clock clock,
      long recoverableTtlMs) {
    this(
        lockManager, dispatcher, clock, recoverableTtlMs,
        DEFAULT_TOWN_SEEN_TTL_MS, DEFAULT_MAX_PENDING_PER_CHARACTER);
  }

  public L018CueQueueManager(
      L018CutsceneLockManager_PR874 lockManager,
      Consumer<QueuedCue> dispatcher,
      Clock clock,
      long recoverableTtlMs,
      long townSeenTtlMs,
      int maxPendingPerCharacter) {
    this.lockManager = Objects.requireNonNull(lockManager, "lockManager");
    this.dispatcher = Objects.requireNonNull(dispatcher, "dispatcher");
    this.clock = Objects.requireNonNull(clock, "clock");
    if (recoverableTtlMs <= 0L || townSeenTtlMs <= 0L || maxPendingPerCharacter <= 0) {
      throw new IllegalArgumentException("TTL and queue capacity parameters must be positive");
    }
    this.recoverableTtlMs = recoverableTtlMs;
    this.townSeenTtlMs = townSeenTtlMs;
    this.maxPendingPerCharacter = maxPendingPerCharacter;
  }

  public static boolean isCombatPhase(When phase) {
    return phase == When.ENTER_SECTOR || phase == When.CLEAR_SECTOR || phase == When.KILL_NPC;
  }

  public EnqueueOutcome enqueue(long characterId, String dungeonRunId, DispatchCue cue) {
    Objects.requireNonNull(cue, "cue");
    return enqueue(characterId, dungeonRunId, cue, isCombatPhase(cue.phase()));
  }

  public EnqueueOutcome enqueue(
      long characterId, String dungeonRunId, DispatchCue cue, boolean combatScene) {
    return enqueueWithCallback(characterId, dungeonRunId, cue, combatScene, dispatcher);
  }

  private record EnqueueLockedResult(EnqueueOutcome outcome, PendingEntry toDispatch) {}

  private EnqueueOutcome enqueueWithCallback(
      long characterId, String dungeonRunId, DispatchCue cue,
      boolean combatScene, Consumer<QueuedCue> deliveryCallback) {
    Objects.requireNonNull(cue, "cue");
    CueKey key = new CueKey(characterId, dungeonRunId, cue.questId(), cue.phase(), cue.scriptId());
    EnqueueLockedResult result = null;
    while (result == null) {
      CharacterQueueState state =
          states.computeIfAbsent(characterId, ignored -> new CharacterQueueState());
      synchronized (state) {
        if (!state.evicted) {
          result = enqueueLocked(characterId, state, key, cue, combatScene, deliveryCallback);
        }
      }
    }
    if (result.toDispatch() != null) {
      deliverSafely(characterId, result.toDispatch());
    }
    return result.outcome();
  }

  private EnqueueLockedResult enqueueLocked(
      long characterId, CharacterQueueState state, CueKey key, DispatchCue cue,
      boolean combatScene, Consumer<QueuedCue> deliveryCallback) {
    long nowMs = clock.millis();
    reclaimExpiredInFlight(characterId, state, nowMs);
    pruneSeenKeys(state, nowMs);
    if (state.seenKeys.containsKey(key)) {
      return new EnqueueLockedResult(EnqueueOutcome.DUPLICATE, null);
    }
    PendingEntry promotedPending = promotePendingIfIdle(state, nowMs);
    boolean willQueue = state.disconnected || state.inFlight != null;
    if (willQueue && state.pendingQueue.size() >= maxPendingPerCharacter) {
      return new EnqueueLockedResult(EnqueueOutcome.QUEUE_FULL, promotedPending);
    }
    recordSeenKey(state, key, nowMs);
    CueStatus status = state.disconnected ? CueStatus.RECOVERABLE : CueStatus.QUEUED;
    var entry = new PendingEntry(new QueuedCue(key, cue, combatScene, nowMs, status), deliveryCallback);
    if (state.disconnected) {
      state.pendingQueue.addLast(entry);
      return new EnqueueLockedResult(EnqueueOutcome.QUEUED_DISCONNECTED, null);
    }
    if (state.inFlight == null) {
      return new EnqueueLockedResult(EnqueueOutcome.DISPATCHED, promoteToInFlight(state, entry, nowMs));
    }
    state.pendingQueue.addLast(entry);
    return new EnqueueLockedResult(EnqueueOutcome.QUEUED, promotedPending);
  }

  public Optional<QueuedCue> completeCurrent(long characterId) {
    CharacterQueueState state = states.get(characterId);
    if (state == null) {
      lockManager.release(characterId);
      return Optional.empty();
    }
    QueuedCue completed = null;
    PendingEntry nextToDispatch = null;
    synchronized (state) {
      if (state.evicted) {
        lockManager.release(characterId);
        return Optional.empty();
      }
      long nowMs = clock.millis();
      reclaimExpiredInFlight(characterId, state, nowMs);
      if (state.inFlight != null) {
        completed = state.inFlight.queuedCue().withStatus(CueStatus.COMPLETED);
        state.inFlight = null;
        state.inFlightSinceMs = 0L;
      }
      lockManager.release(characterId);
      nextToDispatch = promotePendingIfIdle(state, nowMs);
    }
    if (nextToDispatch != null) {
      deliverSafely(characterId, nextToDispatch);
    }
    return Optional.ofNullable(completed);
  }

  public List<QueuedCue> onDisconnect(long characterId) {
    CharacterQueueState state = states.get(characterId);
    if (state == null) {
      lockManager.releaseOnDisconnect(characterId);
      return List.of();
    }
    synchronized (state) {
      lockManager.releaseOnDisconnect(characterId);
      if (state.evicted) {
        return List.of();
      }
      state.disconnected = true;
      var recoverable = new ArrayDeque<PendingEntry>();
      if (state.inFlight != null) {
        recoverable.addLast(state.inFlight.withStatus(CueStatus.RECOVERABLE));
        state.inFlight = null;
        state.inFlightSinceMs = 0L;
      }
      while (!state.pendingQueue.isEmpty()) {
        recoverable.addLast(state.pendingQueue.removeFirst().withStatus(CueStatus.RECOVERABLE));
      }
      state.pendingQueue.addAll(recoverable);
      if (state.pendingQueue.isEmpty()) {
        evictState(characterId, state);
        return List.of();
      }
      return snapshotQueuedCues(state.pendingQueue);
    }
  }

  public ReconnectSummary onReconnect(long characterId) {
    CharacterQueueState state = states.get(characterId);
    if (state == null) {
      boolean released = lockManager.releaseOnDisconnect(characterId);
      return new ReconnectSummary(
          characterId, released || !lockManager.isLocked(characterId), 0, List.of());
    }
    long nowMs = clock.millis();
    int discarded = 0;
    var recovered = new ArrayList<QueuedCue>();
    PendingEntry firstToDispatch = null;
    boolean lockReleased;
    synchronized (state) {
      lockReleased = lockManager.releaseOnDisconnect(characterId);
      if (state.evicted) {
        return new ReconnectSummary(
            characterId, lockReleased || !lockManager.isLocked(characterId), 0, List.of());
      }
      state.disconnected = false;
      pruneSeenKeys(state, nowMs);
      var retained = new ArrayDeque<PendingEntry>();
      discarded += collectReconnectEntry(state.inFlight, nowMs, retained, recovered);
      state.inFlight = null;
      state.inFlightSinceMs = 0L;
      while (!state.pendingQueue.isEmpty()) {
        discarded +=
            collectReconnectEntry(state.pendingQueue.removeFirst(), nowMs, retained, recovered);
      }
      state.pendingQueue.addAll(retained);
      firstToDispatch = promotePendingIfIdle(state, nowMs);
      if (state.inFlight == null && state.pendingQueue.isEmpty() && state.seenKeys.isEmpty()) {
        evictState(characterId, state);
      }
    }
    if (firstToDispatch != null) {
      deliverSafely(characterId, firstToDispatch);
    }
    return new ReconnectSummary(
        characterId, lockReleased || !lockManager.isLocked(characterId), discarded, recovered);
  }

  public void clearDungeonRun(long characterId, String dungeonRunId) {
    CharacterQueueState state = states.get(characterId);
    if (state == null) {
      return;
    }
    String normalized = dungeonRunId == null ? "" : dungeonRunId;
    synchronized (state) {
      if (state.evicted) {
        return;
      }
      state.seenKeys.keySet().removeIf(key -> normalized.equals(key.dungeonRunId()));
    }
  }

  public Optional<QueuedCue> inFlight(long characterId) {
    CharacterQueueState state = states.get(characterId);
    if (state == null) {
      lockManager.releaseIfExpired(characterId);
      return Optional.empty();
    }
    synchronized (state) {
      if (state.evicted) {
        lockManager.releaseIfExpired(characterId);
        return Optional.empty();
      }
      reclaimExpiredInFlight(characterId, state, clock.millis());
      return state.inFlight == null ? Optional.empty() : Optional.of(state.inFlight.queuedCue());
    }
  }

  public List<QueuedCue> pendingSnapshot(long characterId) {
    CharacterQueueState state = states.get(characterId);
    if (state == null) {
      return List.of();
    }
    synchronized (state) {
      if (state.evicted) {
        return List.of();
      }
      return snapshotQueuedCues(state.pendingQueue);
    }
  }

  public int trackedCharacterCount() {
    return states.size();
  }

  public QuestCinematicSink asSink(
      Function<QuestCinematicSink.Context, String> runIdResolver, QuestCinematicSink downstream) {
    Objects.requireNonNull(runIdResolver, "runIdResolver");
    Objects.requireNonNull(downstream, "downstream");
    return (ctx, cue) -> {
      if (ctx == null || ctx.character() == null || cue == null) {
        return;
      }
      enqueueWithCallback(
          ctx.character().id(), runIdResolver.apply(ctx), cue, isCombatPhase(cue.phase()),
          dispatched -> downstream.emit(ctx, dispatched.cue()));
    };
  }

  private int collectReconnectEntry(
      PendingEntry candidate, long nowMs, Deque<PendingEntry> retained, List<QueuedCue> recovered) {
    if (candidate == null) {
      return 0;
    }
    if (shouldDiscardOnReconnect(candidate.queuedCue(), nowMs)) {
      return 1;
    }
    PendingEntry queued = candidate.withStatus(CueStatus.QUEUED);
    retained.addLast(queued);
    recovered.add(queued.queuedCue());
    return 0;
  }

  private PendingEntry promotePendingIfIdle(CharacterQueueState state, long nowMs) {
    if (state.disconnected || state.inFlight != null || state.pendingQueue.isEmpty()) {
      return null;
    }
    return promoteToInFlight(state, state.pendingQueue.removeFirst(), nowMs);
  }

  private PendingEntry promoteToInFlight(CharacterQueueState state, PendingEntry entry, long nowMs) {
    PendingEntry dispatched = entry.withStatus(CueStatus.DISPATCHED);
    state.inFlight = dispatched;
    state.inFlightSinceMs = nowMs;
    if (dispatched.queuedCue().combatScene()) {
      CueKey key = dispatched.queuedCue().key();
      lockManager.acquire(
          key.characterId(), key.dungeonRunId(), key.questId(), key.phase(), key.scriptId(),
          L018CutsceneLockManager_PR874.DEFAULT_LOCK_TIMEOUT_MS);
    }
    return dispatched;
  }

  private void reclaimExpiredInFlight(long characterId, CharacterQueueState state, long nowMs) {
    boolean lockExpired = lockManager.releaseIfExpired(characterId);
    if (state.inFlight == null) {
      return;
    }
    boolean timedOut =
        nowMs - state.inFlightSinceMs >= L018CutsceneLockManager_PR874.DEFAULT_LOCK_TIMEOUT_MS;
    if (lockExpired || timedOut) {
      lockManager.release(characterId);
      state.inFlight = null;
      state.inFlightSinceMs = 0L;
    }
  }

  private void pruneSeenKeys(CharacterQueueState state, long nowMs) {
    state.seenKeys.entrySet().removeIf(entry ->
        entry.getKey().dungeonRunId().isEmpty()
            && nowMs - entry.getValue() >= townSeenTtlMs
            && !isKeyActive(state, entry.getKey()));
  }

  private void recordSeenKey(CharacterQueueState state, CueKey key, long nowMs) {
    state.seenKeys.put(key, nowMs);
    if (state.seenKeys.size() <= MAX_SEEN_KEYS_PER_CHARACTER) {
      return;
    }
    Iterator<CueKey> iterator = state.seenKeys.keySet().iterator();
    while (state.seenKeys.size() > MAX_SEEN_KEYS_PER_CHARACTER && iterator.hasNext()) {
      if (!isKeyActive(state, iterator.next())) {
        iterator.remove();
      }
    }
  }

  private static boolean isKeyActive(CharacterQueueState state, CueKey key) {
    if (state.inFlight != null && key.equals(state.inFlight.queuedCue().key())) {
      return true;
    }
    return state.pendingQueue.stream().anyMatch(p -> key.equals(p.queuedCue().key()));
  }

  private void evictState(long characterId, CharacterQueueState state) {
    state.evicted = true;
    states.remove(characterId, state);
  }

  private static List<QueuedCue> snapshotQueuedCues(Deque<PendingEntry> entries) {
    return entries.stream().map(PendingEntry::queuedCue).toList();
  }

  private boolean shouldDiscardOnReconnect(QueuedCue candidate, long nowMs) {
    return candidate.combatScene() || nowMs - candidate.enqueuedAtMs() > recoverableTtlMs;
  }

  private void deliverSafely(long characterId, PendingEntry initial) {
    PendingEntry current = initial;
    while (current != null) {
      try {
        current.deliveryCallback().accept(current.queuedCue());
        return;
      } catch (RuntimeException failure) {
        CueKey key = current.queuedCue().key();
        log.warn(
            "[l018] Cinematic cue dispatch failed characterId={} quest={} script={}",
            characterId, key.questId(), key.scriptId(), failure);
        current = failCurrentAndPromoteNext(characterId, key);
      }
    }
  }

  private PendingEntry failCurrentAndPromoteNext(long characterId, CueKey failedKey) {
    CharacterQueueState state = states.get(characterId);
    if (state == null) {
      lockManager.release(characterId);
      return null;
    }
    synchronized (state) {
      if (state.evicted || state.inFlight == null) {
        lockManager.release(characterId);
        return null;
      }
      if (!failedKey.equals(state.inFlight.queuedCue().key())) {
        return null;
      }
      state.inFlight = null;
      state.inFlightSinceMs = 0L;
      lockManager.release(characterId);
      return promotePendingIfIdle(state, clock.millis());
    }
  }
}
