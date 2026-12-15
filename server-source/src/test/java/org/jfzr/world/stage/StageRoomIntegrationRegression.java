/*
 * 【模块职责】用临时空档库、真实 GameContext 和 GameHandler 在嵌入式频道验证 0x59CB 到新实体的业务链。
 * 【上游入口与下游输出】只接受隔离白名单副本和合成角色；对比实际下行、权威实体登记、任务与清场判定。
 * 【线程模型与不变量】无网络监听；零血及任务为显式合成输入，不冒充真实战斗，频道释放后旧回调不能生效。
 * 【安全修改指南（供人类与轻量 AI 阅读）】只通过 tools/zenith_stages_room.py 启动，禁止把真实数据库作为输入。
 */
package org.jfzr.world.stage;

import static org.jfzr.world.stage.UniversalStageRegression.require;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.dao.QuestDao;
import org.jfzr.game.GameContext;
import org.jfzr.game.StageBusinessFrames;
import org.jfzr.handler.GameHandler;
import org.jfzr.net.WriteBatchScope;
import org.jfzr.protocol.NpcSpawnCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class StageRoomIntegrationRegression {
  private final GameContext context;
  private final GameHandler handler;
  private final String actor;
  private final long owner;
  private final int character;

  private StageRoomIntegrationRegression(GameContext context) {
    this.context = context;
    this.handler = new GameHandler(context);
    actor = "stage-fixture-" + UUID.randomUUID();
    owner = context.accounts().findOrCreate(actor, "").id();
    var role = context.characters().create(owner, 0, "测试" + actor.substring(14, 21), 1);
    require(role != null, "fixture role creation");
    character = Math.toIntExact(role.id());
  }

  public static void main(String[] args) throws Exception {
    var config = ServerConfig.load();
    var path = Path.of(config.databasePath()).toAbsolutePath().normalize();
    if (Boolean.getBoolean("jfzr.test.legacyUplinks") || !Files.isRegularFile(path)
        || Files.isSymbolicLink(path) || !path.getFileName().toString().equals("stage-integration.sqlite")
        || !path.getParent().toRealPath().equals(Path.of(".").toRealPath())) {
      throw new IllegalArgumentException("Run only against a separate private fixture");
    }
    try (var db = DriverManager.getConnection("jdbc:sqlite:" + path.toUri() + "?mode=ro");
        var statement = db.createStatement();
        var rows = statement.executeQuery("SELECT allow_local FROM stage_isolated_fixture")) {
      require(rows.next() && rows.getInt(1) == 1 && !rows.next(), "not a stage test database");
    }
    try (var context = GameContext.create(config)) {
      var suite = new StageRoomIntegrationRegression(context);
      suite.portal();
      suite.openingBoss();
      suite.twoStep();
      suite.quest();
      suite.invalidatedTimer();
      System.out.println("ROOM_INTEGRATION passed=true channel=embedded hp_input=synthetic native_checksum=true");
    }
  }

  private Session enter(EmbeddedChannel channel, String stage, String sector) {
    var session = new Session("local-wave-fixture", channel, Stage.GAME);
    session.account(actor);
    session.accountId(owner);
    session.characterId(character);
    session.currentStage(stage);
    session.combatSector(sector);
    session.dungeonRunId(UUID.randomUUID().toString());
    session.dungeonDifficulty(1);
    session.dungeonRunStartedAtMillis(System.currentTimeMillis());
    session.playerSerial(character);
    byte[] identity = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putInt(0).putInt(character).array();
    session.stageRoom().combat().noteFrame(session, 0, 0x1DD9, identity);
    var base = new StageBusinessFrames(context).baseNpcs(session);
    try (var batch = context.writeBatch(session)) {
      for (var packet : base) {
        context.sendPacket(session, packet);
      }
    }
    var frames = drain(channel);
    long count = frames.stream().filter(p -> p.opcode() == 0xF704 || p.opcode() == 0x6D54).count();
    require(count == base.size(), "initial actors not delivered");
    return session;
  }

  private static List<Packet> drain(EmbeddedChannel channel) {
    var frames = new ArrayList<Packet>();
    for (ByteBuf data = channel.readOutbound(); data != null; data = channel.readOutbound()) {
      try {
        int length = data.readUnsignedShortLE();
        data.readUnsignedShortLE();
        int opcode = data.readUnsignedShortLE();
        require(length == data.readableBytes() + 6, "frame size");
        byte[] body = new byte[length - 6];
        data.readBytes(body);
        frames.add(new Packet(opcode, body));
      } finally {
        data.release();
      }
    }
    return frames;
  }

  private List<Packet> send(Session session, int group, int info, boolean extended) {
    var body = ByteBuffer.allocate(extended ? 9 : 8).order(ByteOrder.LITTLE_ENDIAN);
    body.putInt(group).putInt(info);
    if (extended) {
      body.put((byte) 1);
    }
    handler.onPacket(session, StageRequestFixture.checked(0x59CB, body.array()));
    return drain((EmbeddedChannel) session.channel());
  }

  private static Packet single(List<Packet> frames, int opcode) {
    var selected = frames.stream().filter(p -> p.opcode() == opcode).toList();
    require(selected.size() == 1, "expected one " + Integer.toHexString(opcode) + ", got " + selected.size());
    return selected.getFirst();
  }

  private static void rejected(List<Packet> frames, int completed) {
    var failure = single(frames, 0x211C);
    require(failure.bodyLength() == 12, "failure shape");
    require(ByteBuffer.wrap(failure.body()).order(ByteOrder.LITTLE_ENDIAN).getInt(8) == completed,
        "failed request changed successful count");
    require(frames.stream().noneMatch(p -> p.opcode() == 0x6D54 || p.opcode() == 0xF8EC),
        "rejected wave emitted actors or success");
  }

  private static NpcSpawnCodec.CreateNpc accepted(Session session, List<Packet> frames, int info) {
    var actor = single(frames, 0x6D54);
    var ack = single(frames, 0xF8EC);
    var fields = ByteBuffer.wrap(ack.body()).order(ByteOrder.LITTLE_ENDIAN);
    require(fields.getInt() == 0 && fields.getInt() == info, "ACK subindex");
    require(frames.indexOf(ack) > frames.indexOf(actor), "premature ACK");
    var npc = NpcSpawnCodec.decodeCreateNpc(actor.body()).value();
    require(npc.ownerSerial() == session.playerSerial() && npc.npcId().equals(session.questNpcId(npc.serial())),
        "room actor association");
    return npc;
  }

  private void portal() {
    var channel = new EmbeddedChannel();
    try {
      var session = enter(channel, "Ep01Stage01", "Sector01");
      var combat = session.stageRoom().combat();
      var gate = StageRequestFixture.gate("Warp01");
      handler.onPacket(session, gate);
      require("Sector01".equals(session.combatSector()) && session.pendingSectorName() == null,
          "premature transfer");
      require(drain(channel).stream().noneMatch(frame -> frame.opcode() == 0x9A08), "early transfer ACK");
      combat.flushPendingAlive(session);
      var alive = combat.aliveSerials();
      require(alive.length > 0, "portal fixture has no enemy");
      for (int serial : alive) {
        session.combatMonsterHp(serial, 0);
        combat.onMonsterDeath(session, serial);
      }
      require(session.clearedSectors().contains("Ep01Stage01/Sector01"), "clear evidence missing");
      handler.onPacket(session, gate);
      require("Sector02".equals(session.combatSector()) && "Sector02".equals(session.pendingSectorName()),
          "legal transfer rejected");
      handler.onPacket(session, gate);
      handler.onPacket(session, StageRequestFixture.checked(0xFE97, new byte[4]));
      var first = drain(channel);
      single(first, 0x9A08);
      require(first.stream().anyMatch(frame -> frame.opcode() == 0xF704), "missing sector actors");
      channel.advanceTimeBy(50, TimeUnit.MILLISECONDS);
      channel.runScheduledPendingTasks();
      List<Packet> loading = new ArrayList<>(first);
      loading.addAll(drain(channel));
      single(loading, 0x7B86);
      require(session.changeSectorLoadEndSent(), "missing transfer tail");
      require(!session.stageRoom().waves().mayTransfer(session, combat, "Ep01Stage01", "Sector02"),
          "unacknowledged actors allowed movement");
      System.out.println("PORTAL early=denied clear=synthetic duplicate=denied change=1 end=1");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private void openingBoss() {
    var channel = new EmbeddedChannel();
    try {
      var session = enter(channel, "Ep01Stage01", "Sector03");
      var room = session.stageRoom();
      var combat = room.combat();
      int prior = combat.baseSerial(0);
      require("BigHugeTroll_Fake".equals(session.questNpcId(prior)), "wrong tutorial phase");
      require(!room.waves().mayTransfer(session, combat, session.currentStage(), session.combatSector()),
          "initial combat skipped");
      session.pendingSectorName(session.combatSector());
      require(send(session, 0, 0, false).isEmpty(), "wave while transfer pending");
      session.pendingSectorName(null);
      rejected(send(session, 0, 0, false), 0);
      require(!combat.onActorDestroyed(session, prior), "visual destruction is not a valid kill");
      rejected(send(session, 0, 0, true), 0);
      session.combatMonsterHp(prior, 0);
      require(!combat.onMonsterDeath(session, prior), "premature clear before boss");
      var counts = combat.defeatedWaveNpcCounts(session);
      require(Map.of("BigHugeTroll_Fake", 1).equals(counts), "kill identity");
      require(room.waves().blocksClear(session, counts), "mandatory wave not blocking");
      require(!room.waves().mayTransfer(session, combat, session.currentStage(), session.combatSector()),
          "premature portal activation");
      var before = WriteBatchScope.counts(channel);
      var npc = accepted(session, send(session, 0, 0, false), 0);
      var after = WriteBatchScope.counts(channel);
      require("GoblinFrontier".equals(npc.npcId()) && npc.hp() > 0 && npc.maxHp() == npc.hp(), "next boss HP");
      require(combat.monsterMaxHp(npc.serial()) == npc.maxHp() && combat.bossSerial() == npc.serial(),
          "boss registration or HP drift");
      require(after.frames() - before.frames() >= 2 && after.flushes() - before.flushes() == 1, "batch flush");
      rejected(send(session, 0, 0, false), 1);
      require(combat.waveSpawnedCount() == 1 && !room.waves().blocksClear(session, counts), "replay");
      System.out.println("OPENING_BOSS initial=9 death_gated=true duplicate_rejected=true hp=" + npc.hp());
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private void twoStep() {
    var channel = new EmbeddedChannel();
    try {
      var session = enter(channel, "RgAd_St04", "Sector02");
      var combat = session.stageRoom().combat();
      require(session.baseNpcIds().isEmpty(), "expected wave-only encounter");
      rejected(send(session, 0, 1, true), 0);
      var first = accepted(session, send(session, 0, 0, true), 0);
      require("Past_Bryce".equals(first.npcId()), "wrong opening info");
      rejected(send(session, 0, 1, true), 0);
      session.combatMonsterHp(first.serial(), 0);
      require(!combat.onMonsterDeath(session, first.serial()), "premature second-info clear");
      var next = accepted(session, send(session, 0, 1, true), 1);
      require(next.serial() != first.serial(), "reused wave actor serial");
      System.out.println("TWO_STEP initial=0 info=0,1 order=true owner=true");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private void quest() {
    var channel = new EmbeddedChannel();
    try {
      var session = enter(channel, "Rg08_St07", "Sector03");
      rejected(send(session, 0, 0, true), 0);
      context.quests().upsert(character, "Rg08_St07_001", QuestDao.ACCEPTED, 3, "stage-fixture");
      var npc = accepted(session, send(session, 0, 0, false), 0);
      require("Rg08_Megurang_FoxyLoli_Story".equals(npc.npcId()), "wrong quest actor");
      System.out.println("QUEST_GATE inactive=rejected accepted=spawned");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private void invalidatedTimer() {
    var channel = new EmbeddedChannel();
    try {
      var session = enter(channel, "Rg06_Ed01", "Sector04");
      var old = session.stageRoom();
      require(send(session, 0, 0, false).isEmpty() && send(session, 0, 0, true).isEmpty(),
          "early timer emitted or acknowledged");
      session.leaveStageRoom();
      channel.advanceTimeBy(21, TimeUnit.SECONDS);
      channel.runScheduledPendingTasks();
      require(drain(channel).stream().noneMatch(p -> p.opcode() == 0x6D54 || p.opcode() == 0xF8EC),
          "old timer spawned after room change");
      require(old.combat().waveSpawnedCount() == 0 && session.stageRoom().combat().waveSpawnedCount() == 0,
          "old callback touched actor state");
      System.out.println("TIME_GATE old_room_invalidated=true early_ack=false");
    } finally {
      channel.finishAndReleaseAll();
    }
  }
}
