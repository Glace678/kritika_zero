// 【模块职责】计算账号图鉴基础被动与纹章强化/成长阶梯被动的确定性汇总值，并提供面板与战力零偏差投影适配器。
// 【上游入口与下游输出】供总接线适配器与校验链路调用；读取 CollectionPassiveService、l013_crest_advancement 及 PlayerStatusCalculator。
// 【线程模型与不变量】无共享可变状态，只读聚合；相同库态必产出相同属性映射与战力，重置后成长增量严格归零。
// 【安全修改指南】调整属性汇总或战力投影后须运行 L013CrestAdvancementTest 验证与 PlayerStatusCalculator 零偏差。
package org.jfzr.expansion.l013;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Collections;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.TreeMap;
import org.jfzr.data.Database;
import org.jfzr.data.dao.EquipmentSnapshot;
import org.jfzr.feature.CollectionPassiveService;
import org.jfzr.game.PlayerStatusCalculator;
import org.jfzr.game.StageCombatPowerCalculator;

/** Deterministic aggregator for base collection passives plus L013 crest advancement passives. */
public final class L013CrestPassiveAggregator {
  public record PassiveBreakdown(
      Map<String, Double> baseCollectionBonuses,
      Map<String, Double> crestAdvancementBonuses,
      Map<String, Double> totalBonuses) {}

  public record ProjectedStatus(
      Map<String, Double> values,
      Map<String, Double> crestDelta,
      float combatPower,
      String revision) {}

  private L013CrestPassiveAggregator() {}

  /** Computes deterministic crest enhance + per-slot growth bonuses for the character's account. */
  public static Map<String, Double> crestAdvancementBonuses(Database db, long characterId) {
    if (db == null || !db.solo().enabled() || characterId <= 0) {
      return Map.of();
    }
    try (Connection connection = db.open()) {
      if (!L013CrestStore.tableExists(connection, "l013_crest_advancement")) {
        return Map.of();
      }
      long accountId = L013CrestStore.resolveAccountId(connection, characterId);
      if (accountId <= 0) {
        return Map.of();
      }
      return readAccountCrestBonuses(connection, accountId);
    } catch (SQLException ex) {
      throw new IllegalStateException(
          "Failed aggregating L013 crest passives for character " + characterId, ex);
    }
  }

  /** Computes "account collection base passives + crest enhance/growth stepped passives". */
  public static PassiveBreakdown aggregate(Database db, String resourceRoot, long characterId) {
    Map<String, Double> base = CollectionPassiveService.bonuses(db, resourceRoot, characterId);
    Map<String, Double> crest = crestAdvancementBonuses(db, characterId);
    TreeMap<String, Double> total = new TreeMap<>();
    mergeFinite(total, base);
    mergeFinite(total, crest);
    return new PassiveBreakdown(
        Collections.unmodifiableMap(new LinkedHashMap<>(base)),
        Collections.unmodifiableMap(new LinkedHashMap<>(crest)),
        Collections.unmodifiableMap(total));
  }

  /**
   * Convenience method returning the combined passive map suitable for standalone callers.
   */
  public static Map<String, Double> totalBonuses(
      Database db, String resourceRoot, long characterId) {
    return aggregate(db, resourceRoot, characterId).totalBonuses();
  }

  /**
   * Non-recursive merge helper for wiring inside CollectionPassiveService.bonuses(...) after
   * resolving base account collection bonuses.
   */
  public static Map<String, Double> mergeInto(
      Database db, long characterId, Map<String, Double> baseBonuses) {
    Map<String, Double> crest = crestAdvancementBonuses(db, characterId);
    if (crest.isEmpty()) {
      return baseBonuses == null ? Map.of() : baseBonuses;
    }
    TreeMap<String, Double> merged = new TreeMap<>();
    mergeFinite(merged, baseBonuses);
    mergeFinite(merged, crest);
    return Collections.unmodifiableMap(merged);
  }

  /**
   * Projects authoritative PlayerStatusCalculator output merged with L013 crest passives and
   * computes deterministic StageCombatPowerCalculator combat power with zero drift.
   */
  public static ProjectedStatus projectPlayerStatus(
      Database db,
      String resourceRoot,
      PlayerStatusCalculator statusCalculator,
      String classCode,
      int level,
      EquipmentSnapshot equipmentSnapshot) {
    if (db == null || statusCalculator == null || equipmentSnapshot == null) {
      throw new IllegalArgumentException("Missing status projection inputs");
    }
    PlayerStatusCalculator.Result baseResult =
        statusCalculator.calculate(classCode, level, equipmentSnapshot);
    Map<String, Double> crestDelta = crestAdvancementBonuses(db, equipmentSnapshot.characterId());
    TreeMap<String, Double> merged = new TreeMap<>(baseResult.values());
    mergeFinite(merged, crestDelta);
    float combatPower =
        new StageCombatPowerCalculator(db).calculate(classCode, level, merged);
    String combinedDigest = sha256Hex(baseResult.revision() + "|l013|" + crestDelta);
    return new ProjectedStatus(
        Collections.unmodifiableMap(merged),
        crestDelta,
        combatPower,
        combinedDigest);
  }

  private static String sha256Hex(String input) {
    try {
      byte[] hash = MessageDigest.getInstance("SHA-256").digest(input.getBytes(StandardCharsets.UTF_8));
      return HexFormat.of().formatHex(hash);
    } catch (NoSuchAlgorithmException ex) {
      throw new IllegalStateException("SHA-256 unavailable", ex);
    }
  }

  private static Map<String, Double> readAccountCrestBonuses(
      Connection connection, long accountId) throws SQLException {
    String sql =
        "SELECT star_tier, enhance_level, slot0_growth, slot1_growth, slot2_growth, slot3_growth"
            + " FROM l013_crest_advancement WHERE account_id=? ORDER BY crest_id";
    TreeMap<String, Double> totals = new TreeMap<>();
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setLong(1, accountId);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          int starTier = rs.getInt(1);
          int enhanceLevel = rs.getInt(2);
          int[] slots = {rs.getInt(3), rs.getInt(4), rs.getInt(5), rs.getInt(6)};
          mergeFinite(totals, L013CrestCurveTable.enhanceBonuses(starTier, enhanceLevel));
          mergeFinite(totals, L013CrestCurveTable.growthBonuses(starTier, slots));
        }
      }
    }
    return Collections.unmodifiableMap(totals);
  }

  private static void mergeFinite(Map<String, Double> target, Map<String, Double> delta) {
    if (delta == null || delta.isEmpty()) {
      return;
    }
    for (Map.Entry<String, Double> entry : delta.entrySet()) {
      double add = entry.getValue();
      if (!Double.isFinite(add)) {
        throw new IllegalArgumentException("Non-finite stat bonus for " + entry.getKey());
      }
      if (add != 0.0) {
        target.merge(entry.getKey(), add, L013CrestPassiveAggregator::finiteSum);
      }
    }
  }

  private static double finiteSum(double current, double next) {
    double sum = current + next;
    if (!Double.isFinite(sum)) {
      throw new IllegalArgumentException("Stat total overflow");
    }
    return sum;
  }
}
