/* 【模块职责】以独立临时 SQLite 库验证 Phase E2 世界领主、自动对战、无尽裂隙与收藏/力量/契约/幸运数字持久化。
 * 【上游入口与下游输出】独立命令行回归入口，绝不触碰生产库 ser/data/jfzr.db；全部断言通过时打印 PASS 摘要。
 * 【线程模型与不变量】单线程按域隔离建临时库并自动清理；重复领取、重复举报、越界量表与未就绪结算须严格拒绝。
 * 【安全修改指南（供人类与轻量 AI 阅读）】新增 E2 子系统时补对应负例断言，禁止写入或依赖静态假榜。
 */

import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.P12EconomyService;
import org.jfzr.feature.P12ProgressionMiscService;
import org.jfzr.feature.P12StockSaveBridge;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.feature.ContractAndLuckyService;
import org.jfzr.feature.Phase9CollectionActivities;
import org.jfzr.feature.Phase9Endgame;
import org.jfzr.feature.Phase9ForceActivities;
import org.jfzr.feature.SpecialAttackStateService;
import org.jfzr.feature.zenith.EndlessRiftSessionService;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.Phase8EconomyCodec;
import org.jfzr.protocol.WaveSpawner;
import org.jfzr.pvp.arena.autobattle.AutoBattleRooms;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;
import org.jfzr.world.zenithboss.WorldBossCatalog;
import org.jfzr.world.zenithboss.WorldBossQueries;
import org.jfzr.world.zenithboss.WorldBossService;

public final class PhaseEWorldBossEndgameRegression {
  private static void check(boolean ok, String msg) {
    if (!ok) {
      throw new AssertionError("FAIL: " + msg);
    }
  }

  public static void main(String[] args) throws Exception {
    Path resRoot = args.length > 0 ? Path.of(args[0]) : Path.of("E:\\疾风之刃\\Resource");
    System.setProperty("jfzr.resourceRoot", resRoot.toString());
    Path tmpDir = Files.createTempDirectory("phase-e2-reg-");
    try {
      org.jfzr.feature.CrestSlotWitness.collectionPanel(tmpDir.resolve("collection-panel"));
      String dbPath = tmpDir.resolve("e2_test.db").toString();
      try (Database db = new Database(dbPath, new SoloBalance(true, 0, 0, 0, 1, 150, 0))) {
        try {
          seedBaseSchema(db);
          testWorldBoss(db, resRoot);
          testAutoBattle(db);
          testEndlessRift(db);
          testCollectionAndForce(db, resRoot);
          testContractLuckyAndUi2(db);
          verifyNumberBoardCharges(db);
          org.jfzr.feature.ContractLifecycleRegression.run(db);
          ordinaryReceipts(db);
          org.jfzr.world.zenithboss.WorldBossBoardRegression.concurrentContribution(db);
        } finally {
          P12WaveRouter.shutdownBatchEngine(db);
        }
      }
      System.out.println("PASS PhaseEWorldBossEndgameRegression: worldboss=OK autobattle=OK rift=OK"
          + " collection=29 force=5 contract_lucky_ui2=OK");
    } finally {
      try (var stream = Files.walk(tmpDir)) {
        stream.sorted((a, b) -> b.compareTo(a)).forEach(p -> p.toFile().delete());
      }
    }
  }

  private static void seedBaseSchema(Database db) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE IF NOT EXISTS account (id INTEGER PRIMARY KEY, login TEXT UNIQUE NOT NULL, banned INTEGER NOT NULL DEFAULT 0)");
      st.execute("CREATE TABLE IF NOT EXISTS game_character (id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL, name TEXT UNIQUE NOT NULL, level INTEGER NOT NULL DEFAULT 60, gold INTEGER NOT NULL DEFAULT 10000, delete_at TEXT)");
      st.execute("CREATE TABLE IF NOT EXISTS character_inventory ("
          + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL,"
          + " slot_key INTEGER NOT NULL DEFAULT 0, slot_index INTEGER NOT NULL DEFAULT 0,"
          + " item_serial INTEGER NOT NULL DEFAULT 0, item_serial_hi INTEGER NOT NULL DEFAULT 0,"
          + " item_id TEXT NOT NULL, item_row_id INTEGER NOT NULL DEFAULT 0,"
          + " grade TEXT DEFAULT 'LOW', durability REAL NOT NULL DEFAULT 0,"
          + " stack_count INTEGER NOT NULL DEFAULT 1, equipped INTEGER NOT NULL DEFAULT 0,"
          + " tab INTEGER NOT NULL DEFAULT 0, option_choice TEXT)");
      st.execute("CREATE TABLE IF NOT EXISTS character_inventory_expansion ("
          + "character_id INTEGER PRIMARY KEY, paid_expand_level INTEGER NOT NULL DEFAULT 0)");
      st.execute("CREATE TABLE IF NOT EXISTS InventoryExtendLevelInfo ("
          + "ExpandLevel INTEGER, SlotSize INTEGER, CashInventoryNumber INTEGER, src_file TEXT)");
      st.execute("INSERT INTO InventoryExtendLevelInfo VALUES (1, 32, 0, 'GeneralInfo_CN.xml')");
      st.execute("CREATE TABLE IF NOT EXISTS inventory_tab_map (code TEXT, tab_value INTEGER, scope TEXT)");
      st.execute("INSERT INTO inventory_tab_map VALUES ('CONSUME_TAB', 1, 'ROLE'), ('MATERIAL_TAB', 3, 'ROLE')");
      st.execute("CREATE TABLE IF NOT EXISTS ItemInfo (row_id INTEGER PRIMARY KEY, Id TEXT, InventoryTab TEXT,"
          + " MaxStackCount INTEGER, MaxPossessionLimit INTEGER, Grade TEXT, EquipInfo_MaxDurability REAL)");
      st.execute("CREATE TABLE IF NOT EXISTS p4_account_collection (account_id INTEGER NOT NULL, category TEXT NOT NULL, collection_id TEXT NOT NULL, PRIMARY KEY(account_id,category,collection_id))");
      st.execute("CREATE TABLE IF NOT EXISTS account_login_card (account_id INTEGER NOT NULL, card_id TEXT NOT NULL, count INTEGER NOT NULL DEFAULT 0, level INTEGER NOT NULL DEFAULT 0, win_count INTEGER NOT NULL DEFAULT 0, draw_count INTEGER NOT NULL DEFAULT 0, lose_count INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(account_id,card_id))");
      st.execute("CREATE TABLE IF NOT EXISTS account_login_redraw_card (account_id INTEGER NOT NULL, oid_card INTEGER NOT NULL, card_hash INTEGER NOT NULL, expiration_time TEXT, redraw_count INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(account_id,oid_card))");
      st.execute("INSERT INTO account(id,login,banned) VALUES (1,'alice',0),(2,'bob',0)");
      st.execute("INSERT INTO game_character(id,account_id,name,level,gold) VALUES (101,1,'HeroA',60,50000),(102,2,'HeroB',60,50000)");
      st.execute("INSERT INTO account_login_card(account_id,card_id,count,level) VALUES (1,'Card_Growth_Ep01_GoblinKuyan',3,2)");
      st.execute("INSERT INTO account_login_redraw_card(account_id,oid_card,card_hash,redraw_count) VALUES (1,9001,12345,0)");
    }
    Phase9Endgame.install(db);
  }

  private static void testWorldBoss(Database db, Path resRoot) throws Exception {
    Instant now = Instant.parse("2026-12-19T13:45:00Z");
    Packet emptyInfo = WorldBossQueries.infoPacket(db, 101L, now);
    check(Arrays.equals(emptyInfo.body(), Phase8EconomyCodec.worldBossInfoEmpty().body()),
        "empty info mismatch");
    WorldBossCatalog catalog = WorldBossCatalog.load(resRoot).orElse(null);
    if (catalog != null) {
      try (Connection conn = db.open();
          var ps =
              conn.prepareStatement(
                  "INSERT OR IGNORE INTO ItemInfo(row_id,Id,InventoryTab,MaxStackCount,MaxPossessionLimit,Grade,EquipInfo_MaxDurability)"
                      + " VALUES(?,?,'CONSUME_TAB',99,0,'HIGH',100.0)")) {
        long rowId = 8000L;
        for (WorldBossCatalog.Item item : catalog.items().values()) {
          ps.setLong(1, rowId++);
          ps.setString(2, item.id());
          ps.addBatch();
        }
        ps.executeBatch();
      }
    }
    check(catalog == null || catalog.scheduledWindow(now, java.time.ZoneOffset.ofHours(8)).isPresent(),
        "catalog window");
    WorldBossService.BossInstance inst = WorldBossService.spawnInstance(
        db, 0, 1, "WB_Stage", "WB_Npc", 1000L, now.minusSeconds(10), now.plusSeconds(290), now);
    WorldBossService.DamageResult d1 = WorldBossQueries.recordDamage(db,
        inst.instanceId(), 101L, "HeroA", 1L, 1, 400L, now);
    check(d1.applied() && d1.remainingHp() == 600L && !d1.killedNow(), "d1 hit");
    WorldBossService.DamageResult d2 = WorldBossQueries.recordDamage(db,
        inst.instanceId(), 102L, "HeroB", 2L, 2, 900L, now);
    check(d2.applied() && d2.appliedDamage() == 600L && d2.killedNow(), "d2 kill clamp");
    check(!WorldBossQueries.recordDamage(db, inst.instanceId(), 101L, "HeroA", 1L, 1,
        50L, now).applied(), "post-kill hit rejected");
    List<WorldBossService.DamageEntry> board = WorldBossQueries.leaderboard(db, inst.instanceId(), 10);
    check(board.size() == 2 && board.get(0).characterId() == 102L && board.get(0).totalDamage() == 600L,
        "leaderboard order");
    var top = WorldBossQueries.leaderboard(db, inst.instanceId(), 1);
    check(top.size() == 1 && top.getFirst().sharePercent() == 60.0
        && board.get(0).sharePercent() + board.get(1).sharePercent() == 100.0, "single-page damage shares");
    Packet liveInfo = WorldBossQueries.infoPacket(db, 102L, now);
    check(!Arrays.equals(liveInfo.body(), Phase8EconomyCodec.worldBossInfoEmpty().body()), "live info");
    Packet preClaim = WorldBossQueries.rewardPacket(db, 102L, now);
    check(preClaim.body()[16] == 1 && preClaim.body()[17] == 0, "pre-claim receivable");
    WorldBossService.RewardClaimResult c1 = WorldBossQueries.claimReward(db,
        inst.instanceId(), 102L, catalog, now);
    check(c1.claimed() && c1.finishBonusPoints() > 0, "first claim");
    check(WorldBossQueries.claimReward(db, inst.instanceId(), 102L, catalog, now).alreadyClaimed(),
        "idempotent claim");
    check(!WorldBossQueries.claimReward(db, inst.instanceId(), 999L, catalog, now).claimed(),
        "no-contribution rejected");
    Packet postClaim = WorldBossQueries.rewardPacket(db, 102L, now);
    check(postClaim.body()[16] == 0 && postClaim.body()[17] == 1, "post-claim received");
    WorldBossService.BossInstance exp = WorldBossService.spawnInstance(
        db, 1, 1, "WB_Exp", "WB_Npc2", 500L, now.minusSeconds(600), now.minusSeconds(10),
        now.minusSeconds(600));
    check(WorldBossService.expireOverdue(db, now) == 1 && exp.instanceId() > 0, "expire overdue");
  }

  private static void testAutoBattle(Database db) throws Exception {
    List<AutoBattleRooms.PlacedCard> deckA = List.of(
        new AutoBattleRooms.PlacedCard("Card_Growth_Ep03_DeadWalker", 6, 0, 7, "Melee"),
        new AutoBattleRooms.PlacedCard("Card_Growth_Ep01_GoblinKuyan", 1, 1, 3, "Range"));
    List<AutoBattleRooms.PlacedCard> deckB = List.of(
        new AutoBattleRooms.PlacedCard("Card_Rg08Ed_Dragon_A", 2, 0, 5, "Range"));
    AutoBattleRooms.BattleOutcome r1 = AutoBattleRooms.resolveDeterministic(1,
        "RgCd01_St01", 8, deckA, deckB, 101, 102, 1000, 1000);
    AutoBattleRooms.BattleOutcome r2 = AutoBattleRooms.resolveDeterministic(1,
        "RgCd01_St01", 8, deckA, deckB, 101, 102, 1000, 1000);
    check(r1.equals(r2) && r1.ownerRatingDelta() + r1.guestRatingDelta() == 0, "deterministic ELO");
    P12WaveStateDao dao = new P12WaveStateDao(db);
    var chA = new EmbeddedChannel();
    var chB = new EmbeddedChannel();
    try {
      Session sA = session(chA, "alice", 1L, 101);
      Session sB = session(chB, "bob", 2L, 102);
      Map<String, Object> rep = new HashMap<>();
      byte[] longTitle = new PacketWriter().bytes(wstr("T".repeat(33))).u32(0).u16(1).u16(0)
          .bytes(wstr("RgCd01_St01")).toByteArray();
      AutoBattleRooms.apply(dao, 101, sA, new Packet(0xCE20, longTitle), rep);
      check(!Integer.valueOf(0).equals(rep.get("Result")), "overlong room title rejected");
      rep.clear();
      byte[] createBody = new PacketWriter().bytes(wstr("Room1")).u32(0).u16(
          1).u16(0).bytes(wstr("RgCd01_St01")).toByteArray();
      AutoBattleRooms.apply(dao, 101, sA, new Packet(0xCE20, createBody), rep);
      int roomNo = ((Number) rep.get("RoomNumber")).intValue();
      rep.clear();
      AutoBattleRooms.apply(dao, 102, sB, new Packet(0xEB2A,
          new PacketWriter().u32(roomNo).u16(1).u16(0).toByteArray()), rep);
      playToPositioned(dao, sA, sB);
      var endRoute = P12BinaryWireCodec.route(0xDDCD);
      Map<String, Object> settleA = new HashMap<>();
      AutoBattleRooms.apply(dao, 101, sA, new Packet(0xDDCD, new byte[0]), settleA);
      check(Boolean.TRUE.equals(settleA.get(P12StockSaveBridge.STOCK_GOLD_SYNC_KEY)),
          "owner gold sync flag set");
      var wireA = P12BinaryWireCodec.decodeReply(endRoute,
          P12BinaryWireCodec.encodeReply(endRoute, settleA).body());
      Map<String, Object> settleB = new HashMap<>();
      AutoBattleRooms.apply(dao, 102, sB, new Packet(0xDDCD, new byte[0]), settleB);
      check(Boolean.TRUE.equals(settleB.get(P12StockSaveBridge.STOCK_GOLD_SYNC_KEY)),
          "guest gold sync flag set");
      var wireB = P12BinaryWireCodec.decodeReply(endRoute,
          P12BinaryWireCodec.encodeReply(endRoute, settleB).body());
      int roundA = ((Number) wireA.get("CurrentRound")).intValue();
      int roundB = ((Number) wireB.get("CurrentRound")).intValue();
      check(roundA > 0 && roundA == roundB, "0x29F0 CurrentRound synced");
      check(wireA.get("WonTeamType").equals(wireB.get("WonTeamType")), "0x29F0 WonTeamType synced");
      String winnerName = String.valueOf(wireA.get("WonTeamPlayerId"));
      check(("HeroA".equals(winnerName) || "HeroB".equals(winnerName))
          && winnerName.equals(wireB.get("WonTeamPlayerId")), "0x29F0 WonTeamPlayerId synced");
      check(Boolean.TRUE.equals(wireA.get("IsRoomOwner"))
          && Boolean.FALSE.equals(wireB.get("IsRoomOwner")), "0x29F0 IsRoomOwner per-actor");
      Map<String, Object> replay = new HashMap<>();
      AutoBattleRooms.apply(dao, 101, sA, new Packet(0xDDCD, new byte[0]), replay);
      check(Integer.valueOf(1).equals(replay.get("Result")), "3rd 0xDDCD rejected");
      try (Connection conn = db.open(); var rs = conn.createStatement(
          ).executeQuery("SELECT count(*) FROM p14_auto_battle_log")) {
        check(rs.next() && rs.getInt(1) == 1, "battle log persisted once");
      }
      verifyAutoBattleHardening(db, dao, sA, sB, roomNo);
    } finally {
      chA.finishAndReleaseAll();
      chB.finishAndReleaseAll();
    }
  }

  private static void playToPositioned(P12WaveStateDao dao, Session sA, Session sB) {
    int idA = sA.characterId();
    int idB = sB.characterId();
    AutoBattleRooms.apply(dao, idA, sA, new Packet(0xA3D6, new byte[] {1}), new HashMap<>());
    AutoBattleRooms.apply(dao, idB, sB, new Packet(0xA3D6, new byte[] {1}), new HashMap<>());
    AutoBattleRooms.apply(dao, idA, sA, new Packet(0xEB5B, new byte[0]), new HashMap<>());
    AutoBattleRooms.apply(dao, idA, sA, new Packet(0x034B,
        new PacketWriter().bytes(wstr("Card_Growth_Ep03_DeadWalker")).u8(1).toByteArray()), new HashMap<>());
    AutoBattleRooms.apply(dao, idB, sB, new Packet(0x034B,
        new PacketWriter().bytes(wstr("Card_Rg08Ed_Dragon_A")).u8(1).toByteArray()), new HashMap<>());
    AutoBattleRooms.apply(dao, idA, sA, new Packet(0x3208, new byte[0]), new HashMap<>());
    AutoBattleRooms.apply(dao, idB, sB, new Packet(0x3208, new byte[0]), new HashMap<>());
    AutoBattleRooms.apply(dao, idA, sA, new Packet(0x2EC2, new byte[0]), new HashMap<>());
    AutoBattleRooms.apply(dao, idB, sB, new Packet(0x2EC2, new byte[0]), new HashMap<>());
    AutoBattleRooms.apply(dao, idA, sA, new Packet(0xD72B, new byte[0]), new HashMap<>());
  }

  private static void verifyAutoBattleHardening(
      Database db, P12WaveStateDao dao, Session sA, Session sB, int roomNo) throws Exception {
    long goldBeforeCooldown = queryLong(db, "SELECT gold FROM game_character WHERE id=101");
    playToPositioned(dao, sA, sB);
    Map<String, Object> kickLocked = new HashMap<>();
    AutoBattleRooms.apply(dao, 101, sA, new Packet(0x6162, wstr("HeroB")), kickLocked);
    check(Integer.valueOf(1).equals(kickLocked.get("Result")), "kick rejected while locked");
    Map<String, Object> cdSettle = new HashMap<>();
    AutoBattleRooms.apply(dao, 101, sA, new Packet(0xDDCD, new byte[0]), cdSettle);
    check(!Boolean.TRUE.equals(cdSettle.get(P12StockSaveBridge.STOCK_GOLD_SYNC_KEY)),
        "cooldown match skips gold sync");
    AutoBattleRooms.apply(dao, 102, sB, new Packet(0xDDCD, new byte[0]), new HashMap<>());
    check(queryLong(db, "SELECT gold FROM game_character WHERE id=101") == goldBeforeCooldown,
        "cooldown match grants 0 gold");
    // Ready(false) blocked once rival locks; LeaveRoom forfeits ELO without granting gold.
    AutoBattleRooms.apply(dao, 101, sA, new Packet(0xA3D6, new byte[] {1}), new HashMap<>());
    AutoBattleRooms.apply(dao, 102, sB, new Packet(0xA3D6, new byte[] {1}), new HashMap<>());
    AutoBattleRooms.apply(dao, 101, sA, new Packet(0xEB5B, new byte[0]), new HashMap<>());
    AutoBattleRooms.apply(dao, 101, sA, new Packet(0x034B,
        new PacketWriter().bytes(wstr("Card_Growth_Ep03_DeadWalker")).u8(1).toByteArray()), new HashMap<>());
    AutoBattleRooms.apply(dao, 101, sA, new Packet(0x3208, new byte[0]), new HashMap<>());
    Map<String, Object> unreadyBlocked = new HashMap<>();
    AutoBattleRooms.apply(dao, 102, sB, new Packet(0xA3D6, new byte[] {0}), unreadyBlocked);
    check(Integer.valueOf(1).equals(unreadyBlocked.get("Result")), "unready rejected after rival lock");
    int ratingBeforeForfeit = AutoBattleRooms.loadRating(db.open(), 102);
    long goldBeforeForfeit = queryLong(db, "SELECT gold FROM game_character WHERE id=101");
    Map<String, Object> leaveForfeit = new HashMap<>();
    AutoBattleRooms.apply(dao, 102, sB, new Packet(0x8EFD, new byte[0]), leaveForfeit);
    check(!Integer.valueOf(1).equals(leaveForfeit.get("Result")), "locked leave accepted as forfeit");
    check(AutoBattleRooms.loadRating(db.open(), 102) < ratingBeforeForfeit, "forfeit lowered leaver ELO");
    check(queryLong(db, "SELECT gold FROM game_character WHERE id=101") == goldBeforeForfeit,
        "forfeit grants 0 gold");
    // Soft-deleted guest seat purged so a fresh guest can join.
    var chC = new EmbeddedChannel();
    try {
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute("INSERT INTO account(id,login,banned) VALUES (3,'carol',0)");
        st.execute("INSERT INTO game_character(id,account_id,name,level,gold) VALUES (103,3,'HeroC',60,50000)");
      }
      AutoBattleRooms.apply(dao, 102, sB, new Packet(0xEB2A,
          new PacketWriter().u32(roomNo).u16(1).u16(0).toByteArray()), new HashMap<>());
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute("UPDATE game_character SET delete_at='2026-01-01T00:00:00Z' WHERE id=102");
      }
      Session sC = session(chC, "carol", 3L, 103);
      Map<String, Object> joinAfterDelete = new HashMap<>();
      AutoBattleRooms.apply(dao, 103, sC, new Packet(0xEB2A,
          new PacketWriter().u32(roomNo).u16(1).u16(0).toByteArray()), joinAfterDelete);
      check("HeroA".equals(joinAfterDelete.get("OwnerPlayerId")), "new guest joined after soft-deleted guest");
      // Daily gold cap: after 10 gold-rewarded matches today (outside cooldown), next match grants 0 gold.
      long oldTs = System.currentTimeMillis() - 120_000L;
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute("UPDATE p14_auto_battle_log SET settled_at=" + oldTs);
        for (int i = 0; i < 9; i++) {
          st.execute("INSERT INTO p14_auto_battle_log(room_id,stage_id,owner_id,guest_id,"
              + "winner_id,loser_id,seed_hex,rounds,owner_power,guest_power,owner_rating_delta,"
              + "guest_rating_delta,winner_reward_gold,loser_reward_gold,settled_at) VALUES("
              + roomNo + ",'RgCd01_St01',101,103,101,103,'cap',1,100,90,0,0,160,50," + (oldTs - i * 1000L) + ")");
        }
      }
      long goldBeforeCap = queryLong(db, "SELECT gold FROM game_character WHERE id=101");
      playToPositioned(dao, sA, sC);
      AutoBattleRooms.apply(dao, 101, sA, new Packet(0xDDCD, new byte[0]), new HashMap<>());
      AutoBattleRooms.apply(dao, 103, sC, new Packet(0xDDCD, new byte[0]), new HashMap<>());
      check(queryLong(db, "SELECT gold FROM game_character WHERE id=101") == goldBeforeCap,
          "daily cap match grants 0 gold");
      // Legacy oversized room title does not break GetRoomList pagination.
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute("UPDATE p14_auto_room SET title='" + "X".repeat(40000) + "' WHERE id=" + roomNo);
      }
      Map<String, Object> listRep = new HashMap<>();
      AutoBattleRooms.apply(dao, 101, sA, new Packet(0x4921,
          new PacketWriter().u32(1).u32(10).u32(0).u8(1).toByteArray()), listRep);
      check(!Integer.valueOf(1).equals(listRep.get("Result")), "room list succeeded with oversized title");
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute("UPDATE p14_auto_room SET title='Room1' WHERE id=" + roomNo);
      }
    } finally {
      chC.finishAndReleaseAll();
    }
  }

  private static long queryLong(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); var rs = conn.createStatement().executeQuery(sql)) {
      check(rs.next(), "query missing row: " + sql);
      return rs.getLong(1);
    }
  }

  private static void testEndlessRift(Database db) throws Exception {
    EndlessRiftSessionService rift = new EndlessRiftSessionService();
    Packet enter = rift.handlePacket(db, 101L,
        new Packet(EndlessRiftSessionService.OP_RIFT_ENTER, new PacketWriter().u64(42L).toByteArray()));
    check(enter.opcode() == EndlessRiftSessionService.S2C_RIFT_ENTER && enter.body()[0] == 0, "rift enter");
    byte firstMask = enter.body()[21];
    int openDir = -1;
    int closedDir = -1;
    for (int d = 0; d < 4; d++) {
      if ((firstMask & (1 << d)) != 0 && openDir < 0) {
        openDir = d;
      }
      if ((firstMask & (1 << d)) == 0 && closedDir < 0) {
        closedDir = d;
      }
    }
    check(openDir >= 0, "open door exists");
    Packet moveOk = rift.handlePacket(db, 101L,
        new Packet(EndlessRiftSessionService.OP_RIFT_MOVE, new PacketWriter().u32(openDir).toByteArray()));
    check(moveOk.body()[0] == 0, "rift valid move");
    if (closedDir >= 0) {
      Packet moveBad = rift.handlePacket(db, 101L,
          new Packet(EndlessRiftSessionService.OP_RIFT_MOVE, new PacketWriter().u32(closedDir).toByteArray()));
      check(moveBad.body()[0] == 1, "rift closed move rejected");
    }
    Packet early = rift.handleClaimReward(db, 101L, 1);
    check(early.body()[0] == 1, "early reward rejected");
    Packet prog = rift.handlePacket(db, 101L,
        new Packet(EndlessRiftSessionService.OP_RIFT_PROGRESS, new PacketWriter().u32(1).u8(1).toByteArray()));
    check(prog.body()[0] == 0 && prog.body()[4] == 2, "rift advanced floor 2");
    verifyRiftPayout(db, rift);
    check(rift.handleQueryStatus(101L).body()[4] == 2, "status floor 2");
    check(rift.handleExit(db, 101L).body()[0] == 0, "rift exit");
  }

  private static long riftValue(Database db, String expression) throws Exception {
    try (var conn = db.open();
        var query = conn.createStatement();
        var rows = query.executeQuery(expression)) {
      check(rows.next(), "expected ordinary fixture row");
      return rows.getLong(1);
    }
  }

  private static void verifyRiftPayout(Database db, EndlessRiftSessionService rift) throws Exception {
    String gold = "SELECT gold FROM game_character WHERE id=101";
    String shards = "SELECT COALESCE(SUM(shard_reward),0) FROM rift_reward_claims WHERE character_id=101";
    long before = riftValue(db, gold);
    try (var conn = db.open(); var sql = conn.createStatement()) {
      sql.execute("CREATE TRIGGER rift_ignore_reward BEFORE INSERT ON rift_reward_claims"
          + " BEGIN SELECT RAISE(IGNORE); END");
      check(rift.handleClaimReward(db, 101, 1).body()[0] == 1,
          "an ignored receipt is not a previously paid floor");
      sql.execute("DROP TRIGGER rift_ignore_reward");
      sql.execute("CREATE TRIGGER rift_pause_wallet BEFORE UPDATE OF gold ON game_character"
          + " BEGIN SELECT RAISE(ABORT,'rift fixture wallet offline'); END");
      check(rift.handleClaimReward(db, 101, 1).body()[0] == 1, "wallet outage must not acknowledge rewards");
      sql.execute("DROP TRIGGER rift_pause_wallet");
    }
    check(riftValue(db, gold) == before && riftValue(db, shards) == 0,
        "failed wallet must not leave a shard or claim receipt");
    check(rift.handleClaimReward(db, 101, 1).body()[0] == 0, "ordinary retry pays floor 1");
    check(rift.handleClaimReward(db, 101, 1).body()[0] == 2, "ordinary duplicate floor 1");
    check(riftValue(db, gold) == before + 100 && riftValue(db, shards) == 3,
        "exactly one 100-gold deposit and three authored shard entitlements");
  }

  private static void testCollectionAndForce(Database db, Path resRoot) throws Exception {
    check(Phase9CollectionActivities.SUPPORTED_OPCODES.size() == 29, "CollectionSystem 29 ops");
    check(Phase9ForceActivities.SUPPORTED_OPCODES.size() == 5, "ForceSystem 5 ops");
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("INSERT INTO p9_book VALUES (1,'TestBookmark')");
      st.execute("INSERT INTO p4_account_collection(account_id,category,collection_id) VALUES (1,'PET','TestPetSet')");
      st.execute("INSERT INTO p9_force(owner,k,opt,saved,cube) VALUES (101,1001,2001,2001,0)");
      st.execute("INSERT INTO p9_force_stats(owner,k,name,applied,pending) VALUES (101,1001,'AttackPower',25,30)");
      st.execute("INSERT INTO p9_cubes(owner,slot,locked,grade) VALUES (101,0,0,2)");
      st.execute("INSERT INTO p9_cube_roll(owner,slot,name,value) VALUES (101,0,'CritRate',3.5)");
      st.execute("INSERT INTO p9_tolerance(owner,k,lvl) VALUES (101,0,4)");
      st.execute("INSERT INTO p9_goods(owner,item,n) VALUES (101,'P9_Essence',20)");
    }
    var col = Phase9CollectionActivities.querySummary(db, 1L, 101L, resRoot.toString());
    check(col.bookmarks().contains("TestBookmark") && col.collectedIds().contains("TestPetSet"),
        "collection rows");
    check(col.cardTypes() == 1 && col.totalCards() == 3, "card totals aggregated");
    var force = Phase9ForceActivities.querySnapshot(db, 101L, null);
    check(force.forces().size() == 1 && force.cubes().size() == 1, "force rows");
    check(Double.valueOf(25.0).equals(force.aggregatedStats().get("AttackPower")), "force stat agg");
    check(Double.valueOf(4.0).equals(force.aggregatedStats().get("Resist_Fire")), "tolerance agg");
    Phase9Endgame endgame = new Phase9Endgame(db, 101L, resRoot.toString(), Clock.systemUTC());
    check(endgame.enhance(0) == 5, "force enhance persisted");
    check(Phase9ForceActivities.querySnapshot(db, 101L).toleranceLevels().get(0) == 5,
        "enhanced tol readback");
  }

  private static void testContractLuckyAndUi2(Database db) throws Exception {
    check(ContractAndLuckyService.SUPPORTED_OPCODES.size() == 16,
        "Contract/Lucky/Deadly/Servant 16 ops");
    check(!ContractAndLuckyService.supports(P12ProgressionMiscService.OP_SPECIAL_ATTACK_ACTIVATE)
        && !ContractAndLuckyService.supports(P12ProgressionMiscService.OP_SPECIAL_ATTACK_START)
        && !ContractAndLuckyService.supports(P12ProgressionMiscService.OP_SPECIAL_ATTACK_INACTIVATE),
        "ContractAndLuckyService no longer supports special attack ops");
    long now = 1_700_000_000L;
    check(ContractAndLuckyService.createContract(db, 101L, "VIP_30D", "VIP", now + 86400, now),
        "contract create");
    check("ACTIVE".equals(ContractAndLuckyService.listContracts(db, 101L, now).getFirst().status()),
        "contract active");
    check(!ContractAndLuckyService.handleContractOp(db, 101L,
        ContractAndLuckyService.OP_CONTRACT_EXPIRED, "VIP_30D", now).accepted(),
        "premature contract expire rejected");
    check(ContractAndLuckyService.handleContractOp(db, 101L,
        ContractAndLuckyService.OP_CONTRACT_EXPIRED, "VIP_30D", now + 86400).accepted(),
        "contract expire");
    check("EXPIRED".equals(ContractAndLuckyService.listContracts(db, 101L, now + 86400).getFirst().status()),
        "contract expired");
    check(ContractAndLuckyService.luckyLeaderboard(db, false, 10).isEmpty(), "empty lucky rank");
    org.jfzr.feature.P12EventConfigStore.configureWindow(
        new P12WaveStateDao(db), ContractAndLuckyService.EVENT_KEY_LUCKY_NUMBERS,
        true, (now - 3600L) * 1000L, (now + 86400L) * 1000L);
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE IF NOT EXISTS character_inventory_expansion("
          + "character_id INTEGER PRIMARY KEY, paid_expand_level INTEGER NOT NULL DEFAULT 0)");
      st.execute("CREATE TABLE IF NOT EXISTS InventoryExtendLevelInfo("
          + "ExpandLevel INTEGER, SlotSize INTEGER, CashInventoryNumber INTEGER, src_file TEXT)");
      st.execute("INSERT OR IGNORE INTO InventoryExtendLevelInfo VALUES(1, 32, 0, 'GeneralInfo_CN.xml')");
      st.execute("CREATE TABLE IF NOT EXISTS inventory_tab_map(code TEXT, tab_value INTEGER, scope TEXT)");
      st.execute("INSERT OR IGNORE INTO inventory_tab_map VALUES('CONSUME_TAB', 1, 'ROLE')");
      st.execute("CREATE TABLE IF NOT EXISTS ItemInfo("
          + "row_id INTEGER PRIMARY KEY, Id TEXT, InventoryTab TEXT,"
          + " MaxStackCount INTEGER, MaxPossessionLimit INTEGER, Grade TEXT, EquipInfo_MaxDurability REAL)");
      st.execute("INSERT OR REPLACE INTO ItemInfo VALUES"
          + "(801,'" + ContractAndLuckyService.DEFAULT_DRAW_TOKEN_ID + "','CONSUME_TAB',99,0,'HIGH',0),"
          + "(802,'" + ContractAndLuckyService.DEFAULT_LANTERN_TOKEN_ID + "','CONSUME_TAB',99,0,'HIGH',0),"
          + "(803,'" + ContractAndLuckyService.DEFAULT_FIX_AFFIX_TOKEN_ID + "','CONSUME_TAB',99,0,'HIGH',0),"
          + "(804,'" + ContractAndLuckyService.DEFAULT_REROLL_AFFIX_TOKEN_ID + "','CONSUME_TAB',99,0,'HIGH',0)");
      st.execute("CREATE TABLE IF NOT EXISTS character_inventory("
          + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL,"
          + " slot_key INTEGER NOT NULL DEFAULT 0, slot_index INTEGER NOT NULL,"
          + " item_serial INTEGER NOT NULL DEFAULT 0, item_serial_hi INTEGER NOT NULL DEFAULT 0,"
          + " item_id TEXT NOT NULL, item_row_id INTEGER NOT NULL DEFAULT 0, grade TEXT DEFAULT 'HIGH',"
          + " durability REAL NOT NULL DEFAULT 0, stack_count INTEGER NOT NULL DEFAULT 1,"
          + " equipped INTEGER NOT NULL DEFAULT 0, tab INTEGER NOT NULL DEFAULT 1,"
          + " option_choice TEXT, expire_time TEXT NOT NULL DEFAULT '')");
      st.execute("INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,item_id,item_row_id,stack_count,tab) VALUES"
          + "(101,1001,0,1001,'" + ContractAndLuckyService.DEFAULT_DRAW_TOKEN_ID + "',801,5,1),"
          + "(102,1002,0,1002,'" + ContractAndLuckyService.DEFAULT_LANTERN_TOKEN_ID + "',802,5,1),"
          + "(101,1003,1,1003,'" + ContractAndLuckyService.DEFAULT_FIX_AFFIX_TOKEN_ID + "',803,5,1),"
          + "(101,1004,2,1004,'" + ContractAndLuckyService.DEFAULT_REROLL_AFFIX_TOKEN_ID + "',804,5,1)");
    }
    check(ContractAndLuckyService.handleLuckyOp(db, 101L,
        ContractAndLuckyService.OP_LUCKY_CHANGE_NUMBER, 23, now).accepted(), "lucky change num");
    check(ContractAndLuckyService.handleLuckyOp(db, 101L,
        ContractAndLuckyService.OP_LUCKY_DRAW, 0, now).accepted(), "lucky draw A");
    check(ContractAndLuckyService.handleLuckyOp(db, 102L,
        ContractAndLuckyService.OP_LUCKY_DRAW_LANTERN, 0, now).accepted(), "lucky lantern B");
    check(ContractAndLuckyService.handleLuckyOp(db, 101L,
        ContractAndLuckyService.OP_LUCKY_FIX_AFFIX, 5, now).accepted(), "lucky fix");
    check(ContractAndLuckyService.handleLuckyOp(db, 101L,
        ContractAndLuckyService.OP_LUCKY_REROLL_AFFIX, 9, now).accepted(), "lucky reroll");
    check(ContractAndLuckyService.luckyLeaderboard(db, false, 10).size() == 1, "lucky rank A");
    check(ContractAndLuckyService.luckyLeaderboard(db, true, 10).size() == 1, "lantern rank B");
    var deadly = ContractAndLuckyService.handleDeadlyOp(db, 101L,
        ContractAndLuckyService.OP_DEADLY_FULL_GAUGE, 9999, 100, now);
    check(Integer.valueOf(100).equals(deadly.fields().get("GaugePoint")), "deadly gauge clamped");
    check(!ContractAndLuckyService.handleServantOp(db, 101L,
        ContractAndLuckyService.OP_SERVANT_RIDE_VEHICLE, 0, true, now).accepted(), "zero vehicle rejected");
    check(ContractAndLuckyService.handleServantOp(db, 101L,
        ContractAndLuckyService.OP_SERVANT_RIDE_VEHICLE, 777, true, now).accepted(), "vehicle mounted");
    var sp = runAuthoritativeSpecialAttackCycle(db, "alice", 1L, 101, 7101, 55);
    check(sp.triggerCount() == 1 && sp.targetSerial() == 0, "special attack persisted via Wave 4");
    var cardPanel = ContractAndLuckyService.queryCardPanels(db, 1L);
    check(cardPanel.totalTypes() == 1 && cardPanel.totalCards() == 3 && cardPanel.pendingRedraws() == 1,
        "card UI2 state");
    check(ContractAndLuckyService.submitUserReport(db, 101L, "BotX", 1, "spam", now).accepted(),
        "report submit");
    check(!ContractAndLuckyService.submitUserReport(db, 101L, "BotX", 1, "spam", now).accepted(),
        "report dup rejected");
    check(ContractAndLuckyService.listReports(db, 101L).size() == 1, "report list");
    check(ContractAndLuckyService.submitCashItemInput(db, 101L, "Pkg_A", "CODE-001", 1, now).accepted(),
        "cash input ok");
    check(!ContractAndLuckyService.submitCashItemInput(db, 101L, "Pkg_A", "CODE-001", 1,
        now).accepted(), "cash input dup rejected");
    check(ContractAndLuckyService.listCashItemInputs(db, 101L).size() == 1, "cash input list");
  }

  private static void ordinaryReceipts(Database db) throws Exception {
    long now = 1_700_000_100L;
    var snap = runAuthoritativeSpecialAttackCycle(db, "bob", 2L, 102, 7102, 781);
    boolean targets = snap.targetSerial() == 0 && snap.state() == SpecialAttackStateService.State.IDLE;
    boolean counts = snap.triggerCount() == 1;
    boolean text = reportText(db, 1, "中".repeat(511) + "🌱尾", "中".repeat(511), now)
        && reportText(db, 2, "中".repeat(510) + "🌱尾", "中".repeat(510) + "🌱", now);
    boolean board = tiedRanks(db, now);
    System.out.println("ORDINARY_RECEIPTS persistedTarget=" + targets + " persistedCount=" + counts
        + " wholeUnicode=" + text + " rankedTies=" + board);
    check(targets && counts && text && board, "ordinary target, report and tie receipt coherence");
  }

  private static SpecialAttackStateService.SessionSnapshot runAuthoritativeSpecialAttackCycle(
      Database db, String login, long accountId, int charId, int playerSerial, int monsterSerial) {
    P12WaveStateDao dao = new P12WaveStateDao(db);
    SpecialAttackStateService.setAwakened(dao, charId, true);
    SpecialAttackStateService.chargeGauge(dao, charId, 200, System.currentTimeMillis());
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session player = boundCombatSession(channel, login, accountId, charId, playerSerial, monsterSerial);
      byte[] targetBody = new PacketWriter().u32(monsterSerial).toByteArray();

      List<Packet> actReplies = new ArrayList<>();
      check(P12WaveRouter.dispatch(db, player,
          nativeEnvelope(P12ProgressionMiscService.OP_SPECIAL_ATTACK_ACTIVATE, targetBody),
          actReplies::add), "special attack activate routed");
      check(actReplies.size() == 1, "0x6AB1 emits 0xDF38");
      var actDecoded = P12BinaryWireCodec.decodeReply(
          P12BinaryWireCodec.route(P12ProgressionMiscService.OP_SPECIAL_ATTACK_ACTIVATE),
          actReplies.get(0).body());
      check(((Number) actDecoded.get("Serial")).intValue() == playerSerial
          && ((Number) actDecoded.get("TargetSerial")).intValue() == monsterSerial,
          "0xDF38 authoritative Serial and TargetSerial");

      List<Packet> startReplies = new ArrayList<>();
      check(P12WaveRouter.dispatch(db, player,
          nativeEnvelope(P12ProgressionMiscService.OP_SPECIAL_ATTACK_START, targetBody),
          startReplies::add), "special attack start routed");
      check(startReplies.isEmpty(), "0x1B23 emits no reply");
      var afterStart = SpecialAttackStateService.loadSnapshot(dao, charId);
      check(afterStart.targetSerial() == monsterSerial && afterStart.triggerCount() == 1,
          "0x1B23 persisted target and trigger_count");

      List<Packet> inactReplies = new ArrayList<>();
      check(P12WaveRouter.dispatch(db, player,
          nativeEnvelope(P12ProgressionMiscService.OP_SPECIAL_ATTACK_INACTIVATE, targetBody),
          inactReplies::add), "special attack inactivate routed");
      check(inactReplies.size() == 1, "0x421F emits 0xACEE");
      var inactDecoded = P12BinaryWireCodec.decodeReply(
          P12BinaryWireCodec.route(P12ProgressionMiscService.OP_SPECIAL_ATTACK_INACTIVATE),
          inactReplies.get(0).body());
      check(((Number) inactDecoded.get("Serial")).intValue() == playerSerial
          && ((Number) inactDecoded.get("TargetSerial")).intValue() == monsterSerial,
          "0xACEE authoritative Serial and TargetSerial");
      return SpecialAttackStateService.loadSnapshot(dao, charId);
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static Session boundCombatSession(
      EmbeddedChannel channel, String login, long accountId, int charId,
      int playerSerial, int monsterSerial) {
    Session player = session(channel, login, accountId, charId);
    player.playerSerial(playerSerial);
    byte[] identity = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
        .putInt(0).putInt(playerSerial).array();
    player.stageRoom().combat().noteFrame(player, 0, 0x1DD9, identity);
    var npc = new WaveSpawner.WaveNpc(
        "GoblinFrontier_Soldier", 1, 0, 0, 0, 1, 1, "", 1, 1, 1, 10_000L);
    byte[] spawn = WaveSpawner.buildCreateNpc(npc, monsterSerial, playerSerial);
    player.stageRoom().combat().noteFrame(player, 1, 0x6D54, spawn);
    return player;
  }

  private static Packet nativeEnvelope(int opcode, byte[] payload) {
    byte[] body = Arrays.copyOf(payload, payload.length + 3);
    byte[] frame = FrameCodec.packetBuffer(FrameCodec.HASH_NETSTREAM, opcode, body);
    int checksum = 0;
    for (int offset = 0; offset < frame.length - 2; offset++) {
      checksum ^= Byte.toUnsignedInt(frame[offset]) << 8;
      for (int bit = 0; bit < Byte.SIZE; bit++) {
        int poly = (checksum & 0x8000) == 0 ? 0 : 0x8005;
        checksum = ((checksum << 1) ^ poly) & 0xFFFF;
      }
    }
    body[payload.length + 1] = (byte) (checksum >>> 8);
    body[payload.length + 2] = (byte) checksum;
    return new Packet(opcode, body);
  }

  private static boolean reportText(Database db, int category, String input, String expected, long now)
      throws Exception {
    check(ContractAndLuckyService.submitUserReport(db, 102L, "LocalFixture", category, input, now).accepted(),
        "first report");
    try (var conn = db.open(); var query = conn.prepareStatement(
        "SELECT reason FROM e2_user_reports WHERE reporter_id=102 AND category=?")) {
      query.setInt(1, category);
      try (var values = query.executeQuery()) {
        return values.next() && expected.equals(values.getString(1)) && !values.next();
      }
    }
  }

  private static boolean tiedRanks(Database db, long now) throws Exception {
    try (var conn = db.open(); var command = conn.createStatement()) {
      String playerSql = "INSERT INTO game_character(id,account_id,name) VALUES(?,2,?)";
      String ranksSql = "INSERT INTO e2_lucky_state"
          + "(character_id,score,draw_count,lantern_score,lantern_draws,updated_at) VALUES(?,999,1,999,1,?)";
      try (var player = conn.prepareStatement(playerSql); var rank = conn.prepareStatement(ranksSql)) {
        for (int actor : List.of(203, 202, 201)) {
          player.setInt(1, actor);
          player.setString(2, "Tied" + actor);
          player.executeUpdate();
          rank.setInt(1, actor);
          rank.setLong(2, now);
          rank.executeUpdate();
        }
      }
      command.execute("CREATE INDEX normal_rank_cover ON e2_lucky_state(score DESC,updated_at,character_id DESC)");
      command.execute("CREATE INDEX lantern_rank_cover ON e2_lucky_state"
          + "(lantern_score DESC,updated_at,character_id DESC)");
    }
    for (boolean lantern : new boolean[] {false, true}) {
      var rows = ContractAndLuckyService.luckyLeaderboard(db, lantern, 3);
      if (!rows.stream().map(ContractAndLuckyService.LuckyRankRow::characterId).toList()
          .equals(List.of(201L, 202L, 203L))) {
        return false;
      }
    }
    return true;
  }

  private static void verifyNumberBoardCharges(Database db) throws Exception {
    try (var conn = db.open(); var sql = conn.createStatement()) {
      sql.execute("CREATE TABLE IF NOT EXISTS p12_lucky_config(round_id INTEGER PRIMARY KEY,"
          + " min_number INTEGER, max_number INTEGER, draw_cost_gold INTEGER, active INTEGER)");
      sql.execute("INSERT INTO p12_lucky_config VALUES(851,1,10,100,1)");
    }
    var channel = new EmbeddedChannel();
    try {
      var player = session(channel, "alice", 1, 101);
      var dao = new P12WaveStateDao(db);
      String wallet = "SELECT gold FROM game_character WHERE id=101";
      long before = riftValue(db, wallet);
      int[] actions = {P12EconomyService.OP_LUCKY_DRAW, P12EconomyService.OP_LUCKY_FIX_AFFIX,
          P12EconomyService.OP_LUCKY_REROLL_AFFIX, P12EconomyService.OP_LUCKY_DRAW_LANTERN};
      int[] paid = {100, 100, 200, 300};
      for (int index = 0; index < actions.length; index++) {
        var response = new HashMap<String, Object>();
        byte[] body = wrapLuckyEnvelope(actions[index], new byte[0], index + 1);
        P12EconomyService.handleWave2(dao, 101, player, "LuckyNumbersSystem",
            new Packet(actions[index], body), response);
        check(!Integer.valueOf(1).equals(response.get("Result")), "normal number board action");
        check(riftValue(db, wallet) == before - paid[index], "draw/fix/reroll wallet agrees");
      }
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static byte[] wrapLuckyEnvelope(int opcode, byte[] payload, int sequence) {
    byte[] body = java.util.Arrays.copyOf(payload, payload.length + 3);
    body[payload.length] = (byte) sequence;
    byte[] frame = org.jfzr.protocol.FrameCodec.packetBuffer(
        org.jfzr.protocol.FrameCodec.HASH_NETSTREAM, opcode, body);
    int checksum = 0;
    for (int offset = 0; offset < frame.length - 2; offset++) {
      checksum ^= Byte.toUnsignedInt(frame[offset]) << 8;
      for (int bit = 0; bit < Byte.SIZE; bit++) {
        int poly = (checksum & 0x8000) == 0 ? 0 : 0x8005;
        checksum = ((checksum << 1) ^ poly) & 0xFFFF;
      }
    }
    body[payload.length + 1] = (byte) (checksum >>> 8);
    body[payload.length + 2] = (byte) checksum;
    return body;
  }

  private static Session session(EmbeddedChannel ch, String login, long acctId, int charId) {
    var session = new Session("e2-" + login, ch, Stage.GAME);
    session.account(login);
    session.accountId(acctId);
    session.characterId(charId);
    return session;
  }

  private static byte[] wstr(String text) {
    return org.jfzr.protocol.RoleListBuilder.wstr(text);
  }
}
