// 【模块职责】提供 L010 每日待办规则资格判定、进度匹配与确定性任务池重抽算法。
// 【上游入口与下游输出】L010DailyTodoResetService 调用本类过滤候选池并按确定性种子重抽未领任务。
// 【线程模型与不变量】无状态纯算法与只读规则判定；同一 (owner, period, resetIndex) 产出确定性结果。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更资格或重抽逻辑后运行 L010DailyTodoWorkflowTest 核对重抽与进度。

package org.jfzr.expansion.l010;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.zip.CRC32;
import org.jfzr.feature.DailyGrants;
import org.jfzr.feature.DailyMissionRules;

/** Stateless eligibility predicates and deterministic daily-mission pool drawer. */
final class L010DailyTodoPool {
  private L010DailyTodoPool() {}

  static List<DailyMissionRules.Rule> eligibleDailyCandidates(
      Connection connection,
      DailyMissionRules rules,
      long owner,
      int level,
      LocalDate day,
      String period)
      throws SQLException {
    var pool = new ArrayList<DailyMissionRules.Rule>();
    for (var rule : rules.rules().values()) {
      if (rule.period() != DailyMissionRules.Period.DAY || isPointRule(rule)) {
        continue;
      }
      if (!L010DailyTodoStore.isClaimed(connection, owner, rule.id(), period)
          && isEligible(connection, owner, rule, level, day)) {
        pool.add(rule);
      }
    }
    pool.sort(Comparator.comparing(DailyMissionRules.Rule::id));
    return pool;
  }

  static List<DailyMissionRules.Rule> drawDeterministic(
      List<DailyMissionRules.Rule> candidates,
      Set<String> previousUnclaimed,
      int slotCount,
      long owner,
      String period,
      int resetIndex) {
    int targetCount =
        slotCount > 0 ? Math.min(slotCount, candidates.size()) : candidates.size();
    var fresh = new ArrayList<DailyMissionRules.Rule>();
    var fallback = new ArrayList<DailyMissionRules.Rule>();
    for (var rule : candidates) {
      if (previousUnclaimed.contains(rule.id())) {
        fallback.add(rule);
      } else {
        fresh.add(rule);
      }
    }
    var rng = new Random(deterministicSeed(owner, period, resetIndex));
    Collections.shuffle(fresh, rng);
    Collections.shuffle(fallback, rng);
    var drawn = new ArrayList<DailyMissionRules.Rule>(targetCount);
    appendUpTo(drawn, fresh, targetCount);
    appendUpTo(drawn, fallback, targetCount);
    return drawn;
  }

  private static void appendUpTo(
      List<DailyMissionRules.Rule> target, List<DailyMissionRules.Rule> source, int limit) {
    for (var rule : source) {
      if (target.size() >= limit) {
        return;
      }
      target.add(rule);
    }
  }

  private static long deterministicSeed(long owner, String period, int resetIndex) {
    var crc = new CRC32();
    crc.update((owner + "|" + period + "|" + resetIndex).getBytes(StandardCharsets.UTF_8));
    return crc.getValue() ^ (owner * 0x9E3779B97F4A7C15L) ^ (resetIndex * 31L);
  }

  static List<DailyMissionRules.Rule> collectProgressRules(
      Connection connection,
      DailyMissionRules rules,
      long owner,
      int level,
      DailyMissionRules.Event kind,
      String subject,
      Instant now,
      LocalDate day)
      throws SQLException {
    var eligible = new ArrayList<DailyMissionRules.Rule>();
    for (var rule : rules.rules().values()) {
      if (rule.event() != kind
          || !(rule.targets().containsKey("*") || rule.targets().containsKey(subject))) {
        continue;
      }
      String period = periodKey(day, rule);
      if (L010DailyTodoStore.isUnclaimed(connection, owner, rule.id(), period)) {
        eligible.add(rule);
        continue;
      }
      if (isPeriodicActivatable(rule)
          && !L010DailyTodoStore.isClaimed(connection, owner, rule.id(), period)
          && isEligible(connection, owner, rule, level, day)) {
        L010DailyTodoStore.insertActive(connection, owner, rule.id(), period, now);
        eligible.add(rule);
      }
    }
    return eligible;
  }

  static boolean isComplete(
      Connection connection,
      long owner,
      DailyMissionRules.Rule rule,
      String period,
      int level,
      LocalDate day)
      throws SQLException {
    if (rule.event() == null) {
      return level >= rule.completeLevel() && level <= rule.completeMaxLevel();
    }
    if (isPointRule(rule)) {
      int required = rule.targets().getOrDefault("*", Integer.MAX_VALUE);
      int[] pts = L010DailyTodoStore.rawPoints(connection, owner, day);
      int actual = rule.event() == DailyMissionRules.Event.WEEK_POINT ? pts[1] : pts[0];
      return actual >= required;
    }
    return L010DailyTodoStore.remainingTargets(connection, owner, rule.id(), period, rule)
        .containsValue(0);
  }

  static boolean isEligible(
      Connection connection, long owner, DailyMissionRules.Rule rule, int level, LocalDate day)
      throws SQLException {
    boolean levelAndDay =
        level >= rule.minLevel()
            && level <= rule.maxLevel()
            && (rule.days().isEmpty() || rule.days().contains(day.getDayOfWeek()));
    if (!levelAndDay) {
      return false;
    }
    return rule.prerequisite().isBlank()
        || L010DailyTodoStore.completionExists(connection, owner, rule.prerequisite());
  }

  static boolean isPointRule(DailyMissionRules.Rule rule) {
    return rule.event() == DailyMissionRules.Event.DAY_POINT
        || rule.event() == DailyMissionRules.Event.WEEK_POINT;
  }

  static boolean isPeriodicActivatable(DailyMissionRules.Rule rule) {
    return (rule.period() == DailyMissionRules.Period.DAY
            || rule.period() == DailyMissionRules.Period.WEEK)
        && !isPointRule(rule);
  }

  static String periodKey(LocalDate day, DailyMissionRules.Rule rule) {
    return switch (rule.period()) {
      case ONCE -> "ONCE";
      case DAY -> day.toString();
      case WEEK -> "W:" + DailyGrants.businessWeek(day);
    };
  }
}
