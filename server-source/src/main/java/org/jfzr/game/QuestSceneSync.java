package org.jfzr.game;

import java.util.List;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.QuestSceneDao;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.QuestSceneCodec;
import org.jfzr.session.Session;

public final class QuestSceneSync {
  private QuestSceneSync() {
  }

  public static boolean sendConfiguredScenery(GameContext var0, Session var1, int var2, int var3, int var4, long var5) {
    if (var1.characterId() > 0 && !var1.villageEntry()) {
      QuestSceneDao.Scenery var7 = new QuestSceneDao(var0.database())
        .scenery((long)var1.characterId(), var1.currentStage(), var1.combatSector(), var2, var1.dungeonDifficulty());
      if (var7 == null) {
        return false;
      } else {
        var1.questNpc(var3, var7.npc());
        var0.sendPacket(var1, new Packet(27988, QuestSceneCodec.scenery(var7, var3, var4, var5)));
        return true;
      }
    } else {
      return false;
    }
  }

  public static void publish(GameContext var0, Session var1) {
    if (var1.characterId() > 0) {
      CharacterDao.Character var2 = var0.characters().findById((long)var1.characterId());
      if (var2 != null) {
        List var3 = var1.villageEntry()
          ? List.of()
          : new QuestSceneDao(var0.database()).targetSectors(var2.id(), var1.currentStage(), var1.dungeonDifficulty());
        var0.sendPacket(var1, new Packet(54262, QuestSceneCodec.marks(var2.name(), var3)));
      }
    }
  }
}
