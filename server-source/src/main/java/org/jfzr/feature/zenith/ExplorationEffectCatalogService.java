/* 【模块职责】扫描副本与特效资源目录，建立开放探索边界入口索引与缺失特效安全降级表。
 * 【上游入口与下游输出】只读扫描 Resource/Common/Database/Stage 与 Resource/AppleMain/Effect，输出不可变目录。
 * 【线程模型与不变量】加载后完全不可变、线程安全；绝不修改或删除原版资源文件。
 * 【安全修改指南（供人类与轻量 AI 阅读）】仅提供合法探索区域与特效回退元数据，禁止绕过服务端边界校验。
 */

package org.jfzr.feature.zenith;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class ExplorationEffectCatalogService {
  private static final String SUFFIX = ".effectInfo";
  private static final Pattern EFFECT_REF =
      Pattern.compile("([A-Za-z0-9_./\\\\-]+\\.effectInfo)", Pattern.CASE_INSENSITIVE);
  private static final String FALLBACK_EFFECT = "Effect/Common/Zenith_SafeFallback_Aura.effectInfo";

  public record FallbackBinding(String stageFile, String missingRef, String fallbackEffect) {}

  public record CatalogSummary(
      int scannedStages, int indexedEffects, int missingRefs, List<FallbackBinding> bindings) {}

  private final CatalogSummary summary;
  private final Map<String, String> fallbackByRef;

  private ExplorationEffectCatalogService(CatalogSummary summary, Map<String, String> fallbackByRef) {
    this.summary = summary;
    this.fallbackByRef = Map.copyOf(fallbackByRef);
  }

  public static ExplorationEffectCatalogService scan(Path resourceRoot) throws IOException {
    Set<String> existing = indexedEffects(resourceRoot.resolve("AppleMain").resolve("Effect"));
    List<FallbackBinding> bindings = new ArrayList<>();
    Map<String, String> fallback = new LinkedHashMap<>();
    Path stageRoot = resourceRoot.resolve("Common").resolve("Database").resolve("Stage");
    if (!Files.isDirectory(stageRoot)) {
      return new ExplorationEffectCatalogService(new CatalogSummary(0, existing.size(), 0, List.of()), fallback);
    }
    List<Path> stages;
    try (var walk = Files.find(stageRoot, 3, (path, attrs) ->
        path.toString().endsWith(".xml") && regularEntry(path, attrs))) {
      stages = walk.toList();
    }
    for (Path stage : stages) {
      addMissingBindings(stage, existing, fallback, bindings);
    }
    var summary = new CatalogSummary(stages.size(), existing.size(), bindings.size(), List.copyOf(bindings));
    return new ExplorationEffectCatalogService(summary, fallback);
  }

  private static Set<String> indexedEffects(Path root) throws IOException {
    Set<String> names = new LinkedHashSet<>();
    if (!Files.isDirectory(root)) {
      return names;
    }
    try (var walk = Files.find(root, 6, ExplorationEffectCatalogService::regularEntry)) {
      walk.map(path -> path.getFileName().toString().toLowerCase(Locale.ROOT))
          .filter(name -> name.endsWith(".effectinfo") || name.endsWith(".xml"))
          .forEach(names::add);
    }
    return names;
  }

  // The walker has already read ordinary file attributes. Links retain the previous
  // isRegularFile semantics; traversal still never follows directory links.
  private static boolean regularEntry(Path path, BasicFileAttributes attrs) {
    return attrs.isRegularFile() || (attrs.isSymbolicLink() && Files.isRegularFile(path));
  }

  private static boolean mentionsEffect(String source) {
    // This literal is necessary in every effect path. Real stage XML often contains none.
    for (int dot = source.indexOf('.'); dot >= 0; dot = source.indexOf('.', dot + 1)) {
      if (source.regionMatches(true, dot, SUFFIX, 0, SUFFIX.length())) {
        return true;
      }
    }
    return false;
  }

  private static void addMissingBindings(Path stage, Set<String> existing, Map<String, String> fallback,
      List<FallbackBinding> bindings) throws IOException {
    String content = Files.readString(stage, StandardCharsets.ISO_8859_1);
    if (!mentionsEffect(content)) {
      return;
    }
    Matcher match = EFFECT_REF.matcher(content);
    while (match.find()) {
      String path = match.group(1).replace('\\', '/');
      String name = path.substring(path.lastIndexOf('/') + 1).toLowerCase(Locale.ROOT);
      if (!existing.contains(name) && fallback.putIfAbsent(path, FALLBACK_EFFECT) == null) {
        bindings.add(new FallbackBinding(stage.getFileName().toString(), path, FALLBACK_EFFECT));
      }
    }
  }

  public CatalogSummary summary() {
    return summary;
  }

  public String resolveEffectOrFallback(String requestedRef) {
    return fallbackByRef.getOrDefault(requestedRef, requestedRef);
  }
}
