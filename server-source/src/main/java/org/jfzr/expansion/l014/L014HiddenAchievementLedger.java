// 【模块职责】管理 L014 隐藏成就与称号子组阶梯的 SQLite 唯一约束幂等账本、背包发奖与称号落库。
// 【上游入口与下游输出】由 L014HiddenAchievementEvaluator 在 WriteTxn.withFiveSecondWait 内原子调用；发奖写入 RewardInventory 与 character_quest_title。
// 【线程模型与不变量】所有写入依赖 PRIMARY KEY + INSERT OR IGNORE 抢占唯一发奖凭证；背包满抛出 RewardInventory.Full 时完整回滚不占位。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更表结构或事务顺序后必须运行 L014HiddenAchievementConcurrencyTest 验证 16 线程并发与满包回滚。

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
import java.util.logging.Logger;
import org.jfzr.data.Database;
import org.jfzr.data.dao.InventorySerialAllocator;
import org.jfzr.data.dao.RewardInventory;
import org.jfzr.feature.WriteTxn;

public final class L014HiddenAchievementLedger {
  private static final Logger LOGGER =
      Logger.getLogger(L014HiddenAchievementLedger.class.getName());
  private static final String SOURCE_PREFIX = "L014:";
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
        if (grantTitleIfAbsent(conn, characterId, rule.titleId(), SOURCE_PREFIX + rule.achievementId())) {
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
      Connection conn, long characterId, String titleId, String sourceQuest) throws SQLException {
    if (titleId == null || titleId.isBlank()) {
      return false;
    }
    String sql =
        "INSERT OR IGNORE INTO character_quest_title(character_id,title_id,source_quest) VALUES(?,?,?)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      ps.setString(2, titleId);
      ps.setString(3, sourceQuest);
      return ps.executeUpdate() == 1;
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
      ps.executeUpdate();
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
    if (subGroupId == null || subGroupId.isBlank()) {
      return;
    }
    L014HiddenAchievementCatalog.SubGroupRule sgRule = catalog.subGroupRule(subGroupId);
    if (sgRule == null || !sgRule.hasAuthoritativeSteps()) {
      String reason = catalog.failClosedReason(subGroupId);
      LOGGER.warning(
          "L014 fail-closed: skipping subgroup step/bonus and 0x297C/0xE4FA for subGroup="
              + subGroupId
              + " characterId="
              + characterId
              + " reason="
              + (reason != null ? reason : "missing authoritative subgroup metadata"));
      return;
    }
    int ownedCount = countOwnedMemberTitles(conn, characterId, sgRule.memberTitleIds());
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
      boolean completed =
          completionThreshold > 0
              && ownedCount >= completionThreshold
              && stepSpec.step() == maxStep;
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
      Connection conn, long characterId, List<String> memberTitleIds) throws SQLException {
    if (memberTitleIds.isEmpty()) {
      return 0;
    }
    Set<String> memberSet = new HashSet<>(memberTitleIds);
    int owned = 0;
    String sql = "SELECT title_id FROM character_quest_title WHERE character_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          if (memberSet.contains(rs.getString(1))) {
            owned++;
          }
        }
      }
    }
    return owned;
  }
}
