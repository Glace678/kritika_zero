// 【模块职责】提供 L071 团本区域白名单零冲突防线胶囊，阻断 0x685A 与建团入口的异大小写及伪造区域名绕过。
// 【上游入口与下游输出】供 RaidInstanceService.handleCreateRaidOpcode 与 createRaidWithPolicy 接线调用，输出规范区域主键或 null。
// 【线程模型与不变量】无共享可变状态、纯静态线程安全；默认严格大小写精确匹配，空值、空白、超长或非法字符一律 fail-closed 拒绝。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整权威区域目录后运行 python3 server-source/build.py 与 org.jfzr.redteam.fuzz.L071_RaidRegionBypassTest。

package org.jfzr.redteam.guards;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.jfzr.feature.SoloRaidDirector;

/**
 * L071 防线胶囊：强制校验客户端上报的团本 regionId 属于服务端权威团本白名单。
 */
public final class L071_RaidRegionWhitelistGuard {
  public static final int MAX_REGION_ID_LENGTH = 32;

  public static final Set<String> CANONICAL_REGIONS =
      Collections.unmodifiableSet(
          new LinkedHashSet<>(
              List.of("RgRd01", "RgRd02", "RgRd03", "RgRd04", "RgRd05", "RgRd06", "RgRd07")));

  private static final String RAID_INFO_REL_PATH = "Common/Database/RaidInfo_CN.xml";

  private L071_RaidRegionWhitelistGuard() {}

  /**
   * 严格模式校验客户端区域名：仅接受权威白名单（RgRd01..RgRd07 与已加载 XML 目录）中的精确大小写主键。
   * 对空值、空白、超长、含非法字符、异大小写及未知后缀一律返回 null（fail-closed）。
   */
  public static String resolveCanonicalRegion(String rawRegionId) {
    return resolveCanonicalRegion(rawRegionId, detectDefaultResourceRoot(), true);
  }

  /**
   * 严格模式校验客户端区域名，并显式指定用于加载 SoloRaidDirector XML 目录的资源根目录。
   */
  public static String resolveCanonicalRegion(String rawRegionId, Path resourceRoot) {
    return resolveCanonicalRegion(rawRegionId, resourceRoot, true);
  }

  /**
   * 校验并解析客户端区域名。
   * strictCase=true 时拒绝任何大小写差异，防止伪造主键分裂 raid_weekly_lockout 周锁表；
   * strictCase=false 时仅将合法语法的异大小写键归一到权威规范主键。
   */
  public static String resolveCanonicalRegion(
      String rawRegionId, Path resourceRoot, boolean strictCase) {
    if (!isValidRegionSyntax(rawRegionId)) {
      return null;
    }
    Set<String> allowed = allowedRegions(resourceRoot);
    if (allowed.contains(rawRegionId)) {
      return rawRegionId;
    }
    if (strictCase) {
      return null;
    }
    String folded = rawRegionId.toLowerCase(Locale.ROOT);
    for (String canonical : allowed) {
      if (canonical.toLowerCase(Locale.ROOT).equals(folded)) {
        return canonical;
      }
    }
    return null;
  }

  /** 判断 rawRegionId 是否通过默认严格模式白名单校验。 */
  public static boolean isAllowedRegion(String rawRegionId) {
    return resolveCanonicalRegion(rawRegionId) != null;
  }

  /** 判断 rawRegionId 在指定资源根目录的 XML 目录扩展下是否通过严格模式白名单校验。 */
  public static boolean isAllowedRegion(String rawRegionId, Path resourceRoot) {
    return resolveCanonicalRegion(rawRegionId, resourceRoot, true) != null;
  }

  /** 返回当前生效的权威团本区域白名单（内置 RgRd01..RgRd07 与合法 XML 目录键的并集）。 */
  public static Set<String> allowedRegions(Path resourceRoot) {
    if (resourceRoot == null) {
      return CANONICAL_REGIONS;
    }
    Path normalized = resourceRoot.toAbsolutePath().normalize();
    if (!Files.isRegularFile(normalized.resolve(RAID_INFO_REL_PATH))) {
      return CANONICAL_REGIONS;
    }
    Map<String, SoloRaidDirector.RegionMetadata> xmlCatalog =
        SoloRaidDirector.regionCatalog(normalized);
    if (xmlCatalog.isEmpty()) {
      return CANONICAL_REGIONS;
    }
    Set<String> merged = new LinkedHashSet<>(CANONICAL_REGIONS);
    for (String key : xmlCatalog.keySet()) {
      if (isValidRegionSyntax(key)) {
        merged.add(key);
      }
    }
    return Collections.unmodifiableSet(merged);
  }

  private static boolean isValidRegionSyntax(String rawRegionId) {
    if (rawRegionId == null || rawRegionId.isEmpty() || rawRegionId.length() > MAX_REGION_ID_LENGTH) {
      return false;
    }
    for (int i = 0; i < rawRegionId.length(); i++) {
      char c = rawRegionId.charAt(i);
      boolean ok =
          (c >= 'A' && c <= 'Z')
              || (c >= 'a' && c <= 'z')
              || (c >= '0' && c <= '9')
              || c == '_';
      if (!ok) {
        return false;
      }
    }
    return true;
  }

  private static Path detectDefaultResourceRoot() {
    List<Path> candidates = new ArrayList<>();
    String envRoot = System.getenv("JFZR_RESOURCE_ROOT");
    if (envRoot == null || envRoot.isBlank()) {
      envRoot = System.getProperty("JFZR_RESOURCE_ROOT", System.getProperty("jfzr.resource.root", ""));
    }
    if (envRoot != null && !envRoot.isBlank()) {
      candidates.add(Path.of(envRoot.trim()));
    }
    Path cwd = Path.of("").toAbsolutePath().normalize();
    candidates.add(cwd.resolve("resource-minimal"));
    candidates.add(cwd.resolve("Resource"));
    Path parent = cwd.getParent();
    if (parent != null) {
      candidates.add(parent.resolve("resource-minimal"));
      candidates.add(parent.resolve("Resource"));
    }
    for (Path candidate : candidates) {
      Path normalized = candidate.toAbsolutePath().normalize();
      if (Files.isRegularFile(normalized.resolve(RAID_INFO_REL_PATH))) {
        return normalized;
      }
    }
    return null;
  }
}
