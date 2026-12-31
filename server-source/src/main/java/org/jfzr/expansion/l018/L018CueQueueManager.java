// 【模块职责】提供 L018 确定性过场去重队列、FIFO 串行派发与断线重连安全恢复，联动演出锁防残留。
// 【上游入口与下游输出】上游承接 QuestCinematicDispatcher/Sink 事件与断线重连钩子；下游按序交付 Consumer 或 QuestCinematicSink。
// 【线程模型与不变量】按 characterId 分桶加锁；同局内相同 CueKey 仅入队一次，同时最多 1 个在途过场，断线必释锁。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整去重键或重连策略后运行 L018CueQueueAndTimelineTest 验证去重与解锁。

package org.jfzr.expansion.l018;

import java.time.Clock;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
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

  public record CueKey(
      long characterId,
      String dungeonRunId,
      String questId,
      When phase,
      String scriptId) {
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
    QUEUED,
    DISPATCHED,
    COMPLETED,
    RECOVERABLE,
    DISCARDED
  }

  public enum EnqueueOutcome {
    DISPATCHED,
    QUEUED,
    DUPLICATE,
    QUEUED_DISCONNECTED
  }

  public record QueuedCue(
      CueKey key,
      DispatchCue cue,
      boolean combatScene,
      long enqueuedAtMs,
      CueStatus status) {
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
      long characterId,
      boolean lockReleased,
      int discardedCount,
      List<QueuedCue> recoveredCues) {
    public ReconnectSummary {
      recoveredCues = List.copyOf(recoveredCues);
    }
  }

  private static final class CharacterQueueState {
    private final Set<CueKey> seenKeys = new HashSet<>();
    private final Deque<QueuedCue> pendingQueue = new ArrayDeque<>();
    private QueuedCue inFlight;
    private boolean disconnected;
  }

  private final L018CutsceneLockManager lockManager;
  private final Consumer<QueuedCue> dispatcher;
  private final Clock clock;
  private final long recoverableTtlMs;
  private final ConcurrentHashMap<Long, CharacterQueueState> states = new ConcurrentHashMap<>();

  public L018CueQueueManager(Consumer<QueuedCue> dispatcher) {
    this(L018CutsceneLockManager.shared(), dispatcher, Clock.systemUTC(), DEFAULT_RECOVERABLE_TTL_MS);
  }

  public L018CueQueueManager(
      L018CutsceneLockManager lockManager,
      Consumer<QueuedCue> dispatcher) {
    this(lockManager, dispatcher, Clock.systemUTC(), DEFAULT_RECOVERABLE_TTL_MS);
  }

  public L018CueQueueManager(
      L018CutsceneLockManager lockManager,
      Consumer<QueuedCue> dispatcher,
      Clock clock,
      long recoverableTtlMs) {
    this.lockManager = Objects.requireNonNull(lockManager, "lockManager");
    this.dispatcher = Objects.requireNonNull(dispatcher, "dispatcher");
    this.clock = Objects.requireNonNull(clock, "clock");
    if (recoverableTtlMs <= 0L) {
      throw new IllegalArgumentException("recoverableTtlMs must be positive");
    }
    this.recoverableTtlMs = recoverableTtlMs;
  }

  public static boolean isCombatPhase(When phase) {
    return phase == When.ENTER_SECTOR || phase == When.CLEAR_SECTOR || phase == When.KILL_NPC;
  }

  public EnqueueOutcome enqueue(long characterId, String dungeonRunId, DispatchCue cue) {
    Objects.requireNonNull(cue, "cue");
    return enqueue(characterId, dungeonRunId, cue, isCombatPhase(cue.phase()));
  }

  public EnqueueOutcome enqueue(
      long characterId,
      String dungeonRunId,
      DispatchCue cue,
      boolean combatScene) {
    Objects.requireNonNull(cue, "cue");
    CueKey key = new CueKey(characterId, dungeonRunId, cue.questId(), cue.phase(), cue.scriptId());
    CharacterQueueState state = states.computeIfAbsent(characterId, ignored -> new CharacterQueueState());
    QueuedCue toDispatch = null;
    EnqueueOutcome outcome;
    synchronized (state) {
      if (!state.seenKeys.add(key)) {
        return EnqueueOutcome.DUPLICATE;
      }
      CueStatus initialStatus = state.disconnected ? CueStatus.RECOVERABLE : CueStatus.QUEUED;
      QueuedCue entry = new QueuedCue(key, cue, combatScene, clock.millis(), initialStatus);
      if (state.disconnected) {
        state.pendingQueue.addLast(entry);
        return EnqueueOutcome.QUEUED_DISCONNECTED;
      }
      if (state.inFlight == null) {
        toDispatch = promoteToInFlight(state, entry);
        outcome = EnqueueOutcome.DISPATCHED;
      } else {
        state.pendingQueue.addLast(entry);
        outcome = EnqueueOutcome.QUEUED;
      }
    }
    if (toDispatch != null) {
      deliverSafely(characterId, toDispatch);
    }
    return outcome;
  }

  public Optional<QueuedCue> completeCurrent(long characterId) {
    CharacterQueueState state = states.get(characterId);
    if (state == null) {
      lockManager.release(characterId);
      return Optional.empty();
    }
    QueuedCue completed;
    QueuedCue nextToDispatch = null;
    synchronized (state) {
      if (state.inFlight == null) {
        lockManager.release(characterId);
        return Optional.empty();
      }
      completed = state.inFlight.withStatus(CueStatus.COMPLETED);
      state.inFlight = null;
      lockManager.release(characterId);
      if (!state.disconnected && !state.pendingQueue.isEmpty()) {
        nextToDispatch = promoteToInFlight(state, state.pendingQueue.removeFirst());
      }
    }
    if (nextToDispatch != null) {
      deliverSafely(characterId, nextToDispatch);
    }
    return Optional.of(completed);
  }

  public List<QueuedCue> onDisconnect(long characterId) {
    lockManager.onDisconnectOrStageExit(characterId);
    CharacterQueueState state = states.computeIfAbsent(characterId, ignored -> new CharacterQueueState());
    synchronized (state) {
      state.disconnected = true;
      var recoverable = new ArrayDeque<QueuedCue>();
      if (state.inFlight != null) {
        recoverable.addLast(state.inFlight.withStatus(CueStatus.RECOVERABLE));
        state.inFlight = null;
      }
      while (!state.pendingQueue.isEmpty()) {
        recoverable.addLast(state.pendingQueue.removeFirst().withStatus(CueStatus.RECOVERABLE));
      }
      state.pendingQueue.addAll(recoverable);
      return List.copyOf(state.pendingQueue);
    }
  }

  public ReconnectSummary onReconnect(long characterId) {
    boolean lockReleased = lockManager.onDisconnectOrStageExit(characterId);
    CharacterQueueState state = states.computeIfAbsent(characterId, ignored -> new CharacterQueueState());
    long nowMs = clock.millis();
    int discarded = 0;
    var recovered = new ArrayList<QueuedCue>();
    QueuedCue firstToDispatch = null;
    synchronized (state) {
      state.disconnected = false;
      var retained = new ArrayDeque<QueuedCue>();
      while (!state.pendingQueue.isEmpty()) {
        QueuedCue candidate = state.pendingQueue.removeFirst();
        if (shouldDiscardOnReconnect(candidate, nowMs)) {
          discarded++;
          continue;
        }
        QueuedCue queued = candidate.withStatus(CueStatus.QUEUED);
        retained.addLast(queued);
        recovered.add(queued);
      }
      state.pendingQueue.addAll(retained);
      if (state.inFlight == null && !state.pendingQueue.isEmpty()) {
        firstToDispatch = promoteToInFlight(state, state.pendingQueue.removeFirst());
      }
    }
    if (firstToDispatch != null) {
      deliverSafely(characterId, firstToDispatch);
    }
    return new ReconnectSummary(characterId, lockReleased || !lockManager.isLocked(characterId), discarded, recovered);
  }

  public void clearDungeonRun(long characterId, String dungeonRunId) {
    CharacterQueueState state = states.get(characterId);
    if (state == null) {
      return;
    }
    String normalized = dungeonRunId == null ? "" : dungeonRunId;
    synchronized (state) {
      state.seenKeys.removeIf(key -> normalized.equals(key.dungeonRunId()));
    }
  }

  public Optional<QueuedCue> inFlight(long characterId) {
    CharacterQueueState state = states.get(characterId);
    if (state == null) {
      return Optional.empty();
    }
    synchronized (state) {
      return Optional.ofNullable(state.inFlight);
    }
  }

  public List<QueuedCue> pendingSnapshot(long characterId) {
    CharacterQueueState state = states.get(characterId);
    if (state == null) {
      return List.of();
    }
    synchronized (state) {
      return List.copyOf(state.pendingQueue);
    }
  }

  public QuestCinematicSink asSink(
      Function<QuestCinematicSink.Context, String> runIdResolver,
      QuestCinematicSink downstream) {
    Objects.requireNonNull(runIdResolver, "runIdResolver");
    Objects.requireNonNull(downstream, "downstream");
    return (ctx, cue) -> {
      if (ctx == null || ctx.character() == null || cue == null) {
        return;
      }
      String runId = runIdResolver.apply(ctx);
      EnqueueOutcome outcome = enqueue(ctx.character().id(), runId, cue);
      if (outcome == EnqueueOutcome.DISPATCHED) {
        downstream.emit(ctx, cue);
      }
    };
  }

  private QueuedCue promoteToInFlight(CharacterQueueState state, QueuedCue entry) {
    QueuedCue dispatched = entry.withStatus(CueStatus.DISPATCHED);
    state.inFlight = dispatched;
    if (dispatched.combatScene()) {
      CueKey key = dispatched.key();
      lockManager.acquire(
          key.characterId(),
          key.dungeonRunId(),
          key.questId(),
          key.phase(),
          key.scriptId(),
          L018CutsceneLockManager.DEFAULT_LOCK_TIMEOUT_MS);
    }
    return dispatched;
  }

  private boolean shouldDiscardOnReconnect(QueuedCue candidate, long nowMs) {
    if (candidate.combatScene()) {
      return true;
    }
    return nowMs - candidate.enqueuedAtMs() > recoverableTtlMs;
  }

  private void deliverSafely(long characterId, QueuedCue dispatched) {
    try {
      dispatcher.accept(dispatched);
    } catch (RuntimeException failure) {
      log.warn(
          "[l018] Cinematic cue dispatch failed characterId={} quest={} script={}",
          characterId,
          dispatched.key().questId(),
          dispatched.key().scriptId(),
          failure);
      completeCurrent(characterId);
    }
  }
}
