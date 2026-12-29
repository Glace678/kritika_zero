// 【模块职责】给单人档的终局模式计算入口限制及进度周期。
// 【上游入口与下游输出】读原 Raid、ParallelMaze 等目录，输出 CatalogSummary 与 EntryDecision。
// 【线程模型与不变量】配置随资源根缓存，策略结果不承诺真实关卡已开启。
// 【安全修改指南（供人类与轻量 AI 阅读）】改组队或周期条件先证明原目录和模式支持，测试关闭单人档。

package org.jfzr.feature;

import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.DayOfWeek;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import org.jfzr.balance.SingleplayerBalanceProfile;
import org.jfzr.data.Database;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.xml.sax.InputSource;

/**
 * Single-player endgame entry & progression authority for Raid, ParallelMaze, WorldBoss, and
 * PetExploration. In solo-rebalance mode, lifts multiplayer party-size and real-time server
 * schedule gates while preserving configurable daily/weekly tracking and solo scaling.
 */
public final class SoloEndgamePolicy {
  private static final Logger log = LoggerFactory.getLogger(SoloEndgamePolicy.class);

  public enum Mode {
    RAID,
    PARALLEL_MAZE,
    WORLD_BOSS,
    PET_EXPLORATION
  }

  public record CatalogSummary(
      Map<String, Integer> raidGroupLimits,
      int raidRegions,
      int parallelMazeCandidates,
      int parallelMazeClearLimitMin,
      boolean worldBossEnabled,
      int petExplorationRepeatFactor,
      int petStorageMaxCount) {}

  public record EntryDecision(
      boolean allowed,
      String reason,
      int usedRuns,
      int maxSoloRuns,
      double hpScale,
      double attackScale,
      double extraGoldScale,
      String resetPeriod) {}

  private static final Map<Path, CatalogSummary> CACHE = new ConcurrentHashMap<>();

  private SoloEndgamePolicy() {}

  public static CatalogSummary catalog(String resourceRoot) {
    if (resourceRoot == null || resourceRoot.isBlank()) {
      return new CatalogSummary(Map.of(), 0, 0, 3, false, 10, 50);
    }
    return CACHE.computeIfAbsent(
        Path.of(resourceRoot).toAbsolutePath().normalize(), SoloEndgamePolicy::loadCatalog);
  }

  private static org.w3c.dom.Document parseXml(DocumentBuilderFactory dbf, Path path)
      throws Exception {
    byte[] raw = Files.readAllBytes(path);
    String text;
    if (raw.length >= 2 && (raw[0] & 0xFF) == 0xFF && (raw[1] & 0xFF) == 0xFE) {
      text = new String(raw, 2, raw.length - 2, StandardCharsets.UTF_16LE);
    } else if (raw.length >= 2 && (raw[0] & 0xFF) == 0xFE && (raw[1] & 0xFF) == 0xFF) {
      text = new String(raw, 2, raw.length - 2, StandardCharsets.UTF_16BE);
    } else if (raw.length >= 3
        && (raw[0] & 0xFF) == 0xEF
        && (raw[1] & 0xFF) == 0xBB
        && (raw[2] & 0xFF) == 0xBF) {
      text = new String(raw, 3, raw.length - 3, StandardCharsets.UTF_8);
    } else {
      text = new String(raw, StandardCharsets.UTF_8);
    }
    int lt = text.indexOf('<');
    if (lt > 0) {
      text = text.substring(lt);
    }

    return dbf.newDocumentBuilder().parse(new InputSource(new StringReader(text)));
  }

  private record RaidLimitCatalog(Map<String, Integer> limits, int regions) {}

  private static void readEntranceLimitRows(Node group, Map<String, Integer> raidLimits) {
    for (Node node = group.getFirstChild(); node != null; node = node.getNextSibling()) {
      if (!(node instanceof Element element) || !"item".equals(element.getTagName())) {
        continue;
      }

      String currentChildAttr = childAttr(element, "key");
      String localChildAttr = childAttr(element, "value");
      if (currentChildAttr != null && localChildAttr != null) {
        raidLimits.put(currentChildAttr, Integer.parseInt(localChildAttr.trim()));
      }
    }
  }

  private static int directItemCount(Node section) {
    int raidRegions = 0;
    for (Node currentNode = section.getFirstChild();
        currentNode != null;
        currentNode = currentNode.getNextSibling()) {
      if (currentNode instanceof Element currentElement
          && "item".equals(currentElement.getTagName())) {
        raidRegions++;
      }
    }
    return raidRegions;
  }

  private static RaidLimitCatalog loadRaidEntranceLimits(Path dbDir, DocumentBuilderFactory dbf) {
    Map<String, Integer> raidLimits = new LinkedHashMap<>();
    int raidRegions = 0;
    Path raidPath = dbDir.resolve("RaidInfo_CN.xml");
    if (Files.isRegularFile(raidPath)) {
      try {
        var doc = parseXml(dbf, raidPath);
        var grpNodes = doc.getElementsByTagName("MaxEntranceGroupCountList");
        if (grpNodes.getLength() > 0) {
          readEntranceLimitRows(grpNodes.item(0), raidLimits);
        }
        var regNodes = doc.getElementsByTagName("RegionInfos");
        if (regNodes.getLength() > 0) {
          raidRegions = directItemCount(regNodes.item(0));
        }
      } catch (Exception ex) {
        log.warn("[endgame] RaidInfo_CN parse warning: {}", ex.getMessage());
      }
    }
    return new RaidLimitCatalog(raidLimits, raidRegions);
  }

  private record MazeLimits(int candidates, int minutes) {}

  private static MazeLimits loadMazeLimits(Path dbDir, DocumentBuilderFactory dbf) {
    int mazeCandidates = 0;
    int mazeLimitMin = 3;
    Path mazePath = dbDir.resolve("ParallelMazeInfo.xml");
    if (Files.isRegularFile(mazePath)) {
      try {
        var doc = parseXml(dbf, mazePath);
        var lim = doc.getElementsByTagName("StageClearLimitMinutes");
        if (lim.getLength() > 0 && lim.item(0) instanceof Element localElement) {
          mazeLimitMin = Math.max(1, Integer.parseInt(localElement.getAttribute("value").trim()));
        }
        var cands = doc.getElementsByTagName("CandidateStageInfos");
        if (cands.getLength() > 0) {
          mazeCandidates = directItemCount(cands.item(0));
        }
      } catch (Exception ex) {
        log.warn("[endgame] ParallelMazeInfo parse warning: {}", ex.getMessage());
      }
    }
    return new MazeLimits(mazeCandidates, mazeLimitMin);
  }

  private static CatalogSummary loadCatalog(Path root) {
    Path dbDir = root.resolve("Common/Database");
    DocumentBuilderFactory dbf = DocumentBuilderFactory.newInstance();
    try {
      dbf.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
      dbf.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
      dbf.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
    } catch (javax.xml.parsers.ParserConfigurationException | IllegalArgumentException unsupported) {
      throw new IllegalStateException("Cannot configure the local catalog XML reader", unsupported);
    }

    var raid = loadRaidEntranceLimits(dbDir, dbf);
    var raidLimits = raid.limits();
    int raidRegions = raid.regions();
    var maze = loadMazeLimits(dbDir, dbf);
    int mazeCandidates = maze.candidates(), mazeLimitMin = maze.minutes();
    boolean wbEnabled = false;
    Path wbPath = dbDir.resolve("WorldBossInfo_CN.xml");
    if (Files.isRegularFile(wbPath)) {
      try {
        var doc = parseXml(dbf, wbPath);
        var en = doc.getElementsByTagName("Enable");
        if (en.getLength() > 0 && en.item(0) instanceof Element element3) {
          wbEnabled = Boolean.parseBoolean(element3.getAttribute("value").trim());
        }
      } catch (Exception ex) {
        log.warn("[endgame] WorldBossInfo_CN parse warning: {}", ex.getMessage());
      }
    }

    int petRepeat = 10;
    int petStorage = 50;
    Path petPath = dbDir.resolve("PetExplorationInfo.xml");
    if (Files.isRegularFile(petPath)) {
      try {
        var doc = parseXml(dbf, petPath);
        var rep = doc.getElementsByTagName("RepeatFactor");
        if (rep.getLength() > 0 && rep.item(0) instanceof Element element4) {
          petRepeat = Math.max(1, Integer.parseInt(element4.getAttribute("value").trim()));
        }
        var sto = doc.getElementsByTagName("PetStorageMaxCount");
        if (sto.getLength() > 0 && sto.item(0) instanceof Element element5) {
          petStorage = Math.max(1, Integer.parseInt(element5.getAttribute("value").trim()));
        }
      } catch (Exception ex) {
        log.warn("[endgame] PetExplorationInfo parse warning: {}", ex.getMessage());
      }
    }

    return new CatalogSummary(
        Collections.unmodifiableMap(raidLimits),
        raidRegions,
        mazeCandidates,
        mazeLimitMin,
        wbEnabled,
        petRepeat,
        petStorage);
  }

  private static String childAttr(Element parent, String tag) {
    for (Node node = parent.getFirstChild(); node != null; node = node.getNextSibling()) {
      if (node instanceof Element element && tag.equals(element.getTagName())) {
        return element.getAttribute("value");
      }
    }
    return null;
  }

  public static String currentPeriod(Mode mode) {
    var day = DailyGrants.businessDay();
    return mode == Mode.RAID ? "W:" + day.with(DayOfWeek.MONDAY) : "D:" + day;
  }

  public static int maxSoloRuns(Mode mode) {
    return switch (mode) {
      case RAID -> Integer.getInteger("singleplayer.rebalance.phase4.raid.weekly-limit", 14);
      case PARALLEL_MAZE ->
          Integer.getInteger("singleplayer.rebalance.phase4.maze.daily-limit", 10);
      case WORLD_BOSS ->
          Integer.getInteger("singleplayer.rebalance.phase4.worldboss.daily-limit", 5);
      case PET_EXPLORATION ->
          Integer.getInteger("singleplayer.rebalance.phase4.petexplore.daily-limit", 10);
    };
  }

  public static Mode modeForStage(String stageId, String mazeStageId) {
    if (stageId == null || stageId.isBlank()) {
      return null;
    }
    if (mazeStageId != null && mazeStageId.equals(stageId)) {
      return Mode.PARALLEL_MAZE;
    }
    String lower = stageId.toLowerCase(java.util.Locale.ROOT);
    if (lower.contains("parallelmaze")) {
      return Mode.PARALLEL_MAZE;
    }
    if (lower.contains("worldboss")) {
      return Mode.WORLD_BOSS;
    }
    return (lower.startsWith("raid_") || lower.contains("raid")) ? Mode.RAID : null;
  }

  /** Evaluates and atomically reserves one solo endgame run inside the caller's active WriteTxn. */
  public static EntryDecision reserveEntry(
      Connection connection, Database db, String resourceRoot,
      long characterId, Mode mode, String contentId) throws SQLException {
    EntryDecision precheck = precheckEntry(db, resourceRoot, characterId, mode, contentId);
    if (precheck != null) {
      return precheck;
    }
    String period = currentPeriod(mode);
    int limit = maxSoloRuns(mode);
    SingleplayerBalanceProfile profile = SingleplayerBalanceProfile.resolve(db.solo());
    String diffKey = mode == Mode.RAID || mode == Mode.WORLD_BOSS ? "HERO" : "HELL";
    if (limit <= 0) {
      return decision(false, "SOLO_PERIOD_LIMIT_REACHED", 0, limit, profile, diffKey, period);
    }
    String sql =
        "INSERT INTO p4_solo_endgame_progress(character_id,mode,content_id,period,clear_count) "
            + "VALUES(?,?,?,?,1) ON CONFLICT(character_id,mode,content_id,period) DO UPDATE "
            + "SET clear_count=clear_count+1, updated_at=CURRENT_TIMESTAMP "
            + "WHERE p4_solo_endgame_progress.clear_count<?";
    int affected;
    try (PreparedStatement up = connection.prepareStatement(sql)) {
      up.setLong(1, characterId);
      up.setString(2, mode.name());
      up.setString(3, contentId);
      up.setString(4, period);
      up.setInt(5, limit);
      affected = up.executeUpdate();
    }
    int used = usedRuns(connection, characterId, mode, contentId, period);
    boolean allowed = affected == 1;
    return decision(allowed, allowed ? "SOLO_AUTHORIZED" : "SOLO_PERIOD_LIMIT_REACHED",
        used, limit, profile, diffKey, period);
  }

  private static EntryDecision precheckEntry(
      Database db, String resourceRoot, long characterId, Mode mode, String contentId) {
    if (characterId <= 0 || mode == null || contentId == null || contentId.isBlank()) {
      return new EntryDecision(false, "INVALID_REQUEST", 0, 0, 1.0, 1.0, 1.0, "");
    }
    if (!db.solo().enabled()) {
      return new EntryDecision(false, "SOLO_ENDGAME_DISABLED_IN_VANILLA", 0, 0, 1.0, 1.0, 1.0, "");
    }
    CatalogSummary cat = catalog(resourceRoot);
    if (mode == Mode.RAID && cat.raidRegions() == 0) {
      return new EntryDecision(false, "RAID_CATALOG_UNAVAILABLE", 0, 0, 1.0, 1.0, 1.0, "");
    }
    if (mode == Mode.PARALLEL_MAZE && cat.parallelMazeCandidates() == 0) {
      return new EntryDecision(false, "MAZE_CATALOG_UNAVAILABLE", 0, 0, 1.0, 1.0, 1.0, "");
    }
    return null;
  }

  private static EntryDecision decision(
      boolean allowed, String reason, int used, int limit,
      SingleplayerBalanceProfile profile, String diffKey, String period) {
    return new EntryDecision(allowed, reason, used, limit,
        profile.difficultyHpRate(diffKey), profile.difficultyAttackRate(diffKey),
        profile.difficultyExtraGoldRate(diffKey), period);
  }

  /**
   * Evaluates solo entry eligibility; lifts multiplayer party/schedule gates when solo mode is
   * enabled.
   */
  public static EntryDecision evaluateEntry(
      Database db, String resourceRoot, long characterId, Mode mode, String contentId) {
    EntryDecision precheck = precheckEntry(db, resourceRoot, characterId, mode, contentId);
    if (precheck != null) {
      return precheck;
    }
    String period = currentPeriod(mode);
    int limit = maxSoloRuns(mode);
    int used = usedRuns(db, characterId, mode, contentId, period);
    SingleplayerBalanceProfile profile = SingleplayerBalanceProfile.resolve(db.solo());
    String diffKey = mode == Mode.RAID || mode == Mode.WORLD_BOSS ? "HERO" : "HELL";
    if (used >= limit) {
      return decision(false, "SOLO_PERIOD_LIMIT_REACHED", used, limit, profile, diffKey, period);
    }
    return decision(true, "SOLO_AUTHORIZED", used, limit, profile, diffKey, period);
  }

  public static int usedRuns(
      Database db, long characterId, Mode mode, String contentId, String period) {
    try (Connection connection = db.open()) {
      return usedRuns(connection, characterId, mode, contentId, period);
    } catch (SQLException ex) {
      log.error(
          "[endgame] Failed to query solo endgame progress: characterId={} mode={} contentId={}"
              + " period={}",
          characterId,
          mode,
          contentId,
          period,
          ex);
      throw new IllegalStateException("Query solo endgame progress failed", ex);
    }
  }

  static int usedRuns(
      Connection connection, long characterId, Mode mode, String contentId, String period)
      throws SQLException {
    try (PreparedStatement ps =
        connection.prepareStatement(
            "SELECT clear_count FROM p4_solo_endgame_progress WHERE character_id=? AND mode=?"
                + " AND content_id=? AND period=?")) {
      ps.setLong(1, characterId);
      ps.setString(2, mode.name());
      ps.setString(3, contentId);
      ps.setString(4, period);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  /** Atomically records one solo endgame completion (idempotent by runId). */
  public static int recordCompletion(
      Database db, long characterId, Mode mode, String contentId, String runId) {
    String period = currentPeriod(mode);
    try (Connection connection = db.open();
        WriteTxn tx = new WriteTxn(connection)) {
      try (PreparedStatement ev =
          connection.prepareStatement(
              "INSERT OR IGNORE INTO p4_daily_evidence(owner,event_id) VALUES(?,?)")) {
        ev.setLong(1, characterId);
        ev.setString(2, "endgame:" + mode.name() + ":" + contentId + ":" + runId);
        if (ev.executeUpdate() == 0) {
          tx.commit();
          return usedRuns(db, characterId, mode, contentId, period);
        }
      }
      try (PreparedStatement up =
          connection.prepareStatement(
              "INSERT INTO"
                  + " p4_solo_endgame_progress(character_id,mode,content_id,period,clear_count)"
                  + " VALUES(?,?,?,?,1) ON CONFLICT(character_id,mode,content_id,period) DO UPDATE"
                  + " SET clear_count=clear_count+1, updated_at=CURRENT_TIMESTAMP")) {
        up.setLong(1, characterId);
        up.setString(2, mode.name());
        up.setString(3, contentId);
        up.setString(4, period);
        up.executeUpdate();
      }
      int count;
      try (PreparedStatement findP =
          connection.prepareStatement(
              "SELECT clear_count FROM p4_solo_endgame_progress WHERE character_id=? AND mode=? AND"
                  + " content_id=? AND period=?")) {
        findP.setLong(1, characterId);
        findP.setString(2, mode.name());
        findP.setString(3, contentId);
        findP.setString(4, period);
        try (ResultSet rs = findP.executeQuery()) {
          count = rs.next() ? rs.getInt(1) : 1;
        }
      }
      tx.commit();
      return count;
    } catch (SQLException ex) {
      throw new IllegalStateException("Record solo endgame completion failed", ex);
    }
  }
}
