// 【模块职责】定义按操作者统计的 GM 发信滑动窗口配额上限与防溢出校验规则。
// 【上游入口与下游输出】GmMailOperations 在 SQLite 写事务内聚合窗口用量后调用本类判定是否超额。
// 【线程模型与不变量】无状态纯函数，配额事实来源完全由数据库事务保证。
// 【安全修改指南（供人类与轻量 AI 阅读）】仅在隔离库验证超配额拒绝、回滚零误扣与重启持久生效。
package org.jfzr.admin;

import java.util.Locale;
import java.util.concurrent.TimeUnit;

final class GmMailQuota {
  static final long WINDOW_SECONDS = TimeUnit.MINUTES.toSeconds(10);
  static final int OPERATOR_MAX_REQUESTS = 10;
  static final long OPERATOR_BATCH_MULTIPLIER = 5L;
  static final int DEFAULT_SUPER_ADMIN_MAX_REQUESTS = 50;
  static final long DEFAULT_SUPER_ADMIN_BATCH_MULTIPLIER = 20L;
  private static final int MAX_CONFIG_REQUESTS = 10_000;
  private static final long MAX_CONFIG_MULTIPLIER = 100_000L;

  record Limits(int maxRequests, long maxRecipients, long maxGold, long maxQty) {}

  private GmMailQuota() {}

  static String checkRejection(
      AdminAuth.Login user,
      long usedRequests,
      long usedRecipients,
      long usedGold,
      long usedQty,
      int addRecipients,
      long addGold,
      long addQty) {
    Limits limits = limitsFor(user.role());
    return checkAgainstLimits(
        usedRequests,
        usedRecipients,
        usedGold,
        usedQty,
        addRecipients,
        addGold,
        addQty,
        limits);
  }

  static String checkAgainstLimits(
      long usedRequests,
      long usedRecipients,
      long usedGold,
      long usedQty,
      int addRecipients,
      long addGold,
      long addQty,
      Limits limits) {
    if (usedRequests >= limits.maxRequests()) {
      return "requests";
    }
    if (addRecipients > limits.maxRecipients() - usedRecipients) {
      return "recipients";
    }
    if (addGold > limits.maxGold() - usedGold) {
      return "gold";
    }
    if (addQty > limits.maxQty() - usedQty) {
      return "item_qty";
    }
    return null;
  }

  static Limits limitsFor(AdminAuth.Role role) {
    if (role == AdminAuth.Role.SUPER_ADMIN) {
      int maxReq =
          clampInt(
              Integer.getInteger(
                  "jfzr.p9.gmMailSuperAdminMaxRequests", DEFAULT_SUPER_ADMIN_MAX_REQUESTS),
              1,
              MAX_CONFIG_REQUESTS);
      long mult =
          clampLong(
              Long.getLong(
                  "jfzr.p9.gmMailSuperAdminBatchMultiplier",
                  DEFAULT_SUPER_ADMIN_BATCH_MULTIPLIER),
              1L,
              MAX_CONFIG_MULTIPLIER);
      return new Limits(
          maxReq,
          mult * GmMailOperations.MAX_BROADCAST_RECIPIENTS,
          mult * GmMailOperations.MAX_BATCH_GOLD,
          mult * GmMailOperations.MAX_BATCH_ITEM_QTY);
    }
    return new Limits(
        OPERATOR_MAX_REQUESTS,
        OPERATOR_BATCH_MULTIPLIER * GmMailOperations.MAX_BROADCAST_RECIPIENTS,
        OPERATOR_BATCH_MULTIPLIER * GmMailOperations.MAX_BATCH_GOLD,
        OPERATOR_BATCH_MULTIPLIER * GmMailOperations.MAX_BATCH_ITEM_QTY);
  }

  static String actorKey(AdminAuth.Login user) {
    String raw = user == null || user.user() == null ? "" : user.user().strip();
    return raw.isEmpty() ? "unknown" : raw.toLowerCase(Locale.ROOT);
  }

  private static int clampInt(int value, int min, int max) {
    return Math.max(min, Math.min(max, value));
  }

  private static long clampLong(long value, long min, long max) {
    return Math.max(min, Math.min(max, value));
  }
}
