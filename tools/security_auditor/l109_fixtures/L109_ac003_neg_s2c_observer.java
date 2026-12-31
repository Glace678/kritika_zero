package org.jfzr.protocol;

import org.jfzr.game.GameContext;
import org.jfzr.session.Session;

public final class L109_ac003_neg_s2c_observer {
  public static void afterPacket(GameContext gameContext, Session clientSession, Packet packet) {
    if (clientSession.characterId() <= 0 || packet.body().length < 12) {
      return;
    }
    PacketReader packetReader = new PacketReader(packet.body());
    if (packetReader.u32() == Integer.toUnsignedLong(clientSession.playerSerial())) {
      clientSession.combatPlayerHp((double) packetReader.u64());
    }
  }
}
