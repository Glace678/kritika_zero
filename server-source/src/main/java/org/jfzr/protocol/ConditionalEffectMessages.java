// 【模块职责】处理投射物展示、碰撞回执和状态持续时间消息。
// 【上游入口与下游输出】P12ConditionalS2cCodec 传入已确认的玩法数据及消息类型。
// 【线程模型与不变量】只做自有游戏消息序列化，不决定伤害和命中。
// 【安全修改指南（供人类与轻量 AI 阅读）】覆盖单个及多个已有状态项，核对解码消耗长度。

package org.jfzr.protocol;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import static org.jfzr.protocol.P12ConditionalS2cCodec.ActorData;
import static org.jfzr.protocol.P12ConditionalS2cCodec.BuffDurationEntry;
import static org.jfzr.protocol.P12ConditionalS2cCodec.ChangeBuffDurationData;
import static org.jfzr.protocol.P12ConditionalS2cCodec.HIT_INFO_ELEMENT_BYTES;
import static org.jfzr.protocol.P12ConditionalS2cCodec.HitInfoEntry;
import static org.jfzr.protocol.P12ConditionalS2cCodec.OP_CHANGE_BUFF_DURATION;
import static org.jfzr.protocol.P12ConditionalS2cCodec.OP_CREATE_PROJECTILE;
import static org.jfzr.protocol.P12ConditionalS2cCodec.OP_PROJECTILE_HIT;
import static org.jfzr.protocol.P12ConditionalS2cCodec.ProjectileData;
import static org.jfzr.protocol.P12ConditionalS2cCodec.ProjectileHitData;
import static org.jfzr.protocol.P12ConditionalS2cCodec.TYPE_ACTOR;
import static org.jfzr.protocol.P12ConditionalS2cCodec.TYPE_BUFF_DURATION_DATA;
import static org.jfzr.protocol.P12ConditionalS2cCodec.TYPE_HIT_INFO;

final class ConditionalEffectMessages {
  private ConditionalEffectMessages() {}

  static Packet encodeCreateProjectile(ProjectileData data) {
    if (data == null || data.actor() == null) {
      throw new IllegalArgumentException("ProjectileData and actor must not be null");
    }
    PacketWriter writer = new PacketWriter();
    writer.u16(OpcodeHash.hash16("Projectile")).u16(TYPE_ACTOR);
    ConditionalActorFields.writeActorBody(writer, data.actor());
    Map<String, Object> statusWrap;
    if (data.statusBody() == null) {
      statusWrap = EncryptedStatusNativeCodec.business(List.of());
    } else if (data.statusBody().containsKey("Status")) {
      statusWrap = data.statusBody();
    } else {
      statusWrap = Map.of("Status", data.statusBody());
    }
    writer.bytes(EncryptedStatusNativeCodec.encode(statusWrap));
    return new Packet(OP_CREATE_PROJECTILE, writer.toByteArray());
  }

  static ProjectileData decodeCreateProjectile(byte[] body) {
    PacketReader reader = new PacketReader(body);
    P12ItemWireHelper.expectHeader(reader, "Projectile", TYPE_ACTOR);
    ActorData actor = ConditionalActorFields.readActorBody(reader);
    EncryptedStatusNativeCodec.Parsed parsed =
        EncryptedStatusNativeCodec.decodePrefix(body, reader.position());
    if (parsed.end() != body.length) {
      throw new IllegalArgumentException(
          "Unread projectile bytes remaining=" + (body.length - parsed.end()));
    }
    Map<String, Object> status = (Map<String, Object>) parsed.values().get("Status");
    return new ProjectileData(actor, status);
  }

  static Packet encodeProjectileHit(ProjectileHitData data) {
    if (data == null) {
      throw new IllegalArgumentException("ProjectileHitData must not be null");
    }
    List<HitInfoEntry> hits = data.hits() == null ? List.of() : data.hits();
    List<byte[]> items = new ArrayList<>(hits.size());
    for (HitInfoEntry entry : hits) {
      PacketWriter writer = new PacketWriter();
      writer.u32(Integer.toUnsignedLong(entry.targetSerial()));
      writer.u32(Integer.toUnsignedLong(entry.attackerSerial()));
      writer.u64(Math.max(0L, entry.damage()));
      writer.u8(entry.critical() ? 1 : 0);
      writer.u8(entry.backAttack() ? 1 : 0);
      writer.u32(Integer.toUnsignedLong(entry.hitFlags()));
      items.add(writer.toByteArray());
    }
    P12BinaryWireCodec.ContainerPayload payload =
        P12BinaryWireCodec.ContainerPayload.arrayOf(items, TYPE_HIT_INFO);
    return P12BinaryWireCodec.encodeS2c(OP_PROJECTILE_HIT, Map.of("HitInfos", payload));
  }

  static ProjectileHitData decodeProjectileHit(byte[] body) {
    List<byte[]> rawItems =
        P12BinaryWireCodec.decodeFixedArrayS2c(
            OP_PROJECTILE_HIT, body, HIT_INFO_ELEMENT_BYTES, true);
    List<HitInfoEntry> hits = new ArrayList<>(rawItems.size());
    for (byte[] raw : rawItems) {
      PacketReader reader = new PacketReader(raw);
      int target = (int) reader.u32();
      int attacker = (int) reader.u32();
      long damage = reader.u64();
      boolean crit = P12ItemWireHelper.readBool(reader);
      boolean back = P12ItemWireHelper.readBool(reader);
      int flags = (int) reader.u32();
      hits.add(new HitInfoEntry(target, attacker, damage, crit, back, flags));
    }
    return new ProjectileHitData(List.copyOf(hits));
  }

  static Packet encodeChangeBuffDuration(ChangeBuffDurationData data) {
    if (data == null) {
      throw new IllegalArgumentException("ChangeBuffDurationData must not be null");
    }
    List<BuffDurationEntry> entries = data.entries() == null ? List.of() : data.entries();
    List<byte[]> items = new ArrayList<>(entries.size());
    for (BuffDurationEntry entry : entries) {
      PacketWriter writer = new PacketWriter();
      writer.u32(Integer.toUnsignedLong(entry.buffSerial()));
      writer.u32(Integer.toUnsignedLong(entry.buffIdHash()));
      writer.u32(Integer.toUnsignedLong(entry.stacks()));
      writer.f32(Math.max(0.0F, entry.remainingSec()));
      writer.f32(Math.max(0.0F, entry.durationSec()));
      items.add(writer.toByteArray());
    }
    P12BinaryWireCodec.ContainerPayload payload =
        P12BinaryWireCodec.ContainerPayload.arrayOf(items, TYPE_BUFF_DURATION_DATA);
    return P12BinaryWireCodec.encodeS2c(
        OP_CHANGE_BUFF_DURATION,
        Map.of(
            "ActorSerial", Integer.toUnsignedLong(data.actorSerial()),
            "BuffDurationDatas", payload));
  }

  static ChangeBuffDurationData decodeChangeBuffDuration(byte[] body) {
    PacketReader reader = new PacketReader(body);
    int actorSerial = (int) reader.u32();
    int count =
        P12ItemWireHelper.readContainerSize(
            reader, "BuffDurationDatas", P12BinaryWireCodec.ARRAY_TYPE_TAG);
    List<BuffDurationEntry> entries = new ArrayList<>(count);
    for (int index = 0; index < count; index++) {
      P12ItemWireHelper.expectRawHeader(
          reader, P12BinaryWireCodec.itemTag16(index), TYPE_BUFF_DURATION_DATA);
      int buffSerial = (int) reader.u32();
      int idHash = (int) reader.u32();
      int stacks = (int) reader.u32();
      float rem = P12ItemWireHelper.readF32(reader);
      float dur = P12ItemWireHelper.readF32(reader);
      entries.add(new BuffDurationEntry(buffSerial, idHash, stacks, rem, dur));
    }
    ConditionalActorFields.expectZeroRemaining(reader, OP_CHANGE_BUFF_DURATION);
    return new ChangeBuffDurationData(actorSerial, List.copyOf(entries));
  }
}
