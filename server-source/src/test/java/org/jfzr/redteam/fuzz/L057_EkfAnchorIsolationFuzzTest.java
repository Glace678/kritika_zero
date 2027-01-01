// 【模块职责】实弹回归与确定性模糊验证 L057_EkfAnchorIsolationGuard 的两项 EKF 锚点隔离与异常重同步不变量。
// 【上游入口与下游输出】驱动 FairPlayReportBridge.checkPosition 复现存量粘性误报基线，并驱动 L057_EkfAnchorIsolationGuard + ObservationStream/MotionFilter 验证修复闭环。
// 【线程模型与不变量】单线程确定性断言，所有测试用例在 finally 中清理 FairPlayReportBridge 会话与 EmbeddedChannel。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整 EKF 锚点隔离规则或 ArithmeticException 重同步游标后，须复跑本测试全部 5 组用例。

package org.jfzr.redteam.fuzz;

import io.netty.channel.embedded.EmbeddedChannel;
import java.util.Random;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.fairplay.FairPlayReportBridge;
import org.jfzr.fairplay.Signal;
import org.jfzr.fairplay.telemetry.MotionFilter;
import org.jfzr.fairplay.telemetry.ObservationStream;
import org.jfzr.fairplay.telemetry.SequentialMonitor;
import org.jfzr.fairplay.telemetry.SplitCalibration;
import org.jfzr.physics.Vec;
import org.jfzr.redteam.guards.L057_EkfAnchorIsolationGuard;
import org.jfzr.redteam.guards.L057_EkfAnchorIsolationGuard.GuardedTelemetrySession;
import org.jfzr.redteam.guards.L057_EkfAnchorIsolationGuard.ResyncOutcome;
import org.jfzr.redteam.guards.L057_EkfAnchorIsolationGuard.ResyncStatus;
import org.jfzr.redteam.guards.L057_EkfAnchorIsolationGuard.StepResult;
import org.jfzr.redteam.guards.L057_EkfAnchorIsolationGuard.TelemetryAction;
import org.jfzr.redteam.guards.L057_EkfAnchorIsolationGuard.TelemetryDecision;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class L057_EkfAnchorIsolationFuzzTest {
  private static final double SCALE = L057_EkfAnchorIsolationGuard.DEFAULT_POSITION_SCALE;

  private L057_EkfAnchorIsolationFuzzTest() {}

  public static void main(String[] args) throws Exception {
    test1BaselineReproducesStickyDiscontinuity();
    test2Invariant1RejectedExtremeDoesNotPoisonAnchor();
    test3NormalRejectedZeroPollutionNullBaselineAndNonFinite();
    test4Invariant2ArithmeticExceptionResyncAndHorizonBoundary();
    test5DeterministicMixedFuzzSequence();
    System.out.println("PASS: L057_EkfAnchorIsolationFuzzTest (all 5 scenarios verified)");
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAIL: " + message);
    }
  }

  private static Session makeSession(int charId) {
    EmbeddedChannel channel = new EmbeddedChannel();
    Session session = new Session("l057-ekf-" + charId, channel, Stage.GAME);
    session.characterId(charId);
    session.playerSerial(8000 + charId);
    session.account("l057-ekf-acc-" + charId);
    return session;
  }

  private static void cleanupSession(Session session) {
    if (session == null) {
      return;
    }
    FairPlayReportBridge.clear(session);
    if (session.channel() instanceof EmbeddedChannel embedded) {
      embedded.finishAndReleaseAll();
    }
  }

  /**
   * 场景 1：存量缺陷基线复现。
   * 默认 jfzr.p9.telemetrySampling=false 下，合法 (0,0,0) 后注入极端有限被拒坐标 (1e10f,0,0)，
   * 随后 50ms 间隔发送 4 帧合法步行 (1,0,0)..(4,0,0)，验证存量路径逐帧触发粘性 DISCONTINUITY(85)。
   */
  private static void test1BaselineReproducesStickyDiscontinuity() throws InterruptedException {
    check(
        !FairPlayReportBridge.telemetrySamplingEnabled(),
        "场景 1 须在默认 jfzr.p9.telemetrySampling=false 下运行");
    Session session = makeSession(101);
    try {
      long clientTs = 1_000L;
      Signal s0 = FairPlayReportBridge.checkPosition(null, session, new float[] {0f, 0f, 0f}, clientTs);
      check(s0.allowedEvent(), "基线合法坐标 (0,0,0) 应放行，实际: " + s0);

      Thread.sleep(50L);
      clientTs += 50L;
      Signal sReject =
          FairPlayReportBridge.checkPosition(null, session, new float[] {1e10f, 0f, 0f}, clientTs);
      check(
          sReject.kind() == Signal.Kind.GEOMETRY && sReject.weight() == 85,
          "极端被拒坐标 (1e10f,0,0) 应返回 GEOMETRY(85)，实际: " + sReject);

      int stickyDiscontinuities = 0;
      for (int step = 1; step <= 4; step++) {
        Thread.sleep(50L);
        clientTs += 50L;
        Signal walk =
            FairPlayReportBridge.checkPosition(
                null, session, new float[] {(float) step, 0f, 0f}, clientTs);
        check(
            walk.kind() == Signal.Kind.DISCONTINUITY && walk.weight() == 85,
            "存量基线第 " + step + " 帧合法步行预期复现粘性 DISCONTINUITY(85)，实际: " + walk);
        stickyDiscontinuities++;
      }
      check(stickyDiscontinuities == 4, "存量基线应连续 4 帧触发粘性 DISCONTINUITY(85)");
      System.out.println("PASS [S1]: Baseline reproduced 4/4 sticky DISCONTINUITY(85) after (1e10f,0,0)");
    } finally {
      cleanupSession(session);
    }
  }

  /**
   * 场景 2：不变量 1 隔离验证。
   * 相同序列驱动 L057_EkfAnchorIsolationGuard + 真实 ObservationStream/MotionFilter：
   * (1e10f,0,0) 仅触发 INIT_ANCHOR_ONLY 并以 prevAccepted=(0,0,0) 缩放锚定，后续 4 帧合法步行全 OK。
   */
  private static void test2Invariant1RejectedExtremeDoesNotPoisonAnchor() {
    GuardedTelemetrySession guarded = GuardedTelemetrySession.withDefaults();
    long serverMs = 10_000L;

    Vec origin = new Vec(0.0, 0.0, 0.0);
    StepResult r0 = guarded.processPosition(true, false, origin, null, serverMs);
    check(r0.action() == TelemetryAction.SKIP && r0.signal().allowedEvent(), "默认关闭遥测时首帧正常移动应 SKIP");
    check(guarded.stream() == null, "未激活高危前不应创建 ObservationStream");

    serverMs += 50L;
    Vec extremeRejected = new Vec(1e10, 0.0, 0.0);
    StepResult r1 = guarded.processPosition(false, false, extremeRejected, origin, serverMs);
    check(r1.action() == TelemetryAction.INIT_ANCHOR_ONLY, "首次高危被拒应仅触发 INIT_ANCHOR_ONLY");
    check(r1.signal().allowedEvent() && !r1.arithmeticExceptionHandled(), "预锚不应调用 observe 或触发异常");
    check(guarded.stream() != null, "预锚后应已建立 ObservationStream");
    check(guarded.stream().monitor().observations() == 0, "预锚不得消耗 monitor 观测计数");
    check(
        guarded.lastAcceptedScaledPos().equals(Vec.ZERO),
        "预锚坐标必须为 prevAccepted=(0,0,0) 缩放值，绝不能为 1e10");

    Vec prev = origin;
    for (int step = 1; step <= 4; step++) {
      serverMs += 50L;
      Vec walk = new Vec(step, 0.0, 0.0);
      StepResult res = guarded.processPosition(true, false, walk, prev, serverMs);
      check(res.action() == TelemetryAction.OBSERVE_ACCEPTED, "合法步行应进入 OBSERVE_ACCEPTED");
      check(res.signal().allowedEvent(), "第 " + step + " 帧合法步行应返回 Signal.OK，实际: " + res.signal());
      check(!res.arithmeticExceptionHandled(), "合法步行不应触发 ArithmeticException");
      check(res.innovation().isPresent(), "合法步行应产出有效 EKF 创新量");
      MotionFilter.Innovation inn = res.innovation().get();
      check(Double.isFinite(inn.squaredDistance()) && inn.squaredDistance() >= 0.0, "创新量必须有限非负");
      check(Math.abs(inn.position().x() - step * SCALE) < 0.5, "EKF 估计位置应贴合真实步行轨迹");
      prev = walk;
    }
    check(guarded.anomalyCount() == 0L, "全过程异常计数应为 0");
    System.out.println("PASS [S2]: Invariant 1 isolated (1e10,0,0) and kept 4/4 walk frames Signal.OK");
  }

  /**
   * 场景 3：普通被拒坐标零污染、prevAccepted == null 无基线边界及 NaN/Infinity 防护。
   */
  private static void test3NormalRejectedZeroPollutionNullBaselineAndNonFinite() {
    // 3a: 首帧即被拒且 prevAccepted == null
    TelemetryDecision nullPrev =
        L057_EkfAnchorIsolationGuard.decideTelemetryInput(
            false, true, false, new Vec(1e10, 0.0, 0.0), null, SCALE);
    check(nullPrev.action() == TelemetryAction.SKIP && nullPrev.scaledPos() == null,
        "prevAccepted == null 首帧被拒必须返回 SKIP");

    // 3b: NaN / Infinity 坐标及非法 scale 防护
    check(
        L057_EkfAnchorIsolationGuard.tryFiniteVec(Double.NaN, 0.0, 0.0) == null,
        "NaN 坐标必须被拦截");
    check(
        L057_EkfAnchorIsolationGuard.tryFiniteVec(Double.POSITIVE_INFINITY, 0.0, 0.0) == null,
        "+Infinity 坐标必须被拦截");
    check(
        L057_EkfAnchorIsolationGuard.tryFiniteVec(0.0, Double.NEGATIVE_INFINITY, 0.0) == null,
        "-Infinity 坐标必须被拦截");
    TelemetryDecision badScale =
        L057_EkfAnchorIsolationGuard.decideTelemetryInput(
            true, true, true, new Vec(1.0, 0.0, 0.0), Vec.ZERO, Double.NaN);
    check(badScale.action() == TelemetryAction.SKIP, "NaN scale 必须返回 SKIP");
    TelemetryDecision zeroScale =
        L057_EkfAnchorIsolationGuard.decideTelemetryInput(
            true, true, true, new Vec(1.0, 0.0, 0.0), Vec.ZERO, 0.0);
    check(zeroScale.action() == TelemetryAction.SKIP, "非正 scale 必须返回 SKIP");
    TelemetryDecision overflowScale =
        L057_EkfAnchorIsolationGuard.decideTelemetryInput(
            true, true, true, new Vec(1e308, 0.0, 0.0), Vec.ZERO, 10.0);
    check(overflowScale.action() == TelemetryAction.SKIP, "缩放溢出为 Infinity 时必须返回 SKIP");

    // 3c: 已初始化 EKF 流后注入普通超速/瞬移被拒坐标，断言返回 SKIP 且 EKF 预测与速度不被拉偏
    GuardedTelemetrySession guarded = GuardedTelemetrySession.withDefaults();
    long serverMs = 20_000L;
    Vec p0 = new Vec(0.0, 0.0, 0.0);
    Vec p1 = new Vec(1.0, 0.0, 0.0);
    StepResult initStep = guarded.processPosition(true, true, p0, null, serverMs);
    check(initStep.signal().allowedEvent() && guarded.stream() != null, "全局采样开启时首帧建立流");
    serverMs += 50L;
    StepResult walk1 = guarded.processPosition(true, true, p1, p0, serverMs);
    check(walk1.signal().allowedEvent() && walk1.innovation().isPresent(), "正常步进 1 应成功");
    int obsBeforeReject = guarded.stream().monitor().observations();
    long seqBeforeReject = guarded.telemetrySeq();

    serverMs += 50L;
    Vec teleportRejected = new Vec(50_000.0, 0.0, 50_000.0);
    StepResult rejStep = guarded.processPosition(false, true, teleportRejected, p1, serverMs);
    check(rejStep.action() == TelemetryAction.SKIP, "流已初始化后普通被拒坐标必须返回 SKIP");
    check(guarded.stream().monitor().observations() == obsBeforeReject, "被拒帧不得增加观测计数");
    check(guarded.telemetrySeq() == seqBeforeReject, "被拒帧不得推进 telemetrySeq");

    serverMs += 50L;
    Vec p2 = new Vec(2.0, 0.0, 0.0);
    StepResult walk2 = guarded.processPosition(true, true, p2, p1, serverMs);
    check(walk2.signal().allowedEvent() && walk2.innovation().isPresent(), "被拒后下一合法步进应正常");
    MotionFilter.Innovation inn2 = walk2.innovation().get();
    check(Math.abs(inn2.position().x() - 2.0 * SCALE) < 0.05, "EKF 位置未被瞬移被拒坐标拉偏");
    check(Math.abs(inn2.velocity().x()) < 5.0, "EKF 速度未被瞬移被拒坐标拉偏");
    System.out.println("PASS [S3]: Normal reject zero-pollution, null-baseline & NaN/Inf guards verified");
  }

  /**
   * 场景 4：不变量 2 异常即时重同步与 HORIZON 边界验证。
   * 人为在合法流中触发单次 MotionFilter.observe 的 ArithmeticException("Rejected unstable EKF velocity")，
   * 验证当帧如实返回 DISCONTINUITY(85) 并即时重同步，随后 50ms 合法步行立刻恢复 Signal.OK；
   * 同时覆盖 observations() >= SequentialMonitor.HORIZON 边界。
   */
  private static void test4Invariant2ArithmeticExceptionResyncAndHorizonBoundary() {
    GuardedTelemetrySession guarded = GuardedTelemetrySession.withDefaults();
    long serverMs = 30_000L;
    Vec p0 = new Vec(0.0, 0.0, 0.0);
    Vec p1 = new Vec(1.0, 0.0, 0.0);
    guarded.processPosition(true, true, p0, null, serverMs);
    serverMs += 50L;
    guarded.processPosition(true, true, p1, p0, serverMs);

    // 注入大跨度未预重锚坐标，触发 MotionFilter.observe 抛 ArithmeticException("Rejected unstable EKF velocity")
    serverMs += 50L;
    Vec extremeJumpScaled = new Vec(1e8, 0.0, 0.0);
    Vec lastSafeScaled = p1.scale(SCALE);
    StepResult exStep =
        guarded.observeAcceptedScaled(extremeJumpScaled, lastSafeScaled, serverMs * 1_000_000L);
    check(exStep.arithmeticExceptionHandled(), "极端大跨度观测必须触发 ArithmeticException 路径");
    check(
        exStep.signal().kind() == Signal.Kind.DISCONTINUITY && exStep.signal().weight() == 85,
        "异常当帧必须如实上报 DISCONTINUITY(85)，实际: " + exStep.signal());
    check(guarded.telemetrySeq() == 0L, "异常重同步后 telemetrySeq 必须归零");
    check(guarded.lastAcceptedScaledPos().equals(lastSafeScaled), "重同步锚点必须回退至最后合法缩放坐标");

    // 紧随其后 50ms 发送合法步行，断言立即恢复 Signal.OK（零粘性误报）
    serverMs += 50L;
    Vec p2 = new Vec(2.0, 0.0, 0.0);
    StepResult recover = guarded.processPosition(true, true, p2, p1, serverMs);
    check(recover.signal().allowedEvent(), "重同步后 50ms 合法步行必须立即恢复 Signal.OK，实际: " + recover.signal());
    check(!recover.arithmeticExceptionHandled(), "恢复帧不应再触发 ArithmeticException");
    check(recover.innovation().isPresent(), "恢复帧应产出正常创新量");
    check(Math.abs(recover.innovation().get().position().x() - 2.0 * SCALE) < 0.05, "恢复帧 EKF 锚点对齐合法坐标");

    // HORIZON 边界测试：填满 SequentialMonitor.HORIZON 后调用 resyncAnchorAfterArithmeticException
    SplitCalibration cal = L057_EkfAnchorIsolationGuard.defaultCalibration();
    long epochNanos = 1_000_000_000L;
    ObservationStream fullStream =
        new ObservationStream(
            cal, L057_EkfAnchorIsolationGuard.DEFAULT_DYNAMICS, Vec.ZERO, Vec.ZERO, epochNanos);
    long seq = 0L;
    long ts = epochNanos;
    for (int i = 0; i < SequentialMonitor.HORIZON; i++) {
      seq++;
      ts += 20_000_000L;
      fullStream.observeMotionOnly(
          new MotionFilter.Frame(seq, ts, ts, 20.0, new Vec(i * 0.001, 0.0, 0.0), Vec.ZERO));
    }
    check(
        fullStream.monitor().observations() == SequentialMonitor.HORIZON,
        "测试流应恰好填满 SequentialMonitor.HORIZON");

    AtomicLong cursorCalled = new AtomicLong(-1L);
    ResyncOutcome horizonOutcome =
        L057_EkfAnchorIsolationGuard.resyncAnchorAfterArithmeticException(
            fullStream, lastSafeScaled, ts + 50_000_000L, cursorCalled::set);
    check(
        horizonOutcome.status() == ResyncStatus.REQUIRES_NEW_EPOCH,
        "达到 HORIZON 时必须返回 REQUIRES_NEW_EPOCH 而非抛 IllegalStateException，实际: " + horizonOutcome);
    check(
        horizonOutcome.discontinuitySignal().kind() == Signal.Kind.DISCONTINUITY
            && horizonOutcome.discontinuitySignal().weight() == 85,
        "HORIZON 边界仍须保留 DISCONTINUITY(85) 契约");

    // 额外校验无效输入防护
    ResyncOutcome nullStreamOutcome =
        L057_EkfAnchorIsolationGuard.resyncAnchorAfterArithmeticException(
            null, lastSafeScaled, ts, cursorCalled::set);
    check(
        nullStreamOutcome.status() == ResyncStatus.SKIPPED_INVALID_INPUT,
        "null stream 应安全返回 SKIPPED_INVALID_INPUT");
    System.out.println("PASS [S4]: Invariant 2 ArithmeticException resync & HORIZON boundary verified");
  }

  /**
   * 场景 5：确定性混合模糊序列（200 轮）。
   * 固定种子混合随机合法步行、极端被拒坐标、普通超速被拒、停顿 > 1.9s 与偶发授权极端跃变异常，
   * 断言被拒帧从未污染 EKF 锚点且异常帧后下一合法帧 100% 恢复 Signal.OK。
   */
  private static void test5DeterministicMixedFuzzSequence() {
    GuardedTelemetrySession guarded = GuardedTelemetrySession.withDefaults();
    Random rng = new Random(0x57_0808L);
    long serverMs = 50_000L;
    Vec accepted = new Vec(0.0, 0.0, 0.0);

    // 初始合法基线
    guarded.processPosition(true, false, accepted, null, serverMs);

    int rejectedCount = 0;
    int walkCount = 0;
    int pauseCount = 0;
    int anomalyRecovered = 0;

    for (int round = 0; round < 200; round++) {
      int mode = rng.nextInt(10);
      if (mode < 2) {
        // 极端有限被拒坐标
        serverMs += 50L;
        int obsBefore = guarded.stream() == null ? 0 : guarded.stream().monitor().observations();
        Vec anchorBefore = guarded.lastAcceptedScaledPos();
        Vec extreme = new Vec((rng.nextBoolean() ? 1e10 : -1e10), 0.0, 1e9);
        StepResult res = guarded.processPosition(false, false, extreme, accepted, serverMs);
        check(
            res.action() == TelemetryAction.INIT_ANCHOR_ONLY || res.action() == TelemetryAction.SKIP,
            "模糊轮 " + round + " 极端被拒帧绝不能进入 OBSERVE_ACCEPTED");
        if (anchorBefore != null) {
          check(
              guarded.lastAcceptedScaledPos().equals(anchorBefore),
              "模糊轮 " + round + " 极端被拒帧不得改变已有锚点");
        }
        check(
            guarded.stream().monitor().observations() == obsBefore,
            "模糊轮 " + round + " 极端被拒帧不得推进观测计数");
        rejectedCount++;
      } else if (mode < 4) {
        // 普通超速/瞬移被拒坐标
        serverMs += 50L;
        int obsBefore = guarded.stream() == null ? 0 : guarded.stream().monitor().observations();
        Vec speedReject = new Vec(accepted.x() + 25_000.0, 0.0, accepted.z() - 25_000.0);
        StepResult res = guarded.processPosition(false, false, speedReject, accepted, serverMs);
        check(res.action() != TelemetryAction.OBSERVE_ACCEPTED, "普通被拒帧不得进入 OBSERVE_ACCEPTED");
        if (guarded.stream() != null) {
          check(
              guarded.stream().monitor().observations() == obsBefore,
              "普通被拒帧不得推进观测计数");
        }
        rejectedCount++;
      } else if (mode == 4) {
        // 停顿 > 1.9s 后恢复合法步行
        serverMs += 2_100L;
        Vec next = new Vec(accepted.x() + 1.0, 0.0, accepted.z() + 0.5);
        StepResult res = guarded.processPosition(true, false, next, accepted, serverMs);
        check(res.signal().allowedEvent(), "模糊轮 " + round + " 停顿 > 1.9s 静默重锚后应为 Signal.OK");
        accepted = next;
        pauseCount++;
      } else if (mode == 5 && guarded.stream() != null) {
        // 模拟授权流内触发 ArithmeticException 后立即恢复
        serverMs += 50L;
        StepResult exRes =
            guarded.observeAcceptedScaled(
                new Vec(1e8, 0.0, 0.0), accepted.scale(SCALE), serverMs * 1_000_000L);
        check(exRes.arithmeticExceptionHandled(), "模糊轮 " + round + " 应捕获并处理 ArithmeticException");
        check(exRes.signal().kind() == Signal.Kind.DISCONTINUITY, "异常帧须上报 DISCONTINUITY");

        serverMs += 50L;
        Vec next = new Vec(accepted.x() + 1.0, 0.0, accepted.z());
        StepResult recRes = guarded.processPosition(true, false, next, accepted, serverMs);
        check(recRes.signal().allowedEvent(), "模糊轮 " + round + " 异常后下一合法帧必须 100% 恢复 Signal.OK");
        accepted = next;
        anomalyRecovered++;
      } else {
        // 正常合法步行
        serverMs += 50L;
        double dx = (rng.nextDouble() - 0.5) * 2.0;
        double dz = (rng.nextDouble() - 0.5) * 2.0;
        Vec next = new Vec(accepted.x() + dx, 0.0, accepted.z() + dz);
        StepResult res = guarded.processPosition(true, false, next, accepted, serverMs);
        check(res.signal().allowedEvent(), "模糊轮 " + round + " 正常步行应返回 Signal.OK");
        accepted = next;
        walkCount++;
      }
    }
    check(
        rejectedCount > 0 && walkCount > 0 && pauseCount > 0 && anomalyRecovered > 0,
        "模糊测试须覆盖所有分支: rejected="
            + rejectedCount
            + " walk="
            + walkCount
            + " pause="
            + pauseCount
            + " anomalyRecovered="
            + anomalyRecovered);
    System.out.println(
        "PASS [S5]: 200-round fuzz verified (rejected="
            + rejectedCount
            + ", walk="
            + walkCount
            + ", pause="
            + pauseCount
            + ", anomalyRecovered="
            + anomalyRecovered
            + ")");
  }
}
