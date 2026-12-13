package org.jfzr.game;

import java.util.List;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.QuestSceneDao;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.QuestSceneCodec;
import org.jfzr.session.Session;

public final class QuestSceneSync {
  private QuestSceneSync() {}

  public static boolean sendConfiguredScenery(
      GameContext gameContext,
      Session clientSession,
      int sendConfiguredSceneryIndex,
      int inputSendConfiguredSceneryIndex,
      int localSendConfiguredSceneryIndex,
      long sendConfiguredSceneryId) {
    if (clientSession.characterId() > 0 && !clientSession.villageEntry()) {
      QuestSceneDao.Scenery scenery =
          new QuestSceneDao(gameContext.database())
              .scenery(
                  (long) clientSession.characterId(),
                  clientSession.currentStage(),
                  clientSession.combatSector(),
                  sendConfiguredSceneryIndex,
                  clientSession.dungeonDifficulty());
      if (scenery == null) {
        return false;
      } else {
        clientSession.questNpc(inputSendConfiguredSceneryIndex, scenery.npc());
        gameContext.sendPacket(
            clientSession,
            new Packet(
                27988,
                QuestSceneCodec.scenery(
                    scenery,
                    inputSendConfiguredSceneryIndex,
                    localSendConfiguredSceneryIndex,
                    sendConfiguredSceneryId)));
        return true;
      }
    } else {
      return false;
    }
  }

  public static void publish(GameContext gameContext, Session clientSession) {
    if (clientSession.characterId() > 0) {
      CharacterDao.Character character =
          gameContext.characters().findById((long) clientSession.characterId());
      if (character != null) {
        List entries =
            clientSession.villageEntry()
                ? List.of()
                : new QuestSceneDao(gameContext.database())
                    .targetSectors(
                        character.id(),
                        clientSession.currentStage(),
                        clientSession.dungeonDifficulty());
        gameContext.sendPacket(
            clientSession, new Packet(54262, QuestSceneCodec.marks(character.name(), entries)));
      }
    }
  }
}
