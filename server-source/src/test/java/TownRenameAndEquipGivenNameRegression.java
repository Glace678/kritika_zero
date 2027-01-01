// 【模块职责】端到端回归测试：角色改名(0x9479->0x36FF)扣卡、社交表同步与回滚，以及装备刻名(0xF0A6->0x12A8)持久化与外观复读。
// 【上游入口与下游输出】在隔离临时 SQLite 库中通过 P12WaveRouter 派发真实二进制包并校验数据库持久化、重登复读与 CharacterAppearanceService 外观快照。
// 【线程模型与不变量】每次运行使用独占临时目录与 Database，所有失败/非法路径必须原子回滚且零脏写。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整改名校验、扣卡顺序或刻名协议偏移后必须运行本回归测试与 P12AllWavesRegression。

import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.EquipmentSnapshot;
import org.jfzr.data.dao.InventoryActionDao;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.VipEffectsDao;
import org.jfzr.economy.TradeModels;
import org.jfzr.economy.zenith.AuctionEscrow;
import org.jfzr.feature.CharacterAppearanceService;
import org.jfzr.feature.P12EquipGivenNamePolicy;
import org.jfzr.feature.P12FriendMentorService;
import org.jfzr.feature.P12InventoryTransformService;
import org.jfzr.feature.P12TownConvenienceService;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.feature.Phase3Gear;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.NativeWireCodec;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.P12ConditionalS2cCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleBusinessFrames;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.protocol.RoleOtherPlayerNativeCodec;
import org.jfzr.protocol.RoleProtocolDefaults;
import org.jfzr.protocol.RoleScenePlayerNativeCodec;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class TownRenameAndEquipGivenNameRegression {
  private static int assertions;

  private TownRenameAndEquipGivenNameRegression() {}

  public static void main(String[] args) throws Exception {
    Path tmpDir = Files.createTempDirectory("jfzr-town-rename-given-");
    try {
      Path dbPath = tmpDir.resolve("town.db");
      try (Database db = new Database(dbPath.toString())) {
        seedSchemaAndFixtures(db);
        testBindAndUnbindRenameWithRelogin(db);
        testRenameRejectionsAndAtomicRollback(db);
        testEquipGivenNameSessionGateAndFailClosedDefault(db);
        testEquipGivenNamePersistenceAndAppearance(db);
        testEquipGivenNameRejectionsAndRollback(db);
        testEquipGivenNameOrphanCleanup(db);
        P12WaveRouter.shutdownBatchEngine(db);
      }
      testSceneWardrobeAndConditionalGivenNameRendering(tmpDir);
      testAuctionEscrowPreservesGivenName(tmpDir);
      testCostConfigTableSchemaAndVerifiedFlow(tmpDir);
      Path fullSyncDbPath = tmpDir.resolve("town-full-sync.db");
      try (Database fullDb = new Database(fullSyncDbPath.toString())) {
        seedFullSyncSchemaAndFixtures(fullDb);
        testOnlineTownAliveGate(fullDb);
        testBestFriendIsolationAndFullTableSync(fullDb);
        testConcurrentUniqueIndexConstraintRollback(fullDb);
        P12WaveRouter.shutdownBatchEngine(fullDb);
      }
      System.out.println(
          "{\"townRenameAndEquipGivenNameAssertions\":" + assertions + ",\"status\":\"PASS\"}");
    } finally {
      deleteTree(tmpDir);
    }
  }

  private static void testBindAndUnbindRenameWithRelogin(Database db) throws Exception {
    // Character 1 ("OldHeroA") holds 1 Bind ticket + 2 Unbind tickets.
    // Bind ticket must be consumed first and deleted when stack_count reaches 0.
    Session sessionA = newSession("accA", 1);
    Map<String, Object> res1 =
        dispatchDecode(db, sessionA, P12InventoryTransformService.OP_REQUEST_RENAME,
            renamePacketBody("NewHero01"));
    check(((Number) res1.get("Result")).intValue() == 0, "bind rename Result == 0");
    check("NewHero01".equals(res1.get("AlterationName")), "bind rename AlterationName == NewHero01");

    // Verify bind ticket deleted, unbind ticket still 2, and all name tables updated.
    check(ticketCount(db, 1, P12TownConvenienceService.RENAME_TICKET_BIND) == 0,
        "bind ticket consumed and deleted");
    check(ticketCount(db, 1, P12TownConvenienceService.RENAME_TICKET_UNBIND) == 2,
        "unbind ticket untouched when bind ticket existed");
    check("NewHero01".equals(queryString(db, "SELECT name FROM game_character WHERE id=1")),
        "game_character.name updated to NewHero01");
    check("NewHero01".equals(queryString(db,
        "SELECT target_name FROM p12_friend_relation WHERE character_id=2")),
        "p12_friend_relation.target_name synced to NewHero01");
    check("NewHero01".equals(queryString(db,
        "SELECT actor_name FROM p12_mentor_registration WHERE character_id=1")),
        "p12_mentor_registration.actor_name synced to NewHero01");
    check("NewHero01".equals(queryString(db,
        "SELECT player_name FROM rank_dps_record WHERE character_id=1")),
        "rank_dps_record.player_name synced to NewHero01");
    check("NewHero01".equals(queryString(db,
        "SELECT actor_name FROM p12_activity_rank WHERE character_id=1")),
        "p12_activity_rank.actor_name synced to NewHero01");

    // Re-login with fresh Session + fresh DAO and verify consistency.
    CharacterDao freshCharDao = new CharacterDao(db);
    CharacterDao.Character reloaded = freshCharDao.findById(1);
    check(reloaded != null && "NewHero01".equals(reloaded.name()),
        "fresh CharacterDao re-reads NewHero01");
    P12WaveStateDao freshWaveDao = new P12WaveStateDao(db);
    String friendAfterRelogin =
        freshWaveDao.runRead(
            conn -> {
              try (PreparedStatement ps =
                  conn.prepareStatement(
                      "SELECT target_name FROM p12_friend_relation WHERE character_id=2")) {
                try (ResultSet rs = ps.executeQuery()) {
                  return rs.next() ? rs.getString(1) : "";
                }
              }
            });
    check("NewHero01".equals(friendAfterRelogin), "fresh DAO re-reads friend target_name NewHero01");

    // Second rename using stacked unbind ticket (2 -> 1), Chinese + digits.
    Session reloginSessionA = newSession("accA", 1);
    Map<String, Object> res2 =
        dispatchDecode(db, reloginSessionA, P12InventoryTransformService.OP_REQUEST_RENAME,
            renamePacketBody("剑魔02"));
    check(((Number) res2.get("Result")).intValue() == 0, "unbind stacked rename Result == 0");
    check("剑魔02".equals(res2.get("AlterationName")), "unbind rename AlterationName == 剑魔02");
    check(ticketCount(db, 1, P12TownConvenienceService.RENAME_TICKET_UNBIND) == 1,
        "unbind ticket decremented from 2 to 1");
    check("剑魔02".equals(queryString(db, "SELECT name FROM game_character WHERE id=1")),
        "game_character.name updated to 剑魔02");
    check("剑魔02".equals(queryString(db,
        "SELECT target_name FROM p12_friend_relation WHERE character_id=2")),
        "p12_friend_relation.target_name synced to 剑魔02");
  }

  private static void testRenameRejectionsAndAtomicRollback(Database db) throws Exception {
    // 1. Character 2 ("HeroB") has NO rename ticket -> BladeKing must echo AlterationName with Result != 0
    Session sessionB = newSession("accB", 2);
    Map<String, Object> noTicketRes =
        dispatchDecode(db, sessionB, P12InventoryTransformService.OP_REQUEST_RENAME,
            renamePacketBody("BladeKing"));
    check(((Number) noTicketRes.get("Result")).intValue() != 0, "no ticket rejected (Result != 0)");
    check("BladeKing".equals(noTicketRes.get("AlterationName")),
        "no ticket still echoes AlterationName == BladeKing");
    check("HeroB".equals(queryString(db, "SELECT name FROM game_character WHERE id=2")),
        "HeroB name unchanged after no-ticket rejection");

    // 2. Empty packet -> Result != 0, AlterationName == ""
    Map<String, Object> emptyRes =
        dispatchDecode(db, newSession("accA", 1), P12InventoryTransformService.OP_REQUEST_RENAME,
            new byte[0]);
    check(((Number) emptyRes.get("Result")).intValue() != 0, "empty rename packet rejected");
    check("".equals(emptyRes.get("AlterationName")), "empty rename packet returns empty name");
    check(ticketCount(db, 1, P12TownConvenienceService.RENAME_TICKET_UNBIND) == 1,
        "empty rename packet does not consume ticket");

    // 3. Duplicate active name ("HeroB") -> rejected, ticket untouched
    Map<String, Object> dupRes =
        dispatchDecode(db, newSession("accA", 1), P12InventoryTransformService.OP_REQUEST_RENAME,
            renamePacketBody("HeroB"));
    check(((Number) dupRes.get("Result")).intValue() != 0, "duplicate name rejected");
    check("HeroB".equals(dupRes.get("AlterationName")), "duplicate name echoes requested name");
    check(ticketCount(db, 1, P12TownConvenienceService.RENAME_TICKET_UNBIND) == 1,
        "duplicate name does not consume ticket");
    check("剑魔02".equals(queryString(db, "SELECT name FROM game_character WHERE id=1")),
        "character 1 name unchanged after duplicate rejection");

    // 4. Invalid chars / spaces / punctuation / too short -> rejected, ticket untouched
    for (String bad : List.of("Bad Name!", "A", "Bad_Name", "AdminHero", "TooLongCharacterName123")) {
      Map<String, Object> badRes =
          dispatchDecode(db, newSession("accA", 1), P12InventoryTransformService.OP_REQUEST_RENAME,
              renamePacketBody(bad));
      check(((Number) badRes.get("Result")).intValue() != 0, "invalid name rejected: " + bad);
      check(bad.equals(badRes.get("AlterationName")), "invalid name echoes requested: " + bad);
    }
    check(ticketCount(db, 1, P12TownConvenienceService.RENAME_TICKET_UNBIND) == 1,
        "invalid names do not consume ticket");

    // 5. NPC name collision -> rejected, ticket untouched
    Map<String, Object> npcRes =
        dispatchDecode(db, newSession("accA", 1), P12InventoryTransformService.OP_REQUEST_RENAME,
            renamePacketBody("风狐导师"));
    check(((Number) npcRes.get("Result")).intValue() != 0, "NPC name collision rejected");
    check(ticketCount(db, 1, P12TownConvenienceService.RENAME_TICKET_UNBIND) == 1,
        "NPC collision does not consume ticket");

    // 6. Pending trade session -> rejected, ticket & names untouched
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(
          "INSERT INTO trade_sessions(trade_id,initiator_id,partner_id,target_name,status,"
              + "first_confirmer_id,version,created_at,updated_at,offer_updated_ms) "
              + "VALUES('tr-pending-1', 1, 2, 'HeroB', 'PENDING', 0, 1, 1000, 1000, 1000)");
    }
    Map<String, Object> tradeRes =
        dispatchDecode(db, newSession("accA", 1), P12InventoryTransformService.OP_REQUEST_RENAME,
            renamePacketBody("BlockedByTrade"));
    check(((Number) tradeRes.get("Result")).intValue() != 0, "pending trade blocks rename");
    check(ticketCount(db, 1, P12TownConvenienceService.RENAME_TICKET_UNBIND) == 1,
        "pending trade does not consume ticket");
    check("剑魔02".equals(queryString(db, "SELECT name FROM game_character WHERE id=1")),
        "character 1 name unchanged during pending trade");
    check("剑魔02".equals(queryString(db,
        "SELECT target_name FROM p12_friend_relation WHERE character_id=2")),
        "friend target_name unchanged during pending trade");
  }

  private static void testEquipGivenNameSessionGateAndFailClosedDefault(Database db) throws Exception {
    clearEquipGivenNameCostProps();
    // 1. 非城镇或死亡在线会话被 isOnlineTownAlive 门禁拒绝且零写入
    EmbeddedChannel notInTownCh = new EmbeddedChannel();
    EmbeddedChannel deadInTownCh = new EmbeddedChannel();
    EmbeddedChannel aliveInTownCh = new EmbeddedChannel();
    try {
      Session notInTown = newOnlineSession("accA", 1, notInTownCh, false, 100.0);
      Map<String, Object> notTownRes =
          dispatchDecode(db, notInTown, P12InventoryTransformService.OP_CHANGE_EQUIP_NAME,
              equipGivenNameBody(7701, "越界刻名"));
      check(((Number) notTownRes.get("Result")).intValue() != 0, "non-town online 0xF0A6 rejected");
      check(((Number) notTownRes.get("Serial")).intValue() == 0, "non-town 0xF0A6 Serial == 0");
      check("".equals(notTownRes.get("GivenName")), "non-town 0xF0A6 GivenName == empty");

      Session deadInTown = newOnlineSession("accA", 1, deadInTownCh, true, 0.0);
      Map<String, Object> deadRes =
          dispatchDecode(db, deadInTown, P12InventoryTransformService.OP_CHANGE_EQUIP_NAME,
              equipGivenNameBody(7701, "死亡刻名"));
      check(((Number) deadRes.get("Result")).intValue() != 0, "dead online 0xF0A6 rejected");
      check(((Number) deadRes.get("Serial")).intValue() == 0, "dead 0xF0A6 Serial == 0");
      check("".equals(deadRes.get("GivenName")), "dead 0xF0A6 GivenName == empty");

      // 2. 默认未确认原版刻名成本配置时，在线城镇存活合法请求必须 fail-closed 拒绝且零写入
      Session aliveInTown = newOnlineSession("accA", 1, aliveInTownCh, true, 100.0);
      Map<String, Object> unverifiedRes =
          dispatchDecode(db, aliveInTown, P12InventoryTransformService.OP_CHANGE_EQUIP_NAME,
              equipGivenNameBody(7701, "免费刻名禁止"));
      check(((Number) unverifiedRes.get("Result")).intValue() != 0,
          "default unverified cost config rejects 0xF0A6 fail-closed");
      check(((Number) unverifiedRes.get("Serial")).intValue() == 0,
          "unverified cost 0xF0A6 Serial == 0");
      check("".equals(unverifiedRes.get("GivenName")),
          "unverified cost 0xF0A6 GivenName == empty");
      check(queryInt(db,
          "SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name='p12_equipment_given_name'")
          == 0, "fail-closed unverified 0xF0A6 writes zero schema or rows");
    } finally {
      notInTownCh.finishAndReleaseAll();
      deadInTownCh.finishAndReleaseAll();
      aliveInTownCh.finishAndReleaseAll();
    }
  }

  private static void testEquipGivenNamePersistenceAndAppearance(Database db) throws Exception {
    // 注入测试用原版消耗配置（1 张测试刻名道具 + 250 金币）验证原子扣费与持久化
    EmbeddedChannel townCh = new EmbeddedChannel();
    setEquipGivenNameCostProps("Test_Equip_GivenName_Scroll", 1, 250L);
    try {
      Session sessionA = newOnlineSession("accA", 1, townCh, true, 100.0);
      int scrollsBefore = ticketCount(db, 1, "Test_Equip_GivenName_Scroll");
      long goldBefore = queryLong(db, "SELECT gold FROM game_character WHERE id=1");

      // 1. Engrave bag item serial 7701
      Map<String, Object> bagRes =
          dispatchDecode(db, sessionA, P12InventoryTransformService.OP_CHANGE_EQUIP_NAME,
              equipGivenNameBody(7701, "破晓之刃"));
      check(((Number) bagRes.get("Result")).intValue() == 0, "bag equip given name Result == 0");
      check(((Number) bagRes.get("Serial")).intValue() == 7701, "bag equip Serial == 7701 (not characterId)");
      check("破晓之刃".equals(bagRes.get("GivenName")), "bag equip GivenName == 破晓之刃");
      check(ticketCount(db, 1, "Test_Equip_GivenName_Scroll") == scrollsBefore - 1,
          "engraving bag item deducts 1 cost item");
      check(queryLong(db, "SELECT gold FROM game_character WHERE id=1") == goldBefore - 250L,
          "engraving bag item deducts 250 gold");

      // 2. Engrave worn avatar item serial 7702
      Map<String, Object> wornRes =
          dispatchDecode(db, sessionA, P12InventoryTransformService.OP_CHANGE_EQUIP_NAME,
              equipGivenNameBody(7702, "星耀皇冠"));
      check(((Number) wornRes.get("Result")).intValue() == 0, "worn equip given name Result == 0");
      check(((Number) wornRes.get("Serial")).intValue() == 7702, "worn equip Serial == 7702");
      check("星耀皇冠".equals(wornRes.get("GivenName")), "worn equip GivenName == 星耀皇冠");
      check(ticketCount(db, 1, "Test_Equip_GivenName_Scroll") == scrollsBefore - 2,
          "engraving worn item deducts 1 more cost item");
      check(queryLong(db, "SELECT gold FROM game_character WHERE id=1") == goldBefore - 500L,
          "engraving worn item deducts 250 more gold");

      // 3. Re-read from p12_equipment_given_name via fresh connection and verify CharacterAppearanceService.snapshot
      try (Connection conn = db.open()) {
        Map<Long, String> loaded = P12TownConvenienceService.loadEquipGivenNames(conn, 1L);
        check("破晓之刃".equals(loaded.get(7701L)), "persisted bag given name reloaded");
        check("星耀皇冠".equals(loaded.get(7702L)), "persisted worn given name reloaded");
      }

      CharacterAppearanceService appearance = new CharacterAppearanceService();
      CharacterAppearanceService.AppearanceSnapshot snap = appearance.snapshot(db, 1L);
      check(snap.displayedParts().size() == 1, "appearance snapshot contains 1 worn part");
      CharacterAppearanceService.DisplayedPart part = snap.displayedParts().get(0);
      check("星耀皇冠".equals(part.givenName()), "DisplayedPart.givenName == 星耀皇冠");
      @SuppressWarnings("unchecked")
      Map<String, Object> renderVal = (Map<String, Object>) part.toRenderInfoEntry().get("Value");
      check("星耀皇冠".equals(renderVal.get("GivenName")),
          "DisplayedPart.toRenderInfoEntry().Value.GivenName == 星耀皇冠");
    } finally {
      clearEquipGivenNameCostProps();
      townCh.finishAndReleaseAll();
    }
  }

  private static void testEquipGivenNameRejectionsAndRollback(Database db) throws Exception {
    setEquipGivenNameCostProps("Test_Equip_GivenName_Scroll", 1, 250L);
    try {
      Session sessionA = newSession("accA", 1);
      int rowsBefore = queryInt(db, "SELECT COUNT(*) FROM p12_equipment_given_name");
      int scrollsBefore = ticketCount(db, 1, "Test_Equip_GivenName_Scroll");
      long goldBefore = queryLong(db, "SELECT gold FROM game_character WHERE id=1");

      // 1. Empty packet
      Map<String, Object> emptyRes =
          dispatchDecode(db, sessionA, P12InventoryTransformService.OP_CHANGE_EQUIP_NAME, new byte[0]);
      check(((Number) emptyRes.get("Result")).intValue() != 0, "empty 0xF0A6 rejected");
      check(((Number) emptyRes.get("Serial")).intValue() == 0, "empty 0xF0A6 Serial == 0");
      check("".equals(emptyRes.get("GivenName")), "empty 0xF0A6 GivenName == empty");

      // 2. Foreign character's item serial (8801 belongs to character 2)
      Map<String, Object> foreignRes =
          dispatchDecode(db, sessionA, P12InventoryTransformService.OP_CHANGE_EQUIP_NAME,
              equipGivenNameBody(8801, "偷刻装备"));
      check(((Number) foreignRes.get("Result")).intValue() != 0, "foreign equip serial rejected");

      // 3. Non-existent serial
      Map<String, Object> missingRes =
          dispatchDecode(db, sessionA, P12InventoryTransformService.OP_CHANGE_EQUIP_NAME,
              equipGivenNameBody(99999, "不存在装备"));
      check(((Number) missingRes.get("Result")).intValue() != 0, "non-existent equip serial rejected");

      // 4. Invalid given name characters (spaces/punctuation)
      Map<String, Object> badNameRes =
          dispatchDecode(db, sessionA, P12InventoryTransformService.OP_CHANGE_EQUIP_NAME,
              equipGivenNameBody(7701, "Bad Name!"));
      check(((Number) badNameRes.get("Result")).intValue() != 0, "invalid equip given name rejected");

      // 5. Malformed truncated packet
      Map<String, Object> malformedRes =
          dispatchDecode(db, sessionA, P12InventoryTransformService.OP_CHANGE_EQUIP_NAME,
              new byte[] {1, 2, 3, 4, 5});
      check(((Number) malformedRes.get("Result")).intValue() != 0, "malformed 0xF0A6 rejected");

      // 6. Non-equippable consumable item (serial 7703) rejected by ItemInfo without cost deduction
      Map<String, Object> consumeRes =
          dispatchDecode(db, sessionA, P12InventoryTransformService.OP_CHANGE_EQUIP_NAME,
              equipGivenNameBody(7703, "药水不能刻名"));
      check(((Number) consumeRes.get("Result")).intValue() != 0,
          "non-equippable consumable rejected by ItemInfo");

      // 7. 64-bit serial with item_serial_hi != 0 (serial 7704) explicitly rejected without cost deduction
      Map<String, Object> hiSerialRes =
          dispatchDecode(db, sessionA, P12InventoryTransformService.OP_CHANGE_EQUIP_NAME,
              equipGivenNameBody(7704, "高位序号拒绝"));
      check(((Number) hiSerialRes.get("Result")).intValue() != 0,
          "item_serial_hi != 0 explicitly rejected");

      // 8. Insufficient gold triggers full rollback (cost item untouched, given name untouched)
      setEquipGivenNameCostProps("Test_Equip_GivenName_Scroll", 1, 999999L);
      Map<String, Object> poorGoldRes =
          dispatchDecode(db, sessionA, P12InventoryTransformService.OP_CHANGE_EQUIP_NAME,
              equipGivenNameBody(7701, "金币不足回滚"));
      check(((Number) poorGoldRes.get("Result")).intValue() != 0,
          "insufficient gold rejected");
      check(ticketCount(db, 1, "Test_Equip_GivenName_Scroll") == scrollsBefore,
          "insufficient gold rolled back cost item deduction");

      // 9. Insufficient cost item triggers full rollback (gold untouched, given name untouched)
      setEquipGivenNameCostProps("Test_Equip_GivenName_Scroll", 99, 100L);
      Map<String, Object> poorItemRes =
          dispatchDecode(db, sessionA, P12InventoryTransformService.OP_CHANGE_EQUIP_NAME,
              equipGivenNameBody(7701, "道具不足回滚"));
      check(((Number) poorItemRes.get("Result")).intValue() != 0,
          "insufficient cost item rejected");

      int rowsAfter = queryInt(db, "SELECT COUNT(*) FROM p12_equipment_given_name");
      check(rowsAfter == rowsBefore, "rejected 0xF0A6 calls wrote zero dirty rows");
      check(ticketCount(db, 1, "Test_Equip_GivenName_Scroll") == scrollsBefore,
          "rejected 0xF0A6 calls kept cost item count intact");
      check(queryLong(db, "SELECT gold FROM game_character WHERE id=1") == goldBefore,
          "rejected 0xF0A6 calls kept gold intact");
      check("破晓之刃".equals(queryString(db,
          "SELECT given_name FROM p12_equipment_given_name WHERE character_id=1 AND item_serial=7701")),
          "existing given name intact after rejected calls");
    } finally {
      clearEquipGivenNameCostProps();
    }
  }

  private static void testEquipGivenNameOrphanCleanup(Database db) throws Exception {
    P12WaveStateDao dao = new P12WaveStateDao(db);
    // 1. InventoryActionDao.deleteItemAuxRowsInTx removes p12_equipment_given_name for serial 7701 (row 201)
    dao.runAtomic(
        true,
        conn -> {
          InventoryActionDao.deleteItemAuxRowsInTx(conn, 1L, 201L);
          try (PreparedStatement ps =
              conn.prepareStatement("DELETE FROM character_inventory WHERE id = 201 AND character_id = 1")) {
            ps.executeUpdate();
          }
          return null;
        });
    check(queryInt(db,
        "SELECT COUNT(*) FROM p12_equipment_given_name WHERE character_id=1 AND item_serial=7701") == 0,
        "InventoryActionDao.deleteItemAuxRowsInTx cleaned serial 7701 given name");

    // 2. Direct DELETE FROM character_inventory (simulating trade/auction/bank/disassemble) triggers SQLite AFTER DELETE cleanup for serial 7702 (row 202)
    dao.runAtomic(
        true,
        conn -> {
          try (PreparedStatement ps =
              conn.prepareStatement("DELETE FROM character_inventory WHERE id = 202 AND character_id = 1")) {
            ps.executeUpdate();
          }
          return null;
        });
    check(queryInt(db,
        "SELECT COUNT(*) FROM p12_equipment_given_name WHERE character_id=1 AND item_serial=7702") == 0,
        "SQLite AFTER DELETE trigger cleaned serial 7702 given name on direct DELETE");

    // 3. InventoryActionDao.consumeInventoryStackInTx cleans pre-existing orphan rows for character 1
    dao.runAtomic(
        true,
        conn -> {
          try (Statement st = conn.createStatement()) {
            st.execute(
                "INSERT INTO p12_equipment_given_name(character_id, item_serial, given_name, updated_at) "
                    + "VALUES(1, 55555, '残留孤儿刻名', 1000)");
            st.execute(
                "INSERT INTO character_inventory(id, character_id, slot_key, slot_index, item_serial, item_serial_hi, item_id, item_row_id, stack_count, equipped, tab) "
                    + "VALUES(299, 1, 29, 9, 7799, 0, 'Test_Equip_GivenName_Scroll', 203, 1, 0, 1)");
          }
          InventoryActionDao.consumeInventoryStackInTx(conn, 1, 1, 9, 1);
          return null;
        });
    check(queryInt(db,
        "SELECT COUNT(*) FROM p12_equipment_given_name WHERE character_id=1 AND item_serial=55555") == 0,
        "InventoryActionDao.cleanupInventoryAuxTablesInTx swept orphan given name row");
  }

  private static void seedSchemaAndFixtures(Database db) throws Exception {
    P12WaveStateDao dao = new P12WaveStateDao(db);
    dao.runAtomic(
        true,
        conn -> {
          P12FriendMentorService.ensureMentorSchema(conn);
          try (Statement st = conn.createStatement()) {
            st.execute(
                "CREATE TABLE IF NOT EXISTS account ("
                    + "id INTEGER PRIMARY KEY AUTOINCREMENT, login TEXT NOT NULL UNIQUE, "
                    + "password_hash TEXT NOT NULL)");
            st.execute(
                "CREATE TABLE IF NOT EXISTS game_character ("
                    + "id INTEGER PRIMARY KEY AUTOINCREMENT, account_id INTEGER NOT NULL, "
                    + "slot_index INTEGER NOT NULL, name TEXT NOT NULL, class_id INTEGER NOT NULL, "
                    + "level INTEGER NOT NULL DEFAULT 1, exp INTEGER NOT NULL DEFAULT 0, "
                    + "gold INTEGER NOT NULL DEFAULT 0, dia INTEGER NOT NULL DEFAULT 0, "
                    + "part_head INTEGER DEFAULT 0, part_upper INTEGER DEFAULT 0, part_lower INTEGER DEFAULT 0, "
                    + "part_hand INTEGER DEFAULT 0, part_foot INTEGER DEFAULT 0, part_face INTEGER DEFAULT 0, "
                    + "part_eye INTEGER DEFAULT 0, color_head INTEGER DEFAULT 0, color_upper INTEGER DEFAULT 0, "
                    + "color_lower INTEGER DEFAULT 0, color_hand INTEGER DEFAULT 0, color_foot INTEGER DEFAULT 0, "
                    + "color_face INTEGER DEFAULT 0, color_eye INTEGER DEFAULT 0, "
                    + "created_at TEXT DEFAULT CURRENT_TIMESTAMP, updated_at TEXT DEFAULT CURRENT_TIMESTAMP, "
                    + "delete_at TEXT DEFAULT NULL)");
            st.execute(
                "CREATE TABLE IF NOT EXISTS character_inventory ("
                    + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, "
                    + "slot_key INTEGER NOT NULL, slot_index INTEGER NOT NULL, "
                    + "item_serial INTEGER NOT NULL, item_serial_hi INTEGER DEFAULT 0, "
                    + "item_id TEXT NOT NULL, item_row_id INTEGER DEFAULT 0, "
                    + "grade TEXT DEFAULT 'LOW', durability REAL DEFAULT 100, "
                    + "stack_count INTEGER DEFAULT 1, equipped INTEGER DEFAULT 0, "
                    + "enhance_level INTEGER NOT NULL DEFAULT 0, tab INTEGER NOT NULL DEFAULT 0)");
            st.execute(
                "CREATE TABLE IF NOT EXISTS trade_sessions ("
                    + "trade_id TEXT PRIMARY KEY, initiator_id INTEGER NOT NULL, "
                    + "partner_id INTEGER NOT NULL, target_name TEXT NOT NULL, "
                    + "status TEXT NOT NULL, first_confirmer_id INTEGER NOT NULL DEFAULT 0, "
                    + "version INTEGER NOT NULL DEFAULT 1, created_at INTEGER NOT NULL, "
                    + "updated_at INTEGER NOT NULL, offer_updated_ms INTEGER NOT NULL DEFAULT 0)");
            st.execute(
                "CREATE TABLE IF NOT EXISTS FixedNpcInfo (row_id INTEGER PRIMARY KEY, Id TEXT, Name_cn TEXT)");
            st.execute(
                "CREATE TABLE IF NOT EXISTS rank_dps_record ("
                    + "character_id INTEGER PRIMARY KEY, player_name TEXT NOT NULL)");
            st.execute(
                "CREATE TABLE IF NOT EXISTS p12_activity_rank ("
                    + "activity_id INTEGER NOT NULL, character_id INTEGER NOT NULL, "
                    + "actor_name TEXT NOT NULL, score INTEGER NOT NULL DEFAULT 0, "
                    + "updated_at INTEGER NOT NULL, PRIMARY KEY(activity_id, character_id))");
            st.execute(
                "CREATE TABLE IF NOT EXISTS ItemInfo ("
                    + "row_id INTEGER PRIMARY KEY, Id TEXT NOT NULL, "
                    + "InventoryTab TEXT DEFAULT '', "
                    + "EquipInfo_EquipPart TEXT DEFAULT '', "
                    + "EquipInfo_PetInfoId TEXT DEFAULT '', "
                    + "EquipInfo_EquipmentSetInfoId TEXT DEFAULT '', "
                    + "EquipInfo_Status_key TEXT DEFAULT '', "
                    + "EquipInfo_Status_value TEXT DEFAULT '')");
            st.execute(
                "CREATE TABLE IF NOT EXISTS p3_worn ("
                    + "character_id INTEGER NOT NULL, tab INTEGER NOT NULL, slot INTEGER NOT NULL, "
                    + "instance INTEGER NOT NULL, visible INTEGER NOT NULL DEFAULT 1, "
                    + "PRIMARY KEY(character_id, tab, slot))");
            st.execute(
                "CREATE TABLE IF NOT EXISTS p3_dye ("
                    + "instance INTEGER NOT NULL, channel INTEGER NOT NULL, color INTEGER NOT NULL, "
                    + "PRIMARY KEY(instance, channel))");
            st.execute(
                "CREATE TABLE IF NOT EXISTS p4_avatar_visibility ("
                    + "character_id INTEGER NOT NULL, tab INTEGER NOT NULL, slot INTEGER NOT NULL, "
                    + "visible INTEGER NOT NULL, PRIMARY KEY(character_id, tab, slot))");
            st.execute(
                "CREATE TABLE IF NOT EXISTS p4_hidden_equipment ("
                    + "character_id INTEGER NOT NULL, selector INTEGER NOT NULL, hidden INTEGER NOT NULL, "
                    + "PRIMARY KEY(character_id, selector))");

            st.execute("INSERT INTO account(id, login, password_hash) VALUES(1, 'accA', 'h1')");
            st.execute("INSERT INTO account(id, login, password_hash) VALUES(2, 'accB', 'h2')");
            st.execute(
                "INSERT INTO game_character(id, account_id, slot_index, name, class_id, level, exp, gold, dia) "
                    + "VALUES(1, 1, 0, 'OldHeroA', 1, 60, 0, 1000, 0)");
            st.execute(
                "INSERT INTO game_character(id, account_id, slot_index, name, class_id, level, exp, gold, dia) "
                    + "VALUES(2, 2, 0, 'HeroB', 1, 60, 0, 1000, 0)");
            st.execute("INSERT INTO FixedNpcInfo(row_id, Id, Name_cn) VALUES(1, 'NPC_FOX', '风狐导师')");

            // Friend relation pointing from character 2 -> OldHeroA
            st.execute(
                "INSERT INTO p12_friend_relation(character_id, target_name, relation_type, memo, updated_at) "
                    + "VALUES(2, 'OldHeroA', 'FRIEND', 'buddy', 1000)");
            // Mentor registration for character 1
            st.execute(
                "INSERT INTO p12_mentor_registration(character_id, actor_name, time_type, title, message, active, updated_at) "
                    + "VALUES(1, 'OldHeroA', 0, 'Mentor', 'hi', 1, 1000)");
            st.execute("INSERT INTO rank_dps_record(character_id, player_name) VALUES(1, 'OldHeroA')");
            st.execute(
                "INSERT INTO p12_activity_rank(activity_id, character_id, actor_name, score, updated_at) "
                    + "VALUES(10, 1, 'OldHeroA', 999, 1000)");

            // Rename tickets for character 1: 1 Bind + 2 Unbind
            st.execute(
                "INSERT INTO character_inventory(id, character_id, slot_key, slot_index, item_serial, item_serial_hi, item_id, item_row_id, stack_count, equipped, tab) "
                    + "VALUES(101, 1, 10, 0, 5001, 0, 'CN_Ticket_Rename_Character_01_Bind', 1, 1, 0, 0)");
            st.execute(
                "INSERT INTO character_inventory(id, character_id, slot_key, slot_index, item_serial, item_serial_hi, item_id, item_row_id, stack_count, equipped, tab) "
                    + "VALUES(102, 1, 11, 1, 5002, 0, 'CN_Ticket_Rename_Character_01', 2, 2, 0, 0)");

            // Equipment items: bag serial 7701 (char 1), worn avatar serial 7702 (char 1), consumable serial 7703 (char 1), hi-bit serial 7704 (char 1), foreign serial 8801 (char 2)
            st.execute(
                "INSERT INTO ItemInfo(row_id, Id, InventoryTab, EquipInfo_EquipPart) "
                    + "VALUES(201, 'Wpn_DawnBlade', 'EQUIPMENT_TAB', 'MAIN_WEAPON')");
            st.execute(
                "INSERT INTO ItemInfo(row_id, Id, InventoryTab, EquipInfo_EquipPart) "
                    + "VALUES(202, 'Av_StarCrown', 'AVATAR_TAB', 'HEAD')");
            st.execute(
                "INSERT INTO ItemInfo(row_id, Id, InventoryTab, EquipInfo_EquipPart) "
                    + "VALUES(203, 'Test_Equip_GivenName_Scroll', 'CONSUME_TAB', '')");
            st.execute(
                "INSERT INTO character_inventory(id, character_id, slot_key, slot_index, item_serial, item_serial_hi, item_id, item_row_id, grade, durability, stack_count, equipped, tab) "
                    + "VALUES(201, 1, 20, 2, 7701, 0, 'Wpn_DawnBlade', 201, 'LEGEND', 100.0, 1, 0, 0)");
            st.execute(
                "INSERT INTO character_inventory(id, character_id, slot_key, slot_index, item_serial, item_serial_hi, item_id, item_row_id, grade, durability, stack_count, equipped, tab) "
                    + "VALUES(202, 1, 0, -1, 7702, 0, 'Av_StarCrown', 202, 'RARE', 100.0, 1, 1, 1)");
            st.execute(
                "INSERT INTO character_inventory(id, character_id, slot_key, slot_index, item_serial, item_serial_hi, item_id, item_row_id, grade, durability, stack_count, equipped, tab) "
                    + "VALUES(204, 1, 21, 3, 7703, 0, 'Test_Equip_GivenName_Scroll', 203, 'COMMON', 100.0, 3, 0, 1)");
            st.execute(
                "INSERT INTO character_inventory(id, character_id, slot_key, slot_index, item_serial, item_serial_hi, item_id, item_row_id, grade, durability, stack_count, equipped, tab) "
                    + "VALUES(205, 1, 22, 4, 7704, 1, 'Wpn_DawnBlade', 201, 'LEGEND', 100.0, 1, 0, 0)");
            st.execute(
                "INSERT INTO p3_worn(character_id, tab, slot, instance, visible) VALUES(1, 1, 1, 202, 1)");
            st.execute(
                "INSERT INTO character_inventory(id, character_id, slot_key, slot_index, item_serial, item_serial_hi, item_id, item_row_id, grade, durability, stack_count, equipped, tab) "
                    + "VALUES(203, 2, 20, 0, 8801, 0, 'Wpn_DawnBlade', 201, 'LEGEND', 100.0, 1, 0, 0)");
          }
          return null;
        });
  }

  private static void testOnlineTownAliveGate(Database db) throws Exception {
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session nonTown = newOnlineSession("accPeer", 1, channel, false, 100.0);
      Map<String, Object> nonTownRes =
          dispatchDecode(db, nonTown, P12InventoryTransformService.OP_REQUEST_RENAME,
              renamePacketBody("BlockedTown"));
      check(((Number) nonTownRes.get("Result")).intValue() != 0,
          "online non-town session rejected for 0x9479");
      check("".equals(nonTownRes.get("AlterationName")),
          "online non-town session returns empty AlterationName");
      check(ticketCount(db, 1, P12TownConvenienceService.RENAME_TICKET_UNBIND) == 3,
          "online non-town rejection does not consume ticket");
      check("acc_peer".equals(queryString(db, "SELECT name FROM game_character WHERE id=1")),
          "online non-town rejection leaves name unchanged");

      Session deadTown = newOnlineSession("accPeer", 1, channel, true, 0.0);
      Map<String, Object> deadRes =
          dispatchDecode(db, deadTown, P12InventoryTransformService.OP_REQUEST_RENAME,
              renamePacketBody("BlockedDead"));
      check(((Number) deadRes.get("Result")).intValue() != 0,
          "online dead session rejected for 0x9479");
      check("".equals(deadRes.get("AlterationName")),
          "online dead session returns empty AlterationName");
      check(ticketCount(db, 1, P12TownConvenienceService.RENAME_TICKET_UNBIND) == 3,
          "online dead rejection does not consume ticket");
      check("acc_peer".equals(queryString(db, "SELECT name FROM game_character WHERE id=1")),
          "online dead rejection leaves name unchanged");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void testBestFriendIsolationAndFullTableSync(Database db) throws Exception {
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session aliveTown = newOnlineSession("accPeer", 1, channel, true, 100.0);
      Map<String, Object> res =
          dispatchDecode(db, aliveTown, P12InventoryTransformService.OP_REQUEST_RENAME,
              renamePacketBody("NewHero"));
      check(((Number) res.get("Result")).intValue() == 0,
          "online alive town session rename Result == 0");
      check("NewHero".equals(res.get("AlterationName")),
          "online alive town session AlterationName == NewHero");
    } finally {
      channel.finishAndReleaseAll();
    }

    check(ticketCount(db, 1, P12TownConvenienceService.RENAME_TICKET_UNBIND) == 2,
        "full-sync rename decrements ticket from 3 to 2");
    check("NewHero".equals(queryString(db, "SELECT name FROM game_character WHERE id=1")),
        "full-sync game_character.name updated to NewHero");

    // BEST_FRIEND row storing account.login ('acc_peer') must remain untouched, while FRIEND updates.
    check("acc_peer".equals(queryString(db,
        "SELECT target_name FROM p12_friend_relation WHERE character_id=3 AND relation_type='BEST_FRIEND'")),
        "BEST_FRIEND target_name remains acc_peer");
    check(queryInt(db,
        "SELECT COUNT(*) FROM p12_friend_relation WHERE character_id=3 AND relation_type='BEST_FRIEND'") == 1,
        "BEST_FRIEND row count unchanged");
    check("NewHero".equals(queryString(db,
        "SELECT target_name FROM p12_friend_relation WHERE character_id=2 AND relation_type='FRIEND'")),
        "FRIEND target_name updated to NewHero");
    check(queryInt(db,
        "SELECT COUNT(*) FROM p12_friend_relation WHERE character_id=4 AND relation_type='FRIEND'") == 1,
        "duplicate FRIEND row deduplicated cleanly");

    // Verify all 19 newly synchronized business tables.
    check("NewHero".equals(queryString(db, "SELECT player_name FROM pvp_player_rating WHERE character_id=1")),
        "pvp_player_rating.player_name synced");
    check("NewHero".equals(queryString(db, "SELECT player_name FROM pvp_match_queue WHERE character_id=1")),
        "pvp_match_queue.player_name synced");
    check("NewHero".equals(queryString(db, "SELECT player_name FROM pvp_room_member WHERE character_id=1")),
        "pvp_room_member.player_name synced");
    check("NewHero".equals(queryString(db, "SELECT inviter_name FROM pvp_room_invite WHERE invite_id=1")),
        "pvp_room_invite.inviter_name synced");
    check("NewHero".equals(queryString(db, "SELECT target_name FROM pvp_room_invite WHERE invite_id=2")),
        "pvp_room_invite.target_name synced");
    check("NewHero".equals(queryString(db, "SELECT player_name FROM pvp_room_watcher WHERE character_id=1")),
        "pvp_room_watcher.player_name synced");
    check("NewHero".equals(queryString(db, "SELECT player_name FROM pvp_tournament_entry WHERE character_id=1")),
        "pvp_tournament_entry.player_name synced");
    check("NewHero".equals(queryString(db, "SELECT winner_player_name FROM pvp_tournament_schedule WHERE season_id=1")),
        "pvp_tournament_schedule.winner_player_name synced");
    check("NewHero".equals(queryString(db, "SELECT red_player_name FROM pvp_tournament_match WHERE match_id=1")),
        "pvp_tournament_match.red_player_name synced");
    check("NewHero".equals(queryString(db, "SELECT winner_player_name FROM pvp_tournament_match WHERE match_id=1")),
        "pvp_tournament_match.winner_player_name synced");
    check("NewHero".equals(queryString(db, "SELECT blue_player_name FROM pvp_tournament_match WHERE match_id=2")),
        "pvp_tournament_match.blue_player_name synced");
    check("NewHero".equals(queryString(db, "SELECT player_name FROM pvp_guild_siege_entry WHERE character_id=1")),
        "pvp_guild_siege_entry.player_name synced");
    check("NewHero".equals(queryString(db, "SELECT finish_player_name FROM wb_instances WHERE instance_id=1")),
        "wb_instances.finish_player_name synced");
    check("NewHero".equals(queryString(db, "SELECT player_name FROM wb_damage_log WHERE character_id=1")),
        "wb_damage_log.player_name synced");
    check("NewHero".equals(queryString(db, "SELECT player_name FROM raid_member WHERE character_id=1")),
        "raid_member.player_name synced");
    check("NewHero".equals(queryString(db, "SELECT player_name FROM raid_join_requester WHERE character_id=1")),
        "raid_join_requester.player_name synced");
    check("NewHero".equals(queryString(db, "SELECT inviter_name FROM raid_join_invite WHERE inviter_id=1")),
        "raid_join_invite.inviter_name synced");
    check("NewHero".equals(queryString(db, "SELECT player_name FROM rank_vip_cash_record WHERE character_id=1")),
        "rank_vip_cash_record.player_name synced");
    check("NewHero".equals(queryString(db, "SELECT player_name FROM minigame_player WHERE character_id=1")),
        "minigame_player.player_name synced");
    check("NewHero".equals(queryString(db, "SELECT target_name FROM p12_recommend_friend WHERE target_character_id=1")),
        "p12_recommend_friend.target_name synced");
    check("NewHero".equals(queryString(db, "SELECT notice_writer FROM game_guild WHERE id=1")),
        "game_guild.notice_writer synced");
    check("NewHero".equals(queryString(db, "SELECT win_player_name FROM p12_betting_round WHERE round_id=1")),
        "p12_betting_round.win_player_name synced");
    check("NewHero".equals(queryString(db, "SELECT target_name FROM e2_user_reports WHERE reporter_id=2 AND category=1")),
        "e2_user_reports non-conflicting row synced");
    check(queryInt(db, "SELECT COUNT(*) FROM e2_user_reports WHERE reporter_id=3 AND category=2 AND target_name='NewHero'") == 1,
        "e2_user_reports duplicate conflict deduplicated without unique failure");
    check(queryInt(db, "SELECT COUNT(*) FROM e2_user_reports WHERE target_name='acc_peer'") == 0,
        "e2_user_reports has zero stale old-name rows");
  }

  private static void testConcurrentUniqueIndexConstraintRollback(Database db) throws Exception {
    int ticketsBefore = ticketCount(db, 1, P12TownConvenienceService.RENAME_TICKET_UNBIND);
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TRIGGER trg_sim_concurrent_rename BEFORE UPDATE OF name ON game_character "
              + "WHEN NEW.name = 'RaceHero' BEGIN "
              + "INSERT INTO game_character(account_id, slot_index, name, class_id, level, exp, gold, dia) "
              + "VALUES(2, 1, 'RaceHero', 1, 1, 0, 0, 0); END");
    }
    try {
      Map<String, Object> raceRes =
          dispatchDecode(db, newSession("accPeer", 1), P12InventoryTransformService.OP_REQUEST_RENAME,
              renamePacketBody("RaceHero"));
      check(((Number) raceRes.get("Result")).intValue() == 3,
          "concurrent idx_character_active_name conflict returns Result == 3 (ERR_DUPLICATE_NAME)");
      check("RaceHero".equals(raceRes.get("AlterationName")),
          "concurrent duplicate echoes requested AlterationName");
    } finally {
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute("DROP TRIGGER IF EXISTS trg_sim_concurrent_rename");
      }
    }
    check(ticketCount(db, 1, P12TownConvenienceService.RENAME_TICKET_UNBIND) == ticketsBefore,
        "concurrent unique constraint rolls back rename ticket deduction atomically");
    check("NewHero".equals(queryString(db, "SELECT name FROM game_character WHERE id=1")),
        "concurrent unique constraint leaves character name unchanged");
    check(queryInt(db, "SELECT COUNT(*) FROM game_character WHERE name='RaceHero'") == 0,
        "concurrent unique constraint rolled back trigger insert cleanly");
  }

  private static void seedFullSyncSchemaAndFixtures(Database db) throws Exception {
    P12WaveStateDao dao = new P12WaveStateDao(db);
    dao.runAtomic(
        true,
        conn -> {
          P12FriendMentorService.ensureMentorSchema(conn);
          try (Statement st = conn.createStatement()) {
            st.execute(
                "CREATE TABLE IF NOT EXISTS game_character ("
                    + "id INTEGER PRIMARY KEY AUTOINCREMENT, account_id INTEGER NOT NULL, "
                    + "slot_index INTEGER NOT NULL, name TEXT NOT NULL, class_id INTEGER NOT NULL, "
                    + "level INTEGER NOT NULL DEFAULT 1, exp INTEGER NOT NULL DEFAULT 0, "
                    + "gold INTEGER NOT NULL DEFAULT 0, dia INTEGER NOT NULL DEFAULT 0, "
                    + "updated_at TEXT DEFAULT CURRENT_TIMESTAMP, delete_at TEXT DEFAULT NULL)");
            st.execute(
                "CREATE UNIQUE INDEX IF NOT EXISTS idx_character_active_name "
                    + "ON game_character(name) WHERE delete_at IS NULL");
            st.execute(
                "CREATE TABLE IF NOT EXISTS character_inventory ("
                    + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, "
                    + "slot_key INTEGER NOT NULL, slot_index INTEGER NOT NULL, "
                    + "item_serial INTEGER NOT NULL, item_serial_hi INTEGER DEFAULT 0, "
                    + "item_id TEXT NOT NULL, item_row_id INTEGER DEFAULT 0, "
                    + "stack_count INTEGER DEFAULT 1, equipped INTEGER DEFAULT 0, tab INTEGER NOT NULL DEFAULT 0)");
            st.execute(
                "CREATE TABLE IF NOT EXISTS pvp_player_rating (season_id INTEGER NOT NULL, character_id INTEGER NOT NULL, player_name TEXT NOT NULL, PRIMARY KEY(season_id, character_id))");
            st.execute(
                "CREATE TABLE IF NOT EXISTS pvp_match_queue (character_id INTEGER PRIMARY KEY, player_name TEXT NOT NULL)");
            st.execute(
                "CREATE TABLE IF NOT EXISTS pvp_room_member (room_serial INTEGER NOT NULL, character_id INTEGER NOT NULL, player_name TEXT NOT NULL, PRIMARY KEY(room_serial, character_id))");
            st.execute(
                "CREATE TABLE IF NOT EXISTS pvp_room_invite (invite_id INTEGER PRIMARY KEY, inviter_id INTEGER NOT NULL, inviter_name TEXT NOT NULL, target_name TEXT NOT NULL)");
            st.execute(
                "CREATE TABLE IF NOT EXISTS pvp_room_watcher (room_serial INTEGER NOT NULL, character_id INTEGER NOT NULL, player_name TEXT NOT NULL, PRIMARY KEY(room_serial, character_id))");
            st.execute(
                "CREATE TABLE IF NOT EXISTS pvp_tournament_entry (season_id INTEGER NOT NULL, character_id INTEGER NOT NULL, player_name TEXT NOT NULL, PRIMARY KEY(season_id, character_id))");
            st.execute(
                "CREATE TABLE IF NOT EXISTS pvp_tournament_schedule (season_id INTEGER PRIMARY KEY, winner_character_id INTEGER NOT NULL, winner_player_name TEXT NOT NULL)");
            st.execute(
                "CREATE TABLE IF NOT EXISTS pvp_tournament_match (match_id INTEGER PRIMARY KEY, red_character_id INTEGER NOT NULL, red_player_name TEXT NOT NULL, blue_character_id INTEGER NOT NULL, blue_player_name TEXT NOT NULL, winner_character_id INTEGER NOT NULL, winner_player_name TEXT NOT NULL)");
            st.execute(
                "CREATE TABLE IF NOT EXISTS pvp_guild_siege_entry (zone_index INTEGER NOT NULL, character_id INTEGER NOT NULL, player_name TEXT NOT NULL, PRIMARY KEY(zone_index, character_id))");
            st.execute(
                "CREATE TABLE IF NOT EXISTS wb_instances (instance_id INTEGER PRIMARY KEY, finish_character_id INTEGER NOT NULL, finish_player_name TEXT NOT NULL)");
            st.execute(
                "CREATE TABLE IF NOT EXISTS wb_damage_log (instance_id INTEGER NOT NULL, character_id INTEGER NOT NULL, player_name TEXT NOT NULL, PRIMARY KEY(instance_id, character_id))");
            st.execute(
                "CREATE TABLE IF NOT EXISTS raid_member (raid_serial INTEGER NOT NULL, character_id INTEGER NOT NULL, player_name TEXT NOT NULL, PRIMARY KEY(raid_serial, character_id))");
            st.execute(
                "CREATE TABLE IF NOT EXISTS raid_join_requester (raid_serial INTEGER NOT NULL, character_id INTEGER NOT NULL, player_name TEXT NOT NULL, PRIMARY KEY(raid_serial, character_id))");
            st.execute(
                "CREATE TABLE IF NOT EXISTS raid_join_invite (raid_serial INTEGER NOT NULL, target_character_id INTEGER NOT NULL, inviter_id INTEGER NOT NULL, inviter_name TEXT NOT NULL, PRIMARY KEY(raid_serial, target_character_id))");
            st.execute(
                "CREATE TABLE IF NOT EXISTS rank_vip_cash_record (character_id INTEGER PRIMARY KEY, player_name TEXT NOT NULL)");
            st.execute(
                "CREATE TABLE IF NOT EXISTS minigame_player (match_id INTEGER NOT NULL, character_id INTEGER NOT NULL, player_name TEXT NOT NULL, PRIMARY KEY(match_id, character_id))");
            st.execute(
                "CREATE TABLE IF NOT EXISTS p12_recommend_friend (recommender_account_id INTEGER PRIMARY KEY, target_character_id INTEGER NOT NULL, target_name TEXT NOT NULL)");
            st.execute(
                "CREATE TABLE IF NOT EXISTS game_guild (id INTEGER PRIMARY KEY, guild_id TEXT NOT NULL, notice_writer TEXT NOT NULL DEFAULT '')");
            st.execute(
                "CREATE TABLE IF NOT EXISTS p12_betting_round (round_id INTEGER PRIMARY KEY, win_player_name TEXT NOT NULL DEFAULT '')");
            st.execute(
                "CREATE TABLE IF NOT EXISTS e2_user_reports (report_id INTEGER PRIMARY KEY AUTOINCREMENT, reporter_id INTEGER NOT NULL, target_name TEXT NOT NULL, category INTEGER NOT NULL, reason TEXT NOT NULL, status TEXT NOT NULL, created_at INTEGER NOT NULL, UNIQUE(reporter_id, target_name, category))");

            st.execute("INSERT INTO game_character(id, account_id, slot_index, name, class_id, level, exp, gold, dia) VALUES(1, 1, 0, 'acc_peer', 1, 60, 0, 1000, 0)");
            st.execute("INSERT INTO game_character(id, account_id, slot_index, name, class_id, level, exp, gold, dia) VALUES(2, 2, 0, 'PeerB', 1, 60, 0, 1000, 0)");
            st.execute("INSERT INTO character_inventory(id, character_id, slot_key, slot_index, item_serial, item_serial_hi, item_id, item_row_id, stack_count, equipped, tab) VALUES(1, 1, 10, 0, 6001, 0, 'CN_Ticket_Rename_Character_01', 2, 3, 0, 0)");

            st.execute("INSERT INTO p12_friend_relation(character_id, target_name, relation_type, memo, updated_at) VALUES(2, 'acc_peer', 'FRIEND', 'buddy', 1000)");
            st.execute("INSERT INTO p12_friend_relation(character_id, target_name, relation_type, memo, updated_at) VALUES(3, 'acc_peer', 'BEST_FRIEND', 'login_ref', 1000)");
            st.execute("INSERT INTO p12_friend_relation(character_id, target_name, relation_type, memo, updated_at) VALUES(4, 'acc_peer', 'FRIEND', 'dup_old', 1000)");
            st.execute("INSERT INTO p12_friend_relation(character_id, target_name, relation_type, memo, updated_at) VALUES(4, 'NewHero', 'FRIEND', 'dup_new', 1000)");

            st.execute("INSERT INTO pvp_player_rating(season_id, character_id, player_name) VALUES(1, 1, 'acc_peer')");
            st.execute("INSERT INTO pvp_match_queue(character_id, player_name) VALUES(1, 'acc_peer')");
            st.execute("INSERT INTO pvp_room_member(room_serial, character_id, player_name) VALUES(10, 1, 'acc_peer')");
            st.execute("INSERT INTO pvp_room_invite(invite_id, inviter_id, inviter_name, target_name) VALUES(1, 1, 'acc_peer', 'PeerB')");
            st.execute("INSERT INTO pvp_room_invite(invite_id, inviter_id, inviter_name, target_name) VALUES(2, 2, 'PeerB', 'acc_peer')");
            st.execute("INSERT INTO pvp_room_watcher(room_serial, character_id, player_name) VALUES(10, 1, 'acc_peer')");
            st.execute("INSERT INTO pvp_tournament_entry(season_id, character_id, player_name) VALUES(1, 1, 'acc_peer')");
            st.execute("INSERT INTO pvp_tournament_schedule(season_id, winner_character_id, winner_player_name) VALUES(1, 1, 'acc_peer')");
            st.execute("INSERT INTO pvp_tournament_match(match_id, red_character_id, red_player_name, blue_character_id, blue_player_name, winner_character_id, winner_player_name) VALUES(1, 1, 'acc_peer', 2, 'PeerB', 1, 'acc_peer')");
            st.execute("INSERT INTO pvp_tournament_match(match_id, red_character_id, red_player_name, blue_character_id, blue_player_name, winner_character_id, winner_player_name) VALUES(2, 2, 'PeerB', 1, 'acc_peer', 2, 'PeerB')");
            st.execute("INSERT INTO pvp_guild_siege_entry(zone_index, character_id, player_name) VALUES(1, 1, 'acc_peer')");
            st.execute("INSERT INTO wb_instances(instance_id, finish_character_id, finish_player_name) VALUES(1, 1, 'acc_peer')");
            st.execute("INSERT INTO wb_damage_log(instance_id, character_id, player_name) VALUES(1, 1, 'acc_peer')");
            st.execute("INSERT INTO raid_member(raid_serial, character_id, player_name) VALUES(1, 1, 'acc_peer')");
            st.execute("INSERT INTO raid_join_requester(raid_serial, character_id, player_name) VALUES(1, 1, 'acc_peer')");
            st.execute("INSERT INTO raid_join_invite(raid_serial, target_character_id, inviter_id, inviter_name) VALUES(1, 2, 1, 'acc_peer')");
            st.execute("INSERT INTO rank_vip_cash_record(character_id, player_name) VALUES(1, 'acc_peer')");
            st.execute("INSERT INTO minigame_player(match_id, character_id, player_name) VALUES(1, 1, 'acc_peer')");
            st.execute("INSERT INTO p12_recommend_friend(recommender_account_id, target_character_id, target_name) VALUES(9, 1, 'acc_peer')");
            st.execute("INSERT INTO game_guild(id, guild_id, notice_writer) VALUES(1, 'G1', 'acc_peer')");
            st.execute("INSERT INTO p12_betting_round(round_id, win_player_name) VALUES(1, 'acc_peer')");
            st.execute("INSERT INTO e2_user_reports(reporter_id, target_name, category, reason, status, created_at) VALUES(2, 'acc_peer', 1, 'spam', 'OPEN', 1000)");
            st.execute("INSERT INTO e2_user_reports(reporter_id, target_name, category, reason, status, created_at) VALUES(3, 'acc_peer', 2, 'dup_old', 'OPEN', 1000)");
            st.execute("INSERT INTO e2_user_reports(reporter_id, target_name, category, reason, status, created_at) VALUES(3, 'NewHero', 2, 'dup_new', 'OPEN', 1000)");
          }
          return null;
        });
  }

  private static Session newSession(String account, int characterId) {
    Session s = new Session("reg-" + account + "-" + characterId, null, Stage.GAME);
    s.account(account);
    s.characterId(characterId);
    s.playerSerial(1000 + characterId);
    return s;
  }

  private static Session newOnlineSession(
      String account, int characterId, EmbeddedChannel channel, boolean inTown, double hp) {
    Session s = new Session("reg-online-" + account + "-" + characterId, channel, Stage.GAME);
    s.account(account);
    s.characterId(characterId);
    s.playerSerial(1000 + characterId);
    s.villageEntry(inTown);
    s.combatPlayerHp(hp);
    return s;
  }

  private static void setEquipGivenNameCostProps(String itemId, int itemCount, long goldCost) {
    System.setProperty(P12TownConvenienceService.EQUIP_GIVEN_NAME_COST_ITEM_ID_PROP, itemId);
    System.setProperty(
        P12TownConvenienceService.EQUIP_GIVEN_NAME_COST_ITEM_COUNT_PROP,
        Integer.toString(itemCount));
    System.setProperty(
        P12TownConvenienceService.EQUIP_GIVEN_NAME_COST_GOLD_PROP, Long.toString(goldCost));
  }

  private static void clearEquipGivenNameCostProps() {
    System.clearProperty(P12TownConvenienceService.EQUIP_GIVEN_NAME_COST_ITEM_ID_PROP);
    System.clearProperty(P12TownConvenienceService.EQUIP_GIVEN_NAME_COST_ITEM_COUNT_PROP);
    System.clearProperty(P12TownConvenienceService.EQUIP_GIVEN_NAME_COST_GOLD_PROP);
  }

  private static byte[] renamePacketBody(String targetName) {
    return new PacketWriter()
        .u32(0)
        .u16(0)
        .bytes(RoleListBuilder.wstr(targetName))
        .u8(1)
        .toByteArray();
  }

  private static byte[] equipGivenNameBody(int serial, String givenName) {
    return new PacketWriter()
        .u32(serial)
        .bytes(RoleListBuilder.wstr(givenName))
        .toByteArray();
  }

  private static Map<String, Object> dispatchDecode(
      Database db, Session session, int opcode, byte[] body) {
    List<Packet> sink = new ArrayList<>();
    boolean handled = P12WaveRouter.dispatch(db, session, new Packet(opcode, body), sink::add);
    check(handled && sink.size() == 1, "dispatch produced 1 S2C reply for op=0x" + Integer.toHexString(opcode));
    return P12BinaryWireCodec.decodeReply(P12BinaryWireCodec.route(opcode), sink.get(0).body());
  }

  private static int ticketCount(Database db, int characterId, String itemId) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "SELECT COALESCE(SUM(stack_count), 0) FROM character_inventory "
                    + "WHERE character_id=? AND equipped=0 AND item_id=?")) {
      ps.setInt(1, characterId);
      ps.setString(2, itemId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static String queryString(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(sql)) {
      return rs.next() ? rs.getString(1) : "";
    }
  }

  private static int queryInt(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(sql)) {
      return rs.next() ? rs.getInt(1) : 0;
    }
  }

  private static long queryLong(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(sql)) {
      return rs.next() ? rs.getLong(1) : 0L;
    }
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAILED: " + message);
    }
    assertions++;
  }

  private static void deleteTree(Path root) throws Exception {
    if (Files.notExists(root)) {
      return;
    }
    try (var walk = Files.walk(root)) {
      for (Path p : walk.sorted((a, b) -> b.compareTo(a)).toList()) {
        Files.deleteIfExists(p);
      }
    }
  }

  @SuppressWarnings("unchecked")
  private static void testSceneWardrobeAndConditionalGivenNameRendering(Path tmpDir)
      throws Exception {
    Path renderDbPath = tmpDir.resolve("scene-render.db");
    try (Database setupDb = new Database(renderDbPath.toString())) {
      setupDb.applySchema();
      try (Connection conn = setupDb.open(); Statement st = conn.createStatement()) {
        st.execute(
            "CREATE TABLE IF NOT EXISTS role_protocol_actor_status_default ("
                + "status_key TEXT PRIMARY KEY, status_type TEXT NOT NULL, value TEXT NOT NULL)");
        st.execute(
            "CREATE TABLE IF NOT EXISTS class_actor_status_default ("
                + "class_id TEXT NOT NULL, status_key TEXT NOT NULL, status_type TEXT NOT NULL, "
                + "value TEXT NOT NULL, PRIMARY KEY(class_id, status_key))");
        st.execute(
            "CREATE TABLE IF NOT EXISTS role_protocol_status_type ("
                + "status_key TEXT PRIMARY KEY, status_type TEXT NOT NULL)");
        st.execute(
            "INSERT OR REPLACE INTO role_protocol_status_type(status_key, status_type) "
                + "VALUES('MaxHp','Int64'),('MaxMp','Int')");
        st.execute(
            "CREATE TABLE IF NOT EXISTS vip_scene_step_enum ("
                + "tier TEXT PRIMARY KEY, wire_value INTEGER)");
        st.execute("INSERT OR IGNORE INTO vip_scene_step_enum VALUES('NONE', 0)");
        st.execute(
            "CREATE TABLE IF NOT EXISTS p3_dye ("
                + "instance INTEGER NOT NULL, channel INTEGER NOT NULL, color INTEGER NOT NULL, "
                + "PRIMARY KEY(instance, channel))");
        st.execute(
            "CREATE TABLE IF NOT EXISTS p12_equipment_given_name ("
                + "character_id INTEGER NOT NULL, item_serial INTEGER NOT NULL, "
                + "given_name TEXT NOT NULL, updated_at INTEGER NOT NULL, "
                + "PRIMARY KEY(character_id, item_serial))");
        st.execute(
            "INSERT INTO p12_equipment_given_name(character_id, item_serial, given_name, updated_at) "
                + "VALUES(1, 7701, '破晓之刃', 1000),(1, 7702, '星耀皇冠', 1000)");
      }
    }

    ServerConfig config = ServerConfig.load();
    Constructor<GameContext> ctor =
        GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
    ctor.setAccessible(true);
    try (Database renderDb = new Database(renderDbPath.toString());
        GameContext ctx = ctor.newInstance(config, renderDb)) {
      RoleBusinessFrames frames = new RoleBusinessFrames(ctx);
      CharacterDao.Character ch =
          new CharacterDao.Character(
              1L, 1L, 0, "剑魔02", 1, 60, 0L, 0L, 0L, new int[0], new int[0]);
      EquipmentSnapshot.Item engravedWeapon =
          new EquipmentSnapshot.Item(
              "MAIN_WEAPON", 1L, 201L, "Test_Weapon_01", 100.0, 1001, 7701L, 60, "RARE",
              100.0F, 1, Map.of(), Map.of(), 100.0F, 10, Map.of());
      EquipmentSnapshot.Item plainArmor =
          new EquipmentSnapshot.Item(
              "UPPER", 2L, 299L, "Test_Armor_01", 50.0, 1002, 7799L, 60, "RARE",
              100.0F, 1, Map.of(), Map.of(), 100.0F, 0, Map.of());
      EquipmentSnapshot equipSnap =
          new EquipmentSnapshot(
              1L,
              List.of(engravedWeapon, plainArmor),
              "rev1",
              Map.of("MAIN_WEAPON", 0, "UPPER", 1));
      RoleBusinessFrames.Snapshot snap =
          new RoleBusinessFrames.Snapshot(
              "accA",
              ch,
              equipSnap,
              "WARRIOR",
              "WARRIOR",
              "Idle",
              1001L,
              Map.of(),
              Map.of(
                  "SelectedSkillTabIndex", 0L,
                  "GameSps", List.of(),
                  "GameOverClockSps", List.of(),
                  "DisableWeaponInVillage", 0L,
                  "HiddenEquipments", List.of()),
              Map.of("CustomizingPartDatas", List.of(), "SelectedSkinColorIndex", 0L),
              Map.of("MaxHp", 1000.0, "MaxMp", 500.0),
              RoleProtocolDefaults.skillSetKeys().stream()
                  .map(k -> Map.<String, Object>of("Key", (long) k, "Value", List.of()))
                  .toList(),
              List.of(),
              RoleProtocolDefaults.etc(),
              new VipEffectsDao.Active(0, "NONE", false, Map.of()));
      RoleBusinessFrames.Scene scene =
          new RoleBusinessFrames.Scene(
              1001, 1, 1, "player", 0f, 0f, 0f, 0f, 0f, 1f, 1f, 1f, 1f, 42, true, true);

      // 1. 7641 self scene frame renders real GivenName for engraved weapon and "" for plain armor
      Packet pkt7641 = frames.scenePlayer(snap, scene);
      check(pkt7641.opcode() == 7641, "scenePlayer opcode == 7641");
      NativeWireCodec.Decoded dec7641 = RoleScenePlayerNativeCodec.decode(pkt7641.body());
      List<Map<String, Object>> renders7641 =
          (List<Map<String, Object>>) dec7641.values().get("MinimumEquipRenderInfos");
      check("破晓之刃".equals(findRenderGivenName(renders7641, 0, 0)),
          "7641 MinimumEquipRenderInfos[0,0].GivenName == 破晓之刃");
      check("".equals(findRenderGivenName(renders7641, 0, 1)),
          "7641 MinimumEquipRenderInfos[0,1].GivenName == empty for unengraved item");

      // 2. 24299 other player scene frame renders real GivenName for engraved weapon and "" for plain armor
      Packet pkt24299 = frames.otherPlayer(snap, scene);
      check(pkt24299.opcode() == 24299, "otherPlayer opcode == 24299");
      NativeWireCodec.Decoded dec24299 = RoleOtherPlayerNativeCodec.decode(pkt24299.body());
      List<Map<String, Object>> renders24299 =
          (List<Map<String, Object>>) dec24299.values().get("MinimumEquipRenderInfos");
      check("破晓之刃".equals(findRenderGivenName(renders24299, 0, 0)),
          "24299 MinimumEquipRenderInfos[0,0].GivenName == 破晓之刃");
      check("".equals(findRenderGivenName(renders24299, 0, 1)),
          "24299 MinimumEquipRenderInfos[0,1].GivenName == empty for unengraved item");

      // 3. RoleWardrobeView.withWardrobe patches both 7641 and 24299 with real wardrobe GivenName
      Class<?> wardrobeClass = Class.forName("org.jfzr.protocol.RoleListBuilder$Wardrobe");
      Constructor<?> wardrobeCtor = wardrobeClass.getDeclaredConstructor(long.class, List.class);
      wardrobeCtor.setAccessible(true);
      Phase3Gear.Worn engravedCrown =
          new Phase3Gear.Worn(
              1, 1, 202L, 102L, "Test_Avatar_Head_01", "RARE", 100.0F, 7702L, 0, true, "", "", "", "");
      Phase3Gear.Worn plainCloak =
          new Phase3Gear.Worn(
              1, 5, 298L, 102L, "Test_Avatar_Back_01", "RARE", 100.0F, 7798L, 0, true, "", "", "", "");
      Object wardrobeObj = wardrobeCtor.newInstance(1L, List.of(engravedCrown, plainCloak));
      Method withWardrobe =
          RoleListBuilder.class.getDeclaredMethod(
              "withWardrobe", GameContext.class, Map.class, int.class, byte[].class);
      withWardrobe.setAccessible(true);
      Map<String, Object> known = Map.of("剑魔02", wardrobeObj);

      byte[] patched7641 =
          (byte[]) withWardrobe.invoke(null, ctx, known, 7641, pkt7641.body());
      List<Map<String, Object>> wardRenders7641 =
          (List<Map<String, Object>>)
              RoleScenePlayerNativeCodec.decode(patched7641).values().get("MinimumEquipRenderInfos");
      check("星耀皇冠".equals(findRenderGivenName(wardRenders7641, 1, 1)),
          "RoleWardrobeView 7641 wardrobe [1,1].GivenName == 星耀皇冠");
      check("".equals(findRenderGivenName(wardRenders7641, 1, 5)),
          "RoleWardrobeView 7641 wardrobe [1,5].GivenName == empty");

      byte[] patched24299 =
          (byte[]) withWardrobe.invoke(null, ctx, known, 24299, pkt24299.body());
      List<Map<String, Object>> wardRenders24299 =
          (List<Map<String, Object>>)
              RoleOtherPlayerNativeCodec.decode(patched24299).values().get("MinimumEquipRenderInfos");
      check("星耀皇冠".equals(findRenderGivenName(wardRenders24299, 1, 1)),
          "RoleWardrobeView 24299 wardrobe [1,1].GivenName == 星耀皇冠");
      check("".equals(findRenderGivenName(wardRenders24299, 1, 5)),
          "RoleWardrobeView 24299 wardrobe [1,5].GivenName == empty");
    }

    // 4. P12ConditionalS2cCodec.minimalOtherPlayerPayload supports real GivenName and defaults to ""
    Map<String, Object> condEngraved =
        P12ConditionalS2cCodec.minimalOtherPlayerPayload(
            501, "Warrior", 8001L, "WARRIOR", "Sword_01", "霜之哀伤");
    NativeWireCodec.Decoded condDec =
        P12ConditionalS2cCodec.decodeCreateOtherPlayer(
            P12ConditionalS2cCodec.encodeCreateOtherPlayer(condEngraved).body());
    List<Map<String, Object>> condRenders =
        (List<Map<String, Object>>) condDec.values().get("MinimumEquipRenderInfos");
    check("霜之哀伤".equals(findRenderGivenName(condRenders, 0, 0)),
        "P12ConditionalS2cCodec minimalOtherPlayerPayload encodes real GivenName");

    Map<String, Object> condDefault =
        P12ConditionalS2cCodec.minimalOtherPlayerPayload(
            502, "Warrior2", 8002L, "WARRIOR", "Sword_01");
    NativeWireCodec.Decoded condDefDec =
        P12ConditionalS2cCodec.decodeCreateOtherPlayer(
            P12ConditionalS2cCodec.encodeCreateOtherPlayer(condDefault).body());
    List<Map<String, Object>> condDefRenders =
        (List<Map<String, Object>>) condDefDec.values().get("MinimumEquipRenderInfos");
    check("".equals(findRenderGivenName(condDefRenders, 0, 0)),
        "P12ConditionalS2cCodec 5-arg overload defaults GivenName to empty string");
  }

  @SuppressWarnings("unchecked")
  private static String findRenderGivenName(
      List<Map<String, Object>> renders, int tab, int slot) {
    for (Map<String, Object> entry : renders) {
      Map<String, Object> key = (Map<String, Object>) entry.get("Key");
      if (((Number) key.get("Tab")).intValue() == tab
          && ((Number) key.get("Slot")).intValue() == slot) {
        Map<String, Object> val = (Map<String, Object>) entry.get("Value");
        return (String) val.get("GivenName");
      }
    }
    throw new AssertionError("Missing MinimumEquipRenderInfos entry for tab=" + tab + " slot=" + slot);
  }

  private static void testAuctionEscrowPreservesGivenName(Path tmpDir) throws Exception {
    Path escrowDbPath = tmpDir.resolve("auction-escrow-given-name.db");
    try (Database db = new Database(escrowDbPath.toString())) {
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute(
            "CREATE TABLE game_character ("
                + "id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL, name TEXT NOT NULL, "
                + "gold INTEGER NOT NULL DEFAULT 100000, dia INTEGER NOT NULL DEFAULT 0, "
                + "delete_at TEXT)");
        st.execute(
            "CREATE TABLE ItemInfo ("
                + "row_id INTEGER PRIMARY KEY, Id TEXT NOT NULL, MaxStackCount TEXT NOT NULL, "
                + "InventoryTab TEXT NOT NULL, BindType TEXT NOT NULL, MarketCategory TEXT NOT NULL, "
                + "MaxPossessionLimit TEXT NOT NULL DEFAULT '0')");
        st.execute(
            "CREATE TABLE character_inventory ("
                + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, "
                + "slot_key INTEGER NOT NULL, slot_index INTEGER NOT NULL, "
                + "item_serial INTEGER NOT NULL, item_serial_hi INTEGER NOT NULL DEFAULT 0, "
                + "item_id TEXT NOT NULL, item_row_id INTEGER NOT NULL, "
                + "grade TEXT NOT NULL DEFAULT 'RARE', durability REAL NOT NULL DEFAULT 100.0, "
                + "stack_count INTEGER NOT NULL DEFAULT 1, equipped INTEGER NOT NULL DEFAULT 0, "
                + "tab INTEGER NOT NULL DEFAULT 3, enhance_level INTEGER NOT NULL DEFAULT 0, "
                + "expire_time TEXT, option_choice TEXT)");
        st.execute(
            "CREATE TABLE p9_trades ("
                + "oid INTEGER PRIMARY KEY AUTOINCREMENT, owner INTEGER NOT NULL, "
                + "item TEXT NOT NULL, qty INTEGER NOT NULL, price INTEGER NOT NULL, "
                + "expires INTEGER NOT NULL)");
        st.execute("INSERT INTO game_character(id, account_id, name, gold, dia) VALUES(1, 10, 'SellerA', 50000, 0)");
        st.execute("INSERT INTO game_character(id, account_id, name, gold, dia) VALUES(2, 20, 'BuyerB', 50000, 0)");
        st.execute(
            "INSERT INTO ItemInfo(row_id, Id, MaxStackCount, InventoryTab, BindType, MarketCategory, MaxPossessionLimit) "
                + "VALUES(501, 'Material_Test_01', '99', 'MATERIAL_TAB', 'NONE', 'MATERIAL', '0')");
        st.execute(
            "INSERT INTO character_inventory(id, character_id, slot_key, slot_index, item_serial, item_serial_hi, "
                + "item_id, item_row_id, grade, durability, stack_count, equipped, tab) "
                + "VALUES(301, 1, 0, 0, 91001, 0, 'Material_Test_01', 501, 'RARE', 100.0, 1, 0, 3)");
      }
      P12WaveStateDao dao = new P12WaveStateDao(db);
      P12TownConvenienceService.ensureEquipGivenNameSchema(dao);
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute(
            "INSERT INTO p12_equipment_given_name(character_id, item_serial, given_name, updated_at) "
                + "VALUES(1, 91001, '传说印记', 1000)");
      }

      // 1. List item into AuctionEscrow -> trigger fires on DELETE, but snapshot preserves given name
      TradeModels.runImmediate(
          db, conn -> AuctionEscrow.register(conn, 1L, 301L, 1, 500L, 9_999_999_999L));
      long oidCancel = queryLong(db, "SELECT oid FROM p9_trades");
      check(queryInt(db, "SELECT COUNT(*) FROM economy_escrow_given_name WHERE item_uid=91001") == 1,
          "AuctionEscrow.register snapshots given name into economy_escrow_given_name");

      // 2. Cancel listing -> seller recovers item and original given name
      TradeModels.runImmediate(
          db, conn -> AuctionEscrow.settle(conn, 1L, oidCancel, 1, 1_000L, true));
      check("传说印记".equals(queryString(db,
          "SELECT given_name FROM p12_equipment_given_name WHERE character_id=1 AND item_serial=91001")),
          "AuctionEscrow cancel restores p12_equipment_given_name for seller");
      check(queryInt(db, "SELECT COUNT(*) FROM economy_escrow_given_name WHERE item_uid=91001") == 0,
          "economy_escrow_given_name cleaned after cancel restore");

      // 3. Re-list and settle purchase -> buyer receives item with preserved given name
      long restoredRowId =
          queryLong(db, "SELECT id FROM character_inventory WHERE character_id=1 AND item_serial=91001");
      TradeModels.runImmediate(
          db, conn -> AuctionEscrow.register(conn, 1L, restoredRowId, 1, 500L, 9_999_999_999L));
      long oidBuy = queryLong(db, "SELECT oid FROM p9_trades");
      TradeModels.runImmediate(
          db, conn -> AuctionEscrow.settle(conn, 2L, oidBuy, 1, 1_000L, false));
      check("传说印记".equals(queryString(db,
          "SELECT given_name FROM p12_equipment_given_name WHERE character_id=2 AND item_serial=91001")),
          "AuctionEscrow purchase restores p12_equipment_given_name for buyer");
      check(queryInt(db, "SELECT COUNT(*) FROM economy_escrow_given_name WHERE item_uid=91001") == 0,
          "economy_escrow_given_name cleaned after purchase restore");
    }
  }

  private static void testCostConfigTableSchemaAndVerifiedFlow(Path tmpDir) throws Exception {
    clearEquipGivenNameCostProps();
    Path costDbPath = tmpDir.resolve("equip-given-name-cost-table.db");
    EmbeddedChannel townCh = new EmbeddedChannel();
    try (Database db = new Database(costDbPath.toString())) {
      seedSchemaAndFixtures(db);
      try (Connection conn = db.open()) {
        P12EquipGivenNamePolicy.ensureCostConfigSchema(conn);
        P12EquipGivenNamePolicy.ensureCostConfigSchema(conn);
      }
      check(queryInt(db,
          "SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name='p12_equip_given_name_cost'") == 1,
          "ensureCostConfigSchema creates p12_equip_given_name_cost idempotently");
      check(queryInt(db, "SELECT COUNT(*) FROM p12_equip_given_name_cost") == 0,
          "ensureCostConfigSchema inserts zero fabricated cost rows");

      Session sessionA = newOnlineSession("accA", 1, townCh, true, 100.0);
      long goldBefore = queryLong(db, "SELECT gold FROM game_character WHERE id=1");
      int scrollsBefore = ticketCount(db, 1, "Test_Equip_GivenName_Scroll");

      // 1. Empty table -> still fail-closed ERR_COST_UNVERIFIED (7)
      Map<String, Object> emptyTblRes =
          dispatchDecode(db, sessionA, P12InventoryTransformService.OP_CHANGE_EQUIP_NAME,
              equipGivenNameBody(7701, "未验证拒绝"));
      check(((Number) emptyTblRes.get("Result")).intValue() == 7,
          "empty p12_equip_given_name_cost returns ERR_COST_UNVERIFIED (7)");

      // 2. Unverified row (verified=0) -> still fail-closed ERR_COST_UNVERIFIED (7)
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute(
            "INSERT INTO p12_equip_given_name_cost(cost_item_id, cost_item_count, cost_gold, verified, source_note) "
                + "VALUES('Test_Equip_GivenName_Scroll', 1, 250, 0, 'unverified_draft')");
      }
      Map<String, Object> unverifiedRowRes =
          dispatchDecode(db, sessionA, P12InventoryTransformService.OP_CHANGE_EQUIP_NAME,
              equipGivenNameBody(7701, "未核验拒绝"));
      check(((Number) unverifiedRowRes.get("Result")).intValue() == 7,
          "verified=0 row still returns ERR_COST_UNVERIFIED (7)");
      check(queryLong(db, "SELECT gold FROM game_character WHERE id=1") == goldBefore,
          "verified=0 rejection deducts zero gold");
      check(ticketCount(db, 1, "Test_Equip_GivenName_Scroll") == scrollsBefore,
          "verified=0 rejection deducts zero items");

      // 3. Mark row verified=1 -> 0xF0A6 succeeds without JVM props, deducts cost, and persists given name
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute("UPDATE p12_equip_given_name_cost SET verified=1 WHERE source_note='unverified_draft'");
      }
      Map<String, Object> verifiedRes =
          dispatchDecode(db, sessionA, P12InventoryTransformService.OP_CHANGE_EQUIP_NAME,
              equipGivenNameBody(7701, "原版刻名"));
      check(((Number) verifiedRes.get("Result")).intValue() == 0,
          "verified=1 cost config allows 0xF0A6 (Result == 0)");
      check(((Number) verifiedRes.get("Serial")).intValue() == 7701,
          "verified=1 0xF0A6 Serial == 7701");
      check("原版刻名".equals(verifiedRes.get("GivenName")),
          "verified=1 0xF0A6 GivenName == 原版刻名");
      check(queryLong(db, "SELECT gold FROM game_character WHERE id=1") == goldBefore - 250L,
          "verified=1 0xF0A6 deducts 250 gold");
      check(ticketCount(db, 1, "Test_Equip_GivenName_Scroll") == scrollsBefore - 1,
          "verified=1 0xF0A6 deducts 1 scroll");
      check("原版刻名".equals(queryString(db,
          "SELECT given_name FROM p12_equipment_given_name WHERE character_id=1 AND item_serial=7701")),
          "verified=1 0xF0A6 persists given name in p12_equipment_given_name");
      P12WaveRouter.shutdownBatchEngine(db);
    } finally {
      clearEquipGivenNameCostProps();
      townCh.finishAndReleaseAll();
    }
  }
}
