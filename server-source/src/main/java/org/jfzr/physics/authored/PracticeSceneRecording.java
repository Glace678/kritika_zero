// 【模块职责】只在本机显式开启时记录已付费原创练习的不可变原生场景，并提供带完整性校验的离线导出。
// 【上游入口与下游输出】房间确认结果后交已有后台队列；JFR 和只读转换命令供工坊调阅。
// 【线程模型与不变量】不在房间事件线程序列化、不请求网络、不保留任何账户或角色身份；键序与摘要确定。
// 【安全修改指南】本机自有记录只供表现，禁止接收未付费动作、非有限值、空网格或被篡改的 JFR 载荷。
package org.jfzr.physics.authored;

import static org.jfzr.admin.AdminSupport.check;
import static org.jfzr.physics.authored.TrainingLabLayout.checkFace;
import static org.jfzr.physics.authored.TrainingLabLayout.finite;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.LinkedHashMap;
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
import org.jfzr.physics.authored.ScenePhysics.Face;
import org.jfzr.physics.authored.ScenePhysics.Outcome;
import org.jfzr.physics.authored.ScenePhysics.Shard;
import org.jfzr.physics.authored.ScenePhysics.Vector;

public final class PracticeSceneRecording {
  public static final String EVENT = "org.jfzr.p14.PaidPracticeScene";
  public static final int SCHEMA_VERSION = 1;
  public static final int MAX_FRAMES = 64;
  public static final int MAX_SHARDS = 128;
  public static final int MAX_VERTICES_PER_SHARD = 4096;
  public static final int MAX_FACES_PER_SHARD = 8192;
  private static final String OPERATOR = "paid-practice-scene";
  private static final String SCOPE = "authored local scene";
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

  public static String layoutDigest() {
    return TrainingLabLayout.layoutDigest();
  }

  public static void record(long castId, Outcome outcome) {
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

  public static String payload(long castId, Outcome outcome) {
    check(castId >= 0 && outcome != null, "invalid castId or outcome");
    List<Contact> contacts = outcome.contacts();
    List<Shard> shards = outcome.shards();
    check(!contacts.isEmpty() && contacts.size() <= MAX_FRAMES, "frames count out of bounds");
    check(!shards.isEmpty() && shards.size() <= MAX_SHARDS, "shards count out of bounds");
    List<Map<String, Object>> frames = encodeFrames(contacts, shards.size());
    List<Map<String, Object>> pieces = new ArrayList<>(shards.size());
    for (Shard shard : shards) {
      pieces.add(mesh(shard));
    }
    Map<String, Object> body = canonicalBody(castId, frames, pieces);
    body.put("payloadSha256", TrainingLabLayout.sha256Hex(AdminSupport.json(body)));
    return AdminSupport.json(body);
  }

  private static List<Map<String, Object>> encodeFrames(List<Contact> contacts, int shardCount) {
    List<Map<String, Object>> frames = new ArrayList<>(contacts.size());
    long prevTick = 0;
    int prevPieces = 0;
    for (Contact c : contacts) {
      check(c != null && c.kind() != null, "contact and kind required");
      check(c.tick() > prevTick, "frame tick must strictly increase");
      int kind = c.kind().ordinal();
      TrainingLabLayout.checkContact(kind, c.joint(), c.fragments(), prevPieces, shardCount);
      check(Double.isFinite(c.fraction()), "non-finite fraction");
      checkOptionalVectors(c.point(), c.impulse(), c.torque());
      frames.add(orderedMap("tick", c.tick(), "kind", kind, "joint", c.joint(),
          "pieces", c.fragments(), "anchor", tuple(c.anchor()),
          "angularDelta", tuple(c.angularDelta())));
      prevTick = c.tick();
      prevPieces = c.fragments();
    }
    return frames;
  }

  private static Map<String, Object> mesh(Shard shard) {
    check(shard != null, "shard is required");
    List<Vector> points = shard.points();
    List<Face> faces = shard.faces();
    check(!points.isEmpty() && points.size() <= MAX_VERTICES_PER_SHARD, "shard vertices out of bounds");
    check(!faces.isEmpty() && faces.size() <= MAX_FACES_PER_SHARD, "shard faces out of bounds");
    double weight = 1.0 / points.size();
    double x = 0, y = 0, z = 0;
    for (Vector p : points) {
      check(p != null, "shard vertex required");
      x += weight * finite(p.x(), "vertex.x");
      y += weight * finite(p.y(), "vertex.y");
      z += weight * finite(p.z(), "vertex.z");
    }
    Vector origin = new Vector(finite(x, "origin.x"), finite(y, "origin.y"), finite(z, "origin.z"));
    List<List<Double>> offsets = new ArrayList<>(points.size());
    for (Vector p : points) {
      offsets.add(List.of(finite(p.x() - origin.x(), "offset.x"),
          finite(p.y() - origin.y(), "offset.y"), finite(p.z() - origin.z(), "offset.z")));
    }
    List<List<Integer>> triangles = new ArrayList<>(faces.size());
    for (Face face : faces) {
      check(face != null, "shard face required");
      checkFace(face.a(), face.b(), face.c(), points.size());
      triangles.add(List.of(face.a(), face.b(), face.c()));
    }
    // 原网格已在作者坐标内；单位变换仅为保存局部坐标，不是观测到的姿态。
    return orderedMap("position", tuple(origin), "rotation", BASIS,
        "positions", offsets, "triangles", triangles);
  }

  private static void checkOptionalVectors(Vector... vectors) {
    for (Vector value : vectors) {
      if (value != null) {
        tuple(value);
      }
    }
  }

  private static List<Double> tuple(Vector value) {
    check(value != null, "vector is required");
    return List.of(finite(value.x(), "vec.x"), finite(value.y(), "vec.y"), finite(value.z(), "vec.z"));
  }

  private static Map<String, Object> canonicalBody(
      long castId, List<Map<String, Object>> frames, List<Map<String, Object>> shards) {
    return orderedMap("schemaVersion", SCHEMA_VERSION, "layoutDigest", TrainingLabLayout.layoutDigest(),
        "operator", OPERATOR, "scope", SCOPE, "castId", castId, "frames", frames, "shards", shards);
  }

  private static Map<String, Object> orderedMap(Object... kv) {
    Map<String, Object> map = new LinkedHashMap<>(kv.length / 2);
    for (int i = 0; i < kv.length; i += 2) {
      map.put((String) kv[i], kv[i + 1]);
    }
    return map;
  }

  public static String verifyPayload(long expectedCastId, String rawJson) {
    check(expectedCastId >= 0, "castId must be non-negative");
    check(rawJson != null && !rawJson.isEmpty() && rawJson.length() <= MAX_PAYLOAD, "payload size invalid");
    Map<String, Object> root = new JsonReader(rawJson).parseRoot();
    check(root.size() == 8, "unexpected top-level field count");
    check(asInt(root.get("schemaVersion"), "schemaVersion") == SCHEMA_VERSION, "unsupported schemaVersion");
    check(TrainingLabLayout.layoutDigest().equals(root.get("layoutDigest")), "layoutDigest mismatch");
    check(OPERATOR.equals(root.get("operator")), "invalid operator");
    check(SCOPE.equals(root.get("scope")), "invalid scope");
    long castId = asLong(root.get("castId"), "castId");
    check(castId == expectedCastId, "castId mismatch");
    String claimedSha = asSha256(root.get("payloadSha256"));
    List<Map<String, Object>> shards = verifyShards(root.get("shards"));
    List<Map<String, Object>> frames = verifyFrames(root.get("frames"), shards.size());
    Map<String, Object> body = canonicalBody(castId, frames, shards);
    String recomputed = TrainingLabLayout.sha256Hex(AdminSupport.json(body));
    check(MessageDigest.isEqual(recomputed.getBytes(StandardCharsets.UTF_8),
        claimedSha.getBytes(StandardCharsets.UTF_8)), "payloadSha256 mismatch");
    body.put("payloadSha256", recomputed);
    return AdminSupport.json(body);
  }

  private static List<Map<String, Object>> verifyFrames(Object raw, int shardCount) {
    List<Object> items = asList(raw, "frames");
    check(!items.isEmpty() && items.size() <= MAX_FRAMES, "frames count out of bounds");
    List<Map<String, Object>> out = new ArrayList<>(items.size());
    long prevTick = 0;
    int prevPieces = 0;
    for (Object item : items) {
      Map<String, Object> m = asObj(item, "frame");
      check(m.size() == 6, "unexpected frame field count");
      long tick = asLong(m.get("tick"), "frame.tick");
      check(tick > prevTick, "frame tick must strictly increase");
      int kind = asInt(m.get("kind"), "frame.kind");
      int joint = asInt(m.get("joint"), "frame.joint");
      int pieces = asInt(m.get("pieces"), "frame.pieces");
      TrainingLabLayout.checkContact(kind, joint, pieces, prevPieces, shardCount);
      out.add(orderedMap("tick", tick, "kind", kind, "joint", joint, "pieces", pieces,
          "anchor", readVec3(m.get("anchor"), "anchor"),
          "angularDelta", readVec3(m.get("angularDelta"), "angularDelta")));
      prevTick = tick;
      prevPieces = pieces;
    }
    return out;
  }

  private static List<Map<String, Object>> verifyShards(Object raw) {
    List<Object> items = asList(raw, "shards");
    check(!items.isEmpty() && items.size() <= MAX_SHARDS, "shards count out of bounds");
    List<Map<String, Object>> out = new ArrayList<>(items.size());
    for (Object item : items) {
      Map<String, Object> m = asObj(item, "shard");
      check(m.size() == 4, "unexpected shard field count");
      List<Double> pos = readVec3(m.get("position"), "position");
      List<Object> rot = asList(m.get("rotation"), "rotation");
      check(rot.size() == 4, "rotation must have 4 elements");
      for (int i = 0; i < 4; i++) {
        check(asInt(rot.get(i), "rotation") == BASIS.get(i), "unexpected rotation");
      }
      List<Object> rawPts = asList(m.get("positions"), "positions");
      check(!rawPts.isEmpty() && rawPts.size() <= MAX_VERTICES_PER_SHARD, "shard vertices out of bounds");
      List<List<Double>> pts = new ArrayList<>(rawPts.size());
      for (Object pt : rawPts) {
        pts.add(readVec3(pt, "positions"));
      }
      List<List<Integer>> tris = readTriangles(m.get("triangles"), pts.size());
      out.add(orderedMap("position", pos, "rotation", BASIS, "positions", pts, "triangles", tris));
    }
    return out;
  }

  private static List<List<Integer>> readTriangles(Object raw, int vertexCount) {
    List<Object> list = asList(raw, "triangles");
    check(!list.isEmpty() && list.size() <= MAX_FACES_PER_SHARD, "shard faces out of bounds");
    List<List<Integer>> out = new ArrayList<>(list.size());
    for (Object item : list) {
      List<Object> tri = asList(item, "triangle");
      check(tri.size() == 3, "triangle must have 3 indices");
      int a = asInt(tri.get(0), "tri.a"), b = asInt(tri.get(1), "tri.b"), c = asInt(tri.get(2), "tri.c");
      checkFace(a, b, c, vertexCount);
      out.add(List.of(a, b, c));
    }
    return out;
  }

  private static List<Double> readVec3(Object raw, String label) {
    List<Object> list = asList(raw, label);
    check(list.size() == 3, label + " must have 3 numbers");
    return List.of(asDouble(list.get(0), label), asDouble(list.get(1), label), asDouble(list.get(2), label));
  }

  public static String exportRecording(Path path) throws IOException {
    check(Files.isRegularFile(path) && Files.size(path) <= MAX_RECORDING,
        "Expected a local recording no larger than 64 MiB.");
    boolean found = false;
    long latestCastId = -1;
    String latest = null;
    try (var recording = new RecordingFile(path)) {
      while (recording.hasMoreEvents()) {
        var row = recording.readEvent();
        if (EVENT.equals(row.getEventType().getName())) {
          check(row.hasField("castId") && row.hasField("geometry"), "malformed recording event");
          found = true;
          latestCastId = row.getLong("castId");
          latest = row.getString("geometry");
        }
      }
    }
    if (!found || latest == null) {
      throw new IllegalStateException("No captured paid exercise scene.");
    }
    check(latest.length() <= MAX_PAYLOAD, "Recorded geometry exceeds 512 KiB limit.");
    return verifyPayload(latestCastId, latest);
  }

  public static void main(String[] args) throws Exception {
    check(args.length == 1, "Select one authored local .jfr recording.");
    System.out.println(exportRecording(Path.of(args[0])));
  }

  private static String asSha256(Object raw) {
    check(raw instanceof String s && s.length() == 64, "invalid payloadSha256");
    String value = (String) raw;
    for (int i = 0; i < 64; i++) {
      char c = value.charAt(i);
      check((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f'), "invalid payloadSha256 hex");
    }
    return value;
  }

  private static long asLong(Object raw, String label) {
    check(raw instanceof Long, label + " must be integer");
    return (Long) raw;
  }

  private static int asInt(Object raw, String label) {
    long value = asLong(raw, label);
    check(value >= Integer.MIN_VALUE && value <= Integer.MAX_VALUE, label + " int overflow");
    return (int) value;
  }

  private static double asDouble(Object raw, String label) {
    check(raw instanceof Number, label + " must be number");
    return finite(((Number) raw).doubleValue(), label);
  }

  @SuppressWarnings("unchecked")
  private static Map<String, Object> asObj(Object raw, String label) {
    check(raw instanceof Map<?, ?>, label + " must be object");
    return (Map<String, Object>) raw;
  }

  @SuppressWarnings("unchecked")
  private static List<Object> asList(Object raw, String label) {
    check(raw instanceof List<?>, label + " must be array");
    return (List<Object>) raw;
  }

  private static final class JsonReader {
    private static final int MAX_DEPTH = 16;
    private final String text;
    private int pos;

    JsonReader(String text) {
      this.text = text;
    }

    Map<String, Object> parseRoot() {
      skipWs();
      Map<String, Object> root = readObj(0);
      skipWs();
      check(pos == text.length(), "trailing JSON content");
      return root;
    }

    private Object readVal(int depth) {
      check(depth <= MAX_DEPTH, "JSON nesting too deep");
      skipWs();
      check(pos < text.length(), "unexpected end of JSON");
      return switch (text.charAt(pos)) {
        case '{' -> readObj(depth + 1);
        case '[' -> readArr(depth + 1);
        case '"' -> readStr();
        default -> readNum();
      };
    }

    private Map<String, Object> readObj(int depth) {
      expect('{');
      Map<String, Object> map = new LinkedHashMap<>();
      skipWs();
      if (take('}')) {
        return map;
      }
      while (true) {
        skipWs();
        String key = readStr();
        skipWs();
        expect(':');
        check(!map.containsKey(key), "duplicate JSON key: " + key);
        map.put(key, readVal(depth));
        skipWs();
        if (take('}')) {
          return map;
        }
        expect(',');
      }
    }

    private List<Object> readArr(int depth) {
      expect('[');
      List<Object> list = new ArrayList<>();
      skipWs();
      if (take(']')) {
        return list;
      }
      while (true) {
        list.add(readVal(depth));
        skipWs();
        if (take(']')) {
          return list;
        }
        expect(',');
      }
    }

    private String readStr() {
      expect('"');
      var out = new StringBuilder();
      while (pos < text.length()) {
        char c = text.charAt(pos++);
        if (c == '"') {
          return out.toString();
        }
        if (c == '\\') {
          out.append(readEsc());
        } else {
          check(c >= 0x20, "unescaped control character");
          out.append(c);
        }
      }
      throw new IllegalArgumentException("unterminated JSON string");
    }

    private char readEsc() {
      check(pos < text.length(), "unterminated escape");
      char e = text.charAt(pos++);
      if (e == 'u') {
        check(pos + 4 <= text.length(), "truncated unicode escape");
        int code = Integer.parseInt(text, pos, pos + 4, 16);
        pos += 4;
        return (char) code;
      }
      return switch (e) {
        case '"', '\\', '/' -> e;
        case 'b' -> '\b';
        case 'f' -> '\f';
        case 'n' -> '\n';
        case 'r' -> '\r';
        case 't' -> '\t';
        default -> throw new IllegalArgumentException("invalid escape");
      };
    }

    private Number readNum() {
      int start = pos;
      take('-');
      readDigits(true);
      boolean floating = take('.');
      if (floating) {
        readDigits(false);
      }
      if (take('e') || take('E')) {
        floating = true;
        if (!take('+')) {
          take('-');
        }
        readDigits(false);
      }
      String token = text.substring(start, pos);
      if (floating) {
        return finite(Double.parseDouble(token), "json.number");
      }
      return Long.parseLong(token);
    }

    private void readDigits(boolean leading) {
      check(pos < text.length() && text.charAt(pos) >= '0' && text.charAt(pos) <= '9', "expected digit");
      char first = text.charAt(pos++);
      if (leading && first == '0') {
        check(pos == text.length() || text.charAt(pos) < '0' || text.charAt(pos) > '9', "leading zero");
        return;
      }
      while (pos < text.length() && text.charAt(pos) >= '0' && text.charAt(pos) <= '9') {
        pos++;
      }
    }

    private void skipWs() {
      while (pos < text.length() && text.charAt(pos) <= ' ') {
        char c = text.charAt(pos++);
        check(c == ' ' || c == '\t' || c == '\r' || c == '\n', "control char");
      }
    }

    private boolean take(char expected) {
      if (pos < text.length() && text.charAt(pos) == expected) {
        pos++;
        return true;
      }
      return false;
    }

    private void expect(char expected) {
      check(take(expected), "expected '" + expected + "'");
    }
  }
}
