package org.jfzr.game;

import java.util.Map;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.session.AccountRegistry;
import org.jfzr.session.Session;

public final class SessionSelectionSync {
  private SessionSelectionSync() {
  }

  public static boolean onPacket(GameContext var0, Session var1, Packet var2) {
    switch (var2.opcode()) {
      case 4761:
        if (!var1.identityFrameSent()) {
          return false;
        }

        AccountRegistry.login(var1.account());
        var0.sendPacket(var1, var0.loginFrames().allowSwitchChannel(var1));
        return true;
      case 53506:
        requireEmpty(var2.body());
        if (var1.characterId() > 0) {
          MonsterExperienceSync.drain(var0, var1);
        }

        reset(var1);
        var0.sendPacket(var1, new Packet(9558, new PacketWriter().u32(0L).toByteArray()));
        return true;
      case 63239:
        requireEmpty(var2.body());
        var0.sendPacket(var1, var0.loginFrames().channelList());
        return true;
      default:
        return false;
    }
  }

  private static void requireEmpty(byte[] var0) {
    if (var0.length != 0 && var0.length != 3) {
      throw new IllegalArgumentException("Unexpected native selection request payload");
    }
  }

  public static void reset(Session var0) {
    var0.gate().discard("deselect previous role");
    var0.characterId(-1);
    var0.playerSelected(false);
    var0.playerSerial(0);
    var0.identityFrameSent(false);
    var0.sceneIdentity(null);
    var0.scenePosition(null);
    var0.sceneDirection(null);
    var0.equipmentSnapshot(null);
    var0.equipmentPublishedRevision(null);
    var0.actorStatusPublishedRevision(null);
    var0.actorStatusValues(Map.of());
    var0.equipmentListRevisions().clear();
    var0.currentStage(null);
    var0.combatSector(null);
    var0.entrySector(null);
    var0.villageEntry(false);
    var0.villageASent(false);
    var0.villageCSent(false);
    var0.tutorialASent(false);
    var0.nextStageEntry(false);
    var0.enter151Pending(false);
    var0.postEnterSent(false);
    var0.round1TailSent(false);
    var0.loadRound(0);
    var0.availableAllScanned(false);
    var0.sectorResetStage(null);
    var0.clearedSectors().clear();
    var0.pendingReopenGate(null);
    var0.pendingSectorTail(null);
    var0.pendingSectorName(null);
    var0.pendingSpawnBodies(null);
    var0.pendingLoadEndBody(null);
    var0.changeSectorLoadEndSent(false);
    var0.clearWaveAckCounts();
    var0.resetQuestActors();
    var0.combatPlayerHp(-1.0);
    var0.stageLicenseWires(-1L, Map.of());
    var0.dungeonDifficulty(1);
  }
}
