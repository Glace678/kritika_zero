/* 【模块职责】等质量立式胶囊的水平接触、独立竖直运动及场地边界，压入修正不增加速度。
 * 【上游入口与下游输出】DuelTimeline 收到双人本帧输入后调用 move，输出复算位置及接触事件计数。
 * 【线程模型与不变量】只在当前环槽求解；顿帧的一方作为静止约束，不能被对方挤动或推进重力。
 * 【安全修改指南（供人类与轻量 AI 阅读）】与原生端算术顺序配对，Java 21 禁用隐式乘加，开方只用 StrictMath。
 */

package org.jfzr.pvp.arena;

import static org.jfzr.pvp.arena.DuelFrame.*;

final class DuelMotion {
  private static final double DIAMETER = 0.76;
  private static final double EDGE = 12.0;

  private static int axis(int pair) {
    return pair == 2 ? -1 : pair;
  }

  private static void velocity(Actor actor) {
    int[] state = actor.state;
    int x = axis(state[WORD] & 3);
    int z = axis((state[WORD] >>> 2) & 3);
    double scale = x != 0 && z != 0 ? 0.7071067811865476 : 1.0;
    double speed = state[DASH] > 0 ? 9.0 : 0.45;
    double retain = state[DASH] > 0 ? 0.0 : 0.93;
    actor.vx = retain * actor.vx + x * scale * speed;
    actor.vz = retain * actor.vz + z * scale * speed;
    actor.vy -= 9.80665 * DT;
    actor.y += actor.vy * DT;
    if (actor.y < 0.0) {
      actor.y = 0.0;
      actor.vy = 0.0;
    }
  }

  private static void advance(Actor actor) {
    if (!actor.held()) {
      velocity(actor);
      actor.x += actor.vx * DT;
      actor.z += actor.vz * DT;
    }
  }

  private static void bound(Actor actor, int[] counts) {
    if (StrictMath.abs(actor.x) > EDGE) {
      actor.x = actor.x > 0.0 ? EDGE : -EDGE;
      actor.vx = 0.0;
      counts[WALLS]++;
    }
    if (StrictMath.abs(actor.z) > EDGE) {
      actor.z = actor.z > 0.0 ? EDGE : -EDGE;
      actor.vz = 0.0;
      counts[WALLS]++;
    }
  }

  // 法向增广后将无约束冲量投影到圆锥；二维切线在第二个切向分量为零的截面内。
  private static void impulse(DuelFrame frame, double nx, double nz, double mass) {
    Actor a = frame.left;
    Actor b = frame.right;
    double rightX = b.held() ? 0.0 : b.vx;
    double leftX = a.held() ? 0.0 : a.vx;
    double rightZ = b.held() ? 0.0 : b.vz;
    double leftZ = a.held() ? 0.0 : a.vz;
    double dx = rightX - leftX;
    double dz = rightZ - leftZ;
    double normal = dx * nx + dz * nz;
    double slip = dz * nx - dx * nz;
    double friction = 0.42;
    double ln = 0.0 - mass * (normal + friction * StrictMath.sqrt(slip * slip));
    double lt = 0.0 - mass * slip;
    double length = StrictMath.sqrt(lt * lt);
    if (length > friction * ln) {
      if (friction * length <= -ln) {
        return;
      }
      ln = (ln + friction * length) / (1.0 + friction * friction);
      lt = (friction * ln / length) * lt;
    }
    if (ln == 0.0 && lt == 0.0) {
      return;
    }
    double px = ln * nx - lt * nz;
    double pz = ln * nz + lt * nx;
    if (!a.held()) {
      a.vx -= px;
      a.vz -= pz;
    }
    if (!b.held()) {
      b.vx += px;
      b.vz += pz;
    }
    if (lt != 0.0) {
      frame.counts[FRICTION]++;
    }
  }

  private static void contact(DuelFrame frame) {
    Actor a = frame.left;
    Actor b = frame.right;
    if ((a.held() && b.held()) || StrictMath.abs(a.y - b.y) > 1.0) {
      return;
    }
    double dx = b.x - a.x;
    double dz = b.z - a.z;
    double square = dx * dx + dz * dz;
    if (square >= DIAMETER * DIAMETER) {
      return;
    }
    double distance = StrictMath.sqrt(square);
    double nx = distance > 0.0 ? dx / distance : 1.0;
    double nz = distance > 0.0 ? dz / distance : 0.0;
    double mass = a.held() || b.held() ? 1.0 : 0.5;
    double push = (DIAMETER - distance) * mass;
    frame.counts[CONTACTS]++;
    if (!a.held()) {
      a.x -= nx * push;
      a.z -= nz * push;
    }
    if (!b.held()) {
      b.x += nx * push;
      b.z += nz * push;
    }
    impulse(frame, nx, nz, mass);
  }

  static void move(DuelFrame frame) {
    advance(frame.left);
    advance(frame.right);
    bound(frame.left, frame.counts);
    bound(frame.right, frame.counts);
    contact(frame);
    bound(frame.left, frame.counts);
    bound(frame.right, frame.counts);
  }

  // 水平圆域和竖直区间都必须相交；先裁掉竖直分离部分，再求两条线性轨迹的最近距离。
  static boolean overlap(DuelFrame start, DuelFrame end) {
    double h = start.right.y - start.left.y;
    double dh = (end.right.y - end.left.y) - h;
    double lo = 0.0;
    double hi = 1.0;
    if (dh != 0.0) {
      double enter = (-1.4 - h) / dh;
      double leave = (1.4 - h) / dh;
      lo = StrictMath.max(lo, StrictMath.min(enter, leave));
      hi = StrictMath.min(hi, StrictMath.max(enter, leave));
      if (lo > hi) {
        return false;
      }
    } else if (StrictMath.abs(h) > 1.4) {
      return false;
    }
    double x = start.right.x - start.left.x;
    double z = start.right.z - start.left.z;
    double dx = (end.right.x - end.left.x) - x;
    double dz = (end.right.z - end.left.z) - z;
    double speed = dx * dx + dz * dz;
    double nearest = speed > 0.0 ? -(x * dx + z * dz) / speed : lo;
    double at = StrictMath.min(hi, StrictMath.max(lo, nearest));
    x += at * dx;
    z += at * dz;
    return x * x + z * z <= 1.8 * 1.8;
  }
}
