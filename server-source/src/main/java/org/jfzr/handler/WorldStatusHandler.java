// 【模块职责】提供世界状态阶段的连接及消息处理。
// 【上游入口与下游输出】网络层分派相应阶段数据，处理器返回世界状态信息。
// 【线程模型与不变量】按连接事件循环顺序执行，状态查询不承担游戏事务。
// 【安全修改指南（供人类与轻量 AI 阅读）】只用隔离环境验证正常状态请求和连接结束。
package org.jfzr.handler;

import org.jfzr.game.GameContext;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;
import org.jfzr.util.Hex;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class WorldStatusHandler implements StageHandler.RawObserver {
  private static final Logger log = LoggerFactory.getLogger(WorldStatusHandler.class);
  private final GameContext ctx;

  public WorldStatusHandler(GameContext inputCtx) {
    this.ctx = inputCtx;
  }

  @Override
  public Stage stage() {
    return Stage.WORLD_STATUS;
  }

  @Override
  public void onConnect(Session clientSession) {
    log.info("[WorldStatus] 客户端接入 {} —— 立即推送世界状态", clientSession.remote());
    this.ctx.sendWorldStatus(clientSession);
  }

  @Override
  public void onRawData(Session clientSession, byte[] payload, int onRawDataIndex) {
    log.info(
        "[WorldStatus] \u6536\u5230 {} \u5b57\u8282: {}",
        onRawDataIndex,
        Hex.toHex(payload, 0, Math.min(onRawDataIndex, 64)));
  }

  @Override
  public void onPacket(Session clientSession, Packet packet) {
    log.info(
        "[WorldStatus] \u4e0a\u884c op=0x{} body={}",
        Integer.toHexString(packet.opcode()).toUpperCase(),
        Hex.toHex(packet.body()));
  }
}
