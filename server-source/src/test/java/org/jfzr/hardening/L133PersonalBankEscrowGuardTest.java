// 【模块职责】验证个人银行角色存活校验统一与 EscrowGuard 个人银行资产托管检出逻辑。
// 【上游入口与下游输出】直接驱动 BankService 与 EscrowGuard，在独立 SQLite 库中校验异常拦截与托管来源。
// 【线程模型与不变量】每次运行使用临时独立数据库并在结束时清理；软删除与不存在角色严禁写入银行账本。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 BankLedgerRows.ownerKey 或 EscrowGuard 个人银行查询后运行本测试。

package org.jfzr.hardening;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Properties;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.EquipmentDao;
import org.jfzr.economy.BankService;
import org.jfzr.economy.EscrowGuard;
import org.jfzr.economy.MailService;
import org.jfzr.protocol.InventoryItemBusiness;
import org.jfzr.util.SlotKey;

public final class L133PersonalBankEscrowGuardTest {
  private static final long LIVE_CHAR_ID = 101L;
  private static final long SAME_ID_ACCOUNT_CHAR_ID = 202L;
  private static final long DELETED_CHAR_ID = 303L;
  private static final long EXTENDED_LIVE_CHAR_ID = 404L;
  private static final long EXTENDED_EXPIRED_CHAR_ID = 505L;
  private static final long MISSING_CHAR_ID = 9999L;
  private static final long ACCOUNT_ID = 10L;
  private static final long EXTENDED_LIVE_ACCOUNT_ID = 40L;
  private static final long EXTENDED_EXPIRED_ACCOUNT_ID = 50L;
  private static final int PERSONAL_CAT = 0;
  private static final int SHARED_CAT = 1;
  private static final int MATERIAL_TAB = 3;
  private static final List<String> ALL_EXTENDED_SOURCES = List.of(
      "p12_betting_ticket",
      "character_cash_storage",
      "l008_raid_pending_loot",
      "l007_minigame_tile_escrow");

  @FunctionalInterface
  private interface ThrowingAction {
    void run() throws Exception;
  }

  private L133PersonalBankEscrowGuardTest() {}

  public static void main(String[] args) throws Exception {
    Path work = Files.createTempDirectory("l133-personal-bank-escrow-");
    Path dbPath = work.resolve("l133-bank.db");
    try (Database db = openIsolatedDb(dbPath)) {
      verifyLegacyDbWithoutBankTables(db);
      verifyEscrowGuardPersonalBankLifecycle(db);
      verifyDeadAndMissingCharactersRejected(db);
      verifySharedBankDoesNotFalsePositive(db);
      verifyExtendedEscrowTablesLifecycle(db);
      System.out.println("PASS: L133PersonalBankEscrowGuardTest");
    } finally {
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(work);
    }
  }

  private static void verifyLegacyDbWithoutBankTables(Database db) throws Exception {
    try (Connection conn = db.open()) {
      require(!EscrowGuard.hasActiveEscrow(conn, LIVE_CHAR_ID),
          "未建银行及扩展托管表时 EscrowGuard 不应误报");
      require(EscrowGuard.listActiveEscrowSources(conn, LIVE_CHAR_ID).isEmpty(),
          "未建银行及扩展托管表时托管来源列表应为空");
      require(!EscrowGuard.hasActiveNonMailEscrow(conn, LIVE_CHAR_ID),
          "未建银行及扩展托管表时非邮件托管不应误报");
      require(EscrowGuard.listActiveNonMailEscrowSources(conn, LIVE_CHAR_ID).isEmpty(),
          "未建银行及扩展托管表时非邮件托管来源列表应为空");
    }
  }

  private static void verifyDeadAndMissingCharactersRejected(Database db) throws Exception {
    var bank = new BankService(db);
    assertAllPersonalOpsRejected(bank, DELETED_CHAR_ID, "软删除角色");
    assertAllPersonalOpsRejected(bank, MISSING_CHAR_ID, "不存在角色");
    require(countRows(db, "p8_bank_account", DELETED_CHAR_ID, PERSONAL_CAT) == 0L,
        "软删除角色不得写入 p8_bank_account");
    require(countRows(db, "p8_bank_item", DELETED_CHAR_ID, PERSONAL_CAT) == 0L,
        "软删除角色不得写入 p8_bank_item");
    require(countRows(db, "p8_bank_account", MISSING_CHAR_ID, PERSONAL_CAT) == 0L,
        "不存在角色不得写入 p8_bank_account");
    require(countRows(db, "p8_bank_item", MISSING_CHAR_ID, PERSONAL_CAT) == 0L,
        "不存在角色不得写入 p8_bank_item");
  }

  private static void assertAllPersonalOpsRejected(
      BankService bank, long characterId, String label) {
    assertUnknownCharacter(() -> bank.initialize(characterId, PERSONAL_CAT), label + " initialize");
    assertUnknownCharacter(() -> bank.putGold(characterId, PERSONAL_CAT, 1000L), label + " putGold");
    assertUnknownCharacter(() -> bank.takeGold(characterId, PERSONAL_CAT, 500L), label + " takeGold");
    assertUnknownCharacter(
        () -> bank.putItem(characterId, MATERIAL_TAB, 1, 2, PERSONAL_CAT, 0, 0),
        label + " putItem");
    assertUnknownCharacter(() -> bank.expand(characterId, PERSONAL_CAT), label + " expand");
  }

  private static void verifyEscrowGuardPersonalBankLifecycle(Database db) throws Exception {
    var bank = new BankService(db);
    bank.initialize(LIVE_CHAR_ID, PERSONAL_CAT);
    assertEscrowSources(db, LIVE_CHAR_ID, List.of(), "仅存在 gold=0 空个人银行账户行不应误报");

    bank.putGold(LIVE_CHAR_ID, PERSONAL_CAT, 1000L);
    assertEscrowSources(db, LIVE_CHAR_ID, List.of("p8_bank_account"), "存入个人银行金币后应检出 p8_bank_account");

    bank.putItem(LIVE_CHAR_ID, MATERIAL_TAB, 1, 3, PERSONAL_CAT, 0, 0);
    assertEscrowSources(
        db, LIVE_CHAR_ID, List.of("p8_bank_account", "p8_bank_item"), "同时存有金币与物品应检出两项来源");

    bank.takeGold(LIVE_CHAR_ID, PERSONAL_CAT, 1000L);
    assertEscrowSources(db, LIVE_CHAR_ID, List.of("p8_bank_item"), "取空金币仅剩物品时应仅检出 p8_bank_item");

    bank.takeItem(LIVE_CHAR_ID, PERSONAL_CAT, 0, 0, 3, MATERIAL_TAB, 2);
    assertEscrowSources(db, LIVE_CHAR_ID, List.of(), "个人银行金币与物品清空后应恢复空列表");
  }

  private static void verifySharedBankDoesNotFalsePositive(Database db) throws Exception {
    var bank = new BankService(db);
    bank.initialize(LIVE_CHAR_ID, SHARED_CAT);
    bank.putGold(LIVE_CHAR_ID, SHARED_CAT, 2000L);
    bank.putItem(LIVE_CHAR_ID, MATERIAL_TAB, 1, 2, SHARED_CAT, 0, 0);
    assertEscrowSources(db, LIVE_CHAR_ID, List.of(), "仅共享银行有资产时不应误报普通角色");

    // 即使 account_id 与 character_id 数值相同，共享银行 category=1 也不得被误判为个人银行托管。
    bank.initialize(SAME_ID_ACCOUNT_CHAR_ID, SHARED_CAT);
    bank.putGold(SAME_ID_ACCOUNT_CHAR_ID, SHARED_CAT, 1500L);
    bank.putItem(SAME_ID_ACCOUNT_CHAR_ID, MATERIAL_TAB, 1, 2, SHARED_CAT, 0, 0);
    assertEscrowSources(
        db, SAME_ID_ACCOUNT_CHAR_ID, List.of(), "account_id==character_id 时共享银行也不得误报");
  }

  private static void verifyExtendedEscrowTablesLifecycle(Database db) throws Exception {
    createExtendedEscrowTablesAndFixtures(db);
    var charDao = new CharacterDao(db);

    verifySingleExtendedSource(
        db,
        charDao,
        "p12_betting_ticket",
        "INSERT INTO p12_betting_ticket(character_id,round_id,option_id,stake,status,updated_at) "
            + "VALUES(" + EXTENDED_LIVE_CHAR_ID + ",1,1,500,'PLACED',1000)",
        "UPDATE p12_betting_ticket SET status='SETTLED' WHERE character_id=" + EXTENDED_LIVE_CHAR_ID);
    verifySingleExtendedSource(
        db,
        charDao,
        "character_cash_storage",
        "INSERT INTO character_cash_storage(character_id,item_row_id,item_id,product_id,status) "
            + "VALUES(" + EXTENDED_LIVE_CHAR_ID + ",99,'CashItem','PROD_1','STORED')",
        "UPDATE character_cash_storage SET status='CLAIMED' WHERE character_id=" + EXTENDED_LIVE_CHAR_ID);
    verifySingleExtendedSource(
        db,
        charDao,
        "l008_raid_pending_loot",
        "INSERT INTO l008_raid_pending_loot(raid_serial,region_id,week_key,character_id,gold_reward,"
            + "dia_reward,item_id,item_qty,status,created_at,expires_at) "
            + "VALUES(1,'R1','2026-W52'," + EXTENDED_LIVE_CHAR_ID + ",100,0,'LootItem',1,'PENDING',1000,999999)",
        "UPDATE l008_raid_pending_loot SET status='EXPIRED' WHERE character_id=" + EXTENDED_LIVE_CHAR_ID);
    verifySingleExtendedSource(
        db,
        charDao,
        "l007_minigame_tile_escrow",
        "INSERT INTO l007_minigame_tile_escrow(match_id,character_id,tile_pos,item_id,count,status,created_at) "
            + "VALUES(10," + EXTENDED_LIVE_CHAR_ID + ",6,'Event_Bind_EnhanceStone',1,'PENDING',1000)",
        "UPDATE l007_minigame_tile_escrow SET status='CLAIMED' WHERE character_id=" + EXTENDED_LIVE_CHAR_ID);

    verifyAllFourExtendedSourcesAndPurgeSkip(db, charDao);
  }

  private static void verifySingleExtendedSource(
      Database db, CharacterDao charDao, String table, String insertSql, String terminalSql)
      throws Exception {
    exec(db, insertSql);
    assertEscrowSources(db, EXTENDED_LIVE_CHAR_ID, List.of(table), "单表活跃托管应检出 " + table);
    assertNonMailEscrowSources(db, EXTENDED_LIVE_CHAR_ID, List.of(table), "单表非邮件托管应检出 " + table);
    require(!charDao.markDeleted("l133_ext_live", "ExtLiveHero"),
        "持有 " + table + " 时 markDeleted 应拒绝软删");
    require(!charDao.markDeletedById(EXTENDED_LIVE_CHAR_ID),
        "持有 " + table + " 时 markDeletedById 应拒绝软删");
    require(readDeleteAt(db, EXTENDED_LIVE_CHAR_ID) == null,
        "拒绝软删后 " + table + " 角色 delete_at 必须仍为 NULL");

    exec(db, terminalSql);
    assertEscrowSources(db, EXTENDED_LIVE_CHAR_ID, List.of(), table + " 进入终态后应清空检出");
    assertNonMailEscrowSources(db, EXTENDED_LIVE_CHAR_ID, List.of(), table + " 进入终态后非邮件列表应为空");
  }

  private static void verifyAllFourExtendedSourcesAndPurgeSkip(Database db, CharacterDao charDao)
      throws Exception {
    insertAllFourActiveRows(db, EXTENDED_LIVE_CHAR_ID, 2);
    assertEscrowSources(db, EXTENDED_LIVE_CHAR_ID, ALL_EXTENDED_SOURCES, "同时持有四表活跃记录应全部检出");
    assertNonMailEscrowSources(db, EXTENDED_LIVE_CHAR_ID, ALL_EXTENDED_SOURCES, "同时持有四表非邮件记录应全部检出");
    require(!charDao.markDeleted("l133_ext_live", "ExtLiveHero"),
        "同时持有四表活跃记录时 markDeleted 应拒绝软删");
    require(!charDao.markDeletedById(EXTENDED_LIVE_CHAR_ID),
        "同时持有四表活跃记录时 markDeletedById 应拒绝软删");
    require(readDeleteAt(db, EXTENDED_LIVE_CHAR_ID) == null,
        "同时持有四表活跃记录被拒后 delete_at 必须仍为 NULL");

    setAllFourTerminal(db, EXTENDED_LIVE_CHAR_ID);
    assertEscrowSources(db, EXTENDED_LIVE_CHAR_ID, List.of(), "四表全部终态后 listActiveEscrowSources 应为空");
    require(charDao.markDeleted("l133_ext_live", "ExtLiveHero"),
        "四表全部终态后 markDeleted 应放行");
    require(readDeleteAt(db, EXTENDED_LIVE_CHAR_ID) != null,
        "四表全部终态放行后应成功写入 delete_at");

    insertAllFourActiveRows(db, EXTENDED_EXPIRED_CHAR_ID, 3);
    exec(db, "INSERT INTO track2_mail(owner,milestone,title,message,sent_at,gold,item,quantity,claimed,deleted) "
        + "VALUES(" + EXTENDED_EXPIRED_CHAR_ID + ",7701,'PendingMail','keep me',1700000000,150,'',0,0,0)");
    assertNonMailEscrowSources(
        db, EXTENDED_EXPIRED_CHAR_ID, ALL_EXTENDED_SOURCES, "到期角色应检出全部四张非邮件托管表");
    List<String> expiredAllSources = List.of(
        "p12_betting_ticket",
        "character_cash_storage",
        "l008_raid_pending_loot",
        "l007_minigame_tile_escrow",
        "track2_mail");
    assertEscrowSources(
        db, EXTENDED_EXPIRED_CHAR_ID, expiredAllSources, "到期角色同时存在未领邮件时应检出四表及 track2_mail");
    require(charDao.purgeExpiredByLogin("l133_ext_exp") == 0,
        "存在四表活跃托管时 purgeExpiredByLogin 必须跳过并返回 0");
    require(countQuery(db, "SELECT COUNT(*) FROM game_character WHERE id=" + EXTENDED_EXPIRED_CHAR_ID) == 1L,
        "跳过硬删后到期角色行必须保留");
    require(
        countQuery(
            db,
            "SELECT COUNT(*) FROM track2_mail WHERE owner="
                + EXTENDED_EXPIRED_CHAR_ID
                + " AND milestone=7701 AND claimed=0 AND deleted=0") == 1L,
        "跳过硬删时不得清算该角色的未领邮件");

    setAllFourTerminal(db, EXTENDED_EXPIRED_CHAR_ID);
    assertNonMailEscrowSources(db, EXTENDED_EXPIRED_CHAR_ID, List.of(), "到期角色四表终态后非邮件列表应为空");
    charDao.purgeExpiredByLogin("l133_ext_exp");
    require(
        countQuery(
            db,
            "SELECT COUNT(*) FROM track2_mail WHERE owner="
                + EXTENDED_EXPIRED_CHAR_ID
                + " AND milestone=7701 AND claimed=0 AND deleted=0") == 0L,
        "四表全部终态后 purgeExpiredByLogin 不再跳过该角色并进入邮件清算阶段");
  }

  private static void createExtendedEscrowTablesAndFixtures(Database db) throws Exception {
    try (Connection conn = db.open()) {
      MailService.ensureSchema(conn);
    }
    exec(db, """
        CREATE TABLE IF NOT EXISTS p12_betting_ticket (
            ticket_id INTEGER PRIMARY KEY AUTOINCREMENT,
            character_id INTEGER NOT NULL,
            round_id INTEGER NOT NULL,
            option_id INTEGER NOT NULL,
            stake INTEGER NOT NULL CHECK(stake > 0),
            status TEXT NOT NULL,
            updated_at INTEGER NOT NULL)
        """);
    exec(db, """
        CREATE TABLE IF NOT EXISTS character_cash_storage (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            character_id INTEGER NOT NULL,
            item_row_id INTEGER NOT NULL,
            item_id TEXT,
            product_id TEXT,
            status TEXT NOT NULL DEFAULT 'STORED',
            purchased_at TEXT DEFAULT CURRENT_TIMESTAMP,
            claimed_at TEXT,
            tab TEXT NOT NULL DEFAULT 'PURCHASE',
            slot_index INTEGER NOT NULL DEFAULT -1,
            stack_count INTEGER NOT NULL DEFAULT 1)
        """);
    exec(db, """
        CREATE TABLE IF NOT EXISTS l008_raid_pending_loot (
            pending_id INTEGER PRIMARY KEY AUTOINCREMENT,
            raid_serial INTEGER NOT NULL,
            region_id TEXT NOT NULL,
            week_key TEXT NOT NULL,
            character_id INTEGER NOT NULL,
            gold_reward INTEGER NOT NULL,
            dia_reward INTEGER NOT NULL,
            item_id TEXT NOT NULL,
            item_qty INTEGER NOT NULL,
            status TEXT NOT NULL DEFAULT 'PENDING',
            created_at INTEGER NOT NULL,
            claimed_at INTEGER NOT NULL DEFAULT 0,
            expires_at INTEGER NOT NULL,
            UNIQUE(raid_serial, character_id))
        """);
    exec(db, """
        CREATE TABLE IF NOT EXISTS l007_minigame_tile_escrow (
            escrow_id INTEGER PRIMARY KEY AUTOINCREMENT,
            match_id INTEGER NOT NULL,
            character_id INTEGER NOT NULL,
            tile_pos INTEGER NOT NULL,
            item_id TEXT NOT NULL,
            count INTEGER NOT NULL CHECK (count > 0),
            status TEXT NOT NULL DEFAULT 'PENDING',
            created_at INTEGER NOT NULL,
            resolved_at INTEGER NOT NULL DEFAULT 0)
        """);
    String past = LocalDateTime.now().minusHours(2).toString();
    exec(db, "INSERT INTO account(id,login,password_hash) VALUES(" + EXTENDED_LIVE_ACCOUNT_ID + ",'l133_ext_live','')");
    exec(db, "INSERT INTO account(id,login,password_hash) VALUES(" + EXTENDED_EXPIRED_ACCOUNT_ID + ",'l133_ext_exp','')");
    exec(db, "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold,delete_at) "
        + "VALUES(" + EXTENDED_LIVE_CHAR_ID + "," + EXTENDED_LIVE_ACCOUNT_ID + ",0,'ExtLiveHero',1,60,50000,NULL)");
    exec(db, "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold,delete_at) "
        + "VALUES(" + EXTENDED_EXPIRED_CHAR_ID + "," + EXTENDED_EXPIRED_ACCOUNT_ID + ",0,'ExtExpiredHero',1,60,50000,'"
        + past + "')");
  }

  private static void insertAllFourActiveRows(Database db, long characterId, int raidSerial)
      throws Exception {
    exec(db, "INSERT INTO p12_betting_ticket(character_id,round_id,option_id,stake,status,updated_at) "
        + "VALUES(" + characterId + ",2,1,800,'PLACED',1001)");
    exec(db, "INSERT INTO character_cash_storage(character_id,item_row_id,item_id,product_id,status) "
        + "VALUES(" + characterId + ",99,'CashItem','PROD_2','STORED')");
    exec(db, "INSERT INTO l008_raid_pending_loot(raid_serial,region_id,week_key,character_id,gold_reward,"
        + "dia_reward,item_id,item_qty,status,created_at,expires_at) "
        + "VALUES(" + raidSerial + ",'R2','2026-W52'," + characterId + ",200,0,'LootItem',1,'PENDING',1001,999999)");
    exec(db, "INSERT INTO l007_minigame_tile_escrow(match_id,character_id,tile_pos,item_id,count,status,created_at) "
        + "VALUES(20," + characterId + ",12,'Event_Bind_EnhanceStone',1,'PENDING',1001)");
  }

  private static void setAllFourTerminal(Database db, long characterId) throws Exception {
    exec(db, "UPDATE p12_betting_ticket SET status='SETTLED' WHERE character_id=" + characterId);
    exec(db, "UPDATE character_cash_storage SET status='CLAIMED' WHERE character_id=" + characterId);
    exec(db, "UPDATE l008_raid_pending_loot SET status='EXPIRED' WHERE character_id=" + characterId);
    exec(db, "UPDATE l007_minigame_tile_escrow SET status='CLAIMED' WHERE character_id=" + characterId);
  }

  private static void assertNonMailEscrowSources(
      Database db, long characterId, List<String> expected, String label) throws Exception {
    try (Connection conn = db.open()) {
      List<String> actual = EscrowGuard.listActiveNonMailEscrowSources(conn, characterId);
      boolean active = EscrowGuard.hasActiveNonMailEscrow(conn, characterId);
      require(active == !expected.isEmpty(), label + ": hasActiveNonMailEscrow=" + active);
      require(actual.equals(expected), label + ": expected=" + expected + " actual=" + actual);
    }
  }

  private static void assertEscrowSources(
      Database db, long characterId, List<String> expected, String label) throws Exception {
    try (Connection conn = db.open()) {
      List<String> actual = EscrowGuard.listActiveEscrowSources(conn, characterId);
      boolean active = EscrowGuard.hasActiveEscrow(conn, characterId);
      require(active == !expected.isEmpty(), label + ": hasActiveEscrow=" + active);
      require(actual.equals(expected), label + ": expected=" + expected + " actual=" + actual);
    }
  }

  private static void assertUnknownCharacter(ThrowingAction action, String label) {
    try {
      action.run();
    } catch (IllegalArgumentException ex) {
      require("Unknown character".equals(ex.getMessage()),
          label + " 异常信息不匹配: " + ex.getMessage());
      return;
    } catch (Exception ex) {
      throw new AssertionError(label + " 抛出了非预期异常: " + ex, ex);
    }
    throw new AssertionError(label + " 未抛出 IllegalArgumentException(\"Unknown character\")");
  }

  private static Database openIsolatedDb(Path dbPath) throws Exception {
    var props = new Properties();
    props.setProperty("singleplayer.rebalance.enabled", "true");
    var db = new Database(dbPath.toString(), SoloBalance.from(props));
    db.applySchema();
    seedTablesAndFixtures(db);
    InventoryItemBusiness.bind(db, new EquipmentDao(db));
    return db;
  }

  private static void seedTablesAndFixtures(Database db) throws Exception {
    exec(db, """
        CREATE TABLE IF NOT EXISTS character_inventory(
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            character_id INTEGER NOT NULL,
            slot_key INTEGER NOT NULL,
            slot_index INTEGER NOT NULL,
            item_serial INTEGER NOT NULL,
            item_serial_hi INTEGER DEFAULT 0,
            item_id TEXT NOT NULL,
            item_row_id INTEGER DEFAULT 0,
            grade TEXT DEFAULT 'LOW',
            durability REAL DEFAULT 100,
            stack_count INTEGER DEFAULT 1,
            equipped INTEGER DEFAULT 0,
            enhance_level INTEGER NOT NULL DEFAULT 0,
            created_at TEXT DEFAULT CURRENT_TIMESTAMP,
            option_choice TEXT,
            expire_time TEXT,
            tab INTEGER NOT NULL DEFAULT 0
        )
        """);
    exec(db, """
        CREATE TABLE IF NOT EXISTS ItemInfo(
            row_id INTEGER PRIMARY KEY,
            Id TEXT,
            Grade TEXT DEFAULT 'RARE',
            BindType TEXT DEFAULT 'NONE',
            InventoryTab TEXT DEFAULT 'MATERIAL_TAB',
            MaxStackCount INTEGER DEFAULT 999,
            ItemLevel INTEGER DEFAULT 1,
            EquipInfo_EquipPart TEXT DEFAULT 'NONE',
            src_file TEXT DEFAULT '',
            EquipInfo_Status_key TEXT DEFAULT '',
            EquipInfo_Status_value TEXT DEFAULT '',
            EquipInfo_MaxDurability TEXT DEFAULT '0'
        )
        """);
    exec(db, """
        CREATE TABLE IF NOT EXISTS item_detail(
            equip_id INTEGER PRIMARY KEY,
            item_def_id TEXT,
            item_level INTEGER,
            grade TEXT,
            equip_category TEXT,
            equip_part TEXT,
            base_status_id TEXT,
            attack_power REAL,
            src_file TEXT
        )
        """);
    exec(db, """
        CREATE TABLE IF NOT EXISTS equipment_instance_status(
            instance_id INTEGER NOT NULL,
            kind TEXT NOT NULL,
            status_key TEXT NOT NULL,
            value REAL NOT NULL,
            source TEXT NOT NULL DEFAULT '',
            PRIMARY KEY(instance_id, kind, status_key)
        )
        """);
    exec(db, "INSERT OR IGNORE INTO ItemInfo(row_id,Id,BindType,InventoryTab,MaxStackCount) "
        + "VALUES(99,'Event_Bind_EnhanceStone','NONE','MATERIAL_TAB',999)");
    exec(db, "INSERT INTO account(id,login,password_hash) VALUES(" + ACCOUNT_ID + ",'l133_acct','')");
    exec(db, "INSERT INTO account(id,login,password_hash) VALUES(" + SAME_ID_ACCOUNT_CHAR_ID + ",'l133_same','')");
    exec(db, "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold,delete_at) "
        + "VALUES(" + LIVE_CHAR_ID + "," + ACCOUNT_ID + ",0,'LiveHero',1,60,50000,NULL)");
    exec(db, "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold,delete_at) "
        + "VALUES(" + SAME_ID_ACCOUNT_CHAR_ID + "," + SAME_ID_ACCOUNT_CHAR_ID + ",0,'SameIdHero',1,60,50000,NULL)");
    exec(db, "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold,delete_at) "
        + "VALUES(" + DELETED_CHAR_ID + "," + ACCOUNT_ID + ",1,'DeletedHero',1,60,50000,'2026-12-30T00:00:00Z')");
    insertBagItem(db, LIVE_CHAR_ID, 100001L, 10);
    insertBagItem(db, SAME_ID_ACCOUNT_CHAR_ID, 200001L, 10);
    insertBagItem(db, DELETED_CHAR_ID, 300001L, 10);
  }

  private static void insertBagItem(Database db, long characterId, long serial, int count)
      throws Exception {
    exec(db,
        "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,"
            + "item_serial_hi,item_row_id,item_id,tab,stack_count,equipped,enhance_level,"
            + "grade,durability,option_choice) VALUES("
            + characterId + "," + SlotKey.of(1) + ",1," + serial
            + ",0,99,'Event_Bind_EnhanceStone'," + MATERIAL_TAB + "," + count + ",0,0,'RARE',100,'')");
  }

  private static long countRows(Database db, String table, long ownerId, int category)
      throws Exception {
    try (var conn = db.open();
        var ps = conn.prepareStatement(
            "SELECT COUNT(*) FROM " + table + " WHERE owner_id=? AND category=?")) {
      ps.setLong(1, ownerId);
      ps.setInt(2, category);
      try (var rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static String readDeleteAt(Database db, long characterId) throws Exception {
    try (var conn = db.open();
        PreparedStatement ps = conn.prepareStatement("SELECT delete_at FROM game_character WHERE id=?")) {
      ps.setLong(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getString(1) : null;
      }
    }
  }

  private static long countQuery(Database db, String sql) throws Exception {
    try (var conn = db.open(); var st = conn.createStatement(); var rs = st.executeQuery(sql)) {
      return rs.next() ? rs.getLong(1) : 0L;
    }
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
