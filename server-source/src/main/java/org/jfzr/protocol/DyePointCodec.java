/*
 * 【模块职责】读取染色点商品请求并编码业务结果。
 * 【上游入口与下游输出】DyePointService 提供实际结果；请求 0xE036，回执 0x2C29。
 * 【线程模型与不变量】不扣点、不调色；结果字段只反映调用方确认的业务决定。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更应与 DyePointService 的已知请求对照，再跑外观购买回归。
 */
package org.jfzr.protocol;

import java.util.List;
import java.util.Map;

public final class DyePointCodec {
  public static final int REQUEST = 57398;
  public static final int RESULT = 11305;

  private DyePointCodec() {}

  public static long product(byte[] payload) {
    if (payload.length != 4 && payload.length != 7) {
      throw new IllegalArgumentException("Invalid dye purchase request length");
    } else {
      long identifier = new PacketReader(payload).u32();
      if (identifier == 0L) {
        throw new IllegalArgumentException("Missing dye product");
      } else {
        return identifier;
      }
    }
  }

  public static Packet result(boolean enabled) {
    return new Packet(11305, new PacketWriter().u32(enabled ? 0L : 1L).toByteArray());
  }

  public static Packet changed(String changedKey, int changedIndex, Integer number) {
    if (changedIndex < 0) {
      throw new IllegalArgumentException("Negative dye balance");
    } else {
      return new Packet(
          44858,
          MiscProtocolCodec.encode(
              44858,
              Map.of(
                  "AccountId",
                  changedKey,
                  "ChangeInfos",
                  List.of(
                      Map.of(
                          "Key",
                          "DYE_POINT",
                          "Value",
                          Map.<String, String>of(
                              "NewValue",
                              Integer.toString(changedIndex),
                              "OldValue",
                              Integer.toString(number == null ? changedIndex : number)))))));
    }
  }
}
