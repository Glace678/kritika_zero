// 【模块职责】只读安全邻域过滤器，阻断 SpatialAoiGrid.Scenes.candidates 的全服 Stage.GAME 回退。
// 【上游入口与下游输出】L015AppearanceBroadcastCoordinator_PR1028 调用；仅返回同城镇同分线 3x3 邻域内活跃会话。
// 【线程模型与不变量】不修改会话或网格归属；严格要求操作者与邻居均已落位村庄且通道活跃。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整过滤条件后跑 L015AppearanceAoiBroadcastTest 的跨场景与无坐标用例。

package org.jfzr.expansion.l015;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Objects;
import org.jfzr.net.aoi.SpatialAoiGrid;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.session.Stage;

public final class L015SafeAoiNeighborFilter {
  private L015SafeAoiNeighborFilter() {}

  public static List<Session> findNeighbors(
      SpatialAoiGrid.Scenes aoiScenes, Session actor, SessionManager manager) {
    if (aoiScenes == null || manager == null || !isEligibleActor(actor)) {
      return List.of();
    }

    Collection<Session> candidates = aoiScenes.candidates(actor, manager);
    if (candidates == null || candidates.isEmpty()) {
      return List.of();
    }

    List<Session> filtered = new ArrayList<>(candidates.size());
    for (Session peer : candidates) {
      if (isMatchingNeighbor(actor, peer, manager)) {
        filtered.add(peer);
      }
    }
    return List.copyOf(filtered);
  }

  private static boolean isEligibleActor(Session actor) {
    if (actor == null || !actor.villageEntry() || actor.stage() != Stage.GAME) {
      return false;
    }
    if (actor.characterId() <= 0) {
      return false;
    }
    String stage = actor.currentStage();
    if (stage == null || stage.isBlank()) {
      return false;
    }
    return hasValidPosition(actor.scenePosition());
  }

  private static boolean isMatchingNeighbor(
      Session actor, Session peer, SessionManager manager) {
    if (peer == null || peer == actor) {
      return false;
    }
    if (peer.channel() == null || !peer.channel().isActive()) {
      return false;
    }
    if (manager.get(peer.id()) != peer) {
      return false;
    }
    if (peer.stage() != Stage.GAME || !peer.villageEntry() || peer.characterId() <= 0) {
      return false;
    }
    if (!hasValidPosition(peer.scenePosition())) {
      return false;
    }
    return Objects.equals(peer.currentStage(), actor.currentStage())
        && Objects.equals(peer.combatSector(), actor.combatSector());
  }

  private static boolean hasValidPosition(float[] position) {
    return position != null
        && position.length >= 3
        && Float.isFinite(position[0])
        && Float.isFinite(position[2]);
  }
}
