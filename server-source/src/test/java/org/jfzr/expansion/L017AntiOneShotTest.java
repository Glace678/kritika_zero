// 【模块职责】验证 L017 世界 Boss 伤害风控网关对秒杀改伤、超频重放、滑动窗口超 DPS、fail-closed 与合法爆发的裁决。
// 【上游入口与下游输出】独立命令行测试入口，使用临时 SQLite 与最小公式夹具调用 L017WorldBossDamageGuard 与 WorldBossService。
// 【线程模型与不变量】单线程显式模拟时钟与纳秒时间戳；隔离临时目录并在退出时彻底清理。
// 【安全修改指南（供人类与轻量 AI 阅读）】勿使用系统墙钟或修改生产库；保留 9999 万秒杀、100ms 普攻、段重放、5 秒窗口与合法爆发断言。

package org.jfzr.expansion;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.jfzr.combat.DamageFormulaEngine;
import org.jfzr.combat.DamageFormulaEngine.Actor;
import org.jfzr.combat.DamageFormulaEngine.Attack;
import org.jfzr.combat.FormulaTables;
import org.jfzr.combat.HitFeedbackValidator;
import org.jfzr.data.Database;
import org.jfzr.expansion.l017.L017DpsWindowTracker;
import org.jfzr.expansion.l017.L017WorldBossDamageGuard;
import org.jfzr.expansion.l017.L017WorldBossDamageGuard.AttackContext;
import org.jfzr.expansion.l017.L017WorldBossDamageGuard.DecisionCode;
import org.jfzr.expansion.l017.L017WorldBossDamageGuard.GuardResult;
import org.jfzr.expansion.l017.L017WorldBossDamageGuard.GuardStatsSnapshot;
import org.jfzr.expansion.l017.L017WorldBossDamageGuard.HitIdentity;
import org.jfzr.fairplay.CombatConsistencyValidator;
import org.jfzr.world.zenithboss.WorldBossService;

public final class L017AntiOneShotTest {
  private static final long ONE_SHOT_FORGED_DAMAGE = 99_999_999L;
  private static final long BOSS_MAX_HP = 10_000_000L;
  private static final int BOSS_TARGET_ID = 9001;
  private static final Instant T0 = Instant.parse("2026-12-30T12:00:00Z");

  private L017AntiOneShotTest() {}

  public static void main(String[] args) throws Exception {
    Path resourceDir = prepareFormulaFixture();
    try {
      DamageFormulaEngine engine = new DamageFormulaEngine(FormulaTables.load(resourceDir));
      verifyOneShotForgedDamageBlocked(engine);
      verifyHighFreqBasicAndSkillReplayBlocked(engine);
      verifySlidingWindowDpsCap(engine);
      verifyBossSingleHitRatioValve(engine);
      verifyFailClosedInvalidInputs(engine);
      verifyLegitimateHighBurstComboAndKill(engine);
      verifyReadOnlyStatsSnapshotAndAudit(engine);
      System.out.println("PASS L017AntiOneShotTest: all 7 cases verified");
    } finally {
      deleteTree(resourceDir);
    }
  }

  private static void verifyOneShotForgedDamageBlocked(DamageFormulaEngine engine) throws Exception {
    Path tmp = Files.createTempDirectory("l017-oneshot-");
    try (Database db = openTempDb(tmp)) {
      var boss = spawnBoss(db, BOSS_MAX_HP);
      var guard = new L017WorldBossDamageGuard(engine);
      Actor attacker = maxLevelPlayer(20_000.0);
      Actor bossActor = worldBossActor(70);
      AttackContext ctx = new AttackContext(
          boss.instanceId(), 1001L, "RedTeamCheater", 10L, 1,
          attacker, bossActor, Attack.ORDINARY, 1.0, 500_000.0,
          ONE_SHOT_FORGED_DAMAGE, T0.plusSeconds(10), 1_000_000_000L,
          HitIdentity.skillHit(1L, 0, BOSS_TARGET_ID));

      GuardResult result = guard.guardAndRecordDamage(db, ctx);
      check(!result.allowed(), "99,999,999 forged hit must be rejected");
      check(result.code() == DecisionCode.REJECTED_SINGLE_HIT_CAP,
          "expected REJECTED_SINGLE_HIT_CAP, got " + result.code());
      check(result.damageResult() == null, "rejected hit must not invoke WorldBossService");
      check(result.auditEvent() != null && result.auditEvent().rawDamage() == ONE_SHOT_FORGED_DAMAGE,
          "audit event must capture forged damage");

      try (Connection conn = db.open()) {
        var reloaded = WorldBossService.findById(conn, boss.instanceId()).orElseThrow();
        check(reloaded.currentHp() == BOSS_MAX_HP, "boss HP must remain untouched at full HP");
        check("ACTIVE".equals(reloaded.status()), "boss status must remain ACTIVE");
        check(reloaded.finishCharacterId() == 0L, "cheater must not receive last-hit credit");
        check(WorldBossService.leaderboard(db, boss.instanceId(), 10).isEmpty(),
            "cheater must have 0 recorded damage on leaderboard");
      }
      System.out.println("Case 1 (99,999,999 one-shot forged hit 100% blocked): PASS");
    } finally {
      deleteTree(tmp);
    }
  }

  private static void verifyHighFreqBasicAndSkillReplayBlocked(DamageFormulaEngine engine)
      throws Exception {
    Path tmp = Files.createTempDirectory("l017-rate-replay-");
    try (Database db = openTempDb(tmp)) {
      var boss = spawnBoss(db, BOSS_MAX_HP);
      var guard = new L017WorldBossDamageGuard(engine);
      Actor attacker = maxLevelPlayer(20_000.0);
      Actor bossActor = worldBossActor(70);
      long baseNs = 2_000_000_000L;

      GuardResult firstBasic = guard.guardAndRecordDamage(db, new AttackContext(
          boss.instanceId(), 2001L, "FastClicker", 10L, 1,
          attacker, bossActor, Attack.ORDINARY, 1.0, 1_000_000.0,
          10_000L, T0.plusSeconds(11), baseNs, HitIdentity.basicHit(BOSS_TARGET_ID)));
      check(firstBasic.allowed(), "first basic hit should pass");

      GuardResult fast20ms = guard.guardAndRecordDamage(db, new AttackContext(
          boss.instanceId(), 2001L, "FastClicker", 10L, 1,
          attacker, bossActor, Attack.ORDINARY, 1.0, 1_000_000.0,
          10_000L, T0.plusSeconds(11), baseNs + 20_000_000L, HitIdentity.basicHit(BOSS_TARGET_ID)));
      check(!fast20ms.allowed() && fast20ms.code() == DecisionCode.REJECTED_HIT_RATE_OR_REPLAY,
          "20ms basic hit must be rejected");

      GuardResult fast99ms = guard.guardAndRecordDamage(db, new AttackContext(
          boss.instanceId(), 2001L, "FastClicker", 10L, 1,
          attacker, bossActor, Attack.ORDINARY, 1.0, 1_000_000.0,
          10_000L, T0.plusSeconds(11), baseNs + 99_999_999L, HitIdentity.basicHit(BOSS_TARGET_ID)));
      check(!fast99ms.allowed() && fast99ms.code() == DecisionCode.REJECTED_HIT_RATE_OR_REPLAY,
          "99.999ms basic hit must be rejected");

      GuardResult valid100ms = guard.guardAndRecordDamage(db, new AttackContext(
          boss.instanceId(), 2001L, "FastClicker", 10L, 1,
          attacker, bossActor, Attack.ORDINARY, 1.0, 1_000_000.0,
          10_000L, T0.plusSeconds(12), baseNs + HitFeedbackValidator.BASIC_MIN_INTERVAL_NANOS,
          HitIdentity.basicHit(BOSS_TARGET_ID)));
      check(valid100ms.allowed(), "100ms basic hit should pass");

      GuardResult skill1 = guard.guardAndRecordDamage(db, new AttackContext(
          boss.instanceId(), 2001L, "FastClicker", 10L, 1,
          attacker, bossActor, new Attack(2.0, false, false), 1.0, 1_000_000.0,
          15_000L, T0.plusSeconds(13), baseNs + 200_000_000L,
          HitIdentity.skillHit(42L, 1, BOSS_TARGET_ID)));
      check(skill1.allowed(), "first skill segment should pass");

      GuardResult replaySkill = guard.guardAndRecordDamage(db, new AttackContext(
          boss.instanceId(), 2001L, "FastClicker", 10L, 1,
          attacker, bossActor, new Attack(2.0, false, false), 1.0, 1_000_000.0,
          15_000L, T0.plusSeconds(13), baseNs + 250_000_000L,
          HitIdentity.skillHit(42L, 1, BOSS_TARGET_ID)));
      check(!replaySkill.allowed() && replaySkill.code() == DecisionCode.REJECTED_HIT_RATE_OR_REPLAY,
          "duplicate (cast, segment, target) replay must be rejected");

      try (Connection conn = db.open()) {
        var reloaded = WorldBossService.findById(conn, boss.instanceId()).orElseThrow();
        long expectedHp = BOSS_MAX_HP - 10_000L - 10_000L - 15_000L;
        check(reloaded.currentHp() == expectedHp,
            "boss HP should reflect only valid hits, expected " + expectedHp + ", got " + reloaded.currentHp());
      }
      System.out.println("Case 2 (<100ms basic rate & skill segment replay 100% blocked): PASS");
    } finally {
      deleteTree(tmp);
    }
  }

  private static void verifySlidingWindowDpsCap(DamageFormulaEngine engine) throws Exception {
    Path tmp = Files.createTempDirectory("l017-dps-window-");
    try (Database db = openTempDb(tmp)) {
      var boss = spawnBoss(db, BOSS_MAX_HP);
      var guard = new L017WorldBossDamageGuard(engine);
      Actor attacker = maxLevelPlayer(50_000.0);
      Actor bossActor = worldBossActor(70);
      double maxDps = 20_000.0; // 5s window budget = 100,000
      long tBase = 5_000_000_000L;

      for (int i = 0; i < 4; i++) {
        GuardResult hit = guard.guardAndRecordDamage(db, new AttackContext(
            boss.instanceId(), 3001L, "SustainedHacker", 20L, 2,
            attacker, bossActor, Attack.ORDINARY, 1.0, maxDps,
            25_000L, T0.plusSeconds(20 + i), tBase + i * 500_000_000L,
            HitIdentity.skillHit(100L + i, 0, BOSS_TARGET_ID)));
        check(hit.allowed(), "hit #" + i + " within 100,000 5s budget should pass");
      }

      GuardResult fifthOverCap = guard.guardAndRecordDamage(db, new AttackContext(
          boss.instanceId(), 3001L, "SustainedHacker", 20L, 2,
          attacker, bossActor, Attack.ORDINARY, 1.0, maxDps,
          1L, T0.plusSeconds(23), tBase + 2_500_000_000L,
          HitIdentity.skillHit(105L, 0, BOSS_TARGET_ID)));
      check(!fifthOverCap.allowed() && fifthOverCap.code() == DecisionCode.REJECTED_DPS_WINDOW_CAP,
          "hit exceeding 5s DPS window must be rejected with REJECTED_DPS_WINDOW_CAP");

      long afterSlide = tBase + L017DpsWindowTracker.DEFAULT_WINDOW_NANOS + 1_000_000L;
      GuardResult afterWindowSlide = guard.guardAndRecordDamage(db, new AttackContext(
          boss.instanceId(), 3001L, "SustainedHacker", 20L, 2,
          attacker, bossActor, Attack.ORDINARY, 1.0, maxDps,
          25_000L, T0.plusSeconds(26), afterSlide,
          HitIdentity.skillHit(106L, 0, BOSS_TARGET_ID)));
      check(afterWindowSlide.allowed(), "hit after 5s window slide should pass");

      System.out.println("Case 3 (5s sliding window DPS cap & slide recovery): PASS");
    } finally {
      deleteTree(tmp);
    }
  }

  private static void verifyBossSingleHitRatioValve(DamageFormulaEngine engine) {
    var guard = new L017WorldBossDamageGuard(engine, 0.10, new L017DpsWindowTracker());
    Actor attacker = maxLevelPlayer(500_000.0);
    Actor bossActor = worldBossActor(70);
    long bossHp = 1_000_000L; // 10% safety valve = 100,000

    GuardResult overValve = guard.evaluate(new AttackContext(
        1L, 4001L, "ValveTester", 0L, 1,
        attacker, bossActor, new Attack(3.0, true, false), 1.0, 500_000.0,
        105_000L, T0.plusSeconds(30), 10_000_000_000L,
        HitIdentity.skillHit(200L, 0, BOSS_TARGET_ID)), bossHp);
    check(!overValve.allowed() && overValve.code() == DecisionCode.REJECTED_SINGLE_HIT_CAP,
        "damage exceeding maxHp * maxSingleHitRatio must be rejected");

    GuardResult withinValve = guard.evaluate(new AttackContext(
        1L, 4001L, "ValveTester", 0L, 1,
        attacker, bossActor, new Attack(3.0, true, false), 1.0, 500_000.0,
        100_000L, T0.plusSeconds(31), 10_500_000_000L,
        HitIdentity.skillHit(201L, 0, BOSS_TARGET_ID)), bossHp);
    check(withinValve.allowed(), "damage at exact maxHp * maxSingleHitRatio should pass");
    System.out.println("Case 4 (boss single-hit HP ratio safety valve): PASS");
  }

  private static void verifyFailClosedInvalidInputs(DamageFormulaEngine engine) throws Exception {
    Path tmp = Files.createTempDirectory("l017-fail-closed-");
    try (Database db = openTempDb(tmp)) {
      var boss = spawnBoss(db, BOSS_MAX_HP);
      var guard = new L017WorldBossDamageGuard(engine);
      Actor validBoss = worldBossActor(70);

      Actor missingPower = new Actor(70, true, "PLAYER", Map.of("CriticalRating", 100.0));
      checkInvalid(guard, db, new AttackContext(
          boss.instanceId(), 5001L, "NoPower", 0L, 1, missingPower, validBoss,
          Attack.ORDINARY, 1.0, 100_000.0, 1000L, T0.plusSeconds(5), 1_000_000_000L,
          HitIdentity.basicHit(BOSS_TARGET_ID)), "missing AttackPower");

      Actor nanStat = new Actor(70, true, "PLAYER",
          Map.of("AttackPower", 10_000.0, "DamagePlusRate", Double.NaN));
      checkInvalid(guard, db, new AttackContext(
          boss.instanceId(), 5002L, "NanStat", 0L, 1, nanStat, validBoss,
          Attack.ORDINARY, 1.0, 100_000.0, 1000L, T0.plusSeconds(5), 1_000_000_000L,
          HitIdentity.basicHit(BOSS_TARGET_ID)), "NaN stat");

      Actor negStat = new Actor(70, true, "PLAYER",
          Map.of("AttackPower", 10_000.0, "CriticalRating", -5.0));
      checkInvalid(guard, db, new AttackContext(
          boss.instanceId(), 5003L, "NegStat", 0L, 1, negStat, validBoss,
          Attack.ORDINARY, 1.0, 100_000.0, 1000L, T0.plusSeconds(5), 1_000_000_000L,
          HitIdentity.basicHit(BOSS_TARGET_ID)), "negative stat");

      Actor validAttacker = maxLevelPlayer(10_000.0);
      checkInvalid(guard, db, new AttackContext(
          boss.instanceId(), 5004L, "InfMult", 0L, 1, validAttacker, validBoss,
          Attack.ORDINARY, Double.POSITIVE_INFINITY, 100_000.0, 1000L, T0.plusSeconds(5),
          1_000_000_000L, HitIdentity.basicHit(BOSS_TARGET_ID)), "Infinity multiplier");

      checkInvalid(guard, db, null, "null context");

      try (Connection conn = db.open()) {
        var reloaded = WorldBossService.findById(conn, boss.instanceId()).orElseThrow();
        check(reloaded.currentHp() == BOSS_MAX_HP, "fail-closed cases must not mutate boss HP");
      }
      System.out.println("Case 5 (fail-closed missing/NaN/Infinity/negative inputs): PASS");
    } finally {
      deleteTree(tmp);
    }
  }

  private static void verifyLegitimateHighBurstComboAndKill(DamageFormulaEngine engine)
      throws Exception {
    Path tmp = Files.createTempDirectory("l017-legit-burst-");
    try (Database db = openTempDb(tmp)) {
      Actor maxedPlayer = maxLevelPlayer(80_000.0);
      Actor bossActor = worldBossActor(70);
      Attack awakeningCrit = new Attack(8.0, true, false);
      double ceiling = CombatConsistencyValidator.ceiling(
          engine, maxedPlayer, bossActor, awakeningCrit, 1.25);
      long legitimateBurst = (long) Math.floor(ceiling * 0.95);
      long bossHp = legitimateBurst * 4L;
      var boss = spawnBoss(db, bossHp);
      var guard = new L017WorldBossDamageGuard(engine, 0.30, new L017DpsWindowTracker());

      double maxDps = legitimateBurst * 2.0; // 5s budget = 10x single burst
      long totalDealt = 0L;
      GuardResult last = null;
      for (int seg = 0; seg < 4; seg++) {
        last = guard.guardAndRecordDamage(db, new AttackContext(
            boss.instanceId(), 6001L, "EndgameHero", 77L, 4,
            maxedPlayer, bossActor, awakeningCrit, 1.25, maxDps,
            legitimateBurst, T0.plusSeconds(40 + seg), 20_000_000_000L + seg * 300_000_000L,
            HitIdentity.skillHit(900L, seg, BOSS_TARGET_ID)));
        check(last.allowed(), "legitimate awakening segment " + seg + " must be allowed");
        check(last.damageResult() != null && last.damageResult().applied(),
            "legitimate damage must be applied to WorldBossService");
        totalDealt += legitimateBurst;
      }

      check(last != null && last.damageResult().killedNow(), "4th legitimate hit should kill boss");
      try (Connection conn = db.open()) {
        var reloaded = WorldBossService.findById(conn, boss.instanceId()).orElseThrow();
        check(reloaded.currentHp() == 0L && "KILLED".equals(reloaded.status()),
            "boss should be KILLED with 0 HP");
        check(reloaded.finishCharacterId() == 6001L, "legitimate killer should receive finish credit");
      }
      List<WorldBossService.DamageEntry> board = WorldBossService.leaderboard(db, boss.instanceId(), 5);
      check(board.size() == 1 && board.get(0).totalDamage() == totalDealt,
          "leaderboard must match exact legitimate burst total");
      System.out.println("Case 6 (legitimate high-multiplier crit awakening combo & kill): PASS");
    } finally {
      deleteTree(tmp);
    }
  }

  private static void verifyReadOnlyStatsSnapshotAndAudit(DamageFormulaEngine engine) {
    var guard = new L017WorldBossDamageGuard(engine);
    Actor attacker = maxLevelPlayer(20_000.0);
    Actor bossActor = worldBossActor(70);

    guard.evaluate(new AttackContext(
        1L, 7001L, "CheaterA", 0L, 1, attacker, bossActor, Attack.ORDINARY,
        1.0, 200_000.0, ONE_SHOT_FORGED_DAMAGE, T0, 1_000_000_000L,
        HitIdentity.basicHit(BOSS_TARGET_ID)), BOSS_MAX_HP);
    guard.evaluate(new AttackContext(
        1L, 7002L, "LegitB", 0L, 1, attacker, bossActor, Attack.ORDINARY,
        1.0, 200_000.0, 10_000L, T0, 1_000_000_000L,
        HitIdentity.basicHit(BOSS_TARGET_ID)), BOSS_MAX_HP);
    guard.evaluate(new AttackContext(
        1L, 7002L, "LegitB", 0L, 1, attacker, bossActor, Attack.ORDINARY,
        1.0, 200_000.0, 10_000L, T0, 1_010_000_000L,
        HitIdentity.basicHit(BOSS_TARGET_ID)), BOSS_MAX_HP);

    GuardStatsSnapshot snap = guard.snapshot();
    check(snap.totalChecked() == 3L, "totalChecked should be 3");
    check(snap.totalAllowed() == 1L, "totalAllowed should be 1");
    check(snap.totalRejected() == 2L, "totalRejected should be 2");
    check(snap.rejectedByReason().get(DecisionCode.REJECTED_SINGLE_HIT_CAP) == 1L,
        "single-hit rejection count should be 1");
    check(snap.rejectedByReason().get(DecisionCode.REJECTED_HIT_RATE_OR_REPLAY) == 1L,
        "rate/replay rejection count should be 1");
    check(snap.recentViolatorCharacterIds().equals(List.of(7001L, 7002L)),
        "recent violators must record 7001 and 7002");
    check(snap.recentAuditEvents().size() == 2, "recent audit events should contain 2 entries");

    boolean immutable = false;
    try {
      snap.recentViolatorCharacterIds().add(9999L);
    } catch (UnsupportedOperationException expected) {
      immutable = true;
    }
    check(immutable, "snapshot collections must be unmodifiable");
    System.out.println("Case 7 (read-only risk stats snapshot & audit events): PASS");
  }

  private static void checkInvalid(
      L017WorldBossDamageGuard guard, Database db, AttackContext ctx, String label)
      throws Exception {
    GuardResult res = guard.guardAndRecordDamage(db, ctx);
    check(!res.allowed() && res.code() == DecisionCode.REJECTED_INVALID_INPUT,
        label + " must fail-closed with REJECTED_INVALID_INPUT, got " + res.code());
  }

  private static Actor maxLevelPlayer(double attackPower) {
    return new Actor(70, true, "PLAYER", Map.of(
        "AttackPower", attackPower,
        "CriticalRating", 2500.0,
        "CriticalDamageRate", 2.2,
        "BackAtkDmgRate", 1.5,
        "DamagePlusRate", 0.35,
        "DamagePlusRateToBossMonster", 0.25));
  }

  private static Actor worldBossActor(int level) {
    return new Actor(level, false, "BOSS", Map.of("Armor", 4000.0));
  }

  private static WorldBossService.BossInstance spawnBoss(Database db, long maxHp) throws Exception {
    return WorldBossService.spawnInstance(
        db, 0, 70, "StageWB", "NpcWB", maxHp, T0, T0.plusSeconds(1800), T0);
  }

  private static Database openTempDb(Path dir) {
    return new Database(dir.resolve("wb-l017.db").toString());
  }

  private static Path prepareFormulaFixture() throws IOException {
    Path root = Files.createTempDirectory("l017-formula-res-");
    Path formulaDst = root.resolve("Common/Script/Formula");
    Path stageDst = root.resolve("Common/Database/Stage");
    Files.createDirectories(formulaDst);
    Files.createDirectories(stageDst);
    Path srcFormula = Path.of("resource-minimal/Common/Script/Formula");
    Files.copy(srcFormula.resolve("NpcStatus.lua"), formulaDst.resolve("NpcStatus.lua"));
    Files.copy(srcFormula.resolve("RequiredValueTable.lua"),
        formulaDst.resolve("RequiredValueTable.lua"));
    String difficultyXml =
        "<Root><StageDifficultySettings><item><Id value=\"NORMAL\"/>"
            + "<StatusIncreaseRate><item><key value=\"MaxHp\"/><value value=\"1.0\"/></item>"
            + "</StatusIncreaseRate></item></StageDifficultySettings></Root>";
    Files.writeString(stageDst.resolve("StageDifficultySettings.xml"), difficultyXml,
        StandardCharsets.UTF_8);
    return root;
  }

  private static void deleteTree(Path root) {
    if (root == null || !Files.exists(root)) {
      return;
    }
    try (var stream = Files.walk(root)) {
      stream.sorted((a, b) -> b.compareTo(a)).forEach(p -> {
        try {
          Files.deleteIfExists(p);
        } catch (IOException ignored) {
          // Best-effort cleanup of temp directory.
        }
      });
    } catch (IOException ignored) {
      // Best-effort cleanup of temp directory.
    }
  }

  private static void check(boolean cond, String message) {
    if (!cond) {
      throw new AssertionError("L017AntiOneShotTest failed: " + message);
    }
  }
}
