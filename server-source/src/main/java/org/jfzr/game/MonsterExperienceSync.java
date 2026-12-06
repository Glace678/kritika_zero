package org.jfzr.game;

import java.util.List;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.MonsterExperienceDao;
import org.jfzr.protocol.NpcClassifier;
import org.jfzr.protocol.ProgressionSync;
import org.jfzr.session.Session;
import org.slf4j.LoggerFactory;

public final class MonsterExperienceSync {
  private MonsterExperienceSync() {
  }

  public static void drain(GameContext var0, Session var1) {
    if (var1 != null && !var1.villageEntry() && var1.characterId() > 0 && var1.dungeonRunId() != null) {
      List var2 = var1.takeExperienceDeaths();
      if (!var2.isEmpty()) {
        MonsterExperienceDao var3 = new MonsterExperienceDao(var0.database());

        for (int var5 : (java.lang.Iterable<Integer>)(java.lang.Iterable<?>)(var2)) {
          String var6 = var1.questNpcId(var5);
          if (var6 != null && NpcClassifier.kindOf(var6) == NpcClassifier.Kind.HOSTILE && !var1.isTrialMentor(var5)) {
            try {
              CharacterDao.Character var7 = var0.characters().findById((long)var1.characterId());
              if (var7 != null) {
                double var8 = var0.playerStatuses()
                  .calculate(var0.classCodeOf(var7.classId()), var7.level(), var0.equipment().snapshot(var7.id()))
                  .values()
                  .getOrDefault("MonsterKillExpBonusRate", 0.0);
                MonsterExperienceDao.Reward var10 = var3.death(
                  var7.id(), var1.dungeonRunId(), var1.currentStage(), var1.combatSector(), var5, var6, var8, var1.combatPlayerHp() == 0.0
                );
                if (var10.progression() != null && var10.progression().applied()) {
                  ProgressionSync.publish(var0, var1, var10.progression(), 1);
                }

                LoggerFactory.getLogger(MonsterExperienceSync.class)
                  .info(
                    "[monster-xp] char={} run={} stage={}/{} npc={} serial={} amount={} reason={}",
                    new Object[]{var7.id(), var1.dungeonRunId(), var1.currentStage(), var1.combatSector(), var6, var5, var10.amount(), var10.reason()}
                  );
              }
            } catch (Exception var11) {
              var1.retryExperienceDeath(var5);
              LoggerFactory.getLogger(MonsterExperienceSync.class)
                .error("[monster-xp] XP transaction/publication failed for actor {} {}", new Object[]{var5, var6, var11});
            }
          }
        }
      }
    }
  }
}
