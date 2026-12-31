// 【模块职责】正向回归验证 VULN-2 主路径闭合，并验证 L058_TargetRangeFailClosedGuard 的下游 fail-closed 拦截与合法命中放行。
// 【上游入口与下游输出】直接覆盖 StageProjectileContact、StageTargetDamage、GameHandler、EncounterGeometry 与 L058_TargetRangeFailClosedGuard。
// 【线程模型与不变量】单线程隔离会话与房间状态；退出前恢复 jfzr.p9.enforceReports 系统属性并清理 FairPlay 缓存，不污染后续用例。
// 【安全修改指南（供人类与轻量 AI 阅读）】编译服务端与测试类后运行 main 方法，确认 4 组用例全部通过且退出码为 0。

package org.jfzr.redteam.fuzz;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import org.jfzr.combat.EncounterGeometry;
import org.jfzr.fairplay.FairPlayReportBridge;
import org.jfzr.fairplay.Signal;
import org.jfzr.feature.P12CombatReports;
import org.jfzr.handler.GameHandler;
import org.jfzr.net.aoi.VillagePositionStream;
import org.jfzr.physics.Vec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.StageCombatState;
import org.jfzr.redteam.guards.L058_TargetRangeFailClosedGuard;
import org.jfzr.redteam.guards.L058_TargetRangeFailClosedGuard.RangeDecision;
import org.jfzr.redteam.guards.L058_TargetRangeFailClosedGuard.RejectReason;
import org.jfzr.session.Session;

public final class L058_ProjectileOriginFailClosedTest {
  private static final int PLAYER_SERIAL = 8058;
  private static final int NPC_SERIAL = 9058;
  private static final double TARGET_DAMAGE_MAX_RANGE = 4000.0;
  private static final double TARGET_DAMAGE_MAX_SPEED = 1200.0;
  private static final long TARGET_DAMAGE_LATENCY_MS = 300L;
  private static final float[] FORWARD_DIR = new float[] {1.0f, 0.0f, 0.0f};

  public static void main(String[] args) throws Exception {
    String prevEnforce = System.getProperty(FairPlayReportBridge.ENFORCE_REPORTS_PROP);
    try {
      System.clearProperty(FairPlayReportBridge.ENFORCE_REPORTS_PROP);
      verifyCase1Vuln2MainPathClosed();
      verifyCase2TargetDamageFailOpenAndGuardBlock();
      verifyCase3RosterFallbackAndMissingTargetFailClosed();
      verifyCase4LegitimateMeleeAndRangedControls();
      System.out.println("ALL L058_ProjectileOriginFailClosedTest CHECKS PASSED");
    } finally {
      restoreProperty(FairPlayReportBridge.ENFORCE_REPORTS_PROP, prevEnforce);
    }
  }

  /** 用例 1：正向断言主干 StageProjectileContact.projectileContactAllowed 在 enforceReports=false 下阻断 (5005,0,5005) 瞬移命中。 */
  private static void verifyCase1Vuln2MainPathClosed() throws Exception {
    check(!FairPlayReportBridge.enforceReportsEnabled(), "case1: enforceReports defaults to false");
    Session session = newCombatSession("l058-vuln2-positive");
    try {
      float[] realOrigin = new float[] {100.0f, 0.0f, 100.0f};
      float[] legalStep = new float[] {110.0f, 0.0f, 100.0f};
      float[] teleportPos = new float[] {5005.0f, 0.0f, 5005.0f};
      session.scenePosition(realOrigin);
      session.lootPosition(NPC_SERIAL, teleportPos);

      StageCombatState anchoredRoom = new StageCombatState();
      EncounterGeometry anchoredGeometry = geometryOf(anchoredRoom);
      long now = System.nanoTime();
      Packet anchorPkt = VillagePositionStream.encodePositionSync(PLAYER_SERIAL, realOrigin, 1000);
      Packet stepPkt = VillagePositionStream.encodePositionSync(PLAYER_SERIAL, legalStep, 1025);
      anchoredGeometry.observe(session, anchorPkt, now - 150_000_000L);
      anchoredGeometry.observe(session, stepPkt, now - 50_000_000L);

      GameHandler.checkAndDispatchAoiMovement(null, session, anchorPkt, null, null);
      Packet tpPkt = VillagePositionStream.encodePositionSync(PLAYER_SERIAL, teleportPos, 1050);
      GameHandler.checkAndDispatchAoiMovement(null, session, tpPkt, null, null);
      anchoredGeometry.observe(session, tpPkt, now);

      Signal lastSig = FairPlayReportBridge.lastSignal(session);
      check(!lastSig.allowedEvent(), "case1: teleport produces non-OK fairplay signal");
      check(
          session.scenePosition()[0] == 5005.0f && session.scenePosition()[2] == 5005.0f,
          "case1: scenePosition polluted under enforceReports=false");

      StageCombatState emptyRoom = new StageCombatState();
      boolean blockedNoGeom = invokeSixArgContactAllowed(emptyRoom, session, NPC_SERIAL, 500.0);
      check(!blockedNoGeom, "case1: projectileContactAllowed fail-closed when geometry empty");

      boolean blockedAnchored =
          invokeSevenArgContactAllowed(anchoredRoom, session, NPC_SERIAL, 500.0, now);
      check(!blockedAnchored, "case1: projectileContactAllowed blocks (5005,0,5005) teleport spoof");
    } finally {
      cleanupSession(session);
    }
  }

  /** 用例 2：复现 StageTargetDamage.withinAuthoritativeRange 下游 fail-open，并验证胶囊 fail-closed 阻断与诊断原因。 */
  private static void verifyCase2TargetDamageFailOpenAndGuardBlock() throws Exception {
    Session session = newCombatSession("l058-target-damage-failopen");
    try {
      StageCombatState room = new StageCombatState();
      float[] teleportPos = new float[] {5005.0f, 0.0f, 5005.0f};
      session.scenePosition(teleportPos);
      session.lootPosition(NPC_SERIAL, teleportPos);

      boolean baselineSceneFallback =
          invokeStageTargetDamageWithinRange(room, session, NPC_SERIAL, PLAYER_SERIAL);
      check(
          baselineSceneFallback,
          "case2: baseline StageTargetDamage falls back to polluted scenePosition (fail-open)");

      boolean baselineNullTarget =
          invokeStageTargetDamageWithinRange(room, session, NPC_SERIAL + 1, PLAYER_SERIAL);
      check(
          baselineNullTarget,
          "case2: baseline StageTargetDamage returns true on null targetPos (fail-open)");

      check(
          L058_TargetRangeFailClosedGuard.resolveAuthoritativeOriginFailClosed(null) == null,
          "case2: guard never falls back when authoritativeOrigin is null");
      verifyTargetRangeGuardRejections();
    } finally {
      cleanupSession(session);
    }
  }

  private static void verifyTargetRangeGuardRejections() {
    RangeDecision missingOrigin =
        L058_TargetRangeFailClosedGuard.evaluateAuthoritativeRangeFailClosed(
            null,
            new Vec(5005.0, 0.0, 5005.0),
            TARGET_DAMAGE_MAX_RANGE,
            TARGET_DAMAGE_MAX_SPEED,
            TARGET_DAMAGE_LATENCY_MS);
    check(!missingOrigin.allowed(), "case2: guard rejects null authoritativeOrigin");
    check(
        missingOrigin.reason() == RejectReason.MISSING_AUTHORITATIVE_ORIGIN,
        "case2: explicit reason MISSING_AUTHORITATIVE_ORIGIN");

    RangeDecision missingTarget =
        L058_TargetRangeFailClosedGuard.evaluateAuthoritativeRangeFailClosed(
            new Vec(100.0, 0.0, 100.0),
            null,
            TARGET_DAMAGE_MAX_RANGE,
            TARGET_DAMAGE_MAX_SPEED,
            TARGET_DAMAGE_LATENCY_MS);
    check(!missingTarget.allowed(), "case2: guard rejects null targetPos");
    check(
        missingTarget.reason() == RejectReason.MISSING_TARGET_POSITION,
        "case2: explicit reason MISSING_TARGET_POSITION");

    RangeDecision outOfRange =
        L058_TargetRangeFailClosedGuard.evaluateAuthoritativeRangeFailClosed(
            new Vec(100.0, 0.0, 100.0),
            new Vec(5005.0, 0.0, 5005.0),
            TARGET_DAMAGE_MAX_RANGE,
            TARGET_DAMAGE_MAX_SPEED,
            TARGET_DAMAGE_LATENCY_MS);
    check(!outOfRange.allowed(), "case2: guard rejects distant teleport target");
    check(
        outOfRange.reason() == RejectReason.OUT_OF_RANGE,
        "case2: explicit reason OUT_OF_RANGE");

    boolean invalidParams =
        L058_TargetRangeFailClosedGuard.withinAuthoritativeRangeFailClosed(
            new Vec(100.0, 0.0, 100.0),
            new Vec(120.0, 0.0, 100.0),
            Double.NaN,
            TARGET_DAMAGE_MAX_SPEED,
            TARGET_DAMAGE_LATENCY_MS);
    check(!invalidParams, "case2: guard rejects NaN range parameter fail-closed");
  }

  /** 用例 3：验证 lootPosition==null 回退 roster.lastValidPositions 执行 350.0 近战拦截，以及双缺/非有限坐标 fail-closed。 */
  private static void verifyCase3RosterFallbackAndMissingTargetFailClosed() {
    Vec playerOrigin = new Vec(100.0, 0.0, 100.0);
    Vec rosterFarNpc = new Vec(600.0, 0.0, 100.0);

    Vec preferLoot =
        L058_TargetRangeFailClosedGuard.resolveTargetPositionWithRosterFallback(
            new float[] {220.0f, 0.0f, 100.0f}, rosterFarNpc);
    check(
        preferLoot != null && Math.abs(preferLoot.x() - 220.0) < 1e-6,
        "case3: finite lootPos takes priority over roster fallback");

    Vec fallbackTarget =
        L058_TargetRangeFailClosedGuard.resolveTargetPositionWithRosterFallback(null, rosterFarNpc);
    check(
        fallbackTarget != null && Math.abs(fallbackTarget.x() - 600.0) < 1e-6,
        "case3: null lootPos falls back to authoritative roster lastValidPos");
    check(
        !L058_TargetRangeFailClosedGuard.withinUnregisteredMeleeRangeFailClosed(
            playerOrigin,
            fallbackTarget,
            L058_TargetRangeFailClosedGuard.DEFAULT_UNREGISTERED_MELEE_RANGE),
        "case3: fallback target at 500.0 distance rejected by 350.0 melee cap");

    Vec bothMissing =
        L058_TargetRangeFailClosedGuard.resolveTargetPositionWithRosterFallback(null, (Vec) null);
    check(bothMissing == null, "case3: both lootPos and rosterLastValidPos missing returns null");
    check(
        !L058_TargetRangeFailClosedGuard.withinUnregisteredMeleeRangeFailClosed(
            playerOrigin,
            bothMissing,
            L058_TargetRangeFailClosedGuard.DEFAULT_UNREGISTERED_MELEE_RANGE),
        "case3: null resolved target fails closed instead of skipping melee check");

    Vec nanLoot =
        L058_TargetRangeFailClosedGuard.resolveTargetPositionWithRosterFallback(
            new float[] {Float.NaN, 0.0f, 100.0f}, rosterFarNpc);
    check(nanLoot == null, "case3: non-finite NaN lootPos rejected fail-closed");

    Vec infLoot =
        L058_TargetRangeFailClosedGuard.resolveTargetPositionWithRosterFallback(
            new float[] {Float.POSITIVE_INFINITY, 0.0f, 100.0f}, rosterFarNpc);
    check(infLoot == null, "case3: non-finite Infinity lootPos rejected fail-closed");
  }

  /** 用例 4：阴性对照——合法近战、首帧无 lootPos 但有 roster 出生点的近战与合法远程命中全部放行，零误杀。 */
  private static void verifyCase4LegitimateMeleeAndRangedControls() throws Exception {
    Session session = newCombatSession("l058-legit-controls");
    try {
      StageCombatState room = new StageCombatState();
      long now = System.nanoTime();
      float[] playerPos = new float[] {100.0f, 0.0f, 100.0f};
      float[] playerStep = new float[] {105.0f, 0.0f, 100.0f};
      float[] meleeNpcPos = new float[] {250.0f, 0.0f, 100.0f};
      float[] rangedNpcPos = new float[] {1200.0f, 0.0f, 100.0f};

      session.scenePosition(playerPos);
      EncounterGeometry geometry = geometryOf(room);
      Packet anchorPkt = VillagePositionStream.encodePositionSync(PLAYER_SERIAL, playerPos, 1000);
      Packet stepPkt = VillagePositionStream.encodePositionSync(PLAYER_SERIAL, playerStep, 1050);
      geometry.observe(session, anchorPkt, now - 100_000_000L);
      geometry.observe(session, stepPkt, now);

      session.lootPosition(NPC_SERIAL, meleeNpcPos);
      boolean meleeMainAllowed =
          invokeSevenArgContactAllowed(room, session, NPC_SERIAL, 350.0, now);
      check(meleeMainAllowed, "case4: legitimate melee hit allowed by StageProjectileContact");

      Vec authoritativeOrigin = geometry.latestAcceptedPosition(now, 2_000_000_000L);
      Vec firstFrameMelee =
          L058_TargetRangeFailClosedGuard.resolveTargetPositionWithRosterFallback(
              null, meleeNpcPos);
      check(
          L058_TargetRangeFailClosedGuard.withinUnregisteredMeleeRangeFailClosed(
              authoritativeOrigin,
              firstFrameMelee,
              L058_TargetRangeFailClosedGuard.DEFAULT_UNREGISTERED_MELEE_RANGE),
          "case4: first-frame melee with null lootPos and valid roster fallback allowed");

      session.lootPosition(NPC_SERIAL, rangedNpcPos);
      boolean rangedMainAllowed =
          invokeSevenArgContactAllowed(room, session, NPC_SERIAL, 600.0, now);
      check(rangedMainAllowed, "case4: legitimate ranged hit allowed by StageProjectileContact");

      RangeDecision rangedGuard =
          L058_TargetRangeFailClosedGuard.evaluateAuthoritativeRangeFailClosed(
              authoritativeOrigin,
              new Vec(1200.0, 0.0, 100.0),
              TARGET_DAMAGE_MAX_RANGE,
              TARGET_DAMAGE_MAX_SPEED,
              TARGET_DAMAGE_LATENCY_MS);
      check(
          rangedGuard.allowed() && rangedGuard.reason() == RejectReason.OK,
          "case4: legitimate ranged hit allowed by L058_TargetRangeFailClosedGuard");
    } finally {
      cleanupSession(session);
    }
  }

  private static Session newCombatSession(String id) {
    Session s = new Session(id, null, null);
    s.characterId(5802);
    s.account("l058_failclosed_tester");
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

  private static EncounterGeometry geometryOf(StageCombatState room) throws Exception {
    Field field = StageCombatState.class.getDeclaredField("geometry");
    field.setAccessible(true);
    return (EncounterGeometry) field.get(room);
  }

  private static boolean invokeSixArgContactAllowed(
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

  private static boolean invokeSevenArgContactAllowed(
      StageCombatState room, Session session, int npcSerial, double damage, long now)
      throws Exception {
    Class<?> contactClass = Class.forName("org.jfzr.protocol.StageProjectileContact");
    Method m =
        contactClass.getDeclaredMethod(
            "projectileContactAllowed",
            StageCombatState.class,
            Session.class,
            boolean.class,
            int.class,
            double.class,
            String.class,
            long.class);
    m.setAccessible(true);
    return (boolean) m.invoke(null, room, session, true, npcSerial, damage, null, now);
  }

  private static boolean invokeStageTargetDamageWithinRange(
      StageCombatState room, Session session, int targetSerial, int attackerSerial)
      throws Exception {
    Class<?> damageClass = Class.forName("org.jfzr.protocol.StageTargetDamage");
    Method m =
        damageClass.getDeclaredMethod(
            "withinAuthoritativeRange",
            StageCombatState.class,
            Session.class,
            int.class,
            int.class);
    m.setAccessible(true);
    return (boolean) m.invoke(null, room, session, targetSerial, attackerSerial);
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
