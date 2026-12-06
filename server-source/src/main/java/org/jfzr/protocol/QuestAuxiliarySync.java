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
  private static final Map<Session, Set<String>> published = Collections.synchronizedMap(new WeakHashMap<>());

  private QuestAuxiliarySync() {
  }

  static void restoredUnlocks(Session var0, long var1, Collection<String> var3) {
    Set var4 = published.computeIfAbsent(var0, var0x -> new HashSet<>());

    for (String var6 : var3) {
      var4.add(var1 + ":slot:" + var6);
    }
  }

  public static void publish(GameContext var0, Session var1) {
    if (var1.characterId() > 0) {
      QuestAuxiliaryDao var2 = new QuestAuxiliaryDao(var0.database());
      Set var3 = published.computeIfAbsent(var1, var0x -> new HashSet<>());

      for (QuestAuxiliaryDao.Title var5 : var2.titles((long)var1.characterId(), "")) {
        String var6 = var1.characterId() + ":title:" + var5.oid();
        if (!var3.contains(var6)) {
          var0.sendPacket(var1, new Packet(9141, QuestAuxiliaryCodec.activeTitle(var5)));
          var3.add(var6);
        }
      }

      for (Entry var10 : var2.unlocked((long)var1.characterId()).entrySet()) {
        String var12 = var1.characterId() + ":slot:" + (String)var10.getKey();
        if (!var3.contains(var12)) {
          var0.sendPacket(var1, new Packet(62302, QuestAuxiliaryCodec.unlocked((Integer)var10.getValue())));
          var3.add(var12);
        }
      }

      CharacterDao.Character var9 = var0.characters().findById((long)var1.characterId());
      if (var9 != null) {
        long var11 = var2.statuses(var9.id()).getOrDefault("TierAttackPower", 0L);
        String var7 = var9.id() + ":tier:" + var11;
        if (!var3.contains(var7)) {
          var0.sendRaw(var1, new Packet(9317, ProgressionSync.playerInfo(var9.name(), 27, var11, var11, 0)));
          var3.add(var7);
          ActorEquipmentStatusSync.publish(var0, var1);
        }
      }
    }
  }
}
