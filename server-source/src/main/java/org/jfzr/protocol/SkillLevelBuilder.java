/*
 * 【模块职责】在已识别的旧技能等级包体中替换技能项。
 * 【上游入口与下游输出】独立构建器使用原标签和长度定位，未发现当前生产调用。
 * 【线程模型与不变量】未知或不完整的形状返回空结果，不能拿未知偏移写入包体或角色。
 * 【安全修改指南（供人类与轻量 AI 阅读）】重新接入前对照 ClassPromotionSync 的技能等级输出，再跑角色重登回归。
 */
package org.jfzr.protocol;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

public final class SkillLevelBuilder {
  private SkillLevelBuilder() {}

  public static byte[] build(byte[] payload, String buildKey, int buildIndex) {
    if (payload == null
        || payload.length < 80
        || buildKey == null
        || buildKey.isEmpty()
        || readU32(payload, 4) != 960277699
        || readU32(payload, 8) != 1) {
      return null;
    }
    byte flag = 16;
    int u16 = readU16(payload, flag);
    if (u16 < 2 || u16 > 60) {
      return null;
    }
    int number = flag + 2 + u16 * 2;
    if (number + 4 + 4 + 28 > payload.length) {
      return null;
    }
    int currentNumber = number + 4;
    int localNumber = payload.length - currentNumber;
    ByteArrayOutputStream payloadStream = new ByteArrayOutputStream(payload.length + 64);

    try {
      payloadStream.write(payload, 0, flag);
      String text = buildKey + "\u0000";
      byte[] currentPayload = text.getBytes(StandardCharsets.UTF_16LE);
      payloadStream.write(text.length() & 0xFF);
      payloadStream.write(text.length() >>> 8 & 0xFF);
      payloadStream.writeBytes(currentPayload);
      writeU32(payloadStream, Math.max(1, buildIndex));
      payloadStream.write(payload, currentNumber, localNumber);
    } catch (IOException ioException) {
      return null;
    }

    return payloadStream.toByteArray();
  }

  private static void writeU32(ByteArrayOutputStream payloadStream, int offset) throws IOException {
    payloadStream.write(offset & 0xFF);
    payloadStream.write(offset >>> 8 & 0xFF);
    payloadStream.write(offset >>> 16 & 0xFF);
    payloadStream.write(offset >>> 24 & 0xFF);
  }

  private static int readU16(byte[] payload, int offset) {
    return offset + 2 > payload.length
        ? 0
        : payload[offset] & 0xFF | (payload[offset + 1] & 0xFF) << 8;
  }

  private static int readU32(byte[] payload, int offset) {
    return offset + 4 > payload.length
        ? 0
        : payload[offset] & 0xFF
            | (payload[offset + 1] & 0xFF) << 8
            | (payload[offset + 2] & 0xFF) << 16
            | (payload[offset + 3] & 0xFF) << 24;
  }
}
