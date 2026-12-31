// 【模块职责】验证 SlotKey.of(int) 在合法无碰撞区间 [0, 999] 内的唯一性、原版哈希兼容与越界快速失败。
// 【上游入口与下游输出】直接调用 org.jfzr.util.SlotKey.of 与 MAX_SLOT_INDEX，断言输出范围、基线值与异常契约。
// 【线程模型与不变量】纯内存单线程确定性回归；不依赖数据库、文件系统或网络，确保 0..999 零碰撞。
// 【安全修改指南（供人类与轻量 AI 阅读）】保留 0..999 穷举唯一性、原版基线值(0/70/140)与负值/超界拒绝断言。
package org.jfzr.hardening;

import java.util.HashSet;
import java.util.Set;
import org.jfzr.util.SlotKey;

public final class L150SlotKeyCollisionTest {
  private static final int EXPECTED_KEY_0 = 21346;
  private static final int EXPECTED_KEY_70 = 18888;
  private static final int EXPECTED_KEY_140 = 51519;

  private L150SlotKeyCollisionTest() {}

  public static void main(String[] args) {
    verifyMaxSlotIndexConstant();
    verifyCollisionFreeRange();
    verifyLegacyBaselines();
    verifyOutOfRangeRejections();
    System.out.println(
        "PASS L150SlotKeyCollisionTest (0..999 collision-free, legacy baselines, out-of-range rejections)");
  }

  private static void verifyMaxSlotIndexConstant() {
    require(
        SlotKey.MAX_SLOT_INDEX == 999,
        "Expected SlotKey.MAX_SLOT_INDEX == 999, got " + SlotKey.MAX_SLOT_INDEX);
  }

  private static void verifyCollisionFreeRange() {
    int expectedCount = SlotKey.MAX_SLOT_INDEX + 1;
    Set<Integer> seen = new HashSet<>(expectedCount * 2);
    for (int i = 0; i <= SlotKey.MAX_SLOT_INDEX; i++) {
      int key = SlotKey.of(i);
      require(
          key >= 0 && key <= 65535,
          "SlotKey.of(" + i + ") out of U16 range [0, 65535]: " + key);
      require(
          seen.add(key),
          "Unexpected SlotKey collision at index " + i + " with key " + key);
    }
    require(
        seen.size() == expectedCount,
        "Expected " + expectedCount + " unique slot keys, got " + seen.size());
  }

  private static void verifyLegacyBaselines() {
    require(
        SlotKey.of(0) == EXPECTED_KEY_0,
        "SlotKey.of(0) mismatch: expected " + EXPECTED_KEY_0 + ", got " + SlotKey.of(0));
    require(
        SlotKey.of(70) == EXPECTED_KEY_70,
        "SlotKey.of(70) mismatch: expected " + EXPECTED_KEY_70 + ", got " + SlotKey.of(70));
    require(
        SlotKey.of(140) == EXPECTED_KEY_140,
        "SlotKey.of(140) mismatch: expected " + EXPECTED_KEY_140 + ", got " + SlotKey.of(140));
  }

  private static void verifyOutOfRangeRejections() {
    int[] invalidIndices = {
      -1, -5302, Integer.MIN_VALUE, 1000, 13602, Integer.MAX_VALUE
    };
    for (int invalid : invalidIndices) {
      assertThrowsIllegalArgument(invalid);
    }
  }

  private static void assertThrowsIllegalArgument(int invalidIndex) {
    try {
      int key = SlotKey.of(invalidIndex);
      throw new AssertionError(
          "Expected IllegalArgumentException for SlotKey.of("
              + invalidIndex
              + "), but returned "
              + key);
    } catch (IllegalArgumentException expected) {
      String expectedPrefix = "Slot index out of collision-free range [0, 999]: " + invalidIndex;
      require(
          expectedPrefix.equals(expected.getMessage()),
          "Unexpected exception message for "
              + invalidIndex
              + ": "
              + expected.getMessage());
    }
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }
}
