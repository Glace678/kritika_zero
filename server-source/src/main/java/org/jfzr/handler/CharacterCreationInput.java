// 【模块职责】解释创角输入：可显示的名字、性别与外观，以及诊断显示。
// 【上游入口与下游输出】CharacterLifecycle 传入创角表单，返回校验结果或按既有协议拒绝。
// 【线程模型与不变量】不保留会话数据；名字按 Unicode 码点而非 UTF-16 长度计数。
// 【安全修改指南】改动字符规则时要核对国际化姓名和现有二至十六码点边界。
package org.jfzr.handler;

import java.util.Arrays;
import org.jfzr.feature.AppearanceWireCheck;
import org.jfzr.protocol.CreateReplyBuilder;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PlayerManagement;
import org.jfzr.session.Session;
import org.jfzr.util.Hex;
import static org.jfzr.handler.GameHandler.log;

final class CharacterCreationInput {
  private static final int MIN_NAME_CODE_POINTS = 2;
  private static final int MAX_NAME_CODE_POINTS = 16;

  private CharacterCreationInput() {}

  static boolean validName(String name) {
    if (name == null) {
      return false;
    }
    int count = 0;
    for (int offset = 0; offset < name.length();) {
      int cp = name.codePointAt(offset);
      if (++count > MAX_NAME_CODE_POINTS || !allowedInName(cp)) {
        return false;
      }
      offset += Character.charCount(cp);
    }
    return count >= MIN_NAME_CODE_POINTS;
  }

  private static boolean allowedInName(int codePoint) {
    return codePoint == '_' || codePoint == '-' || Character.isLetter(codePoint)
        || Character.getType(codePoint) == Character.DECIMAL_DIGIT_NUMBER;
  }

  static String sanitizeForLog(String value) {
    if (value == null) {
      return null;
    }
    StringBuilder escaped = null;
    for (int offset = 0; offset < value.length();) {
      int cp = value.codePointAt(offset);
      if (Character.isISOControl(cp) || Character.getType(cp) == Character.FORMAT) {
        if (escaped == null) {
          escaped = new StringBuilder(value.length());
          escaped.append(value, 0, offset);
        }
        escaped.append(String.format("\\u%04X", cp));
      } else if (escaped != null) {
        escaped.appendCodePoint(cp);
      }
      offset += Character.charCount(cp);
    }
    return escaped == null ? value : escaped.toString();
  }

  static boolean acceptAppearance(
      GameHandler game,
      Session clientSession,
      String loginName,
      String requestedName,
      int playerGender,
      PlayerManagement.Customizing customizing) {
    if (!AppearanceWireCheck.isValidCreateGender(playerGender)) {
      log.warn(
          "[Game]   创建被拒：非法性别 账号='{}' 角色名='{}' playerGender={}",
          loginName,
          requestedName,
          playerGender);
      game.ctx.sendPacket(clientSession, new Packet(1230, CreateReplyBuilder.buildNg(6)));
      return false;
    }
    if (!AppearanceWireCheck.isValidCreateCustomizing(customizing)) {
      if (customizing == null) {
        log.warn(
            "[Game]   创建被拒：自定义外观解析失败 账号='{}' 角色名='{}'",
            loginName,
            requestedName);
      } else {
        int partCount = customizing.parts() == null ? -1 : customizing.parts().size();
        log.warn(
            "[Game]   创建被拒：非法自定义外观值域 账号='{}' 角色名='{}' parts={} skinIndex={}",
            new Object[] {loginName, requestedName, partCount, customizing.skinIndex()});
      }
      game.ctx.sendPacket(clientSession, new Packet(1230, CreateReplyBuilder.buildNg(6)));
      return false;
    }
    return true;
  }

  static void logRequest(
      String loginName,
      String requestedName,
      int classType,
      String classCode,
      int playerGender,
      byte[] creationBytes,
      int[] appearance,
      int[] appearanceColors) {
    String genderLabel = switch (playerGender) {
      case 1 -> "男";
      case 2 -> "女";
      default -> "?";
    };
    log.info(
        "[Game] ★CreatePlayer 账号='{}' 角色名='{}' ClassType={} ({}) 性别={} bodyLen={} body={}",
        new Object[] {
          loginName,
          sanitizeForLog(requestedName),
          classType,
          classCode,
          genderLabel,
          creationBytes.length,
          Hex.toHex(creationBytes, 0, Math.min(creationBytes.length, 96))
        });
    if (appearance != null) {
      log.info("[Game]   \u5916\u89c2\u90e8\u4ef6 hash={}", Arrays.toString(appearance));
    }

    if (appearanceColors != null) {
      log.info("[Game]   \u914d\u8272(c1,c2)={}", Arrays.toString(appearanceColors));
    }
  }

}
