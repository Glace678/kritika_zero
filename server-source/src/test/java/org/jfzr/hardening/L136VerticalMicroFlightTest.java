// 【模块职责】验证 FairPlayReportBridge.updateGroundedY 垂直微步棘轮飞天拦截与合法斜坡/平跑/瞬移零误报。
// 【上游入口与下游输出】独立回归测试入口 main；直接调用 FairPlayReportBridge.checkPosition 与位移豁免接口并输出断言统计。
// 【线程模型与不变量】纯内存单线程确定性回放，不依赖外部数据库或网络，测试结束后清理会话状态。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整地面确认或无支撑悬空阈值后必须同步复跑本测试、FairPlayHardeningRegression 与 L136LegitCalibrationTest。

package org.jfzr.hardening;

import org.jfzr.fairplay.FairPlayReportBridge;
import org.jfzr.fairplay.Signal;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

/**
 * 定向回归测试：封堵垂直微步棘轮飞天绕过，同时验证合法斜坡、平地抖动、击飞与 BLINK 上高台零误报。
 */
public final class L136VerticalMicroFlightTest {
  private static int assertions;

  private static void check(boolean condition, String label) {
    if (!condition) {
      throw new AssertionError("断言失败: " + label);
    }
    assertions++;
  }

  private static Session newSession(String id, int charId, String account) {
    Session session = new Session(id, null, Stage.GAME);
    session.characterId(charId);
    session.account(account);
    return session;
  }

  private static void verifyStationaryMicroFlightBlockedWithin200Steps() throws Exception {
    Session session = newSession("l136-micro-flight-paced", 13651, "micro_flight_paced");
    try {
      Signal base =
          FairPlayReportBridge.checkPosition(null, session, new float[] {0f, 0f, 0f}, 1000L);
      check(base == Signal.OK, "原地微步基准帧应返回 Signal.OK");

      int flightStep = -1;
      for (int step = 1; step <= 200; step++) {
        Thread.sleep(20L);
        float y = step * 0.05f;
        Signal sig =
            FairPlayReportBridge.checkPosition(
                null, session, new float[] {0f, y, 0f}, 1000L + step * 20L);
        if (sig.kind() == Signal.Kind.FLIGHT) {
          flightStep = step;
          break;
        }
      }
      check(
          flightStep > 0 && flightStep <= 200,
          "原地 +0.05 垂直微步爬升必须在 200 步内触发 FLIGHT，实际 flightStep=" + flightStep);
    } finally {
      FairPlayReportBridge.clear(session);
    }
  }

  private static void verifyBurstMicroFlightBlockedByAirHeightGuard() {
    Session session = newSession("l136-micro-flight-burst", 13652, "micro_flight_burst");
    try {
      Signal base =
          FairPlayReportBridge.checkPosition(null, session, new float[] {0f, 0f, 0f}, 1000L);
      check(base == Signal.OK, "高速发包微步基准帧应返回 Signal.OK");

      int flightAlerts = 0;
      float firstFlightY = -1f;
      for (int step = 1; step <= 2000; step++) {
        float y = step * 0.05f;
        Signal sig =
            FairPlayReportBridge.checkPosition(
                null, session, new float[] {0f, y, 0f}, 1000L + step * 50L);
        if (sig.kind() == Signal.Kind.FLIGHT) {
          if (firstFlightY < 0f) {
            firstFlightY = y;
          }
          flightAlerts++;
        }
      }
      check(
          flightAlerts > 0 && firstFlightY <= 50.1f,
          "无停顿高速 +0.05 爬升必须在超出 MAX_UNSUPPORTED_AIR_HEIGHT(50.0) 时触发 FLIGHT，实际 alerts="
              + flightAlerts
              + " firstFlightY="
              + firstFlightY);
    } finally {
      FairPlayReportBridge.clear(session);
    }
  }

  private static void verifyTinyPlanarJitterMicroFlightBlocked() throws Exception {
    Session session = newSession("l136-micro-flight-jitter", 13653, "micro_flight_jitter");
    try {
      Signal base =
          FairPlayReportBridge.checkPosition(null, session, new float[] {0f, 0f, 0f}, 1000L);
      check(base == Signal.OK, "极小水平抖动基准帧应返回 Signal.OK");

      int flightStep = -1;
      for (int step = 1; step <= 200; step++) {
        Thread.sleep(20L);
        float x = step * 0.01f;
        float y = step * 0.05f;
        Signal sig =
            FairPlayReportBridge.checkPosition(
                null, session, new float[] {x, y, 0f}, 1000L + step * 20L);
        if (sig.kind() == Signal.Kind.FLIGHT) {
          flightStep = step;
          break;
        }
      }
      check(
          flightStep > 0 && flightStep <= 200,
          "极小水平抖动 (planar=0.01, stepDy=0.05) 必须在 200 步内触发 FLIGHT，实际 flightStep="
              + flightStep);
    } finally {
      FairPlayReportBridge.clear(session);
    }
  }

  private static void verifyLegitSlopeFlatDownhillAndBlinkAllowed() {
    Session session = newSession("l136-micro-flight-legit", 13654, "micro_flight_legit");
    try {
      long clientMs = 1000L;
      float x = 0f;
      float y = 0f;
      check(
          FairPlayReportBridge.checkPosition(null, session, new float[] {x, y, 0f}, clientMs)
              == Signal.OK,
          "合法轨迹基准帧应返回 Signal.OK");

      // 1. 合法 2:1 以上斜坡爬升：dx=0.2, dy=0.05，共 120 步，累计高度 6.0 (<= MAX_CONTINUOUS_SLOPE_GAIN_Y)
      for (int step = 1; step <= 120; step++) {
        x += 0.2f;
        y = step * 0.05f;
        clientMs += 50L;
        Signal sig =
            FairPlayReportBridge.checkPosition(null, session, new float[] {x, y, 0f}, clientMs);
        check(sig == Signal.OK, "合法斜坡爬升第 " + step + " 步应返回 Signal.OK，实际=" + sig);
      }

      // 2. 平地奔跑与微小下坡抖动 (dy=0.0 / -0.05) 全程放行并重置坡度累计
      for (int step = 1; step <= 20; step++) {
        x += 5.0f;
        if (step % 2 == 0) {
          y -= 0.05f;
        }
        clientMs += 50L;
        Signal sig =
            FairPlayReportBridge.checkPosition(null, session, new float[] {x, y, 0f}, clientMs);
        check(sig == Signal.OK, "平地与下坡抖动第 " + step + " 步应返回 Signal.OK，实际=" + sig);
      }

      // 3. BLINK 瞬移至高台 (y=120.0) 放行并重锚 lastGroundedY，后续在高台平跑不误报
      FairPlayReportBridge.grantMobilityWindow(
          session, FairPlayReportBridge.MobilityKind.BLINK, 1000L);
      x += 300.0f;
      y = 120.0f;
      clientMs += 50L;
      Signal blinkSig =
          FairPlayReportBridge.checkPosition(null, session, new float[] {x, y, 0f}, clientMs);
      check(blinkSig == Signal.OK, "BLINK 上高台应返回 Signal.OK，实际=" + blinkSig);

      FairPlayReportBridge.clearMobilityWindow(session);
      for (int step = 1; step <= 10; step++) {
        x += 5.0f;
        clientMs += 50L;
        Signal postBlink =
            FairPlayReportBridge.checkPosition(null, session, new float[] {x, y, 0f}, clientMs);
        check(postBlink == Signal.OK, "BLINK 上高台后平跑第 " + step + " 步应返回 Signal.OK，实际=" + postBlink);
      }
    } finally {
      FairPlayReportBridge.clear(session);
    }
  }

  private static void verifyJumpKnockbackAndWarpAllowed() {
    Session session = newSession("l136-micro-flight-mobility", 13655, "micro_flight_mobility");
    try {
      check(
          FairPlayReportBridge.checkPosition(null, session, new float[] {0f, 0f, 0f}, 1000L)
              == Signal.OK,
          "跳跃/击飞/传送基准帧应返回 Signal.OK");

      // 1. 正常起跳与落地 (y=25.0 -> y=0.0) 放行
      check(
          FairPlayReportBridge.checkPosition(null, session, new float[] {5f, 25f, 0f}, 1050L)
              == Signal.OK,
          "正常起跳应返回 Signal.OK");
      check(
          FairPlayReportBridge.checkPosition(null, session, new float[] {10f, 0f, 0f}, 1100L)
              == Signal.OK,
          "正常落地应返回 Signal.OK");

      // 2. KNOCKBACK 权威击飞窗口内高抛 (y=200.0 > MAX_UNSUPPORTED_AIR_HEIGHT) 放行
      FairPlayReportBridge.grantMobilityWindow(
          session, FairPlayReportBridge.MobilityKind.KNOCKBACK, 1000L);
      check(
          FairPlayReportBridge.checkPosition(null, session, new float[] {120f, 200f, 0f}, 1150L)
              == Signal.OK,
          "KNOCKBACK 击飞窗口高抛应返回 Signal.OK");
      FairPlayReportBridge.clearMobilityWindow(session);

      // 3. recordWarp 切图/传送至高台 (y=180.0) 后重锚 lastGroundedY，后续平跑放行
      FairPlayReportBridge.recordWarp(session, new float[] {500f, 180f, 0f});
      check(
          FairPlayReportBridge.checkPosition(null, session, new float[] {505f, 180f, 0f}, 1200L)
              == Signal.OK,
          "recordWarp 到达高台后平跑应返回 Signal.OK");
    } finally {
      FairPlayReportBridge.clear(session);
    }
  }

  public static void main(String[] args) throws Exception {
    verifyStationaryMicroFlightBlockedWithin200Steps();
    verifyBurstMicroFlightBlockedByAirHeightGuard();
    verifyTinyPlanarJitterMicroFlightBlocked();
    verifyLegitSlopeFlatDownhillAndBlinkAllowed();
    verifyJumpKnockbackAndWarpAllowed();
    System.out.println("L136VerticalMicroFlightTest PASS assertions=" + assertions);
  }
}
