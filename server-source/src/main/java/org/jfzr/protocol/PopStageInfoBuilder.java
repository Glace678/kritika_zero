/*
 * 【模块职责】组装弹出副本列表和可进入关卡结果的历史原生布局。
 * 【上游入口与下游输出】独立构建器含 rawPayload 与 LZ4 字面量编码；当前未见生产调用。
 * 【线程模型与不变量】只根据传入条目组包，不授予许可证，也不把可用列表当获准开局。
 * 【安全修改指南（供人类与轻量 AI 阅读）】重新接线需核对 ServerFrameCatalog 的真实帧并跑进关回归。
 */
package org.jfzr.protocol;

import java.io.ByteArrayOutputStream;
import java.util.List;

public final class PopStageInfoBuilder {
  private static final int TAG_COMPRESSED_SET_POP_STAGE_INFOS = 53112;
  private static final int TAG_COMPRESSED_DATA = 34637;
  private static final int CONTAINER_ASSOCIATIVE = 52878;
  private static final int CONTAINER_ARRAY = 14652;
  private static final int ALGO_LZ4 = 1;

  private PopStageInfoBuilder() {}

  public static byte[] buildSetPopStageInfos(List<String> entries) {
    byte[] currentRawPayload = rawPayload(entries);
    byte[] currentLz4LiteralOnly = lz4LiteralOnly(currentRawPayload);
    PacketWriter packetWriter = new PacketWriter();
    packetWriter.u16(53112);
    packetWriter.u16(52878);
    packetWriter.u32(1L);
    packetWriter.u16(34637);
    packetWriter.u16(14652);
    packetWriter.u32((long) currentRawPayload.length);
    packetWriter.u8(1);
    packetWriter.bytes(currentLz4LiteralOnly);
    return packetWriter.toByteArray();
  }

  public static byte[] buildAvailableStartStageResult(List<String> entries) {
    PacketWriter packetWriter = new PacketWriter();
    packetWriter.fieldTag("AvailableStartStageResult");
    packetWriter.u16(14652);
    List currentEntries = entries == null ? List.of() : entries;
    packetWriter.u32((long) currentEntries.size());

    for (String text : (java.lang.Iterable<String>) (java.lang.Iterable<?>) (currentEntries)) {
      if (text != null && !text.isBlank()) {
        packetWriter.bytes(RoleListBuilder.wstr(text));
      }
    }

    return packetWriter.toByteArray();
  }

  public static byte[] rawPayload(List<String> entries) {
    ByteArrayOutputStream payloadStream = new ByteArrayOutputStream();
    PacketWriter packetWriter =
        new PacketWriter().u32(entries == null ? 0L : (long) entries.size());
    payloadStream.writeBytes(packetWriter.toByteArray());
    if (entries != null) {
      for (String text : entries) {
        if (text != null && !text.isBlank()) {
          payloadStream.writeBytes(RoleListBuilder.wstr(text));
        }
      }
    }

    return payloadStream.toByteArray();
  }

  public static byte[] lz4LiteralOnly(byte[] payload) {
    int number = payload == null ? 0 : payload.length;
    ByteArrayOutputStream payloadStream = new ByteArrayOutputStream(number + 16);
    int currentNumber = Math.min(15, number) << 4;
    payloadStream.write(currentNumber);
    int localNumber = number - Math.min(15, number);
    int number2 = 0;

    while (localNumber > 0 && number2++ < 1024) {
      int number3 = Math.min(255, localNumber);
      payloadStream.write(number3);
      localNumber -= number3;
    }

    if (number > 0) {
      payloadStream.writeBytes(payload);
    }

    return payloadStream.toByteArray();
  }
}
