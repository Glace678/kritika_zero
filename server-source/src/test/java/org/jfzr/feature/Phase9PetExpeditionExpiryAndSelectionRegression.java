// 【模块职责】验证远征全量选宠恢复、过期限时宠物过滤、已删除/负槽位过滤及服务端时钟一致性。
// 【上下游】调用 Phase9WirePetGarden、Phase9PetExpeditionLedger 与 Phase9GameplayRouter。
// 【不变量】仅使用临时目录与隔离 SQLite 库，通过可变服务端 Clock 确定性验证时间边界。
// 【修改后的验证入口】编译 server.jar 后运行 org.jfzr.feature.Phase9PetExpeditionExpiryAndSelectionRegression。
package org.jfzr.feature;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Connection;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.ItemHash;
import org.jfzr.protocol.P12ItemWireHelper;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.Phase9Wire;

public final class Phase9PetExpeditionExpiryAndSelectionRegression {
  private static final class MutableClock extends Clock {
    // 2024-10-25 23:33:20 UTC
    long sec = 1_729_900_000L;

    @Override
    public ZoneId getZone() {
      return ZoneOffset.UTC;
    }

    @Override
    public Clock withZone(ZoneId zone) {
      return Clock.fixed(instant(), zone);
    }

    @Override
    public Instant instant() {
      return Instant.ofEpochSecond(sec);
    }
  }

  private record ExploreReply(int status, long serial, int petHash, int level) {}

  private static int assertions;

  private Phase9PetExpeditionExpiryAndSelectionRegression() {}

  private static void check(boolean ok, String label) {
    if (!ok) {
      throw new AssertionError("Assertion failed: " + label);
    }
    assertions++;
  }

  private static Packet envelope(int op, byte[] payload) {
    byte[] framed = Arrays.copyOf(payload, payload.length + 3);
    int crc = 0;
    var header =
        new PacketWriter()
            .u16(FrameCodec.HEADER_LEN + framed.length)
            .u16(FrameCodec.HASH_NETSTREAM)
            .u16(op);
    for (byte b : header.bytes(payload).u8(0).toByteArray()) {
      crc ^= (b & 255) << 8;
      for (int i = 0; i < 8; i++) {
        crc = ((crc << 1) ^ ((crc & 32768) != 0 ? 0x8005 : 0)) & 65535;
      }
    }
    framed[framed.length - 2] = (byte) (crc >>> 8);
    framed[framed.length - 1] = (byte) crc;
    return new Packet(op, framed);
  }

  private static Packet send(Phase9Endgame game, int op, Object... fields) throws Exception {
    var shape =
        Phase9Wire.shapes().stream()
            .filter(candidate -> candidate.opcode() == op)
            .findFirst()
            .orElseThrow();
    byte[] body = Phase9Wire.encode(new Phase9Wire.Request(shape, List.of(fields)));
    return Phase9GameplayRouter.dispatch(game, envelope(op, body), null, 1, 1L);
  }

  private static ExploreReply decodeExploreReply(Packet reply) {
    var reader = new PacketReader(reply.body());
    reader.u32();
    int status = (int) reader.u32();
    reader.u16();
    reader.u16();
    long serial = reader.u64();
    int petHash = (int) reader.u32();
    int level = (int) reader.u32();
    reader.u16();
    reader.u16();
    reader.u64();
    reader.u8();
    skipRewards(reader);
    skipRewards(reader);
    check(reader.remaining() == 0, "0x9FD5 reply fully decoded");
    return new ExploreReply(status, serial, petHash, level);
  }

  private static void skipRewards(PacketReader reader) {
    reader.u16();
    reader.u16();
    int count = (int) reader.u32();
    for (int i = 0; i < count; i++) {
      P12ItemWireHelper.readTaggedItem(reader, "item_" + i);
    }
  }

  private static String sha256Hex(byte[] bytes) throws Exception {
    return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
  }

  private static String writeStockFixture(Path dir) throws Exception {
    Path dbDir = Files.createDirectories(dir.resolve("Common/Database"));
    String regXml =
        """
        <allm><DatabaseList>
          <PetExplorationInfoPath type="resource" value="/Database/PetExplorationInfo.xml"/>
        </DatabaseList></allm>
        """;
    String petXml =
        """
        <allm><PetExplorationInfo type="Apple::Sdb::PetExplorationInfo">
          <RepeatFactor value="2"/>
          <ReceiveSpecialRewardNeedItem value="Item_Pet_Special_Ticket"/>
          <ReceiveSpecialRewardNeedItemCount>
            <item><key value="N"/><value value="1"/></item>
            <item><key value="MYTH"/><value value="5"/></item>
          </ReceiveSpecialRewardNeedItemCount>
          <RewardTable>
            <item><key value="Table_A1"/><value>
              <item><ItemId value="Reward_A1"/><Count value="1"/><Probability value="1.0"/>
                <IsSpecial value="false"/><IsShowing value="true"/></item>
            </value></item>
            <item><key value="Table_A2"/><value>
              <item><ItemId value="Reward_A2"/><Count value="1"/><Probability value="1.0"/>
                <IsSpecial value="true"/><IsShowing value="true"/></item>
            </value></item>
          </RewardTable>
          <Areas>
            <item><key value="1"/><value>
              <Duration value="60"/><!-- 분 -->
              <NeedCharm value="0"/><RewardTableId value="Table_A1"/><Name value="AREA_1"/>
            </value></item>
            <item><key value="2"/><value>
              <Duration value="120"/><!-- 분 -->
              <NeedCharm value="50"/><RewardTableId value="Table_A2"/><Name value="AREA_2"/>
            </value></item>
          </Areas>
        </PetExplorationInfo></allm>
        """;
    byte[] regBytes = regXml.getBytes(StandardCharsets.UTF_8);
    byte[] petBytes = petXml.getBytes(StandardCharsets.UTF_8);
    Files.write(dbDir.resolve("DBList.xml"), regBytes);
    Files.write(dbDir.resolve("PetExplorationInfo.xml"), petBytes);
    return sha256Hex(regBytes) + ":" + sha256Hex(petBytes);
  }

  private static void seedFullSchema(Database db) throws Exception {
    db.applySchema();
    Phase9Endgame.install(db);
    try (var connection = db.open();
        var st = connection.createStatement()) {
      PetAndServantLifecycleService.ensureSchema(connection);
      Phase9WirePetGarden.ensureBindingTable(connection);
      st.execute("INSERT INTO account(id,login,password_hash) VALUES(10,'hero','')");
      st.execute(
          "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold)"
              + " VALUES(1,10,0,'Hero',1,60,1000)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS p4_account_collection("
              + "account_id INTEGER,category TEXT,collection_id TEXT,"
              + "PRIMARY KEY(account_id,category,collection_id))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS inventory_tab_map("
              + "tab_value INTEGER PRIMARY KEY,scope TEXT NOT NULL,code TEXT NOT NULL,"
              + "name_cn TEXT NOT NULL,evidence TEXT)");
      st.execute(
          "INSERT OR REPLACE INTO inventory_tab_map VALUES"
              + "(3,'ROLE','MATERIAL_TAB','材料','test'),"
              + "(6,'PET','PET_TAB','宠物背包','test')");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_inventory("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT,character_id INTEGER NOT NULL,"
              + "slot_key INTEGER NOT NULL,slot_index INTEGER NOT NULL,"
              + "item_serial INTEGER NOT NULL,item_serial_hi INTEGER DEFAULT 0,"
              + "item_id TEXT NOT NULL,item_row_id INTEGER DEFAULT 0,"
              + "grade TEXT DEFAULT 'NORMAL',durability REAL DEFAULT 100,"
              + "stack_count INTEGER DEFAULT 1,equipped INTEGER DEFAULT 0,"
              + "enhance_level INTEGER NOT NULL DEFAULT 0,"
              + "created_at TEXT DEFAULT CURRENT_TIMESTAMP,option_choice TEXT,"
              + "expire_time TEXT,tab INTEGER NOT NULL DEFAULT 0)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_inventory_expansion("
              + "character_id INTEGER PRIMARY KEY,paid_expand_level INTEGER NOT NULL DEFAULT 0,"
              + "updated_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS InventoryExtendLevelInfo("
              + "src_file TEXT,ExpandLevel INTEGER,SlotSize INTEGER,CashInventoryNumber INTEGER)");
      st.execute("INSERT INTO InventoryExtendLevelInfo VALUES('GeneralInfo_CN.xml',1,16,0)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS ItemInfo("
              + "row_id INTEGER PRIMARY KEY,Id TEXT,InventoryTab TEXT,MaxStackCount INTEGER,"
              + "MaxPossessionLimit INTEGER,Grade TEXT,EquipInfo_MaxDurability REAL,"
              + "UsableInfo_Params_key TEXT,UsableInfo_Params_value TEXT)");
      st.execute(
          "INSERT INTO ItemInfo VALUES"
              + "(101,'Reward_A1','MATERIAL_TAB',10,0,'HIGH',100.0,NULL,NULL),"
              + "(102,'Reward_A2','MATERIAL_TAB',10,0,'HIGH',100.0,NULL,NULL)");
    }
  }

  private static void resetPetTables(Database db) throws Exception {
    try (var conn = db.open();
        var st = conn.createStatement()) {
      st.execute("DELETE FROM p9_explore");
      st.execute("DELETE FROM p9_explore_pet_binding");
      st.execute("DELETE FROM p9_traits");
      st.execute("DELETE FROM p9_goods");
      st.execute("DELETE FROM p4_account_collection");
      st.execute("DELETE FROM character_inventory");
      st.execute("DELETE FROM p19_pet_instance");
      st.execute("DELETE FROM p19_pet_inventory_link");
    }
  }

  private static void testMultiPetSelectionRegression(
      Database db, Phase9Endgame game, MutableClock clock) throws Exception {
    resetPetTables(db);
    try (var conn = db.open();
        var st = conn.createStatement()) {
      st.execute("INSERT INTO p4_account_collection VALUES(10,'PET','Pet_A'),(10,'PET','Pet_B')");
      st.execute(
          "INSERT INTO character_inventory"
              + "(character_id,slot_key,slot_index,item_serial,item_id,grade,stack_count,tab,expire_time)"
              + " VALUES"
              + "(1,1,0,8001,'Pet_A','NORMAL',1,6,''),"
              + "(1,2,1,8002,'Pet_B','NORMAL',1,6,'')");
      st.execute(
          "INSERT INTO p19_pet_instance"
              + "(pet_serial,character_id,pet_id,level,exp,satiety,max_satiety,evolve_stage,summoned,shape_id,updated_at)"
              + " VALUES"
              + "(8001,1,'Pet_A',0,0,100,100,0,0,'',1),"
              + "(8002,1,'Pet_B',60,0,100,100,2,0,'',1)");
      List<String> available = Phase9WirePetGarden.listAvailablePets(conn, 1L, clock.sec);
      check(available.equals(List.of("Pet_A", "Pet_B")), "listAvailablePets returns all pets");
      check(
          "Pet_A".equals(Phase9WirePetGarden.pickAvailablePet(conn, 1L, clock.sec)),
          "pickAvailablePet returns first element");
    }

    ExploreReply area2 = decodeExploreReply(send(game, 0xCCEF, 2, 0, 0));
    check(
        area2.status == 0 && area2.petHash == ItemHash.of("Pet_B") && area2.serial == 8002L,
        "Area 2 skips low-charm Pet_A and dispatches qualifying Pet_B");
    clock.sec += 7201L;
    ExploreReply claim = decodeExploreReply(send(game, 0x54C1, 1, Map.of(0, 1)));
    check(claim.status == 0, "Area 2 claim succeeds");
  }

  private static void testExpiredMythPetFilteredEverywhere(
      Database db, Phase9Endgame game, MutableClock clock) throws Exception {
    resetPetTables(db);
    // clock.sec = 2024-10-25 23:33:20 UTC; expire_time = 2024-10-27 00:00:00 UTC
    clock.sec = 1_729_900_000L;
    try (var conn = db.open();
        var st = conn.createStatement()) {
      st.execute("INSERT INTO p4_account_collection VALUES(10,'PET','Pet_Myth')");
      st.execute(
          "INSERT INTO character_inventory"
              + "(character_id,slot_key,slot_index,item_serial,item_id,grade,stack_count,tab,expire_time)"
              + " VALUES(1,1,0,9101,'Pet_Myth','MYTH',1,6,'2024-10-27 00:00:00')");
      st.execute(
          "INSERT INTO p19_pet_instance"
              + "(pet_serial,character_id,pet_id,level,exp,satiety,max_satiety,evolve_stage,summoned,shape_id,updated_at)"
              + " VALUES(9101,1,'Pet_Myth',20,0,100,100,1,0,'',1)");
      // Before expiry: level/2 (10) + evolve*15 (15) + MYTH (45) = 70
      check(
          Phase9WirePetGarden.listAvailablePets(conn, 1L, clock.sec).equals(List.of("Pet_Myth")),
          "live MYTH pet is available before expire_time");
      check(
          Phase9PetExpeditionLedger.resolvePetSerial(conn, 1L, "Pet_Myth", clock.sec) == 9101L,
          "live MYTH pet resolves serial 9101");
      check(
          Phase9PetExpeditionLedger.derivePetCharm(conn, 1L, "Pet_Myth", 9101L, clock.sec) == 70,
          "live MYTH pet derives 70 charm (10+15+45)");
      check(
          "MYTH".equals(Phase9PetExpeditionLedger.queryInventoryGrade(conn, 1L, "Pet_Myth", 9101L, clock.sec)),
          "live MYTH pet resolves MYTH grade");
      st.execute("INSERT INTO p9_goods(owner,item,n) VALUES(1,'Item_Pet_Special_Ticket',5)");
    }

    // Dispatch before expiry
    ExploreReply dispatch = decodeExploreReply(send(game, 0xCCEF, 2, 0, 0));
    check(dispatch.status == 0 && dispatch.serial == 9101L, "live MYTH pet dispatches to Area 2");

    // Advance server clock past expire_time (2024-10-28 00:00:00 UTC)
    clock.sec = 1_730_073_600L;
    ExploreReply claim = decodeExploreReply(send(game, 0x54C1, 1, Map.of(0, 2)));
    check(claim.status == 0, "special claim succeeds with fallback N tier after expiry");
    // Special claim cost for N is 1 (MYTH would have been 5), so 4 tickets remain
    check(
        game.count("Item_Pet_Special_Ticket") == 4L,
        "expired MYTH pet falls back to N special ticket cost (1) instead of MYTH (5)");

    try (Connection conn = db.open()) {
      check(
          Phase9WirePetGarden.listAvailablePets(conn, 1L, clock.sec).isEmpty(),
          "expired MYTH pet excluded from listAvailablePets");
      check(
          Phase9WirePetGarden.pickAvailablePet(conn, 1L, clock.sec) == null,
          "pickAvailablePet returns null when only pet is expired");
      check(
          Phase9PetExpeditionLedger.resolvePetSerial(conn, 1L, "Pet_Myth", clock.sec) == 0L,
          "expired MYTH pet resolvePetSerial returns 0");
      check(
          Phase9PetExpeditionLedger.derivePetCharm(conn, 1L, "Pet_Myth", 9101L, clock.sec) == 0,
          "expired MYTH pet derivePetCharm returns 0 (no +45 bonus or instance charm)");
      check(
          Phase9PetExpeditionLedger.derivePetCharm(conn, 1L, "Pet_Myth", 0L, clock.sec) == 0,
          "expired MYTH pet derivePetCharm with serial=0 returns 0");
      check(
          Phase9PetExpeditionLedger.queryInventoryGrade(conn, 1L, "Pet_Myth", 9101L, clock.sec)
              == null,
          "expired MYTH pet queryInventoryGrade returns null");
    }

    ExploreReply rejected = decodeExploreReply(send(game, 0xCCEF, 1, 0, 0));
    check(rejected.status != 0, "dispatch rejected when only pet is expired");
  }

  private static void testDeletedNegativeSlotAndDuplicateInstanceFiltering(
      Database db, Phase9Endgame game, MutableClock clock) throws Exception {
    resetPetTables(db);
    clock.sec = 1_730_073_600L; // 2024-10-28 00:00:00 UTC
    try (var conn = db.open();
        var st = conn.createStatement()) {
      st.execute(
          "INSERT INTO p4_account_collection VALUES"
              + "(10,'PET','Pet_Deleted'),(10,'PET','Pet_NegSlot'),(10,'PET','Pet_Dual')");
      // Pet_Deleted: inventory row deleted, p19_pet_inventory_link still present
      st.execute(
          "INSERT INTO p19_pet_instance"
              + "(pet_serial,character_id,pet_id,level,exp,satiety,max_satiety,evolve_stage,summoned,shape_id,updated_at)"
              + " VALUES(9201,1,'Pet_Deleted',60,0,100,100,2,0,'',1)");
      st.execute(
          "INSERT INTO p19_pet_inventory_link(pet_serial,character_id,created_at)"
              + " VALUES(9201,1,1)");
      // Pet_NegSlot: slot_index = -1
      st.execute(
          "INSERT INTO character_inventory"
              + "(character_id,slot_key,slot_index,item_serial,item_id,grade,stack_count,tab,expire_time)"
              + " VALUES(1,1,-1,9202,'Pet_NegSlot','MYTH',1,6,'')");
      st.execute(
          "INSERT INTO p19_pet_instance"
              + "(pet_serial,character_id,pet_id,level,exp,satiety,max_satiety,evolve_stage,summoned,shape_id,updated_at)"
              + " VALUES(9202,1,'Pet_NegSlot',60,0,100,100,2,0,'',1)");
      // Pet_Dual: one expired MYTH row (9301) and one live NORMAL row (9302, level=20, evolve=0 -> charm 10)
      st.execute(
          "INSERT INTO character_inventory"
              + "(character_id,slot_key,slot_index,item_serial,item_id,grade,stack_count,tab,expire_time)"
              + " VALUES"
              + "(1,2,0,9301,'Pet_Dual','MYTH',1,6,'2024-10-27 00:00:00'),"
              + "(1,3,1,9302,'Pet_Dual','NORMAL',1,6,'2099-01-01 00:00:00')");
      st.execute(
          "INSERT INTO p19_pet_instance"
              + "(pet_serial,character_id,pet_id,level,exp,satiety,max_satiety,evolve_stage,summoned,shape_id,updated_at)"
              + " VALUES"
              + "(9301,1,'Pet_Dual',60,0,100,100,2,0,'',1),"
              + "(9302,1,'Pet_Dual',20,0,100,100,0,0,'',1)");

      check(
          Phase9WirePetGarden.listAvailablePets(conn, 1L, clock.sec).equals(List.of("Pet_Dual")),
          "listAvailablePets excludes deleted and negative-slot pets, keeps live Pet_Dual");
      check(
          Phase9PetExpeditionLedger.resolvePetSerial(conn, 1L, "Pet_Deleted", clock.sec) == 0L,
          "deleted pet resolves serial 0");
      check(
          Phase9PetExpeditionLedger.derivePetCharm(conn, 1L, "Pet_Deleted", 9201L, clock.sec) == 0,
          "deleted pet derives 0 charm");
      check(
          Phase9PetExpeditionLedger.resolvePetSerial(conn, 1L, "Pet_NegSlot", clock.sec) == 0L,
          "negative-slot pet resolves serial 0");
      check(
          Phase9PetExpeditionLedger.derivePetCharm(conn, 1L, "Pet_NegSlot", 9202L, clock.sec) == 0,
          "negative-slot pet derives 0 charm");
      check(
          Phase9PetExpeditionLedger.resolvePetSerial(conn, 1L, "Pet_Dual", clock.sec) == 9302L,
          "Pet_Dual resolves live serial 9302 and skips expired 9301");
      check(
          Phase9PetExpeditionLedger.derivePetCharm(conn, 1L, "Pet_Dual", 9302L, clock.sec) == 10,
          "Pet_Dual derives 10 charm from live 9302 instead of expired MYTH 9301");
      check(
          "NORMAL"
              .equals(
                  Phase9PetExpeditionLedger.queryInventoryGrade(
                      conn, 1L, "Pet_Dual", 9302L, clock.sec)),
          "Pet_Dual resolves NORMAL grade from live row");
    }

    // Area 2 (NeedCharm=50) must reject Pet_Dual because live charm is 10 (expired MYTH does not contribute)
    ExploreReply area2Rejected = decodeExploreReply(send(game, 0xCCEF, 2, 0, 0));
    check(area2Rejected.status != 0, "Area 2 rejects Pet_Dual when only expired copy was MYTH");
    // Area 1 (NeedCharm=0) succeeds with live serial 9302
    ExploreReply area1Ok = decodeExploreReply(send(game, 0xCCEF, 1, 0, 0));
    check(
        area1Ok.status == 0 && area1Ok.serial == 9302L,
        "Area 1 dispatches live Pet_Dual serial 9302");
  }

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("p9-pet-expiry-selection-");
    String digestPair = writeStockFixture(dir);
    var clock = new MutableClock();
    var solo = SoloBalance.from(new Properties());
    System.setProperty(StockPetExpeditions.CLOCK, digestPair);
    try (var db = new Database(dir.resolve("test.sqlite").toString(), solo)) {
      seedFullSchema(db);
      var game = new Phase9Endgame(db, 1, dir.toString(), clock);
      testMultiPetSelectionRegression(db, game, clock);
      testExpiredMythPetFilteredEverywhere(db, game, clock);
      testDeletedNegativeSlotAndDuplicateInstanceFiltering(db, game, clock);
    } finally {
      System.clearProperty(StockPetExpeditions.CLOCK);
    }
    System.out.println(
        "Phase9PetExpeditionExpiryAndSelectionRegression PASS assertions=" + assertions);
  }
}
