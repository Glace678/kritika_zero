// 【模块职责】验证裂隙约束不把冲突输入伪装成一张可通行图。
// 【上游入口与下游输出】独立测试 main 调用规划内核，断言门槽传播与矛盾拒绝。
// 【线程模型与不变量】每次在 JVM 中创建新域，固定测试内容不会改正常配置或关卡。
// 【安全修改指南（供人类与轻量 AI 阅读）】保留单开一关矛盾反例及对立的合法门对。
package org.jfzr.stage;

import java.util.ArrayDeque;
import java.util.Arrays;

public final class RiftPreviewRegression {
  private RiftPreviewRegression() {}

  public static void main(String[] args) {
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
      System.out.println("AC-3 positive mirror and contradictory sockets: PASS");
      return;
    }
    throw new AssertionError("An incompatible door pair must not produce a floor");
  }
}
