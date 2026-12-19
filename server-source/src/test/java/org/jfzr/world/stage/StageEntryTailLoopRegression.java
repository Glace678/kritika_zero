/*
 * 【模块职责】验证真正的 Netty LocalChannel 只向仍有效的房间执行一次延迟进图回调。
 * 【上游入口与下游输出】调用 GameHandler 使用的 StageTransferHistory 定时入口；记录发送回调，不冒充整服帧。
 * 【线程模型与不变量】实时事件循环拥有定时与正常状态切换；测试线程只等待显式回执。
 * 【安全修改指南】仅本机 LocalChannel，无网络、玩家资料或 SQLite；不得改判定来迎合夹具。
 */
package org.jfzr.world.stage;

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
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class StageEntryTailLoopRegression {
  private static final long WAIT_MILLIS = 30;

  public static void main(String[] args) throws Exception {
    var group = new MultiThreadIoEventLoopGroup(1, LocalIoHandler.newFactory());
    try {
      var startup = new ChannelInitializer<LocalChannel>() {
        @Override
        protected void initChannel(LocalChannel child) {
          child.pipeline().addLast(new ChannelInboundHandlerAdapter());
        }
      };
      var binding = new ServerBootstrap().group(group).channel(LocalServerChannel.class)
          .childHandler(startup).bind(LocalAddress.ANY);
      binding.get(3, TimeUnit.SECONDS);
      var server = binding.channel();
      for (var scenario : Scenario.values()) {
        var connection = new Bootstrap().group(group).channel(LocalChannel.class)
            .handler(new ChannelInboundHandlerAdapter()).connect(server.localAddress());
        connection.get(3, TimeUnit.SECONDS);
        var client = connection.channel();
        try {
          run(client, scenario);
        } finally {
          client.close().sync();
        }
      }

      server.close().sync();
      System.out.println(
          "ENTRY_TAIL valid=2 invalidated=6 channel=netty-local callbackKinds=3 scheduled_wire=false");
    } finally {
      group.shutdownGracefully(0, 4, TimeUnit.SECONDS).sync();
    }
  }

  private enum Scenario {
    UNCHANGED, ORDINARY_DUPLICATE, RECHALLENGE, REPLACED_ROOM, ROLE_SELECTION, SECTOR_ROUND_TRIP,
    SAME_NAMED_DESTINATION, DISCONNECT
  }

  private static void run(Channel client, Scenario scenario) throws Exception {
    var loop = client.eventLoop();
    var session = new Session("local-entry-tail", client, Stage.GAME);
    var sentTail = new AtomicInteger();
    var sentLoaded = new AtomicInteger();
    var sentEnd = new AtomicInteger();
    loop.submit(() -> {
      session.characterId(141);
      session.playerSerial(1841);
      session.currentStage("PresetStage");
      session.combatSector("Sector01");
      session.dungeonRunId("run-A");
      session.dungeonDifficulty(1);
      var history = session.stageRoom().transfers();
      history.deferEntryTail(session, WAIT_MILLIS, () -> {
        if (!loop.inEventLoop()) {
          throw new AssertionError("ran on wrong executor");
        }
        sentTail.incrementAndGet();
      });
      history.deferAllLoaded(session, WAIT_MILLIS, sentLoaded::incrementAndGet);
      history.deferLoadEnd(session, WAIT_MILLIS, sentEnd::incrementAndGet);
      mutate(session, history, scenario);
    }).get(3, TimeUnit.SECONDS);
    loop.schedule(() -> {}, 2 * WAIT_MILLIS, TimeUnit.MILLISECONDS).get(3, TimeUnit.SECONDS);
    int expected = scenario == Scenario.UNCHANGED || scenario == Scenario.ORDINARY_DUPLICATE ? 1 : 0;
    var actual = java.util.List.of(sentTail.get(), sentLoaded.get(), sentEnd.get());
    if (!actual.equals(java.util.List.of(expected, expected, expected))) {
      throw new AssertionError(scenario + " expected per-callback count=" + expected + ", actual=" + actual);
    }
  }

  private static void mutate(Session session, StageTransferHistory history, Scenario scenario) {
    switch (scenario) {
      case UNCHANGED -> {}
      case ORDINARY_DUPLICATE -> session.stageRoom().combat().setCurrentSector(session, "Sector01");
      case SAME_NAMED_DESTINATION ->
          session.stageRoom().combat().enterSectorAfterGate(session, "Sector01");
      case RECHALLENGE -> session.dungeonRunId("run-B");
      case REPLACED_ROOM -> session.leaveStageRoom();
      case ROLE_SELECTION -> session.characterId(142);
      case SECTOR_ROUND_TRIP -> {
        history.cancel();
        session.combatSector("Sector02");
        session.combatSector("Sector01");
      }
      case DISCONNECT -> session.channel().close();
    }
  }
}
