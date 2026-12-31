// 【模块职责】定向验证关卡结算翻牌奖励的堆叠隔离、元数据仅写新建槽位与普通合并回填不变量。
// 【上游入口与下游输出】在隔离临时 SQLite 数据库上直接调用 StageSettlementDao.claim，核对库存槽位、词条与回填 ID。
// 【线程模型与不变量】每个用例独占临时库并在结束时清理；不访问真实存档或生产静态库，不修改协议或表结构。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改翻牌奖励发放逻辑后须确保品级/词条隔离、普通合并、拆槽与满包回滚全部通过。
package org.jfzr.hardening;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.StageSettlementMigration;
import org.jfzr.data.dao.StageSettlementDao;
import org.jfzr.feature.FeatureConfig;

public final class L132StageSettlementCardStackTest {
  private static final long CHAR_ID = 1L;
  private static final String STAGE_ID = "L132StackStage";
  private static final String ITEM_ID = "L132StackStone";
  private static final int TAB_BAG = 1;

  private L132StageSettlementCardStackTest() {}

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l132-stage-card-stack-");
    try {
      verifyNonDefaultGradeIsolatesFromPlainStack(tempDir.resolve("case1_grade.db"));
      verifyAttributedRewardIsolatesFromPlainStack(tempDir.resolve("case2_status.db"));
      verifyPlainRewardMergesWithoutMetadataOverwrite(tempDir.resolve("case3_plain_merge.db"));
      verifyPartialMergeAndOverflowSplit(tempDir.resolve("case4_partial_overflow.db"));
      verifyFullBagRollbackOnIsolatedCardReward(tempDir.resolve("case5_full_bag.db"));
      System.out.println("PASS: L132StageSettlementCardStackTest 全部 5 组翻牌堆叠隔离用例通过");
    } finally {
      deleteRecursively(tempDir);
    }
  }

  private static void verifyNonDefaultGradeIsolatesFromPlainStack(Path dbPath) throws Exception {
    try (var db = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
      seedBaseFixture(db);
      long plainId = insertPlainStack(db, 0, "LOW", 4);
      seedSettlementCard(db, "run-grade", ITEM_ID, 3, "LEGEND", Map.of());

      var claim = new StageSettlementDao(db).claim(CHAR_ID, "run-grade", 0);
      require(claim.ok() && !claim.replay(), "非默认品级翻牌领取应成功: " + claim.code());
      require(claim.changes().size() == 1, "应仅产生 1 条新建槽位变更");

      long newId = claim.changes().getFirst().item().id();
      require(newId != plainId, "非默认品级奖励不得合入既有普通堆叠");
      assertSlot(db, 0, plainId, "LOW", 4, 0);
      assertSlot(db, 1, newId, "LEGEND", 3, 0);
      require(readRewardInventoryId(db, "run-grade") == newId, "inventory_id 应回填为新槽位 ID");
      System.out.println("  [OK] Case 1: 非默认品级翻牌奖励分配新槽位，既有普通堆叠品级与数量未受污染");
    }
  }

  private static void verifyAttributedRewardIsolatesFromPlainStack(Path dbPath) throws Exception {
    try (var db = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
      seedBaseFixture(db);
      long plainId = insertPlainStack(db, 0, "LOW", 4);
      seedSettlementCard(db, "run-status", ITEM_ID, 2, "LOW", Map.of("atk", 18.5, "crit", 3.0));

      var claim = new StageSettlementDao(db).claim(CHAR_ID, "run-status", 0);
      require(claim.ok() && !claim.replay(), "带词条翻牌领取应成功: " + claim.code());
      require(claim.changes().size() == 1, "带词条奖励应强制分配 1 个新槽位");

      long newId = claim.changes().getFirst().item().id();
      require(newId != plainId, "带词条奖励不得合入既有同品级普通堆叠");
      assertSlot(db, 0, plainId, "LOW", 4, 0);
      assertSlot(db, 1, newId, "LOW", 2, 2);
      require(readRewardInventoryId(db, "run-status") == newId, "inventory_id 应回填为带词条新槽位 ID");
      System.out.println("  [OK] Case 2: 带非空词条翻牌奖励强制新建槽位，仅新槽位写入词条且原堆叠无污染");
    }
  }

  private static void verifyPlainRewardMergesWithoutMetadataOverwrite(Path dbPath) throws Exception {
    try (var db = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
      seedBaseFixture(db);
      long plainId = insertPlainStack(db, 0, "LOW", 4);
      // 禁止对既有普通堆叠执行 grade 字段 UPDATE，验证合并路径不会触发冗余元数据覆写。
      exec(db, "CREATE TRIGGER forbid_plain_grade_update BEFORE UPDATE OF grade ON character_inventory"
          + " WHEN OLD.id=" + plainId
          + " BEGIN SELECT RAISE(ABORT,'unexpected grade overwrite on merged stack'); END");

      seedSettlementCard(db, "run-plain-explicit", ITEM_ID, 2, "LOW", Map.of());
      var claimExplicit = new StageSettlementDao(db).claim(CHAR_ID, "run-plain-explicit", 0);
      require(claimExplicit.ok(), "同默认品级普通翻牌领取应成功: " + claimExplicit.code());
      require(claimExplicit.changes().size() == 1, "普通合并应只返回 1 条堆叠更新");
      require(claimExplicit.changes().getFirst().item().id() == plainId, "应合入既有普通槽位");
      require(readRewardInventoryId(db, "run-plain-explicit") == plainId, "inventory_id 应回填为合并槽位 ID");

      seedSettlementCard(db, "run-plain-blank", ITEM_ID, 3, "", Map.of());
      var claimBlank = new StageSettlementDao(db).claim(CHAR_ID, "run-plain-blank", 0);
      require(claimBlank.ok(), "空品级普通翻牌领取应成功: " + claimBlank.code());
      require(readRewardInventoryId(db, "run-plain-blank") == plainId, "空品级普通合并 inventory_id 应回填原槽位");

      require(scalar(db, "SELECT count(*) FROM character_inventory WHERE character_id=" + CHAR_ID) == 1L,
          "普通合并不得新增冗余槽位");
      assertSlot(db, 0, plainId, "LOW", 9, 0);
      System.out.println("  [OK] Case 3: 普通翻牌奖励正常合入既有堆叠，回填 inventory_id 且无冗余元数据覆写");
    }
  }

  private static void verifyPartialMergeAndOverflowSplit(Path dbPath) throws Exception {
    try (var db = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
      seedBaseFixture(db);
      long plainId = insertPlainStack(db, 0, "LOW", 8);
      exec(db, "CREATE TRIGGER forbid_overflow_grade_update BEFORE UPDATE OF grade ON character_inventory"
          + " WHEN OLD.id=" + plainId
          + " BEGIN SELECT RAISE(ABORT,'unexpected grade overwrite on partially merged stack'); END");

      seedSettlementCard(db, "run-overflow", ITEM_ID, 5, "LOW", Map.of());
      var claim = new StageSettlementDao(db).claim(CHAR_ID, "run-overflow", 0);
      require(claim.ok(), "部分合并并溢出拆槽应成功: " + claim.code());
      require(claim.changes().size() == 2, "溢出拆槽应返回 2 条库存变更");
      require(claim.changes().get(0).item().id() == plainId, "首条变更应为既有合并槽位");

      long overflowId = claim.changes().get(1).item().id();
      assertSlot(db, 0, plainId, "LOW", 10, 0);
      assertSlot(db, 1, overflowId, "LOW", 3, 0);
      require(readRewardInventoryId(db, "run-overflow") == plainId, "inventory_id 应记录首个变更槽位");
      System.out.println("  [OK] Case 4: 普通翻牌部分合入并溢出拆槽时，原槽位不被覆写且新槽位落盘正确");
    }
  }

  private static void verifyFullBagRollbackOnIsolatedCardReward(Path dbPath) throws Exception {
    try (var db = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
      seedBaseFixture(db);
      long plainId = insertPlainStack(db, 0, "LOW", 4);
      for (int slot = 1; slot < FeatureConfig.INVENTORY_CAP; slot++) {
        insertPlainStack(db, slot, "LOW", 10);
      }
      seedSettlementCard(db, "run-full", ITEM_ID, 1, "LEGEND", Map.of("atk", 9.0));

      var claim = new StageSettlementDao(db).claim(CHAR_ID, "run-full", 0);
      require("INVENTORY_FULL".equals(claim.code()), "满包隔离奖励应返回 INVENTORY_FULL, 实际: " + claim.code());
      assertSlot(db, 0, plainId, "LOW", 4, 0);
      require(scalar(db, "SELECT count(*) FROM stage_settlement_run WHERE run_id='run-full' AND chosen_index IS NULL") == 1L,
          "满包回滚后 chosen_index 应保持 NULL");
      require(scalar(db, "SELECT count(*) FROM equipment_instance_status") == 0L,
          "满包回滚后不得残留词条记录");
      System.out.println("  [OK] Case 5: 满包时隔离翻牌奖励触发 INVENTORY_FULL 并完整回滚");
    }
  }

  private static void seedBaseFixture(Database db) throws Exception {
    db.applySchema();
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      StageSettlementMigration.createSettlementTables(st);
      for (String sql : List.of(
          "ALTER TABLE account ADD COLUMN bound_cash_point INTEGER NOT NULL DEFAULT 0",
          "CREATE TABLE IF NOT EXISTS gameplay_setting(key TEXT PRIMARY KEY, value TEXT)",
          "CREATE TABLE IF NOT EXISTS character_exp_curve(level INTEGER PRIMARY KEY, required_exp INTEGER NOT NULL)",
          "CREATE TABLE IF NOT EXISTS character_exp_event(character_id INTEGER NOT NULL, event_key TEXT NOT NULL, amount INTEGER NOT NULL, base_amount INTEGER NOT NULL DEFAULT 0, source TEXT NOT NULL, old_level INTEGER NOT NULL DEFAULT 1, new_level INTEGER NOT NULL DEFAULT 1, old_exp INTEGER NOT NULL DEFAULT 0, new_exp INTEGER NOT NULL DEFAULT 0, old_sp INTEGER NOT NULL DEFAULT 0, new_sp INTEGER NOT NULL DEFAULT 0, created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP, PRIMARY KEY(character_id, event_key))",
          "CREATE TABLE IF NOT EXISTS character_progression(character_id INTEGER PRIMARY KEY, skill_points INTEGER NOT NULL, updated_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP)",
          "CREATE TABLE IF NOT EXISTS StageInfo(row_id INTEGER PRIMARY KEY, Id TEXT, StageType TEXT, ClearExp TEXT, ClearGold TEXT)",
          "CREATE TABLE IF NOT EXISTS StageDifficultySettingInfo(row_id INTEGER PRIMARY KEY, Id TEXT, StageClearBonus_ExpBonusRate TEXT, StageClearBonus_GoldBonusRate TEXT)",
          "CREATE TABLE IF NOT EXISTS inventory_tab_map(code TEXT PRIMARY KEY, tab_value INTEGER NOT NULL, scope TEXT NOT NULL)",
          "CREATE TABLE IF NOT EXISTS ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, InventoryTab TEXT, MaxStackCount INTEGER, MaxPossessionLimit INTEGER, Grade TEXT, EquipInfo_MaxDurability REAL)",
          "CREATE TABLE IF NOT EXISTS character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, slot_key INTEGER NOT NULL, slot_index INTEGER NOT NULL, item_serial INTEGER NOT NULL, item_serial_hi INTEGER DEFAULT 0, item_id TEXT NOT NULL, item_row_id INTEGER DEFAULT 0, grade TEXT DEFAULT 'LOW', durability REAL DEFAULT 100, stack_count INTEGER DEFAULT 1, equipped INTEGER DEFAULT 0, enhance_level INTEGER NOT NULL DEFAULT 0, option_choice TEXT, expire_time TEXT DEFAULT '', tab INTEGER NOT NULL DEFAULT 0)",
          "CREATE TABLE IF NOT EXISTS equipment_instance_status(instance_id INTEGER NOT NULL, kind TEXT NOT NULL, status_key TEXT NOT NULL, value REAL NOT NULL, source TEXT NOT NULL, PRIMARY KEY(instance_id, kind, status_key))")) {
        st.execute(sql);
      }
      st.execute("INSERT OR REPLACE INTO gameplay_setting VALUES('progression.max_level','150'),('progression.experience_multiplier','1')");
      st.execute("INSERT OR REPLACE INTO character_exp_curve VALUES(1,100),(10,1000),(11,2000)");
      st.execute("INSERT OR REPLACE INTO StageInfo VALUES(1,'" + STAGE_ID + "','STAGE','0','0')");
      st.execute("INSERT OR REPLACE INTO StageDifficultySettingInfo VALUES(1,'NORMAL','0','0')");
      st.execute("INSERT OR REPLACE INTO inventory_tab_map VALUES('BAG'," + TAB_BAG + ",'ACCOUNT')");
      st.execute("INSERT OR REPLACE INTO ItemInfo VALUES(1,'" + ITEM_ID + "','BAG',10,0,'LOW',100.0)");
      st.execute("INSERT OR REPLACE INTO account(id,login,password_hash,cash_point,bound_cash_point) VALUES(1,'l132_user','x',0,0)");
      st.execute("INSERT OR REPLACE INTO game_character(id,account_id,slot_index,name,class_id,level,exp,gold) VALUES(" + CHAR_ID + ",1,0,'L132Hero',1,10,0,100)");
      st.execute("INSERT OR REPLACE INTO character_progression(character_id,skill_points) VALUES(" + CHAR_ID + ",0)");
    }
  }

  private static long insertPlainStack(Database db, int slotIndex, String grade, int count) throws Exception {
    try (Connection conn = db.open();
        var ps = conn.prepareStatement(
            "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,item_serial_hi,"
                + "item_id,item_row_id,grade,durability,stack_count,equipped,tab,option_choice,enhance_level)"
                + " VALUES(?,?,?,?,0,?,1,?,100,?,0,?,'',0)");
        Statement st = conn.createStatement()) {
      ps.setLong(1, CHAR_ID);
      ps.setInt(2, slotIndex + 1);
      ps.setInt(3, slotIndex);
      ps.setLong(4, 1000L + slotIndex);
      ps.setString(5, ITEM_ID);
      ps.setString(6, grade);
      ps.setInt(7, count);
      ps.setInt(8, TAB_BAG);
      ps.executeUpdate();
      try (var rs = st.executeQuery("SELECT last_insert_rowid()")) {
        rs.next();
        return rs.getLong(1);
      }
    }
  }

  private static void seedSettlementCard(
      Database db, String runId, String itemId, int quantity, String grade, Map<String, Double> statuses)
      throws Exception {
    try (Connection conn = db.open()) {
      try (var run = conn.prepareStatement(
          "INSERT INTO stage_settlement_run(character_id,run_id,stage_id,difficulty,clear_rank,rule_id,"
              + "stage_level,vip_active,reward_count,card_count) VALUES(?,?,?,'NORMAL','SS','R_L132',10,0,1,1)")) {
        run.setLong(1, CHAR_ID);
        run.setString(2, runId);
        run.setString(3, STAGE_ID);
        run.executeUpdate();
      }
      try (var reward = conn.prepareStatement(
          "INSERT INTO stage_settlement_reward(character_id,run_id,card_index,reward_index,reward_type,"
              + "kind,item_id,item_row_id,quantity,gold,grade,item_level) VALUES(?,?,0,0,1,'ITEM',?,1,?,0,?,10)")) {
        reward.setLong(1, CHAR_ID);
        reward.setString(2, runId);
        reward.setString(3, itemId);
        reward.setInt(4, quantity);
        reward.setString(5, grade);
        reward.executeUpdate();
      }
      try (var st = conn.prepareStatement(
          "INSERT INTO stage_settlement_reward_status(character_id,run_id,card_index,reward_index,status_key,value)"
              + " VALUES(?,?,0,0,?,?)")) {
        st.setLong(1, CHAR_ID);
        st.setString(2, runId);
        for (var entry : statuses.entrySet()) {
          st.setString(3, entry.getKey());
          st.setDouble(4, entry.getValue());
          st.executeUpdate();
        }
      }
    }
  }

  private static void assertSlot(
      Database db, int slotIndex, long expectedId, String expectedGrade, int expectedCount, int expectedStatuses)
      throws Exception {
    try (Connection conn = db.open();
        var ps = conn.prepareStatement(
            "SELECT id,grade,stack_count FROM character_inventory WHERE character_id=? AND slot_index=?")) {
      ps.setLong(1, CHAR_ID);
      ps.setInt(2, slotIndex);
      try (var rs = ps.executeQuery()) {
        require(rs.next(), "槽位缺失: slot_index=" + slotIndex);
        long id = rs.getLong(1);
        require(id == expectedId, "槽位 ID 不匹配: 期望 " + expectedId + ", 实际 " + id);
        require(expectedGrade.equals(rs.getString(2)), "槽位品级不匹配: 期望 " + expectedGrade + ", 实际 " + rs.getString(2));
        require(rs.getInt(3) == expectedCount, "槽位堆叠数不匹配: 期望 " + expectedCount + ", 实际 " + rs.getInt(3));
        long actualStatuses = scalar(db, "SELECT count(*) FROM equipment_instance_status WHERE instance_id=" + id);
        require(actualStatuses == expectedStatuses,
            "槽位词条数不匹配: 期望 " + expectedStatuses + ", 实际 " + actualStatuses);
      }
    }
  }

  private static long readRewardInventoryId(Database db, String runId) throws Exception {
    try (Connection conn = db.open();
        var ps = conn.prepareStatement(
            "SELECT inventory_id FROM stage_settlement_reward"
                + " WHERE character_id=? AND run_id=? AND card_index=0 AND reward_index=0")) {
      ps.setLong(1, CHAR_ID);
      ps.setString(2, runId);
      try (var rs = ps.executeQuery()) {
        require(rs.next() && rs.getObject(1) != null, "inventory_id 未回填: runId=" + runId);
        return rs.getLong(1);
      }
    }
  }

  private static long scalar(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement(); var rs = st.executeQuery(sql)) {
      rs.next();
      return rs.getLong(1);
    }
  }

  private static void exec(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }

  private static void deleteRecursively(Path root) throws Exception {
    if (!Files.exists(root)) {
      return;
    }
    try (var stream = Files.walk(root)) {
      for (Path path : stream.sorted(Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(path);
      }
    }
  }
}
