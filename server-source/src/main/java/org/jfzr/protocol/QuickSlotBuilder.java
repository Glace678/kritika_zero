/*
 * 【模块职责】组装技能和物品快捷槽的原生表示。
 * 【上游入口与下游输出】SkillActions、SkillResetSync 复用编码，区分 SKILL 和 ITEM。
 * 【线程模型与不变量】只编码当前绑定；不能把清空快捷槽视作卸装或删除包内物品。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改槽类型后跑 p4_feature_completion_e2e.py 的快捷槽和重登。
 */
package org.jfzr.protocol;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

public final class QuickSlotBuilder {
  private static final int TAG_ENTRY = 1418910766;
  public static final String TYPE_SKILL = "SKILL";
  public static final String TYPE_ITEM = "ITEM";
  private static final int OFF_SLOT = 0;
  private static final int OFF_TAG = 4;
  private static final int TAIL_LEN = 2;

  private QuickSlotBuilder() {}

  public static byte[] build(int buildIndex, String buildKey, String inputBuildKey) {
    if (buildIndex >= 1 && buildKey != null && !buildKey.isEmpty()) {
      String text = inputBuildKey == null ? "" : inputBuildKey;
      ByteArrayOutputStream payloadStream = new ByteArrayOutputStream(40 + text.length() * 2);

      try {
        writeU32(payloadStream, buildIndex);
        writeU32(payloadStream, 1418910766);
        writeWStr(payloadStream, buildKey);
        writeWStr(payloadStream, text);

        for (int index = 0; index < 2; index++) {
          payloadStream.write(0);
        }
      } catch (IOException ioException) {
        return null;
      }

      return payloadStream.toByteArray();
    } else {
      return null;
    }
  }

  private static void writeWStr(ByteArrayOutputStream payloadStream, String writeWStrKey)
      throws IOException {
    String text = writeWStrKey + "\u0000";
    payloadStream.write(text.length() & 0xFF);
    payloadStream.write(text.length() >>> 8 & 0xFF);
    payloadStream.writeBytes(text.getBytes(StandardCharsets.UTF_16LE));
  }

  private static void writeU32(ByteArrayOutputStream payloadStream, int offset) throws IOException {
    payloadStream.write(offset & 0xFF);
    payloadStream.write(offset >>> 8 & 0xFF);
    payloadStream.write(offset >>> 16 & 0xFF);
    payloadStream.write(offset >>> 24 & 0xFF);
  }
}
