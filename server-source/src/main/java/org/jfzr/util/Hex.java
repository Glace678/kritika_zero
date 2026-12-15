// 【模块职责】在字节和十六进制诊断文本之间进行转换。
// 【上游入口与下游输出】协议辅助及测试调用编码、解码和定宽显示方法。
// 【线程模型与不变量】无共享可变状态；保持字节次序、宽度和切片不变量。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整格式后运行自有固定字节往返夹具。
package org.jfzr.util;

public final class Hex {
  private static final char[] DIGITS = "0123456789abcdef".toCharArray();

  private Hex() {}

  public static String toHex(byte[] payload) {
    return toHex(payload, 0, payload == null ? 0 : payload.length);
  }

  public static String toHex(byte[] payload, int toHexIndex, int inputToHexIndex) {
    if (payload == null) {
      return "(null)";
    } else {
      int number = Math.min(payload.length, toHexIndex + inputToHexIndex);
      if (toHexIndex >= number) {
        return "";
      } else {
        char[] charArray = new char[(number - toHexIndex) * 2];
        int currentNumber = 0;

        for (int index = toHexIndex; index < number; index++) {
          int localNumber = payload[index] & 255;
          charArray[currentNumber++] = DIGITS[localNumber >>> 4];
          charArray[currentNumber++] = DIGITS[localNumber & 15];
        }

        return new String(charArray);
      }
    }
  }

  public static String dump(byte[] payload, int dumpIndex, int inputDumpIndex) {
    String currentToHex = toHex(payload, dumpIndex, inputDumpIndex);
    int number = Math.min(payload.length, dumpIndex + inputDumpIndex);
    StringBuilder textBuilder = new StringBuilder(currentToHex.length() + (number - dumpIndex) + 8);
    textBuilder.append(currentToHex);
    textBuilder.append("  |");

    for (int index = dumpIndex; index < number; index++) {
      int currentNumber = payload[index] & 255;
      textBuilder.append(currentNumber >= 32 && currentNumber < 127 ? (char) currentNumber : '.');
    }

    textBuilder.append('|');
    return textBuilder.toString();
  }

  public static byte[] fromHex(String fromHexKey) {
    String replaceAll = fromHexKey.replaceAll("[^0-9a-fA-F]", "");
    byte[] buffer = new byte[replaceAll.length() / 2];

    for (int index = 0; index < buffer.length; index++) {
      buffer[index] = (byte) Integer.parseInt(replaceAll.substring(index * 2, index * 2 + 2), 16);
    }

    return buffer;
  }

  public static String u16(byte[] payload, int u16Index) {
    return String.format("0x%04X", payload[u16Index] & 255 | (payload[u16Index + 1] & 255) << 8);
  }

  public static String u32(byte[] payload, int u32Index) {
    return String.format(
        "0x%08X",
        (long) payload[u32Index] & 255L
            | ((long) payload[u32Index + 1] & 255L) << 8
            | ((long) payload[u32Index + 2] & 255L) << 16
            | ((long) payload[u32Index + 3] & 255L) << 24);
  }
}
