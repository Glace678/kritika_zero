/* 【模块职责】只读校验 0x1B6D 请求任务的前置拓扑（AND/OR）、互斥任务、职业与等级资格。
 * 【上游入口与下游输出】由 L018EventQuestActivationGuard 调用；只读查询 quest_rule_definition、game_character、ClassInfo、character_quest_history 与 character_quest。
 * 【线程模型与不变量】无状态只读工具类，沿用调用方数据库连接；不写入或修改任何存量任务表。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改后运行 python3 server-source/build.py 与 org.jfzr.expansion.L018EventActivationGuardTest。
 */

package org.jfzr.expansion.l018;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Locale;
import org.jfzr.data.dao.QuestRulesDao;
import org.jfzr.economy.TradeModels;
import org.jfzr.expansion.l018.L018ActivationResult.ErrorCode;
import org.jfzr.protocol.SdbSectorReader;

final class L018QuestTopologyChecker {
  private L018QuestTopologyChecker() {}

  record CharacterProfile(int level, String classCode) {}

  static CharacterProfile loadCharacterProfile(Connection conn, int characterId)
      throws SQLException {
    if (!TradeModels.tableExists(conn, "game_character")) {
      return null;
    }
    if (TradeModels.tableExists(conn, "ClassInfo")) {
      return queryProfileWithClass(conn, characterId);
    }
    return queryProfileLevelOnly(conn, characterId);
  }

  static L018ActivationResult checkRule(
      Connection conn, int characterId, CharacterProfile profile, QuestRulesDao.Rule rule)
      throws SQLException {
    L018ActivationResult roleCheck = checkLevelAndClass(profile, rule);
    if (roleCheck != null) {
      return roleCheck;
    }
    L018ActivationResult completionCheck = checkCompletionState(conn, characterId, rule);
    if (completionCheck != null) {
      return completionCheck;
    }
    return checkPrerequisitesAndExclusions(conn, characterId, rule.accept());
  }

  private static CharacterProfile queryProfileWithClass(Connection conn, int characterId)
      throws SQLException {
    String sql =
        "SELECT ch.level, COALESCE(ci.Id, '') FROM game_character ch "
            + "LEFT JOIN ClassInfo ci ON CAST(ci.ClassType AS INTEGER) = ch.class_id "
            + "WHERE ch.id = ? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? new CharacterProfile(rs.getInt(1), rs.getString(2)) : null;
      }
    }
  }

  private static CharacterProfile queryProfileLevelOnly(Connection conn, int characterId)
      throws SQLException {
    String sql = "SELECT level FROM game_character WHERE id = ? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? new CharacterProfile(rs.getInt(1), "") : null;
      }
    }
  }

  private static L018ActivationResult checkLevelAndClass(
      CharacterProfile profile, QuestRulesDao.Rule rule) {
    QuestRulesDao.Value accept = rule.accept();
    List<String> allowedClasses = accept.child("Classes").strings();
    if (!allowedClasses.isEmpty() && !allowedClasses.contains(profile.classCode())) {
      return L018ActivationResult.reject(
          ErrorCode.CLASS_REQUIRED,
          "class mismatch for " + rule.id() + ": " + profile.classCode());
    }
    return checkLevelBounds(profile.level(), rule, accept.value("Level"));
  }

  private static L018ActivationResult checkLevelBounds(
      int characterLevel, QuestRulesDao.Rule rule, String levelRangeText) {
    if (levelRangeText != null && !levelRangeText.isBlank()) {
      double[] bounds = SdbSectorReader.parseVec(levelRangeText);
      if (bounds == null || bounds.length != 2 || bounds[0] > bounds[1]) {
        return L018ActivationResult.reject(
            ErrorCode.LEVEL_REQUIRED, "invalid level range for " + rule.id());
      }
      if (characterLevel < bounds[0] || (bounds[1] > 0 && characterLevel > bounds[1])) {
        return L018ActivationResult.reject(
            ErrorCode.LEVEL_REQUIRED,
            "level " + characterLevel + " outside " + levelRangeText + " for " + rule.id());
      }
      return null;
    }
    if (rule.level() > 0 && characterLevel < rule.level()) {
      return L018ActivationResult.reject(
          ErrorCode.LEVEL_REQUIRED,
          "level " + characterLevel + " below minLevel " + rule.level() + " for " + rule.id());
    }
    return null;
  }

  private static L018ActivationResult checkCompletionState(
      Connection conn, int characterId, QuestRulesDao.Rule rule) throws SQLException {
    if (hasActiveQuest(conn, characterId, rule.id())) {
      return L018ActivationResult.reject(
          ErrorCode.REPLAY_ALREADY_CONSUMED, "quest already active: " + rule.id());
    }
    boolean blockCompleted =
        isOnceCycle(rule)
            || safeRepeatCount(rule) <= 0
            || isExplicitInacceptableWhenCompleted(rule);
    if (blockCompleted && hasCompletedHistory(conn, characterId, rule.id())) {
      return L018ActivationResult.reject(
          ErrorCode.QUEST_ALREADY_COMPLETED, "quest already completed: " + rule.id());
    }
    return null;
  }

  private static boolean isOnceCycle(QuestRulesDao.Rule rule) {
    String category =
        rule.category() == null ? "" : rule.category().trim().toUpperCase(Locale.ROOT);
    return !"DAILY".equals(category)
        && !"LIMIT_DAILY".equals(category)
        && !"WEEKLY".equals(category)
        && !"REPEAT".equals(category);
  }

  private static int safeRepeatCount(QuestRulesDao.Rule rule) {
    try {
      return rule.repeatCount();
    } catch (NumberFormatException invalid) {
      return 0;
    }
  }

  private static boolean isExplicitInacceptableWhenCompleted(QuestRulesDao.Rule rule) {
    String raw = rule.accept().value("InacceptableWhenCompleted");
    return raw != null && ("true".equalsIgnoreCase(raw.trim()) || "1".equals(raw.trim()));
  }

  private static L018ActivationResult checkPrerequisitesAndExclusions(
      Connection conn, int characterId, QuestRulesDao.Value accept) throws SQLException {
    for (String prior : accept.child("PrecedingQuests").strings()) {
      if (!hasCompletedHistory(conn, characterId, prior)) {
        return L018ActivationResult.reject(
            ErrorCode.PRECEDING_QUEST_REQUIRED, "missing preceding quest: " + prior);
      }
    }
    List<String> alternatives = accept.child("PrecedingQuestsTypeOr").strings();
    if (!alternatives.isEmpty() && !hasAnyCompletedHistory(conn, characterId, alternatives)) {
      return L018ActivationResult.reject(
          ErrorCode.PRECEDING_QUEST_OR_REQUIRED,
          "missing any OR preceding quest: " + String.join(",", alternatives));
    }
    for (String excluded : accept.child("InacceptableQuests").strings()) {
      if (hasCompletedHistory(conn, characterId, excluded)
          || hasActiveQuest(conn, characterId, excluded)) {
        return L018ActivationResult.reject(
            ErrorCode.EXCLUSIVE_QUEST_CONFLICT, "exclusive quest conflict: " + excluded);
      }
    }
    return null;
  }

  private static boolean hasAnyCompletedHistory(
      Connection conn, int characterId, List<String> questIds) throws SQLException {
    for (String questId : questIds) {
      if (hasCompletedHistory(conn, characterId, questId)) {
        return true;
      }
    }
    return false;
  }

  private static boolean hasCompletedHistory(Connection conn, int characterId, String questId)
      throws SQLException {
    if (TradeModels.tableExists(conn, "character_quest_history")
        && exists(
            conn,
            "SELECT 1 FROM character_quest_history WHERE character_id = ? AND quest_id = ? LIMIT 1",
            characterId,
            questId)) {
      return true;
    }
    return TradeModels.tableExists(conn, "character_quest")
        && exists(
            conn,
            "SELECT 1 FROM character_quest WHERE character_id = ? AND quest_id = ? "
                + "AND state = 'COMPLETED' LIMIT 1",
            characterId,
            questId);
  }

  private static boolean hasActiveQuest(Connection conn, int characterId, String questId)
      throws SQLException {
    if (!TradeModels.tableExists(conn, "character_quest")) {
      return false;
    }
    String sql =
        "SELECT 1 FROM character_quest WHERE character_id = ? AND quest_id = ? "
            + "AND state IN ('ACCEPTED', 'COMPLETABLE') LIMIT 1";
    return exists(conn, sql, characterId, questId);
  }

  private static boolean exists(Connection conn, String sql, int characterId, String questId)
      throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setString(2, questId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }
}
