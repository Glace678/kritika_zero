// 【模块职责】逐字节解码并校验五条 SecuritySystem C2S 报文，同时提供确定性编码辅助。
// 【上游入口与下游输出】SecurityTelemetryRouter 传入 Packet，输出不可变 TelemetryReport 记录。
// 【线程模型与不变量】无状态纯函数解码器，线程安全；严格拒绝越界长度、非法 UTF-16LE 与未消费尾字节。
// 【安全修改指南（供人类与轻量 AI 阅读）】线格式集中于此类，微调字段后同步运行 L001SecurityTelemetryEnforcementTest。

package org.jfzr.expansion.l001;

import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.Objects;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;

/**
 * Strict, bounded little-endian and UTF-16LE wire codec for the 5 {@code SecuritySystem} C2S
 * telemetry messages. Rejects truncated buffers, out-of-range lengths, malformed UTF-16LE code
 * units, and any unconsumed trailing bytes.
 */
public final class SecurityTelemetryCodec {
  public static final int MAX_BODY_BYTES = 8192;
  public static final int MAX_PATH_CODE_UNITS = 512;
  public static final int MAX_MODULE_CODE_UNITS = 256;
  public static final int MAX_HASH_CODE_UNITS = 128;
  public static final int MAX_HINT_CODE_UNITS = 256;

  private SecurityTelemetryCodec() {}

  public sealed interface TelemetryReport
      permits ResourceHashReport,
          PacketSendStatsReport,
          DllHashReport,
          DiscardedPacketsReport,
          BeingDebuggedReport {
    int opcode();

    String summary();
  }

  public record ResourceHashReport(
      String resourcePath,
      String reportedHash,
      String expectedHash,
      long fileSizeBytes,
      int statusCode)
      implements TelemetryReport {
    public ResourceHashReport {
      Objects.requireNonNull(resourcePath, "resourcePath");
      Objects.requireNonNull(reportedHash, "reportedHash");
      Objects.requireNonNull(expectedHash, "expectedHash");
    }

    @Override
    public int opcode() {
      return SecurityTelemetryOpcodes.OP_CHECK_RESOURCE_HASH;
    }

    @Override
    public String summary() {
      return "resource="
          + resourcePath
          + " reported="
          + reportedHash
          + " expected="
          + expectedHash
          + " size="
          + fileSizeBytes
          + " status="
          + statusCode;
    }
  }

  public record PacketSendStatsReport(
      long windowMs,
      long totalSentPackets,
      long totalSentBytes,
      long peakPacketsPerSec,
      int clientClockDriftMs)
      implements TelemetryReport {
    @Override
    public int opcode() {
      return SecurityTelemetryOpcodes.OP_PACKET_SEND_STATISTICS;
    }

    @Override
    public String summary() {
      return "windowMs="
          + windowMs
          + " packets="
          + totalSentPackets
          + " bytes="
          + totalSentBytes
          + " peakPps="
          + peakPacketsPerSec
          + " driftMs="
          + clientClockDriftMs;
    }
  }

  public record DllHashReport(
      String moduleName,
      String reportedHash,
      String expectedHash,
      long imageSizeBytes,
      int flags)
      implements TelemetryReport {
    public DllHashReport {
      Objects.requireNonNull(moduleName, "moduleName");
      Objects.requireNonNull(reportedHash, "reportedHash");
      Objects.requireNonNull(expectedHash, "expectedHash");
    }

    @Override
    public int opcode() {
      return SecurityTelemetryOpcodes.OP_CHECK_DLL_HASH;
    }

    @Override
    public String summary() {
      return "module="
          + moduleName
          + " reported="
          + reportedHash
          + " expected="
          + expectedHash
          + " size="
          + imageSizeBytes
          + " flags="
          + flags;
    }
  }

  public record DiscardedPacketsReport(
      long windowMs, long discardedCount, int lastDiscardedOpcode, int reasonCode)
      implements TelemetryReport {
    @Override
    public int opcode() {
      return SecurityTelemetryOpcodes.OP_DISCARDED_PACKETS;
    }

    @Override
    public String summary() {
      return "windowMs="
          + windowMs
          + " discarded="
          + discardedCount
          + " lastOp="
          + String.format("0x%04X", lastDiscardedOpcode)
          + " reason="
          + reasonCode;
    }
  }

  public record BeingDebuggedReport(
      int debuggerFlags, int detectionMethod, long clientTickMs, String processHint)
      implements TelemetryReport {
    public BeingDebuggedReport {
      Objects.requireNonNull(processHint, "processHint");
    }

    @Override
    public int opcode() {
      return SecurityTelemetryOpcodes.OP_BEING_DEBUGGED;
    }

    @Override
    public String summary() {
      return "flags="
          + debuggerFlags
          + " method="
          + detectionMethod
          + " tickMs="
          + clientTickMs
          + " hint="
          + processHint;
    }
  }

  /** Decodes a supported SecuritySystem C2S packet and requires exact consumption of all bytes. */
  public static TelemetryReport decode(Packet packet) {
    if (packet == null) {
      throw new IllegalArgumentException("packet must not be null");
    }
    return decode(packet.opcode(), packet.body());
  }

  /** Decodes raw body bytes for a supported SecuritySystem C2S opcode. */
  public static TelemetryReport decode(int opcode, byte[] body) {
    if (!SecurityTelemetryOpcodes.supports(opcode)) {
      throw new IllegalArgumentException(
          "Unsupported security telemetry opcode: " + String.format("0x%04X", opcode));
    }
    if (body == null) {
      throw new IllegalArgumentException("packet body must not be null");
    }
    if (body.length > MAX_BODY_BYTES) {
      throw new IllegalArgumentException(
          "packet body exceeds limit: " + body.length + " > " + MAX_BODY_BYTES);
    }

    BoundedReader reader = new BoundedReader(body);
    TelemetryReport report =
        switch (opcode) {
          case SecurityTelemetryOpcodes.OP_CHECK_RESOURCE_HASH -> decodeResourceHash(reader);
          case SecurityTelemetryOpcodes.OP_PACKET_SEND_STATISTICS -> decodePacketSendStats(reader);
          case SecurityTelemetryOpcodes.OP_CHECK_DLL_HASH -> decodeDllHash(reader);
          case SecurityTelemetryOpcodes.OP_DISCARDED_PACKETS -> decodeDiscardedPackets(reader);
          case SecurityTelemetryOpcodes.OP_BEING_DEBUGGED -> decodeBeingDebugged(reader);
          default -> throw new IllegalArgumentException("Unsupported opcode: " + opcode);
        };
    reader.requireFullyConsumed();
    return report;
  }

  public static Packet encode(TelemetryReport report) {
    Objects.requireNonNull(report, "report");
    PacketWriter writer = new PacketWriter();
    if (report instanceof ResourceHashReport r) {
      writeWideString(writer, r.resourcePath(), MAX_PATH_CODE_UNITS);
      writeWideString(writer, r.reportedHash(), MAX_HASH_CODE_UNITS);
      writeWideString(writer, r.expectedHash(), MAX_HASH_CODE_UNITS);
      writer.u64(r.fileSizeBytes());
      writer.u32(r.statusCode());
    } else if (report instanceof PacketSendStatsReport s) {
      writer.u64(s.windowMs());
      writer.u64(s.totalSentPackets());
      writer.u64(s.totalSentBytes());
      writer.u32(s.peakPacketsPerSec());
      writer.u32(Integer.toUnsignedLong(s.clientClockDriftMs()));
    } else if (report instanceof DllHashReport d) {
      writeWideString(writer, d.moduleName(), MAX_MODULE_CODE_UNITS);
      writeWideString(writer, d.reportedHash(), MAX_HASH_CODE_UNITS);
      writeWideString(writer, d.expectedHash(), MAX_HASH_CODE_UNITS);
      writer.u64(d.imageSizeBytes());
      writer.u32(d.flags());
    } else if (report instanceof DiscardedPacketsReport p) {
      writer.u64(p.windowMs());
      writer.u64(p.discardedCount());
      writer.u16(p.lastDiscardedOpcode());
      writer.u16(p.reasonCode());
    } else if (report instanceof BeingDebuggedReport b) {
      writer.u32(b.debuggerFlags());
      writer.u32(b.detectionMethod());
      writer.u64(b.clientTickMs());
      writeWideString(writer, b.processHint(), MAX_HINT_CODE_UNITS);
    }
    return new Packet(report.opcode(), writer.toByteArray());
  }

  private static ResourceHashReport decodeResourceHash(BoundedReader reader) {
    String path = reader.readStrictUtf16Le(MAX_PATH_CODE_UNITS);
    String reported = reader.readStrictUtf16Le(MAX_HASH_CODE_UNITS);
    String expected = reader.readStrictUtf16Le(MAX_HASH_CODE_UNITS);
    long fileSize = reader.readU64();
    int statusCode = reader.readI32();
    return new ResourceHashReport(path, reported, expected, fileSize, statusCode);
  }

  private static PacketSendStatsReport decodePacketSendStats(BoundedReader reader) {
    long windowMs = reader.readU64();
    long totalSentPackets = reader.readU64();
    long totalSentBytes = reader.readU64();
    long peakPacketsPerSec = reader.readU32();
    int clientClockDriftMs = reader.readI32();
    return new PacketSendStatsReport(
        windowMs, totalSentPackets, totalSentBytes, peakPacketsPerSec, clientClockDriftMs);
  }

  private static DllHashReport decodeDllHash(BoundedReader reader) {
    String moduleName = reader.readStrictUtf16Le(MAX_MODULE_CODE_UNITS);
    String reported = reader.readStrictUtf16Le(MAX_HASH_CODE_UNITS);
    String expected = reader.readStrictUtf16Le(MAX_HASH_CODE_UNITS);
    long imageSize = reader.readU64();
    int flags = reader.readI32();
    return new DllHashReport(moduleName, reported, expected, imageSize, flags);
  }

  private static DiscardedPacketsReport decodeDiscardedPackets(BoundedReader reader) {
    long windowMs = reader.readU64();
    long discardedCount = reader.readU64();
    int lastOpcode = reader.readU16();
    int reasonCode = reader.readU16();
    return new DiscardedPacketsReport(windowMs, discardedCount, lastOpcode, reasonCode);
  }

  private static BeingDebuggedReport decodeBeingDebugged(BoundedReader reader) {
    int debuggerFlags = reader.readI32();
    int detectionMethod = reader.readI32();
    long clientTickMs = reader.readU64();
    String processHint = reader.readStrictUtf16Le(MAX_HINT_CODE_UNITS);
    return new BeingDebuggedReport(debuggerFlags, detectionMethod, clientTickMs, processHint);
  }

  private static void writeWideString(PacketWriter writer, String text, int maxCodeUnits) {
    Objects.requireNonNull(text, "text");
    if (text.indexOf('\0') >= 0) {
      throw new IllegalArgumentException("Wide string must not contain embedded NUL");
    }
    int codeUnits = text.length() + 1;
    if (codeUnits > maxCodeUnits) {
      throw new IllegalArgumentException("Wide string exceeds limit: " + codeUnits);
    }
    writer.u16(codeUnits);
    writer.bytes(text.getBytes(StandardCharsets.UTF_16LE));
    writer.u16(0);
  }

  private static final class BoundedReader {
    private final byte[] data;
    private int pos;

    BoundedReader(byte[] data) {
      this.data = data;
    }

    int remaining() {
      return data.length - pos;
    }

    void requireRemaining(int needed) {
      if (needed < 0 || remaining() < needed) {
        throw new IllegalArgumentException(
            "Truncated payload: need " + needed + " bytes, remaining=" + remaining());
      }
    }

    void requireFullyConsumed() {
      if (remaining() != 0) {
        throw new IllegalArgumentException("Unconsumed trailing bytes: " + remaining());
      }
    }

    int readU16() {
      requireRemaining(2);
      int value = (data[pos] & 0xFF) | ((data[pos + 1] & 0xFF) << 8);
      pos += 2;
      return value;
    }

    int readI32() {
      requireRemaining(4);
      int value =
          (data[pos] & 0xFF)
              | ((data[pos + 1] & 0xFF) << 8)
              | ((data[pos + 2] & 0xFF) << 16)
              | ((data[pos + 3] & 0xFF) << 24);
      pos += 4;
      return value;
    }

    long readU32() {
      return Integer.toUnsignedLong(readI32());
    }

    long readU64() {
      requireRemaining(8);
      long value = 0L;
      for (int i = 0; i < 8; i++) {
        value |= ((long) (data[pos + i] & 0xFF)) << (i * 8);
      }
      pos += 8;
      return value;
    }

    String readStrictUtf16Le(int maxCodeUnits) {
      int codeUnits = readU16();
      if (codeUnits < 1 || codeUnits > maxCodeUnits) {
        throw new IllegalArgumentException(
            "UTF-16LE codeUnits out of bounds: " + codeUnits + " (max=" + maxCodeUnits + ")");
      }
      int byteLen = codeUnits * 2;
      requireRemaining(byteLen);
      int start = pos;
      pos += byteLen;
      if (data[start + byteLen - 2] != 0 || data[start + byteLen - 1] != 0) {
        throw new IllegalArgumentException("UTF-16LE string missing NUL terminator");
      }
      CharsetDecoder decoder =
          StandardCharsets.UTF_16LE
              .newDecoder()
              .onMalformedInput(CodingErrorAction.REPORT)
              .onUnmappableCharacter(CodingErrorAction.REPORT);
      try {
        CharBuffer decoded = decoder.decode(ByteBuffer.wrap(data, start, byteLen - 2));
        String text = decoded.toString();
        if (text.indexOf('\0') >= 0) {
          throw new IllegalArgumentException("UTF-16LE string contains embedded NUL");
        }
        return text;
      } catch (CharacterCodingException failure) {
        throw new IllegalArgumentException("Invalid UTF-16LE sequence", failure);
      }
    }
  }
}
