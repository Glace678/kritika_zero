/* 【模块职责】隔离登录恢复时核对真实刺客旧目标拼写迁移，不发放或补造奖励。
 * 【上游入口与下游输出】只接受自身小型静态证明投影；合成会话走正式 QuestSync.restore。
 * 【线程模型与不变量】每个进程仅用一份新 SQLite，检查重登、对照和严格 NPC 位置。
 * 【安全修改指南】不要读取玩家档；未核实次数、状态、原始来源不做自动修复。
 */
package org.jfzr.data;

import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import org.jfzr.config.ServerConfig;
import org.jfzr.game.GameContext;
import org.jfzr.game.QuestSync;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;
import org.jfzr.world.quest.QuestDeadlockDoctor;

public final class QuestLegacyAliasRepairRegression {
  private static final String QUEST = "Overcome_004_ASSASSIN_Ca";
  private static final String ALIAS = "Rg08_Overcome_Ep04_St0D";
  private static final String FIRST = "Rg08_Overcome_Ep04_St0C";

  public static void main(String[] args) throws Exception {
    Path seed = Path.of(args[0]).toRealPath();
    Path home = Path.of(args[1]).toRealPath();
    verifySeed(seed);
    Path proof = home.resolve("proof.db");
    Files.copy(seed, proof);
    System.setProperty("jfzr.resource.root", Path.of(args[2]).toRealPath().toString());
    System.setProperty("jfzr.db.path", proof.toString());
    try (var db = new Database(proof.toString())) {
      setup(db, home);
    }
    var original = QuestDeadlockDoctor.inspect(proof, 1, 1);
    need(original.findings().stream().anyMatch(finding ->
        finding.quest().equals(QUEST) && finding.code().name().equals("UNVERIFIED_NPC_TYPE")),
        "missing old diagnosis");
    firstRestore(proof);
    secondRestore(proof);
    System.out.printf("legacy_alias_login_restored=true old_progress_unchanged=4 proof_pid=%d%n",
        ProcessHandle.current().pid());
  }

  private static void verifySeed(Path seed) throws Exception {
    need(seed.getFileName().toString().equals("owned-static.db") && Files.size(seed) < 300_000, "bad proof seed");
    byte[] data = Files.readAllBytes(seed);
    String approved = "c0b38c6505502b665ba06b47d662f94bd019c1f455db48cf9dcb553b03a754c2";
    need(approved.equals(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data))),
        "not the approved empty-player proof projection");
  }

  private static void setup(Database db, Path home) throws Exception {
    db.applySchema();
    EquipmentMigration.apply(db, home.toString());
    try (var connection = db.open(); var sql = connection.createStatement()) {
      executeResource(connection, "/gameplay_defaults.sql");
      executeResource(connection, "/quest_runtime_defaults.sql");
      executeResource(connection, "/quest_auxiliary_defaults.sql");
      sql.execute("ALTER TABLE character_quest ADD COLUMN quest_type TEXT");
      sql.execute("ALTER TABLE character_quest_history ADD COLUMN quest_type TEXT");
      installDifficulty(connection);
      sql.execute("INSERT INTO account(id,login) VALUES(1,'OwnAliasRepair')");
      for (int owner = 1; owner <= 5; owner++) {
        sql.execute("INSERT INTO game_character(id,account_id,slot_index,name,class_id,level)"
            + " SELECT " + owner + ",1," + owner + ",'OwnAlias" + owner
            + "',CAST(ClassType AS INTEGER),70 FROM ClassInfo WHERE Id='ASSASSIN'");
        sql.execute("INSERT INTO character_quest(character_id,quest_id,state,source)"
            + " VALUES(" + owner + ",'" + QUEST + "','ACCEPTED','legacy-metadata-fixture')");
        sql.execute("INSERT INTO character_quest_history(character_id,quest_id)"
            + " VALUES(" + owner + ",'Overcome_003_ASSASSIN_Ca')");
      }
      var insert = "INSERT INTO character_quest_objective VALUES(%d,'" + QUEST + "','%s','"
          + ALIAS + "',1,%d,'%s')";
      sql.execute(insert.formatted(1, "Id", 1, "Ep04Stage0D"));
      sql.execute(insert.formatted(2, "Id", 0, "Ep04Stage0D"));
      sql.execute(insert.formatted(3, "Id", 1, "Ep04Stage0C"));
      sql.execute(insert.formatted(4, "Id", 1, "Ep04Stage0D"));
      sql.execute(insert.formatted(4, "ID", 1, "Ep04Stage0D"));
      sql.execute(insert.formatted(5, "Id", 1, "Ep04Stage0D"));
      sql.execute("INSERT INTO character_quest_history(character_id,quest_id) VALUES(5,'" + QUEST + "')");
    }
  }

  private static void installDifficulty(Connection connection) throws Exception {
    try (var source = QuestLegacyAliasRepairRegression.class.getResourceAsStream("/stage_difficulty_enum.tsv");
         var install = connection.prepareStatement("INSERT INTO stage_difficulty_enum VALUES(?,?,?)")) {
      need(source != null, "missing canonical difficulty table");
      String table = new String(source.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
      String[] fields = table.lines().filter(line -> line.startsWith("HELL\t4\t"))
          .findFirst().orElseThrow().split("\t", 3);
      install.setString(1, fields[0]);
      install.setInt(2, Integer.parseInt(fields[1]));
      install.setString(3, fields[2]);
      install.executeUpdate();
    }
  }

  private static void executeResource(Connection connection, String resource) throws Exception {
    try (var stream = QuestLegacyAliasRepairRegression.class.getResourceAsStream(resource);
        var sql = connection.createStatement()) {
      need(stream != null, "missing schema");
      var text = new String(stream.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
      for (var fragment : Database.splitStatements(text)) {
        sql.execute(fragment);
      }
    }
  }

  private static GameContext app(Database db) throws Exception {
    var constructor = GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
    constructor.setAccessible(true);
    return constructor.newInstance(ServerConfig.load(), db);
  }

  private static Session bind(GameContext game, EmbeddedChannel channel, int owner) {
    Session session = new Session("private-owned-alias", channel, Stage.GAME);
    session.account("OwnAliasRepair");
    session.accountId(1L);
    session.selectCharacter(game.characters().findById(owner));
    session.playerSerial(owner);
    return session;
  }

  private static void firstRestore(Path proof) throws Exception {
    try (var db = new Database(proof.toString()); var game = app(db)) {
      var service = new QuestSync(game);
      for (int owner = 1; owner <= 5; owner++) {
        var channel = new EmbeddedChannel();
        try {
          service.restore(bind(game, channel, owner));
        } finally {
          channel.finishAndReleaseAll();
        }
      }
      expectRow(db, 1, "ID", 1, "Ep04Stage0D");
      expectRow(db, 2, "Id", 0, "Ep04Stage0D");
      expectRow(db, 3, "Id", 1, "Ep04Stage0C");
      expectRow(db, 4, "Id", 1, "Ep04Stage0D");
      expectRow(db, 4, "ID", 1, "Ep04Stage0D");
      expectRow(db, 5, "Id", 1, "Ep04Stage0D");
    }
  }

  private static void secondRestore(Path proof) throws Exception {
    try (var reopened = new Database(proof.toString()); var game = app(reopened)) {
      var channel = new EmbeddedChannel();
      try {
        var service = new QuestSync(game);
        var session = bind(game, channel, 1);
        service.restore(session);
        expectRow(reopened, 1, "ID", 1, "Ep04Stage0D");
        killed(service, session, "Ep04Stage0D", ALIAS, 3, 41);
        killed(service, session, "Ep04Stage0C", ALIAS, 4, 42);
        expectRow(reopened, 1, "ID", 1, "Ep04Stage0D");
        killed(service, session, "Ep04Stage0C", FIRST, 4, 43);
        killed(service, session, "Ep04Stage0D", ALIAS, 4, 44);
        expectRow(reopened, 1, "ID", 0, "Ep04Stage0D");
        need("COMPLETABLE".equals(game.quests().stateOf(1, QUEST)), "real HELL objectives did not progress");
        noGrants(reopened);
      } finally {
        channel.finishAndReleaseAll();
      }
    }
  }

  private static void killed(QuestSync sync, Session session, String stage, String npc,
      int difficulty, int serial) {
    session.currentStage(stage);
    session.dungeonDifficulty(difficulty);
    session.dungeonRunId("run-alias-repair");
    session.questNpc(serial, npc);
    session.noteQuestDeath(serial);
    sync.drainDeaths(session);
  }

  private static void expectRow(Database db, int owner, String kind, int remaining, String stage)
      throws Exception {
    String sql = """
        SELECT required_count,remaining_count,approved_stages FROM character_quest_objective
        WHERE character_id=? AND quest_id=? AND condition_type=? AND condition_key=?
        """;
    try (var connection = db.open(); var query = connection.prepareStatement(sql)) {
      query.setInt(1, owner);
      query.setString(2, QUEST);
      query.setString(3, kind);
      query.setString(4, ALIAS);
      try (var row = query.executeQuery()) {
        need(row.next() && row.getInt(1) == 1 && row.getInt(2) == remaining && row.getString(3).equals(stage)
            && !row.next(), "legacy row check " + owner + " expected " + kind + "/" + remaining);
      }
    }
  }

  private static void noGrants(Database db) throws Exception {
    try (var connection = db.open(); var sql = connection.createStatement()) {
      for (String query : List.of("SELECT 1 FROM character_inventory", "SELECT 1 FROM character_quest_reward_event",
          "SELECT 1 FROM game_character WHERE gold<>0 OR exp<>0",
          "SELECT 1 FROM character_quest_history WHERE quest_id='" + QUEST + "' AND character_id<>5")) {
        try (var check = sql.executeQuery(query)) {
          need(!check.next(), "repair manufactured rewards/history");
        }
      }
    }
  }

  private static void need(boolean okay, String message) {
    if (!okay) {
      throw new AssertionError(message);
    }
  }
}
