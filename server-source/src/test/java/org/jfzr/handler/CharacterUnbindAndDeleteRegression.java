// 【模块职责】验证退回选角、重拉列表、直接切角、删角驱逐与断线五条路径的统一角色解绑契约。
// 【上游入口与下游输出】使用隔离临时 SQLite 库与 EmbeddedChannel 构造真实 GameContext 与 GameHandler。
// 【线程模型与不变量】所有测试在临时目录执行，绝不读取或修改真实存档，结束后清理临时文件与静态缓存。
// 【安全修改指南（供人类与轻量 AI 阅读）】新增角色生命周期退出点时在此补充离队、战斗缓存与跨角污染断言。

package org.jfzr.handler;

import io.netty.buffer.ByteBuf;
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
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.CharacterProgressDao;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.P12CombatReports;
import org.jfzr.feature.P12ProgressionMiscService;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.ItemHash;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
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
      testSameConnectionSwitchDuringLoadingClearsEntryInProgress();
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

  private static void testSameConnectionSwitchDuringLoadingClearsEntryInProgress()
      throws Exception {
    Path tempDir = Files.createTempDirectory("unbind-entry-lock-");
    Path resources = tempDir.resolve("res");
    Path dbPath = tempDir.resolve("entry-lock.db");
    writeEntryLockResources(resources, "UnbindStage01");

    String prevResDot = System.getProperty("jfzr.resource.root");
    String prevResCamel = System.getProperty("jfzr.resourceRoot");
    String prevLegacy = System.getProperty("jfzr.replay.legacyFallback");
    System.setProperty("jfzr.resource.root", resources.toString());
    System.setProperty("jfzr.resourceRoot", resources.toString());
    System.setProperty("jfzr.replay.legacyFallback", "false");

    ServerConfig config =
        new ServerConfig(
            "127.0.0.1", 23333, 23332, 23331,
            dbPath.toString(), resources.toString(), ServerConfig.FrameMode.FRAMED, 4096,
            "TestWorld", "COMFORTABLE", "127.0.0.1", "INFO",
            false, 65389, false, false, "13", false, 6, 8, 30, 15, false, "",
            SoloBalance.VANILLA);
    Database db = new Database(dbPath.toString(), SoloBalance.VANILLA);
    seedEntryLockDb(db, "UnbindStage01");
    var ctor = GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
    ctor.setAccessible(true);
    try (GameContext ctx = ctor.newInstance(config, db)) {
      GameHandler game = new GameHandler(ctx);
      CharacterDao.Character charA = ctx.characters().findById(1L);
      CharacterDao.Character charB = ctx.characters().findById(2L);
      check(charA != null && charB != null, "entry-lock fixture characters loaded");

      verifyLoadingSwitchPath(ctx, game, charA, charB, "return-to-select", "UnbindStage01");
      verifyLoadingSwitchPath(ctx, game, charA, charB, "list-players", "UnbindStage01");
      verifyLoadingSwitchPath(ctx, game, charA, charB, "direct-switch", "UnbindStage01");
    } finally {
      restoreProperty("jfzr.resource.root", prevResDot);
      restoreProperty("jfzr.resourceRoot", prevResCamel);
      restoreProperty("jfzr.replay.legacyFallback", prevLegacy);
      deleteTree(tempDir);
    }
  }

  private static void restoreProperty(String key, String value) {
    if (value == null) {
      System.clearProperty(key);
    } else {
      System.setProperty(key, value);
    }
  }

  private static void writeEntryLockResources(Path resources, String stageId) throws Exception {
    Path dbDir = resources.resolve("Common/Database");
    Files.createDirectories(dbDir.resolve("Stage"));
    Files.createDirectories(dbDir.resolve("NpcList"));
    Files.writeString(dbDir.resolve("Stage/" + stageId + ".xml"), minimalStageXml(stageId));
    Files.writeString(
        dbDir.resolve("Stage/StageDifficultySettings.xml"),
        "<allm><StageDifficultySettings><item><Id value=\"NORMAL\"/><StatusIncreaseRate>"
            + "<item><key value=\"MaxHp\"/><value value=\"1.0\"/></item>"
            + "</StatusIncreaseRate></item></StageDifficultySettings></allm>");
    Files.writeString(
        dbDir.resolve("StageList.xml"),
        "<allm><StageList><item type=\"resource\" value=\"/Database/Stage/" + stageId + ".xml\"/>"
            + "</StageList></allm>");
    Files.writeString(
        dbDir.resolve("NpcList/TestMob.xml"),
        "<allm><Npc><item><Id value=\"TestMob\"/><RaceId value=\"MONSTER\"/><Rank value=\"NORMAL\"/>"
            + "</item></Npc></allm>");
    Path formulaSrc = Path.of("resource-minimal/Common/Script/Formula");
    if (!Files.isDirectory(formulaSrc)) {
      formulaSrc = Path.of("../resource-minimal/Common/Script/Formula");
    }
    if (Files.isDirectory(formulaSrc)) {
      Path formulaDst = resources.resolve("Common/Script/Formula");
      Files.createDirectories(formulaDst);
      try (var files = Files.list(formulaSrc)) {
        for (Path src : files.toList()) {
          if (Files.isRegularFile(src)) {
            Files.copy(src, formulaDst.resolve(src.getFileName()));
          }
        }
      }
    }
  }

  private static void verifyLoadingSwitchPath(
      GameContext ctx,
      GameHandler game,
      CharacterDao.Character charA,
      CharacterDao.Character charB,
      String mode,
      String stageId)
      throws Exception {
    EmbeddedChannel ch = new EmbeddedChannel();
    Session session = new Session("s-lock-" + mode, ch, Stage.GAME);
    session.account(LOGIN);
    session.accountId(1L);
    ctx.sessions().add(session);
    ctx.sessions().claimAccountOwnership(session);
    try {
      session.selectCharacter(charA);
      session.currentStage("Ep01Village01");
      session.combatSector("Sector01");
      session.villageEntry(true);

      byte[] enterBody = encodeStartStageBody(stageId, false);
      game.onPacket(session, new Packet(OpcodeCatalog.OP_STAGE_ENTER_MID, enterBody));
      List<Integer> firstOps = drainOpcodes(ch);
      check(!firstOps.contains(1293), mode + ": charA initial 0xD20F must succeed: " + firstOps);
      check(isEntryInProgress(session), mode + ": charA 0xD20F must hold ENTRY_IN_PROGRESS");
      StageRoom roomA = session.stageRoom();
      String runIdA = session.dungeonRunId();
      check(runIdA != null && !runIdA.isBlank(), mode + ": charA 0xD20F assigns dungeonRunId");

      // Duplicate 0xD20F before detach must still be blocked with 1293.
      game.onPacket(session, new Packet(OpcodeCatalog.OP_STAGE_ENTER_MID, enterBody));
      List<Integer> dupOps = drainOpcodes(ch);
      check(dupOps.contains(1293), mode + ": duplicate 0xD20F before switch must emit 1293");
      check(session.stageRoom() == roomA && runIdA.equals(session.dungeonRunId()),
          mode + ": duplicate 0xD20F preserves charA StageRoom and dungeonRunId");

      // Selection routes are blocked while an ordinary stage load is outstanding. Only
      // the registered load acknowledgment may release the old role's entry lock.
      Packet earlySelection = switch (mode) {
        case "return-to-select" -> new Packet(OpcodeCatalog.OP_GATEWAY_SELECTION_D102, new byte[0]);
        case "list-players" -> new Packet(OpcodeCatalog.OP_LIST_PLAYERS, new byte[0]);
        default -> new Packet(OpcodeCatalog.OP_SELECT_PLAYER, RoleListBuilder.wstr(charB.name()));
      };
      game.onPacket(session, earlySelection);
      drainOpcodes(ch);
      check(isEntryInProgress(session) && session.characterId() == charA.id()
          && session.stageRoom() == roomA && runIdA.equals(session.dungeonRunId()),
          mode + ": frozen loading allowlist must preserve the first role");
      game.onPacket(session, new Packet(OpcodeCatalog.OP_STAGE_LOAD_REQUEST, new byte[0]));
      drainOpcodes(ch);
      check(!isEntryInProgress(session) && !session.gate().isOpen(),
          mode + ": the ordinary 0xFE97 acknowledgment must release the pending entrance");
      if ("return-to-select".equals(mode)) {
        game.onPacket(session, new Packet(OpcodeCatalog.OP_GATEWAY_SELECTION_D102, new byte[0]));
        drainOpcodes(ch);
        check(!isEntryInProgress(session), mode + ": 53506 must clear ENTRY_IN_PROGRESS");
        game.onPacket(
            session, new Packet(OpcodeCatalog.OP_SELECT_PLAYER, RoleListBuilder.wstr(charB.name())));
      } else if ("list-players".equals(mode)) {
        game.onPacket(session, new Packet(OpcodeCatalog.OP_LIST_PLAYERS, new byte[0]));
        drainOpcodes(ch);
        check(!isEntryInProgress(session), mode + ": onListPlayers must clear ENTRY_IN_PROGRESS");
        game.onPacket(
            session, new Packet(OpcodeCatalog.OP_SELECT_PLAYER, RoleListBuilder.wstr(charB.name())));
      } else {
        game.onPacket(
            session, new Packet(OpcodeCatalog.OP_SELECT_PLAYER, RoleListBuilder.wstr(charB.name())));
        check(!isEntryInProgress(session), mode + ": direct switch must clear ENTRY_IN_PROGRESS");
      }
      drainOpcodes(ch);
      check(session.characterId() == charB.id(), mode + ": session now bound to charB");

      session.currentStage("Ep01Village01");
      session.combatSector("Sector01");
      session.villageEntry(true);
      game.onPacket(session, new Packet(OpcodeCatalog.OP_STAGE_ENTER_MID, enterBody));
      List<Integer> charBOps = drainOpcodes(ch);
      check(!charBOps.contains(1293),
          mode + ": charB 0xD20F after same-connection switch must not return 1293: " + charBOps);
      check(stageId.equals(session.currentStage()), mode + ": charB enters target stage");
      check(session.stageRoom() != roomA, mode + ": charB allocates new StageRoom");
      check(session.dungeonRunId() != null && !runIdA.equals(session.dungeonRunId()),
          mode + ": charB assigns new dungeonRunId");
    } finally {
      StageLifecycleRouter.clearEntryInProgress(session);
      StageLoadRouter.clearLoadedMark(session);
      ctx.sessions().remove(session);
      ch.finishAndReleaseAll();
    }
  }

  private static boolean isEntryInProgress(Session session) throws Exception {
    Field field = StageLifecycleRouter.class.getDeclaredField("ENTRY_IN_PROGRESS");
    field.setAccessible(true);
    Set<?> inProgress = (Set<?>) field.get(null);
    return inProgress.contains(session);
  }

  private static byte[] encodeStartStageBody(String stageId, boolean restart) {
    return new PacketWriter()
        .u32(ItemHash.of(stageId))
        .u32(1)
        .u8(1)
        .bytes(RoleListBuilder.wstr(""))
        .u8(restart ? 1 : 0)
        .u8(0)
        .u8(1)
        .u8(0)
        .u32(0)
        .u32(0)
        .toByteArray();
  }

  private static List<Integer> drainOpcodes(EmbeddedChannel channel) {
    channel.runPendingTasks();
    List<Integer> opcodes = new ArrayList<>();
    for (Object msg = channel.readOutbound(); msg != null; msg = channel.readOutbound()) {
      if (msg instanceof ByteBuf buf) {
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
    }
    return opcodes;
  }

  private static String minimalStageXml(String stageId) {
    return "<allm><Stage><item type=\"Apple::Sdb::StageInfo\">"
        + "<Id value=\"" + stageId + "\"/><StageType value=\"Normal\"/>"
        + "<StartingSectorId value=\"Sector01\"/><StartingPosition value=\"(0,0)\"/><Level value=\"1\"/>"
        + "<Sectors><item type=\"Apple::Sdb::Sector\">"
        + "<Id value=\"Sector01\"/><SectorPath value=\"/Test/S1\"/><SectorCenterPosition value=\"(0,0,0)\"/>"
        + "<PopInfos><item type=\"Apple::Sdb::SectorInfo::PopInfo\">"
        + "<NpcId value=\"TestMob\"/><Position value=\"(10,0)\"/><Direction value=\"(0,0,1)\"/>"
        + "</item></PopInfos>"
        + "</item></Sectors></item></Stage></allm>";
  }

  private static void seedEntryLockDb(Database db, String stageId) throws Exception {
    db.applySchema();
    try (Connection c = db.open(); Statement s = c.createStatement()) {
      s.execute("ALTER TABLE account ADD COLUMN bound_cash_point INTEGER NOT NULL DEFAULT 0");
      for (String col : List.of(
          "revive_stone INTEGER NOT NULL DEFAULT 0",
          "revive_stone_daily INTEGER NOT NULL DEFAULT 0",
          "revive_daily_date TEXT",
          "revive_stone_pccafe INTEGER NOT NULL DEFAULT 0",
          "daily_time TEXT")) {
        s.execute("ALTER TABLE game_character ADD COLUMN " + col);
      }
      s.execute("ALTER TABLE character_progress ADD COLUMN tutorial_end_at TEXT");
      s.execute("CREATE TABLE IF NOT EXISTS StageInfo(row_id INTEGER PRIMARY KEY, Id TEXT, StageType TEXT, StartingSectorId TEXT, StartingPosition TEXT, StartingRectangle TEXT, ClearExp TEXT, ClearGold TEXT, Level TEXT, IsStageLevelByPlayer TEXT, RandomSector_Enable TEXT, MaxDailyPlayCount TEXT, MinimumLevelToGetLicense TEXT, OpenAllDifficultiesByLevelUp TEXT, EnterLevelRange TEXT, StageClearRewardRule_Id TEXT, LinkedStageId TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS Sector(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, _ordinal TEXT, Id TEXT, SectorCenterPosition TEXT, SectorPath TEXT, IsBossSector TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS PopInfo(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, _parent_type TEXT, _ordinal TEXT, NpcId TEXT, Position TEXT, Direction TEXT, LocationId TEXT, TeamId TEXT, DefaultActionId TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS gameplay_setting(key TEXT PRIMARY KEY, value TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS stage_difficulty_enum(name TEXT PRIMARY KEY, wire_value INTEGER, evidence TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS stage_difficulty_rule(stage_id TEXT, difficulty TEXT, PRIMARY KEY(stage_id, difficulty))");
      s.execute("CREATE TABLE IF NOT EXISTS character_stage_license(character_id INTEGER, stage_id TEXT, difficulty TEXT, oid INTEGER, license_type INTEGER, source TEXT, PRIMARY KEY(character_id, stage_id, difficulty))");
      s.execute("CREATE TABLE IF NOT EXISTS character_dungeon_entry(id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, stage_id TEXT NOT NULL, difficulty TEXT NOT NULL, origin_village TEXT, origin_sector TEXT, origin_x REAL, origin_y REAL, origin_z REAL, entered_at TEXT DEFAULT CURRENT_TIMESTAMP)");
      s.execute("CREATE TABLE IF NOT EXISTS stage_frame_segment(stage_id TEXT, kind TEXT, lo INTEGER, hi INTEGER, PRIMARY KEY(stage_id, kind))");
      s.execute("CREATE TABLE IF NOT EXISTS sector_frame_segment(stage_id TEXT, sector_id TEXT, kind TEXT, lo INTEGER, hi INTEGER, PRIMARY KEY(stage_id, sector_id, kind))");
      s.execute("CREATE TABLE IF NOT EXISTS protocol_frame_sequence(name TEXT, ordinal INTEGER, frame_index INTEGER, PRIMARY KEY(name, ordinal))");
      s.execute("CREATE TABLE IF NOT EXISTS character_equipment(character_id INTEGER, slot TEXT, item_id TEXT, enhance INTEGER DEFAULT 0, PRIMARY KEY(character_id, slot))");
      s.execute("CREATE TABLE IF NOT EXISTS ClassInfo(row_id INTEGER PRIMARY KEY, Id TEXT, ClassType TEXT, BaseStatusId TEXT, DefaultStage TEXT, DefaultQuest TEXT, Scale TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS role_protocol_scene_rule(key TEXT PRIMARY KEY, value TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS stage_default_license(class_code TEXT, stage_id TEXT, difficulty TEXT, source TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS quest_stage_license_reward(stage_id TEXT, difficulty TEXT, quest_id TEXT, event TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS character_quest_history(character_id INTEGER, quest_id TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS character_quest(character_id INTEGER, quest_id TEXT, state TEXT, PRIMARY KEY(character_id, quest_id))");
      s.execute("CREATE TABLE IF NOT EXISTS Quest(row_id INTEGER PRIMARY KEY, Id TEXT, Category TEXT, CompleteNpc TEXT, AcceptNpc TEXT, StageIds TEXT, src_file TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS quest_rule_definition(quest_id TEXT PRIMARY KEY, category TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS FixedNpc(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, _ordinal TEXT, Id TEXT, NpcId TEXT, Position TEXT, Direction TEXT, Scale TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS FixedNpcByQuest(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, _ordinal TEXT, Visible TEXT, QuestId TEXT, QuestType TEXT, MinimumDifficulty TEXT, NpcId TEXT, Position TEXT, Direction TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS Npc(row_id INTEGER PRIMARY KEY, _parent_type TEXT, Id TEXT, RaceId TEXT, ClassType TEXT, Rank TEXT, Ignorable TEXT, DeltaLevel TEXT, Level TEXT, AiScript TEXT, HpGaugeLine TEXT, src_file TEXT, Unhitable TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS NamedNpc(Id TEXT, BaseNpcId TEXT, Rank TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS RaceInfo(row_id INTEGER PRIMARY KEY, Id TEXT, src_file TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS npc_vital_race(race_id TEXT PRIMARY KEY, hp_rate REAL)");
      s.execute("CREATE TABLE IF NOT EXISTS npc_vital_default(npc_id TEXT PRIMARY KEY, hit_counter INTEGER, absolute_hp INTEGER, hp_rate REAL, little_hp REAL)");
      s.execute("CREATE TABLE IF NOT EXISTS monster_loot_death(character_id INTEGER NOT NULL, run_id TEXT NOT NULL, sector_id TEXT NOT NULL, npc_serial INTEGER NOT NULL, npc_id TEXT NOT NULL, PRIMARY KEY(character_id, run_id, sector_id, npc_serial))");
      s.execute("CREATE TABLE IF NOT EXISTS monster_ground_loot(id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, run_id TEXT NOT NULL, sector_id TEXT NOT NULL, npc_serial INTEGER NOT NULL, ordinal INTEGER NOT NULL, run_serial INTEGER, item_id TEXT NOT NULL, quantity INTEGER NOT NULL, gold INTEGER NOT NULL, grade TEXT NOT NULL, status_xml TEXT NOT NULL, x REAL NOT NULL, y REAL NOT NULL, z REAL NOT NULL, npc_rank INTEGER NOT NULL, state TEXT NOT NULL DEFAULT 'GROUND', inventory_id INTEGER, created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP)");
      s.execute("CREATE TABLE IF NOT EXISTS monster_ground_status(loot_id INTEGER NOT NULL, status_key TEXT NOT NULL, value REAL NOT NULL, PRIMARY KEY(loot_id, status_key))");
      s.execute("CREATE TABLE IF NOT EXISTS DefaultStatusData(row_id INTEGER PRIMARY KEY, Key TEXT, StatusType TEXT, Range TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS vip_effect_status(vip_step TEXT, step_level INTEGER, status_key TEXT, status_value REAL)");
      s.execute("CREATE TABLE IF NOT EXISTS vip_level_rule(level INTEGER, min_point INTEGER, tier TEXT, sub INTEGER)");
      s.execute("CREATE TABLE IF NOT EXISTS account_vip(account_id INTEGER PRIMARY KEY, membership_expire TEXT, vip_point INTEGER)");
      s.execute("CREATE TABLE IF NOT EXISTS character_quest_permanent_stat(character_id INTEGER, status_key TEXT, value REAL)");
      s.execute("CREATE TABLE IF NOT EXISTS fatigue_rule(id INTEGER PRIMARY KEY, base_max INTEGER NOT NULL)");
      s.execute("INSERT OR IGNORE INTO fatigue_rule(id, base_max) VALUES(1, 70)");
      s.execute("CREATE TABLE IF NOT EXISTS character_fatigue(character_id INTEGER PRIMARY KEY, business_day TEXT NOT NULL, base_spent INTEGER NOT NULL DEFAULT 0, membership_spent INTEGER NOT NULL DEFAULT 0)");
      s.execute("CREATE TABLE IF NOT EXISTS stage_combat_power_setting(key TEXT PRIMARY KEY, value REAL NOT NULL)");
      s.execute("CREATE TABLE IF NOT EXISTS stage_combat_power_critical_requirement(level INTEGER PRIMARY KEY, required_rating REAL NOT NULL)");
      s.execute("INSERT OR IGNORE INTO stage_combat_power_setting(key, value) VALUES('percent',100.0),('attack_factor',1.0),('primary_step',20.0),('primary_step_bonus',0.03),('primary_linear',0.0005),('critical_BaseProbability',1.0),('critical_DeltaPerValueDiff',1.0),('critical_Min',0.0),('critical_Max',6.0)");
      s.execute("INSERT OR IGNORE INTO stage_combat_power_critical_requirement(level, required_rating) VALUES(1,1000.0),(10,1120.8)");
      s.execute("INSERT OR IGNORE INTO gameplay_setting VALUES('default_village','Ep01Village01'),('capture_stage','" + stageId + "'),('warp_spawn_margin','1.0'),('stage_license.level_unlock','false')");
      s.execute("INSERT OR IGNORE INTO stage_difficulty_enum VALUES('NORMAL',1,'test')");
      s.execute("INSERT OR IGNORE INTO StageInfo VALUES(1,'Ep01Village01','VILLAGE','Sector01','(1,2)','(0,0,4,4)','0','0','1','false','false','0','1','false','','','')");
      s.execute("INSERT OR IGNORE INTO StageInfo VALUES(2,'" + stageId + "','STAGE','Sector01','(0,0)','(0,0,4,4)','100','200','1','false','false','0','1','false','','','')");
      s.execute("INSERT OR IGNORE INTO Sector VALUES(1,'StageInfo','1','0','Sector01','(1,0,2)','/Test/V1','false')");
      s.execute("INSERT OR IGNORE INTO Sector VALUES(2,'StageInfo','2','0','Sector01','(0,0,0)','/Test/S1','false')");
      s.execute("INSERT OR IGNORE INTO PopInfo VALUES(1,'Sector','2','Apple::Sdb::Sector','0','TestMob','(10,0)','(0,0,1)','','NPC','')");
      s.execute("INSERT OR IGNORE INTO ClassInfo(row_id, Id, ClassType, BaseStatusId, DefaultStage, DefaultQuest, Scale) VALUES(1,'WARRIOR','1','','','','(1,1,1)')");
      s.execute("INSERT OR IGNORE INTO role_protocol_scene_rule VALUES('scale_x','1.0'),('scale_y','1.0'),('scale_z','1.0'),('object_type','1'),('collision_group','1'),('team','PLAYER'),('direction_x','0.0'),('direction_y','0.0'),('direction_z','1.0')");
      s.execute("INSERT OR IGNORE INTO Npc VALUES(1,'','TestMob','MONSTER','WARRIOR','NORMAL','false','0','1','AI_Mob','','','false')");
      s.execute("INSERT OR IGNORE INTO npc_vital_default VALUES('TestMob',0,100,1.0,0.0)");
      s.execute("INSERT OR IGNORE INTO stage_difficulty_rule VALUES('" + stageId + "','NORMAL')");
      s.execute("INSERT OR IGNORE INTO account(id,login,password_hash,cash_point,bound_cash_point) VALUES(1,'" + LOGIN + "','x',0,0)");
      s.execute("INSERT OR IGNORE INTO game_character(id,account_id,slot_index,name,class_id,level,exp,gold) VALUES(1,1,0,'AlphaHero',1,10,0,100),(2,1,1,'BetaHero',1,12,0,100)");
      s.execute("INSERT OR IGNORE INTO character_progress(character_id,tutorial_done,current_village) VALUES(1,1,'Ep01Village01'),(2,1,'Ep01Village01')");
      s.execute("INSERT OR IGNORE INTO character_stage_license VALUES(1,'" + stageId + "','NORMAL',1,0,'TEST'),(2,'" + stageId + "','NORMAL',2,0,'TEST')");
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
