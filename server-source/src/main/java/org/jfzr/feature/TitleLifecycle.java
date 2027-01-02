// 【模块职责】解析称号原版属性、校验限时/活动到期状态并计算续期叠加时间。
// 【上游入口与下游输出】TitleSelection 与 TitleSelectionSync 调用；读写 character_quest_title_meta。
// 【线程模型与不变量】永久称号 expires_at==0 永不降级为限时；负值时间戳与缺元数据的非空 PeriodOption 限时称号均按已到期 fail-closed 处理。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更后运行 LoopG09TitleSnapshotCombatPowerRegression 与 TitleLifecycleFailClosedRegression 核验到期与续期。

package org.jfzr.feature;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.jfzr.data.dao.QuestAuxiliaryDao;
import org.jfzr.data.dao.QuestRulesDao;

public final class TitleLifecycle {
  private static final long EPOCH_THRESHOLD_SEC = 1_000_000_000L;
  static final long MISSING_TIMED_EXPIRY = -1L;
  public static final long MAX_SAFE_EXPIRES_AT_SEC = Long.MAX_VALUE / 1000L;

  private TitleLifecycle() {}

  record ParsedDefinition(
      Map<String, Double> baseStatus,
      Map<String, Double> periodStatus,
      List<String> eventOptions,
      long periodDurationSeconds,
      long fixedExpiryEpochSec,
      boolean hasNonEmptyPeriodOption) {
    boolean isTimedDefinition() {
      return hasNonEmptyPeriodOption || periodDurationSeconds > 0L || fixedExpiryEpochSec > 0L;
    }
  }

  record MetaRow(boolean present, List<String> eventOptions, long expiresAt) {
    static final MetaRow EMPTY = new MetaRow(false, List.of(), 0L);
  }

  static ParsedDefinition parseDefinition(String xml) {
    try {
      QuestRulesDao.Value title = QuestRulesDao.parse(xml);
      Map<String, Double> baseStatus = parseStatusMap(title.child("Status"));
      List<String> eventOptions = List.copyOf(title.child("EventOptionList").strings());
      QuestRulesDao.Value periodNode = title.child("PeriodOption");
      boolean hasNonEmptyPeriodOption = !periodNode.empty();
      Map<String, Double> periodStatus =
          hasNonEmptyPeriodOption ? parseStatusMap(periodNode.child("Status")) : Map.of();
      long[] periodSpec = parsePeriodSpec(periodNode);
      return new ParsedDefinition(
          baseStatus,
          periodStatus,
          eventOptions,
          periodSpec[0],
          periodSpec[1],
          hasNonEmptyPeriodOption);
    } catch (Exception failure) {
      throw new IllegalArgumentException("Invalid title definition", failure);
    }
  }

  private static Map<String, Double> parseStatusMap(QuestRulesDao.Value statusNode) {
    if (statusNode.empty()) {
      return Map.of();
    }
    var result = new TreeMap<String, Double>();
    for (var pair : statusNode.pairs().entrySet()) {
      double parsed = Double.parseDouble(pair.getValue());
      if (!Double.isFinite(parsed)) {
        throw new IllegalArgumentException("Invalid title status");
      }
      result.put(pair.getKey(), parsed);
    }
    return Map.copyOf(result);
  }

  private static long[] parsePeriodSpec(QuestRulesDao.Value periodNode) {
    if (periodNode.empty()) {
      return new long[] {0L, 0L};
    }
    long sec = periodNode.number("Seconds", periodNode.number("Duration", 0L));
    if (sec > 0L) {
      return new long[] {sec, 0L};
    }
    long days = periodNode.number("Days", 0L);
    if (days > 0L) {
      long seconds =
          days > MAX_SAFE_EXPIRES_AT_SEC / 86400L ? MAX_SAFE_EXPIRES_AT_SEC : days * 86400L;
      return new long[] {seconds, 0L};
    }
    String text = periodNode.text().trim();
    if (text.matches("[1-9][0-9]*")) {
      long raw = Long.parseLong(text);
      if (raw > EPOCH_THRESHOLD_SEC) {
        return new long[] {0L, Math.min(raw, MAX_SAFE_EXPIRES_AT_SEC)};
      }
      return new long[] {raw, 0L};
    }
    return new long[] {0L, 0L};
  }

  static boolean isActiveAt(long expiresAt, long nowEpochSec) {
    if (expiresAt == 0L) {
      return true;
    }
    return expiresAt > 0L && nowEpochSec < expiresAt;
  }

  static long resolveExpiresAt(MetaRow meta, ParsedDefinition definition) {
    if (meta.present()) {
      if (meta.expiresAt() < 0L) {
        return MISSING_TIMED_EXPIRY;
      }
      return Math.min(meta.expiresAt(), MAX_SAFE_EXPIRES_AT_SEC);
    }
    if (definition.fixedExpiryEpochSec() > 0L) {
      return Math.min(definition.fixedExpiryEpochSec(), MAX_SAFE_EXPIRES_AT_SEC);
    }
    if (definition.isTimedDefinition()) {
      return MISSING_TIMED_EXPIRY;
    }
    return 0L;
  }

  static List<String> resolveEventOptions(MetaRow meta, ParsedDefinition definition) {
    if (meta.present() && !meta.eventOptions().isEmpty()) {
      return meta.eventOptions();
    }
    return definition.eventOptions();
  }

  static Map<String, Double> effectiveStatus(
      ParsedDefinition definition, long expiresAt, long nowEpochSec) {
    if (!isActiveAt(expiresAt, nowEpochSec)) {
      return Map.of();
    }
    if (definition.periodStatus().isEmpty()) {
      return definition.baseStatus();
    }
    var merged = new TreeMap<String, Double>(definition.baseStatus());
    definition.periodStatus().forEach((key, value) -> merged.merge(key, value, Double::sum));
    return Map.copyOf(merged);
  }

  public static long stackedExpiry(long currentExpiresAt, long durationSeconds, long nowEpochSec) {
    if (durationSeconds < 0L) {
      throw new IllegalArgumentException("Invalid title duration");
    }
    if (durationSeconds == 0L || currentExpiresAt == 0L) {
      return 0L;
    }
    long base = currentExpiresAt < 0L ? nowEpochSec : Math.max(currentExpiresAt, nowEpochSec);
    if (base >= MAX_SAFE_EXPIRES_AT_SEC) {
      return MAX_SAFE_EXPIRES_AT_SEC;
    }
    if (base < 0L) {
      return Math.min(base + durationSeconds, MAX_SAFE_EXPIRES_AT_SEC);
    }
    if (durationSeconds >= MAX_SAFE_EXPIRES_AT_SEC - base) {
      return MAX_SAFE_EXPIRES_AT_SEC;
    }
    return base + durationSeconds;
  }

  static boolean hasMetaTable(Connection connection) throws SQLException {
    String sql =
        "SELECT 1 FROM sqlite_schema WHERE name='character_quest_title_meta' COLLATE NOCASE"
            + " AND type IN ('table','view')";
    try (PreparedStatement query = connection.prepareStatement(sql);
        ResultSet rows = query.executeQuery()) {
      return rows.next();
    }
  }

  public static long readStoredExpiry(ResultSet rows, int valueColumn, int typeColumn)
      throws SQLException {
    String storageType = rows.getString(typeColumn);
    if (!"integer".equals(storageType)) {
      return MISSING_TIMED_EXPIRY;
    }
    return rows.getLong(valueColumn);
  }

  static MetaRow readMeta(Connection connection, boolean hasMeta, long owner, String titleId)
      throws SQLException {
    if (!hasMeta) {
      return MetaRow.EMPTY;
    }
    String sql =
        "SELECT event_options,expires_at,typeof(expires_at) FROM character_quest_title_meta"
            + " WHERE character_id=? AND title_id=?";
    try (PreparedStatement query = connection.prepareStatement(sql)) {
      query.setLong(1, owner);
      query.setString(2, titleId);
      try (ResultSet rows = query.executeQuery()) {
        if (!rows.next()) {
          return MetaRow.EMPTY;
        }
        String raw = rows.getString(1);
        List<String> events =
            raw == null || raw.isBlank() ? List.of() : List.of(raw.split("\\|"));
        return new MetaRow(true, events, readStoredExpiry(rows, 2, 3));
      }
    }
  }

  public static void upsertMeta(
      Connection connection, long owner, String titleId, List<String> eventOptions, long expiresAt)
      throws SQLException {
    if (expiresAt < 0L) {
      throw new IllegalArgumentException("Invalid title expiry: " + expiresAt);
    }
    long safeExpiresAt = Math.min(expiresAt, MAX_SAFE_EXPIRES_AT_SEC);
    QuestAuxiliaryDao.ensureExtSchema(connection);
    String sql =
        "INSERT INTO character_quest_title_meta(character_id,title_id,event_options,expires_at)"
            + " VALUES(?,?,?,?) ON CONFLICT(character_id,title_id) DO UPDATE SET"
            + " event_options=excluded.event_options,expires_at=excluded.expires_at";
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setLong(1, owner);
      statement.setString(2, titleId);
      statement.setString(3, String.join("|", eventOptions));
      statement.setLong(4, safeExpiresAt);
      statement.executeUpdate();
    }
  }
}
