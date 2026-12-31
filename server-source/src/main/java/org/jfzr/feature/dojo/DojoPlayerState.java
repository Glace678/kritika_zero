// 【模块职责】在自有道场推进玩家走位、格挡、已授权教学闪避、受击硬直和击退。
// 【上下游】所有者接受教学命令，怪物只能看到已提交的位置、速度和已结束的闪避。
// 【线程模型与不变量】不会写库存、原版 HP 或真实会话；无距离命中就绝不扣教学 HP。
// 【修改指南】保持指令、已完成动作和判定结果分离，所有教学帧窗只属于此道场。
package org.jfzr.feature.dojo;

import org.jfzr.feature.dojo.DojoSpace.Point;

final class DojoPlayerState {
  Point at = DojoSpace.ZERO, velocity = DojoSpace.ZERO, controls = DojoSpace.ZERO;
  final BossHabitEstimator habits = new BossHabitEstimator();
  int hp = 100, side;
  long dodgeUntil, readyDodge, stunUntil, readyCounter;
  boolean guard;

  boolean requestDodge(int choice, long tick) {
    if (choice != -1 && choice != 1) {
      throw new IllegalArgumentException("choose left or right");
    }
    if (hp <= 0 || tick < readyDodge || tick < stunUntil || side != 0) {
      return false;
    }
    side = choice;
    dodgeUntil = tick + 5;
    readyDodge = tick + 12;
    guard = false;
    return true;
  }

  void step(long tick, DojoSpace space) {
    if (hp <= 0) {
      side = 0;
      dodgeUntil = 0;
      guard = false;
      controls = DojoSpace.ZERO;
      velocity = DojoSpace.ZERO;
      return;
    }
    Point old = at;
    if (side != 0 && tick > dodgeUntil) {
      habits.completed(side);
      side = 0;
    }
    Point move;
    if (side != 0) {
      move = new Point(side * .14, 0, 0);
    } else if (tick < stunUntil) {
      move = DojoSpace.ZERO;
    } else {
      move = controls.times(.05).limited(.20);
    }
    Point candidate = at.add(move);
    if (space.free(at, candidate, .28)) {
      at = candidate;
    }
    velocity = at.minus(old).times(20);
  }

  String defense(long tick) {
    if (hp <= 0) {
      return "down";
    }
    if (side != 0 && tick <= dodgeUntil) {
      return "dodge";
    }
    if (guard && tick >= stunUntil) {
      return "guard";
    }
    return "open";
  }

  void hurt(int damage, Point from, long tick, DojoSpace space) {
    if (damage <= 0) {
      throw new IllegalArgumentException("positive damage required");
    }
    if (hp <= 0) {
      hp = 0;
      return;
    }
    hp = Math.max(0, Math.min(100, hp - damage));
    stunUntil = tick + 3;
    Point recoil = at.minus(from).floorUnit().times(.27);
    if (space.free(at, at.add(recoil), .28)) {
      at = at.add(recoil);
    }
    if (hp == 0) {
      side = 0;
      dodgeUntil = 0;
      guard = false;
      controls = DojoSpace.ZERO;
      velocity = DojoSpace.ZERO;
    }
  }
}
