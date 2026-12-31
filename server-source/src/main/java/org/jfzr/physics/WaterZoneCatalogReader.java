// 【模块职责】把水区目录 JSON 字段转换为原生水面多边形、逐顶点深度与拖曳参数。
// 【上游入口与下游输出】WaterZoneInteractionService.load 传入文本，经同一 JSON 游标构建只读区域列表。
// 【线程模型与不变量】字段顺序任意，空区域与缺失字段处理保持不同，临时数组只在本次加载内复用。
// 【安全修改指南】复测真实导航文件和隔离空区域；不要把自由水面观测当作角色移动限制。
package org.jfzr.physics;

import java.sql.SQLException;
import java.util.*;
import org.jfzr.physics.WaterZoneInteractionService.Zone;

final class WaterZoneCatalogReader {
  private static final int MAX_ZONE_VERTICES = 1024;
  private static final int MAX_ZONES = 65536;

  private final WaterZoneJsonCursor input;

  private final Map<String, String> mapPool = new HashMap<>(32);

  private double[] horizontal = new double[16],
      vertical = new double[16],
      depths = new double[16];

  WaterZoneCatalogReader(String text) {
    input = new WaterZoneJsonCursor(text);
  }

  List<Zone> parseZones() throws SQLException {
    input.skipWs();
    input.expect('{');
    List<Zone> result = null;
    input.skipWs();
    if (input.cursor < input.length && input.json.charAt(input.cursor) == '}') {
      input.cursor++;
      input.skipWs();
      input.ensureEof();
      return List.of();
    }
    while (true) {
      input.skipWs();
      String key = input.str();
      input.skipWs();
      input.expect(':');
      if ("zones".equals(key)) {
        result = readZonesArray();
      } else {
        input.skipValue();
      }
      input.skipWs();
      if (input.cursor >= input.length) {
        throw new IllegalArgumentException("unclosed root");
      }

      char ch = input.json.charAt(input.cursor++);
      if (ch == '}') {
        break;
      }

      if (ch != ',') {
        throw new IllegalArgumentException("expected , or }");
      }
    }
    input.skipWs();
    input.ensureEof();
    return result == null ? List.of() : List.copyOf(result);
  }

  private List<Zone> readZonesArray() throws SQLException {
    input.skipWs();
    if (input.cursor < input.length && input.json.charAt(input.cursor) == 'n') {
      input.lit("null");
      return List.of();
    }
    input.expect('[');
    var out = new ArrayList<Zone>(1024);
    var points = new ArrayList<Vec>(8);
    input.skipWs();
    if (input.cursor < input.length && input.json.charAt(input.cursor) == ']') {
      input.cursor++;
      return out;
    }
    int zoneEntries = 0;
    while (true) {
      if (++zoneEntries > MAX_ZONES) {
        throw new IllegalArgumentException("too many water zones");
      }
      Zone currentZone = readZoneObject(points);
      if (currentZone != null) {
        out.add(currentZone);
      }

      input.skipWs();
      if (input.cursor >= input.length) {
        throw new IllegalArgumentException("unclosed zones");
      }

      char ch = input.json.charAt(input.cursor++);
      if (ch == ']') {
        return out;
      }

      if (ch != ',') {
        throw new IllegalArgumentException("expected , or ]");
      }
    }
  }

  private Zone readZoneObject(ArrayList<Vec> points) throws SQLException {
    input.skipWs();
    input.expect('{');
    input.skipWs();
    if (input.cursor < input.length && input.json.charAt(input.cursor) == '}') {
      input.cursor++;
      throw new SQLException("missing navigation field 2");
    }
    ZoneFields fields = new ZoneFields();
    while (true) {
      input.skipWs();
      String fieldName = input.str();
      input.skipWs();
      input.expect(':');
      fields.accept(fieldName);
      input.skipWs();
      if (input.cursor >= input.length) {
        throw new IllegalArgumentException("unclosed zone");
      }
      char delimiter = input.json.charAt(input.cursor++);
      if (delimiter == '}') {
        return fields.finish(points);
      }
      if (delimiter != ',') {
        throw new IllegalArgumentException("expected , or }");
      }
    }
  }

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
          input.skipWs();
          if (input.cursor >= input.length || input.json.charAt(input.cursor) != '"') {
            throw new SQLException("missing navigation field 2");
          }
          map = mapPool.computeIfAbsent(input.str(), mapName -> mapName);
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
        default -> input.skipValue();
      }
    }

    Zone finish(ArrayList<Vec> points) throws SQLException {
      if (!hasPolygon || !hasDepth) {
        throw new SQLException("missing navigation polygon/depth");
      }

      if (vertexCount == 0) {
        validateEmptyZoneFields();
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
      if (depthCount > vertexCount) {
        throw new IllegalArgumentException("excess depth entries");
      }

      points.clear();
      for (int k = 0; k < vertexCount; k++) {
        points.add(new Vec(horizontal[k], depths[k], vertical[k]));
      }

      return new Zone(map, points, surfaceY, limit, drag);
    }

    private void validateEmptyZoneFields() {
      if (depthCount > 0) {
        throw new IllegalArgumentException("excess depth entries");
      }
      if (map != null && map.isBlank()) {
        throw new IllegalArgumentException("invalid navigation zone");
      }
      if (hasSurface && !Double.isFinite(surfaceY)) {
        throw new IllegalArgumentException("invalid navigation zone");
      }
      if (hasLimit && (!Double.isFinite(limit) || limit < 0.0 || limit > 1.2)) {
        throw new IllegalArgumentException("invalid navigation zone");
      }
      if (hasDrag && (!Double.isFinite(drag) || drag < 0.0 || drag > 12.0)) {
        throw new IllegalArgumentException("invalid navigation zone");
      }
    }
  }

  private int readPolygon() throws SQLException {
    input.skipWs();
    if (input.cursor >= input.length || input.json.charAt(input.cursor) != '[') {
      throw new SQLException("missing navigation polygon");
    }

    input.cursor++;
    int count = 0;
    input.skipWs();
    if (input.cursor < input.length && input.json.charAt(input.cursor) == ']') {
      input.cursor++;
      return 0;
    }
    while (true) {
      if (count >= MAX_ZONE_VERTICES) {
        throw new IllegalArgumentException("too many polygon vertices");
      }
      input.skipWs();
      if (input.cursor >= input.length || input.json.charAt(input.cursor) != '[') {
        throw new SQLException("missing navigation field 6");
      }

      input.cursor++;
      double x = readRequiredDouble(6);
      input.skipWs();
      input.expect(',');
      double z = readRequiredDouble(8);
      input.skipWs();
      while (input.cursor < input.length && input.json.charAt(input.cursor) == ',') {
        input.cursor++;
        input.skipValue();
        input.skipWs();
      }
      input.expect(']');
      storeVertex(count, x, z);
      count++;
      input.skipWs();
      if (input.cursor >= input.length) {
        throw new IllegalArgumentException("unclosed polygon");
      }

      char ch = input.json.charAt(input.cursor++);
      if (ch == ']') {
        return count;
      }

      if (ch != ',') {
        throw new IllegalArgumentException("expected , or ]");
      }
    }
  }

  private void storeVertex(int count, double x, double z) {
    if (count >= horizontal.length) {
      int nextCapacity = Math.min(MAX_ZONE_VERTICES, horizontal.length * 2);
      horizontal = Arrays.copyOf(horizontal, nextCapacity);
      vertical = Arrays.copyOf(vertical, nextCapacity);
    }
    horizontal[count] = x;
    vertical[count] = z;
  }

  private int readDepths() throws SQLException {
    input.skipWs();
    if (input.cursor >= input.length || input.json.charAt(input.cursor) != '[') {
      throw new SQLException("missing navigation depth");
    }

    input.cursor++;
    int count = 0;
    input.skipWs();
    if (input.cursor < input.length && input.json.charAt(input.cursor) == ']') {
      input.cursor++;
      return 0;
    }
    while (true) {
      if (count >= MAX_ZONE_VERTICES) {
        throw new IllegalArgumentException("too many depth entries");
      }
      double d = readRequiredDouble(7);
      if (count >= depths.length) {
        depths = Arrays.copyOf(depths, Math.min(MAX_ZONE_VERTICES, depths.length * 2));
      }

      depths[count++] = d;
      input.skipWs();
      if (input.cursor >= input.length) {
        throw new IllegalArgumentException("unclosed depth");
      }

      char ch = input.json.charAt(input.cursor++);
      if (ch == ']') {
        return count;
      }

      if (ch != ',') {
        throw new IllegalArgumentException("expected , or ]");
      }
    }
  }

  private double readRequiredDouble(int field) throws SQLException {
    input.skipWs();
    if (input.cursor >= input.length) {
      throw new SQLException("missing navigation field " + field);
    }

    char c = input.json.charAt(input.cursor);
    if (!(c == '-' || (c >= '0' && c <= '9'))) {
      throw new SQLException("missing navigation field " + field);
    }

    return input.readDouble();
  }
}
