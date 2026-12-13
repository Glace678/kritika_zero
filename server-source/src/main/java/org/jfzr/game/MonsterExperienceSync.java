package org.jfzr.game;

import java.util.List;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.MonsterExperienceDao;
import org.jfzr.protocol.NpcClassifier;
import org.jfzr.protocol.ProgressionSync;
import org.jfzr.session.Session;
import org.slf4j.LoggerFactory;

public final class MonsterExperienceSync {
  private MonsterExperienceSync() {}

  public static void drain(GameContext gameContext, Session clientSession) {
    if (clientSession == null
        || clientSession.villageEntry()
        || clientSession.characterId() <= 0
        || clientSession.dungeonRunId() == null) {
      return;
    }
    List<Integer> deaths = clientSession.takeExperienceDeaths();
    if (deaths.isEmpty()) {
      return;
    }
    MonsterExperienceDao experience = new MonsterExperienceDao(gameContext.database());
    for (int actorSerial : deaths) {
      String questNpcId = clientSession.questNpcId(actorSerial);
      if (questNpcId != null
          && NpcClassifier.kindOf(questNpcId) == NpcClassifier.Kind.HOSTILE
          && !clientSession.isTrialMentor(actorSerial)) {
        publishDeath(gameContext, clientSession, experience, actorSerial, questNpcId);
      }
    }
  }

  private static void publishDeath(
      GameContext gameContext,
      Session clientSession,
      MonsterExperienceDao monsterExperienceDao,
      int actorSerial,
      String questNpcId) {
    try {
      CharacterDao.Character character =
          gameContext.characters().findById((long) clientSession.characterId());
      if (character == null) {
        return;
      }
      double monsterKillExpBonusRate =
          gameContext
              .playerStatuses()
              .calculate(
                  gameContext.classCodeOf(character.classId()),
                  character.level(),
                  gameContext.equipment().snapshot(character.id()))
              .values()
              .getOrDefault("MonsterKillExpBonusRate", 0.0);
      MonsterExperienceDao.Reward reward =
          monsterExperienceDao.death(
              character.id(),
              clientSession.dungeonRunId(),
              clientSession.currentStage(),
              clientSession.combatSector(),
              actorSerial,
              questNpcId,
              monsterKillExpBonusRate,
              clientSession.combatPlayerHp() == 0.0);
      if (reward.progression() != null && reward.progression().applied()) {
        ProgressionSync.publish(gameContext, clientSession, reward.progression(), 1);
      }

      LoggerFactory.getLogger(MonsterExperienceSync.class)
          .info(
              "[monster-xp] char={} run={} stage={}/{} npc={} serial={} amount={} reason={}",
              new Object[] {
                character.id(),
                clientSession.dungeonRunId(),
                clientSession.currentStage(),
                clientSession.combatSector(),
                questNpcId,
                actorSerial,
                reward.amount(),
                reward.reason()
              });
    } catch (Exception failure) {
      clientSession.retryExperienceDeath(actorSerial);
      LoggerFactory.getLogger(MonsterExperienceSync.class)
          .error(
              "[monster-xp] XP transaction/publication failed for actor {} {}",
              new Object[] {actorSerial, questNpcId, failure});
    }
  }
}
