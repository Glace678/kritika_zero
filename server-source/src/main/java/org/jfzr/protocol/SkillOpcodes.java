/*
 * 【模块职责】集中列出角色身份、技能状态、技能槽和快捷槽的常量。
 * 【上游入口与下游输出】仅定义包号，实际授权及发送请追 SkillActions 与 GameHandler，当前未见直接引用。
 * 【线程模型与不变量】静态常量不宣称已注册；不要用常量表冒充正式分派。
 * 【安全修改指南（供人类与轻量 AI 阅读）】更改编号前核对实际映射并跑 ZenithDispatchRegression。
 */
package org.jfzr.protocol;

public final class SkillOpcodes {
  public static final int S2C_IDENTITY = 7641;
  public static final int S2C_SKILL_STATE = 53959;
  public static final int S2C_SKILL_SLOT = 58553;
  public static final int S2C_QUICK_SLOT = 6267;

  private SkillOpcodes() {}
}
