/* 【模块职责】载入简体中文文本供游戏查询。
 * 【上游入口与下游输出】启动端装载 FontConfig_zh-Hans.txt，OpcodeHash 和 NpcXmlCatalog 查询。
 * 【线程模型与不变量】同一资源根仅解析一次，显式导入持有该根的不可变快照。
 * 【安全修改指南（供人类与轻量 AI 阅读）】测未知键、缺文件和并发查找，保留调用方约定回退。
 */

package org.jfzr.data;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class Locale {
  public static final List<String> SUPPORTED_LOCALES = List.of(
      "ko-KR", "zh-Hans", "zh-Hant", "en-EN", "ja-JP", "ru-RU", "th-TH", "pt-BR",
      "id-ID", "vi-VN", "es-ES", "fr-FR", "de-DE", "tr-TR", "pl-PL", "it-IT");

  private static final Map<String, String> CANONICAL_TAGS = canonicalTags();
  private static final Logger log = LoggerFactory.getLogger(Locale.class);
  private static final Map<String, Map<String, String>> MULTI = new ConcurrentHashMap<>();
  private static volatile Map<String, String> MAP = Map.of();
  private static Path loadedFile;
  private static Path activeDirectory;
  private static volatile String deferredRoot;

  private Locale() {}

  public static synchronized void preloadAsync(String root) {
    // Normal sessions use SQLite. Keep the translated map lazy until a real lookup needs it.
    Path file = dictionaryFile(root, "zh-Hans");
    selectDirectory(file);
    deferredRoot = file.equals(loadedFile) ? null : root;
  }

  private static void awaitLoaded() {
    if (deferredRoot != null) {
      loadDeferred();
    }
  }

  private static synchronized void loadDeferred() {
    if (deferredRoot != null) {
      load(deferredRoot);
    }
  }

  public static synchronized void load(String root) {
    selectDirectory(dictionaryFile(root, "zh-Hans"));
    if (loadEntries(root).isEmpty()) {
      loadedFile = null;
      MAP = Map.of();
      deferredRoot = null;
    }
  }

  /** Stable map for this particular source, even if another import selects a different root later. */
  public static synchronized Map<String, String> loadEntries(String root) {
    Path file = dictionaryFile(root, "zh-Hans");
    if (file.equals(loadedFile)) {
      selectDirectory(file);
      deferredRoot = null;
      return MAP;
    }
    if (!Files.isRegularFile(file)) {
      log.warn("Chinese localization dictionary missing: {}", file);
      return Map.of();
    }
    long started = System.currentTimeMillis();
    try {
      var entries = readDictionary(file);
      if (entries.isEmpty()) {
        log.warn("Chinese localization dictionary has no usable entries: {}", file);
        return entries;
      }
      publishChinese(file, entries);
      log.info("Loaded {} Chinese entries from {} in {} ms",
          entries.size(), file, System.currentTimeMillis() - started);
      return entries;
    } catch (IOException failure) {
      log.error("Cannot read Chinese localization dictionary {}", file, failure);
      return Map.of();
    }
  }

  private static Path dictionaryFile(String root, String tag) {
    return Path.of(root, "Common", "Database", "FontConfig_" + tag + ".txt").toAbsolutePath().normalize();
  }

  // Caller owns the loader lock. One selected directory must supply all active languages.
  private static boolean selectDirectory(Path file) {
    Path directory = file.getParent();
    if (directory.equals(activeDirectory)) {
      return false;
    }
    MULTI.clear();
    activeDirectory = directory;
    return true;
  }

  private static synchronized void publishChinese(Path file, Map<String, String> entries) {
    selectDirectory(file);
    loadedFile = file;
    MAP = entries;
    deferredRoot = null;
  }

  private static Map<String, String> readDictionary(Path file) throws IOException {
    // The full original dictionaries retain their normal capacity; a tiny authored pack does not reserve it.
    long bytes = Files.size(file);
    int capacity = (int) Math.min(400_000, Math.max(16, bytes / 64));
    int buffer = (int) Math.min(1048576, Math.max(8192, bytes));
    var parsed = new HashMap<String, String>(capacity);
    // Intern equal text within this dictionary only. The temporary value index dies after parsing;
    // no global String pool, and neither keys nor translated characters change.
    var sharedText = new HashMap<String, String>(Math.max(16, capacity / 2));
    try (var reader = new BufferedReader(
        new InputStreamReader(Files.newInputStream(file), StandardCharsets.UTF_8), buffer)) {
      String line;
      while ((line = reader.readLine()) != null) {
        appendTranslation(line, parsed, sharedText);
      }
    }
    return Collections.unmodifiableMap(parsed);
  }

  private static boolean appendTranslation(String line, Map<String, String> parsed,
      Map<String, String> sharedText) {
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
    String existing = sharedText.putIfAbsent(translation, translation);
    parsed.put(key, existing == null ? translation : existing);
    return true;
  }

  public static String zh(String key) {
    if (key == null || key.isEmpty()) {
      return null;
    }
    awaitLoaded();
    return MAP.get(key);
  }

  public static String zhOr(String key, String fallback) {
    String translation = zh(key);
    return translation != null ? translation : fallback;
  }

  public static Map<String, String> entries() {
    awaitLoaded();
    return MAP;
  }

  public static int size() {
    awaitLoaded();
    return MAP.size();
  }

  public static boolean isLoaded() {
    awaitLoaded();
    return !MAP.isEmpty();
  }

  public static String normalizeTag(String localeTag) {
    if (localeTag == null || localeTag.isBlank()) {
      return "zh-Hans";
    }
    String lower = localeTag.trim().toLowerCase(java.util.Locale.ROOT);
    String supported = CANONICAL_TAGS.get(lower);
    if (supported == null) {
      throw new IllegalArgumentException("Unsupported locale tag: " + localeTag);
    }
    return supported;
  }

  private static Map<String, String> canonicalTags() {
    var tags = new HashMap<String, String>();
    for (String supported : SUPPORTED_LOCALES) {
      tags.put(supported.toLowerCase(java.util.Locale.ROOT), supported);
    }
    return Map.copyOf(tags);
  }

  public static synchronized int reloadLocale(String resourceRoot, String localeTag) {
    String tag = normalizeTag(localeTag);
    Path file = dictionaryFile(resourceRoot, tag);
    if (!Files.isRegularFile(file)) {
      throw new IllegalArgumentException("Locale file missing: " + file);
    }
    Map<String, String> immutable;
    try {
      immutable = readDictionary(file);
    } catch (IOException failure) {
      throw new IllegalStateException("Failed to reload locale " + tag, failure);
    }
    if ("zh-Hans".equals(tag)) {
      publishChinese(file, immutable);
    } else {
      if (selectDirectory(file)) {
        deferredRoot = resourceRoot;
      }
      MULTI.put(tag, immutable);
    }
    return immutable.size();
  }

  public static String text(String localeTag, String key) {
    if (key == null || key.isEmpty()) {
      return null;
    }
    String tag = normalizeTag(localeTag);
    Map<String, String> map = MULTI.get(tag);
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
