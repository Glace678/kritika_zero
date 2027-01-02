// 【模块职责】端到端验证关卡动态任务刷怪（CreateNpcInfos）与服务端归因召唤击杀（SummonNpcHuntingCount）。
// 【上游入口与下游输出】创建隔离 SQLite 夹具，驱动 StageFixedRoster、StageCombatState、QuestStageProgress 与 QuestRuntimeDao。
// 【线程模型与不变量】独立临时库与内嵌通道；普通击杀、错关召唤击杀与已通关扇区重进均不得产生误推进或重复刷怪。
// 【安全修改指南（供人类与轻量 AI 阅读）】保留双角色对照、清图重进、去重与召唤死队列隔离断言，不依赖私有资源库。

package org.jfzr.game;

import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.List;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.QuestDao;
import org.jfzr.data.dao.QuestRulesDao;
import org.jfzr.data.dao.QuestRuntimeDao;
import org.jfzr.data.dao.QuestSceneDao;
import org.jfzr.protocol.NpcSpawnCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;
import org.jfzr.world.quest.QuestDeadlockDoctor;

public final class StageQuestSpawnAndSummonRegression {
  private static final String STAGE = "Ep99Stage01";
  private static final String SECTOR = "Sector01";
  private static final String Q_CREATE = "Q_CreateNpc_01";
  private static final String Q_SUMMON = "Q_Summon_01";
  private static final String NPC_FIXED = "NpcFixed01";
  private static final String NPC_DYN = "NpcDynBoss01";
  private static final String NPC_MISC = "NpcDynMisc01";

  private StageQuestSpawnAndSummonRegression() {}

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("stage-quest-spawn-summon-");
    Path dbPath = dir.resolve("fixture.db");
    String prevDb = System.getProperty("jfzr.db.path");
    String prevRes = System.getProperty("jfzr.resource.root");
    try {
      seedDatabase(dbPath);
      System.setProperty("jfzr.db.path", dbPath.toString());
      System.setProperty("jfzr.resource.root", Path.of("resource-minimal").toAbsolutePath().toString());
      var config = ServerConfig.load();
      var stages = org.jfzr.protocol.WaveSpawner.prepareResourceRoot(config.effectiveResourceRoot());
      try (var db = new Database(dbPath.toString());
          var context = new GameContext(config, db, stages)) {
        verifyCreateNpcE2e(context);
        verifySummonKillE2e(context, dbPath);
      }
      System.out.println("StageQuestSpawnAndSummonRegression PASS");
    } finally {
      restoreProp("jfzr.db.path", prevDb);
      restoreProp("jfzr.resource.root", prevRes);
      cleanup(dir);
    }
  }

  private static void verifyCreateNpcE2e(GameContext context) {
    var runtime = context.stageQuestRuntime();
    var quests = context.quests();
    var roster = new StageFixedRoster(context);
    var rules = new QuestRulesDao(context.database());
    var messages = new QuestMessages(context);
    var progress = new QuestStageProgress(context, rules, messages);

    var accept = runtime.accept(2L, Q_CREATE);
    check(accept.ok() && accept.changed(), "Q_CreateNpc_01 must be accepted: " + accept.code());

    var ch1 = new EmbeddedChannel();
    var ch2 = new EmbeddedChannel();
    try {
      Session withoutQuest = dungeonSession(ch1, 1, "NoQuestRole");
      List<Packet> basePackets = roster.packets(withoutQuest, STAGE, SECTOR);
      check(basePackets.size() == 1, "Character without quest must only see fixed NPC");
      check(NPC_FIXED.equals(decodeNpc(basePackets.getFirst()).npcId()), "Expected fixed NPC");

      Session withQuest = dungeonSession(ch2, 2, "QuestRole");
      List<Packet> dynPackets = roster.packets(withQuest, STAGE, SECTOR);
      check(dynPackets.size() == 3, "Expected 1 fixed + 2 dynamic spawns, got " + dynPackets.size());
      var boss = decodeNpc(dynPackets.get(1));
      var misc = decodeNpc(dynPackets.get(2));
      check(NPC_DYN.equals(boss.npcId()) && "ENEMY".equals(boss.teamId()), "Wrong dynamic boss spawn");
      check(boss.maxHp() == 5000L && boss.hp() == 5000L, "NpcVitalSync did not rewrite dynamic boss HP");
      check(Math.abs(boss.position().x() - 120.5f) < 0.01f && Math.abs(boss.position().z() - 45.25f) < 0.01f,
          "Wrong dynamic boss position");
      check(NPC_MISC.equals(misc.npcId()) && "MISC".equals(misc.teamId()), "Wrong dynamic misc spawn");
      check(NPC_DYN.equals(withQuest.questNpcId(boss.serial())), "Dynamic boss not registered in questNpc");
      check(NPC_MISC.equals(withQuest.questNpcId(misc.serial())), "Dynamic misc not registered in questNpc");

      withQuest.clearedSectors().add(STAGE + "/" + SECTOR);
      List<Packet> reentry = roster.packets(withQuest, STAGE, SECTOR);
      check(reentry.size() == 1, "Cleared sector re-entry must not re-spawn dynamic quest NPCs");

      withQuest.noteQuestDeath(boss.serial());
      progress.drainDeaths(withQuest);
      check("COMPLETABLE".equals(quests.stateOf(2L, Q_CREATE)), "Q_CreateNpc_01 should be COMPLETABLE");
      var done = runtime.complete(2L, Q_CREATE, "", false);
      check(done.ok() && done.changed(), "Q_CreateNpc_01 must complete cleanly: " + done.code());
      check(quests.snapshot(2L).completed().stream().anyMatch(c -> Q_CREATE.equals(c.questId())),
          "Q_CreateNpc_01 should be in completed history");
    } finally {
      ch1.finishAndReleaseAll();
      ch2.finishAndReleaseAll();
    }
  }

  private static void verifySummonKillE2e(GameContext context, Path dbPath) throws Exception {
    var runtime = context.stageQuestRuntime();
    var quests = context.quests();
    var rules = new QuestRulesDao(context.database());
    var messages = new QuestMessages(context);
    var progress = new QuestStageProgress(context, rules, messages);

    var accept = runtime.accept(2L, Q_SUMMON);
    check(accept.ok() && accept.changed(), "Q_Summon_01 must be accepted: " + accept.code());
    assertSummonCounter(context.database(), 2L, Q_SUMMON, 2, 2);

    var ch = new EmbeddedChannel();
    try {
      Session session = dungeonSession(ch, 2, "QuestRole");
      var combat = session.stageRoom().combat();

      session.questNpc(8888, NPC_DYN);
      session.noteQuestDeath(8888);
      progress.drainDeaths(session);
      assertSummonCounter(context.database(), 2L, Q_SUMMON, 2, 2);

      combat.registerSummonedNpc(9001, "WrongStage");
      combat.onMonsterDeath(session, 9001);
      progress.drainDeaths(session);
      assertSummonCounter(context.database(), 2L, Q_SUMMON, 2, 2);

      combat.registerSummonedNpc(9002, STAGE);
      check(combat.isSummonedNpc(9002), "Summoned serial must be tracked");
      combat.onMonsterDeath(session, 9002);
      combat.onMonsterDeath(session, 9002);
      progress.drainDeaths(session);
      assertSummonCounter(context.database(), 2L, Q_SUMMON, 2, 1);
      check("ACCEPTED".equals(quests.stateOf(2L, Q_SUMMON)), "Should still be ACCEPTED after 1/2 kills");

      var report = QuestDeadlockDoctor.inspect(dbPath, 1L, 2L);
      for (var finding : report.findings()) {
        check(finding.code() != QuestDeadlockDoctor.Code.UNSUPPORTED_SUMMON_OBJECTIVE,
            "Unexpected UNSUPPORTED_SUMMON_OBJECTIVE finding");
      }

      combat.registerSummonedNpc(9003, STAGE);
      combat.onMonsterDeath(session, 9003);
      progress.drainDeaths(session);
      assertSummonCounter(context.database(), 2L, Q_SUMMON, 2, 0);
      check("COMPLETABLE".equals(quests.stateOf(2L, Q_SUMMON)), "Q_Summon_01 should be COMPLETABLE");

      var done = runtime.complete(2L, Q_SUMMON, "", false);
      check(done.ok() && done.changed(), "Q_Summon_01 must complete cleanly: " + done.code());
      check(quests.snapshot(2L).completed().stream().anyMatch(c -> Q_SUMMON.equals(c.questId())),
          "Q_Summon_01 should be in completed history");
    } finally {
      ch.finishAndReleaseAll();
    }
  }

  private static Session dungeonSession(EmbeddedChannel ch, int charId, String name) {
    var session = new Session("test-acc", ch, Stage.GAME);
    session.accountId(1);
    session.characterId(charId);
    session.playerSerial(1000 + charId);
    session.currentStage(STAGE);
    session.combatSector(SECTOR);
    session.villageEntry(false);
    session.dungeonDifficulty(1);
    session.dungeonRunId("run-" + charId);
    return session;
  }

  private static NpcSpawnCodec.CreateNpc decodeNpc(Packet packet) {
    check(packet.opcode() == NpcSpawnCodec.CREATE_NPC, "Expected opcode 0x6D54");
    return NpcSpawnCodec.decodeCreateNpc(packet.body()).value();
  }

  private static void assertSummonCounter(
      Database db, long charId, String questId, int required, int remaining) throws Exception {
    try (Connection conn = db.open()) {
      try (PreparedStatement obj = conn.prepareStatement(
          "SELECT COUNT(*) FROM character_quest_objective WHERE character_id=? AND quest_id=?")) {
        obj.setLong(1, charId);
        obj.setString(2, questId);
        try (ResultSet rs = obj.executeQuery()) {
          check(rs.next() && rs.getInt(1) == 0, "Summon quest must not write character_quest_objective");
        }
      }
      try (PreparedStatement cnt = conn.prepareStatement(
          "SELECT target, required_count, remaining_count FROM character_quest_counter"
              + " WHERE character_id=? AND quest_id=? AND kind='SUMMON'")) {
        cnt.setLong(1, charId);
        cnt.setString(2, questId);
        try (ResultSet rs = cnt.executeQuery()) {
          check(rs.next(), "Missing SUMMON counter row");
          check(STAGE.equals(rs.getString(1)), "Wrong SUMMON target stage");
          check(rs.getInt(2) == required && rs.getInt(3) == remaining,
              "Expected " + required + "/" + remaining + ", got " + rs.getInt(2) + "/" + rs.getInt(3));
        }
      }
    }
  }

  private static void seedDatabase(Path dbPath) throws Exception {
    try (var db = new Database(dbPath.toString())) {
      db.applySchema();
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        // The real promotion migration creates an index on this existing static catalog.
        st.execute("CREATE TABLE Npc(row_id INTEGER PRIMARY KEY, Id TEXT, DefaultActionId TEXT,"
            + " Scale TEXT, RaceId TEXT, ClassType TEXT, Rank TEXT, Ignorable TEXT,"
            + " DeltaLevel TEXT, Level TEXT, _parent_type TEXT, AiScript TEXT, HpGaugeLine TEXT, ActionListId TEXT)");
        for (String res : List.of(
            "/gameplay_defaults.sql",
            "/quest_runtime_defaults.sql",
            "/quest_auxiliary_defaults.sql",
            "/progression_defaults.sql",
            "/promotion_defaults.sql")) {
          applySql(st, res);
        }
        createSdbTables(st);
        seedStageAndNpcs(st);
        seedQuestsAndRoles(st);
      }
    }
  }

  private static void applySql(Statement st, String resource) throws Exception {
    try (var in = Database.class.getResourceAsStream(resource)) {
      check(in != null, "Missing SQL resource " + resource);
      String raw = new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
      StringBuilder clean = new StringBuilder();
      for (String line : raw.split("\n")) {
        if (!line.trim().startsWith("--")) {
          clean.append(line).append('\n');
        }
      }
      for (String stmt : clean.toString().split(";\\s*\\r?\\n")) {
        String trimmed = stmt.trim();
        if (trimmed.endsWith(";")) {
          trimmed = trimmed.substring(0, trimmed.length() - 1).trim();
        }
        if (!trimmed.isEmpty()) {
          st.execute(trimmed);
        }
      }
    }
  }

  private static void createSdbTables(Statement st) throws Exception {
    st.execute("ALTER TABLE character_quest ADD COLUMN quest_type TEXT");
    st.execute("ALTER TABLE character_quest_history ADD COLUMN quest_type TEXT");
    st.execute("ALTER TABLE character_exp_event ADD COLUMN base_amount INTEGER");
    st.execute("ALTER TABLE character_exp_event ADD COLUMN multiplier REAL");
    st.execute("INSERT OR IGNORE INTO character_exp_curve(level, required_exp, source) VALUES(1, 1000, 'test'), (2, 2000, 'test')");
    st.execute("CREATE TABLE IF NOT EXISTS quest_category_zh(category TEXT PRIMARY KEY, zh TEXT)");
    st.execute("CREATE TABLE IF NOT EXISTS character_inventory(id INTEGER PRIMARY KEY, character_id INTEGER,"
        + " item_id TEXT, stack_count INTEGER, tab INTEGER, slot_index INTEGER, equipped INTEGER DEFAULT 0)");
    st.execute("CREATE TABLE IF NOT EXISTS character_stage_license(character_id INTEGER, license_id TEXT,"
        + " PRIMARY KEY(character_id, license_id))");
    st.execute("CREATE TABLE IF NOT EXISTS skill_level_growth_rule(skill_id TEXT PRIMARY KEY,"
        + " enabled INTEGER NOT NULL DEFAULT 1, source TEXT NOT NULL)");
    st.execute("CREATE TABLE IF NOT EXISTS Skill(Id TEXT, SkillDetailInfo_MinLevelToLearn TEXT,"
        + " SkillDetailInfo_LearnInterval TEXT, SkillDetailInfo_MaxLevel TEXT,"
        + " SkillDetailInfo_AutoLearnSkillLevel TEXT, SkillDetailInfo_LimitedLevel TEXT,"
        + " OwnerClassType TEXT, UsableClassTypeList TEXT, SkillType TEXT, SkillDetailInfo_SpToLearn TEXT)");
    st.execute("INSERT OR IGNORE INTO quest_category_zh VALUES('GUIDE', '引导')");
    st.execute("CREATE TABLE StageInfo(row_id INTEGER PRIMARY KEY, Id TEXT, Level TEXT,"
        + " RandomSector_Enable TEXT, IsStageLevelByPlayer TEXT, StageType TEXT, MaxDailyPlayCount TEXT)");
    st.execute("CREATE TABLE Sector(row_id INTEGER PRIMARY KEY, Id TEXT, _parent_table TEXT,"
        + " _parent_row_id TEXT, _ordinal TEXT)");
    st.execute("CREATE TABLE PopInfo(row_id INTEGER PRIMARY KEY, NpcId TEXT, TeamId TEXT,"
        + " DefaultActionId TEXT, LocationId TEXT, Position TEXT, Direction TEXT,"
        + " _parent_table TEXT, _parent_row_id TEXT, _ordinal TEXT)");
    st.execute("CREATE TABLE AdditionalNpcPopInfosType(row_id INTEGER PRIMARY KEY,"
        + " _parent_table TEXT, _parent_row_id TEXT, _ordinal TEXT)");
    st.execute("CREATE TABLE AdditionalNpcPopInfo(row_id INTEGER PRIMARY KEY, NpcId TEXT,"
        + " _parent_table TEXT, _parent_row_id TEXT, _ordinal TEXT)");
    st.execute("CREATE TABLE PopGroupInfo(row_id INTEGER PRIMARY KEY,"
        + " _parent_table TEXT, _parent_row_id TEXT, _ordinal TEXT)");
    st.execute("CREATE TABLE FixedNpc(row_id INTEGER PRIMARY KEY, Id TEXT, Position TEXT, Direction TEXT,"
        + " Scale TEXT, _parent_table TEXT, _parent_row_id TEXT, _ordinal TEXT)");
    st.execute("CREATE TABLE FixedNpcByQuest(row_id INTEGER PRIMARY KEY, Visible TEXT, QuestId TEXT,"
        + " QuestType TEXT, MinimumDifficulty TEXT, _parent_table TEXT, _parent_row_id TEXT, _ordinal TEXT)");
    st.execute("CREATE TABLE npc_vital_default(npc_id TEXT PRIMARY KEY, hit_counter INTEGER,"
        + " absolute_hp INTEGER, hp_rate REAL, little_hp INTEGER)");
    st.execute("CREATE TABLE ClassInfo(ClassType TEXT, Id TEXT, EquipCategories TEXT, DefaultQuest TEXT)");
    st.execute("CREATE TABLE Quest(row_id INTEGER PRIMARY KEY, Id TEXT, Category TEXT, AcceptNpc TEXT,"
        + " CompleteNpc TEXT, Level TEXT, AcceptCondition_Level TEXT, AcceptCondition_PrecedingQuests TEXT,"
        + " CompleteCondition_MinimumDifficulty TEXT, AcceptCondition_Classes TEXT,"
        + " StageIds TEXT, src_file TEXT)");
    st.execute("CREATE TABLE NpcCondition(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT,"
        + " _ordinal TEXT, Type TEXT, Key TEXT, Value TEXT, ApprovedStages TEXT, SummonNpcHuntingCount TEXT)");
    st.execute("CREATE TABLE CreateNpcInfos(row_id INTEGER PRIMARY KEY, _parent_table TEXT,"
        + " _parent_row_id TEXT, _ordinal TEXT, StageId TEXT, SectorId TEXT, MinimumDifficulty TEXT)");
    st.execute("CREATE TABLE CreateNpcs(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT,"
        + " _ordinal TEXT, Id TEXT, TeamId TEXT, DefaultActionId TEXT, LocationId TEXT,"
        + " Position TEXT, Direction TEXT, Scale TEXT)");
    st.execute("CREATE TABLE CreateMiscs(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT,"
        + " _ordinal TEXT, Id TEXT, TeamId TEXT, DefaultActionId TEXT, LocationId TEXT,"
        + " Position TEXT, Direction TEXT, Scale TEXT)");
  }

  private static void seedStageAndNpcs(Statement st) throws Exception {
    st.execute("INSERT OR IGNORE INTO gameplay_setting(key, value, source)"
        + " VALUES('quest.max_accepted', '30', 'test'), ('progression.max_level', '70', 'test')");
    st.execute("INSERT OR IGNORE INTO quest_reward_by_level(level, exp, gold, source)"
        + " VALUES(1, 0, 0, 'test')");
    st.execute("INSERT OR IGNORE INTO stage_difficulty_enum(name, wire_value, source)"
        + " VALUES('NORMAL', 1, 'test'), ('HARD', 2, 'test')");
    st.execute("INSERT INTO StageInfo VALUES(1, '" + STAGE + "', '1', 'false', 'false', 'STAGE', '0')");
    st.execute("INSERT INTO Sector VALUES(10, '" + SECTOR + "', 'StageInfo', '1', '0')");
    st.execute("INSERT INTO FixedNpc VALUES(1, '" + NPC_FIXED
        + "', '(0, 0)', '(0, 0, 1)', '(1, 1, 1)', 'Sector', '10', '0')");
    String npcColumns = "(row_id,Id,DefaultActionId,Scale,RaceId,ClassType,Rank,Ignorable,"
        + "DeltaLevel,Level,_parent_type,AiScript,HpGaugeLine)";
    st.execute("INSERT INTO Npc" + npcColumns + " VALUES(1, '" + NPC_FIXED + "', 'Stand', '(1, 1, 1)', 'Human',"
        + " 'NPC', 'NORMAL', 'false', '0', '1', '', '', '')");
    st.execute("INSERT INTO Npc" + npcColumns + " VALUES(2, '" + NPC_DYN + "', 'Idle01', '(1.2, 1.2, 1.2)', 'Monster',"
        + " 'MONSTER', 'BOSS', 'true', '0', '1', '', 'BossAI', '5')");
    st.execute("INSERT INTO Npc" + npcColumns + " VALUES(3, '" + NPC_MISC + "', 'Stand', '(1, 1, 1)', 'Destructibleobject',"
        + " 'MISC', 'NORMAL', 'false', '0', '1', '', '', '')");
    st.execute("INSERT INTO npc_vital_default VALUES('" + NPC_FIXED + "', 0, 1000, 1.0, 0),"
        + " ('" + NPC_DYN + "', 0, 5000, 1.0, 0), ('" + NPC_MISC + "', 1, 100, 1.0, 0)");
    st.execute("INSERT INTO ClassInfo VALUES('27', 'WARRIOR', '', '')");
  }

  private static void seedQuestsAndRoles(Statement st) throws Exception {
    st.execute("INSERT INTO Quest VALUES(101, '" + Q_CREATE + "', 'GUIDE', '', '', '1', '(1, 70)', '', 'NORMAL', '', '"
        + STAGE + "', 'Quest/Quest.xml')");
    st.execute("INSERT INTO NpcCondition VALUES(301, 'Quest', '101', '0', 'ID', '"
        + NPC_DYN + "', '1', '" + STAGE + "', NULL)");
    st.execute("INSERT INTO Quest VALUES(102, '" + Q_SUMMON + "', 'GUIDE', '', '', '1', '(1, 70)', '', 'NORMAL', '', '"
        + STAGE + "', 'Quest/Quest.xml')");
    st.execute("INSERT INTO NpcCondition VALUES(302, 'Quest', '102', '0', NULL, NULL, NULL, '"
        + STAGE + "', '2')");

    String xmlCreate = "<Quest><Id value=\"" + Q_CREATE + "\"/><Category value=\"GUIDE\"/><Level value=\"1\"/>"
        + "<AcceptCondition><Level value=\"(1, 70)\"/></AcceptCondition>"
        + "<CompleteCondition><MinimumDifficulty value=\"NORMAL\"/>"
        + "<NpcConditions><item type=\"Apple::StaticDatabase::Quest::Condition::NpcCondition\">"
        + "<Type value=\"ID\"/><Key value=\"" + NPC_DYN + "\"/><Value value=\"1\"/>"
        + "<ApprovedStages type=\"array\"><item type=\"wstring\" value=\"" + STAGE + "\"/></ApprovedStages>"
        + "</item></NpcConditions></CompleteCondition>"
        + "<CreateNpcInfos><Item>"
        + "<SectorInfo><StageId value=\"" + STAGE + "\"/><SectorId value=\"" + SECTOR + "\"/>"
        + "<Difficulty value=\"NORMAL\"/></SectorInfo>"
        + "<CreateNpcs>"
        + "<Item><NpcId value=\"" + NPC_FIXED + "\"/><TeamId value=\"NPC\"/><Position value=\"(0, 0)\"/></Item>"
        + "<Item><NpcId value=\"" + NPC_DYN + "\"/><TeamId value=\"ENEMY\"/><LocationId value=\"LocA\"/>"
        + "<Position value=\"(120.5, 45.25)\"/><Direction value=\"(0, 0, 1)\"/><Scale value=\"(1.2, 1.2, 1.2)\"/></Item>"
        + "</CreateNpcs>"
        + "<CreateMiscs>"
        + "<Item><NpcId value=\"" + NPC_MISC + "\"/><TeamId value=\"MISC\"/><LocationId value=\"LocB\"/>"
        + "<Position value=\"(10.0, 20.0)\"/><Direction value=\"(0, 0, 1)\"/><Scale value=\"(1, 1, 1)\"/></Item>"
        + "</CreateMiscs>"
        + "</Item></CreateNpcInfos>"
        + "<AcceptReward/><CompleteReward/></Quest>";
    String xmlSummon = "<Quest><Id value=\"" + Q_SUMMON + "\"/><Category value=\"GUIDE\"/><Level value=\"1\"/>"
        + "<AcceptCondition><Level value=\"(1, 70)\"/></AcceptCondition>"
        + "<CompleteCondition><MinimumDifficulty value=\"NORMAL\"/>"
        + "<NpcConditions><item type=\"Apple::StaticDatabase::Quest::Condition::NpcCondition\">"
        + "<SummonNpcHuntingCount type=\"uint32\" value=\"2\"/>"
        + "<ApprovedStages type=\"array\"><item type=\"wstring\" value=\"" + STAGE + "\"/></ApprovedStages>"
        + "</item></NpcConditions></CompleteCondition><AcceptReward/><CompleteReward/></Quest>";

    st.execute("INSERT INTO quest_rule_definition(quest_id, category, level, definition_xml, source)"
        + " VALUES('" + Q_CREATE + "', 'GUIDE', 1, '" + xmlCreate + "', 'test'),"
        + " ('" + Q_SUMMON + "', 'GUIDE', 1, '" + xmlSummon + "', 'test')");
    st.execute("INSERT INTO account(id, login, password_hash) VALUES(1, 'test-acc', 'x')");
    st.execute("INSERT INTO game_character(id, account_id, slot_index, name, class_id, level, exp, gold)"
        + " VALUES(1, 1, 0, 'NoQuestRole', 27, 1, 0, 0), (2, 1, 1, 'QuestRole', 27, 1, 0, 0)");
    st.execute("INSERT INTO character_quest(character_id, quest_id, state)"
        + " VALUES(2, '" + Q_CREATE + "', 'AVAILABLE'), (2, '" + Q_SUMMON + "', 'AVAILABLE')");
  }

  private static void restoreProp(String key, String value) {
    if (value == null) {
      System.clearProperty(key);
    } else {
      System.setProperty(key, value);
    }
  }

  private static void cleanup(Path dir) throws Exception {
    try (var stream = Files.walk(dir)) {
      for (Path p : stream.sorted((a, b) -> b.compareTo(a)).toList()) {
        Files.deleteIfExists(p);
      }
    }
  }

  private static void check(boolean cond, String msg) {
    if (!cond) {
      throw new AssertionError(msg);
    }
  }
}
