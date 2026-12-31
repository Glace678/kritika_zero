// 【模块职责】红队对抗验证游戏内 /gm audit 的 Fail-Closed 审计落盘与单调时钟冷却防重放。
// 【上游入口与下游输出】在独立临时 SQLite 库中驱动 LiveGmOperator.executeInGameCommand，校验 p9_admin_audit_log 与 p9_fairplay_evidence。
// 【线程模型与不变量】每次运行使用独立临时目录并在结束清理；不触碰任何生产库，恢复所有修改的系统属性。
// 【修改后的验证入口】编译 server-source 后运行 org.jfzr.hardening.L126AdminHardeningTest。
package org.jfzr.hardening;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Comparator;
import java.util.Map;
import org.jfzr.admin.LiveGmOperator;
import org.jfzr.admin.SqliteWriteBatchEngine;
import org.jfzr.data.Database;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.session.Stage;

public final class L126AdminHardeningTest_PR1526 {
  private static int passed;

  private L126AdminHardeningTest_PR1526() {}

  private static void check(boolean cond, String label) {
    if (!cond) {
      throw new AssertionError("FAIL: " + label);
    }
    passed++;
  }

  private static long scalar(Database db, String sql, Object... args) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static boolean tableExists(Database db, String table) throws Exception {
    return scalar(db, "SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name=?", table) > 0;
  }

  private static long evidenceCount(Database db) throws Exception {
    if (!tableExists(db, "p9_fairplay_evidence")) {
      return 0L;
    }
    return scalar(db, "SELECT COUNT(*) FROM p9_fairplay_evidence");
  }

  private static void seedDuplicateInventory(Database db) throws Exception {
    db.applySchema();
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute("INSERT INTO account(id,login,password_hash) VALUES(1,'gmop',''),(2,'target','')");
      st.execute(
          "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold) "
              + "VALUES(101,1,0,'GmOpChar',1,70,1000),(102,2,0,'TargetChar',2,50,1000)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_inventory("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT,character_id INTEGER NOT NULL,"
              + "slot_key INTEGER NOT NULL,slot_index INTEGER NOT NULL,"
              + "item_serial INTEGER NOT NULL,item_serial_hi INTEGER DEFAULT 0,"
              + "item_id TEXT NOT NULL,item_row_id INTEGER DEFAULT 0,grade TEXT DEFAULT 'LOW',"
              + "durability REAL DEFAULT 100,stack_count INTEGER DEFAULT 1,"
              + "equipped INTEGER DEFAULT 0,tab INTEGER NOT NULL DEFAULT 0)");
      // Seed two rows sharing the exact same (item_serial, item_serial_hi) to force a collision
      // whenever FairPlayReportBridge.auditInventorySnapshot(db) actually runs.
      st.execute(
          "INSERT INTO character_inventory("
              + "character_id,slot_key,slot_index,item_serial,item_serial_hi,item_id,tab) "
              + "VALUES(101,1,0,777001,0,'Equip_Dup_Sword',0),"
              + "(102,1,0,777001,0,'Equip_Dup_Sword',0)");
    }
  }

  private static Session gmSession(String account, int charId) {
    Session s = new Session("s-" + account + "-" + charId, null, Stage.GAME);
    s.account(account);
    s.characterId(charId);
    return s;
  }

  private static void testAuditPersistenceAndCooldown(Path dir) throws Exception {
    Path dbFile = dir.resolve("audit-cooldown.db");
    String prevProp = System.getProperty(LiveGmOperator.AUDIT_COOLDOWN_MS_PROP);
    System.clearProperty(LiveGmOperator.AUDIT_COOLDOWN_MS_PROP);
    try (Database db = new Database(dbFile.toString());
        SqliteWriteBatchEngine sql = new SqliteWriteBatchEngine(db, 8, 2)) {
      seedDuplicateInventory(db);
      LiveGmOperator gm = new LiveGmOperator(db, new SessionManager(), sql);
      try {
        LiveGmOperator.grantGmRole(db, "gmop", "GM_OPERATOR", "superadmin");
        Session sender = gmSession("gmop", 101);

        long auditBefore = scalar(db, "SELECT COUNT(*) FROM p9_admin_audit_log");
        long evidenceBefore = evidenceCount(db);

        Map<String, Object> first = gm.executeInGameCommand(sender, "/gm audit");
        check(Boolean.TRUE.equals(first.get("ok")), "first /gm audit ok=true");
        check("audit".equals(first.get("action")), "first /gm audit action=audit");
        check(Integer.valueOf(1).equals(first.get("duplicateOids")), "duplicateOids=1 detected");
        check(first.get("auditId") instanceof Number n && n.longValue() > 0L, "auditId returned");

        long auditAfterFirst = scalar(db, "SELECT COUNT(*) FROM p9_admin_audit_log");
        check(
            auditAfterFirst - auditBefore == 2L,
            "first /gm audit writes start + complete audit rows, got delta="
                + (auditAfterFirst - auditBefore));
        check(
            scalar(
                    db,
                    "SELECT COUNT(*) FROM p9_admin_audit_log "
                        + "WHERE actor='gmop' AND role='GM_OPERATOR' "
                        + "AND action='gm_audit_start' AND target='inventory_telemetry'")
                == 1L,
            "gm_audit_start attributed to actor=gmop role=GM_OPERATOR target=inventory_telemetry");
        check(
            scalar(
                    db,
                    "SELECT COUNT(*) FROM p9_admin_audit_log "
                        + "WHERE actor='gmop' AND role='GM_OPERATOR' "
                        + "AND action='gm_audit' AND target='inventory_telemetry'")
                == 1L,
            "gm_audit attributed to actor=gmop role=GM_OPERATOR target=inventory_telemetry");
        long evidenceAfterFirst = evidenceCount(db);
        check(
            evidenceAfterFirst > evidenceBefore,
            "first /gm audit ran inventory scan and wrote evidence");

        // Immediate replay within default 30s cooldown must be rejected without scanning.
        Map<String, Object> replay = gm.executeInGameCommand(sender, "/gm audit");
        check(Boolean.FALSE.equals(replay.get("ok")), "cooldown replay ok=false");
        check("audit_cooldown".equals(replay.get("error")), "cooldown replay error=audit_cooldown");
        check(
            replay.get("retryAfterMs") instanceof Number ms && ms.longValue() > 0L,
            "cooldown replay reports positive retryAfterMs");
        check(
            scalar(
                    db,
                    "SELECT COUNT(*) FROM p9_admin_audit_log "
                        + "WHERE actor='gmop' AND action='gm_audit_denied' "
                        + "AND target='inventory_telemetry'")
                == 1L,
            "cooldown replay persisted gm_audit_denied audit row with target=inventory_telemetry");
        check(
            evidenceCount(db) == evidenceAfterFirst,
            "cooldown replay did NOT trigger duplicate inventory scan");

        try (Connection conn = db.open()) {
          check(LiveGmOperator.verifyAuditChain(conn), "audit SHA-256 chain intact after cooldown");
        }
      } finally {
        gm.close();
      }
    } finally {
      restoreProperty(LiveGmOperator.AUDIT_COOLDOWN_MS_PROP, prevProp);
    }
  }

  private static void testCooldownWindowExpiryViaProperty(Path dir) throws Exception {
    Path dbFile = dir.resolve("audit-short-cooldown.db");
    String prevProp = System.getProperty(LiveGmOperator.AUDIT_COOLDOWN_MS_PROP);
    System.setProperty(LiveGmOperator.AUDIT_COOLDOWN_MS_PROP, "80");
    try (Database db = new Database(dbFile.toString());
        SqliteWriteBatchEngine sql = new SqliteWriteBatchEngine(db, 8, 2)) {
      seedDuplicateInventory(db);
      LiveGmOperator gm = new LiveGmOperator(db, new SessionManager(), sql);
      try {
        LiveGmOperator.grantGmRole(db, "gmop", "GM_OPERATOR", "superadmin");
        Session sender = gmSession("gmop", 101);

        Map<String, Object> first = gm.executeInGameCommand(sender, "/gm audit");
        check(Boolean.TRUE.equals(first.get("ok")), "short-cooldown first /gm audit ok");
        Map<String, Object> throttled = gm.executeInGameCommand(sender, "/gm audit");
        check(
            Boolean.FALSE.equals(throttled.get("ok"))
                && "audit_cooldown".equals(throttled.get("error")),
            "short-cooldown immediate replay blocked");
        Thread.sleep(110L);
        Map<String, Object> afterWindow = gm.executeInGameCommand(sender, "/gm audit");
        check(Boolean.TRUE.equals(afterWindow.get("ok")), "scan allowed again after cooldown");
      } finally {
        gm.close();
      }
    } finally {
      restoreProperty(LiveGmOperator.AUDIT_COOLDOWN_MS_PROP, prevProp);
    }
  }

  private static void testFailClosedOnAuditInsertFailure(Path dir) throws Exception {
    Path dbFile = dir.resolve("audit-trigger-fail.db");
    String prevProp = System.getProperty(LiveGmOperator.AUDIT_COOLDOWN_MS_PROP);
    System.clearProperty(LiveGmOperator.AUDIT_COOLDOWN_MS_PROP);
    try (Database db = new Database(dbFile.toString());
        SqliteWriteBatchEngine sql = new SqliteWriteBatchEngine(db, 8, 2)) {
      seedDuplicateInventory(db);
      LiveGmOperator gm = new LiveGmOperator(db, new SessionManager(), sql);
      try {
        LiveGmOperator.grantGmRole(db, "gmop", "GM_OPERATOR", "superadmin");
        Session sender = gmSession("gmop", 101);

        // Block inserts into p9_admin_audit_log while keeping SqliteWriteBatchEngine open
        // so lookupGmRole succeeds and handleGmAudit itself hits the Fail-Closed pre-audit gate.
        try (Connection conn = db.open();
            Statement st = conn.createStatement()) {
          st.execute(
              "CREATE TRIGGER p9_fail_gm_audit BEFORE INSERT ON p9_admin_audit_log "
                  + "BEGIN SELECT RAISE(ABORT, 'simulated_audit_write_failure'); END");
        }

        long evidenceBefore = evidenceCount(db);
        boolean failed = false;
        try {
          gm.executeInGameCommand(sender, "/gm audit");
        } catch (SQLException expected) {
          failed = expected.getMessage() != null
              && expected.getMessage().contains("simulated_audit_write_failure");
        }
        check(failed, "audit insert failure aborts /gm audit with SQLException");
        check(
            evidenceCount(db) == evidenceBefore,
            "audit insert failure triggers ZERO inventory scans (Fail-Closed)");

        // Remove trigger and verify the failed pre-audit did not burn the cooldown slot.
        try (Connection conn = db.open();
            Statement st = conn.createStatement()) {
          st.execute("DROP TRIGGER p9_fail_gm_audit");
        }
        Map<String, Object> recovered = gm.executeInGameCommand(sender, "/gm audit");
        check(
            Boolean.TRUE.equals(recovered.get("ok")),
            "failed pre-audit rolled back cooldown slot so next call succeeds");
      } finally {
        gm.close();
      }
    } finally {
      restoreProperty(LiveGmOperator.AUDIT_COOLDOWN_MS_PROP, prevProp);
    }
  }

  private static void testFailClosedOnClosedBatchEngine(Path dir) throws Exception {
    Path dbFile = dir.resolve("audit-closed-engine.db");
    try (Database db = new Database(dbFile.toString())) {
      seedDuplicateInventory(db);
      SqliteWriteBatchEngine sql = new SqliteWriteBatchEngine(db, 8, 2);
      LiveGmOperator gm = new LiveGmOperator(db, new SessionManager(), sql);
      try {
        LiveGmOperator.grantGmRole(db, "gmop", "GM_OPERATOR", "superadmin");
        Session sender = gmSession("gmop", 101);
        long evidenceBefore = evidenceCount(db);

        sql.close();

        boolean threw = false;
        try {
          Map<String, Object> res = gm.executeInGameCommand(sender, "/gm audit");
          check(Boolean.FALSE.equals(res.get("ok")), "closed engine must not return ok=true");
        } catch (Exception expected) {
          threw = true;
        }
        check(threw, "closed SqliteWriteBatchEngine causes /gm audit to fail closed");
        check(
            evidenceCount(db) == evidenceBefore,
            "closed SqliteWriteBatchEngine triggers ZERO inventory scans");
      } finally {
        gm.close();
        sql.close();
      }
    }
  }

  private static void restoreProperty(String key, String previous) {
    if (previous == null) {
      System.clearProperty(key);
    } else {
      System.setProperty(key, previous);
    }
  }

  private static void deleteTree(Path root) throws Exception {
    try (var walk = Files.walk(root)) {
      walk.sorted(Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
    }
  }

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("l126-admin-hardening-");
    try {
      testAuditPersistenceAndCooldown(dir);
      testCooldownWindowExpiryViaProperty(dir);
      testFailClosedOnAuditInsertFailure(dir);
      testFailClosedOnClosedBatchEngine(dir);
    } finally {
      deleteTree(dir);
    }
    System.out.println("L126AdminHardeningTest PASS assertions=" + passed);
  }
}
