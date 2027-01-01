// 【模块职责】封装 L016 密室彩蛋 6 类原版 S2C 报文的权威线格式编解码与校验。
// 【上游入口与下游输出】L016SecretRoomEngine 与 L016PartyRoomBroadcaster 调用编码并产出 Packet；底层复用 PacketWriter、RoleListBuilder、CombatHandler、StageCombatState、NpcSpawnCodec 与 GroundLootCodec。
// 【线程模型与不变量】无状态纯函数工具类，线程安全；所有 opcode 与字段顺序严格对齐 p12_s2c_catalog.tsv，不引入未收录虚构 opcode。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更任何报文结构后必须运行 L016SecretRoomEngineTest 验证逐字节回读无残留。

package org.jfzr.expansion.l016;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import org.jfzr.protocol.CombatHandler;
import org.jfzr.protocol.EquipmentCodec;
import org.jfzr.protocol.GroundLootCodec;
import org.jfzr.protocol.ItemHash;
import org.jfzr.protocol.NpcSpawnCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.protocol.StageCombatState;
import org.jfzr.protocol.StageSettlementCodec;

/** Authoritative S2C wire codec for L016 secret room and easter egg mechanics. */
public final class L016ProtocolCodec {
  /** EventSystem::NotifyIntrusion (p12_s2c_catalog.tsv:L269 -> IntrusionIdHash|i32). */
  public static final int OP_NOTIFY_INTRUSION = 0x1DFB;
  /** SectorSpecificEventSystem::LocationConditionAchieveResult (p12_s2c_catalog.tsv:L764 -> Result|i32;EventId|wstring). */
  public static final int OP_LOCATION_CONDITION_RESULT = 0x7BCD;
  /** StageSystem::RequestIntrusionNpcPopResult (p12_s2c_catalog.tsv:L834, p12_wire_schemas.tsv:L318 -> Result|i32). */
  public static final int OP_INTRUSION_NPC_POP_RESULT = 0x31F1;
  /** StageSystem::EnableWarpGate (p12_s2c_catalog.tsv:L839 -> Result|i32). */
  public static final int OP_ENABLE_WARP_GATE = 0x43D1;
  /** NpcSystem::CreateNpc (0x6D54 = 27988). */
  public static final int OP_CREATE_NPC = NpcSpawnCodec.CREATE_NPC;
  /** GroundLoot::Drop (0x75A0 = 30112). */
  public static final int OP_GROUND_LOOT_DROP = GroundLootCodec.DROP;
  /** C2S LocationCondition hint (0xD67A = 54906). */
  public static final int OP_C2S_LOCATION_CONDITION = 0xD67A;
  /** C2S IntrusionNpcPop request (0x2997 = 10647). */
  public static final int OP_C2S_INTRUSION_NPC_POP = 0x2997;

  public record LocationConditionResult(int result, String eventId) {}

  public record GroundDropSpec(
      int groundSerial,
      String itemId,
      int count,
      long gold,
      String grade,
      int enhanceLevel,
      int rank,
      float durability,
      float x,
      float y,
      float z,
      Map<String, Float> status) {}

  private L016ProtocolCodec() {}

  public static int hashIntrusionId(String intrusionId) {
    if (intrusionId == null || intrusionId.isBlank()) {
      throw new IllegalArgumentException("intrusionId must not be blank");
    }
    return ItemHash.of(intrusionId.trim());
  }

  public static Packet encodeNotifyIntrusion(int intrusionIdHash) {
    byte[] body = new PacketWriter().u32(intrusionIdHash & 0xFFFFFFFFL).toByteArray();
    return new Packet(OP_NOTIFY_INTRUSION, body);
  }

  public static int decodeNotifyIntrusion(byte[] body) {
    if (body == null || body.length != 4) {
      throw new IllegalArgumentException("0x1DFB NotifyIntrusion payload must be exactly 4 bytes");
    }
    return ByteBuffer.wrap(body).order(ByteOrder.LITTLE_ENDIAN).getInt(0);
  }

  public static Packet encodeLocationConditionResult(int result, String eventId) {
    String safeEventId = eventId == null ? "" : eventId;
    byte[] body =
        new PacketWriter()
            .u32(result & 0xFFFFFFFFL)
            .bytes(RoleListBuilder.wstr(safeEventId))
            .toByteArray();
    return new Packet(OP_LOCATION_CONDITION_RESULT, body);
  }

  public static LocationConditionResult decodeLocationConditionResult(byte[] body) {
    if (body == null || body.length < 6) {
      throw new IllegalArgumentException("0x7BCD payload too short");
    }
    int result = ByteBuffer.wrap(body).order(ByteOrder.LITTLE_ENDIAN).getInt(0);
    int charCount = (body[4] & 0xFF) | ((body[5] & 0xFF) << 8);
    int expectedLength = 6 + charCount * 2;
    if (expectedLength != body.length) {
      throw new IllegalArgumentException("0x7BCD payload length mismatch");
    }
    String eventId = charCount == 0 ? "" : (String) RoleListBuilder.readWstr(body, 4)[0];
    return new LocationConditionResult(result, eventId);
  }

  public static Packet encodeIntrusionNpcPopResult(int resultCode) {
    byte[] body = new PacketWriter().u32(resultCode & 0xFFFFFFFFL).toByteArray();
    return new Packet(OP_INTRUSION_NPC_POP_RESULT, body);
  }

  public static int decodeIntrusionNpcPopResult(byte[] body) {
    if (body == null || body.length != 4) {
      throw new IllegalArgumentException(
          "0x31F1 RequestIntrusionNpcPopResult payload must be exactly 4 bytes");
    }
    return ByteBuffer.wrap(body).order(ByteOrder.LITTLE_ENDIAN).getInt(0);
  }

  public static Packet encodeEnableWarpGate(int resultCode) {
    return new Packet(OP_ENABLE_WARP_GATE, CombatHandler.buildEnableWarpGate(resultCode));
  }

  public static Packet encodeEnableWarpGateSuccess() {
    return encodeEnableWarpGate(StageCombatState.WARP_GATE_RESULT);
  }

  public static int decodeEnableWarpGate(byte[] body) {
    if (body == null || body.length != 4) {
      throw new IllegalArgumentException("0x43D1 EnableWarpGate payload must be exactly 4 bytes");
    }
    return ByteBuffer.wrap(body).order(ByteOrder.LITTLE_ENDIAN).getInt(0);
  }

  public static Packet encodeCreateStatue(
      String npcId,
      String locationId,
      int serial,
      float x,
      float z,
      long maxHp,
      int level) {
    NpcSpawnCodec.Flags flags =
        new NpcSpawnCodec.Flags(
            false, false, false, false, false, false, true, false, true, false, false);
    return encodeCreateNpcInternal(npcId, locationId, serial, x, z, maxHp, level, flags);
  }

  public static Packet encodeCreateIntrusionNpc(
      String npcId,
      String locationId,
      int serial,
      float x,
      float z,
      long maxHp,
      int level) {
    NpcSpawnCodec.Flags flags =
        new NpcSpawnCodec.Flags(
            true, true, false, false, false, false, false, false, false, true, false);
    return encodeCreateNpcInternal(npcId, locationId, serial, x, z, maxHp, level, flags);
  }

  private static Packet encodeCreateNpcInternal(
      String npcId,
      String locationId,
      int serial,
      float x,
      float z,
      long maxHp,
      int level,
      NpcSpawnCodec.Flags flags) {
    Objects.requireNonNull(npcId, "npcId");
    long safeHp = Math.max(1L, maxHp);
    NpcSpawnCodec.CreateNpc createNpc =
        new NpcSpawnCodec.CreateNpc(
            npcId,
            "NPC",
            "",
            locationId == null ? "" : locationId,
            serial,
            0,
            0,
            0,
            safeHp,
            0,
            safeHp,
            0,
            0,
            Math.max(1, level),
            -1,
            new NpcSpawnCodec.Vec2(x, z),
            new NpcSpawnCodec.Vec3(0.0F, 0.0F, 1.0F),
            new NpcSpawnCodec.Vec3(1.0F, 1.0F, 1.0F),
            flags,
            Map.of(),
            NpcSpawnCodec.Buffs.empty());
    return new Packet(OP_CREATE_NPC, NpcSpawnCodec.encode(createNpc));
  }

  public static Packet encodeGroundDrops(int ownerSerial, List<GroundDropSpec> specs) {
    Objects.requireNonNull(specs, "specs");
    List<GroundLootCodec.Drop> drops = new ArrayList<>(specs.size());
    for (GroundDropSpec spec : specs) {
      drops.add(toGroundDrop(ownerSerial, spec));
    }
    return new Packet(OP_GROUND_LOOT_DROP, GroundLootCodec.drops(drops));
  }

  private static GroundLootCodec.Drop toGroundDrop(int ownerSerial, GroundDropSpec spec) {
    TreeMap<String, Float> sortedStatus = new TreeMap<>();
    if (spec.status() != null) {
      sortedStatus.putAll(spec.status());
    }
    EquipmentCodec.Weapon weapon =
        new EquipmentCodec.Weapon(
            ItemHash.of(spec.itemId()),
            (long) spec.groundSerial(),
            spec.count(),
            spec.grade() == null ? "" : spec.grade(),
            spec.durability(),
            spec.durability(),
            spec.enhanceLevel(),
            sortedStatus,
            Map.of());
    byte[] itemBytes = StageSettlementCodec.item(weapon, spec.gold());
    return new GroundLootCodec.Drop(
        spec.groundSerial(),
        spec.x(),
        spec.y(),
        spec.z(),
        0.0F,
        0.0F,
        1.0F,
        ownerSerial,
        spec.rank(),
        itemBytes);
  }
}
