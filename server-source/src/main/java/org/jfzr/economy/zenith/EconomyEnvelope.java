/* 【模块职责】在经济入口区分已校验的在线封包与无网络的本地调用。
 * 【上游入口与下游输出】点券、商城、交易服务传入 Session 与 Packet；只返回精确长度的业务体。
 * 【线程模型与不变量】无共享状态；在线请求必须通过原封装校验且已选角色，不做截断降级。
 * 【安全修改指南（供人类与轻量 AI 阅读）】长度要和原始字段表对账，更新 ZenithLedgerRegression 的尾字节及长度拒绝用例。
 */

package org.jfzr.economy.zenith;

import org.jfzr.protocol.NativeRequestEnvelope;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;

public final class EconomyEnvelope {
  private EconomyEnvelope() {}

  public static byte[] body(Session session, Packet packet, int min, int max) {
    if (session == null || session.characterId() <= 0 || packet == null || packet.body() == null) {
      return null;
    }
    if (session.channel() == null && packet.bodyLength() >= min && packet.bodyLength() <= max) {
      return packet.body();
    }
    if (session.account() == null || session.account().isBlank()) {
      return null;
    }
    try {
      return NativeRequestEnvelope.payload(packet, min, max);
    } catch (IllegalArgumentException invalid) {
      return null;
    }
  }
}
