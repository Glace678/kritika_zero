// 【模块职责】验证 L100_BuffSchedulerLeakGuard 断线反注册胶囊的清理完备性、隔离性与边界防护。
// 【上游入口与下游输出】直接构造 BuffTickScheduler 与 Session，校验 applyBuff/setActorHp/addFloor 经 onSessionDetach 后归零。
// 【线程模型与不变量】单线程确定性时钟驱动，使用 try-with-resources 关闭调度器，不启动后台线程或依赖外部数据库。
// 【安全修改指南（供人类与轻量 AI 阅读）】使用 javac + java 直接执行 main；断言失败抛出 AssertionError。
package org.jfzr.redteam.guards;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.jfzr.combat.BuffTickScheduler;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class L100_BuffSchedulerLeakGuardTest {
  private L100_BuffSchedulerLeakGuardTest() {}

  public static void main(String[] args) throws Exception {
    verifySessionDetachClearsStateAndStopsTicks();
    verifyIsolationForRemainingOnlineActor();
    verifyNullAndNonPositiveGuards();
    System.out.println("PASS L100_BuffSchedulerLeakGuardTest: 所有胶囊单测断言通过");
  }

  private static void verifySessionDetachClearsStateAndStopsTicks() throws Exception {
    List<Packet> packets = new ArrayList<>();
    List<BuffTickScheduler.TickEffect> hpEvents = new ArrayList<>();
    try (BuffTickScheduler scheduler = new BuffTickScheduler(50L, packets::add, hpEvents::add)) {
      Session session = new Session("l100-detach-session", null, Stage.GAME);
      int actorSerial = 41001;
      session.playerSerial(actorSerial);

      long nowMs = 1_000L;
      scheduler.setActorHp(actorSerial, 1000.0, 1000.0);
      scheduler.applyBuff(actorSerial, actorSerial, dotBuffSpec("L100_Burn"), nowMs);
      scheduler.addFloor(floorEffect(actorSerial, 1, nowMs + 10_000L));

      List<BuffTickScheduler.TickEffect> beforeDetach = scheduler.tickOnce(nowMs + 200L);
      require(beforeDetach.size() == 1, "断线前应触发 1 次周期 DoT 效果");
      require(scheduler.actorHp(actorSerial) < 1000.0, "断线前周期 DoT 应扣减角色 HP");
      require(mapSize(scheduler, "actorBuffs") == 1, "断线前 actorBuffs 应为 1");
      require(mapSize(scheduler, "actorHps") == 1, "断线前 actorHps 应为 1");
      require(mapSize(scheduler, "floors") == 1, "断线前 floors 应为 1");

      packets.clear();
      hpEvents.clear();

      boolean evicted = L100_BuffSchedulerLeakGuard.onSessionDetach(scheduler, session);
      require(evicted, "有效会话断线时 onSessionDetach 应返回 true");
      require(mapSize(scheduler, "actorBuffs") == 0, "断线后 actorBuffs 必须严格归零");
      require(mapSize(scheduler, "actorHps") == 0, "断线后 actorHps 必须严格归零");
      require(mapSize(scheduler, "floors") == 0, "断线后 floors 必须严格归零");
      require(scheduler.actorHp(actorSerial) == -1.0, "断线后 actorHp 应返回未注册哨兵值 -1.0");
      require(scheduler.activeBuffs(actorSerial, nowMs + 400L).isEmpty(), "断线后 activeBuffs 应为空");

      List<BuffTickScheduler.TickEffect> afterDetach = scheduler.tickOnce(nowMs + 400L);
      require(afterDetach.isEmpty(), "断线后 tickOnce 不得再触发已断线玩家的周期效果");
      require(hpEvents.isEmpty(), "断线后 hpDeltaListener 不得再收到周期回调");
      require(packets.isEmpty(), "断线后 packetEmitter 不得再向已断线玩家发包");

      boolean evictedAgain = L100_BuffSchedulerLeakGuard.onSessionDetach(scheduler, session);
      require(evictedAgain, "重复调用 onSessionDetach 应保持幂等不抛异常");
      require(mapSize(scheduler, "actorBuffs") == 0 && mapSize(scheduler, "actorHps") == 0,
          "重复清理后内部表仍应严格归零");
    }
  }

  private static void verifyIsolationForRemainingOnlineActor() throws Exception {
    try (BuffTickScheduler scheduler = new BuffTickScheduler(null, null)) {
      Session leaving = new Session("l100-leaving", null, Stage.GAME);
      leaving.playerSerial(42001);
      int stayingSerial = 42002;
      long nowMs = 5_000L;

      scheduler.setActorHp(42001, 500.0, 500.0);
      scheduler.applyBuff(42001, 42001, dotBuffSpec("L100_LeaveDot"), nowMs);
      scheduler.setActorHp(stayingSerial, 800.0, 800.0);
      scheduler.applyBuff(stayingSerial, stayingSerial, dotBuffSpec("L100_StayDot"), nowMs);

      L100_BuffSchedulerLeakGuard.onSessionDetach(scheduler, leaving);

      require(mapSize(scheduler, "actorBuffs") == 1, "仅应保留仍在场玩家的 actorBuffs");
      require(mapSize(scheduler, "actorHps") == 1, "仅应保留仍在场玩家的 actorHps");
      List<BuffTickScheduler.TickEffect> ticks = scheduler.tickOnce(nowMs + 200L);
      require(ticks.size() == 1 && ticks.get(0).actorSerial() == stayingSerial,
          "后续 tickOnce 应仅触发在线玩家的周期效果");
    }
  }

  private static void verifyNullAndNonPositiveGuards() throws Exception {
    try (BuffTickScheduler scheduler = new BuffTickScheduler(null, null)) {
      scheduler.setActorHp(43001, 300.0, 300.0);

      Session zeroSerialSession = new Session("l100-zero", null, Stage.GAME);
      zeroSerialSession.playerSerial(0);
      Session negativeSerialSession = new Session("l100-neg", null, Stage.GAME);
      negativeSerialSession.playerSerial(-7);

      require(!L100_BuffSchedulerLeakGuard.evictActor(null, 43001), "null scheduler 应返回 false");
      require(!L100_BuffSchedulerLeakGuard.evictActor(scheduler, 0), "actorSerial=0 应返回 false");
      require(!L100_BuffSchedulerLeakGuard.evictActor(scheduler, -1), "负数 actorSerial 应返回 false");
      require(!L100_BuffSchedulerLeakGuard.onSessionDetach(null, zeroSerialSession),
          "null scheduler 传入 onSessionDetach 应返回 false");
      require(!L100_BuffSchedulerLeakGuard.onSessionDetach(scheduler, null),
          "null session 传入 onSessionDetach 应返回 false");
      require(!L100_BuffSchedulerLeakGuard.onSessionDetach(scheduler, zeroSerialSession),
          "playerSerial=0 的会话应返回 false");
      require(!L100_BuffSchedulerLeakGuard.onSessionDetach(scheduler, negativeSerialSession),
          "负数 playerSerial 的会话应返回 false");
      require(mapSize(scheduler, "actorHps") == 1, "无效参数不得误删既有在线角色状态");
    }
  }

  private static BuffTickScheduler.BuffSpec dotBuffSpec(String buffId) {
    return new BuffTickScheduler.BuffSpec(
        buffId, "DOT", 1, 3, 5_000L, 200L, 25.0, 0.0, Map.of("AttackPower", 10.0), true, false);
  }

  private static BuffTickScheduler.FloorEffect floorEffect(int ownerSerial, int floorSerial, long endTimeMs) {
    return new BuffTickScheduler.FloorEffect(
        ownerSerial, floorSerial, "L100_Floor", 1.0F, 0.0F, 2.0F, 0.0F, 0.0F, 1.0F, endTimeMs, true);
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
