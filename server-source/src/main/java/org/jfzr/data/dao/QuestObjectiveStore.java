// 【模块职责】绑定任务目标、读取召唤条件并原子更新实际击杀进度。
// 【上游入口与下游输出】同一原版业务接口读取原有 SQLite 表；不改变表结构、返回码或客户端协议。
// 【线程模型与不变量】沿用每次调用的数据库连接和事务边界，不能越过角色与账号归属。
// 【安全修改指南（供人类与轻量 AI 阅读）】改结算或查询同时检查成功、拒绝和回滚路径，不使用真实存档。
package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import org.jfzr.feature.WriteTxn;
import org.jfzr.world.quest.QuestCompletionSupport;
import org.jfzr.world.quest.QuestNpcScope;
import org.jfzr.world.quest.QuestSummonRequirement;

final class QuestObjectiveStore {
  record PopLocation(String stage, String sector, int ordinal) {}

  static String npcForPopInfo(QuestDao owner, String stage, String sector, int ordinal) {
    if (stage == null || sector == null || ordinal < 0) {
      return null;
    }
    var location = new PopLocation(stage, sector, ordinal);
    return owner.popNpcCache.computeIfAbsent(location, key -> readPopNpc(owner, key));
  }

  private static String readPopNpc(QuestDao owner, PopLocation key) {
    String sql = "SELECT p.NpcId FROM PopInfo p JOIN Sector s ON p._parent_table='Sector'"
                            + " AND p._parent_row_id=CAST(s.row_id AS TEXT) JOIN StageInfo t ON"
                            + " s._parent_table='StageInfo' AND s._parent_row_id=CAST(t.row_id AS"
                            + " TEXT) WHERE t.Id=? AND s.Id=? AND CAST(p._ordinal AS INTEGER)=?"
                            + " ORDER BY t.row_id,s.row_id,p.row_id LIMIT 1";
    try (var connection = owner.db.open(); var query = connection.prepareStatement(sql)) {
      query.setString(1, key.stage());
      query.setString(2, key.sector());
      query.setInt(3, key.ordinal());
      try (var result = query.executeQuery()) {
        return result.next() ? result.getString(1) : null;
      }
    } catch (Exception failure) {
      throw new IllegalStateException("Resolve quest NPC failed", failure);
    }
  }

  static Optional<QuestSummonRequirement> summon(
      Connection connection, QuestDao.Def definition, ResultSet row) throws java.sql.SQLException {
    if (row.getString(3) != null || row.getString(1) != null || row.getString(2) != null) {
      return Optional.empty();
    }
    // Older schemas need no extra column to read an ordinary objective.
    String sql = "SELECT SummonNpcHuntingCount FROM NpcCondition WHERE row_id=? "
        + "AND _parent_table='Quest' AND _parent_row_id=? AND Type IS NULL AND Key IS NULL AND Value IS NULL";
    try (var query = connection.prepareStatement(sql)) {
      query.setLong(1, row.getLong(5));
      query.setString(2, Long.toString(definition.rowId()));
      try (var result = query.executeQuery()) {
        if (!result.next()) {
          throw new IllegalStateException("Missing NPC condition row");
        }
        return QuestSummonRequirement.read(result.getString(1), row.getString(4));
      }
    }
  }

  static boolean unresolved(List<QuestDao.Objective> goals) {
    for (var goal : goals) {
      if (goal.summon() != null) {
        continue;
      }
      String type = goal.type();
      if (isEmptyOrNoneType(type)) {
        return true;
      }
      if ("ID".equals(type) && (goal.approvedStages() == null || goal.approvedStages().isBlank())) {
        return true;
      }
      if ("ID".equalsIgnoreCase(type) && !"ID".equals(type) && !"Id".equals(type)) {
        return true;
      }
      if (!"Id".equals(type) && !QuestCompletionSupport.isSupportedNpcType(type)) {
        return true;
      }
    }
    return false;
  }

  private static boolean isEmptyOrNoneType(String type) {
    return type == null || type.isBlank() || "NONE".equalsIgnoreCase(type);
  }

  private static boolean isTrivialPlaceholder(String key, String value) {
    boolean trivialKey = key == null || key.isBlank()
        || "0".equals(key.trim()) || "NONE".equalsIgnoreCase(key.trim());
    boolean trivialValue = value == null || value.isBlank() || "0".equals(value.trim());
    return trivialKey && trivialValue;
  }

  static boolean unsafeAlias(
      Connection connection, long owner, String quest, List<QuestDao.Objective> goals) throws Exception {
    if (goals.stream().noneMatch(goal -> "Id".equals(goal.type()))) {
      return false;
    }
    var rule = QuestRulesDao.find(connection, quest);
    if (rule == null || !QuestNpcScope.problem(connection, owner, rule).isEmpty()) {
      return true;
    }
    return goals.stream().filter(goal -> "Id".equals(goal.type()))
        .anyMatch(goal -> !QuestNpcScope.matchesAlias(rule, goal.key(), goal.required(), goal.approvedStages()));
  }

  static List<QuestDao.Objective> killConditions(QuestDao owner, QuestDao.Def def) {
    var entries = new ArrayList<QuestDao.Objective>();
    String sql = "SELECT Type, Key, Value, ApprovedStages, row_id FROM NpcCondition WHERE"
        + " _parent_table='Quest' AND _parent_row_id=? ORDER BY CAST(_ordinal AS INTEGER), row_id";
    try (var connection = owner.db.open(); var query = connection.prepareStatement(sql)) {
      query.setString(1, Long.toString(def.rowId()));
      try (var rows = query.executeQuery()) {
        while (rows.next()) {
          var objective = readObjective(connection, def, rows);
          if (objective != null) {
            entries.add(objective);
          }
        }
      }
      return List.copyOf(entries);
    } catch (Exception failure) {
      throw new IllegalStateException("Read quest objectives: " + def.questId(), failure);
    }
  }

  private static QuestDao.Objective readObjective(Connection connection, QuestDao.Def def,
      ResultSet row) throws SQLException {
    var special = summon(connection, def, row);
    if (special.isPresent()) {
      return new QuestDao.Objective(special.get());
    }
    String rawType = row.getString(1);
    String rawKey = row.getString(2);
    String rawValue = row.getString(3);
    String stages = row.getString(4);
    String resolvedStages = stages == null ? def.stageIds() : stages;
    if (isEmptyOrNoneType(rawType)) {
      if (isTrivialPlaceholder(rawKey, rawValue)) {
        return null;
      }
      int parsed = rawValue != null && rawValue.matches("[1-9][0-9]*") ? Integer.parseInt(rawValue) : 0;
      return new QuestDao.Objective(rawType, rawKey, parsed, parsed, resolvedStages);
    }
    int number = Integer.parseInt(rawValue);
    return new QuestDao.Objective(rawType, rawKey, number, number, resolvedStages);
  }

  static boolean accept(QuestDao owner, long character, QuestDao.Def definition) {
    var objectives = killConditions(owner, definition);
    if (unresolved(objectives)) {
      return false;
    }
    String quest = definition.questId();
    try (var connection = owner.db.open(); var transaction = new WriteTxn(connection)) {
      if (unsafeAlias(connection, character, quest, objectives)) {
        return false;
      }
      boolean accepted = markAccepted(connection, character, quest);
      if (accepted) {
        clearObjectives(connection, character, quest);
        insertObjectives(owner, connection, character, quest, objectives, false);
        addQuestNotice(connection, character, quest);
      }
      transaction.commit();
      return accepted;
    } catch (Exception failure) {
      throw new IllegalStateException("Accept quest failed", failure);
    }
  }

  private static boolean markAccepted(Connection connection, long character, String quest) throws SQLException {
    String sql = "UPDATE character_quest SET state='ACCEPTED',state_num=3,"
                    + " accepted_at=CURRENT_TIMESTAMP, completed_at=NULL,"
                    + " source='quest-accept-0x04B2', updated_at=CURRENT_TIMESTAMP,"
                    + " quest_type=(SELECT z.zh FROM Quest d LEFT JOIN quest_category_zh z ON"
                    + " z.category=d.Category WHERE d.Id=quest_id ORDER BY CASE WHEN"
                    + " d.src_file='Quest/Quest_CN.xml' THEN 0 WHEN d.src_file='Quest/Quest.xml'"
                    + " THEN 1 ELSE 2 END, d.row_id LIMIT 1) WHERE character_id=? AND quest_id=?"
                    + " AND state IN ('AVAILABLE','GIVEN_UP') AND NOT EXISTS(SELECT 1 FROM"
                    + " character_quest_history WHERE character_id=? AND quest_id=?)";
    try (var update = connection.prepareStatement(sql)) {
      update.setLong(1, character);
      update.setString(2, quest);
      update.setLong(3, character);
      update.setString(4, quest);
      return update.executeUpdate() != 0;
    }
  }

  private static void clearObjectives(Connection connection, long character, String quest) throws SQLException {
    String sql = "DELETE FROM character_quest_objective WHERE character_id=? AND quest_id=?";
    try (var update = connection.prepareStatement(sql)) {
      update.setLong(1, character);
      update.setString(2, quest);
      update.executeUpdate();
    }
    String counterSql =
        "DELETE FROM character_quest_counter WHERE character_id=? AND quest_id=? AND kind='SUMMON'";
    try (var update = connection.prepareStatement(counterSql)) {
      update.setLong(1, character);
      update.setString(2, quest);
      update.executeUpdate();
    }
  }

  private static void addQuestNotice(Connection connection, long character, String quest) throws SQLException {
    String sql = "UPDATE character_quest SET on_notice=1,notice_order=(SELECT"
                      + " COALESCE(MAX(notice_order),-1)+1 FROM character_quest WHERE"
                      + " character_id=? AND on_notice<>0) WHERE character_id=? AND quest_id=?"
                      + " AND (SELECT COUNT(*) FROM character_quest WHERE character_id=? AND"
                      + " on_notice<>0 AND state IN ('ACCEPTED','COMPLETABLE'))<8";
    try (var update = connection.prepareStatement(sql)) {
      update.setLong(1, character);
      update.setLong(2, character);
      update.setString(3, quest);
      update.setLong(4, character);
      update.executeUpdate();
    }
  }

  private static void insertObjectives(QuestDao owner, Connection connection, long character, String quest,
      List<QuestDao.Objective> objectives, boolean completed) throws SQLException {
    if (objectives.isEmpty()) {
      return;
    }
    String sql = "INSERT INTO character_quest_objective VALUES(?,?,?,?,?,?,?) "
                  + "ON CONFLICT(character_id,quest_id,condition_type,condition_key) DO NOTHING";
    try (var insert = connection.prepareStatement(sql)) {
      for (var objective : objectives) {
        if (objective.summon() != null) {
          insertSummonCounter(connection, character, quest, objective.summon(), completed);
          continue;
        }
        String rawType = objective.type();
        String upperType = rawType == null ? null : rawType.toUpperCase(Locale.ROOT);
        boolean supported = QuestCompletionSupport.isSupportedNpcType(upperType);
        String persistedType = supported ? upperType : rawType;
        String approvedStages = objective.approvedStages();
        if (approvedStages == null && supported && !"ID".equals(upperType)) {
          approvedStages = "";
        }
        insert.setLong(1, character);
        insert.setString(2, quest);
        insert.setString(3, persistedType);
        insert.setString(4, objective.key());
        insert.setInt(5, objective.required());
        insert.setInt(6, completed ? 0 : objective.required());
        insert.setString(7, approvedStages);
        insert.executeUpdate();
      }
    }
  }

  private static void insertSummonCounter(
      Connection connection, long character, String quest,
      QuestSummonRequirement target, boolean completed) throws SQLException {
    String sql = "INSERT INTO character_quest_counter VALUES(?,?,?,?,?,?)"
        + " ON CONFLICT(character_id,quest_id,kind,target) DO NOTHING";
    try (var insert = connection.prepareStatement(sql)) {
      insert.setLong(1, character);
      insert.setString(2, quest);
      insert.setString(3, QuestStageObjectives.SUMMON);
      insert.setString(4, target.approvedStage());
      insert.setInt(5, target.count());
      insert.setInt(6, completed ? 0 : target.count());
      insert.executeUpdate();
    }
  }

  static void initializeObjectives(QuestDao owner, long character, String quest) {
    var definition = QuestDefinitionStore.definition(owner, quest);
    if (definition == null) {
      return;
    }
    var objectives = killConditions(owner, definition);
    if (unresolved(objectives)) {
      return;
    }
    try (var connection = owner.db.open(); var transaction = new WriteTxn(connection)) {
      String state = QuestProgressStore.readState(connection, character, quest, null);
      boolean completed = "COMPLETABLE".equals(state);
      if ((completed || "ACCEPTED".equals(state)) && !unsafeAlias(connection, character, quest, objectives)) {
        insertObjectives(owner, connection, character, quest, objectives, completed);
      }
      transaction.commit();
    } catch (Exception failure) {
      throw new IllegalStateException("Initialize quest objectives failed", failure);
    }
  }


  static boolean recordKill(QuestDao owner, long character, String quest, String stage, String target) {
    if (stage == null || stage.isBlank() || stage.indexOf('|') >= 0
        || target == null || target.isBlank()) {
      return false;
    }
    try (var connection = owner.db.open(); var tx = new WriteTxn(connection)) {
      var rule = QuestRulesDao.find(connection, quest);
      if (rule != null && !QuestNpcScope.permits(connection, character, rule, stage, target)) {
        return false;
      }
      var alternative = QuestNpcScope.alternative(rule, stage, target);
      var backfill = QuestNpcScope.backfillForKill(rule, stage, target);
      int number = decrementKill(connection, character, quest, stage, target, alternative, backfill);
      if (number > 0 && rule != null) {
        QuestRuntimeDao.refresh(connection, character, rule);
      }
      tx.commit();
      return number > 0;
    } catch (Exception failure) {
      throw new IllegalStateException("Record quest kill failed", failure);
    }
  }

  private record NpcAttributes(String rank, String race, String group) {}

  static List<String> recordSummonKill(
      QuestDao owner, long character, String stage, int wireDifficulty) {
    if (character <= 0L || stage == null || stage.isBlank()) {
      return List.of();
    }
    try (var connection = owner.db.open(); var tx = new WriteTxn(connection)) {
      var changed = new ArrayList<String>();
      var accepted = new ArrayList<String>();
      QuestActionCoordinator.readAcceptedStageQuests(connection, character, accepted);
      for (String quest : accepted) {
        var rule = QuestRulesDao.find(connection, quest);
        if (rule == null || !matchesSummonKill(connection, rule, stage, wireDifficulty)) {
          continue;
        }
        QuestAvailabilityRegistrar.initialize(connection, character, rule);
        if (decrementSummon(connection, character, quest, stage) > 0) {
          QuestRuntimeDao.refresh(connection, character, rule);
          changed.add(quest);
        }
      }
      tx.commit();
      return List.copyOf(changed);
    } catch (Exception failure) {
      throw new IllegalStateException("Record summon quest kill failed", failure);
    }
  }

  private static boolean matchesSummonKill(
      Connection connection, QuestRulesDao.Rule rule, String stage, int wireDifficulty)
      throws Exception {
    var summon = QuestSummonRequirement.find(rule);
    if (summon.isEmpty() || !stage.equals(summon.get().approvedStage())) {
      return false;
    }
    return wireDifficulty < 0 || QuestStageObjectives.difficulty(connection, rule, wireDifficulty);
  }

  private static int decrementSummon(
      Connection connection, long owner, String quest, String stage) throws SQLException {
    String sql = """
        UPDATE character_quest_counter SET remaining_count=remaining_count-1
        WHERE character_id=? AND quest_id=? AND kind='SUMMON' AND target=? AND remaining_count>0
          AND EXISTS(SELECT 1 FROM character_quest q
              WHERE q.character_id=? AND q.quest_id=? AND q.state='ACCEPTED')
        """;
    try (var update = connection.prepareStatement(sql)) {
      update.setLong(1, owner);
      update.setString(2, quest);
      update.setString(3, stage);
      update.setLong(4, owner);
      update.setString(5, quest);
      return update.executeUpdate();
    }
  }

  static int decrementKill(Connection connection, long owner, String quest, String stage,
      String target, QuestNpcScope.Alternative alternative, QuestNpcScope.Backfill backfill)
      throws SQLException {
    String altKey = alternative.key();
    String altStages = alternative.stages() == null ? "" : alternative.stages();
    String backfillStages = backfill.stages();
    String sql = """
        UPDATE character_quest_objective
        SET remaining_count=remaining_count-1,
            approved_stages=CASE
              WHEN TRIM(COALESCE(approved_stages,''))='' AND condition_key=? AND ?<>'' THEN ?
              WHEN TRIM(COALESCE(approved_stages,''))='' AND condition_key=? AND ?<>'' THEN ?
              ELSE approved_stages
            END
        WHERE character_id=? AND quest_id=? AND condition_type='ID' AND remaining_count>0
          AND ((condition_key=? AND (
                (TRIM(COALESCE(approved_stages,''))<>''
                 AND instr('|' || approved_stages || '|','|' || ? || '|')>0)
                OR (TRIM(COALESCE(approved_stages,''))='' AND ?<>''
                    AND (?<=0 OR required_count=?))))
               OR (condition_key=? AND required_count=1 AND (
                approved_stages=?
                OR (TRIM(COALESCE(approved_stages,''))='' AND ?<>''))))
          AND EXISTS(SELECT 1 FROM character_quest q
              WHERE q.character_id=? AND q.quest_id=? AND q.state='ACCEPTED')
        """;
    int updated;
    try (var update = connection.prepareStatement(sql)) {
      update.setString(1, target);
      update.setString(2, backfillStages);
      update.setString(3, backfillStages);
      update.setString(4, altKey);
      update.setString(5, altStages);
      update.setString(6, altStages);
      update.setLong(7, owner);
      update.setString(8, quest);
      update.setString(9, target);
      update.setString(10, stage);
      update.setString(11, backfillStages);
      update.setInt(12, backfill.requiredCount());
      update.setInt(13, backfill.requiredCount());
      update.setString(14, altKey);
      update.setString(15, altStages);
      update.setString(16, altStages);
      update.setLong(17, owner);
      update.setString(18, quest);
      updated = update.executeUpdate();
    }
    return updated + decrementAttributeKills(connection, owner, quest, stage, target);
  }

  private static int decrementAttributeKills(Connection connection, long owner, String quest,
      String stage, String target) throws SQLException {
    if (target == null || target.isBlank() || !hasPendingAttributeObjectives(connection, owner, quest)) {
      return 0;
    }
    NpcAttributes attrs = readNpcAttributes(connection, target);
    if (attrs == null) {
      return 0;
    }
    String safeStage = stage == null ? "" : stage;
    int updated = 0;
    updated += decrementAttributeObjective(connection, owner, quest, safeStage, "RANK", attrs.rank());
    updated += decrementAttributeObjective(connection, owner, quest, safeStage, "RACE", attrs.race());
    updated += decrementAttributeObjective(connection, owner, quest, safeStage, "GROUP", attrs.group());
    return updated;
  }

  private static boolean hasPendingAttributeObjectives(Connection connection, long owner, String quest)
      throws SQLException {
    String sql = """
        SELECT 1 FROM character_quest_objective
        WHERE character_id=? AND quest_id=? AND condition_type IN ('RANK','RACE','GROUP')
          AND remaining_count>0
        LIMIT 1
        """;
    try (var query = connection.prepareStatement(sql)) {
      query.setLong(1, owner);
      query.setString(2, quest);
      try (var rows = query.executeQuery()) {
        return rows.next();
      }
    }
  }

  private static int decrementAttributeObjective(Connection connection, long owner, String quest,
      String stage, String type, String value) throws SQLException {
    if (value == null || value.isBlank()) {
      return 0;
    }
    String sql = """
        UPDATE character_quest_objective SET remaining_count=remaining_count-1
        WHERE character_id=? AND quest_id=? AND condition_type=? AND upper(condition_key)=upper(?)
          AND remaining_count>0
          AND (COALESCE(approved_stages,'')=''
               OR (?<>'' AND instr('|' || approved_stages || '|','|' || ? || '|')>0))
          AND EXISTS(SELECT 1 FROM character_quest q
              WHERE q.character_id=? AND q.quest_id=? AND q.state='ACCEPTED')
        """;
    try (var update = connection.prepareStatement(sql)) {
      update.setLong(1, owner);
      update.setString(2, quest);
      update.setString(3, type);
      update.setString(4, value);
      update.setString(5, stage);
      update.setString(6, stage);
      update.setLong(7, owner);
      update.setString(8, quest);
      return update.executeUpdate();
    }
  }

  private static NpcAttributes readNpcAttributes(Connection connection, String npcId)
      throws SQLException {
    Set<String> npcCols = tableColumns(connection, "Npc");
    if (npcCols.isEmpty() || !npcCols.contains("id")) {
      return null;
    }
    String rankCol = npcCols.contains("rank") ? "n.Rank" : "''";
    String raceCol = npcCols.contains("raceid") ? "n.RaceId" : "''";
    String groupCol = resolveGroupColumn(npcCols, "n.");
    String directSql = "SELECT " + rankCol + "," + raceCol + "," + groupCol
        + " FROM Npc n WHERE n.Id=? ORDER BY n.rowid LIMIT 1";
    NpcAttributes direct = queryNpcAttributes(connection, directSql, npcId);
    if (direct != null) {
      return direct;
    }
    Set<String> namedCols = tableColumns(connection, "NamedNpc");
    if (!namedCols.contains("id") || !namedCols.contains("basenpcid")) {
      return null;
    }
    String namedRank = namedCols.contains("rank")
        ? "COALESCE(NULLIF(a.Rank,'')," + rankCol + ")" : rankCol;
    String namedSql = "SELECT " + namedRank + "," + raceCol + "," + groupCol
        + " FROM NamedNpc a JOIN Npc n ON n.Id=a.BaseNpcId WHERE a.Id=? ORDER BY n.rowid LIMIT 1";
    return queryNpcAttributes(connection, namedSql, npcId);
  }

  private static NpcAttributes queryNpcAttributes(Connection connection, String sql, String npcId)
      throws SQLException {
    try (var query = connection.prepareStatement(sql)) {
      query.setString(1, npcId);
      try (var rows = query.executeQuery()) {
        if (!rows.next()) {
          return null;
        }
        return new NpcAttributes(rows.getString(1), rows.getString(2), rows.getString(3));
      }
    }
  }

  private static Set<String> tableColumns(Connection connection, String table) throws SQLException {
    var columns = new HashSet<String>();
    try (var stmt = connection.createStatement();
        var rows = stmt.executeQuery("PRAGMA table_info(" + table + ")")) {
      while (rows.next()) {
        String name = rows.getString("name");
        if (name != null) {
          columns.add(name.toLowerCase(Locale.ROOT));
        }
      }
    }
    return columns;
  }

  private static String resolveGroupColumn(Set<String> columns, String alias) {
    if (columns.contains("groupid")) {
      return alias + "GroupId";
    }
    if (columns.contains("npcgroup")) {
      return alias + "NpcGroup";
    }
    if (columns.contains("groupname")) {
      return alias + "GroupName";
    }
    if (columns.contains("group")) {
      return alias + "\"Group\"";
    }
    return "''";
  }
}
