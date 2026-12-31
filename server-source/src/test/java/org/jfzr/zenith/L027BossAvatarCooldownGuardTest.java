/* 【模块职责】L027 领主化身技能冷却防溢出、单调时钟、权威 GCD/CD 保底与技能归属强校验对抗测试。
 * 【上游入口与下游输出】独立 main() 测试入口，基于干净临时 RoleCombatInfo.xml 实测 BossAvatarEncounterService。
 * 【线程模型与不变量】仅使用临时目录隔离 XML 夹具并在退出时清理，绝不触碰线上数据库或原版资源文件。
 * 【安全修改指南（供人类与轻量 AI 阅读）】覆盖 PROBE-4/PROBE-5 对抗场景与 P14 兼容契约，退出码 0 代表全绿。
 */

package org.jfzr.zenith;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.jfzr.feature.zenith.BossAvatarEncounterService;
import org.jfzr.feature.zenith.BossAvatarEncounterService.AvatarSession;
import org.jfzr.feature.zenith.BossAvatarEncounterService.BossPhase;

public final class L027BossAvatarCooldownGuardTest {
  private static final String CLEAN_ROOM_XML = """
      <?xml version="1.0" encoding="utf-8"?>
      <RoleCombatInfo>
        <item>
          <Id value="Rg08_Ed_RolePlay"/>
          <Role>
            <item><key value="ROLE_ATTACKER_NEAR"/><value value="Boss_Rg08_NearSlash"/></item>
            <item><key value="ROLE_DEFENDER_NEAR"/><value value="Boss_Rg08_IronGuard"/></item>
            <item><key value="ROLE_SUPPORTER"/><value value="Boss_Rg08_DarkPulse"/></item>
          </Role>
        </item>
        <item>
          <Id value="Rg09_Other_Boss"/>
          <Role>
            <item><key value="ROLE_ATTACKER_NEAR"/><value value="Boss_Rg09_ForeignUlt"/></item>
          </Role>
        </item>
      </RoleCombatInfo>
      """;

  private static void check(boolean ok, String msg) {
    if (!ok) {
      throw new AssertionError("FAIL: " + msg);
    }
  }

  private static void checkThrows(Class<? extends Throwable> expected, Runnable action, String msg) {
    try {
      action.run();
    } catch (Throwable thrown) {
      if (expected.isInstance(thrown)) {
        return;
      }
      throw new AssertionError(
          "FAIL: " + msg + " (expected " + expected.getSimpleName()
              + ", got " + thrown.getClass().getSimpleName() + ": " + thrown.getMessage() + ")",
          thrown);
    }
    throw new AssertionError("FAIL: " + msg + " (no exception thrown)");
  }

  public static void main(String[] args) throws Exception {
    Path tmpDir = Files.createTempDirectory("l027-boss-avatar-test-");
    try {
      Path xmlPath = tmpDir.resolve("Common").resolve("Database").resolve("RoleCombatInfo.xml");
      Files.createDirectories(xmlPath.getParent());
      Files.writeString(xmlPath, CLEAN_ROOM_XML, StandardCharsets.UTF_8);

      BossAvatarEncounterService svc = BossAvatarEncounterService.loadFromResourceRoot(tmpDir);
      testOverflowProtectionProbe4(svc);
      testClockRollbackAndNegativeTimestamp(svc);
      testLowCooldownTamperingAndSameMsGcdProbe5(svc);
      testSkillOwnershipStrongValidation(svc);
      testServerMonotonicClockOverload(svc);
      testPhaseCooldownFactorAndP14Compatibility(svc);
      testZeroDamageCannotResetGcdOrClock(svc);
      System.out.println("PASS L027BossAvatarCooldownGuardTest (7/7)");
    } finally {
      try (var stream = Files.walk(tmpDir)) {
        stream.sorted((a, b) -> b.compareTo(a)).forEach(p -> p.toFile().delete());
      }
    }
  }

  private static void testOverflowProtectionProbe4(BossAvatarEncounterService svc) {
    AvatarSession s = svc.startEncounter("sess-overflow", "Rg08_Ed_RolePlay", 9001L, 1, 100_000.0);
    // PROBE-4: Long.MAX_VALUE - 100L must be rejected instead of overflowing readyAt to negative
    checkThrows(
        IllegalArgumentException.class,
        () -> svc.castAvatarSkill(s, "ROLE_ATTACKER_NEAR", Long.MAX_VALUE - 100L, 5000L),
        "Overflow timestamp Long.MAX_VALUE - 100L must be rejected");
    checkThrows(
        IllegalArgumentException.class,
        () -> svc.castAvatarSkill(s, "ROLE_ATTACKER_NEAR", "Boss_Rg08_NearSlash", Long.MAX_VALUE - 100L),
        "Authoritative overload must also reject overflow timestamp");

    // Near-boundary non-overflowing cast must keep readyAt positive and block subsequent 1000L
    long safeHighNow = Long.MAX_VALUE - 5000L;
    AvatarSession afterHigh = svc.castAvatarSkill(s, "ROLE_ATTACKER_NEAR", safeHighNow, 1500L);
    long recordedReadyAt = afterHigh.skillReadyAtMs().get("Boss_Rg08_NearSlash");
    check(recordedReadyAt > 0L && recordedReadyAt == safeHighNow + 1500L,
        "Near-max readyAt must stay positive without overflow");
    checkThrows(
        IllegalArgumentException.class,
        () -> svc.castAvatarSkill(afterHigh, "ROLE_ATTACKER_NEAR", 1000L, 5000L),
        "Subsequent nowMs=1000L after high timestamp must never bypass cooldown");
  }

  private static void testClockRollbackAndNegativeTimestamp(BossAvatarEncounterService svc) {
    AvatarSession s = svc.startEncounter("sess-rollback", "Rg08_Ed_RolePlay", 9002L, 1, 100_000.0);
    checkThrows(
        IllegalArgumentException.class,
        () -> svc.castAvatarSkill(s, "ROLE_ATTACKER_NEAR", -1L, 5000L),
        "Negative timestamp must be rejected");

    AvatarSession afterCast = svc.castAvatarSkill(s, "ROLE_ATTACKER_NEAR", 5000L, 5000L);
    check(afterCast.lastEventMs() == 5000L, "lastEventMs must be recorded");
    checkThrows(
        IllegalArgumentException.class,
        () -> svc.castAvatarSkill(afterCast, "ROLE_DEFENDER_NEAR", 4000L, 5000L),
        "Clock rollback (4000L after 5000L) must be rejected");
    checkThrows(
        IllegalArgumentException.class,
        () -> svc.castAvatarSkill(afterCast, "ROLE_DEFENDER_NEAR", "Boss_Rg08_IronGuard", 4999L),
        "Clock rollback (4999L after 5000L) must be rejected on authoritative overload");
  }

  private static void testLowCooldownTamperingAndSameMsGcdProbe5(BossAvatarEncounterService svc) {
    AvatarSession s = svc.startEncounter("sess-probe5", "Rg08_Ed_RolePlay", 9003L, 1, 100_000.0);
    // Client tampers cooldownMs = 1L
    AvatarSession s1 = svc.castAvatarSkill(s, "ROLE_ATTACKER_NEAR", 5000L, 1L);
    long minCd = BossAvatarEncounterService.MIN_AUTHORITATIVE_COOLDOWN_MS;
    long gcd = BossAvatarEncounterService.GLOBAL_CAST_LOCK_MS;
    check(s1.skillReadyAtMs().get("Boss_Rg08_NearSlash") == 5000L + minCd,
        "Client cooldownMs=1L must be floored to MIN_AUTHORITATIVE_COOLDOWN_MS");
    check(s1.globalCastReadyAtMs() == 5000L + gcd,
        "Global cast lock must be set to nowMs + GLOBAL_CAST_LOCK_MS");

    // PROBE-5: Same-millisecond cast of another role skill must be blocked by GCD
    checkThrows(
        IllegalStateException.class,
        () -> svc.castAvatarSkill(s1, "ROLE_DEFENDER_NEAR", 5000L, 1L),
        "Same-millisecond 2nd skill must be rejected by GCD");
    checkThrows(
        IllegalStateException.class,
        () -> svc.castAvatarSkill(s1, "ROLE_SUPPORTER", 5000L + gcd - 1L, 1L),
        "Skill within GCD window must be rejected");

    // After GCD passes, another skill succeeds, while original skill is still on authoritative CD
    AvatarSession s2 = svc.castAvatarSkill(s1, "ROLE_DEFENDER_NEAR", 5000L + gcd, 1L);
    check(s2.lastEventMs() == 5000L + gcd, "2nd skill allowed after GCD");
    checkThrows(
        IllegalStateException.class,
        () -> svc.castAvatarSkill(s2, "ROLE_ATTACKER_NEAR", 5000L + minCd - 1L, 1L),
        "Original skill must remain locked until MIN_AUTHORITATIVE_COOLDOWN_MS elapses");

    AvatarSession s3 = svc.castAvatarSkill(s2, "ROLE_ATTACKER_NEAR", 5000L + minCd, 1L);
    check(s3.skillReadyAtMs().get("Boss_Rg08_NearSlash") == 5000L + minCd + minCd,
        "Original skill succeeds once authoritative cooldown finishes");
  }

  private static void testSkillOwnershipStrongValidation(BossAvatarEncounterService svc) {
    AvatarSession s = svc.startEncounter("sess-owner", "Rg08_Ed_RolePlay", 9004L, 1, 100_000.0);
    // Reject null, blank, forged, mismatched role, and cross-boss skill IDs
    checkThrows(
        IllegalArgumentException.class,
        () -> svc.castAvatarSkill(s, "ROLE_ATTACKER_NEAR", (String) null, 1000L),
        "Null expectedSkillId must be rejected");
    checkThrows(
        IllegalArgumentException.class,
        () -> svc.castAvatarSkill(s, "ROLE_ATTACKER_NEAR", "  ", 1000L),
        "Blank expectedSkillId must be rejected");
    checkThrows(
        IllegalArgumentException.class,
        () -> svc.castAvatarSkill(s, "ROLE_ATTACKER_NEAR", "Forged_OneShot_Skill", 1000L),
        "Arbitrary forged skill ID must be rejected");
    checkThrows(
        IllegalArgumentException.class,
        () -> svc.castAvatarSkill(s, "ROLE_ATTACKER_NEAR", "Boss_Rg08_IronGuard", 1000L),
        "Skill belonging to another roleKey must be rejected");
    checkThrows(
        IllegalArgumentException.class,
        () -> svc.castAvatarSkill(s, "ROLE_ATTACKER_NEAR", "Boss_Rg09_ForeignUlt", 1000L),
        "Cross-boss skill ID must be rejected");

    // Valid ownership passes
    AvatarSession ok = svc.castAvatarSkill(s, "ROLE_ATTACKER_NEAR", "Boss_Rg08_NearSlash", 1000L);
    check(ok.skillReadyAtMs().get("Boss_Rg08_NearSlash")
        == 1000L + BossAvatarEncounterService.DEFAULT_AUTHORITATIVE_COOLDOWN_MS,
        "Authorized skill ID cast succeeds with authoritative cooldown");
  }

  private static void testServerMonotonicClockOverload(BossAvatarEncounterService svc) {
    AvatarSession s = svc.startEncounter("sess-clock", "Rg08_Ed_RolePlay", 9005L, 1, 100_000.0);
    AvatarSession first = svc.castAvatarSkill(s, "ROLE_ATTACKER_NEAR", "Boss_Rg08_NearSlash");
    check(first.lastEventMs() >= 0L
        && first.globalCastReadyAtMs() == first.lastEventMs()
            + BossAvatarEncounterService.GLOBAL_CAST_LOCK_MS,
        "Server monotonic clock overload records authoritative timestamps");
    checkThrows(
        IllegalStateException.class,
        () -> svc.castAvatarSkill(first, "ROLE_DEFENDER_NEAR", "Boss_Rg08_IronGuard"),
        "Immediate follow-up via server clock overload must be blocked by GCD");
  }

  private static void testPhaseCooldownFactorAndP14Compatibility(BossAvatarEncounterService svc) {
    // P14FinalCompletionRegression exact sequence: 1000L allowed, 2000L throws IllegalStateException
    AvatarSession p14 = svc.startEncounter("sess-p14", "Rg08_Ed_RolePlay", 9006L, 4, 1_000_000.0);
    p14 = svc.castAvatarSkill(p14, "ROLE_ATTACKER_NEAR", 1000L, 5000L);
    check(p14.skillReadyAtMs().get("Boss_Rg08_NearSlash") == 6000L,
        "Phase 1 Normal keeps 1.0x cooldownFactor (5000ms)");
    AvatarSession p14Final = p14;
    checkThrows(
        IllegalStateException.class,
        () -> svc.castAvatarSkill(p14Final, "ROLE_ATTACKER_NEAR", 2000L, 5000L),
        "P14 compatibility: recast at 2000L must throw IllegalStateException");

    // Phase 2 Pressure (0.90x) and preservation of lastEventMs across applyDamage
    AvatarSession p2 = svc.applyDamage(p14, 1_000_000.0, 0.0);
    check(p2.phase() == BossPhase.PHASE_2_PRESSURE && p2.lastEventMs() == 1000L,
        "applyDamage preserves lastEventMs into Phase 2");
    p2 = svc.castAvatarSkill(p2, "ROLE_DEFENDER_NEAR", 10_000L, 5000L);
    check(p2.skillReadyAtMs().get("Boss_Rg08_IronGuard") == 14_500L,
        "Phase 2 Pressure keeps 0.90x cooldownFactor (4500ms)");

    // Phase 3 Enraged (0.80x)
    AvatarSession p3 = svc.applyDamage(p2, 1_000_000.0, 0.0);
    check(p3.phase() == BossPhase.PHASE_3_ENRAGED && p3.enraged(), "Boss enters Phase 3 Enraged");
    p3 = svc.castAvatarSkill(p3, "ROLE_SUPPORTER", 20_000L, 5000L);
    check(p3.skillReadyAtMs().get("Boss_Rg08_DarkPulse") == 24_000L,
        "Phase 3 Enraged keeps 0.80x cooldownFactor (4000ms)");
  }

  private static void testZeroDamageCannotResetGcdOrClock(BossAvatarEncounterService svc) {
    AvatarSession s = svc.startEncounter("sess-zero-dmg-gcd", "Rg08_Ed_RolePlay", 9007L, 1, 100_000.0);
    long castAt = 5000L;
    long gcd = BossAvatarEncounterService.GLOBAL_CAST_LOCK_MS;
    AvatarSession afterCast = svc.castAvatarSkill(s, "ROLE_ATTACKER_NEAR", castAt, 3000L);
    AvatarSession afterZeroHit = svc.applyDamage(afterCast, 0.0, 0.0);
    check(afterZeroHit.lastEventMs() == castAt,
        "applyDamage(0, 0) must preserve lastEventMs");
    check(afterZeroHit.globalCastReadyAtMs() == castAt + gcd,
        "applyDamage(0, 0) must preserve globalCastReadyAtMs");

    checkThrows(
        IllegalStateException.class,
        () -> svc.castAvatarSkill(afterZeroHit, "ROLE_DEFENDER_NEAR", castAt, 3000L),
        "0-damage hit must not clear same-ms GCD lock");
    checkThrows(
        IllegalStateException.class,
        () -> svc.castAvatarSkill(afterZeroHit, "ROLE_DEFENDER_NEAR", castAt + gcd - 1L, 3000L),
        "0-damage hit must not clear 500ms GCD window");
    checkThrows(
        IllegalArgumentException.class,
        () -> svc.castAvatarSkill(afterZeroHit, "ROLE_DEFENDER_NEAR", castAt - 1L, 3000L),
        "0-damage hit must not allow monotonic clock rollback");

    AvatarSession afterGcd = svc.castAvatarSkill(afterZeroHit, "ROLE_DEFENDER_NEAR", castAt + gcd, 3000L);
    check(afterGcd.lastEventMs() == castAt + gcd,
        "2nd skill succeeds only after 500ms GCD elapses");
  }
}
