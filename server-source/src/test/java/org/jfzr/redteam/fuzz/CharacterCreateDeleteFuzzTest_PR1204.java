/* 【模块职责】创角与删角红队模糊测试汇总入口，串联执行外观性别防御胶囊等边界套件。
 * 【上游入口与下游输出】命令行或 CI 直接运行 main；调用各红队模糊测试类并汇总退出码。
 * 【线程模型与不变量】顺序执行各子套件，任一子套件抛出 AssertionError 即立即失败。
 * 【安全修改指南（供人类与轻量 AI 阅读）】新增创角/删角相关红队模糊测试时在此注册调用。
 */

package org.jfzr.redteam.fuzz;

public final class CharacterCreateDeleteFuzzTest_PR1204 {
  private CharacterCreateDeleteFuzzTest_PR1204() {}

  public static void main(String[] args) throws Exception {
    L055_CustomizingGenderFuzzTest.main(args);
    System.out.println("PASS: CharacterCreateDeleteFuzzTest");
  }
}
