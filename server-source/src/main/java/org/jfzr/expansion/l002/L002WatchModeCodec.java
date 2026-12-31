// 【模块职责】安全编解码 0x55C3 观战请求与 0xE34F、0x6B10 原版下行观战报文。
// 【上游入口与下游输出】DevEnvGuardRouter_PR997 与 L002WatchModeRegistry 调用，严格对齐 p12_s2c_catalog.tsv 线布局。
// 【线程模型与不变量】无共享可变状态；严格锁定 WatchLoadEnd 为 0x6B10 (27408)，禁止使用公式推导值 0xADB2。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更字段或边界校验后运行 L002WatchModeIsolationTest 并核对 P12BinaryWireCodec。

package org.jfzr.expansion.l002;

import java.nio.charset.StandardCharsets;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;

public final class L002WatchModeCodec {
  /** ToServer::DevEnvSystem::RequestWatchMode (21955). */
  public static final int OP_REQUEST_WATCH_MODE = 0x55C3;

  /** FromServer::DevEnvSystem::WatchModeResult (58191, p12_s2c_catalog.tsv:262). */
  public static final int OP_WATCH_MODE_RESULT = 0xE34F;

  /** FromServer::StageSystem::WatchLoadEnd (27408, p12_s2c_catalog.tsv:844 from bin32/JFZR.exe). */
  public static final int OP_WATCH_LOAD_END = 0x6B10;

  /** Formula-derived wrong opcode in opcodes.csv:1093; forbidden for WatchLoadEnd emission. */
  public static final int FORBIDDEN_FORMULA_WATCH_LOAD_END = 0xADB2;

  public static final int MIN_REQUEST_BYTES = 5;
  public static final int MAX_REQUEST_BYTES = 135;
  public static final int MAX_PASSWORD_BYTES = 128;
  public static final int WATCH_MODE_RESULT_BYTES = 5;
  public static final int WATCH_LOAD_END_BYTES = 24;

  private L002WatchModeCodec() {}

  public record WatchModeRequest(int targetSerial, boolean enable, String password) {}

  public record WatchModeResult(int targetSerial, boolean enable) {}

  public record WatchLoadEnd(float[] startPosition, float[] startDirection) {
    public WatchLoadEnd {
      startPosition = sanitizeVec3(startPosition, 0.0f, 0.0f, 0.0f);
      startDirection = sanitizeVec3(startDirection, 0.0f, 0.0f, 1.0f);
    }
  }

  public static Packet encodeRequestWatchMode(int targetSerial, boolean enable) {
    return encodeRequestWatchMode(targetSerial, enable, "");
  }

  public static Packet encodeRequestWatchMode(int targetSerial, boolean enable, String password) {
    PacketWriter writer = new PacketWriter();
    writer.u32(Integer.toUnsignedLong(targetSerial));
    writer.u8(enable ? 1 : 0);
    if (password != null && !password.isEmpty()) {
      byte[] utf8 = password.getBytes(StandardCharsets.UTF_8);
      if (utf8.length > MAX_PASSWORD_BYTES) {
        throw new IllegalArgumentException("watch password exceeds limit: " + utf8.length);
      }
      writer.u16(utf8.length);
      writer.bytes(utf8);
    }
    return new Packet(OP_REQUEST_WATCH_MODE, writer.toByteArray());
  }

  public static WatchModeRequest decodeRequestWatchMode(byte[] body) {
    if (body == null || body.length < MIN_REQUEST_BYTES || body.length > MAX_REQUEST_BYTES) {
      return null;
    }
    PacketReader reader = new PacketReader(body);
    int targetSerial = (int) reader.u32();
    int enableByte = reader.u8();
    if (enableByte != 0 && enableByte != 1) {
      return null;
    }
    String password = decodeOptionalPassword(reader);
    if (password == null) {
      return null;
    }
    return new WatchModeRequest(targetSerial, enableByte == 1, password);
  }

  private static String decodeOptionalPassword(PacketReader reader) {
    if (reader.remaining() == 0) {
      return "";
    }
    if (reader.remaining() < 2) {
      return null;
    }
    int len = reader.u16();
    if (len > MAX_PASSWORD_BYTES || len != reader.remaining()) {
      return null;
    }
    return new String(reader.bytes(len), StandardCharsets.UTF_8);
  }

  /** Encodes FromServer::DevEnvSystem::WatchModeResult (0xE34F): TargetSerial|i32;Enable|bool. */
  public static Packet encodeWatchModeResult(int targetSerial, boolean enable) {
    PacketWriter writer = new PacketWriter();
    writer.u32(Integer.toUnsignedLong(targetSerial));
    writer.u8(enable ? 1 : 0);
    return new Packet(OP_WATCH_MODE_RESULT, writer.toByteArray());
  }

  public static WatchModeResult decodeWatchModeResult(Packet packet) {
    if (packet == null || packet.opcode() != OP_WATCH_MODE_RESULT) {
      throw new IllegalArgumentException("unexpected opcode for WatchModeResult");
    }
    byte[] body = packet.body();
    if (body == null || body.length != WATCH_MODE_RESULT_BYTES) {
      throw new IllegalArgumentException("invalid WatchModeResult payload length");
    }
    PacketReader reader = new PacketReader(body);
    int targetSerial = (int) reader.u32();
    int enableByte = reader.u8();
    if (enableByte != 0 && enableByte != 1) {
      throw new IllegalArgumentException("invalid WatchModeResult bool byte: " + enableByte);
    }
    return new WatchModeResult(targetSerial, enableByte == 1);
  }

  /** Encodes FromServer::StageSystem::WatchLoadEnd (0x6B10): StartPosition|vec3f;StartDirection|vec3f. */
  public static Packet encodeWatchLoadEnd(float[] startPosition, float[] startDirection) {
    float[] pos = sanitizeVec3(startPosition, 0.0f, 0.0f, 0.0f);
    float[] dir = sanitizeVec3(startDirection, 0.0f, 0.0f, 1.0f);
    PacketWriter writer = new PacketWriter();
    writer.f32(pos[0]).f32(pos[1]).f32(pos[2]);
    writer.f32(dir[0]).f32(dir[1]).f32(dir[2]);
    return new Packet(OP_WATCH_LOAD_END, writer.toByteArray());
  }

  public static WatchLoadEnd decodeWatchLoadEnd(Packet packet) {
    if (packet == null || packet.opcode() != OP_WATCH_LOAD_END) {
      throw new IllegalArgumentException("unexpected opcode for WatchLoadEnd");
    }
    byte[] body = packet.body();
    if (body == null || body.length != WATCH_LOAD_END_BYTES) {
      throw new IllegalArgumentException("invalid WatchLoadEnd payload length");
    }
    PacketReader reader = new PacketReader(body);
    float[] pos = new float[] {readFloat(reader), readFloat(reader), readFloat(reader)};
    float[] dir = new float[] {readFloat(reader), readFloat(reader), readFloat(reader)};
    return new WatchLoadEnd(pos, dir);
  }

  private static float readFloat(PacketReader reader) {
    return Float.intBitsToFloat((int) reader.u32());
  }

  private static float[] sanitizeVec3(float[] vec, float defX, float defY, float defZ) {
    if (vec == null || vec.length < 3) {
      return new float[] {defX, defY, defZ};
    }
    float x = Float.isFinite(vec[0]) ? vec[0] : defX;
    float y = Float.isFinite(vec[1]) ? vec[1] : defY;
    float z = Float.isFinite(vec[2]) ? vec[2] : defZ;
    return new float[] {x, y, z};
  }
}
