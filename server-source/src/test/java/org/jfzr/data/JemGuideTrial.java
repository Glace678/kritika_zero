// 【模块职责】经真实村庄载入与任务入口复验原版三段宝石指南和领取边界。
// 【上游入口与下游输出】输入已核对的零玩家静态投影；记录普通 NPC 注册、交任务、领取和重开。
// 【线程模型与不变量】仅使用新建临时 SQLite 与本机内嵌通道，不发送网络包。
// 【安全修改指南】不伪造 NPC 名册，不使用玩家库；不把同一原版分支当全章节验收。
package org.jfzr.data;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import javax.xml.transform.TransformerFactory;
import javax.xml.transform.dom.DOMSource;
import javax.xml.transform.stream.StreamResult;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.dao.QuestRulesDao;
import org.jfzr.game.GameContext;
import org.jfzr.handler.GameHandler;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;
import org.jfzr.world.quest.QuestXmlCorpus;
import org.w3c.dom.Element;

public final class JemGuideTrial {
  private static final List<String> QUESTS = List.of("Jem_Guide_001", "Jem_Guide_002", "Jem_Guide_003");
  private static final String NPC = "Gem_Vending";
  private static final String ITEM = "Box_Jewel_StageReward_Lv1";
  private static final String VILLAGE = "Ep02Village01";
  private static final String OWNER = "owned-jem-guide";
  private static final String ROLE = "JemGuideProof";

  public static void main(String[] args) throws Exception {
    need(args.length == 4, "expected empty static projection, isolated directory, original resource and mode");
    Path seed = Path.of(args[0]).toRealPath();
    Path work = Path.of(args[1]).toRealPath();
    Path source = Path.of(args[2]).toRealPath();
    need(work.getFileName().toString().startsWith("owned-jem-") && !work.startsWith(source), "private output");
    try (var entries = Files.list(work)) {
      need(entries.findAny().isEmpty(), "empty trial output");
    }
    need("ea3efa0b2ef4b150841c0da8ec0e10a283604793d02ad3537620c3002571a2bf"
        .equals(QuestXmlCorpus.digest(seed)), "unapproved empty catalog projection");
    Path target = Files.copy(seed, work.resolve("test-only.db"));
    System.setProperty("jfzr.db.path", target.toString());
    System.setProperty("jfzr.resource.root", source.toString());
    System.setProperty("jfzr.frame.mode", "framed");
    String mode = args[3];
    need(Set.of("chain", "baseline", "underlevel", "preserve-code", "preserve-slot").contains(mode),
        "unknown isolated test mode");
    try (var db = new Database(target.toString())) {
      setup(db, source, mode);
      installOriginalRules(db, source);
    }
    var config = ServerConfig.load();
    if (mode.equals("preserve-code") || mode.equals("preserve-slot")) {
      verifyMapControl(config, mode);
      return;
    }
    boolean unavailable = mode.equals("baseline");
    int level = mode.equals("underlevel") ? 12 : 13;
    try (var game = open(config); var wire = new TestWire(game, level, true)) {
      if (level == 13) {
        wire.chain(unavailable);
      } else {
        wire.load();
        wire.failAccept(QUESTS.getFirst());
        evidence(game.database(), wire.owner.characterId(), 0);
      }
    }
    if (level == 13 && !unavailable) {
      for (int cycle = 0; cycle < 2; cycle++) {
        try (var game = open(config); var wire = new TestWire(game, level, false)) {
          wire.load();
          evidence(game.database(), wire.owner.characterId(), 3);
          wire.finish(QUESTS.get(1));
          need(has(wire.drain(), 0xB55B), "cold reopen duplicate completion refused");
          evidence(game.database(), wire.owner.characterId(), 3);
        }
      }
    }
    boolean completed = level == 13 && !unavailable;
    int count = 0;
    if (completed) {
      count = 3;
    } else if (unavailable) {
      count = 1;
    }
    int boxes = completed ? 1 : 0;
    System.out.printf("PASS pid=%d mode=%s legals=%d box=%d coldReopens=%d%n",
        ProcessHandle.current().pid(), mode, count, boxes, boxes * 2);
  }

  private static void verifyMapControl(ServerConfig config, String mode) throws Exception {
    try (var db = new Database(config.databasePath(), config.soloBalance());
        var sql = db.open();
        var statement = sql.createStatement();
        var rows = statement.executeQuery("SELECT tab_value, code FROM inventory_tab_map WHERE tab_value IN (1,2)")) {
      need(rows.next(), "existing owner row lost");
      int tab = rows.getInt(1);
      String code = rows.getString(2);
      if (mode.equals("preserve-code")) {
        need(tab == 2 && code.equals("CONSUME_TAB"), "existing alternate layout overwritten");
      } else {
        need(tab == 1 && code.equals("PENDING"), "existing pending layout overwritten");
      }
      need(!rows.next(), "existing owner and destination acquired duplicate assignments");
      System.out.printf("PASS pid=%d mode=%s exactExistingAssignmentPreserved=true%n",
          ProcessHandle.current().pid(), mode);
    }
  }

  private static GameContext open(ServerConfig config) throws Exception {
    var ctor = GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
    ctor.setAccessible(true);
    var db = new Database(config.databasePath(), config.soloBalance());
    try {
      return ctor.newInstance(config, db);
    } catch (Exception thrown) {
      db.close();
      throw thrown;
    }
  }

  static void installOriginalRules(Database db, Path source) throws Exception {
    Path dir = source.resolve("Common/Database");
    Path qa = dir.resolve("Quest/Quest_CN.xml");
    need("83b7716864d2d9d571e4641b6050037bd5e1d8ea1fbbc5a9e873d0f98ecaf87e"
        .equals(QuestXmlCorpus.digest(qa)), "quest file did not match approved XML");
    try (var connection = db.open()) {
      installQuests(connection, qa);
      canonicalImport("importRewardCurve", dir, connection);
      canonicalImport("importLimit", dir, connection);
      try (var sql = connection.createStatement();
          var row = sql.executeQuery("SELECT value FROM gameplay_setting WHERE key='quest.max_accepted'")) {
        need(row.next() && row.getInt(1) == 25, "actual original cap");
      }
    }
  }

  private static void canonicalImport(String name, Path dir, Connection db) throws Exception {
    var method = QuestRulesMigration.class.getDeclaredMethod(name, Path.class, Connection.class);
    method.setAccessible(true);
    method.invoke(null, dir, db);
  }

  private static void installQuests(Connection connection, Path path) throws Exception {
    var quests = QuestRulesDao.document(path).getElementsByTagName("Quests").item(0);
    int count = 0;
    try (var write = connection.prepareStatement("INSERT INTO quest_rule_definition VALUES(?,?,?,?,'Quest_CN.xml')")) {
      for (var item = quests.getFirstChild(); item != null; item = item.getNextSibling()) {
        if (!(item instanceof Element definition)) {
          continue;
        }
        var q = QuestRulesDao.read(definition);
        String id = q.value("Id");
        if (!QUESTS.contains(id)) {
          continue;
        }
        String text = xml(definition);
        var predecessors = q.child("AcceptCondition").child("PrecedingQuests").strings();
        int index = QUESTS.indexOf(id);
        List<String> expected = List.of();
        if (index > 0) {
          expected = List.of(QUESTS.get(index - 1));
        }
        need(predecessors.equals(expected) && q.value("AcceptNpc").equals(NPC)
            && q.value("CompleteNpc").equals(NPC) && q.number("Level", -1) == 1, "authored chain mismatch");
        write.setString(1, id);
        write.setString(2, q.value("Category"));
        write.setInt(3, 1);
        write.setString(4, text);
        count += write.executeUpdate();
      }
    }
    need(count == 3, "three exact original quest rows");
  }

  private static String xml(Element element) throws Exception {
    var serializer = TransformerFactory.newInstance().newTransformer();
    serializer.setOutputProperty("omit-xml-declaration", "yes");
    var text = new java.io.StringWriter();
    serializer.transform(new DOMSource(element), new StreamResult(text));
    return text.toString();
  }

  private static Session bind(GameContext game, EmbeddedChannel channel, int level, boolean create)
      throws Exception {
    var account = game.accounts().findOrCreate(OWNER, "");
    if (create) {
      var fresh = game.characters().create(account.id(), 0, ROLE, 28);
      try (var connection = game.database().open();
          var write = connection.prepareStatement("UPDATE game_character SET level=? WHERE id=?")) {
        write.setInt(1, level);
        write.setLong(2, fresh.id());
        need(write.executeUpdate() == 1, "isolated saved-level fixture");
      }
    }
    var role = game.characters().findByLoginAndName(OWNER, ROLE);
    var session = new Session("owned-jem-guide", channel, Stage.GAME);
    session.account(OWNER);
    session.accountId(account.id());
    session.selectCharacter(role);
    session.playerSerial(Math.toIntExact(role.id()));
    session.currentStage(VILLAGE);
    session.combatSector("Sector01");
    session.villageEntry(true);
    return session;
  }

  private static void evidence(Database database, int owner, int completed) throws Exception {
    try (var db = database.open()) {
      need(scalar(db, "SELECT COUNT(*) FROM character_quest_history WHERE character_id=?", owner) == completed,
          "unexpected history count");
      long box = completed < 2 ? 0 : 1;
      need(scalar(db, "SELECT COALESCE(SUM(stack_count),0) FROM character_inventory WHERE character_id=? "
          + "AND item_id='" + ITEM + "'", owner) == box, "actual awarded original jewel box count");
      need(scalar(db, "SELECT COALESCE(SUM(stack_count),0) FROM character_inventory WHERE character_id=? "
          + "AND tab=1 AND item_row_id=3988 AND item_id='" + ITEM + "'", owner) == box, "native consume tab");
      need(scalar(db, "SELECT exp FROM game_character WHERE id=?", owner) == 0, "unexpected XP");
      need(scalar(db, "SELECT gold FROM game_character WHERE id=?", owner) == 0, "unexpected gold");
    }
  }

  private static long scalar(Connection db, String query, int owner) throws Exception {
    try (var read = db.prepareStatement(query)) {
      read.setInt(1, owner);
      try (var rows = read.executeQuery()) {
        need(rows.next(), "missing isolated result");
        return rows.getLong(1);
      }
    }
  }

  private static boolean has(List<Packet> frames, int opcode) {
    return frames.stream().anyMatch(frame -> frame.opcode() == opcode);
  }

  private static final class TestWire implements AutoCloseable {
    final EmbeddedChannel wire = new EmbeddedChannel();
    final GameContext game;
    final GameHandler handler;
    final Session owner;

    TestWire(GameContext game, int level, boolean create) throws Exception {
      this.game = game;
      handler = new GameHandler(game);
      owner = bind(game, wire, level, create);
    }

    void load() {
      need(!owner.hasQuestNpc(NPC), "no artificial visible roster");
      handler.onPacket(owner, new Packet(0xFE97, new PacketWriter().u32(0x4ACF6D32).toByteArray()));
      handler.onPacket(owner, new Packet(0x8D5C, new byte[16]));
      wire.runPendingTasks();
      var frames = drain();
      need(has(frames, 0x1DD9) && has(frames, 0x6D54) && owner.hasQuestNpc(NPC),
          "authored NPC must be delivered/registered from normal village FE97 then 8D5C");
      System.out.printf("FE97+8D5C actor=true frame1DD9=true actor6D54=true history150D=%s%n",
          has(frames, 0x150D));
    }

    void chain(boolean unavailable) throws Exception {
      failAccept(QUESTS.getFirst());
      load();
      failAccept(QUESTS.get(1));
      failAccept(QUESTS.get(2));
      for (int index = 0; index < QUESTS.size(); index++) {
        String id = QUESTS.get(index);
        accept(id);
        need(!has(drain(), 0x0E6F) && "COMPLETABLE".equals(game.quests().stateOf(owner.characterId(), id)),
            "normal accept did not become ready " + id);
        finish(id);
        var frames = drain();
        if (unavailable && index == 1) {
          need(has(frames, 0xB55B) && !has(frames, 0xED8C), "expected baseline refusal, no reward frame");
          need("COMPLETABLE".equals(game.quests().stateOf(owner.characterId(), id)),
              "rejected turn-in did not roll back");
          evidence(game.database(), owner.characterId(), 1);
          failAccept(QUESTS.get(2));
          return;
        }
        need(!has(frames, 0xB55B), "normal submit rejected " + id);
        need(has(frames, 0xED8C) == (index == 1), "unexpected actual reward update " + id);
        evidence(game.database(), owner.characterId(), index + 1);
        System.out.printf("legitimate=%s history=%d stockUpdate=%s%n", id, index + 1, has(frames, 0xED8C));
      }
      finish(QUESTS.get(1));
      need(has(drain(), 0xB55B), "immediate duplicate completion refused");
      evidence(game.database(), owner.characterId(), 3);
    }

    void failAccept(String id) {
      accept(id);
      var frames = drain();
      need(has(frames, 0x0E6F) && game.quests().stateOf(owner.characterId(), id) == null,
          "acceptance should fail without NPC/prerequisite/level " + id);
    }

    void accept(String id) {
      handler.onPacket(owner, new Packet(1202, RoleListBuilder.wstr(id)));
    }

    void finish(String id) {
      handler.onPacket(owner, new Packet(312, RoleListBuilder.wstr(id)));
    }

    List<Packet> drain() {
      var entries = new ArrayList<Packet>();
      for (ByteBuf frame = wire.readOutbound(); frame != null; frame = wire.readOutbound()) {
        try {
          while (frame.isReadable()) {
            int bytes = frame.readUnsignedShortLE();
            frame.readUnsignedShortLE();
            int opcode = frame.readUnsignedShortLE();
            byte[] body = new byte[bytes - 6];
            frame.readBytes(body);
            entries.add(new Packet(opcode, body));
          }
        } finally {
          frame.release();
        }
      }
      return entries;
    }

    @Override
    public void close() {
      handler.onDisconnect(owner);
      wire.finishAndReleaseAll();
    }
  }

  private static void need(boolean passed, String reason) {
    if (!passed) {
      throw new AssertionError(reason);
    }
  }
  static void setup(Database database, Path original, String mode) throws Exception {
    database.applySchema();
    try (var connection = database.open(); var statement = connection.createStatement()) {
      statement.execute("ALTER TABLE character_progress ADD COLUMN tutorial_end_at TEXT");
      statement.execute("ALTER TABLE character_quest ADD COLUMN quest_type TEXT");
      statement.execute("ALTER TABLE character_quest_history ADD COLUMN quest_type TEXT");
      if (Boolean.getBoolean("fixture.drift")) {
        need(statement.executeUpdate("UPDATE StageInfo SET StartingDirection='(0.00,0.00,1.00)' "
            + "WHERE Id='RgEvent_Training02'") == 1, "test-only mismatched pose projection");
      }
      for (String resource : List.of("/gameplay_defaults.sql", "/quest_runtime_defaults.sql",
          "/quest_auxiliary_defaults.sql", "/inventory_capacity_defaults.sql", "/promotion_defaults.sql")) {
        try (var in = JemGuideTrial.class.getResourceAsStream(resource)) {
          for (var text : Database.splitStatements(new String(in.readAllBytes(), StandardCharsets.UTF_8))) {
            statement.execute(text);
          }
        }
      }
      try (var in = JemGuideTrial.class.getResourceAsStream("/stage_difficulty_enum.tsv");
          var insert = connection.prepareStatement("INSERT OR IGNORE INTO stage_difficulty_enum VALUES(?,?,?)")) {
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
    try (var connection = database.open()) {
      var category = GameplayMigration.class.getDeclaredMethod("reconcileQuestTypeLabels", Connection.class);
      category.setAccessible(true);
      category.invoke(null, connection);
    }
    StageLicenseRulesImporter.apply(database, original.toString());
    DungeonReturnMigration.apply(database);
    ProgressionMigration.apply(database, original.toString());
    LauncherMigration.apply(database);
    SkillGrowthMigration.apply(database);
    SkillActionsMigration.apply(database);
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
    if (mode.equals("preserve-code") || mode.equals("preserve-slot")) {
      int tab = mode.equals("preserve-code") ? 2 : 1;
      String code = mode.equals("preserve-code") ? "CONSUME_TAB" : "PENDING";
      try (var db = database.open();
          var insert = db.prepareStatement("INSERT INTO inventory_tab_map VALUES(?,'ROLE',?,'Fixture',NULL)")) {
        insert.setInt(1, tab);
        insert.setString(2, code);
        need(insert.executeUpdate() == 1, "isolated compatibility fixture");
      }
    }
    org.jfzr.feature.FeatureSchema.apply(database);
  }

}
