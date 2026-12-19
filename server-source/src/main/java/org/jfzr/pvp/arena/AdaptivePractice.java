/*
 * 【模块职责】本机显式开启的 Fisher 陪练；预告在发出真实练习招式之前同步发布。
 * 【上游入口与下游输出】标准输入逐回合 48 个操作字，标准输出先发布警告再返回逐帧核验。
 * 【线程模型与不变量】前一回合实际发起的闪避才能改变下一预告；不接服务端、原版活动或存档。
 * 【安全修改指南】先写出预警并等至少 400ms 单调时钟，不承诺屏幕延迟、实战安全区或胜率。
 */
package org.jfzr.pvp.arena;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.Scanner;
import java.util.SplittableRandom;
import java.util.concurrent.locks.LockSupport;

public final class AdaptivePractice {
  private static final int ROUND = 48;
  private static final int WARNING = 24;
  private static final long WARNING_NS = 400_000_000L;
  private static final int DUEL_HEADER = 48;
  private static final int ACTOR = 128;
  private static final int STATE = 56;
  private static final int COUNTS = Integer.BYTES + Long.BYTES;
  private static final int[] LANES = {-1, 0, 1};
  private final DuelTimeline duel = new DuelTimeline(101, 102);
  private final FisherPolicy strategy = new FisherPolicy();
  private final SplittableRandom random;
  private final ByteBuffer frame = ByteBuffer.allocate(DuelTimeline.BYTES).order(ByteOrder.LITTLE_ENDIAN);
  private long tick;

  private AdaptivePractice(long seed) {
    random = new SplittableRandom(seed);
  }

  private int choice(double[] weights) {
    double draw = random.nextDouble();
    for (int index = 0; index < weights.length - 1; index++) {
      draw -= weights[index];
      if (draw < 0) {
        return index;
      }
    }
    return weights.length - 1;
  }

  private static int field(ByteBuffer raw, int seat, int index) {
    return raw.getInt(DUEL_HEADER + seat * ACTOR + STATE + 4 * index);
  }

  private int count(int index) {
    return frame.getInt(COUNTS + Integer.BYTES * index);
  }

  private void play(Scanner source) {
    double[] weights = strategy.current();
    int chosen = choice(weights);
    System.out.printf("WARN %d %d %d %s%n", tick, tick + WARNING, LANES[chosen], Arrays.toString(weights));
    System.out.flush();
    int observed = drill(source, chosen, System.nanoTime());
    if (observed >= 0) {
      report(strategy.observe(observed), observed);
    } else {
      System.out.println("NO_OBSERVATION " + FisherPolicy.entropy(strategy.current()));
    }
  }

  private int drill(Scanner player, int choice, long notified) {
    int dodge = -1;
    int lastDash = field(frame, 0, DuelFrame.DASH);
    for (int step = 1; step <= ROUND; step++) {
      int user = player.nextInt();
      int request = bossWord(step, choice);
      long warned = request == 0 ? 0 : await(notified);
      if (!duel.advance(user, request) || duel.snapshot(frame.array(), 0) != DuelTimeline.BYTES) {
        throw new IllegalArgumentException("Invalid local practice input");
      }
      tick++;
      int dash = field(frame, 0, DuelFrame.DASH);
      if (dash > 0 && lastDash == 0 && ((user >>> 4) & DuelTimeline.DODGE) != 0) {
        dodge = lane(user);
      }
      lastDash = dash;
      System.out.printf("FRAME %d %d %d %d %d %d %d %d %d%n", tick, user, request,
          field(frame, 1, DuelFrame.WORD), count(DuelFrame.CASTS), warned,
          count(DuelFrame.SCORES), count(DuelFrame.EVADES), duel.health(101));
    }
    return dodge;
  }

  private static long await(long notified) {
    long elapsed = System.nanoTime() - notified;
    while (elapsed < WARNING_NS) {
      LockSupport.parkNanos(WARNING_NS - elapsed);
      if (Thread.currentThread().isInterrupted()) {
        throw new IllegalStateException("Practice interrupted before warned move");
      }
      elapsed = System.nanoTime() - notified;
    }
    return elapsed;
  }

  private static int bossWord(int step, int choice) {
    if (step != WARNING) {
      return 0;
    }
    return DuelTimeline.input(0, LANES[choice], DuelTimeline.SKILL, 0, 0);
  }

  private static int lane(int word) {
    return switch ((word >>> 2) & 3) {
      case 2 -> 0;
      case 1 -> 2;
      default -> 1;
    };
  }

  private static void report(FisherPolicy.Update record, int observed) {
    System.out.printf("UPDATE %d %s %s %s %s %s %s %s%n", observed, Arrays.toString(record.before()),
        Arrays.deepToString(record.fisher()), Arrays.toString(record.gradient()),
        Arrays.toString(record.delta()), record.mix(), Arrays.toString(record.after()), record.entropy());
  }

  static void run(String seed, String repeat) {
    int rounds = Integer.parseInt(repeat);
    if (rounds < 1 || rounds > 64) {
      throw new IllegalArgumentException("Use 1 to 64 practice rounds");
    }
    AdaptivePractice practice = new AdaptivePractice(Long.parseLong(seed));
    Scanner input = new Scanner(System.in);
    for (int round = 0; round < rounds; round++) {
      practice.play(input);
      System.out.flush();
    }
  }
}
