// 【模块职责】双向实弹验证 L057_MobilityWindowBridgeGuard：原版闪避/位移/疾跑/击飞 0 误杀，无授权瞬移与过期超速 100% 检出 SPEED。
// 【上游入口与下游输出】构造 Netty EmbeddedChannel 会话驱动 L057_MobilityWindowBridgeGuard 与 FairPlayReportBridge，断言信号、接受结果与防续期上限。
// 【线程模型与不变量】单线程按确定性虚拟窗口时钟与真实步进执行；每条用例结束强制清理 FairPlayReportBridge 与胶囊状态。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整机动窗口阈值或 detectMicroTeleportSpike 参数后，须在 enforce=false/true 下复跑本测试。

package org.jfzr.redteam.fuzz;

import io.netty.channel.embedded.EmbeddedChannel;
import org.jfzr.fairplay.FairPlayReportBridge;
import org.jfzr.fairplay.Signal;
import org.jfzr.redteam.guards.L057_MobilityWindowBridgeGuard;
import org.jfzr.redteam.guards.L057_MobilityWindowBridgeGuard.ActionType;
import org.jfzr.redteam.guards.L057_MobilityWindowBridgeGuard.GrantResult;
import org.jfzr.redteam.guards.L057_MobilityWindowBridgeGuard.WindowDecision;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class L057_MobilityWindowFalsePositiveTest {
  private static final float DASH_STEP = 350.0f;

  private L057_MobilityWindowFalsePositiveTest() {}

  public static void main(String[] args) throws Exception {
    testProfileGravityAndBoundsInvariants();
    testAuthorizedTripleDashZeroFalsePositives();
    testUnauthorizedTripleMicroTeleportDetectsSpeed34();
    testExpiredWindowReclaimsAndDetectsSpeed34();
    testBlinkSingleUseAndSprintAndKnockbackProfiles();
    testAntiSpamCooldownAndBurstChainCap();
    testStageTransitionAndDeathRevokeResidualWindow();
    testShadowModeVsEnforceModeAcceptance();
    System.out.println("PASS: L057_MobilityWindowFalsePositiveTest (all 8 scenarios)");
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAIL: " + message);
    }
  }

  private static Session makeCombatSession(int charId) {
    EmbeddedChannel channel = new EmbeddedChannel();
    Session session = new Session("l057-mob-" + charId + "-" + System.nanoTime(), channel, Stage.GAME);
    session.characterId(charId);
    session.playerSerial(9000 + charId);
    session.identityFrameSent(true);
    session.villageEntry(false);
    session.combatPlayerHp(1000.0);
    session.currentStage("StageL057");
    session.combatSector("Sector1");
    session.scenePosition(new float[] {0f, 0f, 0f});
    FairPlayReportBridge.recordWarp(session, new float[] {0f, 0f, 0f});
    return session;
  }

  private static void cleanup(Session session) {
    L057_MobilityWindowBridgeGuard.clearWindow(session);
    FairPlayReportBridge.clear(session);
    ((EmbeddedChannel) session.channel()).finishAndReleaseAll();
  }

  private static void sleepMs(long ms) throws InterruptedException {
    Thread.sleep(ms);
  }

  private static void testProfileGravityAndBoundsInvariants() {
    for (ActionType type : ActionType.values()) {
      check(
          Double.compare(type.authority().gravity(), L057_MobilityWindowBridgeGuard.SCENE_GRAVITY)
              == 0,
          type + " must bind explicit 981.0 scene gravity");
      check(
          type.maxDurationMs() <= L057_MobilityWindowBridgeGuard.MAX_SINGLE_WINDOW_MS,
          type + " maxDurationMs must not exceed MAX_SINGLE_WINDOW_MS");
      check(
          type.defaultDurationMs() > 0L && type.defaultDurationMs() <= type.maxDurationMs(),
          type + " defaultDurationMs must be within (0, maxDurationMs]");
      check(type.cooldownMs() > 0L, type + " must define positive anti-spam cooldown");
    }
    System.out.println("PASS: profile gravity (981.0) and duration invariants");
  }

  /**
   * Positive scenario: granting DASH window allows 3 consecutive 350u vanilla dashes within 6s
   * with 0 alerts and 0 packet drops.
   */
  private static void testAuthorizedTripleDashZeroFalsePositives() throws Exception {
    Session session = makeCombatSession(101);
    String prevEnforce = System.getProperty(FairPlayReportBridge.ENFORCE_REPORTS_PROP);
    System.setProperty(FairPlayReportBridge.ENFORCE_REPORTS_PROP, "true");
    try {
      long nowMs = 10_000L;
      long clientTs = 1_000L;
      float x = 0.0f;
      for (int i = 1; i <= 3; i++) {
        GrantResult granted =
            L057_MobilityWindowBridgeGuard.onSkillOrImpulseActivated(
                session, ActionType.DASH, nowMs);
        check(granted == GrantResult.GRANTED, "dash #" + i + " should grant DASH window");
        sleepMs(60L);
        x += DASH_STEP;
        clientTs += 60L;
        WindowDecision decision =
            L057_MobilityWindowBridgeGuard.evaluateWithWindow(
                null, session, new float[] {x, 0f, 0f}, clientTs, nowMs + 60L);
        check(decision.windowActive(), "dash #" + i + " should have active window");
        check(decision.activeType() == ActionType.DASH, "dash #" + i + " activeType should be DASH");
        check(decision.signal().allowedEvent(), "dash #" + i + " must yield Signal.OK, got " + decision.signal());
        check(decision.accepted(), "dash #" + i + " must not be dropped");
        check(
            FairPlayReportBridge.lastMovementSignal(session).allowedEvent(),
            "FairPlayReportBridge must record 0 alerts on authorized dash #" + i);
        nowMs += 400L;
      }
      System.out.println("PASS: authorized 3x 350u DASH within 6s -> 0 alerts, 0 drops");
    } finally {
      restoreProperty(FairPlayReportBridge.ENFORCE_REPORTS_PROP, prevEnforce);
      cleanup(session);
    }
  }

  /**
   * Negative scenario (N04 reproduction): identical 3x 350u micro-teleports without mobility window
   * authorization must trigger SPEED(34) both in rapid burst and in budget-refilled 6s spike mode.
   */
  private static void testUnauthorizedTripleMicroTeleportDetectsSpeed34() throws Exception {
    Session rapid = makeCombatSession(201);
    Session spike = makeCombatSession(202);
    String prevEnforce = System.getProperty(FairPlayReportBridge.ENFORCE_REPORTS_PROP);
    System.setProperty(FairPlayReportBridge.ENFORCE_REPORTS_PROP, "true");
    try {
      // Variant A: rapid 3x 350u (N04 probe: d1=OK, d2=SPEED(34), d3=SPEED(34))
      sleepMs(60L);
      WindowDecision d1 =
          L057_MobilityWindowBridgeGuard.evaluateWithWindow(
              null, rapid, new float[] {350f, 0f, 0f}, 1_060L, 20_060L);
      sleepMs(60L);
      WindowDecision d2 =
          L057_MobilityWindowBridgeGuard.evaluateWithWindow(
              null, rapid, new float[] {700f, 0f, 0f}, 1_120L, 20_120L);
      sleepMs(60L);
      WindowDecision d3 =
          L057_MobilityWindowBridgeGuard.evaluateWithWindow(
              null, rapid, new float[] {1050f, 0f, 0f}, 1_180L, 20_180L);
      check(d1.signal().allowedEvent(), "rapid unauthorized d1 expected OK, got " + d1.signal());
      check(
          !d2.signal().allowedEvent()
              && d2.signal().kind() == Signal.Kind.SPEED
              && d2.signal().weight() == 34,
          "rapid unauthorized d2 expected SPEED(34), got " + d2.signal());
      check(!d2.accepted(), "rapid unauthorized d2 must be rejected in enforce mode");
      check(
          !d3.signal().allowedEvent()
              && d3.signal().kind() == Signal.Kind.SPEED
              && d3.signal().weight() == 34,
          "rapid unauthorized d3 expected SPEED(34), got " + d3.signal());

      // Variant B: budget-refilled 3x 350u within 6s hitting detectMicroTeleportSpike on d3
      FairPlayReportBridge.recordWarp(spike, new float[] {0f, 0f, 0f});
      float sx = 0f;
      long sClient = 2_000L;
      long sNow = 30_000L;
      Signal thirdSignal = Signal.OK;
      for (int i = 1; i <= 3; i++) {
        if (i > 1) {
          sleepMs(380L);
          sClient += 380L;
          sNow += 380L;
          WindowDecision idle =
              L057_MobilityWindowBridgeGuard.evaluateWithWindow(
                  null, spike, new float[] {sx, 0f, 0f}, sClient, sNow);
          check(idle.signal().allowedEvent(), "idle refill before spike #" + i + " must be OK");
        }
        sleepMs(60L);
        sx += DASH_STEP;
        sClient += 60L;
        sNow += 60L;
        WindowDecision step =
            L057_MobilityWindowBridgeGuard.evaluateWithWindow(
                null, spike, new float[] {sx, 0f, 0f}, sClient, sNow);
        if (i < 3) {
          check(step.signal().allowedEvent(), "spike step #" + i + " expected OK, got " + step.signal());
        } else {
          thirdSignal = step.signal();
          check(!step.accepted(), "spike step #3 must be rejected in enforce mode");
        }
      }
      check(
          !thirdSignal.allowedEvent()
              && thirdSignal.kind() == Signal.Kind.SPEED
              && thirdSignal.weight() == 34,
          "budget-refilled 3rd 350u micro-teleport expected SPEED(34), got " + thirdSignal);
      System.out.println("PASS: unauthorized 3x 350u micro-teleport -> 100% SPEED(34)");
    } finally {
      restoreProperty(FairPlayReportBridge.ENFORCE_REPORTS_PROP, prevEnforce);
      cleanup(rapid);
      cleanup(spike);
    }
  }

  /**
   * Post-expiry scenario: once the granted DASH window expires, the guard automatically reclaims
   * the FairPlay window and subsequent 350u speeding is 100% detected as SPEED(34).
   */
  private static void testExpiredWindowReclaimsAndDetectsSpeed34() throws Exception {
    Session session = makeCombatSession(301);
    String prevEnforce = System.getProperty(FairPlayReportBridge.ENFORCE_REPORTS_PROP);
    System.setProperty(FairPlayReportBridge.ENFORCE_REPORTS_PROP, "true");
    try {
      long startMs = 40_000L;
      GrantResult granted =
          L057_MobilityWindowBridgeGuard.onSkillOrImpulseActivated(
              session, ActionType.DASH, 500L, startMs);
      check(granted == GrantResult.GRANTED, "initial DASH grant should succeed");
      check(
          L057_MobilityWindowBridgeGuard.hasActiveWindow(session, startMs + 200L),
          "window should be active before expiry");

      // Advance logical clock past expiry (startMs + 600 > startMs + 500)
      long expiredMs = startMs + 600L;
      sleepMs(60L);
      WindowDecision after1 =
          L057_MobilityWindowBridgeGuard.evaluateWithWindow(
              null, session, new float[] {350f, 0f, 0f}, 3_060L, expiredMs);
      check(!after1.windowActive(), "expired window must be auto-reclaimed before evaluation");
      check(
          !L057_MobilityWindowBridgeGuard.hasActiveWindow(session, expiredMs),
          "hasActiveWindow must be false after expiry");

      sleepMs(60L);
      WindowDecision after2 =
          L057_MobilityWindowBridgeGuard.evaluateWithWindow(
              null, session, new float[] {700f, 0f, 0f}, 3_120L, expiredMs + 60L);
      check(
          !after2.signal().allowedEvent()
              && after2.signal().kind() == Signal.Kind.SPEED
              && after2.signal().weight() == 34,
          "post-expiry speeding must trigger SPEED(34), got " + after2.signal());
      check(!after2.accepted(), "post-expiry speeding must be rejected in enforce mode");
      System.out.println("PASS: expired mobility window auto-reclaimed -> 100% SPEED(34)");
    } finally {
      restoreProperty(FairPlayReportBridge.ENFORCE_REPORTS_PROP, prevEnforce);
      cleanup(session);
    }
  }

  /**
   * Verifies BLINK (single-use consumption), SPRINT (sustained elevated speed), and KNOCKBACK
   * (horizontal + vertical ballistic arc with 981.0 gravity).
   */
  private static void testBlinkSingleUseAndSprintAndKnockbackProfiles() throws Exception {
    Session blinkSession = makeCombatSession(401);
    Session sprintSession = makeCombatSession(402);
    Session kbSession = makeCombatSession(403);
    String prevEnforce = System.getProperty(FairPlayReportBridge.ENFORCE_REPORTS_PROP);
    System.setProperty(FairPlayReportBridge.ENFORCE_REPORTS_PROP, "true");
    try {
      // BLINK: 1st teleport accepted, window immediately consumed, 2nd teleport rejected
      long t = 50_000L;
      check(
          L057_MobilityWindowBridgeGuard.onSkillOrImpulseActivated(blinkSession, ActionType.BLINK, t)
              == GrantResult.GRANTED,
          "BLINK grant should succeed");
      sleepMs(50L);
      WindowDecision blink1 =
          L057_MobilityWindowBridgeGuard.evaluateWithWindow(
              null, blinkSession, new float[] {1200f, 0f, 0f}, 4_050L, t + 50L);
      check(blink1.signal().allowedEvent() && blink1.accepted(), "authorized BLINK #1 must pass");
      check(
          !L057_MobilityWindowBridgeGuard.hasActiveWindow(blinkSession, t + 60L),
          "single-use BLINK window must be consumed immediately after acceptance");
      sleepMs(50L);
      WindowDecision blink2 =
          L057_MobilityWindowBridgeGuard.evaluateWithWindow(
              null, blinkSession, new float[] {2400f, 0f, 0f}, 4_100L, t + 100L);
      check(!blink2.signal().allowedEvent() && !blink2.accepted(), "unregranted BLINK #2 must be rejected");

      // SPRINT: sustained ~1500 u/s (90u per 60ms) passes with 0 alerts
      check(
          L057_MobilityWindowBridgeGuard.onSkillOrImpulseActivated(sprintSession, ActionType.SPRINT, t)
              == GrantResult.GRANTED,
          "SPRINT grant should succeed");
      float spX = 0f;
      for (int i = 1; i <= 4; i++) {
        sleepMs(60L);
        spX += 90f;
        WindowDecision step =
            L057_MobilityWindowBridgeGuard.evaluateWithWindow(
                null, sprintSession, new float[] {spX, 0f, 0f}, 5_000L + i * 60L, t + i * 60L);
        check(step.signal().allowedEvent() && step.accepted(), "SPRINT step #" + i + " must pass");
      }

      // KNOCKBACK: 350u horizontal + 120u vertical launch passes with 0 alerts
      check(
          L057_MobilityWindowBridgeGuard.onSkillOrImpulseActivated(kbSession, ActionType.KNOCKBACK, t)
              == GrantResult.GRANTED,
          "KNOCKBACK grant should succeed");
      sleepMs(80L);
      WindowDecision kb =
          L057_MobilityWindowBridgeGuard.evaluateWithWindow(
              null, kbSession, new float[] {350f, 120f, 0f}, 6_080L, t + 80L);
      check(kb.signal().allowedEvent() && kb.accepted(), "KNOCKBACK arc must pass, got " + kb.signal());
      System.out.println("PASS: BLINK single-use, SPRINT, and KNOCKBACK profiles verified");
    } finally {
      restoreProperty(FairPlayReportBridge.ENFORCE_REPORTS_PROP, prevEnforce);
      cleanup(blinkSession);
      cleanup(sprintSession);
      cleanup(kbSession);
    }
  }

  /**
   * Anti-abuse: high-frequency skill packet spam is blocked by cooldown and burst-chain cap,
   * preventing infinite mobility window extension.
   */
  private static void testAntiSpamCooldownAndBurstChainCap() {
    Session session = makeCombatSession(501);
    try {
      long now = 60_000L;
      check(
          L057_MobilityWindowBridgeGuard.onSkillOrImpulseActivated(session, ActionType.DASH, now)
              == GrantResult.GRANTED,
          "1st DASH grant should succeed");
      // Spam 50ms later (< 250ms cooldown)
      check(
          L057_MobilityWindowBridgeGuard.onSkillOrImpulseActivated(
                  session, ActionType.DASH, now + 50L)
              == GrantResult.REJECTED_COOLDOWN,
          "high-frequency DASH spam within cooldown must be rejected");
      // Clock rollback attempt
      check(
          L057_MobilityWindowBridgeGuard.onSkillOrImpulseActivated(
                  session, ActionType.DASH, now - 10L)
              == GrantResult.REJECTED_COOLDOWN,
          "negative/rollback timestamp grant must be rejected");

      // Continuous renewals across cooldown until MAX_BURST_CHAIN_MS (4500ms) is exhausted
      boolean hitChainCap = false;
      long cursor = now;
      for (int i = 0; i < 20; i++) {
        cursor += 400L;
        GrantResult res =
            L057_MobilityWindowBridgeGuard.onSkillOrImpulseActivated(
                session, ActionType.DASH, cursor);
        if (res == GrantResult.REJECTED_CHAIN_CAP) {
          hitChainCap = true;
          break;
        }
      }
      check(hitChainCap, "continuous DASH renewal spam must hit REJECTED_CHAIN_CAP");

      // After resting beyond CHAIN_RESET_IDLE_MS + window expiry, legitimate grant works again
      long recoveredMs = cursor + L057_MobilityWindowBridgeGuard.MAX_SINGLE_WINDOW_MS + 2_000L;
      check(
          L057_MobilityWindowBridgeGuard.onSkillOrImpulseActivated(
                  session, ActionType.DASH, recoveredMs)
              == GrantResult.GRANTED,
          "DASH grant should recover after idle chain reset");
      System.out.println("PASS: anti-spam cooldown & burst-chain renewal cap verified");
    } finally {
      cleanup(session);
    }
  }

  private static void testStageTransitionAndDeathRevokeResidualWindow() throws Exception {
    Session stageSession = makeCombatSession(601);
    Session deathSession = makeCombatSession(602);
    String prevEnforce = System.getProperty(FairPlayReportBridge.ENFORCE_REPORTS_PROP);
    System.setProperty(FairPlayReportBridge.ENFORCE_REPORTS_PROP, "true");
    try {
      long now = 70_000L;
      check(
          L057_MobilityWindowBridgeGuard.onSkillOrImpulseActivated(
                  stageSession, ActionType.DASH, now)
              == GrantResult.GRANTED,
          "stageSession DASH grant should succeed");
      L057_MobilityWindowBridgeGuard.onStageTransition(stageSession);
      check(
          !L057_MobilityWindowBridgeGuard.hasActiveWindow(stageSession, now + 50L),
          "stage transition must immediately clear active mobility window");

      check(
          L057_MobilityWindowBridgeGuard.onSkillOrImpulseActivated(
                  deathSession, ActionType.KNOCKBACK, now)
              == GrantResult.GRANTED,
          "deathSession KNOCKBACK grant should succeed");
      L057_MobilityWindowBridgeGuard.onPlayerDeath(deathSession);
      check(
          !L057_MobilityWindowBridgeGuard.hasActiveWindow(deathSession, now + 50L),
          "player death must immediately clear active mobility window");

      // Confirm FairPlayReportBridge also had its window cleared (rapid 2x 350u triggers SPEED)
      sleepMs(60L);
      L057_MobilityWindowBridgeGuard.evaluateWithWindow(
          null, deathSession, new float[] {350f, 0f, 0f}, 7_060L, now + 60L);
      sleepMs(60L);
      WindowDecision afterDeath =
          L057_MobilityWindowBridgeGuard.evaluateWithWindow(
              null, deathSession, new float[] {700f, 0f, 0f}, 7_120L, now + 120L);
      check(
          !afterDeath.signal().allowedEvent() && afterDeath.signal().kind() == Signal.Kind.SPEED,
          "revoked death window must not leak into FairPlayReportBridge, got " + afterDeath.signal());
      System.out.println("PASS: stage transition & player death window revocation verified");
    } finally {
      restoreProperty(FairPlayReportBridge.ENFORCE_REPORTS_PROP, prevEnforce);
      cleanup(stageSession);
      cleanup(deathSession);
    }
  }

  private static void testShadowModeVsEnforceModeAcceptance() throws Exception {
    Session session = makeCombatSession(701);
    String prevEnforce = System.getProperty(FairPlayReportBridge.ENFORCE_REPORTS_PROP);
    System.setProperty(FairPlayReportBridge.ENFORCE_REPORTS_PROP, "false");
    try {
      sleepMs(60L);
      L057_MobilityWindowBridgeGuard.evaluateWithWindow(
          null, session, new float[] {350f, 0f, 0f}, 8_060L, 80_060L);
      sleepMs(60L);
      WindowDecision shadow =
          L057_MobilityWindowBridgeGuard.evaluateWithWindow(
              null, session, new float[] {700f, 0f, 0f}, 8_120L, 80_120L);
      check(
          !shadow.signal().allowedEvent() && shadow.signal().kind() == Signal.Kind.SPEED,
          "shadow mode must still detect SPEED(34)");
      check(
          shadow.accepted(),
          "shadow mode (enforceReports=false) must NOT drop position sync");

      // Non-finite / out-of-bounds must still be rejected even in shadow mode
      WindowDecision oob =
          L057_MobilityWindowBridgeGuard.evaluateWithWindow(
              null, session, new float[] {Float.NaN, 0f, 0f}, 8_180L, 80_180L);
      check(!oob.accepted() && oob.signal().kind() == Signal.Kind.GEOMETRY, "NaN must always be rejected");
      System.out.println("PASS: shadow mode vs enforce mode acceptance verified");
    } finally {
      restoreProperty(FairPlayReportBridge.ENFORCE_REPORTS_PROP, prevEnforce);
      cleanup(session);
    }
  }

  private static void restoreProperty(String key, String previous) {
    if (previous == null) {
      System.clearProperty(key);
    } else {
      System.setProperty(key, previous);
    }
  }
}
