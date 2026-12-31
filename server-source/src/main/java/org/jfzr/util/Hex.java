// 【模块职责】在字节和十六进制诊断文本之间进行转换。
// 【上游入口与下游输出】协议辅助及测试调用编码、解码和定宽显示方法。
// 【线程模型与不变量】无共享可变状态；保持字节次序、宽度和切片不变量。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整格式后运行自有固定字节往返夹具。
package org.jfzr.util;

import java.util.Arrays;
import java.util.Locale;

public final class Hex {
  public static final int MAX_FROM_HEX_CHARS = 1_048_576;
  private static final int MAX_TO_HEX_BYTES = Integer.MAX_VALUE / 2;
  private static final int MAX_DUMP_BYTES = (Integer.MAX_VALUE - 8) / 3;
  private static final char[] DIGITS = "0123456789abcdef".toCharArray();
  private static final byte[] NIBBLE_TABLE = buildNibbleTable();

  private Hex() {}

  public static String toHex(byte[] payload) {
    return toHex(payload, 0, payload == null ? 0 : payload.length);
  }

  public static String toHex(byte[] payload, int toHexIndex, int inputToHexIndex) {
    validateSliceArgs(toHexIndex, inputToHexIndex);
    if (payload == null) {
      return "(null)";
    }
    int count = sliceCount(payload.length, toHexIndex, inputToHexIndex);
    if (count == 0) {
      return "";
    }
    if (count > MAX_TO_HEX_BYTES) {
      throw new IllegalArgumentException("十六进制输出长度溢出: " + count);
    }
    char[] charArray = new char[count * 2];
    int end = toHexIndex + count;
    int currentNumber = 0;

    for (int index = toHexIndex; index < end; index++) {
      int localNumber = payload[index] & 255;
      charArray[currentNumber++] = DIGITS[localNumber >>> 4];
      charArray[currentNumber++] = DIGITS[localNumber & 15];
    }

    return new String(charArray);
  }

  public static String dump(byte[] payload, int dumpIndex, int inputDumpIndex) {
    validateSliceArgs(dumpIndex, inputDumpIndex);
    if (payload == null) {
      return "(null)  ||";
    }
    int count = sliceCount(payload.length, dumpIndex, inputDumpIndex);
    if (count > MAX_DUMP_BYTES) {
      throw new IllegalArgumentException("十六进制转储长度溢出: " + count);
    }
    String currentToHex = toHex(payload, dumpIndex, count);
    int end = dumpIndex + count;
    StringBuilder textBuilder = new StringBuilder(currentToHex.length() + count + 8);
    textBuilder.append(currentToHex);
    textBuilder.append("  |");

    for (int index = dumpIndex; index < end; index++) {
      int currentNumber = payload[index] & 255;
      textBuilder.append(currentNumber >= 32 && currentNumber < 127 ? (char) currentNumber : '.');
    }

    textBuilder.append('|');
    return textBuilder.toString();
  }

  public static byte[] fromHex(String fromHexKey) {
    if (fromHexKey == null) {
      throw new IllegalArgumentException("十六进制字符串不能为 null");
    }
    int length = fromHexKey.length();
    if (length > MAX_FROM_HEX_CHARS) {
      throw new IllegalArgumentException(
          "十六进制字符串长度超限: " + length + " > " + MAX_FROM_HEX_CHARS);
    }
    if ((length & 1) != 0) {
      throw new IllegalArgumentException("十六进制字符串长度必须为偶数: " + length);
    }
    byte[] buffer = new byte[length >>> 1];
    for (int i = 0, out = 0; i < length; i += 2, out++) {
      int high = decodeNibble(fromHexKey.charAt(i), i);
      int low = decodeNibble(fromHexKey.charAt(i + 1), i + 1);
      buffer[out] = (byte) ((high << 4) | low);
    }
    return buffer;
  }

  public static String u16(byte[] payload, int u16Index) {
    validateFixedRead(payload, u16Index, 2);
    return String.format(
        Locale.ROOT, "0x%04X", payload[u16Index] & 255 | (payload[u16Index + 1] & 255) << 8);
  }

  public static String u32(byte[] payload, int u32Index) {
    validateFixedRead(payload, u32Index, 4);
    return String.format(
        Locale.ROOT,
        "0x%08X",
        (long) payload[u32Index] & 255L
            | ((long) payload[u32Index + 1] & 255L) << 8
            | ((long) payload[u32Index + 2] & 255L) << 16
            | ((long) payload[u32Index + 3] & 255L) << 24);
  }

  private static void validateSliceArgs(int offset, int length) {
    if (offset < 0 || length < 0) {
      throw new IllegalArgumentException(
          "偏移与长度必须为非负数: offset=" + offset + ", length=" + length);
    }
  }

  private static int sliceCount(int payloadLength, int offset, int requestedLength) {
    if (offset >= payloadLength || requestedLength == 0) {
      return 0;
    }
    return Math.min(payloadLength - offset, requestedLength);
  }

  private static void validateFixedRead(byte[] payload, int index, int width) {
    if (payload == null) {
      throw new IllegalArgumentException("字节数组不能为 null");
    }
    if (index < 0 || index > payload.length - width) {
      throw new IllegalArgumentException(
          "偏移越界: index=" + index + ", width=" + width + ", length=" + payload.length);
    }
  }

  private static byte[] buildNibbleTable() {
    byte[] table = new byte[128];
    Arrays.fill(table, (byte) -1);
    for (int ch = '0'; ch <= '9'; ch++) {
      table[ch] = (byte) (ch - '0');
    }
    for (int ch = 'a'; ch <= 'f'; ch++) {
      table[ch] = (byte) (ch - 'a' + 10);
    }
    for (int ch = 'A'; ch <= 'F'; ch++) {
      table[ch] = (byte) (ch - 'A' + 10);
    }
    return table;
  }

  private static int decodeNibble(char ch, int position) {
    if (ch >= NIBBLE_TABLE.length) {
      throw new IllegalArgumentException("位置 " + position + " 存在非法十六进制字符");
    }
    int value = NIBBLE_TABLE[ch];
    if (value < 0) {
      throw new IllegalArgumentException("位置 " + position + " 存在非法十六进制字符");
    }
    return value;
  }
}
