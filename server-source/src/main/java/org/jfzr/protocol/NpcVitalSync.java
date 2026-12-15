/*
 * 【模块职责】按权威 NPC 生命配置重写关卡生成帧的生命槽位。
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
    if (clientSession != null
        && !clientSession.villageEntry()
        && (packet.opcode() == 63236 || packet.opcode() == 27988)) {
      String text;
      int number;
      int currentNumber;
      if (packet.opcode() == 63236) {
        if (packet.body().length < 36) {
          return packet;
        }

        int localNumber = (int) new PacketReader(packet.body()).u32();
        List entries = clientSession.baseNpcIds();
        if (entries.isEmpty()) {
          entries =
              gameContext
                  .stageInfos()
                  .baseNpcs(clientSession.currentStage(), clientSession.combatSector());
        }

        if (localNumber < 0 || localNumber >= entries.size()) {
          return packet;
        }

        text = (String) entries.get(localNumber);
        number = 20;
        currentNumber = 28;
      } else {
        PacketReader packetReader = new PacketReader(packet.body());
        text = QuestCodec.readString(packetReader);

        for (int index = 0; index < 3; index++) {
          QuestCodec.readString(packetReader);
        }

        currentNumber = packetReader.position() + 16;
        number = packetReader.position() + 28;
      }

      OptionalLong optionalLong =
          new NpcVitalDao(gameContext.database()).maximum(text, clientSession.currentStage());
      if (optionalLong.isEmpty()) {
        return packet;
      } else {
        byte[] clone = (byte[]) packet.body().clone();
        ByteBuffer buffer = ByteBuffer.wrap(clone).order(ByteOrder.LITTLE_ENDIAN);
        long identifier = buffer.getLong(number);
        long currentIdentifier = buffer.getLong(currentNumber);
        long asLong = optionalLong.getAsLong();
        long localIdentifier =
            identifier > 0L
                ? Math.min(
                    asLong,
                    Math.max(
                        0L,
                        (long)
                            ((double) asLong * (double) currentIdentifier / (double) identifier)))
                : asLong;
        buffer.putLong(number, asLong);
        buffer.putLong(currentNumber, localIdentifier);
        return new Packet(packet.opcode(), clone);
      }
    } else {
      return packet;
    }
  }
}
