// 【模块职责】映射装备槽位并校验已声明的索引范围。
// 【上游入口与下游输出】角色列表和装备视图输入槽号，取得已公布的槽位语义。
// 【线程模型与不变量】只读固定定义，不把越界值映射为有效槽。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改前对照已有装备物品及显示顺序。
// Declared equipment slots and index validation.
package org.jfzr.protocol;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

final class RoleEquipmentSlots {
  private static final Logger log = LoggerFactory.getLogger(RoleListBuilder.class);
  private RoleEquipmentSlots() {}

  static byte[] retargetEquipPayload(
      byte[] inputPayload, int retargetEquipPayloadIndex, float amount) {
    if (inputPayload == null) {
      return null;
    } else if (inputPayload.length < retargetEquipPayloadIndex + 260) {
      return null;
    } else {
      float floatLe = RoleTextFields.readFloatLE(inputPayload, retargetEquipPayloadIndex + 48);
      float currentFloatLe = RoleTextFields.readFloatLE(inputPayload, retargetEquipPayloadIndex + 250);
      if (floatLe == 50.0F && currentFloatLe == 50.0F) {
        int u16Le = RoleTextFields.readU16LE(inputPayload, retargetEquipPayloadIndex + 255);
        RoleTextFields.writeFloatLE(inputPayload, retargetEquipPayloadIndex + 48, amount);
        RoleTextFields.writeFloatLE(inputPayload, retargetEquipPayloadIndex + 250, amount);
        int currentU16Le = RoleTextFields.readU16LE(inputPayload, retargetEquipPayloadIndex + 255);
        if (u16Le != currentU16Le) {
          log.error("[0x4BE3] 写入破坏了字符串长度前缀（{} -> {}），回滚", u16Le, currentU16Le);
          RoleTextFields.writeFloatLE(inputPayload, retargetEquipPayloadIndex + 48, 50.0F);
          RoleTextFields.writeFloatLE(inputPayload, retargetEquipPayloadIndex + 250, 50.0F);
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

  static byte[] patchSetEquipment(
      byte[] inputPayload, String patchSetEquipmentKey, int patchSetEquipmentIndex) {
    return patchSetEquipment(inputPayload, patchSetEquipmentKey, patchSetEquipmentIndex, false);
  }

  static byte[] patchSetEquipment(
      byte[] inputPayload,
      String patchSetEquipmentKey,
      int patchSetEquipmentIndex,
      boolean enabled) {
    return patchSetEquipment(
        inputPayload, patchSetEquipmentKey, patchSetEquipmentIndex, enabled, null);
  }

  static byte[] patchSetEquipment(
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
    payloadStream.writeBytes(RoleTextFields.wstr(text));
    RoleTextFields.writeU32LE(payloadStream, patchSetEquipmentIndex);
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
      RoleTextFields.writeU16LE(toByteArray, number8 + 2, numbers[0]);
      RoleTextFields.writeU16LE(toByteArray, number8 + 4, numbers[1]);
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

  static int setEquipmentPayloadOffset(byte[] inputPayload) {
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

  static byte[] clearEquipSlotAsEmptyWString(byte[] inputPayload, int number) {
    if (inputPayload == null || inputPayload.length < number + 56) {
      return null;
    } else if (RoleTextFields.readU32(inputPayload, number) != -829493343) {
      log.error("[0x4BE3] payload \u9996 tag \u975e EquipInfo/assoc\uff0c\u62d2\u7edd\u6539\u5199");
      return null;
    } else if (RoleTextFields.readU32(inputPayload, number + 8) != -1281723469) {
      log.error(
          "[0x4BE3] \u69fd 0 \u5757\u7ed3\u6784\u975e\u9884\u671f\uff0c\u62d2\u7edd\u6539\u5199");
      return null;
    } else {
      int currentNumber = -1;

      for (int index = number + 20; index + 4 <= inputPayload.length; index++) {
        if (RoleTextFields.readU32(inputPayload, index) == -829490061) {
          currentNumber = index;
          break;
        }
      }

      if (currentNumber < 0) {
        log.error("[0x4BE3] \u672a\u627e\u5230 Status \u6807\u7b7e\uff0c\u62d2\u7edd\u6539\u5199");
        return null;
      } else {
        byte[] copyOfRange = Arrays.copyOfRange(inputPayload, 0, number + 20);
        RoleTextFields.writeU16LE(copyOfRange, number + 18, 30247);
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

  static int findEquipmentClassOffset(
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
}
