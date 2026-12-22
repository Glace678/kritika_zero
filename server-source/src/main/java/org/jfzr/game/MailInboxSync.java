// 【模块职责】响应公开收件箱列表请求。
// 【上游入口与下游输出】GameHandler 传入原生请求；向当前角色回复邮件列表。
// 【线程模型与不变量】仅处理对应操作和预期请求形状；本入口不负责附件领取。
// 【安全修改指南（供人类与轻量 AI 阅读）】改列表编码前核对空箱与已有邮件两例，勿在查询时发奖。

package org.jfzr.game;

import java.util.List;
import java.util.Map;
import org.jfzr.economy.MailService;
import org.jfzr.economy.MailSync;
import org.jfzr.protocol.NativeStructuredCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;

public final class MailInboxSync {
  private MailInboxSync() {}

  public static boolean onPacket(GameContext gameContext, Session clientSession, Packet packet) {
    if (packet.opcode() != 61776) {
      return false;
    }
    if (packet.bodyLength() != 0 && packet.bodyLength() != 3) {
      throw new IllegalArgumentException("Invalid MailList request");
    }
    if (clientSession == null || clientSession.characterId() <= 0) {
      gameContext.sendPacket(
          clientSession,
          new Packet(
              38355, NativeStructuredCodec.encode(38355, Map.of("Result", 0L, "List", List.of()))));
      return true;
    }
    try {
      var rows = new MailService(gameContext.database()).listDetailed(clientSession.characterId());
      gameContext.sendPacket(clientSession, new Packet(38355, MailSync.headersDetailed(rows)));
      return true;
    } catch (Exception failure) {
      throw new IllegalStateException("Non-SOLO mailbox listing failed", failure);
    }
  }
}
