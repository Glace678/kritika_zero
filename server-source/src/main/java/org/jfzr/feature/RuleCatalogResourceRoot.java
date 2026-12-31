// 【模块职责】为宝石与星纹规则目录提供统一只读资源根解析与 ServerConfig 回退缓存。
// 【上游入口与下游输出】JewelRuleCatalog 与 StarEngraveRuleCatalog 调用；读取属性、环境变量与 ServerConfig，输出规范化路径。
// 【线程模型与不变量】volatile + 同步锁缓存 ServerConfig 回退值；防路径穿越，缺配或异常严格返回 null fail-closed。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整优先级或路径校验后运行 JewelSocketServiceRegression 与 StarEngraveServiceRegression。

package org.jfzr.feature;

import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.Objects;
import org.jfzr.config.ServerConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

final class RuleCatalogResourceRoot {
  static final String RESOURCE_ROOT_PROP = "jfzr.resource.root";
  static final String RESOURCE_ROOT_ENV = "JFZR_RESOURCE_ROOT";
  static final String LEGACY_RESOURCE_ROOT_PROP = "jfzr.resourceRoot";
  private static final String CONFIG_PROP = "jfzr.config";

  private static final Logger log = LoggerFactory.getLogger(RuleCatalogResourceRoot.class);
  private static final Object CONFIG_CACHE_LOCK = new Object();
  private static volatile CachedConfigRoot cachedConfigRoot;

  private record CachedConfigRoot(String configProp, String resourceRoot) {}

  private RuleCatalogResourceRoot() {}

  static void clearCache() {
    synchronized (CONFIG_CACHE_LOCK) {
      cachedConfigRoot = null;
    }
  }

  static String resolveResourceRoot() {
    String explicit =
        firstNonBlank(
            System.getProperty(RESOURCE_ROOT_PROP),
            System.getenv(RESOURCE_ROOT_ENV),
            System.getProperty(LEGACY_RESOURCE_ROOT_PROP));
    if (explicit != null) {
      return explicit;
    }
    return resolveServerConfigResourceRoot();
  }

  static Path resolveDatabaseDir(String resourceRoot) {
    Path base = normalizeBase(resourceRoot);
    if (base == null) {
      return null;
    }
    Path commonDir = base.resolve("Common/Database").normalize();
    if (commonDir.startsWith(base) && Files.isDirectory(commonDir)) {
      return commonDir;
    }
    Path directDir = base.resolve("Database").normalize();
    if (directDir.startsWith(base) && Files.isDirectory(directDir)) {
      return directDir;
    }
    return null;
  }

  static Path resolveXmlFile(String resourceRoot, String relativeItemPath) {
    Path base = normalizeBase(resourceRoot);
    if (base == null || relativeItemPath == null || relativeItemPath.isBlank()) {
      return null;
    }
    Path commonPath = base.resolve("Common/Database").resolve(relativeItemPath).normalize();
    if (commonPath.startsWith(base) && Files.isRegularFile(commonPath)) {
      return commonPath;
    }
    Path directPath = base.resolve("Database").resolve(relativeItemPath).normalize();
    if (directPath.startsWith(base) && Files.isRegularFile(directPath)) {
      return directPath;
    }
    return null;
  }

  static Path normalizeBase(String rawPath) {
    String trimmed = trimToNull(rawPath);
    if (trimmed == null) {
      return null;
    }
    try {
      return Path.of(trimmed).toAbsolutePath().normalize();
    } catch (InvalidPathException failure) {
      log.warn("Invalid configured resource path: {}", failure.getMessage());
      return null;
    }
  }

  static String firstNonBlank(String... candidates) {
    for (String candidate : candidates) {
      String trimmed = trimToNull(candidate);
      if (trimmed != null) {
        return trimmed;
      }
    }
    return null;
  }

  private static String resolveServerConfigResourceRoot() {
    String configProp = trimToNull(System.getProperty(CONFIG_PROP));
    CachedConfigRoot cached = cachedConfigRoot;
    if (cached != null && Objects.equals(cached.configProp(), configProp)) {
      return cached.resourceRoot();
    }
    synchronized (CONFIG_CACHE_LOCK) {
      cached = cachedConfigRoot;
      if (cached != null && Objects.equals(cached.configProp(), configProp)) {
        return cached.resourceRoot();
      }
      String resolved = loadServerConfigResourceRoot();
      cachedConfigRoot = new CachedConfigRoot(configProp, resolved);
      return resolved;
    }
  }

  private static String loadServerConfigResourceRoot() {
    try {
      return trimToNull(ServerConfig.load().effectiveResourceRoot());
    } catch (RuntimeException failure) {
      log.warn("Failed to resolve resource.root from ServerConfig: {}", failure.getMessage());
      return null;
    }
  }

  private static String trimToNull(String value) {
    if (value == null || value.isBlank()) {
      return null;
    }
    return value.trim();
  }
}
