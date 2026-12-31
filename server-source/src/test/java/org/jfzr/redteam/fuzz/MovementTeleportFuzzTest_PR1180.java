// 【模块职责】无头验证 L057 传送门距离校验与权威跃迁授权守卫，覆盖 T11 合法跨区零误杀、远程 5000 单位拒收及模糊边界用例。
// 【上游入口与下游输出】独立 main 入口驱动 L057_WarpGateAuthorityGuard、FairPlayReportBridge 与 VillagePositionStream，输出断言统计。
// 【线程模型与不变量】所有状态隔离在临时 SQLite 与 EmbeddedChannel，结束自动清理，不修改生产数据库或系统全局属性。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 L057 守卫阈值或 FairPlay 桥接逻辑后重新编译并运行本类。

package org.jfzr.redteam.fuzz;

import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.fairplay.FairPlayReportBridge;
import org.jfzr.fairplay.FairPlayRiskRegistry;
import org.jfzr.fairplay.SessionObservations;
import org.jfzr.fairplay.Signal;
import org.jfzr.net.aoi.VillagePositionStream;
import org.jfzr.redteam.guards.L057_WarpGateAuthorityGuard;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.session.Stage;
import org.jfzr.world.stage.StageGraph;
import org.jfzr.world.stage.WaveDependencies;

public final class MovementTeleportFuzzTest_PR1180 {
  private static int checks;

  private MovementTeleportFuzzTest_PR1180() {}

  public static void main(String[] args) throws Exception {
    String prevEnforce = System.getProperty(FairPlayReportBridge.ENFORCE_REPORTS_PROP);
    System.setProperty(FairPlayReportBridge.ENFORCE_REPORTS_PROP, "true");
    Path tempDir = Files.createTempDirectory("l057-warp-fuzz-");
    Database db = new Database(tempDir.resolve("l057.db").toString(), SoloBalance.VANILLA);
    db.applySchema();
    try {
      testBaselineUnguardedWarpCausesDiscontinuityFalsePositive(db);
      testT11LegitimateCrossSectorWarpZeroFalsePositives(db);
      testT11VillageAuthorizedWarpSyncsPositionStream(db);
      testRemote5000UnitStepInWarpGateRejectedAndScored(db);
      testRemote5000UnitWithStageGraphSectorRejected(db);
      testBoundaryAndNonFiniteInputs();
      testRandomizedReachFuzz();
      System.out.println("PASS MovementTeleportFuzzTest checks=" + checks);
    } finally {
      L057_WarpGateAuthorityGuard.unbindVillagePositionStream();
      if (prevEnforce == null) {
        System.clearProperty(FairPlayReportBridge.ENFORCE_REPORTS_PROP);
      } else {
        System.setProperty(FairPlayReportBridge.ENFORCE_REPORTS_PROP, prevEnforce);
      }
      db.close();
      deleteRecursively(tempDir);
    }
  }

  private static void testBaselineUnguardedWarpCausesDiscontinuityFalsePositive(Database db) {
    EmbeddedChannel channel = new EmbeddedChannel();
    Session session = newGameSession(channel, "l057-baseline", "acc_baseline", 1001, false);
    try {
      float[] origin = new float[] {100.0f, 0.0f, 100.0f};
      session.scenePosition(origin);
      Signal init = FairPlayReportBridge.checkPosition(db, session, origin, 1000L);
      check(init == Signal.OK, "baseline initial position must be OK");

      // Reproduce defect #1: mutating scenePosition without recordWarp.
      float[] warped = new float[] {5100.0f, 0.0f, 5100.0f};
      session.scenePosition(warped);
      Signal nextFrame =
          FairPlayReportBridge.checkPosition(db, session, new float[] {5120.0f, 0.0f, 5100.0f}, 1050L);
      check(
          nextFrame.kind() == Signal.Kind.DISCONTINUITY && nextFrame.weight() == 85,
          "unguarded warp must trigger DISCONTINUITY(weight=85), got " + nextFrame);
    } finally {
      FairPlayReportBridge.clear(session);
      channel.finishAndReleaseAll();
    }
  }

  private static void testT11LegitimateCrossSectorWarpZeroFalsePositives(Database db) {
    EmbeddedChannel channel = new EmbeddedChannel();
    Session session = newGameSession(channel, "l057-t11-stage", "acc_t11_stage", 1002, false);
    try {
      float[] gatePos = new float[] {400.0f, 0.0f, 300.0f};
      float[] approachPos = new float[] {320.0f, 0.0f, 260.0f};
      session.scenePosition(approachPos);
      Signal initial = FairPlayReportBridge.checkPosition(db, session, approachPos, 2000L);
      check(initial == Signal.OK, "T11 initial stage movement must be OK");

      boolean reached =
          L057_WarpGateAuthorityGuard.verifyGateReach(db, session, gatePos, 150.0f);
      check(reached, "T11 player standing inside gate reach must be accepted");
      check(!FairPlayReportBridge.isHighRisk(session), "T11 valid gate reach must not flag highRisk");

      // Authorized cross-sector warp to a distant linked sector spawn.
      float[] linkedSpawn = new float[] {8200.0f, 12.0f, -4300.0f};
      L057_WarpGateAuthorityGuard.commitAuthorizedWarp(session, linkedSpawn);
      float[] recordedPos = session.scenePosition();
      check(
          recordedPos != null
              && recordedPos[0] == linkedSpawn[0]
              && recordedPos[1] == linkedSpawn[1]
              && recordedPos[2] == linkedSpawn[2],
          "commitAuthorizedWarp must update session.scenePosition");

      // Next frame normal movement (25 units in 50ms) must yield Signal.OK (0 false positives).
      float[] nextFramePos = new float[] {8225.0f, 12.0f, -4300.0f};
      Signal nextFrame = FairPlayReportBridge.checkPosition(db, session, nextFramePos, 2050L);
      check(nextFrame == Signal.OK, "T11 next frame after authorized warp must be Signal.OK, got " + nextFrame);
      check(!FairPlayReportBridge.isHighRisk(session), "T11 post-warp normal move must keep highRisk=false");
      check(FairPlayReportBridge.lastSignal(session) == Signal.OK, "T11 lastSignal must remain Signal.OK");
    } finally {
      FairPlayReportBridge.clear(session);
      channel.finishAndReleaseAll();
    }
  }

  private static void testT11VillageAuthorizedWarpSyncsPositionStream(Database db) {
    EmbeddedChannel channel = new EmbeddedChannel();
    SessionManager sessions = new SessionManager();
    AtomicLong clockNanos = new AtomicLong(1_000_000_000L);
    VillagePositionStream stream =
        new VillagePositionStream(sessions, (s, p) -> {}, clockNanos::get, 10.0);
    L057_WarpGateAuthorityGuard.bindVillagePositionStream(stream);

    Session session = newGameSession(channel, "l057-t11-village", "acc_t11_village", 1003, true);
    session.identityFrameSent(true);
    session.playerSerial(42);
    sessions.add(session);
    try {
      float[] villageStart = new float[] {100.0f, 0.0f, 100.0f};
      stream.syncAuthoritativePosition(session, villageStart);
      Signal init = FairPlayReportBridge.checkPosition(db, session, villageStart, 3000L);
      check(init == Signal.OK, "village initial move must be OK");

      float[] targetVillageSpawn = new float[] {6400.0f, 0.0f, -2100.0f};
      L057_WarpGateAuthorityGuard.commitAuthorizedWarp(session, targetVillageSpawn);

      clockNanos.addAndGet(50_000_000L);
      float[] postWarpStep = new float[] {6415.0f, 0.0f, -2100.0f};
      Signal fairPlaySignal = FairPlayReportBridge.checkPosition(db, session, postWarpStep, 3050L);
      check(fairPlaySignal == Signal.OK, "village post-warp FairPlay check must be OK, got " + fairPlaySignal);

      // VillagePositionStream must accept the post-warp step without rolling back to villageStart.
      stream.broadcastPositionSync(session, postWarpStep, 3050);
      float[] afterStream = session.scenePosition();
      check(
          afterStream != null
              && afterStream[0] == postWarpStep[0]
              && afterStream[2] == postWarpStep[2],
          "village stream must accept post-warp move without rollback");
    } finally {
      L057_WarpGateAuthorityGuard.unbindVillagePositionStream();
      stream.forget(session);
      FairPlayReportBridge.clear(session);
      channel.finishAndReleaseAll();
    }
  }

  private static void testRemote5000UnitStepInWarpGateRejectedAndScored(Database db) {
    EmbeddedChannel channel = new EmbeddedChannel();
    Session session = newGameSession(channel, "l057-remote-5000", "acc_remote_5000", 2001, false);
    try {
      float[] gatePos = new float[] {1000.0f, 0.0f, 1000.0f};
      float[] attackerPos = new float[] {6000.0f, 0.0f, 1000.0f}; // exactly 5000 units away
      session.scenePosition(attackerPos);

      int riskEntriesBefore = FairPlayRiskRegistry.size(db);
      long nullObsBefore = SessionObservations.revision(null);

      // 20 consecutive remote onStepInWarpGate attempts from 5000 units away: 100% rejected.
      for (int i = 0; i < 20; i++) {
        boolean allowed =
            L057_WarpGateAuthorityGuard.verifyGateReach(db, session, gatePos, 120.0f);
        check(!allowed, "remote 5000-unit step-in attempt #" + i + " must be rejected");
      }
      check(FairPlayReportBridge.isHighRisk(session), "remote 5000-unit step-in must set highRisk=true");
      Signal last = FairPlayReportBridge.lastSignal(session);
      check(!last.allowedEvent(), "remote 5000-unit step-in must emit non-OK FairPlay signal");
      check(last.observed() >= 5000.0, "FairPlay signal must capture >= 5000 observed distance, got " + last.observed());
      check(
          FairPlayRiskRegistry.size(db) >= Math.max(1, riskEntriesBefore),
          "FairPlayRiskRegistry must record risk entry for remote warp attacker");

      // Also verify db == null fallback records into SessionObservations.
      boolean allowedNoDb =
          L057_WarpGateAuthorityGuard.verifyGateReach(null, session, gatePos, 120.0f);
      check(!allowedNoDb, "remote 5000-unit step-in without db must still be rejected");
      check(
          SessionObservations.revision(null) > nullObsBefore,
          "SessionObservations must record risk observation when db is null");
    } finally {
      FairPlayReportBridge.clear(session);
      channel.finishAndReleaseAll();
    }
  }

  private static void testRemote5000UnitWithStageGraphSectorRejected(Database db) {
    EmbeddedChannel channel = new EmbeddedChannel();
    Session session = newGameSession(channel, "l057-sector-5000", "acc_sector_5000", 2002, false);
    try {
      StageGraph.Gate gate =
          new StageGraph.Gate(
              "WarpGate01",
              new StageGraph.Point(1000.0, 1000.0),
              new StageGraph.Vector(0.0, 0.0, 1.0),
              150.0);
      StageGraph.Sector sector =
          new StageGraph.Sector(
              "Sector01",
              "Map01",
              false,
              0.0,
              null,
              Map.of("WarpGate01", gate),
              List.of(),
              Map.of(),
              new WaveDependencies(List.of(), List.of(), Set.of(), Set.of(), Set.of()));

      session.scenePosition(new float[] {1000.0f, 0.0f, 6000.0f}); // 5000 units away on Z
      boolean remoteAllowed =
          L057_WarpGateAuthorityGuard.verifyGateReach(db, session, sector, "WarpGate01");
      check(!remoteAllowed, "StageGraph sector gate check must reject 5000-unit remote step-in");
      check(FairPlayReportBridge.isHighRisk(session), "StageGraph remote step-in must flag highRisk");

      session.scenePosition(new float[] {1100.0f, 0.0f, 1100.0f}); // ~141.4 <= 150 + 150
      boolean nearAllowed =
          L057_WarpGateAuthorityGuard.verifyGateReach(db, session, sector, "WarpGate01");
      check(nearAllowed, "StageGraph sector gate check must accept in-range player");
    } finally {
      FairPlayReportBridge.clear(session);
      channel.finishAndReleaseAll();
    }
  }

  private static void testBoundaryAndNonFiniteInputs() {
    float[] gate = new float[] {0.0f, 10.0f, 0.0f};
    // Small radius (< 120) clamps to 120; + 150 default margin = 270.
    check(
        L057_WarpGateAuthorityGuard.isWithinGateReach(new float[] {270.0f, 999.0f, 0.0f}, gate, 50.0f),
        "exact boundary 120 + 150 = 270 (ignoring Y delta) must be accepted");
    check(
        !L057_WarpGateAuthorityGuard.isWithinGateReach(new float[] {270.1f, 10.0f, 0.0f}, gate, 50.0f),
        "just beyond boundary 270.1 must be rejected");
    // Larger gateRadius > 120 uses gateRadius.
    check(
        L057_WarpGateAuthorityGuard.isWithinGateReach(new float[] {350.0f, 10.0f, 0.0f}, gate, 200.0f, 150.0f),
        "exact boundary 200 + 150 = 350 must be accepted");
    check(
        !L057_WarpGateAuthorityGuard.isWithinGateReach(new float[] {350.1f, 10.0f, 0.0f}, gate, 200.0f, 150.0f),
        "just beyond boundary 350.1 must be rejected");

    // Non-finite / malformed inputs must never throw and must return false.
    check(!L057_WarpGateAuthorityGuard.isWithinGateReach(null, gate, 120.0f, 150.0f), "null playerPos rejected");
    check(!L057_WarpGateAuthorityGuard.isWithinGateReach(gate, null, 120.0f, 150.0f), "null gatePos rejected");
    check(!L057_WarpGateAuthorityGuard.isWithinGateReach(new float[] {0.0f, 0.0f}, gate, 120.0f, 150.0f), "short playerPos rejected");
    check(!L057_WarpGateAuthorityGuard.isWithinGateReach(new float[] {Float.NaN, 0.0f, 0.0f}, gate, 120.0f, 150.0f), "NaN playerPos rejected");
    check(!L057_WarpGateAuthorityGuard.isWithinGateReach(new float[] {Float.POSITIVE_INFINITY, 0.0f, 0.0f}, gate, 120.0f, 150.0f), "Inf playerPos rejected");
    check(!L057_WarpGateAuthorityGuard.isWithinGateReach(gate, new float[] {0.0f, Float.NEGATIVE_INFINITY, 0.0f}, 120.0f, 150.0f), "Inf gatePos rejected");
    check(!L057_WarpGateAuthorityGuard.isWithinGateReach(gate, gate, Float.NaN, 150.0f), "NaN radius rejected");
    check(!L057_WarpGateAuthorityGuard.isWithinGateReach(gate, gate, 120.0f, -1.0f), "negative latencyMargin rejected");
  }

  private static void testRandomizedReachFuzz() {
    Random rng = new Random(0x1057L);
    for (int i = 0; i < 500; i++) {
      float gx = (rng.nextFloat() - 0.5f) * 20_000.0f;
      float gy = (rng.nextFloat() - 0.5f) * 500.0f;
      float gz = (rng.nextFloat() - 0.5f) * 20_000.0f;
      float radius = rng.nextFloat() * 400.0f;
      float margin = rng.nextFloat() * 300.0f;
      double allowed = (double) Math.max(radius, L057_WarpGateAuthorityGuard.MIN_GATE_RADIUS) + margin;

      double angle = rng.nextDouble() * Math.PI * 2.0;
      boolean shouldPass = (i % 2 == 0);
      double dist = shouldPass ? allowed * (rng.nextDouble() * 0.99) : allowed + 1.0 + rng.nextDouble() * 5000.0;
      float px = (float) (gx + Math.cos(angle) * dist);
      float pz = (float) (gz + Math.sin(angle) * dist);
      float[] playerPos = new float[] {px, gy + (rng.nextFloat() - 0.5f) * 200.0f, pz};
      float[] gatePos = new float[] {gx, gy, gz};

      boolean actual = L057_WarpGateAuthorityGuard.isWithinGateReach(playerPos, gatePos, radius, margin);
      double exactDist = Math.hypot((double) px - gx, (double) pz - gz);
      boolean expected = exactDist <= allowed;
      check(actual == expected, "fuzz trial #" + i + " mismatch: dist=" + exactDist + " allowed=" + allowed);
    }
  }

  private static Session newGameSession(
      EmbeddedChannel channel, String id, String account, int charId, boolean village) {
    Session session = new Session(id, channel, Stage.GAME);
    session.account(account);
    session.characterId(charId);
    session.currentStage(village ? "Village01" : "Stage01");
    session.combatSector("Sector01");
    session.villageEntry(village);
    return session;
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAIL: " + message);
    }
    checks++;
  }

  private static void deleteRecursively(Path root) {
    try (var walk = Files.walk(root)) {
      walk.sorted((a, b) -> b.compareTo(a)).forEach(path -> {
        try {
          Files.deleteIfExists(path);
        } catch (Exception ignored) {
          // Best-effort temp cleanup.
        }
      });
    } catch (Exception ignored) {
      // Best-effort temp cleanup.
    }
  }
}
