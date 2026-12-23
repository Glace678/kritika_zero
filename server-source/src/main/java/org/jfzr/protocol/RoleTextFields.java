// 【模块职责】写入角色展示字段中的文本、整数与数组拼接。
// 【上游入口与下游输出】角色帧组件传入显示字段，接收同布局的字节串。
// 【线程模型与不变量】纯组帧方法，不缓存角色身份或连接状态。
// 【安全修改指南（供人类与轻量 AI 阅读）】核对 UTF-16 长度、大小端及空文本。
// UTF-16 strings, endian integers and byte-array joins.
package org.jfzr.protocol;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

final class RoleTextFields {
  private static final Logger log = LoggerFactory.getLogger(RoleListBuilder.class);
  private RoleTextFields() {}

  static byte[] wstr(String wstrKey) {
    byte[] currentPayload = (wstrKey + "\u0000").getBytes(StandardCharsets.UTF_16LE);
    byte[] buffer = new byte[2 + currentPayload.length];
    buffer[0] = (byte) (currentPayload.length / 2 & 0xFF);
    buffer[1] = (byte) (currentPayload.length / 2 >> 8 & 0xFF);
    System.arraycopy(currentPayload, 0, buffer, 2, currentPayload.length);
    return buffer;
  }

  static Object[] readWstr(byte[] inputPayload, int offset) {
    if (offset + 2 > inputPayload.length) {
      return new Object[] {"", 0};
    } else {
      int number = inputPayload[offset] & 255 | (inputPayload[offset + 1] & 255) << 8;
      int currentNumber = offset + 2 + number * 2;
      return number > 0 && currentNumber <= inputPayload.length
          ? new Object[] {
            new String(inputPayload, offset + 2, number * 2, StandardCharsets.UTF_16LE)
                .replace("\u0000", ""),
            2 + number * 2
          }
          : new Object[] {"", 0};
    }
  }

  static int wstrLen(byte[] inputPayload, int wstrLenIndex) {
    if (wstrLenIndex + 2 > inputPayload.length) {
      return 0;
    } else {
      int number = inputPayload[wstrLenIndex] & 255 | (inputPayload[wstrLenIndex + 1] & 255) << 8;
      int currentNumber = 2 + number * 2;
      return wstrLenIndex + currentNumber <= inputPayload.length && number > 0 ? currentNumber : 0;
    }
  }

  static byte[] replaceEqualLengthWString(
      byte[] inputPayload,
      String replaceEqualLengthWStringKey,
      String inputReplaceEqualLengthWStringKey) {
    if (inputPayload == null
        || replaceEqualLengthWStringKey == null
        || inputReplaceEqualLengthWStringKey == null
        || replaceEqualLengthWStringKey.equals(inputReplaceEqualLengthWStringKey)) {
      return inputPayload;
    }
    byte[] currentWstr = wstr(replaceEqualLengthWStringKey);
    String currentEqualize =
        equalize(inputReplaceEqualLengthWStringKey, replaceEqualLengthWStringKey.length());
    byte[] localWstr = wstr(currentEqualize);
    if (currentWstr.length != localWstr.length) {
      log.warn(
          "[RoleList] 等长替换长度不匹配：{}({}) -> {}({})，跳过",
          new Object[] {
            replaceEqualLengthWStringKey,
            replaceEqualLengthWStringKey.length(),
            inputReplaceEqualLengthWStringKey,
            inputReplaceEqualLengthWStringKey.length()
          });
      return inputPayload;
    }
    int number = 0;

    for (int index = 0; index + currentWstr.length <= inputPayload.length; index++) {
      if (matchesAt(inputPayload, index, currentWstr)) {
        System.arraycopy(localWstr, 0, inputPayload, index, localWstr.length);
        number++;
        index += localWstr.length - 1;
      }
    }

    if (number > 0) {
      log.info(
          "[RoleList]   等长替换 {} -> {}（{} 处，总长不变={}B）",
          new Object[] {
            replaceEqualLengthWStringKey,
            currentEqualize.replace("\u0000", "\\0"),
            number,
            inputPayload.length
          });
    }

    return inputPayload;
  }

  private static boolean matchesAt(byte[] inputPayload, int from, byte[] expected) {
    for (int index = 0; index < expected.length; index++) {
      if (inputPayload[from + index] != expected[index]) {
        return false;
      }
    }
    return true;
  }

  private static String equalize(String equalizeKey, int equalizeIndex) {
    if (equalizeKey == null) {
      equalizeKey = "";
    }

    if (equalizeKey.length() >= equalizeIndex) {
      return equalizeKey.substring(0, equalizeIndex - 1) + "\u0000";
    } else {
      StringBuilder textBuilder = new StringBuilder(equalizeIndex);
      textBuilder.append(equalizeKey);

      for (int length = equalizeKey.length(); length < equalizeIndex; length++) {
        textBuilder.append('\u0000');
      }

      return textBuilder.toString();
    }
  }

  static byte[] replaceAllWStrings(
      byte[] inputPayload, String replaceAllWStringsKey, String inputReplaceAllWStringsKey) {
    if (inputPayload != null
        && replaceAllWStringsKey != null
        && inputReplaceAllWStringsKey != null
        && !replaceAllWStringsKey.equals(inputReplaceAllWStringsKey)) {
      byte[] currentWstr = wstr(replaceAllWStringsKey);
      byte[] localWstr = wstr(inputReplaceAllWStringsKey);
      ByteArrayOutputStream payloadStream = new ByteArrayOutputStream(inputPayload.length);
      int number = 0;

      while (number < inputPayload.length) {
        boolean enabled =
            number + currentWstr.length <= inputPayload.length
                && matchesAt(inputPayload, number, currentWstr);

        if (enabled) {
          payloadStream.writeBytes(localWstr);
          number += currentWstr.length;
        } else {
          payloadStream.write(inputPayload[number]);
          number++;
        }
      }

      return payloadStream.toByteArray();
    } else {
      return inputPayload;
    }
  }

  static float readFloatLE(byte[] inputPayload, int offset) {
    int number =
        inputPayload[offset] & 255
            | (inputPayload[offset + 1] & 255) << 8
            | (inputPayload[offset + 2] & 255) << 16
            | (inputPayload[offset + 3] & 255) << 24;
    return Float.intBitsToFloat(number);
  }

  static int readU16LE(byte[] inputPayload, int offset) {
    return inputPayload[offset] & 0xFF | (inputPayload[offset + 1] & 0xFF) << 8;
  }

  static void writeFloatLE(byte[] inputPayload, int offset, float amount) {
    int floatToRawIntBits = Float.floatToRawIntBits(amount);
    inputPayload[offset] = (byte) (floatToRawIntBits & 0xFF);
    inputPayload[offset + 1] = (byte) (floatToRawIntBits >>> 8 & 0xFF);
    inputPayload[offset + 2] = (byte) (floatToRawIntBits >>> 16 & 0xFF);
    inputPayload[offset + 3] = (byte) (floatToRawIntBits >>> 24 & 0xFF);
  }

  private static byte[] wstrU32(int wstrU32Index) {
    return new byte[] {
      (byte) (wstrU32Index & 0xFF),
      (byte) (wstrU32Index >>> 8 & 0xFF),
      (byte) (wstrU32Index >>> 16 & 0xFF),
      (byte) (wstrU32Index >>> 24 & 0xFF)
    };
  }

  static byte[] replaceWStringPrefix(
      byte[] inputPayload, String replaceWStringPrefixKey, String inputReplaceWStringPrefixKey) {
    if (inputPayload == null
        || replaceWStringPrefixKey == null
        || inputReplaceWStringPrefixKey == null) {
      return inputPayload;
    }
    byte[] index = replaceWStringPrefixKey.getBytes(StandardCharsets.UTF_16LE);
    ByteArrayOutputStream payloadStream = new ByteArrayOutputStream(inputPayload.length + 64);
    int number = 0;
    int currentNumber = 0;

    while (number < inputPayload.length) {
      boolean enabled = false;
      if (number + 2 <= inputPayload.length) {
        int localNumber = inputPayload[number] & 255 | (inputPayload[number + 1] & 255) << 8;
        int number2 = number + 2 + localNumber * 2;
        if (localNumber >= replaceWStringPrefixKey.length() && number2 <= inputPayload.length) {
          if (matchesAt(inputPayload, number + 2, index)) {
            String text =
                new String(inputPayload, number + 2, localNumber * 2, StandardCharsets.UTF_16LE)
                    .replace("\u0000", "");
            String currentText = text.substring(replaceWStringPrefixKey.length());
            payloadStream.writeBytes(wstr(inputReplaceWStringPrefixKey + currentText));
            number = number2;
            currentNumber++;
            enabled = true;
          }
        }
      }

      if (!enabled) {
        payloadStream.write(inputPayload[number]);
        number++;
      }
    }

    if (currentNumber > 0) {
      log.info(
          "[RoleList]   0x1DD9 \u524d\u7f00\u66ff\u6362 {}* -> {}*\uff08{} \u5904\uff09",
          new Object[] {replaceWStringPrefixKey, inputReplaceWStringPrefixKey, currentNumber});
    }

    return payloadStream.toByteArray();
  }

  static int indexOf(byte[] index, byte[] inputIndex, int localIndex) {
    label24:
    for (int currentIndex = localIndex;
        currentIndex + inputIndex.length <= index.length;
        currentIndex++) {
      for (int index2 = 0; index2 < inputIndex.length; index2++) {
        if (index[currentIndex + index2] != inputIndex[index2]) {
          continue label24;
        }
      }

      return currentIndex;
    }

    return -1;
  }

  static void writeWstrInPlace(byte[] inputPayload, int offset, String index) {
    int currentIndex = inputPayload[offset] & 255 | (inputPayload[offset + 1] & 255) << 8;

    for (int localIndex = 0;
        localIndex < index.length() && localIndex < currentIndex;
        localIndex++) {
      inputPayload[offset + 2 + localIndex * 2] = (byte) (index.charAt(localIndex) & 255);
      inputPayload[offset + 3 + localIndex * 2] = (byte) (index.charAt(localIndex) >> '\b' & 0xFF);
    }
  }

  static byte[] writeU16(int offset) {
    return new byte[] {(byte) (offset & 0xFF), (byte) (offset >>> 8 & 0xFF)};
  }

  static byte[] writeU32(int offset) {
    return new byte[] {
      (byte) (offset & 0xFF),
      (byte) (offset >>> 8 & 0xFF),
      (byte) (offset >>> 16 & 0xFF),
      (byte) (offset >>> 24 & 0xFF)
    };
  }

  static byte[] writeWStr(String writeWStrKey) {
    String text = writeWStrKey + "\u0000";
    byte[] currentPayload = text.getBytes(StandardCharsets.UTF_16LE);
    byte[] buffer = new byte[2 + currentPayload.length];
    buffer[0] = (byte) (text.length() & 0xFF);
    buffer[1] = (byte) (text.length() >>> 8 & 0xFF);
    System.arraycopy(currentPayload, 0, buffer, 2, currentPayload.length);
    return buffer;
  }

  static void writeU16LE(byte[] inputPayload, int offset, int inputOffset) {
    inputPayload[offset] = (byte) (inputOffset & 0xFF);
    inputPayload[offset + 1] = (byte) (inputOffset >>> 8 & 0xFF);
  }

  static void writeU32LE(byte[] inputPayload, int offset, int inputOffset) {
    inputPayload[offset] = (byte) (inputOffset & 0xFF);
    inputPayload[offset + 1] = (byte) (inputOffset >>> 8 & 0xFF);
    inputPayload[offset + 2] = (byte) (inputOffset >>> 16 & 0xFF);
    inputPayload[offset + 3] = (byte) (inputOffset >>> 24 & 0xFF);
  }

  static int readU32(byte[] inputPayload, int offset) {
    return inputPayload[offset] & 0xFF
        | (inputPayload[offset + 1] & 0xFF) << 8
        | (inputPayload[offset + 2] & 0xFF) << 16
        | (inputPayload[offset + 3] & 0xFF) << 24;
  }

  static byte[] slice(byte[] inputPayload, int sliceIndex, int inputSliceIndex) {
    if (inputSliceIndex <= sliceIndex) {
      return new byte[0];
    } else {
      int number = Math.min(inputSliceIndex, inputPayload.length);
      byte[] buffer = new byte[number - sliceIndex];
      System.arraycopy(inputPayload, sliceIndex, buffer, 0, buffer.length);
      return buffer;
    }
  }

  static byte[] join(List<byte[]> inputEntries) {
    int number = 0;

    for (byte[] currentPayload : inputEntries) {
      number += currentPayload.length;
    }

    byte[] buffer = new byte[number];
    int currentNumber = 0;

    for (byte[] localPayload : inputEntries) {
      System.arraycopy(localPayload, 0, buffer, currentNumber, localPayload.length);
      currentNumber += localPayload.length;
    }

    return buffer;
  }

  static void writeU32LE(ByteArrayOutputStream payloadStream, int offset) {
    payloadStream.write(offset & 0xFF);
    payloadStream.write(offset >>> 8 & 0xFF);
    payloadStream.write(offset >>> 16 & 0xFF);
    payloadStream.write(offset >>> 24 & 0xFF);
  }
}
