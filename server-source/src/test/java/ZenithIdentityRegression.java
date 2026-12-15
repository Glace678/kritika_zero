// 【模块职责】回归角色进图身份发布与缺省怪物血量拒绝。
// 【上游入口与下游输出】调用生产 SceneOwnership 和 StageCombatState，覆盖带符号序号和损坏帧。
// 【线程模型与不变量】独立进程、无网络、无真实库；非法身份不能成为关卡拥有者。
// 【安全修改指南（供人类与轻量 AI 阅读）】新增身份布局时同时跑普通进图与重登。
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import org.jfzr.gateway.SceneOwnership;
import org.jfzr.protocol.StageCombatState;

public final class ZenithIdentityRegression {
  private static int checks;

  private static void check(boolean value, String message) {
    checks++;
    if (!value) {
      throw new AssertionError(message);
    }
  }

  public static void main(String[] args) {
    StageCombatState combat = new StageCombatState();
    check(combat.monsterMaxHp(1) < 0, "unknown NPC cannot get a fabricated life bar");
    check(combat.wavePlayerSerial() == 0, "unknown owner");
    check(combat.planAdditionalNpcPop(new byte[12]).isEmpty(), "no catalog");
    check(combat.takeWaveBodies().isEmpty(), "no manufactured frames");
    check(combat.takeF8ec() == null, "no success ack");
    for (int index = 0; index < 8; index++) {
      check(!SceneOwnership.matches(42, new byte[index]), "short identity " + index);
    }
    for (int serial : new int[] {1, 96, Integer.MAX_VALUE, Integer.MIN_VALUE, -1}) {
      byte[] body = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putInt(0).putInt(serial).array();
      check(SceneOwnership.matches(serial, body), "matching serial");
      check(!SceneOwnership.matches(serial - 1, body), "foreign serial");
      combat.noteFrame(null, 0, 0x1DD9, body);
      check(combat.wavePlayerSerial() == serial, "observed wave owner");
    }
    check(!SceneOwnership.matches(0, new byte[8]), "zero owner");
    check(!SceneOwnership.matches(1, null), "null frame");
    System.out.println("identity and missing data checks=" + checks);
  }
}
