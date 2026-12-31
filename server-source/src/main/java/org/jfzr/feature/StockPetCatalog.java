/* 【模块职责】按权威商店目录解析宠物领养商品、价格、品质与物品行号。
 * 【上游入口与下游输出】供 StockInventoryTransactions 在写事务内校验 0xAFE6 客户端 itemHash，未登记即拒绝。
 * 【线程模型与不变量】复用外层事务连接只读查询，禁止按任意 itemHash 合成未登记物品或绕过正价校验。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改目录匹配规则后运行 ZenithLedgerRegression 与 P12DeepeningRegression。
 */

package org.jfzr.feature;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.List;
import java.util.regex.Pattern;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.TradeModels;
import org.jfzr.economy.zenith.StockIdentity;
import org.jfzr.economy.zenith.UnifiedGameLedgerRepository;
import org.jfzr.feature.P12StockSaveBridge.InventorySlotSync;
import org.jfzr.feature.P12StockSaveBridge.Outcome;
import org.jfzr.feature.P12StockSaveBridge.StockActionResult;
import org.jfzr.protocol.ItemHash;

final class StockPetCatalog {
  private static final Pattern RANGE = Pattern.compile("\\(\\s*(\\d+)\\s*,\\s*(\\d+)\\s*\\)");

  private StockPetCatalog() {}

  record PetOffer(
      String itemId,
      long itemRowId,
      long price,
      String grade,
      int inventoryTab,
      int maxPossessionLimit) {}

  private record ActorProfile(int level, String classId) {}

  static StockActionResult adoptPetInTx(
      Connection connection,
      int characterId,
      int itemHash,
      long nowMillis,
      List<Integer> allowedShopRowIds,
      long tierAttackPower,
      boolean online)
      throws SQLException {
    return adoptPetInTx(
        connection,
        characterId,
        itemHash,
        nowMillis,
        allowedShopRowIds,
        tierAttackPower,
        online,
        PetAndServantLifecycleService.LifecycleRules.defaultRules());
  }

  static StockActionResult adoptPetInTx(
      Connection connection,
      int characterId,
      int itemHash,
      long nowMillis,
      List<Integer> allowedShopRowIds,
      long tierAttackPower,
      boolean online,
      PetAndServantLifecycleService.LifecycleRules lifecycleRules)
      throws SQLException {
    PetOffer offer =
        resolvePetOfferInTx(
            connection, characterId, itemHash, allowedShopRowIds, tierAttackPower, online);
    long[] after = StockLedgerRows.adjustCharacterWallet(connection, characterId, -offer.price(), 0L);
    StockInventoryTransactions.GrantedItem granted =
        StockInventoryTransactions.grantInventoryItemWithSlotInTx(
            connection,
            characterId,
            offer.itemId(),
            offer.itemRowId(),
            offer.grade(),
            1,
            offer.inventoryTab(),
            offer.maxPossessionLimit());
    long adoptNowSeconds = Math.max(0L, nowMillis / 1000L);
    PetAndServantLifecycleService.ensureSchemaInTx(connection);
    PetAndServantLifecycleService.hatchOrAdoptPetInTx(
        connection,
        characterId,
        granted.uid(),
        offer.itemId(),
        lifecycleRules,
        adoptNowSeconds);
    PetAndServantLifecycleService.registerPetInventoryLinkInTx(
        connection, characterId, granted.uid(), adoptNowSeconds);
    if (UnifiedGameLedgerRepository.enabled() && StockIdentity.hasIdentityColumns(connection)) {
      var journal =
          new UnifiedGameLedgerRepository(
              connection, P12InventoryTransformService.OP_SHOP_ADOPT_PET, null);
      StockIdentity.assertWallet(connection, characterId, after[0], after[1]);
      StockIdentity.assertStack(connection, characterId, granted.uid(), offer.itemId(), 1);
      journal.consume(characterId, "shop", "GOLD", 0, offer.price(), after[0]);
      journal.grant(
          characterId,
          "shop",
          UnifiedGameLedgerRepository.item(offer.itemId()),
          granted.uid(),
          1,
          1);
    }
    boolean isJackpot = lifecycleRules.isJackpotGrade(offer.grade());
    return new StockActionResult(
        Outcome.COMMITTED,
        granted.uid(),
        isJackpot ? 1L : 0L,
        List.of(new InventorySlotSync(granted.tab(), granted.slot(), 1)));
  }

  static PetOffer resolvePetOfferInTx(
      Connection connection,
      int characterId,
      int itemHash,
      List<Integer> allowedShopRowIds,
      long tierAttackPower,
      boolean online)
      throws SQLException {
    if (allowedShopRowIds != null && allowedShopRowIds.isEmpty()) {
      throw new BusinessRejectionException("Empty allowed shop filter for pet catalog");
    }
    if (online && allowedShopRowIds == null) {
      throw new BusinessRejectionException("Missing allowed shop filter for online pet");
    }
    boolean hasSellItemTable = TradeModels.tableExists(connection, "SellItem");
    if (hasSellItemTable) {
      PetOffer fromStock =
          findInStockShop(
              connection, characterId, itemHash, allowedShopRowIds, tierAttackPower, online);
      if (fromStock != null) {
        return fromStock;
      }
      if (online) {
        throw new BusinessRejectionException("Unregistered pet catalog itemHash: " + itemHash);
      }
    }
    if (online && !TradeModels.tableExists(connection, "inventory_tab_map")) {
      throw new BusinessRejectionException("Missing inventory_tab_map for online pet shop");
    }
    if (online || allowedShopRowIds == null) {
      PetOffer fromContent = findInContentShop(connection, characterId, itemHash, allowedShopRowIds, tierAttackPower, online);
      if (fromContent != null) {
        return fromContent;
      }
    }
    throw new BusinessRejectionException("Unregistered pet catalog itemHash: " + itemHash);
  }

  private static boolean hasCanonicalShopTables(Connection connection) throws SQLException {
    return TradeModels.tableExists(connection, "SellItem")
        && TradeModels.tableExists(connection, "ItemInfo")
        && TradeModels.tableExists(connection, "ShopInfo");
  }

  private static PetOffer findInContentShop(
      Connection connection,
      int characterId,
      int itemHash,
      List<Integer> allowedShopRowIds,
      long tierAttackPower,
      boolean online)
      throws SQLException {
    if (allowedShopRowIds != null
        || !TradeModels.tableExists(connection, "p12_content_shop_item")) {
      return null;
    }
    if (allowedShopRowIds != null && allowedShopRowIds.isEmpty()) {
      return null;
    }
    boolean filterByShop = allowedShopRowIds != null;
    if (!canQueryContentShop(connection, filterByShop, online)) {
      return null;
    }
    if (online && !TradeModels.tableExists(connection, "inventory_tab_map")) {
      throw new BusinessRejectionException("Missing inventory_tab_map for online pet shop");
    }
    ActorProfile actor = (online || filterByShop) ? readActorProfile(connection, characterId, online) : null;
    String sql = buildContentShopSql(filterByShop, allowedShopRowIds);
    try (PreparedStatement query = connection.prepareStatement(sql)) {
      bindAllowedShopRowIds(query, allowedShopRowIds);
      try (ResultSet rows = query.executeQuery()) {
        while (rows.next()) {
          PetOffer matched =
              matchContentOfferRow(connection, rows, itemHash, actor, tierAttackPower, online);
          if (matched != null) {
            return matched;
          }
        }
      }
    }
    return null;
  }

  private static boolean canQueryContentShop(
      Connection connection, boolean filterByShop, boolean online) throws SQLException {
    boolean hasShopId = TradeModels.columnExists(connection, "p12_content_shop_item", "shop_id");
    if ((online || filterByShop) && !hasShopId) {
      return false;
    }
    return !filterByShop
        || (TradeModels.tableExists(connection, "ShopInfo")
            && TradeModels.columnExists(connection, "ShopInfo", "Id")
            && TradeModels.columnExists(connection, "ShopInfo", "IsCanonical"));
  }

  private static String buildContentShopSql(
      boolean filterByShop, List<Integer> allowedShopRowIds) {
    if (!filterByShop) {
      return "SELECT c.shop_entry_id, c.output_item_id, c.price, 0 "
          + "FROM p12_content_shop_item c "
          + "WHERE UPPER(c.category) = 'PET' AND c.price > 0 "
          + "ORDER BY c.shop_entry_id";
    }
    return "SELECT c.shop_entry_id, c.output_item_id, c.price, s.row_id "
        + "FROM p12_content_shop_item c "
        + "JOIN ShopInfo s ON s.Id = c.shop_id AND s.IsCanonical = 1 "
        + "WHERE UPPER(c.category) = 'PET' AND c.price > 0 "
        + "AND COALESCE(c.shop_id, '') <> '' "
        + buildShopFilterClause("s.row_id", allowedShopRowIds)
        + "ORDER BY c.shop_entry_id";
  }

  private static PetOffer matchContentOfferRow(
      Connection connection,
      ResultSet rows,
      int itemHash,
      ActorProfile actor,
      long tierAttackPower,
      boolean online)
      throws SQLException {
    String entryId = rows.getString(1);
    String itemId = rows.getString(2);
    long price = rows.getLong(3);
    int shopRowId = rows.getInt(4);
    if (!matchesPetHash(entryId, itemId, itemHash) || price <= 0L) {
      return null;
    }
    if ((online || shopRowId > 0)
        && !isContentOfferEligibleInSellItem(connection, shopRowId, itemId, actor, tierAttackPower)) {
      return null;
    }
    int targetTab = resolveContentPetTab(connection, itemId, online);
    if (targetTab < 0) {
      return null;
    }
    String grade = resolveItemGrade(connection, itemId);
    long rowId = resolveItemRowId(connection, itemId, itemHash);
    int maxPossessionLimit = resolveMaxPossessionLimit(connection, itemId);
    return new PetOffer(itemId, rowId, price, grade, targetTab, maxPossessionLimit);
  }

  private static boolean isContentOfferEligibleInSellItem(
      Connection connection,
      int shopRowId,
      String itemId,
      ActorProfile actor,
      long tierAttackPower)
      throws SQLException {
    if (shopRowId <= 0 || !hasSellItemEligibilityColumns(connection)) {
      return true;
    }
    String sql =
        "SELECT RequiredLevelRange, RequiredTierAttackPowerRange, VisibleClassType "
            + "FROM SellItem "
            + "WHERE RowKind = 'GOODS' AND Shop_row_id = ? AND OutputItemId = ? "
            + "ORDER BY row_id";
    try (PreparedStatement query = connection.prepareStatement(sql)) {
      query.setInt(1, shopRowId);
      query.setString(2, itemId);
      try (ResultSet rows = query.executeQuery()) {
        boolean foundAny = false;
        while (rows.next()) {
          foundAny = true;
          if (isOfferEligibleForActor(
              actor, tierAttackPower, rows.getString(1), rows.getString(2), rows.getString(3))) {
            return true;
          }
        }
        return !foundAny;
      }
    }
  }

  private static boolean hasSellItemEligibilityColumns(Connection connection) throws SQLException {
    return TradeModels.tableExists(connection, "SellItem")
        && TradeModels.columnExists(connection, "SellItem", "Shop_row_id")
        && TradeModels.columnExists(connection, "SellItem", "RequiredLevelRange")
        && TradeModels.columnExists(connection, "SellItem", "RequiredTierAttackPowerRange")
        && TradeModels.columnExists(connection, "SellItem", "VisibleClassType");
  }

  private static PetOffer findInStockShop(
      Connection connection,
      int characterId,
      int itemHash,
      List<Integer> allowedShopRowIds,
      long tierAttackPower,
      boolean online)
      throws SQLException {
    if (allowedShopRowIds != null && allowedShopRowIds.isEmpty()) {
      return null;
    }
    if (!TradeModels.tableExists(connection, "SellItem")
        || !TradeModels.tableExists(connection, "ItemInfo")
        || !TradeModels.tableExists(connection, "ShopInfo")) {
      return null;
    }
    boolean hasTabMap = TradeModels.tableExists(connection, "inventory_tab_map");
    if (online && !hasTabMap) {
      throw new BusinessRejectionException("Missing inventory_tab_map for online pet shop");
    }
    boolean hasMaxPossession =
        TradeModels.columnExists(connection, "ItemInfo", "MaxPossessionLimit");
    ActorProfile actor = readActorProfile(connection, characterId, online);
    String tabSelect = hasTabMap ? "m.tab_value" : "0";
    String tabJoin =
        hasTabMap
            ? "JOIN inventory_tab_map m ON m.code = i.InventoryTab AND m.code <> 'PENDING' "
            : "";
    String maxLimitSelect =
        hasMaxPossession ? "COALESCE(CAST(i.MaxPossessionLimit AS INTEGER), 0)" : "0";
    String shopFilter = buildShopFilterClause("si.Shop_row_id", allowedShopRowIds);
    String sql =
        "SELECT i.row_id, i.Id, CAST(si.Price_Gold AS INTEGER), COALESCE(i.Grade, ''), "
            + tabSelect
            + ", "
            + maxLimitSelect
            + ", si.RequiredLevelRange, si.RequiredTierAttackPowerRange, si.VisibleClassType "
            + "FROM SellItem si "
            + "JOIN ShopInfo s ON s.row_id = si.Shop_row_id AND s.IsCanonical = 1 "
            + "JOIN ItemInfo i ON i.Id = si.OutputItemId "
            + tabJoin
            + "WHERE si.RowKind = 'GOODS' "
            + shopFilter
            + "AND CAST(si.Price_Gold AS INTEGER) > 0 "
            + "AND i.InventoryTab = 'PET_TAB' "
            + "AND COALESCE(si.RegisterTime, '') = '' "
            + "AND COALESCE(si.UnRegisterTime, '') = '' "
            + "AND COALESCE(si.RequiredGuildLevelRange, '') = '' "
            + "AND COALESCE(CAST(si.RequiredKirenosLevel AS INTEGER), 0) = 0 "
            + "AND NOT EXISTS (SELECT 1 FROM SellItem l "
            + "WHERE l.RowKind = 'LIMIT' AND l.SellItemRef_row_id = si.row_id) "
            + "AND COALESCE(CAST(si.Price_FriendPoint AS INTEGER), 0) = 0 "
            + "AND COALESCE(CAST(si.Price_GuildCoin AS INTEGER), 0) = 0 "
            + "AND COALESCE(CAST(si.Price_ImprintingCoin AS INTEGER), 0) = 0 "
            + "AND COALESCE(CAST(si.Price_WarPoint AS INTEGER), 0) = 0 "
            + "AND COALESCE(CAST(si.Price_MemberSiegeCoin AS INTEGER), 0) = 0 "
            + "AND COALESCE(CAST(si.Price_DestinyPoint AS INTEGER), 0) = 0 "
            + "AND COALESCE(CAST(si.Price_MentorPoint AS INTEGER), 0) = 0 "
            + "AND COALESCE(CAST(si.Price_MenteePoint AS INTEGER), 0) = 0 "
            + "AND COALESCE(CAST(si.Price_Mileage AS INTEGER), 0) = 0 "
            + "ORDER BY si.row_id";
    try (PreparedStatement query = connection.prepareStatement(sql)) {
      if (allowedShopRowIds != null && !allowedShopRowIds.isEmpty()) {
        for (int index = 0; index < allowedShopRowIds.size(); index++) {
          query.setInt(index + 1, allowedShopRowIds.get(index));
        }
      }
      try (ResultSet rows = query.executeQuery()) {
        while (rows.next()) {
          long rowId = rows.getLong(1);
          String itemId = rows.getString(2);
          long price = rows.getLong(3);
          if (itemId == null || itemId.isBlank() || price <= 0L) {
            continue;
          }
          if (ItemHash.of(itemId) != itemHash && rowId != itemHash) {
            continue;
          }
          String levelRange = rows.getString(7);
          String tierRange = rows.getString(8);
          String visibleClasses = rows.getString(9);
          if (!isOfferEligibleForActor(actor, tierAttackPower, levelRange, tierRange, visibleClasses)) {
            continue;
          }
          String rawGrade = rows.getString(4);
          String grade = rawGrade != null && !rawGrade.isBlank() ? rawGrade : "RARE";
          int targetTab = rows.getInt(5);
          int maxPossessionLimit = Math.max(0, rows.getInt(6));
          return new PetOffer(itemId, rowId, price, grade, targetTab, maxPossessionLimit);
        }
      }
    }
    return null;
  }

  private static String buildShopFilterClause(String column, List<Integer> allowedShopRowIds) {
    if (allowedShopRowIds == null) {
      return "";
    }
    if (allowedShopRowIds.isEmpty()) {
      return "AND 1 = 0 ";
    }
    StringBuilder clause = new StringBuilder("AND si.Shop_row_id IN (");
    for (int index = 0; index < allowedShopRowIds.size(); index++) {
      if (index > 0) {
        clause.append(", ");
      }
      clause.append('?');
    }
    clause.append(") ");
    return clause.toString();
  }

  private static void bindAllowedShopRowIds(
      PreparedStatement query, List<Integer> allowedShopRowIds) throws SQLException {
    if (allowedShopRowIds == null) {
      return;
    }
    for (int index = 0; index < allowedShopRowIds.size(); index++) {
      query.setInt(index + 1, allowedShopRowIds.get(index));
    }
  }

  private static ActorProfile readActorProfile(
      Connection connection, int characterId, boolean online) throws SQLException {
    boolean hasClassInfo = TradeModels.tableExists(connection, "ClassInfo");
    boolean hasLevel = TradeModels.columnExists(connection, "game_character", "level");
    boolean hasClassId = TradeModels.columnExists(connection, "game_character", "class_id");
    if (!hasClassInfo || !hasLevel || !hasClassId) {
      if (online) {
        throw new BusinessRejectionException("Missing character level or ClassInfo for pet shop");
      }
      return null;
    }
    String sql =
        "SELECT ch.level, ci.Id FROM game_character ch "
            + "JOIN ClassInfo ci ON CAST(ci.ClassType AS INTEGER) = ch.class_id "
            + "WHERE ch.id = ? ORDER BY ci.row_id LIMIT 1";
    try (PreparedStatement query = connection.prepareStatement(sql)) {
      query.setInt(1, characterId);
      try (ResultSet rows = query.executeQuery()) {
        if (!rows.next()) {
          throw new BusinessRejectionException("Missing character class profile: " + characterId);
        }
        return new ActorProfile(rows.getInt(1), rows.getString(2));
      }
    }
  }

  private static boolean isOfferEligibleForActor(
      ActorProfile actor,
      long tierAttackPower,
      String levelRange,
      String tierRange,
      String visibleClasses) {
    if (actor == null) {
      return (levelRange == null || levelRange.isBlank())
          && (tierRange == null || tierRange.isBlank())
          && (visibleClasses == null || visibleClasses.isBlank());
    }
    return inRange(levelRange, actor.level())
        && inRange(tierRange, tierAttackPower)
        && visibleToClass(visibleClasses, actor.classId());
  }

  private static boolean inRange(String range, long value) {
    if (range == null || range.isBlank()) {
      return true;
    }
    var matcher = RANGE.matcher(range);
    return matcher.matches()
        && value >= Long.parseLong(matcher.group(1))
        && value <= Long.parseLong(matcher.group(2));
  }

  private static boolean visibleToClass(String classes, String characterClass) {
    if (classes == null || classes.isBlank()) {
      return true;
    }
    if (characterClass == null || characterClass.isBlank()) {
      return false;
    }
    return Arrays.asList(classes.split("\\|")).contains(characterClass);
  }

  private static int resolveContentPetTab(Connection connection, String itemId, boolean online)
      throws SQLException {
    if (!TradeModels.tableExists(connection, "inventory_tab_map")) {
      if (online) {
        throw new BusinessRejectionException("Missing inventory_tab_map for online pet shop");
      }
      return 0;
    }
    if (TradeModels.tableExists(connection, "ItemInfo") && hasItemInfoRow(connection, itemId)) {
      String tabClause = online ? " AND i.InventoryTab = 'PET_TAB'" : "";
      String sql =
          "SELECT m.tab_value FROM ItemInfo i "
              + "JOIN inventory_tab_map m ON m.code = i.InventoryTab AND m.code <> 'PENDING' "
              + "WHERE i.Id = ?"
              + tabClause
              + " ORDER BY i.row_id LIMIT 1";
      try (PreparedStatement query = connection.prepareStatement(sql)) {
        query.setString(1, itemId);
        try (ResultSet rows = query.executeQuery()) {
          if (rows.next()) {
            return rows.getInt(1);
          }
          if (online) {
            return -1;
          }
          throw new BusinessRejectionException("Unmapped inventory tab for pet item: " + itemId);
        }
      }
    }
    String petTabSql =
        "SELECT tab_value FROM inventory_tab_map "
            + "WHERE code = 'PET_TAB' AND code <> 'PENDING' LIMIT 1";
    try (PreparedStatement query = connection.prepareStatement(petTabSql);
        ResultSet rows = query.executeQuery()) {
      if (rows.next()) {
        return rows.getInt(1);
      }
      if (online) {
        throw new BusinessRejectionException("Missing PET_TAB mapping for online pet shop");
      }
      return 0;
    }
  }

  private static boolean hasItemInfoRow(Connection connection, String itemId) throws SQLException {
    String sql = "SELECT 1 FROM ItemInfo WHERE Id = ? LIMIT 1";
    try (PreparedStatement query = connection.prepareStatement(sql)) {
      query.setString(1, itemId);
      try (ResultSet rows = query.executeQuery()) {
        return rows.next();
      }
    }
  }

  private static int resolveMaxPossessionLimit(Connection connection, String itemId)
      throws SQLException {
    if (!TradeModels.tableExists(connection, "ItemInfo")
        || !TradeModels.columnExists(connection, "ItemInfo", "MaxPossessionLimit")) {
      return 0;
    }
    String sql =
        "SELECT COALESCE(CAST(MaxPossessionLimit AS INTEGER), 0) "
            + "FROM ItemInfo WHERE Id = ? ORDER BY row_id LIMIT 1";
    try (PreparedStatement query = connection.prepareStatement(sql)) {
      query.setString(1, itemId);
      try (ResultSet rows = query.executeQuery()) {
        return rows.next() ? Math.max(0, rows.getInt(1)) : 0;
      }
    }
  }

  private static boolean matchesPetHash(String entryId, String itemId, int itemHash) {
    if (itemId == null || itemId.isBlank()) {
      return false;
    }
    if (ItemHash.of(itemId) == itemHash || itemId.equals("P12_Pet_" + itemHash)) {
      return true;
    }
    if (entryId == null || entryId.isBlank()) {
      return false;
    }
    return entryId.equals(Integer.toString(itemHash)) || entryId.equals("pet:" + itemHash);
  }

  private static String resolveItemGrade(Connection connection, String itemId) throws SQLException {
    if (TradeModels.tableExists(connection, "p12_content_item_price")) {
      String sql = "SELECT grade FROM p12_content_item_price WHERE item_id = ? LIMIT 1";
      String grade = querySingleText(connection, sql, itemId);
      if (grade != null && !grade.isBlank()) {
        return grade;
      }
    }
    if (TradeModels.tableExists(connection, "ItemInfo")) {
      String sql = "SELECT Grade FROM ItemInfo WHERE Id = ? LIMIT 1";
      String grade = querySingleText(connection, sql, itemId);
      if (grade != null && !grade.isBlank()) {
        return grade;
      }
    }
    return "RARE";
  }

  private static long resolveItemRowId(Connection connection, String itemId, int fallbackHash)
      throws SQLException {
    if (!TradeModels.tableExists(connection, "ItemInfo")) {
      return fallbackHash;
    }
    String sql = "SELECT row_id FROM ItemInfo WHERE Id = ? LIMIT 1";
    try (PreparedStatement query = connection.prepareStatement(sql)) {
      query.setString(1, itemId);
      try (ResultSet rows = query.executeQuery()) {
        return rows.next() ? rows.getLong(1) : fallbackHash;
      }
    }
  }

  private static String querySingleText(Connection connection, String sql, String param)
      throws SQLException {
    try (PreparedStatement query = connection.prepareStatement(sql)) {
      query.setString(1, param);
      try (ResultSet rows = query.executeQuery()) {
        return rows.next() ? rows.getString(1) : null;
      }
    }
  }
}
