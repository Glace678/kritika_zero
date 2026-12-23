// 【模块职责】构造装备及职业展示的业务视图。
// 【上游入口与下游输出】角色业务分派提交装备快照，输出分组的展示帧。
// 【线程模型与不变量】快照只读，装备穿脱事务不在此处处理。
// 【安全修改指南（供人类与轻量 AI 阅读）】对照不同装备槽位的字节序及列表长度。
// First-party equipment list and class-presentation views.
package org.jfzr.protocol;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

final class RoleEquipmentFrames {
  private static final Logger log = LoggerFactory.getLogger(RoleListBuilder.class);
  private RoleEquipmentFrames() {}

  static byte[] buildSetEquipment(
      String setEquipmentKey,
      int setEquipmentIndex,
      String inputSetEquipmentKey,
      byte[] inputPayload) {
    if (setEquipmentKey == null || inputSetEquipmentKey == null || inputPayload == null) {
      return null;
    } else if (!setEquipmentKey.isEmpty() && !inputSetEquipmentKey.isEmpty()) {
      ByteArrayOutputStream payloadStream = new ByteArrayOutputStream(400);

      try {
        payloadStream.write(RoleTextFields.writeWStr(setEquipmentKey));
        payloadStream.write(RoleTextFields.writeU32(setEquipmentIndex));
        payloadStream.write(RoleTextFields.writeWStr("INVALIDATE"));
        payloadStream.write(RoleTextFields.writeU32(-829493343));
        payloadStream.write(RoleTextFields.writeU32(1));
        payloadStream.write(RoleTextFields.writeU16(29619));
        payloadStream.write(RoleTextFields.writeU16(45978));
        payloadStream.write(RoleTextFields.writeU32(0));
        payloadStream.write(RoleTextFields.writeU16(54386));
        payloadStream.write(RoleTextFields.writeU16(30247));
        payloadStream.write(RoleTextFields.writeWStr(inputSetEquipmentKey));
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

  static String weaponTemplateForClass(String weaponTemplateForClassKey) {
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

  static byte[] extractEquipmentTail(byte[] inputPayload, int equipmentTailIndex) {
    if (inputPayload != null && equipmentTailIndex >= 0) {
      for (int index = equipmentTailIndex + 8; index + 4 <= inputPayload.length; index++) {
        if (RoleTextFields.readU32(inputPayload, index) == -829490061) {
          return Arrays.copyOfRange(inputPayload, index, inputPayload.length);
        }
      }

      return null;
    } else {
      return null;
    }
  }

  static byte[] buildClassEquipFrame(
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

  static byte[] buildClassEquipFrame(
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
    Object[] arguments = RoleTextFields.readWstr(inputPayload, 8);
    if (arguments == null) {
      return null;
    }
    int number = 8 + (Integer) arguments[1];
    int currentIndexOf =
        RoleTextFields.indexOf(inputPayload, "Default_Equip".getBytes(StandardCharsets.UTF_16LE), number);
    int currentNumber = currentIndexOf >= 0 ? currentIndexOf - 2 : -1;
    if (currentNumber < 0) {
      return null;
    }
    int localNumber = RoleEquipmentSlots.findEquipmentClassOffset(currentPayload, number, currentNumber);
    int number3 =
        localNumber
            + 2
            + (currentPayload[localNumber] & 255 | (currentPayload[localNumber + 1] & 255) << 8)
                * 2;
    ByteArrayOutputStream payloadStream = new ByteArrayOutputStream(currentPayload.length + 32);
    payloadStream.write(currentPayload, 0, 4);
    RoleTextFields.writeU32LE(payloadStream, classEquipFrameIndex);
    payloadStream.writeBytes(RoleTextFields.wstr(classEquipFrameKey));
    payloadStream.write(currentPayload, number, localNumber - number);
    payloadStream.writeBytes(RoleTextFields.wstr(inputClassEquipFrameKey));
    payloadStream.write(currentPayload, number3, currentNumber - number3);
    payloadStream.writeBytes(RoleTextFields.wstr(localClassEquipFrameKey));
    int number4 = currentNumber + 2;
    int number5 =
        currentPayload[currentNumber] & 255 | (currentPayload[currentNumber + 1] & 255) << 8;
    payloadStream.write(
        currentPayload, number4 + number5 * 2, currentPayload.length - (number4 + number5 * 2));
    return payloadStream.toByteArray();
  }
}
