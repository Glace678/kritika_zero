// 【模块职责】回归验证 L014 工单结单扣减配额、状态跃迁版本化回执重置与先发包后标已达闭环。
// 【上游入口与下游输出】独立 main 测试入口，操作 /tmp 隔离 SQLite 库并串联校验 L014PetitionGuardService、L014GmPetitionService 与 L014PetitionReceiptNotifier。
// 【线程模型与不变量】覆盖 25+ 连续提单结单、IN_REVIEW->CLOSED 回执覆盖重入、发包异常不吞消息与老表迁移兼容。
// 【修改后的验证入口】构建 server.jar 后通过 javac/java 运行 org.jfzr.expansion.L014GmWorkbenchAndReceiptTest。

package org.jfzr.expansion;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.data.Database;
import org.jfzr.expansion.l014.L014GmPetitionService;
import org.jfzr.expansion.l014.L014GmPetitionService.ResolutionResult;
import org.jfzr.expansion.l014.L014PetitionGuardService;
import org.jfzr.expansion.l014.L014PetitionGuardService.PetitionRecord;
import org.jfzr.expansion.l014.L014PetitionReceiptNotifier;
import org.jfzr.expansion.l014.L014PetitionReceiptNotifier.ReceiptDelivery;
import org.jfzr.feature.P12ProgressionMiscService;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;

/** Deterministic regression tests for L014 quota release on GM close, versioned receipts, and send-first delivery. */
public final class L014GmWorkbenchAndReceiptTest {
  private L014GmWorkbenchAndReceiptTest() {}

  public static void main(String[] args) throws Exception {
    Path tmpDir = Files.createTempDirectory("l014_quota_receipt_test_");
    try {
      testQuotaReleaseAllows21stTo25thPetitionAfterGmClose(tmpDir.resolve("quota_loop.db"));
      testStateTransitionInReviewToClosedRedeliversFinalNote(tmpDir.resolve("state_receipt.db"));
      testSendFailureAndNullSenderPreservePendingReceipt(tmpDir.resolve("send_failure.db"));
      testLegacyFiveColumnReceiptTableMigration(tmpDir.resolve("legacy_receipt.db"));
      System.out.println("L014GmWorkbenchAndReceiptTest: ALL 4 SUITES PASSED");
    } finally {
      deleteTree(tmpDir);
    }
  }

  /** Probe 1 regression: 20 submitted -> 21st blocked -> all 20 CLOSED by GM -> open_count==0 -> 21..25 succeed. */
  private static void testQuotaReleaseAllows21stTo25thPetitionAfterGmClose(Path dbPath)
      throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      seedBaseTables(db);
      long cursor = 1_700_000_000L;
      List<Long> firstBatch = new ArrayList<>();
      for (int i = 1; i <= 20; i++) {
        long owner = (i % 2 == 1) ? 101L : 102L;
        PetitionRecord rec =
            L014PetitionGuardService.submitPetition(db, owner, "工单-" + i, "详情-" + i, 1, cursor);
        firstBatch.add(rec.ticketId());
        cursor += 60L;
      }
      check(queryOpenCount(db, 10L) == 20, "open_count reaches 20 after 20 submissions");

      final long blockedTime = cursor;
      expectThrows(
          IllegalStateException.class,
          () -> L014PetitionGuardService.submitPetition(db, 101L, "工单-21-超限", "应被拒", 1, blockedTime),
          "21st open petition must be rejected before GM close");

      // Moving to IN_REVIEW must NOT decrement open_count.
      ResolutionResult inReview =
          L014GmPetitionService.resolvePetition(db, 1L, firstBatch.get(0), "IN_REVIEW", "核查中");
      check(!inReview.alreadyResolved() && "IN_REVIEW".equals(inReview.newStatus()), "ticket #1 moved to IN_REVIEW");
      check(queryOpenCount(db, 10L) == 20, "IN_REVIEW transition must not decrement open_count");

      // GM closes all 20 petitions.
      for (Long tid : firstBatch) {
        ResolutionResult closed =
            L014GmPetitionService.resolvePetition(db, 1L, tid, "CLOSED", "已处理完成-" + tid);
        check(!closed.alreadyResolved() && "CLOSED".equals(closed.newStatus()), "ticket closed cleanly: " + tid);
      }
      check(queryOpenCount(db, 10L) == 0, "l014_petition_account_quota.open_count must be 0 after closing all 20");

      // Duplicate CLOSED call must be idempotent and never decrement below 0.
      ResolutionResult dup =
          L014GmPetitionService.resolvePetition(db, 1L, firstBatch.get(0), "CLOSED", "重复结单");
      check(dup.alreadyResolved(), "duplicate close is idempotent");
      check(queryOpenCount(db, 10L) == 0, "open_count stays 0 after duplicate close");

      // Submit petitions 21..25 and verify all succeed and quota tracks exact open count.
      List<Long> secondBatch = new ArrayList<>();
      for (int i = 21; i <= 25; i++) {
        long owner = (i % 2 == 1) ? 101L : 102L;
        PetitionRecord rec =
            L014PetitionGuardService.submitPetition(db, owner, "工单-" + i, "续提-" + i, 2, cursor);
        check(rec.ticketId() > 0L, "petition #" + i + " accepted after GM closure");
        secondBatch.add(rec.ticketId());
        cursor += 60L;
      }
      check(queryOpenCount(db, 10L) == 5, "open_count matches 5 new open petitions");

      for (Long tid : secondBatch) {
        L014GmPetitionService.resolvePetition(db, 1L, tid, "CLOSED", "续提已结单-" + tid);
      }
      check(queryOpenCount(db, 10L) == 0, "open_count returns to 0 after closing petitions 21..25");
    }
  }

  /** OPEN -> IN_REVIEW (delivered) -> CLOSED must reset delivered_at=NULL and deliver final CLOSED note. */
  private static void testStateTransitionInReviewToClosedRedeliversFinalNote(Path dbPath)
      throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      seedBaseTables(db);
      PetitionRecord ticket =
          L014PetitionGuardService.submitPetition(db, 101L, "装备异常", "请核实日志", 1, 1_700_010_000L);

      // Phase 1: IN_REVIEW
      L014GmPetitionService.resolvePetition(db, 1L, ticket.ticketId(), "IN_REVIEW", "正在核查日志");
      List<Packet> phase1Frames = new ArrayList<>();
      List<ReceiptDelivery> phase1 =
          L014PetitionReceiptNotifier.deliverPendingReceipts(db, 101L, phase1Frames::add);
      check(phase1.size() == 1 && phase1Frames.size() == 1, "IN_REVIEW receipt delivered once");
      check(phase1.get(0).noticeText().contains("正在核查日志"), "phase 1 notice carries IN_REVIEW note");
      check(isReceiptDelivered(db, ticket.ticketId()), "IN_REVIEW receipt marked delivered_at IS NOT NULL");

      // Phase 2: CLOSED after IN_REVIEW was already delivered
      L014GmPetitionService.resolvePetition(db, 1L, ticket.ticketId(), "CLOSED", "已核实并完成补发");
      check(!isReceiptDelivered(db, ticket.ticketId()), "CLOSED transition must reset delivered_at to NULL");
      check("CLOSED".equals(queryReceiptStatus(db, ticket.ticketId())), "receipt_status updated to CLOSED");
      check(queryReceiptRevision(db, ticket.ticketId()) == 2, "receipt revision incremented to 2");

      List<Packet> phase2Frames = new ArrayList<>();
      List<ReceiptDelivery> phase2 =
          L014PetitionReceiptNotifier.deliverPendingReceipts(db, 101L, phase2Frames::add);
      check(phase2.size() == 1 && phase2Frames.size() == 1, "CLOSED receipt delivered on next sync");
      check(phase2.get(0).noticeText().contains("已核实并完成补发"), "phase 2 notice carries final CLOSED note");
      check(isReceiptDelivered(db, ticket.ticketId()), "CLOSED receipt marked delivered_at after send");

      // Verify 0x2DBC frame explicitly encodes all wire fields.
      Packet wire = phase2Frames.get(0);
      check(wire.opcode() == P12ProgressionMiscService.S2C_ANNONCE_WORLD_NOTICE, "receipt opcode is 0x2DBC");
      Map<String, Object> decoded =
          P12BinaryWireCodec.decodeS2c(P12ProgressionMiscService.S2C_ANNONCE_WORLD_NOTICE, wire.body());
      check(decoded.get("Type") instanceof Number n && n.intValue() == 2, "0x2DBC Type=2 (SYSTEM_GM_NOTICE)");
      check("GM".equals(decoded.get("PlayerID")), "0x2DBC PlayerID=GM");
      check(String.valueOf(decoded.get("TargetItemName")).contains("已核实并完成补发"),
          "0x2DBC TargetItemName carries final CLOSED text");

      // Subsequent sync emits 0 frames.
      List<Packet> phase3Frames = new ArrayList<>();
      check(L014PetitionReceiptNotifier.deliverPendingReceipts(db, 101L, phase3Frames::add).isEmpty()
          && phase3Frames.isEmpty(), "no duplicate delivery after CLOSED receipt is delivered");
    }
  }

  /** Null sender and throwing sender must keep delivered_at=NULL; recovery sender delivers and marks delivered_at. */
  private static void testSendFailureAndNullSenderPreservePendingReceipt(Path dbPath)
      throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      seedBaseTables(db);
      PetitionRecord t1 =
          L014PetitionGuardService.submitPetition(db, 101L, "断线测试1", "内容1", 1, 1_700_020_000L);
      PetitionRecord t2 =
          L014PetitionGuardService.submitPetition(db, 101L, "断线测试2", "内容2", 1, 1_700_020_060L);
      L014GmPetitionService.resolvePetition(db, 1L, t1.ticketId(), "CLOSED", "最终回复一");
      L014GmPetitionService.resolvePetition(db, 1L, t2.ticketId(), "CLOSED", "最终回复二");

      // 1. Null frameSender must throw and preserve both pending receipts.
      expectThrows(
          IllegalArgumentException.class,
          () -> L014PetitionReceiptNotifier.deliverPendingReceipts(db, 101L, null),
          "null frameSender must throw IllegalArgumentException");
      check(!isReceiptDelivered(db, t1.ticketId()) && !isReceiptDelivered(db, t2.ticketId()),
          "null frameSender must leave delivered_at NULL");

      // 2. Always-throwing frameSender must propagate exception and leave both delivered_at NULL.
      expectThrows(
          IllegalStateException.class,
          () -> L014PetitionReceiptNotifier.deliverPendingReceipts(db, 101L, frame -> {
            throw new IllegalStateException("simulated disconnect");
          }),
          "throwing frameSender must propagate send failure");
      check(!isReceiptDelivered(db, t1.ticketId()) && !isReceiptDelivered(db, t2.ticketId()),
          "send failure on 1st frame must leave all delivered_at NULL");

      // 3. Partial batch failure: 1st succeeds, 2nd throws -> only 1st marked delivered, 2nd stays NULL.
      AtomicInteger calls = new AtomicInteger();
      List<Packet> partialSent = new ArrayList<>();
      expectThrows(
          IllegalStateException.class,
          () -> L014PetitionReceiptNotifier.deliverPendingReceipts(db, 101L, frame -> {
            if (calls.incrementAndGet() == 2) {
              throw new IllegalStateException("disconnect on 2nd frame");
            }
            partialSent.add(frame);
          }),
          "partial failure must propagate exception");
      check(partialSent.size() == 1, "1st frame was sent before 2nd failed");
      check(isReceiptDelivered(db, t1.ticketId()), "1st succeeded receipt committed as delivered");
      check(!isReceiptDelivered(db, t2.ticketId()), "2nd failed receipt remains delivered_at NULL");

      // 4. Reconnect with healthy frameSender delivers only remaining 2nd receipt and marks delivered_at.
      List<Packet> recoveredFrames = new ArrayList<>();
      List<ReceiptDelivery> recovered =
          L014PetitionReceiptNotifier.deliverPendingReceipts(db, 101L, recoveredFrames::add);
      check(recovered.size() == 1 && recoveredFrames.size() == 1, "retry delivers only remaining receipt");
      check(recovered.get(0).ticketId() == t2.ticketId(), "remaining receipt is ticket #2");
      check(isReceiptDelivered(db, t2.ticketId()), "ticket #2 marked delivered_at after recovery");
      check(L014PetitionReceiptNotifier.peekPendingReceipts(db, 101L).isEmpty(), "0 pending after recovery");
    }
  }

  /** Pre-existing 5-column l014_petition_receipt table must upgrade idempotently without losing pending receipts. */
  private static void testLegacyFiveColumnReceiptTableMigration(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      seedBaseTables(db);
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute(
            "CREATE TABLE p9_tickets ("
                + "id INTEGER PRIMARY KEY AUTOINCREMENT, owner INTEGER NOT NULL, "
                + "created INTEGER NOT NULL, title TEXT NOT NULL, content TEXT NOT NULL, "
                + "category INTEGER NOT NULL)");
        st.execute(
            "CREATE TABLE p9_petition_status ("
                + "ticket_id INTEGER PRIMARY KEY, "
                + "status TEXT NOT NULL DEFAULT 'OPEN' CHECK(status IN ('OPEN','IN_REVIEW','CLOSED')), "
                + "resolution TEXT NOT NULL DEFAULT '', updated_at INTEGER NOT NULL)");
        st.execute(
            "CREATE TABLE l014_petition_receipt ("
                + "ticket_id INTEGER PRIMARY KEY,"
                + "character_id INTEGER NOT NULL,"
                + "gm_note TEXT NOT NULL,"
                + "resolved_at INTEGER NOT NULL,"
                + "delivered_at INTEGER)");
        st.execute("INSERT INTO p9_tickets(id,owner,created,title,content,category) VALUES(90,101,1000,'老库工单','内容',1)");
        st.execute("INSERT INTO p9_petition_status(ticket_id,status,resolution,updated_at) VALUES(90,'IN_REVIEW','老版本核查',1010)");
        st.execute("INSERT INTO l014_petition_receipt(ticket_id,character_id,gm_note,resolved_at,delivered_at) VALUES(90,101,'老版本核查',1010,1020)");
      }
      L014GmPetitionService.resolvePetition(db, 1L, 90L, "CLOSED", "升级后终态回复");
      List<Packet> sent = new ArrayList<>();
      List<ReceiptDelivery> delivered =
          L014PetitionReceiptNotifier.deliverPendingReceipts(db, 101L, sent::add);
      check(delivered.size() == 1 && sent.size() == 1, "migrated legacy receipt delivers final CLOSED note");
      check(delivered.get(0).noticeText().contains("升级后终态回复"), "migrated notice text matches CLOSED note");
    }
  }

  private static void seedBaseTables(Database db) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE account (id INTEGER PRIMARY KEY, login TEXT NOT NULL UNIQUE, banned INTEGER NOT NULL DEFAULT 0)");
      st.execute("CREATE TABLE account_login_profile (account_id INTEGER PRIMARY KEY, is_gm INTEGER NOT NULL DEFAULT 0)");
      st.execute("CREATE TABLE p12_gm_privilege (account_login TEXT PRIMARY KEY, gm_level INTEGER NOT NULL DEFAULT 0)");
      st.execute("CREATE TABLE game_character (id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL, name TEXT NOT NULL)");
      st.execute("INSERT INTO account(id,login,banned) VALUES(1,'gm_alpha',0)");
      st.execute("INSERT INTO account_login_profile(account_id,is_gm) VALUES(1,1)");
      st.execute("INSERT INTO account(id,login,banned) VALUES(10,'player_one',0)");
      st.execute("INSERT INTO account_login_profile(account_id,is_gm) VALUES(10,0)");
      st.execute("INSERT INTO game_character(id,account_id,name) VALUES(101,10,'HeroA')");
      st.execute("INSERT INTO game_character(id,account_id,name) VALUES(102,10,'HeroB')");
    }
  }

  private static int queryOpenCount(Database db, long accountId) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement("SELECT open_count FROM l014_petition_account_quota WHERE account_id=?")) {
      ps.setLong(1, accountId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : -1;
      }
    }
  }

  private static boolean isReceiptDelivered(Database db, long ticketId) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement("SELECT delivered_at FROM l014_petition_receipt WHERE ticket_id=?")) {
      ps.setLong(1, ticketId);
      try (ResultSet rs = ps.executeQuery()) {
        check(rs.next(), "receipt row must exist for ticket " + ticketId);
        return rs.getObject(1) != null;
      }
    }
  }

  private static String queryReceiptStatus(Database db, long ticketId) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement("SELECT receipt_status FROM l014_petition_receipt WHERE ticket_id=?")) {
      ps.setLong(1, ticketId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getString(1) : "";
      }
    }
  }

  private static int queryReceiptRevision(Database db, long ticketId) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement("SELECT revision FROM l014_petition_receipt WHERE ticket_id=?")) {
      ps.setLong(1, ticketId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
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

  private static void expectThrows(
      Class<? extends Throwable> expected, ThrowingRunnable action, String message) {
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
