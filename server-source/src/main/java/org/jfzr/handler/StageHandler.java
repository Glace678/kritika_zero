// 【模块职责】定义服务器各网络阶段的事件回调协议。
// 【上游入口与下游输出】连接层交付连接建立、接收数据及阶段消息，具体处理器实现。
// 【线程模型与不变量】回调遵循所在连接事件循环的排序；阶段业务不可混用。
// 【安全修改指南（供人类与轻量 AI 阅读）】新增回调须复编全部实现并做合法阶段流转回归。
package org.jfzr.handler;

import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public interface StageHandler {
  Stage stage();

  default void onConnect(Session clientSession) {}

  default void onRawData(Session clientSession, byte[] payload, int onRawDataIndex) {}

  default void onPacket(Session clientSession, Packet packet) {}

  default void onDisconnect(Session clientSession) {}
}
