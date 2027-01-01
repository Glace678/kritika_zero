// 【模块职责】端到端回归测试：角色改名(0x9479->0x36FF)扣卡、社交表同步与回滚，以及装备刻名(0xF0A6->0x12A8)持久化与外观复读。
// 【上游入口与下游输出】在隔离临时 SQLite 库中通过 P12WaveRouter 派发真实二进制包并校验数据库持久化、重登复读与 CharacterAppearanceService 外观快照。
// 【线程模型与不变量】每次运行使用独占临时目录与 Database，所有失败/非法路径必须原子回滚且零脏写。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整改名校验、扣卡顺序或刻名协议偏移后必须运行本回归测试与 P12AllWavesRegression。

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Constructor;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.GuildDao;
import org.jfzr.data.dao.InventoryActionDao;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.CharacterAppearanceService;
import org.jfzr.feature.P12FriendMentorService;
import org.jfzr.feature.P12InventoryTransformService;
import org.jfzr.feature.P12SocialService;
import org.jfzr.feature.P12TownConvenienceService;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleBusinessFrames;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;
import org.jfzr.social.community.FriendPushBridge;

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
      Path fullSyncDbPath = tmpDir.resolve("town-full-sync.db");
      try (Database fullDb = new Database(fullSyncDbPath.toString())) {
        seedFullSyncSchemaAndFixtures(fullDb);
        testOnlineTownAliveGate(fullDb);
        testBestFriendIsolationAndFullTableSync(fullDb);
        testConcurrentUniqueIndexConstraintRollback(fullDb);
        P12WaveRouter.shutdownBatchEngine(fullDb);
      }
      testOnlineRenamePostCommitBroadcast(tmpDir);
      System.out.println(
          "{\"townRenameAndEquipGivenNameAssertions\":" + assertions + ",\"status\":\"PASS\"}");
    } finally {
      deleteTree(tmpDir);
    }
  }

  private static void testBindAndUnbindRenameWithRelogin(Database db) throws Exception {
    // Character 1 ("OldHeroA") holds 1 Bind ticket + 2 Unbind tickets.
    // Verify missing optional tables (pvp_player_channel, mail_currency_meta) do not fail rename.
    check(queryInt(db,
        "SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name='pvp_player_channel'") == 0,
        "pvp_player_channel absent in minimal town.db");
    check(queryInt(db,
        "SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name='mail_currency_meta'") == 0,
        "mail_currency_meta absent in minimal town.db");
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

    // Verify the 3 newly added business tables: pvp_player_channel, trade_sessions, mail_currency_meta.
    check("NewHero".equals(queryString(db, "SELECT player_name FROM pvp_player_channel WHERE character_id=1")),
        "pvp_player_channel.player_name synced");
    check("PeerB".equals(queryString(db, "SELECT player_name FROM pvp_player_channel WHERE character_id=2")),
        "pvp_player_channel other character untouched");
    check("NewHero".equals(queryString(db, "SELECT target_name FROM trade_sessions WHERE trade_id='tr-hist-1'")),
        "trade_sessions.target_name synced by partner_id");
    check("PeerB".equals(queryString(db, "SELECT target_name FROM trade_sessions WHERE trade_id='tr-hist-2'")),
        "trade_sessions other partner untouched");
    check("NewHero".equals(queryString(db, "SELECT sender_name FROM mail_currency_meta WHERE mail_id=101")),
        "mail_currency_meta.sender_name synced by sender_id");
    check("冒险者协会".equals(queryString(db, "SELECT sender_name FROM mail_currency_meta WHERE mail_id=102")),
        "mail_currency_meta system sender_id=0 untouched");

    // Audit log tables must NEVER be rewritten.
    check("acc_peer".equals(queryString(db, "SELECT sender_name FROM chat_audit_log WHERE id=1")),
        "chat_audit_log.sender_name preserved untouched");
    check("acc_peer".equals(queryString(db, "SELECT target_name FROM chat_audit_log WHERE id=2")),
        "chat_audit_log.target_name preserved untouched");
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
            st.execute(
                "CREATE TABLE IF NOT EXISTS pvp_player_channel (character_id INTEGER PRIMARY KEY, player_name TEXT NOT NULL DEFAULT '', channel_id TEXT NOT NULL DEFAULT 'PVP_CH_1', channel_number INTEGER NOT NULL DEFAULT 1, prev_channel_id TEXT NOT NULL DEFAULT 'PVP_CH_1', updated_at INTEGER NOT NULL)");
            st.execute(
                "CREATE TABLE IF NOT EXISTS trade_sessions (trade_id TEXT PRIMARY KEY, initiator_id INTEGER NOT NULL, partner_id INTEGER NOT NULL DEFAULT 0, target_name TEXT NOT NULL, status TEXT NOT NULL, first_confirmer_id INTEGER NOT NULL DEFAULT 0, version INTEGER NOT NULL DEFAULT 0, created_at INTEGER NOT NULL, updated_at INTEGER NOT NULL, offer_updated_ms INTEGER NOT NULL DEFAULT 0)");
            st.execute(
                "CREATE TABLE IF NOT EXISTS mail_currency_meta (mail_id INTEGER PRIMARY KEY, sender_id INTEGER NOT NULL DEFAULT 0, sender_name TEXT NOT NULL DEFAULT '冒险者协会', dia INTEGER NOT NULL DEFAULT 0, quartz INTEGER NOT NULL DEFAULT 0, mail_kind TEXT NOT NULL DEFAULT 'SYSTEM', claimed_at INTEGER)");
            st.execute(
                "CREATE TABLE IF NOT EXISTS chat_audit_log (id INTEGER PRIMARY KEY AUTOINCREMENT, channel TEXT NOT NULL, sender_char_id INTEGER NOT NULL, sender_name TEXT NOT NULL, target_name TEXT NOT NULL DEFAULT '', message TEXT NOT NULL, design_type TEXT NOT NULL DEFAULT '', delivered_count INTEGER NOT NULL, created_at INTEGER NOT NULL)");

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
            st.execute("INSERT INTO pvp_player_channel(character_id, player_name, channel_id, channel_number, prev_channel_id, updated_at) VALUES(1, 'acc_peer', 'PVP_CH_1', 1, 'PVP_CH_1', 1000)");
            st.execute("INSERT INTO pvp_player_channel(character_id, player_name, channel_id, channel_number, prev_channel_id, updated_at) VALUES(2, 'PeerB', 'PVP_CH_1', 1, 'PVP_CH_1', 1000)");
            st.execute("INSERT INTO trade_sessions(trade_id, initiator_id, partner_id, target_name, status, first_confirmer_id, version, created_at, updated_at, offer_updated_ms) VALUES('tr-hist-1', 2, 1, 'acc_peer', 'COMMITTED', 2, 2, 1000, 1000, 1000)");
            st.execute("INSERT INTO trade_sessions(trade_id, initiator_id, partner_id, target_name, status, first_confirmer_id, version, created_at, updated_at, offer_updated_ms) VALUES('tr-hist-2', 1, 2, 'PeerB', 'COMMITTED', 1, 2, 1000, 1000, 1000)");
            st.execute("INSERT INTO mail_currency_meta(mail_id, sender_id, sender_name, dia, quartz, mail_kind) VALUES(101, 1, 'acc_peer', 10, 0, 'PLAYER')");
            st.execute("INSERT INTO mail_currency_meta(mail_id, sender_id, sender_name, dia, quartz, mail_kind) VALUES(102, 0, '冒险者协会', 0, 5, 'SYSTEM')");
            st.execute("INSERT INTO chat_audit_log(id, channel, sender_char_id, sender_name, target_name, message, design_type, delivered_count, created_at) VALUES(1, 'TOWN', 1, 'acc_peer', '', 'hi', '', 1, 1000)");
            st.execute("INSERT INTO chat_audit_log(id, channel, sender_char_id, sender_name, target_name, message, design_type, delivered_count, created_at) VALUES(2, 'WHISPER', 2, 'PeerB', 'acc_peer', 'hey', '', 1, 1000)");
          }
          return null;
        });
  }

  private static void testOnlineRenamePostCommitBroadcast(Path tmpDir) throws Exception {
    Path dbPath = tmpDir.resolve("town-broadcast.db");
    SoloBalance solo = new SoloBalance(true, 0, 0, 0, 1, 150, 0);
    Path realRes = resolveResourceRoot();
    Path testRes = tmpDir.resolve("broadcast-res");
    Path formulaDir = testRes.resolve("Common/Script/Formula");
    Files.createDirectories(formulaDir);
    try (var stream = Files.list(realRes.resolve("Common/Script/Formula"))) {
      for (Path p : stream.toList()) {
        if (Files.isRegularFile(p)) {
          Files.copy(p, formulaDir.resolve(p.getFileName()),
              java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        }
      }
    }
    Path dbResDir = testRes.resolve("Common/Database");
    Files.createDirectories(dbResDir.resolve("Item"));
    Files.writeString(
        dbResDir.resolve("Item/AvatarDyeColorInfo.xml"),
        "<Root><AvatarDyeColorInfo><ColorInfoList>"
            + "<item><key value=\"0\"/><value value=\"(1.0,1.0,1.0,1.0)\"/></item>"
            + "</ColorInfoList></AvatarDyeColorInfo></Root>");
    Files.writeString(
        dbResDir.resolve("GuildInfo.xml"),
        "<Root><GuildInfo>"
            + "<MaxLevel value=\"1\"/>"
            + "<ConnectionGainGuildXp value=\"1\"/>"
            + "<SpentFatigueGainGuildXp value=\"1\"/>"
            + "<SpGainPerLevelUp value=\"1\"/>"
            + "<XpTable><item value=\"0\"/></XpTable>"
            + "<Skills><item><Id value=\"GUILD_PASSIVE_0\"/></item></Skills>"
            + "</GuildInfo></Root>");
    String resourceRoot = testRes.toAbsolutePath().toString();
    ServerConfig config =
        new ServerConfig(
            "127.0.0.1", 23333, 23332, 23331,
            dbPath.toString(), resourceRoot, ServerConfig.FrameMode.FRAMED, 4096,
            "TestWorld", "COMFORTABLE", "127.0.0.1", "INFO",
            false, 65389, false, false, "13", false, 6, 8, 30, 15, false, "",
            solo);
    Database db = new Database(config.databasePath(), solo);
    GameContext ctx = null;
    EmbeddedChannel actorCh = new EmbeddedChannel();
    EmbeddedChannel townPeerCh = new EmbeddedChannel();
    EmbeddedChannel friendPeerCh = new EmbeddedChannel();
    EmbeddedChannel guildPeerCh = new EmbeddedChannel();
    try {
      db.applySchema();
      seedBroadcastFixtures(db, resourceRoot);
      Constructor<GameContext> ctor =
          GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
      ctor.setAccessible(true);
      ctx = ctor.newInstance(config, db);

      Session actor = registerBroadcastSession(ctx, "acc1", 1, actorCh, "Village_01", true);
      Session townPeer = registerBroadcastSession(ctx, "acc2", 2, townPeerCh, "Village_01", true);
      Session friendPeer = registerBroadcastSession(ctx, "acc3", 3, friendPeerCh, "Village_02", true);
      Session guildPeer = registerBroadcastSession(ctx, "acc4", 4, guildPeerCh, "Village_02", true);
      check(townPeer.characterId() == 2 && friendPeer.characterId() == 3 && guildPeer.characterId() == 4,
          "broadcast peer sessions registered");

      RoleBusinessFrames.Scene actorScene =
          new RoleBusinessFrames.Scene(
              actor.playerSerial(), 0, 0, "TEAM_PLAYER",
              10.0F, 0.0F, 20.0F, 1.0F, 0.0F, 0.0F,
              1.0F, 1.0F, 1.0F, 1, false, true);
      actor.sceneIdentity(actorScene);
      actor.scenePosition(new float[] {10.0F, 0.0F, 20.0F});
      actor.sceneDirection(new float[] {1.0F, 0.0F, 0.0F});

      P12SocialService.setSocialPacketPusher(null);
      boolean handled =
          P12WaveRouter.tryHandle(
              ctx,
              actor,
              new Packet(
                  P12InventoryTransformService.OP_REQUEST_RENAME,
                  renamePacketBody("FreshHero")));
      check(handled, "online tryHandle processed 0x9479");

      List<Packet> actorPackets = readOutboundPackets(actorCh);
      Packet renameReply = requirePacket(actorPackets, 0x36FF);
      Map<String, Object> replyDecoded =
          P12BinaryWireCodec.decodeReply(
              P12BinaryWireCodec.route(P12InventoryTransformService.OP_REQUEST_RENAME),
              renameReply.body());
      check(((Number) replyDecoded.get("Result")).intValue() == 0,
          "online broadcast rename Result == 0");
      check("FreshHero".equals(replyDecoded.get("AlterationName")),
          "online broadcast rename AlterationName == FreshHero");
      check(hasPacket(actorPackets, 15240), "renaming player received 15240 static info refresh");
      check(hasPacket(actorPackets, 15724), "renaming player received 15724 dynamic info refresh");
      check(hasPacket(actorPackets, 32185), "renaming player received 32185 floating guild refresh");

      List<Packet> townPeerPackets = readOutboundPackets(townPeerCh);
      check(hasPacket(townPeerPackets, 24299),
          "same-town peer received 24299 (0x5EEB) CreateOtherPlayer refresh");
      check(hasPacket(townPeerPackets, 32185),
          "same-town peer received 32185 FloatingUIGuildInfo refresh");

      List<Packet> friendPackets = readOutboundPackets(friendPeerCh);
      Packet friendPush = requirePacket(friendPackets, FriendPushBridge.OP_S2C_CHANGE_FRIEND_INFO);
      Map<String, Object> friendDecoded =
          P12BinaryWireCodec.decodeS2c(FriendPushBridge.OP_S2C_CHANGE_FRIEND_INFO, friendPush.body());
      check("OldTownHero".equals(friendDecoded.get("FriendName")),
          "friend push FriendName == oldName (OldTownHero)");
      check("Rename".equals(friendDecoded.get("ChangeType")),
          "friend push ChangeType == Rename");
      check("FreshHero".equals(friendDecoded.get("Value1")),
          "friend push Value1 == newName (FreshHero)");
      check(Boolean.TRUE.equals(friendDecoded.get("Value2")),
          "friend push Value2 == true");

      List<Packet> guildPackets = readOutboundPackets(guildPeerCh);
      check(hasPacket(guildPackets, 21060), "online guild member received 21060 MyGuild refresh");
      check(hasPacket(guildPackets, 34327), "online guild member received 34327 MemberList refresh");
      check(hasPacket(guildPackets, 32185), "online guild member received 32185 FloatingUIGuildInfo refresh");

      // Broadcast failure isolation: throwing SocialPacketPusher must NOT fail or roll back rename.
      P12SocialService.setSocialPacketPusher(
          new P12SocialService.SocialPacketPusher() {
            @Override
            public void pushToCharacter(int characterId, int opcode, byte[] payload) {
              throw new RuntimeException("simulated friend push failure");
            }

            @Override
            public void pushToAccount(long accountId, int opcode, byte[] payload) {
              throw new RuntimeException("simulated account push failure");
            }
          });
      boolean handledAfterError =
          P12WaveRouter.tryHandle(
              ctx,
              actor,
              new Packet(
                  P12InventoryTransformService.OP_REQUEST_RENAME,
                  renamePacketBody("SafeAfterFail")));
      check(handledAfterError, "rename succeeds even when social broadcast throws");
      List<Packet> actorPackets2 = readOutboundPackets(actorCh);
      Packet renameReply2 = requirePacket(actorPackets2, 0x36FF);
      Map<String, Object> replyDecoded2 =
          P12BinaryWireCodec.decodeReply(
              P12BinaryWireCodec.route(P12InventoryTransformService.OP_REQUEST_RENAME),
              renameReply2.body());
      check(((Number) replyDecoded2.get("Result")).intValue() == 0,
          "broadcast failure does not fail rename Result");
      check("SafeAfterFail".equals(queryString(db, "SELECT name FROM game_character WHERE id=1")),
          "broadcast failure does not roll back committed rename");
    } finally {
      P12SocialService.setSocialPacketPusher(null);
      P12WaveRouter.shutdownBatchEngine(db);
      actorCh.finishAndReleaseAll();
      townPeerCh.finishAndReleaseAll();
      friendPeerCh.finishAndReleaseAll();
      guildPeerCh.finishAndReleaseAll();
      if (ctx != null) {
        ctx.close();
      }
      db.close();
    }
  }

  private static Path resolveResourceRoot() {
    for (Path candidate :
        List.of(
            Path.of("resource-minimal"),
            Path.of("../resource-minimal"),
            Path.of("Resource"),
            Path.of("../Resource"))) {
      if (Files.isDirectory(candidate.resolve("Common/Script/Formula"))) {
        return candidate.toAbsolutePath().normalize();
      }
    }
    throw new IllegalStateException("Cannot locate resource-minimal/Common/Script/Formula");
  }

  private static void seedBroadcastFixtures(Database db, String resourceRoot) throws Exception {
    P12WaveStateDao dao = new P12WaveStateDao(db);
    dao.runAtomic(
        true,
        conn -> {
          P12FriendMentorService.ensureMentorSchema(conn);
          try (Statement st = conn.createStatement()) {
            st.execute(
                "CREATE TABLE IF NOT EXISTS ClassInfo ("
                    + "row_id INTEGER PRIMARY KEY, ClassType TEXT NOT NULL, Id TEXT NOT NULL, "
                    + "BaseStatusId TEXT DEFAULT '', ActionListId TEXT DEFAULT 'PC_Warrior', "
                    + "StageDefaultActionId TEXT DEFAULT 'Stand', "
                    + "VillageDefaultActionId TEXT DEFAULT 'VillageStand', "
                    + "DefaultCustomizing_SelectedSkinColorIndex INTEGER DEFAULT 0, "
                    + "DefaultQuest TEXT DEFAULT '', Scale REAL DEFAULT 1.0)");
            st.execute(
                "INSERT INTO ClassInfo(row_id, ClassType, Id, BaseStatusId, ActionListId, "
                    + "StageDefaultActionId, VillageDefaultActionId, "
                    + "DefaultCustomizing_SelectedSkinColorIndex, DefaultQuest, Scale) "
                    + "VALUES(1, '1', 'WARRIOR', '', 'PC_Warrior', 'Stand', 'VillageStand', 0, '', 1.0)");
            st.execute(
                "CREATE TABLE IF NOT EXISTS Skill ("
                    + "row_id INTEGER PRIMARY KEY, Id TEXT NOT NULL, "
                    + "IsCatalapisSkill TEXT DEFAULT 'false', src_file TEXT DEFAULT '', "
                    + "OwnerClassType TEXT DEFAULT '', UsableClassTypeList TEXT DEFAULT '', "
                    + "SkillDetailInfo_MinLevelToLearn INTEGER DEFAULT 99, "
                    + "SkillDetailInfo_MaxLevel INTEGER DEFAULT 1, "
                    + "SkillDetailInfo_SpToLearn INTEGER DEFAULT 1)");
            st.execute(
                "CREATE TABLE IF NOT EXISTS character_skill ("
                    + "character_id INTEGER NOT NULL, skill_id TEXT NOT NULL, "
                    + "level INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(character_id, skill_id))");
            st.execute(
                "CREATE TABLE IF NOT EXISTS character_equipment ("
                    + "character_id INTEGER NOT NULL, slot TEXT NOT NULL, "
                    + "equip_id INTEGER NOT NULL DEFAULT 0, instance_id INTEGER NOT NULL DEFAULT 0, "
                    + "PRIMARY KEY(character_id, slot))");
            st.execute(
                "CREATE TABLE IF NOT EXISTS character_fatigue ("
                    + "character_id INTEGER PRIMARY KEY, business_day TEXT NOT NULL, "
                    + "base_spent INTEGER NOT NULL DEFAULT 0, membership_spent INTEGER NOT NULL DEFAULT 0)");
            st.execute(
                "CREATE TABLE IF NOT EXISTS fatigue_rule (id INTEGER PRIMARY KEY, base_max INTEGER NOT NULL)");
            st.execute("INSERT OR IGNORE INTO fatigue_rule(id, base_max) VALUES(1, 70)");
            st.execute(
                "CREATE TABLE IF NOT EXISTS vip_fatigue_rule ("
                    + "vip_step TEXT, step_level INTEGER, bonus INTEGER NOT NULL DEFAULT 0)");
            st.execute(
                "INSERT OR IGNORE INTO vip_fatigue_rule(vip_step, step_level, bonus) VALUES('BRONZE', 1, 0)");
            st.execute(
                "CREATE TABLE IF NOT EXISTS character_progression ("
                    + "character_id INTEGER PRIMARY KEY, skill_points INTEGER NOT NULL DEFAULT 0, "
                    + "updated_at TEXT DEFAULT CURRENT_TIMESTAMP)");
            st.execute(
                "CREATE TABLE IF NOT EXISTS character_inventory_expansion ("
                    + "character_id INTEGER PRIMARY KEY, paid_expand_level INTEGER NOT NULL DEFAULT 0, "
                    + "updated_at TEXT DEFAULT CURRENT_TIMESTAMP)");
            st.execute(
                "CREATE TABLE IF NOT EXISTS InventoryExtendLevelInfo ("
                    + "ExpandLevel INTEGER, SlotSize INTEGER, CashInventoryNumber INTEGER, src_file TEXT)");
            st.execute(
                "INSERT OR IGNORE INTO InventoryExtendLevelInfo VALUES(0, 48, 0, 'GeneralInfo_CN.xml')");
            st.execute(
                "INSERT OR IGNORE INTO InventoryExtendLevelInfo VALUES(1, 48, 0, 'GeneralInfo_CN.xml')");
            st.execute(
                "CREATE TABLE IF NOT EXISTS role_protocol_inventory_group ("
                    + "tab_index INTEGER PRIMARY KEY, slot_count INTEGER NOT NULL DEFAULT 0)");
            for (int t = 0; t < 13; t++) {
              st.execute("INSERT OR REPLACE INTO role_protocol_inventory_group VALUES(" + t + ", 0)");
            }
            st.execute(
                "CREATE TABLE IF NOT EXISTS p4_selected_title ("
                    + "character_id INTEGER NOT NULL, slot INTEGER NOT NULL, "
                    + "title_id TEXT NOT NULL, oid INTEGER NOT NULL, PRIMARY KEY(character_id, slot))");
            st.execute(
                "CREATE TABLE IF NOT EXISTS character_quest_title ("
                    + "character_id INTEGER NOT NULL, oid INTEGER NOT NULL, "
                    + "title_id TEXT NOT NULL, PRIMARY KEY(character_id, title_id))");
            st.execute(
                "CREATE TABLE IF NOT EXISTS quest_title_definition ("
                    + "title_id TEXT PRIMARY KEY, definition_xml TEXT)");
            st.execute(
                "CREATE TABLE IF NOT EXISTS equipment_slot_map ("
                    + "slot TEXT, equip_tab TEXT, tab_index INTEGER NOT NULL, slot_index INTEGER NOT NULL, "
                    + "inventory_tab TEXT, enabled INTEGER NOT NULL DEFAULT 1, "
                    + "required_unlock TEXT DEFAULT '', PRIMARY KEY(tab_index, slot_index))");
            st.execute(
                "CREATE TABLE IF NOT EXISTS inventory_tab_map ("
                    + "tab_value INTEGER PRIMARY KEY, scope TEXT NOT NULL, code TEXT NOT NULL, "
                    + "name_cn TEXT NOT NULL, evidence TEXT)");
            st.execute(
                "INSERT OR REPLACE INTO inventory_tab_map VALUES"
                    + "(0,'ROLE','EQUIPMENT_TAB','Equip','test'),"
                    + "(4,'AVATAR','AVATAR_TAB','Avatar','test')");
            st.execute(
                "CREATE TABLE IF NOT EXISTS character_novice_guild ("
                    + "character_id INTEGER PRIMARY KEY, state TEXT NOT NULL, updated_at INTEGER NOT NULL)");
            st.execute(
                "CREATE TABLE IF NOT EXISTS guild_application ("
                    + "guild_id INTEGER NOT NULL, character_id INTEGER NOT NULL, "
                    + "memo TEXT NOT NULL DEFAULT '', created_at INTEGER NOT NULL, "
                    + "PRIMARY KEY(guild_id, character_id))");
            st.execute(
                "CREATE TABLE IF NOT EXISTS guild_invitation ("
                    + "guild_id INTEGER NOT NULL, character_id INTEGER NOT NULL, "
                    + "inviter_id INTEGER NOT NULL, created_at INTEGER NOT NULL, "
                    + "PRIMARY KEY(guild_id, character_id))");
            st.execute(
                "CREATE TABLE IF NOT EXISTS DefaultStatusData ("
                    + "row_id INTEGER PRIMARY KEY, Key TEXT, StatusType TEXT, Range TEXT)");
            st.execute(
                "INSERT OR REPLACE INTO DefaultStatusData VALUES"
                    + "(1,'AttackPower','Float',''),"
                    + "(2,'CriticalRating','Float',''),"
                    + "(3,'Strength','Float',''),"
                    + "(4,'MaxHp','Float',''),"
                    + "(5,'Defense','Float','')");
            st.execute(
                "CREATE TABLE IF NOT EXISTS account_vip ("
                    + "account_id INTEGER PRIMARY KEY, vip_point INTEGER DEFAULT 0, membership_expire TEXT)");
            st.execute(
                "CREATE TABLE IF NOT EXISTS vip_level_rule ("
                    + "level INTEGER PRIMARY KEY, min_point INTEGER, tier TEXT, sub INTEGER)");
            st.execute("INSERT OR REPLACE INTO vip_level_rule VALUES(0,0,'NONE',0),(1,100,'BRONZE',1)");
            st.execute(
                "CREATE TABLE IF NOT EXISTS vip_effect_status ("
                    + "vip_step TEXT, step_level INTEGER, status_key TEXT, status_value REAL)");
            st.execute(
                "CREATE TABLE IF NOT EXISTS vip_scene_step_enum (tier TEXT PRIMARY KEY, wire_value INTEGER)");
            st.execute("INSERT OR IGNORE INTO vip_scene_step_enum VALUES('NONE',0),('BRONZE',0),('',0)");
            st.execute(
                "CREATE TABLE IF NOT EXISTS p3_worn ("
                    + "character_id INTEGER NOT NULL, tab INTEGER NOT NULL, slot INTEGER NOT NULL, "
                    + "instance INTEGER NOT NULL UNIQUE, visible INTEGER NOT NULL DEFAULT 1, "
                    + "PRIMARY KEY(character_id, tab, slot))");
            st.execute(
                "CREATE TABLE IF NOT EXISTS p3_dye ("
                    + "instance INTEGER NOT NULL, channel INTEGER NOT NULL, color INTEGER NOT NULL, "
                    + "PRIMARY KEY(instance, channel))");
            st.execute(
                "CREATE TABLE IF NOT EXISTS p3_status_revision ("
                    + "character_id INTEGER PRIMARY KEY, revision INTEGER NOT NULL)");
            st.execute(
                "CREATE TABLE IF NOT EXISTS p3_guild_rule ("
                    + "id INTEGER PRIMARY KEY CHECK(id=1), fatigue INTEGER NOT NULL, "
                    + "sp INTEGER NOT NULL, skill TEXT NOT NULL)");
            st.execute(
                "CREATE TABLE IF NOT EXISTS p3_guild_level ("
                    + "level INTEGER PRIMARY KEY, threshold INTEGER NOT NULL UNIQUE)");
            st.execute(
                "CREATE TABLE IF NOT EXISTS p3_guild_skill ("
                    + "gid INTEGER NOT NULL, skill TEXT NOT NULL, level INTEGER NOT NULL, "
                    + "expire_at INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(gid, skill))");
            st.execute(
                "CREATE TABLE IF NOT EXISTS p3_guild_xp ("
                    + "gid INTEGER PRIMARY KEY, xp INTEGER NOT NULL DEFAULT 0)");
            st.execute(
                "CREATE TABLE IF NOT EXISTS p3_guild_attendance ("
                    + "cid INTEGER NOT NULL, day TEXT NOT NULL, PRIMARY KEY(cid, day))");
            st.execute(
                "CREATE TABLE IF NOT EXISTS p4_avatar_visibility ("
                    + "character_id INTEGER, tab INTEGER, slot INTEGER, visible INTEGER, "
                    + "PRIMARY KEY(character_id, tab, slot))");
            st.execute(
                "CREATE TABLE IF NOT EXISTS p4_hidden_equipment ("
                    + "character_id INTEGER, selector INTEGER, hidden INTEGER, "
                    + "PRIMARY KEY(character_id, selector))");
            st.execute(
                "CREATE TABLE IF NOT EXISTS tutorial_progress_marker ("
                    + "tutorial_id TEXT PRIMARY KEY, enabled INTEGER DEFAULT 0)");
            st.execute(
                "CREATE TABLE IF NOT EXISTS character_tutorial_state ("
                    + "character_id INTEGER, tutorial_id TEXT, PRIMARY KEY(character_id, tutorial_id))");
            st.execute(
                "CREATE TABLE IF NOT EXISTS ui_tutorial_notice_policy ("
                    + "tutorial_id TEXT PRIMARY KEY, suppress_notice INTEGER DEFAULT 0)");
            st.execute(
                "CREATE TABLE IF NOT EXISTS stage_combat_power_setting ("
                    + "key TEXT PRIMARY KEY, value REAL NOT NULL)");
            st.execute(
                "INSERT OR REPLACE INTO stage_combat_power_setting VALUES"
                    + "('percent',100.0),('primary_step',20.0),('primary_linear',0.0005),"
                    + "('primary_step_bonus',0.03),('attack_factor',1.0),"
                    + "('critical_BaseProbability',1.0),('critical_DeltaPerValueDiff',1.0),"
                    + "('critical_Min',0.0),('critical_Max',6.0)");
            st.execute(
                "CREATE TABLE IF NOT EXISTS stage_combat_power_critical_requirement ("
                    + "level INTEGER PRIMARY KEY, required_rating REAL NOT NULL)");
            st.execute("INSERT OR REPLACE INTO stage_combat_power_critical_requirement VALUES(60, 1800.0)");
            st.execute(
                "CREATE TABLE IF NOT EXISTS Quest ("
                    + "row_id INTEGER PRIMARY KEY, Id TEXT, Category TEXT, src_file TEXT)");
            st.execute(
                "CREATE TABLE IF NOT EXISTS character_quest ("
                    + "character_id INTEGER, quest_id TEXT, state TEXT, on_notice INTEGER DEFAULT 0, "
                    + "notice_order INTEGER, PRIMARY KEY(character_id, quest_id))");
            st.execute(
                "CREATE TABLE IF NOT EXISTS quest_rule_definition ("
                    + "quest_id TEXT PRIMARY KEY, category TEXT DEFAULT '')");
            st.execute(
                "CREATE TABLE IF NOT EXISTS character_quest_history ("
                    + "character_id INTEGER, quest_id TEXT, completed_at TEXT, submitted_at TEXT, "
                    + "archived_at TEXT, completed_count INTEGER DEFAULT 1, "
                    + "PRIMARY KEY(character_id, quest_id))");
            st.execute(
                "CREATE TABLE IF NOT EXISTS character_item_quick_slot ("
                    + "character_id INTEGER NOT NULL, skill_tab INTEGER NOT NULL DEFAULT 0, "
                    + "slot INTEGER NOT NULL, item_id TEXT NOT NULL, "
                    + "PRIMARY KEY(character_id, skill_tab, slot))");
            st.execute(
                "CREATE TABLE IF NOT EXISTS character_quick_slot_state ("
                    + "character_id INTEGER PRIMARY KEY, initialized INTEGER NOT NULL DEFAULT 1, "
                    + "manually_changed INTEGER NOT NULL DEFAULT 0)");
            st.execute(
                "CREATE TABLE IF NOT EXISTS character_quest_permanent_stat ("
                    + "character_id INTEGER, status_key TEXT, value REAL)");
            st.execute(
                "CREATE TABLE IF NOT EXISTS character_quest_equip_unlock ("
                    + "character_id INTEGER NOT NULL, equip_part TEXT NOT NULL, "
                    + "PRIMARY KEY(character_id, equip_part))");
            st.execute(
                "CREATE TABLE IF NOT EXISTS quest_equip_part_enum ("
                    + "name TEXT PRIMARY KEY, wire_value INTEGER NOT NULL)");
            st.execute(
                "CREATE TABLE IF NOT EXISTS ItemInfo ("
                    + "row_id INTEGER PRIMARY KEY, Id TEXT, InventoryTab TEXT, EquipInfo_EquipPart TEXT, "
                    + "ItemLevel TEXT DEFAULT '1', EquipInfo_MaxDurability REAL DEFAULT 100.0, "
                    + "EquipInfo_Identified TEXT DEFAULT 'true', EquipInfo_Status_key TEXT DEFAULT '', "
                    + "EquipInfo_Status_value TEXT DEFAULT '', EquipInfo_SpecificIdentifyTableId TEXT DEFAULT '', "
                    + "Grade TEXT DEFAULT 'RARE', MaxStackCount INTEGER DEFAULT 1, "
                    + "MaxPossessionLimit INTEGER DEFAULT 0, src_file TEXT DEFAULT '', "
                    + "EquipInfo_BaseStatusId TEXT DEFAULT '', EquipInfo_PetInfoId TEXT DEFAULT '', "
                    + "EquipInfo_EquipmentSetInfoId TEXT DEFAULT '')");
            st.execute(
                "CREATE TABLE IF NOT EXISTS character_inventory ("
                    + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, "
                    + "slot_key INTEGER NOT NULL, slot_index INTEGER NOT NULL, "
                    + "item_serial INTEGER NOT NULL, item_serial_hi INTEGER DEFAULT 0, "
                    + "item_id TEXT NOT NULL, item_row_id INTEGER DEFAULT 0, "
                    + "grade TEXT DEFAULT 'LOW', durability REAL DEFAULT 100, "
                    + "stack_count INTEGER DEFAULT 1, equipped INTEGER DEFAULT 0, "
                    + "enhance_level INTEGER NOT NULL DEFAULT 0, option_choice TEXT DEFAULT '', "
                    + "tab INTEGER NOT NULL DEFAULT 0)");
            for (String alterSql :
                List.of(
                    "ALTER TABLE game_character ADD COLUMN revive_stone INTEGER NOT NULL DEFAULT 0",
                    "ALTER TABLE game_character ADD COLUMN revive_stone_daily INTEGER NOT NULL DEFAULT 0",
                    "ALTER TABLE game_character ADD COLUMN revive_stone_pccafe INTEGER NOT NULL DEFAULT 0",
                    "ALTER TABLE game_character ADD COLUMN daily_time TEXT DEFAULT ''",
                    "ALTER TABLE character_progress ADD COLUMN tutorial_end_at TEXT DEFAULT ''")) {
              try {
                st.execute(alterSql);
              } catch (Exception ignored) {
                // Column already exists in schema.
              }
            }
            st.execute("INSERT INTO account(id, login, password_hash) VALUES(1, 'acc1', 'h1')");
            st.execute("INSERT INTO account(id, login, password_hash) VALUES(2, 'acc2', 'h2')");
            st.execute("INSERT INTO account(id, login, password_hash) VALUES(3, 'acc3', 'h3')");
            st.execute("INSERT INTO account(id, login, password_hash) VALUES(4, 'acc4', 'h4')");
            st.execute("INSERT INTO game_character(id, account_id, slot_index, name, class_id, level, exp, gold, dia) VALUES(1, 1, 0, 'OldTownHero', 1, 60, 0, 1000, 0)");
            st.execute("INSERT INTO game_character(id, account_id, slot_index, name, class_id, level, exp, gold, dia) VALUES(2, 2, 0, 'TownWatcher', 1, 60, 0, 1000, 0)");
            st.execute("INSERT INTO game_character(id, account_id, slot_index, name, class_id, level, exp, gold, dia) VALUES(3, 3, 0, 'FriendWatcher', 1, 60, 0, 1000, 0)");
            st.execute("INSERT INTO game_character(id, account_id, slot_index, name, class_id, level, exp, gold, dia) VALUES(4, 4, 0, 'GuildWatcher', 1, 60, 0, 1000, 0)");
            for (int cid = 1; cid <= 4; cid++) {
              st.execute("INSERT OR REPLACE INTO character_fatigue VALUES(" + cid + ", '2026-01-01', 0, 0)");
              st.execute("INSERT OR REPLACE INTO character_progression(character_id, skill_points) VALUES(" + cid + ", 0)");
            }
            st.execute("INSERT INTO character_inventory(id, character_id, slot_key, slot_index, item_serial, item_serial_hi, item_id, item_row_id, stack_count, equipped, tab) VALUES(1, 1, 10, 0, 9001, 0, 'CN_Ticket_Rename_Character_01_Bind', 1, 1, 0, 0)");
            st.execute("INSERT INTO character_inventory(id, character_id, slot_key, slot_index, item_serial, item_serial_hi, item_id, item_row_id, stack_count, equipped, tab) VALUES(2, 1, 11, 1, 9002, 0, 'CN_Ticket_Rename_Character_01', 2, 1, 0, 0)");
            // Mutual friend between char 1 (OldTownHero) and char 3 (FriendWatcher)
            st.execute("INSERT INTO p12_friend_relation(character_id, target_name, relation_type, memo, updated_at) VALUES(1, 'FriendWatcher', 'FRIEND', '', 1000)");
            st.execute("INSERT INTO p12_friend_relation(character_id, target_name, relation_type, memo, updated_at) VALUES(3, 'OldTownHero', 'FRIEND', '', 1000)");
            st.execute("CREATE TABLE IF NOT EXISTS guild_rule(key TEXT PRIMARY KEY,value TEXT NOT NULL,source TEXT NOT NULL)");
            st.execute("INSERT OR REPLACE INTO guild_rule VALUES('novice_leave_level','20','test'),('novice_join_level','1','test')");
            st.execute(
                "CREATE TABLE IF NOT EXISTS game_guild(id INTEGER PRIMARY KEY AUTOINCREMENT,guild_id TEXT NOT NULL UNIQUE,"
                    + "promotion TEXT NOT NULL DEFAULT '',master_character_id INTEGER,level INTEGER NOT NULL DEFAULT 1,"
                    + "capacity INTEGER NOT NULL,novice INTEGER NOT NULL DEFAULT 0,hidden INTEGER NOT NULL DEFAULT 0,"
                    + "notice_title TEXT NOT NULL DEFAULT '',notice_content TEXT NOT NULL DEFAULT '',"
                    + "notice_writer TEXT NOT NULL DEFAULT '',notice_time INTEGER NOT NULL DEFAULT 0,"
                    + "created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP)");
            st.execute(
                "CREATE TABLE IF NOT EXISTS guild_member(character_id INTEGER PRIMARY KEY,guild_id INTEGER NOT NULL,"
                    + "grade TEXT NOT NULL,memo TEXT NOT NULL DEFAULT '',title TEXT NOT NULL DEFAULT '',"
                    + "contribution INTEGER NOT NULL DEFAULT 0,coin INTEGER NOT NULL DEFAULT 0,joined_at INTEGER NOT NULL)");
            st.execute(
                "INSERT INTO game_guild(id, guild_id, promotion, master_character_id, level, capacity, novice, hidden, notice_writer) "
                    + "VALUES(1, 'SkyGuild', 'Welcome', 1, 1, 30, 0, 0, 'OldTownHero')");
            st.execute(
                "INSERT INTO guild_member(character_id, guild_id, grade, title, memo, joined_at) "
                    + "VALUES(1, 1, 'MASTER', '', '', 1000)");
            st.execute(
                "INSERT INTO guild_member(character_id, guild_id, grade, title, memo, joined_at) "
                    + "VALUES(4, 1, 'NORMAL', '', '', 1000)");
          }
          return null;
        });
    org.jfzr.data.RoleProtocolMigration.apply(db, resourceRoot);
  }

  private static Session registerBroadcastSession(
      GameContext ctx,
      String account,
      int characterId,
      EmbeddedChannel channel,
      String stage,
      boolean inTown) {
    Session s = newOnlineSession(account, characterId, channel, inTown, 100.0);
    s.accountId(characterId);
    s.currentStage(stage);
    s.identityFrameSent(true);
    ctx.sessions().add(s);
    ctx.sessions().claimAccountOwnership(s);
    return s;
  }

  private static List<Packet> readOutboundPackets(EmbeddedChannel ch) {
    ch.runPendingTasks();
    List<Packet> out = new ArrayList<>();
    for (Object msg = ch.readOutbound(); msg != null; msg = ch.readOutbound()) {
      if (msg instanceof Packet p) {
        out.add(p);
      } else if (msg instanceof ByteBuf buf) {
        try {
          byte[] raw = new byte[buf.readableBytes()];
          buf.readBytes(raw);
          int pos = 0;
          while (pos + FrameCodec.HEADER_LEN <= raw.length) {
            int frameLen = (raw[pos] & 0xFF) | ((raw[pos + 1] & 0xFF) << 8);
            if (frameLen < FrameCodec.HEADER_LEN || pos + frameLen > raw.length) {
              break;
            }
            int op = (raw[pos + 4] & 0xFF) | ((raw[pos + 5] & 0xFF) << 8);
            byte[] body = new byte[frameLen - FrameCodec.HEADER_LEN];
            System.arraycopy(raw, pos + FrameCodec.HEADER_LEN, body, 0, body.length);
            out.add(new Packet(op, body));
            pos += frameLen;
          }
        } finally {
          buf.release();
        }
      }
    }
    return out;
  }

  private static boolean hasPacket(List<Packet> packets, int opcode) {
    for (Packet p : packets) {
      if (p.opcode() == opcode) {
        return true;
      }
    }
    return false;
  }

  private static Packet requirePacket(List<Packet> packets, int opcode) {
    for (Packet p : packets) {
      if (p.opcode() == opcode) {
        return p;
      }
    }
    throw new AssertionError(
        "missing outbound packet opcode=" + opcode
            + " actual=" + packets.stream().map(Packet::opcode).toList());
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
}
