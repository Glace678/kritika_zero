/*
 * 【模块职责】验证正常换扇区不释放上个扇区已排队的韧性状态。
 * 【上游入口与下游输出】EmbeddedChannel 驱动生产扇区入口和反馈调度，不开 TCP。
 * 【线程模型与不变量】单个事件循环，固定推进时钟，无运行时定时竞争。
 * 【安全修改指南（供人类与轻量 AI 阅读）】只使用隔离目录和静态规则，禁止使用玩家库。
 */
package org.jfzr.combat;

import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.file.Path;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.balance.SingleplayerBalanceProfile;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class SectorFeedbackRegression {
  private SectorFeedbackRegression() {}

  public static void main(String[] args) {
    var channel = new EmbeddedChannel();
    try {
      var session = new Session("private-sector-feedback", channel, Stage.GAME);
      session.combatSector("Sector01");
      var combat = session.stageRoom().combat();
      var engine = combat.toughness();
      var properties = new Properties();
      properties.setProperty("singleplayer.rebalance.p6.feedback.enabled", "true");
      var profile = SingleplayerBalanceProfile.fromProperties(
          properties, SingleplayerBalanceProfile.DEFAULT_PHASE4);
      String isolated = Path.of(args[1]).resolve("isolated-gauge.db").toString();
      try (var db = new Database(isolated, SoloBalance.from(properties))) {
        engine.configure(db, Path.of(args[0]), "NORMAL", profile);
        exercise(session, channel, engine);
      }
    } finally {
      channel.finishAndReleaseAll();
    }
    System.out.println("sector_feedback: no stale frames; next generation published");
  }

  private static void exercise(Session session, EmbeddedChannel channel, ToughnessEngine engine) {
    check(engine.enabled(), "static production gauge configuration inactive");
    channel.freezeTime();
    long now = System.nanoTime();
    engine.add(41, 200, true, Map.of(), now);
    check(engine.snapshot(41, now) != null, "missing prior registered gauge");
    var oldFrames = new AtomicInteger();
    long generation = engine.beginSchedule();
    check(generation >= 0, "bad initial schedule");
    CombatFeedbackSync.schedule(channel.eventLoop(), () -> engine.sameGeneration(generation),
        () -> publish(engine, oldFrames), () -> engine.scheduleStopped(generation), 100);
    stageChanged(session, channel, oldFrames);
    verifyNext(engine, channel, now);
  }

  private static void stageChanged(Session session, EmbeddedChannel channel, AtomicInteger frameCount) {
    session.stageRoom().combat().setCurrentSector(session, "Sector02");
    check("Sector02".equals(session.combatSector()), "legitimate transfer did not update sector");
    channel.runPendingTasks();
    channel.advanceTimeBy(100, TimeUnit.MILLISECONDS);
    channel.runScheduledPendingTasks();
    check(frameCount.get() == 0, "old generation emitted a status frame after normal transfer");
    check(session.stageRoom().combat().toughness().snapshot(41, System.nanoTime()) == null, "old gauge kept");
  }

  private static void verifyNext(ToughnessEngine engine, EmbeddedChannel channel, long now) {
    check(engine.enabled(), "static configuration lost");
    engine.add(41, 400, true, Map.of(), now);
    check(engine.snapshot(41, now).maximum() == 400, "new identity cannot reuse gauge serial");
    long generation = engine.beginSchedule();
    check(generation >= 0, "next generation cannot schedule");
    var frames = new AtomicInteger();
    CombatFeedbackSync.schedule(channel.eventLoop(), () -> engine.sameGeneration(generation),
        () -> publish(engine, frames), () -> engine.scheduleStopped(generation), 100);
    channel.runPendingTasks();
    channel.runScheduledPendingTasks();
    check(frames.get() == 2, "new cohort must publish the native gauge and armor frames");
    engine.reset();
  }

  private static void publish(ToughnessEngine engine, AtomicInteger count) {
    for (var gauge : engine.drain(System.nanoTime())) {
      count.addAndGet(CombatFeedbackSync.frames(gauge).size());
    }
  }

  private static void check(boolean value, String message) {
    if (!value) {
      throw new AssertionError(message);
    }
  }
}
