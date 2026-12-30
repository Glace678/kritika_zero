// 【模块职责】验证 ScenePhysics 值对象与 TrainingLabLayout.doubleSlash 的分层硬校验契约。
// 【上游入口与下游输出】构造合法与非法物理契约对象及桩提供者，独立验证放行与拒收行为。
// 【线程模型与不变量】无状态单线程回归测试；所有合法训练场常量零误伤，非法输入与伪造结果即刻拒收。
// 【安全修改指南】仅验证物理契约边界，不依赖外部原生库或游戏数据库。
package org.jfzr.zenith;

import java.util.ArrayList;
import java.util.List;
import org.jfzr.physics.authored.ScenePhysics;
import org.jfzr.physics.authored.ScenePhysics.Contact;
import org.jfzr.physics.authored.ScenePhysics.Control;
import org.jfzr.physics.authored.ScenePhysics.Face;
import org.jfzr.physics.authored.ScenePhysics.Geometry;
import org.jfzr.physics.authored.ScenePhysics.Joint;
import org.jfzr.physics.authored.ScenePhysics.Kind;
import org.jfzr.physics.authored.ScenePhysics.Outcome;
import org.jfzr.physics.authored.ScenePhysics.Rotation;
import org.jfzr.physics.authored.ScenePhysics.Shard;
import org.jfzr.physics.authored.ScenePhysics.Vector;
import org.jfzr.physics.authored.TrainingLabLayout;

public final class L041PhysicsContractTest {
  private static final Vector ZERO = new Vector(0, 0, 0);
  private static final Rotation IDENTITY = new Rotation(1, 0, 0, 0);
  private static int assertions;

  public static void main(String[] args) {
    testValidTrainingLabOutcome();
    testVectorAndRotationGuards();
    testGeometryJointControlGuards();
    testContactFaceShardGuards();
    testDoubleSlashRejectsInvalidOutcomes();
    System.out.println("L041PhysicsContractTest PASS assertions=" + assertions);
  }

  private static void testValidTrainingLabOutcome() {
    List<Shard> twentyShards = buildValidTwentyShards(1.0);
    List<Contact> validContacts = buildValidContacts(20, false, false);
    Outcome expected = new Outcome(validContacts, twentyShards);

    ScenePhysics stub = stubProvider((geometry, joints, controls) -> {
      check(geometry.half().x() > 0 && geometry.half().y() > 0 && geometry.half().z() > 0,
          "LAB 半轴应严格为正");
      check(joints.size() == 2 && joints.getFirst().parent() == -1
          && joints.getFirst().radius() == 0.0 && joints.getFirst().inverseInertia() == 0.0,
          "RIG 根节点应保留 (-1, (0,0,0), 0, 0) 合法约定");
      check(controls.size() == 4, "SWEEPS 应包含 4 段控制");
      return expected;
    });

    Outcome actual = TrainingLabLayout.doubleSlash(stub);
    check(actual.shards().size() == 20 && actual.contacts().size() == 4,
        "合法 20 碎片与 4 接触结果应通过 doubleSlash");
  }

  private static void testVectorAndRotationGuards() {
    expectIllegalArg(() -> new Vector(Double.NaN, 0, 0), "Vector 应拒收 NaN");
    expectIllegalArg(() -> new Vector(0, Double.POSITIVE_INFINITY, 0), "Vector 应拒收 +Inf");
    expectIllegalArg(() -> new Vector(0, 0, Double.NEGATIVE_INFINITY), "Vector 应拒收 -Inf");

    expectIllegalArg(() -> new Rotation(0, 0, 0, 0), "Rotation 应拒收零四元数");
    expectIllegalArg(() -> new Rotation(1e-10, 0, 0, 0), "Rotation 应拒收范数过小值");
    expectIllegalArg(() -> new Rotation(Double.NaN, 0, 0, 0), "Rotation 应拒收 NaN");
    expectIllegalArg(() -> new Rotation(1, Double.POSITIVE_INFINITY, 0, 0), "Rotation 应拒收 Inf");
  }

  private static void testGeometryJointControlGuards() {
    Vector pos = new Vector(0.37, 0.71, 0.31);
    expectIllegalArg(() -> new Geometry(null, IDENTITY, pos, ZERO, IDENTITY, 1), "Geometry 应拒收空 center");
    expectIllegalArg(() -> new Geometry(ZERO, IDENTITY, new Vector(0, 0.71, 0.31), ZERO, IDENTITY, 1),
        "Geometry 应拒收零半轴");
    expectIllegalArg(() -> new Geometry(ZERO, IDENTITY, new Vector(0.37, -0.1, 0.31), ZERO, IDENTITY, 1),
        "Geometry 应拒收负半轴");

    Joint root = new Joint(-1, ZERO, 0, 0);
    check(root.parent() == -1 && root.radius() == 0 && root.inverseInertia() == 0, "根节点合法");
    expectIllegalArg(() -> new Joint(-2, ZERO, 0, 0), "Joint 应拒收 parent < -1");
    expectIllegalArg(() -> new Joint(0, ZERO, -0.01, 1.0), "Joint 应拒收负 radius");
    expectIllegalArg(() -> new Joint(0, ZERO, 0.1, -0.01), "Joint 应拒收负 inverseInertia");
    expectIllegalArg(() -> new Joint(0, ZERO, Double.NaN, 1.0), "Joint 应拒收 NaN radius");
    expectIllegalArg(() -> new Joint(0, null, 0.1, 1.0), "Joint 应拒收空 point");

    Vector p1 = new Vector(1, 0, 0);
    expectIllegalArg(() -> new Control(-1, ZERO, p1, 2.0), "Control 应拒收负 tick");
    expectIllegalArg(() -> new Control(1, ZERO, ZERO, 2.0), "Control 应拒收零方向");
    expectIllegalArg(() -> new Control(1, ZERO, p1, 0.0), "Control 应拒收零冲量");
    expectIllegalArg(() -> new Control(1, ZERO, p1, -3.0), "Control 应拒收负冲量");
    expectIllegalArg(() -> new Control(1, ZERO, p1, Double.NaN), "Control 应拒收 NaN 冲量");
  }

  private static void testContactFaceShardGuards() {
    expectIllegalArg(() -> new Contact(-1, Kind.PROP, -1, 0, 0.5, ZERO, ZERO, ZERO, ZERO, ZERO),
        "Contact 应拒收负 tick");
    expectIllegalArg(() -> new Contact(1, Kind.PROP, -1, -1, 0.5, ZERO, ZERO, ZERO, ZERO, ZERO),
        "Contact 应拒收负 fragments");
    expectIllegalArg(() -> new Contact(1, Kind.PROP, -1, 0, -0.01, ZERO, ZERO, ZERO, ZERO, ZERO),
        "Contact 应拒收 fraction < 0");
    expectIllegalArg(() -> new Contact(1, Kind.PROP, -1, 0, 1.01, ZERO, ZERO, ZERO, ZERO, ZERO),
        "Contact 应拒收 fraction > 1");
    expectIllegalArg(() -> new Contact(1, Kind.PROP, -1, 0, Double.NaN, ZERO, ZERO, ZERO, ZERO, ZERO),
        "Contact 应拒收 NaN fraction");
    expectIllegalArg(() -> new Contact(1, null, -1, 0, 0.5, ZERO, ZERO, ZERO, ZERO, ZERO),
        "Contact 应拒收空 kind");

    expectIllegalArg(() -> new Face(-1, 0, 1), "Face 应拒收负索引");
    expectIllegalArg(() -> new Face(0, 0, 1), "Face 应拒收重复顶点索引");
    expectIllegalArg(() -> new Face(0, 1, 1), "Face 应拒收重复顶点索引 b==c");
    expectIllegalArg(() -> new Face(2, 1, 2), "Face 应拒收重复顶点索引 a==c");

    List<Vector> triPoints = List.of(ZERO, new Vector(1, 0, 0), new Vector(0, 1, 0));
    List<Face> triFaces = List.of(new Face(0, 1, 2));
    expectIllegalArg(() -> new Shard(List.of(), triFaces), "Shard 应拒收空顶点列表");
    expectIllegalArg(() -> new Shard(triPoints, List.of()), "Shard 应拒收空面列表");
    expectIllegalArg(() -> new Shard(triPoints, List.of(new Face(0, 1, 3))),
        "Shard 应拒收越界 Face 索引");

    List<Vector> tooManyPoints = new ArrayList<>();
    for (int i = 0; i <= ScenePhysics.MAX_SHARD_POINTS; i++) {
      tooManyPoints.add(new Vector(i, 0, 0));
    }
    expectIllegalArg(() -> new Shard(tooManyPoints, triFaces), "Shard 应拒收超限顶点数");

    List<Face> tooManyFaces = new ArrayList<>();
    for (int i = 0; i <= ScenePhysics.MAX_SHARD_FACES; i++) {
      tooManyFaces.add(new Face(0, 1, 2));
    }
    expectIllegalArg(() -> new Shard(triPoints, tooManyFaces), "Shard 应拒收超限面数");
  }

  private static void testDoubleSlashRejectsInvalidOutcomes() {
    List<Shard> oneShard = List.of(boxShard(0, 0.74, 0, 1.42, 0, 0.62));
    expectIllegalState(() -> TrainingLabLayout.doubleSlash(
        fixedProvider(new Outcome(buildValidContacts(1, false, false), oneShard))),
        "doubleSlash 应拒收仅 1 块碎片");

    List<Shard> twentyOneShards = new ArrayList<>(buildValidTwentyShards(1.0));
    twentyOneShards.add(twentyOneShards.getFirst());
    expectIllegalState(() -> TrainingLabLayout.doubleSlash(
        fixedProvider(new Outcome(buildValidContacts(21, false, false), twentyOneShards))),
        "doubleSlash 应拒收超限 21 块碎片");

    List<Shard> openShards = new ArrayList<>(buildValidTwentyShards(1.0));
    Shard fullBox = openShards.getFirst();
    openShards.set(0, new Shard(fullBox.points(), fullBox.faces().subList(0, fullBox.faces().size() - 1)));
    expectIllegalState(() -> TrainingLabLayout.doubleSlash(
        fixedProvider(new Outcome(buildValidContacts(20, false, false), openShards))),
        "doubleSlash 应拒收开放流形碎片");

    List<Shard> invertedShards = new ArrayList<>(buildValidTwentyShards(1.0));
    List<Face> flippedFaces = new ArrayList<>();
    for (Face f : fullBox.faces()) {
      flippedFaces.add(new Face(f.a(), f.c(), f.b()));
    }
    invertedShards.set(0, new Shard(fullBox.points(), flippedFaces));
    expectIllegalState(() -> TrainingLabLayout.doubleSlash(
        fixedProvider(new Outcome(buildValidContacts(20, false, false), invertedShards))),
        "doubleSlash 应拒收负有向体积碎片");

    expectIllegalState(() -> TrainingLabLayout.doubleSlash(
        fixedProvider(new Outcome(buildValidContacts(20, false, false), buildValidTwentyShards(0.95)))),
        "doubleSlash 应拒收总体积失配碎片");

    expectIllegalState(() -> TrainingLabLayout.doubleSlash(
        fixedProvider(new Outcome(buildValidContacts(20, true, false), buildValidTwentyShards(1.0)))),
        "doubleSlash 应拒收伪造 torque");

    expectIllegalState(() -> TrainingLabLayout.doubleSlash(
        fixedProvider(new Outcome(buildValidContacts(20, false, true), buildValidTwentyShards(1.0)))),
        "doubleSlash 应拒收伪造 angularDelta");
  }

  private static List<Contact> buildValidContacts(int fragments, boolean badTorque, boolean badAngular) {
    Vector anchor = new Vector(3.2, 1.65, 2.8);
    Vector point = new Vector(3.2, 0.96, 2.84);
    Vector impulse = new Vector(9.0, 0.0, 0.0);
    double ax = point.x() - anchor.x();
    double ay = point.y() - anchor.y();
    double az = point.z() - anchor.z();
    double tx = ay * impulse.z() - az * impulse.y();
    double ty = az * impulse.x() - ax * impulse.z();
    double tz = ax * impulse.y() - ay * impulse.x();
    Vector torque = badTorque ? new Vector(tx + 0.5, ty, tz) : new Vector(tx, ty, tz);
    Vector angular = badAngular
        ? new Vector(tx * 1.65, ty * 1.65 + 0.25, tz * 1.65)
        : new Vector(tx * 1.65, ty * 1.65, tz * 1.65);

    return List.of(
        new Contact(1, Kind.PROP, -1, 0, 0.25, ZERO, ZERO, ZERO, ZERO, ZERO),
        new Contact(2, Kind.PROP, -1, fragments, 0.50, ZERO, ZERO, ZERO, ZERO, ZERO),
        new Contact(3, Kind.MISS, -1, fragments, 1.0, ZERO, ZERO, ZERO, ZERO, ZERO),
        new Contact(4, Kind.RIG, 1, fragments, 0.60, point, impulse, anchor, torque, angular));
  }

  private static List<Shard> buildValidTwentyShards(double scale) {
    double width = 2.0 * 0.37 * scale;
    double height = 2.0 * 0.71 * scale;
    double depth = 2.0 * 0.31 * scale;
    double slice = width / 20.0;
    List<Shard> shards = new ArrayList<>(20);
    for (int i = 0; i < 20; i++) {
      shards.add(boxShard(i * slice, (i + 1) * slice, 0.0, height, 0.0, depth));
    }
    return shards;
  }

  private static Shard boxShard(double x0, double x1, double y0, double y1, double z0, double z1) {
    List<Vector> points = List.of(
        new Vector(x0, y0, z0), new Vector(x1, y0, z0),
        new Vector(x1, y1, z0), new Vector(x0, y1, z0),
        new Vector(x0, y0, z1), new Vector(x1, y0, z1),
        new Vector(x1, y1, z1), new Vector(x0, y1, z1));
    List<Face> faces = List.of(
        new Face(0, 2, 1), new Face(0, 3, 2),
        new Face(4, 5, 6), new Face(4, 6, 7),
        new Face(0, 1, 5), new Face(0, 5, 4),
        new Face(2, 3, 7), new Face(2, 7, 6),
        new Face(0, 4, 7), new Face(0, 7, 3),
        new Face(1, 2, 6), new Face(1, 6, 5));
    return new Shard(points, faces);
  }

  private static ScenePhysics fixedProvider(Outcome outcome) {
    return stubProvider((g, j, c) -> outcome);
  }

  @FunctionalInterface
  private interface Evaluator {
    Outcome evaluate(Geometry geometry, List<Joint> joints, List<Control> controls);
  }

  private static ScenePhysics stubProvider(Evaluator evaluator) {
    return new ScenePhysics() {
      @Override
      public Outcome evaluate(Geometry geometry, List<Joint> joints, List<Control> controls) {
        return evaluator.evaluate(geometry, joints, controls);
      }

      @Override
      public void close() {}
    };
  }

  private static void check(boolean condition, String message) {
    assertions++;
    if (!condition) {
      throw new AssertionError(message);
    }
  }

  private static void expectIllegalArg(Runnable action, String message) {
    assertions++;
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      return;
    }
    throw new AssertionError("预期抛出 IllegalArgumentException: " + message);
  }

  private static void expectIllegalState(Runnable action, String message) {
    assertions++;
    try {
      action.run();
    } catch (IllegalStateException expected) {
      return;
    }
    throw new AssertionError("预期抛出 IllegalStateException: " + message);
  }
}
