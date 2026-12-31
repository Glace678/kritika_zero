/* 【模块职责】在 0x90A7(TeleportToVillage) 提交前执行任务授权村庄白名单、过场锁定态互斥与重放限流三道权威校验。
 * 【上游入口与下游输出】由 0x90A7 路由前调用，只读查询 QuestRulesDao.Rule 与 L018CutsceneLockManager_PR883，输出放行判定或拒绝异常。
 * 【线程模型与不变量】按 (characterId, questId) 使用 ConcurrentHashMap.compute 原子扣减额度；未配置传送目标或校验失败严格 fail-closed 且不消耗额度。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改后运行 python3 server-source/build.py 并执行 org.jfzr.expansion.L018VillageTeleportGuardTest。
 */

package org.jfzr.expansion.l018;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.data.dao.QuestRulesDao;

/**
 * Authoritative pre-commit guard for {@code 0x90A7} ({@code TeleportToVillage}) enforcing:
 * (1) quest-authorized village whitelist, (2) cutscene-lock mutual exclusion, and (3) per-quest
 * replay and cooldown rate limiting.
 */
public final class L018VillageTeleportGuard {
  public static final int DEFAULT_MAX_USES_PER_QUEST = 1;
  public static final long DEFAULT_MIN_COOLDOWN_MS = 0L;

  private static final List<String> SINGLE_VILLAGE_TAGS =
      List.of(
          "TeleportVillage",
          "TeleportVillageId",
          "TeleportToVillage",
          "VillageTeleport",
          "TargetVillage",
          "TargetVillageId",
          "DestinationVillage",
          "AllowedVillage");

  private static final List<String> LIST_VILLAGE_TAGS =
      List.of(
          "TeleportVillages",
          "AllowedVillages",
          "VillageTeleports",
          "TeleportDestinations");

  private static final List<String> NESTED_VILLAGE_FIELD_TAGS =
      List.of("VillageId", "TargetVillage", "DestinationVillage", "Id");

  private static final L018VillageTeleportGuard SHARED = new L018VillageTeleportGuard();

  public enum RejectReason {
    NONE,
    INVALID_REQUEST,
    QUEST_RULE_NOT_FOUND,
    TELEPORT_NOT_CONFIGURED,
    UNAUTHORIZED_VILLAGE,
    CUTSCENE_LOCKED,
    REPLAY_LIMIT_EXCEEDED,
    COOLDOWN_ACTIVE
  }

  public record Policy(int maxUsesPerQuest, long minCooldownMs) {
    public static final Policy DEFAULT =
        new Policy(DEFAULT_MAX_USES_PER_QUEST, DEFAULT_MIN_COOLDOWN_MS);

    public Policy {
      if (maxUsesPerQuest < 1) {
        throw new IllegalArgumentException("maxUsesPerQuest must be >= 1");
      }
      if (minCooldownMs < 0L) {
        throw new IllegalArgumentException("minCooldownMs must be >= 0");
      }
    }
  }

  public record Decision(
      boolean allowed, RejectReason reason, String detail, int usedCount, int maxUses) {
    public static Decision allow(int usedCount, int maxUses) {
      return new Decision(true, RejectReason.NONE, "ok", usedCount, maxUses);
    }

    public static Decision reject(RejectReason reason, String detail, int usedCount, int maxUses) {
      return new Decision(false, reason, detail, usedCount, maxUses);
    }
  }

  private record TeleportKey(int characterId, String questId) {}

  private record UsageState(int usedCount, long lastTeleportAtMs) {}

  private final L018CutsceneLockManager_PR883 cutsceneLockManager;
  private final Policy defaultPolicy;
  private final ConcurrentHashMap<TeleportKey, UsageState> usageByQuest =
      new ConcurrentHashMap<>();

  public L018VillageTeleportGuard() {
    this(L018CutsceneLockManager_PR883.shared(), Policy.DEFAULT);
  }

  public L018VillageTeleportGuard(L018CutsceneLockManager_PR883 cutsceneLockManager, Policy policy) {
    this.cutsceneLockManager = Objects.requireNonNull(cutsceneLockManager, "cutsceneLockManager");
    this.defaultPolicy = Objects.requireNonNull(policy, "policy");
  }

  public static L018VillageTeleportGuard shared() {
    return SHARED;
  }

  public void requireAllowed(
      Connection conn, int characterId, String questId, String villageId, long nowMs)
      throws SQLException {
    Decision decision = verifyAndConsume(conn, characterId, questId, villageId, nowMs);
    if (!decision.allowed()) {
      throw new BusinessRejectionException(decision.detail());
    }
  }

  public void requireAllowed(
      QuestRulesDao.Rule rule, int characterId, String villageId, long nowMs) {
    Decision decision = verifyAndConsume(rule, characterId, villageId, nowMs);
    if (!decision.allowed()) {
      throw new BusinessRejectionException(decision.detail());
    }
  }

  public Decision verifyAndConsume(
      Connection conn, int characterId, String questId, String villageId, long nowMs)
      throws SQLException {
    if (conn == null || questId == null || questId.isBlank()) {
      return Decision.reject(
          RejectReason.INVALID_REQUEST, "invalid connection or questId", 0, defaultPolicy.maxUsesPerQuest());
    }
    QuestRulesDao.Rule rule = loadRuleReadOnly(conn, questId.trim());
    return verifyAndConsume(rule, characterId, villageId, nowMs);
  }

  public Decision verifyAndConsume(
      QuestRulesDao rulesDao, int characterId, String questId, String villageId, long nowMs) {
    if (rulesDao == null || questId == null || questId.isBlank()) {
      return Decision.reject(
          RejectReason.INVALID_REQUEST, "invalid rulesDao or questId", 0, defaultPolicy.maxUsesPerQuest());
    }
    QuestRulesDao.Rule rule = rulesDao.find(questId.trim());
    return verifyAndConsume(rule, characterId, villageId, nowMs);
  }

  public Decision verifyAndConsume(
      QuestRulesDao.Rule rule, int characterId, String villageId, long nowMs) {
    int baseMax = defaultPolicy.maxUsesPerQuest();
    if (characterId <= 0 || villageId == null || villageId.isBlank()) {
      return Decision.reject(
          RejectReason.INVALID_REQUEST, "characterId and villageId are required", 0, baseMax);
    }
    if (rule == null || rule.id() == null || rule.id().isBlank() || rule.root() == null) {
      return Decision.reject(
          RejectReason.QUEST_RULE_NOT_FOUND, "quest rule not found for teleport", 0, baseMax);
    }
    Policy effectivePolicy = resolveEffectivePolicy(rule);
    Set<String> authorizedVillages = extractAuthorizedVillages(rule);
    if (authorizedVillages.isEmpty()) {
      return Decision.reject(
          RejectReason.TELEPORT_NOT_CONFIGURED,
          "quest does not authorize village teleport: " + rule.id(),
          0,
          effectivePolicy.maxUsesPerQuest());
    }
    String targetVillage = villageId.trim();
    if (!authorizedVillages.contains(targetVillage)) {
      return Decision.reject(
          RejectReason.UNAUTHORIZED_VILLAGE,
          "village not authorized for quest " + rule.id() + ": " + targetVillage,
          0,
          effectivePolicy.maxUsesPerQuest());
    }
    if (cutsceneLockManager.isCharacterLocked(characterId, nowMs)) {
      return Decision.reject(
          RejectReason.CUTSCENE_LOCKED,
          "village teleport blocked during cutscene lock",
          currentUsedCount(characterId, rule.id()),
          effectivePolicy.maxUsesPerQuest());
    }
    return consumeQuotaAtomic(characterId, rule.id(), nowMs, effectivePolicy);
  }

  public static Set<String> extractAuthorizedVillages(QuestRulesDao.Rule rule) {
    if (rule == null || rule.root() == null) {
      return Set.of();
    }
    LinkedHashSet<String> villages = new LinkedHashSet<>();
    List<QuestRulesDao.Value> scopes =
        List.of(
            rule.root(),
            rule.accept(),
            rule.complete(),
            rule.reward("ACCEPT"),
            rule.reward("COMPLETE"));
    for (QuestRulesDao.Value scope : scopes) {
      collectVillagesFromScope(scope, villages);
    }
    return Collections.unmodifiableSet(villages);
  }

  public void resetQuestLifecycle(int characterId, String questId) {
    if (characterId > 0 && questId != null && !questId.isBlank()) {
      usageByQuest.remove(new TeleportKey(characterId, questId.trim()));
    }
  }

  public void clearCharacter(int characterId) {
    if (characterId > 0) {
      usageByQuest.keySet().removeIf(key -> key.characterId() == characterId);
    }
  }

  public int currentUsedCount(int characterId, String questId) {
    if (characterId <= 0 || questId == null || questId.isBlank()) {
      return 0;
    }
    UsageState state = usageByQuest.get(new TeleportKey(characterId, questId.trim()));
    return state == null ? 0 : state.usedCount();
  }

  private Decision consumeQuotaAtomic(
      int characterId, String questId, long nowMs, Policy policy) {
    TeleportKey key = new TeleportKey(characterId, questId.trim());
    Decision[] outcome = new Decision[1];
    usageByQuest.compute(
        key,
        (ignored, previous) -> evaluateUsageTransition(previous, nowMs, policy, outcome));
    return outcome[0];
  }

  private static UsageState evaluateUsageTransition(
      UsageState previous, long nowMs, Policy policy, Decision[] outcome) {
    if (previous == null) {
      outcome[0] = Decision.allow(1, policy.maxUsesPerQuest());
      return new UsageState(1, nowMs);
    }
    if (previous.usedCount() >= policy.maxUsesPerQuest()) {
      outcome[0] =
          Decision.reject(
              RejectReason.REPLAY_LIMIT_EXCEEDED,
              "village teleport replay limit reached for quest",
              previous.usedCount(),
              policy.maxUsesPerQuest());
      return previous;
    }
    long elapsed = nowMs - previous.lastTeleportAtMs();
    if (policy.minCooldownMs() > 0L && (nowMs < previous.lastTeleportAtMs() || elapsed < policy.minCooldownMs())) {
      outcome[0] =
          Decision.reject(
              RejectReason.COOLDOWN_ACTIVE,
              "village teleport cooldown active",
              previous.usedCount(),
              policy.maxUsesPerQuest());
      return previous;
    }
    int nextCount = previous.usedCount() + 1;
    outcome[0] = Decision.allow(nextCount, policy.maxUsesPerQuest());
    return new UsageState(nextCount, nowMs);
  }

  private Policy resolveEffectivePolicy(QuestRulesDao.Rule rule) {
    int maxUses = defaultPolicy.maxUsesPerQuest();
    long cooldownMs = defaultPolicy.minCooldownMs();
    int ruleMax = parsePositiveInt(rule.root().value("TeleportMaxCount"));
    if (ruleMax > 0) {
      maxUses = ruleMax;
    }
    long ruleCooldown = parseNonNegativeLong(rule.root().value("TeleportCooldownMs"));
    if (ruleCooldown >= 0L) {
      cooldownMs = ruleCooldown;
    }
    return new Policy(maxUses, cooldownMs);
  }

  private static QuestRulesDao.Rule loadRuleReadOnly(Connection conn, String questId)
      throws SQLException {
    try {
      return QuestRulesDao.find(conn, questId);
    } catch (SQLException sqlEx) {
      throw sqlEx;
    } catch (Exception ex) {
      throw new BusinessRejectionException("invalid quest definition xml: " + questId);
    }
  }

  private static void collectVillagesFromScope(
      QuestRulesDao.Value scope, Set<String> out) {
    if (scope == null || scope.empty()) {
      return;
    }
    for (String tag : SINGLE_VILLAGE_TAGS) {
      collectFromVillageNode(scope.child(tag), out);
    }
    for (String tag : LIST_VILLAGE_TAGS) {
      collectFromVillageNode(scope.child(tag), out);
    }
  }

  private static void collectFromVillageNode(QuestRulesDao.Value node, Set<String> out) {
    if (node == null || node.empty()) {
      return;
    }
    addSplitTokens(node.text(), out);
    for (String item : node.strings()) {
      addSplitTokens(item, out);
    }
    for (Map.Entry<String, String> pair : node.pairs().entrySet()) {
      addSplitTokens(pair.getValue(), out);
    }
    for (QuestRulesDao.Value child : node.children()) {
      collectNestedVillageFields(child, out);
    }
  }

  private static void collectNestedVillageFields(QuestRulesDao.Value child, Set<String> out) {
    for (String fieldTag : NESTED_VILLAGE_FIELD_TAGS) {
      addSplitTokens(child.value(fieldTag), out);
    }
  }

  private static void addSplitTokens(String raw, Set<String> out) {
    if (raw == null || raw.isBlank()) {
      return;
    }
    for (String token : raw.split("[,|;]")) {
      String trimmed = token.trim();
      if (!trimmed.isEmpty()) {
        out.add(trimmed);
      }
    }
  }

  private static int parsePositiveInt(String raw) {
    if (raw == null || raw.isBlank()) {
      return -1;
    }
    try {
      int value = Integer.parseInt(raw.trim());
      return value > 0 ? value : -1;
    } catch (NumberFormatException ignored) {
      return -1;
    }
  }

  private static long parseNonNegativeLong(String raw) {
    if (raw == null || raw.isBlank()) {
      return -1L;
    }
    try {
      long value = Long.parseLong(raw.trim());
      return value >= 0L ? value : -1L;
    } catch (NumberFormatException ignored) {
      return -1L;
    }
  }
}
