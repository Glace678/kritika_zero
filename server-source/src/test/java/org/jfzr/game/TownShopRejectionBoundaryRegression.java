// 【模块职责】验证村庄商店入口捕获算术溢出与业务拒绝并返回 3695，同时保留直接调用与系统故障契约。
// 【上游入口与下游输出】经 GameHandler.onPacket 分发 0x2878/0xBE87，通过 EmbeddedChannel 与独立 SQLite 核验回包与回滚。
// 【线程模型与不变量】单线程独立临时库，不触碰生产库；业务拒绝与系统异常均须完整回滚钱包及库存。
// 【安全修改指南（供人类与轻量 AI 阅读）】保留算术溢出、重复 UID 冲突、直接调用契约和系统异常重抛四类断言。
package org.jfzr.game;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12ContentCatalogDao;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.BuyBackService;
import org.jfzr.feature.P12EconomyService;
import org.jfzr.feature.P12InventoryTransformService;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.handler.GameHandler;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.ItemHash;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.WaveSpawner;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class TownShopRejectionBoundaryRegression {
  private static final String VENDOR = "Ep01VillageMerchant_Boundary";
  private static final String ITEM_OVERFLOW = "Boundary_Overflow_Mat";
  private static final String ITEM_NORMAL = "Boundary_Normal_Mat";
  private static final String ITEM_FALLBACK_ARB = "Boundary_Fallback_Arb_Equip";
  private static final long INITIAL_GOLD = 50_000L;
  private static final int OFFER_OVERFLOW = 9001;
  private static final int OFFER_NORMAL = 9002;
  private static final int OFFER_FALLBACK_ARB = 9003;
  private static final long OVERFLOW_UNIT_PRICE = (Long.MAX_VALUE / 2L) + 17L;

  private TownShopRejectionBoundaryRegression() {}

  public static void main(String[] args) throws Exception {
    Path work = Files.createTempDirectory("town-shop-rejection-boundary-");
    Path dbPath = work.resolve("fixture.sqlite");
    Path resourceRoot = Path.of("resource-minimal").toAbsolutePath().normalize();
    SoloBalance solo = SoloBalance.from(new Properties());
    need(solo.enabled(), "solo balance must be enabled for ledger identity checks");

    try (var db = new Database(dbPath.toString(), solo)) {
      seedDatabase(db);
      ServerConfig config = testConfig(dbPath, resourceRoot, solo);
      try (var ctx = new GameContext(config, db, WaveSpawner.prepareResourceRoot(resourceRoot.toString()))) {
        var handler = new GameHandler(ctx);
        var channel = new EmbeddedChannel();
        try {
          Session session = prepareSession(ctx, channel);
          verifySellMultiplyOverflow(db, handler, session, channel);
          verifySellAddOverflow(db, handler, session, channel);
          verifySellNativeGoldBound(db, handler, session, channel);
          verifyBuyMultiplyOverflow(db, handler, session, channel);
          verifyPartialSellDuplicateUid(db, handler, session, channel);
          verifyDirectCallerContract(db);
          verifyUnexpectedDbFailureRethrows(ctx, db, handler, session, channel);
          verifyRuntimeArbitrageGuard(db, handler, session, channel);
          verifyFallbackSellArbitrageGuard(db, handler, session, channel);
          verifyExpiredItemSaleBuyBackAndCanSellFlag(db, handler, session, channel);
          verifyMultiSourceArbitragePenetrationAndHotReload(db, handler, session, channel);
          verifyConcurrentSellAndRepurchase(db);
          verifyLedgerInsertFailureRollsBack(ctx, db, session, channel);
          verifyContentShopPetNpcOwnershipAndEligibility(ctx, db, session, channel);
          verifyNpcSellEligibilityGuard(db, handler, session, channel);
          verifyFullSellElevenAuxCleanupAndPartialPreserve(db, handler, session, channel);
        } finally {
          P12WaveRouter.shutdownBatchEngine(db);
          channel.finishAndReleaseAll();
        }
      }
      verifyNonSoloTownShopLedger(work, resourceRoot);
    } finally {
      deleteTree(work);
    }
    System.out.println("TownShopRejectionBoundaryRegression PASS");
  }

  private static ServerConfig testConfig(Path dbPath, Path resourceRoot, SoloBalance solo) {
    return new ServerConfig(
        "127.0.0.1", 39138, 39136, 39135, dbPath.toString(), resourceRoot.toString(),
        ServerConfig.FrameMode.FRAMED, 4096, "test", "COMFORTABLE", "127.0.0.1", "WARN",
        false, 65389, false, false, "13", false, 1, 1, 1, 60, false, "", solo);
  }

  private static void seedDatabase(Database db) throws Exception {
    db.applySchema();
    try (var connection = db.open(); var sql = connection.createStatement()) {
      sql.execute("CREATE TABLE IF NOT EXISTS ClassInfo(row_id INTEGER PRIMARY KEY, ClassType INTEGER, Id TEXT)");
      sql.execute("CREATE TABLE IF NOT EXISTS ShopInfo(row_id INTEGER PRIMARY KEY, Id TEXT DEFAULT '', IsCanonical INTEGER)");
      sql.execute("CREATE TABLE IF NOT EXISTS FixedNpcInfo("
          + "row_id INTEGER PRIMARY KEY, Id TEXT, Shop_table TEXT, Shop_row_id INTEGER)");
      sql.execute("CREATE TABLE IF NOT EXISTS SellItem("
          + "row_id INTEGER PRIMARY KEY, RowKind TEXT, Shop_row_id INTEGER, Id TEXT, "
          + "SellItemRef_row_id INTEGER, OutputItemId TEXT, Price_Gold INTEGER, "
          + "OutputItemStackCount INTEGER, RequiredLevelRange TEXT, "
          + "RequiredTierAttackPowerRange TEXT, VisibleClassType TEXT, "
          + "RegisterTime TEXT, UnRegisterTime TEXT, RequiredGuildLevelRange TEXT, "
          + "RequiredKirenosLevel INTEGER, Price_FriendPoint INTEGER, Price_GuildCoin INTEGER, "
          + "Price_ImprintingCoin INTEGER, Price_WarPoint INTEGER, Price_MemberSiegeCoin INTEGER, "
          + "Price_DestinyPoint INTEGER, Price_MentorPoint INTEGER, Price_MenteePoint INTEGER, "
          + "Price_Mileage INTEGER)");
      sql.execute("CREATE TABLE IF NOT EXISTS ItemInfo("
          + "row_id INTEGER PRIMARY KEY, Id TEXT, SellPrice INTEGER, PriceCategory TEXT, "
          + "Grade TEXT, ItemLevel INTEGER, CanSellTotheShop TEXT, MaxStackCount INTEGER, "
          + "InventoryTab TEXT DEFAULT 'MATERIAL', MaxPossessionLimit INTEGER DEFAULT 0, "
          + "EquipInfo_MaxDurability REAL DEFAULT 100.0, EquipInfo_EquipPart TEXT DEFAULT 'NONE', "
          + "src_file TEXT DEFAULT '', EquipInfo_Status_key TEXT DEFAULT '', "
          + "EquipInfo_Status_value TEXT DEFAULT '')");
      sql.execute("CREATE TABLE IF NOT EXISTS item_detail("
          + "equip_id INTEGER PRIMARY KEY, attack_power REAL DEFAULT 0.0)");
      sql.execute("CREATE TABLE IF NOT EXISTS inventory_tab_map("
          + "tab_value INTEGER PRIMARY KEY, scope TEXT NOT NULL, code TEXT NOT NULL, "
          + "name_cn TEXT NOT NULL, evidence TEXT)");
      sql.execute("CREATE TABLE IF NOT EXISTS InventoryExtendLevelInfo("
          + "ExpandLevel INTEGER, SlotSize INTEGER, CashInventoryNumber INTEGER, src_file TEXT)");
      sql.execute("CREATE TABLE IF NOT EXISTS character_inventory_expansion("
          + "character_id INTEGER PRIMARY KEY, paid_expand_level INTEGER NOT NULL DEFAULT 0, "
          + "updated_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP)");
      sql.execute("CREATE TABLE IF NOT EXISTS character_inventory("
          + "id INTEGER PRIMARY KEY, character_id INTEGER, item_row_id INTEGER, item_id TEXT, "
          + "tab INTEGER NOT NULL DEFAULT 0, slot_key INTEGER, slot_index INTEGER, "
          + "item_serial INTEGER, item_serial_hi INTEGER DEFAULT 0, stack_count INTEGER, "
          + "grade TEXT, durability REAL, enhance_level INTEGER DEFAULT 0, "
          + "equipped INTEGER NOT NULL DEFAULT 0, option_choice TEXT, expire_time TEXT, "
          + "created_at INTEGER DEFAULT 0)");
      sql.execute("CREATE TABLE IF NOT EXISTS equipment_instance_status("
          + "instance_id INTEGER, kind TEXT, status_key TEXT, value REAL, source TEXT)");
      sql.execute("CREATE TABLE IF NOT EXISTS solo_enhance_blessing("
          + "instance_id INTEGER, character_id INTEGER, misses INTEGER DEFAULT 0)");
      ensureColumn(connection, "game_character", "dia", "dia INTEGER NOT NULL DEFAULT 0");
      sql.execute("INSERT OR IGNORE INTO inventory_tab_map VALUES"
          + "(0,'ROLE','EQUIP','装备',''),(1,'ROLE','CONSUME','消耗',''),"
          + "(3,'ROLE','MATERIAL','材料','')");
      sql.execute("INSERT INTO InventoryExtendLevelInfo VALUES(1,24,0,'GeneralInfo_CN.xml')");
      sql.execute("INSERT INTO ClassInfo(row_id, ClassType, Id) VALUES(1, 1, 'F_WARRIOR')");
      sql.execute("INSERT INTO ShopInfo(row_id, Id, IsCanonical) VALUES(10, 'TownGeneralShop', 1)");
      sql.execute("INSERT INTO FixedNpcInfo(row_id, Id, Shop_table, Shop_row_id) "
          + "VALUES(1, '" + VENDOR + "', 'ShopInfo', 10)");
      sql.execute("INSERT INTO ItemInfo(row_id, Id, SellPrice, PriceCategory, Grade, ItemLevel, "
          + "CanSellTotheShop, MaxStackCount, InventoryTab) VALUES"
          + "(101, '" + ITEM_OVERFLOW + "', " + OVERFLOW_UNIT_PRICE + ", 'NORMAL', 'COMMON', 1, 'true', 99, 'MATERIAL'),"
          + "(102, '" + ITEM_NORMAL + "', 100, 'NORMAL', 'COMMON', 1, 'true', 99, 'MATERIAL'),"
          + "(103, '" + ITEM_FALLBACK_ARB + "', NULL, 'EQUIPMENT', 'RARE', 10, 'true', 1, 'EQUIP')");
      sql.execute("INSERT INTO SellItem(row_id, RowKind, Shop_row_id, Id, OutputItemId, "
          + "Price_Gold, OutputItemStackCount) VALUES"
          + "(1, 'GOODS', 10, '" + OFFER_OVERFLOW + "', '" + ITEM_NORMAL + "', "
          + OVERFLOW_UNIT_PRICE + ", 1),"
          + "(2, 'GOODS', 10, '" + OFFER_NORMAL + "', '" + ITEM_NORMAL + "', 200, 1),"
          + "(3, 'GOODS', 10, '" + OFFER_FALLBACK_ARB + "', '" + ITEM_FALLBACK_ARB + "', 50, 1)");
      sql.execute("INSERT INTO account(id, login, password_hash) VALUES(1, 'shop-boundary', '')");
      sql.execute("INSERT INTO game_character(id, account_id, slot_index, name, class_id, level, gold, dia) "
          + "VALUES(1, 1, 0, 'ShopGuard', 1, 70, " + INITIAL_GOLD + ", 0)");
      sql.execute("INSERT INTO character_inventory(id, character_id, item_row_id, item_id, tab, "
          + "slot_key, slot_index, item_serial, item_serial_hi, stack_count, grade, durability, "
          + "enhance_level, equipped) VALUES"
          + "(1, 1, 101, '" + ITEM_OVERFLOW + "', 3, 196608, 0, 1001, 1, 5, 'COMMON', 100.0, 0, 0),"
          + "(2, 1, 102, '" + ITEM_NORMAL + "', 3, 196609, 1, 2002, 1, 5, 'COMMON', 100.0, 0, 0),"
          + "(3, 1, 102, '" + ITEM_NORMAL + "', 3, 196610, 2, 2002, 1, 1, 'COMMON', 100.0, 0, 0),"
          + "(4, 1, 102, '" + ITEM_NORMAL + "', 3, 196611, 3, 3003, 1, 4, 'COMMON', 100.0, 0, 0)");
    }
  }

  private static void ensureColumn(
      Connection connection, String table, String column, String declaration) throws SQLException {
    try (var query = connection.prepareStatement(
            "SELECT count(*) FROM pragma_table_info('" + table + "') WHERE name=?")) {
      query.setString(1, column);
      try (var rows = query.executeQuery()) {
        if (rows.next() && rows.getInt(1) == 0) {
          try (var alter = connection.createStatement()) {
            alter.execute("ALTER TABLE " + table + " ADD COLUMN " + declaration);
          }
        }
      }
    }
  }

  private static Session prepareSession(GameContext ctx, EmbeddedChannel channel) {
    var role = ctx.characters().findByLoginAndName("shop-boundary", "ShopGuard");
    need(role != null, "seeded character missing");
    var session = new Session("shop-rejection-test", channel, Stage.GAME);
    session.account("shop-boundary");
    session.accountId(role.accountId());
    ctx.sessions().claimAccountOwnership(session);
    session.selectCharacter(role);
    session.playerSerial(1);
    session.villageEntry(true);
    session.combatPlayerHp(100);
    session.questNpc(1, VENDOR);
    need(VENDOR.equals(session.visibleNpc(ItemHash.of(VENDOR))), "visible vendor not registered");
    return session;
  }

  private static void verifySellMultiplyOverflow(
      Database db, GameHandler handler, Session session, EmbeddedChannel channel) throws Exception {
    String before = snapshot(db);
    handler.onPacket(session, sellPacket(3, 0, 2));
    assertSingleRejection(drain(channel), "sell multiply overflow");
    need(before.equals(snapshot(db)), "sell multiply overflow mutated wallet or inventory");
  }

  private static void verifySellAddOverflow(
      Database db, GameHandler handler, Session session, EmbeddedChannel channel) throws Exception {
    updateGold(db, Long.MAX_VALUE - 50L);
    try {
      String before = snapshot(db);
      handler.onPacket(session, sellPacket(3, 3, 1));
      assertSingleRejection(drain(channel), "sell add overflow");
      need(before.equals(snapshot(db)), "sell add overflow mutated wallet or inventory");
    } finally {
      updateGold(db, INITIAL_GOLD);
    }
  }

  private static void verifyBuyMultiplyOverflow(
      Database db, GameHandler handler, Session session, EmbeddedChannel channel) throws Exception {
    String before = snapshot(db);
    handler.onPacket(session, buyPacket(OFFER_OVERFLOW, 2));
    assertSingleRejection(drain(channel), "buy multiply overflow");
    need(before.equals(snapshot(db)), "buy multiply overflow mutated wallet or inventory");
  }

  private static void verifyPartialSellDuplicateUid(
      Database db, GameHandler handler, Session session, EmbeddedChannel channel) throws Exception {
    String before = snapshot(db);
    handler.onPacket(session, sellPacket(3, 1, 2));
    assertSingleRejection(drain(channel), "partial sell duplicate UID");
    need(before.equals(snapshot(db)), "partial sell duplicate UID mutated wallet or inventory");
  }

  private static void verifyDirectCallerContract(Database db) throws Exception {
    expectDirectFailure(ArithmeticException.class,
        () -> TownShopSync.sell(db, 1, VENDOR, 3, 0, 2), "direct sell arithmetic overflow");
    expectDirectFailure(BusinessRejectionException.class,
        () -> TownShopSync.sell(db, 1, VENDOR, 3, 1, 2), "direct sell duplicate UID");
  }

  private static void verifyUnexpectedDbFailureRethrows(
      GameContext ctx, Database db, GameHandler handler, Session session, EmbeddedChannel channel) throws Exception {
    try (var connection = db.open(); var sql = connection.createStatement()) {
      sql.execute("CREATE TRIGGER abort_shop_sale BEFORE INSERT ON track2_merchant_sale "
          + "BEGIN SELECT RAISE(ABORT, 'simulated-storage-fault'); END");
    }
    String before = snapshot(db);
    try {
      Throwable cause = null;
      try {
        TownShopSync.handle(ctx, session, sellPacket(3, 3, 1));
      } catch (IllegalStateException expected) {
        cause = expected.getCause();
      }
      need(cause instanceof SQLException && String.valueOf(cause.getMessage()).contains("simulated-storage-fault"),
          "unexpected SQLException must still rethrow as IllegalStateException, got cause=" + cause);
      need(drain(channel).isEmpty(), "unexpected SQLException must not send 3695 rejection");
      need(before.equals(snapshot(db)), "unexpected SQLException must roll back inventory and wallet");
      handler.onPacket(session, sellPacket(3, 3, 1));
      need(drain(channel).isEmpty(), "GameHandler isolation must not send 3695 on unexpected SQLException");
      need(before.equals(snapshot(db)), "GameHandler isolation must keep inventory and wallet rolled back");
    } finally {
      try (var connection = db.open(); var sql = connection.createStatement()) {
        sql.execute("DROP TRIGGER IF EXISTS abort_shop_sale");
      }
    }
  }

  private static void verifySellNativeGoldBound(
      Database db, GameHandler handler, Session session, EmbeddedChannel channel) throws Exception {
    updateGold(db, Integer.MAX_VALUE - 50L);
    try {
      String before = snapshot(db);
      handler.onPacket(session, sellPacket(3, 3, 1));
      assertSingleRejection(drain(channel), "sell Integer.MAX_VALUE bound");
      need(before.equals(snapshot(db)), "sell Integer.MAX_VALUE bound mutated wallet or inventory");
    } finally {
      updateGold(db, INITIAL_GOLD);
    }
  }

  private static void verifyRuntimeArbitrageGuard(
      Database db, GameHandler handler, Session session, EmbeddedChannel channel) throws Exception {
    try (var connection = db.open(); var sql = connection.createStatement()) {
      sql.execute("INSERT INTO SellItem(row_id, RowKind, Shop_row_id, Id, OutputItemId, "
          + "Price_Gold, OutputItemStackCount) VALUES(99, 'GOODS', 10, '9099', '" + ITEM_NORMAL + "', 50, 1)");
    }
    P12EconomyService.clearArbitrageCache(db);
    try {
      String before = snapshot(db);
      long journalBefore = journalCount(db);
      handler.onPacket(session, buyPacket(OFFER_NORMAL, 1));
      assertSingleRejection(drain(channel), "runtime arbitrage guard buy");
      handler.onPacket(session, sellPacket(3, 3, 1));
      assertSingleRejection(drain(channel), "runtime arbitrage guard sell");
      need(before.equals(snapshot(db)), "runtime arbitrage guard mutated wallet or inventory");
      need(journalCount(db) == journalBefore, "runtime arbitrage guard wrote journal entries");
    } finally {
      try (var connection = db.open(); var sql = connection.createStatement()) {
        sql.execute("DELETE FROM SellItem WHERE row_id=99");
      }
      P12EconomyService.clearArbitrageCache(db);
    }
  }

  private static void verifyFallbackSellArbitrageGuard(
      Database db, GameHandler handler, Session session, EmbeddedChannel channel) throws Exception {
    try (var connection = db.open(); var sql = connection.createStatement()) {
      sql.execute("INSERT INTO character_inventory(id, character_id, item_row_id, item_id, tab, "
          + "slot_key, slot_index, item_serial, item_serial_hi, stack_count, grade, durability, "
          + "enhance_level, equipped) VALUES"
          + "(5, 1, 103, '" + ITEM_FALLBACK_ARB + "', 0, 0, 0, 5005, 1, 1, 'RARE', 100.0, 0, 0)");
    }
    P12EconomyService.clearArbitrageCache(db);
    try {
      String before = snapshot(db);
      long journalBefore = journalCount(db);
      expectDirectFailure(BusinessRejectionException.class,
          () -> TownShopSync.sell(db, 1, VENDOR, 0, 0, 1),
          "direct fallback sell price exceeds buy price");
      handler.onPacket(session, sellPacket(0, 0, 1));
      assertSingleRejection(drain(channel), "fallback sell price exceeds buy price");
      need(before.equals(snapshot(db)), "fallback sell arbitrage mutated wallet or inventory");
      need(journalCount(db) == journalBefore, "fallback sell arbitrage wrote journal entries");
    } finally {
      try (var connection = db.open(); var sql = connection.createStatement()) {
        sql.execute("DELETE FROM character_inventory WHERE id=5");
      }
    }
  }

  private static void verifyExpiredItemSaleBuyBackAndCanSellFlag(
      Database db, GameHandler handler, Session session, EmbeddedChannel channel) throws Exception {
    try (var connection = db.open(); var sql = connection.createStatement()) {
      sql.execute("INSERT INTO ItemInfo(row_id, Id, SellPrice, PriceCategory, Grade, ItemLevel, "
          + "CanSellTotheShop, MaxStackCount, InventoryTab) VALUES"
          + "(104, 'Boundary_NoSell_Flag', 100, 'NORMAL', 'COMMON', 1, ' n ', 99, 'MATERIAL')");
      sql.execute("INSERT INTO character_inventory(id, character_id, item_row_id, item_id, tab, "
          + "slot_key, slot_index, item_serial, item_serial_hi, stack_count, grade, durability, "
          + "enhance_level, equipped, expire_time) VALUES"
          + "(7, 1, 102, '" + ITEM_NORMAL + "', 3, 196613, 5, 7007, 1, 2, 'COMMON', 100.0, 0, 0, '2020-01-01 00:00:00'),"
          + "(8, 1, 102, '" + ITEM_NORMAL + "', 3, 196614, 6, 7008, 1, 1, 'COMMON', 100.0, 0, 0, 'not-a-timestamp'),"
          + "(9, 1, 102, '" + ITEM_NORMAL + "', 3, 196615, 7, 7009, 1, 2, 'COMMON', 100.0, 0, 0, '2099-01-01 00:00:00'),"
          + "(10, 1, 104, 'Boundary_NoSell_Flag', 3, 196616, 8, 7010, 1, 1, 'COMMON', 100.0, 0, 0, NULL)");
    }
    try {
      String before = snapshot(db);
      long salesBefore = scalar(db, "SELECT count(*) FROM track2_merchant_sale");
      long journalBefore = journalCount(db);

      handler.onPacket(session, sellPacket(3, 5, 1));
      assertSingleRejection(drain(channel), "expired item 0xBE87 sale");
      expectDirectFailure(IllegalArgumentException.class,
          () -> TownShopSync.sell(db, 1, VENDOR, 3, 5, 1), "direct expired item sell");

      handler.onPacket(session, sellPacket(3, 6, 1));
      assertSingleRejection(drain(channel), "malformed expire_time 0xBE87 sale");

      handler.onPacket(session, sellPacket(3, 8, 1));
      assertSingleRejection(drain(channel), "CanSellTotheShop=' n ' 0xBE87 sale");

      try (var connection = db.open()) {
        expectDirectFailure(IllegalArgumentException.class,
            () -> BuyBackService.remember(connection, 1, VENDOR, 7L, 1, 100L),
            "direct BuyBackService.remember on expired item");
      }

      need(before.equals(snapshot(db)), "rejected expired/unsellable sales mutated wallet or inventory");
      need(scalar(db, "SELECT count(*) FROM track2_merchant_sale") == salesBefore,
          "rejected expired/unsellable sales wrote track2_merchant_sale");
      need(journalCount(db) == journalBefore,
          "rejected expired/unsellable sales wrote journal entries");

      // Valid future timed item can still be sold and enters buyback
      handler.onPacket(session, sellPacket(3, 7, 2));
      List<Packet> soldFrames = drain(channel);
      need(soldFrames.stream().anyMatch(p -> p.opcode() == 0x8A17),
          "valid future timed item 0xBE87 sell must succeed");
      need(scalar(db, "SELECT gold FROM game_character WHERE id=1") == INITIAL_GOLD + 200L,
          "valid future timed item sell must credit 200 gold");
      need(scalar(db, "SELECT count(*) FROM character_inventory WHERE id=9") == 0L,
          "valid future timed item slot must be removed after full sell");

      var buyBack = new BuyBackService(db);
      var offers = buyBack.list(1, VENDOR);
      need(!offers.isEmpty(), "valid future timed item must appear in buyback list");
      long ticket = offers.get(0).ticket();

      // Expire the ticket while in buyback window -> list hides it and restore rejects it
      try (var connection = db.open();
          var update = connection.prepareStatement(
              "UPDATE track2_merchant_sale SET expire_time='2020-01-01 00:00:00' WHERE id=?")) {
        update.setLong(1, ticket);
        need(update.executeUpdate() == 1, "failed to expire buyback ticket");
      }
      need(buyBack.list(1, VENDOR).stream().noneMatch(o -> o.ticket() == ticket),
          "expired buyback ticket must not be listed");
      String beforeRestore = snapshot(db);
      expectDirectFailure(IllegalArgumentException.class,
          () -> buyBack.restore(1, VENDOR, ticket),
          "buyback restore on expired ticket");
      need(beforeRestore.equals(snapshot(db)), "rejected expired buyback restore mutated state");
      assertBalancedJournal(db);
    } finally {
      try (var connection = db.open(); var sql = connection.createStatement()) {
        sql.execute("DELETE FROM track2_merchant_sale WHERE owner=1 AND original_instance=9");
        sql.execute("DELETE FROM character_inventory WHERE id IN (7, 8, 9, 10)");
        sql.execute("DELETE FROM ItemInfo WHERE row_id=104");
      }
      updateGold(db, INITIAL_GOLD);
    }
  }

  private static void verifyMultiSourceArbitragePenetrationAndHotReload(
      Database db, GameHandler handler, Session session, EmbeddedChannel channel) throws Exception {
    P12ContentCatalogDao.applyContentSchema(db);
    var stateDao = new P12WaveStateDao(db);
    try {
      // Scenario A: non-inverted p12_content_* + inverted stock SellItem/ItemInfo
      try (var connection = db.open(); var sql = connection.createStatement()) {
        sql.execute("INSERT INTO p12_content_item_price(item_id,source_xml,grade,item_level,sell_price,buy_price,can_sell) "
            + "VALUES('P12_Safe_Item','test.xml','COMMON',1,100,500,1)");
        sql.execute("INSERT INTO p12_content_shop_item(shop_entry_id,shop_id,output_item_id,category,price,stack_count,source_xml) "
            + "VALUES('p12:safe','town','P12_Safe_Item','ITEM',500,1,'test.xml')");
        sql.execute("INSERT INTO SellItem(row_id, RowKind, Shop_row_id, Id, OutputItemId, "
            + "Price_Gold, OutputItemStackCount) VALUES(199, 'GOODS', 10, '9199', '" + ITEM_NORMAL + "', 50, 1)");
      }
      need(!P12EconomyService.enforceRuntimeArbitrageGuard(stateDao),
          "Scenario A: guard must return false when stock SellItem/ItemInfo is inverted alongside safe p12_content_*");
      String beforeA = snapshot(db);
      long journalBeforeA = journalCount(db);
      handler.onPacket(session, buyPacket(OFFER_NORMAL, 1));
      assertSingleRejection(drain(channel), "Scenario A buy blocked");
      handler.onPacket(session, sellPacket(3, 3, 1));
      assertSingleRejection(drain(channel), "Scenario A sell blocked");
      need(beforeA.equals(snapshot(db)), "Scenario A mutated wallet or inventory");
      need(journalCount(db) == journalBeforeA, "Scenario A wrote journal entries");

      // Scenario B: p12_content_* safe (300 <= 500) and SellItem/ItemInfo safe (100 <= 200),
      // but cross-table SellItem buy (200) < p12_content_item_price sell (300)
      try (var connection = db.open(); var sql = connection.createStatement()) {
        sql.execute("DELETE FROM SellItem WHERE row_id=199");
        sql.execute("INSERT INTO p12_content_item_price(item_id,source_xml,grade,item_level,sell_price,buy_price,can_sell) "
            + "VALUES('" + ITEM_NORMAL + "','test.xml','COMMON',1,300,500,1)");
        sql.execute("INSERT INTO p12_content_shop_item(shop_entry_id,shop_id,output_item_id,category,price,stack_count,source_xml) "
            + "VALUES('p12:cross','town','" + ITEM_NORMAL + "','ITEM',500,1,'test.xml')");
      }
      need(!P12EconomyService.enforceRuntimeArbitrageGuard(stateDao),
          "Scenario B: guard must return false on cross-table SellItem buy < p12_content_item_price sell");
      String beforeB = snapshot(db);
      long journalBeforeB = journalCount(db);
      handler.onPacket(session, buyPacket(OFFER_NORMAL, 1));
      assertSingleRejection(drain(channel), "Scenario B cross-table buy blocked");
      handler.onPacket(session, sellPacket(3, 3, 1));
      assertSingleRejection(drain(channel), "Scenario B cross-table sell blocked");
      need(beforeB.equals(snapshot(db)), "Scenario B mutated wallet or inventory");
      need(journalCount(db) == journalBeforeB, "Scenario B wrote journal entries");

      // Scenario C: legitimate pricing succeeds (including non-gold Price_Gold=0 row),
      // then hot-insert inverted SellItem WITHOUT clearArbitrageCache -> immediately rejected
      try (var connection = db.open(); var sql = connection.createStatement()) {
        sql.execute("DELETE FROM p12_content_item_price WHERE item_id='" + ITEM_NORMAL + "'");
        sql.execute("DELETE FROM p12_content_shop_item WHERE shop_entry_id='p12:cross'");
        sql.execute("INSERT INTO SellItem(row_id, RowKind, Shop_row_id, Id, OutputItemId, "
            + "Price_Gold, OutputItemStackCount, Price_GuildCoin) VALUES(198, 'GOODS', 10, '9198', '" + ITEM_NORMAL + "', 0, 1, 10)");
      }
      need(P12EconomyService.enforceRuntimeArbitrageGuard(stateDao),
          "Scenario C: guard must allow legitimate pricing with non-gold Price_Gold=0 row");
      long goldBeforeC = scalar(db, "SELECT gold FROM game_character WHERE id=1");
      handler.onPacket(session, sellPacket(3, 3, 1));
      drain(channel);
      need(scalar(db, "SELECT gold FROM game_character WHERE id=1") == goldBeforeC + 100L,
          "Scenario C: legitimate sell must succeed and warm arbitrage cache");

      // Hot-update: insert inverted SellItem WITHOUT calling clearArbitrageCache
      try (var connection = db.open(); var sql = connection.createStatement()) {
        sql.execute("INSERT INTO SellItem(row_id, RowKind, Shop_row_id, Id, OutputItemId, "
            + "Price_Gold, OutputItemStackCount) VALUES(199, 'GOODS', 10, '9199', '" + ITEM_NORMAL + "', 50, 1)");
      }
      need(!P12EconomyService.enforceRuntimeArbitrageGuard(stateDao),
          "Scenario C: hot-updated inverted price must invalidate cache without explicit clear");
      String beforeHotReject = snapshot(db);
      handler.onPacket(session, buyPacket(OFFER_NORMAL, 1));
      assertSingleRejection(drain(channel), "Scenario C hot-reload buy blocked");
      handler.onPacket(session, sellPacket(3, 3, 1));
      assertSingleRejection(drain(channel), "Scenario C hot-reload sell blocked");
      need(beforeHotReject.equals(snapshot(db)), "Scenario C hot-reload mutated wallet or inventory");
    } finally {
      try (var connection = db.open(); var sql = connection.createStatement()) {
        sql.execute("DELETE FROM SellItem WHERE row_id IN (198, 199)");
        sql.execute("DELETE FROM p12_content_shop_item");
        sql.execute("DELETE FROM p12_content_item_price");
        sql.execute("UPDATE character_inventory SET stack_count=4 WHERE id=4");
        sql.execute("UPDATE game_character SET gold=" + INITIAL_GOLD + " WHERE id=1");
      }
      P12EconomyService.clearArbitrageCache(db);
    }
  }

  private static void verifyLedgerInsertFailureRollsBack(
      GameContext ctx, Database db, Session session, EmbeddedChannel channel) throws Exception {
    try (var connection = db.open(); var sql = connection.createStatement()) {
      sql.execute("CREATE TRIGGER abort_shop_ledger BEFORE INSERT ON economy_double_entry_journal "
          + "BEGIN SELECT RAISE(ABORT, 'simulated-ledger-fault'); END");
    }
    String before = snapshot(db);
    long salesBefore = scalar(db, "SELECT count(*) FROM track2_merchant_sale");
    long journalBefore = journalCount(db);
    try {
      Throwable sellCause = null;
      try {
        TownShopSync.handle(ctx, session, sellPacket(3, 3, 1));
      } catch (IllegalStateException expected) {
        sellCause = expected.getCause();
      }
      need(sellCause instanceof SQLException
          && String.valueOf(sellCause.getMessage()).contains("simulated-ledger-fault"),
          "ledger fault on sell must rethrow, got " + sellCause);
      need(drain(channel).isEmpty(), "ledger fault on sell must not send 3695");
      need(before.equals(snapshot(db)), "ledger fault on sell did not roll back wallet/inventory");
      need(scalar(db, "SELECT count(*) FROM track2_merchant_sale") == salesBefore,
          "ledger fault on sell leaked track2_merchant_sale");
      need(journalCount(db) == journalBefore, "ledger fault on sell leaked journal rows");

      Throwable buyCause = null;
      try {
        TownShopSync.handle(ctx, session, buyPacket(OFFER_NORMAL, 1));
      } catch (IllegalStateException expected) {
        buyCause = expected.getCause();
      }
      need(buyCause instanceof SQLException
          && String.valueOf(buyCause.getMessage()).contains("simulated-ledger-fault"),
          "ledger fault on buy must rethrow, got " + buyCause);
      need(drain(channel).isEmpty(), "ledger fault on buy must not send 3695");
      need(before.equals(snapshot(db)), "ledger fault on buy did not roll back wallet/inventory");
      need(journalCount(db) == journalBefore, "ledger fault on buy leaked journal rows");
    } finally {
      try (var connection = db.open(); var sql = connection.createStatement()) {
        sql.execute("DROP TRIGGER IF EXISTS abort_shop_ledger");
      }
    }
  }

  private static void verifyConcurrentSellAndRepurchase(Database db) throws Exception {
    try (var connection = db.open(); var sql = connection.createStatement()) {
      sql.execute("INSERT INTO character_inventory(id, character_id, item_row_id, item_id, tab, "
          + "slot_key, slot_index, item_serial, item_serial_hi, stack_count, grade, durability, "
          + "enhance_level, equipped) VALUES"
          + "(6, 1, 102, '" + ITEM_NORMAL + "', 3, 196612, 4, 6006, 1, 2, 'COMMON', 100.0, 0, 0)");
    }
    long sellTxBefore = txCount(db, 0xBE87);
    var errors = java.util.Collections.synchronizedList(new ArrayList<String>());
    var sellStart = new CountDownLatch(1);
    int sellWins = 0;
    try (var pool = Executors.newFixedThreadPool(2)) {
      var futures = List.of(
          pool.submit(() -> {
            sellStart.await();
            try {
              TownShopSync.sell(db, 1, VENDOR, 3, 4, 2);
              return true;
            } catch (Exception failure) {
              errors.add(failure.toString());
              return false;
            }
          }),
          pool.submit(() -> {
            sellStart.await();
            try {
              TownShopSync.sell(db, 1, VENDOR, 3, 4, 2);
              return true;
            } catch (Exception failure) {
              errors.add(failure.toString());
              return false;
            }
          }));
      sellStart.countDown();
      for (var future : futures) {
        if (future.get()) {
          sellWins++;
        }
      }
    }
    need(sellWins == 1, "concurrent sell must allow exactly 1 winner, got " + sellWins + " errors=" + errors);
    need(txCount(db, 0xBE87) == sellTxBefore + 1,
        "concurrent sell must record exactly 1 ledger tx");

    var buyBack = new BuyBackService(db);
    var offers = buyBack.list(1, VENDOR);
    need(!offers.isEmpty(), "expected buyback ticket after concurrent sell");
    long ticket = offers.get(0).ticket();
    long rebuyTxBefore = txCount(db, 0xBF00);
    var rebuyStart = new CountDownLatch(1);
    int rebuyWins = 0;
    try (var pool = Executors.newFixedThreadPool(2)) {
      var futures = List.of(
          pool.submit(() -> {
            rebuyStart.await();
            try {
              buyBack.restore(1, VENDOR, ticket);
              return true;
            } catch (Exception ignored) {
              return false;
            }
          }),
          pool.submit(() -> {
            rebuyStart.await();
            try {
              buyBack.restore(1, VENDOR, ticket);
              return true;
            } catch (Exception ignored) {
              return false;
            }
          }));
      rebuyStart.countDown();
      for (var future : futures) {
        if (future.get()) {
          rebuyWins++;
        }
      }
    }
    need(rebuyWins == 1, "concurrent repurchase must allow exactly 1 winner, got " + rebuyWins);
    need(txCount(db, 0xBF00) == rebuyTxBefore + 1,
        "concurrent repurchase must record exactly 1 ledger tx");
    assertBalancedJournal(db);
  }

  private static void verifyNonSoloTownShopLedger(Path work, Path resourceRoot) throws Exception {
    SoloBalance nonSolo = SoloBalance.VANILLA;
    need(!nonSolo.enabled(), "SoloBalance.VANILLA must have solo disabled");
    Path dbPath = work.resolve("non-solo-shop.sqlite");
    try (var db = new Database(dbPath.toString(), nonSolo)) {
      seedDatabase(db);
      try (var connection = db.open(); var sql = connection.createStatement()) {
        sql.execute("DELETE FROM character_inventory");
      }
      ServerConfig config = testConfig(dbPath, resourceRoot, nonSolo);
      try (var ctx = new GameContext(config, db, WaveSpawner.prepareResourceRoot(resourceRoot.toString()))) {
        var handler = new GameHandler(ctx);
        var channel = new EmbeddedChannel();
        try {
          Session session = prepareSession(ctx, channel);
          // 1. Buy 3 units at 200 gold each -> 600 gold spent
          handler.onPacket(session, buyPacket(OFFER_NORMAL, 3));
          drain(channel);
          need(scalar(db, "SELECT gold FROM game_character WHERE id=1") == INITIAL_GOLD - 600L,
              "non-solo buy gold mismatch");
          need(scalar(db, "SELECT COALESCE(SUM(stack_count),0) FROM character_inventory WHERE character_id=1") == 3,
              "non-solo buy inventory mismatch");
          need(scalar(db, "SELECT count(*) FROM economy_double_entry_journal WHERE reason_opcode=0x2878") == 4,
              "non-solo buy must write 4 balanced ledger rows");

          // 2. Partial sell 1 unit at 100 gold -> 2 left
          handler.onPacket(session, sellPacket(3, 0, 1));
          drain(channel);
          need(scalar(db, "SELECT gold FROM game_character WHERE id=1") == INITIAL_GOLD - 500L,
              "non-solo partial sell gold mismatch");
          need(scalar(db, "SELECT COALESCE(SUM(stack_count),0) FROM character_inventory WHERE character_id=1") == 2,
              "non-solo partial sell inventory mismatch");
          need(scalar(db, "SELECT count(*) FROM economy_double_entry_journal WHERE reason_opcode=0xBE87") == 4,
              "non-solo partial sell must write 4 balanced ledger rows");

          // 3. Full sell remaining 2 units at 100 gold each -> 0 left
          handler.onPacket(session, sellPacket(3, 0, 2));
          drain(channel);
          need(scalar(db, "SELECT gold FROM game_character WHERE id=1") == INITIAL_GOLD - 300L,
              "non-solo full sell gold mismatch");
          need(scalar(db, "SELECT count(*) FROM character_inventory WHERE character_id=1") == 0,
              "non-solo full sell inventory must be empty");
          need(scalar(db, "SELECT count(*) FROM economy_double_entry_journal WHERE reason_opcode=0xBE87") == 8,
              "non-solo full sell must append 4 balanced ledger rows");

          // 4. Repurchase via BuyBackService.restore -> 0xBF00 ledger
          var buyBack = new BuyBackService(db);
          var offers = buyBack.list(1, VENDOR);
          need(offers.size() == 2, "expected 2 buyback offers in non-solo mode");
          var restored = buyBack.restore(1, VENDOR, offers.get(0).ticket());
          need(restored.wallet() == INITIAL_GOLD - 500L, "non-solo repurchase gold mismatch");
          need(scalar(db, "SELECT COALESCE(SUM(stack_count),0) FROM character_inventory WHERE character_id=1") == 2,
              "non-solo repurchase inventory mismatch");
          need(scalar(db, "SELECT count(*) FROM economy_double_entry_journal WHERE reason_opcode=0xBF00") == 4,
              "non-solo repurchase must write 4 balanced ledger rows");
          assertBalancedJournal(db);
        } finally {
          channel.finishAndReleaseAll();
        }
      }
      P12EconomyService.clearArbitrageCache(db);
    }
  }

  private static void verifyContentShopPetNpcOwnershipAndEligibility(
      GameContext ctx, Database db, Session session, EmbeddedChannel channel) throws Exception {
    String petVendor = "PetVendor_Boundary";
    String petShopId = "CanonPetShop_Boundary";
    String petEligible = "Pet_Content_Eligible";
    String petEmptyShop = "Pet_Content_EmptyShop";
    String petWrongTab = "Pet_Content_WrongTab";
    String petHighLevel = "Pet_Content_HighLevel";
    String petWrongClass = "Pet_Content_WrongClass";
    P12ContentCatalogDao.applyContentSchema(db);
    try (var connection = db.open(); var sql = connection.createStatement()) {
      sql.execute("INSERT OR IGNORE INTO inventory_tab_map VALUES(6,'PET','PET_TAB','宠物','')");
      sql.execute("INSERT OR REPLACE INTO ShopInfo(row_id, Id, IsCanonical) VALUES(20, '" + petShopId + "', 1)");
      sql.execute("INSERT OR REPLACE INTO FixedNpcInfo(row_id, Id, Shop_table, Shop_row_id) "
          + "VALUES(2, '" + petVendor + "', 'ShopInfo', 20)");
      sql.execute("INSERT OR REPLACE INTO ItemInfo(row_id, Id, SellPrice, PriceCategory, Grade, ItemLevel, "
          + "CanSellTotheShop, MaxStackCount, InventoryTab) VALUES"
          + "(201, '" + petEligible + "', 0, 'NORMAL', 'RARE', 1, 'false', 1, 'PET_TAB'),"
          + "(202, '" + petEmptyShop + "', 0, 'NORMAL', 'RARE', 1, 'false', 1, 'PET_TAB'),"
          + "(203, '" + petWrongTab + "', 0, 'NORMAL', 'RARE', 1, 'false', 1, 'MATERIAL'),"
          + "(204, '" + petHighLevel + "', 0, 'NORMAL', 'RARE', 1, 'false', 1, 'PET_TAB'),"
          + "(205, '" + petWrongClass + "', 0, 'NORMAL', 'RARE', 1, 'false', 1, 'PET_TAB')");
      sql.execute("INSERT OR REPLACE INTO SellItem(row_id, RowKind, Shop_row_id, Id, OutputItemId, "
          + "Price_Gold, OutputItemStackCount, RequiredLevelRange, RequiredTierAttackPowerRange, VisibleClassType) VALUES"
          + "(201, 'GOODS', 20, '9201', '" + petEligible + "', 800, 1, '(65,80)', '(5000,99999)', 'F_WARRIOR'),"
          + "(204, 'GOODS', 20, '9204', '" + petHighLevel + "', 500, 1, '(75,80)', '', 'F_WARRIOR'),"
          + "(205, 'GOODS', 20, '9205', '" + petWrongClass + "', 500, 1, '(1,80)', '', 'M_WARRIOR|ROGUE')");
      sql.execute("INSERT OR REPLACE INTO p12_content_shop_item"
          + "(shop_entry_id, shop_id, output_item_id, category, price, stack_count, source_xml) VALUES"
          + "('pet:eligible', '" + petShopId + "', '" + petEligible + "', 'PET', 800, 1, 'test.xml'),"
          + "('pet:empty_shop', '', '" + petEmptyShop + "', 'PET', 500, 1, 'test.xml'),"
          + "('pet:wrong_tab', '" + petShopId + "', '" + petWrongTab + "', 'PET', 500, 1, 'test.xml'),"
          + "('pet:high_level', '" + petShopId + "', '" + petHighLevel + "', 'PET', 500, 1, 'test.xml'),"
          + "('pet:wrong_class', '" + petShopId + "', '" + petWrongClass + "', 'PET', 500, 1, 'test.xml')");
    }
    P12EconomyService.clearArbitrageCache(db);
    var priorStatus = session.actorStatusValues();
    try {
      session.actorStatusValues(Map.of("TierAttackPower", 6000.0));
      String before = snapshot(db);
      long journalBefore = journalCount(db);

      // 1. Facing non-pet NPC (8-byte payload) and 4-byte payload with only non-pet NPC visible -> rejected
      assertAdoptPetRejected(ctx, session, channel,
          adoptPetPacket(ItemHash.of(VENDOR), ItemHash.of(petEligible)), "non-pet NPC 8-byte 0xAFE6");
      assertAdoptPetRejected(ctx, session, channel,
          adoptPetPacket(ItemHash.of(petEligible)), "no visible pet NPC 4-byte 0xAFE6");

      // 2. Make pet NPC visible -> empty shop_id, wrong tab, high level, wrong class, low TierAttackPower rejected
      session.questNpc(2, petVendor);
      assertAdoptPetRejected(ctx, session, channel,
          adoptPetPacket(ItemHash.of(petVendor), ItemHash.of(petEmptyShop)), "empty shop_id 0xAFE6");
      assertAdoptPetRejected(ctx, session, channel,
          adoptPetPacket(ItemHash.of(petVendor), ItemHash.of(petWrongTab)), "non-PET_TAB 0xAFE6");
      assertAdoptPetRejected(ctx, session, channel,
          adoptPetPacket(ItemHash.of(petVendor), ItemHash.of(petHighLevel)), "level gate 0xAFE6");
      assertAdoptPetRejected(ctx, session, channel,
          adoptPetPacket(ItemHash.of(petVendor), ItemHash.of(petWrongClass)), "class gate 0xAFE6");
      session.actorStatusValues(Map.of("TierAttackPower", 1000.0));
      assertAdoptPetRejected(ctx, session, channel,
          adoptPetPacket(ItemHash.of(petVendor), ItemHash.of(petEligible)), "tier attack power gate 0xAFE6");
      need(before.equals(snapshot(db)), "rejected content shop pet adoptions mutated wallet or inventory");
      need(journalCount(db) == journalBefore, "rejected content shop pet adoptions wrote journal rows");

      // 3. Facing pet NPC and meeting level/class/TierAttackPower -> succeeds, deducts gold, records balanced ledger
      session.actorStatusValues(Map.of("TierAttackPower", 6000.0));
      long adoptJournalBefore = scalar(db, "SELECT count(*) FROM economy_double_entry_journal WHERE reason_opcode=0xAFE6");
      drain(channel);
      need(P12WaveRouter.tryHandle(ctx, session, adoptPetPacket(ItemHash.of(petVendor), ItemHash.of(petEligible))),
          "eligible content shop pet 0xAFE6 must be handled");
      List<Packet> okFrames = drain(channel);
      var route = P12BinaryWireCodec.route(P12InventoryTransformService.OP_SHOP_ADOPT_PET);
      Packet reply = okFrames.stream().filter(p -> p.opcode() == route.s2cOpcode()).findFirst().orElse(null);
      need(reply != null, "eligible content shop pet 0xAFE6 must emit reply packet");
      Map<String, Object> decoded = P12BinaryWireCodec.decodeReply(route, reply.body());
      need(((Number) decoded.get("Result")).intValue() == 0, "eligible content shop pet 0xAFE6 must return Result=0");
      need(scalar(db, "SELECT gold FROM game_character WHERE id=1") == INITIAL_GOLD - 800L,
          "eligible content shop pet 0xAFE6 must deduct 800 gold");
      need(scalar(db, "SELECT count(*) FROM character_inventory WHERE character_id=1 AND item_id='" + petEligible + "' AND tab=6") == 1L,
          "eligible content shop pet 0xAFE6 must grant pet into PET_TAB=6");
      need(scalar(db, "SELECT count(*) FROM economy_double_entry_journal WHERE reason_opcode=0xAFE6") == adoptJournalBefore + 4L,
          "eligible content shop pet 0xAFE6 must write 4 balanced ledger rows");
      assertBalancedJournal(db);
    } finally {
      session.actorStatusValues(priorStatus);
      try (var connection = db.open(); var sql = connection.createStatement()) {
        sql.execute("DELETE FROM character_inventory WHERE character_id=1 AND item_id='" + petEligible + "'");
        sql.execute("DELETE FROM p12_content_shop_item WHERE shop_entry_id IN "
            + "('pet:eligible','pet:empty_shop','pet:wrong_tab','pet:high_level','pet:wrong_class')");
        sql.execute("DELETE FROM SellItem WHERE row_id IN (201, 204, 205)");
        sql.execute("DELETE FROM ItemInfo WHERE row_id IN (201, 202, 203, 204, 205)");
        sql.execute("DELETE FROM FixedNpcInfo WHERE row_id=2");
        sql.execute("DELETE FROM ShopInfo WHERE row_id=20");
      }
      updateGold(db, INITIAL_GOLD);
      P12EconomyService.clearArbitrageCache(db);
    }
  }

  private static void verifyNpcSellEligibilityGuard(
      Database db, GameHandler handler, Session session, EmbeddedChannel channel) throws Exception {
    try (var connection = db.open(); var sql = connection.createStatement()) {
      ensureColumn(connection, "character_inventory", "is_locked", "is_locked INTEGER NOT NULL DEFAULT 0");
      sql.execute("INSERT OR IGNORE INTO inventory_tab_map VALUES"
          + "(8,'ROLE','QUEST_TAB','任务',''),(9,'ROLE','PENDING','待领','')");
      sql.execute("INSERT INTO ItemInfo(row_id, Id, SellPrice, PriceCategory, Grade, ItemLevel, "
          + "CanSellTotheShop, MaxStackCount, InventoryTab) VALUES"
          + "(105, 'Boundary_QuestMeta_Item', 150, 'NORMAL', 'COMMON', 1, 'true', 99, 'QUEST_TAB'),"
          + "(106, 'Boundary_PendingMeta_Item', 150, 'NORMAL', 'COMMON', 1, 'true', 99, 'PENDING')");
      sql.execute("INSERT INTO character_inventory(id, character_id, item_row_id, item_id, tab, "
          + "slot_key, slot_index, item_serial, item_serial_hi, stack_count, grade, durability, "
          + "enhance_level, equipped, is_locked) VALUES"
          + "(41, 1, 102, '" + ITEM_NORMAL + "', 8, 524288, 0, 41001, 1, 1, 'COMMON', 100.0, 0, 0, 0),"
          + "(42, 1, 102, '" + ITEM_NORMAL + "', 9, 589824, 0, 41002, 1, 1, 'COMMON', 100.0, 0, 0, 0),"
          + "(43, 1, 102, '" + ITEM_NORMAL + "', 4, 262144, 0, 41003, 1, 1, 'COMMON', 100.0, 0, 0, 0),"
          + "(44, 1, 105, 'Boundary_QuestMeta_Item', 3, 196620, 12, 41004, 1, 1, 'COMMON', 100.0, 0, 0, 0),"
          + "(45, 1, 106, 'Boundary_PendingMeta_Item', 3, 196621, 13, 41005, 1, 1, 'COMMON', 100.0, 0, 0, 0),"
          + "(46, 1, 102, '" + ITEM_NORMAL + "', 0, 1, 1, 41006, 1, 1, 'COMMON', 100.0, 0, 0, 1),"
          + "(47, 1, 102, '" + ITEM_NORMAL + "', 3, 196622, 14, 41007, 1, 1, 'COMMON', 100.0, 0, 0, 0)");
    }
    try {
      String before = snapshot(db);
      long salesBefore = scalar(db, "SELECT count(*) FROM track2_merchant_sale");
      long journalBefore = journalCount(db);
      int[][] forbidden = {{8, 0}, {9, 0}, {4, 0}, {3, 12}, {3, 13}, {0, 1}};
      String[] labels = {
        "mapped QUEST_TAB", "mapped PENDING", "default tab=4",
        "ItemInfo QUEST_TAB", "ItemInfo PENDING", "is_locked=1"
      };
      for (int i = 0; i < forbidden.length; i++) {
        int tab = forbidden[i][0];
        int slot = forbidden[i][1];
        handler.onPacket(session, sellPacket(tab, slot, 1));
        assertSingleRejection(drain(channel), "0xBE87 " + labels[i]);
        expectDirectFailure(BusinessRejectionException.class,
            () -> TownShopSync.sell(db, 1, VENDOR, tab, slot, 1),
            "direct 0xBE87 " + labels[i]);
      }
      need(before.equals(snapshot(db)), "rejected eligibility sales mutated wallet or inventory");
      need(scalar(db, "SELECT count(*) FROM track2_merchant_sale") == salesBefore,
          "rejected eligibility sales wrote buyback rows");
      need(journalCount(db) == journalBefore, "rejected eligibility sales wrote journal rows");

      handler.onPacket(session, sellPacket(3, 14, 1));
      List<Packet> okFrames = drain(channel);
      need(okFrames.stream().anyMatch(p -> p.opcode() == 0x8A17),
          "unlocked normal item 0xBE87 sell must succeed");
      need(scalar(db, "SELECT gold FROM game_character WHERE id=1") == INITIAL_GOLD + 100L,
          "unlocked normal item sell must credit 100 gold");
      need(scalar(db, "SELECT count(*) FROM character_inventory WHERE id=47") == 0L,
          "unlocked normal item row must be deleted after full sell");
    } finally {
      try (var connection = db.open(); var sql = connection.createStatement()) {
        sql.execute("DELETE FROM character_inventory WHERE id BETWEEN 41 AND 47");
        sql.execute("DELETE FROM ItemInfo WHERE row_id IN (105, 106)");
        sql.execute("DELETE FROM inventory_tab_map WHERE tab_value IN (8, 9)");
        sql.execute("DELETE FROM track2_merchant_sale WHERE owner=1 AND original_instance=47");
      }
      updateGold(db, INITIAL_GOLD);
    }
  }

  private static void verifyFullSellElevenAuxCleanupAndPartialPreserve(
      Database db, GameHandler handler, Session session, EmbeddedChannel channel) throws Exception {
    long fullRow = 50L;
    long partialRow = 51L;
    long fullSerial = (50050L & 0xFFFFFFFFL) | (2L << 32);
    long partialSerial = (50051L & 0xFFFFFFFFL) | (2L << 32);
    try (var connection = db.open(); var sql = connection.createStatement()) {
      sql.execute("CREATE TABLE IF NOT EXISTS economy_enhance_pity("
          + "instance_id INTEGER PRIMARY KEY, item_uid INTEGER NOT NULL, level INTEGER NOT NULL, misses INTEGER NOT NULL)");
      sql.execute("CREATE TABLE IF NOT EXISTS p3_dye("
          + "instance INTEGER NOT NULL, channel INTEGER NOT NULL, color INTEGER NOT NULL, PRIMARY KEY(instance, channel))");
      sql.execute("CREATE TABLE IF NOT EXISTS character_item_enchants("
          + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, inventory_id INTEGER NOT NULL, "
          + "slot_index INTEGER NOT NULL, enchant_id TEXT NOT NULL, scroll_item_id TEXT NOT NULL, "
          + "grade TEXT NOT NULL DEFAULT '', stat_key TEXT NOT NULL DEFAULT '', "
          + "increase_type TEXT NOT NULL DEFAULT 'PLUS', stat_value REAL NOT NULL DEFAULT 0.0, "
          + "relative_rate REAL NOT NULL DEFAULT 0.0, market_product_id INTEGER NOT NULL DEFAULT 0, "
          + "applied_at INTEGER NOT NULL, UNIQUE(inventory_id, slot_index))");
      sql.execute("CREATE TABLE IF NOT EXISTS p12_item_jewel_sockets("
          + "character_id INTEGER NOT NULL, item_row_id INTEGER NOT NULL, socket_count INTEGER NOT NULL DEFAULT 1, "
          + "primary_socket_shape_id TEXT NOT NULL DEFAULT '', secondary_socket_shape_id TEXT NOT NULL DEFAULT '', "
          + "primary_jewel_id TEXT NOT NULL DEFAULT '', secondary_jewel_id TEXT NOT NULL DEFAULT '', "
          + "updated_at INTEGER NOT NULL, PRIMARY KEY(character_id, item_row_id))");
      sql.execute("CREATE TABLE IF NOT EXISTS p12_item_star_engrave("
          + "character_id INTEGER NOT NULL, item_row_id INTEGER NOT NULL, star_level INTEGER NOT NULL DEFAULT 1, "
          + "updated_at INTEGER NOT NULL, PRIMARY KEY(character_id, item_row_id))");
      sql.execute("CREATE TABLE IF NOT EXISTS p12_item_star_engrave_pieces("
          + "character_id INTEGER NOT NULL, item_row_id INTEGER NOT NULL, piece_slot INTEGER NOT NULL, "
          + "active INTEGER NOT NULL DEFAULT 1, attempt_count INTEGER NOT NULL DEFAULT 1, "
          + "updated_at INTEGER NOT NULL, PRIMARY KEY(character_id, item_row_id, piece_slot))");
      sql.execute("CREATE TABLE IF NOT EXISTS p12_base_status_state("
          + "character_id INTEGER NOT NULL, instance_id INTEGER NOT NULL, base_status_id TEXT NOT NULL, "
          + "current_value REAL NOT NULL DEFAULT 10.0, increase_steps INTEGER NOT NULL DEFAULT 1, "
          + "override_count INTEGER NOT NULL DEFAULT 0, block_expiration_ms INTEGER NOT NULL DEFAULT 0, "
          + "updated_at INTEGER NOT NULL, PRIMARY KEY(character_id, instance_id))");
      sql.execute("CREATE TABLE IF NOT EXISTS p12_dice_reforge_state("
          + "character_id INTEGER NOT NULL, instance_id INTEGER NOT NULL, option_slot INTEGER NOT NULL, "
          + "event_option_id TEXT NOT NULL, reforge_count INTEGER NOT NULL DEFAULT 1, "
          + "updated_at INTEGER NOT NULL, PRIMARY KEY(character_id, instance_id, option_slot))");
      sql.execute("CREATE TABLE IF NOT EXISTS p12_equipment_given_name("
          + "character_id INTEGER NOT NULL, item_serial INTEGER NOT NULL, given_name TEXT NOT NULL, "
          + "updated_at INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(character_id, item_serial))");
      sql.execute("INSERT INTO character_inventory(id, character_id, item_row_id, item_id, tab, "
          + "slot_key, slot_index, item_serial, item_serial_hi, stack_count, grade, durability, "
          + "enhance_level, equipped) VALUES"
          + "(" + fullRow + ", 1, 102, '" + ITEM_NORMAL + "', 3, 196623, 15, 50050, 2, 1, 'COMMON', 100.0, 0, 0),"
          + "(" + partialRow + ", 1, 102, '" + ITEM_NORMAL + "', 3, 196624, 16, 50051, 2, 5, 'COMMON', 100.0, 0, 0)");
      seedAllElevenAuxForRow(sql, fullRow, fullSerial);
      seedAllElevenAuxForRow(sql, partialRow, partialSerial);
    }
    try {
      // Partial stack sell must preserve all 11 aux tables for partialRow
      handler.onPacket(session, sellPacket(3, 16, 2));
      need(drain(channel).stream().anyMatch(p -> p.opcode() == 0x8A17),
          "partial stack 0xBE87 sell must succeed");
      need(scalar(db, "SELECT stack_count FROM character_inventory WHERE id=" + partialRow) == 3L,
          "partial stack count must drop from 5 to 3");
      assertElevenAuxCount(db, partialRow, partialSerial, 1L, "partial 0xBE87 sell preserves aux");

      // Full stack sell must clean all 11 aux tables for fullRow while keeping buyback intact
      handler.onPacket(session, sellPacket(3, 15, 1));
      need(drain(channel).stream().anyMatch(p -> p.opcode() == 0x8A17),
          "full stack 0xBE87 sell must succeed");
      need(scalar(db, "SELECT count(*) FROM character_inventory WHERE id=" + fullRow) == 0L,
          "full stack row must be deleted");
      assertElevenAuxCount(db, fullRow, fullSerial, 0L, "full 0xBE87 sell cleans all 11 aux tables");
      assertElevenAuxCount(db, partialRow, partialSerial, 1L, "full sell must not touch sibling aux");

      var buyBack = new BuyBackService(db);
      var offers = buyBack.list(1L, VENDOR);
      need(!offers.isEmpty(), "full 0xBE87 sell must preserve buyback offer");
      BuyBackService.Offer fullOffer = offers.stream()
          .filter(o -> o.count() == 1 && ITEM_NORMAL.equals(o.item()))
          .findFirst().orElseThrow();
      BuyBackService.Restored restored = buyBack.restore(1L, VENDOR, fullOffer.ticket());
      need(restored.instance() == fullRow, "buyback restore must recover original full-sold instance");
      need(scalar(db, "SELECT count(*) FROM p3_dye WHERE instance=" + fullRow) == 1L,
          "buyback restore must recover captured dye snapshot");
      need(scalar(db, "SELECT count(*) FROM equipment_instance_status WHERE instance_id=" + fullRow) == 1L,
          "buyback restore must recover captured status snapshot");
    } finally {
      try (var connection = db.open(); var sql = connection.createStatement()) {
        sql.execute("DELETE FROM track2_merchant_sale WHERE owner=1 AND original_instance IN (" + fullRow + ", " + partialRow + ")");
        sql.execute("DELETE FROM character_inventory WHERE id IN (" + fullRow + ", " + partialRow + ")");
        sql.execute("DELETE FROM equipment_instance_status WHERE instance_id IN (" + fullRow + ", " + partialRow + ")");
        sql.execute("DELETE FROM economy_enhance_pity WHERE instance_id IN (" + fullRow + ", " + partialRow + ")");
        sql.execute("DELETE FROM p3_dye WHERE instance IN (" + fullRow + ", " + partialRow + ")");
        sql.execute("DELETE FROM character_item_enchants WHERE inventory_id IN (" + fullRow + ", " + partialRow + ")");
        sql.execute("DELETE FROM solo_enhance_blessing WHERE instance_id IN (" + fullRow + ", " + partialRow + ")");
        sql.execute("DELETE FROM p12_item_jewel_sockets WHERE item_row_id IN (" + fullRow + ", " + partialRow + ")");
        sql.execute("DELETE FROM p12_item_star_engrave WHERE item_row_id IN (" + fullRow + ", " + partialRow + ")");
        sql.execute("DELETE FROM p12_item_star_engrave_pieces WHERE item_row_id IN (" + fullRow + ", " + partialRow + ")");
        sql.execute("DELETE FROM p12_base_status_state WHERE instance_id IN (" + fullRow + ", " + partialRow + ")");
        sql.execute("DELETE FROM p12_dice_reforge_state WHERE instance_id IN (" + fullRow + ", " + partialRow + ")");
        sql.execute("DELETE FROM p12_equipment_given_name WHERE item_serial IN (" + fullSerial + ", " + partialSerial + ")");
      }
      updateGold(db, INITIAL_GOLD);
    }
  }

  private static void seedAllElevenAuxForRow(java.sql.Statement sql, long rowId, long fullSerial)
      throws SQLException {
    sql.execute("INSERT INTO equipment_instance_status VALUES (" + rowId + ",'OPTION','ATK',55.0,'ROLL')");
    sql.execute("INSERT INTO economy_enhance_pity VALUES (" + rowId + "," + fullSerial + ",7,3)");
    sql.execute("INSERT INTO p3_dye VALUES (" + rowId + ",0,1122867)");
    sql.execute("INSERT INTO character_item_enchants(character_id,inventory_id,slot_index,enchant_id,scroll_item_id,applied_at) "
        + "VALUES (1," + rowId + ",0,'ENCH_ATK','Scroll_01',1000)");
    sql.execute("INSERT INTO solo_enhance_blessing VALUES (" + rowId + ",1,2)");
    sql.execute("INSERT INTO p12_item_jewel_sockets VALUES (1," + rowId + ",1,'CIRCLE','','Jewel_01','',1000)");
    sql.execute("INSERT INTO p12_item_star_engrave VALUES (1," + rowId + ",3,1000)");
    sql.execute("INSERT INTO p12_item_star_engrave_pieces VALUES (1," + rowId + ",0,1,2,1000)");
    sql.execute("INSERT INTO p12_base_status_state VALUES (1," + rowId + ",'ATK',24.5,2,0,0,1000)");
    sql.execute("INSERT INTO p12_dice_reforge_state VALUES (1," + rowId + ",0,'OPT_CRIT',1,1000)");
    sql.execute("INSERT INTO p12_equipment_given_name(character_id,item_serial,given_name,updated_at) "
        + "VALUES (1," + fullSerial + ",'HeroBlade',1000)");
  }

  private static void assertElevenAuxCount(
      Database db, long rowId, long fullSerial, long expected, String label) throws SQLException {
    String[][] queries = {
      {"equipment_instance_status", "SELECT count(*) FROM equipment_instance_status WHERE instance_id=" + rowId},
      {"economy_enhance_pity", "SELECT count(*) FROM economy_enhance_pity WHERE instance_id=" + rowId},
      {"p3_dye", "SELECT count(*) FROM p3_dye WHERE instance=" + rowId},
      {"character_item_enchants", "SELECT count(*) FROM character_item_enchants WHERE inventory_id=" + rowId},
      {"solo_enhance_blessing", "SELECT count(*) FROM solo_enhance_blessing WHERE character_id=1 AND instance_id=" + rowId},
      {"p12_item_jewel_sockets", "SELECT count(*) FROM p12_item_jewel_sockets WHERE character_id=1 AND item_row_id=" + rowId},
      {"p12_item_star_engrave", "SELECT count(*) FROM p12_item_star_engrave WHERE character_id=1 AND item_row_id=" + rowId},
      {"p12_item_star_engrave_pieces", "SELECT count(*) FROM p12_item_star_engrave_pieces WHERE character_id=1 AND item_row_id=" + rowId},
      {"p12_base_status_state", "SELECT count(*) FROM p12_base_status_state WHERE character_id=1 AND instance_id=" + rowId},
      {"p12_dice_reforge_state", "SELECT count(*) FROM p12_dice_reforge_state WHERE character_id=1 AND instance_id=" + rowId},
      {"p12_equipment_given_name", "SELECT count(*) FROM p12_equipment_given_name WHERE character_id=1 AND item_serial=" + fullSerial}
    };
    for (String[] q : queries) {
      long actual = scalar(db, q[1]);
      need(actual == expected, label + ": table=" + q[0] + " expected=" + expected + " actual=" + actual);
    }
  }

  private static void assertAdoptPetRejected(
      GameContext ctx, Session session, EmbeddedChannel channel, Packet packet, String label) {
    drain(channel);
    need(P12WaveRouter.tryHandle(ctx, session, packet), label + ": route must handle 0xAFE6");
    List<Packet> frames = drain(channel);
    var route = P12BinaryWireCodec.route(P12InventoryTransformService.OP_SHOP_ADOPT_PET);
    need(frames.size() == 1 && frames.get(0).opcode() == route.s2cOpcode(),
        label + ": expected single 0xAFE6 reply frame, got " + frames.size());
    Map<String, Object> decoded = P12BinaryWireCodec.decodeReply(route, frames.get(0).body());
    need(((Number) decoded.get("Result")).intValue() == 1, label + ": expected Result=1");
  }

  private static Packet adoptPetPacket(int... words) {
    var writer = new PacketWriter();
    for (int word : words) {
      writer.u32(Integer.toUnsignedLong(word));
    }
    return signedPacket(P12InventoryTransformService.OP_SHOP_ADOPT_PET, writer.toByteArray());
  }

  private static Packet signedPacket(int opcode, byte[] body) {
    byte[] wire = Arrays.copyOf(body, body.length + 3);
    byte[] frame = new PacketWriter().u16(FrameCodec.HEADER_LEN + wire.length)
        .u16(FrameCodec.HASH_NETSTREAM).u16(opcode).bytes(body).u8(0).toByteArray();
    int crc = 0;
    for (byte part : frame) {
      crc ^= (part & 255) << 8;
      for (int i = 0; i < 8; i++) {
        crc = (crc << 1 ^ ((crc & 32768) == 0 ? 0 : 0x8005)) & 65535;
      }
    }
    wire[wire.length - 2] = (byte) (crc >>> 8);
    wire[wire.length - 1] = (byte) crc;
    return new Packet(opcode, wire);
  }

  private static long journalCount(Database db) throws SQLException {
    if (scalar(db, "SELECT count(*) FROM sqlite_master WHERE type='table' AND name='economy_double_entry_journal'") == 0L) {
      return 0L;
    }
    return scalar(db, "SELECT count(*) FROM economy_double_entry_journal");
  }

  private static long txCount(Database db, int opcode) throws SQLException {
    if (scalar(db, "SELECT count(*) FROM sqlite_master WHERE type='table' AND name='economy_ledger_tx'") == 0L) {
      return 0L;
    }
    return scalar(db, "SELECT count(*) FROM economy_ledger_tx WHERE reason_opcode=" + opcode);
  }

  private static long scalar(Database db, String sql) throws SQLException {
    try (var connection = db.open();
        var statement = connection.createStatement();
        var rows = statement.executeQuery(sql)) {
      return rows.next() ? rows.getLong(1) : 0L;
    }
  }

  private static void assertBalancedJournal(Database db) throws SQLException {
    long unbalanced = scalar(db, """
        SELECT count(*) FROM (
          SELECT tx_id, pair_no FROM economy_double_entry_journal
          GROUP BY tx_id, pair_no
          HAVING count(*)<>2 OR sum(delta_amount)<>0 OR sum(side)<>0
            OR count(DISTINCT asset_type)<>1 OR count(DISTINCT item_uid)<>1
            OR count(DISTINCT source_account)<>1 OR count(DISTINCT sink_account)<>1
        )
        """);
    need(unbalanced == 0, "unbalanced double-entry journal rows detected: " + unbalanced);
  }

  private static Packet sellPacket(int tab, int slot, int count) {
    return new Packet(0xBE87,
        new PacketWriter().u32(ItemHash.of(VENDOR)).u32(tab).u32(slot).u32(count).toByteArray());
  }

  private static Packet buyPacket(int offerId, int quantity) {
    return new Packet(0x2878,
        new PacketWriter().u32(ItemHash.of(VENDOR)).u16(offerId).u16(quantity).u32(0).toByteArray());
  }

  private static void updateGold(Database db, long gold) throws SQLException {
    try (var connection = db.open();
        var update = connection.prepareStatement("UPDATE game_character SET gold=? WHERE id=1")) {
      update.setLong(1, gold);
      need(update.executeUpdate() == 1, "wallet update failed");
    }
  }

  private static String snapshot(Database db) throws SQLException {
    var out = new StringBuilder();
    try (var connection = db.open(); var sql = connection.createStatement()) {
      try (var wallet = sql.executeQuery("SELECT gold, dia FROM game_character WHERE id=1")) {
        need(wallet.next(), "wallet row missing");
        out.append("gold=").append(wallet.getLong(1)).append(",dia=").append(wallet.getLong(2));
      }
      try (var items = sql.executeQuery(
          "SELECT id, item_id, tab, slot_index, item_serial, item_serial_hi, stack_count "
              + "FROM character_inventory WHERE character_id=1 ORDER BY id")) {
        while (items.next()) {
          out.append('|').append(items.getLong(1)).append(':').append(items.getString(2))
              .append(':').append(items.getInt(3)).append(':').append(items.getInt(4))
              .append(':').append(items.getLong(5)).append(':').append(items.getLong(6))
              .append(':').append(items.getInt(7));
        }
      }
    }
    return out.toString();
  }

  private static void assertSingleRejection(List<Packet> packets, String label) {
    need(packets.size() == 1 && packets.get(0).opcode() == 3695,
        label + ": expected exactly 1 opcode=3695 packet, got " + packets.size());
  }

  private static List<Packet> drain(EmbeddedChannel channel) {
    var result = new ArrayList<Packet>();
    for (ByteBuf data = channel.readOutbound(); data != null; data = channel.readOutbound()) {
      try {
        int length = data.readUnsignedShortLE();
        data.readUnsignedShortLE();
        int opcode = data.readUnsignedShortLE();
        need(length == data.readableBytes() + FrameCodec.HEADER_LEN, "frame length mismatch");
        byte[] body = new byte[data.readableBytes()];
        data.readBytes(body);
        result.add(new Packet(opcode, body));
      } finally {
        data.release();
      }
    }
    return result;
  }

  @FunctionalInterface
  private interface ThrowingCall {
    void run() throws Exception;
  }

  private static void expectDirectFailure(
      Class<? extends Throwable> expectedType, ThrowingCall call, String label) throws Exception {
    try {
      call.run();
    } catch (Throwable failure) {
      if (expectedType.isInstance(failure)) {
        return;
      }
      throw new AssertionError(label + ": expected " + expectedType.getName() + ", got " + failure, failure);
    }
    throw new AssertionError(label + ": expected " + expectedType.getName() + " but succeeded");
  }

  private static void deleteTree(Path root) throws Exception {
    if (!Files.exists(root)) {
      return;
    }
    try (var walk = Files.walk(root)) {
      for (Path path : walk.sorted((a, b) -> b.compareTo(a)).toList()) {
        Files.deleteIfExists(path);
      }
    }
  }

  private static void need(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }
}
