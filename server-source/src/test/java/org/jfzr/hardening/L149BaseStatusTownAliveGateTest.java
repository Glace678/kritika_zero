package org.jfzr.hardening;

import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.P12InventoryTransformService;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

/**
 * L149 基础属性养成在线城镇存活门禁回归测试：
 * 1. 在线城镇存活态（villageEntry=true，hp=100.0 / -1.0 / Double.NaN）三条协议 0x3028/0x3161/0xEF6B 正常放行；
 * 2. 在线副本态（villageEntry=false, hp=100.0）三条协议均返回 Result=1 且零副作用；
 * 3. 在线死亡态与非法血量态（villageEntry=true，hp=0.0 / -5.0 / -Infinity / +Infinity）三条协议均返回 Result=1 且零副作用；
 * 4. 离线单测会话（channel==null, villageEntry=false）三条协议保持既有放行行为。
 */
public final class L149BaseStatusTownAliveGateTest {
  private static final int CHAR_ID = 7101;
  private static final long WEAPON_BLOCK_ID = 9201L;
  private static final long WEAPON_ONLINE_HP100_ID = 9202L;
  private static final long WEAPON_ONLINE_UNINIT_ID = 9203L;
  private static final long WEAPON_ONLINE_NAN_ID = 9204L;
  private static final long WEAPON_OFFLINE_ID = 9205L;

  private record Snapshot(long gold, long upMat, long chgMat, long stoneMat, long stateRows, long statusRows) {}

  public static void main(String[] args) throws Exception {
    Path tempRoot = Files.createTempDirectory("l149-base-status-town-gate");
    Path dbPath = tempRoot.resolve("l149-gate.db");
    Path resourceRoot = tempRoot.resolve("Resource");
    String prevResourceRoot = System.getProperty("jfzr.resourceRoot");
    try {
      writeXmlFixtures(resourceRoot);
      System.setProperty("jfzr.resourceRoot", resourceRoot.toString());
      try (Database db = new Database(dbPath.toString())) {
        try {
          seedSchema(db);
          verifyBlockedInDungeonAndDeadStates(db);
          verifyAllowedInOnlineTownAliveStates(db);
          verifyAllowedInOfflineUnitSession(db);
        } finally {
          P12WaveRouter.shutdownBatchEngine(db);
        }
      }
      System.out.println("L149BaseStatusTownAliveGateTest PASS");
    } finally {
      if (prevResourceRoot == null) {
        System.clearProperty("jfzr.resourceRoot");
      } else {
        System.setProperty("jfzr.resourceRoot", prevResourceRoot);
      }
    }
  }

  private static void verifyBlockedInDungeonAndDeadStates(Database db) throws Exception {
    // 1) 在线副本态：villageEntry=false, hp=100.0
    assertAllThreeRejectedWithZeroSideEffects(db, CHAR_ID, false, 100.0, "在线副本态(villageEntry=false, hp=100.0)");

    // 2) 在线死亡态与非法血量态：villageEntry=true, hp=0.0 / -5.0 / -Infinity / +Infinity
    assertAllThreeRejectedWithZeroSideEffects(db, CHAR_ID, true, 0.0, "在线死亡态(hp=0.0)");
    assertAllThreeRejectedWithZeroSideEffects(db, CHAR_ID, true, -5.0, "在线负血量态(hp=-5.0)");
    assertAllThreeRejectedWithZeroSideEffects(db, CHAR_ID, true, Double.NEGATIVE_INFINITY, "在线负无穷血量态(hp=-Infinity)");
    assertAllThreeRejectedWithZeroSideEffects(db, CHAR_ID, true, Double.POSITIVE_INFINITY, "在线正无穷血量态(hp=+Infinity)");

    // 3) 直接调用服务入口校验 clientSession == null 与在线未选角色态 (characterId=0)
    verifyDirectEntryRejected(db, null, "空会话(clientSession=null)");
    EmbeddedChannel noCharChannel = new EmbeddedChannel();
    try {
      Session noCharSession = makeOnlineSession(noCharChannel, 0, "l149_gate_tester", true, 100.0);
      verifyDirectEntryRejected(db, noCharSession, "在线未选角色态(characterId=0)");
    } finally {
      noCharChannel.finishAndReleaseAll();
    }

    check(
        !tableExists(db, "p12_base_status_state"),
        "门禁拦截时不得触发 BaseStatusSchema.ensureBaseStatusSchema 建表");
  }

  private static void verifyDirectEntryRejected(Database db, Session session, String label) throws Exception {
    P12WaveStateDao dao = new P12WaveStateDao(db);
    Class<?> serviceClass = Class.forName("org.jfzr.feature.BaseStatusProgressionService");
    String[] methods = {"handleIncrease", "handleOverride", "handleChange"};
    int[] opcodes = {
      P12InventoryTransformService.OP_INCREASE_BASE_STATUS,
      P12InventoryTransformService.OP_OVERRIDE_BASE_STATUS,
      P12InventoryTransformService.OP_CHANGE_BASE_STATUS
    };
    byte[][] payloads = {
      signedBody(opcodes[0], increaseBody(0, 0)),
      signedBody(opcodes[1], overrideSlotBody(0, 0, 1, 10)),
      signedBody(opcodes[2], changeBody(0, 0, "CRIT_RATE"))
    };
    for (int i = 0; i < methods.length; i++) {
      Method m =
          serviceClass.getDeclaredMethod(
              methods[i], P12WaveStateDao.class, int.class, Session.class, Packet.class, Map.class);
      m.setAccessible(true);
      Map<String, Object> overrides = new LinkedHashMap<>();
      m.invoke(null, dao, CHAR_ID, session, new Packet(opcodes[i], payloads[i]), overrides);
      check(asInt(overrides.get("Result")) == 1, label + " " + methods[i] + " 必须返回 Result=1");
      check(overrides.size() == 1, label + " " + methods[i] + " 被拦截时不得附加额外同步字段");
    }
  }

  private static void assertAllThreeRejectedWithZeroSideEffects(
      Database db, int sessionCharId, boolean villageEntry, double hp, String label) throws Exception {
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session session = makeOnlineSession(channel, sessionCharId, "l149_gate_tester", villageEntry, hp);
      Snapshot before = takeSnapshot(db, WEAPON_BLOCK_ID);

      Map<String, Object> inc =
          dispatchDecode(
              db,
              session,
              P12InventoryTransformService.OP_INCREASE_BASE_STATUS,
              signedBody(P12InventoryTransformService.OP_INCREASE_BASE_STATUS, increaseBody(0, 0)));
      check(asInt(inc.get("Result")) == 1, label + " 0x3028 必须返回 Result=1");

      Map<String, Object> ovr =
          dispatchDecode(
              db,
              session,
              P12InventoryTransformService.OP_OVERRIDE_BASE_STATUS,
              signedBody(P12InventoryTransformService.OP_OVERRIDE_BASE_STATUS, overrideSlotBody(0, 0, 1, 10)));
      check(asInt(ovr.get("Result")) == 1, label + " 0x3161 必须返回 Result=1");

      Map<String, Object> chg =
          dispatchDecode(
              db,
              session,
              P12InventoryTransformService.OP_CHANGE_BASE_STATUS,
              signedBody(P12InventoryTransformService.OP_CHANGE_BASE_STATUS, changeBody(0, 0, "CRIT_RATE")));
      check(asInt(chg.get("Result")) == 1, label + " 0xEF6B 必须返回 Result=1");

      Snapshot after = takeSnapshot(db, WEAPON_BLOCK_ID);
      check(before.equals(after), label + " 被拦截后不得产生任何金币/材料/状态表副作用，before=" + before + ", after=" + after);
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void verifyAllowedInOnlineTownAliveStates(Database db) throws Exception {
    assertAllThreeAllowedOnline(db, 1, WEAPON_ONLINE_HP100_ID, 100.0, "在线城镇存活态(hp=100.0)");
    assertAllThreeAllowedOnline(db, 2, WEAPON_ONLINE_UNINIT_ID, -1.0, "在线城镇未初始化战斗血量态(hp=-1.0)");
    assertAllThreeAllowedOnline(db, 3, WEAPON_ONLINE_NAN_ID, Double.NaN, "在线城镇 NaN 血量兼容态(hp=NaN)");
  }

  private static void assertAllThreeAllowedOnline(
      Database db, int equipSlot, long instanceId, double hp, String label) throws Exception {
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session session = makeOnlineSession(channel, CHAR_ID, "l149_gate_tester", true, hp);

      Map<String, Object> inc =
          dispatchDecode(
              db,
              session,
              P12InventoryTransformService.OP_INCREASE_BASE_STATUS,
              signedBody(P12InventoryTransformService.OP_INCREASE_BASE_STATUS, increaseBody(0, equipSlot)));
      check(asInt(inc.get("Result")) == 0, label + " 0x3028 应放行并返回 Result=0");

      Map<String, Object> ovr =
          dispatchDecode(
              db,
              session,
              P12InventoryTransformService.OP_OVERRIDE_BASE_STATUS,
              signedBody(P12InventoryTransformService.OP_OVERRIDE_BASE_STATUS, overrideSlotBody(0, equipSlot, 1, 10)));
      check(asInt(ovr.get("Result")) == 0, label + " 0x3161 应放行并返回 Result=0");

      Map<String, Object> chg =
          dispatchDecode(
              db,
              session,
              P12InventoryTransformService.OP_CHANGE_BASE_STATUS,
              signedBody(P12InventoryTransformService.OP_CHANGE_BASE_STATUS, changeBody(0, equipSlot, "CRIT_RATE")));
      check(asInt(chg.get("Result")) == 0, label + " 0xEF6B 应放行并返回 Result=0");

      check(
          queryLong(db, "SELECT COUNT(*) FROM p12_base_status_state WHERE instance_id = " + instanceId) == 1L,
          label + " 应正常落盘 p12_base_status_state");
      check(
          queryLong(
                  db,
                  "SELECT COUNT(*) FROM equipment_instance_status WHERE instance_id = "
                      + instanceId
                      + " AND kind = 'STATUS' AND source = 'P12_BASE_STATUS' AND status_key = 'CRIT_RATE'")
              == 1L,
          label + " 应正常同步 equipment_instance_status");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void verifyAllowedInOfflineUnitSession(Database db) throws Exception {
    Session offline = new Session("l149-offline-" + CHAR_ID, null, null);
    offline.characterId(CHAR_ID);
    offline.playerSerial(CHAR_ID);
    offline.account("l149_gate_tester");
    offline.villageEntry(false);
    offline.combatPlayerHp(0.0);

    Map<String, Object> inc =
        dispatchDecode(db, offline, P12InventoryTransformService.OP_INCREASE_BASE_STATUS, increaseBody(0, 4));
    check(asInt(inc.get("Result")) == 0, "离线单测会话(channel==null) 0x3028 应保持放行");

    Map<String, Object> ovr =
        dispatchDecode(db, offline, P12InventoryTransformService.OP_OVERRIDE_BASE_STATUS, overrideSlotBody(0, 4, 1, 10));
    check(asInt(ovr.get("Result")) == 0, "离线单测会话(channel==null) 0x3161 应保持放行");

    Map<String, Object> chg =
        dispatchDecode(db, offline, P12InventoryTransformService.OP_CHANGE_BASE_STATUS, changeBody(0, 4, "CRIT_RATE"));
    check(asInt(chg.get("Result")) == 0, "离线单测会话(channel==null) 0xEF6B 应保持放行");
    check(
        queryLong(db, "SELECT COUNT(*) FROM p12_base_status_state WHERE instance_id = " + WEAPON_OFFLINE_ID) == 1L,
        "离线单测会话应正常落盘状态");
  }

  private static Snapshot takeSnapshot(Database db, long instanceId) throws Exception {
    long gold = queryLong(db, "SELECT gold FROM game_character WHERE id = " + CHAR_ID);
    long upMat = queryLong(db, "SELECT stack_count FROM character_inventory WHERE id = 9301");
    long chgMat = queryLong(db, "SELECT stack_count FROM character_inventory WHERE id = 9302");
    long stoneMat = queryLong(db, "SELECT stack_count FROM character_inventory WHERE id = 9310");
    long stateRows = tableExists(db, "p12_base_status_state")
        ? queryLong(db, "SELECT COUNT(*) FROM p12_base_status_state WHERE instance_id = " + instanceId)
        : 0L;
    long statusRows = queryLong(db, "SELECT COUNT(*) FROM equipment_instance_status WHERE instance_id = " + instanceId);
    return new Snapshot(gold, upMat, chgMat, stoneMat, stateRows, statusRows);
  }

  private static boolean tableExists(Database db, String tableName) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement("SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = ?")) {
      ps.setString(1, tableName);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static Session makeOnlineSession(
      EmbeddedChannel channel, int characterId, String account, boolean villageEntry, double hp) {
    Session session = new Session("l149-online-" + characterId, channel, Stage.GAME);
    session.characterId(characterId);
    session.playerSerial(characterId);
    session.account(account);
    session.villageEntry(villageEntry);
    session.combatPlayerHp(hp);
    return session;
  }

  private static void writeXmlFixtures(Path resourceRoot) throws Exception {
    Path itemUpper = resourceRoot.resolve("Common/Database/Item");
    Path itemLower = resourceRoot.resolve("Common/Database/item");
    Files.createDirectories(itemUpper);
    Files.createDirectories(itemLower);

    String baseXml =
        """
        <?xml version="1.0" encoding="UTF-8"?>
        <allm>
          <item type="Apple::Sdb::BaseStatusOptionDetail">
            <Id value="L149_GATE_TIER"/>
            <Statuses>
              <item><Id value="FLAT_ATK"/><ValueRange value="(100,200)"/></item>
            </Statuses>
            <IncreaseStep value="50"/>
            <MaxValue value="200"/>
            <MaxSteps value="2"/>
            <IncreaseGoldCost value="1000"/>
            <IncreaseMaterialItemId value="MAT_UP"/>
            <IncreaseMaterialCount value="1"/>
            <ChangeGoldCost value="2000"/>
            <ChangeMaterialItemId value="MAT_CHG"/>
            <ChangeMaterialCount value="1"/>
            <CooldownSeconds value="3600"/>
          </item>
          <item type="Apple::Sdb::BaseStatusOptionDetail">
            <Id value="L149_GATE_TIER"/>
            <Statuses>
              <item><Id value="CRIT_RATE"/><ValueRange value="(0.01,0.05)"/></item>
            </Statuses>
            <IncreaseStep value="0.02"/>
            <MaxValue value="0.05"/>
            <MaxSteps value="2"/>
            <IncreaseGoldCost value="1000"/>
            <IncreaseMaterialItemId value="MAT_UP"/>
            <IncreaseMaterialCount value="1"/>
            <ChangeGoldCost value="2000"/>
            <ChangeMaterialItemId value="MAT_CHG"/>
            <ChangeMaterialCount value="1"/>
            <CooldownSeconds value="3600"/>
          </item>
        </allm>
        """;
    Files.writeString(itemUpper.resolve("BaseStatusOptionInfo.xml"), baseXml);

    String overrideXml =
        """
        <?xml version="1.0" encoding="UTF-8"?>
        <allm>
          <item type="Apple::Sdb::OverrideItemBaseStatusInfo">
            <ItemId value="STONE_GATE_120"/>
            <StatusId value="FLAT_ATK"/>
            <ValueRange value="(100,200)"/>
            <Value value="120"/>
            <GoldCost value="1500"/>
            <MaterialCount value="1"/>
          </item>
        </allm>
        """;
    Files.writeString(itemLower.resolve("OverrideItemBaseStatusInfo.xml"), overrideXml);
  }

  private static void seedSchema(Database db) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE game_character(id INTEGER PRIMARY KEY, gold INTEGER NOT NULL DEFAULT 0, "
              + "dia INTEGER NOT NULL DEFAULT 0, updated_at TEXT)");
      st.execute(
          "CREATE TABLE character_inventory(id INTEGER PRIMARY KEY, character_id INTEGER NOT NULL, "
              + "slot_index INTEGER NOT NULL, item_serial INTEGER NOT NULL DEFAULT 1, "
              + "item_id TEXT NOT NULL, item_row_id INTEGER DEFAULT 1, "
              + "stack_count INTEGER DEFAULT 1, equipped INTEGER DEFAULT 0, "
              + "expire_time TEXT, tab INTEGER NOT NULL DEFAULT 0)");
      st.execute(
          "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT NOT NULL, "
              + "InventoryTab TEXT, EquipInfo_EquipPart TEXT, EquipInfo_BaseStatusId TEXT)");
      st.execute(
          "CREATE TABLE equipment_instance_status(instance_id INTEGER NOT NULL, "
              + "kind TEXT NOT NULL CHECK(kind IN ('STATUS','BASE','ENHANCE')), "
              + "status_key TEXT NOT NULL, value REAL NOT NULL, source TEXT NOT NULL, "
              + "PRIMARY KEY(instance_id, kind, status_key))");

      st.execute("INSERT INTO game_character(id, gold, dia) VALUES (7101, 500000, 100)");
      st.execute(
          "INSERT INTO ItemInfo(row_id, Id, InventoryTab, EquipInfo_EquipPart, EquipInfo_BaseStatusId) "
              + "VALUES (1, 'WEAPON_L149_GATE', 'EQUIPMENT_TAB', 'MAIN_WEAPON', 'L149_GATE_TIER')");

      long[] weapons = {
        WEAPON_BLOCK_ID,
        WEAPON_ONLINE_HP100_ID,
        WEAPON_ONLINE_UNINIT_ID,
        WEAPON_ONLINE_NAN_ID,
        WEAPON_OFFLINE_ID
      };
      for (int i = 0; i < weapons.length; i++) {
        st.execute(
            "INSERT INTO character_inventory(id, character_id, slot_index, item_serial, item_id, item_row_id, stack_count, equipped, tab) "
                + "VALUES (" + weapons[i] + ", 7101, " + i + ", " + (92000 + i) + ", 'WEAPON_L149_GATE', 1, 1, 0, 0)");
      }

      st.execute(
          "INSERT INTO character_inventory(id, character_id, slot_index, item_serial, item_id, stack_count, equipped, tab) "
              + "VALUES (9301, 7101, 0, 93001, 'MAT_UP', 50, 0, 1)");
      st.execute(
          "INSERT INTO character_inventory(id, character_id, slot_index, item_serial, item_id, stack_count, equipped, tab) "
              + "VALUES (9302, 7101, 1, 93002, 'MAT_CHG', 50, 0, 1)");
      st.execute(
          "INSERT INTO character_inventory(id, character_id, slot_index, item_serial, item_id, stack_count, equipped, tab) "
              + "VALUES (9310, 7101, 10, 93010, 'STONE_GATE_120', 50, 0, 1)");
    }
  }

  private static byte[] increaseBody(int tab, int slot) {
    return new PacketWriter().u32(0).u16(1).u32(tab).u16(slot).toByteArray();
  }

  private static byte[] overrideSlotBody(int targetTab, int targetSlot, int stoneTab, int stoneSlot) {
    return new PacketWriter()
        .u32(0)
        .u16(1)
        .u32(targetTab)
        .u16(targetSlot)
        .u32(stoneTab)
        .u16(stoneSlot)
        .toByteArray();
  }

  private static byte[] changeBody(int tab, int slot, String statusId) {
    return new PacketWriter()
        .u32(0)
        .u16(1)
        .u32(tab)
        .u16(slot)
        .bytes(RoleListBuilder.wstr(statusId))
        .toByteArray();
  }

  private static byte[] signedBody(int opcode, byte[] payload) {
    byte[] wire = Arrays.copyOf(payload, payload.length + 3);
    byte[] frame =
        new PacketWriter()
            .u16(FrameCodec.HEADER_LEN + wire.length)
            .u16(FrameCodec.HASH_NETSTREAM)
            .u16(opcode)
            .bytes(payload)
            .u8(0)
            .toByteArray();
    int crc = 0;
    for (byte part : frame) {
      crc ^= (part & 0xFF) << 8;
      for (int i = 0; i < 8; i++) {
        int poly = (crc & 0x8000) != 0 ? 0x8005 : 0;
        crc = ((crc << 1) ^ poly) & 0xFFFF;
      }
    }
    wire[wire.length - 2] = (byte) (crc >>> 8);
    wire[wire.length - 1] = (byte) crc;
    return wire;
  }

  private static Map<String, Object> dispatchDecode(
      Database db, Session session, int opcode, byte[] body) {
    List<Packet> sink = new ArrayList<>();
    boolean handled = P12WaveRouter.dispatch(db, session, new Packet(opcode, body), sink::add);
    check(handled && sink.size() == 1, "预期派发返回 1 个响应包，opcode=0x" + Integer.toHexString(opcode));
    return P12BinaryWireCodec.decodeReply(P12BinaryWireCodec.route(opcode), sink.get(0).body());
  }

  private static long queryLong(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql);
        ResultSet rs = ps.executeQuery()) {
      return rs.next() ? rs.getLong(1) : -1L;
    }
  }

  private static int asInt(Object value) {
    return ((Number) value).intValue();
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAILED: " + message);
    }
  }
}
