/* 【模块职责】端到端回归验证时装快捷栏扩容生效、登记持久化、重登复读、一键换装、失效清理与非法请求原子回滚。
 * 【上游入口与下游输出】在隔离临时 SQLite 库中通过 P12WaveRouter 驱动 0xFD93/0x0F06/0x2483/0x951F 与宠物路由，校验线协议与落库一致性。
 * 【线程模型与不变量】主线程顺序驱动并在收尾关闭 Database 与批引擎，确保断言失败即时抛错。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更 P12TownConvenienceService 或 P12InventoryTransformService 后运行 java -ea AvatarQuickSlotTownConvenienceRegression。
 */

import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.P12EconomyService;
import org.jfzr.feature.P12InventoryTransformService;
import org.jfzr.feature.P12TownConvenienceService;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;
import org.jfzr.util.SlotKey;

public final class AvatarQuickSlotTownConvenienceRegression {
  private static final int TAG_AVATAR_QUICKSLOTS = OpcodeHash.hash16("AvatarQuickSlots");
  private static final int TAG_REGIST_SERIAL_INFOS = OpcodeHash.hash16("RegistSerialInfos");
  private static int assertions;

  private AvatarQuickSlotTownConvenienceRegression() {}

  private static void check(boolean condition, String label) {
    assertions++;
    if (!condition) {
      throw new AssertionError("AvatarQuickSlot regression failed: " + label);
    }
  }

  private static Session makeSession(int characterId, int serial, String accountName) {
    Session session = new Session("avatar-qs-" + characterId, null, null);
    session.characterId(characterId);
    session.playerSerial(serial);
    session.account(accountName);
    return session;
  }

  private static Packet dispatchPacket(Database db, Session session, int opcode, byte[] body) {
    List<Packet> emitted = new ArrayList<>();
    boolean handled = P12WaveRouter.dispatch(db, session, new Packet(opcode, body), emitted::add);
    check(handled, "route handled for 0x" + Integer.toHexString(opcode));
    check(emitted.size() == 1, "single reply emitted for 0x" + Integer.toHexString(opcode));
    return emitted.get(0);
  }

  private static byte[] encodeListReq(int pageIndex, int countPerPage) {
    return new PacketWriter().u32(pageIndex).u32(countPerPage).toByteArray();
  }

  private static byte[] encodeRegistReq(int slotIndex, Map<Integer, Long> partSerials) {
    PacketWriter writer =
        new PacketWriter()
            .u32(slotIndex)
            .u16(TAG_REGIST_SERIAL_INFOS)
            .u16(P12BinaryWireCodec.MAP_TYPE_TAG)
            .u32(partSerials.size());
    for (Map.Entry<Integer, Long> entry : partSerials.entrySet()) {
      writer.u32(entry.getKey()).u64(entry.getValue());
    }
    return writer.toByteArray();
  }

  private static byte[] encodeEquipReq(int slotIndex) {
    return new PacketWriter().u32(slotIndex).toByteArray();
  }

  private record DecodedListReply(
      int result,
      long pageIndex,
      long countPerPage,
      long capacity,
      Map<Integer, Map<Integer, Long>> slots) {}

  private static DecodedListReply decodeListReply(Packet packet) {
    check(packet.opcode() == 0x0FBB, "0x0F06 replies with 0x0FBB");
    PacketReader reader = new PacketReader(packet.body());
    int result = (int) reader.u32();
    long pageIndex = reader.u32();
    long countPerPage = reader.u32();
    long capacity = reader.u32();
    check(reader.u16() == TAG_AVATAR_QUICKSLOTS, "AvatarQuickSlots tag16 matches");
    check(reader.u16() == P12BinaryWireCodec.MAP_TYPE_TAG, "AvatarQuickSlots outer map tag matches");
    int outerCount = (int) reader.u32();
    Map<Integer, Map<Integer, Long>> slots = new TreeMap<>();
    for (int i = 0; i < outerCount; i++) {
      int slotIdx = (int) reader.u32();
      check(reader.u16() == P12BinaryWireCodec.mapValueTag16(i), "outer value item_second_" + i);
      check(reader.u16() == P12BinaryWireCodec.MAP_TYPE_TAG, "inner map type tag matches");
      int innerCount = (int) reader.u32();
      Map<Integer, Long> inner = new TreeMap<>();
      for (int j = 0; j < innerCount; j++) {
        int partSlot = (int) reader.u32();
        long serial = reader.u64();
        inner.put(partSlot, serial);
      }
      slots.put(slotIdx, inner);
    }
    check(reader.remaining() == 0, "0x0FBB has zero trailing unread bytes");
    return new DecodedListReply(result, pageIndex, countPerPage, capacity, slots);
  }

  private record DecodedRegistReply(int result, long index, Map<Integer, Long> serials) {}

  private static DecodedRegistReply decodeRegistReply(Packet packet) {
    check(packet.opcode() == 0x9031, "0x2483 replies with 0x9031");
    PacketReader reader = new PacketReader(packet.body());
    int result = (int) reader.u32();
    long index = reader.u32();
    check(reader.u16() == TAG_REGIST_SERIAL_INFOS, "RegistSerialInfos tag16 matches");
    check(reader.u16() == P12BinaryWireCodec.MAP_TYPE_TAG, "RegistSerialInfos map tag matches");
    int count = (int) reader.u32();
    Map<Integer, Long> map = new TreeMap<>();
    for (int i = 0; i < count; i++) {
      int partSlot = (int) reader.u32();
      long serial = reader.u64();
      map.put(partSlot, serial);
    }
    check(reader.remaining() == 0, "0x9031 has zero trailing unread bytes");
    return new DecodedRegistReply(result, index, map);
  }

  private static int decodeEquipResult(Packet packet) {
    check(packet.opcode() == 0x1E1F, "0x951F replies with 0x1E1F");
    Map<String, Object> decoded =
        P12BinaryWireCodec.decodeReply(
            P12BinaryWireCodec.route(P12InventoryTransformService.OP_EQUIP_AVATAR_QUICKSLOT),
            packet.body());
    return ((Number) decoded.get("Result")).intValue();
  }

  private static void exec(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static long queryLong(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery(sql)) {
      return rs.next() ? rs.getLong(1) : -1L;
    }
  }

  private static List<String> dumpTable(Database db, String sql) throws Exception {
    List<String> rows = new ArrayList<>();
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery(sql)) {
      int cols = rs.getMetaData().getColumnCount();
      while (rs.next()) {
        StringBuilder sb = new StringBuilder();
        for (int i = 1; i <= cols; i++) {
          if (i > 1) {
            sb.append('|');
          }
          sb.append(rs.getObject(i));
        }
        rows.add(sb.toString());
      }
    }
    return rows;
  }

  private static void seedTestSchema(Database db) throws Exception {
    exec(
        db,
        "CREATE TABLE IF NOT EXISTS account ("
            + "id INTEGER PRIMARY KEY, login TEXT NOT NULL, cash_point INTEGER NOT NULL DEFAULT 0,"
            + " banned INTEGER NOT NULL DEFAULT 0)");
    exec(
        db,
        "CREATE TABLE IF NOT EXISTS game_character ("
            + "id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL, name TEXT NOT NULL,"
            + " level INTEGER NOT NULL DEFAULT 60, class_id INTEGER NOT NULL DEFAULT 1,"
            + " gold INTEGER NOT NULL DEFAULT 100000, dia INTEGER NOT NULL DEFAULT 0,"
            + " delete_at TEXT, updated_at TEXT)");
    exec(
        db,
        "CREATE TABLE IF NOT EXISTS cash_product ("
            + "product_id TEXT PRIMARY KEY, oid_product INTEGER NOT NULL DEFAULT 0,"
            + " price_point INTEGER NOT NULL DEFAULT 100, discount_price INTEGER NOT NULL DEFAULT 0,"
            + " on_shelf INTEGER NOT NULL DEFAULT 1, is_cash_usable INTEGER NOT NULL DEFAULT 1,"
            + " is_gold_usable INTEGER NOT NULL DEFAULT 0, purchase_limit INTEGER NOT NULL DEFAULT 0,"
            + " account_max_quantity INTEGER NOT NULL DEFAULT 0)");
    exec(
        db,
        "CREATE TABLE IF NOT EXISTS cash_purchase_log ("
            + "id INTEGER PRIMARY KEY AUTOINCREMENT, account_id INTEGER, character_id INTEGER,"
            + " product_id TEXT, price_point INTEGER, cash_point_after INTEGER, result TEXT)");
    exec(
        db,
        "CREATE TABLE IF NOT EXISTS ItemInfo ("
            + "row_id INTEGER PRIMARY KEY, Id TEXT NOT NULL UNIQUE,"
            + " InventoryTab TEXT NOT NULL, EquipInfo_EquipPart TEXT NOT NULL,"
            + " EquipInfo_EquipCategory TEXT NOT NULL DEFAULT '',"
            + " EquipInfo_LimitLevel TEXT NOT NULL DEFAULT '',"
            + " StatusCondition_key TEXT NOT NULL DEFAULT '')");
    exec(
        db,
        "CREATE TABLE IF NOT EXISTS ClassInfo ("
            + "ClassType INTEGER NOT NULL, EquipCategories TEXT NOT NULL)");
    exec(
        db,
        "CREATE TABLE IF NOT EXISTS inventory_tab_map ("
            + "tab_value INTEGER PRIMARY KEY, scope TEXT NOT NULL, code TEXT NOT NULL,"
            + " name_cn TEXT NOT NULL, evidence TEXT)");
    exec(
        db,
        "CREATE TABLE IF NOT EXISTS character_inventory ("
            + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL,"
            + " slot_key INTEGER NOT NULL, slot_index INTEGER NOT NULL,"
            + " item_serial INTEGER NOT NULL, item_serial_hi INTEGER DEFAULT 0,"
            + " item_id TEXT NOT NULL, item_row_id INTEGER DEFAULT 0,"
            + " stack_count INTEGER DEFAULT 1, equipped INTEGER DEFAULT 0,"
            + " expire_time TEXT, tab INTEGER NOT NULL DEFAULT 0)");
    exec(
        db,
        "CREATE TABLE IF NOT EXISTS p3_worn ("
            + "character_id INTEGER NOT NULL, tab INTEGER NOT NULL, slot INTEGER NOT NULL,"
            + " instance INTEGER NOT NULL UNIQUE, visible INTEGER NOT NULL DEFAULT 1,"
            + " PRIMARY KEY(character_id, tab, slot))");
    exec(
        db,
        "CREATE TABLE IF NOT EXISTS equipment_slot_map ("
            + "tab_index INTEGER NOT NULL, slot_index INTEGER NOT NULL,"
            + " enabled INTEGER NOT NULL DEFAULT 1, required_unlock TEXT DEFAULT '',"
            + " PRIMARY KEY(tab_index, slot_index))");
    exec(
        db,
        "CREATE TABLE IF NOT EXISTS character_quest_equip_unlock ("
            + "character_id INTEGER NOT NULL, equip_part TEXT NOT NULL,"
            + " PRIMARY KEY(character_id, equip_part))");

    exec(
        db,
        "INSERT OR REPLACE INTO inventory_tab_map VALUES"
            + "(0,'ROLE','EQUIPMENT_TAB','Equip','test'),"
            + "(4,'AVATAR','AVATAR_TAB','Avatar','test')");
    exec(
        db,
        "INSERT OR REPLACE INTO account(id,login,cash_point,banned) VALUES"
            + "(1,'AliceAcc',1000,0),(2,'PoorAcc',50,0)");
    exec(
        db,
        "INSERT OR REPLACE INTO game_character(id,account_id,name,level,class_id,gold,dia,delete_at,updated_at) VALUES"
            + "(101,1,'Alice',60,1,100000,0,NULL,'now'),(102,2,'Bob',60,1,100000,0,NULL,'now')");
    exec(
        db,
        "INSERT OR REPLACE INTO cash_product"
            + "(product_id,oid_product,price_point,discount_price,on_shelf,is_cash_usable,is_gold_usable,purchase_limit,account_max_quantity) "
            + "VALUES('entitlement_fd93',2001,200,0,1,1,0,0,0)");
    exec(
        db,
        "INSERT OR REPLACE INTO ClassInfo(ClassType,EquipCategories) VALUES"
            + "(1,'AVATAR_CLASS_1|AVATAR_ALL')");
    exec(
        db,
        "INSERT OR REPLACE INTO ItemInfo"
            + "(row_id,Id,InventoryTab,EquipInfo_EquipPart,EquipInfo_EquipCategory,EquipInfo_LimitLevel,StatusCondition_key) VALUES"
            + "(1,'AVATAR_FACE_A','AVATAR_TAB','FACE','AVATAR_CLASS_1','(1,70)',''),"
            + "(2,'AVATAR_HEAD_A','AVATAR_TAB','HEAD','AVATAR_CLASS_1','(1,70)',''),"
            + "(3,'AVATAR_FACE_OLD','AVATAR_TAB','FACE','AVATAR_CLASS_1','(1,70)',''),"
            + "(4,'SWORD_BASIC','EQUIPMENT_TAB','WEAPON','WEAPON_CLASS_1','(1,70)',''),"
            + "(5,'AVATAR_BACK_LOCKED','AVATAR_TAB','BACK','AVATAR_CLASS_1','(1,70)',''),"
            + "(6,'AVATAR_FACE_WRONG_CLASS','AVATAR_TAB','FACE','AVATAR_CLASS_2','(1,70)',''),"
            + "(7,'AVATAR_FACE_MIN_LV_65','AVATAR_TAB','FACE','AVATAR_CLASS_1','(65,70)',''),"
            + "(8,'AVATAR_FACE_MAX_LV_50','AVATAR_TAB','FACE','AVATAR_CLASS_1','(1,50)',''),"
            + "(9,'AVATAR_FACE_STATUS_COND','AVATAR_TAB','FACE','AVATAR_CLASS_1','(1,70)','COND_VIP_ONLY'),"
            + "(10,'AVATAR_HEAD_WRONG_CLASS','AVATAR_TAB','HEAD','AVATAR_CLASS_2','(1,70)','')");
  }

  private static void insertInv(
      Database db,
      int characterId,
      int tab,
      int slotIndex,
      long serial,
      String itemId,
      int rowId,
      int equipped)
      throws Exception {
    long lo = serial & 0xFFFFFFFFL;
    long hi = serial >>> 32;
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "INSERT INTO character_inventory"
                    + "(character_id,slot_key,slot_index,item_serial,item_serial_hi,item_id,item_row_id,stack_count,equipped,tab) "
                    + "VALUES(?,?,?,?,?,?,?,1,?,?)")) {
      ps.setInt(1, characterId);
      ps.setInt(2, equipped == 1 ? 0 : SlotKey.of(slotIndex));
      ps.setInt(3, equipped == 1 ? -1 : slotIndex);
      ps.setLong(4, lo);
      ps.setLong(5, hi);
      ps.setString(6, itemId);
      ps.setInt(7, rowId);
      ps.setInt(8, equipped);
      ps.setInt(9, tab);
      ps.executeUpdate();
    }
  }

  private static void scenario1CashShopExpansion(Database db, Session alice, Session bob)
      throws Exception {
    // Initial capacity == 8, empty AvatarQuickSlots
    DecodedListReply init =
        decodeListReply(
            dispatchPacket(
                db, alice, P12InventoryTransformService.OP_AVATAR_QUICKSLOT_LIST, new byte[0]));
    check(init.result() == 0 && init.capacity() == 8L && init.slots().isEmpty(),
        "initial capacity is 8 with empty quickslots");

    long cashStart = queryLong(db, "SELECT cash_point FROM account WHERE id=1");
    // 1st expansion: 0xFD93 -> capacity becomes 16, cash deducted by 200
    Packet exp1 =
        dispatchPacket(db, alice, P12EconomyService.OP_CASHSHOP_EXPAND_AVATAR_QS, new byte[0]);
    Map<String, Object> exp1Dec =
        P12BinaryWireCodec.decodeReply(
            P12BinaryWireCodec.route(P12EconomyService.OP_CASHSHOP_EXPAND_AVATAR_QS), exp1.body());
    check(((Number) exp1Dec.get("Result")).intValue() == 0, "1st 0xFD93 expansion succeeds");
    check(queryLong(db, "SELECT cash_point FROM account WHERE id=1") == cashStart - 200L,
        "1st expansion deducted 200 cash");
    DecodedListReply after1 =
        decodeListReply(
            dispatchPacket(
                db, alice, P12InventoryTransformService.OP_AVATAR_QUICKSLOT_LIST, new byte[0]));
    check(after1.capacity() == 16L, "1st expansion raises capacity from 8 to 16");

    // 2nd expansion: capacity becomes 24
    Packet exp2 =
        dispatchPacket(db, alice, P12EconomyService.OP_CASHSHOP_EXPAND_AVATAR_QS, new byte[0]);
    Map<String, Object> exp2Dec =
        P12BinaryWireCodec.decodeReply(
            P12BinaryWireCodec.route(P12EconomyService.OP_CASHSHOP_EXPAND_AVATAR_QS), exp2.body());
    check(((Number) exp2Dec.get("Result")).intValue() == 0, "2nd 0xFD93 expansion succeeds");
    check(queryLong(db, "SELECT cash_point FROM account WHERE id=1") == cashStart - 400L,
        "2nd expansion deducted another 200 cash");
    DecodedListReply after2 =
        decodeListReply(
            dispatchPacket(
                db, alice, P12InventoryTransformService.OP_AVATAR_QUICKSLOT_LIST, new byte[0]));
    check(after2.capacity() == 24L, "2nd expansion raises capacity to 24");

    // Insufficient cash for Bob (50 < 200): rejected and capacity remains 8
    Packet bobExp =
        dispatchPacket(db, bob, P12EconomyService.OP_CASHSHOP_EXPAND_AVATAR_QS, new byte[0]);
    Map<String, Object> bobExpDec =
        P12BinaryWireCodec.decodeReply(
            P12BinaryWireCodec.route(P12EconomyService.OP_CASHSHOP_EXPAND_AVATAR_QS), bobExp.body());
    check(((Number) bobExpDec.get("Result")).intValue() != 0,
        "insufficient cash expansion rejected for Bob");
    check(queryLong(db, "SELECT cash_point FROM account WHERE id=2") == 50L,
        "Bob cash unchanged after rejected expansion");
    DecodedListReply bobList =
        decodeListReply(
            dispatchPacket(
                db, bob, P12InventoryTransformService.OP_AVATAR_QUICKSLOT_LIST, new byte[0]));
    check(bobList.capacity() == 8L, "Bob capacity remains 8");
  }

  private static void scenario2RegistPersistAndRelogin(Database db, Session alice) throws Exception {
    long serialFace = (1L << 32) | 1001L;
    long serialHead = (1L << 32) | 1002L;
    long serialOldFace = (1L << 32) | 1003L;
    insertInv(db, 101, 4, 0, serialFace, "AVATAR_FACE_A", 1, 0);
    insertInv(db, 101, 4, 1, serialHead, "AVATAR_HEAD_A", 2, 0);
    insertInv(db, 101, 4, -1, serialOldFace, "AVATAR_FACE_OLD", 3, 1);
    long oldFaceInst = queryLong(db, "SELECT id FROM character_inventory WHERE item_id='AVATAR_FACE_OLD'");
    exec(db, "INSERT INTO p3_worn(character_id,tab,slot,instance,visible) VALUES(101,2,0," + oldFaceInst + ",1)");

    Map<Integer, Long> submitted = new LinkedHashMap<>();
    submitted.put(0, serialFace);
    submitted.put(1, serialHead);
    DecodedRegistReply regReply =
        decodeRegistReply(
            dispatchPacket(
                db,
                alice,
                P12InventoryTransformService.OP_REGIST_AVATAR_QUICKSLOT,
                encodeRegistReq(8, submitted)));
    check(regReply.result() == 0 && regReply.index() == 8L, "register slot 8 succeeds");
    check(regReply.serials().equals(submitted), "0x9031 RegistSerialInfos matches submitted map");

    // Simulate relogin: brand new Session + brand new P12WaveStateDao
    Session reloginAlice = makeSession(101, 10001, "AliceAcc");
    P12WaveStateDao freshDao = new P12WaveStateDao(db);
    check(freshDao.loadProgressionLevel(101, "avatar_quickslot_last", -1) == -1,
        "placeholder key avatar_quickslot_last is no longer written");

    // Page 0 (slots 0..7) should be empty; Page 1 (slots 8..15) should contain slot 8
    DecodedListReply page0 =
        decodeListReply(
            dispatchPacket(
                db, reloginAlice, P12InventoryTransformService.OP_AVATAR_QUICKSLOT_LIST, encodeListReq(0, 8)));
    check(page0.result() == 0 && page0.slots().isEmpty(), "page 0 does not contain slot 8");

    DecodedListReply page1 =
        decodeListReply(
            dispatchPacket(
                db, reloginAlice, P12InventoryTransformService.OP_AVATAR_QUICKSLOT_LIST, encodeListReq(1, 8)));
    check(page1.result() == 0 && page1.pageIndex() == 1L && page1.countPerPage() == 8L && page1.capacity() == 24L,
        "page 1 metadata matches");
    check(submitted.equals(page1.slots().get(8)),
        "relogin 0x0F06 nested map AvatarQuickSlots.get(8) matches persisted data");

    // Public read-only entry for login frames matches too
    Map<Integer, Map<Integer, Long>> directLoaded =
        P12TownConvenienceService.loadAvatarQuickSlots(db, 101L);
    check(submitted.equals(directLoaded.get(8)),
        "loadAvatarQuickSlots read-only API returns exact persisted map");
  }

  private static void scenario3EquipAndStaleCleanup(Database db, Session alice) throws Exception {
    long faceInst = queryLong(db, "SELECT id FROM character_inventory WHERE item_id='AVATAR_FACE_A'");
    long headInst = queryLong(db, "SELECT id FROM character_inventory WHERE item_id='AVATAR_HEAD_A'");
    long oldFaceInst = queryLong(db, "SELECT id FROM character_inventory WHERE item_id='AVATAR_FACE_OLD'");

    int equipRes =
        decodeEquipResult(
            dispatchPacket(
                db, alice, P12InventoryTransformService.OP_EQUIP_AVATAR_QUICKSLOT, encodeEquipReq(8)));
    check(equipRes == 0, "0x951F equip slot 8 succeeds");
    check(queryLong(db, "SELECT instance FROM p3_worn WHERE character_id=101 AND tab=2 AND slot=0") == faceInst,
        "AVATAR_FACE_A is now worn in p3_worn slot 0");
    check(queryLong(db, "SELECT instance FROM p3_worn WHERE character_id=101 AND tab=2 AND slot=1") == headInst,
        "AVATAR_HEAD_A is now worn in p3_worn slot 1");
    check(queryLong(db, "SELECT equipped FROM character_inventory WHERE id=" + oldFaceInst) == 0L,
        "displaced AVATAR_FACE_OLD safely returned to bag");
    check(queryLong(db, "SELECT slot_index FROM character_inventory WHERE id=" + oldFaceInst) == 0L,
        "displaced AVATAR_FACE_OLD placed in vacated bag slot 0");

    // Delete AVATAR_HEAD_A (simulating sold/deleted item) and re-trigger 0x951F
    exec(db, "DELETE FROM p3_worn WHERE instance=" + headInst);
    exec(db, "DELETE FROM character_inventory WHERE id=" + headInst);
    int partialRes =
        decodeEquipResult(
            dispatchPacket(
                db, alice, P12InventoryTransformService.OP_EQUIP_AVATAR_QUICKSLOT, encodeEquipReq(8)));
    check(partialRes == 0, "0x951F with 1 missing item cleans stale entry and succeeds for valid item");
    check(queryLong(db, "SELECT COUNT(*) FROM p12_avatar_quickslot WHERE character_id=101 AND slot_index=8") == 1L,
        "stale part 1 automatically purged from p12_avatar_quickslot");
    check(queryLong(db, "SELECT COUNT(*) FROM p12_avatar_quickslot WHERE character_id=101 AND slot_index=8 AND part_slot=1") == 0L,
        "deleted item part_slot=1 removed");

    // Locked target slot rejected with rollback
    long serialBack = (1L << 32) | 1005L;
    insertInv(db, 101, 4, 2, serialBack, "AVATAR_BACK_LOCKED", 5, 0);
    exec(db, "INSERT OR REPLACE INTO equipment_slot_map(tab_index,slot_index,enabled,required_unlock) VALUES(2,5,1,'BACK_UNLOCK')");
    DecodedRegistReply regBack =
        decodeRegistReply(
            dispatchPacket(
                db,
                alice,
                P12InventoryTransformService.OP_REGIST_AVATAR_QUICKSLOT,
                encodeRegistReq(0, Map.of(5, serialBack))));
    check(regBack.result() == 0, "register locked part 5 to slot 0 succeeds");
    int lockedEquipRes =
        decodeEquipResult(
            dispatchPacket(
                db, alice, P12InventoryTransformService.OP_EQUIP_AVATAR_QUICKSLOT, encodeEquipReq(0)));
    check(lockedEquipRes != 0, "0x951F rejects equipping into locked avatar slot");
    check(queryLong(db, "SELECT COUNT(*) FROM p3_worn WHERE character_id=101 AND tab=2 AND slot=5") == 0L,
        "locked slot remains empty in p3_worn");
  }

  private static void scenario4InvalidRequestsAndAtomicRollback(
      Database db, Session alice, Session bob) throws Exception {
    long bobAvatarSerial = (2L << 32) | 2001L;
    long aliceSwordSerial = (1L << 32) | 2002L;
    long aliceFaceSerial = (1L << 32) | 1001L;
    insertInv(db, 102, 4, 0, bobAvatarSerial, "AVATAR_FACE_A", 1, 0);
    insertInv(db, 101, 0, 0, aliceSwordSerial, "SWORD_BASIC", 4, 0);

    List<String> qsBefore =
        dumpTable(db, "SELECT character_id,slot_index,part_slot,item_serial FROM p12_avatar_quickslot ORDER BY 1,2,3");
    List<String> invBefore =
        dumpTable(db, "SELECT id,character_id,tab,slot_index,equipped FROM character_inventory ORDER BY 1");

    // 1) Empty packet on 0x2483
    DecodedRegistReply emptyReg =
        decodeRegistReply(
            dispatchPacket(db, alice, P12InventoryTransformService.OP_REGIST_AVATAR_QUICKSLOT, new byte[0]));
    check(emptyReg.result() != 0 && emptyReg.serials().isEmpty(), "empty 0x2483 rejected with empty map");

    // 2) Out-of-bounds slot (Bob has capacity 8, submits slot 8)
    DecodedRegistReply oobReg =
        decodeRegistReply(
            dispatchPacket(
                db, bob, P12InventoryTransformService.OP_REGIST_AVATAR_QUICKSLOT, encodeRegistReq(8, Map.of(0, bobAvatarSerial))));
    check(oobReg.result() != 0 && oobReg.serials().isEmpty(), "out-of-bounds slot 8 rejected for Bob");

    // 3) Forged other character's serial (Alice submits Bob's serial)
    DecodedRegistReply otherOwnerReg =
        decodeRegistReply(
            dispatchPacket(
                db, alice, P12InventoryTransformService.OP_REGIST_AVATAR_QUICKSLOT, encodeRegistReq(1, Map.of(0, bobAvatarSerial))));
    check(otherOwnerReg.result() != 0 && otherOwnerReg.serials().isEmpty(), "other player's serial rejected");

    // 4) Non-avatar item (Alice submits basic sword)
    DecodedRegistReply nonAvatarReg =
        decodeRegistReply(
            dispatchPacket(
                db, alice, P12InventoryTransformService.OP_REGIST_AVATAR_QUICKSLOT, encodeRegistReq(1, Map.of(0, aliceSwordSerial))));
    check(nonAvatarReg.result() != 0 && nonAvatarReg.serials().isEmpty(), "non-avatar item rejected");

    // 5) Trailing dirty bytes
    byte[] validBytes = encodeRegistReq(1, Map.of(0, aliceFaceSerial));
    byte[] dirtyBytes = new byte[validBytes.length + 1];
    System.arraycopy(validBytes, 0, dirtyBytes, 0, validBytes.length);
    dirtyBytes[dirtyBytes.length - 1] = 0x7F;
    DecodedRegistReply dirtyReg =
        decodeRegistReply(
            dispatchPacket(db, alice, P12InventoryTransformService.OP_REGIST_AVATAR_QUICKSLOT, dirtyBytes));
    check(dirtyReg.result() != 0 && dirtyReg.serials().isEmpty(), "trailing dirty bytes rejected");

    List<String> qsAfter =
        dumpTable(db, "SELECT character_id,slot_index,part_slot,item_serial FROM p12_avatar_quickslot ORDER BY 1,2,3");
    List<String> invAfter =
        dumpTable(db, "SELECT id,character_id,tab,slot_index,equipped FROM character_inventory ORDER BY 1");
    check(qsBefore.equals(qsAfter), "p12_avatar_quickslot row-for-row unchanged after invalid requests");
    check(invBefore.equals(invAfter), "character_inventory row-for-row unchanged after invalid requests");
  }

  private static void scenario5PetBranchesUntouched(Database db, Session alice) {
    Packet petPct =
        dispatchPacket(
            db, alice, P12InventoryTransformService.OP_CHANGE_PET_STAT_PCT, new byte[0]);
    Map<String, Object> petPctDec =
        P12BinaryWireCodec.decodeReply(
            P12BinaryWireCodec.route(P12InventoryTransformService.OP_CHANGE_PET_STAT_PCT),
            petPct.body());
    check(((Number) petPctDec.get("Result")).intValue() == 1
            && ((Number) petPctDec.get("NewPercentage")).intValue() == 0,
        "adjacent pet stat pct branch routes to P12PetTransformBridge unaffected");
  }

  private static void scenario6WearQualificationAndOnlineTownAliveGuards(
      Database db, Session alice) throws Exception {
    long serialWrongClassFace = (1L << 32) | 3001L;
    long serialMinLv65 = (1L << 32) | 3002L;
    long serialMaxLv50 = (1L << 32) | 3003L;
    long serialStatusCond = (1L << 32) | 3004L;
    long serialWrongClassHead = (1L << 32) | 3005L;
    long serialValidFace = (1L << 32) | 1001L;
    insertInv(db, 101, 4, 3, serialWrongClassFace, "AVATAR_FACE_WRONG_CLASS", 6, 0);
    insertInv(db, 101, 4, 4, serialMinLv65, "AVATAR_FACE_MIN_LV_65", 7, 0);
    insertInv(db, 101, 4, 5, serialMaxLv50, "AVATAR_FACE_MAX_LV_50", 8, 0);
    insertInv(db, 101, 4, 6, serialStatusCond, "AVATAR_FACE_STATUS_COND", 9, 0);
    insertInv(db, 101, 4, 7, serialWrongClassHead, "AVATAR_HEAD_WRONG_CLASS", 10, 0);

    List<String> qsBeforeReg =
        dumpTable(db, "SELECT character_id,slot_index,part_slot,item_serial FROM p12_avatar_quickslot ORDER BY 1,2,3");

    // 1) 0x2483 atomically rejects cross-class, under-min-level, over-max-level, and non-blank StatusCondition_key
    DecodedRegistReply wrongClassReg =
        decodeRegistReply(
            dispatchPacket(
                db, alice, P12InventoryTransformService.OP_REGIST_AVATAR_QUICKSLOT,
                encodeRegistReq(2, Map.of(0, serialWrongClassFace))));
    check(wrongClassReg.result() != 0 && wrongClassReg.serials().isEmpty(),
        "0x2483 rejects cross-class avatar");

    DecodedRegistReply underMinReg =
        decodeRegistReply(
            dispatchPacket(
                db, alice, P12InventoryTransformService.OP_REGIST_AVATAR_QUICKSLOT,
                encodeRegistReq(2, Map.of(0, serialMinLv65))));
    check(underMinReg.result() != 0 && underMinReg.serials().isEmpty(),
        "0x2483 rejects avatar above character level (below minLevel)");

    DecodedRegistReply overMaxReg =
        decodeRegistReply(
            dispatchPacket(
                db, alice, P12InventoryTransformService.OP_REGIST_AVATAR_QUICKSLOT,
                encodeRegistReq(2, Map.of(0, serialMaxLv50))));
    check(overMaxReg.result() != 0 && overMaxReg.serials().isEmpty(),
        "0x2483 rejects avatar below character level (above maxLevel)");

    DecodedRegistReply statusCondReg =
        decodeRegistReply(
            dispatchPacket(
                db, alice, P12InventoryTransformService.OP_REGIST_AVATAR_QUICKSLOT,
                encodeRegistReq(2, Map.of(0, serialStatusCond))));
    check(statusCondReg.result() != 0 && statusCondReg.serials().isEmpty(),
        "0x2483 rejects avatar with non-blank StatusCondition_key");

    List<String> qsAfterReg =
        dumpTable(db, "SELECT character_id,slot_index,part_slot,item_serial FROM p12_avatar_quickslot ORDER BY 1,2,3");
    check(qsBeforeReg.equals(qsAfterReg),
        "p12_avatar_quickslot unchanged after qualification-rejected 0x2483");

    // 2) Pre-seeded legacy quickslots with unqualified entries rejected or filtered on 0x951F
    exec(db, "INSERT OR REPLACE INTO p12_avatar_quickslot(character_id,slot_index,part_slot,item_serial,updated_at) "
        + "VALUES (101,2,0," + serialWrongClassFace + ",1),"
        + "(101,3,0," + serialMinLv65 + ",1),"
        + "(101,4,0," + serialStatusCond + ",1)");
    List<String> wornBeforeLegacy =
        dumpTable(db, "SELECT character_id,tab,slot,instance FROM p3_worn ORDER BY 1,2,3");
    List<String> invBeforeLegacy =
        dumpTable(db, "SELECT id,character_id,tab,slot_index,equipped FROM character_inventory ORDER BY 1");
    check(decodeEquipResult(dispatchPacket(db, alice, P12InventoryTransformService.OP_EQUIP_AVATAR_QUICKSLOT,
            encodeEquipReq(2))) != 0,
        "0x951F rejects legacy pre-seeded cross-class quickslot");
    check(decodeEquipResult(dispatchPacket(db, alice, P12InventoryTransformService.OP_EQUIP_AVATAR_QUICKSLOT,
            encodeEquipReq(3))) != 0,
        "0x951F rejects legacy pre-seeded over-level quickslot");
    check(decodeEquipResult(dispatchPacket(db, alice, P12InventoryTransformService.OP_EQUIP_AVATAR_QUICKSLOT,
            encodeEquipReq(4))) != 0,
        "0x951F rejects legacy pre-seeded StatusCondition_key quickslot");
    check(wornBeforeLegacy.equals(
            dumpTable(db, "SELECT character_id,tab,slot,instance FROM p3_worn ORDER BY 1,2,3")),
        "p3_worn unchanged after rejected legacy 0x951F");
    check(invBeforeLegacy.equals(
            dumpTable(db, "SELECT id,character_id,tab,slot_index,equipped FROM character_inventory ORDER BY 1")),
        "character_inventory unchanged after rejected legacy 0x951F");

    // Mixed slot (valid face + cross-class head): equips valid part, purges invalid part
    exec(db, "INSERT OR REPLACE INTO p12_avatar_quickslot(character_id,slot_index,part_slot,item_serial,updated_at) "
        + "VALUES (101,5,0," + serialValidFace + ",1),(101,5,1," + serialWrongClassHead + ",1)");
    check(decodeEquipResult(dispatchPacket(db, alice, P12InventoryTransformService.OP_EQUIP_AVATAR_QUICKSLOT,
            encodeEquipReq(5))) == 0,
        "0x951F with mixed valid+unqualified parts equips valid part and filters unqualified part");
    check(queryLong(db, "SELECT COUNT(*) FROM p3_worn WHERE character_id=101 AND tab=2 AND slot=1") == 0L,
        "unqualified cross-class head was NOT written to p3_worn");
    check(queryLong(db, "SELECT COUNT(*) FROM p12_avatar_quickslot WHERE character_id=101 AND slot_index=5 AND part_slot=1") == 0L,
        "unqualified cross-class head purged from p12_avatar_quickslot");

    // 3) Online non-town, online dead, and null clientSession reject 0x951F with Result=1
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session onlineAlice = new Session("avatar-qs-online-101", channel, Stage.GAME);
      onlineAlice.characterId(101);
      onlineAlice.playerSerial(10001);
      onlineAlice.account("AliceAcc");

      List<String> wornBeforeGate =
          dumpTable(db, "SELECT character_id,tab,slot,instance FROM p3_worn ORDER BY 1,2,3");
      List<String> invBeforeGate =
          dumpTable(db, "SELECT id,character_id,tab,slot_index,equipped FROM character_inventory ORDER BY 1");

      onlineAlice.villageEntry(false);
      onlineAlice.combatPlayerHp(100.0);
      check(decodeEquipResult(dispatchPacket(db, onlineAlice,
              P12InventoryTransformService.OP_EQUIP_AVATAR_QUICKSLOT, encodeEquipReq(8))) == 1,
          "online non-town 0x951F rejected with Result=1");

      onlineAlice.villageEntry(true);
      onlineAlice.combatPlayerHp(0.0);
      check(decodeEquipResult(dispatchPacket(db, onlineAlice,
              P12InventoryTransformService.OP_EQUIP_AVATAR_QUICKSLOT, encodeEquipReq(8))) == 1,
          "online dead 0x951F rejected with Result=1");

      Map<String, Object> nullOverrides = new HashMap<>();
      P12InventoryTransformService.handle(
          new P12WaveStateDao(db), 101, null, "InventorySystem",
          new Packet(P12InventoryTransformService.OP_EQUIP_AVATAR_QUICKSLOT, encodeEquipReq(8)),
          nullOverrides);
      check(((Number) nullOverrides.get("Result")).intValue() == 1,
          "null clientSession 0x951F rejected with Result=1");

      check(wornBeforeGate.equals(
              dumpTable(db, "SELECT character_id,tab,slot,instance FROM p3_worn ORDER BY 1,2,3")),
          "p3_worn unchanged after online gate-rejected 0x951F");
      check(invBeforeGate.equals(
              dumpTable(db, "SELECT id,character_id,tab,slot_index,equipped FROM character_inventory ORDER BY 1")),
          "character_inventory unchanged after online gate-rejected 0x951F");
    } finally {
      channel.finishAndReleaseAll();
    }

    // 4) Missing ClassInfo / qualification columns fail closed with Result=1 without uncaught SQLException
    Path missingDir = Files.createTempDirectory("jfzr-avatar-qs-missing-schema-");
    Database missingDb = new Database(missingDir.resolve("missing.db").toString());
    try {
      exec(missingDb, "CREATE TABLE game_character(id INTEGER PRIMARY KEY, account_id INTEGER, name TEXT)");
      exec(missingDb, "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, InventoryTab TEXT, EquipInfo_EquipPart TEXT)");
      exec(missingDb, "CREATE TABLE character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER, "
          + "slot_key INTEGER, slot_index INTEGER, item_serial INTEGER, item_serial_hi INTEGER DEFAULT 0, "
          + "item_id TEXT, item_row_id INTEGER DEFAULT 0, stack_count INTEGER DEFAULT 1, equipped INTEGER DEFAULT 0, "
          + "expire_time TEXT, tab INTEGER DEFAULT 4)");
      exec(missingDb, "CREATE TABLE p3_worn(character_id INTEGER, tab INTEGER, slot INTEGER, instance INTEGER, visible INTEGER DEFAULT 1)");
      Session tempAlice = makeSession(101, 10001, "AliceAcc");
      DecodedRegistReply missingReg =
          decodeRegistReply(
              dispatchPacket(
                  missingDb, tempAlice, P12InventoryTransformService.OP_REGIST_AVATAR_QUICKSLOT,
                  encodeRegistReq(0, Map.of(0, serialValidFace))));
      check(missingReg.result() == 1, "missing qualification schema fails closed on 0x2483");
      check(decodeEquipResult(dispatchPacket(missingDb, tempAlice,
              P12InventoryTransformService.OP_EQUIP_AVATAR_QUICKSLOT, encodeEquipReq(0))) == 1,
          "missing qualification schema fails closed on 0x951F");
    } finally {
      P12WaveRouter.shutdownBatchEngine(missingDb);
      missingDb.close();
    }
  }

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("jfzr-avatar-qs-reg-");
    Database db = new Database(dir.resolve("avatar-qs.db").toString());
    try {
      seedTestSchema(db);
      Session alice = makeSession(101, 10001, "AliceAcc");
      Session bob = makeSession(102, 10002, "PoorAcc");
      scenario1CashShopExpansion(db, alice, bob);
      scenario2RegistPersistAndRelogin(db, alice);
      scenario3EquipAndStaleCleanup(db, alice);
      scenario4InvalidRequestsAndAtomicRollback(db, alice, bob);
      scenario5PetBranchesUntouched(db, alice);
      scenario6WearQualificationAndOnlineTownAliveGuards(db, alice);
      System.out.println("{\"avatarQuickSlotTownConvenienceAssertions\":" + assertions + ",\"status\":\"PASS\"}");
    } finally {
      P12WaveRouter.shutdownBatchEngine(db);
      db.close();
    }
  }
}
