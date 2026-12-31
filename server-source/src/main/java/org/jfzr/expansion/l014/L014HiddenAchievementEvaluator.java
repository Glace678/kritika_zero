// 【模块职责】接收服务端权威副本结算、图鉴变更与活动窗口事件，判定隐藏成就并驱动原子发奖与帧生成。
// 【上游入口与下游输出】上游为副本权威结算/图鉴/活动调度入口；下游调用 L014HiddenAchievementLedger 落库及 L014TitleSubGroupNotifier 出帧。
// 【线程模型与不变量】无共享可变状态，线程安全；严禁消费客户端自报战斗指标或调用方时间戳，纪念活动窗口与到期计算强制以服务端权威 Clock 为准。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整事件边界或校验规则后运行 L014HiddenAchievementConcurrencyTest 与 L014HiddenAchievementAndSubGroupTest。

package org.jfzr.expansion.l014;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import org.jfzr.data.Database;
import org.jfzr.expansion.l014.L014HiddenAchievementCatalog.ConditionKind;
import org.jfzr.expansion.l014.L014HiddenAchievementCatalog.HiddenAchievementRule;
import org.jfzr.expansion.l014.L014HiddenAchievementLedger.ClaimCommitResult;
import org.jfzr.expansion.l014.L014HiddenAchievementLedger.GmGrantAudit;
import org.jfzr.expansion.l014.L014HiddenAchievementLedger.SubGroupStepGrant;
import org.jfzr.protocol.Packet;

public final class L014HiddenAchievementEvaluator {

  public record AuthoritativeStageClearEvent(
      long characterId,
      String stageId,
      String difficulty,
      float clearTimeSec,
      int hitCount,
      int deathCount,
      int maxCombo,
      int partySize,
      long occurredAtEpochSec) {
    public AuthoritativeStageClearEvent(
        long characterId,
        String stageId,
        String difficulty,
        float clearTimeSec,
        int hitCount,
        int deathCount,
        int maxCombo,
        int partySize) {
      this(
          characterId,
          stageId,
          difficulty,
          clearTimeSec,
          hitCount,
          deathCount,
          maxCombo,
          partySize,
          Instant.now().getEpochSecond());
    }
  }

  public record AuthoritativeCodexChangeEvent(
      long characterId,
      String codexCategoryId,
      int collectedCount,
      int totalRequired,
      long occurredAtEpochSec) {
    public AuthoritativeCodexChangeEvent(
        long characterId, String codexCategoryId, int collectedCount, int totalRequired) {
      this(
          characterId,
          codexCategoryId,
          collectedCount,
          totalRequired,
          Instant.now().getEpochSecond());
    }
  }

  public record AuthoritativeMemorialEvent(
      long characterId,
      String eventId,
      String titleId,
      long occurredAtEpochSec,
      GmGrantAudit gmAudit) {}

  public record EvaluationOutcome(
      boolean committed,
      boolean inventoryFullRollback,
      List<String> newlyGrantedTitles,
      List<SubGroupStepGrant> newlyGrantedSteps,
      List<String> completedSubGroups,
      List<Packet> postCommitFrames) {
    public static EvaluationOutcome rejected() {
      return new EvaluationOutcome(false, false, List.of(), List.of(), List.of(), List.of());
    }
  }

  private final L014HiddenAchievementCatalog catalog;
  private final Clock clock;

  public L014HiddenAchievementEvaluator() {
    this(L014HiddenAchievementCatalog.loadDefault(), Clock.systemUTC());
  }

  public L014HiddenAchievementEvaluator(L014HiddenAchievementCatalog catalog) {
    this(catalog, Clock.systemUTC());
  }

  public L014HiddenAchievementEvaluator(Clock clock) {
    this(L014HiddenAchievementCatalog.loadDefault(), clock);
  }

  public L014HiddenAchievementEvaluator(L014HiddenAchievementCatalog catalog, Clock clock) {
    this.catalog = Objects.requireNonNull(catalog, "catalog");
    this.clock = Objects.requireNonNull(clock, "clock");
  }

  public L014HiddenAchievementCatalog catalog() {
    return catalog;
  }

  public Clock clock() {
    return clock;
  }

  public EvaluationOutcome onAuthoritativeStageClear(
      Database db, AuthoritativeStageClearEvent event) throws Exception {
    if (!isValidStageClearEvent(db, event)) {
      return EvaluationOutcome.rejected();
    }
    List<HiddenAchievementRule> matched = new ArrayList<>();
    for (HiddenAchievementRule rule : catalog.rules()) {
      if (matchesStageClearRule(rule, event)) {
        matched.add(rule);
      }
    }
    long authoritativeNowSec = clock.instant().getEpochSecond();
    return commitAndNotify(db, event.characterId(), matched, authoritativeNowSec, null);
  }

  public EvaluationOutcome onAuthoritativeCodexChange(
      Database db, AuthoritativeCodexChangeEvent event) throws Exception {
    if (!isValidCodexEvent(db, event)) {
      return EvaluationOutcome.rejected();
    }
    List<HiddenAchievementRule> matched = new ArrayList<>();
    for (HiddenAchievementRule rule : catalog.rulesByKind(ConditionKind.CODEX_FULL_COLLECTION)) {
      if (matchesCodexRule(rule, event)) {
        matched.add(rule);
      }
    }
    long authoritativeNowSec = clock.instant().getEpochSecond();
    return commitAndNotify(db, event.characterId(), matched, authoritativeNowSec, null);
  }

  public EvaluationOutcome onAuthoritativeMemorialEvent(
      Database db, AuthoritativeMemorialEvent event) throws Exception {
    if (!isValidMemorialEvent(db, event)) {
      return EvaluationOutcome.rejected();
    }
    long authoritativeNowSec = clock.instant().getEpochSecond();
    List<HiddenAchievementRule> matched = new ArrayList<>();
    for (HiddenAchievementRule rule : catalog.rulesByKind(ConditionKind.MEMORIAL_EVENT_WINDOW)) {
      if (matchesMemorialRule(rule, event, authoritativeNowSec)) {
        matched.add(rule);
      }
    }
    return commitAndNotify(
        db, event.characterId(), matched, authoritativeNowSec, event.gmAudit());
  }

  private EvaluationOutcome commitAndNotify(
      Database db,
      long characterId,
      List<HiddenAchievementRule> matched,
      long nowEpochSec,
      GmGrantAudit gmAudit)
      throws Exception {
    if (matched.isEmpty()) {
      return EvaluationOutcome.rejected();
    }
    ClaimCommitResult commitResult =
        L014HiddenAchievementLedger.claimRulesAtomically(
            db, catalog, characterId, matched, nowEpochSec, gmAudit);
    List<Packet> frames = L014TitleSubGroupNotifier.buildPostCommitFrames(commitResult);
    return new EvaluationOutcome(
        commitResult.committed(),
        commitResult.inventoryFullRollback(),
        commitResult.newlyGrantedTitles(),
        commitResult.newlyGrantedSteps(),
        commitResult.completedSubGroups(),
        frames);
  }

  private static boolean isValidStageClearEvent(Database db, AuthoritativeStageClearEvent event) {
    if (db == null || event == null || event.characterId() <= 0L) {
      return false;
    }
    if (event.stageId() == null || event.stageId().isBlank()) {
      return false;
    }
    if (event.difficulty() == null || event.difficulty().isBlank()) {
      return false;
    }
    if (!Float.isFinite(event.clearTimeSec()) || event.clearTimeSec() < 0.0f) {
      return false;
    }
    return event.hitCount() >= 0
        && event.deathCount() >= 0
        && event.maxCombo() >= 0
        && event.partySize() > 0;
  }

  private static boolean matchesStageClearRule(
      HiddenAchievementRule rule, AuthoritativeStageClearEvent event) {
    if (rule.conditionKind() == ConditionKind.NO_HIT_SOLO_BOSS) {
      return matchesNoHitSoloBoss(rule, event);
    }
    if (rule.conditionKind() == ConditionKind.COMBO_THOUSAND) {
      return event.maxCombo() >= rule.minCombo()
          && rule.matchesStage(event.stageId())
          && rule.matchesDifficulty(event.difficulty());
    }
    return false;
  }

  private static boolean matchesNoHitSoloBoss(
      HiddenAchievementRule rule, AuthoritativeStageClearEvent event) {
    if (!rule.matchesStage(event.stageId()) || !rule.matchesDifficulty(event.difficulty())) {
      return false;
    }
    if (rule.maxClearTimeSec() > 0.0f && event.clearTimeSec() > rule.maxClearTimeSec()) {
      return false;
    }
    return event.hitCount() <= rule.maxHitCount()
        && event.deathCount() <= rule.maxDeathCount()
        && event.partySize() <= rule.maxPartySize();
  }

  private static boolean isValidCodexEvent(Database db, AuthoritativeCodexChangeEvent event) {
    if (db == null || event == null || event.characterId() <= 0L) {
      return false;
    }
    if (event.codexCategoryId() == null || event.codexCategoryId().isBlank()) {
      return false;
    }
    return event.totalRequired() > 0 && event.collectedCount() >= event.totalRequired();
  }

  private static boolean matchesCodexRule(
      HiddenAchievementRule rule, AuthoritativeCodexChangeEvent event) {
    if (rule.codexCategoryId() == null || rule.codexCategoryId().isBlank()) {
      return false;
    }
    return rule.codexCategoryId().equalsIgnoreCase(event.codexCategoryId().trim());
  }

  private static boolean isValidMemorialEvent(Database db, AuthoritativeMemorialEvent event) {
    if (db == null || event == null || event.characterId() <= 0L) {
      return false;
    }
    if (event.eventId() == null || event.eventId().isBlank()) {
      return false;
    }
    return event.titleId() != null && !event.titleId().isBlank();
  }

  private static boolean matchesMemorialRule(
      HiddenAchievementRule rule, AuthoritativeMemorialEvent event, long authoritativeNowSec) {
    if (!rule.eventId().equalsIgnoreCase(event.eventId().trim())) {
      return false;
    }
    if (!rule.titleId().equalsIgnoreCase(event.titleId().trim())) {
      return false;
    }
    boolean withinWindow =
        rule.windowStartEpochSec() > 0L
            && rule.windowEndEpochSec() >= rule.windowStartEpochSec()
            && authoritativeNowSec >= rule.windowStartEpochSec()
            && authoritativeNowSec <= rule.windowEndEpochSec();
    if (withinWindow) {
      return true;
    }
    return event.gmAudit() != null && event.gmAudit().isValid();
  }
}
