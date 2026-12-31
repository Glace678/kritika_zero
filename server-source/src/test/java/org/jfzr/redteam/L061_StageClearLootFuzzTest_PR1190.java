// 【模块职责】验证 L061 传送门隔空切图拦截、0x75AA 高频写放大去重限流与正常贴门切图对照。
// 【上游入口与下游输出】独立运行 main 入口，针对 L061_WarpGateProximityGuard 执行对抗模糊测试。
// 【线程模型与不变量】单线程确定性随机种子与隔离 Session，不触碰真实数据库或线上连接。
// 【安全修改指南（供人类与轻量 AI 阅读）】新增对抗用例时保持正常贴门对照测试同步覆盖。
package org.jfzr.redteam;

import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import org.jfzr.redteam.guards.L061_WarpGateProximityGuard;
import org.jfzr.session.Session;
import org.jfzr.world.stage.StageGraph;
import org.jfzr.world.stage.WaveDependencies;

public final class L061_StageClearLootFuzzTest_PR1190 {
  private static final String STAGE_ID = "Ep01Stage01";
  private static final String SECTOR_ID = "Sector01";
  private static final String GATE_ID = "WarpGate01";
  private static final String GATE_ID_ALT = "WarpGate02";

  private L061_StageClearLootFuzzTest_PR1190() {}

  public static void main(String[] args) {
    testRemoteSectorSwitchBlocked();
    testLegitimateNearGateSwitchAllowed();
    testMissingGateCoordinateDegradesSafely();
    testUnclearSectorStepInFloodBlocked();
    testClearedSectorDuplicateAndToggleFloodThrottled();
    testNormalClearStepInAndSwitchFlow();
    testStageGraphCanUseWarpGateIntegration();
    System.out.println("L061_StageClearLootFuzzTest PASSED");
  }

  private static void testRemoteSectorSwitchBlocked() {
    float[] gatePos = new float[] {120.0f, 0.0f, 80.0f};
    double tolerance = L061_WarpGateProximityGuard.DEFAULT_PROXIMITY_TOLERANCE;

    // 玩家停留在扇区起点直接发起 0xD753 隔空切图
    float[] sectorOrigin = new float[] {0.0f, 0.0f, 0.0f};
    require(
        !L061_WarpGateProximityGuard.isWithinGateProximity(sectorOrigin, gatePos, tolerance),
        "origin player must be rejected for remote warp gate");

    // 边界外 0.05 单位必须拦截
    float[] justOutside = new float[] {(float) (120.0 + tolerance + 0.05), 0.0f, 80.0f};
    require(
        !L061_WarpGateProximityGuard.isWithinGateProximity(justOutside, gatePos, tolerance),
        "position just outside tolerance must be rejected");

    // 随机 200 组远距隔空坐标 100% 拦截
    Random rng = new Random(2026061L);
    for (int i = 0; i < 200; i++) {
      double angle = rng.nextDouble() * Math.PI * 2.0;
      double dist = tolerance + 0.5 + rng.nextDouble() * 300.0;
      float px = (float) (gatePos[0] + Math.cos(angle) * dist);
      float py = (rng.nextFloat() - 0.5f) * 10.0f;
      float pz = (float) (gatePos[2] + Math.sin(angle) * dist);
      require(
          !L061_WarpGateProximityGuard.isWithinGateProximity(
              new float[] {px, py, pz}, gatePos, tolerance),
          "random out-of-range coordinate #" + i + " must be rejected");
    }

    // 异常玩家坐标与非法容差必须 fail-closed
    require(
        !L061_WarpGateProximityGuard.isWithinGateProximity(null, gatePos, tolerance),
        "null playerPos must be rejected");
    require(
        !L061_WarpGateProximityGuard.isWithinGateProximity(
            new float[] {Float.NaN, 0.0f, 80.0f}, gatePos, tolerance),
        "NaN playerPos must be rejected");
    require(
        !L061_WarpGateProximityGuard.isWithinGateProximity(
            new float[] {120.0f, 0.0f, 80.0f}, gatePos, -1.0),
        "negative tolerance must be rejected");
  }

  private static void testLegitimateNearGateSwitchAllowed() {
    float[] gatePos3d = new float[] {120.0f, 0.0f, 80.0f};
    float[] gatePos2d = new float[] {120.0f, 80.0f};
    double tolerance = L061_WarpGateProximityGuard.DEFAULT_PROXIMITY_TOLERANCE;

    // 贴门中心点
    require(
        L061_WarpGateProximityGuard.isWithinGateProximity(
            new float[] {120.0f, 0.0f, 80.0f}, gatePos3d, tolerance),
        "exact gate center must be allowed");

    // 触发盒与客户端同步延迟范围内（含跳跃高度差）
    require(
        L061_WarpGateProximityGuard.isWithinGateProximity(
            new float[] {114.0f, 3.5f, 75.0f}, gatePos3d, tolerance),
        "near-gate player within trigger box + sync lag must be allowed");

    // 精确边界点
    require(
        L061_WarpGateProximityGuard.isWithinGateProximity(
            new float[] {(float) (120.0 + tolerance), 0.0f, 80.0f}, gatePos3d, tolerance),
        "exact boundary distance must be allowed");

    // 2D 门坐标与 3D 玩家坐标兼容
    require(
        L061_WarpGateProximityGuard.isWithinGateProximity(
            new float[] {117.0f, 1.2f, 83.0f}, gatePos2d, tolerance),
        "2D gatePos should match 3D playerPos on XZ plane");
    require(
        !L061_WarpGateProximityGuard.isWithinGateProximity(
            new float[] {0.0f, 0.0f, 0.0f}, gatePos2d, tolerance),
        "2D gatePos must still reject remote 3D playerPos");
  }

  private static void testMissingGateCoordinateDegradesSafely() {
    float[] playerPos = new float[] {10.0f, 0.0f, 20.0f};
    double tolerance = L061_WarpGateProximityGuard.DEFAULT_PROXIMITY_TOLERANCE;

    require(
        L061_WarpGateProximityGuard.isWithinGateProximity(playerPos, null, tolerance),
        "null gatePos must safely degrade to allow");
    require(
        L061_WarpGateProximityGuard.isWithinGateProximity(
            playerPos, new float[] {10.0f}, tolerance),
        "incomplete gatePos must safely degrade to allow");
    require(
        L061_WarpGateProximityGuard.isWithinGateProximity(
            playerPos, new float[] {Float.NaN, 0.0f, 20.0f}, tolerance),
        "non-finite gatePos must safely degrade to allow");
  }

  private static void testUnclearSectorStepInFloodBlocked() {
    Session attacker = new Session("l061-unclear-flood", null, null);
    try {
      int writes = 0;
      long baseMs = 10_000L;
      // 未清图时每秒连发 50 次 0x75AA（含 stepIn 反复翻转）
      for (int i = 0; i < 50; i++) {
        boolean stepIn = (i % 2) == 0;
        if (L061_WarpGateProximityGuard.shouldPersistStepIn(
            attacker, STAGE_ID, SECTOR_ID, GATE_ID, stepIn, false, baseMs + i * 20L)) {
          writes++;
        }
      }
      require(writes == 0, "un-cleared sector 50Hz 0x75AA flood must cause 0 DB writes, got " + writes);
    } finally {
      L061_WarpGateProximityGuard.clearSessionState(attacker);
    }
  }

  private static void testClearedSectorDuplicateAndToggleFloodThrottled() {
    Session attacker = new Session("l061-clear-flood", null, null);
    Session bystander = new Session("l061-bystander", null, null);
    try {
      long baseMs = 20_000L;
      // 1) 清图后重复发送相同 (stage, sector, gate, stepIn=true) 50 次，仅首包落库
      int dupWrites = 0;
      for (int i = 0; i < 50; i++) {
        if (L061_WarpGateProximityGuard.shouldPersistStepIn(
            attacker, STAGE_ID, SECTOR_ID, GATE_ID, true, true, baseMs + i * 100L)) {
          dupWrites++;
        }
      }
      require(dupWrites == 1, "identical 0x75AA spam must deduplicate to 1 write, got " + dupWrites);

      // 2) 清图后每秒 50 次反复踩门/离门翻转，必须被 500ms 限流拦截
      L061_WarpGateProximityGuard.clearSessionState(attacker);
      int toggleWrites = 0;
      for (int i = 0; i < 50; i++) {
        boolean stepIn = (i % 2) == 0;
        if (L061_WarpGateProximityGuard.shouldPersistStepIn(
            attacker, STAGE_ID, SECTOR_ID, GATE_ID, stepIn, true, baseMs + i * 20L)) {
          toggleWrites++;
        }
      }
      require(
          toggleWrites <= 2,
          "50Hz toggle flood over 1s must be throttled to <=2 writes, got " + toggleWrites);

      // 3) 时钟回拨不可绕过限流
      require(
          !L061_WarpGateProximityGuard.shouldPersistStepIn(
              attacker, STAGE_ID, SECTOR_ID, GATE_ID_ALT, false, true, baseMs - 1000L),
          "non-monotonic timestamp must not bypass throttle");

      // 4) 其他会话不受攻击者限流影响
      require(
          L061_WarpGateProximityGuard.shouldPersistStepIn(
              bystander, STAGE_ID, SECTOR_ID, GATE_ID, true, true, baseMs + 20L),
          "bystander session must be isolated from attacker throttle");
    } finally {
      L061_WarpGateProximityGuard.clearSessionState(attacker);
      L061_WarpGateProximityGuard.clearSessionState(bystander);
    }
  }

  private static void testNormalClearStepInAndSwitchFlow() {
    Session player = new Session("l061-normal-player", null, null);
    try {
      float[] gatePos = new float[] {50.0f, 0.0f, 30.0f};
      long t0 = 30_000L;
      // 玩家清图后走到门前踩门 -> 落库成功
      player.scenePosition(new float[] {48.5f, 0.0f, 31.2f});
      require(
          L061_WarpGateProximityGuard.shouldPersistStepIn(
              player, STAGE_ID, SECTOR_ID, GATE_ID, true, true, t0),
          "normal step-in after sector clear must persist");
      // 贴门校验通过，允许切图
      require(
          L061_WarpGateProximityGuard.isWithinGateProximity(
              player.scenePosition(),
              gatePos,
              L061_WarpGateProximityGuard.DEFAULT_PROXIMITY_TOLERANCE),
          "normal player standing at gate must pass proximity guard");
      // 超过限流间隔后离门并切换至另一扇门 -> 均正常落库
      require(
          L061_WarpGateProximityGuard.shouldPersistStepIn(
              player, STAGE_ID, SECTOR_ID, GATE_ID, false, true, t0 + 600L),
          "normal step-out after interval must persist");
      require(
          L061_WarpGateProximityGuard.shouldPersistStepIn(
              player, STAGE_ID, SECTOR_ID, GATE_ID_ALT, true, true, t0 + 1200L),
          "normal step-in on second gate after interval must persist");
    } finally {
      L061_WarpGateProximityGuard.clearSessionState(player);
    }
  }

  private static void testStageGraphCanUseWarpGateIntegration() {
    StageGraph.Gate gateWithRadius =
        new StageGraph.Gate(
            GATE_ID, new StageGraph.Point(100.0, 50.0), new StageGraph.Vector(0, 0, 1), 4.0);
    StageGraph.Sector sector =
        new StageGraph.Sector(
            SECTOR_ID,
            "Map01",
            false,
            0.0,
            null,
            Map.of(GATE_ID, gateWithRadius),
            List.of(),
            Map.of(),
            new WaveDependencies(List.of(), List.of(), Set.of(), Set.of(), Set.of()));
    StageGraph graph =
        new StageGraph(
            "test.xml",
            STAGE_ID,
            "NORMAL",
            "STAGE",
            1,
            SECTOR_ID,
            0,
            10,
            0,
            0.0,
            0,
            Set.of(),
            Map.of(),
            Map.of(),
            Set.of(),
            Map.of(SECTOR_ID, sector),
            List.of());

    Session player = new Session("l061-graph-check", null, null);
    // 远距拒绝（半径 4.0 + 同步余量 6.0 = 10.0）
    player.scenePosition(new float[] {0.0f, 0.0f, 0.0f});
    require(
        !L061_WarpGateProximityGuard.canUseWarpGate(player, graph, SECTOR_ID, GATE_ID),
        "StageGraph-backed check must reject remote player");

    // 贴门放行
    player.scenePosition(new float[] {106.0f, 0.0f, 54.0f});
    require(
        L061_WarpGateProximityGuard.canUseWarpGate(player, graph, SECTOR_ID, GATE_ID),
        "StageGraph-backed check must allow near-gate player");

    // 缺失门数据时安全降级放行
    require(
        L061_WarpGateProximityGuard.canUseWarpGate(player, graph, SECTOR_ID, "MissingGate"),
        "missing gate metadata must safely degrade to allow");
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("L061 assertion failed: " + message);
    }
  }
}
