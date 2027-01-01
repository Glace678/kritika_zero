// 【模块职责】维护单连接入站 1 秒滑动窗口与 100ms 子窗口突发限流、字节速率、单次读帧预算与累计缓冲上限。
// 【上游入口与下游输出】ConnectionHandler 在读入和派发帧前调用，基于单调时钟判定是否超限。
// 【线程模型与不变量】由单连接 Netty EventLoop 线程独占访问，无锁、负数拒绝且时钟倒退不赠送额度。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整默认阈值或窗口逻辑后执行 TcpEventLoopOwnershipRegression 与 L046QuotaAndRateLimitTest。
package org.jfzr.net;

import java.util.Arrays;
import java.util.concurrent.TimeUnit;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.session.Stage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class InboundRateLimiter {
  private static final Logger log = LoggerFactory.getLogger(InboundRateLimiter.class);

  public static final String PROP_MAX_PPS_WORLD_STATUS = "jfzr.net.maxPps.worldstatus";
  public static final String PROP_MAX_PPS_GATEWAY = "jfzr.net.maxPps.gateway";
  public static final String PROP_MAX_PPS_GAME = "jfzr.net.maxPps.game";
  public static final String PROP_MAX_BURST_WORLD_STATUS = "jfzr.net.maxBurst100ms.worldstatus";
  public static final String PROP_MAX_BURST_GATEWAY = "jfzr.net.maxBurst100ms.gateway";
  public static final String PROP_MAX_BURST_GAME = "jfzr.net.maxBurst100ms.game";
  public static final String PROP_MAX_BPS = "jfzr.net.maxBps";
  public static final String PROP_MAX_BPS_UNAUTH = "jfzr.net.maxBps.unauth";
  public static final String PROP_MAX_FRAMES_PER_READ = "jfzr.net.maxFramesPerRead";
  public static final String PROP_MAX_ACC_BYTES = "jfzr.net.maxAccBytes";

  public static final int DEFAULT_MAX_PPS_WORLD_STATUS = 16;
  public static final int DEFAULT_MAX_PPS_GATEWAY = 32;
  public static final int DEFAULT_MAX_PPS_GAME = 200;
  public static final int DEFAULT_MAX_BURST_WORLD_STATUS = 16;
  public static final int DEFAULT_MAX_BURST_GATEWAY = 16;
  public static final int DEFAULT_MAX_BURST_GAME = 40;
  public static final int DEFAULT_MAX_BPS = 256 * 1024;
  public static final int DEFAULT_MAX_BPS_UNAUTH = 16 * 1024;
  public static final int DEFAULT_MAX_FRAMES_PER_READ_UNAUTH = 8;
  public static final int DEFAULT_MAX_FRAMES_PER_READ_GAME = 16;
  public static final int DEFAULT_MAX_FRAMES_PER_READ = DEFAULT_MAX_FRAMES_PER_READ_GAME;
  public static final int DEFAULT_MAX_ACC_BYTES = 2 * FrameCodec.MAX_FRAME_U16;

  private static final int WINDOW_BUCKETS = 10;
  private static final long BUCKET_NANOS = TimeUnit.SECONDS.toNanos(1) / WINDOW_BUCKETS;

  private final Stage stage;
  private final int preAuthMaxFramesPerSec;
  private final int preAuthMaxBurstFramesPer100Ms;
  private final int preAuthMaxBytesPerSec;
  private final int preAuthMaxFramesPerRead;
  private final int authMaxFramesPerSec;
  private final int authMaxBurstFramesPer100Ms;
  private final int authMaxBytesPerSec;
  private final int authMaxFramesPerRead;
  private final int maxAccBytes;

  private int maxFramesPerSec;
  private int maxBurstFramesPer100Ms;
  private int maxBytesPerSec;
  private int maxFramesPerRead;
  private boolean authenticated;

  private final int[] frameBuckets = new int[WINDOW_BUCKETS];
  private final int[] byteBuckets = new int[WINDOW_BUCKETS];
  private long windowStartNanos;
  private int currentBucketSlot;
  private boolean windowInitialized;
  private int windowFrames;
  private int windowBytes;

  public InboundRateLimiter(Stage stage) {
    this.stage = stage == null ? Stage.WORLD_STATUS : stage;
    this.authMaxFramesPerSec = resolveMaxPps(this.stage);
    this.authMaxBurstFramesPer100Ms =
        Math.min(resolveMaxBurst(this.stage), this.authMaxFramesPerSec);
    this.authMaxBytesPerSec = resolveMaxBps(this.stage);
    this.authMaxFramesPerRead = resolveMaxFramesPerRead(this.stage);
    if (this.stage == Stage.GAME) {
      this.preAuthMaxFramesPerSec =
          Math.min(resolveMaxPps(Stage.GATEWAY), this.authMaxFramesPerSec);
      this.preAuthMaxBurstFramesPer100Ms =
          Math.min(
              Math.min(resolveMaxBurst(Stage.GATEWAY), this.authMaxBurstFramesPer100Ms),
              this.preAuthMaxFramesPerSec);
      this.preAuthMaxBytesPerSec =
          Math.min(resolveMaxBps(Stage.GATEWAY), this.authMaxBytesPerSec);
      this.preAuthMaxFramesPerRead =
          Math.min(resolveMaxFramesPerRead(Stage.GATEWAY), this.authMaxFramesPerRead);
    } else {
      this.preAuthMaxFramesPerSec = this.authMaxFramesPerSec;
      this.preAuthMaxBurstFramesPer100Ms = this.authMaxBurstFramesPer100Ms;
      this.preAuthMaxBytesPerSec = this.authMaxBytesPerSec;
      this.preAuthMaxFramesPerRead = this.authMaxFramesPerRead;
    }
    this.maxAccBytes = readPositiveInt(PROP_MAX_ACC_BYTES, DEFAULT_MAX_ACC_BYTES);
    this.applyPreAuthTier();
  }

  public void promoteAuthenticated() {
    if (this.authenticated || this.stage != Stage.GAME) {
      return;
    }
    this.authenticated = true;
    this.maxFramesPerSec = this.authMaxFramesPerSec;
    this.maxBurstFramesPer100Ms = this.authMaxBurstFramesPer100Ms;
    this.maxBytesPerSec = this.authMaxBytesPerSec;
    this.maxFramesPerRead = this.authMaxFramesPerRead;
  }

  private void applyPreAuthTier() {
    this.authenticated = false;
    this.maxFramesPerSec = this.preAuthMaxFramesPerSec;
    this.maxBurstFramesPer100Ms = this.preAuthMaxBurstFramesPer100Ms;
    this.maxBytesPerSec = this.preAuthMaxBytesPerSec;
    this.maxFramesPerRead = this.preAuthMaxFramesPerRead;
  }

  public void reset() {
    Arrays.fill(this.frameBuckets, 0);
    Arrays.fill(this.byteBuckets, 0);
    this.windowStartNanos = 0L;
    this.currentBucketSlot = 0;
    this.windowInitialized = false;
    this.windowFrames = 0;
    this.windowBytes = 0;
    this.applyPreAuthTier();
  }

  public boolean tryConsumeBytes(int bytes) {
    return tryConsumeBytes(System.nanoTime(), bytes);
  }

  public boolean tryConsumeBytes(long nowNanos, int bytes) {
    if (bytes < 0) {
      return false;
    }
    this.advanceWindow(nowNanos);
    if (bytes == 0) {
      return true;
    }
    if ((long) this.windowBytes + (long) bytes > this.maxBytesPerSec) {
      return false;
    }
    this.byteBuckets[this.currentBucketSlot] += bytes;
    this.windowBytes += bytes;
    return true;
  }

  public boolean tryConsumeFrame() {
    return tryConsumeFrame(System.nanoTime());
  }

  public boolean tryConsumeFrame(long nowNanos) {
    this.advanceWindow(nowNanos);
    if (this.windowFrames >= this.maxFramesPerSec) {
      return false;
    }
    if (this.frameBuckets[this.currentBucketSlot] >= this.maxBurstFramesPer100Ms) {
      return false;
    }
    this.frameBuckets[this.currentBucketSlot]++;
    this.windowFrames++;
    return true;
  }

  public int maxFramesPerSec() {
    return this.maxFramesPerSec;
  }

  public int maxBurstFramesPer100Ms() {
    return this.maxBurstFramesPer100Ms;
  }

  public int maxBytesPerSec() {
    return this.maxBytesPerSec;
  }

  public int maxFramesPerRead() {
    return this.maxFramesPerRead;
  }

  public int maxAccBytes() {
    return this.maxAccBytes;
  }

  public int windowFrames() {
    return this.windowFrames;
  }

  public int subWindowFrames() {
    return this.frameBuckets[this.currentBucketSlot];
  }

  public int windowBytes() {
    return this.windowBytes;
  }

  private void advanceWindow(long nowNanos) {
    if (!this.windowInitialized) {
      this.windowStartNanos = nowNanos;
      this.currentBucketSlot = 0;
      this.windowInitialized = true;
      return;
    }
    long elapsed = nowNanos - this.windowStartNanos;
    if (elapsed < 0L) {
      this.windowStartNanos = nowNanos;
      return;
    }
    long steps = elapsed / BUCKET_NANOS;
    if (steps <= 0L) {
      return;
    }
    if (steps >= WINDOW_BUCKETS) {
      Arrays.fill(this.frameBuckets, 0);
      Arrays.fill(this.byteBuckets, 0);
      this.windowFrames = 0;
      this.windowBytes = 0;
      this.currentBucketSlot = 0;
      this.windowStartNanos = nowNanos;
      return;
    }
    for (int i = 0; i < steps; i++) {
      this.currentBucketSlot = (this.currentBucketSlot + 1) % WINDOW_BUCKETS;
      this.windowFrames -= this.frameBuckets[this.currentBucketSlot];
      this.windowBytes -= this.byteBuckets[this.currentBucketSlot];
      this.frameBuckets[this.currentBucketSlot] = 0;
      this.byteBuckets[this.currentBucketSlot] = 0;
    }
    this.windowStartNanos += steps * BUCKET_NANOS;
  }

  private static int resolveMaxPps(Stage stage) {
    return switch (stage) {
      case WORLD_STATUS -> readPositiveInt(PROP_MAX_PPS_WORLD_STATUS, DEFAULT_MAX_PPS_WORLD_STATUS);
      case GATEWAY -> readPositiveInt(PROP_MAX_PPS_GATEWAY, DEFAULT_MAX_PPS_GATEWAY);
      case GAME -> readPositiveInt(PROP_MAX_PPS_GAME, DEFAULT_MAX_PPS_GAME);
    };
  }

  private static int resolveMaxBurst(Stage stage) {
    return switch (stage) {
      case WORLD_STATUS -> readPositiveInt(PROP_MAX_BURST_WORLD_STATUS, DEFAULT_MAX_BURST_WORLD_STATUS);
      case GATEWAY -> readPositiveInt(PROP_MAX_BURST_GATEWAY, DEFAULT_MAX_BURST_GATEWAY);
      case GAME -> readPositiveInt(PROP_MAX_BURST_GAME, DEFAULT_MAX_BURST_GAME);
    };
  }

  private static int resolveMaxBps(Stage stage) {
    if (stage == Stage.GAME) {
      return readPositiveInt(PROP_MAX_BPS, DEFAULT_MAX_BPS);
    }
    return readPositiveInt(PROP_MAX_BPS_UNAUTH, DEFAULT_MAX_BPS_UNAUTH);
  }

  private static int resolveMaxFramesPerRead(Stage stage) {
    int fallback =
        stage == Stage.GAME ? DEFAULT_MAX_FRAMES_PER_READ_GAME : DEFAULT_MAX_FRAMES_PER_READ_UNAUTH;
    return readPositiveInt(PROP_MAX_FRAMES_PER_READ, fallback);
  }

  private static int readPositiveInt(String property, int fallback) {
    String raw = System.getProperty(property);
    if (raw == null || raw.isBlank()) {
      return fallback;
    }
    try {
      int parsed = Integer.parseInt(raw.trim());
      return parsed > 0 ? parsed : fallback;
    } catch (NumberFormatException ex) {
      log.warn("Invalid integer property {}='{}', using default {}", property, raw, fallback);
      return fallback;
    }
  }
}
