// 【模块职责】规范库存页面用于内部查询的页签编号，显式区分合法命名页签与未知回退哨兵。
// 【上游入口与下游输出】库存与业务调用方传入页签名称或编号，返回统一的内部索引或严格校验结果。
// 【线程模型与不变量】纯计算无状态；合法命名页签固定为 0..11（NAMED_TAB_COUNT=12），未知回退固定为 UNKNOWN_TAB=12。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改页签映射或校验规则后，运行 L150InventoryTabIndexTest 与 LoopG06HomesteadLifecycleRegression。
package org.jfzr.util;

import java.util.Locale;

public final class InventoryTabIndex {
  public static final int NAMED_TAB_COUNT = 12;
  public static final int UNKNOWN_TAB = 12;
  public static final int TAB_COUNT = 13;

  private InventoryTabIndex() {}

  public static int of(String ofKey) {
    if (ofKey == null || hasControlChar(ofKey)) {
      return UNKNOWN_TAB;
    }
    String text = ofKey.trim().toUpperCase(Locale.ROOT);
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
      default -> UNKNOWN_TAB;
    };
  }

  public static int ofStrict(String tabName) {
    int tabIndex = of(tabName);
    if (!isValidNamedTab(tabIndex)) {
      throw new IllegalArgumentException("非法的库存页签名称");
    }
    return tabIndex;
  }

  public static boolean isValidNamedTab(int tabIndex) {
    return tabIndex >= 0 && tabIndex < NAMED_TAB_COUNT;
  }

  public static int requireValidNamedTab(int tabIndex) {
    if (!isValidNamedTab(tabIndex)) {
      throw new IllegalArgumentException("非法的库存页签编号: " + tabIndex);
    }
    return tabIndex;
  }

  private static boolean hasControlChar(String text) {
    for (int i = 0; i < text.length(); i++) {
      if (Character.isISOControl(text.charAt(i))) {
        return true;
      }
    }
    return false;
  }
}
