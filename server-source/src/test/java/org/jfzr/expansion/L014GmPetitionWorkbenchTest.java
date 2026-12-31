// 【模块职责】验证 L014 GM 工单/举报审理服务与玩家回执闭环的全部核心与边界场景。
// 【上游入口与下游输出】独立 main 测试入口，操作 /tmp 隔离 SQLite 库并校验 L014GmPetitionService 与 L014PetitionReceiptNotifier。
// 【线程模型与不变量】包含多线程并发结单与并发回执投递压测，断言幂等性、零重复投递与零注入。
// 【修改后的验证入口】编译 server.jar 后通过 javac/java 运行 org.jfzr.expansion.L014GmPetitionWorkbenchTest。

package org.jfzr.expansion;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.data.Database;
import org.jfzr.expansion.l014.L014GmPetitionService;
import org.jfzr.expansion.l014.L014GmPetitionService.PagedResult;
import org.jfzr.expansion.l014.L014GmPetitionService.PetitionDto;
import org.jfzr.expansion.l014.L014GmPetitionService.ReportDto;
import org.jfzr.expansion.l014.L014GmPetitionService.ResolutionResult;
import org.jfzr.expansion.l014.L014InputSanitizer;
import org.jfzr.expansion.l014.L014PetitionReceiptNotifier;
import org.jfzr.expansion.l014.L014PetitionReceiptNotifier.ReceiptDelivery;
import org.jfzr.feature.P12ProgressionMiscService;
import org.jfzr.protocol.Packet;

/** Standalone regression suite for L014 GM petition workbench and receipt delivery loop. */
public final class L014GmPetitionWorkbenchTest {
  private L014GmPetitionWorkbenchTest() {}

  public static void main(String[] args) throws Exception {
    Path tmpDir = Files.createTempDirectory("l014_petition_test_");
    try {
      testWriteFreeOnEmptyDb(tmpDir.resolve("empty.db"));
      testPaginationFilteringAndLegacyOpenJoin(tmpDir.resolve("filter.db"));
      testUnauthorizedAndValidationGuards(tmpDir.resolve("auth.db"));
      testAtomicResolutionAndConcurrentIdempotency(tmpDir.resolve("concurrent.db"));
      testReceiptDeliveryAndNoRedelivery(tmpDir.resolve("receipt.db"));
      testCsvFormulaAndJsonInjectionEscaping(tmpDir.resolve("export.db"));
      System.out.println("L014GmPetitionWorkbenchTest: ALL 6 SUITES PASSED");
    } finally {
      deleteTree(tmpDir);
    }
  }

  private static void testWriteFreeOnEmptyDb(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      PagedResult<PetitionDto> p = L014GmPetitionService.listPetitions(db, null, null, null, 20, 0);
      check(p.items().isEmpty() && p.totalCount() == 0, "empty DB returns 0 petitions");
      PagedResult<ReportDto> r = L014GmPetitionService.listReports(db, null, null, 20, 0);
      check(r.items().isEmpty() && r.totalCount() == 0, "empty DB returns 0 reports");
      check(L014PetitionReceiptNotifier.peekPendingReceipts(db, 101L).isEmpty(), "empty DB returns 0 pending");
      check(L014PetitionReceiptNotifier.deliverPendingReceipts(db, 101L, frame -> {}).isEmpty(), "empty DB delivers 0");
      expectThrows(IllegalArgumentException.class,
          () -> L014PetitionReceiptNotifier.deliverPendingReceipts(db, 101L, null),
          "null frameSender must be rejected");
      try (Connection conn = db.open()) {
        check(scalar(conn, "SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name LIKE 'l014_%'") == 0,
            "read-only paths must not create l014 tables");
      }
    }
  }

  private static void testPaginationFilteringAndLegacyOpenJoin(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      seedBaseTables(db);
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        // Legacy ticket #1 without p9_petition_status row -> must default to OPEN via LEFT JOIN.
        st.execute("INSERT INTO p9_tickets(id,owner,created,title,content,category) VALUES(1,101,1000,'历史工单','无状态行',1)");
        st.execute("INSERT INTO p9_tickets(id,owner,created,title,content,category) VALUES(2,101,1010,'审理中工单','正在查证',2)");
        st.execute("INSERT INTO p9_petition_status(ticket_id,status,resolution,updated_at) VALUES(2,'IN_REVIEW','处理中',1015)");
        st.execute("INSERT INTO p9_tickets(id,owner,created,title,content,category) VALUES(3,102,1020,'已结工单','已修复',1)");
        st.execute("INSERT INTO p9_petition_status(ticket_id,status,resolution,updated_at) VALUES(3,'CLOSED','已补发',1025)");
        st.execute("INSERT INTO p9_tickets(id,owner,created,title,content,category) VALUES(4,201,1030,'另一账号工单','待处理',3)");
        st.execute("INSERT INTO p9_petition_status(ticket_id,status,resolution,updated_at) VALUES(4,'OPEN','',1030)");

        st.execute("INSERT INTO e2_user_reports(report_id,reporter_id,target_name,category,reason,status,created_at) VALUES(10,101,'BadGuyA',1,'外挂','OPEN',2000)");
        st.execute("INSERT INTO e2_user_reports(report_id,reporter_id,target_name,category,reason,status,created_at) VALUES(11,101,'BadGuyB',2,'辱骂','OPEN',2010)");
        st.execute("INSERT INTO e2_user_reports(report_id,reporter_id,target_name,category,reason,status,created_at) VALUES(12,201,'BadGuyC',1,'刷屏','OPEN',2020)");
      }

      PagedResult<PetitionDto> openPage = L014GmPetitionService.listPetitions(db, "open", null, null, 10, 0);
      check(openPage.totalCount() == 2 && openPage.items().size() == 2, "OPEN includes legacy ticket #1 and #4");
      check(openPage.items().get(0).ticketId() == 4L && openPage.items().get(1).ticketId() == 1L, "ordered DESC by id");
      check("OPEN".equals(openPage.items().get(1).status()), "legacy ticket defaults to OPEN");

      PagedResult<PetitionDto> acc1Page = L014GmPetitionService.listPetitions(db, null, null, 10L, 2, 0);
      check(acc1Page.totalCount() == 3 && acc1Page.items().size() == 2, "accountId=10 has 3 tickets, limit=2");
      PagedResult<PetitionDto> acc1Page2 = L014GmPetitionService.listPetitions(db, null, null, 10L, 2, 2);
      check(acc1Page2.totalCount() == 3 && acc1Page2.items().size() == 1 && acc1Page2.items().get(0).ticketId() == 1L,
          "offset=2 returns final legacy ticket #1");

      PagedResult<PetitionDto> owner102 = L014GmPetitionService.listPetitions(db, "CLOSED", 102L, 10L, 10, 0);
      check(owner102.totalCount() == 1 && owner102.items().get(0).ticketId() == 3L, "combined status+owner+account filter");

      PagedResult<ReportDto> cat1 = L014GmPetitionService.listReports(db, 1, null, 1, 0);
      check(cat1.totalCount() == 2 && cat1.items().size() == 1 && cat1.items().get(0).reportId() == 12L,
          "report category=1 paginated");
      PagedResult<ReportDto> rep101 = L014GmPetitionService.listReports(db, null, 101L, 10, 0);
      check(rep101.totalCount() == 2, "report reporterId=101 returns 2 rows");
    }
  }

  private static void testUnauthorizedAndValidationGuards(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      seedBaseTables(db);
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute("INSERT INTO p9_tickets(id,owner,created,title,content,category) VALUES(1,101,1000,'卡顿','详情',1)");
      }
      // Non-GM account (id=10)
      expectThrows(SecurityException.class,
          () -> L014GmPetitionService.resolvePetition(db, 10L, 1L, "CLOSED", "越权尝试"),
          "non-GM account must be rejected");
      // Banned GM account (id=3)
      expectThrows(SecurityException.class,
          () -> L014GmPetitionService.resolvePetition(db, 3L, 1L, "CLOSED", "封禁GM尝试"),
          "banned GM account must be rejected");
      // Unknown account (id=999)
      expectThrows(SecurityException.class,
          () -> L014GmPetitionService.resolvePetition(db, 999L, 1L, "CLOSED", "未知账号"),
          "unknown account must be rejected");
      // Control character in resolution note
      expectThrows(IllegalArgumentException.class,
          () -> L014GmPetitionService.resolvePetition(db, 1L, 1L, "CLOSED", "非法\u0000备注"),
          "NUL byte in resolution note must be rejected");
      expectThrows(IllegalArgumentException.class,
          () -> L014GmPetitionService.resolvePetition(db, 1L, 1L, "CLOSED", "换行\n注入"),
          "control char in resolution note must be rejected");
      // Over-length resolution note (>500 chars)
      String tooLong = "A".repeat(L014InputSanitizer.MAX_RESOLUTION_NOTE_LENGTH + 1);
      expectThrows(IllegalArgumentException.class,
          () -> L014GmPetitionService.resolvePetition(db, 1L, 1L, "CLOSED", tooLong),
          "over-length resolution note must be rejected");

      // Verify zero side effects after all rejections.
      try (Connection conn = db.open()) {
        check(scalar(conn, "SELECT COUNT(*) FROM l014_gm_petition_audit") == 0, "no audit written on rejected calls");
        check(scalar(conn, "SELECT COUNT(*) FROM l014_petition_receipt") == 0, "no receipt written on rejected calls");
      }

      // p12_gm_privilege account (id=2) succeeds.
      ResolutionResult ok = L014GmPetitionService.resolvePetition(db, 2L, 1L, "IN_REVIEW", "已转交排查");
      check(!ok.alreadyResolved() && "IN_REVIEW".equals(ok.newStatus()), "p12_gm_privilege GM can move ticket to IN_REVIEW");
    }
  }

  private static void testAtomicResolutionAndConcurrentIdempotency(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      seedBaseTables(db);
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute("INSERT INTO p9_tickets(id,owner,created,title,content,category) VALUES(50,101,1000,'并发结单测试','内容',1)");
      }
      int threads = 8;
      CountDownLatch startGate = new CountDownLatch(1);
      ExecutorService pool = Executors.newFixedThreadPool(threads);
      try {
        List<Future<ResolutionResult>> futures = new ArrayList<>();
        for (int i = 0; i < threads; i++) {
          final int idx = i;
          futures.add(pool.submit((Callable<ResolutionResult>) () -> {
            startGate.await();
            return L014GmPetitionService.resolvePetition(db, 1L, 50L, "CLOSED", "结单处理-" + idx);
          }));
        }
        startGate.countDown();
        int winners = 0;
        int alreadyClosed = 0;
        for (Future<ResolutionResult> f : futures) {
          ResolutionResult res = f.get();
          check("CLOSED".equals(res.newStatus()), "every concurrent caller observes CLOSED");
          if (res.alreadyResolved()) {
            alreadyClosed++;
          } else {
            winners++;
          }
        }
        check(winners == 1 && alreadyClosed == threads - 1,
            "exactly 1 concurrent close succeeds, rest idempotent: winners=" + winners + " dup=" + alreadyClosed);
      } finally {
        pool.shutdownNow();
      }
      try (Connection conn = db.open()) {
        check(scalar(conn, "SELECT COUNT(*) FROM l014_gm_petition_audit WHERE ticket_id=50") == 1,
            "audit table has exactly 1 row for ticket 50");
        check(scalar(conn, "SELECT COUNT(*) FROM l014_petition_receipt WHERE ticket_id=50 AND delivered_at IS NULL") == 1,
            "receipt table has exactly 1 undelivered row for ticket 50");
      }
    }
  }

  private static void testReceiptDeliveryAndNoRedelivery(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      seedBaseTables(db);
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute("INSERT INTO p9_tickets(id,owner,created,title,content,category) VALUES(60,101,1000,'道具丢失','请核查',1)");
        st.execute("INSERT INTO p9_tickets(id,owner,created,title,content,category) VALUES(61,101,1005,'任务卡死','请重置',2)");
      }
      L014GmPetitionService.resolvePetition(db, 1L, 60L, "CLOSED", "已核实并恢复记录");
      L014GmPetitionService.resolvePetition(db, 1L, 61L, "CLOSED", "已重置任务节点");

      check(L014PetitionReceiptNotifier.peekPendingReceipts(db, 101L).size() == 2, "2 pending receipts before delivery");
      List<Packet> sentFrames = new ArrayList<>();
      List<ReceiptDelivery> delivered =
          L014PetitionReceiptNotifier.deliverPendingReceipts(db, 101L, sentFrames::add);
      check(delivered.size() == 2 && sentFrames.size() == 2, "delivers both receipts once");
      for (ReceiptDelivery item : delivered) {
        check(item.frame() != null && item.frame().opcode() == P12ProgressionMiscService.S2C_ANNONCE_WORLD_NOTICE,
            "receipt uses S2C_ANNONCE_WORLD_NOTICE plain-text system notice frame");
        check(item.deliveredAt() > 0L, "deliveredAt timestamp populated");
      }

      // Second call (town refresh / re-login) must not re-deliver.
      List<Packet> secondFrames = new ArrayList<>();
      List<ReceiptDelivery> second =
          L014PetitionReceiptNotifier.deliverPendingReceipts(db, 101L, secondFrames::add);
      check(second.isEmpty() && secondFrames.isEmpty(), "second delivery emits 0 frames");

      // Concurrent delivery test on a new ticket #62.
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute("INSERT INTO p9_tickets(id,owner,created,title,content,category) VALUES(62,102,1010,'并发回执','测试',1)");
      }
      L014GmPetitionService.resolvePetition(db, 1L, 62L, "CLOSED", "处理完成");
      AtomicInteger totalDelivered = new AtomicInteger();
      CountDownLatch latch = new CountDownLatch(1);
      ExecutorService pool = Executors.newFixedThreadPool(6);
      try {
        List<Future<Integer>> futures = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
          futures.add(pool.submit(() -> {
            latch.await();
            return L014PetitionReceiptNotifier.deliverPendingReceipts(
                db, 102L, frame -> totalDelivered.incrementAndGet()).size();
          }));
        }
        latch.countDown();
        int sum = 0;
        for (Future<Integer> f : futures) {
          sum += f.get();
        }
        check(sum == 1 && totalDelivered.get() == 1, "concurrent receipt delivery sends exactly 1 frame");
      } finally {
        pool.shutdownNow();
      }
    }
  }

  private static void testCsvFormulaAndJsonInjectionEscaping(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      seedBaseTables(db);
      try (Connection conn = db.open()) {
        try (PreparedStatement ps = conn.prepareStatement(
            "INSERT INTO p9_tickets(id,owner,created,title,content,category) VALUES(?,?,?,?,?,?)")) {
          ps.setLong(1, 70L);
          ps.setLong(2, 101L);
          ps.setLong(3, 3000L);
          ps.setString(4, "=CMD|' /C calc'!A0\u0000");
          ps.setString(5, "<script>alert(\"xss\")</script>");
          ps.setInt(6, 1);
          ps.executeUpdate();
        }
        try (PreparedStatement ps = conn.prepareStatement(
            "INSERT INTO e2_user_reports(report_id,reporter_id,target_name,category,reason,status,created_at) "
                + "VALUES(?,?,?,?,?,?,?)")) {
          ps.setLong(1, 71L);
          ps.setLong(2, 101L);
          ps.setString(3, "+1+1");
          ps.setInt(4, 1);
          ps.setString(5, "@SUM(1,2),\"quoted\"");
          ps.setString(6, "-OPEN");
          ps.setLong(7, 3001L);
          ps.executeUpdate();
        }
      }

      PagedResult<PetitionDto> petitions = L014GmPetitionService.listPetitions(db, null, null, null, 10, 0);
      PetitionDto dto = petitions.items().get(0);
      check(!dto.title().contains("\u0000"), "DTO strips NUL control char");
      check(petitions.csvExport().contains("'=CMD|' /C calc'!A0"), "CSV escapes leading = with apostrophe");
      check(!petitions.jsonExport().contains("<script>"), "JSON escapes < and > to prevent XSS");
      check(petitions.jsonExport().contains("\\u003cscript\\u003e"), "JSON uses unicode escapes for HTML tags");

      PagedResult<ReportDto> reports = L014GmPetitionService.listReports(db, null, null, 10, 0);
      String rCsv = reports.csvExport();
      check(rCsv.contains("'+1+1"), "CSV escapes leading + with apostrophe");
      check(rCsv.contains("\"'@SUM(1,2),\"\"quoted\"\"\""), "CSV escapes leading @ and quotes commas/quotes");
      check(rCsv.contains("'-OPEN"), "CSV escapes leading - with apostrophe");
    }
  }

  private static void seedBaseTables(Database db) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE account (id INTEGER PRIMARY KEY, login TEXT NOT NULL UNIQUE, banned INTEGER NOT NULL DEFAULT 0)");
      st.execute("CREATE TABLE account_login_profile (account_id INTEGER PRIMARY KEY, is_gm INTEGER NOT NULL DEFAULT 0)");
      st.execute("CREATE TABLE p12_gm_privilege (account_login TEXT PRIMARY KEY, gm_level INTEGER NOT NULL DEFAULT 0)");
      st.execute("CREATE TABLE game_character (id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL, name TEXT NOT NULL)");
      st.execute("CREATE TABLE p9_tickets (id INTEGER PRIMARY KEY AUTOINCREMENT, owner INTEGER NOT NULL, created INTEGER NOT NULL, title TEXT NOT NULL, content TEXT NOT NULL, category INTEGER NOT NULL)");
      st.execute("CREATE TABLE p9_petition_status (ticket_id INTEGER PRIMARY KEY, status TEXT NOT NULL DEFAULT 'OPEN' CHECK(status IN ('OPEN','IN_REVIEW','CLOSED')), resolution TEXT NOT NULL DEFAULT '', updated_at INTEGER NOT NULL)");
      st.execute("CREATE TABLE e2_user_reports (report_id INTEGER PRIMARY KEY AUTOINCREMENT, reporter_id INTEGER NOT NULL, target_name TEXT NOT NULL, category INTEGER NOT NULL, reason TEXT NOT NULL, status TEXT NOT NULL, created_at INTEGER NOT NULL)");

      // Account 1: GM via account_login_profile.is_gm=1
      st.execute("INSERT INTO account(id,login,banned) VALUES(1,'gm_alpha',0)");
      st.execute("INSERT INTO account_login_profile(account_id,is_gm) VALUES(1,1)");
      // Account 2: GM via p12_gm_privilege.gm_level=2
      st.execute("INSERT INTO account(id,login,banned) VALUES(2,'gm_beta',0)");
      st.execute("INSERT INTO p12_gm_privilege(account_login,gm_level) VALUES('gm_beta',2)");
      // Account 3: Banned GM
      st.execute("INSERT INTO account(id,login,banned) VALUES(3,'gm_banned',1)");
      st.execute("INSERT INTO account_login_profile(account_id,is_gm) VALUES(3,1)");
      // Account 10 & 20: Regular players
      st.execute("INSERT INTO account(id,login,banned) VALUES(10,'player_one',0)");
      st.execute("INSERT INTO account_login_profile(account_id,is_gm) VALUES(10,0)");
      st.execute("INSERT INTO account(id,login,banned) VALUES(20,'player_two',0)");
      st.execute("INSERT INTO game_character(id,account_id,name) VALUES(101,10,'HeroA')");
      st.execute("INSERT INTO game_character(id,account_id,name) VALUES(102,10,'HeroB')");
      st.execute("INSERT INTO game_character(id,account_id,name) VALUES(201,20,'HeroC')");
    }
  }

  private static long scalar(Connection conn, String sql) throws Exception {
    try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(sql)) {
      return rs.next() ? rs.getLong(1) : 0L;
    }
  }

  private static void check(boolean ok, String message) {
    if (!ok) {
      throw new AssertionError("Assertion failed: " + message);
    }
  }

  @FunctionalInterface
  private interface ThrowingRunnable {
    void run() throws Exception;
  }

  private static void expectThrows(Class<? extends Throwable> expected, ThrowingRunnable action, String message) {
    try {
      action.run();
    } catch (Throwable ex) {
      if (expected.isInstance(ex)) {
        return;
      }
      throw new AssertionError(message + " (unexpected " + ex.getClass().getName() + ")", ex);
    }
    throw new AssertionError(message + " (expected " + expected.getSimpleName() + ")");
  }

  private static void deleteTree(Path root) {
    try (var stream = Files.walk(root)) {
      stream.sorted((a, b) -> b.compareTo(a)).forEach(p -> {
        try {
          Files.deleteIfExists(p);
        } catch (Exception ignored) {
          // Best-effort cleanup of temp test directory.
        }
      });
    } catch (Exception ignored) {
      // Best-effort cleanup of temp test directory.
    }
  }
}
