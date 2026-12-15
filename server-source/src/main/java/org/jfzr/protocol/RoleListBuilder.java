/*
 * 【模块职责】处理角色列表投影及相关原生宽字符串、外观补丁。
 * 【上游入口与下游输出】ServerFrameCatalog、角色编解码器及场景编码器复用；含 0x3B88 静态身份段补丁。
 * 【线程模型与不变量】UTF-16 长度按码元；重写只应用给当前角色，不能覆写原始资料。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更身份或字符串时跑 zenith_native_journey.py 与 p4_feature_completion_e2e.py。
 */
package org.jfzr.protocol;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class RoleListBuilder {
  private static final int APPLE_ITEM_TAG = 24720;
  private static final int STATUS_TAG = 64627;
  private static final int ASSOC_ARRAY_TAG = 52878;
  private static final Logger log = LoggerFactory.getLogger(RoleListBuilder.class);
  private static final byte[] THIEF_PARTS =
      new byte[] {
        98, 83, 48, 17, 5, 0, 72, 0, 69, 0, 65, 0, 68, 0, 0, 0, 0, 3, -1, 99, 83, 48, 17, 6, 0, 85,
        0, 80, 0, 80, 0, 69, 0, 82, 0, 0, 0, 0, 4, 0, 100, 83, 48, 17, 6, 0, 76, 0, 79, 0, 87, 0,
        69, 0, 82, 0, 0, 0, 0, 9, 0, 101, 83, 48, 17, 5, 0, 72, 0, 65, 0, 78, 0, 68, 0, 0, 0, 0, 9,
        7, 102, 83, 48, 17, 5, 0, 70, 0, 79, 0, 79, 0, 84, 0, 0, 0, 0, 4, 9, 103, 83, 48, 17, 5, 0,
        70, 0, 65, 0, 67, 0, 69, 0, 0, 0, 0, -1, -1, 104, 83, 48, 17, 4, 0, 69, 0, 89, 0, 69, 0, 0,
        0, 0, 8, -1
      };
  public static final long DELETE_GRACE_US = 259200000000L;
  public static final long CLIENT_NOW_TICKS = 19778166415000000L;
  public static final long DELETED_SENTINEL_TICKS = 18618595200000000L;

  private RoleListBuilder() {}

  public static byte[] wstr(String wstrKey) {
    byte[] currentPayload = (wstrKey + "\u0000").getBytes(StandardCharsets.UTF_16LE);
    byte[] buffer = new byte[2 + currentPayload.length];
    buffer[0] = (byte) (currentPayload.length / 2 & 0xFF);
    buffer[1] = (byte) (currentPayload.length / 2 >> 8 & 0xFF);
    System.arraycopy(currentPayload, 0, buffer, 2, currentPayload.length);
    return buffer;
  }

  public static Object[] readWstr(byte[] inputPayload, int offset) {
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

  public static int wstrLen(byte[] inputPayload, int wstrLenIndex) {
    if (wstrLenIndex + 2 > inputPayload.length) {
      return 0;
    } else {
      int number = inputPayload[wstrLenIndex] & 255 | (inputPayload[wstrLenIndex + 1] & 255) << 8;
      int currentNumber = 2 + number * 2;
      return wstrLenIndex + currentNumber <= inputPayload.length && number > 0 ? currentNumber : 0;
    }
  }

  public static byte[] replaceEqualLengthWString(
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

  public static byte[] build3B88(byte[] inputPayload, RoleListBuilder.Ident ident) {
    ArrayList currentEntries = new ArrayList();
    int number = 0;
    int currentWstrLen = wstrLen(inputPayload, number);
    currentEntries.add(wstr(ident.account()));
    number += currentWstrLen;
    currentEntries.add(slice(inputPayload, number, number + 4));
    number += 4;
    int localWstrLen = wstrLen(inputPayload, number);
    currentEntries.add(wstr(ident.name()));
    number += localWstrLen;
    int currentFrameUid = ident.frameUid() != 0 ? ident.frameUid() : readU32(inputPayload, number);
    byte[] buffer = new byte[8];
    buffer[0] = (byte) (currentFrameUid & 0xFF);
    buffer[1] = (byte) (currentFrameUid >>> 8 & 0xFF);
    buffer[2] = (byte) (currentFrameUid >>> 16 & 0xFF);
    buffer[3] = (byte) (currentFrameUid >>> 24 & 0xFF);
    if (ident.deleteRemainingSec() > 0L) {
      long currentDeleteRemainingSec = ident.deleteRemainingSec();
      buffer[4] = (byte) ((int) (currentDeleteRemainingSec & 255L));
      buffer[5] = (byte) ((int) (currentDeleteRemainingSec >>> 8 & 255L));
      buffer[6] = (byte) ((int) (currentDeleteRemainingSec >>> 16 & 255L));
      buffer[7] = (byte) ((int) (currentDeleteRemainingSec >>> 24 & 255L));
    } else {
      System.arraycopy(inputPayload, number + 4, buffer, 4, 4);
    }

    currentEntries.add(buffer);
    number += 8;
    int wstrLen2 = wstrLen(inputPayload, number);
    Object[] arguments = readWstr(inputPayload, number);
    String text = ident.deleteRemainingSec() > 0L ? "DELETING" : (String) arguments[0];
    currentEntries.add(wstr(text));
    number += wstrLen2;
    int wstrLen3 = wstrLen(inputPayload, number);
    currentEntries.add(wstr(ident.classCode()));
    number += wstrLen3;
    currentEntries.add(slice(inputPayload, number, inputPayload.length));
    return join(currentEntries);
  }

  public static byte[] rebuildJoinVillage(
      byte[] inputPayload,
      String rebuildJoinVillageKey,
      String inputRebuildJoinVillageKey,
      int rebuildJoinVillageIndex) {
    if (inputPayload != null && inputPayload.length >= 4) {
      Object[] arguments = readWstr(inputPayload, 2);
      int number = 2 + (Integer) arguments[1];
      Object[] currentArguments = readWstr(inputPayload, number);
      int currentNumber = number + (Integer) currentArguments[1];
      ByteArrayOutputStream payloadStream = new ByteArrayOutputStream(inputPayload.length + 16);
      payloadStream.write(rebuildJoinVillageIndex & 0xFF);
      payloadStream.write(rebuildJoinVillageIndex >>> 8 & 0xFF);
      payloadStream.writeBytes(
          wstr(
              rebuildJoinVillageKey != null && !rebuildJoinVillageKey.isBlank()
                  ? rebuildJoinVillageKey
                  : (String) arguments[0]));
      payloadStream.writeBytes(
          wstr(
              inputRebuildJoinVillageKey != null && !inputRebuildJoinVillageKey.isBlank()
                  ? inputRebuildJoinVillageKey
                  : (String) currentArguments[0]));
      payloadStream.write(inputPayload, currentNumber, inputPayload.length - currentNumber);
      return payloadStream.toByteArray();
    } else {
      return inputPayload;
    }
  }

  public static byte[] rebuildJoinVillage(
      byte[] inputPayload, String rebuildJoinVillageKey, String inputRebuildJoinVillageKey) {
    return inputPayload != null && inputPayload.length >= 4
        ? rebuildJoinVillage(
            inputPayload,
            rebuildJoinVillageKey,
            inputRebuildJoinVillageKey,
            inputPayload[0] & 255 | (inputPayload[1] & 255) << 8)
        : inputPayload;
  }

  public static byte[] replaceAllWStrings(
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

  public static byte[] retargetEquipPayload(
      byte[] inputPayload, int retargetEquipPayloadIndex, float amount) {
    if (inputPayload == null) {
      return null;
    } else if (inputPayload.length < retargetEquipPayloadIndex + 260) {
      return null;
    } else {
      float floatLe = readFloatLE(inputPayload, retargetEquipPayloadIndex + 48);
      float currentFloatLe = readFloatLE(inputPayload, retargetEquipPayloadIndex + 250);
      if (floatLe == 50.0F && currentFloatLe == 50.0F) {
        int u16Le = readU16LE(inputPayload, retargetEquipPayloadIndex + 255);
        writeFloatLE(inputPayload, retargetEquipPayloadIndex + 48, amount);
        writeFloatLE(inputPayload, retargetEquipPayloadIndex + 250, amount);
        int currentU16Le = readU16LE(inputPayload, retargetEquipPayloadIndex + 255);
        if (u16Le != currentU16Le) {
          log.error("[0x4BE3] 写入破坏了字符串长度前缀（{} -> {}），回滚", u16Le, currentU16Le);
          writeFloatLE(inputPayload, retargetEquipPayloadIndex + 48, 50.0F);
          writeFloatLE(inputPayload, retargetEquipPayloadIndex + 250, 50.0F);
          return null;
        } else {
          log.info("[0x4BE3] 耐久改写为 {}：+0x30 与 +0xfa 各一处（NONE 长度前缀 {} 保持不变）", amount, currentU16Le);
          return inputPayload;
        }
      } else {
        log.error("[0x4BE3] 耐久槽非预期值（+0x30={} +0xfa={}），拒绝改写", floatLe, currentFloatLe);
        return null;
      }
    }
  }

  private static float readFloatLE(byte[] inputPayload, int offset) {
    int number =
        inputPayload[offset] & 255
            | (inputPayload[offset + 1] & 255) << 8
            | (inputPayload[offset + 2] & 255) << 16
            | (inputPayload[offset + 3] & 255) << 24;
    return Float.intBitsToFloat(number);
  }

  private static int readU16LE(byte[] inputPayload, int offset) {
    return inputPayload[offset] & 0xFF | (inputPayload[offset + 1] & 0xFF) << 8;
  }

  private static void writeFloatLE(byte[] inputPayload, int offset, float amount) {
    int floatToRawIntBits = Float.floatToRawIntBits(amount);
    inputPayload[offset] = (byte) (floatToRawIntBits & 0xFF);
    inputPayload[offset + 1] = (byte) (floatToRawIntBits >>> 8 & 0xFF);
    inputPayload[offset + 2] = (byte) (floatToRawIntBits >>> 16 & 0xFF);
    inputPayload[offset + 3] = (byte) (floatToRawIntBits >>> 24 & 0xFF);
  }

  public static byte[] patchSetEquipment(
      byte[] inputPayload, String patchSetEquipmentKey, int patchSetEquipmentIndex) {
    return patchSetEquipment(inputPayload, patchSetEquipmentKey, patchSetEquipmentIndex, false);
  }

  public static byte[] patchSetEquipment(
      byte[] inputPayload,
      String patchSetEquipmentKey,
      int patchSetEquipmentIndex,
      boolean enabled) {
    return patchSetEquipment(
        inputPayload, patchSetEquipmentKey, patchSetEquipmentIndex, enabled, null);
  }

  public static byte[] patchSetEquipment(
      byte[] inputPayload,
      String patchSetEquipmentKey,
      int patchSetEquipmentIndex,
      boolean enabled,
      int[] numbers) {
    if (inputPayload == null || inputPayload.length < 8) {
      return null;
    }
    int number3 = setEquipmentPayloadOffset(inputPayload);
    if (number3 < 0) {
      return null;
    }
    int number = inputPayload[0] & 255 | (inputPayload[1] & 255) << 8;
    int localNumber = 2 + number * 2 + 4;
    String text =
        patchSetEquipmentKey != null && !patchSetEquipmentKey.isBlank()
            ? patchSetEquipmentKey
            : new String(inputPayload, 2, number * 2, StandardCharsets.UTF_16LE)
                .replace("\u0000", "");
    ByteArrayOutputStream payloadStream = new ByteArrayOutputStream(inputPayload.length + 8);
    payloadStream.writeBytes(wstr(text));
    writeU32LE(payloadStream, patchSetEquipmentIndex);
    payloadStream.write(inputPayload, localNumber, inputPayload.length - localNumber);
    byte[] toByteArray = payloadStream.toByteArray();
    if (enabled && numbers != null && numbers.length >= 3) {
      patchEquipmentWeaponUid(toByteArray, numbers);
    }
    return verifyEquipmentRewrite(
        inputPayload, text, patchSetEquipmentIndex, enabled, number3, toByteArray);
  }

  private static void patchEquipmentWeaponUid(byte[] toByteArray, int[] numbers) {
    int number4 = toByteArray[0] & 255 | (toByteArray[1] & 255) << 8;
    int number5 = 2 + number4 * 2 + 4;
    int number6 = toByteArray[number5] & 255 | (toByteArray[number5 + 1] & 255) << 8;
    int number7 = number5 + 2 + number6 * 2;
    int number8 = number7 + 20;
    if (number8 + 10 <= toByteArray.length) {
      writeU16LE(toByteArray, number8 + 2, numbers[0]);
      writeU16LE(toByteArray, number8 + 4, numbers[1]);
      log.info(
          "[0x4BE3] weapon uid \u2192 0x{} (\u6309\u89d2\u8272\u54cd\u5e94\u5f0f)",
          String.format("%04X%04X%04X", numbers[2], numbers[1], numbers[0]));
    }
  }

  private static byte[] verifyEquipmentRewrite(
      byte[] inputPayload,
      String text,
      int patchSetEquipmentIndex,
      boolean enabled,
      int number3,
      byte[] toByteArray) {
    int number9 = toByteArray[0] & 255 | (toByteArray[1] & 255) << 8;
    int number10 = 2 + number9 * 2 + 4;
    int number11 = toByteArray[number10] & 255 | (toByteArray[number10 + 1] & 255) << 8;
    int number12 = number10 + 2 + number11 * 2;
    int number13 = toByteArray[number12] & 255 | (toByteArray[number12 + 1] & 255) << 8;
    int number14 = inputPayload[number3] & 255 | (inputPayload[number3 + 1] & 255) << 8;
    if (number13 != number14) {
      log.error("[0x4BE3] 自校验失败：payload 首 u16 {} != {}，拒绝下发", number13, number14);
      return null;
    }
    log.info(
        "[0x4BE3] 身份改写完成 name='{}' serial={} 长度 {}B→{}B payload@0x{}",
        new Object[] {
          text,
          patchSetEquipmentIndex,
          inputPayload.length,
          toByteArray.length,
          Integer.toHexString(number12)
        });
    if (!enabled) {
      return toByteArray;
    }
    byte[] retargeted = retargetEquipPayload(toByteArray, number12, 100.0F);
    if (retargeted == null) {
      log.error("[0x4BE3] 耐久改写失败，回退原帧");
      return toByteArray;
    }
    return retargeted;
  }

  public static byte[] patchCreatePlayer(
      byte[] inputPayload,
      int patchCreatePlayerIndex,
      String patchCreatePlayerKey,
      String inputPatchCreatePlayerKey) {
    if (inputPayload != null && inputPayload.length >= 12) {
      byte[] clone = (byte[]) inputPayload.clone();
      clone[4] = (byte) (patchCreatePlayerIndex & 0xFF);
      clone[5] = (byte) (patchCreatePlayerIndex >>> 8 & 0xFF);
      clone[6] = (byte) (patchCreatePlayerIndex >>> 16 & 0xFF);
      clone[7] = (byte) (patchCreatePlayerIndex >>> 24 & 0xFF);
      Object[] arguments = readWstr(clone, 8);
      int number = 8 + (Integer) arguments[1];
      Object[] currentArguments = readWstr(clone, number);
      boolean enabled =
          ((String) arguments[0]).length()
                  == (patchCreatePlayerKey == null ? 0 : patchCreatePlayerKey.length())
              && ((String) currentArguments[0]).length()
                  == (inputPatchCreatePlayerKey == null ? 0 : inputPatchCreatePlayerKey.length());
      if (enabled) {
        writeWstrInPlace(
            clone, 8, patchCreatePlayerKey == null ? (String) arguments[0] : patchCreatePlayerKey);
        writeWstrInPlace(
            clone,
            number,
            inputPatchCreatePlayerKey == null
                ? (String) currentArguments[0]
                : inputPatchCreatePlayerKey);
        return clone;
      } else {
        int currentNumber = number + (Integer) currentArguments[1];
        ByteArrayOutputStream payloadStream = new ByteArrayOutputStream(clone.length + 16);
        payloadStream.write(clone, 0, 8);
        payloadStream.writeBytes(
            wstr(patchCreatePlayerKey == null ? (String) arguments[0] : patchCreatePlayerKey));
        payloadStream.writeBytes(
            wstr(
                inputPatchCreatePlayerKey == null
                    ? (String) currentArguments[0]
                    : inputPatchCreatePlayerKey));
        payloadStream.write(clone, currentNumber, clone.length - currentNumber);
        return payloadStream.toByteArray();
      }
    } else {
      return inputPayload;
    }
  }

  public static byte[] patchCreatePlayerForClass(
      byte[] inputPayload,
      int patchCreatePlayerForClassIndex,
      String patchCreatePlayerForClassKey,
      String inputPatchCreatePlayerForClassKey,
      int inputPatchCreatePlayerForClassIndex,
      byte[] localPayload) {
    if (inputPayload == null || inputPayload.length < 330 || patchCreatePlayerForClassKey == null) {
      return inputPayload;
    }
    Object[] arguments = readWstr(inputPayload, 8);
    if (arguments == null) {
      return inputPayload;
    }
    String text = (String) arguments[0];
    byte[] currentPatchCreatePlayer =
        patchCreatePlayer(
            inputPayload,
            patchCreatePlayerForClassIndex,
            patchCreatePlayerForClassKey,
            inputPatchCreatePlayerForClassKey);
    if (currentPatchCreatePlayer == null || currentPatchCreatePlayer.length < 330) {
      return currentPatchCreatePlayer;
    }
    int number =
        inputPatchCreatePlayerForClassIndex <= 0
            ? frameUidForClass(patchCreatePlayerForClassKey)
            : inputPatchCreatePlayerForClassIndex;
    if (number <= 0) {
      number = 2034;
    }
    currentPatchCreatePlayer =
        patchFrameClassUid(currentPatchCreatePlayer, patchCreatePlayerForClassKey, number);
    if (!patchCreatePlayerForClassKey.equals(text)) {
      currentPatchCreatePlayer =
          replaceAllWStrings(currentPatchCreatePlayer, text, patchCreatePlayerForClassKey);
    }
    patchClassParts(currentPatchCreatePlayer, patchCreatePlayerForClassKey);
    return currentPatchCreatePlayer;
  }

  private static byte[] patchFrameClassUid(
      byte[] currentPatchCreatePlayer, String patchCreatePlayerForClassKey, int number) {
    byte[] currentPayload = "SIDECHARACTER3".getBytes(StandardCharsets.UTF_16LE);
    int currentCreatePlayerPosOffset = createPlayerPosOffset(currentPatchCreatePlayer);
    if (currentCreatePlayerPosOffset >= 0
        && currentCreatePlayerPosOffset < currentPatchCreatePlayer.length) {
      int currentIndexOf =
          indexOf(currentPatchCreatePlayer, currentPayload, currentCreatePlayerPosOffset);
      if (currentIndexOf > 0 && currentIndexOf - 10 >= 0) {
        int u32 = readU32(currentPatchCreatePlayer, currentIndexOf - 10);
        Object[] currentArguments = readWstr(currentPatchCreatePlayer, currentIndexOf - 2);
        String currentText = (String) currentArguments[0];
        if (u32 != number) {
          currentPatchCreatePlayer[currentIndexOf - 10] = (byte) (number & 0xFF);
          currentPatchCreatePlayer[currentIndexOf - 9] = (byte) (number >>> 8 & 0xFF);
          currentPatchCreatePlayer[currentIndexOf - 8] = (byte) (number >>> 16 & 0xFF);
          currentPatchCreatePlayer[currentIndexOf - 7] = (byte) (number >>> 24 & 0xFF);
          log.info(
              "[RoleList]   0x1DD9 frameUid @{} \u6539\u5199 {} \u2192 {}",
              new Object[] {currentIndexOf - 10, u32, number});
        }

        if (!patchCreatePlayerForClassKey.equals(currentText)) {
          currentPatchCreatePlayer =
              replaceAllWStrings(
                  currentPatchCreatePlayer, currentText, patchCreatePlayerForClassKey);
        }
      }
    }

    return currentPatchCreatePlayer;
  }

  private static void patchClassParts(
      byte[] currentPatchCreatePlayer, String patchCreatePlayerForClassKey) {
    byte[] payload2 = null;
    if ("THIEF".equals(patchCreatePlayerForClassKey)) {
      payload2 = THIEF_PARTS;
    }

    if (payload2 != null) {
      byte[] buffer = new byte[] {98, 83, 48, 17, 5, 0, 72, 0, 69, 0, 65, 0, 68};
      int localIndexOf = indexOf(currentPatchCreatePlayer, buffer, 8);
      if (localIndexOf >= 0 && localIndexOf + payload2.length <= currentPatchCreatePlayer.length) {
        System.arraycopy(payload2, 0, currentPatchCreatePlayer, localIndexOf, payload2.length);
        log.info(
            "[RoleList]   0x1DD9 \u90e8\u4ef6\u5757 @{} \u5df2\u66ff\u6362\u4e3a {} ({}B) \u603b\u957f={}",
            new Object[] {
              localIndexOf,
              patchCreatePlayerForClassKey,
              payload2.length,
              currentPatchCreatePlayer.length
            });
      } else {
        log.warn("[RoleList]   0x1DD9 部件块HEAD未找到@>=8，跳过部件替换 (at={})", localIndexOf);
      }
    }
  }

  private static int frameUidForClass(String frameUidForClassKey) {
    if (frameUidForClassKey == null) {
      return 0;
    } else if ("SIDECHARACTER1".equals(frameUidForClassKey)) {
      return 2031;
    } else if ("THIEF".equals(frameUidForClassKey)) {
      return 2033;
    } else if ("SIDECHARACTER3".equals(frameUidForClassKey)) {
      return 2034;
    } else {
      return "SIDECHARACTER5".equals(frameUidForClassKey) ? 371 : 0;
    }
  }

  private static byte[] wstrU32(int wstrU32Index) {
    return new byte[] {
      (byte) (wstrU32Index & 0xFF),
      (byte) (wstrU32Index >>> 8 & 0xFF),
      (byte) (wstrU32Index >>> 16 & 0xFF),
      (byte) (wstrU32Index >>> 24 & 0xFF)
    };
  }

  public static byte[] replaceWStringPrefix(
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

  public static byte[] patchCreatePlayerPosition(
      byte[] inputPayload, float amount, float inputAmount, float localAmount) {
    int currentCreatePlayerPosOffset = createPlayerPosOffset(inputPayload);
    if (currentCreatePlayerPosOffset >= 0
        && currentCreatePlayerPosOffset + 12 <= inputPayload.length) {
      ByteBuffer buffer = ByteBuffer.wrap(inputPayload).order(ByteOrder.LITTLE_ENDIAN);
      buffer.putFloat(currentCreatePlayerPosOffset, amount);
      buffer.putFloat(currentCreatePlayerPosOffset + 4, inputAmount);
      buffer.putFloat(currentCreatePlayerPosOffset + 8, localAmount);
      return inputPayload;
    } else {
      if (inputPayload != null) {
        java.util.logging.Logger.getLogger("jfzr")
            .warning(
                "[role] 0x1DD9 \u5750\u6807\u504f\u79fb\u4e0d\u53ef\u89e3\u6790\uff08len="
                    + (inputPayload == null ? 0 : inputPayload.length)
                    + "\uff09\u21d2 \u8df3\u8fc7\u5750\u6807\u6539\u5199");
      }

      return inputPayload;
    }
  }

  public static int createPlayerPosOffset(byte[] inputPayload) {
    if (inputPayload != null && inputPayload.length >= 12) {
      Object[] arguments = readWstr(inputPayload, 8);
      if (arguments == null) {
        return -1;
      } else {
        int number = 8 + (Integer) arguments[1];
        Object[] currentArguments = readWstr(inputPayload, number);
        if (currentArguments == null) {
          return -1;
        } else {
          int currentNumber = number + (Integer) currentArguments[1];
          return currentNumber + 2;
        }
      }
    } else {
      return -1;
    }
  }

  private static void writeWstrInPlace(byte[] inputPayload, int offset, String index) {
    int currentIndex = inputPayload[offset] & 255 | (inputPayload[offset + 1] & 255) << 8;

    for (int localIndex = 0;
        localIndex < index.length() && localIndex < currentIndex;
        localIndex++) {
      inputPayload[offset + 2 + localIndex * 2] = (byte) (index.charAt(localIndex) & 255);
      inputPayload[offset + 3 + localIndex * 2] = (byte) (index.charAt(localIndex) >> '\b' & 0xFF);
    }
  }

  public static byte[] buildSyncProgress(String syncProgressKey, int syncProgressIndex) {
    byte[] currentWstr = wstr(syncProgressKey == null ? "" : syncProgressKey);
    byte[] buffer = new byte[currentWstr.length + 4];
    System.arraycopy(currentWstr, 0, buffer, 0, currentWstr.length);
    int length = currentWstr.length;
    buffer[length] = (byte) (syncProgressIndex & 0xFF);
    buffer[length + 1] = (byte) (syncProgressIndex >>> 8 & 0xFF);
    buffer[length + 2] = (byte) (syncProgressIndex >>> 16 & 0xFF);
    buffer[length + 3] = (byte) (syncProgressIndex >>> 24 & 0xFF);
    return buffer;
  }

  public static byte[] normalizeDeletedDateTime(
      byte[] inputPayload, long normalizeDeletedDateTimeId) {
    if (inputPayload == null) {
      return inputPayload;
    } else {
      byte[] buffer = new byte[] {24, -92};
      byte[] currentBuffer = new byte[] {-25, -29};
      int number = -1;
      long identifier = 0L;

      for (int index = 0; index + 12 <= inputPayload.length; index++) {
        if (inputPayload[index] == currentBuffer[0]
            && inputPayload[index + 1] == currentBuffer[1]) {
          int currentNumber = index + 4;

          for (int currentIndex = 0; currentIndex < 8; currentIndex++) {
            identifier |=
                (long) (inputPayload[currentNumber + currentIndex] & 255) << currentIndex * 8;
          }
        }

        if (inputPayload[index] == buffer[0] && inputPayload[index + 1] == buffer[1]) {
          number = index;
        }
      }

      if (number >= 0 && identifier > 0L) {
        long currentIdentifier =
            normalizeDeletedDateTimeId > 0L ? identifier + 259200000000L : 18618595200000000L;
        int localNumber = number + 4;

        for (int localIndex = 0; localIndex < 8; localIndex++) {
          inputPayload[localNumber + localIndex] =
              (byte) ((int) (currentIdentifier >>> localIndex * 8 & 255L));
        }

        return inputPayload;
      } else {
        return inputPayload;
      }
    }
  }

  public static byte[] markDeletedOracle(byte[] inputPayload, long markDeletedOracleId) {
    if (inputPayload == null) {
      return inputPayload;
    } else {
      byte[] buffer = new byte[] {24, -92};
      int number = -1;

      for (int index = 0; index + 12 <= inputPayload.length; index++) {
        if (inputPayload[index] == buffer[0] && inputPayload[index + 1] == buffer[1]) {
          number = index;
        }
      }

      if (number >= 0) {
        long identifier = 19778166415000000L + markDeletedOracleId * 1000000L;
        int currentNumber = number + 4;

        for (int currentIndex = 0; currentIndex < 8; currentIndex++) {
          inputPayload[currentNumber + currentIndex] =
              (byte) ((int) (identifier >>> currentIndex * 8 & 255L));
        }
      }

      if (inputPayload.length > 0) {
        inputPayload[inputPayload.length - 1] = 1;
      }

      return inputPayload;
    }
  }

  public static byte[] rebuildAccountName(
      byte[] inputPayload, String rebuildAccountNameKey, String inputRebuildAccountNameKey) {
    int currentWstrLen = wstrLen(inputPayload, 0);
    int localWstrLen = wstrLen(inputPayload, currentWstrLen);
    ArrayList currentEntries = new ArrayList();
    currentEntries.add(wstr(rebuildAccountNameKey));
    currentEntries.add(wstr(inputRebuildAccountNameKey));
    currentEntries.add(slice(inputPayload, currentWstrLen + localWstrLen, inputPayload.length));
    return join(currentEntries);
  }

  public static byte[] setLevelInDetail(
      byte[] inputPayload,
      String setLevelInDetailKey,
      String inputSetLevelInDetailKey,
      int setLevelInDetailIndex) {
    byte[] currentRebuildAccountName =
        rebuildAccountName(inputPayload, setLevelInDetailKey, inputSetLevelInDetailKey);
    Object[] arguments = readWstr(currentRebuildAccountName, 0);
    int number = (Integer) arguments[1];
    Object[] currentArguments = readWstr(currentRebuildAccountName, number);
    int currentNumber = number + (Integer) currentArguments[1];
    int localNumber = currentNumber + 4 + 4;
    if (localNumber > currentRebuildAccountName.length) {
      return currentRebuildAccountName;
    } else {
      currentRebuildAccountName[localNumber - 4] = (byte) (setLevelInDetailIndex & 0xFF);
      currentRebuildAccountName[localNumber - 3] = (byte) (setLevelInDetailIndex >>> 8 & 0xFF);
      currentRebuildAccountName[localNumber - 2] = (byte) (setLevelInDetailIndex >>> 16 & 0xFF);
      currentRebuildAccountName[localNumber - 1] = (byte) (setLevelInDetailIndex >>> 24 & 0xFF);
      return normalizeVillage(currentRebuildAccountName, setLevelInDetailIndex);
    }
  }

  public static byte[] setGoldInDetail(byte[] inputPayload, long setGoldInDetailId) {
    Object[] arguments = readWstr(inputPayload, 0);
    int number = (Integer) arguments[1];
    Object[] currentArguments = readWstr(inputPayload, number);
    int currentNumber = number + (Integer) currentArguments[1];
    int localNumber = currentNumber + 12;
    if (localNumber + 4 > inputPayload.length) {
      return inputPayload;
    } else {
      inputPayload[localNumber] = (byte) ((int) (setGoldInDetailId & 255L));
      inputPayload[localNumber + 1] = (byte) ((int) (setGoldInDetailId >>> 8 & 255L));
      inputPayload[localNumber + 2] = (byte) ((int) (setGoldInDetailId >>> 16 & 255L));
      inputPayload[localNumber + 3] = (byte) ((int) (setGoldInDetailId >>> 24 & 255L));
      return inputPayload;
    }
  }

  private static byte[] normalizeVillage(byte[] index, int normalizeVillageIndex) {
    String text = normalizeVillageIndex >= 15 ? "Ep02Village01" : "Ep01Village01";
    byte[] currentWstr = wstr(text);
    byte[] localWstr = wstr("Ep02Village01");
    byte[] wstr2 = wstr("Ep01Village01");

    for (int currentIndex = 0; currentIndex + currentWstr.length <= index.length; currentIndex++) {
      boolean enabled = true;
      boolean currentEnabled = true;

      for (int localIndex = 0; localIndex < localWstr.length; localIndex++) {
        if (index[currentIndex + localIndex] != localWstr[localIndex]) {
          enabled = false;
          break;
        }
      }

      if (enabled) {
        System.arraycopy(currentWstr, 0, index, currentIndex, currentWstr.length);
      } else {
        for (int index2 = 0; index2 < wstr2.length; index2++) {
          if (index[currentIndex + index2] != wstr2[index2]) {
            currentEnabled = false;
            break;
          }
        }

        if (currentEnabled) {
          System.arraycopy(currentWstr, 0, index, currentIndex, currentWstr.length);
        }
      }
    }

    return index;
  }

  public static int setEquipmentPayloadOffset(byte[] inputPayload) {
    if (inputPayload == null || inputPayload.length < 12) {
      return -1;
    }
    int firstLength = inputPayload[0] & 255 | (inputPayload[1] & 255) << 8;
    if (firstLength <= 0) {
      return -1;
    }
    int secondName = 2 + firstLength * 2 + 4;
    if (secondName + 2 > inputPayload.length) {
      return -1;
    }
    int secondLength = inputPayload[secondName] & 255 | (inputPayload[secondName + 1] & 255) << 8;
    if (secondLength <= 0) {
      return -1;
    }
    int cursor = secondName + 2 + secondLength * 2;
    return cursor <= inputPayload.length ? cursor : -1;
  }

  public static byte[] clearEquipSlotAsEmptyWString(byte[] inputPayload, int number) {
    if (inputPayload == null || inputPayload.length < number + 56) {
      return null;
    } else if (readU32(inputPayload, number) != -829493343) {
      log.error("[0x4BE3] payload \u9996 tag \u975e EquipInfo/assoc\uff0c\u62d2\u7edd\u6539\u5199");
      return null;
    } else if (readU32(inputPayload, number + 8) != -1281723469) {
      log.error(
          "[0x4BE3] \u69fd 0 \u5757\u7ed3\u6784\u975e\u9884\u671f\uff0c\u62d2\u7edd\u6539\u5199");
      return null;
    } else {
      int currentNumber = -1;

      for (int index = number + 20; index + 4 <= inputPayload.length; index++) {
        if (readU32(inputPayload, index) == -829490061) {
          currentNumber = index;
          break;
        }
      }

      if (currentNumber < 0) {
        log.error("[0x4BE3] \u672a\u627e\u5230 Status \u6807\u7b7e\uff0c\u62d2\u7edd\u6539\u5199");
        return null;
      } else {
        byte[] copyOfRange = Arrays.copyOfRange(inputPayload, 0, number + 20);
        writeU16LE(copyOfRange, number + 18, 30247);
        ByteArrayOutputStream payloadStream = new ByteArrayOutputStream(inputPayload.length);

        try {
          payloadStream.write(copyOfRange);
          payloadStream.writeBytes(new byte[] {1, 0, 0, 0});
          payloadStream.write(inputPayload, currentNumber, inputPayload.length - currentNumber);
        } catch (IOException ioException) {
          log.error("[0x4BE3] \u62fc\u63a5\u5931\u8d25: {}", ioException.toString());
          return null;
        }

        byte[] toByteArray = payloadStream.toByteArray();
        log.info(
            "[0x4BE3] 槽 0 已改为空 wstring：{}B → {}B（缩 {}B，Status@0x{}）",
            new Object[] {
              inputPayload.length,
              toByteArray.length,
              inputPayload.length - toByteArray.length,
              Integer.toHexString(currentNumber).toUpperCase()
            });
        return toByteArray;
      }
    }
  }

  public static byte[] buildSetEquipment(
      String setEquipmentKey,
      int setEquipmentIndex,
      String inputSetEquipmentKey,
      byte[] inputPayload) {
    if (setEquipmentKey == null || inputSetEquipmentKey == null || inputPayload == null) {
      return null;
    } else if (!setEquipmentKey.isEmpty() && !inputSetEquipmentKey.isEmpty()) {
      ByteArrayOutputStream payloadStream = new ByteArrayOutputStream(400);

      try {
        payloadStream.write(writeWStr(setEquipmentKey));
        payloadStream.write(writeU32(setEquipmentIndex));
        payloadStream.write(writeWStr("INVALIDATE"));
        payloadStream.write(writeU32(-829493343));
        payloadStream.write(writeU32(1));
        payloadStream.write(writeU16(29619));
        payloadStream.write(writeU16(45978));
        payloadStream.write(writeU32(0));
        payloadStream.write(writeU16(54386));
        payloadStream.write(writeU16(30247));
        payloadStream.write(writeWStr(inputSetEquipmentKey));
        payloadStream.write(inputPayload);
      } catch (IOException ioException) {
        log.error("[0x4BE3] \u81ea\u5efa\u5e27\u5931\u8d25: {}", ioException.toString());
        return null;
      }

      byte[] toByteArray = payloadStream.toByteArray();
      log.info(
          "[0x4BE3] \u81ea\u5efa\u5e27\u5b8c\u6210: name='{}' serial={} weapon='{}' tail={}B \u2192 \u5171 {}B",
          new Object[] {
            setEquipmentKey,
            setEquipmentIndex,
            inputSetEquipmentKey,
            inputPayload.length,
            toByteArray.length
          });
      return toByteArray;
    } else {
      return null;
    }
  }

  public static String weaponTemplateForClass(String weaponTemplateForClassKey) {
    if (weaponTemplateForClassKey == null) {
      return null;
    } else {
      switch (weaponTemplateForClassKey) {
        case "THIEF":
          return "Default_Equip_KNIFE";
        case "SIDECHARACTER1":
          return "Default_Equip_GUN";
        case "SIDECHARACTER2":
          return "Default_Equip_SCYTHE";
        case "SIDECHARACTER3":
          return "Default_Equip_SPEAR";
        case "SIDECHARACTER4":
          return "Default_Equip_STAFF";
        case "SIDECHARACTER5":
          return "Default_Equip_DUELBLADE";
        case "KNIGHT":
          return "Default_Equip_SWORD";
        case "WARRIOR":
          return "Default_Equip_LONGBLADE";
        default:
          return null;
      }
    }
  }

  public static byte[] extractEquipmentTail(byte[] inputPayload, int equipmentTailIndex) {
    if (inputPayload != null && equipmentTailIndex >= 0) {
      for (int index = equipmentTailIndex + 8; index + 4 <= inputPayload.length; index++) {
        if (readU32(inputPayload, index) == -829490061) {
          return Arrays.copyOfRange(inputPayload, index, inputPayload.length);
        }
      }

      return null;
    } else {
      return null;
    }
  }

  private static byte[] writeU16(int offset) {
    return new byte[] {(byte) (offset & 0xFF), (byte) (offset >>> 8 & 0xFF)};
  }

  private static byte[] writeU32(int offset) {
    return new byte[] {
      (byte) (offset & 0xFF),
      (byte) (offset >>> 8 & 0xFF),
      (byte) (offset >>> 16 & 0xFF),
      (byte) (offset >>> 24 & 0xFF)
    };
  }

  private static byte[] writeWStr(String writeWStrKey) {
    String text = writeWStrKey + "\u0000";
    byte[] currentPayload = text.getBytes(StandardCharsets.UTF_16LE);
    byte[] buffer = new byte[2 + currentPayload.length];
    buffer[0] = (byte) (text.length() & 0xFF);
    buffer[1] = (byte) (text.length() >>> 8 & 0xFF);
    System.arraycopy(currentPayload, 0, buffer, 2, currentPayload.length);
    return buffer;
  }

  private static void writeU16LE(byte[] inputPayload, int offset, int inputOffset) {
    inputPayload[offset] = (byte) (inputOffset & 0xFF);
    inputPayload[offset + 1] = (byte) (inputOffset >>> 8 & 0xFF);
  }

  private static void writeU32LE(byte[] inputPayload, int offset, int inputOffset) {
    inputPayload[offset] = (byte) (inputOffset & 0xFF);
    inputPayload[offset + 1] = (byte) (inputOffset >>> 8 & 0xFF);
    inputPayload[offset + 2] = (byte) (inputOffset >>> 16 & 0xFF);
    inputPayload[offset + 3] = (byte) (inputOffset >>> 24 & 0xFF);
  }

  private static int readU32(byte[] inputPayload, int offset) {
    return inputPayload[offset] & 0xFF
        | (inputPayload[offset + 1] & 0xFF) << 8
        | (inputPayload[offset + 2] & 0xFF) << 16
        | (inputPayload[offset + 3] & 0xFF) << 24;
  }

  private static byte[] slice(byte[] inputPayload, int sliceIndex, int inputSliceIndex) {
    if (inputSliceIndex <= sliceIndex) {
      return new byte[0];
    } else {
      int number = Math.min(inputSliceIndex, inputPayload.length);
      byte[] buffer = new byte[number - sliceIndex];
      System.arraycopy(inputPayload, sliceIndex, buffer, 0, buffer.length);
      return buffer;
    }
  }

  private static byte[] join(List<byte[]> inputEntries) {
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

  public static byte[] buildClassEquipFrame(
      byte[] inputPayload,
      int classEquipFrameIndex,
      String classEquipFrameKey,
      String inputClassEquipFrameKey) {
    String text = inputClassEquipFrameKey == null ? "" : inputClassEquipFrameKey;
    String currentText;
    switch (text) {
      case "THIEF":
        currentText = "Default_Equip_KNIFE";
        break;
      case "SIDECHARACTER1":
        currentText = "Default_Equip_GUN";
        break;
      case "SIDECHARACTER3":
        currentText = "Default_Equip_SPEAR";
        break;
      case "SIDECHARACTER5":
        currentText = "Default_Equip_DUELBLADE";
        break;
      default:
        return null;
    }

    return buildClassEquipFrame(
        inputPayload,
        classEquipFrameIndex,
        classEquipFrameKey,
        inputClassEquipFrameKey,
        currentText);
  }

  public static byte[] buildClassEquipFrame(
      byte[] inputPayload,
      int classEquipFrameIndex,
      String classEquipFrameKey,
      String inputClassEquipFrameKey,
      String localClassEquipFrameKey) {
    if (inputPayload == null
        || inputPayload.length < 384
        || inputClassEquipFrameKey == null
        || localClassEquipFrameKey == null
        || localClassEquipFrameKey.isBlank()) {
      return null;
    }
    byte[] currentPayload = inputPayload;
    Object[] arguments = readWstr(inputPayload, 8);
    if (arguments == null) {
      return null;
    }
    int number = 8 + (Integer) arguments[1];
    int currentIndexOf =
        indexOf(inputPayload, "Default_Equip".getBytes(StandardCharsets.UTF_16LE), number);
    int currentNumber = currentIndexOf >= 0 ? currentIndexOf - 2 : -1;
    if (currentNumber < 0) {
      return null;
    }
    int localNumber = findEquipmentClassOffset(currentPayload, number, currentNumber);
    int number3 =
        localNumber
            + 2
            + (currentPayload[localNumber] & 255 | (currentPayload[localNumber + 1] & 255) << 8)
                * 2;
    ByteArrayOutputStream payloadStream = new ByteArrayOutputStream(currentPayload.length + 32);
    payloadStream.write(currentPayload, 0, 4);
    writeU32LE(payloadStream, classEquipFrameIndex);
    payloadStream.writeBytes(wstr(classEquipFrameKey));
    payloadStream.write(currentPayload, number, localNumber - number);
    payloadStream.writeBytes(wstr(inputClassEquipFrameKey));
    payloadStream.write(currentPayload, number3, currentNumber - number3);
    payloadStream.writeBytes(wstr(localClassEquipFrameKey));
    int number4 = currentNumber + 2;
    int number5 =
        currentPayload[currentNumber] & 255 | (currentPayload[currentNumber + 1] & 255) << 8;
    payloadStream.write(
        currentPayload, number4 + number5 * 2, currentPayload.length - (number4 + number5 * 2));
    return payloadStream.toByteArray();
  }

  private static int findEquipmentClassOffset(
      byte[] currentPayload, int number, int currentNumber) {
    int localNumber = -1;
    for (int index = number; index + 2 <= currentNumber; index++) {
      int number2 = currentPayload[index] & 255 | (currentPayload[index + 1] & 255) << 8;
      if (number2 >= 3 && number2 <= 24 && index + 2 + number2 * 2 <= currentNumber) {
        String text =
            new String(currentPayload, index + 2, number2 * 2, StandardCharsets.UTF_16LE)
                .replace("\u0000", "");
        if (text.matches("[A-Za-z_0-9]+")) {
          localNumber = index;
          break;
        }
      }
    }

    return localNumber;
  }

  private static void writeU32LE(ByteArrayOutputStream payloadStream, int offset) {
    payloadStream.write(offset & 0xFF);
    payloadStream.write(offset >>> 8 & 0xFF);
    payloadStream.write(offset >>> 16 & 0xFF);
    payloadStream.write(offset >>> 24 & 0xFF);
  }

  public static byte[] patchAppleItemUid(byte[] inputPayload, int[] numbers) {
    if (inputPayload != null && numbers != null && numbers.length >= 3) {
      byte[] currentPayload = Arrays.copyOf(inputPayload, inputPayload.length);

      for (byte flag = 0; flag + 12 <= currentPayload.length; flag += 2) {
        int number = currentPayload[flag] & 255 | (currentPayload[flag + 1] & 255) << 8;
        if (number == 24720) {
          writeU16LE(currentPayload, flag + 4, numbers[0]);
          writeU16LE(currentPayload, flag + 6, numbers[1]);
          return currentPayload;
        }
      }

      return null;
    } else {
      return null;
    }
  }

  public static byte[] patchStatusFloat(
      byte[] inputPayload, String patchStatusFloatKey, float amount) {
    if (inputPayload == null || patchStatusFloatKey == null) {
      return null;
    }
    byte[] currentPayload = Arrays.copyOf(inputPayload, inputPayload.length);
    for (byte flag = 0; flag + 8 <= currentPayload.length; flag += 2) {
      int number = currentPayload[flag] & 255 | (currentPayload[flag + 1] & 255) << 8;
      if (number != 64627) {
        continue;
      }
      int currentNumber = currentPayload[flag + 2] & 255 | (currentPayload[flag + 3] & 255) << 8;
      if (currentNumber == 52878
          && patchStatusFloatBundle(currentPayload, flag, patchStatusFloatKey, amount)) {
        return currentPayload;
      }
    }
    return null;
  }

  private static boolean patchStatusFloatBundle(
      byte[] currentPayload, int flag, String patchStatusFloatKey, float amount) {
    int u32 = readU32(currentPayload, flag + 4);
    int index = flag + 8;

    for (int currentIndex = 0;
        currentIndex < u32 && index + 4 <= currentPayload.length;
        currentIndex++) {
      int localNumber = currentPayload[index] & 255 | (currentPayload[index + 1] & 255) << 8;
      if (localNumber < 1 || localNumber > 64) {
        break;
      }

      int number2 = index + 2;
      int number3 = number2 + localNumber * 2;
      if (number3 + 4 > currentPayload.length) {
        break;
      }

      String text =
          new String(currentPayload, number2, localNumber * 2 - 2, StandardCharsets.UTF_16LE);
      if (patchStatusFloatKey.equals(text)) {
        writeU32LE(currentPayload, number3, Float.floatToIntBits(amount));
        return true;
      }

      index = number3 + 4;
    }
    return false;
  }

  record Wardrobe(long character, List<org.jfzr.feature.Phase3Gear.Worn> items) {}

  @SuppressWarnings("unchecked")
  static byte[] withWardrobe(
      org.jfzr.game.GameContext ctx,
      java.util.Map<String, Wardrobe> known,
      int op,
      byte[] original) {
    // Restream only server-built typed packets. Never search/replace byte substrings or infer an
    // owner.
    if (op == 56648) {
      return withWardrobeLocations(known, original);
    }
    if (op == 48117 || op == 16326) {
      return withWardrobeRoleFields(ctx, known, op, original);
    }
    return withWardrobeSceneFields(ctx, known, op, original);
  }

  private static byte[] withWardrobeLocations(
      java.util.Map<String, Wardrobe> known, byte[] original) {
    var reader = new PacketReader(original);
    String account = QuestCodec.readString(reader), name = QuestCodec.readString(reader);
    var wardrobe = known.get(name);
    if (wardrobe == null) {
      return original;
    }

    if (reader.u16() != 16780 || reader.u16() != 52878) {
      throw new IllegalStateException("Unknown equipment locations");
    }

    int count = Math.toIntExact(reader.u32());
    var all = new java.util.ArrayList<EquipmentBuilder.Location>();
    for (int n = 0; n < count; n++) {
      if (reader.u16() != OpcodeHash.hash16("item_first_" + n) || reader.u16() != 45978) {
        throw new IllegalStateException("Unknown equipment location tag");
      }

      int kind = (int) reader.u32();
      if (reader.u16() != 22612 || reader.u16() != 45978) {
        throw new IllegalStateException("Unknown equipment location pair");
      }

      all.add(
          new EquipmentBuilder.Location(
              kind, (int) reader.u32(), (int) reader.u32(), reader.u64()));
    }
    if (reader.remaining() != 0) {
      throw new IllegalStateException("Unexpected equipment location trailing bytes");
    }

    for (var worn : wardrobe.items) {
      all.add(new EquipmentBuilder.Location(1, worn.tab(), worn.slot(), worn.serial()));
    }

    return EquipmentBuilder.buildLocations(account, name, all);
  }

  @SuppressWarnings("unchecked")
  private static byte[] withWardrobeRoleFields(
      org.jfzr.game.GameContext ctx,
      java.util.Map<String, Wardrobe> known,
      int op,
      byte[] original) {
    var reader = new PacketReader(original);
    QuestCodec.readString(reader);
    String name = QuestCodec.readString(reader);
    var currentWardrobe = known.get(name);
    if (currentWardrobe == null) {
      return original;
    }

    var vals = new java.util.HashMap<>(RolePartialNativeCodec.decode(op, original).values());
    if (op == 48117) {
      var groups = (List<java.util.Map<String, Object>>) vals.get("EquipItems");
      var palettes =
          org.jfzr.feature.AvatarDyes.palettes(
              ctx.database(),
              currentWardrobe.items.stream()
                  .map(org.jfzr.feature.Phase3Gear.Worn::instance)
                  .toList());
      for (var currentWorn : currentWardrobe.items) {
        var entries =
            (List<java.util.Map<String, Object>>) groups.get(currentWorn.tab()).get("Value");
        var definition =
            InventoryItemBusiness.inventory(
                new org.jfzr.feature.FeatureDb.InvRow(
                    currentWorn.instance(),
                    -1,
                    currentWorn.tab() == 3 ? 6 : 4,
                    currentWorn.row(),
                    currentWorn.id(),
                    1,
                    true,
                    null),
                1);
        definition.put(
            "Serial",
            currentWorn
                .serial()); // preserve exact instance serial (lo/hi), not its inventory row id
        definition.put(
            "DyePartColors",
            palettes.getOrDefault(currentWorn.instance(), java.util.Map.of()).entrySet().stream()
                .map(entry -> java.util.Map.of("Key", entry.getKey(), "Value", entry.getValue()))
                .toList());
        entries.set(currentWorn.slot(), java.util.Map.of("Item", definition));
      }
    } else {
      vals.put(
          "VisibleAvatar",
          org.jfzr.feature.WearPreferences.avatar(ctx.database(), currentWardrobe.character));
    }
    return RolePartialNativeCodec.encode(op, vals);
  }

  @SuppressWarnings("unchecked")
  private static byte[] withWardrobeSceneFields(
      org.jfzr.game.GameContext ctx,
      java.util.Map<String, Wardrobe> known,
      int op,
      byte[] original) {
    var decoded =
        op == 7641
            ? RoleScenePlayerNativeCodec.decode(original)
            : RoleOtherPlayerNativeCodec.decode(original);
    var vals = new java.util.HashMap<>(decoded.values());
    var player = (java.util.Map<String, Object>) vals.get("Player");
    var localWardrobe = known.get((String) player.get("ActorId"));
    if (localWardrobe == null) {
      return original;
    }

    var all =
        new java.util.ArrayList<>(
            (List<java.util.Map<String, Object>>) vals.get("MinimumEquipRenderInfos"));
    var palettes =
        org.jfzr.feature.AvatarDyes.palettes(
            ctx.database(),
            localWardrobe.items.stream().map(org.jfzr.feature.Phase3Gear.Worn::instance).toList());
    for (var localWorn : localWardrobe.items) {
      var lookup = new java.util.HashMap<String, Object>();
      lookup.put("ItemId", localWorn.id());
      lookup.put("OptionId", "");
      lookup.put("EnhanceLevel", localWorn.enhance());
      lookup.put("Durability", localWorn.durability());
      lookup.put("IsVisible", localWorn.visible() ? 1 : 0);
      lookup.put("IsBroken", localWorn.durability() <= 0 ? 1 : 0);
      lookup.put("GradeId", localWorn.grade());
      lookup.put("GivenName", "");
      lookup.put("PetInfoId", localWorn.pet());
      lookup.put("PetExp", 0);
      var channels = palettes.getOrDefault(localWorn.instance(), java.util.Map.of());
      var colors = wardrobeColors(ctx, channels);
      lookup.put("ChannelColors", colors);
      all.add(
          java.util.Map.of(
              "Key",
              java.util.Map.of("Tab", localWorn.tab(), "Slot", localWorn.slot()),
              "Value",
              lookup));
    }
    vals.put("MinimumEquipRenderInfos", all);
    return op == 7641
        ? RoleScenePlayerNativeCodec.encode(vals)
        : RoleOtherPlayerNativeCodec.encode(vals);
  }

  private static java.util.List<java.util.Map<String, Float>> wardrobeColors(
      org.jfzr.game.GameContext ctx, java.util.Map<Integer, Integer> channels) {
    var colors = new java.util.ArrayList<java.util.Map<String, Float>>();
    var catalog = org.jfzr.feature.SoloGuildProgress.catalog(ctx.database());
    int max = channels.keySet().stream().mapToInt(Integer::intValue).max().orElse(-1);
    for (int channel = 0; channel <= max; channel++) {
      var rgba = catalog.colors.get(channels.getOrDefault(channel, 0));
      if (rgba == null) {
        throw new IllegalStateException("Missing dye color");
      }
      colors.add(
          java.util.Map.of("R", rgba.get(0), "G", rgba.get(1), "B", rgba.get(2), "A", rgba.get(3)));
    }
    return colors;
  }

  public static record Ident(
      String account,
      String name,
      String classCode,
      int seq,
      int frameUid,
      long deleteRemainingSec) {
    public Ident(String text, String inputText, String localText, int number, int inputNumber) {
      this(text, inputText, localText, number, inputNumber, 0L);
    }
  }
}
