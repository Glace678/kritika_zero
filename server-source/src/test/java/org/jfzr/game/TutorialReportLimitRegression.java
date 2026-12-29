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
import java.util.List;
import java.util.Set;
import org.jfzr.data.Database;
import org.jfzr.data.dao.CharacterTutorialDao;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.protocol.TutorialNoticeCodec;

public final class TutorialReportLimitRegression {
  private TutorialReportLimitRegression() {}

  public static void main(String[] args) throws Exception {
    verifyKeyValidationAndWire();
    Path tempDir = Files.createTempDirectory("tutorial-limit-reg-");
    Path dbFile = tempDir.resolve("test.db");
    try (Database db = new Database(dbFile.toString())) {
      initSchema(db);
      verifyDaoLimitsAndIdempotency(db);
      verifySyncAndMergeWithValidAndDirtyHistory(db);
    } finally {
      Files.deleteIfExists(dbFile);
      Files.deleteIfExists(tempDir);
    }
    System.out.println("TutorialReportLimitRegression OK");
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
