/* 【模块职责】对特殊竞速隐藏词缀 Buff 执行白名单、等级上限与互斥组并发上限校验，并在事务内落库。
 * 【上游入口与下游输出】L024SpecialTimeAttackService 在领奖事务内调用；读写独占表 l024_exploration_buff_state。
 * 【线程模型与不变量】策略表构造后不可变；所有写入使用调用方事务连接，任何违例抛出异常触发整事务回滚。
 * 【安全修改指南（供人类与轻量 AI 阅读）】调整白名单或互斥组上限后运行 L024SpecialTimeAttackTest 回归护栏。
 */

package org.jfzr.expansion.l024;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.world.stage.SpecialTimeAttackCatalog.Award;
import org.jfzr.world.stage.SpecialTimeAttackCatalog.Rule;

/**
 * Whitelist and mutex-group guardrail for hidden-affix exploration buffs granted by
 * {@link org.jfzr.world.stage.SpecialTimeAttackCatalog.Rule#buffs()}.
 */
public final class L024ExplorationBuffGate {
  public static final int DEFAULT_MAX_ACTIVE_PER_GROUP = 1;
  public static final int DEFAULT_MAX_TOTAL_ACTIVE = 4;
  public static final long DEFAULT_BUFF_DURATION_MS = TimeUnit.HOURS.toMillis(1);

  private static final String SCHEMA_DDL = """
      CREATE TABLE IF NOT EXISTS l024_exploration_buff_state (
        character_id INTEGER NOT NULL,
        buff_id TEXT NOT NULL,
        mutex_group TEXT NOT NULL,
        buff_level INTEGER NOT NULL,
        source_rule_id TEXT NOT NULL,
        applied_time_ms INTEGER NOT NULL,
        expire_time_ms INTEGER NOT NULL,
        PRIMARY KEY (character_id, buff_id))
      """;

  private static final String COUNT_ACTIVE_IN_GROUP_SQL = """
      SELECT COUNT(*) FROM l024_exploration_buff_state
      WHERE character_id = ? AND mutex_group = ? AND buff_id <> ? AND expire_time_ms > ?
      """;

  private static final String COUNT_ACTIVE_TOTAL_SQL = """
      SELECT COUNT(*) FROM l024_exploration_buff_state
      WHERE character_id = ? AND buff_id <> ? AND expire_time_ms > ?
      """;

  private static final String UPSERT_BUFF_SQL = """
      INSERT INTO l024_exploration_buff_state (
        character_id, buff_id, mutex_group, buff_level, source_rule_id, applied_time_ms, expire_time_ms)
      VALUES (?, ?, ?, ?, ?, ?, ?)
      ON CONFLICT(character_id, buff_id) DO UPDATE SET
        mutex_group = excluded.mutex_group,
        buff_level = excluded.buff_level,
        source_rule_id = excluded.source_rule_id,
        applied_time_ms = excluded.applied_time_ms,
        expire_time_ms = excluded.expire_time_ms
      """;

  private static final String SELECT_ACTIVE_SQL = """
      SELECT buff_id, mutex_group, buff_level, source_rule_id, applied_time_ms, expire_time_ms
      FROM l024_exploration_buff_state
      WHERE character_id = ? AND expire_time_ms > ?
      ORDER BY applied_time_ms ASC, buff_id ASC
      """;

  /** Whitelisted buff policy entry defining its mutex group, max level, and duration. */
  public record BuffPolicy(String buffId, String mutexGroup, int maxLevel, long durationMs) {
    public BuffPolicy {
      if (buffId == null || buffId.isBlank()) {
        throw new IllegalArgumentException("buffId is required");
      }
      if (mutexGroup == null || mutexGroup.isBlank()) {
        throw new IllegalArgumentException("mutexGroup is required");
      }
      if (maxLevel < 1 || durationMs <= 0L) {
        throw new IllegalArgumentException("maxLevel must be >= 1 and durationMs > 0");
      }
      buffId = buffId.strip();
      mutexGroup = mutexGroup.strip();
    }
  }

  /** Persisted active hidden-affix buff snapshot for a character. */
  public record AppliedBuff(
      int characterId,
      String buffId,
      String mutexGroup,
      int buffLevel,
      String sourceRuleId,
      long appliedTimeMs,
      long expireTimeMs) {}

  private final Map<String, BuffPolicy> whitelist;
  private final int maxActivePerGroup;
  private final int maxTotalActive;

  public L024ExplorationBuffGate(
      Map<String, BuffPolicy> whitelist, int maxActivePerGroup, int maxTotalActive) {
    if (whitelist == null) {
      throw new IllegalArgumentException("whitelist is required");
    }
    if (maxActivePerGroup < 1 || maxTotalActive < maxActivePerGroup) {
      throw new IllegalArgumentException("invalid mutex-group or total buff cap");
    }
    this.whitelist = Collections.unmodifiableMap(new LinkedHashMap<>(whitelist));
    this.maxActivePerGroup = maxActivePerGroup;
    this.maxTotalActive = maxTotalActive;
  }

  /** Builds a whitelist gate from authoritative catalog rules using rule groups as mutex groups. */
  public static L024ExplorationBuffGate fromRules(Map<String, Rule> rules) {
    return fromRules(rules, DEFAULT_MAX_ACTIVE_PER_GROUP, DEFAULT_MAX_TOTAL_ACTIVE);
  }

  /** Builds a whitelist gate from authoritative catalog rules with explicit group and total caps. */
  public static L024ExplorationBuffGate fromRules(
      Map<String, Rule> rules, int maxActivePerGroup, int maxTotalActive) {
    Map<String, BuffPolicy> policies = new LinkedHashMap<>();
    if (rules != null) {
      for (Rule rule : rules.values()) {
        String group = rule.group().isBlank() ? "default_time_attack" : rule.group().strip();
        long durationMs = TimeUnit.HOURS.toMillis(rule.condition().hours());
        for (Award buff : rule.buffs()) {
          BuffPolicy existing = policies.get(buff.id());
          int maxLevel = existing == null ? buff.count() : Math.max(existing.maxLevel(), buff.count());
          long dur = existing == null ? durationMs : Math.max(existing.durationMs(), durationMs);
          policies.put(buff.id(), new BuffPolicy(buff.id(), group, maxLevel, dur));
        }
      }
    }
    return new L024ExplorationBuffGate(policies, maxActivePerGroup, maxTotalActive);
  }

  public static void ensureSchema(Connection connection) throws SQLException {
    try (Statement statement = connection.createStatement()) {
      statement.execute(SCHEMA_DDL);
    }
  }

  public boolean isWhitelisted(String buffId) {
    return buffId != null && whitelist.containsKey(buffId.strip());
  }

  public int maxActivePerGroup() {
    return maxActivePerGroup;
  }

  public int maxTotalActive() {
    return maxTotalActive;
  }

  /**
   * Validates and applies all reward buffs inside the caller's SQLite transaction.
   * Rejects any non-whitelisted buff, over-level buff, or mutex-group/total cap breach.
   */
  public List<AppliedBuff> applyAwardsInTx(
      Connection connection, int characterId, String sourceRuleId, List<Award> awards, long nowMs)
      throws SQLException {
    if (awards == null || awards.isEmpty()) {
      return List.of();
    }
    List<AppliedBuff> applied = new ArrayList<>(awards.size());
    for (Award award : awards) {
      BuffPolicy policy = requireValidPolicy(award);
      enforceCapsInTx(connection, characterId, policy, nowMs);
      long expireMs = Math.addExact(nowMs, policy.durationMs());
      upsertBuffInTx(connection, characterId, policy, award.count(), sourceRuleId, nowMs, expireMs);
      applied.add(
          new AppliedBuff(
              characterId,
              policy.buffId(),
              policy.mutexGroup(),
              award.count(),
              sourceRuleId,
              nowMs,
              expireMs));
    }
    return List.copyOf(applied);
  }

  /** Queries currently active (non-expired) exploration buffs for a character. */
  public List<AppliedBuff> listActiveBuffs(Connection connection, int characterId, long nowMs)
      throws SQLException {
    List<AppliedBuff> active = new ArrayList<>();
    try (PreparedStatement statement = connection.prepareStatement(SELECT_ACTIVE_SQL)) {
      statement.setInt(1, characterId);
      statement.setLong(2, nowMs);
      try (ResultSet rows = statement.executeQuery()) {
        while (rows.next()) {
          active.add(
              new AppliedBuff(
                  characterId,
                  rows.getString(1),
                  rows.getString(2),
                  rows.getInt(3),
                  rows.getString(4),
                  rows.getLong(5),
                  rows.getLong(6)));
        }
      }
    }
    return List.copyOf(active);
  }

  private BuffPolicy requireValidPolicy(Award award) {
    if (award == null || award.id() == null || award.id().isBlank()) {
      throw new BusinessRejectionException("invalid exploration buff award");
    }
    BuffPolicy policy = whitelist.get(award.id().strip());
    if (policy == null) {
      throw new BusinessRejectionException("exploration buff not whitelisted: " + award.id());
    }
    if (award.count() < 1 || award.count() > policy.maxLevel()) {
      throw new BusinessRejectionException(
          "exploration buff level exceeds cap: " + award.id() + " lv=" + award.count());
    }
    return policy;
  }

  private void enforceCapsInTx(
      Connection connection, int characterId, BuffPolicy policy, long nowMs) throws SQLException {
    int groupCount =
        countActive(connection, COUNT_ACTIVE_IN_GROUP_SQL, characterId, policy.mutexGroup(), policy.buffId(), nowMs);
    if (groupCount >= maxActivePerGroup) {
      throw new BusinessRejectionException(
          "exploration buff mutex group cap reached: " + policy.mutexGroup());
    }
    int totalCount = countActiveTotal(connection, characterId, policy.buffId(), nowMs);
    if (totalCount >= maxTotalActive) {
      throw new BusinessRejectionException("exploration buff total active cap reached");
    }
  }

  private static int countActive(
      Connection connection, String sql, int characterId, String mutexGroup, String buffId, long nowMs)
      throws SQLException {
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setInt(1, characterId);
      statement.setString(2, mutexGroup);
      statement.setString(3, buffId);
      statement.setLong(4, nowMs);
      try (ResultSet rows = statement.executeQuery()) {
        return rows.next() ? rows.getInt(1) : 0;
      }
    }
  }

  private static int countActiveTotal(
      Connection connection, int characterId, String buffId, long nowMs) throws SQLException {
    try (PreparedStatement statement = connection.prepareStatement(COUNT_ACTIVE_TOTAL_SQL)) {
      statement.setInt(1, characterId);
      statement.setString(2, buffId);
      statement.setLong(3, nowMs);
      try (ResultSet rows = statement.executeQuery()) {
        return rows.next() ? rows.getInt(1) : 0;
      }
    }
  }

  private static void upsertBuffInTx(
      Connection connection,
      int characterId,
      BuffPolicy policy,
      int buffLevel,
      String sourceRuleId,
      long nowMs,
      long expireMs)
      throws SQLException {
    try (PreparedStatement statement = connection.prepareStatement(UPSERT_BUFF_SQL)) {
      statement.setInt(1, characterId);
      statement.setString(2, policy.buffId());
      statement.setString(3, policy.mutexGroup());
      statement.setInt(4, buffLevel);
      statement.setString(5, sourceRuleId == null ? "" : sourceRuleId);
      statement.setLong(6, nowMs);
      statement.setLong(7, expireMs);
      if (statement.executeUpdate() != 1) {
        throw new SQLException("Failed to upsert l024_exploration_buff_state");
      }
    }
  }
}
