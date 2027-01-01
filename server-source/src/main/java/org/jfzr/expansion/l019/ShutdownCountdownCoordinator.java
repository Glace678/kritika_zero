/* 【模块职责】编排 10m/5m/1m/30s/10s 阶梯停服倒计时状态机、动态 0xFF6D 维护态推帧与归零前平滑落盘钩子。
 * 【上游入口与下游输出】上游由 AdminControlPlane/LiveGmOperator 触发；下游经 PacketBroadcaster 与 PreShutdownFlushHook 解耦存量共享类。
 * 【线程模型与不变量】ReentrantLock 保护状态转换与单调递增 generation；定时回调须核对 generation 防幽灵广播；落盘与完成回调在锁外执行。
 * 【安全修改指南（供人类与轻量 AI 阅读）】禁止在持锁状态下执行阻塞落盘；close() 仅关闭自有调度器，不得关闭外部注入的 ScheduledExecutorService。
 */

package org.jfzr.expansion.l019;

import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.locks.ReentrantLock;
import org.jfzr.expansion.l019.WorldStatusBroadcastEncoder.WorldInfoSnapshot;
import org.jfzr.protocol.Packet;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * In-process coordinator for tiered server shutdown countdowns ({@code 0xAD41}), dynamic
 * maintenance {@code WorldInfo} broadcasts ({@code 0xFF6D}), and pre-zero freeze/flush hooks.
 */
public final class ShutdownCountdownCoordinator implements AutoCloseable {
  private static final Logger log = LoggerFactory.getLogger(ShutdownCountdownCoordinator.class);

  /** Default tiered countdown milestones: 10m, 5m, 1m, 30s, 10s. */
  public static final List<Integer> DEFAULT_MILESTONES_SEC = List.of(600, 300, 60, 30, 10);

  /** Default pre-zero lead window (seconds) at which freezing and flushing begins. */
  public static final int DEFAULT_FREEZE_LEAD_SECONDS = 5;

  /** Default timeout (milliseconds) protecting the pre-shutdown flush hook. */
  public static final long DEFAULT_FLUSH_TIMEOUT_MILLIS = 30_000L;

  /** Lifecycle states of the shutdown countdown state machine. */
  public enum State {
    IDLE,
    COUNTING_DOWN,
    FREEZING_AND_FLUSHING,
    SHUTDOWN_READY
  }

  /** Supplies real-time world metadata (capacity, online player count, normal status, URLs). */
  @FunctionalInterface
  public interface WorldInfoSupplier {
    WorldInfoSnapshot currentWorldInfo();
  }

  /** Broadcasts an immutable {@link Packet} to online sessions and returns delivery count. */
  @FunctionalInterface
  public interface PacketBroadcaster {
    int broadcast(Packet packet);
  }

  /** Hook executed strictly once when entering {@link State#FREEZING_AND_FLUSHING}. */
  @FunctionalInterface
  public interface PreShutdownFlushHook {
    FlushResult execute(ShutdownFlushContext context) throws Exception;
  }

  /** Handle to a scheduled countdown timer task. */
  public interface ScheduledTask {
    void cancel();

    boolean isCancelled();
  }

  /** Pluggable delayed-task scheduler enabling both production executors and deterministic tests. */
  @FunctionalInterface
  public interface DelayScheduler {
    ScheduledTask schedule(long delayMillis, Runnable task);
  }

  /** Configuration for milestones, freeze lead window, flush timeout, and protocol flags. */
  public record Config(
      List<Integer> milestonesSeconds,
      int freezeLeadSeconds,
      long flushTimeoutMillis,
      int activeShutdownFlag,
      String maintenanceWorldStatus) {

    public Config {
      Objects.requireNonNull(milestonesSeconds, "milestonesSeconds");
      List<Integer> copy = List.copyOf(milestonesSeconds);
      int previous = Integer.MAX_VALUE;
      for (Integer milestone : copy) {
        if (milestone == null || milestone <= 0) {
          throw new IllegalArgumentException(
              "All milestones must be positive integers, got: " + milestone);
        }
        if (milestone >= previous) {
          throw new IllegalArgumentException(
              "Milestones must be strictly descending, got: " + copy);
        }
        previous = milestone;
      }
      if (freezeLeadSeconds < 0) {
        throw new IllegalArgumentException(
            "freezeLeadSeconds must be >= 0, got: " + freezeLeadSeconds);
      }
      if (flushTimeoutMillis <= 0L) {
        throw new IllegalArgumentException(
            "flushTimeoutMillis must be > 0, got: " + flushTimeoutMillis);
      }
      milestonesSeconds = copy;
      maintenanceWorldStatus =
          (maintenanceWorldStatus == null || maintenanceWorldStatus.isBlank())
              ? WorldStatusBroadcastEncoder.DEFAULT_MAINTENANCE_STATUS
              : maintenanceWorldStatus;
    }

    public static Config defaults() {
      return new Config(
          DEFAULT_MILESTONES_SEC,
          DEFAULT_FREEZE_LEAD_SECONDS,
          DEFAULT_FLUSH_TIMEOUT_MILLIS,
          WorldStatusBroadcastEncoder.SHUTDOWN_FLAG_ACTIVE,
          WorldStatusBroadcastEncoder.DEFAULT_MAINTENANCE_STATUS);
    }
  }

  /** Context passed to {@link PreShutdownFlushHook} upon entering the freeze/flush window. */
  public record ShutdownFlushContext(
      long generation,
      String reason,
      String operator,
      long startedAtEpochMillis,
      long deadlineEpochMillis,
      WorldInfoSnapshot worldInfo) {}

  /** Outcome recorded after executing {@link PreShutdownFlushHook}. */
  public record FlushResult(boolean success, long durationMillis, String detail, Throwable error) {
    public static FlushResult ok(long durationMillis, String detail) {
      return new FlushResult(
          true, Math.max(0L, durationMillis), Objects.requireNonNullElse(detail, "ok"), null);
    }

    public static FlushResult failed(long durationMillis, String detail, Throwable error) {
      return new FlushResult(
          false, Math.max(0L, durationMillis), Objects.requireNonNullElse(detail, "failed"), error);
    }
  }

  /** Structured result for schedule, extend, and cancel operations. */
  public record OperationResult(
      boolean accepted,
      boolean idempotent,
      boolean alreadyIdle,
      boolean rejected,
      String code,
      String message,
      State state,
      long generation,
      int remainingSeconds,
      int deliveredPackets) {}

  /** Read-only snapshot for admin status panels and {@code /gm status}. */
  public record CoordinatorSnapshot(
      State state,
      long generation,
      int remainingSeconds,
      Integer nextMilestoneSeconds,
      String reason,
      String operator,
      long deadlineEpochMillis,
      WorldInfoSnapshot currentWorldInfo,
      FlushResult lastFlushResult) {}

  private final Config config;
  private final Clock clock;
  private final WorldInfoSupplier worldInfoSupplier;
  private final PacketBroadcaster broadcaster;
  private final PreShutdownFlushHook flushHook;
  private final Runnable onShutdownReady;
  private final DelayScheduler scheduler;
  private final ScheduledExecutorService ownedExecutor;

  private final ReentrantLock lock = new ReentrantLock();
  private State state = State.IDLE;
  private long generation = 0L;
  private long deadlineEpochMillis = 0L;
  private String reason = "";
  private String operator = "";
  private String savedWorldStatus = null;
  private boolean savedPlayerCreateDisabled = false;
  private WorldInfoSnapshot lastBroadcastWorldInfo = null;
  private FlushResult lastFlushResult = null;
  private boolean flushExecutedForGeneration = false;
  private final List<ScheduledTask> activeTasks = new ArrayList<>();
  private boolean closed = false;

  /**
   * Production constructor creating an internally owned single-thread daemon scheduler (shut down
   * automatically on {@link #close()}).
   */
  public ShutdownCountdownCoordinator(
      Config config,
      WorldInfoSupplier worldInfoSupplier,
      PacketBroadcaster broadcaster,
      PreShutdownFlushHook flushHook,
      Runnable onShutdownReady) {
    this(
        config,
        Clock.systemUTC(),
        worldInfoSupplier,
        broadcaster,
        flushHook,
        onShutdownReady,
        createOwnedExecutor(),
        true);
  }

  /**
   * Constructor using an externally managed {@link ScheduledExecutorService} (never shut down by
   * {@link #close()}).
   */
  public ShutdownCountdownCoordinator(
      Config config,
      Clock clock,
      WorldInfoSupplier worldInfoSupplier,
      PacketBroadcaster broadcaster,
      PreShutdownFlushHook flushHook,
      Runnable onShutdownReady,
      ScheduledExecutorService externalExecutor) {
    this(
        config,
        clock,
        worldInfoSupplier,
        broadcaster,
        flushHook,
        onShutdownReady,
        Objects.requireNonNull(externalExecutor, "externalExecutor"),
        false);
  }

  /** Constructor accepting a custom {@link DelayScheduler} (ideal for deterministic unit tests). */
  public ShutdownCountdownCoordinator(
      Config config,
      Clock clock,
      WorldInfoSupplier worldInfoSupplier,
      PacketBroadcaster broadcaster,
      PreShutdownFlushHook flushHook,
      Runnable onShutdownReady,
      DelayScheduler scheduler) {
    this.config = config == null ? Config.defaults() : config;
    this.clock = Objects.requireNonNull(clock, "clock");
    this.worldInfoSupplier = Objects.requireNonNull(worldInfoSupplier, "worldInfoSupplier");
    this.broadcaster = Objects.requireNonNull(broadcaster, "broadcaster");
    this.flushHook = flushHook;
    this.onShutdownReady = onShutdownReady == null ? () -> {} : onShutdownReady;
    this.scheduler = Objects.requireNonNull(scheduler, "scheduler");
    this.ownedExecutor = null;
  }

  private ShutdownCountdownCoordinator(
      Config config,
      Clock clock,
      WorldInfoSupplier worldInfoSupplier,
      PacketBroadcaster broadcaster,
      PreShutdownFlushHook flushHook,
      Runnable onShutdownReady,
      ScheduledExecutorService executor,
      boolean ownsExecutor) {
    this.config = config == null ? Config.defaults() : config;
    this.clock = Objects.requireNonNull(clock, "clock");
    this.worldInfoSupplier = Objects.requireNonNull(worldInfoSupplier, "worldInfoSupplier");
    this.broadcaster = Objects.requireNonNull(broadcaster, "broadcaster");
    this.flushHook = flushHook;
    this.onShutdownReady = onShutdownReady == null ? () -> {} : onShutdownReady;
    this.scheduler = adaptExecutor(executor);
    this.ownedExecutor = ownsExecutor ? executor : null;
  }

  private record PendingOperation(OperationResult result, List<Packet> packetsToBroadcast) {
    private static PendingOperation immediate(OperationResult result) {
      return new PendingOperation(result, List.of());
    }
  }

  /** Schedules a shutdown countdown from {@link State#IDLE}. Rejects if already active. */
  public OperationResult scheduleShutdown(int durationSeconds, String reason, String operator) {
    return scheduleShutdown(durationSeconds, reason, operator, false);
  }

  /**
   * Schedules a shutdown countdown. When already in {@link State#COUNTING_DOWN} and
   * {@code allowReschedule} is {@code true}, delegates to {@link #extendShutdown}.
   */
  public OperationResult scheduleShutdown(
      int durationSeconds, String reason, String operator, boolean allowReschedule) {
    if (durationSeconds < 0) {
      throw new IllegalArgumentException(
          "durationSeconds must be >= 0, got: " + durationSeconds);
    }

    PendingOperation pending;
    lock.lock();
    try {
      if (closed) {
        return rejectedResult("COORDINATOR_CLOSED", "Coordinator is already closed");
      }
      if (state == State.FREEZING_AND_FLUSHING || state == State.SHUTDOWN_READY) {
        return rejectedResult(
            "SHUTDOWN_IN_PROGRESS",
            "Cannot schedule shutdown while in state " + state);
      }
      if (state == State.COUNTING_DOWN) {
        if (allowReschedule) {
          pending = extendShutdownLocked(durationSeconds, reason, operator);
        } else {
          return rejectedResult(
              "ALREADY_COUNTING_DOWN",
              "Shutdown countdown is already active; use extendShutdown or cancelShutdown");
        }
      } else {
        WorldInfoSnapshot baseSnapshot = requireWorldInfoSnapshot();
        savedWorldStatus = baseSnapshot.worldStatus();
        savedPlayerCreateDisabled = baseSnapshot.playerCreateDisabled();
        WorldInfoSnapshot maintenanceSnapshot =
            baseSnapshot.withMaintenance(config.maintenanceWorldStatus());

        long nowMillis = clock.millis();
        generation++;
        long currentGen = generation;
        state = State.COUNTING_DOWN;
        deadlineEpochMillis = nowMillis + durationSeconds * 1000L;
        this.reason = normalizeText(reason);
        this.operator = normalizeText(operator);
        flushExecutedForGeneration = false;
        lastFlushResult = null;
        lastBroadcastWorldInfo = maintenanceSnapshot;

        cancelActiveTasksLocked();
        scheduleTimersLocked(currentGen, durationSeconds);

        Packet shutdownPacket =
            WorldStatusBroadcastEncoder.encodeSetShutdownInfo(
                config.activeShutdownFlag(), durationSeconds);
        Packet worldInfoPacket = WorldStatusBroadcastEncoder.encodeWorldInfo(maintenanceSnapshot);
        OperationResult baseResult =
            new OperationResult(
                true,
                false,
                false,
                false,
                "SCHEDULED",
                "Shutdown scheduled in " + durationSeconds + "s",
                state,
                currentGen,
                durationSeconds,
                0);
        pending = new PendingOperation(baseResult, List.of(shutdownPacket, worldInfoPacket));
      }
    } finally {
      lock.unlock();
    }
    return completeOperation(pending);
  }

  /**
   * Resets/extends an active countdown in {@link State#COUNTING_DOWN}. Increments {@code generation}
   * to invalidate all old timers and re-schedules remaining milestones. Repeating with the exact
   * same target deadline is idempotent with zero duplicate broadcasts.
   */
  public OperationResult extendShutdown(int newRemainingSeconds, String reason, String operator) {
    if (newRemainingSeconds < 0) {
      throw new IllegalArgumentException(
          "newRemainingSeconds must be >= 0, got: " + newRemainingSeconds);
    }
    PendingOperation pending;
    lock.lock();
    try {
      pending = extendShutdownLocked(newRemainingSeconds, reason, operator);
    } finally {
      lock.unlock();
    }
    return completeOperation(pending);
  }

  private PendingOperation extendShutdownLocked(
      int newRemainingSeconds, String reason, String operator) {
    if (closed) {
      return PendingOperation.immediate(
          rejectedResult("COORDINATOR_CLOSED", "Coordinator is already closed"));
    }
    if (state != State.COUNTING_DOWN) {
      return PendingOperation.immediate(
          rejectedResult("NOT_COUNTING_DOWN", "Cannot extend shutdown in state " + state));
    }

    long nowMillis = clock.millis();
    long newDeadlineMillis = nowMillis + newRemainingSeconds * 1000L;
    if (Math.abs(newDeadlineMillis - deadlineEpochMillis) < 1000L) {
      return PendingOperation.immediate(
          new OperationResult(
              true,
              true,
              false,
              false,
              "ALREADY_AT_TARGET_DEADLINE",
              "Countdown already targets the requested deadline",
              state,
              generation,
              computeRemainingSecondsLocked(nowMillis),
              0));
    }

    generation++;
    long currentGen = generation;
    deadlineEpochMillis = newDeadlineMillis;
    this.reason = normalizeText(reason);
    this.operator = normalizeText(operator);
    flushExecutedForGeneration = false;

    cancelActiveTasksLocked();
    scheduleTimersLocked(currentGen, newRemainingSeconds);

    Packet shutdownPacket =
        WorldStatusBroadcastEncoder.encodeSetShutdownInfo(
            config.activeShutdownFlag(), newRemainingSeconds);
    OperationResult baseResult =
        new OperationResult(
            true,
            false,
            false,
            false,
            "EXTENDED",
            "Shutdown rescheduled to " + newRemainingSeconds + "s",
            state,
            currentGen,
            newRemainingSeconds,
            0);
    return new PendingOperation(baseResult, List.of(shutdownPacket));
  }

  /**
   * Cancels an active countdown.
   * <ul>
   *   <li>In {@link State#IDLE}: idempotent no-op ({@code alreadyIdle=true}).</li>
   *   <li>In {@link State#COUNTING_DOWN}: invalidates timers, broadcasts {@code 0xAD41(0, 0)} and
   *       restored {@code 0xFF6D}, returns to {@link State#IDLE}.</li>
   *   <li>In {@link State#FREEZING_AND_FLUSHING} or {@link State#SHUTDOWN_READY}: rejected to
   *       protect half-flushed state.</li>
   * </ul>
   */
  public OperationResult cancelShutdown(String reason, String operator) {
    PendingOperation pending;
    lock.lock();
    try {
      if (closed) {
        return rejectedResult("COORDINATOR_CLOSED", "Coordinator is already closed");
      }
      if (state == State.IDLE) {
        return new OperationResult(
            true,
            true,
            true,
            false,
            "ALREADY_IDLE",
            "No active shutdown countdown to cancel",
            State.IDLE,
            generation,
            0,
            0);
      }
      if (state == State.FREEZING_AND_FLUSHING || state == State.SHUTDOWN_READY) {
        return rejectedResult(
            "CANCEL_REJECTED_FREEZING_OR_READY",
            "Cannot cancel shutdown once in state " + state);
      }

      generation++;
      long currentGen = generation;
      cancelActiveTasksLocked();

      WorldInfoSnapshot restoredSnapshot = buildRestoredWorldInfoLocked();
      state = State.IDLE;
      deadlineEpochMillis = 0L;
      this.reason = normalizeText(reason);
      this.operator = normalizeText(operator);
      flushExecutedForGeneration = false;
      lastBroadcastWorldInfo = restoredSnapshot;

      Packet cancelPacket = WorldStatusBroadcastEncoder.encodeShutdownCancel();
      Packet worldInfoPacket = WorldStatusBroadcastEncoder.encodeWorldInfo(restoredSnapshot);
      OperationResult baseResult =
          new OperationResult(
              true,
              false,
              false,
              false,
              "CANCELLED",
              "Shutdown countdown cancelled and world status restored",
              State.IDLE,
              currentGen,
              0,
              0);
      pending = new PendingOperation(baseResult, List.of(cancelPacket, worldInfoPacket));
    } finally {
      lock.unlock();
    }
    return completeOperation(pending);
  }

  private OperationResult completeOperation(PendingOperation pending) {
    if (pending.packetsToBroadcast().isEmpty()) {
      return pending.result();
    }
    int delivered = 0;
    for (Packet packet : pending.packetsToBroadcast()) {
      delivered += safeBroadcast(packet);
    }
    OperationResult base = pending.result();
    return new OperationResult(
        base.accepted(),
        base.idempotent(),
        base.alreadyIdle(),
        base.rejected(),
        base.code(),
        base.message(),
        base.state(),
        base.generation(),
        base.remainingSeconds(),
        delivered);
  }

  /**
   * Builds a fresh {@code 0xFF6D} {@link Packet} reflecting live player counts and the current
   * maintenance overlay (for wiring into {@code WorldStatusHandler.onConnect} /
   * {@code GameMessageDelivery.sendWorldStatus}).
   */
  public Packet currentWorldInfoPacket() {
    return WorldStatusBroadcastEncoder.encodeWorldInfo(currentWorldInfoSnapshot());
  }

  /** Returns the current live {@link WorldInfoSnapshot} with maintenance overlay when active. */
  public WorldInfoSnapshot currentWorldInfoSnapshot() {
    WorldInfoSnapshot live = safeFetchWorldInfoSnapshot();
    lock.lock();
    try {
      if (live == null) {
        if (lastBroadcastWorldInfo != null) {
          return lastBroadcastWorldInfo;
        }
        throw new IllegalStateException("WorldInfoSupplier returned null");
      }
      if (state != State.IDLE) {
        return live.withMaintenance(config.maintenanceWorldStatus());
      }
      return live;
    } finally {
      lock.unlock();
    }
  }

  /** Returns an immutable status snapshot for admin panels and {@code /gm status}. */
  public CoordinatorSnapshot snapshot() {
    long nowMillis = clock.millis();
    lock.lock();
    try {
      int remaining = computeRemainingSecondsLocked(nowMillis);
      Integer nextMilestone = computeNextMilestoneLocked(remaining);
      WorldInfoSnapshot worldInfo = lastBroadcastWorldInfo;
      if (worldInfo == null) {
        WorldInfoSnapshot live = safeFetchWorldInfoSnapshot();
        if (live != null) {
          worldInfo =
              state == State.IDLE ? live : live.withMaintenance(config.maintenanceWorldStatus());
        }
      }
      return new CoordinatorSnapshot(
          state,
          generation,
          remaining,
          nextMilestone,
          reason,
          operator,
          deadlineEpochMillis,
          worldInfo,
          lastFlushResult);
    } finally {
      lock.unlock();
    }
  }

  /**
   * Cancels all pending timers and shuts down the internally owned executor (if any). External
   * executors supplied to the constructor are never shut down.
   */
  @Override
  public void close() {
    lock.lock();
    try {
      if (closed) {
        return;
      }
      closed = true;
      generation++;
      cancelActiveTasksLocked();
    } finally {
      lock.unlock();
    }
    if (ownedExecutor != null) {
      ownedExecutor.shutdownNow();
    }
  }

  private void scheduleTimersLocked(long expectedGeneration, int durationSeconds) {
    long freezeDelayMillis = computeFreezeDelayMillis(durationSeconds);

    for (int milestone : config.milestonesSeconds()) {
      if (milestone < durationSeconds) {
        long delayMillis = (durationSeconds - milestone) * 1000L;
        if (delayMillis < freezeDelayMillis) {
          ScheduledTask task =
              scheduler.schedule(
                  delayMillis, () -> onMilestoneTick(expectedGeneration, milestone));
          activeTasks.add(task);
        }
      }
    }

    ScheduledTask freezeTask =
        scheduler.schedule(freezeDelayMillis, () -> onFreezeWindowReached(expectedGeneration));
    activeTasks.add(freezeTask);
  }

  private long computeFreezeDelayMillis(int durationSeconds) {
    if (durationSeconds <= config.freezeLeadSeconds()) {
      return durationSeconds * 1000L;
    }
    return (durationSeconds - config.freezeLeadSeconds()) * 1000L;
  }

  private void onMilestoneTick(long expectedGeneration, int milestoneSeconds) {
    Packet packetToSend;
    lock.lock();
    try {
      if (closed || state != State.COUNTING_DOWN || generation != expectedGeneration) {
        return;
      }
      packetToSend =
          WorldStatusBroadcastEncoder.encodeSetShutdownInfo(
              config.activeShutdownFlag(), milestoneSeconds);
    } finally {
      lock.unlock();
    }
    safeBroadcast(packetToSend);
  }

  private void onFreezeWindowReached(long expectedGeneration) {
    ShutdownFlushContext flushContext;
    lock.lock();
    try {
      if (closed
          || state != State.COUNTING_DOWN
          || generation != expectedGeneration
          || flushExecutedForGeneration) {
        return;
      }
      state = State.FREEZING_AND_FLUSHING;
      flushExecutedForGeneration = true;
      cancelActiveTasksLocked();

      WorldInfoSnapshot currentInfo = lastBroadcastWorldInfo;
      WorldInfoSnapshot live = safeFetchWorldInfoSnapshot();
      if (live != null) {
        currentInfo = live.withMaintenance(config.maintenanceWorldStatus());
        lastBroadcastWorldInfo = currentInfo;
      }
      flushContext =
          new ShutdownFlushContext(
              expectedGeneration,
              reason,
              operator,
              clock.millis(),
              deadlineEpochMillis,
              currentInfo);
    } finally {
      lock.unlock();
    }

    FlushResult result = executeFlushWithProtection(flushContext);

    boolean shouldNotifyReady = false;
    lock.lock();
    try {
      if (!closed && generation == expectedGeneration && state == State.FREEZING_AND_FLUSHING) {
        lastFlushResult = result;
        state = State.SHUTDOWN_READY;
        shouldNotifyReady = true;
      }
    } finally {
      lock.unlock();
    }

    if (shouldNotifyReady) {
      try {
        onShutdownReady.run();
      } catch (Throwable err) {
        log.error("[L019] onShutdownReady callback threw an exception", err);
      }
    }
  }

  private FlushResult executeFlushWithProtection(ShutdownFlushContext context) {
    if (flushHook == null) {
      return FlushResult.ok(0L, "no_flush_hook_configured");
    }
    long startNanos = System.nanoTime();
    CompletableFuture<FlushResult> future = new CompletableFuture<>();
    Thread worker =
        new Thread(
            () -> {
              try {
                FlushResult hookResult = flushHook.execute(context);
                long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
                future.complete(
                    hookResult != null ? hookResult : FlushResult.ok(elapsedMs, "flush_completed"));
              } catch (Throwable err) {
                future.completeExceptionally(err);
              }
            },
            "l019-pre-shutdown-flush-" + context.generation());
    worker.setDaemon(true);
    worker.start();

    try {
      return future.get(config.flushTimeoutMillis(), TimeUnit.MILLISECONDS);
    } catch (TimeoutException timeout) {
      worker.interrupt();
      long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
      log.error(
          "[L019] PreShutdownFlushHook timed out after {}ms (gen={})",
          config.flushTimeoutMillis(),
          context.generation(),
          timeout);
      return FlushResult.failed(
          elapsedMs, "flush_timeout_after_" + config.flushTimeoutMillis() + "ms", timeout);
    } catch (ExecutionException exec) {
      Throwable cause = exec.getCause() != null ? exec.getCause() : exec;
      long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
      log.error(
          "[L019] PreShutdownFlushHook failed (gen={}): {}",
          context.generation(),
          cause.getMessage(),
          cause);
      return FlushResult.failed(
          elapsedMs,
          cause.getMessage() == null ? cause.getClass().getSimpleName() : cause.getMessage(),
          cause);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      worker.interrupt();
      long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
      log.warn("[L019] Interrupted while awaiting PreShutdownFlushHook (gen={})", context.generation());
      return FlushResult.failed(elapsedMs, "flush_wait_interrupted", interrupted);
    }
  }

  private WorldInfoSnapshot buildRestoredWorldInfoLocked() {
    WorldInfoSnapshot live = safeFetchWorldInfoSnapshot();
    WorldInfoSnapshot base = live != null ? live : lastBroadcastWorldInfo;
    if (base == null) {
      throw new IllegalStateException("No WorldInfoSnapshot available to restore");
    }
    String restoredStatus = savedWorldStatus != null ? savedWorldStatus : base.worldStatus();
    return base.withRestored(restoredStatus, savedPlayerCreateDisabled);
  }

  private WorldInfoSnapshot requireWorldInfoSnapshot() {
    WorldInfoSnapshot snapshot = worldInfoSupplier.currentWorldInfo();
    if (snapshot == null) {
      throw new IllegalStateException("WorldInfoSupplier returned null");
    }
    return snapshot;
  }

  private WorldInfoSnapshot safeFetchWorldInfoSnapshot() {
    try {
      return worldInfoSupplier.currentWorldInfo();
    } catch (Throwable err) {
      log.warn("[L019] WorldInfoSupplier failed: {}", err.getMessage(), err);
      return null;
    }
  }

  private int safeBroadcast(Packet packet) {
    try {
      return Math.max(0, broadcaster.broadcast(packet));
    } catch (Throwable err) {
      log.error(
          "[L019] PacketBroadcaster failed for opcode {}: {}",
          packet.opcodeHex(),
          err.getMessage(),
          err);
      return 0;
    }
  }

  private void cancelActiveTasksLocked() {
    for (ScheduledTask task : activeTasks) {
      try {
        task.cancel();
      } catch (Throwable err) {
        log.warn("[L019] Failed to cancel scheduled task: {}", err.getMessage());
      }
    }
    activeTasks.clear();
  }

  private int computeRemainingSecondsLocked(long nowMillis) {
    if (state != State.COUNTING_DOWN) {
      return 0;
    }
    long diffMillis = deadlineEpochMillis - nowMillis;
    if (diffMillis <= 0L) {
      return 0;
    }
    return (int) Math.min(Integer.MAX_VALUE, (diffMillis + 999L) / 1000L);
  }

  private Integer computeNextMilestoneLocked(int remainingSeconds) {
    if (state != State.COUNTING_DOWN || remainingSeconds <= 0) {
      return null;
    }
    for (int milestone : config.milestonesSeconds()) {
      if (milestone < remainingSeconds) {
        return milestone;
      }
    }
    return null;
  }

  private OperationResult rejectedResult(String code, String message) {
    return new OperationResult(
        false,
        false,
        false,
        true,
        code,
        message,
        state,
        generation,
        computeRemainingSecondsLocked(clock.millis()),
        0);
  }

  private static String normalizeText(String value) {
    return value == null ? "" : value.strip();
  }

  private static ScheduledExecutorService createOwnedExecutor() {
    return Executors.newSingleThreadScheduledExecutor(
        runnable -> {
          Thread thread = new Thread(runnable, "l019-shutdown-countdown");
          thread.setDaemon(true);
          return thread;
        });
  }

  private static DelayScheduler adaptExecutor(ScheduledExecutorService executor) {
    return (delayMillis, task) -> {
      ScheduledFuture<?> future =
          executor.schedule(task, Math.max(0L, delayMillis), TimeUnit.MILLISECONDS);
      return new ScheduledTask() {
        @Override
        public void cancel() {
          future.cancel(false);
        }

        @Override
        public boolean isCancelled() {
          return future.isCancelled();
        }
      };
    };
  }
}
