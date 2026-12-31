// 【模块职责】核实礼包内容并扣除其声明的金币与钥匙。
// 【上游入口与下游输出】由消耗品事务交入已锁定背包槽、角色及规则。
// 【线程模型与不变量】沿用同一事务，不在计算阶段发奖或另行提交。
// 【安全修改指南（供人类与轻量 AI 阅读）】检查保留原数量、条件不足和重复申请的落盘行为。
package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.sql.SQLException;
import java.util.ArrayList;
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

  private record CharacterBand(String job, int level) {}

  record DebitResult(Outcome failure, List<RewardInventory.Removed> consumedItems, Long walletGoldAfter) {
    static DebitResult fail(Outcome failure) {
      return new DebitResult(failure, List.of(), null);
    }

    static DebitResult ok(List<RewardInventory.Removed> consumedItems, Long walletGoldAfter) {
      return new DebitResult(null, List.copyOf(consumedItems), walletGoldAfter);
    }
  }

  static DebitResult readConsumablePackage(Connection conn, Statement tx, long owner, String explicitItem,
      int opened, Map<String, Integer> picks, FeatureDb.InvRow source, String effect,
      Map<String, String> params, Map<String, Integer> pending) throws Exception {
    if (!effect.equals("OPEN_ITEMPACKAGE")) {
      return DebitResult.fail(reject(tx, "UNSUPPORTED_EFFECT"));
    }
    String id = params.get("ItemPackageId");
    if (id == null || params.size() != 1) {
      return DebitResult.fail(reject(tx, "UNVERIFIED_EFFECT"));
    }
    CharacterBand character = characterBand(conn, owner);
    if (character == null) {
      return DebitResult.fail(reject(tx, "NO_CHARACTER"));
    }
    QuestRulesDao.Value rule = packageRule(conn, id);
    if (rule == null) {
      return DebitResult.fail(reject(tx, "UNKNOWN_PACKAGE"));
    }
    LevelPackage.Plan tier = "NORMAL".equals(rule.value("ItemPackageType"))
        ? LevelPackage.resolve(rule, id, character.level()) : LevelPackage.Plan.unknown();
    if (tier.recognized() && tier.item().isEmpty()) {
      return DebitResult.fail(reject(tx, "LEVEL_LIMIT"));
    }
    PackagePlan plan = tier.recognized() ? tierPlan(tier.item(), opened, picks, pending)
        : packageItems(rule, character.job(), character.level(), opened, picks, explicitItem != null,
            pending, keyId -> countKeyInTx(conn, owner, keyId));
    Outcome rejected = rejectInvalidPlan(tx, plan);
    if (rejected != null) {
      return DebitResult.fail(rejected);
    }
    DebitResult cost = debitPackageRequirements(conn, tx, owner, opened, plan);
    if (cost.failure() != null) {
      return cost;
    }
    if (pending.isEmpty()) {
      return DebitResult.fail(reject(tx, "EMPTY_PACKAGE"));
    }
    return pending.containsKey(source.itemId())
        ? DebitResult.fail(reject(tx, "SELF_REWARD_PACKAGE"))
        : cost;
  }

  private static CharacterBand characterBand(Connection conn, long owner) throws SQLException {
    String sql = """
        SELECT i.Id,ch.level FROM game_character ch
        JOIN ClassInfo i ON CAST(i.ClassType AS INTEGER)=ch.class_id
        WHERE ch.id=? ORDER BY i.row_id LIMIT 1
        """;
    try (PreparedStatement statement = conn.prepareStatement(sql)) {
      statement.setLong(1, owner);
      try (ResultSet rows = statement.executeQuery()) {
        return rows.next() ? new CharacterBand(rows.getString(1), rows.getInt(2)) : null;
      }
    }
  }

  private static QuestRulesDao.Value packageRule(Connection conn, String id) throws Exception {
    String sql = "SELECT definition_xml FROM consumable_package_definition WHERE package_id=?";
    try (PreparedStatement statement = conn.prepareStatement(sql)) {
      statement.setString(1, id);
      try (ResultSet rows = statement.executeQuery()) {
        return rows.next() ? QuestRulesDao.parse(rows.getString(1)) : null;
      }
    }
  }

  private static PackagePlan tierPlan(String item, int opened, Map<String, Integer> picks,
      Map<String, Integer> pending) {
    if (!picks.isEmpty()) {
      return PackagePlan.issue(SelectionIssue.UNEXPECTED_FOR_DIRECT);
    }
    pending.put(item, opened);
    return PackagePlan.ok();
  }

  private static Outcome rejectInvalidPlan(Statement tx, PackagePlan plan) throws SQLException {
    if (!plan.unsupportedReason().isEmpty()) {
      tx.execute("ROLLBACK");
      return new Outcome("UNSUPPORTED_PACKAGE", "", null, 0, List.of(), plan.unsupportedReason());
    }
    if (plan.issue() != SelectionIssue.NONE) {
      tx.execute("ROLLBACK");
      return new Outcome("INVALID_PACKAGE_SELECTION", "", null, 0, List.of(), "", plan.issue());
    }
    return null;
  }

  static DebitResult debitPackageRequirements(
      Connection conn, Statement statement, long owner, int openCount, PackagePlan plan)
      throws Exception {
    Long walletGoldAfter = null;
    if (plan.requiredGold() > 0L) {
      long totalGold = Math.multiplyExact(plan.requiredGold(), openCount);
      try (PreparedStatement ps =
          conn.prepareStatement("UPDATE game_character SET gold=gold-? WHERE id=? AND gold>=?")) {
        ps.setLong(1, totalGold);
        ps.setLong(2, owner);
        ps.setLong(3, totalGold);
        if (ps.executeUpdate() != 1) {
          return DebitResult.fail(reject(statement, "INSUFFICIENT_GOLD"));
        }
      }
      walletGoldAfter = queryGold(conn, owner);
    }
    List<RewardInventory.Removed> consumed = new ArrayList<>();
    for (Entry<String, Integer> req : plan.requiredKeys().entrySet()) {
      int need;
      try {
        need = Math.multiplyExact(req.getValue(), openCount);
      } catch (ArithmeticException overflow) {
        return DebitResult.fail(reject(statement, "MISSING_KEY_ITEM"));
      }
      if (RewardInventory.count(conn, owner, req.getKey()) < need) {
        return DebitResult.fail(reject(statement, "MISSING_KEY_ITEM"));
      }
      consumed.addAll(RewardInventory.remove(conn, owner, req.getKey(), need));
    }
    return DebitResult.ok(consumed, walletGoldAfter);
  }

  private static long queryGold(Connection conn, long owner) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement("SELECT gold FROM game_character WHERE id=?")) {
      ps.setLong(1, owner);
      try (ResultSet rows = ps.executeQuery()) {
        if (!rows.next()) {
          throw new IllegalStateException("Character missing after gold debit: " + owner);
        }
        return rows.getLong(1);
      }
    }
  }

  private static int countKeyInTx(Connection conn, long owner, String keyId) {
    try {
      long count = RewardInventory.count(conn, owner, keyId);
      return (int) Math.min(Integer.MAX_VALUE, Math.max(0L, count));
    } catch (Exception failure) {
      throw new IllegalStateException("Count package key failed: " + keyId, failure);
    }
  }
}
