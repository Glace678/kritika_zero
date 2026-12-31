// 【模块职责】Phase E1 独立回归测试：验证 SQLite PVP/Raid/排行榜/公会远征/小游戏真实闭环。
// 【上游入口与下游输出】使用 java.io.tmpdir 临时库，绝不触碰 ser/data/jfzr.db。
// 【线程模型与不变量】单 JVM 串行断言每项守恒、幂等、空库零假值与锁定拒入规则。
// 【安全修改指南（供人类与轻量 AI 阅读）】新增 Phase E1 业务分支后在此补充正向与异常断言。
import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.InventoryCapacityDao;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.data.dao.RewardInventory;
import org.jfzr.feature.P12ProgressionMiscService;
import org.jfzr.feature.P12RaidQueries;
import org.jfzr.feature.P12StockSaveBridge;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.feature.PartyAndRankActivity;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.P12BinaryWireCodec.ContainerPayload;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.protocol.WaveSpawner;
import org.jfzr.pvp.GuildExpeditionService;
import org.jfzr.pvp.PartyMiniGameBroadcaster;
import org.jfzr.pvp.PartyMiniGameService;
import org.jfzr.pvp.PvpMatchService;
import org.jfzr.pvp.RaidInstanceService;
import org.jfzr.pvp.RankingPersistenceService;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;
import org.jfzr.pvp.arena.autobattle.AutoBattleRooms;
import org.jfzr.world.zenithboss.WorldBossQueries;

public final class PhaseEPvpRaidRegression {
  private PhaseEPvpRaidRegression() {}

  public static void main(String[] args) throws Exception {
    if (args.length == 2 && args[0].equals("--ordinary-expedition-write")) {
      expeditionWriteRegression(args[1]);
      return;
    }
    if (args.length == 2 && args[0].equals("--expedition-weekly")) {
      testGuildExpeditionSettlementGuards(Path.of(args[1]));
      return;
    }
    Path dir = Files.createTempDirectory("phase-e1-test-");
    Path dbPath = dir.resolve("phase_e1.db");
    try (Database db = new Database(dbPath.toString())) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      testEmptyLeaderboardsAndReadOnlyRaid(dao);
      testDisconnectEmptyDbNoTables(dao);
      testPvpLifecycleAndElo(dao);
      seedRaidInventoryFixture(dao);
      testRaidLockoutAndLoot(dao);
      testRaidRewardInventoryAndSavepointIsolation(dao);
      raidMemberReplayAndFinishOrder(dao);
      testRaidAuthStageContributionAndLifecycle(dao);
      testRaidWireCodecAndSchemaAlignment(dao);
      testPopulatedLeaderboards(dao);
      testRankingBoundsSeasonAndSelfRank(dao);
      testGuildExpeditionDiamondConservation(dao);
      testGuildExpeditionSettlementGuards(dir);
      testPartyMiniGameRealScoring(dao);
      testPartyMiniGameSettlementSyncActivityAndLifecycle(dao);
      testMiniGamePushOrderSerialCleanupAndGoldSync(dao, dir);
      testOpcodeCoverageCounts();
      org.jfzr.pvp.arena.RoomSeatRegression.run(dao);
      testPvpStateMachineAndRewardHardening(dir);

      testDisconnectCleanupAndForfeit(dao);
      Path mgmtDbPath = dir.resolve("raid_mgmt.db");
      try (Database mgmtDb = new Database(mgmtDbPath.toString())) {
        try (Connection c = mgmtDb.open(); Statement st = c.createStatement()) {
          st.execute("CREATE TABLE IF NOT EXISTS game_character("
              + "id INTEGER PRIMARY KEY, level INTEGER NOT NULL DEFAULT 70,"
              + " gold INTEGER NOT NULL DEFAULT 0, dia INTEGER NOT NULL DEFAULT 0)");
          st.execute("INSERT OR IGNORE INTO game_character(id, level, gold, dia) VALUES"
              + "(7001,70,0,0),(7101,70,0,0),(7201,70,0,0),(7202,70,0,0),(7203,70,0,0),(7204,70,0,0),(7205,70,0,0),"
              + "(7301,70,0,0),(7302,70,0,0),(7303,70,0,0),(7304,70,0,0),(7305,70,0,0),(7399,70,0,0),"
              + "(7401,70,0,0),(7402,70,0,0),(7403,70,0,0),(7501,70,0,0),(7502,70,0,0),(7601,70,0,0),(7602,70,0,0)");
          st.execute("CREATE TABLE IF NOT EXISTS character_inventory_expansion("
              + "character_id INTEGER PRIMARY KEY, paid_expand_level INTEGER NOT NULL DEFAULT 0)");
          st.execute("CREATE TABLE IF NOT EXISTS InventoryExtendLevelInfo("
              + "ExpandLevel INTEGER, SlotSize INTEGER, CashInventoryNumber INTEGER, src_file TEXT)");
          st.execute("INSERT INTO InventoryExtendLevelInfo VALUES(1, 32, 0, 'GeneralInfo_CN.xml')");
          st.execute("CREATE TABLE IF NOT EXISTS inventory_tab_map(code TEXT, tab_value INTEGER, scope TEXT)");
          st.execute("INSERT INTO inventory_tab_map VALUES('CONSUME_TAB', 1, 'ROLE')");
          st.execute("CREATE TABLE IF NOT EXISTS ItemInfo("
              + "row_id INTEGER PRIMARY KEY, Id TEXT, InventoryTab TEXT,"
              + " MaxStackCount INTEGER, MaxPossessionLimit INTEGER, Grade TEXT, EquipInfo_MaxDurability REAL)");
          st.execute("INSERT OR REPLACE INTO ItemInfo VALUES(701,'RgRd02Core','CONSUME_TAB',99,0,'HIGH',0)");
          st.execute("CREATE TABLE IF NOT EXISTS character_inventory("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL,"
              + " slot_key INTEGER NOT NULL, slot_index INTEGER NOT NULL, item_serial INTEGER NOT NULL,"
              + " item_serial_hi INTEGER NOT NULL DEFAULT 0, item_id TEXT NOT NULL,"
              + " item_row_id INTEGER NOT NULL DEFAULT 0, grade TEXT DEFAULT 'LOW',"
              + " durability REAL NOT NULL DEFAULT 0, stack_count INTEGER DEFAULT 1,"
              + " equipped INTEGER DEFAULT 0, tab INTEGER NOT NULL DEFAULT 0, option_choice TEXT)");
        }
        org.jfzr.pvp.RaidManagementRegression.run(new P12WaveStateDao(mgmtDb), dir);
      } finally {
        Files.deleteIfExists(mgmtDbPath);
      }
    } finally {
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(dir);
    }
    System.out.println("PASS: PhaseEPvpRaidRegression (all 9 suites passed)");
  }

  private static void testEmptyLeaderboardsAndReadOnlyRaid(P12WaveStateDao dao) {
    check(RankingPersistenceService.dpsLeaderboard(dao, "GLOBAL", 50).isEmpty(), "empty dps");
    check(RankingPersistenceService.combatPowerLeaderboard(dao, 50).isEmpty(), "empty cp");
    check(RankingPersistenceService.guildLeaderboard(dao, 50).isEmpty(), "empty guild");
    check(PvpMatchService.leaderboard(dao, 50).isEmpty(), "empty pvp");
    Map<String, Object> ov = new LinkedHashMap<>();
    RankingPersistenceService.handlePacket(dao, 99, null,
        new Packet(RankingPersistenceService.OP_TOP100_DPS, new byte[0]), ov);
    check(Long.valueOf(0L).equals(ov.get("TotalCount")), "zero total on empty db");
    check(Long.valueOf(0L).equals(ov.get("RankNumber")), "zero rank on empty db");
    check("".equals(ov.get("GuildName")), "no AetherGuild on empty db");
    check(Long.valueOf(0L).equals(ov.get("Dps")), "no fake 10000 DPS");
    List<Packet> replies = new ArrayList<>();
    var schema = P12BinaryWireCodec.route(RaidInstanceService.OP_REQ_RAID_LIST);
    P12RaidQueries.respond(dao, schema, replies::add);
    check(replies.size() == 1, "raid list reply emitted");
    Map<String, Object> decoded = P12BinaryWireCodec.decodeReply(schema, replies.get(0).body());
    check(Boolean.FALSE.equals(decoded.get("IsSuccess")), "no table -> IsSuccess=false");
  }

  private static void testPvpLifecycleAndElo(P12WaveStateDao dao) {
    var q1 = PvpMatchService.enqueue(dao, 101, "Alpha", "RANKED_1V1");
    check(!q1.matched() && "QUEUED".equals(q1.status()), "first queued");
    var q2 = PvpMatchService.enqueue(dao, 102, "Beta", "RANKED_1V1");
    check(q2.matched() && q2.roomSerial() > 0 && q2.opponentId() == 101, "pair matched");
    var s = PvpMatchService.settleMatch(dao, q2.roomSerial(), 101, 102, false);
    check(s.winnerAfter() > s.winnerBefore(), "winner rating rises");
    check(s.loserAfter() < s.loserBefore(), "loser rating drops");
    expectReject(() -> PvpMatchService.settleMatch(dao, q2.roomSerial(), 101, 102, false), "double settle");
    expectReject(() -> PvpMatchService.settleMatch(dao, q2.roomSerial(), 101, 101, false), "self match");
    var hist = PvpMatchService.history(dao, 101, 10);
    check(hist.size() == 1 && hist.get(0).winnerId() == 101, "history persisted");
    var lb = PvpMatchService.leaderboard(dao, 10);
    check(lb.size() == 2 && lb.get(0).characterId() == 101 && lb.get(0).rank() == 1, "pvp lb order");
    var beforeClose = PvpMatchService.claimSeasonReward(dao, 101, PvpMatchService.DEFAULT_SEASON_ID);
    check(!beforeClose.claimed() && beforeClose.goldReward() == 0L && beforeClose.diaReward() == 0L,
        "season reward blocked before season close");
    check(PvpMatchService.closeSeason(dao, PvpMatchService.DEFAULT_SEASON_ID), "season closed");
    var r1 = PvpMatchService.claimSeasonReward(dao, 101, PvpMatchService.DEFAULT_SEASON_ID);
    var r2 = PvpMatchService.claimSeasonReward(dao, 101, PvpMatchService.DEFAULT_SEASON_ID);
    check(r1.claimed() && r1.goldReward() > 0 && !r2.claimed(), "season reward idempotent");
  }

  private static void seedRaidInventoryFixture(P12WaveStateDao dao) throws Exception {
    try (Connection conn = dao.database().open(); Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE IF NOT EXISTS game_character("
          + "id INTEGER PRIMARY KEY, level INTEGER NOT NULL DEFAULT 60,"
          + " gold INTEGER NOT NULL DEFAULT 0, dia INTEGER NOT NULL DEFAULT 0)");
      st.execute("INSERT OR IGNORE INTO game_character(id, level, gold, dia) VALUES"
          + "(201,60,0,0),(202,60,0,0),(203,60,0,0),(207,60,0,0),(208,60,0,0),"
          + "(611,60,0,0),(612,60,0,0),(613,60,0,0),(614,60,0,0),(615,60,0,0),"
          + "(651,60,0,0),(652,60,0,0),"
          + "(681,60,0,0),(682,60,0,0),(683,60,0,0),(684,60,0,0),(685,60,0,0),(686,60,0,0)");
      st.execute("CREATE TABLE IF NOT EXISTS character_inventory_expansion("
          + "character_id INTEGER PRIMARY KEY, paid_expand_level INTEGER NOT NULL DEFAULT 0)");
      st.execute("CREATE TABLE IF NOT EXISTS InventoryExtendLevelInfo("
          + "ExpandLevel INTEGER, SlotSize INTEGER, CashInventoryNumber INTEGER, src_file TEXT)");
      st.execute("INSERT INTO InventoryExtendLevelInfo VALUES(1, 32, 0, 'GeneralInfo_CN.xml')");
      st.execute("CREATE TABLE IF NOT EXISTS inventory_tab_map("
          + "code TEXT, tab_value INTEGER, scope TEXT)");
      st.execute("INSERT INTO inventory_tab_map VALUES('CONSUME_TAB', 1, 'ROLE')");
      st.execute("CREATE TABLE IF NOT EXISTS ItemInfo("
          + "row_id INTEGER PRIMARY KEY, Id TEXT, InventoryTab TEXT,"
          + " MaxStackCount INTEGER, MaxPossessionLimit INTEGER, Grade TEXT,"
          + " EquipInfo_MaxDurability REAL)");
      st.execute("INSERT OR REPLACE INTO ItemInfo VALUES"
          + "(201,'BossCore','CONSUME_TAB',99,0,'HIGH',0),"
          + "(202,'Core','CONSUME_TAB',99,0,'HIGH',0),"
          + "(203,'Badge','CONSUME_TAB',99,0,'HIGH',0),"
          + "(204,'RaidCapItem','CONSUME_TAB',1,1,'HIGH',0),"
          + "(205,'FillerItem','CONSUME_TAB',1,0,'LOW',0),"
          + "(206,'NormCore','CONSUME_TAB',99,0,'HIGH',0)");
      st.execute("CREATE TABLE IF NOT EXISTS character_inventory("
          + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL,"
          + " slot_key INTEGER NOT NULL, slot_index INTEGER NOT NULL, item_serial INTEGER NOT NULL,"
          + " item_serial_hi INTEGER NOT NULL DEFAULT 0, item_id TEXT NOT NULL,"
          + " item_row_id INTEGER NOT NULL DEFAULT 0, grade TEXT DEFAULT 'LOW',"
          + " durability REAL NOT NULL DEFAULT 0, stack_count INTEGER DEFAULT 1,"
          + " equipped INTEGER DEFAULT 0, tab INTEGER NOT NULL DEFAULT 0, option_choice TEXT)");
    }
  }

  private static void testRaidLockoutAndLoot(P12WaveStateDao dao) throws Exception {
    String wk = RaidInstanceService.weekKey(Instant.parse("2026-12-22T12:00:00Z"));
    int raid = RaidInstanceService.createRaid(dao, 201, 201L, "Lead", "SkyFort", "SKY_RAID", 3);
    check(raid > 0, "raid created");
    check(RaidInstanceService.joinRaid(dao, raid, 202, 202L, "Mate", 2, wk), "mate joined");
    check(RaidInstanceService.startRaid(dao, raid, 201, wk), "raid started");
    expectReject(() -> RaidInstanceService.completeRaidClear(dao, raid, wk, 1001L, 101L, "BossCore"),
        "early clear phase 1");
    check(RaidInstanceService.advancePhase(dao, raid, 50) == 2, "phase 2");
    expectReject(() -> RaidInstanceService.completeRaidClear(dao, raid, wk, 1001L, 101L, "BossCore"),
        "early clear phase 2");
    check(RaidInstanceService.advancePhase(dao, raid, 50) == 3, "phase 3");
    expectReject(() -> RaidInstanceService.completeRaidClear(dao, raid, wk, 1001L, 101L, "BossCore"),
        "zero damage clear rejected");
    check(RaidInstanceService.recordMemberDamage(dao, raid, 201, 1500L), "leader damage recorded");
    check(RaidInstanceService.recordMemberDamage(dao, raid, 202, 1200L), "mate damage recorded");
    check(!RaidInstanceService.recordMemberDamage(dao, raid, 999, 500L), "non-member damage rejected");
    var clear = RaidInstanceService.completeRaidClear(dao, raid, wk, 1001L, 101L, "BossCore");
    long goldSum = clear.grants().stream().mapToLong(RaidInstanceService.RaidLootGrant::goldReward).sum();
    long diaSum = clear.grants().stream().mapToLong(RaidInstanceService.RaidLootGrant::diaReward).sum();
    check(clear.grants().size() == 2 && goldSum == 1001L && diaSum == 101L
        && clear.inventoryFullMembers().isEmpty(), "raid loot exact conservation");
    check(countInventoryItem(dao, 201, "BossCore") == 1L
        && countInventoryItem(dao, 202, "BossCore") == 1L,
        "boss item persisted into character_inventory for all eligible members");
    check(RaidInstanceService.isLockedOut(dao, 201, "SKY_RAID", wk), "leader locked");
    expectReject(() -> RaidInstanceService.completeRaidClear(dao, raid, wk, 500L, 50L, "BossCore"),
        "double clear");
    int raid2 = RaidInstanceService.createRaid(dao, 203, 203L, "Fresh", "SkyFort2", "SKY_RAID", 3);
    check(!RaidInstanceService.joinRaid(dao, raid2, 201, 201L, "Lead", 1, wk), "locked member blocked");
    List<Packet> replies = new ArrayList<>();
    var schema = P12BinaryWireCodec.route(RaidInstanceService.OP_REQ_RAID_LIST);
    P12RaidQueries.respond(dao, schema, replies::add);
    check(replies.size() == 1, "authoritative raid list reply emitted");
    var decodedList = decodeRaidListReply(replies.get(0).body());
    check(decodedList.isSuccess(), "authoritative table -> IsSuccess=true");
    check(decodedList.items().size() >= 2, "non-empty RaidListInfo encoded");
    check(decodedList.currentPage() == 1L && decodedList.totalPage() >= 1, "raid list pagination valid");
    check(decodedList.items().stream().anyMatch(e -> "SkyFort2".equals(e.title()) && "SKY_RAID".equals(e.regionId())),
        "RaidListInfo contains real SkyFort2 entry");
  }

  private static void testRaidRewardInventoryAndSavepointIsolation(P12WaveStateDao dao) throws Exception {
    String wk = RaidInstanceService.weekKey(Instant.parse("2026-12-22T12:00:00Z"));
    // 1. Multi-member clear with explicit bossItemQty > 1
    int qtyRaid = prepareTwoMemberRaid(dao, 681, 682, "QTY_RAID", wk);
    var qtyClear = RaidInstanceService.completeRaidClear(dao, qtyRaid, wk, 400L, 40L, "BossCore", 3);
    check(qtyClear.grants().size() == 2 && qtyClear.inventoryFullMembers().isEmpty(),
        "qty clear grants both members");
    check(countInventoryItem(dao, 681, "BossCore") == 3L
        && countInventoryItem(dao, 682, "BossCore") == 3L,
        "explicit bossItemQty=3 persisted to character_inventory");
    check(queryInt(dao, "SELECT COUNT(*) FROM raid_loot_log WHERE raid_serial=" + qtyRaid) == 2,
        "loot log matches granted members");

    // 2. Partial inventory full: 683 has free slots, 684 has full bag -> whole clear rolls back atomically
    fillConsumeTab(dao, 684);
    int partialRaid = prepareTwoMemberRaid(dao, 683, 684, "PARTIAL_FULL_RAID", wk);
    expectRejectCode(
        () -> RaidInstanceService.completeRaidClear(dao, partialRaid, wk, 1001L, 101L, "BossCore", 2),
        "raid_inventory_full", "single full member triggers atomic rollback");
    verifyRaidPhaseAndProgress(dao, partialRaid, "IN_PROGRESS", 2, 100);
    check(countInventoryItem(dao, 683, "BossCore") == 0L
        && countInventoryItem(dao, 684, "BossCore") == 0L
        && !RaidInstanceService.isLockedOut(dao, 683, "PARTIAL_FULL_RAID", wk)
        && !RaidInstanceService.isLockedOut(dao, 684, "PARTIAL_FULL_RAID", wk)
        && queryInt(dao, "SELECT COUNT(*) FROM raid_loot_log WHERE raid_serial=" + partialRaid) == 0
        && queryLong(dao, "SELECT gold + dia FROM game_character WHERE id=683") == 0L
        && queryLong(dao, "SELECT gold + dia FROM game_character WHERE id=684") == 0L,
        "partial full rollback leaves both 683 and 684 without lockout, loot log, wallet credit, or item");
    try (Connection conn = dao.database().open(); Statement st = conn.createStatement()) {
      st.execute("DELETE FROM character_inventory WHERE character_id=684");
    }
    var partialRetried = RaidInstanceService.completeRaidClear(
        dao, partialRaid, wk, 1001L, 101L, "BossCore", 2);
    check(partialRetried.grants().size() == 2 && partialRetried.inventoryFullMembers().isEmpty()
        && countInventoryItem(dao, 683, "BossCore") == 2L
        && countInventoryItem(dao, 684, "BossCore") == 2L
        && RaidInstanceService.isLockedOut(dao, 683, "PARTIAL_FULL_RAID", wk)
        && RaidInstanceService.isLockedOut(dao, 684, "PARTIAL_FULL_RAID", wk),
        "after clearing 684 bag, retry grants full pool and weekly lock to both members");
    verifyRaidPhaseAndProgress(dao, partialRaid, "CLEARED", 2, 100);
    try (Connection conn = dao.database().open(); Statement st = conn.createStatement()) {
      st.execute("DELETE FROM character_inventory WHERE character_id=684");
    }
    fillConsumeTab(dao, 684);

    // 3. All members full: 684 still full slots, 685 at MaxPossessionLimit -> whole tx rolls back
    dao.runAtomic(true, conn -> {
      try {
        RewardInventory.give(conn, 685, "RaidCapItem", 1);
      } catch (Exception ex) {
        throw new IllegalStateException(ex);
      }
      return null;
    });
    int allFullRaid = prepareTwoMemberRaid(dao, 684, 685, "ALL_FULL_RAID", wk);
    expectRejectCode(
        () -> RaidInstanceService.completeRaidClear(dao, allFullRaid, wk, 200L, 20L, "RaidCapItem", 1),
        "raid_inventory_full", "all members full throws raid_inventory_full");
    verifyRaidPhaseAndProgress(dao, allFullRaid, "IN_PROGRESS", 2, 100);
    check(!RaidInstanceService.isLockedOut(dao, 684, "ALL_FULL_RAID", wk)
        && !RaidInstanceService.isLockedOut(dao, 685, "ALL_FULL_RAID", wk)
        && queryInt(dao, "SELECT COUNT(*) FROM raid_loot_log WHERE raid_serial=" + allFullRaid) == 0,
        "all-full rollback leaves no lockout or loot log");
    try (Connection conn = dao.database().open(); Statement st = conn.createStatement()) {
      st.execute("DELETE FROM character_inventory WHERE character_id IN (684, 685)");
    }
    var retried = RaidInstanceService.completeRaidClear(dao, allFullRaid, wk, 200L, 20L, "RaidCapItem", 1);
    check(retried.grants().size() == 2 && retried.inventoryFullMembers().isEmpty()
        && countInventoryItem(dao, 684, "RaidCapItem") == 1L
        && countInventoryItem(dao, 685, "RaidCapItem") == 1L,
        "retry succeeds after clearing inventory");

    // 4. Unknown bossItemId throws and rolls back entire transaction
    int unknownRaid = prepareSingleMemberRaid(dao, 686, "UNKNOWN_ITEM_RAID", wk);
    boolean unknownThrew = false;
    try {
      RaidInstanceService.completeRaidClear(dao, unknownRaid, wk, 300L, 30L, "NoSuchBossItem", 1);
    } catch (IllegalArgumentException | IllegalStateException expected) {
      unknownThrew = true;
    }
    check(unknownThrew, "unknown bossItemId must not be swallowed");
    verifyRaidPhaseAndProgress(dao, unknownRaid, "IN_PROGRESS", 2, 100);
    check(!RaidInstanceService.isLockedOut(dao, 686, "UNKNOWN_ITEM_RAID", wk)
        && queryInt(dao, "SELECT COUNT(*) FROM raid_loot_log WHERE raid_serial=" + unknownRaid) == 0
        && queryLong(dao, "SELECT gold + dia FROM game_character WHERE id=686") == 0L,
        "unknown bossItemId rolls back lockout, loot log, and wallet");

    // 5. Blank bossItemId grants gold/dia only without calling RewardInventory.give
    var currencyOnly = RaidInstanceService.completeRaidClear(dao, unknownRaid, wk, 300L, 30L, "");
    check(currencyOnly.grants().size() == 1 && "".equals(currencyOnly.grants().get(0).itemId())
        && queryLong(dao, "SELECT gold FROM game_character WHERE id=686") == 300L
        && queryLong(dao, "SELECT dia FROM game_character WHERE id=686") == 30L
        && queryInt(dao, "SELECT COUNT(*) FROM character_inventory WHERE character_id=686") == 0
        && "".equals(queryStr(dao, "SELECT item_id FROM raid_loot_log WHERE raid_serial=" + unknownRaid)),
        "blank bossItemId grants gold/dia only with empty item_id log");
  }

  private static int prepareTwoMemberRaid(
      P12WaveStateDao dao, int leaderId, int mateId, String region, String wk) {
    int raid = RaidInstanceService.createRaid(dao, leaderId, leaderId, "L" + leaderId, region, region, 2);
    check(raid > 0, "created raid " + region);
    check(RaidInstanceService.joinRaid(dao, raid, mateId, mateId, "M" + mateId, 2, wk),
        "mate joined " + region);
    check(RaidInstanceService.startRaid(dao, raid, leaderId, wk), "started " + region);
    check(RaidInstanceService.advancePhase(dao, raid, 100) == 2, "advanced " + region);
    check(RaidInstanceService.recordMemberDamage(dao, raid, leaderId, 1000L), "leader dmg " + region);
    check(RaidInstanceService.recordMemberDamage(dao, raid, mateId, 1000L), "mate dmg " + region);
    return raid;
  }

  private static int prepareSingleMemberRaid(P12WaveStateDao dao, int leaderId, String region, String wk) {
    int raid = RaidInstanceService.createRaid(dao, leaderId, leaderId, "L" + leaderId, region, region, 2);
    check(raid > 0, "created raid " + region);
    check(RaidInstanceService.startRaid(dao, raid, leaderId, wk), "started " + region);
    check(RaidInstanceService.advancePhase(dao, raid, 100) == 2, "advanced " + region);
    check(RaidInstanceService.recordMemberDamage(dao, raid, leaderId, 1000L), "leader dmg " + region);
    return raid;
  }

  private static void fillConsumeTab(P12WaveStateDao dao, int characterId) throws Exception {
    dao.runAtomic(true, conn -> {
      try {
        int cap = InventoryCapacityDao.capacity(conn, characterId, 1);
        RewardInventory.give(conn, characterId, "FillerItem", cap);
      } catch (Exception ex) {
        throw new IllegalStateException(ex);
      }
      return null;
    });
  }

  private static long countInventoryItem(P12WaveStateDao dao, int characterId, String itemId) throws Exception {
    try (Connection conn = dao.database().open()) {
      return RewardInventory.count(conn, characterId, itemId);
    }
  }

  private static void expectRejectCode(Runnable action, String expectedCode, String label) {
    try {
      action.run();
      throw new AssertionError("Expected rejection(" + expectedCode + ") for: " + label);
    } catch (BusinessRejectionException expected) {
      check(expectedCode.equals(expected.getMessage()),
          label + " (expected=" + expectedCode + ", actual=" + expected.getMessage() + ")");
    }
  }

  private static void raidMemberReplayAndFinishOrder(P12WaveStateDao dao) throws Exception {
    String week = RaidInstanceService.weekKey(Instant.parse("2026-12-22T12:00:00Z"));
    int raid = RaidInstanceService.createRaid(dao, 207, 207L, "Party", "Daily", "DAILY", 2);
    check(RaidInstanceService.joinRaid(dao, raid, 208, 208L, "Two", 2, week), "first join");
    sendMemberAction(dao, 208, RaidInstanceService.OP_CHANGE_READY);
    sendMemberAction(dao, 208, RaidInstanceService.OP_JOIN_WAITING);
    check(RaidInstanceService.joinRaid(dao, raid, 208, 208L, "Two", 2, week), "ack repeated join");
    boolean keptSeat;
    try (var conn = dao.database().open(); var stmt = conn.prepareStatement(
        "SELECT is_ready,in_waiting_village FROM raid_member WHERE raid_serial=? AND character_id=208")) {
      stmt.setInt(1, raid);
      try (var rows = stmt.executeQuery()) {
        keptSeat = rows.next() && rows.getInt(1) == 1 && rows.getInt(2) == 1 && !rows.next();
      }
    }
    check(RaidInstanceService.startRaid(dao, raid, 207, week), "normal start");
    check(RaidInstanceService.failRaid(dao, raid), "normal failed outcome");
    boolean stayedFailed;
    try {
      RaidInstanceService.completeRaidClear(dao, raid, week, 21L, 3L, "Badge");
      stayedFailed = false;
    } catch (BusinessRejectionException rejected) {
      stayedFailed = rejected.getMessage() != null;
    }
    try (var conn = dao.database().open(); var stmt = conn.prepareStatement(
        "SELECT state, (SELECT count(*) FROM raid_loot_log WHERE raid_serial=?), "
            + "(SELECT count(*) FROM raid_weekly_lockout WHERE last_raid_serial=?) "
            + "FROM raid_instance WHERE raid_serial=?")) {
      for (int column = 1; column <= 3; column++) {
        stmt.setInt(column, raid);
      }
      try (var rows = stmt.executeQuery()) {
        stayedFailed &= rows.next() && "FAILED".equals(rows.getString(1))
            && rows.getInt(2) == 0 && rows.getInt(3) == 0;
      }
    }
    check(keptSeat && stayedFailed, "raid join kept ready/waiting=" + keptSeat
        + "; delayed clear kept failure=" + stayedFailed);
  }

  private static Map<String, Object> sendMemberAction(P12WaveStateDao dao, int actor, int action) {
    Map<String, Object> overrides = new LinkedHashMap<>();
    RaidInstanceService.handlePacket(dao, actor, null, new Packet(action, new byte[0]), overrides);
    return overrides;
  }

  private static void testRaidAuthStageContributionAndLifecycle(P12WaveStateDao dao) throws Exception {
    String wk = RaidInstanceService.weekKey(Instant.parse("2026-12-22T12:00:00Z"));
    verifyRaidAuthAndStageGating(dao, wk);
    verifyRaidContributionAndLockoutRejection(dao, wk);
    verifyRaidMemberCapAndLeaderLeave(dao, wk);
    verifyInProgressLeaderDisconnectTransfersLeader(dao, wk);
    verifySingleActiveRaidAndCreateLockoutGuard(dao);
    verifyUnimplementedMemberOpcodeReturnsFailure(dao);
    verifyUpdateStageStateFailureSuppressesReply(dao, wk);
    verifyRaidKeyNormalizationAndInvalidWeeks(dao);
  }

  private static void verifyRaidKeyNormalizationAndInvalidWeeks(P12WaveStateDao dao) throws Exception {
    int raid = RaidInstanceService.createRaid(dao, 651, 651L, "NormLead", "NormTitle", "  NORM_RAID  ", 1);
    check(raid > 0, "padded regionId creates raid");
    check("NORM_RAID".equals(queryStr(dao, "SELECT region_id FROM raid_instance WHERE raid_serial=" + raid)),
        "createRaid stores trimmed region_id");
    for (String badWeek : new String[] {"2025-W53", "not-a-week", "2026-W00", "2026-W54", "   "}) {
      check(!RaidInstanceService.joinRaid(dao, raid, 652, 652L, "NormMate", 2, badWeek),
          "joinRaid rejects invalid week " + badWeek);
      check(!RaidInstanceService.startRaid(dao, raid, 651, badWeek),
          "startRaid rejects invalid week " + badWeek);
      check(!RaidInstanceService.isLockedOut(dao, 651, "NORM_RAID", badWeek),
          "isLockedOut returns false for invalid week " + badWeek);
    }
    check(RaidInstanceService.joinRaid(dao, raid, 652, 652L, "NormMate", 2, " 2026-W30 "),
        "joinRaid accepts padded valid ISO week");
    check(RaidInstanceService.startRaid(dao, raid, 651, "\t2026-W30\n"),
        "startRaid accepts padded valid ISO week");
    check(RaidInstanceService.recordMemberDamage(dao, raid, 651, 800L), "norm lead damage");
    for (String badWeek : new String[] {"2025-W53", "not-a-week", "   "}) {
      expectReject(() -> RaidInstanceService.completeRaidClear(dao, raid, badWeek, 100L, 10L, "NormCore"),
          "completeRaidClear rejects invalid week " + badWeek);
    }
    var outcome = RaidInstanceService.completeRaidClear(dao, raid, " 2026-W30 ", 100L, 10L, "NormCore");
    check("NORM_RAID".equals(outcome.regionId()) && "2026-W30".equals(outcome.weekKey()),
        "completeRaidClear returns normalized regionId and weekKey");
    check(RaidInstanceService.isLockedOut(dao, 651, "NORM_RAID", "2026-W30"),
        "unpadded isLockedOut sees normalized lockout");
    check(RaidInstanceService.isLockedOut(dao, 651, "\tNORM_RAID ", " 2026-W30\n"),
        "padded isLockedOut sees normalized lockout");
  }

  private static void verifyRaidAuthAndStageGating(P12WaveStateDao dao, String wk) throws Exception {
    int raid = RaidInstanceService.createRaid(dao, 601, 601L, "L601", "AuthRaid", "AUTH_RAID", 3);
    check(RaidInstanceService.joinRaid(dao, raid, 602, 602L, "M602", 2, wk), "auth mate joined");
    check(RaidInstanceService.startRaid(dao, raid, 601, wk), "auth raid started");
    check(Boolean.FALSE.equals(sendMemberAction(dao, 602, RaidInstanceService.OP_RAID_FAIL).get("IsSuccess")),
        "non-leader OP_RAID_FAIL rejected");
    check(!RaidInstanceService.failRaid(dao, raid, 602), "non-leader failRaid rejected");
    Map<String, Object> nonLeaderStage = sendMemberAction(dao, 602, RaidInstanceService.OP_UPDATE_STAGE_STATE);
    check(Integer.valueOf(0).equals(nonLeaderStage.get("Result"))
        && !Boolean.TRUE.equals(nonLeaderStage.get("zenith.suppressUnresolvedReply"))
        && nonLeaderStage.get("StageStateStartTime") instanceof Long ts1 && ts1 > 600_000_000_000_000_000L
        && nonLeaderStage.get("ChangeStateStageList") instanceof ContainerPayload nlPayload
        && nlPayload.arrayItems().size() == 3,
        "active non-leader OP_UPDATE_STAGE_STATE accepted in IN_PROGRESS at progress=0");
    Map<String, Object> earlyLeaderStage = sendMemberAction(dao, 601, RaidInstanceService.OP_UPDATE_STAGE_STATE);
    check(Integer.valueOf(0).equals(earlyLeaderStage.get("Result"))
        && !Boolean.TRUE.equals(earlyLeaderStage.get("zenith.suppressUnresolvedReply"))
        && earlyLeaderStage.get("StageStateStartTime") instanceof Long ts2 && ts2 > 600_000_000_000_000_000L,
        "leader OP_UPDATE_STAGE_STATE accepted in IN_PROGRESS at progress=0");
    verifyRaidPhaseAndProgress(dao, raid, "IN_PROGRESS", 1, 0);
    check(RaidInstanceService.advancePhase(dao, raid, 40) == 2, "server phase 2");
    check(RaidInstanceService.advancePhase(dao, raid, 60) == 3, "server phase 3");
    Map<String, Object> nonLeaderAfter = sendMemberAction(dao, 602, RaidInstanceService.OP_UPDATE_STAGE_STATE);
    check(Integer.valueOf(0).equals(nonLeaderAfter.get("Result"))
        && !Boolean.TRUE.equals(nonLeaderAfter.get("zenith.suppressUnresolvedReply"))
        && nonLeaderAfter.get("StageStateStartTime") instanceof Long ts3 && ts3 > 600_000_000_000_000_000L,
        "active non-leader OP_UPDATE_STAGE_STATE accepted after stage advance");
    Map<String, Object> leaderAfter = sendMemberAction(dao, 601, RaidInstanceService.OP_UPDATE_STAGE_STATE);
    check(!Boolean.TRUE.equals(leaderAfter.get("zenith.suppressUnresolvedReply"))
        && leaderAfter.get("StageStateStartTime") instanceof Long ts && ts > 600_000_000_000_000_000L
        && leaderAfter.get("ChangeStateStageList") instanceof ContainerPayload stagePayload
        && stagePayload.arrayItems().size() == 3,
        "leader OP_UPDATE_STAGE_STATE accepted after server completion with ChangeStateStageList and .NET Ticks");
    verifyRaidPhaseAndProgress(dao, raid, "IN_PROGRESS", 3, 100);
    check(Boolean.TRUE.equals(sendMemberAction(dao, 601, RaidInstanceService.OP_RAID_FAIL).get("IsSuccess")),
        "leader OP_RAID_FAIL accepted");
    verifyRaidPhaseAndProgress(dao, raid, "FAILED", 3, 100);
  }

  private static void verifyRaidContributionAndLockoutRejection(P12WaveStateDao dao, String wk)
      throws Exception {
    int raid = RaidInstanceService.createRaid(dao, 611, 611L, "L611", "Contrib", "CONTRIB_RAID", 2);
    check(RaidInstanceService.joinRaid(dao, raid, 612, 612L, "ZeroDmg", 2, wk), "zero dmg joined");
    check(RaidInstanceService.joinRaid(dao, raid, 613, 613L, "DeadMate", 3, wk), "dead mate joined");
    check(RaidInstanceService.startRaid(dao, raid, 611, wk), "contrib started");
    check(RaidInstanceService.advancePhase(dao, raid, 100) == 2, "contrib phase 2");
    check(RaidInstanceService.recordMemberDamage(dao, raid, 611, 900L), "611 damage");
    check(RaidInstanceService.recordMemberDamage(dao, raid, 613, 800L), "613 damage");
    try (var conn = dao.database().open(); var ps = conn.prepareStatement(
        "UPDATE raid_member SET member_state=0 WHERE raid_serial=? AND character_id=613")) {
      ps.setInt(1, raid);
      ps.executeUpdate();
    }
    var clear = RaidInstanceService.completeRaidClear(dao, raid, wk, 500L, 50L, "Core");
    check(clear.grants().size() == 1 && clear.grants().get(0).characterId() == 611,
        "only alive contributing member receives loot");
    check(!RaidInstanceService.isLockedOut(dao, 612, "CONTRIB_RAID", wk), "zero dmg not locked");
    check(!RaidInstanceService.isLockedOut(dao, 613, "CONTRIB_RAID", wk), "dead mate not locked");
    int raidA = RaidInstanceService.createRaid(dao, 614, 614L, "L614", "LockA", "LOCK_EDGE", 2);
    check(raidA > 0, "raidA created");
    check(RaidInstanceService.startRaid(dao, raidA, 614, wk), "raidA start");
    check(RaidInstanceService.advancePhase(dao, raidA, 100) == 2, "raidA phase 2");
    check(RaidInstanceService.recordMemberDamage(dao, raidA, 614, 500L), "raidA dmg");
    RaidInstanceService.completeRaidClear(dao, raidA, wk, 100L, 10L, "Core");
    String otherWeek = RaidInstanceService.weekKey(Instant.parse("2026-12-29T12:00:00Z"));
    int raidB = RaidInstanceService.createRaid(dao, 615, 615L, "L615", "LockB", "LOCK_EDGE", 2);
    check(raidB > 0, "raidB created by unlocked helper");
    check(RaidInstanceService.joinRaid(dao, raidB, 614, 614L, "L614", 1, otherWeek),
        "614 joined raidB under separate week");
    check(RaidInstanceService.startRaid(dao, raidB, 615, wk), "raidB start");
    check(RaidInstanceService.advancePhase(dao, raidB, 100) == 2, "raidB phase 2");
    check(RaidInstanceService.recordMemberDamage(dao, raidB, 614, 500L), "raidB dmg");
    expectReject(() -> RaidInstanceService.completeRaidClear(dao, raidB, wk, 100L, 10L, "Core"),
        "all locked out raid rejected");
    verifyRaidPhaseAndProgress(dao, raidB, "IN_PROGRESS", 2, 100);
  }

  private static void verifyRaidMemberCapAndLeaderLeave(P12WaveStateDao dao, String wk)
      throws Exception {
    int capRaid = RaidInstanceService.createRaid(dao, 621, 621L, "L621", "CapRaid", "CAP_RAID", 2);
    for (int id = 622; id < 621 + RaidInstanceService.MAX_RAID_MEMBERS; id++) {
      check(RaidInstanceService.joinRaid(dao, capRaid, id, id, "M" + id, 1, wk), "join under cap " + id);
    }
    check(!RaidInstanceService.joinRaid(dao, capRaid, 629, 629L, "Overflow", 1, wk),
        "member beyond MAX_RAID_MEMBERS rejected");
    sendMemberAction(dao, 622, RaidInstanceService.OP_CHANGE_READY);
    check(RaidInstanceService.joinRaid(dao, capRaid, 622, 622L, "M622", 1, wk),
        "existing member idempotent join at full cap");
    int leaveRaid = RaidInstanceService.createRaid(dao, 631, 631L, "L631", "LeaveRaid", "LEAVE_RAID", 2);
    check(RaidInstanceService.joinRaid(dao, leaveRaid, 632, 632L, "M632", 2, wk), "632 joined");
    check(RaidInstanceService.joinRaid(dao, leaveRaid, 633, 633L, "M633", 3, wk), "633 joined");
    sendMemberAction(dao, 631, RaidInstanceService.OP_LEAVE_RAID);
    verifyRaidLeaderAndState(dao, leaveRaid, 632, "RECRUITING");
    sendMemberAction(dao, 632, RaidInstanceService.OP_LEAVE_RAID);
    verifyRaidLeaderAndState(dao, leaveRaid, 633, "RECRUITING");
    sendMemberAction(dao, 633, RaidInstanceService.OP_LEAVE_RAID);
    verifyRaidLeaderAndState(dao, leaveRaid, 633, "DISBANDED");
  }

  private static void verifyInProgressLeaderDisconnectTransfersLeader(P12WaveStateDao dao, String wk)
      throws Exception {
    int raid = RaidInstanceService.createRaid(dao, 641, 6410L, "L641", "ProgLeadDisc", "PROG_DISC", 2);
    check(raid > 0, "prog disconnect raid created");
    check(RaidInstanceService.joinRaid(dao, raid, 642, 6420L, "M642", 2, wk), "642 joined prog raid");
    check(RaidInstanceService.startRaid(dao, raid, 641, wk), "prog raid started");
    RaidInstanceService.onDisconnect(dao, 641);
    verifyRaidLeaderAndState(dao, raid, 641, "IN_PROGRESS");
    check(queryInt(dao, "SELECT is_delayed FROM raid_member WHERE raid_serial=" + raid + " AND character_id=641") == 1,
        "in-progress disconnected leader enters delayed grace state");
    check(RaidInstanceService.markMemberDelayed(
        dao, raid, 641, System.currentTimeMillis() - RaidInstanceService.DEFAULT_DISCONNECT_GRACE_MS - 1_000L),
        "backdate leader 641 beyond grace period");
    Map<String, Object> rmLeaderOv = new LinkedHashMap<>();
    RaidInstanceService.handlePacket(
        dao, 642, null,
        new Packet(RaidInstanceService.OP_REMOVE_TIMEOUT,
            new PacketWriter().u64(RaidInstanceService.DEFAULT_DISCONNECT_GRACE_MS).toByteArray()),
        rmLeaderOv);
    check(Integer.valueOf(0).equals(rmLeaderOv.get("Result"))
        && Integer.valueOf(1).equals(rmLeaderOv.get("RemovedCount")),
        "online member removed timed-out leader 641");
    verifyRaidLeaderAndState(dao, raid, 642, "IN_PROGRESS");
    check(queryInt(dao, "SELECT leader_account_id FROM raid_instance WHERE raid_serial=" + raid) == 6420,
        "in-progress leader account transferred to 6420 after leader timeout");
    check(Boolean.TRUE.equals(sendMemberAction(dao, 642, RaidInstanceService.OP_RAID_FAIL).get("IsSuccess")),
        "new leader can OP_RAID_FAIL after timed-out leader transfer");
    verifyRaidLeaderAndState(dao, raid, 642, "FAILED");

    int residualA = RaidInstanceService.createRaid(dao, 643, 6430L, "L643", "ResA", "RES_R1", 2);
    int residualB = RaidInstanceService.createRaid(dao, 644, 6440L, "L644", "ResB", "RES_R2", 2);
    check(residualA > 0 && residualB > 0, "residual raids created");
    try (Connection conn = dao.database().open(); PreparedStatement ps = conn.prepareStatement(
        "INSERT INTO raid_member(raid_serial,character_id,account_id,player_name,class_type,level,"
            + "party_index,is_ready,in_waiting_village,member_state,damage_dealt,joined_at) "
            + "VALUES(?,643,6430,'L643',1,50,0,0,0,1,0,2)")) {
      ps.setInt(1, residualB);
      ps.executeUpdate();
    }
    RaidInstanceService.onDisconnect(dao, 643);
    verifyRaidLeaderAndState(dao, residualA, 643, "DISBANDED");
    check(queryInt(dao, "SELECT count(*) FROM raid_member WHERE character_id=643") == 0,
        "single disconnect cleaned all residual active raids");
    RaidInstanceService.onDisconnect(dao, 644);
  }

  private static void verifySingleActiveRaidAndCreateLockoutGuard(P12WaveStateDao dao) throws Exception {
    String currentWk = RaidInstanceService.weekKey(Instant.now());
    int raid1 = RaidInstanceService.createRaid(dao, 651, 6510L, "L651", "SingleA", "SINGLE_R", 2);
    check(raid1 > 0, "651 created first raid");
    check(RaidInstanceService.createRaid(dao, 651, 6510L, "L651", "SingleB", "SINGLE_R2", 2) == 0,
        "active member cannot create second raid");
    int raid2 = RaidInstanceService.createRaid(dao, 652, 6520L, "L652", "OtherRaid", "SINGLE_R2", 2);
    check(raid2 > 0, "652 created separate raid");
    check(!RaidInstanceService.joinRaid(dao, raid2, 651, 6510L, "L651", 1, currentWk),
        "active member cannot join another raid");
    check(RaidInstanceService.startRaid(dao, raid1, 651, currentWk), "raid1 started");
    check(RaidInstanceService.advancePhase(dao, raid1, 100) == 2, "raid1 phase 2");
    check(RaidInstanceService.recordMemberDamage(dao, raid1, 651, 500L), "raid1 damage");
    RaidInstanceService.completeRaidClear(dao, raid1, currentWk, 100L, 10L, "Core");
    check(RaidInstanceService.createRaid(dao, 651, 6510L, "L651", "LockedAgain", "SINGLE_R", 2) == 0,
        "locked-out character cannot createRaid for same region this week");
    int unlockedRegionRaid = RaidInstanceService.createRaid(
        dao, 651, 6510L, "L651", "UnlockedRegion", "SINGLE_R_OTHER", 2);
    check(unlockedRegionRaid > 0, "cleared character can createRaid for unlocked region");
    RaidInstanceService.onDisconnect(dao, 651);
    RaidInstanceService.onDisconnect(dao, 652);
  }

  private static void verifyUnimplementedMemberOpcodeReturnsFailure(P12WaveStateDao dao) {
    int raid = RaidInstanceService.createRaid(dao, 661, 6610L, "L661", "MgmtRaid", "MGMT_R", 2);
    check(raid > 0, "mgmt raid created");
    check(Integer.valueOf(1).equals(
        sendMemberAction(dao, 661, RaidInstanceService.OP_KICK_MEMBER).get("Result")),
        "unimplemented OP_KICK_MEMBER returns Result=1");
    check(Integer.valueOf(1).equals(
        sendMemberAction(dao, 661, RaidInstanceService.OP_CHANGE_LEADER).get("Result")),
        "unimplemented OP_CHANGE_LEADER returns Result=1");
    check(Integer.valueOf(1).equals(
        sendMemberAction(dao, 661, RaidInstanceService.OP_EDIT_RAID).get("Result")),
        "unimplemented OP_EDIT_RAID returns Result=1");
    check(Integer.valueOf(0).equals(
        sendMemberAction(dao, 661, RaidInstanceService.OP_CHANGE_READY).get("Result")),
        "implemented OP_CHANGE_READY returns Result=0");
    check(Integer.valueOf(1).equals(
        sendMemberAction(dao, 669, RaidInstanceService.OP_CHANGE_READY).get("Result")),
        "no active raid member opcode returns Result=1");
    check(Integer.valueOf(1).equals(
        sendMemberAction(dao, 669, RaidInstanceService.OP_KICK_MEMBER).get("Result")),
        "no active raid unimplemented opcode returns Result=1");
    RaidInstanceService.onDisconnect(dao, 661);
  }

  private static void verifyUpdateStageStateFailureSuppressesReply(P12WaveStateDao dao, String wk) {
    int raid = RaidInstanceService.createRaid(dao, 671, 6710L, "L671", "StageSupp", "SUPP_R", 2);
    check(raid > 0, "stage suppress raid created");
    check(RaidInstanceService.joinRaid(dao, raid, 672, 6720L, "M672", 2, wk), "672 joined");
    check(RaidInstanceService.startRaid(dao, raid, 671, wk), "stage suppress raid started");
    Map<String, Object> nonLeaderOv = sendMemberAction(dao, 672, RaidInstanceService.OP_UPDATE_STAGE_STATE);
    check(Integer.valueOf(0).equals(nonLeaderOv.get("Result"))
        && nonLeaderOv.get("StageStateStartTime") instanceof Long nlTs && nlTs > 600_000_000_000_000_000L
        && !Boolean.TRUE.equals(nonLeaderOv.get("zenith.suppressUnresolvedReply")),
        "active non-leader OP_UPDATE_STAGE_STATE succeeds without suppression");
    Map<String, Object> noRaidOv = sendMemberAction(dao, 679, RaidInstanceService.OP_UPDATE_STAGE_STATE);
    check(Integer.valueOf(1).equals(noRaidOv.get("Result"))
        && Long.valueOf(0L).equals(noRaidOv.get("StageStateStartTime"))
        && !Boolean.TRUE.equals(noRaidOv.get("zenith.suppressUnresolvedReply")),
        "no-active-raid OP_UPDATE_STAGE_STATE returns explicit failure without silent suppression");
    check(RaidInstanceService.advancePhase(dao, raid, 100) == 2, "stage suppress phase 2");
    Map<String, Object> leaderOkOv = sendMemberAction(dao, 671, RaidInstanceService.OP_UPDATE_STAGE_STATE);
    check(leaderOkOv.get("StageStateStartTime") instanceof Long ts && ts > 600_000_000_000_000_000L
        && leaderOkOv.get("ChangeStateStageList") instanceof ContainerPayload stagePayload
        && stagePayload.arrayItems().size() == 2
        && !Boolean.TRUE.equals(leaderOkOv.get("zenith.suppressUnresolvedReply")),
        "valid leader OP_UPDATE_STAGE_STATE returns .NET Ticks timestamp and stages without suppression");
    RaidInstanceService.onDisconnect(dao, 671);
    RaidInstanceService.onDisconnect(dao, 672);
  }

  private static void verifyRaidPhaseAndProgress(
      P12WaveStateDao dao, int raidSerial, String expectedState, int expectedPhase, int expectedProgress)
      throws Exception {
    try (var conn = dao.database().open(); var ps = conn.prepareStatement(
        "SELECT state, current_phase, progress_point FROM raid_instance WHERE raid_serial=?")) {
      ps.setInt(1, raidSerial);
      try (var rs = ps.executeQuery()) {
        check(rs.next() && expectedState.equals(rs.getString(1))
            && rs.getInt(2) == expectedPhase && rs.getInt(3) == expectedProgress,
            "raid state/phase/progress mismatch for " + raidSerial);
      }
    }
  }

  private static void verifyRaidLeaderAndState(
      P12WaveStateDao dao, int raidSerial, int expectedLeader, String expectedState) throws Exception {
    try (var conn = dao.database().open(); var ps = conn.prepareStatement(
        "SELECT leader_id, state FROM raid_instance WHERE raid_serial=?")) {
      ps.setInt(1, raidSerial);
      try (var rs = ps.executeQuery()) {
        check(rs.next() && rs.getInt(1) == expectedLeader && expectedState.equals(rs.getString(2)),
            "raid leader/state mismatch for " + raidSerial);
      }
    }
  }

  private static void testPopulatedLeaderboards(P12WaveStateDao dao) throws Exception {
    RankingPersistenceService.recordDps(dao, 301, "FastLow", 1, 55, "GLOBAL", "RealGuildA", 50000L, 40000L, false);
    RankingPersistenceService.recordDps(dao, 302, "TopDps", 2, 65, "GLOBAL", "RealGuildB", 80000L, 35000L, true);
    RankingPersistenceService.recordDps(dao, 303, "TieFaster", 3, 60, "GLOBAL",
        "RealGuildA", 80000L, 29000L, true);
    var dps = RankingPersistenceService.dpsLeaderboard(dao, "GLOBAL", 10);
    check(dps.size() == 3 && dps.get(0).characterId() == 303 && dps.get(0).rank() == 1, "dps+time tiebreak");
    check(dps.get(1).characterId() == 302 && dps.get(2).characterId() == 301, "dps ranking order");
    RankingPersistenceService.recordCombatPower(dao, 301, "FastLow", 1, 55, "RealGuildA", 12000L);
    RankingPersistenceService.recordCombatPower(dao, 302, "TopDps", 2, 65, "RealGuildB", 25000L);
    var cp = RankingPersistenceService.combatPowerLeaderboard(dao, 10);
    check(cp.size() == 2 && cp.get(0).characterId() == 302 && cp.get(0).combatPower() == 25000L, "cp rank");
    try (Connection connection = dao.database().open(); Statement statement = connection.createStatement()) {
      statement.execute("CREATE TABLE game_guild(id INTEGER PRIMARY KEY, guild_id TEXT,"
          + " level INTEGER, notice_writer TEXT)");
      statement.execute("CREATE TABLE guild_member(character_id INTEGER PRIMARY KEY, guild_id INTEGER)");
      statement.execute("INSERT INTO game_guild VALUES(1,'IronWing',5,'BossA'),(2,'DawnBlade',8,'BossB')");
      statement.execute("INSERT INTO guild_member VALUES(301,1),(302,2)");
    }
    dao.upsertGuildCompetition(301, "COMPETITION", 900, 3);
    dao.upsertGuildCompetition(302, "COMPETITION", 400, 1);
    var gRank = RankingPersistenceService.guildLeaderboard(dao, 10);
    check(gRank.size() == 2 && "IronWing".equals(gRank.get(0).guildName())
        && gRank.get(0).totalScore() == 900L, "guild agg");
    Map<String, Object> ov = new LinkedHashMap<>();
    RankingPersistenceService.handleStageRank(dao, 302, null,
        RankingPersistenceService.OP_STAGE_REQUEST_ARENA_RANK, ov);
    check(Long.valueOf(2L).equals(ov.get("RankNumber"))
        && Long.valueOf(80000L).equals(ov.get("AttackPowerForSecond")), "stage rank real");
  }

  private static void testRankingBoundsSeasonAndSelfRank(P12WaveStateDao dao) throws Exception {
    testRankingBoundsAndAtomicUpsert(dao);
    testRankingSeasonAndSelfRank(dao);
  }

  private static void testRankingBoundsAndAtomicUpsert(P12WaveStateDao dao) {
    RankingPersistenceService.recordDps(dao, 9001, "MaxDps", 1, 60, "BOUNDS_TEST", "G", Long.MAX_VALUE, 1000L, false);
    RankingPersistenceService.recordDps(dao, 9002, "ZeroDps", 1, 60, "BOUNDS_TEST", "G", 0L, 1000L, false);
    RankingPersistenceService.recordDps(dao, 9003, "Slow", 1, 60, "BOUNDS_TEST", "G", 1000L, 86_400_001L, false);
    RankingPersistenceService.recordDps(dao, 9004, "BadLvl", 1, 201, "BOUNDS_TEST", "G", 1000L, 1000L, false);
    RankingPersistenceService.recordDps(dao, 9005, "BadCls", 101, 60, "BOUNDS_TEST", "G", 1000L, 1000L, false);
    RankingPersistenceService.recordDps(dao, 9006, "BadStage", 1, 60, "BAD STAGE!", "G", 1000L, 1000L, false);
    check(RankingPersistenceService.dpsLeaderboard(dao, "BOUNDS_TEST", 20).isEmpty(), "dps bounds rejected");
    check(RankingPersistenceService.dpsLeaderboard(dao, "BAD STAGE!", 20).isEmpty(), "bad stage rejected");
    RankingPersistenceService.recordCombatPower(dao, 9001, "MaxCp", 1, 60, "G", Long.MAX_VALUE);
    RankingPersistenceService.recordCombatPower(dao, 9002, "ZeroCp", 1, 60, "G", 0L);
    RankingPersistenceService.recordCombatPower(dao, 9003, "BadLvlCp", 1, 0, "G", 5000L);
    check(RankingPersistenceService.combatPowerLeaderboard(dao, 20).size() == 2, "cp bounds rejected");

    RankingPersistenceService.recordDps(dao, 310, "Hero", 2, 70, "ATOMIC_TEST", "G1", 90000L, 45000L, true);
    RankingPersistenceService.recordDps(dao, 310, "HeroNew", 2, 71, "ATOMIC_TEST", "G2", 50000L, 12000L, false);
    var atomic = RankingPersistenceService.dpsLeaderboard(dao, "ATOMIC_TEST", 10);
    check(atomic.size() == 1 && atomic.get(0).dps() == 90000L && atomic.get(0).clearTimeMs() == 45000L
        && atomic.get(0).overcome() && "HeroNew".equals(atomic.get(0).playerName()), "no cross-run mix");
    RankingPersistenceService.recordDps(dao, 310, "HeroNew", 2, 71, "ATOMIC_TEST", "G2", 90000L, 30000L, false);
    var faster = RankingPersistenceService.dpsLeaderboard(dao, "ATOMIC_TEST", 10);
    check(faster.size() == 1 && faster.get(0).clearTimeMs() == 30000L && !faster.get(0).overcome(),
        "same dps faster replaces atomically");
    RankingPersistenceService.recordDps(dao, 310, "HeroNew", 2, 71, "ATOMIC_TEST", "G2", 90000L, 0L, true);
    var keepPositive = RankingPersistenceService.dpsLeaderboard(dao, "ATOMIC_TEST", 10);
    check(keepPositive.get(0).clearTimeMs() == 30000L && !keepPositive.get(0).overcome(),
        "zero clear time does not overwrite positive");
  }

  private static void testRankingSeasonAndSelfRank(P12WaveStateDao dao) throws Exception {
    try (Connection conn = dao.database().open(); Statement stmt = conn.createStatement()) {
      stmt.execute("INSERT INTO rank_dps_record VALUES(310,'OldSeason',2,70,'ATOMIC_TEST','G1',95000,20000,1,'S0',1)");
    }
    var seasonFiltered = RankingPersistenceService.dpsLeaderboard(dao, "ATOMIC_TEST", 10);
    check(seasonFiltered.size() == 1 && seasonFiltered.get(0).dps() == 90000L, "season filter excludes S0");

    for (int i = 0; i < 102; i++) {
      RankingPersistenceService.recordDps(dao, 6001 + i, "Ranker" + i, 1, 60, "GLOBAL", "G",
          40000L - (i * 100L), 30000L, false);
    }
    long expectedDps = 40000L - (101 * 100L);
    Map<String, Object> stageOv = new LinkedHashMap<>();
    RankingPersistenceService.handleStageRank(dao, 6102, null,
        RankingPersistenceService.OP_STAGE_REQUEST_ARENA_RANK, stageOv);
    check(Long.valueOf(105L).equals(stageOv.get("RankNumber"))
        && Boolean.TRUE.equals(stageOv.get("IsMyRank"))
        && Long.valueOf(expectedDps).equals(stageOv.get("AttackPowerForSecond"))
        && Long.valueOf(105L).equals(stageOv.get("TotalRankCount")), "stage rank 105 exact");
    Map<String, Object> myDpsOv = new LinkedHashMap<>();
    RankingPersistenceService.handlePacket(dao, 6102, null,
        new Packet(RankingPersistenceService.OP_MY_DPS, new byte[0]), myDpsOv);
    check(Long.valueOf(105L).equals(myDpsOv.get("RankNumber"))
        && Long.valueOf(expectedDps).equals(myDpsOv.get("Dps"))
        && Long.valueOf(105L).equals(myDpsOv.get("TotalCount")), "OP_MY_DPS rank 105 exact");
  }

  private static void testGuildExpeditionDiamondConservation(P12WaveStateDao dao) throws Exception {
    try (Connection connection = dao.database().open(); Statement statement = connection.createStatement()) {
      statement.execute("INSERT OR REPLACE INTO guild_member VALUES(401,1),(402,1),(403,1)");
    }
    Map<String, Object> qOv = new LinkedHashMap<>();
    GuildExpeditionService.handlePacket(dao, 401, null,
        new Packet(GuildExpeditionService.OP_MY_STAGE_RECORDS, new byte[0]), qOv);
    check("".equals(qOv.get("GuildName")) && Long.valueOf(0L).equals(qOv.get("RankNumber")),
        "empty exped zero fake");
    long run = GuildExpeditionService.startExpedition(dao, 1, "IronWing", 777, 1000L);
    expectReject(() -> GuildExpeditionService.recordBossDamage(dao, run, 302, "OtherGuild", 10L),
        "other guild member blocked");
    expectReject(() -> GuildExpeditionService.recordBossDamage(dao, run, 499, "NoGuild", 10L),
        "non-member blocked");
    check(GuildExpeditionService.recordBossDamage(dao, run, 401, "P1", 333L) == 667L, "dmg1");
    expectReject(() -> GuildExpeditionService.settleAndDistributeDiamonds(dao, run, 101L),
        "early settle before boss defeated");
    check(GuildExpeditionService.recordBossDamage(dao, run, 402, "P2", 333L) == 334L, "dmg2");
    check(GuildExpeditionService.recordBossDamage(dao, run, 403, "P3", 334L) == 0L, "boss defeated");
    long pointsBeforeExtraHit = readExpeditionTotalPoint(dao, 401);
    expectReject(() -> GuildExpeditionService.recordBossDamage(dao, run, 401, "P1", 100L),
        "post-death damage blocked");
    check(readExpeditionTotalPoint(dao, 401) == pointsBeforeExtraHit,
        "post-death clear_points unchanged");
    expectReject(() -> GuildExpeditionService.settleAndDistributeDiamonds(dao, run, 101L, 401),
        "missing grade column rejected on 4-arg settle");
    var split = GuildExpeditionService.settleAndDistributeDiamonds(dao, run, 101L);
    long sum = split.shares().stream().mapToLong(GuildExpeditionService.MemberShare::diamonds).sum();
    check(sum == 101L && split.totalDamage() == 1000L, "diamond exact conservation 101");
    long wSum = GuildExpeditionService.walletDiamonds(dao, 401)
        + GuildExpeditionService.walletDiamonds(dao, 402)
        + GuildExpeditionService.walletDiamonds(dao, 403);
    check(wSum == 101L, "wallet conservation 101");
    expectReject(() -> GuildExpeditionService.settleAndDistributeDiamonds(dao, run, 101L), "double exped settle");
    testGuildExpeditionUnsupportedWriteOpcodes(dao);
  }

  private static void expeditionWriteRegression(String mode) throws Exception {
    Path dir = Files.createTempDirectory("ordinary-expedition-receipts-");
    Path file = dir.resolve("practice.db");
    try {
      long run;
      try (Database db = new Database(file.toString())) {
        run = expeditionWriteCase(db, mode);
      }
      try (Database reopened = new Database(file.toString())) {
        verifyExpeditionRows(new P12WaveStateDao(reopened), run, mode);
      }
    } finally {
      Files.deleteIfExists(file);
      Files.deleteIfExists(dir);
    }
  }

  private static long expeditionWriteCase(Database db, String mode) throws Exception {
    var dao = new P12WaveStateDao(db);
    try (var connection = db.open(); var sql = connection.createStatement()) {
      GuildExpeditionService.ensureSchema(connection);
      sql.execute("CREATE TABLE game_character(id INTEGER PRIMARY KEY, gold INTEGER, dia INTEGER)");
      sql.execute("INSERT INTO game_character VALUES(401,100,10),(402,200,20)");
      sql.execute("CREATE TABLE guild_member(character_id INTEGER PRIMARY KEY,guild_id INTEGER NOT NULL,grade TEXT)");
      sql.execute("INSERT INTO guild_member VALUES(401,1,'MASTER'),(402,1,'MEMBER')");
    }
    long run = seedExpedition(dao, mode);
    if (!mode.endsWith("-normal")) {
      requireOrdinaryExpeditionRollback(dao, run, mode);
    }
    finishExpedition(dao, run, mode);
    verifyExpeditionRows(dao, run, mode);
    return run;
  }

  private static void requireOrdinaryExpeditionRollback(P12WaveStateDao dao, long run, String mode)
      throws Exception {
    Database db = dao.database();
    List<String> before = expeditionRows(db);
    withExpeditionSql(db, expeditionTrigger(mode));
    try {
      finishExpedition(dao, run, mode);
      throw new AssertionError("ordinary expedition write did not reject " + mode);
    } catch (IllegalStateException rejected) {
      check(rejected.getCause() instanceof java.sql.SQLException, "ordinary SQL rollback");
    }
    check(before.equals(expeditionRows(db)), "ordinary expedition rollback " + mode);
    withExpeditionSql(db, "DROP TRIGGER ordinary_fault");
  }

  private static long seedExpedition(P12WaveStateDao dao, String mode) {
    if (mode.startsWith("start")) {
      return 0L;
    }
    long run = GuildExpeditionService.startExpedition(dao, 1, "PracticeGuild", 777, 1000L);
    long first = mode.startsWith("damage") ? 200L : 400L;
    check(GuildExpeditionService.recordBossDamage(dao, run, 401, "P1", first) == 1000L - first, "seed damage");
    if (!mode.startsWith("damage")) {
      check(GuildExpeditionService.recordBossDamage(dao, run, 402, "P2", 600L) == 0L, "seed defeated");
    }
    return run;
  }

  private static void finishExpedition(P12WaveStateDao dao, long run, String mode) {
    if (mode.startsWith("start")) {
      GuildExpeditionService.startExpedition(dao, 1, "PracticeGuild", 777, 1000L);
    } else if (mode.startsWith("damage")) {
      GuildExpeditionService.recordBossDamage(dao, run, 402, "P2", 300L);
    } else {
      GuildExpeditionService.settleAndDistributeDiamonds(dao, run, 101L);
    }
  }

  private static void verifyExpeditionRows(P12WaveStateDao dao, long run, String mode) throws Exception {
    Database db = dao.database();
    if (mode.startsWith("start")) {
      check(expeditionScalar(db, "SELECT count(*) FROM guild_expedition_run WHERE guild_name='PracticeGuild'"
          + " AND boss_remaining_hp=1000 AND state='ACTIVE'") == 1L, "exactly one created run");
      return;
    }
    if (mode.startsWith("damage")) {
      check(expeditionScalar(db, "SELECT boss_remaining_hp FROM guild_expedition_run") == 500L, "exact HP");
      check(expeditionScalar(db, "SELECT sum(damage_dealt) FROM guild_expedition_contrib") == 500L, "exact damage");
      check(expeditionScalar(db, "SELECT sum(clear_points) FROM guild_expedition_contrib") == 5L, "exact points");
      return;
    }
    check(GuildExpeditionService.walletDiamonds(dao, 401) == 40L, "first share");
    check(GuildExpeditionService.walletDiamonds(dao, 402) == 61L, "second share");
    check(expeditionScalar(db, "SELECT sum(diamonds_awarded) FROM guild_expedition_contrib") == 101L, "conservation");
    check(expeditionScalar(db, "SELECT sum(dia) FROM game_character") == 131L, "character wallet conservation");
    check(expeditionScalar(db, "SELECT sum(gold) FROM game_character") == 300L, "unchanged gold");
    check(expeditionScalar(db, "SELECT count(*) FROM guild_expedition_run WHERE settled=1 AND diamond_pool=101"
        + " AND state='CLEARED'") == 1L, "settled run");
    expectReject(() -> GuildExpeditionService.settleAndDistributeDiamonds(dao, run, 101L), "ordinary repeat");
    check(expeditionScalar(db, "SELECT sum(dia) FROM game_character") == 131L, "no repeat credit");
  }

  private static String expeditionTrigger(String mode) {
    String action = switch (mode) {
      case "start-ignore" -> "BEFORE INSERT ON guild_expedition_run BEGIN SELECT RAISE(IGNORE); END";
      case "start-rewrite" -> "AFTER INSERT ON guild_expedition_run BEGIN UPDATE guild_expedition_run"
          + " SET guild_name='changed' WHERE run_id=NEW.run_id; END";
      case "damage-contrib-ignore" -> "BEFORE INSERT ON guild_expedition_contrib"
          + " WHEN NEW.character_id=402 BEGIN SELECT RAISE(IGNORE); END";
      case "damage-contrib-rewrite" -> "AFTER INSERT ON guild_expedition_contrib WHEN NEW.character_id=402"
          + " BEGIN UPDATE guild_expedition_contrib SET damage_dealt=NEW.damage_dealt+1"
          + " WHERE run_id=NEW.run_id AND character_id=NEW.character_id; END";
      case "damage-run-ignore" -> "BEFORE UPDATE OF boss_remaining_hp ON guild_expedition_run"
          + " BEGIN SELECT RAISE(IGNORE); END";
      case "damage-run-rewrite" -> "AFTER UPDATE OF boss_remaining_hp ON guild_expedition_run"
          + " BEGIN UPDATE guild_expedition_run SET boss_remaining_hp=NEW.boss_remaining_hp+1"
          + " WHERE run_id=NEW.run_id; END";
      case "settle-member-ignore" -> "BEFORE UPDATE OF diamonds_awarded ON guild_expedition_contrib"
          + " WHEN NEW.character_id=402 BEGIN SELECT RAISE(IGNORE); END";
      case "settle-member-rewrite" -> "AFTER UPDATE OF diamonds_awarded ON guild_expedition_contrib"
          + " WHEN NEW.character_id=402 BEGIN UPDATE guild_expedition_contrib SET diamonds_awarded=NEW.diamonds_awarded+1"
          + " WHERE run_id=NEW.run_id AND character_id=NEW.character_id; END";
      case "settle-weekly-ignore" -> "BEFORE INSERT ON guild_expedition_claim_lock WHEN NEW.character_id=402"
          + " BEGIN SELECT RAISE(IGNORE); END";
      case "settle-weekly-rewrite" -> "AFTER INSERT ON guild_expedition_claim_lock WHEN NEW.character_id=402"
          + " BEGIN UPDATE guild_expedition_claim_lock SET run_id=NEW.run_id+1 WHERE character_id=402; END";
      case "settle-wallet-ignore" -> "BEFORE INSERT ON guild_expedition_wallet WHEN NEW.character_id=402"
          + " BEGIN SELECT RAISE(IGNORE); END";
      case "settle-wallet-rewrite" -> "AFTER INSERT ON guild_expedition_wallet WHEN NEW.character_id=402"
          + " BEGIN UPDATE guild_expedition_wallet SET diamonds=NEW.diamonds+1 WHERE character_id=402; END";
      case "settle-player-ignore" -> "BEFORE UPDATE OF dia ON game_character WHEN NEW.id=402"
          + " BEGIN SELECT RAISE(IGNORE); END";
      case "settle-player-rewrite" -> "AFTER UPDATE OF dia ON game_character WHEN NEW.id=402"
          + " BEGIN UPDATE game_character SET dia=NEW.dia+1 WHERE id=402; END";
      case "settle-run-ignore" -> "BEFORE UPDATE OF settled ON guild_expedition_run BEGIN SELECT RAISE(IGNORE); END";
      case "settle-run-rewrite" -> "AFTER UPDATE OF settled ON guild_expedition_run"
          + " BEGIN UPDATE guild_expedition_run SET diamond_pool=NEW.diamond_pool+1 WHERE run_id=NEW.run_id; END";
      default -> throw new IllegalArgumentException("unknown ordinary expedition mode " + mode);
    };
    return "CREATE TRIGGER ordinary_fault " + action;
  }

  private static void withExpeditionSql(Database db, String text) throws Exception {
    try (var connection = db.open(); var statement = connection.createStatement()) {
      statement.execute(text);
    }
  }

  private static long expeditionScalar(Database db, String text) throws Exception {
    try (var connection = db.open();
        var statement = connection.createStatement();
        var row = statement.executeQuery(text)) {
      check(row.next(), text);
      return row.getLong(1);
    }
  }

  private static List<String> expeditionRows(Database db) throws Exception {
    var result = new ArrayList<String>();
    try (var connection = db.open(); var statement = connection.createStatement()) {
      for (String table : List.of("guild_expedition_run", "guild_expedition_contrib",
          "guild_expedition_wallet", "guild_expedition_claim_lock", "game_character", "guild_member")) {
        collectExpeditionTable(statement, table, result);
      }
    }
    return List.copyOf(result);
  }

  private static void collectExpeditionTable(Statement statement, String table, List<String> result)
      throws Exception {
    try (var rows = statement.executeQuery("SELECT * FROM " + table + " ORDER BY 1")) {
      result.add(table);
      while (rows.next()) {
        StringBuilder line = new StringBuilder();
        for (int col = 1; col <= rows.getMetaData().getColumnCount(); ++col) {
          line.append(rows.getString(col)).append('|');
        }
        result.add(line.toString());
      }
    }
  }

  private static void testGuildExpeditionSettlementGuards(Path dir) throws Exception {
    Path dbPath = dir.resolve("guild_expedition_guards.db");
    try (Database db = new Database(dbPath.toString())) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute("CREATE TABLE game_character("
            + "id INTEGER PRIMARY KEY, gold INTEGER NOT NULL DEFAULT 0, dia INTEGER NOT NULL DEFAULT 0)");
        st.execute("CREATE TABLE guild_member("
            + "character_id INTEGER PRIMARY KEY, guild_id INTEGER NOT NULL, "
            + "grade TEXT NOT NULL, joined_at INTEGER NOT NULL)");
        st.execute("INSERT INTO game_character(id, gold, dia) VALUES"
            + "(701,0,0),(702,0,0),(711,0,0),(712,0,0),(721,0,0),(731,0,0),(732,0,0),(733,0,0),(734,0,0),"
            + "(741,0,0),(742,0,0),(743,0,0),(744,0,0)");
        st.execute("INSERT INTO guild_member(character_id, guild_id, grade, joined_at) VALUES"
            + "(701,10,'MEMBER',1),(702,10,'MASTER',1),"
            + "(711,11,'MASTER',1),(712,12,'MASTER',1),"
            + "(721,13,'MASTER',1),"
            + "(731,14,'MASTER',1),(732,14,'MANAGER',1),(733,14,'MEMBER',1),(734,15,'MASTER',1),"
            + "(741,16,'MEMBER',1),(742,16,'MASTER',1),(743,17,'MASTER',1),(744,18,'MASTER',1)");
      }
      verifyExpeditionExMemberExcludedAtSettlement(dao);
      verifyExpeditionCrossGuildWeeklyClaimLock(dao);
      verifyExpeditionSingleActiveStagePerGuild(dao);
      verifyExpeditionOfficerAuthorityOnSettlement(dao);
      verifyExpeditionEmptyEligibleContributorsSettlesZeroAndUnlocks(dao);
    } finally {
      Files.deleteIfExists(dbPath);
    }
  }

  private static void verifyExpeditionExMemberExcludedAtSettlement(P12WaveStateDao dao) throws Exception {
    long run = GuildExpeditionService.startExpedition(dao, 10, "GuardGuildA", 9001, 1000L);
    check(run > 0L, "ex-member run started");
    check(GuildExpeditionService.recordBossDamage(dao, run, 701, "ExMemberA", 600L) == 400L, "A dmg");
    check(GuildExpeditionService.recordBossDamage(dao, run, 702, "MemberB", 400L) == 0L, "B kills boss");
    try (Connection conn = dao.database().open(); Statement st = conn.createStatement()) {
      st.execute("DELETE FROM guild_member WHERE character_id=701");
    }
    var split = GuildExpeditionService.settleAndDistributeDiamonds(dao, run, 250L, 702);
    check(split.shares().size() == 1 && split.shares().get(0).characterId() == 702
        && split.shares().get(0).diamonds() == 250L, "100% pool goes to remaining member B");
    check(queryLong(dao, "SELECT diamonds_awarded FROM guild_expedition_contrib WHERE run_id=" + run
        + " AND character_id=701") == 0L, "ex-member diamonds_awarded stays 0");
    check(queryLong(dao, "SELECT damage_dealt FROM guild_expedition_contrib WHERE run_id=" + run
        + " AND character_id=701") == 600L, "ex-member damage kept for audit");
    check(queryLong(dao, "SELECT dia FROM game_character WHERE id=701") == 0L, "ex-member dia unchanged");
    check(queryLong(dao, "SELECT dia FROM game_character WHERE id=702") == 250L, "member B dia credited");
  }

  private static void verifyExpeditionCrossGuildWeeklyClaimLock(P12WaveStateDao dao) throws Exception {
    long run1 = GuildExpeditionService.startExpedition(dao, 11, "Guild11", 9002, 500L);
    check(run1 > 0L, "guild 11 run started");
    check(GuildExpeditionService.recordBossDamage(dao, run1, 711, "HopperA", 500L) == 0L, "A clears guild 11");
    var split1 = GuildExpeditionService.settleAndDistributeDiamonds(dao, run1, 100L, 711);
    check(split1.shares().size() == 1 && split1.shares().get(0).diamonds() == 100L, "A claims in guild 11");
    check(queryLong(dao, "SELECT dia FROM game_character WHERE id=711") == 100L, "A dia is 100 after guild 11");
    try (Connection conn = dao.database().open(); Statement st = conn.createStatement()) {
      st.execute("UPDATE guild_member SET guild_id=12, grade='MEMBER' WHERE character_id=711");
    }
    long run2 = GuildExpeditionService.startExpedition(dao, 12, "Guild12", 9002, 1000L);
    check(run2 > 0L, "guild 12 same-stage run started");
    expectReject(() -> GuildExpeditionService.recordBossDamage(dao, run2, 711, "HopperA", 500L),
        "weekly lock blocks another guild's same-stage damage");
    check(queryLong(dao, "SELECT boss_remaining_hp FROM guild_expedition_run WHERE run_id="+run2)==1000L,
        "denied damage leaves boss HP unchanged");
    check(GuildExpeditionService.recordBossDamage(dao, run2, 712, "MateB", 1000L) == 0L, "B kills in guild 12");
    var split2 = GuildExpeditionService.settleAndDistributeDiamonds(dao, run2, 120L, 712);
    check(split2.shares().size() == 1 && split2.shares().get(0).characterId() == 712
        && split2.shares().get(0).diamonds() == 120L, "locked A excluded, B gets 100%");
    check(queryLong(dao, "SELECT COUNT(*) FROM guild_expedition_contrib WHERE run_id=" + run2
        + " AND character_id=711") == 0L, "denied damage creates no contribution or award");
    check(queryLong(dao, "SELECT dia FROM game_character WHERE id=711") == 100L, "A dia unchanged after guild 12");
    check(queryLong(dao, "SELECT dia FROM game_character WHERE id=712") == 120L, "B dia credited 120");
  }

  private static void verifyExpeditionSingleActiveStagePerGuild(P12WaveStateDao dao) throws Exception {
    long first = GuildExpeditionService.startExpedition(dao, 13, "Guild13", 9003, 400L);
    check(first > 0L, "first active run started");
    check(GuildExpeditionService.startExpedition(dao, 13, "Guild13", 9003, 400L) == 0L,
        "duplicate active stage returns 0L");
    long otherStage = GuildExpeditionService.startExpedition(dao, 13, "Guild13", 9004, 400L);
    check(otherStage > 0L && otherStage != first, "different stage allowed concurrently");
    check(GuildExpeditionService.recordBossDamage(dao, first, 721, "Lead721", 400L) == 0L, "defeat first");
    check(GuildExpeditionService.startExpedition(dao, 13, "Guild13", 9003, 400L) == 0L,
        "unsettled defeated run still blocks restart");
    GuildExpeditionService.settleAndDistributeDiamonds(dao, first, 50L, 721);
    long restarted = GuildExpeditionService.startExpedition(dao, 13, "Guild13", 9003, 400L);
    check(restarted > first, "settled stage can be restarted");
  }

  private static void verifyExpeditionOfficerAuthorityOnSettlement(P12WaveStateDao dao) throws Exception {
    long run1 = GuildExpeditionService.startExpedition(dao, 14, "Guild14", 9005, 500L);
    check(GuildExpeditionService.recordBossDamage(dao, run1, 733, "Member733", 500L) == 0L, "defeat run1");
    expectReject(() -> GuildExpeditionService.settleAndDistributeDiamonds(dao, run1, 80L, 0),
        "non-positive actor rejected");
    expectReject(() -> GuildExpeditionService.settleAndDistributeDiamonds(dao, run1, 80L, 733),
        "regular MEMBER rejected");
    expectReject(() -> GuildExpeditionService.settleAndDistributeDiamonds(dao, run1, 80L, 734),
        "other-guild MASTER rejected");
    var masterSplit = GuildExpeditionService.settleAndDistributeDiamonds(dao, run1, 80L, 731);
    check(masterSplit.shares().size() == 1 && masterSplit.shares().get(0).diamonds() == 80L,
        "MASTER settles run1");

    long run2 = GuildExpeditionService.startExpedition(dao, 14, "Guild14", 9006, 500L);
    check(GuildExpeditionService.recordBossDamage(dao, run2, 733, "Member733", 500L) == 0L, "defeat run2");
    var managerSplit = GuildExpeditionService.settleAndDistributeDiamonds(dao, run2, 60L, 732);
    check(managerSplit.shares().size() == 1 && managerSplit.shares().get(0).diamonds() == 60L,
        "MANAGER settles run2");
    check(queryLong(dao, "SELECT dia FROM game_character WHERE id=733") == 140L, "733 received both pools");
  }

  private static void verifyExpeditionEmptyEligibleContributorsSettlesZeroAndUnlocks(
      P12WaveStateDao dao) throws Exception {
    // (a) 独杀 Boss 的贡献者退会后，会长以 0 钻闭环并解锁同关卡重开
    long runA = GuildExpeditionService.startExpedition(dao, 16, "Guild16", 9007, 500L);
    check(runA > 0L, "empty-eligible leaver run started");
    check(GuildExpeditionService.recordBossDamage(dao, runA, 741, "SoloLeaver", 500L) == 0L,
        "solo leaver kills boss");
    try (Connection conn = dao.database().open(); Statement st = conn.createStatement()) {
      st.execute("DELETE FROM guild_member WHERE character_id=741");
    }
    check(GuildExpeditionService.startExpedition(dao, 16, "Guild16", 9007, 500L) == 0L,
        "unsettled run blocks restart before zero-payout settle");
    var splitA = GuildExpeditionService.settleAndDistributeDiamonds(dao, runA, 200L, 742);
    check(splitA.diamondPool() == 0L && splitA.totalDamage() == 0L && splitA.shares().isEmpty(),
        "leaver zero-payout result");
    check("CLEARED".equals(queryStr(dao, "SELECT state FROM guild_expedition_run WHERE run_id=" + runA))
        && queryLong(dao, "SELECT diamond_pool FROM guild_expedition_run WHERE run_id=" + runA) == 0L
        && queryLong(dao, "SELECT settled FROM guild_expedition_run WHERE run_id=" + runA) == 1L,
        "leaver run marked CLEARED with diamond_pool=0 settled=1");
    check(queryLong(dao, "SELECT dia FROM game_character WHERE id=741") == 0L
        && queryLong(dao, "SELECT dia FROM game_character WHERE id=742") == 0L,
        "leaver and master dia stay 0");
    check(queryLong(dao, "SELECT COUNT(*) FROM guild_expedition_claim_lock WHERE run_id=" + runA) == 0L,
        "no claim lock written on zero-payout settle");
    expectReject(() -> GuildExpeditionService.settleAndDistributeDiamonds(dao, runA, 200L, 742),
        "double settle rejected after leaver zero-payout");
    long restartedA = GuildExpeditionService.startExpedition(dao, 16, "Guild16", 9007, 500L);
    check(restartedA > runA, "stage unlocked for restart after leaver zero-payout");

    // 两场均在未领奖时获胜；先结算 17，再回 18，验证结算时也必须复查周锁。
    long runPrev = GuildExpeditionService.startExpedition(dao, 17, "Guild17", 9008, 500L);
    check(GuildExpeditionService.recordBossDamage(dao, runPrev, 743, "LockedSolo", 500L) == 0L,
        "743 clears stage 9008 in guild 17");
    setExpeditionMembership(dao, 743, 18, "MEMBER");
    long runB = GuildExpeditionService.startExpedition(dao, 18, "Guild18", 9008, 500L);
    check(GuildExpeditionService.recordBossDamage(dao, runB, 743, "LockedSolo", 500L) == 0L,
        "743 defeats guild 18 boss before either reward is claimed");
    setExpeditionMembership(dao, 743, 17, "MASTER");
    var splitPrev = GuildExpeditionService.settleAndDistributeDiamonds(dao, runPrev, 100L, 743);
    check(splitPrev.diamondPool() == 100L && splitPrev.shares().size() == 1, "743 claims in guild 17");
    setExpeditionMembership(dao, 743, 18, "MEMBER");
    expectReject(() -> GuildExpeditionService.settleAndDistributeDiamonds(dao, runB, 300L, 743),
        "non-officer rejected on zero-payout settle");
    var splitB = GuildExpeditionService.settleAndDistributeDiamonds(dao, runB, 300L, 744);
    check(splitB.diamondPool() == 0L && splitB.totalDamage() == 0L && splitB.shares().isEmpty(),
        "weekly-locked zero-payout result");
    check("CLEARED".equals(queryStr(dao, "SELECT state FROM guild_expedition_run WHERE run_id=" + runB))
        && queryLong(dao, "SELECT diamond_pool FROM guild_expedition_run WHERE run_id=" + runB) == 0L
        && queryLong(dao, "SELECT settled FROM guild_expedition_run WHERE run_id=" + runB) == 1L,
        "weekly-locked run marked CLEARED with diamond_pool=0 settled=1");
    check(queryLong(dao, "SELECT dia FROM game_character WHERE id=743") == 100L
        && queryLong(dao, "SELECT dia FROM game_character WHERE id=744") == 0L,
        "weekly-locked contributor gets no extra dia and master stays 0");
    expectReject(() -> GuildExpeditionService.settleAndDistributeDiamonds(dao, runB, 300L, 744),
        "double settle rejected after weekly-locked zero-payout");
    long restartedB = GuildExpeditionService.startExpedition(dao, 18, "Guild18", 9008, 500L);
    check(restartedB > runB, "stage unlocked for restart after weekly-locked zero-payout");

    // (c) 真实无历史伤害的异常 BOSS_DEFEATED 局仍抛出 BusinessRejectionException 且不置 settled=1
    try (Connection conn = dao.database().open(); Statement st = conn.createStatement()) {
      st.execute("INSERT INTO guild_expedition_run(guild_id,guild_name,stage_hash,boss_max_hp,"
          + "boss_remaining_hp,state,diamond_pool,settled,started_at) "
          + "VALUES(18,'Guild18',9009,500,0,'BOSS_DEFEATED',0,0,1)");
    }
    long anomalousRun = queryLong(dao,
        "SELECT run_id FROM guild_expedition_run WHERE guild_id=18 AND stage_hash=9009");
    expectReject(() -> GuildExpeditionService.settleAndDistributeDiamonds(dao, anomalousRun, 100L, 744),
        "zero historical damage anomaly still rejected");
    check(queryLong(dao, "SELECT settled FROM guild_expedition_run WHERE run_id=" + anomalousRun) == 0L,
        "anomalous run stays unsettled");
  }

  private static void setExpeditionMembership(P12WaveStateDao dao, int member, int guild, String grade)
      throws Exception {
    try (var conn=dao.database().open(); var row=conn.prepareStatement(
        "UPDATE guild_member SET guild_id=?,grade=? WHERE character_id=?")) {
      row.setInt(1,guild);
      row.setString(2,grade);
      row.setInt(3,member);
      check(row.executeUpdate()==1, "fixture membership changed");
    }
  }

  private static long readExpeditionTotalPoint(P12WaveStateDao dao, int characterId) {
    Map<String, Object> ov = new LinkedHashMap<>();
    GuildExpeditionService.handlePacket(dao, characterId, null,
        new Packet(GuildExpeditionService.OP_MY_STAGE_RECORDS, new byte[0]), ov);
    return ((Number) ov.get("TotalPoint")).longValue();
  }

  private static void testGuildExpeditionUnsupportedWriteOpcodes(P12WaveStateDao dao) {
    Map<String, Object> diaOv = new LinkedHashMap<>();
    GuildExpeditionService.handlePacket(dao, 401, null,
        new Packet(GuildExpeditionService.OP_GUILD_DISTRIBUTE_DIA, new byte[0]), diaOv);
    check(diaOv.get("Result") instanceof String
        && !"OK".equals(diaOv.get("Result"))
        && !"SUCCESS".equals(diaOv.get("Result")),
        "distribute dia rejects fake ok");
    Map<String, Object> siegeOv = new LinkedHashMap<>();
    GuildExpeditionService.handlePacket(dao, 401, null,
        new Packet(GuildExpeditionService.OP_GUILD_WITHDRAW_SIEGE, new byte[0]), siegeOv);
    check(siegeOv.get("Result") instanceof String
        && !"OK".equals(siegeOv.get("Result"))
        && !"SUCCESS".equals(siegeOv.get("Result")),
        "withdraw siege rejects fake ok");
    Map<String, Object> authOv = new LinkedHashMap<>();
    GuildExpeditionService.handlePacket(dao, 401, null,
        new Packet(GuildExpeditionService.OP_GUILD_UPDATE_AUTH, new byte[0]), authOv);
    check(Boolean.TRUE.equals(authOv.get("zenith.suppressUnresolvedReply"))
        && !Integer.valueOf(0).equals(authOv.get("Result")),
        "update auth suppresses fake success");
  }

  private static void testPartyMiniGameRealScoring(P12WaveStateDao dao) throws Exception {
    try (Connection conn = dao.database().open(); Statement stmt = conn.createStatement()) {
      stmt.execute("CREATE TABLE IF NOT EXISTS game_character("
          + "id INTEGER PRIMARY KEY, gold INTEGER NOT NULL DEFAULT 0, dia INTEGER NOT NULL DEFAULT 0)");
      stmt.execute("INSERT OR IGNORE INTO game_character(id, gold, dia) VALUES(500, 0, 0),(501, 0, 0),(502, 0, 0)");
    }
    for (int i = 0; i < 3; i++) {
      Map<String, Object> ov = new LinkedHashMap<>();
      PartyMiniGameService.handlePacket(dao, 500, null,
          new Packet(PartyMiniGameService.OP_END_EVENT_STAGE, new byte[0]), ov);
      check(!Integer.valueOf(0).equals(ov.get("Result")), "unstarted end packet rejected");
    }
    check(queryLong(dao, "SELECT COUNT(*) FROM minigame_match") == 0L, "unstarted end creates no room");
    check(queryLong(dao, "SELECT gold FROM game_character WHERE id=500") == 0L, "unstarted end grants zero gold");

    long m = PartyMiniGameService.autoMatch(dao, 501, "M1", 1);
    long m2 = PartyMiniGameService.autoMatch(dao, 502, "M2", 1);
    check(m > 0 && m == m2, "minigame matched");
    check(PartyMiniGameService.autoMatch(dao, 501, "M1", 1) == m, "single active room per player");
    check(!PartyMiniGameService.selectMode(dao, m, 502, 2), "non-host cannot select mode");
    check(PartyMiniGameService.selectMode(dao, m, 501, 2), "host mode changed");
    check(PartyMiniGameService.setReady(dao, m, 501, true), "ready 501");
    check(!PartyMiniGameService.startMatch(dao, m, 501, 10000L), "cannot start until all ready");
    check(PartyMiniGameService.setReady(dao, m, 502, true), "ready 502");
    check(!PartyMiniGameService.startMatch(dao, m, 502, 10000L), "non-host cannot start");
    check(PartyMiniGameService.startMatch(dao, m, 501, 10000L), "host started");

    expectReject(() -> PartyMiniGameService.performAction(dao, m, 502, 2, 14000L), "out of turn action");
    var a1 = PartyMiniGameService.performAction(dao, m, 501, 6, 15000L);
    check(a1.newPos() == 6 && a1.deltaScore() == 105 && a1.nextActorId() == 502,
        "roll 6 -> tile 6 bonus 45 => 105 and rotates to 502");
    var a2 = PartyMiniGameService.performAction(dao, m, 502, 2, 16000L);
    check(a2.newPos() == 2 && a2.deltaScore() == 25 && a2.nextActorId() == 501,
        "roll 2 -> tile 2 => 25 and rotates to 501");
    expectReject(() -> PartyMiniGameService.goalEventStage(dao, m, 501, 20000L), "goal before lap");
    expectReject(() -> PartyMiniGameService.endEventStage(dao, m, 25000L), "early end rejected");

    PartyMiniGameService.performAction(dao, m, 501, 6, 21000L);
    PartyMiniGameService.performAction(dao, m, 502, 2, 22000L);
    PartyMiniGameService.performAction(dao, m, 501, 6, 23000L);
    PartyMiniGameService.performAction(dao, m, 502, 2, 24000L);
    var lapMove = PartyMiniGameService.performAction(dao, m, 501, 6, 25000L);
    check(lapMove.newPos() == 0, "501 completed full lap");
    var late = PartyMiniGameService.performAction(dao, m, 502, 4, 250000L);
    check(late.timeOverCount() == 1 && late.deltaScore() == 0, "timeout recorded");

    long lap = PartyMiniGameService.goalEventStage(dao, m, 501, 40000L);
    check(lap == 30000L, "real lap ms");
    long scoreAfterGoal = queryLong(dao,
        "SELECT score FROM minigame_player WHERE match_id=" + m + " AND character_id=501");
    expectReject(() -> PartyMiniGameService.goalEventStage(dao, m, 501, 41000L), "duplicate goal");
    check(queryLong(dao,
        "SELECT score FROM minigame_player WHERE match_id=" + m + " AND character_id=501") == scoreAfterGoal,
        "duplicate goal keeps score unchanged");

    PartyMiniGameService.performAction(dao, m, 501, 1, 42000L);
    PartyMiniGameService.performAction(dao, m, 502, 1, 43000L);
    expectReject(() -> PartyMiniGameService.performAction(dao, m, 501, 1, 44000L), "exceeds max_rounds");

    var end1 = PartyMiniGameService.endEventStage(dao, m, 50000L);
    var end2 = PartyMiniGameService.endEventStage(dao, m, 50000L);
    check(end1.newlySettled() && !end2.newlySettled(), "end stage idempotent");
    var winner = end1.rankings().get(0);
    check(winner.characterId() == 501 && winner.rewardGold() > end1.rankings().get(1).rewardGold(),
        "winner reward higher");
    check(queryLong(dao, "SELECT gold FROM game_character WHERE id=501") == winner.rewardGold(),
        "winner gold credited once");

    long capRoom = PartyMiniGameService.autoMatch(dao, 511, "C1", 3);
    check(PartyMiniGameService.autoMatch(dao, 512, "C2", 3) == capRoom, "cap player 2");
    check(PartyMiniGameService.autoMatch(dao, 513, "C3", 3) == capRoom, "cap player 3");
    check(PartyMiniGameService.autoMatch(dao, 514, "C4", 3) == capRoom, "cap player 4");
    long overflowRoom = PartyMiniGameService.autoMatch(dao, 515, "C5", 3);
    check(overflowRoom > 0L && overflowRoom != capRoom, "5th player routed to new lobby");

    verifyMiniGameAfkAndAuthGuards(dao);
    verifyMiniGameWireDecodeArraysAndSerials(dao);
    verifyMiniGameBroadcastAndFivePushes(dao);
  }

  private static void verifyMiniGameAfkAndAuthGuards(P12WaveStateDao dao) throws Exception {
    try (Connection conn = dao.database().open(); Statement stmt = conn.createStatement()) {
      stmt.execute("INSERT OR IGNORE INTO game_character(id, gold, dia) VALUES"
          + "(521, 0, 0),(522, 0, 0),(523, 0, 0),(524, 0, 0),(531, 0, 0),(532, 0, 0)");
    }
    // 1) Zero-action AFK timeout grants 0 gold and closes match
    long afkMatch = PartyMiniGameService.autoMatch(dao, 521, "AFK1", 4);
    check(PartyMiniGameService.autoMatch(dao, 522, "AFK2", 4) == afkMatch, "afk pair matched");
    check(PartyMiniGameService.setReady(dao, afkMatch, 521, true), "afk 521 ready");
    check(PartyMiniGameService.setReady(dao, afkMatch, 522, true), "afk 522 ready");
    long afkStart = 100_000L;
    check(PartyMiniGameService.startMatch(dao, afkMatch, 521, afkStart), "afk match started");
    var afkEnd = PartyMiniGameService.endEventStage(dao, afkMatch, 521, afkStart + 181_000L);
    check(afkEnd.newlySettled(), "afk timeout settles match");
    check("ENDED".equals(queryStr(dao, "SELECT state FROM minigame_match WHERE match_id=" + afkMatch)),
        "afk match ended");
    check(queryLong(dao, "SELECT reward_granted FROM minigame_match WHERE match_id=" + afkMatch) == 1L,
        "afk match marked reward_granted");
    check(queryLong(dao, "SELECT gold FROM game_character WHERE id=521") == 0L, "afk 521 gold delta 0");
    check(queryLong(dao, "SELECT gold FROM game_character WHERE id=522") == 0L, "afk 522 gold delta 0");
    check(afkEnd.rankings().stream().allMatch(r -> r.rewardGold() == 0L), "afk rows zero reward");

    // 2) Partial AFK in normal match: actor gets reward, 0-action player gets 0 gold
    long partialMatch = PartyMiniGameService.autoMatch(dao, 523, "ACT1", 5);
    check(PartyMiniGameService.autoMatch(dao, 524, "AFK3", 5) == partialMatch, "partial pair matched");
    check(PartyMiniGameService.setReady(dao, partialMatch, 523, true), "partial 523 ready");
    check(PartyMiniGameService.setReady(dao, partialMatch, 524, true), "partial 524 ready");
    check(PartyMiniGameService.startMatch(dao, partialMatch, 523, afkStart), "partial match started");
    PartyMiniGameService.performAction(dao, partialMatch, 523, 6, afkStart + 1_000L);
    var partialEnd = PartyMiniGameService.endEventStage(dao, partialMatch, 523, afkStart + 181_000L);
    check(partialEnd.newlySettled(), "partial afk timeout settles");
    check(queryLong(dao, "SELECT gold FROM game_character WHERE id=523") > 0L, "active player rewarded");
    check(queryLong(dao, "SELECT gold FROM game_character WHERE id=524") == 0L, "0-action player gets 0 gold");

    // 3) Rejection suppression on OP_GOAL_EVENT_STAGE & OP_END_EVENT_STAGE + non-host single-goal guard
    long goalMatch = PartyMiniGameService.autoMatch(dao, 531, "HOST", 6);
    check(PartyMiniGameService.autoMatch(dao, 532, "GUEST", 6) == goalMatch, "goal pair matched");
    check(PartyMiniGameService.setReady(dao, goalMatch, 531, true), "531 ready");
    check(PartyMiniGameService.setReady(dao, goalMatch, 532, true), "532 ready");
    long liveStart = System.currentTimeMillis();
    check(PartyMiniGameService.startMatch(dao, goalMatch, 531, liveStart), "goal match started");

    Map<String, Object> goalRej = new LinkedHashMap<>();
    PartyMiniGameService.handlePacket(dao, 531, null,
        new Packet(PartyMiniGameService.OP_GOAL_EVENT_STAGE, new byte[0]), goalRej);
    check(Integer.valueOf(1).equals(goalRej.get("Result"))
        && Boolean.TRUE.equals(goalRej.get("zenith.suppressUnresolvedReply")),
        "goal before lap rejected and suppressed");

    Map<String, Object> earlyEndRej = new LinkedHashMap<>();
    PartyMiniGameService.handlePacket(dao, 531, null,
        new Packet(PartyMiniGameService.OP_END_EVENT_STAGE, new byte[0]), earlyEndRej);
    check(Integer.valueOf(1).equals(earlyEndRej.get("Result"))
        && Boolean.TRUE.equals(earlyEndRej.get("zenith.suppressUnresolvedReply")),
        "early end rejected and suppressed");

    PartyMiniGameService.performAction(dao, goalMatch, 531, 6, liveStart + 100L);
    PartyMiniGameService.performAction(dao, goalMatch, 532, 1, liveStart + 200L);
    PartyMiniGameService.performAction(dao, goalMatch, 531, 6, liveStart + 300L);
    PartyMiniGameService.performAction(dao, goalMatch, 532, 1, liveStart + 400L);
    PartyMiniGameService.performAction(dao, goalMatch, 531, 6, liveStart + 500L);
    PartyMiniGameService.performAction(dao, goalMatch, 532, 1, liveStart + 600L);
    PartyMiniGameService.performAction(dao, goalMatch, 531, 6, liveStart + 700L);
    PartyMiniGameService.goalEventStage(dao, goalMatch, 531, liveStart + 800L);

    Map<String, Object> nonHostEnd = new LinkedHashMap<>();
    PartyMiniGameService.handlePacket(dao, 532, null,
        new Packet(PartyMiniGameService.OP_END_EVENT_STAGE, new byte[0]), nonHostEnd);
    check(Integer.valueOf(1).equals(nonHostEnd.get("Result"))
        && Boolean.TRUE.equals(nonHostEnd.get("zenith.suppressUnresolvedReply")),
        "non-host cannot truncate match on single goal");
    check("PLAYING".equals(queryStr(dao, "SELECT state FROM minigame_match WHERE match_id=" + goalMatch)),
        "match remains PLAYING after non-host rejection");

    Map<String, Object> hostEnd = new LinkedHashMap<>();
    PartyMiniGameService.handlePacket(dao, 531, null,
        new Packet(PartyMiniGameService.OP_END_EVENT_STAGE, new byte[0]), hostEnd);
    check(Integer.valueOf(0).equals(hostEnd.get("Result"))
        && !Boolean.TRUE.equals(hostEnd.get("zenith.suppressUnresolvedReply")),
        "host can settle after goal");
    check("ENDED".equals(queryStr(dao, "SELECT state FROM minigame_match WHERE match_id=" + goalMatch)),
        "match ENDED after host settlement");
  }

  private static void verifyMiniGameWireDecodeArraysAndSerials(P12WaveStateDao dao) throws Exception {
    Session guest = new Session("mg-wire-501", null, null);
    guest.characterId(501);
    guest.playerSerial(11);
    guest.account("Guest501");

    Session host = new Session("mg-wire-502", null, null);
    host.characterId(502);
    host.playerSerial(27);
    host.account("Host502");

    // 1) Malformed payloads rejected without mutating state
    Map<String, Object> badAuto = sendMiniGame(
        dao, host, PartyMiniGameService.OP_AUTO_MATCHING, new byte[] {1, 2});
    check(Integer.valueOf(1).equals(badAuto.get("Result")), "truncated AutoMatching rejected");
    Map<String, Object> badMode = sendMiniGame(
        dao, host, PartyMiniGameService.OP_AUTO_MATCHING, new PacketWriter().u32(0).toByteArray());
    check(Integer.valueOf(1).equals(badMode.get("Result")), "modeType=0 AutoMatching rejected");

    // 2) Host (charId=502, serial=27) creates room with modeType=2; Guest (charId=501, serial=11) joins
    byte[] mode2Body = new PacketWriter().u32(2).toByteArray();
    Map<String, Object> autoHostWire = sendMiniGameAndDecode(
        dao, host, PartyMiniGameService.OP_AUTO_MATCHING, mode2Body);
    check(((Number) autoHostWire.get("Result")).intValue() == 0, "host AutoMatching modeType=2 ok");
    Map<String, Object> autoGuestWire = sendMiniGameAndDecode(
        dao, guest, PartyMiniGameService.OP_AUTO_MATCHING, mode2Body);
    check(((Number) autoGuestWire.get("Result")).intValue() == 0, "guest AutoMatching modeType=2 ok");

    long matchId = queryLong(dao,
        "SELECT match_id FROM minigame_match WHERE host_id=502 AND state='LOBBY' ORDER BY match_id DESC LIMIT 1");
    check(matchId > 0L, "wire match created with host=502");
    check(queryLong(dao, "SELECT mode_type FROM minigame_match WHERE match_id=" + matchId) == 2L,
        "AutoMatching persisted mode_type=2");
    check(PartyMiniGameService.resolvePlayerSerial(matchId, 501) == 11
        && PartyMiniGameService.resolvePlayerSerial(matchId, 502) == 27,
        "playerSerial mapping registered for both members");

    // 3) SelectMode with modeType=2 (and test non-host/malformed rejection)
    Map<String, Object> nonHostSel = sendMiniGame(
        dao, guest, PartyMiniGameService.OP_SELECT_MODE, new PacketWriter().u32(3).toByteArray());
    check(Integer.valueOf(1).equals(nonHostSel.get("Result")), "non-host SelectMode rejected");
    Map<String, Object> badSel = sendMiniGame(
        dao, host, PartyMiniGameService.OP_SELECT_MODE, new byte[] {2});
    check(Integer.valueOf(1).equals(badSel.get("Result")), "truncated SelectMode rejected");

    Packet selectModeReply = encodeMiniGameReply(
        dao, host, PartyMiniGameService.OP_SELECT_MODE, mode2Body);
    check(queryLong(dao, "SELECT mode_type FROM minigame_match WHERE match_id=" + matchId) == 2L,
        "SelectMode kept mode_type=2");
    Map<String, Object> selectDecoded = decodeSelectModeReply(selectModeReply.body());
    check(((Number) selectDecoded.get("Result")).intValue() == 0, "SelectMode wire Result=0");
    check(((Number) selectDecoded.get("ActorSerial")).intValue() == 27, "SelectMode wire ActorSerial=27");
    check(((Number) selectDecoded.get("Type")).intValue() == 2, "SelectMode wire Type=2");
    check(List.of(11, 27).equals(selectDecoded.get("PlayerSerialList")),
        "SelectMode wire PlayerSerialList=[11, 27]");

    // 4) Ready(true) -> Ready(false) cancels ready and blocks Start -> Ready(true) allows Start
    Map<String, Object> badReady = sendMiniGame(
        dao, guest, PartyMiniGameService.OP_READY, new byte[] {2});
    check(Integer.valueOf(1).equals(badReady.get("Result")), "invalid bool byte Ready rejected");
    Map<String, Object> hostReady = sendMiniGameAndDecode(
        dao, host, PartyMiniGameService.OP_READY, new byte[] {1});
    check(((Number) hostReady.get("Result")).intValue() == 0
        && Boolean.TRUE.equals(hostReady.get("IsReady")), "host Ready(true) wire ok");
    Map<String, Object> guestReadyTrue = sendMiniGameAndDecode(
        dao, guest, PartyMiniGameService.OP_READY, new byte[] {1});
    check(Boolean.TRUE.equals(guestReadyTrue.get("IsReady")), "guest Ready(true) wire ok");
    Map<String, Object> guestReadyFalse = sendMiniGameAndDecode(
        dao, guest, PartyMiniGameService.OP_READY, new byte[] {0});
    check(((Number) guestReadyFalse.get("Result")).intValue() == 0
        && Boolean.FALSE.equals(guestReadyFalse.get("IsReady")), "guest Ready(false) wire ok");
    check(queryLong(dao,
        "SELECT is_ready FROM minigame_player WHERE match_id=" + matchId + " AND character_id=501") == 0L,
        "DB is_ready=0 after Ready(false)");
    Map<String, Object> blockedStart = sendMiniGameAndDecode(
        dao, host, PartyMiniGameService.OP_START, new byte[0]);
    check(((Number) blockedStart.get("Result")).intValue() == 1, "Start rejected while guest unready");
    Map<String, Object> guestReReady = sendMiniGameAndDecode(
        dao, guest, PartyMiniGameService.OP_READY, new byte[] {1});
    check(Boolean.TRUE.equals(guestReReady.get("IsReady")), "guest re-ready wire ok");

    // 5) Set non-default board_index=3 in DB and verify Start wire reply aligns with first actor (501->11)
    try (Connection conn = dao.database().open(); Statement stmt = conn.createStatement()) {
      stmt.execute("UPDATE minigame_match SET board_index=3 WHERE match_id=" + matchId);
    }
    Map<String, Object> badStart = sendMiniGame(
        dao, host, PartyMiniGameService.OP_START, new byte[] {1, 2});
    check(Integer.valueOf(1).equals(badStart.get("Result")), "truncated Start rejected");
    Map<String, Object> startWire = sendMiniGameAndDecode(
        dao, host, PartyMiniGameService.OP_START, new byte[0]);
    check(((Number) startWire.get("Result")).intValue() == 0, "Start wire Result=0");
    check(((Number) startWire.get("FirstPlayerIndex")).longValue() == 0L,
        "Start FirstPlayerIndex=0 for charId=501");
    check(((Number) startWire.get("MarbleBoardIndex")).longValue() == 3L,
        "Start MarbleBoardIndex matches DB board_index=3");
    check(((Number) startWire.get("ActorSerial")).intValue() == 11,
        "Start ActorSerial points to first actor serial=11 (not host 27)");
    check(queryLong(dao, "SELECT active_actor_id FROM minigame_match WHERE match_id=" + matchId) == 501L,
        "DB active_actor_id=501");

    // 6) Action wire reply uses scene serials (11 -> 27, never DB id 502) and rejects malformed payloads
    Map<String, Object> badAction = sendMiniGame(
        dao, guest, PartyMiniGameService.OP_ACTION, new byte[] {1, 2, 3});
    check(Integer.valueOf(1).equals(badAction.get("Result")), "truncated Action rejected");
    Map<String, Object> act1 = sendMiniGameAndDecode(
        dao, guest, PartyMiniGameService.OP_ACTION, new PacketWriter().u32(0).toByteArray());
    check(((Number) act1.get("Result")).intValue() == 0, "Action 1 Result=0");
    check(((Number) act1.get("ActorSerial")).intValue() == 11, "Action 1 ActorSerial=11");
    check(((Number) act1.get("NextActorSerial")).intValue() == 27,
        "Action 1 NextActorSerial=27 (not DB charId 502)");
    long dice1 = ((Number) act1.get("DiceNumber")).longValue();
    check(dice1 >= 1L && dice1 <= 6L, "Action 1 DiceNumber in 1..6");

    Map<String, Object> act2 = sendMiniGameAndDecode(
        dao, host, PartyMiniGameService.OP_ACTION, new byte[0]);
    check(((Number) act2.get("Result")).intValue() == 0, "Action 2 Result=0");
    check(((Number) act2.get("ActorSerial")).intValue() == 27, "Action 2 ActorSerial=27");
    check(((Number) act2.get("NextActorSerial")).intValue() == 11,
        "Action 2 NextActorSerial=11 (not DB charId 501)");

    // 7) Complete a lap for guest (501), report GoalEventStage, then EndEventStage and decode Rank array
    try (Connection conn = dao.database().open(); Statement stmt = conn.createStatement()) {
      stmt.execute("UPDATE minigame_player SET laps_completed=1, score=320 WHERE match_id="
          + matchId + " AND character_id=501");
      stmt.execute("UPDATE minigame_player SET score=140 WHERE match_id="
          + matchId + " AND character_id=502");
    }
    Map<String, Object> badGoal = sendMiniGame(
        dao, guest, PartyMiniGameService.OP_GOAL_EVENT_STAGE, new byte[] {1});
    check(Integer.valueOf(1).equals(badGoal.get("Result")), "truncated GoalEventStage rejected");
    Map<String, Object> goalWire = sendMiniGameAndDecode(
        dao, guest, PartyMiniGameService.OP_GOAL_EVENT_STAGE,
        new PacketWriter().f32(999.0f).toByteArray());
    check(((Number) goalWire.get("PlayerSerial")).intValue() == 11, "GoalEventStage PlayerSerial=11");
    check(((Number) goalWire.get("LapTime")).floatValue() > 0.0f
        && ((Number) goalWire.get("LapTime")).floatValue() < 900.0f,
        "GoalEventStage uses server-authoritative LapTime");

    Map<String, Object> badEnd = sendMiniGame(
        dao, host, PartyMiniGameService.OP_END_EVENT_STAGE, new byte[] {1, 2});
    check(Integer.valueOf(1).equals(badEnd.get("Result")), "oversized EndEventStage rejected");
    Packet endReply = encodeMiniGameReply(
        dao, host, PartyMiniGameService.OP_END_EVENT_STAGE, new byte[0]);
    Map<String, Object> endDecoded = decodeEndEventStageReply(endReply.body());
    check(Boolean.TRUE.equals(endDecoded.get("IsFinalSector")), "EndEventStage IsFinalSector=true");
    @SuppressWarnings("unchecked")
    List<Map<String, Object>> ranks = (List<Map<String, Object>>) endDecoded.get("Rank");
    check(ranks.size() == 2, "EndEventStage Rank array size=2");
    var expectedEnd = PartyMiniGameService.endEventStage(dao, matchId, System.currentTimeMillis());
    check(expectedEnd.rankings().size() == 2, "expected rankings size=2");
    for (int i = 0; i < 2; i++) {
      var expectedRow = expectedEnd.rankings().get(i);
      Map<String, Object> wireRow = ranks.get(i);
      check(((Number) wireRow.get("Rank")).intValue() == expectedRow.rank(), "Rank order " + i);
      int expectedSerial = expectedRow.characterId() == 501 ? 11 : 27;
      check(((Number) wireRow.get("PlayerSerial")).intValue() == expectedSerial,
          "Rank PlayerSerial " + i);
      check(((Number) wireRow.get("Score")).intValue() == expectedRow.score(), "Rank Score " + i);
      check(((Number) wireRow.get("RewardGold")).longValue() == expectedRow.rewardGold(),
          "Rank RewardGold " + i);
    }
    check(((Number) ranks.get(0).get("PlayerSerial")).intValue() == 11
        && ((Number) ranks.get(1).get("PlayerSerial")).intValue() == 27,
        "Rank 1 is serial=11 (score=320+) and Rank 2 is serial=27 (score=140)");
    check(!PartyMiniGameService.hasRoom(matchId), "room cleared after EndEventStage");
    check(PartyMiniGameService.resolvePlayerSerial(matchId, 501) == 501
        && PartyMiniGameService.resolvePlayerSerial(matchId, 502) == 502,
        "MATCH_PLAYER_SERIALS cleared after EndEventStage so resolvePlayerSerial falls back to characterId");
  }

  private static Map<String, Object> sendMiniGame(
      P12WaveStateDao dao, Session session, int opcode, byte[] body) {
    Map<String, Object> ov = new LinkedHashMap<>();
    PartyMiniGameService.handlePacket(dao, session.characterId(), session, new Packet(opcode, body), ov);
    return ov;
  }

  private static Packet encodeMiniGameReply(
      P12WaveStateDao dao, Session session, int opcode, byte[] body) {
    Map<String, Object> ov = sendMiniGame(dao, session, opcode, body);
    var route = P12BinaryWireCodec.route(opcode);
    check(route != null && route.emitsReply(), "route exists for op=0x" + Integer.toHexString(opcode));
    return P12BinaryWireCodec.encodeReply(route, ov);
  }

  private static Map<String, Object> sendMiniGameAndDecode(
      P12WaveStateDao dao, Session session, int opcode, byte[] body) {
    Packet reply = encodeMiniGameReply(dao, session, opcode, body);
    return P12BinaryWireCodec.decodeReply(P12BinaryWireCodec.route(opcode), reply.body());
  }

  private static Map<String, Object> decodeSelectModeReply(byte[] body) {
    var route = P12BinaryWireCodec.route(PartyMiniGameService.OP_SELECT_MODE);
    PacketReader reader = new PacketReader(body);
    Map<String, Object> out = new LinkedHashMap<>();
    out.put("Result", (int) reader.u32());
    out.put("ActorSerial", (int) reader.u32());
    out.put("Type", (int) reader.u32());
    var listField = route.fields().get(3);
    check(reader.u16() == listField.tag16(), "PlayerSerialList tag16");
    check(reader.u16() == P12BinaryWireCodec.ARRAY_TYPE_TAG, "PlayerSerialList ARRAY_TYPE_TAG");
    int count = (int) reader.u32();
    List<Integer> serials = new ArrayList<>(count);
    for (int i = 0; i < count; i++) {
      serials.add((int) reader.u32());
    }
    out.put("PlayerSerialList", serials);
    check(reader.remaining() == 0, "SelectMode reply has no unread trailing bytes");
    return out;
  }

  private static Map<String, Object> decodeEndEventStageReply(byte[] body) {
    var route = P12BinaryWireCodec.route(PartyMiniGameService.OP_END_EVENT_STAGE);
    PacketReader reader = new PacketReader(body);
    Map<String, Object> out = new LinkedHashMap<>();
    var rankField = route.fields().get(0);
    check(reader.u16() == rankField.tag16(), "Rank tag16");
    check(reader.u16() == P12BinaryWireCodec.ARRAY_TYPE_TAG, "Rank ARRAY_TYPE_TAG");
    int count = (int) reader.u32();
    List<Map<String, Object>> ranks = new ArrayList<>(count);
    for (int i = 0; i < count; i++) {
      check(reader.u16() == P12BinaryWireCodec.itemTag16(i), "Rank itemTag16 " + i);
      check(reader.u16() == PartyMiniGameService.RANK_ENTRY_TYPE16, "Rank RANK_ENTRY_TYPE16 " + i);
      Map<String, Object> row = new LinkedHashMap<>();
      row.put("Rank", (int) reader.u32());
      row.put("PlayerSerial", (int) reader.u32());
      int codeUnits = reader.u16();
      byte[] rawStr = reader.bytes(codeUnits * 2);
      check(codeUnits >= 1 && rawStr[rawStr.length - 1] == 0 && rawStr[rawStr.length - 2] == 0,
          "Rank PlayerName null-terminated wstring");
      row.put("PlayerName", new String(rawStr, 0, rawStr.length - 2, StandardCharsets.UTF_16LE));
      row.put("Score", (int) reader.u32());
      row.put("LapTimeMs", reader.u64());
      row.put("RewardGold", reader.u64());
      ranks.add(row);
    }
    out.put("Rank", ranks);
    int isFinal = reader.u8();
    check(isFinal <= 1, "IsFinalSector valid bool");
    out.put("IsFinalSector", isFinal == 1);
    check(reader.remaining() == 0, "EndEventStage reply has no unread trailing bytes");
    return out;
  }

  private static void verifyMiniGameBroadcastAndFivePushes(P12WaveStateDao dao) throws Exception {
    try (Connection conn = dao.database().open(); Statement stmt = conn.createStatement()) {
      stmt.execute("INSERT OR IGNORE INTO game_character(id, gold, dia) VALUES"
          + "(601, 0, 0),(602, 0, 0),(603, 0, 0),(604, 0, 0),(611, 0, 0),(612, 0, 0),(613, 0, 0)");
    }
    Session s1 = createMiniGameSession("mg-s1", 601, 6001, "Hero1");
    Session s2 = createMiniGameSession("mg-s2", 602, 6002, "Hero2");
    Session s3 = createMiniGameSession("mg-s3", 603, 6003, "Hero3");
    Session s4 = createMiniGameSession("mg-s4", 604, 6004, "Outsider");
    Map<String, List<Packet>> inbox = new LinkedHashMap<>();
    inbox.put(s1.id(), new ArrayList<>());
    inbox.put(s2.id(), new ArrayList<>());
    inbox.put(s3.id(), new ArrayList<>());
    inbox.put(s4.id(), new ArrayList<>());
    PartyMiniGameService.setPacketSender(
        (sess, pkt) -> inbox.computeIfAbsent(sess.id(), ignored -> new ArrayList<>()).add(pkt));
    try {
      long outsiderMatch = PartyMiniGameService.autoMatch(dao, 604, "Outsider", 99);
      PartyMiniGameBroadcaster.register(outsiderMatch, 604, s4);

      Map<String, Object> ov = new LinkedHashMap<>();
      PartyMiniGameService.handlePacket(dao, 601, s1, new Packet(PartyMiniGameService.OP_AUTO_MATCHING, new byte[0]), ov);
      check(Integer.valueOf(0).equals(ov.get("Result")), "s1 auto match ok");
      ov.clear();
      PartyMiniGameService.handlePacket(dao, 602, s2, new Packet(PartyMiniGameService.OP_AUTO_MATCHING, new byte[0]), ov);
      check(Integer.valueOf(0).equals(ov.get("Result")), "s2 auto match ok");
      ov.clear();
      PartyMiniGameService.handlePacket(dao, 603, s3, new Packet(PartyMiniGameService.OP_AUTO_MATCHING, new byte[0]), ov);
      check(Integer.valueOf(0).equals(ov.get("Result")), "s3 auto match ok");
      long matchId = queryLong(dao, "SELECT match_id FROM minigame_player WHERE character_id=601");
      check(PartyMiniGameService.roomSessionCount(matchId) == 3, "3 sessions registered in room");
      check(inbox.values().stream().allMatch(List::isEmpty), "auto matching emits 0 broadcasts");

      // SelectMode broadcast to teammates only
      ov.clear();
      PartyMiniGameService.handlePacket(dao, 601, s1, new Packet(PartyMiniGameService.OP_SELECT_MODE, new byte[0]), ov);
      check(Integer.valueOf(0).equals(ov.get("Result")), "select mode ok");
      check(inbox.get(s1.id()).isEmpty(), "select mode not echoed to requester");
      check(inbox.get(s2.id()).size() == 1 && inbox.get(s3.id()).size() == 1, "teammates receive SelectMode");
      Map<String, Object> decMode = decodeSelectModeReply(inbox.get(s2.id()).get(0).body());
      check(((Number) decMode.get("ActorSerial")).intValue() == 6001
          && ((Number) decMode.get("Type")).intValue() == 1, "SelectMode fields decoded");
      check(inbox.get(s4.id()).isEmpty(), "outsider gets 0 SelectMode frames");
      inbox.values().forEach(List::clear);

      // Ready broadcast for all 3 players
      for (Session readySess : List.of(s1, s2, s3)) {
        ov.clear();
        PartyMiniGameService.handlePacket(dao, readySess.characterId(), readySess,
            new Packet(PartyMiniGameService.OP_READY, new byte[0]), ov);
        check(Integer.valueOf(0).equals(ov.get("Result")), "ready ok");
        check(inbox.get(readySess.id()).isEmpty(), "ready not echoed to requester");
        for (Session peer : List.of(s1, s2, s3)) {
          if (peer == readySess) {
            continue;
          }
          check(inbox.get(peer.id()).size() == 1, "peer receives Ready");
          Map<String, Object> decReady = P12BinaryWireCodec.decodeS2c(
              PartyMiniGameBroadcaster.S2C_READY, inbox.get(peer.id()).get(0).body());
          check(Boolean.TRUE.equals(decReady.get("IsReady"))
              && ((Number) decReady.get("ActorSerial")).intValue() == readySess.playerSerial(),
              "Ready fields decoded");
        }
        check(inbox.get(s4.id()).isEmpty(), "outsider gets 0 Ready frames");
        inbox.values().forEach(List::clear);
      }

      // Rejected non-host Start -> 0 broadcasts
      ov.clear();
      PartyMiniGameService.handlePacket(dao, 602, s2, new Packet(PartyMiniGameService.OP_START, new byte[0]), ov);
      check(Integer.valueOf(1).equals(ov.get("Result")), "non-host start rejected");
      check(inbox.values().stream().allMatch(List::isEmpty), "rejected start emits 0 broadcasts");

      // Host Start -> teammates receive Start
      ov.clear();
      PartyMiniGameService.handlePacket(dao, 601, s1, new Packet(PartyMiniGameService.OP_START, new byte[0]), ov);
      check(Integer.valueOf(0).equals(ov.get("Result")), "host start ok");
      check(inbox.get(s1.id()).isEmpty(), "start not echoed to requester");
      check(inbox.get(s2.id()).size() == 1 && inbox.get(s3.id()).size() == 1, "teammates receive Start");
      Map<String, Object> decStart = P12BinaryWireCodec.decodeS2c(
          PartyMiniGameBroadcaster.S2C_START, inbox.get(s2.id()).get(0).body());
      check(((Number) decStart.get("MarbleBoardIndex")).longValue() == 1L
          && ((Number) decStart.get("ActorSerial")).intValue() == 6001, "Start fields decoded");
      check(inbox.get(s4.id()).isEmpty(), "outsider gets 0 Start frames");
      inbox.values().forEach(List::clear);

      // Rejected out-of-turn Action -> 0 broadcasts
      ov.clear();
      PartyMiniGameService.handlePacket(dao, 602, s2, new Packet(PartyMiniGameService.OP_ACTION, new byte[0]), ov);
      check(Integer.valueOf(1).equals(ov.get("Result")), "out-of-turn action rejected");
      check(inbox.values().stream().allMatch(List::isEmpty), "rejected action emits 0 broadcasts");

      // Valid Action by s1 -> teammates get Action(55283) + pushes via broadcaster;
      // actor s1 gets 0 direct pushes and instead receives queued pushes via PUSH_PACKETS_KEY
      ov.clear();
      PartyMiniGameService.handlePacket(dao, 601, s1, new Packet(PartyMiniGameService.OP_ACTION, new byte[0]), ov);
      check(Integer.valueOf(0).equals(ov.get("Result")), "s1 action ok");
      check(inbox.get(s1.id()).isEmpty(),
          "requester receives 0 direct broadcasts during OP_ACTION (deferred to PUSH_PACKETS_KEY)");
      for (Session peer : List.of(s2, s3)) {
        List<Packet> actPkts = inbox.get(peer.id()).stream()
            .filter(p -> p.opcode() == PartyMiniGameBroadcaster.S2C_ACTION).toList();
        check(actPkts.size() == 1, "teammate receives 1 Action broadcast");
        Map<String, Object> decAct = P12BinaryWireCodec.decodeS2c(
            PartyMiniGameBroadcaster.S2C_ACTION, actPkts.get(0).body());
        check(((Number) decAct.get("ActorSerial")).intValue() == 6001
            && ((Number) decAct.get("NextActorSerial")).intValue() == 6002,
            "Action broadcast fields match");
      }
      List<Packet> actorActionPushes = extractQueuedPushes(ov);
      List<Packet> actorPtPkts = actorActionPushes.stream()
          .filter(p -> p.opcode() == PartyMiniGameBroadcaster.S2C_CHANGED_EVENT_POINT).toList();
      check(actorPtPkts.size() == 1, "actor queued 1 ChangedEventPoint push in PUSH_PACKETS_KEY");
      List<Map.Entry<byte[], byte[]>> actorPtEntries = P12BinaryWireCodec.decodeFixedMapS2c(
          PartyMiniGameBroadcaster.S2C_CHANGED_EVENT_POINT, actorPtPkts.get(0).body(), 4, 4);
      check(actorPtEntries.size() == 3, "actor ChangedEventPoint contains all 3 room players");
      check(new PacketReader(actorPtEntries.get(0).getKey()).u32() == 6001L
          && new PacketReader(actorPtEntries.get(0).getValue()).u32() > 0L,
          "actor ChangedEventPoint entry matches s1 score");
      for (Session peer : List.of(s2, s3)) {
        List<Packet> ptPkts = inbox.get(peer.id()).stream()
            .filter(p -> p.opcode() == PartyMiniGameBroadcaster.S2C_CHANGED_EVENT_POINT).toList();
        check(ptPkts.size() == 1, "teammate receives ChangedEventPoint push");
        List<Map.Entry<byte[], byte[]>> entries = P12BinaryWireCodec.decodeFixedMapS2c(
            PartyMiniGameBroadcaster.S2C_CHANGED_EVENT_POINT, ptPkts.get(0).body(), 4, 4);
        check(entries.size() == 3, "ChangedEventPoint contains all 3 room players");
        PacketReader kr = new PacketReader(entries.get(0).getKey());
        PacketReader vr = new PacketReader(entries.get(0).getValue());
        check(kr.u32() == 6001L && vr.u32() > 0L, "ChangedEventPoint entry matches s1 score");
      }
      check(inbox.get(s4.id()).isEmpty(), "outsider gets 0 Action/Point frames");
      inbox.values().forEach(List::clear);

      // Verify TileReward(30382) wire round-trip and live trigger when landing on bonus tile
      Packet tilePkt = PartyMiniGameBroadcaster.encodeTileReward(6001, "Gold", 45L, 6L);
      Map<String, Object> decTile = P12BinaryWireCodec.decodeS2c(
          PartyMiniGameBroadcaster.S2C_TILE_REWARD, tilePkt.body());
      check(((Number) decTile.get("ActorSerial")).intValue() == 6001
          && "Gold".equals(decTile.get("ItemId"))
          && ((Number) decTile.get("Count")).longValue() == 45L
          && ((Number) decTile.get("TilePosition")).longValue() == 6L,
          "TileReward 30382 decodeS2c exact match");
      Packet emptyPoints = PartyMiniGameBroadcaster.encodeChangedEventPoint(matchId, Map.of());
      Map<String, Object> decEmptyPts = P12BinaryWireCodec.decodeS2c(
          PartyMiniGameBroadcaster.S2C_CHANGED_EVENT_POINT, emptyPoints.body());
      check(((Number) decEmptyPts.get("EventPoints")).longValue() == 0L,
          "ChangedEventPoint empty decodeS2c succeeds");

      // Advance s1 to complete a lap so GoalEventStage and EndEventStage succeed
      dao.runAtomic(true, conn -> {
        try (PreparedStatement ps = conn.prepareStatement(
            "UPDATE minigame_player SET laps_completed=1 WHERE match_id=? AND character_id=601")) {
          ps.setLong(1, matchId);
          ps.executeUpdate();
        }
        return null;
      });
      ov.clear();
      PartyMiniGameService.handlePacket(dao, 601, s1,
          new Packet(PartyMiniGameService.OP_GOAL_EVENT_STAGE, new byte[0]), ov);
      check(Integer.valueOf(0).equals(ov.get("Result")), "goal event stage ok");
      check(inbox.get(s1.id()).isEmpty(),
          "goal emits 0 direct broadcasts to requester (deferred to PUSH_PACKETS_KEY)");
      List<Packet> actorGoalPushes = extractQueuedPushes(ov);
      check(actorGoalPushes.size() == 1
          && actorGoalPushes.get(0).opcode() == PartyMiniGameBroadcaster.S2C_CHANGED_EVENT_POINT,
          "actor queued ChangedEventPoint after GoalEventStage");
      for (Session peer : List.of(s2, s3)) {
        List<Packet> goalPkts = inbox.get(peer.id()).stream()
            .filter(p -> p.opcode() == PartyMiniGameBroadcaster.S2C_GOAL_EVENT_STAGE).toList();
        check(goalPkts.size() == 1, "teammate receives GoalEventStage");
        Map<String, Object> decGoal = P12BinaryWireCodec.decodeS2c(
            PartyMiniGameBroadcaster.S2C_GOAL_EVENT_STAGE, goalPkts.get(0).body());
        check(((Number) decGoal.get("PlayerSerial")).intValue() == 6001
            && ((Number) decGoal.get("LapTime")).floatValue() > 0.0f, "GoalEventStage fields decoded");
        check(inbox.get(peer.id()).stream()
            .anyMatch(p -> p.opcode() == PartyMiniGameBroadcaster.S2C_CHANGED_EVENT_POINT),
            "teammate receives ChangedEventPoint after GoalEventStage");
      }
      check(inbox.get(s4.id()).isEmpty(), "outsider gets 0 Goal frames");
      inbox.values().forEach(List::clear);

      // EndEventStage -> teammates get EndEventStage(19732) then End(21176); actor gets End(21176) via PUSH_PACKETS_KEY
      ov.clear();
      PartyMiniGameService.handlePacket(dao, 601, s1,
          new Packet(PartyMiniGameService.OP_END_EVENT_STAGE, new byte[0]), ov);
      check(Integer.valueOf(0).equals(ov.get("Result")), "end event stage ok");
      check(inbox.get(s1.id()).isEmpty(),
          "EndEventStage emits 0 direct broadcasts to requester (End deferred to PUSH_PACKETS_KEY)");
      List<Packet> actorEndPushes = extractQueuedPushes(ov);
      check(actorEndPushes.size() == 1
          && actorEndPushes.get(0).opcode() == PartyMiniGameBroadcaster.S2C_END,
          "actor queued 21176 End in PUSH_PACKETS_KEY");
      Map<String, Object> decActorEnd = P12BinaryWireCodec.decodeS2c(
          PartyMiniGameBroadcaster.S2C_END, actorEndPushes.get(0).body());
      check(((Number) decActorEnd.get("EndType")).intValue() == PartyMiniGameBroadcaster.END_TYPE_NORMAL
          && ((Number) decActorEnd.get("PlayerEndRewardInfoList")).longValue() == 0L,
          "actor queued 21176 End decodeS2c exact match");
      for (Session peer : List.of(s2, s3)) {
        List<Packet> endStagePkts = inbox.get(peer.id()).stream()
            .filter(p -> p.opcode() == PartyMiniGameBroadcaster.S2C_END_EVENT_STAGE).toList();
        check(endStagePkts.size() == 1, "teammate receives EndEventStage");
        Map<String, Object> decEndStage = decodeEndEventStageReply(endStagePkts.get(0).body());
        check(Boolean.TRUE.equals(decEndStage.get("IsFinalSector")), "EndEventStage decoded");
        List<Packet> endPkts = inbox.get(peer.id()).stream()
            .filter(p -> p.opcode() == PartyMiniGameBroadcaster.S2C_END).toList();
        check(endPkts.size() == 1, "teammate receives 21176 End");
        Map<String, Object> decEnd = P12BinaryWireCodec.decodeS2c(
            PartyMiniGameBroadcaster.S2C_END, endPkts.get(0).body());
        check(((Number) decEnd.get("EndType")).intValue() == PartyMiniGameBroadcaster.END_TYPE_NORMAL
            && ((Number) decEnd.get("PlayerEndRewardInfoList")).longValue() == 0L,
            "teammate 21176 End decodeS2c exact match");
      }
      check(!PartyMiniGameService.hasRoom(matchId) && PartyMiniGameService.roomSessionCount(matchId) == 0,
          "room session index cleared after EndEventStage");
      check(PartyMiniGameService.resolvePlayerSerial(matchId, 601) == 601
          && PartyMiniGameService.resolvePlayerSerial(matchId, 602) == 602
          && PartyMiniGameService.resolvePlayerSerial(matchId, 603) == 603,
          "MATCH_PLAYER_SERIALS cleared after EndEventStage");
      check(inbox.get(s4.id()).isEmpty(), "outsider received 0 frames across entire match");
      PartyMiniGameService.onDisconnect(dao, 604);

      // Kick(25149) + per-session error isolation
      Session k1 = createMiniGameSession("mg-k1", 611, 6111, "K1");
      Session k2 = createMiniGameSession("mg-k2", 612, 6112, "K2");
      Session k3 = createMiniGameSession("mg-k3", 613, 6113, "K3");
      long kickMatch = PartyMiniGameService.autoMatch(dao, 611, "K1", 98);
      PartyMiniGameService.autoMatch(dao, 612, "K2", 98);
      PartyMiniGameService.autoMatch(dao, 613, "K3", 98);
      PartyMiniGameBroadcaster.register(kickMatch, 611, k1);
      PartyMiniGameBroadcaster.register(kickMatch, 612, k2);
      PartyMiniGameBroadcaster.register(kickMatch, 613, k3);
      List<Packet> k1Inbox = new ArrayList<>();
      List<Packet> k3Inbox = new ArrayList<>();
      PartyMiniGameService.setPacketSender((sess, pkt) -> {
        if (sess == k2) {
          throw new IllegalStateException("simulated broken channel");
        }
        if (sess == k1) {
          k1Inbox.add(pkt);
        } else if (sess == k3) {
          k3Inbox.add(pkt);
        }
      });
      check(PartyMiniGameService.kickPlayer(dao, kickMatch, 611), "kickPlayer succeeded");
      check(k1Inbox.size() == 1 && k1Inbox.get(0).opcode() == PartyMiniGameBroadcaster.S2C_KICK,
          "kicked session receives 25149 Kick");
      Map<String, Object> decKick = P12BinaryWireCodec.decodeS2c(
          PartyMiniGameBroadcaster.S2C_KICK, k1Inbox.get(0).body());
      check(decKick.isEmpty(), "25149 Kick decodeS2c succeeds with 0 unread bytes");
      check(k3Inbox.size() == 1 && k3Inbox.get(0).opcode() == PartyMiniGameBroadcaster.S2C_LEAVE,
          "healthy teammate still receives 55158 Leave despite broken peer");
      Map<String, Object> decLeave = P12BinaryWireCodec.decodeS2c(
          PartyMiniGameBroadcaster.S2C_LEAVE, k3Inbox.get(0).body());
      check("K1".equals(decLeave.get("PlayerId"))
          && ((Number) decLeave.get("ActorSerial")).intValue() == 6111
          && ((Number) decLeave.get("NextActorSerial")).intValue() == 0,
          "55158 Leave decodeS2c fields match");
      PartyMiniGameService.onDisconnect(dao, 612);
      PartyMiniGameService.onDisconnect(dao, 613);
    } finally {
      PartyMiniGameService.resetPacketSender();
    }
  }

  private static Session createMiniGameSession(String id, int charId, int serial, String account) {
    Session s = new Session(id, null, Stage.GAME);
    s.characterId(charId);
    s.playerSerial(serial);
    s.account(account);
    return s;
  }

  private static long queryLong(P12WaveStateDao dao, String sql) throws Exception {
    try (Connection conn = dao.database().open();
        Statement stmt = conn.createStatement();
        var rs = stmt.executeQuery(sql)) {
      return rs.next() ? rs.getLong(1) : 0L;
    }
  }

  private static void testOpcodeCoverageCounts() {
    check(PvpMatchService.SUPPORTED_OPCODES.size() == 57, "57 unique PvpSystem ops (62 wire rows)");
    check(RaidInstanceService.SUPPORTED_OPCODES.size() == 28, "28 RaidSystem ops");
    check(RankingPersistenceService.SUPPORTED_OPCODES.size() == 22, "22 RankSystem ops (3 owned by P4ReadOnlyQueries)");
    check(!RankingPersistenceService.supports(0x4BB9), "0x4BB9 owned by P4ReadOnlyQueries");
    check(!RankingPersistenceService.supports(0xC356), "0xC356 owned by P4ReadOnlyQueries");
    check(!RankingPersistenceService.supports(0xA135), "0xA135 owned by P4ReadOnlyQueries");
    check(GuildExpeditionService.SUPPORTED_OPCODES.size() == 6, "6 GuildExpeditionSystem ops");
    check(PartyMiniGameService.SUPPORTED_OPCODES.size() == 7, "7 PartyMiniGameSystem ops");
  }

  private static void testPvpStateMachineAndRewardHardening(Path dir) throws Exception {
    Path dbPath = dir.resolve("pvp_hardening.db");
    try (Database db = new Database(dbPath.toString())) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute("CREATE TABLE game_character(id INTEGER PRIMARY KEY, gold INTEGER NOT NULL, dia INTEGER NOT NULL)");
        st.execute("INSERT INTO game_character VALUES(801,0,0),(802,0,0),(803,0,0),(804,0,0),(805,0,0),(806,0,0)");
      }
      verifyZeroMatchAndSeasonRewardGates(dao);
      verifyWaitingUnrankedAndScoreGuards(dao);
      verifyRoomExclusivityAndKickGuards(dao);
    } finally {
      Files.deleteIfExists(dbPath);
    }
  }

  private static void verifyZeroMatchAndSeasonRewardGates(P12WaveStateDao dao) throws Exception {
    int zeroMatchRoom = PvpMatchService.createRoom(dao, 801, "ZeroMatch", "Practice", "1V1", "Arena01", 2, 3, false);
    check(zeroMatchRoom > 0, "zero-match room created");
    var beforeEnd = PvpMatchService.claimSeasonReward(dao, 801, PvpMatchService.DEFAULT_SEASON_ID);
    check(!beforeEnd.claimed() && beforeEnd.goldReward() == 0L && beforeEnd.diaReward() == 0L, "zero-match claim blocked");
    check(Integer.valueOf(1).equals(sendPvp(dao, 801, "ZeroMatch", PvpMatchService.OP_TOURN_PART_REWARD, new byte[0])),
        "zero-match tourn reward blocked");
    check(walletTotal(dao, 801) == 0L, "zero-match wallet unchanged before close");
    var q1 = PvpMatchService.enqueue(dao, 802, "RankedA", "RANKED_1V1");
    var q2 = PvpMatchService.enqueue(dao, 803, "RankedB", "RANKED_1V1");
    check(!q1.matched() && q2.matched(), "ranked pair matched");
    PvpMatchService.settleMatch(dao, q2.roomSerial(), 802, 803, false);
    var activeSeasonClaim = PvpMatchService.claimSeasonReward(dao, 802, PvpMatchService.DEFAULT_SEASON_ID);
    check(!activeSeasonClaim.claimed() && walletTotal(dao, 802) == 0L, "active season claim blocked");
    check(PvpMatchService.closeSeason(dao, PvpMatchService.DEFAULT_SEASON_ID), "close season 1");
    var zeroAfterClose = PvpMatchService.claimSeasonReward(dao, 801, PvpMatchService.DEFAULT_SEASON_ID);
    check(!zeroAfterClose.claimed() && walletTotal(dao, 801) == 0L, "zero-match still blocked after close");
    var validClaim = PvpMatchService.claimSeasonReward(dao, 802, PvpMatchService.DEFAULT_SEASON_ID);
    var repeatClaim = PvpMatchService.claimSeasonReward(dao, 802, PvpMatchService.DEFAULT_SEASON_ID);
    check(validClaim.claimed() && !repeatClaim.claimed() && walletTotal(dao, 802) > 0L, "valid claim idempotent");
  }

  private static void verifyWaitingUnrankedAndScoreGuards(P12WaveStateDao dao) throws Exception {
    int room = PvpMatchService.createRoom(dao, 804, "Host804", "Casual", "PARTY", "Arena01", 4, 3, false);
    check(room > 0, "casual room created");
    check(PvpMatchService.joinRoom(dao, room, 805, "Mate805", 1), "same team joined");
    check(Integer.valueOf(1).equals(sendPvp(dao, 804, "Host804", PvpMatchService.OP_START_PVP, new byte[0])),
        "start blocked without opposing team");
    check(PvpMatchService.joinRoom(dao, room, 806, "Opp806", 2), "opposing team joined");
    check(Integer.valueOf(1).equals(sendPvp(dao, 806, "Opp806", PvpMatchService.OP_START_PVP, new byte[0])),
        "non-host start blocked");
    check(Integer.valueOf(1).equals(sendPvp(dao, 804, "Host804", PvpMatchService.OP_START_PVP, new byte[0])),
        "unready start blocked");
    expectReject(() -> PvpMatchService.settleMatch(dao, room, 804, 806, false), "settle WAITING room");
    check(Integer.valueOf(1).equals(sendPvp(dao, 804, "Host804", PvpMatchService.OP_GIVE_UP, new byte[0])),
        "forfeit WAITING room rejected");
    check(matchHistoryCount(dao, room) == 0, "no history written for WAITING room");
    sendPvp(dao, 805, "Mate805", PvpMatchService.OP_READY, new byte[0]);
    sendPvp(dao, 806, "Opp806", PvpMatchService.OP_READY, new byte[0]);
    check(Integer.valueOf(0).equals(sendPvp(dao, 804, "Host804", PvpMatchService.OP_START_PVP, new byte[0])),
        "host starts ready room");
    check(Integer.valueOf(1).equals(sendPvp(dao, 804, "Host804", PvpMatchService.OP_ADD_SCORE, new byte[0])),
        "OP_ADD_SCORE rejected");
    check(Integer.valueOf(1).equals(sendPvp(dao, 804, "Host804", PvpMatchService.OP_WIN_SUBSTAGE, new byte[0])),
        "OP_WIN_SUBSTAGE rejected");
    check(memberScore(dao, room, 804) == 0, "client score forgery kept score at 0");
    expectReject(() -> PvpMatchService.settleMatch(dao, room, 804, 805, false), "same-team settle rejected");
    expectReject(() -> PvpMatchService.settleMatch(dao, room, 804, 801, false), "cross-room settle rejected");
    var unranked = PvpMatchService.settleMatch(dao, room, 804, 806, false);
    check(unranked.winnerAfter() == unranked.winnerBefore() && unranked.loserAfter() == unranked.loserBefore(),
        "unranked settle preserves rating");
    check(ratingStatsUnchanged(dao, 804) && ratingRowAbsent(dao, 806), "unranked settle does not touch ratings");
    check(matchHistoryCount(dao, room) == 1, "unranked settle records history");
  }

  private static void verifyRoomExclusivityAndKickGuards(P12WaveStateDao dao) {
    int roomA = PvpMatchService.createRoom(dao, 810, "Host810", "RoomA", "1V1", "Arena01", 2, 3, false);
    check(roomA > 0, "roomA created");
    check(PvpMatchService.createRoom(dao, 810, "Host810", "RoomB", "1V1", "Arena01", 2, 3, false) == 0,
        "active member cannot create second room");
    check("IN_ACTIVE_ROOM".equals(PvpMatchService.enqueue(dao, 810, "Host810", "RANKED_1V1").status()),
        "active member cannot enqueue");
    byte[] kickSelf = RoleListBuilder.wstr("Host810");
    check("FAIL".equals(sendPvp(dao, 810, "Host810", PvpMatchService.OP_KICK, kickSelf)),
        "host cannot kick self");
    check(PvpMatchService.joinRoom(dao, roomA, 811, "Guest811", 2), "guest joined roomA");
    int roomC = PvpMatchService.createRoom(dao, 812, "Host812", "RoomC", "1V1", "Arena01", 2, 3, false);
    check(roomC > 0 && !PvpMatchService.joinRoom(dao, roomC, 811, "Guest811", 2),
        "active member cannot join second room");
    sendPvp(dao, 811, "Guest811", PvpMatchService.OP_READY, new byte[0]);
    check(Integer.valueOf(0).equals(sendPvp(dao, 810, "Host810", PvpMatchService.OP_START_PVP, new byte[0])),
        "roomA started");
    byte[] kickGuest = RoleListBuilder.wstr("Guest811");
    check("FAIL".equals(sendPvp(dao, 810, "Host810", PvpMatchService.OP_KICK, kickGuest)),
        "cannot kick in PLAYING room");
    check(!PvpMatchService.joinRoom(dao, roomA, 813, "Late813", 2), "cannot join PLAYING room");
    var queued = PvpMatchService.enqueue(dao, 814, "Queued814", "RANKED_1V1");
    check(!queued.matched() && "QUEUED".equals(queued.status()), "814 queued");
    check(PvpMatchService.createRoom(dao, 814, "Queued814", "QueuedRoom", "1V1", "Arena01", 2, 3, false) == 0,
        "queued player cannot create room");
    check(!PvpMatchService.joinRoom(dao, roomC, 814, "Queued814", 2), "queued player cannot join room");
  }

  private static Object sendPvp(P12WaveStateDao dao, int id, String account, int op, byte[] body) {
    Session session = new Session("pvp-" + id, null, null);
    session.characterId(id);
    session.account(account);
    Map<String, Object> out = new LinkedHashMap<>();
    PvpMatchService.handlePacket(dao, id, session, new Packet(op, body), out);
    return out.get("Result");
  }

  private static long walletTotal(P12WaveStateDao dao, int id) throws Exception {
    try (var conn = dao.database().open();
        var ps = conn.prepareStatement("SELECT gold + dia FROM game_character WHERE id=?")) {
      ps.setInt(1, id);
      try (var rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : -1L;
      }
    }
  }

  private static int matchHistoryCount(P12WaveStateDao dao, int room) throws Exception {
    try (var conn = dao.database().open();
        var ps = conn.prepareStatement("SELECT COUNT(*) FROM pvp_match_history WHERE room_serial=?")) {
      ps.setInt(1, room);
      try (var rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : -1;
      }
    }
  }

  private static int memberScore(P12WaveStateDao dao, int room, int id) throws Exception {
    try (var conn = dao.database().open();
        var ps = conn.prepareStatement("SELECT score FROM pvp_room_member WHERE room_serial=? AND character_id=?")) {
      ps.setInt(1, room);
      ps.setInt(2, id);
      try (var rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : -1;
      }
    }
  }

  private static boolean ratingStatsUnchanged(P12WaveStateDao dao, int id) throws Exception {
    try (var conn = dao.database().open();
        var ps = conn.prepareStatement("SELECT rating, wins, losses, draws FROM pvp_player_rating WHERE character_id=?")) {
      ps.setInt(1, id);
      try (var rs = ps.executeQuery()) {
        return rs.next() && rs.getInt(1) == 1500 && rs.getInt(2) == 0 && rs.getInt(3) == 0 && rs.getInt(4) == 0;
      }
    }
  }

  private static boolean ratingRowAbsent(P12WaveStateDao dao, int id) throws Exception {
    try (var conn = dao.database().open();
        var ps = conn.prepareStatement("SELECT 1 FROM pvp_player_rating WHERE character_id=?")) {
      ps.setInt(1, id);
      try (var rs = ps.executeQuery()) {
        return !rs.next();
      }
    }
  }


  private static void testDisconnectEmptyDbNoTables(P12WaveStateDao dao) throws Exception {
    PvpMatchService.onDisconnect(dao, 999);
    RaidInstanceService.onDisconnect(dao, 999);
    PartyMiniGameService.onDisconnect(dao, 999);
    AutoBattleRooms.onDisconnect(dao, 999);
    P12ProgressionMiscService.clearAutoBattleState(999);
    try (Connection conn = dao.database().open()) {
      for (String table : List.of("pvp_match_queue", "pvp_room", "raid_instance",
          "minigame_match", "p14_auto_room", "p14_auto_seat")) {
        check(!PvpMatchService.hasTable(conn, table), "empty disconnect created table " + table);
      }
    }
  }

  private static void testDisconnectCleanupAndForfeit(P12WaveStateDao dao) throws Exception {
    testPvpDisconnect(dao);
    testRaidDisconnect(dao);
    testMiniGameDisconnect(dao);
    testAutoBattleDisconnect(dao);
  }

  private static void testPvpDisconnect(P12WaveStateDao dao) throws Exception {
    PvpMatchService.enqueue(dao, 801, "Q801", "RANKED_1V1");
    check(queryInt(dao, "SELECT count(*) FROM pvp_match_queue WHERE character_id=801") == 1, "queued 801");
    PvpMatchService.onDisconnect(dao, 801);
    PvpMatchService.onDisconnect(dao, 801);
    check(queryInt(dao, "SELECT count(*) FROM pvp_match_queue WHERE character_id=801") == 0, "dequeued 801");

    int waitRoom = PvpMatchService.createRoom(dao, 802, "H802", "Wait", "1V1", "Arena01", 2, 3, true);
    check(PvpMatchService.joinRoom(dao, waitRoom, 803, "G803", 2), "803 joined wait room");
    PvpMatchService.onDisconnect(dao, 802);
    check(queryInt(dao, "SELECT host_id FROM pvp_room WHERE room_serial=" + waitRoom) == 803, "host transferred");
    check("WAITING".equals(queryStr(dao, "SELECT state FROM pvp_room WHERE room_serial=" + waitRoom)), "still waiting");
    PvpMatchService.onDisconnect(dao, 803);
    check("SETTLED".equals(queryStr(dao, "SELECT state FROM pvp_room WHERE room_serial=" + waitRoom)), "empty settled");

    int rankedRoom = PvpMatchService.createRoom(dao, 804, "R804", "Ranked", "1V1", "Arena01", 2, 3, true);
    check(PvpMatchService.joinRoom(dao, rankedRoom, 805, "R805", 2), "805 joined ranked");
    PvpMatchService.handlePacket(dao, 805, null, new Packet(PvpMatchService.OP_READY, new byte[] {1}), new LinkedHashMap<>());
    PvpMatchService.handlePacket(dao, 804, null, new Packet(PvpMatchService.OP_START_PVP, new byte[0]),
        new LinkedHashMap<>());
    PvpMatchService.onDisconnect(dao, 804);
    check("SETTLED".equals(queryStr(dao, "SELECT state FROM pvp_room WHERE room_serial=" + rankedRoom)),
        "ranked playing settled");
    check(queryInt(dao, "SELECT winner_id FROM pvp_match_history WHERE room_serial=" + rankedRoom) == 805,
        "opponent awarded win");
    int r805 = queryInt(dao, "SELECT rating FROM pvp_player_rating WHERE character_id=805");
    int r804 = queryInt(dao, "SELECT rating FROM pvp_player_rating WHERE character_id=804");
    check(r805 > 1500 && r804 < 1500, "ranked disconnect updated Glicko-2");
    PvpMatchService.onDisconnect(dao, 804);
    check(queryInt(dao, "SELECT count(*) FROM pvp_match_history WHERE room_serial=" + rankedRoom) == 1,
        "ranked disconnect idempotent");

    int unrankedRoom = PvpMatchService.createRoom(dao, 806, "U806", "Practice", "1V1", "Arena01", 2, 3, false);
    check(PvpMatchService.joinRoom(dao, unrankedRoom, 807, "U807", 2), "807 joined unranked");
    PvpMatchService.handlePacket(dao, 807, null, new Packet(PvpMatchService.OP_READY, new byte[] {1}),
        new LinkedHashMap<>());
    PvpMatchService.handlePacket(dao, 806, null, new Packet(PvpMatchService.OP_START_PVP, new byte[0]),
        new LinkedHashMap<>());
    PvpMatchService.onDisconnect(dao, 806);
    check("SETTLED".equals(queryStr(dao, "SELECT state FROM pvp_room WHERE room_serial=" + unrankedRoom)),
        "unranked settled");
    check(queryInt(dao, "SELECT count(*) FROM pvp_match_history WHERE room_serial=" + unrankedRoom) == 0,
        "unranked disconnect no rating settlement");
  }

  private static void testRaidDisconnect(P12WaveStateDao dao) throws Exception {
    String wk = RaidInstanceService.weekKey(Instant.parse("2026-12-22T12:00:00Z"));
    int raid = RaidInstanceService.createRaid(dao, 811, 8110L, "RL1", "DiscRaid", "DISC_R1", 3);
    check(RaidInstanceService.joinRaid(dao, raid, 812, 8120L, "RM2", 2, wk), "812 joined raid");
    try (Connection conn = dao.database().open(); PreparedStatement ps = conn.prepareStatement(
        "INSERT INTO raid_join_requester(raid_serial,character_id,account_id,player_name,region_id,"
            + "level,class_type,requested_at) VALUES(?,813,8130,'Req','DISC_R1',50,1,1)")) {
      ps.setInt(1, raid);
      ps.executeUpdate();
    }
    RaidInstanceService.onDisconnect(dao, 813);
    check(queryInt(dao, "SELECT count(*) FROM raid_join_requester WHERE character_id=813") == 0, "requester cleared");
    RaidInstanceService.onDisconnect(dao, 811);
    check(queryInt(dao, "SELECT leader_id FROM raid_instance WHERE raid_serial=" + raid) == 812, "leader transferred");
    check(queryInt(dao, "SELECT leader_account_id FROM raid_instance WHERE raid_serial=" + raid) == 8120,
        "leader account transferred");
    RaidInstanceService.onDisconnect(dao, 812);
    check("DISBANDED".equals(queryStr(dao, "SELECT state FROM raid_instance WHERE raid_serial=" + raid)),
        "empty raid disbanded");
    check(queryInt(dao, "SELECT is_recruit FROM raid_instance WHERE raid_serial=" + raid) == 0, "recruit closed");

    int prog = RaidInstanceService.createRaid(dao, 814, 8140L, "RL3", "ProgRaid", "DISC_R2", 3);
    check(RaidInstanceService.startRaid(dao, prog, 814, wk), "prog raid started");
    RaidInstanceService.onDisconnect(dao, 814);
    long firstLogoutMs = queryLong(dao,
        "SELECT logout_time_ms FROM raid_member WHERE raid_serial=" + prog + " AND character_id=814");
    RaidInstanceService.onDisconnect(dao, 814);
    check("IN_PROGRESS".equals(queryStr(dao, "SELECT state FROM raid_instance WHERE raid_serial=" + prog)),
        "in-progress raid stays IN_PROGRESS during disconnect grace window");
    check(queryInt(dao, "SELECT is_delayed FROM raid_member WHERE raid_serial=" + prog + " AND character_id=814") == 1,
        "disconnected in-progress member marked is_delayed=1");
    check(queryInt(dao, "SELECT member_state FROM raid_member WHERE raid_serial=" + prog + " AND character_id=814") == 0,
        "disconnected in-progress member marked member_state=0");
    check(firstLogoutMs > 0L && queryLong(dao,
        "SELECT logout_time_ms FROM raid_member WHERE raid_serial=" + prog + " AND character_id=814") == firstLogoutMs,
        "duplicate disconnect preserves original logout_time_ms");
    check(queryInt(dao, "SELECT count(*) FROM raid_loot_log WHERE raid_serial=" + prog) == 0, "no raid loot");
    check(queryInt(dao, "SELECT count(*) FROM raid_weekly_lockout WHERE last_raid_serial=" + prog) == 0,
        "no weekly lockout");
  }

  private static void testMiniGameDisconnect(P12WaveStateDao dao) throws Exception {
    long lobby = PartyMiniGameService.autoMatch(dao, 821, "MG1", 9);
    PartyMiniGameService.onDisconnect(dao, 821);
    check("ENDED".equals(queryStr(dao, "SELECT state FROM minigame_match WHERE match_id=" + lobby)),
        "empty lobby ended");
    check(queryInt(dao, "SELECT reward_granted FROM minigame_match WHERE match_id=" + lobby) == 1,
        "empty lobby closed without reward");

    long play = PartyMiniGameService.autoMatch(dao, 822, "MG2", 10);
    PartyMiniGameService.autoMatch(dao, 823, "MG3", 10);
    PartyMiniGameService.autoMatch(dao, 824, "MG4", 10);
    PartyMiniGameService.setReady(dao, play, 822, true);
    PartyMiniGameService.setReady(dao, play, 823, true);
    PartyMiniGameService.setReady(dao, play, 824, true);
    check(PartyMiniGameService.startMatch(dao, play, 822, System.currentTimeMillis()), "minigame started");
    PartyMiniGameService.onDisconnect(dao, 822);
    check("PLAYING".equals(queryStr(dao, "SELECT state FROM minigame_match WHERE match_id=" + play)),
        "minigame continues with 2 players");
    check(queryInt(dao, "SELECT host_id FROM minigame_match WHERE match_id=" + play) == 823,
        "PLAYING host_id transferred to 823 after host 822 disconnect");
    check(queryInt(dao, "SELECT active_actor_id FROM minigame_match WHERE match_id=" + play) == 823,
        "turn advanced to next player");

    // Disconnected player cannot settle original PLAYING match via packet or direct API
    Map<String, Object> discEnd = new LinkedHashMap<>();
    PartyMiniGameService.handlePacket(dao, 822, null,
        new Packet(PartyMiniGameService.OP_END_EVENT_STAGE, new byte[0]), discEnd);
    check(Integer.valueOf(1).equals(discEnd.get("Result"))
        && Boolean.TRUE.equals(discEnd.get("zenith.suppressUnresolvedReply")),
        "disconnected player end packet rejected and suppressed");
    expectReject(() -> PartyMiniGameService.endEventStage(dao, play, 822, System.currentTimeMillis() + 200_000L),
        "disconnected actor direct endEventStage rejected");
    check("PLAYING".equals(queryStr(dao, "SELECT state FROM minigame_match WHERE match_id=" + play)),
        "original match stays PLAYING after disconnected player end attempt");
    check(queryInt(dao, "SELECT reward_granted FROM minigame_match WHERE match_id=" + play) == 0,
        "original match reward_granted stays 0");

    PartyMiniGameService.onDisconnect(dao, 823);
    PartyMiniGameService.onDisconnect(dao, 823);
    check("ENDED".equals(queryStr(dao, "SELECT state FROM minigame_match WHERE match_id=" + play)),
        "minigame ended when <2 players");
    check(queryInt(dao, "SELECT reward_granted FROM minigame_match WHERE match_id=" + play) == 1,
        "minigame marked reward_granted on abort");

    // Lobby host disconnect transfers host_id to remaining smallest character_id
    long handover = PartyMiniGameService.autoMatch(dao, 825, "MG_A", 11);
    check(PartyMiniGameService.autoMatch(dao, 826, "MG_B", 11) == handover, "B joined A lobby");
    check(queryInt(dao, "SELECT host_id FROM minigame_match WHERE match_id=" + handover) == 825,
        "initial host is A");
    PartyMiniGameService.onDisconnect(dao, 825);
    check("LOBBY".equals(queryStr(dao, "SELECT state FROM minigame_match WHERE match_id=" + handover)),
        "lobby remains LOBBY after host disconnect");
    check(queryInt(dao, "SELECT host_id FROM minigame_match WHERE match_id=" + handover) == 826,
        "host transferred to B");
    check(PartyMiniGameService.selectMode(dao, handover, 826, 12), "new host B can selectMode");
    check(PartyMiniGameService.autoMatch(dao, 827, "MG_C", 12) == handover,
        "new player C joins transferred lobby via autoMatch");
    check(PartyMiniGameService.setReady(dao, handover, 826, true), "new host B ready");
    check(PartyMiniGameService.setReady(dao, handover, 827, true), "player C ready");
    check(PartyMiniGameService.startMatch(dao, handover, 826, System.currentTimeMillis()),
        "new host B can startMatch");
    check("PLAYING".equals(queryStr(dao, "SELECT state FROM minigame_match WHERE match_id=" + handover)),
        "transferred lobby transitioned to PLAYING");
  }

  private static void testPartyMiniGameSettlementSyncActivityAndLifecycle(P12WaveStateDao dao)
      throws Exception {
    try (Connection conn = dao.database().open(); Statement stmt = conn.createStatement()) {
      stmt.execute("INSERT OR IGNORE INTO game_character(id, gold, dia) VALUES"
          + "(901, 0, 0),(902, 0, 0),(903, 0, 0),(904, 0, 0),(905, 0, 0),"
          + "(911, 0, 0),(912, 0, 0),(913, 0, 0),(921, 0, 0),(922, 0, 0)");
    }
    AtomicLong fakeNow = new AtomicLong(1_000_000L);
    List<String> walletSyncEvents = new ArrayList<>();
    try {
      PartyMiniGameService.setClock(fakeNow::get);
      PartyMiniGameService.setRoomWalletSyncHook(
          (matchId, charId, rewardGold) -> walletSyncEvents.add(matchId + ":" + charId + ":" + rewardGold));

      // 1) Wallet sync key, room-wide callback (1x per rewarded online member), activity rank, and idempotency
      long syncMatch = PartyMiniGameService.autoMatch(dao, 901, "SyncHost", 31);
      check(PartyMiniGameService.autoMatch(dao, 902, "SyncGuest", 31) == syncMatch, "sync pair matched");
      check(PartyMiniGameService.autoMatch(dao, 903, "SyncAfk", 31) == syncMatch, "sync afk joined");
      check(PartyMiniGameService.setReady(dao, syncMatch, 901, true), "901 ready");
      check(PartyMiniGameService.setReady(dao, syncMatch, 902, true), "902 ready");
      check(PartyMiniGameService.setReady(dao, syncMatch, 903, true), "903 ready");
      check(PartyMiniGameService.startMatch(dao, syncMatch, 901, fakeNow.get()), "sync match started");

      // 901 & 902 play; 903 stays at 0 actions (AFK)
      PartyMiniGameService.performAction(dao, syncMatch, 901, 6, fakeNow.addAndGet(1_000L));
      PartyMiniGameService.performAction(dao, syncMatch, 902, 2, fakeNow.addAndGet(1_000L));
      fakeNow.addAndGet(185_000L);

      Map<String, Object> endOv = new LinkedHashMap<>();
      PartyMiniGameService.handlePacket(dao, 901, null,
          new Packet(PartyMiniGameService.OP_END_EVENT_STAGE, new byte[0]), endOv);
      check(Integer.valueOf(0).equals(endOv.get("Result")), "sync match end accepted");
      check(Boolean.TRUE.equals(endOv.get(P12StockSaveBridge.STOCK_GOLD_SYNC_KEY)),
          "first EndEventStage sets STOCK_GOLD_SYNC_KEY=true for rewarded actor 901");
      check(walletSyncEvents.size() == 1,
          "room wallet sync fires only for rewarded teammate 902 (actor 901 uses STOCK_GOLD_SYNC_KEY, AFK 903 gets 0)");
      check(walletSyncEvents.stream().noneMatch(e -> e.startsWith(syncMatch + ":901:")),
          "roomWalletSyncHook skips actor 901 to avoid duplicate gold sync");
      check(walletSyncEvents.stream().anyMatch(e -> e.startsWith(syncMatch + ":902:")), "wallet sync for 902");

      var rank901 = PartyAndRankActivity.queryMyActivityRank(dao, PartyMiniGameService.ACTIVITY_RANK_ID, 901);
      var rank902 = PartyAndRankActivity.queryMyActivityRank(dao, PartyMiniGameService.ACTIVITY_RANK_ID, 902);
      var rank903 = PartyAndRankActivity.queryMyActivityRank(dao, PartyMiniGameService.ACTIVITY_RANK_ID, 903);
      check(rank901 != null && rank901.score() > 0L, "active player 901 recorded in activity rank");
      check(rank902 != null && rank902.score() > 0L, "active player 902 recorded in activity rank");
      check(rank903 == null, "0-action AFK player 903 excluded from activity rank");
      check(queryLong(dao, "SELECT gold FROM game_character WHERE id=903") == 0L, "AFK 903 gets 0 gold");

      // Duplicate EndEventStage must be idempotent: newlySettled=false, no second wallet sync, no double score
      long score901Before = rank901.score();
      var dupEnd = PartyMiniGameService.endEventStage(dao, syncMatch, 901, fakeNow.get());
      check(!dupEnd.newlySettled(), "duplicate endEventStage newlySettled=false");
      check(walletSyncEvents.size() == 1, "duplicate endEventStage does not re-trigger wallet sync");
      check(PartyAndRankActivity.queryMyActivityRank(dao, PartyMiniGameService.ACTIVITY_RANK_ID, 901).score()
          == score901Before, "duplicate endEventStage does not double-count activity score");

      Map<String, Object> dupPktOv = new LinkedHashMap<>();
      PartyMiniGameService.handlePacket(dao, 901, null,
          new Packet(PartyMiniGameService.OP_END_EVENT_STAGE, new byte[0]), dupPktOv);
      check(!Boolean.TRUE.equals(dupPktOv.get(P12StockSaveBridge.STOCK_GOLD_SYNC_KEY)),
          "duplicate EndEventStage packet does not set STOCK_GOLD_SYNC_KEY");

      // 2) PLAYING 3-player host disconnect handover -> new host settles after teammate goals
      long hoMatch = PartyMiniGameService.autoMatch(dao, 911, "HO1", 32);
      PartyMiniGameService.autoMatch(dao, 912, "HO2", 32);
      PartyMiniGameService.autoMatch(dao, 913, "HO3", 32);
      PartyMiniGameService.setReady(dao, hoMatch, 911, true);
      PartyMiniGameService.setReady(dao, hoMatch, 912, true);
      PartyMiniGameService.setReady(dao, hoMatch, 913, true);
      long hoStart = fakeNow.addAndGet(10_000L);
      check(PartyMiniGameService.startMatch(dao, hoMatch, 911, hoStart), "3p handover match started");
      PartyMiniGameService.onDisconnect(dao, 911);
      check(queryInt(dao, "SELECT host_id FROM minigame_match WHERE match_id=" + hoMatch) == 912,
          "PLAYING host_id handed over from 911 to 912");
      check(queryInt(dao, "SELECT active_actor_id FROM minigame_match WHERE match_id=" + hoMatch) == 912,
          "PLAYING active_actor_id handed over from 911 to 912");

      // 913 completes a full lap (4 rolls of 6 = 24 tiles)
      PartyMiniGameService.performAction(dao, hoMatch, 912, 1, fakeNow.addAndGet(1_000L));
      PartyMiniGameService.performAction(dao, hoMatch, 913, 6, fakeNow.addAndGet(1_000L));
      PartyMiniGameService.performAction(dao, hoMatch, 912, 1, fakeNow.addAndGet(1_000L));
      PartyMiniGameService.performAction(dao, hoMatch, 913, 6, fakeNow.addAndGet(1_000L));
      PartyMiniGameService.performAction(dao, hoMatch, 912, 1, fakeNow.addAndGet(1_000L));
      PartyMiniGameService.performAction(dao, hoMatch, 913, 6, fakeNow.addAndGet(1_000L));
      PartyMiniGameService.performAction(dao, hoMatch, 912, 1, fakeNow.addAndGet(1_000L));
      PartyMiniGameService.performAction(dao, hoMatch, 913, 6, fakeNow.addAndGet(1_000L));
      check(PartyMiniGameService.goalEventStage(dao, hoMatch, 913, fakeNow.addAndGet(1_000L)) > 0L,
          "913 goal recorded");
      var hoEnd = PartyMiniGameService.endEventStage(dao, hoMatch, 912, fakeNow.addAndGet(1_000L));
      check(hoEnd.newlySettled(), "new host 912 settles early after 913 goal");
      check("ENDED".equals(queryStr(dao, "SELECT state FROM minigame_match WHERE match_id=" + hoMatch)),
          "handover match ENDED");

      // 3) Single-turn timeout auto-advance + startup stale cleanup + online lobby filter
      long toMatch = PartyMiniGameService.autoMatch(dao, 921, "TO1", 33);
      PartyMiniGameService.autoMatch(dao, 922, "TO2", 33);
      PartyMiniGameService.setReady(dao, toMatch, 921, true);
      PartyMiniGameService.setReady(dao, toMatch, 922, true);
      long toStart = fakeNow.addAndGet(10_000L);
      check(PartyMiniGameService.startMatch(dao, toMatch, 921, toStart), "timeout match started");
      fakeNow.addAndGet((PartyMiniGameService.DEFAULT_TURN_TIMEOUT_SEC + 1) * 1000L);
      var sweep = PartyMiniGameService.processTimeouts(dao);
      check(sweep.turnsAdvanced() >= 1, "turn timeout sweep advanced stalled turn");
      check(queryInt(dao, "SELECT time_over_count FROM minigame_player WHERE match_id=" + toMatch
          + " AND character_id=921") == 1, "921 time_over_count incremented to 1");
      check(queryInt(dao, "SELECT active_actor_id FROM minigame_match WHERE match_id=" + toMatch) == 922,
          "active_actor_id rotated to 922 after 921 turn timeout");

      // Online session filter skips zombie lobby
      long zombieLobby = PartyMiniGameService.autoMatch(dao, 904, "ZOMBIE", 34);
      PartyMiniGameService.setOnlineSessionChecker(id -> Set.of(905).contains(id));
      long healthyLobby = PartyMiniGameService.autoMatch(dao, 905, "LIVE", 34);
      check(healthyLobby > 0L && healthyLobby != zombieLobby,
          "onlineSessionChecker skips zombie lobby and creates healthy lobby");
      PartyMiniGameService.setOnlineSessionChecker(null);

      // Startup stale cleanup closes leftover LOBBY & PLAYING matches
      int cleaned = PartyMiniGameService.cleanupStaleMatchesOnStartup(dao, fakeNow.addAndGet(1_000L));
      check(cleaned >= 3, "cleanupStaleMatchesOnStartup closed residual LOBBY/PLAYING matches");
      check("ENDED".equals(queryStr(dao, "SELECT state FROM minigame_match WHERE match_id=" + zombieLobby)),
          "zombie lobby ENDED after startup cleanup");
      check("ENDED".equals(queryStr(dao, "SELECT state FROM minigame_match WHERE match_id=" + toMatch)),
          "stalled PLAYING match ENDED after startup cleanup");
      long postRestartLobby = PartyMiniGameService.autoMatch(dao, 905, "LIVE", 34);
      check(postRestartLobby > 0L && postRestartLobby != zombieLobby && postRestartLobby != healthyLobby,
          "post-restart autoMatch creates brand new lobby");

      // 4) Lobby ready timeout evicts unready players and closes empty lobby
      long lobbyTimeoutRoom = PartyMiniGameService.autoMatch(dao, 904, "IDLE_HOST", 35);
      fakeNow.addAndGet((PartyMiniGameService.DEFAULT_LOBBY_READY_TIMEOUT_SEC + 1) * 1000L);
      var lobbySweep = PartyMiniGameService.processTimeouts(dao);
      check(lobbySweep.lobbiesCleaned() >= 1, "lobby ready timeout sweep cleaned expired lobby");
      check("ENDED".equals(queryStr(dao, "SELECT state FROM minigame_match WHERE match_id=" + lobbyTimeoutRoom)),
          "expired unready lobby closed");

      // 5) TileReward inventory grant, STOCK_INVENTORY_SYNC_KEY, and 30382 packet push
      try (Connection conn = dao.database().open(); Statement stmt = conn.createStatement()) {
        stmt.execute("CREATE TABLE IF NOT EXISTS ItemInfo("
            + "row_id INTEGER PRIMARY KEY, Id TEXT NOT NULL, InventoryTab TEXT NOT NULL, "
            + "MaxStackCount INTEGER NOT NULL, MaxPossessionLimit INTEGER NOT NULL, "
            + "Grade TEXT NOT NULL, EquipInfo_MaxDurability REAL NOT NULL)");
        stmt.execute("CREATE TABLE IF NOT EXISTS inventory_tab_map("
            + "code TEXT PRIMARY KEY, tab_value INTEGER NOT NULL, scope TEXT NOT NULL DEFAULT 'ACCOUNT')");
        stmt.execute("CREATE TABLE IF NOT EXISTS character_inventory("
            + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, "
            + "slot_key INTEGER NOT NULL, slot_index INTEGER NOT NULL, "
            + "item_serial INTEGER NOT NULL, item_serial_hi INTEGER NOT NULL, "
            + "item_id TEXT NOT NULL, item_row_id INTEGER NOT NULL, "
            + "grade TEXT NOT NULL, durability REAL NOT NULL, "
            + "stack_count INTEGER NOT NULL, equipped INTEGER NOT NULL, tab INTEGER NOT NULL, "
            + "option_choice TEXT NOT NULL DEFAULT '')");
        stmt.execute("INSERT OR IGNORE INTO inventory_tab_map(code, tab_value, scope) VALUES('CONSUME', 2, 'ACCOUNT')");
        stmt.execute("INSERT OR IGNORE INTO ItemInfo(row_id, Id, InventoryTab, MaxStackCount, "
            + "MaxPossessionLimit, Grade, EquipInfo_MaxDurability) "
            + "VALUES(7001, 'Event_Bind_EnhanceStone', 'CONSUME', 999, 999, 'COMMON', 0.0)");
      }
      List<Packet> tilePackets = new ArrayList<>();
      PartyMiniGameService.setTileRewardPushHook((mid, cid, grant, pkt) -> {
        if (pkt != null) {
          tilePackets.add(pkt);
        }
      });
      long tileMatch = PartyMiniGameService.autoMatch(dao, 921, "TR1", 36);
      PartyMiniGameService.autoMatch(dao, 922, "TR2", 36);
      PartyMiniGameService.setReady(dao, tileMatch, 921, true);
      PartyMiniGameService.setReady(dao, tileMatch, 922, true);
      long tileStart = fakeNow.addAndGet(1_000L);
      check(PartyMiniGameService.startMatch(dao, tileMatch, 921, tileStart), "tile reward match started");
      var tileRes = PartyMiniGameService.performAction(dao, tileMatch, 921, 6, fakeNow.addAndGet(1_000L));
      check(tileRes.newPos() == 6 && tileRes.tileReward() != null
          && "Event_Bind_EnhanceStone".equals(tileRes.tileReward().itemId())
          && tileRes.syncedSlots().isEmpty(),
          "landing on tile 6 stages Event_Bind_EnhanceStone without immediate inventory grant");
      check(queryLong(dao, "SELECT COALESCE(SUM(stack_count),0) FROM character_inventory "
          + "WHERE character_id=921 AND item_id='Event_Bind_EnhanceStone'") == 0L,
          "tile reward item NOT persisted before match settlement");
      check(queryLong(dao, "SELECT pending_tile_stones FROM minigame_player "
          + "WHERE match_id=" + tileMatch + " AND character_id=921") == 1L,
          "pending_tile_stones incremented to 1 on landing");
      Packet tilePkt = PartyMiniGameService.buildTileRewardPacket(tileRes.tileReward());
      check(tilePkt != null && tilePkt.opcode() == PartyMiniGameService.S2C_TILE_REWARD,
          "30382 TileReward packet encodes cleanly");
      long tileEnd = fakeNow.addAndGet((PartyMiniGameService.DEFAULT_TIME_LIMIT_SEC + 1) * 1000L);
      var tileSettled = PartyMiniGameService.endEventStage(dao, tileMatch, 921, tileEnd);
      check(tileSettled.newlySettled() && !tileSettled.syncedSlotsFor(921).isEmpty(),
          "tile reward match settlement returns synced inventory slots");
      check(queryLong(dao, "SELECT COALESCE(SUM(stack_count),0) FROM character_inventory "
          + "WHERE character_id=921 AND item_id='Event_Bind_EnhanceStone'") == 1L,
          "tile reward item persisted in character_inventory after match settlement");
      check(queryLong(dao, "SELECT pending_tile_stones FROM minigame_player "
          + "WHERE match_id=" + tileMatch + " AND character_id=921") == 0L,
          "pending_tile_stones cleared after match settlement");
      PartyMiniGameService.cleanupStaleMatchesOnStartup(dao, fakeNow.addAndGet(1_000L));
    } finally {
      PartyMiniGameService.stopTimeoutScheduler();
      PartyMiniGameService.setRoomWalletSyncHook(null);
      PartyMiniGameService.setTileRewardPushHook(null);
      PartyMiniGameService.setOnlineSessionChecker(null);
      PartyMiniGameService.resetClock();
    }
  }

  private static List<Packet> extractQueuedPushes(Map<String, Object> overrides) {
    Object raw = overrides.get(WorldBossQueries.PUSH_PACKETS_KEY);
    if (!(raw instanceof List<?> list)) {
      return List.of();
    }
    List<Packet> out = new ArrayList<>(list.size());
    for (Object item : list) {
      if (item instanceof Packet pkt) {
        out.add(pkt);
      }
    }
    return out;
  }

  private static List<Integer> drainFrameOpcodes(EmbeddedChannel channel) {
    List<Integer> opcodes = new ArrayList<>();
    for (Object msg = channel.readOutbound(); msg != null; msg = channel.readOutbound()) {
      if (msg instanceof ByteBuf buf) {
        try {
          byte[] bytes = new byte[buf.readableBytes()];
          buf.readBytes(bytes);
          int off = 0;
          while (off + FrameCodec.HEADER_LEN <= bytes.length) {
            byte[] hdr = new byte[FrameCodec.HEADER_LEN];
            System.arraycopy(bytes, off, hdr, 0, FrameCodec.HEADER_LEN);
            int totalLen = FrameCodec.peekTotalLength(hdr);
            if (totalLen < FrameCodec.HEADER_LEN || off + totalLen > bytes.length) {
              break;
            }
            opcodes.add(FrameCodec.peekOpcode(hdr));
            off += totalLen;
          }
        } finally {
          buf.release();
        }
      }
    }
    return opcodes;
  }

  private static long findTimestampForDice(long baseMillis, int characterId, int desiredDice) {
    for (long candidate = baseMillis; candidate < baseMillis + 100L; candidate++) {
      int dice = 1 + (int) (Math.abs((candidate ^ (characterId * 31L)) % 6L));
      if (dice == desiredDice) {
        return candidate;
      }
    }
    throw new AssertionError("Could not find deterministic timestamp for dice=" + desiredDice);
  }

  private static void testMiniGamePushOrderSerialCleanupAndGoldSync(
      P12WaveStateDao dao, Path workDir) throws Exception {
    try (Connection conn = dao.database().open(); Statement stmt = conn.createStatement()) {
      stmt.execute("INSERT OR IGNORE INTO game_character(id, gold, dia) VALUES"
          + "(951, 0, 0),(952, 0, 0),(961, 0, 0),(962, 0, 0),"
          + "(971, 0, 0),(972, 0, 0),(981, 0, 0),(982, 0, 0),"
          + "(983, 0, 0),(984, 0, 0),(985, 0, 0),(986, 0, 0)");
    }
    AtomicLong fakeNow = new AtomicLong(5_000_000L);
    EmbeddedChannel actorCh = new EmbeddedChannel();
    EmbeddedChannel mateCh = new EmbeddedChannel();
    Map<String, List<Packet>> directInbox = new LinkedHashMap<>();
    List<String> walletSyncEvents = new ArrayList<>();
    try {
      PartyMiniGameService.setClock(fakeNow::get);
      PartyMiniGameService.setPacketSender(
          (sess, pkt) -> directInbox.computeIfAbsent(sess.id(), ignored -> new ArrayList<>()).add(pkt));

      // A) End-to-end P12WaveRouter.dispatch with EmbeddedChannel: reply strictly precedes push packets
      Session actorSess = new Session("mg-e2e-actor", actorCh, Stage.GAME);
      actorSess.characterId(951);
      actorSess.playerSerial(9501);
      actorSess.account("E2EActor");
      Session mateSess = new Session("mg-e2e-mate", mateCh, Stage.GAME);
      mateSess.characterId(952);
      mateSess.playerSerial(9502);
      mateSess.account("E2EMate");
      directInbox.put(actorSess.id(), new ArrayList<>());
      directInbox.put(mateSess.id(), new ArrayList<>());

      List<Packet> replies = new ArrayList<>();
      check(P12WaveRouter.dispatch(dao.database(), actorSess,
          new Packet(PartyMiniGameService.OP_AUTO_MATCHING, new PacketWriter().u32(41).toByteArray()),
          replies::add), "actor auto match dispatched");
      check(P12WaveRouter.dispatch(dao.database(), mateSess,
          new Packet(PartyMiniGameService.OP_AUTO_MATCHING, new PacketWriter().u32(41).toByteArray()),
          replies::add), "mate auto match dispatched");
      long e2eMatch = queryLong(dao, "SELECT match_id FROM minigame_player WHERE character_id=951");
      check(PartyMiniGameService.resolvePlayerSerial(e2eMatch, 951) == 9501
          && PartyMiniGameService.resolvePlayerSerial(e2eMatch, 952) == 9502,
          "both serials registered in MATCH_PLAYER_SERIALS");
      check(P12WaveRouter.dispatch(dao.database(), actorSess,
          new Packet(PartyMiniGameService.OP_READY, new byte[] {1}), replies::add), "actor ready");
      check(P12WaveRouter.dispatch(dao.database(), mateSess,
          new Packet(PartyMiniGameService.OP_READY, new byte[] {1}), replies::add), "mate ready");
      check(P12WaveRouter.dispatch(dao.database(), actorSess,
          new Packet(PartyMiniGameService.OP_START, new byte[0]), replies::add), "actor start");
      replies.clear();
      directInbox.values().forEach(List::clear);

      // Force dice=6 so newPos=6 (% 3 == 0) triggers S2C_TILE_REWARD + S2C_CHANGED_EVENT_POINT
      fakeNow.set(findTimestampForDice(fakeNow.get() + 1_000L, 951, 6));
      check(P12WaveRouter.dispatch(dao.database(), actorSess,
          new Packet(PartyMiniGameService.OP_ACTION, new byte[0]), replies::add), "actor action dispatched");
      check(replies.size() == 3
          && replies.get(0).opcode() == PartyMiniGameBroadcaster.S2C_ACTION
          && replies.get(1).opcode() == PartyMiniGameBroadcaster.S2C_TILE_REWARD
          && replies.get(2).opcode() == PartyMiniGameBroadcaster.S2C_CHANGED_EVENT_POINT,
          "OP_ACTION actor receives strict order: 55283 -> 30382 -> 39165, actual="
              + replies.stream().map(Packet::opcode).toList());
      check(directInbox.get(actorSess.id()).isEmpty(),
          "OP_ACTION actor receives 0 duplicate packets on broadcaster channel");
      List<Integer> mateActionOps = directInbox.get(mateSess.id()).stream().map(Packet::opcode).toList();
      check(mateActionOps.equals(List.of(
          PartyMiniGameBroadcaster.S2C_ACTION,
          PartyMiniGameBroadcaster.S2C_TILE_REWARD,
          PartyMiniGameBroadcaster.S2C_CHANGED_EVENT_POINT)),
          "OP_ACTION teammate receives broadcast order 55283 -> 30382 -> 39165, actual=" + mateActionOps);
      replies.clear();
      directInbox.values().forEach(List::clear);

      // OP_GOAL_EVENT_STAGE: 62024 before 39165
      try (Connection conn = dao.database().open(); Statement stmt = conn.createStatement()) {
        stmt.execute("UPDATE minigame_player SET laps_completed=1 WHERE match_id="
            + e2eMatch + " AND character_id=951");
      }
      fakeNow.addAndGet(15_000L);
      check(P12WaveRouter.dispatch(dao.database(), actorSess,
          new Packet(PartyMiniGameService.OP_GOAL_EVENT_STAGE, new byte[0]), replies::add), "actor goal dispatched");
      check(replies.size() == 2
          && replies.get(0).opcode() == PartyMiniGameBroadcaster.S2C_GOAL_EVENT_STAGE
          && replies.get(1).opcode() == PartyMiniGameBroadcaster.S2C_CHANGED_EVENT_POINT,
          "OP_GOAL_EVENT_STAGE actor receives strict order: 62024 -> 39165, actual="
              + replies.stream().map(Packet::opcode).toList());
      check(directInbox.get(actorSess.id()).isEmpty(),
          "OP_GOAL_EVENT_STAGE actor receives 0 direct broadcasts");
      List<Integer> mateGoalOps = directInbox.get(mateSess.id()).stream().map(Packet::opcode).toList();
      check(mateGoalOps.equals(List.of(
          PartyMiniGameBroadcaster.S2C_GOAL_EVENT_STAGE,
          PartyMiniGameBroadcaster.S2C_CHANGED_EVENT_POINT)),
          "OP_GOAL_EVENT_STAGE teammate receives 62024 -> 39165, actual=" + mateGoalOps);
      replies.clear();
      directInbox.values().forEach(List::clear);

      // OP_END_EVENT_STAGE: 19732 before 21176, Rank keeps real serials 9501/9502, then serials & room cleared
      fakeNow.addAndGet(5_000L);
      check(P12WaveRouter.dispatch(dao.database(), actorSess,
          new Packet(PartyMiniGameService.OP_END_EVENT_STAGE, new byte[0]), replies::add), "actor end dispatched");
      check(replies.size() == 2
          && replies.get(0).opcode() == PartyMiniGameBroadcaster.S2C_END_EVENT_STAGE
          && replies.get(1).opcode() == PartyMiniGameBroadcaster.S2C_END,
          "OP_END_EVENT_STAGE actor receives strict order: 19732 -> 21176, actual="
              + replies.stream().map(Packet::opcode).toList());
      check(directInbox.get(actorSess.id()).isEmpty(),
          "OP_END_EVENT_STAGE actor receives 0 direct broadcasts");
      Map<String, Object> decE2eEnd = decodeEndEventStageReply(replies.get(0).body());
      @SuppressWarnings("unchecked")
      List<Map<String, Object>> e2eRanks = (List<Map<String, Object>>) decE2eEnd.get("Rank");
      check(e2eRanks.size() == 2
          && ((Number) e2eRanks.get(0).get("PlayerSerial")).intValue() == 9501
          && ((Number) e2eRanks.get(1).get("PlayerSerial")).intValue() == 9502,
          "19732 Rank preserves real playerSerials 9501 & 9502 before cleanup");
      List<Integer> mateEndOps = directInbox.get(mateSess.id()).stream().map(Packet::opcode).toList();
      check(mateEndOps.equals(List.of(
          PartyMiniGameBroadcaster.S2C_END_EVENT_STAGE,
          PartyMiniGameBroadcaster.S2C_END)),
          "OP_END_EVENT_STAGE teammate receives 19732 -> 21176, actual=" + mateEndOps);
      check(!PartyMiniGameService.hasRoom(e2eMatch), "e2e room cleared after EndEventStage");
      check(PartyMiniGameService.resolvePlayerSerial(e2eMatch, 951) == 951
          && PartyMiniGameService.resolvePlayerSerial(e2eMatch, 952) == 952,
          "e2e MATCH_PLAYER_SERIALS cleared after EndEventStage");

      // B) Terminal serial cleanup across empty-room settlement, direct endEventStage, processTimeouts, and startup cleanup
      PartyMiniGameService.setRoomWalletSyncHook(
          (mid, cid, gold) -> walletSyncEvents.add(mid + ":" + cid + ":" + gold));

      // B1: Empty room (session == null) OP_END_EVENT_STAGE still removes MATCH_PLAYER_SERIALS
      Session s981 = createMiniGameSession("mg-981", 981, 9801, "Empty1");
      Session s982 = createMiniGameSession("mg-982", 982, 9802, "Empty2");
      sendMiniGame(dao, s981, PartyMiniGameService.OP_AUTO_MATCHING, new PacketWriter().u32(42).toByteArray());
      sendMiniGame(dao, s982, PartyMiniGameService.OP_AUTO_MATCHING, new PacketWriter().u32(42).toByteArray());
      long emptyRoomMatch = queryLong(dao, "SELECT match_id FROM minigame_player WHERE character_id=981");
      PartyMiniGameService.setReady(dao, emptyRoomMatch, 981, true);
      PartyMiniGameService.setReady(dao, emptyRoomMatch, 982, true);
      PartyMiniGameService.startMatch(dao, emptyRoomMatch, 981, fakeNow.addAndGet(1_000L));
      PartyMiniGameService.performAction(dao, emptyRoomMatch, 981, 3, fakeNow.addAndGet(1_000L));
      PartyMiniGameBroadcaster.clearRoom(emptyRoomMatch);
      check(PartyMiniGameService.resolvePlayerSerial(emptyRoomMatch, 981) == 9801,
          "serial still cached in MATCH_PLAYER_SERIALS even when broadcaster room is empty");
      fakeNow.addAndGet(190_000L);
      Map<String, Object> emptyEndOv = new LinkedHashMap<>();
      PartyMiniGameService.handlePacket(dao, 981, null,
          new Packet(PartyMiniGameService.OP_END_EVENT_STAGE, new byte[0]), emptyEndOv);
      check(Integer.valueOf(0).equals(emptyEndOv.get("Result")), "empty-room EndEventStage succeeded");
      check(!PartyMiniGameService.hasRoom(emptyRoomMatch)
          && PartyMiniGameService.resolvePlayerSerial(emptyRoomMatch, 981) == 981
          && PartyMiniGameService.resolvePlayerSerial(emptyRoomMatch, 982) == 982,
          "empty-room EndEventStage clears MATCH_PLAYER_SERIALS");

      // B2: Direct endEventStage clears serials + triggers roomWalletSyncHook for ALL rewarded members
      walletSyncEvents.clear();
      Session s983 = createMiniGameSession("mg-983", 983, 9803, "Direct1");
      Session s984 = createMiniGameSession("mg-984", 984, 9804, "Direct2");
      sendMiniGame(dao, s983, PartyMiniGameService.OP_AUTO_MATCHING, new PacketWriter().u32(43).toByteArray());
      sendMiniGame(dao, s984, PartyMiniGameService.OP_AUTO_MATCHING, new PacketWriter().u32(43).toByteArray());
      long directMatch = queryLong(dao, "SELECT match_id FROM minigame_player WHERE character_id=983");
      PartyMiniGameService.setReady(dao, directMatch, 983, true);
      PartyMiniGameService.setReady(dao, directMatch, 984, true);
      PartyMiniGameService.startMatch(dao, directMatch, 983, fakeNow.addAndGet(1_000L));
      PartyMiniGameService.performAction(dao, directMatch, 983, 4, fakeNow.addAndGet(1_000L));
      PartyMiniGameService.performAction(dao, directMatch, 984, 5, fakeNow.addAndGet(1_000L));
      var directEnd = PartyMiniGameService.endEventStage(dao, directMatch, 983, fakeNow.addAndGet(190_000L));
      check(directEnd.newlySettled(), "direct endEventStage settled");
      check(!PartyMiniGameService.hasRoom(directMatch)
          && PartyMiniGameService.resolvePlayerSerial(directMatch, 983) == 983
          && PartyMiniGameService.resolvePlayerSerial(directMatch, 984) == 984,
          "direct endEventStage clears MATCH_PLAYER_SERIALS and room");
      check(walletSyncEvents.size() == 2
          && walletSyncEvents.stream().anyMatch(e -> e.startsWith(directMatch + ":983:"))
          && walletSyncEvents.stream().anyMatch(e -> e.startsWith(directMatch + ":984:")),
          "direct endEventStage triggers roomWalletSyncHook for all rewarded members");

      // B3: processTimeouts settles timed-out match & closes expired empty lobby, cleaning serials + rooms
      walletSyncEvents.clear();
      Session s985 = createMiniGameSession("mg-985", 985, 9805, "Timeout1");
      Session s986 = createMiniGameSession("mg-986", 986, 9806, "Timeout2");
      sendMiniGame(dao, s985, PartyMiniGameService.OP_AUTO_MATCHING, new PacketWriter().u32(44).toByteArray());
      sendMiniGame(dao, s986, PartyMiniGameService.OP_AUTO_MATCHING, new PacketWriter().u32(44).toByteArray());
      long timeoutMatch = queryLong(dao, "SELECT match_id FROM minigame_player WHERE character_id=985");
      PartyMiniGameService.setReady(dao, timeoutMatch, 985, true);
      PartyMiniGameService.setReady(dao, timeoutMatch, 986, true);
      PartyMiniGameService.startMatch(dao, timeoutMatch, 985, fakeNow.addAndGet(1_000L));
      PartyMiniGameService.performAction(dao, timeoutMatch, 985, 2, fakeNow.addAndGet(1_000L));
      PartyMiniGameService.performAction(dao, timeoutMatch, 986, 3, fakeNow.addAndGet(1_000L));

      Session sLobby = createMiniGameSession("mg-lobby-exp", 981, 9811, "ExpLobby");
      sendMiniGame(dao, sLobby, PartyMiniGameService.OP_AUTO_MATCHING, new PacketWriter().u32(45).toByteArray());
      long expLobbyMatch = queryLong(dao,
          "SELECT match_id FROM minigame_match WHERE state='LOBBY' AND host_id=981 ORDER BY match_id DESC LIMIT 1");
      check(PartyMiniGameService.resolvePlayerSerial(expLobbyMatch, 981) == 9811, "exp lobby serial cached");
      fakeNow.addAndGet(190_000L);
      var sweepRes = PartyMiniGameService.processTimeouts(dao);
      check(sweepRes.matchesSettled() >= 1 && sweepRes.lobbiesCleaned() >= 1,
          "processTimeouts settled match and cleaned expired lobby");
      check(!PartyMiniGameService.hasRoom(timeoutMatch)
          && PartyMiniGameService.resolvePlayerSerial(timeoutMatch, 985) == 985
          && PartyMiniGameService.resolvePlayerSerial(timeoutMatch, 986) == 986,
          "processTimeouts clears MATCH_PLAYER_SERIALS and room for timed-out match");
      check(!PartyMiniGameService.hasRoom(expLobbyMatch)
          && PartyMiniGameService.resolvePlayerSerial(expLobbyMatch, 981) == 981,
          "processTimeouts clears MATCH_PLAYER_SERIALS and room for expired lobby");
      check(walletSyncEvents.size() == 2
          && walletSyncEvents.stream().anyMatch(e -> e.startsWith(timeoutMatch + ":985:"))
          && walletSyncEvents.stream().anyMatch(e -> e.startsWith(timeoutMatch + ":986:")),
          "processTimeouts triggers roomWalletSyncHook for all rewarded members");

      // B4: cleanupStaleMatchesOnStartup clears MATCH_PLAYER_SERIALS and rooms
      sendMiniGame(dao, sLobby, PartyMiniGameService.OP_AUTO_MATCHING, new PacketWriter().u32(46).toByteArray());
      long staleMatch = queryLong(dao,
          "SELECT match_id FROM minigame_match WHERE state='LOBBY' AND host_id=981 ORDER BY match_id DESC LIMIT 1");
      check(PartyMiniGameService.resolvePlayerSerial(staleMatch, 981) == 9811, "stale match serial cached");
      check(PartyMiniGameService.cleanupStaleMatchesOnStartup(dao, fakeNow.addAndGet(1_000L)) >= 1,
          "startup cleanup closed stale match");
      check(!PartyMiniGameService.hasRoom(staleMatch)
          && PartyMiniGameService.resolvePlayerSerial(staleMatch, 981) == 981,
          "cleanupStaleMatchesOnStartup clears MATCH_PLAYER_SERIALS and room");

      // C1) Actor gets 0 gold (0-action AFK) while teammate gets positive gold -> STOCK_GOLD_SYNC_KEY must NOT be set
      walletSyncEvents.clear();
      long zeroActorMatch = PartyMiniGameService.autoMatch(dao, 961, "ZeroActor", 47);
      check(PartyMiniGameService.autoMatch(dao, 962, "GoldMate", 47) == zeroActorMatch, "961/962 matched");
      PartyMiniGameService.setReady(dao, zeroActorMatch, 961, true);
      PartyMiniGameService.setReady(dao, zeroActorMatch, 962, true);
      PartyMiniGameService.startMatch(dao, zeroActorMatch, 961, fakeNow.addAndGet(1_000L));
      // Advance turn to 962 via turn timeout (961 stays 0 score; 962 takes action and gets gold)
      try (Connection conn = dao.database().open(); Statement stmt = conn.createStatement()) {
        stmt.execute("UPDATE minigame_match SET active_actor_id=962 WHERE match_id=" + zeroActorMatch);
      }
      PartyMiniGameService.performAction(dao, zeroActorMatch, 962, 4, fakeNow.addAndGet(1_000L));
      fakeNow.addAndGet(190_000L);
      Map<String, Object> zeroActorEndOv = new LinkedHashMap<>();
      PartyMiniGameService.handlePacket(dao, 961, null,
          new Packet(PartyMiniGameService.OP_END_EVENT_STAGE, new byte[0]), zeroActorEndOv);
      check(Integer.valueOf(0).equals(zeroActorEndOv.get("Result")), "zero-gold actor EndEventStage ok");
      check(!Boolean.TRUE.equals(zeroActorEndOv.get(P12StockSaveBridge.STOCK_GOLD_SYNC_KEY)),
          "STOCK_GOLD_SYNC_KEY must NOT be set when actor earns 0 gold even though teammate earned gold");
      check(walletSyncEvents.size() == 1
          && walletSyncEvents.get(0).startsWith(zeroActorMatch + ":962:"),
          "roomWalletSyncHook fires once for rewarded teammate 962 only");

      // C2) End-to-end P12WaveRouter.tryHandle + GameContext + bindSessionWalletSync:
      // actor receives 19732 -> 21176 -> 9317 (exactly once), teammate receives 9317 exactly once
      PartyMiniGameService.resetPacketSender();
      Path ctxDbPath = workDir.resolve("minigame_gold_sync_e2e.db");
      Path resRoot = Path.of("resource-minimal").toAbsolutePath().normalize();
      SoloBalance solo = new SoloBalance(false, 0, 0, 0, 1, 100, 0);
      EmbeddedChannel ctxActorCh = new EmbeddedChannel();
      EmbeddedChannel ctxMateCh = new EmbeddedChannel();
      try (Database ctxDb = new Database(ctxDbPath.toString(), solo)) {
        ctxDb.applySchema();
        try (Connection conn = ctxDb.open(); Statement st = conn.createStatement()) {
          st.execute("INSERT OR IGNORE INTO account(id, login, password_hash) VALUES(9701,'Acc971',''),(9702,'Acc972','')");
          st.execute("INSERT OR IGNORE INTO game_character(id, account_id, slot_index, name, class_id, level, gold, dia) VALUES"
              + "(971, 9701, 0, 'GoldActor', 1, 70, 0, 0),(972, 9702, 0, 'GoldMate', 1, 70, 0, 0)");
        }
        ServerConfig cfg = new ServerConfig(
            "127.0.0.1", 39138, 39136, 39135, ctxDbPath.toString(), resRoot.toString(),
            ServerConfig.FrameMode.FRAMED, 4096, "test", "COMFORTABLE", "127.0.0.1", "WARN",
            false, 65389, false, false, "13", false, 1, 1, 1, 60, false, "", solo);
        var ctxCtor = GameContext.class.getDeclaredConstructor(
            ServerConfig.class, Database.class, WaveSpawner.View.class);
        ctxCtor.setAccessible(true);
        try (GameContext ctx = ctxCtor.newInstance(
            cfg, ctxDb, WaveSpawner.prepareResourceRoot(resRoot.toString()))) {
          PartyMiniGameService.bindSessionWalletSync(ctx);
          Session ctxActor = new Session("ctx-actor-971", ctxActorCh, Stage.GAME);
          ctxActor.characterId(971);
          ctxActor.playerSerial(9701);
          ctxActor.account("Acc971");
          ctxActor.accountId(9701L);
          ctx.sessions().add(ctxActor);
          ctx.sessions().claimAccountOwnership(ctxActor);
          Session ctxMate = new Session("ctx-mate-972", ctxMateCh, Stage.GAME);
          ctxMate.characterId(972);
          ctxMate.playerSerial(9702);
          ctxMate.account("Acc972");
          ctxMate.accountId(9702L);
          ctx.sessions().add(ctxMate);
          ctx.sessions().claimAccountOwnership(ctxMate);

          P12WaveStateDao ctxDao = new P12WaveStateDao(ctxDb);
          check(P12WaveRouter.tryHandle(ctx, ctxActor,
              new Packet(PartyMiniGameService.OP_AUTO_MATCHING, new PacketWriter().u32(48).toByteArray())),
              "tryHandle actor autoMatch");
          check(P12WaveRouter.tryHandle(ctx, ctxMate,
              new Packet(PartyMiniGameService.OP_AUTO_MATCHING, new PacketWriter().u32(48).toByteArray())),
              "tryHandle mate autoMatch");
          long ctxMatch = queryLong(ctxDao, "SELECT match_id FROM minigame_player WHERE character_id=971");
          PartyMiniGameService.setReady(ctxDao, ctxMatch, 971, true);
          PartyMiniGameService.setReady(ctxDao, ctxMatch, 972, true);
          PartyMiniGameService.startMatch(ctxDao, ctxMatch, 971, fakeNow.addAndGet(1_000L));
          PartyMiniGameService.performAction(ctxDao, ctxMatch, 971, 5, fakeNow.addAndGet(1_000L));
          PartyMiniGameService.performAction(ctxDao, ctxMatch, 972, 4, fakeNow.addAndGet(1_000L));
          drainFrameOpcodes(ctxActorCh);
          drainFrameOpcodes(ctxMateCh);

          fakeNow.addAndGet(190_000L);
          check(P12WaveRouter.tryHandle(ctx, ctxActor,
              new Packet(PartyMiniGameService.OP_END_EVENT_STAGE, new byte[0])),
              "tryHandle actor EndEventStage");
          List<Integer> actorWireOps = drainFrameOpcodes(ctxActorCh);
          List<Integer> mateWireOps = drainFrameOpcodes(ctxMateCh);
          check(actorWireOps.equals(List.of(
              PartyMiniGameBroadcaster.S2C_END_EVENT_STAGE,
              PartyMiniGameBroadcaster.S2C_END,
              9317)),
              "tryHandle actor wire order must be [19732, 21176, 9317] with 1x gold sync, actual=" + actorWireOps);
          long mateGoldSyncCount = mateWireOps.stream().filter(op -> op == 9317).count();
          check(mateGoldSyncCount == 1L
              && mateWireOps.contains(PartyMiniGameBroadcaster.S2C_END_EVENT_STAGE)
              && mateWireOps.contains(PartyMiniGameBroadcaster.S2C_END),
              "tryHandle teammate receives 1x 9317 gold sync + 19732 + 21176, actual=" + mateWireOps);

          // Duplicate OP_END_EVENT_STAGE via tryHandle must NOT trigger another 9317
          check(P12WaveRouter.tryHandle(ctx, ctxActor,
              new Packet(PartyMiniGameService.OP_END_EVENT_STAGE, new byte[0])),
              "duplicate tryHandle actor EndEventStage");
          List<Integer> dupActorOps = drainFrameOpcodes(ctxActorCh);
          List<Integer> dupMateOps = drainFrameOpcodes(ctxMateCh);
          check(!dupActorOps.contains(9317) && !dupMateOps.contains(9317),
              "duplicate EndEventStage emits 0 gold sync frames");
        }
      } finally {
        ctxActorCh.finishAndReleaseAll();
        ctxMateCh.finishAndReleaseAll();
        Files.deleteIfExists(ctxDbPath);
      }
    } finally {
      actorCh.finishAndReleaseAll();
      mateCh.finishAndReleaseAll();
      PartyMiniGameService.resetPacketSender();
      PartyMiniGameService.setRoomWalletSyncHook(null);
      PartyMiniGameService.resetClock();
    }
  }

  private static void testAutoBattleDisconnect(P12WaveStateDao dao) throws Exception {
    dao.runAtomic(true, conn -> {
      try (Statement st = conn.createStatement()) {
        st.execute("CREATE TABLE IF NOT EXISTS p14_auto_room("
            + "id INTEGER PRIMARY KEY AUTOINCREMENT, title TEXT NOT NULL, stage_id TEXT NOT NULL,"
            + "owner_id INTEGER NOT NULL UNIQUE, cost INTEGER NOT NULL CHECK(cost=0))");
        st.execute("CREATE TABLE IF NOT EXISTS p14_auto_seat("
            + "character_id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL,"
            + "room_id INTEGER NOT NULL REFERENCES p14_auto_room(id) ON DELETE CASCADE,"
            + "seat INTEGER NOT NULL CHECK(seat IN(0,1)), state TEXT NOT NULL,"
            + "UNIQUE(room_id,seat), UNIQUE(room_id,account_id))");
        st.execute("CREATE TABLE IF NOT EXISTS p14_auto_card("
            + "character_id INTEGER NOT NULL REFERENCES p14_auto_seat(character_id) ON DELETE CASCADE,"
            + "card_id TEXT NOT NULL, pos_x INTEGER NOT NULL, pos_y INTEGER NOT NULL,"
            + "PRIMARY KEY(character_id,card_id), UNIQUE(character_id,pos_x,pos_y))");
        st.execute("INSERT INTO p14_auto_room(id,title,stage_id,owner_id,cost) VALUES(50,'Duel','RgCd01_St01',831,0)");
        st.execute("INSERT INTO p14_auto_seat(character_id,account_id,room_id,seat,state) VALUES"
            + "(831,8310,50,0,'LOCKED'),(832,8320,50,1,'POSITIONED')");
        st.execute("INSERT INTO p14_auto_card(character_id,card_id,pos_x,pos_y) VALUES"
            + "(831,'CardA',0,0),(832,'CardB',0,0)");
      }
      return null;
    });
    AutoBattleRooms.onDisconnect(dao, 832);
    P12ProgressionMiscService.clearAutoBattleState(832);
    check("IDLE".equals(P12ProgressionMiscService.currentAutoBattleState(832)), "autobattle cache cleared");
    check(queryInt(dao, "SELECT count(*) FROM p14_auto_seat WHERE character_id=832") == 0, "guest seat freed");
    check("WAITING".equals(queryStr(dao, "SELECT state FROM p14_auto_seat WHERE character_id=831")),
        "owner reset to WAITING");
    check(queryInt(dao, "SELECT count(*) FROM p14_auto_card") == 0, "all cards cleared");
    check(queryInt(dao, "SELECT count(*) FROM p14_auto_battle_log WHERE room_id=50 AND winner_id=831"
        + " AND loser_id=832 AND seed_hex='FORFEIT_DISCONNECT'") == 1, "forfeit battle log recorded");
    check(queryInt(dao, "SELECT rating FROM p14_auto_rating WHERE character_id=831") > 1000, "owner elo up");
    check(queryInt(dao, "SELECT rating FROM p14_auto_rating WHERE character_id=832") < 1000, "guest elo down");
    check("LEFT".equals(queryStr(dao, "SELECT status FROM p12_autobattle_session WHERE character_id=832")),
        "guest session LEFT");
    check("ROOM_OPEN".equals(queryStr(dao, "SELECT status FROM p12_autobattle_session WHERE character_id=831")),
        "owner session ROOM_OPEN");

    dao.runAtomic(true, conn -> {
      try (Statement st = conn.createStatement()) {
        st.execute("INSERT INTO p14_auto_seat(character_id,account_id,room_id,seat,state) VALUES"
            + "(832,8320,50,1,'WAITING')");
      }
      return null;
    });
    AutoBattleRooms.onDisconnect(dao, 831);
    AutoBattleRooms.onDisconnect(dao, 831);
    P12ProgressionMiscService.clearAutoBattleState(831);
    check(queryInt(dao, "SELECT count(*) FROM p14_auto_room WHERE id=50") == 0, "owner disconnect disbanded room");
    check(queryInt(dao, "SELECT count(*) FROM p14_auto_seat WHERE room_id=50") == 0, "all seats cascaded");
    check("LEFT".equals(queryStr(dao, "SELECT status FROM p12_autobattle_session WHERE character_id=831")),
        "owner session LEFT");
    check("LEFT".equals(queryStr(dao, "SELECT status FROM p12_autobattle_session WHERE character_id=832")),
        "disbanded guest session LEFT");
  }

  private record DecodedRaidListItem(
      int raidSerial, String title, String regionId, long leaderAccountId,
      int stateCode, int currentPhase, int maxPhases, int memberCount, boolean isRecruit) {}

  private record DecodedRaidListReply(
      boolean isSuccess, List<DecodedRaidListItem> items, long currentPage, int totalPage) {}

  private static DecodedRaidListReply decodeRaidListReply(byte[] body) {
    PacketReader reader = new PacketReader(body);
    boolean isSuccess = reader.u8() == 1;
    check(reader.u16() == 37753 && reader.u16() == P12BinaryWireCodec.ARRAY_TYPE_TAG,
        "RaidListInfo array header mismatch");
    int count = (int) reader.u32();
    List<DecodedRaidListItem> items = new ArrayList<>(count);
    for (int i = 0; i < count; i++) {
      check(reader.u16() == P12BinaryWireCodec.itemTag16(i), "RaidListInfo item tag mismatch");
      check(reader.u16() == RaidInstanceService.RaidWire.RAID_LIST_ELEM_TYPE16,
          "RaidListInfo elemType16 mismatch");
      int serial = (int) reader.u32();
      String title = RaidInstanceService.RaidWire.readWideStringSafe(reader);
      String region = RaidInstanceService.RaidWire.readWideStringSafe(reader);
      long leaderAcc = reader.u64();
      int stateCode = (int) reader.u32();
      int curPhase = (int) reader.u32();
      int maxPhases = (int) reader.u32();
      int memberCount = (int) reader.u32();
      boolean isRecruit = reader.u8() == 1;
      items.add(new DecodedRaidListItem(
          serial, title, region, leaderAcc, stateCode, curPhase, maxPhases, memberCount, isRecruit));
    }
    long currentPage = reader.u32();
    int totalPage = (int) reader.u32();
    check(reader.remaining() == 0, "Unread bytes in RequestRaidList reply: " + reader.remaining());
    return new DecodedRaidListReply(isSuccess, items, currentPage, totalPage);
  }

  private static void assertSchemaAlignedKeys(int c2sOpcode, Map<String, Object> overrides) {
    var schema = P12BinaryWireCodec.route(c2sOpcode);
    check(schema != null, "missing schema for opcode 0x" + Integer.toHexString(c2sOpcode));
    Set<String> allowed = new HashSet<>();
    for (var field : schema.fields()) {
      allowed.add(field.name());
      allowed.add(field.indexedKey());
    }
    for (String key : overrides.keySet()) {
      if ("zenith.suppressUnresolvedReply".equals(key)
          || "RequesterCount".equals(key)
          || "MemberCount".equals(key)
          || (c2sOpcode == RaidInstanceService.OP_UPDATE_MEMBER_INFO
              && ("Result".equals(key) || "RaidSerial".equals(key)))) {
        continue;
      }
      check(allowed.contains(key),
          "Dirty non-schema key '" + key + "' for opcode 0x" + Integer.toHexString(c2sOpcode));
    }
  }

  private static Map<String, Object> sendRaidPacket(
      P12WaveStateDao dao, int actorId, Session session, int opcode, byte[] body) {
    Map<String, Object> ov = new LinkedHashMap<>();
    RaidInstanceService.handlePacket(dao, actorId, session, new Packet(opcode, body), ov);
    assertSchemaAlignedKeys(opcode, ov);
    return ov;
  }

  private static void testRaidWireCodecAndSchemaAlignment(P12WaveStateDao dao) throws Exception {
    try (Connection conn = dao.database().open(); Statement st = conn.createStatement()) {
      st.execute("INSERT OR REPLACE INTO game_character(id, level, gold, dia) VALUES"
          + "(901,70,0,0),(902,70,0,0),(903,70,0,0)");
    }
    Session leaderSession = new Session("raid-wire-lead", new io.netty.channel.embedded.EmbeddedChannel(),
        org.jfzr.session.Stage.GAME);
    leaderSession.account("LeadAccount901");
    leaderSession.accountId(901000L);
    Session mateSession = new Session("raid-wire-mate", new io.netty.channel.embedded.EmbeddedChannel(),
        org.jfzr.session.Stage.GAME);
    mateSession.account("MateAccount902");
    mateSession.accountId(902000L);

    // 1. CreateRaid C2S decoding + S2C exact schema & containers (Serial, LeaderOidAccount, Members, StageInfos)
    byte[] createBody = new PacketWriter()
        .bytes(RoleListBuilder.wstr("WireAlpha"))
        .bytes(RoleListBuilder.wstr("RgRd03"))
        .u8(0)
        .toByteArray();
    Map<String, Object> createOv = sendRaidPacket(
        dao, 901, leaderSession, RaidInstanceService.OP_CREATE_RAID, createBody);
    check(Integer.valueOf(0).equals(createOv.get("Result")), "CreateRaid Result=0");
    check(!createOv.containsKey("RaidSerial"), "CreateRaid must not contain dirty RaidSerial key");
    int serial = ((Number) createOv.get("Serial")).intValue();
    check(serial > 0, "CreateRaid returns non-zero Serial");
    check(Long.valueOf(901000L).equals(createOv.get("LeaderOidAccount")),
        "CreateRaid uses real Session.accountId()");
    check("WireAlpha".equals(createOv.get("Title"))
        && "RgRd03".equals(createOv.get("RegionId"))
        && "RgRd03_WaitingVillage".equals(createOv.get("WaitingVillageId"))
        && Boolean.FALSE.equals(createOv.get("IsRecruit"))
        && "LeadAccount901".equals(createOv.get("AccountId")),
        "CreateRaid S2C fields decoded from C2S and SoloRaidDirector");
    check(createOv.get("Members") instanceof ContainerPayload membersPayload
        && membersPayload.arrayItems().size() == 1, "CreateRaid Members container has leader");
    check(createOv.get("StageInfos") instanceof ContainerPayload stageMapPayload
        && stageMapPayload.mapEntries().size() == 4, "CreateRaid RgRd03 StageInfos map has 4 phases");
    Packet createWire = P12BinaryWireCodec.encodeReply(
        P12BinaryWireCodec.route(RaidInstanceService.OP_CREATE_RAID), createOv);
    check(createWire.opcode() == 0xB6A8 && createWire.body().length > 40, "CreateRaid wire encoded");

    // 2. RequestRaidList with RegionId filter & page clamping (page=0 -> 1)
    byte[] listQueryBody = new PacketWriter()
        .bytes(RoleListBuilder.wstr("RgRd03"))
        .u32(0)
        .toByteArray();
    List<Packet> listReplies = new ArrayList<>();
    P12RaidQueries.respond(dao, P12BinaryWireCodec.route(RaidInstanceService.OP_REQ_RAID_LIST),
        new Packet(RaidInstanceService.OP_REQ_RAID_LIST, listQueryBody), listReplies::add);
    check(listReplies.size() == 1, "filtered RequestRaidList emitted");
    DecodedRaidListReply filteredList = decodeRaidListReply(listReplies.get(0).body());
    check(filteredList.isSuccess() && filteredList.currentPage() == 1L && filteredList.totalPage() == 1
        && filteredList.items().size() == 1
        && filteredList.items().get(0).raidSerial() == serial
        && "WireAlpha".equals(filteredList.items().get(0).title())
        && !filteredList.items().get(0).isRecruit()
        && filteredList.items().get(0).maxPhases() == 4,
        "RequestRaidList filtered and clamped page decoded accurately");

    // 3. EditRaid C2S decoding & S2C alignment
    byte[] editBody = new PacketWriter()
        .bytes(RoleListBuilder.wstr("WireAlphaEdited"))
        .u8(1)
        .toByteArray();
    Map<String, Object> editOv = sendRaidPacket(
        dao, 901, leaderSession, RaidInstanceService.OP_EDIT_RAID, editBody);
    check(Integer.valueOf(0).equals(editOv.get("Result"))
        && "WireAlphaEdited".equals(editOv.get("Title"))
        && Boolean.TRUE.equals(editOv.get("IsRecruit")), "EditRaid updated title and recruit flag");

    // 4. RequestJoinRaid -> RequestJoinRaidList / RegisterJoinRaidList -> AnswerJoinRaid -> RequestRaidSimpleInfo
    Map<String, Object> reqJoinOv = sendRaidPacket(
        dao, 902, mateSession, RaidInstanceService.OP_REQ_JOIN_RAID,
        new PacketWriter().u32(serial).toByteArray());
    check(Integer.valueOf(0).equals(reqJoinOv.get("Result"))
        && Integer.valueOf(serial).equals(reqJoinOv.get("RaidSerial"))
        && Long.valueOf(902000L).equals(reqJoinOv.get("OidAccount")),
        "RequestJoinRaid registered requester");

    Map<String, Object> joinListOv = sendRaidPacket(
        dao, 901, leaderSession, RaidInstanceService.OP_REQ_JOIN_LIST,
        new PacketWriter().u32(serial).toByteArray());
    check(Integer.valueOf(0).equals(joinListOv.get("Result"))
        && !joinListOv.containsKey("IsSuccess")
        && !joinListOv.containsKey("CurrentPage")
        && !joinListOv.containsKey("TotalPage")
        && joinListOv.get("Requesters") instanceof ContainerPayload reqPayload
        && reqPayload.arrayItems().size() == 1,
        "RequestJoinRaidList aligns exact schema (Result + Requesters only)");

    Map<String, Object> regJoinListOv = sendRaidPacket(
        dao, 901, leaderSession, RaidInstanceService.OP_REG_JOIN_LIST,
        new PacketWriter().bytes(RoleListBuilder.wstr("RgRd03")).u32(1).toByteArray());
    check(Boolean.TRUE.equals(regJoinListOv.get("IsSuccess"))
        && Long.valueOf(1L).equals(regJoinListOv.get("CurrentPage"))
        && Integer.valueOf(1).equals(regJoinListOv.get("TotalPage"))
        && regJoinListOv.get("Requesters") instanceof ContainerPayload regReqPayload
        && regReqPayload.arrayItems().size() == 1,
        "RegisterJoinRaidList encodes Requesters and pagination");

    byte[] answerBody = new PacketWriter().u32(serial).u64(902L).u32(1).toByteArray();
    Map<String, Object> answerOv = sendRaidPacket(
        dao, 901, leaderSession, RaidInstanceService.OP_ANSWER_JOIN, answerBody);
    check(Integer.valueOf(0).equals(answerOv.get("Result"))
        && Long.valueOf(902L).equals(answerOv.get("AcceptedOidPlayer"))
        && Long.valueOf(902000L).equals(answerOv.get("OidAccount")),
        "AnswerJoinRaid accepted requester into raid");

    Map<String, Object> simpleOv = sendRaidPacket(
        dao, 901, leaderSession, RaidInstanceService.OP_REQ_SIMPLE_INFO,
        new PacketWriter().u32(serial).toByteArray());
    check(Integer.valueOf(0).equals(simpleOv.get("Result"))
        && Integer.valueOf(serial).equals(simpleOv.get("Serial"))
        && "WireAlphaEdited".equals(simpleOv.get("Title"))
        && simpleOv.get("Members") instanceof ContainerPayload simpleMembers
        && simpleMembers.arrayItems().size() == 2,
        "RequestRaidSimpleInfo encodes both members");

    // 5. ChangeRaidReadyState bidirectional (ready=1 -> MemberState=2, ready=0 -> MemberState=1)
    Map<String, Object> readyOn = sendRaidPacket(
        dao, 902, mateSession, RaidInstanceService.OP_CHANGE_READY, new byte[] {1});
    check(Integer.valueOf(0).equals(readyOn.get("Result"))
        && Integer.valueOf(2).equals(readyOn.get("MemberState"))
        && Long.valueOf(902L).equals(readyOn.get("OidPlayer")),
        "ChangeRaidReadyState ready=1 -> MemberState=2");
    Map<String, Object> readyOff = sendRaidPacket(
        dao, 902, mateSession, RaidInstanceService.OP_CHANGE_READY, new byte[] {0});
    check(Integer.valueOf(0).equals(readyOff.get("Result"))
        && Integer.valueOf(1).equals(readyOff.get("MemberState"))
        && Long.valueOf(902L).equals(readyOff.get("OidPlayer")),
        "ChangeRaidReadyState ready=0 -> MemberState=1");

    // 6. SetRaidParty + UpdateRaidMemberInfo
    Map<String, Object> setPartyOv = sendRaidPacket(
        dao, 901, leaderSession, RaidInstanceService.OP_SET_RAID_PARTY,
        new PacketWriter().u64(902L).u32(2).toByteArray());
    check(Integer.valueOf(0).equals(setPartyOv.get("Result"))
        && Long.valueOf(2L).equals(setPartyOv.get("NewPartyType")),
        "SetRaidParty moved member to party 2");
    Map<String, Object> updateMembersOv = sendRaidPacket(
        dao, 901, leaderSession, RaidInstanceService.OP_UPDATE_MEMBER_INFO, new byte[0]);
    check(updateMembersOv.get("UpdateMemberInfos") instanceof ContainerPayload updMembers
        && updMembers.arrayItems().size() == 2,
        "UpdateRaidMemberInfo encodes 2 members");

    // 7. LeaveRaid leader handoff (AccountId + ChangeLeaderOidAccount, no PlayerId)
    Map<String, Object> leaveOv = sendRaidPacket(
        dao, 901, leaderSession, RaidInstanceService.OP_LEAVE_RAID, new byte[0]);
    check(Integer.valueOf(0).equals(leaveOv.get("Result"))
        && !leaveOv.containsKey("PlayerId")
        && "LeadAccount901".equals(leaveOv.get("AccountId"))
        && Long.valueOf(902000L).equals(leaveOv.get("ChangeLeaderOidAccount"))
        && Long.valueOf(901L).equals(leaveOv.get("OidPlayer")),
        "LeaveRaid returns AccountId and transferred ChangeLeaderOidAccount without PlayerId");

    // 8. Negative tests: truncated / malformed C2S bodies must fail cleanly without throwing
    Map<String, Object> badCreate = sendRaidPacket(
        dao, 903, null, RaidInstanceService.OP_CREATE_RAID, new byte[] {0x05, 0x00, 0x41, 0x00});
    check(Integer.valueOf(1).equals(badCreate.get("Result"))
        && Integer.valueOf(0).equals(badCreate.get("Serial")),
        "truncated CreateRaid body rejected safely");
    Map<String, Object> badReady = sendRaidPacket(
        dao, 902, mateSession, RaidInstanceService.OP_CHANGE_READY, new byte[] {0x02});
    check(Integer.valueOf(1).equals(badReady.get("Result")),
        "invalid bool byte in ChangeRaidReadyState rejected");
    Map<String, Object> badList = sendRaidPacket(
        dao, 902, mateSession, RaidInstanceService.OP_REQ_RAID_LIST, new byte[] {0x04, 0x00});
    check(Boolean.FALSE.equals(badList.get("IsSuccess")),
        "truncated RequestRaidList body returns IsSuccess=false");
    Map<String, Object> badSimple = sendRaidPacket(
        dao, 902, mateSession, RaidInstanceService.OP_REQ_SIMPLE_INFO, new byte[0]);
    check(Integer.valueOf(1).equals(badSimple.get("Result")),
        "empty RequestRaidSimpleInfo rejected");

    // Cleanup
    RaidInstanceService.onDisconnect(dao, 902);
  }

  private static int queryInt(P12WaveStateDao dao, String sql) throws Exception {
    try (Connection conn = dao.database().open();
        Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery(sql)) {
      check(rs.next(), "missing row for: " + sql);
      return rs.getInt(1);
    }
  }

  private static String queryStr(P12WaveStateDao dao, String sql) throws Exception {
    try (Connection conn = dao.database().open();
        Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery(sql)) {
      check(rs.next(), "missing row for: " + sql);
      return rs.getString(1);
    }
  }

  private static void check(boolean ok, String msg) {
    if (!ok) {
      throw new AssertionError("FAILED: " + msg);
    }
  }

  private static void expectReject(Runnable action, String label) {
    try {
      action.run();
      throw new AssertionError("Expected rejection for: " + label);
    } catch (BusinessRejectionException expected) {
      if (expected.getMessage() == null || expected.getMessage().isBlank()) {
        throw new AssertionError("Empty rejection message for: " + label);
      }
    }
  }
}