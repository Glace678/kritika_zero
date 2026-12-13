package org.jfzr.handler;

import org.jfzr.game.GameContext;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;
import org.jfzr.util.Hex;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class WorldStatusHandler implements StageHandler {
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
