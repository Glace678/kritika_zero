/* 【模块职责】管理副本隐藏波次提前 3 秒预警状态机与单次波次槽位幂等防重入。
 * 【上游入口与下游输出】由副本波次入口按单调时钟调度预警与 0x6D54 刷怪，输出推帧回调与房间取消句柄。
 * 【线程模型与不变量】槽位占位采用 ConcurrentHashMap 原子去重；预警严格先于 0x6D54 刷怪，且只采信服务端单调时钟。
 * 【安全修改指南（供人类与轻量 AI 阅读）】勿接入客户端时间戳或破坏先预警后刷怪顺序；改动后运行 L021HiddenWavePushTest。
 */

package org.jfzr.expansion.l021;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.LongSupplier;

public final class HiddenWaveWarningScheduler {
  public static final long WARNING_LEAD_NANOS = 3_000_000_000L;
  public static final int DEFAULT_MAX_RETIRED_ROOMS = 8192;

  public record PendingWarning(
      WaveSlotKey slotKey, long waveIndex, long warningAtNanos, long spawnAtNanos) {}

  @FunctionalInterface
  public interface CancelHandle {
    void cancel();
  }

  @FunctionalInterface
  public interface DelayScheduler {
    CancelHandle schedule(Runnable task, long delayNanos);
  }

  public record WaveSlotKey(String roomInstanceId, long sectorEpoch, String waveSlotKey) {
    public WaveSlotKey {
      if (roomInstanceId == null || roomInstanceId.isBlank()) {
        throw new IllegalArgumentException("roomInstanceId must not be blank");
      }
      if (waveSlotKey == null || waveSlotKey.isBlank()) {
        throw new IllegalArgumentException("waveSlotKey must not be blank");
      }
    }
  }

  public record ScheduleResult(boolean accepted, ScheduledTaskHandle handle) {
    public static ScheduleResult rejected() {
      return new ScheduleResult(false, null);
    }
  }

  public static final class ScheduledTaskHandle {
    private final WaveSlotKey slotKey;
    private final long scheduledAtNanos;
    private final long warningAtNanos;
    private final long spawnAtNanos;
    private final PendingWarning pendingWarning;
    private final AtomicBoolean cancelled = new AtomicBoolean(false);
    private final AtomicBoolean warningDispatched = new AtomicBoolean(false);
    private final AtomicBoolean spawnDispatched = new AtomicBoolean(false);
    private volatile CancelHandle warningCancel;
    private volatile CancelHandle spawnCancel;

    private ScheduledTaskHandle(
        WaveSlotKey slotKey,
        long scheduledAtNanos,
        long warningAtNanos,
        long spawnAtNanos,
        PendingWarning pendingWarning) {
      this.slotKey = slotKey;
      this.scheduledAtNanos = scheduledAtNanos;
      this.warningAtNanos = warningAtNanos;
      this.spawnAtNanos = spawnAtNanos;
      this.pendingWarning = pendingWarning;
    }

    public WaveSlotKey slotKey() {
      return slotKey;
    }

    public String roomInstanceId() {
      return slotKey.roomInstanceId();
    }

    public long scheduledAtNanos() {
      return scheduledAtNanos;
    }

    public long warningAtNanos() {
      return warningAtNanos;
    }

    public long spawnAtNanos() {
      return spawnAtNanos;
    }

    public boolean isCancelled() {
      return cancelled.get();
    }

    public boolean isWarningDispatched() {
      return warningDispatched.get();
    }

    public boolean isSpawnDispatched() {
      return spawnDispatched.get();
    }

    public void cancel() {
      if (!cancelled.compareAndSet(false, true)) {
        return;
      }
      cancelSafely(warningCancel);
      cancelSafely(spawnCancel);
    }

    private void attachWarningCancel(CancelHandle handle) {
      this.warningCancel = handle;
      if (cancelled.get()) {
        cancelSafely(handle);
      }
    }

    private void attachSpawnCancel(CancelHandle handle) {
      this.spawnCancel = handle;
      if (cancelled.get()) {
        cancelSafely(handle);
      }
    }

    private static void cancelSafely(CancelHandle handle) {
      if (handle != null) {
        handle.cancel();
      }
    }
  }

  private final DelayScheduler scheduler;
  private final LongSupplier nanoClock;
  private final Set<WaveSlotKey> claimedSlots = ConcurrentHashMap.newKeySet();
  private final ConcurrentHashMap<String, Set<ScheduledTaskHandle>> roomTasks =
      new ConcurrentHashMap<>();
  private final ConcurrentHashMap<String, PendingWarning> pendingWarnings =
      new ConcurrentHashMap<>();
  private final Map<String, Boolean> retiredRooms;

  public HiddenWaveWarningScheduler(ScheduledExecutorService executor) {
    this(fromExecutor(executor), System::nanoTime, DEFAULT_MAX_RETIRED_ROOMS);
  }

  public HiddenWaveWarningScheduler(DelayScheduler scheduler, LongSupplier nanoClock) {
    this(scheduler, nanoClock, DEFAULT_MAX_RETIRED_ROOMS);
  }

  public HiddenWaveWarningScheduler(
      DelayScheduler scheduler, LongSupplier nanoClock, int maxRetiredRooms) {
    this.scheduler = Objects.requireNonNull(scheduler, "scheduler must not be null");
    this.nanoClock = Objects.requireNonNull(nanoClock, "nanoClock must not be null");
    if (maxRetiredRooms <= 0) {
      throw new IllegalArgumentException("maxRetiredRooms must be positive: " + maxRetiredRooms);
    }
    this.retiredRooms =
        new LinkedHashMap<>(16, 0.75F, true) {
          @Override
          protected boolean removeEldestEntry(Map.Entry<String, Boolean> eldest) {
            return size() > maxRetiredRooms;
          }
        };
  }

  public static DelayScheduler fromExecutor(ScheduledExecutorService executor) {
    Objects.requireNonNull(executor, "executor must not be null");
    return (task, delayNanos) -> {
      ScheduledFuture<?> future =
          executor.schedule(task, Math.max(0L, delayNanos), TimeUnit.NANOSECONDS);
      return () -> future.cancel(false);
    };
  }

  public ScheduleResult scheduleHiddenWave(
      WaveSlotKey slotKey, long spawnDelayNanos, Runnable warningPush, Runnable spawnPush) {
    Objects.requireNonNull(slotKey, "slotKey must not be null");
    Objects.requireNonNull(warningPush, "warningPush must not be null");
    Objects.requireNonNull(spawnPush, "spawnPush must not be null");
    if (spawnDelayNanos < 0L) {
      throw new IllegalArgumentException("spawnDelayNanos must not be negative: " + spawnDelayNanos);
    }
    String roomId = slotKey.roomInstanceId();
    if (isRoomRetired(roomId) || !claimedSlots.add(slotKey)) {
      return ScheduleResult.rejected();
    }
    long nowNanos = nanoClock.getAsLong();
    long spawnAtNanos = nowNanos + spawnDelayNanos;
    long warningAtNanos = computeWarningAtNanos(nowNanos, spawnAtNanos, spawnDelayNanos);
    PendingWarning pending =
        new PendingWarning(slotKey, slotKey.sectorEpoch(), warningAtNanos, spawnAtNanos);
    ScheduledTaskHandle handle =
        new ScheduledTaskHandle(slotKey, nowNanos, warningAtNanos, spawnAtNanos, pending);
    registerRoomTask(handle);
    pendingWarnings.put(roomId, pending);
    if (isRoomRetired(roomId)) {
      rollbackRetiredTask(handle);
      return ScheduleResult.rejected();
    }
    dispatchPlan(handle, spawnDelayNanos, warningAtNanos - nowNanos, warningPush, spawnPush);
    return new ScheduleResult(true, handle);
  }

  public int retireRoom(String roomInstanceId) {
    if (roomInstanceId == null || roomInstanceId.isBlank()) {
      return 0;
    }
    markRoomRetired(roomInstanceId);
    int cancelledCount = cancelRoom(roomInstanceId);
    claimedSlots.removeIf(slot -> roomInstanceId.equals(slot.roomInstanceId()));
    pendingWarnings.remove(roomInstanceId);
    return cancelledCount;
  }

  public boolean isRoomRetired(String roomInstanceId) {
    if (roomInstanceId == null || roomInstanceId.isBlank()) {
      return false;
    }
    synchronized (retiredRooms) {
      return retiredRooms.containsKey(roomInstanceId);
    }
  }

  public int retiredRoomCount() {
    synchronized (retiredRooms) {
      return retiredRooms.size();
    }
  }

  public PendingWarning pendingWarning(String roomInstanceId) {
    if (roomInstanceId == null || roomInstanceId.isBlank() || isRoomRetired(roomInstanceId)) {
      return null;
    }
    return pendingWarnings.get(roomInstanceId);
  }

  public int cancelRoom(String roomInstanceId) {
    if (roomInstanceId == null || roomInstanceId.isBlank()) {
      return 0;
    }
    pendingWarnings.remove(roomInstanceId);
    Set<ScheduledTaskHandle> handles = roomTasks.remove(roomInstanceId);
    if (handles == null || handles.isEmpty()) {
      return 0;
    }
    int cancelledCount = 0;
    for (ScheduledTaskHandle handle : List.copyOf(handles)) {
      if (!handle.isCancelled()) {
        handle.cancel();
        cancelledCount++;
      }
    }
    return cancelledCount;
  }

  public int clearRoom(String roomInstanceId) {
    int cancelledCount = cancelRoom(roomInstanceId);
    if (roomInstanceId != null && !roomInstanceId.isBlank()) {
      claimedSlots.removeIf(slot -> roomInstanceId.equals(slot.roomInstanceId()));
    }
    return cancelledCount;
  }

  public boolean isSlotClaimed(WaveSlotKey slotKey) {
    return slotKey != null && claimedSlots.contains(slotKey);
  }

  public int activeTaskCount(String roomInstanceId) {
    Set<ScheduledTaskHandle> handles = roomTasks.get(roomInstanceId);
    return handles == null ? 0 : handles.size();
  }

  public Set<WaveSlotKey> claimedSlotsSnapshot() {
    return Set.copyOf(claimedSlots);
  }

  private void dispatchPlan(
      ScheduledTaskHandle handle,
      long spawnDelayNanos,
      long warningDelayNanos,
      Runnable warningPush,
      Runnable spawnPush) {
    if (warningDelayNanos <= 0L) {
      runWarningOnce(handle, warningPush);
    } else {
      CancelHandle warnCancel =
          scheduler.schedule(() -> runWarningOnce(handle, warningPush), warningDelayNanos);
      handle.attachWarningCancel(warnCancel);
    }
    if (spawnDelayNanos == 0L) {
      runSpawnOnce(handle, warningPush, spawnPush);
      return;
    }
    CancelHandle spawnCancel =
        scheduler.schedule(() -> runSpawnOnce(handle, warningPush, spawnPush), spawnDelayNanos);
    handle.attachSpawnCancel(spawnCancel);
  }

  private void runWarningOnce(ScheduledTaskHandle handle, Runnable warningPush) {
    if (handle.isCancelled() || isRoomRetired(handle.roomInstanceId())) {
      return;
    }
    if (handle.warningDispatched.compareAndSet(false, true)) {
      warningPush.run();
    }
  }

  private void runSpawnOnce(
      ScheduledTaskHandle handle, Runnable warningPush, Runnable spawnPush) {
    if (handle.isCancelled() || isRoomRetired(handle.roomInstanceId())) {
      unregisterRoomTask(handle);
      pendingWarnings.remove(handle.roomInstanceId(), handle.pendingWarning);
      return;
    }
    try {
      runWarningOnce(handle, warningPush);
      if (handle.spawnDispatched.compareAndSet(false, true)) {
        spawnPush.run();
      }
    } finally {
      unregisterRoomTask(handle);
      pendingWarnings.remove(handle.roomInstanceId(), handle.pendingWarning);
    }
  }

  private void markRoomRetired(String roomInstanceId) {
    synchronized (retiredRooms) {
      retiredRooms.put(roomInstanceId, Boolean.TRUE);
    }
  }

  private void rollbackRetiredTask(ScheduledTaskHandle handle) {
    handle.cancel();
    unregisterRoomTask(handle);
    claimedSlots.remove(handle.slotKey());
    pendingWarnings.remove(handle.roomInstanceId(), handle.pendingWarning);
  }

  private void registerRoomTask(ScheduledTaskHandle handle) {
    roomTasks
        .computeIfAbsent(handle.roomInstanceId(), ignored -> ConcurrentHashMap.newKeySet())
        .add(handle);
  }

  private void unregisterRoomTask(ScheduledTaskHandle handle) {
    Set<ScheduledTaskHandle> handles = roomTasks.get(handle.roomInstanceId());
    if (handles != null) {
      handles.remove(handle);
      if (handles.isEmpty()) {
        roomTasks.remove(handle.roomInstanceId(), handles);
      }
    }
  }

  private static long computeWarningAtNanos(long nowNanos, long spawnAtNanos, long delayNanos) {
    if (delayNanos >= WARNING_LEAD_NANOS) {
      return spawnAtNanos - WARNING_LEAD_NANOS;
    }
    return nowNanos;
  }
}
