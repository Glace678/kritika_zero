package org.jfzr.game;

import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.StageInfoDao;
import org.jfzr.data.dao.StageLicenseDao;
import org.jfzr.protocol.CombatHandler;
import org.jfzr.protocol.ItemHash;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.QuestCodec;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;

public final class TownTravelSync {
  private TownTravelSync() {
  }

  public static boolean onPacket(GameContext var0, Session var1, Packet var2) {
    if (var2.opcode() != 60968 && var2.opcode() != 59232) {
      return false;
    } else {
      String var3;
      try {
        PacketReader var4 = new PacketReader(var2.body());
        String var5 = QuestCodec.readString(var4);
        if (var4.remaining() != 0 && var4.remaining() != 3) {
          throw new IllegalArgumentException("Unexpected town request tail");
        }

        if (var2.opcode() == 60968) {
          StageInfoDao.Destination var6 = var0.stageInfos().destination(var1.currentStage(), var1.combatSector(), var5);
          var3 = var6 == null ? null : var6.stageId();
        } else {
          var3 = var5;
        }
      } catch (RuntimeException var7) {
        fail(var0, var1, var2.opcode(), "\u57ce\u9547\u4f20\u9001\u8bf7\u6c42\u65e0\u6548");
        return true;
      }

      CharacterDao.Character var8 = var0.characters().findById((long)var1.characterId());
      StageLicenseDao.Stage var9 = var3 == null ? null : var0.stageLicenses().stageByHash(ItemHash.of(var3));
      if (var8 != null
        && var1.villageEntry()
        && var9 != null
        && "VILLAGE".equals(var9.type())
        && !var0.stageLicenses().refresh(var8.id()).stream().noneMatch(var1x -> var1x.stageId().equals(var9.id()))) {
        String var10 = var0.stageInfos().startingSector(var3);
        var1.resetQuestActors();
        var1.pendingVillageReturn(null);
        var1.dungeonRunId(null);
        var1.dungeonRunStartedAtMillis(0L);
        var1.villageASent(false);
        var1.villageCSent(false);
        var1.identityFrameSent(false);
        var1.loadRound(0);
        var1.postEnterSent(false);
        var1.round1TailSent(false);
        var1.nextStageEntry(false);
        var1.sceneIdentity(null);
        var1.scenePosition(null);
        var1.sceneDirection(null);
        var1.sectorResetStage(null);
        var1.clearedSectors().clear();
        var1.pendingSectorTail(null);
        var1.pendingSectorName(null);
        var1.pendingLoadEndBody(null);
        var1.pendingSpawnBodies(null);
        var1.pendingReopenGate(null);
        var1.changeSectorLoadEndSent(false);
        var1.currentStage(var3);
        var1.combatSector(var10);
        var1.combatBossSector(false);
        CombatHandler.resetSectorClear();
        var0.progress().recordVillageEnter(var8.id(), var3);
        if (var2.opcode() == 59232) {
          var0.sendPacket(var1, new Packet(58399, new PacketWriter().u32(0L).toByteArray()));
        }

        var0.sendPacket(var1, new Packet(18557, reply(0, var3, var10)));
        return true;
      } else {
        fail(
          var0,
          var1,
          var2.opcode(),
          "\u5c1a\u672a\u89e3\u9501\u8be5\u57ce\u9547" + (var9 == null ? "" : "\uff0c\u6240\u9700\u7b49\u7ea7\uff1a" + var9.minimumLevel())
        );
        return true;
      }
    }
  }

  private static void fail(GameContext var0, Session var1, int var2, String var3) {
    var0.sendPacket(var1, new Packet(3695, RoleListBuilder.wstr(var3)));
    if (var2 == 59232) {
      var0.sendPacket(var1, new Packet(58399, new PacketWriter().u32(5L).toByteArray()));
    } else {
      var0.sendPacket(var1, new Packet(18557, reply(1, "", "")));
    }
  }

  public static byte[] reply(int var0, String var1, String var2) {
    return new PacketWriter()
      .u32((long)var0)
      .bytes(RoleListBuilder.wstr(var1))
      .bytes(RoleListBuilder.wstr(var2))
      .u32(System.currentTimeMillis())
      .u8(0)
      .fieldTag("BlockExpiration")
      .fieldTag("Apple::DateTime")
      .u64(0L)
      .toByteArray();
  }
}
