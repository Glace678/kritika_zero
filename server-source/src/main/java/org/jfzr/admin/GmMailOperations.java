// 【模块职责】写入后台业务邮件并生成查询行。
// 【上游入口与下游输出】已授权路由传来目标角色，返回持久化信件摘要。
// 【线程模型与不变量】信件内容按原批写事务提交，不另开提交通道。
// 【安全修改指南（供人类与轻量 AI 阅读）】在隔离角色库核对一封信与审计记录，不联系真实用户。
// Validated mailbox transactions and result projections. No external entry point is added.
package org.jfzr.admin;

import static org.jfzr.admin.AdminSupport.*;
import java.sql.*;
import java.util.*;

final class GmMailOperations {
  private final GmOperationServices services;

  GmMailOperations(GmOperationServices services) { this.services = services; }

  private static boolean tableExists(Connection connection, String tableName) throws SQLException {
    return scalar(
            connection,
            "SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name=?",
            tableName)
        > 0;
  }

  private static void rejectEscrowMail(Connection connection, long mailId) throws SQLException {
    if (tableExists(connection, "mail_currency_meta")
        && scalar(connection, "SELECT COUNT(*) FROM mail_currency_meta WHERE mail_id=?", mailId)
            > 0) {
      check(false, "mail_not_recallable");
    }
    if (tableExists(connection, "mail_attachments")
        && scalar(connection, "SELECT COUNT(*) FROM mail_attachments WHERE mail_id=?", mailId)
            > 0) {
      check(false, "mail_not_recallable");
    }
  }

  List<Map<String, Object>> recentMail(long owner) throws Exception {
    return services.sql().read(
        connection -> {
          if (!tableExists(connection, "track2_mail")) {
            return List.of();
          }
          boolean hasDispatches = tableExists(connection, "p9_gm_mail_dispatches");
          if (owner > 0) {
            if (!hasDispatches) {
              return rows(
                  connection,
                  "SELECT id,owner,milestone,title,message,sent_at,gold,item,quantity,is_read,claimed,deleted,"
                      + "0 AS gm_issued FROM track2_mail WHERE owner=? ORDER BY id DESC LIMIT 100",
                  owner);
            }
            return rows(
                connection,
                "SELECT m.id,m.owner,m.milestone,m.title,m.message,m.sent_at,m.gold,m.item,m.quantity,"
                    + "m.is_read,m.claimed,m.deleted,"
                    + "CASE WHEN d.mail_id IS NOT NULL THEN 1 ELSE 0 END AS gm_issued "
                    + "FROM track2_mail m LEFT JOIN p9_gm_mail_dispatches d ON d.mail_id = m.id "
                    + "WHERE m.owner=? ORDER BY m.id DESC LIMIT 100",
                owner);
          }
          if (!hasDispatches) {
            return List.of();
          }
          return rows(
              connection,
              "SELECT m.id,m.owner,m.milestone,m.title,m.message,m.sent_at,m.gold,m.item,m.quantity,"
                  + "m.is_read,m.claimed,m.deleted "
                  + "FROM track2_mail m INNER JOIN p9_gm_mail_dispatches d ON d.mail_id = m.id "
                  + "ORDER BY m.id DESC LIMIT 100");
        });
  }

  private static List<Long> mailRecipients(Connection connection, long owner) throws Exception {
    List<Long> recipients = new ArrayList<>();
    if (owner == 0) {
      for (var lookup :
          rows(
              connection,
              "SELECT id FROM game_character WHERE delete_at IS NULL ORDER BY id LIMIT 1000")) {
        recipients.add(((Number) lookup.get("id")).longValue());
      }
    } else {
      check(
          scalar(
                  connection,
                  "SELECT COUNT(*) FROM game_character WHERE id=? AND delete_at IS NULL",
                  owner)
              == 1,
          "recipient_not_found");
      recipients.add(owner);
    }
    check(!recipients.isEmpty(), "no_recipients");
    return recipients;
  }

  private static Map<String, Object> mailResponse(List<Long> mailIds, long auditId) {
    return Map.of(
        "ok",
        true,
        "action",
        "send_mail",
        "sentCount",
        mailIds.size(),
        "mailIds",
        mailIds,
        "auditId",
        auditId);
  }

  private static long insertDispatchedMail(
      Connection connection,
      long recipientId,
      String actor,
      long batchMilestone,
      long sentAt,
      String title,
      String message,
      long gold,
      String item,
      long qty)
      throws SQLException {
    update(
        connection,
        "INSERT INTO track2_mail(owner,milestone,title,message,sent_at,gold,item,quantity)"
            + " VALUES(?,?,?,?,?,?,?,?)",
        recipientId,
        batchMilestone,
        title,
        message,
        sentAt,
        gold,
        item,
        qty);
    long mailId = scalar(connection, "SELECT last_insert_rowid()");
    update(
        connection,
        "INSERT INTO p9_gm_mail_dispatches(mail_id, owner, actor, batch_milestone, sent_at)"
            + " VALUES(?,?,?,?,?)",
        mailId,
        recipientId,
        actor,
        batchMilestone,
        sentAt);
    return mailId;
  }

  Map<String, Object> sendMail(AdminAuth.Login user, Map<String, String> args)
      throws Exception {
    long owner = number(args, "owner", 0, Integer.MAX_VALUE); // 0 = all active characters
    String rawTitle = args.getOrDefault("title", "GM 发放奖励").strip();
    final String title = rawTitle.isEmpty() ? "GM 发放奖励" : rawTitle;
    check(title.length() <= 80, "title");
    String rawMsg = args.getOrDefault("message", "来自自建服管理员发放").strip();
    final String message = rawMsg.isEmpty() ? "来自自建服管理员发放" : rawMsg;
    check(message.length() <= 300, "message");
    long gold = number(args, "gold", 0, 1_000_000_000L);
    String item = args.getOrDefault("item", "").strip();
    check(item.length() <= 80 && item.codePoints().noneMatch(Character::isISOControl), "item");
    long qty = item.isEmpty() ? 0 : number(args, "qty", 1, 9999);
    check(gold > 0 || !item.isEmpty(), "empty_mail_attachment");

    return services.sql().write(
        true,
        connection -> {
          GmDataOperations.ensureSchema(connection);
          update(
              connection,
              "CREATE TABLE IF NOT EXISTS track2_mail("
                  + "id INTEGER PRIMARY KEY AUTOINCREMENT, owner INTEGER NOT NULL, milestone INTEGER NOT NULL,"
                  + "title TEXT NOT NULL, message TEXT NOT NULL, sent_at INTEGER NOT NULL,"
                  + "gold INTEGER NOT NULL DEFAULT 0, item TEXT NOT NULL DEFAULT '',"
                  + "quantity INTEGER NOT NULL DEFAULT 0, is_read INTEGER NOT NULL DEFAULT 0,"
                  + "claimed INTEGER NOT NULL DEFAULT 0, deleted INTEGER NOT NULL DEFAULT 0)");
          List<Long> recipients = mailRecipients(connection, owner);
          long at = now();
          long batchMilestone = -(at * 1000L + services.mailSeq().incrementAndGet());
          List<Long> mailIds = new ArrayList<>();
          for (long rid : recipients) {
            mailIds.add(
                insertDispatchedMail(
                    connection, rid, user.user(), batchMilestone, at, title, message, gold, item,
                    qty));
          }
          long auditId =
              services.audit().append(
                  connection,
                  user,
                  "send_mail",
                  owner == 0 ? "all:" + recipients.size() : "char:" + owner,
                  Map.of("recipients", recipients.size()),
                  Map.of(
                      "mailIds", mailIds, "gold", gold, "item", item, "qty", qty, "title", title),
                  null);
          return mailResponse(mailIds, auditId);
        });
  }

  Map<String, Object> recallMail(AdminAuth.Login user, Map<String, String> args)
      throws Exception {
    long mailId = number(args, "mail_id", 1, Integer.MAX_VALUE);
    return services.sql().write(
        true,
        connection -> {
          GmDataOperations.ensureSchema(connection);
          check(tableExists(connection, "track2_mail"), "mail_not_recallable");
          rejectEscrowMail(connection, mailId);
          int n =
              update(
                  connection,
                  "UPDATE track2_mail SET deleted=1 "
                      + "WHERE id=? AND claimed=0 AND deleted=0 "
                      + "AND EXISTS (SELECT 1 FROM p9_gm_mail_dispatches "
                      + "WHERE mail_id=track2_mail.id AND recalled_at IS NULL)",
                  mailId);
          check(n == 1, "mail_not_recallable");
          update(
              connection,
              "UPDATE p9_gm_mail_dispatches SET recalled_at=? WHERE mail_id=?",
              now(),
              mailId);
          long auditId =
              services.audit().append(
                  connection,
                  user,
                  "recall_mail",
                  "mail:" + mailId,
                  Map.of("deleted", 0),
                  Map.of("deleted", 1),
                  null);
          return Map.of("ok", true, "action", "recall_mail", "mailId", mailId, "auditId", auditId);
        });
  }
}
