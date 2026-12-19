// 【模块职责】定义原创练习间石柱和关节对照组，和原版空扇区、演员、存档完全分开。
// 【上游入口与下游输出】由已扣蓝的室内计划触发；调用真实原生 ABI 返回闭合的局部坐标网格。
// 【线程模型与不变量】石柱静态几何按米定义；两段有序，所有数组不可变，不接受客户端坐标或力度。
// 【安全修改指南】这是清楚标记的原创训练道具，不是游戏商业网格、原版刀路或伤害权威源。
package org.jfzr.physics.authored;

import java.util.List;
import org.jfzr.physics.authored.ScenePhysics.Contact;
import org.jfzr.physics.authored.ScenePhysics.Control;
import org.jfzr.physics.authored.ScenePhysics.Geometry;
import org.jfzr.physics.authored.ScenePhysics.Joint;
import org.jfzr.physics.authored.ScenePhysics.Kind;
import org.jfzr.physics.authored.ScenePhysics.Outcome;
import org.jfzr.physics.authored.ScenePhysics.Rotation;
import org.jfzr.physics.authored.ScenePhysics.Vector;

final class TrainingLabLayout {
  private static final int FIRST_TICK = 1;
  private static final int SECOND_TICK = 2;
  private static final int ARTIST_SEED = 19593;
  private static final Rotation UPRIGHT = new Rotation(1, 0, 0, 0);
  private static final double CUT_HEIGHT = .96;
  private static final double LANE_DEPTH = 2.8;
  private static final Vector LEFT = new Vector(-1.1, CUT_HEIGHT, LANE_DEPTH);
  private static final Vector RIGHT = new Vector(1.2, CUT_HEIGHT, LANE_DEPTH);
  private static final Geometry LAB = new Geometry(new Vector(0, .92, LANE_DEPTH), UPRIGHT,
      new Vector(.37, .71, .31), new Vector(3.2, .8, LANE_DEPTH), UPRIGHT, ARTIST_SEED);
  private static final List<Joint> RIG = List.of(
      new Joint(-1, new Vector(0, 0, 0), 0, 0),
      new Joint(0, new Vector(0, .85, 0), .12, 1.65));
  // 作者选择一个不过阈值的第一击和一个过阈值的回扫。力度仅用于原创道具。
  private static final List<Control> SWEEPS = List.of(
      new Control(FIRST_TICK, LEFT, RIGHT, 2),
      new Control(SECOND_TICK, RIGHT, LEFT, 9));

  private TrainingLabLayout() {}

  static Outcome doubleSlash(ScenePhysics provider) {
    Outcome outcome = provider.evaluate(LAB, RIG, SWEEPS);
    if (outcome.contacts().size() != SWEEPS.size() || outcome.shards().isEmpty()) {
      throw new IllegalStateException("Incomplete authored scene; no room-side change");
    }
    Contact first = outcome.contacts().getFirst();
    Contact second = outcome.contacts().getLast();
    if (first.tick() != FIRST_TICK || second.tick() != SECOND_TICK || first.kind() != Kind.PROP
        || second.kind() != Kind.PROP || first.fragments() != 0
        || second.fragments() != outcome.shards().size()) {
      throw new IllegalStateException("Unexpected authored scene contact sequence");
    }
    return outcome;
  }
}
