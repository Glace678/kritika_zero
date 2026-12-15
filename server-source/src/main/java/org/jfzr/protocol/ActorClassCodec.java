/*
 * 【模块职责】定位或替换角色包中的职业与等级字段。
 * 【上游入口与下游输出】ConsumableResourceSync 等沿当前角色标识更新已知布局位置。
 * 【线程模型与不变量】修改生成的包而非存档；不能将另一角色同长度字段误认为当前目标。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改定位按实际姓名与字段核对，再跑 RecoveryRegression 和选角回归。
 */
package org.jfzr.protocol;

import java.util.Arrays;

public final class ActorClassCodec {
  private ActorClassCodec() {}

  private static int afterActorIdentity(byte[] payload) {
    PacketReader packetReader = new PacketReader(payload, 8);
    QuestCodec.readString(packetReader);
    QuestCodec.readString(packetReader);
    return packetReader.position();
  }

  public static int classTypeOffset(byte[] index, String classTypeOffsetKey) {
    byte[] wstr = RoleListBuilder.wstr(classTypeOffsetKey);
    int number = -1;

    for (int currentAfterActorIdentity = afterActorIdentity(index);
        currentAfterActorIdentity + wstr.length <= index.length;
        currentAfterActorIdentity++) {
      if (Arrays.equals(
          index,
          currentAfterActorIdentity,
          currentAfterActorIdentity + wstr.length,
          wstr,
          0,
          wstr.length)) {
        if (number >= 0) {
          throw new IllegalArgumentException("Ambiguous actor ClassType: " + classTypeOffsetKey);
        }

        number = currentAfterActorIdentity;
        currentAfterActorIdentity += wstr.length - 1;
      }
    }

    return number;
  }

  public static byte[] promotedClass(
      byte[] payload, String promotedClassKey, String inputPromotedClassKey) {
    if (promotedClassKey.equals(inputPromotedClassKey)) {
      return payload;
    } else {
      int currentClassTypeOffset = classTypeOffset(payload, promotedClassKey);
      if (currentClassTypeOffset < 0) {
        if (classTypeOffset(payload, inputPromotedClassKey) >= 0) {
          return payload;
        } else {
          throw new IllegalArgumentException("Missing actor runtime ClassType");
        }
      } else if (currentClassTypeOffset < 8) {
        throw new IllegalArgumentException("Missing PlayerSerial before ClassType");
      } else {
        return new PacketWriter()
            .bytes(Arrays.copyOfRange(payload, 0, currentClassTypeOffset))
            .bytes(RoleListBuilder.wstr(inputPromotedClassKey))
            .bytes(
                Arrays.copyOfRange(
                    payload,
                    currentClassTypeOffset + RoleListBuilder.wstr(promotedClassKey).length,
                    payload.length))
            .toByteArray();
      }
    }
  }

  public static int levelOffset(byte[] payload, String levelOffsetKey) {
    int currentClassTypeOffset = classTypeOffset(payload, levelOffsetKey);
    int number = currentClassTypeOffset - 44;
    if (number < afterActorIdentity(payload)) {
      throw new IllegalArgumentException("Missing actor Level");
    } else {
      PacketReader packetReader = new PacketReader(payload, number + 4);
      if (packetReader.u16() == OpcodeHash.hash16("CollisionGroup")
          && (payload[number + 10] & 255) <= 1
          && (payload[number + 27] & 255) <= 1) {
        return number;
      } else {
        throw new IllegalArgumentException("Unexpected native Actor scalar tail");
      }
    }
  }

  public static byte[] withLevel(byte[] payload, String withLevelKey, int withLevelIndex) {
    if (withLevelIndex < 1) {
      throw new IllegalArgumentException("Invalid actor level");
    } else {
      int currentLevelOffset = levelOffset(payload, withLevelKey);
      byte[] clone = (byte[]) payload.clone();

      for (int index = 0; index < 4; index++) {
        clone[currentLevelOffset + index] = (byte) (withLevelIndex >>> 8 * index);
      }

      return clone;
    }
  }
}
