/* 【职责】验证世界领主发奖委托权威 RewardInventory 的缺表回滚、消费校验、空槽复用、满包重试与全局序列号。
 * 【上下游】调用 WorldBossService.claimReward 与 ConsumableUseDao；读写隔离临时 SQLite 库。
 * 【不变量】发奖与 wb_reward_claims 同事务提交或整体回滚；不留幽灵回执、不撞槽位键、序列严格递增。
 * 【修改指南】每项用例使用独立临时目录并自动清理；不得修改 RewardInventory 或放宽断言。
 */

package org.jfzr.world.zenithboss;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.dao.ConsumableUseDao;
import org.jfzr.util.SlotKey;

public final class WorldBossRewardInventoryRegression {
  private WorldBossRewardInventoryRegression() {}

  public static void main(String[] args) throws Exception {
    verifyMissingTableDoesNotSwallowReward();
    verifyRealItemRowIdAndConsumableUseDao();
    verifyLowSlotReuseAndNoCrossTabCollision();
    verifyInventoryFullRollbackAndRetry();
    verifyGlobalSerialAllocatorMonotonic();
    verifyStackMergeRespectsGradeEnhanceAndStatusIsolation();
    System.out.println("PASS WorldBossRewardInventoryRegression: all 6 cases passed");
  }

  private static void verifyMissingTableDoesNotSwallowReward() throws Exception {
    WorldBossCatalog catalog = singleItemCatalog("Item_WB_Potion", 2);
    Path tmpDir = Files.createTempDirectory("wb-missing-table-");
    try (Database db = openDb(tmpDir)) {
      Instant t0 = Instant.parse("2026-12-21T12:00:00Z");
      long instanceId = spawnAndKill(db, 101L, t0);

      boolean threw = false;
      try {
        WorldBossService.claimReward(db, instanceId, 101L, catalog, t0.plusSeconds(30));
      } catch (SQLException expected) {
        threw = true;
      }
      check(threw, "missing character_inventory/ItemInfo must throw SQLException");
      check(claimCount(db, instanceId) == 0, "wb_reward_claims must be rolled back on missing table");

      seedAuthoritativeInventorySchema(db, 101L, 32);
      boolean unknownThrew = false;
      try {
        WorldBossService.claimReward(db, instanceId, 101L, catalog, t0.plusSeconds(35));
      } catch (IllegalArgumentException expected) {
        unknownThrew = true;
      }
      check(unknownThrew, "unknown reward item in ItemInfo must throw IllegalArgumentException");
      check(claimCount(db, instanceId) == 0, "wb_reward_claims must roll back on unknown item");

      seedItem(db, 4101L, "Item_WB_Potion", "CONSUME_TAB", 99, 0, "HIGH");
      var retried = WorldBossService.claimReward(db, instanceId, 101L, catalog, t0.plusSeconds(40));
      check(retried.claimed() && !retried.alreadyClaimed(), "retry after schema repair must succeed");
      check(claimCount(db, instanceId) == 1, "wb_reward_claims written once after retry");
      check(inventoryRowCount(db, 101L, "Item_WB_Potion") == 1, "reward item persisted after retry");
      System.out.println("Case 1 (missing table rollback & retry): PASS");
    } finally {
      deleteTree(tmpDir);
    }
  }

  private static void verifyRealItemRowIdAndConsumableUseDao() throws Exception {
    WorldBossCatalog catalog = twoItemCatalog("Item_WB_Potion", 3, "Item_WB_Material", 5);
    Path tmpDir = Files.createTempDirectory("wb-consumable-join-");
    try (Database db = openDb(tmpDir)) {
      Instant t0 = Instant.parse("2026-12-21T12:00:00Z");
      long instanceId = spawnAndKill(db, 101L, t0);
      seedAuthoritativeInventorySchema(db, 101L, 32);
      seedItem(db, 4201L, "Item_WB_Potion", "CONSUME_TAB", 99, 0, "HIGH");
      seedItem(db, 4202L, "Item_WB_Material", "MATERIAL_TAB", 99, 0, "RARE");
      try (Connection conn = db.open(); var st = conn.createStatement()) {
        st.execute("CREATE TABLE consumable_item_definition("
            + "item_id TEXT PRIMARY KEY, definition_xml TEXT NOT NULL)");
        st.execute("INSERT INTO consumable_item_definition VALUES('Item_WB_Potion',"
            + "'<item><UsableInfo><UseEffect value=\"USE_MEGAPHONE\"/>"
            + "<CanUseInVillage value=\"true\"/></UsableInfo></item>')");
      }

      var result = WorldBossService.claimReward(db, instanceId, 101L, catalog, t0.plusSeconds(30));
      check(result.claimed() && result.items().size() == 4, "all 4 catalog reward entries granted");

      int potionSlot = -1;
      try (Connection conn = db.open(); var st = conn.createStatement()) {
        try (var rs = st.executeQuery(
            "SELECT item_row_id, tab, slot_index, slot_key, stack_count FROM character_inventory"
                + " WHERE character_id=101 AND item_id='Item_WB_Potion'")) {
          check(rs.next(), "potion row exists");
          check(rs.getLong(1) == 4201L, "potion item_row_id must match ItemInfo.row_id");
          check(rs.getInt(2) == 1, "potion tab must match CONSUME_TAB=1");
          potionSlot = rs.getInt(3);
          check(rs.getInt(4) == SlotKey.of(potionSlot), "potion slot_key must use SlotKey.of");
          check(rs.getInt(5) == 6, "potion stack_count must be stacked to 6");
        }
        try (var rs = st.executeQuery(
            "SELECT item_row_id, tab, stack_count FROM character_inventory"
                + " WHERE character_id=101 AND item_id='Item_WB_Material'")) {
          check(rs.next(), "material row exists");
          check(rs.getLong(1) == 4202L, "material item_row_id must match ItemInfo.row_id");
          check(rs.getInt(2) == 3, "material tab must match MATERIAL_TAB=3 (not hardcoded 1)");
          check(rs.getInt(3) == 10, "material stack_count must be stacked to 10");
        }
        try (var rs = st.executeQuery(
            "SELECT v.id, v.item_row_id FROM character_inventory v"
                + " JOIN ItemInfo i ON i.row_id=v.item_row_id AND i.Id=v.item_id"
                + " JOIN inventory_tab_map m ON m.tab_value=v.tab AND m.code=i.InventoryTab"
                + " JOIN consumable_item_definition d ON d.item_id=v.item_id"
                + " WHERE v.character_id=101 AND v.tab=1 AND v.slot_index=" + potionSlot
                + " AND v.equipped=0")) {
          check(rs.next() && rs.getLong(2) == 4201L, "ConsumableUseDao join query must hit reward");
        }
      }

      var useOutcome = new ConsumableUseDao(db).use(101L, 1, potionSlot, true, false);
      check(!"NO_USABLE_ITEM".equals(useOutcome.code()),
          "ConsumableUseDao.use must not reject world boss reward with NO_USABLE_ITEM: "
              + useOutcome.code());
      System.out.println("Case 2 (real item_row_id, tab mapping & ConsumableUseDao): PASS");
    } finally {
      deleteTree(tmpDir);
    }
  }

  private static void verifyLowSlotReuseAndNoCrossTabCollision() throws Exception {
    WorldBossCatalog catalog = singleItemCatalog("Item_WB_Potion", 1);
    Path tmpDir = Files.createTempDirectory("wb-slot-reuse-");
    try (Database db = openDb(tmpDir)) {
      Instant t0 = Instant.parse("2026-12-21T12:00:00Z");
      long instanceId = spawnAndKill(db, 101L, t0);
      seedAuthoritativeInventorySchema(db, 101L, 64);
      seedItem(db, 4301L, "Item_WB_Potion", "CONSUME_TAB", 99, 0, "HIGH");
      try (Connection conn = db.open(); var st = conn.createStatement()) {
        st.execute("INSERT INTO character_inventory("
            + "character_id,slot_key,slot_index,item_serial,item_serial_hi,item_id,item_row_id,"
            + "grade,durability,stack_count,equipped,tab) VALUES"
            + "(101," + SlotKey.of(63) + ",63,10,0,'Existing_Slot63',9001,'LOW',0,1,0,1),"
            + "(101," + SlotKey.of(0) + ",0,11,0,'Existing_Tab2',9002,'LOW',0,1,0,2)");
      }

      var result = WorldBossService.claimReward(db, instanceId, 101L, catalog, t0.plusSeconds(30));
      check(result.claimed(), "claim with free slot 0 must succeed");
      try (Connection conn = db.open(); var st = conn.createStatement()) {
        try (var rs = st.executeQuery(
            "SELECT slot_index, slot_key, tab FROM character_inventory"
                + " WHERE character_id=101 AND item_id='Item_WB_Potion'")) {
          check(rs.next(), "reward row exists");
          check(rs.getInt(1) == 0, "must reuse free low slot_index=0 instead of 64");
          check(rs.getInt(2) == SlotKey.of(0), "slot_key must equal SlotKey.of(0)");
          check(rs.getInt(3) == 1, "tab must remain 1");
        }
        try (var rs = st.executeQuery(
            "SELECT count(*) FROM character_inventory WHERE character_id=101 AND slot_index>=64")) {
          check(rs.next() && rs.getInt(1) == 0, "must never allocate out-of-bounds slot_index>=64");
        }
      }
      System.out.println("Case 3 (low slot reuse & no cross-tab collision): PASS");
    } finally {
      deleteTree(tmpDir);
    }
  }

  private static void verifyInventoryFullRollbackAndRetry() throws Exception {
    WorldBossCatalog catalog = twoItemCatalog("Item_WB_A", 1, "Item_WB_B", 1);
    Path tmpDir = Files.createTempDirectory("wb-full-rollback-");
    try (Database db = openDb(tmpDir)) {
      Instant t0 = Instant.parse("2026-12-21T12:00:00Z");
      long instanceId = spawnAndKill(db, 101L, t0);
      seedAuthoritativeInventorySchema(db, 101L, 4);
      seedItem(db, 4401L, "Item_WB_A", "CONSUME_TAB", 2, 0, "HIGH");
      seedItem(db, 4402L, "Item_WB_B", "CONSUME_TAB", 2, 0, "HIGH");
      try (Connection conn = db.open(); var st = conn.createStatement()) {
        for (int slot = 0; slot < 4; slot++) {
          st.execute("INSERT INTO character_inventory("
              + "character_id,slot_key,slot_index,item_serial,item_serial_hi,item_id,item_row_id,"
              + "grade,durability,stack_count,equipped,tab) VALUES(101,"
              + SlotKey.of(slot) + "," + slot + "," + (100 + slot) + ",0,'Filler_" + slot
              + "',9100,'LOW',0,1,0,1)");
        }
      }

      var fullRes = WorldBossService.claimReward(db, instanceId, 101L, catalog, t0.plusSeconds(30));
      check(!fullRes.claimed() && !fullRes.alreadyClaimed() && "inventory_full".equals(fullRes.reason()),
          "full inventory must return inventory_full without claiming");
      check(claimCount(db, instanceId) == 0, "wb_reward_claims must be empty after full rollback");

      // Free only 1 slot for a 2-item reward: item 1 fits, item 2 fails -> whole txn must roll back.
      try (Connection conn = db.open(); var st = conn.createStatement()) {
        st.executeUpdate("DELETE FROM character_inventory WHERE character_id=101 AND slot_index=3");
      }
      var partialRes = WorldBossService.claimReward(db, instanceId, 101L, catalog, t0.plusSeconds(35));
      check(!partialRes.claimed() && !partialRes.alreadyClaimed()
          && "inventory_full".equals(partialRes.reason()),
          "partial fit must also return inventory_full");
      check(claimCount(db, instanceId) == 0, "wb_reward_claims must roll back on partial fit");
      check(inventoryRowCount(db, 101L, "Item_WB_A") == 0
          && inventoryRowCount(db, 101L, "Item_WB_B") == 0,
          "partial item grant must be rolled back atomically");

      // Free a second slot and retry: both items and receipt commit atomically.
      try (Connection conn = db.open(); var st = conn.createStatement()) {
        st.executeUpdate("DELETE FROM character_inventory WHERE character_id=101 AND slot_index=2");
      }
      var retryRes = WorldBossService.claimReward(db, instanceId, 101L, catalog, t0.plusSeconds(40));
      check(retryRes.claimed() && !retryRes.alreadyClaimed() && "claimed".equals(retryRes.reason()),
          "retry after freeing space must succeed");
      check(claimCount(db, instanceId) == 1, "wb_reward_claims persisted once on retry");
      check(inventoryRowCount(db, 101L, "Item_WB_A") == 1
          && inventoryRowCount(db, 101L, "Item_WB_B") == 1,
          "both reward items persisted on retry");
      System.out.println("Case 4 (inventory full atomic rollback & retry): PASS");
    } finally {
      deleteTree(tmpDir);
    }
  }

  private static void verifyGlobalSerialAllocatorMonotonic() throws Exception {
    WorldBossCatalog catalog = singleItemCatalog("Item_WB_Potion", 1);
    Path tmpDir = Files.createTempDirectory("wb-serial-monotonic-");
    try (Database db = openDb(tmpDir)) {
      Instant t0 = Instant.parse("2026-12-21T12:00:00Z");
      long instanceId = spawnAndKill(db, 101L, t0);
      seedAuthoritativeInventorySchema(db, 101L, 32);
      seedItem(db, 4501L, "Item_WB_Potion", "CONSUME_TAB", 99, 0, "HIGH");
      try (Connection conn = db.open(); var st = conn.createStatement()) {
        st.execute("CREATE TABLE p14_salvage_recovery("
            + "id INTEGER PRIMARY KEY, item_serial INTEGER NOT NULL, item_serial_hi INTEGER DEFAULT 0)");
        st.execute("INSERT INTO p14_salvage_recovery VALUES(1, 5000, 0)");
        st.execute("CREATE TABLE economy_auction_escrow("
            + "id INTEGER PRIMARY KEY, item_uid INTEGER NOT NULL)");
        st.execute("INSERT INTO economy_auction_escrow VALUES(1, 4500)");
      }

      var result = WorldBossService.claimReward(db, instanceId, 101L, catalog, t0.plusSeconds(30));
      check(result.claimed(), "claim with pre-seeded high serial must succeed");
      try (Connection conn = db.open(); var st = conn.createStatement()) {
        long serial;
        try (var rs = st.executeQuery(
            "SELECT item_serial FROM character_inventory WHERE character_id=101 AND item_id='Item_WB_Potion'")) {
          check(rs.next(), "reward row exists");
          serial = rs.getLong(1);
          check(serial > 5000L, "allocated item_serial must exceed 5000, got " + serial);
        }
        try (var rs = st.executeQuery("SELECT next_serial FROM item_serial_seq WHERE id=1")) {
          check(rs.next() && rs.getLong(1) == serial + 1L,
              "item_serial_seq.next_serial must advance monotonically past allocated serial");
        }
      }
      System.out.println("Case 5 (global serial allocator monotonic): PASS");
    } finally {
      deleteTree(tmpDir);
    }
  }

  private static void verifyStackMergeRespectsGradeEnhanceAndStatusIsolation() throws Exception {
    WorldBossCatalog catalog = singleItemCatalog("Item_WB_Potion", 3);
    Path tmpDir = Files.createTempDirectory("wb-stack-isolation-");
    try (Database db = openDb(tmpDir)) {
      Instant t0 = Instant.parse("2026-12-21T12:00:00Z");
      long instanceId = spawnAndKill(db, 101L, t0);
      seedAuthoritativeInventorySchema(db, 101L, 32);
      seedItem(db, 4601L, "Item_WB_Potion", "CONSUME_TAB", 99, 0, "HIGH");
      try (Connection conn = db.open(); var st = conn.createStatement()) {
        st.execute("ALTER TABLE character_inventory ADD COLUMN enhance_level INTEGER NOT NULL DEFAULT 0");
        st.execute("CREATE TABLE equipment_instance_status(instance_id INTEGER NOT NULL,"
            + " kind TEXT NOT NULL, status_key TEXT NOT NULL, value REAL NOT NULL,"
            + " source TEXT NOT NULL, PRIMARY KEY(instance_id,kind,status_key))");
        st.execute("INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,"
            + "item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,tab,enhance_level) VALUES"
            + "(1,101," + SlotKey.of(0) + ",0,10,0,'Item_WB_Potion',4601,'LEGEND',0,2,0,1,0),"
            + "(2,101," + SlotKey.of(1) + ",1,11,0,'Item_WB_Potion',4601,'HIGH',0,2,0,1,5),"
            + "(3,101," + SlotKey.of(2) + ",2,12,0,'Item_WB_Potion',4601,'HIGH',0,2,0,1,0),"
            + "(4,101," + SlotKey.of(3) + ",3,13,0,'Item_WB_Potion',4601,NULL,0,2,0,1,0)");
        st.execute("INSERT INTO equipment_instance_status VALUES(3,'STATUS','atk',10.0,'seed')");
      }

      var result = WorldBossService.claimReward(db, instanceId, 101L, catalog, t0.plusSeconds(30));
      check(result.claimed(), "world boss reward claim must succeed");
      int granted = result.items().stream().mapToInt(item -> item.quantity()).sum();
      try (Connection conn = db.open(); var st = conn.createStatement()) {
        check(slotStackCount(st, 101L, 0) == 2, "different grade slot must not be merged");
        check(slotStackCount(st, 101L, 1) == 2, "non-zero enhance_level slot must not be merged");
        check(slotStackCount(st, 101L, 2) == 2, "slot with equipment_instance_status must not be merged");
        check(slotStackCount(st, 101L, 3) == 2 + granted,
            "legacy NULL grade +0 slot must normalize to template grade HIGH and merge");
        check(inventoryRowCount(db, 101L, "Item_WB_Potion") == 4,
            "must reuse legacy NULL grade slot instead of allocating extra slot");
      }
      System.out.println("Case 6 (grade/enhance/status isolation & legacy NULL grade merge): PASS");
    } finally {
      deleteTree(tmpDir);
    }
  }

  private static int slotStackCount(java.sql.Statement st, long characterId, int slotIndex)
      throws SQLException {
    try (var rs = st.executeQuery("SELECT stack_count FROM character_inventory WHERE character_id="
        + characterId + " AND slot_index=" + slotIndex)) {
      check(rs.next(), "missing row at slot " + slotIndex);
      return rs.getInt(1);
    }
  }

  private static Database openDb(Path tmpDir) {
    return new Database(tmpDir.resolve("wb.db").toString(),
        new SoloBalance(true, 0, 0, 0, 1, 150, 0));
  }

  private static long spawnAndKill(Database db, long characterId, Instant t0) throws SQLException {
    WorldBossService.ensureSchema(db);
    var inst = WorldBossService.spawnInstance(db, 0, 1, "S", "N", 1000L, t0, t0.plusSeconds(300), t0);
    var hit = WorldBossService.recordDamage(
        db, inst.instanceId(), characterId, "Hero", 0L, 1, 1000L, t0.plusSeconds(10));
    check(hit.applied() && hit.killedNow(), "boss killed in fixture");
    return inst.instanceId();
  }

  private static void seedAuthoritativeInventorySchema(
      Database db, long characterId, int slotSize) throws SQLException {
    try (Connection conn = db.open(); var st = conn.createStatement()) {
      st.execute("CREATE TABLE game_character(id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL,"
          + " name TEXT NOT NULL, level INTEGER NOT NULL DEFAULT 60)");
      st.execute("INSERT INTO game_character VALUES(" + characterId + ", 1, 'Hero', 60)");
      st.execute("CREATE TABLE character_inventory_expansion("
          + "character_id INTEGER PRIMARY KEY, paid_expand_level INTEGER NOT NULL DEFAULT 0)");
      st.execute("CREATE TABLE InventoryExtendLevelInfo("
          + "ExpandLevel INTEGER, SlotSize INTEGER, CashInventoryNumber INTEGER, src_file TEXT)");
      st.execute("INSERT INTO InventoryExtendLevelInfo VALUES(1, " + slotSize
          + ", 0, 'GeneralInfo_CN.xml')");
      st.execute("CREATE TABLE inventory_tab_map(code TEXT, tab_value INTEGER, scope TEXT)");
      st.execute("INSERT INTO inventory_tab_map VALUES"
          + "('CONSUME_TAB', 1, 'ROLE'), ('JEWEL_TAB', 2, 'ROLE'), ('MATERIAL_TAB', 3, 'ROLE')");
      st.execute("CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, InventoryTab TEXT,"
          + " MaxStackCount INTEGER, MaxPossessionLimit INTEGER, Grade TEXT,"
          + " EquipInfo_MaxDurability REAL)");
      st.execute("CREATE TABLE character_inventory("
          + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL,"
          + " slot_key INTEGER NOT NULL, slot_index INTEGER NOT NULL, item_serial INTEGER NOT NULL,"
          + " item_serial_hi INTEGER NOT NULL DEFAULT 0, item_id TEXT NOT NULL,"
          + " item_row_id INTEGER NOT NULL DEFAULT 0, grade TEXT DEFAULT 'LOW',"
          + " durability REAL NOT NULL DEFAULT 0, stack_count INTEGER NOT NULL DEFAULT 1,"
          + " equipped INTEGER NOT NULL DEFAULT 0, tab INTEGER NOT NULL DEFAULT 0,"
          + " option_choice TEXT)");
    }
  }

  private static void seedItem(Database db, long rowId, String id, String tabCode,
      int maxStack, int maxPossession, String grade) throws SQLException {
    try (Connection conn = db.open();
        var ps = conn.prepareStatement("INSERT INTO ItemInfo VALUES(?,?,?,?,?,?,0)")) {
      ps.setLong(1, rowId);
      ps.setString(2, id);
      ps.setString(3, tabCode);
      ps.setInt(4, maxStack);
      ps.setInt(5, maxPossession);
      ps.setString(6, grade);
      ps.executeUpdate();
    }
  }

  private static int claimCount(Database db, long instanceId) throws SQLException {
    try (Connection conn = db.open();
        var ps = conn.prepareStatement("SELECT count(*) FROM wb_reward_claims WHERE instance_id=?")) {
      ps.setLong(1, instanceId);
      try (var rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static int inventoryRowCount(Database db, long characterId, String itemId)
      throws SQLException {
    try (Connection conn = db.open();
        var ps = conn.prepareStatement(
            "SELECT count(*) FROM character_inventory WHERE character_id=? AND item_id=?")) {
      ps.setLong(1, characterId);
      ps.setString(2, itemId);
      try (var rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static WorldBossCatalog singleItemCatalog(String itemId, int qty) {
    String xml = """
        <allm><WorldBossInfo>
          <Enable value='true'/>
          <Schedules>
            <item><key value='Monday'/><value/></item><item><key value='Tuesday'/><value/></item>
            <item><key value='Wednesday'/><value/></item><item><key value='Thursday'/><value/></item>
            <item><key value='Friday'/><value/></item><item><key value='Sunday'/><value/></item>
            <item><key value='Saturday'/><value><item><StartHourMinute value='(21,45)'/>
              <PlayTime value='300'/><NeedMembers value='1'/></item></value></item>
          </Schedules>
          <BossList><item><key value='0'/><value>
            <Name value='s'/><Cautions value='s'/><StageId value='S'/><NpcId value='N'/>
            <BackImagePath value=''/><BossImagePath value=''/>
          </value></item></BossList>
          <HpPerLevel><item><key value='1'/><value value='1000'/></item></HpPerLevel>
          <DamageDivideFactor value='200'/><ElementalBonusRate value='1'/><PhysicalBonusRate value='1'/>
          <UpdateInterval value='1'/>
          <RewardPerLevel><item>
            <Range value='(1,1)'/><FinishRewardId value='FinishR'/>
            <DamageRewards><item><key value='0'/><value value='NoneR'/></item></DamageRewards>
            <GuildRankRewards><item><key value='1'/><value value='FinishR'/></item></GuildRankRewards>
            <PlayerRankRewards><item><ConditionRange value='(1,10)'/><RewardId value='NoneR'/></item></PlayerRankRewards>
            <PlayerRankPercentRewards><item><ConditionRange value='(0,100)'/><RewardId value='NoneR'/></item></PlayerRankPercentRewards>
          </item></RewardPerLevel>
          <RewardItems>
            <item><key value='FinishR'/><value><key value='%s'/><value value='%d'/></value></item>
            <item><key value='NoneR'/><value><key value='%s'/><value value='%d'/></value></item>
          </RewardItems>
        </WorldBossInfo></allm>
        """.formatted(itemId, qty, itemId, qty);
    return WorldBossXml.read(xml.getBytes(StandardCharsets.UTF_8));
  }

  private static WorldBossCatalog twoItemCatalog(String itemA, int qtyA, String itemB, int qtyB) {
    String xml = """
        <allm><WorldBossInfo>
          <Enable value='true'/>
          <Schedules>
            <item><key value='Monday'/><value/></item><item><key value='Tuesday'/><value/></item>
            <item><key value='Wednesday'/><value/></item><item><key value='Thursday'/><value/></item>
            <item><key value='Friday'/><value/></item><item><key value='Sunday'/><value/></item>
            <item><key value='Saturday'/><value><item><StartHourMinute value='(21,45)'/>
              <PlayTime value='300'/><NeedMembers value='1'/></item></value></item>
          </Schedules>
          <BossList><item><key value='0'/><value>
            <Name value='s'/><Cautions value='s'/><StageId value='S'/><NpcId value='N'/>
            <BackImagePath value=''/><BossImagePath value=''/>
          </value></item></BossList>
          <HpPerLevel><item><key value='1'/><value value='1000'/></item></HpPerLevel>
          <DamageDivideFactor value='200'/><ElementalBonusRate value='1'/><PhysicalBonusRate value='1'/>
          <UpdateInterval value='1'/>
          <RewardPerLevel><item>
            <Range value='(1,1)'/><FinishRewardId value='FinishR'/>
            <DamageRewards><item><key value='100'/><value value='DmgR'/></item></DamageRewards>
            <GuildRankRewards><item><key value='1'/><value value='FinishR'/></item></GuildRankRewards>
            <PlayerRankRewards><item><ConditionRange value='(1,10)'/><RewardId value='RankR'/></item></PlayerRankRewards>
            <PlayerRankPercentRewards><item><ConditionRange value='(0,100)'/><RewardId value='PctR'/></item></PlayerRankPercentRewards>
          </item></RewardPerLevel>
          <RewardItems>
            <item><key value='FinishR'/><value><key value='%s'/><value value='%d'/></value></item>
            <item><key value='DmgR'/><value><key value='%s'/><value value='%d'/></value></item>
            <item><key value='RankR'/><value><key value='%s'/><value value='%d'/></value></item>
            <item><key value='PctR'/><value><key value='%s'/><value value='%d'/></value></item>
          </RewardItems>
        </WorldBossInfo></allm>
        """.formatted(itemA, qtyA, itemB, qtyB, itemA, qtyA, itemB, qtyB);
    return WorldBossXml.read(xml.getBytes(StandardCharsets.UTF_8));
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
