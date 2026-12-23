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
    Set<String> existingEffects = new LinkedHashSet<>();
    Path effectRoot = resourceRoot.resolve("AppleMain").resolve("Effect");
    if (Files.isDirectory(effectRoot)) {
      try (var walk = Files.walk(effectRoot, 6)) {
        walk.filter(Files::isRegularFile).forEach(p -> {
          String name = p.getFileName().toString().toLowerCase(Locale.ROOT);
          if (name.endsWith(".effectinfo") || name.endsWith(".xml")) {
            existingEffects.add(name);
          }
        });
      }
    }
    List<FallbackBinding> bindings = new ArrayList<>();
    Map<String, String> fallbackMap = new LinkedHashMap<>();
    int scannedStages = 0;
    Path stageRoot = resourceRoot.resolve("Common").resolve("Database").resolve("Stage");
    if (Files.isDirectory(stageRoot)) {
      try (var walk = Files.walk(stageRoot, 3)) {
        List<Path> xmls =
            walk.filter(p -> Files.isRegularFile(p) && p.toString().endsWith(".xml")).toList();
        for (Path xml : xmls) {
          scannedStages++;
          String content = Files.readString(xml, StandardCharsets.ISO_8859_1);
          Matcher m = EFFECT_REF.matcher(content);
          while (m.find()) {
            String raw = m.group(1).replace('\\', '/');
            String base = raw.substring(raw.lastIndexOf('/') + 1).toLowerCase(Locale.ROOT);
            if (!existingEffects.contains(base) && !fallbackMap.containsKey(raw)) {
              fallbackMap.put(raw, FALLBACK_EFFECT);
              bindings.add(new FallbackBinding(xml.getFileName().toString(), raw, FALLBACK_EFFECT));
            }
          }
        }
      }
    }
    return new ExplorationEffectCatalogService(
        new CatalogSummary(
            scannedStages, existingEffects.size(), bindings.size(), List.copyOf(bindings)),
        fallbackMap);
  }

  public CatalogSummary summary() {
    return summary;
  }

  public String resolveEffectOrFallback(String requestedRef) {
    return fallbackByRef.getOrDefault(requestedRef, requestedRef);
  }
}
