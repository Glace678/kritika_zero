// 【模块职责】执行村庄 NPC 商铺的原生购买和出售。
// 【上游入口与下游输出】GameHandler 分发，按 FixedNpcInfo 和 ShopInfo 等核对商品；发布余额、库存及交易回执。
// 【线程模型与不变量】购买前核对商铺资格，交易与库存按角色提交，回执不充当支付凭据。
// 【安全修改指南（供人类与轻量 AI 阅读）】测试禁售品、库存边界和金币不足，保留实际结算的库存读回。

package org.jfzr.game;

import java.sql.*;
import java.util.*;
import java.util.regex.Pattern;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12ContentCatalogDao;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.data.dao.RewardInventory;
import org.jfzr.economy.MerchantRecoveryVault;
import org.jfzr.economy.TradeModels;
import org.jfzr.economy.zenith.StockIdentity;
import org.jfzr.economy.zenith.TownPurchaseJournal;
import org.jfzr.economy.zenith.TownStackSaleJournal;
import org.jfzr.economy.zenith.UnifiedGameLedgerRepository;
import org.jfzr.feature.*;
import org.jfzr.protocol.*;
import org.jfzr.session.Session;

/** Ordinary local NPCs, normal gold offers only; special currencies/limited events fail closed. */
public final class TownShopSync {
  private static final Pattern RANGE = Pattern.compile("\\(\\s*(\\d+)\\s*,\\s*(\\d+)\\s*\\)");

  static boolean in(String range, long n) {
    if (range == null || range.isBlank()) {
      return true;
    }
    var matcher = RANGE.matcher(range);
    return matcher.matches()
        && n >= Long.parseLong(matcher.group(1))
        && n <= Long.parseLong(matcher.group(2));
  }

  record Result(long gold, List<FeatureDb.InventoryChange> additions, int tab, int slot) {}

  /**
   * Service entry for an already authenticated server owner and a server-resolved village vendor.
   */
  public static long sell(Database db, long owner, String vendor, int tab, int slot, int count)
      throws Exception {
    return trade(db, owner, 0d, vendor, false, tab, slot, count).gold();
  }

  /** Normal purchase for an authenticated role and the server-resolved local merchant. */
  static Result buy(Database db, long owner, double tier, String vendor, int offer, int quantity)
      throws Exception {
    return trade(db, owner, tier, vendor, true, offer, 0, quantity);
  }

  private static Result trade(
      Database db, long id, double tier, String vendor, boolean buy, int a, int b, int n)
      throws Exception {
    if (n < 1 || n > 1000) {
      throw new IllegalArgumentException("Unsupported trade quantity");
    }

    try (var connection = db.open();
        var tx = connection.createStatement()) {
      return tradeInConnection(connection, tx, db, id, tier, vendor, buy, a, b, n);
    }
  }

  // Keep reservation, settlement and failure cleanup in one lexical scope, before resources close.
  private static Result tradeInConnection(
      Connection connection,
      Statement tx,
      Database db,
      long id,
      double tier,
      String vendor,
      boolean buy,
      int a,
      int b,
      int n)
      throws Exception {
    tx.execute("BEGIN IMMEDIATE");
    try {
      if (!P12EconomyService.enforceRuntimeArbitrageGuard(new P12WaveStateDao(db))) {
        throw new BusinessRejectionException("Runtime shop arbitrage guard active");
      }
      ShopActor actor = readShopActor(connection, id);
      int shop = readCanonicalShop(connection, vendor);
      long wallet = actor.gold();
      List<FeatureDb.InventoryChange> add = List.of();
      int units = 0;
      Sale sale = null;
      if (buy) {
        Purchase purchase =
            purchaseOffer(
                connection, id, shop, a, n, tier, wallet, actor.level(), actor.classId());
        wallet = purchase.gold();
        add = purchase.additions();
        units = purchase.units();
      } else {
        sale = sellInventorySlot(connection, db, id, vendor, a, b, n, wallet);
        wallet = sale.gold();
      }
      updateShopWallet(connection, id, wallet);
      if (buy && UnifiedGameLedgerRepository.enabled()
          && StockIdentity.hasIdentityColumns(connection)) {
        TownPurchaseJournal.record(connection,
            new TownPurchaseJournal.Receipt(id, actor.gold(), wallet, actor.dia(), units, add));
      }
      if (sale != null && sale.journal() != null) {
        sale.journal().record(connection, sale.ticket(), vendor, actor.gold(), wallet, actor.dia());
      }
      tx.execute("COMMIT");
      return new Result(wallet, add, a, b);
    } catch (Exception | Error failure) {
      rollbackShopTrade(tx, failure);
      throw failure;
    }
  }

  private static void rollbackShopTrade(Statement tx, Throwable failure) {
    try {
      tx.execute("ROLLBACK");
    } catch (SQLException rollback) {
      failure.addSuppressed(rollback);
    }
  }

  private static void updateShopWallet(Connection connection, long owner, long gold) throws SQLException {
    try (var update = connection.prepareStatement("UPDATE game_character SET gold=? WHERE id=?")) {
      update.setLong(1, gold);
      update.setLong(2, owner);
      if (update.executeUpdate() != 1) {
        throw new IllegalStateException("Lost shop owner");
      }
    }
  }

  private record ShopActor(long gold, int level, String classId, long dia) {}

  private record Purchase(long gold, List<FeatureDb.InventoryChange> additions, int units) {}

  private static ShopActor readShopActor(Connection connection, long id) throws SQLException {
    try (var findGameCharacter =
        connection.prepareStatement(
            "SELECT ch.gold,ch.level,ci.Id,ch.dia FROM game_character ch JOIN ClassInfo ci ON"
                + " CAST(ci.ClassType AS INTEGER)=ch.class_id WHERE ch.id=? ORDER BY ci.row_id"
                + " LIMIT 1")) {
      findGameCharacter.setLong(1, id);
      try (var rows = findGameCharacter.executeQuery()) {
        if (!rows.next()) {
          throw new IllegalArgumentException("missing role");
        }
        return new ShopActor(rows.getLong(1), rows.getInt(2), rows.getString(3), rows.getLong(4));
      }
    }
  }

  private static int readCanonicalShop(Connection connection, String vendor) throws SQLException {
    try (var findFixedNpcInfo =
        connection.prepareStatement(
            "SELECT f.Shop_row_id FROM FixedNpcInfo f JOIN ShopInfo i ON i.row_id=f.Shop_row_id"
                + " WHERE f.Id=? AND f.Shop_table='ShopInfo' AND i.IsCanonical=1 ORDER BY"
                + " f.row_id LIMIT 1")) {
      findFixedNpcInfo.setString(1, vendor);
      try (var currentRows = findFixedNpcInfo.executeQuery()) {
        if (!currentRows.next()) {
          throw new IllegalArgumentException("No shop in this town");
        }
        return currentRows.getInt(1);
      }
    }
  }

  private record GoldOffer(String item, long unitPrice, int stack) {}

  // The town merchant takes gold only. Every other listed currency and linked limit remains binding.
  private static final String GOLD_OFFER_SQL = """
      SELECT si.OutputItemId, CAST(si.Price_Gold AS INTEGER),
             COALESCE(NULLIF(CAST(si.OutputItemStackCount AS INTEGER),0),1),
             si.RequiredLevelRange, si.RequiredTierAttackPowerRange, si.VisibleClassType
        FROM SellItem si
       WHERE si.RowKind='GOODS' AND si.Shop_row_id=? AND CAST(si.Id AS INTEGER)=?
         AND CAST(si.Price_Gold AS INTEGER)>0
         AND COALESCE(si.RegisterTime,'')='' AND COALESCE(si.UnRegisterTime,'')=''
         AND COALESCE(si.RequiredGuildLevelRange,'')=''
         AND COALESCE(CAST(si.RequiredKirenosLevel AS INTEGER),0)=0
         AND NOT EXISTS(SELECT 1 FROM SellItem l
                         WHERE l.RowKind='LIMIT' AND l.SellItemRef_row_id=si.row_id)
         AND COALESCE(CAST(si.Price_FriendPoint AS INTEGER),0)=0
         AND COALESCE(CAST(si.Price_GuildCoin AS INTEGER),0)=0
         AND COALESCE(CAST(si.Price_ImprintingCoin AS INTEGER),0)=0
         AND COALESCE(CAST(si.Price_WarPoint AS INTEGER),0)=0
         AND COALESCE(CAST(si.Price_MemberSiegeCoin AS INTEGER),0)=0
         AND COALESCE(CAST(si.Price_DestinyPoint AS INTEGER),0)=0
         AND COALESCE(CAST(si.Price_MentorPoint AS INTEGER),0)=0
         AND COALESCE(CAST(si.Price_MenteePoint AS INTEGER),0)=0
         AND COALESCE(CAST(si.Price_Mileage AS INTEGER),0)=0
       ORDER BY si.row_id LIMIT 1
      """;

  private static boolean visibleToClass(String classes, String characterClass) {
    return classes == null || classes.isBlank()
        || Arrays.asList(classes.split("\\|")).contains(characterClass);
  }

  private static GoldOffer readGoldOffer(Connection connection, int shopId, int offerId,
      int level, long tier, String characterClass) throws SQLException {
    try (var select = connection.prepareStatement(GOLD_OFFER_SQL)) {
      select.setInt(1, shopId);
      select.setInt(2, offerId);
      try (var offer = select.executeQuery()) {
        if (!offer.next() || !in(offer.getString(4), level) || !in(offer.getString(5), tier)
            || !visibleToClass(offer.getString(6), characterClass)) {
          throw new IllegalArgumentException("Offer not eligible");
        }
        return new GoldOffer(offer.getString(1), offer.getLong(2), offer.getInt(3));
      }
    }
  }

  private static Purchase purchaseOffer(Connection connection, long characterId, int shopId,
      int offerId, int quantity, double tier, long wallet, int level, String characterClass)
      throws Exception {
    var offer = readGoldOffer(connection, shopId, offerId, level, (long) tier, characterClass);
    long cost = Math.multiplyExact(offer.unitPrice(), quantity);
    if (wallet < cost) {
      throw new IllegalArgumentException("Not enough gold");
    }
    int units = Math.multiplyExact(quantity, offer.stack());
    if (units < 1 || units > 10000) {
      throw new IllegalArgumentException("Invalid stack size");
    }
    var additions = RewardInventory.give(connection, characterId, offer.item(), units);
    return new Purchase(wallet - cost, additions, units);
  }

  private record Sale(long gold, TownStackSaleJournal.Sale journal, long ticket) {}

  private static boolean isUnsellableFlag(String flag) {
    return flag != null
        && Set.of("false", "no", "n", "0").contains(flag.trim().toLowerCase(Locale.ROOT));
  }

  private static boolean isForbiddenSellTabCode(String code) {
    if (code == null || code.isBlank()) {
      return false;
    }
    String normalized = code.trim().toUpperCase(Locale.ROOT);
    return "QUEST_TAB".equals(normalized) || "PENDING".equals(normalized);
  }

  private static void assertSellableTab(Connection connection, int tab, String itemTab)
      throws SQLException {
    if (isForbiddenSellTabCode(itemTab)) {
      throw new IllegalArgumentException("Item cannot be sold");
    }
    if (!TradeModels.tableExists(connection, "inventory_tab_map")
        || !TradeModels.columnExists(connection, "inventory_tab_map", "tab_value")
        || !TradeModels.columnExists(connection, "inventory_tab_map", "code")) {
      if (tab == 4) {
        throw new IllegalArgumentException("Item cannot be sold");
      }
      return;
    }
    String code = null;
    try (var query =
        connection.prepareStatement("SELECT code FROM inventory_tab_map WHERE tab_value=? LIMIT 1")) {
      query.setInt(1, tab);
      try (var rows = query.executeQuery()) {
        code = rows.next() ? rows.getString(1) : null;
      }
    }
    if (isForbiddenSellTabCode(code) || (tab == 4 && (code == null || code.isBlank()))) {
      throw new IllegalArgumentException("Item cannot be sold");
    }
  }

  private static String buildSellSlotSql(Connection connection) throws SQLException {
    String expireGuard =
        TradeModels.columnExists(connection, "character_inventory", "expire_time")
            ? " AND (COALESCE(v.expire_time,'')='' OR julianday(v.expire_time)>julianday('now'))"
            : "";
    String itemTabCol =
        TradeModels.columnExists(connection, "ItemInfo", "InventoryTab") ? "i.InventoryTab" : "''";
    return "SELECT v.id,v.stack_count,i.SellPrice,i.PriceCategory,i.Grade,CAST(i.ItemLevel"
        + " AS INTEGER),i.CanSellTotheShop,i.Id,"
        + itemTabCol
        + " FROM character_inventory v JOIN ItemInfo i"
        + " ON i.row_id=v.item_row_id WHERE v.character_id=? AND v.tab=? AND"
        + " v.slot_index=? AND v.equipped=0"
        + expireGuard;
  }

  private static Sale sellInventorySlot(
      Connection connection, Database db, long id, String vendor, int a, int b, int n, long wallet)
      throws Exception {
    try (var findCharacterInventory = connection.prepareStatement(buildSellSlotSql(connection))) {
      findCharacterInventory.setLong(1, id);
      findCharacterInventory.setInt(2, a);
      findCharacterInventory.setInt(3, b);
      try (var rows2 = findCharacterInventory.executeQuery()) {
        if (!rows2.next() || rows2.getInt(2) < n || isUnsellableFlag(rows2.getString(7))) {
          throw new IllegalArgumentException("Item cannot be sold");
        }
        assertSellableTab(connection, a, rows2.getString(9));

        long price = sellingPrice(connection, db, rows2);
        long instance = rows2.getLong(1);
        int count = rows2.getInt(2);
        long proceeds = Math.multiplyExact(price, n);
        wallet = Math.addExact(wallet, proceeds);
        if (wallet > Integer.MAX_VALUE) {
          throw new IllegalArgumentException("Native gold bound");
        }

        var intent = new MerchantRecoveryVault.SaleIntent(id, vendor, instance, n, proceeds);
        var recovery = MerchantRecoveryVault.capture(connection, db, intent);
        TownStackSaleJournal.Sale journal =
            recovery == null
                ? TownStackSaleJournal.capture(connection, db, id, instance, count, n, price)
                : null;
        long sale =
            org.jfzr.economy.BuyBackService.remember(connection, id, vendor, instance, n, price);
        if (db.solo().enabled()) {
          org.jfzr.economy.RebuyWire.capture(connection, sale, id, instance, n);
        }

        updateSoldInventory(connection, id, n, instance, count);
        MerchantRecoveryVault.settle(connection, recovery, sale, wallet);
        return new Sale(wallet, journal, sale);
      }
    }
  }

  private static long sellingPrice(Connection connection, Database db, ResultSet item)
      throws SQLException {
    long price = item.getLong(3);
    if (item.wasNull()) {
      if (!db.solo().enabled()) {
        throw new IllegalArgumentException("No supported canonical selling price");
      }

      price =
          org.jfzr.balance.SoloEconomy.sell(
              item.getInt(6), item.getString(5), item.getString(4));
    }
    if (price <= 0) {
      throw new IllegalArgumentException("Unsellable item");
    }
    verifySellPriceWithinBuyFloor(connection, item.getString(8), price);
    return price;
  }

  private static void verifySellPriceWithinBuyFloor(
      Connection connection, String itemId, long sellPrice) throws SQLException {
    OptionalLong minUnitBuyGold =
        P12ContentCatalogDao.findMinUnitBuyGoldInConnection(connection, itemId);
    if (minUnitBuyGold.isPresent() && sellPrice > minUnitBuyGold.getAsLong()) {
      throw new BusinessRejectionException("Sell price exceeds shop buy price");
    }
  }

  private static void updateSoldInventory(
      Connection connection, long id, int n, long instance, int count) throws SQLException {
    if (count == n) {
      try (var clean =
          connection.prepareStatement(
              "DELETE FROM equipment_instance_status WHERE instance_id=?")) {
        clean.setLong(1, instance);
        clean.executeUpdate();
      }
      try (var clean =
          connection.prepareStatement(
              "DELETE FROM solo_enhance_blessing WHERE instance_id=? AND" + " character_id=?")) {
        clean.setLong(1, instance);
        clean.setLong(2, id);
        clean.executeUpdate();
      }
    }
    try (var deleteCharacterInventory =
        connection.prepareStatement(
            count == n
                ? "DELETE FROM character_inventory WHERE id=? AND character_id=? AND"
                    + " equipped=0"
                : "UPDATE character_inventory SET stack_count=stack_count-"
                    + n
                    + " WHERE id=? AND character_id=? AND equipped=0")) {
      deleteCharacterInventory.setLong(1, instance);
      deleteCharacterInventory.setLong(2, id);
      if (deleteCharacterInventory.executeUpdate() != 1) {
        throw new IllegalStateException("Inventory changed");
      }
    }
  }

  public static boolean handle(GameContext ctx, Session clientSession, Packet packet) {
    boolean buy = packet.opcode() == 0x2878;
    if (!buy && packet.opcode() != 0xBE87) {
      return false;
    }

    if (!clientSession.villageEntry()
        || clientSession.characterId() <= 0
        || clientSession.combatPlayerHp() == 0) {
      return true;
    }

    int len = buy ? 12 : 16;
    byte[] body = packet.body();
    if (body.length != len && body.length != len + 3) {
      return true;
    }

    var packetReader = new PacketReader(body);
    String vendor = clientSession.visibleNpc((int) packetReader.u32());
    if (vendor == null) {
      return true;
    }

    int x = buy ? packetReader.u16() : (int) packetReader.u32(),
        y = buy ? 0 : (int) packetReader.u32(),
        n = buy ? packetReader.u16() : (int) packetReader.u32();
    if (buy && packetReader.u32() != 0) {
      return true;
    }

    try {
      var database = ctx.database();
      int owner = clientSession.characterId();
      double tier = clientSession.actorStatusValues().getOrDefault("TierAttackPower", 0.0);
      Result result = buy
          ? buy(database, owner, tier, vendor, x, n)
          : trade(database, owner, tier, vendor, false, x, y, n);
      for (var item : result.additions()) {
        ctx.sendPacket(clientSession, new Packet(60812, BackpackSender.buildAcquired(item)));
      }

      if (!buy) {
        sendSoldSlot(ctx, clientSession, vendor, x, y);
      }
      GoldSender.send(ctx, clientSession, result.gold());
      ctx.sendPacket(
          clientSession, new Packet(buy ? 0x40DF : 0x8A17, EquipmentActionCodec.result(0)));
    } catch (IllegalArgumentException
        | RewardInventory.Full
        | BusinessRejectionException
        | ArithmeticException failure) {
      ctx.sendPacket(
          clientSession, new Packet(3695, RoleListBuilder.wstr("该物品当前不可交易，或金币、背包空间不足。")));
    } catch (Exception currentFailure) {
      throw new IllegalStateException("NPC trade transaction failed", currentFailure);
    }
    return true;
  }

  private static void sendSoldSlot(
      GameContext ctx, Session clientSession, String vendor, int tab, int slot) throws Exception {
    var remaining = new FeatureDb(ctx.database()).inventory(clientSession.characterId()).stream()
        .filter(item -> !item.equipped() && item.tab() == tab && item.slot() == slot)
        .findFirst();
    byte[] update = remaining.isEmpty()
        ? BackpackSender.buildEmpty(tab, slot)
        : BackpackSender.buildDefinition(remaining.get(), remaining.get().count());
    ctx.sendPacket(clientSession, new Packet(60812, update));
    if (ctx.database().solo().enabled()) {
      org.jfzr.economy.RebuyWire.publish(ctx, clientSession, vendor);
    }
  }

  private TownShopSync() {}
}
