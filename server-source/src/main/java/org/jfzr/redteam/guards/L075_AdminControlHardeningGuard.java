// 【职责】提供管理控制面 HTTP 来源校验、查询串敏感键拦截与只读遥测快照读取的独立防线胶囊。
// 【上下游】供 AdminControlPlane 与 ConsoleData 通过单行接线调用；零状态纯静态守卫，不持有会话或 I/O 资源。
// 【线程/不变量】全部公开方法线程安全且无副作用；只读遥测守卫严禁触发 JFR 采样启动或注册 JVM ShutdownHook。
// 【验证入口】JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py 与 org.jfzr.redteam.fuzz.L075_AdminControlHardeningGuardTest。
package org.jfzr.redteam.guards;

import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Supplier;

public final class L075_AdminControlHardeningGuard {
  private static final Set<String> SENSITIVE_QUERY_KEYS =
      Set.of("password", "pass", "pwd", "token", "secret", "csrf", "auth", "key");
  private static final int MAX_DECODE_ROUNDS = 2;

  private L075_AdminControlHardeningGuard() {}

  /**
   * 校验管理控制面 HTTP 请求的 Origin、Referer 与 Sec-Fetch-Site 头。
   *
   * <p>规则：
   * 1. Sec-Fetch-Site 为 cross-site 时无条件拒绝；
   * 2. Host 缺失或空白时拒绝；
   * 3. Origin 存在时，必须精确匹配预期 scheme://host；
   * 4. Origin 缺失但 Referer 存在时，解析后的 scheme 与 rawAuthority 必须精确匹配预期源；
   * 5. Origin 与 Referer 均缺失（且非 cross-site）时放行，保持本地回环运维 CLI 兼容。
   */
  public static boolean isAllowedOriginOrReferer(
      String origin, String referer, String secFetchSite, String host, boolean secureCookie) {
    if (isCrossSiteFetch(secFetchSite)) {
      return false;
    }
    if (host == null || host.isBlank()) {
      return false;
    }
    String expectedScheme = secureCookie ? "https" : "http";
    String expectedAuthority = host.strip();
    String expectedOrigin = expectedScheme + "://" + expectedAuthority;
    if (origin != null) {
      return expectedOrigin.equals(origin.strip());
    }
    if (referer != null) {
      return isAllowedReferer(referer, expectedScheme, expectedAuthority);
    }
    return true;
  }

  /**
   * 检测原始 URL 查询串中是否包含敏感凭据键名（大小写不敏感，支持百分号解码及分隔词元校验）。
   */
  public static boolean hasSensitiveQueryParam(String rawQuery) {
    if (rawQuery == null || rawQuery.isBlank()) {
      return false;
    }
    for (String segment : rawQuery.split("&")) {
      if (segment.isEmpty()) {
        continue;
      }
      int eqIndex = segment.indexOf('=');
      String rawKey = eqIndex >= 0 ? segment.substring(0, eqIndex) : segment;
      if (isSensitiveKey(rawKey)) {
        return true;
      }
    }
    return false;
  }

  /**
   * 只读遥测快照读取契约守卫：仅执行快照读取并返回不可变防御性副本，严禁触发后台采样启动或注册 ShutdownHook。
   */
  public static Map<String, Object> readOnlyTelemetrySnapshot(
      Supplier<Map<String, Object>> snapshotSupplier) {
    Objects.requireNonNull(snapshotSupplier, "snapshotSupplier 不能为空");
    Map<String, Object> snapshot = snapshotSupplier.get();
    if (snapshot == null || snapshot.isEmpty()) {
      return Map.of();
    }
    return Collections.unmodifiableMap(new LinkedHashMap<>(snapshot));
  }

  private static boolean isCrossSiteFetch(String secFetchSite) {
    return secFetchSite != null && "cross-site".equalsIgnoreCase(secFetchSite.strip());
  }

  private static boolean isAllowedReferer(
      String referer, String expectedScheme, String expectedAuthority) {
    String trimmed = referer.strip();
    if (trimmed.isEmpty()) {
      return false;
    }
    URI uri;
    try {
      uri = URI.create(trimmed);
    } catch (IllegalArgumentException invalidUri) {
      return false;
    }
    String scheme = uri.getScheme();
    String rawAuthority = uri.getRawAuthority();
    if (scheme == null || rawAuthority == null || uri.getRawUserInfo() != null) {
      return false;
    }
    return expectedScheme.equalsIgnoreCase(scheme) && expectedAuthority.equals(rawAuthority);
  }

  private static boolean isSensitiveKey(String rawKey) {
    if (matchesSensitiveToken(rawKey)) {
      return true;
    }
    String decoded = decodeKey(rawKey);
    return !decoded.equals(rawKey) && matchesSensitiveToken(decoded);
  }

  private static String decodeKey(String rawKey) {
    String current = rawKey;
    for (int round = 0; round < MAX_DECODE_ROUNDS; round++) {
      String next;
      try {
        next = URLDecoder.decode(current, StandardCharsets.UTF_8);
      } catch (IllegalArgumentException malformedEncoding) {
        return current;
      }
      if (next.equals(current)) {
        return current;
      }
      current = next;
    }
    return current;
  }

  private static boolean matchesSensitiveToken(String candidate) {
    String normalized = candidate.strip().toLowerCase(Locale.ROOT);
    if (normalized.isEmpty()) {
      return false;
    }
    if (SENSITIVE_QUERY_KEYS.contains(normalized)) {
      return true;
    }
    for (String part : normalized.split("[_\\-.]")) {
      if (SENSITIVE_QUERY_KEYS.contains(part)) {
        return true;
      }
    }
    return false;
  }
}
