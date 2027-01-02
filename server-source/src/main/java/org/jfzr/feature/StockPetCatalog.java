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
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.regex.Pattern;
import java.util.function.Predicate;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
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
      int maxPossessionLimit,
      List<PetShopCrests.Cost> crests) {}

  private record ActorProfile(int level, String classId) {}

  /** One view of this connection's actual schema, valid only for the current lookup. */
  private record CatalogLayout(boolean sellItems, boolean itemInfo, boolean shopInfo,
      boolean tabMap, boolean maxPossession, boolean actorColumns, boolean crests) {
    static CatalogLayout read(Connection connection) throws SQLException {
      String sql = """
          SELECT max(name='SellItem'), max(name='ItemInfo'), max(name='ShopInfo'),
                 max(name='inventory_tab_map'),
                 CASE WHEN max(name='SellItem') AND max(name='ShopInfo') AND max(name='ItemInfo')
                      THEN EXISTS (SELECT 1 FROM pragma_table_info('ItemInfo') WHERE name='MaxPossessionLimit')
                      ELSE 0 END,
                 CASE WHEN max(name='ClassInfo') AND max(name='SellItem') AND max(name='ShopInfo') AND max(name='ItemInfo')
                      THEN (SELECT count(*) FROM pragma_table_info('game_character') WHERE name IN ('level','class_id')) = 2
                      ELSE 0 END, max(name='CrestInfo_')
          FROM main.sqlite_master
          WHERE type='table' AND name IN ('SellItem','ItemInfo','ShopInfo','inventory_tab_map','ClassInfo','CrestInfo_')
          """;
      try (var query = connection.createStatement(); var row = query.executeQuery(sql)) {
        row.next(); // Aggregation without GROUP BY returns one row, including on an empty schema.
        return new CatalogLayout(row.getBoolean(1), row.getBoolean(2), row.getBoolean(3),
            row.getBoolean(4), row.getBoolean(5), row.getBoolean(6), row.getBoolean(7));
      }
    }
  }


  static StockActionResult adoptInShop(
      P12WaveStateDao stateDao,
      int characterId,
      int itemHash,
      String visibleNpcId,
      Predicate<String> visibleNpcPredicate,
      long tierAttackPower,
      boolean online) {
    if (!P12StockSaveBridge.isEnabled() || stateDao == null || characterId <= 0) {
      return new StockActionResult(Outcome.NOT_APPLICABLE, 0L, 0L);
    }
    if (!P12EconomyService.enforceRuntimeArbitrageGuard(stateDao)) {
      return new StockActionResult(Outcome.REJECTED, 0L, 0L);
    }
    long nowMillis = System.currentTimeMillis();
    try {
      return stateDao.runAtomic(
          true,
          connection ->
              adoptPet(
                  connection,
                  characterId,
                  itemHash,
                  nowMillis,
                  visibleNpcId,
                  visibleNpcPredicate,
                  tierAttackPower,
                  online));
    } catch (BusinessRejectionException rejected) {
      return new StockActionResult(Outcome.REJECTED, 0L, 0L);
    }
  }

  private static StockActionResult adoptPet(
      Connection connection,
      int character,
      int itemHash,
      long now,
      String visibleNpcId,
      Predicate<String> visibleNpcPredicate,
      long tierAttackPower,
      boolean online)
      throws SQLException {
    if (!P12StockSaveBridge.hasInventoryOwner(connection, character)) {
      return new StockActionResult(Outcome.NOT_APPLICABLE, 0L, 0L);
    }
    List<Integer> allowedShopRowIds =
        StockShopAccess.allowed(connection, visibleNpcId, visibleNpcPredicate, online);
    return adoptPetInTx(
        connection, character, itemHash, now, allowedShopRowIds, tierAttackPower, online);
  }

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
    long[] after = offer.price() == 0
        ? StockLedgerRows.readCharacterWallet(connection, characterId)
        : StockLedgerRows.adjustCharacterWallet(connection, characterId, -offer.price(), 0L);
    var slots = new ArrayList<InventorySlotSync>();
    UnifiedGameLedgerRepository journal = null;
    if (UnifiedGameLedgerRepository.enabled() && StockIdentity.hasIdentityColumns(connection)) {
      journal = new UnifiedGameLedgerRepository(connection, P12InventoryTransformService.OP_SHOP_ADOPT_PET, null);
    }
    for (PetShopCrests.Cost crest : offer.crests()) {
      slots.addAll(PetInventoryCosts.takeShopCrest(connection, characterId, crest, journal));
    }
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
    if (journal != null) {
      StockIdentity.assertWallet(connection, characterId, after[0], after[1]);
      StockIdentity.assertStack(connection, characterId, granted.uid(), offer.itemId(), 1);
      if (offer.price() > 0) {
        journal.consume(characterId, "shop", "GOLD", 0, offer.price(), after[0]);
      }
      journal.grant(
          characterId,
          "shop",
          UnifiedGameLedgerRepository.item(offer.itemId()),
          granted.uid(),
          1,
          1);
    }
    slots.add(new InventorySlotSync(granted.tab(), granted.slot(), 1));
    boolean isJackpot = lifecycleRules.isJackpotGrade(offer.grade());
    return new StockActionResult(
        Outcome.COMMITTED,
        granted.uid(),
        isJackpot ? 1L : 0L,
        List.copyOf(slots));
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
    CatalogLayout layout = CatalogLayout.read(connection);
    if (layout.sellItems()) {
      PetOffer fromStock =
          findInStockShop(
              connection, characterId, itemHash, allowedShopRowIds, tierAttackPower, online, layout);
      if (fromStock != null) {
        return fromStock;
      }
      if (online) {
        throw new BusinessRejectionException("Unregistered pet catalog itemHash: " + itemHash);
      }
    }
    if (online && !layout.tabMap()) {
      throw new BusinessRejectionException("Missing inventory_tab_map for online pet shop");
    }
    if (!online && allowedShopRowIds == null) {
      PetOffer fromContent = OfflinePetOffers.find(connection, itemHash);
      if (fromContent != null) {
        return fromContent;
      }
    }
    throw new BusinessRejectionException("Unregistered pet catalog itemHash: " + itemHash);
  }

  private static PetOffer findInStockShop(
      Connection connection,
      int characterId,
      int itemHash,
      List<Integer> allowedShopRowIds,
      long tierAttackPower,
      boolean online,
      CatalogLayout layout)
      throws SQLException {
    if (!layout.itemInfo() || !layout.shopInfo()) {
      return null;
    }
    boolean hasTabMap = layout.tabMap();
    if (online && !hasTabMap) {
      throw new BusinessRejectionException("Missing inventory_tab_map for online pet shop");
    }
    ActorProfile actor = readActorProfile(connection, characterId, online, layout.actorColumns());
    String tabSelect = hasTabMap ? "m.tab_value" : "0";
    String tabJoin =
        hasTabMap
            ? "JOIN inventory_tab_map m ON m.code = i.InventoryTab AND m.code <> 'PENDING' "
            : "";
    String maxLimitSelect =
        layout.maxPossession() ? "COALESCE(CAST(i.MaxPossessionLimit AS INTEGER), 0)" : "0";
    String shopFilter = buildShopFilterClause(allowedShopRowIds);
    String sql =
        "SELECT i.row_id, i.Id, si.Price_Gold, COALESCE(i.Grade, ''), "
            + tabSelect
            + ", "
            + maxLimitSelect
            + ", si.RequiredLevelRange, si.RequiredTierAttackPowerRange, si.VisibleClassType, si.row_id, si.RequiredKirenosLevel, "
            + PetShopCrests.OTHER_CURRENCY_COLUMNS + " "
            + "FROM SellItem si "
            + "JOIN ShopInfo s ON s.row_id = si.Shop_row_id AND s.IsCanonical = 1 "
            + "JOIN ItemInfo i ON i.Id = si.OutputItemId "
            + tabJoin
            + "WHERE si.RowKind = 'GOODS' "
            + shopFilter
            + "AND i.InventoryTab = 'PET_TAB' "
            + "AND COALESCE(si.RegisterTime, '') = '' "
            + "AND COALESCE(si.UnRegisterTime, '') = '' "
            + "AND COALESCE(si.RequiredGuildLevelRange, '') = '' "
            + "AND NOT EXISTS (SELECT 1 FROM SellItem l "
            + "WHERE l.RowKind = 'LIMIT' AND l.SellItemRef_row_id = si.row_id) "
            + "ORDER BY si.row_id";
    try (PreparedStatement query = connection.prepareStatement(sql)) {
      if (allowedShopRowIds != null) {
        for (int index = 0; index < allowedShopRowIds.size(); index++) {
          query.setInt(index + 1, allowedShopRowIds.get(index));
        }
      }
      try (ResultSet rows = query.executeQuery()) {
        while (rows.next()) {
          long rowId = rows.getLong(1);
          String itemId = rows.getString(2);
          if (itemId == null || itemId.isBlank()) {
            continue;
          }
          if (ItemHash.of(itemId) != itemHash && rowId != itemHash) {
            continue;
          }
          if (!PetShopCrests.supportsOffer(rows)) {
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
          long gold = PetShopCrests.gold(rows.getString(3));
          var crests = layout.crests() ? PetShopCrests.read(connection, rows.getLong(10)) : List.<PetShopCrests.Cost>of();
          if (gold > 0 || !crests.isEmpty()) {
            return new PetOffer(itemId, rowId, gold, grade, targetTab, maxPossessionLimit, crests);
          }
        }
      }
    }
    return null;
  }

  private static String buildShopFilterClause(List<Integer> allowedShopRowIds) {
    if (allowedShopRowIds == null) {
      return "";
    }
    return "AND si.Shop_row_id IN (" + String.join(", ", java.util.Collections.nCopies(allowedShopRowIds.size(), "?")) + ") ";
  }

  private static ActorProfile readActorProfile(
      Connection connection, int characterId, boolean online, boolean hasActorColumns) throws SQLException {
    if (!hasActorColumns) {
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

}
