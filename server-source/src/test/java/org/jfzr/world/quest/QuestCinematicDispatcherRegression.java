// 【模块职责】回归验证 QuestCinematicDispatcher 全量 SDB 规则解析、5 类生命周期触发、容错隔离与负对照。
// 【上游入口与下游输出】构建独立临时 SQLite 夹具与 GameContext，驱动 QuestSync 与自定义/JFR Sink 核对输出。
// 【线程模型与不变量】单 JVM 隔离临时目录；不发 0xCC7D，Sink 异常不阻断任务提交与奖励入库。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更过场触发条件或 Sink 契约后复跑本测试并保留全部负对照。

package org.jfzr.world.quest;

import io.netty.bootstrap.Bootstrap;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.DefaultEventLoopGroup;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.channel.local.LocalAddress;
import io.netty.channel.local.LocalChannel;
import io.netty.channel.local.LocalServerChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import jdk.jfr.Recording;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.QuestRulesDao;
import org.jfzr.game.GameContext;
import org.jfzr.game.QuestSceneSync;
import org.jfzr.game.QuestSync;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;
import org.jfzr.world.quest.QuestCinematicDispatcher.DispatchCue;
import org.jfzr.world.quest.QuestCinematics.Line;
import org.jfzr.world.quest.QuestCinematics.Variant;
import org.jfzr.world.quest.QuestSceneIndex.Event;
import org.jfzr.world.quest.QuestSceneIndex.When;

public final class QuestCinematicDispatcherRegression {
  private static final String QUEST_FULL = "Ep04Stage02_015_CUSTOM";
  private static final String QUEST_BATCH = "Ep04Stage02_016_BATCH";
  private static final String QUEST_FAULT = "Ep04Stage02_017_FAULT";
  private static final String QUEST_JFR = "Ep04Stage02_018_JFR";
  private static final String QUEST_MIXED = "Ep04Stage02_019_MIXED";
  private static final String STAGE_ID = "Ep04Stage02";
  private static final String SECTOR_ENTER = "Sector01";
  private static final String SECTOR_CLEAR = "Sector02";
  private static final String SECTOR_PURE_MOVIE = "Sector03_Movie";
  private static final String SECTOR_PURE_QUEST_MOVIE = "Sector04_QuestMovie";
  private static final String BOSS_NPC = "Boss_Ep04_Guard";
  private static final String MOVIE_PATH = "Movie/Ep04_Clear.bik";
  private static final String PURE_MOVIE_PATH = "Movie/Ep04_PureClear.bik";
  private static final String PURE_QUEST_MOVIE_PATH = "Movie/Ep04_PureQuestClear.bik";
  private static final String OWNER = "cinematic-regression-owner";

  private QuestCinematicDispatcherRegression() {}

  public static void main(String[] args) throws Exception {
    Path resourceRoot = args.length > 0
        ? Path.of(args[0]).toRealPath()
        : Path.of("resource-minimal").toRealPath();
    Path scratch = Files.createTempDirectory("quest-cinematic-regression-");
    Path dbPath = scratch.resolve("fixture.db");
    try {
      verifyResolutionAndNegativeControls();
      verifyMixedNodeResolution();
      verifyOfflineStrictBuildRejectsBlankDialog(scratch);
      setupDatabase(dbPath);
      System.setProperty("jfzr.db.path", dbPath.toString());
      System.setProperty("jfzr.resource.root", resourceRoot.toString());
      System.setProperty("jfzr.frame.mode", "framed");
      System.setProperty("jfzr.bind.address", "127.0.0.1");
      try (var game = openContext()) {
        verifyFullLifecycleAndSuppression(game);
        verifyMixedNodePureMovieFallback(game);
        verifyThrowingSinkIsolation(game);
        verifyJfrNonWhitelistRecording(game, scratch);
      }
      System.out.println("PASS QuestCinematicDispatcherRegression");
    } finally {
      QuestCinematicDispatcher.resetShared();
      deleteTree(scratch);
    }
  }

  private static void verifyResolutionAndNegativeControls() throws Exception {
    var rule = new QuestRulesDao.Rule(
        QUEST_FULL, "MAIN", 10, QuestRulesDao.parse(fullQuestXml()));
    Map<String, List<Line>> xml = new LinkedHashMap<>();
    Map<String, List<Line>> binary = new LinkedHashMap<>();
    List<Line> matchedLine = List.of(sampleLine("F_WARRIOR", "LINE_OK"));
    List<Line> divergentLine = List.of(sampleLine("F_WARRIOR", "LINE_DIFF"));

    xml.put("CD_Ep04_Accept", matchedLine);
    binary.put("CD_Ep04_Accept", matchedLine);
    xml.put("CD_Ep04_Enter", matchedLine);
    binary.put("CD_Ep04_Enter", matchedLine);
    xml.put("CD_Ep04_Kill", matchedLine);
    binary.put("CD_Ep04_Kill", matchedLine);
    xml.put("CD_Ep04_Clear", matchedLine);
    binary.put("CD_Ep04_Clear", matchedLine);
    xml.put("CD_Ep04_Complete", matchedLine);
    binary.put("CD_Ep04_Complete", matchedLine);

    var dispatcher = new QuestCinematicDispatcher(null, QuestCinematicRecording.INSTANCE, xml, binary);
    Optional<DispatchCue> enterCue = dispatcher.resolve(
        rule, new Event(QUEST_FULL, When.ENTER_SECTOR, STAGE_ID, SECTOR_ENTER, "NORMAL", ""), "F_WARRIOR");
    need(enterCue.isPresent() && "CD_Ep04_Enter".equals(enterCue.get().scriptId())
        && "F_WARRIOR".equals(enterCue.get().profession()), "matched enter cue");

    Optional<DispatchCue> clearCue = dispatcher.resolve(
        rule, new Event(QUEST_FULL, When.CLEAR_SECTOR, STAGE_ID, SECTOR_CLEAR, "NORMAL", ""), "F_WARRIOR");
    need(clearCue.isPresent() && "CD_Ep04_Clear".equals(clearCue.get().scriptId())
        && MOVIE_PATH.equals(clearCue.get().moviePath()), "matched clear cue with moviePath");

    // Wrong sector, wrong difficulty, wrong NPC -> empty
    need(dispatcher.resolve(rule, new Event(QUEST_FULL, When.ENTER_SECTOR, STAGE_ID, "Sector99", "NORMAL", ""), "F_WARRIOR").isEmpty(),
        "wrong sector must not match");
    need(dispatcher.resolve(rule, new Event(QUEST_FULL, When.ENTER_SECTOR, STAGE_ID, SECTOR_ENTER, "HELL", ""), "F_WARRIOR").isEmpty(),
        "wrong difficulty must not match");
    need(dispatcher.resolve(rule, new Event(QUEST_FULL, When.KILL_NPC, "", "", "", "Other_Mob"), "F_WARRIOR").isEmpty(),
        "wrong NPC must not match");

    // Missing script -> empty
    Map<String, List<Line>> missingXml = Map.of();
    Map<String, List<Line>> missingBin = Map.of();
    var missingDisp = new QuestCinematicDispatcher(null, QuestCinematicRecording.INSTANCE, missingXml, missingBin);
    need(missingDisp.resolve(rule, new Event(QUEST_FULL, When.ACCEPTED, "", "", "", ""), "F_WARRIOR").isEmpty(),
        "missing script must be skipped");

    // Single-source script -> empty
    var singleDisp = new QuestCinematicDispatcher(null, QuestCinematicRecording.INSTANCE, xml, Map.of());
    need(singleDisp.resolve(rule, new Event(QUEST_FULL, When.ACCEPTED, "", "", "", ""), "F_WARRIOR").isEmpty(),
        "single-source script must be skipped");

    // Divergent script -> empty
    var divBin = new LinkedHashMap<>(binary);
    divBin.put("CD_Ep04_Accept", divergentLine);
    var divDisp = new QuestCinematicDispatcher(null, QuestCinematicRecording.INSTANCE, xml, divBin);
    need(divDisp.resolve(rule, new Event(QUEST_FULL, When.ACCEPTED, "", "", "", ""), "F_WARRIOR").isEmpty(),
        "divergent script must be skipped");
  }

  private static void verifyMixedNodeResolution() throws Exception {
    var rule = new QuestRulesDao.Rule(
        QUEST_MIXED, "MAIN", 10, QuestRulesDao.parse(mixedNodeQuestXml()));
    List<QuestSceneIndex.Binding> bindings = QuestSceneIndex.bindings(rule);
    need(bindings.size() == 6, "mixed node should keep all 6 valid bindings, got " + bindings.size());
    for (QuestSceneIndex.Binding binding : bindings) {
      need(!binding.script().isBlank(), "binding script must never be blank");
    }
    List<String> scriptsOrder = bindings.stream().map(QuestSceneIndex.Binding::script).toList();
    need(scriptsOrder.equals(List.of(
        "CD_Mix_Enter_Before", "CD_Mix_Enter_After",
        "CD_Mix_Clear_Before", "CD_Mix_Clear_After",
        "CD_Mix_Kill_Before", "CD_Mix_Kill_After")),
        "mixed node bindings must preserve valid sibling order: " + scriptsOrder);

    var scripts = new LinkedHashMap<String, List<Line>>();
    List<Line> line = List.of(sampleLine("F_WARRIOR", "LINE_OK"));
    for (String id : scriptsOrder) {
      scripts.put(id, line);
    }
    var dispatcher = new QuestCinematicDispatcher(null, QuestCinematicRecording.INSTANCE, scripts, scripts);

    assertResolvedScript(dispatcher, rule,
        new Event(QUEST_MIXED, When.CLEAR_SECTOR, STAGE_ID, "Sec_Clear_Before", "NORMAL", ""),
        "CD_Mix_Clear_Before");
    assertResolvedScript(dispatcher, rule,
        new Event(QUEST_MIXED, When.CLEAR_SECTOR, STAGE_ID, "Sec_Clear_After", "NORMAL", ""),
        "CD_Mix_Clear_After");
    need(dispatcher.resolve(rule,
        new Event(QUEST_MIXED, When.CLEAR_SECTOR, STAGE_ID, SECTOR_PURE_MOVIE, "NORMAL", ""), "F_WARRIOR").isEmpty(),
        "pure MoviePath sector must resolve to empty dialog cue");
    need(dispatcher.resolve(rule,
        new Event(QUEST_MIXED, When.CLEAR_SECTOR, STAGE_ID, SECTOR_PURE_QUEST_MOVIE, "NORMAL", ""), "F_WARRIOR").isEmpty(),
        "whitespace DialogId pure QuestMoviePath sector must resolve to empty dialog cue");

    assertResolvedScript(dispatcher, rule,
        new Event(QUEST_MIXED, When.ENTER_SECTOR, STAGE_ID, "Sec_Enter_Before", "NORMAL", ""),
        "CD_Mix_Enter_Before");
    assertResolvedScript(dispatcher, rule,
        new Event(QUEST_MIXED, When.ENTER_SECTOR, STAGE_ID, "Sec_Enter_After", "NORMAL", ""),
        "CD_Mix_Enter_After");
    need(dispatcher.resolve(rule,
        new Event(QUEST_MIXED, When.ENTER_SECTOR, STAGE_ID, "Sec_Enter_Movie", "NORMAL", ""), "F_WARRIOR").isEmpty(),
        "blank DialogId OnEnterSector item must resolve to empty dialog cue");

    assertResolvedScript(dispatcher, rule,
        new Event(QUEST_MIXED, When.KILL_NPC, "", "", "", "Npc_Kill_Before"),
        "CD_Mix_Kill_Before");
    assertResolvedScript(dispatcher, rule,
        new Event(QUEST_MIXED, When.KILL_NPC, "", "", "", "Npc_Kill_After"),
        "CD_Mix_Kill_After");
    need(dispatcher.resolve(rule,
        new Event(QUEST_MIXED, When.KILL_NPC, "", "", "", "Npc_Kill_Blank"), "F_WARRIOR").isEmpty(),
        "blank DialogId OnKillNpc item must resolve to empty dialog cue");

    var allBlankRule = new QuestRulesDao.Rule(
        "Ep04Stage02_020_ALLMOVIE", "MAIN", 10, QuestRulesDao.parse(pureMovieOnlyQuestXml()));
    need(QuestSceneIndex.bindings(allBlankRule).isEmpty(),
        "all-blank DialogId node must yield empty bindings without throwing");
    need(dispatcher.resolve(allBlankRule,
        new Event("Ep04Stage02_020_ALLMOVIE", When.CLEAR_SECTOR, STAGE_ID, SECTOR_PURE_MOVIE, "NORMAL", ""),
        "F_WARRIOR").isEmpty(),
        "all-blank DialogId node must resolve to empty cue");
  }

  private static void assertResolvedScript(
      QuestCinematicDispatcher dispatcher, QuestRulesDao.Rule rule, Event event, String expectedScript) {
    Optional<DispatchCue> cue = dispatcher.resolve(rule, event, "F_WARRIOR");
    need(cue.isPresent() && expectedScript.equals(cue.get().scriptId()),
        "expected resolved script " + expectedScript + " for " + event);
  }

  private static void verifyMixedNodePureMovieFallback(GameContext game) throws Exception {
    CharacterDao.Character role = createCharacter(game, 3, "MixedMovieHero", 20);
    var channel = new EmbeddedChannel();
    try {
      Session session = bindSession(role, channel);
      var sync = new QuestSync(game);
      sync.accept(session, RoleListBuilder.wstr(QUEST_MIXED));

      var dispatcher = new QuestCinematicDispatcher(game.database());
      need(PURE_MOVIE_PATH.equals(
          dispatcher.moviePathForSectorClear(role.id(), STAGE_ID, SECTOR_PURE_MOVIE, 1)),
          "pure MoviePath sector in mixed OnClearSector must still return MoviePath");
      need(PURE_QUEST_MOVIE_PATH.equals(
          dispatcher.moviePathForSectorClear(role.id(), STAGE_ID, SECTOR_PURE_QUEST_MOVIE, 1)),
          "pure QuestMoviePath sector in mixed OnClearSector must still return QuestMoviePath");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void verifyOfflineStrictBuildRejectsBlankDialog(Path scratch) throws Exception {
    String strictQuestId = "Ep04Stage02_020_ALLMOVIE";
    Path strictDbPath = scratch.resolve("strict-offline.db");
    try (var db = new Database(strictDbPath.toString())) {
      try (Connection conn = db.open(); Statement sql = conn.createStatement()) {
        sql.execute("CREATE TABLE quest_rule_definition("
            + "quest_id TEXT PRIMARY KEY, category TEXT NOT NULL, level INTEGER NOT NULL,"
            + " definition_xml TEXT NOT NULL, source TEXT)");
        try (var ps = conn.prepareStatement(
            "INSERT INTO quest_rule_definition VALUES(?, ?, ?, ?, 'test')")) {
          ps.setString(1, strictQuestId);
          ps.setString(2, "MAIN");
          ps.setInt(3, 10);
          ps.setString(4, pureMovieOnlyQuestXml());
          ps.executeUpdate();
        }
        UniversalQuestUniverse universe = UniversalQuestUniverse.read(conn);
        boolean threw = false;
        try {
          QuestSceneIndex.build(universe, Map.of(), Map.of());
        } catch (IllegalArgumentException expected) {
          threw = expected.getMessage() != null
              && expected.getMessage().contains("Missing script reference for quest " + strictQuestId);
        }
        need(threw, "offline QuestSceneIndex.build must still throw IllegalArgumentException on blank DialogId");
      }
    }
  }

  private static void verifyFullLifecycleAndSuppression(GameContext game) throws Exception {
    var scripts = matchedScripts();
    var recorded = new ArrayList<DispatchCue>();
    QuestCinematicSink sink = (ctx, cue) -> recorded.add(cue);
    QuestCinematicDispatcher.installShared(
        new QuestCinematicDispatcher(game.database(), sink, scripts, scripts));

    CharacterDao.Character role = createCharacter(game, 0, "LifecycleHero", 20);
    var channel = new EmbeddedChannel();
    try {
      Session session = bindSession(role, channel);
      var sync = new QuestSync(game);

      // 1. Accept quest -> ACCEPTED
      sync.accept(session, RoleListBuilder.wstr(QUEST_FULL));
      need(recorded.size() == 1 && recorded.getLast().phase() == When.ACCEPTED
          && "CD_Ep04_Accept".equals(recorded.getLast().scriptId()), "expected ACCEPTED cue");

      // Duplicate accept -> no duplicate event
      sync.accept(session, RoleListBuilder.wstr(QUEST_FULL));
      need(recorded.size() == 1, "duplicate accept must not emit");

      // 2. Enter sector -> ENTER_SECTOR
      session.villageEntry(false);
      session.currentStage(STAGE_ID);
      session.combatSector(SECTOR_ENTER);
      session.dungeonDifficulty(1);
      session.dungeonRunId("run-ep04-1");
      sync.recordEntry(session);
      need(recorded.size() == 2 && recorded.getLast().phase() == When.ENTER_SECTOR
          && "CD_Ep04_Enter".equals(recorded.getLast().scriptId()), "expected ENTER_SECTOR cue");

      // 3. Kill NPC -> KILL_NPC
      session.questNpc(9001, BOSS_NPC);
      session.noteQuestDeath(9001);
      sync.drainDeaths(session);
      need(recorded.size() == 3 && recorded.getLast().phase() == When.KILL_NPC
          && "CD_Ep04_Kill".equals(recorded.getLast().scriptId()), "expected KILL_NPC cue");

      // 4. Clear sector + moviePath query -> CLEAR_SECTOR
      session.combatSector(SECTOR_CLEAR);
      need(MOVIE_PATH.equals(QuestSceneSync.moviePathForSectorClear(game, role.id(), STAGE_ID, SECTOR_CLEAR, 1)),
          "expected sector clear moviePath");
      need(MOVIE_PATH.equals(QuestSceneSync.sectorClearMoviePath(game, session, true)),
          "freshClear=true must return sector clear moviePath");
      need(QuestSceneSync.sectorClearMoviePath(game, session, false).isEmpty(),
          "freshClear=false must return empty moviePath");
      session.villageEntry(true);
      need(QuestSceneSync.sectorClearMoviePath(game, session, true).isEmpty(),
          "villageEntry=true must return empty moviePath");
      session.villageEntry(false);
      need(QuestSceneSync.moviePathForSectorClear(game, role.id(), STAGE_ID, SECTOR_ENTER, 1).isEmpty(),
          "wrong sector must return empty moviePath");
      need(QuestSceneSync.moviePathForSectorClear(game, role.id(), STAGE_ID, SECTOR_CLEAR, 4).isEmpty(),
          "wrong difficulty must return empty moviePath");

      // Read-only dispatchSectorCinematic must not write p3_quest_stage_event
      int stageEventsBefore = countStageEvents(game, role.id());
      sync.dispatchSectorCinematic(session, true);
      need(recorded.size() == 4 && recorded.getLast().phase() == When.CLEAR_SECTOR
          && "CD_Ep04_Clear".equals(recorded.getLast().scriptId())
          && MOVIE_PATH.equals(recorded.getLast().moviePath()), "expected read-only CLEAR_SECTOR cue");
      need(countStageEvents(game, role.id()) == stageEventsBefore,
          "dispatchSectorCinematic must not modify p3_quest_stage_event");

      sync.stageEvent(session, true, false);
      need(recorded.size() == 5 && recorded.getLast().phase() == When.CLEAR_SECTOR
          && "CD_Ep04_Clear".equals(recorded.getLast().scriptId())
          && MOVIE_PATH.equals(recorded.getLast().moviePath()), "expected CLEAR_SECTOR cue");

      // 5. Complete quest -> COMPLETED
      session.villageEntry(true);
      sync.complete(session, RoleListBuilder.wstr(QUEST_FULL));
      need(recorded.size() == 6 && recorded.getLast().phase() == When.COMPLETED
          && "CD_Ep04_Complete".equals(recorded.getLast().scriptId()), "expected COMPLETED cue");

      // Duplicate complete -> no duplicate event
      sync.complete(session, RoleListBuilder.wstr(QUEST_FULL));
      need(recorded.size() == 6, "duplicate complete must not emit");

      // Batch complete -> no cinematic event
      sync.completeBatch(session, RoleListBuilder.wstr(QUEST_BATCH));
      need(recorded.size() == 6, "batch complete must not emit cinematic");
      need(game.quests().completedHistory(role.id()).contains(QUEST_BATCH),
          "batch quest should be completed");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void verifyThrowingSinkIsolation(GameContext game) throws Exception {
    var scripts = matchedScripts();
    QuestCinematicSink throwingSink = (ctx, cue) -> {
      throw new IllegalStateException("injected sink failure for " + cue.scriptId());
    };
    QuestCinematicDispatcher.installShared(
        new QuestCinematicDispatcher(game.database(), throwingSink, scripts, scripts));

    CharacterDao.Character role = createCharacter(game, 1, "FaultTolerantHero", 20);
    var channel = new EmbeddedChannel();
    try {
      Session session = bindSession(role, channel);
      var sync = new QuestSync(game);
      sync.accept(session, RoleListBuilder.wstr(QUEST_FAULT));
      need("COMPLETABLE".equals(game.quests().stateOf(role.id(), QUEST_FAULT)),
          "throwing sink must not block quest accept");

      sync.complete(session, RoleListBuilder.wstr(QUEST_FAULT));
      need(game.quests().completedHistory(role.id()).contains(QUEST_FAULT),
          "throwing sink must not roll back quest completion");
      verifyRewardCommitted(game, role.id(), 500L, 120L);
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void verifyJfrNonWhitelistRecording(GameContext game, Path scratch) throws Exception {
    QuestCinematicDispatcher.resetShared();
    CharacterDao.Character role = createCharacter(game, 2, "JfrNonWhitelistHero", 20);
    System.setProperty("jfzr.p14.questLocalCueOwner", OWNER);
    System.setProperty("jfzr.p14.questLocalCueTestChannel", "true");
    Path jfrFile = scratch.resolve("non-whitelist.jfr");

    var loops = new DefaultEventLoopGroup(1);
    var accepted = new CompletableFuture<Channel>();
    Channel listener = new ServerBootstrap().group(loops).channel(LocalServerChannel.class)
        .childHandler(new ChannelInitializer<LocalChannel>() {
          @Override
          protected void initChannel(LocalChannel ch) {
            accepted.complete(ch);
          }
        }).bind(LocalAddress.ANY).sync().channel();
    Channel peer = null;
    try (var recording = new Recording()) {
      peer = new Bootstrap().group(loops).channel(LocalChannel.class)
          .handler(new ChannelInitializer<LocalChannel>() {
            @Override
            protected void initChannel(LocalChannel ch) {}
          }).connect(listener.localAddress()).sync().channel();
      Channel serverChannel = accepted.get(4, TimeUnit.SECONDS);

      recording.enable(QuestCinematicRecording.EVENT_TYPE);
      recording.start();
      System.setProperty("jfzr.p14.questLocalCues", "true");
      serverChannel.eventLoop().submit(() -> {
        Session session = bindSession(role, serverChannel);
        var sync = new QuestSync(game);
        sync.accept(session, RoleListBuilder.wstr(QUEST_JFR));
        sync.complete(session, RoleListBuilder.wstr(QUEST_JFR));
      }).get(5, TimeUnit.SECONDS);
      recording.stop();
      recording.dump(jfrFile);
    } finally {
      System.clearProperty("jfzr.p14.questLocalCues");
      System.clearProperty("jfzr.p14.questLocalCueOwner");
      System.clearProperty("jfzr.p14.questLocalCueTestChannel");
      if (peer != null) {
        peer.close().sync();
      }
      listener.close().sync();
      loops.shutdownGracefully(0, 0, TimeUnit.SECONDS).sync();
    }

    var rows = QuestCinematicRecording.selections(jfrFile);
    need(rows.size() == 1 && QUEST_JFR.equals(rows.getFirst().quest())
        && "CD_Ep04_JfrComplete".equals(rows.getFirst().script())
        && "F_WARRIOR".equals(rows.getFirst().profession()),
        "non-whitelist quest should record JFR cue via QuestCinematicRecording");
  }

  private static CharacterDao.Character createCharacter(GameContext game, int slot, String name, int level)
      throws Exception {
    var account = game.accounts().findOrCreate(OWNER, "");
    var role = game.characters().create(account.id(), slot, name, 27);
    try (Connection conn = game.database().open();
        var ps = conn.prepareStatement("UPDATE game_character SET level=? WHERE id=?")) {
      ps.setInt(1, level);
      ps.setLong(2, role.id());
      ps.executeUpdate();
    }
    try (Connection conn = game.database().open();
        var ps = conn.prepareStatement("INSERT OR IGNORE INTO character_progression(character_id, skill_points) VALUES(?, 0)")) {
      ps.setLong(1, role.id());
      ps.executeUpdate();
    }
    return game.characters().findById(role.id());
  }

  private static Session bindSession(CharacterDao.Character role, Channel channel) {
    Session session = new Session("cinematic-reg-" + role.id(), channel, Stage.GAME);
    session.account(OWNER);
    session.accountId(role.accountId());
    session.selectCharacter(role);
    session.playerSerial(Math.toIntExact(role.id()));
    session.currentStage("Ep01Village01");
    session.combatSector("Sector01");
    session.villageEntry(true);
    return session;
  }

  private static void verifyRewardCommitted(GameContext game, long charId, long baseExp, long expectedGold)
      throws Exception {
    try (Connection conn = game.database().open();
        var ps = conn.prepareStatement("SELECT exp, gold FROM game_character WHERE id=?")) {
      long expectedExp = Math.multiplyExact(baseExp, org.jfzr.launcher.ExperiencePolicy.get(conn));
      ps.setLong(1, charId);
      try (var rs = ps.executeQuery()) {
        need(rs.next() && rs.getLong(1) == expectedExp && rs.getLong(2) == expectedGold,
            "reward mismatch after throwing sink");
      }
    }
  }

  private static int countStageEvents(GameContext game, long charId) throws Exception {
    try (Connection conn = game.database().open();
        var ps = conn.prepareStatement(
            "SELECT COUNT(*) FROM p3_quest_stage_event WHERE character_id=?")) {
      ps.setLong(1, charId);
      try (var rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static void setupDatabase(Path dbPath) throws Exception {
    try (var db = new Database(dbPath.toString())) {
      db.applySchema();
      try (Connection conn = db.open(); Statement sql = conn.createStatement()) {
        runResourceSql(sql, "/gameplay_defaults.sql");
        runResourceSql(sql, "/quest_runtime_defaults.sql");
        runResourceSql(sql, "/quest_auxiliary_defaults.sql");
        runResourceSql(sql, "/progression_defaults.sql");
        runResourceSql(sql, "/promotion_defaults.sql");
        sql.execute("CREATE TABLE IF NOT EXISTS skill_level_growth_rule("
            + "skill_id TEXT PRIMARY KEY, enabled INTEGER NOT NULL DEFAULT 0)");
        sql.execute("CREATE TABLE IF NOT EXISTS Skill(Id TEXT, OwnerClassType TEXT,"
            + " UsableClassTypeList TEXT, SkillType TEXT, SkillDetailInfo_SpToLearn TEXT,"
            + " SkillDetailInfo_MinLevelToLearn TEXT, SkillDetailInfo_LearnInterval TEXT,"
            + " SkillDetailInfo_MaxLevel TEXT, SkillDetailInfo_AutoLearnSkillLevel TEXT,"
            + " SkillDetailInfo_LimitedLevel TEXT)");
        sql.execute("INSERT OR IGNORE INTO character_exp_curve VALUES(20, 100000, 'test')");
        sql.execute("INSERT OR IGNORE INTO character_exp_curve VALUES(21, 200000, 'test')");
        sql.execute("ALTER TABLE character_quest ADD COLUMN quest_type TEXT");
        sql.execute("ALTER TABLE character_quest_history ADD COLUMN quest_type TEXT");
        sql.execute("CREATE TABLE IF NOT EXISTS quest_category_zh(category TEXT PRIMARY KEY, zh TEXT NOT NULL)");
        sql.execute("CREATE TABLE IF NOT EXISTS ClassInfo(row_id INTEGER PRIMARY KEY, Id TEXT,"
            + " ClassType INTEGER, EquipCategories TEXT, FirstStageId TEXT, DefaultQuest TEXT)");
        sql.execute("INSERT INTO ClassInfo VALUES(1, 'F_WARRIOR', 27, '', 'Ep01Village01', '')");
        sql.execute("CREATE TABLE IF NOT EXISTS TutorialInfo(row_id INTEGER PRIMARY KEY, Id TEXT,"
            + " StageId TEXT, _ordinal TEXT)");
        sql.execute("CREATE TABLE IF NOT EXISTS Quest(row_id INTEGER PRIMARY KEY, Id TEXT, AcceptNpc TEXT,"
            + " CompleteNpc TEXT, StageIds TEXT, Category TEXT, CompleteCondition_MinimumDifficulty TEXT,"
            + " AcceptCondition_Classes TEXT, AcceptCondition_PrecedingQuests TEXT, src_file TEXT)");
        sql.execute("CREATE TABLE IF NOT EXISTS StageInfo(row_id INTEGER PRIMARY KEY, Id TEXT, StageType TEXT,"
            + " MinimumLevelToGetLicense TEXT, EnterLevelRange TEXT, OpenAllDifficultiesByLevelUp TEXT)");
        sql.execute("CREATE TABLE IF NOT EXISTS Sector(row_id INTEGER PRIMARY KEY, Id TEXT,"
            + " _parent_table TEXT, _parent_row_id TEXT, _ordinal TEXT)");
        sql.execute("CREATE TABLE IF NOT EXISTS NpcCondition(row_id INTEGER PRIMARY KEY, Type TEXT,"
            + " Key TEXT, Value TEXT, ApprovedStages TEXT, _parent_table TEXT, _parent_row_id TEXT,"
            + " _ordinal TEXT)");
        sql.execute("INSERT INTO NpcCondition VALUES(1, 'ID', '" + BOSS_NPC + "', '1', '" + STAGE_ID
            + "', 'Quest', '1', '0')");
        sql.execute("INSERT OR IGNORE INTO stage_difficulty_enum VALUES('NORMAL', 1, 'test')");
        sql.execute("INSERT OR IGNORE INTO stage_difficulty_enum VALUES('HELL', 4, 'test')");
        sql.execute("INSERT OR REPLACE INTO gameplay_setting VALUES('quest.max_accepted', '20', 'test')");
        sql.execute("INSERT OR REPLACE INTO gameplay_setting VALUES('progression.max_level', '75', 'test')");
        sql.execute("INSERT OR REPLACE INTO quest_reward_by_level VALUES(10, 500, 120, 'test')");
        insertQuest(conn, 1, QUEST_FULL, "MAIN", 10, fullQuestXml());
        insertQuest(conn, 2, QUEST_BATCH, "MAIN", 10, simpleCompleteQuestXml(QUEST_BATCH, "CD_Ep04_Complete"));
        insertQuest(conn, 3, QUEST_FAULT, "MAIN", 10, simpleCompleteQuestXml(QUEST_FAULT, "CD_Ep04_Complete"));
        insertQuest(conn, 4, QUEST_JFR, "MAIN", 10, simpleCompleteQuestXml(QUEST_JFR, "CD_Ep04_JfrComplete"));
        insertQuest(conn, 5, QUEST_MIXED, "MAIN", 10, mixedNodeQuestXml());
      }
      org.jfzr.data.LauncherMigration.apply(db);
    }
  }

  private static void insertQuest(Connection conn, int rowId, String id, String cat, int level, String xml)
      throws Exception {
    try (var ps = conn.prepareStatement(
        "INSERT INTO Quest VALUES(?, ?, '', '', ?, ?, 'NORMAL', '', '', 'Quest/Quest_CN.xml')")) {
      ps.setInt(1, rowId);
      ps.setString(2, id);
      ps.setString(3, STAGE_ID);
      ps.setString(4, cat);
      ps.executeUpdate();
    }
    try (var ps = conn.prepareStatement(
        "INSERT INTO quest_rule_definition VALUES(?, ?, ?, ?, 'test')")) {
      ps.setString(1, id);
      ps.setString(2, cat);
      ps.setInt(3, level);
      ps.setString(4, xml);
      ps.executeUpdate();
    }
  }

  private static void runResourceSql(Statement sql, String resource) throws Exception {
    try (var stream = QuestCinematicDispatcherRegression.class.getResourceAsStream(resource)) {
      String text = stripComments(new String(stream.readAllBytes(), StandardCharsets.UTF_8));
      boolean inQuote = false;
      var current = new StringBuilder();
      for (int i = 0; i < text.length(); i++) {
        char ch = text.charAt(i);
        if (ch == '\'') {
          inQuote = !inQuote;
        }
        if (ch == ';' && !inQuote) {
          String trimmed = current.toString().trim();
          if (!trimmed.isEmpty()) {
            sql.execute(trimmed);
          }
          current.setLength(0);
        } else {
          current.append(ch);
        }
      }
      String tail = current.toString().trim();
      if (!tail.isEmpty()) {
        sql.execute(tail);
      }
    }
  }

  private static String stripComments(String sqlText) {
    var out = new StringBuilder();
    for (String line : sqlText.split("\\R")) {
      if (!line.trim().startsWith("--")) {
        out.append(line).append('\n');
      }
    }
    return out.toString();
  }

  private static GameContext openContext() throws Exception {
    var config = ServerConfig.load();
    var db = new Database(config.databasePath(), config.soloBalance());
    var ctor = GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
    ctor.setAccessible(true);
    return ctor.newInstance(config, db);
  }

  private static Map<String, List<Line>> matchedScripts() {
    var scripts = new LinkedHashMap<String, List<Line>>();
    List<Line> line = List.of(sampleLine("F_WARRIOR", "LINE_OK"));
    scripts.put("CD_Ep04_Accept", line);
    scripts.put("CD_Ep04_Enter", line);
    scripts.put("CD_Ep04_Kill", line);
    scripts.put("CD_Ep04_Clear", line);
    scripts.put("CD_Ep04_Complete", line);
    scripts.put("CD_Ep04_JfrComplete", line);
    return scripts;
  }

  private static Line sampleLine(String classId, String text) {
    return new Line("NPC", 0, text,
        List.of(new Variant(classId, text, "NPC", "", "", "NORMAL", "DEFAULT")),
        "", "", 2.0f, List.of(), "NORMAL", "DEFAULT");
  }

  private static String fullQuestXml() {
    return "<Quest>"
        + "<Id value=\"" + QUEST_FULL + "\"/>"
        + "<Category value=\"MAIN\"/>"
        + "<Level value=\"10\"/>"
        + "<AcceptCondition/>"
        + "<CompleteCondition>"
        + "  <MinimumDifficulty value=\"NORMAL\"/>"
        + "  <NpcConditions>"
        + "    <Item><Type value=\"ID\"/><Key value=\"" + BOSS_NPC + "\"/><Value value=\"1\"/>"
        + "    <ApprovedStages><Item value=\"" + STAGE_ID + "\"/></ApprovedStages></Item>"
        + "  </NpcConditions>"
        + "</CompleteCondition>"
        + "<CompleteReward/>"
        + "<CinematicDialogInfo>"
        + "  <OnQuestAccepted value=\"CD_Ep04_Accept\"/>"
        + "  <OnQuestCompleted value=\"CD_Ep04_Complete\"/>"
        + "  <OnEnterSector>"
        + "    <Item><SectorInfo><StageId value=\"" + STAGE_ID + "\"/><SectorId value=\"" + SECTOR_ENTER
        + "\"/><Difficulty value=\"NORMAL\"/></SectorInfo><DialogId value=\"CD_Ep04_Enter\"/></Item>"
        + "  </OnEnterSector>"
        + "  <OnClearSector>"
        + "    <Item><SectorInfo><StageId value=\"" + STAGE_ID + "\"/><SectorId value=\"" + SECTOR_CLEAR
        + "\"/><Difficulty value=\"NORMAL\"/></SectorInfo><DialogId value=\"CD_Ep04_Clear\"/>"
        + "    <QuestMoviePath value=\"" + MOVIE_PATH + "\"/></Item>"
        + "  </OnClearSector>"
        + "  <OnKillNpc>"
        + "    <Item><NpcId value=\"" + BOSS_NPC + "\"/><DialogId value=\"CD_Ep04_Kill\"/></Item>"
        + "  </OnKillNpc>"
        + "</CinematicDialogInfo>"
        + "</Quest>";
  }

  private static String simpleCompleteQuestXml(String id, String scriptId) {
    return "<Quest>"
        + "<Id value=\"" + id + "\"/>"
        + "<Category value=\"MAIN\"/>"
        + "<Level value=\"10\"/>"
        + "<AcceptCondition/>"
        + "<CompleteCondition/>"
        + "<CompleteReward/>"
        + "<CinematicDialogInfo><OnQuestCompleted value=\"" + scriptId + "\"/></CinematicDialogInfo>"
        + "</Quest>";
  }

  private static String mixedNodeQuestXml() {
    return "<Quest>"
        + "<Id value=\"" + QUEST_MIXED + "\"/>"
        + "<Category value=\"MAIN\"/>"
        + "<Level value=\"10\"/>"
        + "<AcceptCondition/>"
        + "<CompleteCondition/>"
        + "<CompleteReward/>"
        + "<CinematicDialogInfo>"
        + "  <OnUnknownTrigger value=\"CD_Should_Ignore\"/>"
        + "  <OnEnterSector>"
        + "    <Item><SectorInfo><StageId value=\"" + STAGE_ID + "\"/><SectorId value=\"Sec_Enter_Before\"/>"
        + "    <Difficulty value=\"NORMAL\"/></SectorInfo><DialogId value=\"CD_Mix_Enter_Before\"/></Item>"
        + "    <Item><SectorInfo><StageId value=\"" + STAGE_ID + "\"/><SectorId value=\"Sec_Enter_Movie\"/>"
        + "    <Difficulty value=\"NORMAL\"/></SectorInfo><MoviePath value=\"Movie/EnterOnly.bik\"/></Item>"
        + "    <Item><SectorInfo><StageId value=\"" + STAGE_ID + "\"/><Difficulty value=\"NORMAL\"/></SectorInfo>"
        + "    <DialogId value=\"CD_Mix_Enter_Broken\"/></Item>"
        + "    <Item><SectorInfo><StageId value=\"" + STAGE_ID + "\"/><SectorId value=\"Sec_Enter_After\"/>"
        + "    <Difficulty value=\"NORMAL\"/></SectorInfo><DialogId value=\"CD_Mix_Enter_After\"/></Item>"
        + "  </OnEnterSector>"
        + "  <OnClearSector>"
        + "    <Item><SectorInfo><StageId value=\"" + STAGE_ID + "\"/><SectorId value=\"Sec_Clear_Before\"/>"
        + "    <Difficulty value=\"NORMAL\"/></SectorInfo><DialogId value=\"CD_Mix_Clear_Before\"/></Item>"
        + "    <Item><SectorInfo><StageId value=\"" + STAGE_ID + "\"/><SectorId value=\"" + SECTOR_PURE_MOVIE
        + "\"/><Difficulty value=\"NORMAL\"/></SectorInfo><MoviePath value=\"" + PURE_MOVIE_PATH + "\"/></Item>"
        + "    <Item><SectorInfo><StageId value=\"" + STAGE_ID + "\"/><SectorId value=\"Sec_Clear_Broken\"/>"
        + "    </SectorInfo><DialogId value=\"CD_Mix_Clear_Broken\"/></Item>"
        + "    <Item><SectorInfo><StageId value=\"" + STAGE_ID + "\"/><SectorId value=\"Sec_Clear_After\"/>"
        + "    <Difficulty value=\"NORMAL\"/></SectorInfo><DialogId value=\"CD_Mix_Clear_After\"/></Item>"
        + "    <Item><SectorInfo><StageId value=\"" + STAGE_ID + "\"/><SectorId value=\"" + SECTOR_PURE_QUEST_MOVIE
        + "\"/><Difficulty value=\"NORMAL\"/></SectorInfo><DialogId value=\"   \"/>"
        + "    <QuestMoviePath value=\"" + PURE_QUEST_MOVIE_PATH + "\"/></Item>"
        + "  </OnClearSector>"
        + "  <OnKillNpc>"
        + "    <Item><NpcId value=\"Npc_Kill_Before\"/><DialogId value=\"CD_Mix_Kill_Before\"/></Item>"
        + "    <Item><NpcId value=\"Npc_Kill_Blank\"/><DialogId value=\"\"/></Item>"
        + "    <Item><DialogId value=\"CD_Mix_Kill_Broken\"/></Item>"
        + "    <Item><NpcId value=\"Npc_Kill_After\"/><DialogId value=\"CD_Mix_Kill_After\"/></Item>"
        + "  </OnKillNpc>"
        + "</CinematicDialogInfo>"
        + "</Quest>";
  }

  private static String pureMovieOnlyQuestXml() {
    return "<Quest>"
        + "<Id value=\"Ep04Stage02_020_ALLMOVIE\"/>"
        + "<Category value=\"MAIN\"/>"
        + "<Level value=\"10\"/>"
        + "<AcceptCondition/>"
        + "<CompleteCondition/>"
        + "<CompleteReward/>"
        + "<CinematicDialogInfo>"
        + "  <OnClearSector>"
        + "    <Item><SectorInfo><StageId value=\"" + STAGE_ID + "\"/><SectorId value=\"" + SECTOR_PURE_MOVIE
        + "\"/><Difficulty value=\"NORMAL\"/></SectorInfo><MoviePath value=\"" + PURE_MOVIE_PATH + "\"/></Item>"
        + "  </OnClearSector>"
        + "</CinematicDialogInfo>"
        + "</Quest>";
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

  private static void need(boolean ok, String label) {
    if (!ok) {
      throw new AssertionError(label);
    }
  }
}
