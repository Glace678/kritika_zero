// 【模块职责】记录连接活动计数与一次性普通业务通知。
// 【上游入口与下游输出】Session 调用并返回当前连接的活动状态。
// 【线程模型与不变量】每个 Session 独占状态，通知去重不跨连接。
// 【安全修改指南（供人类与轻量 AI 阅读）】测试两个独立会话的计数和通知互不串用。
// Connection activity counters and ordinary one-shot service notifications.
// Updated on the owning game session event loop; field visibility semantics are unchanged.
package org.jfzr.session;

import java.util.Objects;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

final class SessionConnectionActivity {
  private final LongSupplier nanoClock;
  private final long createdNanos;
  private final AtomicLong lastRxNanos;
  private final AtomicLong lastTxNanos;
  private final AtomicLong rxBytes = new AtomicLong();
  private final AtomicLong txBytes = new AtomicLong();
  private final AtomicLong rxFrames = new AtomicLong();
  private final AtomicLong txFrames = new AtomicLong();
  private volatile boolean shutdownRequested;
  private volatile boolean keepAliveStarted;
  private volatile boolean accountOptionSent;
  private volatile boolean switchChannelRequested;
  private volatile boolean switchPending;
  private volatile boolean vipFrameSent;
  private volatile boolean membershipSent;

  SessionConnectionActivity() {
    this(System::nanoTime);
  }

  SessionConnectionActivity(LongSupplier nanoClock) {
    this.nanoClock = Objects.requireNonNull(nanoClock, "nanoClock");
    long now = this.nanoClock.getAsLong();
    this.createdNanos = now;
    this.lastRxNanos = new AtomicLong(now);
    this.lastTxNanos = new AtomicLong(now);
  }

  boolean switchChannelRequested() {
    return this.switchChannelRequested;
  }

  void switchChannelRequested(boolean inputSwitchChannelRequested) {
    this.switchChannelRequested = inputSwitchChannelRequested;
  }

  boolean switchPending() {
    return this.switchPending;
  }

  void switchPending(boolean inputSwitchPending) {
    this.switchPending = inputSwitchPending;
  }

  boolean accountOptionSent() {
    return this.accountOptionSent;
  }

  void accountOptionSent(boolean inputAccountOptionSent) {
    this.accountOptionSent = inputAccountOptionSent;
  }

  boolean keepAliveStarted() {
    return this.keepAliveStarted;
  }

  void keepAliveStarted(boolean inputKeepAliveStarted) {
    this.keepAliveStarted = inputKeepAliveStarted;
  }

  boolean shutdownRequested() {
    return this.shutdownRequested;
  }

  void shutdownRequested(boolean inputShutdownRequested) {
    this.shutdownRequested = inputShutdownRequested;
  }

  boolean membershipSent() {
    return this.membershipSent;
  }

  void membershipSent(boolean inputMembershipSent) {
    this.membershipSent = inputMembershipSent;
  }

  boolean vipFrameSent() {
    return this.vipFrameSent;
  }

  void vipFrameSent(boolean inputVipFrameSent) {
    this.vipFrameSent = inputVipFrameSent;
  }

  void countRx(int byteCount) {
    this.rxBytes.addAndGet((long) byteCount);
    this.lastRxNanos.set(this.nanoClock.getAsLong());
  }

  void countTx(int byteCount) {
    this.txBytes.addAndGet((long) byteCount);
    this.lastTxNanos.set(this.nanoClock.getAsLong());
  }

  void countRxFrame() {
    this.rxFrames.incrementAndGet();
    this.lastRxNanos.set(this.nanoClock.getAsLong());
  }

  void countTxFrame() {
    this.txFrames.incrementAndGet();
    this.lastTxNanos.set(this.nanoClock.getAsLong());
  }

  long receivedBytes() {
    return this.rxBytes.get();
  }

  long sentBytes() {
    return this.txBytes.get();
  }

  long receivedFrames() {
    return this.rxFrames.get();
  }

  long createdNanos() {
    return this.createdNanos;
  }

  long lastRxNanos() {
    return this.lastRxNanos.get();
  }

  long lastTxNanos() {
    return this.lastTxNanos.get();
  }

  long lastActivityNanos() {
    long rx = this.lastRxNanos.get();
    long tx = this.lastTxNanos.get();
    return (rx - tx) >= 0L ? rx : tx;
  }

  long idleNanos() {
    return idleNanos(this.nanoClock.getAsLong());
  }

  long idleNanos(long nowNanos) {
    long elapsed = nowNanos - lastActivityNanos();
    return elapsed > 0L ? elapsed : 0L;
  }

  void markActivity() {
    long now = this.nanoClock.getAsLong();
    this.lastRxNanos.set(now);
    this.lastTxNanos.set(now);
  }

  String stats() {
    return String.format(
        "rx=%dB/%d\u5e27 tx=%dB/%d\u5e27",
        this.rxBytes.get(), this.rxFrames.get(), this.txBytes.get(), this.txFrames.get());
  }
}
