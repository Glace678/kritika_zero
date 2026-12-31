// 【模块职责】定义原创练习间石柱和关节对照组，和原版空扇区、演员、存档完全分开。
// 【上游入口与下游输出】由已扣蓝的室内计划触发；调用真实原生 ABI 返回闭合的局部坐标网格。
// 【线程模型与不变量】石柱静态几何按米定义；两段有序，所有数组不可变，不接受客户端坐标或力度。
// 【安全修改指南】这是清楚标记的原创训练道具，不是游戏商业网格、原版刀路或伤害权威源。
package org.jfzr.physics.authored;

import java.util.HashSet;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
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

public final class TrainingLabLayout {
  private static final int FIRST_TICK = 1;
  private static final int SECOND_TICK = 2;
  private static final int CLEARANCE_TICK = 3;
  private static final int FOLLOW_THROUGH_TICK = 4;
  private static final int EXPECTED_SHARDS = 20;
  private static final double VOLUME_REL_TOLERANCE = 1e-5;
  private static final double TORQUE_TOLERANCE = 1e-9;
  private static final int ARTIST_SEED = 19593;
  private static final Rotation UPRIGHT = new Rotation(1, 0, 0, 0);
  private static final double CUT_HEIGHT = .96;
  private static final double LANE_DEPTH = 2.8;
  private static final Vector LEFT = new Vector(-1.1, CUT_HEIGHT, LANE_DEPTH);
  private static final Vector RIGHT = new Vector(1.2, CUT_HEIGHT, LANE_DEPTH);
  private static final Vector TURN = new Vector(2.4, CUT_HEIGHT, LANE_DEPTH + .04);
  private static final Vector FOLLOW_THROUGH = new Vector(3.8, CUT_HEIGHT, LANE_DEPTH + .04);
  private static final Geometry LAB = new Geometry(new Vector(0, .92, LANE_DEPTH), UPRIGHT,
      new Vector(.37, .71, .31), new Vector(3.2, .8, LANE_DEPTH), UPRIGHT, ARTIST_SEED);
  private static final List<Joint> RIG = List.of(
      new Joint(-1, new Vector(0, 0, 0), 0, 0),
      new Joint(0, new Vector(0, .85, 0), .12, 1.65));
  // 作者设计同一局部连续轨迹：轻触、回扫破碎、穿过已离场的道具，再命中练习关节。
  // 这里的拍号是原创轨迹的局部采样编号，不是原版动作帧或新增战斗伤害。
  private static final List<Control> SWEEPS = List.of(
      new Control(FIRST_TICK, LEFT, RIGHT, 2),
      new Control(SECOND_TICK, RIGHT, LEFT, 9),
      new Control(CLEARANCE_TICK, LEFT, TURN, 2),
      new Control(FOLLOW_THROUGH_TICK, TURN, FOLLOW_THROUGH, 9));
  private static final String LAYOUT_DIGEST = computeLayoutDigest();

  private TrainingLabLayout() {}

  static String layoutDigest() {
    return LAYOUT_DIGEST;
  }

  static int jointCount() {
    return RIG.size();
  }

  static void checkFrameCount(int count) {
    if (count != SWEEPS.size()) {
      throw new IllegalArgumentException("Expected exactly " + SWEEPS.size() + " frames");
    }
  }

  static void checkShardCount(int count) {
    if (count != EXPECTED_SHARDS) {
      throw new IllegalArgumentException("Expected exactly " + EXPECTED_SHARDS + " shards");
    }
  }

  static void checkRecordedFrame(int index, long tick, int kind, int joint, int pieces) {
    boolean valid = switch (index) {
      case 0 -> tick == FIRST_TICK && kind == Kind.PROP.ordinal() && pieces == 0;
      case 1 -> tick == SECOND_TICK && kind == Kind.PROP.ordinal() && pieces == EXPECTED_SHARDS;
      case 2 -> tick == CLEARANCE_TICK && kind == Kind.MISS.ordinal() && pieces == EXPECTED_SHARDS;
      case 3 -> tick == FOLLOW_THROUGH_TICK && kind == Kind.RIG.ordinal()
          && joint == 1 && pieces == EXPECTED_SHARDS;
      default -> false;
    };
    if (!valid) {
      throw new IllegalArgumentException("Unexpected authored scene contact sequence");
    }
  }

  static double checkClosedManifoldVolume(List<Vector> points, List<Face> faces) {
    HashSet<Long> halfEdges = new HashSet<>(faces.size() * 4);
    double signedVolume = 0.0;
    for (Face face : faces) {
      addDirectedHalfEdge(halfEdges, face.a(), face.b());
      addDirectedHalfEdge(halfEdges, face.b(), face.c());
      addDirectedHalfEdge(halfEdges, face.c(), face.a());
      signedVolume += determinant(points, face) / 6.0;
    }
    for (long edge : halfEdges) {
      int from = (int) (edge >>> 32);
      int to = (int) edge;
      if (!halfEdges.contains(halfEdgeKey(to, from))) {
        throw new IllegalArgumentException("Open or non-oriented manifold shard");
      }
    }
    if (!Double.isFinite(signedVolume) || signedVolume <= 0.0) {
      throw new IllegalArgumentException("Non-positive oriented shard volume");
    }
    return signedVolume;
  }

  static void checkTotalShardVolume(double totalVolume) {
    double expectedVolume = 8.0 * LAB.half().x() * LAB.half().y() * LAB.half().z();
    double relError = Math.abs(totalVolume - expectedVolume) / expectedVolume;
    if (!Double.isFinite(totalVolume) || relError >= VOLUME_REL_TOLERANCE) {
      throw new IllegalArgumentException("Authored scene total shard volume mismatch");
    }
  }

  static void checkContact(int kind, int joint, int pieces, int prevPieces, int shardCount) {
    if (kind < 0 || kind > 3) {
      throw new IllegalArgumentException("invalid contact kind");
    }
    if (joint < -1 || joint >= RIG.size()) {
      throw new IllegalArgumentException("joint index out of bounds");
    }
    if (kind == 2 && joint < 0) {
      throw new IllegalArgumentException("rig contact requires non-negative joint");
    }
    if (pieces < 0 || pieces > shardCount || pieces < prevPieces) {
      throw new IllegalArgumentException("frame pieces invalid");
    }
  }

  static void checkFace(int a, int b, int c, int vertexCount) {
    if (a < 0 || a >= vertexCount || b < 0 || b >= vertexCount || c < 0 || c >= vertexCount) {
      throw new IllegalArgumentException("face index out of bounds");
    }
    if (a == b || b == c || a == c) {
      throw new IllegalArgumentException("duplicate vertex index in face");
    }
  }

  static double finite(double value, String label) {
    if (!Double.isFinite(value)) {
      throw new IllegalArgumentException("non-finite value: " + label);
    }
    return value == 0.0 ? 0.0 : value;
  }

  private static String computeLayoutDigest() {
    var canonical = new StringBuilder(512);
    appendGeometry(canonical, LAB);
    canonical.append("|rig:").append(RIG.size());
    for (Joint joint : RIG) {
      canonical.append(';').append(joint.parent()).append(',');
      appendVector(canonical, joint.point());
      canonical.append(',').append(canonDouble(joint.radius()))
          .append(',').append(canonDouble(joint.inverseInertia()));
    }
    canonical.append("|sweeps:").append(SWEEPS.size());
    for (Control sweep : SWEEPS) {
      canonical.append(';').append(sweep.tick()).append(',');
      appendVector(canonical, sweep.from());
      canonical.append(',');
      appendVector(canonical, sweep.to());
      canonical.append(',').append(canonDouble(sweep.impulse()));
    }
    return sha256Hex(canonical.toString());
  }

  static String sha256Hex(String input) {
    try {
      byte[] digest = MessageDigest.getInstance("SHA-256")
          .digest(input.getBytes(StandardCharsets.UTF_8));
      return HexFormat.of().formatHex(digest);
    } catch (NoSuchAlgorithmException missing) {
      throw new IllegalStateException("SHA-256 unavailable", missing);
    }
  }

  private static void appendGeometry(StringBuilder out, Geometry lab) {
    out.append("lab:");
    appendVector(out, lab.center());
    out.append(',');
    appendRotation(out, lab.attitude());
    out.append(',');
    appendVector(out, lab.half());
    out.append(',');
    appendVector(out, lab.rigOrigin());
    out.append(',');
    appendRotation(out, lab.rigAttitude());
    out.append(',').append(lab.seed());
  }

  private static void appendVector(StringBuilder out, Vector v) {
    out.append(canonDouble(v.x())).append(',')
        .append(canonDouble(v.y())).append(',')
        .append(canonDouble(v.z()));
  }

  private static void appendRotation(StringBuilder out, Rotation r) {
    out.append(canonDouble(r.w())).append(',')
        .append(canonDouble(r.x())).append(',')
        .append(canonDouble(r.y())).append(',')
        .append(canonDouble(r.z()));
  }

  private static double canonDouble(double value) {
    return value == 0.0 ? 0.0 : value;
  }

  public static Outcome doubleSlash(ScenePhysics provider) {
    if (provider == null) {
      throw new IllegalArgumentException("ScenePhysics provider must not be null");
    }
    Outcome outcome = provider.evaluate(LAB, RIG, SWEEPS);
    if (outcome == null || outcome.contacts().size() != SWEEPS.size()
        || outcome.shards().size() != EXPECTED_SHARDS) {
      throw new IllegalStateException("Incomplete authored scene; expected 4 contacts and 20 shards");
    }
    verifyContacts(outcome.contacts());
    verifyRigTorque(outcome.contacts().getLast());
    verifyShards(outcome.shards());
    return outcome;
  }

  private static void verifyContacts(List<Contact> contacts) {
    try {
      for (int i = 0; i < contacts.size(); i++) {
        Contact c = contacts.get(i);
        checkRecordedFrame(i, c.tick(), c.kind().ordinal(), c.joint(), c.fragments());
      }
    } catch (IllegalArgumentException invalid) {
      throw new IllegalStateException(invalid.getMessage(), invalid);
    }
  }

  private static void verifyRigTorque(Contact hit) {
    double inverseInertia = RIG.get(hit.joint()).inverseInertia();
    double ax = hit.point().x() - hit.anchor().x();
    double ay = hit.point().y() - hit.anchor().y();
    double az = hit.point().z() - hit.anchor().z();
    Vector impulse = hit.impulse();
    double tx = ay * impulse.z() - az * impulse.y();
    double ty = az * impulse.x() - ax * impulse.z();
    double tz = ax * impulse.y() - ay * impulse.x();
    if (!Double.isFinite(tx) || !Double.isFinite(ty) || !Double.isFinite(tz)) {
      throw new IllegalStateException("Non-finite authored scene rig torque");
    }
    if (!matchesScaled(hit.torque(), tx, ty, tz, 1.0)
        || !matchesScaled(hit.angularDelta(), tx, ty, tz, inverseInertia)) {
      throw new IllegalStateException("Authored scene rig torque or angularDelta mismatch");
    }
  }

  private static boolean matchesScaled(Vector measured, double tx, double ty, double tz, double scale) {
    return Math.abs(measured.x() - tx * scale) <= TORQUE_TOLERANCE
        && Math.abs(measured.y() - ty * scale) <= TORQUE_TOLERANCE
        && Math.abs(measured.z() - tz * scale) <= TORQUE_TOLERANCE;
  }

  private static void verifyShards(List<Shard> shards) {
    try {
      double totalVolume = 0.0;
      for (Shard shard : shards) {
        totalVolume += checkClosedManifoldVolume(shard.points(), shard.faces());
      }
      checkTotalShardVolume(totalVolume);
    } catch (IllegalArgumentException invalid) {
      throw new IllegalStateException(invalid.getMessage(), invalid);
    }
  }

  private static void addDirectedHalfEdge(HashSet<Long> halfEdges, int from, int to) {
    if (!halfEdges.add(halfEdgeKey(from, to))) {
      throw new IllegalArgumentException("Duplicate directed half-edge in shard");
    }
  }

  private static long halfEdgeKey(int from, int to) {
    return (((long) from) << 32) | (to & 0xffffffffL);
  }

  private static double determinant(List<Vector> points, Face face) {
    Vector a = points.get(face.a());
    Vector b = points.get(face.b());
    Vector c = points.get(face.c());
    return a.x() * (b.y() * c.z() - b.z() * c.y())
        + a.y() * (b.z() * c.x() - b.x() * c.z())
        + a.z() * (b.x() * c.y() - b.y() * c.x());
  }
}
