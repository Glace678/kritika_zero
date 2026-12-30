// 【模块职责】校验并持久化任务 BuffsToGive 状态，提供只读活跃 Buff 与未读邮件水位查询。
// 【上游入口与下游输出】QuestAuxiliaryDao 写入与读取，QuestAuxiliarySync 消费未过期 Buff 与新邮件提醒。
// 【线程模型与不变量】写入沿用外层事务，未知 Buff 抛错回滚；只读查询不建表、不修改数据库状态。
// 【安全修改指南（供人类与轻量 AI 阅读）】跑 PromotionRewardDeliveryRegression 核对 BuffList 校验、过期过滤与重登同步。
package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.jfzr.protocol.ItemHash;

final class QuestBuffStore {
  private static final String CREATE_TITLE_META_TABLE =
      "CREATE TABLE IF NOT EXISTS character_quest_title_meta ("
          + "character_id INTEGER NOT NULL,"
          + "title_id TEXT NOT NULL,"
          + "event_options TEXT NOT NULL DEFAULT '',"
          + "expires_at INTEGER NOT NULL DEFAULT 0,"
          + "PRIMARY KEY (character_id, title_id))";

  private static final String CREATE_REWARD_EXT_TABLE =
      "CREATE TABLE IF NOT EXISTS character_quest_reward_ext ("
          + "character_id INTEGER NOT NULL,"
          + "quest_id TEXT NOT NULL,"
          + "reward_key TEXT NOT NULL,"
          + "reward_payload TEXT NOT NULL,"
          + "granted_at INTEGER NOT NULL,"
          + "PRIMARY KEY (character_id, quest_id, reward_key))";

  private static final String CREATE_BUFF_TABLE =
      "CREATE TABLE IF NOT EXISTS character_quest_buff ("
          + "character_id INTEGER NOT NULL,"
          + "quest_id TEXT NOT NULL,"
          + "buff_id TEXT NOT NULL,"
          + "buff_level INTEGER NOT NULL DEFAULT 1,"
          + "expires_at INTEGER NOT NULL DEFAULT 0,"
          + "granted_at INTEGER NOT NULL DEFAULT 0,"
          + "PRIMARY KEY (character_id, quest_id, buff_id))";

  private static final String UPSERT_BUFF_SQL =
      "INSERT INTO character_quest_buff("
          + "character_id,quest_id,buff_id,buff_level,expires_at,granted_at) "
          + "VALUES(?,?,?,?,?,?) "
          + "ON CONFLICT(character_id,quest_id,buff_id) DO UPDATE SET "
          + "buff_level=excluded.buff_level,expires_at=excluded.expires_at,"
          + "granted_at=excluded.granted_at";

  private QuestBuffStore() {}

  static void ensureSchema(Connection conn) throws SQLException {
    try (Statement st = conn.createStatement()) {
      st.execute(CREATE_TITLE_META_TABLE);
      st.execute(CREATE_REWARD_EXT_TABLE);
      st.execute(CREATE_BUFF_TABLE);
    }
  }

  static void grantBuffs(
      Connection conn, long owner, String questId, QuestRulesDao.Value rewardNode)
      throws SQLException {
    Map<String, Integer> buffs = readBuffs(rewardNode.child("BuffsToGive"));
    if (buffs.isEmpty()) {
      return;
    }
    long now = System.currentTimeMillis() / 1000L;
    Set<String> buffCols = buffListColumns(conn);
    try (PreparedStatement ps = conn.prepareStatement(UPSERT_BUFF_SQL)) {
      for (var entry : buffs.entrySet()) {
        String buffId = entry.getKey();
        int level = entry.getValue();
        long durationSec = validateAndReadDuration(conn, buffCols, buffId);
        long expiresAt = durationSec > 0L ? now + durationSec : 0L;
        ps.setLong(1, owner);
        ps.setString(2, questId);
        ps.setString(3, buffId);
        ps.setInt(4, level);
        ps.setLong(5, expiresAt);
        ps.setLong(6, now);
        ps.executeUpdate();
      }
    }
  }

  static List<QuestAuxiliaryDao.Buff> activeBuffs(
      Connection conn, long characterId, long nowEpochSec) throws SQLException {
    if (!hasRelation(conn, "character_quest_buff")) {
      return List.of();
    }
    String sql =
        "SELECT quest_id,buff_id,buff_level,expires_at FROM character_quest_buff "
            + "WHERE character_id=? AND (expires_at<=0 OR expires_at>?) "
            + "ORDER BY granted_at,quest_id,buff_id";
    var out = new ArrayList<QuestAuxiliaryDao.Buff>();
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      ps.setLong(2, nowEpochSec);
      try (ResultSet rows = ps.executeQuery()) {
        while (rows.next()) {
          out.add(
              new QuestAuxiliaryDao.Buff(
                  rows.getString(1), rows.getString(2), rows.getInt(3), rows.getLong(4)));
        }
      }
    }
    return List.copyOf(out);
  }

  static long latestUnreadMailId(Connection conn, long characterId) throws SQLException {
    if (!hasRelation(conn, "track2_mail")) {
      return 0L;
    }
    String sql =
        "SELECT COALESCE(MAX(id),0) FROM track2_mail "
            + "WHERE owner=? AND deleted=0 AND is_read=0";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      try (ResultSet rows = ps.executeQuery()) {
        return rows.next() ? rows.getLong(1) : 0L;
      }
    }
  }

  private static Map<String, Integer> readBuffs(QuestRulesDao.Value node) {
    var buffs = new LinkedHashMap<String, Integer>();
    for (QuestRulesDao.Value child : node.children()) {
      String key = child.value("key").trim();
      if (!key.isEmpty()) {
        buffs.put(key, parsePositiveLevel(child.value("value"), key));
        continue;
      }
      String text = child.text().trim();
      if (!text.isEmpty()) {
        buffs.put(text, 1);
      }
    }
    return buffs;
  }

  private static int parsePositiveLevel(String raw, String buffId) {
    if (raw == null || raw.isBlank()) {
      return 1;
    }
    int level = Integer.parseInt(raw.trim());
    if (level <= 0) {
      throw new IllegalArgumentException("Quest buff level must be positive: " + buffId);
    }
    return level;
  }

  private static long validateAndReadDuration(
      Connection conn, Set<String> buffCols, String buffId) throws SQLException {
    if (buffId.isBlank() || !buffId.matches("[A-Za-z0-9_.:-]{1,160}")) {
      throw new IllegalArgumentException("Invalid quest buff id: " + buffId);
    }
    if (buffCols.isEmpty()) {
      return 0L;
    }
    if (buffCols.contains("id")) {
      return queryDurationById(conn, buffCols, buffId);
    }
    if (buffCols.contains("hash")) {
      requireHashInBuffList(conn, buffId);
      return 0L;
    }
    throw new IllegalStateException("Unsupported BuffList schema");
  }

  private static long queryDurationById(
      Connection conn, Set<String> buffCols, String buffId) throws SQLException {
    String durCol = durationColumn(buffCols);
    String sql = durCol == null
        ? "SELECT 1 FROM BuffList WHERE Id=? LIMIT 1"
        : "SELECT " + durCol + " FROM BuffList WHERE Id=? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, buffId);
      try (ResultSet rows = ps.executeQuery()) {
        if (!rows.next()) {
          throw new IllegalArgumentException("Unknown quest buff in BuffList: " + buffId);
        }
        if (durCol == null) {
          return 0L;
        }
        double raw = rows.getDouble(1);
        return (!rows.wasNull() && raw > 0.0) ? (long) Math.ceil(raw) : 0L;
      }
    }
  }

  private static String durationColumn(Set<String> buffCols) {
    if (buffCols.contains("maxduration")) {
      return "MaxDuration";
    }
    if (buffCols.contains("duration")) {
      return "Duration";
    }
    return null;
  }

  private static void requireHashInBuffList(Connection conn, String buffId) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement("SELECT 1 FROM BuffList WHERE Hash=? LIMIT 1")) {
      ps.setInt(1, ItemHash.of(buffId));
      try (ResultSet rows = ps.executeQuery()) {
        if (!rows.next()) {
          throw new IllegalArgumentException("Unknown quest buff hash in BuffList: " + buffId);
        }
      }
    }
  }

  private static Set<String> buffListColumns(Connection conn) throws SQLException {
    if (!hasRelation(conn, "BuffList")) {
      return Set.of();
    }
    var cols = new HashSet<String>();
    try (Statement st = conn.createStatement();
        ResultSet rows = st.executeQuery("PRAGMA table_info(BuffList)")) {
      while (rows.next()) {
        cols.add(rows.getString(2).toLowerCase(Locale.ROOT));
      }
    }
    return cols;
  }

  static boolean hasRelation(Connection conn, String name) throws SQLException {
    String sql = "SELECT 1 FROM sqlite_schema WHERE name=? COLLATE NOCASE AND type IN ('table','view')";
    try (PreparedStatement query = conn.prepareStatement(sql)) {
      query.setString(1, name);
      try (ResultSet rows = query.executeQuery()) {
        return rows.next();
      }
    }
  }
}
