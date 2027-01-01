/* 【模块职责】验证 CharacterDao 在同名软删角色行与新建活跃角色行共存时的全生命周期行为。
 * 【上游入口与下游输出】使用独立临时 SQLite 数据库测试 findByLoginAndName、findByName、删除状态与清理逻辑。
 * 【线程模型与不变量】同名活跃行存在时始终优先命中活跃行；旧软删行到期清理不影响活跃行，独立软删契约不变。
 * 【安全修改指南（供人类与轻量 AI 阅读）】仅在临时目录建库并回收；修改后运行 L130CharacterSoftDeleteCollisionTest。
 */

package org.jfzr.hardening;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.time.format.DateTimeParseException;
import org.jfzr.data.Database;
import org.jfzr.data.dao.AccountDao;
import org.jfzr.data.dao.CharacterDao;

public final class L130CharacterSoftDeleteCollisionTest {
  private L130CharacterSoftDeleteCollisionTest() {}

  public static void main(String[] args) throws Exception {
    Path workDir =
        args.length > 0
            ? Path.of(args[0]).toAbsolutePath()
            : Files.createTempDirectory("l130-char-soft-delete-collision-");
    boolean ownDir = args.length == 0;
    Path fixture = workDir.resolve("collision.fixture.db");
    try (Database db = new Database(fixture.toString())) {
      db.applySchema();
      verifyLowSlotSoftDeletedHighSlotActive(db);
      verifyHighSlotSoftDeletedLowSlotActive(db);
      verifyStandaloneSoftDeleteContracts(db);
      System.out.println(
          "L130_CHARACTER_SOFT_DELETE_COLLISION_OK: low-slot, high-slot, expired-purge, "
              + "redelete-active, standalone-lifecycle");
    } finally {
      deleteDbFiles(fixture);
      if (ownDir) {
        Files.deleteIfExists(workDir);
      }
    }
  }

  private static void verifyLowSlotSoftDeletedHighSlotActive(Database db) throws SQLException {
    String login = "collision_low_acc";
    long accId = new AccountDao(db).findOrCreate(login, "").id();
    CharacterDao dao = new CharacterDao(db);

    CharacterDao.Character oldRole = dao.create(accId, 0, "HeroA", 1);
    require(oldRole != null && oldRole.slot() == 0, "create old HeroA in slot 0 failed");
    require(dao.markDeleted(login, "HeroA"), "markDeleted old HeroA failed");
    require(dao.isDeletePending(login, "HeroA"), "old HeroA must be pending before recreate");

    require(
        dao.create(accId, 1, "HeroA", 2) == null,
        "recreating HeroA on same account during delete grace period must be rejected");
    CharacterDao.Character newRole =
        insertLegacyActiveCharacter(db, dao, accId, 1, "HeroA", 2);
    require(newRole != null && newRole.slot() == 1, "seed legacy active HeroA in slot 1 failed");
    require(newRole.id() != oldRole.id(), "new HeroA must have distinct id");

    assertActivePreferred(dao, login, "HeroA", newRole.id(), 1, "low-slot soft-deleted collision");
    require(!dao.restore(login, "HeroA"), "restore must fail while active HeroA exists");

    // Backdate old soft-deleted row past grace period; active row must remain unaffected.
    setDeleteAt(db, oldRole.id(), LocalDateTime.now().minusHours(2).toString());
    assertActivePreferred(dao, login, "HeroA", newRole.id(), 1, "expired old row coexistence");

    int purged = dao.purgeExpiredByLogin(login);
    require(purged == 1, "purgeExpiredByLogin must remove only old expired row, got " + purged);
    require(dao.findById(oldRole.id()) == null, "old expired row must be physically deleted");
    require(dao.findById(newRole.id()) != null, "new active row must remain after purge");
    assertActivePreferred(dao, login, "HeroA", newRole.id(), 1, "post-purge active lookup");

    // Deleting the newly created active HeroA must succeed and become pending.
    require(dao.markDeleted(login, "HeroA"), "markDeleted on new active HeroA must succeed");
    require(dao.isDeletePending(login, "HeroA"), "newly deleted HeroA must be pending");
    require(!dao.isDeleteExpired(login, "HeroA"), "newly deleted HeroA must not be expired");
    require(
        dao.deleteRemainingSeconds(login, "HeroA") > 0L,
        "newly deleted HeroA must have positive remaining seconds");
  }

  private static void verifyHighSlotSoftDeletedLowSlotActive(Database db) throws SQLException {
    String login = "collision_high_acc";
    long accId = new AccountDao(db).findOrCreate(login, "").id();
    CharacterDao dao = new CharacterDao(db);

    CharacterDao.Character oldRole = dao.create(accId, 2, "HeroHigh", 1);
    require(oldRole != null && oldRole.slot() == 2, "create old HeroHigh in slot 2 failed");
    require(dao.markDeleted(login, "HeroHigh"), "markDeleted old HeroHigh failed");

    require(
        dao.create(accId, 0, "HeroHigh", 3) == null,
        "recreating HeroHigh on same account during delete grace period must be rejected");
    CharacterDao.Character newRole =
        insertLegacyActiveCharacter(db, dao, accId, 0, "HeroHigh", 3);
    require(newRole != null && newRole.slot() == 0, "seed legacy active HeroHigh in slot 0 failed");
    assertActivePreferred(dao, login, "HeroHigh", newRole.id(), 0, "high-slot soft-deleted collision");

    setDeleteAt(db, oldRole.id(), LocalDateTime.now().minusHours(1).toString());
    assertActivePreferred(dao, login, "HeroHigh", newRole.id(), 0, "high-slot expired coexistence");
    int purged = dao.purgeExpiredByLogin(login);
    require(purged == 1, "high-slot purge must delete only expired row, got " + purged);
    require(dao.findById(oldRole.id()) == null, "high-slot old row must be deleted");
    assertActivePreferred(dao, login, "HeroHigh", newRole.id(), 0, "high-slot post-purge lookup");
  }

  private static void verifyStandaloneSoftDeleteContracts(Database db) throws SQLException {
    String login = "standalone_acc";
    long accId = new AccountDao(db).findOrCreate(login, "").id();
    CharacterDao dao = new CharacterDao(db);

    CharacterDao.Character role = dao.create(accId, 0, "HeroB", 1);
    require(role != null, "create HeroB failed");
    require(dao.markDeleted(login, "HeroB"), "markDeleted HeroB failed");

    CharacterDao.Character byLogin = dao.findByLoginAndName(login, "HeroB");
    CharacterDao.Character byName = dao.findByName(login, "HeroB");
    require(byLogin != null && byLogin.id() == role.id(), "standalone findByLoginAndName mismatch");
    require(byName != null && byName.id() == role.id(), "standalone findByName mismatch");
    require(dao.isDeletePending(login, "HeroB"), "standalone HeroB must be pending");
    require(!dao.isDeleteExpired(login, "HeroB"), "standalone HeroB must not be expired");
    require(dao.deleteRemainingSeconds(login, "HeroB") > 0L, "standalone remaining must be > 0");

    require(dao.restore(login, "HeroB"), "standalone restore must succeed");
    assertActivePreferred(dao, login, "HeroB", role.id(), 0, "restored standalone HeroB");

    setDeleteAt(db, role.id(), LocalDateTime.now().minusHours(3).toString());
    require(!dao.isDeletePending(login, "HeroB"), "expired HeroB must not be pending");
    require(dao.isDeleteExpired(login, "HeroB"), "expired HeroB must be expired");
    require(dao.deleteRemainingSeconds(login, "HeroB") == 0L, "expired remaining must be 0");
    require(!dao.restore(login, "HeroB"), "expired HeroB restore must fail");

    setDeleteAt(db, role.id(), "corrupted-timestamp");
    assertThrowsIllegalState(
        () -> dao.isDeletePending(login, "HeroB"),
        DateTimeParseException.class,
        "standalone isDeletePending malformed timestamp");
    assertThrowsIllegalState(
        () -> dao.isDeleteExpired(login, "HeroB"),
        DateTimeParseException.class,
        "standalone isDeleteExpired malformed timestamp");
    assertThrowsIllegalState(
        () -> dao.deleteRemainingSeconds(login, "HeroB"),
        DateTimeParseException.class,
        "standalone deleteRemainingSeconds malformed timestamp");
  }

  private static void assertActivePreferred(
      CharacterDao dao,
      String login,
      String name,
      long expectedId,
      int expectedSlot,
      String label) {
    CharacterDao.Character byLogin = dao.findByLoginAndName(login, name);
    CharacterDao.Character byName = dao.findByName(login, name);
    require(
        byLogin != null && byLogin.id() == expectedId && byLogin.slot() == expectedSlot,
        label + ": findByLoginAndName did not return active row");
    require(
        byName != null && byName.id() == expectedId && byName.slot() == expectedSlot,
        label + ": findByName did not return active row");
    require(!dao.isDeletePending(login, name), label + ": active row must not be delete pending");
    require(!dao.isDeleteExpired(login, name), label + ": active row must not be delete expired");
    require(
        dao.deleteRemainingSeconds(login, name) == 0L,
        label + ": active row remaining seconds must be 0");
  }

  private static CharacterDao.Character insertLegacyActiveCharacter(
      Database db, CharacterDao dao, long accountId, int slot, String name, int classId)
      throws SQLException {
    String sql =
        "INSERT INTO game_character(account_id, slot_index, name, class_id, level, exp, gold, dia,"
            + " created_at, updated_at) VALUES (?, ?, ?, ?, 1, 0, 0, 0, ?, ?) RETURNING id";
    String now = LocalDateTime.now().toString();
    long id;
    try (var conn = db.open();
        var ps = conn.prepareStatement(sql)) {
      ps.setLong(1, accountId);
      ps.setInt(2, slot);
      ps.setString(3, name);
      ps.setInt(4, classId);
      ps.setString(5, now);
      ps.setString(6, now);
      try (var rows = ps.executeQuery()) {
        require(rows.next(), "legacy active character insert must return id");
        id = rows.getLong(1);
      }
    }
    return dao.findById(id);
  }

  private static void setDeleteAt(Database db, long charId, String deleteAt) throws SQLException {
    try (var conn = db.open();
        var ps = conn.prepareStatement("UPDATE game_character SET delete_at = ? WHERE id = ?")) {
      ps.setString(1, deleteAt);
      ps.setLong(2, charId);
      ps.executeUpdate();
    }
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
