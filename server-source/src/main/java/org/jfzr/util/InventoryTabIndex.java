// 【模块职责】规范库存页面用于内部查询的页签编号。
// 【上游入口与下游输出】库存调用方传入页面值，返回统一的内部编号。
// 【线程模型与不变量】纯计算不读写存档，保持合法页签与内部索引的映射。
// 【安全修改指南（供人类与轻量 AI 阅读）】改编号时用隔离页面数据核对合法不同页签。
package org.jfzr.util;

public final class InventoryTabIndex {
  public static final int TAB_COUNT = 13;

  private InventoryTabIndex() {}

  public static int of(String ofKey) {
    if (ofKey == null) {
      return 12;
    } else {
      String text = ofKey.trim().toUpperCase();

      return switch (text) {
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
