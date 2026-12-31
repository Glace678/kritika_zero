// 【模块职责】创角与删角红队模糊测试总入口，聚合注册各独立防御胶囊子套件（当前包含 L055_CreateNameFuzzTest）。
// 【上游入口与下游输出】供研发与 CI 独立编译运行；依次执行已注册的创角/删角模糊测试子套件。
// 【线程模型与不变量】顺序执行各隔离临时库子套件，任一子套件失败立即抛出异常并非零退出。
// 【安全修改指南（供人类与轻量 AI 阅读）】新增创角/删角模糊测试子套件时追加注册至 SUB_SUITES 列表。

package org.jfzr.redteam.fuzz;

import java.util.List;

/** 创角与删角红队模糊测试聚合套件。 */
public final class CharacterCreateDeleteFuzzTest {
  @FunctionalInterface
  private interface FuzzSuite {
    void run() throws Exception;
  }

  private record RegisteredSuite(String name, FuzzSuite suite) {}

  private static final List<RegisteredSuite> SUB_SUITES =
      List.of(new RegisteredSuite("L055_CreateNameFuzzTest", L055_CreateNameFuzzTest::runAll));

  private CharacterCreateDeleteFuzzTest() {}

  public static void main(String[] args) throws Exception {
    for (RegisteredSuite entry : SUB_SUITES) {
      System.out.println("[FuzzSuite] 开始执行子套件: " + entry.name());
      entry.suite().run();
      System.out.println("[FuzzSuite] 子套件通过: " + entry.name());
    }
    System.out.println("CHARACTER_CREATE_DELETE_FUZZ_ALL_OK: suites=" + SUB_SUITES.size());
  }
}
