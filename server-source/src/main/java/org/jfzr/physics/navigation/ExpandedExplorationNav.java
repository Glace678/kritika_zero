// 【模块职责】读同一份工坊导航投影并按导出的边计算真实往返，不从网格重建缺失边。
// 【上游入口与下游输出】先核对独立配置中的投影哈希和来源哈希，再交给 StageExplorationGuard。
// 【线程模型与不变量】布局不可变；仅支持已验证同高正交的双向地面通道，绝非跳跃许可。
// 【安全修改指南】不把 removed 元数据变成移除授权；改格式先与客户端 ASCII/LF 互验。

package org.jfzr.physics.navigation;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

public final class ExpandedExplorationNav {
  private static final int MAX_BYTES = 1 << 20;
  private static final int MAX_GRID = 64;
  private static final int MAX_WORLD_MM = 1_000_000_000;
  private static final Pattern HASH = Pattern.compile("[0-9a-f]{64}");
  private static final Pattern ID = Pattern.compile("[a-zA-Z0-9_.-]{1,128}");

  private final String stage;
  private final String sector;
  private final Grid grid;
  private final Map<Integer, Integer> floors;
  private final Map<Integer, Set<Integer>> links;

  private record Grid(int width, int height, int step, int originX, int originZ) {}

  public record Cell(int id, long minXmm, long minZmm, int stepMm, int floorMm) {}

  private ExpandedExplorationNav(String stage, String sector, Grid grid, Rows rows) {
    this.stage = stage;
    this.sector = sector;
    this.grid = grid;
    this.floors = Map.copyOf(rows.floors);
    var frozen = new HashMap<Integer, Set<Integer>>();
    rows.links.forEach((id, targets) -> frozen.put(id, Set.copyOf(targets)));
    this.links = Map.copyOf(frozen);
  }

  public static ExpandedExplorationNav load(Path file, String expectedProjection, String expectedSource)
      throws IOException {
    require(HASH.matcher(expectedProjection).matches() && HASH.matcher(expectedSource).matches(),
        "Supply reviewed projection and source SHA-256");
    require(Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS), "Projection must be a regular local file");
    try (var stream = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
      byte[] bytes = stream.readNBytes(MAX_BYTES + 1);
      require(bytes.length <= MAX_BYTES && expectedProjection.equals(sha256(bytes)), "Wrong projection bytes");
      return decode(bytes, expectedSource);
    }
  }

  private static String sha256(byte[] bytes) {
    try {
      return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    } catch (NoSuchAlgorithmException impossible) {
      throw new IllegalStateException("SHA-256 unavailable", impossible);
    }
  }

  private static ExpandedExplorationNav decode(byte[] data, String expectedSource) {
    for (byte value : data) {
      require(value == '\n' || value == '\t' || value >= 32 && value <= 126, "Expected ASCII TSV");
    }
    require(data.length > 0 && data[data.length - 1] == '\n', "Missing final layout newline");
    String[] lines = new String(data, StandardCharsets.US_ASCII).split("\n", -1);
    require(lines.length >= 4 && lines[0].equals("zenith-explore-layout-v1"), "Wrong layout version");
    String[] scope = fields(lines[1], "scope", 4);
    require(ID.matcher(scope[1]).matches() && ID.matcher(scope[2]).matches()
        && expectedSource.equals(scope[3]), "Wrong authored source or scope");
    Grid grid = grid(lines[2]);
    Rows rows = new Rows(grid);
    for (int line = 3; line < lines.length - 1; line++) {
      rows.read(lines[line]);
    }
    rows.complete();
    return new ExpandedExplorationNav(scope[1], scope[2], grid, rows);
  }

  private static Grid grid(String value) {
    String[] row = fields(value, "grid", 6);
    return new Grid(integer(row[1], 1, MAX_GRID), integer(row[2], 1, MAX_GRID),
        integer(row[3], 1000, 2000), integer(row[4], -MAX_WORLD_MM, MAX_WORLD_MM),
        integer(row[5], -MAX_WORLD_MM, MAX_WORLD_MM));
  }

  private static String[] fields(String line, String prefix, int columns) {
    String[] result = line.split("\t", -1);
    require(result.length == columns && result[0].equals(prefix), "Invalid layout row: " + prefix);
    return result;
  }

  private static int integer(String token, int low, int high) {
    int parsed = Integer.parseInt(token);
    require(parsed >= low && parsed <= high && Integer.toString(parsed).equals(token), "Invalid layout integer");
    return parsed;
  }

  private static void require(boolean condition, String error) {
    if (!condition) {
      throw new IllegalArgumentException(error);
    }
  }

  private static final class Rows {
    private final Grid grid;
    private final Map<Integer, Integer> floors = new HashMap<>();
    private final Map<Integer, Set<Integer>> links = new HashMap<>();
    private int previousCell = -1;
    private long previousEdge = -1;
    private String previousWall;
    private int phase;

    Rows(Grid grid) {
      this.grid = grid;
    }

    void read(String line) {
      String key = line.split("\t", 2)[0];
      switch (key) {
        case "cell" -> cell(fields(line, key, 3));
        case "edge" -> edge(fields(line, key, 3));
        case "removed" -> wall(fields(line, key, 2)[1]);
        default -> throw new IllegalArgumentException("Unknown layout row");
      }
    }

    private void cell(String[] row) {
      int id = integer(row[1], 0, grid.width * grid.height - 1);
      require(phase == 0 && id > previousCell, "Cells must be sorted and unique");
      floors.put(id, integer(row[2], -MAX_WORLD_MM, MAX_WORLD_MM));
      previousCell = id;
    }

    private void edge(String[] row) {
      int maximum = grid.width * grid.height - 1;
      int from = integer(row[1], 0, maximum), to = integer(row[2], 0, maximum);
      long order = (long) from * (maximum + 1) + to;
      require(phase < 2 && order > previousEdge, "Edges must be sorted and unique");
      int dx = Math.abs(from % grid.width - to % grid.width);
      int dz = Math.abs(from / grid.width - to / grid.width);
      require(dx + dz == 1 && floors.containsKey(from) && floors.get(from).equals(floors.get(to)),
          "Edge must connect two present orthogonal cells at identical floor");
      links.computeIfAbsent(from, ignored -> new HashSet<>()).add(to);
      previousEdge = order;
      phase = 1;
    }

    private void wall(String id) {
      require(ID.matcher(id).matches() && (previousWall == null || previousWall.compareTo(id) < 0),
          "Removed-wall labels must be sorted and unique");
      previousWall = id;
      phase = 2;
    }

    void complete() {
      require(!floors.isEmpty(), "Missing walkable cells");
      for (var entry : links.entrySet()) {
        for (int to : entry.getValue()) {
          require(links.getOrDefault(to, Set.of()).contains(entry.getKey()), "Missing return edge");
        }
      }
    }
  }

  public String stage() {
    return stage;
  }

  public String sector() {
    return sector;
  }

  public int cellAt(double xMm, double zMm) {
    if (!Double.isFinite(xMm) || !Double.isFinite(zMm)) {
      return -1;
    }
    long minX = grid.originX;
    long maxX = minX + (long) grid.width * grid.step;
    long minZ = grid.originZ;
    long maxZ = minZ + (long) grid.height * grid.step;
    if (!(xMm >= (double) minX && xMm < (double) maxX && zMm >= (double) minZ && zMm < (double) maxZ)) {
      return -1;
    }
    long fx = (long) Math.floor(xMm);
    long fz = (long) Math.floor(zMm);
    int col = (int) Math.floorDiv(fx - minX, grid.step);
    int row = (int) Math.floorDiv(fz - minZ, grid.step);
    int id = row * grid.width + col;
    return floors.containsKey(id) ? id : -1;
  }

  public List<Cell> cells() {
    return floors.keySet().stream().sorted().map(this::cell).toList();
  }

  private Cell cell(int id) {
    long x = grid.originX + (long) (id % grid.width) * grid.step;
    long z = grid.originZ + (long) (id / grid.width) * grid.step;
    return new Cell(id, x, z, grid.step, floors.get(id));
  }

  public int connectedFrom(int start) {
    if (!floors.containsKey(start)) {
      return 0;
    }
    var visited = new HashSet<Integer>();
    var pending = new ArrayDeque<Integer>();
    visited.add(start);
    pending.add(start);
    while (!pending.isEmpty()) {
      links.getOrDefault(pending.removeFirst(), Set.of()).stream()
          .filter(visited::add).forEach(pending::addLast);
    }
    return visited.size();
  }

  /** Return one shortest path over the supplied edges; empty indicates no authorised route. */
  public List<Integer> route(int start, int finish) {
    if (!floors.containsKey(start) || !floors.containsKey(finish)) {
      return List.of();
    }
    var pending = new ArrayDeque<Integer>();
    var parents = new HashMap<Integer, Integer>();
    parents.put(start, start);
    pending.add(start);
    while (!pending.isEmpty()) {
      int node = pending.removeFirst();
      if (node == finish) {
        return unwind(parents, start, finish);
      }
      for (int target : links.getOrDefault(node, Set.of()).stream().sorted().toList()) {
        if (parents.putIfAbsent(target, node) == null) {
          pending.addLast(target);
        }
      }
    }
    return List.of();
  }

  private static List<Integer> unwind(Map<Integer, Integer> parents, int start, int finish) {
    var path = new ArrayList<Integer>();
    int node = finish;
    while (node != start) {
      path.add(node);
      node = parents.get(node);
    }
    path.add(start);
    return List.copyOf(path.reversed());
  }
}
