package org.jfzr.feature;

import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import org.xml.sax.InputSource;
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

/**
 * Single-player endgame entry & progression authority for Raid, ParallelMaze, WorldBoss,
 * and PetExploration. In solo-rebalance mode, lifts multiplayer party-size and real-time
 * server schedule gates while preserving configurable daily/weekly tracking and solo scaling.
 */
public final class SoloEndgamePolicy {
  private static final Logger log = LoggerFactory.getLogger(SoloEndgamePolicy.class);

  public enum Mode { RAID, PARALLEL_MAZE, WORLD_BOSS, PET_EXPLORATION }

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
    return CACHE.computeIfAbsent(Path.of(resourceRoot).toAbsolutePath().normalize(), SoloEndgamePolicy::loadCatalog);
  }

  private static org.w3c.dom.Document parseXml(DocumentBuilderFactory dbf, Path path) throws Exception {
    byte[] raw = Files.readAllBytes(path);
    String text;
    if (raw.length >= 2 && (raw[0] & 0xFF) == 0xFF && (raw[1] & 0xFF) == 0xFE) {
      text = new String(raw, 2, raw.length - 2, StandardCharsets.UTF_16LE);
    } else if (raw.length >= 2 && (raw[0] & 0xFF) == 0xFE && (raw[1] & 0xFF) == 0xFF) {
      text = new String(raw, 2, raw.length - 2, StandardCharsets.UTF_16BE);
    } else if (raw.length >= 3 && (raw[0] & 0xFF) == 0xEF && (raw[1] & 0xFF) == 0xBB && (raw[2] & 0xFF) == 0xBF) {
      text = new String(raw, 3, raw.length - 3, StandardCharsets.UTF_8);
    } else {
      text = new String(raw, StandardCharsets.UTF_8);
    }
    int lt = text.indexOf('<');
    if (lt > 0) text = text.substring(lt);
    return dbf.newDocumentBuilder().parse(new InputSource(new StringReader(text)));
  }

  private static CatalogSummary loadCatalog(Path root) {
    Path dbDir = root.resolve("Common/Database");
    DocumentBuilderFactory dbf = DocumentBuilderFactory.newInstance();
    try {
      dbf.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
      dbf.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
      dbf.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
    } catch (Exception ignored) {}

    Map<String, Integer> raidLimits = new LinkedHashMap<>();
    int raidRegions = 0;
    Path raidPath = dbDir.resolve("RaidInfo_CN.xml");
    if (Files.isRegularFile(raidPath)) {
      try {
        var doc = parseXml(dbf, raidPath);
        var grpNodes = doc.getElementsByTagName("MaxEntranceGroupCountList");
        if (grpNodes.getLength() > 0) {
          for (Node n = grpNodes.item(0).getFirstChild(); n != null; n = n.getNextSibling()) {
            if (!(n instanceof Element e) || !"item".equals(e.getTagName())) continue;
            String k = childAttr(e, "key");
            String v = childAttr(e, "value");
            if (k != null && v != null) raidLimits.put(k, Integer.parseInt(v.trim()));
          }
        }
        var regNodes = doc.getElementsByTagName("RegionInfos");
        if (regNodes.getLength() > 0) {
          for (Node n = regNodes.item(0).getFirstChild(); n != null; n = n.getNextSibling()) {
            if (n instanceof Element e && "item".equals(e.getTagName())) raidRegions++;
          }
        }
      } catch (Exception ex) {
        log.warn("[endgame] RaidInfo_CN parse warning: {}", ex.getMessage());
      }
    }

    int mazeCandidates = 0;
    int mazeLimitMin = 3;
    Path mazePath = dbDir.resolve("ParallelMazeInfo.xml");
    if (Files.isRegularFile(mazePath)) {
      try {
        var doc = parseXml(dbf, mazePath);
        var lim = doc.getElementsByTagName("StageClearLimitMinutes");
        if (lim.getLength() > 0 && lim.item(0) instanceof Element e) {
          mazeLimitMin = Math.max(1, Integer.parseInt(e.getAttribute("value").trim()));
        }
        var cands = doc.getElementsByTagName("CandidateStageInfos");
        if (cands.getLength() > 0) {
          for (Node n = cands.item(0).getFirstChild(); n != null; n = n.getNextSibling()) {
            if (n instanceof Element e && "item".equals(e.getTagName())) mazeCandidates++;
          }
        }
      } catch (Exception ex) {
        log.warn("[endgame] ParallelMazeInfo parse warning: {}", ex.getMessage());
      }
    }

    boolean wbEnabled = false;
    Path wbPath = dbDir.resolve("WorldBossInfo_CN.xml");
    if (Files.isRegularFile(wbPath)) {
      try {
        var doc = parseXml(dbf, wbPath);
        var en = doc.getElementsByTagName("Enable");
        if (en.getLength() > 0 && en.item(0) instanceof Element e) {
          wbEnabled = Boolean.parseBoolean(e.getAttribute("value").trim());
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
        if (rep.getLength() > 0 && rep.item(0) instanceof Element e) {
          petRepeat = Math.max(1, Integer.parseInt(e.getAttribute("value").trim()));
        }
        var sto = doc.getElementsByTagName("PetStorageMaxCount");
        if (sto.getLength() > 0 && sto.item(0) instanceof Element e) {
          petStorage = Math.max(1, Integer.parseInt(e.getAttribute("value").trim()));
        }
      } catch (Exception ex) {
        log.warn("[endgame] PetExplorationInfo parse warning: {}", ex.getMessage());
      }
    }

    return new CatalogSummary(Collections.unmodifiableMap(raidLimits), raidRegions, mazeCandidates, mazeLimitMin,
        wbEnabled, petRepeat, petStorage);
  }

  private static String childAttr(Element parent, String tag) {
    for (Node n = parent.getFirstChild(); n != null; n = n.getNextSibling()) {
      if (n instanceof Element e && tag.equals(e.getTagName())) return e.getAttribute("value");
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
      case PARALLEL_MAZE -> Integer.getInteger("singleplayer.rebalance.phase4.maze.daily-limit", 10);
      case WORLD_BOSS -> Integer.getInteger("singleplayer.rebalance.phase4.worldboss.daily-limit", 5);
      case PET_EXPLORATION -> Integer.getInteger("singleplayer.rebalance.phase4.petexplore.daily-limit", 10);
    };
  }

  /** Evaluates solo entry eligibility; lifts multiplayer party/schedule gates when solo mode is enabled. */
  public static EntryDecision evaluateEntry(Database db, String resourceRoot, long characterId, Mode mode, String contentId) {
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
    String period = currentPeriod(mode);
    int limit = maxSoloRuns(mode);
    int used = usedRuns(db, characterId, mode, contentId, period);
    SingleplayerBalanceProfile profile = SingleplayerBalanceProfile.resolve(db.solo());
    String diffKey = mode == Mode.RAID || mode == Mode.WORLD_BOSS ? "HERO" : "HELL";
    if (used >= limit) {
      return new EntryDecision(false, "SOLO_PERIOD_LIMIT_REACHED", used, limit,
          profile.difficultyHpRate(diffKey), profile.difficultyAttackRate(diffKey),
          profile.difficultyExtraGoldRate(diffKey), period);
    }
    return new EntryDecision(true, "SOLO_AUTHORIZED", used, limit,
        profile.difficultyHpRate(diffKey), profile.difficultyAttackRate(diffKey),
        profile.difficultyExtraGoldRate(diffKey), period);
  }

  public static int usedRuns(Database db, long characterId, Mode mode, String contentId, String period) {
    try (Connection c = db.open();
         PreparedStatement ps = c.prepareStatement(
             "SELECT clear_count FROM p4_solo_endgame_progress WHERE character_id=? AND mode=? AND content_id=? AND period=?")) {
      ps.setLong(1, characterId);
      ps.setString(2, mode.name());
      ps.setString(3, contentId);
      ps.setString(4, period);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    } catch (SQLException ex) {
      return 0;
    }
  }

  /** Atomically records one solo endgame completion (idempotent by runId). */
  public static int recordCompletion(Database db, long characterId, Mode mode, String contentId, String runId) {
    String period = currentPeriod(mode);
    try (Connection c = db.open(); WriteTxn tx = new WriteTxn(c)) {
      try (PreparedStatement ev = c.prepareStatement(
          "INSERT OR IGNORE INTO p4_daily_evidence(owner,event_id) VALUES(?,?)")) {
        ev.setLong(1, characterId);
        ev.setString(2, "endgame:" + mode.name() + ":" + contentId + ":" + runId);
        if (ev.executeUpdate() == 0) {
          tx.commit();
          return usedRuns(db, characterId, mode, contentId, period);
        }
      }
      try (PreparedStatement up = c.prepareStatement(
          "INSERT INTO p4_solo_endgame_progress(character_id,mode,content_id,period,clear_count) VALUES(?,?,?,?,1) "
              + "ON CONFLICT(character_id,mode,content_id,period) DO UPDATE SET clear_count=clear_count+1, updated_at=CURRENT_TIMESTAMP")) {
        up.setLong(1, characterId);
        up.setString(2, mode.name());
        up.setString(3, contentId);
        up.setString(4, period);
        up.executeUpdate();
      }
      int count;
      try (PreparedStatement q = c.prepareStatement(
          "SELECT clear_count FROM p4_solo_endgame_progress WHERE character_id=? AND mode=? AND content_id=? AND period=?")) {
        q.setLong(1, characterId);
        q.setString(2, mode.name());
        q.setString(3, contentId);
        q.setString(4, period);
        try (ResultSet rs = q.executeQuery()) {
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
