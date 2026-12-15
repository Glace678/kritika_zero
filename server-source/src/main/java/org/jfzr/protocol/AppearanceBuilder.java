/*
 * 【模块职责】扫描角色外观包中的部件槽、槽标签与哈希。
 * 【上游入口与下游输出】独立外观辅助当前未见生产调用；正式角色外观沿 RoleBusinessFrames 检查。
 * 【线程模型与不变量】按原字符串边界定位；不改变角色模型、库存或外观归属。
 * 【安全修改指南（供人类与轻量 AI 阅读）】若接线先做已知包的逐槽回读，再跑 p4_feature_completion_e2e.py。
 */
package org.jfzr.protocol;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class AppearanceBuilder {
  private static final Logger log = LoggerFactory.getLogger(AppearanceBuilder.class);
  public static final int SLOT_HASH_BASE = 288379746;
  public static final String[] SLOT_NAMES =
      new String[] {"HEAD", "UPPER", "LOWER", "HAND", "FOOT", "FACE", "EYE"};

  private AppearanceBuilder() {}

  private static void putWstr(ByteArrayOutputStream payloadStream, String putWstrKey) {
    byte[] payload = (putWstrKey + "\u0000").getBytes(StandardCharsets.UTF_16LE);
    payloadStream.write(payload.length / 2 & 0xFF);
    payloadStream.write(payload.length / 2 >> 8 & 0xFF);
    payloadStream.writeBytes(payload);
  }

  public static Object[] readWstr(byte[] payload, int offset) {
    int number = payload[offset] & 255 | (payload[offset + 1] & 255) << 8;
    return new Object[] {
      new String(payload, offset + 2, number * 2, StandardCharsets.UTF_16LE).replace("\u0000", ""),
      2 + number * 2
    };
  }

  private static int findCount(byte[] index, int inputIndex) {
    for (int currentIndex = inputIndex; currentIndex + 4 <= index.length; currentIndex++) {
      if (index[currentIndex] == 7
          && index[currentIndex + 1] == 0
          && index[currentIndex + 2] == 0
          && index[currentIndex + 3] == 0) {
        return currentIndex;
      }
    }

    return -1;
  }

  public static String[] parseSlots(byte[] payload) {
    int number = 0;
    number += (payload[0] & 255 | (payload[1] & 255) << 8) * 2 + 2;
    number += (payload[number] & 255 | (payload[number + 1] & 255) << 8) * 2 + 2;
    int currentFindCount = findCount(payload, number);
    if (currentFindCount < 0) {
      return null;
    } else {
      int currentNumber = currentFindCount + 4;
      String[] parts = new String[7];

      for (int index = 0; index < 7; index++) {
        currentNumber += 4;
        Object[] arguments = readWstr(payload, currentNumber);
        parts[index] = (String) arguments[0];
        currentNumber += (Integer) arguments[1] + 3;
      }

      return parts;
    }
  }

  public static int[] parseHashes(byte[] payload) {
    int number = 0;
    number += (payload[0] & 255 | (payload[1] & 255) << 8) * 2 + 2;
    number += (payload[number] & 255 | (payload[number + 1] & 255) << 8) * 2 + 2;
    int currentFindCount = findCount(payload, number);
    if (currentFindCount < 0) {
      return null;
    } else {
      int currentNumber = currentFindCount + 4;
      int[] numbers = new int[7];

      for (int index = 0; index < 7; index++) {
        numbers[index] =
            payload[currentNumber] & 255
                | (payload[currentNumber + 1] & 255) << 8
                | (payload[currentNumber + 2] & 255) << 16
                | (payload[currentNumber + 3] & 255) << 24;
        currentNumber += 4;
        Object[] arguments = readWstr(payload, currentNumber);
        currentNumber += (Integer) arguments[1] + 3;
      }

      return numbers;
    }
  }

  public static int[] parseColors(byte[] payload) {
    int number = 0;
    number += (payload[0] & 255 | (payload[1] & 255) << 8) * 2 + 2;
    number += (payload[number] & 255 | (payload[number + 1] & 255) << 8) * 2 + 2;
    int currentFindCount = findCount(payload, number);
    if (currentFindCount < 0) {
      return null;
    } else {
      int currentNumber = currentFindCount + 4;
      int[] numbers = new int[7];

      for (int index = 0; index < 7; index++) {
        currentNumber += 4;
        Object[] arguments = readWstr(payload, currentNumber);
        currentNumber += (Integer) arguments[1];
        numbers[index] =
            (payload[currentNumber] & 255) << 16
                | (payload[currentNumber + 1] & 255) << 8
                | payload[currentNumber + 2] & 255;
        currentNumber += 3;
      }

      return numbers;
    }
  }

  public static byte[] build(
      byte[] payload, String buildKey, String inputBuildKey, int[] numbers, int[] inputNumbers) {
    int number = 0;
    int currentNumber = (payload[number] & 255 | (payload[number + 1] & 255) << 8) * 2 + 2;
    number += currentNumber;
    int localNumber = (payload[number] & 255 | (payload[number + 1] & 255) << 8) * 2 + 2;
    number += localNumber;
    int number2 = -1;

    for (int index = number; index + 4 <= payload.length; index++) {
      if (payload[index] == 7
          && payload[index + 1] == 0
          && payload[index + 2] == 0
          && payload[index + 3] == 0) {
        number2 = index;
        break;
      }
    }

    if (number2 < 0) {
      log.warn("[0x3FC6] 骨架中未找到部件数(count=7) —— 退回仅替换账号/名字");
      return null;
    }
    byte[] copyOfRange = Arrays.copyOfRange(payload, number, number2);
    AppearanceParts template = readAppearanceParts(payload, number2 + 4);
    byte[] currentCopyOfRange = Arrays.copyOfRange(payload, template.end(), payload.length);
    ByteArrayOutputStream payloadStream = new ByteArrayOutputStream(payload.length);
    putWstr(payloadStream, buildKey);
    putWstr(payloadStream, inputBuildKey);
    payloadStream.writeBytes(copyOfRange);
    payloadStream.write(7);
    payloadStream.write(0);
    payloadStream.write(0);
    payloadStream.write(0);

    for (int localIndex = 0; localIndex < 7; localIndex++) {
      int number4 =
          inputNumbers != null && localIndex < inputNumbers.length && inputNumbers[localIndex] != 0
              ? inputNumbers[localIndex]
              : 288379746 + localIndex;
      int number5 =
          numbers != null && localIndex < numbers.length
              ? numbers[localIndex]
              : template.colors()[localIndex];
      payloadStream.write(number4 & 0xFF);
      payloadStream.write(number4 >>> 8 & 0xFF);
      payloadStream.write(number4 >>> 16 & 0xFF);
      payloadStream.write(number4 >>> 24 & 0xFF);
      putWstr(payloadStream, template.names()[localIndex]);
      payloadStream.write(number5 >>> 16 & 0xFF);
      payloadStream.write(number5 >>> 8 & 0xFF);
      payloadStream.write(number5 & 0xFF);
    }

    payloadStream.writeBytes(currentCopyOfRange);
    return payloadStream.toByteArray();
  }

  private record AppearanceParts(String[] names, int[] colors, int end) {}

  private static AppearanceParts readAppearanceParts(byte[] payload, int number3) {
    String[] parts = new String[7];
    int[] currentNumbers = new int[7];
    int[] localNumbers = new int[7];

    for (int currentIndex = 0; currentIndex < 7; currentIndex++) {
      localNumbers[currentIndex] =
          payload[number3] & 255
              | (payload[number3 + 1] & 255) << 8
              | (payload[number3 + 2] & 255) << 16
              | (payload[number3 + 3] & 255) << 24;
      number3 += 4;
      Object[] arguments = readWstr(payload, number3);
      parts[currentIndex] = (String) arguments[0];
      number3 += (Integer) arguments[1];
      currentNumbers[currentIndex] =
          (payload[number3] & 255) << 16
              | (payload[number3 + 1] & 255) << 8
              | payload[number3 + 2] & 255;
      number3 += 3;
    }

    return new AppearanceParts(parts, currentNumbers, number3);
  }
}
