package org.jfzr.game;

import java.util.List;
import java.util.Map;
import org.jfzr.protocol.NativeStructuredCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;

public final class MailInboxSync {
  private MailInboxSync() {}

  public static boolean onPacket(GameContext gameContext, Session clientSession, Packet packet) {
    if (packet.opcode() != 61776) {
      return false;
    } else if (packet.bodyLength() != 0 && packet.bodyLength() != 3) {
      throw new IllegalArgumentException("Invalid MailList request");
    } else {
      gameContext.sendPacket(
          clientSession,
          new Packet(
              38355, NativeStructuredCodec.encode(38355, Map.of("Result", 0L, "List", List.of()))));
      return true;
    }
  }
}
