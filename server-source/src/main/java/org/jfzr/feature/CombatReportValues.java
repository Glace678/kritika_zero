// 【模块职责】读取普通战斗回报中已有的计数、文本与单精度坐标。
// 【上游入口与下游输出】战斗回报分派及地面状态处理器读取同一消息中的现有字段。
// 【线程模型与不变量】纯辅助读取，不持有会话与怪物，不提交或更改玩家生命。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改时核对空文本、合法中文和坐标浮点读取，保持既有包消费顺序。

package org.jfzr.feature;

import java.nio.charset.StandardCharsets;
import org.jfzr.protocol.PacketReader;

final class CombatReportValues {
  private CombatReportValues() {}

  static int readTrailingCount(byte[] body) {
    if (body == null || body.length < 8) {
      return 0;
    }
    PacketReader r = new PacketReader(body);
    r.u32();
    return (int) Math.min(Integer.MAX_VALUE, r.u32());
  }

  static String readWstr(PacketReader r) {
    String value = readWstrStrict(r);
    return value == null ? "" : value;
  }

  static String readWstrStrict(PacketReader r) {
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
    byte[] raw = r.bytes(units * 2);
    int len = raw.length >= 2 && raw[raw.length - 1] == 0 && raw[raw.length - 2] == 0
        ? raw.length - 2 : raw.length;
    return new String(raw, 0, len, StandardCharsets.UTF_16LE);
  }

  static float readF32(PacketReader r) {
    if (r == null || r.remaining() < 4) {
      return Float.NaN;
    }
    return Float.intBitsToFloat((int) r.u32());
  }
}
