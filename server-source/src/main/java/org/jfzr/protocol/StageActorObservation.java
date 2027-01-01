// 【模块职责】从真实演员帧登记人物和 NPC，并对外发送只读观察。
// 【上游入口与下游输出】从 StageRoom 的房间对象接入，继续使用原有协议、公式表和结算器。
// 【线程模型与不变量】实时房间保留所有者事件循环；离线模式使用同一房间监视器，不以领域对象替代原锁。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更须核对房间所有权、重复帧与重置代次，不能预判玩家输入。
package org.jfzr.protocol;

import org.jfzr.session.Session;
import static org.jfzr.protocol.CombatHandler.log;

final class StageActorObservation {
  static int playerSerial(StageCombatState room) {
    if (!room.detached) {
      return room.playerSerial;
    }
    synchronized (room) {
      return room.playerSerial;
    }
  }

  static void noteFrame(
      StageCombatState room, Session clientSession, int frameIndex, int opcode, byte[] frameBody) {
    if (frameBody == null || frameBody.length < 8) {
      return;
    }
    if (room.detached) {
      synchronized (room) {
        noteActorFrame(room, clientSession, frameIndex, opcode, frameBody);
      }
      return;
    }
    if (opcode == 7641) {
      room.monsterHealth.requireOwner();
      noteLocalPlayerIdentity(room, frameIndex, frameBody);
      return;
    }
    if (opcode == 27988 || opcode == 63236) {
      StageCombatCoordinator.requireLiveRoomOwner(room, clientSession);
      noteActorFrame(room, clientSession, frameIndex, opcode, frameBody);
    }
  }

  static void noteActorFrame(
      StageCombatState room, Session clientSession, int frameIndex, int opcode, byte[] frameBody) {
    switch (opcode) {
      case 7641:
        noteLocalPlayerIdentity(room, frameIndex, frameBody);
        break;
      case 27988:
        room.monsterHealth.requireOwner();
        noteNamedNpcFrame(room, clientSession, frameIndex, frameBody);
        break;
      case 63236:
        room.monsterHealth.requireOwner();
        noteBaseMonsterFrame(room, clientSession, frameIndex, frameBody);
        break;
    }
  }

  static void noteLocalPlayerIdentity(StageCombatState room, int frameIndex, byte[] frameBody) {
    int localPlayerSerial = StageCombatWire.readU32(frameBody, 4);
    if (localPlayerSerial != 0 && localPlayerSerial != room.playerSerial) {
      room.playerSerial = localPlayerSerial;
      if (room.detachedWaveReplies != null) {
        room.detachedWaveReplies.owner = localPlayerSerial;
      }
      log.info("[combat] ★身份帧(0x1DD9 帧{}) 采到本机玩家 Serial={}", frameIndex, localPlayerSerial);
    }
  }

  static void noteNamedNpcFrame(
      StageCombatState room, Session clientSession, int frameIndex, byte[] frameBody) {
    int npcOffset = StageCombatWire.skipFourWstr(frameBody);
    if (npcOffset < 0 || npcOffset + 72 > frameBody.length) {
      log.warn(
          "[combat] 0x6D54 \u5e03\u5c40\u5f02\u5e38 len={}\uff0c\u8df3\u8fc7\u91c7\u96c6",
          frameBody.length);
      return;
    }
    int currentNpcSerial = StageCombatWire.readU32(frameBody, npcOffset);
    if (currentNpcSerial == 0) {
      return;
    }
    int ownerSerial = StageCombatWire.readU32(frameBody, npcOffset + 12);
    String npcId = StageCombatWire.npcIdOf(frameBody);
    String previousFrame = room.roster.namesBySerial.put(currentNpcSerial, "frame#" + frameIndex);
    if (clientSession != null) {
      clientSession.questNpc(currentNpcSerial, npcId);
    }

    room.roster.registerAlive(currentNpcSerial, npcId);
    if (clientSession == null && npcId.startsWith("GoblinFrontier")) {
      StageSettlementCoordinator.setBossSerial(room, currentNpcSerial);
    }

    if (clientSession != null) {
      float posX = StageCombatWire.readF32(frameBody, npcOffset + 52);
      float posZ = StageCombatWire.readF32(frameBody, npcOffset + 56);
      float dirX = StageCombatWire.readF32(frameBody, npcOffset + 60);
      float dirZ = StageCombatWire.readF32(frameBody, npcOffset + 68);
      double knownY = StageCombatCoordinator.knownSessionHeight(clientSession, currentNpcSerial);
      float posY = Double.isFinite(knownY) ? (float) knownY : 0.0f;
      if (isValidSpawnPosition(posX, posY, posZ)) {
        room.geometry.npc(
            currentNpcSerial,
            new org.jfzr.combat.EncounterGeometry.Pose(posX, posZ, dirX, dirZ));
        float[] spawnPos = new float[] {posX, posY, posZ};
        room.roster.recordValidPosition(currentNpcSerial, spawnPos);
        if (clientSession.lootPosition(currentNpcSerial) == null) {
          clientSession.lootPosition(currentNpcSerial, spawnPos);
        }
        StageCombatCoordinator.registerNpcPose(
            room,
            currentNpcSerial,
            posX,
            knownY,
            posZ,
            dirX,
            dirZ);
      }
    }

    StageCombatLoadout.bindSpawn(room,
        clientSession,
        currentNpcSerial,
        npcId,
        frameBody,
        npcOffset + 16,
        npcOffset + 28,
        npcOffset + 44);
    noteNamedNpcHealth(room,
        clientSession,
        frameIndex,
        frameBody,
        npcOffset,
        currentNpcSerial,
        ownerSerial,
        npcId,
        previousFrame);
  }

  static void noteNamedNpcHealth(StageCombatState room,
      Session clientSession,
      int frameIndex,
      byte[] frameBody,
      int npcOffset,
      int currentNpcSerial,
      int ownerSerial,
      String npcId,
      String previousFrame) {
    long maximum = StageCombatWire.readU64(frameBody, npcOffset + 28);
    long current = StageCombatWire.readU64(frameBody, npcOffset + 16);
    if (maximum <= 0 && clientSession == null) {
      // A detached room may lack bound spawn stats; a live room must use its own values.
      maximum = WaveSpawner.hpOf(npcId);
      current = maximum;
    }
    if (maximum > 0) {
      room.monsterHealth.setMaximum(currentNpcSerial, (double) maximum);
      log.info(
          "[combat] 采集到波次/具名 NPC Serial={} npc={} 类型={} Hp={} MaxHp={} owner={}"
              + " pos=({},{}) (0x6D54 帧{})",
          new Object[] {
            currentNpcSerial,
            npcId,
            NpcClassifier.kindOf(npcId),
            (double) current,
            (double) maximum,
            ownerSerial,
            StageCombatWire.readF32(frameBody, npcOffset + 52),
            StageCombatWire.readF32(frameBody, npcOffset + 56),
            frameIndex
          });
    } else if (previousFrame == null) {
      log.info(
          "[combat] 采集到波次/具名 NPC Serial={} npc={}（没有已核实的最大血量）owner={} (0x6D54 帧{})",
          new Object[] {currentNpcSerial, npcId, ownerSerial, frameIndex});
    }
  }

  static void noteBaseMonsterFrame(
      StageCombatState room, Session clientSession, int frameIndex, byte[] frameBody) {
    int spawnSerial = StageCombatWire.readU32(frameBody, 4);
    if (spawnSerial == 0) {
      return;
    }
    int regionIndex = StageCombatWire.readU32(frameBody, 0);
    room.roster.registryIndex.put(spawnSerial, regionIndex);
    String npcIdentity =
        clientSession == null
            ? StageCombatWire.baseNpc(room.sectors.sectorOf(clientSession), regionIndex)
            : clientSession.questNpcId(spawnSerial);
    String previousBinding = room.roster.namesBySerial.put(spawnSerial, "frame#" + frameIndex);
    if (clientSession == null || !clientSession.isTrialMentor(spawnSerial)) {
      room.roster.registerAlive(spawnSerial, npcIdentity);
    }

    if (clientSession != null) {
      room.geometry.base(room.combatDb, clientSession, spawnSerial, regionIndex);
      syncBaseMonsterPose(room, clientSession, spawnSerial);
    }

    StageCombatLoadout.bindSpawn(room, clientSession, spawnSerial, npcIdentity, frameBody, 28, 20, -1);
    long baseMaxHp = StageCombatWire.readU64(frameBody, 20);
    long baseCurrentHp = StageCombatWire.readU64(frameBody, 28);
    if (baseMaxHp > 0L) {
      room.monsterHealth.setMaximum(spawnSerial, (double) baseMaxHp);
    }

    if (previousBinding == null) {
      log.info(
          "[combat] 采集到怪物 Serial={} Hp={} MaxHp={} regIdx={} npc={} 类型={} (0xF704 帧{})",
          new Object[] {
            spawnSerial,
            baseCurrentHp,
            baseMaxHp,
            regionIndex,
            npcIdentity,
            NpcClassifier.kindOf(npcIdentity),
            frameIndex
          });
    }
  }

  private static void syncBaseMonsterPose(
      StageCombatState room, Session clientSession, int spawnSerial) {
    var basePose = room.geometry.enemyPose(spawnSerial);
    if (basePose == null) {
      StageCombatCoordinator.registerNpcBase(room, clientSession, spawnSerial);
      return;
    }
    double knownY = StageCombatCoordinator.knownSessionHeight(clientSession, spawnSerial);
    float posX = (float) basePose.x();
    float posY = Double.isFinite(knownY) ? (float) knownY : 0.0f;
    float posZ = (float) basePose.z();
    if (isValidSpawnPosition(posX, posY, posZ)) {
      float[] spawnPos = new float[] {posX, posY, posZ};
      room.roster.recordValidPosition(spawnSerial, spawnPos);
      if (clientSession.lootPosition(spawnSerial) == null) {
        clientSession.lootPosition(spawnSerial, spawnPos);
      }
    }
    StageCombatCoordinator.registerNpcPose(
        room, spawnSerial, basePose.x(), knownY, basePose.z(), basePose.dx(), basePose.dz());
  }

  private static boolean isValidSpawnPosition(float x, float y, float z) {
    return Float.isFinite(x)
        && Float.isFinite(y)
        && Float.isFinite(z)
        && (x != 0.0f || y != 0.0f || z != 0.0f);
  }

  static void observeStage(StageCombatState room, org.jfzr.world.stage.StageObservation.Row row) {
    room.monsterHealth.requireOwner();
    room.geometry.inspectPosition(row);
    int count = room.sectors.alive.size();
    row.total(count);
    if (count > 128) {
      return;
    }
    for (int serial : room.sectors.alive.keySet()) {
      row.select(serial);
    }
    for (int slot = 0; slot < org.jfzr.world.stage.StageObservation.SLOTS; slot++) {
      int serial = row.serial(slot);
      if (serial == 0) {
        break;
      }
      row.values(slot, room.monsterHealth.maximum(serial), room.monsterHealth.remaining(serial),
          room.toughness.observedGauge(serial));
    }
  }
}
