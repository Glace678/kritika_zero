// 【模块职责】统一只读解析纹章账号级解锁归属与角色独享进阶进度，消除跨角色门禁割裂。
// 【上游入口与下游输出】供 L013CrestProgressionService、L013ScopedPassiveCache 与次日接线入口调用，只读访问 SQLite。
// 【线程模型与不变量】无状态纯只读查询；以 p4_account_collection(account_id,'CREST',crest) 为账号权威源，拒绝脏写。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更校验规则后复跑 L013CrestOwnershipTest 与 L013PassiveCacheIsolationTest。
package org.jfzr.expansion.l013;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.jfzr.data.Database;

/**
 * Authoritative read-only resolver for account-shared crest unlock ownership and character-scoped
 * crest progression state.
 */
public final class L013CrestOwnershipResolver {
  private static final String TABLE_EXISTS_SQL =
      "SELECT count(*) FROM sqlite_master WHERE type='table' AND name=?";
  private static final String RESOLVE_ACCOUNT_SQL =
      "SELECT account_id FROM game_character WHERE id=?";
  private static final String ACCOUNT_CREST_SQL =
      "SELECT count(*) FROM p4_account_collection"
          + " WHERE account_id=? AND category='CREST' AND collection_id=?";
  private static final String LIST_ACCOUNT_CRESTS_SQL =
      "SELECT collection_id FROM p4_account_collection"
          + " WHERE account_id=? AND category='CREST' ORDER BY collection_id";
  private static final String LEGACY_TRAIT_CREST_SQL =
      "SELECT coalesce(sum(v),0) FROM p9_traits WHERE owner=? AND k=?";
  private static final String CHAR_PROGRESSION_SQL =
      "SELECT k, v FROM p9_traits WHERE owner=? AND (k LIKE 'enhance:%' OR k LIKE 'growth:%')"
          + " AND v>0 ORDER BY k";

  public enum Source {
    ACCOUNT_COLLECTION,
    LEGACY_CHARACTER_TRAIT,
    NONE
  }

  public record OwnershipDecision(
      boolean allowed,
      long accountId,
      long characterId,
      String crestId,
      Source source,
      String reason) {}

  public record CharacterCrestProgress(String crestId, int enhanceLevel, int growthLevel) {}

  private L013CrestOwnershipResolver() {}

  public static OwnershipDecision resolve(Database db, long characterId, String crestId)
      throws SQLException {
    Objects.requireNonNull(db, "db");
    try (Connection connection = db.open()) {
      return resolve(connection, characterId, crestId);
    }
  }

  public static OwnershipDecision resolve(Connection connection, long characterId, String crestId)
      throws SQLException {
    if (connection == null || characterId <= 0) {
      return new OwnershipDecision(false, 0L, characterId, crestId, Source.NONE, "INVALID_ACTOR");
    }
    if (crestId == null || crestId.isBlank()) {
      return new OwnershipDecision(false, 0L, characterId, crestId, Source.NONE, "INVALID_CREST");
    }
    String normalized = crestId.strip();
    long accountId = resolveAccountId(connection, characterId);
    if (tableExists(connection, "p4_account_collection")) {
      return resolveFromAccountCollection(connection, accountId, characterId, normalized);
    }
    return resolveFromLegacyTraits(connection, accountId, characterId, normalized);
  }

  public static boolean isUnlockedForCharacter(
      Connection connection, long characterId, String crestId) throws SQLException {
    return resolve(connection, characterId, crestId).allowed();
  }

  public static boolean isAccountUnlocked(Connection connection, long accountId, String crestId)
      throws SQLException {
    if (connection == null || accountId <= 0 || crestId == null || crestId.isBlank()) {
      return false;
    }
    if (!tableExists(connection, "p4_account_collection")) {
      return false;
    }
    return queryAccountCrestCount(connection, accountId, crestId.strip()) > 0;
  }

  public static OwnershipDecision requireUnlocked(
      Connection connection, long characterId, String crestId) throws SQLException {
    OwnershipDecision decision = resolve(connection, characterId, crestId);
    if (!decision.allowed()) {
      throw new IllegalArgumentException(
          "Crest not unlocked for character="
              + characterId
              + ", account="
              + decision.accountId()
              + ", crest="
              + crestId
              + ", reason="
              + decision.reason());
    }
    return decision;
  }

  public static long resolveAccountId(Connection connection, long characterId) throws SQLException {
    if (connection == null || characterId <= 0 || !tableExists(connection, "game_character")) {
      return 0L;
    }
    try (PreparedStatement ps = connection.prepareStatement(RESOLVE_ACCOUNT_SQL)) {
      ps.setLong(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  public static Set<String> listUnlockedCrests(Connection connection, long accountId)
      throws SQLException {
    if (connection == null
        || accountId <= 0
        || !tableExists(connection, "p4_account_collection")) {
      return Set.of();
    }
    Set<String> crests = new LinkedHashSet<>();
    try (PreparedStatement ps = connection.prepareStatement(LIST_ACCOUNT_CRESTS_SQL)) {
      ps.setLong(1, accountId);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          String id = rs.getString(1);
          if (id != null && !id.isBlank()) {
            crests.add(id);
          }
        }
      }
    }
    return Collections.unmodifiableSet(crests);
  }

  public static Map<String, CharacterCrestProgress> readCharacterProgression(
      Connection connection, long accountId, long characterId) throws SQLException {
    if (connection == null
        || characterId <= 0
        || !tableExists(connection, "p9_traits")) {
      return Map.of();
    }
    Set<String> unlocked = listUnlockedCrests(connection, accountId);
    boolean hasAccountTable = tableExists(connection, "p4_account_collection");
    Map<String, int[]> levels = new LinkedHashMap<>();
    collectTraitLevels(connection, characterId, hasAccountTable, unlocked, levels);
    Map<String, CharacterCrestProgress> out = new LinkedHashMap<>();
    for (Map.Entry<String, int[]> entry : levels.entrySet()) {
      int[] pair = entry.getValue();
      out.put(entry.getKey(), new CharacterCrestProgress(entry.getKey(), pair[0], pair[1]));
    }
    return Collections.unmodifiableMap(out);
  }

  private static void collectTraitLevels(
      Connection connection,
      long characterId,
      boolean hasAccountTable,
      Set<String> unlocked,
      Map<String, int[]> levels)
      throws SQLException {
    try (PreparedStatement ps = connection.prepareStatement(CHAR_PROGRESSION_SQL)) {
      ps.setLong(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          recordTraitRow(rs.getString(1), rs.getInt(2), hasAccountTable, unlocked, levels);
        }
      }
    }
  }

  private static void recordTraitRow(
      String key,
      int value,
      boolean hasAccountTable,
      Set<String> unlocked,
      Map<String, int[]> levels) {
    if (key == null || value <= 0) {
      return;
    }
    boolean enhance = key.startsWith("enhance:");
    String crestId = enhance ? key.substring("enhance:".length()) : key.substring("growth:".length());
    if (crestId.isBlank()) {
      return;
    }
    if (hasAccountTable && !unlocked.contains(crestId)) {
      return;
    }
    int[] pair = levels.computeIfAbsent(crestId, ignored -> new int[2]);
    if (enhance) {
      pair[0] = value;
    } else {
      pair[1] = value;
    }
  }

  private static OwnershipDecision resolveFromAccountCollection(
      Connection connection, long accountId, long characterId, String crestId) throws SQLException {
    if (accountId <= 0) {
      return new OwnershipDecision(
          false, 0L, characterId, crestId, Source.NONE, "ACCOUNT_NOT_FOUND");
    }
    long count = queryAccountCrestCount(connection, accountId, crestId);
    if (count > 0) {
      return new OwnershipDecision(
          true, accountId, characterId, crestId, Source.ACCOUNT_COLLECTION, "OK");
    }
    return new OwnershipDecision(
        false, accountId, characterId, crestId, Source.NONE, "ACCOUNT_CREST_NOT_UNLOCKED");
  }

  private static OwnershipDecision resolveFromLegacyTraits(
      Connection connection, long accountId, long characterId, String crestId) throws SQLException {
    if (!tableExists(connection, "p9_traits")) {
      return new OwnershipDecision(
          false, accountId, characterId, crestId, Source.NONE, "SCHEMA_UNAVAILABLE");
    }
    try (PreparedStatement ps = connection.prepareStatement(LEGACY_TRAIT_CREST_SQL)) {
      ps.setLong(1, characterId);
      ps.setString(2, "crest:" + crestId);
      try (ResultSet rs = ps.executeQuery()) {
        long count = rs.next() ? rs.getLong(1) : 0L;
        if (count > 0) {
          return new OwnershipDecision(
              true, accountId, characterId, crestId, Source.LEGACY_CHARACTER_TRAIT, "OK_LEGACY");
        }
      }
    }
    return new OwnershipDecision(
        false, accountId, characterId, crestId, Source.NONE, "LEGACY_CREST_NOT_UNLOCKED");
  }

  private static long queryAccountCrestCount(
      Connection connection, long accountId, String crestId) throws SQLException {
    try (PreparedStatement ps = connection.prepareStatement(ACCOUNT_CREST_SQL)) {
      ps.setLong(1, accountId);
      ps.setString(2, crestId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  static boolean tableExists(Connection connection, String tableName) throws SQLException {
    try (PreparedStatement ps = connection.prepareStatement(TABLE_EXISTS_SQL)) {
      ps.setString(1, tableName);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() && rs.getLong(1) > 0;
      }
    }
  }
}
