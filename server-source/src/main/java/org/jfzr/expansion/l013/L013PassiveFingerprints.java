// 【模块职责】只读计算账号图鉴/卡组指纹与角色独享纹章进阶属性快照，为双层 CAS 缓存提供确定性摘要。
// 【上游入口与下游输出】由 L013ScopedPassiveCache 调用，只读访问 SQLite 与 L013CrestOwnershipResolver。
// 【线程模型与不变量】无状态纯只读辅助类；FNV-1a 指纹与有限数值累加保证跨线程与重启后零漂移。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整属性权重或指纹字段后复跑 L013PassiveCacheIsolationTest。
package org.jfzr.expansion.l013;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import org.jfzr.data.Database;

public final class L013PassiveFingerprints {
  private static final long FNV_OFFSET_BASIS = 0xcbf29ce484222325L;
  private static final long FNV_PRIME = 0x100000001b3L;

  record CharacterSnapshotData(long fingerprint, Map<String, Double> bonuses) {}

  private L013PassiveFingerprints() {}

  static CharacterSnapshotData readCharacterLayerData(
      Database db, long accountId, long characterId) {
    try (Connection connection = db.open()) {
      Map<String, L013CrestOwnershipResolver.CharacterCrestProgress> progress =
          L013CrestOwnershipResolver.readCharacterProgression(connection, accountId, characterId);
      Set<String> structuredCrests = readStructuredCrestIds(connection, accountId);
      long hash = FNV_OFFSET_BASIS;
      TreeMap<String, Double> stats = new TreeMap<>();
      for (L013CrestOwnershipResolver.CharacterCrestProgress item : progress.values()) {
        hash = fnvMixString(hash, item.crestId());
        hash = fnvMixLong(hash, item.enhanceLevel());
        hash = fnvMixLong(hash, item.growthLevel());
        if (!structuredCrests.contains(item.crestId())) {
          accumulateLegacyTraitBonuses(stats, item);
        }
      }
      return new CharacterSnapshotData(hash, Map.copyOf(stats));
    } catch (SQLException ex) {
      throw new IllegalStateException(
          "Failed reading character crest passive layer for character=" + characterId, ex);
    }
  }

  private static void accumulateLegacyTraitBonuses(
      Map<String, Double> stats, L013CrestOwnershipResolver.CharacterCrestProgress item) {
    int starTier = L013CrestCurveTable.MIN_STAR;
    mergeStats(stats, L013CrestCurveTable.enhanceBonuses(starTier, item.enhanceLevel()));
    int growthLevel = Math.min(item.growthLevel(), L013CrestCurveTable.maxSlotGrowth(starTier));
    if (growthLevel > 0) {
      mergeStats(
          stats,
          L013CrestCurveTable.growthBonuses(starTier, new int[] {growthLevel, 0, 0, 0}));
    }
  }

  private static void mergeStats(Map<String, Double> target, Map<String, Double> delta) {
    for (Map.Entry<String, Double> entry : delta.entrySet()) {
      double value = entry.getValue();
      if (Double.isFinite(value) && value != 0.0) {
        target.merge(entry.getKey(), value, L013PassiveFingerprints::finiteSum);
      }
    }
  }

  private static Set<String> readStructuredCrestIds(Connection connection, long accountId)
      throws SQLException {
    if (accountId <= 0
        || !L013CrestOwnershipResolver.tableExists(connection, "l013_crest_advancement")) {
      return Set.of();
    }
    Set<String> ids = new HashSet<>();
    String sql = "SELECT crest_id FROM l013_crest_advancement WHERE account_id=?";
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setLong(1, accountId);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          String crestId = rs.getString(1);
          if (crestId != null && !crestId.isBlank()) {
            ids.add(crestId);
          }
        }
      }
    }
    return ids;
  }

  static long resolveAccountId(Database db, long characterId) {
    try (Connection connection = db.open()) {
      return L013CrestOwnershipResolver.resolveAccountId(connection, characterId);
    } catch (SQLException ex) {
      throw new IllegalStateException(
          "Failed resolving accountId for character=" + characterId, ex);
    }
  }

  public static long readAccountFingerprint(Database db, long accountId) {
    try (Connection connection = db.open()) {
      long hash = FNV_OFFSET_BASIS;
      hash = mixCollectionFingerprint(connection, accountId, hash);
      hash = mixDeckFingerprint(connection, accountId, hash);
      hash = mixCrestAdvancementFingerprint(connection, accountId, hash);
      return hash;
    } catch (SQLException ex) {
      throw new IllegalStateException(
          "Failed reading account passive fingerprint for account=" + accountId, ex);
    }
  }

  private static long mixCrestAdvancementFingerprint(
      Connection connection, long accountId, long seed) throws SQLException {
    if (!L013CrestOwnershipResolver.tableExists(connection, "l013_crest_advancement")) {
      return seed;
    }
    long hash = seed;
    String sql =
        "SELECT crest_id, star_tier, enhance_level,"
            + " slot0_growth, slot1_growth, slot2_growth, slot3_growth"
            + " FROM l013_crest_advancement WHERE account_id=? ORDER BY crest_id";
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setLong(1, accountId);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          hash = fnvMixString(hash, rs.getString(1));
          hash = fnvMixLong(hash, rs.getInt(2));
          hash = fnvMixLong(hash, rs.getInt(3));
          hash = fnvMixLong(hash, rs.getInt(4));
          hash = fnvMixLong(hash, rs.getInt(5));
          hash = fnvMixLong(hash, rs.getInt(6));
          hash = fnvMixLong(hash, rs.getInt(7));
        }
      }
    }
    return hash;
  }

  static double finiteSum(double current, double next) {
    double sum = current + next;
    if (!Double.isFinite(sum)) {
      throw new IllegalArgumentException("Passive bonus total exceeds finite range");
    }
    return sum;
  }

  private static long mixCollectionFingerprint(
      Connection connection, long accountId, long seed) throws SQLException {
    if (!L013CrestOwnershipResolver.tableExists(connection, "p4_account_collection")) {
      return seed;
    }
    long hash = seed;
    String sql =
        "SELECT category, collection_id FROM p4_account_collection"
            + " WHERE account_id=? ORDER BY category, collection_id";
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setLong(1, accountId);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          hash = fnvMixString(hash, rs.getString(1));
          hash = fnvMixString(hash, rs.getString(2));
        }
      }
    }
    return hash;
  }

  private static long mixDeckFingerprint(Connection connection, long accountId, long seed)
      throws SQLException {
    if (!L013CrestOwnershipResolver.tableExists(connection, "p9_card_deck_summary")) {
      return seed;
    }
    long hash = seed;
    String sql =
        "SELECT stat_key, stat_value FROM p9_card_deck_summary"
            + " WHERE account_id=? AND is_static_stat=1 ORDER BY stat_key";
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setLong(1, accountId);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          double value = rs.getDouble(2);
          double normalized = value == 0.0 ? 0.0 : value;
          hash = fnvMixString(hash, rs.getString(1));
          hash = fnvMixLong(hash, Double.doubleToLongBits(normalized));
        }
      }
    }
    return hash;
  }

  private static long fnvMixLong(long hash, long value) {
    long mixed = hash;
    for (int shift = 0; shift < 64; shift += 8) {
      mixed ^= (value >>> shift) & 0xffL;
      mixed *= FNV_PRIME;
    }
    return mixed;
  }

  private static long fnvMixString(long hash, String text) {
    if (text == null) {
      return fnvMixLong(hash, -1L);
    }
    long mixed = fnvMixLong(hash, text.length());
    for (int i = 0; i < text.length(); i++) {
      char ch = text.charAt(i);
      mixed ^= ch & 0xffL;
      mixed *= FNV_PRIME;
      mixed ^= (ch >>> 8) & 0xffL;
      mixed *= FNV_PRIME;
    }
    return mixed;
  }
}
