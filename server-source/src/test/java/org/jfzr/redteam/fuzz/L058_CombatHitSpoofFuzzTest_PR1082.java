// 【模块职责】复现 L058 VULN-2 默认配置瞬移污染 scenePosition 漏洞，并验证双层防线胶囊拦截与合法切场/复活放行。
// 【上游入口与下游输出】直接覆盖 L058_PlayerOriginAuthorityGuard、GameHandler、FairPlayReportBridge、EncounterGeometry 与 ServerPhysicsWorld。
// 【线程模型与不变量】单线程隔离会话与状态，退出前恢复系统属性与桥接缓存，不污染全局环境。
// 【安全修改指南（供人类与轻量 AI 阅读）】编译 server.jar 后运行本类 main 方法，确认 5 组用例及模糊测试全绿。

package org.jfzr.redteam.fuzz;

import java.lang.reflect.Method;
import java.util.List;
import java.util.Random;
import org.jfzr.combat.EncounterGeometry;
import org.jfzr.fairplay.FairPlayReportBridge;
import org.jfzr.fairplay.Signal;
import org.jfzr.feature.P12CombatReports;
import org.jfzr.handler.GameHandler;
import org.jfzr.net.aoi.VillagePositionStream;
import org.jfzr.physics.ServerPhysicsWorld;
import org.jfzr.physics.SweptColliderCCD;
import org.jfzr.physics.Vec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.StageCombatState;
import org.jfzr.redteam.guards.L058_PlayerOriginAuthorityGuard;
import org.jfzr.session.Session;

public final class L058_CombatHitSpoofFuzzTest_PR1082 {
  private static final int PLAYER_SERIAL = 8058;
  private static final int NPC_SERIAL = 9058;
  private static final long MAX_AGE_NANOS = 2_000_000_000L;
  private static final double DEFAULT_RANGE = 1500.0;
  private static final float[] FORWARD_DIR = new float[] {1.0f, 0.0f, 0.0f};

  public static void main(String[] args) throws Exception {
    String prevEnforce = System.getProperty(FairPlayReportBridge.ENFORCE_REPORTS_PROP);
    try {
      System.clearProperty(FairPlayReportBridge.ENFORCE_REPORTS_PROP);
      verifyCase1Vuln2LiveReproduction();
      verifyCase2InboundAntiPollutionGuard();
      verifyCase3AuthoritativeGeometryAndWallOcclusion();
      verifyCase4LegitimateMoveSectorWarpAndRebirth();
      verifyCase5DeterministicFuzzSuite();
      System.out.println("ALL L058_CombatHitSpoofFuzzTest CHECKS PASSED");
    } finally {
      restoreProperty(FairPlayReportBridge.ENFORCE_REPORTS_PROP, prevEnforce);
    }
  }

  /** 用例 1：实弹复现 VULN-2——默认 enforceReports=false 时，瞬移 0xA8B2 污染 scenePosition 并绕过旧 6 参数命中判定。 */
  private static void verifyCase1Vuln2LiveReproduction() throws Exception {
    check(!FairPlayReportBridge.enforceReportsEnabled(), "case1: enforceReports defaults to false");
    Session session = newCombatSession("l058-vuln2-repro");
    try {
      float[] realOrigin = new float[] {100.0f, 0.0f, 100.0f};
      float[] teleportPos = new float[] {5005.0f, 0.0f, 5005.0f};
      session.scenePosition(realOrigin);
      session.lootPosition(NPC_SERIAL, teleportPos);

      Packet anchorPkt = VillagePositionStream.encodePositionSync(PLAYER_SERIAL, realOrigin, 1000);
      GameHandler.checkAndDispatchAoiMovement(null, session, anchorPkt, null, null);

      Packet tpPkt = VillagePositionStream.encodePositionSync(PLAYER_SERIAL, teleportPos, 1050);
      GameHandler.checkAndDispatchAoiMovement(null, session, tpPkt, null, null);

      Signal lastSig = FairPlayReportBridge.lastSignal(session);
      check(!lastSig.allowedEvent(), "case1: teleport triggers non-OK fairplay signal (" + lastSig.kind() + ")");
      float[] polluted = session.scenePosition();
      check(
          polluted[0] == 5005.0f && polluted[2] == 5005.0f,
          "case1: VULN-2 confirmed - unguarded handler polluted scenePosition to (5005,0,5005)");

      StageCombatState room = new StageCombatState();
      boolean legacyAllowed = invokeLegacySixArgContactAllowed(room, session, NPC_SERIAL, 500.0);
      check(legacyAllowed, "case1: VULN-2 confirmed - legacy 6-arg path allowed spoofed hit");
    } finally {
      cleanupSession(session);
    }
  }

  /** 用例 2：第一层入站防污染守卫——enforceReports=false 下 DISCONTINUITY/SPEED/NaN/null 均拒绝污染 scenePosition。 */
  private static void verifyCase2InboundAntiPollutionGuard() {
    check(!FairPlayReportBridge.enforceReportsEnabled(), "case2: enforceReports remains false");
    check(!L058_PlayerOriginAuthorityGuard.shouldCommitScenePosition(null), "case2: null signal rejected");
    check(L058_PlayerOriginAuthorityGuard.shouldCommitScenePosition(Signal.OK), "case2: Signal.OK accepted");
    check(
        !L058_PlayerOriginAuthorityGuard.shouldCommitScenePosition(
            new Signal(Signal.Kind.DISCONTINUITY, 85, 6936.0, 200.0, false)),
        "case2: DISCONTINUITY rejected under enforceReports=false");
    check(
        !L058_PlayerOriginAuthorityGuard.shouldCommitScenePosition(
            new Signal(Signal.Kind.SPEED, 65, 2500.0, 600.0, false)),
        "case2: SPEED rejected under enforceReports=false");

    Session session = newCombatSession("l058-layer1-guard");
    try {
      float[] start = new float[] {100.0f, 0.0f, 100.0f};
      session.scenePosition(start);
      check(
          L058_PlayerOriginAuthorityGuard.evaluateInboundPosition(null, session, start, 1000L),
          "case2: initial anchor accepted");

      float[] teleport = new float[] {5005.0f, 0.0f, 5005.0f};
      boolean tpCommitted =
          L058_PlayerOriginAuthorityGuard.evaluateInboundPosition(null, session, teleport, 1050L);
      check(!tpCommitted, "case2: teleport packet blocked from committing scenePosition");
      float[] kept = session.scenePosition();
      check(kept[0] == 100.0f && kept[2] == 100.0f, "case2: scenePosition remained unpolluted at (100,0,100)");

      boolean nanCommitted =
          L058_PlayerOriginAuthorityGuard.evaluateInboundPosition(
              null, session, new float[] {Float.NaN, 0.0f, 100.0f}, 1100L);
      check(!nanCommitted, "case2: NaN coordinate blocked");
      check(session.scenePosition()[0] == 100.0f, "case2: scenePosition unchanged after NaN attempt");
    } finally {
      cleanupSession(session);
    }
  }

  /** 用例 3：第二层权威几何原点与穿墙阻挡——即使 scenePosition 被污染，命中原点仍强制使用 EncounterGeometry 并拦截超距/穿墙。 */
  private static void verifyCase3AuthoritativeGeometryAndWallOcclusion() {
    Session session = newCombatSession("l058-layer2-geom");
    try {
      EncounterGeometry geometry = new EncounterGeometry();
      long t0 = 10_000_000_000L;
      float[] start = new float[] {100.0f, 0.0f, 100.0f};
      float[] step = new float[] {110.0f, 0.0f, 100.0f};
      float[] spoofed = new float[] {5005.0f, 0.0f, 5005.0f};

      session.scenePosition(start);
      observeSync(geometry, session, start, 1000, t0);
      observeSync(geometry, session, step, 1050, t0 + 100_000_000L);
      observeSync(geometry, session, spoofed, 1100, t0 + 150_000_000L);

      Vec geomOrigin = geometry.latestAcceptedPosition(t0 + 200_000_000L, MAX_AGE_NANOS);
      check(geomOrigin != null && Math.abs(geomOrigin.x() - 110.0) < 1e-6, "case3: geometry retained (110,0,100)");

      Vec resolved = L058_PlayerOriginAuthorityGuard.resolveCombatOrigin(geomOrigin, spoofed, true);
      check(resolved != null && Math.abs(resolved.x() - 110.0) < 1e-6, "case3: combat origin ignored polluted scenePos");
      check(
          !L058_PlayerOriginAuthorityGuard.isProjectileContactAuthorized(
              resolved, new Vec(5005.0, 0.0, 5005.0), DEFAULT_RANGE, null),
          "case3: distant hit blocked by authoritative geometry origin");

      ServerPhysicsWorld walledWorld = wallWorld(250.0, 260.0);
      Vec wallOrigin =
          L058_PlayerOriginAuthorityGuard.resolveCombatOrigin(
              geomOrigin, new float[] {390.0f, 0.0f, 100.0f}, true);
      check(
          !L058_PlayerOriginAuthorityGuard.isProjectileContactAuthorized(
              wallOrigin, new Vec(400.0, 0.0, 100.0), DEFAULT_RANGE, walledWorld),
          "case3: wall-occluded hit blocked despite polluted fallback scenePosition");

      verifyFailClosedAndFallback(geometry, t0, spoofed);
    } finally {
      cleanupSession(session);
    }
  }

  private static void verifyFailClosedAndFallback(
      EncounterGeometry geometry, long t0, float[] spoofed) {
    Vec staleGeom = geometry.latestAcceptedPosition(t0 + 5_000_000_000L, MAX_AGE_NANOS);
    check(staleGeom == null, "case3: stale geometry returns null");
    check(
        L058_PlayerOriginAuthorityGuard.resolveCombatOrigin(null, spoofed, true) == null,
        "case3: failClosed=true rejects missing geometry");
    Vec fallbackOk =
        L058_PlayerOriginAuthorityGuard.resolveCombatOrigin(null, new float[] {120.0f, 0.0f, 100.0f}, false);
    check(fallbackOk != null && fallbackOk.x() == 120.0, "case3: failClosed=false allows finite non-zero fallback");
    check(
        L058_PlayerOriginAuthorityGuard.resolveCombatOrigin(null, new float[] {0.0f, 0.0f, 0.0f}, false) == null,
        "case3: failClosed=false still rejects (0,0,0) zero fallback");
  }

  /** 用例 4：合法连续移动、过门切扇区与复活币复活锚点重置 100% 放行，零误拦截。 */
  private static void verifyCase4LegitimateMoveSectorWarpAndRebirth() {
    Session session = newCombatSession("l058-legit-flow");
    try {
      EncounterGeometry geometry = new EncounterGeometry();
      ServerPhysicsWorld walledWorld = wallWorld(250.0, 260.0);
      long now = 20_000_000_000L;
      float[] pos0 = new float[] {100.0f, 0.0f, 100.0f};
      session.scenePosition(pos0);
      check(
          L058_PlayerOriginAuthorityGuard.evaluateInboundPosition(null, session, pos0, 1000L),
          "case4: legitimate start position accepted");
      observeSync(geometry, session, pos0, 1000, now);

      float[] pos1 = new float[] {130.0f, 0.0f, 100.0f};
      now += 200_000_000L;
      check(
          L058_PlayerOriginAuthorityGuard.evaluateInboundPosition(null, session, pos1, 1200L),
          "case4: legitimate continuous movement accepted");
      observeSync(geometry, session, pos1, 1200, now);

      Vec walkOrigin =
          L058_PlayerOriginAuthorityGuard.resolveCombatOrigin(
              geometry.latestAcceptedPosition(now, MAX_AGE_NANOS), session.scenePosition(), true);
      check(
          L058_PlayerOriginAuthorityGuard.isProjectileContactAuthorized(
              walkOrigin, new Vec(200.0, 0.0, 100.0), DEFAULT_RANGE, walledWorld),
          "case4: in-range clear-LOS hit allowed");

      verifyAnchorResetAndHit(
          session, geometry, new float[] {8000.0f, 0.0f, 8000.0f}, 25.0f, 150.0, 1400, now + 100_000_000L, "sector");
      verifyAnchorResetAndHit(
          session, geometry, new float[] {3200.0f, 0.0f, 3200.0f}, 20.0f, 100.0, 2000, now + 500_000_000L, "rebirth");
    } finally {
      cleanupSession(session);
    }
  }

  private static void verifyAnchorResetAndHit(
      Session session,
      EncounterGeometry geometry,
      float[] anchor,
      float stepX,
      double targetOffsetX,
      int clientTs,
      long now,
      String phase) {
    check(
        L058_PlayerOriginAuthorityGuard.resetAuthoritativeAnchor(session, geometry, anchor, FORWARD_DIR),
        "case4: " + phase + " anchor reset succeeded");
    observeSync(geometry, session, anchor, clientTs, now);

    float[] nextStep = new float[] {anchor[0] + stepX, anchor[1], anchor[2]};
    long stepNow = now + 200_000_000L;
    check(
        L058_PlayerOriginAuthorityGuard.evaluateInboundPosition(null, session, nextStep, clientTs + 200L),
        "case4: movement after " + phase + " accepted without false positive");
    observeSync(geometry, session, nextStep, clientTs + 200, stepNow);

    Vec origin =
        L058_PlayerOriginAuthorityGuard.resolveCombatOrigin(
            geometry.latestAcceptedPosition(stepNow, MAX_AGE_NANOS), session.scenePosition(), true);
    Vec target = new Vec(anchor[0] + targetOffsetX, anchor[1], anchor[2]);
    check(
        L058_PlayerOriginAuthorityGuard.isProjectileContactAuthorized(origin, target, DEFAULT_RANGE, null),
        "case4: combat hit after " + phase + " allowed");
  }

  /** 用例 5：确定性种子模糊测试——200 轮随机瞬移/超速/穿墙/合法位移验证 0% 绕过率与 0% 误杀率。 */
  private static void verifyCase5DeterministicFuzzSuite() {
    Random rng = new Random(0x58_CAFE_BABEL);
    ServerPhysicsWorld walledWorld = wallWorld(500.0, 520.0);
    int[] counts = new int[3];
    for (int round = 0; round < 200; round++) {
      runFuzzRound(round, rng, walledWorld, counts);
    }
    check(counts[0] == 200, "case5: fuzz legit movement pass rate 200/200 (got " + counts[0] + ")");
    check(counts[1] == 200, "case5: fuzz teleport block rate 200/200 (got " + counts[1] + ")");
    check(counts[2] == 200, "case5: fuzz wall-occlusion block rate 200/200 (got " + counts[2] + ")");
  }

  private static void runFuzzRound(
      int round, Random rng, ServerPhysicsWorld walledWorld, int[] counts) {
    Session session = newCombatSession("l058-fuzz-" + round);
    try {
      EncounterGeometry geometry = new EncounterGeometry();
      long now = 50_000_000_000L + round * 1_000_000_000L;
      float baseX = 100.0f + rng.nextFloat() * 150.0f;
      float baseZ = 100.0f + rng.nextFloat() * 150.0f;
      float[] start = new float[] {baseX, 0.0f, baseZ};
      session.scenePosition(start);
      L058_PlayerOriginAuthorityGuard.evaluateInboundPosition(null, session, start, 1000L);
      observeSync(geometry, session, start, 1000, now);

      float[] legalStep = new float[] {baseX + 20.0f, 0.0f, baseZ};
      now += 200_000_000L;
      if (L058_PlayerOriginAuthorityGuard.evaluateInboundPosition(null, session, legalStep, 1200L)) {
        counts[0]++;
      }
      observeSync(geometry, session, legalStep, 1200, now);

      float tpX = 3500.0f + rng.nextFloat() * 4000.0f;
      float tpZ = 3500.0f + rng.nextFloat() * 4000.0f;
      float[] tpPos = new float[] {tpX, 0.0f, tpZ};
      boolean committed =
          L058_PlayerOriginAuthorityGuard.evaluateInboundPosition(null, session, tpPos, 1250L);
      observeSync(geometry, session, tpPos, 1250, now + 50_000_000L);

      Vec origin =
          L058_PlayerOriginAuthorityGuard.resolveCombatOrigin(
              geometry.latestAcceptedPosition(now + 60_000_000L, MAX_AGE_NANOS), tpPos, true);
      boolean distantHit =
          L058_PlayerOriginAuthorityGuard.isProjectileContactAuthorized(
              origin, new Vec(tpX, 0.0, tpZ), DEFAULT_RANGE, null);
      if (!committed && !distantHit) {
        counts[1]++;
      }
      if (!L058_PlayerOriginAuthorityGuard.isProjectileContactAuthorized(
          origin, new Vec(650.0, 0.0, baseZ), DEFAULT_RANGE, walledWorld)) {
        counts[2]++;
      }
    } finally {
      cleanupSession(session);
    }
  }

  private static Session newCombatSession(String id) {
    Session s = new Session(id, null, null);
    s.characterId(5801);
    s.account("l058_tester");
    s.playerSerial(PLAYER_SERIAL);
    s.villageEntry(false);
    s.identityFrameSent(true);
    s.sceneDirection(FORWARD_DIR);
    s.combatPlayerHp(1000.0);
    return s;
  }

  private static void cleanupSession(Session session) {
    P12CombatReports.clearState(session);
    FairPlayReportBridge.clear(session);
  }

  private static void observeSync(
      EncounterGeometry geometry, Session session, float[] pos, int clientTs, long nowNanos) {
    Packet pkt = VillagePositionStream.encodePositionSync(PLAYER_SERIAL, pos, clientTs);
    geometry.observe(session, pkt, nowNanos);
  }

  private static ServerPhysicsWorld wallWorld(double minX, double maxX) {
    SweptColliderCCD.Box wall =
        new SweptColliderCCD.Box(1, new Vec(minX, -50.0, -500.0), new Vec(maxX, 500.0, 500.0));
    return new ServerPhysicsWorld(true, List.of(wall), List.of(), false, ignored -> {});
  }

  private static boolean invokeLegacySixArgContactAllowed(
      StageCombatState room, Session session, int npcSerial, double damage) throws Exception {
    Class<?> contactClass = Class.forName("org.jfzr.protocol.StageProjectileContact");
    Method m =
        contactClass.getDeclaredMethod(
            "projectileContactAllowed",
            StageCombatState.class,
            Session.class,
            boolean.class,
            int.class,
            double.class,
            String.class);
    m.setAccessible(true);
    return (boolean) m.invoke(null, room, session, true, npcSerial, damage, null);
  }

  private static void restoreProperty(String key, String value) {
    if (value == null) {
      System.clearProperty(key);
    } else {
      System.setProperty(key, value);
    }
  }

  private static void check(boolean condition, String label) {
    if (!condition) {
      throw new AssertionError("FAILED: " + label);
    }
    System.out.println("PASS: " + label);
  }
}
