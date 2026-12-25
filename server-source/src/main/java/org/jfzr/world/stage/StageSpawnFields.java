/* 【模块职责】一次读取一条刷怪定义的直接属性，保留首值与重复几何标志。
 * 【上游入口与下游输出】StageGraphReader 将结果交给现有场景图；不改原 XML。
 * 【线程模型与不变量】只读当前实体，不把上一实体的方向或位置带到下一条。
 * 【安全修改指南】保持首项空值的验证顺序及重复项行为，用原阶段回归核实。 */
package org.jfzr.world.stage;

import org.w3c.dom.Element;
import org.w3c.dom.Node;

/** The first direct XML field wins; duplicate geometry remains visible to the scene graph. */
record StageSpawnFields(String position, String direction, String npc, String action,
                        String team, String location, boolean duplicateGeometry) {
  static StageSpawnFields read(Element row) {
    String position = null, direction = null, npc = null;
    String action = null, team = null, location = null;
    boolean duplicate = false;
    for (Node node = row.getFirstChild(); node != null; node = node.getNextSibling()) {
      if (!(node instanceof Element field)) continue;
      switch (field.getTagName()) {
        case "Position" -> {
          if (position == null) position = value(field);
          else duplicate = true;
        }
        case "Direction" -> {
          if (direction == null) direction = value(field);
          else duplicate = true;
        }
        case "NpcId" -> { if (npc == null) npc = value(field); }
        case "DefaultActionId" -> { if (action == null) action = value(field); }
        case "TeamId" -> { if (team == null) team = value(field); }
        case "LocationId" -> { if (location == null) location = value(field); }
      }
    }
    return new StageSpawnFields(required(position, "Position"), required(direction, "Direction"),
        npc, optional(action), optional(team), optional(location), duplicate);
  }

  String requiredNpc() {
    return required(npc, "NpcId");
  }

  private static String value(Element field) {
    return field.getAttribute("value").strip();
  }

  private static String required(String value, String field) {
    if (value == null || value.isEmpty()) throw new IllegalArgumentException("Missing or blank " + field);
    return value;
  }

  private static String optional(String value) {
    return value == null ? "" : value;
  }
}
