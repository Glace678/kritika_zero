// 【模块职责】将三档村庄位置网格与独立逐对距离判断对照，核对全体槽回收、迟滞、合流和静默。
// 【上游入口与下游输出】确定性移动轨迹与受控时钟，报告真实漏发、误发、周期错误和单线程分配。
// 【线程模型与不变量】纯内存顺序对照；不把算法台架算成客户端、网络、数据库或多用户端到端验收。
// 【安全修改指南（供人类与轻量 AI 阅读）】不可删去高密度对照、边缘回访、跨扇区和浮点无效值测试。
package org.jfzr.net.aoi;

import java.lang.management.ManagementFactory;
import java.util.Arrays;
import java.util.SplittableRandom;

public final class TieredGridTest {
  private static final int POPULATION = 84;
  private static final int STEPS = 420;
  private static final double[] RADIUS = {0., 0., 90., 45., 18.};
  private static final int[] INTERVAL = {0, 0, 12, 3, 1};

  private static void require(boolean valid, String message) {
    if (!valid) {
      throw new AssertionError(message);
    }
  }

  private static void verifyBands() {
    for (byte close = 4; close >= 2; close--) {
      byte outside = (byte) (close - 1);
      double nominal = RADIUS[close];
      double inward = nominal - 2.5;
      double outward = nominal + 2.5;
      require(TieredInterestGrid.band(nominal * nominal, (byte) 0) == close, "join on boundary");
      require(TieredInterestGrid.band(outward * outward, close) == close, "outward equality");
      require(TieredInterestGrid.band(Math.nextUp(outward * outward), close) == outside, "outward step");
      require(TieredInterestGrid.band(inward * inward, outside) == close, "inward equality");
      require(TieredInterestGrid.band(Math.nextUp(inward * inward), outside) == outside, "inward step");
    }
  }

  private static void verifyRate(double gap, int expected) {
    var grid = new TieredInterestGrid(3);
    int[] out = new int[3];
    grid.place(0, "Town", "Court", -0.5, -1);
    grid.place(1, "Town", "Court", gap - .5, -1);
    require(grid.introduce(0, 1, 0), "audience");
    int count = 0;
    for (int i = 1; i <= 120; i++) {
      grid.place(1, "Town", "Court", gap - .5, -1. + (i & 1) * .01);
      count += grid.drain(0, i, out);
      require(grid.drain(0, i, out) == 0, "same sample was duplicated");
      require(grid.drain(1, i, out) == 0, "forward visibility was mirrored");
    }
    require(count == expected, "wrong cadence");
  }

  private static void verifyBoundary() {
    var grid = new TieredInterestGrid(3);
    int[] out = new int[3];
    grid.place(0, "Town", "West", 0, -24);
    grid.place(1, "Town", "West", -17., -24);
    grid.place(2, "Town", "East", -17., -24);
    require(!grid.introduce(0, 2, 0), "cross-sector");
    require(!grid.introduce(0, 0, 0), "self");
    require(grid.introduce(0, 1, 0), "introduction");
    grid.place(1, "Town", "West", -4600, -24);
    require(grid.drain(0, 13, out) == 0, "jumped out");
    grid.place(1, "Town", "West", 89., -24);
    require(grid.drain(0, 30, out) == 0, "awake inside dead band");
    grid.place(1, "Town", "West", -87.5, -24);
    require(grid.drain(0, 31, out) == 1 && out[0] == 1, "missed reentry");
    grid.place(1, "Town", "West", -87., -24);
    require(grid.drain(0, 32, out) == 0 && grid.deferred(0), "last movement discarded");
    require(grid.drain(0, 43, out) == 1 && !grid.deferred(0), "tail never delivered");
    grid.place(1, "Town", "West", Double.NaN, -24);
    require(!grid.watching(0) && !grid.follows(0, 1), "invalid slot retained");
    grid.place(1, "Town", "West", 0, 0);
    require(grid.drain(0, 460, out) == 0, "slot retained a previous audience");
  }

  private static int step(double distance, int old) {
    for (int level = 4; level >= 2; level--) {
      double boundary = RADIUS[level];
      if (old != 0) {
        boundary += old >= level ? 2.5 : -2.5;
      }
      if (distance <= boundary) {
        return level;
      }
    }
    return 1;
  }

  private static final class Trial {
    final SplittableRandom random = new SplittableRandom(7342);
    final TieredInterestGrid grid = new TieredInterestGrid(POPULATION);
    final int[] out = new int[POPULATION];
    final boolean[] sent = new boolean[POPULATION];
    final double[] x = new double[POPULATION];
    final double[] z = new double[POPULATION];
    final int[][] levels = new int[POPULATION][POPULATION];
    final int[][] published = new int[POPULATION][POPULATION];

    void move(int tick) {
      for (int id = 0; id < POPULATION; id++) {
        if (tick % 35 == 0 && id % 3 == 0 || tick == 0) {
          x[id] = random.nextDouble(-151., 152.);
          z[id] = random.nextDouble(-88., 86.);
        } else {
          x[id] += random.nextDouble(-7., 7.);
          z[id] += random.nextDouble(-9., 9.);
        }
        grid.place(id, "Town", "West", x[id], z[id]);
      }
    }

    void verify(int tick, int viewer) {
      Arrays.fill(sent, false);
      int count = grid.drain(viewer, tick, out);
      for (int i = 0; i < count; i++) {
        require(!sent[out[i]] && out[i] != viewer, "duplicate or reflected peer");
        sent[out[i]] = true;
      }
      for (int other = 0; other < POPULATION; other++) {
        if (other != viewer) {
          compare(tick, viewer, other);
        }
      }
    }

    void compare(int tick, int viewer, int other) {
      double distance = Math.hypot(x[viewer] - x[other], z[viewer] - z[other]);
      int next = step(distance, levels[viewer][other]);
      levels[viewer][other] = next;
      if (tick == 0) {
        require(grid.introduce(viewer, other, 0), "missing admission");
        return;
      }
      boolean due = next >= 2 && tick - published[viewer][other] >= INTERVAL[next];
      require(due == sent[other], "brute-force observer mismatch");
      if (due) {
        published[viewer][other] = tick;
      }
    }

    void run() {
      for (int tick = 0; tick <= STEPS; tick++) {
        move(tick);
        for (int viewer = 0; viewer < POPULATION; viewer++) {
          verify(tick, viewer);
        }
      }
    }
  }

  private static long allocation() {
    var grid = new TieredInterestGrid(4);
    int[] out = new int[4];
    grid.place(0, "Town", "West", -1., 0.);
    grid.place(1, "Town", "West", -2., 0.);
    grid.introduce(0, 1, 0);
    var bean = ManagementFactory.getPlatformMXBean(com.sun.management.ThreadMXBean.class);
    require(bean != null && bean.isThreadAllocatedMemoryEnabled(), "allocation counters unavailable");
    long id = Thread.currentThread().threadId();
    long before = 0;
    for (int i = 1; i <= 60000; i++) {
      if (i == 30001) {
        before = bean.getThreadAllocatedBytes(id);
      }
      grid.place(1, "Town", "West", (i % 21) - 10., 0.);
      require(grid.drain(0, i, out) == 1 && out[0] == 1, "steady-state movement lost");
    }
    return bean.getThreadAllocatedBytes(id) - before;
  }

  public static void main(String[] args) {
    verifyBands();
    verifyRate(17., 120);
    verifyRate(24., 40);
    verifyRate(83., 10);
    verifyRate(94., 0);
    verifyBoundary();
    new Trial().run();
    long bytes = allocation();
    System.out.println("pairs=" + POPULATION * (POPULATION - 1) * STEPS + " allocated=" + bytes);
    require(bytes == 0, "core grid allocated memory");
  }
}
