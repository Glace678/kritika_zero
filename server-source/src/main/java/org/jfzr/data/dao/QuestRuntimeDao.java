/*
 * 【模块职责】管理任务接取、条件进度、交付和奖励事务。召唤事实未核实、关卡未定和旧目标冲突时不结算。
 * 【上游入口与下游输出】QuestSync 与开场任务调用；读取 QuestRulesDao 并写入既有任务与奖励表。
 * 【线程模型与不变量】沿用当前连接和事务；接取、单交、批交在发奖前共同核验，刷新不改旧召唤进度。
 * 【安全修改指南（供人类与轻量 AI 阅读）】不可用普通死亡补齐召唤条件；跑 QuestSummonRegression 和 0x0138 回归。
 */
package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Map.Entry;
import java.util.Set;
import org.jfzr.data.Database;
import org.jfzr.economy.zenith.QuestGoldJournal;
import org.jfzr.economy.zenith.UnifiedGameLedgerRepository;
import org.jfzr.feature.DailyGrants;
import org.jfzr.feature.FeatureDb;
import org.jfzr.protocol.SdbSectorReader;
import org.jfzr.world.quest.QuestDeadlockDoctor;
import org.jfzr.world.quest.QuestNpcScope;
import org.jfzr.world.quest.QuestSummonRequirement;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class QuestRuntimeDao {
  private static final Logger log = LoggerFactory.getLogger(QuestRuntimeDao.class);
  private final Database db;
  private final AvailabilityIndex availability;

  public QuestRuntimeDao(Database db) {
    this(db, false);
  }

  /** Only the long-lived stage service opts into the startup immutable rule snapshot. */
  public QuestRuntimeDao(Database db, boolean prewarm) {
    this.db = db;
    this.availability =
        prewarm && Boolean.parseBoolean(System.getProperty("jfzr.phase4.questIndex", "true"))
            ? AvailabilityIndex.load(db)
            : null;
  }

  public boolean hasStageIndex() {
    return this.availability != null;
  }

  private static QuestRuntimeDao.Role role(Connection inputConnection, long roleId)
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

  private static boolean hasHistory(
      Connection inputConnection, long hasHistoryId, String hasHistoryKey) throws Exception {
    return number(
            inputConnection,
            "SELECT COUNT(*) FROM character_quest_history WHERE character_id=? AND quest_id=?",
            hasHistoryId,
            hasHistoryKey)
        > 0L;
  }

  private static String cycle(
      Connection inputConnection, long cycleId, QuestRulesDao.Rule inputRule) throws Exception {
    String currentCategory = inputRule.category();

    return switch (currentCategory) {
      case "DAILY", "LIMIT_DAILY" -> DailyGrants.businessDay().toString();
      case "WEEKLY" -> DailyGrants.businessDay().with(DayOfWeek.MONDAY).toString();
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

  /** Missing optional bounds mean unrestricted; malformed bounds never grant a quest. */
  private static double[] questLevelBounds(String text) {
    if (text == null || text.isBlank()) {
      return null;
    }

    double[] bounds = SdbSectorReader.parseVec(text);
    if (bounds == null || bounds.length != 2 || bounds[0] > bounds[1]) {
      return new double[0];
    }

    return bounds;
  }

  private static boolean eligible(
      Connection inputConnection, long eligibleId, QuestRulesDao.Rule inputRule, boolean enabled)
      throws Exception {
    return eligibilityFailure(inputConnection, eligibleId, inputRule, enabled).isEmpty();
  }

  private static String eligibilityFailure(
      Connection inputConnection,
      long eligibilityFailureId,
      QuestRulesDao.Rule inputRule,
      boolean enabled)
      throws Exception {
    if (inputRule == null) {
      return "UNKNOWN_QUEST";
    }

    QuestRuntimeDao.Role currentRole = role(inputConnection, eligibilityFailureId);
    QuestRulesDao.Value currentValue = inputRule.accept();
    List entries = currentValue.child("Classes").strings();
    if (!entries.isEmpty() && !entries.contains(currentRole.classCode())) {
      return "CLASS_REQUIRED|" + currentRole.classCode();
    }

    double[] amounts = questLevelBounds(currentValue.value("Level"));
    if (amounts != null && amounts.length == 0) {
      return "UNSUPPORTED_LEVEL_RANGE";
    }

    if (amounts == null
        || !((double) currentRole.level() < amounts[0])
            && (enabled || !((double) currentRole.level() > amounts[1]))) {
      if ("once".equals(cycle(inputConnection, eligibilityFailureId, inputRule))
          && hasHistory(inputConnection, eligibilityFailureId, inputRule.id())) {
        return "QUEST_ALREADY_COMPLETED";
      } else if (number(
              inputConnection,
              "SELECT COUNT(*) FROM character_quest_reward_event WHERE character_id=? AND"
                  + " quest_id=? AND event='COMPLETE' AND cycle=?",
              eligibilityFailureId,
              inputRule.id(),
              cycle(inputConnection, eligibilityFailureId, inputRule))
          > 0L) {
        return "QUEST_CYCLE_COMPLETED";
      } else {
        String precedingFailure =
            questHistoryFailure(inputConnection, eligibilityFailureId, currentValue);
        if (!precedingFailure.isEmpty()) {
          return precedingFailure;
        }
        return questRequirementsFailure(inputConnection, eligibilityFailureId, currentValue);
      }
    } else {
      return "ACCEPT_LEVEL_REQUIRED|" + currentRole.level() + "|" + currentValue.value("Level");
    }
  }

  public int registerAvailable(long registerAvailableId, List<String> entries) {
    try (Connection currentConnection = this.db.open();
        Statement currentStatement = currentConnection.createStatement(); ) {
      int currentNumber =
          registerEligibleQuests(currentStatement, entries, currentConnection, registerAvailableId);

      return currentNumber;
    } catch (Exception localFailure) {
      throw new IllegalStateException("Refresh quest eligibility failed", localFailure);
    }
  }

  private int registerEligibleQuests(
      Statement currentStatement,
      List<String> entries,
      Connection currentConnection,
      long registerAvailableId)
      throws Exception {
    int currentNumber;

    currentStatement.execute("PRAGMA busy_timeout=5000");
    currentStatement.execute("BEGIN IMMEDIATE");
    int localNumber = 0;

    try {
      for (String currentText :
          (java.lang.Iterable<String>) (java.lang.Iterable<?>) (new LinkedHashSet(entries))) {
        QuestRulesDao.Rule currentRule = QuestRulesDao.find(currentConnection, currentText);
        if (eligible(currentConnection, registerAvailableId, currentRule, false)) {
          try (PreparedStatement insertCharacterQuest =
              currentConnection.prepareStatement(
                  "INSERT OR IGNORE INTO"
                      + " character_quest(character_id,quest_id,state,source,on_notice,quest_type)"
                      + " VALUES(?,?,'AVAILABLE','quest-runtime',0,(SELECT zh FROM"
                      + " quest_category_zh WHERE category=?))")) {
            insertCharacterQuest.setLong(1, registerAvailableId);
            insertCharacterQuest.setString(2, currentText);
            insertCharacterQuest.setString(3, currentRule.category());
            localNumber += insertCharacterQuest.executeUpdate();
          }
        }
      }

      currentStatement.execute("COMMIT");
      currentNumber = localNumber;
    } catch (Exception currentFailure) {
      currentStatement.execute("ROLLBACK");
      throw currentFailure;
    }
    return currentNumber;
  }

  /**
   * Register stage-available quests in original ID/request order. The catalog is fixed for the
   * lifetime of this runtime (import/migrations complete before listeners are started). Role,
   * history, active state, current reward cycle and inventory are still live in one write
   * transaction; an index hit is never authority to grant a quest or its rewards.
   */
  public int registerStageAvailable(long owner, List<String> ids, boolean everywhere) {
    if (this.availability == null) {
      if (everywhere) {
        throw new IllegalStateException("Whole-stage registration requires an index");
      }

      return this.registerAvailable(owner, ids);
    }
    if (!everywhere && ids.isEmpty()) {
      return 0;
    }

    try (var currentConnection = this.db.open()) {
      Role role = role(currentConnection, owner);
      BitSet eligible = this.availability.forRole(role);
      var state = new AvailabilityState(currentConnection, owner);
      var pending = new ArrayList<AcceptRule>();
      if (everywhere) {
        eligible.and(this.availability.listedQuests);
        for (int i = eligible.nextSetBit(0); i >= 0; i = eligible.nextSetBit(i + 1)) {
          collectCandidate(pending, state, this.availability.rules.get(i));
        }
      } else {
        for (String id : new LinkedHashSet<>(ids)) {
          Integer i = this.availability.byId.get(id);
          if (i != null && eligible.get(i)) {
            collectCandidate(pending, state, this.availability.rules.get(i));
          }
        }
      }
      if (pending.isEmpty()) {
        return 0;
      }

      try (var tx = new org.jfzr.feature.WriteTxn(currentConnection)) {
        // Re-check live state inside IMMEDIATE transaction so concurrent mutations remain
        // linearizable.
        var liveState = new AvailabilityState(currentConnection, owner);
        var confirmed = new ArrayList<AcceptRule>(pending.size());
        for (AcceptRule rule : pending) {
          collectCandidate(confirmed, liveState, rule);
        }
        int inserted =
            confirmed.isEmpty() ? 0 : insertAvailable(currentConnection, owner, confirmed);
        tx.commit();
        return inserted;
      }
    } catch (Exception failure) {
      throw new IllegalStateException("Refresh indexed quest eligibility failed", failure);
    }
  }

  private static void collectCandidate(
      List<AcceptRule> pending, AvailabilityState state, AcceptRule rule) throws Exception {
    if (!state.existing.contains(rule.id()) && state.eligible(rule)) {
      pending.add(rule);
    }
  }

  private static int insertAvailable(Connection connection, long owner, List<AcceptRule> pending)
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
      try (var insert =
          connection.prepareStatement(
              """
              INSERT OR IGNORE INTO character_quest(character_id,quest_id,state,source,on_notice,quest_type)
              SELECT ?,d.column1,'AVAILABLE','quest-runtime',0,
                (SELECT zh FROM quest_category_zh WHERE category=d.column2)
              FROM (VALUES %s) d ORDER BY d.column3
              """
                  .formatted(values))) {
        insert.setLong(1, owner);
        for (int i = 0; i < count; i++) {
          var rule = pending.get(offset + i);
          insert.setString(i * 2 + 2, rule.id());
          insert.setString(i * 2 + 3, rule.category());
        }
        inserted += insert.executeUpdate();
      }
    }
    return inserted;
  }

  private static final class AvailabilityIndex {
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

    private BitSet forRole(Role role) {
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

    private static AvailabilityIndex load(Database db) {
      long start = System.nanoTime();
      var rules = new ArrayList<AcceptRule>();
      var listed = new BitSet();
      try (var currentConnection = db.open();
          var statement = currentConnection.createStatement()) {
        var listedIds = new HashSet<String>(4096);
        try (var qRows = statement.executeQuery("SELECT DISTINCT Id FROM Quest")) {
          while (qRows.next()) {
            listedIds.add(qRows.getString(1));
          }
        }
        try (var rows =
            statement.executeQuery(
                "SELECT quest_id,category,level,definition_xml FROM quest_rule_definition ORDER BY"
                    + " quest_id")) {
          while (rows.next()) {
            String qid = rows.getString(1);
            var rule =
                new QuestRulesDao.Rule(
                    qid, rows.getString(2), rows.getInt(3), QuestRulesDao.parse(rows.getString(4)));
            if (listedIds.contains(qid)) {
              listed.set(rules.size());
            }

            rules.add(AcceptRule.from(rule));
          }
        }
        var result = new AvailabilityIndex(rules, listed);
        log.info(
            "[phase4] quest index ready rules={} listed={} ns={}",
            rules.size(),
            listed.cardinality(),
            System.nanoTime() - start);
        return result;
      } catch (Exception incomplete) {
        log.warn(
            "[phase4] quest index unavailable; using existing registration: {}",
            incomplete.toString());
        return null;
      }
    }
  }

  private static final Set<String> KNOWN_ACCEPT_FIELDS =
      Set.of(
          "Classes",
          "Level",
          "Items",
          "Licenses",
          "PrecedingQuests",
          "PrecedingQuestsTypeOr",
          "InacceptableQuests",
          "InacceptableWhenCompleted");

  private record AcceptRule(
      String id,
      String category,
      Set<String> classes,
      double min,
      double max,
      List<String> all,
      List<String> any,
      List<String> exclusiveActive,
      List<String> exclusiveCompleted,
      Map<String, String> items,
      Map<String, String> licenses,
      boolean supported) {
    static AcceptRule from(QuestRulesDao.Rule rule) {
      var accept = rule.accept();
      var bounds = questLevelBounds(accept.value("Level"));
      boolean validLevel = bounds == null || bounds.length == 2;
      return new AcceptRule(
          rule.id(),
          rule.category(),
          Set.copyOf(accept.child("Classes").strings()),
          bounds == null || !validLevel ? Double.NEGATIVE_INFINITY : bounds[0],
          bounds == null || !validLevel ? Double.POSITIVE_INFINITY : bounds[1],
          accept.child("PrecedingQuests").strings(),
          accept.child("PrecedingQuestsTypeOr").strings(),
          accept.child("InacceptableQuests").strings(),
          accept.child("InacceptableWhenCompleted").strings(),
          java.util.Collections.unmodifiableMap(accept.child("Items").pairs()),
          java.util.Collections.unmodifiableMap(accept.child("Licenses").pairs()),
          validLevel
              && accept.children().stream()
                  .noneMatch(
                      field -> !KNOWN_ACCEPT_FIELDS.contains(field.name()) && meaningful(field)));
    }

    boolean acceptsLevel(int level) {
      return !(level < this.min || level > this.max);
    }
  }

  private static final class AvailabilityState {
    private final Connection connection;
    private final long owner;
    private final LocalDate day = DailyGrants.businessDay();
    private final Set<String> history = new HashSet<>();
    private final Set<String> existing = new HashSet<>();
    private final Set<String> active = new HashSet<>();
    private final Map<String, Set<String>> cycles = new HashMap<>();
    private final Map<String, Long> cycleCount = new HashMap<>();
    private final Map<String, Long> itemCounts = new HashMap<>();
    private final Set<LicenseKey> licenses = new HashSet<>();

    private AvailabilityState(Connection inputConnection, long owner) throws Exception {
      this.connection = inputConnection;
      this.owner = owner;
      this.loadQuests();
      this.loadRewards();
      this.loadLicenses();
    }

    private PreparedStatement forOwner(String sql) throws Exception {
      var statement = this.connection.prepareStatement(sql);
      try {
        statement.setLong(1, this.owner);
        return statement;
      } catch (Exception failure) {
        try {
          statement.close();
        } catch (Exception close) {
          failure.addSuppressed(close);
        }
        throw failure;
      }
    }

    private void loadQuests() throws Exception {
      try (var findCharacterQuestHistory =
              this.forOwner("SELECT quest_id FROM character_quest_history WHERE character_id=?");
          var rows = findCharacterQuestHistory.executeQuery()) {
        while (rows.next()) {
          this.history.add(rows.getString(1));
        }
      }
      try (var findCharacterQuest =
              this.forOwner("SELECT quest_id,state FROM character_quest WHERE character_id=?");
          var rows = findCharacterQuest.executeQuery()) {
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
      try (var findCharacterQuestRewardEvent =
              this.forOwner(
                  """
                  SELECT quest_id,cycle FROM character_quest_reward_event WHERE character_id=? AND event='COMPLETE'
                  """);
          var rows = findCharacterQuestRewardEvent.executeQuery()) {
        while (rows.next()) {
          String id = rows.getString(1);
          this.cycles.computeIfAbsent(id, ignored -> new HashSet<>()).add(rows.getString(2));
          this.cycleCount.merge(id, 1L, Long::sum);
        }
      }
    }

    private void loadLicenses() throws Exception {
      try (var findCharacterStageLicense =
              this.forOwner(
                  "SELECT stage_id,difficulty FROM character_stage_license WHERE character_id=?");
          var rows = findCharacterStageLicense.executeQuery()) {
        while (rows.next()) {
          this.licenses.add(new LicenseKey(rows.getString(1), rows.getString(2)));
        }
      }
    }

    private boolean eligible(AcceptRule rule) throws Exception {
      if (!rule.supported()) {
        return false;
      }

      String cycle =
          switch (rule.category()) {
            case "DAILY", "LIMIT_DAILY" -> this.day.toString();
            case "WEEKLY" -> this.day.with(DayOfWeek.MONDAY).toString();
            case "REPEAT" -> Long.toString(this.cycleCount.getOrDefault(rule.id(), 0L));
            default -> "once";
          };
      if ("once".equals(cycle) && this.history.contains(rule.id())) {
        return false;
      }

      if (this.cycles.getOrDefault(rule.id(), Set.of()).contains(cycle)) {
        return false;
      }

      if (!this.history.containsAll(rule.all())) {
        return false;
      }

      if (!rule.any().isEmpty() && rule.any().stream().noneMatch(this.history::contains)) {
        return false;
      }

      if (rule.exclusiveCompleted().stream().anyMatch(this.history::contains)) {
        return false;
      }

      if (rule.exclusiveActive().stream()
          .anyMatch(id -> this.history.contains(id) || this.active.contains(id))) {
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
  }

  private record LicenseKey(String stage, String difficulty) {}

  public QuestRuntimeDao.Outcome accept(long acceptId, String acceptKey) {
    return this.mutate(acceptId, acceptKey, "", false, true);
  }

  public QuestRuntimeDao.Outcome complete(
      long completeId, String completeKey, String inputCompleteKey, boolean enabled) {
    return this.mutate(completeId, completeKey, inputCompleteKey, enabled, false);
  }

  private QuestRuntimeDao.Outcome mutate(
      long mutateId,
      String mutateKey,
      String inputMutateKey,
      boolean enabled,
      boolean inputEnabled) {
    try (Connection currentConnection = this.db.open();
        Statement currentStatement = currentConnection.createStatement(); ) {

      currentStatement.execute("PRAGMA busy_timeout=5000");
      currentStatement.execute("BEGIN IMMEDIATE");

      return mutateInTransaction(
          currentConnection,
          currentStatement,
          mutateId,
          mutateKey,
          inputMutateKey,
          enabled,
          inputEnabled);

    } catch (Exception localFailure) {
      throw new IllegalStateException("Quest transaction failed: " + mutateKey, localFailure);
    }
  }

  private static String selectReward(
      Connection inputConnection, QuestRulesDao.Value inputValue, QuestRuntimeDao.Role inputRole)
      throws Exception {
    for (String currentText : inputValue.child("SelectableItems").pairs().keySet()) {
      String localText;
      try (PreparedStatement findItemInfo =
          inputConnection.prepareStatement(
              "SELECT EquipInfo_EquipCategory FROM ItemInfo WHERE Id=? ORDER BY row_id LIMIT 1")) {
        findItemInfo.setString(1, currentText);

        try (ResultSet currentRows = findItemInfo.executeQuery()) {
          if (!currentRows.next()
              || currentRows.getString(1) != null
                  && !currentRows.getString(1).isBlank()
                  && !Arrays.asList(inputRole.categories().split("\\|"))
                      .contains(currentRows.getString(1))) {
            continue;
          }

          localText = currentText;
        }
      }

      return localText;
    }

    return "";
  }

  private static void setAccepted(
      Connection inputConnection, long setAcceptedId, QuestRulesDao.Rule inputRule)
      throws Exception {
    try (PreparedStatement insertCharacterQuest =
        inputConnection.prepareStatement(
            "INSERT INTO"
                + " character_quest(character_id,quest_id,state,state_num,accepted_at,source,on_notice,quest_type)"
                + " VALUES(?,?,'ACCEPTED',3,CURRENT_TIMESTAMP,'quest-runtime',0,(SELECT zh FROM"
                + " quest_category_zh WHERE category=?)) ON CONFLICT(character_id,quest_id) DO"
                + " UPDATE SET"
                + (" state='ACCEPTED',state_num=3,accepted_at=CURRENT_TIMESTAMP,completed_a"
                    + "t=NULL,source='quest-runtime'"))) {
      insertCharacterQuest.setLong(1, setAcceptedId);
      insertCharacterQuest.setString(2, inputRule.id());
      insertCharacterQuest.setString(3, inputRule.category());
      insertCharacterQuest.executeUpdate();
    }

    if (!inputRule.category().equals("MAIN")
        && number(
                inputConnection,
                "SELECT COUNT(*) FROM character_quest WHERE character_id=? AND on_notice<>0 AND"
                    + " state IN ('ACCEPTED','COMPLETABLE')",
                setAcceptedId)
            < 8L) {
      try (PreparedStatement updateCharacterQuest =
          inputConnection.prepareStatement(
              "UPDATE character_quest SET on_notice=1,notice_order=(SELECT"
                  + " COALESCE(MAX(notice_order),-1)+1 FROM character_quest WHERE character_id=?)"
                  + " WHERE character_id=? AND quest_id=?")) {
        updateCharacterQuest.setLong(1, setAcceptedId);
        updateCharacterQuest.setLong(2, setAcceptedId);
        updateCharacterQuest.setString(3, inputRule.id());
        updateCharacterQuest.executeUpdate();
      }
    }
  }

  private static void grantLicenses(
      Connection inputConnection,
      long grantLicensesId,
      QuestRulesDao.Rule inputRule,
      String grantLicensesKey)
      throws Exception {
    for (Entry currentEntry :
        inputRule.reward(grantLicensesKey).child("LicensesToGive").pairs().entrySet()) {
      try (PreparedStatement insertCharacterStageLicense =
          inputConnection.prepareStatement(
              "INSERT OR IGNORE INTO"
                  + " character_stage_license(character_id,stage_id,difficulty,oid,license_type,source)"
                  + " VALUES(?,?,?,(SELECT COALESCE(MAX(oid),0)+1 FROM"
                  + " character_stage_license),0,?)")) {
        insertCharacterStageLicense.setLong(1, grantLicensesId);
        insertCharacterStageLicense.setString(2, (String) currentEntry.getKey());
        insertCharacterStageLicense.setString(3, (String) currentEntry.getValue());
        insertCharacterStageLicense.setString(4, "quest:" + inputRule.id());
        insertCharacterStageLicense.executeUpdate();
      }
    }

    for (String currentText :
        inputRule.reward(grantLicensesKey).child("LicensesToRemove").strings()) {
      try (PreparedStatement deleteCharacterStageLicense =
          inputConnection.prepareStatement(
              "DELETE FROM character_stage_license WHERE character_id=? AND stage_id=?")) {
        deleteCharacterStageLicense.setLong(1, grantLicensesId);
        deleteCharacterStageLicense.setString(2, currentText);
        deleteCharacterStageLicense.executeUpdate();
      }
    }
  }

  public List<String> refresh(long refreshId) {
    try (Connection currentConnection = this.db.open();
        Statement currentStatement = currentConnection.createStatement(); ) {
      ArrayList entries;

      currentStatement.execute("BEGIN IMMEDIATE");
      ArrayList currentEntries = new ArrayList();

      try {
        ArrayList localEntries = readTrackedQuestIds(currentConnection, refreshId);

        for (String currentText :
            (java.lang.Iterable<String>) (java.lang.Iterable<?>) (localEntries)) {
          QuestRulesDao.Rule currentRule = QuestRulesDao.find(currentConnection, currentText);
          if (!(currentRule != null)) {
            continue;
          }

          int repaired =
              QuestDeadlockDoctor.repairVerifiedObjectiveType(currentConnection, refreshId, currentRule);
          initialize(currentConnection, refreshId, currentRule);
          boolean changed = refresh(currentConnection, refreshId, currentRule);
          if (changed || repaired > 0) {
            currentEntries.add(currentText);
          }
        }

        currentStatement.execute("COMMIT");
        entries = currentEntries;
      } catch (Exception currentFailure) {
        currentStatement.execute("ROLLBACK");
        throw currentFailure;
      }

      return entries;
    } catch (Exception localFailure) {
      throw new IllegalStateException("Refresh quest conditions failed", localFailure);
    }
  }

  private ArrayList readTrackedQuestIds(Connection currentConnection, long refreshId)
      throws Exception {
    ArrayList localEntries = new ArrayList();

    try (PreparedStatement findCharacterQuest =
        currentConnection.prepareStatement(
            "SELECT quest_id FROM character_quest WHERE character_id=? AND state IN"
                + " ('ACCEPTED','COMPLETABLE')")) {
      findCharacterQuest.setLong(1, refreshId);

      try (ResultSet currentRows = findCharacterQuest.executeQuery()) {
        while (currentRows.next()) {
          localEntries.add(currentRows.getString(1));
        }
      }
    }
    return localEntries;
  }

  private static void initialize(
      Connection inputConnection, long initializeId, QuestRulesDao.Rule inputRule)
      throws Exception {
    if (!QuestNpcScope.problem(inputConnection, initializeId, inputRule).isEmpty()) {
      return;
    }
    try (PreparedStatement insertCharacterQuestObjective =
        inputConnection.prepareStatement(
            "INSERT OR IGNORE INTO character_quest_objective VALUES(?,?,?,?,?,?,?)")) {
      for (QuestRulesDao.Value currentValue :
          inputRule.complete().child("NpcConditions").children()) {
        String localValue = currentValue.value("Type");
        if (!localValue.isBlank() && !localValue.equals("NONE")) {
          insertCharacterQuestObjective.setLong(1, initializeId);
          insertCharacterQuestObjective.setString(2, inputRule.id());
          insertCharacterQuestObjective.setString(3, localValue.toUpperCase(Locale.ROOT));
          insertCharacterQuestObjective.setString(4, currentValue.value("Key"));
          int currentNumber = (int) currentValue.number("Value", 0L);
          insertCharacterQuestObjective.setInt(5, currentNumber);
          insertCharacterQuestObjective.setInt(6, currentNumber);
          String approved = String.join("|", currentValue.child("ApprovedStages").strings());
          insertCharacterQuestObjective.setString(7, QuestNpcScope.stages(inputRule, currentValue, approved));
          insertCharacterQuestObjective.addBatch();
        }
      }

      insertCharacterQuestObjective.executeBatch();
    }

    for (QuestRulesDao.Value value2 : inputRule.complete().child("StageConditions").children()) {
      QuestRulesDao.Value value3 = value2.child("value");
      String value4 = value2.value("key");
      if (!value3.child("Multikills").children().isEmpty()
          || !value3.child("GotHitBySpecificNpcs").children().isEmpty()) {
        counter(inputConnection, initializeId, inputRule.id(), "PERFORMANCE", value4, 1);
      }
      if (value3.number("EnterCount", 0L) > 0L) {
        counter(
            inputConnection,
            initializeId,
            inputRule.id(),
            "ENTER",
            value4,
            (int) value3.number("EnterCount", 0L));
      }

      if (value3.number("ClearCount", 0L) > 0L || truth(value3.value("ClearAllSector"))) {
        counter(
            inputConnection,
            initializeId,
            inputRule.id(),
            "CLEAR",
            value4,
            (int) value3.number("ClearCount", 1L));
      }
    }

    initializeChainCounters(inputConnection, initializeId, inputRule);
    if (QuestEnhancementObjective.read(inputRule) != null) {
      counter(inputConnection, initializeId, inputRule.id(), "ENHANCE", QuestEnhancementObjective.TARGET, 1);
    }

    if (inputRule.complete().number("StageEnterCount", 0L) > 0L) {
      counter(
          inputConnection,
          initializeId,
          inputRule.id(),
          "ENTER",
          "*",
          (int) inputRule.complete().number("StageEnterCount", 0L));
    }
  }

  public static Set<String> recordSuccessfulEnhancement(Connection connection, long owner, long item,
      int oldLevel, int newLevel, List<String> grades) throws SQLException {
    try {
      return QuestEnhancementObjective.record(connection, owner, item, oldLevel, newLevel, grades);
    } catch (Exception failure) {
      throw new SQLException("Refresh verified enhancement objective", failure);
    }
  }

  private static void initializeChainCounters(
      Connection connection, long owner, QuestRulesDao.Rule rule) throws Exception {
    for (var stage : rule.complete().child("StageConditions").children()) {
      if (!stage.child("value").child("Chains").children().isEmpty()) {
        counter(connection, owner, rule.id(), "CHAINS", stage.value("key"), 1);
      }
    }
  }

  private static void counter(
      Connection inputConnection,
      long counterId,
      String counterKey,
      String inputCounterKey,
      String localCounterKey,
      int counterIndex)
      throws Exception {
    try (PreparedStatement insertCharacterQuestCounter =
        inputConnection.prepareStatement(
            "INSERT OR IGNORE INTO character_quest_counter VALUES(?,?,?,?,?,?)")) {
      insertCharacterQuestCounter.setLong(1, counterId);
      insertCharacterQuestCounter.setString(2, counterKey);
      insertCharacterQuestCounter.setString(3, inputCounterKey);
      insertCharacterQuestCounter.setString(4, localCounterKey);
      insertCharacterQuestCounter.setInt(5, counterIndex);
      insertCharacterQuestCounter.setInt(6, counterIndex);
      insertCharacterQuestCounter.executeUpdate();
    }
  }

  /**
   * The starter quest is granted after the native level requirement. Its first objective can be an
   * enemy already defeated in the SAME tutorial. Import only recorded, server-granted, eligible
   * kills in that exact run; never grant a free kill from a client clear or from somebody else's
   * run.
   */
  public void reconcileStarterTutorial(
      long character, String quest, String run, String stage, int wireDifficulty) {
    if (run == null || stage == null || run.isBlank() || stage.isBlank()) {
      return;
    }

    try (var currentConnection = this.db.open();
        var tx = currentConnection.createStatement()) {
      tx.execute("BEGIN IMMEDIATE");
      try {
        var rule = QuestRulesDao.find(currentConnection, quest);
        if (rule == null || !difficulty(currentConnection, rule, wireDifficulty)) {
          tx.execute("COMMIT");
          return;
        }
        try (var updateCharacterQuestObjective =
            currentConnection.prepareStatement(
                "UPDATE character_quest_objective AS o SET"
                    + " remaining_count=MIN(remaining_count,MAX(0,required_count-(SELECT COUNT(*)"
                    + " FROM monster_exp_death d WHERE d.character_id=o.character_id AND d.run_id=?"
                    + " AND d.stage_id=? AND d.npc_id=o.condition_key AND d.reason='GRANTED' AND"
                    + " d.amount>0))) WHERE character_id=? AND quest_id=? AND condition_type='ID'"
                    + " AND instr('|'||approved_stages||'|','|'||?||'|')>0 AND EXISTS(SELECT 1 FROM"
                    + " game_character ch JOIN ClassInfo ci ON CAST(ci.ClassType AS"
                    + " INTEGER)=ch.class_id JOIN character_quest cq ON cq.character_id=ch.id AND"
                    + " cq.quest_id=ci.DefaultQuest WHERE ch.id=o.character_id AND"
                    + " ci.DefaultQuest=o.quest_id AND cq.state IN ('ACCEPTED','COMPLETABLE'))")) {
          updateCharacterQuestObjective.setString(1, run);
          updateCharacterQuestObjective.setString(2, stage);
          updateCharacterQuestObjective.setLong(3, character);
          updateCharacterQuestObjective.setString(4, quest);
          updateCharacterQuestObjective.setString(5, stage);
          updateCharacterQuestObjective.executeUpdate();
        }
        refresh(currentConnection, character, rule);
        tx.execute("COMMIT");
      } catch (Exception currentFailure) {
        tx.execute("ROLLBACK");
        throw currentFailure;
      }
    } catch (Exception localFailure) {
      throw new IllegalStateException(
          "Could not reconcile real starter tutorial progress", localFailure);
    }
  }

  public void stageEvent(
      long stageEventId, String stageEventKey, int stageEventIndex, boolean enabled) {
    stageEvent(stageEventId, stageEventKey, stageEventIndex, enabled, null, null);
  }

  public void stageEvent(
      long stageEventId,
      String stageEventKey,
      int stageEventIndex,
      boolean enabled,
      String run,
      org.jfzr.balance.RunMetrics.QuestEvidence evidence) {
    try (Connection currentConnection = this.db.open();
        Statement currentStatement = currentConnection.createStatement(); ) {
      currentStatement.execute("BEGIN IMMEDIATE");

      try {
        ArrayList entries = new ArrayList();

        readAcceptedStageQuests(currentConnection, stageEventId, entries);

        for (String currentText : (java.lang.Iterable<String>) (java.lang.Iterable<?>) (entries)) {
          QuestRulesDao.Rule currentRule = QuestRulesDao.find(currentConnection, currentText);
          if (!(currentRule != null
              && difficulty(currentConnection, currentRule, stageEventIndex))) {
            continue;
          }

          if (run != null
              && !run.isBlank()
              && !recordStageEventOnce(
                  currentConnection, currentStatement, stageEventId, run, currentText, enabled)) {
            continue;
          }
          applyVerifiedStageObjectives(
              currentConnection,
              stageEventId,
              currentRule,
              enabled,
              evidence,
              stageEventKey,
              currentText);
        }

        currentStatement.execute("COMMIT");
      } catch (Exception currentFailure) {
        currentStatement.execute("ROLLBACK");
        throw currentFailure;
      }
    } catch (Exception localFailure) {
      throw new IllegalStateException("Record quest stage event failed", localFailure);
    }
  }

  private void applyVerifiedStageObjectives(
      Connection currentConnection,
      long stageEventId,
      QuestRulesDao.Rule currentRule,
      boolean enabled,
      org.jfzr.balance.RunMetrics.QuestEvidence evidence,
      String stageEventKey,
      String currentText)
      throws Exception {
    initialize(currentConnection, stageEventId, currentRule);
    if (enabled && evidence != null) {
      applyChainObjectives(currentConnection, stageEventId, currentRule, evidence, stageEventKey);
      for (var spec : currentRule.complete().child("StageConditions").children()) {
        if (!spec.value("key").equals(stageEventKey)) {
          continue;
        }

        var requirement = spec.child("value");
        boolean met = true;
        for (var entry : requirement.child("Multikills").pairs().entrySet()) {
          long size = Long.parseLong(entry.getKey()), count = Long.parseLong(entry.getValue());
          met &= size > 0 && count > 0 && evidence.groupsAtLeast(size) >= count;
        }
        for (var currentValue : requirement.child("GotHitBySpecificNpcs").children()) {
          // Only an all-NPC cap is evidenced by these counters (one such MAIN in CN).
          met &=
              currentValue.value("Type").equalsIgnoreCase("NONE")
                  && currentValue.value("Key").isBlank()
                  && evidence.hits() < currentValue.number("GotHitCount", 0);
        }
        if (met) {
          try (var updateCharacterQuestCounter =
              currentConnection.prepareStatement(
                  "UPDATE character_quest_counter SET remaining_count=0 WHERE"
                      + " character_id=? AND quest_id=? AND kind='PERFORMANCE' AND"
                      + " target=?")) {
            updateCharacterQuestCounter.setLong(1, stageEventId);
            updateCharacterQuestCounter.setString(2, currentText);
            updateCharacterQuestCounter.setString(3, stageEventKey);
            updateCharacterQuestCounter.executeUpdate();
          }
        }
      }
    }

    try (PreparedStatement currentUpdateCharacterQuestCounter =
        currentConnection.prepareStatement(
            "UPDATE character_quest_counter SET remaining_count=MAX(0,remaining_count-1)"
                + " WHERE character_id=? AND quest_id=? AND kind=? AND target IN (?,?)")) {
      currentUpdateCharacterQuestCounter.setLong(1, stageEventId);
      currentUpdateCharacterQuestCounter.setString(2, currentText);
      currentUpdateCharacterQuestCounter.setString(3, enabled ? "CLEAR" : "ENTER");
      currentUpdateCharacterQuestCounter.setString(4, stageEventKey);
      currentUpdateCharacterQuestCounter.setString(5, "*");
      currentUpdateCharacterQuestCounter.executeUpdate();
    }

    refresh(currentConnection, stageEventId, currentRule);
  }

  private static void applyChainObjectives(
      Connection connection, long owner, QuestRulesDao.Rule rule,
      org.jfzr.balance.RunMetrics.QuestEvidence evidence, String stageKey) throws SQLException {
    for (var stage : rule.complete().child("StageConditions").children()) {
      if (!stageKey.equals(stage.value("key"))) {
        continue;
      }
      var chains = stage.child("value").child("Chains").pairs();
      if (!matchesChains(chains, evidence)) {
        continue;
      }
      try (var update = connection.prepareStatement(
          "UPDATE character_quest_counter SET remaining_count=0"
              + " WHERE character_id=? AND quest_id=? AND kind='CHAINS' AND target=?")) {
        update.setLong(1, owner);
        update.setString(2, rule.id());
        update.setString(3, stageKey);
        update.executeUpdate();
      }
    }
  }

  private static boolean chainCounterCompleted(
      Connection connection, long owner, String quest, QuestRulesDao.Value stage) throws Exception {
    if (stage.child("value").child("Chains").children().isEmpty()) {
      return true;
    }
    String sql = "SELECT COUNT(*) FROM character_quest_counter"
        + " WHERE character_id=? AND quest_id=? AND kind='CHAINS'"
        + " AND target=? AND required_count=1 AND remaining_count=0";
    return number(connection, sql, owner, quest, stage.value("key")) == 1L;
  }

  private static boolean matchesChains(
      Map<String, String> chains, org.jfzr.balance.RunMetrics.QuestEvidence evidence) {
    if (chains.isEmpty()) {
      return false;
    }
    for (var entry : chains.entrySet()) {
      long size = Long.parseLong(entry.getKey());
      long count = Long.parseLong(entry.getValue());
      if (size <= 0 || count <= 0 || evidence.chainsAtLeast(size) < count) {
        return false;
      }
    }
    return true;
  }

  public boolean allowsDifficulty(String allowsDifficultyKey, int allowsDifficultyIndex) {
    try {
      boolean enabled;
      try (Connection currentConnection = this.db.open()) {
        enabled = allowsDifficulty(currentConnection, allowsDifficultyKey, allowsDifficultyIndex);
      }

      return enabled;
    } catch (Exception currentFailure) {
      throw new IllegalStateException("Read quest minimum difficulty failed", currentFailure);
    }
  }

  public static boolean allowsDifficulty(Connection inputConnection, String quest, int wire)
      throws Exception {
    var rule = QuestRulesDao.find(inputConnection, quest);
    return rule != null && difficulty(inputConnection, rule, wire);
  }

  private static boolean difficulty(
      Connection inputConnection, QuestRulesDao.Rule inputRule, int difficultyIndex)
      throws Exception {
    String currentValue = inputRule.complete().value("MinimumDifficulty");
    if (currentValue.isBlank()) {
      return true;
    } else {
      boolean enabled;
      try (PreparedStatement findStageDifficultyEnum =
          inputConnection.prepareStatement(
              "SELECT wire_value FROM stage_difficulty_enum WHERE name=?")) {
        findStageDifficultyEnum.setString(1, currentValue);

        try (ResultSet currentRows = findStageDifficultyEnum.executeQuery()) {
          enabled = currentRows.next() && difficultyIndex >= currentRows.getInt(1);
        }
      }

      return enabled;
    }
  }

  static boolean refresh(Connection inputConnection, long refreshId, QuestRulesDao.Rule inputRule)
      throws Exception {
    if (QuestSummonRequirement.unresolved(inputRule)
        || !QuestNpcScope.problem(inputConnection, refreshId, inputRule).isEmpty()) {
      return false;
    }
    boolean currentReady = ready(inputConnection, refreshId, inputRule);

    boolean enabled;
    try (PreparedStatement updateCharacterQuest =
        inputConnection.prepareStatement(
            "UPDATE character_quest SET state=?,state_num=?,updated_at=CURRENT_TIMESTAMP WHERE"
                + " character_id=? AND quest_id=? AND state IN ('ACCEPTED','COMPLETABLE') AND"
                + " state<>?")) {
      String currentText = currentReady ? "COMPLETABLE" : "ACCEPTED";
      updateCharacterQuest.setString(1, currentText);
      updateCharacterQuest.setInt(2, currentReady ? 1 : 3);
      updateCharacterQuest.setLong(3, refreshId);
      updateCharacterQuest.setString(4, inputRule.id());
      updateCharacterQuest.setString(5, currentText);
      enabled = updateCharacterQuest.executeUpdate() > 0;
    }

    return enabled;
  }

  private static boolean ready(
      Connection inputConnection, long readyId, QuestRulesDao.Rule inputRule) throws Exception {
    if (QuestSummonRequirement.unresolved(inputRule)
        || !QuestNpcScope.problem(inputConnection, readyId, inputRule).isEmpty()) {
      return false;
    }
    List entries = inputRule.complete().child("Classes").strings();
    if (!entries.isEmpty() && !entries.contains(role(inputConnection, readyId).classCode())) {
      return false;
    } else if (number(
            inputConnection,
            "SELECT COUNT(*) FROM character_quest_objective WHERE character_id=? AND quest_id=? AND"
                + " remaining_count>0",
            readyId,
            inputRule.id())
        > 0L) {
      return false;
    } else if (number(
            inputConnection,
            "SELECT COUNT(*) FROM character_quest_counter WHERE character_id=? AND quest_id=? AND"
                + " remaining_count>0",
            readyId,
            inputRule.id())
        > 0L) {
      return false;
    } else {
      for (Entry currentEntry : inputRule.complete().child("Items").pairs().entrySet()) {
        if (RewardInventory.count(inputConnection, readyId, (String) currentEntry.getKey())
            < Long.parseLong((String) currentEntry.getValue())) {
          return false;
        }
      }

      for (QuestRulesDao.Value currentValue : inputRule.complete().children()) {
        if ("EnhanceItems".equals(currentValue.name())
            && QuestEnhancementObjective.recorded(inputConnection, readyId, inputRule)) {
          continue;
        }
        if (!Set.of(
                    "MinimumDifficulty",
                    "Classes",
                    "Items",
                    "NpcConditions",
                    "StageConditions",
                    "StageEnterCount",
                    "IsAllowExpirableItems")
                .contains(currentValue.name())
            && meaningful(currentValue)) {
          return false;
        }
      }

      for (QuestRulesDao.Value localValue :
          inputRule.complete().child("StageConditions").children()) {
        if (!chainCounterCompleted(inputConnection, readyId, inputRule.id(), localValue)) {
          return false;
        }
        for (QuestRulesDao.Value value2 : localValue.child("value").children()) {
          if (!Set.of(
                      "EnterCount",
                      "ClearCount",
                      "ClearAllSector",
                      "Multikills",
                      "Chains",
                      "GotHitBySpecificNpcs")
                  .contains(value2.name())
              && meaningful(value2)) {
            return false;
          }
        }
      }

      return true;
    }
  }

  /**
   * Add only quest items named by the active CN definition, for this NPC/rank, stage and
   * difficulty. The caller already owns the same IMMEDIATE transaction as the death record. Count
   * only unclaimed drops in this reachable sector: abandoning an old run must not stall a quest.
   */
  static void appendCollectibles(
      Connection inputConnection,
      long owner,
      String run,
      String sector,
      String stage,
      String difficulty,
      String npc,
      String rank,
      List<MonsterLootDao.Item> drops,
      java.util.random.RandomGenerator rng)
      throws Exception {
    var active = activeItemRules(inputConnection, owner);
    if (active.isEmpty()) {
      return;
    }

    int wire =
        (int)
            number(
                inputConnection,
                "SELECT wire_value FROM stage_difficulty_enum WHERE name=?",
                difficulty);
    if (wire <= 0) {
      return;
    }

    var planned = new java.util.HashMap<String, Integer>();
    for (var currentItem : drops) {
      planned.merge(currentItem.id(), currentItem.count(), Integer::sum);
    }

    var awarded = new java.util.HashSet<String>();
    for (var rule : active) {
      if (!difficulty(inputConnection, rule, wire)) {
        continue;
      }

      var needed = rule.complete().child("Items").pairs();
      appendRuleCollectibles(
          inputConnection,
          new QuestDropContext(owner, run, sector, stage, npc, rank),
          drops,
          rng,
          planned,
          awarded,
          rule,
          needed);
    }
  }

  private static List<QuestRulesDao.Rule> activeItemRules(Connection inputConnection, long owner)
      throws Exception {
    var result = new ArrayList<QuestRulesDao.Rule>();
    try (var findCharacterQuest =
        inputConnection.prepareStatement(
            """
            SELECT d.quest_id,d.category,d.level,d.definition_xml FROM character_quest a
            JOIN quest_rule_definition d ON d.quest_id=a.quest_id
            WHERE a.character_id=? AND a.state IN ('ACCEPTED','COMPLETABLE')
            AND instr(d.definition_xml,'<Items type=')>0 ORDER BY d.quest_id
            """)) {
      findCharacterQuest.setLong(1, owner);
      try (var rows = findCharacterQuest.executeQuery()) {
        while (rows.next()) {
          var currentRule =
              new QuestRulesDao.Rule(
                  rows.getString(1),
                  rows.getString(2),
                  rows.getInt(3),
                  QuestRulesDao.parse(rows.getString(4)));
          if (!currentRule.complete().child("Items").children().isEmpty()) {
            result.add(currentRule);
          }
        }
      }
    }
    return result;
  }

  static Set<String> refreshInventoryItem(Connection inputConnection, long owner, String id)
      throws Exception {
    Set<String> changed = new java.util.HashSet<>();
    for (var rule : activeItemRules(inputConnection, owner)) {
      if (rule.complete().child("Items").pairs().containsKey(id)
          && refresh(inputConnection, owner, rule)) {
        changed.add(rule.id());
      }
    }
    return Set.copyOf(changed);
  }

  public boolean giveUp(long giveUpId, String giveUpKey) {
    try (Connection currentConnection = this.db.open();
        Statement currentStatement = currentConnection.createStatement(); ) {
      currentStatement.execute("BEGIN IMMEDIATE");

      try {
        QuestRulesDao.Rule currentRule = QuestRulesDao.find(currentConnection, giveUpKey);
        if (currentRule != null
            && !truth(currentRule.root().value("CannotGiveUp"))
            && !truth(currentRule.root().value("UnableToGiveUp"))) {
          int currentNumber = resetAbandonedQuest(currentConnection, giveUpId, giveUpKey);

          if (currentNumber > 0) {
            clearQuestProgressForAbandon(currentConnection, giveUpId, giveUpKey);
          }

          currentStatement.execute("COMMIT");
          return currentNumber > 0;
        }

        currentStatement.execute("ROLLBACK");
        return false;
      } catch (Exception currentFailure) {
        currentStatement.execute("ROLLBACK");
        throw currentFailure;
      }
    } catch (Exception localFailure) {
      throw new IllegalStateException("Give up quest failed", localFailure);
    }
  }

  private static String state(Connection inputConnection, long stateId, String stateKey)
      throws Exception {
    String currentText;
    try (PreparedStatement findCharacterQuest =
        inputConnection.prepareStatement(
            "SELECT state FROM character_quest WHERE character_id=? AND quest_id=?")) {
      findCharacterQuest.setLong(1, stateId);
      findCharacterQuest.setString(2, stateKey);

      try (ResultSet currentRows = findCharacterQuest.executeQuery()) {
        currentText = currentRows.next() ? currentRows.getString(1) : "";
      }
    }

    return currentText;
  }

  private static int setting(Connection inputConnection, String settingKey) throws Exception {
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

  private static long number(Connection inputConnection, String numberKey, Object... arguments)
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

  private static boolean truth(String truthKey) {
    return truthKey.equalsIgnoreCase("true") || truthKey.equals("1");
  }

  private static boolean meaningful(QuestRulesDao.Value inputValue) {
    return !inputValue.children().isEmpty()
        || !Set.of("", "0", "false", "NONE", "(0, 0)", "(0,0)").contains(inputValue.text());
  }

  public static record Outcome(
      String code,
      boolean changed,
      List<FeatureDb.InventoryChange> items,
      List<RewardInventory.Removed> removed,
      CharacterProgressionDao.Change progression,
      long oldGold,
      long gold,
      CharacterPromotionDao.Change promotion,
      boolean freshCompletionReceipt) {
    public Outcome(String code, boolean changed, List<FeatureDb.InventoryChange> items,
        List<RewardInventory.Removed> removed, CharacterProgressionDao.Change progression,
        long oldGold, long gold, CharacterPromotionDao.Change promotion) {
      this(code, changed, items, removed, progression, oldGold, gold, promotion, false);
    }

    public boolean ok() {
      return this.code.equals("OK");
    }

    static QuestRuntimeDao.Outcome fail(String failKey) {
      return new QuestRuntimeDao.Outcome(failKey, false, List.of(), List.of(), null, 0L, 0L, null);
    }
  }

  private static record Role(int level, String classCode, String categories, long gold) {}

  private static String questHistoryFailure(
      Connection inputConnection, long eligibilityFailureId, QuestRulesDao.Value currentValue)
      throws Exception {
    for (String currentText : currentValue.child("PrecedingQuests").strings()) {
      if (!hasHistory(inputConnection, eligibilityFailureId, currentText)) {
        return "PRECEDING_QUEST_REQUIRED|" + currentText;
      }
    }

    List currentEntries = currentValue.child("PrecedingQuestsTypeOr").strings();
    if (!currentEntries.isEmpty()) {
      boolean currentEnabled = false;

      for (String localText :
          (java.lang.Iterable<String>) (java.lang.Iterable<?>) (currentEntries)) {
        currentEnabled |= hasHistory(inputConnection, eligibilityFailureId, localText);
      }

      if (!currentEnabled) {
        return "PRECEDING_QUEST_OR_REQUIRED|" + String.join(",", currentEntries);
      }
    }

    for (String text2 : currentValue.child("InacceptableWhenCompleted").strings()) {
      if (hasHistory(inputConnection, eligibilityFailureId, text2)) {
        return "EXCLUSIVE_QUEST_COMPLETED|" + text2;
      }
    }

    for (String text3 : currentValue.child("InacceptableQuests").strings()) {
      if (hasHistory(inputConnection, eligibilityFailureId, text3)
          || number(
                  inputConnection,
                  "SELECT COUNT(*) FROM character_quest WHERE character_id=? AND quest_id=?"
                      + " AND state IN ('ACCEPTED','COMPLETABLE')",
                  eligibilityFailureId,
                  text3)
              > 0L) {
        return "EXCLUSIVE_QUEST_ACTIVE|" + text3;
      }
    }

    return "";
  }

  private static String questRequirementsFailure(
      Connection inputConnection, long eligibilityFailureId, QuestRulesDao.Value currentValue)
      throws Exception {
    for (Entry currentEntry : currentValue.child("Items").pairs().entrySet()) {
      if (RewardInventory.count(
              inputConnection, eligibilityFailureId, (String) currentEntry.getKey())
          < Long.parseLong((String) currentEntry.getValue())) {
        return "ACCEPT_ITEM_REQUIRED|"
            + (String) currentEntry.getKey()
            + "|"
            + (String) currentEntry.getValue();
      }
    }

    for (Entry localEntry : currentValue.child("Licenses").pairs().entrySet()) {
      if (number(
              inputConnection,
              "SELECT COUNT(*) FROM character_stage_license WHERE character_id=? AND"
                  + " stage_id=? AND difficulty=?",
              eligibilityFailureId,
              localEntry.getKey(),
              localEntry.getValue())
          == 0L) {
        return "ACCEPT_LICENSE_REQUIRED|"
            + (String) localEntry.getKey()
            + "|"
            + (String) localEntry.getValue();
      }
    }

    for (QuestRulesDao.Value localValue : currentValue.children()) {
      if (!Set.of(
                  "Classes",
                  "Level",
                  "Items",
                  "Licenses",
                  "PrecedingQuests",
                  "PrecedingQuestsTypeOr",
                  "InacceptableQuests",
                  "InacceptableWhenCompleted")
              .contains(localValue.name())
          && meaningful(localValue)) {
        return "ACCEPT_CONDITION_UNSUPPORTED|" + localValue.name();
      }
    }

    return "";
  }

  private static QuestRuntimeDao.Outcome prepareQuestAcceptance(
      Connection currentConnection,
      Statement currentStatement,
      long mutateId,
      QuestRulesDao.Rule currentRule,
      QuestRuntimeDao.Role currentRole,
      String currentState)
      throws Exception {
    if (Set.of("ACCEPTED", "COMPLETABLE").contains(currentState)) {
      currentStatement.execute("ROLLBACK");
      return new QuestRuntimeDao.Outcome(
          "OK", false, List.of(), List.of(), null, currentRole.gold(), currentRole.gold(), null);
    }

    String currentEligibilityFailure =
        eligibilityFailure(currentConnection, mutateId, currentRule, false);
    if (!currentEligibilityFailure.isEmpty()) {
      currentStatement.execute("ROLLBACK");
      return QuestRuntimeDao.Outcome.fail(currentEligibilityFailure);
    }

    if (!Set.of("", "AVAILABLE", "GIVEN_UP").contains(currentState)) {
      currentStatement.execute("ROLLBACK");
      return QuestRuntimeDao.Outcome.fail("QUEST_STATE_INVALID|" + currentState);
    }

    if (number(
            currentConnection,
            "SELECT COUNT(*) FROM character_quest WHERE character_id=? AND state IN"
                + " ('ACCEPTED','COMPLETABLE')",
            mutateId)
        >= (long) setting(currentConnection, "quest.max_accepted")) {
      currentStatement.execute("ROLLBACK");
      return QuestRuntimeDao.Outcome.fail("QUEST_LIMIT");
    }

    setAccepted(currentConnection, mutateId, currentRule);
    initialize(currentConnection, mutateId, currentRule);

    return null;
  }

  private static QuestRuntimeDao.Outcome prepareBatchCompletion(
      Connection currentConnection,
      Statement currentStatement,
      long mutateId,
      QuestRulesDao.Rule currentRule,
      QuestRuntimeDao.Role currentRole,
      String currentState)
      throws Exception {
    if (!currentRule.category().equals("MAIN")
        || currentRule.level()
            > currentRole.level() - setting(currentConnection, "quest.batch_main_level_gap")) {
      currentStatement.execute("ROLLBACK");
      return QuestRuntimeDao.Outcome.fail("LEVEL_REQUIRED");
    }

    if (!eligible(currentConnection, mutateId, currentRule, true)) {
      currentStatement.execute("ROLLBACK");
      return QuestRuntimeDao.Outcome.fail("INELIGIBLE");
    }

    if (!Set.of("ACCEPTED", "COMPLETABLE").contains(currentState)) {
      setAccepted(currentConnection, mutateId, currentRule);
      initialize(currentConnection, mutateId, currentRule);
    }

    return null;
  }

  private static QuestRuntimeDao.Outcome prepareNormalCompletion(
      Connection currentConnection,
      Statement currentStatement,
      long mutateId,
      QuestRulesDao.Rule currentRule,
      String currentState)
      throws Exception {
    if (!Set.of("ACCEPTED", "COMPLETABLE").contains(currentState)) {
      currentStatement.execute("ROLLBACK");
      return QuestRuntimeDao.Outcome.fail("NOT_ACTIVE");
    }

    initialize(currentConnection, mutateId, currentRule);
    if (!ready(currentConnection, mutateId, currentRule)) {
      currentStatement.execute("ROLLBACK");
      return QuestRuntimeDao.Outcome.fail("NOT_COMPLETABLE");
    }

    return null;
  }

  private static void archiveCompletedQuest(
      Connection currentConnection,
      long mutateId,
      String mutateKey,
      String inputMutateKey,
      boolean enabled)
      throws Exception {
    try (PreparedStatement insertCharacterQuestHistory =
        currentConnection.prepareStatement(
            "INSERT INTO"
                + (" character_quest_history(character_id,quest_id,state,reward,accepted_at"
                    + ",completed_at,submitted_at,source,quest_type)")
                + " SELECT"
                + (" character_id,quest_id,'COMPLETED',?,accepted_at,CURRENT_TIMESTAMP,CURR"
                    + "ENT_TIMESTAMP,?,quest_type")
                + " FROM character_quest WHERE character_id=? AND quest_id=? ON"
                + " CONFLICT(character_id,quest_id) DO UPDATE SET"
                + (" reward=excluded.reward,completed_at=excluded.completed_at,submitted_at"
                    + "=excluded.submitted_at,source=excluded.source"))) {
      insertCharacterQuestHistory.setString(1, inputMutateKey);
      insertCharacterQuestHistory.setString(
          2, enabled ? "quest-batch-0xC752" : "quest-submit-0x0138");
      insertCharacterQuestHistory.setLong(3, mutateId);
      insertCharacterQuestHistory.setString(4, mutateKey);
      if (insertCharacterQuestHistory.executeUpdate() != 1) {
        throw new IllegalStateException("No active quest to archive");
      }
    }

    for (String localText :
        List.of("character_quest_objective", "character_quest_counter", "character_quest")) {
      try (PreparedStatement localStatement =
          currentConnection.prepareStatement(
              "DELETE FROM " + localText + " WHERE character_id=? AND quest_id=?")) {
        localStatement.setLong(1, mutateId);
        localStatement.setString(2, mutateKey);
        localStatement.executeUpdate();
      }
    }
  }

  private static QuestGrant applyConfiguredQuestReward(
      Connection currentConnection,
      long mutateId,
      String mutateKey,
      String inputMutateKey,
      boolean enabled,
      boolean inputEnabled,
      QuestRulesDao.Rule currentRule,
      QuestRuntimeDao.Role currentRole,
      String currentText,
      String currentCycle,
      QuestRulesDao.Value currentValue,
      Map lookup,
      List entries,
      List currentEntries)
      throws Exception {
    CharacterProgressionDao.Change change = null;
    CharacterPromotionDao.Change currentChange = null;
    long currentGold = currentRole.gold();
    removeQuestRewardItems(
        currentConnection,
        mutateId,
        enabled,
        inputEnabled,
        currentRule,
        currentValue,
        currentEntries);
    for (Entry localEntry : currentValue.child("ItemsToGive").pairs().entrySet()) {
      entries.addAll(
          RewardInventory.give(
              currentConnection,
              mutateId,
              (String) localEntry.getKey(),
              Integer.parseInt((String) localEntry.getValue())));
    }

    if (!inputMutateKey.isBlank()) {
      entries.addAll(
          RewardInventory.give(
              currentConnection,
              mutateId,
              inputMutateKey,
              Integer.parseInt((String) lookup.get(inputMutateKey))));
    }

    if (!inputEnabled) {
      QuestCredit credit =
          creditCompletionReward(
              currentConnection,
              mutateId,
              mutateKey,
              currentRule,
              currentRole,
              currentCycle,
              currentValue,
              currentGold);
      change = credit.change();
      currentGold = credit.currentGold();
    }

    grantLicenses(currentConnection, mutateId, currentRule, currentText);
    QuestAuxiliaryDao.grant(currentConnection, mutateId, mutateKey, currentValue);
    if (!inputEnabled) {
      currentChange = CharacterPromotionDao.grant(currentConnection, mutateId, currentRule);
    }

    verifyKnownQuestRewards(currentValue, mutateKey);
    return new QuestGrant(change, currentChange, currentGold);
  }

  private static void removeQuestRewardItems(
      Connection currentConnection,
      long mutateId,
      boolean enabled,
      boolean inputEnabled,
      QuestRulesDao.Rule currentRule,
      QuestRulesDao.Value currentValue,
      List currentEntries)
      throws Exception {
    // Some CN definitions repeat the same collectible in both lists; consume once,
    // not twice. Ordinary equipment held as a prerequisite is not a collectible.
    var removals = new java.util.LinkedHashMap<>(currentValue.child("ItemsToRemove").pairs());
    if (!inputEnabled) {
      var needs = currentRule.complete().child("Items").pairs();
      for (var drop : currentRule.root().child("QuestItemDropInfos").children()) {
        String id = drop.value("ItemId");
        if (needs.containsKey(id)) {
          removals.merge(
              id,
              needs.get(id),
              (localMutateKey, mutateKey2) ->
                  Integer.toString(
                      Math.max(Integer.parseInt(localMutateKey), Integer.parseInt(mutateKey2))));
        }
      }
    }
    for (Entry currentEntry : removals.entrySet()) {
      int localNumber = Integer.parseInt((String) currentEntry.getValue());
      if (enabled
          && currentRule.complete().child("Items").pairs().containsKey(currentEntry.getKey())) {
        localNumber =
            (int)
                Math.min(
                    (long) localNumber,
                    RewardInventory.count(
                        currentConnection, mutateId, (String) currentEntry.getKey()));
      }

      if (localNumber > 0) {
        currentEntries.addAll(
            RewardInventory.remove(
                currentConnection, mutateId, (String) currentEntry.getKey(), localNumber));
      }
    }
  }

  private static QuestCredit creditCompletionReward(
      Connection currentConnection,
      long mutateId,
      String mutateKey,
      QuestRulesDao.Rule currentRule,
      QuestRuntimeDao.Role currentRole,
      String currentCycle,
      QuestRulesDao.Value currentValue,
      long currentGold)
      throws Exception {
    long number2 = currentValue.number("BonusExp", 0L);
    long identifier;
    long currentIdentifier = 0L;

    try (PreparedStatement findQuestRewardByLevel =
        currentConnection.prepareStatement(
            "SELECT exp,gold FROM quest_reward_by_level WHERE level=?")) {
      findQuestRewardByLevel.setInt(1, currentRule.level());

      try (ResultSet currentRows = findQuestRewardByLevel.executeQuery()) {
        if (!currentRows.next()) {
          throw new IllegalStateException("Missing quest reward level " + currentRule.level());
        }

        identifier = Math.addExact(number2, currentRows.getLong(1));
        currentIdentifier = currentRows.getLong(2);
      }
    }

    String localValue = currentValue.value("ExpRate");
    if (!localValue.isBlank() && Double.parseDouble(localValue) > 0.0) {
      identifier =
          (long)
              ((double) CharacterProgressionDao.required(currentConnection, currentRole.level())
                  * Double.parseDouble(localValue));
    }

    CharacterProgressionDao.Change change =
        CharacterProgressionDao.grant(
            currentConnection,
            mutateId,
            "quest:" + mutateKey + ":" + currentCycle,
            identifier,
            "quest");
    currentGold =
        Math.addExact(
            currentGold, Math.addExact(currentIdentifier, currentValue.number("Gold", 0L)));
    if (currentGold > 2147483647L) {
      throw new IllegalStateException("Quest gold exceeds native range");
    }

    try (PreparedStatement updateGameCharacter =
        currentConnection.prepareStatement("UPDATE game_character SET gold=? WHERE id=?")) {
      updateGameCharacter.setLong(1, currentGold);
      updateGameCharacter.setLong(2, mutateId);
      updateGameCharacter.executeUpdate();
    }
    return new QuestCredit(change, currentGold);
  }

  private record QuestGrant(
      CharacterProgressionDao.Change change,
      CharacterPromotionDao.Change currentChange,
      long currentGold) {}

  private record QuestCredit(CharacterProgressionDao.Change change, long currentGold) {}

  private static boolean recordStageEventOnce(
      Connection currentConnection,
      Statement currentStatement,
      long stageEventId,
      String run,
      String currentText,
      boolean enabled)
      throws Exception {
    currentStatement.execute(
        "CREATE TABLE IF NOT EXISTS p3_quest_stage_event(character_id INTEGER NOT"
            + " NULL,run_id TEXT NOT NULL,quest_id TEXT NOT NULL,event TEXT NOT"
            + " NULL,PRIMARY KEY(character_id,run_id,quest_id,event))");
    try (var insertP =
        currentConnection.prepareStatement(
            "INSERT OR IGNORE INTO p3_quest_stage_event VALUES(?,?,?,?)")) {
      insertP.setLong(1, stageEventId);
      insertP.setString(2, run);
      insertP.setString(3, currentText);
      insertP.setString(4, enabled ? "CLEAR" : "ENTER");
      return insertP.executeUpdate() != 0;
    }
  }

  private static void appendRuleCollectibles(
      Connection inputConnection,
      QuestDropContext context,
      List<MonsterLootDao.Item> drops,
      java.util.random.RandomGenerator rng,
      Map<String, Integer> planned,
      Set<String> awarded,
      QuestRulesDao.Rule rule,
      Map<String, String> needed)
      throws Exception {
    long owner = context.owner();
    String run = context.run(), sector = context.sector(), stage = context.stage();
    String npc = context.npc(), rank = context.rank();

    for (var drop : rule.root().child("QuestItemDropInfos").children()) {
      var id = drop.value("ItemId");
      var stages = drop.child("Stages").strings();
      String kind = drop.value("Type"), key = drop.value("Key");
      if (!needed.containsKey(id)
          || awarded.contains(id)
          || (!stages.isEmpty() && !stages.contains(stage))) {
        continue;
      }

      if (!(("ID".equalsIgnoreCase(kind) && npc.equals(key))
          || ("RANK".equalsIgnoreCase(kind) && rank.equalsIgnoreCase(key)))) {
        continue;
      }

      long deficit =
          Long.parseLong(needed.get(id))
              - RewardInventory.count(inputConnection, owner, id)
              - planned.getOrDefault(id, 0)
              - number(
                  inputConnection,
                  "SELECT COALESCE(sum(quantity),0) FROM monster_ground_loot WHERE character_id=?"
                      + " AND run_id=? AND sector_id=? AND item_id=? AND state='GROUND'",
                  owner,
                  run,
                  sector,
                  id);
      double probability = Double.parseDouble(drop.value("Probability"));
      if (deficit <= 0
          || !Double.isFinite(probability)
          || probability <= 0
          || probability > 1
          || probability < 1 && rng.nextDouble() >= probability) {
        continue;
      }

      appendDefinedCollectible(inputConnection, id, drops, awarded);
    }
  }

  private static void appendDefinedCollectible(
      Connection inputConnection, String id, List<MonsterLootDao.Item> drops, Set<String> awarded)
      throws SQLException {
    try (var findItemInfo =
        inputConnection.prepareStatement(
            "SELECT grade FROM ItemInfo i JOIN inventory_tab_map t ON t.code=i.InventoryTab AND"
                + " t.code<>'PENDING' WHERE i.Id=? ORDER BY i.row_id LIMIT 1")) {
      findItemInfo.setString(1, id);
      try (var rows = findItemInfo.executeQuery()) {
        if (!rows.next()) {
          return;
        }
        // missing original item is not a licence to invent an ID
        drops.add(
            new MonsterLootDao.Item(
                id, 1, 0, java.util.Objects.toString(rows.getString(1), ""), Map.of()));
        awarded.add(id);
      }
    }
  }

  private record QuestDropContext(
      long owner, String run, String sector, String stage, String npc, String rank) {}

  private static void clearQuestProgressForAbandon(
      Connection currentConnection, long giveUpId, String giveUpKey) throws SQLException {
    for (String currentText : List.of("character_quest_objective", "character_quest_counter")) {
      try (PreparedStatement localStatement =
          currentConnection.prepareStatement(
              "DELETE FROM " + currentText + " WHERE character_id=? AND quest_id=?")) {
        localStatement.setLong(1, giveUpId);
        localStatement.setString(2, giveUpKey);
        localStatement.executeUpdate();
      }
    }
  }

  private static int registerRewardEvent(
      Connection currentConnection,
      long mutateId,
      String mutateKey,
      String currentText,
      String currentCycle,
      String inputMutateKey)
      throws Exception {
    int currentNumber;
    try (PreparedStatement insertCharacterQuestRewardEvent =
        currentConnection.prepareStatement(
            "INSERT OR IGNORE INTO"
                + " character_quest_reward_event(character_id,quest_id,event,cycle,selected_item)"
                + " VALUES(?,?,?,?,?)")) {
      insertCharacterQuestRewardEvent.setLong(1, mutateId);
      insertCharacterQuestRewardEvent.setString(2, mutateKey);
      insertCharacterQuestRewardEvent.setString(3, currentText);
      insertCharacterQuestRewardEvent.setString(4, currentCycle);
      insertCharacterQuestRewardEvent.setString(5, inputMutateKey);
      currentNumber = insertCharacterQuestRewardEvent.executeUpdate();
    }

    return currentNumber;
  }

  private static QuestPreparation prepareCurrentQuestAction(
      Connection currentConnection,
      Statement currentStatement,
      long mutateId,
      QuestRulesDao.Rule currentRule,
      QuestRuntimeDao.Role currentRole,
      String currentState,
      String currentText,
      boolean enabled,
      boolean inputEnabled,
      String inputMutateKey)
      throws Exception {
    String obstacle = QuestSummonRequirement.unresolved(currentRule)
        ? QuestSummonRequirement.FIELD : QuestNpcScope.problem(currentConnection, mutateId, currentRule);
    if (!obstacle.isEmpty()) {
      currentStatement.execute("ROLLBACK");
      String refusal = inputEnabled ? "ACCEPT_CONDITION_UNSUPPORTED|" + obstacle : "NOT_COMPLETABLE";
      return new QuestPreparation(QuestRuntimeDao.Outcome.fail(refusal), inputMutateKey);
    }

    QuestRuntimeDao.Outcome preparationFailure;
    if (inputEnabled) {
      preparationFailure =
          prepareQuestAcceptance(
              currentConnection,
              currentStatement,
              mutateId,
              currentRule,
              currentRole,
              currentState);
    } else if (enabled) {
      preparationFailure =
          prepareBatchCompletion(
              currentConnection,
              currentStatement,
              mutateId,
              currentRule,
              currentRole,
              currentState);
      if (preparationFailure == null && (inputMutateKey == null || inputMutateKey.isBlank())) {
        inputMutateKey =
            selectReward(currentConnection, currentRule.reward(currentText), currentRole);
      }
    } else {
      preparationFailure =
          prepareNormalCompletion(
              currentConnection, currentStatement, mutateId, currentRule, currentState);
    }
    return new QuestPreparation(preparationFailure, inputMutateKey);
  }

  private record QuestPreparation(QuestRuntimeDao.Outcome failure, String selection) {}

  private static void verifyKnownQuestRewards(QuestRulesDao.Value currentValue, String mutateKey) {
    for (QuestRulesDao.Value value2 : currentValue.children()) {
      if (!Set.of(
                  "ItemsToGive",
                  "ItemsToRemove",
                  "SelectableItems",
                  "LicensesToGive",
                  "LicensesToRemove",
                  "BonusExp",
                  "Gold",
                  "ExpRate",
                  "Title",
                  "TierAttackPower",
                  "UnlockBasicEquipSlots",
                  "ChangeClass")
              .contains(value2.name())
          && meaningful(value2)) {
        throw new UnsupportedOperationException(
            "Unimplemented quest reward: " + value2.name() + " for " + mutateKey);
      }
    }
  }

  private static int resetAbandonedQuest(
      Connection currentConnection, long giveUpId, String giveUpKey) throws SQLException {
    try (PreparedStatement updateCharacterQuest =
        currentConnection.prepareStatement(
            "UPDATE character_quest SET"
                + (" state='AVAILABLE',state_num=NULL,on_notice=0,notice_order=NULL,updated"
                    + "_at=CURRENT_TIMESTAMP")
                + " WHERE character_id=? AND quest_id=? AND state IN"
                + " ('ACCEPTED','COMPLETABLE')")) {
      updateCharacterQuest.setLong(1, giveUpId);
      updateCharacterQuest.setString(2, giveUpKey);
      return updateCharacterQuest.executeUpdate();
    }
  }

  private static void readAcceptedStageQuests(
      Connection currentConnection, long stageEventId, ArrayList entries) throws SQLException {
    try (PreparedStatement findCharacterQuest =
        currentConnection.prepareStatement(
            "SELECT quest_id FROM character_quest WHERE character_id=? AND state='ACCEPTED'")) {
      findCharacterQuest.setLong(1, stageEventId);

      try (ResultSet currentRows = findCharacterQuest.executeQuery()) {
        while (currentRows.next()) {
          entries.add(currentRows.getString(1));
        }
      }
    }
  }

  private QuestRuntimeDao.Outcome commitQuestReward(
      Connection currentConnection,
      Statement currentStatement,
      long mutateId,
      String mutateKey,
      String inputMutateKey,
      boolean enabled,
      boolean inputEnabled,
      QuestRulesDao.Rule currentRule,
      QuestRuntimeDao.Role currentRole,
      String currentText,
      String currentCycle,
      QuestRulesDao.Value currentValue,
      Map lookup)
      throws Exception {
    var entries = new ArrayList<FeatureDb.InventoryChange>();
    ArrayList currentEntries = new ArrayList();

    int currentNumber =
        registerRewardEvent(
            currentConnection, mutateId, mutateKey, currentText, currentCycle, inputMutateKey);
    boolean journaled = !inputEnabled && !enabled && currentNumber > 0
        && db.solo().enabled() && UnifiedGameLedgerRepository.enabled();
    QuestGoldJournal.FixedItem fixed = null;
    if (journaled && inputMutateKey.isBlank()) {
      fixed = QuestGoldJournal.beforeFixed(currentConnection, mutateId, currentValue);
    }
    QuestGrant grant =
        currentNumber == 0
            ? new QuestGrant(null, null, currentRole.gold())
            : applyConfiguredQuestReward(
                currentConnection, mutateId, mutateKey, inputMutateKey, enabled, inputEnabled,
                currentRule, currentRole, currentText, currentCycle, currentValue, lookup,
                entries, currentEntries);

    if (!currentEntries.isEmpty() || grant.currentGold() < currentRole.gold()) {
      // 背包可能消耗规则隐式绑定的任务掉落，不把混合变动视作纯发放。
      fixed = null;
    }
    if (!inputEnabled) {
      archiveCompletedQuest(currentConnection, mutateId, mutateKey, inputMutateKey, enabled);
    } else {
      refresh(currentConnection, mutateId, currentRule);
    }

    if (journaled && (grant.currentGold() > currentRole.gold() || fixed != null)) {
      var receipt = new QuestGoldJournal.Receipt(
          mutateId, mutateKey, currentCycle, currentRole.gold(), grant.currentGold());
      QuestGoldJournal.record(currentConnection, receipt, fixed, entries);
    }

    currentStatement.execute("COMMIT");
    return new QuestRuntimeDao.Outcome(
        "OK",
        true,
        List.copyOf(entries),
        List.copyOf(currentEntries),
        grant.change(),
        currentRole.gold(),
        grant.currentGold(),
        grant.currentChange(),
        !inputEnabled && currentNumber > 0);
  }

  private QuestRuntimeDao.Outcome mutateInTransaction(
      Connection currentConnection,
      Statement currentStatement,
      long mutateId,
      String mutateKey,
      String inputMutateKey,
      boolean enabled,
      boolean inputEnabled)
      throws Exception {
    try {
      QuestRulesDao.Rule currentRule = QuestRulesDao.find(currentConnection, mutateKey);
      if (currentRule == null) {
        currentStatement.execute("ROLLBACK");
        return QuestRuntimeDao.Outcome.fail("UNKNOWN_QUEST");
      }

      String currentState = state(currentConnection, mutateId, mutateKey);
      QuestRuntimeDao.Role currentRole = role(currentConnection, mutateId);
      String currentText = inputEnabled ? "ACCEPT" : "COMPLETE";
      String currentCycle = cycle(currentConnection, mutateId, currentRule);
      QuestPreparation preparation =
          prepareCurrentQuestAction(
              currentConnection,
              currentStatement,
              mutateId,
              currentRule,
              currentRole,
              currentState,
              currentText,
              enabled,
              inputEnabled,
              inputMutateKey);
      QuestRuntimeDao.Outcome preparationFailure = preparation.failure();
      inputMutateKey = preparation.selection();
      if (preparationFailure != null) {
        return preparationFailure;
      }

      return commitSelectedQuestReward(
          currentConnection,
          currentStatement,
          mutateId,
          mutateKey,
          inputMutateKey,
          enabled,
          inputEnabled,
          currentRule,
          currentRole,
          currentText,
          currentCycle);
    } catch (RewardInventory.Full full) {
      currentStatement.execute("ROLLBACK");
      return QuestRuntimeDao.Outcome.fail("INVENTORY_FULL");
    } catch (Exception currentFailure) {
      currentStatement.execute("ROLLBACK");
      throw currentFailure;
    }
  }

  private QuestRuntimeDao.Outcome commitSelectedQuestReward(
      Connection currentConnection,
      Statement currentStatement,
      long mutateId,
      String mutateKey,
      String inputMutateKey,
      boolean enabled,
      boolean inputEnabled,
      QuestRulesDao.Rule currentRule,
      QuestRuntimeDao.Role currentRole,
      String currentText,
      String currentCycle)
      throws Exception {
    QuestRulesDao.Value currentValue = currentRule.reward(currentText);
    Map lookup = currentValue.child("SelectableItems").pairs();
    inputMutateKey = inputMutateKey == null ? "" : inputMutateKey;
    if (!lookup.isEmpty() && !lookup.containsKey(inputMutateKey)) {
      currentStatement.execute("ROLLBACK");
      return QuestRuntimeDao.Outcome.fail("INVALID_SELECTION");
    }

    if (lookup.isEmpty() && !inputMutateKey.isBlank()) {
      currentStatement.execute("ROLLBACK");
      return QuestRuntimeDao.Outcome.fail("INVALID_SELECTION");
    }

    return commitQuestReward(
        currentConnection,
        currentStatement,
        mutateId,
        mutateKey,
        inputMutateKey,
        enabled,
        inputEnabled,
        currentRule,
        currentRole,
        currentText,
        currentCycle,
        currentValue,
        lookup);
  }
}
