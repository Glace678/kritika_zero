/* 【模块职责】验证 triggerBackup 在审计不可写时 Fail-Closed 拒绝对磁盘产生备份副作用，并校验正常与失败审计链。
 * 【上游入口与下游输出】独立红队单测入口，在临时目录构造合成 SQLite 库调用 LiveGmOperator.execute。
 * 【线程模型与不变量】所有测试在独立临时目录串行执行，结束后清理临时文件，不触碰生产库。
 * 【安全修改指南】运行 org.jfzr.hardening.L126AdminHardeningTest 与 LiveGmAndBanRegression 复验。
 */
package org.jfzr.hardening;

import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.Map;
import java.util.concurrent.RejectedExecutionException;
import org.jfzr.admin.AdminSupport;
import org.jfzr.admin.LiveGmOperator;
import org.jfzr.admin.SqliteWriteBatchEngine;
import org.jfzr.data.Database;
import org.jfzr.session.SessionManager;

public final class L126AdminHardeningTest_PR1518 {
  private static int assertions;

  private L126AdminHardeningTest_PR1518() {}

  private static void ok(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAIL: " + message);
    }
    assertions++;
  }

  public static void main(String[] args) throws Exception {
    verifyBackupFailClosedWhenBatchEngineClosed();
    verifyBackupFailClosedWhenAuditInsertAborts();
    verifyBackupNormalPathWritesIntentAndManifestAudit();
    verifyBackupSnapshotFailureWritesFailedAudit();
    System.out.println("L126AdminHardeningTest PASS assertions=" + assertions);
  }

  private static void verifyBackupFailClosedWhenBatchEngineClosed() throws Exception {
    Path dir = Files.createTempDirectory("l126-backup-closed-");
    Path dbFile = dir.resolve("closed-engine.db");
    Path guardDir = dir.resolve(dbFile.getFileName() + ".guard");
    try (Database db = new Database(dbFile.toString())) {
      db.applySchema();
      var sessions = new SessionManager();
      var sql = new SqliteWriteBatchEngine(db, 8, 2);
      var gm = new LiveGmOperator(db, sessions, sql);
      try {
        sql.close();
        Throwable failure = invokeBackupExpectFailure(gm);
        ok(
            failure instanceof RejectedExecutionException,
            "closed engine must reject backup with RejectedExecutionException got=" + failure);
        ok(!Files.exists(guardDir), "db.guard directory must not be created when engine closed");
        ok(countIdxFiles(guardDir) == 0, "idx file count must be 0 when engine closed");
        try (var conn = db.open()) {
          long rows =
              AdminSupport.scalar(
                  conn,
                  "SELECT COUNT(*) FROM p9_admin_audit_log WHERE action IN ('backup','backup_start')");
          ok(rows == 0, "no backup audit rows expected when engine closed got=" + rows);
        }
      } finally {
        gm.close();
        sql.close();
      }
    } finally {
      deleteRecursive(dir);
    }
  }

  private static void verifyBackupFailClosedWhenAuditInsertAborts() throws Exception {
    Path dir = Files.createTempDirectory("l126-backup-abort-");
    Path dbFile = dir.resolve("abort-audit.db");
    Path guardDir = dir.resolve(dbFile.getFileName() + ".guard");
    try (Database db = new Database(dbFile.toString())) {
      db.applySchema();
      var sessions = new SessionManager();
      var sql = new SqliteWriteBatchEngine(db, 8, 2);
      var gm = new LiveGmOperator(db, sessions, sql);
      try {
        try (var conn = db.open()) {
          AdminSupport.update(
              conn,
              "CREATE TRIGGER l126_block_backup_audit BEFORE INSERT ON p9_admin_audit_log "
                  + "BEGIN SELECT RAISE(ABORT, 'simulated_audit_unwritable'); END");
        }
        Throwable failure = invokeBackupExpectFailure(gm);
        ok(failure != null, "backup must fail when audit table rejects insert");
        ok(!Files.exists(guardDir), "db.guard must not be created when audit insert fails");
        ok(countIdxFiles(guardDir) == 0, "idx file count must be 0 when audit insert fails");
        try (var conn = db.open()) {
          long rows =
              AdminSupport.scalar(
                  conn,
                  "SELECT COUNT(*) FROM p9_admin_audit_log WHERE action IN ('backup','backup_start')");
          ok(rows == 0, "no backup audit rows expected when audit insert aborts got=" + rows);
        }
      } finally {
        gm.close();
        sql.close();
      }
    } finally {
      deleteRecursive(dir);
    }
  }

  private static void verifyBackupNormalPathWritesIntentAndManifestAudit() throws Exception {
    Path dir = Files.createTempDirectory("l126-backup-normal-");
    Path dbFile = dir.resolve("normal-backup.db");
    Path guardDir = dir.resolve(dbFile.getFileName() + ".guard");
    try (Database db = new Database(dbFile.toString())) {
      db.applySchema();
      var sessions = new SessionManager();
      var sql = new SqliteWriteBatchEngine(db, 8, 2);
      var gm = new LiveGmOperator(db, sessions, sql);
      try {
        Map<String, Object> result = invokeBackup(gm);
        ok(Boolean.TRUE.equals(result.get("ok")), "normal backup ok=true");
        ok("backup".equals(result.get("action")), "normal backup action=backup");
        String manifest = String.valueOf(result.get("manifest"));
        ok(manifest.endsWith(".idx"), "normal backup returns .idx manifest got=" + manifest);
        long auditId = ((Number) result.get("auditId")).longValue();
        ok(auditId > 0, "normal backup returns positive auditId got=" + auditId);
        ok(countIdxFiles(guardDir) == 1, "normal backup creates 1 .idx file");
        try (var conn = db.open()) {
          var auditRows =
              AdminSupport.rows(
                  conn,
                  "SELECT id,actor,action,target,after_json FROM p9_admin_audit_log "
                      + "WHERE action IN ('backup_start','backup') ORDER BY id");
          ok(auditRows.size() == 2, "normal backup writes backup_start and backup rows");
          ok(
              "backup_start".equals(auditRows.get(0).get("action"))
                  && "admin".equals(auditRows.get(0).get("actor"))
                  && String.valueOf(auditRows.get(0).get("after_json")).contains("\"intent\":")
                  && String.valueOf(auditRows.get(0).get("after_json")).contains("\"at\":"),
              "first row is backup_start with intent and timestamp");
          ok(
              "backup".equals(auditRows.get(1).get("action"))
                  && manifest.equals(auditRows.get(1).get("target"))
                  && ((Number) auditRows.get(1).get("id")).longValue() == auditId
                  && String.valueOf(auditRows.get(1).get("after_json")).contains(manifest),
              "second row is backup with manifest and matches returned auditId");
          ok(LiveGmOperator.verifyAuditChain(conn), "audit chain valid after normal backup");
        }
      } finally {
        gm.close();
        sql.close();
      }
    } finally {
      deleteRecursive(dir);
    }
  }

  private static void verifyBackupSnapshotFailureWritesFailedAudit() throws Exception {
    Path dir = Files.createTempDirectory("l126-backup-snapfail-");
    Path dbFile = dir.resolve("snapfail-backup.db");
    Path guardDir = dir.resolve(dbFile.getFileName() + ".guard");
    String prevKeep = System.getProperty("jfzr.p9.keep");
    try (Database db = new Database(dbFile.toString())) {
      db.applySchema();
      var sessions = new SessionManager();
      var sql = new SqliteWriteBatchEngine(db, 8, 2);
      var gm = new LiveGmOperator(db, sessions, sql);
      try {
        System.setProperty("jfzr.p9.keep", "1");
        Throwable failure = invokeBackupExpectFailure(gm);
        ok(
            failure instanceof IllegalArgumentException,
            "snapshot failure must propagate original IllegalArgumentException got=" + failure);
        ok(countIdxFiles(guardDir) == 0, "failed snapshot creates 0 .idx files");
        try (var conn = db.open()) {
          var auditRows =
              AdminSupport.rows(
                  conn,
                  "SELECT action,after_json FROM p9_admin_audit_log "
                      + "WHERE action IN ('backup_start','backup_failed','backup') ORDER BY id");
          ok(auditRows.size() == 2, "failed snapshot writes backup_start and backup_failed rows");
          ok("backup_start".equals(auditRows.get(0).get("action")), "first row is backup_start");
          ok(
              "backup_failed".equals(auditRows.get(1).get("action"))
                  && String.valueOf(auditRows.get(1).get("after_json"))
                      .contains(IllegalArgumentException.class.getName()),
              "second row is backup_failed recording exception class name");
          ok(LiveGmOperator.verifyAuditChain(conn), "audit chain valid after snapshot failure");
        }
      } finally {
        if (prevKeep == null) {
          System.clearProperty("jfzr.p9.keep");
        } else {
          System.setProperty("jfzr.p9.keep", prevKeep);
        }
        gm.close();
        sql.close();
      }
    } finally {
      deleteRecursive(dir);
    }
  }

  @SuppressWarnings("unchecked")
  private static Map<String, Object> invokeBackup(LiveGmOperator gm) throws Exception {
    Class<?> roleClass = Class.forName("org.jfzr.admin.AdminAuth$Role");
    Class<?> loginClass = Class.forName("org.jfzr.admin.AdminAuth$Login");
    Method valueOf = roleClass.getDeclaredMethod("valueOf", String.class);
    valueOf.setAccessible(true);
    Object superAdmin = valueOf.invoke(null, "SUPER_ADMIN");
    var loginCtor =
        loginClass.getDeclaredConstructor(
            String.class, roleClass, String.class, long.class, String.class);
    loginCtor.setAccessible(true);
    Object adminLogin =
        loginCtor.newInstance("admin", superAdmin, "", AdminSupport.now() + 60, "127.0.0.1");
    Method execMethod = LiveGmOperator.class.getDeclaredMethod("execute", loginClass, Map.class);
    execMethod.setAccessible(true);
    return (Map<String, Object>) execMethod.invoke(gm, adminLogin, Map.of("action", "backup"));
  }

  private static Throwable invokeBackupExpectFailure(LiveGmOperator gm) {
    try {
      invokeBackup(gm);
      return null;
    } catch (InvocationTargetException ite) {
      return ite.getCause();
    } catch (Exception ex) {
      return ex;
    }
  }

  private static long countIdxFiles(Path guardDir) throws IOException {
    if (!Files.isDirectory(guardDir)) {
      return 0L;
    }
    try (var stream = Files.list(guardDir)) {
      return stream.filter(path -> path.getFileName().toString().endsWith(".idx")).count();
    }
  }

  private static void deleteRecursive(Path root) throws IOException {
    if (!Files.exists(root)) {
      return;
    }
    try (var walk = Files.walk(root)) {
      for (Path path : walk.sorted(Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(path);
      }
    }
  }
}
