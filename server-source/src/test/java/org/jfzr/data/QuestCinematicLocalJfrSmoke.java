/* 【模块职责】核对真实村庄对话任务的领报、交付、奖励与重开回执。
 * 【上游入口与下游输出】从 GameHandler 处理普通任务包，观察隔离库状态和实际输出。
 * 【线程模型与不变量】只从空玩家静态库复制；原始资源只读、不覆盖。
 * 【安全修改指南】只用真实原版场景、任务和奖励规则，不注入目标完成或领奖状态。
 */

package org.jfzr.data;


import static org.jfzr.testing.GameAssertions.require;
import io.netty.bootstrap.Bootstrap;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPromise;
import io.netty.channel.DefaultEventLoopGroup;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.channel.local.LocalAddress;
import io.netty.channel.local.LocalChannel;
import io.netty.channel.local.LocalServerChannel;
import java.util.ArrayList;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import jdk.jfr.Recording;
import jdk.jfr.consumer.RecordingFile;
import org.jfzr.world.quest.QuestCinematicRecording;
import java.util.List;
import org.jfzr.data.dao.QuestRulesDao;
import org.jfzr.game.GameContext;
import org.jfzr.game.QuestSync;
import org.jfzr.game.StageBusinessFrames;
import org.jfzr.launcher.ExperiencePolicy;
import org.jfzr.handler.GameHandler;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.QuestCodec;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class QuestCinematicLocalJfrSmoke {
  private static final String QUEST = "Information_001_Uh";
  private static final String FROM = "Ep02Village_Isnard";
  private static final String TO = "Bank_Vinsharin";
  private static final String OWNER = "normal-quest-test";
  private static final String ROLE = "QuestHandoffProof";

  private QuestCinematicLocalJfrSmoke() {}

  public static void main(String[] args) throws Exception {
    configureTrial(args);
    System.out.println("pid=" + ProcessHandle.current().pid());

    Reward receipt;
    try (var game = begin(); var recording = new Recording()) {
      assureRules(game);
      long id = installRole(game);
      recording.enable(QuestCinematicRecording.EVENT_TYPE);
      recording.start();
      receipt = ordinaryLocal(game, id);
      recording.stop();
      var output = testFile.resolveSibling("cue.jfr");
      recording.dump(output);
      verifyJfr(output);
    }
    try (var game = openTrial()) {
      reconnect(game, receipt);
    }
    System.out.println("PASS original town handoff reward and persistent NPC quest frames");
  }

  private static Reward ordinaryLocal(GameContext game, long id) throws Exception {
    var loops = new DefaultEventLoopGroup(1);
    var accepted = new CompletableFuture<Channel>();
    var capture = new LocalCapture();
    var listener = listen(loops, accepted, capture);
    Channel peer = null;
    try {
      peer = new Bootstrap().group(loops).channel(LocalChannel.class)
          .handler(new ChannelInitializer<LocalChannel>() {
            @Override
            protected void initChannel(LocalChannel channel) {}
          }).connect(listener.localAddress()).sync().channel();
      Channel owner = accepted.get(4, TimeUnit.SECONDS);
      var joined = owner.eventLoop().submit(() -> deliver(game, bind(game, owner), capture, id));
      return joined.get(12, TimeUnit.SECONDS);
    } finally {
      if (peer != null) {
        peer.close().sync();
      }
      listener.close().sync();
      loops.shutdownGracefully(0, 0, TimeUnit.SECONDS).sync();
    }
  }

  private static Channel listen(DefaultEventLoopGroup loops, CompletableFuture<Channel> accepted, LocalCapture cap)
      throws Exception {
    return new ServerBootstrap().group(loops).channel(LocalServerChannel.class)
        .childHandler(new ChannelInitializer<LocalChannel>() {
          @Override
          protected void initChannel(LocalChannel channel) {
            channel.pipeline().addLast(cap);
            accepted.complete(channel);
          }
        }).bind(LocalAddress.ANY).sync().channel();
  }

  private static void verifyJfr(java.nio.file.Path file) throws Exception {
    int count = 0;
    try (var recording = new RecordingFile(file)) {
      while (recording.hasMoreEvents()) {
        var event = recording.readEvent();
        if (QuestCinematicRecording.EVENT_TYPE.equals(event.getEventType().getName())) {
          require(QUEST.equals(event.getString("quest")) && "COMPLETED".equals(event.getString("phase"))
              && "F_WARRIOR".equals(event.getString("profession"))
              && "CD_Ep02Stage03_004".equals(event.getString("script")), "wrong JFR cue");
          var fields = event.getEventType().getFields().stream().map(jdk.jfr.ValueDescriptor::getName).toList();
          require(!fields.contains("account") && !fields.contains("role") && !fields.contains("text"),
              "private field");
          count++;
        }
      }
    }
    require(count == 1, "expected one event after rejected and duplicate submissions");
    System.out.println("cueJfrEvents=1 metadataOnly=true normalLocalApplicationPath=true");
  }

  private static final class LocalCapture extends ChannelOutboundHandlerAdapter {
    private final java.util.List<Packet> packets = new ArrayList<>();

    @Override
    public void write(ChannelHandlerContext context, Object message, ChannelPromise completion) {
      if (message instanceof io.netty.buffer.ByteBuf bytes) {
        try {
          packets.add(decode(bytes));
        } finally {
          bytes.release();
        }
        completion.setSuccess();
      } else {
        context.write(message, completion);
      }
    }

    List<Packet> drain() {
      var snapshot = List.copyOf(packets);
      packets.clear();
      return snapshot;
    }
  }

  private static void assureRules(GameContext game) {
    var definition = game.quests().definition(QUEST);
    var rule = new QuestRulesDao(game.database()).find(QUEST);
    require(rule.level() == 5 && rule.accept().child("PrecedingQuests").strings().isEmpty(),
        "source changed prerequisites");
    require(definition.acceptNpc().equals(FROM) && definition.completeNpc().equals(TO), "source changed actors");
    require(rule.accept().child("Classes").strings().isEmpty(), "source changed profession");
    require(rule.complete().child("NpcConditions").children().isEmpty()
        && rule.complete().child("StageConditions").children().isEmpty()
        && rule.complete().child("Items").pairs().isEmpty(), "source changed village handoff");
    var reward = rule.reward("COMPLETE");
    require(reward.child("ItemsToGive").pairs().isEmpty() && reward.child("SelectableItems").pairs().isEmpty()
        && reward.value("ExpRate").isBlank() && reward.number("BonusExp", 0) == 0
        && reward.number("Gold", 0) == 0, "source changed reward");
  }

  private static long installRole(GameContext game) throws Exception {
    int classType;
    try (var connection = game.database().open();
        var sql = connection.createStatement();
        var row = sql.executeQuery("SELECT ClassType FROM ClassInfo WHERE Id='F_WARRIOR' LIMIT 1")) {
      require(row.next(), "missing original female warrior class");
      classType = row.getInt(1);
    }
    var owner = game.accounts().findOrCreate(OWNER, "");
    var role = game.characters().create(owner.id(), 0, ROLE, classType);
    try (var connection = game.database().open();
        var sql = connection.prepareStatement("UPDATE game_character SET level=5 WHERE id=?")) {
      sql.setLong(1, role.id());
      require(sql.executeUpdate() == 1, "isolated role");
    }
    return role.id();
  }

  private static Session bind(GameContext game, Channel channel) {
    var role = game.characters().findByLoginAndName(OWNER, ROLE);
    Session session = new Session("quest-handoff-proof", channel, Stage.GAME);
    session.account(OWNER);
    session.accountId(role.accountId());
    session.selectCharacter(role);
    session.playerSerial(Math.toIntExact(role.id()));
    session.currentStage("Ep02Village01");
    session.combatSector("Sector01");
    session.villageEntry(true);
    return session;
  }

  private record Reward(long xp, long gold) {}

  private static Reward expectedReward(GameContext game) throws Exception {
    try (var connection = game.database().open();
        var sql = connection.createStatement();
        var reward = sql.executeQuery("SELECT exp,gold FROM quest_reward_by_level WHERE level=5")) {
      require(reward.next(), "missing original level-five reward bracket");
      long xp = Math.multiplyExact(reward.getLong(1), ExperiencePolicy.get(connection));
      long gold = reward.getLong(2);
      require(xp > 0 && gold > 0, "expected ordinary positive reward");
      return new Reward(xp, gold);
    }
  }

  private static Reward deliver(GameContext game, Session actor, LocalCapture channel, long id)
      throws Exception {
    var handler = new GameHandler(game);
    require(!actor.hasQuestNpc(FROM) && !actor.hasQuestNpc(TO), "no preinstalled NPC IDs");
    complete(handler, actor);
    refusal(channel.drain(), 20);
    for (var packet : new StageBusinessFrames(game).fixedNpcs(actor)) {
      game.sendPacket(actor, packet);
    }
    require(actor.hasQuestNpc(FROM) && actor.hasQuestNpc(TO), "actual village fixed-spawn registration");
    require(!channel.drain().isEmpty(), "no fixed scenery frames");
    complete(handler, actor);
    refusal(channel.drain(), 3);
    wallet(game, id, 0, 0);

    handler.onPacket(actor, new Packet(1202, RoleListBuilder.wstr(QUEST)));
    require(channel.drain().stream().noneMatch(packet -> packet.opcode() == 3695), "normal pickup refused");
    require("COMPLETABLE".equals(game.quests().stateOf(id, QUEST)), "open handoff should be ready after acceptance");

    var expected = expectedReward(game);
    complete(handler, actor);
    var packets = channel.drain();
    require(packets.stream().noneMatch(packet -> packet.opcode() == 46427), "normal handoff rejected");
    require(packets.stream().noneMatch(packet -> packet.opcode() == 0xCC7D),
        "Current gameplay has unexpectedly acquired native playback");
    completedHistory(packets);
    System.out.println("cinematicExpected=CD_Ep02Stage03_004 observedPlaybackFrames=0");
    committed(game, id, expected);

    complete(handler, actor);
    refusal(channel.drain(), 3);
    committed(game, id, expected);
    System.out.printf("courierSettle=%s xp=%d gold=%d duplicationRefused=true%n",
        QUEST, expected.xp(), expected.gold());
    return expected;
  }

  private static void complete(GameHandler handler, Session actor) {
    handler.onPacket(actor, new Packet(312, RoleListBuilder.wstr(QUEST)));
  }

  private static void refusal(List<Packet> frames, int code) {
    var failures = frames.stream().filter(packet -> packet.opcode() == 46427).toList();
    require(failures.size() == 1, "expected one handoff refusal");
    var reader = new PacketReader(failures.getFirst().body());
    require(reader.u32() == code && QuestCodec.readString(reader).equals(QUEST), "wrong handoff refusal");
  }

  private static void wallet(GameContext game, long id, long xp, long gold) throws Exception {
    try (var db = game.database().open();
        var select = db.prepareStatement("SELECT level,exp,gold FROM game_character WHERE id=?")) {
      select.setLong(1, id);
      try (var row = select.executeQuery()) {
        require(row.next() && row.getInt(1) == 5 && row.getLong(2) == xp && row.getLong(3) == gold,
            "stored balance differs from original reward");
      }
    }
  }

  private static void committed(GameContext game, long id, Reward reward) throws Exception {
    wallet(game, id, reward.xp(), reward.gold());
    try (var connection = game.database().open();
        var sql = connection.createStatement()) {
      try (var row = sql.executeQuery("SELECT quest_id,state FROM character_quest_history ORDER BY quest_id")) {
        require(row.next() && row.getString(1).equals(QUEST) && row.getString(2).equals("COMPLETED"), "lost handoff");
        require(!row.next(), "unexpected supplemental history");
      }
      try (var row = sql.executeQuery("SELECT amount FROM character_exp_event")) {
        require(row.next() && row.getLong(1) == reward.xp() && !row.next(), "expected one actual XP event");
      }
      try (var row = sql.executeQuery("SELECT quest_id FROM character_quest_reward_event WHERE event='COMPLETE'")) {
        require(row.next() && row.getString(1).equals(QUEST) && !row.next(), "expected one official completion");
      }
      if (Boolean.getBoolean("fixture.questGoldLedger")) {
        verifyGoldJournal(connection, id, reward.gold());
      }
      try (var row = sql.executeQuery("SELECT 1 FROM character_inventory LIMIT 1")) {
        require(!row.next(), "wrong item award");
      }
    }
  }

  private static void verifyGoldJournal(java.sql.Connection db, long owner, long official)
      throws Exception {
    String query = """
        SELECT source_account,sink_account,delta_amount,balance_after,asset_type,item_uid,tx_id
        FROM economy_double_entry_journal WHERE reason_opcode=0x0138 ORDER BY side
        """;
    try (var statement = db.createStatement(); var rows = statement.executeQuery(query)) {
      require(rows.next() && "system:quest".equals(rows.getString(1))
          && ("character:" + owner).equals(rows.getString(2)) && rows.getLong(3) == -official
          && "GOLD".equals(rows.getString(5)) && rows.getLong(6) == 0, "quest world debit mismatch");
      long transaction = rows.getLong(7);
      require(rows.next() && "system:quest".equals(rows.getString(1))
          && ("character:" + owner).equals(rows.getString(2)) && rows.getLong(3) == official
          && rows.getLong(4) == official && "GOLD".equals(rows.getString(5)) && rows.getLong(6) == 0
          && rows.getLong(7) == transaction && !rows.next(), "quest player credit mismatch or duplicate");
    }
    System.out.println("ordinaryQuestGold=" + official + " ledgerRows=2 net=0");
  }

  private static void completedHistory(List<Packet> output) {
    for (var packet : output) {
      if (packet.opcode() == 5389 && containsQuest(packet.body())) {
        return;
      }
    }
    throw new AssertionError("task not shown in native completed list");
  }

  private static boolean containsQuest(byte[] body) {
    byte[] encoded = RoleListBuilder.wstr(QUEST);
    for (int start = 0; start <= body.length - encoded.length; start++) {
      if (java.util.Arrays.equals(body, start, start + encoded.length, encoded, 0, encoded.length)) {
        return true;
      }
    }
    return false;
  }

  private static void reconnect(GameContext game, Reward expected) throws Exception {
    var channel = new EmbeddedChannel();
    try {
      var actor = bind(game, channel);
      new QuestSync(game).restore(actor);
      completedHistory(drain(channel));
      committed(game, actor.characterId(), expected);
      System.out.println("courierReopened=true confirmedHistoryFrame=0x150D");
    } finally {
      channel.finishAndReleaseAll();
    }
  }


  private static java.nio.file.Path testFile;
  private static java.nio.file.Path resources;

  private static void configureTrial(String[] args) throws Exception {
    if (args.length != 4) {
      throw new IllegalArgumentException("Expected approved projection, new work, original and minimal Resource");
    }
    var input = java.nio.file.Path.of(args[0]).toRealPath();
    var scratch = java.nio.file.Path.of(args[1]).toRealPath();
    resources = java.nio.file.Path.of(args[2]).toRealPath();
    require(!scratch.startsWith(resources) && !resources.startsWith(scratch)
        && !input.startsWith(scratch) && scratch.getFileName().toString().startsWith("scene-trial-"),
        "isolated test directory overlaps approved input");
    try (var entries = java.nio.file.Files.list(scratch)) {
      require(entries.findAny().isEmpty(), "isolated test directory must be new");
    }
    testFile = scratch.resolve("owned-cinematic.db");
    var digest = java.security.MessageDigest.getInstance("SHA-256");
    try (var stream = new java.security.DigestInputStream(java.nio.file.Files.newInputStream(input), digest)) {
      stream.transferTo(java.io.OutputStream.nullOutputStream());
    }
    String pin = java.util.HexFormat.of().formatHex(digest.digest());
    require(pin.equals("7696f0125507d24ce363254ee7c93aa4f851d92ec104f9e3069f29bb90b57497"),
        "not the privately generated tiny static projection");
    java.nio.file.Files.copy(input, testFile);
    System.setProperty("jfzr.db.path", testFile.toString());
    System.setProperty("jfzr.resource.root", java.nio.file.Path.of(args[3]).toRealPath().toString());
    System.setProperty("jfzr.frame.mode", "framed");
    System.setProperty("jfzr.bind.address", "127.0.0.1");
    System.setProperty("jfzr.p14.questLocalCueOwner", OWNER);
    System.setProperty("jfzr.p14.questLocalCues", "true");
    System.setProperty("jfzr.p14.questLocalCueTestChannel", "true");
  }

  private static GameContext begin() throws Exception {
    try (var db = new Database(testFile.toString())) {
      db.applySchema();
      EquipmentMigration.apply(db, testFile.getParent().toString());
      try (var connection = db.open(); var sql = connection.createStatement()) {
        fixtureSchema(sql);
        sql.execute("ALTER TABLE character_quest ADD COLUMN quest_type TEXT");
        sql.execute("ALTER TABLE character_quest_history ADD COLUMN quest_type TEXT");
        sql.execute("CREATE TABLE quest_category_zh(category TEXT PRIMARY KEY,zh TEXT NOT NULL)");
        sql.execute("INSERT INTO gameplay_setting SELECT 'quest.max_accepted',accept_limit,'QuestSetting.xml'"
            + " FROM cinematic_trial_inputs");
        sql.execute("INSERT INTO quest_rule_definition SELECT q.Id,q.Category,q.Level,c.xml,q.src_file"
            + " FROM Quest q JOIN cinematic_trial_inputs c ON q.Id=c.id");
        sql.execute("INSERT INTO stage_difficulty_enum VALUES('NORMAL',1,'stage_difficulty_enum.tsv')");
        rewardCurve(connection);
      }
      ProgressionMigration.apply(db, resources.toString());
      LauncherMigration.apply(db);
      SkillGrowthMigration.apply(db);
    }
    return openTrial();
  }

  private static void fixtureSchema(java.sql.Statement sql) throws Exception {
    for (String resource : List.of("/gameplay_defaults.sql",
        "/quest_runtime_defaults.sql", "/quest_auxiliary_defaults.sql")) {
      try (var stream = QuestCinematicLocalJfrSmoke.class.getResourceAsStream(resource)) {
        var text = new String(stream.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        for (String fragment : Database.splitStatements(text)) {
          sql.execute(fragment);
        }
      }
    }
  }

  private static void rewardCurve(java.sql.Connection connection) throws Exception {
    var path = resources.resolve("Common/Database/QuestRewardByLevel.xml");
    var table = QuestRulesDao.document(path).getElementsByTagName("Rewards").item(0);
    for (var row : QuestRulesDao.read((org.w3c.dom.Element) table).children()) {
      if (row.number("key", 0) != 5) {
        continue;
      }
      try (var insert = connection.prepareStatement("INSERT INTO quest_reward_by_level VALUES(5,?,?,'QuestRewardByLevel.xml')")) {
        insert.setLong(1, row.child("value").number("Exp", -1));
        insert.setLong(2, row.child("value").number("Gold", -1));
        insert.executeUpdate();
      }
    }
  }

  private static GameContext openTrial() throws Exception {
    var config = org.jfzr.config.ServerConfig.load();
    var db = new Database(config.databasePath(), config.soloBalance());
    var constructor = GameContext.class.getDeclaredConstructor(org.jfzr.config.ServerConfig.class, Database.class);
    constructor.setAccessible(true);
    return constructor.newInstance(config, db);
  }

  private static List<Packet> drain(EmbeddedChannel channel) {
    var frames = new java.util.ArrayList<Packet>();
    for (io.netty.buffer.ByteBuf row = channel.readOutbound(); row != null; row = channel.readOutbound()) {
      try {
        frames.add(decode(row));
      } finally {
        row.release();
      }
    }
    return frames;
  }

  private static Packet decode(io.netty.buffer.ByteBuf row) {
    int length = row.readUnsignedShortLE();
    row.readUnsignedShortLE();
    int opcode = row.readUnsignedShortLE();
    require(length == row.readableBytes() + org.jfzr.protocol.FrameCodec.HEADER_LEN, "frame length");
    byte[] body = new byte[row.readableBytes()];
    row.readBytes(body);
    return new Packet(opcode, body);
  }

}
