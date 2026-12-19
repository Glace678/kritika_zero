/*
 * 【模块职责】验证合法关卡首次入场与普通重开走所属事件循环而不等待战斗监视器。
 * 【上游入口与下游输出】真实 GameHandler 使用固定 Ep01 静态夹具，下行原生门和演员帧由另一事件循环接收。
 * 【线程模型与不变量】独立线程持锁；新 run/代际切换后不再发送前一轮的延迟尾帧。
 * 【安全修改指南】只使用固定未含玩家数据的种子副本，不运行完整服或正式结算。
 */
package org.jfzr.data;

import io.netty.bootstrap.Bootstrap;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.local.LocalAddress;
import io.netty.channel.local.LocalChannel;
import io.netty.channel.local.LocalIoHandler;
import io.netty.channel.local.LocalServerChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.jfzr.config.ServerConfig;
import org.jfzr.game.GameContext;
import org.jfzr.handler.GameHandler;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.ItemHash;
import org.jfzr.protocol.NpcSpawnCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.protocol.StageLifecycleNativeCodec;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;
import org.jfzr.world.quest.QuestXmlCorpus;

public final class OrdinaryRoomRestartOwnerRegression {
  private static final String SEED = "704d90b306d3142684ec462769dac47a301d222a715934aa9ca1499dc8ac0b07";
  private static final int START = 0x8D99;
  private static final int BASE = 0xF704;
  private static final int LOAD_END = 0x9F65;

  public static void main(String[] args) throws Exception {
    var original = Path.of(args[2]).toRealPath();
    var scratch = Path.of(args[1]).toRealPath();
    var seed = Path.of(args[0]).toRealPath();
    need(!scratch.startsWith(original) && scratch.getFileName().toString().startsWith("owned-loop-"),
        "private test scratch required");
    need(SEED.equals(QuestXmlCorpus.digest(seed)), "wrong approved zero-player seed");
    var db = Files.copy(seed, scratch.resolve("test-only.db"));
    System.setProperty("jfzr.db.path", db.toString());
    System.setProperty("jfzr.resource.root", Path.of(args[3]).toRealPath().toString());
    System.setProperty("jfzr.frame.mode", "framed");
    try (var database = new Database(db.toString())) {
      setup(database, original);
    }
    var config = ServerConfig.load();
    var create = GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
    create.setAccessible(true);
    try (var game = create.newInstance(config, new Database(db.toString(), config.soloBalance()))) {
      game.preloadStages();
      exercise(game);
    }
  }

  private static void setup(Database database, Path original) throws Exception {
    database.applySchema();
    try (var connection = database.open(); var statement = connection.createStatement()) {
      statement.execute("ALTER TABLE character_progress ADD COLUMN tutorial_end_at TEXT");
      for (String resource : List.of("/gameplay_defaults.sql", "/quest_runtime_defaults.sql",
          "/quest_auxiliary_defaults.sql", "/inventory_capacity_defaults.sql", "/promotion_defaults.sql")) {
        try (var in = OrdinaryRoomRestartOwnerRegression.class.getResourceAsStream(resource)) {
          need(in != null, "missing fixture SQL: " + resource);
          var script = new String(in.readAllBytes(), StandardCharsets.UTF_8);
          for (var text : Database.splitStatements(script)) {
            statement.execute(text);
          }
        }
      }
      try (var in = OrdinaryRoomRestartOwnerRegression.class.getResourceAsStream("/stage_difficulty_enum.tsv");
          var insert = connection.prepareStatement("INSERT OR IGNORE INTO stage_difficulty_enum VALUES(?,?,?)")) {
        need(in != null, "missing first-party difficulty mapping");
        String text = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        for (String line : text.lines().filter(x -> !x.isBlank() && !x.startsWith("#")
            && !x.startsWith("name\t")).toList()) {
          String[] col = line.split("\t", 3);
          insert.setString(1, col[0]);
          insert.setInt(2, Integer.parseInt(col[1]));
          insert.setString(3, col[2]);
          insert.executeUpdate();
        }
      }
    }
    StageLicenseRulesImporter.apply(database, original.toString());
    DungeonReturnMigration.apply(database);
    ProgressionMigration.apply(database, original.toString());
    LauncherMigration.apply(database);
    SkillGrowthMigration.apply(database);
    SessionValuesMigration.apply(database, original.toString());
    EquipmentMigration.apply(database, original.toString());
    EquipmentActionMigration.apply(database);
    RoleProtocolMigration.apply(database, original.toString());
    ClassActorStatusMigration.apply(database, original.toString());
    LoginLifecycleMigration.apply(database);
    StageCombatPowerMigration.apply(database, original.toString());
    NpcVitalMigration.apply(database, original.toString());
    VipEffectsMigration.apply(database, original.toString());
    PetInventoryMigration.apply(database);
    GuildMigration.apply(database, original.toString());
    org.jfzr.feature.FeatureSchema.apply(database);
  }

  private static Packet start(boolean restart) {
    byte[] body = new PacketWriter().u32(ItemHash.of("Ep01Stage01")).u32(1).u8(0)
        .bytes(RoleListBuilder.wstr("")).u8(restart ? 1 : 0).u8(0).u8(0).u8(0).u32(0).u32(0)
        .toByteArray();
    return new Packet(0xD20F, body);
  }

  private static void exercise(GameContext game) throws Exception {
    var owner = new MultiThreadIoEventLoopGroup(1, LocalIoHandler.newFactory());
    var observer = new MultiThreadIoEventLoopGroup(1, LocalIoHandler.newFactory());
    var accepted = new CompletableFuture<Channel>();
    var inbox = new Inbox();
    Channel server = null;
    Channel peer = null;
    try {
      server = new ServerBootstrap().group(owner).channel(LocalServerChannel.class)
          .childHandler(new ChannelInitializer<LocalChannel>() {
            @Override
            protected void initChannel(LocalChannel channel) {
              accepted.complete(channel);
            }
          }).bind(LocalAddress.ANY).sync().channel();
      peer = new Bootstrap().group(observer).channel(LocalChannel.class).handler(inbox)
          .connect(server.localAddress()).sync().channel();
      var channel = accepted.get(5, TimeUnit.SECONDS);
      var session = channel.eventLoop().submit(() -> seat(game, channel)).get(5, TimeUnit.SECONDS);
      need(channel.eventLoop() != peer.eventLoop(), "observer reused owner");
      var trial = new Trial(new GameHandler(game), session, inbox);
      trial.run();
      assertPreparedWithoutStaticRead(game);
    } finally {
      if (peer != null) {
        peer.close().sync();
      }
      if (server != null) {
        server.close().sync();
      }
      owner.shutdownGracefully(0, 5, TimeUnit.SECONDS).sync();
      observer.shutdownGracefully(0, 5, TimeUnit.SECONDS).sync();
    }
  }

  private static void assertPreparedWithoutStaticRead(GameContext game) throws Exception {
    // Both ordinary loads above went through GameHandler. A closed connection catches a static cache miss.
    var unavailable = game.database().open();
    unavailable.close();
    var prepared = game.stageInfos().preparedInitial(unavailable, "Ep01Stage01", "Sector01");
    try (var connection = game.database().open()) {
      need(prepared.equals(game.stageInfos().verifiedInitial(connection, "Ep01Stage01", "Sector01")),
          "reused immutable layout differs from the independently verified source");
    }
    need(prepared == game.stageInfos().preparedInitial(unavailable, "Ep01Stage01", "Sector01"),
        "validated layout wasn't reused");
  }

  private static Session seat(GameContext game, Channel channel) {
    var account = game.accounts().findOrCreate("owned-restart-test", "");
    var role = game.characters().create(account.id(), 0, "RestartProof", 28);
    var session = new Session("owned-restart-test", channel, Stage.GAME);
    session.account("owned-restart-test");
    session.accountId(account.id());
    session.selectCharacter(role);
    session.playerSerial(Math.toIntExact(role.id()));
    session.currentStage("Ep01Village01");
    session.combatSector("Sector01");
    session.villageEntry(true);
    return session;
  }

  private record Entry(String run, long generation) {}

  private record Spawn(long max, long hp) {}

  private record Trial(GameHandler handler, Session session, Inbox inbox) {
    private void run() throws Exception {
      var room = session.stageRoom();
      var start = enter(false);
      var before = load();
      var currentTail = new CountDownLatch(1);
      session.channel().eventLoop().submit(() ->
          room.transfers().deferEntryTail(session, 1, currentTail::countDown)).get(5, TimeUnit.SECONDS);
      need(currentTail.await(5, TimeUnit.SECONDS), "same generation did not deliver its ordinary tail");
      var previous = reservePreviousTail();
      var restart = enter(true);
      need(session.stageRoom() == room && !start.run().equals(restart.run())
          && restart.generation() > start.generation(), "restart must create a new run and room generation");
      var after = load();
      need(before.equals(after), "same official stage must reload the same indexed HP");
      previous.get(5, TimeUnit.SECONDS);
      need(inbox.failure.get() == null, "invalid ordinary outbound frame stream");
      System.out.printf("pid=%d legacy=%s first_and_restart=2 actors=%d hostile45=6 stale=0 old=%d new=%d%n",
          ProcessHandle.current().pid(), Boolean.getBoolean("fixture.entryLegacy"), after.size(),
          start.generation(), restart.generation());
    }

    private java.util.concurrent.Future<?> reservePreviousTail() throws Exception {
      return session.channel().eventLoop().submit(() -> {
        var transfers = session.stageRoom().transfers();
        var deliveries = new java.util.concurrent.atomic.AtomicInteger();
        // Use the actual deferral queue. Only the delivery callbacks are test counters.
        transfers.deferEntryTail(session, 3000, deliveries::incrementAndGet);
        return session.channel().eventLoop().schedule(() ->
            need(deliveries.get() == 0, "ordinary stale entry tail survived the restart"),
            3100, TimeUnit.MILLISECONDS);
      }).get(5, TimeUnit.SECONDS);
    }

    private Entry enter(boolean restart) throws Exception {
      var request = start(restart);
      var result = dispatch(request, Boolean.getBoolean("fixture.entryLegacy"));
      var packets = inbox.await(START);
      var reply = packets.getLast();
      var facts = StageLifecycleNativeCodec.decode(START, reply.body()).values();
      need(((Number) facts.get("IsRestart")).intValue() == (restart ? 1 : 0), "wrong restart wire");
      return result;
    }

    private LinkedHashMap<Integer, Spawn> load() throws Exception {
      var load = new Packet(0xFE97, new PacketWriter().u32(0x4ACF6D32).toByteArray());
      dispatch(load, false, Boolean.getBoolean("fixture.entryLegacy"));
      var records = new LinkedHashMap<Integer, Spawn>();
      for (var packet : inbox.await(LOAD_END)) {
        if (packet.opcode() == BASE) {
          var row = NpcSpawnCodec.decodeCreatePopInfoNpc(packet.body()).value();
          need(records.put(row.index(), new Spawn(row.maxHp(), row.hp())) == null, "duplicate base actor index");
        }
      }
      long hostiles = records.entrySet().stream()
          .filter(entry -> entry.getKey() >= 2 && entry.getValue().equals(new Spawn(45, 45))).count();
      need(records.size() == 8 && hostiles == 6, "expected the eight original actor rows and six 45 HP trolls");
      return records;
    }

    private Entry dispatch(Packet request, boolean legacy) throws Exception {
      return dispatch(request, legacy, false);
    }

    private Entry dispatch(Packet request, boolean legacy, boolean noLock) throws Exception {
      var seen = new AtomicReference<Thread>();
      var began = new CountDownLatch(1);
      var combat = session.stageRoom().combat();
      io.netty.util.concurrent.Future<Entry> job;
      if (noLock) {
        return schedule(request, seen, began).get(5, TimeUnit.SECONDS);
      }
      synchronized (combat) {
        job = schedule(request, seen, began);
        need(began.await(5, TimeUnit.SECONDS), "owner never began ordinary dispatch");
        if (legacy) {
          System.out.println("LEGACY_OWNER_STACK opcode=" + Integer.toHexString(request.opcode())
              + " " + Arrays.toString(requireTowerBlock(seen.get())));
        } else {
          job.get(5, TimeUnit.SECONDS);
        }
      }
      return job.get(5, TimeUnit.SECONDS);
    }

    private io.netty.util.concurrent.Future<Entry> schedule(
        Packet request, AtomicReference<Thread> seen, CountDownLatch began) {
      return session.channel().eventLoop().submit(() -> {
        seen.set(Thread.currentThread());
        began.countDown();
        handler.onPacket(session, request);
        need("Ep01Stage01".equals(session.currentStage()) && !session.villageEntry()
            && !session.stageRoom().combat().hasTower(), "not a normal licensed original stage");
        if (request.opcode() == 0xD20F) {
          need("Sector01".equals(session.combatSector())
              && session.stageRoom().combat().aliveSerials().length == 0, "old actors present before reloading");
        }
        return new Entry(session.dungeonRunId(), session.stageRoom().combat().sectorEntryGeneration());
      });
    }
  }

  private static StackTraceElement[] requireTowerBlock(Thread owner) throws Exception {
    var stop = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
    while (System.nanoTime() < stop) {
      var stack = owner.getStackTrace();
      if (owner.getState() == Thread.State.BLOCKED && Arrays.stream(stack).anyMatch(frame ->
          "org.jfzr.protocol.StageCombatState".equals(frame.getClassName())
              && "tower".equals(frame.getMethodName()))) {
        return stack;
      }
      Thread.sleep(1);
    }
    throw new AssertionError("old live entry did not block at tower monitor");
  }

  private static final class Inbox extends ChannelInboundHandlerAdapter {
    private final LinkedBlockingQueue<Packet> frames = new LinkedBlockingQueue<>();
    private final AtomicReference<Throwable> failure = new AtomicReference<>();
    private byte[] remainder = new byte[0];

    @Override
    public void channelRead(ChannelHandlerContext context, Object message) {
      if (!(message instanceof ByteBuf buffer)) {
        context.fireChannelRead(message);
        return;
      }
      try {
        accept(buffer);
      } catch (RuntimeException | AssertionError ex) {
        failure.compareAndSet(null, ex);
      } finally {
        buffer.release();
      }
    }

    private void accept(ByteBuf buffer) {
      int previous = remainder.length;
      var combined = Arrays.copyOf(remainder, Math.addExact(previous, buffer.readableBytes()));
      buffer.readBytes(combined, previous, buffer.readableBytes());
      int offset = 0;
      while (offset < combined.length) {
        var verdict = FrameCodec.validate(combined, offset, combined.length - offset);
        need(!verdict.fatal(), "invalid native frame: " + verdict.reject());
        if (!verdict.ok()) {
          break;
        }
        int next = offset + verdict.header().totalLength();
        frames.add(new Packet(verdict.header().opcode(),
            Arrays.copyOfRange(combined, offset + FrameCodec.HEADER_LEN, next)));
        offset = next;
      }
      remainder = Arrays.copyOfRange(combined, offset, combined.length);
    }

    private List<Packet> await(int last) throws InterruptedException {
      var packets = new ArrayList<Packet>();
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
      while (System.nanoTime() < deadline) {
        if (failure.get() != null) {
          throw new AssertionError("frame receive failed", failure.get());
        }
        var packet = frames.poll(20, TimeUnit.MILLISECONDS);
        if (packet != null) {
          packets.add(packet);
          if (packet.opcode() == last) {
            return packets;
          }
        }
      }
      throw new AssertionError("missing native frame " + Integer.toHexString(last));
    }
  }

  private static void need(boolean condition, String reason) {
    if (!condition) {
      throw new AssertionError(reason);
    }
  }
}
