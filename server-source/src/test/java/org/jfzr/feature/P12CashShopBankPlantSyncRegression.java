// 【模块职责】验证商城仓库扩展(0x7E88)与家园种植槽扩展(0xC6C4)同事务同步落盘业务表。
// 【上游入口与下游输出】通过 P12EconomyService.handleWave2 派发购买，联调 BankService 与 Phase9HomesteadActivities 实测生效。
// 【线程模型与不变量】所有用例使用独立临时 SQLite 库并在 finally 回收批写引擎与临时文件。
// 【安全修改指南】修改仓库/种植槽同步逻辑后执行本回归及 LoopG11/Phase8/Phase9 既有测试。
package org.jfzr.feature;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Properties;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.economy.BankService;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.jfzr.util.SlotKey;

public final class P12CashShopBankPlantSyncRegression {
  private static final int CHAR_ID = 201;
  private static final long ACCOUNT_ID = 1L;
  private static final String LOGIN = "CashSyncTester";
  private static final long BANK_EXPAND_PRICE = 200L;
  private static final long PLANT_SLOT_PRICE = 888L;

  public static void main(String[] args) throws Exception {
    Path tmpDir = Files.createTempDirectory("p12-bank-plant-sync-");
    try {
      verifyBankExpandEndToEnd(tmpDir);
      verifyGardenSlotExpandEndToEnd(tmpDir);
      verifyCapRollbackAndClamp(tmpDir);
      verifyLazyTableInitOnEmptyDb(tmpDir);
      System.out.println("ALL P12 CASHSHOP BANK & PLANT SYNC REGRESSION CHECKS PASSED (4/4)!");
    } finally {
      deleteRecursive(tmpDir);
    }
  }

  private static void verifyBankExpandEndToEnd(Path rootDir) throws Exception {
    Path dbPath = rootDir.resolve("bank_e2e.db");
    Database db = new Database(dbPath.toString());
    try {
      db.applySchema();
      seedEconomyAndBankFixtures(db, 10_000L);
      BankService bank = new BankService(db);
      BankService.BankState initial = bank.initialize(CHAR_ID, 0);
      check(initial.capacity() == 48, "初始个人仓容量应为 48 格");
      assertThrowsIllegalArg(
          () -> bank.putItem(CHAR_ID, 3, 2, 1, 0, 1, 0),
          "Bank slot exceeds capacity",
          "扩容前向第 48 号槽位(page=1,slot=0)存物应被拒绝");

      Session session = makeSession(CHAR_ID, ACCOUNT_ID, LOGIN);
      Map<String, Object> out = dispatch(db, session, P12EconomyService.OP_CASHSHOP_BANK_EXPAND);
      check(intVal(out.get("Result")) == 0, "0x7E88 仓库扩展购买应返回 Result=0");
      check(
          queryLong(db, "SELECT cash_point FROM account WHERE id=1") == 10_000L - BANK_EXPAND_PRICE,
          "0x7E88 应扣除 200 点券");
      check(
          queryLong(db, "SELECT capacity FROM p8_bank_account WHERE owner_id=201 AND category=0")
              == 56L,
          "p8_bank_account.capacity 应在同一事务内由 48 变为 56");

      P12WaveStateDao dao = new P12WaveStateDao(db);
      check(
          P12EconomyService.loadCashShopQuotaUsed(dao, CHAR_ID, "bank_expand") == 1,
          "p12_cashshop_quota.bank_expand 应记录为 1");
      check(
          dao.loadProgressionLevel(CHAR_ID, "bank_capacity", 0) == 8,
          "p12_progression_state.bank_capacity 应保留既有增量 8");

      BankService.DepositResult dep = bank.putItem(CHAR_ID, 3, 2, 10, 0, 1, 0);
      check(
          dep.bankAfter() != null
              && dep.bankAfter().page() == 1
              && dep.bankAfter().slot() == 0
              && dep.bankAfter().stackCount() == 10,
          "扩容后通过 BankService.putItem 向 page=1,slot=0 存物应成功");
    } finally {
      cleanupDb(db, dbPath);
    }
  }

  private static void verifyGardenSlotExpandEndToEnd(Path rootDir) throws Exception {
    Path dbPath = rootDir.resolve("garden_e2e.db");
    Path resDir = Files.createDirectories(rootDir.resolve("garden_res"));
    writePlantXml(resDir, 2, 4);
    Database db = openSoloDb(dbPath);
    try {
      db.applySchema();
      Phase9Endgame.install(db);
      seedEconomyAndBankFixtures(db, 10_000L);
      Clock clock = Clock.fixed(Instant.ofEpochSecond(1_720_000_000L), ZoneOffset.UTC);
      Phase9Endgame endgame = new Phase9Endgame(db, CHAR_ID, resDir.toString(), clock);

      int baseline = Phase9HomesteadActivities.initGardenSlots(endgame, false);
      check(baseline == 2, "家园种植槽默认免费基线应为 2 槽");
      assertThrowsIllegalArg(
          () -> Phase9HomesteadActivities.sow(endgame, "Plant_Drogon_Egg", 2),
          null,
          "扩容前在第 3 槽(索引 2)播种应被校验拒绝");

      Session session = makeSession(CHAR_ID, ACCOUNT_ID, LOGIN);
      Map<String, Object> out = dispatch(db, session, P12EconomyService.OP_CASHSHOP_PLANT_SLOT);
      check(intVal(out.get("Result")) == 0, "0xC6C4 种植槽扩展购买应返回 Result=0");
      check(
          queryLong(db, "SELECT cash_point FROM account WHERE id=1") == 10_000L - PLANT_SLOT_PRICE,
          "0xC6C4 应扣除 888 点券");
      check(
          queryLong(db, "SELECT unlocked_slots FROM p9_garden_slots WHERE owner=201") == 3L,
          "p9_garden_slots.unlocked_slots 应在同一事务内由 2 变为 3");
      check(
          Phase9HomesteadActivities.unlockedSlots(endgame) == 3,
          "Phase9HomesteadActivities.unlockedSlots 应返回 3");

      P12WaveStateDao dao = new P12WaveStateDao(db);
      check(
          P12EconomyService.loadCashShopQuotaUsed(dao, CHAR_ID, "plant_premium_slot") == 1,
          "p12_cashshop_quota.plant_premium_slot 应记录为 1");
      check(
          dao.loadProgressionLevel(CHAR_ID, "plant_slot_capacity", 0) == 1,
          "p12_progression_state.plant_slot_capacity 应保留既有增量 1");

      Phase9HomesteadActivities.sow(endgame, "Plant_Drogon_Egg", 2);
      check(
          queryLong(db, "SELECT COUNT(*) FROM p9_garden WHERE owner=201 AND slot=2") == 1L,
          "扩容后在第 3 槽(索引 2)播种应通过校验并落盘");
    } finally {
      cleanupDb(db, dbPath);
    }
  }

  private static void verifyCapRollbackAndClamp(Path rootDir) throws Exception {
    Path dbPath = rootDir.resolve("cap_rollback.db");
    Database db = new Database(dbPath.toString());
    try {
      db.applySchema();
      Phase9Endgame.install(db);
      seedEconomyAndBankFixtures(db, 10_000L);
      new BankService(db).initialize(CHAR_ID, 0);
      exec(
          db,
          "UPDATE p8_bank_account SET gold=777, capacity=288 WHERE owner_id=201 AND category=0");
      exec(
          db,
          "CREATE TABLE IF NOT EXISTS p9_garden_slots("
              + "owner INTEGER PRIMARY KEY,"
              + "unlocked_slots INTEGER NOT NULL CHECK(unlocked_slots>=1 AND unlocked_slots<=6))");
      exec(db, "INSERT INTO p9_garden_slots(owner, unlocked_slots) VALUES(201, 6)");

      Session session = makeSession(CHAR_ID, ACCOUNT_ID, LOGIN);
      P12WaveStateDao dao = new P12WaveStateDao(db);

      Map<String, Object> bankMaxOut =
          dispatch(db, session, P12EconomyService.OP_CASHSHOP_BANK_EXPAND);
      check(intVal(bankMaxOut.get("Result")) == 1, "仓库已达 288 上限时购买应返回 Result=1");
      check(
          queryLong(db, "SELECT cash_point FROM account WHERE id=1") == 10_000L,
          "仓库上限回滚后点券余额不得减少");
      check(
          P12EconomyService.loadCashShopQuotaUsed(dao, CHAR_ID, "bank_expand") == 0,
          "仓库上限回滚后 bank_expand 配额不得累加");
      check(
          dao.loadProgressionLevel(CHAR_ID, "bank_capacity", 0) == 0,
          "仓库上限回滚后 bank_capacity 进度不得累加");

      Map<String, Object> gardenMaxOut =
          dispatch(db, session, P12EconomyService.OP_CASHSHOP_PLANT_SLOT);
      check(intVal(gardenMaxOut.get("Result")) == 1, "种植槽已达 6 槽上限时购买应返回 Result=1");
      check(
          queryLong(db, "SELECT cash_point FROM account WHERE id=1") == 10_000L,
          "种植槽上限回滚后点券余额不得减少");
      check(
          P12EconomyService.loadCashShopQuotaUsed(dao, CHAR_ID, "plant_premium_slot") == 0,
          "种植槽上限回滚后 plant_premium_slot 配额不得累加");
      check(
          dao.loadProgressionLevel(CHAR_ID, "plant_slot_capacity", 0) == 0,
          "种植槽上限回滚后 plant_slot_capacity 进度不得累加");

      // 非整步长接近上限（284 + 8 -> 收口至 288，不触发 CHECK 异常，且保留既有仓库金币）
      exec(db, "UPDATE p8_bank_account SET capacity=284 WHERE owner_id=201 AND category=0");
      Map<String, Object> clampOut =
          dispatch(db, session, P12EconomyService.OP_CASHSHOP_BANK_EXPAND);
      check(intVal(clampOut.get("Result")) == 0, "容量 284 扩容应安全收口至 288 返回 Result=0");
      check(
          queryLong(db, "SELECT capacity FROM p8_bank_account WHERE owner_id=201 AND category=0")
              == 288L,
          "容量 284 + 8 应收口为 288");
      check(
          queryLong(db, "SELECT gold FROM p8_bank_account WHERE owner_id=201 AND category=0")
              == 777L,
          "同步仓库容量时不得覆写既有仓库金币");
    } finally {
      cleanupDb(db, dbPath);
    }
  }

  private static void verifyLazyTableInitOnEmptyDb(Path rootDir) throws Exception {
    Path dbPath = rootDir.resolve("lazy_init.db");
    Path resDir = Files.createDirectories(rootDir.resolve("lazy_res"));
    writePlantXml(resDir, 2, 4);
    Database db = openSoloDb(dbPath);
    try {
      seedMinimalCashShopTables(db, 10_000L);
      check(
          queryLong(
                  db,
                  "SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name='p8_bank_account'")
              == 0L,
          "空库初始不应存在 p8_bank_account 表");
      check(
          queryLong(
                  db,
                  "SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name='p9_garden_slots'")
              == 0L,
          "空库初始不应存在 p9_garden_slots 表");

      Session session = makeSession(CHAR_ID, ACCOUNT_ID, LOGIN);
      Map<String, Object> bankOut =
          dispatch(db, session, P12EconomyService.OP_CASHSHOP_BANK_EXPAND);
      Map<String, Object> gardenOut =
          dispatch(db, session, P12EconomyService.OP_CASHSHOP_PLANT_SLOT);
      check(intVal(bankOut.get("Result")) == 0, "空库直接购买 0x7E88 应成功");
      check(intVal(gardenOut.get("Result")) == 0, "空库直接购买 0xC6C4 应成功");
      check(
          queryLong(db, "SELECT capacity FROM p8_bank_account WHERE owner_id=201 AND category=0")
              == 56L,
          "空库延迟建表后 p8_bank_account.capacity 应为 56");
      check(
          queryLong(db, "SELECT unlocked_slots FROM p9_garden_slots WHERE owner=201") == 3L,
          "空库延迟建表后 p9_garden_slots.unlocked_slots 应为 3");

      BankService.BankState bankState = new BankService(db).initialize(CHAR_ID, 0);
      check(bankState.capacity() == 56, "BankService.initialize 应读取到同步后的 56 格容量");
      Clock clock = Clock.fixed(Instant.ofEpochSecond(1_720_000_000L), ZoneOffset.UTC);
      Phase9Endgame endgame = new Phase9Endgame(db, CHAR_ID, resDir.toString(), clock);
      check(
          Phase9HomesteadActivities.unlockedSlots(endgame) == 3,
          "Phase9HomesteadActivities.unlockedSlots 应读取到同步后的 3 槽");
    } finally {
      cleanupDb(db, dbPath);
    }
  }

  private static void seedEconomyAndBankFixtures(Database db, long cashPoint) throws Exception {
    exec(
        db,
        "CREATE TABLE IF NOT EXISTS direct_purchase_product("
            + "oid_product INTEGER PRIMARY KEY, product_id TEXT, price INTEGER,"
            + " discount_price INTEGER, is_cash_usable INTEGER DEFAULT 1,"
            + " is_gold_usable INTEGER DEFAULT 0, enabled INTEGER DEFAULT 1)");
    exec(
        db,
        "INSERT OR REPLACE INTO direct_purchase_product(oid_product,product_id,price,discount_price,is_cash_usable,enabled) VALUES"
            + "(104000002,'#direct#',"
            + BANK_EXPAND_PRICE
            + ","
            + BANK_EXPAND_PRICE
            + ",1,1),"
            + "(121002365,'#direct#',"
            + PLANT_SLOT_PRICE
            + ","
            + PLANT_SLOT_PRICE
            + ",1,1)");
    exec(
        db,
        "INSERT OR REPLACE INTO account(id,login,password_hash,cash_point,banned)"
            + " VALUES(1,'"
            + LOGIN
            + "','',"
            + cashPoint
            + ",0)");
    exec(
        db,
        "INSERT OR REPLACE INTO game_character(id,account_id,slot_index,name,class_id,level,gold)"
            + " VALUES(201,1,0,'"
            + LOGIN
            + "',1,60,50000)");
    exec(
        db,
        """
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
    exec(
        db,
        "CREATE TABLE IF NOT EXISTS ItemInfo("
            + "row_id INTEGER PRIMARY KEY, Id TEXT, InventoryTab TEXT,"
            + " BindType TEXT NOT NULL DEFAULT 'NONE',"
            + " MaxStackCount INTEGER NOT NULL DEFAULT 999,"
            + " MaxPossessionLimit INTEGER NOT NULL DEFAULT 0,"
            + " Grade TEXT NOT NULL DEFAULT 'RARE',"
            + " EquipInfo_MaxDurability TEXT NOT NULL DEFAULT '0')");
    exec(
        db,
        "CREATE TABLE IF NOT EXISTS inventory_tab_map("
            + "tab_value INTEGER PRIMARY KEY, scope TEXT NOT NULL, code TEXT NOT NULL)");
    exec(
        db,
        "INSERT OR REPLACE INTO ItemInfo(row_id,Id,InventoryTab) VALUES(99,'Event_Bind_EnhanceStone','MATERIAL_TAB')");
    exec(
        db,
        "INSERT OR REPLACE INTO inventory_tab_map(tab_value,scope,code) VALUES(3,'ROLE','MATERIAL_TAB')");
    exec(
        db,
        "INSERT OR REPLACE INTO character_inventory("
            + "id,character_id,slot_key,slot_index,item_serial,item_serial_hi,"
            + "item_row_id,item_id,tab,stack_count,equipped,enhance_level,grade,durability,option_choice) "
            + "VALUES(5001,201,"
            + SlotKey.of(2)
            + ",2,100001,0,99,'Event_Bind_EnhanceStone',3,10,0,0,'RARE',0,'')");
  }

  private static void seedMinimalCashShopTables(Database db, long cashPoint) throws Exception {
    exec(
        db,
        "CREATE TABLE account(id INTEGER PRIMARY KEY, login TEXT UNIQUE,"
            + " cash_point INTEGER NOT NULL DEFAULT 0, banned INTEGER NOT NULL DEFAULT 0)");
    exec(
        db,
        "CREATE TABLE game_character(id INTEGER PRIMARY KEY, account_id INTEGER,"
            + " name TEXT, class_id INTEGER NOT NULL DEFAULT 1, level INTEGER NOT NULL DEFAULT 60,"
            + " gold INTEGER NOT NULL DEFAULT 50000, dia INTEGER NOT NULL DEFAULT 0,"
            + " delete_at TEXT, updated_at TEXT)");
    exec(
        db,
        "CREATE TABLE direct_purchase_product(oid_product INTEGER PRIMARY KEY,"
            + " product_id TEXT, price INTEGER, discount_price INTEGER,"
            + " is_cash_usable INTEGER DEFAULT 1, is_gold_usable INTEGER DEFAULT 0,"
            + " enabled INTEGER DEFAULT 1)");
    exec(
        db,
        "INSERT INTO account VALUES(1,'" + LOGIN + "'," + cashPoint + ",0)");
    exec(
        db,
        "INSERT INTO game_character VALUES(201,1,'" + LOGIN + "',1,60,50000,0,NULL,'now')");
    exec(
        db,
        "INSERT INTO direct_purchase_product(oid_product,product_id,price,discount_price,is_cash_usable,enabled) VALUES"
            + "(104000002,'#direct#',"
            + BANK_EXPAND_PRICE
            + ","
            + BANK_EXPAND_PRICE
            + ",1,1),"
            + "(121002365,'#direct#',"
            + PLANT_SLOT_PRICE
            + ","
            + PLANT_SLOT_PRICE
            + ",1,1)");
  }

  private static void writePlantXml(Path resDir, int freeSlots, int premiumSlots) throws Exception {
    Path sdb = Files.createDirectories(resDir.resolve("Common/Database"));
    Files.writeString(
        sdb.resolve("PlantInfo_CN.xml"),
        "<allm><FreeSlotMaxCount value=\""
            + freeSlots
            + "\"/><PremiumSlotMaxCount value=\""
            + premiumSlots
            + "\"/><Objects><item><Id value=\"Plant_Drogon_Egg\"/></item></Objects></allm>");
  }

  private static Map<String, Object> dispatch(Database db, Session session, int opcode) {
    Map<String, Object> out = new LinkedHashMap<>();
    P12EconomyService.handleWave2(
        new P12WaveStateDao(db), CHAR_ID, session, "CashShopSystem", new Packet(opcode, new byte[0]), out);
    return out;
  }

  private static Database openSoloDb(Path dbPath) {
    Properties props = new Properties();
    props.setProperty("singleplayer.rebalance.enabled", "true");
    return new Database(dbPath.toString(), SoloBalance.from(props));
  }

  private static Session makeSession(int charId, long accountId, String login) {
    Session s = new Session("p12-sync-" + charId, null, null);
    s.characterId(charId);
    s.accountId(accountId);
    s.playerSerial(charId * 10);
    s.account(login);
    return s;
  }

  private static void exec(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static long queryLong(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql);
        ResultSet rs = ps.executeQuery()) {
      return rs.next() ? rs.getLong(1) : -1L;
    }
  }

  private static int intVal(Object value) {
    return value instanceof Number n ? n.intValue() : -1;
  }

  @FunctionalInterface
  private interface ThrowingRunnable {
    void run() throws Exception;
  }

  private static void assertThrowsIllegalArg(
      ThrowingRunnable action, String expectedMsgFragment, String label) throws Exception {
    try {
      action.run();
    } catch (IllegalArgumentException ex) {
      if (expectedMsgFragment != null
          && (ex.getMessage() == null || !ex.getMessage().contains(expectedMsgFragment))) {
        throw new AssertionError(label + " (实际异常消息: " + ex.getMessage() + ")", ex);
      }
      return;
    }
    throw new AssertionError(label + " (未抛出预期 IllegalArgumentException)");
  }

  private static void check(boolean cond, String msg) {
    if (!cond) {
      throw new AssertionError("断言失败: " + msg);
    }
  }

  private static void cleanupDb(Database db, Path dbPath) throws Exception {
    P12WaveRouter.shutdownBatchEngine(db);
    P12EconomyService.clearArbitrageCache(db);
    db.close();
    Files.deleteIfExists(dbPath);
    Files.deleteIfExists(Path.of(dbPath + "-wal"));
    Files.deleteIfExists(Path.of(dbPath + "-shm"));
  }

  private static void deleteRecursive(Path dir) throws Exception {
    if (!Files.exists(dir)) {
      return;
    }
    try (var walk = Files.walk(dir)) {
      walk.sorted(Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
    }
  }
}
