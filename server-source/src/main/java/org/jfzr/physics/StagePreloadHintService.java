// 【模块职责】根据已登记门位置和方向给出只读预热建议，不决定移动或传送权限。
// 【上游入口与下游输出】已校验的门表和当前位置 → 有限距离和已声明的资源引用。
// 【线程模型与不变量】门表快照不可变，会话限流表受独立锁保护且有界，不读取地图体，不写玩家或房间状态。
// 【安全修改指南】用普通关卡和同方向不同长度输入核对客户端与服务端建议，并运行 L042StagePreloadHintTest。
package org.jfzr.physics;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import org.jfzr.feature.zenith.ZenithPillarHub;

public final class StagePreloadHintService {
  public static final Hint EMPTY = new Hint(false, Double.POSITIVE_INFINITY, List.of());
  public static final int MAX_TRACKED_SESSIONS = 4096;
  public static final int MAX_REQUESTS_PER_WINDOW = 10;
  public static final long RATE_WINDOW_NANOS = 1_000_000_000L;
  public static final int MAX_LINES = 65_536;
  public static final int MAX_GATES = 16_384;
  public static final int MAX_TARGETS_PER_GATE = 16;
  private static final long MAX_BYTES = 32L * 1024 * 1024;
  private static final Pattern PIN_PATTERN = Pattern.compile("[0-9a-f]{64}");

  public record Gate(String stage, String sector, String door) {}

  public record Target(Gate gate, String xml, String mapReference) {}

  public record Hint(boolean eligible, double distanceSourceUnits, List<Target> targets) {}

  private record Entry(double x, double z, List<Target> targets) {}

  private static final class RateWindow {
    private long windowStartNanos;
    private int count;

    private RateWindow(long nowNanos) {
      this.windowStartNanos = nowNanos;
      this.count = 1;
    }

    private boolean tryAcquire(long nowNanos) {
      long elapsed = nowNanos - windowStartNanos;
      if (elapsed >= RATE_WINDOW_NANOS || elapsed < 0) {
        windowStartNanos = nowNanos;
        count = 1;
        return true;
      }
      if (count >= MAX_REQUESTS_PER_WINDOW) {
        return false;
      }
      count++;
      return true;
    }
  }

  private record GateBuilder(double x, double z, Set<Target> targets) {}

  private final Map<Gate, Entry> gates;
  private final Object rateLock = new Object();
  private final LinkedHashMap<String, RateWindow> rateWindows =
      new LinkedHashMap<>(64, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, RateWindow> eldest) {
          return size() > MAX_TRACKED_SESSIONS;
        }
      };

  private StagePreloadHintService(Map<Gate, Entry> g) {
    gates = Map.copyOf(g);
  }

  public static StagePreloadHintService load(Path tsv, String pin) throws Exception {
    byte[] bytes = readVerifiedBytes(tsv, pin);
    var map = new HashMap<Gate, GateBuilder>();
    try (var lines =
        new BufferedReader(new StringReader(new String(bytes, StandardCharsets.UTF_8)))) {
      if (!"P18_STAGE_GATE_HINTS_V1".equals(lines.readLine())) {
        throw new IOException("Not a Stage hint table");
      }
      int lineCount = 0;
      for (String row; (row = lines.readLine()) != null; ) {
        if (++lineCount > MAX_LINES) {
          throw new IllegalArgumentException("Stage hint table exceeds max lines");
        }
        if (row.isEmpty()) {
          continue;
        }
        add(map, row);
      }
    }
    var built = new HashMap<Gate, Entry>(map.size());
    map.forEach((g, e) -> built.put(g, new Entry(e.x, e.z, List.copyOf(e.targets))));
    return new StagePreloadHintService(built);
  }

  private static byte[] readVerifiedBytes(Path tsv, String pin) throws Exception {
    if (tsv == null) {
      throw new IllegalArgumentException("Stage hint table path required");
    }
    if (pin == null || !PIN_PATTERN.matcher(pin).matches()) {
      throw new IllegalArgumentException("Stage hint table SHA-256 pin must be 64 lowercase hex");
    }
    Path normalized = tsv.toAbsolutePath().normalize();
    if (!Files.isRegularFile(normalized, LinkOption.NOFOLLOW_LINKS)
        || !normalized.equals(normalized.toRealPath())) {
      throw new IOException("Stage hint table must be a regular physical file");
    }
    if (Files.size(normalized) > MAX_BYTES) {
      throw new IOException("Stage hint table too large");
    }
    byte[] bytes = Files.readAllBytes(normalized);
    if (bytes.length > MAX_BYTES) {
      throw new IOException("Stage hint table too large");
    }
    String hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    if (!MessageDigest.isEqual(
        hash.getBytes(StandardCharsets.US_ASCII), pin.getBytes(StandardCharsets.US_ASCII))) {
      throw new IOException("Stage hint table SHA-256 mismatch");
    }
    return bytes;
  }

  private static void add(Map<Gate, GateBuilder> map, String row) throws IOException {
    var f = row.split("\t", -1);
    if (f.length != 10) {
      throw new IOException("Stage hint column count");
    }
    var from = new Gate(validateGateField(f[0]), validateGateField(f[1]), validateGateField(f[2]));
    double x = Double.parseDouble(f[3]), z = Double.parseDouble(f[4]);
    if (!Double.isFinite(x) || !Double.isFinite(z)) {
      throw new IOException("Non-finite source gate");
    }
    var to = new Gate(validateGateField(f[5]), validateGateField(f[6]), validateGateField(f[7]));
    String xml = validateRelativeAssetPath(f[8], ".xml", "xml");
    String mapReference = validateRelativeAssetPath(f[9], ".exportedmap", "mapReference");
    var cursor = map.get(from);
    if (cursor == null) {
      if (map.size() >= MAX_GATES) {
        throw new IllegalArgumentException("Stage hint table exceeds max gates");
      }
      cursor = new GateBuilder(x, z, new LinkedHashSet<>());
      map.put(from, cursor);
    } else if (cursor.x != x || cursor.z != z) {
      throw new IOException("Ambiguous source coordinates");
    }
    var target = new Target(to, xml, mapReference);
    if (!cursor.targets.contains(target) && cursor.targets.size() >= MAX_TARGETS_PER_GATE) {
      throw new IllegalArgumentException("Stage hint gate exceeds max targets");
    }
    cursor.targets.add(target);
  }

  private static String validateGateField(String value) {
    if (value == null || value.isEmpty() || !value.equals(value.strip())) {
      throw new IllegalArgumentException("Stage hint gate field must be non-empty without padding");
    }
    for (int i = 0; i < value.length(); i++) {
      char c = value.charAt(i);
      if (c < 0x20 || c == 0x7f) {
        throw new IllegalArgumentException("Stage hint gate field contains control character");
      }
    }
    return value;
  }

  private static String validateRelativeAssetPath(String value, String suffix, String fieldName) {
    if (value == null || value.isEmpty() || !value.equals(value.strip())) {
      throw new IllegalArgumentException("Stage hint " + fieldName + " must be non-empty");
    }
    if (value.startsWith("/") || value.indexOf(':') >= 0) {
      throw new IllegalArgumentException("Stage hint " + fieldName + " must be a relative path");
    }
    for (int i = 0; i < value.length(); i++) {
      char c = value.charAt(i);
      if (c < 0x20 || c == 0x7f || c == '\\') {
        throw new IllegalArgumentException("Stage hint " + fieldName + " contains forbidden char");
      }
    }
    String[] segments = value.split("/", -1);
    for (String seg : segments) {
      if (seg.isEmpty() || ".".equals(seg) || "..".equals(seg)) {
        throw new IllegalArgumentException("Stage hint " + fieldName + " contains invalid segment");
      }
    }
    String fileName = segments[segments.length - 1];
    if (!fileName.endsWith(suffix) || fileName.length() <= suffix.length()) {
      throw new IllegalArgumentException("Stage hint " + fieldName + " must end with " + suffix);
    }
    String baseName = fileName.substring(0, fileName.length() - suffix.length());
    if (baseName.isBlank() || ".".equals(baseName) || "..".equals(baseName)) {
      throw new IllegalArgumentException("Stage hint " + fieldName + " must have valid basename");
    }
    return value;
  }

  public Hint suggest(Gate key, double x, double z, double dx, double dz) {
    if (key == null
        || !(Double.isFinite(x) && Double.isFinite(z) && Double.isFinite(dx) && Double.isFinite(dz))
        || (dx == 0.0 && dz == 0.0)) {
      return EMPTY;
    }
    var e = gates.get(key);
    if (e == null) {
      return EMPTY;
    }
    double vx = e.x - x, vz = e.z - z, distance = Math.hypot(vx, vz);
    if (!Double.isFinite(distance)) {
      return EMPTY;
    }
    double dot = headingDot(dx, dz, vx, vz, distance);
    boolean eligible = distance < 25. && dot > Math.cos(Math.toRadians(35.));
    return eligible ? new Hint(true, distance, e.targets) : EMPTY;
  }

  public Hint suggestAuthorized(
      String sessionId,
      String activeStage,
      Set<String> allowedStages,
      Gate key,
      double x,
      double z,
      double dx,
      double dz,
      long nowNanos) {
    if (sessionId == null || sessionId.isBlank() || key == null) {
      return EMPTY;
    }
    if (!isStageAuthorized(key.stage(), activeStage, allowedStages)) {
      return EMPTY;
    }
    if (!allowSession(sessionId, nowNanos)) {
      return EMPTY;
    }
    return suggest(key, x, z, dx, dz);
  }

  public int trackedSessionCount() {
    synchronized (rateLock) {
      return rateWindows.size();
    }
  }

  private static boolean isStageAuthorized(
      String requestedStage, String activeStage, Set<String> allowedStages) {
    if (requestedStage == null || requestedStage.isBlank()) {
      return false;
    }
    if (activeStage != null && !activeStage.isBlank() && activeStage.equalsIgnoreCase(requestedStage)) {
      return true;
    }
    if (allowedStages == null) {
      return false;
    }
    for (String allowed : allowedStages) {
      if (allowed != null && !allowed.isBlank() && allowed.equalsIgnoreCase(requestedStage)) {
        return true;
      }
    }
    return false;
  }

  private boolean allowSession(String sessionId, long nowNanos) {
    synchronized (rateLock) {
      RateWindow window = rateWindows.get(sessionId);
      if (window == null) {
        rateWindows.put(sessionId, new RateWindow(nowNanos));
        return true;
      }
      return window.tryAcquire(nowNanos);
    }
  }

  private static double headingDot(double dx, double dz, double vx, double vz, double distance) {
    if (distance == 0) {
      return 1.0;
    }
    // Normalize before multiplying: even finite products can lose a whole direction near zero.
    double directionScale = Math.max(Math.abs(dx), Math.abs(dz));
    double gateScale = Math.max(Math.abs(vx), Math.abs(vz));
    dx /= directionScale;
    dz /= directionScale;
    vx /= gateScale;
    vz /= gateScale;
    double dot = (dx * vx + dz * vz) / (Math.hypot(dx, dz) * Math.hypot(vx, vz));
    return Math.clamp(dot, -1.0, 1.0);
  }

  public static void main(String[] a) throws Exception {
    if (a.length != 9) {
      throw new IllegalArgumentException("table sha stage sector gate x z dx dz");
    }
    var s = ZenithPillarHub.openStagePreloadHints(Path.of(a[0]), a[1]);
    var h =
        s.suggest(
            new Gate(a[2], a[3], a[4]),
            Double.parseDouble(a[5]),
            Double.parseDouble(a[6]),
            Double.parseDouble(a[7]),
            Double.parseDouble(a[8]));
    System.out.println(
        "eligible="
            + h.eligible()
            + "\tdistance="
            + h.distanceSourceUnits()
            + "\ttargets="
            + h.targets().size());
    for (var t : h.targets()) {
      System.out.println(
          t.gate().stage()
              + "\t"
              + t.gate().sector()
              + "\t"
              + t.gate().door()
              + "\t"
              + t.xml()
              + "\t"
              + t.mapReference());
    }
  }
}
