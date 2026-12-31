/* 【模块职责】32 线程实弹压测与回归套件，验证 L089 时装快捷栏跨职/越级漏洞基线复现与防御胶囊并发门控。
 * 【上游入口与下游输出】在独立临时 SQLite 库中驱动 P12WaveRouter、P12WaveStateDao 与 L089_AvatarQuickSlotGuard，校验 p3_worn 与异常契约。
 * 【线程模型与不变量】32 线程经 CountDownLatch 同步起跑，共享 SqliteWriteBatchEngine 单写者事务，断言零 SQLITE_BUSY 泄露与零跨职落库。
 * 【安全修改指南（供人类与轻量 AI 阅读）】编译后运行 java -ea org.jfzr.redteam.race.L089_ClassChangeSkillResetRaceTest 验证全部断言通过。
 */

package org.jfzr.redteam.race;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.admin.SqliteWriteBatchEngine;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.feature.P12InventoryTransformService;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.redteam.guards.L089_AvatarQuickSlotGuard;
import org.jfzr.session.Session;
import org.jfzr.util.SlotKey;

public final class L089_ClassChangeSkillResetRaceTest_PR1225 {
  private static final int THREAD_COUNT = 32;
  private static final int GUARD_ROUNDS_PER_THREAD = 12;
  private static final int RACE_ROUNDS_PER_THREAD = 16;
  private static final int CHAR_ID = 101;
  private static final int MISSING_CLASS_CHAR_ID = 102;
  private static final int CLASS_WARRIOR = 1;
  private static final int CLASS_BERSERKER = 4;
  private static final int AVATAR_LOOK_TAB = 2;
  private static final int AVATAR_BAG_TAB = 4;
  private static final int HEAD_PART_SLOT = 1;
  private static final int LOWER_PART_SLOT = 7;
  private static final int TAG_REGIST_SERIAL_INFOS = OpcodeHash.hash16("RegistSerialInfos");
  private static final AtomicInteger ASSERTIONS = new AtomicInteger();

  private L089_ClassChangeSkillResetRaceTest_PR1225() {}

  private record FixtureIds(
      long highLvRowId,
      long okRowId,
      long belowMinRowId,
      long overMaxRowId,
      long statusCondRowId,
      long badLevelFmtRowId,
      long warriorLowRowId,
      long missingClassRowId,
      long highLvSerial) {}

  private static void check(boolean condition, String label) {
    ASSERTIONS.incrementAndGet();
    if (!condition) {
      throw new AssertionError("L089 regression failed: " + label);
    }
  }

  private static void exec(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static long insertInv(
      Database db, int charId, int slotIndex, long serial, String itemId, int itemRowId)
      throws Exception {
    String sql =
        "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,"
            + "item_serial_hi,item_id,item_row_id,stack_count,equipped,tab) "
            + "VALUES(?,?,?,?,?,?,?,1,0,?)";
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
      ps.setInt(1, charId);
      ps.setInt(2, SlotKey.of(slotIndex));
      ps.setInt(3, slotIndex);
      ps.setLong(4, serial & 0xFFFFFFFFL);
      ps.setLong(5, serial >>> 32);
      ps.setString(6, itemId);
      ps.setInt(7, itemRowId);
      ps.setInt(8, AVATAR_BAG_TAB);
      ps.executeUpdate();
      try (ResultSet keys = ps.getGeneratedKeys()) {
        check(keys.next(), "generated inventory row id for " + itemId);
        return keys.getLong(1);
      }
    }
  }

  private static FixtureIds seedFixtures(Database db) throws Exception {
    createTables(db);
    seedCatalogAndCharacters(db);
    long highLvSerial = (1L << 32) | 9001L;
    return new FixtureIds(
        insertInv(db, CHAR_ID, 0, highLvSerial, "AV_HIGH_LV", 1),
        insertInv(db, CHAR_ID, 1, (1L << 32) | 9002L, "AV_BERSERKER_OK", 2),
        insertInv(db, CHAR_ID, 2, (1L << 32) | 9003L, "AV_BELOW_MIN_LV", 3),
        insertInv(db, CHAR_ID, 3, (1L << 32) | 9004L, "AV_OVER_MAX_LV", 4),
        insertInv(db, CHAR_ID, 4, (1L << 32) | 9005L, "AV_STATUS_COND", 5),
        insertInv(db, CHAR_ID, 5, (1L << 32) | 9006L, "AV_BAD_LEVEL_FMT", 6),
        insertInv(db, CHAR_ID, 6, (1L << 32) | 9007L, "AV_WARRIOR_LOW", 7),
        insertInv(db, MISSING_CLASS_CHAR_ID, 0, (1L << 32) | 9008L, "AV_BERSERKER_OK", 2),
        highLvSerial);
  }

  private static void createTables(Database db) throws Exception {
    exec(
        db,
        "CREATE TABLE IF NOT EXISTS game_character (id INTEGER PRIMARY KEY, account_id INTEGER"
            + " NOT NULL, name TEXT NOT NULL, level INTEGER NOT NULL, class_id INTEGER NOT NULL)");
    exec(
        db,
        "CREATE TABLE IF NOT EXISTS ClassInfo (row_id INTEGER PRIMARY KEY, Id TEXT NOT NULL,"
            + " ClassType TEXT NOT NULL, EquipCategories TEXT NOT NULL)");
    exec(
        db,
        "CREATE TABLE IF NOT EXISTS ItemInfo (row_id INTEGER PRIMARY KEY, Id TEXT NOT NULL UNIQUE,"
            + " InventoryTab TEXT NOT NULL, EquipInfo_EquipPart TEXT NOT NULL,"
            + " EquipInfo_EquipCategory TEXT, EquipInfo_LimitLevel TEXT,"
            + " StatusCondition_key TEXT)");
    exec(
        db,
        "CREATE TABLE IF NOT EXISTS inventory_tab_map (tab_value INTEGER PRIMARY KEY,"
            + " scope TEXT NOT NULL, code TEXT NOT NULL, name_cn TEXT NOT NULL, evidence TEXT)");
    exec(
        db,
        "CREATE TABLE IF NOT EXISTS character_inventory (id INTEGER PRIMARY KEY AUTOINCREMENT,"
            + " character_id INTEGER NOT NULL, slot_key INTEGER NOT NULL, slot_index INTEGER"
            + " NOT NULL, item_serial INTEGER NOT NULL, item_serial_hi INTEGER DEFAULT 0,"
            + " item_id TEXT NOT NULL, item_row_id INTEGER DEFAULT 0, stack_count INTEGER"
            + " DEFAULT 1, equipped INTEGER DEFAULT 0, expire_time TEXT, tab INTEGER NOT NULL"
            + " DEFAULT 4)");
    exec(
        db,
        "CREATE TABLE IF NOT EXISTS p3_worn (character_id INTEGER NOT NULL, tab INTEGER NOT NULL,"
            + " slot INTEGER NOT NULL, instance INTEGER NOT NULL UNIQUE, visible INTEGER NOT NULL"
            + " DEFAULT 1, PRIMARY KEY(character_id, tab, slot))");
  }

  private static void seedCatalogAndCharacters(Database db) throws Exception {
    exec(db, "INSERT OR REPLACE INTO inventory_tab_map VALUES(4,'AVATAR','AVATAR_TAB','Avatar','l089')");
    exec(
        db,
        "INSERT OR REPLACE INTO ClassInfo(row_id,Id,ClassType,EquipCategories) VALUES"
            + "(1,'WARRIOR','1','WARRIOR_AVATAR|COMMON_AVATAR'),"
            + "(2,'BERSERKER','4','BERSERKER_AVATAR|COMMON_AVATAR')");
    exec(
        db,
        "INSERT OR REPLACE INTO game_character(id,account_id,name,level,class_id) VALUES"
            + "(101,1,'BerserkerLv15',15,4),(102,2,'UnknownClassLv15',15,999)");
    exec(
        db,
        "INSERT OR REPLACE INTO ItemInfo(row_id,Id,InventoryTab,EquipInfo_EquipPart,"
            + "EquipInfo_EquipCategory,EquipInfo_LimitLevel,StatusCondition_key) VALUES"
            + "(1,'AV_HIGH_LV','AVATAR_TAB','HEAD','WARRIOR_AVATAR','(70,70)',''),"
            + "(2,'AV_BERSERKER_OK','AVATAR_TAB','HEAD','BERSERKER_AVATAR','(1,70)',''),"
            + "(3,'AV_BELOW_MIN_LV','AVATAR_TAB','HAND','BERSERKER_AVATAR','(20,70)',''),"
            + "(4,'AV_OVER_MAX_LV','AVATAR_TAB','FACE','BERSERKER_AVATAR','(1,10)',''),"
            + "(5,'AV_STATUS_COND','AVATAR_TAB','BACK','BERSERKER_AVATAR','(1,70)','BUFF_VIP'),"
            + "(6,'AV_BAD_LEVEL_FMT','AVATAR_TAB','UPPER','BERSERKER_AVATAR','(999999999999,70)',''),"
            + "(7,'AV_WARRIOR_LOW','AVATAR_TAB','LOWER','WARRIOR_AVATAR','(1,70)','')");
  }

  private static byte[] encodeRegistReq(int slotIndex, int partSlot, long itemSerial) {
    return new PacketWriter()
        .u32(slotIndex)
        .u16(TAG_REGIST_SERIAL_INFOS)
        .u16(P12BinaryWireCodec.MAP_TYPE_TAG)
        .u32(1)
        .u32(partSlot)
        .u64(itemSerial)
        .toByteArray();
  }

  private static Packet dispatchPacket(Database db, Session session, int opcode, byte[] body) {
    List<Packet> emitted = new ArrayList<>();
    boolean handled = P12WaveRouter.dispatch(db, session, new Packet(opcode, body), emitted::add);
    check(handled && emitted.size() == 1, "dispatch handled for 0x" + Integer.toHexString(opcode));
    return emitted.get(0);
  }

  private static void scenario1BaselineExploitReproduction(Database db, FixtureIds ids)
      throws Exception {
    Session session = new Session("l089-baseline", null, null);
    session.characterId(CHAR_ID);
    session.playerSerial(10001);
    session.account("L089ProbeAcc");
    dispatchPacket(
        db,
        session,
        P12InventoryTransformService.OP_REGIST_AVATAR_QUICKSLOT,
        encodeRegistReq(0, HEAD_PART_SLOT, ids.highLvSerial()));
    dispatchPacket(
        db,
        session,
        P12InventoryTransformService.OP_EQUIP_AVATAR_QUICKSLOT,
        new PacketWriter().u32(0).toByteArray());
    P12WaveRouter.flushBatchEngine(db);
    List<String> wornItems = queryWornItemIds(db, CHAR_ID);
    check(
        wornItems.size() == 1 && "AV_HIGH_LV".equals(wornItems.get(0)),
        "unwired baseline reproduces L089 bypass with bypassedWornCount=1 wornItems=[AV_HIGH_LV]");
    exec(db, "DELETE FROM p3_worn WHERE character_id = " + CHAR_ID);
    exec(
        db,
        "UPDATE character_inventory SET equipped = 0, slot_index = 0, slot_key = "
            + SlotKey.of(0)
            + " WHERE id = "
            + ids.highLvRowId());
  }

  private static List<String> queryWornItemIds(Database db, int charId) throws Exception {
    List<String> items = new ArrayList<>();
    String sql =
        "SELECT v.item_id FROM p3_worn w JOIN character_inventory v ON v.id = w.instance "
            + "WHERE w.character_id = ? ORDER BY w.slot";
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, charId);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          items.add(rs.getString(1));
        }
      }
    }
    return items;
  }

  private static void scenario2GuardContractAndEdgeCases(P12WaveStateDao dao, FixtureIds ids) {
    dao.runAtomic(
        true,
        conn -> {
          check(
              L089_AvatarQuickSlotGuard.isWearEligible(conn, CHAR_ID, ids.okRowId()),
              "same-class valid-level avatar allowed");
          L089_AvatarQuickSlotGuard.assertWearEligible(conn, CHAR_ID, ids.okRowId());
          assertRejected(conn, CHAR_ID, ids.highLvRowId(), "cross-class & over-level AV_HIGH_LV");
          assertRejected(conn, CHAR_ID, ids.belowMinRowId(), "below min level AV_BELOW_MIN_LV");
          assertRejected(conn, CHAR_ID, ids.overMaxRowId(), "above max level AV_OVER_MAX_LV");
          assertRejected(conn, CHAR_ID, ids.statusCondRowId(), "non-empty StatusCondition_key");
          assertRejected(conn, CHAR_ID, ids.badLevelFmtRowId(), "overflow level rule fail-closed");
          assertRejected(conn, CHAR_ID, ids.warriorLowRowId(), "cross-class AV_WARRIOR_LOW");
          assertRejected(conn, MISSING_CLASS_CHAR_ID, ids.missingClassRowId(), "missing ClassInfo");
          assertRejected(conn, 999999, ids.okRowId(), "missing game_character");
          assertRejected(conn, CHAR_ID, 999999L, "missing inventory row");
          check(
              !L089_AvatarQuickSlotGuard.isWearEligible(null, CHAR_ID, ids.okRowId()),
              "null connection fails closed");
          return null;
        });
  }

  private static void assertRejected(
      Connection conn, int charId, long invRowId, String label) throws SQLException {
    check(!L089_AvatarQuickSlotGuard.isWearEligible(conn, charId, invRowId), "reject " + label);
    boolean threw = false;
    try {
      L089_AvatarQuickSlotGuard.assertWearEligible(conn, charId, invRowId);
    } catch (BusinessRejectionException expected) {
      threw = true;
    }
    check(threw, "assertWearEligible throws BusinessRejectionException for " + label);
  }

  private static void scenario3Concurrent32ThreadGuardStress(P12WaveStateDao dao, FixtureIds ids)
      throws Exception {
    ExecutorService pool = Executors.newFixedThreadPool(THREAD_COUNT);
    CountDownLatch startGate = new CountDownLatch(1);
    AtomicInteger allowed = new AtomicInteger();
    AtomicInteger rejected = new AtomicInteger();
    List<Future<?>> futures = new ArrayList<>(THREAD_COUNT);
    try {
      for (int t = 0; t < THREAD_COUNT; t++) {
        boolean writer = (t % 2 == 0);
        futures.add(
            pool.submit(
                () -> {
                  awaitGate(startGate);
                  runGuardStressRounds(dao, ids, writer, allowed, rejected);
                }));
      }
      startGate.countDown();
      awaitAll(futures);
    } finally {
      shutdownPool(pool);
    }
    int expectedRounds = THREAD_COUNT * GUARD_ROUNDS_PER_THREAD;
    check(allowed.get() == expectedRounds, "all 32-thread legal checks allowed");
    check(rejected.get() == expectedRounds * 5, "all 32-thread illegal checks rejected");
  }

  private static void runGuardStressRounds(
      P12WaveStateDao dao,
      FixtureIds ids,
      boolean writer,
      AtomicInteger allowed,
      AtomicInteger rejected) {
    long[] forbidden = {
      ids.highLvRowId(),
      ids.belowMinRowId(),
      ids.overMaxRowId(),
      ids.statusCondRowId(),
      ids.badLevelFmtRowId()
    };
    for (int round = 0; round < GUARD_ROUNDS_PER_THREAD; round++) {
      P12WaveStateDao.SqlWriteWork<Void> work =
          conn -> {
            if (L089_AvatarQuickSlotGuard.isWearEligible(conn, CHAR_ID, ids.okRowId())) {
              allowed.incrementAndGet();
            }
            for (long rowId : forbidden) {
              if (!L089_AvatarQuickSlotGuard.isWearEligible(conn, CHAR_ID, rowId)) {
                rejected.incrementAndGet();
              }
            }
            return null;
          };
      if (writer) {
        dao.runAtomic(true, work);
      } else {
        dao.runRead(work);
      }
    }
  }

  private static void scenario4ClassChangeAndQuickSlotRace(P12WaveStateDao dao, FixtureIds ids)
      throws Exception {
    ExecutorService pool = Executors.newFixedThreadPool(THREAD_COUNT);
    CountDownLatch startGate = new CountDownLatch(1);
    AtomicInteger equippedAsWarrior = new AtomicInteger();
    AtomicInteger blockedAsBerserker = new AtomicInteger();
    AtomicInteger illegalWrites = new AtomicInteger();
    List<Future<?>> futures = new ArrayList<>(THREAD_COUNT);
    try {
      for (int t = 0; t < THREAD_COUNT; t++) {
        int workerId = t;
        futures.add(
            pool.submit(
                () -> {
                  awaitGate(startGate);
                  if (workerId % 2 == 0) {
                    runClassToggleRounds(dao, workerId);
                  } else {
                    runGuardedEquipRounds(
                        dao, ids, equippedAsWarrior, blockedAsBerserker, illegalWrites);
                  }
                }));
      }
      startGate.countDown();
      awaitAll(futures);
    } finally {
      shutdownPool(pool);
    }
    check(illegalWrites.get() == 0, "zero cross-class wears under 32-thread race");
    check(
        equippedAsWarrior.get() + blockedAsBerserker.get()
            == (THREAD_COUNT / 2) * RACE_ROUNDS_PER_THREAD,
        "all guarded equip attempts accounted for without SQLITE_BUSY");
  }

  private static void runClassToggleRounds(P12WaveStateDao dao, int workerId) {
    for (int round = 0; round < RACE_ROUNDS_PER_THREAD; round++) {
      int nextClass = ((workerId + round) % 2 == 0) ? CLASS_WARRIOR : CLASS_BERSERKER;
      dao.runAtomic(
          true,
          conn -> {
            try (PreparedStatement ps =
                conn.prepareStatement("UPDATE game_character SET class_id = ? WHERE id = ?")) {
              ps.setInt(1, nextClass);
              ps.setInt(2, CHAR_ID);
              ps.executeUpdate();
            }
            return null;
          });
    }
  }

  private static void runGuardedEquipRounds(
      P12WaveStateDao dao,
      FixtureIds ids,
      AtomicInteger equippedAsWarrior,
      AtomicInteger blockedAsBerserker,
      AtomicInteger illegalWrites) {
    for (int round = 0; round < RACE_ROUNDS_PER_THREAD; round++) {
      dao.runAtomic(
          true,
          conn -> {
            int currentClass = queryClassId(conn, CHAR_ID);
            boolean eligible =
                L089_AvatarQuickSlotGuard.isWearEligible(conn, CHAR_ID, ids.warriorLowRowId());
            if (!eligible) {
              if (currentClass != CLASS_BERSERKER) {
                illegalWrites.incrementAndGet();
              }
              blockedAsBerserker.incrementAndGet();
              return null;
            }
            if (currentClass != CLASS_WARRIOR) {
              illegalWrites.incrementAndGet();
            }
            writeWornLowerSlot(conn, ids.warriorLowRowId());
            equippedAsWarrior.incrementAndGet();
            return null;
          });
    }
  }

  private static int queryClassId(Connection conn, int charId) throws SQLException {
    try (PreparedStatement ps =
        conn.prepareStatement("SELECT class_id FROM game_character WHERE id = ?")) {
      ps.setInt(1, charId);
      try (ResultSet rs = ps.executeQuery()) {
        check(rs.next(), "character exists during race");
        return rs.getInt(1);
      }
    }
  }

  private static void writeWornLowerSlot(Connection conn, long invRowId) throws SQLException {
    try (PreparedStatement ps =
        conn.prepareStatement(
            "INSERT OR REPLACE INTO p3_worn(character_id,tab,slot,instance,visible)"
                + " VALUES(?,?,?,?,1)")) {
      ps.setInt(1, CHAR_ID);
      ps.setInt(2, AVATAR_LOOK_TAB);
      ps.setInt(3, LOWER_PART_SLOT);
      ps.setLong(4, invRowId);
      ps.executeUpdate();
    }
  }

  private static void awaitGate(CountDownLatch gate) {
    try {
      check(gate.await(10, TimeUnit.SECONDS), "worker start latch released");
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("Interrupted waiting for start latch", interrupted);
    }
  }

  private static void awaitAll(List<Future<?>> futures) throws Exception {
    for (Future<?> future : futures) {
      future.get(30, TimeUnit.SECONDS);
    }
  }

  private static void shutdownPool(ExecutorService pool) {
    pool.shutdownNow();
    try {
      pool.awaitTermination(5, TimeUnit.SECONDS);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
    }
  }

  private static void deleteRecursively(Path dir) throws Exception {
    if (dir == null || !Files.exists(dir)) {
      return;
    }
    try (var stream = Files.walk(dir)) {
      stream.sorted(Comparator.reverseOrder()).forEach(path -> path.toFile().delete());
    }
  }

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("jfzr-l089-race-");
    Database db = new Database(dir.resolve("l089-race.db").toString());
    SqliteWriteBatchEngine batchEngine = null;
    try {
      FixtureIds ids = seedFixtures(db);
      scenario1BaselineExploitReproduction(db, ids);
      P12WaveRouter.shutdownBatchEngine(db);
      batchEngine = new SqliteWriteBatchEngine(db, 5, 2);
      P12WaveStateDao dao = new P12WaveStateDao(db, batchEngine);
      scenario2GuardContractAndEdgeCases(dao, ids);
      scenario3Concurrent32ThreadGuardStress(dao, ids);
      scenario4ClassChangeAndQuickSlotRace(dao, ids);
      System.out.println(
          "{\"suite\":\"L089_ClassChangeSkillResetRaceTest\",\"threads\":"
              + THREAD_COUNT
              + ",\"assertions\":"
              + ASSERTIONS.get()
              + ",\"status\":\"PASS\"}");
    } finally {
      P12WaveRouter.shutdownBatchEngine(db);
      if (batchEngine != null) {
        batchEngine.close();
      }
      db.close();
      deleteRecursively(dir);
    }
  }
}
