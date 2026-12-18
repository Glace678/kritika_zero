// 【模块职责】只读回应现有团本列表查询，不合成成员、队伍或成功状态。
// 【上游入口与下游输出】P12 路由在初始化数据库写通道前调用，保持原版布局与旧回执。
// 【线程模型与不变量】无可变状态、无 DAO；不存在权威数据时不声称列表为空。
// 【安全修改指南（供人类与轻量 AI 阅读）】不得将当前不可用回执视作权威空态。
package org.jfzr.feature;

import java.util.Map;
import java.util.function.Consumer;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;

final class P12RaidQueries {
  private static final int RAID_LIST = 0xA177;

  private P12RaidQueries() {}

  static boolean supports(int opcode) {
    return opcode == RAID_LIST;
  }

  static void respond(P12BinaryWireCodec.RouteSchema schema, Consumer<Packet> sink) {
    if (sink != null) {
      // Keep the existing IsSuccess=false envelope byte-for-byte. It is not an empty roster claim.
      sink.accept(P12BinaryWireCodec.encodeReply(schema, Map.of("IsSuccess", false)));
    }
  }
}
