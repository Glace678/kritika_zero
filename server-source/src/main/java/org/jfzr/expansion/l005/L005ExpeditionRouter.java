// 【模块职责】提供 L005 远征只读查询（0x7C2A / 0xD84B）的统一委派入口。
// 【上游入口与下游输出】次日挂载于 P4ReadOnlyQueries / GameHandler 委托点，转发至 L005ExpeditionQueryHandler。
// 【线程模型与不变量】无状态纯转发；只接管 0x7C2A 与 0xD84B，其他 opcode 恒返回 false 不干扰主路由。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更接管集合时同步更新 docs/expansion_wiring/L005_wiring.md 并运行 L005ExpeditionQueryAndPushTest。
package org.jfzr.expansion.l005;

import java.util.function.Consumer;
import org.jfzr.data.Database;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;

public final class L005ExpeditionRouter {
  private L005ExpeditionRouter() {}

  public static boolean supports(int opcode) {
    return opcode == L005ExpeditionQueryHandler.OP_CLEAR_INFO_REQ
        || opcode == L005ExpeditionQueryHandler.OP_TOP_RANK_LIST_REQ;
  }

  public static boolean tryHandle(GameContext context, Session session, Packet packet) {
    if (context == null || session == null || packet == null || !supports(packet.opcode())) {
      return false;
    }
    if (session.characterId() <= 0L) {
      return true;
    }
    Packet response =
        L005ExpeditionQueryHandler.handle(context.database(), session.characterId(), packet);
    context.sendPacket(session, response);
    return true;
  }

  public static boolean tryHandle(
      Database database, long characterId, Packet packet, Consumer<Packet> sender) {
    if (database == null || packet == null || sender == null || !supports(packet.opcode())) {
      return false;
    }
    if (characterId <= 0L) {
      return true;
    }
    Packet response = L005ExpeditionQueryHandler.handle(database, characterId, packet);
    sender.accept(response);
    return true;
  }
}
