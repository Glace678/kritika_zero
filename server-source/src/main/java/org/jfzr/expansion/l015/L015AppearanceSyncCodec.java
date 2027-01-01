// 【模块职责】严格按原版协议编解码 0xE093 变身图鉴同步包与 5 个变身外观回复/AOI 刷新载荷。
// 【上下游】由 L015AppearanceCollectionHandler 与登录/切图同步钩子调用；依赖 PacketWriter、PacketReader、LoginProtocolCodec。
// 【线程模型与不变量】无状态纯编解码器；严格保持 p12_s2c_catalog.tsv 字段标签与时间基准，不魔改任何操作码或布局。
// 【验证入口】执行 L015AppearanceCollectionTest 验证 0xE093 往返编解码与所有变身 S2C 回复格式。

package org.jfzr.expansion.l015;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jfzr.expansion.l015.L015AppearanceCollectionStore.AppearanceSlot;
import org.jfzr.expansion.l015.L015AppearanceCollectionStore.SyncSnapshot;
import org.jfzr.protocol.LoginProtocolCodec;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.Phase8EconomyCodec;
import org.jfzr.protocol.Phase9Wire;
import org.jfzr.protocol.QuestCodec;

public final class L015AppearanceSyncCodec {
  public static final int OP_SYNC_COLLECTION_INFO = 0xE093;
  public static final int OP_REPLY_CHANGE_APPEARANCE = 0x7E74;
  public static final int OP_REPLY_REGISTER_SLOT = 0x73DA;
  public static final int OP_REPLY_REGISTER_BY_USE_ITEM = 0xE5EA;
  public static final int OP_REPLY_USE_APPEARANCE_ITEM = 0xC085;
  public static final int OP_REPLY_CHECK_EXPIRED = 0x3E7F;

  public static final int TAG_TRANSFORM_COLLECTION = OpcodeHash.hash16("TransformCollection");
  public static final int TAG_VEHICLE_COLLECTION = OpcodeHash.hash16("VehicleCollection");
  private static final int MAX_COLLECTION_ITEMS = 4096;

  public record DecodedSyncCollection(
      List<String> transformCollection, List<String> vehicleCollection) {}

  private L015AppearanceSyncCodec() {}

  public static long appleMicros(long epochSeconds) {
    if (epochSeconds <= 0L || epochSeconds == Long.MAX_VALUE) {
      return 0L;
    }
    return LoginProtocolCodec.appleMicroseconds(
        LocalDateTime.ofEpochSecond(epochSeconds, 0, ZoneOffset.UTC));
  }

  public static Packet encodeSyncCollectionPacket(SyncSnapshot snapshot) {
    if (snapshot == null) {
      throw new IllegalArgumentException("SyncSnapshot must not be null");
    }
    return encodeSyncCollectionPacket(
        snapshot.transformCollection(), snapshot.vehicleCollection());
  }

  public static Packet encodeSyncCollectionPacket(
      List<String> transformCollection, List<String> vehicleCollection) {
    List<String> transforms = transformCollection == null ? List.of() : transformCollection;
    List<String> vehicles = vehicleCollection == null ? List.of() : vehicleCollection;
    PacketWriter writer = new PacketWriter();
    writeWideArray(writer, "TransformCollection", transforms);
    writeWideArray(writer, "VehicleCollection", vehicles);
    return new Packet(OP_SYNC_COLLECTION_INFO, writer.toByteArray());
  }

  public static DecodedSyncCollection decodeSyncCollectionPacket(Packet packet) {
    if (packet == null || packet.opcode() != OP_SYNC_COLLECTION_INFO) {
      throw new IllegalArgumentException("Expected 0xE093 SyncAppearanceChangeCollectionInfo");
    }
    PacketReader reader = new PacketReader(packet.body());
    List<String> transforms = readWideArray(reader, TAG_TRANSFORM_COLLECTION);
    List<String> vehicles = readWideArray(reader, TAG_VEHICLE_COLLECTION);
    if (reader.remaining() != 0) {
      throw new IllegalArgumentException("Trailing bytes in 0xE093 payload");
    }
    return new DecodedSyncCollection(transforms, vehicles);
  }

  public static List<Packet> encodeLoginSyncBundle(SyncSnapshot snapshot, int targetSerial) {
    List<Packet> packets = new ArrayList<>(2);
    packets.add(encodeSyncCollectionPacket(snapshot));
    AppearanceSlot active = snapshot.activeSlot();
    if (active != null) {
      packets.add(
          encodeChangeAppearanceReply(
              0,
              active.registerType(),
              active.active(),
              targetSerial,
              active.appearanceId(),
              active.expiresAt(),
              snapshot.cooldownEndAt()));
    }
    return List.copyOf(packets);
  }

  public static Packet encodeChangeAppearanceReply(
      int result,
      int changeType,
      boolean active,
      int targetSerial,
      String appearanceId,
      long expireEpochSec,
      long cooldownEndEpochSec) {
    PacketWriter writer = new PacketWriter();
    writer.u32(result);
    writer.u32(changeType);
    writer.u8(active ? 1 : 0);
    writer.u32(targetSerial);
    Phase9Wire.wide(writer, appearanceId == null ? "" : appearanceId);
    writeDateTime(writer, "ExpireTime", appleMicros(expireEpochSec));
    writeDateTime(writer, "CoolDownEndTime", appleMicros(cooldownEndEpochSec));
    return new Packet(OP_REPLY_CHANGE_APPEARANCE, writer.toByteArray());
  }

  public static Packet encodeRegisterSlotReply(
      int result, int registerType, String appearanceId, long cooldownEndEpochSec) {
    PacketWriter writer = new PacketWriter();
    writer.u32(result);
    writer.u32(registerType);
    Phase9Wire.wide(writer, appearanceId == null ? "" : appearanceId);
    writeDateTime(writer, "CoolDownEndTime", appleMicros(cooldownEndEpochSec));
    return new Packet(OP_REPLY_REGISTER_SLOT, writer.toByteArray());
  }

  public static Packet encodeRegisterByUseItemReply(
      int result,
      int registerType,
      String appearanceId,
      long expireEpochSec,
      long cooldownEndEpochSec) {
    PacketWriter writer = new PacketWriter();
    writer.u32(result);
    writer.u32(registerType);
    Phase9Wire.wide(writer, appearanceId == null ? "" : appearanceId);
    writeDateTime(writer, "ExpireTime", appleMicros(expireEpochSec));
    writeDateTime(writer, "CoolDownEndTime", appleMicros(cooldownEndEpochSec));
    return new Packet(OP_REPLY_REGISTER_BY_USE_ITEM, writer.toByteArray());
  }

  public static Packet encodeUseItemReply(int result, int useType, String addedId) {
    PacketWriter writer = new PacketWriter();
    writer.u32(result);
    writer.u32(useType);
    Phase9Wire.wide(writer, addedId == null ? "" : addedId);
    return new Packet(OP_REPLY_USE_APPEARANCE_ITEM, writer.toByteArray());
  }

  public static Packet encodeCheckExpiredReply(boolean deleted) {
    PacketWriter writer = new PacketWriter();
    writer.u8(deleted ? 1 : 0);
    return new Packet(OP_REPLY_CHECK_EXPIRED, writer.toByteArray());
  }

  public static Map<String, Object> toDynamicSlotMap(SyncSnapshot snapshot) {
    Map<String, Object> slotMap = new LinkedHashMap<>();
    AppearanceSlot active = snapshot == null ? null : snapshot.activeSlot();
    if (active == null) {
      slotMap.put("Type", 4294967295L);
      slotMap.put("Id", "");
      slotMap.put("ExpireTime", 0L);
      slotMap.put("IsActive", 0L);
      slotMap.put("IgnoreCoolDown", 0L);
      return slotMap;
    }
    slotMap.put("Type", Integer.toUnsignedLong(active.registerType()));
    slotMap.put("Id", active.appearanceId());
    slotMap.put("ExpireTime", appleMicros(active.expiresAt()));
    slotMap.put("IsActive", active.active() ? 1L : 0L);
    slotMap.put("IgnoreCoolDown", 0L);
    return slotMap;
  }

  private static void writeWideArray(PacketWriter writer, String fieldName, List<String> items) {
    if (items.size() > MAX_COLLECTION_ITEMS) {
      throw new IllegalArgumentException("Collection exceeds limit: " + items.size());
    }
    writer.fieldTag(fieldName).u16(Phase8EconomyCodec.ARRAY_TAG).u32(items.size());
    for (String item : items) {
      Phase9Wire.wide(writer, item == null ? "" : item);
    }
  }

  private static List<String> readWideArray(PacketReader reader, int expectedFieldTag) {
    int fieldTag = reader.u16();
    int arrayTag = reader.u16();
    if (fieldTag != expectedFieldTag || arrayTag != Phase8EconomyCodec.ARRAY_TAG) {
      throw new IllegalArgumentException(
          "Unexpected array header: fieldTag=" + fieldTag + " arrayTag=" + arrayTag);
    }
    long count = reader.u32();
    if (count > MAX_COLLECTION_ITEMS) {
      throw new IllegalArgumentException("Collection count exceeds limit: " + count);
    }
    List<String> out = new ArrayList<>((int) count);
    for (int i = 0; i < count; i++) {
      out.add(QuestCodec.readString(reader));
    }
    return List.copyOf(out);
  }

  private static void writeDateTime(PacketWriter writer, String key, long micros) {
    writer.fieldTag(key).fieldTag("Apple::DateTime").u64(micros);
  }
}
