/* 【模块职责】验证房间最大和当前生命值来源、合法观察、死亡与两次转场。
 * 【上游入口与下游输出】Netty LocalChannel 收普通合成实体帧，检查原字段和发包顺序。
 * 【线程模型与不变量】房间与观察者使用两个真的事件循环；观察者只读取发布计数。
 * 【安全修改指南（供人类与轻量 AI 阅读）】不模拟真实服务器启动；不写数据库、档案或地图。
 */

package org.jfzr.world.stage;

import static org.jfzr.testing.GameAssertions.require;
import io.netty.bootstrap.Bootstrap;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.local.LocalAddress;
import io.netty.channel.local.LocalChannel;
import io.netty.channel.local.LocalIoHandler;
import io.netty.channel.local.LocalServerChannel;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import org.jfzr.protocol.NpcClassifier;
import org.jfzr.protocol.NpcSpawnCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.WaveSpawner;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class StageMonsterHealthOwnerRegression {
  private static final int START = Integer.getInteger("jfzr.waveSerialStart", 505800);
  private static final int PLAYER = 771;
  private static final StageGraph.Key HEADER = new StageGraph.Key(8, 4);
  private static final WaveSpawner.WaveNpc NPC = new WaveSpawner.WaveNpc(
      "AuthoredStageObserver", 1, 2, 0, 0, 1, 1, "", 1, 1, 1, 620);

  private static int emit(Session owner, int expected) {
    var room = owner.stageRoom();
    var combat = room.combat();
    int serial = combat.nextWaveSerial();
    require(serial == expected, "namespace replay or discontinuity");
    byte[] payload = WaveSpawner.buildCreateNpc(NPC, serial, PLAYER);
    combat.noteFrame(owner, 1, 0x6D54, payload);
    require(NPC.npcId.equals(owner.questNpcId(serial)), "body did not enter the actual stage registry");
    combat.noteWaveSerial(serial);
    combat.noteWaveSerial(serial);
    owner.channel().writeAndFlush(new Packet(0x6D54, payload));
    return serial;
  }

  private static void bindAuthoredSector(Session owner) {
    try {
      var dir = java.nio.file.Files.createTempDirectory("health-owner-stage-");
      try {
        var dbDir = dir.resolve("Common/Database");
        java.nio.file.Files.createDirectories(dbDir.resolve("Stage"));
        java.nio.file.Files.writeString(
            dbDir.resolve("Stage/AuthoredStage.xml"),
            "<allm><Stage><item type=\"Apple::Sdb::StageInfo\">"
                + "<Id value=\"AuthoredStage\"/><StageType value=\"Normal\"/>"
                + "<StartingSectorId value=\"Sector01\"/><StartingPosition value=\"(0,0)\"/>"
                + "<Level value=\"1\"/><Sectors><item type=\"Apple::Sdb::Sector\">"
                + "<Id value=\"Sector01\"/><SectorPath value=\"/Test/S1\"/>"
                + "<SectorCenterPosition value=\"(0,0,0)\"/>"
                + "</item></Sectors></item></Stage></allm>");
        java.nio.file.Files.writeString(
            dbDir.resolve("StageList.xml"),
            "<allm><StageList><item type=\"resource\" value=\"/Database/Stage/AuthoredStage.xml\"/></StageList></allm>");
        owner.stageRoom().waves().bind(owner, UniversalStageCatalog.load(dir), System.nanoTime());
      } finally {
        try (var walk = java.nio.file.Files.walk(dir)) {
          walk.sorted(java.util.Comparator.reverseOrder()).forEach(path -> {
            try {
              java.nio.file.Files.deleteIfExists(path);
            } catch (Exception ignored) {
            }
          });
        }
      }
    } catch (Exception failure) {
      throw new AssertionError("Failed to bind minimal catalog", failure);
    }
  }

  private static void ownerRoute(Session owner) {
    owner.characterId(1);
    owner.playerSerial(PLAYER);
    owner.dungeonRunId("monster-health-owner-run");
    var combat = owner.stageRoom().combat();
    owner.currentStage("AuthoredStage");
    combat.setCurrentSector(owner, "Sector01");
    bindAuthoredSector(owner);
    int first = emit(owner, START + 1);
    int second = emit(owner, START + 2);
    owner.channel().writeAndFlush(StageWaveProtocol.success(HEADER));
    require(combat.waveSpawnedCount() == 2, "same serial counted twice");
    require(combat.sectorAliveCount() == 2, "author-defined hostile NPCs were not registered");
    require(combat.monsterMaxHp(first) == 620 && combat.monsterHp(first) == -1, "spawn baseline changed");
    owner.combatMonsterHp(first, 513.25);
    owner.combatMonsterHp(second, 111.);
    require(combat.monsterMaxHp(first) == 620 && combat.monsterHp(first) == 513.25,
        "active health contaminated maximum");
    owner.resetQuestActors();
    require(combat.monsterMaxHp(first) == 620 && combat.monsterHp(first) == -1
        && combat.monsterMaxHp(second) == 620 && combat.monsterHp(second) == -1,
        "character actor reset wiped maximum or retained damage");
    owner.questNpc(first, NPC.npcId);
    owner.questNpc(second, NPC.npcId);
    owner.combatMonsterHp(first, 0.);
    owner.combatMonsterHp(second, 0.);
    require(!combat.onMonsterDeath(owner, first), "sector cleared before second actor died");
    require(combat.onMonsterDeath(owner, second), "genuine ordinary sector did not clear");
    require(owner.clearedSectors().contains("AuthoredStage/Sector01"), "sector clear not routed into Session");
    require(combat.waveSpawnedCount() == 2, "death incorrectly reset cumulative wave serials");
    require(combat.monsterSerials().containsKey(second), "death removed sibling");
  }

  private static void observerRoute(Session owner, Channel observer, boolean guarded) {
    observer.eventLoop().submit(() -> {
      require(!owner.channel().eventLoop().inEventLoop(), "fake same thread");
      var combat = owner.stageRoom().combat();
      require(combat.waveSpawnedCount() == 2, "published observer count is stale");
      require(combat.monsterMaxHp(START + 1) == 620 && combat.monsterHp(START + 1) == 0,
          "observer did not see authoritative final health");
      if (guarded) {
        if (rejectMutation(owner)) {
          require(combat.monsterHp(START + 1) == 0, "rejected mutation changed observed health");
        } else {
          throw new AssertionError("off-owner HP mutation was not rejected");
        }
      }
    }).syncUninterruptibly();
  }

  private static boolean rejectMutation(Session owner) {
    try {
      owner.combatMonsterHp(START + 1, 17);
    } catch (IllegalStateException expected) {
      return true;
    }
    return false;
  }

  private static void baseSpawn(Session owner) {
    var combat = owner.stageRoom().combat();
    int serial = START + 500;
    owner.questNpc(serial, NPC.npcId);
    byte[] payload = org.jfzr.protocol.StageCombatState.buildCreatePopInfoNpc(7, serial, PLAYER, 300, 880);
    combat.noteFrame(owner, 2, 0xF704, payload);
    require(combat.monsterMaxHp(serial) == 880 && combat.monsterHp(serial) == -1,
        "real base-pop max or absent current changed");
  }

  private static void transition(Session owner) {
    owner.channel().eventLoop().submit(() -> {
      var old = owner.stageRoom();
      old.combat().setCurrentSector(owner, "Sector02");
      require(old.combat().waveSpawnedCount() == 0, "same room sector failed to clear its count");
      require(old.combat().monsterMaxHp(START + 1) == -1 && old.combat().monsterHp(START + 1) == -1,
          "sector change leaked health values");
      baseSpawn(owner);
      require(emit(owner, START + 3) == START + 3, "same room sector rewound namespace");
      owner.leaveStageRoom();
      require(owner.stageRoom().combat().waveSpawnedCount() == 0, "new room inherited count");
      require(owner.stageRoom().combat().monsterMaxHp(START + 500) == -1, "new room inherited base health");
      emit(owner, START + 1);
      require(owner.stageRoom().combat().monsterHp(START + 1) == -1
          && owner.stageRoom().combat().monsterMaxHp(START + 1) == 620,
          "new occupant inherited prior death");
    }).syncUninterruptibly();
  }

  private static String wire(LinkedBlockingQueue<Packet> packets) throws Exception {
    int[] expected = {0x6D54, 0x6D54, 0xF8EC, 0x6D54, 0x6D54};
    int[] serials = {START + 1, START + 2, 0, START + 3, START + 1};
    var digest = MessageDigest.getInstance("SHA-256");
    for (int i = 0; i < expected.length; i++) {
      var packet = packets.poll(10, TimeUnit.SECONDS);
      require(packet != null && packet.opcode() == expected[i], "native publication order changed");
      if (i == 2) {
        require(java.util.Arrays.equals(packet.body(), StageWaveProtocol.success(HEADER).body()), "ack changed");
      } else {
        var npc = NpcSpawnCodec.decodeCreateNpc(packet.body()).value();
        require(npc.serial() == serials[i] && npc.ownerSerial() == PLAYER && npc.npcId().equals(NPC.npcId),
            "wire owner or serial changed");
      }
      digest.update(packet.body());
    }
    require(packets.isEmpty(), "unexpected extra packet");
    return HexFormat.of().formatHex(digest.digest());
  }

  private static Channel local(MultiThreadIoEventLoopGroup group, LocalAddress address) {
    return new Bootstrap().group(group).channel(LocalChannel.class).handler(new ChannelInboundHandlerAdapter())
        .connect(address).syncUninterruptibly().channel();
  }

  private static void detachedHandoff() throws Exception {
    var first = new Session("offline-first", null, Stage.GAME);
    var second = new Session("offline-second", null, Stage.GAME);
    first.stageRoom().combat().monsterHp(17, 20.);
    second.stageRoom().combat().monsterHp(17, 45.);
    try (var worker = java.util.concurrent.Executors.newSingleThreadExecutor()) {
      worker.submit(() -> first.stageRoom().combat().setCurrentSectorQuiet(first, "Sector02"))
          .get(5, TimeUnit.SECONDS);
    }
    require(first.stageRoom().combat().monsterHp(17) == -1., "detached worker did not clear its room");
    require(second.stageRoom().combat().monsterHp(17) == 45., "detached worker cleared another room");
  }

  public static void main(String[] args) throws Exception {
    detachedHandoff();
    NpcClassifier.bindResourceRoot(args[0]);
    var worker = new MultiThreadIoEventLoopGroup(1, LocalIoHandler.newFactory());
    var peerWorker = new MultiThreadIoEventLoopGroup(1, LocalIoHandler.newFactory());
    var accepting = new MultiThreadIoEventLoopGroup(1, LocalIoHandler.newFactory());
    var addr = new LocalAddress("zenith-wave-owner");
    var packets = new LinkedBlockingQueue<Packet>();
    try {
      Channel listener = new ServerBootstrap().group(accepting).channel(LocalServerChannel.class)
          .childHandler(new ChannelInitializer<LocalChannel>() {
            @Override
            protected void initChannel(LocalChannel child) {
              child.pipeline().addLast(new ChannelInboundHandlerAdapter() {
                @Override
                public void channelRead(ChannelHandlerContext context, Object message) {
                  packets.add((Packet) message);
                }
              });
            }
          }).bind(addr).syncUninterruptibly().channel();
      Channel home = local(worker, addr);
      Channel observer = local(peerWorker, addr);
      var owner = new Session("wave-owner", home, Stage.GAME);
      home.eventLoop().submit(() -> ownerRoute(owner)).syncUninterruptibly();
      observerRoute(owner, observer, Boolean.getBoolean("expectedGuard"));
      transition(owner);
      System.out.println("wire_sha256=" + wire(packets));
      home.close().syncUninterruptibly();
      observer.close().syncUninterruptibly();
      listener.close().syncUninterruptibly();
    } finally {
      worker.shutdownGracefully(0, 5, TimeUnit.SECONDS).syncUninterruptibly();
      peerWorker.shutdownGracefully(0, 5, TimeUnit.SECONDS).syncUninterruptibly();
      accepting.shutdownGracefully(0, 5, TimeUnit.SECONDS).syncUninterruptibly();
    }
  }
}
