/* 【模块职责】封装特殊竞速 5 级后继链查询、防环过滤、06:00 CST 日切与状态记录构建。
 * 【上游入口与下游输出】供 L024TimeAttackExpiryScheduler 内部调用，只读访问 SpecialTimeAttackCatalog.Rule。
 * 【线程模型与不变量】构造后规则表与根节点列表不可变；后继链深度上限 5 级且严禁访问已历节点。
 * 【安全修改指南（供人类与轻量 AI 阅读）】调整防环或等级筛选后运行 L024TimeAttackLifecycleTest。
 */

package org.jfzr.expansion.l024;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import org.jfzr.expansion.l024.L024SpecialTimeAttackCodec.ChangeEvent;
import org.jfzr.expansion.l024.L024SpecialTimeAttackStore_PR1065.MissionRecord;
import org.jfzr.expansion.l024.L024SpecialTimeAttackStore_PR1065.Status;
import org.jfzr.feature.DailyGrants;
import org.jfzr.protocol.Packet;
import org.jfzr.world.stage.SpecialTimeAttackCatalog.Rule;

/** Immutable rule-graph resolver for 5-tier successor rotation and cycle protection. */
final class L024TimeAttackRuleRotator {
  static final int MAX_CHAIN_DEPTH = 5;

  private final Map<String, Rule> rules;
  private final List<String> rootRuleIds;

  L024TimeAttackRuleRotator(Map<String, Rule> sourceRules) {
    Objects.requireNonNull(sourceRules, "rules must not be null");
    this.rules = Collections.unmodifiableMap(new LinkedHashMap<>(sourceRules));
    this.rootRuleIds = extractRootRuleIds(this.rules);
  }

  Rule getRule(String ruleId) {
    return rules.get(ruleId);
  }

  Rule requireRule(String ruleId) {
    Rule rule = rules.get(ruleId);
    if (rule == null) {
      throw new IllegalArgumentException("Unknown special time attack ruleId: " + ruleId);
    }
    return rule;
  }

  Rule findEligibleRoot(int roleLevel) {
    for (String rootId : rootRuleIds) {
      Rule candidate = rules.get(rootId);
      if (candidate != null && candidate.condition().eligible(roleLevel)) {
        return candidate;
      }
    }
    return null;
  }

  Rule findEligibleSuccessor(MissionRecord current, int roleLevel) {
    if (current.tierDepth() >= MAX_CHAIN_DEPTH) {
      return null;
    }
    Rule currentRule = rules.get(current.timeAttackId());
    if (currentRule == null) {
      return null;
    }
    for (String candidateId : currentRule.next()) {
      if (isBlockedCandidate(candidateId, current)) {
        continue;
      }
      Rule candidate = rules.get(candidateId);
      if (candidate != null && candidate.condition().eligible(roleLevel)) {
        return candidate;
      }
    }
    return null;
  }

  static MissionRecord buildActiveRecord(
      int characterId,
      String businessDayCst,
      Rule rule,
      long nowMillis,
      int tierDepth,
      List<String> visited) {
    long durationMillis = TimeUnit.HOURS.toMillis(rule.condition().hours());
    long endTimeMs = Math.addExact(nowMillis, durationMillis);
    return new MissionRecord(
        characterId,
        businessDayCst,
        rule.id(),
        0,
        false,
        false,
        Status.ACTIVE,
        nowMillis,
        endTimeMs,
        0L,
        tierDepth,
        visited);
  }

  static Packet encodeChange(MissionRecord record, int changeType) {
    ChangeEvent event =
        new ChangeEvent(
            record.timeAttackId(),
            changeType,
            record.spentFatigue(),
            record.complete(),
            record.rewarded(),
            L024SpecialTimeAttackCodec.toAppleDateTimeMicros(record.endTimeMs()),
            L024SpecialTimeAttackCodec.toAppleDateTimeMicros(record.completedTimeMs()));
    return L024SpecialTimeAttackCodec.encodeOnChange(event);
  }

  static List<String> appendVisited(List<String> visited, String ruleId) {
    List<String> next = new ArrayList<>(visited.size() + 1);
    next.addAll(visited);
    next.add(ruleId);
    return List.copyOf(next);
  }

  static String businessDayCst(long nowMillis) {
    return DailyGrants.businessDay(Instant.ofEpochMilli(nowMillis)).toString();
  }

  private static boolean isBlockedCandidate(String candidateId, MissionRecord current) {
    if (candidateId == null || candidateId.equals(current.timeAttackId())) {
      return true;
    }
    return current.visitedRuleIds().contains(candidateId);
  }

  private static List<String> extractRootRuleIds(Map<String, Rule> ruleMap) {
    List<String> roots = new ArrayList<>();
    for (Rule rule : ruleMap.values()) {
      if (rule.condition().tier() == 1) {
        roots.add(rule.id());
      }
    }
    return List.copyOf(roots);
  }
}
