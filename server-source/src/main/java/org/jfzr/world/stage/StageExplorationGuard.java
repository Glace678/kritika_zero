// 【模块职责】以服务器原关卡资料否决会影响传送门、Boss、任务/脚本门锁的探索投影。
// 【上游入口与下游输出】StageInfoDao 提供已导入的原版出生与原始 XML；通过后只返回受限步行路线。
// 【线程模型与不变量】审定结果不可变；不写玩家/任务状态，不改变任何传送条件或资源文件。
// 【安全修改指南】必须同时核对地图、扇区、单位与已审 XML；无来源/半径不要填默认值。

package org.jfzr.world.stage;

import java.util.List;
import org.jfzr.physics.navigation.ExpandedExplorationNav;
import org.jfzr.physics.navigation.ExpandedExplorationNav.Cell;

public final class StageExplorationGuard {
  private static final double GATE_BUFFER_MM = 2500;
  private static final double CAPSULE_RADIUS_MM = 450;
  private static final double MAX_SCALE_MM = 1000;

  private StageExplorationGuard() {}

  /**
   * Header uses exact authored SQL/XML identities. Scale is an explicit reviewed map datum, not
   * inferred from a coordinate. A staged profile may be reviewed without enabling a native overlay.
   */
  public record Scope(String map, String stageXmlSha256, double millimetresPerNativeUnit) {
    public Scope {
      if (map == null || map.isBlank() || stageXmlSha256 == null || !stageXmlSha256.matches("[0-9a-f]{64}")
          || !(millimetresPerNativeUnit > 0 && millimetresPerNativeUnit <= MAX_SCALE_MM)) {
        throw new IllegalArgumentException("Missing reviewed map, Stage XML or unit scale");
      }
    }
  }

  public static RouteBook review(
      UniversalStageCatalog catalog, ExpandedExplorationNav navigation, Scope scope, float[] spawn) {
    StageGraph stage = catalog.stage(navigation.stage());
    require(stage != null && navigation.sector().equals(stage.start()),
        "Exploration must start in authored entry");
    StageGraph.Sector sector = stage.sectors().get(navigation.sector());
    require(sector != null && scope.map().equals(sector.map()), "Wrong server map/sector");
    require(catalog.sources().stream().anyMatch(source -> source.path().equals(stage.source())
        && source.sha256().equals(scope.stageXmlSha256())), "Wrong original Stage XML");
    checkLogic(stage, sector);
    var cells = navigation.cells();
    checkGates(sector, cells, scope.millimetresPerNativeUnit());
    int start = nativeStart(navigation, scope.millimetresPerNativeUnit(), cells, spawn);
    return new RouteBook(navigation, start, scope);
  }

  private static void checkLogic(StageGraph stage, StageGraph.Sector sector) {
    require(!sector.boss() && sector.escort() == null && sector.triggers().isEmpty()
        && sector.locations().isEmpty() && stage.stageObjects().isEmpty() && stage.defendedObjects().isEmpty()
        && !stage.sectorDeadlines().containsKey(sector.id()) && stage.timeAttackSeconds() == 0
        && stage.fatalPlayerDeaths() == 0, "Cannot alter a sector with boss or native script/quest geometry");
  }

  private static void checkGates(StageGraph.Sector sector, List<Cell> cells, double scale) {
    for (var gate : sector.gates().values()) {
      Double radius = gate.radius();
      require(radius != null && radius >= 0 && Double.isFinite(radius * scale), "Unknown native gate footprint");
      double guard = radius * scale + GATE_BUFFER_MM + CAPSULE_RADIUS_MM;
      double x = gate.position().x() * scale, z = gate.position().z() * scale;
      require(Double.isFinite(x) && Double.isFinite(z), "Invalid native gate");
      require(cells.stream().noneMatch(cell -> overlaps(cell, x, z, guard)), "Touches protected native gate");
    }
  }

  private static boolean overlaps(Cell cell, double x, double z, double minimum) {
    double dx = outside(x, cell.minXmm(), cell.stepMm());
    double dz = outside(z, cell.minZmm(), cell.stepMm());
    return Math.hypot(dx, dz) <= minimum;
  }

  private static double outside(double coordinate, long start, int size) {
    return Math.max(0, Math.max(start - coordinate, coordinate - (start + size)));
  }

  private static int nativeStart(ExpandedExplorationNav navigation, double scale, List<Cell> cells,
      float[] spawn) {
    require(spawn != null && spawn.length == 3 && Float.isFinite(spawn[1]), "Unknown original spawn");
    int id = navigation.cellAt(spawn[0] * scale, spawn[2] * scale);
    require(cells.stream().anyMatch(cell -> cell.id() == id && cell.floorMm() == spawn[1] * scale),
        "No matching authored starting floor in reviewed layout");
    return id;
  }

  private static void require(boolean condition, String error) {
    if (!condition) {
      throw new IllegalArgumentException(error);
    }
  }

  public static final class RouteBook {
    private final ExpandedExplorationNav navigation;
    private final int start;
    private final Scope scope;

    private RouteBook(ExpandedExplorationNav navigation, int start, Scope scope) {
      this.navigation = navigation;
      this.start = start;
      this.scope = scope;
    }

    public List<Integer> routeFromSpawn(String stage, String sector, String map, double x, double z) {
      if (!navigation.stage().equals(stage) || !navigation.sector().equals(sector) || !scope.map().equals(map)) {
        return List.of();
      }
      double scale = scope.millimetresPerNativeUnit();
      return navigation.route(start, navigation.cellAt(x * scale, z * scale));
    }
  }
}
