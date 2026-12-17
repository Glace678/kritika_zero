// 【模块职责】在空白角色上逐包核验付费施法、延迟生效、同服不同房、火属性扣血及自然过期。
// 【上游入口与下游输出】本地 EmbeddedChannel 交给 GameHandler；解析服务实际写出的 0x221A 与 0xE776。
// 【线程模型与不变量】单线程驱动进程内事件循环；时间用原始纳秒，不加速、不修改定时器。
// 【安全修改指南（供人类与轻量 AI 阅读）】仅经隔离夹具启动，禁止使用玩家库、真账号、外部网络或商业资源交付。
import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.io.BufferedWriter;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.sql.DriverManager;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.jfzr.balance.SingleplayerBalanceProfile;
import org.jfzr.combat.DamageFormulaEngine;
import org.jfzr.combat.FormulaTables;
import org.jfzr.combat.ZenithBlessingContract;
import org.jfzr.combat.NpcCombatStatsResolver;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.dao.EquipmentSnapshot;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.game.GameContext;
import org.jfzr.handler.GameHandler;
import org.jfzr.protocol.ItemHash;
import org.jfzr.protocol.NpcClassifier;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.StatusBundleCodec;
import org.jfzr.protocol.WaveSpawner;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class ZenithBlessingRegression {
  private static final String FIRE = "ElementalEnchantFireLevel";
  private static final String CRIT = "CriticalDamageRatePlusToMonster";
  private static final String STAGE = "Ep01Stage01";
  private static final String NPC = "ZealotDevil";
  private static final String SPELL = "MoltenCore";
  private static final String STRIKE = "HandShot";
  private final GameContext context;
  private final Path root;
  private final GameHandler handler;
  private final BufferedWriter out;
  private final NpcCombatStatsResolver.Stats enemy;
  private final DamageFormulaEngine engine;
  private final List<EmbeddedChannel> channels = new ArrayList<>();

  private record Trial(Session actor, EmbeddedChannel channel, Map<String, Double> base, List<Packet> icons) {
    Map<String, Double> panel() {
      return actor.stageRoom().combat().panel(actor);
    }
  }

  private ZenithBlessingRegression(GameContext game, Path root, BufferedWriter out) {
    this.root = root;
    this.context = game;
    this.handler = new GameHandler(game);
    this.out = out;
    var balance = SingleplayerBalanceProfile.resolve(game.database().solo());
    var tables = FormulaTables.load(root);
    this.engine = new DamageFormulaEngine(tables, balance, true);
    this.enemy = new NpcCombatStatsResolver(game.database(), tables, 70, "NORMAL", false, balance)
        .get(NPC).orElseThrow();
  }

  private static void require(boolean passed, String reason) {
    if (!passed) {
      throw new AssertionError(reason);
    }
  }

  private static void verifyFresh(Path path, String nonce) throws Exception {
    Path cwd = Path.of("").toRealPath();
    require(cwd.getFileName().toString().startsWith("blessing-test-"), "private workspace");
    require(path.toRealPath().equals(cwd.resolve("test-only.db")) && !Files.isSymbolicLink(path), "fixture");
    require(nonce.matches("[a-f0-9]{32}"), "nonce");
    String url = "jdbc:sqlite:" + path.toUri() + "?mode=ro&immutable=1";
    try (var c = DriverManager.getConnection(url);
        var s = c.createStatement()) {
      try (var rows = s.executeQuery("SELECT nonce FROM blessing_test_boundary")) {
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
    WaveSpawner.bindResourceRoot(root.toString());
    NpcClassifier.bindResourceRoot(root.toString());
    NpcClassifier.bindDatabase(context.database());
    try (var connection = context.database().open(); var sql = connection.createStatement()) {
      sql.execute("INSERT INTO account(id,login) VALUES(10,'test-blessing-owner')");
      // Character 8 and slot 7 belong to the independent StarRush animation control.
      for (int i : List.of(1, 2, 3, 4, 5, 6, 7, 9)) {
        sql.execute("INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold)"
            + " VALUES(" + i + ",10," + (i - 1) + ",'proof" + i + "',4,70,0)");
      }
      sql.executeUpdate("""
          INSERT INTO character_skill(character_id,skill_id,level)
          SELECT c.id,s.Id,1 FROM game_character c JOIN ClassInfo k ON CAST(k.ClassType AS INTEGER)=c.class_id
          JOIN Skill s ON s.OwnerClassType=k.Id WHERE s.Id IN ('MoltenCore','HandShot')
          AND s.SkillType='ACTIVE' AND CAST(s.SkillDetailInfo_MinLevelToLearn AS INTEGER)<=c.level
          AND c.id<>7
          """);
      try (var rows = sql.executeQuery("""
          SELECT count(*),count(DISTINCT character_id),count(DISTINCT skill_id)
          FROM character_skill WHERE level=1 AND skill_id IN ('MoltenCore','HandShot')
          """)) {
        require(rows.next() && rows.getInt(1) == 14 && rows.getInt(2) == 7 && rows.getInt(3) == 2,
            "learned skills, actual rows=" + rows.getInt(1));
      }
    }
  }

  private Trial bind(int id, String stage) {
    var channel = new EmbeddedChannel();
    channels.add(channel);
    var actor = new Session("blessing-test-" + id, channel, Stage.GAME);
    actor.account("test-blessing-owner");
    actor.accountId(10);
    actor.characterId(id);
    actor.playerSerial(31001);
    actor.currentStage(stage);
    actor.dungeonRunId(UUID.randomUUID().toString());
    actor.dungeonDifficulty(0);
    var snapshot = new EquipmentSnapshot(id, List.of(), "blessing", Map.of());
    var status = context.playerStatuses().calculate("GIGONGSA", 70, snapshot);
    var panel = new HashMap<>(status.values());
    require(panel.getOrDefault("AttackSpeed", 0d) == 1.0, "expected unit attack speed");
    // Keep both ordinary hit trials deterministic; measure critical draws separately below.
    panel.put("CriticalRating", 0d);
    panel.put("CriticalBonusRate", 0d);
    actor.actorStatusValues(Map.copyOf(panel));
    actor.combatPlayerHp(panel.get("MaxHp"));
    actor.combatPlayerMp(panel.get("MaxMp"));
    actor.stageRoom().combat().bindCombat(context.database(), root, actor, 70, 70, "NORMAL");
    return new Trial(actor, channel, Map.copyOf(panel), new ArrayList<>());
  }

  private static List<Packet> drain(Trial trial) {
    var channel = trial.channel();
    var frames = new ArrayList<Packet>();
    for (ByteBuf data = channel.readOutbound(); data != null; data = channel.readOutbound()) {
      try {
        int length = data.readUnsignedShortLE();
        data.readUnsignedShortLE();
        int opcode = data.readUnsignedShortLE();
        require(length == data.readableBytes() + 6, "frame size");
        byte[] body = new byte[length - 6];
        data.readBytes(body);
        var packet = new Packet(opcode, body);
        if (opcode == 0xBB4E || opcode == 0x77F7) {
          trial.icons().add(packet);
        }
        frames.add(packet);
      } finally {
        data.release();
      }
    }
    return frames;
  }

  private static List<StatusBundleCodec.Bundle> status(Trial trial) {
    var panels = new ArrayList<StatusBundleCodec.Bundle>();
    for (var packet : drain(trial)) {
      if (packet.opcode() == 8730) {
        var value = StatusBundleCodec.parse(packet.body());
        if (value.serial() == trial.actor().playerSerial()) {
          if (value.values().containsKey(StatusBundleCodec.statusKey(FIRE))) {
            require(trial.icons().size() == 1 || trial.icons().size() == 3, "missing badge");
            trial.icons().add(packet);
          }
          panels.add(value);
        } else {
          verifyGauge(trial, value);
        }
      }
    }
    return panels;
  }

  private static void verifyGauge(Trial trial, StatusBundleCodec.Bundle bundle) {
    // The same opcode also carries scheduled gauge updates for the freshly spawned NPC.
    var keys = java.util.Set.of(ItemHash.of("MaxToughnessGauge"), ItemHash.of("CurrentToughnessGauge"));
    require(bundle.serial() >= 41001 && bundle.serial() <= 41004, "unrecognized status actor");
    require(trial.actor().stageRoom().combat().monsterSerials().containsKey(bundle.serial()), "foreign gauge");
    require(bundle.values().keySet().equals(keys), "non-gauge property sent to NPC");
    double maximum = bundle.values().get(ItemHash.of("MaxToughnessGauge"));
    double current = bundle.values().get(ItemHash.of("CurrentToughnessGauge"));
    require(current >= 0 && current <= maximum && Double.isFinite(maximum), "toughness range");
  }

  private static double read(StatusBundleCodec.Bundle bundle, String key) {
    return bundle.values().get(StatusBundleCodec.statusKey(key));
  }

  private void cast(Trial trial, String skill, boolean accepted) {
    var actor = trial.actor();
    byte[] body = new PacketWriter().u32(ItemHash.of(skill)).fieldTag("Param")
        .fieldTag("associative_array").u32(0).u16(0).f32(0.016f).toByteArray();
    double before = actor.combatPlayerMp();
    handler.onPacket(actor, Phase9EndgameAndWaterRegression.request(0xA99E, body));
    var updates = status(trial);
    if (!accepted) {
      require(actor.combatPlayerMp() == before && updates.isEmpty(), "denied payment");
      return;
    }
    require(actor.combatPlayerMp() < before && updates.size() == 1, "paid skill " + skill);
    require(read(updates.getFirst(), "Mp") == actor.combatPlayerMp(), "mana delivery");
  }
  private static void idle(Trial trial) {
    require(trial.panel().equals(trial.base()), "effect leaked into an ineligible or expired room");
    require(status(trial).isEmpty(), "unexpected extra attribute delivery");
  }

  private static void pump(Trial trial) {
    trial.channel().runPendingTasks();
    trial.channel().runScheduledPendingTasks();
    trial.channel().checkException();
  }

  private static long await(Trial trial, long origin, boolean activation, boolean enabled) throws Exception {
    long timeout = 6_000_000_000L;
    if (!activation) {
      timeout = 39_000_000_000L;
    }
    long observation = 3_300_000_000L;
    if (!activation) {
      observation = 33_300_000_000L;
    }
    while (System.nanoTime() - origin < timeout) {
      pump(trial);
      var events = status(trial);
      long elapsed = System.nanoTime() - origin;
      if (!events.isEmpty()) {
        require(enabled && events.size() == 1, "extra transition");
        checkPanel(trial, events.getFirst(), activation);
        return elapsed;
      }
      if (!enabled && elapsed > observation) {
        idle(trial);
        return elapsed;
      }
      Thread.sleep(10);
    }
    throw new AssertionError("missing transition, activation=" + activation);
  }

  private static void checkPanel(Trial trial, StatusBundleCodec.Bundle bundle, boolean active) {
    require(bundle.values().size() == 2, "exactly the two active parameters");
    for (String key : List.of(CRIT, FIRE)) {
      double baseline = trial.base().getOrDefault(key, 0d);
      double value = trial.panel().getOrDefault(key, 0d);
      require((value > baseline) == active && read(bundle, key) == value, "panel transition: " + key);
    }
    require(trial.base().equals(trial.actor().actorStatusValues()), "temporary stat persisted");
  }

  private void sample(String label, Trial trial, long elapsed) throws Exception {
    var values = trial.panel();
    var full = new HashMap<>(values);
    full.put("CriticalBonusRate", 1d);
    var source = new DamageFormulaEngine.Actor(70, true, "PLAYER", full);
    var guaranteed = engine.roll(source, enemy.actor(), DamageFormulaEngine.Attack.ORDINARY, .5, 0);
    require(guaranteed.critical(), "critical sensitivity");
    double fire = values.getOrDefault(FIRE, 0d);
    double critical = values.getOrDefault(CRIT, 0d);
    out.write(label + "\t" + elapsed + "\t" + fire + "\t" + critical + "\t" + guaranteed.amount() + "\n");
    out.flush();
  }

  private record Impact(long decrease, long elapsed) {}

  private record ContactBody(int target, byte[] payload) {}

  private Impact strike(Trial trial, int index) throws Exception {
    var prepared = prepare(trial, index);
    long origin = System.nanoTime();
    cast(trial, STRIKE, true);
    long remaining = 325_000_000L - (System.nanoTime() - origin);
    if (remaining > 0) {
      java.util.concurrent.TimeUnit.NANOSECONDS.sleep(remaining);
    }
    return hit(trial, prepared, origin);
  }

  private ContactBody prepare(Trial trial, int index) throws Exception {
    var actor = trial.actor();
    int target = 41001 + index;
    var npc = new WaveSpawner.WaveNpc(NPC, 1, 0, 0, 0, 1, 1, "", 1, 1, 1, enemy.maxHp());
    var spawn = WaveSpawner.buildCreateNpc(npc, target, actor.playerSerial());
    actor.stageRoom().combat().noteFrame(actor, 1, 0x6D54, spawn);
    return new ContactBody(target, Files.readAllBytes(Path.of("hit-" + index + ".bin")));
  }

  private Impact hit(Trial trial, ContactBody prepared, long origin) {
    var actor = trial.actor();
    int target = prepared.target();
    int before = actor.combatHits();
    var body = prepared.payload();
    long elapsed = System.nanoTime() - origin;
    handler.onPacket(actor, Phase9EndgameAndWaterRegression.request(0xA6B8, body));
    require(actor.combatHits() == before + 1, "one accepted skill contact");
    var hits = drain(trial).stream().filter(p -> p.opcode() == 0xE776).toList();
    require(hits.size() == 1, "wire hit count");
    var bytes = ByteBuffer.wrap(hits.getFirst().body()).order(ByteOrder.LITTLE_ENDIAN);
    require(bytes.getInt() == target, "contact target");
    long remaining = bytes.getLong();
    require(remaining > 0 && actor.combatMonsterHp(target) == remaining, "partial, matching real HP debit");
    long decrease = enemy.maxHp() - remaining;
    require(decrease > 0, "positive damage");
    System.err.println("observed fixture contact: " + target + " time_ns=" + elapsed + " damage=" + decrease);
    return new Impact(decrease, elapsed);
  }

  private void output(Impact reference, Impact live, Impact restored,
      Impact spell, Impact ordinary) throws Exception {
    out.write("hits\t" + reference.decrease() + "\t" + live.decrease() + "\t"
        + restored.decrease() + "\t" + enemy.maxHp() + "\n");
    out.write("clock\t" + reference.elapsed() + "\t" + live.elapsed() + "\t" + restored.elapsed()
        + "\t" + spell.elapsed() + "\t" + spell.decrease() + "\t" + ordinary.decrease() + "\n");
  }

  private List<Trial> controls() {
    Trial practice = bind(3, "RgEvent_Training01");
    Trial arena = bind(4, "TestPvp");
    Trial restarted = bind(5, STAGE);
    Trial empty = bind(6, STAGE);
    Trial missing = bind(7, STAGE);
    cast(practice, SPELL, true);
    cast(arena, SPELL, true);
    cast(restarted, SPELL, true);
    restarted.actor().dungeonRunId(UUID.randomUUID().toString());
    restarted.actor().stageRoom().combat().bindCombat(context.database(), root,
        restarted.actor(), 70, 70, "NORMAL");
    empty.actor().combatPlayerMp(0);
    cast(empty, SPELL, false);
    cast(missing, SPELL, false);
    return List.of(practice, arena, restarted, empty, missing);
  }

  private void report(Trial trial) {
    int serial = trial.actor().playerSerial();
    byte[] body = new PacketWriter().u32(17).u32(serial).u32(serial).u32(serial)
        .u32(ItemHash.of("Buff_MoltenCore")).u16(1).f32(30).u32(9).toByteArray();
    handler.onPacket(trial.actor(), Phase9EndgameAndWaterRegression.request(0xBB4E, body));
  }

  private Trial interleaved(boolean enabled, Trial peer) {
    Trial notified = bind(9, STAGE);
    if (enabled) {
      report(peer);
      idle(peer);
      cast(notified, SPELL, true);
      report(notified);
      idle(notified);
      require(peer.icons().isEmpty() && notified.icons().isEmpty(), "unearned badge");
    }
    return notified;
  }

  private void fireNotification(Trial trial) {
    require(trial.panel().equals(trial.base()), "unserviced event loop");
    double paid = trial.actor().combatPlayerMp();
    report(trial);
    var first = status(trial);
    require(first.size() == 1 && trial.icons().size() == 2, "due native cue");
    checkPanel(trial, first.getFirst(), true);
    report(trial);
    pump(trial);
    require(status(trial).isEmpty() && trial.icons().size() == 2, "double activation");
    require(paid == trial.actor().combatPlayerMp(), "notification charged extra");
  }

  private void badges(String key, Trial trial, boolean active) throws Exception {
    var events = trial.icons();
    String prefix = key + "\t" + trial.actor().playerSerial() + "\t";
    if (!active) {
      require(events.isEmpty(), "vanilla icon export");
      out.write(prefix + "-\t-\n");
      return;
    }
    var order = events.stream().map(Packet::opcode).toList();
    require(order.equals(List.of(0xBB4E, 0x221A, 0x77F7, 0x221A)), "icon and stats must be paired");
    byte[] attach = events.get(0).body();
    byte[] detach = events.get(2).body();
    require(attach.length == 30 && detach.length == 12, "native status event size");
    var hex = java.util.HexFormat.of();
    out.write(prefix + hex.formatHex(attach) + "\t" + hex.formatHex(detach) + "\n");
  }

  private void run(boolean enabled) throws Exception {
    int rejections = ZenithBlessingContract.verify(context, root, enabled);
    initialize();
    var active = bind(1, STAGE);
    var trace = org.jfzr.combat.ZenithNativeLaunchContract.verify(context, root, enabled, active.actor());
    var peer = bind(2, STAGE);
    var controls = controls();
    var notified = interleaved(enabled, peer);
    sample("before", active, 0);
    var detonation = prepare(active, 2);
    var referenceFrame = prepare(active, 3);
    double start = active.actor().combatPlayerMp();
    long origin = System.nanoTime();
    cast(active, SPELL, true);
    cast(active, SPELL, false);
    long time = System.nanoTime() - origin;
    require(time < 2_800_000_000L, "warmed bind time exceeded normal animation span");
    idle(active);
    out.write("mana\t" + start + "\t" + active.actor().combatPlayerMp() + "\t" + time + "\n");
    long opened = await(active, origin, true, enabled);
    var spell = hit(active, detonation, origin);
    var ordinary = hit(active, referenceFrame, origin);
    sample("live", active, opened);
    if (enabled) {
      fireNotification(notified);
    }
    for (var control : controls) {
      pump(control);
      idle(control);
      require(control.icons().isEmpty(), "denied room icon");
    }
    idle(peer);
    var reference = strike(peer, 0);
    var live = strike(active, 0);
    if (enabled) {
      require(spell.decrease() > ordinary.decrease(), "delayed spell lost");
      require(live.decrease() > reference.decrease(), "real fire impact did not increase");
    }
    long ended = await(active, origin, false, enabled);
    sample("after", active, ended);
    if (enabled) {
      await(notified, origin, false, true);
    }
    idle(notified);
    require(peer.icons().isEmpty(), "unrelated room changed");
    idle(active);
    var restored = strike(active, 1);
    if (enabled) {
      require(restored.decrease() == reference.decrease(), "expired effect retained");
    }
    output(reference, live, restored, spell, ordinary);
    out.write("controls\t" + controls.size() + "\t" + rejections + "\n");
    out.write("launch\t" + trace + "\n");
    badges("timer", active, enabled);
    badges("native", notified, enabled);
  }

  private void close() {
    for (var channel : channels) {
      channel.finishAndReleaseAll();
    }
    P12WaveRouter.shutdownBatchEngine(context.database());
  }

  public static void main(String[] args) throws Exception {
    require(args.length == 3 && args[2].matches("true|false"), "root nonce solo");
    require(!Boolean.getBoolean("jfzr.test.legacyUplinks"), "native validation only");
    Path file = Path.of("test-only.db").toAbsolutePath();
    verifyFresh(file, args[1]);
    System.setProperty("jfzr.db.path", file.toString());
    System.setProperty("jfzr.resource.root", args[0]);
    System.setProperty("jfzr.resourceRoot", args[0]);
    System.setProperty("jfzr.frame.mode", "dump");
    System.setProperty("singleplayer.rebalance.enabled", args[2]);
    System.setProperty("jfzr.p14.zenithDamage", "true");
    var config = ServerConfig.load();
    require(file.equals(Path.of(config.databasePath())), "test-only context");
    require(config.soloBalance().enabled() == Boolean.parseBoolean(args[2]), "mode");
    try (var context = GameContext.create(config);
        var out = Files.newBufferedWriter(Path.of("blessing.tsv"), StandardOpenOption.CREATE_NEW)) {
      var regression = new ZenithBlessingRegression(context, Path.of(args[0]), out);
      try {
        regression.run(config.soloBalance().enabled());
      } finally {
        regression.close();
      }
    }
    System.out.println("BLESSING PASS pid=" + ProcessHandle.current().pid());
  }
}
