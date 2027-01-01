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
  static final int MAX_BROADCAST_RECIPIENTS = 1000;
  static final long MAX_BATCH_GOLD = 10_000_000_000L;
  static final long MAX_BATCH_ITEM_QTY = 100_000L;
  private static final String BATCH_ID_PREFIX = "mail_batch_";
  private static final long IDEMPOTENCY_TTL_SECONDS = 2_592_000L;
  private static final String IDEMPOTENCY_KEY_PATTERN = "^[A-Za-z0-9_.:-]{1,64}$";
  private static final String REQUIRE_IDEMPOTENCY_KEY_PROP = "jfzr.p9.requireMailIdempotencyKey";

  private record DeniedMailAudit(
      String target, int recipients, String reason, long totalGold, long totalQty) {}

  private record SendOutcome(
      Map<String, Object> response, String quotaError, DeniedMailAudit deniedAudit) {}

  private record RecallOutcome(Map<String, Object> response, boolean denied, String issuer) {}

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

  private static void requireKnownItem(Connection connection, String item) throws SQLException {
    if (item.isEmpty()) {
      return;
    }
    check(
        scalar(
                connection,
                "SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name='ItemInfo'")
            == 1,
        "item_catalog_unavailable");
    check(scalar(connection, "SELECT COUNT(*) FROM ItemInfo WHERE Id=?", item) >= 1, "unknown_item");
  }

  private static long aggregateCap(
      long perRecipient, int recipientCount, long maxTotal, String code) {
    final long total;
    try {
      total = Math.multiplyExact(perRecipient, (long) recipientCount);
    } catch (ArithmeticException overflow) {
      throw new IllegalArgumentException(code, overflow);
    }
    check(total <= maxTotal, code);
    return total;
  }

  private static List<Long> mailRecipients(Connection connection, long owner) throws Exception {
    List<Long> recipients = new ArrayList<>();
    if (owner == 0) {
      long total =
          scalar(connection, "SELECT COUNT(*) FROM game_character WHERE delete_at IS NULL");
      check(total <= MAX_BROADCAST_RECIPIENTS, "recipient_cap_exceeded");
      for (var lookup :
          rows(connection, "SELECT id FROM game_character WHERE delete_at IS NULL ORDER BY id")) {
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

  private static List<Long> insertBatchMail(
      Connection connection,
      List<Long> recipients,
      long batchMilestone,
      String title,
      String message,
      long at,
      long gold,
      String item,
      long qty)
      throws SQLException {
    List<Long> mailIds = new ArrayList<>(recipients.size());
    for (long rid : recipients) {
      update(
          connection,
          "INSERT INTO track2_mail(owner,milestone,title,message,sent_at,gold,item,quantity)"
              + " VALUES(?,?,?,?,?,?,?,?)",
          rid,
          batchMilestone,
          title,
          message,
          at,
          gold,
          item,
          qty);
      mailIds.add(scalar(connection, "SELECT last_insert_rowid()"));
    }
    return mailIds;
  }

  private static Map<String, Object> mailResponse(
      List<Long> mailIds, long auditId, String batchId) {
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
        auditId,
        "batchId",
        batchId);
  }

  private static void ensureMailTable(Connection connection) throws SQLException {
    update(
        connection,
        "CREATE TABLE IF NOT EXISTS track2_mail("
            + "id INTEGER PRIMARY KEY AUTOINCREMENT, owner INTEGER NOT NULL, milestone INTEGER NOT NULL,"
            + "title TEXT NOT NULL, message TEXT NOT NULL, sent_at INTEGER NOT NULL,"
            + "gold INTEGER NOT NULL DEFAULT 0, item TEXT NOT NULL DEFAULT '',"
            + "quantity INTEGER NOT NULL DEFAULT 0, is_read INTEGER NOT NULL DEFAULT 0,"
            + "claimed INTEGER NOT NULL DEFAULT 0, deleted INTEGER NOT NULL DEFAULT 0)");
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

  private static String mailField(
      Map<String, String> args, String key, String fallback, int maxLen, boolean allowNewline) {
    String raw = args.get(key);
    check(!hasControlChars(raw, allowNewline), key);
    String stripped = raw == null ? "" : raw.strip();
    String value = stripped.isEmpty() ? fallback : stripped;
    check(value.length() <= maxLen, key);
    return value;
  }

  private static String parseIdempotencyKey(Map<String, String> args) {
    String raw = args.get("idempotency_key");
    check(!hasControlChars(raw, false), "field:idempotency_key");
    String stripped = raw == null ? "" : raw.strip();
    if (stripped.isEmpty()) {
      check(!Boolean.getBoolean(REQUIRE_IDEMPOTENCY_KEY_PROP), "field:idempotency_key");
      return null;
    }
    check(stripped.matches(IDEMPOTENCY_KEY_PATTERN), "field:idempotency_key");
    return stripped;
  }

  private static String checkMailQuota(
      Connection connection,
      AdminAuth.Login user,
      int addRecipients,
      long addGold,
      long addQty,
      long nowSec)
      throws SQLException {
    long windowStartSec = nowSec - GmMailQuota.WINDOW_SECONDS;
    String actorKey = GmMailQuota.actorKey(user);
    var usageRows =
        rows(
            connection,
            "SELECT COUNT(DISTINCT d.batch_milestone) AS used_requests,"
                + " COUNT(*) AS used_recipients,"
                + " COALESCE(SUM(m.gold), 0) AS used_gold,"
                + " COALESCE(SUM(m.quantity), 0) AS used_qty"
                + " FROM p9_gm_mail_dispatches d"
                + " JOIN track2_mail m ON m.id = d.mail_id"
                + " WHERE d.actor = ? AND d.sent_at >= ?",
            actorKey,
            windowStartSec);
    if (usageRows.isEmpty()) {
      return GmMailQuota.checkRejection(user, 0L, 0L, 0L, 0L, addRecipients, addGold, addQty);
    }
    var row = usageRows.getFirst();
    long usedRequests = ((Number) row.get("used_requests")).longValue();
    long usedRecipients = ((Number) row.get("used_recipients")).longValue();
    long usedGold = ((Number) row.get("used_gold")).longValue();
    long usedQty = ((Number) row.get("used_qty")).longValue();
    return GmMailQuota.checkRejection(
        user, usedRequests, usedRecipients, usedGold, usedQty, addRecipients, addGold, addQty);
  }

  private long allocateBatchToken(Connection connection, long at) throws SQLException {
    long minExisting = scalar(connection, "SELECT COALESCE(MIN(milestone), 0) FROM track2_mail");
    long batchToken = Math.max(at * 1000L + services.mailSeq().incrementAndGet(), 1L);
    if (minExisting < 0L && -minExisting >= batchToken) {
      batchToken = Math.addExact(-minExisting, 1L);
    }
    return batchToken;
  }

  private static String mailPayloadHash(
      AdminAuth.Login user,
      long owner,
      String title,
      String message,
      long gold,
      String item,
      long qty)
      throws Exception {
    String normalizedActor = user.user().toLowerCase(Locale.ROOT);
    return sha(json(List.of(normalizedActor, owner, title, message, gold, item, qty)));
  }

  private static Map<String, Object> findIdempotentReplay(
      Connection connection, AdminAuth.Login user, String idempotencyKey, String payloadHash)
      throws SQLException {
    var existing =
        rows(
            connection,
            "SELECT actor, payload_hash, batch_id, batch_milestone, audit_id, sent_count "
                + "FROM p9_gm_mail_idempotency WHERE idempotency_key=?",
            idempotencyKey);
    if (existing.isEmpty()) {
      return null;
    }
    var row = existing.getFirst();
    String storedActor = String.valueOf(row.get("actor"));
    String storedHash = String.valueOf(row.get("payload_hash"));
    check(
        storedActor.equalsIgnoreCase(user.user()) && storedHash.equals(payloadHash),
        "idempotency_key_conflict");
    long batchMilestone = ((Number) row.get("batch_milestone")).longValue();
    long auditId = ((Number) row.get("audit_id")).longValue();
    int sentCount = ((Number) row.get("sent_count")).intValue();
    String batchId = String.valueOf(row.get("batch_id"));
    List<Long> mailIds = new ArrayList<>();
    for (var dispatch :
        rows(
            connection,
            "SELECT mail_id FROM p9_gm_mail_dispatches WHERE batch_milestone=? ORDER BY mail_id ASC",
            batchMilestone)) {
      mailIds.add(((Number) dispatch.get("mail_id")).longValue());
    }
    Map<String, Object> response = new LinkedHashMap<>();
    response.put("ok", true);
    response.put("action", "send_mail");
    response.put("sentCount", sentCount);
    response.put("mailIds", mailIds);
    response.put("auditId", auditId);
    response.put("batchId", batchId);
    response.put("idempotentReplay", true);
    return response;
  }

  private static void recordIdempotency(
      Connection connection,
      String idempotencyKey,
      String actor,
      String payloadHash,
      String batchId,
      long batchMilestone,
      long auditId,
      int sentCount,
      long createdAt)
      throws SQLException {
    update(
        connection,
        "DELETE FROM p9_gm_mail_idempotency WHERE created_at < ?",
        createdAt - IDEMPOTENCY_TTL_SECONDS);
    update(
        connection,
        "INSERT INTO p9_gm_mail_idempotency("
            + "idempotency_key, actor, payload_hash, batch_id, batch_milestone, "
            + "audit_id, sent_count, created_at) VALUES(?,?,?,?,?,?,?,?)",
        idempotencyKey,
        actor,
        payloadHash,
        batchId,
        batchMilestone,
        auditId,
        sentCount,
        createdAt);
  }

  private SendOutcome commitSendMail(
      Connection connection,
      AdminAuth.Login user,
      long owner,
      String title,
      String message,
      long gold,
      String item,
      long qty,
      String idempotencyKey,
      String payloadHash)
      throws Exception {
    GmDataOperations.ensureSchema(connection);
    if (idempotencyKey != null) {
      Map<String, Object> replay =
          findIdempotentReplay(connection, user, idempotencyKey, payloadHash);
      if (replay != null) {
        return new SendOutcome(replay, null, null);
      }
    }
    requireKnownItem(connection, item);
    ensureMailTable(connection);
    List<Long> recipients = mailRecipients(connection, owner);
    long totalGold =
        aggregateCap(gold, recipients.size(), MAX_BATCH_GOLD, "batch_gold_cap_exceeded");
    long totalQty =
        aggregateCap(qty, recipients.size(), MAX_BATCH_ITEM_QTY, "batch_item_cap_exceeded");
    String target = owner == 0 ? "all:" + recipients.size() : "char:" + owner;
    long at = now();
    String quotaReason = checkMailQuota(connection, user, recipients.size(), totalGold, totalQty, at);
    if (quotaReason != null) {
      return new SendOutcome(
          null,
          "mail_quota_exceeded",
          new DeniedMailAudit(target, recipients.size(), quotaReason, totalGold, totalQty));
    }
    long batchToken = allocateBatchToken(connection, at);
    long batchMilestone = -batchToken;
    String batchId = BATCH_ID_PREFIX + batchToken;
    List<Long> mailIds = new ArrayList<>(recipients.size());
    String actorKey = GmMailQuota.actorKey(user);
    for (long rid : recipients) {
      mailIds.add(
          insertDispatchedMail(
              connection, rid, actorKey, batchMilestone, at, title, message, gold, item, qty));
    }
    Map<String, Object> after =
        Map.of(
            "mailIds", mailIds, "gold", gold, "item", item, "qty", qty, "title", title,
            "batchId", batchId, "batchMilestone", batchMilestone,
            "totalGold", totalGold, "totalQty", totalQty);
    long auditId =
        services.audit().append(
            connection,
            user,
            "send_mail",
            target,
            Map.of("recipients", recipients.size()),
            after,
            batchId);
    if (idempotencyKey != null) {
      recordIdempotency(
          connection,
          idempotencyKey,
          user.user(),
          payloadHash,
          batchId,
          batchMilestone,
          auditId,
          mailIds.size(),
          at);
    }
    return new SendOutcome(mailResponse(mailIds, auditId, batchId), null, null);
  }

  Map<String, Object> sendMail(AdminAuth.Login user, Map<String, String> args)
      throws Exception {
    long owner = requiredNumber(args, "owner", 0, Integer.MAX_VALUE); // 0 = all active characters
    if (owner == 0) {
      String confirm = args.get("confirm_broadcast");
      check(confirm != null && "true".equals(confirm.strip()), "broadcast_confirmation_required");
    }
    final String title = mailField(args, "title", "GM 发放奖励", 80, false);
    final String message = mailField(args, "message", "来自自建服管理员发放", 300, true);
    long gold = number(args, "gold", 0, 1_000_000_000L);
    final String item = mailField(args, "item", "", 80, false);
    long qty = item.isEmpty() ? 0 : number(args, "qty", 1, 9999);
    check(gold > 0 || !item.isEmpty(), "empty_mail_attachment");
    final String idempotencyKey = parseIdempotencyKey(args);
    final String payloadHash =
        idempotencyKey == null
            ? null
            : mailPayloadHash(user, owner, title, message, gold, item, qty);

    SendOutcome outcome =
        services.sql().write(
            true,
            connection ->
                commitSendMail(
                    connection,
                    user,
                    owner,
                    title,
                    message,
                    gold,
                    item,
                    qty,
                    idempotencyKey,
                    payloadHash));
    if (outcome.quotaError() != null) {
      DeniedMailAudit denied = outcome.deniedAudit();
      if (denied != null) {
        services.deniedAudit().record(
            user,
            "send_mail_denied",
            denied.target(),
            Map.of("recipients", denied.recipients()),
            Map.of(
                "error", "mail_quota_exceeded",
                "reason", denied.reason(),
                "totalGold", denied.totalGold(),
                "totalQty", denied.totalQty()));
      }
      throw new IllegalArgumentException(outcome.quotaError());
    }
    return outcome.response();
  }

  private static long parseBatchMilestone(String batchId) {
    check(batchId.startsWith(BATCH_ID_PREFIX), "batch_id");
    String digits = batchId.substring(BATCH_ID_PREFIX.length());
    check(digits.matches("[1-9][0-9]{0,18}"), "batch_id");
    final long positive;
    try {
      positive = Long.parseLong(digits);
    } catch (NumberFormatException ex) {
      throw new IllegalArgumentException("batch_id", ex);
    }
    check(positive > 0, "batch_id");
    return -positive;
  }

  private static final int RECALL_BATCH_CHUNK_SIZE = 500;

  private static List<Long> findRecallableBatchMailIds(Connection connection, long milestone)
      throws SQLException {
    StringBuilder sql =
        new StringBuilder(
            "SELECT m.id FROM track2_mail m "
                + "INNER JOIN p9_gm_mail_dispatches d ON d.mail_id = m.id "
                + "WHERE m.milestone=? AND m.claimed=0 AND m.deleted=0 AND m.milestone<0 "
                + "AND d.batch_milestone=? AND d.recalled_at IS NULL");
    if (tableExists(connection, "p4_mail_delivery")) {
      sql.append(" AND NOT EXISTS (SELECT 1 FROM p4_mail_delivery p WHERE p.mail_id = m.id)");
    }
    if (tableExists(connection, "mail_currency_meta")) {
      sql.append(" AND NOT EXISTS (SELECT 1 FROM mail_currency_meta c WHERE c.mail_id = m.id)");
    }
    if (tableExists(connection, "mail_attachments")) {
      sql.append(" AND NOT EXISTS (SELECT 1 FROM mail_attachments a WHERE a.mail_id = m.id)");
    }
    if (tableExists(connection, "economy_ledger_tx")) {
      sql.append(
          " AND NOT EXISTS (SELECT 1 FROM economy_ledger_tx e "
              + "WHERE e.request_key = 'ordinary-mail:send:' || m.owner || ':' || m.id)");
    }
    sql.append(" ORDER BY m.id ASC");
    var found = rows(connection, sql.toString(), milestone, milestone);
    List<Long> mailIds = new ArrayList<>(found.size());
    for (var row : found) {
      mailIds.add(((Number) row.get("id")).longValue());
    }
    return mailIds;
  }

  private static Map<String, Object> recallBatchAuditAfter(
      String batchId, List<Long> recalledMailIds) {
    Map<String, Object> after = new LinkedHashMap<>();
    after.put("deleted", 1);
    after.put("batchId", batchId);
    after.put("recalledCount", recalledMailIds.size());
    if (recalledMailIds.size() <= MAX_BROADCAST_RECIPIENTS) {
      after.put("mailIds", recalledMailIds);
    } else {
      after.put("mailIds", recalledMailIds.subList(0, MAX_BROADCAST_RECIPIENTS));
      after.put("mailIdsTruncated", true);
    }
    return after;
  }

  private static void markRecallBatchChunk(
      Connection connection, List<Long> chunk, long milestone, long recalledAt)
      throws SQLException {
    String placeholders = String.join(",", Collections.nCopies(chunk.size(), "?"));
    int mailUpdated =
        update(
            connection,
            "UPDATE track2_mail SET deleted=1 "
                + "WHERE id IN ("
                + placeholders
                + ") AND claimed=0 AND deleted=0",
            chunk.toArray());
    check(mailUpdated == chunk.size(), "mail_not_recallable");

    Object[] dispatchArgs = new Object[chunk.size() + 2];
    dispatchArgs[0] = recalledAt;
    dispatchArgs[1] = milestone;
    for (int i = 0; i < chunk.size(); i++) {
      dispatchArgs[i + 2] = chunk.get(i);
    }
    int dispatchUpdated =
        update(
            connection,
            "UPDATE p9_gm_mail_dispatches SET recalled_at=? "
                + "WHERE batch_milestone=? AND recalled_at IS NULL AND mail_id IN ("
                + placeholders
                + ")",
            dispatchArgs);
    check(dispatchUpdated == chunk.size(), "mail_not_recallable");
  }

  private static String protectedBatchIssuer(
      Connection connection, AdminAuth.Login user, long milestone) throws SQLException {
    var issuers =
        rows(
            connection,
            "SELECT DISTINCT actor FROM p9_gm_mail_dispatches "
                + "WHERE batch_milestone=? AND recalled_at IS NULL ORDER BY actor ASC",
            milestone);
    if (issuers.isEmpty()) {
      return "";
    }
    for (var row : issuers) {
      Object rawActor = row.get("actor");
      String issuer = rawActor == null ? "" : String.valueOf(rawActor).trim();
      if (!GmEnforcementGuards.canOperatorRevokeIssuer(connection, user, issuer)) {
        return issuer;
      }
    }
    return null;
  }

  private static String protectedMailIssuer(
      Connection connection, AdminAuth.Login user, long mailId) throws SQLException {
    var dispatches =
        rows(
            connection,
            "SELECT actor FROM p9_gm_mail_dispatches WHERE mail_id=? AND recalled_at IS NULL",
            mailId);
    if (dispatches.isEmpty()) {
      return "";
    }
    Object rawActor = dispatches.getFirst().get("actor");
    String issuer = rawActor == null ? "" : String.valueOf(rawActor).trim();
    return GmEnforcementGuards.canOperatorRevokeIssuer(connection, user, issuer) ? null : issuer;
  }

  private RecallOutcome commitRecallMailBatch(
      Connection connection, AdminAuth.Login user, String batchId, long milestone)
      throws Exception {
    GmDataOperations.ensureSchema(connection);
    check(tableExists(connection, "track2_mail"), "mail_not_recallable");
    List<Long> recalledMailIds = findRecallableBatchMailIds(connection, milestone);
    check(!recalledMailIds.isEmpty(), "mail_not_recallable");
    if (user.role() != AdminAuth.Role.SUPER_ADMIN) {
      String deniedIssuer = protectedBatchIssuer(connection, user, milestone);
      if (deniedIssuer != null) {
        return new RecallOutcome(null, true, deniedIssuer);
      }
    }
    long recalledAt = now();
    for (int start = 0; start < recalledMailIds.size(); start += RECALL_BATCH_CHUNK_SIZE) {
      int end = Math.min(start + RECALL_BATCH_CHUNK_SIZE, recalledMailIds.size());
      markRecallBatchChunk(connection, recalledMailIds.subList(start, end), milestone, recalledAt);
    }
    long auditId =
        services.audit().append(
            connection,
            user,
            "recall_mail",
            "batch:" + batchId,
            Map.of("deleted", 0, "batchId", batchId),
            recallBatchAuditAfter(batchId, recalledMailIds),
            null);
    return new RecallOutcome(
        Map.of(
            "ok", true,
            "action", "recall_mail",
            "batchId", batchId,
            "recalledCount", recalledMailIds.size(),
            "auditId", auditId),
        false,
        null);
  }

  private Map<String, Object> recallMailBatch(AdminAuth.Login user, String rawBatchId)
      throws Exception {
    String batchId = rawBatchId == null ? "" : rawBatchId.strip();
    long milestone = parseBatchMilestone(batchId);
    RecallOutcome outcome =
        services.sql().write(
            true, connection -> commitRecallMailBatch(connection, user, batchId, milestone));
    if (outcome.denied()) {
      services.deniedAudit().record(
          user,
          "recall_mail_denied",
          "batch:" + batchId,
          Map.of("deleted", 0, "batchId", batchId),
          Map.of(
              "denied", true,
              "reason", "protected_mail_issuer",
              "batchId", batchId,
              "issuer", outcome.issuer()));
      throw new AdminAuth.Denied(403);
    }
    return outcome.response();
  }


  private static void requireRecallableMail(Connection connection, long mailId)
      throws SQLException {
    check(tableExists(connection, "track2_mail"), "mail_not_recallable");
    var found =
        rows(
            connection,
            "SELECT owner FROM track2_mail WHERE id=? AND claimed=0 AND deleted=0 AND milestone<0",
            mailId);
    check(!found.isEmpty(), "mail_not_recallable");
    long activeDispatch =
        scalar(
            connection,
            "SELECT COUNT(*) FROM p9_gm_mail_dispatches WHERE mail_id=? AND recalled_at IS NULL",
            mailId);
    check(activeDispatch == 1, "mail_not_recallable");
    if (tableExists(connection, "p4_mail_delivery")) {
      long systemDeliveries =
          scalar(connection, "SELECT COUNT(*) FROM p4_mail_delivery WHERE mail_id=?", mailId);
      check(systemDeliveries == 0, "mail_not_recallable");
    }
    long owner = ((Number) found.getFirst().get("owner")).longValue();
    if (tableExists(connection, "mail_currency_meta")) {
      long blockedMeta =
          scalar(
              connection,
              "SELECT COUNT(*) FROM mail_currency_meta "
                  + "WHERE mail_id=? AND (mail_kind NOT IN ('SYSTEM','GM') OR sender_id>0)",
              mailId);
      check(blockedMeta == 0, "mail_not_recallable");
    }
    if (tableExists(connection, "mail_attachments")) {
      long heldAttachments =
          scalar(
              connection,
              "SELECT COUNT(*) FROM mail_attachments WHERE mail_id=? AND state='HELD'",
              mailId);
      check(heldAttachments == 0, "mail_not_recallable");
    }
    if (tableExists(connection, "economy_ledger_tx")) {
      long ledgerEntries =
          scalar(
              connection,
              "SELECT COUNT(*) FROM economy_ledger_tx WHERE request_key=?",
              "ordinary-mail:send:" + owner + ":" + mailId);
      check(ledgerEntries == 0, "mail_not_recallable");
    }
  }

  private RecallOutcome commitRecallMail(Connection connection, AdminAuth.Login user, long mailId)
      throws Exception {
    GmDataOperations.ensureSchema(connection);
    check(tableExists(connection, "track2_mail"), "mail_not_recallable");
    rejectEscrowMail(connection, mailId);
    requireRecallableMail(connection, mailId);
    if (user.role() != AdminAuth.Role.SUPER_ADMIN) {
      String deniedIssuer = protectedMailIssuer(connection, user, mailId);
      if (deniedIssuer != null) {
        return new RecallOutcome(null, true, deniedIssuer);
      }
    }
    int n =
        update(
            connection,
            "UPDATE track2_mail SET deleted=1 "
                + "WHERE id=? AND claimed=0 AND deleted=0 AND milestone<0 "
                + "AND EXISTS (SELECT 1 FROM p9_gm_mail_dispatches "
                + "WHERE mail_id=track2_mail.id AND recalled_at IS NULL)",
            mailId);
    check(n == 1, "mail_not_recallable");
    update(
        connection,
        "UPDATE p9_gm_mail_dispatches SET recalled_at=? "
            + "WHERE mail_id=? AND recalled_at IS NULL",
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
    return new RecallOutcome(
        Map.of("ok", true, "action", "recall_mail", "mailId", mailId, "auditId", auditId),
        false,
        null);
  }

  Map<String, Object> recallMail(AdminAuth.Login user, Map<String, String> args)
      throws Exception {
    String rawBatchId = args.get("batch_id");
    if (rawBatchId != null && !rawBatchId.isBlank()) {
      return recallMailBatch(user, rawBatchId);
    }
    long mailId = number(args, "mail_id", 1, Integer.MAX_VALUE);
    RecallOutcome outcome =
        services.sql().write(true, connection -> commitRecallMail(connection, user, mailId));
    if (outcome.denied()) {
      services.deniedAudit().record(
          user,
          "recall_mail_denied",
          "mail:" + mailId,
          Map.of("deleted", 0),
          Map.of("denied", true, "reason", "protected_mail_issuer", "issuer", outcome.issuer()));
      throw new AdminAuth.Denied(403);
    }
    return outcome.response();
  }
}
