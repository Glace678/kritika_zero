// 【模块职责】提供严格 fail-closed 的称号元数据期限解析与防损坏升格写入守卫。
// 【上游入口与下游输出】供 L014 扩展层及后续 QuestAuxiliaryDao 接入；读取 QuestRulesDao.Value 并写入 character_quest_title_meta。
// 【线程模型与不变量】无状态纯函数加外层事务复用；非标准非空 PeriodOption 返回 -1 且拒写，冲突更新绝不将负时间戳升格为永久 0。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更后运行 L014TitleLifecycleGuardTest 与 TitleLifecycleFailClosedRegression 核验边界。

package org.jfzr.expansion.l014;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.List;
import org.jfzr.data.dao.QuestAuxiliaryDao;
import org.jfzr.data.dao.QuestRulesDao;
import org.jfzr.feature.TitleLifecycle;

public final class L014TitleMetaGuard {
  public static final long MISSING_TIMED_EXPIRY = -1L;
  private static final long EPOCH_THRESHOLD_SEC = 1_000_000_000L;
  private static final long SECONDS_PER_DAY = 86_400L;

  private static final String UPSERT_META_SQL =
      "INSERT INTO character_quest_title_meta(character_id,title_id,event_options,expires_at) "
          + "VALUES(?,?,?,?) ON CONFLICT(character_id,title_id) DO UPDATE SET "
          + "event_options=CASE WHEN excluded.event_options='' "
          + "THEN character_quest_title_meta.event_options ELSE excluded.event_options END,"
          + "expires_at=CASE "
          + "WHEN character_quest_title_meta.expires_at<0 OR excluded.expires_at<0 "
          + "THEN MIN(character_quest_title_meta.expires_at,excluded.expires_at) "
          + "WHEN character_quest_title_meta.expires_at=0 OR excluded.expires_at=0 "
          + "THEN 0 "
          + "ELSE MAX(character_quest_title_meta.expires_at,excluded.expires_at) END";

  private L014TitleMetaGuard() {}

  public static long parsePeriodExpiry(String definitionXml, long nowEpochSec) {
    if (definitionXml == null || definitionXml.isBlank()) {
      throw new IllegalArgumentException("Missing title definition xml");
    }
    try {
      QuestRulesDao.Value def = QuestRulesDao.parse(definitionXml);
      return parsePeriodExpiry(def.child("PeriodOption"), nowEpochSec);
    } catch (Exception failure) {
      throw new IllegalArgumentException("Invalid title definition", failure);
    }
  }

  public static long parsePeriodExpiry(QuestRulesDao.Value periodNode, long nowEpochSec) {
    if (nowEpochSec < 0L) {
      throw new IllegalArgumentException("Invalid nowEpochSec: " + nowEpochSec);
    }
    if (periodNode == null || periodNode.empty()) {
      return 0L;
    }
    long sec = readPositiveNumber(periodNode, "Seconds");
    if (sec == 0L) {
      sec = readPositiveNumber(periodNode, "Duration");
    }
    if (sec > 0L) {
      return addClamped(nowEpochSec, sec);
    }
    long days = readPositiveNumber(periodNode, "Days");
    if (days > 0L) {
      long maxDays = TitleLifecycle.MAX_SAFE_EXPIRES_AT_SEC / SECONDS_PER_DAY;
      long duration =
          days > maxDays ? TitleLifecycle.MAX_SAFE_EXPIRES_AT_SEC : days * SECONDS_PER_DAY;
      return addClamped(nowEpochSec, duration);
    }
    String text = periodNode.text().trim();
    if (text.matches("[1-9][0-9]*")) {
      return parseNumericPeriodText(text, nowEpochSec);
    }
    return MISSING_TIMED_EXPIRY;
  }

  public static boolean saveTitleMeta(
      Connection conn, long characterId, String titleId, String definitionXml, long nowEpochSec)
      throws SQLException {
    if (definitionXml == null || definitionXml.isBlank()) {
      throw new IllegalArgumentException("Missing title definition xml");
    }
    QuestRulesDao.Value def;
    try {
      def = QuestRulesDao.parse(definitionXml);
    } catch (Exception failure) {
      throw new IllegalArgumentException("Invalid title definition", failure);
    }
    return saveTitleMeta(conn, characterId, titleId, def, nowEpochSec);
  }

  public static boolean saveTitleMeta(
      Connection conn, long characterId, String titleId, QuestRulesDao.Value def, long nowEpochSec)
      throws SQLException {
    validateTarget(conn, characterId, titleId);
    if (def == null) {
      throw new IllegalArgumentException("Missing title definition");
    }
    long expiresAt = parsePeriodExpiry(def.child("PeriodOption"), nowEpochSec);
    if (expiresAt < 0L) {
      return false;
    }
    List<String> events = def.child("EventOptionList").strings();
    executeGuardedUpsert(conn, characterId, titleId, events, expiresAt);
    return true;
  }

  public static void upsertTitleMeta(
      Connection conn, long characterId, String titleId, List<String> eventOptions, long expiresAt)
      throws SQLException {
    validateTarget(conn, characterId, titleId);
    if (expiresAt < 0L) {
      throw new IllegalArgumentException("Invalid title expiry: " + expiresAt);
    }
    long safeExpiresAt = Math.min(expiresAt, TitleLifecycle.MAX_SAFE_EXPIRES_AT_SEC);
    List<String> safeEvents = eventOptions == null ? List.of() : eventOptions;
    executeGuardedUpsert(conn, characterId, titleId, safeEvents, safeExpiresAt);
  }

  private static void executeGuardedUpsert(
      Connection conn, long characterId, String titleId, List<String> events, long expiresAt)
      throws SQLException {
    long safeExpiresAt = Math.min(expiresAt, TitleLifecycle.MAX_SAFE_EXPIRES_AT_SEC);
    QuestAuxiliaryDao.ensureExtSchema(conn);
    try (PreparedStatement ps = conn.prepareStatement(UPSERT_META_SQL)) {
      ps.setLong(1, characterId);
      ps.setString(2, titleId);
      ps.setString(3, String.join("|", events));
      ps.setLong(4, safeExpiresAt);
      ps.executeUpdate();
    }
  }

  private static void validateTarget(Connection conn, long characterId, String titleId) {
    if (conn == null) {
      throw new IllegalArgumentException("Missing database connection");
    }
    if (characterId <= 0L) {
      throw new IllegalArgumentException("Invalid characterId: " + characterId);
    }
    if (titleId == null || titleId.isBlank()) {
      throw new IllegalArgumentException("Missing titleId");
    }
  }

  private static long readPositiveNumber(QuestRulesDao.Value periodNode, String key) {
    String raw = periodNode.value(key);
    if (raw == null || raw.isBlank()) {
      return 0L;
    }
    try {
      long parsed = Long.parseLong(raw.trim());
      return parsed > 0L ? parsed : 0L;
    } catch (NumberFormatException invalid) {
      return 0L;
    }
  }

  private static long parseNumericPeriodText(String text, long nowEpochSec) {
    try {
      long raw = Long.parseLong(text);
      if (raw > EPOCH_THRESHOLD_SEC) {
        return Math.min(raw, TitleLifecycle.MAX_SAFE_EXPIRES_AT_SEC);
      }
      return addClamped(nowEpochSec, raw);
    } catch (NumberFormatException overflow) {
      return MISSING_TIMED_EXPIRY;
    }
  }

  private static long addClamped(long base, long delta) {
    if (base >= TitleLifecycle.MAX_SAFE_EXPIRES_AT_SEC
        || delta >= TitleLifecycle.MAX_SAFE_EXPIRES_AT_SEC - base) {
      return TitleLifecycle.MAX_SAFE_EXPIRES_AT_SEC;
    }
    return base + delta;
  }
}
