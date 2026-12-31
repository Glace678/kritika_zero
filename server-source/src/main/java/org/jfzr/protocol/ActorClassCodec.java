/* 【模块职责】定位或替换角色包中的职业与等级字段。
 * 【上游入口与下游输出】ConsumableResourceSync 等沿当前角色标识更新已知布局位置。
 * 【线程模型与不变量】修改生成的包而非存档；不能将另一角色同长度字段误认为当前目标。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改定位按实际姓名与字段核对，再跑 RecoveryRegression 和选角回归。
 */

package org.jfzr.protocol;

import java.util.Arrays;

public final class ActorClassCodec {
  private static final int MIN_PAYLOAD_LEN = 8;
  private static final int MAX_CLASS_CODE_LENGTH = 64;
  private static final int MAX_ACTOR_LEVEL = 100;
  private static final int ACTOR_SCALAR_OFFSET = 44;
  private static final int COLLISION_GROUP_TAG = OpcodeHash.hash16("CollisionGroup");

  private ActorClassCodec() {}

  private static void requirePayload(byte[] payload) {
    if (payload == null || payload.length < MIN_PAYLOAD_LEN) {
      throw new IllegalArgumentException("Invalid actor payload");
    }
  }

  private static void requireClassCode(String classCode) {
    if (classCode == null
        || classCode.isBlank()
        || classCode.indexOf('\u0000') >= 0
        || classCode.length() > MAX_CLASS_CODE_LENGTH) {
      throw new IllegalArgumentException("Invalid actor ClassType");
    }
  }

  private static boolean hasActorScalarAnchor(byte[] payload, int classOffset, int identityEnd) {
    int levelPos = classOffset - ACTOR_SCALAR_OFFSET;
    if (levelPos < identityEnd || classOffset > payload.length) {
      return false;
    }
    PacketReader packetReader = new PacketReader(payload, levelPos + 4);
    return packetReader.u16() == COLLISION_GROUP_TAG
        && (payload[levelPos + 10] & 0xFF) <= 1
        && (payload[levelPos + 27] & 0xFF) <= 1;
  }

  private static int afterActorIdentity(byte[] payload) {
    PacketReader packetReader = new PacketReader(payload, MIN_PAYLOAD_LEN);
    QuestCodec.readString(packetReader);
    QuestCodec.readString(packetReader);
    return packetReader.position();
  }

  public static int classTypeOffset(byte[] index, String classTypeOffsetKey) {
    requirePayload(index);
    requireClassCode(classTypeOffsetKey);
    byte[] wstr = RoleListBuilder.wstr(classTypeOffsetKey);
    int identityEnd = afterActorIdentity(index);
    int number = -1;

    for (int pos = identityEnd; pos + wstr.length <= index.length; pos++) {
      if (!Arrays.equals(index, pos, pos + wstr.length, wstr, 0, wstr.length)
          || !hasActorScalarAnchor(index, pos, identityEnd)) {
        continue;
      }
      if (number >= 0) {
        throw new IllegalArgumentException("Ambiguous actor ClassType: " + classTypeOffsetKey);
      }

      number = pos;
      pos += wstr.length - 1;
    }

    return number;
  }

  public static byte[] promotedClass(
      byte[] payload, String promotedClassKey, String inputPromotedClassKey) {
    requirePayload(payload);
    requireClassCode(promotedClassKey);
    requireClassCode(inputPromotedClassKey);
    if (promotedClassKey.equals(inputPromotedClassKey)) {
      if (classTypeOffset(payload, promotedClassKey) < 0) {
        throw new IllegalArgumentException("Missing actor runtime ClassType");
      }
      return payload;
    }
    int currentClassTypeOffset = classTypeOffset(payload, promotedClassKey);
    if (currentClassTypeOffset < 0) {
      if (classTypeOffset(payload, inputPromotedClassKey) >= 0) {
        return payload;
      }
      throw new IllegalArgumentException("Missing actor runtime ClassType");
    }
    if (currentClassTypeOffset < MIN_PAYLOAD_LEN) {
      throw new IllegalArgumentException("Missing PlayerSerial before ClassType");
    }
    byte[] oldWstr = RoleListBuilder.wstr(promotedClassKey);
    return new PacketWriter()
        .bytes(Arrays.copyOfRange(payload, 0, currentClassTypeOffset))
        .bytes(RoleListBuilder.wstr(inputPromotedClassKey))
        .bytes(Arrays.copyOfRange(payload, currentClassTypeOffset + oldWstr.length, payload.length))
        .toByteArray();
  }

  public static int levelOffset(byte[] payload, String levelOffsetKey) {
    requirePayload(payload);
    requireClassCode(levelOffsetKey);
    int currentClassTypeOffset = classTypeOffset(payload, levelOffsetKey);
    if (currentClassTypeOffset < 0) {
      throw new IllegalArgumentException("Missing actor Level");
    }
    int number = currentClassTypeOffset - ACTOR_SCALAR_OFFSET;
    if (!hasActorScalarAnchor(payload, currentClassTypeOffset, afterActorIdentity(payload))) {
      throw new IllegalArgumentException("Unexpected native Actor scalar tail");
    }
    return number;
  }

  public static byte[] withLevel(byte[] payload, String withLevelKey, int withLevelIndex) {
    requirePayload(payload);
    requireClassCode(withLevelKey);
    if (withLevelIndex < 1 || withLevelIndex > MAX_ACTOR_LEVEL) {
      throw new IllegalArgumentException("Invalid actor level: " + withLevelIndex);
    }
    int currentLevelOffset = levelOffset(payload, withLevelKey);
    byte[] clone = payload.clone();

    for (int index = 0; index < 4; index++) {
      clone[currentLevelOffset + index] = (byte) (withLevelIndex >>> 8 * index);
    }

    return clone;
  }
}
