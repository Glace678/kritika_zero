// 【模块职责】提供 Loop L066 商店模糊并发靶场的标准入口类 ShopBuyBackSellFuzzTest。
// 【上游入口与下游输出】直接转发至 L066_ShopBuyBackSellFuzzTest.main，兼容按标准类名执行的脚本与 CI。
// 【线程模型与不变量】无状态入口封装，保持与 L066_ShopBuyBackSellFuzzTest 完全一致的确定性行为。
// 【安全修改指南（供人类与轻量 AI 阅读）】所有测试逻辑维护在 L066_ShopBuyBackSellFuzzTest 中。

package org.jfzr.redteam.fuzz;

public final class ShopBuyBackSellFuzzTest {
  private ShopBuyBackSellFuzzTest() {}

  public static void main(String[] args) throws Exception {
    L066_ShopBuyBackSellFuzzTest.main(args);
  }
}
