// 【模块职责】无头自包含回归测试：验证进本与跨图在数据库提交前完成活跃交易取消，以及取消失败时的失败关闭行为。
// 【上游入口与下游输出】基于 EmbeddedChannel 与临时 SQLite 库，覆盖 StageLifecycleRouter、CrossStageTransfer 与 FeatureCommandRouter。
// 【线程模型与不变量】所有状态隔离于临时目录与内存 Channel，利用 SQLite 触发器精确观测提交前顺序并注入故障，结束后清理临时文件。
// 【安全修改指南】修改进本或跨图提交前取消交易逻辑时，同步运行本测试与 L138TradeStageTransitionTest。
package org.jfzr.hardening;

import io.netty.buffer.ByteBuf;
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
import java.util.Optional;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.StageInfoDao;
import org.jfzr.economy.TradeModels;
import org.jfzr.economy.TradeTransactionService;
import org.jfzr.feature.P12SocialService;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.game.GameContext;
import org.jfzr.handler.GameHandler;
import org.jfzr.protocol.ItemHash;
import org.jfzr.protocol.NpcClassifier;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.protocol.StageLicenseCodec;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;
import org.jfzr.util.SlotKey;

public final class L138TradeCancelPreCommitTest {
  private static final int OP_STAGE_ENTER_MID = 0xD20F;
  private static int checks;

  private L138TradeCancelPreCommitTest() {}

  public static void main(String[] args) throws Exception {
    System.setProperty("jfzr.replay.legacyFallback", "false");
    System.setProperty("jfzr.extraSwitchFrames", "false");
    Path dir = Files.createTempDirectory("l138-trade-precommit-");
    var config = buildConfig(dir.resolve("test.db"), dir.toString());
    var db = new Database(config.databasePath(), SoloBalance.VANILLA);
    EmbeddedChannel channel1 = new EmbeddedChannel();
    EmbeddedChannel channel2 = new EmbeddedChannel();
    GameContext ctx = null;
    P12SocialService.SocialPacketPusher prevPusher = P12SocialService.socialPacketPusher();
    P12SocialService.SocialPresenceLookup prevPresence = P12SocialService.socialPresenceLookup();
    try {
      seedTempResources(dir);
      seedTempDb(db);
      installStubSocialHooks();
      ctx = constructContext(config, db);
      GameHandler handler = new GameHandler(ctx);

      testStageEnterMidCancelsBeforeCommitAndBlocksPartnerSettle(
          handler, ctx, channel1, channel2, db);
      testCrossStageTransferCancelsBeforeCommit(handler, ctx, channel1, db);
      testFailClosedWhenTradeCancelThrows(handler, ctx, channel1, db);

      System.out.println("PASS L138TradeCancelPreCommitTest checks=" + checks);
    } finally {
      P12SocialService.setSocialPacketPusher(prevPusher);
      P12SocialService.setSocialPresenceLookup(prevPresence);
      P12WaveRouter.shutdownBatchEngine(db);
      channel1.finishAndReleaseAll();
      channel2.finishAndReleaseAll();
      if (ctx != null) {
        ctx.close();
      } else {
        db.close();
      }
      NpcClassifier.bindDatabase(null);
      deleteTempDir(dir);
    }
  }

  private static void testStageEnterMidCancelsBeforeCommitAndBlocksPartnerSettle(
      GameHandler handler,
      GameContext ctx,
      EmbeddedChannel channel1,
      EmbeddedChannel channel2,
      Database db)
      throws Exception {
    TradeModels.TradeSession trade = createEscrowedTrade(db, 1101L, 1102L, 300L, 150L);
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement("UPDATE trade_sessions SET offer_updated_ms=0 WHERE trade_id=?")) {
      ps.setString(1, trade.tradeId());
      ps.executeUpdate();
    }
    TradeTransactionService tradeService = P12SocialService.tradeService(db);
    TradeModels.TradeSession beforeConfirm = tradeService.getSession(trade.tradeId());
    TradeModels.TradeSession confirmed =
        tradeService.firstConfirm(1L, trade.tradeId(), beforeConfirm.version());
    clearCommitAudit(db);
    installPreCommitAuditTriggers(db, trade.tradeId());
    try {
      Session player1 = newSelectedSession(ctx, channel1, 1L, "VillageUnlocked", true);
      Session player2 = newSelectedSession(ctx, channel2, 2L, "VillageUnlocked", true);
      drainOpcodes(channel1);
      drainOpcodes(channel2);

      Packet enterDungeon = new Packet(OP_STAGE_ENTER_MID, buildStartStageBody("StageA", 1, true));
      handler.onPacket(player1, enterDungeon);
      drainOpcodes(channel1);

      check("StageA".equals(player1.currentStage()) && !player1.villageEntry(),
          "场景A：进本应成功切换至 StageA");
      List<String> observed = readCommitAudit(db, "dungeon_entry");
      check(!observed.isEmpty(), "场景A：进本必须写入 character_dungeon_entry");
      for (String status : observed) {
        check("ROLLED_BACK".equals(status),
            "场景A：DungeonEntry 提交写入前交易必须已为 ROLLED_BACK，实际=" + status);
      }
      verifyTradeRolledBackAndRefunded(db, trade.tradeId(), 1101L, 1102L, "场景A 进本提交前");

      byte[] secondConfirmBody = new PacketWriter().u32(confirmed.version()).toByteArray();
      invokeBinaryRequest(
          handler, player2, new Packet(P12SocialService.OP_TRADE_SECOND_CONFIRM, secondConfirmBody));
      drainOpcodes(channel2);
      verifyTradeRolledBackAndRefunded(db, trade.tradeId(), 1101L, 1102L, "场景A 对手二次确认后");
    } finally {
      dropPreCommitAuditTriggers(db);
    }
  }

  private static void testCrossStageTransferCancelsBeforeCommit(
      GameHandler handler, GameContext ctx, EmbeddedChannel channel, Database db) throws Exception {
    TradeModels.TradeSession dungeonTrade = createEscrowedTrade(db, 2101L, 2102L, 250L, 120L);
    clearCommitAudit(db);
    installPreCommitAuditTriggers(db, dungeonTrade.tradeId());
    try {
      Session session = newSelectedSession(ctx, channel, 1L, "VillageUnlocked", true);
      drainOpcodes(channel);
      var destStage = new StageInfoDao.Destination("StageB", "Sector01", "WarpGate01");
      invokeCrossStageTransfer(
          handler, session, "VillageUnlocked", "Sector01", "WarpGate01", destStage);
      drainOpcodes(channel);

      check("StageB".equals(session.currentStage()) && !session.villageEntry(),
          "场景B1：跨图进本应成功切换至 StageB");
      List<String> warpStatuses = readCommitAudit(db, "warp_transition");
      List<String> entryStatuses = readCommitAudit(db, "dungeon_entry");
      check(!warpStatuses.isEmpty() && !entryStatuses.isEmpty(),
          "场景B1：跨图进本必须写入 character_warp_transition 与 character_dungeon_entry");
      for (String status : warpStatuses) {
        check("ROLLED_BACK".equals(status),
            "场景B1：跨图持久化写入前交易必须已为 ROLLED_BACK，实际=" + status);
      }
      for (String status : entryStatuses) {
        check("ROLLED_BACK".equals(status),
            "场景B1：跨图扣费登记写入前交易必须已为 ROLLED_BACK，实际=" + status);
      }
      verifyTradeRolledBackAndRefunded(db, dungeonTrade.tradeId(), 2101L, 2102L, "场景B1 跨图进本");
    } finally {
      dropPreCommitAuditTriggers(db);
    }

    TradeModels.TradeSession villageTrade = createEscrowedTrade(db, 2201L, 2202L, 200L, 100L);
    clearCommitAudit(db);
    installPreCommitAuditTriggers(db, villageTrade.tradeId());
    try {
      Session session = newSelectedSession(ctx, channel, 1L, "VillageUnlocked", true);
      drainOpcodes(channel);
      var destVillage = new StageInfoDao.Destination("VillageB", "Sector01", "WarpGateV2");
      invokeCrossStageTransfer(
          handler, session, "VillageUnlocked", "Sector01", "WarpGate01", destVillage);
      drainOpcodes(channel);

      check("VillageB".equals(session.currentStage()) && session.villageEntry(),
          "场景B2：跨图进城镇应成功切换至 VillageB");
      List<String> warpStatuses = readCommitAudit(db, "warp_transition");
      check(!warpStatuses.isEmpty(), "场景B2：跨图进城镇必须写入 character_warp_transition");
      for (String status : warpStatuses) {
        check("ROLLED_BACK".equals(status),
            "场景B2：跨图进城镇持久化前交易必须已为 ROLLED_BACK，实际=" + status);
      }
      verifyTradeRolledBackAndRefunded(db, villageTrade.tradeId(), 2201L, 2202L, "场景B2 跨图进城镇");
    } finally {
      dropPreCommitAuditTriggers(db);
    }
  }

  private static void testFailClosedWhenTradeCancelThrows(
      GameHandler handler, GameContext ctx, EmbeddedChannel channel, Database db) throws Exception {
    TradeModels.TradeSession trade = createEscrowedTrade(db, 3101L, 3102L, 400L, 200L);
    installTradeCancelFailureTrigger(db);
    try {
      Session session = newSelectedSession(ctx, channel, 1L, "VillageUnlocked", true);
      check(!invokeCancelActiveTrade(handler, session, "direct-failure-check"),
          "场景C：交易取消抛异常时 cancelActiveTradeOnSceneChange 必须返回 false");

      int entriesBefore = countRows(db, "character_dungeon_entry", 1L);
      int warpsBefore = countRows(db, "character_warp_transition", 1L);
      drainOpcodes(channel);

      Packet enterDungeon = new Packet(OP_STAGE_ENTER_MID, buildStartStageBody("StageA", 1, true));
      handler.onPacket(session, enterDungeon);
      List<Integer> stageFailOps = drainOpcodes(channel);

      check(stageFailOps.contains(StageLicenseCodec.FAILED),
          "场景C1：进本取消交易失败应下发 StageLicenseCodec.FAILED，actual=" + stageFailOps);
      check(countRows(db, "character_dungeon_entry", 1L) == entriesBefore,
          "场景C1：进本失败关闭不得写入 character_dungeon_entry");
      check(session.villageEntry() && "VillageUnlocked".equals(session.currentStage()),
          "场景C1：进本失败关闭不得切换 villageEntry/currentStage");
      check(!invokeIsEntryInProgress(session), "场景C1：进本失败关闭后必须释放 ENTRY_IN_PROGRESS");

      var destStage = new StageInfoDao.Destination("StageB", "Sector01", "WarpGate01");
      drainOpcodes(channel);
      invokeCrossStageTransfer(
          handler, session, "VillageUnlocked", "Sector01", "WarpGate01", destStage);
      List<Integer> crossStageOps = drainOpcodes(channel);

      check(crossStageOps.isEmpty(), "场景C2：跨图取消交易失败不应下发切图帧，actual=" + crossStageOps);
      check(countRows(db, "character_dungeon_entry", 1L) == entriesBefore,
          "场景C2：跨图失败关闭不得写入 character_dungeon_entry");
      check(countRows(db, "character_warp_transition", 1L) == warpsBefore,
          "场景C2：跨图失败关闭不得写入 character_warp_transition");
      check(session.villageEntry() && "VillageUnlocked".equals(session.currentStage()),
          "场景C2：跨图失败关闭不得切换 villageEntry/currentStage");
      check(!invokeIsEntryInProgress(session), "场景C2：跨图失败关闭后必须释放 ENTRY_IN_PROGRESS");

      boolean execResult =
          invokeExecuteCrossStageLink(
              handler, session, "VillageUnlocked", "Sector01", "WarpGate01", destStage);
      check(!execResult, "场景C3：executeCrossStageLink 在取消交易异常时必须返回 false");
      check("OPEN".equals(P12SocialService.tradeService(db).getSession(trade.tradeId()).status()),
          "场景C：故障触发期间交易状态应仍保持 OPEN");
    } finally {
      dropTradeCancelFailureTrigger(db);
      P12SocialService.tradeService(db).cancelActiveTradeForCharacter(1L);
    }
  }

  private static void installPreCommitAuditTriggers(Database db, String tradeId) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      dropPreCommitAuditTriggers(st);
      st.execute(
          "CREATE TRIGGER trg_audit_dungeon_entry BEFORE INSERT ON character_dungeon_entry BEGIN "
              + "INSERT INTO test_commit_audit(event_name, trade_status) "
              + "VALUES('dungeon_entry', COALESCE((SELECT status FROM trade_sessions WHERE trade_id='"
              + tradeId
              + "'), 'MISSING')); "
              + "SELECT CASE WHEN EXISTS(SELECT 1 FROM trade_sessions WHERE trade_id='"
              + tradeId
              + "' AND status IN ('PENDING','OPEN','FIRST_CONFIRMED')) "
              + "THEN RAISE(ABORT, 'trade still active before dungeon_entry commit') END; "
              + "END");
      st.execute(
          "CREATE TRIGGER trg_audit_warp_transition BEFORE INSERT ON character_warp_transition BEGIN "
              + "INSERT INTO test_commit_audit(event_name, trade_status) "
              + "VALUES('warp_transition', COALESCE((SELECT status FROM trade_sessions WHERE trade_id='"
              + tradeId
              + "'), 'MISSING')); "
              + "SELECT CASE WHEN EXISTS(SELECT 1 FROM trade_sessions WHERE trade_id='"
              + tradeId
              + "' AND status IN ('PENDING','OPEN','FIRST_CONFIRMED')) "
              + "THEN RAISE(ABORT, 'trade still active before warp_transition commit') END; "
              + "END");
    }
  }

  private static void dropPreCommitAuditTriggers(Database db) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      dropPreCommitAuditTriggers(st);
    }
  }

  private static void dropPreCommitAuditTriggers(Statement st) throws Exception {
    st.execute("DROP TRIGGER IF EXISTS trg_audit_dungeon_entry");
    st.execute("DROP TRIGGER IF EXISTS trg_audit_warp_transition");
  }

  private static void installTradeCancelFailureTrigger(Database db) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("DROP TRIGGER IF EXISTS trg_fail_trade_cancel");
      st.execute(
          "CREATE TRIGGER trg_fail_trade_cancel BEFORE UPDATE ON trade_sessions "
              + "WHEN NEW.status='ROLLED_BACK' BEGIN "
              + "SELECT RAISE(ABORT, 'injected trade cancel db failure'); END");
    }
  }

  private static void dropTradeCancelFailureTrigger(Database db) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("DROP TRIGGER IF EXISTS trg_fail_trade_cancel");
    }
  }

  private static void clearCommitAudit(Database db) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("DELETE FROM test_commit_audit");
    }
  }

  private static List<String> readCommitAudit(Database db, String eventName) throws Exception {
    List<String> out = new ArrayList<>();
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "SELECT trade_status FROM test_commit_audit WHERE event_name=? ORDER BY id")) {
      ps.setString(1, eventName);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          out.add(rs.getString(1));
        }
      }
    }
    return out;
  }

  private static int countRows(Database db, String table, long charId) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement("SELECT COUNT(*) FROM " + table + " WHERE character_id=?")) {
      ps.setLong(1, charId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static TradeModels.TradeSession createEscrowedTrade(
      Database db, long itemUidA, long itemUidB, long goldA, long goldB) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("UPDATE game_character SET gold=1000, dia=500 WHERE id IN (1, 2)");
      st.execute("DELETE FROM character_inventory WHERE character_id IN (1, 2)");
      insertTradableItem(conn, 1L, 0, itemUidA);
      insertTradableItem(conn, 2L, 0, itemUidB);
    }
    TradeTransactionService service = P12SocialService.tradeService(db);
    TradeModels.TradeSession trade = service.beginOpenTrade(1L, 2L, "PartnerHero");
    service.putItem(1L, trade.tradeId(), 0, 0, 1, itemUidA);
    service.putItem(2L, trade.tradeId(), 0, 0, 1, itemUidB);
    service.putCurrency(1L, trade.tradeId(), "GOLD", goldA);
    service.putCurrency(2L, trade.tradeId(), "GOLD", goldB);
    return trade;
  }

  private static void verifyTradeRolledBackAndRefunded(
      Database db, String tradeId, long itemUidA, long itemUidB, String label) throws Exception {
    TradeTransactionService service = P12SocialService.tradeService(db);
    TradeModels.TradeSession updated = service.getSession(tradeId);
    check("ROLLED_BACK".equals(updated.status()), label + "：交易状态应为 ROLLED_BACK");
    check(service.getActiveTradeForCharacter(1L) == null, label + "：角色1不应仍有活跃交易");
    check(service.getActiveTradeForCharacter(2L) == null, label + "：角色2不应仍有活跃交易");
    check(queryGold(db, 1L) == 1000L, label + "：角色1托管金币应退还");
    check(queryGold(db, 2L) == 1000L, label + "：角色2托管金币应退还");
    check(inventoryItemCount(db, 1L, itemUidA) == 1, label + "：角色1托管物品应退还");
    check(inventoryItemCount(db, 2L, itemUidB) == 1, label + "：角色2托管物品应退还");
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

  private static boolean invokeCancelActiveTrade(
      GameHandler handler, Session session, String reason) throws Exception {
    Class<?> router = Class.forName("org.jfzr.handler.StageLifecycleRouter");
    Method method =
        router.getDeclaredMethod(
            "cancelActiveTradeOnSceneChange", GameHandler.class, Session.class, String.class);
    method.setAccessible(true);
    return (boolean) method.invoke(null, handler, session, reason);
  }

  private static boolean invokeIsEntryInProgress(Session session) throws Exception {
    Class<?> router = Class.forName("org.jfzr.handler.StageLifecycleRouter");
    Method method = router.getDeclaredMethod("isEntryInProgress", Session.class);
    method.setAccessible(true);
    return (boolean) method.invoke(null, session);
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

  private static boolean invokeExecuteCrossStageLink(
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
            "executeCrossStageLink",
            GameHandler.class,
            Session.class,
            String.class,
            String.class,
            String.class,
            StageInfoDao.Destination.class);
    method.setAccessible(true);
    return (boolean) method.invoke(null, handler, session, fromStage, fromSector, fromGate, dest);
  }

  private static Session newSelectedSession(
      GameContext ctx, EmbeddedChannel channel, long charId, String stage, boolean village) {
    Session session = new Session("l138-precommit-" + charId, channel, Stage.GAME);
    session.account("tradeUser" + charId);
    session.accountId(charId);
    ctx.sessions().claimAccountOwnership(session);
    session.playerSerial(1000 + (int) charId);
    var role = ctx.characters().findById(charId);
    check(role != null, "测试角色应存在 id=" + charId);
    session.selectCharacter(role);
    session.dungeonDifficulty(1);
    session.currentStage(stage);
    session.combatSector("Sector01");
    session.villageEntry(village);
    return session;
  }

  private static void installStubSocialHooks() {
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
          public void pushToCharacter(int characterId, int opcode, byte[] payload) {}

          @Override
          public void pushToAccount(long accountId, int opcode, byte[] payload) {}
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
        "CREATE TABLE IF NOT EXISTS test_commit_audit(id INTEGER PRIMARY KEY AUTOINCREMENT, event_name TEXT NOT NULL, trade_status TEXT NOT NULL)");
    s.execute(
        "CREATE TABLE IF NOT EXISTS character_warp_transition(character_id INTEGER PRIMARY KEY, from_stage TEXT NOT NULL, from_sector TEXT NOT NULL, from_gate TEXT NOT NULL, to_stage TEXT NOT NULL, to_sector TEXT NOT NULL, to_gate TEXT NOT NULL, transition_type TEXT NOT NULL, transitioned_at INTEGER NOT NULL)");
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
    s.execute(
        "INSERT OR IGNORE INTO StageInfo VALUES(4,'VillageB','VILLAGE','Sector01','(5,6)','(0,0,8,8)','0','0','1','false','false','0','1','false','','','')");
    s.execute("INSERT OR IGNORE INTO Sector VALUES(1,'StageInfo','1','0','Sector01','(0,0,0)','sector_1','false')");
    s.execute("INSERT OR IGNORE INTO Sector VALUES(2,'StageInfo','2','0','Sector01','(0,0,0)','sector_2','false')");
    s.execute("INSERT OR IGNORE INTO Sector VALUES(3,'StageInfo','3','0','Sector01','(0,0,0)','sector_3','false')");
    s.execute("INSERT OR IGNORE INTO Sector VALUES(4,'StageInfo','4','0','Sector01','(0,0,0)','sector_4','false')");
    s.execute(
        "INSERT OR IGNORE INTO WarpGate VALUES(1,'Sector','2','0','WarpGate01','(1,2)','(0,0,1)','','','')");
    s.execute(
        "INSERT OR IGNORE INTO WarpGate VALUES(2,'Sector','4','0','WarpGateV2','(5,6)','(0,0,1)','','','')");
    s.execute(
        "INSERT OR IGNORE INTO PopInfo VALUES(1,'Sector','1','Apple::Sdb::Sector','0','TestGoblin','(2,0,2)','(0,0,1)','','1')");
    s.execute(
        "INSERT OR IGNORE INTO PopInfo VALUES(2,'Sector','2','Apple::Sdb::Sector','0','TestGoblin','(2,0,2)','(0,0,1)','','1')");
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
