/*
 * 【模块职责】用完整关卡图查询门、方向与高度，取消章节名匹配和独立文件缓存。
 * 【上游入口与下游输出】GameContext 绑定资源；转场使用同一原始扇区端点和 StagePortals 几何。
 * 【线程模型与不变量】每次返回新数组，不允许外部修改共享图；未声明半径时不得用猜测半径计算。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更门位置与朝向计算先跑 UniversalStageRegression 逐门核对。
 */
package org.jfzr.protocol;

import java.util.HashMap;
import java.util.Map;
import org.jfzr.world.stage.StagePortals;

public final class WarpGateTable {
  private static final double GATE_RADIUS_FACTOR =
      Double.parseDouble(System.getProperty("jfzr.warpGateRadiusFactor", "0.0"));
  private static final double GATE_MARGIN =
      Double.parseDouble(System.getProperty("jfzr.warpGateMargin", "4.0"));

  public static void bindResourceRoot(String root) {
    WaveSpawner.bindResourceRoot(root);
  }

  private WarpGateTable() {}

  public static SectorInfo sector(String stage, String sector) {
    var area = WaveSpawner.view().catalog().sector(stage, sector);
    if (area == null || area.centerY() == null) {
      return null;
    }
    var result = new SectorInfo(area.centerY());
    for (var gate : area.gates().values()) {
      result.gates.put(gate.id(), new double[] {gate.position().x(), gate.position().z()});
      result.dirs.put(gate.id(), new double[] {gate.direction().x(), gate.direction().z()});
      if (gate.radius() != null) {
        result.radius.put(gate.id(), gate.radius());
      }
    }
    return result;
  }

  public static float[] spawn(String stage, String sector, String gateId) {
    var area = WaveSpawner.view().catalog().sector(stage, sector);
    if (area == null || !area.gates().containsKey(gateId)) {
      return null;
    }
    var radius = area.gates().get(gateId).radius();
    double margin = radius == null ? GATE_MARGIN : radius * GATE_RADIUS_FACTOR + GATE_MARGIN;
    return StagePortals.spawn(area, gateId, margin);
  }

  public static byte[] patchChangeSector(byte[] payload, int centerY, float spawnX, float spawnY, float spawnZ) {
    if (payload == null || payload.length < 8) {
      return payload;
    }
    byte[] result = payload.clone();
    var fields = java.nio.ByteBuffer.wrap(result).order(java.nio.ByteOrder.LITTLE_ENDIAN);
    int nameUnits = Short.toUnsignedInt(fields.getShort(0));
    int offset = 2 + nameUnits * 2 + 4;
    if (offset + 20 <= result.length) {
      fields.position(offset);
      fields.putInt(centerY).putFloat(spawnX).putFloat(spawnY).putFloat(spawnZ);
    }
    return result;
  }

  public static final class SectorInfo {
    public final double centerY;
    public final Map<String, double[]> gates = new HashMap<>();
    public final Map<String, double[]> dirs = new HashMap<>();
    public final Map<String, Double> radius = new HashMap<>();

    SectorInfo(double inputCenterY) {
      this.centerY = inputCenterY;
    }
  }
}
