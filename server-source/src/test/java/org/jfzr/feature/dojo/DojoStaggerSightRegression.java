// 【模块职责】以已登记怪物验证成功打断后，遮挡前后都不能提前结束教学硬直。
// 【上游入口与下游输出】Phase18ReplayProof 运行正常房间新建、生成、预警、反制、升墙与逐拍更新。
// 【线程模型与不变量】同一所有者、真实索引、不碰原版角色或血量；结束拍可恢复追踪。
// 【安全修改指南】固定中高等级正反对照，不用改位置、时间或直接写入怪物状态。
package org.jfzr.feature.dojo;

import java.io.BufferedReader;
import java.io.StringReader;
import java.lang.reflect.InvocationTargetException;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

public final class DojoStaggerSightRegression {
  private DojoStaggerSightRegression() {}

  static void verify(StockNpcDecisionBook book) throws Exception {
    sweptBody("chord");
    sweptBody("vertical");
    ownedCrowd();
    checkExpiredInput(book);
    var actor = book.find("GoblinInfantry", null);
    for (int level : new int[] {40, 70}) {
      exercise(actor, level, false);
      exercise(actor, level, true);
    }
  }

  public static void main(String[] args) {
    if (args.length != 1) {
      throw new IllegalArgumentException("Expected chord, vertical, or crowd");
    }
    if (args[0].equals("crowd")) {
      ownedCrowd();
    } else {
      sweptBody(args[0]);
    }
  }

  private static StockNpcDecisionBook.Actor actor() {
    var band = new StockNpcDecisionBook.Condition(0, "20", 1, "owned_strike", "1");
    return new StockNpcDecisionBook.Actor("owned-geometry-fixture", 1, "OwnedActor", "NORMAL",
        "", "Idle", "20", "0.4", "1", java.util.List.of(band), java.util.List.of());
  }

  private static void sweptBody(String kind) {
    var space = new DojoSpace();
    var profile = TieredMonsterBrain.Profile.from(actor());
    var center = new DojoSpace.Point(0, kind.equals("vertical") ? 1.0 : 0, 0);
    var other = new TieredMonsterBrain(3, 70, profile, TieredMonsterBrain.Role.FRONT, center);
    var mobs = java.util.List.of(other);
    DojoSpace.Point from;
    DojoSpace.Point to;
    if (kind.equals("chord")) {
      from = new DojoSpace.Point(-.06, 0, .799);
      to = new DojoSpace.Point(.06, 0, .799);
    } else if (kind.equals("vertical")) {
      from = new DojoSpace.Point(0, 0, 0);
      to = new DojoSpace.Point(0, 2.5, 0);
    } else {
      throw new IllegalArgumentException(kind);
    }
    require(MonsterSpatialSlotter.fits(mobs, space, from, from, .4, .5, 1), "first endpoint must fit");
    require(MonsterSpatialSlotter.fits(mobs, space, to, to, .4, .5, 1), "last endpoint must fit");
    require(!MonsterSpatialSlotter.fits(mobs, space, from, to, .4, .5, 1),
        "swept body crossed an occupied radius: " + kind);
    require(MonsterSpatialSlotter.fits(mobs, space, from, to, .4, .5, 3), "own identity not skipped");
    var upper = new DojoSpace.Point(0, 3, 0);
    require(MonsterSpatialSlotter.fits(mobs, space, upper, upper, .4, .5, 1), "different floor");
    if (kind.equals("chord")) {
      require(MonsterSpatialSlotter.fits(mobs, space, new DojoSpace.Point(-.06, 0, .8),
          new DojoSpace.Point(.06, 0, .8), .4, .5, 1), "tangent passage must fit");
    }
    other.health = 0;
    require(MonsterSpatialSlotter.fits(mobs, space, from, to, .4, .5, 1), "dead body blocked normal movement");
    System.out.println("PASS swept occupied body " + kind);
  }

  private static void ownedCrowd() {
    for (int level : new int[] {10, 40, 70}) {
      var room = new SparringRoom(level, SparringRoom.Mode.AUTHORED_PRACTICE);
      room.initialPlayer(0, 0, 0);
      room.guard(true);
      for (int index = 0; index < 12; index++) {
        room.spawn(actor(), index >= 8, 2.2, 0, 0);
      }
      for (int step = 0; step < 240; step++) {
        // The actual room owner advances the full body, perception and attack token path.
        room.advance();
      }
      int budget = TieredMonsterBrain.Perception.at(level, 1).tokens();
      require(room.peakTokens > 0 && room.peakTokens <= budget, "ordinary room exceeded its token budget");
      require(room.minimumGap >= -1e-8, "ordinary room overlapped bodies");
      System.out.println("OWNED_CROWD level=" + level + " actors=12 ticks=240 tokens="
          + room.peakTokens + " minGap=" + room.minimumGap);
    }
  }

  private static void checkExpiredInput(StockNpcDecisionBook book) throws Exception {
    var dispatch = ClockedSparring.class.getDeclaredMethod("dispatch", String.class);
    var field = ClockedSparring.class.getDeclaredField("owner");
    dispatch.setAccessible(true);
    field.setAccessible(true);
    var release = new CountDownLatch(1);
    try (var host = new ClockedSparring(book); var input = releaseAfterFirstInput(release)) {
      dispatch.invoke(host, "lesson 40 authored-practice solo");
      var owner = (ScheduledThreadPoolExecutor) field.get(host);
      var occupied = new CountDownLatch(1);
      var barrier = owner.submit(() -> {
        occupied.countDown();
        return release.await(20, TimeUnit.SECONDS);
      });
      require(occupied.await(5, TimeUnit.SECONDS), "practice owner did not reach its barrier");
      boolean servedNext = serveThroughTimeout(host, input);
      release.countDown();
      require(barrier.get(5, TimeUnit.SECONDS), "practice owner did not resume");
      var state = (Map<?, ?>) dispatch.invoke(host, "state");
      System.out.println("Practice timeout: stdin_continued=" + servedNext + " wall=" + state.get("wall"));
      require(servedNext && Boolean.FALSE.equals(state.get("wall")), "expired input must not reach its room");
    } finally {
      release.countDown();
    }
  }

  private static boolean serveThroughTimeout(ClockedSparring host, BufferedReader input) throws Exception {
    var serve = ClockedSparring.class.getDeclaredMethod("serve", BufferedReader.class);
    serve.setAccessible(true);
    try {
      serve.invoke(host, input);
      return true;
    } catch (InvocationTargetException failure) {
      if (failure.getCause() instanceof TimeoutException) {
        return false;
      }
      throw failure;
    }
  }

  private static BufferedReader releaseAfterFirstInput(CountDownLatch release) {
    return new BufferedReader(new StringReader("wall on\nstate\nquit\n")) {
      private boolean sawFirst;

      @Override
      public String readLine() throws java.io.IOException {
        if (sawFirst) {
          release.countDown();
        }
        sawFirst = true;
        return super.readLine();
      }
    };
  }

  private static void exercise(StockNpcDecisionBook.Actor actor, int level, boolean occluded) {
    var room = new SparringRoom(level, SparringRoom.Mode.AUTHORED_PRACTICE);
    room.initialPlayer(1.5, 0, 0);
    int serial = room.spawn(actor, false, 3.1, 0, 0);
    var mob = room.mobs.getFirst();
    while (room.tick < 50 && mob.plan == null) {
      room.advance();
    }
    require(mob.plan != null && room.counter(serial), "a real room counter must land");
    var afterRecoil = mob.at;
    long interruptedAt = room.tick;
    long resumes = mob.staggerUntil;
    require(resumes == interruptedAt + 12, "the existing twelve-tick counter must be preserved");
    room.setWall(occluded);
    require(room.space.sight(mob.at, room.player.at) != occluded, "incorrect wall geometry");
    while (room.tick + 1 < resumes) {
      room.advance();
      require(afterRecoil.equals(mob.at), "interrupted monster moved during stagger: level="
          + level + " occluded=" + occluded + " elapsed=" + (room.tick - interruptedAt));
    }
    room.advance();
    require(!afterRecoil.equals(mob.at), "movement must resume on the ordinary recovery tick");
    require(mob.health > 0, "normal practice NPC survived the counter");
    System.out.println("PASS authored room stagger: level=" + level + " occluded=" + occluded
        + " stationaryTicks=11 resumedAt=" + (room.tick - interruptedAt));
  }

  private static void require(boolean valid, String message) {
    if (!valid) {
      throw new AssertionError(message);
    }
  }
}
