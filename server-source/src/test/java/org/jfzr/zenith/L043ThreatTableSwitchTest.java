// 【模块职责】回归验证 L043 多目标仇恨表、同帧次优目标切换与无效目标（serial<=0/非存活/非有限坐标）过滤契约。
// 【上游入口与下游输出】直接调用 MonsterAiBrain 与 MonsterAiScheduler（单目标兼容与多目标工厂入口）并校验状态机与攻击窗口。
// 【线程模型与不变量】纯内存同步驱动 tickOnce/tick，不读写数据库或常驻线程，结束自动 close() 清理调度器状态。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改仇恨排序、脱战清空或 TargetSnapshot 有效性门禁后须重跑本测试与 PhaseCCombatAiRegression。
package org.jfzr.zenith;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.jfzr.combat.ai.MonsterAiBrain;
import org.jfzr.combat.ai.MonsterAiScheduler;
import org.jfzr.combat.ai.MonsterAiScheduler.TargetSnapshot;

public final class L043ThreatTableSwitchTest {
  private static int assertions;

  private static void check(boolean ok, String label) {
    assertions++;
    if (!ok) {
      throw new AssertionError("L043 check failed: " + label);
    }
  }

  public static void main(String[] args) {
    verifyZeroAndInvalidSerialBlocked();
    verifyDualTargetThreatAccumulationAndTieBreak();
    verifySameTickSwitchOnDeathOfflineAndOutOfBounds();
    verifyAllTargetsLostDisengagesReturnsHomeAndClearsThreat();
    verifyThreatTableBoundedCapacity();
    verifyMultiTargetSchedulerSwitchAndAttackWindow();
    verifyDamagedPursuitPreservesRangedThreatAndPrioritizesThreat();
    System.out.println("{\"status\":\"PASS\",\"suite\":\"L043ThreatTableSwitchTest\",\"assertions\":"
        + assertions + "}");
  }

  private static void verifyZeroAndInvalidSerialBlocked() {
    TargetSnapshot zeroSerial = new TargetSnapshot(0, 100.0, 0.0, true);
    TargetSnapshot negSerial = new TargetSnapshot(-5, 100.0, 0.0, true);
    TargetSnapshot nanCoord = new TargetSnapshot(10, Double.NaN, 0.0, true);
    TargetSnapshot deadTarget = new TargetSnapshot(11, 100.0, 0.0, false);

    check(!TargetSnapshot.isValid(zeroSerial), "serial=0 is invalid");
    check(!TargetSnapshot.isValid(negSerial), "serial<0 is invalid");
    check(!TargetSnapshot.isValid(nanCoord), "NaN coord is invalid");
    check(!TargetSnapshot.isValid(deadTarget), "alive=false is invalid");
    check(!TargetSnapshot.isValid(null), "null target is invalid");

    MonsterAiBrain brain = new MonsterAiBrain(1001, MonsterAiBrain.Tier.NORMAL, 0, 0, 500, 0);
    brain.addThreat(0, 500.0);
    brain.addThreat(-1, 500.0);
    brain.addThreat(10, Double.NaN);
    brain.addThreat(10, -50.0);
    check(brain.threatTableSize() == 0, "invalid threat entries ignored");

    MonsterAiBrain.AiEvent e1 = brain.tick(100, zeroSerial);
    check(e1 == null && brain.state() == MonsterAiBrain.State.IDLE && brain.currentTargetSerial() == 0,
        "brain.tick rejects TargetSnapshot(0, 100, 0, true) without AGGRO");
    MonsterAiBrain.AiEvent e2 = brain.tick(200, List.of(zeroSerial, negSerial, nanCoord, deadTarget));
    check(e2 == null && brain.state() == MonsterAiBrain.State.IDLE,
        "brain.tick(candidates) rejects all invalid targets without AGGRO");

    try (MonsterAiScheduler legacy = new MonsterAiScheduler(() -> zeroSerial, null, null)) {
      MonsterAiBrain mob = new MonsterAiBrain(1002, MonsterAiBrain.Tier.ELITE, 0, 0, 800, 0);
      legacy.register(mob);
      List<MonsterAiBrain.AiEvent> events = legacy.tickOnce(100);
      check(events.isEmpty() && mob.state() == MonsterAiBrain.State.IDLE,
          "legacy single-target MonsterAiScheduler blocks serial=0 AGGRO");
    }

    try (MonsterAiScheduler multi = MonsterAiScheduler.withMultiTargets(
        () -> List.of(zeroSerial, negSerial, nanCoord, deadTarget), null, null)) {
      MonsterAiBrain mob = new MonsterAiBrain(1003, MonsterAiBrain.Tier.BOSS, 0, 0, 2000, 0);
      multi.register(mob);
      List<MonsterAiBrain.AiEvent> events = multi.tickOnce(100);
      check(events.isEmpty() && mob.state() == MonsterAiBrain.State.IDLE,
          "multi-target MonsterAiScheduler blocks invalid targets without AGGRO");
    }
  }

  private static void verifyDualTargetThreatAccumulationAndTieBreak() {
    MonsterAiBrain boss = new MonsterAiBrain(2001, MonsterAiBrain.Tier.BOSS, 0, 0, 5000, 0);
    TargetSnapshot tank = new TargetSnapshot(101, 220.0, 0.0, true);
    TargetSnapshot dps = new TargetSnapshot(102, 100.0, 0.0, true);

    boss.applyDamage(101, 300.0, 100);
    boss.applyDamage(102, 150.0, 120);
    check(boss.threatOf(101) == 300.0 && boss.threatOf(102) == 150.0,
        "applyDamage accumulates threat per attacker serial");

    TargetSnapshot picked = boss.selectTarget(List.of(dps, tank));
    check(picked.serial() == 101 && boss.currentTargetSerial() == 101,
        "higher threat target wins even when further away");

    // Equal threat breaks ties by shorter distance
    boss.addThreat(102, 150.0);
    check(boss.threatOf(101) == boss.threatOf(102), "equal threat setup");
    TargetSnapshot tiePicked = boss.selectTarget(List.of(tank, dps));
    check(tiePicked.serial() == 102 && boss.currentTargetSerial() == 102,
        "equal threat selects closer target");

    // Removing threat drops back to remaining threatened target
    boss.removeThreat(102);
    check(boss.threatOf(102) == 0.0, "removeThreat deletes entry");
    TargetSnapshot afterRemove = boss.selectTarget(List.of(tank, dps));
    check(afterRemove.serial() == 101, "remaining threatened target selected after removeThreat");
  }

  private static void verifySameTickSwitchOnDeathOfflineAndOutOfBounds() {
    // 1) Primary dies (alive = false) -> same-tick switch to secondary
    MonsterAiBrain mobDeath = new MonsterAiBrain(3001, MonsterAiBrain.Tier.ELITE, 0, 0, 2000, 0);
    TargetSnapshot p1 = new TargetSnapshot(201, 150.0, 0.0, true);
    TargetSnapshot p2 = new TargetSnapshot(202, 200.0, 0.0, true);
    mobDeath.addThreat(201, 500.0);
    mobDeath.addThreat(202, 250.0);
    mobDeath.tick(100, List.of(p1, p2)); // AGGRO
    mobDeath.tick(400, List.of(p1, p2)); // APPROACH
    check(mobDeath.state() == MonsterAiBrain.State.APPROACH && mobDeath.currentTargetSerial() == 201,
        "locked onto primary target 201");

    TargetSnapshot p1Dead = new TargetSnapshot(201, 150.0, 0.0, false);
    mobDeath.tick(500, List.of(p1Dead, p2));
    check(mobDeath.currentTargetSerial() == 202
        && mobDeath.threatOf(201) == 0.0
        && mobDeath.state() != MonsterAiBrain.State.IDLE,
        "primary death prunes 201 and switches to 202 in same tick without IDLE");

    // 2) Primary goes offline / changes zone (disappears from candidate list) -> same-tick switch
    MonsterAiBrain mobOffline = new MonsterAiBrain(3002, MonsterAiBrain.Tier.ELITE, 0, 0, 2000, 0);
    mobOffline.addThreat(201, 600.0);
    mobOffline.addThreat(202, 300.0);
    mobOffline.tick(100, List.of(p1, p2)); // AGGRO
    mobOffline.tick(400, List.of(p1, p2)); // APPROACH
    check(mobOffline.currentTargetSerial() == 201, "locked onto 201 before offline");

    mobOffline.tick(500, List.of(p2));
    check(mobOffline.currentTargetSerial() == 202
        && mobOffline.threatOf(201) == 0.0
        && mobOffline.state() != MonsterAiBrain.State.IDLE,
        "primary offline prunes 201 and switches to 202 in same tick without IDLE");

    // 3) Primary moves out of disengage bounds (> 1.4 * aggroRange = 700 for NORMAL) -> same-tick switch
    MonsterAiBrain mobOob = new MonsterAiBrain(3003, MonsterAiBrain.Tier.NORMAL, 0, 0, 1000, 0);
    TargetSnapshot near1 = new TargetSnapshot(301, 120.0, 0.0, true);
    TargetSnapshot near2 = new TargetSnapshot(302, 180.0, 0.0, true);
    mobOob.addThreat(301, 800.0);
    mobOob.addThreat(302, 200.0);
    mobOob.tick(100, List.of(near1, near2)); // AGGRO
    mobOob.tick(400, List.of(near1, near2)); // APPROACH
    check(mobOob.currentTargetSerial() == 301, "locked onto 301 before out-of-bounds");

    TargetSnapshot escaped1 = new TargetSnapshot(301, 1500.0, 0.0, true);
    mobOob.tick(500, List.of(escaped1, near2));
    check(mobOob.currentTargetSerial() == 302
        && mobOob.threatOf(301) == 0.0
        && mobOob.state() != MonsterAiBrain.State.IDLE,
        "primary out-of-bounds prunes 301 and switches to 302 in same tick without IDLE");
  }

  private static void verifyAllTargetsLostDisengagesReturnsHomeAndClearsThreat() {
    MonsterAiBrain mob = new MonsterAiBrain(4001, MonsterAiBrain.Tier.NORMAL, 0, 0, 1000, 0);
    TargetSnapshot p1 = new TargetSnapshot(401, 400.0, 0.0, true);
    TargetSnapshot p2 = new TargetSnapshot(402, 420.0, 0.0, true);
    mob.addThreat(401, 400.0);
    mob.addThreat(402, 200.0);

    mob.tick(100, List.of(p1, p2)); // AGGRO
    mob.tick(400, List.of(p1, p2)); // APPROACH
    mob.tick(1400, List.of(p1, p2)); // moves toward p1 (~130 units away from home)
    check(mob.posX() > 50.0 && mob.state() == MonsterAiBrain.State.APPROACH,
        "mob moved away from home during pursuit");

    // All targets die/disappear
    MonsterAiBrain.AiEvent disengaged = mob.tick(1500, List.of(
        new TargetSnapshot(401, 400.0, 0.0, false),
        new TargetSnapshot(402, 420.0, 0.0, false)));
    check(disengaged != null && disengaged.toState() == MonsterAiBrain.State.IDLE,
        "all targets dead disengages to IDLE");
    check(mob.threatTableSize() == 0 && mob.currentTargetSerial() == 0,
        "disengage clears threat table and currentTargetSerial");

    double posAtDisengage = mob.posX();
    long now = 1500;
    for (int step = 0; step < 40 && Math.hypot(mob.posX(), mob.posZ()) > 10.0; step++) {
      now += 100;
      mob.tick(now, List.of());
    }
    check(mob.posX() < posAtDisengage && Math.hypot(mob.posX(), mob.posZ()) <= 10.0,
        "mob smoothly returns home after disengage");
    check(mob.threatTableSize() == 0, "threat table remains empty after returning home");
  }

  private static void verifyThreatTableBoundedCapacity() {
    MonsterAiBrain boss = new MonsterAiBrain(5001, MonsterAiBrain.Tier.BOSS, 0, 0, 10000, 0);
    for (int serial = 1; serial <= MonsterAiBrain.MAX_THREAT_ENTRIES + 20; serial++) {
      boss.addThreat(serial, serial * 10.0);
    }
    check(boss.threatTableSize() == MonsterAiBrain.MAX_THREAT_ENTRIES,
        "threat table capped at MAX_THREAT_ENTRIES=" + MonsterAiBrain.MAX_THREAT_ENTRIES);
    check(boss.threatOf(1) == 0.0 && boss.threatOf(MonsterAiBrain.MAX_THREAT_ENTRIES + 20) > 0.0,
        "lowest-threat entries evicted while highest-threat entries retained");

    // Death clears threat table
    boss.applyDamage(10000.0, 100);
    check(boss.isDead() && boss.threatTableSize() == 0 && boss.currentTargetSerial() == 0,
        "death clears threat table");
  }

  private static void verifyMultiTargetSchedulerSwitchAndAttackWindow() {
    AtomicReference<List<TargetSnapshot>> party = new AtomicReference<>(List.of(
        new TargetSnapshot(601, 100.0, 0.0, true),
        new TargetSnapshot(602, 110.0, 0.0, true)));
    try (MonsterAiScheduler scheduler =
        MonsterAiScheduler.withMultiTargets(party::get, null, null)) {
      MonsterAiBrain normal = new MonsterAiBrain(6001, MonsterAiBrain.Tier.NORMAL, 0, 0, 1000, 0);
      scheduler.register(normal);
      scheduler.applyDamage(6001, 601, 400.0, 100);
      scheduler.applyDamage(6001, 602, 200.0, 110);
      scheduler.tickOnce(400);  // APPROACH -> targets 601
      check(normal.currentTargetSerial() == 601, "scheduler tracks primary threat target 601");

      // Primary 601 dies before attack lands; secondary 602 stays in melee range
      party.set(List.of(
          new TargetSnapshot(601, 100.0, 0.0, false),
          new TargetSnapshot(602, 110.0, 0.0, true)));
      scheduler.tickOnce(500);  // switches to 602 and enters TELEGRAPH
      check(normal.currentTargetSerial() == 602 && normal.state() == MonsterAiBrain.State.TELEGRAPH,
          "scheduler switches to 602 and enters TELEGRAPH in same tick");
      scheduler.tickOnce(1750); // ATTACK against 602
      check(normal.state() == MonsterAiBrain.State.ATTACK && normal.isLastAttackInHitWindow(),
          "attack lands on switched target 602");
      check(scheduler.attackWindowSnapshot(602).hitWindowCount() == 1L,
          "attackWindowSnapshot recorded for switched target 602");
      check(scheduler.attackWindowSnapshot(601).hitWindowCount() == 0L,
          "dead primary target 601 has no attack window recorded");

      // Also verify fluent setTargetsSupplier reconfiguration
      List<TargetSnapshot> emptyList = new ArrayList<>();
      scheduler.setTargetsSupplier(() -> emptyList);
      scheduler.tickOnce(2000); // RECOVER
      scheduler.tickOnce(3500); // IDLE & clear threat
      check(normal.state() == MonsterAiBrain.State.IDLE && normal.threatTableSize() == 0,
          "setTargetsSupplier empty list disengages and clears threat");
    }
  }

  private static void verifyDamagedPursuitPreservesRangedThreatAndPrioritizesThreat() {
    // NORMAL aggroRange=500, disengage maxRange=700; 双方均在超距区，主攻手 101 更远但有 500 仇恨
    MonsterAiBrain mob = new MonsterAiBrain(7001, MonsterAiBrain.Tier.NORMAL, 0, 0, 2000, 0);
    TargetSnapshot tank = new TargetSnapshot(101, 1300.0, 0.0, true);
    TargetSnapshot bystander = new TargetSnapshot(102, 1100.0, 0.0, true);
    TargetSnapshot deadTarget = new TargetSnapshot(103, 900.0, 0.0, false);

    mob.addThreat(103, 900.0);
    mob.applyDamage(101, 500.0, 100);
    check(mob.state() == MonsterAiBrain.State.AGGRO && mob.threatOf(101) == 500.0,
        "ranged damage triggers AGGRO with 500 threat on attacker 101");

    // 受击追击宽限期内：剔除死亡/离线目标 103，保留存活远程主攻手 101 仇恨并优先锁定 101
    mob.tick(200, List.of(bystander, tank, deadTarget));
    check(mob.threatOf(101) == 500.0 && mob.currentTargetSerial() == 101,
        "damaged pursuit preserves ranged threat 500.0 and locks onto tank 101 over closer bystander 102");
    check(mob.threatOf(103) == 0.0,
        "damaged pursuit still prunes dead/invalid target 103 in same tick");

    mob.tick(400, List.of(bystander, tank)); // 进入 APPROACH 仍保持主攻手仇恨与锁定
    check(mob.state() == MonsterAiBrain.State.APPROACH
        && mob.threatOf(101) == 500.0
        && mob.currentTargetSerial() == 101,
        "APPROACH during damaged pursuit keeps tank 101 threat and target lock");

    // 受击追击宽限期（4000ms）结束后，超距目标仇恨正常清理并脱战
    MonsterAiBrain.AiEvent disengaged = mob.tick(4500, List.of(bystander, tank));
    check(disengaged != null && disengaged.toState() == MonsterAiBrain.State.IDLE,
        "after damaged pursuit grace expires, out-of-range targets disengage to IDLE");
    check(mob.threatOf(101) == 0.0 && mob.threatTableSize() == 0 && mob.currentTargetSerial() == 0,
        "after damaged pursuit grace expires, out-of-range threat is pruned");
  }
}
