/* 【模块职责】验证 ReforgeDiceService 与 EquipSlotUnlockService 的 stockSync 熔断、跨角色会话校验及 0x5722 精确帧长拦截。
 * 【上游入口与下游输出】通过 P12WaveRouter 与直接服务入口驱动临时 SQLite 库与夹具，断言 Result=1 且零写库。
 * 【线程模型与不变量】每次运行独占临时目录与数据库并在 finally 恢复系统属性；不污染全局配置或正式存档。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改动两项服务入口门禁后以 java -ea org.jfzr.hardening.L148StockKillSwitchTest 复测。
 */

package org.jfzr.hardening;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jfzr.admin.SqliteWriteBatchEngine;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.EquipSlotUnlockService;
import org.jfzr.feature.P12InventoryTransformService;
import org.jfzr.feature.P12StockSaveBridge;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.feature.ReforgeDiceService;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;

public final class L148StockKillSwitchTest {
  private static final int CHAR_ID = 9101;
  private static final int OTHER_CHAR_ID = 9102;
  private static final String DICE_MAT = "Mat_Dice_Stone";
  private static final String BELT_TICKET = "Item_Belt_Unlock_Ticket";
  private static final String BASE_UP_MAT = "MAT_BASE_UP";
  private static final String BASE_CHG_MAT = "MAT_BASE_CHG";
  private static final String BASE_STONE = "STONE_INT_40";
  private static int assertions;

  private L148StockKillSwitchTest() {}

  public static void main(String[] args) throws Exception {
    String prevStockSync = System.getProperty(P12StockSaveBridge.STOCK_SYNC_FLAG);
    String prevResourceRoot = System.getProperty("jfzr.resourceRoot");
    String prevResourceDir = System.getProperty(EquipSlotUnlockService.RESOURCE_DIR_PROP);
    Path tempDir = Files.createTempDirectory("jfzr-l148-killswitch-");
    Path resourceDir = tempDir.resolve("Resource");
    Path dbPath = tempDir.resolve("l148-killswitch.db");
    try {
      writeFixtures(resourceDir);
      System.setProperty("jfzr.resourceRoot", resourceDir.toString());
      System.setProperty(EquipSlotUnlockService.RESOURCE_DIR_PROP, resourceDir.toString());
      runSuite(dbPath);
      System.out.println("{\"l148StockKillSwitchAssertions\":" + assertions + ",\"status\":\"PASS\"}");
    } finally {
      restoreProperty(P12StockSaveBridge.STOCK_SYNC_FLAG, prevStockSync);
      restoreProperty("jfzr.resourceRoot", prevResourceRoot);
      restoreProperty(EquipSlotUnlockService.RESOURCE_DIR_PROP, prevResourceDir);
      deleteRecursively(tempDir);
    }
  }

  private static void runSuite(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString());
        SqliteWriteBatchEngine engine = new SqliteWriteBatchEngine(db, 5, 2)) {
      try {
        seedDatabase(db);
        P12WaveStateDao dao = new P12WaveStateDao(db, engine);
        Session ownerSession = makeSession(CHAR_ID, 20001, "KillSwitchOwner");
        Session otherSession = makeSession(OTHER_CHAR_ID, 20002, "KillSwitchOther");

        verifyStockSyncKillSwitch(db, engine, dao, ownerSession);
        verifyCrossCharacterSessionRejection(db, dao, otherSession);
        verifyUnlockTrailingGarbageBytesRejected(db, engine, dao, ownerSession);
        verifyPositiveControls(db, engine, ownerSession);
        check(engine.errors() == 0, "SqliteWriteBatchEngine must record zero errors");
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
      }
    }
  }

  private static void verifyStockSyncKillSwitch(
      Database db, SqliteWriteBatchEngine engine, P12WaveStateDao dao, Session ownerSession)
      throws Exception {
    System.setProperty(P12StockSaveBridge.STOCK_SYNC_FLAG, "false");
    try {
      // 1a. ReforgeDiceService via router dispatch
      int routedDiceResult = dispatchReforgeDice(db, ownerSession, encodeReforgeBody(0, 19, 1001L));
      check(routedDiceResult == 1, "ReforgeDice router dispatch returns Result=1 when stockSync=false");

      // 1b. ReforgeDiceService direct call
      Map<String, Object> diceOverrides = new LinkedHashMap<>();
      ReforgeDiceService.handleReforgeDice(
          dao,
          CHAR_ID,
          ownerSession,
          new Packet(P12InventoryTransformService.OP_REFORGE_DICE, encodeReforgeBody(0, 19, 1001L)),
          diceOverrides);
      check(Integer.valueOf(1).equals(diceOverrides.get("Result")),
          "ReforgeDice direct call returns Result=1 when stockSync=false");

      // 1c. EquipSlotUnlockService via router dispatch
      int routedUnlockResult = dispatchUnlock(db, engine, ownerSession, encodeUnlockBody(0, 20));
      check(routedUnlockResult == 1, "EquipSlotUnlock router dispatch returns Result=1 when stockSync=false");

      // 1d. EquipSlotUnlockService direct call
      Map<String, Object> unlockOverrides = new LinkedHashMap<>();
      EquipSlotUnlockService.handleUnlockEquipSlot(
          dao,
          CHAR_ID,
          ownerSession,
          new Packet(P12InventoryTransformService.OP_UNLOCK_EQUIP_SLOT, encodeUnlockBody(0, 20)),
          unlockOverrides);
      check(Integer.valueOf(1).equals(unlockOverrides.get("Result")),
          "EquipSlotUnlock direct call returns Result=1 when stockSync=false");

      // 1e. BaseStatusProgressionService (0x3028, 0x3161, 0xEF6B) via router dispatch
      check(
          dispatchBaseStatus(
                  db, ownerSession, P12InventoryTransformService.OP_INCREASE_BASE_STATUS, encodeBaseIncreaseBody(0, 21))
              == 1,
          "BaseStatus 0x3028 router dispatch returns Result=1 when stockSync=false");
      check(
          dispatchBaseStatus(
                  db,
                  ownerSession,
                  P12InventoryTransformService.OP_OVERRIDE_BASE_STATUS,
                  encodeBaseOverrideBody(0, 21, 1, 13))
              == 1,
          "BaseStatus 0x3161 router dispatch returns Result=1 when stockSync=false");
      check(
          dispatchBaseStatus(
                  db,
                  ownerSession,
                  P12InventoryTransformService.OP_CHANGE_BASE_STATUS,
                  encodeBaseChangeBody(0, 21, "AGI"))
              == 1,
          "BaseStatus 0xEF6B router dispatch returns Result=1 when stockSync=false");

      assertZeroMutations(db, "stockSync=false kill-switch");
    } finally {
      System.setProperty(P12StockSaveBridge.STOCK_SYNC_FLAG, "true");
    }
  }

  private static void verifyCrossCharacterSessionRejection(
      Database db, P12WaveStateDao dao, Session otherSession) throws Exception {
    System.setProperty(P12StockSaveBridge.STOCK_SYNC_FLAG, "true");

    // 2a. ReforgeDiceService cross-character session
    Map<String, Object> diceOverrides = new LinkedHashMap<>();
    ReforgeDiceService.handleReforgeDice(
        dao,
        CHAR_ID,
        otherSession,
        new Packet(P12InventoryTransformService.OP_REFORGE_DICE, encodeReforgeBody(0, 19, 1001L)),
        diceOverrides);
    check(Integer.valueOf(1).equals(diceOverrides.get("Result")),
        "ReforgeDice rejects mismatched clientSession.characterId()");

    // 2b. EquipSlotUnlockService cross-character session
    Map<String, Object> unlockOverrides = new LinkedHashMap<>();
    EquipSlotUnlockService.handleUnlockEquipSlot(
        dao,
        CHAR_ID,
        otherSession,
        new Packet(P12InventoryTransformService.OP_UNLOCK_EQUIP_SLOT, encodeUnlockBody(0, 20)),
        unlockOverrides);
    check(Integer.valueOf(1).equals(unlockOverrides.get("Result")),
        "EquipSlotUnlock rejects mismatched clientSession.characterId()");

    // 2c. EquipSlotUnlockService null session in STOCK_AUTHORITATIVE mode
    Map<String, Object> nullSessionOverrides = new LinkedHashMap<>();
    EquipSlotUnlockService.handleUnlockEquipSlot(
        dao,
        CHAR_ID,
        null,
        new Packet(P12InventoryTransformService.OP_UNLOCK_EQUIP_SLOT, encodeUnlockBody(0, 20)),
        nullSessionOverrides);
    check(Integer.valueOf(1).equals(nullSessionOverrides.get("Result")),
        "EquipSlotUnlock rejects null clientSession in STOCK_AUTHORITATIVE mode");

    assertZeroMutations(db, "cross-character session rejection");
  }

  private static void verifyUnlockTrailingGarbageBytesRejected(
      Database db, SqliteWriteBatchEngine engine, P12WaveStateDao dao, Session ownerSession)
      throws Exception {
    System.setProperty(P12StockSaveBridge.STOCK_SYNC_FLAG, "true");
    byte[] malformed16Bytes =
        new PacketWriter().u32(1).u16(2).u32(0).u16(20).u32(0xDEADBEEFL).toByteArray();
    check(malformed16Bytes.length == 16, "Malformed unlock fixture must be 16 bytes");

    int routedResult = dispatchUnlock(db, engine, ownerSession, malformed16Bytes);
    check(routedResult == 1, "EquipSlotUnlock router dispatch rejects 16-byte trailing garbage");

    Map<String, Object> directOverrides = new LinkedHashMap<>();
    EquipSlotUnlockService.handleUnlockEquipSlot(
        dao,
        CHAR_ID,
        ownerSession,
        new Packet(P12InventoryTransformService.OP_UNLOCK_EQUIP_SLOT, malformed16Bytes),
        directOverrides);
    check(Integer.valueOf(1).equals(directOverrides.get("Result")),
        "EquipSlotUnlock direct call rejects 16-byte trailing garbage");

    assertZeroMutations(db, "16-byte trailing garbage rejection");
  }

  private static void verifyPositiveControls(
      Database db, SqliteWriteBatchEngine engine, Session ownerSession) throws Exception {
    System.setProperty(P12StockSaveBridge.STOCK_SYNC_FLAG, "true");

    int diceResult = dispatchReforgeDice(db, ownerSession, encodeReforgeBody(0, 19, 1001L));
    check(diceResult == 0, "Positive control: valid ReforgeDice succeeds when stockSync=true");
    check(readGold(db, CHAR_ID) == 195000L, "Positive control: ReforgeDice deducted 5000 gold");
    check(readItemStack(db, CHAR_ID, DICE_MAT) == 7, "Positive control: ReforgeDice deducted 3 stones");

    int unlockResult = dispatchUnlock(db, engine, ownerSession, encodeUnlockBody(0, 20));
    check(unlockResult == 0, "Positive control: exact 12-byte EquipSlotUnlock succeeds when stockSync=true");
    check(readGold(db, CHAR_ID) == 145000L, "Positive control: EquipSlotUnlock deducted 50000 gold");
    check(readItemStack(db, CHAR_ID, BELT_TICKET) == 1, "Positive control: EquipSlotUnlock deducted 2 tickets");
    check(countUnlocks(db, CHAR_ID, "BELT") == 1, "Positive control: BELT unlock row inserted");
  }

  private static void assertZeroMutations(Database db, String context) throws Exception {
    check(readGold(db, CHAR_ID) == 200000L, context + ": gold unchanged");
    check(readItemStack(db, CHAR_ID, DICE_MAT) == 10, context + ": dice materials unchanged");
    check(readItemStack(db, CHAR_ID, BELT_TICKET) == 3, context + ": unlock tickets unchanged");
    check(readItemStack(db, CHAR_ID, BASE_UP_MAT) == 5, context + ": base increase mats unchanged");
    check(readItemStack(db, CHAR_ID, BASE_CHG_MAT) == 3, context + ": base change mats unchanged");
    check(readItemStack(db, CHAR_ID, BASE_STONE) == 2, context + ": base override stones unchanged");
    check(countUnlocks(db, CHAR_ID, "BELT") == 0, context + ": zero unlock rows inserted");
    check(countDiceReforgeRows(db, CHAR_ID) == 0, context + ": zero dice reforge rows inserted");
    check(countBaseStatusRows(db, CHAR_ID) == 0, context + ": zero base status rows inserted");
  }

  private static int dispatchReforgeDice(Database db, Session session, byte[] body) {
    List<Packet> replies = new ArrayList<>();
    boolean handled =
        P12WaveRouter.dispatch(
            db, session, new Packet(P12InventoryTransformService.OP_REFORGE_DICE, body), replies::add);
    check(handled && replies.size() == 1, "0xC844 must dispatch with 1 reply");
    PacketReader reader = new PacketReader(replies.get(0).body());
    return (int) reader.u32();
  }

  private static int dispatchUnlock(
      Database db, SqliteWriteBatchEngine engine, Session session, byte[] body) {
    List<Packet> sink = new ArrayList<>();
    boolean handled =
        P12WaveRouter.dispatch(
            db,
            engine,
            session,
            new Packet(P12InventoryTransformService.OP_UNLOCK_EQUIP_SLOT, body),
            sink::add);
    check(handled && sink.size() == 1, "0x5722 must dispatch with 1 reply");
    Map<String, Object> decoded =
        P12BinaryWireCodec.decodeReply(
            P12BinaryWireCodec.route(P12InventoryTransformService.OP_UNLOCK_EQUIP_SLOT),
            sink.get(0).body());
    Object result = decoded.get("Result");
    check(result instanceof Number, "0xF35E reply must contain numeric Result");
    return ((Number) result).intValue();
  }

  private static byte[] encodeReforgeBody(int tab, int slot, long instanceId) {
    return new PacketWriter().u32(tab).u32(slot).u64(instanceId).toByteArray();
  }

  private static byte[] encodeUnlockBody(int tab, int slot) {
    return new PacketWriter().u32(1).u16(2).u32(tab).u16(slot).toByteArray();
  }

  private static int dispatchBaseStatus(Database db, Session session, int opcode, byte[] body) {
    List<Packet> sink = new ArrayList<>();
    boolean handled = P12WaveRouter.dispatch(db, session, new Packet(opcode, body), sink::add);
    check(handled && sink.size() == 1, "0x" + Integer.toHexString(opcode) + " must dispatch with 1 reply");
    Map<String, Object> decoded =
        P12BinaryWireCodec.decodeReply(P12BinaryWireCodec.route(opcode), sink.get(0).body());
    Object result = decoded.get("Result");
    check(result instanceof Number, "0x" + Integer.toHexString(opcode) + " reply must contain numeric Result");
    return ((Number) result).intValue();
  }

  private static byte[] encodeBaseIncreaseBody(int tab, int slot) {
    return new PacketWriter().u32(0).u16(1).u32(tab).u16(slot).toByteArray();
  }

  private static byte[] encodeBaseOverrideBody(
      int targetTab, int targetSlot, int stoneTab, int stoneSlot) {
    return new PacketWriter()
        .u32(0).u16(1).u32(targetTab).u16(targetSlot).u32(stoneTab).u16(stoneSlot).toByteArray();
  }

  private static byte[] encodeBaseChangeBody(int tab, int slot, String statusId) {
    return new PacketWriter()
        .u32(0).u16(1).u32(tab).u16(slot).bytes(RoleListBuilder.wstr(statusId)).toByteArray();
  }

  private static Session makeSession(int characterId, int serial, String accountName) {
    Session session = new Session("l148-test-" + characterId, null, null);
    session.characterId(characterId);
    session.playerSerial(serial);
    session.account(accountName);
    return session;
  }

  private static void seedDatabase(Database db) throws Exception {
    executeSqlResource(db, "/schema.sql");
    execSql(
        db,
        "CREATE TABLE IF NOT EXISTS equipment_slot_map("
            + "slot TEXT PRIMARY KEY,equip_tab TEXT NOT NULL,tab_index INTEGER NOT NULL,"
            + "slot_index INTEGER NOT NULL,inventory_tab TEXT NOT NULL,"
            + "enabled INTEGER NOT NULL DEFAULT 0,required_unlock TEXT,UNIQUE(tab_index,slot_index))",
        "CREATE TABLE IF NOT EXISTS character_inventory("
            + "id INTEGER PRIMARY KEY AUTOINCREMENT,character_id INTEGER NOT NULL,"
            + "slot_key INTEGER NOT NULL,slot_index INTEGER NOT NULL,item_serial INTEGER NOT NULL,"
            + "item_serial_hi INTEGER DEFAULT 0,item_id TEXT NOT NULL,item_row_id INTEGER DEFAULT 0,"
            + "grade TEXT DEFAULT 'LOW',durability REAL DEFAULT 100,stack_count INTEGER DEFAULT 1,"
            + "equipped INTEGER DEFAULT 0,enhance_level INTEGER NOT NULL DEFAULT 0,"
            + "created_at TEXT DEFAULT CURRENT_TIMESTAMP,option_choice TEXT,expire_time TEXT,"
            + "tab INTEGER NOT NULL DEFAULT 0)",
        "CREATE TABLE IF NOT EXISTS ItemInfo("
            + "row_id INTEGER PRIMARY KEY,Id TEXT NOT NULL,src_file TEXT,"
            + "InventoryTab TEXT,EquipInfo_EquipPart TEXT,"
            + "EquipInfo_Status_key TEXT,EquipInfo_Status_value TEXT,EquipInfo_BaseStatusId TEXT,"
            + "EquipInfo_MaxDurability TEXT)",
        "CREATE TABLE IF NOT EXISTS equipment_instance_status("
            + "instance_id INTEGER NOT NULL,"
            + "kind TEXT NOT NULL CHECK(kind IN ('STATUS','BASE','ENHANCE')),"
            + "status_key TEXT NOT NULL,value REAL NOT NULL,source TEXT NOT NULL,"
            + "PRIMARY KEY(instance_id,kind,status_key))");
    executeSqlResource(db, "/equipment_slot_defaults.sql");
    executeSqlResource(db, "/quest_auxiliary_defaults.sql");
    execSql(
        db,
        "INSERT INTO account(id,login) VALUES(9101,'KillSwitchOwner'),(9102,'KillSwitchOther')",
        "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold,dia) "
            + "VALUES(" + CHAR_ID + ",9101,0,'OwnerHero',1,60,200000,0),"
            + "(" + OTHER_CHAR_ID + ",9102,0,'OtherHero',1,60,200000,0)",
        "INSERT INTO ItemInfo(row_id,Id,InventoryTab,EquipInfo_EquipPart,EquipInfo_BaseStatusId,EquipInfo_MaxDurability) "
            + "VALUES(21,'WEAPON_L148_BASE','EQUIPMENT_TAB','MAIN_WEAPON','BASE_OPT_MAIN','100')",
        "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,item_id,item_row_id,stack_count,equipped,tab) "
            + "VALUES(1001," + CHAR_ID + ",19,19,9501,'Item_Dice_Mythic_01',1,1,1,0),"
            + "(2001," + CHAR_ID + ",0,0,9502,'" + DICE_MAT + "',2,10,0,1),"
            + "(2002," + CHAR_ID + ",10,10,9503,'" + BELT_TICKET + "',10,3,0,0),"
            + "(2003," + CHAR_ID + ",21,21,9504,'WEAPON_L148_BASE',21,1,0,0),"
            + "(2004," + CHAR_ID + ",11,11,9505,'" + BASE_UP_MAT + "',22,5,0,1),"
            + "(2005," + CHAR_ID + ",12,12,9506,'" + BASE_CHG_MAT + "',23,3,0,1),"
            + "(2006," + CHAR_ID + ",13,13,9507,'" + BASE_STONE + "',24,2,0,1)");
  }

  private static void writeFixtures(Path resourceDir) throws Exception {
    Path dbDir = resourceDir.resolve("Common/Database");
    Path itemDir = dbDir.resolve("Item");
    Files.createDirectories(itemDir);
    String eventOptionsXml =
        """
        <?xml version="1.0" encoding="UTF-8"?>
        <EventOptionInfoList>
          <EventOptionInfo><EventOptionId value="EVT_OPT_ATK_01"/></EventOptionInfo>
          <EventOptionInfo><EventOptionId value="EVT_OPT_CRIT_02"/></EventOptionInfo>
        </EventOptionInfoList>
        """;
    String diceInfoXml =
        """
        <?xml version="1.0" encoding="UTF-8"?>
        <DiceInfoList>
          <DiceInfo>
            <ItemId value="Item_Dice_Mythic_01"/>
            <MaterialItemId value="Mat_Dice_Stone"/>
            <MaterialCount value="3"/>
            <GoldCost value="5000"/>
            <OptionSlotCount value="2"/>
            <AllowLock value="true"/>
            <MaxLockCount value="1"/>
            <EventOptionPool>
              <Option EventOptionId="EVT_OPT_ATK_01" Weight="50"/>
              <Option EventOptionId="EVT_OPT_CRIT_02" Weight="50"/>
            </EventOptionPool>
          </DiceInfo>
        </DiceInfoList>
        """;
    String unlockCosts =
        "# required_unlock\trequired_level\tticket_item_id\tticket_count\tgold_cost\n"
            + "required_unlock\trequired_level\tticket_item_id\tticket_count\tgold_cost\n"
            + "BELT\t40\t" + BELT_TICKET + "\t2\t50000\n";
    Files.writeString(dbDir.resolve("EventOptionInfoList.xml"), eventOptionsXml, StandardCharsets.UTF_8);
    Files.writeString(itemDir.resolve("DiceInfo.xml"), diceInfoXml, StandardCharsets.UTF_8);
    String baseStatusXml =
        """
        <?xml version="1.0" encoding="UTF-8"?>
        <allm>
          <item type="Apple::Sdb::BaseStatusOptionDetail">
            <Id value="BASE_OPT_MAIN"/>
            <Statuses>
              <item><Id value="STR"/><ValueRange value="(10,50)"/></item>
              <item><Id value="AGI"/><ValueRange value="(12,60)"/></item>
              <item><Id value="INT"/><ValueRange value="(12,60)"/></item>
            </Statuses>
            <IncreaseStep value="5"/><MaxValue value="50"/><MaxSteps value="2"/>
            <IncreaseGoldCost value="1000"/><IncreaseMaterialItemId value="MAT_BASE_UP"/><IncreaseMaterialCount value="1"/>
            <ChangeGoldCost value="2000"/><ChangeMaterialItemId value="MAT_BASE_CHG"/><ChangeMaterialCount value="1"/>
            <CooldownSeconds value="3600"/>
          </item>
        </allm>
        """;
    String overrideStatusXml =
        """
        <?xml version="1.0" encoding="UTF-8"?>
        <allm>
          <item type="Apple::Sdb::OverrideItemBaseStatusInfo">
            <ItemId value="STONE_INT_40"/><StatusId value="INT"/>
            <ValueRange value="(30,50)"/><Value value="40"/>
            <GoldCost value="1500"/><MaterialCount value="1"/>
          </item>
        </allm>
        """;
    Files.writeString(itemDir.resolve("BaseStatusOptionInfo.xml"), baseStatusXml, StandardCharsets.UTF_8);
    Files.writeString(itemDir.resolve("OverrideItemBaseStatusInfo.xml"), overrideStatusXml, StandardCharsets.UTF_8);
    Files.writeString(
        resourceDir.resolve(EquipSlotUnlockService.COST_TABLE_FILE),
        unlockCosts,
        StandardCharsets.UTF_8);
  }

  private static long readGold(Database db, int characterId) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement("SELECT gold FROM game_character WHERE id = ?")) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : -1L;
      }
    }
  }

  private static int readItemStack(Database db, int characterId, String itemId) throws Exception {
    String sql =
        "SELECT COALESCE(SUM(stack_count), 0) FROM character_inventory "
            + "WHERE character_id = ? AND item_id = ? AND equipped = 0";
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setString(2, itemId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static int countUnlocks(Database db, int charId, String part) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "SELECT COUNT(*) FROM character_quest_equip_unlock "
                    + "WHERE character_id = ? AND equip_part = ?")) {
      ps.setInt(1, charId);
      ps.setString(2, part);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static int countDiceReforgeRows(Database db, int charId) throws Exception {
    return countTableRowsForChar(db, "p12_dice_reforge_state", charId);
  }

  private static int countBaseStatusRows(Database db, int charId) throws Exception {
    return countTableRowsForChar(db, "p12_base_status_state", charId);
  }

  private static int countTableRowsForChar(Database db, String table, int charId) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement checkTable =
            conn.prepareStatement(
                "SELECT 1 FROM sqlite_master WHERE type='table' AND name=?")) {
      checkTable.setString(1, table);
      try (ResultSet rs = checkTable.executeQuery()) {
        if (!rs.next()) {
          return 0;
        }
      }
      try (PreparedStatement ps =
          conn.prepareStatement("SELECT COUNT(*) FROM " + table + " WHERE character_id = ?")) {
        ps.setInt(1, charId);
        try (ResultSet rs = ps.executeQuery()) {
          return rs.next() ? rs.getInt(1) : 0;
        }
      }
    }
  }

  private static void execSql(Database db, String... statements) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      for (String sql : statements) {
        st.execute(sql);
      }
    }
  }

  private static void executeSqlResource(Database db, String resourcePath) throws Exception {
    String script;
    try (InputStream stream = L148StockKillSwitchTest.class.getResourceAsStream(resourcePath)) {
      if (stream == null) {
        throw new IllegalStateException("Missing SQL resource: " + resourcePath);
      }
      script = new String(stream.readAllBytes(), StandardCharsets.UTF_8);
    }
    StringBuilder buffer = new StringBuilder();
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      for (String line : script.split("\n")) {
        String trimmed = line.trim();
        if (trimmed.isEmpty() || trimmed.startsWith("--")) {
          continue;
        }
        buffer.append(line).append('\n');
        if (trimmed.endsWith(";")) {
          st.execute(buffer.toString());
          buffer.setLength(0);
        }
      }
      if (!buffer.toString().isBlank()) {
        st.execute(buffer.toString());
      }
    }
  }

  private static void restoreProperty(String key, String previous) {
    if (previous == null) {
      System.clearProperty(key);
    } else {
      System.setProperty(key, previous);
    }
  }

  private static void deleteRecursively(Path root) throws Exception {
    if (root == null || !Files.exists(root)) {
      return;
    }
    try (var walk = Files.walk(root)) {
      for (Path path : walk.sorted((a, b) -> b.compareTo(a)).toList()) {
        Files.deleteIfExists(path);
      }
    }
  }

  private static void check(boolean condition, String label) {
    assertions++;
    if (!condition) {
      throw new AssertionError("L148StockKillSwitchTest failed: " + label);
    }
  }
}
