// 【模块职责】维护按操作者统计的 GM 角色编辑滑动窗口配额。
// 【上游入口与下游输出】GmCharacterOperations 在提交角色编辑前校验配额并在成功后入账。
// 【线程模型与不变量】内部加锁且操作者键数量有上限，过期窗口随访问自动清理。
// 【安全修改指南（供人类与轻量 AI 阅读）】仅在隔离库验证超配额拒绝、超管隔离与窗口容量边界。
package org.jfzr.admin;

import java.util.ArrayDeque;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;

final class GmCharacterEditQuota {
  static final long WINDOW_NS = TimeUnit.MINUTES.toNanos(10);
  static final int OPERATOR_MAX_REQUESTS = 10;
  static final long OPERATOR_MAX_GOLD_DELTA = 50_000_000L;
  static final long OPERATOR_MAX_CASH_DELTA = 100_000L;
  static final int DEFAULT_SUPER_ADMIN_MAX_REQUESTS = 50;
  static final long DEFAULT_SUPER_ADMIN_MAX_GOLD_DELTA = 1_000_000_000L;
  static final long DEFAULT_SUPER_ADMIN_MAX_CASH_DELTA = 2_000_000L;
  static final int MAX_OPERATORS = 1024;
  private static final int MAX_CONFIG_REQUESTS = 10_000;
  private static final long MAX_CONFIG_GOLD_DELTA = 100_000_000_000_000L;
  private static final long MAX_CONFIG_CASH_DELTA = 10_000_000_000_000L;

  private record Entry(long atNs, long goldDelta, long cashDelta) {}

  private record Limits(int maxRequests, long maxGoldDelta, long maxCashDelta) {}

  private static final class OperatorWindow {
    final ArrayDeque<Entry> entries = new ArrayDeque<>();
    long totalGoldDelta;
    long totalCashDelta;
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

  GmCharacterEditQuota() {
    this(WINDOW_NS);
  }

  GmCharacterEditQuota(long windowNs) {
    this.windowNs = Math.max(1L, windowNs);
  }

  String checkRejection(AdminAuth.Login user, long goldDelta, long cashDelta, long nowNs) {
    requireNonNegativeDeltas(goldDelta, cashDelta);
    Limits limits = limitsFor(user.role());
    String key = actorKey(user);
    synchronized (lock) {
      OperatorWindow window = byOperator.get(key);
      if (window == null) {
        return checkAgainstLimits(0, 0L, 0L, goldDelta, cashDelta, limits);
      }
      pruneExpired(window, nowNs);
      if (window.entries.isEmpty()) {
        byOperator.remove(key);
        return checkAgainstLimits(0, 0L, 0L, goldDelta, cashDelta, limits);
      }
      return checkAgainstLimits(
          window.entries.size(),
          window.totalGoldDelta,
          window.totalCashDelta,
          goldDelta,
          cashDelta,
          limits);
    }
  }

  void record(AdminAuth.Login user, long goldDelta, long cashDelta, long nowNs) {
    requireNonNegativeDeltas(goldDelta, cashDelta);
    String key = actorKey(user);
    synchronized (lock) {
      OperatorWindow window = byOperator.computeIfAbsent(key, ignored -> new OperatorWindow());
      pruneExpired(window, nowNs);
      window.entries.addLast(new Entry(nowNs, goldDelta, cashDelta));
      window.totalGoldDelta = saturatingAdd(window.totalGoldDelta, goldDelta);
      window.totalCashDelta = saturatingAdd(window.totalCashDelta, cashDelta);
    }
  }

  private static void requireNonNegativeDeltas(long goldDelta, long cashDelta) {
    if (goldDelta < 0L || cashDelta < 0L) {
      throw new IllegalArgumentException("invalid_quota_delta");
    }
  }

  private static long saturatingAdd(long current, long delta) {
    long sum = current + delta;
    return sum < current ? Long.MAX_VALUE : sum;
  }

  private static String checkAgainstLimits(
      int usedRequests,
      long usedGoldDelta,
      long usedCashDelta,
      long addGoldDelta,
      long addCashDelta,
      Limits limits) {
    if (usedRequests < 0
        || usedGoldDelta < 0L
        || usedCashDelta < 0L
        || addGoldDelta < 0L
        || addCashDelta < 0L) {
      throw new IllegalArgumentException("invalid_quota_delta");
    }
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

  private void pruneExpired(OperatorWindow window, long nowNs) {
    while (!window.entries.isEmpty() && nowNs - window.entries.peekFirst().atNs() >= windowNs) {
      Entry expired = window.entries.removeFirst();
      window.totalGoldDelta = Math.max(0L, window.totalGoldDelta - expired.goldDelta());
      window.totalCashDelta = Math.max(0L, window.totalCashDelta - expired.cashDelta());
    }
    if (window.entries.isEmpty()) {
      window.totalGoldDelta = 0L;
      window.totalCashDelta = 0L;
    }
  }

  private static Limits limitsFor(AdminAuth.Role role) {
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
