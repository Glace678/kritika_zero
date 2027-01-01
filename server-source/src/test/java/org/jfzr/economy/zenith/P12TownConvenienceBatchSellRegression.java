/* 【模块职责】验证 P12TownConvenienceService 批量售卖、回购持久化重登恢复、在线门控拒绝、原子回滚与缺表兼容。
 * 【上游入口与下游输出】独立创建临时库，经 P12WaveRouter/P12InventoryTransformService/BuyBackService 验证完整闭环。
 * 【线程模型与不变量】全部测试在隔离临时库运行，使用 EmbeddedChannel 模拟在线会话并校验复式账本与外键完整性。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改 P12TownConvenienceService 或 InventoryActionDao 后务必复跑本回归。
 */

package org.jfzr.economy.zenith;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.economy.BuyBackService;
import org.jfzr.feature.P12InventoryTransformService;
import org.jfzr.feature.P12StockSaveBridge;
import org.jfzr.feature.P12TownConvenienceService;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.feature.WriteTxn;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.ItemHash;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class P12TownConvenienceBatchSellRegression {
  private static final String VENDOR = "Gilbert";
  private static final String JOURNAL = "SELECT count(*) FROM economy_double_entry_journal";

  private P12TownConvenienceBatchSellRegression() {}

  public static void main(String[] args) throws Exception {
    int total = 0;
    total += verifyCase1RealDeductionBuyBackAndReloginRestore();
    total += verifyCase2OnlineStockSyncDisabledRejectsFakeCount();
    total += verifyCase3InvalidInputsAndInsufficientStackAtomicRollback();
    total += verifyCase4MissingEnhancePityTableCompatibility();
    total += verifyCase5UnsnapshottedExtendedGrowthTablesFailClosed();
    total += verifyCase6PartialStackSyncRemainingCount();
    total += verifyCase7ConcurrentDualRequestReplayNoDoubleGoldOrPreview();
    System.out.println("PASS P12TownConvenienceBatchSellRegression checks=" + total);
  }

  private static int verifyCase1RealDeductionBuyBackAndReloginRestore() throws Exception {
    try (var fx = new LedgerFixture()) {
      prepareFullBuyBackSchema(fx);
      fx.exec("UPDATE ItemInfo SET SellPrice=1200, CanSellTotheShop='true' WHERE row_id=3");
      long bladeId = fx.insert(1, 0, 0, 8101L, 3, 1);
      fx.exec("INSERT INTO p3_dye(instance,channel,color) VALUES (?,0,1122867),(?,1,4478310)", bladeId, bladeId);
      fx.exec("INSERT INTO equipment_instance_status(instance_id,kind,status_key,value,source) VALUES (?,'OPTION','ATK',55.0,'ROLL')", bladeId);
      fx.exec("INSERT INTO solo_enhance_blessing(instance_id,character_id,misses) VALUES (?,1,3)", bladeId);
      fx.exec("INSERT INTO economy_enhance_pity(instance_id,item_uid,level,misses) VALUES (?,8101,7,4)", bladeId);
      fx.insert(1, 1, 1, 8102L, 2, 5);

      byte[] batchBody = buildBatchSell(ItemHash.of(VENDOR), new int[][] {{0, 0, 1}, {1, 1, 2}});
      var ch = new EmbeddedChannel();
      try (var ctx = openGameContext(fx.directory, fx.db)) {
        Session online = makeOnlineSession(ctx, "case1-a", ch, 1);
        drainPackets(ch);
        fx.check(
            P12WaveRouter.tryHandle(
                ctx, online, LedgerFixture.signed(P12InventoryTransformService.OP_SHOP_SELL_ITEMS, batchBody)),
            "online batch sell handled");
        List<Packet> frames = drainPackets(ch);
        fx.check(frames.stream().anyMatch(p -> p.opcode() == 9317), "gold sync 9317 emitted");
        fx.check(frames.stream().filter(p -> p.opcode() == 60812).count() == 2, "two 60812 slot updates emitted");
        fx.check(frames.stream().anyMatch(p -> p.opcode() == 0x1561), "rebuy list 0x1561 emitted after batch sell");
        fx.wallet(1, 1_001_700L, 10_000L);
        fx.check(fx.value("SELECT count(*) FROM character_inventory WHERE id=?", bladeId) == 0, "blade row deleted");
        fx.check(fx.value("SELECT stack_count FROM character_inventory WHERE character_id=1 AND tab=1 AND slot_index=1") == 3, "potion stack reduced to 3");
        fx.check(fx.value("SELECT count(*) FROM p3_dye WHERE instance=?", bladeId) == 0, "p3_dye cleaned");
        fx.check(fx.value("SELECT count(*) FROM equipment_instance_status WHERE instance_id=?", bladeId) == 0, "status cleaned");
        fx.check(fx.value("SELECT count(*) FROM solo_enhance_blessing WHERE instance_id=?", bladeId) == 0, "blessing cleaned");
        fx.check(fx.value("SELECT count(*) FROM economy_enhance_pity WHERE instance_id=?", bladeId) == 0, "pity cleaned");
        fx.check(fx.value(JOURNAL + " WHERE reason_opcode=0xFA1F") == 8, "exact 8 JOURNAL rows for 2-slot buyback sale");
        fx.check(fx.value("SELECT count(*) FROM economy_ledger_tx WHERE reason_opcode=0xFA1F AND request_key LIKE 'town-full:sell:%'") == 1, "full-stack batch sale ticket key recorded");
        fx.check(fx.value("SELECT count(*) FROM economy_ledger_tx WHERE reason_opcode=0xFA1F AND request_key LIKE 'town-partial:sell:%'") == 1, "partial-stack batch sale ticket key recorded");
        fx.check(fx.value("SELECT count(*) FROM track2_merchant_sale WHERE owner=1 AND vendor=?", VENDOR) == 2, "2 buyback rows saved");
        fx.check(fx.value("SELECT count(*) FROM track2_merchant_sale s JOIN track2_merchant_preview p ON p.sale=s.id WHERE s.owner=1 AND s.vendor=?", VENDOR) == 2, "2 paired track2_merchant_preview rows saved");
        fx.check(fx.value("SELECT count(*) FROM track2_merchant_dye") == 2, "2 buyback dye rows saved");
        fx.check(fx.value("SELECT count(*) FROM track2_merchant_pity") == 1, "1 buyback pity row saved");
        fx.check(fx.value("SELECT count(*) FROM track2_merchant_status") == 1, "1 buyback status row saved");
        P12WaveRouter.shutdownBatchEngine(fx.db);
      } finally {
        P12WaveRouter.shutdownBatchEngine(fx.db);
        ch.finishAndReleaseAll();
      }

      // Simulate relogin after closing session/context by reopening the SQLite DB from disk.
      var reloginCh = new EmbeddedChannel();
      try (var reopenedDb =
          new Database(
              fx.directory.resolve("fixture.db").toString(), SoloBalance.from(new Properties()));
          Connection conn = reopenedDb.open()) {
        Session relogin = makeOnlineSession(null, "case1-relogin", reloginCh, 1);
        fx.check(relogin.characterId() == 1, "relogin session bound to character 1");
        var buyBack = new BuyBackService(reopenedDb);
        List<BuyBackService.Offer> offers = buyBack.list(1L, VENDOR);
        fx.check(offers.size() == 2, "relogin buyback list has 2 offers");
        BuyBackService.Offer bladeOffer =
            offers.stream().filter(o -> "Blade".equals(o.item())).findFirst().orElseThrow();
        BuyBackService.Offer potionOffer =
            offers.stream().filter(o -> "Potion".equals(o.item())).findFirst().orElseThrow();
        fx.check(bladeOffer.total() == 1200L && bladeOffer.count() == 1, "blade offer is 1:1 original price 1200");
        fx.check(potionOffer.total() == 500L && potionOffer.count() == 2, "potion offer is 1:1 original price 500");

        BuyBackService.Restored restoredBlade = buyBack.restore(1L, VENDOR, bladeOffer.ticket());
        fx.check(restoredBlade.instance() == bladeId, "full-stack blade restored with original instance id");
        fx.check(UnifiedGameLedgerRepository.scalar(conn, "SELECT count(*) FROM p3_dye WHERE instance=? AND channel=0 AND color=1122867", bladeId) == 1, "dye ch0 restored");
        fx.check(UnifiedGameLedgerRepository.scalar(conn, "SELECT count(*) FROM p3_dye WHERE instance=? AND channel=1 AND color=4478310", bladeId) == 1, "dye ch1 restored");
        fx.check(UnifiedGameLedgerRepository.scalar(conn, "SELECT count(*) FROM equipment_instance_status WHERE instance_id=? AND status_key='ATK'", bladeId) == 1, "status restored");
        fx.check(UnifiedGameLedgerRepository.scalar(conn, "SELECT misses FROM economy_enhance_pity WHERE instance_id=?", bladeId) == 4, "pity restored");
        fx.check(UnifiedGameLedgerRepository.scalar(conn, "SELECT misses FROM solo_enhance_blessing WHERE instance_id=?", bladeId) == 3, "blessing restored");

        BuyBackService.Restored restoredPotion = buyBack.restore(1L, VENDOR, potionOffer.ticket());
        fx.check(restoredPotion.instance() > 0L, "partial potion stack restored");
        long restoredPotionUid =
            UnifiedGameLedgerRepository.scalar(
                conn,
                "SELECT (coalesce(item_serial_hi,0)<<32)|(item_serial&4294967295) FROM character_inventory WHERE id=?",
                restoredPotion.instance());
        fx.check(restoredPotionUid != 0L && restoredPotionUid != 8102L, "partial potion restore allocates new UID");
        fx.check(UnifiedGameLedgerRepository.scalar(conn, "SELECT gold FROM game_character WHERE id=1") == 1_000_000L, "wallet restored to 1000000 after 1:1 buyback");
        fx.check(buyBack.list(1L, VENDOR).isEmpty(), "buyback list empty after restoring both offers");
        fx.check(UnifiedGameLedgerRepository.scalar(conn, "SELECT count(*) FROM economy_ledger_tx WHERE reason_opcode=0xBF00 AND request_key=?", "town-full:restore:" + bladeOffer.ticket() + ":1:" + VENDOR) == 1, "full-stack buyback restore tx recorded");
        fx.check(UnifiedGameLedgerRepository.scalar(conn, "SELECT count(*) FROM economy_ledger_tx WHERE reason_opcode=0xBF00 AND request_key=?", "town-partial:restore:" + potionOffer.ticket() + ":1:" + VENDOR) == 1, "partial-stack buyback restore tx recorded");
        fx.check(UnifiedGameLedgerRepository.scalar(conn, JOURNAL + " WHERE reason_opcode=0xBF00") == 8, "exact 8 JOURNAL rows for 2 buyback restores");
        fx.check(UnifiedGameLedgerRepository.scalar(conn, "SELECT coalesce(sum(CASE WHEN side=-1 AND source_account='character:1' THEN delta_amount WHEN side=1 AND sink_account='character:1' THEN delta_amount ELSE 0 END),0) FROM economy_double_entry_journal WHERE asset_type='GOLD'") == 0L, "net GOLD journal delta is 0 after roundtrip");
        fx.check(UnifiedGameLedgerRepository.scalar(conn, "SELECT coalesce(sum(CASE WHEN side=-1 AND source_account='character:1' THEN delta_amount WHEN side=1 AND sink_account='character:1' THEN delta_amount ELSE 0 END),0) FROM economy_double_entry_journal WHERE asset_type='ITEM:Blade'") == 0L, "net Blade journal delta is 0 after roundtrip");
        fx.check(UnifiedGameLedgerRepository.scalar(conn, "SELECT coalesce(sum(CASE WHEN side=-1 AND source_account='character:1' THEN delta_amount WHEN side=1 AND sink_account='character:1' THEN delta_amount ELSE 0 END),0) FROM economy_double_entry_journal WHERE asset_type='ITEM:Potion'") == 0L, "net Potion journal delta is 0 after roundtrip");
        fx.check(UnifiedGameLedgerRepository.scalar(conn, "SELECT count(*) FROM pragma_foreign_key_check") == 0, "foreign keys clean after buyback");
      } finally {
        reloginCh.finishAndReleaseAll();
      }
      return fx.checks();
    }
  }

  private static int verifyCase2OnlineStockSyncDisabledRejectsFakeCount() throws Exception {
    try (var fx = new LedgerFixture()) {
      prepareFullBuyBackSchema(fx);
      fx.insert(1, 1, 0, 8201L, 2, 4);
      byte[] batchBody = buildBatchSell(ItemHash.of(VENDOR), new int[][] {{1, 0, 2}});
      var ch = new EmbeddedChannel();
      String prev = System.getProperty(P12StockSaveBridge.STOCK_SYNC_FLAG);
      try (var ctx = openGameContext(fx.directory, fx.db)) {
        Session online = makeOnlineSession(ctx, "case2", ch, 1);
        System.setProperty(P12StockSaveBridge.STOCK_SYNC_FLAG, "false");
        Map<String, Object> overrides = new HashMap<>();
        var stateDao = new P12WaveStateDao(fx.db);
        P12InventoryTransformService.handle(
            stateDao,
            1,
            online,
            "ShopSystem",
            LedgerFixture.signed(P12InventoryTransformService.OP_SHOP_SELL_ITEMS, batchBody),
            overrides);
        fx.check(Integer.valueOf(1).equals(overrides.get("Result")), "stockSync=false online must set Result=1");
        fx.wallet(1, 1_000_000L, 10_000L);
        fx.check(fx.value("SELECT stack_count FROM character_inventory WHERE character_id=1 AND tab=1 AND slot_index=0") == 4, "inventory unchanged");
        fx.check(fx.value("SELECT count(*) FROM track2_merchant_sale") == 0, "no buyback written");
        fx.check(fx.value("SELECT count(*) FROM p12_progression_state WHERE state_key='shop_batch_sells'") == 0, "no fake shop_batch_sells count");
        fx.check(fx.value(JOURNAL) == 0, "no journal rows written");
        P12WaveRouter.shutdownBatchEngine(fx.db);
      } finally {
        restoreProperty(P12StockSaveBridge.STOCK_SYNC_FLAG, prev);
        P12WaveRouter.shutdownBatchEngine(fx.db);
        ch.finishAndReleaseAll();
      }
      return fx.checks();
    }
  }

  private static int verifyCase3InvalidInputsAndInsufficientStackAtomicRollback() throws Exception {
    try (var fx = new LedgerFixture()) {
      prepareFullBuyBackSchema(fx);
      fx.exec("UPDATE ItemInfo SET SellPrice=0, CanSellTotheShop='false' WHERE row_id=4");
      fx.insert(1, 1, 0, 8301L, 2, 5); // valid slot 1: Potion x5 (250 each)
      fx.insert(1, 1, 1, 8302L, 2, 2); // slot 2 for insufficient stack
      long equippedId = fx.insert(1, 0, 0, 8303L, 3, 1);
      fx.exec("UPDATE character_inventory SET equipped=1 WHERE id=?", equippedId);
      fx.insert(1, 1, 2, 8304L, 4, 1); // unsellable item
      fx.insert(1, 1, 3, 8305L, 1, 1); // no SellPrice in ItemInfo or p12_content_item_price

      int vendorHash = ItemHash.of(VENDOR);
      List<int[][]> invalidBatches = List.of(
          new int[][] {{1, 0, 1}, {1, 1, 9}}, // insufficient stack
          new int[][] {{1, 0, 1}, {1, 0, 1}}, // duplicate slot
          new int[][] {{1, 0, 1}, {0, 0, 1}}, // equipped item
          new int[][] {{1, 0, 1}, {1, 2, 1}}, // CanSellTotheShop=false
          new int[][] {{1, 0, 1}, {1, 3, 1}}  // no SDB sell price
      );
      var ch = new EmbeddedChannel();
      try (var ctx = openGameContext(fx.directory, fx.db)) {
        Session online = makeOnlineSession(ctx, "case3", ch, 1);
        for (int[][] batch : invalidBatches) {
          assertRejectedNoMutation(fx, ctx, ch, online, buildBatchSell(vendorHash, batch), 1_000_000L);
        }
        // Gold overflow case: gold = Integer.MAX_VALUE - 100, selling 1x Potion (250) overflows int32 cap.
        long nearMax = Integer.MAX_VALUE - 100L;
        fx.exec("UPDATE game_character SET gold=? WHERE id=1", nearMax);
        assertRejectedNoMutation(
            fx, ctx, ch, online, buildBatchSell(vendorHash, new int[][] {{1, 0, 1}}), nearMax);
        P12WaveRouter.shutdownBatchEngine(fx.db);
      } finally {
        P12WaveRouter.shutdownBatchEngine(fx.db);
        ch.finishAndReleaseAll();
      }
      return fx.checks();
    }
  }

  private static int verifyCase4MissingEnhancePityTableCompatibility() throws Exception {
    Path dir = Files.createTempDirectory("p12-no-pity-");
    try (Database db = new Database(dir.resolve("minimal.db").toString(), SoloBalance.from(new Properties()))) {
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute("CREATE TABLE game_character(id INTEGER PRIMARY KEY, gold INTEGER NOT NULL, dia INTEGER NOT NULL, updated_at TEXT)");
        st.execute("INSERT INTO game_character(id,gold,dia) VALUES (1,1000,0)");
        st.execute("""
            CREATE TABLE character_inventory(
              id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL,
              tab INTEGER NOT NULL DEFAULT 0, slot_key INTEGER NOT NULL, slot_index INTEGER NOT NULL,
              item_serial INTEGER NOT NULL, item_serial_hi INTEGER NOT NULL DEFAULT 0,
              item_id TEXT NOT NULL, item_row_id INTEGER DEFAULT 0, stack_count INTEGER NOT NULL,
              equipped INTEGER NOT NULL DEFAULT 0)
            """);
        st.execute("CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT NOT NULL, SellPrice INTEGER, CanSellTotheShop TEXT)");
        st.execute("INSERT INTO ItemInfo(row_id,Id,SellPrice,CanSellTotheShop) VALUES (10,'ShortSword',300,'true')");
        st.execute("""
            INSERT INTO character_inventory(character_id,tab,slot_key,slot_index,item_serial,item_serial_hi,item_id,item_row_id,stack_count,equipped)
            VALUES (1,0,0,0,9001,0,'ShortSword',10,1,0)
            """);
      }
      var stateDao = new P12WaveStateDao(db);
      var result = P12TownConvenienceService.sellInventoryItemsAtomic(
          stateDao, 1, List.of(new P12StockSaveBridge.SellItemRequest(0, 0, 1)), VENDOR, true);
      if (!result.applied() || result.primaryId() != 300L || result.secondaryValue() != 1300L) {
        throw new AssertionError("Expected COMMITTED +300 -> 1300 without economy_enhance_pity, got " + result);
      }
      try (Connection conn = db.open()) {
        long remaining = UnifiedGameLedgerRepository.scalar(conn, "SELECT count(*) FROM character_inventory WHERE character_id=1");
        if (remaining != 0L) {
          throw new AssertionError("Expected inventory row deleted, remaining=" + remaining);
        }
      }
      return 4;
    } finally {
      Files.deleteIfExists(dir.resolve("minimal.db"));
      Files.deleteIfExists(dir.resolve("minimal.db-wal"));
      Files.deleteIfExists(dir.resolve("minimal.db-shm"));
      Files.deleteIfExists(dir);
    }
  }

  private static int verifyCase5UnsnapshottedExtendedGrowthTablesFailClosed() throws Exception {
    String[] tables = {
      "character_item_enchants",
      "p12_item_jewel_sockets",
      "p12_item_star_engrave",
      "p12_item_star_engrave_pieces",
      "p12_base_status_state",
      "p12_dice_reforge_state",
      "p12_equipment_given_name"
    };
    int checks = 0;
    for (int i = 0; i < tables.length; i++) {
      checks += verifySingleUnsnapshottedTableBlocksBatch(tables[i], 8500L + i);
    }
    return checks;
  }

  private static int verifySingleUnsnapshottedTableBlocksBatch(String table, long serial)
      throws Exception {
    try (var fx = new LedgerFixture()) {
      prepareFullBuyBackSchema(fx);
      fx.exec("UPDATE ItemInfo SET SellPrice=1200, CanSellTotheShop='true' WHERE row_id=3");
      fx.exec(
          "CREATE TABLE IF NOT EXISTS p12_equipment_given_name("
              + "character_id INTEGER NOT NULL, item_serial INTEGER NOT NULL, "
              + "given_name TEXT NOT NULL, updated_at INTEGER NOT NULL, "
              + "PRIMARY KEY(character_id, item_serial))");
      long potionId = fx.insert(1, 1, 0, serial + 100L, 2, 5);
      long bladeId = fx.insert(1, 0, 0, serial, 3, 1);
      seedExtendedTableRow(fx, table, bladeId, serial);

      var ch = new EmbeddedChannel();
      try (var ctx = openGameContext(fx.directory, fx.db)) {
        Session online = makeOnlineSession(ctx, "case5-" + table, ch, 1);
        byte[] body = buildBatchSell(ItemHash.of(VENDOR), new int[][] {{1, 0, 2}, {0, 0, 1}});
        drainPackets(ch);
        P12WaveRouter.tryHandle(
            ctx, online, LedgerFixture.signed(P12InventoryTransformService.OP_SHOP_SELL_ITEMS, body));
        fx.check(drainPackets(ch).isEmpty(), table + ": rejected batch emits no sync packets");
        fx.wallet(1, 1_000_000L, 10_000L);
        fx.check(
            fx.value("SELECT count(*) FROM character_inventory WHERE id=?", bladeId) == 1,
            table + ": blade row preserved");
        fx.check(
            fx.value("SELECT stack_count FROM character_inventory WHERE id=?", potionId) == 5,
            table + ": potion stack rolled back to 5");
        fx.check(fx.value("SELECT count(*) FROM " + table) == 1, table + ": extended row preserved");
        fx.check(fx.value("SELECT count(*) FROM track2_merchant_sale") == 0, table + ": 0 sale tickets");
        fx.check(
            fx.value("SELECT count(*) FROM sqlite_master WHERE type='table' AND name='track2_merchant_preview'")
                    == 0
                || fx.value("SELECT count(*) FROM track2_merchant_preview") == 0,
            table + ": 0 preview rows");
        P12WaveRouter.shutdownBatchEngine(fx.db);
      } finally {
        P12WaveRouter.shutdownBatchEngine(fx.db);
        ch.finishAndReleaseAll();
      }
      return fx.checks();
    }
  }

  private static void seedExtendedTableRow(LedgerFixture fx, String table, long bladeId, long serial)
      throws Exception {
    switch (table) {
      case "character_item_enchants" ->
          fx.exec(
              "INSERT INTO character_item_enchants(character_id,inventory_id,slot_index,enchant_id,scroll_item_id,stat_key,stat_value,applied_at) VALUES (1,?,0,'ENC_1','SCR_1','ATK',20.0,1000)",
              bladeId);
      case "p12_item_jewel_sockets" ->
          fx.exec(
              "INSERT INTO p12_item_jewel_sockets(character_id,item_row_id,socket_count,primary_socket_shape_id,secondary_socket_shape_id,primary_jewel_id,secondary_jewel_id,updated_at) VALUES (1,?,1,'ROUND','','JEWEL_A','',1000)",
              bladeId);
      case "p12_item_star_engrave" ->
          fx.exec(
              "INSERT INTO p12_item_star_engrave(character_id,item_row_id,star_level,updated_at) VALUES (1,?,5,1000)",
              bladeId);
      case "p12_item_star_engrave_pieces" ->
          fx.exec(
              "INSERT INTO p12_item_star_engrave_pieces(character_id,item_row_id,piece_slot,active,attempt_count,updated_at) VALUES (1,?,0,1,3,1000)",
              bladeId);
      case "p12_base_status_state" ->
          fx.exec(
              "INSERT INTO p12_base_status_state(character_id,instance_id,base_status_id,current_value,increase_steps,override_count,block_expiration_ms,updated_at) VALUES (1,?,'BASE_ATK',150.0,2,1,0,1000)",
              bladeId);
      case "p12_dice_reforge_state" ->
          fx.exec(
              "INSERT INTO p12_dice_reforge_state(character_id,instance_id,option_slot,event_option_id,reforge_count,updated_at) VALUES (1,?,0,'OPT_CRIT',2,1000)",
              bladeId);
      case "p12_equipment_given_name" ->
          fx.exec(
              "INSERT INTO p12_equipment_given_name(character_id,item_serial,given_name,updated_at) VALUES (1,?,'Excalibur',1000)",
              serial);
      default -> throw new IllegalArgumentException("Unknown table: " + table);
    }
  }

  private static int verifyCase6PartialStackSyncRemainingCount() throws Exception {
    try (var fx = new LedgerFixture()) {
      prepareFullBuyBackSchema(fx);
      fx.insert(1, 1, 2, 8601L, 2, 5);
      try (var ctx = openGameContext(fx.directory, fx.db)) {
        var stateDao = new P12WaveStateDao(fx.db);
        var res =
            P12TownConvenienceService.sellInventoryItemsAtomic(
                stateDao, 1, List.of(new P12StockSaveBridge.SellItemRequest(1, 2, 2)), VENDOR, true);
        fx.check(res.applied(), "case6 partial stack sale committed");
        fx.check(res.syncedSlots().size() == 1, "case6 1 synced slot");
        P12StockSaveBridge.InventorySlotSync sync = res.syncedSlots().get(0);
        fx.check(sync.tab() == 1 && sync.slot() == 2, "case6 slot coordinates match");
        fx.check(sync.acquiredDelta() == 3, "case6 InventorySlotSync remainingCount == 3");
        fx.check(
            fx.value("SELECT stack_count FROM character_inventory WHERE character_id=1 AND tab=1 AND slot_index=2")
                == 3,
            "case6 DB stack_count == 3");
        fx.check(
            fx.value("SELECT count(*) FROM track2_merchant_sale s JOIN track2_merchant_preview p ON p.sale=s.id")
                == 1,
            "case6 partial stack paired sale+preview written");
        P12WaveRouter.shutdownBatchEngine(fx.db);
      } finally {
        P12WaveRouter.shutdownBatchEngine(fx.db);
      }
      return fx.checks();
    }
  }

  private static int verifyCase7ConcurrentDualRequestReplayNoDoubleGoldOrPreview()
      throws Exception {
    try (var fx = new LedgerFixture()) {
      prepareFullBuyBackSchema(fx);
      fx.exec("UPDATE ItemInfo SET SellPrice=1200, CanSellTotheShop='true' WHERE row_id=3");
      fx.insert(1, 0, 0, 8701L, 3, 1);
      ExecutorService pool = Executors.newFixedThreadPool(2);
      try (var ctx = openGameContext(fx.directory, fx.db)) {
        var stateDao = new P12WaveStateDao(fx.db);
        CyclicBarrier barrier = new CyclicBarrier(2);
        AtomicInteger committed = new AtomicInteger();
        AtomicInteger rejected = new AtomicInteger();
        List<Future<?>> futures = new ArrayList<>(2);
        for (int i = 0; i < 2; i++) {
          futures.add(
              pool.submit(
                  () -> {
                    try {
                      barrier.await(5, TimeUnit.SECONDS);
                      var res =
                          P12TownConvenienceService.sellInventoryItemsAtomic(
                              stateDao,
                              1,
                              List.of(new P12StockSaveBridge.SellItemRequest(0, 0, 1)),
                              VENDOR,
                              true);
                      if (res.applied()) {
                        committed.incrementAndGet();
                      } else if (res.rejected()) {
                        rejected.incrementAndGet();
                      }
                    } catch (Exception ex) {
                      throw new RuntimeException(ex);
                    }
                  }));
        }
        for (Future<?> f : futures) {
          f.get(10, TimeUnit.SECONDS);
        }
        fx.check(committed.get() == 1, "case7 exactly 1 concurrent sale committed");
        fx.check(rejected.get() == 1, "case7 exactly 1 concurrent replay rejected");
        fx.wallet(1, 1_001_200L, 10_000L);
        fx.check(fx.value("SELECT count(*) FROM track2_merchant_sale") == 1, "case7 exactly 1 sale ticket");
        fx.check(fx.value("SELECT count(*) FROM track2_merchant_preview") == 1, "case7 exactly 1 preview row");
        P12WaveRouter.shutdownBatchEngine(fx.db);
      } finally {
        pool.shutdownNow();
        P12WaveRouter.shutdownBatchEngine(fx.db);
      }
      return fx.checks();
    }
  }

  private static void assertRejectedNoMutation(
      LedgerFixture fx, GameContext ctx, EmbeddedChannel ch, Session online, byte[] body, long expectedGold)
      throws Exception {
    drainPackets(ch);
    P12WaveRouter.tryHandle(
        ctx, online, LedgerFixture.signed(P12InventoryTransformService.OP_SHOP_SELL_ITEMS, body));
    fx.check(drainPackets(ch).isEmpty(), "rejected batch emits no sync packets");
    fx.wallet(1, expectedGold, 10_000L);
    fx.check(fx.value("SELECT stack_count FROM character_inventory WHERE character_id=1 AND tab=1 AND slot_index=0") == 5, "slot 1 untouched after rollback");
    fx.check(fx.value("SELECT count(*) FROM track2_merchant_sale") == 0, "0 buyback rows after rollback");
    fx.check(fx.value(JOURNAL) == 0, "0 journal rows after rollback");
    fx.check(fx.value("SELECT count(*) FROM p12_progression_state WHERE state_key='shop_batch_sells'") == 0, "0 progression rows after rollback");
  }

  private static void prepareFullBuyBackSchema(LedgerFixture fx) throws Exception {
    fx.db.applySchema();
    new P12WaveStateDao(fx.db).ensureSchema(fx.observer);
    try (var tx = new WriteTxn(fx.observer)) {
      LedgerSchema.install(fx.observer);
      tx.commit();
    }
    for (String col : List.of(
        "class_id", "level", "exp", "slot_index",
        "part_head", "part_upper", "part_lower", "part_hand", "part_foot", "part_face", "part_eye",
        "color_head", "color_upper", "color_lower", "color_hand", "color_foot", "color_face", "color_eye")) {
      fx.exec("ALTER TABLE game_character ADD COLUMN " + col + " INTEGER DEFAULT 0");
    }
    fx.exec("UPDATE game_character SET level=60, class_id=1 WHERE id=1");
    fx.exec("INSERT OR IGNORE INTO account(id,login,password_hash) VALUES (101,'LedgerAlice','')");
    fx.exec("ALTER TABLE character_inventory ADD COLUMN created_at TEXT DEFAULT '2026-01-01'");
    fx.exec("ALTER TABLE ItemInfo ADD COLUMN EquipInfo_MaxDurability REAL DEFAULT 100.0");
    fx.exec("ALTER TABLE ItemInfo ADD COLUMN src_file TEXT DEFAULT 'Item.xml'");
    fx.exec("ALTER TABLE ItemInfo ADD COLUMN EquipInfo_Status_key TEXT");
    fx.exec("ALTER TABLE ItemInfo ADD COLUMN EquipInfo_Status_value TEXT");
    fx.exec("CREATE TABLE IF NOT EXISTS item_detail(equip_id INTEGER PRIMARY KEY, attack_power REAL DEFAULT 0)");
    fx.exec("CREATE TABLE IF NOT EXISTS equipment_level_status(level INTEGER, status_key TEXT, factor REAL)");
    fx.exec("CREATE TABLE IF NOT EXISTS item_status_by_level(level INTEGER, attack_power REAL)");
    fx.exec("CREATE TABLE IF NOT EXISTS equipment_instance_status(instance_id INTEGER, kind TEXT, status_key TEXT, value REAL, source TEXT)");
    fx.exec("CREATE TABLE IF NOT EXISTS p3_dye(instance INTEGER NOT NULL REFERENCES character_inventory(id) ON DELETE CASCADE, channel INTEGER NOT NULL, color INTEGER NOT NULL, PRIMARY KEY(instance,channel))");
    fx.exec("CREATE TABLE IF NOT EXISTS economy_enhance_pity(instance_id INTEGER PRIMARY KEY, item_uid INTEGER NOT NULL, level INTEGER NOT NULL, misses INTEGER NOT NULL)");
    fx.exec("CREATE TABLE IF NOT EXISTS character_item_enchants(id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, inventory_id INTEGER NOT NULL, slot_index INTEGER NOT NULL, enchant_id TEXT NOT NULL, scroll_item_id TEXT NOT NULL, grade TEXT NOT NULL DEFAULT '', stat_key TEXT NOT NULL DEFAULT '', increase_type TEXT NOT NULL DEFAULT 'PLUS', stat_value REAL NOT NULL DEFAULT 0.0, relative_rate REAL NOT NULL DEFAULT 0.0, market_product_id INTEGER NOT NULL DEFAULT 0, applied_at INTEGER NOT NULL, UNIQUE(inventory_id, slot_index))");
    fx.exec("CREATE TABLE IF NOT EXISTS p12_item_jewel_sockets(character_id INTEGER NOT NULL, item_row_id INTEGER NOT NULL, socket_count INTEGER NOT NULL DEFAULT 0, primary_socket_shape_id TEXT NOT NULL DEFAULT '', secondary_socket_shape_id TEXT NOT NULL DEFAULT '', primary_jewel_id TEXT NOT NULL DEFAULT '', secondary_jewel_id TEXT NOT NULL DEFAULT '', updated_at INTEGER NOT NULL, PRIMARY KEY(character_id, item_row_id))");
    fx.exec("CREATE TABLE IF NOT EXISTS p12_item_star_engrave(character_id INTEGER NOT NULL, item_row_id INTEGER NOT NULL, star_level INTEGER NOT NULL DEFAULT 0, updated_at INTEGER NOT NULL, PRIMARY KEY(character_id, item_row_id))");
    fx.exec("CREATE TABLE IF NOT EXISTS p12_item_star_engrave_pieces(character_id INTEGER NOT NULL, item_row_id INTEGER NOT NULL, piece_slot INTEGER NOT NULL, active INTEGER NOT NULL DEFAULT 0, attempt_count INTEGER NOT NULL DEFAULT 0, updated_at INTEGER NOT NULL, PRIMARY KEY(character_id, item_row_id, piece_slot))");
    fx.exec("CREATE TABLE IF NOT EXISTS p12_base_status_state(character_id INTEGER NOT NULL, instance_id INTEGER NOT NULL, base_status_id TEXT NOT NULL, current_value REAL NOT NULL DEFAULT 0, increase_steps INTEGER NOT NULL DEFAULT 0, override_count INTEGER NOT NULL DEFAULT 0, block_expiration_ms INTEGER NOT NULL DEFAULT 0, updated_at INTEGER NOT NULL, PRIMARY KEY(character_id, instance_id))");
    fx.exec("CREATE TABLE IF NOT EXISTS p12_dice_reforge_state(character_id INTEGER NOT NULL, instance_id INTEGER NOT NULL, option_slot INTEGER NOT NULL, event_option_id TEXT NOT NULL, reforge_count INTEGER NOT NULL DEFAULT 1, updated_at INTEGER NOT NULL, PRIMARY KEY(character_id, instance_id, option_slot))");
    fx.exec("CREATE TABLE IF NOT EXISTS FixedNpcInfo(row_id INTEGER PRIMARY KEY, Id TEXT NOT NULL, Shop_table TEXT, Shop_row_id INTEGER)");
    fx.exec("CREATE TABLE IF NOT EXISTS ShopInfo(row_id INTEGER PRIMARY KEY, Id TEXT NOT NULL, IsCanonical INTEGER NOT NULL DEFAULT 1)");
    fx.exec("CREATE TABLE IF NOT EXISTS inventory_tab_map(tab_value INTEGER PRIMARY KEY, code TEXT NOT NULL, scope TEXT NOT NULL)");
    fx.exec("INSERT INTO inventory_tab_map(tab_value,code,scope) VALUES (0,'EQUIPMENT_TAB','ROLE'),(1,'CONSUME_TAB','ROLE')");
    fx.exec("CREATE TABLE IF NOT EXISTS character_inventory_expansion(character_id INTEGER PRIMARY KEY, paid_expand_level INTEGER NOT NULL DEFAULT 0)");
    fx.exec("CREATE TABLE IF NOT EXISTS InventoryExtendLevelInfo(ExpandLevel INTEGER, SlotSize INTEGER, CashInventoryNumber INTEGER, src_file TEXT)");
    fx.exec("INSERT INTO InventoryExtendLevelInfo(ExpandLevel,SlotSize,CashInventoryNumber,src_file) VALUES (1,32,0,'GeneralInfo_CN.xml')");
    fx.exec("INSERT INTO ShopInfo(row_id,Id,IsCanonical) VALUES (1,'Shop_Gilbert',1)");
    fx.exec("INSERT INTO FixedNpcInfo(row_id,Id,Shop_table,Shop_row_id) VALUES (1,'Gilbert','ShopInfo',1)");
  }

  private static Session makeOnlineSession(
      GameContext ctx, String id, EmbeddedChannel ch, int characterId) {
    Session online = new Session(id, ch, Stage.GAME);
    online.account("LedgerAlice");
    online.accountId(101L);
    online.characterId(characterId);
    online.playerSerial(501);
    online.villageEntry(true);
    online.combatPlayerHp(100.0);
    online.questNpc(10, VENDOR);
    if (ctx != null) {
      ctx.sessions().add(online);
      ctx.sessions().claimAccountOwnership(online);
    }
    return online;
  }

  private static byte[] buildBatchSell(int fixedNpcHash, int[][] entries) {
    var writer = new PacketWriter()
        .u32(Integer.toUnsignedLong(fixedNpcHash))
        .u16(OpcodeHash.hash16("Items"))
        .u16(P12BinaryWireCodec.ARRAY_TYPE_TAG)
        .u32(entries.length);
    int element = OpcodeHash.hash16("Apple::Protocol::ToServer::ShopSystem::SellItems::Item");
    for (int i = 0; i < entries.length; i++) {
      writer.u16(P12BinaryWireCodec.itemTag16(i)).u16(element)
          .u32(entries[i][0]).u32(entries[i][1]).u32(entries[i][2]);
    }
    return writer.toByteArray();
  }

  private static GameContext openGameContext(Path dir, Database db) throws Exception {
    String prevDb = System.getProperty("jfzr.db.path");
    System.setProperty("jfzr.db.path", dir.resolve("fixture.db").toString());
    try {
      ServerConfig config = ServerConfig.load();
      var ctor = GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
      ctor.setAccessible(true);
      return ctor.newInstance(config, db);
    } finally {
      restoreProperty("jfzr.db.path", prevDb);
    }
  }

  private static void restoreProperty(String key, String prev) {
    if (prev == null) {
      System.clearProperty(key);
    } else {
      System.setProperty(key, prev);
    }
  }

  private static List<Packet> drainPackets(EmbeddedChannel ch) {
    ch.runPendingTasks();
    List<Packet> out = new ArrayList<>();
    Object msg;
    while ((msg = ch.readOutbound()) != null) {
      if (msg instanceof ByteBuf buf) {
        try {
          byte[] raw = new byte[buf.readableBytes()];
          buf.readBytes(raw);
          int pos = 0;
          while (pos + FrameCodec.HEADER_LEN <= raw.length) {
            int len = (raw[pos] & 0xFF) | ((raw[pos + 1] & 0xFF) << 8);
            int op = (raw[pos + 4] & 0xFF) | ((raw[pos + 5] & 0xFF) << 8);
            byte[] body = Arrays.copyOfRange(raw, pos + FrameCodec.HEADER_LEN, pos + len);
            out.add(new Packet(op, body));
            pos += len;
          }
        } finally {
          buf.release();
        }
      }
    }
    return out;
  }
}
