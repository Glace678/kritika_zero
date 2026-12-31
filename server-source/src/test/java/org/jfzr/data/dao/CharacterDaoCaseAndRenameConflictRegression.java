/* 【模块职责】验证 CharacterDao 大小写无关登录名/角色名匹配、恢复冲突拦截与改名查重权威接口。
 * 【上游入口与下游输出】在独立临时 SQLite 库中调用 AccountDao 与 CharacterDao，不触碰真实存档。
 * 【线程模型与不变量】登录名与角色名查重/软删恢复均遵循 LOWER() 与空白 delete_at 活跃语义；改名查重排除自身行。
 * 【安全修改指南（供人类与轻量 AI 阅读）】仅在临时目录建库并清理；修改后直接运行本类 main 验证。
 */

package org.jfzr.data.dao;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import org.jfzr.data.Database;

public final class CharacterDaoCaseAndRenameConflictRegression {
  private CharacterDaoCaseAndRenameConflictRegression() {}

  public static void main(String[] args) throws Exception {
    Path workDir = Files.createTempDirectory("char-dao-case-rename-");
    Path dbPath = workDir.resolve("case-rename.fixture.db");
    try (Database db = new Database(dbPath.toString())) {
      db.applySchema();
      verifyCaseInsensitiveLoginAndSlots(db);
      verifyCaseInsensitiveNameExistsAndRestoreConflict(db);
      verifyHasRenameNameConflict(db);
      System.out.println("CHARACTER_DAO_CASE_AND_RENAME_CONFLICT_OK");
    } finally {
      deleteDbFiles(dbPath);
      Files.deleteIfExists(workDir);
    }
  }

  private static void verifyCaseInsensitiveLoginAndSlots(Database db) throws SQLException {
    AccountDao accounts = new AccountDao(db);
    CharacterDao dao = new CharacterDao(db);
    long aliceId = accounts.findOrCreate("AliceDao", "pw").id();
    CharacterDao.Character hero = dao.create(aliceId, 0, "HeroAlpha", 1);
    require(hero != null, "创建 HeroAlpha 失败");

    String[] loginVariants = {"AliceDao", "alicedao", "ALICEDAO", "  aLiCeDaO  "};
    for (String login : loginVariants) {
      require(dao.isActiveOwned(login, hero.id()), "isActiveOwned 必须支持大小写无关登录名: " + login);
    }
    setDeleteAt(db, hero.id(), "   ");
    require(dao.isActiveOwned("ALICEDAO", hero.id()), "空白 delete_at 应视为活跃态");
    setDeleteAt(db, hero.id(), null);

    seedSlotEntitlement(db, hero.id(), 2);
    for (String login : loginVariants) {
      int slots = dao.maxCharacterSlots(login);
      require(
          slots == CharacterDao.MAX_ROLE_PER_ACCOUNT + 2,
          "maxCharacterSlots(" + login + ") 应为 10，实际: " + slots);
    }

    require(dao.markDeleted("ALICEDAO", "heroalpha"), "markDeleted 应支持大小写无关登录名与角色名");
    require(!dao.isActiveOwned("AliceDao", hero.id()), "软删后 isActiveOwned 必须返回 false");

    CharacterDao.Character pending = dao.findPendingDeletedByLoginAndName(" alicedao ", "HEROALPHA");
    require(pending != null && pending.id() == hero.id(), "findPendingDeletedByLoginAndName 应命中待删角色");

    require(dao.restore("  ALICEDAO ", "heroalpha"), "restore 应支持大小写无关登录名与角色名");
    require(dao.isActiveOwned("alicedao", hero.id()), "恢复后 isActiveOwned 必须返回 true");
  }

  private static void verifyCaseInsensitiveNameExistsAndRestoreConflict(Database db)
      throws SQLException {
    AccountDao accounts = new AccountDao(db);
    CharacterDao dao = new CharacterDao(db);
    long aliceId = accounts.findOrCreate("RestoreAlice", "pw").id();
    long bobId = accounts.findOrCreate("RestoreBob", "pw").id();

    CharacterDao.Character aliceHero = dao.create(aliceId, 0, "BladeOne", 1);
    require(aliceHero != null, "创建 BladeOne 失败");

    require(dao.nameExists("RestoreAlice", "bladeone"), "活跃角色异大小写 nameExists(login, name) 必须为 true");
    require(dao.nameExists("restorealice", "BLADEONE"), "小写登录名 + 大写角色名 nameExists 必须为 true");
    require(dao.nameExists("RESTOREBOB", "bladeone"), "其他账号查活跃异大小写角色名必须为 true");
    require(dao.nameExistsForAccount(aliceId, "bladeone"), "nameExistsForAccount 活跃异大小写必须为 true");
    require(dao.nameExistsForAccount(bobId, "BLADEONE"), "nameExistsForAccount 跨账号活跃异大小写必须为 true");

    require(dao.markDeleted("RESTOREALICE", "BladeOne"), "软删 BladeOne 失败");
    require(dao.nameExists("restorealice", "bladeone"), "同账号软删期异大小写 nameExists 必须为 true");
    require(dao.nameExistsForAccount(aliceId, "BLADEONE"), "同账号软删期异大小写 nameExistsForAccount 必须为 true");
    require(!dao.nameExists("restorebob", "bladeone"), "其他账号可复用待删角色名");
    require(!dao.nameExistsForAccount(bobId, "bladeone"), "其他账号 nameExistsForAccount 不应被待删角色阻断");

    CharacterDao.Character bobHero = dao.create(bobId, 0, "bladeone", 2);
    require(bobHero != null, "Bob 抢注待删异大小写名称 bladeone 应成功");
    require(!dao.restore("RESTOREALICE", "BladeOne"), "存在活跃异大小写同名角色时 applyRestore 必须拦截恢复");

    setDeleteAt(db, bobHero.id(), "   ");
    require(!dao.restore("restorealice", "bladeone"), "活跃角色 delete_at 为空白串时 applyRestore 仍须拦截恢复");
  }

  private static void verifyHasRenameNameConflict(Database db) throws SQLException {
    AccountDao accounts = new AccountDao(db);
    CharacterDao dao = new CharacterDao(db);
    long aliceId = accounts.findOrCreate("RenameAlice", "pw").id();
    long bobId = accounts.findOrCreate("RenameBob", "pw").id();

    CharacterDao.Character aliceActive = dao.create(aliceId, 0, "HeroMain", 1);
    CharacterDao.Character aliceDeleted = dao.create(aliceId, 1, "HeroOld", 1);
    CharacterDao.Character bobActive = dao.create(bobId, 0, "BobActive", 1);
    CharacterDao.Character bobDeleted = dao.create(bobId, 1, "BobOld", 1);
    require(
        aliceActive != null && aliceDeleted != null && bobActive != null && bobDeleted != null,
        "准备改名测试角色失败");
    require(dao.markDeleted("RenameAlice", "HeroOld"), "软删 HeroOld 失败");
    require(dao.markDeleted("RenameBob", "BobOld"), "软删 BobOld 失败");
    setDeleteAt(db, bobActive.id(), "  ");

    try (Connection conn = db.open()) {
      require(
          CharacterDao.hasRenameNameConflict(conn, aliceId, aliceActive.id(), "bobactive"),
          "必须封锁全服活跃异大小写同名（含空白 delete_at）");
      require(
          CharacterDao.hasRenameNameConflict(conn, aliceId, aliceActive.id(), "heroold"),
          "必须封锁同账号待删异大小写同名");
      require(
          !CharacterDao.hasRenameNameConflict(conn, aliceId, aliceActive.id(), "heromain"),
          "角色自身仅修改大小写不应误报冲突");
      require(
          !CharacterDao.hasRenameNameConflict(conn, aliceId, aliceActive.id(), "bobold"),
          "应允许复用其他账号已待删角色名称");
      require(
          !CharacterDao.hasRenameNameConflict(conn, aliceId, aliceActive.id(), "FreshName"),
          "全新名称不应冲突");
      require(
          !CharacterDao.hasRenameNameConflict(conn, aliceId, aliceActive.id(), null),
          "null 新名称应安全返回 false");
      require(
          !CharacterDao.hasRenameNameConflict(conn, aliceId, aliceActive.id(), "   "),
          "空白新名称应安全返回 false");
    }
  }

  private static void seedSlotEntitlement(Database db, long characterId, int quantity)
      throws SQLException {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE IF NOT EXISTS p12_cashshop_entitlement ("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT,"
              + "character_id INTEGER NOT NULL,"
              + "product_key TEXT NOT NULL,"
              + "quantity INTEGER NOT NULL)");
    }
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "INSERT INTO p12_cashshop_entitlement(character_id, product_key, quantity) "
                    + "VALUES (?, 'premium_player_slot', ?)")) {
      ps.setLong(1, characterId);
      ps.setInt(2, quantity);
      ps.executeUpdate();
    }
  }

  private static void setDeleteAt(Database db, long charId, String deleteAt) throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement("UPDATE game_character SET delete_at = ? WHERE id = ?")) {
      ps.setString(1, deleteAt);
      ps.setLong(2, charId);
      ps.executeUpdate();
    }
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
