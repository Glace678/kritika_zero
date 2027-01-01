// 【模块职责】根据骑士团归档名次写入领奖、金币和道具账本。
// 【上游入口与下游输出】榜单领取入口将原有事务和物品服务连在一起。
// 【线程模型与不变量】同一事务授奖，领取失败不消耗资格。
// 【安全修改指南（供人类与轻量 AI 阅读）】实跑正常发放、库存约束与回滚。
package org.jfzr.pvp;

import static org.jfzr.pvp.RankingPersistenceService.KIRENOS_CLAIM_DDL;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.RewardInventory;
import org.jfzr.feature.FeatureDb;
import org.jfzr.feature.P12StockSaveBridge;

final class KirenosRankRewards {
  private KirenosRankRewards() {}

  private static final String KIRENOS_REWARD_TIERS_SETTING_KEY = "kirenos_rank_reward_tiers";
  private static final int KIRENOS_RESULT_OK = 0;
  private static final int KIRENOS_RESULT_UNRANKED = 3;
  private static final int KIRENOS_RESULT_ALREADY_CLAIMED = 4;
  private static final int KIRENOS_RESULT_INVENTORY_FULL = 5;
  private static final int KIRENOS_RESULT_GOLD_FAILED = 6;
  private static final int KIRENOS_RESULT_REWARD_INVALID = 7;
  private static final String REJECT_KIRENOS_INVENTORY_FULL = "KIRENOS_INVENTORY_FULL";
  private static final String REJECT_KIRENOS_GOLD_FAILED = "KIRENOS_GOLD_FAILED";
  private static final String REJECT_KIRENOS_REWARD_INVALID = "KIRENOS_REWARD_INVALID";

  private record KirenosRewardSpec(long gold, Map<String, Integer> items) {}

  private record KirenosRewardTier(int minRank, int maxRank, KirenosRewardSpec reward) {}

  private record KirenosClaimOutcome(
      int resultCode, int rank, long grantedGold, List<FeatureDb.InventoryChange> grantedItems) {}

  private static final List<KirenosRewardTier> DEFAULT_KIRENOS_REWARD_TIERS = List.of(
      new KirenosRewardTier(1, 10, new KirenosRewardSpec(500_000L, Map.of())),
      new KirenosRewardTier(11, 50, new KirenosRewardSpec(300_000L, Map.of())),
      new KirenosRewardTier(51, 100, new KirenosRewardSpec(150_000L, Map.of())),
      new KirenosRewardTier(101, Integer.MAX_VALUE, new KirenosRewardSpec(50_000L, Map.of())));

  static void handleKirenosReward(
      P12WaveStateDao dao, int characterId, byte[] body, Map<String, Object> overrides) {
    overrides.put("Result", 1);
    if (characterId <= 0) {
      return;
    }
    String requestedSeason = RankSeasons.parseOptionalSeasonKey(body);
    if (requestedSeason != null && !RankSeasons.isValidArchivedSeasonKey(requestedSeason)) {
      overrides.put("Result", 2);
      return;
    }
    String targetSeason;
    try (Connection conn = dao.database().open()) {
      if (!PvpMatchService.hasTable(conn, "rank_dps_record")) {
        return;
      }
      targetSeason = requestedSeason != null ? requestedSeason : RankSeasons.queryLatestArchivedSeason(conn);
      if (targetSeason == null || !RankSeasons.isValidArchivedSeasonKey(targetSeason)) {
        overrides.put("Result", 2);
        return;
      }
      if (RankSeasons.queryArchivedKirenosRank(conn, targetSeason, characterId) <= 0) {
        overrides.put("Result", KIRENOS_RESULT_UNRANKED);
        RankingPersistenceService.log.info(
            "[kirenos-reward] season={} characterId={} rank=0 result={}",
            targetSeason, characterId, KIRENOS_RESULT_UNRANKED);
        return;
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to validate kirenos reward eligibility", failure);
    }
    KirenosClaimOutcome outcome = claimKirenosRewardAtomic(dao, targetSeason, characterId);
    overrides.put("Result", outcome.resultCode());
    if (outcome.resultCode() == KIRENOS_RESULT_OK) {
      if (outcome.grantedGold() > 0L) {
        overrides.put(P12StockSaveBridge.STOCK_GOLD_SYNC_KEY, Boolean.TRUE);
      }
      if (!outcome.grantedItems().isEmpty()) {
        overrides.put(P12StockSaveBridge.STOCK_ITEMS_SYNC_KEY, outcome.grantedItems());
      }
    }
    RankingPersistenceService.log.info(
        "[kirenos-reward] season={} characterId={} rank={} result={} gold={} itemChanges={}",
        targetSeason, characterId, outcome.rank(), outcome.resultCode(),
        outcome.grantedGold(), outcome.grantedItems().size());
  }

  private static KirenosClaimOutcome claimKirenosRewardAtomic(
      P12WaveStateDao dao, String seasonKey, int characterId) {
    int[] resolvedRank = {0};
    try {
      return dao.runAtomic(true, conn -> {
        try (Statement stmt = conn.createStatement()) {
          stmt.execute(KIRENOS_CLAIM_DDL);
        }
        int rank = RankSeasons.queryArchivedKirenosRank(conn, seasonKey, characterId);
        resolvedRank[0] = rank;
        if (rank <= 0) {
          return new KirenosClaimOutcome(KIRENOS_RESULT_UNRANKED, 0, 0L, List.of());
        }
        KirenosRewardSpec reward = resolveKirenosReward(conn, rank);
        if (reward == null) {
          return new KirenosClaimOutcome(KIRENOS_RESULT_REWARD_INVALID, rank, 0L, List.of());
        }
        if (!insertKirenosClaimReceipt(conn, seasonKey, characterId, rank)) {
          return new KirenosClaimOutcome(KIRENOS_RESULT_ALREADY_CLAIMED, rank, 0L, List.of());
        }
        List<FeatureDb.InventoryChange> grantedItems = grantKirenosReward(conn, characterId, reward);
        return new KirenosClaimOutcome(KIRENOS_RESULT_OK, rank, reward.gold(), grantedItems);
      });
    } catch (P12WaveStateDao.BusinessRejectionException rejected) {
      int code = mapKirenosRejectionCode(rejected.getMessage());
      return new KirenosClaimOutcome(code, resolvedRank[0], 0L, List.of());
    }
  }

  private static boolean insertKirenosClaimReceipt(
      Connection conn, String seasonKey, int characterId, int rank) throws SQLException {
    String sql = "INSERT OR IGNORE INTO rank_kirenos_reward_claim("
        + "season_key, character_id, claimed_rank, claimed_at) VALUES(?,?,?,?)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, seasonKey);
      ps.setInt(2, characterId);
      ps.setInt(3, rank);
      ps.setLong(4, System.currentTimeMillis());
      return ps.executeUpdate() == 1;
    }
  }

  private static List<FeatureDb.InventoryChange> grantKirenosReward(
      Connection conn, int characterId, KirenosRewardSpec reward) throws SQLException {
    if (!PvpMatchService.hasTable(conn, "game_character")) {
      throw new P12WaveStateDao.BusinessRejectionException(REJECT_KIRENOS_GOLD_FAILED);
    }
    if (reward.gold() > 0L) {
      String sql = "UPDATE game_character SET gold=gold+? "
          + "WHERE id=? AND delete_at IS NULL AND gold+?<=2147483647";
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setLong(1, reward.gold());
        ps.setInt(2, characterId);
        ps.setLong(3, reward.gold());
        if (ps.executeUpdate() != 1) {
          throw new P12WaveStateDao.BusinessRejectionException(REJECT_KIRENOS_GOLD_FAILED);
        }
      }
    } else {
      requireActiveCharacter(conn, characterId);
    }
    if (reward.items().isEmpty()) {
      return List.of();
    }
    List<FeatureDb.InventoryChange> granted = new ArrayList<>();
    for (Map.Entry<String, Integer> entry : reward.items().entrySet()) {
      granted.addAll(grantKirenosItem(conn, characterId, entry.getKey(), entry.getValue()));
    }
    return List.copyOf(granted);
  }

  private static void requireActiveCharacter(Connection conn, int characterId) throws SQLException {
    String sql = "SELECT 1 FROM game_character WHERE id=? AND delete_at IS NULL LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          throw new P12WaveStateDao.BusinessRejectionException(REJECT_KIRENOS_GOLD_FAILED);
        }
      }
    }
  }

  private static List<FeatureDb.InventoryChange> grantKirenosItem(
      Connection conn, int characterId, String itemId, int count) throws SQLException {
    try {
      return RewardInventory.give(conn, characterId, itemId, count);
    } catch (RewardInventory.Full full) {
      throw new P12WaveStateDao.BusinessRejectionException(REJECT_KIRENOS_INVENTORY_FULL);
    } catch (IllegalArgumentException invalid) {
      throw new P12WaveStateDao.BusinessRejectionException(REJECT_KIRENOS_REWARD_INVALID);
    } catch (SQLException sqlFailure) {
      throw sqlFailure;
    } catch (Exception failure) {
      throw new SQLException("kirenos_reward_item_grant_failed", failure);
    }
  }

  private static int mapKirenosRejectionCode(String reason) {
    if (REJECT_KIRENOS_INVENTORY_FULL.equals(reason)) {
      return KIRENOS_RESULT_INVENTORY_FULL;
    }
    if (REJECT_KIRENOS_GOLD_FAILED.equals(reason)) {
      return KIRENOS_RESULT_GOLD_FAILED;
    }
    return KIRENOS_RESULT_REWARD_INVALID;
  }

  private static KirenosRewardSpec resolveKirenosReward(Connection conn, int rank)
      throws SQLException {
    String raw = readGameplaySetting(conn, KIRENOS_REWARD_TIERS_SETTING_KEY);
    List<KirenosRewardTier> tiers = DEFAULT_KIRENOS_REWARD_TIERS;
    if (raw != null && !raw.isBlank()) {
      List<KirenosRewardTier> parsed = parseKirenosRewardTiers(raw);
      if (parsed == null) {
        RankingPersistenceService.log.warn("[kirenos-reward] invalid gameplay_setting '{}', falling back to defaults",
            KIRENOS_REWARD_TIERS_SETTING_KEY);
      } else {
        tiers = parsed;
      }
    }
    for (KirenosRewardTier tier : tiers) {
      if (rank >= tier.minRank() && rank <= tier.maxRank()) {
        return tier.reward();
      }
    }
    return null;
  }

  private static String readGameplaySetting(Connection conn, String key) throws SQLException {
    if (!PvpMatchService.hasTable(conn, "gameplay_setting")) {
      return null;
    }
    String sql = "SELECT value FROM gameplay_setting WHERE key=? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, key);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getString(1) : null;
      }
    }
  }

  private static List<KirenosRewardTier> parseKirenosRewardTiers(String raw) {
    List<KirenosRewardTier> tiers = new ArrayList<>();
    for (String segment : raw.split(";")) {
      String trimmed = segment.trim();
      if (trimmed.isEmpty()) {
        continue;
      }
      int eq = trimmed.indexOf('=');
      if (eq <= 0 || eq >= trimmed.length() - 1) {
        return null;
      }
      int[] range = parseRankRange(trimmed.substring(0, eq).trim());
      KirenosRewardSpec spec = parseKirenosRewardSpec(trimmed.substring(eq + 1).trim());
      if (range == null || spec == null) {
        return null;
      }
      tiers.add(new KirenosRewardTier(range[0], range[1], spec));
    }
    return tiers.isEmpty() ? null : tiers;
  }

  private static int[] parseRankRange(String rangeText) {
    try {
      if (rangeText.endsWith("+")) {
        int min = Integer.parseInt(rangeText.substring(0, rangeText.length() - 1).trim());
        return min > 0 ? new int[] {min, Integer.MAX_VALUE} : null;
      }
      int dash = rangeText.indexOf('-');
      if (dash < 0) {
        int exact = Integer.parseInt(rangeText);
        return exact > 0 ? new int[] {exact, exact} : null;
      }
      int min = Integer.parseInt(rangeText.substring(0, dash).trim());
      String maxText = rangeText.substring(dash + 1).trim();
      int max = "*".equals(maxText) ? Integer.MAX_VALUE : Integer.parseInt(maxText);
      return (min > 0 && max >= min) ? new int[] {min, max} : null;
    } catch (NumberFormatException invalid) {
      return null;
    }
  }

  private static KirenosRewardSpec parseKirenosRewardSpec(String specText) {
    long[] gold = {0L};
    Map<String, Integer> items = new LinkedHashMap<>();
    for (String token : specText.split(",")) {
      if (!applyKirenosRewardToken(token.trim(), gold, items)) {
        return null;
      }
    }
    if (gold[0] == 0L && items.isEmpty()) {
      return null;
    }
    return new KirenosRewardSpec(gold[0], Map.copyOf(items));
  }

  private static boolean applyKirenosRewardToken(
      String token, long[] gold, Map<String, Integer> items) {
    String[] parts = token.split(":");
    if (parts.length < 2) {
      return false;
    }
    String kind = parts[0].trim();
    try {
      if ("gold".equals(kind) && parts.length == 2) {
        long amount = Long.parseLong(parts[1].trim());
        if (amount <= 0L || amount > Integer.MAX_VALUE) {
          return false;
        }
        long next = Math.addExact(gold[0], amount);
        if (next > Integer.MAX_VALUE) {
          return false;
        }
        gold[0] = next;
        return true;
      }
      if ("item".equals(kind) && (parts.length == 2 || parts.length == 3)) {
        String itemId = parts[1].trim();
        int count = parts.length == 3 ? Integer.parseInt(parts[2].trim()) : 1;
        if (itemId.isEmpty() || count <= 0) {
          return false;
        }
        items.merge(itemId, count, Math::addExact);
        return true;
      }
      return false;
    } catch (NumberFormatException | ArithmeticException invalid) {
      return false;
    }
  }
}
