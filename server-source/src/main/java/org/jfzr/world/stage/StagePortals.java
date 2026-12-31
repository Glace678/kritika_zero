/* 【模块职责】校验双端传送门的关卡身份、端点、扇区几何与出生边距，返回有证明的有向出口。
 * 【上游入口与下游输出】StageGraph 的原生链接交由 StageInfoDao 与 WarpGateTable 复用，交付转场坐标。
 * 【线程模型与不变量】无共享可变缓存；错绑、单端、缺门和无高度时不得猜测另一端。
 * 【安全修改指南（供人类与轻量 AI 阅读）】新门类型请独立定义校验规则，跑 UniversalStageRegression 双向核对。
 */

package org.jfzr.world.stage;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import org.jfzr.protocol.NativeRequestEnvelope;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.SdbSectorReader;
import org.jfzr.world.stage.StageGraph.Endpoint;

public final class StagePortals {
  public static final double DEFAULT_GATE_RADIUS = 2.0;
  public static final double DEFAULT_GATE_REACH_TOLERANCE = 6.0;
  public static final String GATE_REACH_TOLERANCE_PROPERTY = "jfzr.warpGateReachTolerance";

  private static final String SECTOR_GATE_POS_SQL =
      "SELECT g.Position FROM WarpGate g"
          + " JOIN Sector s ON g._parent_table='Sector' AND g._parent_row_id=CAST(s.row_id AS TEXT)"
          + " JOIN StageInfo t ON s._parent_table='StageInfo' AND s._parent_row_id=CAST(t.row_id AS TEXT)"
          + " WHERE t.Id=? AND s.Id=? AND g.Id=? AND g.Position IS NOT NULL LIMIT 1";
  private static final String LINK_GATE_POS_SQL =
      "SELECT Position FROM WarpGate"
          + " WHERE _parent_table='WarpGateLinkInfo' AND StageId=? AND SectorId=? AND WarpGateId=?"
          + " AND Position IS NOT NULL LIMIT 1";
  private static final String SECTOR_GATE_EXISTS_SQL =
      "SELECT 1 FROM WarpGate g"
          + " JOIN Sector s ON g._parent_table='Sector' AND g._parent_row_id=CAST(s.row_id AS TEXT)"
          + " JOIN StageInfo t ON s._parent_table='StageInfo' AND s._parent_row_id=CAST(t.row_id AS TEXT)"
          + " WHERE t.Id=? AND s.Id=? AND g.Id=? LIMIT 1";
  private static final String LINK_GATE_EXISTS_SQL =
      "SELECT 1 FROM WarpGate"
          + " WHERE _parent_table='WarpGateLinkInfo' AND StageId=? AND SectorId=? AND WarpGateId=? LIMIT 1";

  private StagePortals() {}

  /** 读取可配置的传送门平面同步容差；非法或负值直接 fail-fast 抛异常，不静默吞错。 */
  public static double reachTolerance() {
    String raw = System.getProperty(GATE_REACH_TOLERANCE_PROPERTY);
    if (raw == null || raw.isBlank()) {
      return DEFAULT_GATE_REACH_TOLERANCE;
    }
    try {
      double parsed = Double.parseDouble(raw.trim());
      if (!Double.isFinite(parsed) || parsed < 0.0) {
        throw new IllegalArgumentException("Invalid " + GATE_REACH_TOLERANCE_PROPERTY + ": " + raw);
      }
      return parsed;
    } catch (NumberFormatException ex) {
      throw new IllegalArgumentException("Invalid " + GATE_REACH_TOLERANCE_PROPERTY + ": " + raw, ex);
    }
  }

  /** 纯几何二维平面距离校验（仅 X/Z 轴）；缺省或零半径按 DEFAULT_GATE_RADIUS 兜底。 */
  public static boolean withinGateReach(
      double gateX, double gateZ, Double rawRadius, double playerX, double playerZ, double tolerance) {
    if (!Double.isFinite(gateX) || !Double.isFinite(gateZ)
        || !Double.isFinite(playerX) || !Double.isFinite(playerZ)
        || !Double.isFinite(tolerance) || tolerance < 0.0) {
      return false;
    }
    if (rawRadius != null && (!Double.isFinite(rawRadius) || rawRadius < 0.0)) {
      return false;
    }
    double effectiveRadius = (rawRadius == null || rawRadius == 0.0) ? DEFAULT_GATE_RADIUS : rawRadius;
    double limit = effectiveRadius + tolerance;
    if (!Double.isFinite(limit)) {
      return false;
    }
    double distance = Math.hypot(playerX - gateX, playerZ - gateZ);
    return Double.isFinite(distance) && distance <= limit;
  }

  /** 校验坐标是否位于指定传送门的可达二维半径（门半径与容差之和）内；缺省或零半径按安全正容差兜底。 */
  public static boolean withinGateReach(
      StageGraph stage, String sectorId, String gateId, double x, double z, double tolerance) {
    if (stage == null || sectorId == null || gateId == null) {
      return false;
    }
    var sector = stage.sectors().get(sectorId);
    if (sector == null) {
      return false;
    }
    var gate = sector.gates().get(gateId);
    if (gate == null || gate.position() == null) {
      return false;
    }
    return withinGateReach(gate.position().x(), gate.position().z(), gate.radius(), x, z, tolerance);
  }

  /** 基于 SdbSectorReader.Gate 几何记录校验玩家场景坐标；scenePosition 为空或非有限一律拒绝。 */
  public static boolean withinGateReach(
      SdbSectorReader.Gate gate, float[] scenePosition, double tolerance) {
    if (gate == null || !hasFiniteScenePosition(scenePosition)) {
      return false;
    }
    double[] pos = SdbSectorReader.parseVec(gate.position());
    if (pos == null || pos.length < 2) {
      return false;
    }
    Double radius;
    String rawRadius = gate.radius();
    if (rawRadius == null || rawRadius.isBlank()) {
      radius = null;
    } else {
      try {
        radius = Double.parseDouble(rawRadius.trim());
      } catch (NumberFormatException ex) {
        return false;
      }
    }
    return withinGateReach(
        pos[0], pos[pos.length - 1], radius, scenePosition[0], scenePosition[2], tolerance);
  }

  /** 在已加载的 SdbSectorReader.Gate 列表中匹配目标门并校验平面距离。 */
  public static boolean withinGateReach(
      List<SdbSectorReader.Gate> gates, String gateId, float[] scenePosition, double tolerance) {
    if (gates == null || isBlank(gateId) || !hasFiniteScenePosition(scenePosition)) {
      return false;
    }
    for (SdbSectorReader.Gate gate : gates) {
      if (gate != null && gateId.equals(gate.id())) {
        return withinGateReach(gate, scenePosition, tolerance);
      }
    }
    return false;
  }

  /** 优先使用 StageGraph，缺失时回退 SQLite SdbSectorReader.gates 与 WarpGate 坐标表执行近距离校验。 */
  public static boolean withinGateReach(
      StageGraph stage, Connection connection, String stageId, String sectorId,
      String gateId, float[] scenePosition, double tolerance) throws SQLException {
    if (!hasFiniteScenePosition(scenePosition)
        || isBlank(stageId) || isBlank(sectorId) || isBlank(gateId)) {
      return false;
    }
    if (stage != null) {
      return withinGateReach(stage, sectorId, gateId, scenePosition[0], scenePosition[2], tolerance);
    }
    if (connection == null) {
      return false;
    }
    long sectorRowId = SdbSectorReader.sectorRowId(connection, stageId, sectorId);
    if (sectorRowId >= 0L) {
      List<SdbSectorReader.Gate> gates = SdbSectorReader.gates(connection, sectorRowId);
      if (!gates.isEmpty()) {
        return withinGateReach(gates, gateId, scenePosition, tolerance);
      }
    }
    double[] fallbackPos = queryFallbackGatePosition(connection, stageId, sectorId, gateId);
    if (fallbackPos == null || fallbackPos.length < 2) {
      return false;
    }
    return withinGateReach(
        fallbackPos[0], fallbackPos[fallbackPos.length - 1], null,
        scenePosition[0], scenePosition[2], tolerance);
  }

  /** SQLite 静态表存在性查询（供无 StageGraph 时校核传送门 ID）。 */
  public static boolean hasStaticGate(
      Connection connection, String stageId, String sectorId, String gateId) throws SQLException {
    if (connection == null || isBlank(stageId) || isBlank(sectorId) || isBlank(gateId)) {
      return false;
    }
    if (!tableExists(connection, "WarpGate")) {
      return false;
    }
    if (tableExists(connection, "Sector") && tableExists(connection, "StageInfo")
        && queryExists(connection, SECTOR_GATE_EXISTS_SQL, stageId, sectorId, gateId)) {
      return true;
    }
    return queryExists(connection, LINK_GATE_EXISTS_SQL, stageId, sectorId, gateId);
  }

  private static double[] queryFallbackGatePosition(
      Connection connection, String stageId, String sectorId, String gateId) throws SQLException {
    if (!tableExists(connection, "WarpGate")) {
      return null;
    }
    if (tableExists(connection, "Sector") && tableExists(connection, "StageInfo")) {
      String pos = queryString(connection, SECTOR_GATE_POS_SQL, stageId, sectorId, gateId);
      if (pos != null) {
        return SdbSectorReader.parseVec(pos);
      }
    }
    String linkPos = queryString(connection, LINK_GATE_POS_SQL, stageId, sectorId, gateId);
    return linkPos == null ? null : SdbSectorReader.parseVec(linkPos);
  }

  private static boolean hasFiniteScenePosition(float[] scenePosition) {
    return scenePosition != null
        && scenePosition.length >= 3
        && Float.isFinite(scenePosition[0])
        && Float.isFinite(scenePosition[2]);
  }

  private static boolean isBlank(String value) {
    return value == null || value.isBlank();
  }

  private static boolean tableExists(Connection conn, String tableName) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT 1 FROM sqlite_master WHERE type='table' AND name=? LIMIT 1")) {
      ps.setString(1, tableName);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static boolean queryExists(
      Connection conn, String sql, String stageId, String sectorId, String gateId) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, stageId);
      ps.setString(2, sectorId);
      ps.setString(3, gateId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static String queryString(
      Connection conn, String sql, String stageId, String sectorId, String gateId) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, stageId);
      ps.setString(2, sectorId);
      ps.setString(3, gateId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getString(1) : null;
      }
    }
  }

  /** 只接受单个已终止的原生门名，不折叠嵌入的 NUL，也不忽略额外参数。 */
  public static String requestedGate(Packet request) {
    if (request == null || request.opcode() != 0xD753 || request.body() == null) {
      return null;
    }
    try {
      byte[] fields = NativeRequestEnvelope.payload(request, 6, 514);
      var data = ByteBuffer.wrap(fields).order(ByteOrder.LITTLE_ENDIAN);
      int units = Short.toUnsignedInt(data.getShort());
      if (units < 2 || units * 2 != data.remaining() || data.getShort(data.limit() - 2) != 0) {
        return null;
      }
      data.limit(data.limit() - 2);
      String id = StandardCharsets.UTF_16LE.newDecoder().decode(data).toString();
      return id.isBlank() || id.indexOf('\0') >= 0 ? null : id;
    } catch (IllegalArgumentException | CharacterCodingException invalid) {
      return null;
    }
  }

  public static boolean hasGate(StageGraph stage, String sectorId, String gateId) {
    if (stage == null || sectorId == null || gateId == null) {
      return false;
    }
    var sector = stage.sectors().get(sectorId);
    if (sector != null && sector.gates().containsKey(gateId)) {
      return true;
    }
    var endpoint = new Endpoint(stage.id(), sectorId, gateId);
    for (var link : stage.links()) {
      if (link.endpoints().contains(endpoint)) {
        return true;
      }
    }
    return false;
  }

  public static boolean contains(StageGraph stage, Endpoint endpoint) {
    if (!stage.id().equals(endpoint.stage())) {
      return false;
    }
    var sector = stage.sectors().get(endpoint.sector());
    return sector != null && sector.centerY() != null && sector.gates().containsKey(endpoint.gate());
  }

  public static Endpoint destination(StageGraph stage, String sector, String gate) {
    return destination(stage, sector, gate, null);
  }

  public static Endpoint destination(StageGraph stage, String sector, String gate, Endpoint incoming) {
    var origin = new Endpoint(stage.id(), sector, gate);
    if (!contains(stage, origin)) {
      return null;
    }
    Endpoint result = null;
    int routes = 0;
    int matching = 0;
    for (var link : stage.links()) {
      int side = link.endpoints().indexOf(origin);
      if (side < 0 || link.endpoints().size() != 2) {
        continue;
      }
      var target = link.endpoints().get(1 - side);
      if (origin.equals(target) || !contains(stage, target)) {
        return null;
      }
      routes++;
      if (target.equals(incoming)) {
        matching++;
      }
      result = target;
    }
    if (routes > 1) {
      return matching == 1 ? incoming : null;
    }
    return result;
  }

  public static float[] spawn(StageGraph.Sector sector, String gateId, double margin) {
    var gate = sector.gates().get(gateId);
    if (gate == null || sector.centerY() == null || !Double.isFinite(margin) || margin < 0) {
      throw new IllegalArgumentException("Invalid portal geometry for " + sector.id() + "/" + gateId);
    }
    var position = gate.position();
    var direction = gate.direction();
    float[] result = {
        (float) (position.x() + margin * direction.x()), sector.centerY().floatValue(),
        (float) (position.z() + margin * direction.z()), (float) direction.x(), (float) direction.z()
    };
    for (float coordinate : result) {
      if (!Float.isFinite(coordinate)) {
        throw new IllegalArgumentException("Out-of-bounds portal position");
      }
    }
    return result;
  }
}
