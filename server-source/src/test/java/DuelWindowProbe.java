/*
 * 【模块职责】对已编译的第一方 DuelTimeline 只读抓取连续原始 DUL1 帧。
 * 【上游入口与下游输出】标准输入为合法本地练习双席动作；标准输出每帧十六进制快照。
 * 【线程模型与不变量】每场新建普通双人练习房，不修改内部对象、当前协议或真实存档。
 * 【安全修改指南】该夹具不接线上房间或客户端包，并非抗攻击测试。
 */
import java.util.HexFormat;
import java.util.Scanner;
import org.jfzr.pvp.arena.DuelTimeline;

public final class DuelWindowProbe {
  private DuelWindowProbe() {}

  public static void main(String[] args) {
    Scanner commands = new Scanner(System.in);
    int cases = commands.nextInt();
    if (cases < 1 || cases > 16) {
      throw new IllegalArgumentException("Use 1 to 16 practice tapes");
    }
    for (int i = 0; i < cases; i++) {
      DuelTimeline room = new DuelTimeline(101, 102);
      int ticks = commands.nextInt();
      if (ticks < 1 || ticks > 30) {
        throw new IllegalArgumentException("Tape length");
      }
      for (int tick = 0; tick <= ticks; tick++) {
        if (tick > 0 && !room.advance(commands.nextInt(), commands.nextInt())) {
          throw new IllegalArgumentException("Unexpected local practice input");
        }
        byte[] current = new byte[DuelTimeline.BYTES];
        if (room.snapshot(current, 0) != current.length) {
          throw new IllegalStateException("Missing native-format practice frame");
        }
        System.out.println(HexFormat.of().formatHex(current));
      }
    }
    System.out.println("PID " + ProcessHandle.current().pid());
  }
}
