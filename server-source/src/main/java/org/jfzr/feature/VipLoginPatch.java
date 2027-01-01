// 【模块职责】在登录业务帧中投影当前会员层级与到期属性。
// 【上游入口与下游输出】LoginBusinessFrames 调用；读取 FeatureDb 会员状态，现有登录路径分开处理账户等级发放。
// 【线程模型与不变量】替换仅作用于可识别结构，补丁失败保留原正文。
// 【安全修改指南（供人类与轻量 AI 阅读）】改位宽或时区需验证原帧保持及实际账户状态，不补造购买。

package org.jfzr.feature;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.time.DateTimeException;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import org.jfzr.game.GameContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class VipLoginPatch {
  private static final Logger log = LoggerFactory.getLogger(VipLoginPatch.class);
  private static final int TAG = 378705198;
  private static final DateTimeFormatter ISO_SEC =
      DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss");

  private VipLoginPatch() {}

  public static String stepName(int stepNameIndex) {
    if (stepNameIndex <= 1) {
      return "BRONZE";
    }
    return switch (stepNameIndex) {
      case 2 -> "SILVER";
      case 3 -> "GOLD";
      case 4 -> "DIAMOND";
      case 5 -> "MASTER";
      default -> "BARON";
    };
  }

  public static byte[] apply(GameContext gameContext, String applyKey, byte[] payload) {
    if (payload == null || applyKey == null || applyKey.isEmpty()) {
      return payload;
    }
    try {
      long identifier = gameContext.accounts().findOrCreate(applyKey, "").id();
      FeatureDb featureDb = new FeatureDb(gameContext.database());
      DailyGrants.accountLevel(new FeatureService(featureDb), featureDb, identifier);
      FeatureDb.Vip currentVip = featureDb.vip(identifier);
      String[] vipRuleFor = featureDb.vipRuleFor(currentVip.point());
      String text = vipRuleFor[1];
      log.info(
          "[vip] \u79ef\u5206 {} \u2192 \u7b49\u7ea7 {}\uff08{}\u00b7{}\uff09",
          new Object[] {currentVip.point(), vipRuleFor[0], text, vipRuleFor[2]});
      String format = DailyGrants.now().format(ISO_SEC);
      String expire = boostExpire(featureDb, currentVip);
      byte[] currentPatch = patch(payload, currentVip.point(), 0L, text, format, expire);
      if (currentPatch == null) {
        return payload;
      }
      log.info(
          "[vip] \u2605\u767b\u5f55\u5e27 VipInfo"
              + " \u5df2\u6309\u5e93\u6539\u5199\uff1a\u79ef\u5206={}"
              + " \u6bb5\u4f4d={}\uff08{}B\u2192{}B\uff09",
          new Object[] {currentVip.point(), text, payload.length, currentPatch.length});
      return currentPatch;
    } catch (RuntimeException runtimeException) {
      log.warn(
          "[vip] VipInfo \u6539\u5199\u5931\u8d25\uff0c\u56de\u9000\u539f\u5e27: {}",
          runtimeException.getMessage());
      return payload;
    }
  }

  public static String boostExpire() {
    return DailyGrants.now().plusMonths(1).format(ISO_SEC);
  }

  static String boostExpire(FeatureDb featureDb, FeatureDb.Vip vip) {
    if (vip == null) {
      return boostExpire();
    }
    String rawExpire =
        featureDb != null ? featureDb.displayMembership(vip) : vip.membershipExpire();
    return resolveBoostExpire(rawExpire);
  }

  static String resolveBoostExpire(String membershipExpire) {
    if (membershipExpire == null || membershipExpire.isBlank()) {
      return boostExpire();
    }
    try {
      LocalDateTime parsed = FeaturePackets.parseExpire(membershipExpire);
      return parsed != null ? parsed.format(ISO_SEC) : boostExpire();
    } catch (DateTimeException invalidExpire) {
      log.warn("[vip] 会员到期时间格式无效，回退动态到期时间: {}", membershipExpire);
      return boostExpire();
    }
  }

  public static byte[] patch(
      byte[] payload, long patchId, long inputPatchId, String patchKey, String inputPatchKey) {
    return patch(payload, patchId, inputPatchId, patchKey, inputPatchKey, null);
  }

  public static byte[] patch(
      byte[] payload,
      long patchId,
      long inputPatchId,
      String patchKey,
      String inputPatchKey,
      String localPatchKey) {
    int currentIndexOfTag = indexOfTag(payload);
    if (currentIndexOfTag < 0) {
      return null;
    }
    int number = currentIndexOfTag + 4;
    if (number + 8 > payload.length) {
      return null;
    }
    number += 8;
    int currentSkipWstr = skipWstr(payload, number);
    int localSkipWstr = currentSkipWstr < 0 ? -1 : skipWstr(payload, currentSkipWstr);
    int skipWstr2 = localSkipWstr < 0 ? -1 : skipWstr(payload, localSkipWstr);
    if (skipWstr2 < 0) {
      return null;
    }
    String currentWstr = wstr(payload, number);
    String localWstr = wstr(payload, currentSkipWstr);
    if (currentWstr == null || localWstr == null) {
      return null;
    }
    ByteArrayOutputStream payloadStream = new ByteArrayOutputStream(payload.length + 8);
    payloadStream.write(payload, 0, currentIndexOfTag);
    writeU32(payloadStream, TAG);
    writeU32(payloadStream, patchId);
    writeU32(payloadStream, inputPatchId);
    writeWstr(payloadStream, localPatchKey != null ? localPatchKey : currentWstr);
    writeWstr(payloadStream, inputPatchKey != null ? inputPatchKey : localWstr);
    writeWstr(payloadStream, patchKey == null ? wstr(payload, localSkipWstr) : patchKey);
    writeTail(payloadStream, payload, skipWstr2);
    return payloadStream.toByteArray();
  }

  private static void writeTail(
      ByteArrayOutputStream payloadStream, byte[] payload, int skipWstr2) {
    if (FeatureConfig.VIP_TAIL_PROBE && skipWstr2 + 8 <= payload.length) {
      for (int index = 0; index < 8; index++) {
        payloadStream.write(0);
      }
      payloadStream.write(payload, skipWstr2 + 8, payload.length - skipWstr2 - 8);
      log.info(
          "[vip] \u5230\u671f\u65e5\u63a2\u9488\uff1aVipStep \u540e 8"
              + " \u5b57\u8282\u7f6e\u96f6\uff08\u539f\u503c {}\uff09",
          String.format(
              "%02x%02x%02x%02x%02x%02x%02x%02x",
              payload[skipWstr2],
              payload[skipWstr2 + 1],
              payload[skipWstr2 + 2],
              payload[skipWstr2 + 3],
              payload[skipWstr2 + 4],
              payload[skipWstr2 + 5],
              payload[skipWstr2 + 6],
              payload[skipWstr2 + 7]));
    } else {
      payloadStream.write(payload, skipWstr2, payload.length - skipWstr2);
    }
  }

  private static int indexOfTag(byte[] index) {
    for (int currentIndex = 0; currentIndex + 4 <= index.length; currentIndex++) {
      int number =
          index[currentIndex] & 255
              | (index[currentIndex + 1] & 255) << 8
              | (index[currentIndex + 2] & 255) << 16
              | (index[currentIndex + 3] & 255) << 24;
      if (number == 378705198) {
        return currentIndex;
      }
    }

    return -1;
  }

  private static int skipWstr(byte[] payload, int skipWstrIndex) {
    if (skipWstrIndex + 2 > payload.length) {
      return -1;
    } else {
      int number = payload[skipWstrIndex] & 255 | (payload[skipWstrIndex + 1] & 255) << 8;
      int currentNumber = skipWstrIndex + 2 + number * 2;
      return currentNumber <= payload.length ? currentNumber : -1;
    }
  }

  private static String wstr(byte[] payload, int wstrIndex) {
    if (wstrIndex + 2 > payload.length) {
      return null;
    } else {
      int number = payload[wstrIndex] & 255 | (payload[wstrIndex + 1] & 255) << 8;
      return wstrIndex + 2 + number * 2 > payload.length
          ? null
          : new String(payload, wstrIndex + 2, number * 2, StandardCharsets.UTF_16LE)
              .replace("\u0000", "");
    }
  }

  private static void writeWstr(ByteArrayOutputStream payloadStream, String writeWstrKey) {
    String text = writeWstrKey == null ? "" : writeWstrKey;
    writeU16(payloadStream, text.length() + 1);

    for (int index = 0; index < text.length(); index++) {
      writeU16(payloadStream, text.charAt(index));
    }

    writeU16(payloadStream, 0);
  }

  private static void writeU16(ByteArrayOutputStream payloadStream, int offset) {
    payloadStream.write(offset & 0xFF);
    payloadStream.write(offset >>> 8 & 0xFF);
  }

  private static void writeU32(ByteArrayOutputStream payloadStream, long writeU32Id) {
    payloadStream.write((int) (writeU32Id & 255L));
    payloadStream.write((int) (writeU32Id >>> 8 & 255L));
    payloadStream.write((int) (writeU32Id >>> 16 & 255L));
    payloadStream.write((int) (writeU32Id >>> 24 & 255L));
  }
}
