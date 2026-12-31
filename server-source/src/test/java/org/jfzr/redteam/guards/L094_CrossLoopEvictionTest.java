/* 【模块职责】以真实双 NioEventLoopGroup 实弹验证 L094 跨线程顶号波次泄漏基线与防线胶囊回收效果。
 * 【上游入口与下游输出】直接挂载真实 NioSocketChannel、Session、StageRoom 与 StageWaveRuntime 执行端到端断言。
 * 【线程模型与不变量】旧连接与新连接运行在独立 NioEventLoopGroup；100 轮双向并发顶号 0 死锁、0 并发修改异常、0 波次残留。
 * 【安全修改指南（供人类与轻量 AI 阅读）】仅使用本地回环临时端口，不写数据库或存档，结束后释放全部 EventLoopGroup。
 */

package org.jfzr.redteam.guards;

import io.netty.bootstrap.Bootstrap;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.EventLoop;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.channel.socket.nio.NioSocketChannel;
import java.lang.reflect.Field;
import java.net.InetSocketAddress;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.jfzr.redteam.guards.L094_CrossLoopEvictionGuard.DispatchMode;
import org.jfzr.redteam.guards.L094_CrossLoopEvictionGuard.EvictionOutcome;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;
import org.jfzr.session.StageRoom;
import org.jfzr.world.stage.StageGraph;
import org.jfzr.world.stage.StageWaveRuntime;

@SuppressWarnings("deprecation")
public final class L094_CrossLoopEvictionTest {
  private static int checks;

  private L094_CrossLoopEvictionTest() {}

  public static void main(String[] args) throws Exception {
    NioEventLoopGroup serverGroup = new NioEventLoopGroup(1);
    NioEventLoopGroup groupA = new NioEventLoopGroup(1);
    NioEventLoopGroup groupB = new NioEventLoopGroup(1);
    Channel serverChannel = null;
    try {
      serverChannel = startLoopbackServer(serverGroup);
      InetSocketAddress address = (InetSocketAddress) serverChannel.localAddress();
      testBaselineCrossLoopStageRoomLeak(groupA, groupB, address);
      testGuardedCrossLoopEvictionCancelsPendingWave(groupA, groupB, address);
      testSameLoopDirectExecution(groupA, address);
      testIdempotencyAndReentrancyProtection(groupA, groupB, address);
      testTerminatedAndNullLoopSafeDegradation();
      testHundredRoundConcurrentBidirectionalStress(groupA, groupB, address);
      System.out.println("PASS L094_CrossLoopEvictionTest checks=" + checks);
    } finally {
      if (serverChannel != null) {
        serverChannel.close().syncUninterruptibly();
      }
      groupA.shutdownGracefully(0, 2, TimeUnit.SECONDS).syncUninterruptibly();
      groupB.shutdownGracefully(0, 2, TimeUnit.SECONDS).syncUninterruptibly();
      serverGroup.shutdownGracefully(0, 2, TimeUnit.SECONDS).syncUninterruptibly();
    }
  }

  private static void testBaselineCrossLoopStageRoomLeak(
      NioEventLoopGroup oldGroup, NioEventLoopGroup newGroup, InetSocketAddress address)
      throws Exception {
    Channel oldChannel = connectClient(oldGroup, address);
    Channel newChannel = connectClient(newGroup, address);
    ScheduledFuture<?> leakedFuture = null;
    try {
      Session oldSession = new Session("l094-baseline-old", oldChannel, Stage.GAME);
      StageRoom oldRoom = oldSession.stageRoom();
      leakedFuture = seedPendingWaveFuture(oldRoom, oldChannel.eventLoop(), 1, 1);

      check(pendingWaveCount(oldRoom) == 1, "基线初始挂起波次应为 1");
      check(!leakedFuture.isCancelled(), "基线初始波次 Future 不应提前取消");

      // 模拟存量 GameHandler 在新连接 EventLoop 直接调用旧 Session 的 leaveStageRoom
      newChannel.eventLoop().submit(() -> {
        check(!oldChannel.eventLoop().inEventLoop(), "必须处于跨 EventLoop 线程");
        oldSession.leaveStageRoom();
      }).get(5, TimeUnit.SECONDS);

      int pendingFuturesRemainingOnOldRoom = pendingWaveCount(oldRoom);
      boolean oldFutureCancelled = leakedFuture.isCancelled();
      check(oldSession.stageRoom() != oldRoom, "存量 leaveStageRoom 已替换房间引用");
      check(
          pendingFuturesRemainingOnOldRoom == 1,
          "存量基线应复现泄漏: pendingFuturesRemainingOnOldRoom=" + pendingFuturesRemainingOnOldRoom);
      check(!oldFutureCancelled, "存量基线应复现未取消 Future: oldFutureCancelled=" + oldFutureCancelled);
      System.out.println(
          "[Baseline] crossLoopStageRoomLeak reproduced: pendingFuturesRemainingOnOldRoom="
              + pendingFuturesRemainingOnOldRoom
              + ", oldFutureCancelled="
              + oldFutureCancelled);
    } finally {
      if (leakedFuture != null) {
        leakedFuture.cancel(false);
      }
      oldChannel.close().syncUninterruptibly();
      newChannel.close().syncUninterruptibly();
    }
  }

  private static void testGuardedCrossLoopEvictionCancelsPendingWave(
      NioEventLoopGroup oldGroup, NioEventLoopGroup newGroup, InetSocketAddress address)
      throws Exception {
    Channel oldChannel = connectClient(oldGroup, address);
    Channel newChannel = connectClient(newGroup, address);
    try {
      Session oldSession = new Session("l094-guarded-old", oldChannel, Stage.GAME);
      StageRoom oldRoom = oldSession.stageRoom();
      ScheduledFuture<?> waveFuture = seedPendingWaveFuture(oldRoom, oldChannel.eventLoop(), 2, 1);

      AtomicInteger order = new AtomicInteger(0);
      AtomicInteger cleanupOrder = new AtomicInteger(-1);
      AtomicInteger afterOrder = new AtomicInteger(-1);
      AtomicBoolean ranOnOwnerLoop = new AtomicBoolean(false);

      CompletableFuture<EvictionOutcome> outcomeFuture =
          newChannel
              .eventLoop()
              .submit(
                  () -> {
                    check(!oldChannel.eventLoop().inEventLoop(), "调用方应位于新连接 EventLoop");
                    return L094_CrossLoopEvictionGuard.evictOnOwnerLoop(
                        oldChannel.eventLoop(),
                        () -> {
                          ranOnOwnerLoop.set(oldChannel.eventLoop().inEventLoop());
                          oldSession.leaveStageRoom();
                          cleanupOrder.set(order.incrementAndGet());
                        },
                        () -> afterOrder.set(order.incrementAndGet()));
                  })
              .get(5, TimeUnit.SECONDS);

      EvictionOutcome outcome = outcomeFuture.get(5, TimeUnit.SECONDS);
      int pendingFuturesRemainingOnOldRoom = pendingWaveCount(oldRoom);
      boolean oldFutureCancelled = waveFuture.isCancelled();

      check(outcome.mode() == DispatchMode.CROSS_LOOP_DISPATCHED, "应走跨 EventLoop 异步投递路径");
      check(outcome.cleanupExecuted() && outcome.afterEvictedExecuted(), "清理与后置回调均应执行");
      check(outcome.failure() == null, "清理过程不应产生异常");
      check(ranOnOwnerLoop.get(), "清理动作必须在旧连接归属 EventLoop 线程执行");
      check(cleanupOrder.get() == 1 && afterOrder.get() == 2, "afterEvicted 必须在清理完成后触发");
      check(
          pendingFuturesRemainingOnOldRoom == 0,
          "胶囊保护后旧房间残留波次应为 0，实际=" + pendingFuturesRemainingOnOldRoom);
      check(oldFutureCancelled, "胶囊保护后旧波次 Future 必须 100% 取消");
      System.out.println(
          "[Guarded] crossLoopStageRoomLeak fixed: pendingFuturesRemainingOnOldRoom="
              + pendingFuturesRemainingOnOldRoom
              + ", oldFutureCancelled="
              + oldFutureCancelled);
    } finally {
      oldChannel.close().syncUninterruptibly();
      newChannel.close().syncUninterruptibly();
    }
  }

  private static void testSameLoopDirectExecution(
      NioEventLoopGroup ownerGroup, InetSocketAddress address) throws Exception {
    Channel channel = connectClient(ownerGroup, address);
    try {
      Session session = new Session("l094-same-loop", channel, Stage.GAME);
      StageRoom oldRoom = session.stageRoom();
      ScheduledFuture<?> waveFuture = seedPendingWaveFuture(oldRoom, channel.eventLoop(), 3, 1);

      EvictionOutcome outcome =
          channel
              .eventLoop()
              .submit(
                  () -> {
                    CompletableFuture<EvictionOutcome> future =
                        L094_CrossLoopEvictionGuard.evictOnOwnerLoop(
                            channel.eventLoop(), session::leaveStageRoom, () -> {});
                    check(future.isDone(), "同线程直调应在返回前同步完成");
                    return future.join();
                  })
              .get(5, TimeUnit.SECONDS);

      check(outcome.mode() == DispatchMode.SAME_LOOP_DIRECT, "同线程调用应走 SAME_LOOP_DIRECT");
      check(pendingWaveCount(oldRoom) == 0, "同线程清理后残留波次应为 0");
      check(waveFuture.isCancelled(), "同线程清理后波次 Future 应被取消");
    } finally {
      channel.close().syncUninterruptibly();
    }
  }

  private static void testIdempotencyAndReentrancyProtection(
      NioEventLoopGroup oldGroup, NioEventLoopGroup newGroup, InetSocketAddress address)
      throws Exception {
    Channel oldChannel = connectClient(oldGroup, address);
    Channel newChannel = connectClient(newGroup, address);
    try {
      Session oldSession = new Session("l094-idempotent", oldChannel, Stage.GAME);
      AtomicInteger cleanupCount = new AtomicInteger(0);
      AtomicInteger afterCount = new AtomicInteger(0);
      AtomicReference<DispatchMode> reentrantMode = new AtomicReference<>();
      L094_CrossLoopEvictionGuard guard = new L094_CrossLoopEvictionGuard();

      CompletableFuture<EvictionOutcome> first =
          newChannel
              .eventLoop()
              .submit(
                  () ->
                      guard.evict(
                          oldChannel.eventLoop(),
                          () -> {
                            cleanupCount.incrementAndGet();
                            EvictionOutcome nested =
                                guard
                                    .evict(oldChannel.eventLoop(), cleanupCount::incrementAndGet, afterCount::incrementAndGet)
                                    .join();
                            reentrantMode.set(nested.mode());
                          },
                          afterCount::incrementAndGet))
              .get(5, TimeUnit.SECONDS);

      EvictionOutcome second =
          guard
              .evict(oldChannel.eventLoop(), cleanupCount::incrementAndGet, afterCount::incrementAndGet)
              .get(5, TimeUnit.SECONDS);
      EvictionOutcome firstOutcome = first.get(5, TimeUnit.SECONDS);

      check(firstOutcome.mode() == DispatchMode.CROSS_LOOP_DISPATCHED, "首次驱逐应跨线程投递");
      check(reentrantMode.get() == DispatchMode.SKIPPED_DUPLICATE, "重入调用应被幂等短路");
      check(second.mode() == DispatchMode.SKIPPED_DUPLICATE, "重复调用应被幂等短路");
      check(cleanupCount.get() == 1 && afterCount.get() == 1, "清理与回调仅可执行 1 次");

      AtomicInteger sessionCleanup = new AtomicInteger(0);
      EvictionOutcome sessionFirst =
          L094_CrossLoopEvictionGuard.evictSessionOnOwnerLoop(
                  oldSession, sessionCleanup::incrementAndGet, () -> {})
              .get(5, TimeUnit.SECONDS);
      EvictionOutcome sessionSecond =
          L094_CrossLoopEvictionGuard.evictSessionOnOwnerLoop(
                  oldSession, sessionCleanup::incrementAndGet, () -> {})
              .get(5, TimeUnit.SECONDS);
      check(sessionFirst.cleanupExecuted(), "会话级首次清理应执行");
      check(sessionSecond.mode() == DispatchMode.SKIPPED_DUPLICATE, "会话级二次清理应短路");
      check(sessionCleanup.get() == 1, "会话级清理仅执行 1 次");
    } finally {
      oldChannel.close().syncUninterruptibly();
      newChannel.close().syncUninterruptibly();
    }
  }

  private static void testTerminatedAndNullLoopSafeDegradation() throws Exception {
    NioEventLoopGroup dyingGroup = new NioEventLoopGroup(1);
    EventLoop terminatedLoop = dyingGroup.next();
    dyingGroup.shutdownGracefully(0, 1, TimeUnit.SECONDS).syncUninterruptibly();

    AtomicInteger degradedCleanup = new AtomicInteger(0);
    AtomicInteger degradedAfter = new AtomicInteger(0);
    EvictionOutcome terminatedOutcome =
        L094_CrossLoopEvictionGuard.evictOnOwnerLoop(
                terminatedLoop, degradedCleanup::incrementAndGet, degradedAfter::incrementAndGet)
            .get(5, TimeUnit.SECONDS);

    check(terminatedOutcome.mode() == DispatchMode.DEGRADED_FALLBACK, "已终止 EventLoop 应走安全降级");
    check(degradedCleanup.get() == 1 && degradedAfter.get() == 1, "已终止降级清理与回调须各执行 1 次");

    AtomicInteger nullCleanup = new AtomicInteger(0);
    AtomicInteger nullAfter = new AtomicInteger(0);
    EvictionOutcome nullOutcome =
        L094_CrossLoopEvictionGuard.evictOnOwnerLoop(
                null, nullCleanup::incrementAndGet, nullAfter::incrementAndGet)
            .get(5, TimeUnit.SECONDS);

    check(nullOutcome.mode() == DispatchMode.DEGRADED_FALLBACK, "null EventLoop 应走安全降级");
    check(nullCleanup.get() == 1 && nullAfter.get() == 1, "null 降级清理与回调须各执行 1 次");
  }

  private static void testHundredRoundConcurrentBidirectionalStress(
      NioEventLoopGroup groupA, NioEventLoopGroup groupB, InetSocketAddress address)
      throws Exception {
    Channel channelA = connectClient(groupA, address);
    Channel channelB = connectClient(groupB, address);
    AtomicInteger cancelledCount = new AtomicInteger(0);
    AtomicReference<Throwable> unexpectedError = new AtomicReference<>();
    try {
      for (int round = 0; round < 100; round++) {
        runBidirectionalStressRound(channelA, channelB, round, cancelledCount, unexpectedError);
      }
      check(unexpectedError.get() == null, "100 轮并发顶号不应出现任何异常: " + unexpectedError.get());
      check(cancelledCount.get() == 200, "100 轮双向顶号共 200 个波次 Future 应 100% 取消，实际=" + cancelledCount.get());
      System.out.println("[Stress] 100 rounds dual-NioEventLoopGroup bidirectional eviction: 0 CME, 0 deadlock, 200/200 futures cancelled");
    } finally {
      channelA.close().syncUninterruptibly();
      channelB.close().syncUninterruptibly();
    }
  }

  private static void runBidirectionalStressRound(
      Channel channelA,
      Channel channelB,
      int round,
      AtomicInteger cancelledCount,
      AtomicReference<Throwable> unexpectedError)
      throws Exception {
    Session sessionA = new Session("stress-A-" + round, channelA, Stage.GAME);
    Session sessionB = new Session("stress-B-" + round, channelB, Stage.GAME);
    StageRoom roomA = sessionA.stageRoom();
    StageRoom roomB = sessionB.stageRoom();
    ScheduledFuture<?> futureA = seedPendingWaveFuture(roomA, channelA.eventLoop(), round, 1);
    ScheduledFuture<?> futureB = seedPendingWaveFuture(roomB, channelB.eventLoop(), round, 2);

    CountDownLatch startGate = new CountDownLatch(2);
    CountDownLatch bothDone = new CountDownLatch(2);
    L094_CrossLoopEvictionGuard guardA = new L094_CrossLoopEvictionGuard();
    L094_CrossLoopEvictionGuard guardB = new L094_CrossLoopEvictionGuard();

    channelA.eventLoop().execute(() -> {
      sessionA.questNpc(1000 + round, "StressNpcA");
      startGate.countDown();
      guardB.evict(
          channelB.eventLoop(),
          () -> {
            sessionB.resetQuestActors();
            sessionB.leaveStageRoom();
          },
          channelA.eventLoop(),
          () -> {
            checkOnCallback(channelA.eventLoop().inEventLoop(), unexpectedError, "B->A 回调应回到 A 线程");
            bothDone.countDown();
          });
    });

    channelB.eventLoop().execute(() -> {
      sessionB.questNpc(2000 + round, "StressNpcB");
      startGate.countDown();
      guardA.evict(
          channelA.eventLoop(),
          () -> {
            sessionA.resetQuestActors();
            sessionA.leaveStageRoom();
          },
          channelB.eventLoop(),
          () -> {
            checkOnCallback(channelB.eventLoop().inEventLoop(), unexpectedError, "A->B 回调应回到 B 线程");
            bothDone.countDown();
          });
    });

    check(startGate.await(5, TimeUnit.SECONDS), "第 " + round + " 轮双线程启动超时");
    check(bothDone.await(5, TimeUnit.SECONDS), "第 " + round + " 轮双向顶号疑似死锁超时");
    check(pendingWaveCount(roomA) == 0 && pendingWaveCount(roomB) == 0, "第 " + round + " 轮旧房间残留波次应为 0");
    if (futureA.isCancelled()) {
      cancelledCount.incrementAndGet();
    }
    if (futureB.isCancelled()) {
      cancelledCount.incrementAndGet();
    }
  }

  private static void checkOnCallback(
      boolean condition, AtomicReference<Throwable> errorSlot, String message) {
    if (!condition) {
      errorSlot.compareAndSet(null, new AssertionError(message));
    }
  }

  private static Channel startLoopbackServer(NioEventLoopGroup serverGroup) {
    return new ServerBootstrap()
        .group(serverGroup)
        .channel(NioServerSocketChannel.class)
        .childHandler(
            new ChannelInitializer<SocketChannel>() {
              @Override
              protected void initChannel(SocketChannel ch) {
                ch.pipeline().addLast(new ChannelInboundHandlerAdapter());
              }
            })
        .bind("127.0.0.1", 0)
        .syncUninterruptibly()
        .channel();
  }

  private static Channel connectClient(NioEventLoopGroup group, InetSocketAddress address) {
    return new Bootstrap()
        .group(group)
        .channel(NioSocketChannel.class)
        .handler(new ChannelInboundHandlerAdapter())
        .connect(address)
        .syncUninterruptibly()
        .channel();
  }

  @SuppressWarnings("unchecked")
  private static ScheduledFuture<?> seedPendingWaveFuture(
      StageRoom room, EventLoop ownerLoop, int groupIndex, int infoIndex) throws Exception {
    return ownerLoop
        .submit(
            () -> {
              ScheduledFuture<?> future = ownerLoop.schedule(() -> {}, 60, TimeUnit.SECONDS);
              try {
                Map<StageGraph.Key, ScheduledFuture<?>> pending = pendingMap(room.waves());
                pending.put(new StageGraph.Key(groupIndex, infoIndex), future);
              } catch (Exception reflectionFailure) {
                future.cancel(false);
                throw new IllegalStateException("注入挂起波次失败", reflectionFailure);
              }
              return future;
            })
        .get(5, TimeUnit.SECONDS);
  }

  private static int pendingWaveCount(StageRoom room) throws Exception {
    return pendingMap(room.waves()).size();
  }

  @SuppressWarnings("unchecked")
  private static Map<StageGraph.Key, ScheduledFuture<?>> pendingMap(StageWaveRuntime waves)
      throws Exception {
    Field pendingField = StageWaveRuntime.class.getDeclaredField("pending");
    pendingField.setAccessible(true);
    return (Map<StageGraph.Key, ScheduledFuture<?>>) pendingField.get(waves);
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
    checks++;
  }
}
