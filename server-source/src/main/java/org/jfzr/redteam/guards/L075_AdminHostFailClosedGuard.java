// 【职责】提供管理控制面 adminHost 的 fail-closed 解析与校验纯静态守卫。
// 【上下游】供 AdminControlPlane.resolveAdminHost 通过 1 行接线调用；无状态纯静态函数，不读写系统属性或外部 I/O。
// 【线程/不变量】线程安全且无副作用；0.0.0.0 绑定强制非空合法主机，非 0.0.0.0 绑定未配置/空白返回 null，显式传入非法值一律抛 admin_host。
// 【验证入口】JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py 与 org.jfzr.redteam.fuzz.L075_AdminHostFailClosedGuardTest。
package org.jfzr.redteam.guards;

import java.util.Objects;
import java.util.function.Predicate;

public final class L075_AdminHostFailClosedGuard {
  private static final String WILDCARD_BIND = "0.0.0.0";

  private L075_AdminHostFailClosedGuard() {}

  /**
   * 以 fail-closed 契约解析管理控制面主机名。
   *
   * <p>规则：
   * 1. {@code bind} 为 {@code "0.0.0.0"} 时，{@code rawHost} 必须非空且非空白，否则抛出 {@code IllegalArgumentException("admin_host_required")}；
   * 2. {@code bind} 非 {@code "0.0.0.0"} 且 {@code rawHost} 为 {@code null} 或空白时返回 {@code null}；
   * 3. 只要 {@code rawHost} 非空且非空白，无论 {@code bind} 为何值，均执行去空白与 {@code hostValidator.test(host)}，非法时抛出 {@code IllegalArgumentException("admin_host")}，合法时返回规范化后的 {@code host}。
   */
  public static String resolveAdminHostFailClosed(
      String bind, String rawHost, Predicate<String> hostValidator) {
    Objects.requireNonNull(hostValidator, "hostValidator");
    if (rawHost == null || rawHost.isBlank()) {
      if (WILDCARD_BIND.equals(bind)) {
        throw new IllegalArgumentException("admin_host_required");
      }
      return null;
    }
    String host = rawHost.strip();
    if (!hostValidator.test(host)) {
      throw new IllegalArgumentException("admin_host");
    }
    return host;
  }
}
