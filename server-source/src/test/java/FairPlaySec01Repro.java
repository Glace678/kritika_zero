// 【模块职责】复现并回归验证 SEC-01 红队 CASE 3A/3B/3C 及高延迟正常场景零误报。
// 【上游入口与下游输出】独立调用 MovementConsistencyValidator、FairPlayReportBridge 与 P12CombatReports，输出 JSON 断言统计。
// 【线程模型与不变量】单线程隔离会话与临时 SQLite，不共享外部状态；测试结束恢复系统属性并清理临时目录。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 SEC-01 检测阈值后必须复跑本入口及 P12CombatReportRegression。

import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.SplittableRandom;
import org.jfzr.data.Database;
import org.jfzr.fairplay.FairPlayReportBridge;
import org.jfzr.fairplay.MovementConsistencyValidator;
import org.jfzr.fairplay.Signal;
import org.jfzr.feature.P12CombatReports;
import org.jfzr.physics.ServerPhysicsWorld;
import org.jfzr.physics.Vec;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class FairPlaySec01Repro {
  private static int assertions;

  private static void check(boolean pass, String label) {
    if (!pass) {
      throw new AssertionError(label);
    }
    assertions++;
  }

  private static void put32(byte[] body, int offset, int value) {
    body[offset] = (byte) (value & 0xFF);
    body[offset + 1] = (byte) ((value >>> 8) & 0xFF);
    body[offset + 2] = (byte) ((value >>> 16) & 0xFF);
    body[offset + 3] = (byte) ((value >>> 24) & 0xFF);
  }

  private static void put64(byte[] body, int offset, long value) {
    for (int i = 0; i < 8; i++) {
      body[offset + i] = (byte) ((value >>> (8 * i)) & 0xFF);
    }
  }

  private static byte[] healBody(int serial, long deltaHp) {
    byte[] body = new byte[21];
    put32(body, 0, serial);
    put64(body, 4, deltaHp);
    body[12] = 1;
    body[13] = 7;
    return body;
  }

  private static byte[] mpBatchBody(int[] serials, int[] deltas) {
    byte[] body = new byte[8 + serials.length * 8];
    put32(body, 0, 1);
    put32(body, 4, serials.length);
    for (int i = 0; i < serials.length; i++) {
      put32(body, 8 + i * 8, serials[i]);
      put32(body, 12 + i * 8, deltas[i]);
    }
    return body;
  }

  private static MovementConsistencyValidator newValidator() {
    var world = new ServerPhysicsWorld(false, java.util.List.of(), java.util.List.of(), false, ignored -> {});
    var bounds = new MovementConsistencyValidator.Bounds(
        new Vec(-100_000, -10_000, -100_000), new Vec(100_000, 10_000, 100_000));
    return new MovementConsistencyValidator(world, bounds);
  }

  private static void verifyCase3aClockRollbackBypass() {
    var auth = new MovementConsistencyValidator.Authority(600.0, 1.5, 1.2, 200.0, 120.0, 1000L);
    var validator = newValidator();
    check(
        validator.observe(0L, 0L, Vec.ZERO, 0.0, auth, MovementConsistencyValidator.Transition.STAGE_ENTRY)
            == Signal.OK,
        "CASE 3A 锚点初始化");
    for (int step = 1; step <= 5; step++) {
      Signal sig =
          validator.observe(
              step * 1000L, step * 20_000L, Vec.ZERO, 0.0, auth, MovementConsistencyValidator.Transition.NONE);
      check(sig == Signal.OK, "CASE 3A 窗口内前跳步骤 " + step);
    }
    Signal triggered =
        validator.observe(6000L, 99_999L, Vec.ZERO, 0.0, auth, MovementConsistencyValidator.Transition.NONE);
    check(
        triggered.kind() == Signal.Kind.CLOCK && triggered.hard(),
        "CASE 3A 20倍前跳+1ms微回退必须在首个6秒窗口触发CLOCK");

    // 验证 1.5x 中等变速 + 窗口末尾 1ms 微回退在第二窗口触发 CLOCK
    var mild = newValidator();
    check(
        mild.observe(0L, 0L, Vec.ZERO, 0.0, auth, MovementConsistencyValidator.Transition.STAGE_ENTRY)
            == Signal.OK,
        "中等变速锚点");
    check(
        mild.observe(5500L, 9000L, Vec.ZERO, 0.0, auth, MovementConsistencyValidator.Transition.NONE)
            == Signal.OK,
        "中等变速窗口1前跳");
    check(
        mild.observe(6000L, 8999L, Vec.ZERO, 0.0, auth, MovementConsistencyValidator.Transition.NONE)
            == Signal.OK,
        "中等变速窗口1末尾微回退推进drift=1");
    check(
        mild.observe(11_500L, 18_000L, Vec.ZERO, 0.0, auth, MovementConsistencyValidator.Transition.NONE)
            == Signal.OK,
        "中等变速窗口2前跳");
    Signal mildClock =
        mild.observe(12_000L, 17_999L, Vec.ZERO, 0.0, auth, MovementConsistencyValidator.Transition.NONE);
    check(mildClock.kind() == Signal.Kind.CLOCK, "中等变速连续两窗口+微回退触发CLOCK");
  }

  private static void verifyHighLatencyClockZeroFalsePositive() {
    var auth = new MovementConsistencyValidator.Authority(600.0, 1.5, 1.2, 200.0, 120.0, 1000L);
    var validator = newValidator();
    var rand = new SplittableRandom(0x5EC01L);
    check(
        validator.observe(0L, 0L, Vec.ZERO, 0.0, auth, MovementConsistencyValidator.Transition.STAGE_ENTRY)
            == Signal.OK,
        "高延迟正常玩家锚点");
    long serverMs = 0L;
    long maxClient = 0L;
    int falsePositives = 0;
    for (int i = 1; i <= 300; i++) {
      long baseClient = i * 100L;
      long rtt = rand.nextLong(200L, 401L);
      serverMs = Math.max(serverMs + 10L, baseClient + rtt);
      long clientMs = (i % 15 == 0) ? Math.max(0L, maxClient - rand.nextLong(100L, 801L)) : baseClient;
      maxClient = Math.max(maxClient, clientMs);
      Signal sig =
          validator.observe(serverMs, clientMs, Vec.ZERO, 0.0, auth, MovementConsistencyValidator.Transition.NONE);
      if (!sig.allowedEvent()) {
        falsePositives++;
      }
    }
    check(falsePositives == 0, "高延迟RTT 200-400ms与100-800ms乱序零误报");
  }

  private static void verifyCase3bAirSlopeFlightBypass() throws Exception {
    Path dir = Files.createTempDirectory("sec01-case3b-");
    Path dbPath = dir.resolve("case3b.sqlite");
    Session session = new Session("sec01-case3b-session", null, Stage.GAME);
    session.characterId(501);
    session.account("sec01_slope_attacker");
    session.playerSerial(1501);
    try (Database db = new Database(dbPath.toString())) {
      check(
          FairPlayReportBridge.checkPosition(db, session, new float[] {0f, 0f, 0f}, 1000L) == Signal.OK,
          "CASE 3B 地面锚点OK");
      int flightViolations = 0;
      float x = 0f;
      float y = 0f;
      for (int step = 1; step <= 50; step++) {
        x += 4.5f;
        y += 2.0f;
        Signal sig =
            FairPlayReportBridge.checkPosition(db, session, new float[] {x, y, 0f}, 1000L + step * 50L);
        if (sig.kind() == Signal.Kind.FLIGHT) {
          flightViolations++;
        }
      }
      check(flightViolations > 0, "CASE 3B 空气斜坡50步爬升必须触发FLIGHT告警");

      // 合法短坡(<=6.0) + 平稳段确认 + 正常起跳落地 -> 零误报
      FairPlayReportBridge.clear(session);
      check(
          FairPlayReportBridge.checkPosition(db, session, new float[] {0f, 0f, 0f}, 5000L) == Signal.OK,
          "合法短坡锚点OK");
      for (int step = 1; step <= 3; step++) {
        Signal sig =
            FairPlayReportBridge.checkPosition(
                db, session, new float[] {step * 5f, step * 2f, 0f}, 5000L + step * 50L);
        check(sig == Signal.OK, "合法短坡步进 " + step + " 零误报");
      }
      check(
          FairPlayReportBridge.checkPosition(db, session, new float[] {20f, 6f, 0f}, 5200L) == Signal.OK,
          "平台平稳段着陆确认零误报");
      check(
          FairPlayReportBridge.checkPosition(db, session, new float[] {25f, 30f, 0f}, 5250L) == Signal.OK,
          "正常起跳零误报");
      check(
          FairPlayReportBridge.checkPosition(db, session, new float[] {30f, 6f, 0f}, 5300L) == Signal.OK,
          "正常落地零误报");
    } finally {
      FairPlayReportBridge.clear(session);
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(dir);
    }
  }

  private static void verifyCase3cCombatResourceBypass() throws Exception {
    Path dir = Files.createTempDirectory("sec01-case3c-");
    Path dbPath = dir.resolve("case3c.sqlite");
    String prevEnforce = System.getProperty(FairPlayReportBridge.ENFORCE_REPORTS_PROP);
    Session session = new Session("sec01-case3c-session", null, Stage.GAME);
    session.characterId(502);
    session.account("sec01_resource_attacker");
    session.playerSerial(1502);
    session.actorStatusValues(Map.of("MaxHp", 10_000.0, "MaxMp", 10_000.0));
    session.combatPlayerHp(1_000.0);
    session.combatPlayerMp(0.0);
    try (Database db = new Database(dbPath.toString())) {
      System.setProperty(FairPlayReportBridge.ENFORCE_REPORTS_PROP, "true");

      // 拆分回血：连续两次 50% 回血 -> 第一次通过，第二次触发 HP 且被拒绝
      P12CombatReports.handle(
          db, session, new Packet(P12CombatReports.OP_HEAL, healBody(1502, 5_000L)), null, null);
      check(FairPlayReportBridge.lastSignal(session) == Signal.OK, "CASE 3C 首次50%回血放行");
      check(session.combatPlayerHp() == 6_000.0, "CASE 3C 首次50%回血写入HP");

      P12CombatReports.handle(
          db, session, new Packet(P12CombatReports.OP_HEAL, healBody(1502, 5_000L)), null, null);
      check(
          FairPlayReportBridge.lastSignal(session).kind() == Signal.Kind.HP,
          "CASE 3C 2秒内第二次50%回血触发HP告警");
      check(session.combatPlayerHp() == 6_000.0, "CASE 3C 强制模式下第二次回血被拒");

      // 单包 20 条 +500 MP -> 整包汇总超限触发 RESOURCE 且整包被拒
      int[] serials = new int[20];
      int[] deltas = new int[20];
      for (int i = 0; i < 20; i++) {
        serials[i] = 1502;
        deltas[i] = 500;
      }
      P12CombatReports.handle(
          db,
          session,
          new Packet(P12CombatReports.OP_CHANGE_MP_RESULTS, mpBatchBody(serials, deltas)),
          null,
          null);
      check(
          FairPlayReportBridge.lastSignal(session).kind() == Signal.Kind.RESOURCE,
          "CASE 3C 单包20条+500 MP触发RESOURCE告警");
      check(session.combatPlayerMp() == 0.0, "CASE 3C 强制模式下单包20条回蓝整包被拒");

      // 混合正负抵消企图 (+9000, -8900) 仍按正增量总和拦截
      P12CombatReports.handle(
          db,
          session,
          new Packet(
              P12CombatReports.OP_CHANGE_MP_RESULTS,
              mpBatchBody(new int[] {1502, 1502}, new int[] {9_000, -8_900})),
          null,
          null);
      check(
          FairPlayReportBridge.lastSignal(session).kind() == Signal.Kind.RESOURCE,
          "正负抵消回蓝包仍触发RESOURCE");
      check(session.combatPlayerMp() == 0.0, "正负抵消回蓝包被拒");

      // 冷却间隔(2秒)外单次合法 45% 药水回复 -> 零误报
      Thread.sleep(2_050L);
      P12CombatReports.handle(
          db, session, new Packet(P12CombatReports.OP_HEAL, healBody(1502, 4_000L)), null, null);
      check(FairPlayReportBridge.lastSignal(session) == Signal.OK, "冷却外合法回血药水零误报");
      check(session.combatPlayerHp() == 10_000.0, "冷却外合法回血正常生效");

      P12CombatReports.handle(
          db,
          session,
          new Packet(
              P12CombatReports.OP_CHANGE_MP_RESULTS,
              mpBatchBody(new int[] {1502}, new int[] {4_500})),
          null,
          null);
      check(FairPlayReportBridge.lastSignal(session) == Signal.OK, "冷却外合法回蓝药水零误报");
      check(session.combatPlayerMp() == 4_500.0, "冷却外合法回蓝正常生效");
    } finally {
      P12CombatReports.clearState(session);
      if (prevEnforce == null) {
        System.clearProperty(FairPlayReportBridge.ENFORCE_REPORTS_PROP);
      } else {
        System.setProperty(FairPlayReportBridge.ENFORCE_REPORTS_PROP, prevEnforce);
      }
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(dir);
    }
  }

  private static MovementConsistencyValidator.Authority bridgeAuthority(String fieldName)
      throws Exception {
    Field field = FairPlayReportBridge.class.getDeclaredField(fieldName);
    field.setAccessible(true);
    return (MovementConsistencyValidator.Authority) field.get(null);
  }

  private static void verifySingleWindowLagCatchupAndDecay() {
    var auth = new MovementConsistencyValidator.Authority(600.0, 1.5, 1.2, 200.0, 600.0, 1000L, 981.0);
    var validator = newValidator();
    check(
        validator.observe(0L, 0L, Vec.ZERO, 0.0, auth, MovementConsistencyValidator.Transition.STAGE_ENTRY)
            == Signal.OK,
        "1.4秒追包回归锚点初始化");
    check(
        validator.observe(6000L, 7400L, Vec.ZERO, 0.0, auth, MovementConsistencyValidator.Transition.NONE)
            == Signal.OK,
        "6000ms窗口内1.4秒卡顿追包(advanced=7400ms)单窗应返回OK");
    check(
        validator.observe(12_000L, 13_400L, Vec.ZERO, 0.0, auth, MovementConsistencyValidator.Transition.NONE)
            == Signal.OK,
        "追包后第1个正常窗口应返回OK");
    check(
        validator.observe(18_000L, 19_400L, Vec.ZERO, 0.0, auth, MovementConsistencyValidator.Transition.NONE)
            == Signal.OK,
        "追包后第2个正常窗口应返回OK并完成drift与clockExcessMs归零");
    check(
        validator.observe(24_000L, 26_800L, Vec.ZERO, 0.0, auth, MovementConsistencyValidator.Transition.NONE)
            == Signal.OK,
        "状态完全恢复后再次发生偶发1.4秒追包仍应返回OK");
  }

  private static void verifyAuthorityFlightBounds(
      MovementConsistencyValidator.Authority auth,
      long okAtMs,
      long overTimeAtMs,
      long overCapAtMs,
      double overCapY,
      String label) {
    var timeValidator = newValidator();
    check(
        timeValidator.observe(0L, 0L, Vec.ZERO, 0.0, auth, MovementConsistencyValidator.Transition.STAGE_ENTRY)
            == Signal.OK,
        label + " 滞空回归锚点");
    check(
        timeValidator.observe(100L, 100L, new Vec(0, 50, 0), 0.0, auth, MovementConsistencyValidator.Transition.NONE)
            == Signal.OK,
        label + " 起跳离地");
    check(
        timeValidator.observe(okAtMs, okAtMs, new Vec(0, 50, 0), 0.0, auth, MovementConsistencyValidator.Transition.NONE)
            == Signal.OK,
        label + " 合法滞空上限内放行");
    Signal overTime =
        timeValidator.observe(
            overTimeAtMs, overTimeAtMs, new Vec(0, 50, 0), 0.0, auth, MovementConsistencyValidator.Transition.NONE);
    check(
        overTime.kind() == Signal.Kind.FLIGHT && overTime.weight() == 60,
        label + " 超厘米制滞空上限必须触发FLIGHT(60)");

    var capValidator = newValidator();
    check(
        capValidator.observe(0L, 0L, Vec.ZERO, 0.0, auth, MovementConsistencyValidator.Transition.STAGE_ENTRY)
            == Signal.OK,
        label + " 高度帽回归锚点");
    check(
        capValidator.observe(100L, 100L, new Vec(0, 50, 0), 0.0, auth, MovementConsistencyValidator.Transition.NONE)
            == Signal.OK,
        label + " 高度帽起跳离地");
    Signal overCap =
        capValidator.observe(
            overCapAtMs, overCapAtMs, new Vec(0, overCapY, 0), 0.0, auth, MovementConsistencyValidator.Transition.NONE);
    check(
        overCap.kind() == Signal.Kind.FLIGHT && overCap.weight() == 60,
        label + " 越过厘米制抛物线高度帽必须触发FLIGHT(60)");
  }

  private static void verifyMobilityWindowCentimeterGravity() throws Exception {
    var dashAuth = bridgeAuthority("DASH_AUTHORITY");
    var knockbackAuth = bridgeAuthority("KNOCKBACK_AUTHORITY");
    check(dashAuth.gravity() == 981.0, "DASH_AUTHORITY 重力必须为厘米制 981.0");
    check(knockbackAuth.gravity() == 981.0, "KNOCKBACK_AUTHORITY 重力必须为厘米制 981.0");

    // DASH: floatMs=1000ms, jump=600, max t=1.603s -> airStart=100ms 时 t=1.0s(2100ms)合法(cap=290.3), t=2.0s(3100ms)触发FLIGHT
    verifyAuthorityFlightBounds(dashAuth, 2100L, 3100L, 2100L, 400.0, "DASH");
    // KNOCKBACK: floatMs=3000ms, jump=1800, max t=4.050s -> airStart=100ms 时 t=3.5s(6600ms)合法, t=4.5s(7600ms)触发FLIGHT
    verifyAuthorityFlightBounds(knockbackAuth, 6600L, 7600L, 5100L, 2500.0, "KNOCKBACK");

    Session session = new Session("sec01-dash-gravity", null, Stage.GAME);
    session.characterId(503);
    session.account("sec01_dash_flyer");
    session.playerSerial(1503);
    try {
      FairPlayReportBridge.grantMobilityWindow(session, FairPlayReportBridge.MobilityKind.DASH, 5_000L);
      check(
          FairPlayReportBridge.checkPosition(null, session, new float[] {0f, 0f, 0f}, 1000L)
              == Signal.OK,
          "DASH 桥接地面锚点OK");
      check(
          FairPlayReportBridge.checkPosition(null, session, new float[] {0f, 50f, 0f}, 1050L)
              == Signal.OK,
          "DASH 桥接离地起跳OK");
      Thread.sleep(2_750L);
      Signal hover =
          FairPlayReportBridge.checkPosition(null, session, new float[] {0f, 50f, 0f}, 3800L);
      check(
          hover.kind() == Signal.Kind.FLIGHT && hover.weight() == 60,
          "DASH 授权窗口内超时悬停必须通过桥接层触发FLIGHT(60)");
    } finally {
      FairPlayReportBridge.clear(session);
    }
  }

  public static void main(String[] args) throws Exception {
    verifyCase3aClockRollbackBypass();
    verifySingleWindowLagCatchupAndDecay();
    verifyHighLatencyClockZeroFalsePositive();
    verifyMobilityWindowCentimeterGravity();
    verifyCase3bAirSlopeFlightBypass();
    verifyCase3cCombatResourceBypass();
    System.out.println("{\"suite\":\"FairPlaySec01Repro\",\"assertions\":" + assertions + "}");
  }
}
