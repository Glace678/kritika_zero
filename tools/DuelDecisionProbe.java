/*
 * 【模块职责】由真实 Java DuelTimeline 回放合法本机双席并保存第一个决胜前的原始快照。
 * 【上游入口与下游输出】读取固定二进制练习动作，逐字节写入新文件，不替代发布的原生剪辑器。
 * 【线程模型与不变量】一进程一房，固定席位；终局立即停止，不合成或填补额外帧。
 * 【安全修改指南】仅本机证物，无线上游戏、玩家账户或通信。
 */
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import org.jfzr.pvp.arena.DuelTimeline;

public final class DuelDecisionProbe {
  private DuelDecisionProbe() {}

  public static void main(String[] args) throws Exception {
    ByteBuffer tape = ByteBuffer.wrap(Files.readAllBytes(Path.of(args[0]))).order(ByteOrder.LITTLE_ENDIAN);
    long first = tape.getLong();
    long second = tape.getLong();
    if (tape.remaining() < 8 || tape.remaining() > 2400 * 8 || tape.remaining() % 8 != 0) {
      throw new IllegalArgumentException("Invalid local practice tape length");
    }
    DuelTimeline duel = new DuelTimeline(first, second);
    byte[] snapshot = new byte[DuelTimeline.BYTES];
    ByteBuffer state = ByteBuffer.wrap(snapshot).order(ByteOrder.LITTLE_ENDIAN);
    try (var stream = Files.newOutputStream(Path.of(args[1]), StandardOpenOption.CREATE_NEW)) {
      while (tape.hasRemaining()) {
        if (!duel.advance(tape.getInt(), tape.getInt()) || duel.snapshot(snapshot, 0) != snapshot.length) {
          throw new IllegalStateException("Practice replay did not advance");
        }
        stream.write(snapshot);
        if (state.getInt(104) == 0 || state.getInt(232) == 0) {
          System.out.println(ProcessHandle.current().pid() + " " + duel.tick());
          return;
        }
      }
    }
    throw new IllegalStateException("No natural decision in supplied legal practice input");
  }
}
