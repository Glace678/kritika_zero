package org.jfzr.handler;

import org.jfzr.session.Session;

public final class L109_ac002_pos_bypass_dispatch {
  public void handleDirectChatCommand(Session session, String rawCommand) {
    if (session == null || rawCommand == null || rawCommand.isBlank()) {
      return;
    }
    if (rawCommand.trim().startsWith("/gm")) {
      org.jfzr.admin.LiveGmOperator.dispatchInGameGmCommand(session, rawCommand);
    }
  }
}
