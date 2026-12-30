// 【模块职责】读取普通战斗回报中已有的计数、文本与单精度坐标。
// 【上游入口与下游输出】战斗回报分派及地面状态处理器读取同一消息中的现有字段。
// 【线程模型与不变量】纯辅助读取，不持有会话与怪物，不提交或更改玩家生命。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改时核对空文本、合法中文和坐标浮点读取，保持既有包消费顺序。

package org.jfzr.feature;

import java.nio.charset.StandardCharsets;
import org.jfzr.protocol.PacketReader;

public final class CombatReportValues {
  private CombatReportValues() {}

  public static int readTrailingCount(byte[] body) {
    if (body == null || body.length < 8) {
      return 0;
    }
    PacketReader r = new PacketReader(body);
    r.u32();
    return (int) Math.min(Integer.MAX_VALUE, r.u32());
  }

  public static String readWstr(PacketReader r) {
    if (r == null || r.remaining() < 2) {
      return "";
    }
    int units = r.u16();
    if (units <= 0 || units * 2 > r.remaining()) {
      return "";
    }
    byte[] raw = r.bytes(units * 2);
    return decodeUtf16LeTrimmed(raw);
  }

  public static String readWstrStrict(PacketReader r) {
    if (r == null || r.remaining() < 2) {
      return null;
    }
    int units = r.u16();
    if (units == 0) {
      return "";
    }
    if (units * 2 > r.remaining()) {
      return null;
    }
    return decodeUtf16LeTrimmed(r.bytes(units * 2));
  }

  public static float readF32(PacketReader r) {
    if (r == null || r.remaining() < 4) {
      return Float.NaN;
    }
    return Float.intBitsToFloat((int) r.u32());
  }

  public static float readFiniteF32(PacketReader r) {
    float value = readF32(r);
    if (!Float.isFinite(value)) {
      return Float.NaN;
    }
    return value;
  }

  public static boolean isFiniteVec3(float[] v) {
    return v != null
        && v.length >= 3
        && Float.isFinite(v[0])
        && Float.isFinite(v[1])
        && Float.isFinite(v[2]);
  }

  private static String decodeUtf16LeTrimmed(byte[] raw) {
    int len = raw.length;
    if (len >= 2 && raw[len - 1] == 0 && raw[len - 2] == 0) {
      len -= 2;
    }
    return new String(raw, 0, len, StandardCharsets.UTF_16LE);
  }
}
