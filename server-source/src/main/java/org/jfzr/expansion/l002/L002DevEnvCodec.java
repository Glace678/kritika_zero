// 【模块职责】严格按 p12_s2c_catalog.tsv 原版布局编解码 DevEnvSystem 回执报文，并安全提取受控命令名。
// 【上游入口与下游输出】DevEnvGuardRouter_PR975 仅在合法 GM 且显式开启调试开关时调用编码；禁止构造 0x3BCE 等修改类报文。
// 【线程模型与不变量】全静态无状态；输出字节严格匹配 p12_s2c_catalog.tsv:257-261 的字段顺序、类型与数组标签。
// 【安全修改指南（供人类与轻量 AI 阅读）】保持与 p12_s2c_catalog.tsv 一致，禁止引入 0x3BCE 编码器，改后跑 L002DevEnvCheatGuardTest。

package org.jfzr.expansion.l002;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.RoleListBuilder;

/**
 * Wire-exact codec for {@code DevEnvSystem} S2C packets defined in {@code p12_s2c_catalog.tsv}
 * lines 257-261. Intentionally omits any encoder for {@code ChangeParallelMazePointByCheat
 * (0x3BCE)}.
 */
public final class L002DevEnvCodec {
  // C2S opcodes (ClientUplinkTable.java:429,433-434)
  public static final int OP_C2S_CHEAT = 0x0C98; // 3224
  public static final int OP_C2S_CHEAT_OPTION_LIST = 0x88D2; // 35026
  public static final int OP_C2S_CHEAT_COMMAND_LIST = 0xB0DA; // 45274

  // S2C opcodes (p12_s2c_catalog.tsv:257-261)
  public static final int OP_S2C_CHEAT_OPTION_LIST = 0x39E5; // 14821
  public static final int OP_S2C_FORBIDDEN_PARALLEL_MAZE_CHEAT = 0x3BCE; // 15310 (blocked)
  public static final int OP_S2C_CHEAT_COMMAND_LIST = 0x82C5; // 33477
  public static final int OP_S2C_CHEAT_RESULT = 0xB7C5; // 47045
  public static final int OP_S2C_SET_ADMIN = 0xC88C; // 51340

  // Array field tags from p12_s2c_catalog.tsv:257,259
  public static final int TAG_OPTION_LIST = 59125;
  public static final int TAG_COMMAND_LIST = 49420;
  public static final int ARRAY_TYPE_TAG = P12BinaryWireCodec.ARRAY_TYPE_TAG; // 14652

  private static final int MAX_COMMAND_CODE_UNITS = 128;

  public record CheatResultView(String cheatCommand, String result) {}

  public record CheatOptionListView(
      String commandName, boolean isServerCommand, List<String> optionList) {}

  private L002DevEnvCodec() {}

  /** Encodes {@code CheatResult (0xB7C5)}: {@code CheatCommand|wstring;Result|wstring}. */
  public static Packet encodeCheatResult(String cheatCommand, String result) {
    return P12BinaryWireCodec.encodeS2c(
        OP_S2C_CHEAT_RESULT,
        Map.of(
            "CheatCommand", sanitizeText(cheatCommand),
            "Result", sanitizeText(result)));
  }

  /**
   * Encodes {@code CheatOptionList (0x39E5)}: {@code
   * CommandName|wstring;IsServerCommand|bool;OptionList|array|59125|14652}.
   */
  public static Packet encodeCheatOptionList(
      String commandName, boolean isServerCommand, List<String> options) {
    P12BinaryWireCodec.ContainerPayload optionPayload = encodeWideStringArray(options);
    return P12BinaryWireCodec.encodeS2c(
        OP_S2C_CHEAT_OPTION_LIST,
        Map.of(
            "CommandName", sanitizeText(commandName),
            "IsServerCommand", isServerCommand,
            "OptionList", optionPayload));
  }

  /**
   * Encodes {@code CheatCommandList (0x82C5)}: {@code CommandList|array|49420|14652}.
   */
  public static Packet encodeCheatCommandList(List<String> commands) {
    P12BinaryWireCodec.ContainerPayload commandPayload = encodeWideStringArray(commands);
    return P12BinaryWireCodec.encodeS2c(
        OP_S2C_CHEAT_COMMAND_LIST, Map.of("CommandList", commandPayload));
  }

  /** Encodes {@code SetAdmin (0xC88C)}: {@code EMPTY}. */
  public static Packet encodeSetAdmin() {
    return P12BinaryWireCodec.encodeS2c(OP_S2C_SET_ADMIN, Map.of());
  }

  public static CheatResultView decodeCheatResult(byte[] body) {
    Map<String, Object> fields = P12BinaryWireCodec.decodeS2c(OP_S2C_CHEAT_RESULT, body);
    return new CheatResultView(
        String.valueOf(fields.get("CheatCommand")), String.valueOf(fields.get("Result")));
  }

  public static CheatOptionListView decodeCheatOptionList(byte[] body) {
    PacketReader reader = new PacketReader(body);
    String commandName = readWideString(reader);
    int rawBool = reader.u8();
    if (rawBool > 1) {
      throw new IllegalArgumentException("Invalid bool byte: " + rawBool);
    }
    List<String> options = readWideStringArray(reader, TAG_OPTION_LIST);
    ensureNoTrailingBytes(reader, OP_S2C_CHEAT_OPTION_LIST);
    return new CheatOptionListView(commandName, rawBool == 1, options);
  }

  public static List<String> decodeCheatCommandList(byte[] body) {
    PacketReader reader = new PacketReader(body);
    List<String> commands = readWideStringArray(reader, TAG_COMMAND_LIST);
    ensureNoTrailingBytes(reader, OP_S2C_CHEAT_COMMAND_LIST);
    return commands;
  }

  /**
   * Best-effort extraction of an optional leading UTF-16LE command name from a C2S payload. Must
   * only be called after zero-trust GM authorization succeeds.
   */
  public static String extractOptionalCommandName(byte[] c2sBody) {
    if (c2sBody == null || c2sBody.length < 4) {
      return "";
    }
    PacketReader reader = new PacketReader(c2sBody);
    int codeUnits = reader.u16();
    if (codeUnits < 1 || codeUnits > MAX_COMMAND_CODE_UNITS || codeUnits * 2 > reader.remaining()) {
      return "";
    }
    byte[] raw = reader.bytes(codeUnits * 2);
    if (raw[raw.length - 1] != 0 || raw[raw.length - 2] != 0) {
      return "";
    }
    String decoded = new String(raw, 0, raw.length - 2, StandardCharsets.UTF_16LE);
    return sanitizeText(decoded);
  }

  private static P12BinaryWireCodec.ContainerPayload encodeWideStringArray(List<String> values) {
    if (values == null || values.isEmpty()) {
      return P12BinaryWireCodec.ContainerPayload.arrayOf(List.of(), 0);
    }
    List<byte[]> items = new ArrayList<>(values.size());
    for (String value : values) {
      items.add(RoleListBuilder.wstr(sanitizeText(value)));
    }
    return P12BinaryWireCodec.ContainerPayload.arrayOf(items, 0);
  }

  private static List<String> readWideStringArray(PacketReader reader, int expectedTag) {
    int actualTag = reader.u16();
    int actualType = reader.u16();
    if (actualTag != expectedTag || actualType != ARRAY_TYPE_TAG) {
      throw new IllegalArgumentException(
          "Array header mismatch tag=" + actualTag + " type=" + actualType);
    }
    long rawCount = reader.u32();
    if (rawCount < 0L || rawCount > 1024L) {
      throw new IllegalArgumentException("Invalid array count: " + rawCount);
    }
    int count = (int) rawCount;
    List<String> items = new ArrayList<>(count);
    for (int index = 0; index < count; index++) {
      items.add(readWideString(reader));
    }
    return List.copyOf(items);
  }

  private static String readWideString(PacketReader reader) {
    int codeUnits = reader.u16();
    if (codeUnits < 1 || codeUnits * 2 > reader.remaining()) {
      throw new IllegalArgumentException("Invalid wide string length: " + codeUnits);
    }
    byte[] raw = reader.bytes(codeUnits * 2);
    if (raw[raw.length - 1] != 0 || raw[raw.length - 2] != 0) {
      throw new IllegalArgumentException("Unterminated wide string");
    }
    return new String(raw, 0, raw.length - 2, StandardCharsets.UTF_16LE);
  }

  private static void ensureNoTrailingBytes(PacketReader reader, int opcode) {
    if (reader.remaining() != 0) {
      throw new IllegalArgumentException(
          "Unread trailing bytes=" + reader.remaining() + " op=" + opcode);
    }
  }

  private static String sanitizeText(String raw) {
    if (raw == null || raw.isEmpty()) {
      return "";
    }
    StringBuilder clean = new StringBuilder(Math.min(raw.length(), MAX_COMMAND_CODE_UNITS));
    for (int index = 0; index < raw.length() && clean.length() < MAX_COMMAND_CODE_UNITS; index++) {
      char ch = raw.charAt(index);
      if (!Character.isISOControl(ch)) {
        clean.append(ch);
      }
    }
    return clean.toString().trim();
  }
}
