// 【模块职责】500 加密 TCP 机器人同城 10Hz 跑图、主城发言与批量看装三路实弹压测及断连 AOI 零残留校验。
// 【上游入口与下游输出】启动真实 TcpService + GameContext + GameHandler，输出 AOI 扇出、S2C 吞吐、EventLoop 延迟、GC 占比与清理结果。
// 【线程模型与不变量】500 个独立 Netty TCP 客户端各自持有独立 SboxCryptor 流密码态；finally 彻底关闭线程组与临时目录。
// 【安全修改指南（供人类与轻量 AI 阅读）】压测只依赖公共接口与最小反射读取网格残留数，严禁修改任何存量生产文件。
package org.jfzr.loadlab;

import io.netty.bootstrap.Bootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOption;
import io.netty.channel.EventLoop;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.nio.NioIoHandler;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioSocketChannel;
import java.io.IOException;
import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.config.ServerConfig;
import org.jfzr.crypto.SboxCryptor;
import org.jfzr.data.Database;
import org.jfzr.protocol.NpcClassifier;
import org.jfzr.feature.P12InventoryTransformService;
import org.jfzr.game.GameContext;
import org.jfzr.handler.GameHandler;
import org.jfzr.net.TcpService;
import org.jfzr.net.aoi.SpatialAoiGrid;
import org.jfzr.net.aoi.VillagePositionStream;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.RoleBusinessFrames;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.protocol.WhoAreYou;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class BotSwarm500TownAoiLoadTest {
  private static final int BOT_COUNT = 500;
  private static final int CONNECT_BATCH = 50;
  private static final int MOVE_TICKS = 30;
  private static final long TICK_INTERVAL_MS = 100L;
  private static final String TOWN_NAME = "TownA";
  private static final String SECTOR_NAME = "Square";
  private static final int OP_VILLAGE_POSITIONS = 3872;
  private static final int OP_BROADCAST_TO_WORLD = 0x4E4A;
  private static final int OP_OTHER_PLAYER_DETAIL_C2S = P12InventoryTransformService.OP_OTHER_PLAYER_DETAIL;
  private static final int OP_OTHER_PLAYER_DETAIL_S2C = 0x2F5A;

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }

  private static final class Metrics {
    final AtomicLong s2cTotalFrames = new AtomicLong();
    final AtomicLong s2cTotalBytes = new AtomicLong();
    final AtomicLong frames3872 = new AtomicLong();
    final AtomicLong bytes3872 = new AtomicLong();
    final AtomicLong maxFrame3872 = new AtomicLong();
    final AtomicLong framesA8B2 = new AtomicLong();
    final AtomicLong bytesA8B2 = new AtomicLong();
    final AtomicLong framesChat = new AtomicLong();
    final AtomicLong framesInspectReply = new AtomicLong();
    final AtomicLong c2sMoveSent = new AtomicLong();
    final AtomicLong c2sInspectSent = new AtomicLong();
    final AtomicLong c2sChatDispatched = new AtomicLong();
    final AtomicInteger protocolErrors = new AtomicInteger();

    void recordFrame(int opcode, int frameBytes) {
      s2cTotalFrames.incrementAndGet();
      s2cTotalBytes.addAndGet(frameBytes);
      if (opcode == OP_VILLAGE_POSITIONS) {
        frames3872.incrementAndGet();
        bytes3872.addAndGet(frameBytes);
        maxFrame3872.accumulateAndGet(frameBytes, Math::max);
      } else if (opcode == VillagePositionStream.OP_POSITION_SYNC) {
        framesA8B2.incrementAndGet();
        bytesA8B2.addAndGet(frameBytes);
      } else if (opcode == OP_BROADCAST_TO_WORLD) {
        framesChat.incrementAndGet();
      } else if (opcode == OP_OTHER_PLAYER_DETAIL_S2C) {
        framesInspectReply.incrementAndGet();
      }
    }
  }

  private static final class BotClient {
    final int index;
    final String account;
    final String charName;
    final int serial;
    int characterId;
    long accountId;
    float posX;
    float posZ;
    int clientTs = 1000;
    volatile Channel channel;
    volatile int localPort;
    SboxCryptor clientEnc;
    SboxCryptor clientDec;
    volatile boolean handshakeDone;
    volatile Session serverSession;
    private byte[] acc = new byte[4096];
    private int accLen;

    BotClient(int index, float startX, float startZ) {
      this.index = index;
      this.account = String.format(Locale.ROOT, "l095_bot_%03d", index);
      this.charName = String.format(Locale.ROOT, "L095Bot%03d", index);
      this.serial = 20000 + index;
      this.posX = startX;
      this.posZ = startZ;
    }

    void onBytes(ByteBuf buf, CountDownLatch handshakeLatch, Metrics metrics) {
      int readable = buf.readableBytes();
      if (readable <= 0) {
        return;
      }
      if (accLen + readable > acc.length) {
        acc = Arrays.copyOf(acc, Math.max(acc.length * 2, accLen + readable));
      }
      buf.readBytes(acc, accLen, readable);
      accLen += readable;

      int offset = 0;
      while (accLen - offset >= FrameCodec.HEADER_LEN) {
        int totalLen = (acc[offset] & 0xFF) | ((acc[offset + 1] & 0xFF) << 8);
        if (totalLen < FrameCodec.HEADER_LEN || totalLen > FrameCodec.MAX_FRAME_U16) {
          metrics.protocolErrors.incrementAndGet();
          accLen = 0;
          return;
        }
        if (accLen - offset < totalLen) {
          break;
        }
        byte[] frame = Arrays.copyOfRange(acc, offset, offset + totalLen);
        offset += totalLen;
        processFrame(frame, handshakeLatch, metrics);
      }
      if (offset > 0) {
        int remain = accLen - offset;
        if (remain > 0) {
          System.arraycopy(acc, offset, acc, 0, remain);
        }
        accLen = remain;
      }
    }

    private void processFrame(byte[] frame, CountDownLatch handshakeLatch, Metrics metrics) {
      if (!handshakeDone) {
        int opcode = FrameCodec.peekOpcode(frame);
        if (opcode != WhoAreYou.OPCODE) {
          metrics.protocolErrors.incrementAndGet();
          return;
        }
        byte[] body = Arrays.copyOfRange(frame, FrameCodec.HEADER_LEN, frame.length);
        WhoAreYou.Parsed parsed = WhoAreYou.parse(body);
        if (parsed.gameServiceType() != WhoAreYou.GST_GAME) {
          metrics.protocolErrors.incrementAndGet();
          return;
        }
        clientEnc = SboxCryptor.forServerDownlink(parsed.decKey());
        clientDec = SboxCryptor.forClientUplink(parsed.encKey());
        handshakeDone = true;
        handshakeLatch.countDown();
        return;
      }
      clientDec.decodeInPlace(frame, FrameCodec.CRYPT_OFFSET, frame.length - FrameCodec.CRYPT_OFFSET);
      int opcode = FrameCodec.peekOpcode(frame);
      metrics.recordFrame(opcode, frame.length);
    }

    void sendEncrypted(Packet packet) {
      Channel ch = channel;
      if (ch == null || !ch.isActive() || !handshakeDone) {
        return;
      }
      byte[] raw =
          FrameCodec.assemble(
              FrameCodec.HASH_NETSTREAM,
              packet.opcode(),
              FrameCodec.tail(packet.opcode(), packet.body()));
      ch.eventLoop()
          .execute(
              () -> {
                if (!ch.isActive()) {
                  return;
                }
                clientEnc.encodeInPlace(raw, FrameCodec.CRYPT_OFFSET, raw.length - FrameCodec.CRYPT_OFFSET);
                ch.writeAndFlush(Unpooled.wrappedBuffer(raw));
              });
    }
  }

  public static void main(String[] args) throws Exception {
    String prevPerIp = System.getProperty("jfzr.net.maxConnectionsPerIp");
    String prevGlobal = System.getProperty("jfzr.net.maxConnections");
    System.setProperty("jfzr.net.maxConnectionsPerIp", "1024");
    System.setProperty("jfzr.net.maxConnections", "2048");

    Path tempDir = Files.createTempDirectory("l095-500bot-aoi-");
    Path dbPath = tempDir.resolve("l095_500bot.db");
    Path resDir =
        Files.isDirectory(Path.of("resource-minimal"))
            ? Path.of("resource-minimal")
            : Path.of("../resource-minimal");

    ServerConfig base = ServerConfig.load();
    ServerConfig config =
        new ServerConfig(
            "127.0.0.1",
            base.worldStatusPort(),
            base.gatewayPort(),
            base.gamePort(),
            dbPath.toString(),
            resDir.toAbsolutePath().toString(),
            base.frameMode(),
            base.frameDumpLimit(),
            base.worldName(),
            base.worldStatusText(),
            base.advertiseHost(),
            "WARN",
            base.worldStatusReplyEnabled(),
            base.worldStatusReplyOp(),
            base.handshakeReplyEnabled(),
            base.loginBatchReplayEnabled(),
            base.loginBatchReplyIndices(),
            false,
            base.autoAdvanceSec(),
            base.roleListFrom(),
            base.roleListTo(),
            60,
            false,
            base.worldStatusPushHex(),
            base.soloBalance());

    EventLoopGroup serverBoss = TcpService.createSharedBoss();
    EventLoopGroup serverWorker = TcpService.createSharedWorker();
    EventLoopGroup clientGroup = new MultiThreadIoEventLoopGroup(4, NioIoHandler.newFactory());
    List<BotClient> bots = new ArrayList<>(BOT_COUNT);
    Metrics metrics = new Metrics();

    try (Database gameDb = new Database(dbPath.toString(), config.soloBalance())) {
      gameDb.applySchema();
      try (Connection conn = gameDb.open();
          Statement st = conn.createStatement()) {
        st.execute("PRAGMA synchronous = OFF");
      }

      Constructor<GameContext> ctor =
          GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
      ctor.setAccessible(true);

      try (GameContext ctx = ctor.newInstance(config, gameDb)) {
        GameHandler handler = new GameHandler(ctx);
        prepareBotsAndDb(ctx, bots);

        try (TcpService tcp =
            new TcpService("127.0.0.1", 0, Stage.GAME, handler, ctx, serverBoss, serverWorker)) {
          tcp.start();
          int port = tcp.port();

          connect500Bots(port, clientGroup, bots, metrics);
          bindTownSessionsAndAoi(ctx, handler, bots);

          List<Double> eventLoopLagMs = new CopyOnWriteArrayList<>();
          List<Double> tickProcessMs = new ArrayList<>(MOVE_TICKS);
          long gcTimeBefore = totalGcTimeMs();
          long gcCountBefore = totalGcCount();
          long loadStartNs = System.nanoTime();

          runConcurrentLoad(handler, serverWorker, bots, metrics, eventLoopLagMs, tickProcessMs);

          Thread.sleep(350L);
          long loadElapsedNs = System.nanoTime() - loadStartNs;
          long gcTimeDelta = totalGcTimeMs() - gcTimeBefore;
          long gcCountDelta = totalGcCount() - gcCountBefore;

          int aliveClients = countAliveClients(bots);
          int aliveSessions = ctx.sessions().size();
          double survivalPct = (aliveClients * 100.0) / BOT_COUNT;

          printTelemetryReport(
              loadElapsedNs,
              aliveClients,
              aliveSessions,
              survivalPct,
              metrics,
              eventLoopLagMs,
              tickProcessMs,
              gcCountDelta,
              gcTimeDelta);

          require(aliveClients == BOT_COUNT, "bot TCP survival < 500: " + aliveClients);
          require(aliveSessions == BOT_COUNT, "server session survival < 500: " + aliveSessions);
          require(metrics.protocolErrors.get() == 0, "Sbox/framing protocol errors: " + metrics.protocolErrors.get());
          require(metrics.frames3872.get() > 0, "expected non-zero 3872 AOI position stream frames");
          require(metrics.framesA8B2.get() > 0, "expected non-zero 0xA8B2 direct movement frames");
          require(metrics.framesChat.get() > 0, "expected non-zero 0x4E4A town chat frames");
          require(metrics.framesInspectReply.get() > 0, "expected non-zero 0x2F5A equipment inspect replies");

          disconnectAllAndVerifyZeroResidual(ctx, handler, bots);
        }
      }
    } finally {
      NpcClassifier.bindDatabase(null);
      TcpService.shutdownGroup(clientGroup);
      TcpService.shutdownGroup(serverBoss);
      TcpService.shutdownGroup(serverWorker);
      restoreProp("jfzr.net.maxConnectionsPerIp", prevPerIp);
      restoreProp("jfzr.net.maxConnections", prevGlobal);
      deleteRecursively(tempDir);
    }
    System.out.println("ALL PASS: BotSwarm500TownAoiLoadTest");
  }

  private static void prepareBotsAndDb(GameContext ctx, List<BotClient> bots) throws Exception {
    for (int i = 0; i < BOT_COUNT; i++) {
      // 25x20 plaza grid spaced 6m apart (60 world units at 10 units/m) -> dense multi-tier overlap.
      float startX = (i % 25) * 60f;
      float startZ = (i / 25) * 60f;
      BotClient bot = new BotClient(i, startX, startZ);
      long accId = ctx.accounts().findOrCreate(bot.account, "").id();
      int charId = Math.toIntExact(ctx.characters().create(accId, 0, bot.charName, 1).id());
      bot.accountId = accId;
      bot.characterId = charId;
      bots.add(bot);
    }
  }

  private static void connect500Bots(
      int port, EventLoopGroup clientGroup, List<BotClient> bots, Metrics metrics)
      throws InterruptedException {
    CountDownLatch handshakeLatch = new CountDownLatch(BOT_COUNT);
    Bootstrap bootstrap =
        new Bootstrap()
            .group(clientGroup)
            .channel(NioSocketChannel.class)
            .option(ChannelOption.TCP_NODELAY, true)
            .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, 10_000);

    for (int start = 0; start < BOT_COUNT; start += CONNECT_BATCH) {
      int end = Math.min(BOT_COUNT, start + CONNECT_BATCH);
      List<ChannelFuture> futures = new ArrayList<>(end - start);
      for (int i = start; i < end; i++) {
        BotClient bot = bots.get(i);
        Bootstrap perBot =
            bootstrap
                .clone()
                .handler(
                    new ChannelInitializer<SocketChannel>() {
                      @Override
                      protected void initChannel(SocketChannel ch) {
                        ch.pipeline()
                            .addLast(
                                new ChannelInboundHandlerAdapter() {
                                  @Override
                                  public void channelRead(ChannelHandlerContext ctx, Object msg) {
                                    ByteBuf buf = (ByteBuf) msg;
                                    try {
                                      bot.onBytes(buf, handshakeLatch, metrics);
                                    } finally {
                                      buf.release();
                                    }
                                  }
                                });
                      }
                    });
        ChannelFuture f = perBot.connect("127.0.0.1", port);
        f.addListener(
            done -> {
              if (done.isSuccess()) {
                bot.channel = f.channel();
                bot.localPort = ((InetSocketAddress) f.channel().localAddress()).getPort();
              }
            });
        futures.add(f);
      }
      for (ChannelFuture f : futures) {
        require(f.await(10, TimeUnit.SECONDS) && f.isSuccess(), "TCP connect failed: " + f.cause());
      }
    }
    require(
        handshakeLatch.await(15, TimeUnit.SECONDS),
        "WhoAreYou(gst=2) handshake timed out, remaining=" + handshakeLatch.getCount());
  }

  private static void bindTownSessionsAndAoi(
      GameContext ctx, GameHandler handler, List<BotClient> bots) throws Exception {
    // Wait briefly until SessionManager reflects all 500 accepted server channels.
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
    while (ctx.sessions().size() < BOT_COUNT && System.nanoTime() < deadline) {
      Thread.sleep(20L);
    }
    require(ctx.sessions().size() == BOT_COUNT, "expected 500 server sessions, got " + ctx.sessions().size());

    Map<Integer, Session> byRemotePort = new HashMap<>(BOT_COUNT * 2);
    for (Session s : ctx.sessions().byStage(Stage.GAME)) {
      InetSocketAddress remote = (InetSocketAddress) s.channel().remoteAddress();
      byRemotePort.put(remote.getPort(), s);
    }

    VillagePositionStream stream = reflectField(handler, "villagePositions", VillagePositionStream.class);
    SpatialAoiGrid.Scenes aoiScenes = reflectField(handler, "aoi", SpatialAoiGrid.Scenes.class);

    for (BotClient bot : bots) {
      Session s = byRemotePort.get(bot.localPort);
      require(s != null, "missing server session for bot " + bot.index);
      bot.serverSession = s;
      s.account(bot.account);
      s.accountId(bot.accountId);
      s.characterId(bot.characterId);
      require(ctx.sessions().claimAccountOwnership(s) == null, "claimAccountOwnership failed for " + bot.account);
      s.playerSerial(bot.serial);
      s.villageEntry(true);
      s.currentStage(TOWN_NAME);
      s.combatSector(SECTOR_NAME);
      s.identityFrameSent(true);
      s.villageASent(true);
      RoleBusinessFrames.Scene scene =
          new RoleBusinessFrames.Scene(
              bot.serial, 1, 1, "town", bot.posX, 0f, bot.posZ, 0f, 0f, 1f, 1f, 1f, 1f, 4, false, true);
      s.sceneIdentity(scene);
      s.scenePosition(new float[] {bot.posX, 0f, bot.posZ});
      s.sceneDirection(new float[] {0f, 0f, 1f});
      aoiScenes.update(s);
      stream.syncAuthoritativePosition(s, new float[] {bot.posX, 0f, bot.posZ});
    }

    // Mutually introduce bots within 90m (900 world units) so 3872 tiered AOI stream fires authentically.
    double outerSq = 900.0 * 900.0;
    for (int i = 0; i < BOT_COUNT; i++) {
      BotClient viewer = bots.get(i);
      for (int j = 0; j < BOT_COUNT; j++) {
        if (i == j) {
          continue;
        }
        BotClient peer = bots.get(j);
        double dx = viewer.posX - peer.posX;
        double dz = viewer.posZ - peer.posZ;
        if (dx * dx + dz * dz <= outerSq) {
          Session ps = peer.serverSession;
          stream.introduced(
              viewer.serverSession, ps, ps.sceneIdentity(), ps.scenePosition(), ps.sceneDirection());
        }
      }
    }
  }

  private static void runConcurrentLoad(
      GameHandler handler,
      EventLoopGroup serverWorker,
      List<BotClient> bots,
      Metrics metrics,
      List<Double> eventLoopLagMs,
      List<Double> tickProcessMs)
      throws InterruptedException {
    List<EventLoop> workerLoops = new ArrayList<>();
    for (var exec : serverWorker) {
      if (exec instanceof EventLoop loop) {
        workerLoops.add(loop);
      }
    }

    for (int tick = 0; tick < MOVE_TICKS; tick++) {
      long tickStartNs = System.nanoTime();

      // Probe server EventLoop queue delay concurrently with traffic.
      for (EventLoop loop : workerLoops) {
        long submittedNs = System.nanoTime();
        loop.execute(() -> eventLoopLagMs.add((System.nanoTime() - submittedNs) / 1_000_000.0));
      }

      // Stream 1: All 500 bots send 10Hz encrypted 0xA8B2 town movement uplinks.
      float step = (tick % 2 == 0) ? 3.0f : -3.0f;
      for (BotClient bot : bots) {
        bot.posX += step;
        bot.clientTs += 100;
        Packet movePkt =
            VillagePositionStream.encodePositionSync(
                bot.serial, new float[] {bot.posX, 0f, bot.posZ}, bot.clientTs);
        bot.sendEncrypted(movePkt);
        metrics.c2sMoveSent.incrementAndGet();
      }

      // Stream 2: Town chat bursts (every 5 ticks, 10 bots broadcast to town).
      if (tick % 5 == 0) {
        int base = (tick * 10) % BOT_COUNT;
        for (int k = 0; k < 10; k++) {
          BotClient speaker = bots.get((base + k) % BOT_COUNT);
          handler.handleSlashOrGmCommand(
              speaker.serverSession, "/village L095 plaza stress tick=" + tick + " bot=" + speaker.index);
          metrics.c2sChatDispatched.incrementAndGet();
        }
      }

      // Stream 3: Batch equipment inspect (every 2 ticks, 25 bots send encrypted 0xC7FE).
      if (tick % 2 == 0) {
        int base = (tick * 25) % BOT_COUNT;
        for (int k = 0; k < 25; k++) {
          BotClient viewer = bots.get((base + k) % BOT_COUNT);
          BotClient target = bots.get((base + k + 7) % BOT_COUNT);
          byte[] inspectBody = RoleListBuilder.wstr(target.charName);
          viewer.sendEncrypted(new Packet(OP_OTHER_PLAYER_DETAIL_C2S, inspectBody));
          metrics.c2sInspectSent.incrementAndGet();
        }
      }

      double elapsedMs = (System.nanoTime() - tickStartNs) / 1_000_000.0;
      tickProcessMs.add(elapsedMs);

      long remainMs = TICK_INTERVAL_MS - (long) elapsedMs;
      if (remainMs > 0) {
        Thread.sleep(remainMs);
      }
    }
  }

  private static void disconnectAllAndVerifyZeroResidual(
      GameContext ctx, GameHandler handler, List<BotClient> bots) throws Exception {
    List<ChannelFuture> closes = new ArrayList<>(BOT_COUNT);
    for (BotClient bot : bots) {
      if (bot.channel != null) {
        closes.add(bot.channel.close());
      }
    }
    for (ChannelFuture f : closes) {
      f.await(5, TimeUnit.SECONDS);
    }

    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
    while (ctx.sessions().size() > 0 && System.nanoTime() < deadline) {
      Thread.sleep(25L);
    }
    // Give EventLoop disconnect tasks a brief settle window.
    Thread.sleep(100L);

    int residualSessions = ctx.sessions().size();
    SpatialAoiGrid.Scenes aoiScenes = reflectField(handler, "aoi", SpatialAoiGrid.Scenes.class);
    SpatialAoiGrid<?> scenesGrid = reflectField(aoiScenes, "grid", SpatialAoiGrid.class);
    VillagePositionStream stream = reflectField(handler, "villagePositions", VillagePositionStream.class);
    SpatialAoiGrid<?> movementGrid = reflectField(stream, "movementGrid", SpatialAoiGrid.class);

    int residualScenesNodes = scenesGrid.size();
    int residualMovementNodes = movementGrid.size();
    System.out.printf(
        Locale.ROOT,
        "[L095-CLEANUP] sessions=%d SpatialAoiGrid.Scenes=%d VillagePositionStream.movementGrid=%d%n",
        residualSessions,
        residualScenesNodes,
        residualMovementNodes);

    require(residualSessions == 0, "residual sessions after disconnect: " + residualSessions);
    require(residualScenesNodes == 0, "SpatialAoiGrid.Scenes residual nodes != 0: " + residualScenesNodes);
    require(residualMovementNodes == 0, "VillagePositionStream.movementGrid residual nodes != 0: " + residualMovementNodes);
  }

  private static void printTelemetryReport(
      long loadElapsedNs,
      int aliveClients,
      int aliveSessions,
      double survivalPct,
      Metrics m,
      List<Double> eventLoopLagMs,
      List<Double> tickProcessMs,
      long gcCount,
      long gcTimeMs) {
    double elapsedSec = Math.max(0.001, loadElapsedNs / 1_000_000_000.0);
    double elapsedMs = elapsedSec * 1000.0;
    double avg3872 = m.frames3872.get() == 0 ? 0.0 : (double) m.bytes3872.get() / m.frames3872.get();
    double mb3872 = m.bytes3872.get() / (1024.0 * 1024.0);
    double totalS2cMb = m.s2cTotalBytes.get() / (1024.0 * 1024.0);
    double gcRatioPct = (gcTimeMs * 100.0) / elapsedMs;

    double[] loopP = percentiles(eventLoopLagMs);
    double[] tickP = percentiles(tickProcessMs);

    System.out.println("=== L095 500-Bot Town AOI Load Telemetry ===");
    System.out.printf(
        Locale.ROOT,
        "Survival        : %d/%d (%.1f%%) | serverSessions=%d | protocolErrors=%d%n",
        aliveClients, BOT_COUNT, survivalPct, aliveSessions, m.protocolErrors.get());
    System.out.printf(
        Locale.ROOT,
        "Duration        : %.2fs | C2S move=%d chat=%d inspect=%d%n",
        elapsedSec, m.c2sMoveSent.get(), m.c2sChatDispatched.get(), m.c2sInspectSent.get());
    System.out.printf(
        Locale.ROOT,
        "AOI 3872 Stream : frames=%d | avg=%.1fB | max=%dB | total=%.2fMB%n",
        m.frames3872.get(), avg3872, m.maxFrame3872.get(), mb3872);
    System.out.printf(
        Locale.ROOT,
        "Direct 0xA8B2   : frames=%d | total=%.2fMB | Chat(0x4E4A)=%d | InspectReply(0x2F5A)=%d%n",
        m.framesA8B2.get(),
        m.bytesA8B2.get() / (1024.0 * 1024.0),
        m.framesChat.get(),
        m.framesInspectReply.get());
    System.out.printf(
        Locale.ROOT,
        "S2C Throughput  : frames=%d | total=%.2fMB | rate=%.2fMB/s%n",
        m.s2cTotalFrames.get(), totalS2cMb, totalS2cMb / elapsedSec);
    System.out.printf(
        Locale.ROOT,
        "EventLoop Queue : p50=%.3fms | p95=%.3fms | p99=%.3fms (samples=%d)%n",
        loopP[0], loopP[1], loopP[2], eventLoopLagMs.size());
    System.out.printf(
        Locale.ROOT,
        "Tick Dispatch   : p50=%.3fms | p95=%.3fms | p99=%.3fms (ticks=%d)%n",
        tickP[0], tickP[1], tickP[2], tickProcessMs.size());
    System.out.printf(
        Locale.ROOT,
        "GC Overhead     : collections=%d | pause=%dms | ratio=%.2f%%%n",
        gcCount, gcTimeMs, gcRatioPct);
  }

  private static double[] percentiles(List<Double> values) {
    if (values.isEmpty()) {
      return new double[] {0.0, 0.0, 0.0};
    }
    List<Double> sorted = new ArrayList<>(values);
    sorted.sort(Comparator.naturalOrder());
    return new double[] {
      sorted.get(Math.min(sorted.size() - 1, (int) Math.floor(sorted.size() * 0.50))),
      sorted.get(Math.min(sorted.size() - 1, (int) Math.floor(sorted.size() * 0.95))),
      sorted.get(Math.min(sorted.size() - 1, (int) Math.floor(sorted.size() * 0.99)))
    };
  }

  private static int countAliveClients(List<BotClient> bots) {
    int alive = 0;
    for (BotClient bot : bots) {
      if (bot.channel != null && bot.channel.isActive() && bot.handshakeDone) {
        alive++;
      }
    }
    return alive;
  }

  private static long totalGcTimeMs() {
    long total = 0L;
    for (GarbageCollectorMXBean bean : ManagementFactory.getGarbageCollectorMXBeans()) {
      long t = bean.getCollectionTime();
      if (t > 0) {
        total += t;
      }
    }
    return total;
  }

  private static long totalGcCount() {
    long total = 0L;
    for (GarbageCollectorMXBean bean : ManagementFactory.getGarbageCollectorMXBeans()) {
      long c = bean.getCollectionCount();
      if (c > 0) {
        total += c;
      }
    }
    return total;
  }

  private static <T> T reflectField(Object target, String fieldName, Class<T> type) throws Exception {
    Field f = target.getClass().getDeclaredField(fieldName);
    f.setAccessible(true);
    return type.cast(f.get(target));
  }

  private static void restoreProp(String key, String previous) {
    if (previous == null) {
      System.clearProperty(key);
    } else {
      System.setProperty(key, previous);
    }
  }

  private static void deleteRecursively(Path root) throws IOException {
    if (root == null || !Files.exists(root)) {
      return;
    }
    try (var stream = Files.walk(root)) {
      stream.sorted(Comparator.reverseOrder()).forEach(path -> {
        try {
          Files.deleteIfExists(path);
        } catch (IOException ignored) {
          // Best-effort cleanup of temp directory.
        }
      });
    }
  }
}
