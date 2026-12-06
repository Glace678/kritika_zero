package org.jfzr.game;

import org.jfzr.data.dao.StageLicenseDao;
import org.jfzr.protocol.LootPositionCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.slf4j.LoggerFactory;

public final class VillageReturnSync {
  private VillageReturnSync() {
  }

  public static void notePosition(Session var0, Packet var1) {
    if (var0 != null
      && var0.villageEntry()
      && var0.identityFrameSent()
      && var0.playerSerial() != 0
      && var0.characterId() > 0
      && var0.currentStage() != null
      && var0.combatSector() != null
      && LootPositionCodec.supports(var1.opcode())) {
      try {
        for (LootPositionCodec.Position var3 : LootPositionCodec.read(var1.opcode(), var1.body())) {
          if (var3.serial() == var0.playerSerial()) {
            var0.recordVillagePosition(
              new StageLicenseDao.ReturnPoint((long)var0.characterId(), var0.currentStage(), var0.combatSector(), var3.x(), var3.y(), var3.z())
            );
            var0.scenePosition(var3.vector());
          }
        }
      } catch (IllegalArgumentException var4) {
        LoggerFactory.getLogger(VillageReturnSync.class).debug("[village-return] Rejected incomplete or invalid movement report: {}", var4.getMessage());
      }
    }
  }

  public static StageLicenseDao.ReturnPoint departure(Session var0) {
    if (!var0.villageEntry() || !var0.identityFrameSent() || var0.characterId() <= 0 || var0.scenePosition() == null) {
      return null;
    } else if (!var0.villageGateEntered()) {
      float[] var2 = var0.scenePosition();
      return new StageLicenseDao.ReturnPoint((long)var0.characterId(), var0.currentStage(), var0.combatSector(), var2[0], var2[1], var2[2]);
    } else {
      StageLicenseDao.ReturnPoint var1 = var0.gateReturnPoint();
      return var1 != null
          && var1.characterId() == (long)var0.characterId()
          && var1.village().equals(var0.currentStage())
          && var1.sector().equals(var0.combatSector())
        ? var1
        : null;
    }
  }

  public static void enterGate(Session var0) {
    if (var0 != null && var0.villageEntry() && var0.identityFrameSent() && var0.characterId() > 0) {
      var0.captureVillageGateReturn();
    }
  }

  public static float[] destination(Session var0, long var1) {
    StageLicenseDao.ReturnPoint var3 = var0.pendingVillageReturn();
    return var3 != null
        && var0.villageEntry()
        && var3.characterId() == var1
        && var3.village().equals(var0.currentStage())
        && var3.sector().equals(var0.combatSector())
      ? var3.position()
      : null;
  }
}
