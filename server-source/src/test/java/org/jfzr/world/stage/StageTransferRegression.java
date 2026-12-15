/*
 * 【模块职责】覆盖转场尾帧的单次投递、重开、取消、变更角色和同态返回，以及清场快照的无反向锁序读。
 * 【上游入口与下游输出】StageWaveRegression 传入只读目录；EmbeddedChannel 虚拟时间推进，不使用外部连接。
 * 【线程模型与不变量】单写者在原事件循环上绑定；并发线程仅读战斗锁内所需对象，受超时和完成计数双重检查。
 * 【安全修改指南（供人类与轻量 AI 阅读）】不能用线程睡眠掩盖竞态；新增房间状态时同时验证计时回调与代次不匹配。
 */
package org.jfzr.world.stage;

import static org.jfzr.world.stage.UniversalStageRegression.require;

import io.netty.channel.embedded.EmbeddedChannel;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.session.Session;

final class StageTransferRegression {
  private static final String STAGE = "Ep01Stage01";
  private static final String AREA = "Sector03";

  private StageTransferRegression() {}

  static void run(UniversalStageCatalog catalog) {
    protocol();
    deferred();
    allLoaded();
    var channel = new EmbeddedChannel();
    try {
      var session = StageWaveRegression.session(channel, STAGE, AREA);
      var room = session.stageRoom();
      var waves = room.waves();
      require(!waves.mayTransfer(session, room.combat(), STAGE, AREA), "unbound traversal");
      waves.bind(session, catalog, 0L);
      require(waves.needsClearCheck(session), "missing front for concurrency test");
      proof(catalog, session);
      session.clearedSectors().add(STAGE + "/" + AREA);
      require(waves.mayTransfer(session, room.combat(), STAGE, AREA), "confirmed sector blocked");
      session.dungeonRunId("crossing-last-run");
      require(!waves.mayTransfer(session, room.combat(), STAGE, AREA), "stale cleared set");
      System.out.println("TRANSFER_GUARDS callbacks=7 all_loaded=8 readers=2 reads=4000 rebinds=2000");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void protocol() {
    var gate = StageRequestFixture.gate("Warp01");
    require("Warp01".equals(StagePortals.requestedGate(gate)), "valid portal rejected");
    require(StagePortals.requestedGate(StageRequestFixture.gate("")) == null, "empty gate");
    require(StagePortals.requestedGate(StageRequestFixture.gate("War\0p01")) == null, "embedded zero");
    require(StagePortals.requestedGate(StageRequestFixture.gate("x".repeat(256))) == null, "oversized gate");
    for (var fields : new byte[][] {
        {2, 0, 65, 0, 1, 0}, {2, 0, 0, (byte) 216, 0, 0}, {2, 0, 65, 0, 0, 0, 9}, {3, 0, 65, 0, 0, 0}}) {
      require(StagePortals.requestedGate(StageRequestFixture.checked(0xD753, fields)) == null, "gate layout");
    }
  }

  private static void deferred() {
    var channel = new EmbeddedChannel();
    try {
      var session = StageWaveRegression.session(channel, STAGE, AREA);
      var history = session.stageRoom().transfers();
      var sent = new AtomicInteger();
      history.deferLoadEnd(session, 35, sent::incrementAndGet);
      history.cancel();
      history.deferLoadEnd(session, 35, sent::incrementAndGet);
      history.deferLoadEnd(session, 35, sent::incrementAndGet);
      advance(channel);
      require(sent.get() == 1 && session.changeSectorLoadEndSent(), "duplicate callback");
      session.changeSectorLoadEndSent(false);
      history.deferLoadEnd(session, 35, sent::incrementAndGet);
      session.dungeonRunId("replacement");
      advance(channel);
      require(sent.get() == 1 && !session.changeSectorLoadEndSent(), "run replacement");
      history.deferLoadEnd(session, 35, sent::incrementAndGet);
      session.characterId(17);
      advance(channel);
      require(sent.get() == 1 && !session.changeSectorLoadEndSent(), "role replacement");
      require(history != session.stageRoom().transfers(), "role did not rotate room");
      history = session.stageRoom().transfers();
      session.dungeonRunId("role-17");
      history.deferLoadEnd(session, 35, sent::incrementAndGet);
      session.pendingSectorTail(new int[6]);
      session.pendingSectorName(AREA);
      session.pendingReopenGate(AREA);
      session.pendingLoadEndBody(new byte[3]);
      session.clearedSectors().add(STAGE + "/" + AREA);
      history.resetRun(session);
      advance(channel);
      require(sent.get() == 1 && session.pendingSectorTail() == null && session.pendingSectorName() == null
          && session.pendingReopenGate() == null && session.pendingLoadEndBody() == null
          && session.clearedSectors().isEmpty(), "state leaked across restart");
      history.deferLoadEnd(session, 35, sent::incrementAndGet);
      session.leaveStageRoom();
      advance(channel);
      require(sent.get() == 1 && !session.changeSectorLoadEndSent(), "stale pending tail");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void allLoaded() {
    var channel = new EmbeddedChannel();
    try {
      var session = StageWaveRegression.session(channel, STAGE, AREA);
      var history = session.stageRoom().transfers();
      var sent = new AtomicInteger();
      history.deferAllLoaded(session, 35, sent::incrementAndGet);
      history.cancel();
      history.deferAllLoaded(session, 35, sent::incrementAndGet);
      history.deferAllLoaded(session, 35, sent::incrementAndGet);
      advance(channel);
      require(sent.get() == 1, "duplicate all-loaded message");
      history.deferAllLoaded(session, 35, sent::incrementAndGet);
      session.dungeonRunId("replacement");
      advance(channel);
      history.deferAllLoaded(session, 35, sent::incrementAndGet);
      session.combatSector("Sector02");
      advance(channel);
      history.deferAllLoaded(session, 35, sent::incrementAndGet);
      history.resetRun(session);
      advance(channel);
      history.deferAllLoaded(session, 35, sent::incrementAndGet);
      session.characterId(82);
      advance(channel);
      history = session.stageRoom().transfers();
      history.deferAllLoaded(session, 35, sent::incrementAndGet);
      session.leaveStageRoom();
      advance(channel);
      require(sent.get() == 1, "old loading callback survived cancellation or room replacement");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void advance(EmbeddedChannel channel) {
    channel.advanceTimeBy(40L, TimeUnit.MILLISECONDS);
    channel.runScheduledPendingTasks();
  }

  private static void proof(UniversalStageCatalog catalog, Session session) {
    var entered = new CountDownLatch(2);
    var start = new CountDownLatch(1);
    var left = reader(session, entered, start);
    var right = reader(session, entered, start);
    try {
      require(entered.await(3, TimeUnit.SECONDS), "reader unavailable");
      start.countDown();
      for (int i = 0; i < 2000; i++) {
        session.stageRoom().waves().reset(session);
        session.stageRoom().waves().bind(session, catalog, i);
      }
      require(left.get(5, TimeUnit.SECONDS) + right.get(5, TimeUnit.SECONDS) == 4000, "stalled reader");
    } catch (Exception failure) {
      throw new AssertionError("wave front lock-order regression", failure);
    } finally {
      start.countDown();
    }
  }

  private static FutureTask<Integer> reader(Session session, CountDownLatch entered, CountDownLatch start) {
    var room = session.stageRoom();
    var result = new FutureTask<Integer>(() -> {
      entered.countDown();
      if (!start.await(5, TimeUnit.SECONDS)) {
        throw new AssertionError("delayed reader");
      }
      int reads = 0;
      while (reads < 2000) {
        synchronized (room.combat()) {
          room.waves().needsClearCheck(session);
          room.waves().blocksClear(session, Map.of());
          reads++;
        }
      }
      return reads;
    });
    Thread.ofPlatform().daemon().name("stage-clear-proof").start(result);
    return result;
  }
}
