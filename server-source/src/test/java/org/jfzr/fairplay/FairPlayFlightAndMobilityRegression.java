package org.jfzr.fairplay;

import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Field;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.jfzr.physics.ServerPhysicsWorld;
import org.jfzr.physics.Vec;
import org.jfzr.session.Session;

/**
 * 针对 FairPlayReportBridge 爬坡平飞重置封堵、BLINK 一次性令牌消费与高空洗白阻断、
 * 以及 DASH/KNOCKBACK 厘米制重力统一的精准回归测试套件。
 */
public final class FairPlayFlightAndMobilityRegression {
  private static int assertions;

  private static void check(boolean condition, String label) {
    if (!condition) {
      throw new AssertionError("FAILED: " + label);
    }
    assertions++;
  }

  public static void main(String[] args) throws Exception {
    verifySlopeHoverFlightBlockedAndShortSlopeAllowed();
    verifyBlinkOneShotTokenAndHighAltitudeWashoutBlocked();
    verifyDashAndKnockbackCentimeterGravityAndLegitDash();
    System.out.println("FairPlayFlightAndMobilityRegression PASS assertions=" + assertions);
  }

  private static void verifySlopeHoverFlightBlockedAndShortSlopeAllowed() throws Exception {
    // 阳性对照：3 帧爬坡（+2y, +4x）+ 1 帧平飞（0y, +4x）循环攀升，必须触发 FLIGHT（权重 60）
    EmbeddedChannel cheatCh = new EmbeddedChannel();
    Session cheatSession = newSession("fp-slope-hover-cheat", 7001, "slope_cheater", 7001, cheatCh);
    try {
      check(
          FairPlayReportBridge.checkPosition(null, cheatSession, new float[] {0f, 0f, 0f}, 1000L)
              .allowedEvent(),
          "爬坡平飞基线帧应放行");
      float x = 0f;
      float y = 0f;
      long clientMs = 1000L;
      Signal hit = Signal.OK;
      for (int cycle = 0; cycle < 20 && hit.allowedEvent(); cycle++) {
        for (int step = 0; step < 3 && hit.allowedEvent(); step++) {
          x += 4f;
          y += 2f;
          clientMs += 20L;
          hit = FairPlayReportBridge.checkPosition(null, cheatSession, new float[] {x, y, 0f}, clientMs);
        }
        if (hit.allowedEvent()) {
          x += 4f;
          clientMs += 20L;
          hit = FairPlayReportBridge.checkPosition(null, cheatSession, new float[] {x, y, 0f}, clientMs);
        }
      }
      check(
          !hit.allowedEvent() && hit.kind() == Signal.Kind.FLIGHT && hit.weight() == 60,
          "3 爬 1 平飞循环攀升必须在越界后触发 FLIGHT(60)，实际=" + hit);
      check(isHighRisk(cheatSession), "触发 FLIGHT 后会话必须标记 highRisk == true");
    } finally {
      FairPlayReportBridge.clear(cheatSession);
      cheatCh.close();
    }

    // 阴性对照：正常短坡上坡（总爬升 <= 6.0）后下坡回落至基准面，全程 Signal.OK
    EmbeddedChannel legitCh = new EmbeddedChannel();
    Session legitSession = newSession("fp-slope-legit", 7002, "slope_legit", 7002, legitCh);
    try {
      float[][] shortSlopePath = {
        {0f, 0f, 0f},
        {4f, 2f, 0f},
        {8f, 4f, 0f},
        {12f, 6f, 0f},
        {16f, 4f, 0f},
        {20f, 2f, 0f},
        {24f, 0f, 0f},
        {28f, 2f, 0f},
        {32f, 4f, 0f},
        {36f, 6f, 0f},
        {40f, 3f, 0f},
        {44f, 0f, 0f}
      };
      for (int i = 0; i < shortSlopePath.length; i++) {
        Signal sig =
            FairPlayReportBridge.checkPosition(
                null, legitSession, shortSlopePath[i], 1000L + i * 20L);
        check(sig.allowedEvent(), "正常短坡上下坡不应误报 step=" + i + " actual=" + sig);
      }
    } finally {
      FairPlayReportBridge.clear(legitSession);
      legitCh.close();
    }
  }

  private static void verifyBlinkOneShotTokenAndHighAltitudeWashoutBlocked() {
    // 场景 A：单个 2000ms BLINK 窗口仅放行第 1 次合法水平闪现，第 2 次跨图瞬移立即触发 DISCONTINUITY(85)
    EmbeddedChannel blinkCh = new EmbeddedChannel();
    Session blinkSession = newSession("fp-blink-oneshot", 7003, "blink_tester", 7003, blinkCh);
    try {
      check(
          FairPlayReportBridge.checkPosition(null, blinkSession, new float[] {0f, 0f, 0f}, 1000L)
              .allowedEvent(),
          "BLINK 基线帧应放行");
      FairPlayReportBridge.grantMobilityWindow(
          blinkSession, FairPlayReportBridge.MobilityKind.BLINK, 2000L);
      Signal firstBlink =
          FairPlayReportBridge.checkPosition(null, blinkSession, new float[] {3000f, 0f, 0f}, 1020L);
      check(firstBlink.allowedEvent(), "BLINK 窗口内首次合法水平闪现应返回 Signal.OK");

      Signal secondTeleport =
          FairPlayReportBridge.checkPosition(
              null, blinkSession, new float[] {18000f, 0f, 0f}, 1040L);
      check(
          !secondTeleport.allowedEvent()
              && secondTeleport.kind() == Signal.Kind.DISCONTINUITY
              && secondTeleport.weight() == 85,
          "BLINK 令牌消费后第 2 次跨图瞬移必须立即触发 DISCONTINUITY(85)，实际=" + secondTeleport);
    } finally {
      FairPlayReportBridge.clear(blinkSession);
      blinkCh.close();
    }

    // 场景 B：BLINK 窗口内上报 y=9999 异常高空坐标，当帧即拒且不得洗白地面基准，后续悬停继续触发 FLIGHT(60)
    EmbeddedChannel skyCh = new EmbeddedChannel();
    Session skySession = newSession("fp-blink-sky", 7004, "blink_sky_cheater", 7004, skyCh);
    try {
      check(
          FairPlayReportBridge.checkPosition(null, skySession, new float[] {0f, 0f, 0f}, 1000L)
              .allowedEvent(),
          "高空 BLINK 基线帧应放行");
      FairPlayReportBridge.grantMobilityWindow(
          skySession, FairPlayReportBridge.MobilityKind.BLINK, 2000L);
      Signal skyBlink =
          FairPlayReportBridge.checkPosition(
              null, skySession, new float[] {100f, 9999f, 0f}, 1020L);
      check(
          !skyBlink.allowedEvent()
              && skyBlink.kind() == Signal.Kind.FLIGHT
              && skyBlink.weight() == 60,
          "BLINK 上报 y=9999 异常高空必须触发 FLIGHT(60)，实际=" + skyBlink);

      Signal postWindowHover =
          FairPlayReportBridge.checkPosition(
              null, skySession, new float[] {100f, 9999f, 0f}, 1100L);
      check(
          !postWindowHover.allowedEvent()
              && postWindowHover.kind() == Signal.Kind.FLIGHT
              && postWindowHover.weight() == 60,
          "高空 BLINK 被拒后同高度悬停必须继续触发 FLIGHT(60)，实际=" + postWindowHover);
    } finally {
      FairPlayReportBridge.clear(skySession);
      skyCh.close();
    }
  }

  private static void verifyDashAndKnockbackCentimeterGravityAndLegitDash() throws Exception {
    // 1. 反射验证 DASH_AUTHORITY 与 KNOCKBACK_AUTHORITY 均使用厘米制重力 981.0
    MovementConsistencyValidator.Authority dashAuth =
        getStaticAuthority("DASH_AUTHORITY");
    MovementConsistencyValidator.Authority knockbackAuth =
        getStaticAuthority("KNOCKBACK_AUTHORITY");
    check(dashAuth.gravity() == 981.0, "DASH_AUTHORITY.gravity 必须为 981.0");
    check(knockbackAuth.gravity() == 981.0, "KNOCKBACK_AUTHORITY.gravity 必须为 981.0");

    double dashMaxAirSec = 2.0 * dashAuth.jump() / dashAuth.gravity() + 0.38;
    double kbMaxAirSec = 2.0 * knockbackAuth.jump() / knockbackAuth.gravity() + 0.38;
    check(dashMaxAirSec > 1.55 && dashMaxAirSec < 1.65, "DASH 最大允许滞空应收敛至 ~1.60s");
    check(kbMaxAirSec > 4.00 && kbMaxAirSec < 4.10, "KNOCKBACK 最大允许滞空应收敛至 ~4.05s");

    // 2. 在 DASH 窗口内于 y=1500 高空悬停 4 秒稳定触发 FLIGHT(60)
    ServerPhysicsWorld world = new ServerPhysicsWorld(false, List.of(), List.of(), false, i -> {});
    MovementConsistencyValidator.Bounds bounds =
        new MovementConsistencyValidator.Bounds(
            new Vec(-100_000.0, -10_000.0, -100_000.0), new Vec(100_000.0, 10_000.0, 100_000.0));
    MovementConsistencyValidator dashHoverValidator =
        new MovementConsistencyValidator(world, bounds);
    check(
        dashHoverValidator
            .observe(0L, 0L, Vec.ZERO, 0.0, dashAuth, MovementConsistencyValidator.Transition.STAGE_ENTRY)
            .allowedEvent(),
        "DASH 悬停验证器基线应放行");
    Signal highHover =
        dashHoverValidator.observe(
            4_000L,
            4_000L,
            new Vec(0.0, 1500.0, 0.0),
            0.0,
            dashAuth,
            MovementConsistencyValidator.Transition.NONE);
    check(
        !highHover.allowedEvent()
            && highHover.kind() == Signal.Kind.FLIGHT
            && highHover.weight() == 60,
        "DASH 窗口内 y=1500 悬停 4 秒必须触发 FLIGHT(60)，实际=" + highHover);

    // 通过 FairPlayReportBridge 端到端验证 DASH 窗口高空 y=1500 同样立即触发 FLIGHT(60)
    EmbeddedChannel dashCheatCh = new EmbeddedChannel();
    Session dashCheatSession = newSession("fp-dash-sky", 7005, "dash_sky_cheater", 7005, dashCheatCh);
    try {
      check(
          FairPlayReportBridge.checkPosition(null, dashCheatSession, new float[] {0f, 0f, 0f}, 1000L)
              .allowedEvent(),
          "DASH 端到端基线应放行");
      FairPlayReportBridge.grantMobilityWindow(
          dashCheatSession, FairPlayReportBridge.MobilityKind.DASH, 5000L);
      Signal dashSky =
          FairPlayReportBridge.checkPosition(
              null, dashCheatSession, new float[] {200f, 1500f, 0f}, 1050L);
      check(
          !dashSky.allowedEvent()
              && dashSky.kind() == Signal.Kind.FLIGHT
              && dashSky.weight() == 60,
          "DASH 端到端 y=1500 高空悬停必须触发 FLIGHT(60)，实际=" + dashSky);
    } finally {
      FairPlayReportBridge.clear(dashCheatSession);
      dashCheatCh.close();
    }

    // 3. 阴性对照：DASH 下正常水平高速冲刺（y=0）与常规短跳全程 Signal.OK
    EmbeddedChannel dashLegitCh = new EmbeddedChannel();
    Session dashLegitSession = newSession("fp-dash-legit", 7006, "dash_legit", 7006, dashLegitCh);
    try {
      check(
          FairPlayReportBridge.checkPosition(null, dashLegitSession, new float[] {0f, 0f, 0f}, 1000L)
              .allowedEvent(),
          "合法 DASH 基线应放行");
      FairPlayReportBridge.grantMobilityWindow(
          dashLegitSession, FairPlayReportBridge.MobilityKind.DASH, 2000L);
      Thread.sleep(150L);
      check(
          FairPlayReportBridge.checkPosition(
                  null, dashLegitSession, new float[] {700f, 0f, 0f}, 1150L)
              .allowedEvent(),
          "DASH 正常水平高速冲刺应返回 Signal.OK");
      Thread.sleep(100L);
      check(
          FairPlayReportBridge.checkPosition(
                  null, dashLegitSession, new float[] {900f, 100f, 0f}, 1250L)
              .allowedEvent(),
          "DASH 常规短跳起跳帧应返回 Signal.OK");
      Thread.sleep(100L);
      check(
          FairPlayReportBridge.checkPosition(
                  null, dashLegitSession, new float[] {1100f, 0f, 0f}, 1350L)
              .allowedEvent(),
          "DASH 常规短跳落地帧应返回 Signal.OK");
    } finally {
      FairPlayReportBridge.clear(dashLegitSession);
      dashLegitCh.close();
    }
  }

  private static MovementConsistencyValidator.Authority getStaticAuthority(String fieldName)
      throws Exception {
    Field f = FairPlayReportBridge.class.getDeclaredField(fieldName);
    f.setAccessible(true);
    return (MovementConsistencyValidator.Authority) f.get(null);
  }

  private static boolean isHighRisk(Session session) throws Exception {
    Field statesField = FairPlayReportBridge.class.getDeclaredField("STATES");
    statesField.setAccessible(true);
    @SuppressWarnings("unchecked")
    ConcurrentHashMap<String, Object> states =
        (ConcurrentHashMap<String, Object>) statesField.get(null);
    Object state = states.get(session.id());
    if (state == null) {
      return false;
    }
    Field highRiskField = state.getClass().getDeclaredField("highRisk");
    highRiskField.setAccessible(true);
    return highRiskField.getBoolean(state);
  }

  private static Session newSession(
      String id, int charId, String account, int serial, EmbeddedChannel channel) {
    Session session = new Session(id, channel, null);
    session.characterId(charId);
    session.account(account);
    session.playerSerial(serial);
    session.actorStatusValues(Map.of("MaxHp", 1000.0, "MaxMp", 500.0));
    session.combatPlayerHp(300.0);
    session.combatPlayerMp(100.0);
    return session;
  }
}
