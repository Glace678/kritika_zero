// 【模块职责】回归验证 InventoryTabIndex 的 Locale.ROOT 映射、控制字符拒绝、严格解析与合法索引守卫。
// 【上游入口与下游输出】独立回归测试入口；直接调用 org.jfzr.util.InventoryTabIndex 校验全部契约边界。
// 【线程模型与不变量】单线程执行，切换默认 Locale 时通过 try/finally 恢复，避免污染同 JVM 进程。
// 【安全修改指南（供人类与轻量 AI 阅读）】编译 server.jar 后运行 org.jfzr.hardening.L150InventoryTabIndexTest。
package org.jfzr.hardening;

import java.util.Locale;
import org.jfzr.util.InventoryTabIndex;

public final class L150InventoryTabIndexTest {
  private static final String[] VALID_TABS = {
    "EQUIPMENT_TAB",
    "CONSUME_TAB",
    "JEWEL_TAB",
    "MATERIAL_TAB",
    "QUEST_TAB",
    "CRYSTAL_TAB",
    "AVATAR_TAB",
    "PET_EQUIPMENT_TAB",
    "PET_MATERIAL_TAB",
    "PET_CONSUME_TAB",
    "PET_EXTEND_TAB",
    "PET_TAB"
  };

  private static int assertions;

  public static void main(String[] args) {
    verifyConstants();
    verifyAllNamedTabs(Locale.getDefault(), "默认 Locale");
    verifyTurkishLocale();
    verifyLegacyFallback();
    verifyStrictRejectsInvalidInputs();
    verifyNamedTabRangeGuards();
    System.out.println("L150InventoryTabIndexTest PASSED (" + assertions + " assertions)");
  }

  private static void verifyConstants() {
    check(InventoryTabIndex.NAMED_TAB_COUNT == 12, "NAMED_TAB_COUNT 必须为 12");
    check(InventoryTabIndex.UNKNOWN_TAB == 12, "UNKNOWN_TAB 必须为 12");
    check(InventoryTabIndex.TAB_COUNT == 13, "TAB_COUNT 必须保持为 13");
  }

  private static void verifyTurkishLocale() {
    Locale original = Locale.getDefault();
    try {
      Locale.setDefault(Locale.forLanguageTag("tr-TR"));
      verifyAllNamedTabs(Locale.getDefault(), "tr-TR Locale");
    } finally {
      Locale.setDefault(original);
    }
  }

  private static void verifyAllNamedTabs(Locale locale, String label) {
    for (int i = 0; i < VALID_TABS.length; i++) {
      String upper = VALID_TABS[i];
      String lower = upper.toLowerCase(Locale.ROOT);
      String padded = "  " + lower + "  ";
      check(InventoryTabIndex.of(upper) == i, label + " 大写映射失败: " + upper);
      check(InventoryTabIndex.of(lower) == i, label + " 小写映射失败: " + lower);
      check(InventoryTabIndex.of(padded) == i, label + " ASCII 空白裁剪映射失败: " + padded);
      check(InventoryTabIndex.ofStrict(upper) == i, label + " ofStrict 大写失败: " + upper);
      check(InventoryTabIndex.ofStrict(lower) == i, label + " ofStrict 小写失败: " + lower);
      check(InventoryTabIndex.ofStrict(padded) == i, label + " ofStrict 空白裁剪失败: " + padded);
    }
    check(locale != null, "Locale 校验上下文不应为空");
  }

  private static void verifyLegacyFallback() {
    String[] fallbackInputs = {
      null,
      "",
      "   ",
      "UNMAPPED_CODE",
      "-1",
      "12",
      "../INVALID_TAB",
      "\0equipment_tab",
      "equipment_tab\0",
      "equip\0ment_tab",
      "\u0001EQUIPMENT_TAB",
      "EQUIPMENT_TAB\n",
      "EQUIPMENT_TAB\r",
      "\tEQUIPMENT_TAB",
      "EQUIPMENT_TAB\u007f",
      "EQUIPMENT_TAB\uFFFD",
      "ＥＱＵＩＰＭＥＮＴ＿ＴＡＢ"
    };
    for (String input : fallbackInputs) {
      check(
          InventoryTabIndex.of(input) == InventoryTabIndex.UNKNOWN_TAB,
          "of() 对非法/控制字符输入应回退 UNKNOWN_TAB");
    }
  }

  private static void verifyStrictRejectsInvalidInputs() {
    String[] invalidInputs = {
      null,
      "",
      "   ",
      "-1",
      "../INVALID_TAB",
      "12",
      "UNMAPPED_CODE",
      "\0",
      "\0equipment_tab",
      "equipment_tab\0",
      "equip\0ment_tab",
      "\u0007EQUIPMENT_TAB",
      "EQUIPMENT_TAB\r\n",
      "\tEQUIPMENT_TAB",
      "EQUIPMENT_TAB\u007f",
      "\uFFFD",
      "EQUIPMENT_TAB\uFFFD",
      "ＥＱＵＩＰＭＥＮＴ＿ＴＡＢ",
      "\u3000equipment_tab"
    };
    for (String input : invalidInputs) {
      assertThrowsIllegalArgument(() -> InventoryTabIndex.ofStrict(input), "ofStrict 应拒绝非法输入");
    }
  }

  private static void verifyNamedTabRangeGuards() {
    for (int i = 0; i < InventoryTabIndex.NAMED_TAB_COUNT; i++) {
      check(InventoryTabIndex.isValidNamedTab(i), "合法页签编号应通过 isValidNamedTab: " + i);
      check(InventoryTabIndex.requireValidNamedTab(i) == i, "requireValidNamedTab 应返回原值: " + i);
    }
    int[] invalidIndices = {Integer.MIN_VALUE, -1, 12, 13, Integer.MAX_VALUE};
    for (int idx : invalidIndices) {
      check(!InventoryTabIndex.isValidNamedTab(idx), "非法页签编号应被 isValidNamedTab 拒绝: " + idx);
      int bad = idx;
      assertThrowsIllegalArgument(
          () -> InventoryTabIndex.requireValidNamedTab(bad),
          "requireValidNamedTab 应拒绝非法编号: " + idx);
    }
  }

  private static void assertThrowsIllegalArgument(Runnable action, String message) {
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      assertions++;
      return;
    }
    throw new AssertionError("预期抛出 IllegalArgumentException 但未抛出: " + message);
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("断言失败: " + message);
    }
    assertions++;
  }
}
