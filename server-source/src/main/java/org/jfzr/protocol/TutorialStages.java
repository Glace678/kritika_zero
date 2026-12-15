/*
 * 【模块职责】维护旧职业号到教程关卡 ID 的静态映射。
 * 【上游入口与下游输出】GameHandler 引用该教程映射相关数据；缺专门分支时旧规则为 Ep01Stage01。
 * 【线程模型与不变量】只返回字符串，不提交教程状态；不要据兜底推断每个职业都已验证。
 * 【安全修改指南（供人类与轻量 AI 阅读）】新增职业先查真实默认教程路径，再跑 zenith_native_journey.py 与对应职业建角。
 */
package org.jfzr.protocol;

public final class TutorialStages {
  public static final String COMMON_TUTORIAL = "Ep01Stage01";
  public static final String SC5_TUTORIAL = "RgEvent_SideCharacter5Tutorial01";
  public static final String LOLITA_TUTORIAL = "RgEvent_Lolitatutorial";

  private TutorialStages() {}

  public static String stageFor(int stageForIndex) {
    switch (stageForIndex) {
      case 18:
        return "RgEvent_Lolitatutorial";
      case 32:
        return "RgEvent_SideCharacter5Tutorial01";
      default:
        return "Ep01Stage01";
    }
  }
}
