// 【模块职责】启动时缓存只读规则，并筛选关卡内可见的任务。
// 【上游入口与下游输出】同一原版业务接口读取原有 SQLite 表；不改变表结构、返回码或客户端协议。
// 【线程模型与不变量】沿用每次调用的数据库连接和事务边界，不能越过角色与账号归属。
// 【安全修改指南（供人类与轻量 AI 阅读）】改结算或查询同时检查成功、拒绝和回滚路径，不使用真实存档。
package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jfzr.data.Database;
import org.jfzr.feature.DailyGrants;
import org.jfzr.world.quest.QuestNpcScope;

final class QuestAvailabilityIndex {
  /**
   * Register stage-available quests in original ID/request order. The catalog is fixed for the
   * lifetime of this runtime (import/migrations complete before listeners are started). Role,
   * history, active state, current reward cycle and inventory are still live in one write
   * transaction; an index hit is never authority to grant a quest or its rewards.
   */
  static int registerStageAvailable(
      QuestRuntimeDao store, long owner, List<String> ids, boolean everywhere) {
    if (store.availability == null) {
      if (everywhere) {
        throw new IllegalStateException("Whole-stage registration requires an index");
      }

      return QuestAvailabilityRegistrar.registerAvailable(store, owner, ids);
    }
    if (!everywhere && ids.isEmpty()) {
      return 0;
    }

    try (var db = store.db.open()) {
      var pending = candidates(store.availability, db, owner, ids, everywhere);
      if (pending.isEmpty()) {
        return 0;
      }
      try (var tx = new org.jfzr.feature.WriteTxn(db)) {
        int inserted = confirmAvailable(db, owner, pending);
        tx.commit();
        return inserted;
      }
    } catch (Exception failure) {
      throw new IllegalStateException("Refresh indexed quest eligibility failed", failure);
    }
  }

  private static List<AcceptRule> candidates(AvailabilityIndex index, Connection db, long owner,
      List<String> ids, boolean everywhere) throws Exception {
    var eligible = index.forRole(QuestEligibilityRules.role(db, owner));
    var state = new AvailabilityState(db, owner);
    var pending = new ArrayList<AcceptRule>();
    if (everywhere) {
      eligible.and(index.listedQuests);
      for (int slot = eligible.nextSetBit(0); slot >= 0; slot = eligible.nextSetBit(slot + 1)) {
        collectCandidate(pending, state, index.rules.get(slot));
      }
      return pending;
    }
    for (String id : new LinkedHashSet<>(ids)) {
      Integer slot = index.byId.get(id);
      if (slot != null && eligible.get(slot)) {
        collectCandidate(pending, state, index.rules.get(slot));
      }
    }
    return pending;
  }

  private static int confirmAvailable(Connection db, long owner, List<AcceptRule> pending)
      throws Exception {
    // Read level, class and progress from the same writer-held snapshot.
    var role = QuestEligibilityRules.role(db, owner);
    var live = new AvailabilityState(db, owner);
    var confirmed = new ArrayList<AcceptRule>(pending.size());
    for (var rule : pending) {
      if (rule.acceptsRole(role)) {
        collectCandidate(confirmed, live, rule);
      }
    }
    return confirmed.isEmpty() ? 0 : insertAvailable(db, owner, confirmed);
  }

  static void collectCandidate(List<AcceptRule> pending, AvailabilityState state, AcceptRule rule)
      throws Exception {
    if (!state.existing.contains(rule.id()) && state.eligible(rule)) {
      pending.add(rule);
    }
  }

  static int insertAvailable(Connection connection, long owner, List<AcceptRule> pending)
      throws Exception {
    final int batchSize = 200; // At most 401 bound parameters, including the owner.
    int inserted = 0;
    for (int offset = 0; offset < pending.size(); offset += batchSize) {
      int count = Math.min(batchSize, pending.size() - offset);
      var values = new StringBuilder();
      for (int i = 0; i < count; i++) {
        if (i > 0) {
          values.append(',');
        }

        values.append("(?,?,").append(i).append(')');
      }
      try (var insert = connection.prepareStatement("""
              INSERT INTO character_quest(character_id,quest_id,state,source,on_notice,quest_type)
              SELECT ?,d.column1,'AVAILABLE','quest-runtime',0,
                (SELECT zh FROM quest_category_zh WHERE category=d.column2)
              FROM (VALUES %s) d ORDER BY d.column3
              """.formatted(values))) {
        insert.setLong(1, owner);
        for (int i = 0; i < count; i++) {
          var rule = pending.get(offset + i);
          insert.setString(i * 2 + 2, rule.id());
          insert.setString(i * 2 + 3, rule.category());
        }
        // All candidates were confirmed absent under this same writer transaction.
        if (insert.executeUpdate() != count) {
          throw new java.sql.SQLException("Available quest batch was not fully persisted");
        }
        inserted += count;
      }
    }
    return inserted;
  }

  static final class AvailabilityIndex {
    private static final int BUCKET_WIDTH = 5;
    private static final int INDEXED_LEVELS = 155;
    private final List<AcceptRule> rules;
    private final Map<String, Integer> byId;
    private final Map<String, BitSet> byClass;
    private final List<BitSet> byLevelBucket;
    private final BitSet unrestricted;
    private final BitSet listedQuests;

    private AvailabilityIndex(List<AcceptRule> snapshot, BitSet listed) {
      this.rules = List.copyOf(snapshot);
      Map<String, Integer> byId = new HashMap<>();
      Map<String, BitSet> byClass = new HashMap<>();
      this.listedQuests = listed;
      this.unrestricted = new BitSet(snapshot.size());
      for (int i = 0; i < snapshot.size(); i++) {
        AcceptRule rule = snapshot.get(i);
        byId.put(rule.id(), i);
        if (rule.classes().isEmpty()) {
          this.unrestricted.set(i);
        } else {
          for (String classCode : rule.classes()) {
            byClass.computeIfAbsent(classCode, ignored -> new BitSet()).set(i);
          }
        }
      }
      this.byId = Map.copyOf(byId);
      this.byClass = Map.copyOf(byClass);
      this.byLevelBucket = this.buildBuckets();
    }

    private List<BitSet> buildBuckets() {
      var buckets = new ArrayList<BitSet>();
      for (int level = 0; level < INDEXED_LEVELS; level += BUCKET_WIDTH) {
        var matches = new BitSet(this.rules.size());
        for (int i = 0; i < this.rules.size(); i++) {
          AcceptRule rule = this.rules.get(i);
          if (!(level + BUCKET_WIDTH - 1 < rule.min() || level > rule.max())) {
            matches.set(i);
          }
        }
        buckets.add(matches);
      }
      return List.copyOf(buckets);
    }

    private BitSet forRole(QuestRuntimeDao.Role role) {
      var result = (BitSet) this.unrestricted.clone();
      BitSet specific = role.classCode() == null ? null : this.byClass.get(role.classCode());
      if (specific != null) {
        result.or(specific);
      }

      int level = role.level();
      if (level >= 0 && level < INDEXED_LEVELS) {
        result.and(this.byLevelBucket.get(level / BUCKET_WIDTH));
      }

      for (int i = result.nextSetBit(0); i >= 0; i = result.nextSetBit(i + 1)) {
        if (!this.rules.get(i).acceptsLevel(level)) {
          result.clear(i);
        }
      }
      return result;
    }

    static AvailabilityIndex load(Database db) {
      long start = System.nanoTime();
      try (var connection = db.open(); var query = connection.createStatement()) {
        var index = readRules(query);
        QuestRuntimeDao.log.info("[phase4] quest index ready rules={} listed={} ns={}",
            index.rules.size(), index.listedQuests.cardinality(), System.nanoTime() - start);
        return index;
      } catch (Exception incomplete) {
        QuestRuntimeDao.log.warn("[phase4] quest index unavailable; using existing registration: {}",
            incomplete.toString());
        return null;
      }
    }

    private static AvailabilityIndex readRules(java.sql.Statement query) throws Exception {
      var rules = new ArrayList<AcceptRule>();
      var listed = new BitSet();
      // Read membership and rules from one SQLite snapshot. SQLite may publish a new catalog
      // between statements. Membership keeps the old Java exact, case-sensitive string semantics.
      String sql = """
          SELECT quest_id,category,definition_xml,
                 CAST(quest_id AS TEXT) COLLATE BINARY IN (SELECT CAST(Id AS TEXT) COLLATE BINARY FROM Quest)
          FROM quest_rule_definition ORDER BY quest_id
          """;
      try (var rows = query.executeQuery(sql)) {
        while (rows.next()) {
          String id = rows.getString(1);
          var root = QuestRulesDao.parseForAvailability(rows.getString(3));
          listed.set(rules.size(), rows.getBoolean(4));
          rules.add(AcceptRule.from(id, rows.getString(2), root));
        }
      }
      return new AvailabilityIndex(rules, listed);
    }
  }

  record AcceptRule(String id, String category, int repeatCount, Set<String> classes, double min,
      double max, List<String> all, List<String> any, List<String> exclusiveActive,
      boolean inacceptableWhenCompleted, Map<String, String> items, Map<String, String> licenses,
      boolean supported) {
    static AcceptRule from(String id, String category, QuestRulesDao.Value root) {
      var accept = root.child("AcceptCondition");
      var complete = root.child("CompleteCondition");
      var bounds = QuestRuntimeDao.questLevelBounds(accept.value("Level"));
      boolean validLevel = bounds == null || bounds.length == 2;
      boolean supported = validLevel
          && accept.children().stream().noneMatch(field
              -> !QuestRuntimeDao.KNOWN_ACCEPT_FIELDS.contains(field.name())
                  && QuestRuntimeDao.meaningful(field))
          && !QuestNpcScope.hasUnsupportedType(complete)
          && !QuestCollectionProgress.hasUnsupportedHitCondition(complete);
      return new AcceptRule(id, category, QuestRulesDao.repeatCount(accept),
          Set.copyOf(accept.child("Classes").strings()),
          bounds == null || !validLevel ? Double.NEGATIVE_INFINITY : bounds[0],
          bounds == null || !validLevel ? Double.POSITIVE_INFINITY : bounds[1],
          accept.child("PrecedingQuests").strings(), accept.child("PrecedingQuestsTypeOr").strings(),
          accept.child("InacceptableQuests").strings(),
          QuestEligibilityRules.truth(accept.value("InacceptableWhenCompleted")),
          java.util.Collections.unmodifiableMap(accept.child("Items").pairs()),
          java.util.Collections.unmodifiableMap(accept.child("Licenses").pairs()),
          supported);
    }

    boolean acceptsRole(QuestRuntimeDao.Role role) {
      boolean sameClass = classes.isEmpty() || (role.classCode() != null && classes.contains(role.classCode()));
      return sameClass && acceptsLevel(role.level());
    }

    boolean acceptsLevel(int level) {
      return !(level < this.min || level > this.max);
    }
  }

  static final class AvailabilityState {
    private final Connection connection;
    private final long owner;
    private final LocalDate day;
    private final Set<String> history = new HashSet<>();
    private final Set<String> existing = new HashSet<>();
    private final Set<String> active = new HashSet<>();
    private final Map<String, Set<String>> cycles = new HashMap<>();
    private final Map<String, Long> cycleCount = new HashMap<>();
    private final Map<String, Long> itemCounts = new HashMap<>();
    private final Set<LicenseKey> licenses = new HashSet<>();

    private AvailabilityState(Connection inputConnection, long owner) throws Exception {
      this(inputConnection, owner, DailyGrants.businessDay());
    }

    AvailabilityState(Connection inputConnection, long owner, LocalDate day) throws Exception {
      this.connection = inputConnection;
      this.owner = owner;
      this.day = day;
      this.loadQuests();
      this.loadRewards();
      this.loadLicenses();
    }

    private java.sql.ResultSet rowsForOwner(PreparedStatement query) throws java.sql.SQLException {
      query.setLong(1, this.owner);
      return query.executeQuery();
    }

    private void loadQuests() throws Exception {
      try (var findCharacterQuestHistory =
               this.connection.prepareStatement("SELECT quest_id FROM character_quest_history WHERE character_id=?");
          var rows = rowsForOwner(findCharacterQuestHistory)) {
        while (rows.next()) {
          this.history.add(rows.getString(1));
        }
      }
      try (var findCharacterQuest =
               this.connection.prepareStatement("SELECT quest_id,state FROM character_quest WHERE character_id=?");
          var rows = rowsForOwner(findCharacterQuest)) {
        while (rows.next()) {
          String id = rows.getString(1);
          String state = rows.getString(2);
          this.existing.add(id);
          if ("ACCEPTED".equals(state) || "COMPLETABLE".equals(state)) {
            this.active.add(id);
          }
        }
      }
    }

    private void loadRewards() throws Exception {
      try (var findCharacterQuestRewardEvent = this.connection.prepareStatement("""
                  SELECT quest_id,cycle FROM character_quest_reward_event WHERE character_id=? AND event='COMPLETE'
                  """);
          var rows = rowsForOwner(findCharacterQuestRewardEvent)) {
        while (rows.next()) {
          String id = rows.getString(1);
          this.cycles.computeIfAbsent(id, ignored -> new HashSet<>()).add(rows.getString(2));
          this.cycleCount.merge(id, 1L, Long::sum);
        }
      }
    }

    private void loadLicenses() throws Exception {
      try (var findCharacterStageLicense = this.connection.prepareStatement(
               "SELECT stage_id,difficulty FROM character_stage_license WHERE character_id=?");
          var rows = rowsForOwner(findCharacterStageLicense)) {
        while (rows.next()) {
          this.licenses.add(new LicenseKey(rows.getString(1), rows.getString(2)));
        }
      }
    }

    boolean eligible(AcceptRule rule) throws Exception {
      if (!rule.supported() || !cycleEligible(rule)) {
        return false;
      }
      if (!this.history.containsAll(rule.all())) {
        return false;
      }

      if (!rule.any().isEmpty() && rule.any().stream().noneMatch(this.history::contains)) {
        return false;
      }

      if (rule.inacceptableWhenCompleted() && this.history.contains(rule.id())) {
        return false;
      }

      if (rule.exclusiveActive().stream().anyMatch(
              id -> this.history.contains(id) || this.active.contains(id))) {
        return false;
      }

      for (var req : rule.items().entrySet()) {
        Long have = this.itemCounts.get(req.getKey());
        if (have == null) {
          have = RewardInventory.count(this.connection, this.owner, req.getKey());
          this.itemCounts.put(req.getKey(), have);
        }
        if (have < Long.parseLong(req.getValue())) {
          return false;
        }
      }
      for (var req : rule.licenses().entrySet()) {
        if (!this.licenses.contains(new LicenseKey(req.getKey(), req.getValue()))) {
          return false;
        }
      }
      return true;
    }

    private boolean cycleEligible(AcceptRule rule) {
      long repeatCompleted = this.cycleCount.getOrDefault(rule.id(), 0L);
      String cycle = switch (rule.category()) {
        case "DAILY", "LIMIT_DAILY" -> this.day.toString();
        case "WEEKLY" -> QuestEligibilityRules.weeklyCycle(this.day);
        case "REPEAT" -> Long.toString(repeatCompleted);
        default -> "once";
      };
      if ("once".equals(cycle) && this.history.contains(rule.id())) {
        return false;
      }
      if ("REPEAT".equals(rule.category())
          && rule.repeatCount() > 0
          && repeatCompleted >= rule.repeatCount()) {
        return false;
      }
      Set<String> completedCycles = this.cycles.getOrDefault(rule.id(), Set.of());
      if (completedCycles.contains(cycle)) {
        return false;
      }
      if ("WEEKLY".equals(rule.category())) {
        String legacyCycle = QuestEligibilityRules.legacyWeeklyCycle(this.day);
        if (legacyCycle != null && completedCycles.contains(legacyCycle)) {
          return false;
        }
      }
      return true;
    }
  }

  record LicenseKey(String stage, String difficulty) {}
}
