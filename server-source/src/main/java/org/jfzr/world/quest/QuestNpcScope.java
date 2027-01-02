/* 【模块职责】统一普通 NPC 目标的限定关与 ID 写法；保留原 XML 的缺省、空数组及旧冲突三种含义。
 * 【上游入口与下游输出】两个任务 DAO 和只读医生读取原规则、Quest/NpcCondition 及当前任务的已存行。
 * 【线程模型与不变量】仅用调用方事务查询；不增删历史目标，不将缺关卡推为不限关，不处理独立召唤次数。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改形状先复验两种初始化顺序、旧 Id 冲突、空关卡与普通目标反例。
 */

package org.jfzr.world.quest;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import org.jfzr.data.dao.QuestRulesDao.Rule;
import org.jfzr.data.dao.QuestRulesDao.Value;

public final class QuestNpcScope {
  public static final String STAGE = "ApprovedStages";
  public static final String TYPE = "NpcConditionType";
  private static final String NPC = "Apple::StaticDatabase::Quest::Condition::NpcCondition";

  private QuestNpcScope() {}

  private static boolean scalar(String value) {
    return !value.isBlank() && value.indexOf('|') < 0 && value.indexOf(0) < 0;
  }

  private static String singleStage(Value array) {
    if (!array.type().equals("array") || array.children().size() != 1) {
      return "";
    }
    Value stage = array.children().getFirst();
    boolean valid = stage.name().equals("item") && stage.type().equals("wstring")
        && stage.children().isEmpty() && scalar(stage.text());
    return valid ? stage.text() : "";
  }

  private static boolean ordinary(Value goal) {
    return goal.type().equals(NPC) && goal.name().equals("item") && goal.child("Type").type().equals(TYPE)
        && goal.child("Key").type().equals("wstring") && scalar(goal.value("Key"))
        && goal.child("Value").type().equals("uint32") && goal.value("Value").matches("[1-9][0-9]*");
  }

  // An omitted field is not an explicitly empty array. Only a single authored root stage may be inherited.
  public static String stages(Rule rule, Value goal, String configured) {
    if (!configured.isEmpty() || !goal.value("Type").equals("ID") || !goal.child(STAGE).name().isEmpty()
        || goal.children().size() != 3 || !ordinary(goal)) {
      return configured;
    }
    return singleStage(rule.root().child("StageIds"));
  }

  public static String problem(Connection db, long owner, Rule rule) throws SQLException {
    for (Value goal : rule.complete().child("NpcConditions").children()) {
      String type = goal.value("Type");
      if (type.isBlank() || type.equals("NONE")) {
        continue;
      }
      if (type.equals("ID") && goal.child(STAGE).strings().isEmpty() && stages(rule, goal, "").isEmpty()) {
        return STAGE;
      }
      if (type.equals("ID") && goal.value("Key").indexOf('|') >= 0
          && (!isSupportedAlternativeGoal(goal) || hasAmbiguousAlternative(rule, goal))) {
        return TYPE;
      }
      if (isNpcAttributeType(type) && hasInvalidExplicitAttributeStages(goal)) {
        return STAGE;
      }
      if (type.equals("Id") && (!verifiedAlias(db, rule, goal) || storedAlias(db, owner, rule, goal))) {
        return TYPE;
      }
      if (!type.equals("Id") && !QuestCompletionSupport.isSupportedNpcType(type)) {
        return TYPE;
      }
    }
    return "";
  }

  private static boolean hasInvalidExplicitAttributeStages(Value goal) {
    Value approved = goal.child(STAGE);
    if (approved.name().isEmpty()) {
      return false;
    }
    var stages = approved.strings();
    return stages.isEmpty() || stages.stream().anyMatch(stage -> !scalar(stage));
  }

  public static boolean hasUnsupportedType(Value complete) {
    for (Value goal : complete.child("NpcConditions").children()) {
      String type = goal.value("Type");
      if (!type.isBlank()
          && !type.equalsIgnoreCase("NONE")
          && !type.equals("Id")
          && !QuestCompletionSupport.isSupportedNpcType(type)) {
        return true;
      }
    }
    return false;
  }

  private static boolean verifiedAlias(Connection db, Rule rule, Value goal) throws SQLException {
    String stage = singleStage(goal.child(STAGE));
    String key = goal.value("Key");
    if (goal.children().size() != 4 || !ordinary(goal) || stage.isEmpty()
        || !rule.root().child("StageIds").strings().contains(stage)) {
      return false;
    }
    long count = rule.complete().child("NpcConditions").children().stream()
        .filter(other -> key.equals(other.value("Key"))).count();
    if (count != 1) {
      return false;
    }
    String sql = """
        SELECT n.Type,n.Value,n.ApprovedStages,n.src_file,q.src_file,r.source,q.StageIds
        FROM NpcCondition n JOIN Quest q ON n._parent_row_id=CAST(q.row_id AS TEXT)
        JOIN quest_rule_definition r ON r.quest_id=q.Id
        WHERE n._parent_table='Quest' AND n.Key=? AND q.row_id=(
          SELECT row_id FROM Quest WHERE Id=? ORDER BY CASE
          WHEN src_file='Quest/Quest_CN.xml' THEN 0 WHEN src_file='Quest/Quest.xml' THEN 1
          ELSE 2 END,row_id LIMIT 1)
        """;
    try (var query = db.prepareStatement(sql)) {
      query.setString(1, key);
      query.setString(2, rule.id());
      try (var rows = query.executeQuery()) {
        if (!rows.next()) {
          return false;
        }
        String origin = rows.getString(5);
        String roots = String.join("|", rule.root().child("StageIds").strings());
        return origin != null && !origin.isBlank() && origin.equals(rows.getString(4))
            && origin.equals(rows.getString(6)) && roots.equals(rows.getString(7))
            && "Id".equals(rows.getString(1)) && goal.value("Value").equals(rows.getString(2))
            && stage.equals(rows.getString(3)) && !rows.next();
      }
    }
  }

  private static boolean storedAlias(Connection db, long owner, Rule rule, Value goal) throws SQLException {
    String sql = "SELECT 1 FROM character_quest_objective WHERE character_id=? AND quest_id=? "
        + "AND condition_type='Id' AND condition_key=?";
    try (var query = db.prepareStatement(sql)) {
      query.setLong(1, owner);
      query.setString(2, rule.id());
      query.setString(3, goal.value("Key"));
      try (var rows = query.executeQuery()) {
        return rows.next();
      }
    }
  }

  public static boolean matchesAlias(Rule rule, String key, int required, String stage) {
    return rule.complete().child("NpcConditions").children().stream().anyMatch(goal ->
        goal.value("Type").equals("Id") && key.equals(goal.value("Key"))
            && Integer.toString(required).equals(goal.value("Value"))
            && singleStage(goal.child(STAGE)).equals(stage));
  }

  private static final java.util.regex.Pattern NPC_ID = java.util.regex.Pattern.compile("[A-Za-z0-9_]+");

  static int repairUntouchedAliases(Connection db, long owner, Rule rule) throws SQLException {
    int repaired = 0;
    for (Value goal : rule.complete().child("NpcConditions").children()) {
      if (goal.value("Type").equals("Id") && goal.value("Value").equals("1")
          && verifiedAlias(db, rule, goal)) {
        repaired += repairUntouchedAlias(db, owner, rule.id(), goal);
      }
    }
    return repaired;
  }

  private static int repairUntouchedAlias(Connection db, long owner, String quest, Value goal)
      throws SQLException {
    String sql = """
        UPDATE character_quest_objective AS o SET condition_type='ID'
        WHERE o.character_id=? AND o.quest_id=? AND o.condition_type='Id'
          AND o.condition_key=? AND o.required_count=? AND o.remaining_count=o.required_count
          AND o.approved_stages=?
          AND EXISTS(SELECT 1 FROM character_quest q
                     WHERE q.character_id=o.character_id AND q.quest_id=o.quest_id AND q.state='ACCEPTED')
          AND NOT EXISTS(SELECT 1 FROM character_quest_history h
                         WHERE h.character_id=o.character_id AND h.quest_id=o.quest_id)
          AND NOT EXISTS(SELECT 1 FROM character_quest_reward_event e
                         WHERE e.character_id=o.character_id AND e.quest_id=o.quest_id AND e.event='COMPLETE')
          AND NOT EXISTS(SELECT 1 FROM character_quest_objective approved
                         WHERE approved.character_id=o.character_id AND approved.quest_id=o.quest_id
                           AND approved.condition_type='ID' AND approved.condition_key=o.condition_key)
        """;
    try (var repair = db.prepareStatement(sql)) {
      repair.setLong(1, owner);
      repair.setString(2, quest);
      repair.setString(3, goal.value("Key"));
      repair.setInt(4, 1);
      repair.setString(5, singleStage(goal.child(STAGE)));
      return repair.executeUpdate();
    }
  }

  public record Alternative(String key, String stages) {}

  /** A typed one-kill list stays one objective, with the same persisted key and allowed stages. */
  public static Alternative alternative(Rule rule, String stage, String target) {
    if (rule == null || !npcId(target)) {
      return new Alternative(null, null);
    }
    Alternative chosen = new Alternative(null, null);
    for (Value goal : rule.complete().child("NpcConditions").children()) {
      var result = authoredAlternative(goal, stage, target);
      if (result.key() == null) {
        continue;
      }
      if (chosen.key() != null) { // Ambiguous shapes are not expanded.
        return new Alternative(null, null);
      }
      chosen = result;
    }
    return chosen;
  }

  private static boolean isSupportedAlternativeGoal(Value goal) {
    if (goal == null || !goal.name().equals("item") || !goal.type().equals(NPC)
        || goal.children().size() != 4
        || !goal.child("Type").type().equals(TYPE) || !goal.value("Type").equals("ID")
        || !goal.child("Key").type().equals("wstring")
        || !goal.child("Value").type().equals("uint32") || !goal.value("Value").equals("1")) {
      return false;
    }
    var stages = goal.child(STAGE);
    var names = stages.strings();
    if (!stages.type().equals("array") || names.isEmpty()
        || names.size() != stages.children().size()
        || !names.stream().allMatch(QuestNpcScope::npcId)) {
      return false;
    }
    for (Value item : stages.children()) {
      if (!item.name().equals("item") || !item.type().equals("wstring") || !item.children().isEmpty()) {
        return false;
      }
    }
    var key = goal.value("Key");
    if (key.indexOf('|') < 0) {
      return false;
    }
    var keys = java.util.Arrays.asList(key.split("\\|", -1));
    return keys.size() >= 2 && keys.stream().allMatch(QuestNpcScope::npcId);
  }

  private static boolean hasAmbiguousAlternative(Rule rule, Value goal) {
    if (rule == null || !isSupportedAlternativeGoal(goal)) {
      return false;
    }
    var goalStages = goal.child(STAGE).strings();
    var goalKeys = java.util.Arrays.asList(goal.value("Key").split("\\|", -1));
    int matches = 0;
    for (Value other : rule.complete().child("NpcConditions").children()) {
      if (!isSupportedAlternativeGoal(other)) {
        continue;
      }
      var otherStages = other.child(STAGE).strings();
      var otherKeys = java.util.Arrays.asList(other.value("Key").split("\\|", -1));
      if (sharesAny(goalStages, otherStages) && sharesAny(goalKeys, otherKeys) && ++matches > 1) {
        return true;
      }
    }
    return false;
  }

  private static boolean sharesAny(java.util.List<String> left, java.util.List<String> right) {
    for (String item : left) {
      if (right.contains(item)) {
        return true;
      }
    }
    return false;
  }

  private static Alternative authoredAlternative(Value goal, String stage, String target) {
    if (!isSupportedAlternativeGoal(goal)) {
      return new Alternative(null, null);
    }
    var names = goal.child(STAGE).strings();
    var key = goal.value("Key");
    var keys = java.util.Arrays.asList(key.split("\\|", -1));
    if (!names.contains(stage) || !keys.contains(target)) {
      return new Alternative(null, null);
    }
    return new Alternative(key, String.join("|", names));
  }

  private static boolean npcId(String value) {
    return value != null && NPC_ID.matcher(value).matches();
  }

  public record Backfill(String stages, int requiredCount) {
    public static final Backfill NONE = new Backfill("", 0);
  }

  private static boolean isNpcIdType(String type) {
    return "ID".equals(type) || "Id".equals(type);
  }

  private static boolean isNpcAttributeType(String type) {
    if (type == null || type.isBlank()) {
      return false;
    }
    String upper = type.toUpperCase(java.util.Locale.ROOT);
    return !"ID".equals(upper) && QuestCompletionSupport.isSupportedNpcType(upper);
  }

  private static boolean permitsAttributeStage(Value goal, String stage) {
    Value approved = goal.child(STAGE);
    if (approved.name().isEmpty()) {
      return true;
    }
    String configured = String.join("|", approved.strings());
    return !configured.isEmpty() && containsStage(configured, stage);
  }

  public static boolean containsStage(String approvedStages, String stage) {
    if (approvedStages == null || approvedStages.isBlank()
        || stage == null || stage.isBlank() || stage.indexOf('|') >= 0) {
      return false;
    }
    for (String item : approvedStages.split("\\|", -1)) {
      if (!item.isBlank() && item.equals(stage)) {
        return true;
      }
    }
    return false;
  }

  public static String authoritativeStages(Rule rule, Value goal) {
    if (rule == null || goal == null || !isNpcIdType(goal.value("Type"))) {
      return "";
    }
    return stages(rule, goal, String.join("|", goal.child(STAGE).strings()));
  }

  public static String authoritativeStages(Rule rule, String key, int required, String stage) {
    if (rule == null || key == null || key.isBlank() || stage == null || stage.isBlank()) {
      return "";
    }
    for (Value goal : matchingGoals(rule, key, required)) {
      String resolved = authoritativeStages(rule, goal);
      if (containsStage(resolved, stage)) {
        return resolved;
      }
    }
    return "";
  }

  public static Backfill backfillForKill(Rule rule, String stage, String key) {
    if (rule == null || key == null || key.isBlank() || stage == null || stage.isBlank()) {
      return Backfill.NONE;
    }
    var byKey = matchingGoals(rule, key, 0);
    boolean multiKey = byKey.size() > 1;
    String matchedStages = "";
    int matchedRequired = 0;
    for (Value goal : byKey) {
      String resolved = authoritativeStages(rule, goal);
      if (!containsStage(resolved, stage)) {
        continue;
      }
      int goalRequired = multiKey ? parsePositiveInt(goal.value("Value")) : 0;
      if ((multiKey && goalRequired <= 0)
          || (!matchedStages.isEmpty()
              && (!matchedStages.equals(resolved) || matchedRequired != goalRequired))) {
        return Backfill.NONE;
      }
      matchedStages = resolved;
      matchedRequired = goalRequired;
    }
    return matchedStages.isEmpty() ? Backfill.NONE : new Backfill(matchedStages, matchedRequired);
  }

  private static java.util.List<Value> matchingGoals(Rule rule, String key, int required) {
    var byKey = rule.complete().child("NpcConditions").children().stream()
        .filter(goal -> isNpcIdType(goal.value("Type")) && key.equals(goal.value("Key"))).toList();
    if (byKey.size() <= 1 || required <= 0) {
      return byKey;
    }
    String requiredText = Integer.toString(required);
    return byKey.stream().filter(goal -> requiredText.equals(goal.value("Value"))).toList();
  }

  private static int parsePositiveInt(String text) {
    return text != null && text.matches("[1-9][0-9]*") ? Integer.parseInt(text) : 0;
  }

  public static boolean permits(Connection db, long owner, Rule rule, String stage, String key)
      throws SQLException {
    if (rule == null || stage == null || stage.isBlank() || stage.indexOf('|') >= 0
        || key == null || key.isBlank()) {
      return false;
    }
    if (!problem(db, owner, rule).isEmpty()) {
      return false;
    }
    for (Value goal : rule.complete().child("NpcConditions").children()) {
      String type = goal.value("Type");
      if (isNpcIdType(type) && key.equals(goal.value("Key"))
          && containsStage(authoritativeStages(rule, goal), stage)) {
        return true;
      }
      if (isNpcAttributeType(type) && permitsAttributeStage(goal, stage)) {
        return true;
      }
    }
    return alternative(rule, stage, key).key() != null;
  }

  static int repairUntouchedStages(Connection db, long owner, Rule rule) throws SQLException {
    int repaired = 0;
    if (!hasBlankLegacyStage(db, owner, rule) || !preservesHistoricalAdmission(db, owner, rule)) {
      return repaired;
    }
    for (Value goal : rule.complete().child("NpcConditions").children()) {
      String stage = stages(rule, goal, "");
      if (!stage.isEmpty() && goal.value("Value").equals("1") && exactInheritedStage(db, rule, goal, stage)) {
        repaired += repairUntouchedStage(db, owner, rule.id(), goal.value("Key"), stage);
      }
    }
    return repaired;
  }

  private static final java.util.regex.Pattern LEGACY_LEVEL =
      java.util.regex.Pattern.compile("[(]([1-9][0-9]{0,2}),([1-9][0-9]{0,2})[)]");

  private static boolean preservesHistoricalAdmission(Connection db, long owner, Rule rule)
      throws SQLException {
    var accept = rule.accept();
    // Narrow recovery only: an authored integral range with mandatory recorded predecessors.
    var range = LEGACY_LEVEL.matcher(accept.value("Level").replace(" ", ""));
    var prior = accept.child("PrecedingQuests").strings();
    if (!range.matches() || prior.isEmpty()
        || !accept.child("Classes").strings().isEmpty() || !accept.child("Items").pairs().isEmpty()
        || !accept.child("Licenses").pairs().isEmpty()
        || !accept.child("PrecedingQuestsTypeOr").strings().isEmpty()
        || !accept.child("InacceptableQuests").strings().isEmpty()) {
      return false;
    }
    String sql = """
        SELECT 1 FROM game_character ch JOIN character_quest_history h ON h.character_id=ch.id
        WHERE ch.id=? AND ch.level BETWEEN ? AND ? AND h.quest_id=? AND h.state='COMPLETED'
        """;
    try (var lookup = db.prepareStatement(sql)) {
      lookup.setLong(1, owner);
      lookup.setInt(2, Integer.parseInt(range.group(1)));
      lookup.setInt(3, Integer.parseInt(range.group(2)));
      for (String required : prior) {
        lookup.setString(4, required);
        if (!hasRow(lookup)) {
          return false;
        }
      }
    }
    return true;
  }

  private static boolean exactInheritedStage(Connection db, Rule rule, Value goal, String stage)
      throws SQLException {
    String key = goal.value("Key");
    long equalKeys = rule.complete().child("NpcConditions").children().stream()
        .filter(other -> key.equals(other.value("Key"))).count();
    if (equalKeys != 1) {
      return false;
    }
    String sql = """
        SELECT n.Type,n.Value,n.ApprovedStages,n.src_file,q.src_file,r.source,q.StageIds
        FROM NpcCondition n JOIN Quest q ON n._parent_row_id=CAST(q.row_id AS TEXT)
        JOIN quest_rule_definition r ON r.quest_id=q.Id
        WHERE n._parent_table='Quest' AND n.Key=? AND q.row_id=(
          SELECT row_id FROM Quest WHERE Id=? ORDER BY CASE
          WHEN src_file='Quest/Quest_CN.xml' THEN 0 WHEN src_file='Quest/Quest.xml' THEN 1
          ELSE 2 END,row_id LIMIT 1)
        """;
    try (var query = db.prepareStatement(sql)) {
      query.setString(1, key);
      query.setString(2, rule.id());
      try (var rows = query.executeQuery()) {
        if (!rows.next()) {
          return false;
        }
        String origin = rows.getString(5);
        return ("Quest/Quest_CN.xml".equals(origin) || "Quest/Quest.xml".equals(origin))
            && origin.equals(rows.getString(4)) && origin.equals(rows.getString(6))
            && stage.equals(rows.getString(7)) && "ID".equals(rows.getString(1))
            && "1".equals(rows.getString(2)) && rows.getString(3) == null && !rows.next();
      }
    }
  }

  private static int repairUntouchedStage(Connection db, long owner, String quest, String npc, String stage)
      throws SQLException {
    String sql = """
        UPDATE character_quest_objective AS o SET approved_stages=?
        WHERE o.character_id=? AND o.quest_id=? AND o.condition_type='ID'
          AND o.condition_key=? AND o.required_count=1 AND o.remaining_count=1 AND o.approved_stages=''
          AND EXISTS(SELECT 1 FROM character_quest q
                     WHERE q.character_id=o.character_id AND q.quest_id=o.quest_id AND q.state='ACCEPTED')
          AND NOT EXISTS(SELECT 1 FROM character_quest_history h
                         WHERE h.character_id=o.character_id AND h.quest_id=o.quest_id)
          AND NOT EXISTS(SELECT 1 FROM character_quest_reward_event e
                         WHERE e.character_id=o.character_id AND e.quest_id=o.quest_id AND e.event='COMPLETE')
        """;
    try (var repair = db.prepareStatement(sql)) {
      repair.setString(1, stage);
      repair.setLong(2, owner);
      repair.setString(3, quest);
      repair.setString(4, npc);
      return repair.executeUpdate();
    }
  }

  public static boolean hasBlankLegacyStage(Connection db, long owner, Rule rule) throws SQLException {
    var goals = rule.complete().child("NpcConditions").children().stream()
        .filter(goal -> !stages(rule, goal, "").isEmpty()).iterator();
    if (!goals.hasNext()) {
      return false;
    }
    String sql = "SELECT 1 FROM character_quest_objective WHERE character_id=? AND quest_id=? "
        + "AND condition_type='ID' AND condition_key=? AND approved_stages=''";
    try (var query = db.prepareStatement(sql)) {
      query.setLong(1, owner);
      query.setString(2, rule.id());
      while (goals.hasNext()) {
        query.setString(3, goals.next().value("Key"));
        if (hasRow(query)) {
          return true;
        }
      }
    }
    return false;
  }

  private static boolean hasRow(PreparedStatement query) throws SQLException {
    try (var rows = query.executeQuery()) {
      return rows.next();
    }
  }
}
