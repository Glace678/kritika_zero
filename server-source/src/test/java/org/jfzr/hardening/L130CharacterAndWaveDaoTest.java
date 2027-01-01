/* 【模块职责】验证 CharacterDao 失败契约、整分钟删除边界比较与 WaveCharacterState.updateAnonymity 真实返回。
 * 【上游入口与下游输出】在独立临时 SQLite 数据库上调用 CharacterDao 与 SessionValuesDao.updateAnonymity，不触碰真实存档。
 * 【线程模型与不变量】异常不得静默吞掉；整分钟边界 restore 与 purgeExpiredByLogin 严格互补；缺失账号写入返回 false。
 * 【安全修改指南（供人类与轻量 AI 阅读）】仅在临时目录建库并清理，运行后验证退出码为 0。
 */

package org.jfzr.hardening;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.LocalDateTime;
import org.jfzr.data.Database;
import org.jfzr.data.dao.AccountDao;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.SessionValuesDao;

public final class L130CharacterAndWaveDaoTest {
  private L130CharacterAndWaveDaoTest() {}

  public static void main(String[] args) throws Exception {
    Path workDir = Files.createTempDirectory("l130-dao-hardening-");
    Path mainDb = workDir.resolve("main.fixture.db");
    Path missingTableDb = workDir.resolve("missing-table.fixture.db");
    Path minimalAnonDb = workDir.resolve("minimal-anon.fixture.db");
    try {
      checkUpdateGenderContracts(mainDb, missingTableDb);
      checkCreateLongContracts(mainDb, missingTableDb);
      checkWaveUpdateAnonymityContracts(mainDb, minimalAnonDb);
      checkWholeMinuteBoundaryComplementarity(mainDb);
      System.out.println(
          "L130_CHARACTER_AND_WAVE_DAO_OK: updateGender, create(long), updateAnonymity, whole-minute-boundary");
    } finally {
      deleteDbFiles(mainDb);
      deleteDbFiles(missingTableDb);
      deleteDbFiles(minimalAnonDb);
      Files.deleteIfExists(workDir);
    }
  }

  private static void checkUpdateGenderContracts(Path mainDb, Path missingTableDb) throws Exception {
    try (var db = new Database(missingTableDb.toString())) {
      CharacterDao dao = new CharacterDao(db);
      assertThrowsIllegalArgument(() -> dao.updateGender(0L, 1), "updateGender id=0");
      assertThrowsIllegalArgument(() -> dao.updateGender(-5L, 1), "updateGender id<0");
      assertThrowsIllegalArgument(() -> dao.updateGender(1L, -1), "updateGender gender<0");
      assertThrowsIllegalState(
          () -> dao.updateGender(1L, 1), SQLException.class, "updateGender missing table");
    }

    try (var db = new Database(mainDb.toString())) {
      db.applySchema();
      long accId = new AccountDao(db).findOrCreate("gender_acc", "").id();
      CharacterDao dao = new CharacterDao(db);
      CharacterDao.Character ch = dao.create(accId, 0, "gender_hero", 1);
      require(ch != null, "seed gender_hero failed");

      assertThrowsIllegalStateNoCause(
          () -> dao.updateGender(999_999L, 1), "updateGender nonexistent character");

      dao.updateGender(ch.id(), 2);
      require(readGender(db, ch.id()) == 2, "updateGender must persist gender=2");
      dao.updateGender(ch.id(), 0);
      require(readGender(db, ch.id()) == 0, "updateGender must allow gender=0");
    }
  }

  private static void checkCreateLongContracts(Path mainDb, Path missingTableDb) throws Exception {
    try (var db = new Database(missingTableDb.toString())) {
      CharacterDao dao = new CharacterDao(db);
      assertThrowsIllegalState(
          () -> dao.create(1L, 0, "missing_table_hero", 1),
          SQLException.class,
          "create(long) missing table");
    }

    try (var db = new Database(mainDb.toString())) {
      long accId = new AccountDao(db).findOrCreate("create_long_acc", "").id();
      CharacterDao dao = new CharacterDao(db);
      CharacterDao.Character first = dao.create(accId, 0, "unique_hero", 1);
      require(first != null, "initial create(long) must succeed");
      require(
          dao.create(accId, 0, "another_hero", 1) == null,
          "create(long) duplicate slot must return null");
      require(
          dao.create(accId, 1, "unique_hero", 1) == null,
          "create(long) duplicate active name must return null");
    }
  }

  private static void checkWaveUpdateAnonymityContracts(Path mainDb, Path minimalAnonDb)
      throws Exception {
    try (var db = new Database(mainDb.toString())) {
      long existingAccId = new AccountDao(db).findOrCreate("anon_acc", "").id();
      long missingAccId = existingAccId + 10_000L;
      SessionValuesDao sessionDao = new SessionValuesDao(db);

      require(
          !SessionValuesDao.updateAnonymity(db, existingAccId, true),
          "updateAnonymity must return false when account_login_profile table is missing");

      try (var conn = db.open(); Statement st = conn.createStatement()) {
        st.execute(
            "CREATE TABLE IF NOT EXISTS account_login_profile("
                + "account_id INTEGER PRIMARY KEY, is_anonymity INTEGER NOT NULL DEFAULT 0)");
      }

      require(
          !SessionValuesDao.updateAnonymity(db, missingAccId, true),
          "updateAnonymity must return false for nonexistent account");
      require(
          countAnonymityRows(db, missingAccId) == 0,
          "updateAnonymity must not insert row for nonexistent account");

      require(
          SessionValuesDao.updateAnonymity(db, existingAccId, true),
          "updateAnonymity must return true for existing account");
      require(sessionDao.isAnonymity(existingAccId), "anonymity=true must be persisted");

      require(
          SessionValuesDao.updateAnonymity(db, existingAccId, false),
          "updateAnonymity toggle to false must return true");
      require(!sessionDao.isAnonymity(existingAccId), "anonymity=false must be persisted");
    }

    try (var db = new Database(minimalAnonDb.toString())) {
      try (var conn = db.open(); Statement st = conn.createStatement()) {
        st.execute(
            "CREATE TABLE account_login_profile("
                + "account_id INTEGER PRIMARY KEY, is_anonymity INTEGER NOT NULL DEFAULT 0)");
      }
      require(
          SessionValuesDao.updateAnonymity(db, 42L, true),
          "minimal DB without account table must still allow updateAnonymity");
      require(
          new SessionValuesDao(db).isAnonymity(42L),
          "minimal DB updateAnonymity must persist value");
    }
  }

  private static void checkWholeMinuteBoundaryComplementarity(Path mainDb) throws Exception {
    try (var db = new Database(mainDb.toString())) {
      String login = "whole_min_acc";
      long accId = new AccountDao(db).findOrCreate(login, "").id();
      CharacterDao dao = new CharacterDao(db);

      // Case 1: delete_at = "2026-12-30T12:00:00", now = LocalDateTime.of(2026, 12, 30, 12, 0)
      LocalDateTime wholeMinuteNow = LocalDateTime.of(2026, 12, 30, 12, 0);
      CharacterDao.Character withSeconds = dao.create(accId, 0, "wm_with_sec", 1);
      CharacterDao.Character futureAfterWholeMinute = dao.create(accId, 1, "wm_future_sec", 1);
      require(withSeconds != null && futureAfterWholeMinute != null, "seed case 1 failed");

      setDeleteAt(db, withSeconds.id(), "2026-12-30T12:00:00");
      setDeleteAt(db, futureAfterWholeMinute.id(), "2026-12-30T12:00:01");

      require(
          !dao.restore(login, "wm_with_sec", wholeMinuteNow),
          "restore must reject delete_at='2026-12-30T12:00:00' at now=2026-12-30T12:00");
      int purged1 = dao.purgeExpiredByLogin(login, wholeMinuteNow);
      require(purged1 == 1, "purgeExpiredByLogin must purge wm_with_sec, got " + purged1);
      require(dao.findByName(login, "wm_with_sec") == null, "wm_with_sec must be deleted");
      require(
          dao.findByName(login, "wm_future_sec") != null,
          "wm_future_sec must survive purge at 12:00");

      require(
          dao.restore(login, "wm_future_sec", wholeMinuteNow),
          "restore must succeed for wm_future_sec at 12:00");
      require(
          "2026-12-30T12:00:00".equals(rawUpdatedAt(db, futureAfterWholeMinute.id())),
          "restore updated_at must use ISO_LOCAL_DATE_TIME with :00 seconds");

      // Case 2: reverse - legacy 16-char delete_at = "2026-12-30T12:00", now = 2026-12-30T12:00:00
      LocalDateTime explicitSecondsNow = LocalDateTime.of(2026, 12, 30, 12, 0, 0);
      CharacterDao.Character legacyExact = dao.create(accId, 2, "wm_legacy_exact", 1);
      CharacterDao.Character legacyFuture = dao.create(accId, 3, "wm_legacy_future", 1);
      require(legacyExact != null && legacyFuture != null, "seed case 2 failed");

      setDeleteAt(db, legacyExact.id(), "2026-12-30T12:00");
      setDeleteAt(db, legacyFuture.id(), "2026-12-30T12:01");

      require(
          !dao.restore(login, "wm_legacy_exact", explicitSecondsNow),
          "restore must reject legacy 16-char delete_at='2026-12-30T12:00' at 12:00:00");
      int purged2 = dao.purgeExpiredByLogin(login, explicitSecondsNow);
      require(purged2 == 1, "purgeExpiredByLogin must purge wm_legacy_exact, got " + purged2);
      require(dao.findByName(login, "wm_legacy_exact") == null, "wm_legacy_exact must be deleted");
      require(
          dao.restore(login, "wm_legacy_future", explicitSecondsNow),
          "restore must succeed for legacy 16-char future timestamp");

      checkWholeMinuteRestoreByIdBoundary(db);
    }
  }

  private static void checkWholeMinuteRestoreByIdBoundary(Database db) throws SQLException {
    String login = "whole_min_by_id_acc";
    long accId = new AccountDao(db).findOrCreate(login, "").id();
    CharacterDao dao = new CharacterDao(db);
    LocalDateTime boundary = LocalDateTime.of(2026, 12, 31, 12, 0, 0);

    CharacterDao.Character exactSec = dao.create(accId, 0, "wm_id_exact", 1);
    CharacterDao.Character futureSec = dao.create(accId, 1, "wm_id_future", 1);
    CharacterDao.Character legacyExact = dao.create(accId, 2, "wm_id_legacy", 1);
    require(exactSec != null && futureSec != null && legacyExact != null, "seed restoreById case failed");

    setDeleteAt(db, exactSec.id(), "2026-12-31T12:00:00");
    setDeleteAt(db, futureSec.id(), "2026-12-31T12:00:01");
    setDeleteAt(db, legacyExact.id(), "2026-12-31T12:00");

    require(
        !dao.restoreById(exactSec.id(), boundary),
        "restoreById must reject delete_at='2026-12-31T12:00:00' at 2026-12-31T12:00:00");
    require(
        !dao.restoreById(legacyExact.id(), boundary),
        "restoreById must reject legacy delete_at='2026-12-31T12:00' at 2026-12-31T12:00:00");
    require(
        dao.restoreById(futureSec.id(), boundary),
        "restoreById must succeed for delete_at='2026-12-31T12:00:01' at 2026-12-31T12:00:00");
    require(
        "2026-12-31T12:00:00".equals(rawUpdatedAt(db, futureSec.id())),
        "restoreById updated_at must use ISO_LOCAL_DATE_TIME with :00 seconds");

    int purged = dao.purgeExpiredByLogin(login, boundary);
    require(purged == 2, "purgeExpiredByLogin must purge exactSec and legacyExact, got " + purged);
    require(dao.findByName(login, "wm_id_exact") == null, "wm_id_exact must be deleted");
    require(dao.findByName(login, "wm_id_legacy") == null, "wm_id_legacy must be deleted");
    require(dao.findByName(login, "wm_id_future") != null, "wm_id_future must survive purge");
  }

  private static int readGender(Database db, long charId) throws SQLException {
    try (var conn = db.open();
        var ps = conn.prepareStatement("SELECT gender FROM game_character WHERE id = ?")) {
      ps.setLong(1, charId);
      try (var rs = ps.executeQuery()) {
        require(rs.next(), "character row missing id=" + charId);
        return rs.getInt(1);
      }
    }
  }

  private static int countAnonymityRows(Database db, long accountId) throws SQLException {
    try (var conn = db.open();
        var ps =
            conn.prepareStatement(
                "SELECT COUNT(*) FROM account_login_profile WHERE account_id = ?")) {
      ps.setLong(1, accountId);
      try (var rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static void setDeleteAt(Database db, long charId, String deleteAt) throws SQLException {
    try (var conn = db.open();
        var ps = conn.prepareStatement("UPDATE game_character SET delete_at = ? WHERE id = ?")) {
      ps.setString(1, deleteAt);
      ps.setLong(2, charId);
      ps.executeUpdate();
    }
  }

  private static String rawUpdatedAt(Database db, long charId) throws SQLException {
    try (var conn = db.open();
        var ps = conn.prepareStatement("SELECT updated_at FROM game_character WHERE id = ?")) {
      ps.setLong(1, charId);
      try (var rs = ps.executeQuery()) {
        return rs.next() ? rs.getString(1) : null;
      }
    }
  }

  private static void assertThrowsIllegalArgument(Runnable action, String label) {
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      return;
    }
    throw new AssertionError(label + " must throw IllegalArgumentException");
  }

  private static void assertThrowsIllegalState(
      Runnable action, Class<? extends Throwable> expectedCause, String label) {
    try {
      action.run();
    } catch (IllegalStateException expected) {
      if (!expectedCause.isInstance(expected.getCause())) {
        throw new AssertionError(label + " unexpected cause: " + expected.getCause(), expected);
      }
      return;
    }
    throw new AssertionError(label + " must throw IllegalStateException");
  }

  private static void assertThrowsIllegalStateNoCause(Runnable action, String label) {
    try {
      action.run();
    } catch (IllegalStateException expected) {
      return;
    }
    throw new AssertionError(label + " must throw IllegalStateException");
  }

  private static void deleteDbFiles(Path dbPath) throws Exception {
    Files.deleteIfExists(dbPath);
    Files.deleteIfExists(Path.of(dbPath + "-wal"));
    Files.deleteIfExists(Path.of(dbPath + "-shm"));
  }

  private static void require(boolean condition, String reason) {
    if (!condition) {
      throw new AssertionError(reason);
    }
  }
}
