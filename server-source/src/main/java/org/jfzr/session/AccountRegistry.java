package org.jfzr.session;

import java.util.Map;
import java.util.Map.Entry;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class AccountRegistry {
  private static final Logger log = LoggerFactory.getLogger(AccountRegistry.class);
  private static final Map<String, Long> recent = new ConcurrentHashMap<>();
  private static final long WINDOW_MS = 600000L;

  private AccountRegistry() {
  }

  public static void login(String var0) {
    if (var0 != null && !var0.isBlank()) {
      recent.put(var0, System.currentTimeMillis());
      log.info("[AccountRegistry] \u767b\u8bb0\u767b\u5f55\u8d26\u53f7 '{}'\uff08\u5f53\u524d {} \u4e2a\uff09", var0, recent.size());
    }
  }

  public static String currentAccount() {
    long var0 = System.currentTimeMillis();
    recent.entrySet().removeIf(var2 -> var0 - var2.getValue() > 600000L);
    return recent.entrySet().stream().max(Entry.comparingByValue()).map(Entry::getKey).orElse("");
  }

  public static void logout(String var0) {
    if (var0 != null) {
      recent.remove(var0);
    }
  }
}
