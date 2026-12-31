// 【模块职责】验证领主脱战归位回血重置与狂暴/预警过渡态丢失目标后的归位闭环。
// 【上游入口与下游输出】直接驱动 MonsterAiBrain，独立校验 L043 抗界外白嫖与过渡态不变量。
// 【线程模型与不变量】单线程确定性时钟模拟，不依赖数据库、网络端口或外部进程。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整脱战归位、狂暴退出或预警取消逻辑后须重跑本测试。
package org.jfzr.zenith;

import org.jfzr.combat.ai.MonsterAiBrain;

public final class L043BossLeashAntiCheeseTest {
  private static int assertions;

  private static void check(boolean ok, String label) {
    assertions++;
    if (!ok) {
      throw new AssertionError("L043BossLeashAntiCheeseTest failed: " + label);
    }
  }

  public static void main(String[] args) {
    verifyBoundaryKitingCannotZeroDamageKillBoss();
    verifyEnrageTargetDeathDisengagesAndReturnsHome();
    verifyTelegraphTargetLossDisengagesAndReturnsHome();
    verifyCooldownDamagePreservedBeforeHomeReset();
    verifyHighDpsRangedCannotKillReturningBoss();
    verifyReturnHomeSuppressesAndClearsThreat();
    System.out.println("{\"status\":\"PASS\",\"suite\":\"L043BossLeashAntiCheeseTest\",\"assertions\":"
        + assertions + "}");
  }

  private static void verifyBoundaryKitingCannotZeroDamageKillBoss() {
    MonsterAiBrain boss = new MonsterAiBrain(4301, MonsterAiBrain.Tier.BOSS, 0.0, 0.0, 1000.0, 0L);
    double targetX = 1800.0;
    long now = 0L;
    int leashDisengages = 0;
    int fullHealResets = 0;
    boolean sawPhase2BeforeReset = false;

    for (int step = 1; step <= 600; step++) {
      now += 100L;
      if (step % 5 == 1) {
        boss.applyDamage(20.0, now);
      }
      boolean wasReturning = boss.isReturningHome();
      double hpBeforeTick = boss.hp();
      if (boss.phase() >= 2) {
        sawPhase2BeforeReset = true;
      }
      MonsterAiBrain.AiEvent ev = boss.tick(now, targetX, 0.0, true);
      if (ev != null
          && ev.fromState() == MonsterAiBrain.State.APPROACH
          && ev.toState() == MonsterAiBrain.State.IDLE) {
        leashDisengages++;
      }
      if (wasReturning && !boss.isReturningHome() && hpBeforeTick < boss.maxHp()) {
        check(Math.abs(boss.hp() - boss.maxHp()) < 1e-6,
            "boss restores full HP upon arriving home (hp=" + boss.hp() + ")");
        check(boss.phase() == 1, "boss resets phase to 1 upon arriving home");
        check(Math.hypot(boss.posX(), boss.posZ()) <= 10.0,
            "boss is within HOME_ARRIVAL_RADIUS after reset");
        fullHealResets++;
      }
      check(!boss.isDead(), "boss must not be zero-damage kited to death at x=1800 (step=" + step + ")");
    }
    check(leashDisengages >= 2,
        "boss experienced repeated boundary leash disengages (count=" + leashDisengages + ")");
    check(fullHealResets >= 2,
        "boss completed return-home full heal resets (count=" + fullHealResets + ")");

    // After resetting home, boss can cleanly trigger phase 2 enrage again when engaged normally.
    MonsterAiBrain resetBoss = new MonsterAiBrain(4302, MonsterAiBrain.Tier.BOSS, 0.0, 0.0, 1000.0, 0L);
    long t = 0L;
    resetBoss.applyDamage(20.0, t += 100L);
    resetBoss.tick(t += 250L, 1800.0, 0.0, true); // APPROACH
    for (int i = 0; i < 80 && resetBoss.state() != MonsterAiBrain.State.IDLE; i++) {
      t += 100L;
      resetBoss.tick(t, 1800.0, 0.0, true);
    }
    check(resetBoss.state() == MonsterAiBrain.State.IDLE && resetBoss.isReturningHome(),
        "boss enters returningHome after hitting maxHomeLeash");
    // Drop below 50% HP before reaching home to verify enrage flag resets on arrival.
    resetBoss.applyDamage(550.0, t += 100L);
    check(resetBoss.state() == MonsterAiBrain.State.IDLE && resetBoss.isReturningHome(),
        "damage while returningHome does not interrupt return to home");
    for (int i = 0; i < 100 && resetBoss.isReturningHome(); i++) {
      t += 100L;
      resetBoss.tick(t, 1800.0, 0.0, true);
    }
    check(!resetBoss.isReturningHome() && Math.abs(resetBoss.hp() - 1000.0) < 1e-6
        && resetBoss.phase() == 1,
        "boss fully resets HP and phase after returning home");
    MonsterAiBrain.AiEvent reEnrage = resetBoss.applyDamage(600.0, t += 100L);
    check(reEnrage != null && reEnrage.toState() == MonsterAiBrain.State.ENRAGE
        && resetBoss.phase() == 2,
        "boss can trigger phase 2 enrage again after home reset (sawPhase2=" + sawPhase2BeforeReset + ")");
  }

  private static void verifyEnrageTargetDeathDisengagesAndReturnsHome() {
    MonsterAiBrain boss = new MonsterAiBrain(4303, MonsterAiBrain.Tier.BOSS, 0.0, 0.0, 1000.0, 0L);
    long t = 0L;
    boss.tick(t += 100L, 600.0, 0.0, true); // AGGRO
    boss.tick(t += 250L, 600.0, 0.0, true); // APPROACH
    for (int i = 0; i < 15; i++) {
      boss.tick(t += 100L, 600.0, 0.0, true);
    }
    check(boss.posX() > 100.0, "boss moved away from home before enrage (posX=" + boss.posX() + ")");

    MonsterAiBrain.AiEvent enrage = boss.applyDamage(600.0, t += 50L);
    check(enrage != null && enrage.toState() == MonsterAiBrain.State.ENRAGE && boss.phase() == 2,
        "boss entered ENRAGE away from home");

    // Target dies before ENRAGE_HOLD_MS completes.
    MonsterAiBrain.AiEvent exit = boss.tick(t += 650L, 600.0, 0.0, false);
    check(exit != null && exit.toState() == MonsterAiBrain.State.IDLE,
        "ENRAGE exit with dead target transitions to IDLE instead of APPROACH");
    check(boss.isReturningHome(),
        "ENRAGE exit with dead target sets returningHome=true");
    check(boss.currentSkillId().isEmpty() && boss.comboStep() == 0,
        "ENRAGE disengage clears skill and combo state");

    for (int i = 0; i < 60 && boss.isReturningHome(); i++) {
      boss.tick(t += 100L, 600.0, 0.0, false);
    }
    check(!boss.isReturningHome() && Math.hypot(boss.posX(), boss.posZ()) <= 10.0,
        "boss walked back to home after ENRAGE target death");
    check(Math.abs(boss.hp() - 1000.0) < 1e-6 && boss.phase() == 1,
        "boss healed to full and reset phase upon returning home after ENRAGE disengage");
  }

  private static void verifyTelegraphTargetLossDisengagesAndReturnsHome() {
    MonsterAiBrain boss = new MonsterAiBrain(4304, MonsterAiBrain.Tier.BOSS, 0.0, 0.0, 1000.0, 0L);
    long t = 0L;
    boss.tick(t += 100L, 500.0, 0.0, true); // AGGRO
    boss.tick(t += 250L, 500.0, 0.0, true); // APPROACH
    for (int i = 0; i < 40 && boss.state() != MonsterAiBrain.State.TELEGRAPH; i++) {
      boss.tick(t += 100L, 500.0, 0.0, true);
    }
    check(boss.state() == MonsterAiBrain.State.TELEGRAPH && boss.posX() > 100.0,
        "boss reached TELEGRAPH away from home (posX=" + boss.posX() + ")");
    check(boss.isAoeTelegraph() && boss.isInterruptWindow() && !boss.currentSkillId().isEmpty(),
        "boss opened telegraph flags and skillId");

    // Target disappears during TELEGRAPH.
    MonsterAiBrain.AiEvent disengage = boss.tick(t += 100L, 500.0, 0.0, false);
    check(disengage != null && disengage.toState() == MonsterAiBrain.State.IDLE,
        "TELEGRAPH target loss transitions to IDLE");
    check(boss.isReturningHome(),
        "TELEGRAPH target loss sets returningHome=true");
    check(!boss.isAoeTelegraph() && !boss.isInterruptWindow()
        && boss.currentSkillId().isEmpty() && boss.comboStep() == 0,
        "TELEGRAPH target loss clears telegraph flags and skillId");

    double posBeforeReturn = boss.posX();
    boss.tick(t += 200L, 500.0, 0.0, false);
    check(boss.posX() < posBeforeReturn,
        "boss moves back toward home after TELEGRAPH target loss");
    for (int i = 0; i < 60 && boss.isReturningHome(); i++) {
      boss.tick(t += 100L, 500.0, 0.0, false);
    }
    check(!boss.isReturningHome() && Math.hypot(boss.posX(), boss.posZ()) <= 10.0,
        "boss completes return to home after TELEGRAPH target loss");
  }

  private static void verifyCooldownDamagePreservedBeforeHomeReset() {
    MonsterAiBrain boss = new MonsterAiBrain(4305, MonsterAiBrain.Tier.BOSS, 0.0, 0.0, 1000.0, 0L);
    long t = 0L;
    boss.applyDamage(20.0, t += 100L);
    boss.tick(t += 250L, 1800.0, 0.0, true); // APPROACH
    for (int i = 0; i < 80 && boss.state() != MonsterAiBrain.State.IDLE; i++) {
      boss.tick(t += 100L, 1800.0, 0.0, true);
    }
    check(boss.state() == MonsterAiBrain.State.IDLE && boss.isReturningHome(),
        "boss disengaged at leash boundary");
    double hpAtDisengage = boss.hp();
    for (int hit = 0; hit < 4; hit++) {
      t += 250L;
      boss.applyDamage(10.0, t);
      boss.tick(t, 1800.0, 0.0, true);
    }
    check(Math.abs(boss.hp() - (hpAtDisengage - 40.0)) < 1e-6,
        "applyDamage still deducts HP during LEASH_DISENGAGE_COOLDOWN_MS");
    check(boss.state() == MonsterAiBrain.State.IDLE && boss.isReturningHome(),
        "boss remains IDLE and returningHome during leash cooldown hits");
  }

  private static void verifyHighDpsRangedCannotKillReturningBoss() {
    MonsterAiBrain boss = new MonsterAiBrain(4306, MonsterAiBrain.Tier.BOSS, 0.0, 0.0, 1000.0, 0L);
    long t = 0L;
    int attacker = 7701;
    int fullHealResets = 0;

    // 60 seconds of out-of-leash ranged kiting with 200 DPS pressure during return-home windows.
    for (int step = 1; step <= 600; step++) {
      t += 100L;
      boolean wasReturning = boss.isReturningHome();
      if (wasReturning) {
        boss.applyDamage(attacker, 20.0, t); // 200 DPS while returning home
      } else if (step % 10 == 1) {
        boss.applyDamage(attacker, 20.0, t); // pull boss toward leash boundary
      }
      boss.tick(t, 1800.0, 0.0, true);
      check(!boss.isDead(), "boss must survive 200 DPS out-of-leash return-home attack (step=" + step + ")");
      if (wasReturning && !boss.isReturningHome()) {
        check(Math.abs(boss.hp() - 1000.0) < 1e-6 && boss.phase() == 1,
            "boss restores full HP and phase 1 after surviving 200 DPS return");
        check(boss.threatOf(attacker) == 0.0 && boss.currentTargetSerial() == 0,
            "boss has zero threat and no target after completing return home");
        fullHealResets++;
      }
    }
    check(fullHealResets >= 3,
        "boss completed multiple full-heal return resets under 200 DPS harassment (count=" + fullHealResets + ")");

    // Verify lethal burst during 1500ms leash cooldown clamps HP to 1.0, then post-cooldown is immune.
    MonsterAiBrain lethalTest = new MonsterAiBrain(4307, MonsterAiBrain.Tier.BOSS, 0.0, 0.0, 1000.0, 0L);
    long now = 0L;
    lethalTest.applyDamage(attacker, 20.0, now += 100L);
    lethalTest.tick(now += 250L, 1800.0, 0.0, true);
    for (int i = 0; i < 80 && !lethalTest.isReturningHome(); i++) {
      lethalTest.tick(now += 100L, 1800.0, 0.0, true);
    }
    check(lethalTest.isReturningHome(), "boss entered returningHome for lethal-clamp check");
    MonsterAiBrain.AiEvent cooldownHit = lethalTest.applyDamage(attacker, 5000.0, now += 200L);
    check(cooldownHit == null && !lethalTest.isDead() && Math.abs(lethalTest.hp() - 1.0) < 1e-6,
        "lethal damage during leash cooldown clamps HP to 1.0 without killing returning boss");
    for (int i = 0; i < 16; i++) {
      lethalTest.tick(now += 100L, 1800.0, 0.0, true);
    }
    check(lethalTest.isReturningHome(), "boss is still returning home after 1500ms cooldown");
    double hpAfterCooldown = lethalTest.hp();
    MonsterAiBrain.AiEvent immuneHit = lethalTest.applyDamage(attacker, 500.0, now += 100L);
    check(immuneHit == null && Math.abs(lethalTest.hp() - hpAfterCooldown) < 1e-6,
        "damage after leash cooldown is completely ignored while returningHome");
  }

  private static void verifyReturnHomeSuppressesAndClearsThreat() {
    MonsterAiBrain boss = new MonsterAiBrain(4308, MonsterAiBrain.Tier.BOSS, 0.0, 0.0, 1000.0, 0L);
    long t = 0L;
    int attacker = 7702;
    int injectedAttacker = 7703;
    boss.applyDamage(attacker, 50.0, t += 100L);
    check(Math.abs(boss.threatOf(attacker) - 50.0) < 1e-6,
        "normal engagement records attacker threat");
    boss.tick(t += 250L, 1800.0, 0.0, true);
    for (int i = 0; i < 80 && !boss.isReturningHome(); i++) {
      boss.tick(t += 100L, 1800.0, 0.0, true);
    }
    check(boss.isReturningHome() && boss.threatOf(attacker) == 0.0,
        "disengaging at leash boundary clears existing threat");

    // Hits during leash cooldown and post-cooldown return must not add threat.
    boss.applyDamage(attacker, 100.0, t += 200L);
    check(boss.threatOf(attacker) == 0.0 && boss.threatTableSize() == 0,
        "applyDamage during leash cooldown does not record threat");
    for (int i = 0; i < 16; i++) {
      boss.tick(t += 100L, 1800.0, 0.0, true);
    }
    boss.applyDamage(attacker, 100.0, t += 100L);
    check(boss.threatOf(attacker) == 0.0 && boss.threatTableSize() == 0,
        "applyDamage during post-cooldown returnHome does not record threat");

    // Even if threat was injected directly before arriving home, completeReturnHomeReset clears it.
    boss.addThreat(injectedAttacker, 250.0);
    check(Math.abs(boss.threatOf(injectedAttacker) - 250.0) < 1e-6,
        "direct addThreat populates threat table before home reset");
    for (int i = 0; i < 100 && boss.isReturningHome(); i++) {
      boss.tick(t += 100L, 1800.0, 0.0, true);
    }
    check(!boss.isReturningHome() && Math.abs(boss.hp() - 1000.0) < 1e-6,
        "boss completed return-home full heal reset");
    check(boss.threatOf(attacker) == 0.0 && boss.threatOf(injectedAttacker) == 0.0
            && boss.threatTableSize() == 0 && boss.currentTargetSerial() == 0,
        "completeReturnHomeReset clears threatTable and currentTargetSerial");
  }
}
