/*
 * 【模块职责】按原槽位标签定位和构造技能槽快照。
 * 【上游入口与下游输出】历史独立辅助，当前未见直接调用；技能栏实际回执从 SkillActions 查。
 * 【线程模型与不变量】只改给定包的列表布局，保留槽号与标签，不写已学技能。
 * 【安全修改指南（供人类与轻量 AI 阅读）】重新接线前保存原包字节回读，跑 p4_feature_completion_e2e.py。
 */
package org.jfzr.protocol;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Map.Entry;

public final class SkillSlotBuilder {
  private static final int TAG_HEAD = 960240040;
  private static final int TAG_BOX = -829533342;
  private static final int TAG_ENTRY = 1418908786;
  private static final String ENTRY_TYPE_SKILL = "SKILL";
  private static final int OFF_SLOT_COUNT = 12;
  private static final int OFF_FIRST_ENTRY = 16;
  private static final int FIRST_SLOT_INDEX = 1;
  private static final int TAG_ENTRY_MASK = -256;

  private SkillSlotBuilder() {}

  public static byte[] build(byte[] payload, List<String> entries) {
    return build(payload, entries, null, null);
  }

  public static byte[] buildBySlotMap(
      byte[] payload, Map<Integer, String> lookup, String bySlotMapKey, String inputBySlotMapKey) {
    if (payload != null && lookup != null && !lookup.isEmpty()) {
      int currentIndexOf = indexOf(payload, leBytes(960240040), 0);
      if (currentIndexOf < 0) {
        return null;
      } else if (payload.length < currentIndexOf + 32) {
        return null;
      } else {
        ByteArrayOutputStream payloadStream = new ByteArrayOutputStream(payload.length + 256);

        try {
          int currentWriteHeader =
              writeHeader(payloadStream, payload, bySlotMapKey, inputBySlotMapKey);
          if (currentWriteHeader != currentIndexOf + 12) {
            payloadStream.write(
                payload, currentWriteHeader, currentIndexOf + 12 - currentWriteHeader);
          }

          writeU32(payloadStream, lookup.size());
          int number = 0;

          for (Entry entry : lookup.entrySet()) {
            writeU32(payloadStream, (Integer) entry.getKey());
            writeU32(payloadStream, 1418908786 + number);
            writeWStr(payloadStream, "SKILL");
            writeWStr(payloadStream, (String) entry.getValue());
            number++;
          }

          int currentFindTail = findTail(payload, currentIndexOf);
          if (currentFindTail < 0) {
            currentFindTail = payload.length;
          }

          payloadStream.write(payload, currentFindTail, payload.length - currentFindTail);
        } catch (IOException ioException) {
          return null;
        }

        return payloadStream.toByteArray();
      }
    } else {
      return null;
    }
  }

  public static byte[] build(
      byte[] payload, List<String> entries, String buildKey, String inputBuildKey) {
    if (payload != null && entries != null) {
      int currentIndexOf = indexOf(payload, leBytes(960240040), 0);
      if (currentIndexOf < 0) {
        return null;
      } else if (payload.length < currentIndexOf + 32) {
        return null;
      } else {
        ByteArrayOutputStream payloadStream = new ByteArrayOutputStream(payload.length + 256);

        try {
          int currentWriteHeader = writeHeader(payloadStream, payload, buildKey, inputBuildKey);
          if (currentWriteHeader != currentIndexOf + 12) {
            payloadStream.write(
                payload, currentWriteHeader, currentIndexOf + 12 - currentWriteHeader);
          }

          writeU32(payloadStream, entries.size());

          for (int index = 0; index < entries.size(); index++) {
            writeU32(payloadStream, index + 1);
            writeU32(payloadStream, 1418908786 + index);
            writeWStr(payloadStream, "SKILL");
            writeWStr(payloadStream, (String) entries.get(index));
          }

          int currentFindTail = findTail(payload, currentIndexOf);
          if (currentFindTail < 0) {
            currentFindTail = payload.length;
          }

          payloadStream.write(payload, currentFindTail, payload.length - currentFindTail);
        } catch (IOException ioException) {
          return null;
        }

        return payloadStream.toByteArray();
      }
    } else {
      return null;
    }
  }

  private static int writeHeader(
      ByteArrayOutputStream payloadStream,
      byte[] payload,
      String writeHeaderKey,
      String inputWriteHeaderKey)
      throws IOException {
    int number = 0;
    int u16 = readU16(payload, number);
    number += 2 + u16 * 2;
    int currentU16 = readU16(payload, number);
    number += 2 + currentU16 * 2;
    if (writeHeaderKey != null) {
      writeWStr(payloadStream, writeHeaderKey);
    } else {
      payloadStream.write(payload, 0, 2 + u16 * 2);
    }

    if (inputWriteHeaderKey != null) {
      writeWStr(payloadStream, inputWriteHeaderKey);
    } else {
      payloadStream.write(payload, 2 + u16 * 2, 2 + currentU16 * 2);
    }

    return number;
  }

  private static int findTail(byte[] payload, int findTailIndex) {
    int number = findTailIndex + 16;

    while (number + 8 <= payload.length) {
      int u32 = readU32(payload, number + 4);
      if ((u32 & -256) != 1418908672) {
        break;
      }

      number += 8;
      if (number + 2 > payload.length) {
        return -1;
      }

      int u16 = readU16(payload, number);
      number += 2 + u16 * 2;
      if (number + 2 > payload.length) {
        return -1;
      }

      int currentU16 = readU16(payload, number);
      number += 2 + currentU16 * 2;
    }

    return number;
  }

  private static void writeWStr(ByteArrayOutputStream payloadStream, String writeWStrKey)
      throws IOException {
    String text = writeWStrKey + "\u0000";
    payloadStream.write(text.length() & 0xFF);
    payloadStream.write(text.length() >>> 8 & 0xFF);
    payloadStream.writeBytes(text.getBytes(StandardCharsets.UTF_16LE));
  }

  private static void writeU32(ByteArrayOutputStream payloadStream, int offset) throws IOException {
    payloadStream.write(offset & 0xFF);
    payloadStream.write(offset >>> 8 & 0xFF);
    payloadStream.write(offset >>> 16 & 0xFF);
    payloadStream.write(offset >>> 24 & 0xFF);
  }

  private static byte[] leBytes(int leBytesIndex) {
    return new byte[] {
      (byte) (leBytesIndex & 0xFF),
      (byte) (leBytesIndex >>> 8 & 0xFF),
      (byte) (leBytesIndex >>> 16 & 0xFF),
      (byte) (leBytesIndex >>> 24 & 0xFF)
    };
  }

  private static int readU16(byte[] payload, int offset) {
    return payload[offset] & 0xFF | (payload[offset + 1] & 0xFF) << 8;
  }

  private static int readU32(byte[] payload, int offset) {
    return payload[offset] & 0xFF
        | (payload[offset + 1] & 0xFF) << 8
        | (payload[offset + 2] & 0xFF) << 16
        | (payload[offset + 3] & 0xFF) << 24;
  }

  private static int indexOf(byte[] index, byte[] inputIndex, int localIndex) {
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
}
