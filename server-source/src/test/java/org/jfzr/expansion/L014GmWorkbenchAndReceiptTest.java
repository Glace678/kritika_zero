// 【模块职责】验证 L014 GM 工作台、按需导出视图、U+202E Bidi 备注拦截与玩家回执无二次 HTML 转义闭环。
// 【上游入口与下游输出】串联 L014PetitionGuardService -> L014GmPetitionService -> L014PetitionReceiptNotifier 全链路。
// 【线程模型与不变量】不触碰生产库；验证 "A < B & C > D" 原文落库/回执/CSV、JSON 单次转义、Bidi/零宽 100% 拒绝与分页按需导出。
// 【验证入口】编译 server.jar 后运行 org.jfzr.expansion.L014GmWorkbenchAndReceiptTest。

package org.jfzr.expansion;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import org.jfzr.data.Database;
import org.jfzr.expansion.l014.L014GmPetitionService;
import org.jfzr.expansion.l014.L014GmPetitionService.PagedResult;
import org.jfzr.expansion.l014.L014GmPetitionService.PetitionDto;
import org.jfzr.expansion.l014.L014GmPetitionService.ReportDto;
import org.jfzr.expansion.l014.L014GmPetitionService.ResolutionResult;
import org.jfzr.expansion.l014.L014PetitionGuardService;
import org.jfzr.expansion.l014.L014PetitionGuardService.PetitionRecord;
import org.jfzr.expansion.l014.L014PetitionReceiptNotifier;
import org.jfzr.expansion.l014.L014PetitionReceiptNotifier.ReceiptDelivery;
import org.jfzr.protocol.Packet;

public final class L014GmWorkbenchAndReceiptTest {
  private static int passed;

  private L014GmWorkbenchAndReceiptTest() {}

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
          "INSERT INTO account(id,login,password_hash,banned) VALUES"
              + "(1,'gm_admin','',0),(10,'player_a','',0)");
      st.execute("INSERT INTO account_login_profile(account_id,is_gm) VALUES(1,1),(10,0)");
      st.execute(
          "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold) "
              + "VALUES(101,10,0,'HeroA',1,60,1000)");
    }
  }

  private static void testRawStorageNoDoubleEscapingAndLazyExport(Database db) throws Exception {
    long t = 1_700_800_000L;
    String rawTitle = "A < B & C > D";
    String rawContent = "属性对比: ATK < 100 & DEF > 50, <script>test</script>";
    PetitionRecord submitted =
        L014PetitionGuardService.submitPetition(db, 101L, rawTitle, rawContent, 1, t);
    check(rawTitle.equals(submitted.title()), "submitted title stored verbatim");
    check(rawContent.equals(submitted.content()), "submitted content stored verbatim");

    // 1. Paginated query must NOT eagerly materialize CSV or JSON
    PagedResult<PetitionDto> page = L014GmPetitionService.listPetitions(db, "OPEN", null, 10L, 10, 0);
    check(!page.isCsvMaterialized(), "CSV export is NOT eagerly materialized on listPetitions");
    check(!page.isJsonMaterialized(), "JSON export is NOT eagerly materialized on listPetitions");
    check(page.items().size() == 1, "page contains 1 ticket");
    PetitionDto dto = page.items().get(0);
    check(rawTitle.equals(dto.title()) && !dto.title().contains("&lt;"),
        "DTO title has raw punctuation without HTML entities");
    check(rawContent.equals(dto.content()) && !dto.content().contains("&amp;"),
        "DTO content has raw punctuation without HTML entities");

    // 2. Requesting CSV materializes only CSV, no HTML entity corruption
    String csv = page.csvExport();
    check(page.isCsvMaterialized() && !page.isJsonMaterialized(),
        "calling csvExport() materializes CSV lazily without touching JSON");
    check(csv.contains("A < B & C > D") && !csv.contains("&lt;") && !csv.contains("&amp;"),
        "CSV export displays raw punctuation without HTML entities");

    // 3. Requesting JSON escapes < > & exactly once (no double-escaping \u0026amp; / \u0026lt;)
    String json = page.jsonExport();
    check(page.isJsonMaterialized(), "calling jsonExport() materializes JSON lazily");
    check(
        json.contains("A \\u003c B \\u0026 C \\u003e D"),
        "JSON escapes <, &, > cleanly once via AdminSupport.json");
    check(
        !json.contains("\\u0026lt;") && !json.contains("\\u0026amp;") && !json.contains("&lt;"),
        "JSON has zero double-escaping pollution");

    // Verify lazy export on listReports as well
    L014PetitionGuardService.submitReport(db, 101L, "TargetA", 1, "A < B & C > D", t);
    PagedResult<ReportDto> reportPage = L014GmPetitionService.listReports(db, 1, 101L, 10, 0);
    check(!reportPage.isCsvMaterialized() && !reportPage.isJsonMaterialized(),
        "listReports also defers CSV/JSON materialization until requested");
    check(reportPage.csvExport().contains("A < B & C > D"), "report CSV preserves raw punctuation");
  }

  private static void testBidiRejectedInGmResolutionAndRawReceiptDelivered(Database db)
      throws Exception {
    long t = 1_700_800_120L;
    PetitionRecord ticket =
        L014PetitionGuardService.submitPetition(db, 101L, "回执测试", "等待GM回复", 1, t);

    // U+202E (RLO), U+2066 (LRI), U+200B (ZWSP), lone surrogate in GM resolution note MUST be rejected
    rejects(
        () -> L014GmPetitionService.resolvePetition(db, 1L, ticket.ticketId(), "CLOSED", "安全\u202E反转"),
        IllegalArgumentException.class,
        "U+202E Bidi RLO in GM resolution note rejected");
    rejects(
        () -> L014GmPetitionService.resolvePetition(db, 1L, ticket.ticketId(), "CLOSED", "隔离\u2066文本"),
        IllegalArgumentException.class,
        "U+2066 Bidi LRI in GM resolution note rejected");
    rejects(
        () -> L014GmPetitionService.resolvePetition(db, 1L, ticket.ticketId(), "CLOSED", "零宽\u200B字符"),
        IllegalArgumentException.class,
        "U+200B zero-width space in GM resolution note rejected");
    rejects(
        () -> L014GmPetitionService.resolvePetition(db, 1L, ticket.ticketId(), "CLOSED", "孤立\uD800代理"),
        IllegalArgumentException.class,
        "lone surrogate in GM resolution note rejected");

    // Valid GM note with punctuation "A < B & C > D" succeeds and delivers verbatim receipt
    String gmNote = "已核实: A < B & C > D";
    ResolutionResult res =
        L014GmPetitionService.resolvePetition(db, 1L, ticket.ticketId(), "CLOSED", gmNote);
    check(gmNote.equals(res.resolutionNote()) && !res.resolutionNote().contains("&lt;"),
        "GM resolution note stored verbatim without HTML entities");

    List<Packet> sentFrames = new ArrayList<>();
    List<ReceiptDelivery> deliveries =
        L014PetitionReceiptNotifier.deliverPendingReceipts(db, 101L, sentFrames::add);
    check(deliveries.size() == 1 && sentFrames.size() == 1, "delivers 1 receipt frame");
    ReceiptDelivery delivery = deliveries.get(0);
    check(
        delivery.noticeText().contains("A < B & C > D")
            && !delivery.noticeText().contains("&lt;")
            && !delivery.noticeText().contains("&amp;")
            && !delivery.noticeText().contains("&gt;"),
        "player receipt noticeText displays 'A < B & C > D' without HTML entity corruption");
  }

  public static void main(String[] args) throws Exception {
    Path tmpDir = Files.createTempDirectory("l014-workbench-receipt-test-");
    try (Database db = new Database(tmpDir.resolve("workbench.db").toString())) {
      seedDb(db);
      testRawStorageNoDoubleEscapingAndLazyExport(db);
      testBidiRejectedInGmResolutionAndRawReceiptDelivered(db);
      System.out.println("L014GmWorkbenchAndReceiptTest PASSED (" + passed + " checks)");
    } finally {
      try (var walk = Files.walk(tmpDir)) {
        walk.sorted(Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
      }
    }
  }
}
