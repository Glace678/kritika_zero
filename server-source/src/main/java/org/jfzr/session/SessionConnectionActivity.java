// Connection activity counters and ordinary one-shot service notifications.
// Updated on the owning game session event loop; field visibility semantics are unchanged.
package org.jfzr.session;

import java.util.concurrent.atomic.AtomicLong;

final class SessionConnectionActivity {
  private final AtomicLong rxBytes = new AtomicLong();
  private final AtomicLong txBytes = new AtomicLong();
  private final AtomicLong rxFrames = new AtomicLong();
  private final AtomicLong txFrames = new AtomicLong();
  private volatile boolean shutdownRequested;
  private volatile boolean keepAliveStarted;
  private volatile boolean accountOptionSent;
  private volatile boolean switchChannelRequested;
  private volatile boolean vipFrameSent;
  private volatile boolean membershipSent;

  boolean switchChannelRequested() {
    return this.switchChannelRequested;
  }

  void switchChannelRequested(boolean inputSwitchChannelRequested) {
    this.switchChannelRequested = inputSwitchChannelRequested;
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
  }

  void countTx(int byteCount) {
    this.txBytes.addAndGet((long) byteCount);
  }

  void countRxFrame() {
    this.rxFrames.incrementAndGet();
  }

  void countTxFrame() {
    this.txFrames.incrementAndGet();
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

  String stats() {
    return String.format(
        "rx=%dB/%d\u5e27 tx=%dB/%d\u5e27",
        this.rxBytes.get(), this.rxFrames.get(), this.txBytes.get(), this.txFrames.get());
  }
}
