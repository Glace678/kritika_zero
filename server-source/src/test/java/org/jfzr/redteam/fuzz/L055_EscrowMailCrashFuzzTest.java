// 【模块职责】复现 EscrowGuard 未领邮件不可变列表 add 崩溃，并验证 L055_MailEscrowSafeGuard 三组对照角色与边界契约。
// 【上游入口与下游输出】独立 main 入口运行，在临时隔离 SQLite 库中校验安全胶囊、基线崩溃与无托管软删，不触碰真实存档。
// 【线程模型与不变量】单线程隔离临时库顺序执行，finally 清理临时目录，断言零异常聚合与不可变列表返回契约。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 L055_MailEscrowSafeGuard 或完成 EscrowGuard 接线后，同步复跑本回归。

package org.jfzr.redteam.fuzz;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Comparator;
import java.util.List;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.dao.AccountDao;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.economy.EscrowGuard;
import org.jfzr.economy.MailService;
import org.jfzr.feature.Phase9Auction;
import org.jfzr.redteam.guards.L055_MailEscrowSafeGuard;

public final class L055_EscrowMailCrashFuzzTest {
  private static int checks;

  private L055_EscrowMailCrashFuzzTest() {}

  public static void main(String[] args) throws Exception {
    int passed = runAll();
    System.out.println("PASS L055_EscrowMailCrashFuzzTest checks=" + passed);
  }

  public static int runAll() throws Exception {
    checks = 0;
    Path dir = Files.createTempDirectory("jfzr-l055-mail-crash-");
    Path fullDbPath = dir.resolve("l055_mail_full.db");
    Path minimalDbPath = dir.resolve("l055_mail_minimal.db");
    try (Database db = new Database(fullDbPath.toString(), SoloBalance.VANILLA)) {
      initSchema(db);
      verifyMailOnlyGroupAndBaselineCrash(db);
      verifyAuctionAndMailGroup(db);
      verifyCleanCharacterSoftDeleteGroup(db);
      verifyMailEdgeStates(db);
    } finally {
      try (Database minimalDb = new Database(minimalDbPath.toString(), SoloBalance.VANILLA)) {
        verifyBoundaryInputsAndMissingTable(minimalDb);
      } finally {
        deleteTreeQuietly(dir);
      }
    }
    return checks;
  }

  private static void verifyMailOnlyGroupAndBaselineCrash(Database db) throws Exception {
    long senderAcct = ensureAccount(db, "mail_sender_login");
    long victimAcct = ensureAccount(db, "mail_only_login");
    long senderId = createChar(db, senderAcct, 0, "MailSender", 50_000L, 500L);
    long mailOnlyId = createChar(db, victimAcct, 0, "MailOnlyHero", 10_000L, 100L);
    insertInventoryItem(db, senderId, 2001, 0, 200001L);

    var mailSvc = new MailService(db);
    var attachMail = mailSvc.sendMail(
        senderId,
        "MailOnlyHero",
        "AttachMail",
        "held attachment",
        0L,
        0L,
        0L,
        List.of(new MailService.AttachmentSpec(0, 0, 1)));

    try (Connection conn = db.open()) {
      expectException(
          UnsupportedOperationException.class,
          () -> EscrowGuard.listActiveEscrowSources(conn, mailOnlyId),
          "baseline EscrowGuard throws UnsupportedOperationException on track2_mail");

      List<String> safeSources =
          L055_MailEscrowSafeGuard.listActiveEscrowSourcesSafe(conn, mailOnlyId);
      check(safeSources.size() == 1 && safeSources.contains("track2_mail"),
          "safe guard returns [track2_mail] for attachment-only mail: " + safeSources);
      check(L055_MailEscrowSafeGuard.hasActiveEscrowSafe(conn, mailOnlyId),
          "hasActiveEscrowSafe returns true for attachment-only mail");
      expectException(
          UnsupportedOperationException.class,
          () -> safeSources.add("tamper"),
          "safe guard returned list is immutable");
    }

    var dao = new CharacterDao(db);
    expectException(
        IllegalStateException.class,
        () -> dao.markDeleted("mail_only_login", "MailOnlyHero"),
        "baseline CharacterDao.markDeleted crashes on unclaimed mail via EscrowGuard");
    check(readDeleteAt(db, mailOnlyId) == null,
        "mail-only character delete_at stays NULL after baseline crash rollback");

    mailSvc.claimDetailed(mailOnlyId, attachMail.mailId());
    try (Connection conn = db.open()) {
      List<String> afterClaim =
          L055_MailEscrowSafeGuard.listActiveEscrowSourcesSafe(conn, mailOnlyId);
      check(afterClaim.isEmpty(),
          "safe guard clears after attachment mail claimed: " + afterClaim);
    }
    verifyGoldAndDiaMailDetection(db, mailSvc, senderId, mailOnlyId);
  }

  private static void verifyGoldAndDiaMailDetection(
      Database db, MailService mailSvc, long senderId, long mailOnlyId) throws Exception {
    var goldMail =
        mailSvc.sendMail(senderId, "MailOnlyHero", "GoldMail", "gold", 250L, 0L, 0L, List.of());
    var diaMail =
        mailSvc.sendMail(senderId, "MailOnlyHero", "DiaMail", "dia", 0L, 30L, 0L, List.of());
    try (Connection conn = db.open()) {
      List<String> goldSources =
          L055_MailEscrowSafeGuard.listActiveEscrowSourcesSafe(conn, mailOnlyId);
      check(goldSources.contains("track2_mail"),
          "safe guard detects gold+dia mail: " + goldSources);
    }
    mailSvc.claimDetailed(mailOnlyId, goldMail.mailId());
    try (Connection conn = db.open()) {
      List<String> diaOnlySources =
          L055_MailEscrowSafeGuard.listActiveEscrowSourcesSafe(conn, mailOnlyId);
      check(diaOnlySources.contains("track2_mail"),
          "safe guard detects mail_currency_meta dia mail: " + diaOnlySources);
    }
    mailSvc.claimDetailed(mailOnlyId, diaMail.mailId());
  }

  private static void verifyAuctionAndMailGroup(Database db) throws Exception {
    long senderAcct = ensureAccount(db, "combo_sender_login");
    long comboAcct = ensureAccount(db, "combo_escrow_login");
    long senderId = createChar(db, senderAcct, 0, "ComboSender", 50_000L, 500L);
    long comboId = createChar(db, comboAcct, 0, "ComboHero", 20_000L, 200L);
    insertInventoryItem(db, comboId, 3001, 0, 300001L);

    Phase9Auction.listItem(db, comboId, 0, 0, 1, 5000L, 100L, 1, 10_000L);
    new MailService(db).sendMail(senderId, "ComboHero", "ComboMail", "gold", 500L, 0L, 0L, List.of());

    try (Connection conn = db.open()) {
      expectException(
          UnsupportedOperationException.class,
          () -> EscrowGuard.listActiveEscrowSources(conn, comboId),
          "baseline EscrowGuard throws UnsupportedOperationException on auction + mail");

      List<String> sources = L055_MailEscrowSafeGuard.listActiveEscrowSourcesSafe(conn, comboId);
      check(!sources.isEmpty()
          && sources.contains("auction_listings")
          && sources.contains("track2_mail"),
          "safe guard aggregates auction_listings + track2_mail cleanly: " + sources);
      check(L055_MailEscrowSafeGuard.hasActiveEscrowSafe(conn, comboId),
          "hasActiveEscrowSafe returns true for auction + mail character");
      expectException(
          UnsupportedOperationException.class,
          () -> sources.add("tamper"),
          "safe guard returned combined list is immutable");
    }
  }

  private static void verifyCleanCharacterSoftDeleteGroup(Database db) throws Exception {
    long cleanAcct = ensureAccount(db, "clean_delete_login");
    long cleanByNameId = createChar(db, cleanAcct, 0, "CleanHeroA", 5_000L, 0L);
    long cleanByIdId = createChar(db, cleanAcct, 1, "CleanHeroB", 5_000L, 0L);

    try (Connection conn = db.open()) {
      check(L055_MailEscrowSafeGuard.listActiveEscrowSourcesSafe(conn, cleanByNameId).isEmpty(),
          "clean character A has no active escrow sources");
      check(!L055_MailEscrowSafeGuard.hasActiveEscrowSafe(conn, cleanByNameId),
          "clean character A hasActiveEscrowSafe is false");
      check(L055_MailEscrowSafeGuard.listActiveEscrowSourcesSafe(conn, cleanByIdId).isEmpty(),
          "clean character B has no active escrow sources");
    }

    var dao = new CharacterDao(db);
    check(dao.markDeleted("clean_delete_login", "CleanHeroA"),
        "clean character A allowed to soft-delete via markDeleted");
    check(readDeleteAt(db, cleanByNameId) != null,
        "clean character A delete_at persisted");

    check(dao.markDeletedById(cleanByIdId),
        "clean character B allowed to soft-delete via markDeletedById");
    check(readDeleteAt(db, cleanByIdId) != null,
        "clean character B delete_at persisted");
  }

  private static void verifyMailEdgeStates(Database db) throws Exception {
    long edgeAcct = ensureAccount(db, "mail_edge_login");
    long edgeId = createChar(db, edgeAcct, 0, "MailEdgeHero", 5_000L, 0L);

    exec(db, "INSERT INTO track2_mail(owner,milestone,title,message,sent_at,gold,item,quantity,claimed,deleted) "
        + "VALUES(" + edgeId + ",1,'PlainText','no assets',1700000000,0,'',0,0,0)");
    exec(db, "INSERT INTO track2_mail(owner,milestone,title,message,sent_at,gold,item,quantity,claimed,deleted) "
        + "VALUES(" + edgeId + ",2,'ClaimedGold','claimed',1700000001,500,'',0,1,0)");
    exec(db, "INSERT INTO track2_mail(owner,milestone,title,message,sent_at,gold,item,quantity,claimed,deleted) "
        + "VALUES(" + edgeId + ",3,'DeletedGold','deleted',1700000002,500,'',0,0,1)");

    try (Connection conn = db.open()) {
      List<String> sources = L055_MailEscrowSafeGuard.listActiveEscrowSourcesSafe(conn, edgeId);
      check(sources.isEmpty(),
          "plain/claimed/deleted mail does not trigger false positive: " + sources);
    }

    exec(db, "INSERT INTO track2_mail(owner,milestone,title,message,sent_at,gold,item,quantity,claimed,deleted) "
        + "VALUES(" + edgeId + ",4,'QuartzMail','quartz',1700000003,0,'',0,0,0)");
    long quartzMailId = queryLastMailId(db, edgeId, 4);
    exec(db, "INSERT INTO mail_currency_meta(mail_id,dia,quartz) VALUES(" + quartzMailId + ",0,15)");

    try (Connection conn = db.open()) {
      List<String> sources = L055_MailEscrowSafeGuard.listActiveEscrowSourcesSafe(conn, edgeId);
      check(sources.contains("track2_mail"),
          "safe guard detects mail_currency_meta quartz mail: " + sources);
    }
  }

  private static void verifyBoundaryInputsAndMissingTable(Database minimalDb) throws Exception {
    expectException(
        NullPointerException.class,
        () -> L055_MailEscrowSafeGuard.listActiveEscrowSourcesSafe(null, 1L),
        "null connection throws NullPointerException");
    expectException(
        NullPointerException.class,
        () -> L055_MailEscrowSafeGuard.hasActiveEscrowSafe(null, 1L),
        "hasActiveEscrowSafe null connection throws NullPointerException");
    expectException(
        NullPointerException.class,
        () -> L055_MailEscrowSafeGuard.hasUnclaimedAssetMail(null, 1L),
        "hasUnclaimedAssetMail null connection throws NullPointerException");

    try (Connection conn = minimalDb.open()) {
      expectException(
          IllegalArgumentException.class,
          () -> L055_MailEscrowSafeGuard.listActiveEscrowSourcesSafe(conn, 0L),
          "characterId=0 throws IllegalArgumentException");
      expectException(
          IllegalArgumentException.class,
          () -> L055_MailEscrowSafeGuard.listActiveEscrowSourcesSafe(conn, -7L),
          "characterId<0 throws IllegalArgumentException");
      expectException(
          IllegalArgumentException.class,
          () -> L055_MailEscrowSafeGuard.hasUnclaimedAssetMail(conn, 0L),
          "hasUnclaimedAssetMail characterId=0 throws IllegalArgumentException");

      List<String> missingTableResult =
          L055_MailEscrowSafeGuard.listActiveEscrowSourcesSafe(conn, 1L);
      check(missingTableResult.isEmpty(),
          "missing track2_mail table returns empty list safely: " + missingTableResult);
      check(!L055_MailEscrowSafeGuard.hasUnclaimedAssetMail(conn, 1L),
          "missing track2_mail table hasUnclaimedAssetMail returns false");
    }
  }

  private static void initSchema(Database db) throws Exception {
    db.applySchema();
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE IF NOT EXISTS inventory_tab_map (tab_value INTEGER PRIMARY KEY, code TEXT)");
      st.execute("INSERT OR IGNORE INTO inventory_tab_map VALUES "
          + "(0,'EQUIPMENT_TAB'),(1,'CONSUME_TAB'),(2,'QUEST_TAB'),(3,'MATERIAL_TAB'),(4,'AVATAR_TAB')");
      st.execute("CREATE TABLE IF NOT EXISTS character_inventory ("
          + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER, slot_key INTEGER, slot_index INTEGER, "
          + "item_serial INTEGER, item_serial_hi INTEGER DEFAULT 0, item_id TEXT, item_row_id INTEGER, "
          + "grade TEXT, durability REAL, stack_count INTEGER, equipped INTEGER DEFAULT 0, tab INTEGER, "
          + "enhance_level INTEGER DEFAULT 0, option_choice TEXT, expire_time TEXT)");
      st.execute("CREATE TABLE IF NOT EXISTS ItemInfo ("
          + "row_id INTEGER PRIMARY KEY, Id TEXT, BindType TEXT, InventoryTab TEXT, MarketCategory TEXT, "
          + "ItemLevel INTEGER DEFAULT 10, Grade TEXT DEFAULT 'RARE', MaxStackCount INTEGER DEFAULT 1, "
          + "MaxPossessionLimit INTEGER DEFAULT 0, EquipInfo_MaxDurability REAL DEFAULT 100)");
      st.execute("INSERT OR IGNORE INTO ItemInfo(row_id,Id,BindType,InventoryTab,MarketCategory,ItemLevel,Grade,MaxStackCount) "
          + "VALUES (10,'Equip_Blade_01','NONE','EQUIPMENT_TAB','010101',60,'RARE',1)");
      st.execute("CREATE TABLE IF NOT EXISTS p4_mail_delivery ("
          + "owner INTEGER NOT NULL, source_key TEXT NOT NULL, mail_id INTEGER NOT NULL UNIQUE, "
          + "PRIMARY KEY(owner,source_key))");
    }
    new MailService(db).list(1L);
  }

  private static long ensureAccount(Database db, String login) {
    return new AccountDao(db).findOrCreate(login, "pass123").id();
  }

  private static long createChar(
      Database db, long accountId, int slot, String name, long gold, long dia) throws Exception {
    var created = new CharacterDao(db).create(accountId, slot, name, 1);
    check(created != null, "created character " + name);
    exec(db, "UPDATE game_character SET gold=" + gold + ", dia=" + dia + " WHERE id=" + created.id());
    return created.id();
  }

  private static void insertInventoryItem(
      Database db, long charId, int slotKey, int slotIndex, long serial) throws Exception {
    exec(db, "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,item_serial_hi,"
        + "item_id,item_row_id,grade,durability,stack_count,equipped,tab,enhance_level) "
        + "VALUES(" + charId + "," + slotKey + "," + slotIndex + "," + serial
        + ",0,'Equip_Blade_01',10,'RARE',95.0,1,0,0,5)");
  }

  private static long queryLastMailId(Database db, long ownerId, int milestone) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement stmt = conn.prepareStatement(
            "SELECT id FROM track2_mail WHERE owner=? AND milestone=? ORDER BY id DESC LIMIT 1")) {
      stmt.setLong(1, ownerId);
      stmt.setInt(2, milestone);
      try (ResultSet rs = stmt.executeQuery()) {
        check(rs.next(), "found inserted mail for milestone=" + milestone);
        return rs.getLong(1);
      }
    }
  }

  private static String readDeleteAt(Database db, long charId) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement stmt = conn.prepareStatement("SELECT delete_at FROM game_character WHERE id=?")) {
      stmt.setLong(1, charId);
      try (ResultSet rs = stmt.executeQuery()) {
        return rs.next() ? rs.getString(1) : null;
      }
    }
  }

  private static void exec(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static void check(boolean ok, String label) {
    if (!ok) {
      throw new AssertionError("FAIL: " + label);
    }
    checks++;
  }

  private static void expectException(
      Class<? extends Throwable> expectedType, ThrowingRunnable action, String label) {
    try {
      action.run();
    } catch (Throwable caught) {
      if (expectedType.isInstance(caught)) {
        checks++;
        return;
      }
      throw new AssertionError(
          "WRONG EXCEPTION for " + label + ": expected " + expectedType.getName() + " got " + caught,
          caught);
    }
    throw new AssertionError("EXPECTED EXCEPTION " + expectedType.getName() + ": " + label);
  }

  private static void deleteTreeQuietly(Path root) {
    try (var walk = Files.walk(root)) {
      walk.sorted(Comparator.reverseOrder()).forEach(path -> {
        try {
          Files.deleteIfExists(path);
        } catch (Exception ignored) {
          // temp directory best-effort cleanup
        }
      });
    } catch (Exception ignored) {
      // temp directory best-effort cleanup
    }
  }

  @FunctionalInterface
  private interface ThrowingRunnable {
    void run() throws Exception;
  }
}
