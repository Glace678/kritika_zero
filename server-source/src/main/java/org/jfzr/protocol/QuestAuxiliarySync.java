package org.jfzr.protocol;

import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.Map.Entry;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.QuestAuxiliaryDao;
import org.jfzr.game.GameContext;
import org.jfzr.session.Session;

public final class QuestAuxiliarySync {
  private static final Map<Session, Set<String>> published =
      Collections.synchronizedMap(new WeakHashMap<>());

  private QuestAuxiliarySync() {}

  static void restoredUnlocks(
      Session clientSession, long restoredUnlocksId, Collection<String> values) {
    Set members = published.computeIfAbsent(clientSession, inputClientSession -> new HashSet<>());

    for (String text : values) {
      members.add(restoredUnlocksId + ":slot:" + text);
    }
  }

  public static void publish(GameContext gameContext, Session clientSession) {
    if (clientSession.characterId() > 0) {
      QuestAuxiliaryDao questAuxiliaryDao = new QuestAuxiliaryDao(gameContext.database());
      Set members = published.computeIfAbsent(clientSession, inputClientSession -> new HashSet<>());

      for (QuestAuxiliaryDao.Title currentTitle :
          questAuxiliaryDao.titles((long) clientSession.characterId(), "")) {
        String characterId = clientSession.characterId() + ":title:" + currentTitle.oid();
        if (!members.contains(characterId)) {
          gameContext.sendPacket(
              clientSession, new Packet(9141, QuestAuxiliaryCodec.activeTitle(currentTitle)));
          members.add(characterId);
        }
      }

      for (Entry entry :
          questAuxiliaryDao.unlocked((long) clientSession.characterId()).entrySet()) {
        String currentCharacterId =
            clientSession.characterId() + ":slot:" + (String) entry.getKey();
        if (!members.contains(currentCharacterId)) {
          gameContext.sendPacket(
              clientSession,
              new Packet(62302, QuestAuxiliaryCodec.unlocked((Integer) entry.getValue())));
          members.add(currentCharacterId);
        }
      }

      CharacterDao.Character character =
          gameContext.characters().findById((long) clientSession.characterId());
      if (character != null) {
        long tierAttackPower =
            questAuxiliaryDao.statuses(character.id()).getOrDefault("TierAttackPower", 0L);
        String text = character.id() + ":tier:" + tierAttackPower;
        if (!members.contains(text)) {
          gameContext.sendRaw(
              clientSession,
              new Packet(
                  9317,
                  ProgressionSync.playerInfo(
                      character.name(), 27, tierAttackPower, tierAttackPower, 0)));
          members.add(text);
          ActorEquipmentStatusSync.publish(gameContext, clientSession);
        }
      }
    }
  }
}
