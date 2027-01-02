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
import org.jfzr.economy.MailService;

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
      checkZeroRowDeleteSavepointRollback(mainDb);
      System.out.println(
          "L130_CHARACTER_AND_WAVE_DAO_OK: updateGender, create(long), updateAnonymity, whole-minute-boundary, zero-row-savepoint-rollback");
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
    }
  }

  private static void checkZeroRowDeleteSavepointRollback(Path mainDb) throws Exception {
    try (var db = new Database(mainDb.toString())) {
      String senderLogin = "sp_mail_sender_acc";
      String victimLogin = "sp_mail_victim_acc";
      long senderAccId = new AccountDao(db).findOrCreate(senderLogin, "").id();
      long victimAccId = new AccountDao(db).findOrCreate(victimLogin, "").id();
      CharacterDao dao = new CharacterDao(db);

      CharacterDao.Character sender = dao.create(senderAccId, 0, "sp_sender_hero", 1);
      CharacterDao.Character victim = dao.create(victimAccId, 0, "sp_victim_hero", 1);
      require(sender != null && victim != null, "seed savepoint rollback characters failed");

      String expiredDeleteAt = "2026-12-30T11:00:00";
      LocalDateTime purgeNow = LocalDateTime.of(2026, 12, 30, 12, 0, 0);
      long mailId = seedUnclaimedMailWithAttachment(db, sender.id(), victim.id());
      setDeleteAt(db, victim.id(), expiredDeleteAt);

      installDeleteMismatchTrigger(db, victim.id());
      try {
        int purgedZero = dao.purgeExpiredByLogin(victimLogin, purgeNow);
        require(purgedZero == 0, "zero-row delete must return 0, got " + purgedZero);
      } finally {
        dropDeleteMismatchTrigger(db);
      }

      require(
          dao.findByName(victimLogin, "sp_victim_hero") != null,
          "victim character must still exist after zero-row delete");
      require(
          expiredDeleteAt.equals(rawDeleteAt(db, victim.id())),
          "victim delete_at must be rolled back to original expired timestamp");
      require(
          readMailDeleted(db, mailId) == 0,
          "track2_mail.deleted must remain 0 after savepoint rollback");
      require(
          "HELD".equals(readAttachmentState(db, mailId)),
          "mail_attachments.state must remain HELD after savepoint rollback");
      require(
          countOwnerMails(db, sender.id()) == 0,
          "sender must not receive return mail after savepoint rollback");

      int purgedNormal = dao.purgeExpiredByLogin(victimLogin, purgeNow);
      require(purgedNormal == 1, "normal purge must delete 1 row, got " + purgedNormal);
      require(
          dao.findByName(victimLogin, "sp_victim_hero") == null,
          "victim character must be deleted on normal purge");
      require(
          countOwnerReturnMails(db, sender.id()) == 1,
          "sender must receive 1 MAIL_RETURN message on normal purge");
      require(
          countHeldAttachmentsForOwner(db, sender.id()) == 1,
          "returned mail must hold the attachment for sender on normal purge");
    }
  }

  private static long seedUnclaimedMailWithAttachment(
      Database db, long senderId, long recipientId) throws SQLException {
    try (var conn = db.open();
        Statement st = conn.createStatement()) {
      MailService.ensureSchema(conn);
      st.execute(
          "CREATE TABLE IF NOT EXISTS p4_mail_delivery("
              + "owner INTEGER NOT NULL REFERENCES game_character(id) ON DELETE CASCADE,"
              + "source_key TEXT NOT NULL,"
              + "mail_id INTEGER NOT NULL UNIQUE REFERENCES track2_mail(id) ON DELETE CASCADE,"
              + "PRIMARY KEY(owner,source_key))");
      long mailId;
      try (var ps =
          conn.prepareStatement(
              "INSERT INTO track2_mail(owner,milestone,title,message,sent_at,gold,item,quantity)"
                  + " VALUES(?,-1,'EscrowMail','body',unixepoch(),100,'sword_01',1) RETURNING id")) {
        ps.setLong(1, recipientId);
        try (var rs = ps.executeQuery()) {
          require(rs.next(), "insert track2_mail failed");
          mailId = rs.getLong(1);
        }
      }
      try (var ps =
          conn.prepareStatement(
              "INSERT INTO mail_currency_meta(mail_id,sender_id,sender_name,dia,quartz,mail_kind)"
                  + " VALUES(?,?,'sp_sender_hero',10,5,'PLAYER')")) {
        ps.setLong(1, mailId);
        ps.setLong(2, senderId);
        ps.executeUpdate();
      }
      try (var ps =
          conn.prepareStatement(
              "INSERT INTO mail_attachments(mail_id,item_uid,origin_uid,item_id,item_row_id,"
                  + "grade,durability,stack_count,enhance_level,option_choice,tab,origin_slot,state)"
                  + " VALUES(?,90001,90001,'sword_01',101,'RARE',100.0,1,0,NULL,0,0,'HELD')")) {
        ps.setLong(1, mailId);
        ps.executeUpdate();
      }
      return mailId;
    }
  }

  private static void installDeleteMismatchTrigger(Database db, long victimId) throws SQLException {
    try (var conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute("DROP TRIGGER IF EXISTS tr_l130_test_purge_zero_row");
      st.execute(
          "CREATE TRIGGER tr_l130_test_purge_zero_row "
              + "AFTER UPDATE OF deleted ON track2_mail "
              + "WHEN NEW.owner = " + victimId + " AND NEW.deleted = 1 "
              + "BEGIN UPDATE game_character SET delete_at = NULL WHERE id = NEW.owner; END");
    }
  }

  private static void dropDeleteMismatchTrigger(Database db) throws SQLException {
    try (var conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute("DROP TRIGGER IF EXISTS tr_l130_test_purge_zero_row");
    }
  }

  private static String rawDeleteAt(Database db, long charId) throws SQLException {
    try (var conn = db.open();
        var ps = conn.prepareStatement("SELECT delete_at FROM game_character WHERE id = ?")) {
      ps.setLong(1, charId);
      try (var rs = ps.executeQuery()) {
        return rs.next() ? rs.getString(1) : null;
      }
    }
  }

  private static int readMailDeleted(Database db, long mailId) throws SQLException {
    try (var conn = db.open();
        var ps = conn.prepareStatement("SELECT deleted FROM track2_mail WHERE id = ?")) {
      ps.setLong(1, mailId);
      try (var rs = ps.executeQuery()) {
        require(rs.next(), "track2_mail row missing id=" + mailId);
        return rs.getInt(1);
      }
    }
  }

  private static String readAttachmentState(Database db, long mailId) throws SQLException {
    try (var conn = db.open();
        var ps = conn.prepareStatement("SELECT state FROM mail_attachments WHERE mail_id = ?")) {
      ps.setLong(1, mailId);
      try (var rs = ps.executeQuery()) {
        require(rs.next(), "mail_attachments row missing mail_id=" + mailId);
        return rs.getString(1);
      }
    }
  }

  private static int countOwnerMails(Database db, long ownerId) throws SQLException {
    try (var conn = db.open();
        var ps = conn.prepareStatement("SELECT COUNT(*) FROM track2_mail WHERE owner = ?")) {
      ps.setLong(1, ownerId);
      try (var rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static int countOwnerReturnMails(Database db, long ownerId) throws SQLException {
    try (var conn = db.open();
        var ps =
            conn.prepareStatement(
                "SELECT COUNT(*) FROM track2_mail m "
                    + "JOIN mail_currency_meta meta ON meta.mail_id = m.id "
                    + "WHERE m.owner = ? AND m.deleted = 0 AND meta.mail_kind = 'MAIL_RETURN'")) {
      ps.setLong(1, ownerId);
      try (var rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static int countHeldAttachmentsForOwner(Database db, long ownerId) throws SQLException {
    try (var conn = db.open();
        var ps =
            conn.prepareStatement(
                "SELECT COUNT(*) FROM mail_attachments a "
                    + "JOIN track2_mail m ON m.id = a.mail_id "
                    + "WHERE m.owner = ? AND a.state = 'HELD'")) {
      ps.setLong(1, ownerId);
      try (var rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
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
