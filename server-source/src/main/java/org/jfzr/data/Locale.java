package org.jfzr.data;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class Locale {
  private static final Logger log = LoggerFactory.getLogger(Locale.class);
  private static volatile Map<String, String> MAP = Map.of();
  private static volatile boolean loaded;
  private static volatile String deferredRoot;
  private static volatile java.util.concurrent.CountDownLatch loadingLatch;

  private Locale() {
  }

  public static synchronized void preloadAsync(String root) {
    if (loaded || loadingLatch != null) return;
    // Live sessions read localized, imported database columns. Only a locale user needs this table.
    if (Boolean.getBoolean("jfzr.p9.eco")) {
      deferredRoot = root;
      return;
    }
    var latch = new java.util.concurrent.CountDownLatch(1);
    loadingLatch = latch;
    Thread worker = new Thread(() -> {
      try { loadSync(root); }
      finally { synchronized (Locale.class) { loadingLatch = null; latch.countDown(); } }
    }, "jfzr-locale-loader");
    worker.setDaemon(true);
    worker.start();
  }

  private static void awaitLoaded() {
    String root = deferredRoot;
    if (!loaded && root != null) load(root);
    var latch = loadingLatch;
    if (latch == null) return;
    boolean interrupted = false;
    for (;;) {
      try { latch.await(); break; }
      catch (InterruptedException ignored) { interrupted = true; }
    }
    if (interrupted) Thread.currentThread().interrupt();
  }

  public static void load(String root) {
    for (;;) {
      synchronized (Locale.class) {
        if (loaded) return;
        if (loadingLatch == null) { loadSync(root); deferredRoot = null; return; }
      }
      awaitLoaded();
    }
  }

  private static void loadSync(String var0) {
    if (!loaded) {
      Path var1 = Path.of(var0).resolve("Common").resolve("Database").resolve("FontConfig_zh-Hans.txt");
      if (!Files.isRegularFile(var1)) {
        log.warn(
          "\u4e2d\u6587\u672c\u5730\u5316\u6587\u4ef6\u4e0d\u5b58\u5728: {} \u2014\u2014 \u4e2d\u6587\u540d\u5c06\u4e0d\u53ef\u7528", var1.toAbsolutePath()
        );
      } else {
        long var2 = System.currentTimeMillis();
        int var4 = 0;
        Map<String, String> parsed = new java.util.HashMap<>(400_000);

        String var6;
        try (BufferedReader var5 = new BufferedReader(new InputStreamReader(Files.newInputStream(var1), StandardCharsets.UTF_8), 1048576)) {
          while ((var6 = var5.readLine()) != null) {
            if (var6.length() >= 8 && var6.startsWith("tr ")) {
              int var7 = var6.indexOf(34);
              int var8 = var6.indexOf(34, var7 + 1);
              if (var7 >= 0 && var8 >= 0) {
                int var9 = var6.indexOf(61, var8);
                if (var9 >= 0) {
                  int var10 = var6.indexOf(34, var9);
                  if (var10 >= 0) {
                    int var11 = var6.lastIndexOf(34);
                    if (var11 > var10) {
                      String var12 = var6.substring(var7 + 1, var8);
                      String var13 = var6.substring(var10 + 1, var11).replace("\\n", "\n").replace("\\\"", "\"").replace("\\\\", "\\");
                      if (!var12.isEmpty()) {
                        parsed.put(var12, var13);
                        var4++;
                      }
                    }
                  }
                }
              }
            }
          }
        } catch (Exception var16) {
          log.error("\u52a0\u8f7d\u4e2d\u6587\u672c\u5730\u5316\u5931\u8d25: {}", var16.toString());
          return;
        }

        MAP = Collections.unmodifiableMap(parsed);
        loaded = true;
        log.info(
          "\u4e2d\u6587\u672c\u5730\u5316\u8f7d\u5165 {} \u6761 \u2190 {} ({} ms)",
          new Object[]{var4, var1.toAbsolutePath(), System.currentTimeMillis() - var2}
        );
      }
    }
  }

  public static String zh(String var0) {
    awaitLoaded();
    return var0 != null && !var0.isEmpty() ? MAP.get(var0) : null;
  }

  public static String zhOr(String var0, String var1) {
    String var2 = zh(var0);
    return var2 != null ? var2 : var1;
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
}
