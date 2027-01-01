// 【模块职责】回归验证 EscrowGuard 在存在未领资产邮件及叠加活跃交易会话时的托管来源聚合与不可变契约。
// 【上游入口与下游输出】独立 main 入口在隔离临时 SQLite 库中驱动 EscrowGuard、CharacterDao、L055 与 L067 守卫校验。
// 【线程模型与不变量】单线程隔离临时库执行并在结束时清理；公开方法返回的托管来源列表必须始终不可变。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 EscrowGuard 列表聚合或邮件托管查询后运行本回归测试。

package org.jfzr.hardening;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.List;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.dao.AccountDao;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.economy.EscrowGuard;
import org.jfzr.economy.MailService;
import org.jfzr.economy.TradeTransactionService;
import org.jfzr.redteam.guards.L055_DeleteEscrowGuard;
import org.jfzr.redteam.guards.L067_EscrowDeleteAndRecoveryGuard;

public final class TradeEscrowGuardMailRegression {
  private static int checks;

  private TradeEscrowGuardMailRegression() {}

  public static void main(String[] args) throws Exception {
    checks = 0;
    Path work = Files.createTempDirectory("jfzr-escrow-mail-regression-");
    Path dbPath = work.resolve("escrow-mail.db");
    try (Database db = openIsolatedDb(dbPath)) {
      verifyMailOnlyGoldAndAttachment(db);
      verifyTradeSessionPlusUnclaimedMail(db);
      verifyDeleteGuardsWithUnclaimedMail(db);
      verifyNoUnclaimedMailRemainsCleanAndImmutable(db);
      System.out.println("PASS: TradeEscrowGuardMailRegression checks=" + checks);
    } finally {
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(Path.of(dbPath + "-wal"));
      Files.deleteIfExists(Path.of(dbPath + "-shm"));
      Files.deleteIfExists(work);
    }
  }

  private static void verifyMailOnlyGoldAndAttachment(Database db) throws Exception {
    long senderAcct = ensureAccount(db, "mail_sender_acct");
    long receiverAcct = ensureAccount(db, "mail_receiver_acct");
    long senderId = createChar(db, senderAcct, 0, "MailSender", 50000L, 500L);
    long receiverId = createChar(db, receiverAcct, 0, "MailOnlyHero", 10000L, 100L);

    var mailService = new MailService(db);
    mailService.sendMail(senderId, "MailOnlyHero", "金币邮件", "测试未领金币", 500L, 0L, 0L, List.of());

    try (Connection conn = db.open()) {
      List<String> allSources = EscrowGuard.listActiveEscrowSources(conn, receiverId);
      List<String> nonMailSources = EscrowGuard.listActiveNonMailEscrowSources(conn, receiverId);
      require(EscrowGuard.hasActiveEscrow(conn, receiverId), "仅存在未领金币邮件时 hasActiveEscrow 应为 true");
      require(!EscrowGuard.hasActiveNonMailEscrow(conn, receiverId),
          "仅存在未领金币邮件时 hasActiveNonMailEscrow 应为 false");
      require(allSources.equals(List.of("track2_mail")),
          "仅存在未领金币邮件时应返回 [track2_mail]，实际: " + allSources);
      require(nonMailSources.isEmpty(), "非邮件托管来源应为空，实际: " + nonMailSources);
      assertUnmodifiable(allSources, "仅邮件场景 listActiveEscrowSources");
      assertUnmodifiable(nonMailSources, "仅邮件场景 listActiveNonMailEscrowSources");
    }

    // 清理金币邮件后验证仅存在 HELD 附件邮件同样返回 track2_mail 且不可变
    exec(db, "UPDATE track2_mail SET claimed=1 WHERE owner=" + receiverId);
    var attachMail = mailService.sendMail(
        senderId, "MailOnlyHero", "附件邮件", "测试附件", 0L, 0L, 0L, List.of());
    exec(db, "INSERT INTO mail_attachments(mail_id,item_uid,origin_uid,item_id,item_row_id,"
        + "grade,durability,stack_count,enhance_level,option_choice,tab,origin_slot,state) "
        + "VALUES(" + attachMail.mailId()
        + ",88001,88001,'Equip_Blade_01',10,'RARE',100.0,1,0,'',0,0,'HELD')");
    try (Connection conn = db.open()) {
      List<String> attachSources = EscrowGuard.listActiveEscrowSources(conn, receiverId);
      require(attachSources.equals(List.of("track2_mail")),
          "仅存在未领 HELD 附件邮件时应返回 [track2_mail]，实际: " + attachSources);
      assertUnmodifiable(attachSources, "仅附件邮件场景 listActiveEscrowSources");
    }
  }

  private static void verifyTradeSessionPlusUnclaimedMail(Database db) throws Exception {
    long acctA = ensureAccount(db, "combo_acct_a");
    long acctB = ensureAccount(db, "combo_acct_b");
    long charA = createChar(db, acctA, 0, "ComboHeroA", 50000L, 500L);
    long charB = createChar(db, acctB, 0, "ComboHeroB", 50000L, 500L);

    new TradeTransactionService(db, Clock.systemUTC(), 0L).beginOpenTrade(charA, charB, "ComboHeroB");
    new MailService(db).sendMail(charB, "ComboHeroA", "交易邮件", "组合托管", 200L, 0L, 0L, List.of());

    try (Connection conn = db.open()) {
      List<String> allSources = EscrowGuard.listActiveEscrowSources(conn, charA);
      List<String> nonMailSources = EscrowGuard.listActiveNonMailEscrowSources(conn, charA);
      require(EscrowGuard.hasActiveEscrow(conn, charA), "交易+邮件组合场景 hasActiveEscrow 应为 true");
      require(EscrowGuard.hasActiveNonMailEscrow(conn, charA), "交易+邮件组合场景 hasActiveNonMailEscrow 应为 true");
      require(allSources.equals(List.of("trade_sessions", "track2_mail")),
          "交易+邮件组合场景应返回 [trade_sessions, track2_mail]，实际: " + allSources);
      require(nonMailSources.equals(List.of("trade_sessions")),
          "交易+邮件组合场景非邮件来源应仅包含 [trade_sessions]，实际: " + nonMailSources);
      assertUnmodifiable(allSources, "交易+邮件组合场景 listActiveEscrowSources");
      assertUnmodifiable(nonMailSources, "交易+邮件组合场景 listActiveNonMailEscrowSources");
    }
  }

  private static void verifyDeleteGuardsWithUnclaimedMail(Database db) throws Exception {
    long senderAcct = ensureAccount(db, "guard_sender_acct");
    long victimAcct = ensureAccount(db, "guard_victim_acct");
    long senderId = createChar(db, senderAcct, 0, "GuardSender", 50000L, 500L);
    long victimId = createChar(db, victimAcct, 0, "GuardVictim", 10000L, 100L);

    new MailService(db).sendMail(senderId, "GuardVictim", "资产邮件", "阻断删角", 300L, 0L, 0L, List.of());

    var dao = new CharacterDao(db);
    require(!dao.markDeletedById(victimId), "存在未领资产邮件时 markDeletedById 应拒绝删角而非抛异常");
    require(!dao.markDeleted("guard_victim_acct", "GuardVictim"),
        "存在未领资产邮件时 markDeleted 应拒绝删角而非抛异常");

    var l055Result = L055_DeleteEscrowGuard.markDeletedAtomically(
        db, "guard_victim_acct", "GuardVictim", LocalDateTime.of(2026, 12, 31, 12, 0, 0));
    require(l055Result.blockedByEscrow() && l055Result.blockingSources().contains("track2_mail"),
        "L055_DeleteEscrowGuard 应因 track2_mail 阻断删角，实际: " + l055Result);

    try (Connection conn = db.open()) {
      boolean blocked = false;
      try {
        L067_EscrowDeleteAndRecoveryGuard.assertCanDeleteOrPurge(conn, victimId);
      } catch (IllegalStateException ex) {
        blocked = ex.getMessage() != null && ex.getMessage().contains("track2_mail");
      }
      require(blocked, "L067_EscrowDeleteAndRecoveryGuard 应抛出包含 track2_mail 的 IllegalStateException");
    }
  }

  private static void verifyNoUnclaimedMailRemainsCleanAndImmutable(Database db) throws Exception {
    long cleanAcct = ensureAccount(db, "clean_acct");
    long cleanId = createChar(db, cleanAcct, 0, "CleanHero", 10000L, 100L);

    try (Connection conn = db.open()) {
      List<String> allSources = EscrowGuard.listActiveEscrowSources(conn, cleanId);
      List<String> nonMailSources = EscrowGuard.listActiveNonMailEscrowSources(conn, cleanId);
      require(!EscrowGuard.hasActiveEscrow(conn, cleanId), "无托管角色 hasActiveEscrow 应为 false");
      require(!EscrowGuard.hasActiveNonMailEscrow(conn, cleanId), "无托管角色 hasActiveNonMailEscrow 应为 false");
      require(allSources.isEmpty() && nonMailSources.isEmpty(), "无托管角色来源列表应为空");
      assertUnmodifiable(allSources, "无托管场景 listActiveEscrowSources");
      assertUnmodifiable(nonMailSources, "无托管场景 listActiveNonMailEscrowSources");
    }
  }

  private static void assertUnmodifiable(List<String> list, String label) {
    boolean rejected = false;
    try {
      list.add("mutated");
    } catch (UnsupportedOperationException expected) {
      rejected = true;
    }
    require(rejected, label + " 必须返回不可变列表");
  }

  private static Database openIsolatedDb(Path dbPath) throws Exception {
    var db = new Database(dbPath.toString(), SoloBalance.VANILLA);
    db.applySchema();
    new TradeTransactionService(db, Clock.systemUTC(), 0L).getActiveTradeForCharacter(1L);
    new MailService(db).list(1L);
    return db;
  }

  private static long ensureAccount(Database db, String login) {
    return new AccountDao(db).findOrCreate(login, "pass123").id();
  }

  private static long createChar(
      Database db, long accountId, int slot, String name, long gold, long dia) throws Exception {
    var created = new CharacterDao(db).create(accountId, slot, name, 1);
    require(created != null, "创建角色失败: " + name);
    exec(db, "UPDATE game_character SET gold=" + gold + ", dia=" + dia + " WHERE id=" + created.id());
    return created.id();
  }

  private static void exec(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
    checks++;
  }
}
