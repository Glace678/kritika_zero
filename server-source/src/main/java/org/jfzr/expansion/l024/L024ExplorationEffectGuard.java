/* 【模块职责】提供零信任探索特效解析与角色解锁鉴权门面，强制校验路径规范、玩家白名单与 p14_exploration_unlock 解锁态。
 * 【上游入口与下游输出】持有 L024SafeExplorationCatalogScanner.ScanCatalog，接收 characterId 与只读 SQLite 连接，返回结构化 GuardDecision。
 * 【线程模型与不变量】不可变状态、无共享可变字段、完全线程安全；所有拒绝结果零空指针且绝不泄露服务器真实绝对路径。
 * 【安全修改指南（供人类与轻量 AI 阅读）】仅做只读鉴权与解析，不写库不改原版常量，修改后运行 L024ExplorationCatalogGuardTest 验证。
 */

package org.jfzr.expansion.l024;

import java.io.IOException;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Locale;
import java.util.Objects;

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
      return (allowed && resolvedEffect != null && !resolvedEffect.isBlank())
          ? resolvedEffect
          : L024EffectPathPolicy.FALLBACK_EFFECT;
    }
  }

  private static final String SQL_HAS_UNLOCK_TABLE =
      "SELECT 1 FROM sqlite_master WHERE type='table' AND name='p14_exploration_unlock'";
  private static final String SQL_IS_UNLOCKED =
      "SELECT unlocked FROM p14_exploration_unlock WHERE character_id = ? AND entry_key = ?";

  private final L024SafeExplorationCatalogScanner.ScanCatalog catalog;

  private L024ExplorationEffectGuard(L024SafeExplorationCatalogScanner.ScanCatalog catalog) {
    this.catalog = Objects.requireNonNull(catalog, "catalog must not be null");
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
      return deny(DecisionCode.DENIED_INVALID_INPUT, "", "Invalid character, connection, or entry key");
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
    if (isWhitelistedPlayerEffect(sanitized)) {
      return verifyUnlockAndAllow(
          readOnlyConn, characterId, normalizedKey,
          DecisionCode.ALLOWED_WHITELIST, normalizedPath,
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

  private boolean isWhitelistedPlayerEffect(L024EffectPathPolicy.SanitizeResult sanitized) {
    String lowerPath = sanitized.normalizedPath().toLowerCase(Locale.ROOT);
    return catalog.playerAllowedEffectNames().contains(sanitized.lowerFileName())
        || catalog.playerAllowedEffectPaths().contains(lowerPath);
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
