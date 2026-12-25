// 【模块职责】读取原版结算规则、会员条件和独立于掉落边界的取值范围。
// 【上游入口与下游输出】同一原版业务接口读取原有 SQLite 表；不改变表结构、返回码或客户端协议。
// 【线程模型与不变量】沿用每次调用的数据库连接和事务边界，不能越过角色与账号归属。
// 【安全修改指南（供人类与轻量 AI 阅读）】改结算或查询同时检查成功、拒绝和回滚路径，不使用真实存档。
package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.jfzr.feature.FeaturePackets;

final class StageSettlementRules {
  static StageSettlementDao.Reward specific(StageSettlementDao owner,
      Connection connection, String specificKey, int specificIndex, int inputSpecificIndex)
      throws Exception {
    StageSettlementDao.Reward currentReward;
    try (PreparedStatement findItemInfo =
        connection.prepareStatement(
            "SELECT row_id,Grade,ItemLevel FROM ItemInfo WHERE Id=? ORDER BY row_id LIMIT 1")) {
      findItemInfo.setString(1, specificKey);

      try (ResultSet rows = findItemInfo.executeQuery()) {
        if (!rows.next()) {
          throw new IllegalArgumentException("Unknown specific stage reward" + specificKey);
        }

        currentReward =
            new StageSettlementDao.Reward(
                "ITEM",
                specificKey,
                specificIndex,
                0L,
                Objects.requireNonNullElse(rows.getString(2), ""),
                rows.getInt(3),
                rows.getLong(1),
                inputSpecificIndex,
                null,
                Map.of());
      }
    }

    return currentReward;
  }

  static QuestRulesDao.Value rule(
      Connection connection, String ruleKey, String inputRuleKey, String localRuleKey)
      throws Exception {
    QuestRulesDao.Value currentValue =
        optionalRule(connection, ruleKey, inputRuleKey, localRuleKey);
    if (currentValue == null) {
      throw new IllegalArgumentException(
          "No canonical stage clear reward rule for "
              + ruleKey
              + "/"
              + inputRuleKey
              + "/"
              + localRuleKey);
    } else {
      return currentValue;
    }
  }

  static QuestRulesDao.Value optionalRule(
      Connection connection,
      String optionalRuleKey,
      String inputOptionalRuleKey,
      String localOptionalRuleKey)
      throws Exception {
    QuestRulesDao.Value currentValue;
    try (PreparedStatement findStageSettlementRule =
        connection.prepareStatement(
            "SELECT definition_xml FROM stage_settlement_rule WHERE rule_id=? AND difficulty=? AND clear_rank=?")) {
      findStageSettlementRule.setString(1, optionalRuleKey);
      findStageSettlementRule.setString(2, inputOptionalRuleKey);
      findStageSettlementRule.setString(3, localOptionalRuleKey);

      try (ResultSet rows = findStageSettlementRule.executeQuery()) {
        currentValue = rows.next() ? QuestRulesDao.parse(rows.getString(1)) : null;
      }
    }

    return currentValue;
  }

  static String policy(Connection connection, String policyKey) throws Exception {
    String text;
    try (PreparedStatement findStageSettlementPolicy =
        connection.prepareStatement("SELECT value FROM stage_settlement_policy WHERE key=?")) {
      findStageSettlementPolicy.setString(1, policyKey);

      try (ResultSet rows = findStageSettlementPolicy.executeQuery()) {
        if (!rows.next()) {
          throw new IllegalStateException("Missing settlement policy: " + policyKey);
        }

        text = rows.getString(1);
      }
    }

    return text;
  }

  static boolean member(StageSettlementDao owner, Connection connection, long memberId) throws Exception {
    boolean enabled;
    try (PreparedStatement findGameCharacter =
        connection.prepareStatement(
            "SELECT v.membership_expire,ch.account_id FROM game_character ch LEFT JOIN account_vip v ON v.account_id=ch.account_id WHERE ch.id=?")) {
      findGameCharacter.setLong(1, memberId);

      try (ResultSet rows = findGameCharacter.executeQuery()) {
        if (!rows.next()) {
          throw new IllegalArgumentException("Unknown settlement owner");
        }

        LocalDateTime localDateTime =
            FeaturePackets.parseExpire(
                org.jfzr.balance.SoloQuality.effectiveMembership(
                    connection, owner.db.solo(), rows.getLong(2), rows.getString(1)));
        enabled = localDateTime != null && localDateTime.isAfter(LocalDateTime.now());
      }
    }

    return enabled;
  }

  static int choose(StageSettlementDao owner, List<Double> entries) {
    double currentAmount = 0.0;

    for (double localAmount : entries) {
      if (!Double.isFinite(localAmount) || localAmount < 0.0) {
        throw new IllegalArgumentException("Invalid clear-drop weight");
      }

      currentAmount += localAmount;
    }

    if (currentAmount <= 0.0) {
      throw new IllegalArgumentException("Empty clear-drop distribution");
    } else {
      double amount2 = owner.random.nextDouble() * currentAmount;

      for (int currentIndex = 0; currentIndex < entries.size(); currentIndex++) {
        amount2 -= entries.get(currentIndex);
        if (amount2 < 0.0) {
          return currentIndex;
        }
      }

      return entries.size() - 1;
    }
  }

  static long between(StageSettlementDao owner, String betweenKey) {
    int[] currentRange = range(betweenKey);
    return owner.random.nextLong((long) currentRange[0], (long) currentRange[1] + 1L);
  }

  static int[] range(String rangeKey) {
    if (rangeKey != null && !rangeKey.isBlank()) {
      String[] parts = rangeKey.replace("(", "").replace(")", "").split(",");
      if (parts.length == 1) {
        int currentNumber = (int) RewardInputs.number(parts[0], 0.0);
        if (currentNumber < 0) {
          throw new IllegalArgumentException("Invalid clear-drop range");
        }
        return new int[] {currentNumber, currentNumber};
      } else if (parts.length != 2) {
        throw new IllegalArgumentException("Invalid clear-drop range");
      } else {
        int localNumber = (int) RewardInputs.number(parts[0], 0.0);
        int number2 = (int) RewardInputs.number(parts[1], 0.0);
        if (localNumber >= 0 && number2 >= localNumber) {
          return new int[] {localNumber, number2};
        } else {
          throw new IllegalArgumentException("Invalid clear-drop range");
        }
      }
    } else {
      throw new IllegalArgumentException("Missing clear-drop range");
    }
  }

  static QuestRulesDao.Value selectVipSettlementRule(
      Connection connection,
      String currentText,
      String localPrepareKey,
      String prepareKey2,
      QuestRulesDao.Value localValue,
      String inputPrepareKey,
      String localText)
      throws Exception {
    QuestRulesDao.Value value2 =
        optionalRule(connection, currentText, localPrepareKey, prepareKey2);
    if (value2 != null) {
      localValue = value2;
    } else {
      if (!policy(connection, "missing_vip_rule").equals("BASE_RULE")) {
        throw new IllegalArgumentException("Missing VIP clear rule: " + currentText);
      }

      StageSettlementDao.log.warn(
          "[stage-reward] missing VIP clear rule {} for {}, drawing independent base reward from {}",
          new Object[] {currentText, inputPrepareKey, localText});
    }
    return localValue;
  }
}
