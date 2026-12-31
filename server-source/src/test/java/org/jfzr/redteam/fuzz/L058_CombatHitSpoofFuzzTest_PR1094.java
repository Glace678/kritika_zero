// 【模块职责】对 L058_HitRateAndAuditGuard 执行红队模糊与回归验证，覆盖全图 32 目标秒杀、合法聚怪 AoE 与受击掉包免伤风控闭环。
// 【上游入口与下游输出】独立 main 入口运行；校验 L058_HitRateAndAuditGuard 与 FairPlayEnforcementEngine 的拦截率与 0 误报率。
// 【线程模型与不变量】纯内存确定性随机种子测试，不写数据库、不触碰存量生产文件。
// 【安全修改指南（供人类与轻量 AI 阅读）】新增攻击画像或调整宽限窗口时，同步补充断言并保持 100% 拦截率与 0% 误报率。

package org.jfzr.redteam.fuzz;

import java.util.HashMap;
import java.util.Map;
import java.util.Random;
import org.jfzr.combat.HitFeedbackValidator;
import org.jfzr.fairplay.FairPlayEnforcementEngine;
import org.jfzr.fairplay.Signal;
import org.jfzr.handler.CombatActionRouter;
import org.jfzr.physics.Vec;
import org.jfzr.protocol.StageCombatState;
import org.jfzr.redteam.guards.L058_HitRateAndAuditGuard;
import org.jfzr.redteam.guards.L058_HitRateAndAuditGuard.AttackProfile;
import org.jfzr.redteam.guards.L058_HitRateAndAuditGuard.AuditEnforcementResult;
import org.jfzr.redteam.guards.L058_HitRateAndAuditGuard.HitFilterResult;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class L058_CombatHitSpoofFuzzTest_PR1094 {
  private static final int HEADER_BYTES = 8;
  private static final int ENTRY_BYTES = 109;
  private static final int TAIL_BYTES = 3;
  private static int assertions;

  private L058_CombatHitSpoofFuzzTest_PR1094() {}

  public static void main(String[] args) {
    testFullMap32TargetDispersedFuzz();
    testSlidingWindowMultiPacketBurst();
    testPartialOutlierStripping();
    testLegitimateGroupedAoeZeroFalsePositive();
    testSingleTarget100msCadencePreserved();
    testHitDropInvincibilityFairPlayEscalation();
    testDodgeSuperArmorGraceZeroFalsePositive();
    System.out.println("L058_CombatHitSpoofFuzzTest PASSED (" + assertions + " assertions)");
  }

  private static void testFullMap32TargetDispersedFuzz() {
    Random rng = new Random(0x582026L);
    int rounds = 50;
    int interceptedRounds = 0;

    for (int r = 0; r < rounds; r++) {
      Session session = newSession("l058-fuzz-" + r, 1001, 5000 + r);
      int[] targets = new int[CombatActionRouter.MAX_HITS_PER_PACKET];
      Map<Integer, Vec> positions = new HashMap<>();
      for (int i = 0; i < targets.length; i++) {
        int serial = 2001 + i;
        targets[i] = serial;
        double x = (rng.nextDouble() - 0.5) * 120.0;
        double z = (rng.nextDouble() - 0.5) * 120.0;
        positions.put(serial, new Vec(x, 0.0, z));
      }
      byte[] body = buildProjectileHitBody(1001, targets);
      HitFilterResult result =
          L058_HitRateAndAuditGuard.evaluateProjectileHitPacket(
              session, body, AttackProfile.SKILL_AOE, positions, 1_000_000_000L + r * 1_000L);

      check(result.intercepted(), "32 dispersed targets must be intercepted round=" + r);
      check(result.keptHits() == 0, "full-map dispersed burst fails closed with 0 kept hits");
      check(
          StageCombatState.readU32Static(result.filteredBody(), 4) == 0,
          "repacked wire packet count must be 0");
      check(result.signal().kind() == Signal.Kind.RANGE, "signal kind must be RANGE");
      check(result.signal().hard(), "full-map 32-target burst must emit hard signal");
      check(
          result.clusterDiameter() > AttackProfile.SKILL_AOE.maxClusterDiameter(),
          "observed cluster diameter must exceed skill limit");

      FairPlayEnforcementEngine engine =
          new FairPlayEnforcementEngine(FairPlayEnforcementEngine.Policy.standard());
      FairPlayEnforcementEngine.Decision decision =
          engine.assessMonotonic(session.characterId(), 10_000L + r, result.signal());
      check(!decision.accept(), "FairPlay must reject full-map burst signal");
      check(
          decision.grade() == FairPlayEnforcementEngine.Grade.AUTO_SUSPEND,
          "hard full-map burst reaches AUTO_SUSPEND floor");

      L058_HitRateAndAuditGuard.clearSession(session);
      interceptedRounds++;
    }
    check(interceptedRounds == rounds, "100% interception rate on 32-target full-map fuzz");
  }

  private static void testSlidingWindowMultiPacketBurst() {
    Session session = newSession("l058-window", 1001, 6001);
    long t0 = 2_000_000_000L;
    Map<Integer, Vec> clustered = new HashMap<>();
    for (int i = 0; i < 32; i++) {
      clustered.put(3001 + i, new Vec((i % 4) * 0.8, 0.0, (i / 4) * 0.4));
    }

    int totalKept = 0;
    boolean sawRateSignal = false;
    for (int pkt = 0; pkt < 4; pkt++) {
      int[] batch = new int[8];
      for (int i = 0; i < 8; i++) {
        batch[i] = 3001 + pkt * 8 + i;
      }
      byte[] body = buildProjectileHitBody(1001, batch);
      HitFilterResult res =
          L058_HitRateAndAuditGuard.evaluateProjectileHitPacket(
              session, body, AttackProfile.SKILL_AOE, clustered, t0 + pkt * 10_000_000L);
      totalKept += res.keptHits();
      if (!res.signal().allowedEvent() && res.signal().kind() == Signal.Kind.RATE) {
        sawRateSignal = true;
      }
    }
    check(
        totalKept == AttackProfile.SKILL_AOE.maxTargetsPerWindow(),
        "100ms sliding window caps cross-target hits to profile maxTargetsPerWindow");
    check(sawRateSignal, "exceeding 100ms sliding window emits RATE signal");
    L058_HitRateAndAuditGuard.clearSession(session);
  }

  private static void testPartialOutlierStripping() {
    Session session = newSession("l058-outlier", 1001, 6002);
    int[] targets = {4001, 4002, 4003, 4004, 4005};
    Map<Integer, Vec> positions = new HashMap<>();
    positions.put(4001, new Vec(0.0, 0.0, 0.0));
    positions.put(4002, new Vec(1.5, 0.0, 0.5));
    positions.put(4003, new Vec(2.0, 0.0, -1.0));
    positions.put(4004, new Vec(-1.0, 0.0, 1.0));
    positions.put(4005, new Vec(45.0, 0.0, 45.0));

    byte[] body = buildProjectileHitBody(1001, targets);
    HitFilterResult res =
        L058_HitRateAndAuditGuard.evaluateProjectileHitPacket(
            session, body, AttackProfile.SKILL_AOE, positions, 3_000_000_000L);
    check(res.intercepted(), "packet with distant outlier must be intercepted");
    check(res.keptHits() == 4, "clustered 4 targets kept while distant outlier stripped");
    check(res.signal().kind() == Signal.Kind.RANGE, "outlier stripping emits RANGE signal");
    check(!res.signal().hard(), "single outlier emits non-hard RANGE signal");
    L058_HitRateAndAuditGuard.clearSession(session);
  }

  private static void testLegitimateGroupedAoeZeroFalsePositive() {
    verifyProfilePass("l058-melee", AttackProfile.BASIC_MELEE, 6, 4.0, 6101);
    verifyProfilePass("l058-skill", AttackProfile.SKILL_AOE, 16, 10.0, 6102);
    verifyProfilePass("l058-awake", AttackProfile.AWAKENING_ULTIMATE, 24, 15.0, 6103);
  }

  private static void verifyProfilePass(
      String id, AttackProfile profile, int targetCount, double clusterSpan, int charId) {
    Session session = newSession(id, 1001, charId);
    int[] targets = new int[targetCount];
    Map<Integer, Vec> positions = new HashMap<>();
    double radius = clusterSpan * 0.45;
    for (int i = 0; i < targetCount; i++) {
      int serial = 5001 + i;
      targets[i] = serial;
      double angle = (2.0 * Math.PI * i) / targetCount;
      positions.put(serial, new Vec(Math.cos(angle) * radius, 0.0, Math.sin(angle) * radius));
    }
    byte[] body = buildProjectileHitBody(1001, targets);
    HitFilterResult res =
        L058_HitRateAndAuditGuard.evaluateProjectileHitPacket(
            session, body, profile, positions, 4_000_000_000L);
    check(!res.intercepted(), profile + " legitimate grouped AoE must have 0 false positives");
    check(res.keptHits() == targetCount, profile + " must keep all grouped targets");
    check(res.filteredBody() == body, profile + " pass-through must return original buffer");
    check(res.signal().allowedEvent(), profile + " pass-through must return Signal.OK");
    L058_HitRateAndAuditGuard.clearSession(session);
  }

  private static void testSingleTarget100msCadencePreserved() {
    Session session = newSession("l058-cadence", 1001, 6201);
    byte[] single = buildProjectileHitBody(1001, new int[] {7001});
    Map<Integer, Vec> pos = Map.of(7001, new Vec(1.0, 0.0, 0.0));
    long t0 = 5_000_000_000L;

    HitFilterResult first =
        L058_HitRateAndAuditGuard.evaluateProjectileHitPacket(
            session, single, AttackProfile.BASIC_MELEE, pos, t0);
    check(!first.intercepted() && first.keptHits() == 1, "first hit allowed");

    HitFilterResult within =
        L058_HitRateAndAuditGuard.evaluateProjectileHitPacket(
            session,
            single,
            AttackProfile.BASIC_MELEE,
            pos,
            t0 + HitFeedbackValidator.BASIC_MIN_INTERVAL_NANOS - 1L);
    check(within.intercepted() && within.keptHits() == 0, "hit within 100ms throttled");

    HitFilterResult after =
        L058_HitRateAndAuditGuard.evaluateProjectileHitPacket(
            session,
            single,
            AttackProfile.BASIC_MELEE,
            pos,
            t0 + HitFeedbackValidator.BASIC_MIN_INTERVAL_NANOS);
    check(!after.intercepted() && after.keptHits() == 1, "hit at 100ms allowed");
    L058_HitRateAndAuditGuard.clearSession(session);
  }

  private static void testHitDropInvincibilityFairPlayEscalation() {
    Session session = newSession("l058-godmode", 1001, 7001);
    FairPlayEnforcementEngine engine =
        new FairPlayEnforcementEngine(FairPlayEnforcementEngine.Policy.standard());

    var snap1 = new CombatActionRouter.HitDropAuditSnapshot(1L, 12L, 0L, 6L);
    AuditEnforcementResult r1 =
        L058_HitRateAndAuditGuard.escalateHitDropAudit(session, snap1, engine, 10_000L);
    check(!r1.signal().allowedEvent(), "first hit-drop alert must produce FairPlay violation");
    check(r1.signal().kind() == Signal.Kind.HP, "hit-drop signal kind must be HP");
    check(r1.decision() != null && !r1.decision().accept(), "FairPlay decision must reject");
    check(
        r1.decision().grade() == FairPlayEnforcementEngine.Grade.CORRECT,
        "first alert reaches CORRECT grade");
    check(r1.blockOutgoingDamage(), "violation enables outgoing damage block");

    var snap2 = new CombatActionRouter.HitDropAuditSnapshot(2L, 28L, 0L, 12L);
    AuditEnforcementResult r2 =
        L058_HitRateAndAuditGuard.escalateHitDropAudit(session, snap2, engine, 20_000L);
    check(
        r2.decision().grade().ordinal() >= FairPlayEnforcementEngine.Grade.QUARANTINE.ordinal(),
        "second alert escalates to at least QUARANTINE");
    check(r2.blockOutgoingDamage(), "escalated violation keeps outgoing damage blocked");

    var snap3 = new CombatActionRouter.HitDropAuditSnapshot(3L, 45L, 0L, 18L);
    AuditEnforcementResult r3 =
        L058_HitRateAndAuditGuard.escalateHitDropAudit(session, snap3, engine, 30_000L);
    check(r3.signal().hard(), "third alert escalates to hard signal");
    check(
        r3.decision().grade() == FairPlayEnforcementEngine.Grade.AUTO_SUSPEND,
        "third alert reaches AUTO_SUSPEND");
    L058_HitRateAndAuditGuard.clearSession(session);
  }

  private static void testDodgeSuperArmorGraceZeroFalsePositive() {
    Session session = newSession("l058-dodge", 1001, 7002);
    FairPlayEnforcementEngine engine =
        new FairPlayEnforcementEngine(FairPlayEnforcementEngine.Policy.standard());

    for (int i = 0; i < 6; i++) {
      L058_HitRateAndAuditGuard.recordInvincibleFrame(session, 10_000L + i * 500L);
    }
    var dodgedSnap = new CombatActionRouter.HitDropAuditSnapshot(1L, 10L, 0L, 8L);
    AuditEnforcementResult graced =
        L058_HitRateAndAuditGuard.escalateHitDropAudit(session, dodgedSnap, engine, 13_000L);
    check(graced.appliedGraceWindows() == L058_HitRateAndAuditGuard.MAX_GRACE_WINDOWS, "grace capped");
    check(graced.effectiveUnreportedWindows() == 4L, "effective unreported subtracts bounded grace");
    check(graced.signal().allowedEvent(), "legitimate dodge i-frames produce 0 false positives");
    check(!graced.blockOutgoingDamage(), "legitimate dodge does not block outgoing damage");

    // Once grace TTL expires, sustained unreported attack windows trigger enforcement
    var expiredSnap = new CombatActionRouter.HitDropAuditSnapshot(1L, 20L, 0L, 7L);
    AuditEnforcementResult afterExpiry =
        L058_HitRateAndAuditGuard.escalateHitDropAudit(
            session, expiredSnap, engine, 13_000L + L058_HitRateAndAuditGuard.GRACE_TTL_MS + 1L);
    check(afterExpiry.appliedGraceWindows() == 0, "expired grace windows are pruned");
    check(!afterExpiry.signal().allowedEvent(), "sustained zero-hit after grace expiry triggers signal");
    check(afterExpiry.blockOutgoingDamage(), "after grace expiry outgoing damage is blocked");
    L058_HitRateAndAuditGuard.clearSession(session);
  }

  private static Session newSession(String id, int playerSerial, int characterId) {
    Session session = new Session(id, null, Stage.GAME);
    session.playerSerial(playerSerial);
    session.characterId(characterId);
    return session;
  }

  private static byte[] buildProjectileHitBody(int attackerSerial, int[] targetSerials) {
    byte[] body = new byte[HEADER_BYTES + targetSerials.length * ENTRY_BYTES + TAIL_BYTES];
    put32(body, 0, L058_HitRateAndAuditGuard.PROJECTILE_HIT_MAGIC);
    put32(body, 4, targetSerials.length);
    for (int i = 0; i < targetSerials.length; i++) {
      int offset = HEADER_BYTES + i * ENTRY_BYTES;
      body[offset] = (byte) (i + 1);
      put32(body, offset + 8, targetSerials[i]);
      put32(body, offset + 12, attackerSerial);
    }
    int tail = body.length - TAIL_BYTES;
    body[tail] = 0x11;
    body[tail + 1] = 0x22;
    body[tail + 2] = 0x33;
    return body;
  }

  private static void put32(byte[] out, int offset, int value) {
    out[offset] = (byte) (value & 0xFF);
    out[offset + 1] = (byte) ((value >>> 8) & 0xFF);
    out[offset + 2] = (byte) ((value >>> 16) & 0xFF);
    out[offset + 3] = (byte) ((value >>> 24) & 0xFF);
  }

  private static void check(boolean condition, String label) {
    assertions++;
    if (!condition) {
      throw new AssertionError("L058 assertion failed: " + label);
    }
  }
}
