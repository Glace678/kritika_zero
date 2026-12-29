// 【模块职责】维护单连接入站帧率、字节速率、单次读帧预算与累计缓冲上限。
// 【上游入口与下游输出】ConnectionHandler 在读入和派发帧前调用，按 1 秒滑动窗口判定是否超限。
// 【线程模型与不变量】由单连接 Netty EventLoop 线程独占访问，无锁且不分配运行期对象。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整默认阈值或窗口逻辑后执行 Phase4TransportRegression。
package org.jfzr.net;

import java.util.Arrays;
import java.util.concurrent.TimeUnit;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.session.Stage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

final class InboundRateLimiter {
  private static final Logger log = LoggerFactory.getLogger(InboundRateLimiter.class);

  static final String PROP_MAX_PPS_WORLD_STATUS = "jfzr.net.maxPps.worldstatus";
  static final String PROP_MAX_PPS_GATEWAY = "jfzr.net.maxPps.gateway";
  static final String PROP_MAX_PPS_GAME = "jfzr.net.maxPps.game";
  static final String PROP_MAX_BPS = "jfzr.net.maxBps";
  static final String PROP_MAX_FRAMES_PER_READ = "jfzr.net.maxFramesPerRead";
  static final String PROP_MAX_ACC_BYTES = "jfzr.net.maxAccBytes";

  static final int DEFAULT_MAX_PPS_WORLD_STATUS = 16;
  static final int DEFAULT_MAX_PPS_GATEWAY = 32;
  static final int DEFAULT_MAX_PPS_GAME = 200;
  static final int DEFAULT_MAX_BPS = 256 * 1024;
  static final int DEFAULT_MAX_FRAMES_PER_READ = 64;
  static final int DEFAULT_MAX_ACC_BYTES = 2 * FrameCodec.MAX_FRAME_U16;

  private static final int WINDOW_BUCKETS = 10;
  private static final long BUCKET_NANOS = TimeUnit.SECONDS.toNanos(1) / WINDOW_BUCKETS;

  private final int maxFramesPerSec;
  private final int maxBytesPerSec;
  private final int maxFramesPerRead;
  private final int maxAccBytes;

  private final int[] frameBuckets = new int[WINDOW_BUCKETS];
  private final int[] byteBuckets = new int[WINDOW_BUCKETS];
  private long windowBucketIndex;
  private boolean windowInitialized;
  private int windowFrames;
  private int windowBytes;

  InboundRateLimiter(Stage stage) {
    this.maxFramesPerSec = resolveMaxPps(stage);
    this.maxBytesPerSec = readPositiveInt(PROP_MAX_BPS, DEFAULT_MAX_BPS);
    this.maxFramesPerRead = readPositiveInt(PROP_MAX_FRAMES_PER_READ, DEFAULT_MAX_FRAMES_PER_READ);
    this.maxAccBytes = readPositiveInt(PROP_MAX_ACC_BYTES, DEFAULT_MAX_ACC_BYTES);
  }

  void reset() {
    Arrays.fill(this.frameBuckets, 0);
    Arrays.fill(this.byteBuckets, 0);
    this.windowBucketIndex = 0L;
    this.windowInitialized = false;
    this.windowFrames = 0;
    this.windowBytes = 0;
  }

  boolean tryConsumeBytes(long nowNanos, int bytes) {
    this.advanceWindow(nowNanos);
    if ((long) this.windowBytes + bytes > this.maxBytesPerSec) {
      return false;
    }
    int slot = Math.floorMod(this.windowBucketIndex, WINDOW_BUCKETS);
    this.byteBuckets[slot] += bytes;
    this.windowBytes += bytes;
    return true;
  }

  boolean tryConsumeFrame(long nowNanos) {
    this.advanceWindow(nowNanos);
    if (this.windowFrames + 1 > this.maxFramesPerSec) {
      return false;
    }
    int slot = Math.floorMod(this.windowBucketIndex, WINDOW_BUCKETS);
    this.frameBuckets[slot]++;
    this.windowFrames++;
    return true;
  }

  int maxFramesPerSec() {
    return this.maxFramesPerSec;
  }

  int maxBytesPerSec() {
    return this.maxBytesPerSec;
  }

  int maxFramesPerRead() {
    return this.maxFramesPerRead;
  }

  int maxAccBytes() {
    return this.maxAccBytes;
  }

  int windowFrames() {
    return this.windowFrames;
  }

  int windowBytes() {
    return this.windowBytes;
  }

  private void advanceWindow(long nowNanos) {
    long bucket = Math.floorDiv(nowNanos, BUCKET_NANOS);
    if (!this.windowInitialized) {
      this.windowBucketIndex = bucket;
      this.windowInitialized = true;
      return;
    }
    long delta = bucket - this.windowBucketIndex;
    if (delta <= 0L) {
      return;
    }
    if (delta >= WINDOW_BUCKETS) {
      Arrays.fill(this.frameBuckets, 0);
      Arrays.fill(this.byteBuckets, 0);
      this.windowFrames = 0;
      this.windowBytes = 0;
    } else {
      for (long step = 1L; step <= delta; step++) {
        int slot = Math.floorMod(this.windowBucketIndex + step, WINDOW_BUCKETS);
        this.windowFrames -= this.frameBuckets[slot];
        this.windowBytes -= this.byteBuckets[slot];
        this.frameBuckets[slot] = 0;
        this.byteBuckets[slot] = 0;
      }
    }
    this.windowBucketIndex = bucket;
  }

  private static int resolveMaxPps(Stage stage) {
    return switch (stage) {
      case WORLD_STATUS -> readPositiveInt(PROP_MAX_PPS_WORLD_STATUS, DEFAULT_MAX_PPS_WORLD_STATUS);
      case GATEWAY -> readPositiveInt(PROP_MAX_PPS_GATEWAY, DEFAULT_MAX_PPS_GATEWAY);
      case GAME -> readPositiveInt(PROP_MAX_PPS_GAME, DEFAULT_MAX_PPS_GAME);
    };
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
