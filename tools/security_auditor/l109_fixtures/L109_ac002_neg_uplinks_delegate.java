package org.jfzr.handler;

import org.jfzr.gateway.UnifiedOpcodeDispatcher;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;

public final class L109_ac002_neg_uplinks_delegate {
  static void register(UnifiedOpcodeDispatcher.Builder<GameHandler> index) {
    index.game("town.service", L109_ac002_neg_uplinks_delegate::handleTownRequest, 0x1234);
  }

  static void handleTownRequest(GameHandler game, Session session, Packet packet) {
    if (session == null || packet == null) {
      return;
    }
    int characterId = session.characterId();
    if (characterId <= 0) {
      return;
    }
  }
}
