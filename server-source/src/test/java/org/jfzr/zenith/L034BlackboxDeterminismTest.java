/* 【模块职责】黑匣子确定性与完整性回归测试：验证逐帧摘要抗碰撞、负零归一化、幽灵带不可变与边界校验。
 * 【上游入口与下游输出】独立 main() 测试入口，直接驱动 TimeTravelBlackboxService 并输出 PASS 断言结果。
 * 【线程模型与不变量】纯内存单线程确定性测试，无外部依赖或全局状态污染。
 * 【安全修改指南（供人类与轻量 AI 阅读）】仅验证黑匣子摘要、幽灵带防御拷贝、一致性校验与空值安全契约。
 */

package org.jfzr.zenith;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.jfzr.feature.zenith.TimeTravelBlackboxService;
import org.jfzr.feature.zenith.TimeTravelBlackboxService.GhostTape;
import org.jfzr.feature.zenith.TimeTravelBlackboxService.TickFrame;

public final class L034BlackboxDeterminismTest {
  private static void check(boolean ok, String msg) {
    if (!ok) {
      throw new AssertionError("FAIL: " + msg);
    }
  }

  private static void checkThrowsIae(Runnable action, String msg) {
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      return;
    }
    throw new AssertionError("FAIL: " + msg);
  }

  private static void checkThrowsUoe(Runnable action, String msg) {
    try {
      action.run();
    } catch (UnsupportedOperationException expected) {
      return;
    }
    throw new AssertionError("FAIL: " + msg);
  }

  public static void main(String[] args) {
    testDigestCollisionResistanceAndZeroCanonicalization();
    testMultiRoundIsomorphicReplayDeterminism();
    testDigestEmptyAndNullGuards();
    testGhostTapeImmutability();
    testVerifyTapeConsistencyValidation();
    testClosePracticeNullAndBlankSafety();
    System.out.println("PASS L034BlackboxDeterminismTest");
  }

  private static void testDigestCollisionResistanceAndZeroCanonicalization() {
    TickFrame swapA = new TickFrame(1L, 10.0, 20.0, 1000, 5000, 0x15, 0xABCDL);
    TickFrame swapB = new TickFrame(1L, 20.0, 10.0, 1000, 5000, 0x15, 0xABCDL);
    long digestSwapA = TimeTravelBlackboxService.computeDigest(List.of(swapA));
    long digestSwapB = TimeTravelBlackboxService.computeDigest(List.of(swapB));
    check(digestSwapA != digestSwapB, "Swapped coordinates (10,20) vs (20,10) must not collide");

    TickFrame diagA = new TickFrame(2L, 0.0, 0.0, 1000, 5000, 0x15, 0xABCDL);
    TickFrame diagB = new TickFrame(2L, 9999.5, 9999.5, 1000, 5000, 0x15, 0xABCDL);
    long digestDiagA = TimeTravelBlackboxService.computeDigest(List.of(diagA));
    long digestDiagB = TimeTravelBlackboxService.computeDigest(List.of(diagB));
    check(digestDiagA != digestDiagB, "Diagonal coordinates (0,0) vs (9999.5,9999.5) must not collide");

    TickFrame negZeroX = new TickFrame(3L, -0.0, 1.0, 900, 4000, 7, 12345L);
    TickFrame posZeroX = new TickFrame(3L, +0.0, 1.0, 900, 4000, 7, 12345L);
    check(
        TimeTravelBlackboxService.computeDigest(List.of(negZeroX))
            == TimeTravelBlackboxService.computeDigest(List.of(posZeroX)),
        "(-0.0, 1.0) and (+0.0, 1.0) must produce identical digests");

    TickFrame negZeroZ = new TickFrame(3L, 1.0, -0.0, 900, 4000, 7, 12345L);
    TickFrame posZeroZ = new TickFrame(3L, 1.0, +0.0, 900, 4000, 7, 12345L);
    check(
        TimeTravelBlackboxService.computeDigest(List.of(negZeroZ))
            == TimeTravelBlackboxService.computeDigest(List.of(posZeroZ)),
        "(1.0, -0.0) and (1.0, +0.0) must produce identical digests");
  }

  private static void testMultiRoundIsomorphicReplayDeterminism() {
    List<TickFrame> sequence = new ArrayList<>();
    for (long t = 1; t <= 12; t++) {
      double x = (t % 3 == 0) ? -0.0 : t * 1.25;
      double z = (t % 4 == 0) ? +0.0 : -t * 0.75;
      sequence.add(new TickFrame(t, x, z, 1000 - (int) t, 5000 - (int) (t * 10), (int) t, t * 31L));
    }

    long[] expectedPrefixDigests = new long[sequence.size()];
    for (int i = 0; i < sequence.size(); i++) {
      expectedPrefixDigests[i] = TimeTravelBlackboxService.computeDigest(sequence.subList(0, i + 1));
    }

    for (int round = 0; round < 3; round++) {
      var bb = new TimeTravelBlackboxService(64, 8);
      String sid = "iso-round-" + round;
      for (int i = 0; i < sequence.size(); i++) {
        TickFrame f = sequence.get(i);
        double canonicalX = (f.playerX() == 0.0) ? 0.0 : f.playerX();
        double canonicalZ = (f.playerZ() == 0.0) ? 0.0 : f.playerZ();
        bb.record(sid, new TickFrame(
            f.tick(), canonicalX, canonicalZ, f.playerHp(), f.bossHp(), f.inputWord(), f.stateHash()));
        var replay = bb.openReadOnlyReplay(sid);
        check(replay.digest() == expectedPrefixDigests[i],
            "Round " + round + " frame " + i + " digest must match deterministic prefix digest");
      }
    }
  }

  private static void testDigestEmptyAndNullGuards() {
    long emptyDigest1 = TimeTravelBlackboxService.computeDigest(List.of());
    long emptyDigest2 = TimeTravelBlackboxService.computeDigest(new ArrayList<>());
    check(emptyDigest1 != 0L, "Empty frame list digest must be non-zero");
    check(emptyDigest1 == emptyDigest2, "Empty frame list digest must be stable");

    GhostTape validEmpty = new GhostTape("empty", 0L, 0L, List.of());
    GhostTape badEmpty = new GhostTape("empty-bad", 1L, 1L, List.of());
    check(TimeTravelBlackboxService.verifyTapeConsistency(validEmpty),
        "Empty tape with startTick=0 and endTick=0 must be consistent");
    check(!TimeTravelBlackboxService.verifyTapeConsistency(badEmpty),
        "Empty tape with non-zero ticks must be rejected");

    checkThrowsIae(() -> TimeTravelBlackboxService.computeDigest(null),
        "computeDigest(null) must throw IllegalArgumentException");
    List<TickFrame> withNull = Arrays.asList(new TickFrame(1L, 0.0, 0.0, 10, 10, 0, 0L), null);
    checkThrowsIae(() -> TimeTravelBlackboxService.computeDigest(withNull),
        "computeDigest containing null element must throw IllegalArgumentException");
  }

  private static void testGhostTapeImmutability() {
    List<TickFrame> external = new ArrayList<>();
    external.add(new TickFrame(1L, 1.0, 2.0, 100, 200, 1, 11L));
    external.add(new TickFrame(2L, 3.0, 4.0, 95, 180, 2, 22L));

    GhostTape tape = new GhostTape("s-immut", 1L, 2L, external);
    long digestBefore = TimeTravelBlackboxService.computeDigest(tape.frames());

    external.set(0, new TickFrame(1L, 999.0, 999.0, 1, 1, 9, 99L));
    external.add(new TickFrame(3L, 5.0, 6.0, 90, 160, 3, 33L));

    check(tape.frames().size() == 2, "External list append must not pollute GhostTape");
    check(tape.frames().getFirst().playerX() == 1.0,
        "External list element mutation must not pollute GhostTape");
    check(TimeTravelBlackboxService.computeDigest(tape.frames()) == digestBefore,
        "GhostTape digest must remain unchanged after external list mutation");
    checkThrowsUoe(
        () -> tape.frames().add(new TickFrame(3L, 5.0, 6.0, 90, 160, 3, 33L)),
        "GhostTape.frames() must be unmodifiable");
  }

  private static void testVerifyTapeConsistencyValidation() {
    TickFrame validFirst = new TickFrame(1L, -5.5, 12.25, 0, 0, 0, 1L);
    TickFrame validSecond = new TickFrame(2L, 0.0, -0.0, 100, 50, 3, 2L);
    check(TimeTravelBlackboxService.verifyTapeConsistency(
        new GhostTape("ok", 1L, 2L, List.of(validFirst, validSecond))),
        "Valid tape with 0 HP and negative finite coords must pass");

    // First-frame invalid cases
    check(!TimeTravelBlackboxService.verifyTapeConsistency(new GhostTape("nan-first-x", 1L, 1L,
        List.of(new TickFrame(1L, Double.NaN, 0.0, 10, 10, 0, 0L)))),
        "NaN playerX in first frame must be rejected");
    check(!TimeTravelBlackboxService.verifyTapeConsistency(new GhostTape("inf-first-z", 1L, 1L,
        List.of(new TickFrame(1L, 0.0, Double.POSITIVE_INFINITY, 10, 10, 0, 0L)))),
        "Infinity playerZ in first frame must be rejected");
    check(!TimeTravelBlackboxService.verifyTapeConsistency(new GhostTape("neg-first-hp", 1L, 1L,
        List.of(new TickFrame(1L, 0.0, 0.0, -1, 10, 0, 0L)))),
        "Negative playerHp in first frame must be rejected");
    check(!TimeTravelBlackboxService.verifyTapeConsistency(new GhostTape("neg-first-boss", 1L, 1L,
        List.of(new TickFrame(1L, 0.0, 0.0, 10, -5, 0, 0L)))),
        "Negative bossHp in first frame must be rejected");

    // Subsequent-frame invalid cases
    check(!TimeTravelBlackboxService.verifyTapeConsistency(new GhostTape("nan-second", 1L, 2L,
        List.of(validFirst, new TickFrame(2L, Double.NEGATIVE_INFINITY, 0.0, 10, 10, 0, 0L)))),
        "Negative infinity playerX in subsequent frame must be rejected");
    check(!TimeTravelBlackboxService.verifyTapeConsistency(new GhostTape("neg-second-hp", 1L, 2L,
        List.of(validFirst, new TickFrame(2L, 1.0, 2.0, 10, -1, 0, 0L)))),
        "Negative bossHp in subsequent frame must be rejected");

    // Null tape, null frames, null element
    check(!TimeTravelBlackboxService.verifyTapeConsistency(null),
        "Null GhostTape must return false");
    check(!TimeTravelBlackboxService.verifyTapeConsistency(new GhostTape("null-list", 0L, 0L, null)),
        "GhostTape with null frames list must return false");
    check(!TimeTravelBlackboxService.verifyTapeConsistency(new GhostTape("null-elem", 1L, 2L,
        Arrays.asList(validFirst, null))),
        "GhostTape containing null element must return false");
  }

  private static void testClosePracticeNullAndBlankSafety() {
    var bb = new TimeTravelBlackboxService(32, 4);
    check(!bb.closePractice(null), "closePractice(null) must safely return false");
    check(!bb.closePractice(""), "closePractice(\"\") must safely return false");
    check(!bb.closePractice("   "), "closePractice(blank) must safely return false");

    bb.record("practice-1", new TickFrame(1L, 0.0, 0.0, 100, 100, 0, 1L));
    check(bb.closePractice("practice-1"), "closePractice on existing session must return true");
    check(!bb.closePractice("practice-1"), "Second closePractice on same session must return false");
  }
}
