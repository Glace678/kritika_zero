// 【模块职责】独立 SQLite 回归验证 L014InputSanitizer_PR986 与 L014PetitionGuardService 的防洪、并发与注入拦截。
// 【上下游】在临时目录创建独立 SQLite 库运行，验证工单与举报的双维度限流、删角重建防护及字符净化。
// 【线程模型与不变量】不触碰生产数据库；多线程并发竞争下 0 锁错且冷却/配额 100% 拦截。
// 【验证入口】编译 server-source 后运行 java org.jfzr.expansion.L014PetitionFloodAndInjectionTest。

package org.jfzr.expansion;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.data.Database;
import org.jfzr.expansion.l014.L014InputSanitizer_PR986;
import org.jfzr.expansion.l014.L014PetitionGuardService;
import org.jfzr.expansion.l014.L014PetitionGuardService.PetitionRecord;
import org.jfzr.expansion.l014.L014PetitionGuardService.ReportRecord;

public final class L014PetitionFloodAndInjectionTest {
  private static int passed;

  private L014PetitionFloodAndInjectionTest() {}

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

  private static void seedAccountsAndCharacters(Database db) throws Exception {
    db.applySchema();
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(
          "INSERT INTO account(id,login,password_hash) VALUES"
              + "(1,'gm1',''),(10,'acc10',''),(11,'acc11',''),(12,'acc12',''),"
              + "(13,'acc13',''),(14,'acc14',''),(15,'acc15','')");
      st.execute(
          "CREATE TABLE IF NOT EXISTS account_login_profile ("
              + "account_id INTEGER PRIMARY KEY, is_gm INTEGER NOT NULL DEFAULT 0)");
      st.execute("INSERT OR REPLACE INTO account_login_profile(account_id,is_gm) VALUES(1,1)");
      st.execute(
          "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold) VALUES"
              + "(101,10,0,'Acc10CharA',1,60,1000),"
              + "(102,10,1,'Acc10CharB',2,55,1000),"
              + "(111,11,0,'Acc11CharA',1,60,1000),"
              + "(112,11,1,'Acc11CharB',2,55,1000),"
              + "(121,12,0,'Acc12CharA',1,60,1000),"
              + "(122,12,1,'Acc12CharB',2,55,1000),"
              + "(131,13,0,'Acc13CharA',1,60,1000),"
              + "(141,14,0,'Acc14CharA',1,60,1000),"
              + "(142,14,1,'Acc14CharB',2,55,1000),"
              + "(151,15,0,'Acc15CharA',1,60,1000),"
              + "(152,15,1,'Acc15CharB',2,55,1000)");
    }
  }

  private static void testSchemaIdempotency(Database db) throws Exception {
    try (Connection conn = db.open()) {
      L014PetitionGuardService.ensureSchema(conn);
      L014PetitionGuardService.ensureSchema(conn);
      check(objectExists(conn, "table", "p9_petition_status"), "p9_petition_status created");
      check(
          objectExists(conn, "index", "idx_p9_tickets_owner_created"),
          "idx_p9_tickets_owner_created created");
      check(
          objectExists(conn, "table", "l014_petition_account_quota"),
          "l014_petition_account_quota created");
      check(
          objectExists(conn, "table", "l014_report_rate_guard"),
          "l014_report_rate_guard created");
    }
  }

  private static void testInputSanitizerAndInjections(Database db) throws Exception {
    // NUL byte rejection
    rejects(
        () -> L014InputSanitizer_PR986.sanitizeTitle("Bad\0Title"),
        IllegalArgumentException.class,
        "NUL in title rejected");
    rejects(
        () -> L014InputSanitizer_PR986.sanitizeTargetName("Evil\0User"),
        IllegalArgumentException.class,
        "NUL in targetName rejected");
    rejects(
        () -> L014InputSanitizer_PR986.sanitizeContent("Body\0Tail"),
        IllegalArgumentException.class,
        "NUL in content rejected");
    rejects(
        () -> L014InputSanitizer_PR986.sanitizeReason("Reason\0Tail"),
        IllegalArgumentException.class,
        "NUL in reason rejected");

    // Unicode Bidi controls rejection (U+202A-U+202E, U+2066-U+2069)
    for (int cp : new int[] {0x202A, 0x202B, 0x202C, 0x202D, 0x202E, 0x2066, 0x2067, 0x2068, 0x2069}) {
      String payload = "safe" + new String(Character.toChars(cp)) + "text";
      rejects(
          () -> L014InputSanitizer_PR986.sanitizeTitle(payload),
          IllegalArgumentException.class,
          "Bidi U+" + Integer.toHexString(cp) + " in title rejected");
      rejects(
          () -> L014InputSanitizer_PR986.sanitizeContent(payload),
          IllegalArgumentException.class,
          "Bidi U+" + Integer.toHexString(cp) + " in content rejected");
      rejects(
          () -> L014InputSanitizer_PR986.sanitizeTargetName(payload),
          IllegalArgumentException.class,
          "Bidi U+" + Integer.toHexString(cp) + " in targetName rejected");
      rejects(
          () -> L014InputSanitizer_PR986.sanitizeReason(payload),
          IllegalArgumentException.class,
          "Bidi U+" + Integer.toHexString(cp) + " in reason rejected");
    }

    // Non-newline ISO control chars rejected
    rejects(
        () -> L014InputSanitizer_PR986.sanitizeContent("Bell\u0007Char"),
        IllegalArgumentException.class,
        "ISO BEL in content rejected");
    rejects(
        () -> L014InputSanitizer_PR986.sanitizeReason("Tab\tChar"),
        IllegalArgumentException.class,
        "ISO TAB in reason rejected");

    // CRLF / LF / CR forbidden in title and targetName
    rejects(
        () -> L014InputSanitizer_PR986.sanitizeTitle("Line1\r\nFAKE LOG"),
        IllegalArgumentException.class,
        "CRLF in title rejected");
    rejects(
        () -> L014InputSanitizer_PR986.sanitizeTitle("Line1\nLine2"),
        IllegalArgumentException.class,
        "LF in title rejected");
    rejects(
        () -> L014InputSanitizer_PR986.sanitizeTargetName("Target\r\nInject"),
        IllegalArgumentException.class,
        "CRLF in targetName rejected");

    // CRLF normalization & consecutive newline collapsing in content/reason
    String normalizedContent = L014InputSanitizer_PR986.sanitizeContent("  A\r\n\r\n\r\n\r\nB\rC  ");
    check("A\n\nB\nC".equals(normalizedContent), "CRLF normalized and consecutive newlines capped");

    // Length bounds including 5000-char targetName
    String fiveThousand = "A".repeat(5000);
    rejects(
        () -> L014InputSanitizer_PR986.sanitizeTargetName(fiveThousand),
        IllegalArgumentException.class,
        "5000-char targetName rejected");
    rejects(
        () -> L014InputSanitizer_PR986.sanitizeTitle("T".repeat(121)),
        IllegalArgumentException.class,
        "121-char title rejected");
    rejects(
        () -> L014InputSanitizer_PR986.sanitizeContent("C".repeat(2001)),
        IllegalArgumentException.class,
        "2001-char content rejected");
    rejects(
        () -> L014InputSanitizer_PR986.sanitizeReason("R".repeat(513)),
        IllegalArgumentException.class,
        "513-char reason rejected");
    check(L014InputSanitizer_PR986.sanitizeTitle("T".repeat(120)).length() == 120, "120-char title ok");
    check(
        L014InputSanitizer_PR986.sanitizeTargetName("N".repeat(64)).length() == 64,
        "64-char targetName ok");

    // Raw text persisted without write-time HTML entity corruption; SQLi parameterized safely
    long t0 = 1_700_000_000L;
    PetitionRecord xssTicket =
        L014PetitionGuardService.submitPetition(
            db,
            101L,
            "<script>alert('xss')</script>",
            "Body '; DROP TABLE p9_tickets; -- <img src=x onerror=alert(1)>",
            1,
            t0);
    check(
        "<script>alert('xss')</script>".equals(xssTicket.title())
            && !xssTicket.title().contains("&lt;"),
        "ticket title persisted raw without HTML entity pollution");
    check(
        xssTicket.content().contains("<img src=x onerror=alert(1)>")
            && !xssTicket.content().contains("&lt;"),
        "ticket content persisted raw without HTML entity pollution");
    check(
        queryLong(db, "SELECT COUNT(*) FROM p9_tickets WHERE id=?", xssTicket.ticketId()) == 1,
        "SQL injection fragment did not drop p9_tickets");

    ReportRecord xssReport =
        L014PetitionGuardService.submitReport(
            db,
            101L,
            "<b onmouseover=x>'; DROP TABLE e2_user_reports;--",
            2,
            "<script>steal()</script>\r\n\r\n\r\nmore",
            t0);
    check(
        "<b onmouseover=x>'; DROP TABLE e2_user_reports;--".equals(xssReport.targetName())
            && !xssReport.targetName().contains("&lt;"),
        "report targetName persisted raw without HTML entity pollution");
    check(
        "<script>steal()</script>\n\nmore".equals(xssReport.reason())
            && !xssReport.reason().contains("\r")
            && !xssReport.reason().contains("&lt;"),
        "report reason persisted raw with CRLF normalized and no HTML entities");
    check(
        queryLong(db, "SELECT COUNT(*) FROM e2_user_reports WHERE report_id=?", xssReport.reportId())
            == 1,
        "SQL injection fragment did not drop e2_user_reports");
  }

  private static void testPetitionDualCharCooldownOpenAndDailyQuota(Database db) throws Exception {
    long t = 1_700_100_000L;
    // Ghost character rejected
    rejects(
        () -> L014PetitionGuardService.submitPetition(db, 99999L, "Ghost", "No char", 1, t),
        IllegalArgumentException.class,
        "ghost character rejected");
    // Out-of-bounds category rejected
    rejects(
        () -> L014PetitionGuardService.submitPetition(db, 111L, "Cat", "Bad cat", 101, t),
        IllegalArgumentException.class,
        "petition category > 100 rejected");

    // Same account dual-character 1s cooldown bypass blocked
    PetitionRecord first =
        L014PetitionGuardService.submitPetition(db, 111L, "CharA-1", "Help A", 1, t);
    check(first.accountId() == 11L && "OPEN".equals(first.status()), "first petition accepted");
    rejects(
        () -> L014PetitionGuardService.submitPetition(db, 112L, "CharB-1s", "Bypass attempt", 1, t + 1),
        IllegalStateException.class,
        "same-account char switch 1s cooldown bypass blocked");
    rejects(
        () -> L014PetitionGuardService.submitPetition(db, 112L, "CharB-59s", "Bypass 59s", 1, t + 59),
        IllegalStateException.class,
        "same-account char switch 59s cooldown bypass blocked");

    // After 60s, CharB succeeds
    PetitionRecord second =
        L014PetitionGuardService.submitPetition(db, 112L, "CharB-60s", "Valid after 60s", 1, t + 60);
    check(second.ownerCharacterId() == 112L && second.accountId() == 11L, "CharB succeeds at +60s");

    // Fill up to 20 open petitions across CharA and CharB
    List<Long> ticketIds = new ArrayList<>();
    ticketIds.add(first.ticketId());
    ticketIds.add(second.ticketId());
    long cursor = t + 120;
    for (int i = 2; i < 20; i++) {
      long owner = (i % 2 == 0) ? 111L : 112L;
      PetitionRecord rec =
          L014PetitionGuardService.submitPetition(db, owner, "Open-" + i, "Body-" + i, 1, cursor);
      ticketIds.add(rec.ticketId());
      cursor += 60;
    }

    // 21st open petition blocked on both CharA and CharB
    final long openCapTime = cursor;
    rejects(
        () -> L014PetitionGuardService.submitPetition(db, 111L, "Open-21A", "Too many", 1, openCapTime),
        IllegalStateException.class,
        "21st open petition blocked on CharA");
    rejects(
        () -> L014PetitionGuardService.submitPetition(db, 112L, "Open-21B", "Too many", 1, openCapTime),
        IllegalStateException.class,
        "21st open petition blocked on CharB");

    // Close all 20 open tickets and continue submitting up to daily cap (50)
    for (Long tid : ticketIds) {
      L014PetitionGuardService.closePetition(db, 1L, tid, "Resolved by GM", true, cursor);
    }
    for (int i = 20; i < 50; i++) {
      long owner = (i % 2 == 0) ? 111L : 112L;
      PetitionRecord rec =
          L014PetitionGuardService.submitPetition(db, owner, "Daily-" + i, "Body-" + i, 1, cursor);
      L014PetitionGuardService.closePetition(db, 1L, rec.ticketId(), "Cleared", true, cursor);
      cursor += 60;
    }

    // 51st petition within 24h blocked even when open_count is 0
    final long dailyCapTime = cursor;
    rejects(
        () ->
            L014PetitionGuardService.submitPetition(
                db, 112L, "Daily-51", "Exceeds 50/24h", 1, dailyCapTime),
        IllegalStateException.class,
        "51st petition within 24h blocked");

    // After 24h window expires, verify next submission succeeds
    PetitionRecord nextDay =
        L014PetitionGuardService.submitPetition(
            db, 111L, "NextDay", "Allowed after 24h", 1, t + 86_500);
    check(nextDay.ticketId() > 0, "petition succeeds after 24h window rolls over");
  }

  private static void testCharacterDeleteAndRecreateCannotBypass(Database db) throws Exception {
    long t = 1_700_200_000L;
    PetitionRecord p1 =
        L014PetitionGuardService.submitPetition(db, 131L, "BeforeDelete", "Body", 1, t);
    ReportRecord r1 =
        L014PetitionGuardService.submitReport(db, 131L, "BadPlayer", 3, "Cheating", t);
    check(p1.accountId() == 13L && r1.accountId() == 13L, "initial submissions on Acc13 ok");

    // Delete character 131 and recreate a brand new character 132 on the same account 13
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute("DELETE FROM game_character WHERE id=131");
      st.execute(
          "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold) "
              + "VALUES(132,13,0,'Acc13NewChar',1,1,0)");
    }

    // New character 132 still cannot bypass 60s petition cooldown or 30s report cooldown
    rejects(
        () -> L014PetitionGuardService.submitPetition(db, 132L, "AfterRecreate", "Bypass", 1, t + 5),
        IllegalStateException.class,
        "deleted+recreated character cannot bypass petition cooldown");
    rejects(
        () -> L014PetitionGuardService.submitReport(db, 132L, "OtherPlayer", 4, "Bypass", t + 5),
        IllegalStateException.class,
        "deleted+recreated character cannot bypass report cooldown");
  }

  private static void testReportCategoryCooldownAndDailyQuota(Database db) throws Exception {
    long t = 1_700_300_000L;
    // Category range [1, 8]
    for (int badCat : new int[] {-1, 0, 9, 99}) {
      rejects(
          () -> L014PetitionGuardService.submitReport(db, 121L, "TargetX", badCat, "Reason", t),
          IllegalArgumentException.class,
          "report category " + badCat + " rejected");
    }

    // Category 1 accepted, then same-account CharB blocked within 30s
    ReportRecord r1 =
        L014PetitionGuardService.submitReport(db, 121L, "Target-0", 1, "Valid reason", t);
    check(r1.accountId() == 12L && r1.category() == 1, "report category 1 accepted");
    rejects(
        () -> L014PetitionGuardService.submitReport(db, 122L, "Target-1", 8, "Fast switch", t + 10),
        IllegalStateException.class,
        "report dual-char 10s cooldown bypass blocked");

    // Duplicate report rejected even after 30s
    rejects(
        () -> L014PetitionGuardService.submitReport(db, 121L, "Target-0", 1, "Dup", t + 35),
        IllegalStateException.class,
        "duplicate report rejected");

    // Submit 29 more reports across CharA/CharB (total 30 within 24h)
    long cursor = t + 30;
    for (int i = 1; i < 30; i++) {
      long reporter = (i % 2 == 0) ? 121L : 122L;
      int cat = (i % 8) + 1;
      L014PetitionGuardService.submitReport(
          db, reporter, "Target-" + i, cat, "Reason " + i, cursor);
      cursor += 30;
    }

    // 31st report within 24h rejected
    final long capTime = cursor;
    rejects(
        () -> L014PetitionGuardService.submitReport(db, 122L, "Target-30", 8, "Over 30", capTime),
        IllegalStateException.class,
        "31st report within 24h rejected");

    // After 24h window expires, 31st report succeeds
    ReportRecord nextDay =
        L014PetitionGuardService.submitReport(
            db, 122L, "Target-NextDay", 8, "Allowed after 24h", t + 86_500);
    check(nextDay.reportId() > 0 && nextDay.category() == 8, "report succeeds after 24h rollover");
  }

  private static void testConcurrentDualCharRace(Database db) throws Exception {
    int threads = 16;
    long now = 1_700_400_000L;

    // 1. Concurrent petition race on Account 14 (Char 141 & Char 142)
    int petitionWins = runConcurrentRace(threads, idx -> {
      long owner = (idx % 2 == 0) ? 141L : 142L;
      L014PetitionGuardService.submitPetition(db, owner, "Race-" + idx, "Body-" + idx, 2, now);
    });
    check(petitionWins == 1, "concurrent petition race allows exactly 1 winner (got " + petitionWins + ")");
    check(
        queryLong(
                db,
                "SELECT COUNT(*) FROM p9_tickets WHERE owner IN (141, 142)")
            == 1,
        "exactly 1 ticket persisted for Account 14");

    // 2. Concurrent report race on Account 15 (Char 151 & Char 152)
    int reportWins = runConcurrentRace(threads, idx -> {
      long reporter = (idx % 2 == 0) ? 151L : 152L;
      L014PetitionGuardService.submitReport(
          db, reporter, "RaceTarget-" + idx, (idx % 8) + 1, "Spam-" + idx, now);
    });
    check(reportWins == 1, "concurrent report race allows exactly 1 winner (got " + reportWins + ")");
    check(
        queryLong(
                db,
                "SELECT COUNT(*) FROM e2_user_reports WHERE reporter_id IN (151, 152)")
            == 1,
        "exactly 1 report persisted for Account 15");
  }

  @FunctionalInterface
  private interface IndexedOp {
    void run(int idx) throws Exception;
  }

  private static int runConcurrentRace(int threads, IndexedOp op) throws Exception {
    ExecutorService pool = Executors.newFixedThreadPool(threads);
    CountDownLatch ready = new CountDownLatch(threads);
    CountDownLatch go = new CountDownLatch(1);
    AtomicInteger wins = new AtomicInteger();
    AtomicInteger cooldownRejects = new AtomicInteger();
    List<Future<?>> futures = new ArrayList<>();
    try {
      for (int i = 0; i < threads; i++) {
        final int idx = i;
        futures.add(
            pool.submit(
                () -> {
                  ready.countDown();
                  go.await();
                  try {
                    op.run(idx);
                    wins.incrementAndGet();
                  } catch (IllegalStateException expected) {
                    cooldownRejects.incrementAndGet();
                  }
                  return null;
                }));
      }
      ready.await();
      go.countDown();
      for (Future<?> f : futures) {
        f.get();
      }
    } finally {
      pool.shutdownNow();
    }
    check(
        wins.get() + cooldownRejects.get() == threads,
        "all concurrent threads completed cleanly without SQLITE_BUSY");
    return wins.get();
  }

  private static boolean objectExists(Connection conn, String type, String name) throws Exception {
    String sql = "SELECT 1 FROM sqlite_master WHERE type=? AND name=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, type);
      ps.setString(2, name);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static long queryLong(Database db, String sql, long... params) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < params.length; i++) {
        ps.setLong(i + 1, params[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static void deleteTree(Path dir) throws Exception {
    if (!Files.exists(dir)) {
      return;
    }
    try (var stream = Files.walk(dir)) {
      stream
          .sorted(Comparator.reverseOrder())
          .forEach(
              p -> {
                try {
                  Files.deleteIfExists(p);
                } catch (Exception ignored) {
                  // temp dir cleanup
                }
              });
    }
  }

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l014-petition-guard-test-");
    try (Database db = new Database(tempDir.resolve("l014.db").toString())) {
      seedAccountsAndCharacters(db);
      testSchemaIdempotency(db);
      testInputSanitizerAndInjections(db);
      testPetitionDualCharCooldownOpenAndDailyQuota(db);
      testCharacterDeleteAndRecreateCannotBypass(db);
      testReportCategoryCooldownAndDailyQuota(db);
      testConcurrentDualCharRace(db);
      System.out.println("L014PetitionFloodAndInjectionTest PASSED (" + passed + " checks)");
    } finally {
      deleteTree(tempDir);
    }
  }
}
