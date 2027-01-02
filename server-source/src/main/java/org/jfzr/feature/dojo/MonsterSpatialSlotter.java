// 【模块职责】安置拥挤练习怪并分配环形、远距离位置，限制同时在场的预警数。
// 【上下游】房间唯一时钟提供角色和已注册半径；逐步更新自有教学场景坐标。
// 【线程模型与不变量】同层已存活圆体不重叠；候选点不能穿教学墙或越界。
// 【修改指南】用稳定顺序和可复核候选点，不改原版房间同步坐标。
package org.jfzr.feature.dojo;

import java.util.List;
import org.jfzr.feature.dojo.DojoSpace.Point;
import org.jfzr.feature.dojo.TieredMonsterBrain.Role;

final class MonsterSpatialSlotter {
  private MonsterSpatialSlotter() {}

  static Point spawn(
      List<TieredMonsterBrain> mobs,
      DojoSpace space,
      Point requested,
      double radius,
      double height) {
    if (!Double.isFinite(radius) || radius <= 0 || radius > 16) {
      throw new IllegalStateException("no unoccupied practice slot");
    }
    if (fits(mobs, space, requested, requested, radius, height, -1)) {
      return requested;
    }
    for (int ring = 1; ring <= 8; ring++) {
      double dist = ring * (radius * 2 + .06);
      if (!Double.isFinite(dist)) {
        break;
      }
      int n = 8 * ring;
      for (int j = 0; j < n; j++) {
        double angle = 2 * Math.PI * j / n;
        Point p =
            requested.add(
                new Point(Math.cos(angle) * dist, 0, Math.sin(angle) * dist));
        if (fits(mobs, space, p, p, radius, height, -1)) {
          return p;
        }
      }
    }
    throw new IllegalStateException("no unoccupied practice slot");
  }

  static boolean fits(
      List<TieredMonsterBrain> mobs,
      DojoSpace room,
      Point from,
      Point p,
      double radius,
      double height,
      int skip) {
    if (!Double.isFinite(height) || height <= 0 || !room.free(from, p, radius)) {
      return false;
    }
    for (var other : mobs) {
      if (other.serial == skip || other.health <= 0) {
        continue;
      }
      if (sweptCylinderOverlap(from, p, radius, height, other)) {
        return false;
      }
    }
    return true;
  }

  // A small movement can still cut through the chord of another body while both endpoints fit.
  // Compare only the part of the continuous motion where the vertical intervals overlap.
  private static boolean sweptCylinderOverlap(Point from, Point to, double radius, double height,
      TieredMonsterBrain other) {
    double first = 0, last = 1;
    double dy = to.y() - from.y();
    if (dy == 0) {
      if (verticalGap(from, height, other)) {
        return false;
      }
    } else {
      double lower = (other.at.y() - height - from.y()) / dy;
      double upper = (other.at.y() + other.profile.height() - from.y()) / dy;
      first = Math.max(0, Math.min(lower, upper));
      last = Math.min(1, Math.max(lower, upper));
      if (first >= last) {
        return false;
      }
    }
    double distance = closestFloorDistance(from, to, other.at, first, last);
    return distance + 1e-8 < radius + other.profile.radius();
  }

  private static double closestFloorDistance(Point from, Point to, Point center, double first, double last) {
    double dx = to.x() - from.x();
    double dz = to.z() - from.z();
    double lengthSquared = dx * dx + dz * dz;
    double along = first;
    if (lengthSquared > 0) {
      along = Math.clamp(((center.x() - from.x()) * dx + (center.z() - from.z()) * dz)
          / lengthSquared, first, last);
    }
    return Math.hypot(from.x() + along * dx - center.x(), from.z() + along * dz - center.z());
  }

  static boolean verticalGap(Point p, double height, TieredMonsterBrain other) {
    return p.y() + height <= other.at.y() || other.at.y() + other.profile.height() <= p.y();
  }

  static Point desired(TieredMonsterBrain m, int count, Point player) {
    if (m.role == Role.REAR) {
      Point delta = m.at.minus(player);
      double distance = delta.norm();
      if (distance >= 4 && distance <= 6) {
        return m.at;
      }
      return player.add(delta.floorUnit().times(5));
    }
    if (m.policy.level() <= 25) {
      return player.add(m.at.minus(player).floorUnit().times(1.12));
    }
    double angle = 2 * Math.PI * (m.serial - 1) / Math.max(count, 1);
    return player.add(new Point(1.25 * Math.cos(angle), 0, 1.25 * Math.sin(angle)));
  }

  static void advance(
      TieredMonsterBrain m, List<TieredMonsterBrain> list, DojoSpace space, Point player) {
    if (m.plan != null) {
      return;
    }
    var desired = desired(m, list.size(), player);
    var onFloor = new Point(desired.x(), m.at.y(), desired.z());
    var delta = onFloor.minus(m.at).limited(m.speed() * .05);
    var next = m.at.add(delta);
    if (fits(list, space, m.at, next, m.profile.radius(), m.profile.height(), m.serial)) {
      m.at = next;
      return;
    }
    double sign = (m.serial % 2 == 0) ? 1.0 : -1.0;
    Point slide = new Point(-delta.z() * sign, 0, delta.x() * sign);
    var side = m.at.add(slide);
    if (fits(list, space, m.at, side, m.profile.radius(), m.profile.height(), m.serial)) {
      m.at = side;
    }
  }
}
