/* 【模块职责】对 L020 合帧器入队参数执行无符号 32 位边界校验、空键拒绝、不可变拷贝与集合容量增量检查。
 * 【上游入口与下游输出】仅由 L020SessionBadgeCoalescer 调用，返回已校验不可变副本或 null 表示拒绝。
 * 【线程模型与不变量】无状态纯函数，捕获调用方并发修改集合引发的 ConcurrentModificationException 防止污染。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更校验规则后运行 L020CoalescerResilienceTest 与 L020TitleCollectionPushTest。
 */

package org.jfzr.expansion.l020;

import java.util.ArrayList;
import java.util.Collection;
import java.util.ConcurrentModificationException;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

final class L020BadgeInputSanitizer {
  static final long MAX_U32 = 0xFFFFFFFFL;

  private L020BadgeInputSanitizer() {}

  static Map<String, String> copyValidatedStringMap(
      Map<String, String> source,
      int maxEntries,
      AtomicLong rejectedInputCount,
      AtomicLong capacityRejectedCount) {
    if (source.size() > maxEntries) {
      capacityRejectedCount.incrementAndGet();
      return null;
    }
    try {
      LinkedHashMap<String, String> copy = new LinkedHashMap<>(source.size() * 2);
      for (Map.Entry<String, String> entry : source.entrySet()) {
        if (isBlank(entry.getKey()) || entry.getValue() == null) {
          rejectedInputCount.incrementAndGet();
          return null;
        }
        copy.put(entry.getKey(), entry.getValue());
      }
      return Map.copyOf(copy);
    } catch (ConcurrentModificationException ex) {
      rejectedInputCount.incrementAndGet();
      return null;
    }
  }

  static Map<String, Long> copyValidatedU32Map(
      Map<String, Long> source,
      int maxEntries,
      AtomicLong rejectedInputCount,
      AtomicLong capacityRejectedCount) {
    if (source.size() > maxEntries) {
      capacityRejectedCount.incrementAndGet();
      return null;
    }
    try {
      LinkedHashMap<String, Long> copy = new LinkedHashMap<>(source.size() * 2);
      for (Map.Entry<String, Long> entry : source.entrySet()) {
        Long value = entry.getValue();
        if (isBlank(entry.getKey()) || value == null || !isValidU32(value)) {
          rejectedInputCount.incrementAndGet();
          return null;
        }
        copy.put(entry.getKey(), value);
      }
      return copy;
    } catch (ConcurrentModificationException ex) {
      rejectedInputCount.incrementAndGet();
      return null;
    }
  }

  static List<String> copyValidatedIdList(
      Collection<String> source,
      int maxEntries,
      AtomicLong rejectedInputCount,
      AtomicLong capacityRejectedCount) {
    if (source == null) {
      return List.of();
    }
    if (source.size() > maxEntries) {
      capacityRejectedCount.incrementAndGet();
      return null;
    }
    try {
      List<String> copy = new ArrayList<>(source.size());
      for (String id : source) {
        if (isBlank(id)) {
          rejectedInputCount.incrementAndGet();
          return null;
        }
        copy.add(id);
      }
      return copy;
    } catch (ConcurrentModificationException ex) {
      rejectedInputCount.incrementAndGet();
      return null;
    }
  }

  static boolean exceedsMapCap(Map<String, Long> existing, Map<String, Long> incoming, int cap) {
    int additions = 0;
    for (String key : incoming.keySet()) {
      if (!existing.containsKey(key)) {
        additions++;
      }
    }
    return existing.size() + additions > cap;
  }

  static boolean exceedsSetCap(LinkedHashSet<String> existing, List<String> incoming, int cap) {
    int additions = 0;
    LinkedHashSet<String> seen = new LinkedHashSet<>();
    for (String id : incoming) {
      if (!existing.contains(id) && seen.add(id)) {
        additions++;
      }
    }
    return existing.size() + additions > cap;
  }

  static boolean isValidU32(long value) {
    return value >= 0L && value <= MAX_U32;
  }

  static boolean isBlank(String value) {
    return value == null || value.isBlank();
  }

  static String nonNull(String value) {
    return value == null ? "" : value;
  }
}
