// 【模块职责】验证 EscrowGuard 在未领资产邮件、个人银行组合托管与无托管场景下的返回契约与不可变性。
// 【上游入口与下游输出】直接驱动 EscrowGuard 与 BankService，在独立 SQLite 库中校验在途来源列表与布尔判定。
// 【线程模型与不变量】每次运行使用临时独立数据库并在结束时清理；公开列表返回值必须保持不可变。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 EscrowGuard 邮件或非邮件收集逻辑后运行本回归测试。

package org.jfzr.hardening;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.util.List;
import java.util.Properties;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.economy.BankService;
import org.jfzr.economy.EscrowGuard;

public final class L133EscrowGuardMailRegressionTest {
  private static final long ACCOUNT_ID = 10L;
  private static final long GOLD_MAIL_CHAR_ID = 101L;
  private static final long ITEM_MAIL_CHAR_ID = 102L;
  private static final long BANK_AND_MAIL_CHAR_ID = 103L;
  private static final long CLEAN_CHAR_ID = 104L;
  private static final int PERSONAL_CAT = 0;

  private L133EscrowGuardMailRegressionTest() {}

  public static void main(String[] args) throws Exception {
    Path work = Files.createTempDirectory("l133-escrow-guard-mail-");
    Path dbPath = work.resolve("l133-escrow-mail.db");
    try (Database db = openIsolatedDb(dbPath)) {
      verifyUnclaimedGoldMailOnly(db);
      verifyUnclaimedItemMailOnly(db);
      verifyPersonalBankAndUnclaimedMail(db);
      verifyNoActiveEscrow(db);
      System.out.println("PASS: L133EscrowGuardMailRegressionTest");
    } finally {
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(work);
    }
  }

  private static void verifyUnclaimedGoldMailOnly(Database db) throws Exception {
    insertMail(db, GOLD_MAIL_CHAR_ID, 1, 5000L, "", 0, 0, 0);
    assertEscrowState(
        db,
        GOLD_MAIL_CHAR_ID,
        List.of("track2_mail"),
        List.of(),
        "仅含未领金币邮件");
  }

  private static void verifyUnclaimedItemMailOnly(Database db) throws Exception {
    insertMail(db, ITEM_MAIL_CHAR_ID, 1, 0L, "Event_Bind_EnhanceStone", 3, 0, 0);
    assertEscrowState(
        db,
        ITEM_MAIL_CHAR_ID,
        List.of("track2_mail"),
        List.of(),
        "仅含未领道具邮件");
  }

  private static void verifyPersonalBankAndUnclaimedMail(Database db) throws Exception {
    var bank = new BankService(db);
    bank.initialize(BANK_AND_MAIL_CHAR_ID, PERSONAL_CAT);
    bank.putGold(BANK_AND_MAIL_CHAR_ID, PERSONAL_CAT, 1000L);
    insertPersonalBankItem(db, BANK_AND_MAIL_CHAR_ID, 99, "Event_Bind_EnhanceStone", 2);
    insertMail(db, BANK_AND_MAIL_CHAR_ID, 1, 2500L, "", 0, 0, 0);

    assertEscrowState(
        db,
        BANK_AND_MAIL_CHAR_ID,
        List.of("p8_bank_account", "p8_bank_item", "track2_mail"),
        List.of("p8_bank_account", "p8_bank_item"),
        "同时含个人银行余额道具与未领资产邮件");
  }

  private static void verifyNoActiveEscrow(Database db) throws Exception {
    assertEscrowState(db, CLEAN_CHAR_ID, List.of(), List.of(), "无邮件无银行托管");

    // 已领取、已删除或无资产附件的邮件不得触发在途托管。
    insertMail(db, CLEAN_CHAR_ID, 1, 1000L, "", 0, 1, 0);
    insertMail(db, CLEAN_CHAR_ID, 2, 0L, "Event_Bind_EnhanceStone", 2, 0, 1);
    insertMail(db, CLEAN_CHAR_ID, 3, 0L, "", 0, 0, 0);
    assertEscrowState(db, CLEAN_CHAR_ID, List.of(), List.of(), "仅含已领已删或空邮件");
  }

  private static void assertEscrowState(
      Database db,
      long characterId,
      List<String> expectedAll,
      List<String> expectedNonMail,
      String label)
      throws Exception {
    try (Connection conn = db.open()) {
      List<String> allSources = EscrowGuard.listActiveEscrowSources(conn, characterId);
      List<String> nonMailSources = EscrowGuard.listActiveNonMailEscrowSources(conn, characterId);
      boolean hasAny = EscrowGuard.hasActiveEscrow(conn, characterId);
      boolean hasNonMail = EscrowGuard.hasActiveNonMailEscrow(conn, characterId);

      require(allSources.equals(expectedAll),
          label + ": allSources expected=" + expectedAll + " actual=" + allSources);
      require(nonMailSources.equals(expectedNonMail),
          label + ": nonMailSources expected=" + expectedNonMail + " actual=" + nonMailSources);
      require(!nonMailSources.contains("track2_mail"),
          label + ": listActiveNonMailEscrowSources 不得包含 track2_mail");
      require(hasAny == !expectedAll.isEmpty(),
          label + ": hasActiveEscrow=" + hasAny);
      require(hasNonMail == !expectedNonMail.isEmpty(),
          label + ": hasActiveNonMailEscrow=" + hasNonMail);
      assertImmutable(allSources, label + " listActiveEscrowSources");
      assertImmutable(nonMailSources, label + " listActiveNonMailEscrowSources");
    }
  }

  private static void assertImmutable(List<String> list, String label) {
    try {
      list.add("tamper_source");
    } catch (UnsupportedOperationException expected) {
      return;
    }
    throw new AssertionError(label + " 必须返回不可变列表");
  }

  private static Database openIsolatedDb(Path dbPath) throws Exception {
    var props = new Properties();
    props.setProperty("singleplayer.rebalance.enabled", "true");
    var db = new Database(dbPath.toString(), SoloBalance.from(props));
    db.applySchema();
    seedFixtures(db);
    return db;
  }

  private static void seedFixtures(Database db) throws Exception {
    exec(db, "INSERT INTO account(id,login,password_hash) VALUES(" + ACCOUNT_ID + ",'l133_mail','')");
    insertCharacter(db, GOLD_MAIL_CHAR_ID, 0, "GoldMailHero");
    insertCharacter(db, ITEM_MAIL_CHAR_ID, 1, "ItemMailHero");
    insertCharacter(db, BANK_AND_MAIL_CHAR_ID, 2, "BankMailHero");
    insertCharacter(db, CLEAN_CHAR_ID, 3, "CleanHero");
  }

  private static void insertCharacter(Database db, long charId, int slot, String name)
      throws Exception {
    exec(db, "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold,delete_at) "
        + "VALUES(" + charId + "," + ACCOUNT_ID + "," + slot + ",'" + name + "',1,60,50000,NULL)");
  }

  private static void insertPersonalBankItem(
      Database db, long ownerId, int itemRowId, String itemId, int stackCount) throws Exception {
    exec(db,
        "INSERT INTO p8_bank_item(owner_id,category,page,slot,item_row_id,item_id,stack_count,"
            + "enhance_level,grade,durability,option_choice) VALUES("
            + ownerId + "," + PERSONAL_CAT + ",0,0," + itemRowId + ",'" + itemId + "',"
            + stackCount + ",0,'RARE',100,'')");
  }

  private static void insertMail(
      Database db,
      long ownerId,
      int milestone,
      long gold,
      String item,
      int quantity,
      int claimed,
      int deleted)
      throws Exception {
    exec(db,
        "INSERT INTO track2_mail(owner,milestone,title,message,sent_at,gold,item,quantity,"
            + "is_read,claimed,deleted) VALUES("
            + ownerId + "," + milestone + ",'escrow','regression',1700000000,"
            + gold + ",'" + item + "'," + quantity + ",0," + claimed + "," + deleted + ")");
  }

  private static void exec(Database db, String sql) throws Exception {
    try (var conn = db.open(); var st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static void require(boolean ok, String message) {
    if (!ok) {
      throw new AssertionError(message);
    }
  }
}
