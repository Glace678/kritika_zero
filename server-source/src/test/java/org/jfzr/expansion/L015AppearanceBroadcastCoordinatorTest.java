// 【模块职责】验证 L015AoiAppearanceBroadcaster 接线反射契约、0x78A0/0x3F91 语义隔离与 0xA68F 过期外观过滤。
// 【上游入口与下游输出】独立临时 SQLite 库与 EmbeddedChannel，覆盖反射校验、过期 p3_worn 剔除与 0x5EEB/0xA68F/0x58AE 广播路由。
// 【线程模型与不变量】单线程确定性回归测试；不修改既有库或共享源码，退出前清理临时目录与通道。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更 L015AoiAppearanceBroadcaster、PR1028 过滤或 L015_wiring.md 后必须全量通过本测试。

package org.jfzr.expansion;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.io.IOException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.expansion.l015.L015AoiAppearanceBroadcaster;
import org.jfzr.expansion.l015.L015AppearanceBroadcastCodec;
import org.jfzr.expansion.l015.L015AppearanceBroadcastCoordinator;
import org.jfzr.expansion.l015.L015VisibilityCommitPipeline;
import org.jfzr.expansion.l015.L015VisibilityRateLimiter;
import org.jfzr.game.GameContext;
import org.jfzr.net.aoi.SpatialAoiGrid;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.NativeWireCodec;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleBusinessFrames;
import org.jfzr.protocol.RoleOtherPlayerNativeCodec;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.session.Stage;

public final class L015AppearanceBroadcastCoordinatorTest {
  private static final int[] CRC_TABLE = crcTable();
  private static final long TEST_NOW_EPOCH_SEC = Instant.parse("2026-12-31T00:00:00Z").getEpochSecond();
  private static int assertions;

  private L015AppearanceBroadcastCoordinatorTest() {}

  public static void main(String[] args) throws Exception {
    verifyReflectionAndWiringDocContracts();
    verifyExpiredFilteringAndOpcodeSemantics();
    System.out.println(
        "{\"test\":\"L015AppearanceBroadcastCoordinatorTest\",\"assertions\":"
            + assertions
            + ",\"status\":\"PASS\"}");
  }

  private static void verifyReflectionAndWiringDocContracts() throws Exception {
    check(
        L015AppearanceBroadcastCoordinator.class.isInterface(),
        "L015AppearanceBroadcastCoordinator must remain an interface");
    check(
        L015AppearanceBroadcastCoordinator.class.isAnnotationPresent(FunctionalInterface.class),
        "L015AppearanceBroadcastCoordinator must retain @FunctionalInterface");
    check(
        L015AppearanceBroadcastCoordinator.class.isAssignableFrom(
            L015AoiAppearanceBroadcaster.class),
        "L015AoiAppearanceBroadcaster must implement L015AppearanceBroadcastCoordinator");

    Method callback =
        L015AoiAppearanceBroadcaster.class.getMethod(
            "onAppearanceChanged",
            GameContext.class,
            Session.class,
            RoleBusinessFrames.Snapshot.class,
            int.class);
    check(
        callback.getReturnType() == void.class,
        "onAppearanceChanged must return void");

    check(
        L015AoiAppearanceBroadcaster.class.getConstructor(SpatialAoiGrid.Scenes.class) != null,
        "broadcaster constructor(SpatialAoiGrid.Scenes) exists");
    check(
        L015AoiAppearanceBroadcaster.class.getConstructor(Supplier.class) != null,
        "broadcaster constructor(Supplier) exists");

    for (String methodName :
        List.of(
            "broadcastAvatarVisibility",
            "broadcastHiddenEquipments",
            "broadcastEquipment",
            "onQuickSlotEquipped")) {
      Method staticEntry =
          L015AoiAppearanceBroadcaster.class.getMethod(
              methodName, GameContext.class, SpatialAoiGrid.Scenes.class, Session.class);
      check(
          Modifier.isStatic(staticEntry.getModifiers()) && staticEntry.getReturnType() == int.class,
          "static wiring entry " + methodName + "(GameContext, Scenes, Session) -> int");
    }

    Path wiringDoc = Path.of("docs/expansion_wiring/L015_wiring.md");
    if (!Files.exists(wiringDoc)) {
      wiringDoc = Path.of("/app/kritika_zero/docs/expansion_wiring/L015_wiring.md");
    }
    String docText = Files.readString(wiringDoc, StandardCharsets.UTF_8);
    check(
        !docText.contains("L015AppearanceBroadcastCoordinator.broadcast"),
        "L015_wiring.md must not reference non-existent methods on L015AppearanceBroadcastCoordinator");
    check(
        !docText.contains("L015AppearanceBroadcastCoordinator.onQuickSlotEquipped"),
        "L015_wiring.md must not reference onQuickSlotEquipped on L015AppearanceBroadcastCoordinator");

    Pattern callPattern =
        Pattern.compile(
            "org\\.jfzr\\.expansion\\.l015\\.L015AoiAppearanceBroadcaster\\.([A-Za-z0-9_]+)\\(");
    Matcher matcher = callPattern.matcher(docText);
    Set<String> referencedMethods = new HashSet<>();
    while (matcher.find()) {
      String name = matcher.group(1);
      referencedMethods.add(name);
      Method resolved =
          L015AoiAppearanceBroadcaster.class.getMethod(
              name, GameContext.class, SpatialAoiGrid.Scenes.class, Session.class);
      check(
          Modifier.isStatic(resolved.getModifiers()),
          "wiring doc referenced method must be static: " + name);
    }
    check(
        referencedMethods.containsAll(
            Set.of(
                "broadcastHiddenEquipments",
                "broadcastAvatarVisibility",
                "broadcastEquipment",
                "onQuickSlotEquipped")),
        "wiring doc must reference all four broadcaster entry points; found=" + referencedMethods);
  }

  private static void verifyExpiredFilteringAndOpcodeSemantics() throws Exception {
    Path tmpDir = Files.createTempDirectory("jfzr-l015-broadcaster-");
    String prevDb = System.getProperty("jfzr.db.path");
    String prevRes = System.getProperty("jfzr.resource.root");
    String prevResCamel = System.getProperty("jfzr.resourceRoot");
    String prevFrameMode = System.getProperty("jfzr.frame.mode");
    try {
      Path dbPath = tmpDir.resolve("l015_broadcaster.db");
      Path resourceRoot = Path.of("resource-minimal").toAbsolutePath().normalize();
      if (!Files.isDirectory(resourceRoot)) {
        resourceRoot = Path.of("/app/kritika_zero/resource-minimal");
      }
      System.setProperty("jfzr.db.path", dbPath.toString());
      System.setProperty("jfzr.resource.root", resourceRoot.toString());
      System.setProperty("jfzr.resourceRoot", resourceRoot.toString());
      System.setProperty("jfzr.frame.mode", "framed");

      ServerConfig config = ServerConfig.load();
      try (Database database = new Database(config.databasePath(), SoloBalance.VANILLA)) {
        seedStandaloneSchema(database);
        var view = org.jfzr.protocol.WaveSpawner.prepareResourceRoot(resourceRoot.toString());
        var ctor =
            GameContext.class.getDeclaredConstructor(
                ServerConfig.class, Database.class, org.jfzr.protocol.WaveSpawner.View.class);
        ctor.setAccessible(true);
        try (GameContext ctx = ctor.newInstance(config, database, view)) {
          CharacterDao.Character hero = seedHeroWithTimedWardrobe(ctx);
          runBroadcasterScenarios(ctx, hero);
        }
      }
    } finally {
      restoreProp("jfzr.db.path", prevDb);
      restoreProp("jfzr.resource.root", prevRes);
      restoreProp("jfzr.resourceRoot", prevResCamel);
      restoreProp("jfzr.frame.mode", prevFrameMode);
      deleteTree(tmpDir);
    }
  }

  private static void runBroadcasterScenarios(GameContext ctx, CharacterDao.Character hero) {
    SpatialAoiGrid.Scenes scenes = new SpatialAoiGrid.Scenes();
    Session actor =
        makeSession(
            ctx.sessions(),
            "bc-actor",
            Math.toIntExact(hero.id()),
            901,
            Stage.GAME,
            true,
            "Village_Main",
            "Plaza_1",
            new float[] {0f, 0f, 0f});
    actor.account("l015_bc_acc");
    actor.accountId(hero.accountId());
    actor.sceneIdentity(
        new RoleBusinessFrames.Scene(
            901, 1, 1, "PLAYER", 0f, 0f, 0f, 0f, 0f, 1f, 1f, 1f, 1f, 1, true, true));

    Session nearPeer =
        makeSession(
            ctx.sessions(),
            "bc-near",
            3002,
            902,
            Stage.GAME,
            true,
            "Village_Main",
            "Plaza_1",
            new float[] {80f, 0f, 0f});

    try {
      scenes.update(actor);
      scenes.update(nearPeer);

      // 1) Expired p3_worn filtering in 0xA68F via broadcastEquipment
      int eqDelivered =
          L015AoiAppearanceBroadcaster.broadcastEquipment(ctx, scenes, actor, TEST_NOW_EPOCH_SEC);
      check(eqDelivered == 1, "broadcastEquipment delivers to 1 neighbor");
      List<Packet> eqPackets = drainPackets(nearPeer);
      check(eqPackets.size() == 1, "neighbor receives exactly 1 packet on broadcastEquipment");
      check(
          eqPackets.get(0).opcode() == L015AppearanceBroadcastCodec.OPCODE_SET_OTHER_PLAYER_EQUIPMENT,
          "packet opcode must be 0xA68F");
      Set<String> renderedIds = decodeEquipmentItemIds(eqPackets.get(0));
      check(renderedIds.contains("AV_PERM_HEAD"), "permanent avatar retained in 0xA68F");
      check(renderedIds.contains("AV_ACTIVE_TOP"), "unexpired timed avatar retained in 0xA68F");
      check(!renderedIds.contains("AV_EXPIRED_BOTTOM"), "expired timed avatar filtered from 0xA68F");
      check(!renderedIds.contains("AV_EXPIRED_WEAPON"), "expired weapon avatar filtered from 0xA68F");
      check(!renderedIds.contains("PET_EXPIRED_FOX"), "expired pet filtered from 0xA68F");

      // 2) Expired filtering also applies to onQuickSlotEquipped
      int qsDelivered =
          L015AoiAppearanceBroadcaster.onQuickSlotEquipped(ctx, scenes, actor, TEST_NOW_EPOCH_SEC);
      check(qsDelivered == 1, "onQuickSlotEquipped delivers to 1 neighbor");
      drainPackets(actor);
      List<Packet> qsPackets = drainPackets(nearPeer);
      check(
          qsPackets.size() == 1
              && qsPackets.get(0).opcode()
                  == L015AppearanceBroadcastCodec.OPCODE_SET_OTHER_PLAYER_EQUIPMENT,
          "neighbor receives filtered 0xA68F on quick-slot equip");
      Set<String> qsRenderedIds = decodeEquipmentItemIds(qsPackets.get(0));
      check(qsRenderedIds.contains("AV_PERM_HEAD"), "quick-slot retains permanent avatar");
      check(!qsRenderedIds.contains("AV_EXPIRED_BOTTOM"), "quick-slot excludes expired avatar");
      check(!qsRenderedIds.contains("AV_EXPIRED_WEAPON"), "quick-slot excludes expired weapon");
      check(!qsRenderedIds.contains("PET_EXPIRED_FOX"), "quick-slot excludes expired pet");

      // 3) 0x78A0 via L015VisibilityCommitPipeline + L015AoiAppearanceBroadcaster
      AtomicLong clockNanos = new AtomicLong(1_000_000_000L);
      L015AoiAppearanceBroadcaster broadcaster =
          new L015AoiAppearanceBroadcaster(() -> scenes, () -> TEST_NOW_EPOCH_SEC);
      L015VisibilityCommitPipeline pipeline =
          new L015VisibilityCommitPipeline(
              new L015VisibilityRateLimiter(clockNanos::get), broadcaster);

      Packet hideWeaponAndSlot16 =
          equipmentVisibilityPacket(List.of(Map.entry(0, 1), Map.entry(16, 1)));
      check(
          pipeline.handleEquipmentVisibility(ctx, actor, hideWeaponAndSlot16),
          "pipeline handles 0x78A0");
      drainPackets(actor);

      List<Packet> hiddenBroadcasts = drainPackets(nearPeer);
      List<Integer> hiddenOpcodes = hiddenBroadcasts.stream().map(Packet::opcode).toList();
      check(
          !hiddenOpcodes.contains(
              L015AppearanceBroadcastCodec.OPCODE_SET_OTHER_PLAYER_VISIBLE_AVATAR),
          "0x78A0 must NEVER emit 0x58AE (p4_avatar_visibility mask); got=" + hiddenOpcodes);
      check(
          hiddenOpcodes.contains(RoleOtherPlayerNativeCodec.OPCODE),
          "0x78A0 must emit patched 0x5EEB for HiddenEquipments / DisableWeaponInVillage");
      check(
          hiddenOpcodes.contains(L015AppearanceBroadcastCodec.OPCODE_SET_OTHER_PLAYER_EQUIPMENT),
          "0x78A0 must emit filtered 0xA68F");

      Packet otherPacket =
          hiddenBroadcasts.stream()
              .filter(p -> p.opcode() == RoleOtherPlayerNativeCodec.OPCODE)
              .findFirst()
              .orElseThrow();
      verifyPatchedOtherPlayerHiddenState(otherPacket, 1L, Map.of(0, 1, 16, 1));

      Packet equipAfterHidden =
          hiddenBroadcasts.stream()
              .filter(
                  p ->
                      p.opcode()
                          == L015AppearanceBroadcastCodec.OPCODE_SET_OTHER_PLAYER_EQUIPMENT)
              .findFirst()
              .orElseThrow();
      Set<String> hiddenEquipIds = decodeEquipmentItemIds(equipAfterHidden);
      check(!hiddenEquipIds.contains("AV_EXPIRED_BOTTOM"), "0x78A0 0xA68F filters expired avatar");
      check(hiddenEquipIds.contains("AV_PERM_HEAD"), "0x78A0 0xA68F retains active avatar");

      // 4) 0x3F91 via L015VisibilityCommitPipeline + L015AoiAppearanceBroadcaster -> 0x58AE only
      clockNanos.addAndGet(5_000_000_000L);
      Packet showAvatarHead = avatarVisibilityPacket(Map.of(1, Map.of(1, true)));
      check(
          pipeline.handleAvatarVisibility(ctx, actor, showAvatarHead),
          "pipeline handles 0x3F91");
      drainPackets(actor);

      List<Packet> avatarBroadcasts = drainPackets(nearPeer);
      check(
          avatarBroadcasts.size() == 1
              && avatarBroadcasts.get(0).opcode()
                  == L015AppearanceBroadcastCodec.OPCODE_SET_OTHER_PLAYER_VISIBLE_AVATAR,
          "0x3F91 must emit exactly one 0x58AE packet");
    } finally {
      closeSessions(actor, nearPeer);
    }
  }

  @SuppressWarnings("unchecked")
  private static void verifyPatchedOtherPlayerHiddenState(
      Packet otherPacket, long expectedDisableWeapon, Map<Integer, Integer> expectedHidden) {
    NativeWireCodec.Decoded decoded = RoleOtherPlayerNativeCodec.decode(otherPacket.body());
    Map<String, Object> values = decoded.values();
    Object disableWeapon = values.get("DisableWeaponInVillage");
    check(
        disableWeapon instanceof Number n && n.longValue() == expectedDisableWeapon,
        "0x5EEB DisableWeaponInVillage expected=" + expectedDisableWeapon + " got=" + disableWeapon);
    Object rawHidden = values.get("HiddenEquipments");
    check(rawHidden instanceof List<?>, "0x5EEB HiddenEquipments must be a list");
    List<Map<String, Object>> hiddenList = (List<Map<String, Object>>) rawHidden;
    for (Map.Entry<Integer, Integer> expected : expectedHidden.entrySet()) {
      boolean matched =
          hiddenList.stream()
              .anyMatch(
                  row ->
                      row.get("Key") instanceof Number k
                          && k.intValue() == expected.getKey()
                          && row.get("Value") instanceof Number v
                          && v.intValue() == expected.getValue());
      check(
          matched,
          "0x5EEB HiddenEquipments must contain selector="
              + expected.getKey()
              + " value="
              + expected.getValue());
    }
  }

  private static Set<String> decodeEquipmentItemIds(Packet packet) {
    PacketReader reader = new PacketReader(packet.body());
    readWstr(reader); // PlayerId
    reader.u32(); // Serial
    check(
        reader.u16() == L015AppearanceBroadcastCodec.TAG_EQUIP_RENDER_INFO,
        "EquipRenderInfo tag");
    check(reader.u16() == L015AppearanceBroadcastCodec.TYPE_TAG_MAP, "EquipRenderInfo map tag");
    long count = reader.u32();
    Set<String> itemIds = new HashSet<>();
    for (int i = 0; i < count; i++) {
      check(reader.u16() == OpcodeHash.hash16("item_first_" + i), "item_first tag");
      check(reader.u16() == L015AppearanceBroadcastCodec.TYPE_TAG_PAIR, "pair tag");
      reader.u16(); // tab
      reader.u16(); // slot
      check(reader.u16() == OpcodeHash.hash16("item_second_" + i), "item_second tag");
      check(reader.u16() == L015AppearanceBroadcastCodec.TYPE_TAG_RENDER_ITEM, "RenderItem tag");
      String itemId = readWstr(reader);
      if (!itemId.isEmpty()) {
        itemIds.add(itemId);
        readWstr(reader); // OptionId
        reader.u32(); // EnhanceLevel
        reader.u32(); // Durability f32
        reader.u8(); // IsVisible
        reader.u8(); // IsBroken
        readWstr(reader); // GradeId
        readWstr(reader); // GivenName
        check(reader.u16() == L015AppearanceBroadcastCodec.TAG_CHANNEL_COLORS, "ChannelColors tag");
        check(reader.u16() == L015AppearanceBroadcastCodec.TYPE_TAG_ARRAY, "ChannelColors array");
        long colorCount = reader.u32();
        for (int c = 0; c < colorCount; c++) {
          reader.u32();
          reader.u32();
          reader.u32();
          reader.u32();
        }
        readWstr(reader); // PetInfoId
        reader.u32(); // PetExp
      }
    }
    return itemIds;
  }

  private static CharacterDao.Character seedHeroWithTimedWardrobe(GameContext ctx) throws Exception {
    var account = ctx.accounts().findOrCreate("l015_bc_acc", "pw");
    var hero = ctx.characters().create(account.id(), 0, "L015BroadcasterHero", 1);

    try (Connection conn = ctx.database().open();
        Statement st = conn.createStatement()) {
      st.execute(
          "INSERT OR IGNORE INTO ItemInfo(row_id, Id, Grade, Dyeable, EquipInfo_EquipPart,"
              + " EquipInfo_PetInfoId, EquipInfo_EquipmentSetInfo) VALUES"
              + "(99101, 'AV_PERM_HEAD', 'RARE', 'true', 'HEAD', '', ''),"
              + "(99102, 'AV_ACTIVE_TOP', 'RARE', 'true', 'TOP', '', ''),"
              + "(99103, 'AV_EXPIRED_BOTTOM', 'RARE', 'true', 'BOTTOM', '', ''),"
              + "(99104, 'AV_EXPIRED_WEAPON', 'EPIC', 'false', 'WEAPON', '', ''),"
              + "(99105, 'PET_EXPIRED_FOX', 'LEGEND', 'false', 'PET', 'PET_FOX_01', '')");

      st.execute(
          "INSERT INTO character_inventory(id, character_id, slot_key, slot_index, item_serial,"
              + " item_serial_hi, item_id, item_row_id, grade, durability, stack_count, equipped,"
              + " enhance_level, expire_time, tab) VALUES"
              + "(6001, " + hero.id() + ", 4, 0, 20001, 0, 'AV_PERM_HEAD', 99101, 'RARE', 100.0, 1, 1, 0, NULL, 4),"
              + "(6002, " + hero.id() + ", 4, 1, 20002, 0, 'AV_ACTIVE_TOP', 99102, 'RARE', 100.0, 1, 1, 0, '2030-01-01 00:00:00', 4),"
              + "(6003, " + hero.id() + ", 4, 2, 20003, 0, 'AV_EXPIRED_BOTTOM', 99103, 'RARE', 100.0, 1, 1, 0, '2025-01-01 00:00:00', 4),"
              + "(6004, " + hero.id() + ", 4, 3, 20004, 0, 'AV_EXPIRED_WEAPON', 99104, 'EPIC', 100.0, 1, 1, 0, '2026-01-01 00:00:00', 4),"
              + "(6005, " + hero.id() + ", 4, 4, 20005, 0, 'PET_EXPIRED_FOX', 99105, 'LEGEND', 100.0, 1, 1, 0, '2026-06-01 00:00:00', 4)");

      st.execute(
          "INSERT INTO p3_worn(character_id, tab, slot, instance, visible) VALUES"
              + "(" + hero.id() + ", 1, 1, 6001, 1),"
              + "(" + hero.id() + ", 1, 2, 6002, 1),"
              + "(" + hero.id() + ", 1, 3, 6003, 1),"
              + "(" + hero.id() + ", 2, 0, 6004, 1),"
              + "(" + hero.id() + ", 3, 0, 6005, 1)");

      // Stale p4_avatar_visibility mask that 0x78A0 must NOT mistakenly broadcast via 0x58AE
      st.execute(
          "INSERT INTO p4_avatar_visibility(character_id, tab, slot, visible) VALUES("
              + hero.id()
              + ", 1, 1, 0)");
    }
    return hero;
  }

  private static void seedStandaloneSchema(Database database) throws Exception {
    database.applySchema();
    try (Connection conn = database.open();
        Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE IF NOT EXISTS fatigue_rule(id INTEGER PRIMARY KEY,"
              + " base_max INTEGER NOT NULL DEFAULT 70, membership_max INTEGER NOT NULL DEFAULT 30,"
              + " reset_time TEXT NOT NULL DEFAULT '06:00')");
      st.execute("INSERT OR IGNORE INTO fatigue_rule VALUES(1, 70, 30, '06:00')");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_fatigue(character_id INTEGER PRIMARY KEY,"
              + " business_day TEXT DEFAULT '', base_spent INTEGER NOT NULL DEFAULT 0,"
              + " membership_spent INTEGER NOT NULL DEFAULT 0,"
              + " updated_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT,"
              + " character_id INTEGER NOT NULL, slot_key INTEGER NOT NULL,"
              + " slot_index INTEGER NOT NULL, item_serial INTEGER NOT NULL,"
              + " item_serial_hi INTEGER DEFAULT 0, item_id TEXT NOT NULL,"
              + " item_row_id INTEGER DEFAULT 0, grade TEXT DEFAULT 'LOW',"
              + " durability REAL DEFAULT 100, stack_count INTEGER DEFAULT 1,"
              + " equipped INTEGER DEFAULT 0, enhance_level INTEGER NOT NULL DEFAULT 0,"
              + " created_at TEXT DEFAULT CURRENT_TIMESTAMP, option_choice TEXT,"
              + " expire_time TEXT, tab INTEGER NOT NULL DEFAULT 0)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS p3_worn(character_id INTEGER NOT NULL, tab INTEGER NOT NULL,"
              + " slot INTEGER NOT NULL, instance INTEGER NOT NULL, visible INTEGER NOT NULL"
              + " DEFAULT 1, PRIMARY KEY(character_id, tab, slot))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS p4_avatar_visibility(character_id INTEGER NOT NULL,"
              + " tab INTEGER NOT NULL, slot INTEGER NOT NULL, visible INTEGER NOT NULL,"
              + " PRIMARY KEY(character_id, tab, slot))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS p4_hidden_equipment(character_id INTEGER NOT NULL,"
              + " selector INTEGER NOT NULL, hidden INTEGER NOT NULL,"
              + " PRIMARY KEY(character_id, selector))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS p3_dye(instance INTEGER NOT NULL, channel INTEGER NOT NULL,"
              + " color INTEGER NOT NULL, PRIMARY KEY(instance, channel))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS p3_status_revision(character_id INTEGER PRIMARY KEY,"
              + " revision INTEGER NOT NULL DEFAULT 0)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS account_vip(account_id INTEGER PRIMARY KEY,"
              + " vip_point INTEGER NOT NULL DEFAULT 0, membership_expire TEXT)");
      st.execute("ALTER TABLE game_character ADD COLUMN daily_time TEXT DEFAULT ''");
      st.execute("ALTER TABLE game_character ADD COLUMN revive_stone INTEGER DEFAULT 0");
      st.execute("ALTER TABLE game_character ADD COLUMN revive_stone_daily INTEGER DEFAULT 0");
      st.execute("ALTER TABLE game_character ADD COLUMN revive_stone_pccafe INTEGER DEFAULT 0");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_equipment(character_id INTEGER, slot TEXT,"
              + " equip_id INTEGER, instance_id INTEGER, source TEXT,"
              + " PRIMARY KEY(character_id, slot))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS equipment_slot_map(slot TEXT PRIMARY KEY, equip_tab TEXT,"
              + " tab_index INTEGER, slot_index INTEGER, inventory_tab TEXT, enabled INTEGER,"
              + " required_unlock TEXT)");
      st.execute(
          "INSERT OR IGNORE INTO equipment_slot_map VALUES"
              + "('MAIN_WEAPON','BASIC',0,0,'EQUIPMENT_TAB',1,NULL)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_quest_equip_unlock(character_id INTEGER,"
              + " equip_part TEXT, PRIMARY KEY(character_id, equip_part))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS equipment_level_status(level INTEGER, status_key TEXT,"
              + " factor REAL)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS item_status_by_level(level INTEGER PRIMARY KEY,"
              + " attack_power REAL)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS weapon_display_config(equip_id INTEGER PRIMARY KEY,"
              + " panel_attack_power REAL)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS equipment_instance_status(instance_id INTEGER, kind TEXT,"
              + " status_key TEXT, value REAL, source TEXT)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS item_detail(equip_id INTEGER PRIMARY KEY, item_def_id TEXT,"
              + " item_level INTEGER, grade TEXT, attack_power REAL, src_file TEXT)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS DefaultStatusData(row_id INTEGER PRIMARY KEY, Key TEXT,"
              + " StatusType TEXT, Range TEXT)");
      st.execute(
          "INSERT OR IGNORE INTO DefaultStatusData VALUES"
              + "(1,'MaxHp','Int64',''),(2,'MaxMp','Int',''),(3,'AttackPower','Float','')");
      st.execute(
          "CREATE TABLE IF NOT EXISTS vip_effect_status(vip_step TEXT, step_level INTEGER,"
              + " status_key TEXT, status_value REAL)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS vip_level_rule(level INTEGER PRIMARY KEY, min_point INTEGER,"
              + " tier TEXT, sub INTEGER)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS vip_scene_step_enum(tier TEXT PRIMARY KEY,"
              + " wire_value INTEGER)");
      st.execute(
          "INSERT OR IGNORE INTO vip_scene_step_enum VALUES('NONE', 0), ('', 0), ('BRONZE', 1)");
      st.execute("CREATE TABLE IF NOT EXISTS guild_rule(key TEXT PRIMARY KEY, value TEXT)");
      st.execute(
          "INSERT OR IGNORE INTO guild_rule VALUES"
              + "('novice_leave_level','99'),('novice_join_level','99')");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_novice_guild(character_id INTEGER PRIMARY KEY,"
              + " state TEXT DEFAULT 'NONE', left_at TEXT)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS game_guild(id INTEGER PRIMARY KEY AUTOINCREMENT,"
              + " name TEXT NOT NULL, level INTEGER NOT NULL DEFAULT 1)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS guild_member(character_id INTEGER PRIMARY KEY,"
              + " guild_id INTEGER, grade TEXT DEFAULT 'UNKNOWN')");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_quest_permanent_stat(character_id INTEGER,"
              + " status_key TEXT, value REAL)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS quest_title_definition(title_id TEXT PRIMARY KEY,"
              + " definition_xml TEXT NOT NULL)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_quest_title(oid INTEGER PRIMARY KEY AUTOINCREMENT,"
              + " character_id INTEGER NOT NULL, title_id TEXT NOT NULL, source_quest TEXT NOT NULL,"
              + " UNIQUE(character_id, title_id))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS p4_selected_title(character_id INTEGER NOT NULL,"
              + " slot INTEGER NOT NULL, oid INTEGER NOT NULL, PRIMARY KEY(character_id, slot))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_title_slot(character_id INTEGER, slot INTEGER,"
              + " title_id TEXT, PRIMARY KEY(character_id, slot))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_skill(character_id INTEGER NOT NULL,"
              + " skill_id TEXT NOT NULL, level INTEGER NOT NULL DEFAULT 1,"
              + " PRIMARY KEY(character_id, skill_id))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, Grade TEXT,"
              + " Dyeable TEXT, EquipInfo_EquipPart TEXT, EquipInfo_PetInfoId TEXT,"
              + " EquipInfo_EquipmentSetInfo TEXT, EquipInfo_EquipmentSetInfoId TEXT DEFAULT '',"
              + " EquipInfo_Status_key TEXT DEFAULT '', EquipInfo_Status_value TEXT DEFAULT '',"
              + " EquipInfo_BaseStatusId TEXT DEFAULT '', EquipInfo_MaxDurability REAL DEFAULT 100,"
              + " EquipInfo_EquipCategory TEXT DEFAULT '', EquipInfo_LimitLevel TEXT DEFAULT '1',"
              + " src_file TEXT DEFAULT '')");
      st.execute(
          "CREATE TABLE IF NOT EXISTS ClassInfo(row_id INTEGER PRIMARY KEY, Id TEXT,"
              + " ClassType INTEGER, ActionListId TEXT, StageDefaultActionId TEXT,"
              + " VillageDefaultActionId TEXT, DefaultCustomizing_SelectedSkinColorIndex INTEGER,"
              + " Scale TEXT, EquipCategories TEXT DEFAULT 'SWORD', BaseStatusId TEXT DEFAULT '')");
      st.execute(
          "INSERT OR IGNORE INTO ClassInfo(row_id, Id, ClassType, ActionListId,"
              + " StageDefaultActionId, VillageDefaultActionId,"
              + " DefaultCustomizing_SelectedSkinColorIndex, Scale, EquipCategories, BaseStatusId)"
              + " VALUES(1, 'WARRIOR', 1, 'ACT_WARRIOR', 'IDLE', 'V_IDLE', 0, '(1,1,1)',"
              + " 'SWORD', '')");
      st.execute("ALTER TABLE character_progress ADD COLUMN tutorial_end_at TEXT");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_progression(character_id INTEGER PRIMARY KEY,"
              + " skill_points INTEGER NOT NULL DEFAULT 0,"
              + " updated_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_tutorial_state(character_id INTEGER NOT NULL,"
              + " tutorial_id TEXT NOT NULL,"
              + " reported_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP,"
              + " PRIMARY KEY(character_id, tutorial_id))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS tutorial_progress_marker(tutorial_id TEXT PRIMARY KEY,"
              + " enabled INTEGER NOT NULL DEFAULT 1, source TEXT NOT NULL DEFAULT 'test')");
      st.execute(
          "CREATE TABLE IF NOT EXISTS ui_tutorial_notice_policy(tutorial_id TEXT PRIMARY KEY,"
              + " suppress_notice INTEGER NOT NULL DEFAULT 0,"
              + " source TEXT NOT NULL DEFAULT 'test')");
      st.execute(
          "CREATE TABLE IF NOT EXISTS Skill(row_id INTEGER PRIMARY KEY, Id TEXT,"
              + " OwnerClassType TEXT, UsableClassTypeList TEXT DEFAULT '',"
              + " SkillDetailInfo_MinLevelToLearn TEXT DEFAULT '1')");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_protocol_identity(character_id INTEGER PRIMARY KEY,"
              + " player_serial INTEGER, source TEXT)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_protocol_customizing(character_id INTEGER,"
              + " part_type TEXT, mesh_index INTEGER, color1_index INTEGER, color2_index INTEGER,"
              + " source TEXT, PRIMARY KEY(character_id, part_type))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_protocol_customizing_state(character_id INTEGER"
              + " PRIMARY KEY, skin_index INTEGER, source TEXT)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS role_protocol_default(scope TEXT, field_path TEXT,"
              + " value_type TEXT, value TEXT, PRIMARY KEY(scope, field_path))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_protocol_value(scope TEXT, character_id INTEGER,"
              + " field_path TEXT, value_type TEXT, value TEXT,"
              + " PRIMARY KEY(scope, character_id, field_path))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS role_protocol_equipment_group(tab_index INTEGER PRIMARY KEY,"
              + " slot_count INTEGER)");
      st.execute(
          "INSERT OR IGNORE INTO role_protocol_equipment_group VALUES"
              + "(0,22),(1,15),(2,15),(3,20)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS role_protocol_status_type(status_key TEXT PRIMARY KEY,"
              + " status_type TEXT)");
      st.execute(
          "INSERT OR IGNORE INTO role_protocol_status_type VALUES"
              + "('MaxHp','Int64'),('MaxMp','Int64'),('AttackPower','Float')");
      st.execute(
          "CREATE TABLE IF NOT EXISTS role_protocol_actor_status_default(status_key TEXT PRIMARY"
              + " KEY, status_type TEXT, value TEXT)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS class_actor_status_default(class_id TEXT, status_key TEXT,"
              + " status_type TEXT, value TEXT, PRIMARY KEY(class_id, status_key))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS equipment_slot_index(slot_name TEXT PRIMARY KEY,"
              + " slot_index INTEGER)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_inventory_expansion(character_id INTEGER PRIMARY"
              + " KEY, paid_expand_level INTEGER NOT NULL DEFAULT 0,"
              + " updated_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS InventoryExtendLevelInfo(ExpandLevel INTEGER,"
              + " SlotSize INTEGER, CashInventoryNumber INTEGER, src_file TEXT)");
      st.execute(
          "INSERT OR IGNORE INTO InventoryExtendLevelInfo VALUES(1, 48, 0, 'GeneralInfo_CN.xml')");
      st.execute("INSERT OR IGNORE INTO equipment_slot_index VALUES('MAIN_WEAPON', 0)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS quest_equip_part_enum("
              + "name TEXT PRIMARY KEY, wire_value INTEGER NOT NULL)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS inventory_tab_map("
              + "tab_value INTEGER PRIMARY KEY, scope TEXT NOT NULL, code TEXT NOT NULL)");
      st.execute(
          "INSERT OR IGNORE INTO inventory_tab_map VALUES"
              + "(0,'ROLE','EQUIPMENT_TAB'),(4,'AVATAR','AVATAR_TAB')");
      st.execute(
          "CREATE TABLE IF NOT EXISTS stage_combat_power_setting(key TEXT PRIMARY KEY, value REAL)");
      st.execute(
          "INSERT OR REPLACE INTO stage_combat_power_setting VALUES"
              + "('percent',100.0),('primary_step',20.0),('primary_linear',0.0005),"
              + "('primary_step_bonus',0.03),('attack_factor',1.0),('critical_BaseProbability',1.0),"
              + "('critical_DeltaPerValueDiff',1.0),('critical_Min',0.0),('critical_Max',6.0)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS stage_combat_power_critical_requirement("
              + "level INTEGER PRIMARY KEY, required_rating REAL)");
      st.execute(
          "INSERT OR REPLACE INTO stage_combat_power_critical_requirement VALUES(1, 100.0),(60, 1800.0)");
    }
  }

  private static Session makeSession(
      SessionManager manager,
      String id,
      int charId,
      int serial,
      Stage stage,
      boolean village,
      String currentStage,
      String sector,
      float[] pos) {
    EmbeddedChannel ch = new EmbeddedChannel();
    Session session = new Session(id, ch, stage);
    session.characterId(charId);
    session.playerSerial(serial);
    session.villageEntry(village);
    session.currentStage(currentStage);
    session.combatSector(sector);
    session.scenePosition(pos);
    manager.add(session);
    return session;
  }

  private static List<Packet> drainPackets(Session session) {
    EmbeddedChannel ch = (EmbeddedChannel) session.channel();
    List<Packet> out = new ArrayList<>();
    for (ByteBuf data = ch.readOutbound(); data != null; data = ch.readOutbound()) {
      try {
        int len = data.readUnsignedShortLE();
        data.readUnsignedShortLE();
        int op = data.readUnsignedShortLE();
        byte[] body = new byte[len - FrameCodec.HEADER_LEN];
        data.readBytes(body);
        out.add(new Packet(op, body));
      } finally {
        data.release();
      }
    }
    return out;
  }

  private static Packet equipmentVisibilityPacket(List<Map.Entry<Integer, Integer>> entries) {
    PacketWriter w = new PacketWriter();
    w.u32(0xCE8EC044L);
    w.u32(entries.size());
    for (Map.Entry<Integer, Integer> entry : entries) {
      w.u32(entry.getKey());
      w.u8(entry.getValue());
    }
    return nativePacket(0x78A0, w.toByteArray());
  }

  private static Packet avatarVisibilityPacket(Map<Integer, Map<Integer, Boolean>> tabs) {
    PacketWriter w = new PacketWriter();
    w.fieldTag("VisibleInfos").u16(52878).u32(tabs.size());
    int idx = 0;
    for (Map.Entry<Integer, Map<Integer, Boolean>> tabEntry : tabs.entrySet()) {
      w.u32(tabEntry.getKey());
      Map<Integer, Boolean> slots = tabEntry.getValue();
      w.fieldTag("item_second_" + idx).u16(52878).u32(slots.size());
      for (Map.Entry<Integer, Boolean> slotEntry : slots.entrySet()) {
        w.u32(slotEntry.getKey());
        w.u8(slotEntry.getValue() ? 1 : 0);
      }
      idx++;
    }
    return nativePacket(0x3F91, w.toByteArray());
  }

  private static Packet nativePacket(int opcode, byte[] payload) {
    byte[] body = new byte[payload.length + 3];
    System.arraycopy(payload, 0, body, 0, payload.length);
    int total = FrameCodec.HEADER_LEN + body.length;
    int stream = FrameCodec.HASH_NETSTREAM;
    int crc =
        crcStep(
            crcStep(
                crcStep(crcStep(crcStep(crcStep(0, total), total >>> 8), stream), stream >>> 8),
                opcode),
            opcode >>> 8);
    for (int i = 0; i < body.length - 2; i++) {
      crc = crcStep(crc, body[i]);
    }
    body[body.length - 2] = (byte) ((crc >>> 8) & 0xFF);
    body[body.length - 1] = (byte) (crc & 0xFF);
    return new Packet(opcode, body);
  }

  private static int[] crcTable() {
    int[] table = new int[256];
    for (int i = 0; i < 256; i++) {
      int v = i << 8;
      for (int b = 0; b < 8; b++) {
        v = ((v << 1) ^ ((v & 0x8000) != 0 ? 0x8005 : 0)) & 0xFFFF;
      }
      table[i] = v;
    }
    return table;
  }

  private static int crcStep(int v, int b) {
    return ((v << 8) & 0xFFFF) ^ CRC_TABLE[(v >>> 8) ^ (b & 0xFF)];
  }

  private static String readWstr(PacketReader reader) {
    int codeUnits = reader.u16();
    check(codeUnits >= 1, "wstring codeUnits >= 1");
    byte[] bytes = reader.bytes(codeUnits * 2);
    return new String(bytes, 0, (codeUnits - 1) * 2, StandardCharsets.UTF_16LE);
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("Assertion failed: " + message);
    }
    assertions++;
  }

  private static void closeSessions(Session... sessions) {
    for (Session s : sessions) {
      if (s != null && s.channel() instanceof EmbeddedChannel ch) {
        ch.finishAndReleaseAll();
      }
    }
  }

  private static void restoreProp(String key, String value) {
    if (value == null) {
      System.clearProperty(key);
    } else {
      System.setProperty(key, value);
    }
  }

  private static void deleteTree(Path root) throws IOException {
    if (root == null || !Files.exists(root)) {
      return;
    }
    try (Stream<Path> walk = Files.walk(root)) {
      walk.sorted(Comparator.reverseOrder())
          .forEach(
              p -> {
                try {
                  Files.deleteIfExists(p);
                } catch (IOException ignored) {
                  // best-effort temp cleanup
                }
              });
    }
  }
}
