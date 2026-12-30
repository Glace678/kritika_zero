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
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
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

  private static final Map<Path, Map<String, RegionMetadata>> REGION_CACHE =
      new java.util.concurrent.ConcurrentHashMap<>();

  private static volatile Path defaultResourceRoot;

  public static void setDefaultResourceRoot(Path root) {
    defaultResourceRoot = root == null ? null : root.toAbsolutePath().normalize();
  }

  public static Map<String, Rule> catalog(Path root) {
    return CACHE.computeIfAbsent(root.toAbsolutePath().normalize(), SoloRaidDirector::parse);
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
    Path root = defaultResourceRoot;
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

  private static Map<String, Rule> parse(Path root) {
    Path file = root.resolve("Common/Database/RaidInfo_CN.xml");
    if (!Files.isRegularFile(file)) {
      return Map.of();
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
      var doc = factory.newDocumentBuilder().parse(source);
      var map = new LinkedHashMap<String, Rule>();
      var lists = doc.getElementsByTagName("StageInfos");
      for (int i = 0; i < lists.getLength(); ++i) {
        add((Element) lists.item(i), map);
      }

      return Map.copyOf(map);
    } catch (Exception ex) {
      throw new IllegalArgumentException("Malformed raid rules", ex);
    }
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

  public static final int DEFAULT_MAX_RETRIES = 3;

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

  public static String weekKey(Instant instant) {
    Instant target = instant == null ? Instant.now() : instant;
    var date = target.atZone(ZoneOffset.UTC).toLocalDate();
    int year = date.get(WeekFields.ISO.weekBasedYear());
    int week = date.get(WeekFields.ISO.weekOfWeekBasedYear());
    return String.format("%d-W%02d", year, week);
  }

  public static RunState startRun(
      P12WaveStateDao dao, long characterId, String regionId, int maxPhases, String weekKey) {
    NormalizedKey key = requireKey(dao, characterId, regionId, weekKey);
    if (maxPhases < 1 || maxPhases > 16) {
      throw new BusinessRejectionException("invalid_solo_raid_phases");
    }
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
      execSql(conn,
          "UPDATE p9_solo_raid_progress SET current_phase=1, max_phases=?, status='IN_PROGRESS', "
              + "retry_count=0, updated_at=? WHERE character_id=? AND region_id=? AND week_key=?",
          maxPhases, Instant.now().getEpochSecond(), characterId, key.regionId(), key.weekKey());
      return new RunState(characterId, key.regionId(), key.weekKey(), 1, maxPhases,
          "IN_PROGRESS", existing.failCount(), 0, false);
    }
    throw new BusinessRejectionException("invalid_solo_raid_state");
  }

  public static RunState advancePhase(
      P12WaveStateDao dao, long characterId, String regionId, int expectedPhase, String weekKey) {
    NormalizedKey key = requireKey(dao, characterId, regionId, weekKey);
    if (expectedPhase < 1) {
      throw new BusinessRejectionException("invalid_solo_raid_phase");
    }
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
        execSql(conn,
            "INSERT OR IGNORE INTO p9_solo_raid_weekly_lock(character_id,region_id,week_key,cleared_at) VALUES(?,?,?,?)",
            characterId, key.regionId(), key.weekKey(), now);
      }
      return new RunState(characterId, key.regionId(), key.weekKey(), nextPhase, cur.maxPhases(),
          nextStatus, cur.failCount(), cur.retryCount(), cleared);
    });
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
    return dao.runAtomic(false, conn ->
        tableExists(conn, "p9_solo_raid_weekly_lock")
            && hasWeeklyLock(conn, characterId, key.regionId(), key.weekKey()));
  }

  public static RunState queryRunState(
      P12WaveStateDao dao, long characterId, String regionId, String weekKey) {
    NormalizedKey key = tryNormalizeKey(dao, characterId, regionId, weekKey);
    if (key == null) {
      return null;
    }
    return dao.runAtomic(false, conn ->
        tableExists(conn, "p9_solo_raid_progress")
            ? loadRunState(conn, characterId, key.regionId(), key.weekKey())
            : null);
  }

  private static String normalizeRegionId(String regionId) {
    if (regionId == null) {
      return null;
    }
    String trimmed = regionId.trim();
    return trimmed.isEmpty() ? null : trimmed;
  }

  private static String normalizeWeekKey(String weekKey) {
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

  private static boolean hasWeeklyLock(
      Connection conn, long characterId, String regionId, String weekKey) throws SQLException {
    return tableExists(conn, "p9_solo_raid_weekly_lock")
        && existsRow(conn,
            "SELECT COUNT(*) FROM p9_solo_raid_weekly_lock WHERE character_id=? AND region_id=? AND week_key=?",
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
