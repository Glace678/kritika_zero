// 【模块职责】定义按操作者统计的 GM 角色编辑滑动窗口配额上限与防溢出校验规则。
// 【上游入口与下游输出】GmCharacterOperations 在 SQLite 写事务内聚合窗口用量后调用本类判定是否超额。
// 【线程模型与不变量】无状态纯函数，配额事实来源完全由数据库事务保证。
// 【安全修改指南（供人类与轻量 AI 阅读）】仅在隔离库验证超配额拒绝、回滚零误扣与重启持久生效。
package org.jfzr.admin;

import java.util.Locale;
import java.util.concurrent.TimeUnit;

final class GmCharacterEditQuota {
  static final long WINDOW_SECONDS = TimeUnit.MINUTES.toSeconds(10);
  static final int OPERATOR_MAX_REQUESTS = 10;
  static final long OPERATOR_MAX_GOLD_DELTA = 50_000_000L;
  static final long OPERATOR_MAX_CASH_DELTA = 100_000L;
  static final int DEFAULT_SUPER_ADMIN_MAX_REQUESTS = 50;
  static final long DEFAULT_SUPER_ADMIN_MAX_GOLD_DELTA = 1_000_000_000L;
  static final long DEFAULT_SUPER_ADMIN_MAX_CASH_DELTA = 2_000_000L;
  private static final int MAX_CONFIG_REQUESTS = 10_000;
  private static final long MAX_CONFIG_GOLD_DELTA = 100_000_000_000_000L;
  private static final long MAX_CONFIG_CASH_DELTA = 10_000_000_000_000L;

  record Limits(int maxRequests, long maxGoldDelta, long maxCashDelta) {}

  private GmCharacterEditQuota() {}

  static String checkRejection(
      AdminAuth.Login user,
      long usedRequests,
      long usedGoldDelta,
      long usedCashDelta,
      long addGoldDelta,
      long addCashDelta) {
    Limits limits = limitsFor(user.role());
    return checkAgainstLimits(
        usedRequests, usedGoldDelta, usedCashDelta, addGoldDelta, addCashDelta, limits);
  }

  static String checkAgainstLimits(
      long usedRequests,
      long usedGoldDelta,
      long usedCashDelta,
      long addGoldDelta,
      long addCashDelta,
      Limits limits) {
    if (usedRequests >= limits.maxRequests()) {
      return "requests";
    }
    if (addGoldDelta > limits.maxGoldDelta() - usedGoldDelta) {
      return "gold_delta";
    }
    if (addCashDelta > limits.maxCashDelta() - usedCashDelta) {
      return "cash_delta";
    }
    return null;
  }

  static Limits limitsFor(AdminAuth.Role role) {
    if (role == AdminAuth.Role.SUPER_ADMIN) {
      int maxReq =
          clampInt(
              Integer.getInteger(
                  "jfzr.p9.gmEditSuperAdminMaxRequests", DEFAULT_SUPER_ADMIN_MAX_REQUESTS),
              1,
              MAX_CONFIG_REQUESTS);
      long maxGoldDelta =
          clampLong(
              Long.getLong(
                  "jfzr.p9.gmEditSuperAdminMaxGoldDelta", DEFAULT_SUPER_ADMIN_MAX_GOLD_DELTA),
              1L,
              MAX_CONFIG_GOLD_DELTA);
      long maxCashDelta =
          clampLong(
              Long.getLong(
                  "jfzr.p9.gmEditSuperAdminMaxCashDelta", DEFAULT_SUPER_ADMIN_MAX_CASH_DELTA),
              1L,
              MAX_CONFIG_CASH_DELTA);
      return new Limits(maxReq, maxGoldDelta, maxCashDelta);
    }
    return new Limits(OPERATOR_MAX_REQUESTS, OPERATOR_MAX_GOLD_DELTA, OPERATOR_MAX_CASH_DELTA);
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
