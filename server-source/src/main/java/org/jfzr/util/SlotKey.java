// 【模块职责】生成按页签和位置定位的内部槽位键。
// 【上游入口与下游输出】库存调用方传入逻辑位置，得到供索引比较的整数键。
// 【线程模型与不变量】纯映射；保持受支持范围内不同槽位的稳定身份。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整编码后用合成槽位核对唯一性及已有引用。
package org.jfzr.util;

public final class SlotKey {
  public static final int MAX_SLOT_INDEX = 999;

  private SlotKey() {}

  public static int of(int ofIndex) {
    if (ofIndex < 0 || ofIndex > MAX_SLOT_INDEX) {
      throw new IllegalArgumentException(
          "Slot index out of collision-free range [0, " + MAX_SLOT_INDEX + "]: " + ofIndex);
    }
    String index = "item_" + ofIndex;
    int number = 0;

    for (int currentIndex = 0; currentIndex < index.length(); currentIndex++) {
      number = (index.charAt(currentIndex) % 31 + number * 31) % 64000000;
    }

    return number & 65535;
  }
}
