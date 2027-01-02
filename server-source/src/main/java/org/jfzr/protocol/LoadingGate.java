/* 【模块职责】在场景载入期间暂存按配置门控的出站包，并强制执行有界缓冲与单调时钟超时状态机。
 * 【上游入口与下游输出】Session 持有实例；GameHandler 开关窗口与超限断连，GameContext 的 intercept 决定是否延后发送。
 * 【线程模型与不变量】窗口状态与缓冲由 synchronized 保护；close 锁内快照清空后在锁外补发；超限或超时进入终态后永久拦截受门控帧。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改时序后跑 LoadingGatePolicyRegression、SceneExclusionDispatchRegression 与 RouterDefenseInDepthRegression。
 */

package org.jfzr.protocol;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class LoadingGate {
  private static final Logger log = LoggerFactory.getLogger(LoadingGate.class);
  private static final long DEFAULT_TIMEOUT_MS = 20000L;
  public static final LoadingGate.Mode MODE =
      parseMode(System.getProperty("jfzr.loadingGate", "suspend"));
  public static final long TIMEOUT_MS =
      normalizeTimeoutMs(
          Long.getLong("jfzr.loadingGateTimeoutMs", DEFAULT_TIMEOUT_MS), DEFAULT_TIMEOUT_MS);
  public static final int MAX_BUFFERED_FRAMES =
      Math.max(1, Integer.getInteger("jfzr.loadingGateMaxFrames", 512));
  public static final long MAX_BUFFERED_BYTES =
      Math.max(1L, Long.getLong("jfzr.loadingGateMaxBytes", 2L * 1024L * 1024L));
  public static final Set<Integer> GATED_OPS =
      parseOps(
          System.getProperty(
              "jfzr.loadingGateOps",
              "0xF704,0x4BE3,0x1A66,0xAB0B,0x221A,0x2465,0x9F65,0x97F7,0xDB4F,0x150D,0x6AAD,0xBB4E"));

  private final long timeoutMs;
  private final long timeoutNanos;
  private final int maxBufferedFrames;
  private final long maxBufferedBytes;
  private final LongSupplier nanoClock;
  private final ThreadLocal<Integer> flushingDepth = new ThreadLocal<>();
  private boolean windowOpen;
  private long openedAt;
  private String reason = "";
  private boolean expired;
  private boolean overflowed;
  private long bufferedBytes;
  private final List<byte[]> bodies = new ArrayList<>();
  private final List<Integer> ops = new ArrayList<>();

  public LoadingGate() {
    this(TIMEOUT_MS, MAX_BUFFERED_FRAMES, MAX_BUFFERED_BYTES, System::nanoTime);
  }

  public LoadingGate(long timeoutMs, int maxBufferedFrames, long maxBufferedBytes) {
    this(timeoutMs, maxBufferedFrames, maxBufferedBytes, System::nanoTime);
  }

  public LoadingGate(
      long timeoutMs, int maxBufferedFrames, long maxBufferedBytes, LongSupplier nanoClock) {
    this.timeoutMs = normalizeTimeoutMs(timeoutMs, TIMEOUT_MS);
    this.timeoutNanos = TimeUnit.MILLISECONDS.toNanos(this.timeoutMs);
    this.maxBufferedFrames = Math.max(1, maxBufferedFrames);
    this.maxBufferedBytes = Math.max(1L, maxBufferedBytes);
    this.nanoClock = Objects.requireNonNull(nanoClock, "nanoClock");
  }

  private static long normalizeTimeoutMs(long candidate, long fallback) {
    return candidate <= 0L ? fallback : candidate;
  }

  private static LoadingGate.Mode parseMode(String modeKey) {
    if (modeKey == null) {
      return LoadingGate.Mode.SUSPEND;
    }
    String text = modeKey.trim().toLowerCase(Locale.ROOT);
    switch (text) {
      case "off":
      case "false":
      case "none":
      case "0":
        return LoadingGate.Mode.OFF;
      case "drop":
        return LoadingGate.Mode.DROP;
      default:
        return LoadingGate.Mode.SUSPEND;
    }
  }

  private static Set<Integer> parseOps(String opsKey) {
    if (opsKey == null || opsKey.trim().isEmpty() || "none".equalsIgnoreCase(opsKey.trim())) {
      return Collections.emptySet();
    }
    LinkedHashSet<Integer> members = new LinkedHashSet<>();
    for (String text : opsKey.split("[,;\\s]+")) {
      String currentText = text.trim();
      if (currentText.isEmpty()) {
        continue;
      }
      try {
        members.add(
            currentText.toLowerCase(Locale.ROOT).startsWith("0x")
                ? Integer.parseInt(currentText.substring(2), 16)
                : Integer.parseInt(currentText, 16));
      } catch (NumberFormatException numberFormatException) {
        log.warn("[loading-gate] opcode 无法解析，已忽略: {}", text);
      }
    }
    return members;
  }

  public synchronized boolean open(String inputReason) {
    if (MODE == LoadingGate.Mode.OFF || this.expired || this.overflowed) {
      return false;
    }
    if (this.isOpenLocked()) {
      log.info("[loading-gate] ·已在窗口内（{}），不重置起点", inputReason);
      return false;
    }
    if (this.expired || this.overflowed) {
      return false;
    }
    this.windowOpen = true;
    this.openedAt = this.nanoClock.getAsLong();
    this.reason = inputReason == null ? "" : inputReason;
    log.info("[loading-gate] ▼进入加载窗口（{}）策略={}", this.reason, MODE);
    return true;
  }

  public int close(Session clientSession, LoadingGate.Sender sender, String closeKey) {
    int count;
    long elapsedMillis;
    int[] snapshotOps = null;
    byte[][] snapshotBodies = null;
    synchronized (this) {
      if (MODE == LoadingGate.Mode.OFF || !this.isOpenLocked()) {
        return 0;
      }
      elapsedMillis = elapsedMillisSinceOpenLocked();
      count = this.bodies.size();
      if (MODE == LoadingGate.Mode.SUSPEND
          && count > 0
          && clientSession != null
          && sender != null) {
        snapshotOps = new int[count];
        snapshotBodies = new byte[count][];
        for (int index = 0; index < count; index++) {
          snapshotOps[index] = this.ops.get(index);
          snapshotBodies[index] = this.bodies.get(index);
        }
      }
      clearWindowStateLocked();
    }
    if (snapshotOps != null) {
      flushSnapshotUnlocked(clientSession, sender, snapshotOps, snapshotBodies);
    }
    String actionLabel = MODE == LoadingGate.Mode.SUSPEND ? "补发" : "丢弃";
    log.info(
        "[loading-gate] ▲离开加载窗口（{}）历时={}ms {} {} 帧",
        closeKey,
        elapsedMillis,
        actionLabel,
        count);
    return MODE == LoadingGate.Mode.SUSPEND ? count : 0;
  }

  private void flushSnapshotUnlocked(
      Session clientSession,
      LoadingGate.Sender sender,
      int[] snapshotOps,
      byte[][] snapshotBodies) {
    Integer previousDepth = this.flushingDepth.get();
    int depth = previousDepth == null ? 0 : previousDepth;
    this.flushingDepth.set(depth + 1);
    try {
      for (int index = 0; index < snapshotOps.length; index++) {
        int currentNumber = snapshotOps[index];
        byte[] payload = snapshotBodies[index];
        sender.sendRaw(clientSession, currentNumber, payload);
        log.info(
            "[loading-gate] ‖回发 0x{} ({}B) —— 客户端已就绪",
            Integer.toHexString(currentNumber).toUpperCase(Locale.ROOT),
            payload == null ? 0 : payload.length);
      }
    } finally {
      if (depth == 0) {
        this.flushingDepth.remove();
      } else {
        this.flushingDepth.set(depth);
      }
    }
  }

  public synchronized void discard(String discardKey) {
    int number = this.bodies.size();
    clearWindowStateLocked();
    log.info("[loading-gate] Discarded {} old-role packets: {}", number, discardKey);
  }

  public synchronized boolean isOpen() {
    return isOpenLocked();
  }

  public synchronized boolean expired() {
    checkExpirationLocked();
    return this.expired;
  }

  public synchronized boolean overflowed() {
    return this.overflowed;
  }

  public synchronized int bufferedFrames() {
    return this.bodies.size();
  }

  public synchronized long bufferedBytes() {
    return this.bufferedBytes;
  }

  private boolean isOpenLocked() {
    if (!this.windowOpen) {
      return false;
    }
    if (checkExpirationLocked()) {
      return false;
    }
    return true;
  }

  private boolean checkExpirationLocked() {
    if (!this.windowOpen) {
      return false;
    }
    long elapsedNanos = this.nanoClock.getAsLong() - this.openedAt;
    if (elapsedNanos > this.timeoutNanos) {
      int droppedFrames = this.bodies.size();
      long droppedBytes = this.bufferedBytes;
      this.expired = true;
      clearWindowStateLocked();
      log.warn(
          "[loading-gate] ⚠ 窗口超时（>{}ms）未收到客户端就绪上报，标记超时并清空 {} 帧（{}B）",
          this.timeoutMs,
          droppedFrames,
          droppedBytes);
      return true;
    }
    return false;
  }

  private long elapsedMillisSinceOpenLocked() {
    long elapsedNanos = this.nanoClock.getAsLong() - this.openedAt;
    return Math.max(0L, TimeUnit.NANOSECONDS.toMillis(elapsedNanos));
  }

  private void clearWindowStateLocked() {
    this.windowOpen = false;
    this.openedAt = 0L;
    this.reason = "";
    clearBuffersLocked();
  }

  private void clearBuffersLocked() {
    this.ops.clear();
    this.bodies.clear();
    this.bufferedBytes = 0L;
  }

  private boolean isFlushingCurrentThread() {
    Integer depth = this.flushingDepth.get();
    return depth != null && depth > 0;
  }

  public synchronized boolean intercept(int interceptIndex, byte[] payload) {
    if (MODE == LoadingGate.Mode.OFF || GATED_OPS.isEmpty() || isFlushingCurrentThread()) {
      return false;
    }
    if (!GATED_OPS.contains(interceptIndex)) {
      return false;
    }
    if (this.expired || this.overflowed || checkExpirationLocked()) {
      logTerminalDropLocked(interceptIndex, payload);
      return true;
    }
    if (!this.windowOpen) {
      return false;
    }
    int payloadBytes = payload == null ? 0 : payload.length;
    if (MODE == LoadingGate.Mode.DROP) {
      log.info(
          "[loading-gate] ✘丢弃 0x{} ({}B) —— 窗口内，本机 Actor/扇区尚未就绪",
          Integer.toHexString(interceptIndex).toUpperCase(Locale.ROOT),
          payloadBytes);
      return true;
    }
    return bufferOrOverflowLocked(interceptIndex, payload, payloadBytes);
  }

  private void logTerminalDropLocked(int opcode, byte[] payload) {
    int payloadBytes = payload == null ? 0 : payload.length;
    String terminalReason = this.overflowed ? "overflow" : "timeout";
    log.warn(
        "[loading-gate] ✘终态丢弃 0x{} ({}B) —— 门控已处于 {} 终态",
        Integer.toHexString(opcode).toUpperCase(Locale.ROOT),
        payloadBytes,
        terminalReason);
  }

  private boolean bufferOrOverflowLocked(int opcode, byte[] payload, int payloadBytes) {
    int nextFrames = this.bodies.size() + 1;
    long nextBytes = this.bufferedBytes + payloadBytes;
    if (nextFrames > this.maxBufferedFrames || nextBytes > this.maxBufferedBytes) {
      int droppedFrames = this.bodies.size();
      long droppedBytes = this.bufferedBytes;
      this.overflowed = true;
      clearWindowStateLocked();
      log.warn(
          "[loading-gate] ⚠ 缓冲溢出（frames={}/{}, bytes={}/{}），已清空 {} 帧（{}B）并标记异常",
          nextFrames,
          this.maxBufferedFrames,
          nextBytes,
          this.maxBufferedBytes,
          droppedFrames,
          droppedBytes);
      return true;
    }
    this.ops.add(opcode);
    this.bodies.add(payload);
    this.bufferedBytes = nextBytes;
    log.info(
        "[loading-gate] ‖挂起 0x{} ({}B) 队列={}",
        Integer.toHexString(opcode).toUpperCase(Locale.ROOT),
        payloadBytes,
        this.bodies.size());
    return true;
  }

  public static enum Mode {
    OFF,
    DROP,
    SUSPEND;

    private Mode() {}
  }

  public interface Sender {
    void sendRaw(Session clientSession, int sendRawIndex, byte[] payload);
  }
}
