// 【模块职责】将房间已记录的击杀转换为当前角色经验更新。
// 【上游入口与下游输出】GameHandler 触发 drain，经怪物经验 DAO 和 ProgressionSync 持久化并发布。
// 【线程模型与不变量】消费房间击杀记录，不由客户端报告数直接加经验。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更经验表或击杀条件后，覆盖重复冲刷与升级回执。

package org.jfzr.game;

import java.sql.SQLException;
import java.sql.SQLTransientException;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.WeakHashMap;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.MonsterExperienceDao;
import org.jfzr.protocol.NpcClassifier;
import org.jfzr.protocol.ProgressionSync;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class MonsterExperienceSync {
  private static final Logger log = LoggerFactory.getLogger(MonsterExperienceSync.class);
  static final int MAX_TRANSIENT_RETRIES = 3;
  private static final int SQLITE_PRIMARY_CODE_MASK = 0xFF;
  private static final int SQLITE_BUSY_CODE = 5;
  private static final int SQLITE_LOCKED_CODE = 6;
  private static final int SQLITE_IOERR_CODE = 10;
  private static final int SQLITE_PROTOCOL_CODE = 15;
  private static final Object RETRY_LOCK = new Object();
  private static final Map<Session, Map<Integer, Integer>> RETRY_COUNTS = new WeakHashMap<>();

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
    CharacterDao.Character character;
    MonsterExperienceDao.Reward reward;
    try {
      character = gameContext.characters().findById((long) clientSession.characterId());
      if (character == null) {
        clearRetryCount(clientSession, actorSerial);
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

    clearRetryCount(clientSession, actorSerial);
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
    if (!isTransientDatabaseFailure(failure)) {
      clearRetryCount(clientSession, actorSerial);
      log.warn(
          "[monster-xp] Dropping non-retryable XP death for actor {} {}",
          new Object[] {actorSerial, questNpcId, failure});
      return;
    }
    int retryCount = incrementRetryCount(clientSession, actorSerial);
    if (retryCount > MAX_TRANSIENT_RETRIES) {
      clearRetryCount(clientSession, actorSerial);
      log.error(
          "[monster-xp] Dropping XP death for actor {} {} after {} transient retries",
          new Object[] {actorSerial, questNpcId, MAX_TRANSIENT_RETRIES, failure});
      return;
    }
    clientSession.retryExperienceDeath(actorSerial);
    log.error(
        "[monster-xp] XP transaction failed for actor {} {}; queued for retry ({}/{})",
        new Object[] {actorSerial, questNpcId, retryCount, MAX_TRANSIENT_RETRIES, failure});
  }

  static boolean isTransientDatabaseFailure(Throwable failure) {
    Throwable current = failure;
    for (int depth = 0; current != null && depth < 16; depth++) {
      if (current instanceof SQLException sqlEx && matchesTransientSqlChain(sqlEx)) {
        return true;
      }
      current = current.getCause();
    }
    return false;
  }

  private static boolean matchesTransientSqlChain(SQLException head) {
    SQLException current = head;
    for (int depth = 0; current != null && depth < 16; depth++) {
      if (isTransientSqlException(current)) {
        return true;
      }
      current = current.getNextException();
    }
    return false;
  }

  private static boolean isTransientSqlException(SQLException sqlEx) {
    if (sqlEx instanceof SQLTransientException) {
      return true;
    }
    int primaryCode = sqlEx.getErrorCode() & SQLITE_PRIMARY_CODE_MASK;
    if (primaryCode == SQLITE_BUSY_CODE
        || primaryCode == SQLITE_LOCKED_CODE
        || primaryCode == SQLITE_IOERR_CODE
        || primaryCode == SQLITE_PROTOCOL_CODE) {
      return true;
    }
    String message = sqlEx.getMessage();
    if (message == null || message.isEmpty()) {
      return false;
    }
    String lower = message.toLowerCase(Locale.ROOT);
    return lower.contains("sqlite_busy")
        || lower.contains("sqlite_locked")
        || lower.contains("sqlite_ioerr")
        || lower.contains("sqlite_protocol")
        || lower.contains("database is locked")
        || lower.contains("database table is locked")
        || (lower.contains("transient") && lower.contains("lock"));
  }

  private static int incrementRetryCount(Session session, int actorSerial) {
    synchronized (RETRY_LOCK) {
      Map<Integer, Integer> perSession =
          RETRY_COUNTS.computeIfAbsent(session, ignored -> new HashMap<>());
      int nextCount = perSession.getOrDefault(actorSerial, 0) + 1;
      perSession.put(actorSerial, nextCount);
      return nextCount;
    }
  }

  private static void clearRetryCount(Session session, int actorSerial) {
    synchronized (RETRY_LOCK) {
      Map<Integer, Integer> perSession = RETRY_COUNTS.get(session);
      if (perSession == null) {
        return;
      }
      perSession.remove(actorSerial);
      if (perSession.isEmpty()) {
        RETRY_COUNTS.remove(session);
      }
    }
  }

  static int pendingRetryCount(Session session, int actorSerial) {
    synchronized (RETRY_LOCK) {
      Map<Integer, Integer> perSession = RETRY_COUNTS.get(session);
      return perSession == null ? 0 : perSession.getOrDefault(actorSerial, 0);
    }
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
