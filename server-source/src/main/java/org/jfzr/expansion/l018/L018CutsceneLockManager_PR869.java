// 【模块职责】维护服务端权威过场锁状态机与无敌硬超时回收，按角色与副本代次隔离过场生命周期。
// 【上游入口与下游输出】QuestCinematicDispatcher 与断线/切扇区事件写入状态；L018CutsceneCombatGuard 只读查询并触发惰性过期回收。
// 【线程模型与不变量】ConcurrentHashMap 搭配单角色锁保证状态迁移原子性；hardDeadlineMs 上限严格不超过 MAX_HARD_TIMEOUT_MS，畸形帧绝不延长期限。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改后运行 L018CutsceneLockTest 与 server-source/build.py，确保零冲突写锁与超时回收不变量。

package org.jfzr.expansion.l018;

import java.nio.charset.StandardCharsets;
import java.util.List;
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
import org.jfzr.session.Session;
import org.jfzr.world.quest.QuestCinematicDispatcher;
import org.jfzr.world.quest.QuestCinematicSink;
import org.jfzr.world.quest.QuestCinematics;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class L018CutsceneLockManager_PR869 implements AutoCloseable {
  private static final Logger log = LoggerFactory.getLogger(L018CutsceneLockManager_PR869.class);

  public static final long MAX_HARD_TIMEOUT_MS = 120_000L;
  public static final long DEFAULT_DURATION_MS = 30_000L;
  public static final long GRACE_MS = 3_000L;
  public static final int MIN_ACK_PAYLOAD_BYTES = 4;
  public static final int MAX_ACK_PAYLOAD_BYTES = 256;
  public static final byte ACK_MAGIC = 0x4C;
  public static final byte ACK_VERSION = 0x18;
  public static final byte ACK_ACTION_END = 0x01;
  public static final byte ACK_ACTION_SKIP = 0x02;

  private static final L018CutsceneLockManager_PR869 SHARED = new L018CutsceneLockManager_PR869();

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
      if (dungeonRunId == null || dungeonRunId.isBlank()) {
        throw new IllegalArgumentException("dungeonRunId must not be blank");
      }
      if (sectorGeneration < 0L) {
        throw new IllegalArgumentException("sectorGeneration must be non-negative");
      }
      if (scriptId == null || scriptId.isBlank()) {
        throw new IllegalArgumentException("scriptId must not be blank");
      }
      if (startedAtMs < 0L || hardDeadlineMs < startedAtMs) {
        throw new IllegalArgumentException("invalid lock timing window");
      }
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
  private final Function<String, List<QuestCinematics.Line>> scriptLinesResolver;
  private final AtomicLong totalMalformedAcks = new AtomicLong();
  private final AtomicLong totalTimeoutReclaims = new AtomicLong();
  private final Object sweepMonitor = new Object();
  private ScheduledExecutorService sweepExecutor;
  private ScheduledFuture<?> sweepTask;

  public L018CutsceneLockManager_PR869() {
    this(System::currentTimeMillis);
  }

  public L018CutsceneLockManager_PR869(LongSupplier clockMs) {
    this(clockMs, L018CutsceneDispatchSupport::defaultScriptLines);
  }

  public L018CutsceneLockManager_PR869(
      LongSupplier clockMs, Function<String, List<QuestCinematics.Line>> scriptLinesResolver) {
    this.clockMs = Objects.requireNonNull(clockMs, "clockMs");
    this.scriptLinesResolver =
        scriptLinesResolver == null
            ? L018CutsceneDispatchSupport::defaultScriptLines
            : scriptLinesResolver;
  }

  public static L018CutsceneLockManager_PR869 shared() {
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
    if (nowMs < 0L) {
      throw new IllegalArgumentException("nowMs must be non-negative");
    }
    long hardDeadlineMs = computeHardDeadlineMs(nowMs, authoredDurationMs);
    CutsceneLock nextLock = new CutsceneLock(
        characterId, dungeonRunId, sectorGeneration, questId, scriptId, nowMs, hardDeadlineMs, true);
    Entry entry = entries.computeIfAbsent(characterId, ignored -> new Entry());
    synchronized (entry) {
      cleanupPreviousIfNeeded(entry, dungeonRunId, sectorGeneration, nowMs);
      entry.lock = nextLock;
      entry.state = LockState.LOCKED_INVINCIBLE;
      return nextLock;
    }
  }

  public boolean acknowledgeEndOrSkip(
      long characterId, String dungeonRunId, String scriptId, byte[] rawPayload) {
    return acknowledgeEndOrSkip(characterId, dungeonRunId, scriptId, rawPayload, clockMs.getAsLong());
  }

  public boolean acknowledgeEndOrSkip(
      long characterId, String dungeonRunId, String scriptId, byte[] rawPayload, long nowMs) {
    Entry entry = entryFor(characterId);
    if (entry == null) {
      return false;
    }
    synchronized (entry) {
      if (expireIfDue(entry, nowMs) || entry.state != LockState.LOCKED_INVINCIBLE || entry.lock == null) {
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
      entry.lock = entry.lock.released();
      entry.state = LockState.RELEASED;
      return true;
    }
  }

  public boolean isInvincible(long characterId, long nowMs) {
    Entry entry = entryFor(characterId);
    if (entry == null) {
      return false;
    }
    synchronized (entry) {
      if (expireIfDue(entry, nowMs)) {
        return false;
      }
      return entry.state == LockState.LOCKED_INVINCIBLE
          && entry.lock != null
          && entry.lock.invincibleActive();
    }
  }

  public LockState stateOf(long characterId, long nowMs) {
    Entry entry = entryFor(characterId);
    if (entry == null) {
      return LockState.IDLE;
    }
    synchronized (entry) {
      expireIfDue(entry, nowMs);
      return entry.state;
    }
  }

  public Optional<CutsceneLock> activeLock(long characterId, long nowMs) {
    Entry entry = entryFor(characterId);
    if (entry == null) {
      return Optional.empty();
    }
    synchronized (entry) {
      if (expireIfDue(entry, nowMs) || entry.state != LockState.LOCKED_INVINCIBLE || entry.lock == null) {
        return Optional.empty();
      }
      return Optional.of(entry.lock);
    }
  }

  public Optional<CutsceneLock> lastLock(long characterId) {
    Entry entry = entryFor(characterId);
    if (entry == null) {
      return Optional.empty();
    }
    synchronized (entry) {
      return Optional.ofNullable(entry.lock);
    }
  }

  public void onDisconnectOrStageExit(long characterId) {
    if (characterId <= 0L) {
      return;
    }
    Entry removed = entries.remove(characterId);
    if (removed == null) {
      return;
    }
    synchronized (removed) {
      if (removed.lock != null) {
        removed.lock = removed.lock.released();
      }
      removed.state = LockState.RELEASED;
    }
  }

  public void onSectorChange(long characterId, String dungeonRunId, long newSectorGeneration) {
    Entry entry = entryFor(characterId);
    if (entry == null) {
      return;
    }
    synchronized (entry) {
      if (entry.state != LockState.LOCKED_INVINCIBLE || entry.lock == null) {
        return;
      }
      boolean sameRun = Objects.equals(entry.lock.dungeonRunId(), dungeonRunId);
      if (!sameRun || entry.lock.sectorGeneration() != newSectorGeneration) {
        entry.lock = entry.lock.released();
        entry.state = LockState.RELEASED;
      }
    }
  }

  public int sweepExpired(long nowMs) {
    int reclaimed = 0;
    for (Entry entry : entries.values()) {
      synchronized (entry) {
        if (expireIfDue(entry, nowMs)) {
          reclaimed++;
        }
      }
    }
    return reclaimed;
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
    Entry entry = entryFor(characterId);
    if (entry == null) {
      return 0L;
    }
    synchronized (entry) {
      return entry.malformedAckCount;
    }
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
    if (scriptId == null || scriptId.isBlank()) {
      throw new IllegalArgumentException("scriptId must not be blank");
    }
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

  private Entry entryFor(long characterId) {
    return characterId <= 0L ? null : entries.get(characterId);
  }

  public static boolean isCombatScene(Session session, QuestCinematicDispatcher.DispatchCue cue) {
    return L018CutsceneDispatchSupport.isCombatScene(session, cue);
  }

  public static String resolveRunKey(Session session) {
    return L018CutsceneDispatchSupport.resolveRunKey(session);
  }

  public static long estimateAuthoredDurationMs(List<QuestCinematics.Line> lines) {
    return L018CutsceneDispatchSupport.estimateAuthoredDurationMs(lines, MAX_HARD_TIMEOUT_MS);
  }

  private void onCinematicDispatched(
      QuestCinematicSink.Context ctx, QuestCinematicDispatcher.DispatchCue cue) {
    if (ctx == null || cue == null || ctx.character() == null || ctx.session() == null) {
      return;
    }
    Session session = ctx.session();
    if (!isCombatScene(session, cue)) {
      return;
    }
    String runKey = resolveRunKey(session);
    long generation = session.stageRoom().combat().sectorEntryGeneration();
    long authoredDurationMs = estimateAuthoredDurationMs(scriptLinesResolver.apply(cue.scriptId()));
    enterCutscene(
        ctx.character().id(), runKey, generation, cue.questId(), cue.scriptId(), authoredDurationMs);
  }

  private void cleanupPreviousIfNeeded(
      Entry entry, String dungeonRunId, long sectorGeneration, long nowMs) {
    if (entry.state != LockState.LOCKED_INVINCIBLE || entry.lock == null || expireIfDue(entry, nowMs)) {
      return;
    }
    boolean sameGeneration =
        Objects.equals(entry.lock.dungeonRunId(), dungeonRunId)
            && entry.lock.sectorGeneration() == sectorGeneration;
    if (!sameGeneration) {
      entry.lock = entry.lock.released();
      entry.state = LockState.RELEASED;
    }
  }

  private boolean expireIfDue(Entry entry, long nowMs) {
    if (entry.state != LockState.LOCKED_INVINCIBLE || entry.lock == null) {
      return false;
    }
    if (nowMs < entry.lock.hardDeadlineMs()) {
      return false;
    }
    entry.lock = entry.lock.released();
    entry.state = LockState.RELEASED;
    totalTimeoutReclaims.incrementAndGet();
    log.warn(
        "[l018] Hard timeout reclaimed cutscene lock charId={} run={} script={} deadlineMs={} nowMs={}",
        entry.lock.characterId(), entry.lock.dungeonRunId(), entry.lock.scriptId(),
        entry.lock.hardDeadlineMs(), nowMs);
    return true;
  }

  private static boolean isValidAckFrame(
      CutsceneLock activeLock, String dungeonRunId, String scriptId, byte[] rawPayload) {
    if (rawPayload == null
        || rawPayload.length < MIN_ACK_PAYLOAD_BYTES
        || rawPayload.length > MAX_ACK_PAYLOAD_BYTES) {
      return false;
    }
    if (!Objects.equals(activeLock.dungeonRunId(), dungeonRunId)
        || !Objects.equals(activeLock.scriptId(), scriptId)) {
      return false;
    }
    if (rawPayload[0] != ACK_MAGIC || rawPayload[1] != ACK_VERSION) {
      return false;
    }
    byte action = rawPayload[2];
    if (action != ACK_ACTION_END && action != ACK_ACTION_SKIP) {
      return false;
    }
    int declaredLen = Byte.toUnsignedInt(rawPayload[3]);
    if (declaredLen == 0 || MIN_ACK_PAYLOAD_BYTES + declaredLen != rawPayload.length) {
      return false;
    }
    String payloadScriptId =
        new String(rawPayload, MIN_ACK_PAYLOAD_BYTES, declaredLen, StandardCharsets.UTF_8);
    return activeLock.scriptId().equals(payloadScriptId);
  }

  private static long computeHardDeadlineMs(long startedAtMs, long authoredDurationMs) {
    long effectiveDuration = authoredDurationMs > 0L ? authoredDurationMs : DEFAULT_DURATION_MS;
    long withGrace = saturatingAdd(effectiveDuration, GRACE_MS);
    long bounded = Math.min(withGrace, MAX_HARD_TIMEOUT_MS);
    return saturatingAdd(startedAtMs, bounded);
  }

  private static long saturatingAdd(long a, long b) {
    if (b > 0L && a > Long.MAX_VALUE - b) {
      return Long.MAX_VALUE;
    }
    return a + b;
  }
}
