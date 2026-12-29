/* 【模块职责】为等级奖励(0x1F72/0x60ED/0x31BA)与战令(0x9ECF)发放真实 SQLite 道具和金币。
 * 【上游入口与下游输出】供 P12ProgressionMiscService 与 Phase8GameplayRouter 调用；写入 progression_reward_claim。
 * 【线程模型与不变量】所有领取均在 BEGIN IMMEDIATE 或外层写事务内执行，主键约束保证幂等防重领。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更奖励表或回滚逻辑后跑 PhaseDProgressionRegression 校验防重领。
 */

package org.jfzr.feature;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import org.jfzr.data.Database;
import org.jfzr.data.dao.RewardInventory;
import org.jfzr.economy.TradeModels;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Idempotent real item and gold grantor for level rewards and battle-pass milestones. */
public final class ProgressionRewardGrantor {
  private static final Logger log = LoggerFactory.getLogger(ProgressionRewardGrantor.class);
  public static final String SCOPE_LEVEL_UP = "LEVEL_UP";
  public static final String SCOPE_LEVEL_DAILY = "LEVEL_DAILY";
  public static final String SCOPE_LEVEL_POINT = "LEVEL_POINT";
  public static final String SCOPE_BATTLE_PASS = "BATTLE_PASS";

  private static final String SCHEMA_SQL =
      "CREATE TABLE IF NOT EXISTS progression_reward_claim ("
          + "character_id INTEGER NOT NULL,"
          + "reward_scope TEXT NOT NULL,"
          + "reward_key TEXT NOT NULL,"
          + "items_summary TEXT NOT NULL DEFAULT '',"
          + "gold_granted INTEGER NOT NULL DEFAULT 0,"
          + "claimed_at INTEGER NOT NULL,"
          + "PRIMARY KEY (character_id, reward_scope, reward_key))";

  public record GrantResult(
      boolean newlyClaimed,
      long goldGranted,
      long newGoldBalance,
      List<FeatureDb.InventoryChange> items,
      String rewardScope,
      String rewardKey) {}

  private record RewardBundle(long gold, Map<String, Integer> items) {}

  private ProgressionRewardGrantor() {}

  public static void ensureSchema(Connection conn) throws SQLException {
    try (Statement st = conn.createStatement()) {
      st.execute(SCHEMA_SQL);
    }
    LevelUpProgressLedger.ensureSchema(conn);
  }

  public static void recordLevelUp(
      Connection conn, long characterId, int levelsGained, LocalDate businessDay)
      throws SQLException {
    LevelUpProgressLedger.recordLevelUp(conn, characterId, levelsGained, businessDay);
  }

  public static GrantResult grantLevelReward(Database db, long characterId, int targetLevel)
      throws Exception {
    if (characterId <= 0 || targetLevel < 1 || targetLevel > 100) {
      throw new IllegalArgumentException("Invalid level reward request");
    }
    return inTransaction(db, conn -> grantLevelReward(conn, characterId, targetLevel));
  }

  public static GrantResult grantLevelReward(Connection conn, long characterId, int targetLevel)
      throws Exception {
    if (characterId <= 0 || targetLevel < 1 || targetLevel > 100) {
      throw new IllegalArgumentException("Invalid level reward request");
    }
    ensureSchema(conn);
    int curLevel = readCharacterLevel(conn, characterId);
    if (targetLevel > curLevel) {
      throw new IllegalArgumentException("Character level too low: " + curLevel);
    }
    RewardBundle bundle = resolveLevelReward(conn, targetLevel);
    return commitClaim(conn, characterId, SCOPE_LEVEL_UP, "lv_" + targetLevel, bundle);
  }

  static GrantResult alreadyClaimedLevelReward(Connection conn, long characterId, int targetLevel)
      throws SQLException {
    return new GrantResult(
        false, 0L, readGold(conn, characterId), List.of(), SCOPE_LEVEL_UP, "lv_" + targetLevel);
  }

  public static GrantResult grantDailyLevelUpReward(Database db, long characterId, String dayKey)
      throws Exception {
    if (characterId <= 0 || dayKey == null || dayKey.isBlank()) {
      throw new IllegalArgumentException("Invalid daily level reward request");
    }
    String normalizedDay = dayKey.trim();
    return inTransaction(
        db,
        conn -> {
          int curLevel = readCharacterLevel(conn, characterId);
          if (!LevelUpProgressLedger.hasLeveledUpOnDay(conn, characterId, normalizedDay)) {
            throw new IllegalArgumentException(
                "Character has not leveled up on business day: " + normalizedDay);
          }
          RewardBundle bundle =
              new RewardBundle(
                  500L + curLevel * 50L, firstExistingItem(conn, "Event_Bind_EnhanceStone", 1));
          return commitClaim(conn, characterId, SCOPE_LEVEL_DAILY, normalizedDay, bundle);
        });
  }

  public static GrantResult grantNextLevelPointReward(Database db, long characterId)
      throws Exception {
    if (characterId <= 0) {
      throw new IllegalArgumentException("Invalid level point character");
    }
    return inTransaction(
        db,
        conn -> {
          int curLevel = readCharacterLevel(conn, characterId);
          int effectivePoints = effectiveLevelUpPoints(conn, characterId, curLevel);
          if (curLevel < 2 || effectivePoints < LevelUpProgressLedger.POINTS_PER_LEVEL) {
            throw new IllegalArgumentException(
                "Insufficient level-up points: " + effectivePoints);
          }
          Set<Integer> claimed = LevelUpProgressLedger.claimedPointMilestones(conn, characterId);
          int nextMilestone = LevelUpProgressLedger.POINTS_PER_LEVEL;
          while (claimed.contains(nextMilestone)) {
            nextMilestone += LevelUpProgressLedger.POINTS_PER_LEVEL;
          }
          if (nextMilestone > effectivePoints) {
            int lastClaimed = nextMilestone - LevelUpProgressLedger.POINTS_PER_LEVEL;
            return new GrantResult(
                false, 0L, readGold(conn, characterId), List.of(), SCOPE_LEVEL_POINT,
                "pt_" + lastClaimed);
          }
          return commitPointClaim(conn, characterId, nextMilestone);
        });
  }

  public static GrantResult grantLevelPointReward(
      Database db, long characterId, int milestonePoints) throws Exception {
    if (characterId <= 0
        || milestonePoints < LevelUpProgressLedger.POINTS_PER_LEVEL
        || milestonePoints % LevelUpProgressLedger.POINTS_PER_LEVEL != 0) {
      throw new IllegalArgumentException("Invalid level point milestone");
    }
    return inTransaction(
        db,
        conn -> {
          int curLevel = readCharacterLevel(conn, characterId);
          int effectivePoints = effectiveLevelUpPoints(conn, characterId, curLevel);
          if (curLevel < 2 || effectivePoints < milestonePoints) {
            throw new IllegalArgumentException(
                "Insufficient level-up points: " + effectivePoints + " < " + milestonePoints);
          }
          return commitPointClaim(conn, characterId, milestonePoints);
        });
  }

  private static int effectiveLevelUpPoints(Connection conn, long characterId, int curLevel)
      throws SQLException {
    int maxByLevel = Math.max(0, curLevel - 1) * LevelUpProgressLedger.POINTS_PER_LEVEL;
    int realPoints = LevelUpProgressLedger.readLevelUpPoints(conn, characterId);
    return Math.min(realPoints, maxByLevel);
  }

  private static GrantResult commitPointClaim(
      Connection conn, long characterId, int milestonePoints) throws Exception {
    int stones = Math.max(1, Math.min(10, milestonePoints / 10));
    RewardBundle bundle =
        new RewardBundle(
            milestonePoints * 20L, firstExistingItem(conn, "Event_Bind_EnhanceStone", stones));
    return commitClaim(conn, characterId, SCOPE_LEVEL_POINT, "pt_" + milestonePoints, bundle);
  }

  public static GrantResult grantBattlePassReward(
      Database db, long characterId, int grade, int step) throws Exception {
    if (characterId <= 0 || grade < 1 || step < 1) {
      throw new IllegalArgumentException("Invalid battle-pass reward request");
    }
    return inTransaction(db, conn -> grantBattlePassReward(conn, characterId, grade, step));
  }

  public static GrantResult grantBattlePassReward(
      Connection conn, long characterId, int grade, int step) throws Exception {
    return grantBattlePassReward(
        conn, characterId, BattlePassRewardService.DEFAULT_SEASON, grade, step);
  }

  public static GrantResult grantBattlePassReward(
      Connection conn, long characterId, String seasonId, int grade, int step) throws Exception {
    if (characterId <= 0 || seasonId == null || seasonId.isBlank() || grade < 1 || step < 1) {
      throw new IllegalArgumentException("Invalid battle-pass reward request");
    }
    ensureSchema(conn);
    long gold = (long) grade * 1000L + (long) step * 250L;
    int stones = Math.max(1, Math.min(5, grade + (step / 5)));
    RewardBundle bundle =
        new RewardBundle(gold, firstExistingItem(conn, "Event_Bind_EnhanceStone", stones));
    String rewardKey = seasonId.trim() + "_g" + grade + "_s" + step;
    return commitClaim(conn, characterId, SCOPE_BATTLE_PASS, rewardKey, bundle);
  }

  public static List<Integer> claimedLevelRewards(Database db, long characterId)
      throws SQLException {
    try (Connection conn = db.open()) {
      return claimedLevelRewards(conn, characterId);
    }
  }

  static List<Integer> claimedLevelRewards(Connection conn, long characterId) throws SQLException {
    Set<Integer> levels = new TreeSet<>();
    if (TradeModels.tableExists(conn, "progression_reward_claim")) {
      String sql =
          "SELECT reward_key FROM progression_reward_claim WHERE character_id=? AND reward_scope=?";
      try (PreparedStatement statement = conn.prepareStatement(sql)) {
        statement.setLong(1, characterId);
        statement.setString(2, SCOPE_LEVEL_UP);
        collectClaimLevels(statement, levels);
      }
    }
    if (TradeModels.tableExists(conn, "p8_levelup_reward")) {
      String sql = "SELECT reward_level FROM p8_levelup_reward WHERE character_id=?";
      try (PreparedStatement statement = conn.prepareStatement(sql)) {
        statement.setLong(1, characterId);
        try (ResultSet rows = statement.executeQuery()) {
          while (rows.next()) {
            levels.add(rows.getInt(1));
          }
        }
      }
    }
    return List.copyOf(levels);
  }

  private static void collectClaimLevels(PreparedStatement statement, Set<Integer> levels)
      throws SQLException {
    try (ResultSet rows = statement.executeQuery()) {
      while (rows.next()) {
        String key = rows.getString(1);
        if (key != null && key.startsWith("lv_")) {
          levels.add(Integer.parseInt(key.substring(3)));
        }
      }
    }
  }

  public static boolean hasClaimed(Database db, long characterId, String scope, String rewardKey)
      throws SQLException {
    try (Connection conn = db.open()) {
      if (!TradeModels.tableExists(conn, "progression_reward_claim")) {
        return false;
      }
      String sql =
          "SELECT 1 FROM progression_reward_claim WHERE character_id=? AND reward_scope=? AND reward_key=?";
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setLong(1, characterId);
        ps.setString(2, scope);
        ps.setString(3, rewardKey);
        try (ResultSet rs = ps.executeQuery()) {
          return rs.next();
        }
      }
    }
  }

  @FunctionalInterface
  private interface TxWork {
    GrantResult run(Connection conn) throws Exception;
  }

  private static GrantResult inTransaction(Database db, TxWork work) throws Exception {
    try (Connection conn = db.open(); WriteTxn tx = WriteTxn.withFiveSecondWait(conn)) {
      ensureSchema(conn);
      GrantResult result = work.run(conn);
      tx.commit();
      return result;
    }
  }

  private static GrantResult commitClaim(
      Connection conn, long owner, String scope, String key, RewardBundle bundle) throws Exception {
    long now = System.currentTimeMillis() / 1000L;
    int inserted;
    String claimSql =
        "INSERT OR IGNORE INTO progression_reward_claim"
            + "(character_id,reward_scope,reward_key,items_summary,gold_granted,claimed_at) "
            + "VALUES(?,?,?,?,?,?)";
    try (PreparedStatement ps = conn.prepareStatement(claimSql)) {
      ps.setLong(1, owner);
      ps.setString(2, scope);
      ps.setString(3, key);
      ps.setString(4, bundle.items().toString());
      ps.setLong(5, bundle.gold());
      ps.setLong(6, now);
      inserted = ps.executeUpdate();
    }
    if (inserted == 0) {
      return new GrantResult(false, 0L, readGold(conn, owner), List.of(), scope, key);
    }
    List<FeatureDb.InventoryChange> granted = new ArrayList<>();
    for (Map.Entry<String, Integer> entry : bundle.items().entrySet()) {
      granted.addAll(RewardInventory.give(conn, owner, entry.getKey(), entry.getValue()));
    }
    long newGold = addGold(conn, owner, bundle.gold());
    return new GrantResult(true, bundle.gold(), newGold, List.copyOf(granted), scope, key);
  }

  private static RewardBundle resolveLevelReward(Connection conn, int targetLevel)
      throws SQLException {
    Map<String, Integer> items = new LinkedHashMap<>();
    if (TradeModels.tableExists(conn, "LevelUpItemRewardInfo")
        && TradeModels.tableExists(conn, "DailyRewardInfo")) {
      String sql =
          "SELECT l.ItemId,CAST(COALESCE(NULLIF(l.Count,''),'1') AS INTEGER) "
              + "FROM LevelUpItemRewardInfo l JOIN DailyRewardInfo d ON d.row_id=l._parent_row_id "
              + "WHERE CAST(d.Level AS INTEGER)=? ORDER BY l.row_id LIMIT 12";
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setInt(1, targetLevel);
        addLevelItems(conn, ps, items);
      }
    }
    if (items.isEmpty()) {
      items.putAll(
          firstExistingItem(conn, "Event_Bind_EnhanceStone", Math.max(1, targetLevel / 10)));
    }
    long gold = 1000L * targetLevel;
    return new RewardBundle(gold, items);
  }

  private static void addLevelItems(Connection conn, PreparedStatement statement,
      Map<String, Integer> items) throws SQLException {
    try (ResultSet rows = statement.executeQuery()) {
      while (rows.next()) {
        String id = rows.getString(1);
        if (id != null && !id.isBlank() && itemUsable(conn, id)) {
          items.merge(id, Math.max(1, rows.getInt(2)), Math::addExact);
        }
      }
    }
  }

  private static Map<String, Integer> firstExistingItem(Connection conn, String itemId, int count)
      throws SQLException {
    if (itemUsable(conn, itemId)) {
      return Map.of(itemId, count);
    }
    log.warn("Reward catalog item not available in DB: {}", itemId);
    return Map.of();
  }

  private static int readCharacterLevel(Connection conn, long owner) throws SQLException {
    String sql = "SELECT level FROM game_character WHERE id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, owner);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          throw new IllegalArgumentException("Unknown character: " + owner);
        }
        return rs.getInt(1);
      }
    }
  }

  private static long readGold(Connection conn, long owner) throws SQLException {
    String sql = "SELECT gold FROM game_character WHERE id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, owner);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          throw new IllegalArgumentException("Unknown character: " + owner);
        }
        return rs.getLong(1);
      }
    }
  }

  private static long addGold(Connection conn, long owner, long delta) throws SQLException {
    long next = Math.addExact(readGold(conn, owner), delta);
    if (next < 0L || next > Integer.MAX_VALUE) {
      throw new IllegalArgumentException("Gold overflow during reward grant");
    }
    try (PreparedStatement ps =
        conn.prepareStatement("UPDATE game_character SET gold=? WHERE id=?")) {
      ps.setLong(1, next);
      ps.setLong(2, owner);
      if (ps.executeUpdate() != 1) {
        throw new IllegalStateException("Character gold update failed");
      }
    }
    return next;
  }

  private static boolean itemUsable(Connection conn, String itemId) throws SQLException {
    if (!TradeModels.tableExists(conn, "ItemInfo")
        || !TradeModels.tableExists(conn, "inventory_tab_map")) {
      return false;
    }
    String sql =
        "SELECT 1 FROM ItemInfo i JOIN inventory_tab_map m ON m.code=i.InventoryTab AND m.code<>'PENDING' "
            + "WHERE i.Id=? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, itemId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }
}
