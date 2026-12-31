// 【模块职责】验证 StagePreloadHintService 的距离侧信道脱敏、空参防御、关卡白名单鉴权与有界会话限流。
// 【上游入口与下游输出】构造临时签名 TSV 门表并调用 StagePreloadHintService.load/suggest/suggestAuthorized；校验全部断言。
// 【线程模型与不变量】单进程离线测试、不触碰数据库与共享房间类；未触发与不存在门输出必须不可区分，限流表大小严格有界。
// 【安全修改指南】修改预加载门提示逻辑后运行 build.py、StagePreloadRegression --authored 与本测试。
package org.jfzr.zenith;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.Set;
import org.jfzr.physics.StagePreloadHintService;
import org.jfzr.physics.StagePreloadHintService.Gate;
import org.jfzr.physics.StagePreloadHintService.Hint;

public final class L042StagePreloadHintTest {
  private static int checks;

  private static void check(boolean condition, String message) {
    checks++;
    if (!condition) {
      throw new AssertionError(message);
    }
  }

  private static StagePreloadHintService loadFixture() throws Exception {
    String table =
        String.join(
            "\n",
            "P18_STAGE_GATE_HINTS_V1",
            "Ep05Stage03\tSector01\tGateNorth\t10.0\t20.0\tEp05Stage03\tSector02\tGateSouth\t"
                + "Stage/Ep05Stage03.xml\tMap/Rg05_St03_02.exportedmap",
            "HiddenRaid99\tBossSector\tSecretGate\t100.0\t200.0\tHiddenRaid99\tVault\tEntry\t"
                + "Stage/HiddenRaid99.xml\tMap/HiddenRaid99_Boss.exportedmap");
    byte[] bytes = table.getBytes(StandardCharsets.UTF_8);
    String sha256 = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    Path tsv = Files.createTempFile("l042-stage-hints-", ".tsv");
    try {
      Files.write(tsv, bytes);
      return StagePreloadHintService.load(tsv, sha256);
    } finally {
      Files.deleteIfExists(tsv);
    }
  }

  private static void testDistanceSideChannelDesensitization(StagePreloadHintService service) {
    Gate hiddenGate = new Gate("HiddenRaid99", "BossSector", "SecretGate");
    Gate missingGate = new Gate("NoSuchStage", "NoSuchSector", "NoSuchGate");
    Hint missingHint = service.suggest(missingGate, 0.0, 0.0, 1.0, 0.0);
    check(missingHint == StagePreloadHintService.EMPTY, "missing gate must return EMPTY");

    // 3 distant probes (equivalent to L042OracleProbe) must not leak Euclidean distance.
    double[][] probes = {{0.0, 0.0}, {100.0, 0.0}, {0.0, 100.0}};
    for (double[] probe : probes) {
      Hint farHint = service.suggest(hiddenGate, probe[0], probe[1], 1.0, 0.0);
      check(!farHint.eligible(), "out-of-range gate must not be eligible");
      check(
          farHint.distanceSourceUnits() == Double.POSITIVE_INFINITY,
          "out-of-range gate must hide true distance with Infinity");
      check(farHint.targets().isEmpty(), "out-of-range gate must return empty targets");
      check(
          farHint.equals(missingHint),
          "out-of-range existing gate must be indistinguishable from missing gate");
    }

    // Within radius (< 25) but facing away must also hide distance.
    Hint facingAway = service.suggest(hiddenGate, 95.0, 200.0, -1.0, 0.0);
    check(!facingAway.eligible(), "facing-away gate must not be eligible");
    check(
        facingAway.distanceSourceUnits() == Double.POSITIVE_INFINITY,
        "facing-away gate must hide true distance with Infinity");
    check(facingAway.targets().isEmpty(), "facing-away gate must return empty targets");
    check(
        facingAway.equals(missingHint),
        "facing-away existing gate must be indistinguishable from missing gate");
  }

  private static void testEligibleSuggestion(StagePreloadHintService service) {
    Gate openGate = new Gate("Ep05Stage03", "Sector01", "GateNorth");
    Hint hit = service.suggest(openGate, 10.0, 10.0, 0.0, 1.0);
    check(hit.eligible(), "in-range aligned gate must be eligible");
    check(Math.abs(hit.distanceSourceUnits() - 10.0) < 1e-9, "eligible gate distance must match");
    check(hit.targets().size() == 1, "eligible gate must return target metadata");
    check(
        "Stage/Ep05Stage03.xml".equals(hit.targets().get(0).xml()),
        "eligible gate xml must match");
    check(
        "Map/Rg05_St03_02.exportedmap".equals(hit.targets().get(0).mapReference()),
        "eligible gate mapReference must match");
  }

  private static void testNullAndNonFiniteInputs(StagePreloadHintService service) {
    Gate openGate = new Gate("Ep05Stage03", "Sector01", "GateNorth");
    check(
        service.suggest(null, 10.0, 10.0, 0.0, 1.0) == StagePreloadHintService.EMPTY,
        "null key must safely return EMPTY");
    check(
        service.suggest(openGate, Double.NaN, 10.0, 0.0, 1.0) == StagePreloadHintService.EMPTY,
        "NaN x must return EMPTY");
    check(
        service.suggest(openGate, 10.0, Double.POSITIVE_INFINITY, 0.0, 1.0)
            == StagePreloadHintService.EMPTY,
        "Infinity z must return EMPTY");
    check(
        service.suggest(openGate, 10.0, 10.0, Double.NEGATIVE_INFINITY, 1.0)
            == StagePreloadHintService.EMPTY,
        "Infinity dx must return EMPTY");
    check(
        service.suggest(openGate, 10.0, 10.0, 0.0, Double.NaN) == StagePreloadHintService.EMPTY,
        "NaN dz must return EMPTY");
    check(
        service.suggest(openGate, 10.0, 10.0, 0.0, 0.0) == StagePreloadHintService.EMPTY,
        "zero heading must return EMPTY");
  }

  private static void testStageWhitelistAuthorization(StagePreloadHintService service) {
    Gate openGate = new Gate("Ep05Stage03", "Sector01", "GateNorth");
    Gate hiddenGate = new Gate("HiddenRaid99", "BossSector", "SecretGate");
    long t0 = 1_000_000_000L;

    // Missing or blank sessionId rejected.
    check(
        service.suggestAuthorized(null, "Ep05Stage03", Set.of(), openGate, 10.0, 10.0, 0.0, 1.0, t0)
            == StagePreloadHintService.EMPTY,
        "null sessionId must be rejected");
    check(
        service.suggestAuthorized("   ", "Ep05Stage03", Set.of(), openGate, 10.0, 10.0, 0.0, 1.0, t0)
            == StagePreloadHintService.EMPTY,
        "blank sessionId must be rejected");

    // Unauthorized hidden raid query rejected even when standing right in front of the hidden gate.
    Hint deniedHidden =
        service.suggestAuthorized(
            "sess-legit", "Ep05Stage03", Set.of("Ep05Stage04"), hiddenGate, 95.0, 200.0, 1.0, 0.0, t0);
    check(deniedHidden == StagePreloadHintService.EMPTY, "unauthorized hidden stage must be denied");

    // Authorized via activeStage (case-insensitive).
    Hint activeHit =
        service.suggestAuthorized(
            "sess-legit", "ep05stage03", Set.of(), openGate, 10.0, 10.0, 0.0, 1.0, t0);
    check(activeHit.eligible(), "activeStage case-insensitive match must succeed");

    // Authorized via allowedStages (case-insensitive, null element tolerated).
    Set<String> allowedWithNull = new HashSet<>();
    allowedWithNull.add(null);
    allowedWithNull.add("hiddenraid99");
    Hint allowedHit =
        service.suggestAuthorized(
            "sess-legit", "Ep05Stage03", allowedWithNull, hiddenGate, 95.0, 200.0, 1.0, 0.0, t0);
    check(allowedHit.eligible(), "allowedStages case-insensitive match must succeed");
    check(
        "Stage/HiddenRaid99.xml".equals(allowedHit.targets().get(0).xml()),
        "authorized hidden stage target must match");
  }

  private static void testRateLimitAndBoundedFlood(StagePreloadHintService service) {
    Gate openGate = new Gate("Ep05Stage03", "Sector01", "GateNorth");
    long baseNanos = 5_000_000_000L;

    // Single session allowed up to MAX_REQUESTS_PER_WINDOW in one 1s window.
    for (int i = 0; i < StagePreloadHintService.MAX_REQUESTS_PER_WINDOW; i++) {
      Hint h =
          service.suggestAuthorized(
              "sess-rate", "Ep05Stage03", Set.of(), openGate, 10.0, 10.0, 0.0, 1.0, baseNanos + i);
      check(h.eligible(), "request " + i + " within quota must succeed");
    }
    Hint throttled =
        service.suggestAuthorized(
            "sess-rate",
            "Ep05Stage03",
            Set.of(),
            openGate,
            10.0,
            10.0,
            0.0,
            1.0,
            baseNanos + 100_000_000L);
    check(throttled == StagePreloadHintService.EMPTY, "request exceeding quota must be rate limited");

    // After 1 second window elapses, session recovers.
    Hint recovered =
        service.suggestAuthorized(
            "sess-rate",
            "Ep05Stage03",
            Set.of(),
            openGate,
            10.0,
            10.0,
            0.0,
            1.0,
            baseNanos + StagePreloadHintService.RATE_WINDOW_NANOS);
    check(recovered.eligible(), "session must recover after rate window elapses");

    // Flood 10,000 forged sessionIds and verify bounded table invariant.
    for (int i = 0; i < 10_000; i++) {
      service.suggestAuthorized(
          "forged-sess-" + i,
          "Ep05Stage03",
          Set.of(),
          openGate,
          10.0,
          10.0,
          0.0,
          1.0,
          baseNanos + 2_000_000_000L + i);
    }
    int tracked = service.trackedSessionCount();
    check(
        tracked <= StagePreloadHintService.MAX_TRACKED_SESSIONS,
        "tracked sessions exceeded hard cap: " + tracked);
    check(
        tracked == StagePreloadHintService.MAX_TRACKED_SESSIONS,
        "expected full bounded table after flood: " + tracked);
  }

  public static void main(String[] args) throws Exception {
    StagePreloadHintService service = loadFixture();
    testDistanceSideChannelDesensitization(service);
    testEligibleSuggestion(service);
    testNullAndNonFiniteInputs(service);
    testStageWhitelistAuthorization(service);
    testRateLimitAndBoundedFlood(service);
    System.out.println("L042_STAGE_PRELOAD_HINT PASS checks=" + checks);
  }
}
