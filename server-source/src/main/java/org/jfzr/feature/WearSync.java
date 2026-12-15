// 【模块职责】将当前角色装备外观及可见性同步给会话。
// 【上游入口与下游输出】ActorEquipmentStatusSync、DyePointService 和装备操作调用，使用 RoleBusinessFrames。
// 【线程模型与不变量】校验登录账号和角色匹配，不为外观刷新写入持有关系。
// 【安全修改指南（供人类与轻量 AI 阅读）】改显示路径须复核染色、隐藏与换角色后不泄露旧数据。

package org.jfzr.feature;

import org.jfzr.game.GameContext;
import org.jfzr.protocol.*;
import org.jfzr.session.Session;

/** Publish the same typed selection frames as relog, never a fabricated BASIC-slot delta. */
public final class WearSync {
  private WearSync() {}

  public static boolean selected(GameContext gameContext, Session clientSession) {
    if (clientSession.characterId() <= 0 || clientSession.account() == null) {
      return false;
    }

    var ch = gameContext.characters().findById(clientSession.characterId());
    if (ch == null) {
      return false;
    }
    var owned = gameContext.characters().findByName(clientSession.account(), ch.name());
    return owned != null && owned.id() == ch.id();
  }

  public static void publish(GameContext gameContext, Session clientSession) {
    if (!selected(gameContext, clientSession)) {
      throw new IllegalArgumentException("No owned character");
    }

    var ch = gameContext.characters().findById(clientSession.characterId());
    var roles = new RoleBusinessFrames(gameContext);
    var snap = roles.snapshot(clientSession.account(), ch, clientSession.villageEntry());
    clientSession.equipmentSnapshot(snap.equipment());
    for (int op : new int[] {56648, 48117, 16326}) {
      gameContext.sendPacket(clientSession, roles.byOpcode(snap, op));
    }

    ActorEquipmentStatusSync.publish(gameContext, clientSession);
  }
}
