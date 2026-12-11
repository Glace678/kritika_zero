package org.jfzr.feature;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.xml.parsers.DocumentBuilderFactory;
import org.jfzr.data.Database;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

/**
 * Solo guild progression & Guild.xml passive skill bonus catalog bound deterministically
 * to Database lifecycle attachments (zero static WeakHashMap retention).
 */
public final class SoloGuildProgress {
  private static final Object APPEARANCE_CATALOG_KEY = new Object();
  private static final Object SKILL_CATALOG_KEY = new Object();
  private static final Pattern RANGE_PATTERN =
      Pattern.compile("\\(\\s*(-?\\d+)\\s*,\\s*(-?\\d+)\\s*\\)");

  public record SkillBonus(String statusKey, String increaseType, double value) {}

  public record GuildSkillDef(
      String skillId,
      String nameKey,
      int maxLevel,
      int minLevelToLearn,
      int spToLearn,
      Map<Integer, List<SkillBonus>> bonusesByLevel) {
    public List<SkillBonus> bonusesAt(int level) {
      if (level <= 0) return List.of();
      List<SkillBonus> exact = bonusesByLevel.get(level);
      return exact != null ? exact : List.of();
    }
  }

  public static final class Catalog implements AutoCloseable {
    private final Path resourceRoot;
    private volatile Map<String, GuildSkillDef> skills;

    public Catalog(Path resourceRoot) {
      this.resourceRoot = resourceRoot != null ? resourceRoot.toAbsolutePath().normalize() : null;
      this.skills = parseGuildSkills(this.resourceRoot);
    }

    public Path resourceRoot() { return this.resourceRoot; }
    public Map<String, GuildSkillDef> skills() { return this.skills; }
    public GuildSkillDef skill(String skillId) { return skillId == null ? null : this.skills.get(skillId); }

    @Override
    public void close() {
      this.skills = Map.of();
    }
  }

  public record Progress(int xp, String skill, int rank, int spent) {
    public List<?> wire() {
      return rank == 0 ? List.of() : List.of(Map.of("Value", Map.of("Id", skill, "Level", rank)));
    }
  }

  private SoloGuildProgress() {}

  public static AppearanceCatalog catalog(Database db) {
    return db == null ? null : db.getAttachment(APPEARANCE_CATALOG_KEY);
  }

  static void schema(Connection conn) throws SQLException {
    try (Statement stmt = conn.createStatement()) {
      stmt.execute(
          "CREATE TABLE IF NOT EXISTS p3_guild_rule(id INTEGER PRIMARY KEY CHECK(id=1),fatigue INTEGER NOT NULL,sp INTEGER NOT NULL,skill TEXT NOT NULL)");
      stmt.execute(
          "CREATE TABLE IF NOT EXISTS p3_guild_level(level INTEGER PRIMARY KEY,threshold INTEGER NOT NULL UNIQUE)");
      stmt.execute(
          "CREATE TABLE IF NOT EXISTS p3_guild_xp(gid INTEGER PRIMARY KEY REFERENCES game_guild(id) ON DELETE CASCADE,xp INTEGER NOT NULL CHECK(xp BETWEEN 0 AND 2147483647))");
      stmt.execute(
          "CREATE TABLE IF NOT EXISTS p3_guild_attendance(cid INTEGER NOT NULL REFERENCES game_character(id) ON DELETE CASCADE, day TEXT NOT NULL,PRIMARY KEY(cid,day))");
      String body =
          " INSERT INTO p3_guild_xp(gid,xp) SELECT g.id, (@DELTA@)*r.fatigue FROM guild_member m JOIN game_guild g ON g.id=m.guild_id CROSS JOIN p3_guild_rule r WHERE m.character_id=NEW.character_id AND g.novice=0 AND (@DELTA@)>0 ON CONFLICT(gid) DO UPDATE SET xp=min(2147483647,xp+excluded.xp); END";
      stmt.execute(
          "CREATE TRIGGER IF NOT EXISTS p3_guild_fatigue_i AFTER INSERT ON character_fatigue BEGIN"
              + body.replace("@DELTA@", "NEW.base_spent+NEW.membership_spent"));
      stmt.execute(
          "CREATE TRIGGER IF NOT EXISTS p3_guild_fatigue_u AFTER UPDATE OF business_day,base_spent,membership_spent ON character_fatigue BEGIN"
              + body.replace(
                  "@DELTA@",
                  "NEW.base_spent+NEW.membership_spent-CASE WHEN NEW.business_day=OLD.business_day THEN OLD.base_spent+OLD.membership_spent ELSE 0 END"));
      for (String op : List.of("INSERT", "UPDATE OF xp")) {
        stmt.execute(
            "CREATE TRIGGER IF NOT EXISTS p3_guild_level_"
                + op.charAt(0)
                + " AFTER "
                + op
                + " ON p3_guild_xp BEGIN UPDATE game_guild SET level=max(level,coalesce((SELECT max(level) FROM p3_guild_level WHERE threshold<=NEW.xp),1)) WHERE id=NEW.gid; END");
      }
    }
  }

  static void configure(Database db, AppearanceCatalog rules) throws SQLException {
    try (Connection conn = db.open(); WriteTxn tx = new WriteTxn(conn)) {
      try (PreparedStatement ps =
          conn.prepareStatement(
              "INSERT INTO p3_guild_rule VALUES(1,?,?,?) ON CONFLICT(id) DO UPDATE SET fatigue=excluded.fatigue,sp=excluded.sp,skill=excluded.skill")) {
        ps.setInt(1, rules.fatigueXp);
        ps.setInt(2, rules.spPerLevel);
        ps.setString(3, rules.soloPassive);
        ps.executeUpdate();
      }
      try (PreparedStatement ps =
          conn.prepareStatement(
              "INSERT INTO p3_guild_level VALUES(?,?) ON CONFLICT(level) DO UPDATE SET threshold=excluded.threshold")) {
        for (int i = 0; i < rules.thresholds.size(); i++) {
          ps.setInt(1, i + 1);
          ps.setInt(2, rules.thresholds.get(i));
          ps.executeUpdate();
        }
      }
      tx.commit();
      db.putAttachment(APPEARANCE_CATALOG_KEY, rules);
    }
  }

  public static void attend(Database db, long cid) {
    AppearanceCatalog rules = catalog(db);
    if (rules == null || !db.solo().enabled()) return;
    try (Connection conn = db.open();
        PreparedStatement check =
            conn.prepareStatement(
                "SELECT 1 FROM guild_member m JOIN game_guild g ON g.id=m.guild_id AND g.novice=0 WHERE m.character_id=? AND NOT EXISTS(SELECT 1 FROM p3_guild_attendance WHERE cid=m.character_id AND day=date('now'))")) {
      check.setLong(1, cid);
      try (ResultSet rs = check.executeQuery()) {
        if (!rs.next()) return;
      }
    } catch (SQLException ex) {
      throw new IllegalStateException("Guild eligibility", ex);
    }
    try (Connection conn = db.open();
        WriteTxn tx = new WriteTxn(conn);
        PreparedStatement ins =
            conn.prepareStatement(
                "INSERT OR IGNORE INTO p3_guild_attendance(cid,day) SELECT ?,date('now') WHERE EXISTS(SELECT 1 FROM guild_member m JOIN game_guild g ON g.id=m.guild_id WHERE m.character_id=? AND g.novice=0)")) {
      ins.setLong(1, cid);
      ins.setLong(2, cid);
      if (ins.executeUpdate() == 1) {
        try (PreparedStatement upd =
            conn.prepareStatement(
                "INSERT INTO p3_guild_xp SELECT guild_id,? FROM guild_member WHERE character_id=? ON CONFLICT(gid) DO UPDATE SET xp=min(2147483647,xp+excluded.xp)")) {
          upd.setInt(1, rules.loginXp);
          upd.setLong(2, cid);
          upd.executeUpdate();
        }
      }
      tx.commit();
    } catch (SQLException ex) {
      throw new IllegalStateException("Guild attendance", ex);
    }
  }

  public static Progress get(Database db, long oid) {
    if (oid <= 0 || catalog(db) == null || !db.solo().enabled()) return new Progress(0, "", 0, 0);
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "SELECT coalesce(x.xp,0),r.skill,g.level,r.sp,k.SkillDetailInfo_MaxLevel,k.SkillDetailInfo_SpToLearn FROM game_guild g CROSS JOIN p3_guild_rule r JOIN Skill k ON k.src_file='Skill/Guild.xml' AND k.Id=r.skill LEFT JOIN p3_guild_xp x ON x.gid=g.id WHERE g.id=? AND g.novice=0")) {
      ps.setLong(1, oid);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) return new Progress(0, "", 0, 0);
        int cost = rs.getInt(6);
        int rank =
            cost > 0
                ? Math.min(
                    rs.getInt(5),
                    Math.multiplyExact(Math.max(0, rs.getInt(3) - 1), rs.getInt(4)) / cost)
                : 0;
        return new Progress(rs.getInt(1), rs.getString(2), rank, rank * cost);
      }
    } catch (SQLException ex) {
      throw new IllegalStateException("Guild progress", ex);
    }
  }

  public static Map<String, Double> bonuses(Database db, long cid) {
    if (catalog(db) == null || !db.solo().enabled()) return Map.of();
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement("SELECT guild_id FROM guild_member WHERE character_id=?")) {
      ps.setLong(1, cid);
      long gid;
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) return Map.of();
        gid = rs.getLong(1);
      }
      Progress progress = get(db, gid);
      if (progress.rank() == 0) return Map.of();
      Map<String, Double> result = new TreeMap<>();
      try (PreparedStatement upd =
          conn.prepareStatement(
              "SELECT t.SkillLevelRange,v.Id,v.IncreaseType,v.Value FROM Skill k JOIN IncreaseStatusInfo t ON t._parent_table='Skill' AND t._parent_row_id=CAST(k.row_id AS TEXT) JOIN IncreaseStatus v ON v._parent_table='IncreaseStatusInfo' AND v._parent_row_id=CAST(t.row_id AS TEXT) WHERE k.src_file='Skill/Guild.xml' AND k.Id=?")) {
        upd.setString(1, progress.skill());
        try (ResultSet rs = upd.executeQuery()) {
          while (rs.next()) {
            String[] bounds = rs.getString(1).replace("(", "").replace(")", "").split(",");
            if (progress.rank() >= Integer.parseInt(bounds[0].trim())
                && progress.rank() <= Integer.parseInt(bounds[1].trim())
                && "ADD".equals(rs.getString(3))) {
              result.merge(rs.getString(2), rs.getDouble(4), Double::sum);
            }
          }
        }
      }
      return Map.copyOf(result);
    } catch (SQLException ex) {
      throw new IllegalStateException("Guild panel", ex);
    }
  }

  public static Catalog bind(Database db, Path resourceRoot) {
    Objects.requireNonNull(db, "db");
    ensureSkillSchema(db);
    return db.attachment(SKILL_CATALOG_KEY, ignored -> new Catalog(resourceRoot));
  }

  public static Catalog skillCatalog(Database db) {
    return db == null ? null : db.getAttachment(SKILL_CATALOG_KEY);
  }

  public static void unbind(Database db) {
    if (db != null) {
      db.removeAttachment(SKILL_CATALOG_KEY);
      db.removeAttachment(APPEARANCE_CATALOG_KEY);
    }
  }

  private static void ensureSkillSchema(Database db) {
    db.withWriteTxn(
        conn -> {
          try (Statement stmt = conn.createStatement()) {
            stmt.execute(
                "CREATE TABLE IF NOT EXISTS p3_guild_skill ("
                    + "character_id INTEGER NOT NULL,"
                    + "skill_id TEXT NOT NULL,"
                    + "level INTEGER NOT NULL DEFAULT 1,"
                    + "updated_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP,"
                    + "PRIMARY KEY(character_id, skill_id))");
          }
          return null;
        });
  }

  public static void learnSkill(Database db, long characterId, String skillId, int level) {
    Objects.requireNonNull(db, "db");
    Objects.requireNonNull(skillId, "skillId");
    ensureSkillSchema(db);
    db.withWriteTxn(
        conn -> {
          try (PreparedStatement ps =
              conn.prepareStatement(
                  "INSERT INTO p3_guild_skill(character_id, skill_id, level) VALUES(?, ?, ?) "
                      + "ON CONFLICT(character_id, skill_id) DO UPDATE SET level=excluded.level, updated_at=CURRENT_TIMESTAMP")) {
            ps.setLong(1, characterId);
            ps.setString(2, skillId);
            ps.setInt(3, Math.max(0, level));
            ps.executeUpdate();
          }
          return null;
        });
  }

  public static Map<String, Double> activeBonuses(Database db, long characterId) {
    if (db == null || characterId <= 0L) return Map.of();
    Map<String, Double> totals = new TreeMap<>();
    if (catalog(db) != null && db.solo().enabled()) {
      try {
        totals.putAll(bonuses(db, characterId));
      } catch (RuntimeException ignored) {
      }
    }
    Catalog cat = skillCatalog(db);
    if (cat != null && !cat.skills().isEmpty()) {
      try (Connection conn = db.openReadOnly()) {
        if (hasTable(conn, "p3_guild_skill")) {
          try (PreparedStatement ps =
              conn.prepareStatement(
                  "SELECT skill_id, level FROM p3_guild_skill WHERE character_id=? AND level > 0")) {
            ps.setLong(1, characterId);
            try (ResultSet rs = ps.executeQuery()) {
              while (rs.next()) {
                GuildSkillDef def = cat.skill(rs.getString(1));
                if (def != null) {
                  for (SkillBonus bonus : def.bonusesAt(rs.getInt(2))) {
                    if ("ADD".equalsIgnoreCase(bonus.increaseType())) {
                      totals.merge(bonus.statusKey(), bonus.value(), Double::sum);
                    }
                  }
                }
              }
            }
          }
        }
      } catch (SQLException ignored) {
      }
    }
    return totals.isEmpty() ? Map.of() : Collections.unmodifiableMap(totals);
  }

  private static boolean hasTable(Connection conn, String tableName) throws SQLException {
    try (PreparedStatement ps =
        conn.prepareStatement("SELECT 1 FROM sqlite_master WHERE type='table' AND name=? LIMIT 1")) {
      ps.setString(1, tableName);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static Map<String, GuildSkillDef> parseGuildSkills(Path resourceRoot) {
    if (resourceRoot == null) return Map.of();
    Path xmlFile = resourceRoot.resolve("Common/Database/Skill/Guild.xml");
    if (!Files.isRegularFile(xmlFile)) return Map.of();
    try {
      byte[] raw = Files.readAllBytes(xmlFile);
      String decoded = decodeXmlBytes(raw);
      byte[] utf8Bytes =
          decoded
              .replaceFirst("encoding=\"utf-16\"", "encoding=\"utf-8\"")
              .replaceFirst("encoding='utf-16'", "encoding='utf-8'")
              .getBytes(StandardCharsets.UTF_8);
      DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
      factory.setNamespaceAware(false);
      Document doc = factory.newDocumentBuilder().parse(new ByteArrayInputStream(utf8Bytes));
      Element root = doc.getDocumentElement();
      if (root == null) return Map.of();

      Map<String, GuildSkillDef> parsed = new LinkedHashMap<>();
      NodeList skillItems = root.getElementsByTagName("item");
      for (int i = 0; i < skillItems.getLength(); i++) {
        Element el = (Element) skillItems.item(i);
        if (!"Apple::Sdb::Skill".equals(el.getAttribute("type"))) continue;
        String skillId = directChildValue(el, "Id");
        if (skillId == null || skillId.isBlank()) continue;
        String nameKey = Objects.toString(directChildValue(el, "Name"), "");
        int maxLevel = 1, minLearn = 1, spLearn = 1;
        Element detail = directChildElement(el, "SkillDetailInfo");
        if (detail != null) {
          maxLevel = parseIntOr(directChildValue(detail, "MaxLevel"), 1);
          minLearn = parseIntOr(directChildValue(detail, "MinLevelToLearn"), 1);
          spLearn = parseIntOr(directChildValue(detail, "SpToLearn"), 1);
        }
        Map<Integer, List<SkillBonus>> byLevel = new LinkedHashMap<>();
        Element incOuter = directChildElement(el, "IncreaseStatuses");
        if (incOuter != null) {
          NodeList children = incOuter.getChildNodes();
          for (int c = 0; c < children.getLength(); c++) {
            if (children.item(c) instanceof Element infoEl
                && "Apple::Sdb::Skill::IncreaseStatusInfo".equals(infoEl.getAttribute("type"))) {
              int[] range = parseRange(directChildValue(infoEl, "SkillLevelRange"), maxLevel);
              List<SkillBonus> bonuses = extractBonuses(infoEl);
              if (!bonuses.isEmpty()) {
                List<SkillBonus> frozen = List.copyOf(bonuses);
                for (int lv = range[0]; lv <= range[1]; lv++) {
                  byLevel.computeIfAbsent(lv, ignored -> new ArrayList<>()).addAll(frozen);
                }
              }
            }
          }
        }
        Map<Integer, List<SkillBonus>> frozenByLevel = new LinkedHashMap<>(byLevel.size());
        for (Map.Entry<Integer, List<SkillBonus>> entry : byLevel.entrySet()) {
          frozenByLevel.put(entry.getKey(), List.copyOf(entry.getValue()));
        }
        parsed.put(
            skillId,
            new GuildSkillDef(
                skillId, nameKey, maxLevel, minLearn, spLearn, Collections.unmodifiableMap(frozenByLevel)));
      }
      return Collections.unmodifiableMap(parsed);
    } catch (Exception ex) {
      throw new IllegalStateException("解析 Guild.xml 失败: " + xmlFile, ex);
    }
  }

  private static List<SkillBonus> extractBonuses(Element infoEl) {
    Element inner = directChildElement(infoEl, "IncreaseStatuses");
    if (inner == null) return List.of();
    List<SkillBonus> list = new ArrayList<>();
    NodeList nodes = inner.getChildNodes();
    for (int i = 0; i < nodes.getLength(); i++) {
      if (nodes.item(i) instanceof Element bonusEl
          && "Apple::IncreaseStatus".equals(bonusEl.getAttribute("type"))) {
        String id = directChildValue(bonusEl, "Id");
        String incType = Objects.toString(directChildValue(bonusEl, "IncreaseType"), "ADD");
        double val = parseDoubleOr(directChildValue(bonusEl, "Value"), 0.0);
        if (id != null && !id.isBlank()) list.add(new SkillBonus(id, incType, val));
      }
    }
    return list;
  }

  private static String decodeXmlBytes(byte[] raw) throws IOException {
    if (raw.length >= 2) {
      int b0 = raw[0] & 0xFF, b1 = raw[1] & 0xFF;
      if (b0 == 0xFF && b1 == 0xFE) return new String(raw, 2, raw.length - 2, StandardCharsets.UTF_16LE);
      if (b0 == 0xFE && b1 == 0xFF) return new String(raw, 2, raw.length - 2, StandardCharsets.UTF_16BE);
    }
    if (raw.length >= 3 && (raw[0] & 0xFF) == 0xEF && (raw[1] & 0xFF) == 0xBB && (raw[2] & 0xFF) == 0xBF) {
      return new String(raw, 3, raw.length - 3, StandardCharsets.UTF_8);
    }
    return new String(raw, StandardCharsets.UTF_8);
  }

  private static Element directChildElement(Element parent, String tagName) {
    NodeList children = parent.getChildNodes();
    for (int i = 0; i < children.getLength(); i++) {
      Node node = children.item(i);
      if (node instanceof Element el && tagName.equals(el.getTagName())) return el;
    }
    return null;
  }

  private static String directChildValue(Element parent, String tagName) {
    Element child = directChildElement(parent, tagName);
    return child != null && child.hasAttribute("value") ? child.getAttribute("value") : null;
  }

  private static int[] parseRange(String raw, int maxLevel) {
    if (raw != null) {
      Matcher matcher = RANGE_PATTERN.matcher(raw);
      if (matcher.matches()) {
        int lo = Integer.parseInt(matcher.group(1));
        int hi = Integer.parseInt(matcher.group(2));
        if (lo < 0) lo = 1;
        if (hi < 0) hi = maxLevel;
        return new int[] {Math.max(1, lo), Math.max(lo, hi)};
      }
    }
    return new int[] {1, Math.max(1, maxLevel)};
  }

  private static int parseIntOr(String text, int fallback) {
    if (text == null || text.isBlank()) return fallback;
    try { return Integer.parseInt(text.trim()); }
    catch (NumberFormatException ignored) { return fallback; }
  }

  private static double parseDoubleOr(String text, double fallback) {
    if (text == null || text.isBlank()) return fallback;
    try { return Double.parseDouble(text.trim()); }
    catch (NumberFormatException ignored) { return fallback; }
  }
}
