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
        if (a.z() == b.z()
            && b.x() == c.x()
            && c.z() == d.z()
            && d.x() == a.x()
            && c.x() > a.x()
            && c.z() > a.z()) {
          double u = (p.x() - a.x()) / (c.x() - a.x()), v = (p.z() - a.z()) / (c.z() - a.z());
          return (1 - v) * ((1 - u) * a.y() + u * b.y()) + v * ((1 - u) * d.y() + u * c.y());
        }
      }
      double numerator = 0, denominator = 0;
      for (Vec v : vertices) {
        double d = Math.max(1e-10, Math.pow(v.x() - p.x(), 2) + Math.pow(v.z() - p.z(), 2));
        numerator += v.y() / d;
        denominator += 1 / d;
      }
      return numerator / denominator;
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

  private void remember(int actor, ContactResult result) {
    if (contacts.size() == 96) {
      contacts.removeFirst();
    }
    contacts.addLast(new WaveContact(actor, result));
  }

  /** Area effect input must already be approved by the authoritative skill system. */
  public Optional<ContactResult> areaContact(int actor, Vec impulseVelocity, long now) {
    Sample current = observations.get(actor);
    if (waves == null
        || current == null
        || current.zone == null
        || now < current.time
        || now - current.time > 500_000_000L) {
      return Optional.empty();
    }
    waves.advance(now);
    var result =
        waves.contact(
            current.zone, current.point, impulseVelocity, WaterInteraction.Action.AREA_SKILL, now);
    result.ifPresent(contact -> remember(actor, contact));
    return result;
  }

  public WaterZoneInteractionService(List<Zone> zones, boolean drag, Consumer<Event> publish) {
    this(new Grid(zones), drag, publish);
  }

  WaterZoneInteractionService(Grid grid, boolean drag, Consumer<Event> publish) {
    this.grid = grid;
    this.drag = drag;
    // Opt-in requires nav-v2 rectangles. Legacy polygon nav is unchanged by default.
    waves = Boolean.getBoolean("jfzr.p10.fluid") ? new LiveWaterPatches(grid.terrain(), 4) : null;
    this.publish = Objects.requireNonNull(publish);
  }

  public static List<Zone> load(Path file) throws SQLException, IOException {
    if (Files.size(file) > 8_388_608) {
      throw new IOException("oversized nav");
    }

    String text = Files.readString(file);
    try {
      return new StreamZoneParser(text).parseZones();
    } catch (IllegalArgumentException ex) {
      throw new SQLException("invalid navigation json: " + ex.getMessage(), ex);
    }
  }

  private static final class StreamZoneParser {
    private final String json;
    private final int length;
    private int cursor;
    private final Map<String, String> mapPool = new HashMap<>(32);
    private double[] horizontal = new double[16],
        vertical = new double[16],
        depths = new double[16];

    StreamZoneParser(String entryValue) {
      this.json = entryValue;
      this.length = entryValue.length();
    }

    List<Zone> parseZones() throws SQLException {
      skipWs();
      expect('{');
      List<Zone> result = null;
      skipWs();
      if (cursor < length && json.charAt(cursor) == '}') {
        cursor++;
        skipWs();
        ensureEof();
        return List.of();
      }
      while (true) {
        skipWs();
        String key = str();
        skipWs();
        expect(':');
        if ("zones".equals(key)) {
          result = readZonesArray();
        } else {
          skipValue();
        }
        skipWs();
        if (cursor >= length) {
          throw new IllegalArgumentException("unclosed root");
        }

        char ch = json.charAt(cursor++);
        if (ch == '}') {
          break;
        }

        if (ch != ',') {
          throw new IllegalArgumentException("expected , or }");
        }
      }
      skipWs();
      ensureEof();
      return result == null ? List.of() : List.copyOf(result);
    }

    private void ensureEof() {
      if (cursor != length) {
        throw new IllegalArgumentException("trailing content");
      }
    }

    private void expect(char want) {
      if (cursor >= length || json.charAt(cursor) != want) {
        throw new IllegalArgumentException("expected " + want);
      }

      cursor++;
    }

    private void skipWs() {
      while (cursor < length) {
        char c = json.charAt(cursor);
        if (c == ' ' || c == '\t' || c == '\r' || c == '\n') {
          cursor++;
        } else {
          break;
        }
      }
    }

    private List<Zone> readZonesArray() throws SQLException {
      skipWs();
      if (cursor < length && json.charAt(cursor) == 'n') {
        lit("null");
        return List.of();
      }
      expect('[');
      var out = new ArrayList<Zone>(1024);
      var points = new ArrayList<Vec>(8);
      skipWs();
      if (cursor < length && json.charAt(cursor) == ']') {
        cursor++;
        return out;
      }
      while (true) {
        Zone currentZone = readZoneObject(points);
        if (currentZone != null) {
          out.add(currentZone);
        }

        skipWs();
        if (cursor >= length) {
          throw new IllegalArgumentException("unclosed zones");
        }

        char ch = json.charAt(cursor++);
        if (ch == ']') {
          return out;
        }

        if (ch != ',') {
          throw new IllegalArgumentException("expected , or ]");
        }
      }
    }

    private Zone readZoneObject(ArrayList<Vec> points) throws SQLException {
      skipWs();
      expect('{');
      skipWs();
      if (cursor < length && json.charAt(cursor) == '}') {
        cursor++;
        throw new SQLException("missing navigation field 2");
      }
      ZoneFields fields = new ZoneFields();
      while (true) {
        skipWs();
        String fieldName = str();
        skipWs();
        expect(':');
        fields.accept(fieldName);
        skipWs();
        if (cursor >= length) {
          throw new IllegalArgumentException("unclosed zone");
        }
        char delimiter = json.charAt(cursor++);
        if (delimiter == '}') {
          return fields.finish(points);
        }
        if (delimiter != ',') {
          throw new IllegalArgumentException("expected , or }");
        }
      }
    }

    /** Fields arrive in arbitrary order. A missing array differs from an explicit empty one. */
    private final class ZoneFields {
      private String map;
      private double surfaceY = Double.NaN;
      private double limit = Double.NaN;
      private double drag = Double.NaN;
      private boolean hasSurface;
      private boolean hasLimit;
      private boolean hasDrag;
      private boolean hasPolygon;
      private boolean hasDepth;
      private int vertexCount;
      private int depthCount;

      void accept(String fieldName) throws SQLException {
        switch (fieldName) {
          case "map" -> {
            skipWs();
            if (cursor >= length || json.charAt(cursor) != '"') {
              throw new SQLException("missing navigation field 2");
            }
            map = mapPool.computeIfAbsent(str(), mapName -> mapName);
          }
          case "surfaceY" -> {
            surfaceY = readRequiredDouble(3);
            hasSurface = true;
          }
          case "limit" -> {
            limit = readRequiredDouble(4);
            hasLimit = true;
          }
          case "drag" -> {
            drag = readRequiredDouble(5);
            hasDrag = true;
          }
          case "polygon" -> {
            vertexCount = readPolygon();
            hasPolygon = true;
          }
          case "depth" -> {
            depthCount = readDepths();
            hasDepth = true;
          }
          default -> skipValue();
        }
      }

      Zone finish(ArrayList<Vec> points) throws SQLException {
        if (!hasPolygon || !hasDepth) {
          throw new SQLException("missing navigation polygon/depth");
        }

        if (vertexCount == 0) {
          return null;
        }

        if (map == null) {
          throw new SQLException("missing navigation field 2");
        }

        if (!hasSurface) {
          throw new SQLException("missing navigation field 3");
        }

        if (!hasLimit) {
          throw new SQLException("missing navigation field 4");
        }

        if (!hasDrag) {
          throw new SQLException("missing navigation field 5");
        }

        if (depthCount < vertexCount) {
          throw new SQLException("missing navigation field 7");
        }

        points.clear();
        for (int k = 0; k < vertexCount; k++) {
          points.add(new Vec(horizontal[k], depths[k], vertical[k]));
        }

        return new Zone(map, points, surfaceY, limit, drag);
      }
    }

    private int readPolygon() throws SQLException {
      skipWs();
      if (cursor >= length || json.charAt(cursor) != '[') {
        throw new SQLException("missing navigation polygon");
      }

      cursor++;
      int count = 0;
      skipWs();
      if (cursor < length && json.charAt(cursor) == ']') {
        cursor++;
        return 0;
      }
      while (true) {
        skipWs();
        if (cursor >= length || json.charAt(cursor) != '[') {
          throw new SQLException("missing navigation field 6");
        }

        cursor++;
        double x = readRequiredDouble(6);
        skipWs();
        expect(',');
        double z = readRequiredDouble(8);
        skipWs();
        while (cursor < length && json.charAt(cursor) == ',') {
          cursor++;
          skipValue();
          skipWs();
        }
        expect(']');
        if (count >= horizontal.length) {
          horizontal = Arrays.copyOf(horizontal, horizontal.length * 2);
          vertical = Arrays.copyOf(vertical, vertical.length * 2);
        }
        horizontal[count] = x;
        vertical[count] = z;
        count++;
        skipWs();
        if (cursor >= length) {
          throw new IllegalArgumentException("unclosed polygon");
        }

        char ch = json.charAt(cursor++);
        if (ch == ']') {
          return count;
        }

        if (ch != ',') {
          throw new IllegalArgumentException("expected , or ]");
        }
      }
    }

    private int readDepths() throws SQLException {
      skipWs();
      if (cursor >= length || json.charAt(cursor) != '[') {
        throw new SQLException("missing navigation depth");
      }

      cursor++;
      int count = 0;
      skipWs();
      if (cursor < length && json.charAt(cursor) == ']') {
        cursor++;
        return 0;
      }
      while (true) {
        double d = readRequiredDouble(7);
        if (count >= depths.length) {
          depths = Arrays.copyOf(depths, depths.length * 2);
        }

        depths[count++] = d;
        skipWs();
        if (cursor >= length) {
          throw new IllegalArgumentException("unclosed depth");
        }

        char ch = json.charAt(cursor++);
        if (ch == ']') {
          return count;
        }

        if (ch != ',') {
          throw new IllegalArgumentException("expected , or ]");
        }
      }
    }

    private double readRequiredDouble(int field) throws SQLException {
      skipWs();
      if (cursor >= length) {
        throw new SQLException("missing navigation field " + field);
      }

      char c = json.charAt(cursor);
      if (!(c == '-' || (c >= '0' && c <= '9'))) {
        throw new SQLException("missing navigation field " + field);
      }

      return readDouble();
    }

    private void skipValue() {
      skipWs();
      if (cursor >= length) {
        throw new IllegalArgumentException("unexpected eof");
      }

      char c = json.charAt(cursor);
      switch (c) {
        case '{' -> {
          cursor++;
          skipWs();
          if (cursor < length && json.charAt(cursor) == '}') {
            cursor++;
            return;
          }
          while (true) {
            skipWs();
            str();
            skipWs();
            expect(':');
            skipValue();
            skipWs();
            if (cursor >= length) {
              throw new IllegalArgumentException("unclosed obj");
            }

            char ch = json.charAt(cursor++);
            if (ch == '}') {
              return;
            }

            if (ch != ',') {
              throw new IllegalArgumentException("expected , or }");
            }
          }
        }
        case '[' -> {
          cursor++;
          skipWs();
          if (cursor < length && json.charAt(cursor) == ']') {
            cursor++;
            return;
          }
          while (true) {
            skipValue();
            skipWs();
            if (cursor >= length) {
              throw new IllegalArgumentException("unclosed arr");
            }

            char ch = json.charAt(cursor++);
            if (ch == ']') {
              return;
            }

            if (ch != ',') {
              throw new IllegalArgumentException("expected , or ]");
            }
          }
        }
        case '"' -> str();
        case 't' -> lit("true");
        case 'f' -> lit("false");
        case 'n' -> lit("null");
        default -> readDouble();
      }
    }

    private String str() {
      if (cursor >= length || json.charAt(cursor) != '"') {
        throw new IllegalArgumentException("expected string");
      }

      cursor++;
      int start = cursor;
      while (cursor < length) {
        char c = json.charAt(cursor);
        if (c == '"') {
          String currentText = json.substring(start, cursor);
          cursor++;
          return currentText;
        }
        if (c == '\\') {
          break;
        }

        if (c < 0x20) {
          throw new IllegalArgumentException("control char");
        }

        cursor++;
      }
      var decoded = new StringBuilder(json.substring(start, cursor));
      while (cursor < length) {
        char c = json.charAt(cursor++);
        if (c == '"') {
          return decoded.toString();
        }

        if (c == '\\') {
          if (cursor >= length) {
            throw new IllegalArgumentException("eof in escape");
          }

          char e = json.charAt(cursor++);
          switch (e) {
            case '"', '\\', '/' -> decoded.append(e);
            case 'b' -> decoded.append('\b');
            case 'f' -> decoded.append('\f');
            case 'n' -> decoded.append('\n');
            case 'r' -> decoded.append('\r');
            case 't' -> decoded.append('\t');
            case 'u' -> {
              if (cursor + 4 > length) {
                throw new IllegalArgumentException("bad unicode");
              }

              decoded.append((char) Integer.parseInt(json, cursor, cursor + 4, 16));
              cursor += 4;
            }
            default -> throw new IllegalArgumentException("bad escape");
          }
        } else {
          if (c < 0x20) {
            throw new IllegalArgumentException("control char");
          }

          decoded.append(c);
        }
      }
      throw new IllegalArgumentException("unclosed string");
    }

    private void lit(String word) {
      if (!json.regionMatches(cursor, word, 0, word.length())) {
        throw new IllegalArgumentException("bad literal");
      }

      cursor += word.length();
    }

    private double readDouble() {
      int start = cursor;
      boolean neg = false;
      if (cursor < length && json.charAt(cursor) == '-') {
        neg = true;
        cursor++;
      }
      long intPart = 0;
      int digits = 0;
      while (cursor < length) {
        char c = json.charAt(cursor);
        if (c >= '0' && c <= '9') {
          intPart = intPart * 10 + (c - '0');
          digits++;
          cursor++;
        } else {
          break;
        }
      }
      if (digits == 0) {
        throw new IllegalArgumentException("bad number");
      }

      if (digits <= 15 && cursor < length && json.charAt(cursor) == '.') {
        int dot = cursor++;
        long frac = 0;
        double scale = 1.0;
        int fdigits = 0;
        while (cursor < length) {
          char c = json.charAt(cursor);
          if (c >= '0' && c <= '9') {
            if (fdigits < 15) {
              frac = frac * 10 + (c - '0');
              scale *= 10.0;
            }
            fdigits++;
            cursor++;
          } else {
            break;
          }
        }
        if (fdigits == 0) {
          throw new IllegalArgumentException("bad fraction");
        }

        if (cursor >= length || (json.charAt(cursor) != 'e' && json.charAt(cursor) != 'E')) {
          if (digits + fdigits <= 15) {
            double val = intPart + (frac / scale);
            return neg ? -val : val;
          }
          return Double.parseDouble(json.substring(start, cursor));
        }
        cursor = dot;
      } else if (digits <= 15
          && (cursor >= length
              || (json.charAt(cursor) != '.'
                  && json.charAt(cursor) != 'e'
                  && json.charAt(cursor) != 'E'))) {
        return neg ? -(double) intPart : (double) intPart;
      }
      return readPreciseNumber(start);
    }

    private double readPreciseNumber(int start) {
      if (cursor < length && json.charAt(cursor) == '.') {
        cursor++;
        int f = 0;
        while (cursor < length && json.charAt(cursor) >= '0' && json.charAt(cursor) <= '9') {
          cursor++;
          f++;
        }
        if (f == 0) {
          throw new IllegalArgumentException("bad fraction");
        }
      }
      if (cursor < length && (json.charAt(cursor) == 'e' || json.charAt(cursor) == 'E')) {
        cursor++;
        if (cursor < length && (json.charAt(cursor) == '+' || json.charAt(cursor) == '-')) {
          cursor++;
        }

        int e = 0;
        while (cursor < length && json.charAt(cursor) >= '0' && json.charAt(cursor) <= '9') {
          cursor++;
          e++;
        }
        if (e == 0) {
          throw new IllegalArgumentException("bad exponent");
        }
      }
      return Double.parseDouble(json.substring(start, cursor));
    }
  }

  public Sample update(int actor, String map, Vec point, long now) {
    Sample old = observations.get(actor);
    if (old != null && now <= old.time) {
      return old;
    }

    if (waves != null) {
      waves.advance(now);
    }
    double seconds = old == null ? 0 : (now - old.time) * 1e-9;
    Vec velocity =
        old == null || seconds > 2 ? Vec.ZERO : point.minus(old.point).scale(1. / seconds);
    Zone zone = grid.at(map, point);
    long last = old == null ? 0 : old.emitted;
    double depth = zone == null ? 0 : zone.depth(point);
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
      if (waves != null) {
        var contact = waves.onEvent(event, zone, velocity, now);
        if (contact.isPresent()) {
          remember(actor, contact.get());
          velocity = LiveWaterPatches.reactedVelocity(velocity, contact.get());
        }
      }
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

  public boolean canFish(int actor, long now) {
    Sample sample = observations.get(actor);
    return sample != null
        && sample.zone != null
        && sample.velocity.planar() <= .5
        && now >= sample.time
        && now - sample.time <= 5_000_000_000L;
  }

  public void forget(int actor) {
    observations.remove(actor);
    contacts.removeIf(contact -> contact.actor() == actor);
  }

  public void clear() {
    observations.clear();
    contacts.clear();
    if (waves != null) {
      waves.clear();
    }
  }
}
