package org.jfzr.game;

import java.util.Map;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.session.Session;

public final class SessionSelectionSync {
  private SessionSelectionSync() {}

  public static boolean onPacket(GameContext gameContext, Session clientSession, Packet packet) {
    switch (packet.opcode()) {
      case 4761:
        if (!clientSession.identityFrameSent()) {
          return false;
        }

        gameContext.sendPacket(
            clientSession, gameContext.loginFrames().allowSwitchChannel(clientSession));
        return true;
      case 53506:
        requireEmpty(packet.body());
        if (clientSession.characterId() > 0) {
          MonsterExperienceSync.drain(gameContext, clientSession);
        }

        reset(clientSession);
        gameContext.sendPacket(
            clientSession, new Packet(9558, new PacketWriter().u32(0L).toByteArray()));
        return true;
      case 63239:
        requireEmpty(packet.body());
        gameContext.sendPacket(clientSession, gameContext.loginFrames().channelList());
        return true;
      default:
        return false;
    }
  }

  private static void requireEmpty(byte[] inputPayload) {
    if (inputPayload.length != 0 && inputPayload.length != 3) {
      throw new IllegalArgumentException("Unexpected native selection request payload");
    }
  }

  public static void reset(Session clientSession) {
    clientSession.gate().discard("deselect previous role");
    clientSession.characterId(-1);
    clientSession.playerSelected(false);
    clientSession.playerSerial(0);
    clientSession.identityFrameSent(false);
    clientSession.sceneIdentity(null);
    clientSession.scenePosition(null);
    clientSession.sceneDirection(null);
    clientSession.equipmentSnapshot(null);
    clientSession.equipmentPublishedRevision(null);
    clientSession.actorStatusPublishedRevision(null);
    clientSession.actorStatusValues(Map.of());
    clientSession.equipmentListRevisions().clear();
    clientSession.currentStage(null);
    clientSession.combatSector(null);
    clientSession.entrySector(null);
    clientSession.villageEntry(false);
    clientSession.villageASent(false);
    clientSession.villageCSent(false);
    clientSession.tutorialASent(false);
    clientSession.nextStageEntry(false);
    clientSession.enter151Pending(false);
    clientSession.postEnterSent(false);
    clientSession.round1TailSent(false);
    clientSession.loadRound(0);
    clientSession.availableAllScanned(false);
    clientSession.sectorResetStage(null);
    clientSession.clearedSectors().clear();
    clientSession.pendingReopenGate(null);
    clientSession.pendingSectorTail(null);
    clientSession.pendingSectorName(null);
    clientSession.pendingSpawnBodies(null);
    clientSession.pendingLoadEndBody(null);
    clientSession.changeSectorLoadEndSent(false);
    clientSession.clearWaveAckCounts();
    clientSession.resetQuestActors();
    clientSession.combatPlayerHp(-1.0);
    clientSession.stageLicenseWires(-1L, Map.of());
    clientSession.dungeonDifficulty(1);
  }
}
