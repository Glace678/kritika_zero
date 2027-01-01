// 【模块职责】验证 L013 0xB7E4 按配方制作纹章、真实背包发放、满包回滚与 0x5B01 登记闭环。
// 【上游入口与下游输出】独立临时库与资源目录运行；覆盖多配方、并发双击、旧 p9_goods 隔离与复式账本。
// 【线程模型与不变量】每次运行使用全新临时目录；绝不修改真实存档，提交后核对外键与账本平衡。
// 【安全修改指南】扩展配方或品阶规则时同步补强多配方、满包堆叠与并发竞争反例。
package org.jfzr.expansion;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.dao.RewardInventory;
import org.jfzr.expansion.l013.L013CrestMakeHandler;
import org.jfzr.expansion.l013.L013CrestMakeHandler.MakeRequest;
import org.jfzr.expansion.l013.L013CrestMakeHandler.MakeResult;
import org.jfzr.feature.CollectionPassiveService;
import org.jfzr.feature.Phase9Endgame;
import org.jfzr.feature.Phase9GameplayRouter;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.Phase9Wire;
import org.jfzr.util.InventoryTabIndex;
import org.jfzr.util.SlotKey;

public final class L013CrestMakeClosureTest {
  private static final int CONSUME_TAB = InventoryTabIndex.of("CONSUME_TAB");
  private static final int MATERIAL_TAB = InventoryTabIndex.of("MATERIAL_TAB");
  private static final int[] CRC16_TABLE = buildCrc16Table();

  private static final String CREST_XML = """
      <allm><CrestCollectionInfo>
        <Crests>
          <item><key value="Crest_Alpha_One"/><value/></item>
          <item><key value="Crest_Alpha_Two"/><value/></item>
          <item><key value="Crest_Beta_Legend"/><value/></item>
        </Crests>
        <CollectionGroups><item><Collections>
          <item>
            <Id value="Group_Alpha"/>
            <Crests><item value="Crest_Alpha_One"/><item value="Crest_Alpha_Two"/></Crests>
          </item>
          <item>
            <Id value="Group_Beta"/>
            <Crests><item value="Crest_Beta_Legend"/></Crests>
          </item>
        </Collections></item></CollectionGroups>
        <CollectionEffects>
          <item>
            <Id value="Group_Alpha"/>
            <Crests><item value="Crest_Alpha_One"/><item value="Crest_Alpha_Two"/></Crests>
            <Status>
              <item><key value="AttackPower"/><value value="120.0"/></item>
              <item><key value="Critical"/><value value="5.5"/></item>
            </Status>
          </item>
          <item>
            <Id value="Group_Beta"/>
            <Crests><item value="Crest_Beta_Legend"/></Crests>
            <Status>
              <item><key value="Defense"/><value value="80.0"/></item>
            </Status>
          </item>
        </CollectionEffects>
      </CrestCollectionInfo></allm>
      """;

  private final Database db;
  private final String resourceRoot;
  private long nextSerial = 1000L;

  private L013CrestMakeClosureTest(Database db, String resourceRoot) {
    this.db = db;
    this.resourceRoot = resourceRoot;
  }

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l013-crest-closure-");
    Path dbDir = Files.createDirectories(tempDir.resolve("Common/Database"));
    Files.writeString(dbDir.resolve("CrestCollectionInfo_CN.xml"), CREST_XML);
    SoloBalance solo = new SoloBalance(true, 0, 0, 0, 1, 150, 0);
    String dbPath = tempDir.resolve("l013.db").toString();
    try (Database db = new Database(dbPath, solo)) {
      Phase9Endgame.install(db);
      L013CrestMakeClosureTest suite = new L013CrestMakeClosureTest(db, tempDir.toString());
      suite.initSchemaAndSeed();
      suite.testMultiRecipeAnd0x5B01Closure();
      suite.testFullInventoryRejectionAndStackTopUp();
      suite.testInvalidAndUncataloguedRecipes();
      suite.testConcurrentDoubleClickRace();
      suite.testWirePacketRoundTrip();
      suite.testFailClosedGradesAndMalformedPackets();
      suite.testLegacyFallbackEscrowLockGuard();
      suite.verifyLedgerAndIntegrity();
    }
    System.out.println("PASS L013CrestMakeClosureTest");
  }

  private void initSchemaAndSeed() throws Exception {
    try (Connection conn = db.open();
        Statement stmt = conn.createStatement()) {
      for (String sql : schemaStatements()) {
        stmt.execute(sql);
      }
      for (String sql : seedStatements()) {
        stmt.execute(sql);
      }
    }
  }

  private static List<String> schemaStatements() {
    return List.of(
        "CREATE TABLE account(id INTEGER PRIMARY KEY, login TEXT)",
        "CREATE TABLE game_character(id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL,"
            + " level INTEGER NOT NULL DEFAULT 60, gold INTEGER NOT NULL DEFAULT 0,"
            + " dia INTEGER NOT NULL DEFAULT 0)",
        "CREATE TABLE character_inventory_expansion(character_id INTEGER PRIMARY KEY,"
            + " paid_expand_level INTEGER NOT NULL DEFAULT 0)",
        "CREATE TABLE InventoryExtendLevelInfo(src_file TEXT, ExpandLevel INTEGER,"
            + " SlotSize INTEGER, CashInventoryNumber INTEGER)",
        "CREATE TABLE inventory_tab_map(tab_value INTEGER PRIMARY KEY, code TEXT, scope TEXT)",
        "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT NOT NULL, Grade TEXT,"
            + " InventoryTab TEXT, MaxStackCount TEXT, MaxPossessionLimit INTEGER DEFAULT 0,"
            + " EquipInfo_MaxDurability REAL DEFAULT 100, UsableInfo_UseEffect TEXT,"
            + " UsableInfo_Params_key TEXT, UsableInfo_Params_value TEXT)",
        "CREATE TABLE character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT,"
            + " character_id INTEGER NOT NULL, slot_key INTEGER NOT NULL,"
            + " slot_index INTEGER NOT NULL, item_serial INTEGER NOT NULL,"
            + " item_serial_hi INTEGER NOT NULL DEFAULT 0, item_id TEXT NOT NULL,"
            + " item_row_id INTEGER NOT NULL, grade TEXT DEFAULT '',"
            + " durability REAL DEFAULT 100, stack_count INTEGER NOT NULL,"
            + " equipped INTEGER NOT NULL DEFAULT 0, tab INTEGER NOT NULL,"
            + " enhance_level INTEGER NOT NULL DEFAULT 0, expire_time TEXT, option_choice TEXT)",
        "CREATE TABLE p4_account_collection(account_id INTEGER NOT NULL, category TEXT NOT NULL,"
            + " collection_id TEXT NOT NULL, PRIMARY KEY(account_id, category, collection_id))");
  }

  private static List<String> seedStatements() {
    return List.of(
        "INSERT INTO account VALUES(10, 'l013-user')",
        "INSERT INTO game_character VALUES(1, 10, 60, 0, 0)",
        "INSERT INTO InventoryExtendLevelInfo VALUES('GeneralInfo_CN.xml', 1, 4, 0)",
        "INSERT INTO inventory_tab_map VALUES(0, 'EQUIPMENT_TAB', 'ROLE'),"
            + "(1, 'CONSUME_TAB', 'ROLE'), (3, 'MATERIAL_TAB', 'SHARED')",
        "INSERT INTO ItemInfo VALUES"
            + "(101, 'CrestMaker_AAA_First_Bind', 'NORMAL', 'CONSUME_TAB', '10', 0, 100,"
            + " 'REGISTER_CREST', 'CrestId', 'Crest_Alpha_One'),"
            + "(102, 'CrestRegister_Alpha_Two', 'RARE', 'CONSUME_TAB', '10', 0, 100,"
            + " 'REGISTER_CREST', 'CrestId', 'Crest_Alpha_Two'),"
            + "(103, 'CrestRegister_Beta_Legend', 'LEGEND', 'CONSUME_TAB', '5', 0, 100,"
            + " 'REGISTER_CREST', 'CrestId', 'Crest_Beta_Legend'),"
            + "(104, 'CrestMaker_Specific_Beta', 'LEGEND', 'MATERIAL_TAB', '10', 0, 100,"
            + " 'MAKE_SPECIFIC_CREST', 'CrestId', 'Crest_Beta_Legend'),"
            + "(105, 'CrestRegister_Uncatalogued', 'NORMAL', 'CONSUME_TAB', '10', 0, 100,"
            + " 'REGISTER_CREST', 'CrestId', 'Crest_Not_In_Catalogue'),"
            + "(201, 'Material_Crest_NormalGrowth_N', 'NORMAL', 'MATERIAL_TAB', '999', 0, 100,"
            + " '', '', ''),"
            + "(202, 'Material_Crest_AdvancedGrowth_R', 'RARE', 'MATERIAL_TAB', '999', 0, 100,"
            + " '', '', ''),"
            + "(203, 'Material_Crest_AdvancedGrowth_N', 'NORMAL', 'MATERIAL_TAB', '999', 0, 100,"
            + " '', '', ''),"
            + "(204, 'Material_Crest_NormalGrowth_R', 'RARE', 'MATERIAL_TAB', '999', 0, 100,"
            + " '', '', ''),"
            + "(205, 'Material_Crest_NormalGrowth_C', 'COMMON', 'MATERIAL_TAB', '999', 0, 100,"
            + " '', '', ''),"
            + "(206, 'Material_Crest_AdvancedGrowth_C', 'COMMON', 'MATERIAL_TAB', '999', 0, 100,"
            + " '', '', ''),"
            + "(207, 'Material_Crest_AdvancedGrowth_L', 'LEGEND', 'MATERIAL_TAB', '999', 0, 100,"
            + " '', '', ''),"
            + "(301, 'Consume_Filler_Potion', 'NORMAL', 'CONSUME_TAB', '99', 0, 100, '', '', '')",
        "INSERT INTO p9_goods VALUES(1, 'CrestMaker_Legacy_Bind', 7)");
  }

  private void testMultiRecipeAnd0x5B01Closure() throws Exception {
    putItem(1, MATERIAL_TAB, 0, 201, "Material_Crest_NormalGrowth_N", "NORMAL", 10);
    putItem(1, MATERIAL_TAB, 1, 202, "Material_Crest_AdvancedGrowth_R", "RARE", 10);

    MakeResult alphaTwo = L013CrestMakeHandler.makeCrest(
        db, resourceRoot, 1,
        new MakeRequest("CrestRegister_Alpha_Two", "RARE", MATERIAL_TAB, 0, MATERIAL_TAB, 1, "r1"));
    check(alphaTwo.accepted(), "RARE recipe accepted");
    check("CrestRegister_Alpha_Two".equals(alphaTwo.createdItemId()), "not hardcoded LIMIT 1");
    check(alphaTwo.targetTab() == CONSUME_TAB, "lands in CONSUME_TAB");
    check(scalar("SELECT stack_count FROM character_inventory WHERE character_id=1 AND tab=3 AND slot_index=0") == 9,
        "RARE consumes 1 normal");
    check(scalar("SELECT stack_count FROM character_inventory WHERE character_id=1 AND tab=3 AND slot_index=1") == 8,
        "RARE consumes 2 advanced");

    MakeResult beta = L013CrestMakeHandler.makeCrest(
        db, resourceRoot, 1,
        new MakeRequest("CrestMaker_Specific_Beta", null, MATERIAL_TAB, 0, MATERIAL_TAB, 1, "r2"));
    check("CrestRegister_Beta_Legend".equals(beta.createdItemId()), "MAKE_SPECIFIC_CREST resolved");
    check(scalar("SELECT stack_count FROM character_inventory WHERE character_id=1 AND tab=3 AND slot_index=0") == 7,
        "LEGEND consumes 2 normal");
    check(scalar("SELECT stack_count FROM character_inventory WHERE character_id=1 AND tab=3 AND slot_index=1") == 6,
        "LEGEND consumes 2 advanced");

    MakeResult alphaOne = L013CrestMakeHandler.makeCrest(
        db, resourceRoot, 1,
        new MakeRequest("Crest_Alpha_One", "NORMAL", MATERIAL_TAB, 0, MATERIAL_TAB, 1, "r3"));
    check("CrestMaker_AAA_First_Bind".equals(alphaOne.createdItemId()), "CrestId lookup works");
    check(scalar("SELECT n FROM p9_goods WHERE owner=1 AND item='CrestMaker_Legacy_Bind'") == 7,
        "legacy p9_goods untouched");
    check(scalar("SELECT count(*) FROM p9_goods WHERE owner=1") == 1, "never writes p9_goods");

    check(dispatch0x5B01(alphaOne.targetSlot(), "Crest_Alpha_One"), "0x5B01 registers Alpha_One");
    check(CollectionPassiveService.bonuses(db, resourceRoot, 1).isEmpty(), "partial group inactive");
    check(dispatch0x5B01(alphaTwo.targetSlot(), "Crest_Alpha_Two"), "0x5B01 registers Alpha_Two");
    Map<String, Double> bonuses = CollectionPassiveService.bonuses(db, resourceRoot, 1);
    check(Double.valueOf(120.0).equals(bonuses.get("AttackPower")), "AttackPower passive active");
    check(Double.valueOf(5.5).equals(bonuses.get("Critical")), "Critical passive active");
    check(dispatch0x5B01(beta.targetSlot(), "Crest_Beta_Legend"), "0x5B01 registers Beta");
    check(Double.valueOf(80.0).equals(CollectionPassiveService.bonuses(db, resourceRoot, 1).get("Defense")),
        "Defense passive active");
  }

  private void testFullInventoryRejectionAndStackTopUp() throws Exception {
    clearTab(1, CONSUME_TAB);
    for (int slot = 0; slot < 4; slot++) {
      putItem(1, CONSUME_TAB, slot, 301, "Consume_Filler_Potion", "NORMAL", 1);
    }
    long normalBefore = scalar(
        "SELECT stack_count FROM character_inventory WHERE character_id=1 AND tab=3 AND slot_index=0");
    long advBefore = scalar(
        "SELECT stack_count FROM character_inventory WHERE character_id=1 AND tab=3 AND slot_index=1");
    long ledgerBefore = scalar("SELECT count(*) FROM economy_double_entry_journal");

    boolean rejected = false;
    try {
      L013CrestMakeHandler.makeCrest(
          db, resourceRoot, 1,
          new MakeRequest("CrestRegister_Alpha_Two", "RARE", MATERIAL_TAB, 0, MATERIAL_TAB, 1, "full-1"));
    } catch (RewardInventory.Full expected) {
      rejected = true;
    }
    check(rejected, "full CONSUME_TAB must throw RewardInventory.Full");
    check(scalar("SELECT stack_count FROM character_inventory WHERE character_id=1 AND tab=3 AND slot_index=0")
        == normalBefore, "full bag does not deduct normal material");
    check(scalar("SELECT stack_count FROM character_inventory WHERE character_id=1 AND tab=3 AND slot_index=1")
        == advBefore, "full bag does not deduct advanced material");
    check(scalar("SELECT count(*) FROM economy_double_entry_journal") == ledgerBefore,
        "full bag writes no ledger rows");

    execute("DELETE FROM character_inventory WHERE character_id=1 AND tab=? AND slot_index=3",
        CONSUME_TAB);
    putItem(1, CONSUME_TAB, 3, 102, "CrestRegister_Alpha_Two", "RARE", 1);
    MakeResult stacked = L013CrestMakeHandler.makeCrest(
        db, resourceRoot, 1,
        new MakeRequest("CrestRegister_Alpha_Two", "RARE", MATERIAL_TAB, 0, MATERIAL_TAB, 1, "stack-1"));
    check(stacked.targetSlot() == 3, "stacks into existing CONSUME_TAB slot when bag full");
    check(scalar("SELECT stack_count FROM character_inventory WHERE id=" + stacked.inventoryRowId()) == 2,
        "stack count incremented to 2");
  }

  private void testInvalidAndUncataloguedRecipes() throws Exception {
    clearTab(1, CONSUME_TAB);
    long normalBefore = scalar(
        "SELECT stack_count FROM character_inventory WHERE character_id=1 AND tab=3 AND slot_index=0");
    assertIllegalMake(new MakeRequest("NoSuch_Recipe", null, MATERIAL_TAB, 0, MATERIAL_TAB, 1, "bad-1"));
    assertIllegalMake(
        new MakeRequest("CrestRegister_Uncatalogued", null, MATERIAL_TAB, 0, MATERIAL_TAB, 1, "bad-2"));
    assertIllegalMake(
        new MakeRequest("CrestRegister_Alpha_Two", "LEGEND", MATERIAL_TAB, 0, MATERIAL_TAB, 1, "bad-3"));
    assertIllegalMake(new MakeRequest(null, "MYTHIC_NONE", MATERIAL_TAB, 0, MATERIAL_TAB, 1, "bad-4"));
    assertIllegalMake(new MakeRequest("Crest_Alpha_One", null, MATERIAL_TAB, 0, MATERIAL_TAB, 0, "bad-5"));
    check(scalar("SELECT stack_count FROM character_inventory WHERE character_id=1 AND tab=3 AND slot_index=0")
        == normalBefore, "invalid recipes never deduct materials");
  }

  private void testConcurrentDoubleClickRace() throws Exception {
    clearTab(1, CONSUME_TAB);
    clearTab(1, MATERIAL_TAB);
    putItem(1, MATERIAL_TAB, 4, 201, "Material_Crest_NormalGrowth_N", "NORMAL", 1);
    putItem(1, MATERIAL_TAB, 5, 203, "Material_Crest_AdvancedGrowth_N", "NORMAL", 1);

    CyclicBarrier barrier = new CyclicBarrier(2);
    try (var pool = Executors.newFixedThreadPool(2)) {
      List<Future<Boolean>> jobs = new ArrayList<>();
      for (int i = 0; i < 2; i++) {
        String key = "race-" + i;
        jobs.add(pool.submit(() -> {
          barrier.await(10, TimeUnit.SECONDS);
          try {
            L013CrestMakeHandler.makeCrest(
                db, resourceRoot, 1,
                new MakeRequest("Crest_Alpha_One", "NORMAL", MATERIAL_TAB, 4, MATERIAL_TAB, 5, key));
            return true;
          } catch (IllegalArgumentException expected) {
            return false;
          }
        }));
      }
      boolean first = jobs.getFirst().get(20, TimeUnit.SECONDS);
      boolean second = jobs.getLast().get(20, TimeUnit.SECONDS);
      check(first != second, "exactly one concurrent craft must succeed");
    }
    check(scalar("SELECT count(*) FROM character_inventory WHERE character_id=1 AND tab=" + MATERIAL_TAB)
        == 0, "single set of materials fully consumed");
    check(scalar("SELECT coalesce(sum(stack_count),0) FROM character_inventory WHERE character_id=1 AND tab="
        + CONSUME_TAB + " AND item_id='CrestMaker_AAA_First_Bind'") == 1, "exactly one crest granted");
  }

  private void testWirePacketRoundTrip() throws Exception {
    clearTab(1, CONSUME_TAB);
    clearTab(1, MATERIAL_TAB);
    putItem(1, MATERIAL_TAB, 2, 204, "Material_Crest_NormalGrowth_R", "RARE", 2);
    putItem(1, MATERIAL_TAB, 3, 202, "Material_Crest_AdvancedGrowth_R", "RARE", 2);

    Packet request = buildMakeWirePacket(2, 3);
    Packet reply = L013CrestMakeHandler.handlePacket(db, resourceRoot, 1, request);
    check(reply.opcode() == L013CrestMakeHandler.OPCODE_MAKE_CREST_ITEM_REPLY, "reply opcode 0x2F0B");
    DecodedReply ok = decodeReply(reply.body());
    check(ok.status() == 0 && "CrestRegister_Alpha_Two".equals(ok.text()),
        "same-grade RARE materials craft RARE crest");

    Packet deniedReply = L013CrestMakeHandler.handlePacket(db, resourceRoot, 1, request);
    DecodedReply denied = decodeReply(deniedReply.body());
    check(denied.status() == 1 && denied.text().isEmpty(), "second wire packet rejected when materials gone");
  }

  private void testFailClosedGradesAndMalformedPackets() throws Exception {
    clearTab(1, CONSUME_TAB);
    clearTab(1, MATERIAL_TAB);
    putItem(1, MATERIAL_TAB, 0, 205, "Material_Crest_NormalGrowth_C", "COMMON", 5);
    putItem(1, MATERIAL_TAB, 1, 206, "Material_Crest_AdvancedGrowth_C", "COMMON", 5);
    putItem(1, MATERIAL_TAB, 2, 201, "Material_Crest_NormalGrowth_N", "NORMAL", 5);
    putItem(1, MATERIAL_TAB, 3, 207, "Material_Crest_AdvancedGrowth_L", "LEGEND", 5);

    assertIllegalMake(new MakeRequest(null, null, MATERIAL_TAB, 0, MATERIAL_TAB, 1, "common-1"));
    assertDeniedReply(L013CrestMakeHandler.handlePacket(db, resourceRoot, 1, buildMakeWirePacket(0, 1)),
        "COMMON+COMMON with no COMMON candidate returns status=1");
    check(scalar("SELECT stack_count FROM character_inventory WHERE character_id=1 AND tab=3 AND slot_index=0") == 5,
        "COMMON normal material untouched");
    check(scalar("SELECT stack_count FROM character_inventory WHERE character_id=1 AND tab=3 AND slot_index=1") == 5,
        "COMMON advanced material untouched");

    assertIllegalMake(new MakeRequest(null, null, MATERIAL_TAB, 2, MATERIAL_TAB, 3, "mix-1"));
    assertDeniedReply(L013CrestMakeHandler.handlePacket(db, resourceRoot, 1, buildMakeWirePacket(2, 3)),
        "NORMAL+LEGEND mismatch returns status=1");
    check(scalar("SELECT stack_count FROM character_inventory WHERE character_id=1 AND tab=3 AND slot_index=2") == 5,
        "NORMAL material untouched on mismatch");
    check(scalar("SELECT stack_count FROM character_inventory WHERE character_id=1 AND tab=3 AND slot_index=3") == 5,
        "LEGEND material untouched on mismatch");
    check(scalar("SELECT count(*) FROM character_inventory WHERE character_id=1 AND tab=" + CONSUME_TAB) == 0,
        "no crest granted on fail-closed rejections");

    Packet truncated = new Packet(L013CrestMakeHandler.OPCODE_MAKE_CREST_ITEM, new byte[] {0x01, 0x02});
    assertDeniedReply(L013CrestMakeHandler.handlePacket(db, resourceRoot, 1, truncated),
        "2-byte truncated 0xB7E4 packet returns 0x2F0B status=1");
    Packet valid = buildMakeWirePacket(0, 1);
    byte[] badCrcBody = valid.body().clone();
    badCrcBody[badCrcBody.length - 1] ^= 0x55;
    assertDeniedReply(
        L013CrestMakeHandler.handlePacket(
            db, resourceRoot, 1, new Packet(L013CrestMakeHandler.OPCODE_MAKE_CREST_ITEM, badCrcBody)),
        "bad-CRC 0xB7E4 packet returns 0x2F0B status=1");
  }

  private void testLegacyFallbackEscrowLockGuard() throws Exception {
    clearTab(1, CONSUME_TAB);
    clearTab(1, MATERIAL_TAB);
    putItem(1, MATERIAL_TAB, 0, 204, "Material_Crest_NormalGrowth_R", "RARE", 3);
    putItem(1, MATERIAL_TAB, 1, 202, "Material_Crest_AdvancedGrowth_R", "RARE", 3);
    long normalUid = scalar("SELECT item_serial FROM character_inventory WHERE character_id=1 AND tab=3 AND slot_index=0");
    execute("CREATE TABLE IF NOT EXISTS trade_escrow_items("
        + "id INTEGER PRIMARY KEY, state TEXT, item_uid INTEGER, origin_uid INTEGER,"
        + " owner_id INTEGER, tab INTEGER, origin_slot INTEGER)");
    execute("CREATE TABLE IF NOT EXISTS auction_listings("
        + "id INTEGER PRIMARY KEY, status TEXT, item_uid INTEGER, origin_uid INTEGER,"
        + " seller_id INTEGER, tab INTEGER, origin_slot INTEGER)");
    execute("CREATE TABLE IF NOT EXISTS mail_attachments("
        + "id INTEGER PRIMARY KEY, mail_id INTEGER, state TEXT, item_uid INTEGER,"
        + " origin_uid INTEGER, tab INTEGER, origin_slot INTEGER)");
    execute("INSERT INTO trade_escrow_items VALUES(1, 'HELD', ?, ?, 1, ?, 0)", normalUid, normalUid, MATERIAL_TAB);
    String prev = System.getProperty("jfzr.ledger.legacyFallback");
    System.setProperty("jfzr.ledger.legacyFallback", "true");
    try {
      assertIllegalMake(new MakeRequest(null, null, MATERIAL_TAB, 0, MATERIAL_TAB, 1, "escrow-1"));
      assertDeniedReply(L013CrestMakeHandler.handlePacket(db, resourceRoot, 1, buildMakeWirePacket(0, 1)),
          "trade escrow-locked material rejected in legacyFallback mode");
      execute("DELETE FROM trade_escrow_items");
      execute("INSERT INTO auction_listings VALUES(1, 'ACTIVE', ?, ?, 1, ?, 0)", normalUid, normalUid, MATERIAL_TAB);
      assertIllegalMake(new MakeRequest(null, null, MATERIAL_TAB, 0, MATERIAL_TAB, 1, "escrow-2"));
      execute("DELETE FROM auction_listings");
      execute("INSERT INTO mail_attachments VALUES(1, 1, 'HELD', ?, ?, ?, 0)", normalUid, normalUid, MATERIAL_TAB);
      assertIllegalMake(new MakeRequest(null, null, MATERIAL_TAB, 0, MATERIAL_TAB, 1, "escrow-3"));
      check(scalar("SELECT stack_count FROM character_inventory WHERE character_id=1 AND tab=3 AND slot_index=0") == 3,
          "escrow-locked material not consumed");
    } finally {
      if (prev == null) {
        System.clearProperty("jfzr.ledger.legacyFallback");
      } else {
        System.setProperty("jfzr.ledger.legacyFallback", prev);
      }
      execute("DELETE FROM trade_escrow_items");
      execute("DELETE FROM auction_listings");
      execute("DELETE FROM mail_attachments");
    }
  }

  private static Packet buildMakeWirePacket(int normalSlot, int advancedSlot) {
    var shape = Phase9Wire.shapes().stream()
        .filter(s -> s.opcode() == L013CrestMakeHandler.OPCODE_MAKE_CREST_ITEM)
        .findFirst()
        .orElseThrow();
    byte[] payload = Phase9Wire.encode(
        new Phase9Wire.Request(shape, List.of("MATERIAL_TAB", normalSlot, "MATERIAL_TAB", advancedSlot)));
    return wrapNativePacket(L013CrestMakeHandler.OPCODE_MAKE_CREST_ITEM, payload);
  }

  private static void assertDeniedReply(Packet reply, String reason) {
    check(reply != null && reply.opcode() == L013CrestMakeHandler.OPCODE_MAKE_CREST_ITEM_REPLY,
        reason + " (opcode)");
    DecodedReply decoded = decodeReply(reply.body());
    check(decoded.status() == 1 && decoded.text().isEmpty(), reason);
  }

  private void verifyLedgerAndIntegrity() throws Exception {
    check(scalar("""
        SELECT count(*) FROM (SELECT tx_id, pair_no FROM economy_double_entry_journal
          GROUP BY tx_id, pair_no HAVING count(*)!=2 OR sum(delta_amount)!=0 OR sum(side)!=0
          OR count(DISTINCT item_uid)!=1)
        """) == 0, "all double-entry journal pairs balanced");
    check(scalar("SELECT count(*) FROM economy_double_entry_journal WHERE reason_opcode="
        + L013CrestMakeHandler.OPCODE_MAKE_CREST_ITEM) == 36, "6 crafts * 6 journal rows");
    check(scalar("SELECT count(*) FROM economy_double_entry_journal WHERE reason_opcode=23297") == 6,
        "3 registrations * 2 journal rows");
    check(scalar("SELECT count(*) FROM pragma_foreign_key_check") == 0, "foreign keys valid");
    check(scalar("SELECT count(*) FROM pragma_integrity_check WHERE integrity_check!='ok'") == 0,
        "sqlite integrity ok");
  }

  private boolean dispatch0x5B01(int slot, String expectedCrest) throws Exception {
    Packet req = wrapNativePacket(0x5B01, new PacketWriter().u32(slot).toByteArray());
    Phase9Endgame game = new Phase9Endgame(db, 1, resourceRoot, Clock.systemUTC());
    Packet reply = Phase9GameplayRouter.dispatch(game, req, null, 1, System.nanoTime());
    check(reply != null && reply.opcode() == 0x7B99, "0x7B99 reply");
    DecodedReply decoded = decodeReply(reply.body());
    return decoded.status() == 0 && expectedCrest.equals(decoded.text());
  }

  private void assertIllegalMake(MakeRequest req) throws Exception {
    try {
      L013CrestMakeHandler.makeCrest(db, resourceRoot, 1, req);
    } catch (IllegalArgumentException expected) {
      return;
    }
    throw new AssertionError("Expected IllegalArgumentException for " + req);
  }

  private void putItem(
      long owner, int tab, int slot, long itemRowId, String itemId, String grade, int count)
      throws Exception {
    long serial = ++nextSerial;
    execute(
        "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,"
            + "item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,tab)"
            + " VALUES(?,?,?,?,0,?,?,?,100,?,0,?)",
        owner, SlotKey.of(slot), slot, serial, itemId, itemRowId, grade, count, tab);
  }

  private void clearTab(long owner, int tab) throws Exception {
    execute("DELETE FROM character_inventory WHERE character_id=? AND tab=?", owner, tab);
  }

  private void execute(String sql, Object... args) throws Exception {
    try (Connection conn = db.open();
        var stmt = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        stmt.setObject(i + 1, args[i]);
      }
      stmt.execute();
    }
  }

  private long scalar(String sql) throws Exception {
    try (Connection conn = db.open();
        var stmt = conn.createStatement();
        var rows = stmt.executeQuery(sql)) {
      check(rows.next(), "missing scalar row: " + sql);
      return rows.getLong(1);
    }
  }

  private record DecodedReply(int status, String text) {}

  private static DecodedReply decodeReply(byte[] body) {
    ByteBuffer buf = ByteBuffer.wrap(body).order(ByteOrder.LITTLE_ENDIAN);
    int status = buf.getInt();
    int count = Short.toUnsignedInt(buf.getShort());
    check(count > 0 && buf.remaining() == 2 * count, "reply wide length");
    byte[] chars = new byte[(count - 1) * 2];
    buf.get(chars);
    check(buf.getShort() == 0, "reply wide terminator");
    return new DecodedReply(status, new String(chars, StandardCharsets.UTF_16LE));
  }

  private static Packet wrapNativePacket(int opcode, byte[] payload) {
    byte[] body = new byte[payload.length + 3];
    System.arraycopy(payload, 0, body, 0, payload.length);
    int total = FrameCodec.HEADER_LEN + body.length;
    int stream = FrameCodec.HASH_NETSTREAM;
    int crc = crcStep(
        crcStep(crcStep(crcStep(crcStep(crcStep(0, total), total >>> 8), stream), stream >>> 8),
            opcode),
        opcode >>> 8);
    for (int i = 0; i < body.length - 2; i++) {
      crc = crcStep(crc, body[i]);
    }
    body[body.length - 2] = (byte) ((crc >>> 8) & 0xFF);
    body[body.length - 1] = (byte) (crc & 0xFF);
    return new Packet(opcode, body);
  }

  private static int crcStep(int value, int input) {
    return ((value << 8) & 0xFFFF) ^ CRC16_TABLE[(value >>> 8) ^ (input & 0xFF)];
  }

  private static int[] buildCrc16Table() {
    int[] table = new int[256];
    for (int i = 0; i < table.length; i++) {
      int value = i << 8;
      for (int bit = 0; bit < 8; bit++) {
        int poly = (value & 0x8000) != 0 ? 0x8005 : 0;
        value = ((value << 1) ^ poly) & 0xFFFF;
      }
      table[i] = value;
    }
    return table;
  }

  private static void check(boolean condition, String reason) {
    if (!condition) {
      throw new AssertionError("L013CrestMakeClosureTest failed: " + reason);
    }
  }
}
