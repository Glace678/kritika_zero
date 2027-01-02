// 【模块职责】红队验证 GM 邮件幂等键操作员联合主键隔离、30 天 TTL 读路径前置清理与旧表自动迁移。
// 【上游入口与下游输出】通过 GmMailOperations.sendMail 与 GmDataOperations.ensureSchema 在独立临时 SQLite 库中核对响应与表数据。
// 【线程模型与不变量】每个用例运行在独立临时 SQLite 库中，退出时清理临时目录，不污染工作区。
// 【安全修改指南（供人类与轻量 AI 阅读）】运行前先构建 server.jar，再编译并执行 org.jfzr.hardening.L126MailIdempotencyTest。
package org.jfzr.hardening;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Map;
import org.jfzr.admin.AdminControlPlane;
import org.jfzr.admin.AdminSupport;
import org.jfzr.data.Database;
import org.jfzr.session.SessionManager;

public final class L126MailIdempotencyTest {
  private static final long EXPIRED_OFFSET_SECONDS = 2_592_001L;
  private static int assertions;

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAIL: " + message);
    }
    assertions++;
  }

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("l126-mail-idempotency-");
    try {
      verifyCrossOperatorIsolationAndReplayConflict(dir.resolve("isolation.db"));
      verifyExpiredKeySameAndDifferentPayload(dir.resolve("ttl-expiry.db"));
      verifyLegacySinglePkMigration(dir.resolve("legacy-migration.db"));
    } finally {
      deleteTree(dir);
    }
    System.out.println("L126MailIdempotencyTest PASS assertions=" + assertions);
  }

  private static void verifyCrossOperatorIsolationAndReplayConflict(Path dbFile) throws Exception {
    try (Database db = new Database(dbFile.toString())) {
      db.applySchema();
      seedCharacters(db);
      Map<String, char[]> secrets =
          Map.of("admin", "Adm1n-Strong#2026!Hardening".toCharArray());
      try (AdminControlPlane plane = new AdminControlPlane(db, new SessionManager(), 0, secrets, true)) {
        Object mailOps = extractMailOps(plane);
        Object gmOperator = createLogin("gm_op_01", "GM_OPERATOR");
        Object superAdmin = createLogin("super_admin_01", "SUPER_ADMIN");
        String sharedKey = "weekly-comp-202701";

        // 1. GM_OPERATOR 抢注键后，SUPER_ADMIN 使用同名键发信必须成功并生成独立 batchId 与 auditId
        Map<String, Object> opRes =
            invokeSendMail(mailOps, gmOperator, mailArgs("101", "100", "运营补偿A", sharedKey));
        check(Boolean.TRUE.equals(opRes.get("ok")), "GM_OPERATOR 首次发信应成功");
        check(!Boolean.TRUE.equals(opRes.get("idempotentReplay")), "GM_OPERATOR 首次发信不应为重放");

        Map<String, Object> adminRes =
            invokeSendMail(mailOps, superAdmin, mailArgs("101", "500", "超管补偿B", sharedKey));
        check(Boolean.TRUE.equals(adminRes.get("ok")), "SUPER_ADMIN 复用同名键发信应成功");
        check(!Boolean.TRUE.equals(adminRes.get("idempotentReplay")), "SUPER_ADMIN 首次发信不应为重放");
        check(!opRes.get("batchId").equals(adminRes.get("batchId")), "跨操作员应生成独立 batchId");
        check(!opRes.get("auditId").equals(adminRes.get("auditId")), "跨操作员应生成独立 auditId");
        check(mailRowCount(db) == 2L, "跨操作员同键发信后 track2_mail 行数应为 2");

        // 2. 同操作员 30 天内同参数重放返回 idempotentReplay=true 且 track2_mail 行数不增加
        Map<String, Object> replayRes =
            invokeSendMail(mailOps, superAdmin, mailArgs("101", "500", "超管补偿B", sharedKey));
        check(Boolean.TRUE.equals(replayRes.get("idempotentReplay")), "同操作员同参数重放应返回 idempotentReplay=true");
        check(adminRes.get("batchId").equals(replayRes.get("batchId")), "重放应返回相同 batchId");
        check(adminRes.get("auditId").equals(replayRes.get("auditId")), "重放应返回相同 auditId");
        check(mailRowCount(db) == 2L, "同操作员同参数重放不得增加 track2_mail 行数");

        // 3. 同操作员 30 天内异参数复用同键抛出 idempotency_key_conflict
        assertSendMailThrows(
            mailOps,
            superAdmin,
            mailArgs("101", "999", "超管篡改参数", sharedKey),
            "idempotency_key_conflict");
        check(mailRowCount(db) == 2L, "异参数冲突后不得增加 track2_mail 行数");
      }
    }
  }

  private static void verifyExpiredKeySameAndDifferentPayload(Path dbFile) throws Exception {
    try (Database db = new Database(dbFile.toString())) {
      db.applySchema();
      seedCharacters(db);
      Map<String, char[]> secrets =
          Map.of("admin", "Adm1n-Strong#2026!Hardening".toCharArray());
      try (AdminControlPlane plane = new AdminControlPlane(db, new SessionManager(), 0, secrets, true)) {
        Object mailOps = extractMailOps(plane);
        Object superAdmin = createLogin("admin", "SUPER_ADMIN");
        String samePayloadKey = "monthly-maint-same";
        String diffPayloadKey = "monthly-maint-diff";

        // 4a. 同操作员超期 30 天后同参数复发：无其他新发信前提下正常发放新邮件（非重放）
        Map<String, Object> firstSame =
            invokeSendMail(mailOps, superAdmin, mailArgs("101", "200", "维护补偿一期", samePayloadKey));
        check(mailRowCount(db) == 1L, "首次发信后 track2_mail 行数应为 1");
        expireIdempotencyKey(db, "admin", samePayloadKey);

        Map<String, Object> secondSame =
            invokeSendMail(mailOps, superAdmin, mailArgs("101", "200", "维护补偿一期", samePayloadKey));
        check(!Boolean.TRUE.equals(secondSame.get("idempotentReplay")), "超期后同参数复发不应返回 idempotentReplay=true");
        check(!firstSame.get("batchId").equals(secondSame.get("batchId")), "超期后同参数复发应生成新 batchId");
        check(!firstSame.get("auditId").equals(secondSame.get("auditId")), "超期后同参数复发应生成新 auditId");
        check(mailRowCount(db) == 2L, "超期后同参数复发应新增邮件行");

        // 4b. 同操作员超期 30 天后异参数复发：无其他新发信前提下不报冲突、正常发信并覆盖旧行
        Map<String, Object> firstDiff =
            invokeSendMail(mailOps, superAdmin, mailArgs("101", "300", "活动补偿旧版", diffPayloadKey));
        check(mailRowCount(db) == 3L, "diffPayloadKey 首次发信后 track2_mail 行数应为 3");
        expireIdempotencyKey(db, "admin", diffPayloadKey);

        Map<String, Object> secondDiff =
            invokeSendMail(mailOps, superAdmin, mailArgs("102", "777", "活动补偿新版", diffPayloadKey));
        check(Boolean.TRUE.equals(secondDiff.get("ok")), "超期后异参数复发应正常成功");
        check(!Boolean.TRUE.equals(secondDiff.get("idempotentReplay")), "超期后异参数复发不应为重放");
        check(!firstDiff.get("batchId").equals(secondDiff.get("batchId")), "超期后异参数复发应生成新 batchId");
        check(mailRowCount(db) == 4L, "超期后异参数复发应新增邮件行");
        verifyStoredBatchId(db, "admin", diffPayloadKey, String.valueOf(secondDiff.get("batchId")));
      }
    }
  }

  private static void verifyLegacySinglePkMigration(Path dbFile) throws Exception {
    try (Database db = new Database(dbFile.toString())) {
      db.applySchema();
      long nowSec = AdminSupport.now();
      try (Connection conn = db.open()) {
        AdminSupport.update(
            conn,
            "CREATE TABLE p9_gm_mail_idempotency("
                + "idempotency_key TEXT PRIMARY KEY, "
                + "actor TEXT NOT NULL, "
                + "payload_hash TEXT NOT NULL, "
                + "batch_id TEXT NOT NULL, "
                + "batch_milestone INTEGER NOT NULL, "
                + "audit_id INTEGER NOT NULL, "
                + "sent_count INTEGER NOT NULL, "
                + "created_at INTEGER NOT NULL)");
        AdminSupport.update(
            conn,
            "INSERT INTO p9_gm_mail_idempotency("
                + "idempotency_key, actor, payload_hash, batch_id, batch_milestone, "
                + "audit_id, sent_count, created_at) VALUES(?,?,?,?,?,?,?,?)",
            "legacy-valid-key",
            "  Admin_Legacy  ",
            "hash-valid-001",
            "mail_batch_1001",
            -1001L,
            11L,
            1,
            nowSec - 60L);
        AdminSupport.update(
            conn,
            "INSERT INTO p9_gm_mail_idempotency("
                + "idempotency_key, actor, payload_hash, batch_id, batch_milestone, "
                + "audit_id, sent_count, created_at) VALUES(?,?,?,?,?,?,?,?)",
            "legacy-expired-key",
            "OldOp",
            "hash-expired-002",
            "mail_batch_1002",
            -1002L,
            12L,
            1,
            nowSec - EXPIRED_OFFSET_SECONDS);

        invokeEnsureSchema(conn);
        invokeEnsureSchema(conn); // 二次调用验证幂等性

        assertCompositePrimaryKeyAndIndex(conn);
        long totalRows = AdminSupport.scalar(conn, "SELECT COUNT(*) FROM p9_gm_mail_idempotency");
        check(totalRows == 1L, "迁移后应仅保留未过期有效历史行, got=" + totalRows);

        var rows =
            AdminSupport.rows(
                conn,
                "SELECT actor_key, idempotency_key, actor, batch_id FROM p9_gm_mail_idempotency");
        check(rows.size() == 1, "应保留 1 条未过期历史记录");
        check("admin_legacy".equals(rows.getFirst().get("actor_key")), "旧行 actor_key 应按规范化小写去空白迁移");
        check("legacy-valid-key".equals(rows.getFirst().get("idempotency_key")), "旧行 idempotency_key 应保持不变");
        check("mail_batch_1001".equals(rows.getFirst().get("batch_id")), "旧行 batch_id 应完整保留");

        // 迁移后不同操作员可写入同名 idempotency_key
        AdminSupport.update(
            conn,
            "INSERT INTO p9_gm_mail_idempotency("
                + "actor_key, idempotency_key, actor, payload_hash, batch_id, batch_milestone, "
                + "audit_id, sent_count, created_at) VALUES(?,?,?,?,?,?,?,?,?)",
            "other_op",
            "legacy-valid-key",
            "other_op",
            "hash-other-003",
            "mail_batch_1003",
            -1003L,
            13L,
            1,
            nowSec);
        check(
            AdminSupport.scalar(conn, "SELECT COUNT(*) FROM p9_gm_mail_idempotency") == 2L,
            "迁移为联合主键后不同 actor_key 应允许共存同名 idempotency_key");
      }
    }
  }

  private static void assertCompositePrimaryKeyAndIndex(Connection conn) throws Exception {
    Map<String, Integer> pkOrder = new HashMap<>();
    for (var col : AdminSupport.rows(conn, "PRAGMA table_info(p9_gm_mail_idempotency)")) {
      int pk = ((Number) col.get("pk")).intValue();
      if (pk > 0) {
        pkOrder.put(String.valueOf(col.get("name")), pk);
      }
    }
    check(pkOrder.size() == 2, "联合主键列数应为 2, got=" + pkOrder);
    check(Integer.valueOf(1).equals(pkOrder.get("actor_key")), "actor_key 应为联合主键第 1 列");
    check(Integer.valueOf(2).equals(pkOrder.get("idempotency_key")), "idempotency_key 应为联合主键第 2 列");
    long idxCount =
        AdminSupport.scalar(
            conn,
            "SELECT COUNT(*) FROM sqlite_master WHERE type='index' "
                + "AND tbl_name='p9_gm_mail_idempotency' "
                + "AND name='idx_p9_gm_mail_idempotency_created_at'");
    check(idxCount == 1L, "迁移后应存在 idx_p9_gm_mail_idempotency_created_at 索引");
  }

  private static void expireIdempotencyKey(Database db, String actorKey, String key)
      throws Exception {
    try (Connection conn = db.open()) {
      int updated =
          AdminSupport.update(
              conn,
              "UPDATE p9_gm_mail_idempotency SET created_at=? WHERE actor_key=? AND idempotency_key=?",
              AdminSupport.now() - EXPIRED_OFFSET_SECONDS,
              actorKey,
              key);
      check(updated == 1, "应成功将幂等记录时间戳回拨至超期 30 天");
    }
  }

  private static void verifyStoredBatchId(
      Database db, String actorKey, String key, String expectedBatchId) throws Exception {
    try (Connection conn = db.open()) {
      var rows =
          AdminSupport.rows(
              conn,
              "SELECT batch_id FROM p9_gm_mail_idempotency WHERE actor_key=? AND idempotency_key=?",
              actorKey,
              key);
      check(rows.size() == 1, "超期覆盖后应仅存在 1 条新幂等记录");
      check(
          expectedBatchId.equals(rows.getFirst().get("batch_id")),
          "旧过期行应被清理并替换为最新 batchId");
    }
  }

  private static Map<String, String> mailArgs(
      String owner, String gold, String title, String idempotencyKey) {
    return Map.of(
        "owner", owner,
        "gold", gold,
        "title", title,
        "idempotency_key", idempotencyKey);
  }

  @SuppressWarnings("unchecked")
  private static Map<String, Object> invokeSendMail(
      Object mailOps, Object login, Map<String, String> args) throws Exception {
    Method sendMail =
        mailOps.getClass().getDeclaredMethod("sendMail", login.getClass(), Map.class);
    sendMail.setAccessible(true);
    return (Map<String, Object>) sendMail.invoke(mailOps, login, args);
  }

  private static void assertSendMailThrows(
      Object mailOps, Object login, Map<String, String> args, String expectedMessage)
      throws Exception {
    boolean matched = false;
    try {
      invokeSendMail(mailOps, login, args);
    } catch (InvocationTargetException ex) {
      Throwable cause = ex.getCause();
      matched =
          cause instanceof IllegalArgumentException && expectedMessage.equals(cause.getMessage());
    }
    check(matched, "预期抛出 IllegalArgumentException(" + expectedMessage + ")");
  }

  private static void invokeEnsureSchema(Connection conn) throws Exception {
    Class<?> dataOpsClass = Class.forName("org.jfzr.admin.GmDataOperations");
    Method ensureSchema = dataOpsClass.getDeclaredMethod("ensureSchema", Connection.class);
    ensureSchema.setAccessible(true);
    ensureSchema.invoke(null, conn);
  }

  private static Object extractMailOps(AdminControlPlane plane) throws Exception {
    Field gmField = AdminControlPlane.class.getDeclaredField("gm");
    gmField.setAccessible(true);
    Object gm = gmField.get(plane);
    Field mailField = gm.getClass().getDeclaredField("mail");
    mailField.setAccessible(true);
    return mailField.get(gm);
  }

  private static Object createLogin(String username, String roleName) throws Exception {
    Class<?> roleClass = Class.forName("org.jfzr.admin.AdminAuth$Role");
    Object role = null;
    for (Object constant : roleClass.getEnumConstants()) {
      if (roleName.equals(((Enum<?>) constant).name())) {
        role = constant;
        break;
      }
    }
    if (role == null) {
      throw new IllegalStateException("Missing enum constant: " + roleName);
    }
    Class<?> loginClass = Class.forName("org.jfzr.admin.AdminAuth$Login");
    Constructor<?> ctor =
        loginClass.getDeclaredConstructor(
            String.class, roleClass, String.class, long.class, String.class);
    ctor.setAccessible(true);
    return ctor.newInstance(username, role, "csrf-token-test-1234", 9_999_999_999L, "127.0.0.1");
  }

  private static void seedCharacters(Database db) throws Exception {
    try (Connection conn = db.open()) {
      AdminSupport.update(conn, "INSERT INTO account(id,login,cash_point) VALUES(1,'p1',0)");
      AdminSupport.update(conn, "INSERT INTO account(id,login,cash_point) VALUES(2,'p2',0)");
      AdminSupport.update(
          conn,
          "INSERT INTO game_character(id,account_id,slot_index,name,level,class_id,exp,gold) "
              + "VALUES(101,1,0,'Hero101',30,1,0,1000)");
      AdminSupport.update(
          conn,
          "INSERT INTO game_character(id,account_id,slot_index,name,level,class_id,exp,gold) "
              + "VALUES(102,2,0,'Hero102',25,2,0,1000)");
    }
  }

  private static long mailRowCount(Database db) throws Exception {
    try (Connection conn = db.open()) {
      long exists =
          AdminSupport.scalar(
              conn, "SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name='track2_mail'");
      if (exists == 0L) {
        return 0L;
      }
      return AdminSupport.scalar(conn, "SELECT COUNT(*) FROM track2_mail");
    }
  }

  private static void deleteTree(Path root) throws Exception {
    if (!Files.exists(root)) {
      return;
    }
    try (var stream = Files.walk(root)) {
      for (Path path : stream.sorted(Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(path);
      }
    }
  }
}
