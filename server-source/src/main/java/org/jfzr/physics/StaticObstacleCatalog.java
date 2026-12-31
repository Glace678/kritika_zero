// 【模块职责】按地图名加载并缓存只读静态障碍物 AABB 目录，按阈值预建可共享宽相 BVH。
// 【上游入口与下游输出】ServerPhysicsWorld 经系统属性按地图查询；复用 WaterZoneJsonCursor 解析 JSON。
// 【线程模型与不变量】目录与 LegacySweptScene 全程不可变可跨房间共享；按 realPath+mtime+size 同步缓存。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更格式或校验后运行 StageProjectileRangeAndLosRegression 与 PhysicsAuthorityRegressionTest。

package org.jfzr.physics;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.jfzr.physics.SweptColliderCCD.Box;
import org.jfzr.physics.geometry.LegacySweptScene;

/**
 * Read-only map-indexed static AABB obstacle catalog loaded from JSON.
 * Coordinates use the same world units as {@code Session.scenePosition()} and
 * {@code Session.lootPosition()}.
 */
public final class StaticObstacleCatalog {
  public static final String CATALOG_PROP = "jfzr.p9.obstacleCatalog";
  public static final long MAX_CATALOG_BYTES = 16L * 1024L * 1024L;
  static final int BVH_THRESHOLD = 16;
  private static final int MAX_MAPS = 16_384;
  private static final int MAX_TOTAL_OBSTACLES = 262_144;

  public record MapObstacles(List<Box> boxes, LegacySweptScene index) {
    public static final MapObstacles EMPTY = new MapObstacles(List.of(), null);

    public MapObstacles {
      boxes = List.copyOf(boxes);
    }
  }

  private record CachedCatalog(
      Path path, FileTime time, long size, StaticObstacleCatalog catalog) {}

  private static final java.util.concurrent.atomic.AtomicBoolean WARNED_NO_CATALOG =
      new java.util.concurrent.atomic.AtomicBoolean();
  private static CachedCatalog cached;

  private final Map<String, MapObstacles> entries;
  private final int totalObstacleCount;

  private StaticObstacleCatalog(Map<String, MapObstacles> entries, int totalObstacleCount) {
    this.entries = entries;
    this.totalObstacleCount = totalObstacleCount;
  }

  static boolean isPhysicsEnabled() {
    String rawPhysics = System.getProperty("jfzr.p9.physics");
    if (rawPhysics != null && !rawPhysics.isBlank()) {
      return Boolean.parseBoolean(rawPhysics.trim());
    }
    return !System.getProperty(CATALOG_PROP, "").isBlank();
  }

  static MapObstacles resolveConfigured(String mapName) {
    String catalogPath = System.getProperty(CATALOG_PROP, "");
    if (catalogPath.isBlank()) {
      if (WARNED_NO_CATALOG.compareAndSet(false, true)) {
        org.slf4j.LoggerFactory.getLogger(ServerPhysicsWorld.class)
            .warn(
                "jfzr.p9.physics is enabled without -D{}=<path>; static wall occlusion is running"
                    + " with empty obstacles",
                CATALOG_PROP);
      }
      return MapObstacles.EMPTY;
    }
    try {
      return lookup(Path.of(catalogPath)).forMap(mapName);
    } catch (Exception ex) {
      throw new IllegalArgumentException("invalid p9 obstacle catalog", ex);
    }
  }

  public static synchronized StaticObstacleCatalog lookup(Path path) throws IOException {
    Objects.requireNonNull(path, "obstacle catalog path");
    Path file = path.toRealPath();
    if (!Files.isRegularFile(file)) {
      throw new IllegalArgumentException("obstacle catalog must be a regular file");
    }
    FileTime time = Files.getLastModifiedTime(file);
    long size = Files.size(file);
    if (size > MAX_CATALOG_BYTES) {
      throw new IllegalArgumentException("oversized obstacle catalog");
    }
    if (cached == null
        || !file.equals(cached.path)
        || !time.equals(cached.time)
        || size != cached.size) {
      cached = new CachedCatalog(file, time, size, load(file));
    }
    return cached.catalog;
  }

  public static StaticObstacleCatalog load(Path file) throws IOException {
    Objects.requireNonNull(file, "obstacle catalog path");
    if (!Files.isRegularFile(file)) {
      throw new IllegalArgumentException("obstacle catalog must be a regular file");
    }
    if (Files.size(file) > MAX_CATALOG_BYTES) {
      throw new IllegalArgumentException("oversized obstacle catalog");
    }
    String text = Files.readString(file, StandardCharsets.UTF_8);
    return parse(text);
  }

  public static StaticObstacleCatalog parse(String text) {
    Objects.requireNonNull(text, "obstacle catalog json");
    return new Reader(text).parseCatalog();
  }

  public MapObstacles forMap(String mapName) {
    if (mapName == null || mapName.isBlank()) {
      return MapObstacles.EMPTY;
    }
    return entries.getOrDefault(mapName, MapObstacles.EMPTY);
  }

  public List<Box> obstaclesForMap(String mapName) {
    return forMap(mapName).boxes();
  }

  public int mapCount() {
    return entries.size();
  }

  public int totalObstacleCount() {
    return totalObstacleCount;
  }

  private static final class Reader {
    private final WaterZoneJsonCursor input;
    private final Map<String, List<Box>> byMap = new HashMap<>();
    private int totalCount;

    Reader(String text) {
      this.input = new WaterZoneJsonCursor(text);
    }

    StaticObstacleCatalog parseCatalog() {
      input.skipWs();
      input.expect('{');
      input.skipWs();
      if (peekChar('}')) {
        input.cursor++;
        finishRoot();
        return new StaticObstacleCatalog(Map.of(), 0);
      }
      readRootFields();
      finishRoot();
      return freeze();
    }

    private void readRootFields() {
      while (true) {
        input.skipWs();
        String key = input.str();
        input.skipWs();
        input.expect(':');
        if ("maps".equals(key)) {
          readMapsObject();
        } else if ("obstacles".equals(key)) {
          readFlatObstaclesArray();
        } else {
          input.skipValue();
        }
        if (readContainerDelimiter('}', "unclosed root")) {
          return;
        }
      }
    }

    private void finishRoot() {
      input.skipWs();
      input.ensureEof();
    }

    private void readMapsObject() {
      input.skipWs();
      if (peekChar('n')) {
        input.lit("null");
        return;
      }
      input.expect('{');
      input.skipWs();
      if (peekChar('}')) {
        input.cursor++;
        return;
      }
      while (true) {
        input.skipWs();
        String mapName = requireMapName(input.str());
        input.skipWs();
        input.expect(':');
        readMapBoxesArray(mapName);
        if (readContainerDelimiter('}', "unclosed maps")) {
          return;
        }
      }
    }

    private void readMapBoxesArray(String mapName) {
      input.skipWs();
      if (peekChar('n')) {
        input.lit("null");
        return;
      }
      input.expect('[');
      input.skipWs();
      if (peekChar(']')) {
        input.cursor++;
        return;
      }
      while (true) {
        Box box = readBoxObject(mapName, false);
        addBox(mapName, box);
        if (readContainerDelimiter(']', "unclosed map obstacles")) {
          return;
        }
      }
    }

    private void readFlatObstaclesArray() {
      input.skipWs();
      if (peekChar('n')) {
        input.lit("null");
        return;
      }
      input.expect('[');
      input.skipWs();
      if (peekChar(']')) {
        input.cursor++;
        return;
      }
      while (true) {
        readBoxObject(null, true);
        if (readContainerDelimiter(']', "unclosed obstacles")) {
          return;
        }
      }
    }

    private Box readBoxObject(String fixedMap, boolean requireMapField) {
      input.skipWs();
      input.expect('{');
      input.skipWs();
      if (peekChar('}')) {
        throw new IllegalArgumentException("empty obstacle entry");
      }
      BoxFields fields = new BoxFields(fixedMap);
      while (true) {
        input.skipWs();
        String fieldName = input.str();
        input.skipWs();
        input.expect(':');
        fields.accept(fieldName, this);
        if (readContainerDelimiter('}', "unclosed obstacle")) {
          Box box = fields.finish(requireMapField);
          if (requireMapField) {
            addBox(fields.map, box);
          }
          return box;
        }
      }
    }

    private Vec readVec3() {
      input.skipWs();
      input.expect('[');
      double x = readFiniteDouble();
      input.skipWs();
      input.expect(',');
      double y = readFiniteDouble();
      input.skipWs();
      input.expect(',');
      double z = readFiniteDouble();
      input.skipWs();
      input.expect(']');
      return new Vec(x, y, z);
    }

    private double readFiniteDouble() {
      input.skipWs();
      double value = input.readDouble();
      if (!Double.isFinite(value)) {
        throw new IllegalArgumentException("non-finite obstacle coordinate");
      }
      return value;
    }

    private int readIntId() {
      double raw = readFiniteDouble();
      if (raw != Math.rint(raw) || raw < Integer.MIN_VALUE || raw > Integer.MAX_VALUE) {
        throw new IllegalArgumentException("invalid obstacle id");
      }
      return (int) raw;
    }

    private void addBox(String mapName, Box box) {
      if (totalCount >= MAX_TOTAL_OBSTACLES) {
        throw new IllegalArgumentException("too many obstacles in catalog");
      }
      List<Box> list = byMap.get(mapName);
      if (list == null) {
        if (byMap.size() >= MAX_MAPS) {
          throw new IllegalArgumentException("too many maps in obstacle catalog");
        }
        list = new ArrayList<>();
        byMap.put(mapName, list);
      }
      list.add(box);
      totalCount++;
    }

    private StaticObstacleCatalog freeze() {
      Map<String, MapObstacles> frozen = new HashMap<>(byMap.size());
      for (var entry : byMap.entrySet()) {
        List<Box> boxes = List.copyOf(entry.getValue());
        LegacySweptScene index =
            boxes.size() >= BVH_THRESHOLD ? new LegacySweptScene(boxes) : null;
        frozen.put(entry.getKey(), new MapObstacles(boxes, index));
      }
      return new StaticObstacleCatalog(Map.copyOf(frozen), totalCount);
    }

    private boolean peekChar(char expected) {
      return input.cursor < input.length && input.json.charAt(input.cursor) == expected;
    }

    private boolean readContainerDelimiter(char end, String eofMessage) {
      input.skipWs();
      if (input.cursor >= input.length) {
        throw new IllegalArgumentException(eofMessage);
      }
      char ch = input.json.charAt(input.cursor++);
      if (ch == end) {
        return true;
      }
      if (ch != ',') {
        throw new IllegalArgumentException("expected , or " + end);
      }
      return false;
    }

    private static String requireMapName(String mapName) {
      if (mapName == null || mapName.isBlank()) {
        throw new IllegalArgumentException("blank map name in obstacle catalog");
      }
      return mapName;
    }
  }

  private static final class BoxFields {
    private String map;
    private int id;
    private boolean hasId;
    private Vec min;
    private Vec max;

    BoxFields(String fixedMap) {
      this.map = fixedMap;
    }

    void accept(String fieldName, Reader reader) {
      switch (fieldName) {
        case "map" -> {
          reader.input.skipWs();
          map = Reader.requireMapName(reader.input.str());
        }
        case "id" -> {
          id = reader.readIntId();
          hasId = true;
        }
        case "min" -> min = reader.readVec3();
        case "max" -> max = reader.readVec3();
        default -> reader.input.skipValue();
      }
    }

    Box finish(boolean requireMap) {
      if (requireMap && (map == null || map.isBlank())) {
        throw new IllegalArgumentException("missing obstacle map");
      }
      if (!hasId || min == null || max == null) {
        throw new IllegalArgumentException("missing obstacle id/min/max");
      }
      return new Box(id, min, max);
    }
  }
}
