package org.jfzr.fairplay;

import io.netty.channel.embedded.EmbeddedChannel;
import java.util.List;
import java.util.Map;
import org.jfzr.fairplay.telemetry.ReviewFamily;
import org.jfzr.physics.ServerPhysicsWorld;
import org.jfzr.physics.SweptColliderCCD;
import org.jfzr.physics.Vec;
import org.jfzr.session.Session;

/**
 * 精准回归测试：验证遥测传送坐标缩放一致性、单次弱网卡顿有界容差，以及观察模式 SPEED 软锚点收敛与反绕过边界。
 */
public final class FairPlayMovementWarpAndStallRegression {
  private static final MovementConsistencyValidator.Bounds SAFE_BOUNDS =
      new MovementConsistencyValidator.Bounds(
          new Vec(-100_000.0, -10_000.0, -100_000.0), new Vec(100_000.0, 10_000.0, 100_000.0));
  private static final MovementConsistencyValidator.Authority DEFAULT_AUTHORITY =
      new MovementConsistencyValidator.Authority(600.0, 1.5, 1.2, 200.0, 600.0, 1000L, 981.0);

  private static int assertions;

  private static void check(boolean condition, String label) {
    if (!condition) {
      throw new AssertionError("FAILED: " + label);
    }
    assertions++;
  }

  public static void main(String[] args) throws Exception {
    verifyWarpTelemetryScalingPositiveAndNegative();
    verifySingleThreeSecondStallNoDeadlock();
    verifyLongStallSoftReconcileAndAntiBypass();
    System.out.println("FairPlayMovementWarpAndStallRegression PASS assertions=" + assertions);
  }

  private static void verifyWarpTelemetryScalingPositiveAndNegative() throws Exception {
    String prevSampling = System.getProperty(FairPlayReportBridge.TELEMETRY_SAMPLING_PROP);
    String prevEnforce = System.getProperty(FairPlayReportBridge.ENFORCE_REPORTS_PROP);
    System.setProperty(FairPlayReportBridge.TELEMETRY_SAMPLING_PROP, "true");
    System.setProperty(FairPlayReportBridge.ENFORCE_REPORTS_PROP, "false");
    FairPlayReportBridge.clearArchivedTelemetry();

    EmbeddedChannel originCh = new EmbeddedChannel();
    EmbeddedChannel offsetCh = new EmbeddedChannel();
    Session originSession = newSession("fp-warp-origin", 9101, "warp_origin", 5101, originCh);
    Session offsetSession = newSession("fp-warp-offset", 9102, "warp_offset", 5102, offsetCh);
    try {
      ReviewFamily.Report originReport = runWarpStepSequence(originSession, 0f);
      check(originReport.reviewStreams() == 0, "原点传送步进 reviewStreams == 0");
      check(originReport.bh() == 0 && originReport.by() == 0, "原点传送步进 bh == 0 && by == 0");
      FairPlayReportBridge.clear(originSession);
      FairPlayReportBridge.clearArchivedTelemetry();

      ReviewFamily.Report offsetReport = runWarpStepSequence(offsetSession, 5000f);
      check(
          offsetReport.reviewStreams() == 0,
          "非原点传送步进 reviewStreams == 0, got=" + offsetReport.reviewStreams());
      check(
          offsetReport.bh() == 0 && offsetReport.by() == 0,
          "非原点传送步进 bh == 0 && by == 0, got bh="
              + offsetReport.bh()
              + " by="
              + offsetReport.by());

      // 阴性对照：合法传送至 (5000,0,0) 后，真正 5000 单位异常瞬移仍须触发 DISCONTINUITY。
      FairPlayReportBridge.recordWarp(offsetSession, new float[] {5000f, 0f, 0f});
      Thread.sleep(55L);
      Signal teleport =
          FairPlayReportBridge.checkPosition(
              null, offsetSession, new float[] {10_000f, 0f, 0f}, 20_000L);
      check(
          teleport.kind() == Signal.Kind.DISCONTINUITY && !teleport.allowedEvent(),
          "传送后真实 5000 单位异常瞬移仍触发 DISCONTINUITY, got=" + teleport);
    } finally {
      FairPlayReportBridge.clear(originSession);
      FairPlayReportBridge.clear(offsetSession);
      FairPlayReportBridge.clearArchivedTelemetry();
      originCh.close();
      offsetCh.close();
      restoreProperty(FairPlayReportBridge.TELEMETRY_SAMPLING_PROP, prevSampling);
      restoreProperty(FairPlayReportBridge.ENFORCE_REPORTS_PROP, prevEnforce);
    }
  }

  private static ReviewFamily.Report runWarpStepSequence(Session session, float baseX)
      throws InterruptedException {
    long clientTs = 1000L;
    Signal init =
        FairPlayReportBridge.checkPosition(null, session, new float[] {baseX, 0f, 0f}, clientTs);
    check(init.allowedEvent(), "初始位置同步应放行");
    for (int i = 0; i < 12; i++) {
      FairPlayReportBridge.recordWarp(session, new float[] {baseX, 0f, 0f});
      Thread.sleep(55L);
      clientTs += 50L;
      Signal step =
          FairPlayReportBridge.checkPosition(
              null, session, new float[] {baseX + 5f, 0f, 0f}, clientTs);
      check(step.allowedEvent(), "第 " + (i + 1) + " 次传送后正常迈步应放行: " + step);
    }
    check(FairPlayReportBridge.telemetryObservations(session) >= 12, "遥测应记录至少 12 次步进观测");
    return FairPlayReportBridge.reviewActiveTelemetryDetailed().report();
  }

  private static void verifySingleThreeSecondStallNoDeadlock() {
    MovementConsistencyValidator validator = newValidator(false);
    FairPlayEnforcementEngine scorer =
        new FairPlayEnforcementEngine(FairPlayEnforcementEngine.Policy.standard());
    check(
        validator
            .observe(
                0L,
                0L,
                Vec.ZERO,
                0.0,
                DEFAULT_AUTHORITY,
                MovementConsistencyValidator.Transition.STAGE_ENTRY,
                true)
            .allowedEvent(),
        "初始化入场锚点");

    // 1200 u/s (< 1280 u/s) 经历单次 3.0s 弱网卡顿位移 3600 单位。
    Signal stall =
        validator.observe(
            3000L,
            3000L,
            new Vec(3600.0, 0.0, 0.0),
            0.0,
            DEFAULT_AUTHORITY,
            MovementConsistencyValidator.Transition.NONE,
            true);
    check(stall == Signal.OK, "单次 3.0s 合法速度卡顿帧应直接放行: " + stall);
    check(
        validator.lastAccepted().equals(new Vec(3600.0, 0.0, 0.0)),
        "卡顿放行后 accepted 锚点应推进至 (3600, 0, 0)");
    FairPlayEnforcementEngine.Decision lastDecision = scorer.assess(101L, 3000L, stall);

    int speedCount = 0;
    for (int i = 1; i <= 10; i++) {
      long ts = 3000L + i * 50L;
      Signal idle =
          validator.observe(
              ts,
              ts,
              new Vec(3600.0, 0.0, 0.0),
              0.0,
              DEFAULT_AUTHORITY,
              MovementConsistencyValidator.Transition.NONE,
              true);
      if (idle.kind() == Signal.Kind.SPEED) {
        speedCount++;
      }
      check(idle == Signal.OK, "卡顿后第 " + i + " 帧原地静止应为 OK: " + idle);
      lastDecision = scorer.assess(101L, ts, idle);
    }
    check(speedCount == 0, "卡顿后 10 帧原地静止触发 SPEED 次数必须为 0");
    check(
        lastDecision.grade() == FairPlayEnforcementEngine.Grade.PASS
            || lastDecision.grade() == FairPlayEnforcementEngine.Grade.OBSERVE,
        "最终处置等级应保持 PASS/OBSERVE，不得触发 AUTO_SUSPEND: " + lastDecision);
  }

  private static void verifyLongStallSoftReconcileAndAntiBypass() {
    verifyOverWindowStallSoftReconcile();
    verifyCooldownSecondStallAndSustainedSpeedHack();
    verifyDiscontinuityAndWallClipNeverReconcile();
  }

  private static void verifyOverWindowStallSoftReconcile() {
    MovementConsistencyValidator validator = newValidator(false);
    FairPlayEnforcementEngine scorer =
        new FairPlayEnforcementEngine(FairPlayEnforcementEngine.Policy.standard());
    validator.observe(
        0L,
        0L,
        Vec.ZERO,
        0.0,
        DEFAULT_AUTHORITY,
        MovementConsistencyValidator.Transition.STAGE_ENTRY,
        true);

    // 6.5s 超窗卡顿（超过 5.0s 上限），位移 3600 超出 2.0s 常规预算但未越过 DISCONTINUITY。
    Signal overWindow =
        validator.observe(
            6500L,
            6500L,
            new Vec(3600.0, 0.0, 0.0),
            0.0,
            DEFAULT_AUTHORITY,
            MovementConsistencyValidator.Transition.NONE,
            true);
    check(
        overWindow.kind() == Signal.Kind.SPEED && !overWindow.allowedEvent(),
        "6.5s 超窗卡顿首帧应如实触发 SPEED: " + overWindow);
    check(
        validator.lastAccepted().equals(new Vec(3600.0, 0.0, 0.0)),
        "观察模式 SPEED 拒帧后锚点应软收敛至 (3600, 0, 0)");
    FairPlayEnforcementEngine.Decision decision = scorer.assess(201L, 6500L, overWindow);

    for (int i = 1; i <= 10; i++) {
      long ts = 6500L + i * 50L;
      Signal idle =
          validator.observe(
              ts,
              ts,
              new Vec(3600.0, 0.0, 0.0),
              0.0,
              DEFAULT_AUTHORITY,
              MovementConsistencyValidator.Transition.NONE,
              true);
      check(idle == Signal.OK, "超窗卡顿软收敛后第 " + i + " 帧静止应为 OK: " + idle);
      decision = scorer.assess(201L, ts, idle);
    }
    check(
        decision.grade() != FairPlayEnforcementEngine.Grade.AUTO_SUSPEND,
        "超窗单帧卡顿后静止不得锁死升级为 AUTO_SUSPEND: " + decision);
  }

  private static void verifyCooldownSecondStallAndSustainedSpeedHack() {
    MovementConsistencyValidator validator = newValidator(false);
    FairPlayEnforcementEngine scorer =
        new FairPlayEnforcementEngine(FairPlayEnforcementEngine.Policy.standard());
    validator.observe(
        0L,
        0L,
        Vec.ZERO,
        0.0,
        DEFAULT_AUTHORITY,
        MovementConsistencyValidator.Transition.STAGE_ENTRY,
        true);

    // 首次 3.0s 合法卡顿消耗冷却配额。
    Signal firstStall =
        validator.observe(
            3000L,
            3000L,
            new Vec(3600.0, 0.0, 0.0),
            0.0,
            DEFAULT_AUTHORITY,
            MovementConsistencyValidator.Transition.NONE,
            true);
    check(firstStall == Signal.OK, "首次 3.0s 卡顿应放行");

    // 冷却期（15s）内第 2 次 3.0s 伪造卡顿必须立即触发 SPEED。
    Signal secondStall =
        validator.observe(
            6000L,
            6000L,
            new Vec(7200.0, 0.0, 0.0),
            0.0,
            DEFAULT_AUTHORITY,
            MovementConsistencyValidator.Transition.NONE,
            true);
    check(
        secondStall.kind() == Signal.Kind.SPEED && !secondStall.allowedEvent(),
        "冷却期内第 2 次 3.0s 伪造卡顿应触发 SPEED: " + secondStall);
    FairPlayEnforcementEngine.Decision decision = scorer.assess(202L, 6000L, secondStall);

    // 随后持续 2000 u/s 加速外挂（每 50ms 位移 100 > 1280 * 0.05 = 64），预算已清零，每帧均应触发 SPEED。
    double x = 7200.0;
    for (int i = 1; i <= 4; i++) {
      long ts = 6000L + i * 50L;
      x += 100.0;
      Signal cheat =
          validator.observe(
              ts,
              ts,
              new Vec(x, 0.0, 0.0),
              0.0,
              DEFAULT_AUTHORITY,
              MovementConsistencyValidator.Transition.NONE,
              true);
      check(
          cheat.kind() == Signal.Kind.SPEED && !cheat.allowedEvent(),
          "持续 2000 u/s 外挂第 " + i + " 帧应持续触发 SPEED: " + cheat);
      decision = scorer.assess(202L, ts, cheat);
    }
    check(
        decision.grade() == FairPlayEnforcementEngine.Grade.QUARANTINE
            || decision.grade() == FairPlayEnforcementEngine.Grade.AUTO_SUSPEND,
        "重复卡顿与持续加速必须累积至 QUARANTINE/AUTO_SUSPEND: " + decision);
  }

  private static void verifyDiscontinuityAndWallClipNeverReconcile() {
    // 1) DISCONTINUITY 5000 单位瞬移不享受软锚点收敛。
    MovementConsistencyValidator openValidator = newValidator(false);
    openValidator.observe(
        0L,
        0L,
        Vec.ZERO,
        0.0,
        DEFAULT_AUTHORITY,
        MovementConsistencyValidator.Transition.STAGE_ENTRY,
        true);
    Signal hugeJump =
        openValidator.observe(
            50L,
            50L,
            new Vec(5000.0, 0.0, 0.0),
            0.0,
            DEFAULT_AUTHORITY,
            MovementConsistencyValidator.Transition.NONE,
            true);
    check(
        hugeJump.kind() == Signal.Kind.DISCONTINUITY && !hugeJump.allowedEvent(),
        "5000 单位瞬移必须触发 DISCONTINUITY: " + hugeJump);
    check(
        openValidator.lastAccepted().equals(Vec.ZERO),
        "DISCONTINUITY 拒帧严禁推进 accepted 锚点");

    // 2) 穿墙超速坐标必须改判 GEOMETRY 且不得覆盖 accepted 锚点。
    MovementConsistencyValidator wallValidator = newValidator(true);
    wallValidator.observe(
        0L,
        0L,
        Vec.ZERO,
        0.0,
        DEFAULT_AUTHORITY,
        MovementConsistencyValidator.Transition.STAGE_ENTRY,
        true);
    // 位移 600 超过单帧 50ms allowance (460.92 + 64 = 524.92) 但未达 DISCONTINUITY，且穿越 x=100 处的阻挡墙。
    Signal wallClip =
        wallValidator.observe(
            50L,
            50L,
            new Vec(600.0, 0.0, 0.0),
            0.0,
            DEFAULT_AUTHORITY,
            MovementConsistencyValidator.Transition.NONE,
            true);
    check(
        wallClip.kind() == Signal.Kind.GEOMETRY && !wallClip.allowedEvent(),
        "穿墙超速帧在软收敛模式下必须改判 GEOMETRY: " + wallClip);
    check(
        wallValidator.lastAccepted().equals(Vec.ZERO),
        "穿墙坐标严禁覆盖 accepted 锚点");
  }

  private static MovementConsistencyValidator newValidator(boolean withWall) {
    List<SweptColliderCCD.Box> walls =
        withWall
            ? List.of(
                new SweptColliderCCD.Box(1, new Vec(100.0, -10.0, -50.0), new Vec(110.0, 50.0, 50.0)))
            : List.of();
    ServerPhysicsWorld world = new ServerPhysicsWorld(withWall, walls, List.of(), false, ignored -> {});
    return new MovementConsistencyValidator(world, SAFE_BOUNDS);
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

  private static void restoreProperty(String key, String previous) {
    if (previous == null) {
      System.clearProperty(key);
    } else {
      System.setProperty(key, previous);
    }
  }
}
