/* 【模块职责】验证 L015AvatarQuickSlotGuard 与 L015AvatarQuickSlotCooldownStore 的职业、等级、条件、过期、城镇存活门禁与冷却拦截行为。
 * 【上游入口与下游输出】在临时 SQLite 库中构造战士/法师时装测试数据，直接驱动 guardRegist、guardEquip 与 onEquipCompleted。
 * 【线程模型与不变量】主线程顺序执行并注入可控测试时钟，断言失败立即抛出 AssertionError 并退出非零状态码。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更 L015 扩展类后使用 javac --release 21 编译并运行本测试，确保退出码为 0。
 */

package org.jfzr.expansion;

import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.data.Database;
import org.jfzr.expansion.l015.L015AvatarQuickSlotCooldownStore;
import org.jfzr.expansion.l015.L015AvatarQuickSlotGuard;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.session.Session;
import org.jfzr.util.SlotKey;

public final class L015AvatarQuickSlotGuardTest {
  private static final int WARRIOR_CHAR_ID = 1001;
  private static final long VALID_FACE_SERIAL = 0x0001_0000_0000_1001L;
  private static final long VALID_HEAD_SERIAL = 0x0001_0000_0000_1002L;
  private static final long MAGE_FACE_SERIAL = 0x0001_0000_0000_2001L;
  private static final long HIGH_LEVEL_FACE_SERIAL = 0x0001_0000_0000_2002L;
  private static final long LOW_LEVEL_FACE_SERIAL = 0x0001_0000_0000_2003L;
  private static final long STATUS_COND_FACE_SERIAL = 0x0001_0000_0000_2004L;
  private static final long EXPIRED_FACE_SERIAL = 0x0001_0000_0000_2005L;
  private static final long NON_AVATAR_SERIAL = 0x0001_0000_0000_2006L;
  private static final long BLANK_EXPIRE_FACE_SERIAL = 0x0001_0000_0000_2007L;
  private static final long TAB_EXPIRE_HEAD_SERIAL = 0x0001_0000_0000_2008L;

  private static int assertions;

  private L015AvatarQuickSlotGuardTest() {}

  private static void check(boolean condition, String label) {
    assertions++;
    if (!condition) {
      throw new AssertionError("L015AvatarQuickSlotGuardTest failed: " + label);
    }
  }

  private static void exec(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static void seedSchema(Database db) throws Exception {
    exec(
        db,
        "CREATE TABLE game_character ("
            + "id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL, name TEXT NOT NULL,"
            + " level INTEGER NOT NULL, class_id INTEGER NOT NULL)");
    exec(
        db,
        "CREATE TABLE ClassInfo ("
            + "row_id INTEGER PRIMARY KEY, ClassType TEXT NOT NULL, EquipCategories TEXT NOT NULL)");
    exec(
        db,
        "CREATE TABLE ItemInfo ("
            + "row_id INTEGER PRIMARY KEY, Id TEXT NOT NULL UNIQUE,"
            + " InventoryTab TEXT NOT NULL, EquipInfo_EquipPart TEXT NOT NULL,"
            + " EquipInfo_EquipCategory TEXT NOT NULL, EquipInfo_LimitLevel TEXT NOT NULL,"
            + " StatusCondition_key TEXT DEFAULT '')");
    exec(
        db,
        "CREATE TABLE character_inventory ("
            + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL,"
            + " slot_key INTEGER NOT NULL, slot_index INTEGER NOT NULL,"
            + " item_serial INTEGER NOT NULL, item_serial_hi INTEGER DEFAULT 0,"
            + " item_id TEXT NOT NULL, item_row_id INTEGER DEFAULT 0,"
            + " stack_count INTEGER DEFAULT 1, equipped INTEGER DEFAULT 0,"
            + " expire_time TEXT, tab INTEGER NOT NULL DEFAULT 4)");
    exec(
        db,
        "CREATE TABLE p12_avatar_quickslot ("
            + "character_id INTEGER NOT NULL, slot_index INTEGER NOT NULL,"
            + " part_slot INTEGER NOT NULL, item_serial INTEGER NOT NULL,"
            + " updated_at INTEGER NOT NULL,"
            + " PRIMARY KEY (character_id, slot_index, part_slot))");

    exec(
        db,
        "INSERT INTO ClassInfo(row_id, ClassType, EquipCategories) VALUES "
            + "(1, '1', 'WARRIOR_AVATAR|COMMON_AVATAR'),"
            + "(2, '2', 'MAGE_AVATAR|COMMON_AVATAR')");
    exec(
        db,
        "INSERT INTO game_character(id, account_id, name, level, class_id) VALUES "
            + "(1001, 1, 'WarriorLv10', 10, 1)");
    exec(
        db,
        "INSERT INTO ItemInfo(row_id, Id, InventoryTab, EquipInfo_EquipPart,"
            + " EquipInfo_EquipCategory, EquipInfo_LimitLevel, StatusCondition_key) VALUES "
            + "(1, 'AVATAR_WARRIOR_FACE', 'AVATAR_TAB', 'FACE', 'WARRIOR_AVATAR', '(1, 70)', ''),"
            + "(2, 'AVATAR_WARRIOR_HEAD', 'AVATAR_TAB', 'HEAD', 'COMMON_AVATAR', '(1, 70)', ''),"
            + "(3, 'AVATAR_MAGE_FACE', 'AVATAR_TAB', 'FACE', 'MAGE_AVATAR', '(1, 70)', ''),"
            + "(4, 'AVATAR_HIGH_LV_FACE', 'AVATAR_TAB', 'FACE', 'WARRIOR_AVATAR', '(20, 70)', ''),"
            + "(5, 'AVATAR_LOW_LV_FACE', 'AVATAR_TAB', 'FACE', 'WARRIOR_AVATAR', '(1, 5)', ''),"
            + "(6, 'AVATAR_COND_FACE', 'AVATAR_TAB', 'FACE', 'WARRIOR_AVATAR', '(1, 70)', 'VIP_ONLY'),"
            + "(7, 'SWORD_BASIC', 'EQUIPMENT_TAB', 'FACE', 'WARRIOR_AVATAR', '(1, 70)', '')");

    insertInv(db, WARRIOR_CHAR_ID, 0, VALID_FACE_SERIAL, "AVATAR_WARRIOR_FACE", 1, null);
    insertInv(db, WARRIOR_CHAR_ID, 1, VALID_HEAD_SERIAL, "AVATAR_WARRIOR_HEAD", 2, "2099-12-31 23:59:59");
    insertInv(db, WARRIOR_CHAR_ID, 2, MAGE_FACE_SERIAL, "AVATAR_MAGE_FACE", 3, null);
    insertInv(db, WARRIOR_CHAR_ID, 3, HIGH_LEVEL_FACE_SERIAL, "AVATAR_HIGH_LV_FACE", 4, null);
    insertInv(db, WARRIOR_CHAR_ID, 4, LOW_LEVEL_FACE_SERIAL, "AVATAR_LOW_LV_FACE", 5, null);
    insertInv(db, WARRIOR_CHAR_ID, 5, STATUS_COND_FACE_SERIAL, "AVATAR_COND_FACE", 6, null);
    insertInv(db, WARRIOR_CHAR_ID, 6, EXPIRED_FACE_SERIAL, "AVATAR_WARRIOR_FACE", 1, "2000-01-01 00:00:00");
    insertInv(db, WARRIOR_CHAR_ID, 7, NON_AVATAR_SERIAL, "SWORD_BASIC", 7, null);
    insertInv(db, WARRIOR_CHAR_ID, 8, BLANK_EXPIRE_FACE_SERIAL, "AVATAR_WARRIOR_FACE", 1, "   ");
    insertInv(db, WARRIOR_CHAR_ID, 9, TAB_EXPIRE_HEAD_SERIAL, "AVATAR_WARRIOR_HEAD", 2, " \t\r\n ");
  }

  private static void insertInv(
      Database db,
      int characterId,
      int slotIndex,
      long serial,
      String itemId,
      int rowId,
      String expireTime)
      throws Exception {
    long lo = serial & 0xFFFFFFFFL;
    long hi = serial >>> 32;
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "INSERT INTO character_inventory"
                    + "(character_id, slot_key, slot_index, item_serial, item_serial_hi,"
                    + " item_id, item_row_id, stack_count, equipped, expire_time, tab)"
                    + " VALUES(?, ?, ?, ?, ?, ?, ?, 1, 0, ?, 4)")) {
      ps.setInt(1, characterId);
      ps.setInt(2, SlotKey.of(slotIndex));
      ps.setInt(3, slotIndex);
      ps.setLong(4, lo);
      ps.setLong(5, hi);
      ps.setString(6, itemId);
      ps.setInt(7, rowId);
      ps.setString(8, expireTime);
      ps.executeUpdate();
    }
  }

  private static void seedQuickSlot(
      Database db, int characterId, int slotIndex, Map<Integer, Long> partSerials) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement del =
            conn.prepareStatement(
                "DELETE FROM p12_avatar_quickslot WHERE character_id=? AND slot_index=?");
        PreparedStatement ins =
            conn.prepareStatement(
                "INSERT INTO p12_avatar_quickslot(character_id, slot_index, part_slot, item_serial, updated_at)"
                    + " VALUES(?, ?, ?, ?, 1000)")) {
      del.setInt(1, characterId);
      del.setInt(2, slotIndex);
      del.executeUpdate();
      for (Map.Entry<Integer, Long> entry : partSerials.entrySet()) {
        ins.setInt(1, characterId);
        ins.setInt(2, slotIndex);
        ins.setInt(3, entry.getKey());
        ins.setLong(4, entry.getValue());
        ins.addBatch();
      }
      ins.executeBatch();
    }
  }

  private static Session makeTownAliveSession(int characterId) {
    Session session = new Session("l015-online-" + characterId, new EmbeddedChannel(), null);
    session.characterId(characterId);
    session.villageEntry(true);
    session.combatPlayerHp(500.0);
    return session;
  }

  private static void testIllegalWearRejections(Database db, Session townAlive) throws Exception {
    Map<String, Long> illegalItems = new LinkedHashMap<>();
    illegalItems.put("cross-class mage avatar", MAGE_FACE_SERIAL);
    illegalItems.put("under-level (20,70) avatar", HIGH_LEVEL_FACE_SERIAL);
    illegalItems.put("over-level (1,5) avatar", LOW_LEVEL_FACE_SERIAL);
    illegalItems.put("non-blank StatusCondition_key avatar", STATUS_COND_FACE_SERIAL);
    illegalItems.put("expired avatar", EXPIRED_FACE_SERIAL);
    illegalItems.put("non-AVATAR_TAB item", NON_AVATAR_SERIAL);

    int slotIdx = 0;
    for (Map.Entry<String, Long> tc : illegalItems.entrySet()) {
      Map<String, Object> registOut = new LinkedHashMap<>();
      boolean registOk =
          L015AvatarQuickSlotGuard.guardRegist(
              db, WARRIOR_CHAR_ID, townAlive, Map.of(0, tc.getValue()), registOut);
      check(!registOk, "guardRegist rejects " + tc.getKey());
      check(Integer.valueOf(1).equals(registOut.get("Result")), "guardRegist Result=1 for " + tc.getKey());
      check(Long.valueOf(0L).equals(registOut.get("Index")), "guardRegist Index=0L for " + tc.getKey());

      seedQuickSlot(db, WARRIOR_CHAR_ID, slotIdx, Map.of(0, tc.getValue()));
      Map<String, Object> equipOut = new LinkedHashMap<>();
      boolean equipOk =
          L015AvatarQuickSlotGuard.guardEquip(db, WARRIOR_CHAR_ID, townAlive, slotIdx, equipOut);
      check(!equipOk, "guardEquip rejects " + tc.getKey());
      check(Integer.valueOf(1).equals(equipOut.get("Result")), "guardEquip Result=1 for " + tc.getKey());
      slotIdx++;
    }

    // Wrong EquipPart slot (HEAD item submitted into FACE slot 0)
    Map<String, Object> mismatchOut = new LinkedHashMap<>();
    boolean mismatchOk =
        L015AvatarQuickSlotGuard.guardRegist(
            db, WARRIOR_CHAR_ID, townAlive, Map.of(0, VALID_HEAD_SERIAL), mismatchOut);
    check(!mismatchOk && Integer.valueOf(1).equals(mismatchOut.get("Result")),
        "guardRegist rejects EquipInfo_EquipPart mismatch");
  }

  private static void testTownAliveGate(Database db) throws Exception {
    int validSlot = 7;
    seedQuickSlot(db, WARRIOR_CHAR_ID, validSlot, Map.of(0, VALID_FACE_SERIAL));

    // 1) Null session
    Map<String, Object> outNull = new LinkedHashMap<>();
    check(!L015AvatarQuickSlotGuard.guardEquip(db, WARRIOR_CHAR_ID, null, validSlot, outNull)
            && Integer.valueOf(1).equals(outNull.get("Result")),
        "null session rejected on 0x951F");

    // 2) Non-town (dungeon) session
    Session dungeonSession = makeTownAliveSession(WARRIOR_CHAR_ID);
    dungeonSession.villageEntry(false);
    Map<String, Object> outDungeon = new LinkedHashMap<>();
    check(!L015AvatarQuickSlotGuard.guardEquip(db, WARRIOR_CHAR_ID, dungeonSession, validSlot, outDungeon)
            && Integer.valueOf(1).equals(outDungeon.get("Result")),
        "non-town session rejected on 0x951F");

    // 3) Dead session (HP == 0)
    Session deadSession = makeTownAliveSession(WARRIOR_CHAR_ID);
    deadSession.combatPlayerHp(0.0);
    Map<String, Object> outDead = new LinkedHashMap<>();
    check(!L015AvatarQuickSlotGuard.guardEquip(db, WARRIOR_CHAR_ID, deadSession, validSlot, outDead)
            && Integer.valueOf(1).equals(outDead.get("Result")),
        "dead session rejected on 0x951F");

    // 4) Revoked (offline) session
    Session revokedSession = makeTownAliveSession(WARRIOR_CHAR_ID);
    revokedSession.revoke();
    Map<String, Object> outRevoked = new LinkedHashMap<>();
    check(!L015AvatarQuickSlotGuard.guardEquip(db, WARRIOR_CHAR_ID, revokedSession, validSlot, outRevoked)
            && Integer.valueOf(1).equals(outRevoked.get("Result")),
        "revoked session rejected on 0x951F");

    // 5) Closed channel (disconnected) session
    EmbeddedChannel closedChannel = new EmbeddedChannel();
    closedChannel.close();
    Session disconnected = new Session("l015-closed", closedChannel, null);
    disconnected.characterId(WARRIOR_CHAR_ID);
    disconnected.villageEntry(true);
    disconnected.combatPlayerHp(500.0);
    Map<String, Object> outClosed = new LinkedHashMap<>();
    check(!L015AvatarQuickSlotGuard.guardEquip(db, WARRIOR_CHAR_ID, disconnected, validSlot, outClosed)
            && Integer.valueOf(1).equals(outClosed.get("Result")),
        "closed-channel session rejected on 0x951F");
  }

  private static void testCompliantPassAndCooldownLifecycle(Database db, Session townAlive)
      throws Exception {
    int validSlot = 6;
    Map<Integer, Long> validSet = Map.of(0, VALID_FACE_SERIAL, 1, VALID_HEAD_SERIAL);
    seedQuickSlot(db, WARRIOR_CHAR_ID, validSlot, validSet);

    // Compliant registration passes
    Map<String, Object> regOut = new LinkedHashMap<>();
    check(L015AvatarQuickSlotGuard.guardRegist(db, WARRIOR_CHAR_ID, townAlive, validSet, regOut),
        "compliant warrior multi-part avatar set passes guardRegist");
    check(!regOut.containsKey("Result"), "guardRegist leaves overrides clean on pass");

    // Injectable test clock + cooldown store
    AtomicLong clock = new AtomicLong(1_000_000L);
    long coolMs = L015AvatarQuickSlotCooldownStore.DEFAULT_COOLDOWN_MS;
    L015AvatarQuickSlotCooldownStore store = new L015AvatarQuickSlotCooldownStore(coolMs, clock::get);

    // First equip allowed
    Map<String, Object> equipOut1 = new LinkedHashMap<>();
    check(L015AvatarQuickSlotGuard.guardEquip(db, WARRIOR_CHAR_ID, townAlive, validSlot, equipOut1, store),
        "first compliant guardEquip passes");

    // Simulated downstream failure (Result=1) must NOT consume cooldown or set wear sync
    equipOut1.put("Result", 1);
    L015AvatarQuickSlotGuard.onEquipCompleted(WARRIOR_CHAR_ID, equipOut1, store);
    check(store.tryAcquire(WARRIOR_CHAR_ID) == 0L, "failed equip does not consume cooldown");
    check(!Boolean.TRUE.equals(equipOut1.get(L015AvatarQuickSlotGuard.WEAR_SYNC_REQUIRED_KEY)),
        "failed equip does not mark WearSync");

    // Simulated downstream success (Result=0) records cooldown and marks WearSync
    Map<String, Object> equipOut2 = new LinkedHashMap<>();
    check(L015AvatarQuickSlotGuard.guardEquip(db, WARRIOR_CHAR_ID, townAlive, validSlot, equipOut2, store),
        "retry after failed equip is allowed");
    equipOut2.put("Result", 0);
    L015AvatarQuickSlotGuard.onEquipCompleted(WARRIOR_CHAR_ID, equipOut2, store);
    check(Boolean.TRUE.equals(equipOut2.get(L015AvatarQuickSlotGuard.WEAR_SYNC_REQUIRED_KEY)),
        "successful equip marks WearSync");
    check(store.coolTimeMicros(WARRIOR_CHAR_ID) > 0L, "protocol coolTimeMicros is positive");

    // Within cooldown window -> rejected
    clock.addAndGet(coolMs - 1L);
    Map<String, Object> equipCooldownOut = new LinkedHashMap<>();
    check(!L015AvatarQuickSlotGuard.guardEquip(
            db, WARRIOR_CHAR_ID, townAlive, validSlot, equipCooldownOut, store),
        "equip within AvatarQuickSlotCoolTime window is blocked");
    check(Integer.valueOf(1).equals(equipCooldownOut.get("Result")),
        "cooldown rejection sets Result=1");

    // Advance past cooldown -> allowed again
    clock.addAndGet(1L);
    Map<String, Object> equipAfterCool = new LinkedHashMap<>();
    check(L015AvatarQuickSlotGuard.guardEquip(
            db, WARRIOR_CHAR_ID, townAlive, validSlot, equipAfterCool, store),
        "equip after AvatarQuickSlotCoolTime expires is allowed");

    // Offline cleanup & capacity eviction
    store.recordSuccess(WARRIOR_CHAR_ID);
    store.clear(WARRIOR_CHAR_ID);
    check(store.tryAcquire(WARRIOR_CHAR_ID) == 0L, "clear removes offline character cooldown");

    L015AvatarQuickSlotCooldownStore bounded = new L015AvatarQuickSlotCooldownStore(5_000L, 2, clock::get);
    bounded.recordSuccess(1, 10_000L);
    bounded.recordSuccess(2, 11_000L);
    bounded.recordSuccess(3, 12_000L);
    check(bounded.size() <= 2, "bounded store evicts overflow entries");
    check(bounded.nextAllowedEpochMs(1) == 0L, "earliest deadline entry is evicted first");
  }

  private static void testPacketHelpers(Database db, Session townAlive) throws Exception {
    int validSlot = 6;
    seedQuickSlot(db, WARRIOR_CHAR_ID, validSlot, Map.of(0, VALID_FACE_SERIAL));
    L015AvatarQuickSlotGuard.onCharacterOffline(WARRIOR_CHAR_ID);

    byte[] validRegistBody =
        new PacketWriter()
            .u32(validSlot)
            .u16(OpcodeHash.hash16("RegistSerialInfos"))
            .u16(P12BinaryWireCodec.MAP_TYPE_TAG)
            .u32(1)
            .u32(0)
            .u64(VALID_FACE_SERIAL)
            .toByteArray();
    Map<String, Object> regOkOut = new LinkedHashMap<>();
    check(
        L015AvatarQuickSlotGuard.guardRegistPacket(
            db, WARRIOR_CHAR_ID, townAlive, new Packet(0x2483, validRegistBody), regOkOut),
        "guardRegistPacket accepts valid 0x2483 payload");

    Map<String, Object> regBadOut = new LinkedHashMap<>();
    check(
        !L015AvatarQuickSlotGuard.guardRegistPacket(
            db, WARRIOR_CHAR_ID, townAlive, new Packet(0x2483, new byte[] {1, 2}), regBadOut)
            && Integer.valueOf(1).equals(regBadOut.get("Result")),
        "guardRegistPacket rejects truncated 0x2483 payload");

    byte[] validEquipBody = new PacketWriter().u32(validSlot).toByteArray();
    Map<String, Object> eqOkOut = new LinkedHashMap<>();
    check(
        L015AvatarQuickSlotGuard.guardEquipPacket(
            db, WARRIOR_CHAR_ID, townAlive, new Packet(0x951F, validEquipBody), eqOkOut),
        "guardEquipPacket accepts valid 0x951F payload");

    Map<String, Object> eqBadOut = new LinkedHashMap<>();
    check(
        !L015AvatarQuickSlotGuard.guardEquipPacket(
            db, WARRIOR_CHAR_ID, townAlive, new Packet(0x951F, new byte[0]), eqBadOut)
            && Integer.valueOf(1).equals(eqBadOut.get("Result")),
        "guardEquipPacket rejects malformed 0x951F payload");
  }

  private static void testConcurrentReserveAndLeaseEdgeCases(Database db, Session townAlive)
      throws Exception {
    int validSlot = 6;
    seedQuickSlot(db, WARRIOR_CHAR_ID, validSlot, Map.of(0, VALID_FACE_SERIAL));
    AtomicLong clock = new AtomicLong(2_000_000L);
    long coolMs = L015AvatarQuickSlotCooldownStore.DEFAULT_COOLDOWN_MS;
    long leaseMs = L015AvatarQuickSlotCooldownStore.DEFAULT_IN_FLIGHT_LEASE_MS;
    L015AvatarQuickSlotCooldownStore store =
        new L015AvatarQuickSlotCooldownStore(coolMs, leaseMs, 16, clock::get);

    // Sequential double tryReserve: first succeeds, second is blocked with positive remaining ms
    check(store.tryReserve(WARRIOR_CHAR_ID) == 0L, "first tryReserve acquires in-flight lease");
    long secondRemaining = store.tryReserve(WARRIOR_CHAR_ID);
    check(secondRemaining == leaseMs, "second concurrent tryReserve is blocked by lease");

    // releaseReservation allows immediate retry
    store.releaseReservation(WARRIOR_CHAR_ID);
    check(store.tryReserve(WARRIOR_CHAR_ID) == 0L, "releaseReservation allows immediate retry");

    // commitSuccess locks full 3s cooldown, and subsequent releaseReservation does NOT clear it
    store.commitSuccess(WARRIOR_CHAR_ID);
    store.releaseReservation(WARRIOR_CHAR_ID);
    check(store.tryReserve(WARRIOR_CHAR_ID) == coolMs, "releaseReservation does not clear committed cooldown");
    clock.addAndGet(coolMs - 1L);
    check(store.tryReserve(WARRIOR_CHAR_ID) == 1L, "committed cooldown remains active until full 3s");
    clock.addAndGet(1L);

    // Multi-threaded concurrent guardEquip race: exactly 1 passes, all others get Result=1
    int workers = 8;
    CountDownLatch startGate = new CountDownLatch(1);
    AtomicInteger passed = new AtomicInteger(0);
    AtomicInteger rejected = new AtomicInteger(0);
    ExecutorService pool = Executors.newFixedThreadPool(workers);
    try {
      Future<?>[] futures = new Future<?>[workers];
      for (int i = 0; i < workers; i++) {
        futures[i] =
            pool.submit(
                () -> {
                  try {
                    startGate.await();
                  } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    return;
                  }
                  Map<String, Object> out = new LinkedHashMap<>();
                  boolean ok =
                      L015AvatarQuickSlotGuard.guardEquip(
                          db, WARRIOR_CHAR_ID, townAlive, validSlot, out, store);
                  if (ok) {
                    passed.incrementAndGet();
                  } else if (Integer.valueOf(1).equals(out.get("Result"))) {
                    rejected.incrementAndGet();
                  }
                });
      }
      startGate.countDown();
      for (Future<?> future : futures) {
        future.get();
      }
    } finally {
      pool.shutdownNow();
    }
    check(passed.get() == 1, "exactly one concurrent 0x951F guardEquip passes");
    check(rejected.get() == workers - 1, "all competing concurrent 0x951F calls fail with Result=1");

    // Leaked reservation without onEquipCompleted auto-expires after lease timeout (5s)
    clock.addAndGet(leaseMs - 1L);
    check(store.tryReserve(WARRIOR_CHAR_ID) == 1L, "unreleased lease still blocks before timeout");
    clock.addAndGet(1L);
    check(store.tryReserve(WARRIOR_CHAR_ID) == 0L, "unreleased lease auto-expires after 5s timeout");
    store.releaseReservation(WARRIOR_CHAR_ID);
  }

  private static void testWhitespaceAndMissingExpireTime(Database db, Session townAlive, Path dir)
      throws Exception {
    int blankSlot = 8;
    Map<Integer, Long> blankSet = Map.of(0, BLANK_EXPIRE_FACE_SERIAL, 1, TAB_EXPIRE_HEAD_SERIAL);
    Map<String, Object> regOut = new LinkedHashMap<>();
    check(
        L015AvatarQuickSlotGuard.guardRegist(db, WARRIOR_CHAR_ID, townAlive, blankSet, regOut),
        "whitespace expire_time ('   ' / tabs) treated as permanent in guardRegist");

    seedQuickSlot(db, WARRIOR_CHAR_ID, blankSlot, blankSet);
    AtomicLong clock = new AtomicLong(3_000_000L);
    L015AvatarQuickSlotCooldownStore store =
        new L015AvatarQuickSlotCooldownStore(3_000L, clock::get);
    Map<String, Object> equipOut = new LinkedHashMap<>();
    check(
        L015AvatarQuickSlotGuard.guardEquip(
            db, WARRIOR_CHAR_ID, townAlive, blankSlot, equipOut, store),
        "whitespace expire_time ('   ' / tabs) treated as permanent in guardEquip");

    // Legacy schema without expire_time column
    Database legacyDb = new Database(dir.resolve("l015-legacy-no-expire.db").toString());
    try {
      exec(
          legacyDb,
          "CREATE TABLE game_character ("
              + "id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL, name TEXT NOT NULL,"
              + " level INTEGER NOT NULL, class_id INTEGER NOT NULL)");
      exec(
          legacyDb,
          "CREATE TABLE ClassInfo ("
              + "row_id INTEGER PRIMARY KEY, ClassType TEXT NOT NULL, EquipCategories TEXT NOT NULL)");
      exec(
          legacyDb,
          "CREATE TABLE ItemInfo ("
              + "row_id INTEGER PRIMARY KEY, Id TEXT NOT NULL UNIQUE,"
              + " InventoryTab TEXT NOT NULL, EquipInfo_EquipPart TEXT NOT NULL,"
              + " EquipInfo_EquipCategory TEXT NOT NULL, EquipInfo_LimitLevel TEXT NOT NULL,"
              + " StatusCondition_key TEXT DEFAULT '')");
      exec(
          legacyDb,
          "CREATE TABLE character_inventory ("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL,"
              + " slot_key INTEGER NOT NULL, slot_index INTEGER NOT NULL,"
              + " item_serial INTEGER NOT NULL, item_id TEXT NOT NULL,"
              + " item_row_id INTEGER DEFAULT 0, stack_count INTEGER DEFAULT 1)");
      exec(
          legacyDb,
          "CREATE TABLE p12_avatar_quickslot ("
              + "character_id INTEGER NOT NULL, slot_index INTEGER NOT NULL,"
              + " part_slot INTEGER NOT NULL, item_serial INTEGER NOT NULL,"
              + " updated_at INTEGER NOT NULL,"
              + " PRIMARY KEY (character_id, slot_index, part_slot))");
      exec(legacyDb, "INSERT INTO ClassInfo VALUES (1, '1', 'WARRIOR_AVATAR')");
      exec(legacyDb, "INSERT INTO game_character VALUES (1001, 1, 'LegacyWarrior', 10, 1)");
      exec(
          legacyDb,
          "INSERT INTO ItemInfo VALUES "
              + "(1, 'AVATAR_WARRIOR_FACE', 'AVATAR_TAB', 'FACE', 'WARRIOR_AVATAR', '(1, 70)', '')");
      exec(
          legacyDb,
          "INSERT INTO character_inventory(character_id, slot_key, slot_index, item_serial,"
              + " item_id, item_row_id, stack_count) VALUES (1001, 0, 0, 7777, 'AVATAR_WARRIOR_FACE', 1, 1)");
      seedQuickSlot(legacyDb, WARRIOR_CHAR_ID, 0, Map.of(0, 7777L));

      Map<String, Object> legacyRegOut = new LinkedHashMap<>();
      check(
          L015AvatarQuickSlotGuard.guardRegist(
              legacyDb, WARRIOR_CHAR_ID, townAlive, Map.of(0, 7777L), legacyRegOut),
          "legacy schema without expire_time column passes guardRegist");
      Map<String, Object> legacyEquipOut = new LinkedHashMap<>();
      L015AvatarQuickSlotCooldownStore legacyStore =
          new L015AvatarQuickSlotCooldownStore(3_000L, clock::get);
      check(
          L015AvatarQuickSlotGuard.guardEquip(
              legacyDb, WARRIOR_CHAR_ID, townAlive, 0, legacyEquipOut, legacyStore),
          "legacy schema without expire_time column passes guardEquip");
    } finally {
      legacyDb.close();
    }
  }

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("jfzr-l015-avatar-qs-guard-");
    Database db = new Database(dir.resolve("l015-guard.db").toString());
    try {
      seedSchema(db);
      Session townAlive = makeTownAliveSession(WARRIOR_CHAR_ID);
      testIllegalWearRejections(db, townAlive);
      testTownAliveGate(db);
      testCompliantPassAndCooldownLifecycle(db, townAlive);
      testPacketHelpers(db, townAlive);
      testConcurrentReserveAndLeaseEdgeCases(db, townAlive);
      testWhitespaceAndMissingExpireTime(db, townAlive, dir);
      System.out.println("{\"l015AvatarQuickSlotGuardAssertions\":" + assertions + ",\"status\":\"PASS\"}");
    } finally {
      db.close();
    }
  }
}
