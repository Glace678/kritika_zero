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
import org.jfzr.protocol.NativeRequestEnvelope;
import org.jfzr.protocol.Packet;
import org.jfzr.world.stage.StageGraph.Endpoint;

public final class StagePortals {
  public static final double DEFAULT_GATE_RADIUS = 2.0;
  public static final double DEFAULT_GATE_REACH_TOLERANCE = 4.5;

  private StagePortals() {}

  /** 检查关卡图是否包含指定扇区与传送门的静态二维坐标几何。 */
  public static boolean hasGateGeometry(StageGraph stage, String sectorId, String gateId) {
    if (stage == null || sectorId == null || gateId == null) {
      return false;
    }
    var sector = stage.sectors().get(sectorId);
    if (sector == null) {
      return false;
    }
    var gate = sector.gates().get(gateId);
    return gate != null && gate.position() != null;
  }

  /** 使用默认过门近距容差校验坐标是否位于指定传送门的可达二维半径内。 */
  public static boolean withinGateReach(
      StageGraph stage, String sectorId, String gateId, double x, double z) {
    return withinGateReach(stage, sectorId, gateId, x, z, DEFAULT_GATE_REACH_TOLERANCE);
  }

  /** 校验坐标是否位于指定传送门的可达二维半径（门半径与容差之和）内；缺省或零半径按安全正容差兜底。 */
  public static boolean withinGateReach(
      StageGraph stage, String sectorId, String gateId, double x, double z, double tolerance) {
    if (stage == null || sectorId == null || gateId == null) {
      return false;
    }
    if (!Double.isFinite(x) || !Double.isFinite(z) || !Double.isFinite(tolerance) || tolerance < 0.0) {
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
    double gx = gate.position().x();
    double gz = gate.position().z();
    if (!Double.isFinite(gx) || !Double.isFinite(gz)) {
      return false;
    }
    Double rawRadius = gate.radius();
    if (rawRadius != null && (!Double.isFinite(rawRadius) || rawRadius < 0.0)) {
      return false;
    }
    double effectiveRadius = (rawRadius == null || rawRadius == 0.0) ? DEFAULT_GATE_RADIUS : rawRadius;
    double limit = effectiveRadius + tolerance;
    if (!Double.isFinite(limit)) {
      return false;
    }
    double distance = Math.hypot(x - gx, z - gz);
    return Double.isFinite(distance) && distance <= limit;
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
