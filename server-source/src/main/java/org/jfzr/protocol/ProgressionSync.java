package org.jfzr.protocol;

import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.CharacterProgressionDao;
import org.jfzr.game.GameContext;
import org.jfzr.game.StageLicenseSync;
import org.jfzr.session.Session;

public final class ProgressionSync {
  public static final int LEVEL = 0;
  public static final int XP = 1;
  public static final int SP = 2;
  public static final int GOLD = 3;
  public static final int QUEST_CAUSE = 8;
  public static final int XP_QUEST_CAUSE = 3;
  public static final int XP_NPC_CAUSE = 1;

  private ProgressionSync() {
  }

  public static byte[] playerInfo(String var0, int var1, long var2, long var4, int var6) {
    if (var1 == 1) {
      throw new IllegalArgumentException("XP requires ExpReportData JSON; use experience()");
    } else {
      return new PacketWriter()
        .bytes(RoleListBuilder.wstr(var0))
        .u32((long)var1)
        .bytes(RoleListBuilder.wstr(Long.toString(var2)))
        .bytes(RoleListBuilder.wstr(Long.toString(var4)))
        .u32((long)var6)
        .toByteArray();
    }
  }

  public static byte[] experience(String var0, long var1, long var3, int var5) {
    return new PacketWriter()
      .bytes(RoleListBuilder.wstr(var0))
      .u32(1L)
      .bytes(RoleListBuilder.wstr(Long.toString(var1)))
      .bytes(RoleListBuilder.wstr(ExpReportCodec.encode(var3)))
      .u32((long)var5)
      .toByteArray();
  }

  public static boolean isCapturedExperience(GameContext var0, Session var1, Packet var2) {
    if (var2.opcode() == 9317 && var1.characterId() > 0) {
      PacketReader var3 = new PacketReader(var2.body());
      String var4 = QuestCodec.readString(var3);
      if (var3.u32() != 1L) {
        return false;
      } else {
        CharacterDao.Character var5 = var0.characters().findById((long)var1.characterId());
        return var5 != null && var5.name().equals(var4);
      }
    } else {
      return false;
    }
  }

  public static Packet rewrite(GameContext var0, Session var1, Packet var2) {
    if (var2.opcode() == 15724) {
      PacketReader var11 = new PacketReader(var2.body());
      String var12 = QuestCodec.readString(var11);
      String var13 = QuestCodec.readString(var11);
      CharacterDao.Character var14 = var0.characters().findByLoginAndName(var12, var13);
      if (var14 == null) {
        return var2;
      } else {
        int var15 = var11.position();
        if (var2.body().length < var15 + 12) {
          throw new IllegalArgumentException("Short DynamicPlayerInfo");
        } else {
          byte[] var16 = (byte[])var2.body().clone();
          put32(var16, var15 + 4, (long)var14.level());
          put32(var16, var15 + 8, var14.exp());
          return new Packet(var2.opcode(), var16);
        }
      }
    } else if (var2.opcode() == 9317 && var1.characterId() > 0) {
      PacketReader var3 = new PacketReader(var2.body());
      String var4 = QuestCodec.readString(var3);
      int var5 = (int)var3.u32();
      if (var5 >= 0 && var5 <= 2) {
        CharacterDao.Character var6 = var0.characters().findById((long)var1.characterId());
        if (var6 != null && var6.name().equals(var4)) {
          QuestCodec.readString(var3);
          QuestCodec.readString(var3);
          int var7 = (int)var3.u32();
          CharacterProgressionDao.State var8 = var0.progression().state(var6.id());
          long var9 = var5 == 0 ? (long)var8.level() : (var5 == 1 ? var8.exp() : (long)var8.skillPoints());
          return var5 == 1 ? var2 : new Packet(var2.opcode(), playerInfo(var4, var5, var9, var9, var7));
        } else {
          return var2;
        }
      } else {
        return var2;
      }
    } else {
      return var2;
    }
  }

  public static void afterPacket(GameContext var0, Session var1, Packet var2) {
    if (var2.opcode() == 7641 && var1.characterId() > 0) {
      CharacterDao.Character var3 = var0.characters().findById((long)var1.characterId());
      if (var3 != null) {
        CharacterProgressionDao.State var4 = var0.progression().state((long)var1.characterId());
        var0.sendRaw(var1, new Packet(9317, playerInfo(var3.name(), 2, (long)var4.skillPoints(), (long)var4.skillPoints(), 0)));
        SkillGrowthSync.publish(var0, var1);
      }
    }
  }

  public static void publish(GameContext var0, Session var1, CharacterProgressionDao.Change var2) {
    publish(var0, var1, var2, 3);
  }

  public static void publish(GameContext var0, Session var1, CharacterProgressionDao.Change var2, int var3) {
    CharacterDao.Character var4 = var0.characters().findById((long)var1.characterId());
    if (var4 != null) {
      CharacterProgressionDao.State var5 = var2.before();
      CharacterProgressionDao.State var6 = var2.after();
      if (var6.level() != var5.level()) {
        var0.sendRaw(var1, new Packet(9317, playerInfo(var4.name(), 0, (long)var6.level(), (long)var5.level(), 0)));
      }

      if (var2.applied() && var2.amount() > 0L) {
        var0.sendRaw(var1, new Packet(9317, experience(var4.name(), var6.exp(), var2.amount(), var3)));
      }

      var0.sendRaw(var1, new Packet(9317, playerInfo(var4.name(), 2, (long)var6.skillPoints(), (long)var5.skillPoints(), 0)));
      if (var6.level() != var5.level()) {
        if (org.jfzr.game.StarterQuestSync.eligibleTransition(var0,var1)) new org.jfzr.game.QuestSync(var0).restore(var1);
        SkillGrowthSync.publish(var0, var1);
        InventoryCapacitySync.publish(var0, var1);
        ActorEquipmentStatusSync.publish(var0, var1);
        StageLicenseSync.publish(var0, var1);
      }
    }
  }

  private static void put32(byte[] var0, int var1, long var2) {
    for (int var4 = 0; var4 < 4; var4++) {
      var0[var1 + var4] = (byte)((int)(var2 >>> 8 * var4));
    }
  }
}
