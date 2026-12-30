/* 【模块职责】读取任务附属解锁并按会话去重发布。
 * 【上游入口与下游输出】QuestSync 调用，经 QuestAuxiliaryDao 发称号、槽位及 TierAttackPower 通知。
 * 【线程模型与不变量】保持会话邻接调用；已发布集合按角色键去重，不把通知当成首次授予。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改键或字段后跑 QuestEmptyRewardRegression、zenith_native_journey.py。
 */

package org.jfzr.protocol;

import java.util.Collection;
import java.util.Collections;
import java.util.Map;
import java.util.Map.Entry;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.QuestAuxiliaryDao;
import org.jfzr.game.GameContext;
import org.jfzr.session.Session;

public final class QuestAuxiliarySync {
  private static final Map<Session, Set<String>> published =
      Collections.synchronizedMap(new WeakHashMap<>());

  private QuestAuxiliarySync() {}

  public static void clear(Session clientSession) {
    if (clientSession != null) {
      published.remove(clientSession);
    }
  }

  private static Set<String> publishedKeys(Session clientSession) {
    return published.computeIfAbsent(clientSession, ignored -> ConcurrentHashMap.newKeySet());
  }

  static void restoredUnlocks(
      Session clientSession, long restoredUnlocksId, Collection<String> values) {
    if (clientSession == null) {
      return;
    }
    Set<String> members = publishedKeys(clientSession);
    for (String text : values) {
      members.add(restoredUnlocksId + ":slot:" + text);
    }
  }

  public static void publish(GameContext gameContext, Session clientSession) {
    if (clientSession == null || clientSession.characterId() <= 0) {
      return;
    }
    long characterId = clientSession.characterId();
    QuestAuxiliaryDao questAuxiliaryDao = new QuestAuxiliaryDao(gameContext.database());
    Set<String> members = publishedKeys(clientSession);

    for (QuestAuxiliaryDao.Title currentTitle : questAuxiliaryDao.titles(characterId, "")) {
      String titleKey = characterId + ":title:" + currentTitle.oid();
      if (members.add(titleKey)) {
        gameContext.sendPacket(
            clientSession, new Packet(9141, QuestAuxiliaryCodec.activeTitle(currentTitle)));
      }
    }

    for (Entry<String, Integer> entry : questAuxiliaryDao.unlocked(characterId).entrySet()) {
      String slotKey = characterId + ":slot:" + entry.getKey();
      if (members.add(slotKey)) {
        gameContext.sendPacket(
            clientSession, new Packet(62302, QuestAuxiliaryCodec.unlocked(entry.getValue())));
      }
    }

    CharacterDao.Character character = gameContext.characters().findById(characterId);
    if (character != null) {
      long tierAttackPower =
          questAuxiliaryDao.statuses(character.id()).getOrDefault("TierAttackPower", 0L);
      String tierKey = character.id() + ":tier:" + tierAttackPower;
      if (members.add(tierKey)) {
        gameContext.sendRaw(
            clientSession,
            new Packet(
                9317,
                ProgressionSync.playerInfo(
                    character.name(), 27, tierAttackPower, tierAttackPower, 0)));
        ActorEquipmentStatusSync.publish(gameContext, clientSession);
      }

      publishBuffs(gameContext, clientSession, questAuxiliaryDao, members);
      publishMailArrival(gameContext, clientSession, questAuxiliaryDao, members);
    }
  }

  private static void publishBuffs(
      GameContext gameContext,
      Session clientSession,
      QuestAuxiliaryDao questAuxiliaryDao,
      Set<String> members) {
    int actorSerial =
        clientSession.playerSerial() > 0 ? clientSession.playerSerial() : clientSession.characterId();
    long serial = Integer.toUnsignedLong(actorSerial);
    for (QuestAuxiliaryDao.Buff buff : questAuxiliaryDao.activeBuffs(clientSession.characterId())) {
      String buffKey =
          clientSession.characterId()
              + ":buff:"
              + buff.questId()
              + ":"
              + buff.buffId()
              + ":"
              + buff.expiresAt();
      if (members.add(buffKey)) {
        long hash = Integer.toUnsignedLong(ItemHash.of(buff.buffId()));
        long level = Math.max(1, buff.level());
        byte[] body =
            NativeStructuredCodec.encode(
                6758,
                Map.of(
                    "TargetSerial", serial,
                    "CasterSerial", serial,
                    "Hash", hash,
                    "Level", level));
        gameContext.sendPacket(clientSession, new Packet(6758, body));
      }
    }
  }

  private static void publishMailArrival(
      GameContext gameContext,
      Session clientSession,
      QuestAuxiliaryDao questAuxiliaryDao,
      Set<String> members) {
    long latestUnread = questAuxiliaryDao.latestUnreadMailId(clientSession.characterId());
    if (latestUnread <= 0L) {
      return;
    }
    String mailKey = clientSession.characterId() + ":mail:" + latestUnread;
    if (members.add(mailKey)) {
      gameContext.sendPacket(clientSession, new Packet(49492, new byte[0]));
    }
  }
}
