// 【模块职责】判定混沌之塔隐藏楼层与秘境 Boss 彩蛋房、词缀等级，并幂等落盘秘境掉落。
// 【上游入口与下游输出】供混沌之塔进图与清场结算挂载；读取 ChaosTowerInfo_CN.xml 并写 l025_hidden_floor_settlement。
// 【线程模型与不变量】无共享可变实例状态；判定按 runId 确定性可复现，掉落按 (character_id, run_id) 原子幂等。
// 【安全修改指南（供人类与轻量 AI 阅读）】保持原版 20 层与 5/10/15/19 里程碑曲线；变更后运行 L025HiddenFloorAndBuffPoolTest。

package org.jfzr.expansion.l025;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;
import org.jfzr.combat.ChaosTower;
import org.jfzr.data.Database;

/**
 * Deterministic hidden-floor / secret-boss evaluator and idempotent drop ledger for Chaos Tower.
 */
public final class L025ChaosHiddenFloorEngine {
  public static final int VANILLA_MAX_FLOOR = 20;
  public static final int HIDDEN_FLOOR_NUMBER = 21;
  public static final Set<Integer> MILESTONE_BUFF_FLOORS = Set.of(5, 10, 15, 19);

  public static final int BOSS_TYPE_NONE = 0;
  public static final int BOSS_TYPE_FLOOR_GUARDIAN = 101;
  public static final int BOSS_TYPE_FINAL_OVERLORD = 201;
  public static final int BOSS_TYPE_SECRET_ABYSS_LORD = 301;
  public static final int BOSS_TYPE_SECRET_CHRONO_KNIGHT = 302;

  public static final int SPECIAL_TYPE_NORMAL = 0;
  public static final int SPECIAL_TYPE_MILESTONE_ELITE = 1;
  public static final int SPECIAL_TYPE_HIDDEN_BOSS_ROOM = 2;

  public static final int INTRUSION_TYPE_NONE = 0;
  public static final int INTRUSION_TYPE_PERFORMANCE_GATE = 1;
  public static final int INTRUSION_TYPE_ITEM_SUMMON = 2;

  public static final long DEFAULT_FAST_CLEAR_SECONDS = 300L;
  public static final int DEFAULT_MAX_DEATHS = 1;

  public record PlanSummary(
      int npcLevel,
      Set<Integer> validDifficulties,
      Set<String> configuredRewardIds,
      String defaultHiddenRewardId) {
    public static PlanSummary fromPlan(ChaosTower.Plan plan) {
      Objects.requireNonNull(plan, "plan");
      Set<String> rewardIds = Set.copyOf(plan.rewards().keySet());
      String hiddenReward = resolveDefaultReward(rewardIds);
      return new PlanSummary(
          plan.level(), Set.copyOf(plan.floors().keySet()), rewardIds, hiddenReward);
    }

    private static String resolveDefaultReward(Set<String> rewardIds) {
      if (rewardIds.contains("HIDDEN_BOSS_REWARD")) {
        return "HIDDEN_BOSS_REWARD";
      }
      return rewardIds.stream().sorted().findFirst().orElse("R_HIDDEN_SECRET_BOSS");
    }
  }

  public record RunContext(
      String runId,
      int difficulty,
      int clearedFloor,
      long clearElapsedSeconds,
      int deathCount,
      int partySize,
      boolean hasIntrusionItem) {}

  public record HiddenFloorDecision(
      boolean hiddenTriggered,
      int targetFloor,
      int bossType,
      int specialType,
      int affixLevel,
      int intrusionType,
      String hiddenBossNpcId,
      String hiddenRewardId,
      String triggerReason) {}

  public record RewardGrant(String itemId, int quantity) {
    public RewardGrant {
      if (itemId == null || itemId.isBlank() || quantity < 1) {
        throw new IllegalArgumentException("Invalid hidden boss reward grant");
      }
    }
  }

  public record SettlementResult(
      boolean newlyClaimed,
      boolean alreadyClaimed,
      int characterId,
      String runId,
      int bossType,
      String rewardTableId,
      String rewardPayload,
      long settledAt) {}

  public void ensureSchema(Database db) {
    Objects.requireNonNull(db, "db");
    String ddl =
        "CREATE TABLE IF NOT EXISTS l025_hidden_floor_settlement ("
            + "character_id INTEGER NOT NULL,"
            + "run_id TEXT NOT NULL,"
            + "difficulty INTEGER NOT NULL,"
            + "boss_type INTEGER NOT NULL,"
            + "special_type INTEGER NOT NULL,"
            + "affix_level INTEGER NOT NULL,"
            + "reward_table_id TEXT NOT NULL,"
            + "reward_payload TEXT NOT NULL,"
            + "settled_at INTEGER NOT NULL,"
            + "PRIMARY KEY (character_id, run_id))";
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(ddl);
    } catch (SQLException ex) {
      throw new IllegalStateException("Failed to initialize l025_hidden_floor_settlement", ex);
    }
  }

  public HiddenFloorDecision evaluate(RunContext ctx, PlanSummary plan) {
    Objects.requireNonNull(ctx, "ctx");
    if (ctx.runId() == null || ctx.runId().isBlank()) {
      throw new IllegalArgumentException("runId must not be blank");
    }
    int difficulty = Math.max(1, ctx.difficulty());
    int floor = Math.clamp(ctx.clearedFloor(), 1, VANILLA_MAX_FLOOR);
    int affixLevel = computeAffixLevel(difficulty, floor, ctx.partySize());

    boolean itemSummon = ctx.hasIntrusionItem() && floor >= 15;
    boolean perfGate =
        floor == VANILLA_MAX_FLOOR
            && ctx.clearElapsedSeconds() >= 0L
            && ctx.clearElapsedSeconds() <= DEFAULT_FAST_CLEAR_SECONDS
            && ctx.deathCount() <= DEFAULT_MAX_DEATHS;

    if (itemSummon || perfGate) {
      return buildHiddenDecision(ctx, plan, difficulty, affixLevel, itemSummon);
    }
    return buildStandardDecision(floor, affixLevel);
  }

  private HiddenFloorDecision buildHiddenDecision(
      RunContext ctx, PlanSummary plan, int difficulty, int affixLevel, boolean itemSummon) {
    int variant = deterministicVariant(ctx.runId(), difficulty);
    int bossType =
        variant == 0 ? BOSS_TYPE_SECRET_ABYSS_LORD : BOSS_TYPE_SECRET_CHRONO_KNIGHT;
    String bossNpc =
        variant == 0 ? "ChaosTower_SecretBoss_AbyssLord" : "ChaosTower_SecretBoss_ChronoKnight";
    int intrusionType =
        itemSummon ? INTRUSION_TYPE_ITEM_SUMMON : INTRUSION_TYPE_PERFORMANCE_GATE;
    String reason = itemSummon ? "INTRUSION_ITEM_TRIGGER" : "FAST_CLEAN_FLOOR20_TRIGGER";
    String rewardId = resolveHiddenRewardId(plan, difficulty, variant);
    return new HiddenFloorDecision(
        true,
        HIDDEN_FLOOR_NUMBER,
        bossType,
        SPECIAL_TYPE_HIDDEN_BOSS_ROOM,
        Math.min(10, affixLevel + 1),
        intrusionType,
        bossNpc,
        rewardId,
        reason);
  }

  private HiddenFloorDecision buildStandardDecision(int floor, int affixLevel) {
    if (floor == VANILLA_MAX_FLOOR) {
      return new HiddenFloorDecision(
          false,
          floor,
          BOSS_TYPE_FINAL_OVERLORD,
          SPECIAL_TYPE_MILESTONE_ELITE,
          affixLevel,
          INTRUSION_TYPE_NONE,
          "",
          "",
          "FLOOR20_CONDITION_NOT_MET");
    }
    boolean milestone = MILESTONE_BUFF_FLOORS.contains(floor);
    int bossType = milestone ? BOSS_TYPE_FLOOR_GUARDIAN : BOSS_TYPE_NONE;
    int specialType = milestone ? SPECIAL_TYPE_MILESTONE_ELITE : SPECIAL_TYPE_NORMAL;
    return new HiddenFloorDecision(
        false,
        floor,
        bossType,
        specialType,
        affixLevel,
        INTRUSION_TYPE_NONE,
        "",
        "",
        "STANDARD_FLOOR");
  }

  public SettlementResult settleHiddenBossReward(
      Database db,
      int characterId,
      String runId,
      HiddenFloorDecision decision,
      int difficulty,
      List<RewardGrant> grants) {
    validateSettlementInputs(db, characterId, runId, decision, grants);
    String payload = serializeGrants(grants);
    long now = System.currentTimeMillis();
    try (Connection conn = db.open();
        Statement tx = conn.createStatement()) {
      tx.execute("PRAGMA busy_timeout=5000");
      tx.execute("BEGIN IMMEDIATE");
      return executeSettlementTxn(
          conn, tx, characterId, runId, difficulty, decision, payload, now);
    } catch (SQLException ex) {
      throw new IllegalStateException("Failed to settle L025 hidden boss reward", ex);
    }
  }

  public SettlementResult findSettlement(Database db, int characterId, String runId) {
    Objects.requireNonNull(db, "db");
    if (characterId <= 0 || runId == null || runId.isBlank()) {
      return null;
    }
    String sql =
        "SELECT boss_type, reward_table_id, reward_payload, settled_at "
            + "FROM l025_hidden_floor_settlement WHERE character_id = ? AND run_id = ?";
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setString(2, runId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        return new SettlementResult(
            false,
            true,
            characterId,
            runId,
            rs.getInt(1),
            rs.getString(2),
            rs.getString(3),
            rs.getLong(4));
      }
    } catch (SQLException ex) {
      throw new IllegalStateException("Failed to query L025 hidden floor settlement", ex);
    }
  }

  private SettlementResult executeSettlementTxn(
      Connection conn,
      Statement tx,
      int characterId,
      String runId,
      int difficulty,
      HiddenFloorDecision decision,
      String payload,
      long now)
      throws SQLException {
    try {
      SettlementResult existing = queryExistingInTxn(conn, characterId, runId);
      if (existing != null) {
        if (existing.bossType() != decision.bossType()
            || !existing.rewardTableId().equals(decision.hiddenRewardId())) {
          throw new IllegalStateException("Hidden floor settlement identity conflict for " + runId);
        }
        tx.execute("COMMIT");
        return existing;
      }
      insertSettlementRow(conn, characterId, runId, difficulty, decision, payload, now);
      tx.execute("COMMIT");
      return new SettlementResult(
          true,
          false,
          characterId,
          runId,
          decision.bossType(),
          decision.hiddenRewardId(),
          payload,
          now);
    } catch (SQLException | RuntimeException ex) {
      rollback(tx, ex);
      throw ex;
    }
  }

  private static SettlementResult queryExistingInTxn(
      Connection conn, int characterId, String runId) throws SQLException {
    String sql =
        "SELECT boss_type, reward_table_id, reward_payload, settled_at "
            + "FROM l025_hidden_floor_settlement WHERE character_id = ? AND run_id = ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setString(2, runId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        return new SettlementResult(
            false,
            true,
            characterId,
            runId,
            rs.getInt(1),
            rs.getString(2),
            rs.getString(3),
            rs.getLong(4));
      }
    }
  }

  private static void insertSettlementRow(
      Connection conn,
      int characterId,
      String runId,
      int difficulty,
      HiddenFloorDecision decision,
      String payload,
      long now)
      throws SQLException {
    String sql =
        "INSERT INTO l025_hidden_floor_settlement "
            + "(character_id, run_id, difficulty, boss_type, special_type, affix_level, "
            + "reward_table_id, reward_payload, settled_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setString(2, runId);
      ps.setInt(3, Math.max(1, difficulty));
      ps.setInt(4, decision.bossType());
      ps.setInt(5, decision.specialType());
      ps.setInt(6, decision.affixLevel());
      ps.setString(7, decision.hiddenRewardId());
      ps.setString(8, payload);
      ps.setLong(9, now);
      if (ps.executeUpdate() != 1) {
        throw new SQLException("Expected 1 inserted hidden floor settlement row");
      }
    }
  }

  private static void validateSettlementInputs(
      Database db,
      int characterId,
      String runId,
      HiddenFloorDecision decision,
      List<RewardGrant> grants) {
    Objects.requireNonNull(db, "db");
    Objects.requireNonNull(decision, "decision");
    if (characterId <= 0 || runId == null || runId.isBlank()) {
      throw new IllegalArgumentException("Valid characterId and runId are required");
    }
    if (!decision.hiddenTriggered() || decision.hiddenRewardId().isBlank()) {
      throw new IllegalStateException("Hidden floor must be triggered before settling rewards");
    }
    if (grants == null || grants.isEmpty()) {
      throw new IllegalArgumentException("Hidden boss reward grants must not be empty");
    }
  }

  private static int computeAffixLevel(int difficulty, int floor, int partySize) {
    int floorBand = (floor - 1) / 5;
    int partyBonus = Math.max(1, partySize) >= 3 ? 1 : 0;
    return Math.clamp(difficulty + floorBand + partyBonus, 1, 10);
  }

  private static int deterministicVariant(String runId, int difficulty) {
    try {
      MessageDigest md = MessageDigest.getInstance("SHA-256");
      byte[] digest = md.digest((runId + ":" + difficulty).getBytes(StandardCharsets.UTF_8));
      return (digest[0] & 0xFF) % 2;
    } catch (NoSuchAlgorithmException ex) {
      throw new IllegalStateException("SHA-256 unavailable", ex);
    }
  }

  private static String resolveHiddenRewardId(PlanSummary plan, int difficulty, int variant) {
    if (plan != null) {
      String tierSpecific = "HIDDEN_T" + difficulty + "_V" + variant;
      if (plan.configuredRewardIds().contains(tierSpecific)) {
        return tierSpecific;
      }
      if (plan.defaultHiddenRewardId() != null && !plan.defaultHiddenRewardId().isBlank()) {
        return plan.defaultHiddenRewardId();
      }
    }
    return "HIDDEN_BOSS_T" + difficulty + "_V" + variant;
  }

  private static String serializeGrants(List<RewardGrant> grants) {
    return grants.stream()
        .map(g -> g.itemId() + ":" + g.quantity())
        .collect(Collectors.joining(","));
  }

  private static void rollback(Statement tx, Throwable primary) {
    try {
      tx.execute("ROLLBACK");
    } catch (SQLException suppressed) {
      primary.addSuppressed(suppressed);
    }
  }
}
