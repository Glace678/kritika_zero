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

  public WorldStatusHandler(GameContext var1) {
    this.ctx = var1;
  }

  @Override
  public Stage stage() {
    return Stage.WORLD_STATUS;
  }

  @Override
  public void onConnect(Session var1) {
    log.info("[WorldStatus] \u5ba2\u6237\u7aef\u63a5\u5165 {} \u2014\u2014 \u7acb\u5373\u63a8\u9001\u4e16\u754c\u72b6\u6001", var1.remote());
    this.ctx.sendWorldStatus(var1);
  }

  @Override
  public void onRawData(Session var1, byte[] var2, int var3) {
    log.info("[WorldStatus] \u6536\u5230 {} \u5b57\u8282: {}", var3, Hex.toHex(var2, 0, Math.min(var3, 64)));
  }

  @Override
  public void onPacket(Session var1, Packet var2) {
    log.info("[WorldStatus] \u4e0a\u884c op=0x{} body={}", Integer.toHexString(var2.opcode()).toUpperCase(), Hex.toHex(var2.body()));
  }
}
