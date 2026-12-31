// 【模块职责】管理 L014 隐藏成就与称号子组阶梯的 SQLite 唯一约束幂等账本、背包发奖与称号落库。
// 【上游入口与下游输出】由 L014HiddenAchievementEvaluator 在 WriteTxn.withFiveSecondWait 内原子调用；发奖写入 RewardInventory、character_quest_title 与 character_quest_title_meta。
// 【线程模型与不变量】固定 256 分段条带锁串行化同角色写事务，依赖 PRIMARY KEY 幂等凭证与严格 GM 审计唯一性；缺称号定义/非标准 PeriodOption/满包完整回滚。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更表结构或事务顺序后必须运行 L014HiddenAchievementConcurrencyTest 与 L014HiddenAchievementAndSubGroupTest。

package org.jfzr.expansion.l014;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.locks.ReentrantLock;
import org.jfzr.data.Database;
import org.jfzr.data.dao.InventorySerialAllocator;
import org.jfzr.data.dao.QuestAuxiliaryDao;
import org.jfzr.data.dao.QuestRulesDao;
import org.jfzr.data.dao.RewardInventory;
import org.jfzr.feature.TitleSelection;
import org.jfzr.feature.WriteTxn;

public final class L014HiddenAchievementLedger {
  private static final String SOURCE_PREFIX = "L014:";
  public static final int LOCK_STRIPE_COUNT = 256;
  private static final ReentrantLock[] CHARACTER_LOCK_STRIPES = createLockStripes();
  private static final WeakHashMap<Database, SchemaGate> SCHEMA_GATES = new WeakHashMap<>();

  public record GmGrantAudit(String auditId, String gmOperator, String reason) {
    public boolean isValid() {
      return isNonBlankSafe(auditId) && isNonBlankSafe(gmOperator) && isNonBlankSafe(reason);
    }

    private static boolean isNonBlankSafe(String text) {
      return text != null && !text.isBlank() && text.indexOf('\0') < 0;
    }
  }

  public record SubGroupStepGrant(String subGroupId, int step, boolean subGroupCompleted) {}

  public record ClaimCommitResult(
      boolean committed,
      boolean inventoryFullRollback,
      List<String> newlyGrantedTitles,
      List<SubGroupStepGrant> newlyGrantedSteps,
      List<String> completedSubGroups) {
    public static ClaimCommitResult noOp() {
      return new ClaimCommitResult(false, false, List.of(), List.of(), List.of());
    }

    public static ClaimCommitResult rolledBackInventoryFull() {
      return new ClaimCommitResult(false, true, List.of(), List.of(), List.of());
    }
  }

  private static final class SchemaGate {
    private volatile boolean initialized;

    void ensure(Database db) throws SQLException {
      if (initialized || db.isReadOnlySnapshot()) {
        return;
      }
      synchronized (this) {
        if (initialized) {
          return;
        }
        try (Connection conn = db.open();
            WriteTxn tx = WriteTxn.withFiveSecondWait(conn)) {
          ensureSchema(conn);
          tx.commit();
        }
        initialized = true;
      }
    }
  }

  private L014HiddenAchievementLedger() {}

  private static ReentrantLock[] createLockStripes() {
    ReentrantLock[] stripes = new ReentrantLock[LOCK_STRIPE_COUNT];
    for (int i = 0; i < LOCK_STRIPE_COUNT; i++) {
      stripes[i] = new ReentrantLock();
    }
    return stripes;
  }

  public static ReentrantLock lockForCharacter(long characterId) {
    return CHARACTER_LOCK_STRIPES[Long.hashCode(characterId) & (LOCK_STRIPE_COUNT - 1)];
  }

  public static void ensureSchemaOnce(Database db) throws SQLException {
    if (db == null) {
      throw new IllegalArgumentException("Database must not be null");
    }
    SchemaGate gate;
    synchronized (SCHEMA_GATES) {
      gate = SCHEMA_GATES.computeIfAbsent(db, ignored -> new SchemaGate());
    }
    gate.ensure(db);
  }

  public static void ensureSchema(Connection conn) throws SQLException {
    try (Statement st = conn.createStatement()) {
      st.execute(
          """
          CREATE TABLE IF NOT EXISTS l014_hidden_achievement_claim (
            character_id INTEGER NOT NULL,
            achievement_id TEXT NOT NULL,
            milestone_step INTEGER NOT NULL,
            granted_at INTEGER NOT NULL,
            PRIMARY KEY (character_id, achievement_id, milestone_step)
          )
          """);
      st.execute(
          """
          CREATE TABLE IF NOT EXISTS l014_title_subgroup_step (
            character_id INTEGER NOT NULL,
            subgroup_id TEXT NOT NULL,
            step INTEGER NOT NULL,
            granted_at INTEGER NOT NULL,
            PRIMARY KEY (character_id, subgroup_id, step)
          )
          """);
      st.execute(
          """
          CREATE TABLE IF NOT EXISTS l014_gm_title_grant_audit (
            audit_id TEXT PRIMARY KEY,
            character_id INTEGER NOT NULL,
            title_id TEXT NOT NULL,
            gm_operator TEXT NOT NULL,
            reason TEXT NOT NULL,
            granted_at INTEGER NOT NULL
          )
          """);
    }
    InventorySerialAllocator.ensureSchema(conn);
    QuestAuxiliaryDao.ensureExtSchema(conn);
  }

  public static ClaimCommitResult claimRulesAtomically(
      Database db,
      L014HiddenAchievementCatalog catalog,
      long characterId,
      List<L014HiddenAchievementCatalog.HiddenAchievementRule> matchedRules,
      long nowEpochSec,
      GmGrantAudit gmAudit)
      throws Exception {
    if (db == null || catalog == null || characterId <= 0L || matchedRules == null || matchedRules.isEmpty()) {
      return ClaimCommitResult.noOp();
    }
    ensureSchemaOnce(db);
    ReentrantLock characterLock = lockForCharacter(characterId);
    characterLock.lock();
    try {
      return claimRulesInWriteTxn(db, catalog, characterId, matchedRules, nowEpochSec, gmAudit);
    } finally {
      characterLock.unlock();
    }
  }

  private static ClaimCommitResult claimRulesInWriteTxn(
      Database db,
      L014HiddenAchievementCatalog catalog,
      long characterId,
      List<L014HiddenAchievementCatalog.HiddenAchievementRule> matchedRules,
      long nowEpochSec,
      GmGrantAudit gmAudit)
      throws Exception {
    try (Connection conn = db.open();
        WriteTxn tx = WriteTxn.withFiveSecondWait(conn)) {
      List<String> grantedTitles = new ArrayList<>();
      List<SubGroupStepGrant> grantedSteps = new ArrayList<>();
      List<String> completedSubGroups = new ArrayList<>();
      boolean anyMutation = false;

      for (L014HiddenAchievementCatalog.HiddenAchievementRule rule : matchedRules) {
        if (!tryClaimAchievement(conn, characterId, rule.achievementId(), rule.milestoneStep(), nowEpochSec)) {
          continue;
        }
        anyMutation = true;
        if (gmAudit != null && gmAudit.isValid()) {
          recordGmAudit(conn, characterId, rule.titleId(), gmAudit, nowEpochSec);
        }
        if (grantTitleIfAbsent(conn, characterId, rule.titleId(), SOURCE_PREFIX + rule.achievementId(), nowEpochSec)) {
          grantedTitles.add(rule.titleId());
        }
        giveRewardIfPresent(conn, characterId, rule.directReward());
        advanceSubGroupSteps(
            conn, catalog, characterId, rule.subGroupId(), nowEpochSec, grantedSteps, completedSubGroups);
      }

      if (!anyMutation) {
        tx.rollback();
        return ClaimCommitResult.noOp();
      }
      tx.commit();
      return new ClaimCommitResult(
          true,
          false,
          List.copyOf(grantedTitles),
          List.copyOf(grantedSteps),
          List.copyOf(completedSubGroups));
    } catch (RewardInventory.Full full) {
      return ClaimCommitResult.rolledBackInventoryFull();
    }
  }

  private static boolean tryClaimAchievement(
      Connection conn, long characterId, String achievementId, int milestoneStep, long grantedAt)
      throws SQLException {
    String sql =
        "INSERT OR IGNORE INTO l014_hidden_achievement_claim"
            + "(character_id,achievement_id,milestone_step,granted_at) VALUES(?,?,?,?)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      ps.setString(2, achievementId);
      ps.setInt(3, milestoneStep);
      ps.setLong(4, grantedAt);
      return ps.executeUpdate() == 1;
    }
  }

  private static boolean tryClaimSubGroupStep(
      Connection conn, long characterId, String subGroupId, int step, long grantedAt)
      throws SQLException {
    String sql =
        "INSERT OR IGNORE INTO l014_title_subgroup_step"
            + "(character_id,subgroup_id,step,granted_at) VALUES(?,?,?,?)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      ps.setString(2, subGroupId);
      ps.setInt(3, step);
      ps.setLong(4, grantedAt);
      return ps.executeUpdate() == 1;
    }
  }

  private static boolean grantTitleIfAbsent(
      Connection conn, long characterId, String titleId, String sourceQuest, long nowEpochSec)
      throws SQLException {
    if (titleId == null || titleId.isBlank()) {
      return false;
    }
    QuestRulesDao.Value def = loadTitleDefinition(conn, titleId);
    long expiresAt = L014TitleMetaGuard.parsePeriodExpiry(def.child("PeriodOption"), nowEpochSec);
    if (expiresAt < 0L) {
      throw new IllegalStateException("Unrecognized PeriodOption for title: " + titleId);
    }
    String sql =
        "INSERT OR IGNORE INTO character_quest_title(character_id,title_id,source_quest) VALUES(?,?,?)";
    boolean inserted;
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      ps.setString(2, titleId);
      ps.setString(3, sourceQuest);
      inserted = ps.executeUpdate() == 1;
    }
    List<String> events = def.child("EventOptionList").strings();
    L014TitleMetaGuard.upsertTitleMeta(conn, characterId, titleId, events, expiresAt);
    return inserted;
  }

  private static QuestRulesDao.Value loadTitleDefinition(Connection conn, String titleId)
      throws SQLException {
    String sql = "SELECT definition_xml FROM quest_title_definition WHERE title_id=?";
    String definitionXml;
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, titleId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          throw new IllegalStateException("Missing quest_title_definition for title: " + titleId);
        }
        definitionXml = rs.getString(1);
      }
    }
    if (definitionXml == null || definitionXml.isBlank()) {
      throw new IllegalStateException("Empty quest_title_definition for title: " + titleId);
    }
    try {
      return QuestRulesDao.parse(definitionXml);
    } catch (Exception failure) {
      throw new IllegalStateException("Invalid quest_title_definition for title: " + titleId, failure);
    }
  }

  private static void recordGmAudit(
      Connection conn, long characterId, String titleId, GmGrantAudit audit, long grantedAt)
      throws SQLException {
    String sql =
        "INSERT OR IGNORE INTO l014_gm_title_grant_audit"
            + "(audit_id,character_id,title_id,gm_operator,reason,granted_at) VALUES(?,?,?,?,?,?)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, audit.auditId());
      ps.setLong(2, characterId);
      ps.setString(3, titleId);
      ps.setString(4, audit.gmOperator());
      ps.setString(5, audit.reason());
      ps.setLong(6, grantedAt);
      if (ps.executeUpdate() != 1) {
        throw new IllegalStateException("Duplicate GM audit_id: " + audit.auditId());
      }
    }
  }

  private static void giveRewardIfPresent(
      Connection conn, long characterId, L014HiddenAchievementCatalog.RewardItemSpec reward)
      throws Exception {
    if (reward != null && reward.present()) {
      RewardInventory.give(conn, characterId, reward.itemId(), reward.quantity());
    }
  }

  private static void advanceSubGroupSteps(
      Connection conn,
      L014HiddenAchievementCatalog catalog,
      long characterId,
      String subGroupId,
      long nowEpochSec,
      List<SubGroupStepGrant> grantedSteps,
      List<String> completedSubGroups)
      throws Exception {
    L014HiddenAchievementCatalog.SubGroupRule sgRule = catalog.subGroupRule(subGroupId);
    if (sgRule == null || sgRule.steps().isEmpty()) {
      return;
    }
    int ownedCount = countOwnedMemberTitles(conn, characterId, sgRule.memberTitleIds(), nowEpochSec);
    int completionThreshold = sgRule.completionThreshold();
    int maxStep = highestStepNumber(sgRule.steps());

    for (L014HiddenAchievementCatalog.SubGroupStepSpec stepSpec : sgRule.steps()) {
      if (ownedCount < stepSpec.requiredTitleCount()) {
        continue;
      }
      if (!tryClaimSubGroupStep(conn, characterId, subGroupId, stepSpec.step(), nowEpochSec)) {
        continue;
      }
      giveRewardIfPresent(conn, characterId, stepSpec.rewardBox());
      boolean completed = ownedCount >= completionThreshold && stepSpec.step() == maxStep;
      grantedSteps.add(new SubGroupStepGrant(subGroupId, stepSpec.step(), completed));
      if (completed) {
        completedSubGroups.add(subGroupId);
      }
    }
  }

  private static int highestStepNumber(List<L014HiddenAchievementCatalog.SubGroupStepSpec> steps) {
    int max = 0;
    for (L014HiddenAchievementCatalog.SubGroupStepSpec spec : steps) {
      if (spec.step() > max) {
        max = spec.step();
      }
    }
    return max;
  }

  private static int countOwnedMemberTitles(
      Connection conn, long characterId, List<String> memberTitleIds, long nowEpochSec)
      throws SQLException {
    if (memberTitleIds.isEmpty()) {
      return 0;
    }
    Set<String> memberSet = new HashSet<>(memberTitleIds);
    int owned = 0;
    String sql =
        "SELECT t.title_id, d.definition_xml, m.expires_at "
            + "FROM character_quest_title t "
            + "JOIN quest_title_definition d ON d.title_id = t.title_id "
            + "LEFT JOIN character_quest_title_meta m "
            + "  ON m.character_id = t.character_id AND m.title_id = t.title_id "
            + "WHERE t.character_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          if (isActiveMemberRow(rs, memberSet, nowEpochSec)) {
            owned++;
          }
        }
      }
    }
    return owned;
  }

  private static boolean isActiveMemberRow(
      ResultSet rs, Set<String> memberSet, long nowEpochSec) throws SQLException {
    if (!memberSet.contains(rs.getString(1))) {
      return false;
    }
    long rawExpiry = rs.getLong(3);
    Long metaExpiresAt = rs.wasNull() ? null : rawExpiry;
    return TitleSelection.evaluateTitle(rs.getString(2), metaExpiresAt, nowEpochSec).active();
  }
}
