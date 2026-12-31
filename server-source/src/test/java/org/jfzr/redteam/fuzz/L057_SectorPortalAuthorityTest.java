// 【模块职责】实弹回归验证 L057 统一尺度传送门距离校验与原子重锚守卫胶囊，覆盖同区切门、爬塔换层、跨图短间隔 EKF 与远程伪造拒收。
// 【上游入口与下游输出】独立 main 入口驱动 L057_PortalReachAndCommitGuard、FairPlayReportBridge 与 VillagePositionStream，输出断言统计。
// 【线程模型与不变量】所有状态隔离在临时 SQLite 与 EmbeddedChannel，结束自动恢复系统属性并清理临时目录。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整 L057 标度或 FairPlay 重锚逻辑后重新编译并运行本回归测试。

package org.jfzr.redteam.fuzz;

import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.fairplay.FairPlayReportBridge;
import org.jfzr.fairplay.FairPlayRiskRegistry;
import org.jfzr.fairplay.SessionObservations;
import org.jfzr.fairplay.Signal;
import org.jfzr.net.aoi.VillagePositionStream;
import org.jfzr.redteam.guards.L057_PortalReachAndCommitGuard;
import org.jfzr.redteam.guards.L057_PortalReachAndCommitGuard.CommitOutcome;
import org.jfzr.redteam.guards.L057_PortalReachAndCommitGuard.CommitStatus;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.session.Stage;
import org.jfzr.world.stage.StageGraph;
import org.jfzr.world.stage.StagePortals;
import org.jfzr.world.stage.WaveDependencies;

public final class L057_SectorPortalAuthorityTest {
  private static int checks;

  private L057_SectorPortalAuthorityTest() {}

  public static void main(String[] args) throws Exception {
    String prevEnforce = System.getProperty(FairPlayReportBridge.ENFORCE_REPORTS_PROP);
    String prevTelemetry = System.getProperty(FairPlayReportBridge.TELEMETRY_SAMPLING_PROP);
    System.setProperty(FairPlayReportBridge.ENFORCE_REPORTS_PROP, "true");
    System.setProperty(FairPlayReportBridge.TELEMETRY_SAMPLING_PROP, "true");
    Path tempDir = Files.createTempDirectory("l057-sector-portal-");
    Database db = new Database(tempDir.resolve("l057_portal.db").toString(), SoloBalance.VANILLA);
    db.applySchema();
    try {
      testBaselineUnguardedSameStageWarpTriggersDiscontinuity85(db);
      testSameStageLegitimateSectorWarpZeroAlarms(db);
      testTowerFloorAdvanceForcedWarpZeroAlarms(db);
      testCrossStageShortIntervalWarpEkfZeroFalsePositives(db);
      testRemote500uForgedSectorSwitch100PercentRejected(db);
      testMetricAndCentimeterRadiusConversionConsistency();
      testVillageForcedWarpSyncsPositionStream(db);
      System.out.println("PASS L057_SectorPortalAuthorityTest checks=" + checks);
    } finally {
      L057_PortalReachAndCommitGuard.unbindVillagePositionStream();
      restoreProp(FairPlayReportBridge.ENFORCE_REPORTS_PROP, prevEnforce);
      restoreProp(FairPlayReportBridge.TELEMETRY_SAMPLING_PROP, prevTelemetry);
      db.close();
      deleteRecursively(tempDir);
    }
  }

  private static void testBaselineUnguardedSameStageWarpTriggersDiscontinuity85(Database db) {
    EmbeddedChannel ch = new EmbeddedChannel();
    Session session = newGameSession(ch, "l057-base-t11", "acc_base_t11", 3001, false);
    try {
      float[] origin = new float[] {200.0f, 0.0f, 200.0f};
      session.scenePosition(origin);
      Signal init = FairPlayReportBridge.checkPosition(db, session, origin, 1000L);
      check(init == Signal.OK, "基线初始移动必须为 OK");

      // 复现 T11 缺陷：同 Stage 切区直接覆写 scenePosition 而未调用 recordWarp。
      float[] nextSectorSpawn = new float[] {6200.0f, 0.0f, 4800.0f};
      session.scenePosition(nextSectorSpawn);
      Signal afterWarp =
          FairPlayReportBridge.checkPosition(db, session, new float[] {6220.0f, 0.0f, 4800.0f}, 1050L);
      check(
          afterWarp.kind() == Signal.Kind.DISCONTINUITY && afterWarp.weight() == 85,
          "未重锚同 Stage 切区必须复现 DISCONTINUITY(85)，实际=" + afterWarp);
    } finally {
      FairPlayReportBridge.clear(session);
      ch.finishAndReleaseAll();
    }
  }

  private static void testSameStageLegitimateSectorWarpZeroAlarms(Database db) {
    EmbeddedChannel ch = new EmbeddedChannel();
    Session session = newGameSession(ch, "l057-same-stage", "acc_same_stage", 3002, false);
    try {
      StageGraph.Sector sector = buildSector("Sector01", "GateNext", 1000.0, 1000.0, 2.0);
      float[] approach = new float[] {1200.0f, 0.0f, 1150.0f}; // dist=250u <= 200u + 150u
      session.scenePosition(approach);
      Signal init = FairPlayReportBridge.checkPosition(db, session, approach, 2000L);
      check(init == Signal.OK, "同 Stage 靠近传送门首帧必须为 OK");

      float[] spawn = new float[] {8400.0f, 15.0f, -4200.0f};
      float[] dir = new float[] {0.0f, 0.0f, 1.0f};
      CommitOutcome outcome =
          L057_PortalReachAndCommitGuard.authorizeGateAndCommitWarp(
              db, session, sector, "GateNext", spawn, dir);
      check(outcome.status() == CommitStatus.COMMITTED, "合法踩门必须返回 COMMITTED");
      check(outcome.committed(), "合法踩门 committed() 必须为 true");
      checkPositionEquals(session.scenePosition(), spawn, "scenePosition 必须更新为目标落点");
      checkPositionEquals(session.sceneDirection(), dir, "sceneDirection 必须同步更新");

      Signal step1 =
          FairPlayReportBridge.checkPosition(db, session, new float[] {8420.0f, 15.0f, -4200.0f}, 2050L);
      Signal step2 =
          FairPlayReportBridge.checkPosition(db, session, new float[] {8440.0f, 15.0f, -4200.0f}, 2100L);
      check(step1 == Signal.OK, "切区后第 1 帧正常移动必须 0 告警，实际=" + step1);
      check(step2 == Signal.OK, "切区后第 2 帧正常移动必须 0 告警，实际=" + step2);
      check(!FairPlayReportBridge.isHighRisk(session), "同 Stage 合法切区不得触发 highRisk");
      check(FairPlayReportBridge.telemetryAnomalyCount(session) == 0L, "同 Stage 合法切区 EKF 异常数必须为 0");
    } finally {
      FairPlayReportBridge.clear(session);
      ch.finishAndReleaseAll();
    }
  }

  private static void testTowerFloorAdvanceForcedWarpZeroAlarms(Database db) {
    EmbeddedChannel ch = new EmbeddedChannel();
    Session session = newGameSession(ch, "l057-tower", "acc_tower", 3003, false);
    try {
      float[] floor1 = new float[] {100.0f, 0.0f, 100.0f};
      session.scenePosition(floor1);
      check(FairPlayReportBridge.checkPosition(db, session, floor1, 3000L) == Signal.OK, "爬塔首层初始化 OK");

      // 无门体坐标元数据的爬塔换层/特殊脚本切区：显式服务端权威强制传送。
      float[] floor2Center = new float[] {5200.0f, 80.0f, -3100.0f};
      CommitOutcome forced =
          L057_PortalReachAndCommitGuard.commitAuthoritativeForcedWarp(session, floor2Center, null);
      check(forced.status() == CommitStatus.COMMITTED_SERVER_FORCED, "服务端强制传送状态必须为 COMMITTED_SERVER_FORCED");
      check(forced.committed(), "服务端强制传送 committed() 必须为 true");
      checkPositionEquals(session.scenePosition(), floor2Center, "爬塔换层坐标必须更新");

      Signal nextMove =
          FairPlayReportBridge.checkPosition(db, session, new float[] {5218.0f, 80.0f, -3100.0f}, 3050L);
      check(nextMove == Signal.OK, "爬塔换层后下一帧移动必须 0 告警，实际=" + nextMove);
      check(!FairPlayReportBridge.isHighRisk(session), "爬塔合法换层不得触发 highRisk");
      check(FairPlayReportBridge.telemetryAnomalyCount(session) == 0L, "爬塔换层 EKF 异常数必须为 0");

      CommitOutcome badTarget =
          L057_PortalReachAndCommitGuard.commitAuthoritativeForcedWarp(
              session, new float[] {Float.NaN, 0.0f, 0.0f}, null);
      check(badTarget.status() == CommitStatus.REJECTED_INVALID_INPUT, "非有限强制传送落点必须拒收");
    } finally {
      FairPlayReportBridge.clear(session);
      ch.finishAndReleaseAll();
    }
  }

  private static void testCrossStageShortIntervalWarpEkfZeroFalsePositives(Database db) {
    EmbeddedChannel ch = new EmbeddedChannel();
    Session session = newGameSession(ch, "l057-ekf-guard", "acc_ekf_guard", 3005, false);
    try {
      float[] cur = new float[] {100.0f, 0.0f, 100.0f};
      session.scenePosition(cur);
      long clientTs = 5000L;
      check(FairPlayReportBridge.checkPosition(db, session, cur, clientTs) == Signal.OK, "EKF 初始帧 OK");

      for (int i = 0; i < 30; i++) {
        float sign = (i % 2 == 0) ? 1.0f : -1.0f;
        float[] gatePos = new float[] {cur[0] + 100.0f, cur[1], cur[2]};
        float[] target = new float[] {sign * 9000.0f, 0.0f, -sign * 7000.0f};
        CommitOutcome out =
            L057_PortalReachAndCommitGuard.authorizeGateAndCommitWarp(
                db, session, gatePos, 200.0, target, null,
                L057_PortalReachAndCommitGuard.DEFAULT_LATENCY_MARGIN, null);
        check(out.status() == CommitStatus.COMMITTED, "跨 Stage 短间隔切图 #" + i + " 必须成功");
        session.currentStage("Stage" + (i + 2));

        clientTs += 17L;
        float[] nextStep = new float[] {target[0] + 2.0f, target[1], target[2]};
        Signal sig = FairPlayReportBridge.checkPosition(db, session, nextStep, clientTs);
        check(sig == Signal.OK, "跨 Stage 短间隔切图 #" + i + " 后移动必须 Signal.OK，实际=" + sig);
        cur = nextStep;
      }
      check(!FairPlayReportBridge.isHighRisk(session), "连续短间隔跨 Stage 切图不得置 highRisk");
      check(FairPlayReportBridge.telemetryAnomalyCount(session) == 0L, "连续短间隔跨 Stage 切图 EKF 异常数必须为 0");
      check(FairPlayReportBridge.reviewActiveTelemetry().reviewStreams() == 0, "连续短间隔跨 Stage 切图 EKF 复核误报必须为 0");
      check(FairPlayReportBridge.telemetryObservations(session) >= 30, "EKF 必须真实记录每次合法移动观测");
    } finally {
      FairPlayReportBridge.clear(session);
      FairPlayReportBridge.clearArchivedTelemetry();
      ch.finishAndReleaseAll();
    }

    EmbeddedChannel chRaw = new EmbeddedChannel();
    Session rawSession = newGameSession(chRaw, "l057-ekf-raw", "acc_ekf_raw", 3004, false);
    try {
      // 对照组：原生 recordWarp 未按 0.01 缩放重锚 EKF，连续短间隔跨图触发 EKF 复核误报。
      float[] start = new float[] {100.0f, 0.0f, 100.0f};
      rawSession.scenePosition(start);
      long ts = 4000L;
      check(FairPlayReportBridge.checkPosition(db, rawSession, start, ts) == Signal.OK, "对照组初始化 OK");
      boolean rawEkfTriggered = false;
      for (int i = 0; i < 30; i++) {
        float sign = (i % 2 == 0) ? 1.0f : -1.0f;
        float[] farSpawn = new float[] {sign * 9000.0f, 0.0f, -sign * 7000.0f};
        rawSession.scenePosition(farSpawn);
        FairPlayReportBridge.recordWarp(rawSession, farSpawn);
        ts += 17L;
        Signal after =
            FairPlayReportBridge.checkPosition(
                db, rawSession, new float[] {farSpawn[0] + 2.0f, 0.0f, farSpawn[2]}, ts);
        if (!after.allowedEvent()
            || FairPlayReportBridge.telemetryAnomalyCount(rawSession) > 0L
            || FairPlayReportBridge.reviewActiveTelemetry().reviewStreams() > 0) {
          rawEkfTriggered = true;
          break;
        }
      }
      check(rawEkfTriggered, "对照组原生未缩放 recordWarp 短间隔切图应暴露 EKF 误报");
    } finally {
      FairPlayReportBridge.clear(rawSession);
      FairPlayReportBridge.clearArchivedTelemetry();
      chRaw.finishAndReleaseAll();
    }
  }

  private static void testRemote500uForgedSectorSwitch100PercentRejected(Database db) {
    EmbeddedChannel ch = new EmbeddedChannel();
    Session session = newGameSession(ch, "l057-remote-500u", "acc_remote_500u", 3006, false);
    try {
      StageGraph.Sector metricSector = buildSector("Sector01", "WarpGate01", 1000.0, 1000.0, 2.0);
      StageGraph.Sector cmSector = buildSector("Sector01", "WarpGate01", 1000.0, 1000.0, 200.0);
      // 门半径 200u + 150u 宽限 = 350u；门外 500u 对应距离 850u（同时测试距门心 500u 也越界）。
      float[] outer500uPos = new float[] {1850.0f, 0.0f, 1000.0f};
      float[] targetSpawn = new float[] {9000.0f, 0.0f, 9000.0f};
      session.scenePosition(outer500uPos);
      int riskBefore = FairPlayRiskRegistry.size(db);
      long nullObsBefore = SessionObservations.revision(null);

      for (int i = 0; i < 10; i++) {
        CommitOutcome mOut =
            L057_PortalReachAndCommitGuard.authorizeGateAndCommitWarp(
                db, session, metricSector, "WarpGate01", targetSpawn, null);
        check(mOut.status() == CommitStatus.REJECTED_OUT_OF_REACH, "米制门外 500u 伪造切区 #" + i + " 必须拒收");
        checkPositionEquals(session.scenePosition(), outer500uPos, "拒收后不得篡改 scenePosition");

        CommitOutcome cOut =
            L057_PortalReachAndCommitGuard.authorizeGateAndCommitWarp(
                db, session, cmSector, "WarpGate01", targetSpawn, null);
        check(cOut.status() == CommitStatus.REJECTED_OUT_OF_REACH, "厘米制门外 500u 伪造切区 #" + i + " 必须拒收");
      }

      // 距门心 500u（超过 350u 放行上限）同样 100% 拒收。
      session.scenePosition(new float[] {1500.0f, 0.0f, 1000.0f});
      check(
          !L057_PortalReachAndCommitGuard.verifyGateReach(null, session, metricSector, "WarpGate01"),
          "距门心 500u（>350u 上限）必须 100% 拒收");
      check(FairPlayReportBridge.isHighRisk(session), "远程伪造切区必须置 highRisk=true");
      check(FairPlayRiskRegistry.size(db) >= Math.max(1, riskBefore), "风险注册表必须记录远程伪造切区");
      check(SessionObservations.revision(null) > nullObsBefore, "无 DB 兜底通道必须记录风控观测");
    } finally {
      FairPlayReportBridge.clear(session);
      ch.finishAndReleaseAll();
    }
  }

  private static void testMetricAndCentimeterRadiusConversionConsistency() {
    checkDouble(
        L057_PortalReachAndCommitGuard.normalizeRadiusToSceneUnits(StagePortals.DEFAULT_GATE_RADIUS),
        200.0,
        "StagePortals.DEFAULT_GATE_RADIUS(2.0m) 必须换算为 200u");
    checkDouble(
        L057_PortalReachAndCommitGuard.normalizeRadiusToSceneUnits(null),
        200.0,
        "null 半径必须兜底为 200u");
    checkDouble(
        L057_PortalReachAndCommitGuard.normalizeRadiusToSceneUnits(0.0),
        200.0,
        "0.0 半径必须兜底为 200u");

    double[] metricPairs = {0.8, 1.2, 1.5, 2.0, 3.5, 10.0};
    for (double metric : metricPairs) {
      double fromMetric = L057_PortalReachAndCommitGuard.normalizeRadiusToSceneUnits(metric);
      double fromCm = L057_PortalReachAndCommitGuard.normalizeRadiusToSceneUnits(metric * 100.0);
      checkDouble(fromMetric, fromCm, "米制 " + metric + " 与厘米制 " + (metric * 100.0) + " 归一化必须完全一致");
      double reachMetric = L057_PortalReachAndCommitGuard.allowedReachSceneUnits(metric, 150.0);
      double reachCm = L057_PortalReachAndCommitGuard.allowedReachSceneUnits(metric * 100.0, 150.0);
      checkDouble(reachMetric, reachCm, "米制与厘米制叠加 150u 宽限后可达半径必须完全一致");
    }

    float[] gate = new float[] {0.0f, 10.0f, 0.0f};
    // 2.0m -> 200u + 150u = 350u 精确边界校验（忽略 Y 差值）。
    check(
        L057_PortalReachAndCommitGuard.isWithinGateReach(new float[] {350.0f, 999.0f, 0.0f}, gate, 2.0),
        "米制 2.0m 精确边界 350u 必须放行");
    check(
        !L057_PortalReachAndCommitGuard.isWithinGateReach(new float[] {350.1f, 10.0f, 0.0f}, gate, 2.0),
        "米制 2.0m 超边界 350.1u 必须拒收");
    check(
        L057_PortalReachAndCommitGuard.isWithinGateReach(new float[] {350.0f, 999.0f, 0.0f}, gate, 200.0),
        "厘米制 200u 精确边界 350u 必须放行");
    check(
        !L057_PortalReachAndCommitGuard.isWithinGateReach(new float[] {350.1f, 10.0f, 0.0f}, gate, 200.0),
        "厘米制 200u 超边界 350.1u 必须拒收");

    // 异常/非有限输入安全拒收。
    check(Double.isNaN(L057_PortalReachAndCommitGuard.normalizeRadiusToSceneUnits(-1.0)), "负半径返回 NaN");
    check(Double.isNaN(L057_PortalReachAndCommitGuard.normalizeRadiusToSceneUnits(Double.NaN)), "NaN 半径返回 NaN");
    check(!L057_PortalReachAndCommitGuard.isWithinGateReach(null, gate, 2.0), "null 坐标拒收");
    check(!L057_PortalReachAndCommitGuard.isWithinGateReach(gate, gate, 2.0, -1.0), "负延迟宽限拒收");
  }

  private static void testVillageForcedWarpSyncsPositionStream(Database db) {
    EmbeddedChannel ch = new EmbeddedChannel();
    SessionManager sessions = new SessionManager();
    AtomicLong clockNanos = new AtomicLong(1_000_000_000L);
    VillagePositionStream stream =
        new VillagePositionStream(sessions, (s, p) -> {}, clockNanos::get, 10.0);
    L057_PortalReachAndCommitGuard.bindVillagePositionStream(stream);

    Session session = newGameSession(ch, "l057-village-sync", "acc_village_sync", 3007, true);
    session.identityFrameSent(true);
    session.playerSerial(88);
    sessions.add(session);
    try {
      float[] start = new float[] {100.0f, 0.0f, 100.0f};
      stream.syncAuthoritativePosition(session, start);
      check(FairPlayReportBridge.checkPosition(db, session, start, 6000L) == Signal.OK, "村庄初始移动 OK");

      float[] targetVillage = new float[] {7200.0f, 0.0f, -3400.0f};
      CommitOutcome out =
          L057_PortalReachAndCommitGuard.commitAuthoritativeForcedWarp(session, targetVillage, null);
      check(out.committed(), "村庄权威传送必须成功");

      clockNanos.addAndGet(50_000_000L);
      float[] step = new float[] {7215.0f, 0.0f, -3400.0f};
      check(FairPlayReportBridge.checkPosition(db, session, step, 6050L) == Signal.OK, "村庄重锚后移动必须 OK");
      stream.broadcastPositionSync(session, step, 6050);
      checkPositionEquals(session.scenePosition(), step, "VillagePositionStream 同步后不得回滚合法移动");
    } finally {
      L057_PortalReachAndCommitGuard.unbindVillagePositionStream();
      stream.forget(session);
      FairPlayReportBridge.clear(session);
      ch.finishAndReleaseAll();
    }
  }

  private static StageGraph.Sector buildSector(
      String sectorId, String gateId, double gx, double gz, Double radius) {
    StageGraph.Gate gate =
        new StageGraph.Gate(
            gateId, new StageGraph.Point(gx, gz), new StageGraph.Vector(0.0, 0.0, 1.0), radius);
    return new StageGraph.Sector(
        sectorId,
        "Map01",
        false,
        0.0,
        null,
        Map.of(gateId, gate),
        List.of(),
        Map.of(),
        new WaveDependencies(List.of(), List.of(), Set.of(), Set.of(), Set.of()));
  }

  private static Session newGameSession(
      EmbeddedChannel ch, String id, String account, int charId, boolean village) {
    Session session = new Session(id, ch, Stage.GAME);
    session.account(account);
    session.characterId(charId);
    session.currentStage(village ? "Village01" : "Stage01");
    session.combatSector("Sector01");
    session.villageEntry(village);
    return session;
  }

  private static void checkPositionEquals(float[] actual, float[] expected, String msg) {
    check(
        actual != null
            && actual.length >= 3
            && actual[0] == expected[0]
            && actual[1] == expected[1]
            && actual[2] == expected[2],
        msg);
  }

  private static void checkDouble(double actual, double expected, String msg) {
    check(Math.abs(actual - expected) <= 1e-6, msg + " actual=" + actual + " expected=" + expected);
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAIL: " + message);
    }
    checks++;
  }

  private static void restoreProp(String key, String previous) {
    if (previous == null) {
      System.clearProperty(key);
    } else {
      System.setProperty(key, previous);
    }
  }

  private static void deleteRecursively(Path root) {
    try (var walk = Files.walk(root)) {
      walk.sorted((a, b) -> b.compareTo(a)).forEach(path -> {
        try {
          Files.deleteIfExists(path);
        } catch (Exception ex) {
          System.err.println("temp cleanup skipped: " + path + " -> " + ex.getMessage());
        }
      });
    } catch (Exception ex) {
      System.err.println("temp dir walk failed: " + root + " -> " + ex.getMessage());
    }
  }
}
