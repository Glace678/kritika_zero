/*
 * 【模块职责】以原生产强化求根器生成 EO-14 独立进程中的原始求根样本。
 * 【上游入口与下游输出】冷编回执指定服务器 JAR；固定向量产生带 PID 和查询时长的 TSV。
 * 【线程模型与不变量】单进程仅运行确定性用例，不读取游戏数据库或改动强化配置。
 * 【安全修改指南（供人类与轻量 AI 阅读）】扩展测试需同步高精度复算器，不能用打印结果替代求根。
 */
/* Independent capture driver. Production computes roots; the verifier recomputes survival. */
import org.jfzr.economy.zenith.EnhancementPrd;

public final class ZenithPrdRoots {
  public static void main(String[] args) {
    long seed = Long.parseLong(args[0]);
    System.out.printf("eo14 %d %d%n", ProcessHandle.current().pid(), seed);
    for (int level = 0; level < 15; level++) {
      var profile = EnhancementPrd.profile(level);
      row(profile.cap(), profile.target());
    }
    for (int index = 0; index < 10000; index++) {
      long offset = (seed * 65537 + index * 31337) & 0xfffff;
      int cap = 2 + (int) (offset % 47);
      double minimum = 1.0 / cap;
      if (Math.fma(minimum, cap, -1.0) < 0.0) {
        minimum = Math.nextUp(minimum);
      }
      double p = target(index, minimum, offset);
      row(cap, p);
    }
    for (int cap : new int[] {200, 1000, 2048, 10000}) {
      double minimum = 1.0 / cap;
      if (Math.fma(minimum, cap, -1.0) < 0.0) {
        minimum = Math.nextUp(minimum);
      }
      row(cap, minimum);
      row(cap, Math.nextUp(minimum));
      row(cap, Math.nextDown(minimum));
    }
    row(10000, .00013);
    row(1000, 0.);
    row(1, 1.);
  }

  private static double target(int index, double minimum, long offset) {
    return switch (index % 5) {
      case 0 -> minimum;
      case 1 -> Math.nextUp(minimum);
      case 2 -> Math.nextDown(minimum);
      case 3 -> Math.nextDown(1.);
      default -> minimum + (1. - minimum) * (offset / 0x1p20);
    };
  }

  private static void row(int cap, double p) {
    long start = System.nanoTime();
    String slope;
    try {
      slope = Double.toHexString(EnhancementPrd.solve(p, cap));
    } catch (IllegalArgumentException error) {
      slope = "impossible";
    } catch (ArithmeticException error) {
      slope = "uncertifiable";
    }
    System.out.printf("%d %s %s %d%n", cap, Double.toHexString(p), slope, System.nanoTime() - start);
  }
}
