// 【模块职责】验证退回选角、重拉列表、直接切角、删角驱逐与断线五条路径的统一角色解绑契约。
// 【上游入口与下游输出】使用隔离临时 SQLite 库与 EmbeddedChannel 构造真实 GameContext 与 GameHandler。
// 【线程模型与不变量】所有测试在临时目录执行，绝不读取或修改真实存档，结束后清理临时文件与静态缓存。
// 【安全修改指南（供人类与轻量 AI 阅读）】新增角色生命周期退出点时在此补充离队、战斗缓存与跨角污染断言。

package org.jfzr.handler;

import io.netty.bootstrap.Bootstrap;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.channel.local.LocalAddress;
import io.netty.channel.local.LocalChannel;
import io.netty.channel.local.LocalIoHandler;
import io.netty.channel.local.LocalServerChannel;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Map;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.CharacterProgressDao;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.P12CombatReports;
import org.jfzr.feature.P12ProgressionMiscService;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.pvp.PvpMatchService;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;
import org.jfzr.session.StageRoom;
import org.jfzr.world.stage.StageGraph;
import org.jfzr.world.stage.StageWaveRuntime;

public final class CharacterUnbindAndDeleteRegression {
  private static final String LOGIN = "unbind_tester";
  private static int checks;

  private CharacterUnbindAndDeleteRegression() {}

  private static void check(boolean condition, String label) {
    checks++;
    if (!condition) {
      throw new AssertionError("CharacterUnbindAndDeleteRegression failed: " + label);
    }
  }

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("character-unbind-regression-");
    Path dbPath = tempDir.resolve("unbind.db");
    System.setProperty("jfzr.db.path", dbPath.toString());
    System.setProperty("jfzr.resource.root", Path.of("resource-minimal").toAbsolutePath().toString());
    System.setProperty("jfzr.resourceRoot", Path.of("resource-minimal").toAbsolutePath().toString());
    System.setProperty("jfzr.frame.mode", "framed");

    try (GameContext ctx = openIsolatedContext(dbPath)) {
      ctx.accounts().findOrCreate(LOGIN, "hash");
      CharacterDao.Character charA =
          ctx.characters().create(LOGIN, 0, "AlphaHero", 1, 10, null, null);
      CharacterDao.Character charB =
          ctx.characters().create(LOGIN, 1, "BetaHero", 1, 12, null, null);
      CharacterDao.Character charC =
          ctx.characters().create(LOGIN, 2, "GammaHero", 1, 15, null, null);
      check(charA != null && charB != null && charC != null, "seed characters created");
      ctx.progress().recordVillageEnter(charA.id(), "Village_Initial");
      ctx.progress().recordVillageEnter(charB.id(), "Village_Initial");
      ctx.progress().recordVillageEnter(charC.id(), "Village_Initial");

      GameHandler game = new GameHandler(ctx);
      testReturnToSelectCleanup(ctx, game, charA);
      testListPlayersCleanup(ctx, game, charA);
      testDirectCharacterSwitch(ctx, game, charA, charB);
      testDeleteCleanupAndConcurrentEviction(ctx, game, charA);
      testCrossEventLoopDeleteRetiresWaves(ctx, game, charC);
      testConcurrentD102AndUnbindActiveCharacter(ctx, game, charA);
      testDisconnectCleanupAndIdempotence(ctx, game, charB);
    } finally {
      deleteTree(tempDir);
    }
    System.out.println("CHARACTER_UNBIND_DELETE_OK checks=" + checks);
  }

  private static GameContext openIsolatedContext(Path dbPath) throws Exception {
    ServerConfig config = ServerConfig.load();
    org.jfzr.data.Database db = new org.jfzr.data.Database(dbPath.toString(), config.soloBalance());
    db.applySchema();
    org.jfzr.data.EquipmentMigration.apply(db, config.resourceRoot());
    try (java.sql.Connection conn = db.open();
        java.sql.Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE IF NOT EXISTS StageInfo(row_id INTEGER PRIMARY KEY, Id TEXT)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS Sector(row_id INTEGER PRIMARY KEY, Id TEXT,"
              + " _parent_table TEXT, _parent_row_id TEXT, _ordinal INTEGER)");
      st.execute("INSERT OR IGNORE INTO StageInfo(row_id, Id) VALUES(1, 'S1')");
      st.execute(
          "INSERT OR IGNORE INTO Sector(row_id, Id, _parent_table, _parent_row_id, _ordinal)"
              + " VALUES(1, 'Sec1', 'StageInfo', '1', 0)");
      st.execute("ALTER TABLE character_progress ADD COLUMN tutorial_end_at TEXT");
      st.execute("ALTER TABLE account ADD COLUMN bound_cash_point INTEGER NOT NULL DEFAULT 0");
    }
    var ctor = GameContext.class.getDeclaredConstructor(ServerConfig.class, org.jfzr.data.Database.class);
    ctor.setAccessible(true);
    return ctor.newInstance(config, db);
  }

  private static Session newBoundSession(GameContext ctx, String id, Channel channel) {
    Session session = new Session(id, channel, Stage.GAME);
    session.account(LOGIN);
    ctx.sessions().add(session);
    ctx.sessions().claimAccountOwnership(session);
    return session;
  }

  private static void testReturnToSelectCleanup(
      GameContext ctx, GameHandler game, CharacterDao.Character charA) throws Exception {
    EmbeddedChannel ch = new EmbeddedChannel();
    Session session = newBoundSession(ctx, "s-return", ch);
    try {
      session.selectCharacter(charA);
      session.currentStage("Village_ReturnTest");
      session.combatSector("Sec1");
      session.villageEntry(true);
      StageWarpPresence.store(
          ctx.database(),
          session,
          new StageSectorRouter.WarpGateState(
              charA.id(), "Village_ReturnTest", "Sec1", "WarpGate1", true, "eff", 1L));
      check(
          StageWarpPresence.active(charA.id(), "Village_ReturnTest", "Sec1") != null,
          "warp presence active before 53506");
      game.partyService.createParty(session, "P1", "R1", 1, "S1", 1, 4, "", true);
      seedOnlineModes(ctx, charA, 101);
      P12CombatReports.ActorReportState report = P12CombatReports.stateOf(session);
      report.dead = true;
      report.deadlyGauge = 77;

      boolean threw = false;
      try {
        org.jfzr.game.SessionSelectionSync.onPacket(
            ctx, session, new Packet(OpcodeCatalog.OP_GATEWAY_SELECTION_D102, new byte[] {1, 2}));
      } catch (IllegalArgumentException expected) {
        threw = true;
      }
      check(threw, "malformed 53506 throws IllegalArgumentException");
      game.onPacket(session, new Packet(OpcodeCatalog.OP_GATEWAY_SELECTION_D102, new byte[] {1, 2}));
      check(session.characterId() == charA.id(), "malformed 53506 does not unbind character");
      check(!game.partyService.memberIdsOf((int) charA.id()).isEmpty(), "malformed 53506 keeps party");

      game.onPacket(session, new Packet(OpcodeCatalog.OP_GATEWAY_SELECTION_D102, new byte[0]));
      check(game.partyService.memberIdsOf((int) charA.id()).isEmpty(), "53506 leaves party");
      assertOnlineModesCleared(ctx, (int) charA.id(), "53506");
      check(
          StageWarpPresence.active(charA.id(), "Village_ReturnTest", "Sec1") == null,
          "53506 forgets StageWarpPresence");
      check(session.characterId() == -1, "53506 resets characterId");
      check(session.currentStage() == null, "53506 resets currentStage");
      check(!session.villageEntry(), "53506 resets villageEntry");

      CharacterProgressDao.Progress saved = ctx.progress().find(charA.id());
      check(saved != null && "Village_ReturnTest".equals(saved.currentVillage()),
          "53506 persists village exit");

      P12CombatReports.ActorReportState fresh = P12CombatReports.stateOf(session);
      check(fresh != report && !fresh.dead && fresh.deadlyGauge == 0,
          "53506 clears P12CombatReports state");
      P12CombatReports.clearState(session);
    } finally {
      ctx.sessions().remove(session);
      ch.finishAndReleaseAll();
    }
  }

  private static void testListPlayersCleanup(
      GameContext ctx, GameHandler game, CharacterDao.Character charA) throws Exception {
    EmbeddedChannel ch = new EmbeddedChannel();
    Session session = newBoundSession(ctx, "s-list", ch);
    try {
      session.selectCharacter(charA);
      session.currentStage("Stage_ListTest");
      session.combatSector("Sector_ListTest");
      session.combatPlayerHp(42.0);
      game.partyService.createParty(session, "P2", "R1", 1, "S1", 1, 4, "", true);
      seedOnlineModes(ctx, charA, 102);
      P12CombatReports.stateOf(session).dead = true;

      game.onPacket(session, new Packet(OpcodeCatalog.OP_LIST_PLAYERS, new byte[0]));
      check(game.partyService.memberIdsOf((int) charA.id()).isEmpty(), "58300 leaves party");
      assertOnlineModesCleared(ctx, (int) charA.id(), "58300");
      check(session.characterId() == -1, "58300 resets characterId");
      check(session.currentStage() == null, "58300 resets currentStage");
      check(session.combatSector() == null, "58300 resets combatSector");
      check(session.combatPlayerHp() == -1.0, "58300 resets combatPlayerHp");
      check(!P12CombatReports.stateOf(session).dead, "58300 clears P12CombatReports state");
      check(!ch.outboundMessages().isEmpty(), "58300 emits role list frames");
      P12CombatReports.clearState(session);
    } finally {
      ctx.sessions().remove(session);
      ch.finishAndReleaseAll();
    }
  }

  private static void testDirectCharacterSwitch(
      GameContext ctx, GameHandler game, CharacterDao.Character charA, CharacterDao.Character charB)
      throws Exception {
    EmbeddedChannel ch = new EmbeddedChannel();
    Session session = newBoundSession(ctx, "s-switch", ch);
    ctx.sessions().claimAccountOwnership(session);
    try {
      session.selectCharacter(charA);
      session.combatPlayerMp(13.5);
      session.currentStage("stage_a");
      session.combatSector("sec_a");
      session.villageEntry(true);
      session.combatPlayerHp(50.0);
      session.playerSerial(77);
      session.identityFrameSent(true);
      session.clearedSectors().add("sec_a");
      game.partyService.createParty(session, "P3", "R1", 1, "S1", 1, 4, "", true);
      seedOnlineModes(ctx, charA, 103);
      P12CombatReports.stateOf(session).deadlyGauge = 88;

      game.onPacket(
          session, new Packet(OpcodeCatalog.OP_SELECT_PLAYER, RoleListBuilder.wstr(charB.name())));
      check(game.partyService.memberIdsOf((int) charA.id()).isEmpty(), "direct switch leaves party");
      assertOnlineModesCleared(ctx, (int) charA.id(), "direct switch");
      check(session.characterId() == charB.id(), "direct switch binds charB");
      check(session.currentStage() == null, "direct switch clears currentStage");
      check(session.combatSector() == null, "direct switch clears combatSector");
      check(!session.villageEntry(), "direct switch clears villageEntry");
      check(session.combatPlayerHp() == -1.0, "direct switch clears combatPlayerHp");
      check(session.playerSerial() == 0, "direct switch clears playerSerial");
      check(!session.identityFrameSent(), "direct switch clears identityFrameSent");
      check(session.clearedSectors().isEmpty(), "direct switch clears clearedSectors");
      check(P12CombatReports.stateOf(session).deadlyGauge == 0, "direct switch clears combat state");

      session.combatPlayerMp(4.0);
      game.onPacket(
          session, new Packet(OpcodeCatalog.OP_SELECT_PLAYER, RoleListBuilder.wstr(charA.name())));
      check(session.characterId() == charA.id(), "switch back binds charA");
      check(session.combatPlayerMp() == 13.5, "A->B->A preserves roleMana memory");
      P12CombatReports.clearState(session);
    } finally {
      ctx.sessions().remove(session);
      ch.finishAndReleaseAll();
    }
  }

  private static void testDeleteCleanupAndConcurrentEviction(
      GameContext ctx, GameHandler game, CharacterDao.Character charA) throws Exception {
    EmbeddedChannel ch1 = new EmbeddedChannel();
    EmbeddedChannel ch2 = new EmbeddedChannel();
    Session session1 = newBoundSession(ctx, "s-del-1", ch1);
    Session session2 = newBoundSession(ctx, "s-del-2", ch2);
    ctx.sessions().claimAccountOwnership(session1);
    try {
      session1.selectCharacter(charA);
      session2.selectCharacter(charA);
      game.partyService.createParty(session2, "P4", "R1", 1, "S1", 1, 4, "", true);
      seedOnlineModes(ctx, charA, 104);
      P12CombatReports.stateOf(session1).dead = true;
      P12CombatReports.stateOf(session2).dead = true;

      game.onPacket(
          session1, new Packet(OpcodeCatalog.OP_DELETE_PLAYER, RoleListBuilder.wstr(charA.name())));
      check(ctx.characters().isDeletePending(LOGIN, charA.name()), "delete marks 72h pending");
      check(session1.characterId() == -1, "delete unbinds same session");
      check(session1.equipmentSnapshot() == null, "delete clears same session equipmentSnapshot");
      check(!P12CombatReports.stateOf(session1).dead, "delete clears same session combat state");
      check(session2.characterId() == -1, "delete unbinds concurrent session");
      check(session2.isRevoked(), "delete revokes concurrent session");
      check(!ch2.isOpen(), "delete closes concurrent channel");
      check(game.partyService.memberIdsOf((int) charA.id()).isEmpty(), "delete removes party member");
      assertOnlineModesCleared(ctx, (int) charA.id(), "delete");
      check(!P12CombatReports.stateOf(session2).dead, "delete clears concurrent combat state");
      ch1.outboundMessages().clear();
      SessionGatewayRouter.finishRoleList(game, session1);
      check(session1.equipmentSnapshot() == null, "finishRoleList keeps null equipmentSnapshot");
      check(!ch1.outboundMessages().isEmpty(), "finishRoleList emits dynamic login tail");
      P12CombatReports.clearState(session1);
      P12CombatReports.clearState(session2);
    } finally {
      ctx.sessions().remove(session1);
      ctx.sessions().remove(session2);
      ch1.finishAndReleaseAll();
      ch2.finishAndReleaseAll();
    }
  }

  private static void testDisconnectCleanupAndIdempotence(
      GameContext ctx, GameHandler game, CharacterDao.Character charB) throws Exception {
    EmbeddedChannel ch = new EmbeddedChannel();
    Session session = newBoundSession(ctx, "s-dc", ch);
    ctx.sessions().claimAccountOwnership(session);
    try {
      session.selectCharacter(charB);
      session.currentStage("Village_Disconnect");
      session.villageEntry(true);
      game.partyService.createParty(session, "P5", "R1", 1, "S1", 1, 4, "", true);
      seedOnlineModes(ctx, charB, 105);
      P12CombatReports.ActorReportState report = P12CombatReports.stateOf(session);
      report.dead = true;

      game.onDisconnect(session);
      check(game.partyService.memberIdsOf((int) charB.id()).isEmpty(), "disconnect leaves party");
      assertOnlineModesCleared(ctx, (int) charB.id(), "disconnect");
      P12CombatReports.ActorReportState fresh = P12CombatReports.stateOf(session);
      check(fresh != report && !fresh.dead, "disconnect clears P12CombatReports state");
      CharacterProgressDao.Progress saved = ctx.progress().find(charB.id());
      check(saved != null && "Village_Disconnect".equals(saved.currentVillage()),
          "disconnect persists village exit");

      game.onDisconnect(session);
      game.onDisconnect(null);
      P12CombatReports.clearState(session);
    } finally {
      ctx.sessions().remove(session);
      ch.finishAndReleaseAll();
    }
  }

  private static void testConcurrentD102AndUnbindActiveCharacter(
      GameContext ctx, GameHandler game, CharacterDao.Character charA) throws Exception {
    for (int round = 0; round < 40; round++) {
      EmbeddedChannel ch = new EmbeddedChannel();
      Session session = newBoundSession(ctx, "s-d102-race-" + round, ch);
      try {
        session.selectCharacter(charA);
        session.currentStage("Village_Concurrent_" + round);
        session.combatSector("Sec1");
        session.dungeonRunId("run-concurrent-" + round);
        session.villageEntry(true);
        session.playerSelected(true);
        session.combatPlayerMp(25.0);
        session.equipmentListRevisions().put(charA.id(), "rev-" + round);
        session.equipmentListRevisions().put(charA.id() + 100L, "rev-other-" + round);
        P12CombatReports.stateOf(session).dead = true;

        var barrier = new CyclicBarrier(2);
        var failure = new AtomicReference<Throwable>();
        Packet d102 = new Packet(OpcodeCatalog.OP_GATEWAY_SELECTION_D102, new byte[0]);
        Thread t1 =
            new Thread(
                () -> {
                  try {
                    barrier.await(5, TimeUnit.SECONDS);
                    org.jfzr.game.SessionSelectionSync.onPacket(
                        ctx,
                        session,
                        d102,
                        () -> SessionGatewayRouter.detachCharacterRuntime(game, session));
                  } catch (Throwable ex) {
                    failure.compareAndSet(null, ex);
                  }
                });
        Thread t2 =
            new Thread(
                () -> {
                  try {
                    barrier.await(5, TimeUnit.SECONDS);
                    SessionGatewayRouter.unbindActiveCharacter(game, session);
                  } catch (Throwable ex) {
                    failure.compareAndSet(null, ex);
                  }
                });
        t1.start();
        t2.start();
        t1.join(5000L);
        t2.join(5000L);
        check(!t1.isAlive() && !t2.isAlive(), "concurrent 0xD102/unbind threads finished round=" + round);
        if (failure.get() != null) {
          throw new AssertionError("concurrent 0xD102/unbind threw exception round=" + round, failure.get());
        }
        check(session.characterId() == -1, "concurrent 0xD102/unbind resets characterId");
        check(!session.playerSelected(), "concurrent 0xD102/unbind resets playerSelected");
        check(session.currentStage() == null, "concurrent 0xD102/unbind resets currentStage");
        check(session.dungeonRunId() == null, "concurrent 0xD102/unbind resets dungeonRunId");
        check(session.equipmentListRevisions().isEmpty(),
            "concurrent 0xD102/unbind clears equipmentListRevisions without tearing");
        P12CombatReports.clearState(session);
      } finally {
        ctx.sessions().remove(session);
        ch.finishAndReleaseAll();
      }
    }
  }

  private static void testCrossEventLoopDeleteRetiresWaves(
      GameContext ctx, GameHandler game, CharacterDao.Character charC) throws Exception {
    var worker1 = new MultiThreadIoEventLoopGroup(1, LocalIoHandler.newFactory());
    var worker2 = new MultiThreadIoEventLoopGroup(1, LocalIoHandler.newFactory());
    var accepting = new MultiThreadIoEventLoopGroup(1, LocalIoHandler.newFactory());
    var addr = new LocalAddress("unbind-cross-loop-delete");
    Session session1 = null;
    Session session2 = null;
    Channel listener = null;
    Channel ch1 = null;
    Channel ch2 = null;
    try {
      listener =
          new ServerBootstrap()
              .group(accepting)
              .channel(LocalServerChannel.class)
              .childHandler(
                  new ChannelInitializer<LocalChannel>() {
                    @Override
                    protected void initChannel(LocalChannel child) {
                      child.pipeline().addLast(new ChannelInboundHandlerAdapter());
                    }
                  })
              .bind(addr)
              .syncUninterruptibly()
              .channel();
      ch1 = connectLocal(worker1, addr);
      ch2 = connectLocal(worker2, addr);
      session1 = newBoundSession(ctx, "s-xloop-1", ch1);
      session2 = newBoundSession(ctx, "s-xloop-2", ch2);

      Session target = session2;
      Channel targetCh = ch2;
      StageRoom[] oldRoomRef = new StageRoom[1];
      ScheduledFuture<?>[] waveFutureRef = new ScheduledFuture<?>[1];
      targetCh
          .eventLoop()
          .submit(
              () -> {
                target.selectCharacter(charC);
                target.currentStage("Ep01Stage01");
                target.combatSector("Sec1");
                oldRoomRef[0] = target.stageRoom();
                waveFutureRef[0] =
                    targetCh.eventLoop().schedule(() -> {}, 60, TimeUnit.SECONDS);
                putPendingWave(oldRoomRef[0].waves(), new StageGraph.Key(1, 1), waveFutureRef[0]);
              })
          .syncUninterruptibly();
      seedOnlineModes(ctx, charC, 106);

      Session deleter = session1;
      ch1.eventLoop()
          .submit(
              () -> {
                check(!targetCh.eventLoop().inEventLoop(), "delete runs on a different EventLoop");
                ctx.sessions().claimAccountOwnership(deleter);
                game.onPacket(
                    deleter,
                    new Packet(OpcodeCatalog.OP_DELETE_PLAYER, RoleListBuilder.wstr(charC.name())));
                check(target.isRevoked(), "cross-loop delete revokes target immediately");
              })
          .syncUninterruptibly();

      check(targetCh.closeFuture().await(5, TimeUnit.SECONDS), "target channel closed on owner loop");
      targetCh.eventLoop().submit(() -> {}).syncUninterruptibly();

      check(target.characterId() == -1, "cross-loop delete unbinds target on owner loop");
      check(!targetCh.isOpen(), "cross-loop delete closes target channel");
      check(target.stageRoom() != oldRoomRef[0], "cross-loop delete rotates StageRoom");
      check(
          waveFutureRef[0].isCancelled(),
          "cross-loop delete retires StageRoom waves on owner EventLoop");
      assertOnlineModesCleared(ctx, (int) charC.id(), "cross-loop delete");
    } finally {
      if (session1 != null) {
        ctx.sessions().remove(session1);
        P12CombatReports.clearState(session1);
      }
      if (session2 != null) {
        ctx.sessions().remove(session2);
        P12CombatReports.clearState(session2);
      }
      if (ch1 != null) {
        ch1.close().syncUninterruptibly();
      }
      if (ch2 != null) {
        ch2.close().syncUninterruptibly();
      }
      if (listener != null) {
        listener.close().syncUninterruptibly();
      }
      worker1.shutdownGracefully(0, 5, TimeUnit.SECONDS).syncUninterruptibly();
      worker2.shutdownGracefully(0, 5, TimeUnit.SECONDS).syncUninterruptibly();
      accepting.shutdownGracefully(0, 5, TimeUnit.SECONDS).syncUninterruptibly();
    }
  }

  private static Channel connectLocal(MultiThreadIoEventLoopGroup group, LocalAddress address) {
    return new Bootstrap()
        .group(group)
        .channel(LocalChannel.class)
        .handler(new ChannelInboundHandlerAdapter())
        .connect(address)
        .syncUninterruptibly()
        .channel();
  }

  @SuppressWarnings("unchecked")
  private static void putPendingWave(
      StageWaveRuntime waves, StageGraph.Key key, ScheduledFuture<?> future) {
    try {
      Field field = StageWaveRuntime.class.getDeclaredField("pending");
      field.setAccessible(true);
      ((Map<StageGraph.Key, ScheduledFuture<?>>) field.get(waves)).put(key, future);
    } catch (ReflectiveOperationException failure) {
      throw new AssertionError("Failed to seed pending wave task", failure);
    }
  }

  @SuppressWarnings("unchecked")
  private static void seedAutoBattleMemoryState(int characterId, String state) {
    try {
      Field field = P12ProgressionMiscService.class.getDeclaredField("AUTOBATTLE_STATE");
      field.setAccessible(true);
      ((Map<Integer, String>) field.get(null)).put(characterId, state);
    } catch (ReflectiveOperationException failure) {
      throw new AssertionError("Failed to seed AutoBattle memory state", failure);
    }
  }

  private static void seedOnlineModes(
      GameContext ctx, CharacterDao.Character ch, int roomId) throws Exception {
    int characterId = (int) ch.id();
    P12WaveStateDao dao = new P12WaveStateDao(ctx.database(), P12WaveRouter.batchEngineFor(ctx.database()));
    PvpMatchService.QueueMatchResult queued =
        PvpMatchService.enqueue(dao, characterId, ch.name(), "RANKED_1V1");
    check("QUEUED".equals(queued.status()), "seed PvP queue succeeded");
    dao.runAtomic(
        true,
        conn -> {
          try (Statement st = conn.createStatement()) {
            st.execute(
                "CREATE TABLE IF NOT EXISTS p14_auto_room("
                    + "id INTEGER PRIMARY KEY AUTOINCREMENT, title TEXT NOT NULL, stage_id TEXT NOT NULL,"
                    + "owner_id INTEGER NOT NULL UNIQUE, cost INTEGER NOT NULL CHECK(cost=0))");
            st.execute(
                "CREATE TABLE IF NOT EXISTS p14_auto_seat("
                    + "character_id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL,"
                    + "room_id INTEGER NOT NULL REFERENCES p14_auto_room(id) ON DELETE CASCADE,"
                    + "seat INTEGER NOT NULL CHECK(seat IN(0,1)), state TEXT NOT NULL,"
                    + "UNIQUE(room_id,seat), UNIQUE(room_id,account_id))");
            st.execute(
                "CREATE TABLE IF NOT EXISTS p14_auto_card("
                    + "character_id INTEGER NOT NULL REFERENCES p14_auto_seat(character_id) ON DELETE CASCADE,"
                    + "card_id TEXT NOT NULL, pos_x INTEGER NOT NULL, pos_y INTEGER NOT NULL,"
                    + "PRIMARY KEY(character_id,card_id), UNIQUE(character_id,pos_x,pos_y))");
          }
          try (PreparedStatement ps =
              conn.prepareStatement(
                  "INSERT OR REPLACE INTO p14_auto_room(id,title,stage_id,owner_id,cost)"
                      + " VALUES(?,?,?,?,0)")) {
            ps.setInt(1, roomId);
            ps.setString(2, "Duel-" + roomId);
            ps.setString(3, "RgCd01_St01");
            ps.setInt(4, characterId);
            ps.executeUpdate();
          }
          try (PreparedStatement ps =
              conn.prepareStatement(
                  "INSERT OR REPLACE INTO p14_auto_seat(character_id,account_id,room_id,seat,state)"
                      + " VALUES(?,?,?,0,'WAITING')")) {
            ps.setInt(1, characterId);
            ps.setLong(2, ch.accountId());
            ps.setInt(3, roomId);
            ps.executeUpdate();
          }
          return null;
        });
    seedAutoBattleMemoryState(characterId, "LOCKED");
    check(pvpQueueCount(ctx, characterId) == 1, "seeded PvP queue entry exists");
    check(autoSeatCount(ctx, characterId) == 1, "seeded AutoBattle seat exists");
    check(
        "LOCKED".equals(P12ProgressionMiscService.currentAutoBattleState(characterId)),
        "seeded AutoBattle memory state exists");
  }

  private static void assertOnlineModesCleared(
      GameContext ctx, int characterId, String label) throws Exception {
    check(pvpQueueCount(ctx, characterId) == 0, label + " clears PvP queue");
    check(autoSeatCount(ctx, characterId) == 0, label + " clears AutoBattle seat");
    check(
        "IDLE".equals(P12ProgressionMiscService.currentAutoBattleState(characterId)),
        label + " clears AutoBattle memory state");
  }

  private static int pvpQueueCount(GameContext ctx, int characterId) throws Exception {
    return queryCount(ctx, "SELECT count(*) FROM pvp_match_queue WHERE character_id=?", characterId);
  }

  private static int autoSeatCount(GameContext ctx, int characterId) throws Exception {
    return queryCount(ctx, "SELECT count(*) FROM p14_auto_seat WHERE character_id=?", characterId);
  }

  private static int queryCount(GameContext ctx, String sql, int characterId) throws Exception {
    try (Connection conn = ctx.database().open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static void deleteTree(Path root) throws Exception {
    if (!Files.exists(root)) {
      return;
    }
    try (var stream = Files.walk(root)) {
      for (Path path : stream.sorted((a, b) -> b.compareTo(a)).toList()) {
        Files.deleteIfExists(path);
      }
    }
  }
}
