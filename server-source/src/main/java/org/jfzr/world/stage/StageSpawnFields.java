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
