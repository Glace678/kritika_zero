/* 【模块职责】验证 CharacterDao 全部按登录名访问的 SQL 遵循 LOWER(login) 大小写不敏感匹配契约。
 * 【上游入口与下游输出】在独立临时 SQLite 库中调用 AccountDao 与 CharacterDao，不触碰真实存档。
 * 【线程模型与不变量】同一账号的不同大小写及首尾空白登录名命中相同角色集；角色名 ch.name 保持大小写敏感；null/空白不抛 NPE。
 * 【安全修改指南（供人类与轻量 AI 阅读）】仅在临时目录创建与清理测试库；验证入口为直接运行 main。
 */

package org.jfzr.hardening;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.List;
import org.jfzr.data.Database;
import org.jfzr.data.dao.AccountDao;
import org.jfzr.data.dao.CharacterDao;

public final class L130CharacterCaseInsensitiveLoginTest {
  private L130CharacterCaseInsensitiveLoginTest() {}

  public static void main(String[] args) throws Exception {
    Path workDir = Files.createTempDirectory("l130-char-login-nocase-");
    Path dbPath = workDir.resolve("l130.fixture.db");
    try (Database db = new Database(dbPath.toString())) {
      db.applySchema();
      AccountDao accountDao = new AccountDao(db);
      CharacterDao characterDao = new CharacterDao(db);

      AccountDao.Account account = accountDao.findOrCreate("AliceUser", "pw");
      require(account != null && account.id() > 0, "创建混合大小写账号 AliceUser 失败");

      verifyCreateAndLookup(characterDao, account.id());
      verifySixNormalizedLoginEntries(db, accountDao, characterDao);
      verifyLifecycleAndPurge(db, characterDao);
      verifyNullAndBlankInputs(characterDao);
      verifyQueryPlanUsesIndex(db);

      System.out.println("L130_CHARACTER_CASE_INSENSITIVE_LOGIN_OK");
    } finally {
      deleteDbFiles(dbPath);
      Files.deleteIfExists(workDir);
    }
  }

  private static void verifyCreateAndLookup(CharacterDao dao, long expectedAccountId) {
    CharacterDao.Character first = dao.create("aliceuser", 0, "HeroAlpha", 1, 1, null, null);
    require(first != null, "使用全小写登录名 aliceuser 创角必须成功");
    require(first.accountId() == expectedAccountId, "全小写创角必须归属原账号");

    CharacterDao.Character second = dao.create(" ALICEUSER ", 1, "HeroBeta", 2, 1, null, null);
    require(second != null, "使用带空白的大写登录名 ' ALICEUSER ' 创角必须成功");
    require(second.accountId() == expectedAccountId, "大写带空白创角必须归属原账号");

    String[] variants = {"AliceUser", "aliceuser", "ALICEUSER", "  aLiCeUsEr  "};
    for (String login : variants) {
      List<CharacterDao.Character> list = dao.listByLogin(login);
      require(list.size() == 2, "listByLogin(" + login + ") 应返回 2 个角色，实际: " + list.size());
      require(dao.countVisible(login) == 2, "countVisible(" + login + ") 应返回 2");
      require(dao.nextFreeSlot(login) == 2, "nextFreeSlot(" + login + ") 应返回 2");

      CharacterDao.Character byLoginAndName = dao.findByLoginAndName(login, "HeroAlpha");
      require(
          byLoginAndName != null && byLoginAndName.id() == first.id(),
          "findByLoginAndName(" + login + ", HeroAlpha) 必须命中首个角色");

      CharacterDao.Character byName = dao.findByName(login, "HeroBeta");
      require(
          byName != null && byName.id() == second.id(),
          "findByName(" + login + ", HeroBeta) 必须命中第二个角色");
    }

    // 确认角色名 ch.name 保持原有大小写敏感语义
    require(dao.findByName("aliceuser", "heroalpha") == null, "角色名匹配不应变为大小写不敏感");
    require(dao.findByLoginAndName("ALICEUSER", "herobeta") == null, "findByLoginAndName 角色名应保持大小写敏感");
  }

  private static void verifySixNormalizedLoginEntries(
      Database db, AccountDao accountDao, CharacterDao dao) throws SQLException {
    AccountDao.Account mixed = accountDao.findOrCreate("MixedCaseAcc", "pw");
    AccountDao.Account peer = accountDao.findOrCreate("PeerAcc", "pw");
    require(mixed != null && peer != null, "创建 MixedCaseAcc / PeerAcc 失败");

    CharacterDao.Character hero = dao.create(mixed.id(), 0, "Hero", 1);
    CharacterDao.Character blankActive = dao.create(mixed.id(), 1, "BlankActive", 1);
    require(hero != null && blankActive != null, "创建测试角色 Hero / BlankActive 失败");
    setDeleteAt(db, blankActive.id(), "   ");

    String[] variants = {"mixedcaseacc", "MIXEDCASEACC", "  mIxEdCaSeAcC  "};
    for (String login : variants) {
      require(dao.isActiveOwned(login, hero.id()), "isActiveOwned 应对活跃角色返回 true: " + login);
      require(
          dao.isActiveOwned(login, blankActive.id()),
          "isActiveOwned 应对空白 delete_at 活跃角色返回 true: " + login);
    }

    // 活跃态全服大小写查重
    require(dao.nameExists("PeerAcc", "hErO"), "nameExists(peer, hErO) 应命中活跃角色 Hero");
    require(dao.nameExistsForAccount(peer.id(), "hErO"), "nameExistsForAccount(peer, hErO) 应命中活跃角色 Hero");

    // 扩展槽位：p12_cashshop_entitlement
    try (var conn = db.open(); var st = conn.createStatement()) {
      st.executeUpdate(
          "CREATE TABLE IF NOT EXISTS p12_cashshop_entitlement("
              + "character_id INTEGER NOT NULL, product_key TEXT NOT NULL, quantity INTEGER NOT NULL)");
      st.executeUpdate(
          "INSERT INTO p12_cashshop_entitlement(character_id, product_key, quantity) VALUES("
              + hero.id()
              + ", 'premium_player_slot', 2)");
    }
    for (String login : variants) {
      require(
          dao.maxCharacterSlots(login) == CharacterDao.MAX_ROLE_PER_ACCOUNT + 2,
          "maxCharacterSlots(" + login + ") 应返回 10");
    }

    // markDeleted -> findPendingDeletedByLoginAndName -> 同账号/跨账号查重 -> restore
    require(dao.markDeleted("MIXEDCASEACC", "Hero"), "markDeleted 应支持混写登录名");
    for (String login : variants) {
      require(!dao.isActiveOwned(login, hero.id()), "软删后 isActiveOwned 应返回 false: " + login);
      CharacterDao.Character pending = dao.findPendingDeletedByLoginAndName(login, "Hero");
      require(pending != null && pending.id() == hero.id(), "findPendingDeletedByLoginAndName 应命中 Hero: " + login);
      require(
          dao.findPendingDeletedByLoginAndName(login, "hero") == null,
          "findPendingDeletedByLoginAndName 角色名应保持大小写敏感");
      require(dao.nameExists(login, "hErO"), "软删冷静期内同账号 nameExists(login, hErO) 应为 true");
    }
    require(dao.nameExistsForAccount(mixed.id(), "hErO"), "软删冷静期内同账号 nameExistsForAccount 应为 true");
    require(!dao.nameExists("PeerAcc", "hErO"), "软删冷静期内跨账号 nameExists(peer, hErO) 应为 false");
    require(!dao.nameExistsForAccount(peer.id(), "hErO"), "软删冷静期内跨账号 nameExistsForAccount 应为 false");

    require(dao.restore("  mIxEdCaSeAcC  ", "Hero"), "restore 应支持混写带空白登录名");
    require(dao.isActiveOwned("mixedcaseacc", hero.id()), "恢复后 isActiveOwned 应回到 true");
  }

  private static void verifyLifecycleAndPurge(Database db, CharacterDao dao) throws SQLException {
    require(dao.markDeleted("ALICEUSER", "HeroAlpha"), "使用大写登录名 markDeleted 必须成功");
    require(dao.countVisible("aliceuser") == 1, "软删后 countVisible 应为 1");
    require(dao.isDeletePending("  aliceuser  ", "HeroAlpha"), "软删后 isDeletePending 必须为 true");
    require(!dao.isDeleteExpired("AliceUser", "HeroAlpha"), "冷静期内 isDeleteExpired 必须为 false");

    long remaining = dao.deleteRemainingSeconds("aLiCeUsEr", "HeroAlpha");
    require(remaining > 0L, "冷静期内 deleteRemainingSeconds 必须大于 0，实际: " + remaining);

    require(dao.restore(" aliceuser ", "HeroAlpha"), "使用不同大小写登录名 restore 必须成功");
    require(!dao.isDeletePending("ALICEUSER", "HeroAlpha"), "恢复后 isDeletePending 必须为 false");
    require(dao.countVisible("ALICEUSER") == 2, "恢复后 countVisible 应回到 2");

    CharacterDao.Character alpha = dao.findByName("aliceuser", "HeroAlpha");
    require(alpha != null, "恢复后应能查回 HeroAlpha");

    String pastDeadline = LocalDateTime.now().minusHours(2).toString();
    setDeleteAt(db, alpha.id(), pastDeadline);
    require(dao.isDeleteExpired("ALICEUSER", "HeroAlpha"), "过期后 isDeleteExpired 必须为 true");
    require(dao.deleteRemainingSeconds(" aliceuser ", "HeroAlpha") == 0L, "过期后剩余秒数应为 0");

    int purged = dao.purgeExpiredByLogin("  ALICEUSER  ");
    require(purged == 1, "purgeExpiredByLogin 应清理 1 个过期角色，实际: " + purged);
    require(dao.findByName("AliceUser", "HeroAlpha") == null, "清理后 HeroAlpha 应不存在");
    require(dao.countVisible("aliceuser") == 1, "清理后剩余可见角色应为 1");
    require(dao.nextFreeSlot("ALICEUSER") == 0, "清理 0 号槽角色后 nextFreeSlot 应回到 0");
  }

  private static void verifyNullAndBlankInputs(CharacterDao dao) {
    String[] emptyLogins = {null, "", "   "};
    for (String login : emptyLogins) {
      require(dao.listByLogin(login).isEmpty(), "空登录名 listByLogin 必须返回空列表");
      require(dao.countVisible(login) == 0, "空登录名 countVisible 必须返回 0");
      require(dao.findByName(login, "HeroBeta") == null, "空登录名 findByName 必须返回 null");
      require(dao.findByLoginAndName(login, "HeroBeta") == null, "空登录名 findByLoginAndName 必须返回 null");
      require(dao.deleteRemainingSeconds(login, "HeroBeta") == 0L, "空登录名 deleteRemainingSeconds 必须返回 0");
      require(!dao.isDeleteExpired(login, "HeroBeta"), "空登录名 isDeleteExpired 必须返回 false");
      require(!dao.isDeletePending(login, "HeroBeta"), "空登录名 isDeletePending 必须返回 false");
      require(!dao.markDeleted(login, "HeroBeta"), "空登录名 markDeleted 必须返回 false");
      require(!dao.restore(login, "HeroBeta"), "空登录名 restore 必须返回 false");
      require(dao.purgeExpiredByLogin(login) == 0, "空登录名 purgeExpiredByLogin 必须返回 0");
      require(dao.nextFreeSlot(login) == 0, "空登录名 nextFreeSlot 必须返回 0");
      require(dao.create(login, 3, "GhostHero", 1, 1, null, null) == null, "空登录名 create 必须返回 null");
    }
  }

  private static void verifyQueryPlanUsesIndex(Database db) throws SQLException {
    String directPlan = explainPlan(db, "SELECT id FROM account WHERE LOWER(login) = ?", "aliceuser");
    require(
        directPlan.contains("idx_account_login_nocase"),
        "直接查询计划未命中 idx_account_login_nocase: " + directPlan);

    String joinPlan =
        explainPlan(
            db,
            "SELECT ch.id FROM game_character ch JOIN account a ON a.id = ch.account_id WHERE LOWER(a.login) = LOWER(?)",
            "aliceuser");
    require(
        joinPlan.contains("idx_account_login_nocase"),
        "JOIN 查询计划未命中 idx_account_login_nocase: " + joinPlan);
  }

  private static String explainPlan(Database db, String sql, String param) throws SQLException {
    StringBuilder plan = new StringBuilder();
    try (var conn = db.open();
        var ps = conn.prepareStatement("EXPLAIN QUERY PLAN " + sql)) {
      ps.setString(1, param);
      try (var rs = ps.executeQuery()) {
        while (rs.next()) {
          plan.append(rs.getString(4)).append('\n');
        }
      }
    }
    return plan.toString();
  }

  private static void setDeleteAt(Database db, long charId, String deleteAt) throws SQLException {
    try (var conn = db.open();
        var ps = conn.prepareStatement("UPDATE game_character SET delete_at = ? WHERE id = ?")) {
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
