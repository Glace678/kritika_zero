/*
 * 【模块职责】载入简体中文文本供游戏查询。
 * 【上游入口与下游输出】启动端装载 FontConfig_zh-Hans.txt，OpcodeHash 和 NpcXmlCatalog 查询。
 * 【线程模型与不变量】同步和后台加载协调，volatile MAP 发布不可变映射。
 * 【安全修改指南（供人类与轻量 AI 阅读）】测未知键、缺文件和并发查找，保留调用方约定回退。
 */
package org.jfzr.data;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class Locale {
  public static final List<String> SUPPORTED_LOCALES = List.of(
      "ko-KR", "zh-Hans", "zh-Hant", "en-EN", "ja-JP", "ru-RU", "th-TH", "pt-BR",
      "id-ID", "vi-VN", "es-ES", "fr-FR", "de-DE", "tr-TR", "pl-PL", "it-IT");

  private static final Logger log = LoggerFactory.getLogger(Locale.class);
  private static final AtomicReference<Map<String, Map<String, String>>> MULTI =
      new AtomicReference<>(Map.of());
  private static volatile Map<String, String> MAP = Map.of();
  private static volatile boolean loaded;
  private static volatile String deferredRoot;
  private static volatile java.util.concurrent.CountDownLatch loadingLatch;

  private Locale() {}

  public static synchronized void preloadAsync(String root) {
    if (loaded || loadingLatch != null) {
      return;
    }

    // Live sessions read localized, imported database columns. Defer the 292k-entry map until
    // explicitly queried (~45 MiB saved).
    deferredRoot = root;
  }

  private static void awaitLoaded() {
    String root = deferredRoot;
    if (!loaded && root != null) {
      load(root);
    }

    var latch = loadingLatch;
    if (latch == null) {
      return;
    }

    boolean interrupted = false;
    for (; ; ) {
      try {
        latch.await();
        break;
      } catch (InterruptedException ignored) {
        interrupted = true;
      }
    }
    if (interrupted) {
      Thread.currentThread().interrupt();
    }
  }

  public static void load(String root) {
    for (; ; ) {
      synchronized (Locale.class) {
        if (loaded) {
          return;
        }

        if (loadingLatch == null) {
          loadSync(root);
          deferredRoot = null;
          return;
        }
      }
      awaitLoaded();
    }
  }

  private static void loadSync(String resourceRoot) {
    if (loaded) {
      return;
    }
    Path localizedFile =
        Path.of(resourceRoot)
            .resolve("Common")
            .resolve("Database")
            .resolve("FontConfig_zh-Hans.txt");
    if (!Files.isRegularFile(localizedFile)) {
      log.warn(
          ("\u4e2d\u6587\u672c\u5730\u5316\u6587\u4ef6\u4e0d\u5b58\u5728: {} "
              + "\u2014\u2014 \u4e2d\u6587\u540d\u5c06\u4e0d\u53ef\u7528"),
          localizedFile.toAbsolutePath());
      return;
    }
    parseLocalizationText(localizedFile);
  }

  private static void parseLocalizationText(Path localizedFile) {
    long startedAt = System.currentTimeMillis();
    int currentEntries = 0;
    Map<String, String> parsed = new java.util.HashMap<>(400_000);

    String line;
    try (BufferedReader reader =
        new BufferedReader(
            new InputStreamReader(Files.newInputStream(localizedFile), StandardCharsets.UTF_8),
            1048576)) {
      while ((line = reader.readLine()) != null) {
        if (appendTranslation(line, parsed)) {
          currentEntries++;
        }
      }
    } catch (Exception readFailure) {
      log.error(
          "\u52a0\u8f7d\u4e2d\u6587\u672c\u5730\u5316\u5931\u8d25: {}", readFailure.toString());
      return;
    }

    MAP = Collections.unmodifiableMap(parsed);
    loaded = true;
    log.info(
        "\u4e2d\u6587\u672c\u5730\u5316\u8f7d\u5165 {} \u6761 \u2190 {} ({} ms)",
        new Object[] {
          currentEntries, localizedFile.toAbsolutePath(), System.currentTimeMillis() - startedAt
        });
  }

  private static boolean appendTranslation(String line, Map<String, String> parsed) {
    if (!(line.length() >= 8 && line.startsWith("tr "))) {
      return false;
    }
    int keyStart = line.indexOf(34);
    int keyEnd = line.indexOf(34, keyStart + 1);
    if (!(keyStart >= 0 && keyEnd >= 0)) {
      return false;
    }
    int equalsPosition = line.indexOf(61, keyEnd);
    if (equalsPosition < 0) {
      return false;
    }
    int valueStart = line.indexOf(34, equalsPosition);
    if (valueStart < 0) {
      return false;
    }
    int valueEnd = line.lastIndexOf(34);
    if (valueEnd <= valueStart) {
      return false;
    }
    String key = line.substring(keyStart + 1, keyEnd);
    String translation =
        line.substring(valueStart + 1, valueEnd)
            .replace("\\n", "\n")
            .replace("\\\"", "\"")
            .replace("\\\\", "\\");
    if (key.isEmpty()) {
      return false;
    }
    parsed.put(key, translation);
    return true;
  }

  public static String zh(String key) {
    awaitLoaded();
    return key != null && !key.isEmpty() ? MAP.get(key) : null;
  }

  public static String zhOr(String key, String fallback) {
    String translation = zh(key);
    return translation != null ? translation : fallback;
  }

  public static Map<String, String> entries() {
    awaitLoaded();
    return Collections.unmodifiableMap(MAP);
  }

  public static int size() {
    awaitLoaded();
    return MAP.size();
  }

  public static boolean isLoaded() {
    awaitLoaded();
    return loaded && !MAP.isEmpty();
  }

  public static String normalizeTag(String localeTag) {
    if (localeTag == null || localeTag.isBlank()) {
      return "zh-Hans";
    }
    String lower = localeTag.trim().toLowerCase(java.util.Locale.ROOT);
    for (String supported : SUPPORTED_LOCALES) {
      if (supported.toLowerCase(java.util.Locale.ROOT).equals(lower)) {
        return supported;
      }
    }
    throw new IllegalArgumentException("Unsupported locale tag: " + localeTag);
  }

  public static int reloadLocale(String resourceRoot, String localeTag) {
    String tag = normalizeTag(localeTag);
    Path file = Path.of(resourceRoot)
        .resolve("Common")
        .resolve("Database")
        .resolve("FontConfig_" + tag + ".txt");
    if (!Files.isRegularFile(file)) {
      throw new IllegalArgumentException("Locale file missing: " + file);
    }
    Map<String, String> parsed = new HashMap<>(480_000);
    try (BufferedReader reader = new BufferedReader(
        new InputStreamReader(Files.newInputStream(file), StandardCharsets.UTF_8), 1048576)) {
      String line;
      while ((line = reader.readLine()) != null) {
        appendTranslation(line, parsed);
      }
    } catch (Exception e) {
      throw new IllegalStateException("Failed to reload locale " + tag, e);
    }
    Map<String, String> immutable = Collections.unmodifiableMap(parsed);
    for (; ; ) {
      Map<String, Map<String, String>> prev = MULTI.get();
      Map<String, Map<String, String>> next = new HashMap<>(prev);
      next.put(tag, immutable);
      if (MULTI.compareAndSet(prev, Collections.unmodifiableMap(next))) {
        break;
      }
    }
    if ("zh-Hans".equals(tag)) {
      MAP = immutable;
      loaded = true;
    }
    return immutable.size();
  }

  public static String text(String localeTag, String key) {
    if (key == null || key.isEmpty()) {
      return null;
    }
    String tag = normalizeTag(localeTag);
    Map<String, String> map = MULTI.get().get(tag);
    if (map != null) {
      String hit = map.get(key);
      if (hit != null) {
        return hit;
      }
    }
    return zh(key);
  }

  public static String textOr(String localeTag, String key, String fallback) {
    String value = text(localeTag, key);
    return value != null ? value : fallback;
  }
}
