package org.jfzr.concurrency;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Lock-free bounded status snapshot cache with atomic per-character eviction index and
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

  private record Entry<V>(long characterId, V value) {}

  private final int maxEntries;
  private final ConcurrentHashMap<String, Entry<V>> entries = new ConcurrentHashMap<>();
  private final ConcurrentHashMap<Long, Set<String>> characterKeys = new ConcurrentHashMap<>();

  public LockFreeStatusCache(int maxEntries) {
    this.maxEntries = Math.max(64, maxEntries);
  }

  public V get(String cacheKey) {
    if (cacheKey == null) {
      return null;
    }
    Entry<V> entry = entries.get(cacheKey);
    return entry == null ? null : entry.value();
  }

  public void put(long characterId, String cacheKey, V value) {
    Objects.requireNonNull(cacheKey, "cacheKey");
    Objects.requireNonNull(value, "value");
    if (entries.size() >= maxEntries) {
      pruneBatch();
    }
    if (characterId > 0L) {
      // Atomic compute on characterKeys prevents put() vs evictCharacter() orphan races.
      characterKeys.compute(
          characterId,
          (id, set) -> {
            Set<String> target = set != null ? set : ConcurrentHashMap.newKeySet();
            entries.put(cacheKey, new Entry<>(characterId, value));
            target.add(cacheKey);
            return target;
          });
    } else {
      entries.put(cacheKey, new Entry<>(0L, value));
    }
  }

  public int evictCharacter(long characterId) {
    if (characterId <= 0L) {
      return 0;
    }
    int[] removed = new int[1];
    characterKeys.computeIfPresent(
        characterId,
        (id, keys) -> {
          for (String key : keys) {
            if (entries.remove(key) != null) {
              removed[0]++;
            }
          }
          keys.clear();
          return null;
        });
    return removed[0];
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
    Iterator<Map.Entry<String, Entry<V>>> it = entries.entrySet().iterator();
    while (it.hasNext() && removed < targetRemove) {
      Map.Entry<String, Entry<V>> current = it.next();
      String key = current.getKey();
      long charId = current.getValue().characterId();
      if (entries.remove(key, current.getValue())) {
        removed++;
        if (charId > 0L) {
          characterKeys.computeIfPresent(
              charId,
              (id, keys) -> {
                keys.remove(key);
                return keys.isEmpty() ? null : keys;
              });
        }
      }
    }
  }

  public static String sha256Hex(String payload) {
    return sha256Hex(payload.getBytes(StandardCharsets.UTF_8));
  }

  public static String sha256Hex(byte[] rawBytes) {
    MessageDigest digest = SHA256_LOCAL.get();
    digest.reset();
    return HexFormat.of().formatHex(digest.digest(rawBytes));
  }
}
