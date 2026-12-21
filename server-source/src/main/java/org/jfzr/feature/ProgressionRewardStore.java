// 【模块职责】保存会员进度、奖励标记与本地选择。
// 【上游入口与下游输出】同一原版业务接口读取原有 SQLite 表；不改变表结构、返回码或客户端协议。
// 【线程模型与不变量】沿用每次调用的数据库连接和事务边界，不能越过角色与账号归属。
// 【安全修改指南（供人类与轻量 AI 阅读）】改结算或查询同时检查成功、拒绝和回滚路径，不使用真实存档。
package org.jfzr.feature;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

final class ProgressionRewardStore {
  static List<String> suppressedTutorialNotices(FeatureDb owner) {
    ArrayList entries = new ArrayList();

    try {
      try (Connection connection = owner.db.open();
          Statement statement = connection.createStatement();
          ResultSet rows =
              statement.executeQuery(
                  "SELECT tutorial_id FROM ui_tutorial_notice_policy WHERE suppress_notice=1 ORDER"
                      + " BY tutorial_id"); ) {
        while (rows.next()) {
          entries.add(rows.getString(1));
        }
      }

      return entries;
    } catch (Exception currentFailure) {
      throw new IllegalStateException("Cannot read UI tutorial notice policy", currentFailure);
    }
  }

  static void setOptionChoice(FeatureDb owner, long setOptionChoiceId, String setOptionChoiceKey) {
    try {
      try (Connection connection = owner.db.open();
          PreparedStatement updateCharacterInventory =
              connection.prepareStatement(
                  "UPDATE character_inventory SET option_choice=? WHERE id=? AND (option_choice IS"
                      + " NULL OR option_choice='')"); ) {
        updateCharacterInventory.setString(1, setOptionChoiceKey);
        updateCharacterInventory.setLong(2, setOptionChoiceId);
        updateCharacterInventory.executeUpdate();
      }
    } catch (Exception currentFailure) {
      throw new IllegalStateException(
          "\u5199\u5165\u65f6\u88c5\u5c5e\u6027\u9009\u62e9\u5931\u8d25", currentFailure);
    }
  }

  static FeatureDb.Vip vip(FeatureDb owner, long vipId) {
    try (Connection connection = owner.db.open();
        PreparedStatement findAccountVip =
            connection.prepareStatement(
                "SELECT account_id, vip_point, vip_step, last_daily_grant, membership_expire FROM"
                    + " account_vip WHERE account_id=?"); ) {
      findAccountVip.setLong(1, vipId);

      try (ResultSet rows = findAccountVip.executeQuery()) {
        return rows.next()
            ? new FeatureDb.Vip(
                rows.getLong(1),
                rows.getLong(2),
                rows.getInt(3),
                rows.getString(4),
                rows.getString(5))
            : new FeatureDb.Vip(vipId, 0L, 1, null, null);
      }
    } catch (Exception currentFailure) {
      throw new IllegalStateException("\u8bfb\u53d6 VIP \u5931\u8d25", currentFailure);
    }
  }

  static void saveVip(FeatureDb owner, FeatureDb.Vip inputVip) {
    try {
      try (Connection connection = owner.db.open();
          PreparedStatement insertAccountVip =
              connection.prepareStatement(
                  "INSERT INTO account_vip(account_id, vip_point, vip_step, last_daily_grant,"
                      + " membership_expire, updated_at) VALUES(?,?,?,?,?, CURRENT_TIMESTAMP) ON"
                      + " CONFLICT(account_id) DO UPDATE SET vip_point=excluded.vip_point,"
                      + " vip_step=excluded.vip_step, last_daily_grant=excluded.last_daily_grant,"
                      + " membership_expire=excluded.membership_expire,"
                      + " updated_at=CURRENT_TIMESTAMP"); ) {
        insertAccountVip.setLong(1, inputVip.accountId());
        insertAccountVip.setLong(2, inputVip.point());
        insertAccountVip.setInt(3, inputVip.step());
        insertAccountVip.setString(4, inputVip.lastDaily());
        insertAccountVip.setString(5, inputVip.membershipExpire());
        insertAccountVip.executeUpdate();
      }
    } catch (Exception currentFailure) {
      throw new IllegalStateException("\u4fdd\u5b58 VIP \u5931\u8d25", currentFailure);
    }
  }

  static String[] vipRuleFor(FeatureDb owner, long vipRuleForId) {
    try (Connection connection = owner.db.open();
        PreparedStatement findVipLevelRule =
            connection.prepareStatement(
                "SELECT level, tier, sub FROM vip_level_rule WHERE min_point <= ? ORDER BY"
                    + " min_point DESC LIMIT 1"); ) {
      findVipLevelRule.setLong(1, vipRuleForId);

      try (ResultSet rows = findVipLevelRule.executeQuery()) {
        return rows.next()
            ? new String[] {rows.getString(1), rows.getString(2), rows.getString(3)}
            : new String[] {"1", "BRONZE", "1"};
      }
    } catch (Exception currentFailure) {
      FeatureDb.log.warn(
          "[feature] \u8bfb\u53d6 VIP \u89c4\u5219\u5931\u8d25: {}", currentFailure.getMessage());
      return new String[] {"1", "BRONZE", "1"};
    }
  }

  static boolean rewardGranted(FeatureDb owner, long rewardGrantedId, int rewardGrantedIndex) {
    try {
      boolean enabled;
      try (Connection connection = owner.db.open();
          PreparedStatement findCharacterVipReward =
              connection.prepareStatement(
                  "SELECT 1 FROM character_vip_reward WHERE character_id=? AND step=?"); ) {
        findCharacterVipReward.setLong(1, rewardGrantedId);
        findCharacterVipReward.setInt(2, rewardGrantedIndex);

        try (ResultSet rows = findCharacterVipReward.executeQuery()) {
          enabled = rows.next();
        }
      }

      return enabled;
    } catch (Exception currentFailure) {
      return false;
    }
  }

  static void markReward(FeatureDb owner, long markRewardId, int markRewardIndex) {
    try {
      try (Connection connection = owner.db.open();
          PreparedStatement insertCharacterVipReward =
              connection.prepareStatement(
                  "INSERT OR IGNORE INTO character_vip_reward(character_id, step) VALUES(?,?)"); ) {
        insertCharacterVipReward.setLong(1, markRewardId);
        insertCharacterVipReward.setInt(2, markRewardIndex);
        insertCharacterVipReward.executeUpdate();
      }
    } catch (Exception currentFailure) {
      throw new IllegalStateException("\u767b\u8bb0 VIP \u5956\u52b1\u5931\u8d25", currentFailure);
    }
  }
}
