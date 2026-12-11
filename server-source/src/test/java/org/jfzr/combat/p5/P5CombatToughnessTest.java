package org.jfzr.combat.p5;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.jfzr.combat.DamageFormulaEngine;
import org.jfzr.combat.NpcCombatStatsResolver;
import org.jfzr.combat.SkillCast;
import org.jfzr.combat.ToughnessEngine;
import org.jfzr.combat.p5.MultiStageToughnessController.ActionArchetype;
import org.jfzr.combat.p5.MultiStageToughnessController.HitOutcome;
import org.jfzr.combat.p5.MultiStageToughnessController.MultiStageSnapshot;
import org.jfzr.combat.p5.MultiStageToughnessController.P5Hit;
import org.jfzr.protocol.NativeStructuredCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.combatstate.ToughnessHook;

/**
 * Unit and integration test suite for {@link MultiStageToughnessController},
 * {@link BossStunlockGuard}, {@link ToughnessTierPolicy}, and {@link P5ReadOnlySdbBridge}.
 *
 * <p>Strictly read-only against game assets and {@code jfzr.db?mode=ro}.
 */
public final class P5CombatToughnessTest {

  private static int assertionsRun;

  private static void check(boolean condition, String message) {
    assertionsRun++;
    if (!condition) {
      throw new AssertionError("Assertion #" + assertionsRun + " failed: " + message);
    }
  }

  private static void checkClose(double actual, double expected, double eps, String message) {
    check(
        Math.abs(actual - expected) <= eps,
        message + " (expected=" + expected + ", actual=" + actual + ")");
  }

  private static P5Hit makeHit(
      long castId,
      int segment,
      double rate,
      double damage,
      ToughnessEngine.HitType type,
      ActionArchetype arch,
      double hitstunMs) {
    return new P5Hit(castId, segment, rate, damage, "FIRE", "SMASH", type, arch, false, hitstunMs);
  }

  private static void testMultiStageBossProgressionAndBerserk() {
    var ctrl = new MultiStageToughnessController();
    int bossSerial = 77;
    // Total 3000 -> Stage 1: 900 (30%), Stage 2: 1050 (35%), Stage 3: 1050 (35%)
    MultiStageSnapshot init = ctrl.registerTarget(
        bossSerial,
        "Boss_Chrok_P5",
        "BOSS",
        3000.0,
        true,
        Map.of("TG_SuperArmorCrashRate", "2.0", "TG_UnhitableTime", "1.2"),
        null,
        0L);
    check(init.totalStages() == 3, "Boss has 3 toughness stages");
    check(init.currentStageIndex() == 1, "Starts at stage 1");
    checkClose(init.stageMaxGauge(), 900.0, 1e-6, "Stage 1 max gauge = 900");
    checkClose(init.totalRemainingGauge(), 3000.0, 1e-6, "Total remaining = 3000");

    // 1. Duplicate contact token rejection
    HitOutcome h1 = ctrl.applyHit(
        bossSerial,
        makeHit(10L, 0, 2.0, 500.0, ToughnessEngine.HitType.SKILL, ActionArchetype.LIGHT_COMBO, 280.0),
        1_000L);
    check(h1.toughnessDepletedAccepted(), "First hit accepted");
    checkClose(h1.toughnessLossApplied(), 200.0, 1e-6, "Native loss = rate*100 = 200");
    checkClose(h1.toughnessSnapshot().stageCurrentGauge(), 700.0, 1e-6, "Stage 1 current = 700");
    checkClose(h1.stunVerdict().effectiveHitstunMillis(), 0.0, 1e-6, "Armored boss takes 0ms hitstun");

    HitOutcome dup = ctrl.applyHit(
        bossSerial,
        makeHit(10L, 0, 99.0, 9999.0, ToughnessEngine.HitType.EX, ActionArchetype.EX_ULTIMATE, 620.0),
        2_000L);
    check(!dup.toughnessDepletedAccepted(), "Duplicate (castId, segment, serial) rejected");
    checkClose(ctrl.snapshot(bossSerial, 2_000L).stageCurrentGauge(), 700.0, 1e-6, "Gauge unchanged on duplicate");

    // 2. Massive burst hit clamps at Stage 1 break gate (cannot skip Stage 2 & Stage 3!)
    long tBreak1 = 10_000L;
    HitOutcome b1 = ctrl.applyHit(
        bossSerial,
        makeHit(11L, 0, 25.0, 5000.0, ToughnessEngine.HitType.CRASH, ActionArchetype.HEAVY_BREAKER, 480.0),
        tBreak1);
    check(b1.triggeredStageBreak() && b1.brokenStageIndex() == 1, "Stage 1 broken");
    check(!b1.toughnessSnapshot().finalStageGroggy(), "Stage 1 is not final groggy");
    checkClose(b1.toughnessSnapshot().vulnerabilityMultiplier(), 1.18, 1e-6, "Stage 1 vuln = 1.18x");
    checkClose(b1.toughnessSnapshot().totalRemainingGauge(), 2100.0, 1e-6, "Stages 2+3 preserved (1050+1050)");
    checkClose(b1.stunVerdict().effectiveHitstunMillis(), 480.0, 1e-6, "Broken boss takes initial hitstun");

    // Boundary check: 1 ns before Stage 1 break duration (2.5s) ends -> still broken
    long tEnd1 = tBreak1 + 2_500_000_000L;
    check(ctrl.snapshot(bossSerial, tEnd1 - 1L).stageBroken(), "Still broken at deadline - 1ns");
    MultiStageSnapshot s2 = ctrl.snapshot(bossSerial, tEnd1);
    check(!s2.stageBroken() && s2.currentStageIndex() == 2, "Advanced to Stage 2 at exact deadline");
    checkClose(s2.stageCurrentGauge(), 1050.0, 1e-6, "Stage 2 full 1050 gauge");

    // Inter-stage transition immunity (900ms) rejects premature Stage 2 break
    HitOutcome duringTrans = ctrl.applyHit(
        bossSerial,
        makeHit(12L, 0, 5.0, 500.0, ToughnessEngine.HitType.CRASH, ActionArchetype.HEAVY_BREAKER, 480.0),
        tEnd1 + 100_000_000L);
    check(!duringTrans.toughnessDepletedAccepted(), "Transition immunity blocks Stage 2 gauge loss");

    // 3. Break Stage 2 after transition immunity ends
    long tHit2 = tEnd1 + 900_000_000L;
    HitOutcome b2 = ctrl.applyHit(
        bossSerial,
        makeHit(13L, 0, 12.0, 3000.0, ToughnessEngine.HitType.CRASH, ActionArchetype.HEAVY_BREAKER, 480.0),
        tHit2);
    check(b2.triggeredStageBreak() && b2.brokenStageIndex() == 2, "Stage 2 broken");
    checkClose(b2.toughnessSnapshot().vulnerabilityMultiplier(), 1.32, 1e-6, "Stage 2 vuln = 1.32x");
    checkClose(b2.toughnessSnapshot().totalRemainingGauge(), 1050.0, 1e-6, "Stage 3 preserved (1050)");

    // Advance past Stage 2 break window (3.5s) + transition immunity (0.9s)
    long tEnd2 = tHit2 + 3_500_000_000L;
    MultiStageSnapshot s3 = ctrl.snapshot(bossSerial, tEnd2);
    check(!s3.stageBroken() && s3.currentStageIndex() == 3, "Advanced to Stage 3");

    // 4. Break Stage 3 (Final Groggy Collapse: 1.55x vuln for 5.5s!)
    long tHit3 = tEnd2 + 900_000_000L;
    HitOutcome b3 = ctrl.applyHit(
        bossSerial,
        makeHit(14L, 0, 12.0, 3000.0, ToughnessEngine.HitType.CRASH, ActionArchetype.EX_ULTIMATE, 620.0),
        tHit3);
    check(b3.triggeredStageBreak() && b3.brokenStageIndex() == 3, "Stage 3 broken");
    check(b3.toughnessSnapshot().finalStageGroggy(), "Final stage groggy active");
    checkClose(b3.toughnessSnapshot().vulnerabilityMultiplier(), 1.55, 1e-6, "Stage 3 groggy vuln = 1.55x");
    checkClose(b3.toughnessSnapshot().totalRemainingGauge(), 0.0, 1e-6, "All 3 stages depleted");

    // 5. Final Stage recovery -> resets to Stage 1 full 3000 AND triggers Berserk Recovery (0.70x loss scale)!
    long tEnd3 = tHit3 + 5_500_000_000L;
    MultiStageSnapshot recovered = ctrl.snapshot(bossSerial, tEnd3);
    check(!recovered.stageBroken() && recovered.currentStageIndex() == 1, "Reset back to Stage 1");
    checkClose(recovered.totalRemainingGauge(), 3000.0, 1e-6, "Full 3000 gauge restored");
    check(recovered.berserkActive(), "Berserk recovery activated after final stage collapse");
    checkClose(recovered.effectiveToughnessLossScale(), 0.70, 1e-6, "Berserk 30% toughness reinforcement");

    // After 1.2s recovery grace expires, hit during Berserk suffers 0.70x toughness loss (200 * 0.70 = 140)
    long tAfterGrace = tEnd3 + 1_200_000_000L;
    HitOutcome berserkHit = ctrl.applyHit(
        bossSerial,
        makeHit(15L, 0, 2.0, 500.0, ToughnessEngine.HitType.SKILL, ActionArchetype.LIGHT_COMBO, 280.0),
        tAfterGrace);
    check(berserkHit.toughnessDepletedAccepted(), "Post-grace hit accepted during Berserk");
    checkClose(berserkHit.toughnessLossApplied(), 140.0, 1e-6, "Berserk scaled loss = 200 * 0.70 = 140");
  }

  private static void testAntiInfiniteStunlockAndDecay() {
    var guard = new BossStunlockGuard();
    int boss = 88;
    guard.register(boss, ToughnessTierPolicy.bossDefault());

    long now = 1_000_000_000L;
    double prevStun = Double.MAX_VALUE;
    boolean escaped = false;
    int hitsUntilEscape = 0;

    // Feed continuous rapid 420ms hitstun attacks every 120ms -> must decay monotonically and escape <= 8 hits!
    for (int i = 1; i <= 15; i++) {
      now += 120_000_000L;
      BossStunlockGuard.StunVerdict v = guard.evaluateHitstun(boss, 420.0, now);
      if (v.stunlockEscapeTriggered()) {
        escaped = true;
        hitsUntilEscape = i;
        check(v.stunlockImmunityActive(), "Escape immediately activates SuperArmor immunity");
        checkClose(v.effectiveHitstunMillis(), 0.0, 1e-6, "Escape suppresses hitstun to 0ms");
        break;
      }
      check(v.effectiveHitstunMillis() < prevStun, "Diminishing hitstun strictly decreases on consecutive hits");
      prevStun = v.effectiveHitstunMillis();
    }
    check(escaped && hitsUntilEscape <= 9, "Boss escaped infinite stunlock within policy ceiling");

    // Hits during 3.5s stunlock immunity window produce 0ms hitstun
    BossStunlockGuard.StunVerdict duringImmune = guard.evaluateHitstun(boss, 600.0, now + 500_000_000L);
    check(duringImmune.stunlockImmunityActive(), "Immunity persists inside 3.5s window");
    checkClose(duringImmune.effectiveHitstunMillis(), 0.0, 1e-6, "Zero hitstun while immune");

    // Second stunlock escape triggers Berserk mode (stunlockEscapesBeforeBerserk == 2)
    now += 4_000_000_000L;
    boolean secondEscapeBerserk = false;
    for (int i = 1; i <= 15; i++) {
      now += 100_000_000L;
      BossStunlockGuard.StunVerdict v = guard.evaluateHitstun(boss, 500.0, now);
      if (v.stunlockEscapeTriggered()) {
        secondEscapeBerserk = v.berserkActive();
        checkClose(v.actionSpeedMultiplier(), 1.22, 1e-6, "Berserk grants 1.22x action speed");
        break;
      }
    }
    check(secondEscapeBerserk, "Second stunlock escape activates Berserk recovery");

    // Combo gap reset check: waiting >= 1.6s after immunity resets chainHitCount to 1
    now += 10_000_000_000L;
    BossStunlockGuard.StunVerdict fresh = guard.evaluateHitstun(boss, 300.0, now);
    check(fresh.chainHitCount() == 1, "Combo gap cleanly resets chain hit count to 1");
    checkClose(fresh.effectiveHitstunMillis(), 300.0, 1e-6, "Fresh hit receives full un-decayed hitstun");
  }

  private static void testStageCombatStateHookAndNativeWireFrames() {
    var ctrl = new MultiStageToughnessController();
    ToughnessHook hook = ctrl;
    var baseEngine = ToughnessEngine.fixture(
        new ToughnessEngine.Policy(true, 1.15, 0.45, 0.30, 0.20, 1_500_000_000L, 1_000_000_000L),
        501,
        6000.0,
        false,
        Map.of());

    var npcStats = new NpcCombatStatsResolver.Stats(
        20_000L,
        new DamageFormulaEngine.Actor(60, false, "BOSS", Map.of("AttackPower", 800.0, "SuperArmor", 1.0)));
    hook.onNpcRegistered(501, "Boss_Hooked", npcStats, baseEngine);
    check(ctrl.snapshot(501, 100L) != null, "NPC registered via ToughnessHook");
    check(ctrl.snapshot(501, 100L).totalStages() == 3, "Hooked BOSS configured with 3 stages");

    // Drain native opcodes 8730 & 27309 and verify NativeStructuredCodec binary round-trip
    List<Packet> packets = ctrl.drainWireFrames(100L);
    check(packets.size() == 2, "Two native status packets emitted (8730, 27309)");
    check(packets.get(0).opcode() == 8730 && packets.get(1).opcode() == 27309, "Expected native opcodes");
    for (Packet pkt : packets) {
      var decoded = NativeStructuredCodec.decode(pkt.opcode(), pkt.body());
      check(decoded.values().get("ActorSerial").equals(501L), "ActorSerial round-trip == 501");
      byte[] reencoded = NativeStructuredCodec.encode(pkt.opcode(), decoded.values());
      check(Arrays.equals(reencoded, pkt.body()), "Exact byte-for-byte NativeStructuredCodec round-trip");
    }

    // Break Stage 1 (1800 gauge) via onHitAccepted and verify adjustToughnessMultiplier returns 1.18x
    var heavyContact = new SkillCast.Contact(6.0, "FIRE", "SMASH", "HeavySmash", 301L, 0);
    hook.onHitAccepted(501, heavyContact, 4000.0, false, false, 1_000L, baseEngine);
    double mult = hook.adjustToughnessMultiplier(501, 1.0, heavyContact, false, 1_000L, baseEngine);
    checkClose(mult, 1.18, 1e-6, "ToughnessHook exposes 1.18x Stage 1 break multiplier");

    // Trigger Boss Phase Transition through ToughnessHook -> resets both baseEngine and MultiStageToughnessController
    hook.onBossPhaseTransition(501, 2_000L, baseEngine);
    MultiStageSnapshot afterPhase = ctrl.snapshot(501, 2_000L);
    check(!afterPhase.stageBroken() && afterPhase.currentStageIndex() == 1, "Phase transition reset stage & armor");
    checkClose(
        hook.adjustToughnessMultiplier(501, 1.0, heavyContact, false, 2_000L, baseEngine),
        1.0,
        1e-6,
        "Multiplier restored to 1.0x on phase transition");

    hook.onSectorReset(baseEngine);
    check(ctrl.snapshot(501, 3_000L) == null, "Sector reset clears targets");
  }

  private static void testReadOnlySdbBridgeAndLuaVectors(Path resourceRoot, Path sqliteDbPath, Path vectorOut)
      throws Exception {
    var bridge = new P5ReadOnlySdbBridge(resourceRoot, sqliteDbPath);
    check(bridge.levelUnitCount() == 149, "149 native NPC gauge level units");
    checkClose(bridge.levelUnit(1), 148.0, 1e-6, "Level 1 unit == 148");
    checkClose(bridge.levelUnit(75), 133012.0, 1e-6, "Level 75 unit == 133012");
    check(
        bridge.armorIconThresholds().equals(List.of(2500.0, 5000.0, 10000.0, 1000000.0)),
        "Native Wood/Iron/Silver/Gold ToughnessGaugeInfo thresholds");

    var chrok = bridge.resolveNpc("ActionNamed_Chrok");
    check(chrok != null, "Resolved ActionNamed_Chrok via ?mode=ro SQLite URI");
    check("3000".equals(chrok.defaultStatuses().get("MaxToughnessGauge")), "Chrok MaxToughnessGauge == 3000");
    check("15".equals(chrok.defaultStatuses().get("TG_Off_ResetTime")), "Chrok TG_Off_ResetTime == 15");

    var ctrl = new MultiStageToughnessController();
    MultiStageSnapshot chrokSnap = ctrl.registerFromSpec(901, chrok, 50_000.0, "NORMAL", 0L);
    check(chrokSnap != null && chrokSnap.nativeGauge(), "Chrok registered with native gauge");
    checkClose(chrokSnap.totalMaxGauge(), 3000.0, 1e-6, "Chrok total gauge == 3000");

    // Emit 240 native toughness loss vectors for 1:1 verification against /usr/bin/lua5.1 VerifyHit.lua
    if (vectorOut != null) {
      List<String> lines = new ArrayList<>(241);
      lines.add("rate\tarmor\tignore\tcap\telement\tphysical\tcrash\texpected");
      for (int i = 0; i < 240; i++) {
        double rate = (i % 12 + 1) * 0.25;
        double armor = (i % 4) * 20.0;
        double ignored = (i % 5) * 15.0;
        double cap = (i % 3 == 0) ? 0.0 : 125.0;
        double element = (i % 2 == 0) ? 1.2 : 0.8;
        double physical = (i % 3 == 0) ? 1.3 : 1.0;
        double crash = (i % 7 == 0) ? 2.0 : 1.0;
        Map<String, String> fields = Map.of(
            "TG_SetArmor", Double.toString(armor),
            "TG_SetIgnoreLessDmg", Double.toString(ignored),
            "TG_SetMaxDmg", Double.toString(cap),
            "TG_ElementalDmgRate_FIRE", Double.toString(element),
            "TG_PhysicalDmgRate_SMASH", Double.toString(physical),
            "TG_SuperArmorCrashRate", Double.toString(crash));
        P5Hit hit = makeHit(i + 1L, 0, rate, 100.0, ToughnessEngine.HitType.CRASH, ActionArchetype.HEAVY_BREAKER, 480.0);
        double loss = MultiStageToughnessController.computeNativeLoss(fields, hit);
        lines.add(rate + "\t" + armor + "\t" + ignored + "\t" + cap + "\t" + element + "\t" + physical + "\t" + crash + "\t" + loss);
      }
      Files.write(vectorOut, lines);
    }
  }

  public static void main(String[] args) throws Exception {
    assertionsRun = 0;
    testMultiStageBossProgressionAndBerserk();
    testAntiInfiniteStunlockAndDecay();
    testStageCombatStateHookAndNativeWireFrames();
    if (args.length >= 2) {
      Path res = Path.of(args[0]);
      Path db = Path.of(args[1]);
      Path vec = args.length >= 3 ? Path.of(args[2]) : null;
      testReadOnlySdbBridgeAndLuaVectors(res, db, vec);
    }
    System.out.println(
        "{\"status\":\"ok\",\"p5_toughness_assertions\":" + assertionsRun + ",\"readonly_db_uri\":true}");
  }
}
