// 【模块职责】回归验证单人团本 5 参阶段数严格校验与多人团本通关满包托管及幂等补领闭环。
// 【上游入口与下游输出】独立 main 入口验证 SoloRaidDirector.startRun 与 RaidInstanceService.settleCombatClear/claimPendingLoot/listPendingLoot。
// 【线程模型与不变量】临时 SQLite 库单线程顺序验证：只读查询免建表、满包成员锁定与托管原子提交、补领幂等不刷物。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更 SoloRaidDirector 阶段校验或 RaidInstanceService 满包托管后执行本测试。
package org.jfzr.pvp;

import java.nio.charset.StandardCharsets;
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
import org.jfzr.feature.SoloRaidDirector;
import org.jfzr.redteam.guards.L085_RaidLootEscrowGuard;

public final class RaidPhaseAndEscrowRegression {
  private static final String WEEK_KEY =
      RaidInstanceService.weekKey(Instant.parse("2026-12-22T12:00:00Z"));
  private static final String REGION_ID = "RgRd03";
  private static final String BOSS_ITEM = "BossCore";

  private RaidPhaseAndEscrowRegression() {}

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("raid-phase-escrow-");
    try (Database db = new Database(tempDir.resolve("raid.db").toString())) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      verifyReadOnlyListDoesNotCreateTable(dao);
      verifySoloRaidFiveArgStrictPhaseCheck(dao, tempDir);
      seedFixture(dao);
      verifyPartialFullSettleAndIdempotentClaim(dao);
      verifyAllFullSettleAndClaim(dao);
      System.out.println("PASS: RaidPhaseAndEscrowRegression all checks verified");
    } finally {
      deleteTree(tempDir);
    }
  }

  private static void verifyReadOnlyListDoesNotCreateTable(P12WaveStateDao dao) throws Exception {
    check(RaidInstanceService.listPendingLoot(dao, 9001).isEmpty(),
        "listPendingLoot returns empty on fresh db");
    check(!tableExists(dao, L085_RaidLootEscrowGuard.PENDING_TABLE),
        "listPendingLoot must not create escrow table");
  }

  private static void verifySoloRaidFiveArgStrictPhaseCheck(
      P12WaveStateDao dao, Path tempDir) throws Exception {
    Path resRoot = tempDir.resolve("res-solo");
    Path xmlPath = resRoot.resolve("Common/Database/RaidInfo_CN.xml");
    Files.createDirectories(xmlPath.getParent());
    String xml = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>"
        + "<Root><item><key value=\"RgRd03\"/><value><MaxMemberSize value=\"8\"/><Steps>"
        + "<item><key value=\"1\"/><value><ClearLimitSeconds value=\"900\"/>"
        + "<StageInfos><item><key value=\"RgRd03_St01\"/></item></StageInfos></value></item>"
        + "<item><key value=\"2\"/><value><ClearLimitSeconds value=\"900\"/>"
        + "<StageInfos><item><key value=\"RgRd03_St02\"/></item></StageInfos></value></item>"
        + "<item><key value=\"3\"/><value><ClearLimitSeconds value=\"1200\"/>"
        + "<StageInfos><item><key value=\"RgRd03_St03\"/></item></StageInfos></value></item>"
        + "</Steps></value></item></Root>";
    Files.writeString(xmlPath, xml, StandardCharsets.UTF_8);
    SoloRaidDirector.setDefaultResourceRoot(resRoot);
    try {
      expectRejectCode(
          () -> SoloRaidDirector.startRun(dao, 8001L, REGION_ID, 1, WEEK_KEY),
          "solo_raid_phases_mismatch", "5-arg startRun rejects maxPhases < meta.maxPhases()");
      expectRejectCode(
          () -> SoloRaidDirector.startRun(dao, 8001L, REGION_ID, 4, WEEK_KEY),
          "solo_raid_phases_mismatch", "5-arg startRun rejects maxPhases > meta.maxPhases()");
      SoloRaidDirector.RunState state =
          SoloRaidDirector.startRun(dao, 8001L, REGION_ID, 3, WEEK_KEY);
      check("IN_PROGRESS".equals(state.status()) && state.maxPhases() == 3 && state.currentPhase() == 1,
          "5-arg startRun succeeds with exact meta.maxPhases() == 3");
    } finally {
      SoloRaidDirector.setDefaultResourceRoot(null);
    }
  }

  private static void verifyPartialFullSettleAndIdempotentClaim(P12WaveStateDao dao) throws Exception {
    int memberA = 9001;
    int memberB = 9002;
    fillConsumeTab(dao, memberB);
    int raidSerial = prepareTwoMemberRaid(dao, memberA, memberB, "ESCROW_PARTIAL");

    RaidInstanceService.RaidClearOutcome outcome = RaidInstanceService.settleCombatClear(
        dao, raidSerial, WEEK_KEY, 1001L, 101L, BOSS_ITEM);
    check("CLEARED".equals(queryStr(dao,
        "SELECT state FROM raid_instance WHERE raid_serial=" + raidSerial)),
        "partial-full raid state transitions to CLEARED");
    check(outcome.grants().size() == 2
        && List.of(memberB).equals(outcome.inventoryFullMembers()),
        "outcome contains both grants and memberB in inventoryFullMembers");
    check(queryLong(dao, "SELECT gold FROM game_character WHERE id=" + memberA) == 501L
        && queryLong(dao, "SELECT dia FROM game_character WHERE id=" + memberA) == 51L
        && countItem(dao, memberA, BOSS_ITEM) == 1L
        && RaidInstanceService.isLockedOut(dao, memberA, "ESCROW_PARTIAL", WEEK_KEY)
        && RaidInstanceService.listPendingLoot(dao, memberA).isEmpty(),
        "normal memberA receives currency, boss item, weekly lock, and no pending loot");
    check(queryLong(dao, "SELECT gold FROM game_character WHERE id=" + memberB) == 500L
        && queryLong(dao, "SELECT dia FROM game_character WHERE id=" + memberB) == 50L
        && countItem(dao, memberB, BOSS_ITEM) == 0L
        && RaidInstanceService.isLockedOut(dao, memberB, "ESCROW_PARTIAL", WEEK_KEY),
        "full-bag memberB receives currency and weekly lock without boss item in bag");

    var pending = RaidInstanceService.listPendingLoot(dao, memberB);
    check(pending.size() == 1
        && pending.get(0).raidSerial() == raidSerial
        && BOSS_ITEM.equals(pending.get(0).bossItemId())
        && pending.get(0).bossItemQty() == 1
        && L085_RaidLootEscrowGuard.STATUS_PENDING.equals(pending.get(0).status()),
        "memberB has 1 PENDING escrow record");

    boolean threwFull = false;
    try {
      RaidInstanceService.claimPendingLoot(dao, memberB, raidSerial);
    } catch (RewardInventory.Full expected) {
      threwFull = true;
    }
    check(threwFull && RaidInstanceService.listPendingLoot(dao, memberB).size() == 1,
        "claimPendingLoot before bag cleanup throws RewardInventory.Full and keeps PENDING");

    clearBag(dao, memberB);
    var firstClaim = RaidInstanceService.claimPendingLoot(dao, memberB, raidSerial);
    check(firstClaim.claimedCount() == 1 && firstClaim.totalItemQty() == 1
        && countItem(dao, memberB, BOSS_ITEM) == 1L
        && RaidInstanceService.listPendingLoot(dao, memberB).isEmpty()
        && "CLAIMED".equals(queryStr(dao,
            "SELECT status FROM " + L085_RaidLootEscrowGuard.PENDING_TABLE
                + " WHERE raid_serial=" + raidSerial + " AND character_id=" + memberB)),
        "claimPendingLoot after cleanup delivers boss item and marks CLAIMED");

    var secondClaim = RaidInstanceService.claimPendingLoot(dao, memberB, raidSerial);
    check(secondClaim.claimedCount() == 0 && secondClaim.totalItemQty() == 0
        && countItem(dao, memberB, BOSS_ITEM) == 1L,
        "second claimPendingLoot is idempotent with claimedCount == 0");
  }

  private static void verifyAllFullSettleAndClaim(P12WaveStateDao dao) throws Exception {
    int memberC = 9003;
    int memberD = 9004;
    fillConsumeTab(dao, memberC);
    fillConsumeTab(dao, memberD);
    int raidSerial = prepareTwoMemberRaid(dao, memberC, memberD, "ESCROW_ALL_FULL");

    var outcome = RaidInstanceService.settleCombatClear(
        dao, raidSerial, WEEK_KEY, 400L, 40L, BOSS_ITEM);
    check("CLEARED".equals(queryStr(dao,
        "SELECT state FROM raid_instance WHERE raid_serial=" + raidSerial)),
        "all-full raid transitions to CLEARED");
    check(List.of(memberC, memberD).equals(outcome.inventoryFullMembers())
        && RaidInstanceService.isLockedOut(dao, memberC, "ESCROW_ALL_FULL", WEEK_KEY)
        && RaidInstanceService.isLockedOut(dao, memberD, "ESCROW_ALL_FULL", WEEK_KEY),
        "all-full clear escrows and locks both members");
    clearBag(dao, memberC);
    clearBag(dao, memberD);
    check(RaidInstanceService.claimPendingLoot(dao, memberC, raidSerial).claimedCount() == 1
        && RaidInstanceService.claimPendingLoot(dao, memberD, raidSerial).claimedCount() == 1
        && countItem(dao, memberC, BOSS_ITEM) == 1L
        && countItem(dao, memberD, BOSS_ITEM) == 1L,
        "both all-full members claim escrowed boss item after cleanup");
  }

  private static int prepareTwoMemberRaid(
      P12WaveStateDao dao, int leaderId, int mateId, String region) {
    int raid = RaidInstanceService.createRaid(
        dao, leaderId, leaderId, "P" + leaderId, region, region, 2);
    check(RaidInstanceService.joinRaid(dao, raid, mateId, mateId, "P" + mateId, 1, WEEK_KEY),
        "mate joined " + region);
    check(RaidInstanceService.startRaid(dao, raid, leaderId, WEEK_KEY), "started " + region);
    check(RaidInstanceService.advancePhase(dao, raid, 100) == 2, "phase 2 " + region);
    check(RaidInstanceService.recordCombatDamage(dao, raid, leaderId, 5000L), "leader dmg");
    check(RaidInstanceService.recordCombatDamage(dao, raid, mateId, 4000L), "mate dmg");
    return raid;
  }

  private static void seedFixture(P12WaveStateDao dao) throws Exception {
    try (Connection conn = dao.database().open(); Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE IF NOT EXISTS game_character("
          + "id INTEGER PRIMARY KEY, level INTEGER NOT NULL DEFAULT 60,"
          + " gold INTEGER NOT NULL DEFAULT 0, dia INTEGER NOT NULL DEFAULT 0)");
      st.execute("INSERT OR IGNORE INTO game_character(id, level, gold, dia) VALUES"
          + "(9001,60,0,0),(9002,60,0,0),(9003,60,0,0),(9004,60,0,0)");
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
          + "(301,'BossCore','CONSUME_TAB',99,0,'HIGH',0)");
      st.execute("CREATE TABLE IF NOT EXISTS character_inventory("
          + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL,"
          + " slot_key INTEGER NOT NULL, slot_index INTEGER NOT NULL, item_serial INTEGER NOT NULL,"
          + " item_serial_hi INTEGER NOT NULL DEFAULT 0, item_id TEXT NOT NULL,"
          + " item_row_id INTEGER NOT NULL DEFAULT 0, grade TEXT DEFAULT 'LOW',"
          + " durability REAL NOT NULL DEFAULT 0, stack_count INTEGER DEFAULT 1,"
          + " equipped INTEGER DEFAULT 0, tab INTEGER NOT NULL DEFAULT 0, option_choice TEXT)");
    }
  }

  private static void fillConsumeTab(P12WaveStateDao dao, int characterId) throws Exception {
    try (Connection conn = dao.database().open();
         PreparedStatement ps = conn.prepareStatement(
             "INSERT INTO character_inventory(character_id, slot_key, slot_index, item_serial,"
                 + " item_id, stack_count, equipped, tab) VALUES(?,?,?,?,?,1,0,1)")) {
      for (int slot = 0; slot < 32; slot++) {
        ps.setInt(1, characterId);
        ps.setInt(2, slot);
        ps.setInt(3, slot);
        ps.setLong(4, 1_000_000L + characterId * 100L + slot);
        ps.setString(5, "Filler_" + slot);
        ps.executeUpdate();
      }
    }
  }

  private static void clearBag(P12WaveStateDao dao, int characterId) throws Exception {
    try (Connection conn = dao.database().open();
         PreparedStatement ps = conn.prepareStatement(
             "DELETE FROM character_inventory WHERE character_id=?")) {
      ps.setInt(1, characterId);
      ps.executeUpdate();
    }
  }

  private static long countItem(P12WaveStateDao dao, int characterId, String itemId) throws Exception {
    try (Connection conn = dao.database().open()) {
      return RewardInventory.count(conn, characterId, itemId);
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

  private static long queryLong(P12WaveStateDao dao, String sql) throws Exception {
    try (Connection conn = dao.database().open();
         Statement st = conn.createStatement();
         ResultSet rs = st.executeQuery(sql)) {
      return rs.next() ? rs.getLong(1) : 0L;
    }
  }

  private static String queryStr(P12WaveStateDao dao, String sql) throws Exception {
    try (Connection conn = dao.database().open();
         Statement st = conn.createStatement();
         ResultSet rs = st.executeQuery(sql)) {
      return rs.next() ? rs.getString(1) : "";
    }
  }

  private static void expectRejectCode(Runnable action, String code, String label) {
    try {
      action.run();
    } catch (BusinessRejectionException expected) {
      check(code.equals(expected.getMessage()),
          label + " expected=" + code + " actual=" + expected.getMessage());
      return;
    }
    throw new AssertionError("Expected BusinessRejectionException(" + code + "): " + label);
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
