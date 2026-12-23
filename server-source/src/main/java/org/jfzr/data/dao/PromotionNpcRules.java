// 【模块职责】查询转职任务提示、本地 NPC 与试炼导师许可。
// 【上游入口与下游输出】CharacterPromotionDao 保留入口，返回数据库中原有的文本或布尔值。
// 【线程模型与不变量】独立只读查询，仅在本方法内持有连接与结果集。
// 【安全修改指南（供人类与轻量 AI 阅读）】用有无匹配 NPC 和导师两类数据验证条件，不要将存在性当作已转职。

package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import org.jfzr.data.Database;

final class PromotionNpcRules {
  private PromotionNpcRules() {}

  static String requiredMessage(Database db) {
    try {
      try (Connection connection = db.open();
          PreparedStatement findGameplaySetting =
              connection.prepareStatement(
                  "SELECT value FROM gameplay_setting WHERE key='quest.promotion_required_message'");
          ResultSet rows = findGameplaySetting.executeQuery(); ) {
        if (!rows.next()) {
          throw new IllegalStateException("Missing promotion message configuration");
        }

        return rows.getString(1);
      }

    } catch (Exception failure) {
      throw new IllegalStateException("Read promotion message failed", failure);
    }
  }

  static boolean localNpc(Database db, String questId, String stageId, String npcId) {
    try {
      try (Connection connection = db.open();
          PreparedStatement findPromotionLocalNpc =
              connection.prepareStatement(
                  "SELECT 1 FROM promotion_local_npc WHERE quest_id=? AND stage_id=? AND npc_id=?"); ) {
        findPromotionLocalNpc.setString(1, questId);
        findPromotionLocalNpc.setString(2, stageId);
        findPromotionLocalNpc.setString(3, npcId);

        try (ResultSet rows = findPromotionLocalNpc.executeQuery()) {
          return rows.next();
        }
      }

    } catch (Exception failure) {
      throw new IllegalStateException("Read scripted promotion NPC failed", failure);
    }
  }

  static boolean summonAllowed(
      Database db, String stageId, String npcId, String trainerId) {
    try {
      try (Connection connection = db.open();
          PreparedStatement findPromotionTrialMentor =
              connection.prepareStatement(
                  "SELECT 1 FROM promotion_trial_mentor WHERE stage_id=? AND npc_id=? AND (? IS NULL OR trainer_id=?)"); ) {
        findPromotionTrialMentor.setString(1, stageId);
        findPromotionTrialMentor.setString(2, npcId);
        findPromotionTrialMentor.setString(3, trainerId);
        findPromotionTrialMentor.setString(4, trainerId);

        try (ResultSet rows = findPromotionTrialMentor.executeQuery()) {
          return rows.next();
        }
      }

    } catch (Exception failure) {
      throw new IllegalStateException("Read trial mentor policy failed", failure);
    }
  }
}
