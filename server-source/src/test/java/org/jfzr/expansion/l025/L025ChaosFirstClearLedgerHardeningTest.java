// 【模块职责】回归验证 L025 首通账本经验失败回滚、20 层上限、极简路径 32 位经验上界与幂等、以及 NeedNewArenaInfo 类型统一。
// 【上游入口与下游输出】独立 main 测试入口；使用隔离临时 SQLite 库验证 L025ChaosFirstClearLedger 与 L025RewardGrantHelper 边界契约。
// 【线程模型与不变量】单线程按隔离库逐项验证，退出前关闭全部数据库连接并清理临时目录。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更 L025ChaosFirstClearLedger 或 L025RewardGrantHelper 后与 L025ChaosFirstClearLedgerTest 一同运行。

package org.jfzr.expansion.l025;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Map;
import java.util.Set;
import org.jfzr.data.Database;
import org.jfzr.data.dao.CharacterProgressionDao;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.expansion.l025.L025ChaosFirstClearLedger.ClaimResult;
import org.jfzr.expansion.l025.L025ChaosFirstClearLedger.ClaimStatus;
import org.jfzr.expansion.l025.L025ChaosFirstClearLedger.SectorProjection;

public final class L025ChaosFirstClearLedgerHardeningTest {
  private static int assertions = 0;

  private L025ChaosFirstClearLedgerHardeningTest() {}

  private static void check(boolean condition, String label) {
    if (!condition) {
      throw new AssertionError("断言失败: " + label);
    }
    assertions++;
  }

  private static void seedInventorySchema(Statement st) throws Exception {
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
    st.execute("INSERT INTO InventoryExtendLevelInfo VALUES(1, 32, 0, 'GeneralInfo_CN.xml')");
    st.execute("INSERT INTO inventory_tab_map VALUES('CONSUME_TAB', 1, 'ROLE')");
    st.execute(
        "INSERT INTO ItemInfo VALUES(201, 'Chaos_FirstClearBox', 'CONSUME_TAB', 99, 0, 'HIGH', 0.0)");
  }

  private static void seedMinimalSchema(Database db, boolean withExpColumn) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      if (withExpColumn) {
        st.execute(
            "CREATE TABLE game_character("
                + "id INTEGER PRIMARY KEY, account_id INT, level INT NOT NULL, exp INTEGER NOT NULL DEFAULT 0)");
        st.execute("INSERT INTO game_character VALUES(701, 701, 10, 500)");
        st.execute(
            "INSERT INTO game_character VALUES(702, 702, 10, " + (Integer.MAX_VALUE - 10) + ")");
      } else {
        st.execute(
            "CREATE TABLE game_character(id INTEGER PRIMARY KEY, account_id INT, level INT NOT NULL)");
        st.execute("INSERT INTO game_character VALUES(701, 701, 10)");
      }
      seedInventorySchema(st);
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

  private static void execSql(Database db, String sql, Object... args) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      ps.executeUpdate();
    }
  }

  private static void verifyMissingCharacterRollback(Database db, P12WaveStateDao dao)
      throws Exception {
    int missingCharId = 9999;
    check(
        L025ChaosFirstClearLedger.recordClearedFloor(dao, missingCharId, 4, 5),
        "缺失角色行记录第 5 层通关");
    ClaimResult res =
        L025ChaosFirstClearLedger.claimFirstClearAtomic(
            dao, missingCharId, 4, 5, "chaos_missing_char", "Chaos_FirstClearBox", 1, 50_000L);
    check(!res.granted(), "缺失角色行领奖 granted=false");
    check(res.status() == ClaimStatus.EXP_GRANT_FAILED, "缺失角色行返回 EXP_GRANT_FAILED");
    check(res.expGranted() == 0L, "缺失角色行返回 expGranted=0");
    check(res.progressionChange() == null, "缺失角色行 progressionChange=null");
    check(
        queryLong(
                db,
                "SELECT COUNT(*) FROM l025_chaos_first_clear_claim WHERE character_id=?",
                missingCharId)
            == 0L,
        "缺失角色行回滚后账本无残留记录");
    check(
        queryLong(
                db,
                "SELECT COUNT(*) FROM character_inventory WHERE character_id=?",
                missingCharId)
            == 0L,
        "缺失角色行回滚后背包无残留物品");

    execSql(db, "INSERT INTO game_character VALUES(?, ?, 10, 0)", missingCharId, missingCharId);
    ClaimResult retry =
        L025ChaosFirstClearLedger.claimFirstClearAtomic(
            dao, missingCharId, 4, 5, "chaos_missing_char", "Chaos_FirstClearBox", 1, 50_000L);
    check(retry.granted() && retry.status() == ClaimStatus.GRANTED, "补齐角色行后重试领奖成功");
    check(retry.expGranted() == 50_000L, "重试成功后返回真实到账经验 50000");
    check(
        queryLong(db, "SELECT exp FROM game_character WHERE id=?", missingCharId) == 50_000L,
        "重试成功后角色经验正确入账 50000");
  }

  private static void verifyMissingExpColumnRollback(Path tempDir) throws Exception {
    Path noExpDbFile = tempDir.resolve("l025_no_exp_col.db");
    try (Database db = new Database(noExpDbFile.toString())) {
      seedMinimalSchema(db, false);
      P12WaveStateDao dao = new P12WaveStateDao(db);
      check(L025ChaosFirstClearLedger.recordClearedFloor(dao, 701, 4, 3), "无 exp 列库记录通关 3 层");

      ClaimResult withExp =
          L025ChaosFirstClearLedger.claimFirstClearAtomic(
              dao, 701, 4, 1, "chaos_no_exp_col", "Chaos_FirstClearBox", 1, 1000L);
      check(!withExp.granted(), "无 exp 列带经验领奖 granted=false");
      check(withExp.status() == ClaimStatus.EXP_GRANT_FAILED, "无 exp 列返回 EXP_GRANT_FAILED");
      check(withExp.expGranted() == 0L, "无 exp 列返回 expGranted=0");
      check(
          queryLong(db, "SELECT COUNT(*) FROM l025_chaos_first_clear_claim WHERE character_id=701")
              == 0L,
          "无 exp 列回滚后无核销记录");
      check(
          queryLong(db, "SELECT COUNT(*) FROM character_inventory WHERE character_id=701") == 0L,
          "无 exp 列回滚后无道具残留");

      ClaimResult pureItem =
          L025ChaosFirstClearLedger.claimFirstClearAtomic(
              dao, 701, 4, 2, "chaos_pure_item", "Chaos_FirstClearBox", 2, 0L);
      check(pureItem.granted() && pureItem.status() == ClaimStatus.GRANTED, "纯道具奖励在无 exp 列库正常发放");
      check(pureItem.expGranted() == 0L && pureItem.progressionChange() == null, "纯道具奖励经验为 0");
      check(
          queryLong(
                  db,
                  "SELECT COALESCE(SUM(stack_count), 0) FROM character_inventory WHERE character_id=701")
              == 2L,
          "纯道具奖励背包精确到账 2 个");
    }
  }

  private static void verifyMaxFloorAndBitmap(Database db, P12WaveStateDao dao) throws Exception {
    check(L025ChaosFirstClearLedger.MAX_FLOOR == 20, "MAX_FLOOR 精确等于 20");
    check(!L025ChaosFirstClearLedger.recordClearedFloor(dao, 701, 4, 21), "21 层通关上报被拒绝");
    check(!L025ChaosFirstClearLedger.recordClearedFloor(dao, 701, 4, 70), "70 层通关上报被拒绝");
    try (Connection conn = db.open()) {
      L025ChaosFirstClearLedger.recordClearedFloorInTx(conn, 701, 1009, 21, 1000L);
    }
    check(
        queryLong(
                db,
                "SELECT COUNT(*) FROM l025_chaos_difficulty_progress WHERE character_id=701 AND difficulty=1009")
            == 0L,
        "recordClearedFloorInTx 对 21 层不写入");

    ClaimResult claim21 =
        L025ChaosFirstClearLedger.claimFirstClearAtomic(
            dao, 701, 4, 21, "chaos_f21", "Chaos_FirstClearBox", 1, 100L);
    check(
        !claim21.granted() && claim21.status() == ClaimStatus.INVALID_ARGUMENT,
        "领取第 21 层返回 INVALID_ARGUMENT");

    check(L025ChaosFirstClearLedger.recordClearedFloor(dao, 701, 4, 20), "记录难度 4 通关第 20 层");
    ClaimResult claim20 =
        L025ChaosFirstClearLedger.claimFirstClearAtomic(
            dao, 701, 4, 20, "chaos_f20", "Chaos_FirstClearBox", 1, 100L);
    check(claim20.granted() && claim20.status() == ClaimStatus.GRANTED, "领取第 20 层成功");
    SectorProjection proj20 =
        L025ChaosFirstClearLedger.projectArenaAndTowerSectorState(dao, 701, 4);
    check((proj20.claimedBitmapLow64() & (1L << 19)) != 0L, "第 20 层位图 1L << 19 精确置位");
    check(
        Long.bitCount(proj20.claimedBitmapLow64()) == proj20.claimedFloors().size(),
        "位图置位数与 claimedFloors 集合大小完全相等");

    // 历史库越界脏数据只读防御过滤
    execSql(
        db,
        "UPDATE l025_chaos_difficulty_progress SET cleared_floor = 70 WHERE character_id=701 AND difficulty=4");
    execSql(
        db,
        "INSERT INTO l025_chaos_first_clear_claim VALUES(701, 4, 70, 'legacy_dirty', 12345)");
    SectorProjection filtered =
        L025ChaosFirstClearLedger.projectArenaAndTowerSectorState(dao, 701, 4);
    check(filtered.clearedFloor() == 20, "只读投影将脏 cleared_floor=70 收敛至 20");
    check(filtered.claimedFloors().equals(Set.of(20)), "只读投影过滤掉越界脏层 70");
    check(filtered.claimedBitmapLow64() == (1L << 19), "过滤后位图与 claimedFloors 精确一致");
  }

  private static void verifyExpBoundsAndMinimalIdempotency(Database db, P12WaveStateDao dao)
      throws Exception {
    check(L025ChaosFirstClearLedger.recordClearedFloor(dao, 702, 4, 10), "角色 702 通关 10 层");

    // 1. 单次发放超过 uint32 上界 (0x1_0000_0000L)
    ClaimResult overUint32 =
        L025ChaosFirstClearLedger.claimFirstClearAtomic(
            dao, 702, 4, 1, "chaos_over_u32", "Chaos_FirstClearBox", 1, 0x1_0000_0000L);
    check(
        !overUint32.granted() && overUint32.status() == ClaimStatus.EXP_GRANT_FAILED,
        "超过 uint32 经验上界返回 EXP_GRANT_FAILED");
    check(
        queryLong(db, "SELECT COUNT(*) FROM l025_chaos_first_clear_claim WHERE character_id=702")
            == 0L,
        "超 uint32 回滚后账本无记录");
    check(
        queryLong(db, "SELECT COUNT(*) FROM character_inventory WHERE character_id=702") == 0L,
        "超 uint32 回滚后背包无记录");

    // 2. 落盘经验超过 int32 上界 (beforeExp = MAX_VALUE - 10, delta = 100)
    ClaimResult overInt32 =
        L025ChaosFirstClearLedger.claimFirstClearAtomic(
            dao, 702, 4, 2, "chaos_over_i32", "Chaos_FirstClearBox", 1, 100L);
    check(
        !overInt32.granted() && overInt32.status() == ClaimStatus.EXP_GRANT_FAILED,
        "超过 int32 经验落盘上界返回 EXP_GRANT_FAILED");
    check(
        queryLong(db, "SELECT exp FROM game_character WHERE id=702") == (Integer.MAX_VALUE - 10L),
        "超 int32 回滚后角色经验未变化");

    // 3. 极简路径同 (charId, eventKey) 幂等防重
    String directKey = "l025:chaos_first:109:7";
    long expBefore = queryLong(db, "SELECT exp FROM game_character WHERE id=701");
    CharacterProgressionDao.Change first =
        dao.runAtomic(
            true, conn -> L025RewardGrantHelper.applyExpInTx(conn, 701, directKey, 250L));
    check(first != null && first.applied() && first.amount() == 250L, "极简路径首次发经验成功");
    check(
        queryLong(db, "SELECT exp FROM game_character WHERE id=701") == expBefore + 250L,
        "首次发经验后 game_character.exp 精确增加 250");

    CharacterProgressionDao.Change second =
        dao.runAtomic(
            true, conn -> L025RewardGrantHelper.applyExpInTx(conn, 701, directKey, 250L));
    check(second != null && !second.applied() && second.amount() == 0L, "同 eventKey 重复调用返回 applied=false");
    check(
        queryLong(db, "SELECT exp FROM game_character WHERE id=701") == expBefore + 250L,
        "重复调用不二次累加经验");

    // 4. 若幂等事件已存在，通过 claimFirstClearAtomic 领奖也必须回滚而不是伪造到账
    check(L025ChaosFirstClearLedger.recordClearedFloor(dao, 701, 109, 7), "角色 701 难度 109 通关 7 层");
    ClaimResult dupEventClaim =
        L025ChaosFirstClearLedger.claimFirstClearAtomic(
            dao, 701, 109, 7, "chaos_dup_evt", "Chaos_FirstClearBox", 1, 250L);
    check(
        !dupEventClaim.granted() && dupEventClaim.status() == ClaimStatus.EXP_GRANT_FAILED,
        "幂等事件已存在时首通领奖返回 EXP_GRANT_FAILED 并回滚");
    check(
        queryLong(
                db,
                "SELECT COUNT(*) FROM l025_chaos_first_clear_claim WHERE character_id=701 AND difficulty=109 AND floor=7")
            == 0L,
        "幂等冲突回滚后账本无脏记录");
  }

  private static void verifyNeedNewArenaInfoBoolean(P12WaveStateDao dao) {
    SectorProjection uncleared =
        L025ChaosFirstClearLedger.projectArenaAndTowerSectorState(dao, 702, 109);
    Map<String, Object> unclearedArena = uncleared.toArenaStageSpecificInfoMap();
    Map<String, Object> unclearedLogin = uncleared.loginSnapshotOverrides();
    check(
        unclearedArena.get("NeedNewArenaInfo") instanceof Boolean,
        "未通关时 toArenaStageSpecificInfoMap.NeedNewArenaInfo 为 Boolean");
    check(
        Boolean.TRUE.equals(unclearedArena.get("NeedNewArenaInfo")),
        "未通关时 toArenaStageSpecificInfoMap.NeedNewArenaInfo 为 Boolean.TRUE");
    check(
        unclearedArena.get("NeedNewArenaInfo").equals(unclearedLogin.get("NeedNewArenaInfo")),
        "未通关时两处 NeedNewArenaInfo 值完全相等");

    SectorProjection cleared =
        L025ChaosFirstClearLedger.projectArenaAndTowerSectorState(dao, 701, 4);
    Map<String, Object> clearedArena = cleared.toArenaStageSpecificInfoMap();
    Map<String, Object> clearedLogin = cleared.loginSnapshotOverrides();
    check(
        clearedArena.get("NeedNewArenaInfo") instanceof Boolean,
        "已通关时 toArenaStageSpecificInfoMap.NeedNewArenaInfo 为 Boolean");
    check(
        Boolean.FALSE.equals(clearedArena.get("NeedNewArenaInfo")),
        "已通关时 toArenaStageSpecificInfoMap.NeedNewArenaInfo 为 Boolean.FALSE");
    check(
        clearedArena.get("NeedNewArenaInfo").equals(clearedLogin.get("NeedNewArenaInfo")),
        "已通关时两处 NeedNewArenaInfo 值完全相等");
  }

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l025-hardening-");
    Path dbFile = tempDir.resolve("l025_hardening.db");
    try {
      try (Database db = new Database(dbFile.toString())) {
        seedMinimalSchema(db, true);
        P12WaveStateDao dao = new P12WaveStateDao(db);
        verifyMissingCharacterRollback(db, dao);
        verifyMaxFloorAndBitmap(db, dao);
        verifyExpBoundsAndMinimalIdempotency(db, dao);
        verifyNeedNewArenaInfoBoolean(dao);
      }
      verifyMissingExpColumnRollback(tempDir);
      System.out.println(
          "PASS: L025ChaosFirstClearLedgerHardeningTest (" + assertions + " assertions)");
    } finally {
      try (var stream = Files.walk(tempDir)) {
        stream.sorted((a, b) -> b.compareTo(a)).forEach(p -> p.toFile().delete());
      }
    }
  }
}
