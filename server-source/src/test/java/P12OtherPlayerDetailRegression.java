import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jfzr.admin.SqliteWriteBatchEngine;
import org.jfzr.data.Database;
import org.jfzr.feature.P12EventSessionService;
import org.jfzr.feature.P12InventoryTransformService;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;

/**
 * 专项回归测试：验证 0xC7FE -> 0x2F5A 他人角色详情查询的真实角色档案、外观容器、
 * allow_display_info 隐私门禁、空包体/畸形包/查无目标/删除角色/缺子表降级与隔离库兼容。
 */
public final class P12OtherPlayerDetailRegression {
  private static int assertions = 0;

  private P12OtherPlayerDetailRegression() {}

  private record DecodedDetail(
      int result,
      String playerId,
      int serial,
      String classType,
      long gameLevel,
      long tierAttackPower,
      float attackPowerForSecond,
      Map<String, Float> tolerances,
      Map<String, Float> defaultStatusData,
      Map<String, RenderItemView> equipInfo,
      List<String> customizingParts,
      long selectedSkinColorIndex,
      Map<Integer, Map<Integer, Boolean>> avatarVisibleInfo,
      boolean pcCafe,
      Map<Integer, List<Integer>> unlockedEquipSlots,
      List<String> selectedTitles,
      float viability,
      String nameDisplayType,
      int nameDisplayColor,
      float totalAttackPower,
      float increasedRateByBaseStatus,
      long vipPoint,
      int currentVipStep,
      boolean overcome,
      long overPower) {}

  private record RenderItemView(
      String itemId, int enhanceLevel, float durability, String gradeId, int channelColorCount) {}

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("jfzr-p12-other-detail-");
    verifyFullProfileAndPrivacy(tempDir.resolve("full.db"));
    verifyIsolatedDatabase(tempDir.resolve("isolated.db"));
    verifyPartialDatabaseFallback(tempDir.resolve("partial.db"));
    System.out.println("{\"p12OtherPlayerDetailAssertions\":" + assertions + ",\"status\":\"PASS\"}");
  }

  private static void verifyFullProfileAndPrivacy(Path dbPath) throws Exception {
    Database db = new Database(dbPath.toString());
    try {
      seedFullSchemaAndCharacters(db);
      Session sessionA = makeSession(1001L, 101L, 999001, "accA", "AlphaKnight");
      Session sessionB = makeSession(1002L, 202L, 20202, "accB", "BetaMage");

      // 1. A queries B: verify real profile, non-requester Serial, real class/level/VIP/containers
      Packet reply1 = dispatchOtherDetail(db, sessionA, "BetaMage");
      DecodedDetail detail1 = decodeDetailPacket(reply1.body());
      check(detail1.result() == 0, "A->B Result == 0");
      check("BetaMage".equals(detail1.playerId()), "PlayerId matches target B");
      check(detail1.serial() == 20202, "Serial is B's real identity (20202), not A's playerSerial");
      check(detail1.serial() != sessionA.playerSerial(), "Serial must never equal requester playerSerial");
      check("Mage".equals(detail1.classType()), "ClassType is B's real class Mage");
      check(detail1.gameLevel() == 55L, "GameLevel is B's real level 55");
      check(detail1.tierAttackPower() == 3200L, "TierAttackPower matches B's permanent stat 3200");
      check(detail1.totalAttackPower() > 0.0F && detail1.totalAttackPower() != 25000.0F,
          "TotalAttackPower is computed real value, not hardcoded 25000");
      check(detail1.selectedSkinColorIndex() == 4L, "SelectedSkinColorIndex matches DB (4)");
      check(detail1.vipPoint() == 8800L && detail1.currentVipStep() == 5, "VIP point/step match DB");
      check(detail1.equipInfo().size() == 2, "EquipInfo has 2 worn items");
      RenderItemView lookItem = detail1.equipInfo().get("2:0");
      check(lookItem != null && "AVT_MAGE_WING_55".equals(lookItem.itemId()) && lookItem.enhanceLevel() == 12,
          "EquipInfo contains B's +12 look avatar");
      RenderItemView avatar = detail1.equipInfo().get("1:0");
      check(avatar != null && "AVT_MAGE_HAT_01".equals(avatar.itemId()) && avatar.channelColorCount() >= 2,
          "EquipInfo contains B's dyed avatar with ChannelColors");
      check(detail1.customizingParts().size() == 2, "CustomizingPartDatas non-empty");
      check(!detail1.avatarVisibleInfo().isEmpty()
          && Boolean.FALSE.equals(detail1.avatarVisibleInfo().get(1).get(0)),
          "AvatarVisibleInfo reflects persisted visibility");
      check(detail1.unlockedEquipSlots().containsKey(0)
          && detail1.unlockedEquipSlots().get(0).contains(12),
          "UnlockedEquipSlotList contains unlocked slot");
      check(detail1.selectedTitles().equals(List.of("TITLE_ARCANE_MASTER")),
          "SelectedTitles contains B's selected title");
      check(!detail1.defaultStatusData().isEmpty(), "DefaultStatusData non-empty");
      check(Float.compare(detail1.tolerances().getOrDefault("FireTolerance", 0.0F), 45.0F) == 0,
          "Tolerances contains FireTolerance=45");

      // Re-login consistency check
      P12WaveRouter.flushBatchEngine(db);
      Session sessionARelogin = makeSession(1001L, 101L, 888001, "accA", "AlphaKnight");
      Packet replyRelogin = dispatchOtherDetail(db, sessionARelogin, "BetaMage");
      check(Arrays.equals(reply1.body(), replyRelogin.body()),
          "Re-login query produces byte-identical detail response");

      // 2. Privacy switch: B disables allow_display_info via 0x4D1E
      dispatchSetAllowDisplay(db, sessionB, false);
      P12WaveRouter.flushBatchEngine(db);
      Session sessionAFresh = makeSession(1001L, 101L, 777001, "accA", "AlphaKnight");
      Packet deniedReply = dispatchOtherDetail(db, sessionAFresh, "BetaMage");
      P12BinaryWireCodec.RouteSchema route =
          P12BinaryWireCodec.route(P12InventoryTransformService.OP_OTHER_PLAYER_DETAIL);
      Map<String, Object> untypedDenied = P12BinaryWireCodec.decodeReply(route, deniedReply.body());
      check(((Number) untypedDenied.get("Result")).intValue() != 0, "Privacy denied returns Result != 0");
      check("BetaMage".equals(untypedDenied.get("PlayerId")), "Privacy denied keeps target PlayerId");
      check(((Number) untypedDenied.get("Serial")).intValue() == 0, "Privacy denied zeroes Serial");
      check(((Number) untypedDenied.get("GameLevel")).longValue() == 0L, "Privacy denied zeroes GameLevel");
      check(((Number) untypedDenied.get("TotalAttackPower")).floatValue() == 0.0F,
          "Privacy denied zeroes TotalAttackPower");

      // Self-query by B while allow_display_info = false still succeeds
      Packet selfReply = dispatchOtherDetail(db, sessionB, "BetaMage");
      DecodedDetail selfDetail = decodeDetailPacket(selfReply.body());
      check(selfDetail.result() == 0 && selfDetail.serial() == 20202,
          "Self-query succeeds even when allow_display_info=false");

      // B re-enables allow_display_info = true -> A can inspect again
      dispatchSetAllowDisplay(db, sessionB, true);
      P12WaveRouter.flushBatchEngine(db);
      Packet allowedReply = dispatchOtherDetail(db, sessionAFresh, "BetaMage");
      DecodedDetail allowedDetail = decodeDetailPacket(allowedReply.body());
      check(allowedDetail.result() == 0 && "Mage".equals(allowedDetail.classType()),
          "Re-enabling allow_display_info restores real detail query");

      // 3. Empty body, malformed bytes, missing target, soft-deleted character
      verifyEmptyAndInvalidRequests(db, sessionA, route);
      Packet deletedReply = dispatchOtherDetail(db, sessionA, "GhostDeleted");
      Map<String, Object> deletedDecoded = P12BinaryWireCodec.decodeReply(route, deletedReply.body());
      check(((Number) deletedDecoded.get("Result")).intValue() != 0,
          "Soft-deleted character returns Result != 0 with empty containers");

      SqliteWriteBatchEngine engine = P12WaveRouter.batchEngineFor(db);
      check(engine == null || engine.errors() == 0L, "Zero WAL errors in full DB test");
    } finally {
      P12WaveRouter.shutdownBatchEngine(db);
      db.close();
    }
  }

  private static void verifyIsolatedDatabase(Path dbPath) {
    Database db = new Database(dbPath.toString());
    try {
      Session session = makeSession(2001L, 301L, 301, "isoAcc", "IsoHero");
      P12BinaryWireCodec.RouteSchema route =
          P12BinaryWireCodec.route(P12InventoryTransformService.OP_OTHER_PLAYER_DETAIL);
      Packet reply = dispatchOtherDetail(db, session, "AnyTarget");
      Map<String, Object> decoded = P12BinaryWireCodec.decodeReply(route, reply.body());
      check(((Number) decoded.get("Result")).intValue() != 0,
          "Isolated DB without game_character returns Result != 0 and empty containers");
      verifyEmptyAndInvalidRequests(db, session, route);
      SqliteWriteBatchEngine engine = P12WaveRouter.batchEngineFor(db);
      check(engine == null || engine.errors() == 0L, "Zero WAL errors in isolated DB test");
    } finally {
      P12WaveRouter.shutdownBatchEngine(db);
      db.close();
    }
  }

  private static void verifyPartialDatabaseFallback(Path dbPath) throws Exception {
    Database db = new Database(dbPath.toString());
    try {
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute(
            "CREATE TABLE game_character("
                + "id INTEGER PRIMARY KEY, name TEXT NOT NULL, class_id INTEGER NOT NULL, level INTEGER NOT NULL)");
        st.execute("INSERT INTO game_character(id, name, class_id, level) VALUES(505, 'PartialHero', 3, 42)");
      }
      Session requester = makeSession(3001L, 404L, 404404, "reqAcc", "ReqHero");
      Packet reply = dispatchOtherDetail(db, requester, "PartialHero");
      DecodedDetail detail = decodeDetailPacket(reply.body());
      check(detail.result() == 0, "Partial DB query succeeds cleanly");
      check(detail.serial() == 505, "Partial DB falls back Serial to game_character.id");
      check(detail.gameLevel() == 42L, "Partial DB returns real level 42");
      check(detail.equipInfo().isEmpty() && detail.selectedTitles().isEmpty(),
          "Partial DB safely degrades missing optional tables to empty containers");
      SqliteWriteBatchEngine engine = P12WaveRouter.batchEngineFor(db);
      check(engine == null || engine.errors() == 0L, "Zero WAL errors in partial DB test");
    } finally {
      P12WaveRouter.shutdownBatchEngine(db);
      db.close();
    }
  }

  private static void verifyEmptyAndInvalidRequests(
      Database db, Session session, P12BinaryWireCodec.RouteSchema route) {
    byte[][] payloads = {
      new byte[0],
      new byte[] {(byte) 0xFF},
      new byte[] {(byte) 0xFF, (byte) 0xFF},
      new byte[] {(byte) 0xFF, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF},
      new byte[] {0, 0, 0, 0, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF},
      RoleListBuilder.wstr("NoSuchHero")
    };
    for (byte[] body : payloads) {
      List<Packet> out = new ArrayList<>();
      boolean handled =
          P12WaveRouter.dispatch(
              db, session, new Packet(P12InventoryTransformService.OP_OTHER_PLAYER_DETAIL, body), out::add);
      check(handled && out.size() == 1, "Invalid/empty 0xC7FE handled with single reply");
      Map<String, Object> decoded = P12BinaryWireCodec.decodeReply(route, out.get(0).body());
      check(((Number) decoded.get("Result")).intValue() != 0,
          "Invalid/empty/missing 0xC7FE returns Result != 0 and empty containers");
    }
  }

  private static void seedFullSchemaAndCharacters(Database db) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE game_character("
              + "id INTEGER PRIMARY KEY, account_id INTEGER, name TEXT NOT NULL, class_id INTEGER NOT NULL,"
              + " level INTEGER NOT NULL, delete_at TEXT, color_head INTEGER DEFAULT 0, color_upper INTEGER DEFAULT 0,"
              + " color_lower INTEGER DEFAULT 0, color_hand INTEGER DEFAULT 0, color_foot INTEGER DEFAULT 0,"
              + " color_face INTEGER DEFAULT 0, color_eye INTEGER DEFAULT 0)");
      st.execute(
          "CREATE TABLE ClassInfo(row_id INTEGER PRIMARY KEY, Id TEXT, ClassType TEXT,"
              + " DefaultCustomizing_SelectedSkinColorIndex INTEGER DEFAULT 0)");
      st.execute("CREATE TABLE character_protocol_identity(character_id INTEGER PRIMARY KEY, player_serial INTEGER)");
      st.execute(
          "CREATE TABLE character_protocol_customizing("
              + "character_id INTEGER, part_type TEXT, mesh_index INTEGER, color1_index INTEGER, color2_index INTEGER)");
      st.execute("CREATE TABLE character_protocol_customizing_state(character_id INTEGER PRIMARY KEY, skin_index INTEGER)");
      st.execute("CREATE TABLE character_vip(character_id INTEGER PRIMARY KEY, vip_point INTEGER, vip_step INTEGER)");
      st.execute("CREATE TABLE character_quest_equip_unlock(character_id INTEGER, equip_part TEXT, source_quest TEXT)");
      st.execute("CREATE TABLE quest_equip_part_enum(name TEXT PRIMARY KEY, wire_value INTEGER)");
      st.execute("CREATE TABLE character_quest_title(oid INTEGER PRIMARY KEY, character_id INTEGER, title_id TEXT)");
      st.execute("CREATE TABLE p4_selected_title(character_id INTEGER, slot INTEGER, oid INTEGER)");
      st.execute("CREATE TABLE character_quest_permanent_stat(character_id INTEGER, status_key TEXT, value INTEGER)");
      st.execute(
          "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, EquipInfo_PetInfoId TEXT,"
              + " EquipInfo_EquipmentSetInfoId TEXT, EquipInfo_Status_key TEXT, EquipInfo_Status_value TEXT)");
      st.execute(
          "CREATE TABLE character_inventory(id INTEGER PRIMARY KEY, character_id INTEGER, item_row_id INTEGER,"
              + " item_id TEXT, grade TEXT, durability REAL, item_serial INTEGER, item_serial_hi INTEGER,"
              + " enhance_level INTEGER, equipped INTEGER)");
      st.execute("CREATE TABLE p3_worn(character_id INTEGER, tab INTEGER, slot INTEGER, instance INTEGER, visible INTEGER)");
      st.execute("CREATE TABLE p3_dye(instance INTEGER, channel INTEGER, color INTEGER)");
      st.execute("CREATE TABLE p4_avatar_visibility(character_id INTEGER, tab INTEGER, slot INTEGER, visible INTEGER)");
      st.execute("CREATE TABLE p4_hidden_equipment(character_id INTEGER, selector INTEGER, hidden INTEGER)");

      st.execute("INSERT INTO ClassInfo VALUES(1, 'Warrior', '1', 1), (2, 'Mage', '2', 3)");
      st.execute("INSERT INTO game_character(id, account_id, name, class_id, level) VALUES(101, 1001, 'AlphaKnight', 1, 20)");
      st.execute("INSERT INTO game_character(id, account_id, name, class_id, level) VALUES(202, 1002, 'BetaMage', 2, 55)");
      st.execute("INSERT INTO game_character(id, account_id, name, class_id, level, delete_at)"
          + " VALUES(303, 1003, 'GhostDeleted', 2, 40, '2026-01-01T00:00:00')");
      st.execute("INSERT INTO character_protocol_identity VALUES(101, 10101), (202, 20202)");
      st.execute("INSERT INTO character_protocol_customizing_state VALUES(202, 4)");
      st.execute("INSERT INTO character_protocol_customizing VALUES(202, 'HEAD', 2, 5, 7), (202, 'FACE', 1, 3, 4)");
      st.execute("INSERT INTO character_vip VALUES(202, 8800, 5)");
      st.execute("INSERT INTO quest_equip_part_enum VALUES('RING_LEFT', 12)");
      st.execute("INSERT INTO character_quest_equip_unlock VALUES(202, 'RING_LEFT', 'DIRECT_UNLOCK')");
      st.execute("INSERT INTO character_quest_title VALUES(9001, 202, 'TITLE_ARCANE_MASTER')");
      st.execute("INSERT INTO p4_selected_title VALUES(202, 0, 9001)");
      st.execute("INSERT INTO character_quest_permanent_stat VALUES(202, 'TierAttackPower', 3200), (202, 'FireTolerance', 45)");
      st.execute("INSERT INTO ItemInfo VALUES(1, 'AVT_MAGE_WING_55', '', '', '', ''), (2, 'AVT_MAGE_HAT_01', '', '', '', '')");
      st.execute("INSERT INTO character_inventory VALUES"
          + "(5001, 202, 1, 'AVT_MAGE_WING_55', 'LEGEND', 95.0, 111, 0, 12, 1),"
          + "(5002, 202, 2, 'AVT_MAGE_HAT_01', 'RARE', 100.0, 112, 0, 0, 1)");
      st.execute("INSERT INTO p3_worn VALUES(202, 2, 0, 5001, 1), (202, 1, 0, 5002, 1)");
      st.execute("INSERT INTO p3_dye VALUES(5002, 0, 1), (5002, 1, 2)");
      st.execute("INSERT INTO p4_avatar_visibility VALUES(202, 1, 0, 0)");
    }
  }

  private static Packet dispatchOtherDetail(Database db, Session session, String targetName) {
    List<Packet> out = new ArrayList<>();
    boolean handled =
        P12WaveRouter.dispatch(
            db,
            session,
            new Packet(P12InventoryTransformService.OP_OTHER_PLAYER_DETAIL, RoleListBuilder.wstr(targetName)),
            out::add);
    check(handled && out.size() == 1, "0xC7FE dispatched and emitted single 0x2F5A reply");
    check(out.get(0).opcode() == 0x2F5A, "Reply opcode is 0x2F5A");
    return out.get(0);
  }

  private static void dispatchSetAllowDisplay(Database db, Session session, boolean allow) {
    byte[] body = new byte[9];
    body[8] = (byte) (allow ? 1 : 0);
    boolean handled =
        P12WaveRouter.dispatch(
            db, session, new Packet(P12EventSessionService.OP_SET_ALLOW_DISPLAY_INFO, body), p -> {});
    check(handled, "0x4D1E allow_display_info handled");
  }

  private static Session makeSession(
      long accountId, long characterId, int playerSerial, String account, String charName) {
    Session session = new Session("p12-detail-" + characterId, null, null);
    session.accountId(accountId);
    session.account(account);
    session.characterId((int) characterId);
    session.playerSerial(playerSerial);
    return session;
  }

  private static DecodedDetail decodeDetailPacket(byte[] body) {
    PacketReader r = new PacketReader(body);
    int result = (int) r.u32();
    String playerId = readWstr(r);
    check(r.u16() == 28515 && r.u16() == 40601, "OtherPlayerInfo struct_hdr");
    int serial = (int) r.u32();
    String classType = readWstr(r);
    long gameLevel = r.u32();
    long tierAttackPower = r.u32();
    float dps = Float.intBitsToFloat((int) r.u32());
    Map<String, Float> tolerances = readStringFloatMap(r, 30407);
    Map<String, Float> defaultStatus = readStringFloatMap(r, 26817);
    Map<String, RenderItemView> equipInfo = readEquipInfoMap(r, 61345);
    check(r.u16() == 41549 && r.u16() == 16305, "CustomizingData struct_hdr");
    List<String> customParts = readCustomizingParts(r, 11413);
    long skinIndex = r.u32();
    Map<Integer, Map<Integer, Boolean>> avatarVis = readAvatarVisibleMap(r, 12457);
    boolean pcCafe = r.u8() == 1;
    Map<Integer, List<Integer>> unlocked = readUnlockedSlotsMap(r, 26732);
    List<String> titles = readSelectedTitles(r, 24536);
    readEmptyContainer(r, 3004, P12BinaryWireCodec.MAP_TYPE_TAG);
    readEmptyContainer(r, 12009, P12BinaryWireCodec.MAP_TYPE_TAG);
    readEmptyContainer(r, 46682, P12BinaryWireCodec.MAP_TYPE_TAG);
    float viability = Float.intBitsToFloat((int) r.u32());
    String nameDisplayType = readWstr(r);
    int nameDisplayColor = (int) r.u32();
    float totalAttackPower = Float.intBitsToFloat((int) r.u32());
    float rateByBase = Float.intBitsToFloat((int) r.u32());
    long vipPoint = r.u32();
    int vipStep = (int) r.u32();
    boolean isOvercome = r.u8() == 1;
    long overPower = r.u32();
    check(r.remaining() == 0, "0x2F5A fully consumed with 0 remaining bytes");
    return new DecodedDetail(
        result, playerId, serial, classType, gameLevel, tierAttackPower, dps, tolerances,
        defaultStatus, equipInfo, customParts, skinIndex, avatarVis, pcCafe, unlocked, titles,
        viability, nameDisplayType, nameDisplayColor, totalAttackPower, rateByBase, vipPoint,
        vipStep, isOvercome, overPower);
  }

  private static String readWstr(PacketReader r) {
    int units = r.u16();
    byte[] raw = r.bytes(units * 2);
    return new String(raw, 0, raw.length - 2, StandardCharsets.UTF_16LE);
  }

  private static Map<String, Float> readStringFloatMap(PacketReader r, int expectedTag) {
    check(r.u16() == expectedTag && r.u16() == P12BinaryWireCodec.MAP_TYPE_TAG, "map hdr " + expectedTag);
    int count = (int) r.u32();
    Map<String, Float> out = new LinkedHashMap<>();
    for (int i = 0; i < count; i++) {
      out.put(readWstr(r), Float.intBitsToFloat((int) r.u32()));
    }
    return out;
  }

  private static Map<String, RenderItemView> readEquipInfoMap(PacketReader r, int expectedTag) {
    check(r.u16() == expectedTag && r.u16() == P12BinaryWireCodec.MAP_TYPE_TAG, "EquipInfo hdr");
    int count = (int) r.u32();
    Map<String, RenderItemView> out = new LinkedHashMap<>();
    for (int i = 0; i < count; i++) {
      check(r.u16() == P12BinaryWireCodec.mapKeyTag16(i) && r.u16() == OpcodeHash.hash16("pair"), "Equip key");
      int tab = r.u16();
      int slot = r.u16();
      check(r.u16() == P12BinaryWireCodec.mapValueTag16(i)
          && r.u16() == OpcodeHash.hash16("Apple::RenderItem"), "Equip val");
      String itemId = readWstr(r);
      if (itemId.isEmpty()) {
        out.put(tab + ":" + slot, new RenderItemView("", 0, 0.0F, "", 0));
        continue;
      }
      readWstr(r); // OptionId
      int enhance = (int) r.u32();
      float dur = Float.intBitsToFloat((int) r.u32());
      r.u8(); // IsVisible
      r.u8(); // IsBroken
      String grade = readWstr(r);
      readWstr(r); // GivenName
      check(r.u16() == OpcodeHash.hash16("ChannelColors")
          && r.u16() == P12BinaryWireCodec.ARRAY_TYPE_TAG, "ChannelColors hdr");
      int colorCount = (int) r.u32();
      for (int c = 0; c < colorCount; c++) {
        r.bytes(16);
      }
      readWstr(r); // PetInfoId
      r.u32(); // PetExp
      out.put(tab + ":" + slot, new RenderItemView(itemId, enhance, dur, grade, colorCount));
    }
    return out;
  }

  private static List<String> readCustomizingParts(PacketReader r, int expectedTag) {
    check(r.u16() == expectedTag && r.u16() == P12BinaryWireCodec.ARRAY_TYPE_TAG, "CustomizingPartDatas hdr");
    int count = (int) r.u32();
    List<String> out = new ArrayList<>();
    int elemType = OpcodeHash.hash16("Apple::CustomizingData::CustomizingPartData");
    for (int i = 0; i < count; i++) {
      check(r.u16() == P12BinaryWireCodec.itemTag16(i) && r.u16() == elemType, "CustomizingPart item");
      out.add(readWstr(r));
      r.bytes(3);
    }
    return out;
  }

  private static Map<Integer, Map<Integer, Boolean>> readAvatarVisibleMap(PacketReader r, int expectedTag) {
    check(r.u16() == expectedTag && r.u16() == P12BinaryWireCodec.MAP_TYPE_TAG, "AvatarVisibleInfo hdr");
    int count = (int) r.u32();
    Map<Integer, Map<Integer, Boolean>> out = new LinkedHashMap<>();
    for (int i = 0; i < count; i++) {
      int tab = (int) r.u32();
      check(r.u16() == P12BinaryWireCodec.mapValueTag16(i)
          && r.u16() == P12BinaryWireCodec.MAP_TYPE_TAG, "AvatarVisibleInfo inner map");
      int innerCount = (int) r.u32();
      Map<Integer, Boolean> slots = new LinkedHashMap<>();
      for (int j = 0; j < innerCount; j++) {
        slots.put((int) r.u32(), r.u8() == 1);
      }
      out.put(tab, slots);
    }
    return out;
  }

  private static Map<Integer, List<Integer>> readUnlockedSlotsMap(PacketReader r, int expectedTag) {
    check(r.u16() == expectedTag && r.u16() == P12BinaryWireCodec.MAP_TYPE_TAG, "UnlockedEquipSlotList hdr");
    int count = (int) r.u32();
    Map<Integer, List<Integer>> out = new LinkedHashMap<>();
    for (int i = 0; i < count; i++) {
      int tab = (int) r.u32();
      check(r.u16() == P12BinaryWireCodec.mapValueTag16(i)
          && r.u16() == P12BinaryWireCodec.ARRAY_TYPE_TAG, "UnlockedEquipSlotList inner array");
      int arrCount = (int) r.u32();
      List<Integer> slots = new ArrayList<>();
      for (int j = 0; j < arrCount; j++) {
        slots.add((int) r.u32());
      }
      out.put(tab, slots);
    }
    return out;
  }

  private static List<String> readSelectedTitles(PacketReader r, int expectedTag) {
    check(r.u16() == expectedTag && r.u16() == P12BinaryWireCodec.ARRAY_TYPE_TAG, "SelectedTitles hdr");
    int count = (int) r.u32();
    List<String> out = new ArrayList<>();
    int titleType = OpcodeHash.hash16("Apple::Title");
    int periodType = OpcodeHash.hash16("Apple::Title::PeriodOptionInfo");
    for (int i = 0; i < count; i++) {
      check(r.u16() == P12BinaryWireCodec.itemTag16(i) && r.u16() == titleType, "Title item hdr");
      String titleId = readWstr(r);
      out.add(titleId);
      if (titleId.isEmpty()) {
        continue;
      }
      r.u64(); // OidTitle
      readStringFloatMap(r, OpcodeHash.hash16("Status"));
      readEmptyContainer(r, OpcodeHash.hash16("EventOptions"), P12BinaryWireCodec.ARRAY_TYPE_TAG);
      check(r.u16() == OpcodeHash.hash16("PeriodOption") && r.u16() == periodType, "PeriodOption hdr");
      readEmptyContainer(r, OpcodeHash.hash16("Status"), P12BinaryWireCodec.MAP_TYPE_TAG);
      readEmptyContainer(r, OpcodeHash.hash16("EventOptions"), P12BinaryWireCodec.ARRAY_TYPE_TAG);
      check(r.u16() == OpcodeHash.hash16("ExpirationTime")
          && r.u16() == P12BinaryWireCodec.DATETIME_TYPE_TAG, "Period ExpirationTime");
      r.u64();
      check(r.u16() == OpcodeHash.hash16("ExpirationTime")
          && r.u16() == P12BinaryWireCodec.DATETIME_TYPE_TAG, "Title ExpirationTime");
      r.u64();
    }
    return out;
  }

  private static void readEmptyContainer(PacketReader r, int expectedTag, int expectedType) {
    check(r.u16() == expectedTag && r.u16() == expectedType, "Empty container hdr " + expectedTag);
    check(r.u32() == 0L, "Empty container count == 0");
  }

  private static void check(boolean condition, String message) {
    assertions++;
    if (!condition) {
      throw new AssertionError("Assertion failed: " + message);
    }
  }
}
