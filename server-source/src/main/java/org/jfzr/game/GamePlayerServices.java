// 【模块职责】接入角色攻略、房间邀请及回归活动观察。
// 【上游入口与下游输出】GameContext 提供角色与房间服务给已分派的玩法入口。
// 【线程模型与不变量】沿用原服务实例和每角色状态，不创建全局玩家缓存。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改时保留功能开关、邀请归属及关闭顺序。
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
