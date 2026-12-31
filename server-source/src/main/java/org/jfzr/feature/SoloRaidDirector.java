// 【模块职责】仅为原 RaidInfo 指定地图计算本地单人辅助规则。
// 【上游入口与下游输出】StageCombatState 读取占点、协助与数值调整，得到 Resolution。
// 【线程模型与不变量】按已证地图及参与人数处理，不生成虚拟角色或命中。
// 【安全修改指南（供人类与轻量 AI 阅读）】校验地图和占点来源，不能在非 Raid 地图默认启用。

package org.jfzr.feature;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.temporal.WeekFields;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.data.dao.RewardInventory;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.xml.sax.InputSource;

/**
 * Offline-only assistance policy. Only active on maps actually enumerated in RaidInfo. No fake
 * player serials, completion packets, invulnerability or bypassing stage gates.
 */
public final class SoloRaidDirector {
  private SoloRaidDirector() {}

  /** Offline assists, never a declaration that a native switch was pressed. */
  public enum Assist {
    PLATES,
    SPLIT_DAMAGE,
    RELAY,
    INTERRUPT,
    LINK,
    ESCORT,
    ENRAGE,
    STANDARD
  }

  public record Resolution(int allies, double share, double window, double resistance) {}

  public record Rule(String region, int step, int members, int seconds) {
    public Rule {
      if (members < 1 || members > 16 || seconds < 1 || step < 1) {
        throw new IllegalArgumentException("Raid table out of range");
      }
    }

    public double hpScale() {
      return 1.0 / (1 + .78 * (members - 1));
    }

    public double attackScale() {
      return .55 + .45 / Math.sqrt(members);
    }

    /** Helpers cover other positions only while the real player is participating. */
    public int occupied(int required, boolean playerOnPoint) {
      if (required < 1) {
        throw new IllegalArgumentException("required");
      }

      return playerOnPoint ? Math.min(members, required) : 0;
    }

    public double share(double damage, int required, boolean playerOnPoint) {
      return damage / Math.max(1, occupied(required, playerOnPoint));
    }

    public Assist assist() {
      return switch (region) {
        case "RgRd01" -> Assist.PLATES;
        case "RgRd02" -> Assist.SPLIT_DAMAGE;
        case "RgRd03" -> Assist.RELAY;
        case "RgRd04" -> Assist.INTERRUPT;
        case "RgRd05" -> Assist.LINK;
        case "RgRd06" -> Assist.ESCORT;
        case "RgRd07" -> Assist.ENRAGE;
        default -> Assist.STANDARD;
      };
    }

    public Resolution resolve(int required, boolean onPoint, double incoming, double window) {
      if (!(window > 0 && incoming >= 0 && Double.isFinite(window + incoming))) {
        throw new IllegalArgumentException();
      }

      int helpers = occupied(required, onPoint);
      if (!onPoint) {
        return new Resolution(0, incoming, window, 1);
      }

      return switch (assist()) {
        case PLATES -> new Resolution(helpers - 1, incoming, window, 1);
        case SPLIT_DAMAGE ->
            new Resolution(helpers - 1, share(incoming, required, true), window, 1);
        case RELAY -> new Resolution(0, incoming, window * Math.sqrt(helpers), 1);
        case INTERRUPT -> new Resolution(0, incoming, window * 1.35, 1. / Math.sqrt(helpers));
        case LINK -> new Resolution(helpers - 1, share(incoming, required, true), window * 1.15, 1);
        case ESCORT -> new Resolution(0, incoming * .75, window * 1.25, .85);
        case ENRAGE -> new Resolution(0, incoming, window * 1.2, .8);
        default -> new Resolution(0, incoming, window, 1);
      };
    }

    public double phaseSupport(double bossHealth, long elapsedSeconds) {
      if (elapsedSeconds < 0 || !(bossHealth >= 0 && bossHealth <= 1)) {
        throw new IllegalArgumentException();
      }

      double behind = bossHealth - Math.max(0, 1.0 - (double) elapsedSeconds / seconds);
      double assistance =
          switch (assist()) {
            case PLATES -> .03 * (members - 1) / members;
            case SPLIT_DAMAGE -> bossHealth <= .5 ? .05 : 0;
            case RELAY -> step > 1 ? .08 : 0;
            case INTERRUPT -> behind > 0 ? .10 : 0;
            case LINK -> bossHealth <= .75 ? .06 : 0;
            case ESCORT -> elapsedSeconds > seconds / 2 ? .09 : 0;
            case ENRAGE -> bossHealth <= .25 ? .20 : 0;
            default -> 0;
          };
      return 1.0 + Math.clamp(behind, 0, .45) + (bossHealth <= .25 ? .12 : 0) + assistance;
    }
  }

  public record RegionMetadata(
      String regionId, int maxPhases, int maxMembers, int clearLimitSeconds, List<String> stageIds) {}

  private static final Map<Path, Map<String, Rule>> CACHE =
      new java.util.concurrent.ConcurrentHashMap<>();

  private static final Map<Path, Map<String, Integer>> REGION_PHASES_CACHE =
      new java.util.concurrent.ConcurrentHashMap<>();

  private static final Map<Path, Map<String, RegionMetadata>> REGION_CACHE =
      new java.util.concurrent.ConcurrentHashMap<>();

  private static volatile Path defaultResourceRoot;
  private static volatile Path detectedResourceRoot;
  private static volatile boolean resourceRootDetected;

  public static void setDefaultResourceRoot(Path root) {
    defaultResourceRoot = root == null ? null : root.toAbsolutePath().normalize();
    detectedResourceRoot = null;
    resourceRootDetected = false;
  }

  private static Path effectiveResourceRoot() {
    Path explicit = defaultResourceRoot;
    if (explicit != null) {
      return explicit;
    }
    if (resourceRootDetected) {
      return detectedResourceRoot;
    }
    Path probed = detectResourceRoot();
    detectedResourceRoot = probed;
    resourceRootDetected = true;
    return probed;
  }

  private static Path detectResourceRoot() {
    List<Path> candidates = new ArrayList<>();
    String envRoot = System.getenv("JFZR_RESOURCE_ROOT");
    if (envRoot == null || envRoot.isBlank()) {
      envRoot = System.getProperty("JFZR_RESOURCE_ROOT", System.getProperty("jfzr.resource.root", ""));
    }
    if (envRoot != null && !envRoot.isBlank()) {
      candidates.add(Path.of(envRoot.trim()));
    }
    Path cwd = Path.of("").toAbsolutePath().normalize();
    candidates.add(cwd.resolve("resource-minimal"));
    candidates.add(cwd.resolve("Resource"));
    Path parent = cwd.getParent();
    if (parent != null) {
      candidates.add(parent.resolve("resource-minimal"));
      candidates.add(parent.resolve("Resource"));
    }
    for (Path candidate : candidates) {
      Path normalized = candidate.toAbsolutePath().normalize();
      if (Files.isRegularFile(normalized.resolve("Common/Database/RaidInfo_CN.xml"))) {
        return normalized;
      }
    }
    for (Path candidate : candidates) {
      Path normalized = candidate.toAbsolutePath().normalize();
      if (Files.isDirectory(normalized.resolve("Common/Script/Formula"))) {
        return normalized;
      }
    }
    return null;
  }
  public static Map<String, Rule> catalog(Path root) {
    return CACHE.computeIfAbsent(root.toAbsolutePath().normalize(), SoloRaidDirector::parse);
  }

  public static Map<String, Integer> regionMaxPhases(Path root) {
    if (root == null) {
      throw new IllegalArgumentException("resourceRoot required");
    }
    return REGION_PHASES_CACHE.computeIfAbsent(
        root.toAbsolutePath().normalize(), SoloRaidDirector::parseRegionMaxPhases);
  }

  public static Map<String, RegionMetadata> regionCatalog(Path root) {
    if (root == null) {
      return Map.of();
    }
    Path normalized = root.toAbsolutePath().normalize();
    return REGION_CACHE.computeIfAbsent(normalized, SoloRaidDirector::buildRegionCatalog);
  }

  public static RegionMetadata regionMetadata(Path root, String regionId) {
    String normalized = normalizeRegionId(regionId);
    if (normalized == null || root == null) {
      return null;
    }
    return regionCatalog(root).get(normalized);
  }

  public static RegionMetadata resolveRegionMetadata(String regionId) {
    String normalized = normalizeRegionId(regionId);
    String safeRegion = normalized == null ? "RgRd01" : normalized;
    Path root = effectiveResourceRoot();
    if (root != null) {
      RegionMetadata configured = regionCatalog(root).get(safeRegion);
      if (configured != null) {
        return configured;
      }
    }
    return new RegionMetadata(safeRegion, 3, 8, 1800, List.of());
  }

  private static Map<String, RegionMetadata> buildRegionCatalog(Path root) {
    Map<String, Rule> stageRules = catalog(root);
    if (stageRules.isEmpty()) {
      return Map.of();
    }
    Map<String, Integer> maxPhases = new LinkedHashMap<>();
    Map<String, Integer> maxMembers = new LinkedHashMap<>();
    Map<String, Integer> clearLimits = new LinkedHashMap<>();
    Map<String, List<String>> stagesByRegion = new LinkedHashMap<>();
    for (var entry : stageRules.entrySet()) {
      Rule rule = entry.getValue();
      String region = rule.region();
      maxPhases.merge(region, rule.step(), Math::max);
      maxMembers.merge(region, rule.members(), Math::max);
      clearLimits.merge(region, rule.seconds(), Math::max);
      stagesByRegion.computeIfAbsent(region, ignored -> new ArrayList<>()).add(entry.getKey());
    }
    Map<String, RegionMetadata> result = new LinkedHashMap<>();
    for (String region : stagesByRegion.keySet()) {
      result.put(region, new RegionMetadata(
          region, maxPhases.get(region), maxMembers.get(region),
          clearLimits.get(region), List.copyOf(stagesByRegion.get(region))));
    }
    return Map.copyOf(result);
  }
  private static String field(Element element, String name) {
    for (var node = element.getFirstChild(); node != null; node = node.getNextSibling()) {
      if (node instanceof Element currentElement && name.equals(currentElement.getTagName())) {
        return currentElement.getAttribute("value");
      }
    }

    throw new IllegalArgumentException("Missing " + name);
  }

  private static int value(Element element, String field) {
    return Integer.parseInt(field(element, field));
  }

  private static Element childElement(Element parent, String tagName) {
    for (var node = parent.getFirstChild(); node != null; node = node.getNextSibling()) {
      if (node instanceof Element current && tagName.equals(current.getTagName())) {
        return current;
      }
    }
    return null;
  }

  private static Document parseRaidInfoDocument(Path root) {
    Path file = root.resolve("Common/Database/RaidInfo_CN.xml");
    if (!Files.isRegularFile(file)) {
      return null;
    }

    try {
      var factory = DocumentBuilderFactory.newInstance();
      factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
      factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
      factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
      byte[] bytes = Files.readAllBytes(file);
      var charset =
          bytes.length > 1 && (bytes[0] == -1 || bytes[0] == -2)
              ? StandardCharsets.UTF_16
              : StandardCharsets.UTF_8;
      String text = new String(bytes, charset);
      var source = new InputSource(new java.io.StringReader(text.substring(text.indexOf('<'))));
      return factory.newDocumentBuilder().parse(source);
    } catch (Exception ex) {
      throw new IllegalArgumentException("Malformed raid rules", ex);
    }
  }

  private static Map<String, Rule> parse(Path root) {
    Document doc = parseRaidInfoDocument(root);
    if (doc == null) {
      return Map.of();
    }
    var map = new LinkedHashMap<String, Rule>();
    var lists = doc.getElementsByTagName("StageInfos");
    for (int i = 0; i < lists.getLength(); ++i) {
      add((Element) lists.item(i), map);
    }
    return Map.copyOf(map);
  }

  private static Map<String, Integer> parseRegionMaxPhases(Path root) {
    Document doc = parseRaidInfoDocument(root);
    if (doc == null) {
      return Map.of();
    }
    var result = new LinkedHashMap<String, Integer>();
    var regionLists = doc.getElementsByTagName("RegionInfos");
    for (int i = 0; i < regionLists.getLength(); ++i) {
      collectRegionPhases((Element) regionLists.item(i), result);
    }
    return Map.copyOf(result);
  }

  private static void collectRegionPhases(Element regionInfos, Map<String, Integer> result) {
    for (var node = regionInfos.getFirstChild(); node != null; node = node.getNextSibling()) {
      if (!(node instanceof Element item) || !"item".equals(item.getTagName())) {
        continue;
      }
      String regionId = normalizeRegionId(field(item, "key"));
      Element valueEl = childElement(item, "value");
      Element stepInfos = valueEl == null ? null : childElement(valueEl, "StepInfos");
      int stepCount = stepInfos == null ? 0 : countUniqueSteps(stepInfos);
      if (regionId != null && stepCount >= 1 && stepCount <= 16) {
        result.put(regionId, stepCount);
      }
    }
  }

  private static int countUniqueSteps(Element stepInfos) {
    Set<Integer> steps = new LinkedHashSet<>();
    for (var node = stepInfos.getFirstChild(); node != null; node = node.getNextSibling()) {
      if (node instanceof Element stepItem && "item".equals(stepItem.getTagName())) {
        int step = value(stepItem, "key");
        if (step >= 1) {
          steps.add(step);
        }
      }
    }
    return steps.size();
  }

  private static void add(Element list, Map<String, Rule> map) {
    Element step = (Element) list.getParentNode();
    Element region = (Element) step.getParentNode().getParentNode().getParentNode();
    var rule =
        new Rule(
            field((Element) region.getParentNode(), "key"),
            value((Element) step.getParentNode(), "key"),
            value(region, "MaxMemberSize"),
            value(step, "ClearLimitSeconds"));
    // Shared maps: choose first occurrence in declared step order. Never multiply rewards.
    for (var node = list.getFirstChild(); node != null; node = node.getNextSibling()) {
      if (node instanceof Element item && item.getTagName().equals("item")) {
        map.putIfAbsent(field(item, "key"), rule);
      }
    }
  }

  public static final String DEFAULT_REGION_ID = "RgRd01";
  public static final int DEFAULT_MAX_RETRIES = 3;

  public record RegionSpec(
      String regionId, int maxPhases, String waitingVillageId, int clearLimitSeconds) {}

  private static final List<RegionSpec> BUILTIN_REGION_SPECS =
      List.of(
          new RegionSpec("RgRd01", 3, "RgRd01_WaitingVillage", 1800),
          new RegionSpec("RgRd02", 3, "RgRd02_WaitingVillage", 1800),
          new RegionSpec("RgRd03", 4, "RgRd03_WaitingVillage", 2400),
          new RegionSpec("RgRd04", 3, "RgRd04_WaitingVillage", 1800),
          new RegionSpec("RgRd05", 4, "RgRd05_WaitingVillage", 2400),
          new RegionSpec("RgRd06", 3, "RgRd06_WaitingVillage", 1800),
          new RegionSpec("RgRd07", 5, "RgRd07_WaitingVillage", 3000));

  private static final Map<String, RegionSpec> BUILTIN_REGION_SPECS_BY_LOWER =
      buildBuiltinRegionIndex();

  private static Map<String, RegionSpec> buildBuiltinRegionIndex() {
    Map<String, RegionSpec> index = new LinkedHashMap<>();
    for (RegionSpec spec : BUILTIN_REGION_SPECS) {
      index.put(spec.regionId().toLowerCase(Locale.ROOT), spec);
    }
    return Map.copyOf(index);
  }

  public static RegionSpec resolveAuthoritativeRegionSpec(String regionId) {
    if (regionId == null) {
      return null;
    }
    String trimmed = regionId.trim();
    if (trimmed.isEmpty()) {
      return null;
    }
    Path root = effectiveResourceRoot();
    if (root != null) {
      RegionSpec fromXml = matchXmlRegionSpec(regionCatalog(root), trimmed);
      if (fromXml != null) {
        return fromXml;
      }
    }
    return BUILTIN_REGION_SPECS_BY_LOWER.get(trimmed.toLowerCase(Locale.ROOT));
  }

  private static RegionSpec matchXmlRegionSpec(
      Map<String, RegionMetadata> catalog, String candidate) {
    for (RegionMetadata meta : catalog.values()) {
      if (meta.regionId().equalsIgnoreCase(candidate)) {
        return new RegionSpec(
            meta.regionId(),
            meta.maxPhases(),
            meta.regionId() + "_WaitingVillage",
            meta.clearLimitSeconds());
      }
    }
    return null;
  }

  /**
   * Resolves region spec for internal/configured callers: blank falls back to DEFAULT_REGION_ID,
   * authoritative regions return canonical spec, and explicitly configured custom regions receive
   * a non-authoritative 3-phase fallback. Network entrypoints must use
   * {@link #resolveAuthoritativeRegionSpec(String)} directly.
   */
  public static RegionSpec resolveRegionSpec(String regionId) {
    if (regionId == null || regionId.isBlank()) {
      return resolveAuthoritativeRegionSpec(DEFAULT_REGION_ID);
    }
    RegionSpec authoritative = resolveAuthoritativeRegionSpec(regionId);
    if (authoritative != null) {
      return authoritative;
    }
    String target = normalizeRegionId(regionId);
    return new RegionSpec(target, 3, target + "_WaitingVillage", 1800);
  }

  private static final Pattern WEEK_KEY_PATTERN =
      Pattern.compile("^(\\d{4})-W(0[1-9]|[1-4]\\d|5[0-3])$");

  private record NormalizedKey(String regionId, String weekKey) {}

  public record RunState(
      long characterId,
      String regionId,
      String weekKey,
      int currentPhase,
      int maxPhases,
      String status,
      int failCount,
      int retryCount,
      boolean weeklyLocked) {}

  public record ClearReward(String itemId, int quantity) {
    public ClearReward {
      if (itemId == null || itemId.isBlank() || quantity <= 0) {
        throw new BusinessRejectionException("invalid_solo_raid_reward");
      }
    }
  }

  public static String weekKey(Instant instant) {
    Instant target = instant == null ? Instant.now() : instant;
    var date = target.atZone(ZoneOffset.UTC).toLocalDate();
    int year = date.get(WeekFields.ISO.weekBasedYear());
    int week = date.get(WeekFields.ISO.weekOfWeekBasedYear());
    return String.format("%d-W%02d", year, week);
  }

  public static RunState startRun(
      P12WaveStateDao dao, long characterId, String regionId, String weekKey, Path resourceRoot) {
    NormalizedKey key = requireKey(dao, characterId, regionId, weekKey);
    Map.Entry<String, Integer> xmlEntry = findRegionMaxPhasesEntry(resourceRoot, key.regionId());
    if (xmlEntry == null) {
      throw new BusinessRejectionException("unknown_solo_raid_region");
    }
    return startRunValidated(
        dao, characterId, new NormalizedKey(xmlEntry.getKey(), key.weekKey()), xmlEntry.getValue());
  }

  public static RunState startRun(
      P12WaveStateDao dao,
      long characterId,
      String regionId,
      int maxPhases,
      String weekKey,
      Path resourceRoot) {
    NormalizedKey key = requireKey(dao, characterId, regionId, weekKey);
    Map.Entry<String, Integer> xmlEntry = findRegionMaxPhasesEntry(resourceRoot, key.regionId());
    if (xmlEntry == null) {
      throw new BusinessRejectionException("unknown_solo_raid_region");
    }
    if (maxPhases != xmlEntry.getValue()) {
      throw new BusinessRejectionException("solo_raid_phases_mismatch");
    }
    return startRunValidated(
        dao, characterId, new NormalizedKey(xmlEntry.getKey(), key.weekKey()), xmlEntry.getValue());
  }

  private static Map.Entry<String, Integer> findRegionMaxPhasesEntry(
      Path resourceRoot, String regionId) {
    Map<String, Integer> map = regionMaxPhases(resourceRoot);
    Integer exact = map.get(regionId);
    if (exact != null) {
      return Map.entry(regionId, exact);
    }
    for (Map.Entry<String, Integer> entry : map.entrySet()) {
      if (entry.getKey().equalsIgnoreCase(regionId)) {
        return entry;
      }
    }
    return null;
  }

  public static RunState startRun(
      P12WaveStateDao dao, long characterId, String regionId, int maxPhases, String weekKey) {
    NormalizedKey key = requireKey(dao, characterId, regionId, weekKey);
    if (resolveAuthoritativeRegionSpec(key.regionId()) == null) {
      throw new BusinessRejectionException("unknown_solo_raid_region");
    }
    if (maxPhases < 1 || maxPhases > 16) {
      throw new BusinessRejectionException("invalid_solo_raid_phases");
    }
    Path root = effectiveResourceRoot();
    if (root != null) {
      Map<String, RegionMetadata> catalog = regionCatalog(root);
      if (!catalog.isEmpty()) {
        RegionMetadata meta = catalog.get(key.regionId());
        if (meta == null) {
          throw new BusinessRejectionException("unknown_solo_raid_region");
        }
        if (maxPhases > meta.maxPhases()) {
          throw new BusinessRejectionException("solo_raid_phases_mismatch");
        }
      }
    }
    return startRunValidated(dao, characterId, key, maxPhases);
  }

  private static RunState startRunValidated(
      P12WaveStateDao dao, long characterId, NormalizedKey key, int maxPhases) {
    return dao.runAtomic(true, conn -> {
      ensureSoloRaidSchema(conn);
      if (hasWeeklyLock(conn, characterId, key.regionId(), key.weekKey())) {
        throw new BusinessRejectionException("solo_raid_weekly_locked");
      }
      RunState existing = loadRunState(conn, characterId, key.regionId(), key.weekKey());
      if (existing != null) {
        return handleExistingRun(conn, characterId, key, maxPhases, existing);
      }
      execSql(conn,
          "INSERT INTO p9_solo_raid_progress(character_id,region_id,week_key,current_phase,"
              + "max_phases,status,fail_count,retry_count,updated_at) VALUES(?,?,?,1,?,'IN_PROGRESS',0,0,?)",
          characterId, key.regionId(), key.weekKey(), maxPhases, Instant.now().getEpochSecond());
      return new RunState(characterId, key.regionId(), key.weekKey(), 1, maxPhases,
          "IN_PROGRESS", 0, 0, false);
    });
  }

  private static RunState handleExistingRun(
      Connection conn, long characterId, NormalizedKey key, int maxPhases, RunState existing)
      throws SQLException {
    if ("CLEARED".equals(existing.status())) {
      throw new BusinessRejectionException("solo_raid_weekly_locked");
    }
    if ("IN_PROGRESS".equals(existing.status())) {
      if (existing.maxPhases() != maxPhases) {
        throw new BusinessRejectionException("solo_raid_phases_mismatch");
      }
      return existing;
    }
    if ("FAILED".equals(existing.status())) {
      if (existing.maxPhases() != maxPhases) {
        throw new BusinessRejectionException("solo_raid_phases_mismatch");
      }
      execSql(conn,
          "UPDATE p9_solo_raid_progress SET current_phase=1, status='IN_PROGRESS', "
              + "retry_count=0, updated_at=? WHERE character_id=? AND region_id=? AND week_key=?",
          Instant.now().getEpochSecond(), characterId, key.regionId(), key.weekKey());
      return new RunState(characterId, key.regionId(), key.weekKey(), 1, existing.maxPhases(),
          "IN_PROGRESS", existing.failCount(), 0, false);
    }
    throw new BusinessRejectionException("invalid_solo_raid_state");
  }

  public static RunState advancePhase(
      P12WaveStateDao dao, long characterId, String regionId, int expectedPhase, String weekKey) {
    return advancePhase(dao, characterId, regionId, expectedPhase, weekKey, List.of());
  }

  public static RunState advancePhase(
      P12WaveStateDao dao, long characterId, String regionId, int expectedPhase, String weekKey,
      List<ClearReward> clearRewards) {
    NormalizedKey key = requireKey(dao, characterId, regionId, weekKey);
    if (expectedPhase < 1) {
      throw new BusinessRejectionException("invalid_solo_raid_phase");
    }
    List<ClearReward> rewards = normalizeRewards(clearRewards);
    return dao.runAtomic(true, conn -> {
      ensureSoloRaidSchema(conn);
      if (hasWeeklyLock(conn, characterId, key.regionId(), key.weekKey())) {
        throw new BusinessRejectionException("solo_raid_weekly_locked");
      }
      RunState cur = loadRunState(conn, characterId, key.regionId(), key.weekKey());
      if (cur == null || !"IN_PROGRESS".equals(cur.status())) {
        throw new BusinessRejectionException("solo_raid_not_in_progress");
      }
      if (cur.currentPhase() != expectedPhase) {
        throw new BusinessRejectionException("solo_raid_phase_mismatch");
      }
      long now = Instant.now().getEpochSecond();
      boolean cleared = expectedPhase >= cur.maxPhases();
      int nextPhase = cleared ? cur.maxPhases() : expectedPhase + 1;
      String nextStatus = cleared ? "CLEARED" : "IN_PROGRESS";
      updateProgress(conn, characterId, key.regionId(), key.weekKey(), nextPhase, nextStatus,
          cur.failCount(), cur.retryCount(), now);
      if (cleared) {
        writeWeeklyLock(conn, characterId, key.regionId(), key.weekKey(), now);
        grantClearRewards(conn, characterId, rewards);
      }
      return new RunState(characterId, key.regionId(), key.weekKey(), nextPhase, cur.maxPhases(),
          nextStatus, cur.failCount(), cur.retryCount(), cleared);
    });
  }

  private static List<ClearReward> normalizeRewards(List<ClearReward> clearRewards) {
    if (clearRewards == null || clearRewards.isEmpty()) {
      return List.of();
    }
    for (ClearReward reward : clearRewards) {
      if (reward == null) {
        throw new BusinessRejectionException("invalid_solo_raid_reward");
      }
    }
    return List.copyOf(clearRewards);
  }

  private static void grantClearRewards(
      Connection conn, long characterId, List<ClearReward> rewards) throws SQLException {
    for (ClearReward reward : rewards) {
      try {
        RewardInventory.give(conn, characterId, reward.itemId(), reward.quantity());
      } catch (RewardInventory.Full full) {
        throw new BusinessRejectionException("solo_raid_inventory_full");
      } catch (IllegalArgumentException invalid) {
        throw new BusinessRejectionException("invalid_solo_raid_reward");
      } catch (SQLException | RuntimeException failure) {
        throw failure;
      } catch (Exception failure) {
        throw new SQLException("Solo raid reward inventory grant failed", failure);
      }
    }
  }

  public static RunState failPhase(
      P12WaveStateDao dao, long characterId, String regionId, String weekKey) {
    NormalizedKey key = requireKey(dao, characterId, regionId, weekKey);
    return dao.runAtomic(true, conn -> {
      ensureSoloRaidSchema(conn);
      if (hasWeeklyLock(conn, characterId, key.regionId(), key.weekKey())) {
        throw new BusinessRejectionException("solo_raid_weekly_locked");
      }
      RunState cur = loadRunState(conn, characterId, key.regionId(), key.weekKey());
      if (cur == null || !"IN_PROGRESS".equals(cur.status())) {
        throw new BusinessRejectionException("solo_raid_not_in_progress");
      }
      int nextFail = cur.failCount() + 1;
      updateProgress(conn, characterId, key.regionId(), key.weekKey(), cur.currentPhase(), "FAILED",
          nextFail, cur.retryCount(), Instant.now().getEpochSecond());
      return new RunState(characterId, key.regionId(), key.weekKey(), cur.currentPhase(), cur.maxPhases(),
          "FAILED", nextFail, cur.retryCount(), false);
    });
  }

  public static RunState retryPhase(
      P12WaveStateDao dao, long characterId, String regionId, String weekKey, int maxRetries) {
    NormalizedKey key = requireKey(dao, characterId, regionId, weekKey);
    int limit = maxRetries <= 0 ? DEFAULT_MAX_RETRIES : maxRetries;
    return dao.runAtomic(true, conn -> {
      ensureSoloRaidSchema(conn);
      if (hasWeeklyLock(conn, characterId, key.regionId(), key.weekKey())) {
        throw new BusinessRejectionException("solo_raid_weekly_locked");
      }
      RunState cur = loadRunState(conn, characterId, key.regionId(), key.weekKey());
      if (cur == null || !"FAILED".equals(cur.status())) {
        throw new BusinessRejectionException("solo_raid_not_failed");
      }
      if (cur.retryCount() >= limit) {
        throw new BusinessRejectionException("solo_raid_retry_limit_reached");
      }
      int nextRetry = cur.retryCount() + 1;
      updateProgress(conn, characterId, key.regionId(), key.weekKey(), cur.currentPhase(), "IN_PROGRESS",
          cur.failCount(), nextRetry, Instant.now().getEpochSecond());
      return new RunState(characterId, key.regionId(), key.weekKey(), cur.currentPhase(), cur.maxPhases(),
          "IN_PROGRESS", cur.failCount(), nextRetry, false);
    });
  }

  public static boolean isWeeklyLocked(
      P12WaveStateDao dao, long characterId, String regionId, String weekKey) {
    NormalizedKey key = tryNormalizeKey(dao, characterId, regionId, weekKey);
    if (key == null) {
      return false;
    }
    return runReadOnly(dao, conn ->
        hasWeeklyLock(conn, characterId, key.regionId(), key.weekKey()));
  }

  public static RunState queryRunState(
      P12WaveStateDao dao, long characterId, String regionId, String weekKey) {
    NormalizedKey key = tryNormalizeKey(dao, characterId, regionId, weekKey);
    if (key == null) {
      return null;
    }
    return runReadOnly(dao, conn ->
        tableExists(conn, "p9_solo_raid_progress")
            ? loadRunState(conn, characterId, key.regionId(), key.weekKey())
            : null);
  }

  private static <T> T runReadOnly(P12WaveStateDao dao, P12WaveStateDao.SqlWriteWork<T> work) {
    if (dao.usesBatchEngine()) {
      return dao.runRead(work);
    }
    try (Connection conn = dao.database().open()) {
      return work.execute(conn);
    } catch (SQLException failure) {
      throw new IllegalStateException("Solo raid read failed", failure);
    }
  }

  public static String normalizeRegionId(String regionId) {
    if (regionId == null) {
      return null;
    }
    String trimmed = regionId.trim();
    if (trimmed.isEmpty()) {
      return null;
    }
    RegionSpec authoritative = resolveAuthoritativeRegionSpec(trimmed);
    return authoritative != null ? authoritative.regionId() : trimmed;
  }

  public static String normalizeWeekKey(String weekKey) {
    if (weekKey == null) {
      return null;
    }
    String trimmed = weekKey.trim();
    var matcher = WEEK_KEY_PATTERN.matcher(trimmed);
    if (!matcher.matches()) {
      return null;
    }
    int year = Integer.parseInt(matcher.group(1));
    int week = Integer.parseInt(matcher.group(2));
    int maxWeek = LocalDate.of(year, 12, 28).get(WeekFields.ISO.weekOfWeekBasedYear());
    return week <= maxWeek ? trimmed : null;
  }

  private static NormalizedKey tryNormalizeKey(
      P12WaveStateDao dao, long characterId, String regionId, String weekKey) {
    if (dao == null || characterId <= 0) {
      return null;
    }
    String normalizedRegion = normalizeRegionId(regionId);
    String normalizedWeek = normalizeWeekKey(weekKey);
    if (normalizedRegion == null || normalizedWeek == null) {
      return null;
    }
    return new NormalizedKey(normalizedRegion, normalizedWeek);
  }

  private static NormalizedKey requireKey(
      P12WaveStateDao dao, long characterId, String regionId, String weekKey) {
    NormalizedKey key = tryNormalizeKey(dao, characterId, regionId, weekKey);
    if (key == null) {
      throw new BusinessRejectionException("invalid_solo_raid_key");
    }
    return key;
  }

  private static void ensureSoloRaidSchema(Connection conn) throws SQLException {
    try (Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE IF NOT EXISTS p9_solo_raid_progress ("
              + "character_id INTEGER NOT NULL, region_id TEXT NOT NULL, week_key TEXT NOT NULL, "
              + "current_phase INTEGER NOT NULL, max_phases INTEGER NOT NULL, "
              + "status TEXT NOT NULL CHECK(status IN ('IN_PROGRESS','FAILED','CLEARED')), "
              + "fail_count INTEGER NOT NULL DEFAULT 0, retry_count INTEGER NOT NULL DEFAULT 0, "
              + "updated_at INTEGER NOT NULL, PRIMARY KEY (character_id, region_id, week_key))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS p9_solo_raid_weekly_lock ("
              + "character_id INTEGER NOT NULL, region_id TEXT NOT NULL, week_key TEXT NOT NULL, "
              + "cleared_at INTEGER NOT NULL, PRIMARY KEY (character_id, region_id, week_key))");
    }
  }

  private static void execSql(Connection conn, String sql, Object... args) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      ps.executeUpdate();
    }
  }

  private static boolean existsRow(Connection conn, String sql, Object... args) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() && rs.getInt(1) > 0;
      }
    }
  }

  private static boolean tableExists(Connection conn, String tableName) throws SQLException {
    return existsRow(conn, "SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name=?", tableName);
  }

  private static void writeWeeklyLock(
      Connection conn, long characterId, String regionId, String weekKey, long nowSeconds)
      throws SQLException {
    execSql(conn,
        "INSERT OR IGNORE INTO p9_solo_raid_weekly_lock(character_id,region_id,week_key,cleared_at) VALUES(?,?,?,?)",
        characterId, regionId, weekKey, nowSeconds);
    try (Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE IF NOT EXISTS raid_weekly_lockout ("
              + "character_id INTEGER NOT NULL, region_id TEXT NOT NULL, week_key TEXT NOT NULL, "
              + "clear_count INTEGER NOT NULL DEFAULT 0, last_raid_serial INTEGER NOT NULL DEFAULT 0, "
              + "cleared_at INTEGER NOT NULL, PRIMARY KEY (character_id, region_id, week_key))");
    }
    execSql(conn,
        "INSERT INTO raid_weekly_lockout(character_id,region_id,week_key,clear_count,"
            + "last_raid_serial,cleared_at) VALUES(?,?,?,1,0,?) "
            + "ON CONFLICT(character_id,region_id,week_key) DO UPDATE SET "
            + "clear_count=MAX(clear_count, 1), cleared_at=excluded.cleared_at",
        characterId, regionId, weekKey, nowSeconds * 1000L);
  }

  private static boolean hasWeeklyLock(
      Connection conn, long characterId, String regionId, String weekKey) throws SQLException {
    if (tableExists(conn, "p9_solo_raid_weekly_lock")
        && existsRow(conn,
            "SELECT COUNT(*) FROM p9_solo_raid_weekly_lock "
                + "WHERE character_id=? AND LOWER(region_id)=LOWER(?) AND week_key=?",
            characterId, regionId, weekKey)) {
      return true;
    }
    return tableExists(conn, "raid_weekly_lockout")
        && existsRow(conn,
            "SELECT COUNT(*) FROM raid_weekly_lockout "
                + "WHERE character_id=? AND LOWER(region_id)=LOWER(?) AND week_key=? AND clear_count > 0",
            characterId, regionId, weekKey);
  }

  private static void updateProgress(
      Connection conn, long characterId, String regionId, String weekKey,
      int phase, String status, int failCount, int retryCount, long now) throws SQLException {
    execSql(conn,
        "UPDATE p9_solo_raid_progress SET current_phase=?,status=?,fail_count=?,retry_count=?,"
            + "updated_at=? WHERE character_id=? AND region_id=? AND week_key=?",
        phase, status, failCount, retryCount, now, characterId, regionId, weekKey);
  }

  private static RunState loadRunState(
      Connection conn, long characterId, String regionId, String weekKey) throws SQLException {
    String sql =
        "SELECT current_phase,max_phases,status,fail_count,retry_count "
            + "FROM p9_solo_raid_progress WHERE character_id=? AND region_id=? AND week_key=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      ps.setString(2, regionId);
      ps.setString(3, weekKey);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        return new RunState(
            characterId, regionId, weekKey, rs.getInt(1), rs.getInt(2),
            rs.getString(3), rs.getInt(4), rs.getInt(5),
            hasWeeklyLock(conn, characterId, regionId, weekKey));
      }
    }
  }
}
