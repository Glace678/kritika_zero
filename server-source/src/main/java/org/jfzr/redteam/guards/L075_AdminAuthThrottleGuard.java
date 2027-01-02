// 【职责】提供基于静态角色白名单的 AdminAuth 限流分桶归一守卫胶囊，阻断未配置角色存在性枚举。
// 【上下游】供 AdminAuth.throttleKey 通过单行接线调用；零状态纯静态函数，不查询运行时 credentials。
// 【线程/不变量】全部公开方法线程安全且无副作用；每 IP 限流桶上界严格维持 4 个（admin、operator、viewer、<unknown>）。
// 【验证入口】JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py 与 org.jfzr.redteam.fuzz.L075_AdminAuthRoleEnumTest。
package org.jfzr.redteam.guards;

import java.util.Locale;
import java.util.Set;

/**
 * 静态角色白名单限流分桶守卫胶囊（L075）。
 *
 * <p>将登录限流分桶与运行时 {@code AdminAuth.credentials} 配置解耦，确保 {@code admin}、{@code operator}、
 * {@code viewer} 无论是否启用均映射至各自独立分桶，其余未知用户名统一折叠至 {@code <unknown>}。
 */
public final class L075_AdminAuthThrottleGuard {
  public static final String UNKNOWN_USER_BUCKET = "<unknown>";
  private static final Set<String> STATIC_ROLE_BUCKETS = Set.of("admin", "operator", "viewer");

  private L075_AdminAuthThrottleGuard() {}

  /**
   * 将登录用户名归一化为静态限流分桶标识。
   *
   * <p>对固定白名单 {@code admin}、{@code operator}、{@code viewer}（忽略 ASCII 大小写）返回对应小写角色名，
   * 其余输入（含 {@code null}、空串、含空白或任意未知用户名）统一返回 {@link #UNKNOWN_USER_BUCKET}。
   */
  public static String normalizeBucketUser(String user) {
    if (user == null || user.isEmpty()) {
      return UNKNOWN_USER_BUCKET;
    }
    String lowered = user.toLowerCase(Locale.ROOT);
    return STATIC_ROLE_BUCKETS.contains(lowered) ? lowered : UNKNOWN_USER_BUCKET;
  }

  /** 按 {@code address + "\0" + normalizeBucketUser(user)} 构造无角色枚举差异的限流键。 */
  public static String throttleKey(String address, String user) {
    String safeAddress = address == null ? "" : address;
    return safeAddress + "\0" + normalizeBucketUser(user);
  }
}
