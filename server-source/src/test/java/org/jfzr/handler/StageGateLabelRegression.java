/* 【模块职责】比较正常副本选择门的 ASCII 和 UTF-16LE 名称。
 * 【上游入口与下游输出】沿已有 Phase B 传送门回归运行；构造的标签仅属于隔离测试。
 * 【线程模型与不变量】同一名字在两种现役表示及常见字段偏移下必须得到同一结果。
 * 【安全修改指南】只使用小型普通标签，不读取真实游戏会话。
 */
package org.jfzr.handler;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;

public final class StageGateLabelRegression {
  private StageGateLabelRegression() {}

  public static void check() {
    int checked = 0;
    for (String prefix : new String[] {"WarpGate", "StageStartWarpGate"}) {
      for (int number = 1; number <= 18; number++) {
        checked += checkLayouts(prefix + number);
      }
    }
    if (!StageSectorRouter.readGateName(label("Village", true, 0)).isEmpty()) {
      throw new AssertionError("ordinary non-gate label was treated as a gate");
    }
    System.out.println("GATE_LABELS " + checked + " stock-format spellings");
  }

  private static int checkLayouts(String name) {
    int checked = 0;
    for (int offset : new int[] {0, 1, 4, 8}) {
      requireName(name, label(name, false, offset));
      requireName(name, label(name, true, offset));
      checked += 2;
    }
    return checked;
  }

  private static void requireName(String name, byte[] payload) {
    String actual = StageSectorRouter.readGateName(payload);
    if (!name.equals(actual)) {
      throw new AssertionError("expected " + name + "; got " + actual);
    }
  }

  private static byte[] label(String name, boolean wide, int offset) {
    byte[] text = (name + "\0").getBytes(wide ? StandardCharsets.UTF_16LE : StandardCharsets.US_ASCII);
    ByteBuffer out = ByteBuffer.allocate(offset + 2 + text.length).order(ByteOrder.LITTLE_ENDIAN);
    out.position(offset);
    out.putShort((short) (name.length() + 1));
    out.put(text);
    return out.array();
  }

  public static void main(String[] args) {
    check();
  }
}
