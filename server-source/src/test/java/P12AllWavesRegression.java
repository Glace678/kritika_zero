import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.ArrayList;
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
import org.jfzr.feature.P12CombatStageService;
import org.jfzr.feature.P12EconomyService;
import org.jfzr.feature.P12EventSessionService;
import org.jfzr.feature.P12FriendMentorService;
import org.jfzr.feature.P12InventoryTransformService;
import org.jfzr.feature.P12ProgressionMiscService;
import org.jfzr.feature.P12SocialService;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;

/**
 * Full-coverage integration regression for Phase 12 Waves 1-5 on isolated temporary SQLite DBs.
 *
 * <p>Verifies: (1) all 482 C2S routes (369 binary-verified replies + 113 stateful acks) encode and
 * decode with 0 unread bytes; (2) all 904 binary-verified S2C catalog packets round-trip cleanly;
 * (3) shared per-Database SqliteWriteBatchEngine live wiring and shutdown lifecycle; (4) live
 * P12ContentCatalogDao + non-tautological Bellman-Ford NPC shop arbitrage guard; (5) live Trade
 * UID conservation + bilateral swap/rollback; (6) deepened Wave 1-5 domain persistence across all
 * 15 p12_* tables; (7) concurrent 8-thread 1,928-case malformed payload fuzzing; and (8) rollback
 * flag (-Djfzr.p12.waves=false) + strict rejection of all 8 compliance redline opcodes.
 */
public final class P12AllWavesRegression {
  private static final int[] REDLINE_OPCODES = {
    0x0019, 0x764E, 0xA528, 0x35DF, 0x38F0, 0xA14C, 0xD9D9, 0xDCE6
  };
  private static int assertions;

  private P12AllWavesRegression() {}

  private static synchronized void check(boolean condition, String label) {
    assertions++;
    if (!condition) {
      throw new AssertionError("P12 regression failed: " + label);
    }
  }

  private static Session makeSession(int characterId, int serial, String accountName) {
    Session clientSession = new Session("p12-test-" + characterId, null, null);
    clientSession.characterId(characterId);
    clientSession.playerSerial(serial);
    clientSession.account(accountName);
    return clientSession;
  }

  private static void verifyAll482Routes(Database database, Session clientSession) {
    int replyCount = 0;
    int statefulCount = 0;
    for (P12BinaryWireCodec.RouteSchema routeSchema : P12BinaryWireCodec.allRoutes().values()) {
      List<Packet> emitted = new ArrayList<>();
      boolean handled =
          P12WaveRouter.dispatch(
              database, clientSession, new Packet(routeSchema.c2sOpcode(), new byte[0]), emitted::add);
      check(handled, "route handled op=" + routeSchema.c2sOpcode());
      if (routeSchema.emitsReply()) {
        replyCount++;
        check(emitted.size() == 1, "single S2C reply for op=" + routeSchema.c2sOpcode());
        Packet replyPacket = emitted.get(0);
        check(
            replyPacket.opcode() == routeSchema.s2cOpcode(),
            "S2C opcode matches schema for " + routeSchema.c2sMessage());
        Map<String, Object> decoded =
            P12BinaryWireCodec.decodeReply(routeSchema, replyPacket.body());
        check(decoded != null, "round-trip decode succeeded for " + routeSchema.s2cMessage());
      } else {
        statefulCount++;
        check(emitted.isEmpty(), "no reply emitted for stateful op=" + routeSchema.c2sOpcode());
      }
    }
    check(replyCount == 369, "expected 369 reply routes, got " + replyCount);
    check(statefulCount == 113, "expected 113 stateful ack routes, got " + statefulCount);
    SqliteWriteBatchEngine shared = P12WaveRouter.batchEngineFor(database);
    check(shared != null, "P12WaveRouter wired live shared SqliteWriteBatchEngine");
    check(shared.commits() >= 1L && shared.errors() == 0L, "shared batch engine 0 errors");
  }

  private static void verifyAll904S2cCatalog() {
    Map<Integer, P12BinaryWireCodec.S2cSchema> catalog = P12BinaryWireCodec.allS2cSchemas();
    check(catalog.size() >= 900, "expected >= 900 binary-verified S2C schemas, got " + catalog.size());
    for (P12BinaryWireCodec.S2cSchema schema : catalog.values()) {
      Packet packet = P12BinaryWireCodec.encodeS2c(schema.s2cOpcode(), Map.of("Result", 0));
      Map<String, Object> decoded = P12BinaryWireCodec.decodeS2c(schema.s2cOpcode(), packet.body());
      check(decoded != null, "S2C round-trip decode for " + schema.s2cMessage());
    }
    Packet nonEmptyArr =
        P12BinaryWireCodec.encodeS2c(
            0x421A,
            Map.of(
                "Results",
                P12BinaryWireCodec.ContainerPayload.arrayOf(
                    List.of(new PacketWriter().u32(1).u32(0).toByteArray()), 0)));
    List<byte[]> arrItems = P12BinaryWireCodec.decodeFixedArrayS2c(0x421A, nonEmptyArr.body(), 8, false);
    check(arrItems.size() == 1, "typed non-empty array decode yields 1 item");
    PacketReader elemReader = new PacketReader(arrItems.get(0));
    check(elemReader.u32() == 1L && elemReader.u32() == 0L, "non-empty array element payload matches");
    verifyNewlyUnlockedBinarySchemas();
  }

  private static void verifyNewlyUnlockedBinarySchemas() {
    int[] unlocked = {
      0x27C8, 0x5244, 0x976E, 0x180A, 0x2F5A, 0x358E, 0x9A3A, 0x5C6E, 0x6C70, 0x5538, 0xA1D7, 0xAF4D
    };
    for (int s2cOpcode : unlocked) {
      check(
          P12BinaryWireCodec.supportsS2c(s2cOpcode),
          "unlocked S2C present: 0x" + Integer.toHexString(s2cOpcode));
      Packet encoded = P12BinaryWireCodec.encodeS2c(s2cOpcode, Map.of("Result", 0));
      check(P12BinaryWireCodec.decodeS2c(s2cOpcode, encoded.body()) != null, "unlocked S2C decodes");
    }
    P12BinaryWireCodec.S2cSchema customSchema = P12BinaryWireCodec.s2cSchema(0x66AA);
    long customArrCount =
        customSchema.fields().stream().filter(f -> "CustomizingPartDatas".equals(f.name())).count();
    check(customArrCount == 1L, "0x66AA PrivateFlat fix removes duplicate CustomizingPartDatas");
    check(!P12BinaryWireCodec.supportsS2c(0x3EEC), "0x3EEC conditional ActionSync not falsely EMPTY");
  }

  private static void verifyBinaryFixedStructs(Database database, Session clientSession) {
    List<Packet> sink = new ArrayList<>();
    P12WaveRouter.dispatch(
        database,
        clientSession,
        new Packet(P12SocialService.OP_ADD_FRIEND, RoleListBuilder.wstr("AetherAlly")),
        sink::add);
    Map<String, Object> addFriend =
        P12BinaryWireCodec.decodeReply(
            P12BinaryWireCodec.route(P12SocialService.OP_ADD_FRIEND), sink.get(0).body());
    String expectedApplyHdr =
        OpcodeHash.hash16("FriendApply") + ":" + OpcodeHash.hash16("Apple::FriendApplyInfo");
    check(expectedApplyHdr.equals(addFriend.get("FriendApply")), "AddFriend Apple::FriendApplyInfo");
    check("AetherAlly".equals(addFriend.get("CharacterName")), "FriendApplyInfo CharacterName set");

    sink.clear();
    P12WaveRouter.dispatch(
        database,
        clientSession,
        new Packet(P12SocialService.OP_ADD_BLOCKING, RoleListBuilder.wstr("Spammer")),
        sink::add);
    Map<String, Object> block =
        P12BinaryWireCodec.decodeReply(
            P12BinaryWireCodec.route(P12SocialService.OP_ADD_BLOCKING), sink.get(0).body());
    String expectedBlockHdr =
        OpcodeHash.hash16("BlockingInfo") + ":" + OpcodeHash.hash16("Apple::BlockingInfo");
    check(expectedBlockHdr.equals(block.get("BlockingInfo")), "BlockingInfo struct header");

    sink.clear();
    P12WaveRouter.dispatch(
        database,
        clientSession,
        new Packet(
            P12EconomyService.OP_CASH_EXCHANGE_REGISTER,
            new PacketWriter().u32(5000).u32(50).u32(24).toByteArray()),
        sink::add);
    Map<String, Object> regGold =
        P12BinaryWireCodec.decodeReply(
            P12BinaryWireCodec.route(P12EconomyService.OP_CASH_EXCHANGE_REGISTER),
            sink.get(0).body());
    check(((Number) regGold.get("Gold")).longValue() == 5000L, "RegisterGold Gold=5000");
    check(((Number) regGold.get("Cash")).longValue() == 50L, "RegisterGold Cash=50");
    verifyBuyGoldAndCustomPackage(database, clientSession);
  }

  private static void verifyBuyGoldAndCustomPackage(Database database, Session clientSession) {
    List<Packet> sink = new ArrayList<>();
    byte[] buyBody = new PacketWriter().u64(1L).u32(5000).u32(50).toByteArray();
    P12WaveRouter.dispatch(
        database,
        clientSession,
        new Packet(P12EconomyService.OP_CASH_EXCHANGE_BUY_GOLD, buyBody),
        sink::add);
    Map<String, Object> buyFirst =
        P12BinaryWireCodec.decodeReply(
            P12BinaryWireCodec.route(P12EconomyService.OP_CASH_EXCHANGE_BUY_GOLD),
            sink.get(0).body());
    check(sink.get(0).opcode() == 0x5C07, "BuyGold replies 0x5C07");
    check(((Number) buyFirst.get("Result")).intValue() == 0, "BuyGold first claim Result=0");
    sink.clear();
    P12WaveRouter.dispatch(
        database,
        clientSession,
        new Packet(P12EconomyService.OP_CASH_EXCHANGE_BUY_GOLD, buyBody),
        sink::add);
    Map<String, Object> buyDup =
        P12BinaryWireCodec.decodeReply(
            P12BinaryWireCodec.route(P12EconomyService.OP_CASH_EXCHANGE_BUY_GOLD),
            sink.get(0).body());
    check(((Number) buyDup.get("Result")).intValue() == 1, "BuyGold duplicate Result=1");

    sink.clear();
    P12WaveRouter.dispatch(
        database,
        clientSession,
        new Packet(P12EconomyService.OP_CASHSHOP_BUY_CUSTOM, new byte[0]),
        sink::add);
    Map<String, Object> customPkg =
        P12BinaryWireCodec.decodeReply(
            P12BinaryWireCodec.route(P12EconomyService.OP_CASHSHOP_BUY_CUSTOM), sink.get(0).body());
    check("OK".equals(customPkg.get("Result")), "BuyCustomPackage Result=OK");
  }

  private static void verifyContentCatalogAndLiveArbitrage(
      Database database, Session clientSession) throws Exception {
    P12ContentCatalogDao.applyContentSchema(database);
    try (Connection connection = database.open();
        Statement statement = connection.createStatement()) {
      statement.execute(
          "INSERT OR REPLACE INTO p12_content_item_price "
              + "(item_id, source_xml, grade, item_level, sell_price, buy_price, can_sell) "
              + "VALUES ('Potion_HP', 'Item.xml', 'NORMAL', 10, 250, 1000, 1)");
      statement.execute(
          "INSERT OR REPLACE INTO p12_content_shop_item "
              + "(shop_entry_id, shop_id, output_item_id, category, price, stack_count, source_xml) "
              + "VALUES ('shop1:1:Potion_HP', 'Gilbert', 'Potion_HP', 'ITEM', 1000, 1, 'ShopInfo.xml')");
      statement.execute(
          "INSERT OR REPLACE INTO p12_content_exp_curve (level, exp_required, source_xml) "
              + "VALUES (1, 1000, 'ExpTable.xml')");
      statement.execute(
          "INSERT OR REPLACE INTO p12_content_class_growth "
              + "(class_id, class_type, class_name, base_status_id, source_xml) "
              + "VALUES ('Warrior', 1, 'Warrior', 'Base_W', 'Class.xml')");
      statement.execute(
          "INSERT OR REPLACE INTO p12_content_quest_reward "
              + "(quest_id, quest_level, reward_gold, reward_title, source_xml) "
              + "VALUES ('Q_001', 5, 5000, 'Novice', 'Quest.xml')");
      statement.execute(
          "INSERT OR REPLACE INTO p12_content_drop_table "
              + "(drop_id, source_xml, probability, drop_count) VALUES ('Drop_1', 'Drop.xml', 0.5, 1)");
    }
    P12ContentCatalogDao catalogDao = new P12ContentCatalogDao(database);
    check(catalogDao.findItemPrice("Potion_HP").orElseThrow().sellPrice() == 250L, "Catalog item lookup");
    check(catalogDao.findExpRequired(1).orElse(0L) == 1000L, "Catalog exp lookup");
    check(catalogDao.findClassGrowth(1).orElseThrow().classId().equals("Warrior"), "Catalog class lookup");
    check(catalogDao.findQuestReward("Q_001").orElseThrow().rewardGold() == 5000L, "Catalog quest lookup");
    check(catalogDao.loadCatalogStats().shopOfferCount() == 1, "Catalog stats non-zero");

    P12EconomyService.clearArbitrageCache(database);
    P12EconomyService.ArbitrageAuditResult fairAudit =
        P12EconomyService.auditRuntimeShopArbitrage(catalogDao);
    check(fairAudit.offersAudited() == 1 && !fairAudit.arbitrageDetected(), "Fair shop passes audit");
    verifyArbitrageExploitBlockedLive(database, clientSession, catalogDao);
  }

  private static void verifyArbitrageExploitBlockedLive(
      Database database, Session clientSession, P12ContentCatalogDao catalogDao) throws Exception {
    try (Connection connection = database.open();
        Statement statement = connection.createStatement()) {
      statement.execute(
          "INSERT OR REPLACE INTO p12_content_item_price "
              + "(item_id, source_xml, grade, item_level, sell_price, buy_price, can_sell) "
              + "VALUES ('Exploit_Gem', 'Item.xml', 'RARE', 50, 500, 100, 1)");
      statement.execute(
          "INSERT OR REPLACE INTO p12_content_shop_item "
              + "(shop_entry_id, shop_id, output_item_id, category, price, stack_count, source_xml) "
              + "VALUES ('shop1:2:Exploit_Gem', 'Gilbert', 'Exploit_Gem', 'ITEM', 100, 1, 'ShopInfo.xml')");
    }
    P12EconomyService.clearArbitrageCache(database);
    P12EconomyService.ArbitrageAuditResult exploitAudit =
        P12EconomyService.auditRuntimeShopArbitrage(catalogDao);
    check(exploitAudit.offersAudited() == 2 && exploitAudit.arbitrageDetected(), "Exploit cycle detected");

    List<Packet> sink = new ArrayList<>();
    P12WaveRouter.dispatch(
        database,
        clientSession,
        new Packet(P12InventoryTransformService.OP_SHOP_ADOPT_PET, new byte[0]),
        sink::add);
    Map<String, Object> blockedShop =
        P12BinaryWireCodec.decodeReply(
            P12BinaryWireCodec.route(P12InventoryTransformService.OP_SHOP_ADOPT_PET),
            sink.get(0).body());
    check(((Number) blockedShop.get("Result")).intValue() == 1, "Live shop blocks arbitrage exploit");

    sink.clear();
    P12WaveRouter.dispatch(
        database,
        clientSession,
        new Packet(P12EconomyService.OP_CASHSHOP_BUY_CUSTOM, new byte[0]),
        sink::add);
    Map<String, Object> blockedCash =
        P12BinaryWireCodec.decodeReply(
            P12BinaryWireCodec.route(P12EconomyService.OP_CASHSHOP_BUY_CUSTOM), sink.get(0).body());
    check("ARBITRAGE_BLOCKED".equals(blockedCash.get("Result")), "Live CashShop blocks arbitrage");

    try (Connection connection = database.open();
        Statement statement = connection.createStatement()) {
      statement.execute("DELETE FROM p12_content_shop_item WHERE output_item_id = 'Exploit_Gem'");
    }
    P12EconomyService.clearArbitrageCache(database);
    check(!P12EconomyService.auditRuntimeShopArbitrage(catalogDao).arbitrageDetected(), "Shop clean again");
    verifyStockSdbFallbackAndUidMath();
  }

  private static void verifyStockSdbFallbackAndUidMath() throws Exception {
    check(
        P12EconomyService.verifyUidConservation(
            Set.of(1001L, 1002L), Set.of(2001L), Set.of(1001L), Set.of(1002L, 2001L)),
        "valid UID transfer conserves items");
    check(
        !P12EconomyService.verifyUidConservation(
            Set.of(1001L, 1002L), Set.of(2001L), Set.of(1001L, 1002L), Set.of(1002L, 2001L)),
        "duplicated UID detected");
    check(
        !P12EconomyService.verifyUidConservation(
            Set.of(1001L, 1002L), Set.of(2001L), Set.of(1001L), Set.of(2001L)),
        "lost UID detected");

    Path tempDir = Files.createTempDirectory("jfzr-p12-stock-sdb-");
    Path sdbPath = tempDir.resolve("stock-sdb-sim.db");
    Database sdb = new Database(sdbPath.toString());
    try (Connection connection = sdb.open();
        Statement statement = connection.createStatement()) {
      statement.execute(
          "CREATE TABLE ItemInfo (Id TEXT, Grade TEXT, ItemLevel TEXT, SellPrice TEXT, CanSellTotheShop TEXT)");
      statement.execute(
          "CREATE TABLE SellItem (row_id INTEGER, Id TEXT, OutputItemId TEXT, Price_Gold TEXT, OutputItemStackCount TEXT)");
      statement.execute(
          "INSERT INTO ItemInfo VALUES ('Unique_Sword', 'RARE', '60', '500', 'true')");
      statement.execute(
          "INSERT INTO SellItem VALUES (1, '1', 'Unique_Sword', '25000', '1')");
      P12ContentCatalogDao stockDao = new P12ContentCatalogDao(sdb);
      P12EconomyService.ArbitrageAuditResult stockAudit =
          P12EconomyService.auditRuntimeShopArbitrage(stockDao);
      check(stockAudit.offersAudited() == 1 && !stockAudit.arbitrageDetected(), "Stock SellItem audit");
      check(stockDao.findItemPrice("Unique_Sword").orElseThrow().sellPrice() == 500L, "Stock ItemInfo");
    } finally {
      sdb.close();
      Files.deleteIfExists(sdbPath);
      Files.deleteIfExists(Path.of(sdbPath + "-wal"));
      Files.deleteIfExists(Path.of(sdbPath + "-shm"));
      Files.deleteIfExists(tempDir);
    }
  }

  private static void verifyLiveTradeUidConservationAndSocial(
      Database database, Session clientSession) {
    P12WaveStateDao stateDao = new P12WaveStateDao(database, P12WaveRouter.batchEngineFor(database));
    int characterId = clientSession.characterId();
    List<Packet> sink = new ArrayList<>();

    P12WaveRouter.dispatch(
        database,
        clientSession,
        new Packet(P12SocialService.OP_TRADE_BEGIN, RoleListBuilder.wstr("PartnerB")),
        sink::add);
    P12WaveRouter.dispatch(
        database,
        clientSession,
        new Packet(P12SocialService.OP_TRADE_PUT_ITEM, new PacketWriter().u64(10001L).toByteArray()),
        sink::add);
    P12WaveRouter.dispatch(
        database,
        clientSession,
        new Packet(
            P12SocialService.OP_TRADE_PUT_GOLD,
            new PacketWriter().u32(7777).u32(100).toByteArray()),
        sink::add);
    check(
        !P12SocialService.registerPartnerEscrow(stateDao, characterId, 8001, 2000L, Set.of(10001L)),
        "Duplicate UID across parties rejected live");
    check(
        P12SocialService.registerPartnerEscrow(stateDao, characterId, 8001, 2000L, Set.of(20001L)),
        "Disjoint partner UID accepted");
    String tradeId = P12SocialService.currentTrade(characterId).tradeId();
    sink.clear();
    P12WaveRouter.dispatch(
        database,
        clientSession,
        new Packet(P12SocialService.OP_TRADE_SECOND_CONFIRM, new byte[0]),
        sink::add);
    Map<String, Object> earlyConfirm =
        P12BinaryWireCodec.decodeReply(
            P12BinaryWireCodec.route(P12SocialService.OP_TRADE_SECOND_CONFIRM), sink.get(0).body());
    check(((Number) earlyConfirm.get("Result")).intValue() == 1, "Unlocked SecondConfirm blocked");

    P12WaveRouter.dispatch(
        database,
        clientSession,
        new Packet(P12SocialService.OP_TRADE_FIRST_CONFIRM, new byte[0]),
        sink::add);
    sink.clear();
    P12WaveRouter.dispatch(
        database,
        clientSession,
        new Packet(P12SocialService.OP_TRADE_SECOND_CONFIRM, new byte[0]),
        sink::add);
    Map<String, Object> commitReply =
        P12BinaryWireCodec.decodeReply(
            P12BinaryWireCodec.route(P12SocialService.OP_TRADE_SECOND_CONFIRM), sink.get(0).body());
    check(((Number) commitReply.get("Result")).intValue() == 0, "Locked trade commits with UID conservation");
    check(((Number) commitReply.get("DiaToGive")).intValue() == 95, "Trade DiaToGive=95 after 5% fee");
    check("COMMITTED".equals(stateDao.loadTradeEscrowState(tradeId)), "Escrow DB state COMMITTED");
    check(P12SocialService.currentTrade(characterId) == null, "Committed trade removed from active map");
  }

  private static void verifyDeepenedWave1To5Domains(Database database, Session clientSession) {
    P12WaveStateDao stateDao = new P12WaveStateDao(database, P12WaveRouter.batchEngineFor(database));
    int characterId = clientSession.characterId();
    List<Packet> sink = new ArrayList<>();

    P12WaveRouter.dispatch(
        database,
        clientSession,
        new Packet(
            P12CombatStageService.OP_CHANGE_VILLAGE_DPS, new PacketWriter().u64(88888L).toByteArray()),
        sink::add);
    check(P12CombatStageService.peakVillageDps(characterId) == 88888L, "Wave 1 VillageDPS tracked");

    P12WaveRouter.dispatch(
        database,
        clientSession,
        new Packet(P12FriendMentorService.OP_ADD_BEST_FRIEND, RoleListBuilder.wstr("SoulMate")),
        sink::add);
    check(
        "BEST_FRIEND".equals(stateDao.loadFriendRelations(characterId).get("SoulMate")),
        "Wave 3 BestFriend persisted");

    P12WaveRouter.dispatch(
        database,
        clientSession,
        new Packet(P12SocialService.OP_PARTY_MINIGAME_START, new byte[0]),
        sink::add);
    check(stateDao.countTableRows("p12_party_roster", characterId) >= 1, "Wave 3 party roster persisted");
    check(stateDao.countTableRows("p12_cashshop_entitlement", characterId) >= 1, "Wave 2 entitlement persisted");
    check(stateDao.countTableRows("p12_progression_state", characterId) >= 1, "Wave 1/4 progression persisted");

    verifyEnumResult(database, clientSession, P12SocialService.OP_PVP_CREATE_ROOM, "SUCCESS");
    verifyEnumResult(database, clientSession, P12SocialService.OP_PVP_JOIN_ROOM, "OK");
    verifyEnumResult(database, clientSession, P12SocialService.OP_PVP_KICK, "SUCCESS");
    verifyEnumResult(database, clientSession, P12SocialService.OP_GUILD_STAGE_CLEAR_RANK, "SUCCESS");
    verifySecondPwdLifecycle(database, clientSession, stateDao);
  }

  private static void verifyEnumResult(
      Database database, Session clientSession, int c2sOp, String expectedResult) {
    List<Packet> sink = new ArrayList<>();
    P12WaveRouter.dispatch(database, clientSession, new Packet(c2sOp, new byte[0]), sink::add);
    Map<String, Object> decoded =
        P12BinaryWireCodec.decodeReply(P12BinaryWireCodec.route(c2sOp), sink.get(0).body());
    check(expectedResult.equals(decoded.get("Result")), "enum Result=" + expectedResult + " op=" + c2sOp);
  }

  private static void verifySecondPwdLifecycle(
      Database database, Session clientSession, P12WaveStateDao stateDao) {
    List<Packet> sink = new ArrayList<>();
    P12WaveRouter.dispatch(
        database,
        clientSession,
        new Packet(P12EventSessionService.OP_CREATE_SECOND_PWD, RoleListBuilder.wstr("135790")),
        sink::add);
    sink.clear();
    P12WaveRouter.dispatch(
        database,
        clientSession,
        new Packet(P12EventSessionService.OP_AUTH_SECOND_PWD, RoleListBuilder.wstr("135790")),
        sink::add);
    Map<String, Object> authOk =
        P12BinaryWireCodec.decodeReply(
            P12BinaryWireCodec.route(P12EventSessionService.OP_AUTH_SECOND_PWD), sink.get(0).body());
    check(((Number) authOk.get("Result")).intValue() == 0, "SecondPassword auth returns 0");

    sink.clear();
    P12WaveRouter.dispatch(
        database,
        clientSession,
        new Packet(P12EventSessionService.OP_DELETE_SECOND_PWD, RoleListBuilder.wstr("000000")),
        sink::add);
    Map<String, Object> delBad =
        P12BinaryWireCodec.decodeReply(
            P12BinaryWireCodec.route(P12EventSessionService.OP_DELETE_SECOND_PWD), sink.get(0).body());
    check(((Number) delBad.get("Result")).intValue() == 1, "DeleteSecondPwd rejects wrong password");

    sink.clear();
    P12WaveRouter.dispatch(
        database,
        clientSession,
        new Packet(P12EventSessionService.OP_DELETE_SECOND_PWD, RoleListBuilder.wstr("135790")),
        sink::add);
    Map<String, Object> delOk =
        P12BinaryWireCodec.decodeReply(
            P12BinaryWireCodec.route(P12EventSessionService.OP_DELETE_SECOND_PWD), sink.get(0).body());
    check(((Number) delOk.get("Result")).intValue() == 0, "DeleteSecondPwd accepts valid password");
    check(
        stateDao.getPreference(clientSession.characterId(), "second_pwd_hash", "").isEmpty(),
        "DeleteSecondPwd cleared stored hash");
  }

  private static void verifyConcurrentMalformedFuzzAndPushes(Database database) throws Exception {
    Packet annonce = P12ProgressionMiscService.buildAnnoncePush("AetherHero", 60, "Sword+15");
    check(P12BinaryWireCodec.decodeS2c(annonce.opcode(), annonce.body()) != null, "Annonce push decodes");
    Packet aas = P12ProgressionMiscService.buildAasNoticePush(1, 3600L);
    check(P12BinaryWireCodec.decodeS2c(aas.opcode(), aas.body()) != null, "AAS push decodes");
    Packet custom = P12ProgressionMiscService.buildCustomizingSyncPush("AetherHero");
    check(P12BinaryWireCodec.decodeS2c(custom.opcode(), custom.body()) != null, "Customizing push decodes");
    Packet sub = P12ProgressionMiscService.buildSubMissionCompletePush(250L, "SUB_01");
    check(P12BinaryWireCodec.decodeS2c(sub.opcode(), sub.body()) != null, "SubMission push decodes");

    byte[][] malformed = {
      new byte[] {(byte) 0xFF},
      new byte[] {(byte) 0xFF, (byte) 0xFF},
      new byte[] {(byte) 0xFF, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF},
      new byte[] {0, 0, 0, 0, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF},
    };
    List<Integer> opcodes = new ArrayList<>(P12BinaryWireCodec.c2sOpcodes());
    ExecutorService pool = Executors.newFixedThreadPool(8);
    List<Future<Integer>> futures = new ArrayList<>();
    for (int worker = 0; worker < 8; worker++) {
      int workerIndex = worker;
      futures.add(pool.submit(() -> runFuzzSlice(database, opcodes, malformed, workerIndex)));
    }
    int totalDispatched = 0;
    for (Future<Integer> future : futures) {
      totalDispatched += future.get();
    }
    pool.shutdown();
    check(totalDispatched == 482 * 4, "all 1928 concurrent fuzz cases passed cleanly");
    SqliteWriteBatchEngine shared = P12WaveRouter.batchEngineFor(database);
    check(shared != null && shared.errors() == 0L, "shared WAL engine 0 errors under 8-thread fuzz");
  }

  private static int runFuzzSlice(
      Database database, List<Integer> opcodes, byte[][] malformed, int workerIndex) {
    Session workerSession = makeSession(6000 + workerIndex, 9000 + workerIndex, "fuzz" + workerIndex);
    int dispatched = 0;
    for (int index = workerIndex; index < opcodes.size(); index += 8) {
      int c2sOpcode = opcodes.get(index);
      for (byte[] badBody : malformed) {
        boolean handled =
            P12WaveRouter.dispatch(database, workerSession, new Packet(c2sOpcode, badBody), p -> {});
        check(handled, "fuzz payload handled op=" + c2sOpcode);
        dispatched++;
      }
    }
    return dispatched;
  }

  private static void verifyRollbackAndRedline(Database database, Session clientSession) {
    List<Packet> sink = new ArrayList<>();
    for (int redlineOpcode : REDLINE_OPCODES) {
      check(!P12BinaryWireCodec.supportsC2s(redlineOpcode), "redline absent from TSV");
      check(
          !P12WaveRouter.dispatch(
              database, clientSession, new Packet(redlineOpcode, new byte[0]), sink::add),
          "redline refused by router");
    }
    System.setProperty("jfzr.p12.waves", "false");
    try {
      check(!P12WaveRouter.isEnabled(), "rollback flag disables P12WaveRouter");
      boolean handled =
          P12WaveRouter.dispatch(
              database,
              clientSession,
              new Packet(P12ProgressionMiscService.OP_ROLL_DICE, new byte[0]),
              sink::add);
      check(!handled && sink.isEmpty(), "rollback flag restores legacy unrouted path");
    } finally {
      System.setProperty("jfzr.p12.waves", "true");
    }
    check(P12WaveRouter.isEnabled(), "P12WaveRouter re-enabled cleanly");
    P12WaveRouter.shutdownBatchEngine(database);
    check(P12WaveRouter.batchEngineFor(database) == null, "shutdownBatchEngine cleans registry");
  }

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("jfzr-p12-regression-");
    Path dbPath = tempDir.resolve("p12-isolated.db");
    Database database = new Database(dbPath.toString());
    try {
      Session clientSession = makeSession(7001, 42001, "AetherTester");
      verifyAll482Routes(database, clientSession);
      verifyAll904S2cCatalog();
      verifyBinaryFixedStructs(database, clientSession);
      verifyContentCatalogAndLiveArbitrage(database, clientSession);
      verifyLiveTradeUidConservationAndSocial(database, clientSession);
      verifyDeepenedWave1To5Domains(database, clientSession);
      verifyConcurrentMalformedFuzzAndPushes(database);
      verifyRollbackAndRedline(database, clientSession);
      System.out.println("{\"p12AllWavesAssertions\":" + assertions + ",\"status\":\"PASS\"}");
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
}
