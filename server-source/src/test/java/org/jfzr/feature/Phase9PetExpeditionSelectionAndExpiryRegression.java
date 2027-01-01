// 【模块职责】回归验证远征全量选宠（listAvailablePets/pickAvailablePet）与账本过期/删除宠物过滤。
// 【上下游】直接验证 Phase9WirePetGarden、Phase9PetExpeditionLedger 及 0xCCEF/0x54C1 线协议闭环。
// 【线程模型与不变量】独占临时 SQLite 库与 MutableClock，时间判定完全受服务端 game.now() 控制。
// 【修改后的验证入口】构建 server.jar 后运行本类及 PetExpeditionMutexRegression、L147PetInventoryExpiryOrphanTest。
package org.jfzr.feature;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.ItemHash;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.Phase9Wire;

public final class Phase9PetExpeditionSelectionAndExpiryRegression {
  private static final DateTimeFormatter SQLITE_UTC =
      DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneOffset.UTC);

  private static final class MutableClock extends Clock {
    long sec = 1_760_000_000L;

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

  private record ExploreReply(int status, long serial, int petHash) {}

  private static int assertions;

  private Phase9PetExpeditionSelectionAndExpiryRegression() {}

  private static void check(boolean ok, String label) {
    if (!ok) {
      throw new AssertionError("Assertion failed: " + label);
    }
    assertions++;
  }

  private static String utc(long epochSec) {
    return SQLITE_UTC.format(Instant.ofEpochSecond(epochSec));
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
    reader.u32(); // kind
    int status = (int) reader.u32();
    reader.u16();
    reader.u16();
    long serial = reader.u64();
    int petHash = (int) reader.u32();
    return new ExploreReply(status, serial, petHash);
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
            <item><key value="RARE"/><value value="2"/></item>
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
              <Duration value="10"/><!-- 분 --><NeedCharm value="0"/><RewardTableId value="Table_A1"/><Name value="AREA_1"/>
            </value></item>
            <item><key value="2"/><value>
              <Duration value="10"/><!-- 분 --><NeedCharm value="50"/><RewardTableId value="Table_A2"/><Name value="AREA_2"/>
            </value></item>
          </Areas>
        </PetExplorationInfo></allm>
        """;
    byte[] regBytes = regXml.getBytes(StandardCharsets.UTF_8);
    byte[] petBytes = petXml.getBytes(StandardCharsets.UTF_8);
    Files.write(dbDir.resolve("DBList.xml"), regBytes);
    Files.write(dbDir.resolve("PetExplorationInfo.xml"), petBytes);
    String h1 = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(regBytes));
    String h2 = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(petBytes));
    return h1 + ":" + h2;
  }

  private static void seedFullSchema(Database db) throws Exception {
    db.applySchema();
    Phase9Endgame.install(db);
    try (var conn = db.open();
        var st = conn.createStatement()) {
      PetAndServantLifecycleService.ensureSchema(conn);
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
              + "slot_key INTEGER NOT NULL DEFAULT 0,slot_index INTEGER NOT NULL DEFAULT 0,"
              + "item_serial INTEGER NOT NULL DEFAULT 0,item_serial_hi INTEGER NOT NULL DEFAULT 0,"
              + "item_id TEXT NOT NULL,item_row_id INTEGER DEFAULT 0,"
              + "grade TEXT DEFAULT 'N',durability REAL DEFAULT 100,"
              + "stack_count INTEGER DEFAULT 1,equipped INTEGER DEFAULT 0,"
              + "enhance_level INTEGER NOT NULL DEFAULT 0,"
              + "created_at TEXT DEFAULT CURRENT_TIMESTAMP,option_choice TEXT,"
              + "expire_time TEXT DEFAULT '',tab INTEGER NOT NULL DEFAULT 6)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_inventory_expansion("
              + "character_id INTEGER PRIMARY KEY,paid_expand_level INTEGER NOT NULL DEFAULT 0,"
              + "updated_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS InventoryExtendLevelInfo("
              + "src_file TEXT,ExpandLevel INTEGER,SlotSize INTEGER,CashInventoryNumber INTEGER)");
      st.execute(
          "INSERT INTO InventoryExtendLevelInfo VALUES('GeneralInfo_CN.xml',1,32,0)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS ItemInfo("
              + "row_id INTEGER PRIMARY KEY,Id TEXT,InventoryTab TEXT,MaxStackCount INTEGER,"
              + "MaxPossessionLimit INTEGER,Grade TEXT,EquipInfo_MaxDurability REAL,"
              + "UsableInfo_Params_key TEXT,UsableInfo_Params_value TEXT)");
      st.execute(
          "INSERT INTO ItemInfo VALUES"
              + "(101,'Reward_A1','MATERIAL_TAB',99,0,'HIGH',100.0,NULL,NULL),"
              + "(102,'Reward_A2','MATERIAL_TAB',99,0,'HIGH',100.0,NULL,NULL)");
    }
  }

  private static void resetPetState(Database db) throws Exception {
    try (var conn = db.open();
        var st = conn.createStatement()) {
      Phase9WirePetGarden.ensureBindingTable(conn);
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

  private static void testMultiPetBestFitSelection(
      Database db, Phase9Endgame game, MutableClock clock) throws Exception {
    resetPetState(db);
    try (var conn = db.open();
        var st = conn.createStatement()) {
      st.execute("INSERT INTO p4_account_collection VALUES(10,'PET','Pet_A'),(10,'PET','Pet_B')");
      st.execute(
          "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,item_id,grade,stack_count,expire_time,tab)"
              + " VALUES"
              + "(1,1,0,8001,'Pet_A','N',1,'',6),"
              + "(1,2,1,8002,'Pet_B','RARE',1,'',6)");
      // Pet_A: charm = 0; Pet_B: level 60 (/2=30) + evolve 1 (*15=15) + RARE (10) = 55 >= 50
      st.execute(
          "INSERT INTO p19_pet_instance"
              + "(pet_serial,character_id,pet_id,level,exp,satiety,max_satiety,evolve_stage,summoned,shape_id,updated_at)"
              + " VALUES"
              + "(8001,1,'Pet_A',0,0,100,100,0,0,'',1),"
              + "(8002,1,'Pet_B',60,0,100,100,1,0,'',1)");
      List<String> available = Phase9WirePetGarden.listAvailablePets(conn, 1L, clock.sec);
      check(
          available.equals(List.of("Pet_A", "Pet_B")),
          "listAvailablePets returns all idle pets, got " + available);
      check(
          "Pet_A".equals(Phase9WirePetGarden.pickAvailablePet(conn, 1L, clock.sec)),
          "pickAvailablePet returns first element of listAvailablePets");
    }

    // Area 2 (NeedCharm=50) must skip low-charm Pet_A and select Pet_B.
    ExploreReply highArea = decodeExploreReply(send(game, 0xCCEF, 2, 0, 0));
    check(
        highArea.status == 0
            && highArea.petHash == ItemHash.of("Pet_B")
            && highArea.serial == 8002L,
        "Area 2 dispatches second pet Pet_B when Pet_A charm is below requirement, got " + highArea);

    // Claim slot 0 so both are idle again, then Area 1 (NeedCharm=0) should pick Pet_A (lowest qualifying charm).
    clock.sec += 601;
    check(decodeExploreReply(send(game, 0x54C1, 1, Map.of(0, 1))).status == 0, "claim Pet_B succeeds");
    ExploreReply lowArea = decodeExploreReply(send(game, 0xCCEF, 1, 0, 0));
    check(
        lowArea.status == 0
            && lowArea.petHash == ItemHash.of("Pet_A")
            && lowArea.serial == 8001L,
        "Area 1 selects lowest qualifying charm Pet_A");
  }

  private static void testExpiredMythPetContributesZeroAndBlockedFromSelection(
      Database db, Phase9Endgame game, MutableClock clock) throws Exception {
    resetPetState(db);
    String past = utc(clock.sec - 60);
    String future = utc(clock.sec + 3600);
    try (var conn = db.open();
        var st = conn.createStatement()) {
      st.execute(
          "INSERT INTO p4_account_collection VALUES"
              + "(10,'PET','Pet_ExpiredMyth'),"
              + "(10,'PET','Pet_ValidLow')");
      st.execute(
          "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,item_id,grade,stack_count,expire_time,tab)"
              + " VALUES"
              + "(1,10,0,9001,'Pet_ExpiredMyth','MYTH',1,'" + past + "',6),"
              + "(1,11,1,9002,'Pet_ValidLow','N',1,'" + future + "',6)");
      st.execute(
          "INSERT INTO p19_pet_instance"
              + "(pet_serial,character_id,pet_id,level,exp,satiety,max_satiety,evolve_stage,summoned,shape_id,updated_at)"
              + " VALUES"
              + "(9001,1,'Pet_ExpiredMyth',40,0,100,100,2,0,'',1),"
              + "(9002,1,'Pet_ValidLow',0,0,100,100,0,0,'',1)");

      check(
          Phase9WirePetGarden.listAvailablePets(conn, 1L, clock.sec).equals(List.of("Pet_ValidLow")),
          "listAvailablePets excludes expired MYTH pet");
      check(
          Phase9PetExpeditionLedger.resolvePetSerial(conn, 1L, "Pet_ExpiredMyth", clock.sec) == 0L,
          "resolvePetSerial returns 0 for expired pet");
      check(
          Phase9PetExpeditionLedger.derivePetCharm(conn, 1L, "Pet_ExpiredMyth", 9001L, clock.sec) == 0,
          "derivePetCharm returns 0 (no +45 MYTH bonus or instance charm) for expired pet");
      check(
          Phase9PetExpeditionLedger.resolvePetCharm(conn, 1L, "Pet_ExpiredMyth", 9001L, clock.sec) == 0,
          "resolvePetCharm returns 0 for expired pet");
      check(
          Phase9PetExpeditionLedger.queryInventoryGrade(conn, 1L, "Pet_ExpiredMyth", 9001L, clock.sec)
              == null,
          "queryInventoryGrade returns null for expired pet");
    }

    // Area 2 (NeedCharm=50) must reject because Pet_ExpiredMyth is expired and Pet_ValidLow has charm 0.
    ExploreReply area2 = decodeExploreReply(send(game, 0xCCEF, 2, 0, 0));
    check(area2.status != 0, "Area 2 rejects when only qualifying pet is expired");

    // Area 1 (NeedCharm=0) skips Pet_ExpiredMyth and selects Pet_ValidLow.
    ExploreReply area1 = decodeExploreReply(send(game, 0xCCEF, 1, 0, 0));
    check(
        area1.status == 0
            && area1.petHash == ItemHash.of("Pet_ValidLow")
            && area1.serial == 9002L,
        "Area 1 skips expired MYTH pet and dispatches Pet_ValidLow");
  }

  private static void testExpiredPetCannotElevateSpecialClaimGradeAndServerClockBoundary(
      Database db, Phase9Endgame game, MutableClock clock) throws Exception {
    resetPetState(db);
    // Pet_TimedMyth is valid at clock.sec, expires at clock.sec + 120 (before 600s expedition finishes).
    String expireSoon = utc(clock.sec + 120);
    try (var conn = db.open();
        var st = conn.createStatement()) {
      st.execute("INSERT INTO p4_account_collection VALUES(10,'PET','Pet_TimedMyth')");
      st.execute(
          "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,item_id,grade,stack_count,expire_time,tab)"
              + " VALUES(1,20,0,9101,'Pet_TimedMyth','MYTH',1,'" + expireSoon + "',6)");
      st.execute(
          "INSERT INTO p19_pet_instance"
              + "(pet_serial,character_id,pet_id,level,exp,satiety,max_satiety,evolve_stage,summoned,shape_id,updated_at)"
              + " VALUES(9101,1,'Pet_TimedMyth',20,0,100,100,0,0,'',1)");
      // Give exactly 1 special ticket: N costs 1, MYTH costs 5.
      st.execute("INSERT INTO p9_goods(owner,item,n) VALUES(1,'Item_Pet_Special_Ticket',1)");

      // Before expiry: charm = 20/2 + 45 = 55 >= 50, grade = MYTH.
      check(
          Phase9PetExpeditionLedger.derivePetCharm(conn, 1L, "Pet_TimedMyth", 9101L, clock.sec) == 55,
          "before expiry timed MYTH pet derives charm 55 (10 + 45)");
      check(
          "MYTH".equals(
              Phase9PetExpeditionLedger.queryInventoryGrade(
                  conn, 1L, "Pet_TimedMyth", 9101L, clock.sec)),
          "before expiry queryInventoryGrade returns MYTH");
    }

    // Dispatch to Area 2 (NeedCharm=50) succeeds before expiry.
    ExploreReply d2 = decodeExploreReply(send(game, 0xCCEF, 2, 0, 0));
    check(d2.status == 0 && d2.serial == 9101L, "dispatch succeeds before server clock expiry");

    // Advance server clock by 601s -> expedition completes AND Pet_TimedMyth is now expired!
    clock.sec += 601;
    try (var conn = db.open()) {
      check(
          Phase9PetExpeditionLedger.derivePetCharm(conn, 1L, "Pet_TimedMyth", 9101L, clock.sec) == 0,
          "after server clock advances past expire_time, charm drops to 0");
      check(
          Phase9PetExpeditionLedger.queryInventoryGrade(conn, 1L, "Pet_TimedMyth", 9101L, clock.sec)
              == null,
          "after server clock advances past expire_time, grade drops to null");
    }

    // Special claim (claimMode=2) with 1 ticket succeeds using fallback N tier (cost=1), NOT MYTH tier (cost=5).
    ExploreReply c2 = decodeExploreReply(send(game, 0x54C1, 1, Map.of(0, 2)));
    check(c2.status == 0, "special claim uses fallback N grade (cost=1) once MYTH pet has expired");
    check(game.count("Item_Pet_Special_Ticket") == 0L, "1 ticket consumed for fallback N grade");

    // Now that the slot is freed, Pet_TimedMyth cannot be re-dispatched because clock.sec > expire_time.
    ExploreReply redispatch = decodeExploreReply(send(game, 0xCCEF, 1, 0, 0));
    check(redispatch.status != 0, "expired pet rejected on re-dispatch");
  }

  private static void testDeletedOrphanAndMixedRowsAndPureCollection(
      Database db, MutableClock clock) throws Exception {
    resetPetState(db);
    String past = utc(clock.sec - 10);
    String future = utc(clock.sec + 7200);
    try (var conn = db.open();
        var st = conn.createStatement()) {
      st.execute(
          "INSERT INTO p4_account_collection VALUES"
              + "(10,'PET','Pet_NegSlot'),"
              + "(10,'PET','Pet_ZeroStack'),"
              + "(10,'PET','Pet_Orphan'),"
              + "(10,'PET','Pet_Mixed'),"
              + "(10,'PET','Pet_PureCol')");
      st.execute(
          "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,item_id,grade,stack_count,expire_time,tab)"
              + " VALUES"
              + "(1,30,-1,9201,'Pet_NegSlot','MYTH',1,'',6),"
              + "(1,31,0,9202,'Pet_ZeroStack','MYTH',0,'',6),"
              + "(1,32,1,9204,'Pet_Mixed','MYTH',1,'" + past + "',6),"
              + "(1,33,2,9205,'Pet_Mixed','RARE',1,'" + future + "',6)");
      st.execute(
          "INSERT INTO p19_pet_instance"
              + "(pet_serial,character_id,pet_id,level,exp,satiety,max_satiety,evolve_stage,summoned,shape_id,updated_at)"
              + " VALUES"
              + "(9201,1,'Pet_NegSlot',50,0,100,100,2,0,'',1),"
              + "(9202,1,'Pet_ZeroStack',50,0,100,100,2,0,'',1),"
              + "(9203,1,'Pet_Orphan',50,0,100,100,2,0,'',1),"
              + "(9204,1,'Pet_Mixed',60,0,100,100,2,0,'',1),"
              + "(9205,1,'Pet_Mixed',10,0,100,100,0,0,'',1)");
      // Pet_Orphan had an inventory link, but its character_inventory row was hard-deleted.
      st.execute(
          "INSERT INTO p19_pet_inventory_link(pet_serial,character_id,created_at)"
              + " VALUES(9203,1,1)");

      List<String> available = Phase9WirePetGarden.listAvailablePets(conn, 1L, clock.sec);
      check(
          available.equals(List.of("Pet_Mixed", "Pet_PureCol")),
          "only Pet_Mixed (live copy) and Pet_PureCol (pure collection) are available, got " + available);

      // Soft-deleted & hard-deleted orphan pets contribute 0 serial, 0 charm, null grade.
      for (String invalid : List.of("Pet_NegSlot", "Pet_ZeroStack", "Pet_Orphan")) {
        check(
            Phase9PetExpeditionLedger.resolvePetSerial(conn, 1L, invalid, clock.sec) == 0L,
            invalid + " serial is 0");
        check(
            Phase9PetExpeditionLedger.derivePetCharm(conn, 1L, invalid, 0L, clock.sec) == 0,
            invalid + " charm is 0");
        check(
            Phase9PetExpeditionLedger.queryInventoryGrade(conn, 1L, invalid, 0L, clock.sec) == null,
            invalid + " grade is null");
      }

      // Pet_Mixed must use ONLY the live RARE row (9205: level 10/2=5 + RARE 10 = 15), NOT expired MYTH 9204.
      check(
          Phase9PetExpeditionLedger.resolvePetSerial(conn, 1L, "Pet_Mixed", clock.sec) == 9205L,
          "Pet_Mixed resolves live serial 9205");
      check(
          "RARE".equals(
              Phase9PetExpeditionLedger.queryInventoryGrade(conn, 1L, "Pet_Mixed", 9204L, clock.sec)),
          "Pet_Mixed grade ignores expired MYTH 9204 and returns live RARE");
      check(
          Phase9PetExpeditionLedger.derivePetCharm(conn, 1L, "Pet_Mixed", 9205L, clock.sec) == 15,
          "Pet_Mixed charm uses only live instance (5) + live RARE grade (10) = 15");
    }
  }

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("p9-pet-selection-expiry-");
    String digestPair = writeStockFixture(dir);
    var clock = new MutableClock();
    var solo = SoloBalance.from(new Properties());
    System.setProperty(StockPetExpeditions.CLOCK, digestPair);
    try (var db = new Database(dir.resolve("test.sqlite").toString(), solo)) {
      seedFullSchema(db);
      var game = new Phase9Endgame(db, 1, dir.toString(), clock);
      testMultiPetBestFitSelection(db, game, clock);
      testExpiredMythPetContributesZeroAndBlockedFromSelection(db, game, clock);
      testExpiredPetCannotElevateSpecialClaimGradeAndServerClockBoundary(db, game, clock);
      testDeletedOrphanAndMixedRowsAndPureCollection(db, clock);
    } finally {
      System.clearProperty(StockPetExpeditions.CLOCK);
    }
    System.out.println("Phase9PetExpeditionSelectionAndExpiryRegression PASS assertions=" + assertions);
  }
}
