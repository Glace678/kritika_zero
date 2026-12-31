// 【模块职责】提供账号大小写归一化与键比对防线胶囊，统一登录、切线票据池与会话表的账号键空间。
// 【上游入口与下游输出】供网关登录、切线签发/核销、游戏服会话归属与启动器校验调用；输出规范化 ASCII/Unicode 小写键。
// 【线程模型与不变量】无状态纯函数且线程安全；使用 Locale.ROOT 消除区域大小写歧义，null 或空白输入恒返回空串且不抛 NPE。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改归一化规则后必须同步运行 L053_AccountCaseNormalizationBypassTest 验证票据与顶号不变量。
package org.jfzr.redteam.guards;

import java.util.Locale;

/**
 * Stateless, thread-safe account key normalization guard.
 *
 * <p>Aligns in-memory ticket pool keys, active game session keys, and account ownership checks
 * with case-insensitive database lookups ({@code WHERE LOWER(login) = ?}).
 */
public final class L053_AccountCaseNormalizationGuard {
  private L053_AccountCaseNormalizationGuard() {}

  /**
   * Normalizes a raw account identifier by trimming surrounding whitespace and lowercasing under
   * {@link Locale#ROOT}. Returns an empty string {@code ""} for {@code null} or blank inputs.
   */
  public static String canonicalAccountKey(String rawAccount) {
    if (rawAccount == null) {
      return "";
    }
    String trimmed = rawAccount.trim();
    if (trimmed.isEmpty()) {
      return "";
    }
    return trimmed.toLowerCase(Locale.ROOT);
  }

  /**
   * Returns {@code true} iff both account strings resolve to the same non-empty canonical key.
   * Blank or {@code null} inputs never match.
   */
  public static boolean sameAccount(String a, String b) {
    String keyA = canonicalAccountKey(a);
    String keyB = canonicalAccountKey(b);
    return !keyA.isEmpty() && keyA.equals(keyB);
  }

  /**
   * Resolves the canonical login preferring the authoritative database {@code row.login()} value,
   * falling back to {@code rawInput} when {@code dbLogin} is null or blank.
   */
  public static String resolveCanonicalLogin(String dbLogin, String rawInput) {
    String canonicalDb = canonicalAccountKey(dbLogin);
    if (!canonicalDb.isEmpty()) {
      return canonicalDb;
    }
    return canonicalAccountKey(rawInput);
  }

  /** Explicit semantic entry point for {@code AccountRegistry} ticket-pool keys. */
  public static String normalizeForTicketKey(String rawAccount) {
    return canonicalAccountKey(rawAccount);
  }

  /** Explicit semantic entry point for {@code SessionManager} and {@code GameHandler} session keys. */
  public static String normalizeForSessionKey(String rawAccount) {
    return canonicalAccountKey(rawAccount);
  }
}
