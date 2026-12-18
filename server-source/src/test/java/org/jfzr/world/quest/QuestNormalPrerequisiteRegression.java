/*
 * 【模块职责】验证原版主线替代前置、必做前置与重新载入的任务帧。
 * 【上游入口与下游输出】从 GameHandler 处理普通任务包，观察隔离库状态和实际输出。
 * 【线程模型与不变量】只从空玩家静态库复制；原始资源只读、不覆盖。
 * 【安全修改指南】候选规则必须来自原始 XML，只有历史边界值由拥有者测试夹具预置。
 */
package org.jfzr.world.quest;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.util.ArrayList;
import java.util.List;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.GuildMigration;
import org.jfzr.data.LauncherMigration;
import org.jfzr.data.SessionValuesMigration;
import org.jfzr.data.dao.QuestRulesDao;
import org.jfzr.feature.FeatureSchema;
import org.jfzr.game.GameContext;
import org.jfzr.game.QuestSync;
import org.jfzr.handler.GameHandler;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.ItemHash;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.QuestCodec;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class QuestNormalPrerequisiteRegression {
  private static final String OR_QUEST = "Ep01Stage03_008";
  private static final String AND_QUEST = "Ep01Stage03_009_F_WARRIOR";
  private static final String FIRST = "Ep01Stage01_001";
  private static final String SECOND = "Ep01Stage01_001_F_WARRIOR";
  private static final String OWNER = "normal-quest-test";
  private static final String ROLE = "QuestOrProof";
  private static final long SEED_BYTES = 151_207_936;
  private static final String SEED_SHA = "8190daa3c526925b9b60be9544ca0968419a3b236e8b2c8e43464814108ef56e";

  private QuestNormalPrerequisiteRegression() {}

  public static void main(String[] args) throws Exception {
    configure(args);

    try (var game = openInitial()) {
      assureRules(game);
      long id = installRole(game);
      var channel = new EmbeddedChannel();
      try {
        Session actor = bind(game, channel);
        testRoute(game, actor, channel, id);
      } finally {
        channel.finishAndReleaseAll();
      }
    }
    try (var game = openContext()) {
      reconnect(game);
    }
    System.out.println("PASS original OR second-branch / AND / no prior / persistent task frames");
  }

  static void configure(String[] args) throws Exception {
    need(args.length == 2, "expected reviewed-catalog.db and original Resource");
    Path seed = Path.of(args[0]).toAbsolutePath().normalize();
    Path resources = Path.of(args[1]).toRealPath();
    Path database = privateDatabase(seed, resources);
    stageApprovedSeed(seed, database);
    System.setProperty("jfzr.db.path", database.toString());
    System.setProperty("jfzr.resource.root", resources.toString());
    System.setProperty("jfzr.resourceRoot", resources.toString());
    System.setProperty("jfzr.frame.mode", "framed");
  }

  private static Path privateDatabase(Path seed, Path resources) throws Exception {
    Path work = Path.of("").toRealPath();
    need(work.getFileName().toString().startsWith("quest-normal-proof-"), "use a fresh named proof directory");
    need(!work.startsWith(resources) && !resources.startsWith(work)
        && !seed.startsWith(work) && !work.startsWith(seed.getParent()), "proof directory overlaps input");
    try (var entries = Files.list(work)) {
      need(entries.findAny().isEmpty(), "proof directory must be empty");
    }
    return work.resolve("fixture.sqlite");
  }

  private static void stageApprovedSeed(Path input, Path output) throws Exception {
    need("reviewed-catalog.db".equals(input.getFileName().toString())
        && Files.isRegularFile(input, LinkOption.NOFOLLOW_LINKS) && input.equals(input.toRealPath()),
        "expected the direct reviewed static catalog file");
    verifyBytes(input);
    Files.copy(input, output);
    // SQLite sees only our local copy, verified again after transfer to exclude source drift.
    verifyBytes(output);
    requireEmptySeed(output);
  }

  private static void verifyBytes(Path seed) throws Exception {
    need(Files.size(seed) == SEED_BYTES, "unapproved static catalog size");
    need(SEED_SHA.equals(QuestXmlCorpus.digest(seed)), "unapproved static catalog digest");
  }

  static GameContext openInitial() throws Exception {
    try {
      return GameContext.create(ServerConfig.load());
    } catch (IllegalStateException expected) {
      var cause = expected.getCause();
      if (!"Migrate stage settlement failed".equals(expected.getMessage())
          || !(cause instanceof java.io.FileNotFoundException fileError)
          || !fileError.getMessage().contains("DropRules_Doomdesert_CN.xml")) {
        throw expected;
      }
      System.out.println("startupComponentOnly=true staticSettlementSourceMissing=true");
      return openContext();
    }
  }

  static GameContext openContext() throws Exception {
    // This contract isolates quests. The original settlement archives required by full startup are absent.
    var config = ServerConfig.load();
    var db = new Database(config.databasePath(), config.soloBalance());
    try {
      SessionValuesMigration.apply(db, config.resourceRoot());
      GuildMigration.apply(db, config.resourceRoot());
      LauncherMigration.apply(db);
      FeatureSchema.apply(db, config.effectiveResourceRoot());
      var constructor = GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
      constructor.setAccessible(true);
      return constructor.newInstance(config, db);
    } catch (Exception failure) {
      db.close();
      throw failure;
    }
  }

  private static void requireEmptySeed(Path seed) throws Exception {
    String url = "jdbc:sqlite:" + seed.toUri() + "?mode=ro&immutable=1";
    try (var connection = DriverManager.getConnection(url); var sql = connection.createStatement()) {
      for (String table : List.of("account", "game_character", "character_quest", "character_quest_history")) {
        try (var rows = sql.executeQuery("SELECT 1 FROM " + table + " LIMIT 1")) {
          need(!rows.next(), "seed contains player data");
        }
      }
    }
  }

  private static void assureRules(GameContext game) {
    var definitions = new QuestRulesDao(game.database());
    var either = definitions.find(OR_QUEST).accept();
    var mandatory = definitions.find(AND_QUEST).accept();
    need(either.child("PrecedingQuests").strings().isEmpty(), "unexpected OR task AND");
    need(either.child("PrecedingQuestsTypeOr").strings().equals(List.of(FIRST, SECOND)), "OR rule drift");
    need(mandatory.child("PrecedingQuests").strings().equals(List.of(SECOND)), "AND rule drift");
    need(mandatory.child("PrecedingQuestsTypeOr").strings().isEmpty(), "unexpected mandatory OR");
    need(game.quests().definition(OR_QUEST).acceptNpc().equals("Ep01Village_Dustin"), "OR NPC drift");
    need(game.quests().definition(AND_QUEST).acceptNpc().equals("Ep01Village_Kahlen"), "AND NPC drift");
  }

  private static long installRole(GameContext game) throws Exception {
    int classType;
    try (var connection = game.database().open();
        var sql = connection.createStatement();
        var row = sql.executeQuery("SELECT ClassType FROM ClassInfo WHERE Id='F_WARRIOR' LIMIT 1")) {
      need(row.next(), "missing original female warrior class");
      classType = row.getInt(1);
    }
    var owner = game.accounts().findOrCreate(OWNER, "");
    var role = game.characters().create(owner.id(), 0, ROLE, classType);
    try (var connection = game.database().open();
        var sql = connection.prepareStatement("UPDATE game_character SET level=4 WHERE id=?")) {
      sql.setLong(1, role.id());
      need(sql.executeUpdate() == 1, "isolated role");
    }
    return role.id();
  }

  private static Session bind(GameContext game, EmbeddedChannel channel) {
    var role = game.characters().findByLoginAndName(OWNER, ROLE);
    Session session = new Session("quest-proof", channel, Stage.GAME);
    session.account(OWNER);
    session.accountId(role.accountId());
    session.selectCharacter(role);
    session.playerSerial(Math.toIntExact(role.id()));
    session.currentStage("Ep01Village");
    session.villageEntry(true);
    session.questNpc(221001, "Ep01Village_Dustin");
    session.questNpc(221002, "Ep01Village_Kahlen");
    return session;
  }

  private static void testRoute(GameContext game, Session actor, EmbeddedChannel channel, long id)
      throws Exception {
    var handler = new GameHandler(game);
    reject(handler, actor, channel, OR_QUEST, FIRST);
    reject(handler, actor, channel, AND_QUEST, SECOND);
    try (var connection = game.database().open();
        var sql = connection.prepareStatement(
            "INSERT INTO character_quest_history(character_id,quest_id,source) VALUES(?,?,'local-fixture')")) {
      sql.setLong(1, id);
      sql.setString(2, SECOND);
      need(sql.executeUpdate() == 1, "only the second alternative is pre-completed in the fixture");
    }

    handler.onPacket(actor, new Packet(1202, RoleListBuilder.wstr(OR_QUEST)));
    var packets = drain(channel);
    need(packets.stream().noneMatch(packet -> packet.opcode() == 3695), "second alternative rejected");
    var stored = game.quests().stateOf(id, OR_QUEST);
    need("ACCEPTED".equals(stored), "missing persisted active quest or unexpectedly auto-completed");
    need(game.quests().stateOf(id, AND_QUEST) == null, "unmet AND task became active");
    assertVisible(packets, stored);
    noCompletionReward(game);
    System.out.println("acceptedWithOnlySecond=true wire=" + stored);
  }

  private static void reject(GameHandler handler, Session actor, EmbeddedChannel channel, String quest,
      String prerequisite) {
    handler.onPacket(actor, new Packet(1202, RoleListBuilder.wstr(quest)));
    var notices = drain(channel).stream().filter(packet -> packet.opcode() == 3695).toList();
    need(notices.size() == 1, "expected one normal quest refusal");
    var what = QuestCodec.readString(new PacketReader(notices.getFirst().body()));
    need(what.contains(prerequisite) && what.contains(quest) && what.contains("前置任务"), "wrong refusal");
  }

  private static void noCompletionReward(GameContext game) throws Exception {
    try (var connection = game.database().open(); var query = connection.createStatement()) {
      for (String statement : List.of("SELECT 1 FROM character_inventory",
          "SELECT 1 FROM character_quest_reward_event WHERE event='COMPLETE'",
          "SELECT 1 FROM game_character WHERE exp<>0 OR gold<>0")) {
        try (var rows = query.executeQuery(statement)) {
          need(!rows.next(), "fixture gained unintended completion rewards");
        }
      }
    }
  }

  private static void reconnect(GameContext game) throws Exception {
    var channel = new EmbeddedChannel();
    try {
      var actor = bind(game, channel);
      var id = actor.characterId();
      var state = game.quests().stateOf(id, OR_QUEST);
      need("ACCEPTED".equals(state), "reopened active state absent");
      new QuestSync(game).restore(actor);
      assertVisible(drain(channel), state);
      need(game.quests().stateOf(id, AND_QUEST) == null, "reopened unmet task changed");
      noCompletionReward(game);
      System.out.println("restoredAfterDatabaseReopen=true wire=" + state);
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void assertVisible(List<Packet> output, String expected) {
    for (var packet : output) {
      if (packet.opcode() == 4227 && expected.equals(readState(packet.body()))) {
        return;
      }
    }
    throw new AssertionError("task missing from native quest state packet");
  }

  private static String readState(byte[] body) {
    var reader = new PacketReader(body);
    need(reader.u16() == 57287 && reader.u16() == 52878, "Quest state field tags");
    long count = reader.u32();
    for (int i = 0; i < count; i++) {
      var key = reader.u32();
      String value = QuestCodec.readString(reader);
      if (key == Integer.toUnsignedLong(ItemHash.of(OR_QUEST))) {
        return value;
      }
    }
    return "";
  }

  static List<Packet> drain(EmbeddedChannel channel) {
    var result = new ArrayList<Packet>();
    for (ByteBuf data = channel.readOutbound(); data != null; data = channel.readOutbound()) {
      try {
        int length = data.readUnsignedShortLE();
        data.readUnsignedShortLE();
        int opcode = data.readUnsignedShortLE();
        need(length == data.readableBytes() + FrameCodec.HEADER_LEN, "exact frame body length");
        byte[] body = new byte[data.readableBytes()];
        data.readBytes(body);
        result.add(new Packet(opcode, body));
      } finally {
        data.release();
      }
    }
    return result;
  }

  static void need(boolean value, String message) {
    if (!value) {
      throw new AssertionError(message);
    }
  }
}
