/* 【模块职责】验证 0xD04F 引导键长度、字符与单角色上限，以及 0x3FC6 脏数据过滤与合并兼容。
 * 【上游入口与下游输出】直接调用 TutorialNoticeCodec、CharacterTutorialDao 与 TutorialProgressSync。
 * 【线程模型与不变量】每次运行使用独立临时 SQLite 库，不触碰真实存档或网络端口。
 * 【安全修改指南（供人类与轻量 AI 阅读）】调整引导上限或校验规则后运行本回归与 ZenithSocialRegression。
 */

package org.jfzr.game;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.data.Database;
import org.jfzr.data.dao.CharacterTutorialDao;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.protocol.TutorialNoticeCodec;

public final class TutorialReportLimitRegression {
  private TutorialReportLimitRegression() {}

  public static void main(String[] args) throws Exception {
    boolean receiptOnly = args.length == 1 && args[0].startsWith("--ordinary-marker-");
    if (!receiptOnly) {
      verifyKeyValidationAndWire();
    }
    Path tempDir = Files.createTempDirectory("tutorial-limit-reg-");
    Path dbFile = tempDir.resolve("test.db");
    try (Database db = new Database(dbFile.toString())) {
      initSchema(db);
      if (receiptOnly) {
        verifyMarkerReceipt(db, args[0].substring("--ordinary-marker-".length()));
        return;
      }
      verifyDaoLimitsAndIdempotency(db);
      verifySyncAndMergeWithValidAndDirtyHistory(db);
      verifyConcurrentReportsNearLimit(db);
      verifyConcurrentDuplicateMarkerReport(db);
    } finally {
      Files.deleteIfExists(dbFile);
      Files.deleteIfExists(tempDir);
    }
    System.out.println("TutorialReportLimitRegression OK");
  }

  private static void verifyMarkerReceipt(Database db, String mode) throws Exception {
    var dao = new CharacterTutorialDao(db, 3);
    String trigger = switch (mode) {
      case "ignore" -> "BEFORE INSERT ON character_tutorial_state BEGIN SELECT RAISE(IGNORE); END";
      case "redirect" -> "AFTER INSERT ON character_tutorial_state BEGIN UPDATE character_tutorial_state "
          + "SET tutorial_id='Later' WHERE rowid=NEW.rowid; END";
      case "normal" -> "";
      default -> throw new IllegalArgumentException(mode);
    };
    try (var connection = db.open(); var sql = connection.createStatement()) {
      if (!trigger.isEmpty()) {
        sql.execute("CREATE TRIGGER ordinary_marker " + trigger);
        boolean refused = false;
        try {
          dao.report(47, "First");
        } catch (IllegalStateException failure) {
          if (!(failure.getCause() instanceof java.sql.SQLException)) {
            throw failure;
          }
          refused = true;
        }
        check(refused && rowCount(db, 47) == 0, "missing or redirected marker must roll back");
        sql.execute("DROP TRIGGER ordinary_marker");
      }
    }
    check(dao.report(47, "First") && dao.report(47, "First"), "ordinary marker retry and duplicate");
    check(dao.state(47).markers().equals(Set.of("First")), "exact marked state after retry");
  }

  private static void verifyKeyValidationAndWire() {
    String len511 = "a".repeat(511);
    String len512 = "a".repeat(512);
    check(TutorialNoticeCodec.isValidTutorialId("TutorialStage"), "valid marker rejected");
    check(TutorialNoticeCodec.isValidTutorialId(len511), "511-char marker must be valid");
    check(!TutorialNoticeCodec.isValidTutorialId(len512), "512-char marker must be rejected");
    check(!TutorialNoticeCodec.isValidTutorialId(""), "empty marker must be rejected");
    check(!TutorialNoticeCodec.isValidTutorialId("   "), "blank marker must be rejected");
    check(!TutorialNoticeCodec.isValidTutorialId("bad key"), "space in marker must be rejected");
    check(!TutorialNoticeCodec.isValidTutorialId("bad\nkey"), "newline in marker must be rejected");
    check(!TutorialNoticeCodec.isValidTutorialId("bad\tkey"), "tab in marker must be rejected");
    check(!TutorialNoticeCodec.isValidTutorialId("bad\u0000key"), "NUL in marker must be rejected");

    byte[] wire511 = TutorialProgressSync.reportBody("Hero", len511);
    var parsed511 = TutorialProgressSync.parseReport(wire511);
    check(parsed511 != null && len511.equals(parsed511.tutorialId()), "511-char 0xD04F must parse");

    byte[] wire512 = TutorialProgressSync.reportBody("Hero", len512);
    check(TutorialProgressSync.parseReport(wire512) == null, "512-char 0xD04F must be rejected");
  }

  private static void verifyDaoLimitsAndIdempotency(Database db) throws Exception {
    CharacterTutorialDao smallCapDao = new CharacterTutorialDao(db, 3);
    String len511 = "k".repeat(511);
    String len512 = "k".repeat(512);

    expectIllegalArg(() -> smallCapDao.report(10L, len512), "DAO must reject 512-char key");
    expectIllegalArg(() -> smallCapDao.report(10L, "bad key"), "DAO must reject whitespace key");
    expectIllegalArg(() -> smallCapDao.report(10L, "bad\nkey"), "DAO must reject control-char key");

    check(smallCapDao.report(10L, len511), "511-char key must persist");
    check(smallCapDao.report(10L, len511), "duplicate report must be idempotent");
    check(rowCount(db, 10L) == 1, "duplicate report must not add row");

    check(smallCapDao.report(10L, "Ep01Stage01_001"), "second key must persist");
    check(smallCapDao.report(10L, "TutorialStage"), "third key must persist");
    check(rowCount(db, 10L) == 3, "expected 3 persisted rows");

    check(!smallCapDao.report(10L, "OverLimitKey"), "key beyond per-character limit must fail");
    check(rowCount(db, 10L) == 3, "rejected key must not increase row count");
    check(smallCapDao.report(10L, "TutorialStage"), "existing key at limit must stay idempotent");
    check(rowCount(db, 10L) == 3, "idempotent replay at limit must not change row count");
    check(smallCapDao.report(11L, "OtherCharKey"), "other character quota must be independent");
  }

  private static void verifySyncAndMergeWithValidAndDirtyHistory(Database db) throws Exception {
    byte[] basePayload = buildAppearancePayload("acc", "Hero", List.of("NativeMarker"));

    CharacterTutorialDao defaultDao = new CharacterTutorialDao(db);
    String len511 = "v".repeat(511);
    check(defaultDao.report(20L, len511), "default DAO must accept 511-char key");
    check(defaultDao.report(20L, "Ep01Stage01_001"), "default DAO must accept valid key");

    CharacterTutorialDao.State cleanState = defaultDao.state(20L);
    Set<String> cleanSanitized = TutorialProgressSync.sanitizeMarkers(20L, cleanState.markers());
    byte[] synced = TutorialNoticeCodec.synchronize(basePayload, cleanState.managed(), cleanSanitized);
    byte[] merged = TutorialNoticeCodec.merge(synced, List.of("Tutorial_WorldBossPopup"));
    Set<String> finalIds = TutorialNoticeCodec.read(merged);
    check(finalIds.contains(len511), "511-char marker missing after merge");
    check(finalIds.contains("Ep01Stage01_001"), "valid marker missing after merge");
    check(finalIds.contains("Tutorial_WorldBossPopup"), "suppressed notice missing after merge");

    seedDirtyHistory(db, 30L);
    CharacterTutorialDao.State dirtyState = defaultDao.state(30L);
    check(dirtyState.markers().size() > TutorialNoticeCodec.MAX_TUTORIAL_COUNT, "dirty fixture size");
    Set<String> sanitizedDirty = TutorialProgressSync.sanitizeMarkers(30L, dirtyState.markers());
    check(sanitizedDirty.size() == CharacterTutorialDao.MAX_MARKERS_PER_CHARACTER, "cap mismatch");

    byte[] dirtySynced =
        TutorialNoticeCodec.synchronize(basePayload, dirtyState.managed(), sanitizedDirty);
    byte[] dirtyMerged =
        TutorialNoticeCodec.merge(dirtySynced, List.of("Tutorial_WorldBossPopup"));
    Set<String> dirtyFinalIds = TutorialNoticeCodec.read(dirtyMerged);
    check(dirtyFinalIds.contains("Tutorial_WorldBossPopup"), "dirty merge lost suppressed notice");
    check(!dirtyFinalIds.contains("x".repeat(600)), "overlong dirty marker leaked");
    check(!dirtyFinalIds.contains("dirty\nkey"), "control-char dirty marker leaked");

    expectIllegalArg(
        () -> TutorialNoticeCodec.synchronize(basePayload, Set.of(), List.of("z".repeat(512))),
        "synchronize must reject 512-char key");
    expectIllegalArg(
        () -> TutorialNoticeCodec.merge(basePayload, List.of("z".repeat(512))),
        "merge must reject 512-char key");
  }

  private static void verifyConcurrentReportsNearLimit(Database db) throws Exception {
    long charId = 40L;
    seedMarkers(db, charId, 1020);
    check(rowCount(db, charId) == 1020, "expected 1020 seeded markers");

    CharacterTutorialDao dao = new CharacterTutorialDao(db);
    int threads = 8;
    int callsPerThread = 2;
    CountDownLatch ready = new CountDownLatch(threads);
    CountDownLatch start = new CountDownLatch(1);
    AtomicInteger returnedTrue = new AtomicInteger();
    AtomicInteger returnedFalse = new AtomicInteger();
    List<Throwable> failures = new CopyOnWriteArrayList<>();

    List<Thread> workers = new ArrayList<>(threads);
    for (int t = 0; t < threads; t++) {
      int workerIndex = t;
      Thread worker =
          new Thread(
              () ->
                  runDistinctReportWorker(
                      dao,
                      charId,
                      workerIndex,
                      callsPerThread,
                      ready,
                      start,
                      returnedTrue,
                      returnedFalse,
                      failures));
      worker.start();
      workers.add(worker);
    }

    ready.await();
    start.countDown();
    for (Thread worker : workers) {
      worker.join();
    }

    check(
        failures.isEmpty(),
        "concurrent reports threw unexpected exceptions: " + failures.size()
            + (failures.isEmpty() ? "" : " first=" + failures.get(0)));
    check(returnedTrue.get() == 4, "expected 4 accepted reports, got " + returnedTrue.get());
    check(returnedFalse.get() == 12, "expected 12 rejected reports, got " + returnedFalse.get());
    check(rowCount(db, charId) == 1024, "expected final row count 1024, got " + rowCount(db, charId));
  }

  private static void runDistinctReportWorker(
      CharacterTutorialDao dao,
      long charId,
      int workerIndex,
      int callsPerThread,
      CountDownLatch ready,
      CountDownLatch start,
      AtomicInteger returnedTrue,
      AtomicInteger returnedFalse,
      List<Throwable> failures) {
    ready.countDown();
    try {
      start.await();
      for (int i = 0; i < callsPerThread; i++) {
        String key = String.format("Conc_%02d_%02d", workerIndex, i);
        if (dao.report(charId, key)) {
          returnedTrue.incrementAndGet();
        } else {
          returnedFalse.incrementAndGet();
        }
      }
    } catch (Throwable failure) {
      failures.add(failure);
    }
  }

  private static void verifyConcurrentDuplicateMarkerReport(Database db) throws Exception {
    long charId = 41L;
    CharacterTutorialDao dao = new CharacterTutorialDao(db);
    int threads = 8;
    CountDownLatch ready = new CountDownLatch(threads);
    CountDownLatch start = new CountDownLatch(1);
    AtomicInteger returnedTrue = new AtomicInteger();
    List<Throwable> failures = new CopyOnWriteArrayList<>();

    List<Thread> workers = new ArrayList<>(threads);
    for (int t = 0; t < threads; t++) {
      Thread worker =
          new Thread(
              () -> {
                ready.countDown();
                try {
                  start.await();
                  if (dao.report(charId, "ConcurrentDupMarker")) {
                    returnedTrue.incrementAndGet();
                  }
                } catch (Throwable failure) {
                  failures.add(failure);
                }
              });
      worker.start();
      workers.add(worker);
    }

    ready.await();
    start.countDown();
    for (Thread worker : workers) {
      worker.join();
    }

    check(
        failures.isEmpty(),
        "concurrent duplicate reports threw unexpected exceptions: " + failures.size()
            + (failures.isEmpty() ? "" : " first=" + failures.get(0)));
    check(returnedTrue.get() == threads, "expected all 8 duplicate reports to return true");
    check(rowCount(db, charId) == 1, "expected exactly 1 row for concurrent duplicate marker");
  }

  private static void seedMarkers(Database db, long charId, int count) throws Exception {
    try (Connection conn = db.open()) {
      conn.setAutoCommit(false);
      try (PreparedStatement insert =
          conn.prepareStatement(
              "INSERT OR IGNORE INTO character_tutorial_state(character_id,tutorial_id)"
                  + " VALUES(?,?)")) {
        for (int index = 0; index < count; index++) {
          insertRaw(insert, charId, String.format("Seed_%04d", index));
        }
        insert.executeBatch();
      }
      conn.commit();
    }
  }

  private static void seedDirtyHistory(Database db, long charId) throws Exception {
    try (Connection conn = db.open()) {
      conn.setAutoCommit(false);
      try (PreparedStatement insert =
          conn.prepareStatement(
              "INSERT OR IGNORE INTO character_tutorial_state(character_id,tutorial_id)"
                  + " VALUES(?,?)")) {
        insertRaw(insert, charId, "x".repeat(600));
        insertRaw(insert, charId, "dirty\nkey");
        insertRaw(insert, charId, "dirty key");
        for (int index = 0; index < 4200; index++) {
          insertRaw(insert, charId, String.format("Hist_%04d", index));
        }
        insert.executeBatch();
      }
      conn.commit();
    }
  }

  private static void insertRaw(PreparedStatement insert, long charId, String key) throws Exception {
    insert.setLong(1, charId);
    insert.setString(2, key);
    insert.addBatch();
  }

  private static byte[] buildAppearancePayload(
      String account, String character, List<String> tutorials) {
    PacketWriter writer =
        new PacketWriter()
            .bytes(RoleListBuilder.wstr(account))
            .bytes(RoleListBuilder.wstr(character));
    for (String tag :
        new String[] {
          "TitleSubGroupRewardStatus",
          "TitleSubGroupStepReward",
          "TitleSubGroupStepRewardEventOption"
        }) {
      writer.fieldTag(tag).fieldTag("associative_array").u32(0L);
    }
    writer.fieldTag("Tutorials").fieldTag("array").u32((long) tutorials.size());
    for (String tutorial : tutorials) {
      writer.bytes(RoleListBuilder.wstr(tutorial));
    }
    return writer.u8(0).toByteArray();
  }

  private static void initSchema(Database db) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_progress("
              + "character_id INTEGER PRIMARY KEY, tutorial_done INTEGER NOT NULL DEFAULT 0)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS tutorial_progress_marker("
              + "tutorial_id TEXT PRIMARY KEY, enabled INTEGER NOT NULL DEFAULT 1, source TEXT)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_tutorial_state("
              + "character_id INTEGER NOT NULL, tutorial_id TEXT NOT NULL,"
              + " reported_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP,"
              + " PRIMARY KEY(character_id, tutorial_id))");
    }
  }

  private static int rowCount(Database db, long charId) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement query =
            conn.prepareStatement(
                "SELECT COUNT(*) FROM character_tutorial_state WHERE character_id=?")) {
      query.setLong(1, charId);
      try (ResultSet rows = query.executeQuery()) {
        return rows.next() ? rows.getInt(1) : 0;
      }
    }
  }

  private static void expectIllegalArg(Runnable action, String message) {
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      return;
    }
    throw new AssertionError(message);
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }
}
