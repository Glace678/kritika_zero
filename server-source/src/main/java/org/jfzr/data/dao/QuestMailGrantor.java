// 【模块职责】在任务发奖事务内将 ItemsToGiveMail 写入既有系统邮箱表 track2_mail。
// 【上游入口与下游输出】QuestRewardGrantor 调用；复用 MailService/MailRows 定义的 track2_mail 与 mail_currency_meta 契约。
// 【线程模型与不变量】沿用外层事务连接，受 character_quest_reward_event 幂等保护，未知物品或非法数量直接抛错回滚。
// 【安全修改指南（供人类与轻量 AI 阅读）】跑 PromotionRewardDeliveryRegression 核对发信、领邮入包与重复提交不重发。
package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.Map;
import org.jfzr.economy.MailService;

final class QuestMailGrantor {
  private static final String SYSTEM_SENDER = "冒险者协会";
  private static final String ITEM_EXISTS_SQL =
      "SELECT 1 FROM ItemInfo WHERE Id=? ORDER BY row_id LIMIT 1";
  private static final String INSERT_MAIL_SQL =
      "INSERT INTO track2_mail(owner,milestone,title,message,sent_at,gold,item,quantity) "
          + "SELECT id,(SELECT min(0,coalesce(min(milestone),0))-1 FROM track2_mail WHERE owner=?),"
          + "?,?,unixepoch(),0,?,? FROM game_character WHERE id=? AND delete_at IS NULL "
          + "RETURNING id";
  private static final String INSERT_META_SQL =
      "INSERT OR IGNORE INTO mail_currency_meta("
          + "mail_id,sender_id,sender_name,dia,quartz,mail_kind) VALUES(?,0,?,0,0,'SYSTEM')";

  private QuestMailGrantor() {}

  static void deliverQuestMail(
      Connection connection, long owner, String questId, QuestRulesDao.Value rewardNode)
      throws SQLException {
    Map<String, String> items = readMailItems(rewardNode.child("ItemsToGiveMail"));
    if (items.isEmpty()) {
      return;
    }
    MailService.ensureSchema(connection);
    String title = "任务奖励：" + questId;
    String content = "完成任务 " + questId + " 获得系统邮件奖励。";
    for (var entry : items.entrySet()) {
      String itemId = entry.getKey() == null ? "" : entry.getKey().trim();
      int count = parsePositiveCount(entry.getValue(), itemId);
      requireKnownItem(connection, itemId);
      long mailId = insertSystemMail(connection, owner, title, content, itemId, count);
      insertSystemMeta(connection, mailId);
    }
  }

  private static Map<String, String> readMailItems(QuestRulesDao.Value node) {
    Map<String, String> pairs = node.pairs();
    if (!pairs.isEmpty()) {
      return pairs;
    }
    var fallback = new LinkedHashMap<String, String>();
    for (QuestRulesDao.Value child : node.children()) {
      String key = child.value("key");
      if (!key.isBlank()) {
        fallback.put(key, child.value("value"));
      }
    }
    return fallback;
  }

  private static int parsePositiveCount(String rawCount, String itemId) {
    if (itemId.isBlank() || rawCount == null || rawCount.isBlank()) {
      throw new IllegalArgumentException("Invalid quest mail item grant: " + itemId);
    }
    int count = Integer.parseInt(rawCount.trim());
    if (count <= 0) {
      throw new IllegalArgumentException("Quest mail item count must be positive: " + itemId);
    }
    return count;
  }

  private static void requireKnownItem(Connection connection, String itemId) throws SQLException {
    try (PreparedStatement query = connection.prepareStatement(ITEM_EXISTS_SQL)) {
      query.setString(1, itemId);
      try (ResultSet rows = query.executeQuery()) {
        if (!rows.next()) {
          throw new IllegalArgumentException("Unknown quest mail item: " + itemId);
        }
      }
    }
  }

  private static long insertSystemMail(
      Connection connection,
      long owner,
      String title,
      String content,
      String itemId,
      int count)
      throws SQLException {
    try (PreparedStatement stmt = connection.prepareStatement(INSERT_MAIL_SQL)) {
      stmt.setLong(1, owner);
      stmt.setString(2, title);
      stmt.setString(3, content);
      stmt.setString(4, itemId);
      stmt.setInt(5, count);
      stmt.setLong(6, owner);
      try (ResultSet rows = stmt.executeQuery()) {
        if (!rows.next()) {
          throw new IllegalArgumentException("Quest mail recipient is not active: " + owner);
        }
        return rows.getLong(1);
      }
    }
  }

  private static void insertSystemMeta(Connection connection, long mailId) throws SQLException {
    try (PreparedStatement stmt = connection.prepareStatement(INSERT_META_SQL)) {
      stmt.setLong(1, mailId);
      stmt.setString(2, SYSTEM_SENDER);
      stmt.executeUpdate();
    }
  }
}
