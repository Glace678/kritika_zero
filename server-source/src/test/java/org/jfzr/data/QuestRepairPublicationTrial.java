/*
 * 【模块职责】核实历史任务的两类目标元数据恢复与原版接取任务快照。
 * 【上游入口与下游输出】由 GameHandler 处理正常场景加载事件，核对 0x0B2E 与隔离库。
 * 【线程模型与不变量】只复制空玩家静态投影；虚构角色、历史和故障仅写入隔离库。
 * 【安全修改指南】封住资源摘要；不得取用真实角色，不把两类故障当成 50 类验收。
 */
package org.jfzr.data;


import io.netty.channel.embedded.EmbeddedChannel;
import java.util.List;
import org.jfzr.data.dao.QuestRulesDao;
import org.jfzr.game.GameContext;
import org.jfzr.handler.GameHandler;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.QuestCodec;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class QuestRepairPublicationTrial {
  private static final String OWNER = "normal-quest-test";

  private QuestRepairPublicationTrial() {}

  public static void main(String[] args) throws Exception {
    configureTrial(args);
    System.out.println("pid=" + ProcessHandle.current().pid());

    boolean fixed = Boolean.getBoolean("fixture.reportRepair");
    long stageOwner;
    long aliasOwner;
    long untouched;
    try (var game = begin()) {
      stageOwner = installRole(game, "StageRepair", "F_WARRIOR");
      aliasOwner = installRole(game, "AliasRepair", "ASSASSIN");
      untouched = installRole(game, "UntouchedRepair", "ASSASSIN");
      historyFixture(game, stageOwner);
      aliasFixture(game, aliasOwner, 1);
      aliasFixture(game, untouched, 0);
      observeRestore(game, stageOwner, fixed, false);
      observeRestore(game, aliasOwner, fixed, true);
      observeRestore(game, untouched, false, true);
      verifyStorage(game, stageOwner, aliasOwner, untouched);
    }
    try (var game = openTrial()) {
      observeRestore(game, stageOwner, false, false);
      observeRestore(game, aliasOwner, false, true);
      verifyStorage(game, stageOwner, aliasOwner, untouched);
    }
    System.out.println("PASS repairedMetadataTypes=2 progressUnchanged=true grants=0 process="
        + ProcessHandle.current().pid());
  }

  private static final String TIRI = "RgRd01_St01_003";
  private static final String DAILY = "Daily_Rg08_Ed20_001";
  private static final String RACHEL = "RgRd02_St01_003";

  private static final String ALIAS_QUEST = "Overcome_004_ASSASSIN_Ca";
  private static final String ALIAS_NPC = "Rg08_Overcome_Ep04_St0D";

  private static void historyFixture(GameContext game, long owner) throws Exception {
    try (var db = game.database().open()) {
      for (String quest : List.of(TIRI, DAILY, RACHEL)) {
        try (var mark = db.prepareStatement(
            "INSERT INTO character_quest(character_id,quest_id,state,state_num) VALUES(?,?,'ACCEPTED',3)");
            var goal = db.prepareStatement("INSERT INTO character_quest_objective VALUES(?,?,'ID',?,1,?,'')")) {
          mark.setLong(1, owner);
          mark.setString(2, quest);
          mark.executeUpdate();
          goal.setLong(1, owner);
          goal.setString(2, quest);
          goal.setString(3, RACHEL.equals(quest) ? "RgRd02Boss_Rachel_Easy" : "RgRd01Boss_Tiri_Easy");
          goal.setInt(4, DAILY.equals(quest) ? 0 : 1);
          goal.executeUpdate();
        }
      }
      try (var sql = db.createStatement()) {
        sql.executeUpdate("INSERT INTO character_quest_history(character_id,quest_id,state) VALUES("
            + owner + ",'RgRd01_St01_002','COMPLETED')");
        sql.executeUpdate("INSERT INTO character_quest_history(character_id,quest_id,state) VALUES("
            + owner + ",'RgRd02_St01_002','COMPLETED')");
        sql.executeUpdate("UPDATE quest_rule_definition SET source='unverified-shard' WHERE quest_id='" + RACHEL + "'");
      }
    }
  }

  private static void aliasFixture(GameContext game, long owner, int remaining) throws Exception {
    try (var db = game.database().open();
        var quest = db.prepareStatement(
            "INSERT INTO character_quest(character_id,quest_id,state,state_num) VALUES(?,?,'ACCEPTED',3)");
        var goal = db.prepareStatement("INSERT INTO character_quest_objective VALUES(?,?,'Id',?,1,?,'Ep04Stage0D')")) {
      quest.setLong(1, owner);
      quest.setString(2, ALIAS_QUEST);
      need(quest.executeUpdate() == 1, "test-only historical acceptance");
      goal.setLong(1, owner);
      goal.setString(2, ALIAS_QUEST);
      goal.setString(3, ALIAS_NPC);
      goal.setInt(4, remaining);
      need(goal.executeUpdate() == 1, "test-only historical objective metadata");
    }
  }

  private static void observeRestore(GameContext game, long owner, boolean correction, boolean alias)
      throws Exception {
    var channel = new EmbeddedChannel();
    try {
      var role = bind(game, channel, owner);
      var handler = new GameHandler(game);
      handler.onPacket(role, new Packet(0x8D5C, new byte[16]));
      List<Packet> frames = drain(channel);
      need(frames.stream().anyMatch(p -> p.opcode() == 4227), "no ordinary post-load quest state");
      var accepted = frames.stream().filter(p -> p.opcode() == 0x0B2E).toList();
      int expected = correction ? 1 : 0;
      need(accepted.size() == expected, "unexpected accepted-quest corrections=" + accepted.size()
          + " expected=" + expected + " for owner=" + owner);
      if (correction) {
        var snapshot = game.quests().snapshot(owner);
        String id = alias ? ALIAS_QUEST : TIRI;
        var target = snapshot.active().stream().filter(a -> id.equals(a.questId())).findFirst().orElseThrow();
        need("ACCEPTED".equals(target.state()), "recovery did not remain ACCEPTED");
        String stage = alias ? "Ep04Stage0D" : "Rg08_Ed20";
        need(target.objectives().stream().anyMatch(goal -> "ID".equals(goal.type())
              && goal.approvedStages().equals(stage) && goal.remaining() == 1),
            "expected authoritative corrected objective");
        byte[] canonical = org.jfzr.protocol.QuestCodec.loginAccepted(role.account(),
            game.characters().findById(owner).name(), snapshot);
        need(java.util.Arrays.equals(accepted.getFirst().body(), canonical), "not canonical own-account snapshot");
      }
      System.out.printf("normalActorsLoaded owner=%d mechanism=%s correction0B2E=%d state1043=true%n",
          owner, alias ? "type" : "stage", accepted.size());
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void verifyStorage(GameContext game, long stageOwner, long aliasOwner, long untouched)
      throws Exception {
    try (var db = game.database().open()) {
      need(objectives(db, stageOwner).equals(java.util.Map.of(
          TIRI, "ID:Rg08_Ed20:1", RACHEL, "ID::1", DAILY, "ID::0")), "stage source or progress changed");
      need(objectives(db, aliasOwner).get(ALIAS_QUEST).equals("ID:Ep04Stage0D:1"), "type not corrected");
      need(objectives(db, untouched).get(ALIAS_QUEST).equals("Id:Ep04Stage0D:0"), "ambiguous progress changed");
      need(count(db, "SELECT COUNT(*) FROM character_quest_reward_event") == 0, "improper grant");
      need(count(db, "SELECT COUNT(*) FROM character_quest_history") == 2, "improper completion");
      need(count(db, "SELECT COUNT(*) FROM character_inventory") == 0, "improper item grant");
      need(count(db, "SELECT COUNT(*) FROM game_character WHERE gold <> 0 OR exp <> 0") == 0,
          "unexpected wallet or experience");
    }
  }

  private static java.util.Map<String, String> objectives(java.sql.Connection db, long owner) throws Exception {
    var values = new java.util.TreeMap<String, String>();
    try (var check = db.prepareStatement("SELECT quest_id,condition_type,approved_stages,remaining_count"
        + " FROM character_quest_objective WHERE character_id=? ORDER BY quest_id,condition_key")) {
      check.setLong(1, owner);
      try (var rows = check.executeQuery()) {
        while (rows.next()) {
          values.put(rows.getString(1), rows.getString(2) + ":" + rows.getString(3) + ":" + rows.getInt(4));
        }
      }
    }
    return values;
  }

  private static long installRole(GameContext game, String name, String job) throws Exception {
    int type;
    try (var db = game.database().open();
        var select = db.prepareStatement("SELECT ClassType FROM ClassInfo WHERE Id=?")) {
      select.setString(1, job);
      try (var rows = select.executeQuery()) {
        need(rows.next(), "missing source class");
        type = rows.getInt(1);
      }
    }
    var account = game.accounts().findOrCreate(OWNER + name, "");
    var role = game.characters().create(account.id(), 0, name, type);
    try (var db = game.database().open();
        var stmt = db.prepareStatement("UPDATE game_character SET level=70 WHERE id=?")) {
      stmt.setLong(1, role.id());
      need(stmt.executeUpdate() == 1, "saved isolate-only character level");
    }
    return role.id();
  }

  private static Session bind(GameContext game, EmbeddedChannel channel, long owner) {
    var role = game.characters().findById(owner);
    var session = new Session("owned-repair", channel, Stage.GAME);
    session.account(OWNER + role.name());
    session.accountId(role.accountId());
    session.selectCharacter(role);
    session.playerSerial(Math.toIntExact(owner));
    session.currentStage("Ep02Village01");
    session.combatSector("Sector01");
    session.villageEntry(true);
    return session;
  }

  private static java.nio.file.Path resources;
  private static java.nio.file.Path testFile;

  private static long count(java.sql.Connection db, String query) throws Exception {
    try (var sql = db.createStatement(); var rows = sql.executeQuery(query)) {
      need(rows.next(), "missing isolated scalar");
      return rows.getLong(1);
    }
  }

  private static void configureTrial(String[] args) throws Exception {
    if (args.length != 4) {
      throw new IllegalArgumentException("Expected approved projection, new work, original and minimal Resource");
    }
    var input = java.nio.file.Path.of(args[0]).toRealPath();
    var scratch = java.nio.file.Path.of(args[1]).toRealPath();
    resources = java.nio.file.Path.of(args[2]).toRealPath();
    need(!scratch.startsWith(resources) && !resources.startsWith(scratch)
        && !input.startsWith(scratch) && scratch.getFileName().toString().startsWith("guide-trial-"),
        "isolated test directory overlaps approved input");
    try (var entries = java.nio.file.Files.list(scratch)) {
      need(entries.findAny().isEmpty(), "isolated test directory must be new");
    }
    testFile = scratch.resolve("owned-guide.db");
    var digest = java.security.MessageDigest.getInstance("SHA-256");
    try (var stream = new java.security.DigestInputStream(java.nio.file.Files.newInputStream(input), digest)) {
      stream.transferTo(java.io.OutputStream.nullOutputStream());
    }
    String pin = java.util.HexFormat.of().formatHex(digest.digest());
    need(pin.equals("e51204a49bc960257e6a6b2357eff4d3434699cd42feaab0937b4450908ff5fa"),
        "not the independently reconstructed empty static projection");
    java.nio.file.Files.copy(input, testFile);
    System.setProperty("jfzr.db.path", testFile.toString());
    System.setProperty("jfzr.resource.root", java.nio.file.Path.of(args[3]).toRealPath().toString());
    System.setProperty("jfzr.frame.mode", "framed");
    System.setProperty("jfzr.solo.enabled", "true");
  }

  private static GameContext begin() throws Exception {
    try (var db = new Database(testFile.toString())) {
      db.applySchema();
      EquipmentMigration.apply(db, testFile.getParent().toString());
      try (var connection = db.open(); var sql = connection.createStatement()) {
        applyDefaults(sql);
        sql.execute("ALTER TABLE character_inventory ADD COLUMN tab INTEGER NOT NULL DEFAULT 0");
        sql.execute("ALTER TABLE character_inventory ADD COLUMN option_choice TEXT");
        sql.execute("ALTER TABLE character_inventory ADD COLUMN expire_time TEXT");
        sql.execute("ALTER TABLE character_quest ADD COLUMN quest_type TEXT");
        sql.execute("ALTER TABLE character_quest_history ADD COLUMN quest_type TEXT");
        sql.execute("CREATE TABLE quest_category_zh(category TEXT PRIMARY KEY,zh TEXT NOT NULL)");
        sql.execute("INSERT INTO gameplay_setting SELECT 'quest.max_accepted',MAX(accept_limit),'QuestSetting.xml'"
            + " FROM cinematic_trial_inputs");
        sql.execute("INSERT INTO quest_rule_definition SELECT q.Id,q.Category,q.Level,c.xml,q.src_file"
            + " FROM Quest q JOIN cinematic_trial_inputs c ON q.Id=c.id");
        sql.execute("INSERT INTO stage_difficulty_enum VALUES('NORMAL',1,'stage_difficulty_enum.tsv')");
        sql.execute("CREATE TABLE inventory_tab_map(code TEXT PRIMARY KEY,tab_value INTEGER UNIQUE,scope TEXT)");
        seedRoleTabs(connection);
        sql.execute("CREATE TABLE IF NOT EXISTS solo_enhance_blessing(instance_id INTEGER,character_id INTEGER)");
        rewardCurve(connection);
      }
      ProgressionMigration.apply(db, resources.toString());
      LauncherMigration.apply(db);
      SkillGrowthMigration.apply(db);
    }
    return openTrial();
  }

  private static void applyDefaults(java.sql.Statement sql) throws Exception {
    for (String resource : List.of("/gameplay_defaults.sql", "/quest_runtime_defaults.sql",
        "/quest_auxiliary_defaults.sql", "/inventory_capacity_defaults.sql")) {
      try (var stream = QuestRepairPublicationTrial.class.getResourceAsStream(resource)) {
        var text = new String(stream.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        for (String fragment : Database.splitStatements(text)) {
          sql.execute(fragment);
        }
      }
    }
  }

  private static void seedRoleTabs(java.sql.Connection connection) throws Exception {
    try (var tab = connection.prepareStatement("INSERT INTO inventory_tab_map VALUES(?,?,'ROLE')")) {
      for (String code : List.of("EQUIPMENT_TAB", "CONSUME_TAB", "QUEST_TAB")) {
        tab.setString(1, code);
        tab.setInt(2, org.jfzr.util.InventoryTabIndex.of(code));
        tab.executeUpdate();
      }
    }
  }

  private static void rewardCurve(java.sql.Connection connection) throws Exception {
    var path = resources.resolve("Common/Database/QuestRewardByLevel.xml");
    var table = QuestRulesDao.document(path).getElementsByTagName("Rewards").item(0);
    for (var row : QuestRulesDao.read((org.w3c.dom.Element) table).children()) {
      int level = Math.toIntExact(row.number("key", 0));
      if (level != 5 && level != 7) {
        continue;
      }
      try (var insert = connection.prepareStatement("INSERT INTO quest_reward_by_level VALUES(?,?,?,'QuestRewardByLevel.xml')")) {
        insert.setInt(1, level);
        insert.setLong(2, row.child("value").number("Exp", -1));
        insert.setLong(3, row.child("value").number("Gold", -1));
        insert.executeUpdate();
      }
    }
  }

  private static GameContext openTrial() throws Exception {
    var config = org.jfzr.config.ServerConfig.load();
    var db = new Database(config.databasePath(), config.soloBalance());
    var constructor = GameContext.class.getDeclaredConstructor(
        org.jfzr.config.ServerConfig.class, Database.class);
    constructor.setAccessible(true);
    return constructor.newInstance(config, db);
  }

  private static List<Packet> drain(EmbeddedChannel channel) {
    var frames = new java.util.ArrayList<Packet>();
    for (io.netty.buffer.ByteBuf row = channel.readOutbound(); row != null; row = channel.readOutbound()) {
      try {
        int length = row.readUnsignedShortLE();
        row.readUnsignedShortLE();
        int opcode = row.readUnsignedShortLE();
        need(length == row.readableBytes() + org.jfzr.protocol.FrameCodec.HEADER_LEN, "frame length");
        byte[] body = new byte[row.readableBytes()];
        row.readBytes(body);
        frames.add(new Packet(opcode, body));
      } finally {
        row.release();
      }
    }
    return frames;
  }

  private static void need(boolean ok, String label) {
    if (!ok) {
      throw new AssertionError(label);
    }
  }
}
