// 【模块职责】为本地启动器 HTTP 协议边界提供原始路径白名单、跨站来源核验与表单控制字符拦截守卫。
// 【上游入口与下游输出】供 LauncherApi.route() 与 LauncherApi.parseForm() 接入执行协议边界判定，输出纯布尔结果。
// 【线程模型与不变量】无状态纯静态工具类，线程安全；所有校验均基于不可变白名单集合与严格 fail-closed 规则。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改路由白名单、来源策略或表单键规则后运行 L075_LauncherProtocolBoundaryGuardTest 全量回归。
package org.jfzr.redteam.guards;

import java.net.URI;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

public final class L075_LauncherProtocolBoundaryGuard {
  private static final Set<String> ALLOWED_RAW_PATHS =
      Set.of(
          "/api/status",
          "/api/register",
          "/api/login",
          "/api/logout",
          "/api/ticket",
          "/api/experience",
          "/api/shutdown");

  private static final Set<String> ALLOWED_LOOPBACK_HOSTS =
      Set.of("127.0.0.1", "localhost", "[::1]");

  private static final Set<String> ALLOWED_SEC_FETCH_SITES = Set.of("none", "same-origin");

  private static final Pattern SAFE_FORM_KEY_PATTERN = Pattern.compile("[a-zA-Z0-9_]{1,40}");

  private L075_LauncherProtocolBoundaryGuard() {}

  public static boolean isStrictAllowedRawPath(String rawPath) {
    if (rawPath == null || containsControlChar(rawPath)) {
      return false;
    }
    if (rawPath.indexOf('%') >= 0
        || rawPath.indexOf('\\') >= 0
        || rawPath.contains("..")
        || rawPath.contains("//")) {
      return false;
    }
    return ALLOWED_RAW_PATHS.contains(rawPath);
  }

  public static boolean isAllowedOriginAndReferer(
      String origin, String referer, String secFetchSite, int boundPort) {
    if (origin != null) {
      return false;
    }
    if (!isAllowedSecFetchSite(secFetchSite)) {
      return false;
    }
    return isAllowedReferer(referer, boundPort);
  }

  public static boolean isSafeFormEntry(String decodedKey, String decodedValue) {
    if (decodedKey == null || decodedValue == null || decodedKey.isEmpty()) {
      return false;
    }
    if (hasControlBreak(decodedKey) || hasControlBreak(decodedValue)) {
      return false;
    }
    return SAFE_FORM_KEY_PATTERN.matcher(decodedKey).matches();
  }

  private static boolean isAllowedSecFetchSite(String secFetchSite) {
    if (secFetchSite == null) {
      return true;
    }
    if (containsControlChar(secFetchSite)) {
      return false;
    }
    String normalized = secFetchSite.trim().toLowerCase(Locale.ROOT);
    return ALLOWED_SEC_FETCH_SITES.contains(normalized);
  }

  private static boolean isAllowedReferer(String referer, int boundPort) {
    if (referer == null) {
      return true;
    }
    if (boundPort < 1 || boundPort > 65535 || referer.isBlank() || containsControlChar(referer)) {
      return false;
    }
    URI uri;
    try {
      uri = URI.create(referer.trim());
    } catch (IllegalArgumentException invalidUri) {
      return false;
    }
    if (!"http".equalsIgnoreCase(uri.getScheme()) || uri.getRawUserInfo() != null) {
      return false;
    }
    String host = uri.getHost();
    if (host == null || !ALLOWED_LOOPBACK_HOSTS.contains(host.toLowerCase(Locale.ROOT))) {
      return false;
    }
    int effectivePort = uri.getPort() == -1 ? 80 : uri.getPort();
    return effectivePort == boundPort;
  }

  private static boolean containsControlChar(String text) {
    for (int i = 0; i < text.length(); i++) {
      char c = text.charAt(i);
      if (c < 0x20 || c == 0x7F) {
        return true;
      }
    }
    return false;
  }

  private static boolean hasControlBreak(String text) {
    return text.indexOf('\r') >= 0 || text.indexOf('\n') >= 0 || text.indexOf('\0') >= 0;
  }
}
