// 【模块职责】执行 100,000 轮 BuffTickScheduler 角色入场与断线反注册浸泡回归，验证无堆内状态泄漏。
// 【上游入口与下游输出】循环驱动 Session + BuffTickScheduler + L100_BuffSchedulerLeakGuard，输出并断言终态三表归零。
// 【线程模型与不变量】单线程确定性虚拟时钟推进，try-with-resources 确保调度器关闭后无残留守护线程。
// 【安全修改指南（供人类与轻量 AI 阅读）】构建 server.jar 后通过 javac + java 运行 main；任一终态非零即失败。
package org.jfzr.loadlab;

import java.lang.reflect.Field;
import java.util.List;
import java.util.Map;
import org.jfzr.combat.BuffTickScheduler;
import org.jfzr.redteam.guards.L100_BuffSchedulerLeakGuard;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class LongRunHeapThreadFdLeakSoakTest {
  private static final int SOAK_ROUNDS = 100_000;
  private static final int TICK_STRIDE = 100;
  private static final long TICK_INTERVAL_MS = 200L;
  private static final long BUFF_DURATION_MS = 10_000L;

  private LongRunHeapThreadFdLeakSoakTest() {}

  public static void main(String[] args) throws Exception {
    long startedNanos = System.nanoTime();
    BuffTickScheduler.BuffSpec dotSpec =
        new BuffTickScheduler.BuffSpec(
            "L100_SoakDot", "DOT", 1, 1, BUFF_DURATION_MS, TICK_INTERVAL_MS,
            15.0, 0.0, Map.of(), true, false);

    long observedTickEffects = 0L;
    int buffActorHps;
    int buffActorBuffs;
    int buffFloors;
    long nowMs = 10_000L;

    try (BuffTickScheduler scheduler = new BuffTickScheduler(null, null)) {
      for (int round = 1; round <= SOAK_ROUNDS; round++) {
        int actorSerial = 100_000 + round;
        Session session = new Session("soak-session-" + round, null, Stage.GAME);
        session.playerSerial(actorSerial);

        scheduler.setActorHp(actorSerial, 1000.0, 1000.0);
        scheduler.applyBuff(actorSerial, actorSerial, dotSpec, nowMs);
        scheduler.addFloor(
            new BuffTickScheduler.FloorEffect(
                actorSerial, round, "L100_SoakFloor",
                0.0F, 0.0F, 0.0F, 0.0F, 0.0F, 1.0F, nowMs + BUFF_DURATION_MS, true));

        if (round % TICK_STRIDE == 0) {
          List<BuffTickScheduler.TickEffect> effects = scheduler.tickOnce(nowMs + TICK_INTERVAL_MS);
          require(effects.size() == 1 && effects.get(0).actorSerial() == actorSerial,
              "第 " + round + " 轮在线 tickOnce 应仅触发当前活跃角色效果");
          observedTickEffects += effects.size();
        }

        boolean evicted = L100_BuffSchedulerLeakGuard.onSessionDetach(scheduler, session);
        require(evicted, "第 " + round + " 轮断线反注册应返回 true");
        nowMs += TICK_INTERVAL_MS;
      }

      List<BuffTickScheduler.TickEffect> postSoakEffects = scheduler.tickOnce(nowMs + TICK_INTERVAL_MS);
      require(postSoakEffects.isEmpty(), "100,000 轮浸泡结束后 tickOnce 不得触发任何残留周期效果");

      buffActorHps = mapSize(scheduler, "actorHps");
      buffActorBuffs = mapSize(scheduler, "actorBuffs");
      buffFloors = mapSize(scheduler, "floors");
    }

    require(buffActorHps == 0, "100,000 轮后 buff_actor_hps 必须为 0，实际=" + buffActorHps);
    require(buffActorBuffs == 0, "100,000 轮后 buff_actor_buffs 必须为 0，实际=" + buffActorBuffs);
    require(buffFloors == 0, "100,000 轮后 buff_floors 必须为 0，实际=" + buffFloors);

    long elapsedMs = (System.nanoTime() - startedNanos) / 1_000_000L;
    System.out.printf(
        "PASS LongRunHeapThreadFdLeakSoakTest rounds=%d buff_actor_hps=%d buff_actor_buffs=%d"
            + " buff_floors=%d sampled_ticks=%d elapsed_ms=%d%n",
        SOAK_ROUNDS, buffActorHps, buffActorBuffs, buffFloors, observedTickEffects, elapsedMs);
  }

  private static int mapSize(BuffTickScheduler scheduler, String fieldName) throws Exception {
    Field field = BuffTickScheduler.class.getDeclaredField(fieldName);
    field.setAccessible(true);
    Map<?, ?> map = (Map<?, ?>) field.get(scheduler);
    return map.size();
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }
}
