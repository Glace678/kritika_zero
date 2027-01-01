// 【模块职责】基于只读 ItemInfo 与 CrestCatalogue 解析 0xB7E4 纹章制作配方并预校验消耗品分页容量。
// 【上游入口与下游输出】L013CrestMakeHandler 传入连接与资源根；输出合法产物模板与材料需求，不改表。
// 【线程模型与不变量】在调用方写事务内只读查询；非法配方、未收录纹章或满包均在扣材前拒绝。
// 【安全修改指南】变更品阶耗材或槽位判定后运行 L013CrestMakeClosureTest 核对多配方与满包回滚。
package org.jfzr.expansion.l013;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import org.jfzr.data.dao.InventoryCapacityDao;
import org.jfzr.data.dao.RewardInventory;
import org.jfzr.economy.TradeModels;
import org.jfzr.feature.CollectionPassiveService;
import org.jfzr.feature.CollectionPassiveService.Category;
import org.jfzr.util.InventoryTabIndex;

final class L013CrestRecipeResolver {
  static final int CONSUME_TAB = InventoryTabIndex.of("CONSUME_TAB");

  private static final String CANDIDATE_SQL = """
      SELECT i.row_id, i.Id, i.UsableInfo_Params_value, COALESCE(i.Grade, ''),
             CAST(i.MaxStackCount AS INTEGER), COALESCE(i.MaxPossessionLimit, 0)
      FROM ItemInfo i
      JOIN inventory_tab_map m ON m.code = i.InventoryTab AND m.code <> 'PENDING'
      WHERE i.InventoryTab = 'CONSUME_TAB'
        AND i.UsableInfo_UseEffect = 'REGISTER_CREST'
        AND i.UsableInfo_Params_key = 'CrestId'
        AND i.MaxStackCount NOT GLOB '*[^0-9]*'
        AND length(i.MaxStackCount) BETWEEN 1 AND 10
        AND CAST(i.MaxStackCount AS INTEGER) > 0
      ORDER BY i.row_id
      """;

  private static final String SPECIFIC_MAKER_SQL = """
      SELECT UsableInfo_Params_value FROM ItemInfo
      WHERE Id = ? AND UsableInfo_UseEffect = 'MAKE_SPECIFIC_CREST'
        AND UsableInfo_Params_key = 'CrestId'
      ORDER BY row_id LIMIT 1
      """;

  private static final String ITEM_GRADE_SQL =
      "SELECT COALESCE(Grade, '') FROM ItemInfo WHERE Id = ? ORDER BY row_id LIMIT 1";

  private static final String ACCOUNT_CRESTS_SQL =
      "SELECT collection_id FROM p4_account_collection WHERE account_id = ? AND category = 'CREST'";

  record ResolvedRecipe(
      String productItemId,
      long productRowId,
      String crestId,
      String grade,
      int maxStack,
      int maxPossession,
      int normalRequired,
      int advancedRequired) {}

  private L013CrestRecipeResolver() {}

  static ResolvedRecipe resolve(
      Connection connection,
      String resourceRoot,
      long accountId,
      String recipeId,
      String targetGrade,
      String normalItemId,
      String advancedItemId)
      throws SQLException {
    Set<String> validCrests = catalogueCrests(resourceRoot);
    if (validCrests.isEmpty()) {
      throw new IllegalArgumentException("Crest catalogue unavailable");
    }
    List<ResolvedRecipe> candidates = loadCandidates(connection, validCrests);
    if (candidates.isEmpty()) {
      throw new IllegalArgumentException("No authoritative REGISTER_CREST definitions");
    }
    String normalizedRecipe = trimToEmpty(recipeId);
    String normalizedGrade = trimToEmpty(targetGrade);
    if (!normalizedRecipe.isEmpty()) {
      return resolveExplicit(connection, candidates, normalizedRecipe, normalizedGrade);
    }
    return resolveByGrade(
        connection, candidates, accountId, normalizedGrade, normalItemId, advancedItemId);
  }

  static void ensureConsumeCapacity(Connection connection, long characterId, ResolvedRecipe recipe)
      throws Exception {
    if (recipe.maxPossession() > 0) {
      long held = RewardInventory.totalCount(connection, characterId, recipe.productItemId());
      if (Math.addExact(held, 1L) > recipe.maxPossession()) {
        throw new RewardInventory.Full();
      }
    }
    int capacity = InventoryCapacityDao.capacity(connection, characterId, CONSUME_TAB);
    if (capacity <= 0) {
      throw new RewardInventory.Full();
    }
    if (hasStackableSlot(connection, characterId, recipe, capacity)) {
      return;
    }
    if (!hasFreeConsumeSlot(connection, characterId, capacity)) {
      throw new RewardInventory.Full();
    }
  }

  private static Set<String> catalogueCrests(String resourceRoot) {
    Set<String> valid = new LinkedHashSet<>();
    for (var entry : CollectionPassiveService.catalog(resourceRoot).values()) {
      if (entry.category() == Category.CREST) {
        valid.addAll(entry.registrations());
      }
    }
    return valid;
  }

  private static List<ResolvedRecipe> loadCandidates(
      Connection connection, Set<String> validCrests) throws SQLException {
    List<ResolvedRecipe> out = new ArrayList<>();
    try (PreparedStatement stmt = connection.prepareStatement(CANDIDATE_SQL);
        ResultSet rows = stmt.executeQuery()) {
      while (rows.next()) {
        String crestId = trimToEmpty(rows.getString(3));
        if (!validCrests.contains(crestId)) {
          continue;
        }
        String grade = trimToEmpty(rows.getString(4));
        int[] cost = growthCostForGrade(grade);
        out.add(
            new ResolvedRecipe(
                rows.getString(2),
                rows.getLong(1),
                crestId,
                grade,
                rows.getInt(5),
                rows.getInt(6),
                cost[0],
                cost[1]));
      }
    }
    return out;
  }

  private static ResolvedRecipe resolveExplicit(
      Connection connection,
      List<ResolvedRecipe> candidates,
      String recipeId,
      String targetGrade)
      throws SQLException {
    String mappedCrest = lookupSpecificMakerCrest(connection, recipeId);
    for (ResolvedRecipe candidate : candidates) {
      boolean idMatch =
          candidate.productItemId().equals(recipeId)
              || candidate.crestId().equals(recipeId)
              || (!mappedCrest.isEmpty() && candidate.crestId().equals(mappedCrest));
      if (!idMatch) {
        continue;
      }
      if (!targetGrade.isEmpty() && !candidate.grade().equalsIgnoreCase(targetGrade)) {
        throw new IllegalArgumentException("Recipe grade mismatch: " + recipeId);
      }
      return candidate;
    }
    throw new IllegalArgumentException("Unknown or uncatalogued crest recipe: " + recipeId);
  }

  private static ResolvedRecipe resolveByGrade(
      Connection connection,
      List<ResolvedRecipe> candidates,
      long accountId,
      String requestedGrade,
      String normalItemId,
      String advancedItemId)
      throws SQLException {
    List<ResolvedRecipe> pool = filterPoolByGrade(
        connection, candidates, requestedGrade, normalItemId, advancedItemId);
    Set<String> registered = registeredCrests(connection, accountId);
    for (ResolvedRecipe candidate : pool) {
      if (!registered.contains(candidate.crestId())) {
        return candidate;
      }
    }
    return pool.getFirst();
  }

  private static List<ResolvedRecipe> filterPoolByGrade(
      Connection connection,
      List<ResolvedRecipe> candidates,
      String requestedGrade,
      String normalItemId,
      String advancedItemId)
      throws SQLException {
    String inferred = inferMaterialGrade(connection, normalItemId, advancedItemId);
    String targetGrade = requestedGrade.isEmpty() ? inferred : requestedGrade;
    if (!requestedGrade.isEmpty() && !requestedGrade.equalsIgnoreCase(inferred)) {
      throw new IllegalArgumentException(
          "Requested grade mismatch with materials: " + requestedGrade + " vs " + inferred);
    }
    if (targetGrade.isEmpty()) {
      throw new IllegalArgumentException("No crest recipe candidate for grade: ");
    }
    List<ResolvedRecipe> matched = filterByGrade(candidates, targetGrade);
    if (matched.isEmpty()) {
      throw new IllegalArgumentException("No crest recipe candidate for grade: " + targetGrade);
    }
    return matched;
  }

  private static List<ResolvedRecipe> filterByGrade(
      List<ResolvedRecipe> candidates, String grade) {
    List<ResolvedRecipe> matched = new ArrayList<>();
    for (ResolvedRecipe candidate : candidates) {
      if (candidate.grade().equalsIgnoreCase(grade)) {
        matched.add(candidate);
      }
    }
    return matched;
  }

  private static String inferMaterialGrade(
      Connection connection, String normalItemId, String advancedItemId) throws SQLException {
    String normalGrade = queryItemGrade(connection, normalItemId);
    String advancedGrade = queryItemGrade(connection, advancedItemId);
    if (normalGrade.isEmpty() || advancedGrade.isEmpty()) {
      throw new IllegalArgumentException(
          "Missing material grade: normal=" + normalItemId + ", advanced=" + advancedItemId);
    }
    if (!normalGrade.equalsIgnoreCase(advancedGrade)) {
      throw new IllegalArgumentException(
          "Incompatible material grades: " + normalGrade + " vs " + advancedGrade);
    }
    return advancedGrade;
  }

  private static String queryItemGrade(Connection connection, String itemId) throws SQLException {
    try (PreparedStatement stmt = connection.prepareStatement(ITEM_GRADE_SQL)) {
      stmt.setString(1, itemId);
      try (ResultSet rows = stmt.executeQuery()) {
        return rows.next() ? trimToEmpty(rows.getString(1)) : "";
      }
    }
  }

  private static String lookupSpecificMakerCrest(Connection connection, String recipeId)
      throws SQLException {
    try (PreparedStatement stmt = connection.prepareStatement(SPECIFIC_MAKER_SQL)) {
      stmt.setString(1, recipeId);
      try (ResultSet rows = stmt.executeQuery()) {
        return rows.next() ? trimToEmpty(rows.getString(1)) : "";
      }
    }
  }

  private static Set<String> registeredCrests(Connection connection, long accountId)
      throws SQLException {
    Set<String> registered = new HashSet<>();
    if (accountId <= 0) {
      return registered;
    }
    try (PreparedStatement stmt = connection.prepareStatement(ACCOUNT_CRESTS_SQL)) {
      stmt.setLong(1, accountId);
      try (ResultSet rows = stmt.executeQuery()) {
        while (rows.next()) {
          registered.add(rows.getString(1));
        }
      }
    }
    return registered;
  }

  private static boolean hasStackableSlot(
      Connection connection, long characterId, ResolvedRecipe recipe, int capacity)
      throws Exception {
    if (recipe.maxStack() <= 1) {
      return false;
    }
    String expiryGuard = TradeModels.columnExists(connection, "character_inventory", "expire_time")
        ? " AND coalesce(ci.expire_time,'')=''"
        : "";
    String gradeExpr = TradeModels.columnExists(connection, "character_inventory", "grade")
        ? "COALESCE(ci.grade,'')"
        : "''";
    String enhanceGuard = TradeModels.columnExists(connection, "character_inventory", "enhance_level")
        ? " AND COALESCE(ci.enhance_level,0)=0"
        : "";
    String sql = "SELECT ci.stack_count, ci.option_choice, " + gradeExpr
        + " FROM character_inventory ci WHERE ci.character_id=? AND ci.tab=? AND ci.item_id=?"
        + " AND ci.equipped=0 AND ci.slot_index>=0 AND ci.slot_index<?"
        + " AND ci.stack_count>0 AND ci.stack_count<?"
        + expiryGuard + enhanceGuard;
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setLong(1, characterId);
      stmt.setInt(2, CONSUME_TAB);
      stmt.setString(3, recipe.productItemId());
      stmt.setInt(4, capacity);
      stmt.setInt(5, recipe.maxStack());
      try (ResultSet rows = stmt.executeQuery()) {
        return matchesTopUpRow(rows, recipe.grade());
      }
    }
  }

  private static boolean matchesTopUpRow(ResultSet rows, String expectedGrade) throws SQLException {
    while (rows.next()) {
      String optionChoice = rows.getString(2);
      String rowGrade = trimToEmpty(rows.getString(3));
      boolean blankOption = optionChoice == null || optionChoice.isBlank();
      boolean gradeMatches = rowGrade.isEmpty() || rowGrade.equalsIgnoreCase(expectedGrade);
      if (blankOption && gradeMatches) {
        return true;
      }
    }
    return false;
  }

  private static boolean hasFreeConsumeSlot(Connection connection, long characterId, int capacity)
      throws SQLException {
    Set<Integer> occupied = new HashSet<>();
    String sql =
        "SELECT slot_index FROM character_inventory WHERE character_id=? AND tab=? AND equipped=0";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setLong(1, characterId);
      stmt.setInt(2, CONSUME_TAB);
      try (ResultSet rows = stmt.executeQuery()) {
        while (rows.next()) {
          occupied.add(rows.getInt(1));
        }
      }
    }
    for (int slot = 0; slot < capacity; slot++) {
      if (!occupied.contains(slot)) {
        return true;
      }
    }
    return false;
  }

  static int[] growthCostForGrade(String grade) {
    String upper = trimToEmpty(grade).toUpperCase(Locale.ROOT);
    return switch (upper) {
      case "LEGEND", "EPIC", "MYTH", "MYTHIC" -> new int[] {2, 2};
      case "HIGH", "RARE", "UNIQUE" -> new int[] {1, 2};
      default -> new int[] {1, 1};
    };
  }

  private static String trimToEmpty(String raw) {
    return raw == null ? "" : raw.trim();
  }
}
