// 【模块职责】以数据驱动方式从外部只读屏障配置文件与 UniversalStageCatalog 只读关卡元数据构建六面封闭屏障注册表与权威出生点解析器。
// 【上游入口与下游输出】供启动预加载与 L016MovementAndLocationGate / L016WallclipGatekeeper 构建真实副本屏障表与 StagePortals.spawn 锚点回调。
// 【线程模型与不变量】纯只读加载，拒绝符号链接，单条异常记录不污染合法条目，所有输出注册表构建后不可变且无锁可读。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整外部配置行格式或 StageGraph 投影规则后运行 L016WallclipGatekeeperTest。

package org.jfzr.expansion.l016;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jfzr.expansion.l016.L016SecretRoomBarrierRegistry.SecretRoomDefinition;
import org.jfzr.fairplay.FairPlayReportBridge;
import org.jfzr.physics.SweptColliderCCD;
import org.jfzr.physics.Vec;
import org.jfzr.world.stage.StageGraph;
import org.jfzr.world.stage.StagePortals;
import org.jfzr.world.stage.UniversalStageCatalog;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Read-only data-driven loader for L016 secret-room barriers and sector spawn anchors. Supports
 * external read-only barrier configuration files as well as {@link UniversalStageCatalog} /
 * {@link StageGraph} metadata.
 */
public final class L016StageBarrierLoader {
  private static final Logger log = LoggerFactory.getLogger(L016StageBarrierLoader.class);

  public static final String BARRIER_CONFIG_PROPERTY = "jfzr.l016.barrierConfig";
  private static final double DEFAULT_WALL_THICKNESS = 2.0;
  private static final double DEFAULT_LOCATION_FLOOR_OFFSET = 20.0;
  private static final double DEFAULT_LOCATION_CEILING_OFFSET = 40.0;
  private static final double DEFAULT_PORTAL_SPAWN_MARGIN = 2.0;

  private L016StageBarrierLoader() {}

  /**
   * Loads barriers from the external read-only config file specified by {@code
   * -Djfzr.l016.barrierConfig} (if present) and merges them with {@link
   * L016SecretRoomBarrierRegistry#defaultRegistry()}.
   */
  public static L016SecretRoomBarrierRegistry loadConfiguredOrDefault() {
    String configuredPath = System.getProperty(BARRIER_CONFIG_PROPERTY);
    if (configuredPath == null || configuredPath.isBlank()) {
      return L016SecretRoomBarrierRegistry.defaultRegistry();
    }
    L016SecretRoomBarrierRegistry external = loadFromFile(Path.of(configuredPath.trim()));
    return L016SecretRoomBarrierRegistry.defaultRegistry().merge(external);
  }

  /**
   * Loads secret-room barrier definitions from a read-only external config file.
   *
   * <p>Line format (blank lines and {@code #} comments ignored):
   * {@code roomId|stageId|sectorId|prerequisiteKey|minX,minY,minZ|maxX,maxY,maxZ|doorMinX,doorMinY,doorMinZ,doorMaxX,doorMaxY,doorMaxZ}
   *
   * <p>Full 6-sided static enclosure walls (4 sides around the doorway plus ceiling and floor caps)
   * are synthesized automatically around {@code roomVolume} and {@code sealedDoor}.
   */
  public static L016SecretRoomBarrierRegistry loadFromFile(Path configPath) {
    if (configPath == null) {
      return L016SecretRoomBarrierRegistry.empty();
    }
    if (!Files.exists(configPath, LinkOption.NOFOLLOW_LINKS)
        || Files.isSymbolicLink(configPath)
        || !Files.isRegularFile(configPath, LinkOption.NOFOLLOW_LINKS)) {
      log.warn("[l016] barrier config unavailable or rejected path={}", configPath);
      return L016SecretRoomBarrierRegistry.empty();
    }
    try {
      List<String> lines = Files.readAllLines(configPath, StandardCharsets.UTF_8);
      return parseConfigLines(lines);
    } catch (IOException ioEx) {
      log.warn("[l016] failed reading barrier config {}: {}", configPath, ioEx.getMessage());
      return L016SecretRoomBarrierRegistry.empty();
    }
  }

  public static L016SecretRoomBarrierRegistry parseConfigLines(List<String> lines) {
    if (lines == null || lines.isEmpty()) {
      return L016SecretRoomBarrierRegistry.empty();
    }
    List<SecretRoomDefinition> definitions = new ArrayList<>();
    int baseId = 20_000;
    for (int i = 0; i < lines.size(); i++) {
      String raw = lines.get(i);
      if (raw == null) {
        continue;
      }
      String line = raw.trim();
      if (line.isEmpty() || line.startsWith("#")) {
        continue;
      }
      try {
        SecretRoomDefinition def = parseConfigLine(line, baseId);
        definitions.add(def);
        baseId += 16;
      } catch (IllegalArgumentException badLine) {
        log.warn("[l016] skipped malformed barrier config line {}: {}", i + 1, badLine.getMessage());
      }
    }
    return definitions.isEmpty()
        ? L016SecretRoomBarrierRegistry.empty()
        : L016SecretRoomBarrierRegistry.of(definitions);
  }

  /**
   * Projects read-only {@link UniversalStageCatalog} sector location metadata into 6-sided
   * {@link SecretRoomDefinition} barriers so real stage sectors are covered without hardcoding.
   */
  public static L016SecretRoomBarrierRegistry loadFromStageCatalog(UniversalStageCatalog catalog) {
    if (catalog == null) {
      return L016SecretRoomBarrierRegistry.empty();
    }
    return loadFromStageGraphs(catalog.activeStages());
  }

  /**
   * Projects a collection of read-only {@link StageGraph} instances into 6-sided barriers.
   */
  public static L016SecretRoomBarrierRegistry loadFromStageGraphs(Collection<StageGraph> stages) {
    if (stages == null || stages.isEmpty()) {
      return L016SecretRoomBarrierRegistry.empty();
    }
    List<SecretRoomDefinition> definitions = new ArrayList<>();
    int baseId = 40_000;
    for (StageGraph stage : stages) {
      if (stage == null || isBlank(stage.id())) {
        continue;
      }
      for (StageGraph.Sector sector : stage.sectors().values()) {
        if (sector == null || isBlank(sector.id()) || sector.locations().isEmpty()) {
          continue;
        }
        double baseY =
            sector.centerY() != null && Double.isFinite(sector.centerY()) ? sector.centerY() : 0.0;
        for (StageGraph.LocationEffect loc : sector.locations()) {
          if (loc == null
              || isBlank(loc.id())
              || !Double.isFinite(loc.center().x())
              || !Double.isFinite(loc.center().z())
              || !Double.isFinite(loc.range().x())
              || !Double.isFinite(loc.range().z())
              || loc.range().x() <= 0.0
              || loc.range().z() <= 0.0) {
            continue;
          }
          double halfX = Math.max(1.0, loc.range().x() / 2.0);
          double halfZ = Math.max(1.0, loc.range().z() / 2.0);
          Vec min =
              new Vec(
                  loc.center().x() - halfX,
                  baseY - DEFAULT_LOCATION_FLOOR_OFFSET,
                  loc.center().z() - halfZ);
          Vec max =
              new Vec(
                  loc.center().x() + halfX,
                  baseY + DEFAULT_LOCATION_CEILING_OFFSET,
                  loc.center().z() + halfZ);
          if (!isFiniteVec(min) || !isFiniteVec(max)) {
            continue;
          }
          String roomId = stage.id() + ":" + sector.id() + ":" + loc.id();
          String prereqKey = "l016:" + stage.id() + ":" + sector.id() + ":" + loc.id();
          definitions.add(buildEnclosedRoom(roomId, stage.id(), sector.id(), prereqKey, min, max, null, baseId));
          baseId += 16;
        }
      }
    }
    return definitions.isEmpty()
        ? L016SecretRoomBarrierRegistry.empty()
        : L016SecretRoomBarrierRegistry.of(definitions);
  }

  /**
   * Builds a combined immutable registry merging the default fixture (when requested), external
   * read-only config file (if present), and {@link UniversalStageCatalog} metadata (if present).
   */
  public static L016SecretRoomBarrierRegistry loadCombined(
      Path configPath, UniversalStageCatalog catalog, boolean includeDefault) {
    L016SecretRoomBarrierRegistry result =
        includeDefault
            ? L016SecretRoomBarrierRegistry.defaultRegistry()
            : L016SecretRoomBarrierRegistry.empty();
    if (configPath != null) {
      result = result.merge(loadFromFile(configPath));
    }
    if (catalog != null) {
      result = result.merge(loadFromStageCatalog(catalog));
    }
    return result;
  }

  /**
   * Creates a read-only {@link L016WallclipGatekeeper.SpawnAnchorResolver} backed by {@link
   * UniversalStageCatalog} and {@link StagePortals#spawn(StageGraph.Sector, String, double)}.
   */
  public static L016WallclipGatekeeper.SpawnAnchorResolver spawnResolverFromCatalog(
      UniversalStageCatalog catalog) {
    if (catalog == null) {
      return (session, stageId, sectorId) -> null;
    }
    return spawnResolverFromStageGraphs(catalog.activeStages());
  }

  /**
   * Creates a read-only {@link L016WallclipGatekeeper.SpawnAnchorResolver} backed by {@link
   * StageGraph} sectors and {@link StagePortals#spawn(StageGraph.Sector, String, double)}.
   */
  public static L016WallclipGatekeeper.SpawnAnchorResolver spawnResolverFromStageGraphs(
      Collection<StageGraph> stages) {
    Map<String, StageGraph> byId = new LinkedHashMap<>();
    if (stages != null) {
      for (StageGraph stage : stages) {
        if (stage != null && !isBlank(stage.id())) {
          byId.put(stage.id(), stage);
        }
      }
    }
    Map<String, StageGraph> frozen = Map.copyOf(byId);
    return (session, stageId, sectorId) -> resolveSectorSpawn(frozen, stageId, sectorId);
  }

  private static float[] resolveSectorSpawn(
      Map<String, StageGraph> stages, String stageId, String sectorId) {
    if (isBlank(stageId) || isBlank(sectorId)) {
      return null;
    }
    StageGraph stage = stages.get(stageId);
    if (stage == null) {
      return null;
    }
    StageGraph.Sector sector = stage.sectors().get(sectorId);
    if (sector == null || sector.gates().isEmpty() || sector.centerY() == null) {
      return null;
    }
    for (String gateId : sector.gates().keySet()) {
      try {
        float[] portalSpawn = StagePortals.spawn(sector, gateId, DEFAULT_PORTAL_SPAWN_MARGIN);
        float[] pos = new float[] {portalSpawn[0], portalSpawn[1], portalSpawn[2]};
        if (FairPlayReportBridge.isWithinBounds(pos)) {
          return pos;
        }
      } catch (IllegalArgumentException ignored) {
        // Try next gate if this portal has incomplete geometry.
      }
    }
    return null;
  }

  private static SecretRoomDefinition parseConfigLine(String line, int baseId) {
    String[] parts = line.split("\\|", -1);
    if (parts.length < 6) {
      throw new IllegalArgumentException("expected at least 6 pipe-delimited fields");
    }
    String roomId = parts[0].trim();
    String stageId = parts[1].trim();
    String sectorId = parts[2].trim();
    String prerequisiteKey = parts[3].trim();
    Vec min = parseVec3(parts[4].trim());
    Vec max = parseVec3(parts[5].trim());
    if (min.x() >= max.x() || min.y() >= max.y() || min.z() >= max.z()) {
      throw new IllegalArgumentException("roomVolume min must be strictly less than max");
    }
    SweptColliderCCD.Box door = null;
    if (parts.length >= 7 && !parts[6].trim().isEmpty()) {
      door = parseBox(baseId + 1, parts[6].trim());
    }
    return buildEnclosedRoom(roomId, stageId, sectorId, prerequisiteKey, min, max, door, baseId);
  }

  private static SecretRoomDefinition buildEnclosedRoom(
      String roomId,
      String stageId,
      String sectorId,
      String prerequisiteKey,
      Vec min,
      Vec max,
      SweptColliderCCD.Box explicitDoor,
      int baseId) {
    SweptColliderCCD.Box roomVolume = new SweptColliderCCD.Box(baseId, min, max);
    double halfT = DEFAULT_WALL_THICKNESS / 2.0;
    double doorHalfZ = Math.min(15.0, Math.max(1.0, (max.z() - min.z()) * 0.25));
    double midZ = (min.z() + max.z()) * 0.5;
    SweptColliderCCD.Box door =
        explicitDoor != null
            ? explicitDoor
            : new SweptColliderCCD.Box(
                baseId + 1,
                new Vec(min.x() - halfT, min.y(), midZ - doorHalfZ),
                new Vec(min.x() + halfT, max.y(), midZ + doorHalfZ));

    List<SweptColliderCCD.Box> staticWalls = new ArrayList<>(7);
    int nextId = baseId + 2;
    // West wall segments flanking the door on x = min.x (when door sits on west face)
    if (door.min().z() > min.z()) {
      staticWalls.add(
          new SweptColliderCCD.Box(
              nextId++,
              new Vec(min.x() - halfT, min.y(), min.z() - DEFAULT_WALL_THICKNESS),
              new Vec(min.x() + halfT, max.y(), door.min().z())));
    }
    if (door.max().z() < max.z()) {
      staticWalls.add(
          new SweptColliderCCD.Box(
              nextId++,
              new Vec(min.x() - halfT, min.y(), door.max().z()),
              new Vec(min.x() + halfT, max.y(), max.z() + DEFAULT_WALL_THICKNESS)));
    }
    // East wall (x = max.x)
    staticWalls.add(
        new SweptColliderCCD.Box(
            nextId++,
            new Vec(max.x() - halfT, min.y(), min.z() - DEFAULT_WALL_THICKNESS),
            new Vec(max.x() + halfT, max.y(), max.z() + DEFAULT_WALL_THICKNESS)));
    // South wall (z = min.z)
    staticWalls.add(
        new SweptColliderCCD.Box(
            nextId++,
            new Vec(min.x() - halfT, min.y(), min.z() - DEFAULT_WALL_THICKNESS),
            new Vec(max.x() + halfT, max.y(), min.z())));
    // North wall (z = max.z)
    staticWalls.add(
        new SweptColliderCCD.Box(
            nextId++,
            new Vec(min.x() - halfT, min.y(), max.z()),
            new Vec(max.x() + halfT, max.y(), max.z() + DEFAULT_WALL_THICKNESS)));
    // Ceiling and floor caps are automatically verified/appended by SecretRoomDefinition.
    return new SecretRoomDefinition(
        roomId, stageId, sectorId, prerequisiteKey, roomVolume, List.of(door), staticWalls);
  }

  private static Vec parseVec3(String text) {
    String[] coords = text.split(",");
    if (coords.length != 3) {
      throw new IllegalArgumentException("expected 3 coordinates: " + text);
    }
    double x = parseFinite(coords[0]);
    double y = parseFinite(coords[1]);
    double z = parseFinite(coords[2]);
    return new Vec(x, y, z);
  }

  private static SweptColliderCCD.Box parseBox(int id, String text) {
    String[] coords = text.split(",");
    if (coords.length != 6) {
      throw new IllegalArgumentException("expected 6 box coordinates: " + text);
    }
    Vec min = new Vec(parseFinite(coords[0]), parseFinite(coords[1]), parseFinite(coords[2]));
    Vec max = new Vec(parseFinite(coords[3]), parseFinite(coords[4]), parseFinite(coords[5]));
    return new SweptColliderCCD.Box(id, min, max);
  }

  private static double parseFinite(String token) {
    double value = Double.parseDouble(token.trim());
    if (!Double.isFinite(value)) {
      throw new IllegalArgumentException("non-finite coordinate: " + token);
    }
    return value;
  }

  private static boolean isFiniteVec(Vec vec) {
    return vec != null
        && Double.isFinite(vec.x())
        && Double.isFinite(vec.y())
        && Double.isFinite(vec.z());
  }

  private static boolean isBlank(String value) {
    return value == null || value.isBlank();
  }
}
