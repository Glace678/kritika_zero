// 【模块职责】提供点券商城高并发场景的一次性 DDL 门控、单调 purchase_id、保管箱错误映射与 0xC30D 异常回包守卫。
// 【上游入口与下游输出】供 CashShopStore、FeatureService、FeatureShopPurchases 与 P12EntitlementTransactions 解封后零侵入接线。
// 【线程模型与不变量】所有方法均线程安全；同键 DDL 在进程生命周期仅成功执行一次；purchase_id 严格单调无碰撞；异常永不导致丢包。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更映射文案或门控语义后运行 CashExchangePointRaceTest 与 build.py 复核。

package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;
import org.jfzr.feature.FeatureService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class L078_CashShopConcurrencyGuard {
  private static final Logger log = LoggerFactory.getLogger(L078_CashShopConcurrencyGuard.class);
  private static final ConcurrentHashMap<String, Boolean> SCHEMA_INITIALIZED =
      new ConcurrentHashMap<>();
  private static final ConcurrentHashMap<String, Object> SCHEMA_LOCKS = new ConcurrentHashMap<>();
  private static final AtomicLong SEQ = new AtomicLong(0L);

  @FunctionalInterface
  public interface SqlConsumer<T> {
    void accept(T target) throws SQLException;
  }

  public record DirectPurchaseReply(
      boolean ok, int resultCode, String code, String message, int cashAfter) {
    public static DirectPurchaseReply fromFeatureResult(FeatureService.Result result) {
      if (result == null) {
        return failure("EMPTY_REPLY", "购买服务未返回有效回包", 0);
      }
      int wireCode = result.ok() ? 0 : 1;
      return new DirectPurchaseReply(
          result.ok(), wireCode, result.code(), result.message(), result.cashAfter());
    }

    public static DirectPurchaseReply failure(String code, String message, int cashAfter) {
      return new DirectPurchaseReply(false, 1, code, message, Math.max(0, cashAfter));
    }
  }

  private L078_CashShopConcurrencyGuard() {}

  /**
   * 进程生命周期一次性 DDL 门控（无显式 Connection 场景，由 ddlAction 内部管理连接）。
   *
   * @return 若本次调用实际执行了 DDL 返回 true；若已初始化跳过则返回 false。
   */
  public static boolean ensureSchemaOnce(String schemaKey, SqlConsumer<Connection> ddlAction) {
    return ensureSchemaOnce(schemaKey, null, ddlAction);
  }

  /**
   * 进程生命周期一次性 DDL 门控：基于 ConcurrentHashMap 与分键双检锁，消除高并发热路径重复 DDL 写锁抖动。
   *
   * @return 若本次调用实际执行了 DDL 返回 true；若已初始化跳过则返回 false。
   */
  public static boolean ensureSchemaOnce(
      String schemaKey, Connection connection, SqlConsumer<Connection> ddlAction) {
    if (schemaKey == null || schemaKey.isBlank()) {
      throw new IllegalArgumentException("schemaKey must not be blank");
    }
    if (ddlAction == null) {
      throw new IllegalArgumentException("ddlAction must not be null");
    }
    if (Boolean.TRUE.equals(SCHEMA_INITIALIZED.get(schemaKey))) {
      return false;
    }
    Object keyLock = SCHEMA_LOCKS.computeIfAbsent(schemaKey, ignored -> new Object());
    synchronized (keyLock) {
      if (Boolean.TRUE.equals(SCHEMA_INITIALIZED.get(schemaKey))) {
        return false;
      }
      try {
        ddlAction.accept(connection);
      } catch (SQLException sqlFailure) {
        throw new IllegalStateException(
            "Schema initialization failed for key=" + schemaKey, sqlFailure);
      }
      SCHEMA_INITIALIZED.put(schemaKey, Boolean.TRUE);
      return true;
    }
  }

  /** 仅供隔离测试夹具清理指定键的初始化标记。 */
  public static void resetSchemaGate(String schemaKey) {
    if (schemaKey != null) {
      SCHEMA_INITIALIZED.remove(schemaKey);
      SCHEMA_LOCKS.remove(schemaKey);
    }
  }

  /** 生成同毫秒高并发下严格单调无碰撞的 purchase_id。 */
  public static String nextUniquePurchaseId(String prefix, long accountId) {
    if (prefix == null || prefix.isBlank()) {
      throw new IllegalArgumentException("prefix must not be blank");
    }
    if (accountId <= 0L) {
      throw new IllegalArgumentException("accountId must be positive: " + accountId);
    }
    return prefix.trim()
        + "_"
        + accountId
        + "_"
        + System.currentTimeMillis()
        + "_"
        + SEQ.incrementAndGet();
  }

  /** 显式映射保管箱领取状态码至精确客户端文案，修复 TRANSFER_FAILED 误报“保管箱内无此物品”的契约缺陷。 */
  public static String mapStorageClaimError(String claimStatus) {
    if (claimStatus == null || claimStatus.isBlank()) {
      return "保管箱领取失败，请稍后重试";
    }
    return switch (claimStatus) {
      case "OK" -> "领取成功";
      case "INVENTORY_FULL" -> "背包已满";
      case "ALREADY_CLAIMED", "ALREADY_RECEIVE" -> "该物品已领取或正在处理中";
      case "NOT_FOUND" -> "保管箱内无此物品";
      case "TRANSFER_FAILED" -> "背包空间不足或投递失败，物品已安全保留在保管箱";
      default -> "保管箱领取失败，请稍后重试";
    };
  }

  /** 捕获 0xC30D 直购链路中的 IllegalStateException 等非受检异常，转为明确失败回包防止客户端假死。 */
  public static DirectPurchaseReply guardDirectPurchaseReply(Supplier<DirectPurchaseReply> action) {
    if (action == null) {
      return DirectPurchaseReply.failure("INVALID_ACTION", "购买请求处理程序为空", 0);
    }
    try {
      DirectPurchaseReply reply = action.get();
      if (reply == null) {
        return DirectPurchaseReply.failure("EMPTY_REPLY", "购买服务未返回有效回包", 0);
      }
      return reply;
    } catch (IllegalStateException stateFailure) {
      log.warn("[shop-guard] 0xC30D direct purchase failed cleanly: {}", stateFailure.getMessage());
      return DirectPurchaseReply.failure("PURCHASE_STATE_ERROR", "购买处理异常，请稍后重试", 0);
    } catch (RuntimeException runtimeFailure) {
      log.warn(
          "[shop-guard] 0xC30D direct purchase unexpected error: {}", runtimeFailure.getMessage());
      return DirectPurchaseReply.failure("PURCHASE_RUNTIME_ERROR", "购买处理失败，请稍后重试", 0);
    }
  }
}
