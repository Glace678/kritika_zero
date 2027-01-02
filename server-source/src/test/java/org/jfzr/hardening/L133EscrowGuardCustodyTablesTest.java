// 【模块职责】验证 EscrowGuard 对 4 张角色级资产托管表的活跃拦截、终态放行、缺表跳过与删角联动。
// 【上游入口与下游输出】在独立临时 SQLite 库中直接调用 EscrowGuard 与 CharacterDao，校验返回列表与删角门禁。
// 【线程模型与不变量】每次运行使用临时隔离数据库并在结束时清理；仅活跃待领/待结算状态拦截，终态与缺表安全放行。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 EscrowGuard 托管表检查项或 4 张表状态枚举后运行本测试。

package org.jfzr.hardening;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.List;
import java.util.Properties;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.economy.EscrowGuard;
import org.jfzr.expansion.l007.L007TileRewardEscrow;
import org.jfzr.expansion.l008.L008PendingLootVault;

public final class L133EscrowGuardCustodyTablesTest {
  private static final long ACCOUNT_ID = 10L;
  private static final long TARGET_CHAR_ID = 101L;
  private static final long SIBLING_CHAR_ID = 202L;

  private L133EscrowGuardCustodyTablesTest() {}

  public static void main(String[] args) throws Exception {
    Path work = Files.createTempDirectory("l133-escrow-custody-tables-");
    Path dbPath = work.resolve("l133-custody.db");
    try (Database db = openIsolatedDb(dbPath)) {
      verifyMissingTablesPassSafely(db);
      createCustodyTables(db);
      verifyCashStorageLifecycle(db);
      verifyBettingTicketLifecycle(db);
      verifyRaidPendingLootLifecycle(db);
      verifyMiniGameTileEscrowLifecycle(db);
      verifyCombinedActiveAndDeleteGuard(db);
      System.out.println("PASS: L133EscrowGuardCustodyTablesTest");
    } finally {
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(work);
    }
  }

  private static void verifyMissingTablesPassSafely(Database db) throws Exception {
    assertEscrowSources(db, TARGET_CHAR_ID, List.of(), "4 张托管表尚未初始化时不应报错或误拦截");
  }

  private static void verifyCashStorageLifecycle(Database db) throws Exception {
    exec(db,
        "INSERT INTO character_cash_storage(character_id,item_row_id,item_id,product_id,status) "
            + "VALUES(" + TARGET_CHAR_ID + ",1001,'Cash_Avatar_01','PROD_01','STORED')");
    assertEscrowSources(
        db, TARGET_CHAR_ID, List.of("character_cash_storage"), "商城保管箱 STORED 应被拦截");
    assertEscrowSources(db, SIBLING_CHAR_ID, List.of(), "同账号其他角色不应受商城保管箱误拦截");

    exec(db, "UPDATE character_cash_storage SET status='CLAIMED' WHERE character_id=" + TARGET_CHAR_ID);
    assertEscrowSources(db, TARGET_CHAR_ID, List.of(), "商城保管箱流转为 CLAIMED 后应安全放行");
  }

  private static void verifyBettingTicketLifecycle(Database db) throws Exception {
    exec(db,
        "INSERT INTO p12_betting_ticket(character_id,round_id,option_id,stake,status,updated_at) "
            + "VALUES(" + TARGET_CHAR_ID + ",1,2,5000,'PLACED',1700000000)");
    assertEscrowSources(
        db, TARGET_CHAR_ID, List.of("p12_betting_ticket"), "竞猜票据 PLACED 应被拦截");

    exec(db, "UPDATE p12_betting_ticket SET status='SETTLED' WHERE character_id=" + TARGET_CHAR_ID);
    assertEscrowSources(db, TARGET_CHAR_ID, List.of(), "竞猜票据流转为 SETTLED 后应安全放行");

    exec(db, "UPDATE p12_betting_ticket SET status='REFUNDED' WHERE character_id=" + TARGET_CHAR_ID);
    assertEscrowSources(db, TARGET_CHAR_ID, List.of(), "竞猜票据流转为 REFUNDED 后应安全放行");
  }

  private static void verifyRaidPendingLootLifecycle(Database db) throws Exception {
    exec(db,
        "INSERT INTO l008_raid_pending_loot("
            + "raid_serial,region_id,week_key,character_id,gold_reward,dia_reward,"
            + "item_id,item_qty,status,created_at,claimed_at,expires_at) "
            + "VALUES(9001,'RAID_R1','2027-W01'," + TARGET_CHAR_ID
            + ",10000,50,'Raid_Box',1,'PENDING',1700000000,0,1701209600)");
    assertEscrowSources(
        db, TARGET_CHAR_ID, List.of("l008_raid_pending_loot"), "团本待领战利品 PENDING 应被拦截");

    exec(db, "UPDATE l008_raid_pending_loot SET status='CLAIMED' WHERE character_id=" + TARGET_CHAR_ID);
    assertEscrowSources(db, TARGET_CHAR_ID, List.of(), "团本战利品流转为 CLAIMED 后应安全放行");

    exec(db, "UPDATE l008_raid_pending_loot SET status='EXPIRED' WHERE character_id=" + TARGET_CHAR_ID);
    assertEscrowSources(db, TARGET_CHAR_ID, List.of(), "团本战利品流转为 EXPIRED 后应安全放行");
  }

  private static void verifyMiniGameTileEscrowLifecycle(Database db) throws Exception {
    exec(db,
        "INSERT INTO l007_minigame_tile_escrow("
            + "match_id,character_id,tile_pos,item_id,count,status,created_at,resolved_at) "
            + "VALUES(7001," + TARGET_CHAR_ID + ",6,'Event_Bind_EnhanceStone',1,'PENDING',1700000000,0)");
    assertEscrowSources(
        db, TARGET_CHAR_ID, List.of("l007_minigame_tile_escrow"), "小游戏格子托管 PENDING 应被拦截");

    exec(db, "UPDATE l007_minigame_tile_escrow SET status='REDEEMED' WHERE character_id=" + TARGET_CHAR_ID);
    assertEscrowSources(db, TARGET_CHAR_ID, List.of(), "小游戏格子托管流转为 REDEEMED 后应安全放行");

    exec(db, "UPDATE l007_minigame_tile_escrow SET status='VOIDED' WHERE character_id=" + TARGET_CHAR_ID);
    assertEscrowSources(db, TARGET_CHAR_ID, List.of(), "小游戏格子托管流转为 VOIDED 后应安全放行");
  }

  private static void verifyCombinedActiveAndDeleteGuard(Database db) throws Exception {
    exec(db, "UPDATE character_cash_storage SET status='STORED' WHERE character_id=" + TARGET_CHAR_ID);
    exec(db, "UPDATE p12_betting_ticket SET status='PLACED' WHERE character_id=" + TARGET_CHAR_ID);
    exec(db, "UPDATE l008_raid_pending_loot SET status='PENDING' WHERE character_id=" + TARGET_CHAR_ID);
    exec(db, "UPDATE l007_minigame_tile_escrow SET status='PENDING' WHERE character_id=" + TARGET_CHAR_ID);

    List<String> allFour = List.of(
        "character_cash_storage",
        "p12_betting_ticket",
        "l008_raid_pending_loot",
        "l007_minigame_tile_escrow");
    assertEscrowSources(db, TARGET_CHAR_ID, allFour, "4 张托管表同时活跃时应按序全部命中");
    assertEscrowSources(db, SIBLING_CHAR_ID, List.of(), "无活跃托管资产的同账号角色应保持放行");

    var characterDao = new CharacterDao(db);
    require(!characterDao.markDeletedById(TARGET_CHAR_ID), "存在活跃托管记录时 markDeletedById 必须拦截");
    require(readDeleteAt(db, TARGET_CHAR_ID) == null, "被拦截角色的 delete_at 必须保持为空");

    exec(db, "UPDATE character_cash_storage SET status='CLAIMED' WHERE character_id=" + TARGET_CHAR_ID);
    exec(db, "UPDATE p12_betting_ticket SET status='SETTLED' WHERE character_id=" + TARGET_CHAR_ID);
    exec(db, "UPDATE l008_raid_pending_loot SET status='CLAIMED' WHERE character_id=" + TARGET_CHAR_ID);
    exec(db, "UPDATE l007_minigame_tile_escrow SET status='REDEEMED' WHERE character_id=" + TARGET_CHAR_ID);
    assertEscrowSources(db, TARGET_CHAR_ID, List.of(), "全部托管记录流转为终态后应返回空列表");

    require(characterDao.markDeletedById(TARGET_CHAR_ID), "全部托管记录清空/终态后 markDeletedById 应放行");
    require(readDeleteAt(db, TARGET_CHAR_ID) != null, "放行删角后 delete_at 应被写入");
  }

  private static void assertEscrowSources(
      Database db, long characterId, List<String> expected, String label) throws Exception {
    try (Connection conn = db.open()) {
      List<String> actualAll = EscrowGuard.listActiveEscrowSources(conn, characterId);
      List<String> actualNonMail = EscrowGuard.listActiveNonMailEscrowSources(conn, characterId);
      boolean activeAll = EscrowGuard.hasActiveEscrow(conn, characterId);
      boolean activeNonMail = EscrowGuard.hasActiveNonMailEscrow(conn, characterId);
      require(activeAll == !expected.isEmpty(), label + ": hasActiveEscrow=" + activeAll);
      require(activeNonMail == !expected.isEmpty(), label + ": hasActiveNonMailEscrow=" + activeNonMail);
      require(actualAll.equals(expected), label + ": expected=" + expected + " actual=" + actualAll);
      require(
          actualNonMail.equals(expected),
          label + ": nonMail expected=" + expected + " actual=" + actualNonMail);
    }
  }

  private static Database openIsolatedDb(Path dbPath) throws Exception {
    var props = new Properties();
    props.setProperty("singleplayer.rebalance.enabled", "true");
    var db = new Database(dbPath.toString(), SoloBalance.from(props));
    db.applySchema();
    exec(db, "INSERT INTO account(id,login,password_hash) VALUES(" + ACCOUNT_ID + ",'l133_custody','')");
    exec(db,
        "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold,delete_at) "
            + "VALUES(" + TARGET_CHAR_ID + "," + ACCOUNT_ID + ",0,'CustodyHero',1,60,50000,NULL)");
    exec(db,
        "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold,delete_at) "
            + "VALUES(" + SIBLING_CHAR_ID + "," + ACCOUNT_ID + ",1,'CleanHero',1,60,50000,NULL)");
    return db;
  }

  private static void createCustodyTables(Database db) throws Exception {
    exec(db, """
        CREATE TABLE IF NOT EXISTS character_cash_storage(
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
            stack_count INTEGER NOT NULL DEFAULT 1
        )
        """);
    exec(db, """
        CREATE TABLE IF NOT EXISTS p12_betting_ticket(
            ticket_id INTEGER PRIMARY KEY AUTOINCREMENT,
            character_id INTEGER NOT NULL,
            round_id INTEGER NOT NULL,
            option_id INTEGER NOT NULL,
            stake INTEGER NOT NULL CHECK(stake > 0),
            status TEXT NOT NULL,
            updated_at INTEGER NOT NULL
        )
        """);
    try (Connection conn = db.open()) {
      L008PendingLootVault.ensureSchema(conn);
      L007TileRewardEscrow.ensureSchema(conn);
    }
  }

  private static String readDeleteAt(Database db, long characterId) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement("SELECT delete_at FROM game_character WHERE id=?")) {
      ps.setLong(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getString(1) : null;
      }
    }
  }

  private static void exec(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); var st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static void require(boolean ok, String message) {
    if (!ok) {
      throw new AssertionError(message);
    }
  }
}
