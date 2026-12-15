/*
 * 【模块职责】把支持的场景位置上报读成坐标观测，不授予位置权威。
 * 【上游入口与下游输出】EncounterGeometry、MonsterLootSync 和 VillageReturnSync 消费位置样本；0x1E82 有专用同步布局。
 * 【线程模型与不变量】每框独立；尾部长度必须已知，解码成功不意味着坐标可信。
 * 【安全修改指南（供人类与轻量 AI 阅读）】调整输入布局后跑 ZenithCastBoundaryRegression 与关卡回村回归。
 */
package org.jfzr.protocol;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * Decode supported actor-position observations without attributing them to a player. Coordinates
 * are native scene units. Only the room geometry authority can accept one for the current actor;
 * do not feed decoded samples directly to collision, water or reward systems.
 */
public final class LootPositionCodec {
  private LootPositionCodec() {}

  public static boolean supports(int opcode) {
    return Set.of(26332, 63650, 16108, 43186, 4985, 2408, 7810).contains(opcode);
  }

  public static List<LootPositionCodec.Position> read(int opcode, byte[] payload) {
    if (!supports(opcode)) {
      return List.of();
    }
    if (payload == null) {
      throw new IllegalArgumentException("Missing actor-position body");
    }
    try {
      PacketReader packetReader = new PacketReader(payload);
      List<Position> entries = new ArrayList<>();
      if (opcode == 7810) {
        readPositionSync(packetReader, entries);
      } else if (opcode != 26332 && opcode != 63650 && opcode != 16108) {
        readSimpleActorPosition(opcode, packetReader, entries);
      } else {
        readExtendedActorPosition(opcode, packetReader, entries);
      }
      expect(packetReader.remaining() == 0 || packetReader.remaining() == 3);
      return List.copyOf(entries);
    } catch (IndexOutOfBoundsException indexOutOfBoundsException) {
      throw new IllegalArgumentException(
          "Truncated actor-position report", indexOutOfBoundsException);
    }
  }

  private static void readPositionSync(PacketReader packetReader, List<Position> entries) {
    expect(packetReader.u16() == OpcodeHash.hash16("SyncList") && packetReader.u16() == 52878);
    int actorCount = count(packetReader, 4096);

    for (int index = 0; index < actorCount; index++) {
      int actorSerial = (int) packetReader.u32();
      expect(
          packetReader.u16() == OpcodeHash.hash16("item_second_" + index)
              && packetReader.u16() == 5073);
      entries.add(position(packetReader, actorSerial));

      for (int component = 0; component < 5; component++) {
        finite(packetReader);
      }

      bool(packetReader);
      bool(packetReader);
    }
  }

  private static void readSimpleActorPosition(
      int opcode, PacketReader packetReader, List<Position> entries) {
    int actorSerial = (int) packetReader.u32();
    entries.add(position(packetReader, actorSerial));
    if (opcode == 43186) {
      packetReader.u32();
    } else if (opcode == 4985) {
      for (int component = 0; component < 4; component++) {
        packetReader.u16();
      }
    } else {
      for (int component = 0; component < 3; component++) {
        finite(packetReader);
      }
    }
  }

  private static void readExtendedActorPosition(
      int opcode, PacketReader packetReader, List<Position> entries) {
    int actorSerial = (int) packetReader.u32();
    packetReader.u32();
    packetReader.u32();
    if (bool(packetReader)) {
      expect(packetReader.u16() == OpcodeHash.hash16("Params") && packetReader.u16() == 52878);
      int parameterCount = count(packetReader, 128);

      for (int parameter = 0; parameter < parameterCount; parameter++) {
        QuestCodec.readString(packetReader);
        QuestCodec.readString(packetReader);
      }
    }

    entries.add(position(packetReader, actorSerial));

    for (int component = 0; component < 4; component++) {
      packetReader.u16();
    }

    finite(packetReader);
    if (opcode != 63650) {
      packetReader.u32();
      packetReader.u32();
      finite(packetReader);
      bool(packetReader);
    }

    if (opcode == 16108) {
      packetReader.u32();
      packetReader.u16();
      bool(packetReader);
    }
  }

  private static LootPositionCodec.Position position(PacketReader packetReader, int actorSerial) {
    return new LootPositionCodec.Position(
        actorSerial, finite(packetReader), finite(packetReader), finite(packetReader));
  }

  private static float finite(PacketReader packetReader) {
    float coordinate = Float.intBitsToFloat((int) packetReader.u32());
    expect(Float.isFinite(coordinate));
    return coordinate;
  }

  private static boolean bool(PacketReader packetReader) {
    int number = packetReader.u8();
    expect(number <= 1);
    return number != 0;
  }

  private static int count(PacketReader packetReader, int maximumCount) {
    long encodedCount = packetReader.u32();
    expect(encodedCount <= (long) maximumCount);
    return (int) encodedCount;
  }

  private static void expect(boolean enabled) {
    if (!enabled) {
      throw new IllegalArgumentException("Invalid native actor-position representation");
    }
  }

  public static record Position(int serial, float x, float y, float z) {
    public float[] vector() {
      return new float[] {this.x, this.y, this.z};
    }
  }
}
