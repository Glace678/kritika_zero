/* 【模块职责】验证 StageObservation 环形缓冲回绕清零、零号实体拦截、去重与槽位越界校验。
 * 【上游入口与下游输出】独立运行无资产回归测试，输出通过日志；不依赖数据库、网络或房间线程。
 * 【线程模型与不变量】纯内存单线程测试；600 帧回绕不残留旧敌人数或生命值，零号不截断实体，越界槽位抛 IndexOutOfBoundsException。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改动 StageObservation 时同步运行本测试与 server-source/test.py。
 */

package org.jfzr.hardening;

import java.util.List;
import org.jfzr.world.stage.StageObservation;

public final class L143ObservationRingTest {
  private L143ObservationRingTest() {}

  public static void main(String[] args) {
    verifyWrapAroundResetsTotalsAndVitals();
    verifyZeroIdIgnoredWithoutTruncatingActors();
    verifyDuplicateAndUnsignedOrder();
    verifySlotBoundsThrowAndDoNotCorruptAdjacentFrames();
    System.out.println("l143_observation_ring: all checks passed");
  }

  private static void verifyWrapAroundResetsTotalsAndVitals() {
    var obs = new StageObservation();
    StageObservation.Row first = obs.next(100L);
    first.total(7);
    first.select(42);
    first.values(0, 1000.0, 500.0, 25.0);

    for (int i = 1; i < StageObservation.CAPACITY; i++) {
      StageObservation.Row row = obs.next(100L + i);
      row.total(3);
    }

    // Wrap around to physical index 0 without calling total() or values()
    StageObservation.Row wrapped = obs.next(100L + StageObservation.CAPACITY);
    wrapped.select(99);

    List<StageObservation.Frame> frames = obs.read();
    assertEquals(StageObservation.CAPACITY, frames.size(), "ring buffer frame count");
    StageObservation.Frame latest = frames.getLast();
    assertEquals(StageObservation.CAPACITY + 1L, latest.frame(), "wrapped logical frame");
    assertEquals(0, latest.enemyCount(), "wrapped frame total must reset to 0");
    assertEquals(1, latest.actors().size(), "wrapped frame actor count");
    StageObservation.Actor actor = latest.actors().getFirst();
    assertEquals(99, actor.serial(), "wrapped frame actor serial");
    assertEquals(0.0, actor.maximumHp(), "wrapped frame maxHp must reset to 0.0");
    assertEquals(0.0, actor.currentHp(), "wrapped frame hp must reset to 0.0");
    assertEquals(0.0, actor.observedGauge(), "wrapped frame gauge must reset to 0.0");
  }

  private static void verifyZeroIdIgnoredWithoutTruncatingActors() {
    var obs = new StageObservation();
    StageObservation.Row row = obs.next(200L);
    row.select(0);
    row.select(20);
    row.select(10);
    row.select(0);
    row.values(0, 100.0, 80.0, 1.0);
    row.values(1, 200.0, 150.0, 2.0);

    StageObservation.Frame frame = obs.read().getFirst();
    assertEquals(2, frame.actors().size(), "select(0) must not truncate actors");
    assertEquals(10, frame.actors().get(0).serial(), "first actor serial");
    assertEquals(20, frame.actors().get(1).serial(), "second actor serial");
  }

  private static void verifyDuplicateAndUnsignedOrder() {
    var obs = new StageObservation();
    StageObservation.Row row = obs.next(300L);
    row.select(-1);
    row.select(10);
    row.select(10);
    row.select(-2);
    row.select(Integer.MIN_VALUE);
    row.select(-1);

    // Unsigned order: 10 < Integer.MIN_VALUE (0x80000000) < -2 (0xFFFFFFFE) < -1 (0xFFFFFFFF)
    assertEquals(10, row.serial(0), "slot 0 unsigned smallest");
    assertEquals(Integer.MIN_VALUE, row.serial(1), "slot 1 Integer.MIN_VALUE");
    assertEquals(-2, row.serial(2), "slot 2 -2");
    assertEquals(-1, row.serial(3), "slot 3 -1");

    StageObservation.Frame frame = obs.read().getFirst();
    assertEquals(4, frame.actors().size(), "all 4 distinct actors preserved");
    assertEquals(10, frame.actors().get(0).serial(), "frame actor 0");
    assertEquals(Integer.MIN_VALUE, frame.actors().get(1).serial(), "frame actor 1");
    assertEquals(-2, frame.actors().get(2).serial(), "frame actor 2");
    assertEquals(-1, frame.actors().get(3).serial(), "frame actor 3");
  }

  private static void verifySlotBoundsThrowAndDoNotCorruptAdjacentFrames() {
    var obs = new StageObservation();
    StageObservation.Row frame0 = obs.next(400L);
    frame0.select(11);
    frame0.values(0, 110.0, 55.0, 5.0);

    StageObservation.Row frame1 = obs.next(401L);
    frame1.select(22);
    frame1.values(0, 220.0, 110.0, 10.0);

    expectIndexOutOfBounds("serial(-1)", () -> frame1.serial(-1));
    expectIndexOutOfBounds("serial(SLOTS)", () -> frame1.serial(StageObservation.SLOTS));
    expectIndexOutOfBounds("serial(SLOTS + 1)", () -> frame1.serial(StageObservation.SLOTS + 1));
    expectIndexOutOfBounds("values(-1)", () -> frame1.values(-1, 9.0, 9.0, 9.0));
    expectIndexOutOfBounds(
        "values(SLOTS)", () -> frame1.values(StageObservation.SLOTS, 9.0, 9.0, 9.0));
    expectIndexOutOfBounds(
        "values(SLOTS + 1)", () -> frame1.values(StageObservation.SLOTS + 1, 9.0, 9.0, 9.0));

    List<StageObservation.Frame> frames = obs.read();
    assertEquals(2, frames.size(), "two frames recorded");
    assertEquals(11, frames.get(0).actors().getFirst().serial(), "frame 0 serial intact");
    assertEquals(110.0, frames.get(0).actors().getFirst().maximumHp(), "frame 0 maxHp intact");
    assertEquals(22, frames.get(1).actors().getFirst().serial(), "frame 1 serial intact");
    assertEquals(220.0, frames.get(1).actors().getFirst().maximumHp(), "frame 1 maxHp intact");
  }

  private static void expectIndexOutOfBounds(String label, Runnable action) {
    try {
      action.run();
    } catch (IndexOutOfBoundsException expected) {
      return;
    }
    throw new AssertionError(label + " did not throw IndexOutOfBoundsException");
  }

  private static void assertEquals(long expected, long actual, String message) {
    if (expected != actual) {
      throw new AssertionError(message + ": expected=" + expected + " actual=" + actual);
    }
  }

  private static void assertEquals(double expected, double actual, String message) {
    if (Double.compare(expected, actual) != 0) {
      throw new AssertionError(message + ": expected=" + expected + " actual=" + actual);
    }
  }
}
