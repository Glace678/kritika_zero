/* 【模块职责】按权威 NPC 生命配置重写关卡生成帧的生命槽位。
 * 【上游入口与下游输出】GameContext 与 StageBusinessFrames 在发 0xF704、0x6D54 之前调用，并经 NpcVitalDao 获取定义。
 * 【线程模型与不变量】只改当前回包的生命字段；初始按索引识别，显式波次按 NPC ID 识别。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更偏移后跑 StageRoomIntegrationRegression、ToughnessRegression。
 */

package org.jfzr.protocol;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.List;
import java.util.OptionalLong;
import org.jfzr.data.dao.NpcVitalDao;
import org.jfzr.game.GameContext;
import org.jfzr.session.Session;

public final class NpcVitalSync {
  private NpcVitalSync() {}

  public static Packet rewrite(GameContext gameContext, Session clientSession, Packet packet) {
    if (gameContext == null
        || clientSession == null
        || packet == null
        || packet.body() == null
        || clientSession.villageEntry()) {
      return packet;
    }

    int opcode = packet.opcode();
    if (opcode != 63236 && opcode != 27988) {
      return packet;
    }

    byte[] body = packet.body();
    String text;
    int number;
    int currentNumber;
    if (opcode == 63236) {
      if (body.length < 36) {
        return packet;
      }

      int localNumber = (int) new PacketReader(body).u32();
      List<String> entries = baseNpcIds(gameContext, clientSession);
      if (localNumber < 0 || localNumber >= entries.size()) {
        return packet;
      }

      text = entries.get(localNumber);
      number = 20;
      currentNumber = 28;
    } else {
      int npcOffset = StageCombatWire.skipFourWstr(body);
      text = StageCombatWire.npcIdOf(body);
      if (npcOffset < 0 || text.isEmpty() || npcOffset + 36 > body.length) {
        return packet;
      }

      currentNumber = npcOffset + 16;
      number = npcOffset + 28;
    }

    OptionalLong optionalLong =
        new NpcVitalDao(gameContext.database()).maximum(text, clientSession.currentStage());
    if (optionalLong.isEmpty()) {
      return packet;
    }
    return rewriteSlots(packet, body, number, currentNumber, optionalLong.getAsLong());
  }

  private static List<String> baseNpcIds(GameContext gameContext, Session clientSession) {
    List<String> entries = clientSession.baseNpcIds();
    if (entries.isEmpty()) {
      return gameContext
          .stageInfos()
          .baseNpcs(clientSession.currentStage(), clientSession.combatSector());
    }
    return entries;
  }

  private static Packet rewriteSlots(
      Packet packet, byte[] body, int maxOffset, int currentOffset, long configuredMax) {
    byte[] clone = body.clone();
    ByteBuffer buffer = ByteBuffer.wrap(clone).order(ByteOrder.LITTLE_ENDIAN);
    long originalMax = buffer.getLong(maxOffset);
    long originalCurrent = buffer.getLong(currentOffset);
    long scaledCurrent =
        originalMax > 0L
            ? Math.min(
                configuredMax,
                Math.max(
                    0L,
                    (long)
                        ((double) configuredMax
                            * (double) originalCurrent
                            / (double) originalMax)))
            : configuredMax;
    buffer.putLong(maxOffset, configuredMax);
    buffer.putLong(currentOffset, scaledCurrent);
    return new Packet(packet.opcode(), clone);
  }
}
