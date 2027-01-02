// 【模块职责】验证持有上限异常与满包异常解耦、跨容器托管持有量统计、旧库缺表兼容及地面拾取拒收。
// 【上游入口与下游输出】独立运行于隔离临时 SQLite 库，调用 RewardInventory 与 MonsterLootDao。
// 【线程模型与不变量】每组用例独立建库并自动清理；MaxPossessionLimit 超限不得误触发满包邮件/金库回退。
// 【修改后的验证入口】编译 server.jar 后运行 RewardInventoryPossessionLimitRegression、WorldBossRewardInventoryRegression 与 MonsterLootLifecycleRegression。

package org.jfzr.data.dao;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Map;
import java.util.Random;
import org.jfzr.data.Database;
import org.jfzr.util.SlotKey;

public final class RewardInventoryPossessionLimitRegression {
  private RewardInventoryPossessionLimitRegression() {}

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("reward_possession_limit_");
    try {
      verifyPossessionLimitSplitFromFull(tempDir.resolve("case1_split.db"));
      verifyFallbackMailAndVaultNotTriggered(tempDir.resolve("case2_fallback.db"));
      verifyCrossContainerEscrowAndAccountBankCounts(tempDir.resolve("case3_containers.db"));
      verifyLegacyMissingTablesAndColumnsSafe(tempDir.resolve("case4_legacy.db"));
      verifyGroundLootClaimHandlesPossessionLimit(tempDir.resolve("case5_ground_claim.db"));
      System.out.println("PASS: RewardInventoryPossessionLimitRegression all 5 cases passed");
    } finally {
      deleteTree(tempDir);
    }
  }

  private static void verifyPossessionLimitSplitFromFull(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString()); Connection conn = db.open()) {
      seedBaseSchema(conn, 101L, 7001L, 40);
      seedItem(conn, 1001L, "UniqueCrest", "CONSUME_TAB", 1, 1, "LEGEND");
      seedItem(conn, 1002L, "NormalPotion", "CONSUME_TAB", 1, 0, "LOW");

      RewardInventory.give(conn, 101L, "UniqueCrest", 1);
      check(RewardInventory.totalCount(conn, 101L, "UniqueCrest") == 1L, "初始发放后持有量应为 1");

      boolean hitPossessionLimit = false;
      try {
        RewardInventory.give(conn, 101L, "UniqueCrest", 1);
      } catch (RewardInventory.Full unexpectedFull) {
        throw new AssertionError("背包尚有 39 空槽，超持有上限不应抛出 Full", unexpectedFull);
      } catch (RewardInventory.PossessionLimitExceeded expected) {
        hitPossessionLimit = true;
      }
      check(hitPossessionLimit, "背包 1/40 格重复领取唯一道具应抛出 PossessionLimitExceeded");

      fillRemainingSlots(conn, 101L, 1, 40, 1);
      boolean hitFull = false;
      try {
        RewardInventory.give(conn, 101L, "NormalPotion", 1);
      } catch (RewardInventory.Full expected) {
        hitFull = true;
      }
      check(hitFull, "背包 40/40 满格时发放普通道具仍应抛出 RewardInventory.Full");
      System.out.println("  [OK] Case 1: 持有上限超限抛出 PossessionLimitExceeded，真满包抛出 Full");
    }
  }

  private static void verifyFallbackMailAndVaultNotTriggered(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString()); Connection conn = db.open()) {
      seedBaseSchema(conn, 101L, 7001L, 40);
      seedItem(conn, 1001L, "UniqueCrest", "CONSUME_TAB", 1, 1, "LEGEND");
      seedItem(conn, 1002L, "NormalPotion", "CONSUME_TAB", 1, 0, "LOW");
      RewardInventory.give(conn, 101L, "UniqueCrest", 1);

      int fallbackMailTriggered = 0;
      boolean bridgeRejected = false;
      exec(conn, "SAVEPOINT sp_bridge_test");
      try {
        RewardInventory.give(conn, 101L, "UniqueCrest", 1);
        exec(conn, "RELEASE SAVEPOINT sp_bridge_test");
      } catch (RewardInventory.Full full) {
        exec(conn, "ROLLBACK TO SAVEPOINT sp_bridge_test");
        exec(conn, "RELEASE SAVEPOINT sp_bridge_test");
        fallbackMailTriggered++;
      } catch (Exception ex) {
        exec(conn, "ROLLBACK TO SAVEPOINT sp_bridge_test");
        exec(conn, "RELEASE SAVEPOINT sp_bridge_test");
        bridgeRejected = ex instanceof RewardInventory.PossessionLimitExceeded;
      }
      check(fallbackMailTriggered == 0, "持有上限超限不得触发满包邮件回退");
      check(bridgeRejected, "HomesteadInventoryBridge 模式应捕获非 Full 异常并回滚上抛");

      boolean vaultFallbackTriggered = false;
      boolean raidRejected = false;
      exec(conn, "SAVEPOINT sp_raid_test");
      try {
        RewardInventory.give(conn, 101L, "UniqueCrest", 1);
        exec(conn, "RELEASE SAVEPOINT sp_raid_test");
      } catch (RewardInventory.Full full) {
        exec(conn, "ROLLBACK TO SAVEPOINT sp_raid_test");
        exec(conn, "RELEASE SAVEPOINT sp_raid_test");
        vaultFallbackTriggered = true;
      } catch (SQLException | RuntimeException ex) {
        exec(conn, "ROLLBACK TO SAVEPOINT sp_raid_test");
        exec(conn, "RELEASE SAVEPOINT sp_raid_test");
        raidRejected = ex instanceof RewardInventory.PossessionLimitExceeded;
      }
      check(!vaultFallbackTriggered, "持有上限超限不得触发副本待领金库回退");
      check(raidRejected, "L008RaidSettlementCoordinator 模式应将超限作为 RuntimeException 回滚上抛");
      System.out.println("  [OK] Case 2: 持有上限超限不进入满包邮件/待领金库回退分支");
    }
  }

  private static void verifyCrossContainerEscrowAndAccountBankCounts(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString()); Connection conn = db.open()) {
      seedBaseSchema(conn, 101L, 7001L, 40);
      seedEscrowTables(conn);
      seedItem(conn, 1001L, "UniqueCrest", "CONSUME_TAB", 1, 1, "LEGEND");

      // 非目标状态与其他账号数据不应计入当前角色持有量
      exec(conn,
          "INSERT INTO p8_bank_item(owner_id,category,page,slot,item_row_id,item_id,stack_count)"
              + " VALUES(9999,1,0,0,1001,'UniqueCrest',1)",
          "INSERT INTO track2_mail(id,owner,claimed,deleted) VALUES(1,101,1,0),(2,101,0,1)",
          "INSERT INTO mail_attachments(mail_id,item_id,stack_count,state)"
              + " VALUES(1,'UniqueCrest',1,'CLAIMED'),(2,'UniqueCrest',1,'HELD')",
          "INSERT INTO auction_listings(seller_id,item_id,stack_count,status)"
              + " VALUES(101,'UniqueCrest',1,'SOLD'),(101,'UniqueCrest',1,'CANCELLED'),"
              + "(101,'UniqueCrest',1,'EXPIRED')",
          "INSERT INTO trade_escrow_items(owner_id,item_id,stack_count,state)"
              + " VALUES(101,'UniqueCrest',1,'SETTLED'),(101,'UniqueCrest',1,'RETURNED')");
      check(RewardInventory.totalCount(conn, 101L, "UniqueCrest") == 0L,
          "非活跃/已领/其他账号托管条目不应计入持有量");

      verifySingleContainerBlocksGive(conn,
          "INSERT INTO p8_bank_item(owner_id,category,page,slot,item_row_id,item_id,stack_count)"
              + " VALUES(7001,1,0,0,1001,'UniqueCrest',1)",
          "DELETE FROM p8_bank_item WHERE owner_id=7001 AND category=1",
          "账号仓库");
      verifySingleContainerBlocksGive(conn,
          "INSERT INTO track2_mail(id,owner,claimed,deleted) VALUES(10,101,0,0);"
              + "INSERT INTO mail_attachments(mail_id,item_id,stack_count,state)"
              + " VALUES(10,'UniqueCrest',1,'HELD')",
          "DELETE FROM mail_attachments WHERE mail_id=10; DELETE FROM track2_mail WHERE id=10",
          "未领邮件附件(HELD)");
      verifySingleContainerBlocksGive(conn,
          "INSERT INTO auction_listings(seller_id,item_id,stack_count,status)"
              + " VALUES(101,'UniqueCrest',1,'ACTIVE')",
          "DELETE FROM auction_listings WHERE seller_id=101 AND status='ACTIVE'",
          "活跃拍卖挂单(ACTIVE)");
      verifySingleContainerBlocksGive(conn,
          "INSERT INTO trade_escrow_items(owner_id,item_id,stack_count,state)"
              + " VALUES(101,'UniqueCrest',1,'HELD')",
          "DELETE FROM trade_escrow_items WHERE owner_id=101 AND state='HELD'",
          "交易托管(HELD)");

      // 全容器同时存在时，totalCount 应准确累加全部 6 处来源
      RewardInventory.give(conn, 101L, "UniqueCrest", 1);
      exec(conn,
          "INSERT INTO p8_bank_item(owner_id,category,page,slot,item_row_id,item_id,stack_count)"
              + " VALUES(101,0,0,0,1001,'UniqueCrest',1),(7001,1,0,0,1001,'UniqueCrest',1)",
          "INSERT INTO track2_mail(id,owner,claimed,deleted) VALUES(11,101,0,0)",
          "INSERT INTO mail_attachments(mail_id,item_id,stack_count,state)"
              + " VALUES(11,'UniqueCrest',1,'HELD')",
          "INSERT INTO auction_listings(seller_id,item_id,stack_count,status)"
              + " VALUES(101,'UniqueCrest',1,'ACTIVE')",
          "INSERT INTO trade_escrow_items(owner_id,item_id,stack_count,state)"
              + " VALUES(101,'UniqueCrest',1,'HELD')");
      check(RewardInventory.totalCount(conn, 101L, "UniqueCrest") == 6L,
          "6 处容器各 1 件时 totalCount 应为 6");
      System.out.println("  [OK] Case 3: 账号仓库/未领邮件/活跃拍卖/交易托管均计入 totalCount 并阻断超发");
    }
  }

  private static void verifySingleContainerBlocksGive(
      Connection conn, String insertSql, String cleanupSql, String label) throws Exception {
    for (String stmt : insertSql.split(";")) {
      if (!stmt.isBlank()) {
        exec(conn, stmt);
      }
    }
    try {
      long count = RewardInventory.totalCount(conn, 101L, "UniqueCrest");
      check(count == 1L, label + " 存在 1 件受限道具时 totalCount 应为 1，实际为 " + count);
      expectPossessionLimitExceeded(conn, 101L, "UniqueCrest", 1, label);
    } finally {
      for (String stmt : cleanupSql.split(";")) {
        if (!stmt.isBlank()) {
          exec(conn, stmt);
        }
      }
    }
  }

  private static void verifyLegacyMissingTablesAndColumnsSafe(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString()); Connection conn = db.open()) {
      exec(conn,
          "CREATE TABLE game_character(id INTEGER PRIMARY KEY, gold INTEGER NOT NULL DEFAULT 0,"
              + " level INTEGER NOT NULL DEFAULT 60)",
          "INSERT INTO game_character VALUES(101, 500, 60)",
          "CREATE TABLE character_inventory_expansion("
              + "character_id INTEGER PRIMARY KEY, paid_expand_level INTEGER NOT NULL DEFAULT 0)",
          "CREATE TABLE InventoryExtendLevelInfo("
              + "ExpandLevel INTEGER, SlotSize INTEGER, CashInventoryNumber INTEGER, src_file TEXT)",
          "INSERT INTO InventoryExtendLevelInfo VALUES(1, 40, 0, 'GeneralInfo_CN.xml')",
          "CREATE TABLE inventory_tab_map(code TEXT, tab_value INTEGER, scope TEXT)",
          "INSERT INTO inventory_tab_map VALUES('CONSUME_TAB', 1, 'ROLE')",
          "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, InventoryTab TEXT,"
              + " MaxStackCount INTEGER, MaxPossessionLimit INTEGER, Grade TEXT,"
              + " EquipInfo_MaxDurability REAL)",
          "CREATE TABLE character_inventory("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL,"
              + " slot_key INTEGER NOT NULL, slot_index INTEGER NOT NULL, item_serial INTEGER NOT NULL,"
              + " item_serial_hi INTEGER NOT NULL DEFAULT 0, item_id TEXT NOT NULL,"
              + " item_row_id INTEGER NOT NULL DEFAULT 0, grade TEXT DEFAULT 'LOW',"
              + " durability REAL NOT NULL DEFAULT 0, stack_count INTEGER NOT NULL DEFAULT 1,"
              + " equipped INTEGER NOT NULL DEFAULT 0, tab INTEGER NOT NULL DEFAULT 0,"
              + " option_choice TEXT)");
      seedItem(conn, 1001L, "UniqueCrest", "CONSUME_TAB", 1, 1, "LEGEND");

      check(RewardInventory.totalCount(conn, 101L, "UniqueCrest") == 0L,
          "缺表 Legacy DB 中 totalCount 应安全返回 0");
      RewardInventory.give(conn, 101L, "UniqueCrest", 1);
      check(RewardInventory.totalCount(conn, 101L, "UniqueCrest") == 1L,
          "缺表 Legacy DB 首次发放后 totalCount 应为 1");
      expectPossessionLimitExceeded(conn, 101L, "UniqueCrest", 1, "Legacy DB");

      // 精简 track2_mail（无 deleted/claimed 列）亦不应触发 SQLITE_ERROR
      exec(conn,
          "CREATE TABLE track2_mail(id INTEGER PRIMARY KEY, owner INTEGER NOT NULL)",
          "CREATE TABLE mail_attachments(mail_id INTEGER NOT NULL, item_id TEXT NOT NULL,"
              + " stack_count INTEGER NOT NULL, state TEXT NOT NULL)",
          "INSERT INTO track2_mail VALUES(1, 101)",
          "INSERT INTO mail_attachments VALUES(1, 'UniqueCrest', 2, 'HELD')");
      check(RewardInventory.totalCount(conn, 101L, "UniqueCrest") == 3L,
          "精简 track2_mail 表中 HELD 附件应正常累计");
      System.out.println("  [OK] Case 4: 缺表及精简列 Legacy DB 安全兼容无 SQLITE_ERROR");
    }
  }

  private static void verifyGroundLootClaimHandlesPossessionLimit(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      try (Connection conn = db.open()) {
        seedBaseSchema(conn, 101L, 7001L, 40);
        seedEscrowTables(conn);
        seedGroundLootSchema(conn);
        seedItem(conn, 1001L, "UniqueCrest", "CONSUME_TAB", 1, 1, "LEGEND");
        exec(conn,
            "INSERT INTO p8_bank_item(owner_id,category,page,slot,item_row_id,item_id,stack_count)"
                + " VALUES(7001,1,0,0,1001,'UniqueCrest',1)",
            "INSERT INTO monster_ground_loot(id,character_id,run_id,sector_id,npc_serial,ordinal,"
                + "run_serial,item_id,quantity,gold,grade,status_xml,x,y,z,npc_rank,enhance_level,state)"
                + " VALUES(1,101,'run-pos','sec1',501,0,1,'UniqueCrest',1,0,'LEGEND','',0,0,0,0,0,'GROUND')");
      }

      MonsterLootDao dao = new MonsterLootDao(db, new Random(7));
      MonsterLootDao.Claim claim =
          dao.claim(101L, "run-pos", "sec1", MonsterLootDao.SERIAL_BASE + 1);
      check(claim.result() == 3 && !claim.replay() && claim.changes().isEmpty(),
          "地面拾取触碰账号仓库持有上限应平稳返回失败码 3，实际为 " + claim.result());
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        try (var rs = st.executeQuery(
            "SELECT state FROM monster_ground_loot WHERE id=1")) {
          check(rs.next() && "GROUND".equals(rs.getString(1)), "拒收后地面掉落必须维持 GROUND 状态");
        }
        try (var rs = st.executeQuery(
            "SELECT COUNT(*) FROM character_inventory WHERE character_id=101 AND item_id='UniqueCrest'")) {
          check(rs.next() && rs.getInt(1) == 0, "拒收后不得向背包写入超限道具");
        }
      }
      System.out.println("  [OK] Case 5: GroundLootClaims 捕获 PossessionLimitExceeded 返回码 3 且保 GROUND");
    }
  }

  private static void expectPossessionLimitExceeded(
      Connection conn, long owner, String itemId, int qty, String label) throws Exception {
    boolean threw = false;
    try {
      RewardInventory.give(conn, owner, itemId, qty);
    } catch (RewardInventory.Full unexpectedFull) {
      throw new AssertionError(label + " 持有上限超限不应抛出 Full", unexpectedFull);
    } catch (RewardInventory.PossessionLimitExceeded expected) {
      threw = true;
    }
    check(threw, label + " 应抛出 PossessionLimitExceeded");
  }

  private static void seedBaseSchema(
      Connection conn, long characterId, long accountId, int slotSize) throws SQLException {
    exec(conn,
        "CREATE TABLE game_character(id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL,"
            + " gold INTEGER NOT NULL DEFAULT 100, level INTEGER NOT NULL DEFAULT 60)",
        "INSERT INTO game_character VALUES(" + characterId + "," + accountId + ",100,60)",
        "CREATE TABLE character_inventory_expansion("
            + "character_id INTEGER PRIMARY KEY, paid_expand_level INTEGER NOT NULL DEFAULT 0)",
        "CREATE TABLE InventoryExtendLevelInfo("
            + "ExpandLevel INTEGER, SlotSize INTEGER, CashInventoryNumber INTEGER, src_file TEXT)",
        "INSERT INTO InventoryExtendLevelInfo VALUES(1," + slotSize + ",0,'GeneralInfo_CN.xml')",
        "CREATE TABLE inventory_tab_map(code TEXT, tab_value INTEGER, scope TEXT)",
        "INSERT INTO inventory_tab_map VALUES('CONSUME_TAB', 1, 'ROLE')",
        "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, InventoryTab TEXT,"
            + " MaxStackCount INTEGER, MaxPossessionLimit INTEGER, Grade TEXT,"
            + " EquipInfo_MaxDurability REAL)",
        "CREATE TABLE character_inventory("
            + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL,"
            + " slot_key INTEGER NOT NULL, slot_index INTEGER NOT NULL, item_serial INTEGER NOT NULL,"
            + " item_serial_hi INTEGER NOT NULL DEFAULT 0, item_id TEXT NOT NULL,"
            + " item_row_id INTEGER NOT NULL DEFAULT 0, grade TEXT DEFAULT 'LOW',"
            + " durability REAL NOT NULL DEFAULT 0, stack_count INTEGER NOT NULL DEFAULT 1,"
            + " equipped INTEGER NOT NULL DEFAULT 0, tab INTEGER NOT NULL DEFAULT 0,"
            + " option_choice TEXT, enhance_level INTEGER NOT NULL DEFAULT 0)");
  }

  private static void seedEscrowTables(Connection conn) throws SQLException {
    exec(conn,
        "CREATE TABLE p8_bank_item(id INTEGER PRIMARY KEY AUTOINCREMENT, owner_id INTEGER NOT NULL,"
            + " category INTEGER NOT NULL, page INTEGER NOT NULL, slot INTEGER NOT NULL,"
            + " item_row_id INTEGER NOT NULL, item_id TEXT NOT NULL, stack_count INTEGER NOT NULL)",
        "CREATE TABLE track2_mail(id INTEGER PRIMARY KEY, owner INTEGER NOT NULL,"
            + " claimed INTEGER NOT NULL DEFAULT 0, deleted INTEGER NOT NULL DEFAULT 0)",
        "CREATE TABLE mail_attachments(attach_id INTEGER PRIMARY KEY AUTOINCREMENT,"
            + " mail_id INTEGER NOT NULL, item_uid INTEGER NOT NULL DEFAULT 0,"
            + " item_id TEXT NOT NULL, stack_count INTEGER NOT NULL, state TEXT NOT NULL)",
        "CREATE TABLE auction_listings(listing_id INTEGER PRIMARY KEY AUTOINCREMENT,"
            + " seller_id INTEGER NOT NULL, item_uid INTEGER NOT NULL DEFAULT 0,"
            + " item_id TEXT NOT NULL, stack_count INTEGER NOT NULL, status TEXT NOT NULL)",
        "CREATE TABLE trade_escrow_items(owner_id INTEGER NOT NULL,"
            + " item_uid INTEGER NOT NULL DEFAULT 0, item_id TEXT NOT NULL,"
            + " stack_count INTEGER NOT NULL, state TEXT NOT NULL)");
  }

  private static void seedGroundLootSchema(Connection conn) throws SQLException {
    exec(conn,
        "CREATE TABLE monster_ground_loot(id INTEGER PRIMARY KEY AUTOINCREMENT,"
            + " character_id INTEGER NOT NULL, run_id TEXT NOT NULL, sector_id TEXT NOT NULL,"
            + " npc_serial INTEGER NOT NULL, ordinal INTEGER NOT NULL, run_serial INTEGER NOT NULL,"
            + " item_id TEXT NOT NULL, quantity INTEGER NOT NULL, gold INTEGER NOT NULL,"
            + " grade TEXT NOT NULL, status_xml TEXT NOT NULL, x REAL NOT NULL, y REAL NOT NULL,"
            + " z REAL NOT NULL, npc_rank INTEGER NOT NULL, enhance_level INTEGER NOT NULL DEFAULT 0,"
            + " state TEXT NOT NULL DEFAULT 'GROUND', inventory_id INTEGER)",
        "CREATE TABLE monster_ground_status(loot_id INTEGER NOT NULL, status_key TEXT NOT NULL,"
            + " value REAL NOT NULL)");
  }

  private static void seedItem(
      Connection conn, long rowId, String id, String tabCode,
      int maxStack, int maxPossession, String grade) throws SQLException {
    try (var ps = conn.prepareStatement("INSERT INTO ItemInfo VALUES(?,?,?,?,?,?,0)")) {
      ps.setLong(1, rowId);
      ps.setString(2, id);
      ps.setString(3, tabCode);
      ps.setInt(4, maxStack);
      ps.setInt(5, maxPossession);
      ps.setString(6, grade);
      ps.executeUpdate();
    }
  }

  private static void fillRemainingSlots(
      Connection conn, long owner, int fromSlot, int capacity, int tab) throws SQLException {
    try (Statement st = conn.createStatement()) {
      for (int slot = fromSlot; slot < capacity; slot++) {
        st.execute(
            "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,"
                + "item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,tab)"
                + " VALUES(" + owner + "," + SlotKey.of(slot) + "," + slot + "," + (5000 + slot)
                + ",0,'Filler_" + slot + "',9000,'LOW',0,1,0," + tab + ")");
      }
    }
  }

  private static void exec(Connection conn, String... statements) throws SQLException {
    try (Statement st = conn.createStatement()) {
      for (String sql : statements) {
        st.execute(sql);
      }
    }
  }

  private static void check(boolean ok, String msg) {
    if (!ok) {
      throw new AssertionError("FAIL: " + msg);
    }
  }

  private static void deleteTree(Path root) throws Exception {
    try (var stream = Files.walk(root)) {
      stream.sorted((a, b) -> b.compareTo(a)).forEach(p -> p.toFile().delete());
    }
  }
}
