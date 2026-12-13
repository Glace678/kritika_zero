package org.jfzr.protocol;

import org.jfzr.data.dao.SkillGrowthDao;
import org.jfzr.game.GameContext;
import org.jfzr.session.Session;

public final class SkillGrowthSync {
  private SkillGrowthSync() {}

  public static void publish(GameContext gameContext, Session clientSession) {
    if (clientSession.characterId() > 0 && clientSession.playerSerial() != 0) {
      int number = Integer.parseInt(gameContext.stageInfos().setting("promotion.skill_tab_index"));
      new SkillGrowthDao(gameContext.database())
          .learned((long) clientSession.characterId())
          .forEach(
              (publishKey, inputNumber) ->
                  gameContext.sendPacket(
                      clientSession,
                      new Packet(
                          6821,
                          ClassPromotionSync.skillLevel(
                              publishKey, inputNumber, clientSession.playerSerial(), number))));
    }
  }
}
