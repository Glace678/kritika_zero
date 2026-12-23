// 【模块职责】按原等级门槛生成并识别里程碑补给。
// 【上游入口与下游输出】MailService 传入开关与原事务；返回新发数量或是否尚有未寄补给。
// 【线程模型与不变量】就地检查角色等级；同一档只发一次。
// 【安全修改指南（供人类与轻量 AI 阅读）】保留等级、物品、金币和邮件内容的原值。
package org.jfzr.economy;

import java.sql.*;
import java.util.*;
import org.jfzr.economy.MailService.Message;
import static org.jfzr.economy.MailRows.message;

final class MailMilestones {
  private MailMilestones() {}

  private record Gift(int level, String title, int gold, int stones) {}

  private static final List<Gift> GIFTS =
      List.of(
          new Gift(3, "初次通关补给", 90, 1),
          new Gift(10, "成长补给", 300, 2),
          new Gift(30, "冒险者补给", 900, 4));

  private static final String MILESTONE_CONTENT = "这是本地单人冒险的里程碑补给。";

  private static final String STONE = "Event_Bind_EnhanceStone";

  static int ensure(boolean enabled, Connection inputConnection, long owner) throws SQLException {
    if (!enabled) {
      return 0;
    }

    int granted = 0;
    for (Gift currentGift : GIFTS) {
      granted +=
          EconomyTransaction.change(
              inputConnection,
              """
                INSERT INTO track2_mail(owner,milestone,title,message,sent_at,gold,item,quantity)
                SELECT id,?,?,?,unixepoch(),?,?,? FROM game_character WHERE id=? AND level>=?
                ON CONFLICT(owner,milestone) DO NOTHING""",
              currentGift.level,
              currentGift.title,
              MILESTONE_CONTENT,
              currentGift.gold,
              STONE,
              currentGift.stones,
              owner,
              currentGift.level);
    }
    return granted;
  }

  static boolean pendingGift(boolean enabled, Connection inputConnection, long owner) throws SQLException {
    if (!enabled) {
      return false;
    }

    try (var findGameCharacter =
        inputConnection.prepareStatement(
            "SELECT ch.level,m.milestone FROM game_character ch LEFT JOIN track2_mail m "
                + "ON m.owner=ch.id AND m.milestone>=0 WHERE ch.id=?")) {
      findGameCharacter.setLong(1, owner);
      try (var rows = findGameCharacter.executeQuery()) {
        int level = 0;
        var recorded = new java.util.HashSet<Integer>();
        while (rows.next()) {
          level = rows.getInt(1);
          int mark = rows.getInt(2);
          if (!rows.wasNull()) {
            recorded.add(mark);
          }
        }
        for (Gift gift : GIFTS) {
          if (gift.level <= level && !recorded.contains(gift.level)) {
            return true;
          }
        }

        return false;
      }
    }
  }

  static boolean matchesMilestone(Connection connection, long owner, Message mail)
      throws SQLException {
    if (!MILESTONE_CONTENT.equals(mail.content()) || !STONE.equals(mail.item())) {
      return false;
    }
    String sql = "SELECT milestone FROM track2_mail WHERE owner=? AND id=? AND claimed=1 AND deleted=0";
    try (var query = connection.prepareStatement(sql)) {
      query.setLong(1, owner);
      query.setLong(2, mail.id());
      try (var rows = query.executeQuery()) {
        if (!rows.next()) {
          return false;
        }
        int level = rows.getInt(1);
        for (Gift gift : GIFTS) {
          if (gift.level() == level && gift.title().equals(mail.title())
              && gift.gold() == mail.gold() && gift.stones() == mail.count()) {
            return true;
          }
        }
        return false;
      }
    }
  }
}
