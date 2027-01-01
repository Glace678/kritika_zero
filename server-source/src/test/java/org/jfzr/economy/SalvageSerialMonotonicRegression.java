/* 【模块职责】隔离验证 item_serial_seq 单调分配、分解回收金库赎回与 0x6F6B 数据库异常回包。
 * 【上游入口与下游输出】创建临时 SQLite 库与 resource-minimal 公式，覆盖三条分配路径与 EconomyPacketRouter。
 * 【线程模型与不变量】单进程独占临时库；不依赖玩家存档，验证 UID 零碰撞、赎回原样还原与失败完整回滚。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改序列初始化、分解事务或异常回包分支时必须重跑本回归。
 */

package org.jfzr.economy;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Properties;
import java.util.SplittableRandom;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.EquipmentMigration;
import org.jfzr.data.dao.EquipmentDao;
import org.jfzr.data.dao.InventorySerialAllocator;
import org.jfzr.data.dao.RewardInventory;
import org.jfzr.feature.FeatureDb;
import org.jfzr.feature.WriteTxn;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.InventoryItemBusiness;
import org.jfzr.protocol.NativeItemCodec;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.Phase8EconomyCodec;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class SalvageSerialMonotonicRegression {
  private static final long OWNER = 1L;
  private static final String GEAR = "EQ_BlueSpring_75_01_Sword_00";
  private static final String SHARD = "material_Lapisium_Shard";
  private static final String STONE = "Event_Bind_EnhanceStone";
  private static final String POTION = "Event_healthpotion_1";
  private static final long START_GOLD = 500_000L;

  private SalvageSerialMonotonicRegression() {}

  public static void main(String[] args) throws Exception {
    System.setProperty("jfzr.p14.salvageRecoveryVault", "true");
    Path resource = args.length > 0
        ? Path.of(args[0]).toAbsolutePath().normalize()
        : Path.of("resource-minimal").toAbsolutePath().normalize();
    Path tempDir = Files.createTempDirectory("jfzr-salvage-serial-");
    verifyLazyInitAndUpperBound(tempDir.resolve("lazy.db"));
    verifyEndToEndSalvageAndRouter(tempDir.resolve("e2e.db"), resource);
    System.out.println("PASS SalvageSerialMonotonicRegression monotonic=true restore=true sqlErrorReply=true");
  }

  private static void verifyLazyInitAndUpperBound(Path dbFile) throws Exception {
    try (Database db = new Database(dbFile.toString(), SoloBalance.from(new Properties()));
        Connection conn = db.open();
        Statement sql = conn.createStatement()) {
      sql.execute("""
          CREATE TABLE character_inventory(
            id INTEGER PRIMARY KEY AUTOINCREMENT, item_serial INTEGER NOT NULL, item_serial_hi INTEGER DEFAULT 0
          )
          """);
      sql.execute("""
          CREATE TABLE p14_salvage_recovery(
            ticket INTEGER PRIMARY KEY AUTOINCREMENT, item_serial INTEGER NOT NULL, item_serial_hi INTEGER DEFAULT 0
          )
          """);
      sql.execute("""
          CREATE TABLE economy_auction_escrow(
            oid INTEGER PRIMARY KEY, item_uid INTEGER NOT NULL UNIQUE
          )
          """);
      sql.execute("INSERT INTO character_inventory(item_serial,item_serial_hi) VALUES(150000,0),(999999,1)");
      sql.execute("INSERT INTO p14_salvage_recovery(item_serial,item_serial_hi) VALUES(250000,0)");
      sql.execute("INSERT INTO economy_auction_escrow(oid,item_uid) VALUES(1,350000),(2,(1<<32)|999999)");
      try (var tx = new WriteTxn(conn)) {
        long first = InventorySerialAllocator.nextLowSerial(conn);
        long second = InventorySerialAllocator.nextLowSerial(conn);
        require(first == 350_001L && second == 350_002L,
            "lazy init did not honor max across inventory/salvage/escrow: " + first + "," + second);
        sql.execute("UPDATE item_serial_seq SET next_serial=4294967295 WHERE id=1");
        long last = InventorySerialAllocator.nextLowSerial(conn);
        require(last == 0xFFFFFFFFL, "expected max low serial boundary: " + last);
        try {
          InventorySerialAllocator.nextLowSerial(conn);
          throw new AssertionError("expected serial limit rejection above 0xFFFFFFFF");
        } catch (IllegalArgumentException expected) {
          require("Inventory serial limit".equals(expected.getMessage()), expected.getMessage());
        }
        tx.commit();
      }
    }
  }

  private static void verifyEndToEndSalvageAndRouter(Path dbFile, Path resource) throws Exception {
    Path cfgFile = dbFile.getParent().resolve("test-config.properties");
    Files.writeString(cfgFile,
        "db.path=" + dbFile.toString().replace("\\", "/") + "\n"
            + "resource.root=" + resource.toString().replace("\\", "/") + "\n"
            + "solo.enabled=true\n");
    System.setProperty("jfzr.config", cfgFile.toString());
    System.setProperty("jfzr.resourceRoot", resource.toString());
    ServerConfig config = ServerConfig.load();
    try (Database db = new Database(dbFile.toString(), config.soloBalance())) {
      seedDatabase(db, resource);
      verifySchemaWithSeq(db);
      long serialA = querySerialBySlot(db, 0, 5);
      byte[] wireBeforeA = encodeGearAt(db, 0, 5);

      // Step 1: Disassemble max-serial equipment A; materials merge into existing stacks.
      var formulas = new SalvageFormulas(resource);
      var service = new DisassembleService(db, formulas, new SplittableRandom(0));
      var disResult = service.execute(OWNER, List.of(new DisassembleService.Slot(0, 5)));
      require(disResult.grants().stream().allMatch(g -> g.item().slot() == 0),
          "expected disassembly materials to merge into existing slot-0 stacks");
      require(scalar(db, "SELECT count(*) FROM character_inventory WHERE character_id=1 AND tab=0") == 0,
          "equipment A should be removed from active inventory");
      long frozenUid = scalar(db, "SELECT uid FROM p14_salvage_recovery WHERE character_id=1");
      require(frozenUid == serialA, "frozen UID mismatch: " + frozenUid + " vs " + serialA);

      // Step 2: Allocate via RewardInventory.give (consumable + equipment B) and BuyBackService.
      long serialReward = allocateViaRewardInventory(db);
      require(serialReward > serialA, "RewardInventory recycled serial: " + serialReward);

      var gearB = allocateGearViaRewardInventory(db);
      int slotB = gearB.slot();
      require(slotB >= 0, "failed to add equipment B via RewardInventory");
      long serialB = querySerialBySlot(db, 0, slotB);
      require(serialB > serialReward, "RewardInventory recycled serial for equipment B: " + serialB);

      long serialBuyBack = allocateViaBuyBack(db);
      require(serialBuyBack > serialB, "BuyBackService recycled serial: " + serialBuyBack);
      require(scalar(db, "SELECT count(*) FROM character_inventory WHERE item_serial=? AND COALESCE(item_serial_hi,0)=0",
          serialA) == 0, "frozen UID collided with active inventory");

      // Step 3: Redeem A via SalvageRecoveryVault.restore, then disassemble B via 0x6F6B.
      var vault = new SalvageRecoveryVault(db);
      var offers = vault.offers(OWNER);
      require(offers.size() == 1, "expected 1 salvage offer");
      var recovered = vault.restore(OWNER, offers.getFirst().ticket());
      require(recovered.item().slot() == 5 && querySerialBySlot(db, 0, 5) == serialA,
          "equipment A not restored to original slot/serial");
      require(Arrays.equals(wireBeforeA, encodeGearAt(db, 0, 5)),
          "equipment A native encoding changed after restore");

      try (GameContext ctx = openContext(config, db)) {
        var channel = new EmbeddedChannel();
        Session session = authenticatedTownSession(ctx, channel);
        Packet disassembleB = buildDisassemblyPacket(0, slotB);
        require(EconomyPacketRouter.tryHandle(ctx, session, disassembleB), "0x6F6B not handled");
        List<Packet> okFrames = drainPackets(channel);
        require(findDisassemblyResultCode(okFrames) == 0, "expected 0x4BD5 result=0 for equipment B");
        require(okFrames.stream().anyMatch(p -> p.opcode() == 0xBDF0), "missing 0xBDF0 finished frame");
        require(scalar(db, "SELECT count(*) FROM p14_salvage_recovery WHERE uid=?", serialB) == 1,
            "equipment B not frozen in salvage vault");

        // Step 4: Inject SQLException on 0x6F6B and assert failure frame + rollback.
        verifySqlExceptionReplyAndRollback(ctx, db, session, channel);
      }
    }
  }

  private static void verifySqlExceptionReplyAndRollback(
      GameContext ctx, Database db, Session session, EmbeddedChannel channel) throws Exception {
    long goldBefore = scalar(db, "SELECT gold FROM game_character WHERE id=1");
    long gearCountBefore = scalar(db, "SELECT count(*) FROM character_inventory WHERE character_id=1 AND tab=0");
    long shardBefore = scalar(db,
        "SELECT COALESCE(SUM(stack_count),0) FROM character_inventory WHERE character_id=1 AND item_id=?", SHARD);
    try (Connection conn = db.open(); Statement sql = conn.createStatement()) {
      sql.execute("""
          CREATE TRIGGER fail_salvage_insert BEFORE INSERT ON p14_salvage_recovery
          BEGIN SELECT RAISE(ABORT, 'injected salvage db fault'); END
          """);
    }
    Packet disassembleA = buildDisassemblyPacket(0, 5);
    boolean handled = EconomyPacketRouter.tryHandle(ctx, session, disassembleA);
    require(handled, "0x6F6B fault should be handled without throwing");
    List<Packet> errFrames = drainPackets(channel);
    require(findDisassemblyResultCode(errFrames) == 1,
        "expected 0x4BD5 result=1 failure packet on SQLException");
    require(scalar(db, "SELECT gold FROM game_character WHERE id=1") == goldBefore,
        "wallet not rolled back on SQLException");
    require(scalar(db, "SELECT count(*) FROM character_inventory WHERE character_id=1 AND tab=0") == gearCountBefore,
        "equipment not rolled back on SQLException");
    require(scalar(db,
        "SELECT COALESCE(SUM(stack_count),0) FROM character_inventory WHERE character_id=1 AND item_id=?",
        SHARD) == shardBefore, "materials not rolled back on SQLException");
  }

  private static long allocateViaRewardInventory(Database db) throws Exception {
    return EconomyTransaction.write(db, conn -> {
      var grants = RewardInventory.give(conn, OWNER, POTION, 1);
      require(grants.size() == 1, "expected 1 new potion stack");
      return querySerialById(conn, grants.getFirst().item().id());
    });
  }

  private static FeatureDb.InvRow allocateGearViaRewardInventory(Database db) throws Exception {
    return EconomyTransaction.write(db, conn -> {
      var grants = RewardInventory.give(conn, OWNER, GEAR, 1);
      require(grants.size() == 1, "expected 1 new gear stack");
      return grants.getFirst().item();
    });
  }

  private static long allocateViaBuyBack(Database db) throws Exception {
    long potionId = scalar(db, "SELECT id FROM character_inventory WHERE character_id=1 AND item_id=? LIMIT 1", POTION);
    long ticket = EconomyTransaction.write(db, conn -> {
      EconomyTransaction.change(conn, "UPDATE character_inventory SET stack_count=2 WHERE id=?", potionId);
      long id = BuyBackService.remember(conn, OWNER, "VendorA", potionId, 1, 100L);
      EconomyTransaction.change(conn, "UPDATE character_inventory SET stack_count=1 WHERE id=?", potionId);
      return id;
    });
    var restored = new BuyBackService(db).restore(OWNER, "VendorA", ticket);
    try (Connection conn = db.open()) {
      return querySerialById(conn, restored.instance());
    }
  }

  private static void seedDatabase(Database db, Path resource) throws Exception {
    db.applySchema();
    EquipmentMigration.apply(db, resource.toString());
    InventoryItemBusiness.bind(db, new EquipmentDao(db, resource.toString()));
    try (Connection conn = db.open(); Statement sql = conn.createStatement()) {
      sql.execute("INSERT INTO account(id,login,password_hash) VALUES(1,'serial-test','')");
      sql.execute("INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold) "
          + "VALUES(1,1,0,'SerialHero',0,75," + START_GOLD + ")");
      sql.execute("CREATE TABLE IF NOT EXISTS inventory_tab_map(code TEXT,tab_value INTEGER,scope TEXT)");
      sql.execute("""
          INSERT INTO inventory_tab_map(code,tab_value,scope)
          VALUES('EQUIPMENT_TAB',0,'ROLE'),('CONSUME_TAB',1,'ROLE'),('MATERIAL_TAB',3,'ROLE')
          """);
      sql.execute("""
          CREATE TABLE IF NOT EXISTS character_inventory_expansion(
            character_id INTEGER PRIMARY KEY, paid_expand_level INTEGER
          )
          """);
      sql.execute("""
          CREATE TABLE IF NOT EXISTS InventoryExtendLevelInfo(
            ExpandLevel INT, SlotSize INT, CashInventoryNumber INT, src_file TEXT
          )
          """);
      sql.execute("INSERT INTO InventoryExtendLevelInfo VALUES(1,24,0,'GeneralInfo_CN.xml')");
      sql.execute("""
          CREATE TABLE IF NOT EXISTS ItemInfo(
            row_id INTEGER PRIMARY KEY, Id TEXT, ItemLevel INTEGER, Grade TEXT,
            InventoryTab TEXT, EquipInfo_EquipPart TEXT, Disassemblable TEXT,
            MaxStackCount INTEGER, MaxPossessionLimit INTEGER, EquipInfo_MaxDurability REAL,
            src_file TEXT, EquipInfo_Status_key TEXT, EquipInfo_Status_value TEXT
          )
          """);
      sql.execute("""
          INSERT INTO ItemInfo VALUES
            (1,'EQ_BlueSpring_75_01_Sword_00',75,'RARE','EQUIPMENT_TAB','MAIN_WEAPON','true',1,0,100.0,'Item/Weapon.xml','AttackPower','120'),
            (2,'material_Lapisium_Shard',1,'LOW','MATERIAL_TAB','','false',999,0,100.0,'Item/Material.xml',NULL,NULL),
            (3,'Event_Bind_EnhanceStone',1,'LOW','CONSUME_TAB','','false',999,0,100.0,'Item/Consume.xml',NULL,NULL),
            (4,'Event_healthpotion_1',1,'LOW','CONSUME_TAB','','false',99,0,100.0,'Item/Consume.xml',NULL,NULL)
          """);
      sql.execute("""
          CREATE TABLE IF NOT EXISTS ItemDisassemblyInfo(
            row_id INTEGER PRIMARY KEY, Id TEXT, src_file TEXT
          )
          """);
      sql.execute("""
          CREATE TABLE IF NOT EXISTS DisassemblyOutput(
            row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT,
            _ordinal TEXT, ItemId TEXT, QuantityRange TEXT
          )
          """);
      var quote = new SalvageFormulas(resource)
          .quote(GEAR, 75, "RARE", "EQUIPMENT_TAB", "MAIN_WEAPON", new SplittableRandom(0));
      try (var ps = conn.prepareStatement("INSERT INTO ItemDisassemblyInfo VALUES(1,?,?)")) {
        ps.setString(1, quote.outputKey());
        ps.setString(2, "ItemDisassemblyInfo.xml");
        ps.executeUpdate();
      }
      sql.execute("INSERT INTO DisassemblyOutput VALUES(1,'ItemDisassemblyInfo','1','0','" + SHARD + "','(2,2)')");
      sql.execute("""
          CREATE TABLE IF NOT EXISTS track2_merchant_sale(
            id INTEGER PRIMARY KEY AUTOINCREMENT, owner INTEGER, vendor TEXT, sold_for INTEGER,
            original_instance INTEGER, was_full INTEGER, original_tab INTEGER, original_slot INTEGER,
            item_id TEXT, item_row_id INTEGER, serial_lo INTEGER, serial_hi INTEGER, grade TEXT,
            durability REAL, enhance_level INTEGER, amount INTEGER, option_choice TEXT,
            expire_time TEXT, created_at TEXT, misses INTEGER
          )
          """);
      sql.execute("""
          CREATE TABLE IF NOT EXISTS track2_merchant_status(
            sale INTEGER, kind TEXT, status_key TEXT, value REAL, source TEXT
          )
          """);
      sql.execute("""
          CREATE TABLE IF NOT EXISTS solo_enhance_blessing(
            instance_id INTEGER PRIMARY KEY, character_id INTEGER NOT NULL, misses INTEGER NOT NULL DEFAULT 0
          )
          """);
      // Existing partial material stacks (slot 0 in tab 3 and tab 1) and max-serial equipment A in tab 0 slot 0.
      sql.execute("""
          INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,item_serial_hi,
            item_id,item_row_id,grade,durability,stack_count,equipped,enhance_level,tab)
          VALUES
            (1,0,0,100001,0,'material_Lapisium_Shard',2,'LOW',100.0,10,0,0,3),
            (1,0,0,100002,0,'Event_Bind_EnhanceStone',3,'LOW',100.0,5,0,0,1),
            (1,5,5,100005,0,'EQ_BlueSpring_75_01_Sword_00',1,'RARE',100.0,1,0,7,0)
          """);
      sql.execute("UPDATE item_serial_seq SET next_serial=100006 WHERE id=1");
    }
  }

  private static void verifySchemaWithSeq(Database db) throws SQLException {
    try (Connection conn = db.open()) {
      SalvageVaultSnapshot.verifySchema(conn);
    }
  }

  private static GameContext openContext(ServerConfig config, Database db) throws Exception {
    var ctor = GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
    ctor.setAccessible(true);
    return ctor.newInstance(config, db);
  }

  private static Session authenticatedTownSession(GameContext ctx, EmbeddedChannel channel) {
    var role = ctx.characters().findById(OWNER);
    require(role != null, "missing seeded role");
    var session = new Session("salvage-test", channel, Stage.GAME);
    session.account("serial-test");
    session.accountId(1L);
    session.selectCharacter(role);
    session.villageEntry(true);
    session.combatPlayerHp(1000);
    ctx.sessions().claimAccountOwnership(session);
    return session;
  }

  private static Packet buildDisassemblyPacket(int tab, int slot) {
    byte[] payload = new PacketWriter()
        .fieldTag("ItemDisassembleInfos").u16(Phase8EconomyCodec.ARRAY_TAG).u32(1)
        .fieldTag("item_0").u16(0x6F6B)
        .u32(tab).u32(slot).u32(1)
        .u32(Phase8EconomyCodec.DISASSEMBLY_EQUIPMENT)
        .toByteArray();
    byte[] body = Arrays.copyOf(payload, payload.length + 3);
    body[payload.length] = 0;
    int total = org.jfzr.protocol.FrameCodec.HEADER_LEN + body.length;
    int stream = org.jfzr.protocol.FrameCodec.HASH_NETSTREAM;
    int crc = crc16Step(crc16Step(crc16Step(crc16Step(crc16Step(crc16Step(
        0, total), total >>> 8), stream), stream >>> 8), 0x6F6B), 0x6F6B >>> 8);
    for (int i = 0; i < body.length - 2; i++) {
      crc = crc16Step(crc, body[i]);
    }
    body[body.length - 2] = (byte) ((crc >>> 8) & 0xFF);
    body[body.length - 1] = (byte) (crc & 0xFF);
    return new Packet(0x6F6B, body);
  }

  private static int crc16Step(int value, int input) {
    int cur = ((value >>> 8) ^ (input & 0xFF)) << 8;
    for (int bit = 0; bit < 8; bit++) {
      cur = ((cur << 1) ^ ((cur & 0x8000) != 0 ? 0x8005 : 0)) & 0xFFFF;
    }
    return ((value << 8) & 0xFFFF) ^ cur;
  }

  private static List<Packet> drainPackets(EmbeddedChannel channel) {
    var out = new ArrayList<Packet>();
    for (Object msg = channel.readOutbound(); msg != null; msg = channel.readOutbound()) {
      if (msg instanceof ByteBuf data) {
        try {
          int length = data.readUnsignedShortLE();
          require(data.readUnsignedShortLE() == org.jfzr.protocol.FrameCodec.HASH_NETSTREAM,
              "native frame signature");
          int opcode = data.readUnsignedShortLE();
          require(length == data.readableBytes() + org.jfzr.protocol.FrameCodec.HEADER_LEN,
              "native frame length");
          byte[] body = new byte[data.readableBytes()];
          data.readBytes(body);
          out.add(new Packet(opcode, body));
        } finally {
          data.release();
        }
      } else if (msg instanceof Packet p) {
        out.add(p);
      }
    }
    return out;
  }

  private static int findDisassemblyResultCode(List<Packet> frames) {
    for (Packet p : frames) {
      if (p.opcode() == 0x4BD5) {
        return (int) new PacketReader(p.body()).u32();
      }
    }
    return -1;
  }

  private static byte[] encodeGearAt(Database db, int tab, int slot) throws Exception {
    try (Connection conn = db.open();
        var ps = conn.prepareStatement(
            "SELECT id,item_row_id,option_choice FROM character_inventory WHERE character_id=1 AND tab=? AND slot_index=?")) {
      ps.setInt(1, tab);
      ps.setInt(2, slot);
      try (var rs = ps.executeQuery()) {
        require(rs.next(), "missing gear at tab=" + tab + " slot=" + slot);
        var row = new FeatureDb.InvRow(rs.getLong(1), slot, tab, rs.getLong(2), GEAR, 1, false, rs.getString(3));
        return NativeItemCodec.encode(InventoryItemBusiness.inventory(conn, row, 1));
      }
    }
  }

  private static long querySerialBySlot(Database db, int tab, int slot) throws SQLException {
    return scalar(db,
        "SELECT item_serial FROM character_inventory WHERE character_id=1 AND tab=? AND slot_index=?", tab, slot);
  }

  private static long querySerialById(Connection conn, long id) throws SQLException {
    try (var ps = conn.prepareStatement("SELECT item_serial FROM character_inventory WHERE id=?")) {
      ps.setLong(1, id);
      try (var rs = ps.executeQuery()) {
        require(rs.next(), "missing inventory row " + id);
        return rs.getLong(1);
      }
    }
  }

  private static long scalar(Database db, String sql, Object... args) throws SQLException {
    try (Connection conn = db.open()) {
      return SalvageVaultSnapshot.count(conn, sql, args);
    }
  }

  private static void require(boolean ok, String message) {
    if (!ok) {
      throw new AssertionError(message);
    }
  }
}
