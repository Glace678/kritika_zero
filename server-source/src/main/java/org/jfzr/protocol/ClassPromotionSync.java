package org.jfzr.protocol;

import java.util.List;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.CharacterPromotionDao;
import org.jfzr.game.GameContext;
import org.jfzr.session.Session;

public final class ClassPromotionSync {
  private ClassPromotionSync() {
  }

  public static byte[] classChanged(String var0, String var1, String var2) {
    return new PacketWriter()
      .bytes(RoleListBuilder.wstr(var0))
      .u32(8L)
      .bytes(RoleListBuilder.wstr(var2))
      .bytes(RoleListBuilder.wstr(var1))
      .u32(0L)
      .toByteArray();
  }

  public static void publish(GameContext var0, Session var1, CharacterPromotionDao.Change var2) {
    if (var2 != null) {
      CharacterDao.Character var3 = var0.characters().findById((long)var1.characterId());
      if (var3 != null) {
        int var4 = Integer.parseInt(var0.stageInfos().setting("promotion.skill_tab_index"));

        for (String var6 : var2.removedSkills()) {
          if (var1.playerSerial() != 0) {
            var0.sendPacket(var1, new Packet(6821, skillLevel(var6, 0, var1.playerSerial(), var4)));
          }
        }

        var0.sendRaw(var1, new Packet(9317, classChanged(var3.name(), var2.oldClass(), var2.newClass())));

        for (String var10 : (java.lang.Iterable<String>)(java.lang.Iterable<?>)(var1.playerSerial() == 0 ? List.of() : var2.grantedSkills())) {
          byte[] var7 = skillLevel(var10, 1, var1.playerSerial(), var4);
          var0.sendPacket(var1, new Packet(6821, var7));
        }

        for (int var11 : var2.oldSlots()) {
          var0.sendPacket(var1, new Packet(6267, QuickSlotBuilder.build(var11, "SKILL", null)));
        }

        SkillGrowthSync.publish(var0, var1);
        var0.classSkills()
          .slotOrderMap(var3.id())
          .forEach((var2x, var3x) -> var0.sendPacket(var1, new Packet(6267, QuickSlotBuilder.build(var2x, "SKILL", var3x))));
        var0.sendRaw(var1, new Packet(9317, ProgressionSync.playerInfo(var3.name(), 2, (long)var2.newSp(), (long)var2.oldSp(), 0)));
        var1.actorStatusPublishedRevision(null);
        ActorEquipmentStatusSync.publish(var0, var1);
      }
    }
  }

  public static byte[] skillLevel(byte[] var0, String var1, int var2, int var3, int var4) {
    return skillLevel(var1, var2, var3, var4);
  }

  public static byte[] skillLevel(String var0, int var1, int var2, int var3) {
    return ActorInventoryNativeCodec.skillLevel(var0, var1, var2, var3, false);
  }
}
