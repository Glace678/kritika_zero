import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.jfzr.admin.AdminControlPlane;
import org.jfzr.admin.AdminSupport;
import org.jfzr.admin.LiveGmOperator;
import org.jfzr.admin.SqliteWriteBatchEngine;
import org.jfzr.data.Database;
import org.jfzr.session.SessionManager;

/**
 * Adversarial regression covering:
 * 1) Empty-DB recallMailBatch returns mail_not_recallable instead of raw SQLException.
 * 2) Mixed claimed+deleted vs unclaimed batch mail recall reconciles track2_mail and
 *    p9_gm_mail_dispatches accurately, excludes protected mails, and handles >500 chunking.
 * 3) Orphan character edit fails with account_not_found without audit, rollbackToken, or quota use.
 * 4) Rolled-back editCharacter transactions do not deduct in-memory edit quota.
 * 5) GmCharacterEditQuota rejects negative deltas and saturates safely against overflow.
 */
public final class GmMailRecallAndCharEditIntegrityRegression {
  private static int assertions;

  private static void ok(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAIL: " + message);
    }
    assertions++;
  }

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("gm-mail-recall-char-edit-integrity-");
    try {
      verifyEmptyDbBatchRecall(dir);
      verifyMixedBatchRecallLedgerReconciliation(dir);
      verifyProtectedMailExcludedFromBatchRecall(dir);
      verifyChunkedLargeBatchRecall(dir);
      verifyOrphanCharacterEditRejected(dir);
      verifyRolledBackCharacterEditDoesNotConsumeQuota(dir);
      verifyQuotaNegativeDeltaAndOverflowGuards();
      verifyMailIdempotencyCrossOperatorAndExpiredTtl(dir);
      verifyLegacySinglePkMailIdempotencyMigration(dir);
    } finally {
      cleanDir(dir);
    }
    System.out.println(
        "PASS GmMailRecallAndCharEditIntegrityRegression assertions=" + assertions);
  }

  private static void verifyEmptyDbBatchRecall(Path dir) throws Exception {
    Path dbFile = dir.resolve("empty-recall.db");
    try (Database db = new Database(dbFile.toString());
        SqliteWriteBatchEngine sql = new SqliteWriteBatchEngine(db, 5, 2)) {
      db.applySchema();
      LiveGmOperator gm = new LiveGmOperator(db, new SessionManager(), sql);
      Object adminLogin = createAdminLogin("admin", "SUPER_ADMIN");
      Method execute = findExecuteMethod();
      Throwable thrown =
          invokeExpectingFailure(
              execute,
              gm,
              adminLogin,
              Map.of("action", "recall_mail", "batch_id", "mail_batch_1"));
      ok(
          thrown instanceof IllegalArgumentException
              && "mail_not_recallable".equals(thrown.getMessage()),
          "empty DB recallMailBatch must throw IllegalArgumentException(mail_not_recallable), got="
              + thrown);
    }
  }

  private static void verifyMixedBatchRecallLedgerReconciliation(Path dir) throws Exception {
    Path dbFile = dir.resolve("mixed-recall.db");
    try (Database db = new Database(dbFile.toString());
        SqliteWriteBatchEngine sql = new SqliteWriteBatchEngine(db, 5, 2)) {
      db.applySchema();
      seedThreeCharacters(db);
      LiveGmOperator gm = new LiveGmOperator(db, new SessionManager(), sql);
      Object adminLogin = createAdminLogin("admin", "SUPER_ADMIN");
      Method execute = findExecuteMethod();

      @SuppressWarnings("unchecked")
      Map<String, Object> sendRes =
          (Map<String, Object>)
              execute.invoke(
                  gm,
                  adminLogin,
                  Map.of(
                      "action", "send_mail", "owner", "0", "title", "BatchReward", "gold", "500"));
      String batchId = String.valueOf(sendRes.get("batchId"));
      long milestone = -Long.parseLong(batchId.substring("mail_batch_".length()));

      // Simulate player 10 claiming and deleting their mail before GM batch recall
      long claimedMailId;
      try (var conn = db.open()) {
        claimedMailId =
            AdminSupport.scalar(
                conn,
                "SELECT id FROM track2_mail WHERE milestone=? AND owner=10",
                milestone);
        int updated =
            AdminSupport.update(
                conn,
                "UPDATE track2_mail SET claimed=1, deleted=1 WHERE id=?",
                claimedMailId);
        ok(updated == 1, "marked owner=10 mail as claimed and deleted");
      }

      @SuppressWarnings("unchecked")
      Map<String, Object> recallRes =
          (Map<String, Object>)
              execute.invoke(
                  gm, adminLogin, Map.of("action", "recall_mail", "batch_id", batchId));
      ok(
          Boolean.TRUE.equals(recallRes.get("ok"))
              && ((Number) recallRes.get("recalledCount")).intValue() == 2,
          "recalledCount must be 2, got=" + recallRes);

      try (var conn = db.open()) {
        long ledgerRecalled =
            AdminSupport.scalar(
                conn,
                "SELECT COUNT(*) FROM p9_gm_mail_dispatches "
                    + "WHERE batch_milestone=? AND recalled_at IS NOT NULL",
                milestone);
        ok(ledgerRecalled == 2, "ledger recalled_at IS NOT NULL must be 2, got=" + ledgerRecalled);

        long claimedMarkedRecalled =
            AdminSupport.scalar(
                conn,
                "SELECT COUNT(*) FROM p9_gm_mail_dispatches "
                    + "WHERE mail_id=? AND recalled_at IS NOT NULL",
                claimedMailId);
        ok(
            claimedMarkedRecalled == 0,
            "claimed+deleted mail must keep recalled_at IS NULL, got=" + claimedMarkedRecalled);

        long unclaimedDeleted =
            AdminSupport.scalar(
                conn,
                "SELECT COUNT(*) FROM track2_mail "
                    + "WHERE milestone=? AND claimed=0 AND deleted=1",
                milestone);
        ok(unclaimedDeleted == 2, "unclaimed mails marked deleted=1 must be 2");
      }

      Throwable repeat =
          invokeExpectingFailure(
              execute, gm, adminLogin, Map.of("action", "recall_mail", "batch_id", batchId));
      ok(
          repeat instanceof IllegalArgumentException
              && "mail_not_recallable".equals(repeat.getMessage()),
          "repeat batch recall must throw mail_not_recallable, got=" + repeat);
    }
  }

  private static void verifyProtectedMailExcludedFromBatchRecall(Path dir) throws Exception {
    Path dbFile = dir.resolve("protected-recall.db");
    try (Database db = new Database(dbFile.toString());
        SqliteWriteBatchEngine sql = new SqliteWriteBatchEngine(db, 5, 2)) {
      db.applySchema();
      seedThreeCharacters(db);
      LiveGmOperator gm = new LiveGmOperator(db, new SessionManager(), sql);
      Object adminLogin = createAdminLogin("admin", "SUPER_ADMIN");
      Method execute = findExecuteMethod();

      @SuppressWarnings("unchecked")
      Map<String, Object> sendRes =
          (Map<String, Object>)
              execute.invoke(
                  gm,
                  adminLogin,
                  Map.of(
                      "action",
                      "send_mail",
                      "owner",
                      "0",
                      "title",
                      "ProtectedBatch",
                      "gold",
                      "100"));
      String batchId = String.valueOf(sendRes.get("batchId"));
      long milestone = -Long.parseLong(batchId.substring("mail_batch_".length()));

      long protectedDeliveryId;
      long protectedMetaId;
      try (var conn = db.open()) {
        AdminSupport.update(
            conn, "CREATE TABLE IF NOT EXISTS p4_mail_delivery(mail_id INTEGER PRIMARY KEY)");
        AdminSupport.update(
            conn,
            "CREATE TABLE IF NOT EXISTS mail_currency_meta("
                + "mail_id INTEGER PRIMARY KEY, mail_kind TEXT, sender_id INTEGER)");
        protectedDeliveryId =
            AdminSupport.scalar(
                conn, "SELECT id FROM track2_mail WHERE milestone=? AND owner=10", milestone);
        protectedMetaId =
            AdminSupport.scalar(
                conn, "SELECT id FROM track2_mail WHERE milestone=? AND owner=20", milestone);
        AdminSupport.update(
            conn, "INSERT INTO p4_mail_delivery(mail_id) VALUES(?)", protectedDeliveryId);
        AdminSupport.update(
            conn,
            "INSERT INTO mail_currency_meta(mail_id, mail_kind, sender_id) VALUES(?,?,?)",
            protectedMetaId,
            "PLAYER",
            10);
      }

      @SuppressWarnings("unchecked")
      Map<String, Object> recallRes =
          (Map<String, Object>)
              execute.invoke(
                  gm, adminLogin, Map.of("action", "recall_mail", "batch_id", batchId));
      ok(
          ((Number) recallRes.get("recalledCount")).intValue() == 1,
          "only 1 unprotected mail should be recalled, got=" + recallRes);

      try (var conn = db.open()) {
        ok(
            AdminSupport.scalar(conn, "SELECT deleted FROM track2_mail WHERE id=?", protectedDeliveryId)
                == 0,
            "p4_mail_delivery protected mail must not be deleted");
        ok(
            AdminSupport.scalar(conn, "SELECT deleted FROM track2_mail WHERE id=?", protectedMetaId)
                == 0,
            "mail_currency_meta protected mail must not be deleted");
        ok(
            AdminSupport.scalar(
                    conn,
                    "SELECT COUNT(*) FROM p9_gm_mail_dispatches "
                        + "WHERE batch_milestone=? AND recalled_at IS NOT NULL",
                    milestone)
                == 1,
            "only 1 dispatch row should have recalled_at set");
      }
    }
  }

  private static void verifyChunkedLargeBatchRecall(Path dir) throws Exception {
    Path dbFile = dir.resolve("chunked-recall.db");
    try (Database db = new Database(dbFile.toString());
        SqliteWriteBatchEngine sql = new SqliteWriteBatchEngine(db, 5, 2)) {
      db.applySchema();
      try (var conn = db.open()) {
        AdminSupport.update(
            conn, "INSERT INTO account(id,login,cash_point) VALUES(1,'bulk_acc',0)");
        for (int i = 1; i <= 505; i++) {
          AdminSupport.update(
              conn,
              "INSERT INTO game_character(id,account_id,slot_index,name,level,class_id,exp,gold) "
                  + "VALUES(?,1,?,?,10,1,0,0)",
              i,
              i,
              "Hero" + i);
        }
      }
      LiveGmOperator gm = new LiveGmOperator(db, new SessionManager(), sql);
      Object adminLogin = createAdminLogin("admin", "SUPER_ADMIN");
      Method execute = findExecuteMethod();

      @SuppressWarnings("unchecked")
      Map<String, Object> sendRes =
          (Map<String, Object>)
              execute.invoke(
                  gm,
                  adminLogin,
                  Map.of("action", "send_mail", "owner", "0", "title", "BulkBatch", "gold", "10"));
      String batchId = String.valueOf(sendRes.get("batchId"));
      long milestone = -Long.parseLong(batchId.substring("mail_batch_".length()));

      @SuppressWarnings("unchecked")
      Map<String, Object> recallRes =
          (Map<String, Object>)
              execute.invoke(
                  gm, adminLogin, Map.of("action", "recall_mail", "batch_id", batchId));
      ok(
          ((Number) recallRes.get("recalledCount")).intValue() == 505,
          "505 mails should be recalled across chunks, got=" + recallRes);

      try (var conn = db.open()) {
        ok(
            AdminSupport.scalar(
                    conn,
                    "SELECT COUNT(*) FROM p9_gm_mail_dispatches "
                        + "WHERE batch_milestone=? AND recalled_at IS NOT NULL",
                    milestone)
                == 505,
            "all 505 dispatch rows must have recalled_at set");
      }
    }
  }

  private static void verifyOrphanCharacterEditRejected(Path dir) throws Exception {
    Path dbFile = dir.resolve("orphan-char.db");
    try (Database db = new Database(dbFile.toString());
        SqliteWriteBatchEngine sql = new SqliteWriteBatchEngine(db, 5, 2)) {
      db.applySchema();
      try (var conn = db.open()) {
        // Insert character pointing to missing account_id=999
        AdminSupport.update(conn, "PRAGMA foreign_keys=OFF");
        AdminSupport.update(
            conn,
            "INSERT INTO game_character(id,account_id,slot_index,name,level,class_id,exp,gold) "
                + "VALUES(77,999,0,'OrphanHero',20,1,100,5000)");
      }
      LiveGmOperator gm = new LiveGmOperator(db, new SessionManager(), sql);
      Object adminLogin = createAdminLogin("admin", "SUPER_ADMIN");
      Method execute = findExecuteMethod();

      Throwable thrown =
          invokeExpectingFailure(
              execute,
              gm,
              adminLogin,
              Map.of("action", "edit_character", "id", "77", "gold", "9000", "cash_point", "300"));
      ok(
          thrown instanceof IllegalArgumentException
              && "account_not_found".equals(thrown.getMessage()),
          "orphan character edit must throw account_not_found, got=" + thrown);

      try (var conn = db.open()) {
        ok(
            AdminSupport.scalar(conn, "SELECT gold FROM game_character WHERE id=77") == 5000L,
            "orphan character gold must remain unchanged");
        ok(
            AdminSupport.scalar(conn, "SELECT COUNT(*) FROM p9_admin_audit_log") == 0,
            "orphan character rejection must write no audit rows");
      }

      // Also verify missing character still returns character_not_found
      Throwable missingChar =
          invokeExpectingFailure(
              execute,
              gm,
              adminLogin,
              Map.of("action", "edit_character", "id", "8888", "gold", "100"));
      ok(
          missingChar instanceof IllegalArgumentException
              && "character_not_found".equals(missingChar.getMessage()),
          "missing character must still throw character_not_found, got=" + missingChar);
    }
  }

  private static void verifyRolledBackCharacterEditDoesNotConsumeQuota(Path dir) throws Exception {
    Path dbFile = dir.resolve("rollback-quota.db");
    try (Database db = new Database(dbFile.toString())) {
      db.applySchema();
      seedThreeCharacters(db);

      var secrets =
          Map.of(
              "admin", "Adm1n-Strong#2026!Quota".toCharArray(),
              "operator", "Oper-Strong#2026!Quota".toCharArray());
      try (var plane = new AdminControlPlane(db, new SessionManager(), 0, secrets, true)) {
        String base = "http://127.0.0.1:" + plane.port();
        HttpClient client = HttpClient.newHttpClient();
        var loginRes =
            post(
                client,
                base + "/api/login",
                null,
                null,
                form("user", "admin", "password", "Adm1n-Strong#2026!Quota"));
        ok(loginRes.statusCode() == 200, "admin login 200");
        String cookie = extractCookie(loginRes);
        String csrf = extractJsonString(loginRes.body(), "csrf");

        // Trigger a transaction failure right when writing edit_character audit (after quota check)
        try (var conn = db.open()) {
          AdminSupport.update(
              conn,
              "CREATE TRIGGER fail_edit_audit BEFORE INSERT ON p9_admin_audit_log "
                  + "WHEN NEW.action = 'edit_character' "
                  + "BEGIN SELECT RAISE(ABORT, 'simulated_commit_failure'); END");
        }

        // Attempt 3 failing edits of +600M gold each (total 1.8B > SUPER_ADMIN 1B window limit)
        for (int i = 0; i < 3; i++) {
          var failRes =
              post(
                  client,
                  base + "/api/gm",
                  cookie,
                  csrf,
                  form(
                      "action", "edit_character",
                      "id", "10",
                      "gold", "600005000"));
          ok(
              failRes.statusCode() == 500,
              "simulated commit failure attempt "
                  + i
                  + " must hit trigger (HTTP 500), got="
                  + failRes.statusCode()
                  + " body="
                  + failRes.body());
        }

        // Drop failure trigger: admin must still have full 1B gold delta quota available
        try (var conn = db.open()) {
          AdminSupport.update(conn, "DROP TRIGGER fail_edit_audit");
          ok(
              AdminSupport.scalar(conn, "SELECT gold FROM game_character WHERE id=10") == 5000L,
              "rolled-back edits must not mutate gold");
        }

        var okRes =
            post(
                client,
                base + "/api/gm",
                cookie,
                csrf,
                form("action", "edit_character", "id", "10", "gold", "600005000"));
        ok(
            okRes.statusCode() == 200 && okRes.body().contains("\"ok\":true"),
            "valid edit after rolled-back failures must succeed without quota loss, got="
                + okRes.statusCode()
                + " body="
                + okRes.body());
      }
    }
  }

  private static void verifyQuotaNegativeDeltaAndOverflowGuards() throws Exception {
    Class<?> quotaClass = Class.forName("org.jfzr.admin.GmCharacterEditQuota");
    Constructor<?> ctor = quotaClass.getDeclaredConstructor(long.class);
    ctor.setAccessible(true);
    long windowNs = TimeUnit.SECONDS.toNanos(10);
    Object quota = ctor.newInstance(windowNs);

    Class<?> loginClass = Class.forName("org.jfzr.admin.AdminAuth$Login");
    Method checkRejection =
        quotaClass.getDeclaredMethod(
            "checkRejection", loginClass, long.class, long.class, long.class);
    checkRejection.setAccessible(true);
    Method record =
        quotaClass.getDeclaredMethod("record", loginClass, long.class, long.class, long.class);
    record.setAccessible(true);

    Object operator = createAdminLogin("op_neg", "GM_OPERATOR");
    long t0 = 1_000_000_000L;

    // Negative goldDelta and cashDelta must throw IllegalArgumentException("invalid_quota_delta")
    for (long[] bad :
        new long[][] {
          {-1L, 0L},
          {0L, -1L},
          {Long.MIN_VALUE, 0L},
          {0L, Long.MIN_VALUE},
          {-50_000_000L, -100_000L}
        }) {
      Throwable checkErr =
          invokeExpectingFailure(checkRejection, quota, operator, bad[0], bad[1], t0);
      ok(
          checkErr instanceof IllegalArgumentException
              && "invalid_quota_delta".equals(checkErr.getMessage()),
          "checkRejection must reject negative delta (" + bad[0] + "," + bad[1] + "), got=" + checkErr);

      Throwable recErr = invokeExpectingFailure(record, quota, operator, bad[0], bad[1], t0);
      ok(
          recErr instanceof IllegalArgumentException
              && "invalid_quota_delta".equals(recErr.getMessage()),
          "record must reject negative delta (" + bad[0] + "," + bad[1] + "), got=" + recErr);
    }

    // Valid usage followed by rejected negative record must not reduce accumulated totals
    record.invoke(quota, operator, 40_000_000L, 0L, t0);
    Throwable negAfter = invokeExpectingFailure(record, quota, operator, -30_000_000L, 0L, t0 + 1);
    ok(negAfter instanceof IllegalArgumentException, "negative record after valid usage rejected");
    Object reason = checkRejection.invoke(quota, operator, 20_000_000L, 0L, t0 + 2);
    ok(
        "gold_delta".equals(reason),
        "accumulated gold_delta must remain 40M and reject +20M, got=" + reason);

    // Saturating addition must not overflow to negative and must reset after expiry
    Object overflowUser = createAdminLogin("op_overflow", "GM_OPERATOR");
    record.invoke(quota, overflowUser, Long.MAX_VALUE - 5L, Long.MAX_VALUE - 5L, t0);
    record.invoke(quota, overflowUser, 100L, 100L, t0 + 1);
    Object saturatedReason = checkRejection.invoke(quota, overflowUser, 1L, 0L, t0 + 2);
    ok(
        "gold_delta".equals(saturatedReason),
        "saturated total must still reject positive delta, got=" + saturatedReason);
    Object afterExpiry =
        checkRejection.invoke(quota, overflowUser, 1000L, 1000L, t0 + windowNs + 10L);
    ok(afterExpiry == null, "quota must reset cleanly after window expiry, got=" + afterExpiry);
  }

  private static void verifyMailIdempotencyCrossOperatorAndExpiredTtl(Path dir) throws Exception {
    Path dbFile = dir.resolve("mail-idem-isolation-ttl.db");
    try (Database db = new Database(dbFile.toString());
        SqliteWriteBatchEngine sql = new SqliteWriteBatchEngine(db, 5, 2)) {
      db.applySchema();
      seedThreeCharacters(db);
      LiveGmOperator gm = new LiveGmOperator(db, new SessionManager(), sql);
      Object operatorLogin = createAdminLogin("op_alpha", "GM_OPERATOR");
      Object adminLogin = createAdminLogin("admin", "SUPER_ADMIN");
      Object adminVariantLogin = createAdminLogin("  Admin  ", "SUPER_ADMIN");
      Method execute = findExecuteMethod();

      // 1) GM_OPERATOR uses key "daily-2026"; SUPER_ADMIN using the same key must succeed.
      @SuppressWarnings("unchecked")
      Map<String, Object> opSend =
          (Map<String, Object>)
              execute.invoke(
                  gm,
                  operatorLogin,
                  Map.of(
                      "action", "send_mail",
                      "owner", "10",
                      "title", "OpDaily",
                      "gold", "100",
                      "idempotency_key", "daily-2026"));
      ok(
          Boolean.TRUE.equals(opSend.get("ok")) && !Boolean.TRUE.equals(opSend.get("idempotentReplay")),
          "GM_OPERATOR send with daily-2026 must succeed, got=" + opSend);

      @SuppressWarnings("unchecked")
      Map<String, Object> adminSend =
          (Map<String, Object>)
              execute.invoke(
                  gm,
                  adminLogin,
                  Map.of(
                      "action", "send_mail",
                      "owner", "20",
                      "title", "AdminDaily",
                      "gold", "500",
                      "idempotency_key", "daily-2026"));
      ok(
          Boolean.TRUE.equals(adminSend.get("ok"))
              && !Boolean.TRUE.equals(adminSend.get("idempotentReplay"))
              && !String.valueOf(opSend.get("batchId")).equals(String.valueOf(adminSend.get("batchId"))),
          "SUPER_ADMIN send with same daily-2026 key must succeed independently, got=" + adminSend);

      // Same actor with whitespace/case variant replays cleanly via normalizeAccountKey
      @SuppressWarnings("unchecked")
      Map<String, Object> adminVariantReplay =
          (Map<String, Object>)
              execute.invoke(
                  gm,
                  adminVariantLogin,
                  Map.of(
                      "action", "send_mail",
                      "owner", "20",
                      "title", "AdminDaily",
                      "gold", "500",
                      "idempotency_key", "daily-2026"));
      ok(
          Boolean.TRUE.equals(adminVariantReplay.get("idempotentReplay"))
              && String.valueOf(adminSend.get("batchId"))
                  .equals(String.valueOf(adminVariantReplay.get("batchId"))),
          "whitespace/case variant of same actor must replay cleanly, got=" + adminVariantReplay);

      // Same actor with different payload within TTL still throws idempotency_key_conflict
      Throwable sameActorConflict =
          invokeExpectingFailure(
              execute,
              gm,
              adminLogin,
              Map.of(
                  "action", "send_mail",
                  "owner", "20",
                  "title", "AdminDailyChanged",
                  "gold", "999",
                  "idempotency_key", "daily-2026"));
      ok(
          sameActorConflict instanceof IllegalArgumentException
              && "idempotency_key_conflict".equals(sameActorConflict.getMessage()),
          "same actor conflicting payload within TTL must throw idempotency_key_conflict, got="
              + sameActorConflict);

      // 2) Record from 34 days ago (> 30d TTL) must allow reuse without conflict
      long expiredAt = AdminSupport.now() - 34L * 86_400L;
      try (var conn = db.open()) {
        AdminSupport.update(
            conn,
            "INSERT INTO p9_gm_mail_idempotency("
                + "idempotency_key, actor, payload_hash, batch_id, batch_milestone, "
                + "audit_id, sent_count, created_at) VALUES(?,?,?,?,?,?,?,?)",
            "expired-key-34d",
            "admin",
            "stale-hash-from-34-days-ago",
            "mail_batch_42",
            -42L,
            1L,
            1,
            expiredAt);
      }

      @SuppressWarnings("unchecked")
      Map<String, Object> reusedExpired =
          (Map<String, Object>)
              execute.invoke(
                  gm,
                  adminLogin,
                  Map.of(
                      "action", "send_mail",
                      "owner", "30",
                      "title", "FreshAfter34d",
                      "gold", "777",
                      "idempotency_key", "expired-key-34d"));
      ok(
          Boolean.TRUE.equals(reusedExpired.get("ok"))
              && !Boolean.TRUE.equals(reusedExpired.get("idempotentReplay"))
              && !"mail_batch_42".equals(String.valueOf(reusedExpired.get("batchId"))),
          "34-day expired idempotency key must be reusable without conflict, got=" + reusedExpired);

      try (var conn = db.open()) {
        long freshCreatedAt =
            AdminSupport.scalar(
                conn,
                "SELECT created_at FROM p9_gm_mail_idempotency "
                    + "WHERE actor='admin' AND idempotency_key='expired-key-34d'");
        ok(
            freshCreatedAt > expiredAt,
            "reused expired key row must be overwritten with fresh created_at");
      }
    }
  }

  private static void verifyLegacySinglePkMailIdempotencyMigration(Path dir) throws Exception {
    Path dbFile = dir.resolve("mail-idem-legacy-migrate.db");
    long nowSec = AdminSupport.now();
    try (Database db = new Database(dbFile.toString());
        SqliteWriteBatchEngine sql = new SqliteWriteBatchEngine(db, 5, 2)) {
      db.applySchema();
      seedThreeCharacters(db);
      // Pre-create legacy single-column PK table with mixed-case/padded actor and expired row
      try (var conn = db.open()) {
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
            "legacy-live-key",
            "  Admin  ",
            "legacy-live-hash",
            "mail_batch_1001",
            -1001L,
            10L,
            1,
            nowSec - 60L);
        AdminSupport.update(
            conn,
            "INSERT INTO p9_gm_mail_idempotency("
                + "idempotency_key, actor, payload_hash, batch_id, batch_milestone, "
                + "audit_id, sent_count, created_at) VALUES(?,?,?,?,?,?,?,?)",
            "legacy-expired-key",
            "Operator",
            "legacy-expired-hash",
            "mail_batch_1002",
            -1002L,
            11L,
            1,
            nowSec - 35L * 86_400L);
      }

      LiveGmOperator gm = new LiveGmOperator(db, new SessionManager(), sql);
      Object operatorLogin = createAdminLogin("operator", "GM_OPERATOR");
      Method execute = findExecuteMethod();

      // Triggers ensureSchema -> migrateMailIdempotencyCompositePk; operator can also use legacy-live-key
      @SuppressWarnings("unchecked")
      Map<String, Object> opSend =
          (Map<String, Object>)
              execute.invoke(
                  gm,
                  operatorLogin,
                  Map.of(
                      "action", "send_mail",
                      "owner", "10",
                      "title", "PostMigrate",
                      "gold", "50",
                      "idempotency_key", "legacy-live-key"));
      ok(
          Boolean.TRUE.equals(opSend.get("ok")) && !Boolean.TRUE.equals(opSend.get("idempotentReplay")),
          "operator send using legacy-live-key after composite PK migration must succeed, got="
              + opSend);

      try (var conn = db.open()) {
        long migratedAdminCount =
            AdminSupport.scalar(
                conn,
                "SELECT COUNT(*) FROM p9_gm_mail_idempotency "
                    + "WHERE actor='admin' AND idempotency_key='legacy-live-key'");
        ok(
            migratedAdminCount == 1,
            "legacy padded/mixed-case actor must be normalized to 'admin' after migration");

        long expiredRemaining =
            AdminSupport.scalar(
                conn,
                "SELECT COUNT(*) FROM p9_gm_mail_idempotency WHERE idempotency_key='legacy-expired-key'");
        ok(expiredRemaining == 0, "expired legacy row must be skipped during migration");

        long totalLiveKeyRows =
            AdminSupport.scalar(
                conn,
                "SELECT COUNT(*) FROM p9_gm_mail_idempotency WHERE idempotency_key='legacy-live-key'");
        ok(
            totalLiveKeyRows == 2,
            "composite PK must allow both admin and operator rows for legacy-live-key");
      }

      // Also verify deduplication of un-normalized actor variants keeps latest created_at
      try (var conn = db.open()) {
        AdminSupport.update(
            conn,
            "INSERT INTO p9_gm_mail_idempotency("
                + "idempotency_key, actor, payload_hash, batch_id, batch_milestone, "
                + "audit_id, sent_count, created_at) VALUES(?,?,?,?,?,?,?,?)",
            "dedup-key",
            "Admin",
            "older-hash",
            "mail_batch_2001",
            -2001L,
            20L,
            1,
            nowSec - 120L);
        AdminSupport.update(
            conn,
            "INSERT INTO p9_gm_mail_idempotency("
                + "idempotency_key, actor, payload_hash, batch_id, batch_milestone, "
                + "audit_id, sent_count, created_at) VALUES(?,?,?,?,?,?,?,?)",
            "dedup-key",
            "  admin  ",
            "newer-hash",
            "mail_batch_2002",
            -2002L,
            21L,
            1,
            nowSec - 10L);
        Method ensureSchema =
            Class.forName("org.jfzr.admin.GmDataOperations")
                .getDeclaredMethod("ensureSchema", java.sql.Connection.class);
        ensureSchema.setAccessible(true);
        ensureSchema.invoke(null, conn);

        long dedupCount =
            AdminSupport.scalar(
                conn,
                "SELECT COUNT(*) FROM p9_gm_mail_idempotency WHERE idempotency_key='dedup-key'");
        ok(dedupCount == 1, "normalized actor variants must deduplicate to 1 row, got=" + dedupCount);
        var winner =
            AdminSupport.rows(
                conn,
                "SELECT actor, payload_hash, batch_id FROM p9_gm_mail_idempotency "
                    + "WHERE idempotency_key='dedup-key'");
        ok(
            winner.size() == 1
                && "admin".equals(winner.getFirst().get("actor"))
                && "newer-hash".equals(winner.getFirst().get("payload_hash"))
                && "mail_batch_2002".equals(winner.getFirst().get("batch_id")),
            "deduplication must keep the newest created_at row, got=" + winner);
      }
    }
  }

  private static void seedThreeCharacters(Database db) throws Exception {
    try (var conn = db.open()) {
      AdminSupport.update(conn, "INSERT INTO account(id,login,cash_point) VALUES(1,'p1',500)");
      AdminSupport.update(conn, "INSERT INTO account(id,login,cash_point) VALUES(2,'p2',500)");
      AdminSupport.update(conn, "INSERT INTO account(id,login,cash_point) VALUES(3,'p3',500)");
      AdminSupport.update(
          conn,
          "INSERT INTO game_character(id,account_id,slot_index,name,level,class_id,exp,gold) "
              + "VALUES(10,1,0,'HeroA',30,1,1000,5000)");
      AdminSupport.update(
          conn,
          "INSERT INTO game_character(id,account_id,slot_index,name,level,class_id,exp,gold) "
              + "VALUES(20,2,0,'HeroB',25,2,500,3000)");
      AdminSupport.update(
          conn,
          "INSERT INTO game_character(id,account_id,slot_index,name,level,class_id,exp,gold) "
              + "VALUES(30,3,0,'HeroC',20,3,200,1000)");
    }
  }

  private static Object createAdminLogin(String user, String roleName) throws Exception {
    Class<?> roleClass = Class.forName("org.jfzr.admin.AdminAuth$Role");
    @SuppressWarnings({"unchecked", "rawtypes"})
    Object role = Enum.valueOf((Class<Enum>) roleClass, roleName);
    Class<?> loginClass = Class.forName("org.jfzr.admin.AdminAuth$Login");
    Constructor<?> ctor =
        loginClass.getDeclaredConstructor(
            String.class, roleClass, String.class, long.class, String.class);
    ctor.setAccessible(true);
    return ctor.newInstance(user, role, "csrf-token-1234567890", AdminSupport.now() + 3600, "127.0.0.1");
  }

  private static Method findExecuteMethod() throws Exception {
    Class<?> loginClass = Class.forName("org.jfzr.admin.AdminAuth$Login");
    Method method = LiveGmOperator.class.getDeclaredMethod("execute", loginClass, Map.class);
    method.setAccessible(true);
    return method;
  }

  private static Throwable invokeExpectingFailure(Method method, Object target, Object... args) {
    try {
      method.invoke(target, args);
      return null;
    } catch (InvocationTargetException ex) {
      return ex.getCause();
    } catch (Exception ex) {
      return ex;
    }
  }

  private static String form(String... kv) {
    StringBuilder sb = new StringBuilder();
    for (int i = 0; i < kv.length; i += 2) {
      if (i > 0) {
        sb.append('&');
      }
      sb.append(URLEncoder.encode(kv[i], StandardCharsets.UTF_8))
          .append('=')
          .append(URLEncoder.encode(kv[i + 1], StandardCharsets.UTF_8));
    }
    return sb.toString();
  }

  private static HttpResponse<String> post(
      HttpClient client, String url, String cookie, String csrf, String body) throws Exception {
    var builder =
        HttpRequest.newBuilder(URI.create(url))
            .header("Content-Type", "application/x-www-form-urlencoded");
    if (cookie != null && !cookie.isEmpty()) {
      builder.header("Cookie", cookie);
    }
    if (csrf != null) {
      builder.header("X-P9-CSRF", csrf);
    }
    return client.send(
        builder.POST(HttpRequest.BodyPublishers.ofString(body)).build(),
        HttpResponse.BodyHandlers.ofString());
  }

  private static String extractCookie(HttpResponse<String> response) {
    String sc = response.headers().firstValue("Set-Cookie").orElse("");
    int semi = sc.indexOf(';');
    return semi > 0 ? sc.substring(0, semi) : sc;
  }

  private static String extractJsonString(String json, String key) {
    String pat = "\"" + key + "\":\"";
    int idx = json.indexOf(pat);
    if (idx < 0) {
      return null;
    }
    int start = idx + pat.length();
    int end = json.indexOf('"', start);
    return end < 0 ? null : json.substring(start, end);
  }

  private static void cleanDir(Path dir) throws Exception {
    if (!Files.exists(dir)) {
      return;
    }
    try (var stream = Files.walk(dir)) {
      stream
          .sorted(Comparator.reverseOrder())
          .forEach(
              path -> {
                try {
                  Files.deleteIfExists(path);
                } catch (Exception ignored) {
                }
              });
    }
  }
}
