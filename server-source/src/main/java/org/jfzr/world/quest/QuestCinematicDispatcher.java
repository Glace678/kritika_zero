// 【模块职责】在线只读解析原版 CinematicDialogInfo 过场剧本与清扇区影片路径，并安全投递至可插拔 Sink。
// 【上游入口与下游输出】QuestRequests、QuestStageProgress 与 QuestSceneSync 调用；复用 QuestSceneIndex 与 QuestCinematics 规则，不发 0xCC7D。
// 【线程模型与不变量】核心解析无状态只读；缺失或冲突剧本直接跳过，Sink 异常隔离，绝不阻断任务推进或奖励提交。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改后运行 QuestCinematicDispatcherRegression，保留 5 类阶段、负对照与异常容错校验。

package org.jfzr.world.quest;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import org.jfzr.data.Database;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.QuestDao;
import org.jfzr.data.dao.QuestRulesDao;
import org.jfzr.data.dao.StageLicenseDao;
import org.jfzr.game.GameContext;
import org.jfzr.session.Session;
import org.jfzr.world.quest.QuestCinematics.Line;
import org.jfzr.world.quest.QuestSceneIndex.Binding;
import org.jfzr.world.quest.QuestSceneIndex.Event;
import org.jfzr.world.quest.QuestSceneIndex.Status;
import org.jfzr.world.quest.QuestSceneIndex.When;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class QuestCinematicDispatcher {
  private static final Logger log = LoggerFactory.getLogger(QuestCinematicDispatcher.class);
  private static final AtomicReference<QuestCinematicDispatcher> SHARED =
      new AtomicReference<>(new QuestCinematicDispatcher(null, QuestCinematicRecording.INSTANCE, null, null));

  private final Database database;
  private final QuestCinematicSink sink;
  private final Map<String, List<Line>> xmlScripts;
  private final Map<String, List<Line>> binaryScripts;

  public record DispatchCue(
      String questId, When phase, String profession, String scriptId, String moviePath) {
    public DispatchCue {
      if (questId == null || questId.isBlank()) {
        throw new IllegalArgumentException("Missing questId");
      }
      Objects.requireNonNull(phase, "phase");
      if (scriptId == null || scriptId.isBlank()) {
        throw new IllegalArgumentException("Missing scriptId");
      }
      profession = profession == null ? "" : profession;
      moviePath = moviePath == null ? "" : moviePath;
    }
  }

  public QuestCinematicDispatcher(Database database) {
    this(database, QuestCinematicRecording.INSTANCE, null, null);
  }

  public QuestCinematicDispatcher(
      Database database,
      QuestCinematicSink sink,
      Map<String, List<Line>> xmlScripts,
      Map<String, List<Line>> binaryScripts) {
    this.database = database;
    this.sink = Objects.requireNonNull(sink, "sink");
    this.xmlScripts = xmlScripts == null ? null : Map.copyOf(xmlScripts);
    this.binaryScripts = binaryScripts == null ? null : Map.copyOf(binaryScripts);
  }

  public static QuestCinematicDispatcher shared() {
    return SHARED.get();
  }

  public static void installShared(QuestCinematicDispatcher dispatcher) {
    SHARED.set(Objects.requireNonNull(dispatcher, "dispatcher"));
  }

  public static void resetShared() {
    SHARED.set(new QuestCinematicDispatcher(null, QuestCinematicRecording.INSTANCE, null, null));
  }

  public QuestCinematicDispatcher withSink(QuestCinematicSink customSink) {
    return new QuestCinematicDispatcher(database, customSink, xmlScripts, binaryScripts);
  }

  public QuestCinematicDispatcher withScripts(
      Map<String, List<Line>> xml, Map<String, List<Line>> binary) {
    return new QuestCinematicDispatcher(database, sink, xml, binary);
  }

  public Optional<DispatchCue> resolve(QuestRulesDao.Rule rule, Event event, String classCode) {
    if (rule == null || event == null || !rule.id().equals(event.quest())) {
      return Optional.empty();
    }
    String scriptId = findScriptId(rule, event);
    if (scriptId == null || scriptId.isBlank() || !isValidScript(scriptId)) {
      return Optional.empty();
    }
    String profession = resolveProfession(scriptId, classCode);
    String moviePath = resolveMoviePath(rule, event);
    return Optional.of(new DispatchCue(rule.id(), event.when(), profession, scriptId, moviePath));
  }

  public String moviePathForSectorClear(
      long characterId, String stageId, String sectorId, int difficulty) {
    if (database == null) {
      return "";
    }
    return moviePathForSectorClear(database, characterId, stageId, sectorId, difficulty);
  }

  public String moviePathForSectorClear(
      Database targetDb, long characterId, String stageId, String sectorId, int difficulty) {
    if (targetDb == null || characterId <= 0L || isBlank(stageId) || isBlank(sectorId)) {
      return "";
    }
    String difficultyName = new StageLicenseDao(targetDb).difficulty(difficulty);
    if (isBlank(difficultyName)) {
      return "";
    }
    QuestRulesDao rulesDao = new QuestRulesDao(targetDb);
    QuestDao.Snapshot snapshot = new QuestDao(targetDb).snapshot(characterId);
    for (QuestDao.Active active : snapshot.active()) {
      String moviePath = activeSectorClearMovie(rulesDao, active, stageId, sectorId, difficultyName);
      if (!moviePath.isEmpty()) {
        return moviePath;
      }
    }
    return "";
  }

  private String activeSectorClearMovie(
      QuestRulesDao rulesDao,
      QuestDao.Active active,
      String stageId,
      String sectorId,
      String difficultyName) {
    if (!"ACCEPTED".equals(active.state()) && !"COMPLETABLE".equals(active.state())) {
      return "";
    }
    QuestRulesDao.Rule rule = rulesDao.find(active.questId());
    if (rule == null) {
      return "";
    }
    Event event = new Event(active.questId(), When.CLEAR_SECTOR, stageId, sectorId, difficultyName, "");
    Optional<DispatchCue> cue = resolve(rule, event, "");
    if (cue.isPresent() && !cue.get().moviePath().isBlank()) {
      return cue.get().moviePath();
    }
    return sectorItemMoviePath(
        rule.root().child("CinematicDialogInfo").child("OnClearSector"), event);
  }

  public void dispatchAccepted(
      GameContext context,
      Session session,
      CharacterDao.Character role,
      String questId,
      boolean changed) {
    if (!changed || context == null || role == null || isBlank(questId)) {
      return;
    }
    Event event = new Event(questId, When.ACCEPTED, "", "", "", "");
    dispatchForRule(context, session, role, questId, event, true);
  }

  public void dispatchCompleted(
      GameContext context,
      Session session,
      CharacterDao.Character role,
      String questId,
      boolean fresh) {
    if (!fresh || context == null || role == null || isBlank(questId)) {
      return;
    }
    Event event = new Event(questId, When.COMPLETED, "", "", "", "");
    dispatchForRule(context, session, role, questId, event, true);
  }

  public void dispatchKillNpc(
      GameContext context,
      Session session,
      CharacterDao.Character role,
      String questId,
      String npcId) {
    if (context == null || role == null || isBlank(questId) || isBlank(npcId)) {
      return;
    }
    Event event = new Event(questId, When.KILL_NPC, "", "", "", npcId);
    dispatchForRule(context, session, role, questId, event, true);
  }

  public void dispatchSectorEvent(
      GameContext context,
      Session session,
      CharacterDao.Character role,
      When when,
      String stageId,
      String sectorId,
      int wireDifficulty) {
    if (context == null || role == null || isBlank(stageId) || isBlank(sectorId)) {
      return;
    }
    if (when != When.ENTER_SECTOR && when != When.CLEAR_SECTOR) {
      return;
    }
    String difficultyName = context.stageLicenses().difficulty(wireDifficulty);
    if (isBlank(difficultyName)) {
      return;
    }
    var visited = new LinkedHashSet<String>();
    for (QuestDao.Active active : context.quests().snapshot(role.id()).active()) {
      if (!"ACCEPTED".equals(active.state()) && !"COMPLETABLE".equals(active.state())) {
        continue;
      }
      if (!visited.add(active.questId())) {
        continue;
      }
      Event event = new Event(active.questId(), when, stageId, sectorId, difficultyName, "");
      dispatchForRule(context, session, role, active.questId(), event, true);
    }
  }

  private void dispatchForRule(
      GameContext context,
      Session session,
      CharacterDao.Character role,
      String questId,
      Event event,
      boolean fresh) {
    QuestRulesDao.Rule rule = new QuestRulesDao(context.database()).find(questId);
    if (rule == null) {
      return;
    }
    String classCode = context.classCodeOf(role.classId());
    Optional<DispatchCue> cue = resolve(rule, event, classCode);
    if (cue.isEmpty()) {
      return;
    }
    emitSafely(new QuestCinematicSink.Context(context, session, role, fresh), cue.get());
  }

  private void emitSafely(QuestCinematicSink.Context ctx, DispatchCue cue) {
    try {
      sink.emit(ctx, cue);
    } catch (RuntimeException failure) {
      log.warn(
          "[quest] Cinematic sink failed quest={} phase={} script={}",
          cue.questId(),
          cue.phase(),
          cue.scriptId(),
          failure);
    }
  }

  private String findScriptId(QuestRulesDao.Rule rule, Event event) {
    for (Binding binding : QuestSceneIndex.bindings(rule)) {
      if (binding.event().equals(event) && !isBlank(binding.script())) {
        return binding.script();
      }
    }
    return null;
  }

  private boolean isValidScript(String scriptId) {
    if (xmlScripts == null && binaryScripts == null) {
      return true;
    }
    List<Line> xml = xmlScripts == null ? null : xmlScripts.get(scriptId);
    List<Line> binary = binaryScripts == null ? null : binaryScripts.get(scriptId);
    return QuestSceneIndex.status(xml, binary) == Status.MATCHED;
  }

  private String resolveProfession(String scriptId, String classCode) {
    if (isBlank(classCode)) {
      return "";
    }
    if (xmlScripts == null) {
      return classCode;
    }
    List<Line> lines = xmlScripts.get(scriptId);
    if (lines == null || lines.isEmpty()) {
      return classCode;
    }
    for (Line line : lines) {
      if (hasExactVariant(line, classCode)) {
        return classCode;
      }
    }
    return classCode;
  }

  private static boolean hasExactVariant(Line line, String classCode) {
    for (QuestCinematics.Variant variant : line.variants()) {
      if (classCode.equals(variant.classId())) {
        return true;
      }
    }
    return false;
  }

  private static String resolveMoviePath(QuestRulesDao.Rule rule, Event event) {
    QuestRulesDao.Value dialog = rule.root().child("CinematicDialogInfo");
    if (event.when() == When.ENTER_SECTOR || event.when() == When.CLEAR_SECTOR) {
      String section = event.when() == When.CLEAR_SECTOR ? "OnClearSector" : "OnEnterSector";
      String sectorMovie = sectorItemMoviePath(dialog.child(section), event);
      if (!sectorMovie.isEmpty()) {
        return sectorMovie;
      }
    }
    String dialogMovie = firstNonBlank(dialog.value("QuestMoviePath"), dialog.value("MoviePath"));
    if (!dialogMovie.isEmpty()) {
      return dialogMovie;
    }
    return firstNonBlank(rule.root().value("QuestMoviePath"), rule.root().value("MoviePath"));
  }

  private static String sectorItemMoviePath(QuestRulesDao.Value condition, Event event) {
    for (QuestRulesDao.Value item : condition.children()) {
      QuestRulesDao.Value sector = item.child("SectorInfo");
      if (!event.stage().equals(sector.value("StageId"))
          || !event.sector().equals(sector.value("SectorId"))
          || !event.difficulty().equals(sector.value("Difficulty"))) {
        continue;
      }
      String path = firstNonBlank(item.value("QuestMoviePath"), item.value("MoviePath"));
      if (!path.isEmpty()) {
        return path;
      }
    }
    return "";
  }

  private static String firstNonBlank(String first, String second) {
    if (!isBlank(first)) {
      return first;
    }
    return isBlank(second) ? "" : second;
  }

  private static boolean isBlank(String value) {
    return value == null || value.isBlank();
  }
}
