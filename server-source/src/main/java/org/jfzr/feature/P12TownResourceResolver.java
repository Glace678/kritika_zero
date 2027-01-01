/* 【模块职责】统一解析 P12 城镇便利与小游戏 8 份外部数据表的资源根路径，并提供缺表诊断与启动自检。
 * 【上游入口与下游输出】供 P12TownParcelSupportService、P12TownQuizSlotService、P12TownConvenienceService 与 Bootstrap 调用。
 * 【线程模型与不变量】无锁只读解析与线程安全去重告警；缺表或非法路径一律返回 null 保持 fail-closed，绝不伪造数据。
 * 【安全修改指南（供人类与轻量 AI 阅读）】严禁在缺表时返回虚构默认值；改动后运行 P12MinigameLoopRegression 与 P12TownConvenienceRegression。
 */

package org.jfzr.feature;

import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class P12TownResourceResolver {
  public static final String RESOURCE_DIR_PROP = "jfzr.resource.dir";
  public static final String RESOURCE_ROOT_CAMEL_PROP = "jfzr.resourceRoot";
  public static final String RESOURCE_ROOT_DOT_PROP = "jfzr.resource.root";
  public static final String SERVER_CONFIG_RESOURCE_ROOT_PROP = "resource.root";
  public static final String RESOURCE_ROOT_ENV = "JFZR_RESOURCE_ROOT";
  public static final String SUB_PATH_PREFIX = "Common/Database";

  public static final List<String> REQUIRED_TABLES =
      List.of(
          P12TownParcelSupportService.PARCEL_BOX_TABLE_FILE,
          P12TownParcelSupportService.EXP_SUPPORT_TABLE_FILE,
          P12TownParcelSupportService.SUMMON_NPC_TABLE_FILE,
          "MiniSlotGameInfo.xml",
          "QuizInfo_CN.xml",
          "QuizBoxRewardInfo.xml",
          "QuizTableInfo.xml",
          "QuizTableLevelInfo.xml");

  private static final Logger log = LoggerFactory.getLogger(P12TownResourceResolver.class);
  private static final Set<String> WARNED_MISSING = ConcurrentHashMap.newKeySet();
  private static final int MAX_WARN_CACHE = 256;
  private static volatile Path defaultResourceRoot;

  private P12TownResourceResolver() {}

  public record Resolution(
      Path file, String source, List<Path> attemptedRoots, String relativePath) {}

  public record StartupAuditReport(
      String source, List<Path> attemptedRoots, List<Path> loadedPaths, List<Path> missingPaths) {}

  private record RootSelection(String source, List<Path> roots) {}

  public static void installDefaultResourceRoot(Path resourceRoot) {
    defaultResourceRoot = resourceRoot;
  }

  public static void clearDefaultResourceRoot() {
    defaultResourceRoot = null;
  }

  public static Resolution resolveFile(String fileName) {
    if (fileName == null || fileName.isBlank()) {
      return new Resolution(null, "invalid", List.of(), "");
    }
    String cleanName = fileName.trim();
    String relativePath = SUB_PATH_PREFIX + "/" + cleanName;
    RootSelection selection = selectRoots();
    for (Path root : selection.roots()) {
      Path resolved = resolveInRoot(root, cleanName);
      if (resolved != null) {
        return new Resolution(resolved, selection.source(), selection.roots(), relativePath);
      }
    }
    return new Resolution(null, selection.source(), selection.roots(), relativePath);
  }

  public static StartupAuditReport auditExternalTablesOnStartup() {
    RootSelection selection = selectRoots();
    List<Path> loaded = new ArrayList<>();
    List<Path> missing = new ArrayList<>();
    for (String tableFile : REQUIRED_TABLES) {
      Resolution resolution = resolveFile(tableFile);
      if (resolution.file() != null) {
        loaded.add(resolution.file());
      } else {
        missing.add(expectedPath(selection.roots(), tableFile));
      }
    }
    StartupAuditReport report =
        new StartupAuditReport(
            selection.source(),
            selection.roots(),
            List.copyOf(loaded),
            List.copyOf(missing));
    logStartupAudit(report);
    return report;
  }

  static void warnMissingOnce(Logger targetLog, String tag, Resolution resolution) {
    if (resolution == null || resolution.file() != null) {
      return;
    }
    String key = tag + "|" + resolution.relativePath() + "|" + resolution.attemptedRoots();
    if (WARNED_MISSING.size() >= MAX_WARN_CACHE) {
      WARNED_MISSING.clear();
    }
    if (!WARNED_MISSING.add(key)) {
      return;
    }
    Logger logger = targetLog != null ? targetLog : log;
    logger.warn(
        "{} Missing external table '{}' (source={}, attemptedRoots={}); "
            + "configure -D{}/-D{}/-D{}/-D{} or env {} with authentic Resource/Common/Database/ (fail-closed)",
        tag,
        resolution.relativePath(),
        resolution.source(),
        resolution.attemptedRoots(),
        RESOURCE_DIR_PROP,
        RESOURCE_ROOT_CAMEL_PROP,
        RESOURCE_ROOT_DOT_PROP,
        SERVER_CONFIG_RESOURCE_ROOT_PROP,
        RESOURCE_ROOT_ENV);
  }

  private static void logStartupAudit(StartupAuditReport report) {
    if (report.missingPaths().isEmpty()) {
      log.info(
          "[town-convenience] Startup table check OK: {}/{} tables resolved (source={}, roots={})",
          report.loadedPaths().size(),
          REQUIRED_TABLES.size(),
          report.source(),
          report.attemptedRoots());
      return;
    }
    log.warn(
        "[town-convenience] Startup table check (fail-closed): {}/{} tables missing "
            + "(source={}, roots={}); missing paths={}",
        report.missingPaths().size(),
        REQUIRED_TABLES.size(),
        report.source(),
        report.attemptedRoots(),
        report.missingPaths());
  }

  private static RootSelection selectRoots() {
    RootSelection explicit = selectExplicitRoot();
    if (explicit != null) {
      return explicit;
    }
    List<Path> fallbacks = new ArrayList<>(2);
    addNormalized(fallbacks, Path.of("Resource"));
    addNormalized(fallbacks, Path.of("resource-minimal"));
    return new RootSelection("cwd-fallback", List.copyOf(fallbacks));
  }

  private static RootSelection selectExplicitRoot() {
    RootSelection fromDir = fromProperty(RESOURCE_DIR_PROP);
    if (fromDir != null) {
      return fromDir;
    }
    RootSelection fromCamel = fromProperty(RESOURCE_ROOT_CAMEL_PROP);
    if (fromCamel != null) {
      return fromCamel;
    }
    RootSelection fromDot = fromProperty(RESOURCE_ROOT_DOT_PROP);
    if (fromDot != null) {
      return fromDot;
    }
    RootSelection fromServerConfig = fromProperty(SERVER_CONFIG_RESOURCE_ROOT_PROP);
    if (fromServerConfig != null) {
      return fromServerConfig;
    }
    Path installed = defaultResourceRoot;
    if (installed != null) {
      return fromPath("ServerConfig.resourceRoot", installed);
    }
    return fromRaw("env:" + RESOURCE_ROOT_ENV, System.getenv(RESOURCE_ROOT_ENV));
  }

  private static RootSelection fromProperty(String propName) {
    return fromRaw(propName, System.getProperty(propName));
  }

  private static RootSelection fromRaw(String source, String rawValue) {
    if (rawValue == null || rawValue.isBlank()) {
      return null;
    }
    try {
      return fromPath(source, Path.of(rawValue.trim()));
    } catch (InvalidPathException failure) {
      log.warn("[town-convenience] Invalid resource root from {}: {}", source, failure.getMessage());
      return new RootSelection(source, List.of());
    }
  }

  private static RootSelection fromPath(String source, Path path) {
    List<Path> roots = new ArrayList<>(1);
    addNormalized(roots, path);
    return new RootSelection(source, List.copyOf(roots));
  }

  private static void addNormalized(List<Path> roots, Path path) {
    if (path == null) {
      return;
    }
    Path normalized = path.toAbsolutePath().normalize();
    if (!roots.contains(normalized)) {
      roots.add(normalized);
    }
  }

  private static Path resolveInRoot(Path normalizedRoot, String fileName) {
    if (normalizedRoot == null || !Files.isDirectory(normalizedRoot)) {
      return null;
    }
    Path nested = normalizedRoot.resolve(SUB_PATH_PREFIX).resolve(fileName).normalize();
    if (isSafeRegularFile(normalizedRoot, nested)) {
      return nested;
    }
    Path direct = normalizedRoot.resolve(fileName).normalize();
    return isSafeRegularFile(normalizedRoot, direct) ? direct : null;
  }

  private static boolean isSafeRegularFile(Path normalizedRoot, Path candidate) {
    return candidate.startsWith(normalizedRoot)
        && !Files.isSymbolicLink(candidate)
        && Files.isRegularFile(candidate);
  }

  private static Path expectedPath(List<Path> roots, String fileName) {
    if (roots.isEmpty()) {
      return Path.of(SUB_PATH_PREFIX, fileName);
    }
    for (Path root : roots) {
      if (Files.isDirectory(root)) {
        return root.resolve(SUB_PATH_PREFIX).resolve(fileName);
      }
    }
    return roots.get(0).resolve(SUB_PATH_PREFIX).resolve(fileName);
  }
}
