// 【模块职责】按原波次表选择、生成并确认该房间自己的刷怪记录。
// 【上游入口与下游输出】从 StageRoom 的房间对象接入，继续使用原有协议、公式表和结算器。
// 【线程模型与不变量】实时房间保留所有者事件循环；离线模式使用同一房间监视器，不以领域对象替代原锁。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更须核对房间所有权、重复帧与重置代次，不能预判玩家输入。
package org.jfzr.protocol;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;
import static org.jfzr.protocol.StageCombatState.log;

final class StageWaveSession {
  static List<int[]> planAdditionalNpcPop(StageCombatState room,
      byte[] payload, List<SdbSectorReader.WaveGroup> candidates) {
    List<int[]> entries = new ArrayList<>();
    if (payload == null || payload.length < 12) {
      log.info("[combat] 0x59CB \u8fc7\u77ed len={}", payload == null ? 0 : payload.length);
      return entries;
    }
    int u32 = StageCombatWire.readU32(payload, 0);
    int currentU32 = StageCombatWire.readU32(payload, 4);
    if (room.detachedWaveReplies == null || candidates == null || candidates.isEmpty()
        || room.detachedWaveReplies.owner == 0 || room.formulas == null) {
      return List.of();
    }
    SdbSectorReader.WaveGroup waveGroup = findAdditionalWave(candidates, u32, currentU32);
    if (waveGroup == null) {
      log.info("[combat] ★0x59CB 组={} 在 DB 波次表中不存在，仅回执", u32);
      return entries;
    }
    var selected = selectAdditionalWaveEntries(waveGroup, u32);
    if (!selected.isEmpty() && spawnWave(room, entries, selected)) {
      replyF8ec(room, u32, currentU32);
    }
    return entries;
  }

  static SdbSectorReader.WaveGroup findAdditionalWave(
      List<SdbSectorReader.WaveGroup> candidates, int triggerIndex, int infoIndex) {
    SdbSectorReader.WaveGroup match = null;
    for (var group : candidates) {
      if (group.triggerIndex() != triggerIndex || group.infoIndex() != infoIndex) {
        continue;
      }
      if (match != null) {
        return null;
      }
      match = group;
    }
    return match;
  }

  static List<SdbSectorReader.WaveEntry> selectAdditionalWaveEntries(
      SdbSectorReader.WaveGroup waveGroup, int u32) {
    List<SdbSectorReader.WaveEntry> currentEntries = waveGroup.entries();
    List<SdbSectorReader.WaveEntry> selectedEntries = new ArrayList<>();
    if (currentEntries.size() > 1 && hasWeights(currentEntries)) {
      double nextDouble = ThreadLocalRandom.current().nextDouble();
      double weightSum = 0.0;
      int selectedIndex = currentEntries.size() - 1;

      for (int candidateIndex = 0; candidateIndex < currentEntries.size(); candidateIndex++) {
        weightSum += currentEntries.get(candidateIndex).rate();
        if (nextDouble < weightSum) {
          selectedIndex = candidateIndex;
          break;
        }
      }

      selectedEntries.add(currentEntries.get(selectedIndex));
      log.info(
          "[combat] \u26050x59CB \u7ec4{} \u52a0\u6743\u62bd\u7b7e r={} \u2192 regIdx={} ({})",
          new Object[] {
            u32,
            String.format("%.3f", nextDouble),
            currentEntries.get(selectedIndex).registryIndex(),
            currentEntries.get(selectedIndex).npcId()
          });
    } else {
      selectedEntries.addAll(currentEntries);
      log.info(
          "[combat] \u26050x59CB \u7ec4{} \u5168\u5237 {} \u6761\uff08DB \u63a8\u5bfc\uff09",
          u32,
          currentEntries.size());
    }

    return selectedEntries;
  }

  static boolean hasWeights(List<SdbSectorReader.WaveEntry> candidates) {
    for (SdbSectorReader.WaveEntry waveEntry : candidates) {
      if (waveEntry.rate() < 1.0) {
        return true;
      }
    }

    return false;
  }

  static boolean spawnWave(StageCombatState room, List<int[]> packets, List<SdbSectorReader.WaveEntry> actors) {
    var health = new ArrayList<Long>();
    for (var actor : actors) {
      var definition = room.formulas.get(actor.npcId());
      if (definition.isEmpty() || definition.get().maxHp() <= 0 || actor.registryIndex() < 0) {
        return false;
      }
      health.add(definition.get().maxHp());
    }
    for (int i = 0; i < actors.size(); i++) {
      int serial = room.nextWaveSerial();
      int index = actors.get(i).registryIndex();
      long maximum = health.get(i);
      byte[] body = StageCombatWire.buildCreatePopInfoNpc(index, serial, room.detachedWaveReplies.owner, maximum, maximum);
      room.detachedWaveReplies.bodies.put(serial, body);
      packets.add(new int[] {63236, index});
    }
    return true;
  }

  static void replyF8ec(StageCombatState room, int actorSerial, int replyCode) {
    PacketWriter packetWriter = new PacketWriter();
    packetWriter.u32((long) actorSerial & 4294967295L);
    packetWriter.u32((long) replyCode & 4294967295L);
    room.detachedWaveReplies.ack = packetWriter.toByteArray();
  }

  static List<int[]> planAdditionalNpcPop(StageCombatState room, byte[] payload) {
    if (room.detachedWaveReplies == null || room.combatDb == null || room.boundStage == null) {
      return List.of();
    }
    try (var connection = room.combatDb.open()) {
      var groups = SdbSectorReader.waveGroups(connection, room.boundStage, room.sectors.fallback.get());
      return room.planAdditionalNpcPop(payload, groups);
    } catch (java.sql.SQLException failure) {
      throw new IllegalStateException("Cannot read the room wave catalog", failure);
    }
  }

  static Map<Integer, byte[]> takeWaveBodies(StageCombatState room) {
    return room.detachedWaveReplies == null ? new LinkedHashMap<>() : room.detachedWaveReplies.takeBodies();
  }

  static byte[] takeF8ec(StageCombatState room) {
    return room.detachedWaveReplies == null ? null : room.detachedWaveReplies.takeAck();
  }

  static void setWavePlayer(StageCombatState room, int actorSerial) {
    if (room.detachedWaveReplies != null) {
      room.detachedWaveReplies.owner = actorSerial;
    }
  }

  static int wavePlayerSerial(StageCombatState room) {
    return room.detachedWaveReplies == null ? 0 : room.detachedWaveReplies.owner;
  }
}
