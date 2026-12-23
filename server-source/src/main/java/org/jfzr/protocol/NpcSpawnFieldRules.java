// 【模块职责】统一校验怪物展示用有限向量、文本字段与状态属性。
// 【上游入口与下游输出】NpcSpawnCodec 的数据记录、读写组件共用已有字段约束。
// 【线程模型与不变量】纯值校验，结果为只读有序映射，不改变游戏状态。
// 【安全修改指南（供人类与轻量 AI 阅读）】保持合法边界、文本和状态顺序；不用截断或补值掩盖错误。

package org.jfzr.protocol;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

final class NpcSpawnFieldRules {
  private NpcSpawnFieldRules() {}

  public static final int CREATE_POP_INFO_NPC = 63236;
  static final List<String> STATUS_CONTAINERS =
      List.of(
          "StringContainer",
          "FloatContainer",
          "IntContainer",
          "BoolContainer",
          "VectorContainer",
          "Int64Container",
          "KeyDataContainer");

  static void finite(float amount) {
    if (!Float.isFinite(amount)) {
      throw new IllegalArgumentException("Nonfinite vector");
    }
  }

  static void validString(String validStringKey) {
    if (validStringKey == null
        || validStringKey.length() > 65534
        || validStringKey.indexOf(0) >= 0) {
      throw new IllegalArgumentException("Invalid wire string");
    }
  }

  static Map<Integer, Double> checkedValues(Map<Integer, Double> lookup) {
    Objects.requireNonNull(lookup);
    var orderedLookup = new LinkedHashMap<Integer, Double>();
    lookup.forEach(
        (number, doubleValue) -> {
          if (number != null && doubleValue != null && Double.isFinite(doubleValue)) {
            orderedLookup.put(number, doubleValue);
          } else {
            throw new IllegalArgumentException("Invalid status bundle");
          }
        });
    return Collections.unmodifiableMap(orderedLookup);
  }
}
