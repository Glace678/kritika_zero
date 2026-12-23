// 【模块职责】读写展示角色、附加状态及共享的类型和结尾检查。
// 【上游入口与下游输出】移动、物品、效果消息组件在现有字段位置调用。
// 【线程模型与不变量】仅操作调用方持有的读写游标，不创建角色或改变状态。
// 【安全修改指南（供人类与轻量 AI 阅读）】保留既有标签、向量和读完检查，不修改正常游戏协议。

package org.jfzr.protocol;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import static org.jfzr.protocol.P12ConditionalS2cCodec.ActorData;
import static org.jfzr.protocol.P12ConditionalS2cCodec.BuffInstanceData;
import static org.jfzr.protocol.P12ConditionalS2cCodec.TAG_COLLISION_GROUP;
import static org.jfzr.protocol.P12ConditionalS2cCodec.TAG_DIRECTION;
import static org.jfzr.protocol.P12ConditionalS2cCodec.TAG_POSITION;
import static org.jfzr.protocol.P12ConditionalS2cCodec.TAG_SCALE;
import static org.jfzr.protocol.P12ConditionalS2cCodec.TYPE_BUFF_CONTAINER;
import static org.jfzr.protocol.P12ConditionalS2cCodec.TYPE_BUFF_INSTANCE;

final class ConditionalActorFields {
  private ConditionalActorFields() {}

  static void writeActorBody(PacketWriter writer, ActorData actor) {
    writer.u32(Integer.toUnsignedLong(actor.serial()));
    P12ItemWireHelper.writeWstr(writer, actor.actionListId());
    P12ItemWireHelper.writeWstr(writer, actor.actorId());
    writer.u16(TAG_POSITION).f32(actor.posX()).f32(actor.posY()).f32(actor.posZ());
    writer.u16(TAG_DIRECTION).f32(actor.dirX()).f32(actor.dirY()).f32(actor.dirZ());
    writer.u16(TAG_SCALE).f32(actor.scaleX()).f32(actor.scaleY()).f32(actor.scaleZ());
    writer.u32(Integer.toUnsignedLong(actor.objectType()));
    writeBuffContainer(writer, actor.buffs(), actor.nextBuffSerial());
    P12ItemWireHelper.writeWstr(writer, actor.defaultActionId());
    writer.u32(Integer.toUnsignedLong(actor.randomSeed()));
    P12ItemWireHelper.writeWstr(writer, actor.team());
    writer.u32(Integer.toUnsignedLong(actor.level()));
    writer.u16(TAG_COLLISION_GROUP).u32(Integer.toUnsignedLong(actor.collisionGroup()));
    writer.u8(actor.controllable() ? 1 : 0);
    writer.u64(actor.hp()).u64(actor.maxHp());
    writer.u8(actor.dead() ? 1 : 0);
    writer.u32(Integer.toUnsignedLong(actor.mp())).u32(Integer.toUnsignedLong(actor.maxMp()));
  }

  static ActorData readActorBody(PacketReader reader) {
    int serial = (int) reader.u32();
    String actionListId = P12ItemWireHelper.readWstr(reader);
    String actorId = P12ItemWireHelper.readWstr(reader);
    expectTag(reader, TAG_POSITION);
    float posX = P12ItemWireHelper.readF32(reader);
    float posY = P12ItemWireHelper.readF32(reader);
    float posZ = P12ItemWireHelper.readF32(reader);
    expectTag(reader, TAG_DIRECTION);
    float dirX = P12ItemWireHelper.readF32(reader);
    float dirY = P12ItemWireHelper.readF32(reader);
    float dirZ = P12ItemWireHelper.readF32(reader);
    expectTag(reader, TAG_SCALE);
    float scaleX = P12ItemWireHelper.readF32(reader);
    float scaleY = P12ItemWireHelper.readF32(reader);
    float scaleZ = P12ItemWireHelper.readF32(reader);
    int objectType = (int) reader.u32();
    Map.Entry<List<BuffInstanceData>, Integer> buffPair = readBuffContainer(reader);
    String defaultAction = P12ItemWireHelper.readWstr(reader);
    int seed = (int) reader.u32();
    String team = P12ItemWireHelper.readWstr(reader);
    int level = (int) reader.u32();
    expectTag(reader, TAG_COLLISION_GROUP);
    int collisionGroup = (int) reader.u32();
    boolean controllable = P12ItemWireHelper.readBool(reader);
    long hp = reader.u64();
    long maxHp = reader.u64();
    boolean dead = P12ItemWireHelper.readBool(reader);
    int mp = (int) reader.u32();
    int maxMp = (int) reader.u32();
    return new ActorData(
        serial, actionListId, actorId, posX, posY, posZ, dirX, dirY, dirZ,
        scaleX, scaleY, scaleZ, objectType, buffPair.getKey(), buffPair.getValue(),
        defaultAction, seed, team, level, collisionGroup, controllable, hp, maxHp, dead, mp, maxMp);
  }

  private static void writeBuffContainer(
      PacketWriter writer, List<BuffInstanceData> buffs, int nextSerial) {
    List<BuffInstanceData> list = buffs == null ? List.of() : buffs;
    writer.u16(OpcodeHash.hash16("Buffs")).u16(TYPE_BUFF_CONTAINER);
    writer.u16(OpcodeHash.hash16("List")).u16(P12BinaryWireCodec.ARRAY_TYPE_TAG).u32(list.size());
    for (int index = 0; index < list.size(); index++) {
      BuffInstanceData buff = list.get(index);
      writer.u16(P12BinaryWireCodec.itemTag16(index)).u16(TYPE_BUFF_INSTANCE);
      P12ItemWireHelper.writeWstr(writer, buff.buffId());
      writer.u32(Integer.toUnsignedLong(buff.level()));
      writer.u32(Integer.toUnsignedLong(buff.serial()));
      writer.u32(Integer.toUnsignedLong(buff.casterSerial()));
      writer.u32(Integer.toUnsignedLong(buff.casterOwnerSerial()));
      writer.u32(Integer.toUnsignedLong(buff.targetSerial()));
      P12ItemWireHelper.writeDateTime(writer, "EndTime", buff.endTimeMicros());
      writer.f32(buff.duration());
      writer.u32(Integer.toUnsignedLong(buff.randomSeed()));
    }
    writer.u32(Integer.toUnsignedLong(nextSerial));
  }

  private static Map.Entry<List<BuffInstanceData>, Integer> readBuffContainer(PacketReader reader) {
    P12ItemWireHelper.expectHeader(reader, "Buffs", TYPE_BUFF_CONTAINER);
    int count = P12ItemWireHelper.readContainerSize(reader, "List", P12BinaryWireCodec.ARRAY_TYPE_TAG);
    List<BuffInstanceData> buffs = new ArrayList<>(count);
    for (int index = 0; index < count; index++) {
      P12ItemWireHelper.expectRawHeader(reader, P12BinaryWireCodec.itemTag16(index), TYPE_BUFF_INSTANCE);
      buffs.add(
          new BuffInstanceData(
              P12ItemWireHelper.readWstr(reader),
              (int) reader.u32(),
              (int) reader.u32(),
              (int) reader.u32(),
              (int) reader.u32(),
              (int) reader.u32(),
              P12ItemWireHelper.readDateTime(reader, "EndTime"),
              P12ItemWireHelper.readF32(reader),
              (int) reader.u32()));
    }
    int nextSerial = (int) reader.u32();
    return Map.entry(List.copyOf(buffs), nextSerial);
  }

  private static void expectTag(PacketReader reader, int expectedTag) {
    int actual = reader.u16();
    if (actual != expectedTag) {
      throw new IllegalArgumentException(
          "Property tag mismatch expected=" + expectedTag + " actual=" + actual);
    }
  }

  static void expectZeroRemaining(PacketReader reader, int opcode) {
    if (reader.remaining() != 0) {
      throw new IllegalArgumentException(
          "Unread conditional S2C bytes remaining=" + reader.remaining() + " op=" + opcode);
    }
  }
}
