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
      if (!(node instanceof Element field)) {
        continue;
      }
      switch (field.getTagName()) {
        case "Position" -> {
          duplicate |= position != null;
          position = first(position, field);
        }
        case "Direction" -> {
          duplicate |= direction != null;
          direction = first(direction, field);
        }
        case "NpcId" -> npc = first(npc, field);
        case "DefaultActionId" -> action = first(action, field);
        case "TeamId" -> team = first(team, field);
        case "LocationId" -> location = first(location, field);
      }
    }
    return new StageSpawnFields(required(position, "Position"), required(direction, "Direction"),
        npc, optional(action), optional(team), optional(location), duplicate);
  }

  String requiredNpc() {
    return required(npc, "NpcId");
  }

  private static String first(String previous, Element field) {
    return previous == null ? field.getAttribute("value").strip() : previous;
  }

  private static String required(String value, String field) {
    if (value == null || value.isEmpty()) {
      throw new IllegalArgumentException("Missing or blank " + field);
    }
    return value;
  }

  private static String optional(String value) {
    return value == null ? "" : value;
  }
}
