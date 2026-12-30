/* 【模块职责】读取和授予任务附属称号、永久状态与装备部位解锁。
 * 【上游入口与下游输出】QuestRuntimeDao 发放，QuestAuxiliarySync 和 QuestEquipUnlockSnapshot 读当前权益。
 * 【线程模型与不变量】grant 沿用外层事务；未核实装备部位、坏 TierAttackPower 和未知称号不发。
 * 【安全修改指南（供人类与轻量 AI 阅读）】用缺称号表和未知枚举作反例，避免只验证 XML 解析。
 */

package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import org.jfzr.data.Database;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class QuestAuxiliaryDao {
  private static final Logger log = LoggerFactory.getLogger(QuestAuxiliaryDao.class);
  private static final Set<String> CORE_REWARD_KEYS =
      Set.of(
          "ItemsToGive", "ItemsToRemove", "SelectableItems", "LicensesToGive", "LicensesToRemove",
          "BonusExp", "Gold", "ExpRate", "Title", "TierAttackPower", "UnlockBasicEquipSlots",
          "ChangeClass", "Awaken", "IsAwaken", "BeAwaken", "Overcome", "IsOvercome",
          "AwakeningPoint", "AwakeningPoints", "ItemsToGiveMail", "BuffsToGive");
  private static final Map<String, Integer> EXTENDED_EQUIP_PARTS =
      Map.ofEntries(
          Map.entry("MAIN_WEAPON", 1),
          Map.entry("SUB_WEAPON", 2),
          Map.entry("HEAD", 3),
          Map.entry("UPPER", 4),
          Map.entry("LOWER", 5),
          Map.entry("HAND", 6),
          Map.entry("FOOT", 7),
          Map.entry("SHOULDER", 8),
          Map.entry("EAR", 9),
          Map.entry("NECK", 10),
          Map.entry("FINGER", 11),
          Map.entry("RING", 12),
          Map.entry("BRACELET", 13),
          Map.entry("TALISMAN", 14),
          Map.entry("EMBLEM", 15),
          Map.entry("CREST", 16),
          Map.entry("IMPRINTING", 17),
          Map.entry("PET", 18),
          Map.entry("DICE", 19),
          Map.entry("BELT", 20),
          Map.entry("BELTACC", 21));

  private final Database db;

  public QuestAuxiliaryDao(Database inputDb) {
    this.db = inputDb;
  }

  public static void ensureExtSchema(Connection conn) throws SQLException {
    QuestBuffStore.ensureSchema(conn);
    try (Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_quest_tier_power_grant ("
              + "character_id INTEGER NOT NULL, quest_id TEXT NOT NULL,"
              + " value INTEGER NOT NULL, granted_at INTEGER NOT NULL,"
              + " PRIMARY KEY (character_id, quest_id))");
    }
  }

  public static void grant(
      Connection connection, long grantId, String grantKey, QuestRulesDao.Value inputValue)
      throws Exception {
    ensureExtSchema(connection);
    grantTitle(connection, grantId, grantKey, inputValue.value("Title"));
    grantTierAttackPower(connection, grantId, grantKey, inputValue.number("TierAttackPower", 0L));
    AwakeningProgressionDao.grantQuestRewards(connection, grantId, inputValue);
    grantEquipUnlocks(connection, grantId, grantKey, inputValue.child("UnlockBasicEquipSlots").strings());
    QuestBuffStore.grantBuffs(connection, grantId, grantKey, inputValue);
    grantExtendedRewards(connection, grantId, grantKey, inputValue);
  }

  private static void grantTitle(Connection conn, long owner, String sourceQuest, String titleId)
      throws Exception {
    if (titleId.isBlank()) {
      return;
    }
    QuestRulesDao.Value def = definition(conn, titleId);
    try (PreparedStatement ps =
        conn.prepareStatement(
            "INSERT OR IGNORE INTO character_quest_title(character_id,title_id,source_quest) VALUES(?,?,?)")) {
      ps.setLong(1, owner);
      ps.setString(2, titleId);
      ps.setString(3, sourceQuest);
      ps.executeUpdate();
    }
    saveTitleMeta(conn, owner, titleId, def);
  }

  private static void grantTierAttackPower(
      Connection conn, long owner, String sourceQuest, long value) throws SQLException {
    if (value < 0L || value > Integer.MAX_VALUE) {
      throw new IllegalArgumentException("Invalid quest TierAttackPower");
    }
    if (value == 0L) {
      return;
    }
    if (sourceQuest == null || sourceQuest.isBlank()) {
      throw new IllegalArgumentException("Missing questId for TierAttackPower");
    }
    try (PreparedStatement ledger =
        conn.prepareStatement(
            "INSERT OR IGNORE INTO character_quest_tier_power_grant"
                + "(character_id,quest_id,value,granted_at) VALUES(?,?,?,?)")) {
      ledger.setLong(1, owner);
      ledger.setString(2, sourceQuest);
      ledger.setLong(3, value);
      ledger.setLong(4, System.currentTimeMillis() / 1000L);
      if (ledger.executeUpdate() == 0) {
        return;
      }
    }
    long current = currentTierAttackPower(conn, owner);
    long total = Math.addExact(current, value);
    if (total > Integer.MAX_VALUE) {
      throw new IllegalStateException("Quest TierAttackPower exceeds native range");
    }
    try (PreparedStatement ps =
        conn.prepareStatement(
            "INSERT INTO character_quest_permanent_stat VALUES(?,'TierAttackPower',?) "
                + "ON CONFLICT(character_id,status_key) DO UPDATE SET value=excluded.value")) {
      ps.setLong(1, owner);
      ps.setLong(2, total);
      ps.executeUpdate();
    }
  }

  private static long currentTierAttackPower(Connection conn, long owner) throws SQLException {
    try (PreparedStatement ps =
        conn.prepareStatement(
            "SELECT value FROM character_quest_permanent_stat "
                + "WHERE character_id=? AND status_key='TierAttackPower'")) {
      ps.setLong(1, owner);
      try (ResultSet rows = ps.executeQuery()) {
        return rows.next() ? rows.getLong(1) : 0L;
      }
    }
  }

  private static void grantEquipUnlocks(
      Connection conn, long owner, String sourceQuest, List<String> parts) throws SQLException {
    for (String text : parts) {
      String normalized = text.trim().toUpperCase(Locale.ROOT);
      if (normalized.isEmpty()) {
        continue;
      }
      boolean inDb = existsInEquipEnum(conn, normalized);
      if (!inDb && !EXTENDED_EQUIP_PARTS.containsKey(normalized)) {
        throw new IllegalArgumentException("Unknown quest equip slot: " + normalized);
      }
      try (PreparedStatement ps =
          conn.prepareStatement("INSERT OR IGNORE INTO character_quest_equip_unlock VALUES(?,?,?)")) {
        ps.setLong(1, owner);
        ps.setString(2, normalized);
        ps.setString(3, sourceQuest);
        ps.executeUpdate();
      }
    }
  }

  private static QuestRulesDao.Value definition(Connection connection, String definitionKey)
      throws Exception {
    try (PreparedStatement ps =
        connection.prepareStatement(
            "SELECT definition_xml FROM quest_title_definition WHERE title_id=?")) {
      ps.setString(1, definitionKey);
      try (ResultSet rows = ps.executeQuery()) {
        if (!rows.next()) {
          throw new IllegalArgumentException("Missing title definition: " + definitionKey);
        }
        return QuestRulesDao.parse(rows.getString(1));
      }
    }
  }

  private static boolean existsInEquipEnum(Connection conn, String part) throws SQLException {
    try (PreparedStatement ps =
        conn.prepareStatement("SELECT 1 FROM quest_equip_part_enum WHERE name=?")) {
      ps.setString(1, part);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static void saveTitleMeta(
      Connection conn, long owner, String titleId, QuestRulesDao.Value def) throws SQLException {
    List<String> events = def.child("EventOptionList").strings();
    long expiresAt = Math.max(0L, parsePeriodExpiry(def.child("PeriodOption")));
    String sql =
        "INSERT INTO character_quest_title_meta(character_id,title_id,event_options,expires_at) "
            + "VALUES(?,?,?,?) ON CONFLICT(character_id,title_id) DO UPDATE SET "
            + "event_options=CASE WHEN excluded.event_options='' "
            + "THEN character_quest_title_meta.event_options ELSE excluded.event_options END,"
            + "expires_at=CASE WHEN character_quest_title_meta.expires_at<=0 OR excluded.expires_at<=0 "
            + "THEN 0 ELSE MAX(character_quest_title_meta.expires_at,excluded.expires_at) END";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, owner);
      ps.setString(2, titleId);
      ps.setString(3, String.join("|", events));
      ps.setLong(4, expiresAt);
      ps.executeUpdate();
    }
  }

  private static long parsePeriodExpiry(QuestRulesDao.Value periodNode) {
    if (periodNode.empty()) {
      return 0L;
    }
    long now = System.currentTimeMillis() / 1000L;
    long sec = periodNode.number("Seconds", periodNode.number("Duration", 0L));
    if (sec > 0L) {
      return now + sec;
    }
    long days = periodNode.number("Days", 0L);
    if (days > 0L) {
      return now + days * 86400L;
    }
    String text = periodNode.text().trim();
    if (text.matches("[1-9][0-9]*")) {
      long raw = Long.parseLong(text);
      return raw > 1_000_000_000L ? raw : now + raw;
    }
    return now + 7L * 86400L;
  }

  private static void grantExtendedRewards(
      Connection conn, long owner, String questId, QuestRulesDao.Value rewardNode)
      throws SQLException {
    long now = System.currentTimeMillis() / 1000L;
    String sql =
        "INSERT INTO character_quest_reward_ext(character_id,quest_id,reward_key,reward_payload,granted_at) "
            + "VALUES(?,?,?,?,?) ON CONFLICT(character_id,quest_id,reward_key) DO UPDATE SET "
            + "reward_payload=excluded.reward_payload,granted_at=excluded.granted_at";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      for (QuestRulesDao.Value child : rewardNode.children()) {
        if (CORE_REWARD_KEYS.contains(child.name()) || !QuestRuntimeDao.meaningful(child)) {
          continue;
        }
        String payload = summarizeRewardNode(child);
        ps.setLong(1, owner);
        ps.setString(2, questId);
        ps.setString(3, child.name());
        ps.setString(4, payload);
        ps.setLong(5, now);
        ps.executeUpdate();
      }
    }
  }

  private static String summarizeRewardNode(QuestRulesDao.Value node) {
    if (!node.pairs().isEmpty()) {
      return node.pairs().toString();
    }
    List<String> list = node.strings();
    if (!list.isEmpty()) {
      return String.join(",", list);
    }
    if (!node.children().isEmpty()) {
      return "entries=" + node.children().size();
    }
    return node.text();
  }

  private static final String TITLE_SUBGROUP = """
      SELECT Id FROM TitleSubGroupInfo WHERE instr('|'||TitleList||'|','|'||?||'|')>0
      ORDER BY CASE WHEN src_file='Title/TitleSubGroupInfo_CN.xml' THEN 0 ELSE 1 END,row_id LIMIT 1
      """;
  private static final String TITLE_GROUP = """
      SELECT Id FROM TitleGroupInfo WHERE instr('|'||TitleSubGroupList||'|','|'||?||'|')>0
      ORDER BY CASE WHEN src_file='Title/TitleGroupInfo_CN.xml' THEN 0 ELSE 1 END,row_id LIMIT 1
      """;

  public List<Title> titles(long characterId, String sourceQuest) {
    String sql = """
        SELECT oid,title_id FROM character_quest_title
        WHERE character_id=? AND (?='' OR source_quest=?) ORDER BY oid
        """;
    try (Connection db = this.db.open(); PreparedStatement query = db.prepareStatement(sql)) {
      query.setLong(1, characterId);
      query.setString(2, sourceQuest);
      query.setString(3, sourceQuest);
      try (ResultSet rows = query.executeQuery()) {
        return readTitles(db, characterId, rows);
      }
    } catch (Exception failure) {
      throw new IllegalStateException("Read character quest titles failed", failure);
    }
  }

  private static List<Title> readTitles(Connection db, long characterId, ResultSet rows)
      throws SQLException {
    List<Title> titles = new ArrayList<>();
    // This cursor holds one SQLite read snapshot. Never reuse group membership on later requests.
    Map<String, String> groupBySubgroup = new HashMap<>();
    while (rows.next()) {
      Title title = readTitle(db, characterId, rows.getLong(1), rows.getString(2), groupBySubgroup);
      if (title != null) {
        titles.add(title);
      }
    }
    return List.copyOf(titles);
  }

  private static Title readTitle(
      Connection db, long characterId, long oid, String id, Map<String, String> groupBySubgroup)
      throws SQLException {
    Map<String, Float> status = readTitleStatus(db, characterId, id);
    if (status == null) {
      return null;
    }
    String subgroup = matchingTitleGroup(db, TITLE_SUBGROUP, id);
    if (subgroup.isBlank()) {
      log.warn("[quest-aux] skipping title without subgroup: characterId={} titleId={}", characterId, id);
      return null;
    }
    String group = groupBySubgroup.get(subgroup);
    if (group == null) {
      group = matchingTitleGroup(db, TITLE_GROUP, subgroup);
      groupBySubgroup.put(subgroup, group);
    }
    if (group.isBlank()) {
      log.warn("[quest-aux] skipping title without group: characterId={} titleId={} subgroup={}",
          characterId, id, subgroup);
      return null;
    }
    return new Title(oid, id, group, subgroup, status);
  }

  private static Map<String, Float> readTitleStatus(Connection db, long characterId, String id)
      throws SQLException {
    try {
      Map<String, Float> status = new TreeMap<>();
      for (var field : definition(db, id).child("Status").pairs().entrySet()) {
        status.put(field.getKey(), Float.parseFloat(field.getValue()));
      }
      return Map.copyOf(status);
    } catch (SQLException failure) {
      throw failure;
    } catch (Exception failure) {
      log.warn("[quest-aux] skipping title with invalid definition: characterId={} titleId={} reason={}",
          characterId, id, failure.toString());
      return null;
    }
  }

  private static String matchingTitleGroup(Connection db, String sql, String member) throws SQLException {
    try (PreparedStatement query = db.prepareStatement(sql)) {
      query.setString(1, member);
      try (ResultSet rows = query.executeQuery()) {
        return rows.next() ? rows.getString(1) : "";
      }
    }
  }

  public Map<String, Long> statuses(long characterId) {
    String sql = "SELECT status_key,value FROM character_quest_permanent_stat WHERE character_id=?";
    try (Connection db = this.db.open(); PreparedStatement query = db.prepareStatement(sql)) {
      query.setLong(1, characterId);
      Map<String, Long> status = new TreeMap<>();
      try (ResultSet rows = query.executeQuery()) {
        while (rows.next()) {
          status.put(rows.getString(1), rows.getLong(2));
        }
      }
      return Map.copyOf(status);
    } catch (Exception failure) {
      throw new IllegalStateException("Read permanent quest stats failed", failure);
    }
  }

  public Map<String, Integer> unlocked(long unlockedId) {
    try (Connection connection = this.db.open();
        PreparedStatement ps =
            connection.prepareStatement(
                "SELECT e.equip_part,m.wire_value FROM character_quest_equip_unlock e "
                    + "LEFT JOIN quest_equip_part_enum m ON m.name=e.equip_part "
                    + "WHERE e.character_id=? ORDER BY COALESCE(m.wire_value,999),e.equip_part")) {
      ps.setLong(1, unlockedId);
      LinkedHashMap<String, Integer> out = new LinkedHashMap<>();
      try (ResultSet rows = ps.executeQuery()) {
        while (rows.next()) {
          String part = rows.getString(1);
          int wire = rows.getInt(2);
          int value = rows.wasNull() ? EXTENDED_EQUIP_PARTS.getOrDefault(part, 100) : wire;
          out.put(part, value);
        }
      }
      return out;
    } catch (Exception failure) {
      throw new IllegalStateException("Read quest equipment unlocks failed", failure);
    }
  }

  // Querying a fresh role's panel must not create either of the optional reward tables.
  public TitleMeta titleMeta(long characterId, String titleId) {
    try (Connection conn = db.open()) {
      if (!QuestBuffStore.hasRelation(conn, "character_quest_title_meta")) {
        return new TitleMeta(titleId, List.of(), 0L);
      }
      String sql = "SELECT event_options,expires_at FROM character_quest_title_meta "
          + "WHERE character_id=? AND title_id=?";
      try (var query = conn.prepareStatement(sql)) {
        query.setLong(1, characterId);
        query.setString(2, titleId);
        try (var rows = query.executeQuery()) {
          return readTitleMeta(rows, titleId);
        }
      }
    } catch (SQLException | RuntimeException failure) {
      throw new IllegalStateException("Read quest title metadata failed", failure);
    }
  }

  private static TitleMeta readTitleMeta(ResultSet rows, String titleId) throws SQLException {
    if (!rows.next()) {
      return new TitleMeta(titleId, List.of(), 0L);
    }
    String raw = rows.getString(1);
    List<String> events = raw == null || raw.isBlank() ? List.of() : List.of(raw.split("\\|"));
    return new TitleMeta(titleId, events, rows.getLong(2));
  }

  public Map<String, String> extendedRewards(long characterId, String questId) {
    try (Connection conn = db.open()) {
      if (!QuestBuffStore.hasRelation(conn, "character_quest_reward_ext")) {
        return Map.of();
      }
      String sql = "SELECT reward_key,reward_payload FROM character_quest_reward_ext "
          + "WHERE character_id=? AND quest_id=? ORDER BY reward_key";
      try (var query = conn.prepareStatement(sql)) {
        query.setLong(1, characterId);
        query.setString(2, questId);
        try (var rows = query.executeQuery()) {
          return readRewardPayloads(rows);
        }
      }
    } catch (SQLException | RuntimeException failure) {
      throw new IllegalStateException("Read extended quest rewards failed", failure);
    }
  }

  private static Map<String, String> readRewardPayloads(ResultSet rows) throws SQLException {
    Map<String, String> rewards = new LinkedHashMap<>();
    while (rows.next()) {
      rewards.put(rows.getString(1), rows.getString(2));
    }
    return Map.copyOf(rewards);
  }

  public List<Buff> activeBuffs(long characterId) {
    return activeBuffs(characterId, System.currentTimeMillis() / 1000L);
  }

  public List<Buff> activeBuffs(long characterId, long nowEpochSec) {
    try (Connection conn = db.open()) {
      return QuestBuffStore.activeBuffs(conn, characterId, nowEpochSec);
    } catch (SQLException | RuntimeException failure) {
      throw new IllegalStateException("Read quest buffs failed", failure);
    }
  }

  public long latestUnreadMailId(long characterId) {
    try (Connection conn = db.open()) {
      return QuestBuffStore.latestUnreadMailId(conn, characterId);
    } catch (SQLException | RuntimeException failure) {
      throw new IllegalStateException("Read unread mail watermark failed", failure);
    }
  }

  public static record Buff(String questId, String buffId, int level, long expiresAt) {
    public boolean activeAt(long epochSec) {
      return expiresAt <= 0L || epochSec < expiresAt;
    }
  }

  public static record TitleMeta(String titleId, List<String> eventOptions, long expiresAt) {
    public boolean activeAt(long epochSec) {
      return expiresAt <= 0L || epochSec < expiresAt;
    }
  }

  public static record Title(
      long oid, String id, String group, String subgroup, Map<String, Float> status) {}
}
