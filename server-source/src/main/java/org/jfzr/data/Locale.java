package org.jfzr.data;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Lock-free immutable snapshot publisher for localized zh-Hans dictionary entries.
 */
public final class Locale {
  private static final Logger log = LoggerFactory.getLogger(Locale.class);
  private static volatile Map<String, String> SNAPSHOT = Map.of();
  private static volatile boolean loaded;
  private static final AtomicReference<CountDownLatch> LOADING_LATCH = new AtomicReference<>();

  private Locale() {}

  public static void preloadAsync(String resourceRoot) {
    if (resourceRoot != null && !resourceRoot.isBlank()) {
      loadAsync(Path.of(resourceRoot));
    }
  }

  public static Thread loadAsync(Path resourceRoot) {
    CountDownLatch fresh = new CountDownLatch(1);
    if (!LOADING_LATCH.compareAndSet(null, fresh)) {
      Thread noop = new Thread(Locale::awaitLoaded, "jfzr-locale-waiter");
      noop.setDaemon(true);
      noop.start();
      return noop;
    }
    Thread loader =
        new Thread(
            () -> {
              try {
                if (!loaded && resourceRoot != null) {
                  loadFromFile(resourceRoot);
                }
              } finally {
                fresh.countDown();
              }
            },
            "jfzr-locale-loader");
    loader.setDaemon(true);
    loader.start();
    return loader;
  }

  private static void awaitLoaded() {
    CountDownLatch latch = LOADING_LATCH.get();
    if (latch != null && latch.getCount() > 0) {
      try {
        latch.await();
      } catch (InterruptedException ie) {
        Thread.currentThread().interrupt();
      }
    }
  }

  public static void load(String resourceRoot) {
    if (resourceRoot != null && !resourceRoot.isBlank()) {
      load(Path.of(resourceRoot));
    }
  }

  public static void load(Path resourceRoot) {
    if (LOADING_LATCH.get() != null) {
      awaitLoaded();
      if (loaded) return;
    }
    if (!loaded && resourceRoot != null) {
      loadFromFile(resourceRoot);
    }
  }

  private static void loadFromFile(Path resourceRoot) {
    Path file = resourceRoot.resolve("Common").resolve("Database").resolve("FontConfig_zh-Hans.txt");
    if (!Files.isRegularFile(file)) {
      loaded = true;
      log.warn("中文本地化文件不存在: {} —— 中文名将不可用", file.toAbsolutePath());
      return;
    }
    long started = System.currentTimeMillis();
    Map<String, String> local = new HashMap<>(524_288);
    try (BufferedReader reader =
        new BufferedReader(
            new InputStreamReader(Files.newInputStream(file), StandardCharsets.UTF_8), 1_048_576)) {
      String line;
      while ((line = reader.readLine()) != null) {
        if (line.length() >= 8 && line.startsWith("tr ")) {
          int q1 = line.indexOf('"');
          int q2 = line.indexOf('"', q1 + 1);
          if (q1 >= 0 && q2 >= 0) {
            int eq = line.indexOf('=', q2);
            if (eq >= 0) {
              int q3 = line.indexOf('"', eq);
              int q4 = line.lastIndexOf('"');
              if (q3 >= 0 && q4 > q3) {
                String key = line.substring(q1 + 1, q2);
                if (!key.isEmpty()) {
                  String val =
                      line.substring(q3 + 1, q4)
                          .replace("\\n", "\n")
                          .replace("\\\"", "\"")
                          .replace("\\\\", "\\");
                  local.put(key, val);
                }
              }
            }
          }
        }
      }
    } catch (Exception ex) {
      log.error("加载中文本地化失败: {}", ex.toString());
      return;
    }
    SNAPSHOT = Collections.unmodifiableMap(local);
    loaded = true;
    log.info(
        "中文本地化载入 {} 条 ← {} ({} ms)",
        local.size(),
        file.toAbsolutePath(),
        System.currentTimeMillis() - started);
  }

  public static String zh(String key) {
    awaitLoaded();
    return key != null && !key.isEmpty() ? SNAPSHOT.get(key) : null;
  }

  public static String zhOr(String key, String fallback) {
    String found = zh(key);
    return found != null ? found : fallback;
  }

  public static Map<String, String> entries() {
    awaitLoaded();
    return SNAPSHOT;
  }

  public static int size() {
    awaitLoaded();
    return SNAPSHOT.size();
  }

  public static boolean isLoaded() {
    awaitLoaded();
    return loaded && !SNAPSHOT.isEmpty();
  }

  public static void clear() {
    SNAPSHOT = Map.of();
    loaded = false;
    LOADING_LATCH.set(null);
  }
}
