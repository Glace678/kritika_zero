/* 【模块职责】验证 PracticeDlrTape 结构边界、数组防御拷贝与 PracticeTimebox.oldest 线程封闭回归。
 * 【上下游】直接调用 org.jfzr.pvp.arena.PracticeDlrTape 与 PracticeTimebox，兼容 Phase18ReplayProof 校验分层。
 * 【线程模型与不变量】主测试线程拥有 PracticeTimebox，外部工作线程调用 oldest() 必须抛出 IllegalStateException。
 * 【修改指南】运行 L140FrameSyncHardeningTest 与 Phase18ReplayProof --defensive-boundaries 验证全部断言。
 */
package org.jfzr.hardening;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicReference;
import org.jfzr.pvp.arena.DuelTimeline;
import org.jfzr.pvp.arena.PracticeDlrTape;
import org.jfzr.pvp.arena.PracticeTimebox;

public final class L140FrameSyncHardeningTest {
  private L140FrameSyncHardeningTest() {}

  private static byte[] frameBytes(
      double lx, double lz, double rx, double rz, int lhp, int rhp) {
    return ByteBuffer.allocate(PracticeDlrTape.TRACK_BYTES)
        .order(ByteOrder.LITTLE_ENDIAN)
        .putDouble(lx)
        .putDouble(lz)
        .putDouble(rx)
        .putDouble(rz)
        .putInt(lhp)
        .putInt(rhp)
        .array();
  }

  private static void expectIllegalArgument(Runnable action, String label) {
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      return;
    }
    throw new AssertionError("expected IllegalArgumentException: " + label);
  }

  private static void testInvalidConstructionAndBounds() {
    byte[] dlr = new byte[] {1, 2, 3, 4};
    byte[] oneFrame = frameBytes(1.0, 2.0, 3.0, 4.0, 100, 90);
    expectIllegalArgument(() -> new PracticeDlrTape(-1, 0, dlr, new byte[80]), "negative first");
    expectIllegalArgument(() -> new PracticeDlrTape(5, 4, dlr, oneFrame), "last < first");
    expectIllegalArgument(
        () -> new PracticeDlrTape(0, Integer.MAX_VALUE, dlr, oneFrame), "int overflow span");
    expectIllegalArgument(
        () -> new PracticeDlrTape(Integer.MIN_VALUE, Integer.MAX_VALUE, dlr, oneFrame),
        "min to max overflow");
    expectIllegalArgument(
        () ->
            new PracticeDlrTape(
                1,
                PracticeTimebox.DISPLAY + 1,
                dlr,
                new byte[(PracticeTimebox.DISPLAY + 1) * PracticeDlrTape.TRACK_BYTES]),
        "span exceeds DISPLAY");
    expectIllegalArgument(() -> new PracticeDlrTape(1, 1, null, oneFrame), "null dlr");
    expectIllegalArgument(() -> new PracticeDlrTape(1, 1, new byte[0], oneFrame), "empty dlr");
    expectIllegalArgument(() -> new PracticeDlrTape(1, 1, dlr, null), "null projection");
    expectIllegalArgument(
        () -> new PracticeDlrTape(1, 1, dlr, new byte[PracticeDlrTape.TRACK_BYTES - 1]),
        "short projection");
    expectIllegalArgument(() -> new PracticeDlrTape(1, 2, dlr, oneFrame), "two-frame mismatch");

    var valid = new PracticeDlrTape(1, 1, dlr, oneFrame);
    expectIllegalArgument(() -> valid.at(-1), "negative at index");
    expectIllegalArgument(() -> valid.at(1), "out-of-range at index");
  }

  private static void testDefensiveCopies() {
    byte[] dlrInput = new byte[] {10, 20, 30, 40};
    byte[] projInput = frameBytes(12.5, -3.25, 8.75, 4.5, 950, 820);
    byte[] expectedDlr = dlrInput.clone();
    byte[] expectedProj = projInput.clone();

    var tape = new PracticeDlrTape(1, 1, dlrInput, projInput);
    Arrays.fill(dlrInput, (byte) 0x7f);
    Arrays.fill(projInput, (byte) 0x7f);

    if (!Arrays.equals(expectedDlr, tape.dlr()) || !Arrays.equals(expectedProj, tape.projection())) {
      throw new AssertionError("mutating constructor input corrupted PracticeDlrTape");
    }

    byte[] leakedDlr = tape.dlr();
    byte[] leakedProj = tape.projection();
    Arrays.fill(leakedDlr, (byte) 0);
    Arrays.fill(leakedProj, (byte) 0);

    if (!Arrays.equals(expectedDlr, tape.dlr()) || !Arrays.equals(expectedProj, tape.projection())) {
      throw new AssertionError("mutating accessor return arrays corrupted PracticeDlrTape");
    }
    double[] frame = tape.at(0);
    if (frame[0] != 12.5
        || frame[1] != -3.25
        || frame[2] != 8.75
        || frame[3] != 4.5
        || frame[4] != 950.0
        || frame[5] != 820.0) {
      throw new AssertionError("at(0) corrupted after external mutation: " + Arrays.toString(frame));
    }
  }

  private static void testOldestOwnerThreadCheck() throws InterruptedException {
    var box = new PracticeTimebox();
    if (box.oldest() != 0L) {
      throw new AssertionError("initial oldest() expected 0, got " + box.oldest());
    }
    for (int i = 0; i < 650; i++) {
      box.step(DuelTimeline.input(1, 0, 0, 0, 0), 0);
    }
    if (box.oldest() != 11L) {
      throw new AssertionError("oldest() after 650 steps expected 11, got " + box.oldest());
    }

    var caught = new AtomicReference<Throwable>();
    Thread alien =
        new Thread(
            () -> {
              try {
                box.oldest();
              } catch (Throwable t) {
                caught.set(t);
              }
            },
            "l140-alien-oldest-reader");
    alien.start();
    alien.join(5000);
    if (!(caught.get() instanceof IllegalStateException)) {
      throw new AssertionError(
          "expected IllegalStateException from non-owner oldest(), got: " + caught.get());
    }
  }

  private static void testCaptureAndPhase18Compatibility() {
    var box = new PracticeTimebox();
    for (int i = 0; i < 5; i++) {
      box.step(DuelTimeline.input(1, 0, 0, 0, 0), 0);
    }
    PracticeDlrTape tape = box.save(5);
    if (tape.first() != 1 || tape.last() != 5) {
      throw new AssertionError("unexpected capture range: " + tape.first() + ".." + tape.last());
    }
    double[] lastFrame = tape.at(4);
    double[] current = box.display();
    if (!Arrays.equals(lastFrame, current)) {
      throw new AssertionError("captured last frame does not match PracticeTimebox.display()");
    }
    byte[] projCopy = tape.projection();
    Arrays.fill(projCopy, (byte) 0);
    if (!Arrays.equals(lastFrame, tape.at(4))) {
      throw new AssertionError("mutating captured projection corrupted at(4)");
    }

    byte[] zeroDlr = new byte[tape.dlr().length];
    byte[] nanProj = frameBytes(Double.NaN, Double.POSITIVE_INFINITY, 1.0, 1.0, -999, -1);
    var dirtyDlr = new PracticeDlrTape(5, 5, zeroDlr, frameBytes(0.0, 0.0, 1.0, 1.0, 100, 100));
    var dirtyProj = new PracticeDlrTape(5, 5, tape.dlr(), nanProj);
    if (!Double.isNaN(dirtyProj.at(0)[0]) || dirtyDlr.dlr().length != zeroDlr.length) {
      throw new AssertionError("compact constructor must preserve semantic validation layering");
    }
  }

  public static void main(String[] args) throws Exception {
    testInvalidConstructionAndBounds();
    testDefensiveCopies();
    testOldestOwnerThreadCheck();
    testCaptureAndPhase18Compatibility();
    System.out.println("L140_FRAME_SYNC_HARDENING_OK");
  }
}
