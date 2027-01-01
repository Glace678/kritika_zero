// 【模块职责】处理自有村镇正常移动、朝向和动作的展示字段。
// 【上游入口与下游输出】VillagePositionStream 的原公共方法继续返回同样的 Packet 和运动记录。
// 【线程模型与不变量】只操作当前字节缓冲，不更新网格、会话或权限；原有长度和有限值检查保留。
// 【安全修改指南（供人类与轻量 AI 阅读）】以正常单人和邻居的动作、多个参数与 Unicode 文本比较往返，不改变角色校验。

package org.jfzr.net.aoi;

import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Objects;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleBusinessFrames;
import org.jfzr.session.Session;
import static org.jfzr.net.aoi.VillagePositionStream.ActionSync;
import static org.jfzr.net.aoi.VillagePositionStream.DirectionSync;
import static org.jfzr.net.aoi.VillagePositionStream.PositionSync;
import static org.jfzr.net.aoi.VillagePositionStream.OP_ACTION_SYNC;
import static org.jfzr.net.aoi.VillagePositionStream.OP_DIRECTION_SYNC;
import static org.jfzr.net.aoi.VillagePositionStream.OP_POSITION_SYNC;

public final class VillageMotionFields {
  private VillageMotionFields() {}

  enum StampKind { NONE, POSITION, ACTION }

  static final class MotionState {
    int characterId;
    boolean villageEntry;
    String stage;
    String sector;
    Object stageRoom;
    RoleBusinessFrames.Scene sceneIdentity;
    long lastAcceptedNanos;
    float[] lastAcceptedPos;
    boolean hasAcceptedMotion;
    long lastPullbackNanos = Long.MIN_VALUE;
    int rejectedStreak;
    int lastPositionTimestamp;
    int lastActionClientTime;
    boolean hasPositionTimestamp;
    boolean hasActionClientTime;
    double horizBudget;
    double climbBudget;
    double fallBudget;
    boolean initialized;

    boolean sameContext(Session session) {
      return initialized
          && characterId == session.characterId()
          && villageEntry == session.villageEntry()
          && Objects.equals(stage, session.currentStage())
          && Objects.equals(sector, session.combatSector())
          && stageRoom == session.stageRoom()
          && sceneIdentity == session.sceneIdentity();
    }

    void resetContext(Session session, MotionLimits limits) {
      characterId = session.characterId();
      villageEntry = session.villageEntry();
      stage = session.currentStage();
      sector = session.combatSector();
      stageRoom = session.stageRoom();
      sceneIdentity = session.sceneIdentity();
      lastAcceptedPos = null;
      hasAcceptedMotion = false;
      lastPullbackNanos = Long.MIN_VALUE;
      rejectedStreak = 0;
      lastPositionTimestamp = 0;
      lastActionClientTime = 0;
      hasPositionTimestamp = false;
      hasActionClientTime = false;
      horizBudget = limits.burstMetres();
      climbBudget = limits.climbBurstMetres();
      fallBudget = limits.fallBurstMetres();
      initialized = true;
    }

    void setBudgets(double horiz, double climb, double fall) {
      horizBudget = horiz;
      climbBudget = climb;
      fallBudget = fall;
    }
  }

  static final int MAX_ACTION_PARAM_COUNT = 128;
  static final int MAX_ACTION_WSTRING_CHARS = 256;
  static final int MAX_ACTION_PARAMS_TOTAL_BYTES = 4096;
  private static final int MAP_TYPE_TAG = 52878;
  private static final int ACTION_HEADER_BYTES = 13;
  private static final int ACTION_PARAMS_HEADER_BYTES = 8;
  private static final int ACTION_TAIL_BYTES = 37;
  private static final double DEFAULT_MAX_COORD_METRES = 10_000.0;
  private static final double MAX_SAFE_COORD_METRES = 1e7;
  public static final double DEFAULT_UNITS_PER_METRE = 10.0;
  public static final double DEFAULT_MAX_WORLD_COORD =
      DEFAULT_MAX_COORD_METRES * DEFAULT_UNITS_PER_METRE;
  private static final double DEFAULT_BURST_METRES = 15.0;
  private static final double DEFAULT_MAX_SPEED_MPS = 35.0;
  private static final double DEFAULT_CLIMB_BURST_METRES = 6.0;
  private static final double DEFAULT_MAX_CLIMB_SPEED_MPS = 12.0;
  private static final double DEFAULT_FALL_BURST_METRES = 15.0;
  private static final double DEFAULT_MAX_FALL_SPEED_MPS = 45.0;
  private static final double MAX_AUX_HORIZ_UNITS =
      DEFAULT_BURST_METRES * DEFAULT_UNITS_PER_METRE;
  private static final double MAX_AUX_CLIMB_UNITS =
      DEFAULT_CLIMB_BURST_METRES * DEFAULT_UNITS_PER_METRE;
  private static final double MAX_AUX_FALL_UNITS =
      DEFAULT_FALL_BURST_METRES * DEFAULT_UNITS_PER_METRE;
  static final double MAX_BURST_SECONDS = 2.0;

  record MotionLimits(
      double maxWorldCoord,
      double burstMetres,
      double maxSpeedMps,
      double climbBurstMetres,
      double maxClimbSpeedMps,
      double fallBurstMetres,
      double maxFallSpeedMps) {
    static MotionLimits fromProperties(double unitsPerMetre) {
      double maxCoordMetres = Math.min(
          positiveDoubleProperty("jfzr.p14.aoi.maxCoordMetres", DEFAULT_MAX_COORD_METRES),
          MAX_SAFE_COORD_METRES);
      double burst = positiveDoubleProperty("jfzr.p14.aoi.burstMetres", DEFAULT_BURST_METRES);
      double maxSpeed = positiveDoubleProperty("jfzr.p14.aoi.maxSpeedMps", DEFAULT_MAX_SPEED_MPS);
      double climbBurst = positiveDoubleProperty(
          "jfzr.p14.aoi.climbBurstMetres", DEFAULT_CLIMB_BURST_METRES);
      double maxClimbSpeed = positiveDoubleProperty(
          "jfzr.p14.aoi.maxClimbSpeedMps", DEFAULT_MAX_CLIMB_SPEED_MPS);
      double fallBurst = positiveDoubleProperty(
          "jfzr.p14.aoi.fallBurstMetres", DEFAULT_FALL_BURST_METRES);
      double maxFallSpeed = positiveDoubleProperty(
          "jfzr.p14.aoi.maxFallSpeedMps", DEFAULT_MAX_FALL_SPEED_MPS);
      return new MotionLimits(
          maxCoordMetres * unitsPerMetre,
          burst, maxSpeed,
          climbBurst, maxClimbSpeed,
          fallBurst, maxFallSpeed);
    }

    static double clampElapsed(double elapsedSeconds) {
      return Math.min(Math.max(0.0, elapsedSeconds), MAX_BURST_SECONDS);
    }
  }

  private static double positiveDoubleProperty(String key, double fallback) {
    String raw = System.getProperty(key);
    if (raw == null || raw.isBlank()) {
      return fallback;
    }
    try {
      double parsed = Double.parseDouble(raw.trim());
      if (Double.isFinite(parsed) && parsed > 0.0) {
        return parsed;
      }
      return fallback;
    } catch (NumberFormatException badNumber) {
      return fallback;
    }
  }

  public static boolean isWithinWorldBounds(float x, float y, float z) {
    return Float.isFinite(x)
        && Float.isFinite(y)
        && Float.isFinite(z)
        && Math.abs(x) <= DEFAULT_MAX_WORLD_COORD
        && Math.abs(y) <= DEFAULT_MAX_WORLD_COORD
        && Math.abs(z) <= DEFAULT_MAX_WORLD_COORD;
  }

  public static boolean isWithinWorldBounds(float[] pos) {
    return validPoint(pos, DEFAULT_MAX_WORLD_COORD);
  }

  public static boolean isWithinAuxiliaryDisplacement(float[] anchor, float x, float y, float z) {
    if (!isWithinWorldBounds(anchor) || !isWithinWorldBounds(x, y, z)) {
      return false;
    }
    double horiz = Math.hypot((double) x - anchor[0], (double) z - anchor[2]);
    double dy = (double) y - anchor[1];
    double climb = Math.max(0.0, dy);
    double fall = Math.max(0.0, -dy);
    return Double.isFinite(horiz)
        && Double.isFinite(dy)
        && horiz <= MAX_AUX_HORIZ_UNITS
        && climb <= MAX_AUX_CLIMB_UNITS
        && fall <= MAX_AUX_FALL_UNITS;
  }

  static boolean validPoint(float[] pos, double maxWorldCoord) {
    return pos != null
        && pos.length == 3
        && Float.isFinite(pos[0])
        && Float.isFinite(pos[1])
        && Float.isFinite(pos[2])
        && Math.abs(pos[0]) <= maxWorldCoord
        && Math.abs(pos[1]) <= maxWorldCoord
        && Math.abs(pos[2]) <= maxWorldCoord;
  }

  static boolean validActionParams(Map<String, String> params) {
    if (params == null || params.isEmpty()) {
      return true;
    }
    if (params.size() > MAX_ACTION_PARAM_COUNT) {
      return false;
    }
    int totalBytes = 0;
    for (var entry : params.entrySet()) {
      String key = entry.getKey() == null ? "" : entry.getKey();
      String value = entry.getValue() == null ? "" : entry.getValue();
      if (key.length() > MAX_ACTION_WSTRING_CHARS || value.length() > MAX_ACTION_WSTRING_CHARS) {
        return false;
      }
      totalBytes += (key.length() + 1) * 2 + (value.length() + 1) * 2;
      if (totalBytes > MAX_ACTION_PARAMS_TOTAL_BYTES) {
        return false;
      }
    }
    return true;
  }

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
    writer.u8(0);
    return new Packet(OP_ACTION_SYNC, writer.toByteArray());
  }

  static ActionSync decodeActionSync(byte[] body) {
    PacketReader reader = new PacketReader(body);
    if (reader.remaining() < ACTION_HEADER_BYTES) {
      throw new IllegalArgumentException("Truncated ActionSyncPacket (0x66DC)");
    }
    int serial = (int) reader.u32();
    int actionSerial = (int) reader.u32();
    int actionHash = (int) reader.u32();
    boolean hasParams = reader.u8() != 0;
    Map<String, String> params = new java.util.LinkedHashMap<>();
    if (hasParams) {
      if (reader.remaining() < ACTION_PARAMS_HEADER_BYTES) {
        throw new IllegalArgumentException("Truncated ActionSync Params header");
      }
      if (reader.u16() != OpcodeHash.hash16("Params") || reader.u16() != MAP_TYPE_TAG) {
        throw new IllegalArgumentException("Invalid ActionSync Params header");
      }
      int count = (int) reader.u32();
      if (count < 0 || count > MAX_ACTION_PARAM_COUNT) {
        throw new IllegalArgumentException("ActionSync Params count out of bounds");
      }
      int[] totalParamBytes = new int[1];
      for (int i = 0; i < count; i++) {
        params.put(
            readWString(reader, totalParamBytes), readWString(reader, totalParamBytes));
      }
    }
    if (reader.remaining() < ACTION_TAIL_BYTES) {
      throw new IllegalArgumentException("Truncated ActionSyncPacket (0x66DC) tail");
    }
    float x = f32(reader);
    float y = f32(reader);
    float z = f32(reader);
    short dx = (short) reader.u16();
    short dy = (short) reader.u16();
    short mx = (short) reader.u16();
    short my = (short) reader.u16();
    int clientTime = (int) reader.u32();
    int randomSeed = (int) reader.u32();
    int prevActionSerial = (int) reader.u32();
    int prevActionPlayTime = (int) reader.u32();
    boolean skipValidation = reader.u8() != 0;
    requireFiniteTimeBits(clientTime, "clientTime");
    requireFiniteTimeBits(prevActionPlayTime, "prevActionPlayTime");
    return new ActionSync(
        serial, actionSerial, actionHash, params, x, y, z, dx, dy, mx, my,
        clientTime, randomSeed, prevActionSerial, prevActionPlayTime, skipValidation);
  }

  static boolean validFiniteTimeBits(int bits) {
    return Float.isFinite(Float.intBitsToFloat(bits));
  }

  private static void requireFiniteTimeBits(int bits, String fieldName) {
    if (!validFiniteTimeBits(bits)) {
      throw new IllegalArgumentException(
          "Nonfinite ActionSync " + fieldName + ": 0x" + Integer.toHexString(bits));
    }
  }

  private static float f32(PacketReader reader) {
    float value = Float.intBitsToFloat((int) reader.u32());
    if (!Float.isFinite(value)) {
      throw new IllegalArgumentException("Nonfinite movement coordinate");
    }
    return value;
  }

  private static String readWString(PacketReader reader, int[] totalBytes) {
    if (reader.remaining() < 2) {
      throw new IllegalArgumentException("Truncated UTF-16LE wstring");
    }
    int count = reader.u16();
    if (count == 0 || count > MAX_ACTION_WSTRING_CHARS + 1) {
      throw new IllegalArgumentException("Invalid UTF-16LE wstring");
    }
    int byteLen = count * 2;
    if (totalBytes[0] + byteLen > MAX_ACTION_PARAMS_TOTAL_BYTES) {
      throw new IllegalArgumentException("ActionSync Params total bytes out of bounds");
    }
    if (reader.remaining() < byteLen) {
      throw new IllegalArgumentException("Invalid UTF-16LE wstring");
    }
    totalBytes[0] += byteLen;
    byte[] raw = reader.bytes(byteLen);
    return new String(raw, 0, raw.length - 2, StandardCharsets.UTF_16LE);
  }

  private static void writeWString(PacketWriter writer, String text) {
    String safe = text == null ? "" : text;
    writer.u16(safe.length() + 1);
    writer.bytes(safe.getBytes(StandardCharsets.UTF_16LE));
    writer.u16(0);
  }
}
