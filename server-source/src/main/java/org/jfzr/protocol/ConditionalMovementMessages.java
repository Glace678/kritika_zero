// 【模块职责】组织行走、村庄动作与技能动作同步的既有分支。
// 【上游入口与下游输出】P12ConditionalS2cCodec 在普通动作入口委托，返回同格式消息或动作记录。
// 【线程模型与不变量】每次创建独立读写器，不保存角色位置或影响授权。
// 【安全修改指南（供人类与轻量 AI 阅读）】用正常动作各分支往返比较，保留尾字段与长度检查。

package org.jfzr.protocol;

import java.util.LinkedHashMap;
import java.util.Map;
import static org.jfzr.protocol.P12ConditionalS2cCodec.ActionSyncData;
import static org.jfzr.protocol.P12ConditionalS2cCodec.OP_ACTION_SYNC;
import static org.jfzr.protocol.P12ConditionalS2cCodec.OP_INTERNAL_VILLAGE_ACTION_SYNC;
import static org.jfzr.protocol.P12ConditionalS2cCodec.OP_PASSIVE_ACTION_SYNC;
import static org.jfzr.protocol.P12ConditionalS2cCodec.OP_SKILL_ACTION_SYNC;
import static org.jfzr.protocol.P12ConditionalS2cCodec.OP_VILLAGE_ACTION_SYNC;
import static org.jfzr.protocol.P12ConditionalS2cCodec.TAG_VILLAGE_ACTION_SYNC;
import static org.jfzr.protocol.P12ConditionalS2cCodec.TYPE_VILLAGE_ACTION_SYNC;

final class ConditionalMovementMessages {
  static final float MAX_WORLD_COORD = 100_000.0F;
  static final int MAX_ACTION_PARAM_COUNT = 16;
  static final int MAX_ACTION_PARAM_CHARS = 128;
  static final int MAX_ACTION_PARAMS_TOTAL_BYTES = 4096;

  private ConditionalMovementMessages() {}

  static Packet encodeActionSync(int s2cOpcode, ActionSyncData data) {
    if (data == null) {
      throw new IllegalArgumentException("ActionSyncData must not be null");
    }
    PacketWriter writer = new PacketWriter();
    switch (s2cOpcode) {
      case OP_PASSIVE_ACTION_SYNC -> writePassiveAction(writer, data);
      case OP_VILLAGE_ACTION_SYNC -> writeVillageAction(writer, data);
      case OP_INTERNAL_VILLAGE_ACTION_SYNC -> {
        writer.u16(TAG_VILLAGE_ACTION_SYNC).u16(TYPE_VILLAGE_ACTION_SYNC);
        writeVillageAction(writer, data);
      }
      case OP_ACTION_SYNC -> writeActionTail(writer, data);
      case OP_SKILL_ACTION_SYNC -> writeSkillActionTail(writer, data);
      default -> throw new IllegalArgumentException("Not an ActionSync opcode: " + s2cOpcode);
    }
    return new Packet(s2cOpcode, writer.toByteArray());
  }

  static ActionSyncData decodeActionSync(int s2cOpcode, byte[] body) {
    PacketReader reader = new PacketReader(body);
    ActionSyncData decoded =
        switch (s2cOpcode) {
          case OP_PASSIVE_ACTION_SYNC -> readPassiveAction(reader);
          case OP_VILLAGE_ACTION_SYNC -> readVillageAction(reader);
          case OP_INTERNAL_VILLAGE_ACTION_SYNC -> {
            P12ItemWireHelper.expectRawHeader(
                reader, TAG_VILLAGE_ACTION_SYNC, TYPE_VILLAGE_ACTION_SYNC);
            yield readVillageAction(reader);
          }
          case OP_ACTION_SYNC -> readActionTail(reader);
          case OP_SKILL_ACTION_SYNC -> readSkillActionTail(reader);
          default -> throw new IllegalArgumentException("Not an ActionSync opcode: " + s2cOpcode);
        };
    ConditionalActorFields.expectZeroRemaining(reader, s2cOpcode);
    return decoded;
  }

  private static void writePassiveAction(PacketWriter writer, ActionSyncData data) {
    writer.u32(Integer.toUnsignedLong(data.serial()));
    writer.u32(Integer.toUnsignedLong(data.actionSerial()));
    writer.u32(Integer.toUnsignedLong(data.actionHash()));
    writer.u8(data.existParams() ? 1 : 0);
    if (data.existParams()) {
      P12ItemWireHelper.writeStringMap(writer, "Params", validateActionParams(data.params()));
    }
  }

  private static ActionSyncData readPassiveAction(PacketReader reader) {
    int serial = (int) reader.u32();
    int actionSerial = (int) reader.u32();
    int actionHash = (int) reader.u32();
    boolean existParams = P12ItemWireHelper.readBool(reader);
    Map<String, String> params = existParams ? readActionParams(reader) : Map.of();
    return new ActionSyncData(
        serial, actionSerial, actionHash, existParams, params,
        0.0F, 0.0F, 0.0F, (short) 0, (short) 0, (short) 0, (short) 0, 0.0F,
        0, 0, 0.0F, false, 0, (short) 0, false);
  }

  private static void writeVillageAction(PacketWriter writer, ActionSyncData data) {
    writePassiveAction(writer, data);
    writer.f32(requireFiniteCoord(data.posX(), "posX"))
        .f32(requireFiniteCoord(data.posY(), "posY"))
        .f32(requireFiniteCoord(data.posZ(), "posZ"));
    writer.u16(data.directionX() & 0xFFFF).u16(data.directionY() & 0xFFFF);
    writer.u16(data.movingDirectionX() & 0xFFFF).u16(data.movingDirectionY() & 0xFFFF);
    writer.f32(requireFiniteTime(data.clientAbsoluteTime(), "clientAbsoluteTime"));
  }

  private static ActionSyncData readVillageAction(PacketReader reader) {
    ActionSyncData base = readPassiveAction(reader);
    float posX = requireFiniteCoord(P12ItemWireHelper.readF32(reader), "posX");
    float posY = requireFiniteCoord(P12ItemWireHelper.readF32(reader), "posY");
    float posZ = requireFiniteCoord(P12ItemWireHelper.readF32(reader), "posZ");
    short dirX = (short) reader.u16();
    short dirY = (short) reader.u16();
    short movX = (short) reader.u16();
    short movY = (short) reader.u16();
    float absTime = requireFiniteTime(P12ItemWireHelper.readF32(reader), "clientAbsoluteTime");
    return new ActionSyncData(
        base.serial(), base.actionSerial(), base.actionHash(), base.existParams(), base.params(),
        posX, posY, posZ, dirX, dirY, movX, movY, absTime,
        0, 0, 0.0F, false, 0, (short) 0, false);
  }

  private static void writeActionTail(PacketWriter writer, ActionSyncData data) {
    writeVillageAction(writer, data);
    writer.u32(Integer.toUnsignedLong(data.randomSeed()));
    writer.u32(Integer.toUnsignedLong(data.prevActionSerial()));
    writer.f32(requireFiniteTime(data.prevActionPlayTime(), "prevActionPlayTime"));
    writer.u8(data.skipValidation() ? 1 : 0);
  }

  private static ActionSyncData readActionTail(PacketReader reader) {
    ActionSyncData base = readVillageAction(reader);
    int seed = (int) reader.u32();
    int prevSerial = (int) reader.u32();
    float prevTime = requireFiniteTime(P12ItemWireHelper.readF32(reader), "prevActionPlayTime");
    boolean skip = P12ItemWireHelper.readBool(reader);
    return new ActionSyncData(
        base.serial(), base.actionSerial(), base.actionHash(), base.existParams(), base.params(),
        base.posX(), base.posY(), base.posZ(), base.directionX(), base.directionY(),
        base.movingDirectionX(), base.movingDirectionY(), base.clientAbsoluteTime(),
        seed, prevSerial, prevTime, skip, 0, (short) 0, false);
  }

  private static void writeSkillActionTail(PacketWriter writer, ActionSyncData data) {
    writeActionTail(writer, data);
    writer.u32(Integer.toUnsignedLong(data.skillId()));
    writer.u16(data.skillLevel() & 0xFFFF);
    writer.u8(data.skipValidationRepeat() ? 1 : 0);
  }

  private static ActionSyncData readSkillActionTail(PacketReader reader) {
    ActionSyncData base = readActionTail(reader);
    int skillId = (int) reader.u32();
    short skillLevel = (short) reader.u16();
    boolean skipRepeat = P12ItemWireHelper.readBool(reader);
    return new ActionSyncData(
        base.serial(), base.actionSerial(), base.actionHash(), base.existParams(), base.params(),
        base.posX(), base.posY(), base.posZ(), base.directionX(), base.directionY(),
        base.movingDirectionX(), base.movingDirectionY(), base.clientAbsoluteTime(),
        base.randomSeed(), base.prevActionSerial(), base.prevActionPlayTime(), base.skipValidation(),
        skillId, skillLevel, skipRepeat);
  }

  private static float requireFiniteCoord(float value, String fieldName) {
    if (!Float.isFinite(value) || Math.abs(value) > MAX_WORLD_COORD) {
      throw new IllegalArgumentException(
          "Invalid movement coordinate " + fieldName + ": " + value);
    }
    return value;
  }

  private static float requireFiniteTime(float value, String fieldName) {
    if (!Float.isFinite(value)) {
      throw new IllegalArgumentException("Nonfinite movement time " + fieldName + ": " + value);
    }
    return value;
  }

  private static Map<String, String> validateActionParams(Map<String, String> params) {
    Map<String, String> safe = params == null ? Map.of() : params;
    if (safe.size() > MAX_ACTION_PARAM_COUNT) {
      throw new IllegalArgumentException("ActionSync Params count exceeds limit: " + safe.size());
    }
    int totalBytes = 0;
    for (Map.Entry<String, String> entry : safe.entrySet()) {
      String key = entry.getKey() == null ? "" : entry.getKey();
      String value = entry.getValue() == null ? "" : entry.getValue();
      if (key.length() > MAX_ACTION_PARAM_CHARS || value.length() > MAX_ACTION_PARAM_CHARS) {
        throw new IllegalArgumentException("ActionSync Params string length exceeds limit");
      }
      totalBytes += (key.length() + 1) * 2 + (value.length() + 1) * 2;
      if (totalBytes > MAX_ACTION_PARAMS_TOTAL_BYTES) {
        throw new IllegalArgumentException("ActionSync Params total bytes exceeds limit");
      }
    }
    return safe;
  }

  private static Map<String, String> readActionParams(PacketReader reader) {
    int count = P12ItemWireHelper.readContainerSize(reader, "Params", P12ItemWireHelper.MAP_TAG);
    if (count > MAX_ACTION_PARAM_COUNT) {
      throw new IllegalArgumentException("ActionSync Params count exceeds limit: " + count);
    }
    Map<String, String> values = new LinkedHashMap<>(Math.max(4, count * 2));
    int totalBytes = 0;
    for (int index = 0; index < count; index++) {
      String key = readBoundedParamWstr(reader);
      String value = readBoundedParamWstr(reader);
      totalBytes += (key.length() + 1) * 2 + (value.length() + 1) * 2;
      if (totalBytes > MAX_ACTION_PARAMS_TOTAL_BYTES) {
        throw new IllegalArgumentException("ActionSync Params total bytes exceeds limit");
      }
      values.put(key, value);
    }
    return Map.copyOf(values);
  }

  private static String readBoundedParamWstr(PacketReader reader) {
    String text = P12ItemWireHelper.readWstr(reader);
    if (text.length() > MAX_ACTION_PARAM_CHARS) {
      throw new IllegalArgumentException(
          "ActionSync Params string length exceeds limit: " + text.length());
    }
    return text;
  }
}
