/* 【模块职责】在 0x90A7(TeleportToVillage) 提交前执行真实村庄白名单、任务状态/前置、过场锁定态互斥与 SQLite 持久化冷却限流校验。
 * 【上游入口与下游输出】由 0x90A7 路由前调用，只读查询 StageInfo/character_stage_license/character_quest/QuestRulesDao 与 L018CutsceneLockManager，持久化冷却键至 p12_progression_state。
 * 【线程模型与不变量】无连接时按 (characterId, questId) 原子更新内存态；有事务连接时以 p12_progression_state 为权威来源，过场锁或校验拒绝绝不写入或消耗额度。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改后运行 python3 server-source/build.py 并执行 org.jfzr.expansion.L018VillageTeleportGuardTest 与 QuestWave4AuxiliaryRegression。
 */

package org.jfzr.expansion.l018;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.data.dao.QuestRulesDao;
import org.jfzr.economy.TradeModels;

/** Authoritative pre-commit guard for {@code 0x90A7} ({@code TeleportToVillage}). */
public final class L018VillageTeleportGuard {
  public static final int DEFAULT_MAX_USES_PER_QUEST = 1;
  public static final long DEFAULT_MIN_COOLDOWN_MS = 3_000L;
  public static final String STATE_KEY_PREFIX = "l018_village_teleport_meta:";

  private static final List<String> EXPLICIT_VILLAGE_TAGS = List.of(
      "TeleportVillage", "TeleportVillageId", "TeleportToVillage",
      "TargetVillage", "DestinationVillage", "AllowedVillage", "TeleportVillages", "AllowedVillages");
  private static final List<String> NESTED_VILLAGE_FIELDS =
      List.of("VillageId", "TargetVillage", "DestinationVillage", "Id");
  private static final L018CutsceneLockManager DEFAULT_LOCK_MANAGER = new L018CutsceneLockManager();
  private static final L018VillageTeleportGuard SHARED = new L018VillageTeleportGuard();

  public enum RejectReason {
    NONE, INVALID_REQUEST, QUEST_RULE_NOT_FOUND, QUEST_NOT_ACTIVE, PREREQUISITE_NOT_MET,
    TELEPORT_NOT_CONFIGURED, UNAUTHORIZED_VILLAGE, CUTSCENE_LOCKED, REPLAY_LIMIT_EXCEEDED, COOLDOWN_ACTIVE
  }

  public enum ReplayMode { IDEMPOTENT_SAME_TARGET, STRICT_COOLDOWN }

  public record Policy(int maxUsesPerQuest, long minCooldownMs, ReplayMode replayMode) {
    public static final Policy DEFAULT =
        new Policy(DEFAULT_MAX_USES_PER_QUEST, DEFAULT_MIN_COOLDOWN_MS, ReplayMode.IDEMPOTENT_SAME_TARGET);

    public Policy(int maxUsesPerQuest, long minCooldownMs) {
      this(maxUsesPerQuest, minCooldownMs, ReplayMode.STRICT_COOLDOWN);
    }

    public Policy {
      if (maxUsesPerQuest < 1 || minCooldownMs < 0L) {
        throw new IllegalArgumentException("maxUsesPerQuest must be >= 1 and minCooldownMs >= 0");
      }
      Objects.requireNonNull(replayMode, "replayMode");
    }
  }

  public record Decision(boolean allowed, RejectReason reason, String detail, int usedCount, int maxUses) {
    public static Decision allow(int usedCount, int maxUses) { return new Decision(true, RejectReason.NONE, "ok", usedCount, maxUses); }
    public static Decision reject(RejectReason reason, String detail, int usedCount, int maxUses) { return new Decision(false, reason, detail, usedCount, maxUses); }
  }

  private record TeleportKey(int characterId, String questId) {}
  private record UsageState(int usedCount, long lastTeleportAtMs, String lastVillage) {}
  private record QuotaEvaluation(Decision decision, UsageState nextState, boolean dirty) {}
  private record VillageResolution(String targetVillage, Decision rejection) {}

  private final L018CutsceneLockManager cutsceneLockManager;
  private final Policy defaultPolicy;
  private final ConcurrentHashMap<TeleportKey, UsageState> usageByQuest = new ConcurrentHashMap<>();

  public L018VillageTeleportGuard() { this(DEFAULT_LOCK_MANAGER, Policy.DEFAULT); }

  public L018VillageTeleportGuard(L018CutsceneLockManager cutsceneLockManager, Policy policy) {
    this.cutsceneLockManager = Objects.requireNonNull(cutsceneLockManager, "cutsceneLockManager");
    this.defaultPolicy = Objects.requireNonNull(policy, "policy");
  }

  public static L018VillageTeleportGuard shared() { return SHARED; }
  public static String metaStateKey(String questId) { return STATE_KEY_PREFIX + questId.trim(); }
  public L018CutsceneLockManager cutsceneLockManager() { return cutsceneLockManager; }

  public void requireAllowed(Connection conn, int characterId, String questId, String villageId, long nowMs) throws SQLException {
    requireDecision(verifyAndConsume(conn, characterId, questId, villageId, nowMs));
  }

  public void requireAllowed(QuestRulesDao.Rule rule, int characterId, String villageId, long nowMs) {
    requireDecision(verifyAndConsume(rule, characterId, villageId, nowMs));
  }

  private static void requireDecision(Decision decision) {
    if (!decision.allowed()) {
      throw new BusinessRejectionException(decision.detail());
    }
  }

  public Decision verifyAndConsume(Connection conn, int characterId, String questId, String villageId, long nowMs)
      throws SQLException {
    if (conn == null || questId == null || questId.isBlank()) {
      return Decision.reject(RejectReason.INVALID_REQUEST, "invalid connection or questId", 0, defaultPolicy.maxUsesPerQuest());
    }
    return verifyAndConsumeInternal(conn, loadRuleReadOnly(conn, questId.trim()), characterId, villageId, nowMs);
  }

  public Decision verifyAndConsume(QuestRulesDao rulesDao, int characterId, String questId, String villageId, long nowMs) {
    if (rulesDao == null || questId == null || questId.isBlank()) {
      return Decision.reject(RejectReason.INVALID_REQUEST, "invalid rulesDao or questId", 0, defaultPolicy.maxUsesPerQuest());
    }
    return verifyAndConsume(rulesDao.find(questId.trim()), characterId, villageId, nowMs);
  }

  public Decision verifyAndConsume(QuestRulesDao.Rule rule, int characterId, String villageId, long nowMs) {
    try {
      return verifyAndConsumeInternal(null, rule, characterId, villageId, nowMs);
    } catch (SQLException unexpected) {
      throw new IllegalStateException("unexpected SQL error without connection", unexpected);
    }
  }

  public static Set<String> extractAuthorizedVillages(QuestRulesDao.Rule rule) {
    if (rule == null || rule.root() == null) {
      return Set.of();
    }
    Set<String> explicit = extractExplicitVillages(rule);
    return explicit.isEmpty() ? extractQuestStageIds(rule) : explicit;
  }

  public void resetQuestLifecycle(int characterId, String questId) {
    if (characterId > 0 && questId != null && !questId.isBlank()) {
      usageByQuest.remove(new TeleportKey(characterId, questId.trim()));
    }
  }

  public void resetQuestLifecycle(Connection conn, int characterId, String questId) throws SQLException {
    resetQuestLifecycle(characterId, questId);
    if (conn != null && characterId > 0 && questId != null && !questId.isBlank()
        && TradeModels.tableExists(conn, "p12_progression_state")) {
      try (PreparedStatement ps = conn.prepareStatement(
          "DELETE FROM p12_progression_state WHERE character_id=? AND state_key=?")) {
        ps.setInt(1, characterId);
        ps.setString(2, metaStateKey(questId));
        ps.executeUpdate();
      }
    }
  }

  public void clearCharacter(int characterId) {
    if (characterId > 0) {
      usageByQuest.keySet().removeIf(key -> key.characterId() == characterId);
    }
  }

  public int currentUsedCount(int characterId, String questId) {
    UsageState state = (characterId > 0 && questId != null && !questId.isBlank())
        ? usageByQuest.get(new TeleportKey(characterId, questId.trim())) : null;
    return state == null ? 0 : state.usedCount();
  }

  public int currentUsedCount(Connection conn, int characterId, String questId) throws SQLException {
    if (characterId <= 0 || questId == null || questId.isBlank()) {
      return 0;
    }
    if (conn != null && TradeModels.tableExists(conn, "p12_progression_state")) {
      UsageState persisted = loadPersistedUsage(conn, characterId, questId.trim());
      return persisted == null ? 0 : persisted.usedCount();
    }
    return currentUsedCount(characterId, questId);
  }

  private Decision verifyAndConsumeInternal(
      Connection conn, QuestRulesDao.Rule rule, int characterId, String villageId, long nowMs)
      throws SQLException {
    int baseMax = defaultPolicy.maxUsesPerQuest();
    if (characterId <= 0 || (villageId != null && villageId.chars().anyMatch(Character::isISOControl))) {
      return Decision.reject(RejectReason.INVALID_REQUEST, "invalid characterId or villageId", 0, baseMax);
    }
    if (rule == null || rule.id() == null || rule.id().isBlank() || rule.root() == null) {
      return Decision.reject(RejectReason.QUEST_RULE_NOT_FOUND, "quest rule not found for teleport", 0, baseMax);
    }
    Policy policy = resolveEffectivePolicy(rule);
    Decision questRejection = verifyQuestStateAndPrereqs(conn, characterId, rule, policy);
    if (questRejection != null) {
      return questRejection;
    }
    String requested = villageId == null ? "" : villageId.trim();
    VillageResolution resolved = resolveAndVerifyVillage(conn, characterId, rule, requested, policy);
    if (resolved.rejection() != null) {
      return resolved.rejection();
    }
    if (isCutsceneLocked(characterId, nowMs)) {
      int used = currentUsedCount(conn, characterId, rule.id());
      return Decision.reject(RejectReason.CUTSCENE_LOCKED, "village teleport blocked during cutscene lock", used, policy.maxUsesPerQuest());
    }
    return consumeQuota(conn, characterId, rule.id().trim(), resolved.targetVillage(), nowMs, policy);
  }

  private boolean isCutsceneLocked(int characterId, long nowMs) {
    Optional<L018CutsceneLockManager.CutsceneLock> lock = cutsceneLockManager.currentLock(characterId);
    return lock.isPresent() && nowMs < lock.get().hardDeadlineMs();
  }

  private Decision verifyQuestStateAndPrereqs(
      Connection conn, int characterId, QuestRulesDao.Rule rule, Policy policy) throws SQLException {
    if (conn == null) {
      return null;
    }
    if (TradeModels.tableExists(conn, "character_quest")
        && !exists(conn, "SELECT 1 FROM character_quest WHERE character_id=? AND quest_id=? AND state IN ('ACCEPTED','COMPLETABLE') LIMIT 1", characterId, rule.id())) {
      return Decision.reject(RejectReason.QUEST_NOT_ACTIVE, "quest not active for village teleport: " + rule.id(), 0, policy.maxUsesPerQuest());
    }
    String missing = findUnmetPrerequisite(conn, characterId, rule.accept());
    if (missing != null) {
      return Decision.reject(RejectReason.PREREQUISITE_NOT_MET, "quest prerequisite not met: " + missing, 0, policy.maxUsesPerQuest());
    }
    return null;
  }

  private VillageResolution resolveAndVerifyVillage(
      Connection conn, int characterId, QuestRulesDao.Rule rule, String requested, Policy policy)
      throws SQLException {
    Set<String> explicit = extractExplicitVillages(rule);
    if (!explicit.isEmpty()) {
      return verifyWhitelist(rule.id(), explicit, requested, policy);
    }
    if (conn == null) {
      Set<String> stageIds = extractQuestStageIds(rule);
      if (requested.isEmpty()) {
        return new VillageResolution(stageIds.isEmpty() ? "" : stageIds.iterator().next(), null);
      }
      return stageIds.isEmpty()
          ? rejectVillage(RejectReason.TELEPORT_NOT_CONFIGURED, "quest does not authorize village teleport: " + rule.id(), policy)
          : verifyWhitelist(rule.id(), stageIds, requested, policy);
    }
    return verifyDatabaseVillages(conn, characterId, rule, requested, policy);
  }

  private static VillageResolution verifyWhitelist(
      String questId, Set<String> allowed, String requested, Policy policy) {
    if (requested.isEmpty()) {
      return new VillageResolution(allowed.iterator().next(), null);
    }
    return allowed.contains(requested)
        ? new VillageResolution(requested, null)
        : rejectVillage(RejectReason.UNAUTHORIZED_VILLAGE, "village not authorized for quest " + questId + ": " + requested, policy);
  }

  private static VillageResolution verifyDatabaseVillages(
      Connection conn, int characterId, QuestRulesDao.Rule rule, String requested, Policy policy)
      throws SQLException {
    Set<String> allVillages = TradeModels.tableExists(conn, "StageInfo")
        ? queryStringSet(conn, "SELECT Id FROM StageInfo WHERE UPPER(TRIM(COALESCE(StageType,'')))='VILLAGE' ORDER BY row_id", null)
        : Set.of();
    boolean hasLicenses = TradeModels.tableExists(conn, "character_stage_license");
    Set<String> unlocked = hasLicenses
        ? queryStringSet(conn, "SELECT DISTINCT stage_id FROM character_stage_license WHERE character_id=?", characterId)
        : allVillages;
    Set<String> questVillages = intersectIfNonEmpty(extractQuestStageIds(rule), allVillages);
    Set<String> unlockedVillages = intersectIfNonEmpty(unlocked, allVillages);
    if (requested.isEmpty()) {
      return resolveDefaultVillage(conn, characterId, rule.id(), allVillages, questVillages, unlockedVillages, policy);
    }
    if ((!allVillages.isEmpty() && !allVillages.contains(requested))
        || (!questVillages.isEmpty() && !questVillages.contains(requested))
        || (hasLicenses && !unlockedVillages.contains(requested))) {
      return rejectVillage(RejectReason.UNAUTHORIZED_VILLAGE, "village not authorized for quest " + rule.id() + ": " + requested, policy);
    }
    if (allVillages.isEmpty() && questVillages.isEmpty() && !hasLicenses) {
      return rejectVillage(RejectReason.TELEPORT_NOT_CONFIGURED, "no village catalog or quest binding for " + rule.id(), policy);
    }
    return new VillageResolution(requested, null);
  }

  private static VillageResolution resolveDefaultVillage(
      Connection conn, int characterId, String questId, Set<String> allVillages,
      Set<String> questVillages, Set<String> unlockedVillages, Policy policy) throws SQLException {
    if (!questVillages.isEmpty()) {
      return new VillageResolution(questVillages.iterator().next(), null);
    }
    if (TradeModels.tableExists(conn, "character_progress")) {
      Set<String> cur = queryStringSet(conn, "SELECT current_village FROM character_progress WHERE character_id=? LIMIT 1", characterId);
      if (!cur.isEmpty() && (allVillages.isEmpty() || allVillages.contains(cur.iterator().next()))) {
        return new VillageResolution(cur.iterator().next(), null);
      }
    }
    if (!unlockedVillages.isEmpty()) {
      return new VillageResolution(unlockedVillages.iterator().next(), null);
    }
    return allVillages.isEmpty()
        ? new VillageResolution("", null)
        : rejectVillage(RejectReason.UNAUTHORIZED_VILLAGE, "no unlocked village available for quest " + questId, policy);
  }

  private static VillageResolution rejectVillage(RejectReason reason, String detail, Policy policy) {
    return new VillageResolution("", Decision.reject(reason, detail, 0, policy.maxUsesPerQuest()));
  }

  private Decision consumeQuota(
      Connection conn, int characterId, String questId, String targetVillage, long nowMs, Policy policy)
      throws SQLException {
    if (conn != null && TradeModels.tableExists(conn, "p12_progression_state")) {
      QuotaEvaluation eval = evaluateUsageTransition(loadPersistedUsage(conn, characterId, questId), targetVillage, nowMs, policy);
      if (eval.decision().allowed() && eval.dirty()) {
        savePersistedUsage(conn, characterId, questId, eval.nextState());
      }
      if (eval.decision().allowed()) {
        usageByQuest.put(new TeleportKey(characterId, questId), eval.nextState());
      }
      return eval.decision();
    }
    Decision[] outcome = new Decision[1];
    usageByQuest.compute(new TeleportKey(characterId, questId), (ignored, previous) -> {
      QuotaEvaluation eval = evaluateUsageTransition(previous, targetVillage, nowMs, policy);
      outcome[0] = eval.decision();
      return eval.nextState();
    });
    return outcome[0];
  }

  private static QuotaEvaluation evaluateUsageTransition(
      UsageState previous, String targetVillage, long nowMs, Policy policy) {
    int maxUses = policy.maxUsesPerQuest();
    if (previous == null) {
      return new QuotaEvaluation(Decision.allow(1, maxUses), new UsageState(1, nowMs, targetVillage), true);
    }
    boolean sameTarget = Objects.equals(previous.lastVillage(), targetVillage);
    boolean withinCooldown = policy.minCooldownMs() > 0L
        && (nowMs < previous.lastTeleportAtMs() || nowMs - previous.lastTeleportAtMs() < policy.minCooldownMs());
    if (policy.replayMode() == ReplayMode.IDEMPOTENT_SAME_TARGET
        && sameTarget && (withinCooldown || previous.usedCount() >= maxUses)) {
      return new QuotaEvaluation(Decision.allow(previous.usedCount(), maxUses), previous, false);
    }
    if (previous.usedCount() >= maxUses) {
      return new QuotaEvaluation(Decision.reject(RejectReason.REPLAY_LIMIT_EXCEEDED, "village teleport replay limit reached for quest", previous.usedCount(), maxUses), previous, false);
    }
    if (withinCooldown) {
      return new QuotaEvaluation(Decision.reject(RejectReason.COOLDOWN_ACTIVE, "village teleport cooldown active", previous.usedCount(), maxUses), previous, false);
    }
    int next = previous.usedCount() + 1;
    return new QuotaEvaluation(Decision.allow(next, maxUses), new UsageState(next, nowMs, targetVillage), true);
  }

  private static UsageState loadPersistedUsage(Connection conn, int characterId, String questId) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT state_value FROM p12_progression_state WHERE character_id=? AND state_key=? LIMIT 1")) {
      ps.setInt(1, characterId);
      ps.setString(2, metaStateKey(questId));
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? parseUsageMetadata(rs.getString(1)) : null;
      }
    }
  }

  private static void savePersistedUsage(Connection conn, int characterId, String questId, UsageState state)
      throws SQLException {
    String sql = "INSERT INTO p12_progression_state(character_id,state_key,state_value,level_value,updated_at) "
        + "VALUES(?,?,?,?,?) ON CONFLICT(character_id,state_key) DO UPDATE SET "
        + "state_value=excluded.state_value, level_value=excluded.level_value, updated_at=excluded.updated_at";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setString(2, metaStateKey(questId));
      ps.setString(3, state.lastTeleportAtMs() + "|" + state.usedCount() + "|" + state.lastVillage());
      ps.setInt(4, state.usedCount());
      ps.setLong(5, state.lastTeleportAtMs());
      ps.executeUpdate();
    }
  }

  private static UsageState parseUsageMetadata(String raw) {
    String[] parts = raw == null || raw.isBlank() ? new String[0] : raw.split("\\|", 3);
    long lastAt = parts.length >= 2 ? parseLongMin(parts[0], 0L) : -1L;
    long count = parts.length >= 2 ? parseLongMin(parts[1], 1L) : -1L;
    if (lastAt < 0L || count < 1L || count > Integer.MAX_VALUE) {
      return null;
    }
    return new UsageState((int) count, lastAt, parts.length == 3 ? parts[2].trim() : "");
  }

  private Policy resolveEffectivePolicy(QuestRulesDao.Rule rule) {
    long ruleMax = parseLongMin(rule.root().value("TeleportMaxCount"), 1L);
    long ruleCooldown = parseLongMin(rule.root().value("TeleportCooldownMs"), 0L);
    int maxUses = ruleMax > 0L && ruleMax <= Integer.MAX_VALUE ? (int) ruleMax : defaultPolicy.maxUsesPerQuest();
    long cooldownMs = ruleCooldown >= 0L ? ruleCooldown : defaultPolicy.minCooldownMs();
    return new Policy(maxUses, cooldownMs, defaultPolicy.replayMode());
  }

  private static QuestRulesDao.Rule loadRuleReadOnly(Connection conn, String questId) throws SQLException {
    try {
      return QuestRulesDao.find(conn, questId);
    } catch (SQLException sqlEx) {
      throw sqlEx;
    } catch (Exception ex) {
      throw new BusinessRejectionException("invalid quest definition xml: " + questId);
    }
  }

  private static String findUnmetPrerequisite(Connection conn, int characterId, QuestRulesDao.Value accept)
      throws SQLException {
    for (String prior : accept.child("PrecedingQuests").strings()) {
      if (!isQuestCompleted(conn, characterId, prior)) {
        return prior;
      }
    }
    List<String> anyPrior = accept.child("PrecedingQuestsTypeOr").strings();
    if (anyPrior.isEmpty()) {
      return null;
    }
    for (String id : anyPrior) {
      if (isQuestCompleted(conn, characterId, id)) {
        return null;
      }
    }
    return String.join("|", anyPrior);
  }

  private static boolean isQuestCompleted(Connection conn, int characterId, String questId) throws SQLException {
    if (TradeModels.tableExists(conn, "character_quest_history")
        && exists(conn, "SELECT 1 FROM character_quest_history WHERE character_id=? AND quest_id=? LIMIT 1", characterId, questId)) {
      return true;
    }
    return TradeModels.tableExists(conn, "character_quest")
        && exists(conn, "SELECT 1 FROM character_quest WHERE character_id=? AND quest_id=? AND state='COMPLETED' LIMIT 1", characterId, questId);
  }

  private static Set<String> queryStringSet(Connection conn, String sql, Integer characterId) throws SQLException {
    LinkedHashSet<String> out = new LinkedHashSet<>();
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      if (characterId != null) {
        ps.setInt(1, characterId);
      }
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          String v = rs.getString(1);
          if (v != null && !v.isBlank()) {
            out.add(v.trim());
          }
        }
      }
    }
    return out;
  }

  private static Set<String> extractExplicitVillages(QuestRulesDao.Rule rule) {
    LinkedHashSet<String> out = new LinkedHashSet<>();
    for (QuestRulesDao.Value scope : List.of(
        rule.root(), rule.accept(), rule.complete(), rule.reward("ACCEPT"), rule.reward("COMPLETE"))) {
      if (scope != null && !scope.empty()) {
        EXPLICIT_VILLAGE_TAGS.forEach(tag -> collectFromNode(scope.child(tag), out));
      }
    }
    return Collections.unmodifiableSet(out);
  }

  private static void collectFromNode(QuestRulesDao.Value node, Set<String> out) {
    if (node == null || node.empty()) {
      return;
    }
    addSplitTokens(node.text(), out);
    node.strings().forEach(item -> addSplitTokens(item, out));
    node.pairs().values().forEach(val -> addSplitTokens(val, out));
    node.children().forEach(child -> NESTED_VILLAGE_FIELDS.forEach(f -> addSplitTokens(child.value(f), out)));
  }

  private static Set<String> extractQuestStageIds(QuestRulesDao.Rule rule) {
    LinkedHashSet<String> stages = new LinkedHashSet<>();
    rule.root().child("StageIds").strings().forEach(item -> addSplitTokens(item, stages));
    addSplitTokens(rule.root().value("StageIds"), stages);
    return Collections.unmodifiableSet(stages);
  }

  private static Set<String> intersectIfNonEmpty(Set<String> primary, Set<String> filter) {
    if (filter.isEmpty()) {
      return primary;
    }
    LinkedHashSet<String> result = new LinkedHashSet<>(primary);
    result.retainAll(filter);
    return result;
  }

  private static boolean exists(Connection conn, String sql, int characterId, String questId) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setString(2, questId);
      try (ResultSet rs = ps.executeQuery()) { return rs.next(); }
    }
  }

  private static void addSplitTokens(String raw, Set<String> out) {
    if (raw != null && !raw.isBlank()) {
      for (String token : raw.split("[,|;]")) {
        if (!token.isBlank()) { out.add(token.trim()); }
      }
    }
  }

  private static long parseLongMin(String raw, long min) {
    if (raw == null || raw.isBlank()) { return -1L; }
    try {
      long value = Long.parseLong(raw.trim());
      return value >= min ? value : -1L;
    } catch (NumberFormatException invalid) {
      return -1L;
    }
  }
}
