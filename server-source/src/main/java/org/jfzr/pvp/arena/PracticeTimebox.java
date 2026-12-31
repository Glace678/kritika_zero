// 【模块职责】维护自有双席练习房最近 600 展示帧与回溯热身的循环时间轴。
// 【上游入口与下游输出】每步接收两个练习输入字，提供回退、快照与可重放轨迹。
// 【线程模型与不变量】仅创建线程可推进或读快照；超出留存范围的帧不能恢复。
// 【安全修改指南】保持帧号与循环槽一致、分支后代次更新，不附着现存联机房。
package org.jfzr.pvp.arena;

// 本机自有的双席 60 Hz 训练时间轴。不能附着到现存联机会话，也不导入任何外部快照。
public final class PracticeTimebox {
  public static final int DISPLAY = 600;
  private static final int CAPACITY = 640; // 600 帧展示 + 至少 32 帧既有回溯热身
  private final DuelTimeline live = new DuelTimeline(1, 2);
  private final DuelFrame[] rows = new DuelFrame[CAPACITY];
  private final long[] intervals = new long[CAPACITY];
  private final long[] stateHashes = new long[CAPACITY];
  private final byte[] stateBytes = new byte[DuelTimeline.BYTES];
  private final Thread owner = Thread.currentThread();
  private long high, lastNanos;
  private int generation;

  public PracticeTimebox() {
    for (int i = 0; i < CAPACITY; i++) {
      rows[i] = new DuelFrame(1, 2);
      rows[i].tick = -1;
    }
    live.copyTrusted(0, rows[0]);
    rememberHash(0);
    lastNanos = System.nanoTime();
  }

  private void owner() {
    if (Thread.currentThread() != owner) {
      throw new IllegalStateException("practice timebox owner required");
    }
  }

  public long tick() {
    owner();
    return live.tick();
  }

  public int generation() {
    owner();
    return generation;
  }

  public long oldest() {
    owner();
    return Math.max(0, high - CAPACITY + 1);
  }

  public boolean step(int left, int right) {
    owner();
    if (!live.advance(left, right)) {
      return false;
    }
    long t = live.tick(), now = System.nanoTime();
    int index = (int) (t % CAPACITY);
    live.copyTrusted(t, rows[index]);
    rememberHash(index);
    intervals[index] = Math.max(0, now - lastNanos);
    lastNanos = now;
    high = Math.max(high, t);
    return true;
  }

  private void rememberHash(int index) {
    rows[index].write(stateBytes, 0);
    long h = 0xcbf29ce484222325L;
    for (byte b : stateBytes) {
      h ^= b & 255;
      h *= 0x100000001b3L;
    }
    stateHashes[index] = h;
  }

  DuelFrame row(long t) {
    owner();
    if (t < oldest() || t > live.tick() || t < 0 || rows[(int) (t % CAPACITY)].tick != t) {
      throw new IllegalArgumentException("practice frame not retained");
    }
    return rows[(int) (t % CAPACITY)];
  }

  public long hash(long t) {
    row(t);
    return stateHashes[(int) (t % CAPACITY)];
  }

  long elapsed(long t) {
    row(t);
    return intervals[(int) (t % CAPACITY)];
  }

  public int snapshot(long t, byte[] out, int offset) {
    return row(t).write(out, offset);
  }

  public long rewindFrames(int count) {
    owner();
    if (count < 1 || count > DISPLAY) {
      throw new IllegalArgumentException("rewind range is 1..600 frames");
    }
    long target = live.tick() - count;
    if (target < 0 || Math.max(0, target - DuelTimeline.WINDOW + 1) < oldest()) {
      throw new IllegalArgumentException("complete earlier practice context not retained");
    }
    live.restoreTrusted(rows, target);
    generation++;
    lastNanos = System.nanoTime();
    return target;
  }

  public int available() {
    owner();
    int n = (int) Math.min(DISPLAY, live.tick());
    while (n > 0 && PracticeDlrPlan.forWindow(live.tick(), n).base() < oldest()) {
      n--;
    }
    return n;
  }

  public PracticeDlrTape save(int count) {
    owner();
    return PracticeDlrTape.capture(this, count);
  }

  public double[] display() {
    DuelFrame r = row(tick());
    return new double[] {
      r.left.x,
      r.left.z,
      r.right.x,
      r.right.z,
      r.left.state[DuelFrame.HP],
      r.right.state[DuelFrame.HP]
    };
  }
}
