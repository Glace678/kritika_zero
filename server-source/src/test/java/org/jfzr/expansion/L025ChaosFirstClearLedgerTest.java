// 【模块职责】验证 L025ChaosFirstClearLedger 并发防双领、跨难度隔离、未通关拒绝、满包/缺配置回滚、跳领位图与重启持久化。
// 【上游入口与下游输出】独立 main 测试入口；使用隔离临时 SQLite 库驱动 L025ChaosFirstClearLedger 全部公开契约。
// 【线程模型与不变量】8 线程 CyclicBarrier 同步压测同一主键，退出前关闭数据库连接并清理临时目录。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更 L025ChaosFirstClearLedger 或 L025RewardGrantHelper 后运行本测试。

package org.jfzr.expansion;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.expansion.l025.L025ChaosFirstClearLedger;
import org.jfzr.expansion.l025.L025ChaosFirstClearLedger.ClaimResult;
import org.jfzr.expansion.l025.L025ChaosFirstClearLedger.ClaimStatus;
import org.jfzr.expansion.l025.L025ChaosFirstClearLedger.SectorProjection;
import org.jfzr.feature.StageRankingStore;

public final class L025ChaosFirstClearLedgerTest {
  private static int assertions = 0;

  private L025ChaosFirstClearLedgerTest() {}

  private static void check(boolean condition, String label) {
    if (!condition) {
      throw new AssertionError("断言失败: " + label);
    }
    assertions++;
  }

  private static void seedSchema(Database db) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE game_character("
              + "id INTEGER PRIMARY KEY, account_id INT, level INT NOT NULL, exp INTEGER NOT NULL DEFAULT 0)");
      st.execute(
          "CREATE TABLE character_inventory_expansion(character_id INT, paid_expand_level INT)");
      st.execute(
          "CREATE TABLE InventoryExtendLevelInfo("
              + "ExpandLevel INT, SlotSize INT, CashInventoryNumber INT, src_file TEXT)");
      st.execute("CREATE TABLE inventory_tab_map(code TEXT, tab_value INT, scope TEXT)");
      st.execute(
          "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, InventoryTab TEXT, "
              + "MaxStackCount INT, MaxPossessionLimit INT, Grade TEXT, EquipInfo_MaxDurability REAL)");
      st.execute(
          "CREATE TABLE character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INT, "
              + "slot_key INT, slot_index INT, item_serial INT, item_serial_hi INT, item_id TEXT, "
              + "item_row_id INT, grade TEXT, durability REAL, stack_count INT, equipped INT, tab INT, "
              + "option_choice TEXT, UNIQUE(character_id, tab, slot_index))");
      st.execute(
          "CREATE TABLE character_exp_curve(level INTEGER PRIMARY KEY, required_exp INTEGER NOT NULL)");
      st.execute("CREATE TABLE gameplay_setting(key TEXT PRIMARY KEY, value TEXT NOT NULL)");

      st.execute("INSERT INTO gameplay_setting VALUES('progression.max_level', '70')");
      st.execute("INSERT INTO character_exp_curve VALUES(10, 1000), (11, 1500), (12, 2000)");
      st.execute("INSERT INTO InventoryExtendLevelInfo VALUES(1, 32, 0, 'GeneralInfo_CN.xml')");
      st.execute("INSERT INTO inventory_tab_map VALUES('CONSUME_TAB', 1, 'ROLE')");
      st.execute(
          "INSERT INTO ItemInfo VALUES(201, 'Chaos_FirstClearBox', 'CONSUME_TAB', 99, 0, 'HIGH', 0.0)");
      st.execute(
          "INSERT INTO ItemInfo VALUES(202, 'Chaos_CappedRelic', 'CONSUME_TAB', 99, 2, 'RARE', 0.0)");
      st.execute(
          "INSERT INTO ItemInfo VALUES(203, 'Chaos_SingleSlotStone', 'CONSUME_TAB', 1, 0, 'MIDDLE', 0.0)");
      st.execute("INSERT INTO game_character VALUES(701, 701, 10, 500)");
      st.execute("INSERT INTO game_character VALUES(702, 702, 10, 0)");
    }
  }

  private static long queryLong(Database db, String sql, Object... args) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : -1L;
      }
    }
  }

  private static void verifyReadOnlyEmptyProjection(Database db, P12WaveStateDao dao)
      throws Exception {
    SectorProjection empty =
        L025ChaosFirstClearLedger.projectArenaAndTowerSectorState(dao, 701, 4);
    check(empty.clearedFloor() == 0, "空库只读投影 clearedFloor=0");
    check(empty.contiguousClaimedFloor() == 0, "空库只读投影 contiguousClaimedFloor=0");
    check(empty.claimedBitmapLow64() == 0L, "空库只读投影 bitmap=0");
    check(empty.claimedFloors().isEmpty(), "空库只读投影 claimedFloors 为空");
    check(
        queryLong(
                db,
                "SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name='l025_chaos_first_clear_claim'")
            == 0L,
        "只读投影不会在空库建表");
  }

  private static void verifyEightThreadConcurrentClaim(Database db, P12WaveStateDao dao)
      throws Exception {
    int charId = 701;
    int difficulty = 109;
    int floor = 5;
    check(
        L025ChaosFirstClearLedger.recordClearedFloor(dao, charId, difficulty, 5),
        "记录难度 109 通关第 5 层");

    int threads = 8;
    CyclicBarrier barrier = new CyclicBarrier(threads);
    ExecutorService pool = Executors.newFixedThreadPool(threads);
    try {
      List<Future<ClaimResult>> futures = new ArrayList<>();
      for (int i = 0; i < threads; i++) {
        futures.add(
            pool.submit(
                () -> {
                  barrier.await(5, TimeUnit.SECONDS);
                  return L025ChaosFirstClearLedger.claimFirstClearAtomic(
                      dao,
                      charId,
                      difficulty,
                      floor,
                      "chaos_d109_f5",
                      "Chaos_FirstClearBox",
                      3,
                      300L);
                }));
      }
      int wins = 0;
      int duplicates = 0;
      for (Future<ClaimResult> future : futures) {
        ClaimResult result = future.get(10, TimeUnit.SECONDS);
        if (result.granted()) {
          wins++;
          check(result.status() == ClaimStatus.GRANTED, "胜出线程状态为 GRANTED");
        } else {
          check(result.status() == ClaimStatus.ALREADY_CLAIMED, "败北线程状态为 ALREADY_CLAIMED");
          duplicates++;
        }
      }
      check(wins == 1 && duplicates == 7, "8 线程并发压测精确 1 胜 7 败");
    } finally {
      pool.shutdownNow();
      pool.awaitTermination(5, TimeUnit.SECONDS);
    }

    check(
        queryLong(
                db,
                "SELECT COUNT(*) FROM l025_chaos_first_clear_claim WHERE character_id=? AND difficulty=? AND floor=?",
                charId,
                difficulty,
                floor)
            == 1L,
        "并发压测后账本精确 1 条记录");
    check(
        queryLong(
                db,
                "SELECT COALESCE(SUM(stack_count), 0) FROM character_inventory WHERE character_id=? AND item_id=?",
                charId,
                "Chaos_FirstClearBox")
            == 3L,
        "并发压测后背包物品精确发放 1 次（3 个）");
    check(
        queryLong(db, "SELECT exp FROM game_character WHERE id=?", charId) == 800L,
        "并发压测后角色经验精确增加 1 次（500 + 300 = 800）");
  }

  private static void verifyCrossDifficultyAndArenaIsolation(Database db, P12WaveStateDao dao)
      throws Exception {
    int charId = 701;
    // 写入竞技场 BOARD_ARENA 20 层通关，验证无法解锁混沌之塔
    StageRankingStore.recordArenaClear(
        dao, charId, "Hero701", 1, 70, 20, 2000, 45_000L, 12_000L, false);
    ClaimResult arenaCrossAttempt =
        L025ChaosFirstClearLedger.claimFirstClearAtomic(
            dao, charId, 4, 1, "chaos_d4_f1", "Chaos_FirstClearBox", 1, 100L);
    check(
        !arenaCrossAttempt.granted() && arenaCrossAttempt.status() == ClaimStatus.FLOOR_NOT_CLEARED,
        "竞技场 20 层进度不能解锁混沌之塔难度 4");

    // 非法难度拒绝
    ClaimResult invalidDiff =
        L025ChaosFirstClearLedger.claimFirstClearAtomic(
            dao, charId, 99, 1, "chaos_d99_f1", "Chaos_FirstClearBox", 1, 100L);
    check(
        !invalidDiff.granted() && invalidDiff.status() == ClaimStatus.INVALID_DIFFICULTY,
        "非法难度 99 被拒绝");

    // 难度 4 通关 3 层，未通关第 4 层拒绝
    check(L025ChaosFirstClearLedger.recordClearedFloor(dao, charId, 4, 3), "记录难度 4 通关 3 层");
    ClaimResult uncleared =
        L025ChaosFirstClearLedger.claimFirstClearAtomic(
            dao, charId, 4, 4, "chaos_d4_f4", "Chaos_FirstClearBox", 1, 100L);
    check(
        !uncleared.granted() && uncleared.status() == ClaimStatus.FLOOR_NOT_CLEARED,
        "未通关第 4 层被拒绝");

    // 难度 4 领第 3 层成功，不影响难度 1009
    ClaimResult d4Floor3 =
        L025ChaosFirstClearLedger.claimFirstClearAtomic(
            dao, charId, 4, 3, "chaos_d4_f3", "Chaos_FirstClearBox", 2, 100L);
    check(d4Floor3.granted(), "难度 4 第 3 层领取成功");

    ClaimResult d1009Blocked =
        L025ChaosFirstClearLedger.claimFirstClearAtomic(
            dao, charId, 1009, 3, "chaos_d1009_f3", "Chaos_FirstClearBox", 2, 100L);
    check(
        !d1009Blocked.granted() && d1009Blocked.status() == ClaimStatus.FLOOR_NOT_CLEARED,
        "难度 4 进度不影响难度 1009");

    check(L025ChaosFirstClearLedger.recordClearedFloor(dao, charId, 1009, 3), "记录难度 1009 通关 3 层");
    ClaimResult d1009Floor3 =
        L025ChaosFirstClearLedger.claimFirstClearAtomic(
            dao, charId, 1009, 3, "chaos_d1009_f3", "Chaos_FirstClearBox", 2, 100L);
    check(d1009Floor3.granted(), "难度 1009 第 3 层独立领取成功");

    // 难度 109 已领第 5 层，再领第 3 层同样独立成功
    ClaimResult d109Floor3 =
        L025ChaosFirstClearLedger.claimFirstClearAtomic(
            dao, charId, 109, 3, "chaos_d109_f3", "Chaos_FirstClearBox", 1, 50L);
    check(d109Floor3.granted(), "难度 109 跳领第 5 层后补领第 3 层成功");
  }

  private static void verifyFullBagAndMissingConfigRollback(Database db, P12WaveStateDao dao)
      throws Exception {
    int charId = 702;
    check(L025ChaosFirstClearLedger.recordClearedFloor(dao, charId, 4, 6), "角色 702 难度 4 通关 6 层");

    // 1. 缺失 ItemInfo 配置 -> 整事务回滚，不留脏记录
    ClaimResult missingItem =
        L025ChaosFirstClearLedger.claimFirstClearAtomic(
            dao, charId, 4, 1, "chaos_missing", "NonExistent_Fake_Item", 1, 250L);
    check(
        !missingItem.granted() && missingItem.status() == ClaimStatus.REWARD_MISSING,
        "缺失 ItemInfo 物品被拒绝");
    check(
        queryLong(
                db,
                "SELECT COUNT(*) FROM l025_chaos_first_clear_claim WHERE character_id=? AND difficulty=4 AND floor=1",
                charId)
            == 0L,
        "缺失 ItemInfo 回滚后无脏领奖记录");
    check(
        queryLong(db, "SELECT exp FROM game_character WHERE id=?", charId) == 0L,
        "缺失 ItemInfo 回滚后经验无副作用");

    // 2. 超持有上限 -> 满包/上限回滚
    ClaimResult overCap =
        L025ChaosFirstClearLedger.claimFirstClearAtomic(
            dao, charId, 4, 2, "chaos_overcap", "Chaos_CappedRelic", 3, 250L);
    check(
        !overCap.granted() && overCap.status() == ClaimStatus.INVENTORY_FULL,
        "超持有上限返回 INVENTORY_FULL");
    check(
        queryLong(
                db,
                "SELECT COUNT(*) FROM l025_chaos_first_clear_claim WHERE character_id=? AND difficulty=4 AND floor=2",
                charId)
            == 0L,
        "超持有上限回滚后无脏领奖记录");

    // 3. 填满全部 32 个背包槽位 -> 真实满包回滚
    fillConsumeTab(db, charId, 32);
    ClaimResult bagFull =
        L025ChaosFirstClearLedger.claimFirstClearAtomic(
            dao, charId, 4, 2, "chaos_bagfull", "Chaos_FirstClearBox", 1, 250L);
    check(
        !bagFull.granted() && bagFull.status() == ClaimStatus.INVENTORY_FULL,
        "背包槽位全满返回 INVENTORY_FULL");
    check(
        queryLong(
                db,
                "SELECT COUNT(*) FROM l025_chaos_first_clear_claim WHERE character_id=? AND difficulty=4 AND floor=2",
                charId)
            == 0L,
        "满包回滚后不留脏领奖记录");
    check(
        queryLong(db, "SELECT exp FROM game_character WHERE id=?", charId) == 0L,
        "满包回滚后经验未入账");

    // 清理背包后可正常领取第 2 层
    clearConsumeTab(db, charId);
    ClaimResult retryOk =
        L025ChaosFirstClearLedger.claimFirstClearAtomic(
            dao, charId, 4, 2, "chaos_bagfull", "Chaos_FirstClearBox", 1, 250L);
    check(retryOk.granted(), "清理背包空位后重试第 2 层成功");
    check(
        queryLong(db, "SELECT exp FROM game_character WHERE id=?", charId) == 250L,
        "重试成功后经验正确入账 250");
  }

  private static void verifySkipClaimBitmapAndProjection(P12WaveStateDao dao) {
    int charId = 701;
    // 难度 109 已领 {3, 5}，校验跳领语义不误标 1~4 为已领
    SectorProjection skipped =
        L025ChaosFirstClearLedger.projectArenaAndTowerSectorState(dao, charId, 109);
    check(skipped.clearedFloor() == 5, "难度 109 通关层=5");
    check(skipped.contiguousClaimedFloor() == 0, "跳领 {3,5} 时连续已领层=0");
    check(skipped.maxClaimedFloor() == 5, "跳领 {3,5} 时最大已领层=5");
    long expectedMask35 = (1L << 2) | (1L << 4);
    check(skipped.claimedBitmapLow64() == expectedMask35, "跳领 {3,5} 位图精确等于 0b10100");
    check(skipped.claimedFloors().equals(Set.of(3, 5)), "已领集合精确为 {3, 5}");

    Map<String, Object> snapshot = skipped.loginSnapshotOverrides();
    check(Long.valueOf(0L).equals(snapshot.get("OneTimeRewardSector")), "登录快照 OneTimeRewardSector=0");
    check(
        Long.valueOf(expectedMask35).equals(snapshot.get("ClaimedFloorBitmap")),
        "登录快照 ClaimedFloorBitmap 匹配");

    // 补领 1 层与 2 层后，连续边界推进到 3（仍未领 4 层）
    check(
        L025ChaosFirstClearLedger.claimFirstClearAtomic(
                dao, charId, 109, 1, "chaos_d109_f1", "Chaos_FirstClearBox", 1, 50L)
            .granted(),
        "补领难度 109 第 1 层成功");
    check(
        L025ChaosFirstClearLedger.claimFirstClearAtomic(
                dao, charId, 109, 2, "chaos_d109_f2", "Chaos_FirstClearBox", 1, 50L)
            .granted(),
        "补领难度 109 第 2 层成功");

    SectorProjection afterBackfill =
        L025ChaosFirstClearLedger.projectArenaAndTowerSectorState(dao, charId, 109);
    long expectedMask1235 = (1L << 0) | (1L << 1) | (1L << 2) | (1L << 4);
    check(afterBackfill.contiguousClaimedFloor() == 3, "补领 1、2 层后连续已领边界推进为 3");
    check(afterBackfill.claimedBitmapLow64() == expectedMask1235, "补领后位图精确等于 0b10111");
    check(
        Long.valueOf(3L).equals(afterBackfill.toArenaStageSpecificInfoMap().get("OneTimeRewardSector")),
        "ArenaStageSpecificInfo.OneTimeRewardSector 精确等于 3");
  }

  private static void verifyPersistenceAfterReopen(Path dbFile) throws Exception {
    try (Database reopened = new Database(dbFile.toString())) {
      P12WaveStateDao dao = new P12WaveStateDao(reopened);
      SectorProjection d109 =
          L025ChaosFirstClearLedger.projectArenaAndTowerSectorState(dao, 701, 109);
      long expectedMask1235 = (1L << 0) | (1L << 1) | (1L << 2) | (1L << 4);
      check(d109.clearedFloor() == 5, "重开库后难度 109 clearedFloor=5");
      check(d109.contiguousClaimedFloor() == 3, "重开库后难度 109 contiguousClaimedFloor=3");
      check(d109.claimedBitmapLow64() == expectedMask1235, "重开库后难度 109 位图完全一致");
      check(d109.claimedFloors().equals(Set.of(1, 2, 3, 5)), "重开库后已领集合完全一致");

      // 重开库后再次重放已领层仍被拒绝
      ClaimResult replayAfterReopen =
          L025ChaosFirstClearLedger.claimFirstClearAtomic(
              dao, 701, 109, 5, "chaos_d109_f5", "Chaos_FirstClearBox", 3, 300L);
      check(
          !replayAfterReopen.granted() && replayAfterReopen.status() == ClaimStatus.ALREADY_CLAIMED,
          "重开库后重放已领第 5 层仍被拒绝");

      // 重开库后未领的第 4 层仍可补领，连续边界跃迁到 5
      ClaimResult claimFloor4 =
          L025ChaosFirstClearLedger.claimFirstClearAtomic(
              dao, 701, 109, 4, "chaos_d109_f4", "Chaos_FirstClearBox", 1, 50L);
      check(claimFloor4.granted(), "重开库后补领未领的第 4 层成功");
      SectorProjection full5 =
          L025ChaosFirstClearLedger.projectArenaAndTowerSectorState(dao, 701, 109);
      check(full5.contiguousClaimedFloor() == 5, "补领第 4 层后连续边界跃迁为 5");
      check(full5.claimedBitmapLow64() == 0b11111L, "全领 1~5 层位图等于 0b11111");
    }
  }

  private static void fillConsumeTab(Database db, int charId, int slots) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "INSERT INTO character_inventory "
                    + "(character_id, slot_key, slot_index, item_serial, item_serial_hi, item_id, "
                    + "item_row_id, grade, durability, stack_count, equipped, tab, option_choice) "
                    + "VALUES (?, ?, ?, ?, 0, 'Chaos_SingleSlotStone', 203, 'MIDDLE', 0.0, 1, 0, 1, '')")) {
      for (int i = 0; i < slots; i++) {
        ps.setInt(1, charId);
        ps.setInt(2, 1000 + i);
        ps.setInt(3, i);
        ps.setInt(4, 90000 + i);
        ps.executeUpdate();
      }
    }
  }

  private static void clearConsumeTab(Database db, int charId) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "DELETE FROM character_inventory WHERE character_id = ? AND tab = 1")) {
      ps.setInt(1, charId);
      ps.executeUpdate();
    }
  }

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l025-chaos-first-clear-");
    Path dbFile = tempDir.resolve("l025_test.db");
    try {
      try (Database db = new Database(dbFile.toString())) {
        seedSchema(db);
        P12WaveStateDao dao = new P12WaveStateDao(db);
        verifyReadOnlyEmptyProjection(db, dao);
        verifyEightThreadConcurrentClaim(db, dao);
        verifyCrossDifficultyAndArenaIsolation(db, dao);
        verifyFullBagAndMissingConfigRollback(db, dao);
        verifySkipClaimBitmapAndProjection(dao);
      }
      verifyPersistenceAfterReopen(dbFile);
      System.out.println("PASS: L025ChaosFirstClearLedgerTest (" + assertions + " assertions)");
    } finally {
      try (var stream = Files.walk(tempDir)) {
        stream.sorted((a, b) -> b.compareTo(a)).forEach(p -> p.toFile().delete());
      }
    }
  }
}
