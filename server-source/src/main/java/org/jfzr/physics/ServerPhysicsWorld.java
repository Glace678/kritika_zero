// 【模块职责】保存房间内已接受的运动样本并查询静态碰撞与水体。
// 【上游入口与下游输出】StageCombatState 调用；使用地图碰撞索引及本房间流体观察。
// 【线程模型与不变量】静态地形可共享，演员历史与流体记录按房间隔离。
// 【安全修改指南（供人类与轻量 AI 阅读）】流体反应不作命中许可；改碰撞跑 PhysicsAuthorityRegressionTest。

package org.jfzr.physics;

import java.nio.file.Path;
import java.util.*;
import java.util.function.Consumer;
import org.jfzr.physics.SweptColliderCCD.Box;
import org.jfzr.physics.fluid.LiveWaterPatches;
import org.jfzr.physics.geometry.LegacySweptScene;
import org.jfzr.physics.navigation.TerrainNavigation;

/**
 * Room-scoped observation boundary: accepted positions in metres, timestamps in nanoseconds.
 * Static terrain can be shared by value; actor histories, recent events and waves must be private
 * to a room. Keep tiny collision scenes on the scalar path. The optional wave reaction describes
 * the local observation only; it must not replace a validated game position or authorize a hit.
 */
public final class ServerPhysicsWorld {
  public record Response(Vec position, Vec velocity, int hit) {}

  public static final double DEFAULT_MAX_WORLD_COORD = 1_000_000.0;
  public static final double MAX_IMPULSE_SPEED = 64.0;

  private final List<Box> solids;
  private final LegacySweptScene indexedSolids;
  private final WaterZoneInteractionService.Grid waterGrid;
  private final WaterZoneInteractionService water;
  private final ArrayDeque<WaterZoneInteractionService.Event> recent = new ArrayDeque<>();
  private final Map<Integer, Vec> positions = new HashMap<>();
  private final Map<Integer, Long> lastTimes = new HashMap<>();
  private final boolean enabled;
  private final double maxWorldCoord;
  private static final Vec HULL = new Vec(.2, .35, .2);
  private static final double SKIN_EPS = 1e-4;
  private static final double MICRO_STEP_EPS = 1e-6;
  private static final int MAX_SLIDE_ITERS = 4;

  public ServerPhysicsWorld(
      boolean enabled,
      List<Box> obstacles,
      List<WaterZoneInteractionService.Zone> zones,
      boolean drag,
      Consumer<WaterZoneInteractionService.Event> listener) {
    this(
        enabled,
        obstacles,
        new WaterZoneInteractionService.Grid(zones),
        drag,
        listener,
        Double.POSITIVE_INFINITY);
  }

  public ServerPhysicsWorld(
      boolean enabled,
      List<Box> obstacles,
      List<WaterZoneInteractionService.Zone> zones,
      boolean drag,
      Consumer<WaterZoneInteractionService.Event> listener,
      double maxWorldCoord) {
    this(
        enabled,
        obstacles,
        new WaterZoneInteractionService.Grid(zones),
        drag,
        listener,
        maxWorldCoord);
  }

  private ServerPhysicsWorld(
      boolean enabled,
      List<Box> obstacles,
      WaterZoneInteractionService.Grid zones,
      boolean drag,
      Consumer<WaterZoneInteractionService.Event> listener,
      double maxWorldCoord) {
    this(enabled, obstacles, null, zones, drag, listener, maxWorldCoord);
  }

  private ServerPhysicsWorld(
      boolean enabled,
      List<Box> obstacles,
      LegacySweptScene prebuiltIndex,
      WaterZoneInteractionService.Grid zones,
      boolean drag,
      Consumer<WaterZoneInteractionService.Event> listener,
      double maxWorldCoord) {
    if (!(maxWorldCoord > 0.0) || Double.isNaN(maxWorldCoord)) {
      throw new IllegalArgumentException("invalid maxWorldCoord");
    }
    this.enabled = enabled;
    this.maxWorldCoord = maxWorldCoord;
    this.solids = List.copyOf(obstacles);
    this.waterGrid = zones;
    // Tiny rooms keep the original scalar query. Large immutable worlds amortize the BVH.
    if (!enabled) {
      this.indexedSolids = null;
    } else if (prebuiltIndex != null) {
      this.indexedSolids = prebuiltIndex;
    } else {
      this.indexedSolids = solids.size() >= StaticObstacleCatalog.BVH_THRESHOLD
          ? new LegacySweptScene(solids)
          : null;
    }
    this.water =
        new WaterZoneInteractionService(
            zones,
            drag,
            event -> {
              if (recent.size() == 96) {
                recent.removeFirst();
              }

              recent.addLast(event);
              listener.accept(event);
            });
  }

  private record Nav(
      Path path,
      java.nio.file.attribute.FileTime time,
      long size,
      WaterZoneInteractionService.Grid grid) {}

  private static Nav cached;

  private static synchronized WaterZoneInteractionService.Grid lookup(Path path) throws Exception {
    Path file = path.toRealPath();
    var time = java.nio.file.Files.getLastModifiedTime(file);
    long size = java.nio.file.Files.size(file);
    if (cached == null
        || !file.equals(cached.path)
        || !time.equals(cached.time)
        || size != cached.size) {
      cached =
          new Nav(
              file,
              time,
              size,
              new WaterZoneInteractionService.Grid(WaterZoneInteractionService.load(file)));
    }

    return cached.grid;
  }

  public static ServerPhysicsWorld configured() {
    return configuredForMap(null);
  }

  public static ServerPhysicsWorld configuredForMap(String mapName) {
    if (!StaticObstacleCatalog.isPhysicsEnabled()) {
      return new ServerPhysicsWorld(
          false, List.of(), null, new WaterZoneInteractionService.Grid(List.of()),
          false, inputEvent -> {}, DEFAULT_MAX_WORLD_COORD);
    }

    StaticObstacleCatalog.MapObstacles obstacles =
        StaticObstacleCatalog.resolveConfigured(mapName);
    String path = System.getProperty("jfzr.p9.waterNav", "");
    try {
      var zones =
          path.isBlank() ? new WaterZoneInteractionService.Grid(List.of()) : lookup(Path.of(path));
      return new ServerPhysicsWorld(
          true,
          obstacles.boxes(),
          obstacles.index(),
          zones,
          Boolean.getBoolean("jfzr.p9.drag"),
          event ->
              org.slf4j.LoggerFactory.getLogger(ServerPhysicsWorld.class).debug("water {}", event),
          DEFAULT_MAX_WORLD_COORD);
    } catch (Exception ex) {
      throw new IllegalArgumentException("invalid p9 water nav", ex);
    }
  }

  public static Vec sanitizeVector(double x, double y, double z) {
    if (!Double.isFinite(x) || !Double.isFinite(y) || !Double.isFinite(z)) {
      return Vec.ZERO;
    }
    return new Vec(x, y, z);
  }

  public static Vec clampImpulse(Vec impulse) {
    requireVector(impulse);
    double speed = impulse.length();
    if (Double.isFinite(speed)) {
      if (speed <= MAX_IMPULSE_SPEED) {
        return impulse;
      }
      double scale = MAX_IMPULSE_SPEED / speed;
      return new Vec(impulse.x() * scale, impulse.y() * scale, impulse.z() * scale);
    }
    double maxAbs =
        Math.max(Math.abs(impulse.x()), Math.max(Math.abs(impulse.y()), Math.abs(impulse.z())));
    double nx = impulse.x() / maxAbs;
    double ny = impulse.y() / maxAbs;
    double nz = impulse.z() / maxAbs;
    double normLen = Math.hypot(Math.hypot(nx, ny), nz);
    double scale = MAX_IMPULSE_SPEED / normLen;
    return new Vec(nx * scale, ny * scale, nz * scale);
  }

  private static Vec requireVector(Vec value) {
    if (value == null) {
      throw new IllegalArgumentException("null vector");
    }
    return value;
  }

  private void requireWithinBounds(Vec value) {
    if (!Double.isFinite(maxWorldCoord)) {
      return;
    }
    if (Math.abs(value.x()) > maxWorldCoord
        || Math.abs(value.y()) > maxWorldCoord
        || Math.abs(value.z()) > maxWorldCoord) {
      throw new IllegalArgumentException("coordinate out of world bounds");
    }
  }

  public double maxWorldCoord() {
    return maxWorldCoord;
  }

  /** Collision query without moving a body or publishing a water interaction. */
  public boolean blocked(Vec origin, Vec target) {
    requireVector(origin);
    requireVector(target);
    requireWithinBounds(origin);
    requireWithinBounds(target);
    if (!enabled) {
      return false;
    }
    if (deltaFinite(origin, target)) {
      return firstHit(origin, target.minus(origin)) != null;
    }
    Vec mid = midpoint(origin, target);
    return firstHit(origin, mid.minus(origin)) != null
        || firstHit(mid, target.minus(mid)) != null;
  }

  private SweptColliderCCD.Hit firstHit(Vec origin, Vec delta) {
    if (indexedSolids != null) {
      return indexedSolids.first(origin, delta, HULL);
    }
    return SweptColliderCCD.first(origin, delta, HULL, solids);
  }

  private record SweepOutcome(Vec point, SweptColliderCCD.Hit hit) {}

  private static boolean deltaFinite(Vec origin, Vec target) {
    return Double.isFinite(target.x() - origin.x())
        && Double.isFinite(target.y() - origin.y())
        && Double.isFinite(target.z() - origin.z());
  }

  private static Vec midpoint(Vec origin, Vec target) {
    return new Vec(
        origin.x() * 0.5 + target.x() * 0.5,
        origin.y() * 0.5 + target.y() * 0.5,
        origin.z() * 0.5 + target.z() * 0.5);
  }

  private static double dot(Vec a, Vec b) {
    return a.x() * b.x() + a.y() * b.y() + a.z() * b.z();
  }

  private static double safeAdvanceFraction(double hitT, double segLen) {
    if (hitT <= 0.0) {
      return 0.0;
    }
    double backoffT;
    if (segLen <= 0.0) {
      backoffT = hitT;
    } else if (Double.isFinite(segLen)) {
      backoffT = Math.min(hitT, SKIN_EPS / segLen);
    } else {
      backoffT = 0.0;
    }
    double safeT = Math.max(0.0, hitT - backoffT);
    if (safeT >= hitT) {
      safeT = Math.max(0.0, Math.nextDown(hitT));
    }
    return safeT;
  }

  private static Vec removeNormalPenetration(Vec remaining, Vec normal) {
    double normalLenSq = dot(normal, normal);
    if (normalLenSq <= 0.0) {
      return Vec.ZERO;
    }
    double into = dot(remaining, normal);
    if (into >= 0.0) {
      return remaining;
    }
    return remaining.minus(normal.scale(into / normalLenSq));
  }

  private static boolean penetratesPriorPlanes(Vec slide, Vec[] normals, int count) {
    for (int i = 0; i < count; i++) {
      if (dot(slide, normals[i]) < 0.0) {
        return true;
      }
    }
    return false;
  }

  private SweepOutcome sweepSegment(Vec origin, Vec target) {
    Vec current = origin;
    Vec remaining = target.minus(origin);
    SweptColliderCCD.Hit firstHit = null;
    Vec[] hitNormals = new Vec[MAX_SLIDE_ITERS];
    int normalCount = 0;

    for (int iter = 0; iter < MAX_SLIDE_ITERS; iter++) {
      var hit = firstHit(current, remaining);
      if (hit == null) {
        Vec end = iter == 0 ? target : current.add(remaining);
        return new SweepOutcome(end, firstHit);
      }
      if (firstHit == null) {
        firstHit = hit;
      }
      double safeT = safeAdvanceFraction(hit.t(), remaining.length());
      current = current.add(remaining.scale(safeT));
      Vec leftover = remaining.scale(Math.max(0.0, 1.0 - safeT));
      Vec slide = removeNormalPenetration(leftover, hit.normal());
      if (slide.length() <= MICRO_STEP_EPS
          || penetratesPriorPlanes(slide, hitNormals, normalCount)) {
        break;
      }
      hitNormals[normalCount++] = hit.normal();
      remaining = slide;
    }
    return new SweepOutcome(current, firstHit);
  }

  private SweepOutcome sweep(Vec origin, Vec target) {
    if (deltaFinite(origin, target)) {
      return sweepSegment(origin, target);
    }
    Vec mid = midpoint(origin, target);
    SweepOutcome first = sweepSegment(origin, mid);
    if (first.hit() != null) {
      return first;
    }
    return sweepSegment(mid, target);
  }

  public boolean enabled() {
    return enabled;
  }

  public synchronized Response observe(int actor, String map, Vec target, long now) {
    requireVector(target);
    requireWithinBounds(target);
    if (!enabled) {
      return new Response(target, Vec.ZERO, -1);
    }

    Vec previous = positions.get(actor);
    if (previous == null) {
      var hit = firstHit(target, Vec.ZERO);
      if (hit != null) {
        return new Response(target, Vec.ZERO, hit.id());
      }
      var sample = water.update(actor, map, target, now);
      positions.put(actor, sample.point());
      lastTimes.put(actor, now);
      return new Response(sample.point(), sample.velocity(), -1);
    }

    Long lastTime = lastTimes.get(actor);
    if (lastTime != null && now - lastTime <= 0L) {
      return new Response(previous, Vec.ZERO, -1);
    }

    SweepOutcome outcome = sweep(previous, target);
    var sample = water.update(actor, map, outcome.point(), now);
    positions.put(actor, sample.point());
    lastTimes.put(actor, now);
    return new Response(
        sample.point(), sample.velocity(), outcome.hit() == null ? -1 : outcome.hit().id());
  }

  public synchronized List<WaterZoneInteractionService.Event> drain() {
    var result = List.copyOf(recent);
    recent.clear();
    return result;
  }

  /** Explicit offline projection; the caller supplies any separately validated land tiles. */
  public TerrainNavigation projectedNavigation(String map, List<TerrainNavigation.Tile> land) {
    return TerrainNavigation.fromWaterZones(map, waterGrid.source(), land);
  }

  public synchronized List<LiveWaterPatches.NormalSample> waveNormals(int limit) {
    return water.normals(limit);
  }

  public synchronized List<WaterZoneInteractionService.WaveContact> drainWaveContacts() {
    return water.drainContacts();
  }

  /** Caller supplies an authorised, already resolved action, never a client impulse. */
  public synchronized Optional<LiveWaterPatches.ContactResult> areaContact(
      int actor, Vec impulseVelocity, long now) {
    requireVector(impulseVelocity);
    if (!enabled) {
      return Optional.empty();
    }
    return water.areaContact(actor, clampImpulse(impulseVelocity), now);
  }

  public synchronized boolean canFish(int actor, long now) {
    return enabled && water.canFish(actor, now);
  }

  public synchronized void remove(int actor) {
    positions.remove(actor);
    lastTimes.remove(actor);
    water.forget(actor);
  }

  public synchronized void clear() {
    positions.clear();
    lastTimes.clear();
    water.clear();
    recent.clear();
  }
}
