// 【模块职责】定义 L016 位置事件的不可变数据模型（区域规则、刷怪配置、Buff 配置与扇区索引键）。
// 【上游入口与下游输出】L016LenientEventCatalog 构造并缓存；L016LocationFairPlayGuard 与 L016LocationEventDispatcher 只读消费。
// 【线程模型与不变量】全字段不可变；坐标与范围须有限，矩形范围严格大于 0，人数下限至少为 1。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整字段约束后同步运行 L016LocationEventEngineTest 校验宽容解析与矩形边界。
package org.jfzr.expansion.l016;

import java.util.List;
import java.util.Map;

/** 宽容版原版位置事件规范，支持多区域、多人集合、非零存活怪与 Buff 奖励。 */
public record L016LocationEventSpec(
    String eventId,
    String conditionType,
    List<ZoneRule> zones,
    int requiredMonsterCount,
    List<SpawnSpec> createMonsters,
    List<BuffSpec> buffs) {

  public L016LocationEventSpec {
    if (eventId == null || eventId.isBlank()) {
      throw new IllegalArgumentException("位置事件 eventId 不能为空");
    }
    conditionType = conditionType == null ? "" : conditionType.strip();
    if (conditionType.isEmpty()) {
      throw new IllegalArgumentException("位置事件 conditionType 不能为空");
    }
    zones = zones == null ? List.of() : List.copyOf(zones);
    createMonsters = createMonsters == null ? List.of() : List.copyOf(createMonsters);
    buffs = buffs == null ? List.of() : List.copyOf(buffs);
  }

  /** 返回角色平面坐标命中的首个区域规则下标，未命中返回 -1。 */
  public int matchingZoneIndex(double x, double z) {
    for (int i = 0; i < zones.size(); i++) {
      if (zones.get(i).contains(x, z)) {
        return i;
      }
    }
    return -1;
  }

  /** 返回角色三维坐标命中的首个区域规则下标（含 Y 轴容差），未命中返回 -1。 */
  public int matchingZoneIndex(double x, double y, double z) {
    for (int i = 0; i < zones.size(); i++) {
      if (zones.get(i).contains(x, y, z)) {
        return i;
      }
    }
    return -1;
  }

  /** 关卡与扇区复合查询键。 */
  public record SectorKey(String stageId, String sectorId) {
    public SectorKey {
      stageId = stageId == null ? "" : stageId.strip();
      sectorId = sectorId == null ? "" : sectorId.strip();
    }
  }

  /** 单个位置触发矩形、可选垂直容差与所需人数规则。 */
  public record ZoneRule(
      double centerX,
      double centerZ,
      double rangeX,
      double rangeZ,
      int requiredUsers,
      double centerY,
      double rangeY) {
    public static final double DEFAULT_VERTICAL_TOLERANCE = 6.0;

    public ZoneRule {
      if (!Double.isFinite(centerX)
          || !Double.isFinite(centerZ)
          || !Double.isFinite(rangeX)
          || !Double.isFinite(rangeZ)) {
        throw new IllegalArgumentException("位置区域坐标与范围必须为有限数");
      }
      if (rangeX <= 0.0 || rangeZ <= 0.0) {
        throw new IllegalArgumentException("位置区域范围必须为正数");
      }
      if (requiredUsers < 1) {
        throw new IllegalArgumentException("位置区域人数要求至少为 1");
      }
      if (!Double.isFinite(rangeY) || rangeY <= 0.0) {
        rangeY = DEFAULT_VERTICAL_TOLERANCE;
      }
    }

    public ZoneRule(
        double centerX, double centerZ, double rangeX, double rangeZ, int requiredUsers) {
      this(
          centerX,
          centerZ,
          rangeX,
          rangeZ,
          requiredUsers,
          Double.NaN,
          DEFAULT_VERTICAL_TOLERANCE);
    }

    /** 与原版 StageGraph.LocationEffect 一致，采用半幅内矩形校验且不硬编码单人。 */
    public boolean contains(double x, double z) {
      if (!Double.isFinite(x) || !Double.isFinite(z)) {
        return false;
      }
      return Math.abs(x - centerX) <= rangeX / 2.0
          && Math.abs(z - centerZ) <= rangeZ / 2.0;
    }

    /** 校验三维坐标是否在触发矩形及可选 Y 轴高度容差内。 */
    public boolean contains(double x, double y, double z) {
      if (!contains(x, z) || !Double.isFinite(y)) {
        return false;
      }
      if (Double.isFinite(centerY)) {
        return Math.abs(y - centerY) <= rangeY;
      }
      return true;
    }

    /** 校验两名成员之间的垂直高度差是否在允许容差内。 */
    public boolean withinVerticalTolerance(double y1, double y2) {
      return Double.isFinite(y1) && Double.isFinite(y2) && Math.abs(y1 - y2) <= rangeY;
    }
  }

  /** 位置事件触发的刷怪条目。 */
  public record SpawnSpec(
      String npcId,
      String defaultActionId,
      double posX,
      double posZ,
      double dirX,
      double dirY,
      double dirZ,
      String rawPosition,
      String rawDirection) {
    public SpawnSpec {
      if (npcId == null || npcId.isBlank()) {
        throw new IllegalArgumentException("刷怪条目 npcId 不能为空");
      }
      defaultActionId = defaultActionId == null ? "" : defaultActionId;
      rawPosition = rawPosition == null ? "" : rawPosition;
      rawDirection = rawDirection == null ? "" : rawDirection;
    }
  }

  /** 位置事件触发的 Buff 奖励条目。 */
  public record BuffSpec(
      String buffId, int level, double durationSeconds, Map<String, Double> statusDeltas) {
    public BuffSpec {
      if (buffId == null || buffId.isBlank()) {
        throw new IllegalArgumentException("Buff 条目 buffId 不能为空");
      }
      if (level < 1) {
        level = 1;
      }
      if (!Double.isFinite(durationSeconds) || durationSeconds <= 0.0) {
        durationSeconds = 30.0;
      }
      statusDeltas =
          statusDeltas == null || statusDeltas.isEmpty()
              ? Map.of("L016Buff:" + buffId, (double) level)
              : Map.copyOf(statusDeltas);
    }

    public long durationNanos() {
      return Math.max(1_000_000_000L, Math.round(durationSeconds * 1_000_000_000.0));
    }
  }
}
