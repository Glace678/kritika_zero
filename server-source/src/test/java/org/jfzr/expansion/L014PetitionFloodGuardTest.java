// 【模块职责】验证 L014PetitionGuardService 的 SchemaGate 缓存、NFKC+大小写不敏感举报去重、真实 GM 权限校验与原文无 HTML 实体落库。
// 【上游入口与下游输出】独立隔离 SQLite 测试，验证 L014InputSanitizer 与 L014PetitionGuardService 的加固不变量。
// 【线程模型与不变量】不触碰生产库；验证零冗余 DDL、防伪造 isGm=true 越权与全角/大小写变体举报去重。
// 【验证入口】编译 server.jar 后运行 org.jfzr.expansion.L014PetitionFloodGuardTest。

package org.jfzr.expansion;

import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Comparator;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.data.Database;
import org.jfzr.expansion.l014.L014InputSanitizer;
import org.jfzr.expansion.l014.L014InputSanitizer_PR986;
import org.jfzr.expansion.l014.L014PetitionGuardService;
import org.jfzr.expansion.l014.L014PetitionGuardService.PetitionRecord;
import org.jfzr.expansion.l014.L014PetitionGuardService.ReportRecord;

public final class L014PetitionFloodGuardTest {
  private static int passed;

  private L014PetitionFloodGuardTest() {}

  @FunctionalInterface
  private interface ThrowingOp {
    void run() throws Exception;
  }

  private static void check(boolean cond, String label) {
    if (!cond) {
      throw new AssertionError("FAIL: " + label);
    }
    passed++;
  }

  private static void rejects(ThrowingOp op, Class<? extends Throwable> expected, String label) {
    try {
      op.run();
    } catch (Throwable ex) {
      if (expected.isInstance(ex)) {
        passed++;
        return;
      }
      throw new AssertionError(
          "Expected " + expected.getSimpleName() + " for " + label + ", got " + ex, ex);
    }
    throw new AssertionError("Expected rejection: " + label);
  }

  private static void seedDb(Database db) throws Exception {
    db.applySchema();
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE IF NOT EXISTS account_login_profile ("
              + "account_id INTEGER PRIMARY KEY, is_gm INTEGER NOT NULL DEFAULT 0)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS p12_gm_privilege ("
              + "account_login TEXT PRIMARY KEY, gm_level INTEGER NOT NULL DEFAULT 0)");
      st.execute(
          "INSERT INTO account(id,login,password_hash,banned) VALUES"
              + "(1,'gm_ok','',0),"
              + "(2,'gm_p12','',0),"
              + "(3,'gm_banned','',1),"
              + "(10,'player10','',0),"
              + "(20,'player20','',0)");
      st.execute("INSERT INTO account_login_profile(account_id,is_gm) VALUES(1,1),(3,1),(10,0)");
      st.execute("INSERT INTO p12_gm_privilege(account_login,gm_level) VALUES('gm_p12',2)");
      st.execute(
          "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold) VALUES"
              + "(101,10,0,'Acc10A',1,60,1000),"
              + "(102,10,1,'Acc10B',2,55,1000),"
              + "(201,20,0,'Acc20A',1,60,1000)");
    }
  }

  private static void testSchemaGateEliminatesRedundantDdl(Database db) throws Exception {
    AtomicInteger createStatementCalls = new AtomicInteger();
    try (Connection raw = db.open()) {
      Connection countingProxy =
          (Connection)
              Proxy.newProxyInstance(
                  Connection.class.getClassLoader(),
                  new Class<?>[] {Connection.class},
                  (proxy, method, args) -> {
                    if ("createStatement".equals(method.getName())) {
                      createStatementCalls.incrementAndGet();
                    }
                    return method.invoke(raw, args);
                  });

      L014PetitionGuardService.ensureSchema(countingProxy);
      check(createStatementCalls.get() == 1, "first ensureSchema runs DDL once");
      L014PetitionGuardService.ensureSchema(countingProxy);
      L014PetitionGuardService.ensureSchema(countingProxy);
      check(
          createStatementCalls.get() == 1,
          "repeated ensureSchema on same connection hits SchemaGate cache with 0 extra DDL");
    }
  }

  private static void testNfkcAndCaseInsensitiveAccountReportDedup(Database db) throws Exception {
    long t = 1_700_600_000L;
    ReportRecord first =
        L014PetitionGuardService.submitReport(db, 101L, "BadGuy", 1, "Speed hack", t);
    check("BadGuy".equals(first.targetName()), "initial report accepted");

    // Same character lowercase variant after 30s cooldown -> rejected
    rejects(
        () -> L014PetitionGuardService.submitReport(db, 101L, "badguy", 1, "Lowercase dup", t + 35),
        IllegalStateException.class,
        "lowercase target variant rejected as duplicate");

    // Same account, different character (102), full-width NFKC variant -> rejected
    rejects(
        () -> L014PetitionGuardService.submitReport(db, 102L, "ＢａｄＧｕｙ", 1, "Full-width dup", t + 70),
        IllegalStateException.class,
        "full-width NFKC variant on sibling char rejected as duplicate");

    // Same account, different character (102), full-width uppercase variant -> rejected
    rejects(
        () -> L014PetitionGuardService.submitReport(db, 102L, "ＢＡＤＧＵＹ", 1, "Full-width upper dup", t + 105),
        IllegalStateException.class,
        "full-width uppercase NFKC variant rejected as duplicate");

    // Different category on same target succeeds
    ReportRecord diffCat =
        L014PetitionGuardService.submitReport(db, 102L, "ＢａｄＧｕｙ", 2, "Different category", t + 140);
    check("BadGuy".equals(diffCat.targetName()) && diffCat.category() == 2,
        "NFKC normalized target accepted for different category");

    // Different account (201) reporting same target succeeds
    ReportRecord otherAcc =
        L014PetitionGuardService.submitReport(db, 201L, "badguy", 1, "Other account report", t + 140);
    check(otherAcc.accountId() == 20L, "other account can report same target");
  }

  private static void testClosePetitionEnforcesRealGmAuthority(Database db) throws Exception {
    long t = 1_700_700_000L;
    PetitionRecord rec =
        L014PetitionGuardService.submitPetition(db, 101L, "A < B & C > D", "内容 <script>", 1, t);
    check("A < B & C > D".equals(rec.title()), "title stored verbatim without HTML entities");
    check("内容 <script>".equals(rec.content()), "content stored verbatim without HTML entities");

    // Verify raw text in SQLite table directly
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement("SELECT title, content FROM p9_tickets WHERE id=?")) {
      ps.setLong(1, rec.ticketId());
      try (ResultSet rs = ps.executeQuery()) {
        check(rs.next(), "ticket row exists");
        check("A < B & C > D".equals(rs.getString(1)), "DB title has no &lt;/&amp;/&gt;");
        check("内容 <script>".equals(rs.getString(2)), "DB content has no &lt;/&gt;");
      }
    }

    // Forged isGm=true with non-GM account (10) MUST throw SecurityException
    rejects(
        () -> L014PetitionGuardService.closePetition(db, 10L, rec.ticketId(), "forged", true, t + 10),
        SecurityException.class,
        "non-GM account with isGm=true rejected by verifyGmAuthority");

    // Forged isGm=true with banned GM account (3) MUST throw SecurityException
    rejects(
        () -> L014PetitionGuardService.closePetition(db, 3L, rec.ticketId(), "banned", true, t + 10),
        SecurityException.class,
        "banned GM account with isGm=true rejected by verifyGmAuthority");

    // isGm=true with requesterId=0 MUST throw IllegalArgumentException
    rejects(
        () -> L014PetitionGuardService.closePetition(db, 0L, rec.ticketId(), "zero", true, t + 10),
        IllegalArgumentException.class,
        "requesterId=0 with isGm=true rejected");

    // Real GM account (2 via p12_gm_privilege) succeeds
    PetitionRecord closed =
        L014PetitionGuardService.closePetition(db, 2L, rec.ticketId(), "已处理 A < B & C > D", true, t + 20);
    check(
        "CLOSED".equals(closed.status()) && "已处理 A < B & C > D".equals(closed.resolution()),
        "verified GM closes petition with raw resolution text");
  }

  private static void testTextSanitizerConvergenceAndForwardingShell() {
    // Disallowed chars rejected by unified L014InputSanitizer
    for (String bad : new String[] {"a\u202Eb", "a\u200Bb", "a\uD800b", "a\uFDD0b", "a\0b", "a\tb"}) {
      rejects(
          () -> L014InputSanitizer.sanitizeTitle(bad),
          IllegalArgumentException.class,
          "L014InputSanitizer rejects disallowed char in title");
      rejects(
          () -> L014InputSanitizer_PR986.sanitizeTitle(bad),
          IllegalArgumentException.class,
          "L014InputSanitizer_PR986 forwarding shell rejects disallowed char in title");
    }
    check(
        "A < B & C > D".equals(L014InputSanitizer.sanitizeTitle(" A < B & C > D "))
            && "A < B & C > D".equals(L014InputSanitizer_PR986.sanitizeTitle(" A < B & C > D ")),
        "both L014InputSanitizer and deprecated PR986 shell preserve raw punctuation without HTML entities");
  }

  public static void main(String[] args) throws Exception {
    Path tmpDir = Files.createTempDirectory("l014-flood-guard-test-");
    try (Database db = new Database(tmpDir.resolve("guard.db").toString())) {
      seedDb(db);
      testSchemaGateEliminatesRedundantDdl(db);
      testNfkcAndCaseInsensitiveAccountReportDedup(db);
      testClosePetitionEnforcesRealGmAuthority(db);
      testTextSanitizerConvergenceAndForwardingShell();
      System.out.println("L014PetitionFloodGuardTest PASSED (" + passed + " checks)");
    } finally {
      try (var walk = Files.walk(tmpDir)) {
        walk.sorted(Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
      }
    }
  }
}
