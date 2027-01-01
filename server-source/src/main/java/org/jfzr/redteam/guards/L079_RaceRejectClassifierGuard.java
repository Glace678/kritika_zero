// 【模块职责】维护金库/背包并发压测的业务竞态拒绝白名单，拦截系统契约异常并校验分动作提交下限。
// 【上游入口与下游输出】供 L079_InventoryBankFullSchemaRaceTest 与存量红队压测套件调用，无数据库副作用。
// 【线程模型与不变量】纯无状态静态方法与不可变白名单集合；任何非白名单异常、耗尽重试的 SQLITE_BUSY 或零提交分支必抛 AssertionError。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整白名单或下限断言后运行 L079_InventoryBankFullSchemaRaceTest 验证正反例。

package org.jfzr.redteam.guards;

import java.util.Arrays;
import java.util.Set;

/**
 * 并发压测拒绝归因守卫（L079 R2）。
 *
 * <p>严格区分合法业务竞态拒绝（如并发抽空、目标槽占用、部分交换不支持）与系统/契约异常（如
 * {@code Invalid inventory snapshot input}、{@code Read authoritative inventory item failed}、
 * {@code no such table} 及重试耗尽的 {@code SQLITE_BUSY}），同时强制校验分动作提交下限，彻底封堵零提交假绿盲区。
 */
public final class L079_RaceRejectClassifierGuard {
  private static final Set<String> ALLOWED_BUSINESS_REJECTS =
      Set.of(
          "Bank item unavailable",
          "Bank item missing",
          "Bag item not found",
          "Source bank item missing",
          "Inventory source slot is empty",
          "Destination bank slot occupied",
          "Destination bag slot occupied",
          "Partial swap unsupported",
          "Deposit count exceeds stack",
          "Destination stack exceeds max stack count");

  private L079_RaceRejectClassifierGuard() {}

  /** 返回不可变的业务竞态拒绝白名单集合。 */
  public static Set<String> allowedMessages() {
    return ALLOWED_BUSINESS_REJECTS;
  }

  /** 判断异常是否命中合法业务竞态拒绝白名单（不含耗尽重试的 SQLITE_BUSY）。 */
  public static boolean isAllowedBusinessReject(Throwable error) {
    if (error == null || L079_BankTxnReadWriteGuard.isBusy(error)) {
      return false;
    }
    if (!(error instanceof IllegalArgumentException) && !(error instanceof IllegalStateException)) {
      return false;
    }
    if (error.getCause() != null) {
      return false;
    }
    String message = error.getMessage();
    return message != null && ALLOWED_BUSINESS_REJECTS.contains(message);
  }

  /**
   * 对并发压测中捕获的异常执行严格归因：命中白名单则返回拒绝文案，否则立即抛出 {@link AssertionError} 中断压测。
   */
  public static String classifyOrThrow(Throwable error) {
    if (error == null) {
      throw new AssertionError("Race reject classifier received null throwable");
    }
    if (L079_BankTxnReadWriteGuard.isBusy(error)) {
      throw new AssertionError(
          "Exhausted SQLITE_BUSY/SQLITE_LOCKED retries: " + describe(error), error);
    }
    if (!isAllowedBusinessReject(error)) {
      throw new AssertionError(
          "Non-whitelisted contract/system exception swallowed in race test: " + describe(error),
          error);
    }
    return error.getMessage();
  }

  /**
   * 校验每个动作分支的实际提交次数均不低于要求下限，任意分支低于下限立即抛出 {@link AssertionError}。
   */
  public static void assertPerActionCommitFloor(int[] commits, int[] minRequired) {
    if (commits == null || minRequired == null) {
      throw new AssertionError("Commit floor arrays must not be null");
    }
    if (commits.length == 0 || commits.length != minRequired.length) {
      throw new AssertionError(
          "Commit floor length mismatch: commits="
              + commits.length
              + " minRequired="
              + minRequired.length);
    }
    for (int i = 0; i < commits.length; i++) {
      if (minRequired[i] < 0) {
        throw new AssertionError("Invalid negative minRequired[" + i + "]=" + minRequired[i]);
      }
      if (commits[i] < minRequired[i]) {
        throw new AssertionError(
            "Action["
                + i
                + "] commit floor violated: actual="
                + commits[i]
                + " < required="
                + minRequired[i]
                + " allCommits="
                + Arrays.toString(commits));
      }
    }
  }

  private static String describe(Throwable error) {
    String detail = error.getClass().getName() + ": " + error.getMessage();
    Throwable cause = error.getCause();
    if (cause == null) {
      return detail;
    }
    return detail + " [cause=" + cause.getClass().getName() + ": " + cause.getMessage() + "]";
  }
}
