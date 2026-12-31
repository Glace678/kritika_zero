// 【模块职责】按地图索引水区，采样水深并记录房间交互。
// 【上游入口与下游输出】ServerPhysicsWorld 输入已接受坐标；NavTerrain 和 LiveWaterPatches 提供局部水面。
// 【线程模型与不变量】可共享水区定义，不能共享活跃动量；只做观察反应。
// 【安全修改指南（供人类与轻量 AI 阅读）】补水区先核实地图与采样，不把浪高当碰撞依据。

package org.jfzr.physics;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.*;
import java.util.*;
import java.util.function.Consumer;
import org.jfzr.physics.fluid.LiveWaterPatches;
import org.jfzr.physics.fluid.LiveWaterPatches.ContactResult;
import org.jfzr.physics.fluid.NavTerrain;
import org.jfzr.physics.fluid.WaterInteraction;

/**
 * Index exported horizontal cells by map; interpolate depth and detect contact changes per room.
 * Positions and depths use metres, velocities m/s. Grid can be shared, live momentum cannot. The
 * geometry gate owns accepted coordinates. Only the local observation samples get reactions; never
 * infer a map from a client id or replace a collision decision with a wave height. Tune patch
 * numerics in LiveWaterPatches, not in the zone parser.
 */
public final class WaterZoneInteractionService {
  private static final double MIN_VELOCITY_DT_SECONDS = 0.016;
  private static final double MAX_OBSERVED_SPEED = 64.0;
  private static final long MIN_PATCH_RESIDENCY_NANOS = 250_000_000L;
  private static final long AREA_CONTACT_COOLDOWN_NANOS = 175_000_000L;

  public record Zone(String map, List<Vec> vertices, double y, double limit, double drag) {
    public Zone {
      vertices = List.copyOf(vertices);
      if (map == null
          || map.isBlank()
          || vertices.size() < 3
          || vertices.size() > 1024
          || !Double.isFinite(y + limit + drag)
          || !(limit > 0 && limit <= 1.2)
          || drag < 0
          || drag > 12) {
        throw new IllegalArgumentException("invalid navigation zone");
      }
      for (Vec vertex : vertices) {
        if (vertex.y() < 0.0) {
          throw new IllegalArgumentException("invalid navigation zone");
        }
      }
    }

    public boolean contains(Vec p) {
      boolean inside = false;
      for (int i = 0, j = vertices.size() - 1; i < vertices.size(); j = i++) {
        Vec a = vertices.get(i), b = vertices.get(j);
        if ((a.z() > p.z()) != (b.z() > p.z())
            && p.x() < (b.x() - a.x()) * (p.z() - a.z()) / (b.z() - a.z()) + a.x()) {
          inside = !inside;
        }
      }
      return inside;
    }

    public double depth(Vec p) {
      // R2 exports exact terrain cells in SW, SE, NE, NW order.
      if (vertices.size() == 4) {
        Vec a = vertices.get(0), b = vertices.get(1), c = vertices.get(2), d = vertices.get(3);
        if (isAxisAlignedRect(a, b, c, d)) {
          double u = clampedFraction(p.x(), a.x(), c.x());
          double v = clampedFraction(p.z(), a.z(), c.z());
          double south = lerpFinite(a.y(), b.y(), u);
          double north = lerpFinite(d.y(), c.y(), u);
          return lerpFinite(south, north, v);
        }
      }
      return idwDepth(p);
    }

    private static boolean isAxisAlignedRect(Vec a, Vec b, Vec c, Vec d) {
      return a.z() == b.z()
          && b.x() == c.x()
          && c.z() == d.z()
          && d.x() == a.x()
          && c.x() > a.x()
          && c.z() > a.z();
    }

    private static double clampedFraction(double value, double min, double max) {
      if (value <= min) {
        return 0.0;
      }
      if (value >= max) {
        return 1.0;
      }
      double span = max * 0.5 - min * 0.5;
      double ratio = span > 0.0 ? (value * 0.5 - min * 0.5) / span : (value - min) / (max - min);
      if (!Double.isFinite(ratio)) {
        return value < max ? 0.0 : 1.0;
      }
      return Math.clamp(ratio, 0.0, 1.0);
    }

    private static double lerpFinite(double a, double b, double t) {
      double value = (1.0 - t) * a + t * b;
      if (!Double.isFinite(value)) {
        return Math.max(a, b);
      }
      return Math.max(0.0, value);
    }

    private double idwDepth(Vec p) {
      int count = vertices.size();
      double coordScale = Math.max(Math.abs(p.x()), Math.abs(p.z()));
      double maxVertexDepth = 0.0;
      for (int i = 0; i < count; i++) {
        Vec v = vertices.get(i);
        double dx = v.x() - p.x();
        double dz = v.z() - p.z();
        if (Math.abs(dx) <= 1e-5 && Math.abs(dz) <= 1e-5 && Math.hypot(dx, dz) <= 1e-5) {
          return v.y();
        }
        coordScale = Math.max(coordScale, Math.max(Math.abs(v.x()), Math.abs(v.z())));
        maxVertexDepth = Math.max(maxVertexDepth, v.y());
      }
      if (coordScale == 0.0) {
        return vertices.get(0).y();
      }
      double[] dists = new double[count];
      double maxDist = 0.0;
      double px = p.x() / coordScale;
      double pz = p.z() / coordScale;
      for (int i = 0; i < count; i++) {
        Vec v = vertices.get(i);
        double dist = Math.hypot(v.x() / coordScale - px, v.z() / coordScale - pz);
        dists[i] = dist;
        maxDist = Math.max(maxDist, dist);
      }
      if (maxDist == 0.0) {
        return vertices.get(0).y();
      }
      return weightedDepth(dists, maxDist, maxVertexDepth);
    }

    private double weightedDepth(double[] dists, double maxDist, double maxVertexDepth) {
      int count = dists.length;
      double[] weights = new double[count];
      double totalWeight = 0.0;
      for (int i = 0; i < count; i++) {
        double norm = dists[i] / maxDist;
        double weight = 1.0 / Math.max(1e-10, norm * norm);
        weights[i] = weight;
        totalWeight += weight;
      }
      double depth = 0.0;
      for (int i = 0; i < count; i++) {
        depth += vertices.get(i).y() * (weights[i] / totalWeight);
      }
      if (!Double.isFinite(depth)) {
        return maxVertexDepth;
      }
      return Math.max(0.0, depth);
    }

    public boolean wade(Vec p) {
      if (!contains(p) || p.y() > y + .15 || p.y() < y - limit - .15) {
        return false;
      }

      double depth = depth(p);
      return depth > 0 && depth <= limit;
    }
  }

  public record Event(
      int serial, String state, String effect, Vec point, double depth, double energy) {}

  public record Sample(Vec point, Vec velocity, long time, long emitted, Zone zone) {}

  public static final class Grid {
    private final Map<String, Map<Long, List<Zone>>> buckets = new HashMap<>();

    private final List<Zone> source;
    private NavTerrain immutableTerrain;

    List<Zone> source() {
      return source;
    }

    // Geometry can be shared between rooms. Patch heights and momentum cannot.
    synchronized NavTerrain terrain() {
      if (immutableTerrain == null) {
        immutableTerrain = NavTerrain.fromZones(source);
      }
      return immutableTerrain;
    }

    public Grid(List<Zone> zones) {
      source = List.copyOf(zones);
      for (Zone currentZone : zones) {
        var map = buckets.computeIfAbsent(currentZone.map(), inputText -> new HashMap<>());
        int x0 = Integer.MAX_VALUE,
            x1 = Integer.MIN_VALUE,
            z0 = Integer.MAX_VALUE,
            z1 = Integer.MIN_VALUE;
        for (Vec v : currentZone.vertices()) {
          int x = cell(v.x()), y = cell(v.z());
          x0 = Math.min(x0, x);
          x1 = Math.max(x1, x);
          z0 = Math.min(z0, y);
          z1 = Math.max(z1, y);
        }
        if ((1L + x1 - x0) * (1L + z1 - z0) > 16384) {
          throw new IllegalArgumentException("navigation area too large");
        }

        for (int x = x0; x <= x1; x++) {
          for (int y = z0; y <= z1; y++) {
            map.computeIfAbsent(key(x, y), k -> new ArrayList<>(2)).add(currentZone);
          }
        }
      }
    }

    private static int cell(double v) {
      if (Math.abs(v) > 1e7) {
        throw new IllegalArgumentException("navigation range");
      }

      return (int) Math.floor(v / 4);
    }

    private static long key(int x, int y) {
      return ((long) x << 32) | Integer.toUnsignedLong(y);
    }

    Zone at(String id, Vec p) {
      var zoneByKey = buckets.get(id);
      if (zoneByKey == null || Math.abs(p.x()) > 1e7 || Math.abs(p.z()) > 1e7) {
        return null;
      }

      var bucket = zoneByKey.get(key(cell(p.x()), cell(p.z())));
      if (bucket != null) {
        for (Zone currentZone : bucket) {
          if (currentZone.wade(p)) {
            return currentZone;
          }
        }
      }

      return null;
    }
  }

  private final Grid grid;
  private final Map<Integer, Sample> observations = new HashMap<>();
  private final Map<Integer, Long> lastFluidContactNanos = new HashMap<>();
  private final Map<Integer, Long> lastAreaContactNanos = new HashMap<>();
  private final Consumer<Event> publish;
  private final boolean drag;
  private final LiveWaterPatches waves;
  private final ArrayDeque<WaveContact> contacts = new ArrayDeque<>();

  public record WaveContact(int actor, ContactResult result) {}

  public List<WaveContact> drainContacts() {
    var output = List.copyOf(contacts);
    contacts.clear();
    return output;
  }

  public List<LiveWaterPatches.NormalSample> normals(int limit) {
    if (limit < 0 || limit > 256) {
      throw new IllegalArgumentException("Expected at most 256 samples");
    }
    return waves == null ? List.of() : waves.snapshot(limit);
  }

  public Optional<LiveWaterPatches.RuntimeStats> fluidStats() {
    return waves == null ? Optional.empty() : Optional.of(waves.stats());
  }

  private void remember(int actor, ContactResult result) {
    if (contacts.size() == 96) {
      contacts.removeFirst();
    }
    contacts.addLast(new WaveContact(actor, result));
  }

  /** Area effect input must already be approved by the authoritative skill system. */
  public Optional<ContactResult> areaContact(int actor, Vec impulseVelocity, long now) {
    Sample current = observations.get(actor);
    if (waves == null || current == null || current.zone == null) {
      return Optional.empty();
    }
    long elapsed = now - current.time;
    if (elapsed < 0L || elapsed > 500_000_000L) {
      return Optional.empty();
    }
    Long lastArea = lastAreaContactNanos.get(actor);
    if (lastArea != null && now - lastArea < AREA_CONTACT_COOLDOWN_NANOS) {
      return Optional.empty();
    }
    waves.advance(now);
    var result =
        waves.contact(
            current.zone, current.point, impulseVelocity, WaterInteraction.Action.AREA_SKILL, now);
    if (result.isPresent()) {
      lastAreaContactNanos.put(actor, now);
      remember(actor, result.get());
    }
    return result;
  }

  public WaterZoneInteractionService(List<Zone> zones, boolean drag, Consumer<Event> publish) {
    this(new Grid(zones), drag, publish);
  }

  WaterZoneInteractionService(Grid grid, boolean drag, Consumer<Event> publish) {
    this.grid = grid;
    this.drag = drag;
    // Opt-in requires nav-v2 rectangles. Legacy polygon nav is unchanged by default.
    waves =
        Boolean.getBoolean("jfzr.p10.fluid")
            ? new LiveWaterPatches(grid.terrain(), 4, MIN_PATCH_RESIDENCY_NANOS)
            : null;
    this.publish = Objects.requireNonNull(publish);
  }

  public static List<Zone> load(Path file) throws SQLException, IOException {
    if (Files.size(file) > 8_388_608) {
      throw new IOException("oversized nav");
    }

    String text = Files.readString(file);
    try {
      return new WaterZoneCatalogReader(text).parseZones();
    } catch (IllegalArgumentException ex) {
      throw new SQLException("invalid navigation json: " + ex.getMessage(), ex);
    }
  }


  public Sample update(int actor, String map, Vec point, long now) {
    Sample old = observations.get(actor);
    long elapsed = old == null ? 0L : now - old.time;
    if (old != null && elapsed <= 0L) {
      return old;
    }

    if (waves != null) {
      waves.advance(now);
    }
    double seconds = old == null ? 0.0 : elapsed * 1e-9;
    Vec velocity = estimateVelocity(old, point, seconds);
    Zone zone = grid.at(map, point);
    long last = old == null ? 0L : old.emitted;
    double depth = zone == null ? 0.0 : Math.max(0.0, zone.depth(point));
    boolean arriving = zone != null && arrivesOnWater(zone, old);
    boolean leaving = zone == null && old != null && old.zone != null;
    boolean moving = velocity.planar() > .15 || velocity.y() < -3.5;
    long interval = velocity.planar() < 3.5 ? 390_000_000L : 175_000_000L;
    if (arriving || leaving || (zone != null && moving && now - last >= interval)) {
      String effect = leaving ? "" : FluidDragModel.effect(velocity, depth);
      Event event =
          new Event(
              actor,
              phase(arriving, leaving),
              effect,
              point,
              depth,
              FluidDragModel.energy(velocity, depth));
      velocity = applyFluidContact(actor, event, zone, velocity, now, interval);
      publish.accept(event);
      last = now;
    }
    if (zone != null && drag) {
      velocity = FluidDragModel.attenuate(velocity, depth, zone.drag, seconds);
    }

    var state = new Sample(point, velocity, now, last, zone);
    observations.put(actor, state);
    return state;
  }

  private Vec applyFluidContact(
      int actor, Event event, Zone zone, Vec velocity, long now, long interval) {
    if (waves == null || zone == null) {
      return velocity;
    }
    Long lastFluid = lastFluidContactNanos.get(actor);
    if (lastFluid != null && now - lastFluid < interval) {
      return velocity;
    }
    var contact = waves.onEvent(event, zone, velocity, now);
    if (contact.isEmpty()) {
      return velocity;
    }
    lastFluidContactNanos.put(actor, now);
    remember(actor, contact.get());
    return LiveWaterPatches.reactedVelocity(velocity, contact.get());
  }

  private boolean arrivesOnWater(Zone zone, Sample old) {
    if (old == null || old.zone == null || !zone.map.equals(old.zone.map)) {
      return true;
    }
    // The fluid patch key includes the surface elevation, not just the map name.
    return waves != null && Double.compare(zone.y(), old.zone.y()) != 0;
  }

  private static String phase(boolean arriving, boolean leaving) {
    if (leaving) {
      return "exit";
    }
    return arriving ? "enter" : "step";
  }

  private static Vec estimateVelocity(Sample old, Vec point, double seconds) {
    if (old == null || seconds > 2.0) {
      return Vec.ZERO;
    }
    double velocityDt = Math.max(seconds, MIN_VELOCITY_DT_SECONDS);
    double vx = (point.x() - old.point.x()) / velocityDt;
    double vy = (point.y() - old.point.y()) / velocityDt;
    double vz = (point.z() - old.point.z()) / velocityDt;
    if (!Double.isFinite(vx) || !Double.isFinite(vy) || !Double.isFinite(vz)) {
      return Vec.ZERO;
    }
    double speed = Math.hypot(Math.hypot(vx, vy), vz);
    if (!Double.isFinite(speed)) {
      return Vec.ZERO;
    }
    if (speed > MAX_OBSERVED_SPEED) {
      double scale = MAX_OBSERVED_SPEED / speed;
      return new Vec(vx * scale, vy * scale, vz * scale);
    }
    return new Vec(vx, vy, vz);
  }

  public boolean canFish(int actor, long now) {
    Sample sample = observations.get(actor);
    if (sample == null || sample.zone == null || sample.velocity.planar() > .5) {
      return false;
    }
    long elapsed = now - sample.time;
    return elapsed >= 0L && elapsed <= 5_000_000_000L;
  }

  public void forget(int actor) {
    observations.remove(actor);
    lastFluidContactNanos.remove(actor);
    lastAreaContactNanos.remove(actor);
    contacts.removeIf(contact -> contact.actor() == actor);
  }

  public void clear() {
    observations.clear();
    lastFluidContactNanos.clear();
    lastAreaContactNanos.clear();
    contacts.clear();
    if (waves != null) {
      waves.clear();
    }
  }
}
