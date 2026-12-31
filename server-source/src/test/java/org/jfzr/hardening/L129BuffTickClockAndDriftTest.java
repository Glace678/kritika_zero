// 【模块职责】回归验证 BuffTickScheduler 的单调时钟钳制、固定节拍零漂移推进与长卡顿防多跳风暴。
// 【上游入口与下游输出】直接调用 BuffTickScheduler 公共接口并解码 0x7E42 ChangeBuffDuration 封包。
// 【线程模型与不变量】独立内存调度器实例，测试结束通过 try-with-resources 关闭守护线程池无泄漏。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更 BuffTickScheduler 时钟或周期结算逻辑后须重跑本测试。
package org.jfzr.hardening;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.jfzr.combat.BuffTickScheduler;
import org.jfzr.protocol.P12ConditionalS2cCodec;
import org.jfzr.protocol.Packet;

public final class L129BuffTickClockAndDriftTest {
  private static int assertions;

  private static void check(boolean condition, String label) {
    assertions++;
    if (!condition) {
      throw new AssertionError("L129BuffTickClockAndDriftTest failed: " + label);
    }
  }

  public static void main(String[] args) throws Exception {
    verifyZeroDriftFixedCadenceUnder200msSteps();
    verifyNoPhantomTickAfterExpiry();
    verifyClockRollback30sDoesNotFreezeOrInflateOrDelayFloor();
    verifyLongStall10sTriggersSingleTickAndRealignsPhase();
    verifyScheduledMonotonicTickLifecycle();
    System.out.println("{\"status\":\"PASS\",\"assertions\":" + assertions + "}");
  }

  private static void verifyZeroDriftFixedCadenceUnder200msSteps() {
    List<BuffTickScheduler.TickEffect> damageTicks = new ArrayList<>();
    try (BuffTickScheduler buffs = new BuffTickScheduler(200L, null, effect -> {
      if (effect.deltaHp() != 0.0) {
        damageTicks.add(effect);
      }
    })) {
      buffs.setActorHp(1001, 1000.0, 1000.0);
      BuffTickScheduler.BuffSpec dot =
          new BuffTickScheduler.BuffSpec(
              "Dot_500ms", "DOT", 1, 1, 2500L, 500L, 20.0, 0.0, Map.of(), false, false);
      buffs.applyBuff(1001, 1, dot, 0L);

      for (long t = 200L; t <= 3000L; t += 200L) {
        buffs.tickOnce(t);
      }

      check(damageTicks.size() == 5,
          "durationMs=2500 tickIntervalMs=500 under 200ms steps triggers exactly 5 ticks, got "
              + damageTicks.size());
      check(buffs.actorHp(1001) == 900.0,
          "expected HP 900.0 after 5 ticks of 20 damage, got " + buffs.actorHp(1001));
      check(damageTicks.get(4).expired(),
          "5th tick at expiry boundary should carry expired=true");
      check(buffs.activeBuffs(1001, 3000L).isEmpty(),
          "buff should be removed after expiry");
    }
  }

  private static void verifyNoPhantomTickAfterExpiry() {
    List<BuffTickScheduler.TickEffect> damageTicks = new ArrayList<>();
    try (BuffTickScheduler buffs = new BuffTickScheduler(200L, null, effect -> {
      if (effect.deltaHp() != 0.0) {
        damageTicks.add(effect);
      }
    })) {
      buffs.setActorHp(1002, 1000.0, 1000.0);
      BuffTickScheduler.BuffSpec dot =
          new BuffTickScheduler.BuffSpec(
              "Dot_2300ms", "DOT", 1, 1, 2300L, 500L, 20.0, 0.0, Map.of(), false, false);
      buffs.applyBuff(1002, 1, dot, 0L);

      for (long t = 200L; t <= 3000L; t += 200L) {
        buffs.tickOnce(t);
      }

      check(damageTicks.size() == 4,
          "durationMs=2300 tickIntervalMs=500 should trigger 4 ticks without phantom post-expiry tick, got "
              + damageTicks.size());
      check(buffs.actorHp(1002) == 920.0,
          "expected HP 920.0 after 4 ticks, got " + buffs.actorHp(1002));
    }
  }

  private static void verifyClockRollback30sDoesNotFreezeOrInflateOrDelayFloor() {
    List<Packet> packets = new ArrayList<>();
    List<BuffTickScheduler.TickEffect> effects = new ArrayList<>();
    try (BuffTickScheduler buffs = new BuffTickScheduler(200L, packets::add, effects::add)) {
      long base = 1_700_000_000_000L;
      buffs.setActorHp(2001, 1000.0, 1000.0);
      BuffTickScheduler.BuffSpec dot =
          new BuffTickScheduler.BuffSpec(
              "Dot_Rollback", "DOT", 1, 1, 5000L, 1000L, 30.0, 0.0, Map.of(), false, false);
      buffs.applyBuff(2001, 1, dot, base);
      buffs.addFloor(new BuffTickScheduler.FloorEffect(
          2001, 1, "Floor_Rollback", 0, 0, 0, 0, 0, 1, base + 2000L, true));

      // Advance normally to base + 2000ms: triggers ticks at 1000 and 2000, floor expires at 2000
      buffs.tickOnce(base + 1000L);
      check(buffs.actorHp(2001) == 970.0, "first tick before rollback");

      // Advance clock to base + 2000ms via another call, then simulate 30s NTP rollback on tickOnce
      buffs.activeBuffs(2001, base + 2000L);
      packets.clear();
      List<BuffTickScheduler.TickEffect> rolledBackTick = buffs.tickOnce(base - 28_000L);

      check(rolledBackTick.size() == 1 && rolledBackTick.get(0).deltaHp() == -30.0,
          "30s clock rollback must clamp to lastObservedNowMs and not freeze due DoT tick");
      check(buffs.actorHp(2001) == 940.0,
          "DoT damage settled at clamped timestamp, got " + buffs.actorHp(2001));
      check(buffs.activeFloors(base + 2000L).isEmpty(),
          "floor expiring at base+2000ms must be pruned without delay during 30s rollback");

      check(!packets.isEmpty(), "0x7E42 packet emitted on clamped tick");
      P12ConditionalS2cCodec.ChangeBuffDurationData wire =
          P12ConditionalS2cCodec.decodeChangeBuffDuration(packets.get(packets.size() - 1).body());
      check(wire.entries().size() == 1, "expected 1 wire entry");
      float remainingSec = wire.entries().get(0).remainingSec();
      check(remainingSec <= 3.01F && remainingSec >= 2.99F,
          "remainingSec must stay ~3.0s instead of inflating to 33.0s, got " + remainingSec);
    }
  }

  private static void verifyLongStall10sTriggersSingleTickAndRealignsPhase() {
    List<BuffTickScheduler.TickEffect> damageTicks = new ArrayList<>();
    try (BuffTickScheduler buffs = new BuffTickScheduler(200L, null, effect -> {
      if (effect.deltaHp() != 0.0) {
        damageTicks.add(effect);
      }
    })) {
      buffs.setActorHp(3001, 1000.0, 1000.0);
      BuffTickScheduler.BuffSpec dot =
          new BuffTickScheduler.BuffSpec(
              "Dot_Stall", "DOT", 1, 1, 30_000L, 500L, 15.0, 0.0, Map.of(), false, false);
      buffs.applyBuff(3001, 1, dot, 0L);

      // Simulate a 10s GC STW stall jumping straight to t = 10_200ms
      List<BuffTickScheduler.TickEffect> stallEffects = buffs.tickOnce(10_200L);
      check(stallEffects.size() == 1 && stallEffects.get(0).deltaHp() == -15.0,
          "10s forward stall must trigger exactly 1 tick (anti-multi-tick-burst)");
      check(buffs.actorHp(3001) == 985.0,
          "HP after 10s stall should only lose 1 tick (15), got " + buffs.actorHp(3001));

      // Next aligned beat after 10_200ms on a 500ms cadence is 10_500ms
      check(buffs.tickOnce(10_400L).isEmpty(),
          "no tick before next aligned beat 10_500ms");
      List<BuffTickScheduler.TickEffect> nextAligned = buffs.tickOnce(10_500L);
      check(nextAligned.size() == 1 && nextAligned.get(0).deltaHp() == -15.0,
          "next tick should fire on aligned 10_500ms beat");
      check(damageTicks.size() == 2,
          "total ticks after stall + next aligned beat should be 2, got " + damageTicks.size());
    }
  }

  private static void verifyScheduledMonotonicTickLifecycle() throws Exception {
    try (BuffTickScheduler buffs = new BuffTickScheduler(20L, null, null)) {
      buffs.setActorHp(4001, 500.0, 500.0);
      long now = System.currentTimeMillis();
      BuffTickScheduler.BuffSpec dot =
          new BuffTickScheduler.BuffSpec(
              "Dot_Live", "DOT", 1, 1, 1000L, 50L, 10.0, 0.0, Map.of(), false, false);
      buffs.applyBuff(4001, 1, dot, now);
      buffs.start();
      Thread.sleep(120L);
      buffs.stop();
      check(!buffs.isRunning(), "scheduler stops cleanly");
      check(buffs.actorHp(4001) < 500.0,
          "scheduled monotonic tick settled live DoT damage, hp=" + buffs.actorHp(4001));
    }
  }
}
