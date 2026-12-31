// 【模块职责】验证 L014 账号级宠物状态锁仲裁器与 0x9912/0xDF8A 宠物保管箱全链路不变量。
// 【上游入口与下游输出】直接测试 org.jfzr.expansion.l014.L014PetMutexArbiter 与 L014PetStorageService，使用独立临时 SQLite 库。
// 【线程模型与不变量】覆盖跨角色复派、图鉴态兜底、改造/售卖拦截、petIndex 映射、0xDF8A 越权/并发双领/满包回滚与 0x9912 编解码。
// 【修改后的验证入口】先执行 JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py，再编译运行本测试类。

package org.jfzr.expansion;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.expansion.l014.L014PetMutexArbiter;
import org.jfzr.expansion.l014.L014PetMutexArbiter.BusyReason;
import org.jfzr.expansion.l014.L014PetMutexArbiter.MutexViolationException;
import org.jfzr.expansion.l014.L014PetStorageService;
import org.jfzr.expansion.l014.L014PetStorageService.ClaimResult;
import org.jfzr.expansion.l014.L014PetStorageService.EnqueueResult;
import org.jfzr.expansion.l014.L014PetStorageService.StorageEntry;
import org.jfzr.expansion.l014.L014PetStorageService.StorageStatus;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;

public final class L014PetMutexAndStorageTest {
  private static final long ACCOUNT_A = 100L;
  private static final long ACCOUNT_B = 200L;
  private static final long CHAR_A1 = 1001L;
  private static final long CHAR_A2 = 1002L;
  private static final long CHAR_B1 = 2001L;

  private static int assertions;

  private L014PetMutexAndStorageTest() {}

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l014-pet-mutex-storage-");
    Path dbPath = tempDir.resolve("l014.sqlite");
    var solo = SoloBalance.from(new Properties());
    try (Database db = new Database(dbPath.toString(), solo)) {
      seedBaseSchema(db);
      L014PetStorageService.ensureSchema(db);

      testCrossCharacterAccountExpeditionMutex(db);
      testSameSpeciesDifferentSerialAndSoftDeleteMutex(db);
      testCollectionZeroSerialFallbackOnNewInstance(db);
      testMutationAndSellableSlotBlocking(db);
      testResolvePetSerialByIndexAndBusyGuard(db);
      testKriPetGrowthIndexMapping(db);
      testStorageEnqueueValidationAndMaxLimit(db);
      testDeleteOrClaim0xDF8AValidationAndSingleLedger(db);
      testProductionSchemaClaim0xDF8AAndSavepointFullBagRollback(tempDir);
      testConcurrentDoubleClaim0xDF8A(db);
      testWireRoundTrip0x9912And0x911E();
    }
    System.out.println("L014PetMutexAndStorageTest PASS assertions=" + assertions);
  }

  private static void seedBaseSchema(Database db) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE game_character("
              + "id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL, name TEXT NOT NULL,"
              + " delete_at TEXT)");
      st.execute("INSERT INTO game_character VALUES(1001, 100, 'Alpha1', NULL)");
      st.execute("INSERT INTO game_character VALUES(1002, 100, 'Alpha2', NULL)");
      st.execute("INSERT INTO game_character VALUES(2001, 200, 'Beta1', NULL)");

      st.execute(
          "CREATE TABLE p4_account_collection("
              + "account_id INTEGER NOT NULL, category TEXT NOT NULL, collection_id TEXT NOT NULL,"
              + " PRIMARY KEY(account_id, category, collection_id))");
      st.execute("INSERT INTO p4_account_collection VALUES(100, 'PET', 'Pet_Phoenix')");
      st.execute("INSERT INTO p4_account_collection VALUES(100, 'PET', 'Pet_Wolf')");

      st.execute(
          "CREATE TABLE p9_explore_pet_binding("
              + "owner INTEGER NOT NULL, slot INTEGER NOT NULL, pet_id TEXT NOT NULL,"
              + " pet_serial INTEGER NOT NULL, repeat_count INTEGER NOT NULL DEFAULT 0,"
              + " PRIMARY KEY(owner, slot), UNIQUE(owner, pet_id))");

      st.execute(
          "CREATE TABLE p19_pet_instance("
              + "pet_serial INTEGER PRIMARY KEY, character_id INTEGER NOT NULL,"
              + " pet_id TEXT NOT NULL, level INTEGER NOT NULL DEFAULT 1,"
              + " summoned INTEGER NOT NULL DEFAULT 0)");

      st.execute(
          "CREATE TABLE p19_servant_ride_state("
              + "character_id INTEGER PRIMARY KEY, servant_id TEXT NOT NULL,"
              + " servant_serial INTEGER NOT NULL, riding INTEGER NOT NULL)");

      st.execute(
          "CREATE TABLE character_inventory("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL,"
              + " slot_index INTEGER NOT NULL, item_serial INTEGER DEFAULT 0,"
              + " item_id TEXT NOT NULL, stack_count INTEGER NOT NULL DEFAULT 1,"
              + " equipped INTEGER NOT NULL DEFAULT 0, tab INTEGER NOT NULL DEFAULT 2)");

      st.execute(
          "CREATE TABLE p9_goods("
              + "owner INTEGER NOT NULL, item TEXT NOT NULL, n INTEGER NOT NULL,"
              + " PRIMARY KEY(owner, item))");
    }
  }

  private static void testCrossCharacterAccountExpeditionMutex(Database db) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      // CHAR_A1 派出 Pet_Phoenix 远征
      st.execute("INSERT INTO p9_explore_pet_binding VALUES(1001, 0, 'Pet_Phoenix', 50001, 0)");

      // 同账号 CHAR_A2 尝试改造/复派 Pet_Phoenix 必须被拦截
      expectMutexViolation(
          () -> L014PetMutexArbiter.assertPetIdleForMutation(conn, CHAR_A2, "Pet_Phoenix", 50001L),
          BusyReason.EXPEDITION,
          "cross-char expedition mutex by petId+serial");

      // 账号级图鉴选宠应跳过 Pet_Phoenix，选出空闲的 Pet_Wolf
      var picked = L014PetMutexArbiter.pickAccountAvailablePet(conn, CHAR_A2);
      check(picked.isPresent() && "Pet_Wolf".equals(picked.get()), "account pick skips busy pet");

      // CHAR_A1 再出战 Pet_Wolf -> CHAR_A2 无可用宠物
      st.execute("INSERT INTO p19_pet_instance VALUES(50002, 1001, 'Pet_Wolf', 10, 1)");
      check(
          L014PetMutexArbiter.pickAccountAvailablePet(conn, CHAR_A2).isEmpty(),
          "account pick empty when all account pets busy");
      expectMutexViolation(
          () -> L014PetMutexArbiter.assertPetIdleForMutation(conn, CHAR_A2, "Pet_Wolf", 50002L),
          BusyReason.SUMMONED,
          "cross-char summoned mutex blocks sibling char");

      // 不同账号 CHAR_B1 不受 ACCOUNT_A 锁影响
      L014PetMutexArbiter.assertPetIdleForMutation(conn, CHAR_B1, "Pet_Phoenix", 50001L);
      assertions++;

      // 清理并验证恢复空闲
      st.execute("DELETE FROM p9_explore_pet_binding");
      st.execute("UPDATE p19_pet_instance SET summoned = 0 WHERE pet_serial = 50002");
      L014PetMutexArbiter.assertPetIdleForMutation(conn, CHAR_A2, "Pet_Phoenix", 50001L);
      L014PetMutexArbiter.assertPetIdleForMutation(conn, CHAR_A2, "Pet_Wolf", 50002L);
      assertions += 2;
    }
  }

  private static void testSameSpeciesDifferentSerialAndSoftDeleteMutex(Database db)
      throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      // 同账号两只同 pet_id ('Pet_Phoenix') 但不同 pet_serial (51001 远征, 51002 空闲)
      st.execute("INSERT INTO p9_explore_pet_binding VALUES(1001, 0, 'Pet_Phoenix', 51001, 0)");

      // 51001 自身必须被拦截
      expectMutexViolation(
          () -> L014PetMutexArbiter.assertPetIdleForMutation(conn, CHAR_A2, "Pet_Phoenix", 51001L),
          BusyReason.EXPEDITION,
          "same-species busy serial=51001 blocked");

      // 同类另一只不同 serial=51002 绝不能误锁
      L014PetMutexArbiter.assertPetIdleForMutation(conn, CHAR_A2, "Pet_Phoenix", 51002L);
      assertions++;

      // 软删 CHAR_A1（delete_at 非空）后，其残留远征绑定仍必须拦截同账号 CHAR_A2
      st.execute("UPDATE game_character SET delete_at = '2026-01-01 00:00:00' WHERE id = 1001");
      expectMutexViolation(
          () -> L014PetMutexArbiter.assertPetIdleForMutation(conn, CHAR_A2, "Pet_Phoenix", 51001L),
          BusyReason.EXPEDITION,
          "soft-deleted character residual expedition binding still blocks sibling character");

      // 恢复 CHAR_A1 状态并清理绑定
      st.execute("UPDATE game_character SET delete_at = NULL WHERE id = 1001");
      st.execute("DELETE FROM p9_explore_pet_binding");
    }
  }

  private static void testCollectionZeroSerialFallbackOnNewInstance(Database db) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      // 图鉴态（pet_serial == 0）派出探险后，同账号领养了新的正数 serial 实例
      st.execute("INSERT INTO p9_explore_pet_binding VALUES(1001, 0, 'Pet_Phoenix', 0, 0)");
      st.execute("INSERT INTO p19_pet_instance VALUES(88001, 1002, 'Pet_Phoenix', 1, 0)");

      // 仅传新实例 petSerial（petId 为空）也必须通过反查 pet_id 兜底命中图鉴态远征
      expectMutexViolation(
          () -> L014PetMutexArbiter.assertPetIdleForMutation(conn, CHAR_A2, "", 88001L),
          BusyReason.EXPEDITION,
          "collection-only serial=0 expedition caught via pet_id fallback when only new serial passed");

      expectMutexViolation(
          () -> L014PetMutexArbiter.assertPetIdleForMutation(conn, CHAR_A2, "Pet_Phoenix", 88001L),
          BusyReason.EXPEDITION,
          "collection-only serial=0 expedition caught via pet_id with new serial");

      st.execute("DELETE FROM p9_explore_pet_binding");
      st.execute("DELETE FROM p19_pet_instance WHERE pet_serial = 88001");
    }
  }

  private static void testMutationAndSellableSlotBlocking(Database db) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      // 准备背包槽位：slot 0=Pet_Phoenix(serial=70001), slot 1=Pet_Wolf(serial=50002), slot 2=普通材料
      st.execute(
          "INSERT INTO character_inventory(character_id, slot_index, item_serial, item_id, stack_count, tab)"
              + " VALUES(1001, 0, 70001, 'Pet_Phoenix', 1, 6)");
      st.execute(
          "INSERT INTO character_inventory(character_id, slot_index, item_serial, item_id, stack_count, tab)"
              + " VALUES(1001, 1, 50002, 'Pet_Wolf', 1, 6)");
      st.execute(
          "INSERT INTO character_inventory(character_id, slot_index, item_serial, item_id, stack_count, tab)"
              + " VALUES(1001, 2, 0, 'Enhance_Stone', 10, 2)");

      // 1) 远征态不可出售
      st.execute("INSERT INTO p9_explore_pet_binding VALUES(1001, 0, 'Pet_Phoenix', 70001, 0)");
      expectMutexViolation(
          () -> L014PetMutexArbiter.assertInventorySlotSellable(conn, CHAR_A1, 6, 0),
          BusyReason.EXPEDITION,
          "0xFA1F sell blocks expedition pet");
      st.execute("DELETE FROM p9_explore_pet_binding");

      // 2) 出战态不可出售
      st.execute("UPDATE p19_pet_instance SET summoned = 1 WHERE pet_serial = 50002");
      expectMutexViolation(
          () -> L014PetMutexArbiter.assertInventorySlotSellable(conn, CHAR_A1, 1),
          BusyReason.SUMMONED,
          "0xFA1F sell blocks summoned pet");
      st.execute("UPDATE p19_pet_instance SET summoned = 0 WHERE pet_serial = 50002");

      // 3) 同账号另一角色乘骑态也不可出售
      st.execute("INSERT INTO p19_servant_ride_state VALUES(1002, 'Pet_Phoenix', 70001, 1)");
      expectMutexViolation(
          () -> L014PetMutexArbiter.assertInventorySlotSellable(conn, CHAR_A1, 6, 0),
          BusyReason.RIDING,
          "0xFA1F sell blocks riding pet on sibling character");
      st.execute("DELETE FROM p19_servant_ride_state");

      // 4) 空闲宠物与普通材料均允许出售
      L014PetMutexArbiter.assertInventorySlotSellable(conn, CHAR_A1, 6, 0);
      L014PetMutexArbiter.assertInventorySlotSellable(conn, CHAR_A1, 2, 2);
      assertions += 2;

      // 5) 禁止 tabCategory = -1 跨页签查询
      boolean negativeTabRejected = false;
      try {
        L014PetMutexArbiter.assertInventorySlotSellable(conn, CHAR_A1, -1, 0);
      } catch (IllegalArgumentException expected) {
        negativeTabRejected = true;
      }
      check(negativeTabRejected, "assertInventorySlotSellable rejects tabCategory=-1");

      // 6) equipped = 1 的已装备行不触发售卖拦截
      st.execute(
          "INSERT INTO character_inventory(character_id, slot_index, item_serial, item_id, stack_count, equipped, tab)"
              + " VALUES(1001, 5, 70099, 'Pet_Phoenix', 1, 1, 6)");
      st.execute("INSERT INTO p9_explore_pet_binding VALUES(1001, 1, 'Pet_Phoenix', 70099, 0)");
      L014PetMutexArbiter.assertInventorySlotSellable(conn, CHAR_A1, 6, 5);
      assertions++;
      st.execute("DELETE FROM p9_explore_pet_binding WHERE slot = 1");
      st.execute("DELETE FROM character_inventory WHERE item_serial = 70099");
    }
  }

  private static void testResolvePetSerialByIndexAndBusyGuard(Database db) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute("DELETE FROM p19_pet_instance");
      st.execute("INSERT INTO p19_pet_instance VALUES(90000000001, 1001, 'Pet_Phoenix', 20, 0)");
      st.execute("INSERT INTO p19_pet_instance VALUES(90000000002, 1001, 'Pet_Wolf', 15, 0)");

      long serial0 = L014PetMutexArbiter.resolvePetSerialByIndex(conn, CHAR_A1, 0);
      long serial1 = L014PetMutexArbiter.resolvePetSerialByIndex(conn, CHAR_A1, 1);
      long serialMissing = L014PetMutexArbiter.resolvePetSerialByIndex(conn, CHAR_A1, 5);
      check(serial0 == 90000000001L, "petIndex 0 resolves to 64-bit serial");
      check(serial1 == 90000000002L, "petIndex 1 resolves to second 64-bit serial");
      check(serialMissing == 0L, "out-of-range petIndex resolves to 0L");

      // 结合远征绑定验证：远征表存的是 64 位 serial，解析后可准确拦截
      st.execute("INSERT INTO p9_explore_pet_binding VALUES(1001, 0, 'Pet_Wolf', 90000000002, 0)");
      var ref1 = L014PetMutexArbiter.resolvePetRefByIndex(conn, CHAR_A1, 1).orElseThrow();
      expectMutexViolation(
          () ->
              L014PetMutexArbiter.assertPetIdleForMutation(
                  conn, CHAR_A1, ref1.petId(), ref1.petSerial()),
          BusyReason.EXPEDITION,
          "resolved petIndex hits 64-bit expedition binding");

      st.execute("DELETE FROM p9_explore_pet_binding");
    }
  }

  private static void testKriPetGrowthIndexMapping(Database db) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE IF NOT EXISTS p12_kripet_growth("
              + "character_id INTEGER NOT NULL, pet_index INTEGER NOT NULL,"
              + " stage INTEGER NOT NULL DEFAULT 0, exp INTEGER NOT NULL DEFAULT 0,"
              + " max_exp INTEGER NOT NULL DEFAULT 100, updated_at INTEGER NOT NULL DEFAULT 0,"
              + " PRIMARY KEY(character_id, pet_index))");
      // 稀疏活动索引：pet_index = 2 对应第 0 条成长记录，pet_index = 5 对应第 1 条成长记录
      st.execute("INSERT INTO p12_kripet_growth VALUES(1001, 2, 1, 20, 100, 1000)");
      st.execute("INSERT INTO p12_kripet_growth VALUES(1001, 5, 2, 40, 200, 1000)");

      var ref2 = L014PetMutexArbiter.resolvePetRefByIndex(conn, CHAR_A1, 2).orElseThrow();
      var ref5 = L014PetMutexArbiter.resolvePetRefByIndex(conn, CHAR_A1, 5).orElseThrow();
      check(ref2.petSerial() == 90000000001L, "kripet pet_index=2 maps via ordinal 0 to first pet");
      check(ref5.petSerial() == 90000000002L, "kripet pet_index=5 maps via ordinal 1 to second pet");

      st.execute("DROP TABLE p12_kripet_growth");
    }
  }

  private static void testStorageEnqueueValidationAndMaxLimit(Database db) throws Exception {
    try (Connection conn = db.open()) {
      // 参数非法校验：n <= 0, 空 itemId, maxCount <= 0
      EnqueueResult badCount =
          L014PetStorageService.enqueueStorageReward(conn, CHAR_A1, "Mat_A", 0, 2);
      check(badCount.status() == StorageStatus.INVALID_ARGUMENT, "rejects n=0");
      EnqueueResult negCount =
          L014PetStorageService.enqueueStorageReward(conn, CHAR_A1, "Mat_A", -5, 2);
      check(negCount.status() == StorageStatus.INVALID_ARGUMENT, "rejects negative n");
      EnqueueResult blankItem =
          L014PetStorageService.enqueueStorageReward(conn, CHAR_A1, "  ", 1, 2);
      check(blankItem.status() == StorageStatus.INVALID_ARGUMENT, "rejects blank item");

      // 上限 2 条：前 2 次成功，第 3 次返回 STORAGE_FULL 且不写入
      EnqueueResult r1 = L014PetStorageService.enqueueStorageReward(conn, CHAR_A1, "Mat_A", 3, 2);
      EnqueueResult r2 = L014PetStorageService.enqueueStorageReward(conn, CHAR_A1, "Mat_B", 7, 2);
      EnqueueResult r3 = L014PetStorageService.enqueueStorageReward(conn, CHAR_A1, "Mat_C", 1, 2);
      check(r1.status() == StorageStatus.OK && r1.oid() > 0L && r1.currentCount() == 1, "enqueue 1 ok");
      check(r2.status() == StorageStatus.OK && r2.oid() > r1.oid() && r2.currentCount() == 2, "enqueue 2 ok");
      check(r3.status() == StorageStatus.STORAGE_FULL && r3.currentCount() == 2, "enqueue 3 rejected full");
      check(L014PetStorageService.listStorageEntries(conn, CHAR_A1).size() == 2, "storage capped at 2");
    }
  }

  private static void testDeleteOrClaim0xDF8AValidationAndSingleLedger(Database db)
      throws Exception {
    List<StorageEntry> entries;
    try (Connection conn = db.open()) {
      entries = L014PetStorageService.listStorageEntries(conn, CHAR_A1);
    }
    long oid1 = entries.get(0).oid();
    long oid2 = entries.get(1).oid();

    // 1) 负数/零 oid 拒绝
    ClaimResult negOid = L014PetStorageService.deleteOrClaimStorage0xDF8A(db, CHAR_A1, -1L, 1);
    check(negOid.status() == StorageStatus.INVALID_ARGUMENT, "rejects negative oid");
    ClaimResult zeroOid = L014PetStorageService.deleteOrClaimStorage0xDF8A(db, CHAR_A1, 0L, 1);
    check(zeroOid.status() == StorageStatus.INVALID_ARGUMENT, "rejects zero oid");

    // 2) rewardReceive ∉ {0, 1} 拒绝
    ClaimResult badMode = L014PetStorageService.deleteOrClaimStorage0xDF8A(db, CHAR_A1, oid1, 2);
    check(badMode.status() == StorageStatus.INVALID_ARGUMENT, "rejects rewardReceive=2");
    ClaimResult negMode = L014PetStorageService.deleteOrClaimStorage0xDF8A(db, CHAR_A1, oid1, -1);
    check(negMode.status() == StorageStatus.INVALID_ARGUMENT, "rejects rewardReceive=-1");

    // 3) 跨角色越权拒绝（CHAR_A2 / CHAR_B1 尝试领删 CHAR_A1 的记录）
    ClaimResult crossChar = L014PetStorageService.deleteOrClaimStorage0xDF8A(db, CHAR_A2, oid1, 1);
    check(crossChar.status() == StorageStatus.NOT_FOUND_OR_FORBIDDEN, "cross-char claim rejected");
    ClaimResult crossAcct = L014PetStorageService.deleteOrClaimStorage0xDF8A(db, CHAR_B1, oid1, 0);
    check(crossAcct.status() == StorageStatus.NOT_FOUND_OR_FORBIDDEN, "cross-account delete rejected");

    // 4) 仅删除（rewardReceive=0）不发背包且重复删除被拒
    ClaimResult delOnly = L014PetStorageService.deleteOrClaimStorage0xDF8A(db, CHAR_A1, oid1, 0);
    check(delOnly.status() == StorageStatus.OK && !delOnly.rewardReceive(), "delete-only succeeds");
    ClaimResult dupDel = L014PetStorageService.deleteOrClaimStorage0xDF8A(db, CHAR_A1, oid1, 0);
    check(dupDel.status() == StorageStatus.NOT_FOUND_OR_FORBIDDEN, "duplicate delete rejected");

    // 5) 领取（rewardReceive=1）单账本直发 character_inventory（不写 p9_goods）
    ClaimResult claim = L014PetStorageService.deleteOrClaimStorage0xDF8A(db, CHAR_A1, oid2, 1);
    check(
        claim.status() == StorageStatus.OK && "Mat_B".equals(claim.itemId()) && claim.count() == 7,
        "claim succeeds");
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      try (var rs =
          st.executeQuery(
              "SELECT COALESCE(sum(stack_count),0) FROM character_inventory"
                  + " WHERE character_id=1001 AND item_id='Mat_B'")) {
        check(rs.next() && rs.getInt(1) == 7, "Mat_B credited to character_inventory");
      }
      try (var rs =
          st.executeQuery(
              "SELECT COALESCE(sum(n),0) FROM p9_goods WHERE owner=1001 AND item='Mat_B'")) {
        check(rs.next() && rs.getInt(1) == 0, "single-ledger: p9_goods not double-credited");
      }

      // 6) 整型溢出保护（Math.toIntExact）
      st.execute(
          "INSERT INTO p9_pet_storage(oid, owner, kind, n)"
              + " VALUES(99999, 1001, 'Mat_Overflow', 3000000000)");
    }
    ClaimResult overflow =
        L014PetStorageService.deleteOrClaimStorage0xDF8A(db, CHAR_A1, 99999L, 1);
    check(overflow.status() == StorageStatus.QUANTITY_OVERFLOW, "rejects int32 overflow via toIntExact");

    // 7) 满包回滚：背包满时领取失败且保管箱记录保留
    long fullOid;
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute("DELETE FROM p9_pet_storage WHERE oid = 99999");
      st.execute("DELETE FROM character_inventory WHERE character_id = 1002");
      for (int s = 0; s < L014PetStorageService.DEFAULT_TAB_CAPACITY; s++) {
        st.execute(
            "INSERT INTO character_inventory(character_id, slot_index, item_id, stack_count, tab)"
                + " VALUES(1002, "
                + s
                + ", 'Filler_"
                + s
                + "', 1, 3)");
      }
      fullOid =
          L014PetStorageService.enqueueStorageReward(conn, CHAR_A2, "Mat_FullTest", 5, 10).oid();
    }
    ClaimResult invFull = L014PetStorageService.deleteOrClaimStorage0xDF8A(db, CHAR_A2, fullOid, 1);
    check(invFull.status() == StorageStatus.INVENTORY_FULL, "full inventory rejects claim");
    try (Connection conn = db.open()) {
      check(
          L014PetStorageService.listStorageEntries(conn, CHAR_A2).size() == 1,
          "storage row preserved after inventory-full rollback");
    }

    // 8) claimMode 白名单校验
    L014PetStorageService.validateClaimMode(0);
    L014PetStorageService.validateClaimMode(1);
    L014PetStorageService.validateClaimMode(2);
    assertions += 3;
    boolean badClaimModeRejected = false;
    try {
      L014PetStorageService.validateClaimMode(3);
    } catch (IllegalArgumentException expected) {
      badClaimModeRejected = true;
    }
    check(badClaimModeRejected, "claimMode=3 rejected");
  }

  private static void testProductionSchemaClaim0xDF8AAndSavepointFullBagRollback(Path tempDir)
      throws Exception {
    Path prodDbPath = tempDir.resolve("l014-prod-ddl.sqlite");
    var solo = SoloBalance.from(new Properties());
    try (Database prodDb = new Database(prodDbPath.toString(), solo)) {
      L014PetStorageService.ensureSchema(prodDb);
      try (Connection conn = prodDb.open();
          Statement st = conn.createStatement()) {
        st.execute(
            "CREATE TABLE IF NOT EXISTS game_character("
                + "id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL, name TEXT NOT NULL,"
                + " level INTEGER NOT NULL DEFAULT 60)");
        st.execute("INSERT INTO game_character VALUES(1001, 100, 'ProdAlpha1', 60)");
        st.execute("INSERT INTO game_character VALUES(1002, 100, 'ProdAlpha2', 60)");
        // 完整生产 EquipmentMigration.java:334 character_inventory 建表 DDL
        st.execute(
            "CREATE TABLE IF NOT EXISTS character_inventory("
                + "id INTEGER PRIMARY KEY AUTOINCREMENT,"
                + "character_id INTEGER NOT NULL,"
                + "slot_key INTEGER NOT NULL,"
                + "slot_index INTEGER NOT NULL,"
                + "item_serial INTEGER NOT NULL,"
                + "item_serial_hi INTEGER DEFAULT 0,"
                + "item_id TEXT NOT NULL,"
                + "item_row_id INTEGER DEFAULT 0,"
                + "grade TEXT DEFAULT 'LOW',"
                + "durability REAL DEFAULT 100,"
                + "stack_count INTEGER DEFAULT 1,"
                + "equipped INTEGER DEFAULT 0,"
                + "enhance_level INTEGER NOT NULL DEFAULT 0,"
                + "created_at TEXT DEFAULT CURRENT_TIMESTAMP,"
                + "option_choice TEXT,"
                + "expire_time TEXT,"
                + "tab INTEGER NOT NULL DEFAULT 0)");
        st.execute(
            "CREATE TABLE IF NOT EXISTS inventory_tab_map("
                + "tab_value INTEGER PRIMARY KEY, scope TEXT NOT NULL, code TEXT NOT NULL,"
                + " name_cn TEXT NOT NULL, evidence TEXT)");
        st.execute(
            "INSERT INTO inventory_tab_map VALUES(3, 'ROLE', 'MATERIAL_TAB', '材料背包', 'prod')");
        st.execute(
            "CREATE TABLE IF NOT EXISTS InventoryExtendLevelInfo("
                + "src_file TEXT NOT NULL, ExpandLevel INTEGER NOT NULL,"
                + " SlotSize INTEGER NOT NULL, CashInventoryNumber INTEGER NOT NULL)");
        st.execute(
            "INSERT INTO InventoryExtendLevelInfo VALUES('GeneralInfo_CN.xml', 1, 2, 0)");
        st.execute(
            "CREATE TABLE IF NOT EXISTS character_inventory_expansion("
                + "character_id INTEGER PRIMARY KEY, paid_expand_level INTEGER NOT NULL DEFAULT 0,"
                + " updated_at TEXT)");
        st.execute(
            "CREATE TABLE IF NOT EXISTS ItemInfo("
                + "row_id INTEGER PRIMARY KEY, Id TEXT NOT NULL, InventoryTab TEXT NOT NULL,"
                + " MaxStackCount INTEGER NOT NULL, MaxPossessionLimit INTEGER NOT NULL DEFAULT 0,"
                + " Grade TEXT NOT NULL DEFAULT 'HIGH', EquipInfo_MaxDurability REAL NOT NULL DEFAULT 100)");
        st.execute(
            "INSERT INTO ItemInfo VALUES(501, 'Prod_Mat_Stack', 'MATERIAL_TAB', 10, 0, 'HIGH', 100)");
      }

      // 1) 完整生产 DDL + ItemInfo（RewardInventory 单源入包）领取 15 个（拆分为 2 格：10 + 5）
      long oidCatalog;
      long oidFallback;
      try (Connection conn = prodDb.open()) {
        oidCatalog =
            L014PetStorageService.enqueueStorageReward(conn, CHAR_A1, "Prod_Mat_Stack", 15, 10)
                .oid();
        oidFallback =
            L014PetStorageService.enqueueStorageReward(conn, CHAR_A2, "Prod_Fallback_Item", 4, 10)
                .oid();
      }
      ClaimResult prodClaim =
          L014PetStorageService.deleteOrClaimStorage0xDF8A(prodDb, CHAR_A1, oidCatalog, 1);
      check(
          prodClaim.status() == StorageStatus.OK && prodClaim.count() == 15,
          "prod DDL 0xDF8A claim via RewardInventory succeeds");

      // 2) 完整生产 DDL 但无 ItemInfo 匹配（列探测回退补写 slot_key/item_serial/tab=3）
      ClaimResult fallbackClaim =
          L014PetStorageService.deleteOrClaimStorage0xDF8A(prodDb, CHAR_A2, oidFallback, 1);
      check(
          fallbackClaim.status() == StorageStatus.OK && fallbackClaim.count() == 4,
          "prod DDL 0xDF8A claim via column-probe fallback succeeds");

      try (Connection conn = prodDb.open();
          Statement st = conn.createStatement()) {
        try (var rs =
            st.executeQuery(
                "SELECT COUNT(*), COUNT(DISTINCT item_serial), MIN(item_serial), MIN(slot_key)"
                    + " FROM character_inventory WHERE character_id = 1001 AND tab = 3 AND equipped = 0")) {
          check(
              rs.next()
                  && rs.getInt(1) == 2
                  && rs.getInt(2) == 2
                  && rs.getLong(3) > 0L
                  && rs.getInt(4) > 0,
              "prod DDL rows have unique positive item_serial and non-zero slot_key");
        }
        try (var rs =
            st.executeQuery(
                "SELECT tab, equipped, item_serial, slot_key, stack_count"
                    + " FROM character_inventory WHERE character_id = 1002 AND item_id = 'Prod_Fallback_Item'")) {
          check(
              rs.next()
                  && rs.getInt(1) == 3
                  && rs.getInt(2) == 0
                  && rs.getLong(3) > 0L
                  && rs.getInt(4) > 0
                  && rs.getInt(5) == 4,
              "prod DDL fallback row populates tab=3, equipped=0, positive serial and slot_key");
        }
      }

      // 3) 共享外层事务不回滚时，满包由 SAVEPOINT 自动保护，p9_pet_storage 完整保留
      long fullOid;
      try (Connection conn = prodDb.open()) {
        // CHAR_A1 材料页签容量为 2 格，已占满 2 格（10 + 5），再领 6 个需要第 3 格 -> 满包
        fullOid =
            L014PetStorageService.enqueueStorageReward(conn, CHAR_A1, "Prod_Mat_Stack", 6, 10)
                .oid();
        conn.setAutoCommit(false);
        try {
          ClaimResult fullRes =
              L014PetStorageService.deleteOrClaimStorage0xDF8AInTx(conn, CHAR_A1, fullOid, 1);
          check(
              fullRes.status() == StorageStatus.INVENTORY_FULL,
              "prod DDL shared-tx full bag returns INVENTORY_FULL");
          // 刻意提交外层事务，验证 SAVEPOINT 已完整回滚 p9_pet_storage 删除与部分堆叠写入
          conn.commit();
        } finally {
          conn.setAutoCommit(true);
        }
      }
      try (Connection conn = prodDb.open();
          Statement st = conn.createStatement()) {
        check(
            L014PetStorageService.listStorageEntries(conn, CHAR_A1).size() == 1,
            "SAVEPOINT preserves p9_pet_storage row even when outer tx commits");
        try (var rs =
            st.executeQuery(
                "SELECT COALESCE(SUM(stack_count), 0) FROM character_inventory"
                    + " WHERE character_id = 1001 AND item_id = 'Prod_Mat_Stack'")) {
          check(
              rs.next() && rs.getInt(1) == 15,
              "SAVEPOINT rolls back partial stack top-up on full bag");
        }
      }
    }
  }

  private static void testConcurrentDoubleClaim0xDF8A(Database db) throws Exception {
    long raceOid;
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute("DELETE FROM character_inventory WHERE character_id = 2001");
      raceOid =
          L014PetStorageService.enqueueStorageReward(conn, CHAR_B1, "Mat_Race", 12, 10).oid();
    }
    int threads = 8;
    CountDownLatch ready = new CountDownLatch(threads);
    CountDownLatch go = new CountDownLatch(1);
    AtomicInteger okCount = new AtomicInteger();
    AtomicInteger deniedCount = new AtomicInteger();
    ExecutorService pool = Executors.newFixedThreadPool(threads);
    try {
      List<Future<?>> futures = new ArrayList<>();
      for (int i = 0; i < threads; i++) {
        futures.add(
            pool.submit(
                () -> {
                  ready.countDown();
                  go.await();
                  ClaimResult res =
                      L014PetStorageService.deleteOrClaimStorage0xDF8A(db, CHAR_B1, raceOid, 1);
                  if (res.status() == StorageStatus.OK) {
                    okCount.incrementAndGet();
                  } else if (res.status() == StorageStatus.NOT_FOUND_OR_FORBIDDEN) {
                    deniedCount.incrementAndGet();
                  }
                  return null;
                }));
      }
      ready.await();
      go.countDown();
      for (Future<?> f : futures) {
        f.get();
      }
    } finally {
      pool.shutdownNow();
    }
    check(okCount.get() == 1, "concurrent double-claim allows exactly 1 winner");
    check(deniedCount.get() == threads - 1, "all other concurrent threads rejected");
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        var rs =
            st.executeQuery(
                "SELECT COALESCE(sum(stack_count),0) FROM character_inventory"
                    + " WHERE character_id=2001 AND item_id='Mat_Race'")) {
      check(rs.next() && rs.getInt(1) == 12, "inventory received exactly 1x reward under race");
    }
  }

  private static void testWireRoundTrip0x9912And0x911E() {
    // 1) 空列表 0x9912 同时通过自研解码器与 P12BinaryWireCodec.decodeS2c 校验
    Packet emptyPkt = L014PetStorageService.encodeUpdatePetStorage0x9912(List.of());
    check(emptyPkt.opcode() == L014PetStorageService.OP_UPDATE_PET_STORAGE, "0x9912 opcode match");
    check(emptyPkt.body().length == 8, "empty 0x9912 payload is 8 bytes");
    List<StorageEntry> decodedEmpty =
        L014PetStorageService.decodeUpdatePetStorage0x9912(emptyPkt.body());
    check(decodedEmpty.isEmpty(), "empty 0x9912 round-trips empty");
    Map<String, Object> catalogDecoded =
        P12BinaryWireCodec.decodeS2c(L014PetStorageService.OP_UPDATE_PET_STORAGE, emptyPkt.body());
    check(Long.valueOf(0L).equals(catalogDecoded.get("PetStorageInfos")), "catalog decode count=0");

    // 2) 非空列表默认生产模式（未开实验开关）下发协议安全空数组，避免未导出 Apple::PetStorageInfo 崩溃
    List<StorageEntry> sample =
        List.of(
            new StorageEntry(101L, "P9_Essence", 5),
            new StorageEntry(202L, "Event_Bind_EnhanceStone", 99));
    Packet safeDefaultPkt = L014PetStorageService.encodeUpdatePetStorage0x9912(sample);
    check(safeDefaultPkt.body().length == 8, "default prod 0x9912 emits protocol-safe empty array");
    check(
        L014PetStorageService.decodeUpdatePetStorage0x9912(safeDefaultPkt.body()).isEmpty(),
        "default prod 0x9912 decodes to empty list");

    // 3) 显式开启实验开关后，非空列表 0x9912 逐字节往返解码
    Packet experimentalPkt = L014PetStorageService.encodeUpdatePetStorage0x9912(sample, true);
    List<StorageEntry> decoded =
        L014PetStorageService.decodeUpdatePetStorage0x9912(experimentalPkt.body());
    check(sample.equals(decoded), "experimental 0x9912 round-trips identically when explicitly enabled");

    // 3) 0x911E DeletePetStorage 回复包通过 P12BinaryWireCodec.decodeS2c 往返验证
    Packet replyPkt =
        L014PetStorageService.encodeDeletePetStorageReply0x911E(
            StorageStatus.OK.code(), true, 123456789L);
    check(replyPkt.opcode() == L014PetStorageService.OP_DELETE_PET_STORAGE_S2C, "0x911E opcode");
    Map<String, Object> decodedReply =
        P12BinaryWireCodec.decodeS2c(L014PetStorageService.OP_DELETE_PET_STORAGE_S2C, replyPkt.body());
    check(Long.valueOf(0L).equals(decodedReply.get("Result")), "0x911E Result=0");
    check(Boolean.TRUE.equals(decodedReply.get("RewardReceive")), "0x911E RewardReceive=true");
    check(Long.valueOf(123456789L).equals(decodedReply.get("OidPetStorage")), "0x911E Oid match");
  }

  @FunctionalInterface
  private interface SqlAction {
    void run() throws Exception;
  }

  private static void expectMutexViolation(
      SqlAction action, BusyReason expectedReason, String label) throws Exception {
    try {
      action.run();
    } catch (MutexViolationException ex) {
      check(ex.reason() == expectedReason, label + " (actual=" + ex.reason() + ")");
      return;
    }
    throw new AssertionError("Expected MutexViolationException(" + expectedReason + "): " + label);
  }

  private static void check(boolean ok, String label) {
    if (!ok) {
      throw new AssertionError("Assertion failed: " + label);
    }
    assertions++;
  }
}
