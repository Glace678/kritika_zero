// 【模块职责】强制装配 XML/SDB 双源过场剧本，执行零丢失差异审计、强一致性校验与三级职业变体解析。
// 【上游入口与下游输出】启动时从目录加载双源并缓存已校验剧本；运行时只读产出 L018ResolvedCue 与清扇区影片路径。
// 【线程模型与不变量】实例构建后不可变只读；绝不因 null 短路放行未核验剧本，未装配共享实例时默认拒绝。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改后运行 org.jfzr.expansion.L018VariantDispatcherTest 与 QuestCinematicDispatcherRegression。

package org.jfzr.expansion.l018;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import org.jfzr.data.Database;
import org.jfzr.data.dao.QuestDao;
import org.jfzr.data.dao.QuestRulesDao;
import org.jfzr.data.dao.StageLicenseDao;
import org.jfzr.expansion.l018.L018ResolvedCue.ResolvedLine;
import org.jfzr.game.GameContext;
import org.jfzr.session.Session;
import org.jfzr.world.quest.QuestCinematics;
import org.jfzr.world.quest.QuestCinematics.Difference;
import org.jfzr.world.quest.QuestCinematics.Line;
import org.jfzr.world.quest.QuestCinematics.Variant;
import org.jfzr.world.quest.QuestSceneIndex;
import org.jfzr.world.quest.QuestSceneIndex.Binding;
import org.jfzr.world.quest.QuestSceneIndex.Event;
import org.jfzr.world.quest.QuestSceneIndex.Status;
import org.jfzr.world.quest.QuestSceneIndex.When;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class L018CinematicVariantDispatcher {
  private static final Logger log = LoggerFactory.getLogger(L018CinematicVariantDispatcher.class);
  public static final int MAX_SECTOR_MOVIE_PATH_LENGTH = 65534;
  private static final String DEFAULT_BUBBLE = "NORMAL";
  private static final String DEFAULT_ANIMATION = "DEFAULT";
  private static final AtomicReference<L018CinematicVariantDispatcher> SHARED =
      new AtomicReference<>();

  private final Database database;
  private final Map<String, List<Line>> xmlScripts;
  private final Map<String, List<Line>> binaryScripts;
  private final Map<String, List<Line>> verifiedScripts;
  private final Difference auditSummary;
  private final Function<String, String> baseClassResolver;

  private enum MatchTier {
    EXACT,
    BASE,
    DEFAULT
  }

  private record LineResolution(ResolvedLine line, MatchTier tier) {}

  public L018CinematicVariantDispatcher(
      Database database,
      Map<String, List<Line>> xmlScripts,
      Map<String, List<Line>> binaryScripts) {
    this(database, xmlScripts, binaryScripts, null);
  }

  public L018CinematicVariantDispatcher(
      Database database,
      Map<String, List<Line>> xmlScripts,
      Map<String, List<Line>> binaryScripts,
      Function<String, String> baseClassResolver) {
    this.database = database;
    this.xmlScripts = copyScripts(xmlScripts, "xmlScripts");
    this.binaryScripts = copyScripts(binaryScripts, "binaryScripts");
    this.auditSummary = QuestCinematics.compare(this.xmlScripts, this.binaryScripts);
    this.verifiedScripts = buildVerifiedCache(this.xmlScripts, this.binaryScripts);
    this.baseClassResolver = baseClassResolver;
  }

  public static L018CinematicVariantDispatcher load(Path xmlRoot, Path sdbDir) throws Exception {
    return load(null, xmlRoot, sdbDir);
  }

  public static L018CinematicVariantDispatcher load(
      Database database, Path xmlRoot, Path sdbDir) throws Exception {
    Objects.requireNonNull(xmlRoot, "xmlRoot");
    Objects.requireNonNull(sdbDir, "sdbDir");
    Map<String, List<Line>> xml = QuestCinematics.xml(xmlRoot);
    Map<String, List<Line>> binary = QuestCinematics.binary(sdbDir);
    var dispatcher = new L018CinematicVariantDispatcher(database, xml, binary);
    Difference diff = dispatcher.audit();
    log.info(
        "[L018] Dual-source cinematic audit: verified={} onlyXml={} onlySdb={} divergent={}"
            + " changedLines={} changedVariants={}",
        dispatcher.verifiedScriptCount(),
        diff.onlyXml().size(),
        diff.onlySdb().size(),
        diff.divergent().size(),
        diff.changedLines(),
        diff.changedVariants());
    return dispatcher;
  }

  public static Optional<L018CinematicVariantDispatcher> shared() {
    return Optional.ofNullable(SHARED.get());
  }

  public static void installShared(L018CinematicVariantDispatcher dispatcher) {
    SHARED.set(Objects.requireNonNull(dispatcher, "dispatcher"));
  }

  public static void resetShared() {
    SHARED.set(null);
  }

  public static String moviePathForSectorClear(
      GameContext gameContext, Session clientSession, boolean freshClear) {
    L018CinematicVariantDispatcher dispatcher = SHARED.get();
    if (!freshClear || gameContext == null || clientSession == null || dispatcher == null) {
      return "";
    }
    return dispatcher.moviePathForSectorClear(
        gameContext.database(),
        clientSession.characterId(),
        clientSession.currentStage(),
        clientSession.combatSector(),
        clientSession.dungeonDifficulty(),
        freshClear,
        clientSession.villageEntry());
  }

  public static String moviePathForSectorClear(
      GameContext gameContext, long characterId, String stageId, String sectorId, int difficulty) {
    L018CinematicVariantDispatcher dispatcher = SHARED.get();
    if (gameContext == null || dispatcher == null) {
      return "";
    }
    return dispatcher.moviePathForSectorClear(
        gameContext.database(), characterId, stageId, sectorId, difficulty, true, false);
  }

  public Difference audit() {
    return auditSummary;
  }

  public int verifiedScriptCount() {
    return verifiedScripts.size();
  }

  public boolean isValidScript(String scriptId) {
    if (isBlank(scriptId)) {
      return false;
    }
    List<Line> xml = xmlScripts.get(scriptId);
    List<Line> binary = binaryScripts.get(scriptId);
    return QuestSceneIndex.status(xml, binary) == Status.MATCHED;
  }

  public Optional<L018ResolvedCue> resolve(
      QuestRulesDao.Rule rule, Event event, String classCode) {
    String baseClassCode = resolveBaseClassCode(classCode);
    return resolve(rule, event, classCode, baseClassCode);
  }

  public Optional<L018ResolvedCue> resolve(
      QuestRulesDao.Rule rule, Event event, String classCode, String baseClassCode) {
    if (rule == null || event == null || !rule.id().equals(event.quest())) {
      return Optional.empty();
    }
    String scriptId = findScriptId(rule, event);
    if (isBlank(scriptId) || !isValidScript(scriptId)) {
      return Optional.empty();
    }
    List<Line> rawLines = verifiedScripts.get(scriptId);
    if (rawLines == null) {
      return Optional.empty();
    }
    String normalizedClass = trimToEmpty(classCode);
    String normalizedBase = normalizeBaseClass(normalizedClass, baseClassCode);
    return Optional.of(
        buildCue(rule, event, scriptId, rawLines, normalizedClass, normalizedBase));
  }

  public String moviePathForSectorClear(
      long characterId, String stageId, String sectorId, int difficulty) {
    if (database == null) {
      return "";
    }
    return moviePathForSectorClear(database, characterId, stageId, sectorId, difficulty, true, false);
  }

  public String moviePathForSectorClear(
      Database targetDb, long characterId, String stageId, String sectorId, int difficulty) {
    return moviePathForSectorClear(targetDb, characterId, stageId, sectorId, difficulty, true, false);
  }

  public String moviePathForSectorClear(
      Database targetDb,
      long characterId,
      String stageId,
      String sectorId,
      int difficulty,
      boolean freshClear,
      boolean villageEntry) {
    if (!freshClear
        || villageEntry
        || targetDb == null
        || characterId <= 0L
        || isBlank(stageId)
        || isBlank(sectorId)) {
      return "";
    }
    try {
      String difficultyName = new StageLicenseDao(targetDb).difficulty(difficulty);
      if (isBlank(difficultyName)) {
        return "";
      }
      QuestRulesDao rulesDao = new QuestRulesDao(targetDb);
      QuestDao.Snapshot snapshot = new QuestDao(targetDb).snapshot(characterId);
      for (QuestDao.Active active : snapshot.active()) {
        String moviePath =
            activeSectorClearMovie(rulesDao, active, stageId, sectorId, difficultyName);
        if (!moviePath.isEmpty()) {
          return moviePath;
        }
      }
      return "";
    } catch (RuntimeException failure) {
      log.warn(
          "[L018] Failed to resolve sector clear movie path character={} stage={} sector={}",
          characterId, stageId, sectorId, failure);
      return "";
    }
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
    Event event =
        new Event(active.questId(), When.CLEAR_SECTOR, stageId, sectorId, difficultyName, "");
    String scriptId = findScriptId(rule, event);
    if (!isBlank(scriptId)) {
      Optional<L018ResolvedCue> cue = resolve(rule, event, "", "");
      return cue.map(resolved -> sanitizeMoviePath(resolved.moviePath())).orElse("");
    }
    String pureMovie =
        sectorItemMoviePath(rule.root().child("CinematicDialogInfo").child("OnClearSector"), event);
    return sanitizeMoviePath(pureMovie);
  }

  private L018ResolvedCue buildCue(
      QuestRulesDao.Rule rule,
      Event event,
      String scriptId,
      List<Line> rawLines,
      String classCode,
      String baseClassCode) {
    var resolvedLines = new ArrayList<ResolvedLine>(rawLines.size());
    int exactHits = 0;
    int baseHits = 0;
    int defaultVariantFallbacks = 0;
    for (Line line : rawLines) {
      LineResolution result = resolveLine(line, classCode, baseClassCode);
      resolvedLines.add(result.line());
      if (result.tier() == MatchTier.EXACT) {
        exactHits++;
      } else if (result.tier() == MatchTier.BASE) {
        baseHits++;
      } else if (!line.variants().isEmpty()) {
        defaultVariantFallbacks++;
      }
    }
    String matchedClass = selectMatchedClass(classCode, baseClassCode, exactHits, baseHits);
    boolean fallbackUsed = baseHits > 0 || defaultVariantFallbacks > 0;
    String moviePath = resolveMoviePath(rule, event);
    return new L018ResolvedCue(
        rule.id(), event.when(), matchedClass, fallbackUsed, scriptId, moviePath, resolvedLines);
  }

  static ResolvedLine resolveLineContent(Line line, String classCode, String baseClassCode) {
    String normalizedClass = trimToEmpty(classCode);
    String normalizedBase = normalizeBaseClass(normalizedClass, baseClassCode);
    return resolveLine(line, normalizedClass, normalizedBase).line();
  }

  private static String selectMatchedClass(
      String classCode, String baseClassCode, int exactHits, int baseHits) {
    if (exactHits > 0) {
      return classCode;
    }
    if (baseHits > 0) {
      return baseClassCode;
    }
    return "";
  }

  private static LineResolution resolveLine(Line line, String classCode, String baseClassCode) {
    if (!classCode.isEmpty()) {
      Variant exact = findVariant(line, classCode);
      if (exact != null) {
        return new LineResolution(mergeVariant(line, exact), MatchTier.EXACT);
      }
    }
    if (!baseClassCode.isEmpty()) {
      Variant base = findVariant(line, baseClassCode);
      if (base != null) {
        return new LineResolution(mergeVariant(line, base), MatchTier.BASE);
      }
    }
    var fallback =
        new ResolvedLine(
            line.teller(),
            line.text(),
            line.portrait(),
            line.sound(),
            line.bubble(),
            line.animation());
    return new LineResolution(fallback, MatchTier.DEFAULT);
  }

  private static Variant findVariant(Line line, String targetClassCode) {
    for (Variant variant : line.variants()) {
      String variantClass = trimToEmpty(variant.classId());
      if (!variantClass.isEmpty() && targetClassCode.equalsIgnoreCase(variantClass)) {
        return variant;
      }
    }
    return null;
  }

  private static ResolvedLine mergeVariant(Line line, Variant variant) {
    return new ResolvedLine(
        firstNonBlank(variant.teller(), line.teller()),
        firstNonBlank(variant.text(), line.text()),
        firstNonBlank(variant.portrait(), line.portrait()),
        firstNonBlank(variant.sound(), line.sound()),
        mergeSentinelField(variant.bubble(), line.bubble(), DEFAULT_BUBBLE),
        mergeSentinelField(variant.animation(), line.animation(), DEFAULT_ANIMATION));
  }

  private static String mergeSentinelField(
      String variantValue, String lineValue, String defaultSentinel) {
    if (isBlank(variantValue)) {
      return isBlank(lineValue) ? defaultSentinel : lineValue;
    }
    if (defaultSentinel.equalsIgnoreCase(variantValue.trim())
        && !isBlank(lineValue)
        && !defaultSentinel.equalsIgnoreCase(lineValue.trim())) {
      return lineValue;
    }
    return variantValue;
  }

  public static String sanitizeMoviePath(String moviePath) {
    if (isBlank(moviePath)) {
      return "";
    }
    if (moviePath.indexOf('\0') >= 0 || moviePath.length() > MAX_SECTOR_MOVIE_PATH_LENGTH) {
      log.warn("[L018] Rejected invalid sector clear movie path len={}", moviePath.length());
      return "";
    }
    return moviePath;
  }

  private String resolveBaseClassCode(String classCode) {
    String normalized = trimToEmpty(classCode);
    if (normalized.isEmpty()) {
      return "";
    }
    if (baseClassResolver != null) {
      return normalizeBaseClass(normalized, baseClassResolver.apply(normalized));
    }
    if (database == null) {
      return "";
    }
    return queryBaseClassFromDb(normalized);
  }

  private String queryBaseClassFromDb(String classCode) {
    String sql =
        "SELECT ActionListId FROM ClassInfo WHERE Id = ? COLLATE NOCASE ORDER BY row_id LIMIT 1";
    try (Connection conn = database.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, classCode);
      try (ResultSet rs = ps.executeQuery()) {
        if (rs.next()) {
          return normalizeBaseClass(classCode, rs.getString(1));
        }
      }
    } catch (Exception failure) {
      log.warn("[L018] Failed to query ClassInfo.ActionListId for classCode={}", classCode, failure);
    }
    return "";
  }

  private static Map<String, List<Line>> copyScripts(
      Map<String, List<Line>> source, String paramName) {
    Objects.requireNonNull(source, paramName);
    var copy = new LinkedHashMap<String, List<Line>>(source.size());
    for (Map.Entry<String, List<Line>> entry : source.entrySet()) {
      String key = Objects.requireNonNull(entry.getKey(), paramName + " key");
      List<Line> lines = Objects.requireNonNull(entry.getValue(), paramName + " lines for " + key);
      copy.put(key, List.copyOf(lines));
    }
    return Map.copyOf(copy);
  }

  private static Map<String, List<Line>> buildVerifiedCache(
      Map<String, List<Line>> xml, Map<String, List<Line>> binary) {
    var cache = new LinkedHashMap<String, List<Line>>();
    for (Map.Entry<String, List<Line>> entry : xml.entrySet()) {
      String id = entry.getKey();
      List<Line> xmlLines = entry.getValue();
      List<Line> binaryLines = binary.get(id);
      if (QuestSceneIndex.status(xmlLines, binaryLines) == Status.MATCHED) {
        cache.put(id, xmlLines);
      }
    }
    return Map.copyOf(cache);
  }

  private static String findScriptId(QuestRulesDao.Rule rule, Event event) {
    for (Binding binding : QuestSceneIndex.bindings(rule)) {
      if (binding.event().equals(event) && !isBlank(binding.script())) {
        return binding.script();
      }
    }
    return null;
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

  private static String normalizeBaseClass(String classCode, String baseClassCode) {
    String normalized = trimToEmpty(baseClassCode);
    if (normalized.isEmpty() || normalized.equalsIgnoreCase(classCode)) {
      return "";
    }
    return normalized;
  }

  private static String firstNonBlank(String first, String second) {
    if (!isBlank(first)) {
      return first;
    }
    return isBlank(second) ? "" : second;
  }

  private static String trimToEmpty(String value) {
    return value == null ? "" : value.trim();
  }

  private static boolean isBlank(String value) {
    return value == null || value.isBlank();
  }
}
