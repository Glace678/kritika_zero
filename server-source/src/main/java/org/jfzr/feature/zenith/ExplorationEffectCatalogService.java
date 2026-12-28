/* 【模块职责】扫描副本与特效资源目录，建立开放探索边界入口索引与缺失特效安全降级表。
 * 【上游入口与下游输出】只读扫描 Resource/Common/Database/Stage 与 Resource/AppleMain/Effect，输出不可变目录。
 * 【线程模型与不变量】加载后完全不可变、线程安全；绝不修改或删除原版资源文件。
 * 【安全修改指南（供人类与轻量 AI 阅读）】仅提供合法探索区域与特效回退元数据，禁止绕过服务端边界校验。
 */

package org.jfzr.feature.zenith;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.Charset;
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

  private static Charset stageEncoding(byte[] raw) {
    if (raw.length < Integer.BYTES) {
      return StandardCharsets.ISO_8859_1;
    }
    // Check four-byte markers before their shared UTF-16 BOM or unmarked leading '<'.
    int first = ByteBuffer.wrap(raw).getInt();
    if (first == 0xfffe0000 || first == 0x3c000000) {
      return Charset.forName("UTF-32LE");
    }
    if (first == 0x0000feff || first == 0x0000003c) {
      return Charset.forName("UTF-32BE");
    }
    return switch (first >>> 16) {
      case 0xfffe, 0xfeff -> StandardCharsets.UTF_16;
      case 0x3c00 -> StandardCharsets.UTF_16LE;
      case 0x003c -> StandardCharsets.UTF_16BE;
      default -> StandardCharsets.ISO_8859_1; // ASCII effect paths in legacy one-byte text.
    };
  }

  // A valid effect reference contains an ASCII suffix. Probe only the physical ASCII byte
  // positions; a false positive merely invokes the unchanged text parser.
  private static boolean hasEffectSuffix(byte[] raw, Charset encoding) {
    int width = 1;
    int offset = 0;
    switch (encoding.name()) {
      case "UTF-16LE" -> width = 2;
      case "UTF-16BE" -> {
        width = 2;
        offset = 1;
      }
      case "UTF-16" -> {
        width = 2;
        offset = raw[0] == (byte) 0xff ? 0 : 1;
      }
      case "UTF-32LE" -> width = 4;
      case "UTF-32BE" -> {
        width = 4;
        offset = 3;
      }
      default -> { /* one byte, unchanged legacy interpretation */ }
    }
    String suffix = ".effectinfo";
    int limit = raw.length - (suffix.length() - 1) * width;
    for (int index = offset; index < limit; index += width) {
      if (raw[index] != '.') {
        continue;
      }
      int match = 1;
      while (match < suffix.length() && (raw[index + match * width] | 32) == suffix.charAt(match)) {
        match++;
      }
      if (match == suffix.length()) {
        return true;
      }
    }
    return false;
  }

  private static boolean pathChar(char letter) {
    return letter >= 'a' && letter <= 'z' || letter >= 'A' && letter <= 'Z'
        || letter >= '0' && letter <= '9' || "_./\\-".indexOf(letter) >= 0;
  }

  private static int nextEffectDot(String text, int from) {
    for (int dot = text.indexOf('.', from); dot >= 0; dot = text.indexOf('.', dot + 1)) {
      if (text.regionMatches(true, dot, SUFFIX, 0, SUFFIX.length())) {
        return dot;
      }
    }
    return -1;
  }

  private static void addMissingBindings(Path stage, Set<String> existing, Map<String, String> fallback,
      List<FallbackBinding> bindings) throws IOException {
    byte[] raw = Files.readAllBytes(stage);
    Charset encoding = stageEncoding(raw);
    if (!hasEffectSuffix(raw, encoding)) {
      return;
    }
    String content = new String(raw, encoding);
    Matcher match = EFFECT_REF.matcher(content);
    for (int dot = nextEffectDot(content, 0); dot >= 0; dot = nextEffectDot(content, dot + 1)) {
      int start = dot;
      while (start > 0 && pathChar(content.charAt(start - 1))) {
        start--;
      }
      // Keep the original greedy path grammar, but try it only at an actual path prefix.
      if (start < dot && match.region(start, content.length()).lookingAt()) {
        remember(stage, match.group(1), existing, fallback, bindings);
        dot = match.end() - 1;
      }
    }
  }

  private static void remember(Path stage, String reference, Set<String> existing,
      Map<String, String> fallback, List<FallbackBinding> bindings) {
    String path = reference.replace('\\', '/');
    String name = path.substring(path.lastIndexOf('/') + 1).toLowerCase(Locale.ROOT);
    if (!existing.contains(name) && fallback.putIfAbsent(path, FALLBACK_EFFECT) == null) {
      bindings.add(new FallbackBinding(stage.getFileName().toString(), path, FALLBACK_EFFECT));
    }
  }

  public CatalogSummary summary() {
    return summary;
  }

  public String resolveEffectOrFallback(String requestedRef) {
    return fallbackByRef.getOrDefault(requestedRef.replace('\\', '/'), requestedRef);
  }
}
