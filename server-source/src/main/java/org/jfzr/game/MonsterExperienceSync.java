// 【模块职责】将房间已记录的击杀转换为当前角色经验更新。
// 【上游入口与下游输出】GameHandler 触发 drain，经怪物经验 DAO 和 ProgressionSync 持久化并发布。
// 【线程模型与不变量】消费房间击杀记录，不由客户端报告数直接加经验。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更经验表或击杀条件后，覆盖重复冲刷与升级回执。

package org.jfzr.game;

import java.util.List;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.MonsterExperienceDao;
import org.jfzr.protocol.NpcClassifier;
import org.jfzr.protocol.ProgressionSync;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class MonsterExperienceSync {
  private static final Logger log = LoggerFactory.getLogger(MonsterExperienceSync.class);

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
      String questNpcId = resolveExperienceNpcId(clientSession, actorSerial);
      if (questNpcId != null
          && NpcClassifier.kindOf(questNpcId) == NpcClassifier.Kind.HOSTILE
          && !clientSession.isTrialMentor(actorSerial)) {
        publishDeath(gameContext, clientSession, experience, actorSerial, questNpcId);
      }
    }
  }

  private static String resolveExperienceNpcId(Session clientSession, int actorSerial) {
    String authoritative = MonsterLootSync.authoritativeNpcId(clientSession, actorSerial);
    String sessionNpc = clientSession.questNpcId(actorSerial);
    if (authoritative != null && !authoritative.isBlank()) {
      if (sessionNpc != null && !sessionNpc.isBlank() && !authoritative.equals(sessionNpc)) {
        log.warn(
            "[monster-xp] Spawn identity mismatch serial={} authoritative={} sessionNpc={} char={} stage={}/{}",
            actorSerial, authoritative, sessionNpc, clientSession.characterId(),
            clientSession.currentStage(), clientSession.combatSector());
      }
      return authoritative;
    }
    return sessionNpc;
  }

  private static void publishDeath(
      GameContext gameContext,
      Session clientSession,
      MonsterExperienceDao monsterExperienceDao,
      int actorSerial,
      String questNpcId) {
    CharacterDao.Character character;
    MonsterExperienceDao.Reward reward;
    try {
      character = gameContext.characters().findById((long) clientSession.characterId());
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
      reward =
          monsterExperienceDao.death(
              character.id(),
              clientSession.dungeonRunId(),
              clientSession.currentStage(),
              clientSession.combatSector(),
              actorSerial,
              questNpcId,
              monsterKillExpBonusRate,
              clientSession.combatPlayerHp() == 0.0);
    } catch (Exception failure) {
      handleGrantFailure(clientSession, actorSerial, questNpcId, failure);
      return;
    }

    publishProgression(gameContext, clientSession, reward, actorSerial, questNpcId);
    log.info(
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
  }

  private static void handleGrantFailure(
      Session clientSession, int actorSerial, String questNpcId, Exception failure) {
    if (isInvalidArgumentFailure(failure)) {
      log.warn(
          "[monster-xp] Dropping non-retryable XP death for actor {} {}",
          new Object[] {actorSerial, questNpcId, failure});
      return;
    }
    clientSession.retryExperienceDeath(actorSerial);
    log.error(
        "[monster-xp] XP transaction failed for actor {} {}; queued for retry",
        new Object[] {actorSerial, questNpcId, failure});
  }

  private static boolean isInvalidArgumentFailure(Throwable failure) {
    Throwable current = failure;
    for (int depth = 0; current != null && depth < 16; depth++) {
      if (current instanceof IllegalArgumentException) {
        return true;
      }
      current = current.getCause();
    }
    return false;
  }

  private static void publishProgression(
      GameContext gameContext,
      Session clientSession,
      MonsterExperienceDao.Reward reward,
      int actorSerial,
      String questNpcId) {
    if (reward.progression() == null || !reward.progression().applied()) {
      return;
    }
    try {
      ProgressionSync.publish(gameContext, clientSession, reward.progression(), 1);
    } catch (Exception failure) {
      log.warn(
          "[monster-xp] XP persisted but progression publication failed for actor {} {}",
          new Object[] {actorSerial, questNpcId, failure});
    }
  }
}
