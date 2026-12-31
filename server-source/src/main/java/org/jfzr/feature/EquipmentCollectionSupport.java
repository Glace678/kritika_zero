// 【模块职责】管理装备/物品图鉴条目登记校验、分类进度百分比计算及一次性里程碑奖励事务。
// 【上下游】由 Phase9WireEquipmentCollections 调用；依赖 CollectionPassiveService 目录并写入 p4_account_collection 与 p9_goods。
// 【线程模型与不变量】登记与里程碑发奖在同一 WriteTxn 内原子执行；禁止重复登记或重复领奖，变更后立即失效账号被动缓存。
// 【安全修改指南（供人类与轻量 AI 阅读）】条目条件严格核对 SDB 目录与背包；改写后运行 LoopG07CollectionSoulRegression。
package org.jfzr.feature;

import static org.jfzr.feature.Phase9Endgame.exec;
import static org.jfzr.feature.Phase9Endgame.one;
import static org.jfzr.feature.Phase9Endgame.require;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jfzr.data.Database;
import org.jfzr.feature.CollectionPassiveService.Category;
import org.jfzr.feature.CollectionPassiveService.Entry;

public final class EquipmentCollectionSupport {
  public record CategoryProgress(
      Category category, int unlockedCount, int totalCount, double percentage) {}

  public record MilestoneRule(
      String milestoneKey, int thresholdPercent, String rewardItem, int rewardCount) {
    public MilestoneRule {
      require(milestoneKey != null && !milestoneKey.isBlank());
      require(thresholdPercent >= 1 && thresholdPercent <= 100);
      require(rewardItem != null && !rewardItem.isBlank());
      require(rewardCount > 0 && rewardCount <= 9999);
    }
  }

  private EquipmentCollectionSupport() {}

  static void ensureMilestoneSchema(Connection connection) throws SQLException {
    exec(
        connection,
        "CREATE TABLE IF NOT EXISTS p9_collection_milestone_claim("
            + "account_id INTEGER NOT NULL,"
            + "category TEXT NOT NULL,"
            + "milestone_key TEXT NOT NULL,"
            + "threshold_percent INTEGER NOT NULL CHECK(threshold_percent BETWEEN 1 AND 100),"
            + "reward_item TEXT NOT NULL,"
            + "reward_count INTEGER NOT NULL CHECK(reward_count>0),"
            + "claimed_at INTEGER NOT NULL DEFAULT 0,"
            + "PRIMARY KEY(account_id,category,milestone_key))");
  }

  static void registerEntry(
      Database db, String resourceRoot, long characterId, Category category, String collectionId)
      throws SQLException {
    registerEntryAndClaimMilestones(
        db, resourceRoot, characterId, category, collectionId, List.of(), 0L);
  }

  static List<String> registerEntryAndClaimMilestones(
      Database db,
      String resourceRoot,
      long characterId,
      Category category,
      String collectionId,
      List<MilestoneRule> milestones,
      long nowSec)
      throws SQLException {
    require(db != null && characterId > 0 && category != null);
    require(collectionId != null && !collectionId.isBlank());
    Entry entry = requireCatalogEntry(resourceRoot, category, collectionId);
    long accountId;
    List<String> granted = new ArrayList<>();
    try (Connection connection = db.open();
        WriteTxn tx = new WriteTxn(connection)) {
      accountId = resolveAccountId(connection, characterId);
      registerEntryInTxn(connection, accountId, characterId, entry);
      if (milestones != null && !milestones.isEmpty()) {
        ensureMilestoneSchema(connection);
        CategoryProgress progress =
            computeProgress(connection, resourceRoot, accountId, category);
        for (MilestoneRule rule : milestones) {
          if (progress.percentage() >= rule.thresholdPercent()
              && tryClaimMilestoneInTxn(connection, accountId, characterId, category, rule, nowSec)) {
            granted.add(rule.milestoneKey());
          }
        }
      }
      tx.commit();
    }
    CollectionPassiveService.invalidateAccount(accountId);
    return List.copyOf(granted);
  }

  static void claimMilestone(
      Database db,
      String resourceRoot,
      long characterId,
      Category category,
      MilestoneRule rule,
      long nowSec)
      throws SQLException {
    require(db != null && characterId > 0 && category != null && rule != null);
    try (Connection connection = db.open();
        WriteTxn tx = new WriteTxn(connection)) {
      long accountId = resolveAccountId(connection, characterId);
      ensureMilestoneSchema(connection);
      CategoryProgress progress = computeProgress(connection, resourceRoot, accountId, category);
      require(progress.percentage() >= rule.thresholdPercent());
      require(tryClaimMilestoneInTxn(connection, accountId, characterId, category, rule, nowSec));
      tx.commit();
    }
  }

  static CategoryProgress categoryProgress(
      Database db, String resourceRoot, long accountId, Category category) throws SQLException {
    require(db != null && accountId > 0 && category != null);
    try (Connection connection = db.open()) {
      return computeProgress(connection, resourceRoot, accountId, category);
    }
  }

  private static Entry requireCatalogEntry(
      String resourceRoot, Category category, String collectionId) {
    String key = category.name() + ":" + collectionId;
    Entry entry = CollectionPassiveService.catalog(resourceRoot).get(key);
    require(entry != null);
    return entry;
  }

  private static long resolveAccountId(Connection connection, long characterId)
      throws SQLException {
    long accountId = one(connection, "SELECT account_id FROM game_character WHERE id=?", characterId);
    require(accountId > 0);
    return accountId;
  }

  private static void registerEntryInTxn(
      Connection connection, long accountId, long characterId, Entry entry) throws SQLException {
    require(!entry.targetItems().isEmpty() || !entry.registrations().isEmpty());
    require(
        one(
                connection,
                "SELECT count(*) FROM p4_account_collection WHERE account_id=?"
                    + " AND category=? AND collection_id=?",
                accountId,
                entry.category().name(),
                entry.id())
            == 0);
    verifyTargetItems(connection, characterId, entry);
    verifyRegistrations(connection, accountId, entry);
    require(
        exec(
                connection,
                "INSERT INTO p4_account_collection(account_id,category,collection_id)"
                    + " VALUES(?,?,?)",
                accountId,
                entry.category().name(),
                entry.id())
            == 1);
  }

  private static void verifyTargetItems(Connection connection, long characterId, Entry entry)
      throws SQLException {
    if (entry.targetItems().isEmpty()) {
      return;
    }
    StringBuilder sql =
        new StringBuilder(
            "SELECT count(*) FROM character_inventory WHERE character_id=? AND item_id=?"
                + " AND stack_count>0");
    if (hasInventoryColumn(connection, "equipped")) {
      sql.append(" AND equipped=0");
    }
    if (hasInventoryColumn(connection, "slot_index")) {
      sql.append(" AND coalesce(slot_index, 0) >= 0");
    }
    if (hasInventoryColumn(connection, "expire_time")) {
      sql.append(
          " AND (coalesce(expire_time,'')='' OR julianday(expire_time)>julianday('now'))");
    }
    String query = sql.toString();
    for (String itemId : entry.targetItems()) {
      long owned = one(connection, query, characterId, itemId);
      require(owned > 0);
    }
  }

  private static boolean hasInventoryColumn(Connection connection, String columnName)
      throws SQLException {
    try (PreparedStatement ps =
            connection.prepareStatement("PRAGMA table_info(character_inventory)");
        ResultSet rs = ps.executeQuery()) {
      while (rs.next()) {
        if (columnName.equalsIgnoreCase(rs.getString("name"))) {
          return true;
        }
      }
      return false;
    }
  }

  private static void verifyRegistrations(Connection connection, long accountId, Entry entry)
      throws SQLException {
    for (String memberId : entry.registrations()) {
      long present =
          one(
              connection,
              "SELECT count(*) FROM p4_account_collection WHERE account_id=?"
                  + " AND category=? AND collection_id=?",
              accountId,
              entry.category().name(),
              memberId);
      require(present == 1);
    }
  }

  private static boolean tryClaimMilestoneInTxn(
      Connection connection,
      long accountId,
      long characterId,
      Category category,
      MilestoneRule rule,
      long nowSec)
      throws SQLException {
    int inserted =
        exec(
            connection,
            "INSERT OR IGNORE INTO p9_collection_milestone_claim("
                + "account_id,category,milestone_key,threshold_percent,reward_item,reward_count,claimed_at)"
                + " VALUES(?,?,?,?,?,?,?)",
            accountId,
            category.name(),
            rule.milestoneKey(),
            rule.thresholdPercent(),
            rule.rewardItem(),
            rule.rewardCount(),
            nowSec);
    if (inserted == 0) {
      return false;
    }
    exec(
        connection,
        "INSERT INTO p9_goods(owner,item,n) VALUES(?,?,?)"
            + " ON CONFLICT(owner,item) DO UPDATE SET n=n+excluded.n",
        characterId,
        rule.rewardItem(),
        rule.rewardCount());
    return true;
  }

  static CategoryProgress computeProgress(
      Connection connection, String resourceRoot, long accountId, Category category)
      throws SQLException {
    Map<String, Entry> catalog = CollectionPassiveService.catalog(resourceRoot);
    List<Entry> categoryEntries = new ArrayList<>();
    for (Entry entry : catalog.values()) {
      if (entry.category() == category) {
        categoryEntries.add(entry);
      }
    }
    if (categoryEntries.isEmpty()) {
      return new CategoryProgress(category, 0, 0, 0.0);
    }
    Set<String> registered = readRegisteredInCategory(connection, accountId, category);
    int unlocked = 0;
    for (Entry entry : categoryEntries) {
      if (isEntryComplete(entry, registered)) {
        unlocked++;
      }
    }
    double pct = Math.round((unlocked * 10000.0) / categoryEntries.size()) / 100.0;
    return new CategoryProgress(category, unlocked, categoryEntries.size(), pct);
  }

  private static Set<String> readRegisteredInCategory(
      Connection connection, long accountId, Category category) throws SQLException {
    Set<String> ids = new LinkedHashSet<>();
    String sql =
        "SELECT collection_id FROM p4_account_collection WHERE account_id=? AND category=?";
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setLong(1, accountId);
      ps.setString(2, category.name());
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          ids.add(rs.getString(1));
        }
      }
    }
    return ids;
  }

  private static boolean isEntryComplete(Entry entry, Set<String> registeredIds) {
    if (!registeredIds.contains(entry.id())) {
      return false;
    }
    for (String member : entry.registrations()) {
      if (!registeredIds.contains(member)) {
        return false;
      }
    }
    return true;
  }
}
