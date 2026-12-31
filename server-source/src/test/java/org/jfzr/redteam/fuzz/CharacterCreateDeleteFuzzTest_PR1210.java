// 【模块职责】汇总执行角色创建与删角相关的红队模糊测试与托管期原子删角回归套件。
// 【上游入口与下游输出】命令行独立运行；调度 L055_DeleteEscrowFuzzTest 并输出聚合验收结果。
// 【线程模型与不变量】各子套件使用独立临时 SQLite 目录，互不污染且不触碰真实存档。
// 【安全修改指南（供人类与轻量 AI 阅读）】新增角色创建/删除红队测试类时在此注册并验证全量通过。

package org.jfzr.redteam.fuzz;

public final class CharacterCreateDeleteFuzzTest_PR1210 {
  private CharacterCreateDeleteFuzzTest_PR1210() {}

  public static void main(String[] args) throws Exception {
    int l055Checks = L055_DeleteEscrowFuzzTest.runAll();
    System.out.println("PASS CharacterCreateDeleteFuzzTest total_checks=" + l055Checks);
  }
}
