/* 【模块职责】L070 时装快捷栏防线胶囊的实弹红队渗透与正向回归压测套件。
 * 【上游入口与下游输出】在隔离临时 SQLite 数据库中构造真实表结构，打靶验证 6 类恶意载荷拦截、正向换装与 AppearanceWireCheck 帧契约。
 * 【线程模型与不变量】主线程顺序执行并在 finally 中关闭 Database 及清理临时目录，断言失败立即抛出 AssertionError。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更 L070_AvatarQuickSlotGuard 或时装外观编解码后重新编译并运行本套件。
 */

package org.jfzr.redteam.fuzz;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.feature.AppearanceCatalog;
import org.jfzr.feature.AppearanceWireCheck;
import org.jfzr.feature.CharacterAppearanceService;
import org.jfzr.feature.P12InventoryTransformService;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleOtherPlayerNativeCodec;
import org.jfzr.redteam.guards.L070_AvatarQuickSlotGuard;
import org.jfzr.redteam.guards.L070_AvatarQuickSlotGuard.GuardVerdict;
import org.jfzr.session.Session;

/**
 * 实弹打靶套件：验证 6 类非法载荷 100% BLOCKED，合法同职业时装登记/换装/同槽替换与 AppearanceWireCheck 100% PASSED。
 */
public final class L070_AvatarQuickSlotFuzzTest {
  private static final int WARRIOR_CHAR_ID = 101;
  private static final int LOW_LEVEL_WARRIOR_ID = 102;
  private static final int AVATAR_BAG_TAB = 4;
  private static final int EQUIP_BAG_TAB = 0;
  private static final int HEAD_PART_SLOT = 1;
  private static final int TAG_REGIST_SERIAL_INFOS = OpcodeHash.hash16("RegistSerialInfos");
  private static int assertionCount;

  private L070_AvatarQuickSlotFuzzTest() {}

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l070-avatar-quickslot-fuzz-");
    Path dbPath = tempDir.resolve("l070_fuzz.db");
    Database db = new Database(dbPath.toString(), SoloBalance.VANILLA);
    try {
      seedFixtureSchema(db);
      seedFixtureData(db);
      try (Connection conn = db.open()) {
        runNegativeExploitPayloads(conn);
        runPositiveGuardChecks(conn);
      }
      runEndToEndPositiveAndWireChecks(db);
      System.out.println(
          "[SUMMARY] L070_AvatarQuickSlotFuzzTest PASSED (assertions=" + assertionCount + ")");
    } finally {
      P12WaveRouter.shutdownBatchEngine(db);
      db.close();
      deleteRecursively(tempDir);
    }
  }

  private static void runNegativeExploitPayloads(Connection conn) throws Exception {
    // 1) 跨职业时装注入：战士角色（class_id=1）尝试登记/穿戴法师时装（AVATAR_MAGE_HEAD）
    assertBlocked(
        L070_AvatarQuickSlotGuard.verifyWearEligibility(
            conn, WARRIOR_CHAR_ID, HEAD_PART_SLOT, 1001L, true, AVATAR_BAG_TAB),
        "CLASS_MISMATCH",
        "1/6 cross-class avatar injection");
    expectBusinessRejection(
        () ->
            L070_AvatarQuickSlotGuard.requireWearEligibility(
                conn, WARRIOR_CHAR_ID, HEAD_PART_SLOT, 1001L, true, AVATAR_BAG_TAB),
        "cross-class requireWearEligibility");

    // 2) 低等级角色穿戴高等级限制时装：15 级战士尝试穿戴 (60, 70) 时装
    assertBlocked(
        L070_AvatarQuickSlotGuard.verifyWearEligibility(
            conn, LOW_LEVEL_WARRIOR_ID, HEAD_PART_SLOT, 2001L, true, AVATAR_BAG_TAB),
        "LEVEL_OUT_OF_RANGE",
        "2/6 under-level avatar wear");

    // 3) 带非空 StatusCondition_key 的受限时装
    assertBlocked(
        L070_AvatarQuickSlotGuard.verifyWearEligibility(
            conn, WARRIOR_CHAR_ID, HEAD_PART_SLOT, 1002L, true, AVATAR_BAG_TAB),
        "STATUS_CONDITION_RESTRICTED",
        "3/6 non-empty StatusCondition_key");

    // 4) 越界 partSlot（< 0 与 >= AppearanceCatalog.AVATAR_SLOT_COUNT）
    assertBlocked(
        L070_AvatarQuickSlotGuard.verifyWearEligibility(
            conn, WARRIOR_CHAR_ID, -1, 1003L, true, AVATAR_BAG_TAB),
        "INVALID_PART_SLOT",
        "4a/6 negative partSlot");
    assertBlocked(
        L070_AvatarQuickSlotGuard.verifyWearEligibility(
            conn, WARRIOR_CHAR_ID, AppearanceCatalog.AVATAR_SLOT_COUNT, 1003L, true, AVATAR_BAG_TAB),
        "INVALID_PART_SLOT",
        "4b/6 upper-bound out-of-range partSlot");

    // 5) 非时装背包页源物品（tab=0 普通装备页）及退回页纠偏
    assertBlocked(
        L070_AvatarQuickSlotGuard.verifyWearEligibility(
            conn, WARRIOR_CHAR_ID, HEAD_PART_SLOT, 1004L, true, AVATAR_BAG_TAB),
        "INVALID_SOURCE_BAG_TAB",
        "5/6 non-avatar bag tab source item");
    require(
        L070_AvatarQuickSlotGuard.resolveSafeReturnTab(EQUIP_BAG_TAB, false, AVATAR_BAG_TAB)
            == AVATAR_BAG_TAB,
        "resolveSafeReturnTab corrects wrong source tab to avatar tab");

    // 6) 非在线城镇存活状态触发 0x951F 换装 + 附加已过期边界
    assertBlocked(
        L070_AvatarQuickSlotGuard.verifyTownAliveForQuickSlot(false),
        "TOWN_ALIVE_REQUIRED",
        "6/6 non-town-alive 0x951F equip");
    assertBlocked(
        L070_AvatarQuickSlotGuard.verifyWearEligibility(
            conn, WARRIOR_CHAR_ID, HEAD_PART_SLOT, 1005L, true, AVATAR_BAG_TAB),
        "ITEM_EXPIRED",
        "extra expired avatar item");
  }

  private static void runPositiveGuardChecks(Connection conn) throws Exception {
    GuardVerdict townAlive = L070_AvatarQuickSlotGuard.verifyTownAliveForQuickSlot(true);
    require(townAlive.allowed(), "online town alive verdict passes");
    System.out.println("[PASSED] positive online-town-alive check");

    // 合法同职业、达标等级、空 StatusCondition_key、位于时装背包页的未穿戴时装
    GuardVerdict legalUnworn =
        L070_AvatarQuickSlotGuard.verifyWearEligibility(
            conn, WARRIOR_CHAR_ID, HEAD_PART_SLOT, 1003L, true, AVATAR_BAG_TAB);
    require(legalUnworn.allowed(), "legal warrior avatar in bag passes guard");
    L070_AvatarQuickSlotGuard.requireWearEligibility(
        conn, WARRIOR_CHAR_ID, HEAD_PART_SLOT, 1003L, true, AVATAR_BAG_TAB);

    // 合法同职业已穿戴时装（支持同槽替换与已穿戴快捷栏登记）
    GuardVerdict legalWorn =
        L070_AvatarQuickSlotGuard.verifyWearEligibility(
            conn, WARRIOR_CHAR_ID, HEAD_PART_SLOT, 1006L, true, AVATAR_BAG_TAB);
    require(legalWorn.allowed(), "legal currently-worn warrior avatar passes guard");

    require(
        L070_AvatarQuickSlotGuard.resolveSafeReturnTab(AVATAR_BAG_TAB, false, AVATAR_BAG_TAB)
            == AVATAR_BAG_TAB,
        "safe return tab preserves legal avatar bag tab");
    require(
        L070_AvatarQuickSlotGuard.resolveSafeReturnTab(EQUIP_BAG_TAB, true, AVATAR_BAG_TAB)
            == AVATAR_BAG_TAB,
        "safe return tab forces avatar bag tab when incoming was worn");
    System.out.println("[PASSED] positive same-class wear/swap guard checks");
  }

  private static void runEndToEndPositiveAndWireChecks(Database db) throws Exception {
    Session session = new Session("l070-positive-" + WARRIOR_CHAR_ID, null, null);
    session.characterId(WARRIOR_CHAR_ID);
    session.playerSerial(9001);
    session.account("l070_tester");

    // 登记合法同职业时装 1003 到快捷栏 0 并触发 0x951F 一键换装（替换原 1006）
    byte[] registBody = encodeRegistReq(0, Map.of(HEAD_PART_SLOT, 1003L));
    List<Packet> registReplies = new ArrayList<>();
    require(
        P12WaveRouter.dispatch(
            db,
            session,
            new Packet(P12InventoryTransformService.OP_REGIST_AVATAR_QUICKSLOT, registBody),
            registReplies::add),
        "0x2483 regist handled");
    require(registReplies.size() == 1 && registReplies.get(0).opcode() == 0x9031, "0x9031 reply");

    byte[] equipBody = new PacketWriter().u32(0).toByteArray();
    List<Packet> equipReplies = new ArrayList<>();
    require(
        P12WaveRouter.dispatch(
            db,
            session,
            new Packet(P12InventoryTransformService.OP_EQUIP_AVATAR_QUICKSLOT, equipBody),
            equipReplies::add),
        "0x951F equip handled");
    require(equipReplies.size() == 1 && equipReplies.get(0).opcode() == 0x1E1F, "0x1E1F reply");

    // 为换装后的合法外观（instance=503）写入染色通道并构建同屏渲染帧，使用 AppearanceWireCheck 校验字节契约
    exec(db, "INSERT OR REPLACE INTO p3_dye(instance, channel, color) VALUES(503, 0, 0)");
    CharacterAppearanceService appearanceService = new CharacterAppearanceService();
    CharacterAppearanceService.ObserverSnapshot observer =
        appearanceService.observerSnapshot(db, WARRIOR_CHAR_ID, "WarriorHero");

    byte[] otherWire = RoleOtherPlayerNativeCodec.encode(minimalOtherPlayerMap(observer));
    Map<String, Object> verifiedOther = AppearanceWireCheck.verifyOtherPlayerPacket(otherWire);
    verifySwappedAvatarRenderFrame(verifiedOther, "AV_WAR_OK_HEAD");
    System.out.println("[PASSED] positive quickslot equip + AppearanceWireCheck contract checks");
  }

  private static void seedFixtureSchema(Database db) throws Exception {
    seedCoreTables(db);
    seedWardrobeTables(db);
  }

  private static void seedCoreTables(Database db) throws Exception {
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
        "CREATE TABLE IF NOT EXISTS ClassInfo ("
            + "row_id INTEGER PRIMARY KEY, ClassType TEXT NOT NULL, EquipCategories TEXT NOT NULL)");
    exec(
        db,
        "CREATE TABLE IF NOT EXISTS ItemInfo ("
            + "row_id INTEGER PRIMARY KEY, Id TEXT NOT NULL UNIQUE,"
            + " InventoryTab TEXT NOT NULL, EquipInfo_EquipPart TEXT NOT NULL,"
            + " EquipInfo_EquipCategory TEXT NOT NULL, EquipInfo_LimitLevel TEXT NOT NULL,"
            + " StatusCondition_key TEXT DEFAULT '', EquipInfo_PetInfoId TEXT DEFAULT '',"
            + " EquipInfo_EquipmentSetInfoId TEXT DEFAULT '', EquipInfo_Status_key TEXT DEFAULT '',"
            + " EquipInfo_Status_value TEXT DEFAULT '', EquipInfo_Dyeable INTEGER NOT NULL DEFAULT 1)");
    exec(
        db,
        "CREATE TABLE IF NOT EXISTS inventory_tab_map ("
            + "tab_value INTEGER PRIMARY KEY, scope TEXT NOT NULL, code TEXT NOT NULL,"
            + " name_cn TEXT NOT NULL, evidence TEXT)");
  }

  private static void seedWardrobeTables(Database db) throws Exception {
    exec(
        db,
        "CREATE TABLE IF NOT EXISTS character_inventory ("
            + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL,"
            + " slot_key INTEGER NOT NULL, slot_index INTEGER NOT NULL,"
            + " item_serial INTEGER NOT NULL, item_serial_hi INTEGER DEFAULT 0,"
            + " item_id TEXT NOT NULL, item_row_id INTEGER DEFAULT 0,"
            + " grade TEXT DEFAULT 'NORMAL', durability REAL DEFAULT 100.0,"
            + " enhance_level INTEGER DEFAULT 0, stack_count INTEGER DEFAULT 1,"
            + " equipped INTEGER DEFAULT 0, expire_time TEXT, tab INTEGER NOT NULL DEFAULT 0)");
    exec(
        db,
        "CREATE TABLE IF NOT EXISTS p3_worn ("
            + "character_id INTEGER NOT NULL, tab INTEGER NOT NULL, slot INTEGER NOT NULL,"
            + " instance INTEGER NOT NULL UNIQUE, visible INTEGER NOT NULL DEFAULT 1,"
            + " PRIMARY KEY(character_id, tab, slot))");
    exec(
        db,
        "CREATE TABLE IF NOT EXISTS p4_avatar_visibility ("
            + "character_id INTEGER NOT NULL, tab INTEGER NOT NULL, slot INTEGER NOT NULL,"
            + " visible INTEGER NOT NULL DEFAULT 1, PRIMARY KEY(character_id, tab, slot))");
    exec(
        db,
        "CREATE TABLE IF NOT EXISTS p3_dye ("
            + "instance INTEGER NOT NULL, channel INTEGER NOT NULL,"
            + " color INTEGER NOT NULL, PRIMARY KEY(instance, channel))");
    exec(
        db,
        "CREATE TABLE IF NOT EXISTS p4_hidden_equipment ("
            + "character_id INTEGER NOT NULL, selector INTEGER NOT NULL, hidden INTEGER NOT NULL,"
            + " PRIMARY KEY(character_id, selector))");
  }

  private static void seedFixtureData(Database db) throws Exception {
    exec(db, "INSERT INTO account(id, login, cash_point) VALUES(1, 'l070_tester', 1000)");
    exec(
        db,
        "INSERT INTO game_character(id, account_id, name, level, class_id) VALUES"
            + "(" + WARRIOR_CHAR_ID + ", 1, 'WarriorHero', 65, 1),"
            + "(" + LOW_LEVEL_WARRIOR_ID + ", 1, 'NoviceWarrior', 15, 1)");
    exec(
        db,
        "INSERT INTO ClassInfo(row_id, ClassType, EquipCategories) VALUES"
            + "(1, '1', 'AVATAR_WARRIOR_HEAD|AVATAR_COMMON_HEAD'),"
            + "(2, '2', 'AVATAR_MAGE_HEAD|AVATAR_COMMON_HEAD')");
    exec(
        db,
        "INSERT INTO inventory_tab_map VALUES"
            + "(0, 'ROLE', 'EQUIPMENT_TAB', 'Equip', 'l070'),"
            + "(4, 'AVATAR', 'AVATAR_TAB', 'Avatar', 'l070')");
    exec(
        db,
        "INSERT INTO ItemInfo(row_id, Id, InventoryTab, EquipInfo_EquipPart,"
            + " EquipInfo_EquipCategory, EquipInfo_LimitLevel, StatusCondition_key) VALUES"
            + "(10, 'AV_MAGE_HEAD', 'AVATAR_TAB', 'HEAD', 'AVATAR_MAGE_HEAD', '(1, 70)', ''),"
            + "(11, 'AV_WAR_COND_HEAD', 'AVATAR_TAB', 'HEAD', 'AVATAR_WARRIOR_HEAD', '(1, 70)', 'QUEST_CLEAR_999'),"
            + "(12, 'AV_WAR_OK_HEAD', 'AVATAR_TAB', 'HEAD', 'AVATAR_WARRIOR_HEAD', '(60, 70)', ''),"
            + "(13, 'AV_WAR_WORN_HEAD', 'AVATAR_TAB', 'HEAD', 'AVATAR_WARRIOR_HEAD', '(1, 70)', '')");
    exec(
        db,
        "INSERT INTO character_inventory(id, character_id, slot_key, slot_index, item_serial,"
            + " item_serial_hi, item_id, item_row_id, stack_count, equipped, expire_time, tab) VALUES"
            + "(501, 101, 1, 0, 1001, 0, 'AV_MAGE_HEAD', 10, 1, 0, '', 4),"
            + "(502, 101, 2, 1, 1002, 0, 'AV_WAR_COND_HEAD', 11, 1, 0, '', 4),"
            + "(503, 101, 3, 2, 1003, 0, 'AV_WAR_OK_HEAD', 12, 1, 0, '', 4),"
            + "(504, 101, 4, 3, 1004, 0, 'AV_WAR_OK_HEAD', 12, 1, 0, '', 0),"
            + "(505, 101, 5, 4, 1005, 0, 'AV_WAR_OK_HEAD', 12, 1, 0, '2020-01-01 00:00:00', 4),"
            + "(506, 101, 0, -1, 1006, 0, 'AV_WAR_WORN_HEAD', 13, 1, 1, '', 4),"
            + "(507, 102, 1, 0, 2001, 0, 'AV_WAR_OK_HEAD', 12, 1, 0, '', 4)");
    exec(db, "INSERT INTO p3_worn(character_id, tab, slot, instance, visible) VALUES(101, 2, 1, 506, 1)");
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

  private static Map<String, Object> minimalOtherPlayerMap(
      CharacterAppearanceService.ObserverSnapshot observer) {
    Map<String, Object> root = new LinkedHashMap<>();
    root.put("Player", minimalPlayerHeader(observer));
    root.put("Status", List.of());
    root.put("MinimumEquipRenderInfos", observer.toMinimumEquipRenderInfos());
    root.put("BenefitType", 0L);
    root.put("IsMembership", 0L);
    root.put("DisableWeaponInVillage", 0L);
    root.put("HiddenEquipments", List.of());
    root.put("SubAvatarSlots", List.of());
    root.put("NameDecoboard", 0L);
    root.put("SpeechBubble", 0L);
    root.put("AvatarSetVisualEffectInfos", List.of());
    root.put("VipStep", 0L);
    root.put("GraduateMentorName", "");
    return root;
  }

  @SuppressWarnings("unchecked")
  private static void verifySwappedAvatarRenderFrame(
      Map<String, Object> verifiedOther, String expectedItemId) {
    List<?> entries = (List<?>) verifiedOther.get("MinimumEquipRenderInfos");
    require(entries != null && !entries.isEmpty(), "render packet has MinimumEquipRenderInfos");
    boolean matched = false;
    for (Object item : entries) {
      Map<String, Object> pair = (Map<String, Object>) item;
      Map<String, Object> key = (Map<String, Object>) pair.get("Key");
      Map<String, Object> value = (Map<String, Object>) pair.get("Value");
      if (((Number) key.get("Tab")).intValue() == 2
          && ((Number) key.get("Slot")).intValue() == HEAD_PART_SLOT) {
        require(expectedItemId.equals(value.get("ItemId")), "swapped avatar ItemId matches");
        require(((Number) value.get("IsVisible")).intValue() == 1, "swapped avatar visible");
        List<?> colors = (List<?>) value.get("ChannelColors");
        require(colors != null && !colors.isEmpty(), "swapped avatar dye channels preserved");
        matched = true;
      }
    }
    require(matched, "render packet contains swapped avatar slot (tab=2, slot=1)");
  }

  private static Map<String, Object> minimalPlayerHeader(
      CharacterAppearanceService.ObserverSnapshot observer) {
    Map<String, Object> player = new LinkedHashMap<>();
    player.put("Serial", 9001L);
    player.put("ActorId", observer.actorId());
    player.put("Position", Map.of("X", 0f, "Y", 0f, "Z", 0f));
    player.put("Direction", Map.of("X", 0f, "Z", 1f));
    player.put("ObjectType", 1L);
    player.put("Level", 65L);
    player.put("MaxHp", 5000L);
    player.put("MaxMp", 2000L);
    player.put("ClassType", "WARRIOR");
    player.put("OidPlayer", 101L);
    player.put("PetSerials", List.of());
    player.put("VehicleHash", 0L);
    player.put("VehicleSerial", 0L);
    player.put(
        "CustomizingData",
        Map.of("CustomizingPartDatas", List.of(), "SelectedSkinColorIndex", 0L));
    player.put("SelectedTitleIds", List.of());
    player.put("IsOvercome", 0L);
    player.put("TransformNpcHash", 0L);
    return player;
  }

  private static void assertBlocked(GuardVerdict verdict, String expectedCode, String scenario) {
    require(!verdict.allowed(), scenario + " must be blocked");
    require(
        expectedCode.equals(verdict.code()),
        scenario + " expected code=" + expectedCode + " got=" + verdict.code());
    System.out.println("[BLOCKED] " + scenario + " -> " + verdict.code() + ": " + verdict.detail());
  }

  @FunctionalInterface
  private interface SqlAction {
    void run() throws Exception;
  }

  private static void expectBusinessRejection(SqlAction action, String label) {
    try {
      action.run();
    } catch (BusinessRejectionException expected) {
      assertionCount++;
      return;
    } catch (Exception other) {
      throw new AssertionError(label + " threw unexpected exception: " + other, other);
    }
    throw new AssertionError(label + " did not throw BusinessRejectionException");
  }

  private static void require(boolean condition, String label) {
    assertionCount++;
    if (!condition) {
      throw new AssertionError("L070 fuzz assertion failed: " + label);
    }
  }

  private static void exec(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static void deleteRecursively(Path root) {
    if (root == null || !Files.exists(root)) {
      return;
    }
    try (var stream = Files.walk(root)) {
      stream.sorted((a, b) -> b.compareTo(a)).forEach(path -> {
        try {
          Files.deleteIfExists(path);
        } catch (Exception ignored) {
          // 临时测试目录收尾删除失败不掩盖主测试结果
        }
      });
    } catch (Exception ignored) {
      // 同上
    }
  }
}
