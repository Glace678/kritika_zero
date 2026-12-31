/* 【模块职责】汇总角色创建/删除相关的红队模糊测试与原子性回归入口。
 * 【上游入口与下游输出】由命令行或红队回归脚本直接运行；顺序调度 L055_CreateAtomicityFuzzTest 等子套件。
 * 【线程模型与不变量】各子套件使用独立隔离临时数据库，不共享持久化状态，任一断言失败即非零退出。
 * 【安全修改指南（供人类与轻量 AI 阅读）】新增角色生命周期 fuzz 用例时在此注册并验证全绿退出。
 */

package org.jfzr.redteam.fuzz;

public final class CharacterCreateDeleteFuzzTest_PR1202 {
  private CharacterCreateDeleteFuzzTest_PR1202() {}

  public static void main(String[] args) throws Exception {
    L055_CreateAtomicityFuzzTest.runAll();
    System.out.println("CharacterCreateDeleteFuzzTest: ALL SUITES PASSED");
  }
}
