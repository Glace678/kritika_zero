/* 【模块职责】红队实弹与 Fuzz 回归验证 L063 衣柜（AVATAR/AVATAR_LOOK）、宠物（PET）与快捷栏装绑守卫胶囊。
 * 【上游入口与下游输出】驱动 EquipmentActionDao 对照组、Phase3Gear 基线与 L063_Phase3GearBoeGuard 操作隔离临时 SQLite 库。
 * 【线程模型与不变量】覆盖三路径穿戴置 1、替换/卸下维持 1、大小写兼容、非装绑维持 0、事务回滚原子性、缺列兼容及 200 轮随机 Fuzz。
 * 【修改后的验证入口】构建 server-source/build.py 后以 java -ea org.jfzr.redteam.fuzz.L063_EquipmentSwapStatFuzzTest_Phase3Boe 运行。
 */
package org.jfzr.redteam.fuzz;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Comparator;
import java.util.Random;
import org.jfzr.data.Database;
import org.jfzr.data.dao.EquipmentActionDao;
import org.jfzr.economy.TradeModels;
import org.jfzr.feature.Phase3Gear;
import org.jfzr.feature.WriteTxn;
import org.jfzr.protocol.EquipmentActionCodec;
import org.jfzr.redteam.guards.L063_Phase3GearBoeGuard;
import org.jfzr.util.SlotKey;

public final class L063_EquipmentSwapStatFuzzTest_Phase3Boe {
  private static final int AVATAR_BAG_TAB = 4;
  private static final int PET_BAG_TAB = 5;
  private static final int FUZZ_ROUNDS = 200;
  private static final String PAST = "2000-01-01 00:00:00";

  private record ItemSpec(
      long invId, int wearTab, int wearSlot, int bagTab, int bagSlot, long rowId, String itemId,
      String bindType, boolean isBoe) {}

  private L063_EquipmentSwapStatFuzzTest_Phase3Boe() {}

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("jfzr-l063-phase3-boe-fuzz-");
    try {
      verifyPurePredicateMatrix();
      verifyControlGroupBasicEquip(tempDir.resolve("control.db"));
      verifyUnwiredBypassAndGuardedThreePaths(tempDir.resolve("paths.db"));
      verifyRollbackAndValidationAtomicity(tempDir.resolve("rollback.db"));
      verifyMinimalSchemaCompatibility(tempDir.resolve("minimal-no-bind.db"), true);
      verifyMinimalSchemaCompatibility(tempDir.resolve("minimal-no-bound.db"), false);
      verifyDeterministic200RoundFuzz(tempDir.resolve("fuzz200.db"));
      System.out.println("PASS L063_EquipmentSwapStatFuzzTest_Phase3Boe");
    } finally {
      deleteRecursively(tempDir);
    }
  }

  private static void verifyPurePredicateMatrix() {
    require(L063_Phase3GearBoeGuard.isBindOnEquip("BIND_ON_EQUIP"), "exact BOE must match");
    require(L063_Phase3GearBoeGuard.isBindOnEquip("bind_on_equip"), "lowercase BOE must match");
    require(L063_Phase3GearBoeGuard.isBindOnEquip("  Bind_On_Equip \t "), "trimmed BOE must match");
    require(!L063_Phase3GearBoeGuard.isBindOnEquip("NONE"), "NONE must not match");
    require(!L063_Phase3GearBoeGuard.isBindOnEquip("BIND_ON_PICKUP"), "BOP must not match");
    require(!L063_Phase3GearBoeGuard.isBindOnEquip(""), "empty must not match");
    require(!L063_Phase3GearBoeGuard.isBindOnEquip("   "), "blank must not match");
    require(!L063_Phase3GearBoeGuard.isBindOnEquip(null), "null must not match");
    require(!L063_Phase3GearBoeGuard.isBindOnEquip("BIND_ON_EQUIP_2"), "suffix must not match");
  }

  private static void verifyControlGroupBasicEquip(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      seedFullSchema(db, true, true);
      var dao = new EquipmentActionDao(db);
      insertInv(db, 1001L, 1L, 4, 0, 1L, "BASIC_BOE_HELM", "");
      dao.change(1L, new EquipmentActionCodec.Request("BASIC", 0, "EQUIPMENT_TAB", 0), true);
      assertState(db, 1001L, 1, 1, "[CONTROL-BASIC] BOE equip must set (1,1)");
      dao.change(1L, new EquipmentActionCodec.Request("BASIC", 0, "EQUIPMENT_TAB", 0), false);
      assertState(db, 1001L, 0, 1, "[CONTROL-BASIC] BOE unequip must keep (0,1)");
    }
  }

  private static void verifyUnwiredBypassAndGuardedThreePaths(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      seedFullSchema(db, true, true);
      verifyUnwiredBypass(db);
      verifyGuardedPath(db, 1, 1, AVATAR_BAG_TAB, 2001L, 10L, "AVATAR_BOE_HEAD", 2002L, 11L,
          "AVATAR_BOE_HEAD_LOWER", 2003L, 12L, "AVATAR_NONE_HEAD", 2004L, 13L, "AVATAR_BOP_HEAD");
      verifyGuardedPath(db, 2, 1, AVATAR_BAG_TAB, 2101L, 10L, "AVATAR_BOE_HEAD", 2102L, 11L,
          "AVATAR_BOE_HEAD_LOWER", 2103L, 12L, "AVATAR_NONE_HEAD", 2104L, 13L, "AVATAR_BOP_HEAD");
      verifyGuardedPath(db, 3, 0, PET_BAG_TAB, 2201L, 20L, "PET_BOE_FOX", 2202L, 21L,
          "PET_BOE_FOX_LOWER", 2203L, 22L, "PET_NONE_FOX", 2204L, 23L, "PET_BOP_FOX");
      verifyQuickSlotThreeArgOverloadAndIsolation(db);
    }
  }

  private static void verifyUnwiredBypass(Database db) throws Exception {
    insertInv(db, 1901L, 1L, AVATAR_BAG_TAB, 0, 10L, "AVATAR_BOE_HEAD", "");
    Phase3Gear.change(db, 1L, new EquipmentActionCodec.Request("AVATAR", 1, "AVATAR_TAB", 0), true);
    assertState(db, 1901L, 1, 0, "unwired Phase3Gear AVATAR baseline bypass keeps is_bound=0");
    Phase3Gear.change(db, 1L, new EquipmentActionCodec.Request("AVATAR", 1, "AVATAR_TAB", 0), false);
    assertState(db, 1901L, 0, 0, "unwired Phase3Gear AVATAR unequip keeps is_bound=0");

    Phase3Gear.change(db, 1L, new EquipmentActionCodec.Request("AVATAR_LOOK", 1, "AVATAR_TAB", 0), true);
    assertState(db, 1901L, 1, 0, "unwired Phase3Gear AVATAR_LOOK baseline bypass keeps is_bound=0");
    Phase3Gear.change(db, 1L, new EquipmentActionCodec.Request("AVATAR_LOOK", 1, "AVATAR_TAB", 0), false);
    assertState(db, 1901L, 0, 0, "unwired Phase3Gear AVATAR_LOOK unequip keeps is_bound=0");

    insertInv(db, 1902L, 1L, PET_BAG_TAB, 0, 20L, "PET_BOE_FOX", "");
    Phase3Gear.change(db, 1L, new EquipmentActionCodec.Request("PET", 0, "PET_TAB", 0), true);
    assertState(db, 1902L, 1, 0, "unwired Phase3Gear PET baseline bypass keeps is_bound=0");
    Phase3Gear.change(db, 1L, new EquipmentActionCodec.Request("PET", 0, "PET_TAB", 0), false);
    exec(db, "DELETE FROM character_inventory WHERE id IN (1901, 1902)");
  }

  private static void verifyGuardedPath(
      Database db, int wearTab, int wearSlot, int bagTab,
      long boeId, long boeRow, String boeCode,
      long lowerId, long lowerRow, String lowerCode,
      long noneId, long noneRow, String noneCode,
      long bopId, long bopRow, String bopCode) throws Exception {
    insertInv(db, boeId, 1L, bagTab, 0, boeRow, boeCode, "");
    insertInv(db, lowerId, 1L, bagTab, 1, lowerRow, lowerCode, "");
    insertInv(db, noneId, 1L, bagTab, 2, noneRow, noneCode, "");
    insertInv(db, bopId, 1L, bagTab, 3, bopRow, bopCode, "");

    String invTabName = wearTab == 3 ? "PET_TAB" : "AVATAR_TAB";
    // 1. 穿戴 BIND_ON_EQUIP 置 (1,1) 且立即被交易守卫拦截
    guardedEquipOrSwap(db, 1L, wearTab, wearSlot, bagTab, 0, boeId, boeRow, boeCode, false);
    assertState(db, boeId, 1, 1, "tab=" + wearTab + " BOE equip must set (1,1)");
    require(!TradeModels.isTradable("BIND_ON_EQUIP", invTabName, true),
        "bound BOE must be blocked by TradeModels.isTradable");
    require(TradeModels.isInstanceBoundForTrade("BIND_ON_EQUIP", 1, 0),
        "bound BOE must be blocked by TradeModels.isInstanceBoundForTrade");

    // 2. 用小写 bind_on_equip 替换：旧件回包维持 (0,1)，新件置 (1,1)
    guardedEquipOrSwap(db, 1L, wearTab, wearSlot, bagTab, 1, lowerId, lowerRow, lowerCode, false);
    assertState(db, boeId, 0, 1, "tab=" + wearTab + " displaced BOE must keep (0,1)");
    assertState(db, lowerId, 1, 1, "tab=" + wearTab + " lowercase bind_on_equip must set (1,1)");

    // 3. 卸下维持 (0,1)
    guardedUnequip(db, 1L, wearTab, wearSlot, bagTab, 1, lowerId);
    assertState(db, lowerId, 0, 1, "tab=" + wearTab + " unequipped BOE must keep (0,1)");

    // 4. 非装绑 NONE 与 BIND_ON_PICKUP 穿戴与卸下维持 is_bound=0
    guardedEquipOrSwap(db, 1L, wearTab, wearSlot, bagTab, 2, noneId, noneRow, noneCode, false);
    assertState(db, noneId, 1, 0, "tab=" + wearTab + " NONE item must keep is_bound=0");
    guardedEquipOrSwap(db, 1L, wearTab, wearSlot, bagTab, 3, bopId, bopRow, bopCode, false);
    assertState(db, noneId, 0, 0, "tab=" + wearTab + " displaced NONE must keep is_bound=0");
    assertState(db, bopId, 1, 0, "tab=" + wearTab + " BOP item must keep is_bound=0");
    guardedUnequip(db, 1L, wearTab, wearSlot, bagTab, 3, bopId);
    assertState(db, bopId, 0, 0, "tab=" + wearTab + " unequipped BOP must keep is_bound=0");
    exec(db, "DELETE FROM character_inventory WHERE id IN ("
        + boeId + "," + lowerId + "," + noneId + "," + bopId + ")");
  }

  private static void verifyQuickSlotThreeArgOverloadAndIsolation(Database db) throws Exception {
    insertInv(db, 2301L, 1L, AVATAR_BAG_TAB, 0, 10L, "AVATAR_BOE_HEAD", "");
    insertInv(db, 2302L, 1L, AVATAR_BAG_TAB, 1, 0L, "AVATAR_BOE_HEAD", "");
    try (Connection conn = db.open(); WriteTxn tx = new WriteTxn(conn)) {
      // 未穿戴（equipped=0）与错误角色 ID 不得误绑
      require(!L063_Phase3GearBoeGuard.applyBindOnEquip(conn, 1L, 2301L, 10L, "AVATAR_BOE_HEAD"),
          "unequipped item must not be bound");
      require(!L063_Phase3GearBoeGuard.applyBindOnEquip(conn, 1L, 2301L),
          "3-arg overload must not bind unequipped item");
      // 模拟 P12TownAvatarQuickSlotService.swapSingleAvatar 写 equipped=1 后 1 行接线
      markEquippedInTx(conn, 1L, 2301L, AVATAR_BAG_TAB, 0);
      require(!L063_Phase3GearBoeGuard.applyBindOnEquip(conn, 999L, 2301L),
          "wrong characterId must not bind foreign instance");
      require(L063_Phase3GearBoeGuard.applyBindOnEquip(conn, 1L, 2301L),
          "3-arg overload must bind equipped BOE avatar");
      // 兼容 item_row_id=0 按 Id 回退匹配
      markEquippedInTx(conn, 1L, 2302L, AVATAR_BAG_TAB, 1);
      require(L063_Phase3GearBoeGuard.applyBindOnEquip(conn, 1L, 2302L),
          "3-arg overload with item_row_id=0 must resolve by item_id");
      tx.commit();
    }
    assertState(db, 2301L, 1, 1, "quickslot 3-arg overload must persist (1,1)");
    assertState(db, 2302L, 1, 1, "quickslot item_row_id=0 fallback must persist (1,1)");
  }

  private static void verifyRollbackAndValidationAtomicity(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      seedFullSchema(db, true, true);
      insertInv(db, 3001L, 1L, AVATAR_BAG_TAB, 0, 10L, "AVATAR_BOE_HEAD", "");
      insertInv(db, 3002L, 1L, AVATAR_BAG_TAB, 1, 14L, "AVATAR_BOE_HIGH_LVL", "");
      insertInv(db, 3003L, 1L, AVATAR_BAG_TAB, 2, 10L, "AVATAR_BOE_HEAD", PAST);

      // 1. 同事务 applyBindOnEquip 成功后，后续 saveWornSlot 抛异常触发 WriteTxn 回滚
      boolean threw = false;
      try {
        guardedEquipOrSwap(db, 1L, 1, 1, AVATAR_BAG_TAB, 0, 3001L, 10L, "AVATAR_BOE_HEAD", true);
      } catch (IllegalStateException expected) {
        threw = true;
      }
      require(threw, "simulated saveWornSlot failure must throw");
      assertState(db, 3001L, 0, 0, "WriteTxn rollback must revert both equipped and is_bound to (0,0)");

      // 2. 校验失败（等级不足 / 已过期）保持 (0,0)
      expectIllegalArgument(
          () -> Phase3Gear.change(db, 1L,
              new EquipmentActionCodec.Request("AVATAR", 1, "AVATAR_TAB", 1), true),
          "high-level BOE avatar must fail validation");
      assertState(db, 3002L, 0, 0, "level-mismatch failure must keep (0,0)");

      expectIllegalArgument(
          () -> Phase3Gear.change(db, 1L,
              new EquipmentActionCodec.Request("AVATAR", 1, "AVATAR_TAB", 2), true),
          "expired BOE avatar must fail validation");
      assertState(db, 3003L, 0, 0, "expired failure must keep (0,0)");
    }
  }

  private static void verifyMinimalSchemaCompatibility(Path dbPath, boolean omitBindType)
      throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      seedFullSchema(db, !omitBindType, omitBindType);
      try (Connection conn = db.open(); WriteTxn tx = new WriteTxn(conn)) {
        String insertSql = omitBindType
            ? "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,"
                + "item_id,item_row_id,stack_count,equipped,tab,expire_time,is_bound)"
                + " VALUES(4001,1,0,0,4001,'AVATAR_BOE_HEAD',10,1,1,4,'',0)"
            : "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,"
                + "item_id,item_row_id,stack_count,equipped,tab,expire_time)"
                + " VALUES(4001,1,0,0,4001,'AVATAR_BOE_HEAD',10,1,1,4,'')";
        try (Statement st = conn.createStatement()) {
          st.execute(insertSql);
        }
        boolean shouldBind = L063_Phase3GearBoeGuard.shouldBindOnEquip(conn, 10L, "AVATAR_BOE_HEAD");
        require(shouldBind != omitBindType, "shouldBindOnEquip must match BindType presence");
        boolean applied5 = L063_Phase3GearBoeGuard.applyBindOnEquip(
            conn, 1L, 4001L, 10L, "AVATAR_BOE_HEAD");
        boolean applied3 = L063_Phase3GearBoeGuard.applyBindOnEquip(conn, 1L, 4001L);
        require(!applied5 && !applied3, "missing column must degrade safely to no-op");
        tx.commit();
      }
      if (omitBindType) {
        assertState(db, 4001L, 1, 0, "missing BindType must leave is_bound=0");
      }
    }
  }

  private static void verifyDeterministic200RoundFuzz(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      seedFullSchema(db, true, true);
      ItemSpec[] items = {
          new ItemSpec(5001L, 1, 1, AVATAR_BAG_TAB, 0, 10L, "AVATAR_BOE_HEAD", "BIND_ON_EQUIP", true),
          new ItemSpec(5002L, 1, 1, AVATAR_BAG_TAB, 1, 11L, "AVATAR_BOE_HEAD_LOWER", " bind_on_equip ", true),
          new ItemSpec(5003L, 1, 1, AVATAR_BAG_TAB, 2, 12L, "AVATAR_NONE_HEAD", "NONE", false),
          new ItemSpec(5004L, 2, 1, AVATAR_BAG_TAB, 3, 10L, "AVATAR_BOE_HEAD", "BIND_ON_EQUIP", true),
          new ItemSpec(5005L, 2, 1, AVATAR_BAG_TAB, 4, 13L, "AVATAR_BOP_HEAD", "BIND_ON_PICKUP", false),
          new ItemSpec(5006L, 3, 0, PET_BAG_TAB, 0, 20L, "PET_BOE_FOX", "BIND_ON_EQUIP", true),
          new ItemSpec(5007L, 3, 0, PET_BAG_TAB, 1, 21L, "PET_BOE_FOX_LOWER", " bind_on_equip ", true),
          new ItemSpec(5008L, 3, 0, PET_BAG_TAB, 2, 22L, "PET_NONE_FOX", "NONE", false)
      };
      for (ItemSpec s : items) {
        insertInv(db, s.invId(), 1L, s.bagTab(), s.bagSlot(), s.rowId(), s.itemId(), "");
      }
      boolean[] expectedEquipped = new boolean[items.length];
      boolean[] expectedBound = new boolean[items.length];
      int[] slotOwner = {-1, -1, -1, -1}; // index by wearTab (1..3)
      int[] curBagSlot = new int[items.length];
      for (int i = 0; i < items.length; i++) {
        curBagSlot[i] = items[i].bagSlot();
      }
      Random rng = new Random(20260417L);
      for (int round = 0; round < FUZZ_ROUNDS; round++) {
        runFuzzStep(db, rng, items, expectedEquipped, expectedBound, slotOwner, curBagSlot);
        for (int i = 0; i < items.length; i++) {
          assertState(db, items[i].invId(), expectedEquipped[i] ? 1 : 0,
              expectedBound[i] ? 1 : 0, "fuzz round=" + round + " item=" + items[i].invId());
        }
      }
    }
  }

  private static void runFuzzStep(
      Database db, Random rng, ItemSpec[] items, boolean[] expectedEquipped,
      boolean[] expectedBound, int[] slotOwner, int[] curBagSlot) throws Exception {
    int idx = rng.nextInt(items.length);
    ItemSpec item = items[idx];
    if (expectedEquipped[idx]) {
      int freeSlot = findFreeSlot(items, expectedEquipped, curBagSlot, item.bagTab());
      guardedUnequip(db, 1L, item.wearTab(), item.wearSlot(), item.bagTab(), freeSlot, item.invId());
      expectedEquipped[idx] = false;
      curBagSlot[idx] = freeSlot;
      slotOwner[item.wearTab()] = -1;
      return;
    }
    boolean failTx = rng.nextInt(5) == 0;
    try {
      guardedEquipOrSwap(db, 1L, item.wearTab(), item.wearSlot(), item.bagTab(),
          curBagSlot[idx], item.invId(), item.rowId(), item.itemId(), failTx);
      require(!failTx, "failTx=true must throw");
      int prev = slotOwner[item.wearTab()];
      if (prev >= 0) {
        expectedEquipped[prev] = false;
        curBagSlot[prev] = curBagSlot[idx];
      }
      expectedEquipped[idx] = true;
      slotOwner[item.wearTab()] = idx;
      if (item.isBoe()) {
        expectedBound[idx] = true;
      }
    } catch (IllegalStateException expectedRollback) {
      require(failTx, "unexpected rollback when failTx=false");
    }
  }

  private static int findFreeSlot(
      ItemSpec[] items, boolean[] expectedEquipped, int[] curBagSlot, int bagTab) {
    for (int slot = 0; slot < 16; slot++) {
      boolean used = false;
      for (int i = 0; i < items.length; i++) {
        if (!expectedEquipped[i] && items[i].bagTab() == bagTab && curBagSlot[i] == slot) {
          used = true;
          break;
        }
      }
      if (!used) {
        return slot;
      }
    }
    throw new AssertionError("No free bag slot");
  }

  private static void guardedEquipOrSwap(
      Database db, long cid, int wearTab, int wearSlot, int bagTab, int bagSlot,
      long invId, long rowId, String itemId, boolean failAfterGuard) throws Exception {
    try (Connection conn = db.open(); WriteTxn tx = new WriteTxn(conn)) {
      Long oldId = queryWornInstance(conn, cid, wearTab, wearSlot);
      markEquippedInTx(conn, cid, invId, bagTab, bagSlot);
      L063_Phase3GearBoeGuard.applyBindOnEquip(conn, cid, invId, rowId, itemId);
      if (oldId != null) {
        execUpdate(conn, "DELETE FROM p3_worn WHERE character_id=? AND tab=? AND slot=? AND instance=?",
            cid, wearTab, wearSlot, oldId);
        execUpdate(conn,
            "UPDATE character_inventory SET equipped=0,slot_index=?,slot_key=?,tab=?"
                + " WHERE id=? AND character_id=? AND equipped=1",
            bagSlot, SlotKey.of(bagSlot), bagTab, oldId, cid);
      }
      if (failAfterGuard) {
        throw new IllegalStateException("Simulated saveWornSlot failure");
      }
      execUpdate(conn, "INSERT INTO p3_worn(character_id,tab,slot,instance) VALUES(?,?,?,?)",
          cid, wearTab, wearSlot, invId);
      tx.commit();
    }
  }

  private static void guardedUnequip(
      Database db, long cid, int wearTab, int wearSlot, int bagTab, int bagSlot, long invId)
      throws Exception {
    try (Connection conn = db.open(); WriteTxn tx = new WriteTxn(conn)) {
      execUpdate(conn, "DELETE FROM p3_worn WHERE character_id=? AND tab=? AND slot=? AND instance=?",
          cid, wearTab, wearSlot, invId);
      execUpdate(conn,
          "UPDATE character_inventory SET equipped=0,slot_index=?,slot_key=?,tab=?"
              + " WHERE id=? AND character_id=? AND equipped=1",
          bagSlot, SlotKey.of(bagSlot), bagTab, invId, cid);
      tx.commit();
    }
  }

  private static void markEquippedInTx(
      Connection conn, long cid, long invId, int bagTab, int bagSlot) throws SQLException {
    int updated = execUpdate(conn,
        "UPDATE character_inventory SET equipped=1,slot_key=0,slot_index=-1"
            + " WHERE id=? AND character_id=? AND equipped=0 AND tab=? AND slot_index=?",
        invId, cid, bagTab, bagSlot);
    require(updated == 1, "markEquippedInTx must update exactly 1 row for id=" + invId);
  }

  private static Long queryWornInstance(Connection conn, long cid, int wearTab, int wearSlot)
      throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT instance FROM p3_worn WHERE character_id=? AND tab=? AND slot=? LIMIT 1")) {
      ps.setLong(1, cid);
      ps.setInt(2, wearTab);
      ps.setInt(3, wearSlot);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : null;
      }
    }
  }

  private static void seedFullSchema(Database db, boolean withBindType, boolean withIsBound)
      throws Exception {
    String bindCol = withBindType ? ",BindType TEXT" : "";
    String isBoundCol = withIsBound ? ",is_bound INTEGER DEFAULT 0" : "";
    exec(db,
        "CREATE TABLE game_character(id INTEGER PRIMARY KEY,class_id INTEGER,level INTEGER)",
        "CREATE TABLE ClassInfo(row_id INTEGER PRIMARY KEY,Id TEXT,ClassType INTEGER,EquipCategories TEXT)",
        "CREATE TABLE character_inventory_expansion(character_id INTEGER,paid_expand_level INTEGER)",
        "CREATE TABLE InventoryExtendLevelInfo(ExpandLevel INTEGER,SlotSize INTEGER,CashInventoryNumber INTEGER,src_file TEXT)",
        "CREATE TABLE inventory_tab_map(code TEXT,scope TEXT,tab_value INTEGER)",
        "CREATE TABLE equipment_slot_map(slot TEXT,required_unlock TEXT,inventory_tab TEXT,equip_tab TEXT,slot_index INTEGER,tab_index INTEGER,enabled INTEGER)",
        "CREATE TABLE character_quest_equip_unlock(character_id INTEGER,equip_part TEXT,PRIMARY KEY(character_id,equip_part))",
        "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY,Id TEXT" + bindCol
            + ",InventoryTab TEXT,EquipInfo_EquipPart TEXT,EquipInfo_EquipCategory TEXT,"
            + "EquipInfo_LimitLevel TEXT,StatusCondition_key TEXT,EquipInfo_PetInfoId TEXT,"
            + "EquipInfo_EquipmentSetInfoId TEXT,EquipInfo_Status_key TEXT,EquipInfo_Status_value TEXT)",
        "CREATE TABLE character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT,character_id INTEGER,"
            + "slot_key INTEGER,slot_index INTEGER,item_serial INTEGER,item_serial_hi INTEGER DEFAULT 0,"
            + "item_id TEXT,item_row_id INTEGER,grade TEXT DEFAULT 'NORMAL',durability REAL DEFAULT 100,"
            + "stack_count INTEGER DEFAULT 1,enhance_level INTEGER DEFAULT 0,equipped INTEGER DEFAULT 0,"
            + "tab INTEGER,option_choice TEXT DEFAULT '',expire_time TEXT" + isBoundCol + ")",
        "CREATE TABLE character_equipment(character_id INTEGER,slot TEXT,equip_id INTEGER,"
            + "instance_id INTEGER,source TEXT,updated_at TEXT DEFAULT CURRENT_TIMESTAMP,"
            + "PRIMARY KEY(character_id,slot))",
        "CREATE TABLE p3_worn(character_id INTEGER,tab INTEGER,slot INTEGER,instance INTEGER,"
            + "visible INTEGER DEFAULT 1,PRIMARY KEY(character_id,tab,slot))",
        "CREATE TABLE p4_avatar_visibility(character_id INTEGER,tab INTEGER,slot INTEGER,"
            + "visible INTEGER,PRIMARY KEY(character_id,tab,slot))",
        "INSERT INTO game_character VALUES(1,1,20)",
        "INSERT INTO ClassInfo VALUES(1,'WARRIOR',1,'ARMOR|AVATAR_CAT|PET_CAT')",
        "INSERT INTO InventoryExtendLevelInfo VALUES(1,32,0,'GeneralInfo_CN.xml')",
        "INSERT INTO inventory_tab_map VALUES('EQUIPMENT_TAB','ROLE',4),"
            + "('AVATAR_TAB','AVATAR',4),('PET_TAB','PET',5)",
        "INSERT INTO equipment_slot_map VALUES('HEAD','','EQUIPMENT_TAB','BASIC',0,0,1)");
    seedItems(db, withBindType);
  }

  private static void seedItems(Database db, boolean withBindType) throws Exception {
    if (withBindType) {
      exec(db,
          "INSERT INTO ItemInfo VALUES(1,'BASIC_BOE_HELM','BIND_ON_EQUIP','EQUIPMENT_TAB','HEAD','ARMOR','(1,99)','','','','','')",
          "INSERT INTO ItemInfo VALUES(10,'AVATAR_BOE_HEAD','BIND_ON_EQUIP','AVATAR_TAB','HEAD','AVATAR_CAT','(1,99)','','','','','')",
          "INSERT INTO ItemInfo VALUES(11,'AVATAR_BOE_HEAD_LOWER',' bind_on_equip ','AVATAR_TAB','HEAD','AVATAR_CAT','(1,99)','','','','','')",
          "INSERT INTO ItemInfo VALUES(12,'AVATAR_NONE_HEAD','NONE','AVATAR_TAB','HEAD','AVATAR_CAT','(1,99)','','','','','')",
          "INSERT INTO ItemInfo VALUES(13,'AVATAR_BOP_HEAD','BIND_ON_PICKUP','AVATAR_TAB','HEAD','AVATAR_CAT','(1,99)','','','','','')",
          "INSERT INTO ItemInfo VALUES(14,'AVATAR_BOE_HIGH_LVL','BIND_ON_EQUIP','AVATAR_TAB','HEAD','AVATAR_CAT','(60,99)','','','','','')",
          "INSERT INTO ItemInfo VALUES(20,'PET_BOE_FOX','BIND_ON_EQUIP','PET_TAB','PET','PET_CAT','(1,99)','','PET_FOX_01','','','')",
          "INSERT INTO ItemInfo VALUES(21,'PET_BOE_FOX_LOWER',' bind_on_equip ','PET_TAB','PET','PET_CAT','(1,99)','','PET_FOX_02','','','')",
          "INSERT INTO ItemInfo VALUES(22,'PET_NONE_FOX','NONE','PET_TAB','PET','PET_CAT','(1,99)','','PET_FOX_03','','','')",
          "INSERT INTO ItemInfo VALUES(23,'PET_BOP_FOX','BIND_ON_PICKUP','PET_TAB','PET','PET_CAT','(1,99)','','PET_FOX_04','','','')");
      return;
    }
    exec(db,
        "INSERT INTO ItemInfo VALUES(10,'AVATAR_BOE_HEAD','AVATAR_TAB','HEAD','AVATAR_CAT','(1,99)','','','','','')");
  }

  private static void insertInv(
      Database db, long id, long cid, int tab, int slot, long rowId, String itemId, String expire)
      throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,"
                + "item_id,item_row_id,stack_count,equipped,tab,expire_time,is_bound)"
                + " VALUES(?,?,?,?,?,?,?,1,0,?,?,0)")) {
      ps.setLong(1, id);
      ps.setLong(2, cid);
      ps.setInt(3, SlotKey.of(slot));
      ps.setInt(4, slot);
      ps.setLong(5, id);
      ps.setString(6, itemId);
      ps.setLong(7, rowId);
      ps.setInt(8, tab);
      ps.setString(9, expire);
      ps.executeUpdate();
    }
  }

  private static void assertState(
      Database db, long id, long expectedEquipped, long expectedBound, String msg)
      throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "SELECT equipped, is_bound FROM character_inventory WHERE id=?")) {
      ps.setLong(1, id);
      try (ResultSet rs = ps.executeQuery()) {
        require(rs.next(), msg + " (missing row id=" + id + ")");
        long eq = rs.getLong(1);
        long bnd = rs.getLong(2);
        require(eq == expectedEquipped && bnd == expectedBound,
            msg + " expected=(" + expectedEquipped + "," + expectedBound
                + ") actual=(" + eq + "," + bnd + ")");
      }
    }
  }

  private static int execUpdate(Connection conn, String sql, Object... args) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      return ps.executeUpdate();
    }
  }

  private static void exec(Database db, String... statements) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      for (String sql : statements) {
        st.execute(sql);
      }
    }
  }

  private static void expectIllegalArgument(Runnable action, String message) {
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      return;
    } catch (IllegalStateException wrapped) {
      if (wrapped.getCause() instanceof IllegalArgumentException) {
        return;
      }
      throw new AssertionError(message + " (unexpected cause: " + wrapped.getCause() + ")", wrapped);
    }
    throw new AssertionError(message + " (succeeded unexpectedly)");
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
    try (var walk = Files.walk(root)) {
      for (Path p : walk.sorted(Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(p);
      }
    }
  }
}
