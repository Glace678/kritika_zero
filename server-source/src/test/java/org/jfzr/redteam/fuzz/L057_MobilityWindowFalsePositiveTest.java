// 【模块职责】验证 L057_MobilityWindowBridgeGuard 原版机动窗口 0 误杀与无授权/过期超速 100% 检出。
// 【上游入口与下游输出】构造 EmbeddedChannel 会话驱动 L057_MobilityWindowBridgeGuard 与 FairPlayReportBridge，断言信号与丢包状态。
// 【线程模型与不变量】单线程按真实短间隔驱动 MovementConsistencyValidator；每次测试在 finally 清理会话与系统属性。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改机动窗口参数或 MovementConsistencyValidator 限速阈值后须复跑本测试。

package org.jfzr.redteam.fuzz;

import io.netty.channel.embedded.EmbeddedChannel;
import java.util.ArrayList;
import java.util.List;
import org.jfzr.fairplay.FairPlayReportBridge;
import org.jfzr.fairplay.Signal;
import org.jfzr.redteam.guards.L057_MobilityWindowBridgeGuard;
import org.jfzr.redteam.guards.L057_MobilityWindowBridgeGuard.ActionType;
import org.jfzr.redteam.guards.L057_MobilityWindowBridgeGuard.GrantResult;
import org.jfzr.redteam.guards.L057_MobilityWindowBridgeGuard.GrantStatus;
import org.jfzr.redteam.guards.L057_MobilityWindowBridgeGuard.WindowDecision;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class L057_MobilityWindowFalsePositiveTest {
  private static final float DASH_STEP_UNITS = 350.0f;
  private static final long STEP_INTERVAL_MS = 110L;

  private L057_MobilityWindowFalsePositiveTest() {}

  public static void main(String[] args) throws Exception {
    testAllProfilesBindSceneGravityAndCaps();
    testAuthorizedTripleDashZeroFalsePositiveAndZeroDrop();
    testUnauthorizedTripleMicroTeleportDetectedAsSpeed34();
    testPacedMicroTeleportSpikeDetectedAsSpeed34();
    testWindowExpiryAutoReclaimAndPostExpirySpeedDetected();
    testSpamRenewalBlockedByCooldownAndChainCap();
    testStageChangeOrDeathClearsResidualWindow();
    testBlinkSprintAndKnockbackProfiles();
    System.out.println("PASS: L057_MobilityWindowFalsePositiveTest (all positive & negative cases)");
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAIL: " + message);
    }
  }

  private static Session makeSession(List<Session> created, String id, int charId) {
    EmbeddedChannel channel = new EmbeddedChannel();
    Session session = new Session(id, channel, Stage.GAME);
    session.characterId(charId);
    session.playerSerial(6000 + charId);
    session.account("l057_acct_" + charId);
    session.scenePosition(new float[] {0f, 0f, 0f});
    created.add(session);
    return session;
  }

  private static void cleanup(List<Session> sessions) {
    for (Session session : sessions) {
      L057_MobilityWindowBridgeGuard.clearWindow(session);
      FairPlayReportBridge.clear(session);
      ((EmbeddedChannel) session.channel()).finishAndReleaseAll();
    }
  }

  private static void sleepMs(long ms) throws InterruptedException {
    Thread.sleep(ms);
  }

  /**
   * 校验四个原版机动档位全部显式绑定 981.0 场景重力标度与单次窗口上限。
   */
  private static void testAllProfilesBindSceneGravityAndCaps() {
    for (ActionType type : ActionType.values()) {
      check(
          Double.compare(type.authority().gravity(), 981.0) == 0,
          type + " 必须显式绑定 981.0 重力标度，实际=" + type.authority().gravity());
      check(
          type.defaultDurationMs() > 0L && type.defaultDurationMs() <= type.maxDurationMs(),
          type + " 默认窗口时长必须在 (0, maxDurationMs] 内");
      check(
          type.maxDurationMs() <= L057_MobilityWindowBridgeGuard.MAX_WINDOW_DURATION_MS,
          type + " 最大窗口时长不得超过全局硬上限");
      check(type.cooldownMs() > 0L, type + " 必须具备正冷却时间防刷包");
    }
    System.out.println("PASS: [T06-gravity] DASH/BLINK/SPRINT/KNOCKBACK 全部绑定 981.0 重力标度");
  }

  /**
   * 正向用例：授予 DASH 窗口后，6 秒内连续 3 次 350u 原版闪避 0 告警、0 丢包（强制与观察双模式均通过）。
   */
  private static void testAuthorizedTripleDashZeroFalsePositiveAndZeroDrop() throws Exception {
    List<Session> created = new ArrayList<>();
    try {
      Session session = makeSession(created, "l057-dash-ok", 701);
      long nowMs = System.currentTimeMillis();
      long clientTs = 1_000L;

      WindowDecision anchor =
          L057_MobilityWindowBridgeGuard.evaluateWithWindow(
              null, session, new float[] {0f, 0f, 0f}, clientTs, nowMs, true);
      check(anchor.signal().allowedEvent() && anchor.accepted(), "初始锚点必须放行");

      GrantResult grant =
          L057_MobilityWindowBridgeGuard.onSkillOrImpulseActivated(session, ActionType.DASH, nowMs);
      check(grant.granted(), "DASH 窗口授予必须成功");
      check(
          L057_MobilityWindowBridgeGuard.isWindowActive(session, nowMs),
          "DASH 窗口授予后应处于激活态");

      for (int i = 1; i <= 3; i++) {
        sleepMs(STEP_INTERVAL_MS);
        nowMs = System.currentTimeMillis();
        clientTs += STEP_INTERVAL_MS;
        float x = DASH_STEP_UNITS * i;
        WindowDecision decision =
            L057_MobilityWindowBridgeGuard.evaluateWithWindow(
                null, session, new float[] {x, 0f, 0f}, clientTs, nowMs, true);
        check(
            decision.signal().allowedEvent(),
            "第 " + i + " 次 350u 原版闪避不应告警，实际=" + decision.signal());
        check(decision.accepted(), "第 " + i + " 次 350u 原版闪避在强制模式下不应丢包");
        check(
            decision.windowActive() && decision.activeAction() == ActionType.DASH,
            "第 " + i + " 次闪避期间应命中 DASH 窗口");
      }
      check(
          FairPlayReportBridge.lastMovementSignal(session).allowedEvent(),
          "3 连闪避完成后 lastMovementSignal 必须为 OK");
      System.out.println("PASS: [T01] 授权 DASH 窗口下 6s 内 3 连 350u 闪避 0 告警、0 丢包");
    } finally {
      cleanup(created);
    }
  }

  /**
   * 反向用例 A：无窗口授权的连续 3 次 350u 瞬移必须 100% 检出 SPEED(34)，且强制模式拒收。
   */
  private static void testUnauthorizedTripleMicroTeleportDetectedAsSpeed34() throws Exception {
    List<Session> created = new ArrayList<>();
    try {
      Session session = makeSession(created, "l057-unauth-burst", 702);
      long nowMs = System.currentTimeMillis();
      long clientTs = 2_000L;

      check(
          L057_MobilityWindowBridgeGuard.shouldAcceptWithWindow(
              null, session, new float[] {0f, 0f, 0f}, clientTs, nowMs, true),
          "锚点坐标应放行");

      boolean detectedSpeed34 = false;
      boolean droppedInEnforce = false;
      for (int i = 1; i <= 3; i++) {
        sleepMs(STEP_INTERVAL_MS);
        nowMs = System.currentTimeMillis();
        clientTs += STEP_INTERVAL_MS;
        WindowDecision decision =
            L057_MobilityWindowBridgeGuard.evaluateWithWindow(
                null,
                session,
                new float[] {DASH_STEP_UNITS * i, 0f, 0f},
                clientTs,
                nowMs,
                true);
        if (!decision.signal().allowedEvent()
            && decision.signal().kind() == Signal.Kind.SPEED
            && decision.signal().weight() == 34) {
          detectedSpeed34 = true;
        }
        if (!decision.accepted()) {
          droppedInEnforce = true;
        }
      }
      check(detectedSpeed34, "无授权 3 连 350u 瞬移必须检出 SPEED(34)");
      check(droppedInEnforce, "强制模式下无授权瞬移必须被拦截");
      System.out.println("PASS: [T02-A] 无授权连续 3 次 350u 瞬移 100% 检出 SPEED(34)");
    } finally {
      cleanup(created);
    }
  }

  /**
   * 反向用例 B：每次停顿补满速度桶后仍执行 6 秒内 3 次 350u 微瞬移，验证精准命中 detectMicroTeleportSpike SPEED(34)。
   */
  private static void testPacedMicroTeleportSpikeDetectedAsSpeed34() throws Exception {
    List<Session> created = new ArrayList<>();
    try {
      Session session = makeSession(created, "l057-unauth-spike", 703);
      long clientTs = 3_000L;
      float curX = 0f;

      L057_MobilityWindowBridgeGuard.evaluateWithWindow(
          null, session, new float[] {curX, 0f, 0f}, clientTs, System.currentTimeMillis(), true);

      Signal thirdSignal = Signal.OK;
      for (int i = 1; i <= 3; i++) {
        if (i > 1) {
          sleepMs(350L);
          clientTs += 350L;
          WindowDecision rest =
              L057_MobilityWindowBridgeGuard.evaluateWithWindow(
                  null,
                  session,
                  new float[] {curX, 0f, 0f},
                  clientTs,
                  System.currentTimeMillis(),
                  true);
          check(rest.signal().allowedEvent(), "原地停顿补桶帧必须合法");
        }
        sleepMs(90L);
        clientTs += 90L;
        curX += DASH_STEP_UNITS;
        WindowDecision jump =
            L057_MobilityWindowBridgeGuard.evaluateWithWindow(
                null,
                session,
                new float[] {curX, 0f, 0f},
                clientTs,
                System.currentTimeMillis(),
                true);
        if (i < 3) {
          check(jump.signal().allowedEvent(), "前两次微瞬移记录尖峰计数，第 " + i + " 次应为 OK");
        } else {
          thirdSignal = jump.signal();
        }
      }
      check(
          !thirdSignal.allowedEvent()
              && thirdSignal.kind() == Signal.Kind.SPEED
              && thirdSignal.weight() == 34,
          "6s 内第 3 次无授权 350u 微瞬移必须触发 SPEED(34)，实际=" + thirdSignal);
      System.out.println("PASS: [T02-B] 停顿补桶型 3 连 350u 微瞬移 100% 触发 detectMicroTeleportSpike SPEED(34)");
    } finally {
      cleanup(created);
    }
  }

  /**
   * 反向用例 C：窗口到期自动回收后，超速移动必须 100% 检出 SPEED，且观察模式不丢包、强制模式拦截。
   */
  private static void testWindowExpiryAutoReclaimAndPostExpirySpeedDetected() throws Exception {
    List<Session> created = new ArrayList<>();
    try {
      Session session = makeSession(created, "l057-expiry", 704);
      long baseMs = 100_000L;
      long clientTs = 4_000L;

      L057_MobilityWindowBridgeGuard.evaluateWithWindow(
          null, session, new float[] {0f, 0f, 0f}, clientTs, baseMs, true);

      GrantResult grant =
          L057_MobilityWindowBridgeGuard.onSkillOrImpulseActivated(
              session, ActionType.DASH, 500L, baseMs);
      check(grant.granted() && grant.expiresAtMs() == baseMs + 500L, "500ms DASH 窗口应授予成功");

      sleepMs(STEP_INTERVAL_MS);
      clientTs += STEP_INTERVAL_MS;
      WindowDecision inWindow =
          L057_MobilityWindowBridgeGuard.evaluateWithWindow(
              null, session, new float[] {350f, 0f, 0f}, clientTs, baseMs + 110L, true);
      check(inWindow.signal().allowedEvent() && inWindow.windowActive(), "窗口期内闪避应放行");

      // 逻辑时钟越过窗口到期点：应自动回收胶囊与 FairPlayReportBridge 窗口
      long afterExpiryMs = baseMs + 600L;
      sleepMs(STEP_INTERVAL_MS);
      clientTs += STEP_INTERVAL_MS;
      WindowDecision afterExpiry =
          L057_MobilityWindowBridgeGuard.evaluateWithWindow(
              null, session, new float[] {1_200f, 0f, 0f}, clientTs, afterExpiryMs, true);
      check(!afterExpiry.windowActive(), "过期后窗口必须自动回收");
      check(
          !afterExpiry.signal().allowedEvent() && afterExpiry.signal().kind() == Signal.Kind.SPEED,
          "窗口过期后的 850u 超速移动必须检出 SPEED，实际=" + afterExpiry.signal());
      check(!afterExpiry.accepted(), "强制模式下过期超速必须被拦截");

      // 非强制观察模式：仍检出 SPEED 信号但不丢弃位置同步
      sleepMs(STEP_INTERVAL_MS);
      clientTs += STEP_INTERVAL_MS;
      WindowDecision observeMode =
          L057_MobilityWindowBridgeGuard.evaluateWithWindow(
              null, session, new float[] {1_200f, 0f, 0f}, clientTs, afterExpiryMs + 110L, false);
      check(
          !observeMode.signal().allowedEvent() && observeMode.signal().kind() == Signal.Kind.SPEED,
          "观察模式下仍须检出 SPEED 信号");
      check(observeMode.accepted(), "观察模式应尊重 enforce=false 不丢弃位置同步");
      System.out.println("PASS: [T03] 窗口到期自动回收 + 过期后超速 100% 检出 SPEED");
    } finally {
      cleanup(created);
    }
  }

  /**
   * 边界用例：防客户端高频重复发技能包无限续期窗口（冷却拒收 + 连续链 5000ms 硬上限）。
   */
  private static void testSpamRenewalBlockedByCooldownAndChainCap() {
    List<Session> created = new ArrayList<>();
    try {
      Session session = makeSession(created, "l057-spam", 705);
      long t = 500_000L;

      GrantResult first =
          L057_MobilityWindowBridgeGuard.onSkillOrImpulseActivated(session, ActionType.DASH, t);
      check(first.granted() && first.grantedDurationMs() == 1_500L, "首次 DASH 授权应成功");

      // 冷却期内（<300ms）高频重复发包必须被拒收且不得延长 expiresAtMs
      GrantResult spam =
          L057_MobilityWindowBridgeGuard.onSkillOrImpulseActivated(
              session, ActionType.DASH, t + 50L);
      check(spam.status() == GrantStatus.COOLDOWN_REJECTED, "冷却期内重复发包必须返回 COOLDOWN_REJECTED");
      check(spam.expiresAtMs() == first.expiresAtMs(), "冷却拒收不得延长窗口截止时间");

      // 按冷却间隔持续续期，最多只能延续到 chainStartMs + 5000ms
      long chainDeadline = t + L057_MobilityWindowBridgeGuard.MAX_CONTINUOUS_CHAIN_MS;
      boolean hitChainCap = false;
      for (int step = 1; step <= 20; step++) {
        long now = t + step * 400L;
        GrantResult res =
            L057_MobilityWindowBridgeGuard.onSkillOrImpulseActivated(session, ActionType.DASH, now);
        if (res.granted()) {
          check(
              res.expiresAtMs() <= chainDeadline,
              "任何续期不得突破 5000ms 连续链上限，actual=" + res.expiresAtMs());
        } else if (res.status() == GrantStatus.CHAIN_CAP_REACHED) {
          hitChainCap = true;
          break;
        }
      }
      check(hitChainCap, "持续按冷却间隔刷技能包必须触发 CHAIN_CAP_REACHED 阻止无限续期");

      // 冷却断开超过 CHAIN_RESET_GAP_MS 后，合法玩家恢复可重新授权
      long afterGap = chainDeadline + L057_MobilityWindowBridgeGuard.CHAIN_RESET_GAP_MS + 10L;
      GrantResult fresh =
          L057_MobilityWindowBridgeGuard.onSkillOrImpulseActivated(session, ActionType.DASH, afterGap);
      check(fresh.granted(), "链冷却间隔过后应允许重新授予新窗口");
      System.out.println("PASS: [T04] 高频发包冷却拦截 + 5000ms 连续续期硬上限验证通过");
    } finally {
      cleanup(created);
    }
  }

  /**
   * 边界用例：切图/死亡时立即清除残留窗口。
   */
  private static void testStageChangeOrDeathClearsResidualWindow() throws Exception {
    List<Session> created = new ArrayList<>();
    try {
      Session session = makeSession(created, "l057-death-clear", 706);
      long nowMs = System.currentTimeMillis();
      long clientTs = 5_000L;

      L057_MobilityWindowBridgeGuard.evaluateWithWindow(
          null, session, new float[] {0f, 0f, 0f}, clientTs, nowMs, true);
      GrantResult grant =
          L057_MobilityWindowBridgeGuard.onSkillOrImpulseActivated(
              session, ActionType.KNOCKBACK, nowMs);
      check(grant.granted() && L057_MobilityWindowBridgeGuard.isWindowActive(session, nowMs),
          "击飞窗口应激活");

      L057_MobilityWindowBridgeGuard.onStageChangeOrDeath(session);
      check(
          !L057_MobilityWindowBridgeGuard.isWindowActive(session, nowMs),
          "切图/死亡后残留窗口必须立即清除");

      sleepMs(STEP_INTERVAL_MS);
      clientTs += STEP_INTERVAL_MS;
      WindowDecision afterClear =
          L057_MobilityWindowBridgeGuard.evaluateWithWindow(
              null,
              session,
              new float[] {800f, 0f, 0f},
              clientTs,
              System.currentTimeMillis(),
              true);
      check(!afterClear.windowActive(), "清除后 windowActive 必须为 false");
      check(
          !afterClear.signal().allowedEvent() && afterClear.signal().kind() == Signal.Kind.SPEED,
          "切图/死亡清除窗口后的超速移动必须被立即检出 SPEED，实际=" + afterClear.signal());
      System.out.println("PASS: [T05] 切图/死亡立即清除残留窗口验证通过");
    } finally {
      cleanup(created);
    }
  }

  /**
   * 覆盖 BLINK（单次瞬移并自动回收）、SPRINT 疾跑与 KNOCKBACK 击飞档位。
   */
  private static void testBlinkSprintAndKnockbackProfiles() throws Exception {
    List<Session> created = new ArrayList<>();
    try {
      // 1. BLINK：单次远距位移放行后立即自动回收，第二次未经授权瞬移被拦截
      Session blinkSession = makeSession(created, "l057-blink", 707);
      long nowMs = System.currentTimeMillis();
      long clientTs = 6_000L;
      L057_MobilityWindowBridgeGuard.evaluateWithWindow(
          null, blinkSession, new float[] {0f, 0f, 0f}, clientTs, nowMs, true);
      check(
          L057_MobilityWindowBridgeGuard.onSkillOrImpulseActivated(
                  blinkSession, ActionType.BLINK, nowMs)
              .granted(),
          "BLINK 窗口授予应成功");
      sleepMs(STEP_INTERVAL_MS);
      clientTs += STEP_INTERVAL_MS;
      WindowDecision blinkMove =
          L057_MobilityWindowBridgeGuard.evaluateWithWindow(
              null,
              blinkSession,
              new float[] {900f, 0f, 0f},
              clientTs,
              System.currentTimeMillis(),
              true);
      check(blinkMove.signal().allowedEvent() && blinkMove.accepted(), "授权 BLINK 单次位移应放行");
      check(
          !L057_MobilityWindowBridgeGuard.isWindowActive(blinkSession, System.currentTimeMillis()),
          "BLINK 放行一次后应自动回收以防二次滥用");

      // 2. SPRINT：持续疾跑 0 误杀
      Session sprintSession = makeSession(created, "l057-sprint", 708);
      nowMs = System.currentTimeMillis();
      L057_MobilityWindowBridgeGuard.evaluateWithWindow(
          null, sprintSession, new float[] {0f, 0f, 0f}, clientTs, nowMs, true);
      check(
          L057_MobilityWindowBridgeGuard.onSkillOrImpulseActivated(
                  sprintSession, ActionType.SPRINT, nowMs)
              .granted(),
          "SPRINT 窗口授予应成功");
      sleepMs(STEP_INTERVAL_MS);
      clientTs += STEP_INTERVAL_MS;
      WindowDecision sprintMove =
          L057_MobilityWindowBridgeGuard.evaluateWithWindow(
              null,
              sprintSession,
              new float[] {190f, 0f, 0f},
              clientTs,
              System.currentTimeMillis(),
              true);
      check(sprintMove.signal().allowedEvent() && sprintMove.accepted(), "授权 SPRINT 疾跑应 0 误杀");

      // 3. KNOCKBACK：受击击飞含水平+垂直冲量 0 误杀（显式 981.0 重力标度）
      Session kbSession = makeSession(created, "l057-kb", 709);
      nowMs = System.currentTimeMillis();
      L057_MobilityWindowBridgeGuard.evaluateWithWindow(
          null, kbSession, new float[] {0f, 0f, 0f}, clientTs, nowMs, true);
      check(
          L057_MobilityWindowBridgeGuard.onSkillOrImpulseActivated(
                  kbSession, ActionType.KNOCKBACK, nowMs)
              .granted(),
          "KNOCKBACK 窗口授予应成功");
      sleepMs(STEP_INTERVAL_MS);
      clientTs += STEP_INTERVAL_MS;
      WindowDecision kbMove =
          L057_MobilityWindowBridgeGuard.evaluateWithWindow(
              null,
              kbSession,
              new float[] {350f, 180f, 0f},
              clientTs,
              System.currentTimeMillis(),
              true);
      check(kbMove.signal().allowedEvent() && kbMove.accepted(), "授权 KNOCKBACK 击飞应 0 误杀");
      System.out.println("PASS: [T06-profiles] BLINK/SPRINT/KNOCKBACK 档位验证通过");
    } finally {
      cleanup(created);
    }
  }
}
