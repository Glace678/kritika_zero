package org.jfzr.game;

import java.util.List;
import java.util.Map;
import org.jfzr.protocol.NativeStructuredCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;

public final class MailInboxSync {
  private MailInboxSync() {
  }

  public static boolean onPacket(GameContext var0, Session var1, Packet var2) {
    if (var2.opcode() != 61776) {
      return false;
    } else if (var2.bodyLength() != 0 && var2.bodyLength() != 3) {
      throw new IllegalArgumentException("Invalid MailList request");
    } else {
      var0.sendPacket(var1, new Packet(38355, NativeStructuredCodec.encode(38355, Map.of("Result", 0L, "List", List.of()))));
      return true;
    }
  }
}
