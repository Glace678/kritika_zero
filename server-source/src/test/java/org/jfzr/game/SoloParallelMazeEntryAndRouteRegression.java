// 【模块职责】定向回归验证单人平行迷宫持久化解锁层上限拦截、Route 透传绑定与 StageRoom RouteSession 运行期闭环。
// 【上游入口与下游输出】隔离临时库与合成资源，调用 DungeonEntry、StageRoom、GameHandler(0xD20F/0xD753) 与 StageSectorRouter。
// 【线程模型与不变量】覆盖所有者线程绑定校验、退房清空与 Boss 锁拒绝切区，测试结束清理临时目录。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更迷宫准入或扇区推进路径后复跑本测试，不得放宽任何拒绝断言。

package org.jfzr.game;

import io.netty.bootstrap.Bootstrap;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.channel.Channel;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.channel.local.LocalAddress;
import io.netty.channel.local.LocalChannel;
import io.netty.channel.local.LocalIoHandler;
import io.netty.channel.local.LocalServerChannel;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.feature.DailyGrants;
import org.jfzr.handler.GameHandler;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.ItemHash;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.protocol.StageLicenseCodec;
import org.jfzr.protocol.StartStagePacket;
import org.jfzr.protocol.WaveSpawner;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;
import org.jfzr.world.stage.ParallelMazeRules;
import org.jfzr.world.stage.StageGraph;

public final class SoloParallelMazeEntryAndRouteRegression {
  private static final String STAGE_VILLAGE = "TestVillage";
  private static final String STAGE_MAZE = "TestStageMaze";
  private static final String STAGE_RANDOM = "TestStageRandom";
  private static final String TICKET_ID = "Item_Maze_Ticket_01";
  private static final int OP_STAGE_ENTER_MID = 0xD20F;
  private static final int OP_STAGE_SECTOR = 0xD753;

  private SoloParallelMazeEntryAndRouteRegression() {}

  private static void check(boolean ok, String message) {
    if (!ok) {
      throw new AssertionError(message);
    }
  }

  public static void main(String[] args) throws Exception {
    Path tempRoot = Files.createTempDirectory("solo-maze-route-");
    Path dbPath = tempRoot.resolve("fixture.sqlite");
    Path resRoot = tempRoot.resolve("resources");
    try {
      prepareResources(resRoot);
      prepareCatalogSchema(dbPath);
      ServerConfig config = buildConfig(dbPath, resRoot);
      Database db = new Database(config.databasePath(), config.soloBalance());
      db.applySchema();
      prepareRuntimeTables(db);
      WaveSpawner.View view = WaveSpawner.prepareResourceRoot(config.effectiveResourceRoot());
      try (GameContext ctx = new GameContext(config, db, view)) {
        seedFixtureData(ctx);
        testUnlockStepGuardAndPassthrough(ctx);
        testRouteSessionRuntimeLifecycleAndSectorRouter(ctx);
        testOwnerLaneEnforcementOnBindMazeRoute(ctx);
        testRandomSectorGuardPreserved(ctx);
      }
      System.out.println("SOLO_PARALLEL_MAZE_ENTRY_AND_ROUTE_REGRESSION OK");
    } finally {
      deleteRecursive(tempRoot);
    }
  }

  private static void testUnlockStepGuardAndPassthrough(GameContext ctx) throws Exception {
    // 1. party_maze_progress 表尚不存在时，初始解锁层为 1；请求 2 层必须被拒绝且零扣费
    var channel1 = new EmbeddedChannel();
    try {
      Session session = makeSession(1, 1, STAGE_VILLAGE, true, channel1);
      var reqStep2 = stageReq(STAGE_MAZE, 2, 0, false);
      var authorized = DungeonEntry.authorize(ctx, session, reqStep2);
      check(authorized == null, "无持久化记录请求 2 层迷宫必须被拒绝");
      int failFlag = readFailureFlag(channel1);
      check(failFlag == 15, "拒绝回执 1293 预期 flag=15，实际=" + failFlag);
      check(queryInt(ctx, "SELECT gold FROM game_character WHERE id=1") == 2000, "拒绝后金币必须零扣减");
      check(queryTicketCount(ctx, 1) == 5, "拒绝后门票必须零扣减");
      check(queryInt(ctx, "SELECT COUNT(*) FROM character_dungeon_entry WHERE character_id=1") == 0,
          "拒绝后不得记录入场");
    } finally {
      channel1.finishAndReleaseAll();
    }

    // 2. 创建 party_maze_progress 表（仍无角色 1 记录），再次请求 2 层仍必须被拒绝
    execSql(ctx,
        "CREATE TABLE IF NOT EXISTS party_maze_progress("
            + "character_id INTEGER PRIMARY KEY, "
            + "max_unlocked_step INTEGER NOT NULL, "
            + "updated_at INTEGER NOT NULL)");
    var channel2 = new EmbeddedChannel();
    try {
      Session session = makeSession(1, 1, STAGE_VILLAGE, true, channel2);
      var reqStep2 = stageReq(STAGE_MAZE, 2, 0, false);
      check(DungeonEntry.authorize(ctx, session, reqStep2) == null, "表存在但无记录请求 2 层仍必须拒绝");
      check(readFailureFlag(channel2) == 15, "表存在无记录拒绝回执预期 flag=15");
      check(queryInt(ctx, "SELECT gold FROM game_character WHERE id=1") == 2000, "金币必须保持 2000");
      check(queryTicketCount(ctx, 1) == 5, "门票必须保持 5");
    } finally {
      channel2.finishAndReleaseAll();
    }

    // 3. 写入 max_unlocked_step = 2 后，通过 0xD20F 完整进入流程放行、扣费并绑定 StageRoom RouteSession
    execSql(ctx,
        "INSERT INTO party_maze_progress(character_id, max_unlocked_step, updated_at) VALUES(1, 2, 1000)");
    var channel3 = new EmbeddedChannel();
    try {
      Session session = makeSession(1, 1, STAGE_VILLAGE, true, channel3);
      var captured = new AtomicReference<DungeonEntry.FrameInput>();
      var reqStep2 = stageReq(STAGE_MAZE, 2, 0, false);
      var authorized = DungeonEntry.authorize(ctx, session, reqStep2, captured::set);
      check(authorized != null && STAGE_MAZE.equals(authorized.id()), "已解锁 2 层请求应放行");
      check(captured.get() != null, "authorize 回调必须收到 FrameInput");
      check(captured.get().consumption().mazeRoute() != null, "Consumption.mazeRoute() 必须非空");
      check(captured.get().mazeRoute() != null, "FrameInput.mazeRoute() 必须非空");
      check(captured.get().mazeRoute().step() == 2, "透传 Route.step 必须为 2");
      check(queryInt(ctx, "SELECT gold FROM game_character WHERE id=1") == 1800,
          "2 层入场费 200 应扣减后剩余 1800");
      check(queryTicketCount(ctx, 1) == 4, "2 层门票 1 张应扣减后剩余 4");
    } finally {
      channel3.finishAndReleaseAll();
    }

    // 3b. 通过真实 GameHandler(0xD20F) -> StageLifecycleRouter.deliverCommittedEntry 绑定 StageRoom RouteSession
    var channel3b = new EmbeddedChannel();
    try {
      Session session = makeSession(1, 1, STAGE_VILLAGE, true, channel3b);
      session.account("u1");
      ctx.sessions().claimAccountOwnership(session);
      GameHandler handler = new GameHandler(ctx);
      handler.onPacket(session, new Packet(OP_STAGE_ENTER_MID, encodeStartStageBody(STAGE_MAZE, 2, 0, false)));
      check(STAGE_MAZE.equals(session.currentStage()), "0xD20F 成功后当前关卡应切换为迷宫");
      check(session.stageRoom().mazeRouteSession() != null,
          "deliverCommittedEntry 后 stageRoom.mazeRouteSession() 必须已绑定");
      check(queryInt(ctx, "SELECT gold FROM game_character WHERE id=1") == 1600, "第二次进本金币应扣减至 1600");
      check(queryTicketCount(ctx, 1) == 3, "第二次进本门票应扣减至 3");
    } finally {
      channel3b.finishAndReleaseAll();
    }

    // 4. 请求 5 层（超出上限 2）、非零 affixLevel、intrusionItem=true 以及跨图传送进入迷宫，均须在扣费前拒绝
    int goldBefore = queryInt(ctx, "SELECT gold FROM game_character WHERE id=1");
    int ticketsBefore = queryTicketCount(ctx, 1);
    var channel4 = new EmbeddedChannel();
    try {
      Session session = makeSession(1, 1, STAGE_VILLAGE, true, channel4);
      check(DungeonEntry.authorize(ctx, session, stageReq(STAGE_MAZE, 5, 0, false)) == null,
          "请求超出已解锁上限 5 层必须拒绝");
      check(readFailureFlag(channel4) == 15, "超层拒绝回执预期 flag=15");
      check(DungeonEntry.authorize(ctx, session, stageReq(STAGE_MAZE, 2, 1, false)) == null,
          "非零 affixLevel 必须拒绝");
      check(readFailureFlag(channel4) == 15, "非零词缀拒绝回执预期 flag=15");
      check(DungeonEntry.authorize(ctx, session, stageReq(STAGE_MAZE, 2, 0, true)) == null,
          "intrusionItem=true 必须拒绝");
      check(readFailureFlag(channel4) == 15, "入侵道具拒绝回执预期 flag=15");
      check(DungeonEntry.authorizeCrossStage(ctx, session, STAGE_MAZE, "NORMAL", STAGE_VILLAGE) == null,
          "authorizeCrossStage 必须拒绝直接跨图进入迷宫");
      check(readFailureFlag(channel4) == 15, "跨图进迷宫拒绝回执预期 flag=15");
      check(queryInt(ctx, "SELECT gold FROM game_character WHERE id=1") == goldBefore,
          "非法参数与跨图拒绝不得扣减金币");
      check(queryTicketCount(ctx, 1) == ticketsBefore, "非法参数与跨图拒绝不得扣减门票");
    } finally {
      channel4.finishAndReleaseAll();
    }
  }

  private static void testRouteSessionRuntimeLifecycleAndSectorRouter(GameContext ctx) throws Exception {
    var stageGraph = ctx.stageInfos().catalog().stage(STAGE_MAZE);
    check(stageGraph != null, "测试迷宫 StageGraph 必须加载成功");
    var maze = ctx.stageInfos().catalog().references().maze();
    check(maze != null, "测试迷宫配置必须加载成功");

    var choices = List.of(
        stageGraph.sectors().get("Sector01"),
        stageGraph.sectors().get("Sector02"),
        stageGraph.sectors().get("Sector03"));
    var boss = stageGraph.sectors().get("SectorBoss");
    var route = new ParallelMazeRules.Route(maze, 2, STAGE_MAZE, choices, boss);

    var channel = new EmbeddedChannel();
    try {
      Session session = makeSession(1, 1, STAGE_MAZE, false, channel);
      session.account("u1");
      ctx.sessions().claimAccountOwnership(session);
      session.dungeonRunId("maze-route-run-1");
      session.combatSector("Sector01");
      var room = session.stageRoom();
      room.bindMazeRoute(route);
      var routeSession = room.mazeRouteSession();
      check(routeSession != null, "bindMazeRoute 后 mazeRouteSession 必须非空");

      // 未达 openingPoints(100) 连续推进 3 次：覆盖 3 个不重复普通扇区且不连续重访
      var rng = new Random(2026);
      var seen = new HashSet<String>();
      String prev = null;
      for (int i = 0; i < 3; i++) {
        var next = routeSession.next(0, rng);
        check(!next.boss(), "积分未达标不得进入 Boss 扇区");
        check(seen.add(next.id()), "前 3 次推进必须覆盖 3 个不重复普通扇区，重复=" + next.id());
        check(!next.id().equals(prev), "禁止连续重访同一扇区");
        prev = next.id();
      }
      check(seen.equals(Set.of("Sector01", "Sector02", "Sector03")), "3 个普通扇区均应被访问");

      // 通过 StageSectorRouter.onChangeSector (0xD753) 驱动一次普通扇区推进（不连续重访）
      GameHandler handler = new GameHandler(ctx);
      byte[] identity = ByteBuffer.allocate(8)
          .order(ByteOrder.LITTLE_ENDIAN)
          .putInt(0)
          .putInt(session.playerSerial())
          .array();
      room.combat().noteFrame(session, 0, 0x1DD9, identity);
      session.combatSector(prev);
      room.combat().enterSectorAfterGate(session, prev);
      room.waves().bind(session, ctx.stageInfos().catalog(), System.nanoTime());
      session.clearedSectors().add(STAGE_MAZE + "/" + prev);
      check(
          room.waves().passage(session, room.combat(), STAGE_MAZE, prev)
              == org.jfzr.world.stage.StageWaveRuntime.Passage.READY,
          "测试前置条件：当前扇区必须满足 Passage.READY");
      handler.onPacket(session, encodeChangeSectorPacket("GateNext"));
      String afterRouterSector = session.combatSector();
      check(!prev.equals(afterRouterSector) && !"SectorBoss".equals(afterRouterSector),
          "StageSectorRouter 应经 RouteSession 切至非连续重访的普通扇区，prev=" + prev + " next=" + afterRouterSector);
      check(afterRouterSector.equals(routeSession.currentSector().id()),
          "StageSectorRouter 切区后 session.combatSector 应与 RouteSession.currentSector 一致");

      // 达标后推进一次进入 Boss 扇区
      var bossSector = routeSession.next(100, rng);
      check("SectorBoss".equals(bossSector.id()) && routeSession.bossEntered(), "达标后应进入 Boss 扇区并置位 bossEntered");

      // 再次通过 StageSectorRouter.onChangeSector 请求切区：被 bossEntered 锁拒绝且不抛未捕获异常
      session.pendingSectorName(null);
      session.pendingSectorTail(null);
      if (session.gate() != null) {
        session.gate().discard("test-boss-lock");
      }
      session.combatSector("SectorBoss");
      room.combat().enterSectorAfterGate(session, "SectorBoss");
      room.waves().bind(session, ctx.stageInfos().catalog(), System.nanoTime());
      session.clearedSectors().add(STAGE_MAZE + "/SectorBoss");
      handler.onPacket(session, encodeChangeSectorPacket("GateNext"));
      check("SectorBoss".equals(session.combatSector()), "进入 Boss 后再次请求切区必须被拒绝并停留在 SectorBoss");

      // 调用 StageRoom.retireDeparting() 后清空会话引用
      room.retireDeparting();
      check(room.mazeRouteSession() == null, "StageRoom.retireDeparting() 后 mazeRouteSession() 必须返回 null");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void testOwnerLaneEnforcementOnBindMazeRoute(GameContext ctx) throws Exception {
    var stageGraph = ctx.stageInfos().catalog().stage(STAGE_MAZE);
    var maze = ctx.stageInfos().catalog().references().maze();
    var route = new ParallelMazeRules.Route(
        maze,
        2,
        STAGE_MAZE,
        List.of(stageGraph.sectors().get("Sector01"), stageGraph.sectors().get("Sector02")),
        stageGraph.sectors().get("SectorBoss"));

    var ownerGroup = new MultiThreadIoEventLoopGroup(1, LocalIoHandler.newFactory());
    var serverGroup = new MultiThreadIoEventLoopGroup(1, LocalIoHandler.newFactory());
    var address = new LocalAddress("solo-maze-owner-lane");
    try {
      Channel listener = new ServerBootstrap()
          .group(serverGroup)
          .channel(LocalServerChannel.class)
          .childHandler(new ChannelInitializer<LocalChannel>() {
            @Override
            protected void initChannel(LocalChannel ch) {
              ch.pipeline().addLast(new ChannelInboundHandlerAdapter());
            }
          })
          .bind(address)
          .syncUninterruptibly()
          .channel();
      Channel client = new Bootstrap()
          .group(ownerGroup)
          .channel(LocalChannel.class)
          .handler(new ChannelInboundHandlerAdapter())
          .connect(address)
          .syncUninterruptibly()
          .channel();
      Session session = new Session("owner-lane-maze", client, Stage.GAME);
      var room = session.stageRoom();

      // 非所有者线程调用 bindMazeRoute 必须抛出 IllegalStateException
      boolean threwOffLane = false;
      try {
        room.bindMazeRoute(route);
      } catch (IllegalStateException expected) {
        threwOffLane = true;
      }
      check(threwOffLane, "非所有者线程调用 StageRoom.bindMazeRoute 必须抛出 IllegalStateException");

      // 所有者线程调用 bindMazeRoute 必须成功，退房后返回 null
      client.eventLoop().submit(() -> {
        room.bindMazeRoute(route);
        check(room.mazeRouteSession() != null, "所有者线程 bindMazeRoute 后必须可读");
      }).get(5, TimeUnit.SECONDS);
      room.retireDeparting();
      check(room.mazeRouteSession() == null, "退房后 mazeRouteSession 必须立即清空");

      client.close().syncUninterruptibly();
      listener.close().syncUninterruptibly();
    } finally {
      ownerGroup.shutdownGracefully(0, 5, TimeUnit.SECONDS).syncUninterruptibly();
      serverGroup.shutdownGracefully(0, 5, TimeUnit.SECONDS).syncUninterruptibly();
    }
  }

  private static void testRandomSectorGuardPreserved(GameContext ctx) {
    var channel = new EmbeddedChannel();
    try {
      Session session = makeSession(1, 1, STAGE_VILLAGE, true, channel);
      var req = stageReq(STAGE_RANDOM, 0, 0, false);
      check(DungeonEntry.authorize(ctx, session, req) == null,
          "RandomSector_Enable=true 关卡必须继续被 DungeonEntry.authorize 拦截");
      int flag = readFailureFlag(channel);
      check(flag == StageLicenseCodec.BLOCK_STAGE,
          "RandomSector_Enable=true 拦截回执预期 BLOCK_STAGE=" + StageLicenseCodec.BLOCK_STAGE + "，实际=" + flag);
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static int readFailureFlag(EmbeddedChannel channel) {
    int lastFlag = -1;
    while (true) {
      Object msg = channel.readOutbound();
      if (msg == null) {
        return lastFlag;
      }
      if (msg instanceof ByteBuf buf) {
        try {
          List<Packet> packets = decodeFrames(buf);
          for (Packet packet : packets) {
            if (packet.opcode() == StageLicenseCodec.FAILED && packet.bodyLength() >= 4) {
              byte[] body = packet.body();
              lastFlag = ByteBuffer.wrap(body, body.length - 4, 4)
                  .order(ByteOrder.LITTLE_ENDIAN)
                  .getInt();
            }
          }
        } finally {
          buf.release();
        }
      }
    }
  }

  private static List<Packet> decodeFrames(ByteBuf buf) {
    List<Packet> out = new ArrayList<>();
    byte[] raw = new byte[buf.readableBytes()];
    buf.getBytes(buf.readerIndex(), raw);
    int offset = 0;
    while (offset + FrameCodec.HEADER_LEN <= raw.length) {
      int totalLen = (raw[offset] & 0xFF) | ((raw[offset + 1] & 0xFF) << 8);
      if (totalLen < FrameCodec.HEADER_LEN || offset + totalLen > raw.length) {
        break;
      }
      int opcode = (raw[offset + 4] & 0xFF) | ((raw[offset + 5] & 0xFF) << 8);
      int bodyLen = totalLen - FrameCodec.HEADER_LEN;
      byte[] body = new byte[bodyLen];
      System.arraycopy(raw, offset + FrameCodec.HEADER_LEN, body, 0, bodyLen);
      out.add(new Packet(opcode, body));
      offset += totalLen;
    }
    return out;
  }

  private static Packet encodeChangeSectorPacket(String gateName) {
    byte[] utf16 = (gateName + "\0").getBytes(StandardCharsets.UTF_16LE);
    int units = gateName.length() + 1;
    byte[] body = new byte[2 + utf16.length + 3];
    body[0] = (byte) (units & 0xFF);
    body[1] = (byte) ((units >>> 8) & 0xFF);
    System.arraycopy(utf16, 0, body, 2, utf16.length);
    int crc = computeRequestChecksum(OP_STAGE_SECTOR, body);
    body[body.length - 2] = (byte) ((crc >>> 8) & 0xFF);
    body[body.length - 1] = (byte) (crc & 0xFF);
    return new Packet(OP_STAGE_SECTOR, body);
  }

  private static int computeRequestChecksum(int opcode, byte[] bodyWithTrailer) {
    int total = FrameCodec.HEADER_LEN + bodyWithTrailer.length;
    int stream = FrameCodec.HASH_NETSTREAM;
    int[] table = new int[256];
    for (int i = 0; i < 256; i++) {
      int v = i << 8;
      for (int b = 0; b < 8; b++) {
        v = ((v << 1) ^ ((v & 0x8000) != 0 ? 0x8005 : 0)) & 0xFFFF;
      }
      table[i] = v;
    }
    int value = 0;
    int[] header = {
      total & 0xFF, (total >>> 8) & 0xFF,
      stream & 0xFF, (stream >>> 8) & 0xFF,
      opcode & 0xFF, (opcode >>> 8) & 0xFF
    };
    for (int h : header) {
      value = ((value << 8) & 0xFFFF) ^ table[(value >>> 8) ^ h];
    }
    for (int i = 0; i < bodyWithTrailer.length - 2; i++) {
      value = ((value << 8) & 0xFFFF) ^ table[(value >>> 8) ^ (bodyWithTrailer[i] & 0xFF)];
    }
    return value;
  }

  private static StartStagePacket.Result stageReq(
      String stageId, int mazeStep, int affixLevel, boolean intrusionItem) {
    return new StartStagePacket.Result(
        ItemHash.of(stageId), true, "", 1, false, intrusionItem, true, false, mazeStep, affixLevel);
  }

  private static byte[] encodeStartStageBody(
      String stageId, int mazeStep, int affixLevel, boolean intrusion) {
    return new PacketWriter()
        .u32(ItemHash.of(stageId))
        .u32(1)
        .u8(1)
        .bytes(RoleListBuilder.wstr(""))
        .u8(0)
        .u8(intrusion ? 1 : 0)
        .u8(1)
        .u8(0)
        .u32(mazeStep)
        .u32(affixLevel)
        .toByteArray();
  }

  private static Session makeSession(
      int accountId, int characterId, String currentStage, boolean inVillage, EmbeddedChannel channel) {
    Session session = new Session("solo-maze-" + characterId, channel, Stage.GAME);
    session.accountId(accountId);
    session.characterId(characterId);
    session.playerSerial(1000 + characterId);
    session.currentStage(currentStage);
    session.villageEntry(inVillage);
    return session;
  }

  private static ServerConfig buildConfig(Path dbPath, Path resRoot) {
    return new ServerConfig(
        "127.0.0.1", 39038, 39036, 39035,
        dbPath.toString(), resRoot.toString(),
        ServerConfig.FrameMode.DUMP, 4096,
        "TestWorld", "OK", "127.0.0.1", "WARN",
        false, 0, false, false, "", false, 1, 1, 1, 30, false, "",
        new SoloBalance(true, 0, 0, 0, 1, 1, 0));
  }

  private static void prepareResources(Path resRoot) throws Exception {
    Path dbDir = Files.createDirectories(resRoot.resolve("Common/Database"));
    Path stageDir = Files.createDirectories(dbDir.resolve("Stage"));
    Path buffDir = Files.createDirectories(dbDir.resolve("Buff"));
    Path formulaDir = Files.createDirectories(resRoot.resolve("Common/Script/Formula"));
    Files.writeString(formulaDir.resolve("NpcStatus.lua"), "NpcStatus[\"MaxHp\"][1].Basis = 100;\n");
    Files.writeString(formulaDir.resolve("RequiredValueTable.lua"), "RequiredArmorList[1] = 100;\n");
    Files.writeString(
        formulaDir.resolve("ScoreFomula.lua"),
        "function CalculateScore(avgChainkill, avgMultikill) return avgChainkill * 1.0 + avgMultikill * 1.0; end\n");
    Files.writeString(
        stageDir.resolve("StageDifficultySettings.xml"),
        "<allm><StageDifficultySettings><item><Id value=\"NORMAL\"/>"
            + "<StatusIncreaseRate><item><key value=\"MaxHp\"/><value value=\"1.0\"/></item></StatusIncreaseRate>"
            + "</item></StageDifficultySettings></allm>");
    Files.writeString(dbDir.resolve("FontConfig_zh-Hans.txt"), "TEST_KEY\t测试\n");
    Files.writeString(dbDir.resolve("GeneralInfo.xml"), "<allm><GeneralInfo><DefaultLicenses/></GeneralInfo></allm>");
    Files.writeString(
        dbDir.resolve("NpcGaugeUnitValueByLevelInfo.xml"),
        "<allm><Levels><item><key value=\"10\"/><value value=\"100\"/></item></Levels></allm>");
    Files.writeString(dbDir.resolve("ArmorGaugeInfo.xml"), "<allm><Armor><item><Id value=\"SUPER_ARMOR\"/></item></Armor></allm>");
    Files.writeString(
        dbDir.resolve("ToughnessGaugeInfo.xml"),
        "<allm><ToughnessGaugeInfo><item><Id value=\"DEFAULT\"/>"
            + "<ArmorIcons><item><MaxToughnessGaugeValue value=\"100\"/></item></ArmorIcons>"
            + "</item></ToughnessGaugeInfo></allm>");
    Files.writeString(buffDir.resolve("StageBuff.xml"), "<allm><Buffs/></allm>");
    Files.writeString(dbDir.resolve("StatusDeltaInfo.xml"), "<allm><StatusDeltaInfos/></allm>");
    Files.writeString(stageDir.resolve(STAGE_MAZE + ".xml"), mazeStageXml());
    Files.writeString(dbDir.resolve("ParallelMazeInfo.xml"), mazeRulesXml());
  }

  private static String mazeStageXml() {
    return """
        <allm><Stage><item type="Apple::Sdb::StageInfo">
          <Id value="TestStageMaze"/>
          <StageType value="STAGE"/>
          <StartingSectorId value="Sector01"/>
          <Sectors>
            <item type="Apple::Sdb::Sector"><Id value="Sector01"/><SectorPath value="s1.sec"/><StartingPosition value="(0, 0, 0)"/><SectorCenterPosition value="(0, 0, 0)"/>
              <WarpGates><item type="Apple::Sdb::WarpGate"><Id value="GateNext"/><Position value="(10, 0)"/><Direction value="(1, 0, 0)"/></item></WarpGates>
              <PopInfos><item type="Apple::Sdb::SectorInfo::PopInfo"><NpcId value="Mob01"/><Position value="(0, 0, 0)"/><Direction value="(0, 0, 1)"/><LocationId value="Loc1"/><TeamId value="Enemy"/></item></PopInfos>
            </item>
            <item type="Apple::Sdb::Sector"><Id value="Sector02"/><SectorPath value="s2.sec"/><StartingPosition value="(0, 0, 0)"/><SectorCenterPosition value="(0, 0, 0)"/>
              <WarpGates><item type="Apple::Sdb::WarpGate"><Id value="GateNext"/><Position value="(10, 0)"/><Direction value="(1, 0, 0)"/></item></WarpGates>
              <PopInfos><item type="Apple::Sdb::SectorInfo::PopInfo"><NpcId value="Mob01"/><Position value="(0, 0, 0)"/><Direction value="(0, 0, 1)"/><LocationId value="Loc1"/><TeamId value="Enemy"/></item></PopInfos>
            </item>
            <item type="Apple::Sdb::Sector"><Id value="Sector03"/><SectorPath value="s3.sec"/><StartingPosition value="(0, 0, 0)"/><SectorCenterPosition value="(0, 0, 0)"/>
              <WarpGates><item type="Apple::Sdb::WarpGate"><Id value="GateNext"/><Position value="(10, 0)"/><Direction value="(1, 0, 0)"/></item></WarpGates>
              <PopInfos><item type="Apple::Sdb::SectorInfo::PopInfo"><NpcId value="Mob01"/><Position value="(0, 0, 0)"/><Direction value="(0, 0, 1)"/><LocationId value="Loc1"/><TeamId value="Enemy"/></item></PopInfos>
            </item>
            <item type="Apple::Sdb::Sector"><Id value="SectorBoss"/><SectorPath value="sb.sec"/><StartingPosition value="(0, 0, 0)"/><SectorCenterPosition value="(0, 0, 0)"/><IsBossSector value="true"/>
              <WarpGates><item type="Apple::Sdb::WarpGate"><Id value="GateNext"/><Position value="(10, 0)"/><Direction value="(1, 0, 0)"/></item></WarpGates>
              <PopInfos><item type="Apple::Sdb::SectorInfo::PopInfo"><NpcId value="Mob01"/><Position value="(0, 0, 0)"/><Direction value="(0, 0, 1)"/><LocationId value="Loc1"/><TeamId value="Enemy"/></item></PopInfos>
            </item>
          </Sectors>
        </item></Stage></allm>
        """;
  }

  private static String mazeRulesXml() {
    return """
        <allm><ParallelMazeInfo>
          <StageId value="TestStageMaze"/>
          <StageClearLimitMinutes value="10"/>
          <BossSectorOpenPoint value="100"/>
          <NpcPopValueRange value="(1, 2)"/>
          <NpcPopCountPerSector value="(1, 2)"/>
          <NpcPopCombineRadius value="5.0"/>
          <TimeOverRewardRate value="0.5"/>
          <DefaultClearStep value="1"/>
          <BonusStepCount value="1"/>
          <AbilityInfo><WithinTimeLimitClearPoint value="1"/><TimeoutClearPoint value="1"/><MaxPointLimit value="10"/></AbilityInfo>
          <SpecialBuffIds/>
          <StepInfos>
            <item><key value="1"/><value>
              <NpcLevel value="10"/><StageClearExp value="100"/><BossItemBundleId value=""/>
              <RequiredDPS value="0"/><EntranceFee value="100"/>
              <RequireItems><item><key value="Item_Maze_Ticket_01"/><value value="1"/></item></RequireItems>
            </value></item>
            <item><key value="2"/><value>
              <NpcLevel value="20"/><StageClearExp value="200"/><BossItemBundleId value=""/>
              <RequiredDPS value="0"/><EntranceFee value="200"/>
              <RequireItems><item><key value="Item_Maze_Ticket_01"/><value value="1"/></item></RequireItems>
            </value></item>
            <item><key value="5"/><value>
              <NpcLevel value="50"/><StageClearExp value="500"/><BossItemBundleId value=""/>
              <RequiredDPS value="0"/><EntranceFee value="500"/>
              <RequireItems><item><key value="Item_Maze_Ticket_01"/><value value="1"/></item></RequireItems>
            </value></item>
          </StepInfos>
          <MazeTypeInfos>
            <item><key value="1"/><value><StepRange value="(1, 10)"/><UpgradableAbilitySetIndex value="1"/></value></item>
          </MazeTypeInfos>
          <NpcRankInfos>
            <item><Rank value="NORMAL"/><PopCost value="1"/><PopProbability value="100"/>
              <SpecialBuffCount value="(0, 0)"/><SpecialBuffProbability value="0.0"/><ItemBundleId value="B1"/>
            </item>
          </NpcRankInfos>
          <CandidateStageInfos>
            <item><StageId value="TestStageMaze"/><BossSectorId value="SectorBoss"/><ExceptedSectorIds/></item>
          </CandidateStageInfos>
        </ParallelMazeInfo></allm>
        """;
  }

  private static void prepareCatalogSchema(Path dbPath) throws Exception {
    try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + dbPath);
        Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE ClassInfo(row_id INTEGER PRIMARY KEY, ClassType INTEGER, Id TEXT)");
      st.execute(
          "CREATE TABLE StageInfo(row_id INTEGER PRIMARY KEY, Id TEXT, StageType TEXT,"
              + " MinimumLevelToGetLicense TEXT, OpenAllDifficultiesByLevelUp TEXT, Level TEXT,"
              + " IsStageLevelByPlayer TEXT, EnterLevelRange TEXT, MaxDailyPlayCount TEXT,"
              + " RandomSector_Enable TEXT, src_file TEXT)");
      st.execute(
          "CREATE TABLE Sector(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT,"
              + " _ordinal TEXT, Id TEXT, StartingPosition TEXT, SectorPath TEXT,"
              + " SectorCenterPosition TEXT, IsBossSector TEXT)");
      st.execute(
          "CREATE TABLE PopInfo(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT,"
              + " _parent_type TEXT, _ordinal TEXT, NpcId TEXT, Position TEXT, Direction TEXT,"
              + " DefaultActionId TEXT, LocationId TEXT, TeamId TEXT)");
      st.execute("CREATE TABLE WarpGateLinkInfo(row_id INTEGER PRIMARY KEY, Id TEXT)");
      st.execute(
          "CREATE TABLE WarpGate(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT,"
              + " Id TEXT, StageId TEXT, SectorId TEXT, WarpGateId TEXT, Position TEXT, Direction TEXT)");
      st.execute("CREATE TABLE NpcInfo(row_id INTEGER PRIMARY KEY, Id TEXT, Type TEXT)");
      st.execute("CREATE TABLE locale_text(key TEXT PRIMARY KEY, zh TEXT)");
    }
  }

  private static void prepareRuntimeTables(Database db) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE IF NOT EXISTS gameplay_setting(key TEXT PRIMARY KEY, value TEXT)");
      st.execute("CREATE TABLE IF NOT EXISTS stage_difficulty_enum(name TEXT PRIMARY KEY, wire_value INTEGER UNIQUE)");
      st.execute("CREATE TABLE IF NOT EXISTS stage_difficulty_rule(stage_id TEXT, difficulty TEXT, PRIMARY KEY(stage_id, difficulty))");
      st.execute("CREATE TABLE IF NOT EXISTS stage_default_license(class_code TEXT, stage_id TEXT, difficulty TEXT, source TEXT)");
      st.execute("CREATE TABLE IF NOT EXISTS quest_stage_license_reward(quest_id TEXT, event TEXT, stage_id TEXT, difficulty TEXT, source TEXT)");
      st.execute("CREATE TABLE IF NOT EXISTS character_stage_license(character_id INTEGER, stage_id TEXT, difficulty TEXT, oid INTEGER UNIQUE, license_type TEXT, source TEXT, PRIMARY KEY(character_id, stage_id, difficulty))");
      st.execute("CREATE TABLE IF NOT EXISTS character_dungeon_entry(id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, stage_id TEXT NOT NULL, difficulty TEXT NOT NULL, origin_village TEXT, return_x REAL, return_y REAL, return_z REAL, return_dir_x REAL, return_dir_z REAL, entered_at TEXT NOT NULL)");
      st.execute("CREATE TABLE IF NOT EXISTS character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, tab INTEGER NOT NULL DEFAULT 0, slot INTEGER NOT NULL DEFAULT 0, item_id TEXT NOT NULL, stack_count INTEGER NOT NULL DEFAULT 1, equipped INTEGER NOT NULL DEFAULT 0)");
      st.execute("CREATE TABLE IF NOT EXISTS fatigue_rule(id INTEGER PRIMARY KEY, base_max INTEGER NOT NULL)");
      st.execute("INSERT OR IGNORE INTO fatigue_rule(id, base_max) VALUES(1, 70)");
      st.execute("CREATE TABLE IF NOT EXISTS vip_level_rule(level INTEGER PRIMARY KEY, min_point INTEGER NOT NULL DEFAULT 0, tier TEXT NOT NULL DEFAULT 'BRONZE', sub INTEGER NOT NULL DEFAULT 1)");
      st.execute("INSERT OR IGNORE INTO vip_level_rule(level, min_point, tier, sub) VALUES(1, 0, 'BRONZE', 1)");
      st.execute("CREATE TABLE IF NOT EXISTS vip_effect_status(vip_step TEXT, step_level INTEGER, status_key TEXT, status_value REAL)");
      st.execute("CREATE TABLE IF NOT EXISTS vip_fatigue_rule(vip_step TEXT, step_level INTEGER, bonus INTEGER NOT NULL DEFAULT 0)");
      st.execute("INSERT OR IGNORE INTO vip_fatigue_rule(vip_step, step_level, bonus) VALUES('BRONZE', 1, 0)");
      st.execute("CREATE TABLE IF NOT EXISTS account_vip(account_id INTEGER PRIMARY KEY, vip_point INTEGER NOT NULL DEFAULT 0, membership_expire TEXT)");
      st.execute("CREATE TABLE IF NOT EXISTS character_fatigue(character_id INTEGER PRIMARY KEY, business_day TEXT NOT NULL, base_spent INTEGER NOT NULL DEFAULT 0, membership_spent INTEGER NOT NULL DEFAULT 0)");
      st.execute("CREATE TABLE IF NOT EXISTS stage_combat_power_setting(key TEXT PRIMARY KEY, value REAL NOT NULL)");
      st.execute("CREATE TABLE IF NOT EXISTS stage_combat_power_critical_requirement(stage_level INTEGER PRIMARY KEY, required_critical REAL NOT NULL)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS p4_solo_endgame_progress("
              + "character_id INTEGER NOT NULL, mode TEXT NOT NULL, content_id TEXT NOT NULL,"
              + " period TEXT NOT NULL, clear_count INTEGER NOT NULL DEFAULT 0,"
              + " updated_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP,"
              + " PRIMARY KEY(character_id, mode, content_id, period))");
    }
  }

  private static void seedFixtureData(GameContext ctx) throws Exception {
    String today = DailyGrants.businessDay().toString();
    execSql(ctx,
        "INSERT INTO ClassInfo(row_id, ClassType, Id) VALUES(1, 10, 'Warrior')",
        "INSERT OR IGNORE INTO stage_difficulty_enum(name, wire_value) VALUES('NORMAL', 1)",
        "INSERT INTO StageInfo(row_id,Id,StageType,MinimumLevelToGetLicense,"
            + "OpenAllDifficultiesByLevelUp,Level,IsStageLevelByPlayer,EnterLevelRange,"
            + "MaxDailyPlayCount,RandomSector_Enable,src_file) VALUES"
            + " (1,'TestVillage','VILLAGE','1','true','1','false','(1,99)','0','false','v.xml'),"
            + " (2,'TestStageMaze','STAGE','1','true','10','false','(1,99)','0','false','m.xml'),"
            + " (3,'TestStageRandom','STAGE','1','true','10','false','(1,99)','0','true','r.xml')",
        "INSERT INTO Sector(row_id,_parent_table,_parent_row_id,_ordinal,Id,StartingPosition,SectorPath,SectorCenterPosition,IsBossSector) VALUES"
            + " (1,'StageInfo','1','0','Sector01','(0, 0, 0)','v.sec','(0, 0, 0)','false'),"
            + " (2,'StageInfo','2','0','Sector01','(0, 0, 0)','s1.sec','(0, 0, 0)','false'),"
            + " (3,'StageInfo','2','1','Sector02','(0, 0, 0)','s2.sec','(0, 0, 0)','false'),"
            + " (4,'StageInfo','2','2','Sector03','(0, 0, 0)','s3.sec','(0, 0, 0)','false'),"
            + " (5,'StageInfo','2','3','SectorBoss','(0, 0, 0)','sb.sec','(0, 0, 0)','true'),"
            + " (6,'StageInfo','3','0','Sector01','(0, 0, 0)','r.sec','(0, 0, 0)','false')",
        "INSERT INTO PopInfo(row_id,_parent_table,_parent_row_id,_parent_type,_ordinal,NpcId,"
            + "Position,Direction,LocationId,TeamId) VALUES"
            + " (1,'Sector','2','Apple::Sdb::Sector','0','Mob01','(0, 0, 0)','(0, 0, 1)','Loc1','Enemy'),"
            + " (2,'Sector','3','Apple::Sdb::Sector','0','Mob01','(0, 0, 0)','(0, 0, 1)','Loc1','Enemy'),"
            + " (3,'Sector','4','Apple::Sdb::Sector','0','Mob01','(0, 0, 0)','(0, 0, 1)','Loc1','Enemy'),"
            + " (4,'Sector','5','Apple::Sdb::Sector','0','Mob01','(0, 0, 0)','(0, 0, 1)','Loc1','Enemy'),"
            + " (5,'Sector','6','Apple::Sdb::Sector','0','Mob01','(0, 0, 0)','(0, 0, 1)','Loc1','Enemy')",
        "INSERT OR REPLACE INTO stage_difficulty_rule(stage_id, difficulty) SELECT Id, 'NORMAL' FROM StageInfo",
        "INSERT OR REPLACE INTO gameplay_setting(key, value) VALUES"
            + " ('stage_license.level_unlock','true'),"
            + " ('warp_spawn_margin','2.0'),"
            + " ('dungeon_entry.enforce_fatigue_in_solo','false')",
        "INSERT INTO account(id, login, password_hash) VALUES(1, 'u1', 'h')",
        "INSERT INTO game_character(id, account_id, slot_index, name, class_id, level, gold)"
            + " VALUES(1, 1, 0, 'Hero1', 10, 60, 2000)",
        "INSERT INTO character_fatigue(character_id, business_day, base_spent, membership_spent)"
            + " VALUES(1, '" + today + "', 0, 0)",
        "INSERT INTO character_inventory(character_id, tab, slot, item_id, stack_count, equipped)"
            + " VALUES(1, 0, 0, '" + TICKET_ID + "', 5, 0)");
    ctx.stageLicenses().refresh(1);
  }

  private static void execSql(GameContext ctx, String... statements) throws Exception {
    try (Connection conn = ctx.database().open(); Statement st = conn.createStatement()) {
      for (String sql : statements) {
        st.execute(sql);
      }
    }
  }

  private static int queryInt(GameContext ctx, String sql) throws Exception {
    try (Connection conn = ctx.database().open();
        PreparedStatement ps = conn.prepareStatement(sql);
        ResultSet rs = ps.executeQuery()) {
      return rs.next() ? rs.getInt(1) : 0;
    }
  }

  private static int queryTicketCount(GameContext ctx, long characterId) throws Exception {
    return queryInt(
        ctx,
        "SELECT COALESCE(SUM(stack_count), 0) FROM character_inventory WHERE character_id="
            + characterId + " AND item_id='" + TICKET_ID + "'");
  }

  private static void deleteRecursive(Path root) throws Exception {
    if (!Files.exists(root)) {
      return;
    }
    try (var stream = Files.walk(root)) {
      for (Path path : stream.sorted(Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(path);
      }
    }
  }
}
