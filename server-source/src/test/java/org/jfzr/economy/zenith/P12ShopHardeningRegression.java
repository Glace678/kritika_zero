/* 【模块职责】针对 P12 商店入口守卫、60812 背包同步、宠物目录双录与 UID/容量锚定的专项回归。
 * 【上游入口与下游输出】由 ZenithLedgerRegression 调用，使用独立 LedgerFixture 验证场景 A/B/C。
 * 【线程模型与不变量】全部测试在临时库运行，使用 EmbeddedChannel 模拟在线会话并解码实际下发帧。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改 P12 商店守卫、同步包或 UID/容量分配时同步复跑本类。
 */

package org.jfzr.economy.zenith;

import static org.jfzr.economy.zenith.LedgerFixture.ints;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.InventoryDao;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.FeaturePackets;
import org.jfzr.economy.BuyBackService;
import org.jfzr.economy.EconomyPacketRouter;
import org.jfzr.economy.RebuyWire;
import org.jfzr.feature.P12EconomyService;
import org.jfzr.feature.P12InventoryTransformService;
import org.jfzr.feature.P12StockSaveBridge;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.feature.WriteTxn;
import org.jfzr.game.GameContext;
import org.jfzr.game.TownShopSync;
import org.jfzr.protocol.ActorInventoryNativeCodec;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.ItemHash;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class P12ShopHardeningRegression {
  private static final String VENDOR = "Gilbert";
  private static final String JOURNAL = "SELECT count(*) FROM economy_double_entry_journal";

  private P12ShopHardeningRegression() {}

  public static void main(String[] args) throws Exception {
    int checks = verifyAll();
    System.out.println("PASS P12ShopHardeningRegression checks=" + checks);
  }

  static int verifyAll() throws Exception {
    int total = 0;
    total += verifyScenarioAOnlineGuardsAndBackpackSync();
    total += verifyScenarioBPetCatalogAndDoubleEntryLedger();
    total += verifyScenarioCUidAnchorAndExpandedBagCapacity();
    total += verifyScenarioDEnvelopeShortPacketAndNonCanonicalNpc();
    total += verifyScenarioESellItemFiltersAndPetTabMapping();
    total += verifyScenarioFMaxPossessionLimitAndConcurrency();
    total += verifyScenarioGCanonicalPriorityAndContentShopBypassBlocked();
    total += verifyScenarioGExpiredBatchSaleRejection();
    total += verifyScenarioGMultiSourceArbitrageAndHotReload();
    total += verifyScenarioGUnimplementedCashShopFailClosed();
    total += verifyScenarioHBatchSellFailClosedWhenStockNotApplicable();
    total += verifyScenarioHCashShopEntitlementsAndWalletSync();
    total += verifyScenarioHBatchSaleBuyBackJournalRoundTrip();
    total += verifyScenarioIReplayGuardForAdoptBatchSellAndRebuy();

    return total;
  }

  private static int verifyScenarioAOnlineGuardsAndBackpackSync() throws Exception {
    try (var fx = new LedgerFixture()) {
      fx.db.applySchema();
      for (String col : List.of(
          "class_id", "level", "exp", "slot_index",
          "part_head", "part_upper", "part_lower", "part_hand", "part_foot", "part_face", "part_eye",
          "color_head", "color_upper", "color_lower", "color_hand", "color_foot", "color_face", "color_eye")) {
        fx.exec("ALTER TABLE game_character ADD COLUMN " + col + " INTEGER DEFAULT 0");
      }
      fx.exec("UPDATE game_character SET level=60, class_id=1 WHERE id=1");
      fx.exec("ALTER TABLE ItemInfo ADD COLUMN EquipInfo_MaxDurability REAL DEFAULT 100.0");
      fx.exec("ALTER TABLE ItemInfo ADD COLUMN src_file TEXT DEFAULT 'Item.xml'");
      fx.exec("ALTER TABLE ItemInfo ADD COLUMN EquipInfo_Status_key TEXT");
      fx.exec("ALTER TABLE ItemInfo ADD COLUMN EquipInfo_Status_value TEXT");
      fx.exec("CREATE TABLE IF NOT EXISTS item_detail(equip_id INTEGER PRIMARY KEY, attack_power REAL DEFAULT 0)");
      fx.exec("CREATE TABLE IF NOT EXISTS equipment_instance_status(instance_id INTEGER, kind TEXT, status_key TEXT, value REAL, source TEXT)");
      seedCanonicalShopCatalog(fx);
      seedSellItemPetCatalog(fx);
      fx.exec("""
          INSERT INTO ItemInfo(row_id, Id, InventoryTab, Grade, MaxStackCount, MaxPossessionLimit)
          VALUES (47, 'P12_Pet_47', 'PET_TAB', 'RARE', 1, 0)
          """);
      fx.exec("""
          INSERT INTO SellItem(
            row_id, Shop_row_id, RowKind, SellItemRef_row_id, OutputItemId, Price_Gold,
            RegisterTime, UnRegisterTime, RequiredGuildLevelRange, RequiredKirenosLevel,
            RequiredLevelRange, RequiredTierAttackPowerRange, VisibleClassType,
            Price_FriendPoint, Price_GuildCoin, Price_ImprintingCoin, Price_WarPoint,
            Price_MemberSiegeCoin, Price_DestinyPoint, Price_MentorPoint, Price_MenteePoint, Price_Mileage
          ) VALUES
            (1010, 10, 'GOODS', NULL, 'P12_Pet_47', '500', '', '', '', '0', '(1,70)', '', 'WARRIOR', '0', '0', '0', '0', '0', '0', '0', '0', '0')
          """);
      fx.insert(1, 1, 0, 5001L, 2, 3);
      fx.insert(1, 1, 1, 5002L, 2, 5);
      int vendorHash = ItemHash.of(VENDOR);
      byte[] sellTwoSlots = buildBatchSell(vendorHash, new int[][] {{1, 0, 3}, {1, 1, 2}});
      byte[] forgedVendorSell = buildBatchSell(ItemHash.of("FakeNpc"), new int[][] {{1, 0, 1}});
      byte[] adopt47 = ints(47);

      var ch = new EmbeddedChannel();
      try (var ctx = openGameContext(fx.directory, fx.db)) {
        Session online = new Session("online-a", ch, Stage.GAME);
        online.account("LedgerAlice");
        ctx.sessions().claimAccountOwnership(online);
        online.accountId(101L);
        online.characterId(1);
        online.playerSerial(501);

        // 1. Not in village -> reject 0xFA1F and 0xAFE6
        online.villageEntry(false);
        online.combatPlayerHp(100.0);
        online.questNpc(10, VENDOR);
        assertOnlineRejected(fx, ctx, ch, online, P12InventoryTransformService.OP_SHOP_SELL_ITEMS, sellTwoSlots);
        assertOnlineRejected(fx, ctx, ch, online, P12InventoryTransformService.OP_SHOP_ADOPT_PET, adopt47);
        fx.wallet(1, 1_000_000L, 10_000L);

        // 2. Dead in village (HP = 0) -> reject 0xFA1F and 0xAFE6
        online.villageEntry(true);
        online.combatPlayerHp(0.0);
        assertOnlineRejected(fx, ctx, ch, online, P12InventoryTransformService.OP_SHOP_SELL_ITEMS, sellTwoSlots);
        assertOnlineRejected(fx, ctx, ch, online, P12InventoryTransformService.OP_SHOP_ADOPT_PET, adopt47);
        fx.wallet(1, 1_000_000L, 10_000L);

        // 3. Alive in village, invisible/forged FixedNpcHash -> reject 0xFA1F
        online.combatPlayerHp(100.0);
        assertOnlineRejected(fx, ctx, ch, online, P12InventoryTransformService.OP_SHOP_SELL_ITEMS, forgedVendorSell);
        fx.wallet(1, 1_000_000L, 10_000L);
        fx.check(fx.value("SELECT count(*) FROM character_inventory WHERE character_id=1") == 2,
            "rejected online sales must not mutate inventory");

        // 4. Alive in village with visible vendor -> batch sell 2 slots (1 full + 1 partial)
        drainPackets(ch);
        fx.check(
            P12WaveRouter.tryHandle(
                ctx,
                online,
                LedgerFixture.signed(P12InventoryTransformService.OP_SHOP_SELL_ITEMS, sellTwoSlots)),
            "online batch sell handled");
        List<Packet> frames = drainPackets(ch);
        fx.wallet(1, 1_001_250L, 10_000L);
        fx.check(fx.value("SELECT count(*) FROM character_inventory WHERE character_id=1 AND tab=1 AND slot_index=0") == 0,
            "full-sold slot deleted");
        fx.check(fx.value("SELECT stack_count FROM character_inventory WHERE character_id=1 AND tab=1 AND slot_index=1") == 3,
            "partial-sold slot retains 3");
        fx.check(fx.value(JOURNAL + " WHERE reason_opcode=0xFA1F") == 6,
            "batch sell double-entry journal rows");

        boolean sawGold = frames.stream().anyMatch(p -> p.opcode() == 9317);
        List<Packet> invSync = frames.stream().filter(p -> p.opcode() == 60812).toList();
        fx.check(sawGold, "online batch sell must send gold sync 9317");
        fx.check(invSync.size() == 2, "online batch sell must send two 60812 slot updates");
        assertSlotSync(fx, invSync.get(0), 1L, 0L, 0L);
        assertSlotSync(fx, invSync.get(1), 1L, 1L, 3L);

        // 5. Alive in village -> signed online 0xAFE6 pet adoption emits Result=0, 9317 gold sync, and 60812 acquired packet on PET_TAB=6
        drainPackets(ch);
        fx.check(
            P12WaveRouter.tryHandle(
                ctx,
                online,
                LedgerFixture.signed(P12InventoryTransformService.OP_SHOP_ADOPT_PET, adopt47)),
            "online adoptPet handled");
        List<Packet> adoptFrames = drainPackets(ch);
        fx.wallet(1, 1_000_750L, 10_000L);
        fx.check(adoptFrames.stream().anyMatch(p -> p.opcode() == 9317), "online adoptPet sends gold sync 9317");
        List<Packet> adoptInv = adoptFrames.stream().filter(p -> p.opcode() == 60812).toList();
        fx.check(adoptInv.size() == 1, "online adoptPet sends 60812 acquired packet");
        assertSlotSync(fx, adoptInv.getFirst(), 6L, 0L, 1L);
        fx.check(
            fx.value("SELECT tab FROM character_inventory WHERE character_id=1 AND item_id='P12_Pet_47'") == 6L,
            "online adoptPet persists pet into PET_TAB=6");
        fx.audit();
        P12WaveRouter.shutdownBatchEngine(fx.db);
      } finally {
        P12WaveRouter.shutdownBatchEngine(fx.db);
        ch.finishAndReleaseAll();
      }
      return fx.checks();
    }
  }

  private static int verifyScenarioBPetCatalogAndDoubleEntryLedger() throws Exception {
    try (var fx = new LedgerFixture()) {
      fx.check(
          fx.result(fx.alice, P12InventoryTransformService.OP_SHOP_ADOPT_PET, ints(999_999)) == 1,
          "unregistered pet itemHash 999999 must be rejected");
      fx.wallet(1, 1_000_000L, 10_000L);
      fx.check(fx.value("SELECT count(*) FROM character_inventory WHERE character_id=1") == 0,
          "rejected pet adoption must not grant inventory");

      fx.check(
          fx.result(fx.alice, P12InventoryTransformService.OP_SHOP_ADOPT_PET, ints(47)) == 0,
          "registered pet itemHash 47 must succeed");
      fx.wallet(1, 999_500L, 10_000L);
      fx.check(
          fx.value("SELECT count(*) FROM character_inventory WHERE character_id=1 AND item_id='P12_Pet_47' AND stack_count=1") == 1,
          "registered pet granted");
      fx.check(fx.value(JOURNAL + " WHERE reason_opcode=0xAFE6") == 4,
          "0xAFE6 must write 4 balanced journal entries (gold + pet)");
      fx.check(
          fx.value(JOURNAL + " WHERE reason_opcode=0xAFE6 AND asset_type='GOLD'") == 2,
          "0xAFE6 must debit/credit GOLD");
      fx.check(
          fx.value(JOURNAL + " WHERE reason_opcode=0xAFE6 AND asset_type='ITEM:P12_Pet_47'") == 2,
          "0xAFE6 must debit/credit ITEM:P12_Pet_47");
      fx.audit();
      return fx.checks();
    }
  }

  private static int verifyScenarioCUidAnchorAndExpandedBagCapacity() throws Exception {
    try (var fx = new LedgerFixture()) {
      var dao = new P12WaveStateDao(fx.db);
      // Install ledger schema (creating economy_auction_escrow) and seed high-watermark UIDs
      try (var tx = new WriteTxn(fx.observer)) {
        LedgerSchema.install(fx.observer);
        tx.commit();
      }
      long invHighUid = 5_000_000_123L;
      long escrowHighUid = 7_000_000_456L;
      fx.insert(1, 0, 0, invHighUid, 3, 1);
      fx.exec("""
          INSERT INTO economy_auction_escrow(oid,seller,item_uid,item_id,qty,price,expires,
            item_row_id,grade,durability,origin_uid,tab,origin_slot)
          VALUES (1, 2, ?, 'Blade', 1, 1000, 1900000000, 3, 'MIDDLE', 80.25, ?, 0, 0)
          """, escrowHighUid, escrowHighUid);

      var granted = P12StockSaveBridge.adoptPetFromShopAtomic(dao, 1, 47);
      fx.check(granted.applied(), "adoptPet succeeds above high-watermark UID");
      fx.check(granted.primaryId() > escrowHighUid,
          "allocated UID must strictly exceed max(character_inventory, economy_auction_escrow)");

      // Configure expanded 64-slot capacity on tab=0 and fill all 32 base slots
      fx.exec("ALTER TABLE game_character ADD COLUMN level INTEGER DEFAULT 60");
      fx.exec("CREATE TABLE inventory_tab_map(tab_value INTEGER PRIMARY KEY, code TEXT NOT NULL, scope TEXT NOT NULL)");
      fx.exec("INSERT INTO inventory_tab_map(tab_value, code, scope) VALUES (0, 'EQUIPMENT_TAB', 'ROLE')");
      fx.exec("CREATE TABLE character_inventory_expansion(character_id INTEGER PRIMARY KEY, paid_expand_level INTEGER NOT NULL DEFAULT 0)");
      fx.exec("INSERT INTO character_inventory_expansion(character_id, paid_expand_level) VALUES (1, 1002)");
      fx.exec("CREATE TABLE InventoryExtendLevelInfo(ExpandLevel INTEGER, SlotSize INTEGER, CashInventoryNumber INTEGER, src_file TEXT)");
      fx.exec("""
          INSERT INTO InventoryExtendLevelInfo(ExpandLevel, SlotSize, CashInventoryNumber, src_file) VALUES
            (1, 32, 0, 'GeneralInfo_CN.xml'),
            (1, 64, 2, 'GeneralInfo_CN.xml')
          """);
      for (int slot = 0; slot < InventoryDao.SLOT_COUNT; slot++) {
        if (fx.value("SELECT count(*) FROM character_inventory WHERE character_id=1 AND tab=0 AND slot_index=?", slot) == 0) {
          fx.insert(1, 0, slot, escrowHighUid + 100L + slot, 3, 1);
        }
      }
      var expanded = P12StockSaveBridge.adoptPetFromShopAtomic(dao, 1, 47);
      fx.check(expanded.applied(), "adoptPet must use expanded 64-slot capacity when base 32 slots are full");
      fx.check(
          fx.value("SELECT slot_index FROM character_inventory WHERE character_id=1 AND item_id='P12_Pet_47' ORDER BY id DESC LIMIT 1") == 32,
          "expanded pet placed into slot 32");
      fx.audit();
      return fx.checks();
    }
  }

  private static int verifyScenarioDEnvelopeShortPacketAndNonCanonicalNpc() throws Exception {
    try (var fx = new LedgerFixture()) {
      prepareOnlineSchema(fx);
      seedCanonicalShopCatalog(fx);
      try (var tx = new WriteTxn(fx.observer)) {
        LedgerSchema.install(fx.observer);
        tx.commit();
      }
      fx.exec("""
          INSERT INTO p12_content_shop_item(shop_entry_id,shop_id,output_item_id,category,price,stack_count,source_xml)
          VALUES ('pet:1001','fixture','P12_Pet_1001','PET',500,1,'fixture.xml')
          """);
      fx.insert(1, 1, 0, 5101L, 2, 3);
      var ch = new EmbeddedChannel();
      try (var ctx = openGameContext(fx.directory, fx.db)) {
        Session online = new Session("online-d", ch, Stage.GAME);
        online.account("LedgerAlice");
        ctx.sessions().claimAccountOwnership(online);
        online.accountId(101L);
        online.characterId(1);
        online.playerSerial(501);
        online.villageEntry(true);
        online.combatPlayerHp(100.0);
        online.questNpc(10, VENDOR);

        // 1. Empty, 2-byte short, and unsigned 0xAFE6 must all be rejected without falling back to 1001
        assertOnlineRejected(fx, ctx, ch, online, P12InventoryTransformService.OP_SHOP_ADOPT_PET, new byte[0]);
        assertOnlineRejected(fx, ctx, ch, online, P12InventoryTransformService.OP_SHOP_ADOPT_PET, new byte[] {1, 2});
        assertOnlineRawRejected(
            fx,
            ctx,
            ch,
            online,
            new Packet(P12InventoryTransformService.OP_SHOP_ADOPT_PET, ints(47)));
        fx.wallet(1, 1_000_000L, 10_000L);
        fx.check(fx.value("SELECT count(*) FROM character_inventory WHERE character_id=1") == 1,
            "rejected envelope/short 0xAFE6 must not grant pet");
        fx.check(fx.value(JOURNAL) == 0, "rejected envelope/short 0xAFE6 must not write journal");

        // 2. Visible non-shop NPC (not in FixedNpcInfo) -> reject both 0xAFE6 and 0xFA1F
        Session nonShopSession = new Session("online-d-nonshop", ch, Stage.GAME);
        nonShopSession.account("LedgerAlice");
        ctx.sessions().claimAccountOwnership(nonShopSession);
        nonShopSession.accountId(101L);
        nonShopSession.characterId(1);
        nonShopSession.playerSerial(501);
        nonShopSession.villageEntry(true);
        nonShopSession.combatPlayerHp(100.0);
        nonShopSession.questNpc(20, "QuestOnlyNpc");
        byte[] sellNonShop = buildBatchSell(ItemHash.of("QuestOnlyNpc"), new int[][] {{1, 0, 1}});
        assertOnlineRejected(
            fx, ctx, ch, nonShopSession, P12InventoryTransformService.OP_SHOP_SELL_ITEMS, sellNonShop);
        assertOnlineRejected(
            fx, ctx, ch, nonShopSession, P12InventoryTransformService.OP_SHOP_ADOPT_PET, ints(47));
        assertOnlineRejected(
            fx,
            ctx,
            ch,
            nonShopSession,
            P12InventoryTransformService.OP_SHOP_ADOPT_PET,
            ints(ItemHash.of("QuestOnlyNpc"), 47));

        // 3. Visible non-canonical shop NPC (ShopInfo.IsCanonical=0) -> reject both 0xAFE6 and 0xFA1F
        Session nonCanonicalSession = new Session("online-d-noncanon", ch, Stage.GAME);
        nonCanonicalSession.account("LedgerAlice");
        ctx.sessions().claimAccountOwnership(nonCanonicalSession);
        nonCanonicalSession.accountId(101L);
        nonCanonicalSession.characterId(1);
        nonCanonicalSession.playerSerial(501);
        nonCanonicalSession.villageEntry(true);
        nonCanonicalSession.combatPlayerHp(100.0);
        nonCanonicalSession.questNpc(21, "EventVendor");
        byte[] sellNonCanonical = buildBatchSell(ItemHash.of("EventVendor"), new int[][] {{1, 0, 1}});
        assertOnlineRejected(
            fx, ctx, ch, nonCanonicalSession, P12InventoryTransformService.OP_SHOP_SELL_ITEMS, sellNonCanonical);
        assertOnlineRejected(
            fx, ctx, ch, nonCanonicalSession, P12InventoryTransformService.OP_SHOP_ADOPT_PET, ints(47));
        assertOnlineRejected(
            fx,
            ctx,
            ch,
            nonCanonicalSession,
            P12InventoryTransformService.OP_SHOP_ADOPT_PET,
            ints(ItemHash.of("EventVendor"), 47));

        fx.wallet(1, 1_000_000L, 10_000L);
        fx.check(fx.value("SELECT count(*) FROM character_inventory WHERE character_id=1") == 1,
            "non-canonical NPC rejections must not mutate inventory");
        fx.check(fx.value(JOURNAL) == 0, "non-canonical NPC rejections must not write journal");
        P12WaveRouter.shutdownBatchEngine(fx.db);
      } finally {
        P12WaveRouter.shutdownBatchEngine(fx.db);
        ch.finishAndReleaseAll();
      }
      return fx.checks();
    }
  }

  private static int verifyScenarioESellItemFiltersAndPetTabMapping() throws Exception {
    try (var fx = new LedgerFixture()) {
      prepareOnlineSchema(fx);
      seedCanonicalShopCatalog(fx);
      seedSellItemPetCatalog(fx);
      var ch = new EmbeddedChannel();
      try (var ctx = openGameContext(fx.directory, fx.db)) {
        Session online = new Session("online-e", ch, Stage.GAME);
        online.account("LedgerAlice");
        ctx.sessions().claimAccountOwnership(online);
        online.accountId(101L);
        online.characterId(1);
        online.playerSerial(501);
        online.villageEntry(true);
        online.combatPlayerHp(100.0);
        online.questNpc(10, VENDOR);

        // Multi-currency, limited, windowed, level-gated, class-gated, and non-canonical pets must all be rejected
        for (String blockedPet : List.of(
            "Pet_GuildCoin",
            "Pet_Limited",
            "Pet_Windowed",
            "Pet_HighLevel",
            "Pet_WrongClass",
            "Pet_NonCanonical")) {
          assertOnlineRejected(
              fx,
              ctx,
              ch,
              online,
              P12InventoryTransformService.OP_SHOP_ADOPT_PET,
              ints(ItemHash.of(blockedPet)));
        }
        fx.wallet(1, 1_000_000L, 10_000L);
        fx.check(fx.value("SELECT count(*) FROM character_inventory WHERE character_id=1") == 0,
            "filtered SellItem pets must not be granted");

        // Valid pure-gold GOODS canonical PET_TAB offer succeeds and lands in tab=6 (PET_TAB)
        drainPackets(ch);
        fx.check(
            P12WaveRouter.tryHandle(
                ctx,
                online,
                LedgerFixture.signed(
                    P12InventoryTransformService.OP_SHOP_ADOPT_PET,
                    ints(ItemHash.of("Pet_ValidGold")))),
            "valid SellItem pet adoption handled");
        List<Packet> frames = drainPackets(ch);
        fx.wallet(1, 999_200L, 10_000L);
        fx.check(
            fx.value("SELECT count(*) FROM character_inventory WHERE character_id=1 AND item_id='Pet_ValidGold' AND tab=6 AND slot_index=0 AND stack_count=1") == 1,
            "valid SellItem pet must be stored in PET_TAB=6 slot 0");
        fx.check(frames.stream().anyMatch(p -> p.opcode() == 9317), "valid SellItem pet sends gold sync 9317");
        List<Packet> invFrames = frames.stream().filter(p -> p.opcode() == 60812).toList();
        fx.check(invFrames.size() == 1, "valid SellItem pet sends 60812 slot sync");
        assertSlotSync(fx, invFrames.getFirst(), 6L, 0L, 1L);
        fx.check(fx.value(JOURNAL + " WHERE reason_opcode=0xAFE6") == 4,
            "valid SellItem pet writes 4 balanced journal rows");
        fx.audit();
        P12WaveRouter.shutdownBatchEngine(fx.db);
      } finally {
        P12WaveRouter.shutdownBatchEngine(fx.db);
        ch.finishAndReleaseAll();
      }
      return fx.checks();
    }
  }

  private static int verifyScenarioFMaxPossessionLimitAndConcurrency() throws Exception {
    int total = 0;
    // 1. Sequential double-adopt against MaxPossessionLimit=1
    try (var fx = new LedgerFixture()) {
      prepareOnlineSchema(fx);
      seedCanonicalShopCatalog(fx);
      seedSellItemPetCatalog(fx);
      var ch = new EmbeddedChannel();
      try (var ctx = openGameContext(fx.directory, fx.db)) {
        Session online = new Session("online-f", ch, Stage.GAME);
        online.account("LedgerAlice");
        ctx.sessions().claimAccountOwnership(online);
        online.accountId(101L);
        online.characterId(1);
        online.playerSerial(501);
        online.villageEntry(true);
        online.combatPlayerHp(100.0);
        online.questNpc(10, VENDOR);
        byte[] adoptUnique = ints(ItemHash.of("Pet_UniqueLimit1"));
        fx.check(
            fx.value("SELECT count(*) FROM sqlite_master WHERE type='table' AND name='p8_bank_item'") == 0,
            "minimal DB without p8_bank_item still enforces MaxPossessionLimit");

        drainPackets(ch);
        fx.check(
            P12WaveRouter.tryHandle(
                ctx,
                online,
                LedgerFixture.signed(P12InventoryTransformService.OP_SHOP_ADOPT_PET, adoptUnique)),
            "first limited pet adoption handled");
        drainPackets(ch);
        assertOnlineRejected(
            fx, ctx, ch, online, P12InventoryTransformService.OP_SHOP_ADOPT_PET, adoptUnique);
        fx.wallet(1, 999_100L, 10_000L);
        fx.check(
            fx.value("SELECT COALESCE(SUM(stack_count),0) FROM character_inventory WHERE character_id=1 AND item_id='Pet_UniqueLimit1'") == 1,
            "sequential MaxPossessionLimit=1 holds exactly 1 pet");
        fx.check(fx.value(JOURNAL + " WHERE reason_opcode=0xAFE6") == 4,
            "sequential MaxPossessionLimit=1 writes exactly 4 journal rows");
        fx.audit();
        P12WaveRouter.shutdownBatchEngine(fx.db);
      } finally {
        P12WaveRouter.shutdownBatchEngine(fx.db);
        ch.finishAndReleaseAll();
      }
      total += fx.checks();
    }

    // 2. Concurrent two-thread adopt against MaxPossessionLimit=1
    try (var fx = new LedgerFixture()) {
      prepareOnlineSchema(fx);
      seedCanonicalShopCatalog(fx);
      seedSellItemPetCatalog(fx);
      var dao = new P12WaveStateDao(fx.db);
      int uniqueHash = ItemHash.of("Pet_UniqueLimit1");
      var ready = new CountDownLatch(2);
      var start = new CountDownLatch(1);
      try (var pool = Executors.newFixedThreadPool(2)) {
        List<Future<P12StockSaveBridge.StockActionResult>> futures = new ArrayList<>();
        for (int worker = 0; worker < 2; worker++) {
          futures.add(
              pool.submit(
                  () -> {
                    ready.countDown();
                    start.await();
                    return P12StockSaveBridge.adoptPetFromShopAtomic(dao, 1, uniqueHash);
                  }));
        }
        ready.await();
        start.countDown();
        int succeeded = 0;
        int rejected = 0;
        for (Future<P12StockSaveBridge.StockActionResult> future : futures) {
          var res = future.get();
          if (res.applied()) {
            succeeded++;
          } else if (res.rejected()) {
            rejected++;
          }
        }
        fx.check(succeeded == 1 && rejected == 1,
            "concurrent MaxPossessionLimit=1 must succeed once and reject once");
      }
      fx.wallet(1, 999_100L, 10_000L);
      fx.check(
          fx.value("SELECT COALESCE(SUM(stack_count),0) FROM character_inventory WHERE character_id=1 AND item_id='Pet_UniqueLimit1'") == 1,
          "concurrent MaxPossessionLimit=1 holds exactly 1 pet");
      fx.check(fx.value(JOURNAL + " WHERE reason_opcode=0xAFE6") == 4,
          "concurrent MaxPossessionLimit=1 writes exactly 4 journal rows");
      fx.audit();
      total += fx.checks();
    }

    // 3. Personal bank (p8_bank_item category=0) holds 1 unique pet -> 0xAFE6 rejected with zero charge, then succeeds once removed
    try (var fx = new LedgerFixture()) {
      prepareOnlineSchema(fx);
      seedCanonicalShopCatalog(fx);
      seedSellItemPetCatalog(fx);
      try (var tx = new WriteTxn(fx.observer)) {
        LedgerSchema.install(fx.observer);
        tx.commit();
      }
      fx.exec("""
          CREATE TABLE IF NOT EXISTS p8_bank_item (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            owner_id INTEGER NOT NULL,
            category INTEGER NOT NULL,
            page INTEGER NOT NULL CHECK(page >= 0 AND page < 6),
            slot INTEGER NOT NULL CHECK(slot >= 0 AND slot < 48),
            item_row_id INTEGER NOT NULL,
            item_id TEXT NOT NULL,
            stack_count INTEGER NOT NULL CHECK(stack_count > 0),
            enhance_level INTEGER NOT NULL DEFAULT 0,
            grade TEXT NOT NULL DEFAULT '',
            durability REAL NOT NULL DEFAULT 0,
            option_choice TEXT NOT NULL DEFAULT '',
            UNIQUE (owner_id, category, page, slot)
          )
          """);
      fx.exec("""
          INSERT INTO p8_bank_item(owner_id, category, page, slot, item_row_id, item_id, stack_count)
          VALUES (1, 0, 0, 0, 208, 'Pet_UniqueLimit1', 1)
          """);
      var ch = new EmbeddedChannel();
      try (var ctx = openGameContext(fx.directory, fx.db)) {
        Session online = onlineVillageSession(ch, "online-f-bank");
        ctx.sessions().claimAccountOwnership(online);
        byte[] adoptUnique = ints(ItemHash.of("Pet_UniqueLimit1"));

        assertOnlineRejected(
            fx, ctx, ch, online, P12InventoryTransformService.OP_SHOP_ADOPT_PET, adoptUnique);
        fx.wallet(1, 1_000_000L, 10_000L);
        fx.check(
            fx.value("SELECT count(*) FROM character_inventory WHERE character_id=1 AND item_id='Pet_UniqueLimit1'") == 0,
            "personal bank blocked 0xAFE6 must not grant pet");
        fx.check(fx.value(JOURNAL) == 0, "personal bank blocked 0xAFE6 must not write journal");

        fx.exec("DELETE FROM p8_bank_item WHERE owner_id=1 AND category=0 AND item_id='Pet_UniqueLimit1'");
        drainPackets(ch);
        fx.check(
            P12WaveRouter.tryHandle(
                ctx,
                online,
                LedgerFixture.signed(P12InventoryTransformService.OP_SHOP_ADOPT_PET, adoptUnique)),
            "0xAFE6 pet adoption succeeds once personal bank is cleared");
        drainPackets(ch);
        fx.wallet(1, 999_100L, 10_000L);
        fx.check(
            fx.value("SELECT COALESCE(SUM(stack_count),0) FROM character_inventory WHERE character_id=1 AND item_id='Pet_UniqueLimit1'") == 1,
            "0xAFE6 grants pet after personal bank cleared");
        fx.check(fx.value(JOURNAL + " WHERE reason_opcode=0xAFE6") == 4,
            "0xAFE6 writes 4 balanced journal rows after personal bank cleared");
        fx.audit();
        P12WaveRouter.shutdownBatchEngine(fx.db);
      } finally {
        P12WaveRouter.shutdownBatchEngine(fx.db);
        ch.finishAndReleaseAll();
      }
      total += fx.checks();
    }
    return total;
  }

  private static int verifyScenarioGCanonicalPriorityAndContentShopBypassBlocked() throws Exception {
    try (var fx = new LedgerFixture()) {
      prepareOnlineSchema(fx);
      seedCanonicalShopCatalog(fx);
      seedSellItemPetCatalog(fx);
      try (var tx = new WriteTxn(fx.observer)) {
        LedgerSchema.install(fx.observer);
        tx.commit();
      }
      fx.exec("INSERT INTO ShopInfo(row_id, Id, IsCanonical) VALUES (11, 'CanonGeneralShop', 1)");
      fx.exec("INSERT INTO FixedNpcInfo(row_id, Id, Shop_table, Shop_row_id) VALUES (3, 'Blacksmith', 'ShopInfo', 11)");
      fx.exec("""
          INSERT INTO ItemInfo(row_id, Id, InventoryTab, Grade, MaxStackCount, MaxPossessionLimit)
          VALUES (209, 'Pet_GatedApex', 'PET_TAB', 'LEGEND', 1, 0)
          """);
      fx.exec("""
          INSERT INTO SellItem(
            row_id, Shop_row_id, RowKind, SellItemRef_row_id, OutputItemId, Price_Gold,
            RegisterTime, UnRegisterTime, RequiredGuildLevelRange, RequiredKirenosLevel,
            RequiredLevelRange, RequiredTierAttackPowerRange, VisibleClassType,
            Price_FriendPoint, Price_GuildCoin, Price_ImprintingCoin, Price_WarPoint,
            Price_MemberSiegeCoin, Price_DestinyPoint, Price_MentorPoint, Price_MenteePoint, Price_Mileage
          ) VALUES
            (1011, 10, 'GOODS', NULL, 'Pet_GatedApex', '700', '', '', '', '0', '(60,70)', '(500,1000)', 'WARRIOR', '0', '0', '0', '0', '0', '0', '0', '0', '0')
          """);
      // Mirror Pet_GatedApex with cheaper price and add a content-only PET entry in p12_content_shop_item
      fx.exec("""
          INSERT INTO p12_content_shop_item(shop_entry_id,shop_id,output_item_id,category,price,stack_count,source_xml)
          VALUES ('pet:gated','fixture','Pet_GatedApex','PET',100,1,'fixture.xml'),
                 ('pet:content_only','fixture','Pet_ContentOnly','PET',200,1,'fixture.xml')
          """);
      byte[] adoptGated = ints(ItemHash.of("Pet_GatedApex"));
      byte[] adoptValidGold = ints(ItemHash.of("Pet_ValidGold"));
      byte[] adoptContentOnly = ints(ItemHash.of("Pet_ContentOnly"));

      var ch = new EmbeddedChannel();
      try (var ctx = openGameContext(fx.directory, fx.db)) {
        // 1. Standing next to canonical non-pet shop NPC (Blacksmith, Shop 11) -> reject all 0xAFE6
        Session nonPetVendor = new Session("online-g-blacksmith", ch, Stage.GAME);
        nonPetVendor.account("LedgerAlice");
        ctx.sessions().claimAccountOwnership(nonPetVendor);
        nonPetVendor.accountId(101L);
        nonPetVendor.characterId(1);
        nonPetVendor.playerSerial(501);
        nonPetVendor.villageEntry(true);
        nonPetVendor.combatPlayerHp(100.0);
        nonPetVendor.questNpc(30, "Blacksmith");
        nonPetVendor.actorStatusValues(Map.of("TierAttackPower", 600.0));
        assertOnlineRejected(fx, ctx, ch, nonPetVendor, P12InventoryTransformService.OP_SHOP_ADOPT_PET, adoptGated);
        assertOnlineRejected(fx, ctx, ch, nonPetVendor, P12InventoryTransformService.OP_SHOP_ADOPT_PET, adoptValidGold);
        assertOnlineRejected(fx, ctx, ch, nonPetVendor, P12InventoryTransformService.OP_SHOP_ADOPT_PET, adoptContentOnly);
        fx.wallet(1, 1_000_000L, 10_000L);
        fx.check(fx.value("SELECT count(*) FROM character_inventory WHERE character_id=1") == 0,
            "cross-shop 0xAFE6 must not grant pet");
        fx.check(fx.value(JOURNAL) == 0, "cross-shop 0xAFE6 must not write journal");

        // 2. Standing next to canonical pet shop NPC (Gilbert, Shop 10) but failing tier/level/class gates or content-only
        Session petVendor = new Session("online-g-gilbert", ch, Stage.GAME);
        petVendor.account("LedgerAlice");
        ctx.sessions().claimAccountOwnership(petVendor);
        petVendor.accountId(101L);
        petVendor.characterId(1);
        petVendor.playerSerial(501);
        petVendor.villageEntry(true);
        petVendor.combatPlayerHp(100.0);
        petVendor.questNpc(10, VENDOR);

        // 2a. Insufficient TierAttackPower (100 < 500) -> rejected (no fallback to p12_content_shop_item)
        petVendor.actorStatusValues(Map.of("TierAttackPower", 100.0));
        assertOnlineRejected(fx, ctx, ch, petVendor, P12InventoryTransformService.OP_SHOP_ADOPT_PET, adoptGated);

        // 2b. Insufficient level (50 < 60) -> rejected
        petVendor.actorStatusValues(Map.of("TierAttackPower", 600.0));
        fx.exec("UPDATE game_character SET level=50, class_id=1 WHERE id=1");
        assertOnlineRejected(fx, ctx, ch, petVendor, P12InventoryTransformService.OP_SHOP_ADOPT_PET, adoptGated);

        // 2c. Wrong class (ROGUE != WARRIOR) -> rejected
        fx.exec("UPDATE game_character SET level=60, class_id=2 WHERE id=1");
        assertOnlineRejected(fx, ctx, ch, petVendor, P12InventoryTransformService.OP_SHOP_ADOPT_PET, adoptGated);

        // 2d. Content-only pet (absent from SellItem) -> rejected even with valid stats at pet shop
        fx.exec("UPDATE game_character SET level=60, class_id=1 WHERE id=1");
        assertOnlineRejected(fx, ctx, ch, petVendor, P12InventoryTransformService.OP_SHOP_ADOPT_PET, adoptContentOnly);
        fx.wallet(1, 1_000_000L, 10_000L);
        fx.check(fx.value("SELECT count(*) FROM character_inventory WHERE character_id=1") == 0,
            "gated/content-only 0xAFE6 rejections must not grant pet");
        fx.check(fx.value(JOURNAL) == 0, "gated/content-only 0xAFE6 rejections must not write journal");

        // 3. Standing next to Gilbert with all gates satisfied -> succeeds at canonical SellItem price (700, not 100)
        drainPackets(ch);
        fx.check(
            P12WaveRouter.tryHandle(
                ctx,
                petVendor,
                LedgerFixture.signed(P12InventoryTransformService.OP_SHOP_ADOPT_PET, adoptGated)),
            "eligible canonical pet adoption handled");
        List<Packet> frames = drainPackets(ch);
        fx.wallet(1, 999_300L, 10_000L);
        fx.check(
            fx.value("SELECT count(*) FROM character_inventory WHERE character_id=1 AND item_id='Pet_GatedApex' AND tab=6 AND slot_index=0 AND stack_count=1") == 1,
            "eligible canonical pet stored in PET_TAB=6 slot 0");
        fx.check(frames.stream().anyMatch(p -> p.opcode() == 9317), "eligible canonical pet sends gold sync 9317");
        List<Packet> invFrames = frames.stream().filter(p -> p.opcode() == 60812).toList();
        fx.check(invFrames.size() == 1, "eligible canonical pet sends 60812 slot sync");
        assertSlotSync(fx, invFrames.getFirst(), 6L, 0L, 1L);
        fx.check(fx.value(JOURNAL + " WHERE reason_opcode=0xAFE6") == 4,
            "eligible canonical pet writes 4 balanced journal rows");
        fx.audit();
        P12WaveRouter.shutdownBatchEngine(fx.db);
      } finally {
        P12WaveRouter.shutdownBatchEngine(fx.db);
        ch.finishAndReleaseAll();
      }
      return fx.checks();
    }
  }

  private static int verifyScenarioGExpiredBatchSaleRejection() throws Exception {
    int total = 0;
    try (var fx = new LedgerFixture()) {
      prepareOnlineSchema(fx);
      seedCanonicalShopCatalog(fx);
      try (var tx = new WriteTxn(fx.observer)) {
        LedgerSchema.install(fx.observer);
        tx.commit();
      }
      long permanentId = fx.insert(1, 1, 0, 6101L, 2, 2);
      long expiredId = fx.insert(1, 1, 1, 6102L, 2, 2);
      long malformedId = fx.insert(1, 1, 2, 6103L, 2, 1);
      long futureId = fx.insert(1, 1, 3, 6104L, 2, 2);
      fx.exec("UPDATE character_inventory SET expire_time='2020-01-01 00:00:00' WHERE id=?", expiredId);
      fx.exec("UPDATE character_inventory SET expire_time='invalid-date' WHERE id=?", malformedId);
      fx.exec("UPDATE character_inventory SET expire_time='2099-01-01 00:00:00' WHERE id=?", futureId);
      int vendorHash = ItemHash.of(VENDOR);

      var ch = new EmbeddedChannel();
      try (var ctx = openGameContext(fx.directory, fx.db)) {
        Session online = new Session("online-g", ch, Stage.GAME);
        online.account("LedgerAlice");
        online.accountId(101L);
        online.characterId(1);
        online.playerSerial(501);
        online.villageEntry(true);
        online.combatPlayerHp(100.0);
        online.questNpc(10, VENDOR);
        ctx.sessions().claimAccountOwnership(online);

        // 1. Expired single slot in 0xFA1F -> rejected
        assertOnlineRejected(fx, ctx, ch, online, P12InventoryTransformService.OP_SHOP_SELL_ITEMS,
            buildBatchSell(vendorHash, new int[][] {{1, 1, 2}}));
        // 2. Malformed expire_time in 0xFA1F -> rejected fail-closed
        assertOnlineRejected(fx, ctx, ch, online, P12InventoryTransformService.OP_SHOP_SELL_ITEMS,
            buildBatchSell(vendorHash, new int[][] {{1, 2, 1}}));
        // 3. Mixed batch (valid permanent + expired) -> entire batch rejected and rolled back
        assertOnlineRejected(fx, ctx, ch, online, P12InventoryTransformService.OP_SHOP_SELL_ITEMS,
            buildBatchSell(vendorHash, new int[][] {{1, 0, 2}, {1, 1, 2}}));
        fx.wallet(1, 1_000_000L, 10_000L);
        fx.check(fx.value("SELECT count(*) FROM character_inventory WHERE character_id=1") == 4,
            "rejected expired 0xFA1F batches must not mutate inventory");
        fx.check(fx.value("SELECT stack_count FROM character_inventory WHERE id=?", permanentId) == 2,
            "rolled-back valid slot in mixed expired batch must retain stack_count=2");
        fx.check(fx.value(JOURNAL) == 0, "rejected expired 0xFA1F batches must not write journal");

        // 4. Permanent + unexpired future timed item -> succeeds
        drainPackets(ch);
        fx.check(
            P12WaveRouter.tryHandle(
                ctx,
                online,
                LedgerFixture.signed(
                    P12InventoryTransformService.OP_SHOP_SELL_ITEMS,
                    buildBatchSell(vendorHash, new int[][] {{1, 0, 2}, {1, 3, 2}}))),
            "valid permanent + future timed batch sell handled");
        drainPackets(ch);
        fx.wallet(1, 1_001_000L, 10_000L);
        fx.check(fx.value("SELECT count(*) FROM character_inventory WHERE id IN (?,?)", permanentId, futureId) == 0,
            "sold permanent and unexpired timed slots must be deleted");
        fx.check(fx.value("SELECT count(*) FROM character_inventory WHERE id IN (?,?)", expiredId, malformedId) == 2,
            "expired and malformed slots must remain untouched");
        fx.check(fx.value(JOURNAL + " WHERE reason_opcode=0xFA1F") == 6,
            "valid batch sell must write 6 balanced journal rows");
        fx.audit();
        P12WaveRouter.shutdownBatchEngine(fx.db);
      } finally {
        P12WaveRouter.shutdownBatchEngine(fx.db);
        ch.finishAndReleaseAll();
      }
      total += fx.checks();
    }
    return total;
  }

  private static int verifyScenarioGMultiSourceArbitrageAndHotReload() throws Exception {
    int total = 0;
    int vendorHash = ItemHash.of(VENDOR);
    byte[] sellOnePotion = buildBatchSell(vendorHash, new int[][] {{1, 0, 1}});

    // Scenario A: non-inverted p12_content_* + inverted stock SellItem/ItemInfo
    try (var fx = new LedgerFixture()) {
      prepareOnlineSchema(fx);
      seedCanonicalShopCatalog(fx);
      try (var tx = new WriteTxn(fx.observer)) {
        LedgerSchema.install(fx.observer);
        tx.commit();
      }
      fx.exec("INSERT INTO ItemInfo(row_id, Id, InventoryTab, Grade, MaxStackCount, SellPrice, CanSellTotheShop) "
          + "VALUES (301, 'Stock_Arb_Mat', 'MATERIAL_TAB', 'COMMON', 99, 300, 'true')");
      fx.exec("CREATE TABLE SellItem(row_id INTEGER PRIMARY KEY, RowKind TEXT, OutputItemId TEXT, Price_Gold INTEGER, OutputItemStackCount INTEGER)");
      fx.exec("INSERT INTO SellItem(row_id, RowKind, OutputItemId, Price_Gold, OutputItemStackCount) "
          + "VALUES (1, 'GOODS', 'Stock_Arb_Mat', 100, 1)");
      fx.insert(1, 1, 0, 7101L, 2, 3);
      var stateDao = new P12WaveStateDao(fx.db);
      fx.check(!P12EconomyService.enforceRuntimeArbitrageGuard(stateDao),
          "Scenario A: guard must detect stock SellItem/ItemInfo inversion when p12_content_* is non-empty");
      var ch = new EmbeddedChannel();
      try (var ctx = openGameContext(fx.directory, fx.db)) {
        Session online = onlineVillageSession(ch, "online-g-a");
        ctx.sessions().claimAccountOwnership(online);
        assertOnlineRejected(fx, ctx, ch, online, P12InventoryTransformService.OP_SHOP_SELL_ITEMS, sellOnePotion);
        fx.wallet(1, 1_000_000L, 10_000L);
        fx.check(fx.value("SELECT stack_count FROM character_inventory WHERE character_id=1 AND tab=1 AND slot_index=0") == 3,
            "Scenario A: rejected 0xFA1F must not mutate inventory");
        fx.check(fx.value(JOURNAL) == 0, "Scenario A: rejected 0xFA1F must not write journal");
        P12WaveRouter.shutdownBatchEngine(fx.db);
      } finally {
        P12WaveRouter.shutdownBatchEngine(fx.db);
        ch.finishAndReleaseAll();
      }
      total += fx.checks();
    }

    // Scenario B: cross-table inversion (p12_content_* safe: 250 <= 1000; SellItem/ItemInfo safe: 50 <= 100;
    // cross-table SellItem buy 100 < p12_content_item_price sell 250)
    try (var fx = new LedgerFixture()) {
      prepareOnlineSchema(fx);
      seedCanonicalShopCatalog(fx);
      try (var tx = new WriteTxn(fx.observer)) {
        LedgerSchema.install(fx.observer);
        tx.commit();
      }
      fx.exec("UPDATE ItemInfo SET SellPrice=50, CanSellTotheShop='true' WHERE Id='Potion'");
      fx.exec("CREATE TABLE SellItem(row_id INTEGER PRIMARY KEY, RowKind TEXT, OutputItemId TEXT, Price_Gold INTEGER, OutputItemStackCount INTEGER)");
      fx.exec("INSERT INTO SellItem(row_id, RowKind, OutputItemId, Price_Gold, OutputItemStackCount) "
          + "VALUES (1, 'GOODS', 'Potion', 100, 1)");
      fx.insert(1, 1, 0, 7201L, 2, 3);
      var stateDao = new P12WaveStateDao(fx.db);
      fx.check(!P12EconomyService.enforceRuntimeArbitrageGuard(stateDao),
          "Scenario B: guard must detect cross-table SellItem buy < p12_content_item_price sell");
      var direct =
          P12StockSaveBridge.sellInventoryItemsAtomic(
              stateDao, 1, List.of(new P12StockSaveBridge.SellItemRequest(1, 0, 1)));
      fx.check(direct.rejected(), "Scenario B: direct 0xFA1F bridge must reject cross-table arbitrage");
      var ch = new EmbeddedChannel();
      try (var ctx = openGameContext(fx.directory, fx.db)) {
        Session online = onlineVillageSession(ch, "online-g-b");
        ctx.sessions().claimAccountOwnership(online);
        assertOnlineRejected(fx, ctx, ch, online, P12InventoryTransformService.OP_SHOP_SELL_ITEMS, sellOnePotion);
        fx.wallet(1, 1_000_000L, 10_000L);
        fx.check(fx.value("SELECT stack_count FROM character_inventory WHERE character_id=1 AND tab=1 AND slot_index=0") == 3,
            "Scenario B: rejected 0xFA1F must not mutate inventory");
        fx.check(fx.value(JOURNAL) == 0, "Scenario B: rejected 0xFA1F must not write journal");
        P12WaveRouter.shutdownBatchEngine(fx.db);
      } finally {
        P12WaveRouter.shutdownBatchEngine(fx.db);
        ch.finishAndReleaseAll();
      }
      total += fx.checks();
    }

    // Scenario C: normal pricing succeeds (with Price_Gold=0 non-gold row) + hot-insert invalidates cache
    try (var fx = new LedgerFixture()) {
      prepareOnlineSchema(fx);
      seedCanonicalShopCatalog(fx);
      fx.exec("UPDATE ItemInfo SET SellPrice=50, CanSellTotheShop='true' WHERE Id='Potion'");
      fx.exec("CREATE TABLE SellItem(row_id INTEGER PRIMARY KEY, RowKind TEXT, OutputItemId TEXT, Price_Gold INTEGER, OutputItemStackCount INTEGER, Price_GuildCoin INTEGER)");
      fx.exec("INSERT INTO SellItem(row_id, RowKind, OutputItemId, Price_Gold, OutputItemStackCount, Price_GuildCoin) "
          + "VALUES (1, 'GOODS', 'Potion', 400, 1, 0), (2, 'GOODS', 'Potion', 0, 1, 10)");
      fx.insert(1, 1, 0, 7301L, 2, 3);
      var stateDao = new P12WaveStateDao(fx.db);
      fx.check(P12EconomyService.enforceRuntimeArbitrageGuard(stateDao),
          "Scenario C: guard must allow legitimate pricing with non-gold Price_Gold=0 row");
      var ch = new EmbeddedChannel();
      try (var ctx = openGameContext(fx.directory, fx.db)) {
        Session online = onlineVillageSession(ch, "online-g-c");
        ctx.sessions().claimAccountOwnership(online);
        drainPackets(ch);
        fx.check(
            P12WaveRouter.tryHandle(
                ctx, online, LedgerFixture.signed(P12InventoryTransformService.OP_SHOP_SELL_ITEMS, sellOnePotion)),
            "Scenario C: legitimate 0xFA1F batch sell handled");
        drainPackets(ch);
        fx.wallet(1, 1_000_050L, 10_000L);
        fx.check(fx.value("SELECT stack_count FROM character_inventory WHERE character_id=1 AND tab=1 AND slot_index=0") == 2,
            "Scenario C: legitimate 0xFA1F decremented stack");

        // Hot-insert inverted SellItem row WITHOUT calling clearArbitrageCache
        fx.exec("INSERT INTO SellItem(row_id, RowKind, OutputItemId, Price_Gold, OutputItemStackCount, Price_GuildCoin) "
            + "VALUES (3, 'GOODS', 'Potion', 100, 1, 0)");
        fx.check(!P12EconomyService.enforceRuntimeArbitrageGuard(stateDao),
            "Scenario C: hot-inserted inverted row must invalidate cache immediately");
        assertOnlineRejected(fx, ctx, ch, online, P12InventoryTransformService.OP_SHOP_SELL_ITEMS, sellOnePotion);
        fx.wallet(1, 1_000_050L, 10_000L);
        fx.check(fx.value("SELECT stack_count FROM character_inventory WHERE character_id=1 AND tab=1 AND slot_index=0") == 2,
            "Scenario C: post-hot-update rejected 0xFA1F must not mutate inventory");
        fx.audit();
        P12WaveRouter.shutdownBatchEngine(fx.db);
      } finally {
        P12WaveRouter.shutdownBatchEngine(fx.db);
        ch.finishAndReleaseAll();
      }
      total += fx.checks();
    }
    return total;
  }

  private static int verifyScenarioGUnimplementedCashShopFailClosed() throws Exception {
    try (var fx = new LedgerFixture()) {
      prepareOnlineSchema(fx);
      fx.exec("INSERT OR IGNORE INTO account(id, login, cash_point) VALUES (101, 'LedgerAlice', 5000)");
      fx.exec(
          "CREATE TABLE IF NOT EXISTS cash_product("
              + "product_id TEXT PRIMARY KEY, oid_product INTEGER, price_point INTEGER,"
              + " discount_price INTEGER DEFAULT 0, on_shelf INTEGER,"
              + " is_cash_usable INTEGER, is_gold_usable INTEGER DEFAULT 0)");
      fx.exec(
          "INSERT OR REPLACE INTO cash_product"
              + "(product_id, oid_product, price_point, discount_price, on_shelf, is_cash_usable, is_gold_usable)"
              + " VALUES ('entitlement_40', 4001, 200, 0, 1, 1, 0)");
      int[] failClosedOps = {
        P12EconomyService.OP_CASHSHOP_CANCEL_PURCHASE,
        P12EconomyService.OP_CASHSHOP_CHECK_CONSTRAINT,
        P12EconomyService.OP_CASHSHOP_PRODUCT_INFO,
        P12EconomyService.OP_CASHSHOP_COMBO_PACKAGE_LIST,
      };
      var ch = new EmbeddedChannel();
      try (var ctx = openGameContext(fx.directory, fx.db)) {
        Session online = new Session("online-g-cashshop", ch, Stage.GAME);
        online.account("LedgerAlice");
        ctx.sessions().claimAccountOwnership(online);
        online.accountId(101L);
        online.characterId(1);
        online.playerSerial(501);
        online.villageEntry(true);
        online.combatPlayerHp(100.0);

        for (int op : failClosedOps) {
          assertOnlineRejected(fx, ctx, ch, online, op, new byte[0]);
        }
        fx.wallet(1, 1_000_000L, 10_000L);
        fx.check(
            fx.value("SELECT cash_point FROM account WHERE id=101") == 5000L,
            "fail-closed CashShop opcodes must not mutate cash_point");
        fx.check(
            fx.value("SELECT count(*) FROM character_inventory WHERE character_id=1") == 0,
            "fail-closed CashShop opcodes must not mutate inventory");
        fx.check(
            new P12WaveStateDao(fx.db).countTableRows("p12_cashshop_entitlement", 1) == 0,
            "fail-closed CashShop opcodes must not grant entitlements");

        // Implemented CashShop opcodes continue returning Result=0 normally
        for (int op : new int[] {
          P12EconomyService.OP_CASHSHOP_HOT_LIST,
          P12EconomyService.OP_CASHSHOP_MAIN_HOT_LIST,
          P12EconomyService.OP_CASHSHOP_CHECK_BUYABLE
        }) {
          drainPackets(ch);
          fx.check(
              P12WaveRouter.tryHandle(ctx, online, LedgerFixture.signed(op, new byte[0])),
              "implemented CashShop op handled 0x" + Integer.toHexString(op));
          List<Packet> frames = drainPackets(ch);
          fx.check(frames.size() == 1, "implemented CashShop op sends 1 reply 0x" + Integer.toHexString(op));
          int result;
          if (op == P12EconomyService.OP_CASHSHOP_HOT_LIST
              || op == P12EconomyService.OP_CASHSHOP_MAIN_HOT_LIST) {
            PacketReader reader = new PacketReader(frames.getFirst().body());
            reader.u32(); // OnPageProductCount
            result = (int) reader.u32(); // Result
          } else {
            Map<String, Object> decoded =
                P12BinaryWireCodec.decodeReply(P12BinaryWireCodec.route(op), frames.getFirst().body());
            result = ((Number) decoded.get("Result")).intValue();
          }
          fx.check(
              result == 0,
              "implemented CashShop op returns Result=0 for 0x" + Integer.toHexString(op));
        }

        // Unimplemented CashShopSystem opcode fails closed with Result=1
        Map<String, Object> unimplOverrides = new LinkedHashMap<>();
        unimplOverrides.put("Result", 0);
        P12EconomyService.handleWave2(
            new P12WaveStateDao(fx.db), 1, online, "CashShopSystem", new Packet(0xFFFF, new byte[0]), unimplOverrides);
        fx.check(
            Integer.valueOf(1).equals(unimplOverrides.get("Result")),
            "unimplemented CashShopSystem opcode must fail closed with Result=1");

        // Non-CashShopSystem Wave 2 route must not fall into P12CashShop fallback
        Map<String, Object> nonCashOverrides = new LinkedHashMap<>();
        nonCashOverrides.put("Result", 0);
        P12EconomyService.handleWave2(
            new P12WaveStateDao(fx.db), 1, online, "FutureWave2System", new Packet(0x5706, new byte[0]), nonCashOverrides);
        fx.check(
            Integer.valueOf(0).equals(nonCashOverrides.get("Result")),
            "non-CashShopSystem Wave 2 dispatch must not be forced to Result=1 by P12CashShop");

        P12WaveRouter.shutdownBatchEngine(fx.db);
      } finally {
        P12WaveRouter.shutdownBatchEngine(fx.db);
        ch.finishAndReleaseAll();
      }
      return fx.checks();
    }
  }

  private static int verifyScenarioHBatchSellFailClosedWhenStockNotApplicable() throws Exception {
    int total = 0;
    total += verifyBatchSellFailClosedWhenStockSyncDisabled();
    total += verifyBatchSellFailClosedWhenGameCharacterMissing();
    return total;
  }

  private static int verifyBatchSellFailClosedWhenStockSyncDisabled() throws Exception {
    try (var fx = new LedgerFixture()) {
      prepareOnlineSchema(fx);
      seedCanonicalShopCatalog(fx);
      var stateDao = new P12WaveStateDao(fx.db);
      stateDao.ensureSchema(fx.observer);
      fx.insert(1, 1, 0, 9101L, 2, 4);

      int vendorHash = ItemHash.of(VENDOR);
      byte[] validSell = buildBatchSell(vendorHash, new int[][] {{1, 0, 2}});
      byte[] emptySell = buildBatchSell(vendorHash, new int[0][]);
      var ch = new EmbeddedChannel();
      String prev = System.getProperty(P12StockSaveBridge.STOCK_SYNC_FLAG);
      try (var ctx = openGameContext(fx.directory, fx.db)) {
        Session online = onlineVillageSession(ch, "online-h-disabled");
        ctx.sessions().claimAccountOwnership(online);
        System.setProperty(P12StockSaveBridge.STOCK_SYNC_FLAG, "false");
        for (byte[] body : List.of(validSell, emptySell)) {
          assertDirectHandleFailClosed(
              fx, stateDao, fx.alice, new Packet(P12InventoryTransformService.OP_SHOP_SELL_ITEMS, body));
          assertOfflineDispatchNoSyncFrames(fx, fx.alice, body);
          assertDirectHandleFailClosed(
              fx, stateDao, online, LedgerFixture.signed(P12InventoryTransformService.OP_SHOP_SELL_ITEMS, body));
          assertOnlineRejected(fx, ctx, ch, online, P12InventoryTransformService.OP_SHOP_SELL_ITEMS, body);
        }
        fx.check(
            fx.value("SELECT count(*) FROM p12_progression_state WHERE state_key='shop_batch_sells'") == 0,
            "stockSync=false must not increment shop_batch_sells");
        fx.wallet(1, 1_000_000L, 10_000L);
        fx.check(
            fx.value("SELECT stack_count FROM character_inventory WHERE character_id=1 AND tab=1 AND slot_index=0") == 4,
            "stockSync=false must not mutate inventory");
        P12WaveRouter.shutdownBatchEngine(fx.db);
      } finally {
        if (prev == null) {
          System.clearProperty(P12StockSaveBridge.STOCK_SYNC_FLAG);
        } else {
          System.setProperty(P12StockSaveBridge.STOCK_SYNC_FLAG, prev);
        }
        ch.finishAndReleaseAll();
      }
      return fx.checks();
    }
  }

  private static int verifyScenarioHBatchSaleBuyBackJournalRoundTrip() throws Exception {
    try (var fx = new LedgerFixture()) {
      prepareOnlineSchema(fx);
      seedCanonicalShopCatalog(fx);
      fx.exec("ALTER TABLE character_inventory ADD COLUMN created_at TEXT DEFAULT '2026-01-01'");
      fx.exec("ALTER TABLE ItemInfo ADD COLUMN PriceCategory TEXT DEFAULT ''");
      fx.exec("CREATE TABLE IF NOT EXISTS character_inventory_expansion(character_id INTEGER PRIMARY KEY, paid_expand_level INTEGER NOT NULL DEFAULT 0)");
      fx.exec("CREATE TABLE IF NOT EXISTS InventoryExtendLevelInfo(ExpandLevel INTEGER, SlotSize INTEGER, CashInventoryNumber INTEGER, src_file TEXT)");
      fx.exec("INSERT INTO InventoryExtendLevelInfo(ExpandLevel,SlotSize,CashInventoryNumber,src_file) VALUES (1,32,0,'GeneralInfo_CN.xml')");
      fx.exec("UPDATE ItemInfo SET SellPrice=250, CanSellTotheShop='true' WHERE row_id=2");
      fx.exec("UPDATE ItemInfo SET SellPrice=1200, CanSellTotheShop='true' WHERE row_id=3");
      fx.exec("UPDATE ItemInfo SET SellPrice=0, CanSellTotheShop='false' WHERE row_id=4");
      try (var tx = new WriteTxn(fx.observer)) {
        LedgerSchema.install(fx.observer);
        tx.commit();
      }
      long bladeId = fx.insert(1, 0, 0, 9101L, 3, 1);
      long potionId = fx.insert(1, 1, 0, 9102L, 2, 5);
      long singleBladeId = fx.insert(1, 0, 1, 9103L, 3, 1);
      fx.insert(1, 1, 2, 9104L, 4, 1); // unsellable for rollback check
      int vendorHash = ItemHash.of(VENDOR);
      var ch = new EmbeddedChannel();
      try (var ctx = openGameContext(fx.directory, fx.db)) {
        Session online = onlineVillageSession(ch, "online-h-buyback");
        ctx.sessions().claimAccountOwnership(online);

        // 1. Atomic rollback when one slot in a buyback-enabled batch is invalid
        assertOnlineRejected(
            fx,
            ctx,
            ch,
            online,
            P12InventoryTransformService.OP_SHOP_SELL_ITEMS,
            buildBatchSell(vendorHash, new int[][] {{0, 0, 1}, {1, 2, 1}}));
        fx.wallet(1, 1_000_000L, 10_000L);
        fx.check(fx.value("SELECT count(*) FROM track2_merchant_sale") == 0, "rolled-back batch leaves 0 tickets");
        fx.check(fx.value(JOURNAL) == 0, "rolled-back batch leaves 0 journal rows");

        // 2. Single-slot 0xFA1F -> 0xBF00 roundtrip
        drainPackets(ch);
        fx.check(
            P12WaveRouter.tryHandle(
                ctx,
                online,
                LedgerFixture.signed(
                    P12InventoryTransformService.OP_SHOP_SELL_ITEMS,
                    buildBatchSell(vendorHash, new int[][] {{0, 1, 1}}))),
            "single-slot 0xFA1F buyback batch handled");
        drainPackets(ch);
        fx.wallet(1, 1_001_200L, 10_000L);
        var buyBack = new BuyBackService(fx.db);
        List<BuyBackService.Offer> singleOffers = buyBack.list(1L, VENDOR);
        fx.check(singleOffers.size() == 1, "single-slot batch creates 1 buyback ticket");
        long singleTicket = singleOffers.getFirst().ticket();
        fx.check(
            fx.value(
                    "SELECT count(*) FROM economy_ledger_tx WHERE reason_opcode=0xFA1F AND request_key=?",
                    "town-full:sell:" + singleTicket + ":1:" + VENDOR)
                == 1,
            "single-slot 0xFA1F sell key recorded");
        BuyBackService.Restored restoredSingle = buyBack.restore(1L, VENDOR, singleTicket);
        fx.check(restoredSingle.instance() == singleBladeId, "single-slot blade restored");
        fx.wallet(1, 1_000_000L, 10_000L);
        fx.check(
            fx.value(
                    "SELECT count(*) FROM economy_ledger_tx WHERE reason_opcode=0xBF00 AND request_key=?",
                    "town-full:restore:" + singleTicket + ":1:" + VENDOR)
                == 1,
            "single-slot 0xBF00 restore key recorded");

        // 3. Multi-slot (full Blade + partial Potion 2/5) 0xFA1F -> 0xBF00 roundtrip
        drainPackets(ch);
        fx.check(
            P12WaveRouter.tryHandle(
                ctx,
                online,
                LedgerFixture.signed(
                    P12InventoryTransformService.OP_SHOP_SELL_ITEMS,
                    buildBatchSell(vendorHash, new int[][] {{0, 0, 1}, {1, 0, 2}}))),
            "multi-slot 0xFA1F buyback batch handled");
        drainPackets(ch);
        fx.wallet(1, 1_001_700L, 10_000L);
        List<BuyBackService.Offer> offers = buyBack.list(1L, VENDOR);
        fx.check(offers.size() == 2, "multi-slot batch creates 2 buyback tickets");
        BuyBackService.Offer bladeOffer =
            offers.stream().filter(o -> "Blade".equals(o.item())).findFirst().orElseThrow();
        BuyBackService.Offer potionOffer =
            offers.stream().filter(o -> "Potion".equals(o.item())).findFirst().orElseThrow();
        fx.check(
            fx.value(
                    "SELECT count(*) FROM economy_ledger_tx WHERE reason_opcode=0xFA1F AND request_key=?",
                    "town-full:sell:" + bladeOffer.ticket() + ":1:" + VENDOR)
                == 1,
            "multi-slot full sell key recorded");
        fx.check(
            fx.value(
                    "SELECT count(*) FROM economy_ledger_tx WHERE reason_opcode=0xFA1F AND request_key=?",
                    "town-partial:sell:" + potionOffer.ticket() + ":1:" + VENDOR)
                == 1,
            "multi-slot partial sell key recorded");

        BuyBackService.Restored restoredBlade = buyBack.restore(1L, VENDOR, bladeOffer.ticket());
        BuyBackService.Restored restoredPotion = buyBack.restore(1L, VENDOR, potionOffer.ticket());
        fx.check(restoredBlade.instance() == bladeId, "multi-slot blade restored to original row");
        long partialRestoredUid =
            fx.value(
                "SELECT (coalesce(item_serial_hi,0)<<32)|(item_serial&4294967295) FROM character_inventory WHERE id=?",
                restoredPotion.instance());
        fx.check(
            partialRestoredUid != 0L && partialRestoredUid != 9102L,
            "partial-stack buyback allocates new UID");
        fx.check(
            fx.value(
                    "SELECT count(*) FROM economy_ledger_tx WHERE reason_opcode=0xBF00 AND request_key=?",
                    "town-partial:restore:" + potionOffer.ticket() + ":1:" + VENDOR)
                == 1,
            "multi-slot partial restore key recorded");
        fx.wallet(1, 1_000_000L, 10_000L);
        fx.check(
            fx.value("SELECT sum(stack_count) FROM character_inventory WHERE character_id=1 AND item_id='Potion'")
                == 5,
            "potion total stack conserved at 5");
        fx.check(
            fx.value("SELECT count(*) FROM character_inventory WHERE id=?", potionId) == 1,
            "original partial potion row still present");

        // 4. Existing single-item 0xBE87 -> 0xBF00 zero-regression check
        TownShopSync.sell(fx.db, 1L, VENDOR, 1, 0, 1);
        fx.wallet(1, 1_000_250L, 10_000L);
        BuyBackService.Offer legacySingle = buyBack.list(1L, VENDOR).getFirst();
        buyBack.restore(1L, VENDOR, legacySingle.ticket());
        fx.wallet(1, 1_000_000L, 10_000L);
        fx.check(
            fx.value(
                    "SELECT count(*) FROM economy_ledger_tx WHERE reason_opcode=0xBE87 AND request_key=?",
                    "town-partial:sell:" + legacySingle.ticket() + ":1:" + VENDOR)
                == 1,
            "0xBE87 single sell key preserved");

        // 5. Net double-entry ledger reconciliation for character:1 == 0 for GOLD, Blade, Potion
        String netSql =
            "SELECT coalesce(sum(CASE WHEN side=-1 AND source_account='character:1' THEN delta_amount "
                + "WHEN side=1 AND sink_account='character:1' THEN delta_amount ELSE 0 END),0) "
                + "FROM economy_double_entry_journal WHERE asset_type=?";
        fx.check(fx.value(netSql, "GOLD") == 0L, "net GOLD journal delta == 0 after all roundtrips");
        fx.check(fx.value(netSql, "ITEM:Blade") == 0L, "net Blade journal delta == 0 after all roundtrips");
        fx.check(fx.value(netSql, "ITEM:Potion") == 0L, "net Potion journal delta == 0 after all roundtrips");
        fx.audit();
        P12WaveRouter.shutdownBatchEngine(fx.db);
      } finally {

        P12WaveRouter.shutdownBatchEngine(fx.db);
        ch.finishAndReleaseAll();
      }
      return fx.checks();
    }
  }

  private static int verifyBatchSellFailClosedWhenGameCharacterMissing() throws Exception {
    Path dir = Files.createTempDirectory("p12-no-game-char-");
    int checks = 0;
    try (Database db = new Database(dir.resolve("missing_char.db").toString(), SoloBalance.from(new Properties()))) {
      var stateDao = new P12WaveStateDao(db);
      try (Connection conn = db.open()) {
        stateDao.ensureSchema(conn);
      }
      Session offline = new Session("offline-missing-char", null, null);
      offline.account("MissingChar");
      offline.characterId(1);
      offline.playerSerial(501);
      byte[] validSell = buildBatchSell(ItemHash.of(VENDOR), new int[][] {{1, 0, 1}});
      Map<String, Object> overrides = new HashMap<>();
      P12InventoryTransformService.handle(
          stateDao,
          1,
          offline,
          "ShopSystem",
          new Packet(P12InventoryTransformService.OP_SHOP_SELL_ITEMS, validSell),
          overrides);
      if (!Integer.valueOf(1).equals(overrides.get("Result"))) {
        throw new AssertionError("missing game_character must return Result=1, got " + overrides.get("Result"));
      }
      checks++;
      if (overrides.containsKey(P12StockSaveBridge.STOCK_GOLD_SYNC_KEY)
          || overrides.containsKey(P12StockSaveBridge.STOCK_INVENTORY_SYNC_KEY)) {
        throw new AssertionError("missing game_character must not schedule gold/inventory sync");
      }
      checks++;
      List<Packet> dispatched = new ArrayList<>();
      P12WaveRouter.dispatch(
          db, offline, new Packet(P12InventoryTransformService.OP_SHOP_SELL_ITEMS, validSell), dispatched::add);
      if (dispatched.stream().anyMatch(p -> p.opcode() == 9317 || p.opcode() == 60812)) {
        throw new AssertionError("missing game_character must not emit 9317/60812 sync packets");
      }
      checks++;
      try (Connection conn = db.open()) {
        long fakeSells =
            UnifiedGameLedgerRepository.scalar(
                conn, "SELECT count(*) FROM p12_progression_state WHERE state_key='shop_batch_sells'");
        if (fakeSells != 0L) {
          throw new AssertionError("missing game_character must not increment shop_batch_sells, got " + fakeSells);
        }
        checks++;
      }
      P12WaveRouter.shutdownBatchEngine(db);
    } finally {
      Files.deleteIfExists(dir.resolve("missing_char.db"));
      Files.deleteIfExists(dir.resolve("missing_char.db-wal"));
      Files.deleteIfExists(dir.resolve("missing_char.db-shm"));
      Files.deleteIfExists(dir);
    }
    return checks;
  }

  private static void assertDirectHandleFailClosed(
      LedgerFixture fx, P12WaveStateDao stateDao, Session session, Packet packet) {
    Map<String, Object> overrides = new HashMap<>();
    P12InventoryTransformService.handle(stateDao, 1, session, "ShopSystem", packet, overrides);
    fx.check(Integer.valueOf(1).equals(overrides.get("Result")), "fail-closed 0xFA1F must set Result=1");
    fx.check(
        !overrides.containsKey(P12StockSaveBridge.STOCK_GOLD_SYNC_KEY),
        "fail-closed 0xFA1F must not mark gold sync");
    fx.check(
        !overrides.containsKey(P12StockSaveBridge.STOCK_INVENTORY_SYNC_KEY),
        "fail-closed 0xFA1F must not mark inventory sync");
  }

  private static void assertOfflineDispatchNoSyncFrames(LedgerFixture fx, Session offline, byte[] body) {
    List<Packet> frames = new ArrayList<>();
    P12WaveRouter.dispatch(
        fx.db, offline, new Packet(P12InventoryTransformService.OP_SHOP_SELL_ITEMS, body), frames::add);
    fx.check(
        frames.stream().noneMatch(p -> p.opcode() == 9317 || p.opcode() == 60812),
        "fail-closed offline 0xFA1F must not emit 9317/60812 sync packets");
  }


  private static Session onlineVillageSession(EmbeddedChannel ch, String sessionId) {
    Session online = new Session(sessionId, ch, Stage.GAME);
    online.account("LedgerAlice");
    online.accountId(101L);
    online.characterId(1);
    online.playerSerial(501);
    online.villageEntry(true);
    online.combatPlayerHp(100.0);
    online.questNpc(10, VENDOR);
    return online;
  }

  private static void prepareOnlineSchema(LedgerFixture fx) throws Exception {
    fx.db.applySchema();
    for (String col : List.of(
        "class_id", "level", "exp", "slot_index",
        "part_head", "part_upper", "part_lower", "part_hand", "part_foot", "part_face", "part_eye",
        "color_head", "color_upper", "color_lower", "color_hand", "color_foot", "color_face", "color_eye")) {
      fx.exec("ALTER TABLE game_character ADD COLUMN " + col + " INTEGER DEFAULT 0");
    }
    fx.exec("UPDATE game_character SET level=60, class_id=1 WHERE id=1");
    fx.exec("ALTER TABLE ItemInfo ADD COLUMN EquipInfo_MaxDurability REAL DEFAULT 100.0");
    fx.exec("ALTER TABLE ItemInfo ADD COLUMN src_file TEXT DEFAULT 'Item.xml'");
    fx.exec("ALTER TABLE ItemInfo ADD COLUMN EquipInfo_Status_key TEXT");
    fx.exec("ALTER TABLE ItemInfo ADD COLUMN EquipInfo_Status_value TEXT");
    fx.exec("CREATE TABLE IF NOT EXISTS item_detail(equip_id INTEGER PRIMARY KEY, attack_power REAL DEFAULT 0)");
    fx.exec("CREATE TABLE IF NOT EXISTS equipment_instance_status(instance_id INTEGER, kind TEXT, status_key TEXT, value REAL, source TEXT)");
  }

  private static void seedCanonicalShopCatalog(LedgerFixture fx) throws Exception {
    fx.exec("CREATE TABLE IF NOT EXISTS inventory_tab_map(tab_value INTEGER PRIMARY KEY, scope TEXT NOT NULL, code TEXT NOT NULL, name_cn TEXT, evidence TEXT)");
    fx.exec("""
        INSERT OR IGNORE INTO inventory_tab_map(tab_value, scope, code) VALUES
          (0, 'ROLE', 'EQUIPMENT_TAB'),
          (1, 'ROLE', 'CONSUME_TAB'),
          (6, 'PET', 'PET_TAB')
        """);
    fx.exec("CREATE TABLE IF NOT EXISTS ClassInfo(row_id INTEGER PRIMARY KEY, ClassType INTEGER, Id TEXT)");
    fx.exec("INSERT OR IGNORE INTO ClassInfo(row_id, ClassType, Id) VALUES (1, 1, 'WARRIOR'), (2, 2, 'ROGUE')");
    fx.exec("CREATE TABLE IF NOT EXISTS ShopInfo(row_id INTEGER PRIMARY KEY, Id TEXT, IsCanonical INTEGER)");
    fx.exec("INSERT OR IGNORE INTO ShopInfo(row_id, Id, IsCanonical) VALUES (10, 'CanonPetShop', 1), (20, 'EventNonCanonShop', 0)");
    fx.exec("CREATE TABLE IF NOT EXISTS FixedNpcInfo(row_id INTEGER PRIMARY KEY, Id TEXT, Shop_table TEXT, Shop_row_id INTEGER)");
    fx.exec("""
        INSERT OR IGNORE INTO FixedNpcInfo(row_id, Id, Shop_table, Shop_row_id) VALUES
          (1, 'Gilbert', 'ShopInfo', 10),
          (2, 'EventVendor', 'ShopInfo', 20)
        """);
  }

  private static void seedSellItemPetCatalog(LedgerFixture fx) throws Exception {
    fx.exec("""
        INSERT INTO ItemInfo(row_id, Id, InventoryTab, Grade, MaxStackCount, MaxPossessionLimit) VALUES
          (201, 'Pet_GuildCoin', 'PET_TAB', 'RARE', 1, 0),
          (202, 'Pet_Limited', 'PET_TAB', 'RARE', 1, 0),
          (203, 'Pet_Windowed', 'PET_TAB', 'RARE', 1, 0),
          (204, 'Pet_HighLevel', 'PET_TAB', 'RARE', 1, 0),
          (205, 'Pet_WrongClass', 'PET_TAB', 'RARE', 1, 0),
          (206, 'Pet_NonCanonical', 'PET_TAB', 'RARE', 1, 0),
          (207, 'Pet_ValidGold', 'PET_TAB', 'EPIC', 1, 0),
          (208, 'Pet_UniqueLimit1', 'PET_TAB', 'LEGEND', 1, 1)
        """);
    fx.exec("""
        CREATE TABLE SellItem(
          row_id INTEGER PRIMARY KEY,
          Shop_row_id INTEGER,
          RowKind TEXT,
          SellItemRef_row_id INTEGER,
          OutputItemId TEXT,
          Price_Gold TEXT,
          RegisterTime TEXT,
          UnRegisterTime TEXT,
          RequiredGuildLevelRange TEXT,
          RequiredKirenosLevel TEXT,
          RequiredLevelRange TEXT,
          RequiredTierAttackPowerRange TEXT,
          VisibleClassType TEXT,
          Price_FriendPoint TEXT,
          Price_GuildCoin TEXT,
          Price_ImprintingCoin TEXT,
          Price_WarPoint TEXT,
          Price_MemberSiegeCoin TEXT,
          Price_DestinyPoint TEXT,
          Price_MentorPoint TEXT,
          Price_MenteePoint TEXT,
          Price_Mileage TEXT
        )
        """);
    fx.exec("""
        INSERT INTO SellItem(
          row_id, Shop_row_id, RowKind, SellItemRef_row_id, OutputItemId, Price_Gold,
          RegisterTime, UnRegisterTime, RequiredGuildLevelRange, RequiredKirenosLevel,
          RequiredLevelRange, RequiredTierAttackPowerRange, VisibleClassType,
          Price_FriendPoint, Price_GuildCoin, Price_ImprintingCoin, Price_WarPoint,
          Price_MemberSiegeCoin, Price_DestinyPoint, Price_MentorPoint, Price_MenteePoint, Price_Mileage
        ) VALUES
          (1001, 10, 'GOODS', NULL, 'Pet_GuildCoin', '500', '', '', '', '0', '(1,70)', '', 'WARRIOR', '0', '10', '0', '0', '0', '0', '0', '0', '0'),
          (1002, 10, 'GOODS', NULL, 'Pet_Limited', '500', '', '', '', '0', '(1,70)', '', 'WARRIOR', '0', '0', '0', '0', '0', '0', '0', '0', '0'),
          (1003, 10, 'LIMIT', 1002, NULL, '0', '', '', '', '0', '', '', '', '0', '0', '0', '0', '0', '0', '0', '0', '0'),
          (1004, 10, 'GOODS', NULL, 'Pet_Windowed', '500', '2026-01-01 00:00:00', '', '', '0', '(1,70)', '', 'WARRIOR', '0', '0', '0', '0', '0', '0', '0', '0', '0'),
          (1005, 10, 'GOODS', NULL, 'Pet_HighLevel', '500', '', '', '', '0', '(70,80)', '', 'WARRIOR', '0', '0', '0', '0', '0', '0', '0', '0', '0'),
          (1006, 10, 'GOODS', NULL, 'Pet_WrongClass', '500', '', '', '', '0', '(1,70)', '', 'ROGUE|MAGE', '0', '0', '0', '0', '0', '0', '0', '0', '0'),
          (1007, 20, 'GOODS', NULL, 'Pet_NonCanonical', '500', '', '', '', '0', '(1,70)', '', 'WARRIOR', '0', '0', '0', '0', '0', '0', '0', '0', '0'),
          (1008, 10, 'GOODS', NULL, 'Pet_ValidGold', '800', '', '', '', '0', '(1,70)', '', 'WARRIOR|ROGUE', '0', '0', '0', '0', '0', '0', '0', '0', '0'),
          (1009, 10, 'GOODS', NULL, 'Pet_UniqueLimit1', '900', '', '', '', '0', '(1,70)', '', 'WARRIOR', '0', '0', '0', '0', '0', '0', '0', '0', '0')
        """);
  }

  private static void assertOnlineRawRejected(
      LedgerFixture fx,
      GameContext ctx,
      EmbeddedChannel ch,
      Session online,
      Packet packet) {
    drainPackets(ch);
    fx.check(P12WaveRouter.tryHandle(ctx, online, packet), "route handled");
    List<Packet> frames = drainPackets(ch);
    var route = P12BinaryWireCodec.route(packet.opcode());
    if (route.emitsReply()) {
      fx.check(frames.size() == 1,
          "rejected raw online shop request sends only reply packet (got=" + frames.size() + ")");
      Map<String, Object> decoded =
          P12BinaryWireCodec.decodeReply(route, frames.getFirst().body());
      fx.check(((Number) decoded.get("Result")).intValue() == 1, "rejected raw online shop returns Result=1");
    } else {
      fx.check(frames.isEmpty(),
          "rejected one-way raw online shop request emits no frames (got=" + frames.size() + ")");
    }
  }

  private static void assertOnlineRejected(
      LedgerFixture fx,
      GameContext ctx,
      EmbeddedChannel ch,
      Session online,
      int opcode,
      byte[] body) {
    drainPackets(ch);
    fx.check(
        P12WaveRouter.tryHandle(ctx, online, LedgerFixture.signed(opcode, body)), "route handled");
    List<Packet> frames = drainPackets(ch);
    var route = P12BinaryWireCodec.route(opcode);
    if (route.emitsReply()) {
      fx.check(frames.size() == 1,
          "rejected online shop request sends only reply packet (got=" + frames.size() + ")");
      Map<String, Object> decoded =
          P12BinaryWireCodec.decodeReply(route, frames.getFirst().body());
      fx.check(((Number) decoded.get("Result")).intValue() == 1, "rejected online shop returns Result=1");
    } else {
      fx.check(frames.isEmpty(),
          "rejected one-way online shop request emits no gold/inventory sync (got=" + frames.size() + ")");
    }
  }

  private static void assertSlotSync(
      LedgerFixture fx, Packet packet, long expectedTab, long expectedSlot, long expectedStack) {
    Map<String, Object> decoded = ActorInventoryNativeCodec.decode(60812, packet.body()).values();
    fx.check(((Number) decoded.get("TabIndex")).longValue() == expectedTab, "60812 TabIndex");
    fx.check(((Number) decoded.get("SlotIndex")).longValue() == expectedSlot, "60812 SlotIndex");
    @SuppressWarnings("unchecked")
    Map<String, Object> itemInfo = (Map<String, Object>) decoded.get("ItemInfo");
    if (expectedStack == 0L) {
      fx.check(((Number) itemInfo.get("ItemHash")).longValue() == 0L, "60812 empty slot has ItemHash=0");
    } else {
      fx.check(((Number) itemInfo.get("StackCount")).longValue() == expectedStack, "60812 remaining StackCount");
    }
  }

  private static byte[] buildBatchSell(int fixedNpcHash, int[][] entries) {
    var writer =
        new PacketWriter()
            .u32(Integer.toUnsignedLong(fixedNpcHash))
            .u16(OpcodeHash.hash16("Items"))
            .u16(P12BinaryWireCodec.ARRAY_TYPE_TAG)
            .u32(entries.length);
    int element = OpcodeHash.hash16("Apple::Protocol::ToServer::ShopSystem::SellItems::Item");
    for (int i = 0; i < entries.length; i++) {
      writer
          .u16(P12BinaryWireCodec.itemTag16(i))
          .u16(element)
          .u32(entries[i][0])
          .u32(entries[i][1])
          .u32(entries[i][2]);
    }
    return writer.toByteArray();
  }

  private static int verifyScenarioHCashShopEntitlementsAndWalletSync() throws Exception {
    try (var fx = new LedgerFixture()) {
      fx.db.applySchema();
      for (String col : List.of(
          "class_id", "level", "exp", "slot_index",
          "part_head", "part_upper", "part_lower", "part_hand", "part_foot", "part_face", "part_eye",
          "color_head", "color_upper", "color_lower", "color_hand", "color_foot", "color_face", "color_eye")) {
        fx.exec("ALTER TABLE game_character ADD COLUMN " + col + " INTEGER DEFAULT 0");
      }
      fx.exec("ALTER TABLE game_character ADD COLUMN created_at TEXT DEFAULT '2026-01-01 00:00:00'");
      fx.exec("UPDATE game_character SET level=60, class_id=1, slot_index=0 WHERE id=1");
      fx.exec("UPDATE game_character SET level=60, class_id=1, slot_index=0 WHERE id=2");
      fx.exec("ALTER TABLE account ADD COLUMN bound_cash_point INTEGER NOT NULL DEFAULT 0");
      fx.exec("""
          INSERT OR REPLACE INTO account(id, login, password_hash, cash_point, bound_cash_point) VALUES
            (101, 'LedgerAlice', 'test-hash', 1000, 200),
            (102, 'LedgerBob', 'test-hash', 1000, 0)
          """);
      fx.exec("""
          INSERT INTO game_character(id, name, account_id, gold, dia, class_id, level, slot_index)
          VALUES (11, 'LedgerAliceAlt', 101, 1000000, 0, 1, 60, 1)
          """);
      fx.exec("""
          CREATE TABLE IF NOT EXISTS direct_purchase_product(
            oid_product INTEGER PRIMARY KEY,
            product_id TEXT NOT NULL,
            price INTEGER NOT NULL,
            discount_price INTEGER NOT NULL DEFAULT 0,
            is_cash_usable INTEGER NOT NULL DEFAULT 1,
            is_gold_usable INTEGER NOT NULL DEFAULT 0,
            category TEXT NOT NULL DEFAULT 'DIRECT_PURCHASE',
            purchase_limit INTEGER NOT NULL DEFAULT 0,
            account_max_quantity INTEGER NOT NULL DEFAULT 0,
            purchase_interval INTEGER NOT NULL DEFAULT 0,
            limit_product_count INTEGER NOT NULL DEFAULT 0,
            enabled INTEGER NOT NULL DEFAULT 1
          )
          """);
      fx.exec("""
          INSERT INTO direct_purchase_product(
            oid_product, product_id, price, discount_price, is_cash_usable, is_gold_usable, category, purchase_limit
          ) VALUES
            (121003953, 'custom_package_cash', 100, 0, 1, 0, 'CUSTOM_PACKAGE', 1),
            (121003956, 'custom_package_gold', 2500, 0, 0, 1, 'CUSTOM_PACKAGE', 1),
            (122000932, 'custom_package_spoof', 150, 0, 1, 0, 'CUSTOM_PACKAGE', 1),
            (104100301, 'premium_player_slot', 50, 0, 1, 0, 'PLAYER_SLOT', 0)
          """);
      fx.exec("""
          CREATE TABLE IF NOT EXISTS direct_purchase_package(
            parent_oid_product INTEGER NOT NULL,
            ordinal INTEGER NOT NULL,
            oid_product INTEGER NOT NULL,
            product_id TEXT NOT NULL,
            product_name TEXT NOT NULL,
            grade TEXT NOT NULL,
            expire_product INTEGER NOT NULL,
            item_count INTEGER NOT NULL,
            PRIMARY KEY(parent_oid_product, ordinal)
          )
          """);
      fx.exec("""
          INSERT INTO direct_purchase_package(
            parent_oid_product, ordinal, oid_product, product_id, product_name, grade, expire_product, item_count
          ) VALUES
            (121003953, 0, 121003953, 'Potion', 'Potion', 'COMMON', 0, 1),
            (121003956, 0, 121003956, 'Potion', 'Potion', 'COMMON', 0, 1),
            (122000932, 0, 122000932, 'Potion', 'Potion', 'COMMON', 0, 1)
          """);
      fx.exec("""
          CREATE TABLE IF NOT EXISTS character_cash_storage(
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            character_id INTEGER NOT NULL,
            item_row_id INTEGER NOT NULL,
            item_id TEXT,
            product_id TEXT,
            status TEXT NOT NULL DEFAULT 'STORED',
            purchased_at TEXT DEFAULT CURRENT_TIMESTAMP,
            claimed_at TEXT,
            tab TEXT NOT NULL DEFAULT 'PURCHASE',
            slot_index INTEGER NOT NULL DEFAULT -1,
            stack_count INTEGER NOT NULL DEFAULT 1,
            purchase_log_id INTEGER
          )
          """);

      var chAlice = new EmbeddedChannel();
      var chAlt = new EmbeddedChannel();
      var chSpoof = new EmbeddedChannel();
      try (var ctx = openGameContext(fx.directory, fx.db)) {
        Session alice = new Session("cashshop-alice", chAlice, Stage.GAME);
        alice.account("LedgerAlice");
        ctx.sessions().claimAccountOwnership(alice);
        alice.accountId(101L);
        alice.characterId(1);
        alice.playerSerial(601);
        alice.villageEntry(true);

        Session aliceAlt = new Session("cashshop-alice-alt", chAlt, Stage.GAME);
        aliceAlt.account("LedgerAlice");
        aliceAlt.accountId(101L);
        aliceAlt.characterId(11);
        aliceAlt.playerSerial(602);
        aliceAlt.villageEntry(true);

        Session spoofBob = new Session("cashshop-spoof", chSpoof, Stage.GAME);
        spoofBob.account("LedgerBob");
        ctx.sessions().claimAccountOwnership(spoofBob);
        spoofBob.accountId(102L);
        spoofBob.characterId(1); // Owned by LedgerAlice (101), not LedgerBob (102)
        spoofBob.playerSerial(603);
        spoofBob.villageEntry(true);

        var customRoute = P12BinaryWireCodec.route(P12EconomyService.OP_CASHSHOP_BUY_CUSTOM);
        var slotRoute = P12BinaryWireCodec.route(P12EconomyService.OP_CASHSHOP_ADD_PLAYER_SLOT);
        var checkBuyableRoute = P12BinaryWireCodec.route(P12EconomyService.OP_CASHSHOP_CHECK_BUYABLE);

        // 1a. Custom package oid <= 0 must be rejected with PAYMENT_REQUIRED and no deduction or sync
        drainPackets(chAlice);
        fx.check(
            P12WaveRouter.tryHandle(
                ctx, alice, LedgerFixture.signed(P12EconomyService.OP_CASHSHOP_BUY_CUSTOM, ints(0))),
            "custom package oid=0 routed");
        List<Packet> zeroOidFrames = drainPackets(chAlice);
        fx.check(zeroOidFrames.size() == 1, "oid=0 custom package emits only reply frame");
        fx.check(
            "PAYMENT_REQUIRED".equals(P12BinaryWireCodec.decodeReply(customRoute, zeroOidFrames.getFirst().body()).get("Result")),
            "oid=0 custom package returns PAYMENT_REQUIRED");
        fx.check(fx.value("SELECT cash_point FROM account WHERE id=101") == 1000L, "oid=0 zero cash deduction");

        // 1b. Buy first distinct custom package (cash-priced 121003953) -> OK + 61256 cash sync
        drainPackets(chAlice);
        fx.check(
            P12WaveRouter.tryHandle(
                ctx, alice, LedgerFixture.signed(P12EconomyService.OP_CASHSHOP_BUY_CUSTOM, ints(121003953))),
            "custom package 121003953 routed");
        List<Packet> cashPkgFrames = drainPackets(chAlice);
        Packet cashPkgReply = cashPkgFrames.stream()
            .filter(p -> p.opcode() == customRoute.s2cOpcode())
            .findFirst()
            .orElseThrow(() -> new AssertionError("missing custom package reply frame"));
        Object cashPkgResult = P12BinaryWireCodec.decodeReply(customRoute, cashPkgReply.body()).get("Result");
        fx.check(
            "OK".equals(cashPkgResult),
            "first custom package returns OK, got=" + cashPkgResult);
        fx.check(fx.value("SELECT cash_point FROM account WHERE id=101") == 900L, "cash custom package deducts 100 cash");
        Packet cashSync = cashPkgFrames.stream()
            .filter(p -> p.opcode() == FeaturePackets.OP_CASH_INFO)
            .findFirst()
            .orElse(null);
        fx.check(cashSync != null, "cash-priced CashShop purchase must emit 61256 cashInfo frame");
        if (cashSync != null) {
          var reader = new PacketReader(cashSync.body());
          fx.check(reader.u32() == 0L, "61256 result == 0");
          fx.check(reader.u32() == 200L, "61256 boundCashPoint == 200");
          fx.check(reader.u32() == 900L, "61256 cashPoint == 900");
        }

        // 1c. Re-buying the same custom package oid is rejected
        drainPackets(chAlice);
        fx.check(
            P12WaveRouter.tryHandle(
                ctx, alice, LedgerFixture.signed(P12EconomyService.OP_CASHSHOP_BUY_CUSTOM, ints(121003953))),
            "duplicate custom package routed");
        List<Packet> dupPkgFrames = drainPackets(chAlice);
        fx.check(dupPkgFrames.size() == 1, "duplicate custom package emits only reply frame");
        fx.check(
            "PAYMENT_REQUIRED".equals(P12BinaryWireCodec.decodeReply(customRoute, dupPkgFrames.getFirst().body()).get("Result")),
            "duplicate custom package rejected");
        fx.check(fx.value("SELECT cash_point FROM account WHERE id=101") == 900L, "duplicate custom package zero deduction");

        // 1d. Buying a second distinct custom package (gold-priced 121003956) succeeds + emits 9317 gold sync
        drainPackets(chAlice);
        fx.check(
            P12WaveRouter.tryHandle(
                ctx, alice, LedgerFixture.signed(P12EconomyService.OP_CASHSHOP_BUY_CUSTOM, ints(121003956))),
            "second custom package 121003956 routed");
        List<Packet> goldPkgFrames = drainPackets(chAlice);
        Packet goldPkgReply = goldPkgFrames.stream()
            .filter(p -> p.opcode() == customRoute.s2cOpcode())
            .findFirst()
            .orElseThrow(() -> new AssertionError("missing gold custom package reply frame"));
        fx.check(
            "OK".equals(P12BinaryWireCodec.decodeReply(customRoute, goldPkgReply.body()).get("Result")),
            "second distinct custom package returns OK");
        fx.check(fx.value("SELECT gold FROM game_character WHERE id=1") == 997_500L, "gold custom package deducts 2500 gold");
        fx.check(
            goldPkgFrames.stream().anyMatch(p -> p.opcode() == 9317),
            "gold-priced CashShop purchase must emit 9317 gold sync frame");
        fx.check(
            goldPkgFrames.stream().noneMatch(p -> p.opcode() == FeaturePackets.OP_CASH_INFO),
            "gold-priced CashShop purchase must not emit 61256 cash sync frame");
        fx.check(
            fx.value("SELECT count(*) FROM p12_cashshop_entitlement WHERE character_id=1 AND product_key='custom_package:121003953'") == 1L,
            "first custom package stored under custom_package:121003953");
        fx.check(
            fx.value("SELECT count(*) FROM p12_cashshop_entitlement WHERE character_id=1 AND product_key='custom_package:121003956'") == 1L,
            "second custom package stored under custom_package:121003956");

        // 2. Account-level player slot cap (8 extra slots shared across characters 1 and 11)
        for (int i = 0; i < 5; i++) {
          drainPackets(chAlice);
          fx.check(
              P12WaveRouter.tryHandle(
                  ctx, alice, LedgerFixture.signed(P12EconomyService.OP_CASHSHOP_ADD_PLAYER_SLOT, new byte[0])),
              "alice player slot purchase " + i);
          List<Packet> frames = drainPackets(chAlice);
          Packet slotReply = frames.stream()
              .filter(p -> p.opcode() == slotRoute.s2cOpcode())
              .findFirst()
              .orElseThrow(() -> new AssertionError("missing player slot reply frame"));
          fx.check(
              ((Number) P12BinaryWireCodec.decodeReply(slotRoute, slotReply.body()).get("PremiumPlayerSlot")).longValue() == i + 1L,
              "alice player slot quantity increments");
          fx.check(frames.stream().anyMatch(p -> p.opcode() == FeaturePackets.OP_CASH_INFO),
              "player slot purchase emits 61256 cash sync");
        }
        ctx.sessions().claimAccountOwnership(aliceAlt);
        for (int i = 0; i < 3; i++) {
          drainPackets(chAlt);
          fx.check(
              P12WaveRouter.tryHandle(
                  ctx, aliceAlt, LedgerFixture.signed(P12EconomyService.OP_CASHSHOP_ADD_PLAYER_SLOT, new byte[0])),
              "aliceAlt player slot purchase " + i);
          List<Packet> frames = drainPackets(chAlt);
          Packet slotReply = frames.stream()
              .filter(p -> p.opcode() == slotRoute.s2cOpcode())
              .findFirst()
              .orElseThrow(() -> new AssertionError("missing alt player slot reply frame"));
          fx.check(
              ((Number) P12BinaryWireCodec.decodeReply(slotRoute, slotReply.body()).get("PremiumPlayerSlot")).longValue() == i + 1L,
              "aliceAlt player slot quantity increments");
        }
        fx.check(fx.value("SELECT cash_point FROM account WHERE id=101") == 500L, "8 player slots deduct 400 cash");

        // 9th player slot purchase across same account must be rejected with zero deduction
        drainPackets(chAlt);
        fx.check(
            P12WaveRouter.tryHandle(
                ctx, aliceAlt, LedgerFixture.signed(P12EconomyService.OP_CASHSHOP_ADD_PLAYER_SLOT, new byte[0])),
            "9th player slot attempt routed");
        List<Packet> ninthFrames = drainPackets(chAlt);
        fx.check(ninthFrames.size() == 1, "rejected 9th player slot emits only reply frame");
        fx.check(
            ((Number) P12BinaryWireCodec.decodeReply(slotRoute, ninthFrames.getFirst().body()).get("Result")).intValue() == 1,
            "9th player slot across account rejected with Result=1");
        fx.check(fx.value("SELECT cash_point FROM account WHERE id=101") == 500L, "9th player slot zero deduction");

        // 0x0353 checkBuyableStatus must reflect account-level exhaustion
        ctx.sessions().claimAccountOwnership(alice);
        drainPackets(chAlice);
        fx.check(
            P12WaveRouter.tryHandle(
                ctx,
                alice,
                LedgerFixture.signed(
                    P12EconomyService.OP_CASHSHOP_CHECK_BUYABLE,
                    ints(104100301, P12EconomyService.OP_CASHSHOP_ADD_PLAYER_SLOT))),
            "checkBuyableStatus routed");
        List<Packet> buyableFrames = drainPackets(chAlice);
        fx.check(
            ((Number) P12BinaryWireCodec.decodeReply(checkBuyableRoute, buyableFrames.getFirst().body()).get("Result")).intValue() == 1,
            "checkBuyableStatus reports player slot unbuyable at account cap");

        // CharacterDao must consume purchased extra slots and allow creating a 9th character (slot index 8)
        CharacterDao charDao = ctx.characters();
        fx.check(charDao.maxCharacterSlots("LedgerAlice") == 16, "expanded account maxCharacterSlots == 16");
        fx.check(charDao.maxCharacterSlots("LedgerBob") == 8, "unexpanded account maxCharacterSlots == 8");
        for (int slot = 2; slot < 8; slot++) {
          fx.check(charDao.create(101L, slot, "AliceSlot" + slot, 1) != null, "seed slot " + slot);
        }
        fx.check(charDao.nextFreeSlot("LedgerAlice") == 8, "nextFreeSlot returns slot 8 after slots 0..7 full");
        var ninthChar = charDao.create(101L, 8, "AliceSlot8", 1);
        fx.check(ninthChar != null && ninthChar.slot() == 8, "9th character created at slot index 8");

        // 3. Cross-account session spoofing must be rejected with zero deduction
        drainPackets(chSpoof);
        fx.check(
            P12WaveRouter.tryHandle(
                ctx, spoofBob, LedgerFixture.signed(P12EconomyService.OP_CASHSHOP_BUY_CUSTOM, ints(122000932))),
            "cross-account custom package spoof routed");
        List<Packet> spoofFrames = drainPackets(chSpoof);
        fx.check(spoofFrames.size() == 1, "spoofed custom package emits only reply frame");
        fx.check(
            "PAYMENT_REQUIRED".equals(P12BinaryWireCodec.decodeReply(customRoute, spoofFrames.getFirst().body()).get("Result")),
            "cross-account spoof returns PAYMENT_REQUIRED");
        fx.check(fx.value("SELECT cash_point FROM account WHERE id=101") == 500L, "spoof zero deduction on victim account");
        fx.check(fx.value("SELECT cash_point FROM account WHERE id=102") == 1000L, "spoof zero deduction on attacker account");
        fx.check(fx.value("SELECT gold FROM game_character WHERE id=1") == 997_500L, "spoof zero gold deduction");

        P12WaveRouter.shutdownBatchEngine(fx.db);
      } finally {
        P12WaveRouter.shutdownBatchEngine(fx.db);
        chAlice.finishAndReleaseAll();
        chAlt.finishAndReleaseAll();
        chSpoof.finishAndReleaseAll();
      }
      return fx.checks();
    }
  }

  private static int verifyScenarioIReplayGuardForAdoptBatchSellAndRebuy() throws Exception {
    try (var fx = new LedgerFixture()) {
      fx.db.applySchema();
      for (String col : List.of(
          "class_id", "level", "exp", "slot_index",
          "part_head", "part_upper", "part_lower", "part_hand", "part_foot", "part_face", "part_eye",
          "color_head", "color_upper", "color_lower", "color_hand", "color_foot", "color_face", "color_eye")) {
        fx.exec("ALTER TABLE game_character ADD COLUMN " + col + " INTEGER DEFAULT 0");
      }
      fx.exec("ALTER TABLE game_character ADD COLUMN created_at TEXT DEFAULT '2026-01-01 00:00:00'");
      fx.exec("INSERT OR REPLACE INTO account(id, login, password_hash) VALUES (101, 'LedgerAlice', 'test-hash')");
      fx.exec("UPDATE game_character SET level=60, class_id=1 WHERE id=1");
      fx.exec("ALTER TABLE character_inventory ADD COLUMN created_at TEXT DEFAULT '2026-01-01'");
      fx.exec("ALTER TABLE ItemInfo ADD COLUMN PriceCategory TEXT DEFAULT ''");
      fx.exec("ALTER TABLE ItemInfo ADD COLUMN EquipInfo_MaxDurability REAL DEFAULT 100.0");
      fx.exec("ALTER TABLE ItemInfo ADD COLUMN src_file TEXT DEFAULT 'Item.xml'");
      fx.exec("ALTER TABLE ItemInfo ADD COLUMN EquipInfo_Status_key TEXT");
      fx.exec("ALTER TABLE ItemInfo ADD COLUMN EquipInfo_Status_value TEXT");
      fx.exec("CREATE TABLE IF NOT EXISTS item_detail(equip_id INTEGER PRIMARY KEY, attack_power REAL DEFAULT 0)");
      fx.exec("CREATE TABLE IF NOT EXISTS equipment_instance_status(instance_id INTEGER, kind TEXT, status_key TEXT, value REAL, source TEXT)");
      fx.exec("CREATE TABLE IF NOT EXISTS character_inventory_expansion(character_id INTEGER PRIMARY KEY, paid_expand_level INTEGER NOT NULL DEFAULT 0)");
      fx.exec("CREATE TABLE IF NOT EXISTS InventoryExtendLevelInfo(ExpandLevel INTEGER, SlotSize INTEGER, CashInventoryNumber INTEGER, src_file TEXT)");
      fx.exec("INSERT INTO InventoryExtendLevelInfo(ExpandLevel,SlotSize,CashInventoryNumber,src_file) VALUES (1,32,0,'GeneralInfo_CN.xml')");
      try (var tx = new WriteTxn(fx.observer)) {
        LedgerSchema.install(fx.observer);
        tx.commit();
      }
      seedCanonicalShopCatalog(fx);
      seedSellItemPetCatalog(fx);
      fx.exec("""
          INSERT INTO ItemInfo(row_id, Id, InventoryTab, Grade, MaxStackCount, MaxPossessionLimit)
          VALUES (47, 'P12_Pet_47', 'PET_TAB', 'RARE', 1, 0)
          """);
      fx.exec("""
          INSERT INTO SellItem(
            row_id, Shop_row_id, RowKind, SellItemRef_row_id, OutputItemId, Price_Gold,
            RegisterTime, UnRegisterTime, RequiredGuildLevelRange, RequiredKirenosLevel,
            RequiredLevelRange, RequiredTierAttackPowerRange, VisibleClassType,
            Price_FriendPoint, Price_GuildCoin, Price_ImprintingCoin, Price_WarPoint,
            Price_MemberSiegeCoin, Price_DestinyPoint, Price_MentorPoint, Price_MenteePoint, Price_Mileage
          ) VALUES
            (1010, 10, 'GOODS', NULL, 'P12_Pet_47', '500', '', '', '', '0', '(1,70)', '', 'WARRIOR', '0', '0', '0', '0', '0', '0', '0', '0', '0')
          """);
      fx.exec("UPDATE ItemInfo SET SellPrice=250, CanSellTotheShop='true' WHERE row_id=2");
      fx.insert(1, 1, 0, 5101L, 2, 10);
      int vendorHash = ItemHash.of(VENDOR);
      byte[] sellOne = buildBatchSell(vendorHash, new int[][] {{1, 0, 1}});
      byte[] adopt47 = ints(47);
      byte[] rebuy0 = new PacketWriter().u32(0).u32(0).toByteArray();

      var ch = new EmbeddedChannel();
      String prevTtl = System.getProperty(EconomyWriteReplayGuard.TTL_PROPERTY);
      try (var ctx = openGameContext(fx.directory, fx.db)) {
        System.setProperty(EconomyWriteReplayGuard.TTL_PROPERTY, "80");
        Session online = new Session("online-replay-i", ch, Stage.GAME);
        online.account("LedgerAlice");
        ctx.sessions().claimAccountOwnership(online);
        online.accountId(101L);
        online.selectCharacter(ctx.characters().findById(1));
        online.characterId(1);
        online.playerSerial(501);
        online.villageEntry(true);
        online.combatPlayerHp(100.0);
        online.questNpc(10, VENDOR);

        // 1. 0xFA1F seq=1 -> 0xAFE6 seq=2 -> 重放 0xFA1F seq=1 必须被滑动窗口拦截
        Packet sellSeq1 = LedgerFixture.signed(P12InventoryTransformService.OP_SHOP_SELL_ITEMS, sellOne, 1);
        Packet adoptSeq2 = LedgerFixture.signed(P12InventoryTransformService.OP_SHOP_ADOPT_PET, adopt47, 2);
        fx.check(P12WaveRouter.tryHandle(ctx, online, sellSeq1), "0xFA1F seq=1 handled");
        drainPackets(ch);
        fx.check(P12WaveRouter.tryHandle(ctx, online, adoptSeq2), "0xAFE6 seq=2 handled");
        drainPackets(ch);
        long goldAfterSeq2 = fx.value("SELECT gold FROM game_character WHERE id=1");
        long journalAfterSeq2 = fx.value(JOURNAL);

        fx.check(P12WaveRouter.tryHandle(ctx, online, sellSeq1), "replayed 0xFA1F seq=1 handled");
        List<Packet> replaySellFrames = drainPackets(ch);
        fx.check(replaySellFrames.stream().noneMatch(p -> p.opcode() == 9317),
            "alternating replay 0xFA1F seq 1->2->1 must not emit gold sync");
        fx.check(fx.value("SELECT gold FROM game_character WHERE id=1") == goldAfterSeq2,
            "alternating replay 0xFA1F must not change gold");
        fx.check(fx.value(JOURNAL) == journalAfterSeq2,
            "alternating replay 0xFA1F must not write ledger");

        // 2. 0xBF00 回购：seq=3 成功，同会话重放 seq=2 必须拦截；255 -> 0 -> 1 放行
        org.jfzr.game.TownShopSync.sell(fx.db, 1L, VENDOR, 1, 0, 1);
        RebuyWire.publish(ctx, online, VENDOR);
        drainPackets(ch);
        Packet rebuySeq3 = LedgerFixture.signed(0xBF00, rebuy0, 3);
        fx.check(EconomyPacketRouter.tryHandle(ctx, online, rebuySeq3), "0xBF00 seq=3 handled");
        List<Packet> rebuyFrames = drainPackets(ch);
        fx.check(rebuyFrames.stream().anyMatch(p -> p.opcode() == 0xBF00 && Arrays.equals(p.body(), new byte[8])),
            "valid 0xBF00 seq=3 must succeed");

        // 再次卖出一件生成新回购票据，但重放旧 seq=2 必须拦截
        org.jfzr.game.TownShopSync.sell(fx.db, 1L, VENDOR, 1, 0, 1);
        RebuyWire.publish(ctx, online, VENDOR);
        drainPackets(ch);
        long goldBeforeRebuyReplay = fx.value("SELECT gold FROM game_character WHERE id=1");
        long journalBeforeRebuyReplay = fx.value(JOURNAL);
        fx.check(
            EconomyPacketRouter.tryHandle(ctx, online, LedgerFixture.signed(0xBF00, rebuy0, 2)),
            "replayed 0xBF00 seq=2 handled");
        List<Packet> rebuyRejectFrames = drainPackets(ch);
        fx.check(rebuyRejectFrames.stream().anyMatch(p -> p.opcode() == 3695),
            "replayed 0xBF00 seq=2 must emit 3695 rejection");
        fx.check(fx.value("SELECT gold FROM game_character WHERE id=1") == goldBeforeRebuyReplay
            && fx.value(JOURNAL) == journalBeforeRebuyReplay,
            "replayed 0xBF00 must not mutate gold or ledger");

        // 3. 255 -> 0 -> 1 跨边界递进放行
        EconomyWriteReplayGuard.resetSession(online);
        for (int wrapSeq : new int[] {255, 0, 1}) {
          fx.check(
              P12WaveRouter.tryHandle(
                  ctx, online, LedgerFixture.signed(P12InventoryTransformService.OP_SHOP_ADOPT_PET, adopt47, wrapSeq)),
              "wraparound 0xAFE6 seq=" + wrapSeq + " handled");
          List<Packet> wrapFrames = drainPackets(ch);
          fx.check(wrapFrames.stream().anyMatch(p -> p.opcode() == 9317),
              "wraparound 0xAFE6 seq=" + wrapSeq + " must succeed");
        }

        // 4. 断线重连新建 Session，在短窗 TTL 内重放 0xAFE6 seq=42 拦截，新 seq=43 与超 TTL 后 seq=42 放行
        var ch2 = new EmbeddedChannel();
        var ch3 = new EmbeddedChannel();
        try {
          Packet adoptSeq42 = LedgerFixture.signed(P12InventoryTransformService.OP_SHOP_ADOPT_PET, adopt47, 42);
          fx.check(P12WaveRouter.tryHandle(ctx, online, adoptSeq42), "fresh 0xAFE6 seq=42 handled");
          fx.check(drainPackets(ch).stream().anyMatch(p -> p.opcode() == 9317), "fresh 0xAFE6 seq=42 succeeds");
          long goldAfter42 = fx.value("SELECT gold FROM game_character WHERE id=1");
          long journalAfter42 = fx.value(JOURNAL);

          Session reconnected = new Session("online-replay-i-2", ch2, Stage.GAME);
          reconnected.account("LedgerAlice");
          ctx.sessions().claimAccountOwnership(reconnected);
          reconnected.accountId(101L);
          reconnected.characterId(1);
          reconnected.playerSerial(501);
          reconnected.villageEntry(true);
          reconnected.combatPlayerHp(100.0);
          reconnected.questNpc(10, VENDOR);

          fx.check(P12WaveRouter.tryHandle(ctx, reconnected, adoptSeq42), "reconnect replay 0xAFE6 seq=42 handled");
          fx.check(drainPackets(ch2).stream().noneMatch(p -> p.opcode() == 9317),
              "reconnect short-window replay 0xAFE6 seq=42 must be rejected");
          fx.check(fx.value("SELECT gold FROM game_character WHERE id=1") == goldAfter42
              && fx.value(JOURNAL) == journalAfter42,
              "reconnect replay 0xAFE6 must not mutate gold or ledger");

          // 新 seq=43 成功
          fx.check(
              P12WaveRouter.tryHandle(
                  ctx, reconnected, LedgerFixture.signed(P12InventoryTransformService.OP_SHOP_ADOPT_PET, adopt47, 43)),
              "reconnect new seq=43 handled");
          fx.check(drainPackets(ch2).stream().anyMatch(p -> p.opcode() == 9317),
              "reconnect new seq=43 must succeed");

          // 等待超过短窗 TTL 后新建 Session 重放 seq=42 放行
          Thread.sleep(110L);
          Session reconnected3 = new Session("online-replay-i-3", ch3, Stage.GAME);
          reconnected3.account("LedgerAlice");
          ctx.sessions().claimAccountOwnership(reconnected3);
          reconnected3.accountId(101L);
          reconnected3.characterId(1);
          reconnected3.playerSerial(501);
          reconnected3.villageEntry(true);
          reconnected3.combatPlayerHp(100.0);
          reconnected3.questNpc(10, VENDOR);
          fx.check(P12WaveRouter.tryHandle(ctx, reconnected3, adoptSeq42), "post-TTL 0xAFE6 seq=42 handled");
          fx.check(drainPackets(ch3).stream().anyMatch(p -> p.opcode() == 9317),
              "post-TTL 0xAFE6 seq=42 must succeed");
        } finally {
          ch2.finishAndReleaseAll();
          ch3.finishAndReleaseAll();
        }

        fx.audit();
        P12WaveRouter.shutdownBatchEngine(fx.db);
      } finally {
        if (prevTtl == null) {
          System.clearProperty(EconomyWriteReplayGuard.TTL_PROPERTY);
        } else {
          System.setProperty(EconomyWriteReplayGuard.TTL_PROPERTY, prevTtl);
        }
        P12WaveRouter.shutdownBatchEngine(fx.db);
        ch.finishAndReleaseAll();
      }
      return fx.checks();
    }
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
      if (prevDb == null) {
        System.clearProperty("jfzr.db.path");
      } else {
        System.setProperty("jfzr.db.path", prevDb);
      }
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
