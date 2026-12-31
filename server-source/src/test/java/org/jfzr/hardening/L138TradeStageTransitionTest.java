// 【模块职责】无头自包含回归测试：验证切图/回城/跨图/换区自动取消活跃交易并退还托管资产，以及 FeatureCommandRouter 四态拦截。
// 【上游入口与下游输出】基于 EmbeddedChannel 与临时 SQLite 库，覆盖 GameHandler、StageLifecycleRouter、CrossStageTransfer、StageSectorRouter 与 FeatureCommandRouter。
// 【线程模型与不变量】所有状态隔离于临时目录与内存 Channel，结束后自动还原全局社交钩子并清理临时文件。
// 【安全修改指南】修改交易切图钩子或交易守卫操作码时，同步更新对应场景断言并保持退出码为 0。
package org.jfzr.hardening;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.StageInfoDao;
import org.jfzr.economy.TradeModels;
import org.jfzr.economy.TradeTransactionService;
import org.jfzr.feature.P12SocialService;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.game.GameContext;
import org.jfzr.game.StageSegmentSynthesizer;
import org.jfzr.handler.GameHandler;
import org.jfzr.protocol.ItemHash;
import org.jfzr.protocol.NpcClassifier;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;
import org.jfzr.util.SlotKey;

public final class L138TradeStageTransitionTest {
  private static final int OP_STAGE_ENTER = 0x67EE;
  private static final int OP_STAGE_ENTER_MID = 0xD20F;
  private static final int OP_RETURN_VILLAGE = 0x943F;
  private static final int[] TRADE_ADVANCE_OPCODES = {
    P12SocialService.OP_TRADE_BEGIN,
    P12SocialService.OP_TRADE_ANSWER,
    P12SocialService.OP_TRADE_PUT_ITEM,
    P12SocialService.OP_TRADE_PUT_GOLD,
    P12SocialService.OP_TRADE_FIRST_CONFIRM,
    P12SocialService.OP_TRADE_SECOND_CONFIRM
  };

  private static int checks;

  private L138TradeStageTransitionTest() {}

  public static void main(String[] args) throws Exception {
    System.setProperty("jfzr.replay.legacyFallback", "false");
    System.setProperty("jfzr.extraSwitchFrames", "false");
    Path dir = Files.createTempDirectory("l138-trade-stage-");
    var config = buildConfig(dir.resolve("test.db"), dir.toString());
    var db = new Database(config.databasePath(), SoloBalance.VANILLA);
    EmbeddedChannel channel = new EmbeddedChannel();
    GameContext ctx = null;
    P12SocialService.SocialPacketPusher prevPusher = P12SocialService.socialPacketPusher();
    P12SocialService.SocialPresenceLookup prevPresence = P12SocialService.socialPresenceLookup();
    AtomicInteger friendPushCount = new AtomicInteger();
    try {
      seedTempResources(dir);
      seedTempDb(db);
      installFriendPushSpy(friendPushCount);
      ctx = constructContext(config, db);
      GameHandler handler = new GameHandler(ctx);

      testDungeonEntryCancelsActiveTrade(handler, ctx, channel, db, friendPushCount);
      testReturnVillageCancelsActiveTrade(handler, ctx, channel, db, friendPushCount);
      testCrossStageTransferCancelsActiveTrade(handler, ctx, channel, db, friendPushCount);
      testFirstStageEnterCancelsActiveTrade(handler, ctx, channel, db, friendPushCount);
      testSectorTransitionCancelsActiveTrade(handler, ctx, channel, db, friendPushCount);
      testFeatureCommandRouterTradeGuards(handler, ctx, channel);

      System.out.println("PASS L138TradeStageTransitionTest checks=" + checks);
    } finally {
      P12SocialService.setSocialPacketPusher(prevPusher);
      P12SocialService.setSocialPresenceLookup(prevPresence);
      P12WaveRouter.shutdownBatchEngine(db);
      channel.finishAndReleaseAll();
      if (ctx != null) {
        ctx.close();
      } else {
        db.close();
      }
      NpcClassifier.bindDatabase(null);
      deleteTempDir(dir);
    }
  }

  private static void testDungeonEntryCancelsActiveTrade(
      GameHandler handler,
      GameContext ctx,
      EmbeddedChannel channel,
      Database db,
      AtomicInteger friendPushCount)
      throws Exception {
    TradeModels.TradeSession trade = createEscrowedTrade(db, 1001L, 1002L, 300L, 150L);
    Session session = newSelectedSession(ctx, channel, 1L);
    session.currentStage("VillageUnlocked");
    session.combatSector("Sector01");
    session.villageEntry(true);
    int pushesBefore = friendPushCount.get();

    Packet enterDungeon = new Packet(OP_STAGE_ENTER_MID, buildStartStageBody("StageA", 1, true));
    handler.onPacket(session, enterDungeon);
    drainOpcodes(channel);

    check("StageA".equals(session.currentStage()) && !session.villageEntry(), "进本应成功切换至 StageA");
    verifyTradeRolledBackAndRefunded(db, trade.tradeId(), 1001L, 1002L, 1000L, 1000L, "进本");
    check(friendPushCount.get() == pushesBefore, "进本取消交易不得误发好友离线推送");
  }

  private static void testReturnVillageCancelsActiveTrade(
      GameHandler handler,
      GameContext ctx,
      EmbeddedChannel channel,
      Database db,
      AtomicInteger friendPushCount)
      throws Exception {
    TradeModels.TradeSession trade = createEscrowedTrade(db, 2001L, 2002L, 250L, 100L);
    Session session = newSelectedSession(ctx, channel, 1L);
    session.currentStage("StageA");
    session.combatSector("Sector01");
    session.villageEntry(false);
    session.dungeonRunId("run-return-village-trade");
    int pushesBefore = friendPushCount.get();

    handler.onPacket(session, new Packet(OP_RETURN_VILLAGE, new byte[0]));
    drainOpcodes(channel);

    check(session.villageEntry() && session.dungeonRunId() == null, "回城应成功返回城镇");
    verifyTradeRolledBackAndRefunded(db, trade.tradeId(), 2001L, 2002L, 1000L, 1000L, "回城");
    check(friendPushCount.get() == pushesBefore, "回城取消交易不得误发好友离线推送");
  }

  private static void testCrossStageTransferCancelsActiveTrade(
      GameHandler handler,
      GameContext ctx,
      EmbeddedChannel channel,
      Database db,
      AtomicInteger friendPushCount)
      throws Exception {
    TradeModels.TradeSession trade = createEscrowedTrade(db, 3001L, 3002L, 400L, 200L);
    Session session = newSelectedSession(ctx, channel, 1L);
    session.currentStage("VillageUnlocked");
    session.combatSector("Sector01");
    session.villageEntry(true);
    int pushesBefore = friendPushCount.get();

    var dest = new StageInfoDao.Destination("StageB", "Sector01", "WarpGate01");
    invokeCrossStageTransfer(handler, session, "VillageUnlocked", "Sector01", "WarpGate01", dest);
    drainOpcodes(channel);

    check("StageB".equals(session.currentStage()) && !session.villageEntry(), "跨图传送应成功切换至 StageB");
    verifyTradeRolledBackAndRefunded(db, trade.tradeId(), 3001L, 3002L, 1000L, 1000L, "跨图传送");
    check(friendPushCount.get() == pushesBefore, "跨图传送取消交易不得误发好友离线推送");
  }

  private static void testFirstStageEnterCancelsActiveTrade(
      GameHandler handler,
      GameContext ctx,
      EmbeddedChannel channel,
      Database db,
      AtomicInteger friendPushCount)
      throws Exception {
    TradeModels.TradeSession trade = createEscrowedTrade(db, 4001L, 4002L, 120L, 80L);
    Session session = newSelectedSession(ctx, channel, 1L);
    session.currentStage(null);
    session.villageEntry(false);
    int pushesBefore = friendPushCount.get();

    handler.onPacket(session, new Packet(OP_STAGE_ENTER, new byte[0]));
    drainOpcodes(channel);

    check(session.currentStage() != null && !session.currentStage().isBlank(), "首次进图应建立当前场景");
    verifyTradeRolledBackAndRefunded(db, trade.tradeId(), 4001L, 4002L, 1000L, 1000L, "首次进图");
    check(friendPushCount.get() == pushesBefore, "首次进图取消交易不得误发好友离线推送");
  }

  private static void testSectorTransitionCancelsActiveTrade(
      GameHandler handler,
      GameContext ctx,
      EmbeddedChannel channel,
      Database db,
      AtomicInteger friendPushCount)
      throws Exception {
    TradeModels.TradeSession trade = createEscrowedTrade(db, 5001L, 5002L, 180L, 90L);
    Session session = newSelectedSession(ctx, channel, 1L);
    session.currentStage("StageA");
    session.combatSector("Sector01");
    session.villageEntry(false);
    int pushesBefore = friendPushCount.get();

    var dest = new StageInfoDao.Destination("StageA", "Sector02", "WarpGate02");
    var plan = new StageSegmentSynthesizer.TransferPlan(0, 0, 0, 0, 0, false);
    invokeEnterLinkedSector(handler, session, "StageA", "Sector01", "WarpGate01", dest, plan);
    drainOpcodes(channel);

    check("Sector02".equals(session.combatSector()), "换区应成功切换至 Sector02");
    verifyTradeRolledBackAndRefunded(db, trade.tradeId(), 5001L, 5002L, 1000L, 1000L, "换区");
    check(friendPushCount.get() == pushesBefore, "换区取消交易不得误发好友离线推送");
  }

  private static void testFeatureCommandRouterTradeGuards(
      GameHandler handler, GameContext ctx, EmbeddedChannel channel) throws Exception {
    Session session = newSelectedSession(ctx, channel, 1L);
    session.currentStage("StageA");
    session.villageEntry(false);
    session.combatPlayerHp(100.0);
    assertTradeAdvanceBlocked(handler, session, channel, "副本非城镇态");
    assertTradeCancelAllowed(handler, session, channel, "副本非城镇态");

    session.currentStage("VillageUnlocked");
    session.villageEntry(true);
    session.combatPlayerHp(0.0);
    assertTradeAdvanceBlocked(handler, session, channel, "0 HP 死亡态");
    assertTradeCancelAllowed(handler, session, channel, "0 HP 死亡态");

    session.combatPlayerHp(100.0);
    check(session.gate().open("test-loading-gate"), "前置：打开 LoadingGate");
    try {
      assertTradeAdvanceBlocked(handler, session, channel, "LoadingGate 开启态");
      assertTradeCancelAllowed(handler, session, channel, "LoadingGate 开启态");
    } finally {
      session.gate().discard("test-cleanup");
    }

    Set<Session> entryInProgress = entryInProgressSet();
    entryInProgress.add(session);
    try {
      assertTradeAdvanceBlocked(handler, session, channel, "ENTRY_IN_PROGRESS 态");
      assertTradeCancelAllowed(handler, session, channel, "ENTRY_IN_PROGRESS 态");
    } finally {
      entryInProgress.remove(session);
    }

    session.currentStage("VillageUnlocked");
    session.villageEntry(true);
    session.combatPlayerHp(-1.0);
    drainOpcodes(channel);
    invokeBinaryRequest(handler, session, new Packet(P12SocialService.OP_TRADE_BEGIN, new byte[0]));
    List<Integer> allowedOps = drainOpcodes(channel);
    check(!allowedOps.isEmpty(), "城镇存活非加载态应正常放行 0xFDC8: " + allowedOps);
  }

  private static void assertTradeAdvanceBlocked(
      GameHandler handler, Session session, EmbeddedChannel channel, String label)
      throws Exception {
    for (int opcode : TRADE_ADVANCE_OPCODES) {
      drainOpcodes(channel);
      invokeBinaryRequest(handler, session, new Packet(opcode, new byte[0]));
      List<Integer> ops = drainOpcodes(channel);
      check(
          ops.isEmpty(),
          label + " 应拦截交易推进包 0x" + Integer.toHexString(opcode).toUpperCase() + ", actual=" + ops);
    }
  }

  private static void assertTradeCancelAllowed(
      GameHandler handler, Session session, EmbeddedChannel channel, String label)
      throws Exception {
    drainOpcodes(channel);
    invokeBinaryRequest(
        handler, session, new Packet(P12SocialService.OP_TRADE_CANCEL, new byte[0]));
    List<Integer> ops = drainOpcodes(channel);
    check(!ops.isEmpty(), label + " 应放行主动取消包 0x91E0: " + ops);
  }

  private static TradeModels.TradeSession createEscrowedTrade(
      Database db, long itemUidA, long itemUidB, long goldA, long goldB) throws Exception {
    resetCharacterWalletsAndInventory(db, itemUidA, itemUidB);
    TradeTransactionService service = P12SocialService.tradeService(db);
    TradeModels.TradeSession trade = service.beginOpenTrade(1L, 2L, "PartnerHero");
    service.putItem(1L, trade.tradeId(), 0, 0, 1, itemUidA);
    service.putItem(2L, trade.tradeId(), 0, 0, 1, itemUidB);
    service.putCurrency(1L, trade.tradeId(), "GOLD", goldA);
    service.putCurrency(2L, trade.tradeId(), "GOLD", goldB);
    check(queryGold(db, 1L) == 1000L - goldA, "托管后发起方金币应扣减");
    check(queryGold(db, 2L) == 1000L - goldB, "托管后对手方金币应扣减");
    check(inventoryItemCount(db, 1L, itemUidA) == 0, "托管后发起方物品应移出背包");
    check(inventoryItemCount(db, 2L, itemUidB) == 0, "托管后对手方物品应移出背包");
    return trade;
  }

  private static void verifyTradeRolledBackAndRefunded(
      Database db,
      String tradeId,
      long itemUidA,
      long itemUidB,
      long expectedGoldA,
      long expectedGoldB,
      String sceneLabel)
      throws Exception {
    TradeTransactionService service = P12SocialService.tradeService(db);
    TradeModels.TradeSession updated = service.getSession(tradeId);
    check("ROLLED_BACK".equals(updated.status()), sceneLabel + " 后交易状态应为 ROLLED_BACK");
    check(service.getActiveTradeForCharacter(1L) == null, sceneLabel + " 后角色1不应仍有活跃交易");
    check(queryGold(db, 1L) == expectedGoldA, sceneLabel + " 后角色1托管金币应原路退还");
    check(queryGold(db, 2L) == expectedGoldB, sceneLabel + " 后角色2托管金币应原路退还");
    check(inventoryItemCount(db, 1L, itemUidA) == 1, sceneLabel + " 后角色1托管物品应原路退还");
    check(inventoryItemCount(db, 2L, itemUidB) == 1, sceneLabel + " 后角色2托管物品应原路退还");
    for (TradeModels.EscrowedItem item : service.listEscrowedItems(tradeId)) {
      check("RETURNED".equals(item.state()), sceneLabel + " 后托管物品记录应为 RETURNED");
    }
    for (TradeModels.TradeCurrency currency : service.listEscrowedCurrency(tradeId)) {
      check("RETURNED".equals(currency.state()), sceneLabel + " 后托管货币记录应为 RETURNED");
    }
  }

  private static void resetCharacterWalletsAndInventory(
      Database db, long itemUidA, long itemUidB) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("UPDATE game_character SET gold=1000, dia=500 WHERE id IN (1, 2)");
      st.execute("DELETE FROM character_inventory WHERE character_id IN (1, 2)");
      insertTradableItem(conn, 1L, 0, itemUidA);
      insertTradableItem(conn, 2L, 0, itemUidB);
    }
  }

  private static void insertTradableItem(Connection conn, long charId, int slot, long uid)
      throws Exception {
    String sql =
        "INSERT INTO character_inventory("
            + "character_id,slot_key,slot_index,item_serial,item_serial_hi,item_id,item_row_id,"
            + "grade,durability,stack_count,equipped,tab,enhance_level,option_choice) "
            + "VALUES(?,?,?,?,?,?,?,?,?,1,0,0,0,'')";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, charId);
      ps.setInt(2, SlotKey.of(slot));
      ps.setInt(3, slot);
      ps.setLong(4, uid & 0xFFFFFFFFL);
      ps.setLong(5, uid >>> 32);
      ps.setString(6, "TestTradeSword");
      ps.setLong(7, 101L);
      ps.setString(8, "RARE");
      ps.setDouble(9, 100.0);
      ps.executeUpdate();
    }
  }

  private static long queryGold(Database db, long charId) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement("SELECT gold FROM game_character WHERE id=?")) {
      ps.setLong(1, charId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : -1L;
      }
    }
  }

  private static int inventoryItemCount(Database db, long charId, long uid) throws Exception {
    String sql =
        "SELECT COUNT(*) FROM character_inventory WHERE character_id=? AND equipped=0 "
            + "AND COALESCE(NULLIF(((COALESCE(item_serial_hi,0)<<32)|(item_serial&4294967295)),0),id)=?";
    try (Connection conn = db.open(); PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, charId);
      ps.setLong(2, uid);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static void installFriendPushSpy(AtomicInteger friendPushCount) {
    P12SocialService.setSocialPresenceLookup(
        new P12SocialService.SocialPresenceLookup() {
          @Override
          public Optional<P12SocialService.OnlineCharacterPresence> findOnlineCharacter(
              int characterId) {
            return Optional.of(
                new P12SocialService.OnlineCharacterPresence(
                    characterId, "ch1", "CH1", "VillageUnlocked", 1, false, 1));
          }

          @Override
          public boolean isAccountOnline(long accountId) {
            return true;
          }
        });
    P12SocialService.setSocialPacketPusher(
        new P12SocialService.SocialPacketPusher() {
          @Override
          public void pushToCharacter(int characterId, int opcode, byte[] payload) {
            friendPushCount.incrementAndGet();
          }

          @Override
          public void pushToAccount(long accountId, int opcode, byte[] payload) {
            friendPushCount.incrementAndGet();
          }
        });
  }

  private static byte[] buildStartStageBody(String stageId, int difficulty, boolean firstEntry) {
    return new PacketWriter()
        .u32(ItemHash.of(stageId))
        .u32(difficulty)
        .u8(firstEntry ? 1 : 0)
        .bytes(RoleListBuilder.wstr("WarpGate01"))
        .u8(0)
        .u8(0)
        .u8(0)
        .u8(0)
        .u32(0)
        .u32(0)
        .toByteArray();
  }

  private static void invokeBinaryRequest(GameHandler handler, Session session, Packet packet)
      throws Exception {
    Class<?> router = Class.forName("org.jfzr.handler.FeatureCommandRouter");
    Method method =
        router.getDeclaredMethod("binaryRequest", GameHandler.class, Session.class, Packet.class);
    method.setAccessible(true);
    method.invoke(null, handler, session, packet);
  }

  private static void invokeCrossStageTransfer(
      GameHandler handler,
      Session session,
      String fromStage,
      String fromSector,
      String fromGate,
      StageInfoDao.Destination dest)
      throws Exception {
    Class<?> transfer = Class.forName("org.jfzr.handler.CrossStageTransfer");
    Method method =
        transfer.getDeclaredMethod(
            "useCrossStageLink",
            GameHandler.class,
            Session.class,
            String.class,
            String.class,
            String.class,
            StageInfoDao.Destination.class);
    method.setAccessible(true);
    method.invoke(null, handler, session, fromStage, fromSector, fromGate, dest);
  }

  private static void invokeEnterLinkedSector(
      GameHandler handler,
      Session session,
      String stage,
      String sector,
      String gate,
      StageInfoDao.Destination dest,
      StageSegmentSynthesizer.TransferPlan plan)
      throws Exception {
    Class<?> sectorRouter = Class.forName("org.jfzr.handler.StageSectorRouter");
    Method method =
        sectorRouter.getDeclaredMethod(
            "enterLinkedSector",
            GameHandler.class,
            Session.class,
            String.class,
            String.class,
            String.class,
            StageInfoDao.Destination.class,
            StageSegmentSynthesizer.TransferPlan.class);
    method.setAccessible(true);
    method.invoke(null, handler, session, stage, sector, gate, dest, plan);
  }

  @SuppressWarnings("unchecked")
  private static Set<Session> entryInProgressSet() throws Exception {
    Class<?> router = Class.forName("org.jfzr.handler.StageLifecycleRouter");
    Field field = router.getDeclaredField("ENTRY_IN_PROGRESS");
    field.setAccessible(true);
    return (Set<Session>) field.get(null);
  }

  private static Session newSelectedSession(GameContext ctx, EmbeddedChannel channel, long charId) {
    Session session = new Session("l138-trade-" + charId, channel, Stage.GAME);
    session.account("tradeUser" + charId);
    session.accountId(charId);
    ctx.sessions().claimAccountOwnership(session);
    session.playerSerial(1001);
    var role = ctx.characters().findById(charId);
    check(role != null, "测试角色应存在 id=" + charId);
    session.selectCharacter(role);
    session.dungeonDifficulty(1);
    return session;
  }

  private static void seedTempDb(Database db) throws Exception {
    db.applySchema();
    TradeTransactionService.installSchema(db);
    try (Connection c = db.open(); Statement s = c.createStatement()) {
      createStaticTables(s);
      seedWorldRows(s);
    }
  }

  private static void createStaticTables(Statement s) throws Exception {
    s.execute("ALTER TABLE character_progress ADD COLUMN tutorial_end_at TEXT");
    s.execute(
        "CREATE TABLE IF NOT EXISTS character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT,character_id INTEGER NOT NULL,slot_key INTEGER NOT NULL,slot_index INTEGER NOT NULL,item_serial INTEGER NOT NULL,item_serial_hi INTEGER DEFAULT 0,item_id TEXT NOT NULL,item_row_id INTEGER DEFAULT 0,grade TEXT DEFAULT 'LOW',durability REAL DEFAULT 100,stack_count INTEGER DEFAULT 1,equipped INTEGER DEFAULT 0,enhance_level INTEGER NOT NULL DEFAULT 0,created_at TEXT DEFAULT CURRENT_TIMESTAMP,option_choice TEXT,expire_time TEXT,tab INTEGER NOT NULL DEFAULT 0)");
    s.execute(
        "CREATE TABLE IF NOT EXISTS ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, BindType TEXT, InventoryTab TEXT, MaxStackCount INTEGER)");
    s.execute(
        "CREATE TABLE IF NOT EXISTS StageInfo(row_id INTEGER PRIMARY KEY, Id TEXT, StageType TEXT, StartingSectorId TEXT, StartingPosition TEXT, StartingRectangle TEXT, ClearExp TEXT, ClearGold TEXT, Level TEXT, IsStageLevelByPlayer TEXT, RandomSector_Enable TEXT, MaxDailyPlayCount TEXT, MinimumLevelToGetLicense TEXT, OpenAllDifficultiesByLevelUp TEXT, EnterLevelRange TEXT, StageClearRewardRule_Id TEXT, LinkedStageId TEXT)");
    s.execute(
        "CREATE TABLE IF NOT EXISTS Sector(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, _ordinal TEXT, Id TEXT, SectorCenterPosition TEXT, SectorPath TEXT, IsBossSector TEXT)");
    s.execute(
        "CREATE TABLE IF NOT EXISTS PopInfo(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, _parent_type TEXT, _ordinal TEXT, NpcId TEXT, Position TEXT, Direction TEXT, LocationId TEXT, TeamId TEXT)");
    s.execute(
        "CREATE TABLE IF NOT EXISTS FixedNpc(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, _ordinal TEXT, Id TEXT, Position TEXT, Direction TEXT, Scale TEXT)");
    s.execute(
        "CREATE TABLE IF NOT EXISTS FixedNpcByQuest(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, _ordinal TEXT, Visible TEXT, QuestId TEXT, QuestType TEXT, MinimumDifficulty TEXT)");
    s.execute(
        "CREATE TABLE IF NOT EXISTS WarpGate(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, _ordinal TEXT, Id TEXT, Position TEXT, Direction TEXT, StageId TEXT, SectorId TEXT, WarpGateId TEXT)");
    s.execute(
        "CREATE TABLE IF NOT EXISTS WarpGateLinkInfo(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, _ordinal TEXT)");
    s.execute(
        "CREATE TABLE IF NOT EXISTS ClassInfo(row_id INTEGER PRIMARY KEY, Id TEXT, ClassType TEXT, DefaultQuest TEXT)");
    s.execute(
        "CREATE TABLE IF NOT EXISTS Quest(row_id INTEGER PRIMARY KEY, Id TEXT, Category TEXT, CompleteNpc TEXT, AcceptNpc TEXT, StageIds TEXT, src_file TEXT)");
    s.execute(
        "CREATE TABLE IF NOT EXISTS quest_rule_definition(quest_id TEXT PRIMARY KEY, category TEXT)");
    s.execute("CREATE TABLE IF NOT EXISTS gameplay_setting(key TEXT PRIMARY KEY, value TEXT)");
    s.execute(
        "CREATE TABLE IF NOT EXISTS stage_difficulty_enum(name TEXT PRIMARY KEY, wire_value INTEGER, evidence TEXT)");
    s.execute(
        "CREATE TABLE IF NOT EXISTS stage_difficulty_rule(stage_id TEXT, difficulty TEXT, PRIMARY KEY(stage_id, difficulty))");
    s.execute(
        "CREATE TABLE IF NOT EXISTS stage_default_license(class_code TEXT, stage_id TEXT, difficulty TEXT, source TEXT)");
    s.execute(
        "CREATE TABLE IF NOT EXISTS quest_stage_license_reward(stage_id TEXT, difficulty TEXT, quest_id TEXT, event TEXT)");
    s.execute(
        "CREATE TABLE IF NOT EXISTS character_stage_license(character_id INTEGER, stage_id TEXT, difficulty TEXT, oid INTEGER, license_type INTEGER, source TEXT, PRIMARY KEY(character_id, stage_id, difficulty))");
    s.execute(
        "CREATE TABLE IF NOT EXISTS character_dungeon_entry(id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER, stage_id TEXT, difficulty TEXT, origin_village TEXT, origin_sector TEXT, origin_x REAL, origin_y REAL, origin_z REAL, entered_at INTEGER)");
    s.execute(
        "CREATE TABLE IF NOT EXISTS character_quest(character_id INTEGER, quest_id TEXT, state TEXT, on_notice INTEGER DEFAULT 0, notice_order INTEGER, PRIMARY KEY(character_id, quest_id))");
    s.execute(
        "CREATE TABLE IF NOT EXISTS character_quest_history(character_id INTEGER, quest_id TEXT, completed_at INTEGER, submitted_at INTEGER, archived_at INTEGER, PRIMARY KEY(character_id, quest_id))");
    s.execute(
        "CREATE TABLE IF NOT EXISTS character_quest_title(character_id INTEGER, oid INTEGER, title_id TEXT, source_quest TEXT)");
    s.execute(
        "CREATE TABLE IF NOT EXISTS character_quest_permanent_stat(character_id INTEGER, status_key TEXT, value INTEGER)");
    s.execute(
        "CREATE TABLE IF NOT EXISTS character_quest_equip_unlock(character_id INTEGER, equip_part TEXT)");
    s.execute(
        "CREATE TABLE IF NOT EXISTS quest_equip_part_enum(name TEXT PRIMARY KEY, wire_value INTEGER)");
    s.execute(
        "CREATE TABLE IF NOT EXISTS sector_frame_segment(stage_id TEXT, sector_id TEXT, phase TEXT, start_frame INTEGER, end_frame INTEGER)");
    s.execute(
        "CREATE TABLE IF NOT EXISTS stage_frame_segment(stage_id TEXT, phase TEXT, start_frame INTEGER, end_frame INTEGER)");
    s.execute(
        "CREATE TABLE IF NOT EXISTS role_protocol_scene_rule(key TEXT PRIMARY KEY, value TEXT)");
    s.execute(
        "CREATE TABLE IF NOT EXISTS character_equipment (character_id INTEGER NOT NULL,slot TEXT NOT NULL,equip_id INTEGER NOT NULL,source TEXT,note TEXT,updated_at TEXT DEFAULT CURRENT_TIMESTAMP,instance_id INTEGER,PRIMARY KEY(character_id,slot))");
    s.execute(
        "CREATE TABLE IF NOT EXISTS item_detail (equip_id INTEGER PRIMARY KEY,item_def_id TEXT NOT NULL,name_key TEXT,name_cn TEXT,icon_path TEXT,mesh_path TEXT,item_level INTEGER,grade TEXT,equip_category TEXT,equip_part TEXT,base_status_id TEXT,drop_model_category TEXT,attack_power REAL,uid_lo INTEGER,uid_mid INTEGER,uid_hi INTEGER,src_file TEXT,note TEXT,updated_at TEXT DEFAULT CURRENT_TIMESTAMP)");
    s.execute("CREATE TABLE IF NOT EXISTS fatigue_rule(id INTEGER PRIMARY KEY, base_max INTEGER NOT NULL)");
    s.execute("INSERT OR IGNORE INTO fatigue_rule(id, base_max) VALUES(1, 70)");
    s.execute(
        "CREATE TABLE IF NOT EXISTS character_fatigue(character_id INTEGER PRIMARY KEY, business_day TEXT NOT NULL, base_spent INTEGER NOT NULL DEFAULT 0, membership_spent INTEGER NOT NULL DEFAULT 0)");
    s.execute(
        "CREATE TABLE IF NOT EXISTS social_friend(character_id INTEGER NOT NULL, friend_character_id INTEGER NOT NULL, friend_name TEXT NOT NULL, memo TEXT DEFAULT '', created_at INTEGER DEFAULT 0, PRIMARY KEY(character_id, friend_character_id))");
  }

  private static void seedWorldRows(Statement s) throws Exception {
    s.execute(
        "INSERT OR IGNORE INTO gameplay_setting VALUES('default_village','VillageUnlocked'),('warp_spawn_margin','1.0'),('stage_license.level_unlock','false')");
    s.execute("INSERT OR IGNORE INTO stage_difficulty_enum VALUES('NORMAL',1,'test')");
    s.execute("INSERT OR IGNORE INTO ClassInfo VALUES(1,'WARRIOR','1','')");
    s.execute(
        "INSERT OR IGNORE INTO ItemInfo VALUES(101,'TestTradeSword','NONE','EQUIPMENT_TAB',1)");
    s.execute(
        "INSERT OR IGNORE INTO StageInfo VALUES(1,'StageA','STAGE','Sector01','(0,0)','(0,0,4,4)','100','100','5','false','false','0','1','false','(1,60)','','')");
    s.execute(
        "INSERT OR IGNORE INTO StageInfo VALUES(2,'StageB','STAGE','Sector01','(1,2)','(0,0,4,4)','100','100','5','false','false','0','1','false','(1,60)','','')");
    s.execute(
        "INSERT OR IGNORE INTO StageInfo VALUES(3,'VillageUnlocked','VILLAGE','Sector01','(3,4)','(0,0,8,8)','0','0','1','false','false','0','1','false','','','')");
    s.execute("INSERT OR IGNORE INTO Sector VALUES(1,'StageInfo','1','0','Sector01','(0,0,0)','sector_1','false')");
    s.execute("INSERT OR IGNORE INTO Sector VALUES(2,'StageInfo','1','1','Sector02','(10,0,0)','sector_2','false')");
    s.execute("INSERT OR IGNORE INTO Sector VALUES(3,'StageInfo','2','0','Sector01','(0,0,0)','sector_3','false')");
    s.execute("INSERT OR IGNORE INTO Sector VALUES(4,'StageInfo','3','0','Sector01','(0,0,0)','sector_4','false')");
    s.execute(
        "INSERT OR IGNORE INTO WarpGate VALUES(1,'Sector','2','0','WarpGate02','(10,0)','(0,0,1)','','','')");
    s.execute(
        "INSERT OR IGNORE INTO PopInfo VALUES(1,'Sector','1','Apple::Sdb::Sector','0','TestGoblin','(2,0,2)','(0,0,1)','','1')");
    s.execute(
        "INSERT OR IGNORE INTO PopInfo VALUES(2,'Sector','2','Apple::Sdb::Sector','0','TestGoblin','(12,0,2)','(0,0,1)','','1')");
    s.execute(
        "INSERT OR IGNORE INTO PopInfo VALUES(3,'Sector','3','Apple::Sdb::Sector','0','TestGoblin','(2,0,2)','(0,0,1)','','1')");
    s.execute("INSERT OR IGNORE INTO stage_difficulty_rule VALUES('StageA','NORMAL')");
    s.execute("INSERT OR IGNORE INTO stage_difficulty_rule VALUES('StageB','NORMAL')");
    s.execute("INSERT OR IGNORE INTO account(id,login,password_hash,cash_point) VALUES(1,'tradeUser1','x',0)");
    s.execute("INSERT OR IGNORE INTO account(id,login,password_hash,cash_point) VALUES(2,'tradeUser2','x',0)");
    s.execute(
        "INSERT OR IGNORE INTO game_character(id,account_id,slot_index,name,class_id,level,exp,gold,dia) VALUES(1,1,0,'TraderHero',1,5,0,1000,500)");
    s.execute(
        "INSERT OR IGNORE INTO game_character(id,account_id,slot_index,name,class_id,level,exp,gold,dia) VALUES(2,2,0,'PartnerHero',1,5,0,1000,500)");
    s.execute("INSERT OR IGNORE INTO character_progress(character_id,tutorial_done,current_village) VALUES(1,1,'VillageUnlocked')");
    s.execute("INSERT OR IGNORE INTO character_progress(character_id,tutorial_done,current_village) VALUES(2,1,'VillageUnlocked')");
    s.execute("INSERT OR IGNORE INTO character_stage_license VALUES(1,'StageA','NORMAL',1,0,'TEST')");
    s.execute("INSERT OR IGNORE INTO character_stage_license VALUES(1,'StageB','NORMAL',2,0,'TEST')");
    s.execute("INSERT OR IGNORE INTO social_friend(character_id,friend_character_id,friend_name) VALUES(2,1,'TraderHero')");
    s.execute("INSERT OR IGNORE INTO social_friend(character_id,friend_character_id,friend_name) VALUES(1,2,'PartnerHero')");
  }

  private static ServerConfig buildConfig(Path dbPath, String resourceRoot) {
    return new ServerConfig(
        "127.0.0.1", 23333, 23332, 23331,
        dbPath.toString(), resourceRoot, ServerConfig.FrameMode.FRAMED, 4096,
        "TestWorld", "COMFORTABLE", "127.0.0.1", "INFO",
        false, 65389, false, false, "13", false, 6, 8, 30, 15, false, "",
        SoloBalance.VANILLA);
  }

  private static GameContext constructContext(ServerConfig config, Database db) throws Exception {
    Constructor<GameContext> ctor =
        GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
    ctor.setAccessible(true);
    return ctor.newInstance(config, db);
  }

  private static List<Integer> drainOpcodes(EmbeddedChannel channel) {
    channel.runPendingTasks();
    List<Integer> opcodes = new ArrayList<>();
    for (Object msg = channel.readOutbound(); msg != null; msg = channel.readOutbound()) {
      if (!(msg instanceof ByteBuf buf)) {
        continue;
      }
      try {
        appendOpcodes(buf, opcodes);
      } finally {
        buf.release();
      }
    }
    return opcodes;
  }

  private static void appendOpcodes(ByteBuf buffer, List<Integer> opcodes) {
    byte[] bytes = new byte[buffer.readableBytes()];
    buffer.readBytes(bytes);
    for (int offset = 0; offset + 6 <= bytes.length; ) {
      int length = (bytes[offset] & 255) | ((bytes[offset + 1] & 255) << 8);
      if (length < 6 || length > bytes.length - offset) {
        return;
      }
      opcodes.add((bytes[offset + 4] & 255) | ((bytes[offset + 5] & 255) << 8));
      offset += length;
    }
  }

  private static void seedTempResources(Path root) throws Exception {
    Path formulaDir = root.resolve("Common/Script/Formula");
    Path stageDir = root.resolve("Common/Database/Stage");
    Files.createDirectories(formulaDir);
    Files.createDirectories(stageDir);
    Files.writeString(formulaDir.resolve("NpcStatus.lua"), "NpcStatus[\"MaxHp\"][1].Basis = 100;\n");
    Files.writeString(formulaDir.resolve("RequiredValueTable.lua"), "RequiredArmorList[1] = 10;\n");
    Files.writeString(
        stageDir.resolve("StageDifficultySettings.xml"),
        "<allm><StageDifficultySettings><item><Id value=\"NORMAL\"/><StatusIncreaseRate>"
            + "<item><key value=\"MaxHp\"/><value value=\"1.0\"/></item>"
            + "</StatusIncreaseRate></item></StageDifficultySettings></allm>\n");
  }

  private static void deleteTempDir(Path dir) throws Exception {
    if (dir == null || !Files.exists(dir)) {
      return;
    }
    try (var walk = Files.walk(dir)) {
      walk.sorted(java.util.Comparator.reverseOrder())
          .forEach(
              path -> {
                try {
                  Files.deleteIfExists(path);
                } catch (java.io.IOException ignored) {
                  throw new java.io.UncheckedIOException(ignored);
                }
              });
    }
  }

  private static void check(boolean ok, String label) {
    checks++;
    if (!ok) {
      throw new AssertionError("FAIL: " + label);
    }
  }
}
