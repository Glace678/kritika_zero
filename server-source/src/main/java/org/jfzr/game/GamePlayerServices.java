// First-party character guides, room invitations and optional returnee observations.
package org.jfzr.game;

import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.session.Session;

final class GamePlayerServices {
  final org.jfzr.feature.zenith.guides.CharacterBuildGuides guides;
  final org.jfzr.feature.room.RoomInviteLobbyService invites;
  private volatile ReturneeExitObserver returneeExits;

  GamePlayerServices(GameContext context) {
    guides = new org.jfzr.feature.zenith.guides.CharacterBuildGuides(context);
    invites = new org.jfzr.feature.room.RoomInviteLobbyService();
  }

  void beginReturneeTracking(ServerConfig config, Database database) {
    returneeExits = ReturneeExitObserver.create(config, database);
  }

  void observeReturneeLogin(Session session) {
    if (returneeExits != null) {
      returneeExits.accepted(session.id(), session.account());
    }
  }

  void observeReturneeSelection(Session session, long owner) {
    if (returneeExits != null) {
      returneeExits.selected(session.id(), owner);
    }
  }

  void observeReturneeExit(Session session) {
    if (returneeExits != null) {
      returneeExits.disconnected(session.id());
    }
  }

  void stopReturneeExitObservations() {
    if (returneeExits != null) {
      returneeExits.stopAccepting();
    }
  }

  void closeReturneeTracking() {
    if (returneeExits != null) {
      returneeExits.close();
    }
  }
}
