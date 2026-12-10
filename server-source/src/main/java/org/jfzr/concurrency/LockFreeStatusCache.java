package org.jfzr.concurrency;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Lock-free bounded status snapshot cache with per-character eviction index and
 * ThreadLocal SHA-256 digest reuse.
 */
public final class LockFreeStatusCache<V> {
  private static final ThreadLocal<MessageDigest> SHA256_LOCAL =
      ThreadLocal.withInitial(() -> {
        try {
          return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException ex) {
          throw new IllegalStateException("SHA-256 unavailable", ex);
        }
      });

  private final int maxEntries;
  private final ConcurrentHashMap<String, V> entries = new ConcurrentHashMap<>();
  private final ConcurrentHashMap<Long, Set<String>> characterKeys = new ConcurrentHashMap<>();

  public LockFreeStatusCache(int maxEntries) {
    this.maxEntries = Math.max(64, maxEntries);
  }

  public V get(String cacheKey) {
    return cacheKey == null ? null : entries.get(cacheKey);
  }

  public void put(long characterId, String cacheKey, V value) {
    Objects.requireNonNull(cacheKey, "cacheKey");
    Objects.requireNonNull(value, "value");
    if (entries.size() >= maxEntries) {
      pruneBatch();
    }
    entries.put(cacheKey, value);
    if (characterId > 0L) {
      characterKeys
          .computeIfAbsent(characterId, ignored -> ConcurrentHashMap.newKeySet())
          .add(cacheKey);
    }
  }

  public int evictCharacter(long characterId) {
    if (characterId <= 0L) {
      return 0;
    }
    Set<String> keys = characterKeys.remove(characterId);
    if (keys == null || keys.isEmpty()) {
      return 0;
    }
    int removed = 0;
    for (String key : keys) {
      if (entries.remove(key) != null) {
        removed++;
      }
    }
    keys.clear();
    return removed;
  }

  public void clear() {
    entries.clear();
    characterKeys.clear();
  }

  public int size() {
    return entries.size();
  }

  public int trackedCharacters() {
    return characterKeys.size();
  }

  private void pruneBatch() {
    int targetRemove = Math.max(16, maxEntries / 8);
    int removed = 0;
    Iterator<String> it = entries.keySet().iterator();
    while (it.hasNext() && removed < targetRemove) {
      it.next();
      it.remove();
      removed++;
    }
  }

  public static String sha256Hex(String payload) {
    MessageDigest digest = SHA256_LOCAL.get();
    digest.reset();
    byte[] raw = digest.digest(payload.getBytes(StandardCharsets.UTF_8));
    return HexFormat.of().formatHex(raw);
  }
}
