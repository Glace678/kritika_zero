/*
 * 【模块职责】对服务端正式双人时间轴做逐帧回放、漏帧再送、顿帧和边界负对照，写出独立字节流。
 * 【上游入口与下游输出】由客户端跨端验证脚本给定固定小端测试输入，输出原始状态和每步纳秒。
 * 【线程模型与不变量】单进程单写；初次回放不预热，不允许修正凭空改变其他席位或早期帧。
 * 【安全修改指南（供人类与轻量 AI 阅读）】只在隔离目录运行，使用新输出文件；任一不符立即失败并报告种子。
 */
package org.jfzr.pvp.arena;

import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;

public final class DuelReplay {
  private static final int SIZE = DuelTimeline.BYTES;
  private static final int KEY = 35;
  private static final int LAST = KEY + 9;
  private static final int FRAMES = 1000;
  private final ByteBuffer input;
  private final long first;
  private final long second;
  private int seed;

  private DuelReplay(Path path) throws IOException {
    input = ByteBuffer.wrap(Files.readAllBytes(path)).order(ByteOrder.LITTLE_ENDIAN);
    first = input.getLong();
    second = input.getLong();
  }

  private void require(boolean ok, String message) {
    if (!ok) {
      throw new AssertionError(message + ": " + seed);
    }
  }

  private void replay(OutputStream out, Path timing) throws IOException {
    DuelTimeline room = new DuelTimeline(first, second);
    byte[] state = new byte[SIZE];
    long[] costs = new long[FRAMES];
    for (int i = 0; i < FRAMES; ++i) {
      int a = input.getInt();
      int b = input.getInt();
      long before = System.nanoTime();
      boolean advanced = room.advance(a, b);
      costs[i] = System.nanoTime() - before;
      require(advanced && room.tick() == i + 1, "cannot advance");
      require(room.snapshot(state, 0) == SIZE, "snapshot failed");
      out.write(state);
    }
    StringBuilder result = new StringBuilder().append(ProcessHandle.current().pid());
    for (long cost : costs) {
      result.append(' ').append(cost);
    }
    Files.writeString(timing, result.toString(), StandardOpenOption.CREATE_NEW);
  }

  private void rejectInvalid(DuelTimeline room, long uid, byte[] before) {
    byte[] after = new byte[SIZE];
    require(!room.correct(KEY - 1, uid, 0), "expired frame");
    require(!room.correct(KEY, Long.MAX_VALUE, 0), "foreign seat");
    require(!room.correct(KEY, uid, -1), "invalid word");
    require(!room.correct(LAST + 1, uid, 0), "future input");
    require(!room.advance(3, 0), "invalid axis");
    require(!room.advance(0, 2001 << 8), "RTT out of range");
    require(room.history(LAST - 32, after, 0) == 0, "expired slot");
    require(room.history(LAST - 31, after, 0) == SIZE, "oldest slot");
    require(room.snapshot(after, 1) == 0, "short snapshot");
    require(room.snapshot(after, 0) == SIZE && Arrays.equals(before, after), "invalid input mutated room");
  }

  private void compare(DuelTimeline original, DuelTimeline late, byte[] state) {
    byte[] actual = new byte[SIZE];
    for (int t = LAST - 31; t <= LAST; ++t) {
      require(original.history(t, state, 0) == SIZE, "missing reference history");
      require(late.history(t, actual, 0) == SIZE, "missing corrected history");
      require(Arrays.equals(state, actual), "rollback divergence at " + t);
    }
  }

  private void verifyHolds(DuelTimeline room, int actor) {
    byte[] current = new byte[SIZE];
    byte[] prior = new byte[SIZE];
    int a = 48 + 128 * actor;
    int b = 48 + 128 * (1 - actor);
    require(room.history(KEY, prior, 0) == SIZE, "missing action frame");
    for (int count = 1; count <= 6; ++count) {
      require(room.history(KEY + count, current, 0) == SIZE, "missing frozen frame");
      checkHold(prior, current, a, count <= 3);
      checkHold(prior, current, b, count <= 5);
      System.arraycopy(current, 0, prior, 0, SIZE);
    }
  }

  private void checkHold(byte[] prior, byte[] current, int base, boolean expected) {
    require(((current[base + 116] & 1) != 0) == expected, "bad shared stop interval");
    int frame = base + 64;
    boolean sameAction = Arrays.equals(prior, frame, frame + 4, current, frame, frame + 4);
    require(sameAction == expected, "action counter drift");
    if (expected) {
      require(Arrays.equals(prior, base, base + 56, current, base, base + 56), "gravity or position drift");
    }
  }

  private void property(OutputStream out, boolean freeze) throws IOException {
    seed = input.getInt();
    int owner = seed & 1;
    long uid = owner == 0 ? first : second;
    DuelTimeline original = new DuelTimeline(first, second);
    DuelTimeline late = new DuelTimeline(first, second);
    int revision = 0;
    for (int t = 1; t <= LAST; ++t) {
      int a = input.getInt();
      int b = input.getInt();
      require(original.advance(a, b), "reference advance");
      if (t == KEY) {
        revision = owner == 0 ? a : b;
        if (owner == 0) {
          a = 0;
        } else {
          b = 0;
        }
      }
      require(late.advance(a, b), "predicted advance");
    }
    byte[] state = new byte[SIZE];
    byte[] missing = new byte[SIZE];
    require(original.snapshot(state, 0) == SIZE && late.snapshot(missing, 0) == SIZE, "lost state");
    require(!Arrays.equals(state, missing), "negative control had no effect");
    rejectInvalid(late, uid, missing);
    require(late.correct(KEY, uid, revision), "correction rejected");
    compare(original, late, state);
    require(late.correct(KEY, uid, revision), "duplicate correction rejected");
    compare(original, late, state);
    if (freeze) {
      verifyHolds(late, owner);
    }
    out.write(state);
  }

  private void run(Path snapshots, Path timings) throws IOException {
    try (OutputStream file = Files.newOutputStream(snapshots, StandardOpenOption.CREATE_NEW);
         OutputStream out = new BufferedOutputStream(file)) {
      replay(out, timings);
      for (int k = 0; k < 20000; ++k) {
        property(out, k >= 10000);
      }
      require(!input.hasRemaining(), "unexpected trailing bytes");
    }
  }

  public static void main(String[] args) throws IOException {
    DuelReplay replay = new DuelReplay(Path.of(args[0]));
    replay.run(Path.of(args[1]), Path.of(args[2]));
  }
}
