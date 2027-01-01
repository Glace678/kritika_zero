// 【模块职责】L069 商城与抽卡 4 攻击面主靶场同步入口，委托 CashShopGachaExploitFuzzTest 执行全矩阵验证。
// 【上游入口与下游输出】供红队与 CI 以 L069_CashShopGachaMasterFuzzTest 类名直接触发统一 4/4 靶场并输出分面断言 JSON。
// 【线程模型与不变量】无内部状态，所有隔离库生命周期与主城会话守卫由 CashShopGachaExploitFuzzTest 统一保障。
// 【安全修改指南（供人类与轻量 AI 阅读）】主矩阵变更统一维护在 CashShopGachaExploitFuzzTest.java，本类保持薄委托同步。

package org.jfzr.redteam.fuzz;

/** Synchronized L069 master fuzz entry point delegating to {@link CashShopGachaExploitFuzzTest}. */
public final class L069_CashShopGachaMasterFuzzTest {
  private L069_CashShopGachaMasterFuzzTest() {}

  public static void main(String[] args) throws Exception {
    CashShopGachaExploitFuzzTest.main(args);
  }
}
