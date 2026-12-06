package org.jfzr.protocol;

import org.jfzr.data.dao.SkillGrowthDao;
import org.jfzr.game.GameContext;
import org.jfzr.session.Session;

public final class SkillGrowthSync {
  private SkillGrowthSync() {
  }

  public static void publish(GameContext var0, Session var1) {
    if (var1.characterId() > 0 && var1.playerSerial() != 0) {
      int var2 = Integer.parseInt(var0.stageInfos().setting("promotion.skill_tab_index"));
      new SkillGrowthDao(var0.database())
        .learned((long)var1.characterId())
        .forEach((var3, var4) -> var0.sendPacket(var1, new Packet(6821, ClassPromotionSync.skillLevel(var3, var4, var1.playerSerial(), var2))));
    }
  }
}
