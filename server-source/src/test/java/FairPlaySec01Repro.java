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
import org.jfzr.fairplay.FairPlayEnforcementEngine;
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

  private static void verifyClockDebtBurstAndAuthorityGravity() throws Exception {
    var auth = new MovementConsistencyValidator.Authority(600.0, 1.5, 1.2, 200.0, 600.0, 1000L, 981.0);

    // 单窗 1.5s TCP 突发（dt=6000, adv=7500）不触发 hard=true / AUTO_SUSPEND
    var burstValidator = newValidator();
    var burstEngine = new FairPlayEnforcementEngine(FairPlayEnforcementEngine.Policy.standard());
    check(
        burstValidator.observe(0L, 0L, Vec.ZERO, 0.0, auth, MovementConsistencyValidator.Transition.STAGE_ENTRY)
            == Signal.OK,
        "1.5s TCP突发锚点");
    Signal burstSig =
        burstValidator.observe(6000L, 7500L, Vec.ZERO, 0.0, auth, MovementConsistencyValidator.Transition.NONE);
    check(burstSig == Signal.OK && !burstSig.hard(), "单窗1.5s TCP突发返回Signal.OK且不触发hard");
    check(
        burstEngine.assess(1L, 6000L, burstSig).grade() == FairPlayEnforcementEngine.Grade.PASS,
        "单窗1.5s TCP突发裁决为PASS");

    // 连续 3 窗 650ms 温和抖动（dt=6000, adv=6650）不触发 hard=true / AUTO_SUSPEND
    var jitterValidator = newValidator();
    var jitterEngine = new FairPlayEnforcementEngine(FairPlayEnforcementEngine.Policy.standard());
    check(
        jitterValidator.observe(0L, 0L, Vec.ZERO, 0.0, auth, MovementConsistencyValidator.Transition.STAGE_ENTRY)
            == Signal.OK,
        "连续温和抖动锚点");
    for (int win = 1; win <= 3; win++) {
      Signal sig =
          jitterValidator.observe(
              win * 6000L, win * 6650L, Vec.ZERO, 0.0, auth, MovementConsistencyValidator.Transition.NONE);
      check(sig == Signal.OK && !sig.hard(), "连续温和抖动窗口 " + win + " 返回Signal.OK");
      check(
          jitterEngine.assess(2L, win * 6000L, sig).grade() == FairPlayEnforcementEngine.Grade.PASS,
          "连续温和抖动窗口 " + win + " 裁决为PASS");
    }

    // 真实攻击正向对照：2 窗 1.3x 变速与单窗 2.5x 极端加速仍触发 critical(CLOCK)
    var cheat13x = newValidator();
    cheat13x.observe(0L, 0L, Vec.ZERO, 0.0, auth, MovementConsistencyValidator.Transition.STAGE_ENTRY);
    check(
        cheat13x.observe(6000L, 7800L, Vec.ZERO, 0.0, auth, MovementConsistencyValidator.Transition.NONE)
            == Signal.OK,
        "1.3x变速窗口1记录漂移");
    Signal cheat13xHit =
        cheat13x.observe(12_000L, 15_600L, Vec.ZERO, 0.0, auth, MovementConsistencyValidator.Transition.NONE);
    check(cheat13xHit.kind() == Signal.Kind.CLOCK && cheat13xHit.hard(), "2窗1.3x变速触发critical(CLOCK)");

    var cheat25x = newValidator();
    cheat25x.observe(0L, 0L, Vec.ZERO, 0.0, auth, MovementConsistencyValidator.Transition.STAGE_ENTRY);
    Signal cheat25xHit =
        cheat25x.observe(6000L, 15_000L, Vec.ZERO, 0.0, auth, MovementConsistencyValidator.Transition.NONE);
    check(cheat25xHit.kind() == Signal.Kind.CLOCK && cheat25xHit.hard(), "单窗2.5x极端加速触发critical(CLOCK)");

    // 校验 DEFAULT_AUTHORITY / DASH_AUTHORITY / KNOCKBACK_AUTHORITY 重力统一为 981.0
    for (String fieldName : new String[] {"DEFAULT_AUTHORITY", "DASH_AUTHORITY", "KNOCKBACK_AUTHORITY"}) {
      Field field = FairPlayReportBridge.class.getDeclaredField(fieldName);
      field.setAccessible(true);
      var authority = (MovementConsistencyValidator.Authority) field.get(null);
      check(authority.gravity() == 981.0, fieldName + " gravity 必须为 981.0");
    }
  }

  public static void main(String[] args) throws Exception {
    verifyCase3aClockRollbackBypass();
    verifyHighLatencyClockZeroFalsePositive();
    verifyClockDebtBurstAndAuthorityGravity();
    verifyCase3bAirSlopeFlightBypass();
    verifyCase3cCombatResourceBypass();
    System.out.println("{\"suite\":\"FairPlaySec01Repro\",\"assertions\":" + assertions + "}");
  }
}
