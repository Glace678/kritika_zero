package org.jfzr.protocol;

import org.jfzr.data.dao.CharacterDao;
import org.jfzr.game.GameContext;
import org.jfzr.session.Session;

public final class QuestLoginSync {
  private QuestLoginSync() {
  }

  public static Packet rewrite(GameContext var0, Session var1, Packet var2) {
    if (var2.opcode() == 2862 && var1.characterId() > 0) {
      CharacterDao.Character var3 = var0.characters().findById((long)var1.characterId());
      if (var3 == null) {
        return var2;
      } else {
        PacketReader var4 = new PacketReader(var2.body());
        String var5 = QuestCodec.readString(var4);
        QuestCodec.readString(var4);
        if (var1.account() != null && !var1.account().isBlank()) {
          var5 = var1.account();
        }

        return new Packet(var2.opcode(), QuestCodec.loginAccepted(var5, var3.name(), var0.quests().snapshot(var3.id()), var2.body()));
      }
    } else {
      return var2;
    }
  }
}
