// 【模块职责】验证 L018 双源强校验、差异审计、三级职业变体回退与清扇区影片缓存复用。
// 【上游入口与下游输出】独立构建临时 XML/SDB 与 SQLite 夹具，断言 L018CinematicVariantDispatcher 行为。
// 【线程模型与不变量】单 JVM 临时目录运行并自动清理；不触碰共享存量代码或线上数据库。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更 L018 逻辑后复跑本测试并保留全部 5 类核心场景断言。

package org.jfzr.expansion;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.jfzr.data.Database;
import org.jfzr.data.dao.QuestRulesDao;
import org.jfzr.expansion.l018.L018CinematicVariantDispatcher;
import org.jfzr.expansion.l018.L018ResolvedCue;
import org.jfzr.expansion.l018.L018ResolvedCue.ResolvedLine;
import org.jfzr.world.quest.QuestCinematics.Difference;
import org.jfzr.world.quest.QuestCinematics.Line;
import org.jfzr.world.quest.QuestCinematics.Variant;
import org.jfzr.world.quest.QuestSceneIndex.Event;
import org.jfzr.world.quest.QuestSceneIndex.When;

public final class L018VariantDispatcherTest {
  private static final String QUEST_ID = "Ep04Stage02_L018_CUSTOM";
  private static final String STAGE_ID = "Ep04Stage02";
  private static final String SECTOR_CLEAR = "Sector02";
  private static final String MOVIE_PATH = "Movie/L018_Clear.bik";

  private L018VariantDispatcherTest() {}

  public static void main(String[] args) throws Exception {
    Path scratch = Files.createTempDirectory("l018-variant-dispatcher-test-");
    try {
      testDualSourceMatchedAndFileLoad(scratch);
      testDualSourceMissingSingleAndDivergentRejected();
      testAdvancedClassExactVariantMatch();
      testBaseClassFallback(scratch);
      testDefaultLineFallback();
      testVariantSentinelPreservesBaselineBubbleAndAnimation();
      testCaseInsensitiveClassAndVariantMatch(scratch);
      testVariantlessScriptSetsFallbackUsedFalse();
      testMoviePathForSectorClearReusesVerifiedCache(scratch);
      testMoviePathForSectorClearGuardsAndPureMovieFallback(scratch);
      System.out.println("PASS L018VariantDispatcherTest");
    } finally {
      L018CinematicVariantDispatcher.resetShared();
      deleteTree(scratch);
    }
  }

  private static void testDualSourceMatchedAndFileLoad(Path scratch) throws Exception {
    Path xmlRoot = scratch.resolve("xml");
    Path sdbDir = scratch.resolve("sdb");
    Files.createDirectories(xmlRoot);
    Files.createDirectories(sdbDir);

    Line matchedLine = richLine();
    Line onlyXmlLine = simpleLine("NPC_XML", "TEXT_ONLY_XML");
    Line onlySdbLine = simpleLine("NPC_SDB", "TEXT_ONLY_SDB");
    Line divXmlLine = simpleLine("NPC_DIV", "TEXT_XML_V1");
    Line divSdbLine = simpleLine("NPC_DIV", "TEXT_SDB_V2");

    writeCinematicXml(
        xmlRoot.resolve("CinematicDialogInfo.xml"),
        Map.of(
            "CD_L018_Matched", List.of(matchedLine),
            "CD_L018_OnlyXml", List.of(onlyXmlLine),
            "CD_L018_Divergent", List.of(divXmlLine)));

    writeCinematicSdb(
        sdbDir.resolve("CinematicDialogInfo.db"),
        Map.of(
            "CD_L018_Matched", List.of(matchedLine),
            "CD_L018_OnlySdb", List.of(onlySdbLine),
            "CD_L018_Divergent", List.of(divSdbLine)));

    L018CinematicVariantDispatcher dispatcher =
        L018CinematicVariantDispatcher.load(xmlRoot, sdbDir);
    Difference diff = dispatcher.audit();
    need(Set.of("CD_L018_OnlyXml").equals(diff.onlyXml()), "onlyXml audit mismatch");
    need(Set.of("CD_L018_OnlySdb").equals(diff.onlySdb()), "onlySdb audit mismatch");
    need(Set.of("CD_L018_Divergent").equals(diff.divergent()), "divergent audit mismatch");
    need(diff.changedLines() == 1, "expected 1 changed line in audit");
    need(dispatcher.verifiedScriptCount() == 1, "only 1 matched script should be cached");
    need(dispatcher.isValidScript("CD_L018_Matched"), "matched script must be valid");
    need(!dispatcher.isValidScript("CD_L018_OnlyXml"), "xml-only script must be rejected");
    need(!dispatcher.isValidScript("CD_L018_OnlySdb"), "sdb-only script must be rejected");
    need(!dispatcher.isValidScript("CD_L018_Divergent"), "divergent script must be rejected");

    QuestRulesDao.Rule rule = acceptRule(QUEST_ID, "CD_L018_Matched");
    Event event = new Event(QUEST_ID, When.ACCEPTED, "", "", "", "");
    Optional<L018ResolvedCue> cue = dispatcher.resolve(rule, event, "F_WARRIOR_01", "F_WARRIOR");
    need(cue.isPresent(), "matched dual-source script must resolve");
    need("CD_L018_Matched".equals(cue.get().scriptId()), "scriptId mismatch");
    need(cue.get().lines().size() == 1, "resolved lines count mismatch");
  }

  private static void testDualSourceMissingSingleAndDivergentRejected() throws Exception {
    Line ok = simpleLine("NPC", "TEXT_OK");
    Line diff = simpleLine("NPC", "TEXT_DIFF");

    // Null dual-source must fail fast, never short-circuit to true.
    assertThrowsNull(() -> new L018CinematicVariantDispatcher(null, null, Map.of()));
    assertThrowsNull(() -> new L018CinematicVariantDispatcher(null, Map.of(), null));

    Map<String, List<Line>> xml = new LinkedHashMap<>();
    Map<String, List<Line>> binary = new LinkedHashMap<>();
    xml.put("CD_SINGLE_XML", List.of(ok));
    binary.put("CD_SINGLE_SDB", List.of(ok));
    xml.put("CD_DIVERGENT", List.of(ok));
    binary.put("CD_DIVERGENT", List.of(diff));

    var dispatcher = new L018CinematicVariantDispatcher(null, xml, binary);
    Event event = new Event(QUEST_ID, When.ACCEPTED, "", "", "", "");

    need(
        dispatcher.resolve(acceptRule(QUEST_ID, "CD_MISSING"), event, "F_WARRIOR", "").isEmpty(),
        "missing script must be rejected");
    need(
        dispatcher.resolve(acceptRule(QUEST_ID, "CD_SINGLE_XML"), event, "F_WARRIOR", "").isEmpty(),
        "xml-only script must be rejected");
    need(
        dispatcher.resolve(acceptRule(QUEST_ID, "CD_SINGLE_SDB"), event, "F_WARRIOR", "").isEmpty(),
        "sdb-only script must be rejected");
    need(
        dispatcher.resolve(acceptRule(QUEST_ID, "CD_DIVERGENT"), event, "F_WARRIOR", "").isEmpty(),
        "divergent script must be rejected");
  }

  private static void testAdvancedClassExactVariantMatch() throws Exception {
    Map<String, List<Line>> scripts = Map.of("CD_L018_ADV", List.of(richLine()));
    var dispatcher = new L018CinematicVariantDispatcher(null, scripts, scripts);
    QuestRulesDao.Rule rule = acceptRule(QUEST_ID, "CD_L018_ADV");
    Event event = new Event(QUEST_ID, When.ACCEPTED, "", "", "", "");

    Optional<L018ResolvedCue> opt = dispatcher.resolve(rule, event, "F_WARRIOR_01", "F_WARRIOR");
    need(opt.isPresent(), "advanced class cue expected");
    L018ResolvedCue cue = opt.get();
    need("F_WARRIOR_01".equals(cue.matchedClassCode()), "expected exact advanced classCode");
    need(!cue.fallbackUsed(), "exact match must set fallbackUsed=false");
    ResolvedLine line = cue.lines().getFirst();
    need("TELLER_ADV".equals(line.teller()), "advanced teller mismatch");
    need("TEXT_ADV".equals(line.text()), "advanced text mismatch");
    need("Portrait/Adv.dds".equals(line.portrait()), "advanced portrait mismatch");
    need("Sound/Adv.ogg".equals(line.sound()), "advanced sound mismatch");
    need("SHOUT".equals(line.bubble()), "advanced bubble mismatch");
    need("SHAKE".equals(line.animation()), "advanced animation mismatch");
  }

  private static void testBaseClassFallback(Path scratch) throws Exception {
    Map<String, List<Line>> scripts = Map.of("CD_L018_BASE", List.of(richLine()));
    QuestRulesDao.Rule rule = acceptRule(QUEST_ID, "CD_L018_BASE");
    Event event = new Event(QUEST_ID, When.ACCEPTED, "", "", "", "");

    // 1. Explicit baseClassCode fallback
    var dispatcher = new L018CinematicVariantDispatcher(null, scripts, scripts);
    Optional<L018ResolvedCue> opt = dispatcher.resolve(rule, event, "F_WARRIOR_02", "F_WARRIOR");
    need(opt.isPresent(), "base fallback cue expected");
    verifyBaseFallbackCue(opt.get());

    // 2. Automatic baseClassCode lookup from ClassInfo.ActionListId
    Path dbPath = scratch.resolve("classinfo.db");
    try (var db = new Database(dbPath.toString())) {
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute(
            "CREATE TABLE ClassInfo(row_id INTEGER PRIMARY KEY, Id TEXT, ClassType INTEGER,"
                + " ActionListId TEXT)");
        st.execute("INSERT INTO ClassInfo VALUES(1, 'F_WARRIOR', 27, 'F_WARRIOR')");
        st.execute("INSERT INTO ClassInfo VALUES(2, 'F_WARRIOR_02', 29, 'F_WARRIOR')");
      }
      var dbDispatcher = new L018CinematicVariantDispatcher(db, scripts, scripts);
      Optional<L018ResolvedCue> autoOpt = dbDispatcher.resolve(rule, event, "F_WARRIOR_02");
      need(autoOpt.isPresent(), "auto DB base fallback cue expected");
      verifyBaseFallbackCue(autoOpt.get());
    }
  }

  private static void verifyBaseFallbackCue(L018ResolvedCue cue) {
    need("F_WARRIOR".equals(cue.matchedClassCode()), "expected base classCode match");
    need(cue.fallbackUsed(), "base class fallback must set fallbackUsed=true");
    ResolvedLine line = cue.lines().getFirst();
    need("TELLER_DEFAULT".equals(line.teller()), "blank variant teller should inherit line teller");
    need("TEXT_BASE".equals(line.text()), "base text mismatch");
    need("Portrait/Base.dds".equals(line.portrait()), "base portrait mismatch");
    need("Sound/Base.ogg".equals(line.sound()), "base sound mismatch");
    need("THINK".equals(line.bubble()), "NORMAL sentinel must preserve baseline THINK bubble");
    need("FADE".equals(line.animation()), "DEFAULT sentinel must preserve baseline FADE animation");
  }

  private static void testDefaultLineFallback() throws Exception {
    Map<String, List<Line>> scripts = Map.of("CD_L018_DEF", List.of(richLine()));
    var dispatcher = new L018CinematicVariantDispatcher(null, scripts, scripts);
    QuestRulesDao.Rule rule = acceptRule(QUEST_ID, "CD_L018_DEF");
    Event event = new Event(QUEST_ID, When.ACCEPTED, "", "", "", "");

    Optional<L018ResolvedCue> opt = dispatcher.resolve(rule, event, "ICEMAGICIAN", "MAGICGUNNER");
    need(opt.isPresent(), "default fallback cue expected");
    L018ResolvedCue cue = opt.get();
    need(cue.matchedClassCode().isEmpty(), "default fallback matchedClassCode must be empty");
    need(cue.fallbackUsed(), "default fallback must set fallbackUsed=true");
    ResolvedLine line = cue.lines().getFirst();
    need("TELLER_DEFAULT".equals(line.teller()), "default teller mismatch");
    need("TEXT_DEFAULT".equals(line.text()), "default text mismatch");
    need("Portrait/Default.dds".equals(line.portrait()), "default portrait mismatch");
    need("Sound/Default.ogg".equals(line.sound()), "default sound mismatch");
    need("THINK".equals(line.bubble()), "default bubble mismatch");
    need("FADE".equals(line.animation()), "default animation mismatch");
  }

  private static void testVariantSentinelPreservesBaselineBubbleAndAnimation() throws Exception {
    Variant textOnlyAdv =
        new Variant("F_WARRIOR_03", "TEXT_CUSTOM_ONLY", "", "", "", "NORMAL", "DEFAULT");
    Line baseline =
        new Line(
            "TELLER_BASE",
            1,
            "TEXT_BASE",
            List.of(textOnlyAdv),
            "Portrait/Base.dds",
            "Sound/Base.ogg",
            3.0f,
            List.of(),
            "THINK",
            "PULSE");
    Map<String, List<Line>> scripts = Map.of("CD_L018_SENTINEL", List.of(baseline));
    var dispatcher = new L018CinematicVariantDispatcher(null, scripts, scripts);
    QuestRulesDao.Rule rule = acceptRule(QUEST_ID, "CD_L018_SENTINEL");
    Event event = new Event(QUEST_ID, When.ACCEPTED, "", "", "", "");

    L018ResolvedCue cue = dispatcher.resolve(rule, event, "F_WARRIOR_03", "F_WARRIOR").orElseThrow();
    need(!cue.fallbackUsed(), "exact match must not set fallbackUsed");
    ResolvedLine resolved = cue.lines().getFirst();
    need("TEXT_CUSTOM_ONLY".equals(resolved.text()), "variant text override expected");
    need("THINK".equals(resolved.bubble()), "variant NORMAL must not overwrite baseline THINK");
    need("PULSE".equals(resolved.animation()), "variant DEFAULT must not overwrite baseline PULSE");
  }

  private static void testCaseInsensitiveClassAndVariantMatch(Path scratch) throws Exception {
    Map<String, List<Line>> scripts = Map.of("CD_L018_CASE", List.of(richLine()));
    QuestRulesDao.Rule rule = acceptRule(QUEST_ID, "CD_L018_CASE");
    Event event = new Event(QUEST_ID, When.ACCEPTED, "", "", "", "");

    var dispatcher = new L018CinematicVariantDispatcher(null, scripts, scripts);
    L018ResolvedCue exactLower =
        dispatcher.resolve(rule, event, "f_warrior_01", "f_warrior").orElseThrow();
    need(!exactLower.fallbackUsed(), "lowercase exact class match must succeed");
    need("TEXT_ADV".equals(exactLower.lines().getFirst().text()), "lowercase exact text mismatch");

    Path dbPath = scratch.resolve("classinfo-nocase.db");
    try (var db = new Database(dbPath.toString())) {
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute(
            "CREATE TABLE ClassInfo(row_id INTEGER PRIMARY KEY, Id TEXT, ClassType INTEGER,"
                + " ActionListId TEXT)");
        st.execute("INSERT INTO ClassInfo VALUES(1, 'F_WARRIOR_02', 29, 'F_WARRIOR')");
      }
      var dbDispatcher = new L018CinematicVariantDispatcher(db, scripts, scripts);
      L018ResolvedCue baseLower = dbDispatcher.resolve(rule, event, "f_warrior_02").orElseThrow();
      need(baseLower.fallbackUsed(), "base fallback must set fallbackUsed=true");
      need("F_WARRIOR".equals(baseLower.matchedClassCode()), "case-insensitive DB lookup failed");
      need("TEXT_BASE".equals(baseLower.lines().getFirst().text()), "base text mismatch");
    }
  }

  private static void testVariantlessScriptSetsFallbackUsedFalse() throws Exception {
    Line generic = simpleLine("NPC_GENERIC", "TEXT_GENERIC");
    Map<String, List<Line>> scripts = Map.of("CD_L018_GENERIC", List.of(generic));
    var dispatcher = new L018CinematicVariantDispatcher(null, scripts, scripts);
    QuestRulesDao.Rule rule = acceptRule(QUEST_ID, "CD_L018_GENERIC");
    Event event = new Event(QUEST_ID, When.ACCEPTED, "", "", "", "");

    L018ResolvedCue cue = dispatcher.resolve(rule, event, "ICEMAGICIAN", "MAGICGUNNER").orElseThrow();
    need(!cue.fallbackUsed(), "pure generic script without variants must have fallbackUsed=false");
    need(cue.matchedClassCode().isEmpty(), "generic script matchedClassCode must be empty");
  }

  private static void testMoviePathForSectorClearReusesVerifiedCache(Path scratch)
      throws Exception {
    Path dbPath = scratch.resolve("sector-clear.db");
    try (var db = new Database(dbPath.toString())) {
      db.applySchema();
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute(
            "CREATE TABLE IF NOT EXISTS stage_difficulty_enum("
                + "name TEXT PRIMARY KEY, wire_value INTEGER NOT NULL UNIQUE, source TEXT NOT NULL)");
        st.execute("INSERT OR REPLACE INTO stage_difficulty_enum VALUES('NORMAL', 1, 'test')");
        st.execute(
            "CREATE TABLE IF NOT EXISTS Quest(row_id INTEGER PRIMARY KEY, Id TEXT, AcceptNpc TEXT,"
                + " CompleteNpc TEXT, StageIds TEXT, Category TEXT,"
                + " CompleteCondition_MinimumDifficulty TEXT, AcceptCondition_Classes TEXT,"
                + " AcceptCondition_PrecedingQuests TEXT, src_file TEXT)");
        st.execute(
            "INSERT INTO Quest VALUES(1, '"
                + QUEST_ID
                + "', '', '', '"
                + STAGE_ID
                + "', 'MAIN', 'NORMAL', '', '', 'Quest/Quest_CN.xml')");
        st.execute(
            "INSERT INTO Quest VALUES(2, 'Q_DIV', '', '', '"
                + STAGE_ID
                + "', 'MAIN', 'NORMAL', '', '', 'Quest/Quest_CN.xml')");
        st.execute(
            "CREATE TABLE IF NOT EXISTS character_quest_counter("
                + "character_id INTEGER NOT NULL, quest_id TEXT NOT NULL, kind TEXT NOT NULL,"
                + " target TEXT NOT NULL, required_count INTEGER NOT NULL,"
                + " remaining_count INTEGER NOT NULL,"
                + " PRIMARY KEY(character_id, quest_id, kind, target))");
        st.execute(
            "CREATE TABLE IF NOT EXISTS quest_rule_definition("
                + "quest_id TEXT PRIMARY KEY, category TEXT NOT NULL, level INTEGER NOT NULL,"
                + " definition_xml TEXT NOT NULL, source TEXT)");
        st.execute(
            "INSERT INTO quest_rule_definition VALUES('"
                + QUEST_ID
                + "', 'MAIN', 10, '"
                + clearSectorXml(QUEST_ID, "CD_CLEAR_MATCHED")
                + "', 'test')");
        st.execute(
            "INSERT INTO quest_rule_definition VALUES('Q_DIV', 'MAIN', 10, '"
                + clearSectorXml("Q_DIV", "CD_CLEAR_DIVERGENT")
                + "', 'test')");
        st.execute(
            "INSERT INTO account(id, login, password_hash) VALUES(1, 'l018_test', '')");
        st.execute(
            "INSERT INTO game_character(id, account_id, slot_index, name, class_id, level)"
                + " VALUES(101, 1, 0, 'L018MatchedHero', 27, 20)");
        st.execute(
            "INSERT INTO game_character(id, account_id, slot_index, name, class_id, level)"
                + " VALUES(102, 1, 1, 'L018DivergentHero', 27, 20)");
        st.execute(
            "INSERT INTO character_quest(character_id, quest_id, state) VALUES(101, '"
                + QUEST_ID
                + "', 'ACCEPTED')");
        st.execute(
            "INSERT INTO character_quest(character_id, quest_id, state)"
                + " VALUES(102, 'Q_DIV', 'ACCEPTED')");
      }

      Line ok = simpleLine("NPC", "CLEAR_OK");
      Line diff = simpleLine("NPC", "CLEAR_DIFF");
      Map<String, List<Line>> xml =
          Map.of("CD_CLEAR_MATCHED", List.of(ok), "CD_CLEAR_DIVERGENT", List.of(ok));
      Map<String, List<Line>> binary =
          Map.of("CD_CLEAR_MATCHED", List.of(ok), "CD_CLEAR_DIVERGENT", List.of(diff));

      var dispatcher = new L018CinematicVariantDispatcher(db, xml, binary);
      L018CinematicVariantDispatcher.installShared(dispatcher);
      need(L018CinematicVariantDispatcher.shared().isPresent(), "shared dispatcher expected");

      String matchedMovie = dispatcher.moviePathForSectorClear(101L, STAGE_ID, SECTOR_CLEAR, 1);
      need(MOVIE_PATH.equals(matchedMovie), "matched clear sector must return moviePath");

      String divergentMovie = dispatcher.moviePathForSectorClear(102L, STAGE_ID, SECTOR_CLEAR, 1);
      need(divergentMovie.isEmpty(), "divergent clear sector script must return empty moviePath");

      String wrongSector = dispatcher.moviePathForSectorClear(101L, STAGE_ID, "Sector99", 1);
      need(wrongSector.isEmpty(), "wrong sector must return empty moviePath");
    }
  }

  private static void testMoviePathForSectorClearGuardsAndPureMovieFallback(Path scratch)
      throws Exception {
    Path dbPath = scratch.resolve("sector-clear-guards.db");
    String pureMovie = "Movie/PureClearNoDialog.bik";
    String nulMovie = "Movie/Evil\0Clear.bik";
    String overlongMovie = "Movie/" + "A".repeat(L018CinematicVariantDispatcher.MAX_SECTOR_MOVIE_PATH_LENGTH);

    try (var db = new Database(dbPath.toString())) {
      db.applySchema();
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute(
            "CREATE TABLE IF NOT EXISTS stage_difficulty_enum("
                + "name TEXT PRIMARY KEY, wire_value INTEGER NOT NULL UNIQUE, source TEXT NOT NULL)");
        st.execute("INSERT OR REPLACE INTO stage_difficulty_enum VALUES('NORMAL', 1, 'test')");
        st.execute(
            "CREATE TABLE IF NOT EXISTS Quest(row_id INTEGER PRIMARY KEY, Id TEXT, AcceptNpc TEXT,"
                + " CompleteNpc TEXT, StageIds TEXT, Category TEXT,"
                + " CompleteCondition_MinimumDifficulty TEXT, AcceptCondition_Classes TEXT,"
                + " AcceptCondition_PrecedingQuests TEXT, src_file TEXT)");
        st.execute(
            "CREATE TABLE IF NOT EXISTS character_quest_counter("
                + "character_id INTEGER NOT NULL, quest_id TEXT NOT NULL, kind TEXT NOT NULL,"
                + " target TEXT NOT NULL, required_count INTEGER NOT NULL,"
                + " remaining_count INTEGER NOT NULL,"
                + " PRIMARY KEY(character_id, quest_id, kind, target))");
        st.execute(
            "CREATE TABLE IF NOT EXISTS quest_rule_definition("
                + "quest_id TEXT PRIMARY KEY, category TEXT NOT NULL, level INTEGER NOT NULL,"
                + " definition_xml TEXT NOT NULL, source TEXT)");
        st.execute("INSERT INTO account(id, login, password_hash) VALUES(1, 'l018_guard', '')");
        insertSectorClearQuest(conn, st, 1, 201, "Q_PURE_MOVIE", "", pureMovie);
        insertSectorClearQuest(conn, st, 2, 202, "Q_NUL_MOVIE", "", nulMovie);
        insertSectorClearQuest(conn, st, 3, 203, "Q_LONG_MOVIE", "", overlongMovie);
      }

      var dispatcher = new L018CinematicVariantDispatcher(db, Map.of(), Map.of());
      need(
          L018CinematicVariantDispatcher.sanitizeMoviePath(nulMovie).isEmpty(),
          "sanitizeMoviePath must reject NUL byte");
      need(
          L018CinematicVariantDispatcher.sanitizeMoviePath(overlongMovie).isEmpty(),
          "sanitizeMoviePath must reject overlong movie path");
      need(
          pureMovie.equals(
              dispatcher.moviePathForSectorClear(db, 201L, STAGE_ID, SECTOR_CLEAR, 1, true, false)),
          "pure movie without DialogId should fall back to OnClearSector movie path");
      need(
          dispatcher.moviePathForSectorClear(db, 201L, STAGE_ID, SECTOR_CLEAR, 1, false, false).isEmpty(),
          "freshClear=false must be rejected");
      need(
          dispatcher.moviePathForSectorClear(db, 201L, STAGE_ID, SECTOR_CLEAR, 1, true, true).isEmpty(),
          "villageEntry=true must be rejected");
      need(
          dispatcher.moviePathForSectorClear(db, 202L, STAGE_ID, SECTOR_CLEAR, 1, true, false).isEmpty(),
          "NUL byte in movie path must be rejected");
      need(
          dispatcher.moviePathForSectorClear(db, 203L, STAGE_ID, SECTOR_CLEAR, 1, true, false).isEmpty(),
          "overlong movie path must be rejected");
    }
  }

  private static void insertSectorClearQuest(
      Connection conn,
      Statement st,
      int rowId,
      int charId,
      String questId,
      String scriptId,
      String moviePath)
      throws Exception {
    st.execute(
        "INSERT INTO Quest VALUES(" + rowId + ", '" + questId + "', '', '', '" + STAGE_ID
            + "', 'MAIN', 'NORMAL', '', '', 'Quest/Quest_CN.xml')");
    String dialogNode = scriptId.isEmpty() ? "" : "<DialogId value=\"" + scriptId + "\"/>";
    String xml =
        "<Quest><Id value=\"" + questId + "\"/><Category value=\"MAIN\"/><Level value=\"10\"/>"
            + "<CinematicDialogInfo><OnClearSector><Item>"
            + "<SectorInfo><StageId value=\"" + STAGE_ID + "\"/><SectorId value=\"" + SECTOR_CLEAR
            + "\"/><Difficulty value=\"NORMAL\"/></SectorInfo>"
            + dialogNode + "<QuestMoviePath value=\"" + moviePath + "\"/>"
            + "</Item></OnClearSector></CinematicDialogInfo></Quest>";
    try (var ps =
        conn.prepareStatement(
            "INSERT INTO quest_rule_definition VALUES(?, 'MAIN', 10, ?, 'test')")) {
      ps.setString(1, questId);
      ps.setString(2, xml);
      ps.executeUpdate();
    }
    st.execute(
        "INSERT INTO game_character(id, account_id, slot_index, name, class_id, level)"
            + " VALUES(" + charId + ", 1, " + rowId + ", 'Hero" + charId + "', 27, 20)");
    st.execute(
        "INSERT INTO character_quest(character_id, quest_id, state) VALUES("
            + charId + ", '" + questId + "', 'ACCEPTED')");
  }

  private static Line richLine() {
    Variant baseVariant =
        new Variant(
            "F_WARRIOR",
            "TEXT_BASE",
            "",
            "Sound/Base.ogg",
            "Portrait/Base.dds",
            "NORMAL",
            "DEFAULT");
    Variant advVariant =
        new Variant(
            "F_WARRIOR_01",
            "TEXT_ADV",
            "TELLER_ADV",
            "Sound/Adv.ogg",
            "Portrait/Adv.dds",
            "SHOUT",
            "SHAKE");
    return new Line(
        "TELLER_DEFAULT",
        0,
        "TEXT_DEFAULT",
        List.of(baseVariant, advVariant),
        "Portrait/Default.dds",
        "Sound/Default.ogg",
        2.5f,
        List.of(),
        "THINK",
        "FADE");
  }

  private static Line simpleLine(String teller, String text) {
    return new Line(teller, 0, text, List.of(), "", "", 1.0f, List.of(), "NORMAL", "DEFAULT");
  }

  private static QuestRulesDao.Rule acceptRule(String questId, String scriptId) throws Exception {
    String xml =
        "<Quest><Id value=\""
            + questId
            + "\"/><Category value=\"MAIN\"/><Level value=\"10\"/>"
            + "<CinematicDialogInfo><OnQuestAccepted value=\""
            + scriptId
            + "\"/></CinematicDialogInfo></Quest>";
    return new QuestRulesDao.Rule(questId, "MAIN", 10, QuestRulesDao.parse(xml));
  }

  private static String clearSectorXml(String questId, String scriptId) {
    return "<Quest><Id value=\""
        + questId
        + "\"/><Category value=\"MAIN\"/><Level value=\"10\"/>"
        + "<CinematicDialogInfo><OnClearSector><Item>"
        + "<SectorInfo><StageId value=\""
        + STAGE_ID
        + "\"/><SectorId value=\""
        + SECTOR_CLEAR
        + "\"/><Difficulty value=\"NORMAL\"/></SectorInfo>"
        + "<DialogId value=\""
        + scriptId
        + "\"/><QuestMoviePath value=\""
        + MOVIE_PATH
        + "\"/></Item></OnClearSector></CinematicDialogInfo></Quest>";
  }

  private static void writeCinematicXml(Path target, Map<String, List<Line>> scripts)
      throws Exception {
    var sb = new StringBuilder();
    sb.append("<Root><CinematicDialogInfos>");
    for (Map.Entry<String, List<Line>> entry : scripts.entrySet()) {
      sb.append("<Item><Id value=\"").append(entry.getKey()).append("\"/><Dialogs>");
      for (Line line : entry.getValue()) {
        appendLineXml(sb, line);
      }
      sb.append("</Dialogs></Item>");
    }
    sb.append("</CinematicDialogInfos></Root>");
    Files.writeString(target, sb.toString(), StandardCharsets.UTF_8);
  }

  private static void appendLineXml(StringBuilder sb, Line line) {
    sb.append("<Item>")
        .append("<TellerName value=\"").append(line.teller()).append("\"/>")
        .append("<Position value=\"").append(line.position()).append("\"/>")
        .append("<Text value=\"").append(line.text()).append("\"/>")
        .append("<PortraitImagePath value=\"").append(line.portrait()).append("\"/>")
        .append("<SoundPath value=\"").append(line.sound()).append("\"/>")
        .append("<Duration value=\"").append(line.seconds()).append("\"/>")
        .append("<DialogBubbleType value=\"").append(line.bubble()).append("\"/>")
        .append("<DialogBubbleAnimationType value=\"").append(line.animation()).append("\"/>")
        .append("<RemoveDialogs/>")
        .append("<TextForClass>");
    for (Variant v : line.variants()) {
      sb.append("<Item>")
          .append("<ClassId value=\"").append(v.classId()).append("\"/>")
          .append("<Text value=\"").append(v.text()).append("\"/>")
          .append("<TellerName value=\"").append(v.teller()).append("\"/>")
          .append("<SoundPath value=\"").append(v.sound()).append("\"/>")
          .append("<PortraitImagePath value=\"").append(v.portrait()).append("\"/>")
          .append("<DialogBubbleType value=\"").append(v.bubble()).append("\"/>")
          .append("<DialogBubbleAnimationType value=\"").append(v.animation()).append("\"/>")
          .append("</Item>");
    }
    sb.append("</TextForClass></Item>");
  }

  private static void writeCinematicSdb(Path dbFile, Map<String, List<Line>> scripts)
      throws Exception {
    String url = "jdbc:sqlite:" + dbFile.toAbsolutePath();
    try (Connection conn = DriverManager.getConnection(url);
        Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE CinematicDialogInfo(Hash INTEGER PRIMARY KEY, SerializedBinary BLOB)");
      try (var ps =
          conn.prepareStatement(
              "INSERT INTO CinematicDialogInfo(Hash, SerializedBinary) VALUES(?, ?)")) {
        for (Map.Entry<String, List<Line>> entry : scripts.entrySet()) {
          ps.setLong(1, sdbmHash(entry.getKey()));
          ps.setBytes(2, encodeScriptBinary(entry.getKey(), entry.getValue()));
          ps.executeUpdate();
        }
      }
    }
  }

  private static byte[] encodeScriptBinary(String id, List<Line> lines) {
    var out = new ByteArrayOutputStream();
    writeUtf16(out, id);
    writeInt(out, lines.size());
    for (Line line : lines) {
      writeUtf16(out, line.teller());
      writeInt(out, line.position());
      writeUtf16(out, line.text());
      writeInt(out, line.variants().size());
      for (Variant v : line.variants()) {
        writeUtf16(out, v.classId());
        writeUtf16(out, v.text());
        writeUtf16(out, v.teller());
        writeUtf16(out, v.sound());
        writeUtf16(out, v.portrait());
        writeUtf16(out, v.bubble());
        writeUtf16(out, v.animation());
      }
      writeUtf16(out, line.portrait());
      writeUtf16(out, line.sound());
      writeFloat(out, line.seconds());
      writeInt(out, line.removals().size());
      for (Integer removal : line.removals()) {
        writeInt(out, removal);
      }
      writeUtf16(out, line.bubble());
      writeUtf16(out, line.animation());
    }
    return out.toByteArray();
  }

  private static void writeInt(ByteArrayOutputStream out, int value) {
    byte[] buf = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(value).array();
    out.writeBytes(buf);
  }

  private static void writeFloat(ByteArrayOutputStream out, float value) {
    byte[] buf = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putFloat(value).array();
    out.writeBytes(buf);
  }

  private static void writeUtf16(ByteArrayOutputStream out, String text) {
    writeInt(out, text.length() + 1);
    out.writeBytes(text.getBytes(StandardCharsets.UTF_16LE));
    out.write(0);
    out.write(0);
  }

  private static int sdbmHash(String id) {
    int hash = 0;
    for (int i = 0; i < id.length(); i++) {
      hash = 65599 * hash + id.charAt(i);
    }
    return hash;
  }

  private static void assertThrowsNull(Runnable action) {
    try {
      action.run();
    } catch (NullPointerException expected) {
      return;
    }
    throw new AssertionError("Expected NullPointerException");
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
