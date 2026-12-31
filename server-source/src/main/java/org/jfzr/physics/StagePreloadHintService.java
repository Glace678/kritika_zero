// 【模块职责】根据已登记门位置和方向给出只读预热建议，不决定移动或传送权限。
// 【上游入口与下游输出】已校验的门表和当前位置 → 有限距离和已声明的资源引用。
// 【线程模型与不变量】门表快照不可变，会话限流表受独立锁保护且有界，不读取地图体，不写玩家或房间状态。
// 【安全修改指南】用普通关卡和同方向不同长度输入核对客户端与服务端建议，并运行 L042StagePreloadHintTest。
package org.jfzr.physics;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jfzr.feature.zenith.ZenithPillarHub;

public final class StagePreloadHintService {
  public static final Hint EMPTY = new Hint(false, Double.POSITIVE_INFINITY, List.of());
  public static final int MAX_TRACKED_SESSIONS = 4096;
  public static final int MAX_REQUESTS_PER_WINDOW = 10;
  public static final long RATE_WINDOW_NANOS = 1_000_000_000L;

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
    if (Files.size(tsv) > 32 * 1024 * 1024) {
      throw new IOException("Stage hint table too large");
    }
    byte[] b = Files.readAllBytes(tsv);
    String hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(b));
    if (!hash.equals(pin)) {
      throw new IOException("Stage hint table SHA-256 mismatch");
    }
    var map = new HashMap<Gate, Entry>();
    try (var lines =
        new java.io.BufferedReader(
            new java.io.StringReader(new String(b, StandardCharsets.UTF_8)))) {
      if (!"P18_STAGE_GATE_HINTS_V1".equals(lines.readLine())) {
        throw new IOException("Not a Stage hint table");
      }
      for (String row; (row = lines.readLine()) != null; ) {
        add(map, row);
      }
    }
    map.replaceAll((g, e) -> new Entry(e.x, e.z, List.copyOf(e.targets)));
    return new StagePreloadHintService(map);
  }

  private static void add(Map<Gate, Entry> map, String row) throws IOException {
    var f = row.split("\t", -1);
    if (f.length != 10) {
      throw new IOException("Stage hint column count");
    }
    var from = new Gate(f[0], f[1], f[2]);
    double x = Double.parseDouble(f[3]), z = Double.parseDouble(f[4]);
    if (!Double.isFinite(x) || !Double.isFinite(z)) {
      throw new IOException("Non-finite source gate");
    }
    var cursor = map.computeIfAbsent(from, k -> new Entry(x, z, new ArrayList<>()));
    if (cursor.x != x || cursor.z != z) {
      throw new IOException("Ambiguous source coordinates");
    }
    cursor.targets.add(new Target(new Gate(f[5], f[6], f[7]), f[8], f[9]));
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
