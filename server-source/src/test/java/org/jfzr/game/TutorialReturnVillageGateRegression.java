/* 【模块职责】隔离临时 SQLite 库回归验证 TutorialProgressSync.evaluateReturnVillage() 回城门禁。
 * 【上游入口与下游输出】独立 main 入口构造最小 GameContext 与 Session，调用 TutorialProgressSync.evaluateReturnVillage()。
 * 【线程模型与不变量】仅操作临时目录与隔离数据库，恢复 jfzr.entryRoute 系统属性并在结束时清理临时文件。
 * 【安全修改指南（供人类与轻量 AI 阅读）】调整教程回城门禁或 legacy-non-tutorial 判定后运行本回归与 TutorialReportLimitRegression。
 */

package org.jfzr.game;

import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.Comparator;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.protocol.WaveSpawner;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class TutorialReturnVillageGateRegression {
  private static final String TUTORIAL_STAGE = "Ep01Stage01";
  private static final String NON_TUTORIAL_STAGE = "Ep01Stage02";
  private static final String VILLAGE_STAGE = "Ep01Village01";

  private TutorialReturnVillageGateRegression() {}

  public static void main(String[] args) throws Exception {
    Path tempRoot = Files.createTempDirectory("tutorial-return-gate-");
    Path dbPath = tempRoot.resolve("fixture.sqlite");
    Path resRoot = tempRoot.resolve("resources");
    try {
      prepareResources(resRoot);
      prepareCatalogSchema(dbPath);
      ServerConfig config = buildConfig(dbPath, resRoot);
      Database db = new Database(config.databasePath(), config.soloBalance());
      db.applySchema();
      prepareRuntimeTables(db);
      WaveSpawner.View view = WaveSpawner.prepareResourceRoot(config.effectiveResourceRoot());
      try (GameContext ctx = new GameContext(config, db, view)) {
        verifyNewCharacterBlockedWithoutEnterCount(ctx);
        verifyMissingProgressRowBlocked(ctx);
        verifyLegacyCharacterAllowedWithEnterCount(ctx);
        verifyClearedInDbAllowed(ctx);
        verifySettledInSessionAllowed(ctx);
        verifyVillageOverrideAllowed(ctx);
        verifyAlreadyDoneAndAlreadyInVillage(ctx);
      }
      System.out.println("TutorialReturnVillageGateRegression OK");
    } finally {
      deleteRecursive(tempRoot);
    }
  }

  private static void verifyNewCharacterBlockedWithoutEnterCount(GameContext ctx) throws Exception {
    long charId = 101L;
    seedProgress(ctx, charId, 0, 0, TUTORIAL_STAGE);
    CharacterDao.Character character = sampleCharacter(charId, 2);
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session session = buildSession(channel, charId, NON_TUTORIAL_STAGE, false);
      TutorialProgressSync.ReturnGate gate =
          TutorialProgressSync.evaluateReturnVillage(ctx, session, character);
      check(!gate.allowed(), "enterCount=0 新角色在非教程关不应放行回城");
      check(!gate.completeTutorial(), "被拦截回城不应置位 completeTutorial");
      check(
          "tutorial-incomplete".equals(gate.reason()),
          "期望 reason=tutorial-incomplete，实际=" + gate.reason());
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void verifyMissingProgressRowBlocked(GameContext ctx) {
    long charId = 102L;
    CharacterDao.Character character = sampleCharacter(charId, 2);
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session session = buildSession(channel, charId, NON_TUTORIAL_STAGE, false);
      TutorialProgressSync.ReturnGate gate =
          TutorialProgressSync.evaluateReturnVillage(ctx, session, character);
      check(!gate.allowed(), "无 character_progress 记录的新角色不应放行回城");
      check(!gate.completeTutorial(), "无记录拦截不应置位 completeTutorial");
      check(
          "tutorial-incomplete".equals(gate.reason()),
          "期望 reason=tutorial-incomplete，实际=" + gate.reason());
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void verifyLegacyCharacterAllowedWithEnterCount(GameContext ctx) throws Exception {
    long charId = 103L;
    seedProgress(ctx, charId, 1, 0, TUTORIAL_STAGE);
    CharacterDao.Character character = sampleCharacter(charId, 2);
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session session = buildSession(channel, charId, NON_TUTORIAL_STAGE, false);
      TutorialProgressSync.ReturnGate gate =
          TutorialProgressSync.evaluateReturnVillage(ctx, session, character);
      check(gate.allowed(), "存在历史进城记录的老角色在非教程关应放行回城");
      check(!gate.completeTutorial(), "legacy-non-tutorial 不应由门禁置位 completeTutorial");
      check(
          "legacy-non-tutorial".equals(gate.reason()),
          "期望 reason=legacy-non-tutorial，实际=" + gate.reason());
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void verifyClearedInDbAllowed(GameContext ctx) throws Exception {
    long charId = 104L;
    seedProgress(ctx, charId, 0, 0, TUTORIAL_STAGE);
    seedStageClear(ctx, charId, TUTORIAL_STAGE);
    CharacterDao.Character character = sampleCharacter(charId, 1);
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session session = buildSession(channel, charId, TUTORIAL_STAGE, false);
      TutorialProgressSync.ReturnGate gate =
          TutorialProgressSync.evaluateReturnVillage(ctx, session, character);
      check(gate.allowed(), "数据库已通关教程关的角色应放行回城");
      check(gate.completeTutorial(), "clearedInDb 应置位 completeTutorial");
      check(
          "tutorial-cleared".equals(gate.reason()),
          "期望 reason=tutorial-cleared，实际=" + gate.reason());
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void bindMinimalBossSector(Session session, String stageId, String sectorId)
      throws Exception {
    Path dir = Files.createTempDirectory("tutorial-gate-stage-");
    try {
      Path dbDir = dir.resolve("Common/Database");
      Files.createDirectories(dbDir.resolve("Stage"));
      Files.writeString(
          dbDir.resolve("Stage/" + stageId + ".xml"),
          "<allm><Stage><item type=\"Apple::Sdb::StageInfo\">"
              + "<Id value=\"" + stageId + "\"/><StageType value=\"Normal\"/>"
              + "<StartingSectorId value=\"" + sectorId + "\"/><StartingPosition value=\"(0,0)\"/>"
              + "<Level value=\"1\"/><Sectors><item type=\"Apple::Sdb::Sector\">"
              + "<Id value=\"" + sectorId + "\"/><SectorPath value=\"/Test/SBoss\"/>"
              + "<SectorCenterPosition value=\"(0,0,0)\"/><IsBossSector value=\"true\"/>"
              + "</item></Sectors></item></Stage></allm>");
      Files.writeString(
          dbDir.resolve("StageList.xml"),
          "<allm><StageList><item type=\"resource\" value=\"/Database/Stage/"
              + stageId + ".xml\"/></StageList></allm>");
      var catalog = org.jfzr.world.stage.UniversalStageCatalog.load(dir);
      session.stageRoom().waves().bind(session, catalog, System.nanoTime());
    } finally {
      deleteRecursive(dir);
    }
  }

  private static void verifySettledInSessionAllowed(GameContext ctx) throws Exception {
    long charId = 105L;
    seedProgress(ctx, charId, 0, 0, TUTORIAL_STAGE);
    CharacterDao.Character character = sampleCharacter(charId, 1);
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session session = buildSession(channel, charId, TUTORIAL_STAGE, false);
      session.playerSerial(1050);
      session.dungeonRunId("run-tutorial-settled-105");
      session.stageRoom().combat().setCurrentSector(session, "Sector_Boss");
      session.combatBossSector(true);
      bindMinimalBossSector(session, TUTORIAL_STAGE, "Sector_Boss");
      session.stageRoom().combat().setBossSerial(9001);
      session.stageRoom().combat().onMonsterDeath(session, 9001);
      check(
          session.stageRoom().combat().settlementDone(),
          "测试前置：领主死亡后应标记本次会话已完成结算");
      TutorialProgressSync.ReturnGate gate =
          TutorialProgressSync.evaluateReturnVillage(ctx, session, character);
      check(gate.allowed(), "会话内已结算教程关的角色应放行回城");
      check(gate.completeTutorial(), "settledInSession 应置位 completeTutorial");
      check(
          "tutorial-cleared".equals(gate.reason()),
          "期望 reason=tutorial-cleared，实际=" + gate.reason());
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void verifyVillageOverrideAllowed(GameContext ctx) throws Exception {
    long charId = 106L;
    seedProgress(ctx, charId, 0, 0, TUTORIAL_STAGE);
    CharacterDao.Character character = sampleCharacter(charId, 2);
    String previous = System.getProperty("jfzr.entryRoute");
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      System.setProperty("jfzr.entryRoute", "village");
      Session session = buildSession(channel, charId, NON_TUTORIAL_STAGE, false);
      TutorialProgressSync.ReturnGate gate =
          TutorialProgressSync.evaluateReturnVillage(ctx, session, character);
      check(gate.allowed(), "jfzr.entryRoute=village 应放行回城");
      check(gate.completeTutorial(), "village-override 应置位 completeTutorial");
      check(
          "village-override".equals(gate.reason()),
          "期望 reason=village-override，实际=" + gate.reason());
    } finally {
      restoreProperty("jfzr.entryRoute", previous);
      channel.finishAndReleaseAll();
    }
  }

  private static void verifyAlreadyDoneAndAlreadyInVillage(GameContext ctx) throws Exception {
    long doneCharId = 107L;
    seedProgress(ctx, doneCharId, 0, 1, TUTORIAL_STAGE);
    long villageCharId = 108L;
    seedProgress(ctx, villageCharId, 0, 0, TUTORIAL_STAGE);
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session doneSession = buildSession(channel, doneCharId, NON_TUTORIAL_STAGE, false);
      TutorialProgressSync.ReturnGate doneGate =
          TutorialProgressSync.evaluateReturnVillage(
              ctx, doneSession, sampleCharacter(doneCharId, 2));
      check(
          doneGate.allowed() && "already-done".equals(doneGate.reason()),
          "tutorial_done=1 应返回 already-done");

      Session villageSession = buildSession(channel, villageCharId, VILLAGE_STAGE, true);
      TutorialProgressSync.ReturnGate villageGate =
          TutorialProgressSync.evaluateReturnVillage(
              ctx, villageSession, sampleCharacter(villageCharId, 1));
      check(
          !villageGate.allowed() && "already-in-village".equals(villageGate.reason()),
          "已在主城会话应拒绝回城并返回 already-in-village");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static Session buildSession(
      EmbeddedChannel channel, long charId, String currentStage, boolean inVillage) {
    Session session = new Session("reg-" + charId, channel, Stage.GAME);
    session.characterId((int) charId);
    session.currentStage(currentStage);
    session.villageEntry(inVillage);
    return session;
  }

  private static CharacterDao.Character sampleCharacter(long charId, int level) {
    return new CharacterDao.Character(
        charId, 1L, 0, "Hero" + charId, 1, level, 0L, 0L, 0L, new int[7], new int[7]);
  }

  private static void seedProgress(
      GameContext ctx, long charId, int enterCount, int tutorialDone, String tutorialStage)
      throws Exception {
    long accountId = ctx.accounts().findOrCreate("tutorial_gate_test_acc", "").id();
    try (Connection conn = ctx.database().open()) {
      try (PreparedStatement insertChar =
          conn.prepareStatement(
              "INSERT OR IGNORE INTO game_character(id, account_id, slot_index, name, class_id, level)"
                  + " VALUES(?,?,?,?,?,?)")) {
        insertChar.setLong(1, charId);
        insertChar.setLong(2, accountId);
        insertChar.setInt(3, (int) (charId % 10));
        insertChar.setString(4, "Hero" + charId);
        insertChar.setInt(5, 1);
        insertChar.setInt(6, 2);
        insertChar.executeUpdate();
      }
      try (PreparedStatement ps =
          conn.prepareStatement(
              "INSERT INTO character_progress"
                  + "(character_id, enter_count, tutorial_done, tutorial_stage, current_village)"
                  + " VALUES(?,?,?,?,?)")) {
        ps.setLong(1, charId);
        ps.setInt(2, enterCount);
        ps.setInt(3, tutorialDone);
        ps.setString(4, tutorialStage);
        ps.setString(5, VILLAGE_STAGE);
        ps.executeUpdate();
      }
    }
  }

  private static void seedStageClear(GameContext ctx, long charId, String stageId)
      throws Exception {
    try (Connection conn = ctx.database().open();
        PreparedStatement ps =
            conn.prepareStatement(
                "INSERT INTO character_stage_clear"
                    + "(character_id, run_id, stage_id, difficulty, next_difficulty)"
                    + " VALUES(?,?,?,?,?)")) {
      ps.setLong(1, charId);
      ps.setString(2, "run-" + charId);
      ps.setString(3, stageId);
      ps.setString(4, "NORMAL");
      ps.setString(5, "HARD");
      ps.executeUpdate();
    }
  }

  private static ServerConfig buildConfig(Path dbPath, Path resRoot) {
    return new ServerConfig(
        "127.0.0.1", 39038, 39036, 39035,
        dbPath.toString(), resRoot.toString(),
        ServerConfig.FrameMode.DUMP, 4096,
        "TestWorld", "OK", "127.0.0.1", "WARN",
        false, 0, false, false, "", false, 1, 1, 1, 30, false, "",
        new SoloBalance(true, 0, 0, 0, 1, 1, 0));
  }

  private static void prepareResources(Path resRoot) throws Exception {
    Path dbDir = Files.createDirectories(resRoot.resolve("Common/Database"));
    Path stageDir = Files.createDirectories(dbDir.resolve("Stage"));
    Path formulaDir = Files.createDirectories(resRoot.resolve("Common/Script/Formula"));
    Files.writeString(formulaDir.resolve("NpcStatus.lua"), "NpcStatus[\"MaxHp\"][1].Basis = 100;\n");
    Files.writeString(formulaDir.resolve("RequiredValueTable.lua"), "RequiredArmorList[1] = 100;\n");
    Files.writeString(
        formulaDir.resolve("ScoreFomula.lua"),
        "function CalculateScore(a, b) return a + b; end\n");
    Files.writeString(
        stageDir.resolve("StageDifficultySettings.xml"),
        "<allm><StageDifficultySettings><item><Id value=\"NORMAL\"/>"
            + "<StatusIncreaseRate><item><key value=\"MaxHp\"/><value value=\"1.0\"/></item></StatusIncreaseRate>"
            + "</item></StageDifficultySettings></allm>");
    Files.writeString(dbDir.resolve("FontConfig_zh-Hans.txt"), "TEST_KEY\t测试\n");
    Files.writeString(
        dbDir.resolve("GeneralInfo.xml"),
        "<allm><GeneralInfo><DefaultLicenses/></GeneralInfo></allm>");
    Files.writeString(
        dbDir.resolve("NpcGaugeUnitValueByLevelInfo.xml"),
        "<allm><Levels><item><key value=\"10\"/><value value=\"100\"/></item></Levels></allm>");
    Files.writeString(
        dbDir.resolve("ArmorGaugeInfo.xml"),
        "<allm><Armor><item><Id value=\"SUPER_ARMOR\"/></item></Armor></allm>");
    Files.writeString(
        dbDir.resolve("ToughnessGaugeInfo.xml"),
        "<allm><ToughnessGaugeInfo><item><Id value=\"DEFAULT\"/>"
            + "<ArmorIcons><item><MaxToughnessGaugeValue value=\"100\"/></item></ArmorIcons>"
            + "</item></ToughnessGaugeInfo></allm>");
    Path buffDir = Files.createDirectories(dbDir.resolve("Buff"));
    Files.writeString(buffDir.resolve("StageBuff.xml"), "<allm><Buffs/></allm>");
    Files.writeString(dbDir.resolve("StatusDeltaInfo.xml"), "<allm><StatusDeltaInfos/></allm>");
  }

  private static void prepareCatalogSchema(Path dbPath) throws Exception {
    try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + dbPath);
        Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE ClassInfo(row_id INTEGER PRIMARY KEY, ClassType INTEGER, Id TEXT)");
      st.execute(
          "CREATE TABLE StageInfo(row_id INTEGER PRIMARY KEY, Id TEXT, StageType TEXT,"
              + " MinimumLevelToGetLicense TEXT, OpenAllDifficultiesByLevelUp TEXT,"
              + " Level TEXT, IsStageLevelByPlayer TEXT, EnterLevelRange TEXT,"
              + " MaxDailyPlayCount TEXT, RandomSector_Enable TEXT, src_file TEXT)");
      st.execute(
          "CREATE TABLE Sector(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT,"
              + " _ordinal TEXT, Id TEXT, StartingPosition TEXT, SectorPath TEXT,"
              + " IsBossSector TEXT DEFAULT 'false')");
      st.execute(
          "CREATE TABLE PopInfo(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT,"
              + " _parent_type TEXT, _ordinal TEXT, NpcId TEXT, Position TEXT, Direction TEXT,"
              + " DefaultActionId TEXT, LocationId TEXT, TeamId TEXT)");
      st.execute(
          "CREATE TABLE WarpGateLinkInfo(row_id INTEGER PRIMARY KEY, _parent_table TEXT,"
              + " _parent_row_id TEXT, Id TEXT)");
      st.execute(
          "CREATE TABLE WarpGate(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT,"
              + " StageId TEXT, SectorId TEXT, WarpGateId TEXT)");
      st.execute(
          "CREATE TABLE Quest(row_id INTEGER PRIMARY KEY, Id TEXT, Category TEXT,"
              + " AcceptNpc TEXT, CompleteNpc TEXT, StageIds TEXT, src_file TEXT)");
      st.execute("CREATE TABLE NpcInfo(row_id INTEGER PRIMARY KEY, Id TEXT, Type TEXT)");
      st.execute("CREATE TABLE locale_text(key TEXT PRIMARY KEY, zh TEXT)");
    }
  }

  private static void prepareRuntimeTables(Database db) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute("ALTER TABLE character_progress ADD COLUMN tutorial_end_at TEXT");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_stage_clear("
              + "character_id INTEGER NOT NULL, run_id TEXT NOT NULL, stage_id TEXT NOT NULL,"
              + " difficulty TEXT NOT NULL, next_difficulty TEXT,"
              + " cleared_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP,"
              + " PRIMARY KEY(character_id, run_id))");
    }
  }

  private static void restoreProperty(String key, String previous) {
    if (previous == null) {
      System.clearProperty(key);
    } else {
      System.setProperty(key, previous);
    }
  }

  private static void deleteRecursive(Path root) throws Exception {
    if (!Files.exists(root)) {
      return;
    }
    try (var walk = Files.walk(root)) {
      for (Path path : walk.sorted(Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(path);
      }
    }
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }
}
