// 【模块职责】无头自包含回归测试：验证跨图传送通道活性校验、ENTRY_IN_PROGRESS 互斥、0 HP 死亡拦截、全量状态重置、发包异常清理与回村单连接原子回滚。
// 【上游入口与下游输出】基于 EmbeddedChannel 与 Database.applySchema() 临时 SQLite 库，通过反射与协议帧驱动 CrossStageTransfer、StageSectorRouter 与 StageLifecycleRouter。
// 【线程模型与不变量】所有状态隔离在临时目录与内存 Channel，结束后自动清理，不依赖私有 jfzr.db 或外部 Resource。
// 【安全修改指南】调整跨图安全门禁或会话重置字段时，同步补充断言并确认 6 个场景全通过。
package org.jfzr.hardening;

import io.netty.buffer.ByteBuf;
import io.netty.channel.ChannelFuture;
import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.StageInfoDao;
import org.jfzr.economy.RebuyWire;
import org.jfzr.game.DungeonEntry;
import org.jfzr.game.GameContext;
import org.jfzr.handler.GameHandler;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;
import org.jfzr.session.StageRoom;
import org.jfzr.world.stage.StagePortals;

public final class L138CrossStageTransferGuardTest {
  private static int checks;

  private L138CrossStageTransferGuardTest() {}

  public static void main(String[] args) throws Exception {
    System.setProperty("jfzr.replay.legacyFallback", "false");
    Path dir = Files.createTempDirectory("l138-cross-stage-guard-");
    var config = buildConfig(dir.resolve("test.db"), dir.toString());
    var db = new Database(config.databasePath(), SoloBalance.VANILLA);
    GameContext ctx = null;
    try {
      seedTempResources(dir);
      seedTempDb(db);
      ctx = constructContext(config, db);
      GameHandler handler = new GameHandler(ctx);
      testInactiveChannelDeniedWithoutDebit(handler, ctx, db);
      testEntryInProgressRejectsConcurrentReentry(handler, ctx, db);
      testDeadStateBlockedOnChangeSector(handler, ctx, db);
      testCrossStageTransferResetsSessionStateAndCaches(handler, ctx, db);
      testSendFailureTriggersCleanupAndReleasesLock(handler, ctx, db);
      testVillageReturnPartialFailureRollsBackAtomically(handler, ctx, db);
      System.out.println("PASS L138CrossStageTransferGuardTest checks=" + checks);
    } finally {
      if (ctx != null) {
        ctx.close();
      } else {
        db.close();
      }
      deleteTempDir(dir);
    }
  }

  private static void testInactiveChannelDeniedWithoutDebit(
      GameHandler handler, GameContext ctx, Database db) throws Exception {
    EmbeddedChannel closedChannel = new EmbeddedChannel();
    Session session = newSelectedSession(ctx, closedChannel, 1L, "inactive-1");
    session.currentStage("StageA");
    session.combatSector("Sector01");
    session.villageEntry(false);
    closedChannel.close().syncUninterruptibly();

    int entriesBefore = entryCount(db, 1L);
    int warpsBefore = warpTransitionCount(db);
    var dest = new StageInfoDao.Destination("StageB", "Sector01", "WarpGate01");
    invokeUseCrossStageLink(handler, session, "StageA", "Sector01", "WarpGate01", dest);

    check("StageA".equals(session.currentStage()), "inactive channel keeps currentStage");
    check(entryCount(db, 1L) == entriesBefore, "inactive channel does not debit dungeon entry");
    check(warpTransitionCount(db) == warpsBefore, "inactive channel writes no warp transition");
    check(!invokeIsEntryInProgress(session), "inactive channel leaves ENTRY_IN_PROGRESS clear");
    closedChannel.finishAndReleaseAll();
  }

  private static void testEntryInProgressRejectsConcurrentReentry(
      GameHandler handler, GameContext ctx, Database db) throws Exception {
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session session = newSelectedSession(ctx, channel, 1L, "reentry-1");
      session.currentStage("StageA");
      session.combatSector("Sector01");
      session.villageEntry(false);
      session.combatPlayerHp(100.0);

      int entriesBefore = entryCount(db, 1L);
      var dest = new StageInfoDao.Destination("StageB", "Sector01", "WarpGate01");
      invokeUseCrossStageLink(handler, session, "StageA", "Sector01", "WarpGate01", dest);
      List<Integer> firstOps = drainOpcodes(channel);
      check("StageB".equals(session.currentStage()), "first cross-stage succeeds");
      check(entryCount(db, 1L) == entriesBefore + 1, "first cross-stage records 1 entry");
      check(invokeIsEntryInProgress(session), "ENTRY_IN_PROGRESS remains held until load ack");
      check(!firstOps.isEmpty(), "first cross-stage emits packets");

      invokeUseCrossStageLink(handler, session, "StageB", "Sector01", "WarpGate01",
          new StageInfoDao.Destination("StageA", "Sector01", "WarpGate01"));
      List<Integer> secondOps = drainOpcodes(channel);
      check("StageB".equals(session.currentStage()), "re-entrant cross-stage rejected");
      check(entryCount(db, 1L) == entriesBefore + 1, "re-entrant cross-stage does not double debit");
      check(secondOps.isEmpty(), "re-entrant cross-stage emits no packets");
      check(invokeIsEntryInProgress(session), "rejected re-entrant call does not clear lock");

      Packet sectorPacket = buildChangeSectorPacket("WarpGate01");
      invokeOnChangeSector(handler, session, sectorPacket);
      check("StageB".equals(session.currentStage()), "onChangeSector blocked while ENTRY_IN_PROGRESS");
      check(drainOpcodes(channel).isEmpty(), "blocked onChangeSector emits no packets");

      invokeClearEntryInProgress(session);
      check(!invokeIsEntryInProgress(session), "lock cleared after load completion");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void testDeadStateBlockedOnChangeSector(
      GameHandler handler, GameContext ctx, Database db) throws Exception {
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session session = newSelectedSession(ctx, channel, 1L, "dead-1");
      session.currentStage("StageA");
      session.villageEntry(false);
      session.dungeonRunId("run-dead-test");
      session.stageRoom().combat().enterSectorAfterGate(session, "Sector01");
      Field psField = session.stageRoom().combat().getClass().getDeclaredField("playerSerial");
      psField.setAccessible(true);
      psField.setInt(session.stageRoom().combat(), session.playerSerial());
      session.stageRoom().waves().bind(session, ctx.stageInfos().catalog(), System.currentTimeMillis());
      var passage = session.stageRoom().waves().passage(session, session.stageRoom().combat(), "StageA", "Sector01");
      check(passage == org.jfzr.world.stage.StageWaveRuntime.Passage.READY, "precondition: passage=" + passage);
      session.combatPlayerHp(0.0);

      Packet sectorPacket = buildChangeSectorPacket("WarpGate01");
      check("WarpGate01".equals(StagePortals.requestedGate(sectorPacket)),
          "synthetic 0xD753 packet parses requestedGate=WarpGate01");

      int entriesBefore = entryCount(db, 1L);
      invokeOnChangeSector(handler, session, sectorPacket);
      check("StageA".equals(session.currentStage()), "0 HP dead state blocked from cross-stage warp");
      check(entryCount(db, 1L) == entriesBefore, "0 HP dead state does not debit entry");
      check(drainOpcodes(channel).isEmpty(), "0 HP dead state emits no packets");
      check(!invokeIsEntryInProgress(session), "0 HP dead state leaves lock clear");

      session.combatPlayerHp(50.0);
      invokeOnChangeSector(handler, session, sectorPacket);
      check("StageB".equals(session.currentStage()), "alive state allowed through onChangeSector");
      check(entryCount(db, 1L) == entriesBefore + 1, "alive state records entry once");
      drainOpcodes(channel);
      invokeClearEntryInProgress(session);
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void testCrossStageTransferResetsSessionStateAndCaches(
      GameHandler handler, GameContext ctx, Database db) throws Exception {
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session session = newSelectedSession(ctx, channel, 1L, "reset-1");
      session.currentStage("StageA");
      session.combatSector("Sector01");
      session.villageEntry(false);
      session.dungeonRunId("stale-run-a");
      polluteSessionState(session);

      var stageDest = new StageInfoDao.Destination("StageB", "Sector01", "WarpGate01");
      invokeUseCrossStageLink(handler, session, "StageA", "Sector01", "WarpGate01", stageDest);
      drainOpcodes(channel);

      check(session.combatPlayerHp() == -1.0, "combatPlayerHp reset to -1.0");
      check(session.combatHits() == 0, "combatHits reset to 0");
      check(!session.monsterDeathOpenedDoor(), "monsterDeathOpenedDoor reset to false");
      check(session.pendingSpawnBodies() == null, "pendingSpawnBodies cleared");
      check(session.pendingReopenGate() == null, "pendingReopenGate cleared");
      check(!session.changeSectorLoadEndSent(), "changeSectorLoadEndSent reset to false");
      check(session.clearedSectors().isEmpty(), "clearedSectors cleared");
      check(!session.nextStageEntry(), "nextStageEntry reset to false");
      Object stageBReceipt = readStaticMap(DungeonEntry.class, "RECEIPTS").get(session);
      check(stageBReceipt != null && stageBReceipt.toString().contains("StageB"),
          "DungeonEntry stale StageA receipt replaced with StageB receipt");
      check(readStaticMap(Class.forName("org.jfzr.handler.StageLoadRouter"), "LOADED_MARKS").get(session) == null,
          "StageLoadRouter LOADED_MARKS cleared");
      check(readStaticMap(RebuyWire.class, "VIEW").get(session) == null,
          "EconomyPacketRouter.beforeStage cleared RebuyWire cache");
      String stageBRunId = session.dungeonRunId();
      check(stageBRunId != null && !stageBRunId.isBlank(), "dungeon cross-stage assigns nextRunId");
      check(invokeRunStartNanos(session, stageBRunId) != null,
          "dungeon cross-stage records RUN_START_NANOS for nextRunId");

      invokeClearEntryInProgress(session);
      polluteSessionState(session);
      var villageDest = new StageInfoDao.Destination("VillageUnlocked", "Sector01", "WarpGate01");
      invokeUseCrossStageLink(handler, session, "StageB", "Sector01", "WarpGate01", villageDest);
      drainOpcodes(channel);

      check(session.villageEntry(), "village cross-stage sets villageEntry=true");
      check(session.combatPlayerHp() == -1.0, "village cross-stage resets combatPlayerHp=-1.0");
      check(session.combatHits() == 0, "village cross-stage resets combatHits=0");
      check(readStaticMap(Class.forName("org.jfzr.handler.StageLifecycleRouter"), "RUN_START_NANOS").get(session) == null,
          "village cross-stage removes RUN_START_NANOS entry");
      check(readStaticMap(DungeonEntry.class, "RECEIPTS").get(session) == null,
          "village cross-stage clears DungeonEntry receipt");
      invokeClearEntryInProgress(session);
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void testSendFailureTriggersCleanupAndReleasesLock(
      GameHandler handler, GameContext ctx, Database db) throws Exception {
    EmbeddedChannel failingChannel = new EmbeddedChannel() {
      @Override
      public ChannelFuture writeAndFlush(Object msg) {
        if (msg instanceof ByteBuf buf && buf.refCnt() > 0) {
          buf.release();
        }
        throw new RuntimeException("injected_send_failure");
      }
    };
    try {
      Session session = newSelectedSession(ctx, failingChannel, 1L, "send-fail-1");
      session.currentStage("StageA");
      session.combatSector("Sector01");
      session.villageEntry(false);
      StageRoom roomBefore = session.stageRoom();

      var dest = new StageInfoDao.Destination("StageB", "Sector01", "WarpGate01");
      boolean threw = false;
      try {
        invokeUseCrossStageLink(handler, session, "StageA", "Sector01", "WarpGate01", dest);
      } catch (RuntimeException ex) {
        threw = "injected_send_failure".equals(ex.getMessage());
      }
      check(threw, "send failure rethrows RuntimeException");
      check(session.stageRoom() != roomBefore, "cleanupAfterSendFailure retires StageRoom");
      check(!failingChannel.isOpen(), "cleanupAfterSendFailure closes channel");
      check(!invokeIsEntryInProgress(session), "send failure releases ENTRY_IN_PROGRESS in finally");
    } finally {
      failingChannel.finishAndReleaseAll();
    }
  }

  private static void testVillageReturnPartialFailureRollsBackAtomically(
      GameHandler handler, GameContext ctx, Database db) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("DELETE FROM character_warp_transition WHERE character_id=1");
      st.execute("UPDATE character_progress SET current_village='VillageOld', enter_count=2, tutorial_done=0 WHERE character_id=1");
      st.execute(
          "CREATE TRIGGER trg_l138_progress_fail BEFORE UPDATE ON character_progress "
              + "BEGIN SELECT RAISE(ABORT, 'injected_progress_fail'); END");
    }
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session session = newSelectedSession(ctx, channel, 1L, "village-txn-1");
      session.currentStage("StageB");
      session.combatSector("Sector01");
      session.villageEntry(false);
      var villageDest = new StageInfoDao.Destination("VillageUnlocked", "Sector01", "WarpGate01");

      invokeUseCrossStageLink(handler, session, "StageB", "Sector01", "WarpGate01", villageDest);

      check(warpTransitionCountForChar(db, 1L) == 0,
          "step-2 failure rolls back step-1 character_warp_transition");
      check("VillageOld".equals(queryString(db, "SELECT current_village FROM character_progress WHERE character_id=1")),
          "step-2 failure keeps current_village unchanged");
      check(queryInt(db, "SELECT enter_count FROM character_progress WHERE character_id=1") == 2,
          "step-2 failure keeps enter_count unchanged");
      check(queryInt(db, "SELECT tutorial_done FROM character_progress WHERE character_id=1") == 0,
          "step-2 failure keeps tutorial_done=0");
      check("StageB".equals(session.currentStage()) && !session.villageEntry(),
          "step-2 failure keeps memory session in old dungeon");
      check(drainOpcodes(channel).isEmpty(), "step-2 failure emits no packets");
      check(!invokeIsEntryInProgress(session), "step-2 failure releases ENTRY_IN_PROGRESS");

      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute("DROP TRIGGER IF EXISTS trg_l138_progress_fail");
      }

      invokeUseCrossStageLink(handler, session, "StageB", "Sector01", "WarpGate01", villageDest);
      check(warpTransitionCountForChar(db, 1L) == 1, "retry commits character_warp_transition");
      check("VillageUnlocked".equals(queryString(db, "SELECT current_village FROM character_progress WHERE character_id=1")),
          "retry updates current_village");
      check(queryInt(db, "SELECT enter_count FROM character_progress WHERE character_id=1") == 3,
          "retry increments enter_count");
      check(queryInt(db, "SELECT tutorial_done FROM character_progress WHERE character_id=1") == 0,
          "retry preserves tutorial_done=0");
      check("VillageUnlocked".equals(session.currentStage()) && session.villageEntry(),
          "retry transitions session to village");
      drainOpcodes(channel);
      invokeClearEntryInProgress(session);
    } finally {
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute("DROP TRIGGER IF EXISTS trg_l138_progress_fail");
      }
      channel.finishAndReleaseAll();
    }
  }

  @SuppressWarnings("unchecked")
  private static void polluteSessionState(Session session) throws Exception {
    session.combatPlayerHp(88.5);
    session.combatHits(17);
    session.monsterDeathOpenedDoor(true);
    session.pendingSpawnBodies(List.of(new byte[] {1, 2, 3}));
    session.pendingReopenGate("Sector01");
    session.changeSectorLoadEndSent(true);
    session.clearedSectors().add("StageA/Sector01");
    session.nextStageEntry(true);

    Class<?> receiptClass = Class.forName("org.jfzr.game.DungeonEntry$EntryReceipt");
    Constructor<?> receiptCtor = receiptClass.getDeclaredConstructor(int.class, String.class, DungeonEntry.Consumption.class);
    receiptCtor.setAccessible(true);
    Object fakeReceipt = receiptCtor.newInstance(
        session.characterId(), "StageA", new DungeonEntry.Consumption(false, false, 0, "", false, false));
    ((Map<Object, Object>) readStaticMap(DungeonEntry.class, "RECEIPTS")).put(session, fakeReceipt);

    Class<?> loadedMarkClass = Class.forName("org.jfzr.handler.StageLoadRouter$LoadedMark");
    Constructor<?> markCtor = loadedMarkClass.getDeclaredConstructor(int.class, String.class, String.class, String.class, long.class);
    markCtor.setAccessible(true);
    Object fakeMark = markCtor.newInstance(session.characterId(), "stale-run-a", "StageA", "Sector01", 1L);
    ((Map<Object, Object>) readStaticMap(Class.forName("org.jfzr.handler.StageLoadRouter"), "LOADED_MARKS")).put(session, fakeMark);

    Class<?> shownClass = Class.forName("org.jfzr.economy.RebuyWire$Shown");
    Constructor<?> shownCtor = shownClass.getDeclaredConstructor(int.class, String.class, List.class);
    shownCtor.setAccessible(true);
    Object fakeShown = shownCtor.newInstance(session.characterId(), "VendorA", List.of(101L));
    ((Map<Object, Object>) readStaticMap(RebuyWire.class, "VIEW")).put(session, fakeShown);
  }

  private static void invokeUseCrossStageLink(
      GameHandler handler, Session session, String fromStage, String fromSector,
      String fromGate, StageInfoDao.Destination dest) throws Exception {
    Class<?> cls = Class.forName("org.jfzr.handler.CrossStageTransfer");
    Method m = cls.getDeclaredMethod(
        "useCrossStageLink", GameHandler.class, Session.class,
        String.class, String.class, String.class, StageInfoDao.Destination.class);
    m.setAccessible(true);
    try {
      m.invoke(null, handler, session, fromStage, fromSector, fromGate, dest);
    } catch (InvocationTargetException ex) {
      if (ex.getCause() instanceof RuntimeException runtime) {
        throw runtime;
      }
      throw ex;
    }
  }

  private static void invokeOnChangeSector(GameHandler handler, Session session, Packet packet) throws Exception {
    Class<?> cls = Class.forName("org.jfzr.handler.StageSectorRouter");
    Method m = cls.getDeclaredMethod("onChangeSector", GameHandler.class, Session.class, Packet.class);
    m.setAccessible(true);
    m.invoke(null, handler, session, packet);
  }

  private static boolean invokeIsEntryInProgress(Session session) throws Exception {
    Class<?> cls = Class.forName("org.jfzr.handler.StageLifecycleRouter");
    Method m = cls.getDeclaredMethod("isEntryInProgress", Session.class);
    m.setAccessible(true);
    return (boolean) m.invoke(null, session);
  }

  private static void invokeClearEntryInProgress(Session session) throws Exception {
    Class<?> cls = Class.forName("org.jfzr.handler.StageLifecycleRouter");
    Method m = cls.getDeclaredMethod("clearEntryInProgress", Session.class);
    m.setAccessible(true);
    m.invoke(null, session);
  }

  private static Long invokeRunStartNanos(Session session, String runId) throws Exception {
    Class<?> cls = Class.forName("org.jfzr.handler.StageLifecycleRouter");
    Method m = cls.getDeclaredMethod("runStartNanos", Session.class, String.class);
    m.setAccessible(true);
    return (Long) m.invoke(null, session, runId);
  }

  private static Map<?, ?> readStaticMap(Class<?> owner, String fieldName) throws Exception {
    Field f = owner.getDeclaredField(fieldName);
    f.setAccessible(true);
    return (Map<?, ?>) f.get(null);
  }

  private static Packet buildChangeSectorPacket(String gateName) {
    byte[] utf16 = (gateName + "\0").getBytes(StandardCharsets.UTF_16LE);
    int units = gateName.length() + 1;
    byte[] body = new byte[2 + utf16.length + 3];
    ByteBuffer buf = ByteBuffer.wrap(body).order(ByteOrder.LITTLE_ENDIAN);
    buf.putShort((short) units);
    buf.put(utf16);
    buf.put((byte) 0);
    int checksum = nativeChecksum(0xD753, body);
    body[body.length - 2] = (byte) ((checksum >>> 8) & 0xFF);
    body[body.length - 1] = (byte) (checksum & 0xFF);
    return new Packet(0xD753, body);
  }

  private static int nativeChecksum(int opcode, byte[] body) {
    int[] table = new int[256];
    for (int i = 0; i < 256; i++) {
      int v = i << 8;
      for (int b = 0; b < 8; b++) {
        v = ((v << 1) ^ ((v & 0x8000) != 0 ? 0x8005 : 0)) & 0xFFFF;
      }
      table[i] = v;
    }
    int total = FrameCodec.HEADER_LEN + body.length;
    int stream = FrameCodec.HASH_NETSTREAM;
    int value = 0;
    int[] prefix = {total & 0xFF, (total >>> 8) & 0xFF, stream & 0xFF, (stream >>> 8) & 0xFF, opcode & 0xFF, (opcode >>> 8) & 0xFF};
    for (int p : prefix) {
      value = ((value << 8) & 0xFFFF) ^ table[(value >>> 8) ^ (p & 0xFF)];
    }
    for (int i = 0; i < body.length - 2; i++) {
      value = ((value << 8) & 0xFFFF) ^ table[(value >>> 8) ^ (body[i] & 0xFF)];
    }
    return value;
  }

  private static Session newSelectedSession(GameContext ctx, EmbeddedChannel channel, long charId, String id) {
    Session session = new Session(id, channel, Stage.GAME);
    session.account("guardUser");
    session.accountId(1L);
    ctx.sessions().claimAccountOwnership(session);
    var role = ctx.characters().findById(charId);
    check(role != null, "seeded character exists");
    session.selectCharacter(role);
    session.playerSerial(1001);
    session.dungeonDifficulty(1);
    return session;
  }

  private static void seedTempDb(Database db) throws Exception {
    db.applySchema();
    try (Connection c = db.open(); Statement s = c.createStatement()) {
      s.execute("ALTER TABLE character_progress ADD COLUMN tutorial_end_at TEXT");
      s.execute("CREATE TABLE IF NOT EXISTS StageInfo(row_id INTEGER PRIMARY KEY, Id TEXT, StageType TEXT, StartingSectorId TEXT, StartingPosition TEXT, StartingRectangle TEXT, ClearExp TEXT, ClearGold TEXT, Level TEXT, IsStageLevelByPlayer TEXT, RandomSector_Enable TEXT, MaxDailyPlayCount TEXT, MinimumLevelToGetLicense TEXT, OpenAllDifficultiesByLevelUp TEXT, EnterLevelRange TEXT, StageClearRewardRule_Id TEXT, LinkedStageId TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS Sector(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, _ordinal TEXT, Id TEXT, SectorCenterPosition TEXT, SectorPath TEXT, IsBossSector TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS PopInfo(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, _parent_type TEXT, _ordinal TEXT, NpcId TEXT, Position TEXT, Direction TEXT, LocationId TEXT, TeamId TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS FixedNpc(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, _ordinal TEXT, Id TEXT, Position TEXT, Direction TEXT, Scale TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS FixedNpcByQuest(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, _ordinal TEXT, Visible TEXT, QuestId TEXT, QuestType TEXT, MinimumDifficulty TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS WarpGate(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, _ordinal TEXT, Id TEXT, Position TEXT, Direction TEXT, StageId TEXT, SectorId TEXT, WarpGateId TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS WarpGateLinkInfo(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, _ordinal TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS ClassInfo(row_id INTEGER PRIMARY KEY, Id TEXT, ClassType TEXT, DefaultQuest TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS Quest(row_id INTEGER PRIMARY KEY, Id TEXT, Category TEXT, CompleteNpc TEXT, AcceptNpc TEXT, StageIds TEXT, src_file TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS quest_rule_definition(quest_id TEXT PRIMARY KEY, category TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS gameplay_setting(key TEXT PRIMARY KEY, value TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS stage_difficulty_enum(name TEXT PRIMARY KEY, wire_value INTEGER, evidence TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS stage_difficulty_rule(stage_id TEXT, difficulty TEXT, PRIMARY KEY(stage_id, difficulty))");
      s.execute("CREATE TABLE IF NOT EXISTS stage_default_license(class_code TEXT, stage_id TEXT, difficulty TEXT, source TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS quest_stage_license_reward(stage_id TEXT, difficulty TEXT, quest_id TEXT, event TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS character_stage_license(character_id INTEGER, stage_id TEXT, difficulty TEXT, oid INTEGER, license_type INTEGER, source TEXT, PRIMARY KEY(character_id, stage_id, difficulty))");
      s.execute("CREATE TABLE IF NOT EXISTS character_dungeon_entry(id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER, stage_id TEXT, difficulty TEXT, origin_village TEXT, origin_sector TEXT, origin_x REAL, origin_y REAL, origin_z REAL, entered_at INTEGER)");
      s.execute("CREATE TABLE IF NOT EXISTS character_quest(character_id INTEGER, quest_id TEXT, state TEXT, on_notice INTEGER DEFAULT 0, notice_order INTEGER, PRIMARY KEY(character_id, quest_id))");
      s.execute("CREATE TABLE IF NOT EXISTS character_quest_history(character_id INTEGER, quest_id TEXT, completed_at INTEGER, submitted_at INTEGER, archived_at INTEGER, PRIMARY KEY(character_id, quest_id))");
      s.execute("CREATE TABLE IF NOT EXISTS character_quest_title(character_id INTEGER, oid INTEGER, title_id TEXT, source_quest TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS character_quest_permanent_stat(character_id INTEGER, status_key TEXT, value INTEGER)");
      s.execute("CREATE TABLE IF NOT EXISTS character_quest_equip_unlock(character_id INTEGER, equip_part TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS quest_equip_part_enum(name TEXT PRIMARY KEY, wire_value INTEGER)");
      s.execute("CREATE TABLE IF NOT EXISTS sector_frame_segment(stage_id TEXT, sector_id TEXT, phase TEXT, start_frame INTEGER, end_frame INTEGER)");
      s.execute("CREATE TABLE IF NOT EXISTS stage_frame_segment(stage_id TEXT, phase TEXT, start_frame INTEGER, end_frame INTEGER)");
      s.execute("CREATE TABLE IF NOT EXISTS role_protocol_scene_rule(key TEXT PRIMARY KEY, value TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS character_equipment(character_id INTEGER, slot TEXT, item_id TEXT, enhance INTEGER DEFAULT 0, PRIMARY KEY(character_id, slot))");
      s.execute("CREATE TABLE IF NOT EXISTS fatigue_rule(id INTEGER PRIMARY KEY, base_max INTEGER NOT NULL)");
      s.execute("INSERT OR IGNORE INTO fatigue_rule(id, base_max) VALUES(1, 70)");
      s.execute("CREATE TABLE IF NOT EXISTS character_fatigue(character_id INTEGER PRIMARY KEY, business_day TEXT NOT NULL, base_spent INTEGER NOT NULL DEFAULT 0, membership_spent INTEGER NOT NULL DEFAULT 0)");

      s.execute("INSERT OR IGNORE INTO gameplay_setting VALUES('default_village','VillageUnlocked'),('warp_spawn_margin','1.0'),('stage_license.level_unlock','false')");
      s.execute("INSERT OR IGNORE INTO stage_difficulty_enum VALUES('NORMAL',1,'test'),('CHALLENGE',2,'test')");
      s.execute("INSERT OR IGNORE INTO ClassInfo VALUES(1,'WARRIOR','1','')");
      s.execute("INSERT OR IGNORE INTO StageInfo VALUES(1,'StageA','STAGE','Sector01','(0,0)','(0,0,4,4)','100','100','5','false','false','0','1','false','(1,60)','','')");
      s.execute("INSERT OR IGNORE INTO StageInfo VALUES(2,'StageB','STAGE','Sector01','(1,2)','(0,0,4,4)','100','100','5','false','false','0','1','false','(1,60)','','')");
      s.execute("INSERT OR IGNORE INTO StageInfo VALUES(3,'VillageUnlocked','VILLAGE','Sector01','(3,4)','(0,0,8,8)','0','0','1','false','false','0','1','false','','','')");
      for (int i = 1; i <= 3; i++) {
        s.execute("INSERT OR IGNORE INTO Sector VALUES(" + i + ",'StageInfo','" + i + "','0','Sector01','(0,0,0)','sector_" + i + "','false')");
      }
      s.execute("INSERT OR IGNORE INTO PopInfo VALUES(1,'Sector','1','Apple::Sdb::Sector','0','TestGoblin','(2,0,2)','(0,0,1)','','1')");
      s.execute("INSERT OR IGNORE INTO PopInfo VALUES(2,'Sector','2','Apple::Sdb::Sector','0','TestGoblin','(2,0,2)','(0,0,1)','','1')");
      s.execute("INSERT OR IGNORE INTO WarpGateLinkInfo VALUES(1,'StageInfo','1','0')");
      s.execute("INSERT OR IGNORE INTO WarpGate VALUES(1,'WarpGateLinkInfo','1','0','WarpGate01','(0,0,0)','(0,0,1)','StageA','Sector01','WarpGate01')");
      s.execute("INSERT OR IGNORE INTO WarpGate VALUES(2,'WarpGateLinkInfo','1','1','WarpGate01','(1,0,2)','(0,0,1)','StageB','Sector01','WarpGate01')");
      s.execute("INSERT OR IGNORE INTO WarpGate VALUES(11,'Sector','1','0','WarpGate01','(0,0,0)','(0,0,1)','StageA','Sector01','WarpGate01')");
      s.execute("INSERT OR IGNORE INTO WarpGate VALUES(12,'Sector','2','0','WarpGate01','(1,0,2)','(0,0,1)','StageB','Sector01','WarpGate01')");
      s.execute("INSERT OR IGNORE INTO WarpGate VALUES(13,'Sector','3','0','WarpGate01','(3,0,4)','(0,0,1)','VillageUnlocked','Sector01','WarpGate01')");
      s.execute("INSERT OR IGNORE INTO stage_difficulty_rule VALUES('StageA','NORMAL'),('StageB','NORMAL')");
      s.execute("INSERT OR IGNORE INTO account(id,login,password_hash,cash_point) VALUES(1,'guardUser','x',0)");
      s.execute("INSERT OR IGNORE INTO game_character(id,account_id,slot_index,name,class_id,level,exp,gold) VALUES(1,1,0,'HeroGuard',1,5,0,100)");
      s.execute("INSERT OR IGNORE INTO character_progress(character_id,enter_count,tutorial_done,current_village) VALUES(1,1,0,'VillageUnlocked')");
      s.execute("INSERT OR IGNORE INTO character_stage_license VALUES(1,'StageA','NORMAL',1,0,'TEST')");
      s.execute("INSERT OR IGNORE INTO character_stage_license VALUES(1,'StageB','NORMAL',2,0,'TEST')");
    }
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
    Constructor<GameContext> ctor = GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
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
        byte[] bytes = new byte[buf.readableBytes()];
        buf.readBytes(bytes);
        for (int offset = 0; offset + 6 <= bytes.length; ) {
          int length = (bytes[offset] & 255) | ((bytes[offset + 1] & 255) << 8);
          if (length < 6 || length > bytes.length - offset) {
            break;
          }
          opcodes.add((bytes[offset + 4] & 255) | ((bytes[offset + 5] & 255) << 8));
          offset += length;
        }
      } finally {
        buf.release();
      }
    }
    return opcodes;
  }

  private static int entryCount(Database db, long charId) throws Exception {
    return queryInt(db, "SELECT COUNT(*) FROM character_dungeon_entry WHERE character_id=" + charId);
  }

  private static int warpTransitionCount(Database db) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery("SELECT 1 FROM sqlite_master WHERE type='table' AND name='character_warp_transition'")) {
      if (!rs.next()) {
        return 0;
      }
    }
    return queryInt(db, "SELECT COUNT(*) FROM character_warp_transition");
  }

  private static int warpTransitionCountForChar(Database db, long charId) throws Exception {
    return queryInt(db, "SELECT COUNT(*) FROM character_warp_transition WHERE character_id=" + charId);
  }

  private static int queryInt(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(sql)) {
      return rs.next() ? rs.getInt(1) : 0;
    }
  }

  private static String queryString(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(sql)) {
      return rs.next() ? rs.getString(1) : null;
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
    Files.writeString(
        stageDir.resolve("StageA.xml"),
        "<allm><Stage><item type=\"Apple::Sdb::StageInfo\">"
            + "<Id value=\"StageA\"/><StageType value=\"Normal\"/>"
            + "<StartingSectorId value=\"Sector01\"/><StartingPosition value=\"(0,0)\"/>"
            + "<Level value=\"5\"/><Sectors><item type=\"Apple::Sdb::Sector\">"
            + "<Id value=\"Sector01\"/><SectorPath value=\"/Test/S1\"/>"
            + "<SectorCenterPosition value=\"(0,0,0)\"/><IsBossSector value=\"false\"/>"
            + "</item></Sectors></item></Stage></allm>\n");
    Files.writeString(
        root.resolve("Common/Database/StageList.xml"),
        "<allm><StageList><item type=\"resource\" value=\"/Database/Stage/StageA.xml\"/></StageList></allm>\n");
  }

  private static void deleteTempDir(Path dir) throws Exception {
    if (dir == null || !Files.exists(dir)) {
      return;
    }
    try (var walk = Files.walk(dir)) {
      walk.sorted(java.util.Comparator.reverseOrder()).forEach(path -> {
        try {
          Files.deleteIfExists(path);
        } catch (java.io.IOException ex) {
          throw new java.io.UncheckedIOException(ex);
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
