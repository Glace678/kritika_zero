package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.util.BitSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.Map.Entry;
import org.jfzr.data.Database;
import org.jfzr.feature.DailyGrants;
import org.jfzr.feature.FeatureDb;
import org.jfzr.protocol.SdbSectorReader;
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
    this.availability = prewarm && Boolean.parseBoolean(System.getProperty("jfzr.phase4.questIndex", "true"))
        ? AvailabilityIndex.load(db) : null;
  }

  public boolean hasStageIndex() {
    return this.availability != null;
  }

  private static QuestRuntimeDao.Role role(Connection var0, long var1) throws Exception {
    QuestRuntimeDao.Role var5;
    try (PreparedStatement var3 = var0.prepareStatement(
        "SELECT ch.level,ci.Id,ci.EquipCategories,ch.gold FROM game_character ch JOIN ClassInfo ci ON CAST(ci.ClassType AS INTEGER)=ch.class_id WHERE ch.id=? LIMIT 1"
      )) {
      var3.setLong(1, var1);

      try (ResultSet var4 = var3.executeQuery()) {
        if (!var4.next()) {
          throw new IllegalArgumentException("Unknown quest character");
        }

        var5 = new QuestRuntimeDao.Role(var4.getInt(1), var4.getString(2), var4.getString(3), var4.getLong(4));
      }
    }

    return var5;
  }

  private static boolean hasHistory(Connection var0, long var1, String var3) throws Exception {
    return number(var0, "SELECT COUNT(*) FROM character_quest_history WHERE character_id=? AND quest_id=?", var1, var3) > 0L;
  }

  private static String cycle(Connection var0, long var1, QuestRulesDao.Rule var3) throws Exception {
    String var4 = var3.category();

    return switch (var4) {
      case "DAILY", "LIMIT_DAILY" -> DailyGrants.businessDay().toString();
      case "WEEKLY" -> DailyGrants.businessDay().with(DayOfWeek.MONDAY).toString();
      case "REPEAT" -> Long.toString(
      number(var0, "SELECT COUNT(*) FROM character_quest_reward_event WHERE character_id=? AND quest_id=? AND event='COMPLETE'", var1, var3.id())
    );
      default -> "once";
    };
  }

  /** Missing optional bounds mean unrestricted; malformed bounds never grant a quest. */
  private static double[] questLevelBounds(String text) {
    if (text == null || text.isBlank()) return null;
    double[] bounds = SdbSectorReader.parseVec(text);
    if (bounds == null || bounds.length != 2 || bounds[0] > bounds[1]) return new double[0];
    return bounds;
  }

  private static boolean eligible(Connection var0, long var1, QuestRulesDao.Rule var3, boolean var4) throws Exception {
    return eligibilityFailure(var0, var1, var3, var4).isEmpty();
  }

  private static String eligibilityFailure(Connection var0, long var1, QuestRulesDao.Rule var3, boolean var4) throws Exception {
    if (var3 == null) {
      return "UNKNOWN_QUEST";
    } else {
      QuestRuntimeDao.Role var5 = role(var0, var1);
      QuestRulesDao.Value var6 = var3.accept();
      List var7 = var6.child("Classes").strings();
      if (!var7.isEmpty() && !var7.contains(var5.classCode())) {
        return "CLASS_REQUIRED|" + var5.classCode();
      } else {
        double[] var8 = questLevelBounds(var6.value("Level"));
        if (var8 != null && var8.length == 0) return "UNSUPPORTED_LEVEL_RANGE";
        if (var8 == null || !((double)var5.level() < var8[0]) && (var4 || !((double)var5.level() > var8[1]))) {
          if ("once".equals(cycle(var0, var1, var3)) && hasHistory(var0, var1, var3.id())) {
            return "QUEST_ALREADY_COMPLETED";
          } else if (number(
              var0,
              "SELECT COUNT(*) FROM character_quest_reward_event WHERE character_id=? AND quest_id=? AND event='COMPLETE' AND cycle=?",
              var1,
              var3.id(),
              cycle(var0, var1, var3)
            )
            > 0L) {
            return "QUEST_CYCLE_COMPLETED";
          } else {
            for (String var10 : var6.child("PrecedingQuests").strings()) {
              if (!hasHistory(var0, var1, var10)) {
                return "PRECEDING_QUEST_REQUIRED|" + var10;
              }
            }

            List var13 = var6.child("PrecedingQuestsTypeOr").strings();
            if (!var13.isEmpty()) {
              boolean var14 = false;

              for (String var12 : (java.lang.Iterable<String>)(java.lang.Iterable<?>)(var13)) {
                var14 |= hasHistory(var0, var1, var12);
              }

              if (!var14) {
                return "PRECEDING_QUEST_OR_REQUIRED|" + String.join(",", var13);
              }
            }

            for (String var20 : var6.child("InacceptableWhenCompleted").strings()) {
              if (hasHistory(var0, var1, var20)) {
                return "EXCLUSIVE_QUEST_COMPLETED|" + var20;
              }
            }

            for (String var21 : var6.child("InacceptableQuests").strings()) {
              if (hasHistory(var0, var1, var21)
                || number(var0, "SELECT COUNT(*) FROM character_quest WHERE character_id=? AND quest_id=? AND state IN ('ACCEPTED','COMPLETABLE')", var1, var21)
                  > 0L) {
                return "EXCLUSIVE_QUEST_ACTIVE|" + var21;
              }
            }

            for (Entry var22 : var6.child("Items").pairs().entrySet()) {
              if (RewardInventory.count(var0, var1, (String)var22.getKey()) < Long.parseLong((String)var22.getValue())) {
                return "ACCEPT_ITEM_REQUIRED|" + (String)var22.getKey() + "|" + (String)var22.getValue();
              }
            }

            for (Entry var23 : var6.child("Licenses").pairs().entrySet()) {
              if (number(
                  var0,
                  "SELECT COUNT(*) FROM character_stage_license WHERE character_id=? AND stage_id=? AND difficulty=?",
                  var1,
                  var23.getKey(),
                  var23.getValue()
                )
                == 0L) {
                return "ACCEPT_LICENSE_REQUIRED|" + (String)var23.getKey() + "|" + (String)var23.getValue();
              }
            }

            for (QuestRulesDao.Value var24 : var6.children()) {
              if (!Set.of(
                    "Classes", "Level", "Items", "Licenses", "PrecedingQuests", "PrecedingQuestsTypeOr", "InacceptableQuests", "InacceptableWhenCompleted"
                  )
                  .contains(var24.name())
                && meaningful(var24)) {
                return "ACCEPT_CONDITION_UNSUPPORTED|" + var24.name();
              }
            }

            return "";
          }
        } else {
          return "ACCEPT_LEVEL_REQUIRED|" + var5.level() + "|" + var6.value("Level");
        }
      }
    }
  }

  public int registerAvailable(long var1, List<String> var3) {
    try {
      int var21;
      try (
        Connection var4 = this.db.open();
        Statement var5 = var4.createStatement();
      ) {
        var5.execute("PRAGMA busy_timeout=5000");
        var5.execute("BEGIN IMMEDIATE");
        int var6 = 0;

        try {
          for (String var8 : (java.lang.Iterable<String>)(java.lang.Iterable<?>)(new LinkedHashSet(var3))) {
            QuestRulesDao.Rule var9 = QuestRulesDao.find(var4, var8);
            if (eligible(var4, var1, var9, false)) {
              try (PreparedStatement var10 = var4.prepareStatement(
                  "INSERT OR IGNORE INTO character_quest(character_id,quest_id,state,source,on_notice,quest_type) VALUES(?,?,'AVAILABLE','quest-runtime',0,(SELECT zh FROM quest_category_zh WHERE category=?))"
                )) {
                var10.setLong(1, var1);
                var10.setString(2, var8);
                var10.setString(3, var9.category());
                var6 += var10.executeUpdate();
              }
            }
          }

          var5.execute("COMMIT");
          var21 = var6;
        } catch (Exception var17) {
          var5.execute("ROLLBACK");
          throw var17;
        }
      }

      return var21;
    } catch (Exception var20) {
      throw new IllegalStateException("Refresh quest eligibility failed", var20);
    }
  }

  /**
   * Register stage-available quests in original ID/request order. The catalog is fixed for
   * the lifetime of this runtime (import/migrations complete before listeners are started).
   * Role, history, active state, current reward cycle and inventory are still live in one
   * write transaction; an index hit is never authority to grant a quest or its rewards.
   */
  public int registerStageAvailable(long owner, List<String> ids, boolean everywhere) {
    if (this.availability == null) {
      if (everywhere) throw new IllegalStateException("Whole-stage registration requires an index");
      return this.registerAvailable(owner, ids);
    }
    if (!everywhere && ids.isEmpty()) return 0;
    try (var c = this.db.open()) {
      Role role = role(c, owner);
      BitSet eligible = this.availability.forRole(role);
      var state = new AvailabilityState(c, owner);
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
      if (pending.isEmpty()) return 0;
      try (var tx = new org.jfzr.feature.WriteTxn(c)) {
        // Re-check live state inside IMMEDIATE transaction so concurrent mutations remain linearizable.
        var liveState = new AvailabilityState(c, owner);
        var confirmed = new ArrayList<AcceptRule>(pending.size());
        for (AcceptRule rule : pending) {
          collectCandidate(confirmed, liveState, rule);
        }
        int inserted = confirmed.isEmpty() ? 0 : insertAvailable(c, owner, confirmed);
        tx.commit();
        return inserted;
      }
    } catch (Exception failure) {
      throw new IllegalStateException("Refresh indexed quest eligibility failed", failure);
    }
  }

  private static void collectCandidate(List<AcceptRule> pending, AvailabilityState state, AcceptRule rule)
      throws Exception {
    if (!state.existing.contains(rule.id()) && state.eligible(rule)) pending.add(rule);
  }

  private static int insertAvailable(Connection connection, long owner, List<AcceptRule> pending) throws Exception {
    final int batchSize = 200; // At most 401 bound parameters, including the owner.
    int inserted = 0;
    for (int offset = 0; offset < pending.size(); offset += batchSize) {
      int count = Math.min(batchSize, pending.size() - offset);
      var values = new StringBuilder();
      for (int i = 0; i < count; i++) {
        if (i > 0) values.append(',');
        values.append("(?,?,").append(i).append(')');
      }
      try (var insert = connection.prepareStatement("""
          INSERT OR IGNORE INTO character_quest(character_id,quest_id,state,source,on_notice,quest_type)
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
        if (rule.classes().isEmpty()) this.unrestricted.set(i);
        else for (String classCode : rule.classes()) byClass.computeIfAbsent(classCode, ignored -> new BitSet()).set(i);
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
          if (!(level + BUCKET_WIDTH - 1 < rule.min() || level > rule.max())) matches.set(i);
        }
        buckets.add(matches);
      }
      return List.copyOf(buckets);
    }

    private BitSet forRole(Role role) {
      var result = (BitSet)this.unrestricted.clone();
      BitSet specific = role.classCode() == null ? null : this.byClass.get(role.classCode());
      if (specific != null) result.or(specific);
      int level = role.level();
      if (level >= 0 && level < INDEXED_LEVELS) result.and(this.byLevelBucket.get(level / BUCKET_WIDTH));
      for (int i = result.nextSetBit(0); i >= 0; i = result.nextSetBit(i + 1)) {
        if (!this.rules.get(i).acceptsLevel(level)) result.clear(i);
      }
      return result;
    }

    private static AvailabilityIndex load(Database db) {
      long start = System.nanoTime();
      var rules = new ArrayList<AcceptRule>();
      var listed = new BitSet();
      try (var c = db.open(); var statement = c.createStatement()) {
        var listedIds = new HashSet<String>(4096);
        try (var qRows = statement.executeQuery("SELECT DISTINCT Id FROM Quest")) {
          while (qRows.next()) listedIds.add(qRows.getString(1));
        }
        try (var rows = statement.executeQuery("SELECT quest_id,category,level,definition_xml FROM quest_rule_definition ORDER BY quest_id")) {
          while (rows.next()) {
            String qid = rows.getString(1);
            var rule = new QuestRulesDao.Rule(qid, rows.getString(2),
                rows.getInt(3), QuestRulesDao.parse(rows.getString(4)));
            if (listedIds.contains(qid)) listed.set(rules.size());
            rules.add(AcceptRule.from(rule));
          }
        }
        var result = new AvailabilityIndex(rules, listed);
        log.info("[phase4] quest index ready rules={} listed={} ns={}",
            rules.size(), listed.cardinality(), System.nanoTime() - start);
        return result;
      } catch (Exception incomplete) {
        log.warn("[phase4] quest index unavailable; using existing registration: {}", incomplete.toString());
        return null;
      }
    }
  }

  private static final Set<String> KNOWN_ACCEPT_FIELDS = Set.of("Classes", "Level", "Items", "Licenses",
      "PrecedingQuests", "PrecedingQuestsTypeOr", "InacceptableQuests", "InacceptableWhenCompleted");

  private record AcceptRule(String id, String category, Set<String> classes, double min, double max,
      List<String> all, List<String> any, List<String> exclusiveActive, List<String> exclusiveCompleted,
      Map<String, String> items, Map<String, String> licenses, boolean supported) {
    static AcceptRule from(QuestRulesDao.Rule rule) {
      var accept = rule.accept();
      var bounds = questLevelBounds(accept.value("Level"));
      boolean validLevel = bounds == null || bounds.length == 2;
      return new AcceptRule(rule.id(), rule.category(), Set.copyOf(accept.child("Classes").strings()),
          bounds == null || !validLevel ? Double.NEGATIVE_INFINITY : bounds[0],
          bounds == null || !validLevel ? Double.POSITIVE_INFINITY : bounds[1],
          accept.child("PrecedingQuests").strings(), accept.child("PrecedingQuestsTypeOr").strings(),
          accept.child("InacceptableQuests").strings(), accept.child("InacceptableWhenCompleted").strings(),
          java.util.Collections.unmodifiableMap(accept.child("Items").pairs()),
          java.util.Collections.unmodifiableMap(accept.child("Licenses").pairs()),
          validLevel && accept.children().stream().noneMatch(field -> !KNOWN_ACCEPT_FIELDS.contains(field.name()) && meaningful(field)));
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

    private AvailabilityState(Connection c, long owner) throws Exception {
      this.connection = c;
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
        try { statement.close(); } catch (Exception close) { failure.addSuppressed(close); }
        throw failure;
      }
    }

    private void loadQuests() throws Exception {
      try (var q = this.forOwner("SELECT quest_id FROM character_quest_history WHERE character_id=?");
           var rows = q.executeQuery()) {
        while (rows.next()) this.history.add(rows.getString(1));
      }
      try (var q = this.forOwner("SELECT quest_id,state FROM character_quest WHERE character_id=?");
           var rows = q.executeQuery()) {
        while (rows.next()) {
          String id = rows.getString(1);
          String state = rows.getString(2);
          this.existing.add(id);
          if ("ACCEPTED".equals(state) || "COMPLETABLE".equals(state)) this.active.add(id);
        }
      }
    }

    private void loadRewards() throws Exception {
      try (var q = this.forOwner("""
          SELECT quest_id,cycle FROM character_quest_reward_event WHERE character_id=? AND event='COMPLETE'
          """); var rows = q.executeQuery()) {
        while (rows.next()) {
          String id = rows.getString(1);
          this.cycles.computeIfAbsent(id, ignored -> new HashSet<>()).add(rows.getString(2));
          this.cycleCount.merge(id, 1L, Long::sum);
        }
      }
    }

    private void loadLicenses() throws Exception {
      try (var q = this.forOwner("SELECT stage_id,difficulty FROM character_stage_license WHERE character_id=?");
           var rows = q.executeQuery()) {
        while (rows.next()) this.licenses.add(new LicenseKey(rows.getString(1), rows.getString(2)));
      }
    }

    private boolean eligible(AcceptRule rule) throws Exception {
      if (!rule.supported()) return false;
      String cycle = switch (rule.category()) {
        case "DAILY", "LIMIT_DAILY" -> this.day.toString();
        case "WEEKLY" -> this.day.with(DayOfWeek.MONDAY).toString();
        case "REPEAT" -> Long.toString(this.cycleCount.getOrDefault(rule.id(), 0L));
        default -> "once";
      };
      if ("once".equals(cycle) && this.history.contains(rule.id())) return false;
      if (this.cycles.getOrDefault(rule.id(), Set.of()).contains(cycle)) return false;
      if (!this.history.containsAll(rule.all())) return false;
      if (!rule.any().isEmpty() && rule.any().stream().noneMatch(this.history::contains)) return false;
      if (rule.exclusiveCompleted().stream().anyMatch(this.history::contains)) return false;
      if (rule.exclusiveActive().stream().anyMatch(id -> this.history.contains(id) || this.active.contains(id))) return false;
      for (var req : rule.items().entrySet()) {
        Long have = this.itemCounts.get(req.getKey());
        if (have == null) {
          have = RewardInventory.count(this.connection, this.owner, req.getKey());
          this.itemCounts.put(req.getKey(), have);
        }
        if (have < Long.parseLong(req.getValue())) return false;
      }
      for (var req : rule.licenses().entrySet()) {
        if (!this.licenses.contains(new LicenseKey(req.getKey(), req.getValue()))) return false;
      }
      return true;
    }
  }

  private record LicenseKey(String stage, String difficulty) {}

  public QuestRuntimeDao.Outcome accept(long var1, String var3) {
    return this.mutate(var1, var3, "", false, true);
  }

  public QuestRuntimeDao.Outcome complete(long var1, String var3, String var4, boolean var5) {
    return this.mutate(var1, var3, var4, var5, false);
  }

  private QuestRuntimeDao.Outcome mutate(long var1, String var3, String var4, boolean var5, boolean var6) {
    try {
      QuestRuntimeDao.Outcome var71;
      try (
        Connection var7 = this.db.open();
        Statement var8 = var7.createStatement();
      ) {
        var8.execute("PRAGMA busy_timeout=5000");
        var8.execute("BEGIN IMMEDIATE");

        try {
          QuestRulesDao.Rule var9 = QuestRulesDao.find(var7, var3);
          if (var9 == null) {
            var8.execute("ROLLBACK");
            return QuestRuntimeDao.Outcome.fail("UNKNOWN_QUEST");
          }

          String var51 = state(var7, var1, var3);
          QuestRuntimeDao.Role var11 = role(var7, var1);
          String var12 = var6 ? "ACCEPT" : "COMPLETE";
          String var13 = cycle(var7, var1, var9);
          if (var6) {
            if (Set.of("ACCEPTED", "COMPLETABLE").contains(var51)) {
              var8.execute("ROLLBACK");
              return new QuestRuntimeDao.Outcome("OK", false, List.of(), List.of(), null, var11.gold(), var11.gold(), null);
            }

            String var14 = eligibilityFailure(var7, var1, var9, false);
            if (!var14.isEmpty()) {
              var8.execute("ROLLBACK");
              return QuestRuntimeDao.Outcome.fail(var14);
            }

            if (!Set.of("", "AVAILABLE", "GIVEN_UP").contains(var51)) {
              var8.execute("ROLLBACK");
              return QuestRuntimeDao.Outcome.fail("QUEST_STATE_INVALID|" + var51);
            }

            if (number(var7, "SELECT COUNT(*) FROM character_quest WHERE character_id=? AND state IN ('ACCEPTED','COMPLETABLE')", var1)
              >= (long)setting(var7, "quest.max_accepted")) {
              var8.execute("ROLLBACK");
              return QuestRuntimeDao.Outcome.fail("QUEST_LIMIT");
            }

            setAccepted(var7, var1, var9);
            initialize(var7, var1, var9);
          } else if (var5) {
            if (!var9.category().equals("MAIN") || var9.level() > var11.level() - setting(var7, "quest.batch_main_level_gap")) {
              var8.execute("ROLLBACK");
              return QuestRuntimeDao.Outcome.fail("LEVEL_REQUIRED");
            }

            if (!eligible(var7, var1, var9, true)) {
              var8.execute("ROLLBACK");
              return QuestRuntimeDao.Outcome.fail("INELIGIBLE");
            }

            if (!Set.of("ACCEPTED", "COMPLETABLE").contains(var51)) {
              setAccepted(var7, var1, var9);
              initialize(var7, var1, var9);
            }

            if (var4 == null || var4.isBlank()) {
              var4 = selectReward(var7, var9.reward(var12), var11);
            }
          } else {
            if (!Set.of("ACCEPTED", "COMPLETABLE").contains(var51)) {
              var8.execute("ROLLBACK");
              return QuestRuntimeDao.Outcome.fail("NOT_ACTIVE");
            }

            initialize(var7, var1, var9);
            if (!ready(var7, var1, var9)) {
              var8.execute("ROLLBACK");
              return QuestRuntimeDao.Outcome.fail("NOT_COMPLETABLE");
            }
          }

          QuestRulesDao.Value var56 = var9.reward(var12);
          Map var61 = var56.child("SelectableItems").pairs();
          var4 = var4 == null ? "" : var4;
          if (!var61.isEmpty() && !var61.containsKey(var4)) {
            var8.execute("ROLLBACK");
            return QuestRuntimeDao.Outcome.fail("INVALID_SELECTION");
          }

          if (var61.isEmpty() && !var4.isBlank()) {
            var8.execute("ROLLBACK");
            return QuestRuntimeDao.Outcome.fail("INVALID_SELECTION");
          }

          ArrayList var16 = new ArrayList();
          ArrayList var17 = new ArrayList();

          int var18;
          try (PreparedStatement var19 = var7.prepareStatement(
              "INSERT OR IGNORE INTO character_quest_reward_event(character_id,quest_id,event,cycle,selected_item) VALUES(?,?,?,?,?)"
            )) {
            var19.setLong(1, var1);
            var19.setString(2, var3);
            var19.setString(3, var12);
            var19.setString(4, var13);
            var19.setString(5, var4);
            var18 = var19.executeUpdate();
          }

          CharacterProgressionDao.Change var64 = null;
          CharacterPromotionDao.Change var20 = null;
          long var21 = var11.gold();
          if (var18 != 0) {
            // Some CN definitions repeat the same collectible in both lists; consume once,
            // not twice. Ordinary equipment held as a prerequisite is not a collectible.
            var removals=new java.util.LinkedHashMap<>(var56.child("ItemsToRemove").pairs());
            if(!var6){
              var needs=var9.complete().child("Items").pairs();
              for(var drop:var9.root().child("QuestItemDropInfos").children()){
                String id=drop.value("ItemId");
                if(needs.containsKey(id))removals.merge(id,needs.get(id),
                  (x,y)->Integer.toString(Math.max(Integer.parseInt(x),Integer.parseInt(y))));
              }
            }
            for (Entry var24 : removals.entrySet()) {
              int var25 = Integer.parseInt((String)var24.getValue());
              if (var5 && var9.complete().child("Items").pairs().containsKey(var24.getKey())) {
                var25 = (int)Math.min((long)var25, RewardInventory.count(var7, var1, (String)var24.getKey()));
              }

              if (var25 > 0) {
                var17.addAll(RewardInventory.remove(var7, var1, (String)var24.getKey(), var25));
              }
            }

            for (Entry var72 : var56.child("ItemsToGive").pairs().entrySet()) {
              var16.addAll(RewardInventory.give(var7, var1, (String)var72.getKey(), Integer.parseInt((String)var72.getValue())));
            }

            if (!var4.isBlank()) {
              var16.addAll(RewardInventory.give(var7, var1, var4, Integer.parseInt((String)var61.get(var4))));
            }

            if (!var6) {
              long var66 = var56.number("BonusExp", 0L);
              long var67;
              long var75 = 0L;

              try (PreparedStatement var27 = var7.prepareStatement("SELECT exp,gold FROM quest_reward_by_level WHERE level=?")) {
                var27.setInt(1, var9.level());

                try (ResultSet var28 = var27.executeQuery()) {
                  if (!var28.next()) {
                    throw new IllegalStateException("Missing quest reward level " + var9.level());
                  }

                  var67 = Math.addExact(var66, var28.getLong(1));
                  var75 = var28.getLong(2);
                }
              }

              String var78 = var56.value("ExpRate");
              if (!var78.isBlank() && Double.parseDouble(var78) > 0.0) {
                var67 = (long)((double)CharacterProgressionDao.required(var7, var11.level()) * Double.parseDouble(var78));
              }

              var64 = CharacterProgressionDao.grant(var7, var1, "quest:" + var3 + ":" + var13, var67, "quest");
              var21 = Math.addExact(var21, Math.addExact(var75, var56.number("Gold", 0L)));
              if (var21 > 2147483647L) {
                throw new IllegalStateException("Quest gold exceeds native range");
              }

              try (PreparedStatement var79 = var7.prepareStatement("UPDATE game_character SET gold=? WHERE id=?")) {
                var79.setLong(1, var21);
                var79.setLong(2, var1);
                var79.executeUpdate();
              }
            }

            grantLicenses(var7, var1, var9, var12);
            QuestAuxiliaryDao.grant(var7, var1, var3, var56);
            if (!var6) {
              var20 = CharacterPromotionDao.grant(var7, var1, var9);
            }

            for (QuestRulesDao.Value var73 : var56.children()) {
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
                    "ChangeClass"
                  )
                  .contains(var73.name())
                && meaningful(var73)) {
                throw new UnsupportedOperationException("Unimplemented quest reward: " + var73.name() + " for " + var3);
              }
            }
          }

          if (!var6) {
            try (PreparedStatement var69 = var7.prepareStatement(
                "INSERT INTO character_quest_history(character_id,quest_id,state,reward,accepted_at,completed_at,submitted_at,source,quest_type) SELECT character_id,quest_id,'COMPLETED',?,accepted_at,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,?,quest_type FROM character_quest WHERE character_id=? AND quest_id=? ON CONFLICT(character_id,quest_id) DO UPDATE SET reward=excluded.reward,completed_at=excluded.completed_at,submitted_at=excluded.submitted_at,source=excluded.source"
              )) {
              var69.setString(1, var4);
              var69.setString(2, var5 ? "quest-batch-0xC752" : "quest-submit-0x0138");
              var69.setLong(3, var1);
              var69.setString(4, var3);
              if (var69.executeUpdate() != 1) {
                throw new IllegalStateException("No active quest to archive");
              }
            }

            for (String var74 : List.of("character_quest_objective", "character_quest_counter", "character_quest")) {
              try (PreparedStatement var77 = var7.prepareStatement("DELETE FROM " + var74 + " WHERE character_id=? AND quest_id=?")) {
                var77.setLong(1, var1);
                var77.setString(2, var3);
                var77.executeUpdate();
              }
            }
          } else {
            refresh(var7, var1, var9);
          }

          var8.execute("COMMIT");
          var71 = new QuestRuntimeDao.Outcome("OK", true, List.copyOf(var16), List.copyOf(var17), var64, var11.gold(), var21, var20);
        } catch (RewardInventory.Full var45) {
          var8.execute("ROLLBACK");
          return QuestRuntimeDao.Outcome.fail("INVENTORY_FULL");
        } catch (Exception var46) {
          var8.execute("ROLLBACK");
          throw var46;
        }
      }

      return var71;
    } catch (Exception var49) {
      throw new IllegalStateException("Quest transaction failed: " + var3, var49);
    }
  }

  private static String selectReward(Connection var0, QuestRulesDao.Value var1, QuestRuntimeDao.Role var2) throws Exception {
    for (String var4 : var1.child("SelectableItems").pairs().keySet()) {
      String var7;
      try (PreparedStatement var5 = var0.prepareStatement("SELECT EquipInfo_EquipCategory FROM ItemInfo WHERE Id=? ORDER BY row_id LIMIT 1")) {
        var5.setString(1, var4);

        try (ResultSet var6 = var5.executeQuery()) {
          if (!var6.next()
            || var6.getString(1) != null && !var6.getString(1).isBlank() && !Arrays.asList(var2.categories().split("\\|")).contains(var6.getString(1))) {
            continue;
          }

          var7 = var4;
        }
      }

      return var7;
    }

    return "";
  }

  private static void setAccepted(Connection var0, long var1, QuestRulesDao.Rule var3) throws Exception {
    try (PreparedStatement var4 = var0.prepareStatement(
        "INSERT INTO character_quest(character_id,quest_id,state,state_num,accepted_at,source,on_notice,quest_type) VALUES(?,?,'ACCEPTED',3,CURRENT_TIMESTAMP,'quest-runtime',0,(SELECT zh FROM quest_category_zh WHERE category=?)) ON CONFLICT(character_id,quest_id) DO UPDATE SET state='ACCEPTED',state_num=3,accepted_at=CURRENT_TIMESTAMP,completed_at=NULL,source='quest-runtime'"
      )) {
      var4.setLong(1, var1);
      var4.setString(2, var3.id());
      var4.setString(3, var3.category());
      var4.executeUpdate();
    }

    if (!var3.category().equals("MAIN")
      && number(var0, "SELECT COUNT(*) FROM character_quest WHERE character_id=? AND on_notice<>0 AND state IN ('ACCEPTED','COMPLETABLE')", var1) < 8L) {
      try (PreparedStatement var11 = var0.prepareStatement(
          "UPDATE character_quest SET on_notice=1,notice_order=(SELECT COALESCE(MAX(notice_order),-1)+1 FROM character_quest WHERE character_id=?) WHERE character_id=? AND quest_id=?"
        )) {
        var11.setLong(1, var1);
        var11.setLong(2, var1);
        var11.setString(3, var3.id());
        var11.executeUpdate();
      }
    }
  }

  private static void grantLicenses(Connection var0, long var1, QuestRulesDao.Rule var3, String var4) throws Exception {
    for (Entry var6 : var3.reward(var4).child("LicensesToGive").pairs().entrySet()) {
      try (PreparedStatement var7 = var0.prepareStatement(
          "INSERT OR IGNORE INTO character_stage_license(character_id,stage_id,difficulty,oid,license_type,source) VALUES(?,?,?,(SELECT COALESCE(MAX(oid),0)+1 FROM character_stage_license),0,?)"
        )) {
        var7.setLong(1, var1);
        var7.setString(2, (String)var6.getKey());
        var7.setString(3, (String)var6.getValue());
        var7.setString(4, "quest:" + var3.id());
        var7.executeUpdate();
      }
    }

    for (String var15 : var3.reward(var4).child("LicensesToRemove").strings()) {
      try (PreparedStatement var16 = var0.prepareStatement("DELETE FROM character_stage_license WHERE character_id=? AND stage_id=?")) {
        var16.setLong(1, var1);
        var16.setString(2, var15);
        var16.executeUpdate();
      }
    }
  }

  public List<String> refresh(long var1) {
    try {
      ArrayList var22;
      try (
        Connection var3 = this.db.open();
        Statement var4 = var3.createStatement();
      ) {
        var4.execute("BEGIN IMMEDIATE");
        ArrayList var5 = new ArrayList();

        try {
          ArrayList var6 = new ArrayList();

          try (PreparedStatement var7 = var3.prepareStatement(
              "SELECT quest_id FROM character_quest WHERE character_id=? AND state IN ('ACCEPTED','COMPLETABLE')"
            )) {
            var7.setLong(1, var1);

            try (ResultSet var8 = var7.executeQuery()) {
              while (var8.next()) {
                var6.add(var8.getString(1));
              }
            }
          }

          for (String var23 : (java.lang.Iterable<String>)(java.lang.Iterable<?>)(var6)) {
            QuestRulesDao.Rule var9 = QuestRulesDao.find(var3, var23);
            if (var9 != null) {
              initialize(var3, var1, var9);
              if (refresh(var3, var1, var9)) {
                var5.add(var23);
              }
            }
          }

          var4.execute("COMMIT");
          var22 = var5;
        } catch (Exception var17) {
          var4.execute("ROLLBACK");
          throw var17;
        }
      }

      return var22;
    } catch (Exception var20) {
      throw new IllegalStateException("Refresh quest conditions failed", var20);
    }
  }

  private static void initialize(Connection var0, long var1, QuestRulesDao.Rule var3) throws Exception {
    try (PreparedStatement var4 = var0.prepareStatement("INSERT OR IGNORE INTO character_quest_objective VALUES(?,?,?,?,?,?,?)")) {
      for (QuestRulesDao.Value var6 : var3.complete().child("NpcConditions").children()) {
        String var7 = var6.value("Type");
        if (!var7.isBlank() && !var7.equals("NONE")) {
          var4.setLong(1, var1);
          var4.setString(2, var3.id());
          var4.setString(3, var7.toUpperCase(Locale.ROOT));
          var4.setString(4, var6.value("Key"));
          int var8 = (int)var6.number("Value", 0L);
          var4.setInt(5, var8);
          var4.setInt(6, var8);
          var4.setString(7, String.join("|", var6.child("ApprovedStages").strings()));
          var4.addBatch();
        }
      }

      var4.executeBatch();
    }

    for (QuestRulesDao.Value var12 : var3.complete().child("StageConditions").children()) {
      QuestRulesDao.Value var13 = var12.child("value");
      String var14 = var12.value("key");
      if(!var13.child("Multikills").children().isEmpty()||!var13.child("GotHitBySpecificNpcs").children().isEmpty()){
        counter(var0,var1,var3.id(),"PERFORMANCE",var14,1);
      }
      if (var13.number("EnterCount", 0L) > 0L) {
        counter(var0, var1, var3.id(), "ENTER", var14, (int)var13.number("EnterCount", 0L));
      }

      if (var13.number("ClearCount", 0L) > 0L || truth(var13.value("ClearAllSector"))) {
        counter(var0, var1, var3.id(), "CLEAR", var14, (int)var13.number("ClearCount", 1L));
      }
    }

    if (var3.complete().number("StageEnterCount", 0L) > 0L) {
      counter(var0, var1, var3.id(), "ENTER", "*", (int)var3.complete().number("StageEnterCount", 0L));
    }
  }

  private static void counter(Connection var0, long var1, String var3, String var4, String var5, int var6) throws Exception {
    try (PreparedStatement var7 = var0.prepareStatement("INSERT OR IGNORE INTO character_quest_counter VALUES(?,?,?,?,?,?)")) {
      var7.setLong(1, var1);
      var7.setString(2, var3);
      var7.setString(3, var4);
      var7.setString(4, var5);
      var7.setInt(5, var6);
      var7.setInt(6, var6);
      var7.executeUpdate();
    }
  }

  /** The starter quest is granted after the native level requirement. Its first objective can be
   * an enemy already defeated in the SAME tutorial. Import only recorded, server-granted, eligible
   * kills in that exact run; never grant a free kill from a client clear or from somebody else's run. */
  public void reconcileStarterTutorial(long character,String quest,String run,String stage,int wireDifficulty) {
    if(run==null||stage==null||run.isBlank()||stage.isBlank())return;
    try(var c=this.db.open();var tx=c.createStatement()){
      tx.execute("BEGIN IMMEDIATE");
      try {
        var rule=QuestRulesDao.find(c,quest);
        if(rule==null||!difficulty(c,rule,wireDifficulty)){tx.execute("COMMIT");return;}
        try(var q=c.prepareStatement("UPDATE character_quest_objective AS o SET remaining_count=MIN(remaining_count,MAX(0,required_count-(SELECT COUNT(*) FROM monster_exp_death d WHERE d.character_id=o.character_id AND d.run_id=? AND d.stage_id=? AND d.npc_id=o.condition_key AND d.reason='GRANTED' AND d.amount>0))) WHERE character_id=? AND quest_id=? AND condition_type='ID' AND instr('|'||approved_stages||'|','|'||?||'|')>0 AND EXISTS(SELECT 1 FROM game_character ch JOIN ClassInfo ci ON CAST(ci.ClassType AS INTEGER)=ch.class_id JOIN character_quest cq ON cq.character_id=ch.id AND cq.quest_id=ci.DefaultQuest WHERE ch.id=o.character_id AND ci.DefaultQuest=o.quest_id AND cq.state IN ('ACCEPTED','COMPLETABLE'))")){
          q.setString(1,run);q.setString(2,stage);q.setLong(3,character);q.setString(4,quest);q.setString(5,stage);q.executeUpdate();
        }
        refresh(c,character,rule);tx.execute("COMMIT");
      }catch(Exception e){tx.execute("ROLLBACK");throw e;}
    }catch(Exception e){throw new IllegalStateException("Could not reconcile real starter tutorial progress",e);}
  }

  public void stageEvent(long var1, String var3, int var4, boolean var5) {stageEvent(var1,var3,var4,var5,null,null);}
  public void stageEvent(long var1,String var3,int var4,boolean var5,String run,org.jfzr.balance.RunMetrics.QuestEvidence evidence) {
    try {
      try (
        Connection var6 = this.db.open();
        Statement var7 = var6.createStatement();
      ) {
        var7.execute("BEGIN IMMEDIATE");

        try {
          ArrayList var8 = new ArrayList();

          try (PreparedStatement var9 = var6.prepareStatement("SELECT quest_id FROM character_quest WHERE character_id=? AND state='ACCEPTED'")) {
            var9.setLong(1, var1);

            try (ResultSet var10 = var9.executeQuery()) {
              while (var10.next()) {
                var8.add(var10.getString(1));
              }
            }
          }

          for (String var28 : (java.lang.Iterable<String>)(java.lang.Iterable<?>)(var8)) {
            QuestRulesDao.Rule var11 = QuestRulesDao.find(var6, var28);
            if (var11 != null && difficulty(var6, var11, var4)) {
              if(run!=null && !run.isBlank()){
                var7.execute("CREATE TABLE IF NOT EXISTS p3_quest_stage_event(character_id INTEGER NOT NULL,run_id TEXT NOT NULL,quest_id TEXT NOT NULL,event TEXT NOT NULL,PRIMARY KEY(character_id,run_id,quest_id,event))");
                try(var q=var6.prepareStatement("INSERT OR IGNORE INTO p3_quest_stage_event VALUES(?,?,?,?)")){
                  q.setLong(1,var1);q.setString(2,run);q.setString(3,var28);q.setString(4,var5?"CLEAR":"ENTER");
                  if(q.executeUpdate()==0)continue;
                }
              }
              initialize(var6, var1, var11);
              if(var5&&evidence!=null){
                for(var spec:var11.complete().child("StageConditions").children()){
                  if(!spec.value("key").equals(var3))continue;
                  var requirement=spec.child("value");boolean met=true;
                  for(var entry:requirement.child("Multikills").pairs().entrySet()){
                    long size=Long.parseLong(entry.getKey()),count=Long.parseLong(entry.getValue());
                    met &= size>0&&count>0&&evidence.groupsAtLeast(size)>=count;
                  }
                  for(var h:requirement.child("GotHitBySpecificNpcs").children()){
                    // Only an all-NPC cap is evidenced by these counters (one such MAIN in CN).
                    met &= h.value("Type").equalsIgnoreCase("NONE")&&h.value("Key").isBlank()&&evidence.hits()<h.number("GotHitCount",0);
                  }
                  if(met)try(var q=var6.prepareStatement("UPDATE character_quest_counter SET remaining_count=0 WHERE character_id=? AND quest_id=? AND kind='PERFORMANCE' AND target=?")){
                    q.setLong(1,var1);q.setString(2,var28);q.setString(3,var3);q.executeUpdate();
                  }
                }
              }

              try (PreparedStatement var12 = var6.prepareStatement(
                  "UPDATE character_quest_counter SET remaining_count=MAX(0,remaining_count-1) WHERE character_id=? AND quest_id=? AND kind=? AND target IN (?,?)"
                )) {
                var12.setLong(1, var1);
                var12.setString(2, var28);
                var12.setString(3, var5 ? "CLEAR" : "ENTER");
                var12.setString(4, var3);
                var12.setString(5, "*");
                var12.executeUpdate();
              }

              refresh(var6, var1, var11);
            }
          }

          var7.execute("COMMIT");
        } catch (Exception var23) {
          var7.execute("ROLLBACK");
          throw var23;
        }
      }
    } catch (Exception var26) {
      throw new IllegalStateException("Record quest stage event failed", var26);
    }
  }

  public boolean allowsDifficulty(String var1, int var2) {
    try {
      boolean var5;
      try (Connection var3 = this.db.open()) {
        var5 = allowsDifficulty(var3,var1,var2);
      }

      return var5;
    } catch (Exception var8) {
      throw new IllegalStateException("Read quest minimum difficulty failed", var8);
    }
  }

  public static boolean allowsDifficulty(Connection c,String quest,int wire) throws Exception {
    var rule=QuestRulesDao.find(c,quest);
    return rule!=null && difficulty(c,rule,wire);
  }

  private static boolean difficulty(Connection var0, QuestRulesDao.Rule var1, int var2) throws Exception {
    String var3 = var1.complete().value("MinimumDifficulty");
    if (var3.isBlank()) {
      return true;
    } else {
      boolean var6;
      try (PreparedStatement var4 = var0.prepareStatement("SELECT wire_value FROM stage_difficulty_enum WHERE name=?")) {
        var4.setString(1, var3);

        try (ResultSet var5 = var4.executeQuery()) {
          var6 = var5.next() && var2 >= var5.getInt(1);
        }
      }

      return var6;
    }
  }

  static boolean refresh(Connection var0, long var1, QuestRulesDao.Rule var3) throws Exception {
    boolean var4 = ready(var0, var1, var3);

    boolean var7;
    try (PreparedStatement var5 = var0.prepareStatement(
        "UPDATE character_quest SET state=?,state_num=?,updated_at=CURRENT_TIMESTAMP WHERE character_id=? AND quest_id=? AND state IN ('ACCEPTED','COMPLETABLE') AND state<>?"
      )) {
      String var6 = var4 ? "COMPLETABLE" : "ACCEPTED";
      var5.setString(1, var6);
      var5.setInt(2, var4 ? 1 : 3);
      var5.setLong(3, var1);
      var5.setString(4, var3.id());
      var5.setString(5, var6);
      var7 = var5.executeUpdate() > 0;
    }

    return var7;
  }

  private static boolean ready(Connection var0, long var1, QuestRulesDao.Rule var3) throws Exception {
    List var4 = var3.complete().child("Classes").strings();
    if (!var4.isEmpty() && !var4.contains(role(var0, var1).classCode())) {
      return false;
    } else if (number(var0, "SELECT COUNT(*) FROM character_quest_objective WHERE character_id=? AND quest_id=? AND remaining_count>0", var1, var3.id()) > 0L) {
      return false;
    } else if (number(var0, "SELECT COUNT(*) FROM character_quest_counter WHERE character_id=? AND quest_id=? AND remaining_count>0", var1, var3.id()) > 0L) {
      return false;
    } else {
      for (Entry var6 : var3.complete().child("Items").pairs().entrySet()) {
        if (RewardInventory.count(var0, var1, (String)var6.getKey()) < Long.parseLong((String)var6.getValue())) {
          return false;
        }
      }

      for (QuestRulesDao.Value var11 : var3.complete().children()) {
        if (!Set.of("MinimumDifficulty", "Classes", "Items", "NpcConditions", "StageConditions", "StageEnterCount", "IsAllowExpirableItems")
            .contains(var11.name())
          && meaningful(var11)) {
          return false;
        }
      }

      for (QuestRulesDao.Value var12 : var3.complete().child("StageConditions").children()) {
        for (QuestRulesDao.Value var8 : var12.child("value").children()) {
          if (!Set.of("EnterCount", "ClearCount", "ClearAllSector","Multikills","GotHitBySpecificNpcs").contains(var8.name()) && meaningful(var8)) {
            return false;
          }
        }
      }

      return true;
    }
  }

  /**
   * Add only quest items named by the active CN definition, for this NPC/rank, stage and
   * difficulty. The caller already owns the same IMMEDIATE transaction as the death record.
   * Count only unclaimed drops in this reachable sector: abandoning an old run must not stall a quest.
   */
  static void appendCollectibles(Connection c,long owner,String run,String sector,String stage,
      String difficulty,String npc,String rank,List<MonsterLootDao.Item> drops,java.util.random.RandomGenerator rng) throws Exception {
    var active=activeItemRules(c,owner);
    if(active.isEmpty())return;
    int wire=(int)number(c,"SELECT wire_value FROM stage_difficulty_enum WHERE name=?",difficulty);
    if(wire<=0)return;
    var planned=new java.util.HashMap<String,Integer>();
    for(var d:drops) planned.merge(d.id(),d.count(),Integer::sum);
    var awarded=new java.util.HashSet<String>();
    for(var rule:active){
      if(!difficulty(c,rule,wire))continue;
      var needed=rule.complete().child("Items").pairs();
      for(var drop:rule.root().child("QuestItemDropInfos").children()){
        var id=drop.value("ItemId");
        var stages=drop.child("Stages").strings();
        String kind=drop.value("Type"),key=drop.value("Key");
        if(!needed.containsKey(id)||awarded.contains(id)||(!stages.isEmpty()&&!stages.contains(stage)))continue;
        if(!(("ID".equalsIgnoreCase(kind)&&npc.equals(key))||("RANK".equalsIgnoreCase(kind)&&rank.equalsIgnoreCase(key))))continue;
        long deficit=Long.parseLong(needed.get(id))-RewardInventory.count(c,owner,id)-planned.getOrDefault(id,0)
          -number(c,"SELECT COALESCE(sum(quantity),0) FROM monster_ground_loot WHERE character_id=? AND run_id=? AND sector_id=? AND item_id=? AND state='GROUND'",owner,run,sector,id);
        double probability=Double.parseDouble(drop.value("Probability"));
        if(deficit<=0||!Double.isFinite(probability)||probability<=0||probability>1||probability<1&&rng.nextDouble()>=probability)continue;
        try(var q=c.prepareStatement("SELECT grade FROM ItemInfo i JOIN inventory_tab_map t ON t.code=i.InventoryTab AND t.code<>'PENDING' WHERE i.Id=? ORDER BY i.row_id LIMIT 1")){
          q.setString(1,id);try(var rows=q.executeQuery()){
            if(!rows.next())continue; // missing original item is not a licence to invent an ID
            drops.add(new MonsterLootDao.Item(id,1,0,java.util.Objects.toString(rows.getString(1),""),Map.of()));
            awarded.add(id);
          }
        }
      }
    }
  }

  private static List<QuestRulesDao.Rule> activeItemRules(Connection c,long owner) throws Exception {
    var result=new ArrayList<QuestRulesDao.Rule>();
    try(var q=c.prepareStatement("""
      SELECT d.quest_id,d.category,d.level,d.definition_xml FROM character_quest a
      JOIN quest_rule_definition d ON d.quest_id=a.quest_id
      WHERE a.character_id=? AND a.state IN ('ACCEPTED','COMPLETABLE')
      AND instr(d.definition_xml,'<Items type=')>0 ORDER BY d.quest_id
      """)){
      q.setLong(1,owner);try(var rows=q.executeQuery()){
        while(rows.next()){
          var r=new QuestRulesDao.Rule(rows.getString(1),rows.getString(2),rows.getInt(3),QuestRulesDao.parse(rows.getString(4)));
          if(!r.complete().child("Items").children().isEmpty())result.add(r);
        }
      }
    }
    return result;
  }

  static void refreshInventoryItem(Connection c,long owner,String id) throws Exception {
    for(var rule:activeItemRules(c,owner))if(rule.complete().child("Items").pairs().containsKey(id))refresh(c,owner,rule);
  }

  public boolean giveUp(long var1, String var3) {
    try {
      int var23;
      try (
        Connection var4 = this.db.open();
        Statement var5 = var4.createStatement();
      ) {
        var5.execute("BEGIN IMMEDIATE");

        try {
          QuestRulesDao.Rule var6 = QuestRulesDao.find(var4, var3);
          if (var6 != null && !truth(var6.root().value("CannotGiveUp")) && !truth(var6.root().value("UnableToGiveUp"))) {
            try (PreparedStatement var8 = var4.prepareStatement(
                "UPDATE character_quest SET state='AVAILABLE',state_num=NULL,on_notice=0,notice_order=NULL,updated_at=CURRENT_TIMESTAMP WHERE character_id=? AND quest_id=? AND state IN ('ACCEPTED','COMPLETABLE')"
              )) {
              var8.setLong(1, var1);
              var8.setString(2, var3);
              var23 = var8.executeUpdate();
            }

            if (var23 > 0) {
              for (String var9 : List.of("character_quest_objective", "character_quest_counter")) {
                try (PreparedStatement var10 = var4.prepareStatement("DELETE FROM " + var9 + " WHERE character_id=? AND quest_id=?")) {
                  var10.setLong(1, var1);
                  var10.setString(2, var3);
                  var10.executeUpdate();
                }
              }
            }

            var5.execute("COMMIT");
            return var23 > 0;
          }

          var5.execute("ROLLBACK");
          var23 = 0;
        } catch (Exception var19) {
          var5.execute("ROLLBACK");
          throw var19;
        }
      }

      return var23 != 0;
    } catch (Exception var22) {
      throw new IllegalStateException("Give up quest failed", var22);
    }
  }

  private static String state(Connection var0, long var1, String var3) throws Exception {
    String var6;
    try (PreparedStatement var4 = var0.prepareStatement("SELECT state FROM character_quest WHERE character_id=? AND quest_id=?")) {
      var4.setLong(1, var1);
      var4.setString(2, var3);

      try (ResultSet var5 = var4.executeQuery()) {
        var6 = var5.next() ? var5.getString(1) : "";
      }
    }

    return var6;
  }

  private static int setting(Connection var0, String var1) throws Exception {
    int var4;
    try (PreparedStatement var2 = var0.prepareStatement("SELECT value FROM gameplay_setting WHERE key=?")) {
      var2.setString(1, var1);

      try (ResultSet var3 = var2.executeQuery()) {
        if (!var3.next()) {
          throw new IllegalStateException("Missing " + var1);
        }

        var4 = Integer.parseInt(var3.getString(1));
      }
    }

    return var4;
  }

  private static long number(Connection var0, String var1, Object... var2) throws Exception {
    long var5;
    try (PreparedStatement var3 = var0.prepareStatement(var1)) {
      for (int var4 = 0; var4 < var2.length; var4++) {
        var3.setObject(var4 + 1, var2[var4]);
      }

      try (ResultSet var11 = var3.executeQuery()) {
        var5 = var11.next() ? var11.getLong(1) : 0L;
      }
    }

    return var5;
  }

  private static boolean truth(String var0) {
    return var0.equalsIgnoreCase("true") || var0.equals("1");
  }

  private static boolean meaningful(QuestRulesDao.Value var0) {
    return !var0.children().isEmpty() || !Set.of("", "0", "false", "NONE", "(0, 0)", "(0,0)").contains(var0.text());
  }

  public static record Outcome(
    String code,
    boolean changed,
    List<FeatureDb.InventoryChange> items,
    List<RewardInventory.Removed> removed,
    CharacterProgressionDao.Change progression,
    long oldGold,
    long gold,
    CharacterPromotionDao.Change promotion
  ) {
    public boolean ok() {
      return this.code.equals("OK");
    }

    static QuestRuntimeDao.Outcome fail(String var0) {
      return new QuestRuntimeDao.Outcome(var0, false, List.of(), List.of(), null, 0L, 0L, null);
    }
  }

  private static record Role(int level, String classCode, String categories, long gold) {
  }
}
