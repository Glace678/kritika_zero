// 【模块职责】核实礼包内容并扣除其声明的金币与钥匙。
// 【上游入口与下游输出】由消耗品事务交入已锁定背包槽、角色及规则。
// 【线程模型与不变量】沿用同一事务，不在计算阶段发奖或另行提交。
// 【安全修改指南（供人类与轻量 AI 阅读）】检查保留原数量、条件不足和重复申请的落盘行为。
package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map.Entry;
import java.util.Map;
import org.jfzr.data.dao.ConsumableUseDao.Outcome;
import org.jfzr.data.dao.ConsumableUseDao.SelectionIssue;
import org.jfzr.data.dao.PackageRewards.PackagePlan;
import org.jfzr.feature.FeatureDb;
import static org.jfzr.data.dao.ConsumableUseDao.reject;
import static org.jfzr.data.dao.PackageRewards.packageItems;

final class PackageClaims {
  private PackageClaims() {}

  static ConsumableUseDao.Outcome readConsumablePackage(
      Connection connection,
      Statement statement,
      long useId,
      String useKey,
      int localUseIndex,
      Map<String, Integer> lookup,
      FeatureDb.InvRow invRow,
      String value2,
      Map currentLookup,
      LinkedHashMap orderedLookup)
      throws Exception {
    if (!value2.equals("OPEN_ITEMPACKAGE")) {
      return reject(statement, "UNSUPPORTED_EFFECT");
    }

    String itemPackageId = (String) currentLookup.get("ItemPackageId");
    if (itemPackageId == null || currentLookup.size() != 1) {
      return reject(statement, "UNVERIFIED_EFFECT");
    }

    String characterClass;
    int characterLevel;
    try (PreparedStatement currentFindGameCharacter =
        connection.prepareStatement(
            """
            SELECT i.Id,ch.level FROM game_character ch
            JOIN ClassInfo i ON CAST(i.ClassType AS INTEGER)=ch.class_id
            WHERE ch.id=? ORDER BY i.row_id LIMIT 1
            """)) {
      currentFindGameCharacter.setLong(1, useId);

      try (ResultSet rows6 = currentFindGameCharacter.executeQuery()) {
        if (!rows6.next()) {
          return reject(statement, "NO_CHARACTER");
        }

        characterClass = rows6.getString(1);
        characterLevel = rows6.getInt(2);
      }
    }

    try (PreparedStatement findConsumablePackageDefinition =
        connection.prepareStatement(
            "SELECT definition_xml FROM consumable_package_definition WHERE package_id=?")) {
      findConsumablePackageDefinition.setString(1, itemPackageId);

      try (ResultSet rows7 = findConsumablePackageDefinition.executeQuery()) {
        if (!rows7.next()) {
          return reject(statement, "UNKNOWN_PACKAGE");
        }

        var rule = QuestRulesDao.parse(rows7.getString(1));
        PackagePlan planResult;
        if ("NORMAL".equals(rule.value("ItemPackageType"))) {
          var plan = LevelPackage.resolve(rule, itemPackageId, characterLevel);
          if (!plan.recognized()) {
            planResult = packageItems(rule, characterClass, characterLevel, localUseIndex, lookup, useKey != null, orderedLookup);
          } else if (plan.item().isEmpty()) {
            return reject(statement, "LEVEL_LIMIT");
          } else if (!lookup.isEmpty()) {
            planResult = PackagePlan.issue(SelectionIssue.UNEXPECTED_FOR_DIRECT);
          } else {
            orderedLookup.put(plan.item(), localUseIndex);
            planResult = PackagePlan.ok();
          }
        } else {
          planResult = packageItems(rule, characterClass, characterLevel, localUseIndex, lookup, useKey != null, orderedLookup);
        }
        if (!planResult.unsupportedReason().isEmpty()) {
          statement.execute("ROLLBACK");
          return new Outcome("UNSUPPORTED_PACKAGE", "", null, 0, List.of(), planResult.unsupportedReason());
        }
        if (planResult.issue() != SelectionIssue.NONE) {
          statement.execute("ROLLBACK");
          return new Outcome("INVALID_PACKAGE_SELECTION", "", null, 0, List.of(), "", planResult.issue());
        }
        Outcome costFailure = debitPackageRequirements(connection, statement, useId, localUseIndex, planResult);
        if (costFailure != null) {
          return costFailure;
        }
      }
    }

    if (orderedLookup.isEmpty()) {
      return reject(statement, "EMPTY_PACKAGE");
    }

    if (orderedLookup.containsKey(invRow.itemId())) {
      return reject(statement, "SELF_REWARD_PACKAGE");
    }

    return null;
  }

  static ConsumableUseDao.Outcome debitPackageRequirements(
      Connection conn, Statement statement, long owner, int openCount, PackagePlan plan)
      throws Exception {
    if (plan.requiredGold() > 0L) {
      long totalGold = Math.multiplyExact(plan.requiredGold(), openCount);
      try (PreparedStatement ps =
          conn.prepareStatement("UPDATE game_character SET gold=gold-? WHERE id=? AND gold>=?")) {
        ps.setLong(1, totalGold);
        ps.setLong(2, owner);
        ps.setLong(3, totalGold);
        if (ps.executeUpdate() != 1) {
          return reject(statement, "INSUFFICIENT_GOLD");
        }
      }
    }
    for (Entry<String, Integer> req : plan.requiredKeys().entrySet()) {
      int need = Math.multiplyExact(req.getValue(), openCount);
      if (RewardInventory.count(conn, owner, req.getKey()) < need) {
        return reject(statement, "MISSING_KEY_ITEM");
      }
      RewardInventory.remove(conn, owner, req.getKey(), need);
    }
    return null;
  }
}
