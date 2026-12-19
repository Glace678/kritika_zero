// 【模块职责】只在本机显式开启时记录已付费原创练习的不可变原生场景。
// 【上游入口与下游输出】房间确认结果后交已有后台队列；JFR 和只读转换命令供工坊调阅。
// 【线程模型与不变量】不在房间事件线程序列化、不请求网络、不保留任何账户或角色身份。
// 【安全修改指南】本机自有记录只供表现，禁止接收未付费动作和猜测原版关节姿态。
package org.jfzr.physics.authored;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import jdk.jfr.Category;
import jdk.jfr.Enabled;
import jdk.jfr.Event;
import jdk.jfr.Label;
import jdk.jfr.Name;
import jdk.jfr.StackTrace;
import jdk.jfr.consumer.RecordingFile;
import org.jfzr.admin.AdminSupport;
import org.jfzr.physics.authored.ScenePhysics.Contact;
import org.jfzr.physics.authored.ScenePhysics.Outcome;
import org.jfzr.physics.authored.ScenePhysics.Shard;
import org.jfzr.physics.authored.ScenePhysics.Vector;

public final class PracticeSceneRecording {
  public static final String EVENT = "org.jfzr.p14.PaidPracticeScene";
  private static final int MAX_RECORDING = 64 * 1024 * 1024;
  private static final int MAX_PAYLOAD = 512 * 1024;
  private static final List<Integer> BASIS = List.of(1, 0, 0, 0);

  @Name(EVENT)
  @Label("Accepted authored practice scene")
  @Category({"Kritika", "Local authored practice"})
  @Enabled(false)
  @StackTrace(false)
  private static final class Capture extends Event {
    @Label("Local cast sequence")
    long castId;

    @Label("Authored local geometry")
    String geometry;
  }

  private PracticeSceneRecording() {}

  static void record(long castId, Outcome outcome) {
    var event = new Capture();
    if (!event.isEnabled()) {
      return;
    }
    String body = payload(castId, outcome);
    if (body.length() > MAX_PAYLOAD) {
      return;
    }
    event.castId = castId;
    event.geometry = body;
    event.commit();
  }

  private static String payload(long castId, Outcome outcome) {
    var frames = outcome.contacts().stream().map(PracticeSceneRecording::frame).toList();
    var pieces = outcome.shards().stream().map(PracticeSceneRecording::mesh).toList();
    return AdminSupport.json(Map.of("operator", "paid-practice-scene", "scope", "authored local scene",
        "castId", castId, "frames", frames, "shards", pieces));
  }

  private static Map<String, Object> frame(Contact contact) {
    int kind = switch (contact.kind()) {
      case MISS -> 0;
      case PROP -> 1;
      case RIG -> 2;
      case UNCERTAIN -> 3;
    };
    return Map.of("tick", contact.tick(), "kind", kind, "joint", contact.joint(),
        "pieces", contact.fragments(), "anchor", tuple(contact.anchor()),
        "angularDelta", tuple(contact.angularDelta()));
  }

  private static Map<String, Object> mesh(Shard shard) {
    double weight = 1.0 / shard.points().size();
    double x = 0;
    double y = 0;
    double z = 0;
    for (var point : shard.points()) {
      x += weight * point.x();
      y += weight * point.y();
      z += weight * point.z();
    }
    var origin = new Vector(x, y, z);
    var offsets = shard.points().stream().map(point -> centered(point, origin)).toList();
    var triangles = shard.faces().stream().map(face -> List.of(face.a(), face.b(), face.c())).toList();
    // 原网格已在作者坐标内；单位变换仅为保存局部坐标，不是观测到的姿态。
    return Map.of("position", tuple(origin), "rotation", BASIS, "positions", offsets, "triangles", triangles);
  }

  private static List<Double> centered(Vector point, Vector origin) {
    return List.of(point.x() - origin.x(), point.y() - origin.y(), point.z() - origin.z());
  }

  private static List<Double> tuple(Vector value) {
    return List.of(value.x(), value.y(), value.z());
  }

  public static void main(String[] args) throws Exception {
    if (args.length != 1) {
      throw new IllegalArgumentException("Select one authored local .jfr recording.");
    }
    Path path = Path.of(args[0]);
    if (!Files.isRegularFile(path) || Files.size(path) > MAX_RECORDING) {
      throw new IllegalArgumentException("Expected a local recording no larger than 64 MiB.");
    }
    String latest = null;
    try (var recording = new RecordingFile(path)) {
      while (recording.hasMoreEvents()) {
        var row = recording.readEvent();
        if (EVENT.equals(row.getEventType().getName())) {
          latest = row.getString("geometry");
        }
      }
    }
    if (latest == null || latest.length() > MAX_PAYLOAD) {
      throw new IllegalStateException("No captured paid exercise scene.");
    }
    System.out.println(latest);
  }
}
