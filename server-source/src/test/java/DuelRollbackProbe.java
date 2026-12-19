/*
 * 【模块职责】复跑已编译的第一方本机 DuelTimeline 及普通控制字的一次延迟校正。
 * 【上游入口与下游输出】stdin 为本地练习对局流，stdout 包含基准/预测/两次实际校正快照。
 * 【线程模型与不变量】一场两独立房间，固定席位；不读取数据存档或修改生产房间。
 * 【安全修改指南】仅正常控制和显式本地回滚，不向服务器发包，也不测试第三方。
 */
import java.util.HexFormat;
import java.util.Scanner;
import org.jfzr.pvp.arena.DuelTimeline;

public final class DuelRollbackProbe {
  private DuelRollbackProbe() {}

  private static String raw(DuelTimeline duel, int tick) {
    byte[] data = new byte[DuelTimeline.BYTES];
    if (duel.history(tick, data, 0) != data.length) {
      throw new IllegalStateException("Missing practice frame");
    }
    return HexFormat.of().formatHex(data);
  }

  private static void ring(DuelTimeline duel, String tag, int current) {
    System.out.println(tag);
    for (int tick = Math.max(0, current - 31); tick <= current; tick++) {
      System.out.println(raw(duel, tick));
    }
  }

  private static void play(Scanner messages) {
    int size = messages.nextInt();
    int lost = messages.nextInt();
    int repaired = messages.nextInt();
    int seat = messages.nextInt();
    if (size < 1 || size > 90 || lost < 1 || repaired - lost != 9 || repaired > size || seat < 0 || seat > 1) {
      throw new IllegalArgumentException("Invalid offline practice schedule");
    }
    DuelTimeline exact = new DuelTimeline(101, 102);
    DuelTimeline late = new DuelTimeline(101, 102);
    int delayed = 0;
    for (int tick = 1; tick <= size; tick++) {
      int first = messages.nextInt();
      int second = messages.nextInt();
      if (tick == lost) {
        delayed = seat == 0 ? first : second;
      }
      int previousA = tick == lost && seat == 0 ? 0 : first;
      int previousB = tick == lost && seat == 1 ? 0 : second;
      if (!exact.advance(first, second) || !late.advance(previousA, previousB)) {
        throw new IllegalArgumentException("Invalid normal practice word");
      }
      System.out.println("TICK");
      System.out.println(raw(exact, tick));
      System.out.println(raw(late, tick));
      if (tick == repaired) {
        reconcile(late, tick, lost, seat, delayed);
      }
    }
  }

  private static void reconcile(DuelTimeline late, int tick, int lost, int seat, int delayed) {
    ring(late, "PREDICTED", tick);
    for (String tag : new String[] {"RESTORED", "REPEATED"}) {
      if (!late.correct(lost, 101 + seat, delayed)) {
        throw new IllegalStateException("Normal practice correction was refused");
      }
      ring(late, tag, tick);
    }
  }

  public static void main(String[] args) {
    Scanner messages = new Scanner(System.in);
    int cases = messages.nextInt();
    if (cases < 1 || cases > 16) {
      throw new IllegalArgumentException("Invalid practice batch");
    }
    for (int i = 0; i < cases; i++) {
      play(messages);
    }
    System.out.println("PID " + ProcessHandle.current().pid());
  }
}
