package org.jfzr.handler;

import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;

public final class L109_ac002_neg_prechar_allowlist {
  private static final int OP_LOGON = 28971;
  private static final int OP_SWITCH_CHANNEL = 33002;
  private static final int OP_LIST_PLAYERS = 10001;

  public void onGatewayPacket(Session session, Packet packet) {
    if (session.isRevoked()) {
      return;
    }
    if (session.account().isEmpty() && packet.opcode() != OP_LOGON) {
      session.revoke();
      return;
    }
  }

  public void onGameSwitchPacket(Session session, Packet packet) {
    if (session.isRevoked()) {
      return;
    }
    if (session.account().isEmpty()) {
      if (packet.opcode() != OP_SWITCH_CHANNEL || !claimSwitch(session, packet.body())) {
        session.revoke();
        return;
      }
    }
  }

  static boolean isPreCharacterAllowed(int opcode) {
    return switch (opcode) {
      case OP_SWITCH_CHANNEL, OP_LIST_PLAYERS -> true;
      default -> false;
    };
  }

  private boolean claimSwitch(Session session, byte[] body) {
    return session != null && body != null;
  }
}
