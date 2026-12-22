/* 【模块职责】从职业技能定义重组技能列表、热键与技能专精投影。
 * 【上游入口与下游输出】GameContext 启动时绑定 ClassSkillDao，角色包编码器调用重建方法。
 * 【线程模型与不变量】当前包必须绑定正确职业，复用目录不等同复用某位角色的已学技能。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改职业映射后跑 p4_feature_completion_e2e.py 的技能快照与重登。
 */

package org.jfzr.protocol;

import java.io.ByteArrayOutputStream;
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
    if (payload == null || entries == null || entries.isEmpty()) {
      return payload;
    }
    int start = indexOfHash(payload, 605508452);
    if (start < 0) {
      return payload;
    }
    int tail = start;
    int count = 0;
    while (tail + 6 <= payload.length && (readU32(payload, tail) & -256) == 605508352) {
      int length = recLen(payload, tail);
      if (length <= 0) {
        break;
      }
      tail += length;
      count++;
    }
    if (count == 0) {
      return payload;
    }
    var output = new ByteArrayOutputStream(payload.length + 256);
    output.write(payload, 0, start);
    for (int slot = 0; slot < count; slot++) {
      output.writeBytes(record(605508452 + slot, entries.get(slot % entries.size()), 31932 + slot));
    }
    output.write(payload, tail, payload.length - tail);
    byte[] replaced = output.toByteArray();
    log.info("[Skill] projected {} choices into {} existing learned-skill slots", entries.size(), count);
    return replaced;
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

  static int readU32(byte[] payload, int offset) {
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

  static int indexOfHash(byte[] index, int indexOfHashIndex) {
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

  static void writeU32(ByteArrayOutputStream payloadStream, int offset) {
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

      return payloadStream.toByteArray();
    }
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
    return IdentitySkillListCodec.rebuild(payload, entries, inputEntries, localEntries, entries2);
  }

  public static record SkRec(String name, int level, int slot, int subCount) {}
}
