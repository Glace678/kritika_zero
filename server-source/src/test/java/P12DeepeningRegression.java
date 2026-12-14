import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.jfzr.admin.SqliteWriteBatchEngine;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12ContentCatalogDao;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.P12EconomyService;
import org.jfzr.feature.P12InventoryTransformService;
import org.jfzr.feature.P12ProgressionMiscService;
import org.jfzr.feature.P12SocialService;
import org.jfzr.feature.P12StockSaveBridge;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.protocol.EncryptedStatusNativeCodec;
import org.jfzr.protocol.NativeItemCodec;
import org.jfzr.protocol.NativeWireCodec;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.P12ConditionalS2cCodec;
import org.jfzr.protocol.P12ItemWireHelper;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;

/**
 * Exhaustive regression for Phase 12 deepening:
 * 1) All 18 binary-verified conditional/polymorphic S2C codecs (including 5-bitmask Apple::Item
 *    and NativeItemCodec byte-for-byte parity);
 * 2) Feature-flagged stock save integration (game_character + character_inventory) with ACID
 *    rollback on insufficient funds / unowned items / full bags / arbitrage exploits, 1-to-1 UID
 *    conservation, cross-player CashExchange settlement, and 100% legacy rollback when disabled;
 * 3) Bounds-checked container decoding and concurrent atomic progression invariants.
 */
public final class P12DeepeningRegression {
  private static int assertions;

  private P12DeepeningRegression() {}

  private static synchronized void check(boolean condition, String label) {
    assertions++;
    if (!condition) {
      throw new AssertionError("P12 deepening check failed: " + label);
    }
  }

  private static void expectThrows(Runnable action, String label) {
    boolean threw = false;
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      threw = true;
    }
    check(threw, label);
  }

  private static Session makeSession(int characterId, int serial, String accountName) {
    Session clientSession = new Session("p12-deep-" + characterId, null, null);
    clientSession.characterId(characterId);
    clientSession.playerSerial(serial);
    clientSession.account(accountName);
    return clientSession;
  }

  private static void verifyAll18ConditionalS2cCodecs() {
    check(
        P12ConditionalS2cCodec.SUPPORTED_OPCODES.size() == 18,
        "exactly 18 conditional S2C opcodes");
    for (int opcode : P12ConditionalS2cCodec.SUPPORTED_OPCODES) {
      check(
          P12BinaryWireCodec.supportsAnyS2c(opcode),
          "supportsAnyS2c includes 0x" + Integer.toHexString(opcode));
    }
    verifyActionSyncPolymorphic5();
    verifyAppleItemBitmasksAndNativeParity();
    verifyAll11ItemBearingS2c();
    verifyStageComplexS2cAndBounds();
  }

  private static void verifyActionSyncPolymorphic5() {
    P12ConditionalS2cCodec.ActionSyncData noParams =
        new P12ConditionalS2cCodec.ActionSyncData(
            101, 202, 0x12345678, false, Map.of(),
            1.5F, 2.5F, 3.5F, (short) 10, (short) -20, (short) 30, (short) -40, 99.25F,
            777, 201, 0.75F, true, 5001, (short) 12, false);
    P12ConditionalS2cCodec.ActionSyncData withParams =
        new P12ConditionalS2cCodec.ActionSyncData(
            101, 202, 0x12345678, true, Map.of("Target", "Boss01", "Combo", "3"),
            4.5F, 5.5F, 6.5F, (short) 11, (short) 22, (short) 33, (short) 44, 120.5F,
            888, 200, 1.25F, false, 6002, (short) 15, true);
    int[] actionOps = {
      P12ConditionalS2cCodec.OP_PASSIVE_ACTION_SYNC,
      P12ConditionalS2cCodec.OP_VILLAGE_ACTION_SYNC,
      P12ConditionalS2cCodec.OP_INTERNAL_VILLAGE_ACTION_SYNC,
      P12ConditionalS2cCodec.OP_ACTION_SYNC,
      P12ConditionalS2cCodec.OP_SKILL_ACTION_SYNC
    };
    for (int op : actionOps) {
      Packet pkt0 = P12ConditionalS2cCodec.encodeActionSync(op, noParams);
      P12ConditionalS2cCodec.ActionSyncData dec0 =
          P12ConditionalS2cCodec.decodeActionSync(op, pkt0.body());
      check(dec0.serial() == 101 && !dec0.existParams(), "ActionSync noParams op=" + op);
      Packet pkt1 = P12ConditionalS2cCodec.encodeActionSync(op, withParams);
      P12ConditionalS2cCodec.ActionSyncData dec1 =
          P12ConditionalS2cCodec.decodeActionSync(op, pkt1.body());
      check(
          dec1.existParams() && "Boss01".equals(dec1.params().get("Target")),
          "ActionSync params op=" + op);
      check(pkt1.bodyLength() > pkt0.bodyLength(), "Params branch expands wire size op=" + op);
    }
    Packet skillPkt =
        P12ConditionalS2cCodec.encodeActionSync(
            P12ConditionalS2cCodec.OP_SKILL_ACTION_SYNC, withParams);
    P12ConditionalS2cCodec.ActionSyncData skillDec =
        P12ConditionalS2cCodec.decodeActionSync(
            P12ConditionalS2cCodec.OP_SKILL_ACTION_SYNC, skillPkt.body());
    check(
        skillDec.skillId() == 6002
            && skillDec.skillLevel() == 15
            && !skillDec.skipValidation()
            && skillDec.skipValidationRepeat(),
        "0x3EEC SkillActionSyncPacket duplicate SkipValidation preserved");
  }

  private static void verifyAppleItemBitmasksAndNativeParity() {
    Map<String, Object> nativeMap =
        NativeItemCodec.basic(
            0x11223344, 900001L, 3, "RARE", 95.0F, 100.0F, Map.of("ATK", 42.5F), 1000L, 2000L);
    byte[] nativeBytes = NativeItemCodec.encode(nativeMap);
    P12ItemWireHelper.ItemData parityItem =
        new P12ItemWireHelper.ItemData(
            0x11223344, 900001L, 3, "RARE", 95.0F, Map.of("ATK", 42.5F), Map.of(),
            List.of(), Map.of(), List.of(), List.of(), 0, List.of(), List.of(), Map.of(),
            null, null, false, false, false, true, 0, false, 1000L, "", "UNDEFINED", 2000L,
            null, null, false, "", "", Map.of(), 100.0F, false, "NONE", null);
    PacketWriter pw = new PacketWriter();
    P12ItemWireHelper.writeItemBody(pw, parityItem);
    byte[] p12Bytes = pw.toByteArray();
    check(
        Arrays.equals(nativeBytes, p12Bytes),
        "P12ItemWireHelper flags=0 byte-for-byte identical to NativeItemCodec");
    NativeWireCodec.Decoded nativeDec = NativeItemCodec.decode(p12Bytes);
    check(
        ((Number) nativeDec.values().get("Serial")).longValue() == 900001L,
        "NativeItemCodec decodes P12 item");

    P12ItemWireHelper.ItemData full5BitItem = buildFull5BitItem();
    check(
        full5BitItem.computedFlags() == P12ItemWireHelper.PROVEN_ITEM_FLAGS,
        "all 5 optional flags active (0x2F)");
    PacketWriter fullWriter = new PacketWriter();
    P12ItemWireHelper.writeTaggedItem(fullWriter, "TargetItem", full5BitItem);
    P12ItemWireHelper.ItemData fullDec =
        P12ItemWireHelper.readTaggedItem(new PacketReader(fullWriter.toByteArray()), "TargetItem");
    check(
        fullDec.tierEnchantInfo() != null && "Tier_S".equals(fullDec.tierEnchantInfo().id()),
        "TierEnchantInfo round-trip");
    check(
        fullDec.talismanInfo() != null && fullDec.talismanInfo().level() == 7,
        "TalismanInfo round-trip");
    check(
        fullDec.extendInfo() != null && fullDec.extendInfo().unbindCount() == 2,
        "ExtendInfo round-trip");
    check(
        fullDec.periodOption() != null && fullDec.periodOption().status().size() == 1,
        "PeriodOption round-trip");
    check(
        fullDec.starEngraveInfo() != null && fullDec.starEngraveInfo().pieces().get(1).active(),
        "StarEngraveInfo round-trip");

    byte[] badFlagBytes =
        new PacketWriter().u16(P12ItemWireHelper.TYPE_ITEM).u16(0x0010).u32(1).toByteArray();
    expectThrows(
        () -> P12ItemWireHelper.readItemBody(new PacketReader(badFlagBytes)),
        "Unproven Apple::Item flag bit 0x0010 rejected");
  }

  private static P12ItemWireHelper.ItemData buildFull5BitItem() {
    P12ItemWireHelper.IncreaseStatus inc =
        new P12ItemWireHelper.IncreaseStatus("STR", "ADD", 15.0F, 0.1F);
    P12ItemWireHelper.EventOption opt =
        new P12ItemWireHelper.EventOption(
            10, "Skill_A", 2, Map.of("P1", 1.5F), "ITEM", 5, true, "EFF", 2.0F);
    P12ItemWireHelper.EnchantData tier =
        new P12ItemWireHelper.EnchantData("Tier_S", List.of(inc), List.of(opt));
    P12ItemWireHelper.TalismanData talisman =
        new P12ItemWireHelper.TalismanData(7, Map.of("CRIT", 12), Map.of("DMG", 3.5F));
    P12ItemWireHelper.ExtendData extend = P12ItemWireHelper.ExtendData.minimal(1, 2, 4);
    P12ItemWireHelper.PeriodOptionInfo period =
        new P12ItemWireHelper.PeriodOptionInfo(Map.of("HP", 500.0F), List.of(opt));
    P12ItemWireHelper.StarEngraveData star =
        new P12ItemWireHelper.StarEngraveData(
            5, Map.of(1, new P12ItemWireHelper.PieceInfo(true, 3)));
    P12ItemWireHelper.EssenceData essence =
        new P12ItemWireHelper.EssenceData("Ess_1", 5, List.of(opt));
    return new P12ItemWireHelper.ItemData(
        0x55667788, 777777L, 1, "LEGEND", 88.0F, Map.of("ATK", 99.0F), Map.of("ENH", 1.25F),
        List.of(inc), Map.of("CAT", "WEAPON"), List.of(opt), List.of(), 12, List.of(inc),
        List.of(essence), Map.of(0, tier), tier, talisman, false, true, false, true, 5000, true,
        9999L, "Heroic", "EQUIP", 8888L, extend, period, true, "Ruby", "Sapphire",
        Map.of(0, 0xFF00AA), 100.0F, false, "CHAMP", star);
  }

  private static void verifyAll11ItemBearingS2c() {
    P12ItemWireHelper.ItemData fullItem = buildFull5BitItem();
    P12ItemWireHelper.ItemData emptyItem = P12ItemWireHelper.ItemData.empty();
    verifyDropAndBankItemS2c(fullItem);
    verifySevenItemResultS2c(fullItem, emptyItem);
    verifyRollDiceAndCombineS2c(fullItem, emptyItem);
  }

  private static void verifyDropAndBankItemS2c(P12ItemWireHelper.ItemData fullItem) {
    P12ConditionalS2cCodec.ActorData actor =
        P12ConditionalS2cCodec.ActorData.minimal(3001, "DropActor", 4);
    Packet dropEmpty =
        P12ConditionalS2cCodec.encodeDropItem(
            new P12ConditionalS2cCodec.DropItemData(actor, false, 0, null, 0));
    check(
        !P12ConditionalS2cCodec.decodeDropItem(dropEmpty.body()).itemExists(),
        "0x927A DropItem ItemExists=false");
    Packet dropFull =
        P12ConditionalS2cCodec.encodeDropItem(
            new P12ConditionalS2cCodec.DropItemData(actor, true, 42, fullItem, 2));
    P12ConditionalS2cCodec.DropItemData dropFullDec =
        P12ConditionalS2cCodec.decodeDropItem(dropFull.body());
    check(
        dropFullDec.itemExists() && dropFullDec.ownerSerial() == 42,
        "0x927A DropItem ItemExists=true");
    Packet bankLock =
        P12ConditionalS2cCodec.encodeChangeBankItemLock(
            new P12ConditionalS2cCodec.BankItemLockData(3, fullItem, 1));
    check(
        P12ConditionalS2cCodec.decodeChangeBankItemLock(bankLock.body()).slot() == 3,
        "0xBD89 BankItemLock");
  }

  private static void verifySevenItemResultS2c(
      P12ItemWireHelper.ItemData fullItem, P12ItemWireHelper.ItemData emptyItem) {
    int[] itemResOps = {
      P12ConditionalS2cCodec.OP_CHANGE_EVENT_OPTION_RESULT,
      P12ConditionalS2cCodec.OP_ITEM_UNBIND_RESULT,
      P12ConditionalS2cCodec.OP_ADD_ITEM_BONUS_LEVEL_RESULT,
      P12ConditionalS2cCodec.OP_ITEM_INFO_ITEM_SERIAL,
      P12ConditionalS2cCodec.OP_REIDENTIFY_ALL_IN_ONE,
      P12ConditionalS2cCodec.OP_ADD_REBUY_LIST,
      P12ConditionalS2cCodec.OP_TRADE_PUT_ITEM
    };
    for (int op : itemResOps) {
      Packet encodedFull =
          P12ConditionalS2cCodec.encodeItemResult(
              op, new P12ConditionalS2cCodec.ItemResultData(0, fullItem, 12345L, 2));
      P12ConditionalS2cCodec.ItemResultData decFull =
          P12ConditionalS2cCodec.decodeItemResult(op, encodedFull.body());
      check(decFull.item().serial() == 777777L, "Item-bearing S2C full op=" + op);
      Packet encodedEmpty =
          P12ConditionalS2cCodec.encodeItemResult(
              op, new P12ConditionalS2cCodec.ItemResultData(1, emptyItem, 0L, 0));
      check(
          P12ConditionalS2cCodec.decodeItemResult(op, encodedEmpty.body()).item().itemHash() == 0,
          "Empty item op=" + op);
    }
  }

  private static void verifyRollDiceAndCombineS2c(
      P12ItemWireHelper.ItemData fullItem, P12ItemWireHelper.ItemData emptyItem) {
    Packet dicePkt =
        P12ConditionalS2cCodec.encodeRollDice(
            new P12ConditionalS2cCodec.RollDiceData(
                List.of(
                    new P12ConditionalS2cCodec.DiceRollEntry("Alice", 92),
                    new P12ConditionalS2cCodec.DiceRollEntry("Bob", 41)),
                fullItem, 1001, true));
    P12ConditionalS2cCodec.RollDiceData diceDec =
        P12ConditionalS2cCodec.decodeRollDice(dicePkt.body());
    check(diceDec.diceResults().size() == 2 && diceDec.winnerSerial() == 1001, "0xB257 RollDice");
    Packet combinePkt =
        P12ConditionalS2cCodec.encodeItemCombine(
            new P12ConditionalS2cCodec.ItemCombineData(0, fullItem, 555L, 3, true, emptyItem));
    P12ConditionalS2cCodec.ItemCombineData combineDec =
        P12ConditionalS2cCodec.decodeItemCombine(combinePkt.body());
    check(combineDec.jackpot() && combineDec.combineType() == 3, "0x4838 ItemCombine");
  }

  private static void verifyStageComplexS2cAndBounds() {
    Map<String, Object> otherPlayer =
        P12ConditionalS2cCodec.minimalOtherPlayerPayload(
            501, "Warrior", 8001L, "WARRIOR", "Sword_01");
    Packet otherPkt = P12ConditionalS2cCodec.encodeCreateOtherPlayer(otherPlayer);
    NativeWireCodec.Decoded otherDec =
        P12ConditionalS2cCodec.decodeCreateOtherPlayer(otherPkt.body());
    check(
        otherDec.opcode() == P12ConditionalS2cCodec.OP_CREATE_OTHER_PLAYER,
        "0x5EEB CreateOtherPlayer");

    P12ConditionalS2cCodec.BuffInstanceData buff =
        new P12ConditionalS2cCodec.BuffInstanceData(
            "Buff_Fire", 3, 11, 501, 501, 601, 5000L, 12.0F, 99);
    P12ConditionalS2cCodec.ActorData projActor =
        new P12ConditionalS2cCodec.ActorData(
            701, "ProjActions", "Fireball", 1.0F, 2.0F, 3.0F, 0.0F, 0.0F, 1.0F, 1.0F, 1.0F, 1.0F,
            5, List.of(buff), 12, "Fly", 44, "PLAYER", 60, 214780095, false, 100L, 100L, false, 0, 0);
    Map<String, Object> status =
        EncryptedStatusNativeCodec.business(
            List.of(
                EncryptedStatusNativeCodec.StatusValue.named(
                    "ATK", EncryptedStatusNativeCodec.Kind.INT, 1500)));
    Packet projPkt =
        P12ConditionalS2cCodec.encodeCreateProjectile(
            new P12ConditionalS2cCodec.ProjectileData(projActor, status));
    P12ConditionalS2cCodec.ProjectileData projDec =
        P12ConditionalS2cCodec.decodeCreateProjectile(projPkt.body());
    check(
        projDec.actor().buffs().size() == 1
            && "Buff_Fire".equals(projDec.actor().buffs().get(0).buffId()),
        "0xAB6C Projectile");

    byte[] maliciousCount =
        new PacketWriter()
            .u16(OpcodeHash.hash16("Results"))
            .u16(P12BinaryWireCodec.ARRAY_TYPE_TAG)
            .u32(0x7FFFFFFFL)
            .toByteArray();
    expectThrows(
        () -> P12BinaryWireCodec.decodeFixedArrayS2c(0x421A, maliciousCount, 8, true),
        "Malicious 0x7FFFFFFF array count rejected without OOM");
  }

  private static void verifyStockSaveIntegration() throws Exception {
    Path tempDir = Files.createTempDirectory("jfzr-p12-stock-sync-");
    Path dbPath = tempDir.resolve("stock-sync.db");
    Database database = new Database(dbPath.toString());
    try {
      seedStockSaveTables(database);
      verifyLegacyRollbackWhenStockSyncDisabled(database);
      System.setProperty(P12StockSaveBridge.STOCK_SYNC_FLAG, "true");
      try {
        check(P12StockSaveBridge.isEnabled(), "stockSync flag activates P12StockSaveBridge");
        verifyStockBilateralTradeAndRollback(database);
        verifyStockCashExchangeAndBetting(database);
        verifyStockShopInventoryAndArbitrageBlock(database);
        verifyStockConcurrencyAndMasterRollback(database);
      } finally {
        System.setProperty(P12StockSaveBridge.STOCK_SYNC_FLAG, "false");
      }
      check(!P12StockSaveBridge.isEnabled(), "stockSync cleanly disabled after test");
    } finally {
      P12WaveRouter.shutdownBatchEngine(database);
      P12EconomyService.clearArbitrageCache(database);
      database.close();
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(Path.of(dbPath + "-wal"));
      Files.deleteIfExists(Path.of(dbPath + "-shm"));
      Files.deleteIfExists(tempDir);
    }
  }

  private static void seedStockSaveTables(Database database) throws Exception {
    P12ContentCatalogDao.applyContentSchema(database);
    try (Connection connection = database.open();
        Statement statement = connection.createStatement()) {
      statement.execute(
          "CREATE TABLE game_character ("
              + "id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL, slot_index INTEGER NOT NULL, "
              + "name TEXT NOT NULL, gold INTEGER NOT NULL DEFAULT 0, dia INTEGER NOT NULL DEFAULT 0, "
              + "updated_at TEXT NOT NULL DEFAULT (datetime('now')))");
      statement.execute(
          "CREATE TABLE character_inventory ("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, "
              + "slot_key INTEGER NOT NULL, slot_index INTEGER NOT NULL, "
              + "item_serial INTEGER NOT NULL, item_serial_hi INTEGER DEFAULT 0, "
              + "item_id TEXT NOT NULL, item_row_id INTEGER DEFAULT 0, grade TEXT DEFAULT 'NORMAL', "
              + "durability REAL DEFAULT 100.0, stack_count INTEGER DEFAULT 1, "
              + "equipped INTEGER DEFAULT 0, enhance_level INTEGER NOT NULL DEFAULT 0)");
      statement.execute(
          "INSERT INTO game_character (id, account_id, slot_index, name, gold, dia) "
              + "VALUES (101, 1, 0, 'Alice', 50000, 1000)");
      statement.execute(
          "INSERT INTO game_character (id, account_id, slot_index, name, gold, dia) "
              + "VALUES (102, 2, 0, 'Bob', 30000, 500)");
      String invInsert =
          "INSERT INTO character_inventory (character_id, slot_key, slot_index, "
              + "item_serial, item_serial_hi, item_id, stack_count, equipped) VALUES ";
      statement.execute(invInsert + "(101, 21346, 0, 9001, 0, 'Blade_Alpha', 1, 0)");
      statement.execute(invInsert + "(101, 21347, 1, 9002, 0, 'Potion_HP', 2, 0)");
      statement.execute(invInsert + "(102, 21346, 0, 9003, 0, 'Shield_Beta', 1, 0)");
      statement.execute(
          "INSERT INTO p12_content_item_price "
              + "(item_id, source_xml, grade, item_level, sell_price, buy_price, can_sell) "
              + "VALUES ('Potion_HP', 'Item.xml', 'NORMAL', 10, 250, 1000, 1)");
      statement.execute(
          "INSERT INTO p12_content_shop_item "
              + "(shop_entry_id, shop_id, output_item_id, category, price, stack_count, source_xml) "
              + "VALUES ('s1:1:Potion_HP', 'Gilbert', 'Potion_HP', 'ITEM', 1000, 1, 'ShopInfo.xml')");
    }
  }

  private static void verifyLegacyRollbackWhenStockSyncDisabled(Database database)
      throws Exception {
    System.setProperty(P12StockSaveBridge.STOCK_SYNC_FLAG, "false");
    check(!P12StockSaveBridge.isEnabled(), "stockSync defaults off for legacy safety");
    Session alice = makeSession(101, 1010, "Alice");
    byte[] regBody = new PacketWriter().u32(1000).u32(10).toByteArray();
    P12WaveRouter.dispatch(
        database, alice, new Packet(P12EconomyService.OP_CASH_EXCHANGE_REGISTER, regBody), p -> {});
    byte[] adoptBody = new PacketWriter().u32(55).toByteArray();
    P12WaveRouter.dispatch(
        database,
        alice,
        new Packet(P12InventoryTransformService.OP_SHOP_ADOPT_PET, adoptBody),
        p -> {});
    long[] wallet = queryWallet(database, 101);
    check(
        wallet[0] == 50000L && wallet[1] == 1000L,
        "stockSync=false leaves game_character untouched");
    check(countInventory(database, 101) == 2, "stockSync=false leaves character_inventory untouched");
  }

  private static void verifyStockBilateralTradeAndRollback(Database database) throws Exception {
    Session alice = makeSession(101, 1010, "Alice");
    Session bob = makeSession(102, 1020, "Bob");
    List<Packet> sink = new ArrayList<>();
    byte[] slot0 = new PacketWriter().u32(0).u32(0).u32(0).u32(1).toByteArray();
    byte[] acceptBody = new PacketWriter().u32(0).toByteArray();
    byte[] aliceGold = new PacketWriter().u32(10000).u32(200).toByteArray();
    byte[] bobGold = new PacketWriter().u32(4000).u32(0).toByteArray();
    P12WaveRouter.dispatch(
        database,
        alice,
        new Packet(P12SocialService.OP_TRADE_BEGIN, RoleListBuilder.wstr("Bob")),
        sink::add);
    P12WaveRouter.dispatch(
        database, bob, new Packet(P12SocialService.OP_TRADE_ANSWER, acceptBody), sink::add);
    P12WaveRouter.dispatch(
        database, alice, new Packet(P12SocialService.OP_TRADE_PUT_ITEM, slot0), sink::add);
    P12WaveRouter.dispatch(
        database, bob, new Packet(P12SocialService.OP_TRADE_PUT_ITEM, slot0), sink::add);
    P12WaveRouter.dispatch(
        database, alice, new Packet(P12SocialService.OP_TRADE_PUT_GOLD, aliceGold), sink::add);
    P12WaveRouter.dispatch(
        database, bob, new Packet(P12SocialService.OP_TRADE_PUT_GOLD, bobGold), sink::add);
    P12WaveRouter.dispatch(
        database, alice, new Packet(P12SocialService.OP_TRADE_FIRST_CONFIRM, new byte[0]), sink::add);
    sink.clear();
    P12WaveRouter.dispatch(
        database, bob, new Packet(P12SocialService.OP_TRADE_SECOND_CONFIRM, new byte[0]), sink::add);
    Map<String, Object> dec =
        P12BinaryWireCodec.decodeReply(
            P12BinaryWireCodec.route(P12SocialService.OP_TRADE_SECOND_CONFIRM), sink.get(0).body());
    check(((Number) dec.get("Result")).intValue() == 0, "Stock bilateral trade commits");
    long[] walletA = queryWallet(database, 101);
    long[] walletB = queryWallet(database, 102);
    check(walletA[0] == 44000L && walletA[1] == 800L, "Alice stock wallet updated atomically");
    check(walletB[0] == 36000L && walletB[1] == 690L, "Bob stock wallet updated with 5% dia fee");
    check(queryUids(database, 101).equals(Set.of(9002L, 9003L)), "Alice holds 9002 + 9003");
    check(queryUids(database, 102).equals(Set.of(9001L)), "Bob holds 9001 with 1-to-1 conservation");
    verifyStockTradeInsufficientGoldRollback(database, alice, bob);
  }

  private static void verifyStockTradeInsufficientGoldRollback(
      Database database, Session alice, Session bob) throws Exception {
    List<Packet> sink = new ArrayList<>();
    byte[] acceptBody = new PacketWriter().u32(0).toByteArray();
    P12WaveRouter.dispatch(
        database,
        alice,
        new Packet(P12SocialService.OP_TRADE_BEGIN, RoleListBuilder.wstr("Bob")),
        sink::add);
    P12WaveRouter.dispatch(
        database, bob, new Packet(P12SocialService.OP_TRADE_ANSWER, acceptBody), sink::add);
    byte[] tooMuchGold = new PacketWriter().u32(999999).u32(0).toByteArray();
    P12WaveRouter.dispatch(
        database, alice, new Packet(P12SocialService.OP_TRADE_PUT_GOLD, tooMuchGold), sink::add);
    P12WaveRouter.dispatch(
        database, alice, new Packet(P12SocialService.OP_TRADE_FIRST_CONFIRM, new byte[0]), sink::add);
    sink.clear();
    P12WaveRouter.dispatch(
        database, bob, new Packet(P12SocialService.OP_TRADE_SECOND_CONFIRM, new byte[0]), sink::add);
    Map<String, Object> bad =
        P12BinaryWireCodec.decodeReply(
            P12BinaryWireCodec.route(P12SocialService.OP_TRADE_SECOND_CONFIRM), sink.get(0).body());
    check(((Number) bad.get("Result")).intValue() == 1, "Insufficient gold trade rejected");
    check(
        queryWallet(database, 101)[0] == 44000L && queryWallet(database, 102)[0] == 36000L,
        "Rejected trade rolls back wallets");
  }

  private static void verifyStockCashExchangeAndBetting(Database database) throws Exception {
    Session alice = makeSession(101, 1010, "Alice");
    Session bob = makeSession(102, 1020, "Bob");
    List<Packet> sink = new ArrayList<>();
    byte[] regBody = new PacketWriter().u32(5000).u32(50).toByteArray();
    P12WaveRouter.dispatch(
        database, alice, new Packet(P12EconomyService.OP_CASH_EXCHANGE_REGISTER, regBody), sink::add);
    Map<String, Object> reg =
        P12BinaryWireCodec.decodeReply(
            P12BinaryWireCodec.route(P12EconomyService.OP_CASH_EXCHANGE_REGISTER),
            sink.get(0).body());
    long orderId = ((Number) reg.get("CashExchangeSerial")).longValue();
    check(orderId > 0L && queryWallet(database, 101)[0] == 39000L, "RegisterGold escrowed 5000");

    sink.clear();
    byte[] buyBody = new PacketWriter().u64(orderId).u32(5000).u32(50).toByteArray();
    P12WaveRouter.dispatch(
        database, bob, new Packet(P12EconomyService.OP_CASH_EXCHANGE_BUY_GOLD, buyBody), sink::add);
    Map<String, Object> buy =
        P12BinaryWireCodec.decodeReply(
            P12BinaryWireCodec.route(P12EconomyService.OP_CASH_EXCHANGE_BUY_GOLD),
            sink.get(0).body());
    check(((Number) buy.get("Result")).intValue() == 0, "Cross-player BuyGold succeeds");
    long[] bobWallet = queryWallet(database, 102);
    check(bobWallet[0] == 41000L && bobWallet[1] == 640L, "Bob gained 5000 gold, paid 50 dia");
    check(queryWallet(database, 101)[1] == 850L, "Alice received 50 dia");
    verifyStockCancelAndBetting(database, alice);
  }

  private static void verifyStockCancelAndBetting(Database database, Session alice)
      throws Exception {
    List<Packet> sink = new ArrayList<>();
    byte[] reg2 = new PacketWriter().u32(2000).u32(20).toByteArray();
    P12WaveRouter.dispatch(
        database, alice, new Packet(P12EconomyService.OP_CASH_EXCHANGE_REGISTER, reg2), sink::add);
    Map<String, Object> decReg =
        P12BinaryWireCodec.decodeReply(
            P12BinaryWireCodec.route(P12EconomyService.OP_CASH_EXCHANGE_REGISTER),
            sink.get(0).body());
    long cancelId = ((Number) decReg.get("CashExchangeSerial")).longValue();
    check(queryWallet(database, 101)[0] == 37000L, "Second listing escrowed 2000");
    byte[] cancelBody = new PacketWriter().u64(cancelId).toByteArray();
    P12WaveRouter.dispatch(
        database, alice, new Packet(P12EconomyService.OP_CASH_EXCHANGE_UNREGISTER, cancelBody), p -> {});
    check(queryWallet(database, 101)[0] == 39000L, "Cancel refunds 2000 once");
    P12WaveRouter.dispatch(
        database, alice, new Packet(P12EconomyService.OP_CASH_EXCHANGE_UNREGISTER, cancelBody), p -> {});
    check(queryWallet(database, 101)[0] == 39000L, "Second cancel does NOT double-refund");

    byte[] betBody = new PacketWriter().u32(1).u32(1000).toByteArray();
    P12WaveRouter.dispatch(
        database, alice, new Packet(P12EconomyService.OP_BETTING_REQUEST, betBody), p -> {});
    check(queryWallet(database, 101)[0] == 38000L, "Betting deducted 1000 stake");
    P12WaveRouter.dispatch(
        database, alice, new Packet(P12EconomyService.OP_BETTING_REWARD, new byte[0]), p -> {});
    check(queryWallet(database, 101)[0] == 39000L, "Betting reward paid once");
    P12WaveRouter.dispatch(
        database, alice, new Packet(P12EconomyService.OP_BETTING_REWARD, new byte[0]), p -> {});
    check(queryWallet(database, 101)[0] == 39000L, "Second betting reward does NOT double-pay");
  }

  private static void verifyStockShopInventoryAndArbitrageBlock(Database database)
      throws Exception {
    Session alice = makeSession(101, 1010, "Alice");
    int beforeCount = countInventory(database, 101);
    byte[] adopt77 = new PacketWriter().u32(77).toByteArray();
    P12WaveRouter.dispatch(
        database, alice, new Packet(P12InventoryTransformService.OP_SHOP_ADOPT_PET, adopt77), p -> {});
    check(
        queryWallet(database, 101)[0] == 38500L && countInventory(database, 101) == beforeCount + 1,
        "AdoptPet deducted 500 gold and granted pet UID");

    byte[] sellSlot1 = new PacketWriter().u32(1).toByteArray();
    P12WaveRouter.dispatch(
        database, alice, new Packet(P12InventoryTransformService.OP_SHOP_SELL_ITEMS, sellSlot1), p -> {});
    check(
        queryWallet(database, 101)[0] == 39000L && countInventory(database, 101) == beforeCount,
        "SellItems sold 2x Potion_HP (+500 gold) and deleted row");
    P12WaveRouter.dispatch(
        database, alice, new Packet(P12InventoryTransformService.OP_SHOP_SELL_ITEMS, sellSlot1), p -> {});
    check(queryWallet(database, 101)[0] == 39000L, "Selling empty slot twice prevented");

    P12WaveRouter.dispatch(
        database,
        alice,
        new Packet(P12InventoryTransformService.OP_UPGRADE_JEWEL_ITEM, new byte[0]),
        p -> {});
    check(queryWallet(database, 101)[0] == 38750L, "UpgradeJewel deducted 250 gold");

    try (Connection connection = database.open();
        Statement statement = connection.createStatement()) {
      statement.execute(
          "INSERT INTO p12_content_item_price "
              + "(item_id, source_xml, grade, item_level, sell_price, buy_price, can_sell) "
              + "VALUES ('BadGem', 'Item.xml', 'RARE', 1, 900, 100, 1)");
      statement.execute(
          "INSERT INTO p12_content_shop_item "
              + "(shop_entry_id, shop_id, output_item_id, category, price, stack_count, source_xml) "
              + "VALUES ('s1:bad', 'Gilbert', 'BadGem', 'ITEM', 100, 1, 'ShopInfo.xml')");
    }
    P12EconomyService.clearArbitrageCache(database);
    byte[] adopt88 = new PacketWriter().u32(88).toByteArray();
    P12WaveRouter.dispatch(
        database, alice, new Packet(P12InventoryTransformService.OP_SHOP_ADOPT_PET, adopt88), p -> {});
    check(queryWallet(database, 101)[0] == 38750L, "Arbitrage exploit blocks stock AdoptPet");
    try (Connection connection = database.open();
        Statement statement = connection.createStatement()) {
      statement.execute("DELETE FROM p12_content_shop_item WHERE output_item_id = 'BadGem'");
    }
    P12EconomyService.clearArbitrageCache(database);
  }

  private static void verifyStockConcurrencyAndMasterRollback(Database database) throws Exception {
    Session alice = makeSession(101, 1010, "Alice");
    ExecutorService pool = Executors.newFixedThreadPool(8);
    List<Future<?>> tasks = new ArrayList<>();
    for (int worker = 0; worker < 8; worker++) {
      tasks.add(
          pool.submit(
              () -> {
                for (int step = 0; step < 5; step++) {
                  P12WaveRouter.dispatch(
                      database,
                      alice,
                      new Packet(P12ProgressionMiscService.OP_UPGRADE_ABILITY, new byte[0]),
                      p -> {});
                }
              }));
    }
    for (Future<?> task : tasks) {
      task.get();
    }
    pool.shutdown();
    P12WaveRouter.flushBatchEngine(database);
    P12WaveStateDao dao = new P12WaveStateDao(database, P12WaveRouter.batchEngineFor(database));
    check(
        dao.loadProgressionLevel(101, "ability_level", 0) == 40,
        "8-thread UpgradeAbility 40/40 atomic");
    SqliteWriteBatchEngine engine = P12WaveRouter.batchEngineFor(database);
    check(
        engine != null && engine.errors() == 0L,
        "WAL engine 0 SQL errors across business rejections + concurrency");

    System.setProperty("jfzr.p12.waves", "false");
    try {
      check(!P12StockSaveBridge.isEnabled(), "Master jfzr.p12.waves=false also disables stockSync");
    } finally {
      System.setProperty("jfzr.p12.waves", "true");
    }
  }

  private static long[] queryWallet(Database database, int charId) throws Exception {
    try (Connection connection = database.open();
        PreparedStatement statement =
            connection.prepareStatement("SELECT gold, dia FROM game_character WHERE id = ?")) {
      statement.setInt(1, charId);
      try (ResultSet rows = statement.executeQuery()) {
        check(rows.next(), "wallet row exists for " + charId);
        return new long[] {rows.getLong(1), rows.getLong(2)};
      }
    }
  }

  private static int countInventory(Database database, int charId) throws Exception {
    try (Connection connection = database.open();
        PreparedStatement statement =
            connection.prepareStatement(
                "SELECT COUNT(*) FROM character_inventory WHERE character_id = ?")) {
      statement.setInt(1, charId);
      try (ResultSet rows = statement.executeQuery()) {
        return rows.next() ? rows.getInt(1) : 0;
      }
    }
  }

  private static Set<Long> queryUids(Database database, int charId) throws Exception {
    HashSet<Long> set = new HashSet<>();
    String sql =
        "SELECT item_serial, COALESCE(item_serial_hi, 0) FROM character_inventory "
            + "WHERE character_id = ?";
    try (Connection connection = database.open();
        PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setInt(1, charId);
      try (ResultSet rows = statement.executeQuery()) {
        while (rows.next()) {
          set.add((rows.getLong(2) << 32) | (rows.getLong(1) & 0xFFFFFFFFL));
        }
      }
    }
    return set;
  }

  public static void main(String[] args) throws Exception {
    verifyAll18ConditionalS2cCodecs();
    verifyStockSaveIntegration();
    System.out.println("{\"p12DeepeningAssertions\":" + assertions + ",\"status\":\"PASS\"}");
  }
}
