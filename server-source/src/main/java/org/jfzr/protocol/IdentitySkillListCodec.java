// 【模块职责】保留角色技能列表外层结构，只重建已识别的职业技能区。
// 【上游入口与下游输出】由 SkillBuilder 传入有序已学技能、栏位与等级，结果返回调用者。
// 【线程模型与不变量】纯字节转换；未识别的模板或尾部校验失败保留原数据。
// 【安全修改指南】比较旧版与当前版所有字节，尤其关注技能数变化及尾部不变性。
package org.jfzr.protocol;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

final class IdentitySkillListCodec {
  private static final Logger log = LoggerFactory.getLogger(SkillBuilder.class);

  static byte[] rebuild(
      byte[] payload,
      List<String> entries,
      List<Integer> inputEntries,
      List<Integer> localEntries,
      List<Integer> entries2) {
    if (payload == null || entries == null || entries.isEmpty()) {
      return payload;
    }
    SkillWireRange range = findIdentitySkillRange(payload);
    if (range == null) {
      return payload;
    }
    ByteArrayOutputStream payloadStream = new ByteArrayOutputStream(payload.length + 1024);
    writeIdentitySkillHeader(
        payloadStream, payload, range.listMarker(), range.firstRecord(), entries.size());
    writeIdentitySkills(payloadStream, entries, inputEntries, localEntries, entries2);
    int index = range.tail();
    payloadStream.write(payload, index, payload.length - index);
    byte[] toByteArray = payloadStream.toByteArray();
    if (!verifyTail(toByteArray, toByteArray.length - (payload.length - index))) {
      log.warn("[Skill]   0x1DD9 重建后尾部校验失败，放弃改写（保留原帧）");
      return payload;
    }
    log.info(
        "[Skill]   0x1DD9 技能块重建：数量 {} → {}（原块 {} 条 {}B），总长 {}B → {}B",
        new Object[] {
          range.count(),
          entries.size(),
          range.count(),
          index - range.firstRecord(),
          payload.length,
          toByteArray.length
        });
    return toByteArray;
  }

  private record SkillWireRange(int listMarker, int firstRecord, int tail, int count) {}

  private static SkillWireRange findIdentitySkillRange(byte[] payload) {
    byte[] buffer = new byte[] {114, -44, 60, 57};
    int currentIndexOf = SkillBuilder.indexOf(payload, buffer, 0);
    if (currentIndexOf < 0) {
      return null;
    }
    int number = currentIndexOf + 8;
    if (number + 6 > payload.length) {
      return null;
    }
    if ((SkillBuilder.readU32(payload, number) & -256) != 605508352) {
      int currentIndexOfHash = SkillBuilder.indexOfHash(payload, 605508450);
      if (currentIndexOfHash < 0) {
        currentIndexOfHash = SkillBuilder.indexOfHash(payload, 605508452);
      }
      if (currentIndexOfHash < 0) {
        return null;
      }
      number = currentIndexOfHash;
      currentIndexOf = -1;
    }
    int index = number;

    int currentIndex;
    for (currentIndex = 0;
        index + 6 <= payload.length && (SkillBuilder.readU32(payload, index) & -256) == 605508352;
        currentIndex++) {
      int currentRecFullLen = recFullLen(payload, index);
      if (currentRecFullLen <= 0) {
        break;
      }

      index += currentRecFullLen;
    }

    return currentIndex <= 0
        ? null
        : new SkillWireRange(currentIndexOf, number, index, currentIndex);
  }

  private static void writeIdentitySkillHeader(
      ByteArrayOutputStream payloadStream,
      byte[] payload,
      int currentIndexOf,
      int number,
      int entryCount) {
    if (currentIndexOf >= 0) {
      payloadStream.write(payload, 0, currentIndexOf + 4);
      byte[] currentBuffer =
          new byte[] {
            (byte) (entryCount & 0xFF),
            (byte) (entryCount >>> 8 & 0xFF),
            (byte) (entryCount >>> 16 & 0xFF),
            (byte) (entryCount >>> 24 & 0xFF)
          };

      payloadStream.writeBytes(currentBuffer);
    } else {
      payloadStream.write(payload, 0, number);
    }
  }

  private static void writeIdentitySkills(
      ByteArrayOutputStream payloadStream,
      List<String> entries,
      List<Integer> inputEntries,
      List<Integer> localEntries,
      List<Integer> entries2) {
    for (int localIndex = 0; localIndex < entries.size(); localIndex++) {
      int currentNumber =
          inputEntries != null && localIndex < inputEntries.size()
              ? (Integer) inputEntries.get(localIndex)
              : 1;
      int localNumber =
          localEntries != null && localIndex < localEntries.size()
              ? (Integer) localEntries.get(localIndex)
              : 31932 + localIndex;
      int number2 =
          entries2 != null && localIndex < entries2.size() ? (Integer) entries2.get(localIndex) : 0;
      payloadStream.writeBytes(
          writeSimple(
              skillHash(localIndex),
              (String) entries.get(localIndex),
              currentNumber,
              localNumber,
              number2));
    }
  }

  private static int recFullLen(byte[] payload, int recFullLenIndex) {
    if (recFullLenIndex + 6 > payload.length) {
      return -1;
    }
    int currentU16 = readU16(payload, recFullLenIndex + 4);
    if (currentU16 < 2 || currentU16 > 60) {
      return -1;
    }
    int number = recFullLenIndex + 6 + currentU16 * 2;
    if (number + 12 > payload.length) {
      return -1;
    }
    int currentU32 = SkillBuilder.readU32(payload, number + 8);
    if (currentU32 < 0 || currentU32 > 16) {
      return -1;
    }
    if (currentU32 == 0) {
      int currentNumber = number + 4 + 4 + 4 + 4 + 4 + 4 + 4 + 4 + 2;
      return currentNumber <= payload.length ? currentNumber - recFullLenIndex : -1;
    }
    int index = number + 12;
    for (int currentIndex = 0;
        currentIndex < currentU32 && index + 4 <= payload.length;
        currentIndex++) {
      if ((SkillBuilder.readU32(payload, index) & -65536) != 425066496) {
        return -1;
      }
      index = nextKnownEffectOrRecordTag(payload, index + 4);
    }
    return index - recFullLenIndex;
  }

  private static int nextKnownEffectOrRecordTag(byte[] payload, int localNumber) {
    while (localNumber + 4 <= payload.length) {
      int localU32 = SkillBuilder.readU32(payload, localNumber);
      if ((localU32 & -65536) == 425066496 || (localU32 & -256) == 605508352) {
        break;
      }
      localNumber++;
    }
    return localNumber;
  }

  private static byte[] writeSimple(
      int offset, String writeSimpleKey, int inputOffset, int localOffset) {
    return writeSimple(offset, writeSimpleKey, inputOffset, localOffset, 0);
  }

  private static byte[] writeSimple(
      int offset, String writeSimpleKey, int inputOffset, int localOffset, int offset2) {
    byte[] payload = (writeSimpleKey + "\u0000").getBytes(StandardCharsets.UTF_16LE);
    ByteArrayOutputStream payloadStream = new ByteArrayOutputStream(96);
    u32(payloadStream, offset);
    u16(payloadStream, payload.length / 2);
    payloadStream.writeBytes(payload);
    u32(payloadStream, Math.max(1, inputOffset));
    u32(payloadStream, 960259172);
    u32(payloadStream, 0);
    u32(payloadStream, 0);
    u32(payloadStream, localOffset);
    u32(payloadStream, 0);
    u32(payloadStream, 0);
    u32(payloadStream, offset2);
    u16(payloadStream, 0);
    return payloadStream.toByteArray();
  }

  private static void u32(ByteArrayOutputStream payloadStream, int u32Index) {
    payloadStream.write(u32Index & 0xFF);
    payloadStream.write(u32Index >>> 8 & 0xFF);
    payloadStream.write(u32Index >>> 16 & 0xFF);
    payloadStream.write(u32Index >>> 24 & 0xFF);
  }

  private static void u16(ByteArrayOutputStream payloadStream, int u16Index) {
    payloadStream.write(u16Index & 0xFF);
    payloadStream.write(u16Index >>> 8 & 0xFF);
  }

  private static int readU16(byte[] payload, int offset) {
    return offset + 2 > payload.length
        ? 0
        : payload[offset] & 0xFF | (payload[offset + 1] & 0xFF) << 8;
  }

  private static boolean verifyTail(byte[] payload, int verifyTailIndex) {
    if (verifyTailIndex < 0 || verifyTailIndex + 8 > payload.length
        || SkillBuilder.readU32(payload, verifyTailIndex) != 1) {
      return false;
    }
    for (int pos = verifyTailIndex; pos + 4 <= payload.length; pos += 4) {
      if (SkillBuilder.readU32(payload, pos) == 960287859) {
        return true;
      }
    }
    return false;
  }

  private static int skillHash(int skillHashIndex) {
    return skillHashIndex < 10 ? 605508450 + skillHashIndex : 605505806 + (skillHashIndex - 10);
  }

}
