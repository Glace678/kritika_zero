package org.jfzr.game;

import org.jfzr.data.dao.StageLicenseDao;
import org.jfzr.protocol.LootPositionCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.slf4j.LoggerFactory;

public final class VillageReturnSync {
  private VillageReturnSync() {}

  public static void notePosition(Session clientSession, Packet packet) {
    if (clientSession != null
        && clientSession.villageEntry()
        && clientSession.identityFrameSent()
        && clientSession.playerSerial() != 0
        && clientSession.characterId() > 0
        && clientSession.currentStage() != null
        && clientSession.combatSector() != null
        && LootPositionCodec.supports(packet.opcode())) {
      try {
        for (LootPositionCodec.Position position :
            LootPositionCodec.read(packet.opcode(), packet.body())) {
          if (position.serial() == clientSession.playerSerial()) {
            clientSession.recordVillagePosition(
                new StageLicenseDao.ReturnPoint(
                    (long) clientSession.characterId(),
                    clientSession.currentStage(),
                    clientSession.combatSector(),
                    position.x(),
                    position.y(),
                    position.z()));
            clientSession.scenePosition(position.vector());
          }
        }
      } catch (IllegalArgumentException illegalArgumentException) {
        LoggerFactory.getLogger(VillageReturnSync.class)
            .debug(
                "[village-return] Rejected incomplete or invalid movement report: {}",
                illegalArgumentException.getMessage());
      }
    }
  }

  public static StageLicenseDao.ReturnPoint departure(Session clientSession) {
    if (!clientSession.villageEntry()
        || !clientSession.identityFrameSent()
        || clientSession.characterId() <= 0
        || clientSession.scenePosition() == null) {
      return null;
    } else if (!clientSession.villageGateEntered()) {
      float[] floatArray = clientSession.scenePosition();
      return new StageLicenseDao.ReturnPoint(
          (long) clientSession.characterId(),
          clientSession.currentStage(),
          clientSession.combatSector(),
          floatArray[0],
          floatArray[1],
          floatArray[2]);
    } else {
      StageLicenseDao.ReturnPoint returnPoint = clientSession.gateReturnPoint();
      return returnPoint != null
              && returnPoint.characterId() == (long) clientSession.characterId()
              && returnPoint.village().equals(clientSession.currentStage())
              && returnPoint.sector().equals(clientSession.combatSector())
          ? returnPoint
          : null;
    }
  }

  public static void enterGate(Session clientSession) {
    if (clientSession != null
        && clientSession.villageEntry()
        && clientSession.identityFrameSent()
        && clientSession.characterId() > 0) {
      clientSession.captureVillageGateReturn();
    }
  }

  public static float[] destination(Session clientSession, long destinationId) {
    StageLicenseDao.ReturnPoint returnPoint = clientSession.pendingVillageReturn();
    return returnPoint != null
            && clientSession.villageEntry()
            && returnPoint.characterId() == destinationId
            && returnPoint.village().equals(clientSession.currentStage())
            && returnPoint.sector().equals(clientSession.combatSector())
        ? returnPoint.position()
        : null;
  }
}
