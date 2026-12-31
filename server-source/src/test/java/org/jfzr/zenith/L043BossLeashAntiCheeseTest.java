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
    verifyHighDpsBoundaryKitingSurvivesAndClearsThreat();
    verifyReturnHomeImmunityAndCooldownLethalClamp();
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

  private static void verifyHighDpsBoundaryKitingSurvivesAndClearsThreat() {
    MonsterAiBrain boss = new MonsterAiBrain(4306, MonsterAiBrain.Tier.BOSS, 0.0, 0.0, 1000.0, 0L);
    int attackerSerial = 9001;
    long now = 0L;
    int fullHealResets = 0;

    // 界外（x=1800）持续拉脱 1000 HP 领主 60 秒：追击期保持拉怪，归位期以 200 DPS（20/100ms）持续输出。
    for (int step = 1; step <= 600; step++) {
      now += 100L;
      if (boss.isReturningHome()) {
        boss.applyDamage(attackerSerial, 20.0, now);
      } else if (step % 5 == 1) {
        boss.applyDamage(attackerSerial, 20.0, now);
      }
      boolean wasReturning = boss.isReturningHome();
      boss.tick(now, 1800.0, 0.0, true);
      check(!boss.isDead(), "200 DPS 界外归位集火不能击杀领主 (step=" + step + ")");
      if (wasReturning && !boss.isReturningHome()) {
        check(Math.abs(boss.hp() - boss.maxHp()) < 1e-6,
            "200 DPS 压力下归位完成应恢复满血 (hp=" + boss.hp() + ")");
        check(boss.threatOf(attackerSerial) == 0.0 && boss.threatTableSize() == 0,
            "归位完成后仇恨表应彻底清零 (threat=" + boss.threatOf(attackerSerial) + ")");
        check(boss.currentTargetSerial() == 0,
            "归位完成后 currentTargetSerial 应归零 (target=" + boss.currentTargetSerial() + ")");
        fullHealResets++;
      }
    }
    check(fullHealResets >= 2, "60 秒界外 200 DPS 压测应至少完成 2 次归位满血复位 (count=" + fullHealResets + ")");
    check(!boss.isDead(), "60 秒界外 200 DPS 持续输出结束后领主仍存活");
  }

  private static void verifyReturnHomeImmunityAndCooldownLethalClamp() {
    MonsterAiBrain boss = new MonsterAiBrain(4307, MonsterAiBrain.Tier.BOSS, 0.0, 0.0, 1000.0, 0L);
    int attackerSerial = 9002;
    long t = 0L;
    boss.applyDamage(attackerSerial, 20.0, t += 100L);
    boss.tick(t += 250L, 1800.0, 0.0, true);
    for (int i = 0; i < 80 && boss.state() != MonsterAiBrain.State.IDLE; i++) {
      boss.tick(t += 100L, 1800.0, 0.0, true);
    }
    check(boss.state() == MonsterAiBrain.State.IDLE && boss.isReturningHome(),
        "领主到达牵引上限后应进入 IDLE 且 returningHome=true");

    // 脱战冷却窗口内遭受超过当前血量的致命伤害：钳制至 1.0 HP 不致死且不写入仇恨。
    boss.applyDamage(attackerSerial, 5000.0, t += 200L);
    check(!boss.isDead() && Math.abs(boss.hp() - 1.0) < 1e-6,
        "冷却期内归位受致命伤害应钳制在 1.0 HP 且不致死 (hp=" + boss.hp() + ")");
    check(boss.threatOf(attackerSerial) == 0.0,
        "冷却期内归位受击不应写入仇恨 (threat=" + boss.threatOf(attackerSerial) + ")");

    // 超过 1500ms 脱战冷却后，归位期间完全免伤且拒收仇恨。
    for (int i = 0; i < 16; i++) {
      boss.tick(t += 100L, 1800.0, 0.0, true);
    }
    check(boss.isReturningHome(), "超过 1500ms 脱战冷却后领主仍在归位途中");
    double hpAfterCooldown = boss.hp();
    boss.applyDamage(attackerSerial, 300.0, t += 100L);
    check(Math.abs(boss.hp() - hpAfterCooldown) < 1e-6,
        "冷却期过后归位期间应免疫伤害不扣血 (hp=" + boss.hp() + ")");
    check(boss.threatOf(attackerSerial) == 0.0,
        "冷却期过后归位期间应拒收仇恨 (threat=" + boss.threatOf(attackerSerial) + ")");

    // 即使外部显式写入仇恨，归位完成复位时也必须通过 clearThreat() 清空。
    boss.addThreat(attackerSerial, 150.0);
    for (int i = 0; i < 100 && boss.isReturningHome(); i++) {
      boss.tick(t += 100L, 1800.0, 0.0, true);
    }
    check(!boss.isReturningHome() && Math.abs(boss.hp() - boss.maxHp()) < 1e-6,
        "领主归位完成后应恢复满血");
    check(boss.threatOf(attackerSerial) == 0.0 && boss.currentTargetSerial() == 0,
        "completeReturnHomeReset 必须清空仇恨表与当前目标");
  }
}
