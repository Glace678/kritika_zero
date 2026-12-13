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
