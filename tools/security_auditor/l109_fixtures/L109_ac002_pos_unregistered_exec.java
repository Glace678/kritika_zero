package org.jfzr.handler;

import org.jfzr.gateway.UnifiedOpcodeDispatcher.Preparation;
import org.jfzr.gateway.UnifiedOpcodeDispatcher.Target;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;

public final class L109_ac002_pos_unregistered_exec {
  private void handlePacket(Session session, Packet packet, Target<Object> target) {
    if (target.preparation() == Preparation.UNREGISTERED) {
      recordUnregisteredOpcode(session, packet, target);
      return;
    }
    dispatchTarget(session, packet, target);
  }

  private void recordUnregisteredOpcode(Session session, Packet packet, Target<Object> target) {
    if (session == null || session.characterId() <= 0) {
      return;
    }
    target.action().run(this, session, packet);
  }

  void dispatchTarget(Session session, Packet packet, Target<Object> target) {
    if (session == null || session.isRevoked() || !isActiveAccountOwner(session)) {
      return;
    }
    if (session.gate() != null && session.gate().isOpen() && !target.allowDuringLoading()) {
      return;
    }
    target.action().run(this, session, packet);
  }

  private boolean isActiveAccountOwner(Session session) {
    return session != null;
  }
}
