// 【模块职责】独立按预先公布的起始种子重放强化抽样，逐笔比对真实隔离服务记录。
// 【上游入口与下游输出】接收批次号起点、终点，从标准输入按顺序读整批的档位和尝试记录，输出核算摘要。
// 【线程模型与不变量】单线程、无文件写入。每人一条连续链，一笔只能前进一级或累积一次失败。
// 【安全修改指南（供人类与轻量 AI 阅读）】先核实实验版本、档位顺序和取整规则，不能用结果反推或挑换种子。
package org.jfzr.economy.zenith;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.SplittableRandom;

public final class ZenithForgeTranscript {
  private static final long INITIAL_SEED = 16_366_210L;
  private static final int FIRST_OWNER = 1000;
  private static final int OWNERS = 1000;
  private static final int RANKS = 15;
  private static final int STATES = 19;
  private static final int STONES = 99;
  private static final int BUDGET = 1_000_000;
  private static final int BATCHES = 100;

  private record Profile(double rate, int fee, int cap) {
    boolean succeeds(double draw) {
      return draw < rate;
    }
  }

  private static final class Batch {
    private final BufferedReader source;
    private final Profile[][] profiles = new Profile[RANKS][STATES];
    private long spend;
    private int attempts;
    private int maximumCost;
    private int maximumRun;
    private int maximumStones;
    private int chain;

    Batch(BufferedReader source) throws IOException {
      this.source = source;
      for (int level = 0; level < RANKS; level++) {
        for (int misses = 0; misses < STATES; misses++) {
          profiles[level][misses] = readProfile(level, misses);
        }
      }
    }

    private Profile readProfile(int rank, int failures) throws IOException {
      String[] row = fields(9);
      require(integer(row[0]) == rank && integer(row[1]) == failures, "profile order");
      double rate = Double.parseDouble(row[2]);
      int cap = integer(row[8]);
      int fee = integer(row[6]);
      require(rate > 0.0 && rate <= 1.0 && cap > 0 && cap < STATES && fee > 0, "profile domain");
      require((failures + 1 >= cap) == (rate == 1.0), "profile cap");
      return new Profile(rate, fee, cap);
    }

    private String[] fields(int size) throws IOException {
      String line = source.readLine();
      require(line != null && line.length() < 512, "missing or lengthy record");
      String[] row = line.split("\t", -1);
      require(row.length == size, "field count");
      return row;
    }

    void run(int batch) throws IOException {
      var generator = new SplittableRandom(INITIAL_SEED + batch);
      for (int i = 0; i < OWNERS; i++) {
        replay(FIRST_OWNER + i, new SplittableRandom(generator.nextLong()));
      }
      require(chain == OWNERS, "incomplete batch");
      System.out.println(batch + "\t" + chain + "\t" + attempts + "\t" + spend + "\t"
          + maximumCost + "\t" + maximumRun + "\t" + maximumStones);
    }

    private void replay(int owner, SplittableRandom stream) throws IOException {
      int level = 0;
      int losses = 0;
      int money = BUDGET;
      int stones = STONES;
      while (level < RANKS) {
        String[] row = fields(8);
        require(integer(row[0]) == owner, "owner mismatch");
        require(integer(row[1]) == level && integer(row[2]) == losses, "old state mismatch");
        Profile profile = profiles[level][losses];
        require(losses < profile.cap() && stones > 1, "unexpected limit");
        double draw = stream.nextDouble();
        require(Double.toString(draw).equals(row[3]), "unexpected draw for published seed");
        if (profile.succeeds(draw)) {
          level++;
          losses = 0;
        } else {
          losses++;
        }
        money = Math.subtractExact(money, profile.fee());
        stones--;
        attempts++;
        maximumRun = Math.max(maximumRun, losses);
        require(integer(row[4]) == level && integer(row[5]) == losses, "new state mismatch");
        require(integer(row[6]) == money && integer(row[7]) == stones, "remaining budget mismatch");
      }
      require(money >= 0 && losses == 0, "terminal state mismatch");
      chain++;
      maximumStones = Math.max(maximumStones, STONES - stones);
      maximumCost = Math.max(maximumCost, BUDGET - money);
      spend = Math.addExact(spend, BUDGET - money);
    }
  }

  private static int integer(String number) {
    return Integer.parseInt(number);
  }

  private static void require(boolean ok, String reason) {
    if (!ok) {
      throw new IllegalArgumentException(reason);
    }
  }

  public static void main(String[] args) throws IOException {
    require(args.length == 2, "expected start and end");
    int start = integer(args[0]);
    int end = integer(args[1]);
    require(0 <= start && start < end && end <= BATCHES, "batch range");
    try (var source = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.US_ASCII))) {
      for (int batch = start; batch < end; batch++) {
        new Batch(source).run(batch);
      }
      require(source.readLine() == null, "extra row");
    }
  }
}
