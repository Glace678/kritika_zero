// 【模块职责】红队实弹验证 L061_WarpGateClearAndProximityGuard 对未清场踩门、全图远程踩门、跳过踩门直切扇区及合法切区/缺坐标降级的裁决行为。
// 【上游入口与下游输出】直接驱动 L061_WarpGateClearAndProximityGuard、StageGraph 与 StageWaveRuntime.Passage，输出命令行断言结果。
// 【线程模型与不变量】单线程隔离构造会话与不可变关卡图，不触碰生产数据库或存量文件，每组用例结束后清理会话快照。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更 L061_WarpGateClearAndProximityGuard 或 L061_WarpGateProximityGuard 后必须运行本类核对全部断言。
package org.jfzr.redteam.fuzz;

import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import org.jfzr.redteam.guards.L061_WarpGateClearAndProximityGuard;
import org.jfzr.redteam.guards.L061_WarpGateClearAndProximityGuard.Decision;
import org.jfzr.redteam.guards.L061_WarpGateClearAndProximityGuard.RejectReason;
import org.jfzr.redteam.guards.L061_WarpGateProximityGuard;
import org.jfzr.session.Session;
import org.jfzr.world.stage.StageGraph;
import org.jfzr.world.stage.StageWaveRuntime.Passage;
import org.jfzr.world.stage.WaveDependencies;

public final class L061_WarpGateClearAndProximityFuzzTest {
  private static final String STAGE_ID = "Stage_L061_Test";
  private static final String SECTOR_ID = "Sector01";
  private static final String GATE_MAIN = "WarpGate_East";
  private static final String GATE_ALT = "WarpGate_North";
  private static final String GATE_NO_COORDS = "WarpGate_NoCoords";
  private static final double GATE_X = 500.0;
  private static final double GATE_Z = 400.0;
  private static final double GATE_RADIUS = 10.0;
  private static final double EFFECTIVE_TOLERANCE =
      GATE_RADIUS + L061_WarpGateProximityGuard.CLIENT_SYNC_LAG_MARGIN;

  private L061_WarpGateClearAndProximityFuzzTest() {}

  public static void main(String[] args) {
    StageGraph stageGraph = buildTestStageGraph();
    verifyUnclearedStepInBlocked(stageGraph);
    verifyRemoteFullMapStepInAndInvalidCoordsBlocked(stageGraph);
    verifySkipStepInAndRemoteSectorChangeBlocked(stageGraph);
    verifyLegitClearNearTransferAndMissingGateDegradation(stageGraph);
    System.out.println("ALL L061_WarpGateClearAndProximityFuzzTest CHECKS PASSED");
  }

  private static void verifyUnclearedStepInBlocked(StageGraph stageGraph) {
    Session session = newSession("l061-uncleared", 101, (float) GATE_X, 0f, (float) GATE_Z);
    long now = 10_000L;
    try {
      for (Passage passage : Passage.values()) {
        if (passage == Passage.READY) {
          continue;
        }
        Decision stepIn =
            L061_WarpGateClearAndProximityGuard.evaluateStepIn(
                session, stageGraph, STAGE_ID, SECTOR_ID, GATE_MAIN, true, passage, now);
        check(!stepIn.allowed(), "未清场状态 " + passage + " 踩门必须被拦截");
        check(
            stepIn.reason() == RejectReason.SECTOR_NOT_CLEARED,
            "未清场踩门拒收原因应为 SECTOR_NOT_CLEARED，实际=" + stepIn.reason());
        check(
            !L061_WarpGateClearAndProximityGuard.hasMatchingStepIn(
                session, STAGE_ID, SECTOR_ID, GATE_MAIN),
            "未清场踩门被拒后不得写入踩门前置快照");
        now += 1_000L;
      }
      Decision changeSector =
          L061_WarpGateClearAndProximityGuard.evaluateSectorChange(
              session, stageGraph, STAGE_ID, SECTOR_ID, GATE_MAIN, Passage.LIVING_ACTORS, now);
      check(!changeSector.allowed(), "未清场切区必须被拦截");
      check(
          changeSector.reason() == RejectReason.SECTOR_NOT_CLEARED,
          "未清场切区拒收原因应为 SECTOR_NOT_CLEARED");
    } finally {
      L061_WarpGateClearAndProximityGuard.clearSessionState(session);
    }
    System.out.println("  [OK] Case 1: 未清场踩门与切区全状态 100% 拦截且无脏快照");
  }

  private static void verifyRemoteFullMapStepInAndInvalidCoordsBlocked(StageGraph stageGraph) {
    Session session = newSession("l061-remote-stepin", 202, 0f, 0f, 0f);
    long now = 20_000L;
    try {
      Decision originRemote =
          L061_WarpGateClearAndProximityGuard.evaluateStepIn(
              session, stageGraph, STAGE_ID, SECTOR_ID, GATE_MAIN, true, Passage.READY, now);
      check(!originRemote.allowed(), "远距全图远程踩门必须被拦截");
      check(
          originRemote.reason() == RejectReason.OUT_OF_GATE_PROXIMITY,
          "远距踩门拒收原因应为 OUT_OF_GATE_PROXIMITY，实际=" + originRemote.reason());

      Random random = new Random(20270101L);
      for (int i = 0; i < 200; i++) {
        double angle = random.nextDouble() * Math.PI * 2.0;
        double dist = EFFECTIVE_TOLERANCE + 0.5 + random.nextDouble() * 5_000.0;
        float px = (float) (GATE_X + Math.cos(angle) * dist);
        float pz = (float) (GATE_Z + Math.sin(angle) * dist);
        session.scenePosition(new float[] {px, 0f, pz});
        now += 1_000L;
        Decision decision =
            L061_WarpGateClearAndProximityGuard.evaluateStepIn(
                session, stageGraph, STAGE_ID, SECTOR_ID, GATE_MAIN, true, Passage.READY, now);
        check(!decision.allowed(), "随机远距踩门第 " + i + " 轮必须被拦截 (dist=" + dist + ")");
      }

      verifyInvalidPlayerCoordsRejected(session, stageGraph, now + 1_000L);
    } finally {
      L061_WarpGateClearAndProximityGuard.clearSessionState(session);
    }
    System.out.println("  [OK] Case 2: 远距全图踩门（200 轮随机 Fuzz）与非有限/越界玩家坐标 100% 拦截");
  }

  private static void verifyInvalidPlayerCoordsRejected(
      Session session, StageGraph stageGraph, long baseNow) {
    Session unpositioned = new Session("l061-unpositioned", null, null);
    unpositioned.characterId(299);
    unpositioned.currentStage(STAGE_ID);
    unpositioned.combatSector(SECTOR_ID);
    try {
      Decision nullPosNormal =
          L061_WarpGateClearAndProximityGuard.evaluateStepIn(
              unpositioned, stageGraph, STAGE_ID, SECTOR_ID, GATE_MAIN, true, Passage.READY, baseNow);
      check(
          !nullPosNormal.allowed()
              && nullPosNormal.reason() == RejectReason.INVALID_PLAYER_COORDINATES,
          "未初始化坐标的会话踩门必须直接拒绝");
      Decision nullPosMissingGate =
          L061_WarpGateClearAndProximityGuard.evaluateStepIn(
              unpositioned,
              stageGraph,
              STAGE_ID,
              SECTOR_ID,
              GATE_NO_COORDS,
              true,
              Passage.READY,
              baseNow + 1_000L);
      check(
          !nullPosMissingGate.allowed()
              && nullPosMissingGate.reason() == RejectReason.INVALID_PLAYER_COORDINATES,
          "即便门坐标缺失，未初始化坐标的会话踩门也必须直接拒绝");
    } finally {
      L061_WarpGateClearAndProximityGuard.clearSessionState(unpositioned);
    }

    float[][] invalidCoords =
        new float[][] {
          null,
          new float[] {1.0f},
          new float[] {Float.NaN, 0f, 0f},
          new float[] {0f, Float.POSITIVE_INFINITY, 0f},
          new float[] {0f, 0f, Float.NEGATIVE_INFINITY},
          new float[] {150_000f, 0f, 0f},
          new float[] {0f, 15_000f, 0f},
          new float[] {0f, 0f, -150_000f}
        };
    for (float[] coords : invalidCoords) {
      Decision normalGate =
          L061_WarpGateClearAndProximityGuard.evaluateProximity(
              coords, stageGraph, SECTOR_ID, GATE_MAIN);
      check(
          !normalGate.allowed() && normalGate.reason() == RejectReason.INVALID_PLAYER_COORDINATES,
          "非有限、空或越界玩家坐标必须直接拒绝");
      Decision missingGate =
          L061_WarpGateClearAndProximityGuard.evaluateProximity(
              coords, stageGraph, SECTOR_ID, GATE_NO_COORDS);
      check(
          !missingGate.allowed() && missingGate.reason() == RejectReason.INVALID_PLAYER_COORDINATES,
          "缺门坐标场景下非有限、空或越界玩家坐标也必须直接拒绝");
    }
  }

  private static void verifySkipStepInAndRemoteSectorChangeBlocked(StageGraph stageGraph) {
    Session session = newSession("l061-skip-stepin", 303, 0f, 0f, 0f);
    long now = 50_000L;
    try {
      Decision remoteSkip =
          L061_WarpGateClearAndProximityGuard.evaluateSectorChange(
              session, stageGraph, STAGE_ID, SECTOR_ID, GATE_MAIN, Passage.READY, now);
      check(!remoteSkip.allowed(), "跳过踩门直接远距 onChangeSector 必须被拦截");
      check(
          remoteSkip.reason() == RejectReason.MISSING_STEP_IN_PREREQUISITE,
          "跳过踩门拒收原因应为 MISSING_STEP_IN_PREREQUISITE");

      session.scenePosition(new float[] {(float) GATE_X, 0f, (float) GATE_Z});
      Decision nearSkip =
          L061_WarpGateClearAndProximityGuard.evaluateSectorChange(
              session, stageGraph, STAGE_ID, SECTOR_ID, GATE_MAIN, Passage.READY, now + 100L);
      check(
          !nearSkip.allowed() && nearSkip.reason() == RejectReason.MISSING_STEP_IN_PREREQUISITE,
          "近距但未先踩门直接 onChangeSector 必须被拦截");

      Decision stepInMain =
          L061_WarpGateClearAndProximityGuard.evaluateStepIn(
              session, stageGraph, STAGE_ID, SECTOR_ID, GATE_MAIN, true, Passage.READY, now + 1_000L);
      check(stepInMain.allowed(), "合法近距踩门应放行");

      Decision wrongGate =
          L061_WarpGateClearAndProximityGuard.evaluateSectorChange(
              session, stageGraph, STAGE_ID, SECTOR_ID, GATE_ALT, Passage.READY, now + 1_100L);
      check(
          !wrongGate.allowed() && wrongGate.reason() == RejectReason.MISSING_STEP_IN_PREREQUISITE,
          "踩门 A 后切门 B 必须被拦截");

      session.scenePosition(new float[] {(float) (GATE_X + 200.0), 0f, (float) GATE_Z});
      Decision teleportedAfterStepIn =
          L061_WarpGateClearAndProximityGuard.evaluateSectorChange(
              session, stageGraph, STAGE_ID, SECTOR_ID, GATE_MAIN, Passage.READY, now + 1_200L);
      check(
          !teleportedAfterStepIn.allowed()
              && teleportedAfterStepIn.reason() == RejectReason.OUT_OF_GATE_PROXIMITY,
          "踩门后瞬移远离再 onChangeSector 必须被拦截");

      Decision stepOut =
          L061_WarpGateClearAndProximityGuard.evaluateStepIn(
              session, stageGraph, STAGE_ID, SECTOR_ID, GATE_MAIN, false, Passage.READY, now + 2_000L);
      check(stepOut.allowed(), "合法离门事件应放行并清理前置快照");
      session.scenePosition(new float[] {(float) GATE_X, 0f, (float) GATE_Z});
      Decision afterStepOut =
          L061_WarpGateClearAndProximityGuard.evaluateSectorChange(
              session, stageGraph, STAGE_ID, SECTOR_ID, GATE_MAIN, Passage.READY, now + 2_100L);
      check(
          !afterStepOut.allowed()
              && afterStepOut.reason() == RejectReason.MISSING_STEP_IN_PREREQUISITE,
          "离门后未重新踩门不得通过 onChangeSector");
    } finally {
      L061_WarpGateClearAndProximityGuard.clearSessionState(session);
    }
    System.out.println("  [OK] Case 3: 跳过踩门、错门、踩门后远距瞬移及离门后切区 100% 拦截");
  }

  private static void verifyLegitClearNearTransferAndMissingGateDegradation(StageGraph stageGraph) {
    Random random = new Random(20270102L);
    long now = 90_000L;
    for (int i = 0; i < 100; i++) {
      Session session = newSession("l061-legit-" + i, 400 + i, 0f, 0f, 0f);
      try {
        double angle = random.nextDouble() * Math.PI * 2.0;
        double dist = random.nextDouble() * (EFFECTIVE_TOLERANCE - 0.05);
        float px = (float) (GATE_X + Math.cos(angle) * dist);
        float py = (float) (random.nextDouble() * 50.0);
        float pz = (float) (GATE_Z + Math.sin(angle) * dist);
        session.scenePosition(new float[] {px, py, pz});

        Decision stepIn =
            L061_WarpGateClearAndProximityGuard.evaluateStepIn(
                session, stageGraph, STAGE_ID, SECTOR_ID, GATE_MAIN, true, Passage.READY, now);
        check(
            stepIn.allowed() && stepIn.reason() == RejectReason.ALLOWED,
            "合法近距清场踩门第 " + i + " 轮必须放行");

        Decision duplicate =
            L061_WarpGateClearAndProximityGuard.evaluateStepIn(
                session, stageGraph, STAGE_ID, SECTOR_ID, GATE_MAIN, true, Passage.READY, now + 50L);
        check(
            !duplicate.allowed() && duplicate.reason() == RejectReason.STEP_IN_THROTTLED_OR_DUPLICATE,
            "重复踩门写库应被去重短路，且不影响已建立快照");

        Decision change =
            L061_WarpGateClearAndProximityGuard.evaluateSectorChange(
                session, stageGraph, STAGE_ID, SECTOR_ID, GATE_MAIN, Passage.READY, now + 100L);
        check(
            change.allowed() && change.reason() == RejectReason.ALLOWED,
            "合法近距清场切区第 " + i + " 轮必须放行");

        Decision replay =
            L061_WarpGateClearAndProximityGuard.evaluateSectorChange(
                session, stageGraph, STAGE_ID, SECTOR_ID, GATE_MAIN, Passage.READY, now + 200L);
        check(
            !replay.allowed() && replay.reason() == RejectReason.MISSING_STEP_IN_PREREQUISITE,
            "切区消费快照后不得重放");
        now += 1_000L;
      } finally {
        L061_WarpGateClearAndProximityGuard.clearSessionState(session);
      }
    }

    verifyMissingGateDegradation(stageGraph, now + 1_000L);
    System.out.println("  [OK] Case 4: 合法近距清场切区（100 轮）与缺失门坐标安全降级 100% 通过");
  }

  private static void verifyMissingGateDegradation(StageGraph stageGraph, long now) {
    Session missingGateSession = newSession("l061-missing-gate", 601, 1234f, 0f, 5678f);
    Session nullGraphSession = newSession("l061-null-graph", 602, 2345f, 0f, 6789f);
    try {
      Decision stepInMissing =
          L061_WarpGateClearAndProximityGuard.evaluateStepIn(
              missingGateSession,
              stageGraph,
              STAGE_ID,
              SECTOR_ID,
              GATE_NO_COORDS,
              true,
              Passage.READY,
              now);
      check(
          stepInMissing.allowed() && stepInMissing.degradedMissingGate(),
          "SDB 缺门坐标时合法玩家踩门应安全降级放行");
      Decision changeMissing =
          L061_WarpGateClearAndProximityGuard.evaluateSectorChange(
              missingGateSession,
              stageGraph,
              STAGE_ID,
              SECTOR_ID,
              GATE_NO_COORDS,
              Passage.READY,
              now + 100L);
      check(
          changeMissing.allowed() && changeMissing.degradedMissingGate(),
          "SDB 缺门坐标时已完成踩门的合法玩家切区应安全降级放行");

      Decision stepInNullGraph =
          L061_WarpGateClearAndProximityGuard.evaluateStepIn(
              nullGraphSession, null, STAGE_ID, SECTOR_ID, GATE_MAIN, true, Passage.READY, now);
      check(
          stepInNullGraph.allowed() && stepInNullGraph.degradedMissingGate(),
          "StageGraph 缺失时合法玩家踩门应安全降级放行");
      Decision changeNullGraph =
          L061_WarpGateClearAndProximityGuard.evaluateSectorChange(
              nullGraphSession,
              null,
              STAGE_ID,
              SECTOR_ID,
              GATE_MAIN,
              Passage.READY,
              now + 100L);
      check(
          changeNullGraph.allowed() && changeNullGraph.degradedMissingGate(),
          "StageGraph 缺失时已完成踩门的合法玩家切区应安全降级放行");
    } finally {
      L061_WarpGateClearAndProximityGuard.clearSessionState(missingGateSession);
      L061_WarpGateClearAndProximityGuard.clearSessionState(nullGraphSession);
    }
  }

  private static StageGraph buildTestStageGraph() {
    StageGraph.Gate mainGate =
        new StageGraph.Gate(
            GATE_MAIN,
            new StageGraph.Point(GATE_X, GATE_Z),
            new StageGraph.Vector(0.0, 0.0, 1.0),
            GATE_RADIUS);
    StageGraph.Gate altGate =
        new StageGraph.Gate(
            GATE_ALT,
            new StageGraph.Point(GATE_X, GATE_Z),
            new StageGraph.Vector(0.0, 0.0, 1.0),
            GATE_RADIUS);
    StageGraph.Gate noCoordsGate = new StageGraph.Gate(GATE_NO_COORDS, null, null, null);
    WaveDependencies emptyDeps =
        new WaveDependencies(List.of(), List.of(), Set.of(), Set.of(), Set.of());
    StageGraph.Sector sector =
        new StageGraph.Sector(
            SECTOR_ID,
            "Map01",
            false,
            0.0,
            null,
            Map.of(GATE_MAIN, mainGate, GATE_ALT, altGate, GATE_NO_COORDS, noCoordsGate),
            List.of(),
            Map.of(),
            emptyDeps);
    return new StageGraph(
        "test",
        STAGE_ID,
        "NORMAL",
        "DUNGEON",
        1,
        SECTOR_ID,
        0,
        0,
        0,
        0.0,
        0,
        Set.of(),
        Map.of(),
        Map.of(),
        Set.of("NORMAL"),
        Map.of(SECTOR_ID, sector),
        List.of());
  }

  private static Session newSession(String id, int charId, float x, float y, float z) {
    Session session = new Session(id, null, null);
    session.characterId(charId);
    session.villageEntry(false);
    session.currentStage(STAGE_ID);
    session.combatSector(SECTOR_ID);
    session.scenePosition(new float[] {x, y, z});
    return session;
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("L061 断言失败: " + message);
    }
  }
}
