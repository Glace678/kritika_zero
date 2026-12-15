/*
 * 【模块职责】计算物品定义名的原生 32 位标识。
 * 【上游入口与下游输出】经济与装备编码器将 ItemInfo.Id 的文本转成线上的整数引用。
 * 【线程模型与不变量】无共享状态；使用 65599 递推、32 位回绕并在 NUL 截断，不是安全散列。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改变 ID 转换前对账现有物品引用，并跑 ZenithJourneyItems。
 */
package org.jfzr.protocol;

public final class ItemHash {
  private ItemHash() {}

  public static int of(String ofKey) {
    if (ofKey != null && !ofKey.isEmpty()) {
      int number = 0;

      for (int index = 0; index < ofKey.length() && ofKey.charAt(index) != 0; index++) {
        number = number * 65599 + ofKey.charAt(index);
      }

      return number;
    } else {
      throw new IllegalArgumentException("Missing item definition id");
    }
  }
}
