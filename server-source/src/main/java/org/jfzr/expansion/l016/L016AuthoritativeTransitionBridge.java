// 【模块职责】封装进扇区、切区、权威传送/复活与会话断线的一站式联动桥接，保证 L016 穿墙门禁、权威坐标门控与主干 VillagePositionStream 锚点严格一致。
// 【上游入口与下游输出】供 StageSectorRouter / 复活传送 / GameHandler.onDisconnect 单行调用，同步驱动 L016MovementAndLocationGate、L016AuthoritativePositionGate 与 VillagePositionStream。
// 【线程模型与不变量】无额外可变全局状态，所有异常在桥接边界隔离，绝不向 Netty EventLoop 抛出未捕获异常。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整联动入口签名后同步更新 docs/expansion_wiring/L016_wiring.md 并复跑 L016WallclipGatekeeperTest 与 L016LootPickupGuardTest。

package org.jfzr.expansion.l016;

import java.util.Objects;
import org.jfzr.net.aoi.VillagePositionStream;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Unified transition bridge coordinating authoritative spawn/warp anchors and session/run cleanup
 * across {@link L016MovementAndLocationGate}, {@link L016AuthoritativePositionGate}, and {@link
 * VillagePositionStream}.
 */
public final class L016AuthoritativeTransitionBridge {
  private static final Logger log =
      LoggerFactory.getLogger(L016AuthoritativeTransitionBridge.class);

  private static final L016AuthoritativeTransitionBridge SHARED =
      new L016AuthoritativeTransitionBridge(null, L016AuthoritativePositionGate.shared());

  private final L016MovementAndLocationGate explicitMovementGate;
  private final L016AuthoritativePositionGate positionGate;

  public L016AuthoritativeTransitionBridge(
      L016MovementAndLocationGate movementGate, L016AuthoritativePositionGate positionGate) {
    this.explicitMovementGate = movementGate;
    this.positionGate = Objects.requireNonNull(positionGate, "positionGate");
  }

  public static L016AuthoritativeTransitionBridge shared() {
    return SHARED;
  }

  private L016MovementAndLocationGate movementGate() {
    return explicitMovementGate != null
        ? explicitMovementGate
        : L016MovementAndLocationGate.defaultGate();
  }

  public void onSectorTransition(
      Session session, String stageId, String sectorId, float[] spawnPos) {
    onSectorTransition(session, null, stageId, sectorId, spawnPos, System.currentTimeMillis());
  }

  public void onSectorTransition(
      Session session,
      VillagePositionStream stream,
      String stageId,
      String sectorId,
      float[] spawnPos,
      long nowMs) {
    syncAllAnchors("onSectorTransition", session, stream, stageId, sectorId, spawnPos, nowMs);
  }

  public void onAuthoritativeWarp(
      Session session, String stageId, String sectorId, float[] warpPos) {
    onAuthoritativeWarp(session, null, stageId, sectorId, warpPos, System.currentTimeMillis());
  }

  public void onAuthoritativeWarp(
      Session session,
      VillagePositionStream stream,
      String stageId,
      String sectorId,
      float[] warpPos,
      long nowMs) {
    syncAllAnchors("onAuthoritativeWarp", session, stream, stageId, sectorId, warpPos, nowMs);
  }

  public void onSessionDisconnect(Session session) {
    onSessionDisconnect(session, null);
  }

  public void onSessionDisconnect(Session session, String completedRunKey) {
    try {
      movementGate().clearSession(session);
    } catch (RuntimeException failure) {
      log.warn("[l016] onSessionDisconnect movementGate error: {}", failure.getMessage());
    }
    try {
      positionGate.clearSession(session);
    } catch (RuntimeException failure) {
      log.warn("[l016] onSessionDisconnect positionGate error: {}", failure.getMessage());
    }
    if (completedRunKey != null && !completedRunKey.isBlank()) {
      onRunEnded(completedRunKey);
    }
  }

  public void onRunEnded(String runKey) {
    if (runKey == null || runKey.isBlank()) {
      return;
    }
    try {
      movementGate().clearRun(runKey);
    } catch (RuntimeException failure) {
      log.warn("[l016] onRunEnded error: {}", failure.getMessage());
    }
  }

  private void syncAllAnchors(
      String op,
      Session session,
      VillagePositionStream stream,
      String stageId,
      String sectorId,
      float[] pos,
      long nowMs) {
    if (session == null || pos == null) {
      return;
    }
    try {
      movementGate().syncAuthorizedAnchor(session, stageId, sectorId, pos, nowMs);
    } catch (RuntimeException failure) {
      log.warn("[l016] {} movementGate sync error: {}", op, failure.getMessage());
    }
    try {
      positionGate.resetAuthoritativePosition(session, stream, pos, nowMs);
    } catch (RuntimeException failure) {
      log.warn("[l016] {} positionGate sync error: {}", op, failure.getMessage());
    }
  }
}
