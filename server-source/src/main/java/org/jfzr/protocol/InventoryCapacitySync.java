/*
 * 【模块职责】把真实背包容量同步到玩家信息与快照字段。
 * 【上游入口与下游输出】GameContext 与 FeatureHandler 调用 InventoryCapacityDao；0x2465 的属性键 41 表示容量级别。
 * 【线程模型与不变量】只改当前角色匹配的展示；不会购买扩容或移动物品。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改字段后跑 p4_feature_completion_e2e.py 并核对重登的容量。
 */
package org.jfzr.protocol;

import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.InventoryCapacityDao;
import org.jfzr.game.GameContext;
import org.jfzr.session.Session;

public final class InventoryCapacitySync {
  private InventoryCapacitySync() {}

  public static void publish(GameContext gameContext, Session clientSession) {
    if (clientSession.characterId() > 0) {
      CharacterDao.Character character =
          gameContext.characters().findById((long) clientSession.characterId());
      if (character != null) {
        InventoryCapacityDao.State state =
            new InventoryCapacityDao(gameContext.database()).state(character.id());
        gameContext.sendRaw(
            clientSession,
            new Packet(
                9317,
                ProgressionSync.playerInfo(
                    character.name(), 41, (long) state.wireLevel(), (long) state.wireLevel(), 0)));
      }
    }
  }

  public static Packet rewrite(GameContext gameContext, Session clientSession, Packet packet) {
    if (packet.opcode() != 15724) {
      if (packet.opcode() == 9317 && clientSession.characterId() > 0) {
        PacketReader packetReader = new PacketReader(packet.body());
        String string = QuestCodec.readString(packetReader);
        if (packetReader.u32() != 41L) {
          return packet;
        } else {
          CharacterDao.Character character =
              gameContext.characters().findById((long) clientSession.characterId());
          if (character != null && character.name().equals(string)) {
            InventoryCapacityDao.State state =
                new InventoryCapacityDao(gameContext.database()).state(character.id());
            return new Packet(
                packet.opcode(),
                ProgressionSync.playerInfo(
                    string, 41, (long) state.wireLevel(), (long) state.wireLevel(), 0));
          } else {
            return packet;
          }
        }
      } else {
        return packet;
      }
    } else {
      PacketReader currentPacketReader = new PacketReader(packet.body());
      String currentString = QuestCodec.readString(currentPacketReader);
      String localString = QuestCodec.readString(currentPacketReader);
      CharacterDao.Character currentCharacter =
          gameContext.characters().findByLoginAndName(currentString, localString);
      if (currentCharacter == null) {
        return packet;
      } else {
        int currentDynamicExpansionOffset = dynamicExpansionOffset(packet.body());
        byte[] clone = (byte[]) packet.body().clone();
        int number =
            new InventoryCapacityDao(gameContext.database())
                .state(currentCharacter.id())
                .wireLevel();

        for (int index = 0; index < 4; index++) {
          clone[currentDynamicExpansionOffset + index] = (byte) (number >>> 8 * index);
        }

        return new Packet(packet.opcode(), clone);
      }
    }
  }

  public static int dynamicExpansionOffset(byte[] payload) {
    PacketReader packetReader = new PacketReader(payload);
    QuestCodec.readString(packetReader);
    QuestCodec.readString(packetReader);
    if (packetReader.u16() != OpcodeHash.hash16("DynamicInfo")
        || packetReader.u16() != OpcodeHash.hash16("Apple::DynamicPlayerInfo")) {
      throw new IllegalArgumentException("Unsupported DynamicPlayerInfo object");
    }
    int expansionOffset = -1;
    for (int position = packetReader.position(); position + 20 <= payload.length; position++) {
      PacketReader candidate = new PacketReader(payload, position);
      if (candidate.u16() != OpcodeHash.hash16("PartyIntrusionProbabilites")
          || candidate.u16() != OpcodeHash.hash16("associative_array")) {
        continue;
      }
      int typedOffset = verifyExpansionOffset(candidate);
      if (typedOffset < 0) {
        continue;
      }
      if (expansionOffset >= 0) {
        throw new IllegalArgumentException("Ambiguous DynamicPlayerInfo capacity field");
      }
      expansionOffset = typedOffset;
    }
    if (expansionOffset < 0) {
      throw new IllegalArgumentException("Missing typed DynamicPlayerInfo capacity field");
    }
    return expansionOffset;
  }

  private static int verifyExpansionOffset(PacketReader currentPacketReader) {
    int currentNumber;
    try {
      long u32 = currentPacketReader.u32();
      if (u32 > 4096L || u32 * 8L > (long) currentPacketReader.remaining()) {
        return -1;
      }

      for (int index = 0; (long) index < u32; index++) {
        QuestCodec.readString(currentPacketReader);
        if (!Float.isFinite(Float.intBitsToFloat((int) currentPacketReader.u32()))) {
          throw new IllegalArgumentException("Invalid intrusion probability");
        }
      }

      currentPacketReader.u32();
      currentNumber = currentPacketReader.position();
      currentPacketReader.u32();
      if (currentPacketReader.u16() != OpcodeHash.hash16("EventInfo")
          || currentPacketReader.u16()
              != OpcodeHash.hash16("Apple::DynamicPlayerInfo::EventPlayerInfo")) {
        return -1;
      }
    } catch (IndexOutOfBoundsException | IllegalArgumentException runtimeException) {
      return -1;
    }

    return currentNumber;
  }
}
