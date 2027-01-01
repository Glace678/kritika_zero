// 【模块职责】只读安全邻域过滤器，提供就绪/撤销守卫、3D 有限坐标校验、距离优先有界扇出与城镇/副本双模式匹配。
// 【上游入口与下游输出】L015AppearanceBroadcastCoordinator_PR1028 调用；城镇走 3x3 空间网格，副本/组队走同图同分线精确筛选。
// 【线程模型与不变量】不修改会话或网格归属；严禁未就绪、已撤销、非有限坐标或跨模式/空分线会话泄漏。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整过滤条件后跑 L015AppearanceAoiBroadcastTest 与 L015SafeAoiNeighborFilterTest。

package org.jfzr.expansion.l015;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import org.jfzr.net.aoi.SpatialAoiGrid;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.session.Stage;

public final class L015SafeAoiNeighborFilter {
  public static final int DEFAULT_MAX_FANOUT = 64;

  private record Candidate(Session session, double distanceSquared) {}

  private L015SafeAoiNeighborFilter() {}

  public static List<Session> findNeighbors(
      SpatialAoiGrid.Scenes aoiScenes, Session actor, SessionManager manager) {
    return findNeighbors(aoiScenes, actor, manager, DEFAULT_MAX_FANOUT);
  }

  public static List<Session> findNeighbors(
      SpatialAoiGrid.Scenes aoiScenes, Session actor, SessionManager manager, int maxFanout) {
    if (manager == null || maxFanout <= 0 || actor == null) {
      return List.of();
    }
    float[] actorPos = actor.scenePosition();
    if (!isEligibleActor(actor, actorPos)) {
      return List.of();
    }

    Collection<Session> candidates = collectCandidates(aoiScenes, actor, manager);
    if (candidates == null || candidates.isEmpty()) {
      return List.of();
    }

    List<Candidate> matched = new ArrayList<>(candidates.size());
    for (Session peer : candidates) {
      float[] peerPos = peer == null ? null : peer.scenePosition();
      if (isMatchingNeighbor(actor, peer, manager, peerPos)) {
        matched.add(new Candidate(peer, squaredDistance(actorPos, peerPos)));
      }
    }
    return selectWithinLimit(matched, maxFanout);
  }

  private static Collection<Session> collectCandidates(
      SpatialAoiGrid.Scenes aoiScenes, Session actor, SessionManager manager) {
    if (actor.villageEntry()) {
      if (aoiScenes == null) {
        return List.of();
      }
      return aoiScenes.candidates(actor, manager);
    }
    return manager.byStage(Stage.GAME);
  }

  private static List<Session> selectWithinLimit(List<Candidate> matched, int maxFanout) {
    if (matched.isEmpty()) {
      return List.of();
    }
    if (matched.size() > maxFanout) {
      matched.sort(Comparator.comparingDouble(Candidate::distanceSquared));
    }
    int limit = Math.min(matched.size(), maxFanout);
    List<Session> result = new ArrayList<>(limit);
    for (int i = 0; i < limit; i++) {
      result.add(matched.get(i).session());
    }
    return List.copyOf(result);
  }

  private static boolean isEligibleActor(Session actor, float[] actorPos) {
    if (actor.stage() != Stage.GAME || actor.characterId() <= 0) {
      return false;
    }
    if (!actor.identityFrameSent() || actor.isRevoked()) {
      return false;
    }
    if (isBlank(actor.currentStage())) {
      return false;
    }
    if (!actor.villageEntry() && isBlank(actor.combatSector())) {
      return false;
    }
    return hasValidPosition(actorPos);
  }

  private static boolean isMatchingNeighbor(
      Session actor, Session peer, SessionManager manager, float[] peerPos) {
    if (peer == null || peer == actor) {
      return false;
    }
    if (peer.channel() == null || !peer.channel().isActive()) {
      return false;
    }
    if (manager.get(peer.id()) != peer) {
      return false;
    }
    if (peer.stage() != Stage.GAME || peer.characterId() <= 0) {
      return false;
    }
    if (!peer.identityFrameSent() || peer.isRevoked()) {
      return false;
    }
    if (peer.villageEntry() != actor.villageEntry()) {
      return false;
    }
    if (!hasValidPosition(peerPos)) {
      return false;
    }
    return Objects.equals(peer.currentStage(), actor.currentStage())
        && Objects.equals(peer.combatSector(), actor.combatSector());
  }

  private static boolean hasValidPosition(float[] position) {
    return position != null
        && position.length >= 3
        && Float.isFinite(position[0])
        && Float.isFinite(position[1])
        && Float.isFinite(position[2]);
  }

  private static double squaredDistance(float[] a, float[] b) {
    double dx = (double) b[0] - a[0];
    double dy = (double) b[1] - a[1];
    double dz = (double) b[2] - a[2];
    return dx * dx + dy * dy + dz * dz;
  }

  private static boolean isBlank(String value) {
    return value == null || value.isBlank();
  }
}
