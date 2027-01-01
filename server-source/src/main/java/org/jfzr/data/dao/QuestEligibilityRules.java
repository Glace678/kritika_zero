// 【模块职责】读取职业、等级、周期与历史，计算原条件允许或拒绝的原因。
// 【上游入口与下游输出】同一原版业务接口读取原有 SQLite 表；不改变表结构、返回码或客户端协议。
// 【线程模型与不变量】沿用每次调用的数据库连接和事务边界，不能越过角色与账号归属。
// 【安全修改指南（供人类与轻量 AI 阅读）】改结算或查询同时检查成功、拒绝和回滚路径，不使用真实存档。
package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.util.List;
import java.util.Locale;
import org.jfzr.feature.DailyGrants;
import org.jfzr.world.quest.QuestNpcScope;

public final class QuestEligibilityRules {
  private QuestEligibilityRules() {}

  static QuestRuntimeDao.Role role(Connection inputConnection, long roleId)
      throws Exception {
    QuestRuntimeDao.Role currentRole;
    try (PreparedStatement findGameCharacter =
        inputConnection.prepareStatement(
            "SELECT ch.level,ci.Id,ci.EquipCategories,ch.gold FROM game_character ch JOIN ClassInfo"
                + " ci ON CAST(ci.ClassType AS INTEGER)=ch.class_id WHERE ch.id=? LIMIT 1")) {
      findGameCharacter.setLong(1, roleId);

      try (ResultSet currentRows = findGameCharacter.executeQuery()) {
        if (!currentRows.next()) {
          throw new IllegalArgumentException("Unknown quest character");
        }

        currentRole =
            new QuestRuntimeDao.Role(
                currentRows.getInt(1),
                currentRows.getString(2),
                currentRows.getString(3),
                currentRows.getLong(4));
      }
    }

    return currentRole;
  }

  static QuestRuntimeDao.Role roleForTargetClass(
      Connection db, QuestRuntimeDao.Role currentRole, String targetClassCode) throws Exception {
    if (targetClassCode == null || targetClassCode.isBlank()) {
      return currentRole;
    }
    String sql = "SELECT Id,EquipCategories FROM ClassInfo WHERE Id=? ORDER BY row_id LIMIT 1";
    try (PreparedStatement query = db.prepareStatement(sql)) {
      query.setString(1, targetClassCode.trim());
      try (ResultSet rows = query.executeQuery()) {
        if (!rows.next()) {
          throw new IllegalArgumentException("Unknown promotion target class: " + targetClassCode);
        }
        return new QuestRuntimeDao.Role(
            currentRole.level(), rows.getString(1), rows.getString(2), currentRole.gold());
      }
    }
  }

  static boolean hasHistory(
      Connection inputConnection, long hasHistoryId, String hasHistoryKey) throws Exception {
    String sql = "SELECT EXISTS(SELECT 1 FROM character_quest_history WHERE character_id=? AND quest_id=?)";
    return number(inputConnection, sql, hasHistoryId, hasHistoryKey) != 0;
  }

  static String weeklyCycle(LocalDate day) {
    return DailyGrants.businessWeek(day).toString();
  }

  static String legacyWeeklyCycle(LocalDate day) {
    LocalDate officialWeekStart = DailyGrants.businessWeek(day);
    LocalDate legacyMonday = officialWeekStart.plusDays(4);
    return day.isBefore(legacyMonday) ? null : day.with(DayOfWeek.MONDAY).toString();
  }

  public static String cycle(
      Connection inputConnection, long cycleId, QuestRulesDao.Rule inputRule) throws Exception {
    return cycle(inputConnection, cycleId, inputRule, DailyGrants.businessDay());
  }

  public static String cycle(
      Connection inputConnection, long cycleId, QuestRulesDao.Rule inputRule, LocalDate day)
      throws Exception {
    String currentCategory = normalizeCategory(inputRule.category());

    return switch (currentCategory) {
      case "DAILY", "LIMIT_DAILY" -> day.toString();
      case "WEEKLY" -> weeklyCycle(day);
      case "REPEAT" ->
          Long.toString(
              number(
                  inputConnection,
                  "SELECT COUNT(*) FROM character_quest_reward_event WHERE character_id=? AND"
                      + " quest_id=? AND event='COMPLETE'",
                  cycleId,
                  inputRule.id()));
      default -> "once";
    };
  }

  /**
   * 供 0x64AD（接取道具申请）复用的权威前置资格校验：复用职业、等级、周期/重复上限、前置/互斥任务与关卡许可证校验，
   * 刻意跳过 AcceptCondition/Items 持有量门槛并允许 AcceptingItems 节点。
   * 当 AcceptCondition/Level 为空时与主线 roleConditionFailure 契约一致，不以 rule.level() 隐式拦挡。
   */
  public static String acceptingItemEligibilityFailure(
      Connection db, long owner, QuestRulesDao.Rule rule, String cycle, LocalDate day)
      throws Exception {
    if (rule == null) {
      return "UNKNOWN_QUEST";
    }
    LocalDate effectiveDay = day == null ? DailyGrants.businessDay() : day;
    String effectiveCycle = cycle == null ? cycle(db, owner, rule, effectiveDay) : cycle;
    String roleFailure = roleConditionFailure(db, owner, rule, false);
    if (!roleFailure.isEmpty()) {
      return roleFailure;
    }
    String cycleFailure = cycleHistoryFailure(db, owner, rule, effectiveCycle, effectiveDay, true);
    if (!cycleFailure.isEmpty()) {
      return cycleFailure;
    }
    var accept = rule.accept();
    String historyFailure = questHistoryFailure(db, owner, accept, true);
    if (!historyFailure.isEmpty()) {
      return historyFailure;
    }
    String licenseFailure = licenseRequirementsFailure(db, owner, accept);
    return licenseFailure.isEmpty() ? unsupportedAcceptConditionFailure(accept, true) : licenseFailure;
  }

  static boolean eligible(
      Connection inputConnection, long eligibleId, QuestRulesDao.Rule inputRule, boolean enabled)
      throws Exception {
    return eligibilityFailure(inputConnection, eligibleId, inputRule, enabled).isEmpty();
  }

  static boolean eligible(Connection inputConnection, long eligibleId, QuestRulesDao.Rule inputRule,
      boolean enabled, String cycle) throws Exception {
    return eligibilityFailure(inputConnection, eligibleId, inputRule, enabled, cycle).isEmpty();
  }

  static String roleConditionFailure(Connection db, long owner, QuestRulesDao.Rule rule,
      boolean allowAboveMaximum) throws Exception {
    if (rule == null) {
      return "UNKNOWN_QUEST";
    }
    var actor = role(db, owner);
    var accept = rule.accept();
    var classes = accept.child("Classes").strings();
    if (!classes.isEmpty() && !classes.contains(actor.classCode())) {
      return "CLASS_REQUIRED|" + actor.classCode();
    }
    String range = accept.value("Level");
    double[] bounds = QuestRuntimeDao.questLevelBounds(range);
    if (bounds != null) {
      if (bounds.length == 0) {
        return "UNSUPPORTED_LEVEL_RANGE";
      }
      if (actor.level() < bounds[0] || (!allowAboveMaximum && actor.level() > bounds[1])) {
        return "ACCEPT_LEVEL_REQUIRED|" + actor.level() + "|" + range;
      }
    }
    return "";
  }

  static String eligibilityFailure(Connection db, long owner, QuestRulesDao.Rule rule,
      boolean allowAboveMaximum) throws Exception {
    return eligibilityFailure(db, owner, rule, allowAboveMaximum, DailyGrants.businessDay());
  }

  static String eligibilityFailure(Connection db, long owner, QuestRulesDao.Rule rule,
      boolean allowAboveMaximum, LocalDate day) throws Exception {
    if (rule == null) {
      return "UNKNOWN_QUEST";
    }
    return eligibilityFailure(
        db, owner, rule, allowAboveMaximum, cycle(db, owner, rule, day), day);
  }

  static String eligibilityFailure(Connection db, long owner, QuestRulesDao.Rule rule,
      boolean allowAboveMaximum, String cycle) throws Exception {
    return eligibilityFailure(db, owner, rule, allowAboveMaximum, cycle, DailyGrants.businessDay());
  }

  private static String eligibilityFailure(Connection db, long owner, QuestRulesDao.Rule rule,
      boolean allowAboveMaximum, String cycle, LocalDate day) throws Exception {
    if (rule == null) {
      return "UNKNOWN_QUEST";
    }
    String npcProblem = QuestNpcScope.problem(db, owner, rule);
    if (!npcProblem.isEmpty()) {
      return "ACCEPT_CONDITION_UNSUPPORTED|" + npcProblem;
    }
    if (QuestCollectionProgress.hasUnsupportedHitCondition(rule.complete())) {
      return "ACCEPT_CONDITION_UNSUPPORTED|GotHitBySpecificNpcs";
    }
    String roleFailure = roleConditionFailure(db, owner, rule, allowAboveMaximum);
    if (!roleFailure.isEmpty()) {
      return roleFailure;
    }
    String cycleFailure = cycleHistoryFailure(db, owner, rule, cycle, day);
    if (!cycleFailure.isEmpty()) {
      return cycleFailure;
    }
    var accept = rule.accept();
    String preceding = questHistoryFailure(db, owner, accept);
    return preceding.isEmpty() ? questRequirementsFailure(db, owner, accept) : preceding;
  }

  static String completionHistoryFailure(
      Connection db, long owner, QuestRulesDao.Rule rule, String cycle) throws Exception {
    return completionHistoryFailure(db, owner, rule, cycle, DailyGrants.businessDay());
  }

  static String completionHistoryFailure(
      Connection db, long owner, QuestRulesDao.Rule rule, String cycle, LocalDate day)
      throws Exception {
    String cycleFailure = cycleHistoryFailure(db, owner, rule, cycle, day);
    if (!cycleFailure.isEmpty()) {
      return cycleFailure;
    }
    for (String other : rule.accept().child("InacceptableQuests").strings()) {
      if (hasHistory(db, owner, other)) {
        return "EXCLUSIVE_QUEST_ACTIVE|" + other;
      }
    }
    return "";
  }

  private static String cycleHistoryFailure(
      Connection db, long owner, QuestRulesDao.Rule rule, String cycle, LocalDate day)
      throws Exception {
    return cycleHistoryFailure(db, owner, rule, cycle, day, false);
  }

  private static String cycleHistoryFailure(
      Connection db,
      long owner,
      QuestRulesDao.Rule rule,
      String cycle,
      LocalDate day,
      boolean includeUnarchivedCompleted)
      throws Exception {
    boolean blockAfterComplete =
        "once".equals(cycle) || truth(rule.accept().value("InacceptableWhenCompleted"));
    if (blockAfterComplete
        && hasCompletedOrArchived(db, owner, rule.id(), includeUnarchivedCompleted)) {
      return "QUEST_ALREADY_COMPLETED";
    }
    if ("REPEAT".equals(normalizeCategory(rule.category())) && repeatLimitReached(rule, cycle)) {
      return "QUEST_REPEAT_LIMIT";
    }
    if (hasCompletedCycle(db, owner, rule, cycle, day)) {
      return "QUEST_CYCLE_COMPLETED";
    }
    return "";
  }

  private static boolean hasCompletedCycle(
      Connection db, long owner, QuestRulesDao.Rule rule, String cycle, LocalDate day)
      throws Exception {
    String completed = "SELECT COUNT(*) FROM character_quest_reward_event WHERE character_id=?"
        + " AND quest_id=? AND event='COMPLETE' AND cycle=?";
    if (number(db, completed, owner, rule.id(), cycle) > 0) {
      return true;
    }
    if (!"WEEKLY".equals(normalizeCategory(rule.category()))) {
      return false;
    }
    String legacyCycle = legacyWeeklyCycle(day);
    return legacyCycle != null
        && !legacyCycle.equals(cycle)
        && number(db, completed, owner, rule.id(), legacyCycle) > 0;
  }

  private static String normalizeCategory(String category) {
    return category == null ? "" : category.trim().toUpperCase(Locale.ROOT);
  }

  private static boolean hasCompletedOrArchived(
      Connection db, long owner, String questId, boolean includeUnarchivedCompleted)
      throws Exception {
    if (hasHistory(db, owner, questId)) {
      return true;
    }
    if (!includeUnarchivedCompleted) {
      return false;
    }
    String sql =
        "SELECT EXISTS(SELECT 1 FROM character_quest WHERE character_id=? AND quest_id=?"
            + " AND state='COMPLETED')";
    return number(db, sql, owner, questId) != 0;
  }

  private static boolean repeatLimitReached(QuestRulesDao.Rule rule, String cycle) {
    int limit = rule.repeatCount();
    return limit > 0 && Long.parseLong(cycle) >= limit;
  }

  static int setting(Connection inputConnection, String settingKey) throws Exception {
    int currentNumber;
    try (PreparedStatement findGameplaySetting =
        inputConnection.prepareStatement("SELECT value FROM gameplay_setting WHERE key=?")) {
      findGameplaySetting.setString(1, settingKey);

      try (ResultSet currentRows = findGameplaySetting.executeQuery()) {
        if (!currentRows.next()) {
          throw new IllegalStateException("Missing " + settingKey);
        }

        currentNumber = Integer.parseInt(currentRows.getString(1));
      }
    }

    return currentNumber;
  }

  static long number(Connection inputConnection, String numberKey, Object... arguments)
      throws Exception {
    long identifier;
    try (PreparedStatement currentStatement = inputConnection.prepareStatement(numberKey)) {
      for (int currentIndex = 0; currentIndex < arguments.length; currentIndex++) {
        currentStatement.setObject(currentIndex + 1, arguments[currentIndex]);
      }

      try (ResultSet currentRows = currentStatement.executeQuery()) {
        identifier = currentRows.next() ? currentRows.getLong(1) : 0L;
      }
    }

    return identifier;
  }

  static boolean truth(String truthKey) {
    return truthKey.equalsIgnoreCase("true") || truthKey.equals("1");
  }

  static String questHistoryFailure(Connection db, long owner, QuestRulesDao.Value accept)
      throws Exception {
    return questHistoryFailure(db, owner, accept, false);
  }

  private static String questHistoryFailure(
      Connection db, long owner, QuestRulesDao.Value accept, boolean includeUnarchivedCompleted)
      throws Exception {
    for (String prior : accept.child("PrecedingQuests").strings()) {
      if (!hasCompletedOrArchived(db, owner, prior, includeUnarchivedCompleted)) {
        return "PRECEDING_QUEST_REQUIRED|" + prior;
      }
    }
    var alternatives = accept.child("PrecedingQuestsTypeOr").strings();
    if (!alternatives.isEmpty()
        && !hasAnyHistory(db, owner, alternatives, includeUnarchivedCompleted)) {
      return "PRECEDING_QUEST_OR_REQUIRED|" + String.join(",", alternatives);
    }
    String active = "SELECT COUNT(*) FROM character_quest WHERE character_id=? AND quest_id=?"
        + " AND state IN ('ACCEPTED','COMPLETABLE')";
    for (String other : accept.child("InacceptableQuests").strings()) {
      if (hasCompletedOrArchived(db, owner, other, includeUnarchivedCompleted)
          || number(db, active, owner, other) > 0) {
        return "EXCLUSIVE_QUEST_ACTIVE|" + other;
      }
    }
    return "";
  }

  private static boolean hasAnyHistory(
      Connection db, long owner, List<String> alternatives, boolean includeUnarchivedCompleted)
      throws Exception {
    for (String alternative : alternatives) {
      if (hasCompletedOrArchived(db, owner, alternative, includeUnarchivedCompleted)) {
        return true;
      }
    }
    return false;
  }

  static String questRequirementsFailure(Connection db, long owner, QuestRulesDao.Value accept)
      throws Exception {
    for (var item : accept.child("Items").pairs().entrySet()) {
      if (RewardInventory.count(db, owner, item.getKey()) < Long.parseLong(item.getValue())) {
        return "ACCEPT_ITEM_REQUIRED|" + item.getKey() + "|" + item.getValue();
      }
    }
    String licenseFailure = licenseRequirementsFailure(db, owner, accept);
    return licenseFailure.isEmpty() ? unsupportedAcceptConditionFailure(accept, false) : licenseFailure;
  }

  private static String licenseRequirementsFailure(
      Connection db, long owner, QuestRulesDao.Value accept) throws Exception {
    String license = "SELECT COUNT(*) FROM character_stage_license WHERE character_id=?"
        + " AND stage_id=? AND difficulty=?";
    for (var required : accept.child("Licenses").pairs().entrySet()) {
      if (number(db, license, owner, required.getKey(), required.getValue()) == 0) {
        return "ACCEPT_LICENSE_REQUIRED|" + required.getKey() + "|" + required.getValue();
      }
    }
    return "";
  }

  private static String unsupportedAcceptConditionFailure(
      QuestRulesDao.Value accept, boolean allowAcceptingItems) {
    for (var condition : accept.children()) {
      if (allowAcceptingItems && "AcceptingItems".equals(condition.name())) {
        continue;
      }
      if (!QuestRuntimeDao.KNOWN_ACCEPT_FIELDS.contains(condition.name())
          && QuestRuntimeDao.meaningful(condition)) {
        return "ACCEPT_CONDITION_UNSUPPORTED|" + condition.name();
      }
    }
    return "";
  }
}
