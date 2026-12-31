// 【模块职责】提供零冲突的严格 UTF-16LE 宽字符串编解码与改名拒绝回显清洗防御胶囊（L055）。
// 【上游入口与下游输出】次日接线后供 P12WireDecoders、P12TownRenameGivenNameService 与 RoleTextFields 委托调用；对齐 NativeWireCodec 安全契约。
// 【线程模型与不变量】纯无状态静态方法；拒绝 null、负偏移、越界、无尾 NUL、内嵌 NUL 及超 65534 码元回绕，保留原失败哨兵语义。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更后运行 python3 server-source/build.py、org.jfzr.redteam.fuzz.L055_RenameWireFuzzTest 与 TownRenameAndEquipGivenNameRegression。

package org.jfzr.redteam.guards;

import java.nio.charset.StandardCharsets;

/**
 * Stateless wire-string defense capsule (L055) aligned with {@code NativeWireCodec.string}.
 *
 * <p>Blocks silent tail-character truncation on missing NUL terminators, embedded NUL injection,
 * negative/overflow offsets, {@code uint16} header wraparound above 65534 code units, and raw
 * dirty-input reflection on character rename rejection paths.
 */
public final class L055_RenameWireGuard {
  /** Maximum UTF-16 code units excluding the mandatory trailing NUL ({@code 65534 + 1 = 0xFFFF}). */
  public static final int MAX_WIDE_STRING_CODE_UNITS = 65534;

  private L055_RenameWireGuard() {}

  /**
   * Strictly decodes a length-prefixed NUL-terminated UTF-16LE wide string at {@code offset}.
   *
   * <p>Preserves {@code P12WireDecoders.tryReadWideStringAt}'s failure sentinel ({@code ""}) for
   * malformed inputs while also accepting a valid empty string ({@code codeUnits == 1} with
   * trailing {@code 0x00 0x00}).
   */
  public static String decodeStrictWideStringAt(byte[] body, int offset) {
    if (body == null || offset < 0 || offset > body.length - 4) {
      return "";
    }
    int codeUnits = readU16LE(body, offset);
    if (codeUnits < 1) {
      return "";
    }
    long endOffset = (long) offset + 2L + (long) codeUnits * 2L;
    if (endOffset > body.length) {
      return "";
    }
    int end = (int) endOffset;
    if (body[end - 2] != 0 || body[end - 1] != 0) {
      return "";
    }
    String decoded = new String(body, offset + 2, (codeUnits - 1) * 2, StandardCharsets.UTF_16LE);
    if (decoded.indexOf('\u0000') >= 0) {
      return "";
    }
    return decoded;
  }

  /**
   * Companion strict reader matching {@code RoleTextFields.readWstr} return shape
   * {@code Object[]{decodedString, consumedBytes}}.
   *
   * <p>Returns {@code {"", 0}} on any malformed input (including negative offset, null buffer,
   * missing trailing NUL, or embedded NUL), and {@code {"", 4}} for a valid empty string
   * ({@code 0x01 0x00 0x00 0x00}).
   */
  public static Object[] readStrictWstr(byte[] inputPayload, int offset) {
    if (inputPayload == null || offset < 0 || offset > inputPayload.length - 4) {
      return new Object[] {"", 0};
    }
    int codeUnits = readU16LE(inputPayload, offset);
    if (codeUnits < 1) {
      return new Object[] {"", 0};
    }
    long totalBytes = 2L + (long) codeUnits * 2L;
    if ((long) offset + totalBytes > inputPayload.length) {
      return new Object[] {"", 0};
    }
    int end = offset + (int) totalBytes;
    if (inputPayload[end - 2] != 0 || inputPayload[end - 1] != 0) {
      return new Object[] {"", 0};
    }
    String decoded =
        new String(inputPayload, offset + 2, (codeUnits - 1) * 2, StandardCharsets.UTF_16LE);
    if (decoded.indexOf('\u0000') >= 0) {
      return new Object[] {"", 0};
    }
    return new Object[] {decoded, (int) totalBytes};
  }

  /**
   * Strictly encodes a Java string as {@code [uint16 LE (len + 1)][UTF-16LE bytes][0x00 0x00]}.
   *
   * <p>Aligned with {@code NativeWireCodec.java:L241-L280}: rejects {@code null}, embedded
   * {@code '\u0000'}, and strings longer than {@value #MAX_WIDE_STRING_CODE_UNITS} code units to
   * prevent {@code uint16} length-header wraparound.
   */
  public static byte[] encodeStrictWstr(String value) {
    if (value == null) {
      throw new IllegalArgumentException("Wide string value must not be null");
    }
    int length = value.length();
    if (length > MAX_WIDE_STRING_CODE_UNITS) {
      throw new IllegalArgumentException(
          "Wide string exceeds max code units (" + MAX_WIDE_STRING_CODE_UNITS + "): " + length);
    }
    if (value.indexOf('\u0000') >= 0) {
      throw new IllegalArgumentException("Wide string must not contain embedded NUL");
    }
    int totalCodeUnits = length + 1;
    byte[] payload = value.getBytes(StandardCharsets.UTF_16LE);
    byte[] buffer = new byte[2 + payload.length + 2];
    buffer[0] = (byte) (totalCodeUnits & 0xFF);
    buffer[1] = (byte) ((totalCodeUnits >>> 8) & 0xFF);
    System.arraycopy(payload, 0, buffer, 2, payload.length);
    buffer[buffer.length - 2] = 0;
    buffer[buffer.length - 1] = 0;
    return buffer;
  }

  /**
   * Sanitizes {@code AlterationName} for character rename {@code 0x36FF} responses.
   *
   * <p>Returns {@code ""} whenever {@code isValid} is {@code false} (or if {@code requestedName}
   * is null, contains an embedded NUL, or exceeds {@value #MAX_WIDE_STRING_CODE_UNITS}) to block
   * reflecting raw dirty input back to clients.
   */
  public static String sanitizeRejectedAlterationName(String requestedName, boolean isValid) {
    if (!isValid || requestedName == null) {
      return "";
    }
    if (requestedName.length() > MAX_WIDE_STRING_CODE_UNITS
        || requestedName.indexOf('\u0000') >= 0) {
      return "";
    }
    return requestedName;
  }

  private static int readU16LE(byte[] data, int offset) {
    return (data[offset] & 0xFF) | ((data[offset + 1] & 0xFF) << 8);
  }
}
