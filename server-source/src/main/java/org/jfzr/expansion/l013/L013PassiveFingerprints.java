// 【模块职责】只读计算账号图鉴/卡组指纹与角色独享纹章进阶属性快照，为双层 CAS 缓存提供确定性摘要。
// 【上游入口与下游输出】由 L013ScopedPassiveCache 调用，只读访问 SQLite 与 L013CrestOwnershipResolver。
// 【线程模型与不变量】无状态纯只读辅助类；FNV-1a 指纹与有限数值累加保证跨线程与重启后零漂移。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整属性权重或指纹字段后复跑 L013PassiveCacheIsolationTest。
package org.jfzr.expansion.l013;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.Map;
import org.jfzr.data.Database;

final class L013PassiveFingerprints {
  private static final long FNV_OFFSET_BASIS = 0xcbf29ce484222325L;
  private static final long FNV_PRIME = 0x100000001b3L;

  record CharacterSnapshotData(long fingerprint, Map<String, Double> bonuses) {}

  private L013PassiveFingerprints() {}

  static CharacterSnapshotData readCharacterLayerData(
      Database db, long accountId, long characterId) {
    try (Connection connection = db.open()) {
      Map<String, L013CrestOwnershipResolver.CharacterCrestProgress> progress =
          L013CrestOwnershipResolver.readCharacterProgression(connection, accountId, characterId);
      long hash = FNV_OFFSET_BASIS;
      double enhanceTotal = 0.0;
      double growthTotal = 0.0;
      for (L013CrestOwnershipResolver.CharacterCrestProgress item : progress.values()) {
        hash = fnvMixString(hash, item.crestId());
        hash = fnvMixLong(hash, item.enhanceLevel());
        hash = fnvMixLong(hash, item.growthLevel());
        enhanceTotal =
            finiteSum(enhanceTotal, item.enhanceLevel() * L013ScopedPassiveCache.ENHANCE_LEVEL_WEIGHT);
        growthTotal =
            finiteSum(growthTotal, item.growthLevel() * L013ScopedPassiveCache.GROWTH_LEVEL_WEIGHT);
      }
      Map<String, Double> stats = new LinkedHashMap<>();
      if (enhanceTotal != 0.0) {
        stats.put(L013ScopedPassiveCache.STAT_CREST_ENHANCE_POWER, enhanceTotal);
      }
      if (growthTotal != 0.0) {
        stats.put(L013ScopedPassiveCache.STAT_CREST_GROWTH_POWER, growthTotal);
      }
      return new CharacterSnapshotData(hash, Map.copyOf(stats));
    } catch (SQLException ex) {
      throw new IllegalStateException(
          "Failed reading character crest passive layer for character=" + characterId, ex);
    }
  }

  static long resolveAccountId(Database db, long characterId) {
    try (Connection connection = db.open()) {
      return L013CrestOwnershipResolver.resolveAccountId(connection, characterId);
    } catch (SQLException ex) {
      throw new IllegalStateException(
          "Failed resolving accountId for character=" + characterId, ex);
    }
  }

  static long readAccountFingerprint(Database db, long accountId) {
    try (Connection connection = db.open()) {
      long hash = FNV_OFFSET_BASIS;
      hash = mixCollectionFingerprint(connection, accountId, hash);
      hash = mixDeckFingerprint(connection, accountId, hash);
      return hash;
    } catch (SQLException ex) {
      throw new IllegalStateException(
          "Failed reading account passive fingerprint for account=" + accountId, ex);
    }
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
