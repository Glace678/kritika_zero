// 【模块职责】组织角色姿态、职业外观与属性展示帧。
// 【上游入口与下游输出】角色业务帧构造器传入已读取角色数据，返回展示字段。
// 【线程模型与不变量】只使用本次角色快照，不改变状态或装备。
// 【安全修改指南（供人类与轻量 AI 阅读）】核对外观槽位、姿态和原有字段顺序。
// Pose, class presentation and stat display fields.
package org.jfzr.protocol;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

final class RoleAppearanceFrames {
  private static final Logger log = LoggerFactory.getLogger(RoleListBuilder.class);
  private RoleAppearanceFrames() {}

  private static final byte[] THIEF_PARTS =
      new byte[] {
        98, 83, 48, 17, 5, 0, 72, 0, 69, 0, 65, 0, 68, 0, 0, 0, 0, 3, -1, 99, 83, 48, 17, 6, 0, 85,
        0, 80, 0, 80, 0, 69, 0, 82, 0, 0, 0, 0, 4, 0, 100, 83, 48, 17, 6, 0, 76, 0, 79, 0, 87, 0,
        69, 0, 82, 0, 0, 0, 0, 9, 0, 101, 83, 48, 17, 5, 0, 72, 0, 65, 0, 78, 0, 68, 0, 0, 0, 0, 9,
        7, 102, 83, 48, 17, 5, 0, 70, 0, 79, 0, 79, 0, 84, 0, 0, 0, 0, 4, 9, 103, 83, 48, 17, 5, 0,
        70, 0, 65, 0, 67, 0, 69, 0, 0, 0, 0, -1, -1, 104, 83, 48, 17, 4, 0, 69, 0, 89, 0, 69, 0, 0,
        0, 0, 8, -1
      };

  static byte[] patchCreatePlayer(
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
      Object[] arguments = RoleTextFields.readWstr(clone, 8);
      int number = 8 + (Integer) arguments[1];
      Object[] currentArguments = RoleTextFields.readWstr(clone, number);
      boolean enabled =
          ((String) arguments[0]).length()
                  == (patchCreatePlayerKey == null ? 0 : patchCreatePlayerKey.length())
              && ((String) currentArguments[0]).length()
                  == (inputPatchCreatePlayerKey == null ? 0 : inputPatchCreatePlayerKey.length());
      if (enabled) {
        RoleTextFields.writeWstrInPlace(
            clone, 8, patchCreatePlayerKey == null ? (String) arguments[0] : patchCreatePlayerKey);
        RoleTextFields.writeWstrInPlace(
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
            RoleTextFields.wstr(patchCreatePlayerKey == null ? (String) arguments[0] : patchCreatePlayerKey));
        payloadStream.writeBytes(
            RoleTextFields.wstr(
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

  static byte[] patchCreatePlayerForClass(
      byte[] inputPayload,
      int patchCreatePlayerForClassIndex,
      String patchCreatePlayerForClassKey,
      String inputPatchCreatePlayerForClassKey,
      int inputPatchCreatePlayerForClassIndex,
      byte[] localPayload) {
    if (inputPayload == null || inputPayload.length < 330 || patchCreatePlayerForClassKey == null) {
      return inputPayload;
    }
    Object[] arguments = RoleTextFields.readWstr(inputPayload, 8);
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
          RoleTextFields.replaceAllWStrings(currentPatchCreatePlayer, text, patchCreatePlayerForClassKey);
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
          RoleTextFields.indexOf(currentPatchCreatePlayer, currentPayload, currentCreatePlayerPosOffset);
      if (currentIndexOf > 0 && currentIndexOf - 10 >= 0) {
        int u32 = RoleTextFields.readU32(currentPatchCreatePlayer, currentIndexOf - 10);
        Object[] currentArguments = RoleTextFields.readWstr(currentPatchCreatePlayer, currentIndexOf - 2);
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
              RoleTextFields.replaceAllWStrings(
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
      int localIndexOf = RoleTextFields.indexOf(currentPatchCreatePlayer, buffer, 8);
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

  static byte[] patchCreatePlayerPosition(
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

  static int createPlayerPosOffset(byte[] inputPayload) {
    if (inputPayload != null && inputPayload.length >= 12) {
      Object[] arguments = RoleTextFields.readWstr(inputPayload, 8);
      if (arguments == null) {
        return -1;
      } else {
        int number = 8 + (Integer) arguments[1];
        Object[] currentArguments = RoleTextFields.readWstr(inputPayload, number);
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

  static byte[] patchAppleItemUid(byte[] inputPayload, int[] numbers) {
    if (inputPayload != null && numbers != null && numbers.length >= 3) {
      byte[] currentPayload = Arrays.copyOf(inputPayload, inputPayload.length);

      for (byte flag = 0; flag + 12 <= currentPayload.length; flag += 2) {
        int number = currentPayload[flag] & 255 | (currentPayload[flag + 1] & 255) << 8;
        if (number == 24720) {
          RoleTextFields.writeU16LE(currentPayload, flag + 4, numbers[0]);
          RoleTextFields.writeU16LE(currentPayload, flag + 6, numbers[1]);
          return currentPayload;
        }
      }

      return null;
    } else {
      return null;
    }
  }

  static byte[] patchStatusFloat(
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
    int u32 = RoleTextFields.readU32(currentPayload, flag + 4);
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
        RoleTextFields.writeU32LE(currentPayload, number3, Float.floatToIntBits(amount));
        return true;
      }

      index = number3 + 4;
    }
    return false;
  }
}
