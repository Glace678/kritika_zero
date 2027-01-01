/* 【模块职责】在场景载入期间暂存按配置门控的出站包，并强制执行有界缓冲与超时状态机。
 * 【上游入口与下游输出】Session 持有实例；GameHandler 开关窗口与超限断连，GameContext 的 intercept 决定是否延后发送。
 * 【线程模型与不变量】队列属于当前会话并通过 synchronized 保护；开关、刷新、丢弃保持顺序，超限或超时必须标记异常态并清空缓冲。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改时序后跑 LoadingGatePolicyRegression、RouteExceptionIsolationRegression 与 ZenithDispatchRegression。
 */

package org.jfzr.protocol;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class LoadingGate {
  private static final Logger log = LoggerFactory.getLogger(LoadingGate.class);
  public static final LoadingGate.Mode MODE =
      parseMode(System.getProperty("jfzr.loadingGate", "suspend"));
  public static final long TIMEOUT_MS = Long.getLong("jfzr.loadingGateTimeoutMs", 20000L);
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
  private final int maxBufferedFrames;
  private final long maxBufferedBytes;
  private boolean windowOpen;
  private long openedAt;
  private boolean flushing;
  private String reason = "";
  private boolean expired;
  private boolean overflowed;
  private long generation;
  private long bufferedBytes;
  private final List<byte[]> bodies = new ArrayList<>();
  private final List<Integer> ops = new ArrayList<>();

  public LoadingGate() {
    this(TIMEOUT_MS, MAX_BUFFERED_FRAMES, MAX_BUFFERED_BYTES);
  }

  public LoadingGate(long timeoutMs, int maxBufferedFrames, long maxBufferedBytes) {
    this.timeoutMs = timeoutMs;
    this.maxBufferedFrames = Math.max(1, maxBufferedFrames);
    this.maxBufferedBytes = Math.max(1L, maxBufferedBytes);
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
    if (MODE == LoadingGate.Mode.OFF || this.overflowed || this.expired) {
      return false;
    }
    if (this.isOpenLocked()) {
      log.info("[loading-gate] ·已在窗口内（{}），不重置起点", inputReason);
      return false;
    }
    if (this.expired) {
      return false;
    }
    this.windowOpen = true;
    this.openedAt = System.currentTimeMillis();
    this.reason = inputReason == null ? "" : inputReason;
    this.generation++;
    log.info("[loading-gate] ▼进入加载窗口（{}）策略={}", this.reason, MODE);
    return true;
  }

  public synchronized int close(Session clientSession, LoadingGate.Sender sender, String closeKey) {
    if (MODE == LoadingGate.Mode.OFF || !this.isOpenLocked()) {
      return 0;
    }
    long elapsedMillis = System.currentTimeMillis() - this.openedAt;
    int number = this.bodies.size();
    this.windowOpen = false;
    if (MODE == LoadingGate.Mode.SUSPEND
        && number > 0
        && clientSession != null
        && sender != null) {
      flushBufferedLocked(clientSession, sender, number);
    }
    clearBuffersLocked();
    this.openedAt = 0L;
    this.reason = "";
    String actionLabel = MODE == LoadingGate.Mode.SUSPEND ? "补发" : "丢弃";
    log.info("[loading-gate] ▲离开加载窗口（{}）历时={}ms {} {} 帧", closeKey, elapsedMillis, actionLabel, number);
    return MODE == LoadingGate.Mode.SUSPEND ? number : 0;
  }

  private void flushBufferedLocked(Session clientSession, LoadingGate.Sender sender, int count) {
    this.flushing = true;
    try {
      for (int index = 0; index < count; index++) {
        int currentNumber = this.ops.get(index);
        byte[] payload = this.bodies.get(index);
        sender.sendRaw(clientSession, currentNumber, payload);
        log.info(
            "[loading-gate] ‖回发 0x{} ({}B) —— 客户端已就绪",
            Integer.toHexString(currentNumber).toUpperCase(Locale.ROOT),
            payload == null ? 0 : payload.length);
      }
    } finally {
      this.flushing = false;
      clearBuffersLocked();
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

  public synchronized boolean isViolated() {
    checkExpirationLocked();
    return this.expired || this.overflowed;
  }

  public synchronized long generation() {
    return this.generation;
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
    if (this.timeoutMs > 0L && System.currentTimeMillis() - this.openedAt > this.timeoutMs) {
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

  private void clearWindowStateLocked() {
    this.windowOpen = false;
    this.flushing = false;
    this.openedAt = 0L;
    this.reason = "";
    clearBuffersLocked();
  }

  private void clearBuffersLocked() {
    this.ops.clear();
    this.bodies.clear();
    this.bufferedBytes = 0L;
  }

  public synchronized boolean intercept(int interceptIndex, byte[] payload) {
    if (MODE == LoadingGate.Mode.OFF || GATED_OPS.isEmpty() || this.flushing) {
      return false;
    }
    if (!this.isOpenLocked() || !GATED_OPS.contains(interceptIndex)) {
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
