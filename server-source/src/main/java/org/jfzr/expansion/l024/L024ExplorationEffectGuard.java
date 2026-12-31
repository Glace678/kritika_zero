/* 【模块职责】提供统一的零信任探索特效权威路径解析与角色解锁态鉴权守卫，强制校验规范路径、玩家白名单与 p14_exploration_unlock (unlocked = 1)。
 * 【上游入口与下游输出】持有不可变 ScanCatalog 与按角色隔离的解锁态快照缓存，供 ZenithPillarHub 目录解析与 L024ExplorationBuffGate_PR1064 统一鉴权。
 * 【线程模型与不变量】目录索引完全不可变；角色解锁缓存通过 ConcurrentHashMap.compute 原子替换不可变集合，零丢更新、零空指针且绝不泄露宿主机绝对路径。
 * 【安全修改指南（供人类与轻量 AI 阅读）】仅做只读鉴权与解析，不写库不改原版常量，修改后运行 L024ExplorationCatalogGuardTest 与 L024ExplorationBuffGuardTest。
 */

package org.jfzr.expansion.l024;

import java.io.IOException;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.jfzr.feature.zenith.ExplorationEffectCatalogService;

public final class L024ExplorationEffectGuard {
  public enum DecisionCode {
    ALLOWED_WHITELIST,
    ALLOWED_SAFE_FALLBACK,
    DENIED_INVALID_INPUT,
    DENIED_PATH_TRAVERSAL,
    DENIED_NON_PLAYER_EFFECT,
    DENIED_NOT_IN_WHITELIST,
    DENIED_NOT_UNLOCKED,
    DENIED_UNLOCK_QUERY_ERROR
  }

  public record GuardDecision(
      boolean allowed,
      DecisionCode code,
      String resolvedEffect,
      String entryKey,
      String reason) {
    public String safeEffectOrFallback() {
      if (!allowed) {
        throw new IllegalStateException("Cannot resolve effect for denied decision: " + code);
      }
      if (resolvedEffect != null && !resolvedEffect.isBlank()) {
        return resolvedEffect;
      }
      return L024EffectPathPolicy.FALLBACK_EFFECT;
    }

    public Optional<String> authorizedEffect() {
      if (allowed && resolvedEffect != null && !resolvedEffect.isBlank()) {
        return Optional.of(resolvedEffect);
      }
      return Optional.empty();
    }
  }

  private static final String SQL_HAS_UNLOCK_TABLE =
      "SELECT 1 FROM sqlite_master WHERE type='table' AND name='p14_exploration_unlock'";
  private static final String SQL_IS_UNLOCKED =
      "SELECT unlocked FROM p14_exploration_unlock WHERE character_id = ? AND entry_key = ?";
  private static final String SQL_LIST_UNLOCKED =
      "SELECT entry_key FROM p14_exploration_unlock"
          + " WHERE character_id = ? AND unlocked = 1 ORDER BY entry_key ASC";

  private final L024SafeExplorationCatalogScanner.ScanCatalog catalog;
  private final ConcurrentHashMap<Long, Set<String>> unlockedByCharacter =
      new ConcurrentHashMap<>();

  public L024ExplorationEffectGuard() {
    this(L024SafeExplorationCatalogScanner.ScanCatalog.empty());
  }

  private L024ExplorationEffectGuard(L024SafeExplorationCatalogScanner.ScanCatalog catalog) {
    this.catalog = Objects.requireNonNull(catalog, "catalog must not be null");
  }

  public static L024ExplorationEffectGuard createUnlockCacheOnly() {
    return new L024ExplorationEffectGuard();
  }

  public static L024ExplorationEffectGuard scanAndCreate(Path resourceRoot) throws IOException {
    return new L024ExplorationEffectGuard(L024SafeExplorationCatalogScanner.scan(resourceRoot));
  }

  public static L024ExplorationEffectGuard fromCatalog(
      L024SafeExplorationCatalogScanner.ScanCatalog catalog) {
    return new L024ExplorationEffectGuard(catalog);
  }

  public L024SafeExplorationCatalogScanner.ScanCatalog catalog() {
    return catalog;
  }

  public boolean isUnlocked(long characterId, String entryKey) {
    if (characterId <= 0L || entryKey == null || entryKey.isBlank()) {
      return false;
    }
    Set<String> entries = unlockedByCharacter.get(characterId);
    return entries != null && entries.contains(entryKey.strip());
  }

  public void grantUnlock(long characterId, String entryKey) {
    if (characterId <= 0L || !isSafeEntryKey(entryKey)) {
      throw new IllegalArgumentException("characterId must be > 0 and entryKey non-blank");
    }
    String normalized = entryKey.strip();
    unlockedByCharacter.compute(characterId, (ignored, current) -> {
      if (current == null || current.isEmpty()) {
        return Set.of(normalized);
      }
      if (current.contains(normalized)) {
        return current;
      }
      Set<String> updated = new LinkedHashSet<>(current);
      updated.add(normalized);
      return Set.copyOf(updated);
    });
  }

  public void revokeUnlock(long characterId, String entryKey) {
    if (characterId <= 0L || entryKey == null || entryKey.isBlank()) {
      return;
    }
    String normalized = entryKey.strip();
    unlockedByCharacter.computeIfPresent(characterId, (ignored, current) -> {
      if (!current.contains(normalized)) {
        return current;
      }
      if (current.size() == 1) {
        return null;
      }
      Set<String> updated = new LinkedHashSet<>(current);
      updated.remove(normalized);
      return Set.copyOf(updated);
    });
  }

  public void clearCharacter(long characterId) {
    if (characterId > 0L) {
      unlockedByCharacter.compute(characterId, (ignored, current) -> null);
    }
  }

  public int syncFromCatalog(
      Connection conn, long characterId, ExplorationEffectCatalogService catalogService)
      throws SQLException {
    if (conn == null || catalogService == null || characterId <= 0L) {
      throw new IllegalArgumentException("conn, catalog, and positive characterId required");
    }
    return syncFromDatabase(conn, characterId);
  }

  /**
   * Loads an authoritative read-only snapshot of rows with {@code unlocked = 1} from SQLite and
   * atomically replaces the character's cached unlock set on the per-key bucket lock.
   */
  public int syncFromDatabase(Connection conn, long characterId) throws SQLException {
    if (conn == null || characterId <= 0L) {
      throw new IllegalArgumentException("conn and positive characterId required");
    }
    Set<String> snapshot = loadUnlockedEntries(conn, characterId);
    unlockedByCharacter.compute(
        characterId, (ignored, current) -> snapshot.isEmpty() ? null : snapshot);
    return snapshot.size();
  }

  public GuardDecision resolveForCharacter(
      Connection readOnlyConn, long characterId, String requestedRef) {
    String fallbackKey = (requestedRef == null || requestedRef.isBlank())
        ? L024EffectPathPolicy.FALLBACK_EFFECT
        : requestedRef.strip();
    return resolveForCharacter(readOnlyConn, characterId, fallbackKey, requestedRef);
  }

  public GuardDecision resolveForCharacter(
      Connection readOnlyConn, long characterId, String entryKey, String requestedRef) {
    if (readOnlyConn == null || characterId <= 0 || !isSafeEntryKey(entryKey)) {
      return deny(
          DecisionCode.DENIED_INVALID_INPUT, "", "Invalid character, connection, or entry key");
    }
    String normalizedKey = entryKey.strip();
    if (requestedRef == null || requestedRef.isBlank()) {
      return verifyUnlockAndAllow(
          readOnlyConn, characterId, normalizedKey,
          DecisionCode.ALLOWED_SAFE_FALLBACK, L024EffectPathPolicy.FALLBACK_EFFECT,
          "Blank reference safely resolved to fallback effect");
    }
    return evaluateNonBlankRef(readOnlyConn, characterId, normalizedKey, requestedRef);
  }

  private GuardDecision evaluateNonBlankRef(
      Connection readOnlyConn, long characterId, String normalizedKey, String requestedRef) {
    L024EffectPathPolicy.SanitizeResult sanitized = L024EffectPathPolicy.sanitizeRef(requestedRef);
    if (!sanitized.valid()) {
      return deny(
          DecisionCode.DENIED_PATH_TRAVERSAL, normalizedKey,
          "Rejected unsafe effect path: " + sanitized.rejectionCode());
    }
    String normalizedPath = sanitized.normalizedPath();
    if (!L024EffectPathPolicy.isPlayerAllowedEffect(normalizedPath)) {
      return deny(
          DecisionCode.DENIED_NON_PLAYER_EFFECT, normalizedKey,
          "Rejected non-player or boss effect identifier");
    }
    String canonicalPath = resolveCanonicalWhitelistedPath(sanitized);
    if (canonicalPath != null) {
      return verifyUnlockAndAllow(
          readOnlyConn, characterId, normalizedKey,
          DecisionCode.ALLOWED_WHITELIST, canonicalPath,
          "Whitelisted player exploration effect");
    }
    if (isSanitizedFallbackRef(normalizedPath)) {
      return verifyUnlockAndAllow(
          readOnlyConn, characterId, normalizedKey,
          DecisionCode.ALLOWED_SAFE_FALLBACK, L024EffectPathPolicy.FALLBACK_EFFECT,
          "Missing catalog reference safely mapped to fallback effect");
    }
    return deny(
        DecisionCode.DENIED_NOT_IN_WHITELIST, normalizedKey,
        "Effect identifier is not in the scanned player whitelist");
  }

  private String resolveCanonicalWhitelistedPath(L024EffectPathPolicy.SanitizeResult sanitized) {
    String lowerPath = sanitized.normalizedPath().toLowerCase(Locale.ROOT);
    return catalog.canonicalEffectByLowerPath().get(lowerPath);
  }

  private boolean isSanitizedFallbackRef(String normalizedPath) {
    if (L024EffectPathPolicy.isFallbackEffect(normalizedPath)) {
      return true;
    }
    return catalog.fallbackByLowerRef().containsKey(normalizedPath.toLowerCase(Locale.ROOT));
  }

  private GuardDecision verifyUnlockAndAllow(
      Connection readOnlyConn, long characterId, String normalizedKey,
      DecisionCode allowCode, String resolvedEffect, String allowReason) {
    try {
      if (!isCharacterUnlocked(readOnlyConn, characterId, normalizedKey)) {
        return deny(
            DecisionCode.DENIED_NOT_UNLOCKED, normalizedKey,
            "Character has not unlocked exploration entry");
      }
      return new GuardDecision(true, allowCode, resolvedEffect, normalizedKey, allowReason);
    } catch (SQLException e) {
      return deny(
          DecisionCode.DENIED_UNLOCK_QUERY_ERROR, normalizedKey,
          "Read-only unlock verification failed");
    }
  }

  private static Set<String> loadUnlockedEntries(Connection conn, long characterId)
      throws SQLException {
    if (!hasUnlockTable(conn)) {
      return Set.of();
    }
    Set<String> loaded = new LinkedHashSet<>();
    try (PreparedStatement ps = conn.prepareStatement(SQL_LIST_UNLOCKED)) {
      ps.setLong(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          String entryKey = rs.getString(1);
          if (entryKey != null && !entryKey.isBlank()) {
            loaded.add(entryKey.strip());
          }
        }
      }
    }
    return Set.copyOf(loaded);
  }

  private static boolean isCharacterUnlocked(
      Connection conn, long characterId, String entryKey) throws SQLException {
    if (!hasUnlockTable(conn)) {
      return false;
    }
    try (PreparedStatement ps = conn.prepareStatement(SQL_IS_UNLOCKED)) {
      ps.setLong(1, characterId);
      ps.setString(2, entryKey);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() && rs.getInt(1) == 1;
      }
    }
  }

  private static boolean hasUnlockTable(Connection conn) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(SQL_HAS_UNLOCK_TABLE);
        ResultSet rs = ps.executeQuery()) {
      return rs.next();
    }
  }

  private static boolean isSafeEntryKey(String entryKey) {
    return entryKey != null && !entryKey.isBlank() && entryKey.indexOf('\0') < 0;
  }

  private static GuardDecision deny(DecisionCode code, String entryKey, String reason) {
    return new GuardDecision(false, code, "", entryKey, reason);
  }
}
