package org.jfzr.util;

public final class InventoryTabIndex {
  public static final int TAB_COUNT = 13;

  private InventoryTabIndex() {
  }

  public static int of(String var0) {
    if (var0 == null) {
      return 12;
    } else {
      String var1 = var0.trim().toUpperCase();

      return switch (var1) {
        case "EQUIPMENT_TAB" -> 0;
        case "CONSUME_TAB" -> 1;
        case "JEWEL_TAB" -> 2;
        case "MATERIAL_TAB" -> 3;
        case "QUEST_TAB" -> 4;
        case "CRYSTAL_TAB" -> 5;
        case "AVATAR_TAB" -> 6;
        case "PET_EQUIPMENT_TAB" -> 7;
        case "PET_MATERIAL_TAB" -> 8;
        case "PET_CONSUME_TAB" -> 9;
        case "PET_EXTEND_TAB" -> 10;
        case "PET_TAB" -> 11;
        default -> 12;
      };
    }
  }
}
