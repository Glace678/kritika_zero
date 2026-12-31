// 【模块职责】加固回归测试：验证 QuestCinematicDispatcher.moviePathForSectorClear 不跨扇区泄漏任务级全局影片路径。
// 【上游入口与下游输出】构造独立临时 SQLite 夹具，驱动 QuestCinematicDispatcher.moviePathForSectorClear 核对正反用例。
// 【线程模型与不变量】单 JVM 临时目录隔离并在 finally 清理；绝不修改生产数据库或遗留全局共享状态。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整 activeSectorClearMovie 或 sectorItemMoviePath 后复跑本测试。

package org.jfzr.hardening;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.List;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.data.dao.AccountDao;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.world.quest.QuestCinematicDispatcher;
import org.jfzr.world.quest.QuestCinematicRecording;
import org.jfzr.world.quest.QuestCinematics.Line;
import org.jfzr.world.quest.QuestCinematics.Variant;

public final class L144QuestCinematicDispatcherHardeningTest {
  private static final String STAGE_A = "Stage_A";
  private static final String STAGE_UNRELATED = "Stage_UNRELATED";
  private static final String SEC_1 = "Sec_1";
  private static final String SEC_2 = "Sec_2";
  private static final String SEC_99 = "Sec_99";
  private static final int DIFF_NORMAL = 1;
  private static final int DIFF_HARD = 2;

  private static final String GLOBAL_DIALOG_MOVIE = "Movies/MainStoryIntro.bik";
  private static final String GLOBAL_ROOT_MOVIE = "Movies/RootFallback.bik";
  private static final String SECTOR_ITEM_MOVIE = "Movies/StageA_Sec1_Clear.bik";
  private static final String SECTOR_ONLY_MOVIE = "Movies/StageA_Sec1_Direct.bik";
  private static final String SCRIPT_MATCHED = "CD_L144_StageA_Clear";
  private static final String SCRIPT_INVALID = "CD_L144_Invalid_Script";

  private L144QuestCinematicDispatcherHardeningTest() {}

  public static void main(String[] args) throws Exception {
    Path scratch = Files.createTempDirectory("l144-quest-movie-hardening-");
    Path dbPath = scratch.resolve("hardening.db");
    try (var db = new Database(dbPath.toString())) {
      initSchema(db);
      verifyBoundSectorNoGlobalLeak(db);
      verifyScriptlessSectorItemMovie(db);
      verifyInvalidScriptFallbackIsolation(db);
      System.out.println("PASS L144QuestCinematicDispatcherHardeningTest");
    } finally {
      deleteTree(scratch);
    }
  }

  private static void verifyBoundSectorNoGlobalLeak(Database db) throws Exception {
    long charId = createRole(db, 0, "L144BoundHero");
    String questId = "L144_Q_BOUND_GLOBAL";
    String xml =
        questXml(questId, GLOBAL_ROOT_MOVIE, GLOBAL_DIALOG_MOVIE, SCRIPT_MATCHED, SECTOR_ITEM_MOVIE);
    seedActiveQuest(db, charId, questId, "ACCEPTED", xml);

    Map<String, List<Line>> scripts = Map.of(SCRIPT_MATCHED, List.of(sampleLine("F_WARRIOR")));
    var dispatcher =
        new QuestCinematicDispatcher(db, QuestCinematicRecording.INSTANCE, scripts, scripts);

    need(
        "".equals(dispatcher.moviePathForSectorClear(charId, STAGE_UNRELATED, SEC_99, DIFF_HARD)),
        "无关地图/扇区/难度不得泄漏任务级全局影片路径");
    need(
        "".equals(dispatcher.moviePathForSectorClear(charId, STAGE_A, SEC_2, DIFF_NORMAL)),
        "同图错扇区不得泄漏任务级全局影片路径");
    need(
        "".equals(dispatcher.moviePathForSectorClear(charId, STAGE_A, SEC_1, DIFF_HARD)),
        "同图同扇区错难度不得泄漏任务级全局影片路径");
    need(
        SECTOR_ITEM_MOVIE.equals(
            dispatcher.moviePathForSectorClear(charId, STAGE_A, SEC_1, DIFF_NORMAL)),
        "匹配扇区应准确返回条目级影片路径");
  }

  private static void verifyScriptlessSectorItemMovie(Database db) throws Exception {
    long charId = createRole(db, 1, "L144DirectMovieHero");
    String questId = "L144_Q_SCRIPTLESS_SECTOR";
    String xml = questXml(questId, GLOBAL_ROOT_MOVIE, GLOBAL_DIALOG_MOVIE, "", SECTOR_ONLY_MOVIE);
    seedActiveQuest(db, charId, questId, "COMPLETABLE", xml);

    var dispatcher = new QuestCinematicDispatcher(db);
    need(
        SECTOR_ONLY_MOVIE.equals(
            dispatcher.moviePathForSectorClear(charId, STAGE_A, SEC_1, DIFF_NORMAL)),
        "无 ScriptId 但匹配扇区直接配置 QuestMoviePath 时应返回条目影片路径");
    need(
        "".equals(dispatcher.moviePathForSectorClear(charId, STAGE_UNRELATED, SEC_99, DIFF_HARD)),
        "无 ScriptId 任务在无关扇区不得泄漏全局影片路径");
    need(
        "".equals(dispatcher.moviePathForSectorClear(charId, STAGE_A, SEC_2, DIFF_NORMAL)),
        "无 ScriptId 任务在错扇区不得泄漏全局影片路径");
    need(
        "".equals(dispatcher.moviePathForSectorClear(charId, STAGE_A, SEC_1, DIFF_HARD)),
        "无 ScriptId 任务在错难度不得泄漏全局影片路径");
  }

  private static void verifyInvalidScriptFallbackIsolation(Database db) throws Exception {
    long charWithItemMovie = createRole(db, 2, "L144InvalidWithItem");
    seedActiveQuest(
        db,
        charWithItemMovie,
        "L144_Q_INVALID_SCRIPT_WITH_ITEM",
        "ACCEPTED",
        questXml(
            "L144_Q_INVALID_SCRIPT_WITH_ITEM",
            "",
            GLOBAL_DIALOG_MOVIE,
            SCRIPT_INVALID,
            SECTOR_ITEM_MOVIE));

    long charWithoutItemMovie = createRole(db, 3, "L144InvalidNoItem");
    seedActiveQuest(
        db,
        charWithoutItemMovie,
        "L144_Q_INVALID_SCRIPT_NO_ITEM",
        "ACCEPTED",
        questXml(
            "L144_Q_INVALID_SCRIPT_NO_ITEM",
            GLOBAL_ROOT_MOVIE,
            GLOBAL_DIALOG_MOVIE,
            SCRIPT_INVALID,
            ""));

    // 仅 XML 存在、二进制缺失 -> 双源脚本校验失败（isValidScript 返回 false）
    Map<String, List<Line>> xmlOnly = Map.of(SCRIPT_INVALID, List.of(sampleLine("F_WARRIOR")));
    var dispatcher =
        new QuestCinematicDispatcher(db, QuestCinematicRecording.INSTANCE, xmlOnly, Map.of());

    need(
        SECTOR_ITEM_MOVIE.equals(
            dispatcher.moviePathForSectorClear(charWithItemMovie, STAGE_A, SEC_1, DIFF_NORMAL)),
        "双源脚本校验失败但匹配扇区条目自带影片路径时，回退应返回条目影片路径");
    need(
        "".equals(
            dispatcher.moviePathForSectorClear(
                charWithItemMovie, STAGE_UNRELATED, SEC_99, DIFF_HARD)),
        "双源脚本校验失败时无关扇区不得泄漏全局影片路径");
    need(
        "".equals(
            dispatcher.moviePathForSectorClear(
                charWithoutItemMovie, STAGE_A, SEC_1, DIFF_NORMAL)),
        "双源脚本校验失败且扇区条目无独立影片路径时，绝不得泄漏任务级全局影片路径");
  }

  private static String questXml(
      String questId,
      String rootMovie,
      String dialogMovie,
      String dialogId,
      String sectorMovie) {
    var xml = new StringBuilder();
    xml.append("<Quest><Id value=\"").append(questId).append("\"/>");
    xml.append("<Category value=\"MAIN\"/><Level value=\"10\"/>");
    if (!rootMovie.isEmpty()) {
      xml.append("<QuestMoviePath value=\"").append(rootMovie).append("\"/>");
    }
    xml.append("<CinematicDialogInfo>");
    if (!dialogMovie.isEmpty()) {
      xml.append("<QuestMoviePath value=\"").append(dialogMovie).append("\"/>");
    }
    xml.append("<OnClearSector><Item><SectorInfo>");
    xml.append("<StageId value=\"").append(STAGE_A).append("\"/>");
    xml.append("<SectorId value=\"").append(SEC_1).append("\"/>");
    xml.append("<Difficulty value=\"NORMAL\"/></SectorInfo>");
    if (!dialogId.isEmpty()) {
      xml.append("<DialogId value=\"").append(dialogId).append("\"/>");
    }
    if (!sectorMovie.isEmpty()) {
      xml.append("<QuestMoviePath value=\"").append(sectorMovie).append("\"/>");
    }
    xml.append("</Item></OnClearSector></CinematicDialogInfo></Quest>");
    return xml.toString();
  }

  private static void initSchema(Database db) throws Exception {
    db.applySchema();
    try (Connection conn = db.open(); Statement sql = conn.createStatement()) {
      sql.execute(
          "CREATE TABLE IF NOT EXISTS stage_difficulty_enum("
              + "name TEXT PRIMARY KEY, wire_value INTEGER NOT NULL UNIQUE, source TEXT NOT NULL)");
      sql.execute(
          "CREATE TABLE IF NOT EXISTS quest_rule_definition("
              + "quest_id TEXT PRIMARY KEY, category TEXT NOT NULL, level INTEGER NOT NULL,"
              + " definition_xml TEXT NOT NULL, source TEXT NOT NULL)");
      sql.execute(
          "CREATE TABLE IF NOT EXISTS character_quest_counter("
              + "character_id INTEGER NOT NULL, quest_id TEXT NOT NULL, kind TEXT NOT NULL,"
              + " target TEXT NOT NULL, required_count INTEGER NOT NULL,"
              + " remaining_count INTEGER NOT NULL,"
              + " PRIMARY KEY(character_id, quest_id, kind, target))");
      sql.execute(
          "CREATE TABLE IF NOT EXISTS Quest(row_id INTEGER PRIMARY KEY, Id TEXT, AcceptNpc TEXT,"
              + " CompleteNpc TEXT, StageIds TEXT, Category TEXT,"
              + " CompleteCondition_MinimumDifficulty TEXT, AcceptCondition_Classes TEXT,"
              + " AcceptCondition_PrecedingQuests TEXT, src_file TEXT)");
      sql.execute(
          "CREATE TABLE IF NOT EXISTS ClassInfo(row_id INTEGER PRIMARY KEY, Id TEXT,"
              + " ClassType INTEGER, EquipCategories TEXT, FirstStageId TEXT, DefaultQuest TEXT)");
      sql.execute("INSERT INTO ClassInfo VALUES(1, 'F_WARRIOR', 27, '', 'Ep01Village01', '')");
      sql.execute("ALTER TABLE character_quest ADD COLUMN quest_type TEXT");
      sql.execute("ALTER TABLE character_quest_history ADD COLUMN quest_type TEXT");
      sql.execute("INSERT OR REPLACE INTO stage_difficulty_enum VALUES('NORMAL', 1, 'test')");
      sql.execute("INSERT OR REPLACE INTO stage_difficulty_enum VALUES('HARD', 2, 'test')");
    }
  }

  private static long createRole(Database db, int slot, String name) {
    var account = new AccountDao(db).findOrCreate("l144-hardening-owner", "");
    return new CharacterDao(db).create(account.id(), slot, name, 27).id();
  }

  private static void seedActiveQuest(
      Database db, long charId, String questId, String state, String xml) throws Exception {
    try (Connection conn = db.open();
        var rulePs =
            conn.prepareStatement(
                "INSERT OR REPLACE INTO quest_rule_definition VALUES(?, 'MAIN', 10, ?, 'test')");
        var questPs =
            conn.prepareStatement(
                "INSERT OR REPLACE INTO character_quest("
                    + "character_id, quest_id, state, state_num, progress, source, quest_type)"
                    + " VALUES(?, ?, ?, 1, '', 'test', 'MAIN')")) {
      rulePs.setString(1, questId);
      rulePs.setString(2, xml);
      rulePs.executeUpdate();

      questPs.setLong(1, charId);
      questPs.setString(2, questId);
      questPs.setString(3, state);
      questPs.executeUpdate();
    }
  }

  private static Line sampleLine(String classId) {
    return new Line(
        "NPC",
        0,
        "LINE_OK",
        List.of(new Variant(classId, "LINE_OK", "NPC", "", "", "NORMAL", "DEFAULT")),
        "",
        "",
        2.0f,
        List.of(),
        "NORMAL",
        "DEFAULT");
  }

  private static void deleteTree(Path root) throws Exception {
    if (!Files.exists(root)) {
      return;
    }
    try (var walk = Files.walk(root)) {
      for (Path path : walk.sorted((a, b) -> b.compareTo(a)).toList()) {
        Files.deleteIfExists(path);
      }
    }
  }

  private static void need(boolean ok, String message) {
    if (!ok) {
      throw new AssertionError(message);
    }
  }
}
