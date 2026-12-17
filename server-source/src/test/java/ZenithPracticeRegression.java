// 【模块职责】通过真实施法、单机房间派发、再次施法验证练习关清冷却，而不是检查偏好写入。
// 【上游入口与下游输出】zenith_practice_check.py 用空库投影驱动，输出每个隔离练习/对照局的 MP 与耗时。
// 【线程模型与不变量】每局进程内 Netty 通道各自持有房间；重复尝试不能扣蓝，获准的下一次施法照常计费。
// 【安全修改指南（供人类与轻量 AI 阅读）】仅使用新建的测试资料目录；不连线上服务、不把本地派发当作真实 TCP。
import io.netty.bootstrap.Bootstrap;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.local.LocalAddress;
import io.netty.channel.local.LocalChannel;
import io.netty.channel.local.LocalIoHandler;
import io.netty.channel.local.LocalServerChannel;
import java.util.concurrent.TimeUnit;
import java.io.BufferedWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.sql.DriverManager;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.dao.EquipmentSnapshot;
import org.jfzr.feature.FeatureSchema;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.game.PlayerStatusCalculator;
import org.jfzr.protocol.ItemHash;
import org.jfzr.protocol.NativeRequestEnvelope;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class ZenithPracticeRegression {
  private static final int RESET = 0x834B;
  private static final String FIRST = "ShadowHammer";
  private static final String SECOND = "DetachShadow";
  private final Database db;
  private final Path root;
  private final PlayerStatusCalculator panel;
  private final BufferedWriter out;
  private final Channel left;
  private final Channel right;

  private ZenithPracticeRegression(Database db, Path root, BufferedWriter out, Channel left, Channel right) {
    this.left = left;
    this.right = right;
    this.db = db;
    this.root = root;
    this.panel = new PlayerStatusCalculator(db, root.toString());
    this.out = out;
  }

  private static void require(boolean passed, String reason) {
    if (!passed) {
      throw new AssertionError(reason);
    }
  }

  private static void verifyFresh(Path path, String nonce) throws Exception {
    Path cwd = Path.of("").toRealPath();
    require(cwd.getFileName().toString().startsWith("practice-test-"), "private workspace");
    require(path.toRealPath().equals(cwd.resolve("test-only.db")) && !Files.isSymbolicLink(path), "fixture");
    require(nonce.matches("[a-f0-9]{32}"), "nonce");
    String url = "jdbc:sqlite:" + path.toUri() + "?mode=ro&immutable=1";
    try (var c = DriverManager.getConnection(url);
        var s = c.createStatement()) {
      try (var rows = s.executeQuery("SELECT nonce FROM crest_test_boundary")) {
        require(rows.next() && nonce.equals(rows.getString(1)) && !rows.next(), "fixture marker");
      }
      for (var name : List.of("account", "game_character", "character_skill", "character_inventory")) {
        try (var rows = s.executeQuery("SELECT 1 FROM " + name + " LIMIT 1")) {
          require(!rows.next(), "empty players");
        }
      }
    }
  }

  private void initialize() throws Exception {
    try (var c = db.open(); var sql = c.createStatement()) {
      sql.execute("INSERT INTO account(id,login) VALUES (10,'local-owner')");
      sql.execute("""
          INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold)
          VALUES (1,10,0,'runner1',10,70,0),(2,10,1,'runner2',10,70,0)
          """);
      sql.executeUpdate("""
          INSERT INTO character_skill(character_id,skill_id,level)
          SELECT c.id,s.Id,1 FROM game_character c JOIN ClassInfo k ON k.ClassType=c.class_id
          JOIN Skill s ON s.OwnerClassType=k.Id
          WHERE s.Id IN ('ShadowHammer','DetachShadow') AND s.SkillType='ACTIVE'
          AND CAST(s.SkillDetailInfo_Cooldown AS REAL)>=40
          AND CAST(s.SkillDetailInfo_MinLevelToLearn AS INTEGER)<=c.level
          """);
      try (var rows = sql.executeQuery("""
          SELECT count(*),count(DISTINCT character_id),count(DISTINCT skill_id)
          FROM character_skill WHERE level=1 AND skill_id IN ('ShadowHammer','DetachShadow')
          """)) {
        require(rows.next() && rows.getInt(1) == 4 && rows.getInt(2) == 2 && rows.getInt(3) == 2,
            "two available skills per actor");
      }
    }
  }

  private Session bind(Channel channel, int id, String stage, String login) {
    var actor = new Session("practice-" + id, channel, Stage.GAME);
    actor.account(login);
    actor.characterId(id);
    actor.playerSerial(31000 + id);
    actor.currentStage(stage);
    actor.dungeonRunId(UUID.randomUUID().toString());
    actor.dungeonDifficulty(0);
    var snapshot = new EquipmentSnapshot(id, List.of(), "practice", Map.of());
    var status = panel.calculate("DARKSTALKER", 70, snapshot);
    actor.actorStatusValues(status.values());
    actor.combatPlayerHp(status.values().get("MaxHp"));
    actor.combatPlayerMp(status.values().get("MaxMp"));
    actor.stageRoom().combat().bindCombat(db, root, actor, 70, 70, "NORMAL");
    return actor;
  }

  private static void cast(Session actor, String name, boolean success) {
    byte[] payload = new PacketWriter().u32(ItemHash.of(name)).fieldTag("Param")
        .fieldTag("associative_array").u32(0).u16(0).f32(0.016f).toByteArray();
    var input = Phase9EndgameAndWaterRegression.request(0xA99E, payload);
    var body = NativeRequestEnvelope.payload(input, 18, 2048);
    double before = actor.combatPlayerMp();
    boolean accepted = actor.stageRoom().combat().useSkill(actor, body);
    require(accepted == success, "cast " + name + ", expected=" + success + ", stage=" + actor.currentStage());
    if (success) {
      require(actor.combatPlayerMp() < before, "new cast did not consume MP");
    } else {
      require(actor.combatPlayerMp() == before, "refusal consumed MP");
    }
  }

  private void deliver(Session actor, Packet request) {
    double mp = actor.combatPlayerMp();
    double hp = actor.combatPlayerHp();
    var replies = new ArrayList<Packet>();
    require(P12WaveRouter.dispatch(db, actor, request, replies::add), "P12 route");
    require(replies.isEmpty(), "one-way action");
    require(mp == actor.combatPlayerMp() && hp == actor.combatPlayerHp(), "no health or mana refill");
  }

  private void refusals(Session actor, Packet reset) {
    deliver(actor, new Packet(RESET, new byte[0]));
    cast(actor, FIRST, false);
    deliver(actor, Phase9EndgameAndWaterRegression.request(RESET, new byte[1]));
    cast(actor, FIRST, false);
    String run = actor.dungeonRunId();
    actor.dungeonRunId(UUID.randomUUID().toString());
    deliver(actor, reset);
    actor.dungeonRunId(run);
    cast(actor, FIRST, false);
    int serial = actor.playerSerial();
    actor.playerSerial(serial + 500);
    deliver(actor, reset);
    actor.playerSerial(serial);
    cast(actor, FIRST, false);
    double hp = actor.combatPlayerHp();
    actor.combatPlayerHp(0);
    deliver(actor, reset);
    actor.combatPlayerHp(hp);
    cast(actor, FIRST, false);
    actor.villageEntry(true);
    deliver(actor, reset);
    actor.villageEntry(false);
    cast(actor, SECOND, false);
  }

  private void trial(String name, String stage, String login, boolean allowed) throws Exception {
    var player = bind(left, 1, stage, login);
    var witness = bind(right, 2, stage, "local-owner");
    var reset = Phase9EndgameAndWaterRegression.request(RESET, new byte[0]);
    double start = player.combatPlayerMp();
    long opened = System.nanoTime();
    cast(player, FIRST, true);
    double first = player.combatPlayerMp();
    cast(player, SECOND, true);
    double second = player.combatPlayerMp();
    cast(witness, FIRST, true);
    cast(player, FIRST, false);
    cast(player, SECOND, false);
    refusals(player, reset);
    deliver(player, reset);
    cast(player, FIRST, allowed);
    double again = player.combatPlayerMp();
    cast(player, SECOND, allowed);
    double finish = player.combatPlayerMp();
    cast(witness, FIRST, false);
    cast(player, FIRST, false);
    cast(player, SECOND, false);
    long elapsed = System.nanoTime() - opened;
    require(elapsed >= 0 && elapsed < 30_000_000_000L, "must finish before natural cooldown");
    double loss = 0;
    if (allowed) {
      loss = start - second;
    }
    require(second - finish == loss, "post-reset consumption");
    out.write(name + "\t" + stage + "\t" + allowed + "\t" + elapsed + "\t" + start + "\t" + first);
    out.write("\t" + second + "\t" + again + "\t" + finish + "\n");
  }

  private void verifyAudit() throws Exception {
    try (var c = db.open();
        var sql = c.createStatement()) {
      try (var r = sql.executeQuery("SELECT count(*) FROM p12_player_preferences")) {
        require(r.next() && r.getInt(1) == 0, "no placebo preference");
      }
      try (var r = sql.executeQuery("SELECT count(*) FROM p12_progression_state")) {
        require(r.next() && r.getInt(1) == 0, "no placebo progression");
      }
      try (var r = sql.executeQuery("SELECT sum(hit_count) FROM p12_wave_audit_log WHERE c2s_opcode=33611")) {
        require(r.next() && r.getInt(1) == 56, "generic delivery audit");
      }
    }
  }

  private void run(boolean solo) throws Exception {
    trial("nested", "RgEvent_Training01", "local-owner", solo);
    trial("direct", "RgEvent_Training02", "local-owner", solo);
    trial("ordinary", "Ep01Stage01", "local-owner", false);
    trial("arena", "TestPvp", "local-owner", false);
    trial("unowned", "RgEvent_Training01", "other-test", false);
    // These changes exist only in the per-process copy of StageInfo, never the checked seed.
    try (var c = db.open(); var s = c.createStatement()) {
      s.execute("UPDATE StageInfo SET Practice_Enable='true' WHERE Id='Ep01Stage01'");
      s.execute("UPDATE StageInfo SET IsPractice=NULL WHERE Id='RgEvent_Training02'");
      s.execute("""
          UPDATE StageInfo SET src_file='Stage/EpEvent/RgEvent_Training02.xml'
          WHERE Id='RgEvent_Training01'
          """);
    }
    trial("advertised-only", "Ep01Stage01", "local-owner", false);
    trial("xml-only", "RgEvent_Training02", "local-owner", false);
    trial("different-xml", "RgEvent_Training01", "local-owner", false);
  }

  private static Channel client(MultiThreadIoEventLoopGroup loop, Channel server) throws Exception {
    return new Bootstrap().group(loop).channel(LocalChannel.class)
        .handler(new ChannelInboundHandlerAdapter()).connect(server.localAddress()).sync().channel();
  }

  private static void localRun(Database db, Path path, BufferedWriter out, boolean solo) throws Exception {
    var loop = new MultiThreadIoEventLoopGroup(1, LocalIoHandler.newFactory());
    var init = new ChannelInitializer<LocalChannel>() {
      @Override
      protected void initChannel(LocalChannel ch) {
        ch.pipeline().addLast(new ChannelInboundHandlerAdapter());
      }
    };
    try {
      Channel server = new ServerBootstrap().group(loop).channel(LocalServerChannel.class)
          .childHandler(init).bind(LocalAddress.ANY).sync().channel();
      var left = client(loop, server);
      var right = client(loop, server);
      var proof = new ZenithPracticeRegression(db, path, out, left, right);
      proof.initialize();
      left.eventLoop().submit(() -> {
        proof.run(solo);
        return true;
      }).get(120, TimeUnit.SECONDS);
      P12WaveRouter.shutdownBatchEngine(db);
      proof.verifyAudit();
      left.close().sync();
      right.close().sync();
      server.close().sync();
    } finally {
      loop.shutdownGracefully(0, 4, TimeUnit.SECONDS).sync();
    }
  }

  public static void main(String[] args) throws Exception {
    require(args.length == 3 && args[2].matches("true|false"), "root nonce solo");
    require(!Boolean.getBoolean("jfzr.test.legacyUplinks"), "native validation only");
    Path file = Path.of("test-only.db").toAbsolutePath();
    verifyFresh(file, args[1]);
    var config = new Properties();
    config.setProperty("singleplayer.rebalance.enabled", args[2]);
    try (var db = new Database(file.toString(), SoloBalance.from(config));
        var out = Files.newBufferedWriter(Path.of("practice.tsv"), StandardOpenOption.CREATE_NEW)) {
      db.applySchema();
      FeatureSchema.apply(db, args[0]);
      try {
        localRun(db, Path.of(args[0]), out, Boolean.parseBoolean(args[2]));
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
      }
    }
    System.out.println("PRACTICE PASS pid=" + ProcessHandle.current().pid());
  }
}
