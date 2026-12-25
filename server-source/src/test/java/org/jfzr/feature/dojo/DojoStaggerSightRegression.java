// 【模块职责】以已登记怪物验证成功打断后，遮挡前后都不能提前结束教学硬直。
// 【上游入口与下游输出】Phase18ReplayProof 运行正常房间新建、生成、预警、反制、升墙与逐拍更新。
// 【线程模型与不变量】同一所有者、真实索引、不碰原版角色或血量；结束拍可恢复追踪。
// 【安全修改指南】固定中高等级正反对照，不用改位置、时间或直接写入怪物状态。
package org.jfzr.feature.dojo;

public final class DojoStaggerSightRegression {
  private DojoStaggerSightRegression() {}

  static void verify(StockNpcDecisionBook book) throws Exception {
    var actor = book.find("GoblinInfantry", null);
    for (int level : new int[] {40, 70}) {
      exercise(actor, level, false);
      exercise(actor, level, true);
    }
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
