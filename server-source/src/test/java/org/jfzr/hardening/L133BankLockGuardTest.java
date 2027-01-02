// 【模块职责】回归验证银行物品锁在存入合并与页面整理路径的强制守卫及过期恢复行为。
// 【上游入口与下游输出】驱动 BankService 与 BankSync.handle，校验 p8_bank_item、character_inventory 与 S2C 帧序。
// 【线程模型与不变量】每个用例使用独立临时 SQLite 库，结束时关闭 GameContext、EmbeddedChannel 并清理临时目录。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 BankService 锁守卫或整理算法后编译并运行本回归类。

package org.jfzr.hardening;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.EquipmentDao;
import org.jfzr.data.dao.InventoryActionDao;
import org.jfzr.economy.BankService;
import org.jfzr.economy.BankSync;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.InventoryItemBusiness;
import org.jfzr.protocol.NativeItemCodec;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;
import org.jfzr.util.SlotKey;

public final class L133BankLockGuardTest {
  private static final int ACCOUNT_ID = 30;
  private static final int CHAR_ID = 301;
  private static final int CAT_PERSONAL = 0;
  private static final int CAT_SHARED = 1;
  private static final int TAB_MATERIAL = 2;

  private static final int OP_INIT_S2C = 0x063B;
  private static final int OP_PUT_ITEM_C2S = 0x8D61;
  private static final int OP_PUT_ITEM_S2C = 0x7ACE;
  private static final int OP_REARRANGE_C2S = 0xE2A8;
  private static final int OP_REARRANGE_S2C = 0x2F14;
  private static final int OP_SET_PAGE_ITEMS = 0xF7A5;

  private L133BankLockGuardTest() {}

  public static void main(String[] args) throws Exception {
    Path work = Files.createTempDirectory("l133-bank-lock-guard-");
    try {
      verifyPersonalBankLockGuard(work.resolve("personal-lock.db"));
      verifyMultiLockedRearrangeAndSyncFrames(work.resolve("multi-lock-sync.db"));
      verifySharedBankLockGuard(work.resolve("shared-lock.db"));
      System.out.println("PASS: L133BankLockGuardTest (put-merge guard + rearrange skip + expiry + shared)");
    } finally {
      deleteTree(work);
    }
  }

  private static void verifyPersonalBankLockGuard(Path dbPath) throws Exception {
    try (var db = openIsolatedDb(dbPath)) {
      var bank = new BankService(db);
      bank.initialize(CHAR_ID, CAT_PERSONAL);

      // 槽位 0 与槽位 6 放未锁物品，槽位 5 放已锁物品（数量 5）
      long slot0Id = insertBankItem(db, CHAR_ID, CAT_PERSONAL, 0, 0, 99, "Mat_Potion", 2);
      long slot5Id = insertBankItem(db, CHAR_ID, CAT_PERSONAL, 0, 5, 99, "Mat_Potion", 5);
      long slot6Id = insertBankItem(db, CHAR_ID, CAT_PERSONAL, 0, 6, 99, "Mat_Potion", 4);
      long futureUnlockMs = System.currentTimeMillis() + 3_600_000L;
      insertBankLock(db, slot5Id, CHAR_ID, CAT_PERSONAL, futureUnlockMs);
      insertBagItem(db, 6001, CHAR_ID, TAB_MATERIAL, 0, 99, "Mat_Potion", 10);

      // 1) 向已锁槽位 5 执行 putItem(3) 必须抛出锁拒绝异常，银行与背包均零变更
      expectLockedRejection(() -> bank.putItem(CHAR_ID, TAB_MATERIAL, 0, 3, CAT_PERSONAL, 0, 5));
      require(readBankStack(db, slot5Id) == 5, "已锁槽位合并被拒后 stack_count 必须保持 5");
      require(readBagStack(db, 6001) == 10, "已锁槽位合并被拒后背包数量必须保持 10");

      // 2) 页面整理：槽位 5 保持原位，槽位 0 不动，槽位 6 前移至槽位 1
      var rearranged = bank.rearrangePage(CHAR_ID, CAT_PERSONAL, 0);
      require(rearranged.size() == 3, "整理后物品总数必须保持 3");
      require(slotOf(rearranged, slot0Id) == 0, "槽位 0 未锁物品应留在槽位 0");
      require(slotOf(rearranged, slot6Id) == 1, "槽位 6 未锁物品应前移至槽位 1");
      require(slotOf(rearranged, slot5Id) == 5, "已锁槽位 5 物品必须保持在槽位 5");

      // 再次整理应幂等且保持完全一致
      var idempotent = bank.rearrangePage(CHAR_ID, CAT_PERSONAL, 0);
      require(slotOf(idempotent, slot0Id) == 0, "二次整理槽位 0 保持不变");
      require(slotOf(idempotent, slot6Id) == 1, "二次整理槽位 1 保持不变");
      require(slotOf(idempotent, slot5Id) == 5, "二次整理已锁槽位 5 保持不变");

      // 3) 将锁 unlock_at_ms 置为过去时间后，putItem 合并与 rearrangePage 紧凑均恢复正常
      long pastUnlockMs = System.currentTimeMillis() - 60_000L;
      exec(db, "UPDATE p12_bank_item_lock SET unlock_at_ms=" + pastUnlockMs + " WHERE bank_item_id=" + slot5Id);

      var merged = bank.putItem(CHAR_ID, TAB_MATERIAL, 0, 3, CAT_PERSONAL, 0, 5);
      require(merged.bankAfter().stackCount() == 8, "锁过期后合并应得到 8");
      require(readBankStack(db, slot5Id) == 8, "锁过期后数据库 stack_count 应为 8");
      require(readBagStack(db, 6001) == 7, "锁过期后背包应扣减 3 剩余 7");

      var compactedAfterExpiry = bank.rearrangePage(CHAR_ID, CAT_PERSONAL, 0);
      require(slotOf(compactedAfterExpiry, slot0Id) == 0, "锁过期整理后 slot0Id 留在槽位 0");
      require(slotOf(compactedAfterExpiry, slot6Id) == 1, "锁过期整理后 slot6Id 留在槽位 1");
      require(slotOf(compactedAfterExpiry, slot5Id) == 2, "锁过期整理后原槽位 5 物品应紧凑至槽位 2");
      System.out.println("PASS [1/3]: personal bank put-merge guard, rearrange skip, and expiry verified");
    }
  }

  private static void verifyMultiLockedRearrangeAndSyncFrames(Path dbPath) throws Exception {
    System.setProperty("jfzr.db.path", dbPath.toString());
    System.setProperty("jfzr.frame.mode", "framed");
    System.setProperty("singleplayer.rebalance.enabled", "true");
    var config = ServerConfig.load();
    var db = openIsolatedDb(dbPath);
    try (var ctx = newGameContext(config, db)) {
      var channel = new EmbeddedChannel();
      try {
        var session = bindSession(ctx, channel);
        var bank = new BankService(db);
        bank.initialize(CHAR_ID, CAT_PERSONAL);

        // 槽位 0 与槽位 2 已锁，槽位 3 与槽位 5 未锁
        long lock0Id = insertBankItem(db, CHAR_ID, CAT_PERSONAL, 0, 0, 99, "Mat_Potion", 5);
        long lock2Id = insertBankItem(db, CHAR_ID, CAT_PERSONAL, 0, 2, 99, "Mat_Potion", 6);
        long free3Id = insertBankItem(db, CHAR_ID, CAT_PERSONAL, 0, 3, 99, "Mat_Potion", 1);
        long free5Id = insertBankItem(db, CHAR_ID, CAT_PERSONAL, 0, 5, 99, "Mat_Potion", 2);
        long futureUnlockMs = System.currentTimeMillis() + 3_600_000L;
        insertBankLock(db, lock0Id, CHAR_ID, CAT_PERSONAL, futureUnlockMs);
        insertBankLock(db, lock2Id, CHAR_ID, CAT_PERSONAL, futureUnlockMs);
        insertBagItem(db, 6002, CHAR_ID, TAB_MATERIAL, 0, 99, "Mat_Potion", 9);

        // BankSync putItem 到已锁槽位 0：仅返回 OP_PUT_ITEM_S2C 错误码 1 且双端零变更
        byte[] putReq =
            new PacketWriter()
                .u32(TAB_MATERIAL).u32(0).u32(3)
                .u32(CAT_PERSONAL).u32(0).u32(0)
                .u8(0)
                .toByteArray();
        require(BankSync.handle(ctx, session, checkedPacket(OP_PUT_ITEM_C2S, putReq, 1)), "put handled");
        var putPackets = drainPackets(channel);
        require(putPackets.size() == 1 && putPackets.get(0).opcode() == OP_PUT_ITEM_S2C, "locked put error frame");
        require(new PacketReader(putPackets.get(0).body()).u32() == 1L, "locked put error result=1");
        require(readBankStack(db, lock0Id) == 5 && readBagStack(db, 6002) == 9, "locked put sync zero drift");

        // BankSync rearrangePage：帧序保持 OP_SET_PAGE_ITEMS + OP_REARRANGE_S2C，不发 OP_INIT_S2C
        byte[] rearrangeReq = new PacketWriter().u32(CAT_PERSONAL).u32(0).toByteArray();
        require(BankSync.handle(ctx, session, checkedPacket(OP_REARRANGE_C2S, rearrangeReq, 2)), "rearrange handled");
        var packets = drainPackets(channel);
        require(packets.size() == 2, "rearrange 必须严格返回 2 帧");
        require(packets.get(0).opcode() == OP_SET_PAGE_ITEMS, "帧 0 必须为 OP_SET_PAGE_ITEMS");
        require(packets.get(1).opcode() == OP_REARRANGE_S2C, "帧 1 必须为 OP_REARRANGE_S2C");
        for (Packet pkt : packets) {
          require(pkt.opcode() != OP_INIT_S2C, "rearrange 不得重发 OP_INIT_S2C");
        }
        require(new PacketReader(packets.get(1).body()).u32() == 0L, "rearrange result=0");

        // 槽位 0 与 2 保持原位，未锁物品应依次填入槽位 1 与槽位 3
        Map<Integer, Long> serialBySlot = decodePageSerials(packets.get(0));
        require(serialBySlot.size() == 4, "整理后页面物品数应为 4");
        require(Long.valueOf(lock0Id).equals(serialBySlot.get(0)), "已锁槽位 0 保持不变");
        require(Long.valueOf(free3Id).equals(serialBySlot.get(1)), "未锁物品 free3Id 应前移至槽位 1");
        require(Long.valueOf(lock2Id).equals(serialBySlot.get(2)), "已锁槽位 2 保持不变");
        require(Long.valueOf(free5Id).equals(serialBySlot.get(3)), "未锁物品 free5Id 应前移至槽位 3");
        System.out.println("PASS [2/3]: multi-locked rearrange and BankSync frame order verified");
      } finally {
        channel.finishAndReleaseAll();
      }
    }
  }

  private static void verifySharedBankLockGuard(Path dbPath) throws Exception {
    try (var db = openIsolatedDb(dbPath)) {
      var bank = new BankService(db);
      bank.initialize(CHAR_ID, CAT_SHARED);

      long lockedId = insertBankItem(db, ACCOUNT_ID, CAT_SHARED, 0, 4, 99, "Mat_Potion", 5);
      long unlockedId = insertBankItem(db, ACCOUNT_ID, CAT_SHARED, 0, 7, 99, "Mat_Potion", 3);
      long futureUnlockMs = System.currentTimeMillis() + 3_600_000L;
      insertBankLock(db, lockedId, ACCOUNT_ID, CAT_SHARED, futureUnlockMs);
      insertBagItem(db, 6003, CHAR_ID, TAB_MATERIAL, 0, 99, "Mat_Potion", 8);

      expectLockedRejection(() -> bank.putItem(CHAR_ID, TAB_MATERIAL, 0, 2, CAT_SHARED, 0, 4));
      require(readBankStack(db, lockedId) == 5 && readBagStack(db, 6003) == 8, "共享仓锁拒绝零变更");

      var rearranged = bank.rearrangePage(CHAR_ID, CAT_SHARED, 0);
      require(slotOf(rearranged, unlockedId) == 0, "共享仓未锁物品前移至槽位 0");
      require(slotOf(rearranged, lockedId) == 4, "共享仓已锁物品保持在槽位 4");
      System.out.println("PASS [3/3]: shared bank lock guard verified");
    }
  }

  private interface Action {
    void run() throws Exception;
  }

  private static void expectLockedRejection(Action action) throws Exception {
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      require(
          expected.getMessage() != null && expected.getMessage().startsWith("Bank item is locked until "),
          "意外异常信息: " + expected.getMessage());
      return;
    }
    throw new AssertionError("预期抛出银行物品锁拒绝异常，但调用成功");
  }

  private static int slotOf(List<BankService.BankItem> items, long id) {
    for (var item : items) {
      if (item.id() == id) {
        return item.slot();
      }
    }
    throw new AssertionError("未找到银行物品 id=" + id);
  }

  private static Map<Integer, Long> decodePageSerials(Packet packet) {
    require(packet.opcode() == OP_SET_PAGE_ITEMS, "expected OP_SET_PAGE_ITEMS");
    byte[] body = packet.body();
    var reader = new PacketReader(body);
    reader.u32(); // category
    reader.u32(); // page
    int pageCapacity = (int) reader.u32();
    require(reader.u16() == OpcodeHash.hash16("Items"), "Items field tag");
    require(reader.u16() == 14652, "Items array tag");
    require(reader.u32() == pageCapacity, "Items array length");
    var serialBySlot = new LinkedHashMap<Integer, Long>();
    for (int slot = 0; slot < pageCapacity; slot++) {
      require(reader.u16() == OpcodeHash.hash16("item_" + slot), "item_" + slot + " tag");
      var parsed = NativeItemCodec.decodePrefix(body, reader.position());
      long itemHash = ((Number) parsed.values().get("ItemHash")).longValue();
      if (itemHash != 0L) {
        serialBySlot.put(slot, ((Number) parsed.values().get("Serial")).longValue());
      }
      reader = new PacketReader(body, parsed.end());
    }
    return serialBySlot;
  }

  private static Database openIsolatedDb(Path dbPath) throws Exception {
    var props = new Properties();
    props.setProperty("singleplayer.rebalance.enabled", "true");
    var db = new Database(dbPath.toString(), SoloBalance.from(props));
    db.applySchema();
    try (var conn = db.open()) {
      InventoryActionDao.ensureBankItemLockSchema(conn);
    }
    exec(
        db,
        """
        CREATE TABLE IF NOT EXISTS character_inventory(
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            character_id INTEGER NOT NULL,
            slot_key INTEGER NOT NULL,
            slot_index INTEGER NOT NULL,
            item_serial INTEGER NOT NULL,
            item_serial_hi INTEGER DEFAULT 0,
            item_id TEXT NOT NULL,
            item_row_id INTEGER DEFAULT 0,
            grade TEXT DEFAULT 'COMMON',
            durability REAL DEFAULT 100,
            stack_count INTEGER DEFAULT 1,
            equipped INTEGER DEFAULT 0,
            enhance_level INTEGER NOT NULL DEFAULT 0,
            created_at TEXT DEFAULT CURRENT_TIMESTAMP,
            option_choice TEXT DEFAULT '',
            expire_time TEXT,
            tab INTEGER NOT NULL DEFAULT 0
        )
        """);
    exec(
        db,
        """
        CREATE TABLE IF NOT EXISTS ItemInfo(
            row_id INTEGER PRIMARY KEY,
            Id TEXT NOT NULL,
            BindType TEXT DEFAULT 'NONE',
            InventoryTab TEXT DEFAULT 'MATERIAL_TAB',
            MaxStackCount INTEGER DEFAULT 999,
            EquipInfo_MaxDurability REAL DEFAULT 0,
            ItemLevel INTEGER DEFAULT 1,
            EquipInfo_EquipPart TEXT DEFAULT '',
            src_file TEXT DEFAULT '',
            EquipInfo_Status_key TEXT DEFAULT '',
            EquipInfo_Status_value REAL DEFAULT 0
        )
        """);
    exec(
        db,
        """
        CREATE TABLE IF NOT EXISTS item_detail(
            equip_id INTEGER PRIMARY KEY,
            attack_power REAL DEFAULT 0
        )
        """);
    exec(
        db,
        """
        CREATE TABLE IF NOT EXISTS equipment_instance_status(
            instance_id INTEGER NOT NULL,
            kind TEXT NOT NULL,
            status_key TEXT NOT NULL,
            value REAL NOT NULL,
            source TEXT NOT NULL,
            PRIMARY KEY (instance_id, kind, status_key)
        )
        """);
    exec(
        db,
        "INSERT INTO ItemInfo(row_id,Id,BindType,InventoryTab,MaxStackCount) "
            + "VALUES(99,'Mat_Potion','NONE','MATERIAL_TAB',999)");
    exec(db, "INSERT INTO account(id,login,password_hash) VALUES(" + ACCOUNT_ID + ",'l133_lock_tester','')");
    exec(
        db,
        "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold) "
            + "VALUES(" + CHAR_ID + "," + ACCOUNT_ID + ",0,'L133LockTester',1,60,50000)");
    InventoryItemBusiness.bind(db, new EquipmentDao(db));
    return db;
  }

  private static long insertBankItem(
      Database db, long ownerId, int category, int page, int slot, long itemRowId, String itemId, int stack)
      throws Exception {
    String sql =
        "INSERT INTO p8_bank_item(owner_id,category,page,slot,item_row_id,item_id,stack_count,"
            + "enhance_level,grade,durability,option_choice) VALUES(?,?,?,?,?,?,?,0,'COMMON',100,'')";
    try (var conn = db.open(); var ps = conn.prepareStatement(sql)) {
      ps.setLong(1, ownerId);
      ps.setInt(2, category);
      ps.setInt(3, page);
      ps.setInt(4, slot);
      ps.setLong(5, itemRowId);
      ps.setString(6, itemId);
      ps.setInt(7, stack);
      ps.executeUpdate();
      try (var st = conn.createStatement(); var rs = st.executeQuery("SELECT last_insert_rowid()")) {
        require(rs.next(), "missing inserted bank item id");
        return rs.getLong(1);
      }
    }
  }

  private static void insertBankLock(
      Database db, long bankItemId, long ownerId, int category, long unlockAtMs) throws Exception {
    String sql =
        "INSERT INTO p12_bank_item_lock(bank_item_id,owner_id,category,unlock_at_ms) VALUES(?,?,?,?)";
    try (var conn = db.open(); var ps = conn.prepareStatement(sql)) {
      ps.setLong(1, bankItemId);
      ps.setLong(2, ownerId);
      ps.setInt(3, category);
      ps.setLong(4, unlockAtMs);
      ps.executeUpdate();
    }
  }

  private static void insertBagItem(
      Database db, long id, long charId, int tab, int slot, long itemRowId, String itemId, int stack)
      throws Exception {
    String sql =
        "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,item_serial_hi,"
            + "item_row_id,item_id,tab,stack_count,equipped,enhance_level,grade,durability,option_choice) "
            + "VALUES(?,?,?,?,?,0,?,?,?,?,0,0,'COMMON',100,'')";
    try (var conn = db.open(); var ps = conn.prepareStatement(sql)) {
      ps.setLong(1, id);
      ps.setLong(2, charId);
      ps.setInt(3, SlotKey.of(slot));
      ps.setInt(4, slot);
      ps.setLong(5, 700_000L + id);
      ps.setLong(6, itemRowId);
      ps.setString(7, itemId);
      ps.setInt(8, tab);
      ps.setInt(9, stack);
      ps.executeUpdate();
    }
  }

  private static int readBankStack(Database db, long bankItemId) throws Exception {
    try (var conn = db.open();
        var ps = conn.prepareStatement("SELECT stack_count FROM p8_bank_item WHERE id=?")) {
      ps.setLong(1, bankItemId);
      try (var rs = ps.executeQuery()) {
        require(rs.next(), "missing bank item row id=" + bankItemId);
        return rs.getInt(1);
      }
    }
  }

  private static int readBagStack(Database db, long bagId) throws Exception {
    try (var conn = db.open();
        var ps = conn.prepareStatement("SELECT stack_count FROM character_inventory WHERE id=?")) {
      ps.setLong(1, bagId);
      try (var rs = ps.executeQuery()) {
        require(rs.next(), "missing bag item row id=" + bagId);
        return rs.getInt(1);
      }
    }
  }

  private static GameContext newGameContext(ServerConfig config, Database db) throws Exception {
    var ctor = GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
    ctor.setAccessible(true);
    return ctor.newInstance(config, db);
  }

  private static Session bindSession(GameContext ctx, EmbeddedChannel channel) {
    var role = ctx.characters().findByLoginAndName("l133_lock_tester", "L133LockTester");
    require(role != null && role.id() == CHAR_ID, "test character lookup failed");
    var session = new Session("l133-bank-lock-test", channel, Stage.GAME);
    session.account("l133_lock_tester");
    session.accountId(ACCOUNT_ID);
    session.selectCharacter(role);
    session.playerSerial(CHAR_ID);
    session.currentStage("Ep01Village");
    session.villageEntry(true);
    session.combatPlayerHp(100);
    return session;
  }

  private static Packet checkedPacket(int opcode, byte[] payload, int sequence) {
    var body = ByteBuffer.allocate(payload.length + 3).order(ByteOrder.LITTLE_ENDIAN);
    body.put(payload).put((byte) sequence);
    int length = FrameCodec.HEADER_LEN + body.capacity();
    var input = ByteBuffer.allocate(length - 2).order(ByteOrder.LITTLE_ENDIAN);
    input.putShort((short) length).putShort((short) FrameCodec.HASH_NETSTREAM).putShort((short) opcode);
    input.put(body.array(), 0, body.position());
    int crc = 0;
    for (byte value : input.array()) {
      crc = crcStep(crc, value);
    }
    body.put((byte) (crc >>> 8)).put((byte) crc);
    return new Packet(opcode, body.array());
  }

  private static int crcStep(int crc, byte value) {
    int next = crc ^ ((value & 255) << 8);
    for (int i = 0; i < 8; i++) {
      int poly = (next & 32768) == 0 ? 0 : 0x8005;
      next = ((next << 1) ^ poly) & 65535;
    }
    return next;
  }

  private static List<Packet> drainPackets(EmbeddedChannel channel) {
    var result = new ArrayList<Packet>();
    channel.runPendingTasks();
    for (ByteBuf data = channel.readOutbound(); data != null; data = channel.readOutbound()) {
      try {
        int length = data.readUnsignedShortLE();
        require(data.readUnsignedShortLE() == FrameCodec.HASH_NETSTREAM, "frame signature");
        int opcode = data.readUnsignedShortLE();
        require(length == data.readableBytes() + FrameCodec.HEADER_LEN, "frame length");
        byte[] body = new byte[data.readableBytes()];
        data.readBytes(body);
        result.add(new Packet(opcode, body));
      } finally {
        data.release();
      }
    }
    return result;
  }

  private static void exec(Database db, String sql) throws Exception {
    try (var conn = db.open(); var st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static void deleteTree(Path dir) throws Exception {
    if (!Files.exists(dir)) {
      return;
    }
    try (var stream = Files.walk(dir)) {
      stream.sorted((a, b) -> b.compareTo(a)).forEach(path -> {
        try {
          Files.deleteIfExists(path);
        } catch (Exception ignored) {
          // Best-effort temp cleanup.
        }
      });
    }
  }

  private static void require(boolean ok, String message) {
    if (!ok) {
      throw new AssertionError(message);
    }
  }
}
