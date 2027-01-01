/* 【模块职责】压测跨线程离房、断线停机兜底、幂等退役与并发实体队列清理的零幽灵残留契约。
 * 【上游入口与下游输出】使用真实 Netty LocalChannel 双事件循环调用 Session.leaveStageRoom() 与 StageRoom.retireDeparting()。
 * 【线程模型与不变量】owner 与 kicker 分属独立事件循环；1000 轮跨线程离房后 5 类残留全部为 0，并发读写无 CME。
 * 【安全修改指南（供人类与轻量 AI 阅读）】仅验证会话与房间生命周期清理，不依赖外部数据库或私有资源。
 */

package org.jfzr.hardening;

import io.netty.bootstrap.Bootstrap;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.local.LocalAddress;
import io.netty.channel.local.LocalChannel;
import io.netty.channel.local.LocalIoHandler;
import io.netty.channel.local.LocalServerChannel;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.jfzr.protocol.ItemHash;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;
import org.jfzr.session.StageRoom;
import org.jfzr.world.stage.StageGraph;
import org.jfzr.world.stage.StageTransferHistory;
import org.jfzr.world.stage.StageWaveRuntime;

public final class L141GhostLifecycleTest {
  private static final int STRESS_ROUNDS = 1000;
  private static final Field PENDING_WAVES = resolvePendingField();
  private static final Field ENTRY_TAIL = resolveEntryTailField();

  private L141GhostLifecycleTest() {}

  private static Field resolvePendingField() {
    try {
      Field field = StageWaveRuntime.class.getDeclaredField("pending");
      field.setAccessible(true);
      return field;
    } catch (ReflectiveOperationException failure) {
      throw new ExceptionInInitializerError(failure);
    }
  }

  private static Field resolveEntryTailField() {
    try {
      Field field = StageTransferHistory.class.getDeclaredField("entryTail");
      field.setAccessible(true);
      return field;
    } catch (ReflectiveOperationException failure) {
      throw new ExceptionInInitializerError(failure);
    }
  }

  private static ScheduledFuture<?> readEntryTail(StageTransferHistory transfers) {
    try {
      return (ScheduledFuture<?>) ENTRY_TAIL.get(transfers);
    } catch (IllegalAccessException failure) {
      throw new AssertionError("无法读取 StageTransferHistory.entryTail", failure);
    }
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }

  @SuppressWarnings("unchecked")
  private static void seedPendingWave(
      StageWaveRuntime waves, StageGraph.Key key, ScheduledFuture<?> future) {
    try {
      ((Map<StageGraph.Key, ScheduledFuture<?>>) PENDING_WAVES.get(waves)).put(key, future);
    } catch (IllegalAccessException failure) {
      throw new AssertionError("无法注入待执行波次定时器", failure);
    }
  }

  private static Channel bindLocalServer(MultiThreadIoEventLoopGroup group, LocalAddress address) {
    return new ServerBootstrap()
        .group(group)
        .channel(LocalServerChannel.class)
        .childHandler(
            new ChannelInitializer<LocalChannel>() {
              @Override
              protected void initChannel(LocalChannel child) {
                child.pipeline().addLast(new ChannelInboundHandlerAdapter());
              }
            })
        .bind(address)
        .syncUninterruptibly()
        .channel();
  }

  private static Channel connectLocal(MultiThreadIoEventLoopGroup group, LocalAddress address) {
    return new Bootstrap()
        .group(group)
        .channel(LocalChannel.class)
        .handler(new ChannelInboundHandlerAdapter())
        .connect(address)
        .syncUninterruptibly()
        .channel();
  }

  private static void seedRoundState(
      Session session,
      Channel ownerCh,
      int round,
      AtomicReference<StageRoom> departingRef,
      AtomicReference<ScheduledFuture<?>> timerRef) {
    int monsterSerial = 600000 + round;
    int mentorSerial = 700000 + round;
    String npcId = "GhostMob_" + round;
    StageRoom room = session.stageRoom();
    departingRef.set(room);
    ScheduledFuture<?> future = ownerCh.eventLoop().schedule(() -> {}, 60, TimeUnit.SECONDS);
    timerRef.set(future);
    seedPendingWave(room.waves(), new StageGraph.Key(1, round), future);
    session.combatMonsterHp(monsterSerial, 420.5);
    room.waveSerials().emitted(monsterSerial);
    session.questNpc(monsterSerial, npcId);
    session.trialMentor(mentorSerial);
    session.trialSummon("Mentor_" + round, mentorSerial);
    session.lootPosition(monsterSerial, new float[] {1.0f, 2.0f, 3.0f});
    session.markLootActorSent(monsterSerial);
    session.noteQuestDeath(monsterSerial);
    session.lastServiceNpcKey("ServiceNpc_" + round);
  }

  private static final class LeakCounters {
    int waveTimers;
    int questNpcs;
    int expQueues;
    int lootQueues;
    int departingMonsterHp;
  }

  private static void runCrossThreadRound(
      Session session, Channel ownerCh, Channel kickerCh, int round, LeakCounters leaks) {
    var departingRef = new AtomicReference<StageRoom>();
    var timerRef = new AtomicReference<ScheduledFuture<?>>();
    ownerCh
        .eventLoop()
        .submit(() -> seedRoundState(session, ownerCh, round, departingRef, timerRef))
        .syncUninterruptibly();
    kickerCh
        .eventLoop()
        .submit(
            () -> {
              check(!ownerCh.eventLoop().inEventLoop(), "必须从非 owner EventLoop 触发跨线程离房");
              session.leaveStageRoom();
            })
        .syncUninterruptibly();
    ownerCh.eventLoop().submit(() -> {}).syncUninterruptibly();

    int monsterSerial = 600000 + round;
    int mentorSerial = 700000 + round;
    String npcId = "GhostMob_" + round;
    StageRoom departing = departingRef.get();
    if (!timerRef.get().isCancelled()) {
      leaks.waveTimers++;
    }
    if (session.questNpcId(monsterSerial) != null
        || session.hasQuestNpc(npcId)
        || session.visibleNpc(ItemHash.of(npcId)) != null
        || session.isTrialMentor(mentorSerial)
        || session.trialSummon("Mentor_" + round) != null
        || session.lastServiceNpcKey() != null) {
      leaks.questNpcs++;
    }
    if (!session.takeExperienceDeaths().isEmpty()) {
      leaks.expQueues++;
    }
    if (!session.takeLootDeaths().isEmpty()
        || !session.takeQuestDeaths().isEmpty()
        || session.lootPosition(monsterSerial) != null
        || session.lootActorSent(monsterSerial)) {
      leaks.lootQueues++;
    }
    if (departing.combat().monsterHp(monsterSerial) != -1.0
        || departing.waveSerials().publishedCount() != 0) {
      leaks.departingMonsterHp++;
    }
    check(session.stageRoom() != departing, "跨线程 leaveStageRoom 后未替换为新 StageRoom");
  }

  private static void crossThreadLeaveStageRoomStress1000Rounds() {
    var accepting = new MultiThreadIoEventLoopGroup(1, LocalIoHandler.newFactory());
    var ownerGroup = new MultiThreadIoEventLoopGroup(1, LocalIoHandler.newFactory());
    var kickerGroup = new MultiThreadIoEventLoopGroup(1, LocalIoHandler.newFactory());
    var address = new LocalAddress("l141-ghost-lifecycle-stress");
    Channel server = null;
    Channel ownerCh = null;
    Channel kickerCh = null;
    LeakCounters leaks = new LeakCounters();
    try {
      server = bindLocalServer(accepting, address);
      ownerCh = connectLocal(ownerGroup, address);
      kickerCh = connectLocal(kickerGroup, address);
      Session session = new Session("l141-stress", ownerCh, Stage.GAME);
      for (int round = 0; round < STRESS_ROUNDS; round++) {
        runCrossThreadRound(session, ownerCh, kickerCh, round, leaks);
      }
      verifyRetiredRoomGuards(ownerCh, kickerCh, session);
      verifyCrossThreadEntryTailCancelled(ownerCh, kickerCh, session);
    } finally {
      closeQuietly(ownerCh, kickerCh, server);
      ownerGroup.shutdownGracefully(0, 5, TimeUnit.SECONDS).syncUninterruptibly();
      kickerGroup.shutdownGracefully(0, 5, TimeUnit.SECONDS).syncUninterruptibly();
      accepting.shutdownGracefully(0, 5, TimeUnit.SECONDS).syncUninterruptibly();
    }
    check(leaks.waveTimers == 0, "leakedWaveTimers=" + leaks.waveTimers);
    check(leaks.questNpcs == 0, "leakedQuestNpcs=" + leaks.questNpcs);
    check(leaks.expQueues == 0, "leakedExpQueues=" + leaks.expQueues);
    check(leaks.lootQueues == 0, "leakedLootQueues=" + leaks.lootQueues);
    check(leaks.departingMonsterHp == 0, "leakedDepartingMonsterHp=" + leaks.departingMonsterHp);
    System.out.println(
        "L141GhostLifecycleTest stress: rounds="
            + STRESS_ROUNDS
            + " leakedWaveTimers="
            + leaks.waveTimers
            + " leakedQuestNpcs="
            + leaks.questNpcs
            + " leakedExpQueues="
            + leaks.expQueues
            + " leakedLootQueues="
            + leaks.lootQueues
            + " leakedDepartingMonsterHp="
            + leaks.departingMonsterHp);
  }

  private static void verifyRetiredRoomGuards(Channel ownerCh, Channel kickerCh, Session session) {
    var departingRef = new AtomicReference<StageRoom>();
    ownerCh
        .eventLoop()
        .submit(
            () -> {
              StageRoom room = session.stageRoom();
              departingRef.set(room);
              room.transfers().deferEntryTail(session, 60_000L, () -> {});
              ScheduledFuture<?> entryTail = readEntryTail(room.transfers());
              check(entryTail != null && !entryTail.isCancelled(), "未成功调度 StageTransferHistory.entryTail 定时器");
              session.combatMonsterHp(800001, 250.0);
              room.waveSerials().emitted(800001);
              session.leaveStageRoom();
              check(
                  entryTail.isCancelled() && readEntryTail(room.transfers()) == null,
                  "owner 线程 leaveStageRoom 未立即取消 StageTransferHistory.entryTail 定时器");
              room.retireDeparting();
              assertIllegalState(() -> room.combat().monsterHp(800001, 100.0), "owner 线程写入已退役房间血量未被拦截");
              assertIllegalState(() -> room.waveSerials().clearSector(), "owner 线程清空已退役房间序号未被拦截");
            })
        .syncUninterruptibly();
    StageRoom retiredRoom = departingRef.get();
    kickerCh
        .eventLoop()
        .submit(
            () -> {
              retiredRoom.retireDeparting();
              assertIllegalState(
                  () -> retiredRoom.combat().monsterHp(800001, 99.0), "跨线程写入已退役房间血量未被拦截");
              assertIllegalState(
                  () -> retiredRoom.waveSerials().clearSector(), "跨线程清空已退役房间序号未被拦截");
            })
        .syncUninterruptibly();
    check(retiredRoom.combat().monsterHp(800001) == -1.0, "已退役房间怪物血量未保持归零");
  }

  private static void verifyCrossThreadEntryTailCancelled(
      Channel ownerCh, Channel kickerCh, Session session) {
    var departingRef = new AtomicReference<StageRoom>();
    var entryTailRef = new AtomicReference<ScheduledFuture<?>>();
    ownerCh
        .eventLoop()
        .submit(
            () -> {
              StageRoom room = session.stageRoom();
              departingRef.set(room);
              room.transfers().deferEntryTail(session, 60_000L, () -> {});
              ScheduledFuture<?> entryTail = readEntryTail(room.transfers());
              check(entryTail != null && !entryTail.isCancelled(), "跨线程测试前未成功调度 entryTail 定时器");
              entryTailRef.set(entryTail);
            })
        .syncUninterruptibly();
    kickerCh.eventLoop().submit(session::leaveStageRoom).syncUninterruptibly();
    ownerCh.eventLoop().submit(() -> {}).syncUninterruptibly();
    StageRoom departing = departingRef.get();
    check(
        entryTailRef.get().isCancelled() && readEntryTail(departing.transfers()) == null,
        "跨线程 leaveStageRoom 未立即取消 StageTransferHistory.entryTail 定时器");
  }

  private static void assertIllegalState(Runnable action, String reason) {
    try {
      action.run();
    } catch (IllegalStateException expected) {
      return;
    }
    throw new AssertionError(reason);
  }

  private static void disconnectAndShutdownFallbackRetiresCleanly() {
    var accepting = new MultiThreadIoEventLoopGroup(1, LocalIoHandler.newFactory());
    var ownerGroup = new MultiThreadIoEventLoopGroup(1, LocalIoHandler.newFactory());
    var address = new LocalAddress("l141-ghost-shutdown-fallback");
    Channel server = null;
    Channel ownerCh = null;
    try {
      server = bindLocalServer(accepting, address);
      ownerCh = connectLocal(ownerGroup, address);
      Session session = new Session("l141-shutdown", ownerCh, Stage.GAME);
      var departingRef = new AtomicReference<StageRoom>();
      var timerRef = new AtomicReference<ScheduledFuture<?>>();
      var entryTailRef = new AtomicReference<ScheduledFuture<?>>();
      Channel finalOwnerCh = ownerCh;
      ownerCh
          .eventLoop()
          .submit(
              () -> {
                seedRoundState(session, finalOwnerCh, 9999, departingRef, timerRef);
                StageRoom room = departingRef.get();
                room.transfers().deferEntryTail(session, 60_000L, () -> {});
                ScheduledFuture<?> entryTail = readEntryTail(room.transfers());
                check(entryTail != null && !entryTail.isCancelled(), "停机兜底前未成功调度 entryTail 定时器");
                entryTailRef.set(entryTail);
              })
          .syncUninterruptibly();

      ownerCh.close().syncUninterruptibly();
      ownerGroup.shutdownGracefully(0, 5, TimeUnit.SECONDS).syncUninterruptibly();

      session.leaveStageRoom();
      StageRoom departing = departingRef.get();
      int serial = 609999;
      check(timerRef.get().isCancelled(), "EventLoop 停机兜底未取消波次定时器");
      check(
          entryTailRef.get().isCancelled() && readEntryTail(departing.transfers()) == null,
          "EventLoop 停机兜底未取消 StageTransferHistory.entryTail 定时器");
      check(departing.combat().monsterHp(serial) == -1.0, "EventLoop 停机兜底未清空离场房间怪物血量");
      check(departing.waveSerials().publishedCount() == 0, "EventLoop 停机兜底未清空离场房间波次序号");
      check(session.questNpcId(serial) == null, "EventLoop 停机兜底未清空 questNpcs");
      check(session.takeExperienceDeaths().isEmpty(), "EventLoop 停机兜底未清空 experienceDeaths");
      check(session.takeLootDeaths().isEmpty(), "EventLoop 停机兜底未清空 lootDeaths");
      check(session.takeQuestDeaths().isEmpty(), "EventLoop 停机兜底未清空 questDeaths");
    } finally {
      closeQuietly(ownerCh, null, server);
      ownerGroup.shutdownGracefully(0, 5, TimeUnit.SECONDS).syncUninterruptibly();
      accepting.shutdownGracefully(0, 5, TimeUnit.SECONDS).syncUninterruptibly();
    }
  }

  private static void concurrentQuestAndQueueAccessNoCme() throws Exception {
    Session session = new Session("l141-concurrent", null, Stage.GAME);
    int workers = 4;
    int iterations = 500;
    CountDownLatch start = new CountDownLatch(1);
    ExecutorService pool = Executors.newFixedThreadPool(workers);
    try {
      List<Future<?>> futures = new ArrayList<>();
      for (int workerId = 0; workerId < workers; workerId++) {
        int id = workerId;
        futures.add(
            pool.submit(
                () -> {
                  awaitLatch(start);
                  runConcurrentWorker(session, id, iterations);
                }));
      }
      start.countDown();
      for (Future<?> future : futures) {
        future.get(30, TimeUnit.SECONDS);
      }
    } finally {
      pool.shutdownNow();
      check(pool.awaitTermination(5, TimeUnit.SECONDS), "并发压测线程池未能按期退出");
    }
    session.leaveStageRoom();
    check(session.takeExperienceDeaths().isEmpty(), "并发压测收尾后 experienceDeaths 非空");
    check(session.takeLootDeaths().isEmpty(), "并发压测收尾后 lootDeaths 非空");
    check(session.takeQuestDeaths().isEmpty(), "并发压测收尾后 questDeaths 非空");
  }

  private static void runConcurrentWorker(Session session, int workerId, int iterations) {
    for (int i = 0; i < iterations; i++) {
      int serial = 900000 + workerId * 1000 + i;
      String npcId = "ConcurrentMob_" + (i % 16);
      session.questNpc(serial, npcId);
      session.questNpcId(serial);
      session.hasQuestNpc(npcId);
      session.visibleNpc(ItemHash.of(npcId));
      session.lootPosition(serial, new float[] {i, i + 1f, i + 2f});
      session.markLootActorSent(serial);
      session.noteQuestDeath(serial);
      session.retryExperienceDeath(serial);
      if (i % 5 == 0) {
        session.takeExperienceDeaths();
        session.takeLootDeaths();
        session.takeQuestDeaths();
      }
      if (workerId == 0 && i % 10 == 0) {
        session.leaveStageRoom();
      }
    }
  }

  private static void awaitLatch(CountDownLatch latch) {
    try {
      check(latch.await(10, TimeUnit.SECONDS), "并发压测启动门闩超时");
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new AssertionError("并发压测线程被中断", interrupted);
    }
  }

  private static void closeQuietly(Channel first, Channel second, Channel third) {
    for (Channel channel : new Channel[] {first, second, third}) {
      if (channel != null && channel.isOpen()) {
        channel.close().syncUninterruptibly();
      }
    }
  }

  public static void main(String[] args) throws Exception {
    crossThreadLeaveStageRoomStress1000Rounds();
    disconnectAndShutdownFallbackRetiresCleanly();
    concurrentQuestAndQueueAccessNoCme();
    System.out.println("L141GhostLifecycleTest: ALL CHECKS PASSED");
  }
}
