// 【模块职责】角色与账号余额读写。
// 【上游入口与下游输出】同一原版业务接口读取原有 SQLite 表；不改变表结构、返回码或客户端协议。
// 【线程模型与不变量】沿用每次调用的数据库连接和事务边界，不能越过角色与账号归属。
// 【安全修改指南（供人类与轻量 AI 阅读）】改结算或查询同时检查成功、拒绝和回滚路径，不使用真实存档。
package org.jfzr.feature;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;

final class CharacterWalletStore {
  static int cashPoint(FeatureDb owner, long cashPointId) {
    try (Connection connection = owner.db.open();
        PreparedStatement findAccount =
            connection.prepareStatement("SELECT cash_point FROM account WHERE id=?"); ) {
      findAccount.setLong(1, cashPointId);

      try (ResultSet rows = findAccount.executeQuery()) {
        return rows.next() ? rows.getInt(1) : 0;
      }
    } catch (Exception currentFailure) {
      throw new IllegalStateException(
          "\u8bfb\u53d6\u70b9\u5238\u5931\u8d25: " + cashPointId, currentFailure);
    }
  }

  static int boundCashPoint(FeatureDb owner, long boundCashPointId) {
    try (Connection connection = owner.db.open();
        PreparedStatement findAccount =
            connection.prepareStatement("SELECT bound_cash_point FROM account WHERE id=?"); ) {
      findAccount.setLong(1, boundCashPointId);

      try (ResultSet rows = findAccount.executeQuery()) {
        return rows.next() ? rows.getInt(1) : 0;
      }
    } catch (Exception failure) {
      FeatureDb.log.warn("Bound cash read failed; preserving legacy zero fallback", failure);
      return 0;
    }
  }

  static boolean deductCash(FeatureDb owner, long deductCashId, int deductCashIndex) {
    if (deductCashIndex <= 0) {
      return false;
    }

    try (Connection connection = owner.db.open();
        PreparedStatement updateAccount =
            connection.prepareStatement(
                "UPDATE account SET cash_point = cash_point - ? WHERE id=? AND cash_point"
                    + " >= ?"); ) {
      updateAccount.setInt(1, deductCashIndex);
      updateAccount.setLong(2, deductCashId);
      updateAccount.setInt(3, deductCashIndex);
      return updateAccount.executeUpdate() == 1;
    } catch (Exception currentFailure) {
      throw new IllegalStateException(
          "\u6263\u70b9\u5238\u5931\u8d25: " + deductCashId, currentFailure);
    }
  }

  static long gold(FeatureDb owner, long goldId) {
    try (Connection connection = owner.db.open();
        PreparedStatement findGameCharacter =
            connection.prepareStatement("SELECT gold FROM game_character WHERE id=?"); ) {
      findGameCharacter.setLong(1, goldId);

      try (ResultSet rows = findGameCharacter.executeQuery()) {
        return rows.next() ? rows.getLong(1) : 0L;
      }
    } catch (Exception currentFailure) {
      throw new IllegalStateException(
          "\u8bfb\u53d6\u91d1\u5e01\u5931\u8d25: " + goldId, currentFailure);
    }
  }
}
