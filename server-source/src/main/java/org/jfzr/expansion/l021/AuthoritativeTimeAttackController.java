/* 【模块职责】维护基于服务端单调时钟的限时竞速状态机、关键节点/DPS 推帧与超时 0xDF84 强关守卫。
 * 【上游入口与下游输出】副本开图、定时 tick、DPS 更新与结算前门控接入本类；经 packetSink 输出 5 项 S2C 帧。
 * 【线程模型与不变量】状态变更在内置锁内原子完成，推帧在锁外派发；超时仅用 nanoClock 判定，0xDF84 最多发射一次。
 * 【安全修改指南（供人类与轻量 AI 阅读）】禁止改用 currentTimeMillis 判超时；改节点或门控后跑 L021TimeAttackGuardTest。
 */

package org.jfzr.expansion.l021;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import org.jfzr.expansion.l021.StageDynamicEventPushCodec_PR858.DpsStageInfo;
import org.jfzr.expansion.l021.StageDynamicEventPushCodec_PR858.PopStageClose;
import org.jfzr.expansion.l021.StageDynamicEventPushCodec_PR858.SpecialTimeAttackChange;
import org.jfzr.protocol.Packet;

/**
 * Server-authoritative monotonic-clock time-attack controller and timeout clear guard.
 *
 * <p>All deadline and milestone checks strictly use {@code nanoClock} (defaulting to
 * {@link System#nanoTime()}) with wrap-safe signed subtraction ({@code nowNanos - deadlineNanos >= 0}).
 * {@code wallClockMillis} is only used to format {@code Apple::DateTime} display fields.
 */
public final class AuthoritativeTimeAttackController {
  public static final int CHANGE_TYPE_START = 1;
  public static final int CHANGE_TYPE_MILESTONE = 2;
  public static final int CHANGE_TYPE_COMPLETE = 3;

  public static final long[] DEFAULT_MILESTONES_SECONDS = {60L, 30L, 10L, 5L, 3L, 1L};
  private static final long NANOS_PER_SECOND = 1_000_000_000L;
  private static final long NANOS_PER_MILLI = 1_000_000L;

  private final String stageId;
  private final String timeAttackId;
  private final long durationNanos;
  private final long[] milestonesSeconds;
  private final LongSupplier nanoClock;
  private final LongSupplier wallClockMillis;
  private final Consumer<Packet> packetSink;

  private boolean started;
  private long startedAtNanos;
  private long deadlineNanos;
  private long endTimeMicros;
  private long completedTimeMicros;
  private long spentFatigue;
  private long lastDpsPoint = -1L;
  private int nextMilestoneIndex;

  private volatile boolean timedOut;
  private volatile boolean closePacketEmitted;
  private volatile boolean cleared;

  public AuthoritativeTimeAttackController(
      String stageId,
      String timeAttackId,
      long durationSeconds,
      Consumer<Packet> packetSink) {
    this(
        stageId,
        timeAttackId,
        durationSeconds,
        DEFAULT_MILESTONES_SECONDS,
        System::nanoTime,
        System::currentTimeMillis,
        packetSink);
  }

  public AuthoritativeTimeAttackController(
      String stageId,
      String timeAttackId,
      long durationSeconds,
      long[] milestonesSeconds,
      LongSupplier nanoClock,
      LongSupplier wallClockMillis,
      Consumer<Packet> packetSink) {
    if (stageId == null || stageId.isBlank()) {
      throw new IllegalArgumentException("stageId must not be blank");
    }
    if (timeAttackId == null || timeAttackId.isBlank()) {
      throw new IllegalArgumentException("timeAttackId must not be blank");
    }
    if (durationSeconds <= 0L) {
      throw new IllegalArgumentException("durationSeconds must be positive: " + durationSeconds);
    }
    this.stageId = stageId;
    this.timeAttackId = timeAttackId;
    this.durationNanos = Math.multiplyExact(durationSeconds, NANOS_PER_SECOND);
    this.milestonesSeconds = normalizeMilestones(milestonesSeconds, durationSeconds);
    this.nanoClock = Objects.requireNonNull(nanoClock, "nanoClock");
    this.wallClockMillis = Objects.requireNonNull(wallClockMillis, "wallClockMillis");
    this.packetSink = Objects.requireNonNull(packetSink, "packetSink");
  }

  /** Exception thrown when a late clear/settlement arrives after timeout or invalid state. */
  public static final class TimeAttackTimeoutException extends IllegalStateException {
    private final String stageId;
    private final long elapsedNanos;
    private final long durationNanos;

    public TimeAttackTimeoutException(
        String message, String stageId, long elapsedNanos, long durationNanos) {
      super(message);
      this.stageId = stageId;
      this.elapsedNanos = elapsedNanos;
      this.durationNanos = durationNanos;
    }

    public String stageId() {
      return stageId;
    }

    public long elapsedNanos() {
      return elapsedNanos;
    }

    public long durationNanos() {
      return durationNanos;
    }
  }

  /** Starts the authoritative timer and emits 0xE25C + initial 0x2EB7. */
  public List<Packet> start() {
    return start(nanoClock.getAsLong(), 0L);
  }

  /** Starts the authoritative timer at {@code nowNanos} with initial spent fatigue. */
  public List<Packet> start(long nowNanos, long initialSpentFatigue) {
    if (initialSpentFatigue < 0L || initialSpentFatigue > 0xFFFFFFFFL) {
      throw new IllegalArgumentException("spentFatigue out of u32 range: " + initialSpentFatigue);
    }
    List<Packet> emitted;
    synchronized (this) {
      if (started) {
        throw new IllegalStateException("Time-attack already started for stage: " + stageId);
      }
      started = true;
      startedAtNanos = nowNanos;
      deadlineNanos = nowNanos + durationNanos;
      long endEpochMillis = wallClockMillis.getAsLong() + (durationNanos / NANOS_PER_MILLI);
      endTimeMicros = StageDynamicEventPushCodec_PR858.toAppleDateTimeMicros(endEpochMillis);
      completedTimeMicros = 0L;
      spentFatigue = initialSpentFatigue;
      lastDpsPoint = -1L;
      nextMilestoneIndex = 0;
      timedOut = false;
      closePacketEmitted = false;
      cleared = false;

      emitted = new ArrayList<>(2);
      emitted.add(StageDynamicEventPushCodec_PR858.encodeStartGuildTimeRecord());
      emitted.add(buildSpecialChangePacket(CHANGE_TYPE_START, false, false));
    }
    return dispatch(emitted);
  }

  /** Evaluates countdown milestones and timeout gate using the injected monotonic clock. */
  public List<Packet> tick() {
    return tick(nanoClock.getAsLong());
  }

  /** Evaluates countdown milestones and timeout gate at {@code nowNanos}. */
  public List<Packet> tick(long nowNanos) {
    List<Packet> emitted;
    synchronized (this) {
      if (!started || cleared) {
        return Collections.emptyList();
      }
      if (hasReachedDeadline(nowNanos)) {
        emitted = latchTimeoutLocked();
      } else {
        emitted = collectMilestonePacketsLocked(nowNanos);
      }
    }
    return dispatch(emitted);
  }

  /** Records an authoritative DPS value and emits 0x4719 if active and changed. */
  public List<Packet> recordDps(long dpsPoint) {
    return recordDps(dpsPoint, nanoClock.getAsLong());
  }

  /** Records an authoritative DPS value at {@code nowNanos} and emits 0x4719 if active. */
  public List<Packet> recordDps(long dpsPoint, long nowNanos) {
    if (dpsPoint < 0L) {
      throw new IllegalArgumentException("dpsPoint must not be negative: " + dpsPoint);
    }
    List<Packet> emitted;
    synchronized (this) {
      if (!started || cleared) {
        return Collections.emptyList();
      }
      if (hasReachedDeadline(nowNanos)) {
        emitted = latchTimeoutLocked();
      } else if (dpsPoint == lastDpsPoint) {
        return Collections.emptyList();
      } else {
        lastDpsPoint = dpsPoint;
        emitted = List.of(StageDynamicEventPushCodec_PR858.encodeDpsStageInfosChange(
            new DpsStageInfo(stageId, dpsPoint)));
      }
    }
    return dispatch(emitted);
  }

  /**
   * Hard settlement gate check using the injected monotonic clock.
   * If deadline has passed before any tick ran, atomically latches timeout and emits 0xDF84 once.
   */
  public boolean canAcceptClear() {
    return canAcceptClear(nanoClock.getAsLong());
  }

  /** Hard settlement gate check at {@code nowNanos}, completely ignoring any client clock data. */
  public boolean canAcceptClear(long nowNanos) {
    List<Packet> emitted = Collections.emptyList();
    boolean allowed;
    synchronized (this) {
      if (!started || cleared) {
        allowed = false;
      } else if (timedOut || hasReachedDeadline(nowNanos)) {
        emitted = latchTimeoutLocked();
        allowed = false;
      } else {
        allowed = true;
      }
    }
    dispatch(emitted);
    return allowed;
  }

  /** Hard settlement gate assertion; emits 0xDF84 on first overdue observation and throws. */
  public void assertClearAllowed() {
    assertClearAllowed(nanoClock.getAsLong());
  }

  /** Hard settlement gate assertion at {@code nowNanos}. */
  public void assertClearAllowed(long nowNanos) {
    if (canAcceptClear(nowNanos)) {
      return;
    }
    long elapsed;
    synchronized (this) {
      elapsed = started ? Math.max(0L, nowNanos - startedAtNanos) : 0L;
    }
    throw new TimeAttackTimeoutException(
        "Time-attack clear rejected for stage=" + stageId + " closedByTimeout=" + timedOut,
        stageId,
        elapsed,
        durationNanos);
  }

  /** Atomically validates and finalizes a clear, emitting completion 0x2EB7. */
  public List<Packet> completeClear() {
    return completeClear(nanoClock.getAsLong());
  }

  /** Atomically validates and finalizes a clear at {@code nowNanos}. */
  public List<Packet> completeClear(long nowNanos) {
    List<Packet> closePackets = Collections.emptyList();
    List<Packet> clearPackets = Collections.emptyList();
    long elapsed = 0L;
    boolean accepted = false;
    synchronized (this) {
      if (started && !cleared) {
        elapsed = Math.max(0L, nowNanos - startedAtNanos);
        if (timedOut || hasReachedDeadline(nowNanos)) {
          closePackets = latchTimeoutLocked();
        } else {
          cleared = true;
          completedTimeMicros =
              StageDynamicEventPushCodec_PR858.toAppleDateTimeMicros(wallClockMillis.getAsLong());
          clearPackets = List.of(buildSpecialChangePacket(CHANGE_TYPE_COMPLETE, true, false));
          accepted = true;
        }
      }
    }
    if (!accepted) {
      dispatch(closePackets);
      throw new TimeAttackTimeoutException(
          "Time-attack clear rejected for stage=" + stageId + " closedByTimeout=" + timedOut,
          stageId,
          elapsed,
          durationNanos);
    }
    return dispatch(clearPackets);
  }

  /** Resets timer state for a new run and emits 0xF51E ResetGuildTimeRecord. */
  public List<Packet> reset() {
    synchronized (this) {
      started = false;
      startedAtNanos = 0L;
      deadlineNanos = 0L;
      endTimeMicros = 0L;
      completedTimeMicros = 0L;
      spentFatigue = 0L;
      lastDpsPoint = -1L;
      nextMilestoneIndex = 0;
      timedOut = false;
      closePacketEmitted = false;
      cleared = false;
    }
    return dispatch(List.of(StageDynamicEventPushCodec_PR858.encodeResetGuildTimeRecord()));
  }

  public synchronized long startedAtNanos() {
    return startedAtNanos;
  }

  public synchronized long deadlineNanos() {
    return deadlineNanos;
  }

  public synchronized long remainingNanos(long nowNanos) {
    if (!started || timedOut || cleared) {
      return 0L;
    }
    long remaining = deadlineNanos - nowNanos;
    return remaining > 0L ? remaining : 0L;
  }

  public boolean isTimedOut() {
    return timedOut;
  }

  public boolean isClosedByTimeout() {
    return timedOut;
  }

  public boolean isCleared() {
    return cleared;
  }

  public String stageId() {
    return stageId;
  }

  public String timeAttackId() {
    return timeAttackId;
  }

  /** Exports a read-only reconnect snapshot view using the injected monotonic clock. */
  public RoomReconnectSnapshot.TimeAttackView snapshotView() {
    return snapshotView(nanoClock.getAsLong());
  }

  /** Exports a read-only reconnect snapshot view at {@code nowNanos}, or null if not started. */
  public synchronized RoomReconnectSnapshot.TimeAttackView snapshotView(long nowNanos) {
    if (!started) {
      return null;
    }
    int changeType = CHANGE_TYPE_START;
    if (cleared) {
      changeType = CHANGE_TYPE_COMPLETE;
    } else if (nextMilestoneIndex > 0) {
      changeType = CHANGE_TYPE_MILESTONE;
    }
    long remainingSec = remainingNanos(nowNanos) / NANOS_PER_SECOND;
    return new RoomReconnectSnapshot.TimeAttackView(
        timeAttackId, changeType, spentFatigue, remainingSec, endTimeMicros, cleared, false);
  }

  private boolean hasReachedDeadline(long nowNanos) {
    return (nowNanos - deadlineNanos) >= 0L;
  }

  private List<Packet> latchTimeoutLocked() {
    timedOut = true;
    if (closePacketEmitted) {
      return Collections.emptyList();
    }
    closePacketEmitted = true;
    Packet closePacket =
        StageDynamicEventPushCodec_PR858.encodePopStageClose(
            new PopStageClose(Map.of(), List.of(stageId)));
    return List.of(closePacket);
  }

  private List<Packet> collectMilestonePacketsLocked(long nowNanos) {
    long remaining = deadlineNanos - nowNanos;
    List<Packet> packets = null;
    while (nextMilestoneIndex < milestonesSeconds.length) {
      long thresholdNanos = milestonesSeconds[nextMilestoneIndex] * NANOS_PER_SECOND;
      if (remaining > thresholdNanos) {
        break;
      }
      nextMilestoneIndex++;
      if (packets == null) {
        packets = new ArrayList<>(2);
      }
      packets.add(buildSpecialChangePacket(CHANGE_TYPE_MILESTONE, false, false));
    }
    return packets == null ? Collections.emptyList() : packets;
  }

  private Packet buildSpecialChangePacket(int changeType, boolean complete, boolean reward) {
    return StageDynamicEventPushCodec_PR858.encodeSpecialTimeAttackChange(
        new SpecialTimeAttackChange(
            timeAttackId, changeType, spentFatigue, complete, reward, endTimeMicros, completedTimeMicros));
  }

  private List<Packet> dispatch(List<Packet> packets) {
    if (packets.isEmpty()) {
      return Collections.emptyList();
    }
    for (Packet packet : packets) {
      packetSink.accept(packet);
    }
    return List.copyOf(packets);
  }

  private static long[] normalizeMilestones(long[] raw, long durationSeconds) {
    if (raw == null || raw.length == 0) {
      return new long[0];
    }
    long[] filtered =
        Arrays.stream(raw)
            .filter(sec -> sec > 0L && sec < durationSeconds)
            .distinct()
            .sorted()
            .toArray();
    long[] descending = new long[filtered.length];
    for (int i = 0; i < filtered.length; i++) {
      descending[i] = filtered[filtered.length - 1 - i];
    }
    return descending;
  }
}
