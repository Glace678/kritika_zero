package org.jfzr.data;

import io.netty.bootstrap.Bootstrap;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.DefaultEventLoop;
import io.netty.channel.local.LocalAddress;
import io.netty.channel.local.LocalChannel;
import io.netty.channel.local.LocalServerChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Locale;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.Callable;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import org.jfzr.combat.SkillCast;
import org.jfzr.config.ServerConfig;
import org.jfzr.game.GameContext;
import org.jfzr.game.VerifiedPracticeEntry;
import org.jfzr.handler.GameHandler;
import org.jfzr.physics.authored.ScenePhysics.Face;
import org.jfzr.physics.authored.ScenePhysics.Kind;
import org.jfzr.physics.authored.ScenePhysics.Vector;
import org.jfzr.physics.authored.ScenePhysics.Shard;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.StatusBundleCodec;
import org.jfzr.session.AuthoredPracticeScene;
import org.jfzr.session.Session;
import org.jfzr.session.StageRoom;

public final class LiveAuthoredPracticeTrial {
  public static void main(String[] args) throws Exception {
    Path source = Path.of(args[0]).toRealPath();
    Path output = Path.of(args[1]).toRealPath();
    Path original = Path.of(args[2]).toRealPath();
    need("46f543883b09ebea2d2de9dfe7cb9350d66c265a71ecd413ccb2831642be865e"
        .equals(org.jfzr.world.quest.QuestXmlCorpus.digest(source)), "unapproved empty-player projection");
    need(!output.startsWith(original) && output.getFileName().toString().startsWith("owned-loop-"),
        "output must be private scratch");
    try (var entries = Files.list(output)) {
      need(entries.findAny().isEmpty(), "fresh output only");
    }
    Path dbFile = Files.copy(source, output.resolve("test-only.db"));
    System.setProperty("jfzr.db.path", dbFile.toString());
    System.setProperty("jfzr.resource.root", original.toString());
    System.setProperty("jfzr.frame.mode", "framed");
    try (var db = new Database(dbFile.toString())) {
      NormalPracticeCastTrial.setup(db, original);
    }
    var config = ServerConfig.load();
    var ctor = GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
    ctor.setAccessible(true);
    try (var game = ctor.newInstance(config, new Database(dbFile.toString(), config.soloBalance()));
        var transport = new OwnedTransport(game)) {
      transport.exercise(args[3]);
    }
  }

  private static final class OwnedTransport implements AutoCloseable {
    final DefaultEventLoop owner = new DefaultEventLoop();
    final DefaultEventLoop player = new DefaultEventLoop();
    final BlockingQueue<Session> accepted = new LinkedBlockingQueue<>();
    final BlockingQueue<Packet> replies = new LinkedBlockingQueue<>();
    final Channel server;
    final Channel client;
    final Session session;
    final GameContext game;

    OwnedTransport(GameContext game) throws Exception {
      this.game = game;
      var address = LocalAddress.ANY;
      var handler = new GameHandler(game);
      server = new ServerBootstrap().group(owner).channel(LocalServerChannel.class)
          .childHandler(new ChannelInitializer<LocalChannel>() {
            @Override
            public void initChannel(LocalChannel channel) throws Exception {
              var seat = NormalPracticeCastTrial.seat(game, channel);
              channel.pipeline().addLast(new ChannelInboundHandlerAdapter() {
                @Override
                public void channelRead(ChannelHandlerContext ctx, Object message) {
                  handler.onPacket(seat, (Packet) message);
                }

                @Override
                public void channelInactive(ChannelHandlerContext ctx) {
                  handler.onDisconnect(seat);
                }
              });
              accepted.add(seat);
            }
          }).bind(address).sync().channel();
      client = new Bootstrap().group(player).channel(LocalChannel.class)
          .handler(new ChannelInboundHandlerAdapter() {
            @Override
            public void channelRead(ChannelHandlerContext ctx, Object message) {
              unpack((ByteBuf) message);
            }
          }).connect(server.localAddress()).sync().channel();
      session = accepted.poll(10, TimeUnit.SECONDS);
      need(session != null && session.channel().eventLoop() == owner && client.eventLoop() == player
          && !owner.inEventLoop() && !player.inEventLoop(), "distinct real lanes");
    }

    private void unpack(ByteBuf buffer) {
      try {
        while (buffer.isReadable()) {
          int size = buffer.readUnsignedShortLE();
          buffer.readUnsignedShortLE();
          int opcode = buffer.readUnsignedShortLE();
          byte[] body = new byte[size - 6];
          buffer.readBytes(body);
          replies.add(new Packet(opcode, body));
        }
      } finally {
        buffer.release();
      }
    }

    private <T> T inspect(Callable<T> query) throws Exception {
      return owner.submit(() -> {
        need(owner.inEventLoop() && !player.inEventLoop(), "off owner lane");
        return query.call();
      }).get(5, TimeUnit.SECONDS);
    }

    void exercise(String mode) throws Exception {
      send(NormalPracticeCastTrial.start(false));
      waitFor(0x8D99);
      send(new Packet(0xFE97, new PacketWriter().u32(0x4ACF6D32).toByteArray()));
      waitFor(0x1DD9);
      waitFor(0x9F65);
      var room = inspect(session::stageRoom);
      long epoch = inspect(() -> room.combat().settlementEpoch());
      String run = inspect(session::dungeonRunId);
      need(VerifiedPracticeEntry.currentPose(session) == null, "practice proof leaked off owner lane");
      var pose = inspect(() -> VerifiedPracticeEntry.currentPose(session));
      need(pose != null && inspect(room::authoredPracticeView) == null, "premature output");
      var footprint = footprint();
      var paid = castWhileMonitorHeld(room, pose);
      need(paid != null && paid.endNanos() - paid.startNanos() == 100_000_000L
          && System.nanoTime() < paid.startNanos(), "wrong paid timeline");
      need(inspect(room::authoredPracticeView) == null, "view before second window");
      if (mode.equals("live") || mode.equals("repeat")) {
        // A normal repeat within the actual original skill cooldown must not produce a second debit or result.
        send(new Packet(0xA99E, NormalPracticeCastTrial.ordinaryCastBody()));
      }
      boolean disconnecting = mode.equals("disconnect");
      if (disconnecting) {
        need(inspect(() -> room.combat().aliveSerials().length) == 0, "practice produced a live actor");
        client.close().sync();
        long end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(300);
        while (inspect(session::stageRoom) == room && System.nanoTime() < end) {
          Thread.sleep(5);
        }
        need(inspect(session::stageRoom) != room && System.nanoTime() < paid.startNanos(),
            "disconnect not observed before activation");
      }
      var view = waitForView(room, paid.endNanos() + 100_000_000L);
      double error = 0;
      if (mode.equals("live") || mode.equals("repeat")) {
        error = verifyView(view, paid.castId());
        need(inspect(session::combatPlayerMp) == 178, "duplicate ordinary cast paid twice");
        var contacts = view.localGeometry().contacts();
        String order = contacts.stream().map(hit -> hit.kind().name()).toList().toString();
        need(order.equals("[PROP, PROP, MISS, RIG]"), "production authored outcome order changed: " + order);
        System.out.println("contactSequence=" + order + " duplicateCastNoDebit=true");
        for (var contact : contacts) {
          System.out.printf(Locale.ROOT, "tick=%d joint=%d fragments=%d fraction=%.15f torque=%s angular=%s%n",
              contact.tick(), contact.joint(), contact.fragments(), contact.fraction(),
              contact.torque(), contact.angularDelta());
        }
        need(inspect(room::authoredPracticeView) == view && inspect(() -> room.combat().settlementEpoch()) == epoch
            && run.equals(inspect(session::dungeonRunId)), "snapshot replaced, stale epoch, or wrong run");
      } else {
        need(view == null && inspect(room::authoredPracticeView) == null, "control published geometry");
      }
      checkPopulation(room, disconnecting);
      if (mode.equals("repeat")) {
        repeatAfterCooldown(room, pose, paid, epoch, run);
      }
      need(room.authoredPracticeView() == null && footprint().equals(footprint),
          "foreign-lane view or persisted rewards");
      String totals = "pid=%d mode=%s cast=%d epoch=%d paid=12 mp=178 "
          + "shards=%d npc=0 dbUnchanged=true volumeError=%.12e%n";
      System.out.printf(Locale.ROOT, totals, ProcessHandle.current().pid(), mode, paid.castId(), epoch,
          view == null ? 0 : view.localGeometry().shards().size(), error);
    }

    private void repeatAfterCooldown(StageRoom room, VerifiedPracticeEntry.Pose pose,
        SkillCast.PaidPractice first, long epoch, String run) throws Exception {
      // VerifiedPracticeDoubleSlash binds the original 3 s cooldown and 0.733 s second contact arrival.
      long ready = first.startNanos() + 2_267_000_000L;
      while (System.nanoTime() - ready < 0) {
        Thread.sleep(10);
      }
      send(new Packet(0xA99E, NormalPracticeCastTrial.ordinaryCastBody()));
      var debit = waitForDebit();
      need(debit.serial() == session.playerSerial()
          && debit.values().get(StatusBundleCodec.statusKey("Mp")) == 166, "second real debit");
      var second = inspect(() -> room.combat().paidPractice(session, pose));
      need(second != null && second.castId() > first.castId() && second.startNanos() > first.startNanos(),
          "second normal paid window absent");
      need(inspect(room::authoredPracticeView) == null, "old view survived the newly paid cast");
      var newer = waitForView(room, second.endNanos() + 100_000_000L);
      verifyView(newer, second.castId());
      need(inspect(room::authoredPracticeView) == newer && inspect(session::combatPlayerMp) == 166
          && inspect(() -> room.combat().settlementEpoch()) == epoch && run.equals(inspect(session::dungeonRunId)),
          "second view did not belong to the same real room generation");
      client.close().sync();
      long until = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(500);
      while (inspect(session::stageRoom) == room && System.nanoTime() < until) {
        Thread.sleep(5);
      }
      checkPopulation(room, true);
      need(inspect(room::authoredPracticeView) == null, "retired room retained second view");
      System.out.printf("REPEAT_PRACTICE first=%d second=%d mana=166 pieces=20 sameEpoch=%d retired=true%n",
          first.castId(), second.castId(), epoch);
    }

    private void checkPopulation(StageRoom room, boolean disconnected) throws Exception {
      if (!disconnected) {
        need(inspect(() -> room.combat().aliveSerials().length) == 0, "unexpected live practice actor");
        return;
      }
      need(inspect(() -> room.initialRoster() == null && session.stageRoom() != room),
          "disconnect retained a published actor roster");
      boolean refused = inspect(() -> {
        try {
          room.combat().aliveSerials();
        } catch (IllegalStateException expected) {
          return true;
        }
        return false;
      });
      need(refused, "retired practice room allowed mutation-facing actor access");
      System.out.println("DISCONNECT_OWNER retiredReadRefused=true unpublishedRoster=true");
    }

    private SkillCast.PaidPractice castWhileMonitorHeld(StageRoom room, VerifiedPracticeEntry.Pose pose)
        throws Exception {
      boolean oldMonitor = Boolean.getBoolean("fixture.castOwnerLegacy");
      var writer = inspect(Thread::currentThread);
      synchronized (room.combat()) {
        send(new Packet(0xA99E, NormalPracticeCastTrial.ordinaryCastBody()));
        if (!oldMonitor) {
          var paid = readRealDebit(room, pose);
          rejectForeignPanel(room);
          System.out.printf("CAST_OWNER pid=%d held=true debit=12 window=true foreignPanelRejected=true%n",
              ProcessHandle.current().pid());
          return paid;
        }
        awaitOldCastMonitor(writer);
      }
      var paid = readRealDebit(room, pose);
      System.out.printf("CAST_OWNER pid=%d held=false baselineBlocked=true debit=12 window=true%n",
          ProcessHandle.current().pid());
      return paid;
    }

    private SkillCast.PaidPractice readRealDebit(StageRoom room, VerifiedPracticeEntry.Pose pose)
        throws Exception {
      var debit = waitForDebit();
      need(debit.serial() == session.playerSerial()
          && debit.values().get(StatusBundleCodec.statusKey("Mp")) == 178, "real owner debit");
      return inspect(() -> room.combat().paidPractice(session, pose));
    }

    private void rejectForeignPanel(StageRoom room) {
      try {
        room.combat().panel(session);
      } catch (IllegalStateException expected) {
        return;
      }
      throw new AssertionError("foreign observer read mutable owner panel");
    }

    private static void awaitOldCastMonitor(Thread ownerThread) throws Exception {
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(4);
      while (System.nanoTime() < deadline) {
        if (ownerThread.getState() == Thread.State.BLOCKED
            && Arrays.stream(ownerThread.getStackTrace()).anyMatch(frame ->
                "org.jfzr.protocol.StageCombatState".equals(frame.getClassName())
                    && "useSkill".equals(frame.getMethodName()))) {
          return;
        }
        Thread.sleep(1);
      }
      throw new AssertionError("old real cast did not wait in useSkill");
    }

    private AuthoredPracticeScene.View waitForView(org.jfzr.session.StageRoom room, long until) throws Exception {
      do {
        var view = inspect(room::authoredPracticeView);
        if (view != null) {
          return view;
        }
        Thread.sleep(8);
      } while (System.nanoTime() < until);
      return null;
    }

    private double verifyView(AuthoredPracticeScene.View view, long cast) {
      need(view != null && view.castId() == cast && view.localGeometry().shards().size() == 20,
          "missing correct 20-piece outcome");
      verifyRig(view);
      double totalVolume = 0;
      for (var shard : view.localGeometry().shards()) {
        var edges = new HashMap<Long, Integer>();
        double signedVolume = 0;
        for (var face : shard.faces()) {
          var ix = new int[] {face.a(), face.b(), face.c()};
          for (int k = 0; k < 3; k++) {
            int a = ix[k];
            int b = ix[(k + 1) % 3];
            need(a >= 0 && b >= 0 && a != b && a < shard.points().size() && b < shard.points().size(),
                "invalid face");
            long edge = ((long) Math.min(a, b) << 32) | Math.max(a, b);
            edges.merge(edge, 1, Integer::sum);
          }
          signedVolume += determinant(shard, face) / 6;
        }
        need(!edges.isEmpty() && edges.values().stream().allMatch(count -> count == 2), "nonclosed shard");
        need(Double.isFinite(signedVolume) && signedVolume > 0, "nonpositive oriented piece volume");
        totalVolume += signedVolume;
      }
      double expected = 8 * .37 * .71 * .31;
      double error = Math.abs(totalVolume - expected) / expected;
      need(error < 1e-5, "owned native result volume mismatch");
      return error;
    }

    private void verifyRig(AuthoredPracticeScene.View view) {
      var contacts = view.localGeometry().contacts();
      need(contacts.size() == 4 && contacts.get(2).kind() == Kind.MISS, "unexpected practice follow-through");
      var hit = contacts.getLast();
      need(hit.kind() == Kind.RIG && hit.joint() == 1 && hit.tick() == 4 && hit.fragments() == 20,
          "missing solver-confirmed practice joint");
      var arm = new Vector(hit.point().x() - hit.anchor().x(), hit.point().y() - hit.anchor().y(),
          hit.point().z() - hit.anchor().z());
      var impulse = hit.impulse();
      var expected = new Vector(arm.y() * impulse.z() - arm.z() * impulse.y(),
          arm.z() * impulse.x() - arm.x() * impulse.z(), arm.x() * impulse.y() - arm.y() * impulse.x());
      need(matchesVector(hit.torque(), expected, 1.0) && matchesVector(hit.angularDelta(), expected, 1.65)
          && expected.y() > 0. && expected.z() < 0., "practice joint torque does not match the real cut");
    }

    private static boolean matchesVector(Vector measured, Vector expected, double scale) {
      return Math.abs(measured.x() - expected.x() * scale) < 1e-12
          && Math.abs(measured.y() - expected.y() * scale) < 1e-12
          && Math.abs(measured.z() - expected.z() * scale) < 1e-12;
    }

    private double determinant(Shard shard, Face face) {
      var a = shard.points().get(face.a());
      var b = shard.points().get(face.b());
      var c = shard.points().get(face.c());
      return a.x() * (b.y() * c.z() - b.z() * c.y())
          + a.y() * (b.z() * c.x() - b.x() * c.z())
          + a.z() * (b.x() * c.y() - b.y() * c.x());
    }

    private String footprint() throws Exception {
      String text = "SELECT (SELECT count(*) FROM character_inventory), "
          + "(SELECT gold FROM game_character WHERE id=?)";
      try (var db = game.database().open(); var sql = db.prepareStatement(text)) {
        sql.setInt(1, session.characterId());
        try (var rs = sql.executeQuery()) {
          need(rs.next(), "no isolated wallet");
          return rs.getLong(1) + ":" + rs.getLong(2);
        }
      }
    }

    private void send(Packet packet) throws Exception {
      client.writeAndFlush(packet).sync();
    }

    private StatusBundleCodec.Bundle waitForDebit() throws Exception {
      long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
      while (System.nanoTime() < until) {
        var packet = replies.poll(15, TimeUnit.MILLISECONDS);
        if (packet != null && packet.opcode() == 0x221A) {
          var bundle = StatusBundleCodec.parse(packet.body());
          if (bundle.values().containsKey(StatusBundleCodec.statusKey("Mp"))) {
            return bundle;
          }
        }
      }
      throw new AssertionError("no authoritative MP status frame");
    }

    private Packet waitFor(int opcode) throws Exception {
      long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
      do {
        var packet = replies.poll(15, TimeUnit.MILLISECONDS);
        if (packet != null && packet.opcode() == opcode) {
          return packet;
        }
      } while (System.nanoTime() < until);
      throw new AssertionError(String.format("missing normal response 0x%04X", opcode));
    }

    @Override
    public void close() throws Exception {
      client.close().sync();
      server.close().sync();
      player.shutdownGracefully(0, 1, TimeUnit.SECONDS).sync();
      owner.shutdownGracefully(0, 1, TimeUnit.SECONDS).sync();
    }
  }

  private static void need(boolean passed, String reason) {
    if (!passed) {
      throw new AssertionError(reason);
    }
  }
}
