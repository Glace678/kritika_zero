// 【模块职责】保存村庄出发坐标并判断返回点是否仍匹配。
// 【上游入口与下游输出】GameHandler 将原生移动报告交给 LootPositionCodec；向副本入口提供 ReturnPoint。
// 【线程模型与不变量】按当前玩家串号、角色、村庄和 sector 对齐；切换位置不沿用他人记录。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改入门或回城路径时测试不同角色、不同 sector 和缺坐标。

package org.jfzr.game;

import org.jfzr.data.dao.StageLicenseDao;
import org.jfzr.net.aoi.VillageMotionFields;
import org.jfzr.net.aoi.VillagePositionStream;
import org.jfzr.protocol.LootPositionCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class VillageReturnSync {
  private static final Logger LOG = LoggerFactory.getLogger(VillageReturnSync.class);

  private VillageReturnSync() {}

  public static void notePosition(Session clientSession, Packet packet) {
    if (packet == null || VillagePositionStream.isMovementUplink(packet.opcode())) {
      return;
    }
    if (!canNoteAuxiliaryPosition(clientSession, packet.opcode())) {
      return;
    }
    float[] anchor = clientSession.scenePosition();
    try {
      for (LootPositionCodec.Position position :
          LootPositionCodec.read(packet.opcode(), packet.body())) {
        if (position.serial() == clientSession.playerSerial()) {
          acceptAuxiliaryPosition(clientSession, packet.opcode(), anchor, position);
        }
      }
    } catch (IllegalArgumentException illegalArgumentException) {
      LOG.debug(
          "[village-return] Rejected incomplete or invalid movement report: {}",
          illegalArgumentException.getMessage());
    }
  }

  private static boolean canNoteAuxiliaryPosition(Session clientSession, int opcode) {
    return clientSession != null
        && clientSession.villageEntry()
        && clientSession.identityFrameSent()
        && clientSession.playerSerial() != 0
        && clientSession.characterId() > 0
        && clientSession.currentStage() != null
        && !clientSession.currentStage().isBlank()
        && clientSession.combatSector() != null
        && !clientSession.combatSector().isBlank()
        && LootPositionCodec.supports(opcode);
  }

  private static void acceptAuxiliaryPosition(
      Session clientSession, int opcode, float[] anchor, LootPositionCodec.Position position) {
    if (!VillageMotionFields.isWithinWorldBounds(position.x(), position.y(), position.z())) {
      LOG.warn(
          "[village-return] Rejected out-of-bounds auxiliary position op=0x{} characterId={} pos=({}, {}, {})",
          Integer.toHexString(opcode),
          clientSession.characterId(),
          position.x(),
          position.y(),
          position.z());
      return;
    }
    if (anchor == null
        || !VillageMotionFields.isWithinAuxiliaryDisplacement(
            anchor, position.x(), position.y(), position.z())) {
      LOG.warn(
          "[village-return] Rejected excessive auxiliary displacement op=0x{} characterId={} pos=({}, {}, {})",
          Integer.toHexString(opcode),
          clientSession.characterId(),
          position.x(),
          position.y(),
          position.z());
      return;
    }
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

  public static StageLicenseDao.ReturnPoint departure(Session clientSession) {
    if (clientSession == null
        || !clientSession.villageEntry()
        || !clientSession.identityFrameSent()
        || clientSession.characterId() <= 0
        || clientSession.scenePosition() == null
        || clientSession.currentStage() == null
        || clientSession.currentStage().isBlank()
        || clientSession.combatSector() == null
        || clientSession.combatSector().isBlank()) {
      return null;
    }
    if (!clientSession.villageGateEntered()) {
      float[] floatArray = clientSession.scenePosition();
      if (!VillageMotionFields.isWithinWorldBounds(floatArray)) {
        LOG.warn(
            "[village-return] Rejected out-of-bounds departure scenePosition characterId={}",
            clientSession.characterId());
        return null;
      }
      return new StageLicenseDao.ReturnPoint(
          (long) clientSession.characterId(),
          clientSession.currentStage(),
          clientSession.combatSector(),
          floatArray[0],
          floatArray[1],
          floatArray[2]);
    }
    StageLicenseDao.ReturnPoint returnPoint = clientSession.gateReturnPoint();
    if (returnPoint == null
        || returnPoint.characterId() != (long) clientSession.characterId()
        || !returnPoint.village().equals(clientSession.currentStage())
        || !returnPoint.sector().equals(clientSession.combatSector())) {
      return null;
    }
    if (!VillageMotionFields.isWithinWorldBounds(
        returnPoint.x(), returnPoint.y(), returnPoint.z())) {
      LOG.warn(
          "[village-return] Rejected out-of-bounds gate departure characterId={} pos=({}, {}, {})",
          clientSession.characterId(),
          returnPoint.x(),
          returnPoint.y(),
          returnPoint.z());
      return null;
    }
    return returnPoint;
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
    if (clientSession == null || !clientSession.villageEntry()) {
      return null;
    }
    StageLicenseDao.ReturnPoint returnPoint = clientSession.pendingVillageReturn();
    if (returnPoint == null
        || returnPoint.characterId() != destinationId
        || !returnPoint.village().equals(clientSession.currentStage())
        || !returnPoint.sector().equals(clientSession.combatSector())) {
      return null;
    }
    if (!VillageMotionFields.isWithinWorldBounds(
        returnPoint.x(), returnPoint.y(), returnPoint.z())) {
      LOG.warn(
          "[village-return] Rejected out-of-bounds destination characterId={} stage={} sector={} pos=({}, {}, {})",
          destinationId,
          returnPoint.village(),
          returnPoint.sector(),
          returnPoint.x(),
          returnPoint.y(),
          returnPoint.z());
      return null;
    }
    return returnPoint.position();
  }
}
