// 【模块职责】封装商店、回购与退款场景对 FairPlayReportBridge.auditCurrencyDelta 的空安全审计桥接。
// 【上游入口与下游输出】供商店/点券/退款业务在提交后 1 行调用，向下游输出只读 FairPlay Signal 而不修改资金。
// 【线程模型与不变量】无共享可变状态，线程安全；任何空参数或运行时异常均被隔离并降级为 Signal.OK，绝不阻断业务回执。
// 【安全修改指南（供人类与轻量 AI 阅读）】保持只读与异常隔离契约；修改后运行 L066_ShopBuyBackSellFuzzTest 验证。

package org.jfzr.redteam.guards;

import org.jfzr.data.Database;
import org.jfzr.fairplay.EconomyAndProtocolValidator;
import org.jfzr.fairplay.FairPlayReportBridge;
import org.jfzr.fairplay.Signal;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 零冲突运行期货币审计桥接胶囊：将商店购买、出售、回购与退款的货币变动安全送入 FairPlayReportBridge。
 */
public final class L066_ShopAuditBridgeGuard {
  private static final Logger log = LoggerFactory.getLogger(L066_ShopAuditBridgeGuard.class);

  private L066_ShopAuditBridgeGuard() {}

  /** 默认以 Source.SHOP 记录一次商店货币增量审计（空安全、异常隔离）。 */
  public static Signal recordShopCurrencyDelta(
      Database db, Session session, long before, long delta, long after) {
    return recordShopCurrencyDelta(
        db, session, EconomyAndProtocolValidator.Source.SHOP, before, delta, after);
  }

  /** 按指定业务来源记录货币增量审计（source 为空时自动回退为 Source.SHOP）。 */
  public static Signal recordShopCurrencyDelta(
      Database db,
      Session session,
      EconomyAndProtocolValidator.Source source,
      long before,
      long delta,
      long after) {
    if (session == null) {
      return Signal.OK;
    }
    EconomyAndProtocolValidator.Source effectiveSource =
        source == null ? EconomyAndProtocolValidator.Source.SHOP : source;
    try {
      return FairPlayReportBridge.auditCurrencyDelta(
          db, session, effectiveSource, before, delta, after);
    } catch (RuntimeException ex) {
      log.warn("[l066-audit-guard] currency delta audit isolated: {}", ex.getMessage());
      return Signal.OK;
    }
  }

  /** 带显式时间戳的货币增量审计入口，便于离线回放或确定性单测。 */
  public static Signal recordShopCurrencyDelta(
      Database db,
      Session session,
      long atMs,
      EconomyAndProtocolValidator.Source source,
      long before,
      long delta,
      long after) {
    if (session == null) {
      return Signal.OK;
    }
    EconomyAndProtocolValidator.Source effectiveSource =
        source == null ? EconomyAndProtocolValidator.Source.SHOP : source;
    try {
      return FairPlayReportBridge.auditCurrencyDelta(
          db, session, atMs, effectiveSource, before, delta, after);
    } catch (RuntimeException ex) {
      log.warn("[l066-audit-guard] timed currency delta audit isolated: {}", ex.getMessage());
      return Signal.OK;
    }
  }

  /**
   * 仅已知交易前后余额时的便捷 1 行接入入口；若 after - before 发生 64 位溢出，仍向 FairPlay 上报异常增量信号。
   */
  public static Signal recordShopBalanceTransition(
      Database db, Session session, long before, long after) {
    if (session == null) {
      return Signal.OK;
    }
    long delta;
    try {
      delta = Math.subtractExact(after, before);
    } catch (ArithmeticException overflow) {
      delta = Long.MAX_VALUE;
    }
    return recordShopCurrencyDelta(
        db, session, EconomyAndProtocolValidator.Source.SHOP, before, delta, after);
  }
}
