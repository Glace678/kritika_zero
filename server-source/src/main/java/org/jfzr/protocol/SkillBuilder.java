/*
 * 【模块职责】从职业技能定义重组技能列表、热键与技能专精投影。
 * 【上游入口与下游输出】GameContext 启动时绑定 ClassSkillDao，角色包编码器调用重建方法。
 * 【线程模型与不变量】当前包必须绑定正确职业，复用目录不等同复用某位角色的已学技能。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改职业映射后跑 p4_feature_completion_e2e.py 的技能快照与重登。
 */
package org.jfzr.protocol;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import org.jfzr.data.dao.ClassSkillDao;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class SkillBuilder {
  private static final Logger log = LoggerFactory.getLogger(SkillBuilder.class);
  private static ClassSkillDao skillDao;

  public static void bindDao(ClassSkillDao classSkillDao) {
    skillDao = classSkillDao;
  }

  private static String[] slotSkillNames(String slotSkillNamesKey) {
    String[] currentMasteryIds = masteryIds(slotSkillNamesKey);
    if (currentMasteryIds == null) {
      return null;
    }
    List<String> entries = skillDao == null ? null : skillDao.initialSkillIds(slotSkillNamesKey, 1);
    String text = firstCombatSkill(entries);
    if (text == null) {
      String[] currentDefaultSkills = defaultSkills(slotSkillNamesKey);
      if (currentDefaultSkills != null) {
        text = firstCombatSkill(java.util.Arrays.asList(currentDefaultSkills));
      }
    }
    return text == null ? null : new String[] {currentMasteryIds[0], currentMasteryIds[1], text};
  }

  private static String firstCombatSkill(Iterable<String> entries) {
    if (entries == null) {
      return null;
    }
    for (String name : entries) {
      if (!name.contains("Mastery") && !name.contains("Dodge")) {
        return name;
      }
    }
    return null;
  }

  private static String[] defaultSkills(String defaultSkillsKey) {
    if (skillDao != null && defaultSkillsKey != null && !defaultSkillsKey.isBlank()) {
      List<String> entries = skillDao.defaultSkillNamesByClass().get(defaultSkillsKey);
      return entries != null && !entries.isEmpty() ? entries.toArray(new String[0]) : null;
    } else {
      return null;
    }
  }

  private static String[] masteryIds(String masteryIdsKey) {
    if (skillDao != null && masteryIdsKey != null && !masteryIdsKey.isBlank()) {
      String findSpecialFromSkillTable =
          skillDao.findSpecialFromSkillTable(masteryIdsKey, "mastery");
      String currentFindSpecialFromSkillTable =
          skillDao.findSpecialFromSkillTable(masteryIdsKey, "dodge");
      if (findSpecialFromSkillTable == null) {
        findSpecialFromSkillTable = skillDao.findSpecial(masteryIdsKey, "mastery");
      }

      if (currentFindSpecialFromSkillTable == null) {
        currentFindSpecialFromSkillTable = skillDao.findSpecial(masteryIdsKey, "dodge");
      }

      return findSpecialFromSkillTable != null && currentFindSpecialFromSkillTable != null
          ? new String[] {findSpecialFromSkillTable, currentFindSpecialFromSkillTable}
          : null;
    } else {
      return null;
    }
  }

  private SkillBuilder() {}

  public static byte[] rebuild(byte[] payload, List<String> entries) {
    if (payload != null && entries != null && !entries.isEmpty()) {
      int currentIndexOfHash = indexOfHash(payload, 605508452);
      if (currentIndexOfHash < 0) {
        return payload;
      } else {
        int index = currentIndexOfHash;

        int currentIndex;
        for (currentIndex = 0;
            index + 6 <= payload.length && (readU32(payload, index) & -256) == 605508352;
            currentIndex++) {
          int currentRecLen = recLen(payload, index);
          if (currentRecLen <= 0) {
            break;
          }

          index += currentRecLen;
        }

        if (currentIndex <= 0) {
          return payload;
        } else {
          ByteArrayOutputStream payloadStream = new ByteArrayOutputStream(payload.length + 256);
          payloadStream.write(payload, 0, currentIndexOfHash);

          for (int localIndex = 0; localIndex < currentIndex; localIndex++) {
            String text =
                (String)
                    entries.get(
                        localIndex < entries.size() ? localIndex : localIndex % entries.size());
            payloadStream.writeBytes(record(605508452 + localIndex, text, 31932 + localIndex));
          }

          payloadStream.write(payload, index, payload.length - index);
          byte[] toByteArray = payloadStream.toByteArray();
          log.info(
              "[Skill]   0xD2C7 @{} 已学技能 {} 条（模板 {} 条）：{} ({}B → {}B)",
              new Object[] {
                currentIndexOfHash,
                entries.size(),
                currentIndex,
                String.join("/", entries),
                payload.length,
                toByteArray.length
              });
          return toByteArray;
        }
      }
    } else {
      return payload;
    }
  }

  public static byte[] rebuild(byte[] payload, String rebuildKey) {
    String[] currentDefaultSkills = defaultSkills(rebuildKey);
    if (currentDefaultSkills == null) {
      return payload;
    } else {
      ArrayList entries = new ArrayList();

      for (int index = 0; index < 3; index++) {
        entries.add(currentDefaultSkills[index % currentDefaultSkills.length]);
      }

      return rebuild(payload, entries);
    }
  }

  private static int readU32(byte[] payload, int offset) {
    return payload[offset] & 0xFF
        | (payload[offset + 1] & 0xFF) << 8
        | (payload[offset + 2] & 0xFF) << 16
        | (payload[offset + 3] & 0xFF) << 24;
  }

  private static byte[] record(int number, String text, int inputNumber) {
    byte[] payload = (text + "\u0000").getBytes(StandardCharsets.UTF_16LE);
    ByteArrayOutputStream payloadStream = new ByteArrayOutputStream(64 + payload.length);
    writeU32(payloadStream, number);
    int currentNumber = payload.length / 2;
    payloadStream.write(currentNumber & 0xFF);
    payloadStream.write(currentNumber >>> 8 & 0xFF);
    payloadStream.writeBytes(payload);
    writeU32(payloadStream, 1);
    writeU32(payloadStream, 960259172);
    writeU32(payloadStream, 0);
    writeU32(payloadStream, 0);
    writeU32(payloadStream, inputNumber);
    writeU32(payloadStream, 0);
    writeU32(payloadStream, 0);
    writeU32(payloadStream, 0);
    payloadStream.write(0);
    payloadStream.write(0);
    return payloadStream.toByteArray();
  }

  private static int recLen(byte[] payload, int recLenIndex) {
    if (recLenIndex + 6 > payload.length) {
      return -1;
    } else {
      int number = payload[recLenIndex + 4] & 255 | (payload[recLenIndex + 5] & 255) << 8;
      if (number > 0 && number <= 64) {
        int currentNumber = recLenIndex + 4 + 2 + number * 2 + 34;
        return currentNumber <= payload.length ? currentNumber - recLenIndex : -1;
      } else {
        return -1;
      }
    }
  }

  private static int indexOfHash(byte[] index, int indexOfHashIndex) {
    byte[] buffer =
        new byte[] {
          (byte) (indexOfHashIndex & 0xFF),
          (byte) (indexOfHashIndex >>> 8 & 0xFF),
          (byte) (indexOfHashIndex >>> 16 & 0xFF),
          (byte) (indexOfHashIndex >>> 24 & 0xFF)
        };

    label24:
    for (int currentIndex = 0; currentIndex + 4 <= index.length; currentIndex++) {
      for (int localIndex = 0; localIndex < 4; localIndex++) {
        if (index[currentIndex + localIndex] != buffer[localIndex]) {
          continue label24;
        }
      }

      return currentIndex;
    }

    return -1;
  }

  private static void writeU32(ByteArrayOutputStream payloadStream, int offset) {
    payloadStream.write(offset & 0xFF);
    payloadStream.write(offset >>> 8 & 0xFF);
    payloadStream.write(offset >>> 16 & 0xFF);
    payloadStream.write(offset >>> 24 & 0xFF);
  }

  private static String[] hotbarSkills(String hotbarSkillsKey) {
    List entries = skillDao == null ? null : skillDao.initialSkillIds(hotbarSkillsKey, 1);
    if (entries != null && entries.size() >= 2) {
      return new String[] {(String) entries.get(0), (String) entries.get(1)};
    } else {
      String[] currentDefaultSkills = defaultSkills(hotbarSkillsKey);
      return currentDefaultSkills != null && currentDefaultSkills.length >= 2
          ? new String[] {currentDefaultSkills[0], currentDefaultSkills[1]}
          : null;
    }
  }

  public static byte[] rebuildHotbar(byte[] payload, String rebuildHotbarKey) {
    if (payload == null || rebuildHotbarKey == null) {
      return payload;
    }
    String[] currentHotbarSkills = hotbarSkills(rebuildHotbarKey);
    if (currentHotbarSkills == null) {
      return payload;
    }
    int currentIndexOfHash = indexOfHash(payload, 960240040);
    if (currentIndexOfHash < 0) {
      return payload;
    }
    int number = currentIndexOfHash + 24;
    if (number + 2 > payload.length) {
      return payload;
    }
    int currentSkipTwoWstr = skipTwoWstr(payload, number);
    if (currentSkipTwoWstr < 0) {
      return payload;
    }
    boolean enabled =
        currentSkipTwoWstr + 8 <= payload.length && isHotbarMagic(payload, currentSkipTwoWstr + 4);
    int currentNumber = enabled ? currentSkipTwoWstr + 8 : currentSkipTwoWstr;
    int localSkipTwoWstr = skipTwoWstr(payload, currentNumber);
    if (localSkipTwoWstr < 0) {
      return payload;
    }
    ByteArrayOutputStream payloadStream = new ByteArrayOutputStream(payload.length + 32);
    payloadStream.write(payload, 0, number);
    payloadStream.writeBytes(entry("SKILL", currentHotbarSkills[0]));
    if (enabled) {
      writeU32(payloadStream, 2);
      writeU32(payloadStream, 1418908787);
    }

    payloadStream.writeBytes(entry("SKILL", currentHotbarSkills[1]));
    payloadStream.write(payload, localSkipTwoWstr, payload.length - localSkipTwoWstr);
    byte[] toByteArray = payloadStream.toByteArray();
    log.info(
        "[Skill]   快捷栏 0xE4B9 @{} 已按 {} 改写：{} ({}B → {}B)",
        new Object[] {
          number,
          rebuildHotbarKey,
          String.join("/", currentHotbarSkills),
          payload.length,
          toByteArray.length
        });
    return toByteArray;
  }

  private static byte[] entry(String entryKey, String inputEntryKey) {
    byte[] payload = (entryKey + "\u0000").getBytes(StandardCharsets.UTF_16LE);
    byte[] currentPayload = (inputEntryKey + "\u0000").getBytes(StandardCharsets.UTF_16LE);
    ByteArrayOutputStream payloadStream =
        new ByteArrayOutputStream(8 + payload.length + currentPayload.length);
    payloadStream.write(payload.length / 2 & 0xFF);
    payloadStream.write(payload.length / 2 >>> 8 & 0xFF);
    payloadStream.writeBytes(payload);
    payloadStream.write(currentPayload.length / 2 & 0xFF);
    payloadStream.write(currentPayload.length / 2 >>> 8 & 0xFF);
    payloadStream.writeBytes(currentPayload);
    return payloadStream.toByteArray();
  }

  private static int skipTwoWstr(byte[] payload, int skipTwoWstrIndex) {
    int number = skipTwoWstrIndex;

    for (int index = 0; index < 2; index++) {
      if (number + 2 > payload.length) {
        return -1;
      }

      int currentNumber = payload[number] & 255 | (payload[number + 1] & 255) << 8;
      if (currentNumber <= 0 || currentNumber > 64) {
        return -1;
      }

      number += 2 + currentNumber * 2;
      if (number > payload.length) {
        return -1;
      }
    }

    return number;
  }

  private static boolean isHotbarMagic(byte[] payload, int isHotbarMagicIndex) {
    if (isHotbarMagicIndex + 4 > payload.length) {
      return false;
    } else {
      int number =
          payload[isHotbarMagicIndex] & 255
              | (payload[isHotbarMagicIndex + 1] & 255) << 8
              | (payload[isHotbarMagicIndex + 2] & 255) << 16
              | (payload[isHotbarMagicIndex + 3] & 255) << 24;
      return number >= 1418908786 && number <= 1418908927;
    }
  }

  public static byte[] patchMastery(byte[] payload, String key) {
    if (payload == null || key == null) {
      return payload;
    }
    String[] currentMasteryIds = masteryIds(key);
    if (currentMasteryIds == null) {
      return payload;
    }
    String[] localMasteryIds = masteryIds("SIDECHARACTER3");
    if (localMasteryIds == null || key.equals("SIDECHARACTER3")) {
      return payload;
    }
    byte[] currentPayload = payload;
    int number = 0;

    for (int index = 0; index < 2; index++) {
      byte[] localPayload = localMasteryIds[index].getBytes(StandardCharsets.UTF_16LE);
      int currentIndexOf = indexOf(currentPayload, localPayload, 0);
      if (currentIndexOf >= 0) {
        currentPayload = replaceWStrAt(currentPayload, currentIndexOf, currentMasteryIds[index]);
        number++;
      }
    }

    if (number > 0) {
      log.info(
          "[Skill]   \u666e\u653b/\u95ea\u907f ID \u5df2\u6309 {} \u6539\u5199 {} \u5904\uff1a{} / {} ({}B)",
          new Object[] {
            key, number, currentMasteryIds[0], currentMasteryIds[1], currentPayload.length
          });
    }

    return currentPayload;
  }

  private static byte[] replaceWStrAt(
      byte[] payload, int replaceWStrAtIndex, String replaceWStrAtKey) {
    int number = replaceWStrAtIndex - 2;
    if (number < 0) {
      return payload;
    } else {
      String text = replaceWStrAtKey + "\u0000";
      byte[] currentPayload = text.getBytes(StandardCharsets.UTF_16LE);
      ByteArrayOutputStream payloadStream = new ByteArrayOutputStream(payload.length + 16);
      payloadStream.write(payload, 0, number);
      payloadStream.write(text.length() & 0xFF);
      payloadStream.write(text.length() >>> 8 & 0xFF);
      payloadStream.writeBytes(currentPayload);
      int currentNumber = payload[number] & 255 | (payload[number + 1] & 255) << 8;
      int localNumber = number + 2 + currentNumber * 2;
      if (localNumber <= payload.length) {
        payloadStream.write(payload, localNumber, payload.length - localNumber);
      }

      try {
        return payloadStream.toByteArray();
      } catch (Exception failure) {
        return payload;
      }
    }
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

  public static byte[] rebuildIdentity(
      byte[] payload,
      List<String> entries,
      List<Integer> inputEntries,
      List<Integer> localEntries) {
    return rebuildIdentity(payload, entries, inputEntries, localEntries, null);
  }

  public static byte[] rebuildIdentity(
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
    int currentIndexOf = indexOf(payload, buffer, 0);
    if (currentIndexOf < 0) {
      return null;
    }
    int number = currentIndexOf + 8;
    if (number + 6 > payload.length) {
      return null;
    }
    if ((readU32(payload, number) & -256) != 605508352) {
      int currentIndexOfHash = indexOfHash(payload, 605508450);
      if (currentIndexOfHash < 0) {
        currentIndexOfHash = indexOfHash(payload, 605508452);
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
        index + 6 <= payload.length && (readU32(payload, index) & -256) == 605508352;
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

      try {
        payloadStream.write(currentBuffer);
      } catch (IOException ioException) {
      }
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

  private static byte[] recordLv(
      int recordLvIndex, String recordLvKey, int inputRecordLvIndex, int localRecordLvIndex) {
    byte[] payload = (recordLvKey + "\u0000").getBytes(StandardCharsets.UTF_16LE);
    ByteArrayOutputStream payloadStream = new ByteArrayOutputStream(64 + payload.length);
    writeU32(payloadStream, recordLvIndex);
    int number = payload.length / 2;
    payloadStream.write(number & 0xFF);
    payloadStream.write(number >>> 8 & 0xFF);
    payloadStream.writeBytes(payload);
    writeU32(payloadStream, Math.max(1, inputRecordLvIndex));
    writeU32(payloadStream, 960259172);
    writeU32(payloadStream, 0);
    writeU32(payloadStream, 0);
    writeU32(payloadStream, localRecordLvIndex);
    writeU32(payloadStream, 0);
    writeU32(payloadStream, 0);
    writeU32(payloadStream, 0);
    payloadStream.write(0);
    payloadStream.write(0);
    return payloadStream.toByteArray();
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
    int currentU32 = readU32(payload, number + 8);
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
      if ((readU32(payload, index) & -65536) != 425066496) {
        return -1;
      }
      index = nextKnownEffectOrRecordTag(payload, index + 4);
    }
    return index - recFullLenIndex;
  }

  private static int nextKnownEffectOrRecordTag(byte[] payload, int localNumber) {
    while (localNumber + 4 <= payload.length) {
      int localU32 = readU32(payload, localNumber);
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
    if (verifyTailIndex >= 0 && verifyTailIndex + 8 <= payload.length) {
      if (readU32(payload, verifyTailIndex) != 1) {
        return false;
      } else {
        for (int number = verifyTailIndex; number + 4 <= payload.length; number += 4) {
          if (readU32(payload, number) == 960287859) {
            return true;
          }
        }

        return false;
      }
    } else {
      return false;
    }
  }

  private static int skillHash(int skillHashIndex) {
    return skillHashIndex < 10 ? 605508450 + skillHashIndex : 605505806 + (skillHashIndex - 10);
  }

  public static record SkRec(String name, int level, int slot, int subCount) {}
}
