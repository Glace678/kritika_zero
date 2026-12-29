// 【模块职责】维护按操作者统计的 GM 发信滑动窗口配额。
// 【上游入口与下游输出】GmMailOperations 在提交发信前校验配额并在成功后入账。
// 【线程模型与不变量】内部加锁且操作者键数量有上限，过期窗口随访问自动清理。
// 【安全修改指南（供人类与轻量 AI 阅读）】仅在隔离库验证超配额拒绝与窗口容量边界。
package org.jfzr.admin;

import java.util.ArrayDeque;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;

final class GmMailQuota {
  static final long WINDOW_NS = TimeUnit.MINUTES.toNanos(10);
  static final int OPERATOR_MAX_REQUESTS = 10;
  static final long OPERATOR_BATCH_MULTIPLIER = 5L;
  static final int DEFAULT_SUPER_ADMIN_MAX_REQUESTS = 50;
  static final long DEFAULT_SUPER_ADMIN_BATCH_MULTIPLIER = 20L;
  static final int MAX_OPERATORS = 1024;
  private static final int MAX_CONFIG_REQUESTS = 10_000;
  private static final long MAX_CONFIG_MULTIPLIER = 100_000L;

  private record Entry(long atNs, int recipients, long totalGold, long totalQty) {}

  private record Limits(int maxRequests, long maxRecipients, long maxGold, long maxQty) {}

  private static final class OperatorWindow {
    final ArrayDeque<Entry> entries = new ArrayDeque<>();
    long totalRecipients;
    long totalGold;
    long totalQty;
  }

  private final Object lock = new Object();
  private final long windowNs;
  private final Map<String, OperatorWindow> byOperator =
      new LinkedHashMap<>(32, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, OperatorWindow> eldest) {
          return size() > MAX_OPERATORS;
        }
      };

  GmMailQuota() {
    this(WINDOW_NS);
  }

  GmMailQuota(long windowNs) {
    this.windowNs = Math.max(1L, windowNs);
  }

  String checkRejection(
      AdminAuth.Login user, int recipients, long totalGold, long totalQty, long nowNs) {
    Limits limits = limitsFor(user.role());
    String key = actorKey(user);
    synchronized (lock) {
      OperatorWindow window = byOperator.get(key);
      if (window == null) {
        return checkAgainstLimits(0, 0L, 0L, 0L, recipients, totalGold, totalQty, limits);
      }
      pruneExpired(window, nowNs);
      if (window.entries.isEmpty()) {
        byOperator.remove(key);
        return checkAgainstLimits(0, 0L, 0L, 0L, recipients, totalGold, totalQty, limits);
      }
      return checkAgainstLimits(
          window.entries.size(),
          window.totalRecipients,
          window.totalGold,
          window.totalQty,
          recipients,
          totalGold,
          totalQty,
          limits);
    }
  }

  void record(AdminAuth.Login user, int recipients, long totalGold, long totalQty, long nowNs) {
    String key = actorKey(user);
    synchronized (lock) {
      OperatorWindow window = byOperator.computeIfAbsent(key, ignored -> new OperatorWindow());
      pruneExpired(window, nowNs);
      window.entries.addLast(new Entry(nowNs, recipients, totalGold, totalQty));
      window.totalRecipients += recipients;
      window.totalGold += totalGold;
      window.totalQty += totalQty;
    }
  }

  private static String checkAgainstLimits(
      int usedRequests,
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

  private void pruneExpired(OperatorWindow window, long nowNs) {
    while (!window.entries.isEmpty() && nowNs - window.entries.peekFirst().atNs() >= windowNs) {
      Entry expired = window.entries.removeFirst();
      window.totalRecipients -= expired.recipients();
      window.totalGold -= expired.totalGold();
      window.totalQty -= expired.totalQty();
    }
  }

  private static Limits limitsFor(AdminAuth.Role role) {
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

  private static String actorKey(AdminAuth.Login user) {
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
