/*
 * 【模块职责】校验双端传送门的关卡身份、端点、扇区几何与出生边距，返回有证明的有向出口。
 * 【上游入口与下游输出】StageGraph 的原生链接交由 StageInfoDao 与 WarpGateTable 复用，交付转场坐标。
 * 【线程模型与不变量】无共享可变缓存；错绑、单端、缺门和无高度时不得猜测另一端。
 * 【安全修改指南（供人类与轻量 AI 阅读）】新门类型请独立定义校验规则，跑 UniversalStageRegression 双向核对。
 */
package org.jfzr.world.stage;

import org.jfzr.world.stage.StageGraph.Endpoint;

public final class StagePortals {
  private StagePortals() {}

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
