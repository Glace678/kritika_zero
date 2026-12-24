// 【模块职责】根据已登记门位置和方向给出只读预热建议，不决定移动或传送权限。
// 【上游入口与下游输出】已校验的门表和当前位置 → 有限距离和已声明的资源引用。
// 【线程模型与不变量】加载后快照不可变，不读取地图体，不写玩家或房间状态。
// 【安全修改指南】用普通关卡和同方向不同长度输入核对客户端与服务端建议。
package org.jfzr.physics;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.jfzr.feature.zenith.ZenithPillarHub;

public final class StagePreloadHintService {
  public record Gate(String stage, String sector, String door) {}

  public record Target(Gate gate, String xml, String mapReference) {}

  public record Hint(boolean eligible, double distanceSourceUnits, List<Target> targets) {}

  private record Entry(double x, double z, List<Target> targets) {}

  private final Map<Gate, Entry> gates;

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
    if (!(Double.isFinite(x) && Double.isFinite(z) && Double.isFinite(dx) && Double.isFinite(dz))
        || Math.hypot(dx, dz) == 0) {
      throw new IllegalArgumentException("finite position and nonzero heading required");
    }
    var e = gates.get(key);
    if (e == null) {
      return new Hint(false, Double.POSITIVE_INFINITY, List.of());
    }
    double vx = e.x - x, vz = e.z - z, distance = Math.hypot(vx, vz);
    if (!Double.isFinite(distance)) {
      throw new IllegalArgumentException("gate distance exceeds representable range");
    }
    double dot = headingDot(dx, dz, vx, vz, distance);
    boolean eligible = distance < 25. && dot > Math.cos(Math.toRadians(35.));
    return new Hint(eligible, distance, eligible ? e.targets : List.of());
  }

  private static double headingDot(double dx, double dz, double vx, double vz, double distance) {
    if (distance == 0) {
      return 1.0;
    }
    double denominator = Math.hypot(dx, dz) * distance;
    double numerator = dx * vx + dz * vz;
    if (denominator != 0 && Double.isFinite(denominator) && Double.isFinite(numerator)) {
      return numerator / denominator;
    }
    double directionScale = Math.max(Math.abs(dx), Math.abs(dz));
    double gateScale = Math.max(Math.abs(vx), Math.abs(vz));
    dx /= directionScale;
    dz /= directionScale;
    vx /= gateScale;
    vz /= gateScale;
    return (dx * vx + dz * vz) / Math.hypot(dx, dz) / Math.hypot(vx, vz);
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
