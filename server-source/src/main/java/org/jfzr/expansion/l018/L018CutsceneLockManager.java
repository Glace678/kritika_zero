// 【模块职责】维护 L018 唯一权威过场锁状态机、无敌保护、惰性硬超时回收与周期巡检，统一供组队、战斗、队列与传送守卫共享。
// 【上游入口与下游输出】L018PartyCutsceneCoordinator、L018CueQueueManager 与 QuestCinematicDispatcher 写入锁态；战斗与村庄传送守卫只读校验并触发惰性过期回收。
// 【线程模型与不变量】ConcurrentHashMap 搭配单角色 Entry 同步锁保证迁移原子性；hardDeadlineMs 受硬超时上限约束，畸形帧绝不延长期限。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改后运行 python3 server-source/build.py 与全部 6 组 L018*Test 校验跨模块联动与超时不变量。

package org.jfzr.expansion.l018;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.Collection;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import java.util.function.LongSupplier;
import java.util.function.Predicate;
import org.jfzr.session.Session;
import org.jfzr.world.quest.QuestCinematicDispatcher;
import org.jfzr.world.quest.QuestCinematicSink;
import org.jfzr.world.quest.QuestSceneIndex.When;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Unified authoritative per-character cutscene lock and invulnerability manager for L018. */
public final class L018CutsceneLockManager implements AutoCloseable {
  private static final Logger log = LoggerFactory.getLogger(L018CutsceneLockManager.class);

  public static final long MAX_HARD_TIMEOUT_MS = 120_000L;
  public static final long DEFAULT_LOCK_TIMEOUT_MS = MAX_HARD_TIMEOUT_MS;
  public static final long DEFAULT_DURATION_MS = 30_000L;
  public static final long GRACE_MS = 3_000L;
  public static final int MIN_ACK_PAYLOAD_BYTES = 4;
  public static final int MAX_ACK_PAYLOAD_BYTES = 256;
  public static final byte ACK_MAGIC = 0x4C;
  public static final byte ACK_VERSION = 0x18;
  public static final byte ACK_ACTION_END = 0x01;
  public static final byte ACK_ACTION_SKIP = 0x02;

  private static final String DEFAULT_LOCK_TAG = "l018-lock";
  private static final L018CutsceneLockManager SHARED = new L018CutsceneLockManager();

  public enum LockState {
    IDLE,
    LOCKED_INVINCIBLE,
    RELEASED
  }

  public record CutsceneLock(
      long characterId,
      String dungeonRunId,
      long sectorGeneration,
      String questId,
      String scriptId,
      long startedAtMs,
      long hardDeadlineMs,
      boolean invincibleActive) {
    public CutsceneLock {
      if (characterId <= 0L) {
        throw new IllegalArgumentException("characterId must be positive");
      }
      if (sectorGeneration < 0L) {
        throw new IllegalArgumentException("sectorGeneration must be non-negative");
      }
      requireNonBlank(scriptId, "scriptId");
      if (startedAtMs < 0L || hardDeadlineMs < startedAtMs) {
        throw new IllegalArgumentException("invalid lock timing window");
      }
      dungeonRunId = dungeonRunId == null ? "" : dungeonRunId;
      questId = questId == null ? "" : questId;
    }

    CutsceneLock released() {
      return new CutsceneLock(
          characterId, dungeonRunId, sectorGeneration, questId, scriptId, startedAtMs, hardDeadlineMs, false);
    }
  }

  private static final class Entry {
    LockState state = LockState.IDLE;
    CutsceneLock lock;
    long malformedAckCount;
  }

  private final ConcurrentHashMap<Long, Entry> entries = new ConcurrentHashMap<>();
  private final LongSupplier clockMs;
  private final AtomicLong totalMalformedAcks = new AtomicLong();
  private final AtomicLong totalTimeoutReclaims = new AtomicLong();
  private final Object sweepMonitor = new Object();
  private ScheduledExecutorService sweepExecutor;
  private ScheduledFuture<?> sweepTask;

  public L018CutsceneLockManager() {
    this(System::currentTimeMillis);
  }

  public L018CutsceneLockManager(LongSupplier clockMs) {
    this.clockMs = Objects.requireNonNull(clockMs, "clockMs");
  }

  public L018CutsceneLockManager(Clock clock) {
    this(Objects.requireNonNull(clock, "clock")::millis);
  }

  public static L018CutsceneLockManager shared() {
    return SHARED;
  }

  public CutsceneLock enterCutscene(
      long characterId, String dungeonRunId, long sectorGeneration,
      String questId, String scriptId, long authoredDurationMs) {
    return enterCutscene(
        characterId, dungeonRunId, sectorGeneration, questId, scriptId, authoredDurationMs, clockMs.getAsLong());
  }

  public CutsceneLock enterCutscene(
      long characterId, String dungeonRunId, long sectorGeneration,
      String questId, String scriptId, long authoredDurationMs, long nowMs) {
    requireNonBlank(dungeonRunId, "dungeonRunId");
    if (nowMs < 0L) {
      throw new IllegalArgumentException("nowMs must be non-negative");
    }
    long hardDeadlineMs = computeHardDeadlineMs(nowMs, authoredDurationMs);
    CutsceneLock nextLock = new CutsceneLock(
        characterId, dungeonRunId, sectorGeneration, questId, scriptId, nowMs, hardDeadlineMs, true);
    return installLock(characterId, nextLock, true, nowMs);
  }

  public CutsceneLock acquire(
      long characterId, String dungeonRunId, String scriptId, long lockedAtMs, long hardDeadlineMs) {
    requireNonBlank(dungeonRunId, "dungeonRunId");
    CutsceneLock nextLock =
        new CutsceneLock(characterId, dungeonRunId, 0L, "", scriptId, lockedAtMs, hardDeadlineMs, true);
    return installLock(characterId, nextLock, false, lockedAtMs);
  }

  public CutsceneLock acquire(
      long characterId, String dungeonRunId, String questId, When phase, String scriptId, long maxDurationMs) {
    requireNonBlank(questId, "questId");
    Objects.requireNonNull(phase, "phase");
    long startedAtMs = Math.max(0L, clockMs.getAsLong());
    long clampedDuration = Math.min(Math.max(1L, maxDurationMs), DEFAULT_LOCK_TIMEOUT_MS);
    long hardDeadlineMs = saturatingAdd(startedAtMs, clampedDuration);
    CutsceneLock nextLock = new CutsceneLock(
        characterId, dungeonRunId, 0L, questId, scriptId, startedAtMs, hardDeadlineMs, true);
    return installLock(characterId, nextLock, false, startedAtMs);
  }

  public CutsceneLock acquire(long characterId, long nowMs, long durationMs) {
    if (durationMs <= 0L) {
      throw new IllegalArgumentException("durationMs must be positive");
    }
    long hardDeadlineMs = saturatingAdd(nowMs, durationMs);
    CutsceneLock nextLock = new CutsceneLock(
        characterId, DEFAULT_LOCK_TAG, 0L, "", DEFAULT_LOCK_TAG, nowMs, hardDeadlineMs, true);
    return installLock(characterId, nextLock, false, nowMs);
  }

  public void acquireAll(
      Collection<Integer> characterIds, String dungeonRunId, String scriptId,
      long lockedAtMs, long hardDeadlineMs) {
    if (characterIds == null || characterIds.isEmpty()) {
      throw new IllegalArgumentException("characterIds must not be empty");
    }
    requireNonBlank(dungeonRunId, "dungeonRunId");
    requireNonBlank(scriptId, "scriptId");
    if (lockedAtMs < 0L || hardDeadlineMs < lockedAtMs) {
      throw new IllegalArgumentException("invalid lock timing window");
    }
    for (Integer id : characterIds) {
      if (id == null || id <= 0) {
        throw new IllegalArgumentException("characterId must be positive");
      }
    }
    for (Integer id : characterIds) {
      acquire(id, dungeonRunId, scriptId, lockedAtMs, hardDeadlineMs);
    }
  }

  public boolean acknowledgeEndOrSkip(
      long characterId, String dungeonRunId, String scriptId, byte[] rawPayload) {
    return acknowledgeEndOrSkip(characterId, dungeonRunId, scriptId, rawPayload, clockMs.getAsLong());
  }

  public boolean acknowledgeEndOrSkip(
      long characterId, String dungeonRunId, String scriptId, byte[] rawPayload, long nowMs) {
    return withEntry(characterId, false, entry -> {
      if (expireIfDue(entry, nowMs) || !isActiveEntry(entry)) {
        return false;
      }
      if (!isValidAckFrame(entry.lock, dungeonRunId, scriptId, rawPayload)) {
        entry.malformedAckCount++;
        totalMalformedAcks.incrementAndGet();
        log.warn(
            "[l018] Rejected malformed cutscene ack charId={} run={} script={} payloadLen={}",
            characterId, dungeonRunId, scriptId, rawPayload == null ? -1 : rawPayload.length);
        return false;
      }
      releaseEntry(entry);
      return true;
    });
  }

  public Optional<CutsceneLock> release(long characterId) {
    return withEntry(characterId, Optional.empty(), entry -> {
      if (!isActiveEntry(entry)) {
        return Optional.empty();
      }
      CutsceneLock previous = entry.lock;
      releaseEntry(entry);
      return Optional.of(previous);
    });
  }

  public boolean release(long characterId, String dungeonRunId) {
    if (characterId <= 0L) {
      throw new IllegalArgumentException("characterId must be positive");
    }
    return withEntry(characterId, false, entry -> {
      if (!isActiveEntry(entry)
          || (dungeonRunId != null && !dungeonRunId.equals(entry.lock.dungeonRunId()))) {
        return false;
      }
      releaseEntry(entry);
      return true;
    });
  }

  public int releaseAllForRun(String dungeonRunId, Collection<Integer> characterIds) {
    requireNonBlank(dungeonRunId, "dungeonRunId");
    if (characterIds == null) {
      return 0;
    }
    int released = 0;
    for (Integer id : characterIds) {
      if (id != null && release(id, dungeonRunId)) {
        released++;
      }
    }
    return released;
  }

  public boolean isLocked(long characterId, long nowMs) {
    return isInvincible(characterId, nowMs);
  }

  public boolean isInvincible(long characterId, long nowMs) {
    return withEntry(characterId, false, entry -> !expireIfDue(entry, nowMs) && isActiveEntry(entry));
  }

  public boolean isLocked(long characterId) {
    return withEntry(characterId, false, L018CutsceneLockManager::isActiveEntry);
  }

  public boolean isInvulnerable(long characterId) {
    return isLocked(characterId);
  }

  public LockState stateOf(long characterId, long nowMs) {
    return withEntry(characterId, LockState.IDLE, entry -> {
      expireIfDue(entry, nowMs);
      return entry.state;
    });
  }

  public Optional<CutsceneLock> activeLock(long characterId, long nowMs) {
    return withEntry(characterId, Optional.empty(), entry -> {
      if (expireIfDue(entry, nowMs) || !isActiveEntry(entry)) {
        return Optional.empty();
      }
      return Optional.of(entry.lock);
    });
  }

  public Optional<CutsceneLock> lastLock(long characterId) {
    return withEntry(characterId, Optional.empty(), entry -> Optional.ofNullable(entry.lock));
  }

  public int activeLockCount() {
    return countMatching(L018CutsceneLockManager::isActiveEntry);
  }

  public boolean onDisconnectOrStageExit(long characterId) {
    Entry removed = characterId <= 0L ? null : entries.remove(characterId);
    if (removed == null) {
      return false;
    }
    synchronized (removed) {
      boolean wasActive = isActiveEntry(removed);
      releaseEntry(removed);
      return wasActive;
    }
  }

  public void onSectorChange(long characterId, String dungeonRunId, long newSectorGeneration) {
    withEntry(characterId, null, entry -> {
      if (!isActiveEntry(entry)) {
        return null;
      }
      boolean sameRun = Objects.equals(entry.lock.dungeonRunId(), dungeonRunId);
      if (!sameRun || entry.lock.sectorGeneration() != newSectorGeneration) {
        releaseEntry(entry);
      }
      return null;
    });
  }

  public int sweepExpired(long nowMs) {
    return countMatching(entry -> expireIfDue(entry, nowMs));
  }

  private int countMatching(Predicate<Entry> predicate) {
    int count = 0;
    for (Entry entry : entries.values()) {
      synchronized (entry) {
        if (predicate.test(entry)) {
          count++;
        }
      }
    }
    return count;
  }

  public void startPeriodicSweep(long intervalMs) {
    if (intervalMs <= 0L) {
      throw new IllegalArgumentException("intervalMs must be positive");
    }
    synchronized (sweepMonitor) {
      if (sweepTask != null && !sweepTask.isCancelled()) {
        return;
      }
      if (sweepExecutor == null || sweepExecutor.isShutdown()) {
        sweepExecutor = Executors.newSingleThreadScheduledExecutor(runnable -> {
          Thread thread = new Thread(runnable, "l018-cutscene-sweep");
          thread.setDaemon(true);
          return thread;
        });
      }
      sweepTask = sweepExecutor.scheduleAtFixedRate(
          () -> sweepExpired(clockMs.getAsLong()), intervalMs, intervalMs, TimeUnit.MILLISECONDS);
    }
  }

  public void clear() {
    entries.clear();
  }

  @Override
  public void close() {
    synchronized (sweepMonitor) {
      if (sweepTask != null) {
        sweepTask.cancel(false);
        sweepTask = null;
      }
      if (sweepExecutor != null) {
        sweepExecutor.shutdownNow();
        sweepExecutor = null;
      }
    }
  }

  public long malformedAckCount(long characterId) {
    return withEntry(characterId, 0L, entry -> entry.malformedAckCount);
  }

  public long totalMalformedAckCount() {
    return totalMalformedAcks.get();
  }

  public long totalTimeoutReclaimCount() {
    return totalTimeoutReclaims.get();
  }

  public QuestCinematicSink asCinematicSink() {
    return this::onCinematicDispatched;
  }

  public static byte[] encodeAckPayload(String scriptId, boolean skipped) {
    requireNonBlank(scriptId, "scriptId");
    byte[] scriptBytes = scriptId.getBytes(StandardCharsets.UTF_8);
    if (scriptBytes.length == 0 || scriptBytes.length > MAX_ACK_PAYLOAD_BYTES - MIN_ACK_PAYLOAD_BYTES) {
      throw new IllegalArgumentException("scriptId exceeds ack frame length limit");
    }
    byte[] frame = new byte[MIN_ACK_PAYLOAD_BYTES + scriptBytes.length];
    frame[0] = ACK_MAGIC;
    frame[1] = ACK_VERSION;
    frame[2] = skipped ? ACK_ACTION_SKIP : ACK_ACTION_END;
    frame[3] = (byte) scriptBytes.length;
    System.arraycopy(scriptBytes, 0, frame, MIN_ACK_PAYLOAD_BYTES, scriptBytes.length);
    return frame;
  }

  private CutsceneLock installLock(
      long characterId, CutsceneLock nextLock, boolean cleanupStaleGeneration, long nowMs) {
    Entry entry = entries.computeIfAbsent(characterId, ignored -> new Entry());
    synchronized (entry) {
      if (cleanupStaleGeneration) {
        cleanupPreviousIfNeeded(entry, nextLock.dungeonRunId(), nextLock.sectorGeneration(), nowMs);
      }
      entry.lock = nextLock;
      entry.state = LockState.LOCKED_INVINCIBLE;
      return nextLock;
    }
  }

  private <T> T withEntry(long characterId, T fallback, Function<Entry, T> action) {
    Entry entry = characterId <= 0L ? null : entries.get(characterId);
    if (entry == null) {
      return fallback;
    }
    synchronized (entry) {
      return action.apply(entry);
    }
  }

  private static boolean isActiveEntry(Entry entry) {
    return entry.state == LockState.LOCKED_INVINCIBLE
        && entry.lock != null
        && entry.lock.invincibleActive();
  }

  private static void releaseEntry(Entry entry) {
    if (entry.lock != null) {
      entry.lock = entry.lock.released();
    }
    entry.state = LockState.RELEASED;
  }

  private void onCinematicDispatched(
      QuestCinematicSink.Context ctx, QuestCinematicDispatcher.DispatchCue cue) {
    if (ctx == null || cue == null || ctx.character() == null || ctx.session() == null) {
      return;
    }
    Session session = ctx.session();
    String runId = session.dungeonRunId();
    if (runId == null || runId.isBlank()) {
      return;
    }
    long generation = session.stageRoom().combat().sectorEntryGeneration();
    enterCutscene(ctx.character().id(), runId, generation, cue.questId(), cue.scriptId(), 0L);
  }

  private void cleanupPreviousIfNeeded(
      Entry entry, String dungeonRunId, long sectorGeneration, long nowMs) {
    if (!isActiveEntry(entry) || expireIfDue(entry, nowMs)) {
      return;
    }
    boolean sameGeneration =
        Objects.equals(entry.lock.dungeonRunId(), dungeonRunId)
            && entry.lock.sectorGeneration() == sectorGeneration;
    if (!sameGeneration) {
      releaseEntry(entry);
    }
  }

  private boolean expireIfDue(Entry entry, long nowMs) {
    if (!isActiveEntry(entry) || nowMs < entry.lock.hardDeadlineMs()) {
      return false;
    }
    releaseEntry(entry);
    totalTimeoutReclaims.incrementAndGet();
    log.warn(
        "[l018] Hard timeout reclaimed cutscene lock charId={} run={} script={} deadlineMs={} nowMs={}",
        entry.lock.characterId(), entry.lock.dungeonRunId(), entry.lock.scriptId(),
        entry.lock.hardDeadlineMs(), nowMs);
    return true;
  }

  private static boolean isValidAckFrame(
      CutsceneLock activeLock, String dungeonRunId, String scriptId, byte[] rawPayload) {
    if (rawPayload == null || rawPayload.length < MIN_ACK_PAYLOAD_BYTES || rawPayload.length > MAX_ACK_PAYLOAD_BYTES) {
      return false;
    }
    if (!Objects.equals(activeLock.dungeonRunId(), dungeonRunId) || !Objects.equals(activeLock.scriptId(), scriptId)) {
      return false;
    }
    if (rawPayload[0] != ACK_MAGIC || rawPayload[1] != ACK_VERSION) {
      return false;
    }
    byte action = rawPayload[2];
    int declaredLen = Byte.toUnsignedInt(rawPayload[3]);
    if ((action != ACK_ACTION_END && action != ACK_ACTION_SKIP)
        || declaredLen == 0
        || MIN_ACK_PAYLOAD_BYTES + declaredLen != rawPayload.length) {
      return false;
    }
    return activeLock.scriptId().equals(
        new String(rawPayload, MIN_ACK_PAYLOAD_BYTES, declaredLen, StandardCharsets.UTF_8));
  }

  private static long computeHardDeadlineMs(long startedAtMs, long authoredDurationMs) {
    long effectiveDuration = authoredDurationMs > 0L ? authoredDurationMs : DEFAULT_DURATION_MS;
    long bounded = Math.min(saturatingAdd(effectiveDuration, GRACE_MS), MAX_HARD_TIMEOUT_MS);
    return saturatingAdd(startedAtMs, bounded);
  }

  private static long saturatingAdd(long a, long b) {
    return (b > 0L && a > Long.MAX_VALUE - b) ? Long.MAX_VALUE : a + b;
  }

  private static void requireNonBlank(String value, String fieldName) {
    if (value == null || value.isBlank()) {
      throw new IllegalArgumentException(fieldName + " must not be blank");
    }
  }
}
