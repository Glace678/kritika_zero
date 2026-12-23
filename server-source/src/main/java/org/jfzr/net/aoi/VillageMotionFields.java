// 【模块职责】处理自有村镇正常移动、朝向和动作的展示字段。
// 【上游入口与下游输出】VillagePositionStream 的原公共方法继续返回同样的 Packet 和运动记录。
// 【线程模型与不变量】只操作当前字节缓冲，不更新网格、会话或权限；原有长度和有限值检查保留。
// 【安全修改指南（供人类与轻量 AI 阅读）】以正常单人和邻居的动作、多个参数与 Unicode 文本比较往返，不改变角色校验。

package org.jfzr.net.aoi;

import java.nio.charset.StandardCharsets;
import java.util.Map;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import static org.jfzr.net.aoi.VillagePositionStream.ActionSync;
import static org.jfzr.net.aoi.VillagePositionStream.DirectionSync;
import static org.jfzr.net.aoi.VillagePositionStream.PositionSync;
import static org.jfzr.net.aoi.VillagePositionStream.OP_ACTION_SYNC;
import static org.jfzr.net.aoi.VillagePositionStream.OP_DIRECTION_SYNC;
import static org.jfzr.net.aoi.VillagePositionStream.OP_POSITION_SYNC;

final class VillageMotionFields {
  private VillageMotionFields() {}

  private static final int MAP_TYPE_TAG = 52878;

  static Packet encodePositionSync(int serial, float[] pos, int timeStamp) {
    PacketWriter writer = new PacketWriter();
    writer.u32(serial).f32(pos[0]).f32(pos[1]).f32(pos[2]).u32(timeStamp);
    return new Packet(OP_POSITION_SYNC, writer.toByteArray());
  }

  static PositionSync decodePositionSync(byte[] body) {
    PacketReader reader = new PacketReader(body);
    if (reader.remaining() < 20) {
      throw new IllegalArgumentException("Truncated PositionSyncPacket (0xA8B2)");
    }
    int serial = (int) reader.u32();
    float x = f32(reader);
    float y = f32(reader);
    float z = f32(reader);
    int timeStamp = (int) reader.u32();
    return new PositionSync(serial, x, y, z, timeStamp);
  }

  static Packet encodeDirectionSync(
      int serial, float[] pos, short dirX, short dirY, short moveX, short moveY) {
    PacketWriter writer = new PacketWriter();
    writer.u32(serial).f32(pos[0]).f32(pos[1]).f32(pos[2]);
    writer.u16(dirX).u16(dirY).u16(moveX).u16(moveY);
    return new Packet(OP_DIRECTION_SYNC, writer.toByteArray());
  }

  static DirectionSync decodeDirectionSync(byte[] body) {
    PacketReader reader = new PacketReader(body);
    if (reader.remaining() < 24) {
      throw new IllegalArgumentException("Truncated DirectionSyncPacket (0x1379)");
    }
    int serial = (int) reader.u32();
    float x = f32(reader);
    float y = f32(reader);
    float z = f32(reader);
    return new DirectionSync(
        serial, x, y, z, (short) reader.u16(), (short) reader.u16(), (short) reader.u16(), (short) reader.u16());
  }

  static Packet encodeActionSync(int serial, ActionSync action) {
    PacketWriter writer = new PacketWriter();
    writer.u32(serial).u32(action.actionSerial()).u32(action.actionHash());
    Map<String, String> params = action.params() == null ? Map.of() : action.params();
    boolean hasParams = !params.isEmpty();
    writer.u8(hasParams ? 1 : 0);
    if (hasParams) {
      writer.u16(OpcodeHash.hash16("Params")).u16(MAP_TYPE_TAG).u32(params.size());
      for (var entry : params.entrySet()) {
        writeWString(writer, entry.getKey());
        writeWString(writer, entry.getValue());
      }
    }
    writer.f32(action.x()).f32(action.y()).f32(action.z());
    writer.u16(action.dirX()).u16(action.dirY()).u16(action.moveX()).u16(action.moveY());
    writer.u32(action.clientTime()).u32(action.randomSeed()).u32(action.prevActionSerial()).u32(action.prevActionPlayTime());
    writer.u8(action.skipValidation() ? 1 : 0);
    return new Packet(OP_ACTION_SYNC, writer.toByteArray());
  }

  static ActionSync decodeActionSync(byte[] body) {
    PacketReader reader = new PacketReader(body);
    int serial = (int) reader.u32();
    int actionSerial = (int) reader.u32();
    int actionHash = (int) reader.u32();
    boolean hasParams = reader.u8() != 0;
    Map<String, String> params = new java.util.LinkedHashMap<>();
    if (hasParams) {
      if (reader.u16() != OpcodeHash.hash16("Params") || reader.u16() != MAP_TYPE_TAG) {
        throw new IllegalArgumentException("Invalid ActionSync Params header");
      }
      int count = (int) reader.u32();
      if (count < 0 || count > 128) {
        throw new IllegalArgumentException("ActionSync Params count out of bounds");
      }
      for (int i = 0; i < count; i++) {
        params.put(readWString(reader), readWString(reader));
      }
    }
    float x = f32(reader);
    float y = f32(reader);
    float z = f32(reader);
    short dx = (short) reader.u16();
    short dy = (short) reader.u16();
    short mx = (short) reader.u16();
    short my = (short) reader.u16();
    return new ActionSync(
        serial, actionSerial, actionHash, params, x, y, z, dx, dy, mx, my,
        (int) reader.u32(), (int) reader.u32(), (int) reader.u32(), (int) reader.u32(), reader.u8() != 0);
  }

  private static float f32(PacketReader reader) {
    float value = Float.intBitsToFloat((int) reader.u32());
    if (!Float.isFinite(value)) {
      throw new IllegalArgumentException("Nonfinite movement coordinate");
    }
    return value;
  }

  private static String readWString(PacketReader reader) {
    int count = reader.u16();
    if (count == 0 || reader.remaining() < count * 2) {
      throw new IllegalArgumentException("Invalid UTF-16LE wstring");
    }
    byte[] raw = reader.bytes(count * 2);
    return new String(raw, 0, raw.length - 2, StandardCharsets.UTF_16LE);
  }

  private static void writeWString(PacketWriter writer, String text) {
    String safe = text == null ? "" : text;
    writer.u16(safe.length() + 1);
    writer.bytes(safe.getBytes(StandardCharsets.UTF_16LE));
    writer.u16(0);
  }
}
