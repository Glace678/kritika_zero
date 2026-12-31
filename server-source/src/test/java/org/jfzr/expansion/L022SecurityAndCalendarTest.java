// 【模块职责】验证 L022 安全历法包装器与服务端权威天象网关的红队边界拦截、确定性与防伪造行为。
// 【上游入口与下游输出】独立 main 测试入口；直接调用 L022SafeAlmanacGuard 与 L022AuthoritativeWeatherGateway。
// 【线程模型与不变量】单进程纯内存零外部依赖测试，执行耗时 < 50ms，不修改任何存量共享文件或数据库。
// 【安全修改指南】新增安全边界或白名单规则时必须在此同步补充负例与回归断言。
package org.jfzr.expansion;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import org.jfzr.expansion.l022.L022AuthoritativeWeatherGateway;
import org.jfzr.expansion.l022.L022SafeAlmanacGuard;
import org.jfzr.feature.zenith.TownWeatherClockService;
import org.jfzr.session.Session;

public final class L022SecurityAndCalendarTest {
  private L022SecurityAndCalendarTest() {}

  public static void main(String[] args) {
    verifyRedTeamCalendarOverflowAndDosBlocked();
    verifyHistoricalLeapAndPostY2038Determinism();
    verifyAuthoritativeWeatherGatewayAntiSpoof();
    verifyUnknownZoneNormalizationPreventsKeywordInjection();
    System.out.println("[PASS] L022SecurityAndCalendarTest all assertions passed");
  }

  private static void verifyRedTeamCalendarOverflowAndDosBlocked() {
    var clock = new TownWeatherClockService();
    var baos = new ByteArrayOutputStream();
    var out = new PrintStream(baos, true, StandardCharsets.UTF_8);

    long startNs = System.nanoTime();

    check(
        L022SafeAlmanacGuard.safeSampleUtcDateTime(clock, LocalDate.MIN, 0, 0, 0).isRejected(),
        "LocalDate.MIN 采样必须被安全拦截");
    check(
        L022SafeAlmanacGuard.safeSampleUtcDateTime(clock, LocalDate.MAX, 23, 59, 59).isRejected(),
        "LocalDate.MAX 采样必须被安全拦截");
    check(
        L022SafeAlmanacGuard.safeSampleUtcDateTime(clock, LocalDate.of(2026, 5, 1), 25, 0, 0)
            .isRejected(),
        "hour=25 必须被安全拦截");
    check(
        L022SafeAlmanacGuard.safeSampleUtcDateTime(clock, LocalDate.of(2026, 5, 1), 12, 60, 0)
            .isRejected(),
        "minute=60 必须被安全拦截");
    check(
        L022SafeAlmanacGuard.safeSampleUtcDateTime(clock, LocalDate.of(2026, 5, 1), 12, 0, -1)
            .isRejected(),
        "second=-1 必须被安全拦截");
    check(
        L022SafeAlmanacGuard.safeSampleInstant(clock, Instant.MAX).isRejected(),
        "Instant.MAX 必须被安全拦截且不得抛出 ArithmeticException");
    check(
        L022SafeAlmanacGuard.safeSampleInstant(clock, Instant.MIN).isRejected(),
        "Instant.MIN 必须被安全拦截且不得抛出 ArithmeticException");
    check(
        L022SafeAlmanacGuard.safeSampleEpochMillis(clock, Long.MAX_VALUE - 1000L).isRejected(),
        "Long.MAX_VALUE - 1000 采样必须被安全拦截");
    check(
        L022SafeAlmanacGuard.safeExportUtcDate(LocalDate.MIN, 1, out).isRejected(),
        "LocalDate.MIN 导出必须被安全拦截");
    check(
        L022SafeAlmanacGuard.safeExportUtcDate(LocalDate.MAX, 1, out).isRejected(),
        "LocalDate.MAX 导出必须被安全拦截");
    check(
        L022SafeAlmanacGuard.safeExportUtcDate(LocalDate.of(2026, 1, 1), 0, out).isRejected(),
        "days=0 导出必须被安全拦截");
    check(
        L022SafeAlmanacGuard.safeExportUtcDate(LocalDate.of(2026, 1, 1), -5, out).isRejected(),
        "days=-5 导出必须被安全拦截");
    check(
        L022SafeAlmanacGuard.safeExportUtcDate(LocalDate.of(2026, 1, 1), 1_000_000, out)
            .isRejected(),
        "days=1_000_000 超大跨度导出必须被安全拦截");
    check(
        L022SafeAlmanacGuard.safeExportEpochMillis(Long.MAX_VALUE - 1000L, 1, out).isRejected(),
        "Long.MAX_VALUE - 1000 导出必须被安全拦截");

    long elapsedMs = (System.nanoTime() - startNs) / 1_000_000L;
    check(elapsedMs < 50L, "全部红队边界拦截总耗时必须 < 50ms，实际=" + elapsedMs + "ms");
    check(baos.size() == 0, "被拦截的导出不得向输出流写入任何内容");
    System.out.println("[PASS] 红队历法溢出与 DoS 边界拦截 (" + elapsedMs + "ms)");
  }

  private static void verifyHistoricalLeapAndPostY2038Determinism() {
    var clockA = new TownWeatherClockService();
    var clockB = new TownWeatherClockService();

    LocalDate[] dates = {
      LocalDate.of(-100, 1, 1),
      LocalDate.of(1969, 12, 31),
      LocalDate.of(2024, 2, 29),
      LocalDate.of(2025, 2, 28),
      LocalDate.of(2038, 1, 19)
    };
    for (LocalDate date : dates) {
      var resA = L022SafeAlmanacGuard.safeSampleUtcDateTime(clockA, date, 3, 14, 8);
      var resB = L022SafeAlmanacGuard.safeSampleUtcDateTime(clockB, date, 3, 14, 8);
      check(resA.accepted() && resB.accepted(), "合法历史/闰日/Y2038 日期必须采样成功: " + date);
      check(resA.value().equals(resB.value()), "跨实例采样结果必须 100% 一致: " + date);

      String exportA = exportToString(date, 1);
      String exportB = exportToString(date, 1);
      check(exportA.equals(exportB), "跨实例导出内容必须 100% 一致: " + date);
      String[] lines = exportA.strip().split("\\R");
      check(
          lines.length == 97 && L022SafeAlmanacGuard.ALMANAC_HEADER.equals(lines[0]),
          "单游戏日导出必须包含表头 + 96 行: " + date);
    }

    Instant postY2038 = Instant.parse("2038-01-19T03:14:08Z");
    var instA = L022SafeAlmanacGuard.safeSampleInstant(clockA, postY2038);
    var instB = L022SafeAlmanacGuard.safeSampleInstant(clockB, postY2038);
    var dtA =
        L022SafeAlmanacGuard.safeSampleUtcDateTime(clockA, LocalDate.of(2038, 1, 19), 3, 14, 8);
    check(
        instA.accepted() && instA.value().equals(instB.value()) && instA.value().equals(dtA.value()),
        "2038-01-19T03:14:08Z 的 Instant 与 DateTime 采样必须完全一致");
    System.out.println("[PASS] 公元前/1969/闰日/非闰年/Y2038 确定性采样与跨实例一致");
  }

  private static void verifyAuthoritativeWeatherGatewayAntiSpoof() {
    Instant serverNow = Instant.parse("2026-12-30T12:00:00Z");
    Clock fixedClock = Clock.fixed(serverNow, ZoneOffset.UTC);
    var gateway = new L022AuthoritativeWeatherGateway(fixedClock);
    var refClock = new TownWeatherClockService(fixedClock);

    Session session = new Session("l022-player-1", null, null);
    session.currentStage("town_square");

    var expectedAtmo = refClock.sampleAt(serverNow.toEpochMilli());
    var expectedBuff = refClock.queryZoneBuff("town_square", serverNow.toEpochMilli());

    // 正常请求（客户端时间在 ±60 秒内且主城一致）：不触发防作弊告警
    var cleanReq =
        new L022AuthoritativeWeatherGateway.ClientWeatherQueryReq(
            serverNow.toEpochMilli() + 15_000L, "town_square", null);
    var cleanResp = gateway.handleClientWeatherQuery(session, cleanReq);
    check(!cleanResp.spoofDetected(), "合法查询不得误报伪造");
    check(gateway.spoofAttemptCount() == 0L, "合法查询后 spoofAttemptCount 必须为 0");
    check(cleanResp.atmosphere().equals(expectedAtmo), "必须返回服务端权威天象");
    check(cleanResp.zoneBuff().equals(expectedBuff), "必须返回服务端权威城镇增益");

    // 红队攻击：客户端伪造未来极光/血月时间戳 + 伪造 zoneId="sanctum" 企图骗取 1.20x 加成
    long forgedFutureEpochMs = Instant.parse("2030-06-15T00:00:00Z").toEpochMilli();
    var spoofReq =
        new L022AuthoritativeWeatherGateway.ClientWeatherQueryReq(
            forgedFutureEpochMs, "sanctum", "AURORA");
    var spoofResp = gateway.handleClientWeatherQuery(session, spoofReq);
    check(spoofResp.spoofDetected(), "伪造时间戳与 sanctum 城镇必须被检测");
    check("CLOCK_SKEW+ZONE_MISMATCH".equals(spoofResp.spoofReason()), "伪造原因应同时标记时钟与城镇");
    check(gateway.spoofAttemptCount() == 1L, "首次伪造后 spoofAttemptCount 必须递增为 1");
    check(
        spoofResp.serverEpochMs() == serverNow.toEpochMilli(),
        "响应时间戳必须严格等于服务端当前 UTC 时钟");
    check("town_square".equals(spoofResp.authoritativeZoneId()), "响应主城必须严格等于玩家真实主城");
    check(spoofResp.atmosphere().equals(expectedAtmo), "伪造请求不得改变返回的天象");
    check(spoofResp.zoneBuff().equals(expectedBuff), "伪造 sanctum 不得骗取 1.20x 增益");

    // 红队攻击：极端 Long.MAX_VALUE 时间戳不得触发溢出且必须递增告警计数
    var overflowTimeReq =
        new L022AuthoritativeWeatherGateway.ClientWeatherQueryReq(
            Long.MAX_VALUE, "town_square", "BLOOD_MOON");
    var overflowResp = gateway.handleClientWeatherQuery(session, overflowTimeReq);
    check(overflowResp.spoofDetected() && "CLOCK_SKEW".equals(overflowResp.spoofReason()),
        "Long.MAX_VALUE 客户端时间戳必须被无溢出拦截为 CLOCK_SKEW");
    check(gateway.spoofAttemptCount() == 2L, "第二次伪造后 spoofAttemptCount 必须递增为 2");
    check(overflowResp.atmosphere().equals(expectedAtmo), "极端时间戳伪造仍返回服务端权威天象");
    System.out.println("[PASS] 服务端权威天象网关防伪造时钟/城镇与计数递增");
  }

  private static void verifyUnknownZoneNormalizationPreventsKeywordInjection() {
    Instant serverNow = Instant.parse("2026-12-30T12:00:00Z");
    Clock fixedClock = Clock.fixed(serverNow, ZoneOffset.UTC);
    var gateway = new L022AuthoritativeWeatherGateway(fixedClock);
    var refClock = new TownWeatherClockService(fixedClock);
    var baselineBuff =
        refClock.queryZoneBuff(
            L022AuthoritativeWeatherGateway.DEFAULT_SAFE_ZONE_ID, serverNow.toEpochMilli());

    String[] injectedStages = {
      "unregistered_citadel_exploit",
      "fake/sanctum",
      "custom_harbor_port_zone",
      "   ",
      null
    };
    for (String stage : injectedStages) {
      Session session = new Session("l022-inject", null, null);
      session.currentStage(stage);
      var buff = gateway.resolveAuthoritativeZoneBuff(session);
      check(
          L022AuthoritativeWeatherGateway.DEFAULT_SAFE_ZONE_ID.equals(buff.zoneId()),
          "未登记/注入城镇必须归一化为默认安全城镇: " + stage);
      check(
          Double.compare(buff.expBonusRate(), baselineBuff.expBonusRate()) == 0
              && Double.compare(buff.staminaRegenRate(), baselineBuff.staminaRegenRate()) == 0
              && Double.compare(buff.elementalBonusRate(), baselineBuff.elementalBonusRate()) == 0,
          "未登记/注入城镇倍率必须严格为 1.00，禁止词元提权: " + stage);
    }

    // 白名单内合法高阶主城仍正常生效
    Session citadelSession = new Session("l022-citadel", null, null);
    citadelSession.currentStage("sky_citadel");
    var citadelBuff = gateway.resolveAuthoritativeZoneBuff(citadelSession);
    check(
        "sky_citadel".equals(citadelBuff.zoneId())
            && citadelBuff.expBonusRate() > baselineBuff.expBonusRate(),
        "白名单合法主城 sky_citadel 必须正常享有 1.20x 加成");
    System.out.println("[PASS] 未知城镇 1.00 归一化与关键词词元注入防护");
  }

  private static String exportToString(LocalDate date, int days) {
    var baos = new ByteArrayOutputStream();
    var out = new PrintStream(baos, true, StandardCharsets.UTF_8);
    var res = L022SafeAlmanacGuard.safeExportUtcDate(date, days, out);
    check(res.accepted() && res.value() == days * 96, "合法导出必须成功并返回准确行数: " + date);
    return baos.toString(StandardCharsets.UTF_8);
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAIL: " + message);
    }
  }
}
