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
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Lock-free localized string table backed by an immutable volatile Map snapshot.
 */
public final class Locale {
  private static final Logger log = LoggerFactory.getLogger(Locale.class);
  private static volatile Map<String, String> MAP = Map.of();
  private static volatile boolean loaded;
  private static volatile CountDownLatch loadingLatch;
  private static volatile Thread loadingThread;

  private Locale() {}

  public static synchronized void preloadAsync(String root) {
    if (loaded || loadingLatch != null) {
      return;
    }
    CountDownLatch latch = new CountDownLatch(1);
    loadingLatch = latch;
    Thread worker =
        new Thread(
            () -> {
              try {
                loadSync(root);
              } finally {
                synchronized (Locale.class) {
                  loadingLatch = null;
                  loadingThread = null;
                  latch.countDown();
                }
              }
            },
            "jfzr-locale-loader");
    worker.setDaemon(true);
    loadingThread = worker;
    worker.start();
  }

  public static synchronized Thread loadAsync(Path resourceRoot) {
    if (resourceRoot != null) {
      preloadAsync(resourceRoot.toString());
    }
    Thread active = loadingThread;
    if (active != null) {
      return active;
    }
    Thread done = new Thread(() -> {}, "jfzr-locale-ready");
    done.setDaemon(true);
    done.start();
    return done;
  }

  private static void awaitLoaded() {
    CountDownLatch latch = loadingLatch;
    if (latch == null) {
      return;
    }
    boolean interrupted = false;
    while (true) {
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
    while (true) {
      synchronized (Locale.class) {
        if (loaded) {
          return;
        }
        if (loadingLatch == null) {
          loadSync(root);
          return;
        }
      }
      awaitLoaded();
    }
  }

  public static void load(Path root) {
    if (root != null) {
      load(root.toString());
    }
  }

  private static void loadSync(String rootDir) {
    if (loaded || rootDir == null || rootDir.isBlank()) {
      return;
    }
    Path file = Path.of(rootDir).resolve("Common").resolve("Database").resolve("FontConfig_zh-Hans.txt");
    if (!Files.isRegularFile(file)) {
      log.warn("中文本地化文件不存在: {} —— 中文名将不可用", file.toAbsolutePath());
      return;
    }
    long started = System.currentTimeMillis();
    int count = 0;
    Map<String, String> parsed = new HashMap<>(400_000);
    try (BufferedReader reader =
        new BufferedReader(new InputStreamReader(Files.newInputStream(file), StandardCharsets.UTF_8), 1048576)) {
      String line;
      while ((line = reader.readLine()) != null) {
        if (line.length() >= 8 && line.startsWith("tr ")) {
          int q1 = line.indexOf('"');
          int q2 = line.indexOf('"', q1 + 1);
          if (q1 >= 0 && q2 >= 0) {
            int eq = line.indexOf('=', q2);
            if (eq >= 0) {
              int q3 = line.indexOf('"', eq);
              if (q3 >= 0) {
                int q4 = line.lastIndexOf('"');
                if (q4 > q3) {
                  String key = line.substring(q1 + 1, q2);
                  String val =
                      line.substring(q3 + 1, q4)
                          .replace("\\n", "\n")
                          .replace("\\\"", "\"")
                          .replace("\\\\", "\\");
                  if (!key.isEmpty()) {
                    parsed.put(key, val);
                    count++;
                  }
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

    MAP = Collections.unmodifiableMap(parsed);
    loaded = true;
    log.info("中文本地化载入 {} 条 ← {} ({} ms)", count, file.toAbsolutePath(), System.currentTimeMillis() - started);
  }

  public static String zh(String key) {
    awaitLoaded();
    return key != null && !key.isEmpty() ? MAP.get(key) : null;
  }

  public static String zhOr(String key, String fallback) {
    String hit = zh(key);
    return hit != null ? hit : fallback;
  }

  public static Map<String, String> entries() {
    awaitLoaded();
    return Collections.unmodifiableMap(MAP);
  }

  public static boolean isLoaded() {
    awaitLoaded();
    return loaded;
  }

  public static int size() {
    awaitLoaded();
    return MAP.size();
  }
}
