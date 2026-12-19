/*
 * 【模块职责】用独立高精度前向生存概率和无保底对照验证后向 PRD 求根及十五级连败分布。
 * 【上游入口与下游输出】由 zenith_ledger_verify.py 指定冷进程种子和空目录，输出逐组参数、逐级连败次数与摘要。
 * 【线程模型与不变量】单线程独立随机流，保底分布与相同综合概率的几何分布分别采样；不访问存档。
 * 【安全修改指南（供人类与轻量 AI 阅读）】保持 10,000 组求根与 100,000 条完整升级序列，不能把模拟说成实服。
 */
package org.jfzr.economy.zenith;

import java.io.BufferedWriter;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.math.BigDecimal;
import java.math.MathContext;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;
import java.util.Locale;
import java.util.SplittableRandom;
import java.util.zip.GZIPOutputStream;

public final class ZenithPrdOracle {
  private static final MathContext MC = new MathContext(52);
  private static final int SOLVES = 10000;
  private static final int PATHS = 100000;
  private static final int LEVELS = 15;

  private ZenithPrdOracle() {}

  public static void main(String[] args) throws Exception {
    long seed = Long.parseLong(args[0]);
    var output = Path.of(args[1]);
    var random = new SplittableRandom(seed);
    int rejected = rejectInvalid();
    boolean compressed = args.length == 3 && "--gzip-chains".equals(args[2]);
    try (var targets = rootOutput(output, compressed); var paths = chainOutput(output, compressed)) {
      double[] residuals = roots(random.split(), targets);
      int[] quantile = chains(random.split(), paths);
      double reduction = 1 - (double) quantile[0] / quantile[1];
      require(reduction >= .60, "P99 reduction");
      System.out.printf(Locale.ROOT,
          "{\"seed\":%d,\"pid\":%d,\"solves\":%d,\"maxBinary\":%.17g,\"maxDecimal\":%.17g,"
              + "\"rejected\":%d,\"paths\":%d,\"p99Prd\":%d,\"p99Geometric\":%d,\"reduction\":%.17g}%n",
          seed, ProcessHandle.current().pid(), SOLVES, residuals[0], residuals[1], rejected,
          PATHS, quantile[0], quantile[1], reduction);
    }
  }

  private static BufferedWriter rootOutput(Path output, boolean compressed) throws Exception {
    if (compressed) {
      return new BufferedWriter(Writer.nullWriter());
    }
    return file(output, "roots.csv");
  }

  private static BufferedWriter chainOutput(Path output, boolean compressed) throws Exception {
    if (!compressed) {
      return file(output, "chains.csv");
    }
    var raw = Files.newOutputStream(output.resolve("chains.csv.gz"), StandardOpenOption.CREATE_NEW);
    return new BufferedWriter(new OutputStreamWriter(new GZIPOutputStream(raw), StandardCharsets.UTF_8));
  }

  private static BufferedWriter file(Path output, String name) throws Exception {
    return Files.newBufferedWriter(output.resolve(name), StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW);
  }

  private static void require(boolean value, String message) {
    if (!value) {
      throw new AssertionError(message);
    }
  }

  private static int rejectInvalid() {
    int count = 0;
    for (int cap = 1; cap <= 100; cap++) {
      reject(Math.nextDown(1.0 / cap), cap);
      count++;
    }
    double[] invalid = {0, -1, 1.01, Double.NaN, Double.NEGATIVE_INFINITY, Double.POSITIVE_INFINITY};
    for (double target : invalid) {
      reject(target, 3);
      count++;
    }
    reject(.95, 0);
    reject(.95, -1);
    return count + 2;
  }

  private static void reject(double probability, int cap) {
    try {
      EnhancementPrd.solve(probability, cap);
      throw new AssertionError("accepted impossible target");
    } catch (IllegalArgumentException expected) {
      require(expected.getMessage().contains("Infeasible"), "unexpected rejection");
    }
  }

  // 与生产版后向递推独立：逐项累加 P(T > k)，直接使用二进制输入精确对应的十进制值。
  private static double oracle(double probability, double slope, int cap) {
    BigDecimal constant = new BigDecimal(slope);
    BigDecimal mean = BigDecimal.ONE;
    BigDecimal surviving = BigDecimal.ONE;
    for (int step = 1; step < cap; step++) {
      BigDecimal chance = constant.multiply(BigDecimal.valueOf(step));
      if (chance.compareTo(BigDecimal.ONE) >= 0) {
        break;
      }
      surviving = surviving.multiply(BigDecimal.ONE.subtract(chance), MC);
      mean = mean.add(surviving, MC);
    }
    return mean.subtract(BigDecimal.ONE.divide(new BigDecimal(probability), MC)).abs().doubleValue();
  }

  private static double[] roots(SplittableRandom chooser, BufferedWriter output) throws Exception {
    output.write("seed,cap,probability,slope,binary,decimal,nanos\n");
    double binaryMax = 0;
    double decimalMax = 0;
    for (int index = 0; index < SOLVES; index++) {
      long seed = chooser.nextLong();
      SplittableRandom random = new SplittableRandom(seed);
      int cap = random.nextInt(2, 49);
      double target = probability(random, cap, index);
      long begin = System.nanoTime();
      double slope = EnhancementPrd.solve(target, cap);
      long elapsed = System.nanoTime() - begin;
      var result = EnhancementPrd.evaluate(slope, cap);
      double error = Math.abs(result.expectation() - 1.0 / target);
      double reference = oracle(target, slope, cap);
      require(error < 1e-14 && reference < 1e-14 && result.derivative() <= 0, "root " + seed);
      require(slope >= 0 && slope <= 1 && Double.isFinite(result.derivative()), "nonfinite");
      binaryMax = Math.max(binaryMax, error);
      decimalMax = Math.max(decimalMax, reference);
      output.write(seed + "," + cap + "," + target + "," + slope + "," + error + "," + reference
          + "," + elapsed + "\n");
    }
    return new double[]{binaryMax, decimalMax};
  }

  private static double probability(SplittableRandom random, int cap, int index) {
    double minimum = 1.0 / cap;
    if (Math.fma(minimum, cap, -1.0) < 0.0) {
      minimum = Math.nextUp(minimum);
    }
    return switch (index % 10) {
      case 0 -> minimum;
      case 1 -> Math.nextUp(minimum);
      case 2 -> 1;
      case 3 -> Math.nextDown(1.0);
      case 4, 5 -> 1.0 / random.nextDouble(1.0, cap);
      default -> random.nextDouble(minimum, 1.0);
    };
  }

  private static int[] chains(SplittableRandom chooser, BufferedWriter output) throws Exception {
    output.write("seed,max_prd,max_geometric");
    for (int level = 1; level <= LEVELS; level++) {
      output.write(",prd_" + level + ",geometric_" + level);
    }
    output.write("\n");
    int[] prd = new int[PATHS];
    int[] plain = new int[PATHS];
    for (int index = 0; index < PATHS; index++) {
      long seed = chooser.nextLong();
      SplittableRandom control = new SplittableRandom(seed);
      SplittableRandom random = control.split();
      StringBuilder trace = new StringBuilder();
      for (int level = 0; level < LEVELS; level++) {
        var profile = EnhancementPrd.profile(level);
        int losses = sample(random, profile);
        int baseline = geometric(control, profile.target());
        prd[index] = Math.max(prd[index], losses);
        plain[index] = Math.max(plain[index], baseline);
        trace.append(',').append(losses).append(',').append(baseline);
      }
      output.write(seed + "," + prd[index] + "," + plain[index] + trace + "\n");
    }
    Arrays.sort(prd);
    Arrays.sort(plain);
    int rank = (int) Math.ceil(PATHS * .99) - 1;
    return new int[]{prd[rank], plain[rank]};
  }

  private static int sample(SplittableRandom random, EnhancementPrd.Profile profile) {
    for (int misses = 0; misses < profile.cap(); misses++) {
      double chance = profile.chance(misses);
      require(chance >= 0 && chance <= 1, "invalid probability");
      if (random.nextDouble() < chance) {
        return misses;
      }
    }
    throw new AssertionError("missed hard pity");
  }

  private static int geometric(SplittableRandom random, double target) {
    int misses = 0;
    while (random.nextDouble() >= target) {
      misses++;
    }
    return misses;
  }
}
