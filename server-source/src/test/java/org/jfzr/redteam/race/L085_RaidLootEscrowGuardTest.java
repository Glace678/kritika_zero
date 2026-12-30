// 【模块职责】覆盖 L085_RaidLootEscrowGuard 的边界单测：余数前摊、参数校验、只读免建表与未知道具回滚。
// 【上游入口与下游输出】独立 main 入口在临时 SQLite 库上验证 L085_RaidLootEscrowGuard 契约边界。
// 【线程模型与不变量】无共享全局状态；验证只读查询不建表、异常道具全事务回滚与已锁定成员过滤。
// 【安全修改指南（供人类与轻量 AI 阅读）】扩展新边界场景后与 WorldBossRaidRewardRaceTest 一并执行。
package org.jfzr.redteam.race;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Instant;
import java.util.List;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.data.dao.RewardInventory;
import org.jfzr.pvp.RaidInstanceService;
import org.jfzr.redteam.guards.L085_RaidLootEscrowGuard;
import org.jfzr.redteam.guards.L085_RaidLootEscrowGuard.SettleMode;

public final class L085_RaidLootEscrowGuardTest {
  private static final String WEEK_KEY =
      RaidInstanceService.weekKey(Instant.parse("2026-12-22T12:00:00Z"));

  private L085_RaidLootEscrowGuardTest() {}

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("l085-unit-");
    try {
      P12WaveStateDao dao = new P12WaveStateDao(new Database(dir.resolve("unit.db").toString()));
      testReadOnlyListDoesNotCreateTable(dao);
      seedFixture(dao);
      testParameterValidation(dao);
      testRemainderFrontLoadedConservation(dao);
      testUnknownItemRollsBackWholeTransaction(dao);
      testBlankItemGrantsCurrencyOnly(dao);
      testAlreadyLockedMemberFiltered(dao);
      System.out.println("PASS: L085_RaidLootEscrowGuardTest all unit checks verified");
    } finally {
      deleteTree(dir);
    }
  }

  private static void testReadOnlyListDoesNotCreateTable(P12WaveStateDao dao) throws Exception {
    check(L085_RaidLootEscrowGuard.listPendingLoot(dao, 701).isEmpty(),
        "empty pending list on fresh db");
    check(!tableExists(dao, L085_RaidLootEscrowGuard.PENDING_TABLE),
        "listPendingLoot must not create table on read-only path");
  }

  private static void testParameterValidation(P12WaveStateDao dao) {
    expectReject(() -> L085_RaidLootEscrowGuard.settleRaidClearGuarded(
        null, 1, WEEK_KEY, 100L, 10L, "BossChest", 1, SettleMode.ESCROW_PENDING_LOOT), "null dao");
    expectReject(() -> L085_RaidLootEscrowGuard.settleRaidClearGuarded(
        dao, 0, WEEK_KEY, 100L, 10L, "BossChest", 1, SettleMode.ESCROW_PENDING_LOOT), "zero serial");
    expectReject(() -> L085_RaidLootEscrowGuard.settleRaidClearGuarded(
        dao, 1, "bad-week", 100L, 10L, "BossChest", 1, SettleMode.ESCROW_PENDING_LOOT), "bad week");
    expectReject(() -> L085_RaidLootEscrowGuard.settleRaidClearGuarded(
        dao, 1, WEEK_KEY, -1L, 10L, "BossChest", 1, SettleMode.ESCROW_PENDING_LOOT), "neg gold");
    expectReject(() -> L085_RaidLootEscrowGuard.settleRaidClearGuarded(
        dao, 1, WEEK_KEY, 100L, 10L, "BossChest", 0, SettleMode.ESCROW_PENDING_LOOT), "zero qty");
  }

  private static void testRemainderFrontLoadedConservation(P12WaveStateDao dao) throws Exception {
    int raid = prepareRaid(dao, "REM_RAID", new int[] {701, 702, 703});
    var outcome = L085_RaidLootEscrowGuard.settleRaidClearGuarded(
        dao, raid, WEEK_KEY, 1001L, 101L, "BossChest", 1);
    check(outcome.grants().size() == 3, "3 grants");
    check(outcome.grants().get(0).goldReward() == 334L
        && outcome.grants().get(1).goldReward() == 334L
        && outcome.grants().get(2).goldReward() == 333L,
        "gold remainder front-loaded: 334,334,333");
    check(outcome.grants().get(0).diaReward() == 34L
        && outcome.grants().get(1).diaReward() == 34L
        && outcome.grants().get(2).diaReward() == 33L,
        "dia remainder front-loaded: 34,34,33");
    check(outcome.toRaidClearOutcome().grants().size() == 3, "toRaidClearOutcome conversion");
  }

  private static void testUnknownItemRollsBackWholeTransaction(P12WaveStateDao dao) throws Exception {
    int raid = prepareRaid(dao, "UNK_RAID", new int[] {704});
    boolean threw = false;
    try {
      L085_RaidLootEscrowGuard.settleRaidClearGuarded(
          dao, raid, WEEK_KEY, 500L, 50L, "NoSuchItem", 1, SettleMode.ESCROW_PENDING_LOOT);
    } catch (IllegalArgumentException | IllegalStateException expected) {
      threw = true;
    }
    check(threw, "unknown item must throw and not be escrowed");
    check("IN_PROGRESS".equals(queryRaidState(dao, raid)), "unknown item keeps raid IN_PROGRESS");
    check(!RaidInstanceService.isLockedOut(dao, 704, "UNK_RAID", WEEK_KEY),
        "unknown item rolls back lockout");
    check(queryLong(dao, "SELECT gold + dia FROM game_character WHERE id=704") == 0L,
        "unknown item rolls back wallet");
    check(L085_RaidLootEscrowGuard.listPendingLoot(dao, 704).isEmpty(),
        "unknown item creates no pending loot");
  }

  private static void testBlankItemGrantsCurrencyOnly(P12WaveStateDao dao) throws Exception {
    int raid = prepareRaid(dao, "CUR_RAID", new int[] {705});
    var outcome = L085_RaidLootEscrowGuard.settleRaidClearGuarded(
        dao, raid, WEEK_KEY, 300L, 30L, "", 0, SettleMode.ESCROW_PENDING_LOOT);
    check(outcome.grants().size() == 1 && outcome.escrowedMembers().isEmpty(),
        "currency-only clear succeeds");
    check(queryLong(dao, "SELECT gold FROM game_character WHERE id=705") == 300L
        && queryLong(dao, "SELECT dia FROM game_character WHERE id=705") == 30L,
        "currency-only credited wallet");
    check(L085_RaidLootEscrowGuard.listPendingLoot(dao, 705).isEmpty(),
        "currency-only creates no pending rows");
  }

  private static void testAlreadyLockedMemberFiltered(P12WaveStateDao dao) throws Exception {
    int raidA = prepareRaid(dao, "DUP_RAID", new int[] {706});
    L085_RaidLootEscrowGuard.settleRaidClearGuarded(dao, raidA, WEEK_KEY, 100L, 10L, "BossChest", 1);

    int raidB = prepareRaid(dao, "DUP_RAID", new int[] {707});
    try (Connection conn = dao.database().open();
         PreparedStatement ps = conn.prepareStatement(
             "INSERT INTO raid_member(raid_serial,character_id,account_id,player_name,class_type,"
                 + "level,member_state,damage_dealt,joined_at) VALUES(?,706,706,'P706',1,60,1,1000,1)")) {
      ps.setInt(1, raidB);
      ps.executeUpdate();
    }
    var outcome = L085_RaidLootEscrowGuard.settleRaidClearGuarded(
        dao, raidB, WEEK_KEY, 200L, 20L, "BossChest", 1);
    check(outcome.grants().size() == 1 && outcome.grants().get(0).characterId() == 707,
        "only unlocked member 707 receives loot");
    check(List.of(706).equals(outcome.lockedOutMembers()),
        "already locked member 706 reported in lockedOutMembers");
    try (Connection conn = dao.database().open()) {
      check(RewardInventory.count(conn, 706, "BossChest") == 1L,
          "locked member 706 gets no duplicate item");
    }
  }

  private static int prepareRaid(P12WaveStateDao dao, String region, int[] members) {
    int leader = members[0];
    int raid = RaidInstanceService.createRaid(dao, leader, leader, "P" + leader, region, region, 2);
    for (int i = 1; i < members.length; i++) {
      check(RaidInstanceService.joinRaid(dao, raid, members[i], members[i], "P" + members[i], 1, WEEK_KEY),
          "join " + members[i]);
    }
    check(RaidInstanceService.startRaid(dao, raid, leader, WEEK_KEY), "start " + region);
    check(RaidInstanceService.advancePhase(dao, raid, 100) == 2, "phase 2 " + region);
    for (int id : members) {
      check(RaidInstanceService.recordMemberDamage(dao, raid, id, 500L), "dmg " + id);
    }
    return raid;
  }

  private static void seedFixture(P12WaveStateDao dao) throws Exception {
    try (Connection conn = dao.database().open(); Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE IF NOT EXISTS game_character("
          + "id INTEGER PRIMARY KEY, level INTEGER NOT NULL DEFAULT 60,"
          + " gold INTEGER NOT NULL DEFAULT 0, dia INTEGER NOT NULL DEFAULT 0)");
      st.execute("INSERT OR IGNORE INTO game_character(id, level, gold, dia) VALUES"
          + "(701,60,0,0),(702,60,0,0),(703,60,0,0),(704,60,0,0),(705,60,0,0),(706,60,0,0),(707,60,0,0)");
      st.execute("CREATE TABLE IF NOT EXISTS character_inventory_expansion("
          + "character_id INTEGER PRIMARY KEY, paid_expand_level INTEGER NOT NULL DEFAULT 0)");
      st.execute("CREATE TABLE IF NOT EXISTS InventoryExtendLevelInfo("
          + "ExpandLevel INTEGER, SlotSize INTEGER, CashInventoryNumber INTEGER, src_file TEXT)");
      st.execute("INSERT INTO InventoryExtendLevelInfo VALUES(1, 32, 0, 'GeneralInfo_CN.xml')");
      st.execute("CREATE TABLE IF NOT EXISTS inventory_tab_map("
          + "code TEXT, tab_value INTEGER, scope TEXT)");
      st.execute("INSERT INTO inventory_tab_map VALUES('CONSUME_TAB', 1, 'ROLE')");
      st.execute("CREATE TABLE IF NOT EXISTS ItemInfo("
          + "row_id INTEGER PRIMARY KEY, Id TEXT, InventoryTab TEXT,"
          + " MaxStackCount INTEGER, MaxPossessionLimit INTEGER, Grade TEXT,"
          + " EquipInfo_MaxDurability REAL)");
      st.execute("INSERT OR REPLACE INTO ItemInfo VALUES"
          + "(301,'BossChest','CONSUME_TAB',99,0,'HIGH',0)");
      st.execute("CREATE TABLE IF NOT EXISTS character_inventory("
          + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL,"
          + " slot_key INTEGER NOT NULL, slot_index INTEGER NOT NULL, item_serial INTEGER NOT NULL,"
          + " item_serial_hi INTEGER NOT NULL DEFAULT 0, item_id TEXT NOT NULL,"
          + " item_row_id INTEGER NOT NULL DEFAULT 0, grade TEXT DEFAULT 'LOW',"
          + " durability REAL NOT NULL DEFAULT 0, stack_count INTEGER DEFAULT 1,"
          + " equipped INTEGER DEFAULT 0, tab INTEGER NOT NULL DEFAULT 0, option_choice TEXT)");
    }
  }

  private static boolean tableExists(P12WaveStateDao dao, String table) throws Exception {
    try (Connection conn = dao.database().open();
         PreparedStatement ps = conn.prepareStatement(
             "SELECT 1 FROM sqlite_master WHERE type='table' AND name=? LIMIT 1")) {
      ps.setString(1, table);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static String queryRaidState(P12WaveStateDao dao, int raidSerial) throws Exception {
    try (Connection conn = dao.database().open();
         PreparedStatement ps = conn.prepareStatement(
             "SELECT state FROM raid_instance WHERE raid_serial=?")) {
      ps.setInt(1, raidSerial);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getString(1) : "";
      }
    }
  }

  private static long queryLong(P12WaveStateDao dao, String sql) throws Exception {
    try (Connection conn = dao.database().open();
         Statement st = conn.createStatement();
         ResultSet rs = st.executeQuery(sql)) {
      return rs.next() ? rs.getLong(1) : 0L;
    }
  }

  private static void expectReject(Runnable action, String label) {
    try {
      action.run();
    } catch (BusinessRejectionException expected) {
      return;
    }
    throw new AssertionError("Expected BusinessRejectionException: " + label);
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("Assertion failed: " + message);
    }
  }

  private static void deleteTree(Path dir) throws Exception {
    if (dir == null || !Files.exists(dir)) {
      return;
    }
    try (var stream = Files.walk(dir)) {
      stream.sorted((a, b) -> b.compareTo(a)).forEach(p -> {
        try {
          Files.deleteIfExists(p);
        } catch (Exception ignored) {
          // Best-effort temp cleanup
        }
      });
    }
  }
}
