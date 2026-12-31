// 【模块职责】判定混沌之塔第 20 层终局秘境 Boss 彩蛋波次、按难度位次算词缀，并以单事务原子发放秘境道具。
// 【上游入口与下游输出】供混沌之塔进图与清场结算挂载；校验 SDB Npc 与 ChaosTowerInfo_CN.xml，经 P12WaveStateDao 原子写回执与背包。
// 【线程模型与不变量】无共享可变实例状态；判定按 runId 确定性可复现，发奖与 (character_id, run_id) 回执在同一 BEGIN IMMEDIATE 事务内原子提交或全回滚。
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
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.NavigableSet;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;
import org.jfzr.combat.ChaosTower;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.TradeModels;
import org.jfzr.feature.FeatureDb;

/** Deterministic floor-20 endgame secret-boss evaluator and atomic reward settler. */
public final class L025ChaosHiddenFloorEngine {
  public static final int VANILLA_MAX_FLOOR = 20;
  public static final int HIDDEN_BONUS_FLOOR = VANILLA_MAX_FLOOR;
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

  private static final String SETTLEMENT_TABLE_DDL =
      "CREATE TABLE IF NOT EXISTS l025_hidden_floor_settlement ("
          + "character_id INTEGER NOT NULL, run_id TEXT NOT NULL, difficulty INTEGER NOT NULL, "
          + "boss_type INTEGER NOT NULL, special_type INTEGER NOT NULL, affix_level INTEGER NOT NULL, "
          + "reward_table_id TEXT NOT NULL, reward_payload TEXT NOT NULL, settled_at INTEGER NOT NULL, "
          + "PRIMARY KEY (character_id, run_id))";

  public record PlanSummary(
      int npcLevel, Set<Integer> validDifficulties, Set<String> configuredRewardIds,
      String defaultHiddenRewardId, List<String> secretBossNpcIds) {
    public PlanSummary {
      if (validDifficulties == null || validDifficulties.isEmpty()) {
        throw new IllegalArgumentException("validDifficulties must not be empty");
      }
      validDifficulties = Collections.unmodifiableNavigableSet(new TreeSet<>(validDifficulties));
      configuredRewardIds = configuredRewardIds == null ? Set.of() : Set.copyOf(configuredRewardIds);
      defaultHiddenRewardId = defaultHiddenRewardId == null ? "" : defaultHiddenRewardId.trim();
      secretBossNpcIds = normalizeNpcIds(secretBossNpcIds);
    }

    public PlanSummary(
        int npcLevel, Set<Integer> validDifficulties, Set<String> configuredRewardIds,
        String defaultHiddenRewardId) {
      this(npcLevel, validDifficulties, configuredRewardIds, defaultHiddenRewardId, List.of());
    }

    public static PlanSummary fromPlan(ChaosTower.Plan plan) {
      return fromPlan(plan, List.of());
    }

    public static PlanSummary fromPlan(ChaosTower.Plan plan, List<String> secretBossNpcIds) {
      Objects.requireNonNull(plan, "plan");
      Set<String> rewardIds = Set.copyOf(plan.rewards().keySet());
      String hiddenReward =
          rewardIds.contains("HIDDEN_BOSS_REWARD")
              ? "HIDDEN_BOSS_REWARD"
              : rewardIds.stream().sorted().findFirst().orElse("R_HIDDEN_SECRET_BOSS");
      return new PlanSummary(
          plan.level(), plan.floors().keySet(), rewardIds, hiddenReward, secretBossNpcIds);
    }

    private static List<String> normalizeNpcIds(List<String> raw) {
      if (raw == null || raw.isEmpty()) {
        return List.of();
      }
      LinkedHashSet<String> cleaned = new LinkedHashSet<>();
      for (String id : raw) {
        if (id != null && !id.isBlank()) {
          cleaned.add(id.trim());
        }
      }
      return List.copyOf(cleaned);
    }
  }

  public record RunContext(
      String runId, int difficulty, int clearedFloor, long clearElapsedSeconds,
      int deathCount, int partySize, boolean hasIntrusionItem) {}

  public record HiddenFloorDecision(
      boolean hiddenTriggered, boolean bonusWave, int targetFloor, int bossType, int specialType,
      int affixLevel, int intrusionType, String hiddenBossNpcId, String hiddenRewardId,
      String triggerReason) {}

  public record RewardGrant(String itemId, int quantity) {
    public RewardGrant {
      if (itemId == null || itemId.isBlank() || quantity < 1) {
        throw new IllegalArgumentException("Invalid hidden boss reward grant");
      }
    }
  }

  public record SettlementResult(
      boolean newlyClaimed, boolean alreadyClaimed, int characterId, String runId, int bossType,
      String rewardTableId, String rewardPayload, long settledAt,
      List<FeatureDb.InventoryChange> inventoryChanges) {
    public SettlementResult {
      inventoryChanges = inventoryChanges == null ? List.of() : List.copyOf(inventoryChanges);
    }

    public int totalGrantedQuantity() {
      return inventoryChanges.stream().mapToInt(FeatureDb.InventoryChange::added).sum();
    }
  }

  public void ensureSchema(Database db) {
    Objects.requireNonNull(db, "db");
    try (Connection conn = db.open()) {
      ensureSchema(conn);
    } catch (SQLException ex) {
      throw new IllegalStateException("Failed to initialize l025_hidden_floor_settlement", ex);
    }
  }

  public static void ensureSchema(Connection conn) throws SQLException {
    Objects.requireNonNull(conn, "conn");
    try (Statement st = conn.createStatement()) {
      st.execute(SETTLEMENT_TABLE_DDL);
    }
  }

  /** Resolves secret-boss NPC IDs validated against SDB Npc/NamedNpc tables. */
  public static List<String> resolveValidatedSecretBossNpcIds(
      Database db, List<String> configuredNpcIds) {
    Objects.requireNonNull(db, "db");
    try (Connection conn = db.open()) {
      boolean hasNpc = TradeModels.tableExists(conn, "Npc");
      boolean hasNamedNpc = TradeModels.tableExists(conn, "NamedNpc");
      if (!hasNpc && !hasNamedNpc) {
        return List.of();
      }
      List<String> candidates = PlanSummary.normalizeNpcIds(configuredNpcIds);
      if (!candidates.isEmpty()) {
        return filterExistingNpcIds(conn, candidates, hasNpc, hasNamedNpc);
      }
      List<String> fromNpc = hasNpc ? queryBossIdsFromTable(conn, "Npc") : List.of();
      if (!fromNpc.isEmpty() || !hasNamedNpc) {
        return fromNpc;
      }
      return queryBossIdsFromTable(conn, "NamedNpc");
    } catch (SQLException ex) {
      throw new IllegalStateException("Failed to validate secret boss NPC IDs against SDB", ex);
    }
  }

  public HiddenFloorDecision evaluate(RunContext ctx, PlanSummary plan) {
    validateEvaluateInputs(ctx, plan);
    int difficulty = ctx.difficulty();
    int floor = ctx.clearedFloor();
    int affixLevel = computeAffixLevel(difficulty, plan.validDifficulties(), floor, ctx.partySize());

    boolean itemSummon = ctx.hasIntrusionItem() && floor >= 15;
    boolean perfGate =
        floor == VANILLA_MAX_FLOOR
            && ctx.clearElapsedSeconds() <= DEFAULT_FAST_CLEAR_SECONDS
            && ctx.deathCount() <= DEFAULT_MAX_DEATHS;

    if (itemSummon || perfGate) {
      if (plan.secretBossNpcIds().isEmpty()) {
        return buildStandardDecision(floor, affixLevel, "SECRET_BOSS_NPC_UNCONFIGURED");
      }
      return buildHiddenDecision(ctx, plan, difficulty, affixLevel, itemSummon);
    }
    String reason = floor == VANILLA_MAX_FLOOR ? "FLOOR20_CONDITION_NOT_MET" : "STANDARD_FLOOR";
    return buildStandardDecision(floor, affixLevel, reason);
  }

  public SettlementResult settleHiddenBossReward(
      Database db, int characterId, String runId, HiddenFloorDecision decision,
      int difficulty, List<RewardGrant> grants) {
    Objects.requireNonNull(db, "db");
    return settleHiddenBossReward(
        new P12WaveStateDao(db), characterId, runId, decision, difficulty, grants);
  }

  public SettlementResult settleHiddenBossReward(
      P12WaveStateDao dao, int characterId, String runId, HiddenFloorDecision decision,
      int difficulty, List<RewardGrant> grants) {
    validateSettlementInputs(dao, characterId, runId, decision, difficulty, grants);
    String payload = serializeGrants(grants);
    long now = System.currentTimeMillis();
    dao.runAtomic(true, conn -> {
      ensureSchema(conn);
      return null;
    });
    return dao.runAtomic(
        true,
        conn -> executeSettlementInTx(
            conn, characterId, runId, difficulty, decision, grants, payload, now));
  }

  public SettlementResult findSettlement(Database db, int characterId, String runId) {
    Objects.requireNonNull(db, "db");
    if (characterId <= 0 || runId == null || runId.isBlank()) {
      return null;
    }
    try (Connection conn = db.open()) {
      return queryExistingInTxn(conn, characterId, runId);
    } catch (SQLException ex) {
      throw new IllegalStateException("Failed to query L025 hidden floor settlement", ex);
    }
  }

  public static int computeAffixLevel(
      int difficulty, Set<Integer> validDifficulties, int floor, int partySize) {
    if (validDifficulties == null || validDifficulties.isEmpty()) {
      throw new IllegalArgumentException("validDifficulties must not be empty");
    }
    if (floor < 1 || floor > VANILLA_MAX_FLOOR) {
      throw new IllegalArgumentException("floor out of range [1..20]: " + floor);
    }
    if (partySize < 1) {
      throw new IllegalArgumentException("partySize must be >= 1: " + partySize);
    }
    int tierOrdinal = resolveTierOrdinal(difficulty, validDifficulties);
    int floorBand = (floor - 1) / 5;
    int partyBonus = partySize >= 3 ? 1 : 0;
    return Math.clamp(tierOrdinal + floorBand + partyBonus, 1, 10);
  }

  private static void validateEvaluateInputs(RunContext ctx, PlanSummary plan) {
    Objects.requireNonNull(ctx, "ctx");
    Objects.requireNonNull(plan, "plan");
    if (ctx.runId() == null || ctx.runId().isBlank()) {
      throw new IllegalArgumentException("runId must not be blank");
    }
    if (!plan.validDifficulties().contains(ctx.difficulty())) {
      throw new IllegalArgumentException("Invalid Chaos Tower difficulty: " + ctx.difficulty());
    }
    if (ctx.clearedFloor() < 1 || ctx.clearedFloor() > VANILLA_MAX_FLOOR) {
      throw new IllegalArgumentException("clearedFloor out of [1..20]: " + ctx.clearedFloor());
    }
    if (ctx.deathCount() < 0) {
      throw new IllegalArgumentException("deathCount must be >= 0: " + ctx.deathCount());
    }
    if (ctx.clearElapsedSeconds() <= 0L) {
      throw new IllegalArgumentException("clearElapsedSeconds must be > 0");
    }
    if (ctx.partySize() < 1) {
      throw new IllegalArgumentException("partySize must be >= 1: " + ctx.partySize());
    }
  }

  private HiddenFloorDecision buildHiddenDecision(
      RunContext ctx, PlanSummary plan, int difficulty, int affixLevel, boolean itemSummon) {
    int variant = deterministicVariant(ctx.runId(), difficulty);
    int bossType = variant == 0 ? BOSS_TYPE_SECRET_ABYSS_LORD : BOSS_TYPE_SECRET_CHRONO_KNIGHT;
    List<String> bossNpcs = plan.secretBossNpcIds();
    String bossNpc = bossNpcs.get(variant % bossNpcs.size());
    int intrusionType = itemSummon ? INTRUSION_TYPE_ITEM_SUMMON : INTRUSION_TYPE_PERFORMANCE_GATE;
    String reason = itemSummon ? "INTRUSION_ITEM_TRIGGER" : "FAST_CLEAN_FLOOR20_TRIGGER";
    String rewardId = resolveHiddenRewardId(plan, difficulty, variant);
    return new HiddenFloorDecision(
        true, true, HIDDEN_BONUS_FLOOR, bossType, SPECIAL_TYPE_HIDDEN_BOSS_ROOM,
        Math.min(10, affixLevel + 1), intrusionType, bossNpc, rewardId, reason);
  }

  private HiddenFloorDecision buildStandardDecision(int floor, int affixLevel, String reason) {
    if (floor == VANILLA_MAX_FLOOR) {
      return new HiddenFloorDecision(
          false, false, floor, BOSS_TYPE_FINAL_OVERLORD, SPECIAL_TYPE_MILESTONE_ELITE,
          affixLevel, INTRUSION_TYPE_NONE, "", "", reason);
    }
    boolean milestone = MILESTONE_BUFF_FLOORS.contains(floor);
    int bossType = milestone ? BOSS_TYPE_FLOOR_GUARDIAN : BOSS_TYPE_NONE;
    int specialType = milestone ? SPECIAL_TYPE_MILESTONE_ELITE : SPECIAL_TYPE_NORMAL;
    return new HiddenFloorDecision(
        false, false, floor, bossType, specialType,
        affixLevel, INTRUSION_TYPE_NONE, "", "", reason);
  }

  private SettlementResult executeSettlementInTx(
      Connection conn, int characterId, String runId, int difficulty,
      HiddenFloorDecision decision, List<RewardGrant> grants, String payload, long now)
      throws SQLException {
    boolean claimed =
        insertSettlementOrIgnore(conn, characterId, runId, difficulty, decision, payload, now);
    if (!claimed) {
      return loadVerifiedReplayInTx(conn, characterId, runId, decision);
    }
    List<FeatureDb.InventoryChange> allChanges = new ArrayList<>();
    for (RewardGrant grant : grants) {
      allChanges.addAll(
          L025RewardGrantHelper.grantInventoryItemStrict(
              conn, characterId, grant.itemId(), grant.quantity()));
    }
    return new SettlementResult(
        true, false, characterId, runId, decision.bossType(),
        decision.hiddenRewardId(), payload, now, allChanges);
  }

  private static SettlementResult loadVerifiedReplayInTx(
      Connection conn, int characterId, String runId, HiddenFloorDecision decision)
      throws SQLException {
    SettlementResult existing = queryExistingInTxn(conn, characterId, runId);
    if (existing == null) {
      throw new SQLException("Expected existing hidden floor settlement row for " + runId);
    }
    if (existing.bossType() != decision.bossType()
        || !existing.rewardTableId().equals(decision.hiddenRewardId())) {
      throw new BusinessRejectionException("Hidden floor settlement identity conflict for " + runId);
    }
    return existing;
  }

  private static boolean insertSettlementOrIgnore(
      Connection conn, int characterId, String runId, int difficulty,
      HiddenFloorDecision decision, String payload, long now) throws SQLException {
    String sql =
        "INSERT OR IGNORE INTO l025_hidden_floor_settlement "
            + "(character_id, run_id, difficulty, boss_type, special_type, affix_level, "
            + "reward_table_id, reward_payload, settled_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setString(2, runId);
      ps.setInt(3, difficulty);
      ps.setInt(4, decision.bossType());
      ps.setInt(5, decision.specialType());
      ps.setInt(6, decision.affixLevel());
      ps.setString(7, decision.hiddenRewardId());
      ps.setString(8, payload);
      ps.setLong(9, now);
      return ps.executeUpdate() == 1;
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
            false, true, characterId, runId,
            rs.getInt(1), rs.getString(2), rs.getString(3), rs.getLong(4), List.of());
      }
    }
  }

  private static void validateSettlementInputs(
      P12WaveStateDao dao, int characterId, String runId,
      HiddenFloorDecision decision, int difficulty, List<RewardGrant> grants) {
    Objects.requireNonNull(dao, "dao");
    Objects.requireNonNull(decision, "decision");
    if (characterId <= 0 || runId == null || runId.isBlank() || difficulty <= 0) {
      throw new IllegalArgumentException("Valid characterId, runId, and difficulty are required");
    }
    if (!decision.hiddenTriggered() || !decision.bonusWave() || decision.hiddenRewardId().isBlank()) {
      throw new IllegalStateException("Hidden floor bonus wave must be triggered before settling");
    }
    if (grants == null || grants.isEmpty()) {
      throw new IllegalArgumentException("Hidden boss reward grants must not be empty");
    }
    for (RewardGrant grant : grants) {
      Objects.requireNonNull(grant, "grant");
    }
  }

  private static int resolveTierOrdinal(int difficulty, Set<Integer> validDifficulties) {
    NavigableSet<Integer> ordered =
        validDifficulties instanceof NavigableSet<Integer> nav
            ? nav
            : new TreeSet<>(validDifficulties);
    int ordinal = 0;
    for (Integer tier : ordered) {
      ordinal++;
      if (tier != null && tier == difficulty) {
        return ordinal;
      }
    }
    throw new IllegalArgumentException("Difficulty not in validDifficulties: " + difficulty);
  }

  private static List<String> filterExistingNpcIds(
      Connection conn, List<String> candidates, boolean hasNpc, boolean hasNamedNpc)
      throws SQLException {
    List<String> valid = new ArrayList<>();
    for (String npcId : candidates) {
      boolean found =
          (hasNpc && queryIdExists(conn, "SELECT 1 FROM Npc WHERE Id = ? LIMIT 1", npcId))
              || (hasNamedNpc
                  && queryIdExists(conn, "SELECT 1 FROM NamedNpc WHERE Id = ? LIMIT 1", npcId));
      if (found) {
        valid.add(npcId);
      }
    }
    return List.copyOf(valid);
  }

  private static boolean queryIdExists(Connection conn, String sql, String id) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, id);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static List<String> queryBossIdsFromTable(Connection conn, String table)
      throws SQLException {
    String sql =
        "SELECT Id FROM " + table
            + " WHERE upper(Rank) = 'BOSS' AND Id IS NOT NULL AND trim(Id) <> '' "
            + "ORDER BY row_id LIMIT 2";
    LinkedHashSet<String> ids = new LinkedHashSet<>();
    try (PreparedStatement ps = conn.prepareStatement(sql);
        ResultSet rs = ps.executeQuery()) {
      while (rs.next()) {
        String id = rs.getString(1);
        if (id != null && !id.isBlank()) {
          ids.add(id.trim());
        }
      }
    }
    return List.copyOf(ids);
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
    String tierSpecific = "HIDDEN_T" + difficulty + "_V" + variant;
    if (plan.configuredRewardIds().contains(tierSpecific)) {
      return tierSpecific;
    }
    if (!plan.defaultHiddenRewardId().isBlank()) {
      return plan.defaultHiddenRewardId();
    }
    return "HIDDEN_BOSS_T" + difficulty + "_V" + variant;
  }

  private static String serializeGrants(List<RewardGrant> grants) {
    return grants.stream().map(g -> g.itemId() + ":" + g.quantity()).collect(Collectors.joining(","));
  }
}
