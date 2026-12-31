// 【模块职责】验证裂隙约束不把冲突输入伪装成一张可通行图。
// 【上游入口与下游输出】独立测试 main 调用规划内核，断言门槽传播与矛盾拒绝。
// 【线程模型与不变量】每次在 JVM 中创建新域，固定测试内容不会改正常配置或关卡。
// 【安全修改指南（供人类与轻量 AI 阅读）】保留单开一关矛盾反例及对立的合法门对。
package org.jfzr.stage;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Arrays;

public final class RiftPreviewRegression {
  private RiftPreviewRegression() {}

  public static void main(String[] args) {
    verifyAc3Propagation();
    verifyPreviewOutputFormat();
    System.out.println("AC-3 positive mirror, contradictory sockets, and v2 format: PASS");
  }

  private static void verifyAc3Propagation() {
    int[] domains = new int[RiftPreview.CELLS];
    Arrays.fill(domains, 0xffff);
    var queue = new ArrayDeque<Integer>();
    domains[0] = 1 << 2;
    queue.add(0);
    RiftPreview.propagate(domains, queue);
    if (domains[1] != 0xff00) {
      throw new AssertionError("Open east door must force a matching west door");
    }

    domains[1] = 1;
    queue.add(1);
    try {
      RiftPreview.propagate(domains, queue);
    } catch (IllegalArgumentException expected) {
      return;
    }
    throw new AssertionError("An incompatible door pair must not produce a floor");
  }

  private static void verifyPreviewOutputFormat() {
    var buffer = new ByteArrayOutputStream();
    try (var ps = new PrintStream(buffer, true, StandardCharsets.UTF_8)) {
      RiftPreview.run(new String[] {"--plan-rift", "111", "3"}, ps);
    }
    String output = buffer.toString(StandardCharsets.UTF_8);
    String[] lines = output.strip().split("\\R");
    if (lines.length != 4) {
      throw new AssertionError("Expected header plus 3 floor lines, got " + lines.length);
    }
    if (!lines[0].equals("rift-topology-v2 6 111")) {
      throw new AssertionError("Unexpected header: " + lines[0]);
    }
    for (int floor = 1; floor <= 3; floor++) {
      String[] cols = lines[floor].split(" ");
      if (cols.length != 5) {
        throw new AssertionError("Expected 5 columns on floor " + floor + ": " + lines[floor]);
      }
      if (!cols[0].equals(String.valueOf(floor))
          || !cols[1].startsWith("sha256:")
          || cols[2].length() != RiftPreview.CELLS * 2
          || !cols[3].startsWith("hp=")
          || !cols[4].startsWith("atk=")) {
        throw new AssertionError("Malformed floor preview line: " + lines[floor]);
      }
    }
  }
}
