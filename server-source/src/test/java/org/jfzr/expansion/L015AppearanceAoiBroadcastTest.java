// 【模块职责】校验 L015 0x58AE/0xA68F 编码器字节契约、安全 AOI 隔离过滤与端到端协调广播。
// 【上游入口与下游输出】独立运行于临时 SQLite 与内嵌 Netty 通道，断言字节往返、跨场景阻断与异常隔离。
// 【线程模型与不变量】单线程隔离测试，不修改外部资源与既有数据库，退出前清理临时目录与通道。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更 L015 编解码、过滤或协调器后必须全量通过本测试。

package org.jfzr.expansion;

import io.netty.buffer.ByteBuf;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPromise;
import io.netty.channel.embedded.EmbeddedChannel;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.expansion.l015.L015AppearanceBroadcastCodec;
import org.jfzr.expansion.l015.L015AppearanceBroadcastCodec.RenderItem;
import org.jfzr.expansion.l015.L015AppearanceBroadcastCodec.RgbaColor;
import org.jfzr.expansion.l015.L015AppearanceBroadcastCoordinator_PR1028;
import org.jfzr.expansion.l015.L015SafeAoiNeighborFilter;
import org.jfzr.game.GameContext;
import org.jfzr.net.aoi.SpatialAoiGrid;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.RoleBusinessFrames;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.session.Stage;

public final class L015AppearanceAoiBroadcastTest {
  private static int assertions;

  private L015AppearanceAoiBroadcastTest() {}

  public static void main(String[] args) throws Exception {
    verifyVisibleAvatarCodecRoundTrip();
    verifyEquipmentCodecRoundTrip();
    verifyResolveColorsChannelCap();
    verifySafeAoiNeighborFilterIsolation();
    verifyEndToEndCoordination();
    System.out.println(
        "{\"test\":\"L015AppearanceAoiBroadcastTest\",\"assertions\":"
            + assertions
            + ",\"status\":\"PASS\"}");
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("Assertion failed: " + message);
    }
    assertions++;
  }

  private static String readWstr(PacketReader reader) {
    int codeUnits = reader.u16();
    check(codeUnits >= 1, "wstring codeUnits >= 1");
    byte[] bytes = reader.bytes(codeUnits * 2);
    check(
        bytes[bytes.length - 2] == 0 && bytes[bytes.length - 1] == 0,
        "wstring must end with UTF-16LE NUL");
    return new String(bytes, 0, (codeUnits - 1) * 2, StandardCharsets.UTF_16LE);
  }

  private static float readF32(PacketReader reader) {
    return Float.intBitsToFloat((int) reader.u32());
  }

  private static void verifyVisibleAvatarCodecRoundTrip() {
    check(
        L015AppearanceBroadcastCodec.OPCODE_SET_OTHER_PLAYER_VISIBLE_AVATAR == 22702,
        "0x58AE == 22702");
    check(
        L015AppearanceBroadcastCodec.TAG_VISIBLE_INFOS == 28083,
        "hash16(VisibleInfos) == 28083");

    Map<Integer, Map<Integer, Boolean>> input = new LinkedHashMap<>();
    input.put(1, Map.of(1, false, 4, true));
    input.put(2, Map.of(0, true));

    Packet packet =
        L015AppearanceBroadcastCodec.encodeSetOtherPlayerVisibleAvatarMap("HeroAlpha", 9001, input);
    check(packet.opcode() == 22702, "packet opcode must be 22702");

    PacketReader reader = new PacketReader(packet.body());
    check("HeroAlpha".equals(readWstr(reader)), "PlayerId round-trip");
    check((int) reader.u32() == 9001, "Serial round-trip");
    check(reader.u16() == 28083, "VisibleInfos field tag == 28083");
    check(reader.u16() == 52878, "VisibleInfos map type tag == 52878");
    check(reader.u32() == 2L, "VisibleInfos outer count == 2");

    // Tab 1
    check((int) reader.u32() == 1, "tab 1 key");
    check(reader.u16() == OpcodeHash.hash16("item_second_0"), "item_second_0 tag");
    check(reader.u16() == 52878, "inner map tag == 52878");
    check(reader.u32() == 2L, "tab 1 slot count == 2");
    check((int) reader.u32() == 1 && reader.u8() == 0, "tab 1 slot 1 hidden");
    check((int) reader.u32() == 4 && reader.u8() == 1, "tab 1 slot 4 visible");

    // Tab 2
    check((int) reader.u32() == 2, "tab 2 key");
    check(reader.u16() == OpcodeHash.hash16("item_second_1"), "item_second_1 tag");
    check(reader.u16() == 52878, "inner map tag == 52878");
    check(reader.u32() == 1L, "tab 2 slot count == 1");
    check((int) reader.u32() == 0 && reader.u8() == 1, "tab 2 slot 0 visible");
    check(reader.remaining() == 0, "0x58AE must have zero trailing bytes");
  }

  private static void verifyEquipmentCodecRoundTrip() {
    check(
        L015AppearanceBroadcastCodec.OPCODE_SET_OTHER_PLAYER_EQUIPMENT == 42639,
        "0xA68F == 42639");
    check(
        L015AppearanceBroadcastCodec.TAG_EQUIP_RENDER_INFO == 17592,
        "hash16(EquipRenderInfo) == 17592");
    check(
        L015AppearanceBroadcastCodec.TAG_SUB_AVATAR_SLOTS == 24827,
        "hash16(SubAvatarSlots) == 24827");
    check(
        L015AppearanceBroadcastCodec.TAG_AVATAR_SET_VISUAL_EFFECT_INFOS == 33066,
        "hash16(AvatarSetVisualEffectInfos) == 33066");

    RenderItem weapon =
        new RenderItem(
            0, 0, "WP_BLADE_01", "", 12, 95.5f, true, false, "LEGEND", "", List.of(), "", 0);
    RenderItem dyedAvatar =
        new RenderItem(
            1,
            1,
            "AV_HEAD_01",
            "",
            0,
            100.0f,
            false,
            false,
            "RARE",
            "",
            List.of(new RgbaColor(0.25f, 0.5f, 0.75f, 1.0f), new RgbaColor(1.0f, 0.0f, 0.5f, 1.0f)),
            "",
            0);

    Packet packet =
        L015AppearanceBroadcastCodec.encodeSetOtherPlayerEquipment(
            "HeroBeta", 7777, List.of(weapon, dyedAvatar), Map.of(1, List.of(2, 5)), List.of());
    check(packet.opcode() == 42639, "packet opcode must be 42639");

    PacketReader reader = new PacketReader(packet.body());
    check("HeroBeta".equals(readWstr(reader)), "0xA68F PlayerId");
    check((int) reader.u32() == 7777, "0xA68F Serial");

    // EquipRenderInfo
    check(reader.u16() == 17592, "EquipRenderInfo tag == 17592");
    check(reader.u16() == 52878, "EquipRenderInfo map tag == 52878");
    check(reader.u32() == 2L, "EquipRenderInfo size == 2");

    // Entry 0: weapon
    check(reader.u16() == OpcodeHash.hash16("item_first_0"), "item_first_0");
    check(reader.u16() == OpcodeHash.hash16("pair"), "pair type tag");
    check(reader.u16() == 0 && reader.u16() == 0, "weapon tab=0 slot=0");
    check(reader.u16() == OpcodeHash.hash16("item_second_0"), "item_second_0");
    check(reader.u16() == OpcodeHash.hash16("Apple::RenderItem"), "RenderItem type tag");
    check("WP_BLADE_01".equals(readWstr(reader)), "weapon ItemId");
    check("".equals(readWstr(reader)), "weapon OptionId");
    check((int) reader.u32() == 12, "weapon EnhanceLevel");
    check(Float.compare(readF32(reader), 95.5f) == 0, "weapon Durability");
    check(reader.u8() == 1 && reader.u8() == 0, "weapon IsVisible=1 IsBroken=0");
    check("LEGEND".equals(readWstr(reader)), "weapon GradeId");
    check("".equals(readWstr(reader)), "weapon GivenName");
    check(reader.u16() == OpcodeHash.hash16("ChannelColors"), "weapon ChannelColors tag");
    check(reader.u16() == 14652, "weapon ChannelColors array tag == 14652");
    check(reader.u32() == 0L, "weapon ChannelColors count == 0");
    check("".equals(readWstr(reader)), "weapon PetInfoId");
    check((int) reader.u32() == 0, "weapon PetExp");

    // Entry 1: dyed avatar
    check(reader.u16() == OpcodeHash.hash16("item_first_1"), "item_first_1");
    check(reader.u16() == OpcodeHash.hash16("pair"), "pair type tag");
    check(reader.u16() == 1 && reader.u16() == 1, "avatar tab=1 slot=1");
    check(reader.u16() == OpcodeHash.hash16("item_second_1"), "item_second_1");
    check(reader.u16() == OpcodeHash.hash16("Apple::RenderItem"), "RenderItem type tag");
    check("AV_HEAD_01".equals(readWstr(reader)), "avatar ItemId");
    check("".equals(readWstr(reader)), "avatar OptionId");
    check((int) reader.u32() == 0, "avatar EnhanceLevel");
    check(Float.compare(readF32(reader), 100.0f) == 0, "avatar Durability");
    check(reader.u8() == 0 && reader.u8() == 0, "avatar IsVisible=0 IsBroken=0");
    check("RARE".equals(readWstr(reader)), "avatar GradeId");
    check("".equals(readWstr(reader)), "avatar GivenName");
    check(reader.u16() == OpcodeHash.hash16("ChannelColors"), "avatar ChannelColors tag");
    check(reader.u16() == 14652, "avatar ChannelColors array tag == 14652");
    check(reader.u32() == 2L, "avatar ChannelColors count == 2");
    check(Float.compare(readF32(reader), 0.25f) == 0, "c0.r");
    check(Float.compare(readF32(reader), 0.5f) == 0, "c0.g");
    check(Float.compare(readF32(reader), 0.75f) == 0, "c0.b");
    check(Float.compare(readF32(reader), 1.0f) == 0, "c0.a");
    check(Float.compare(readF32(reader), 1.0f) == 0, "c1.r");
    check(Float.compare(readF32(reader), 0.0f) == 0, "c1.g");
    check(Float.compare(readF32(reader), 0.5f) == 0, "c1.b");
    check(Float.compare(readF32(reader), 1.0f) == 0, "c1.a");
    check("".equals(readWstr(reader)), "avatar PetInfoId");
    check((int) reader.u32() == 0, "avatar PetExp");

    // SubAvatarSlots
    check(reader.u16() == 24827, "SubAvatarSlots tag == 24827");
    check(reader.u16() == 52878, "SubAvatarSlots map tag == 52878");
    check(reader.u32() == 1L, "SubAvatarSlots size == 1");
    check((int) reader.u32() == 1, "SubAvatarSlots key == 1");
    check(reader.u16() == OpcodeHash.hash16("item_second_0"), "SubAvatarSlots item_second_0");
    check(reader.u16() == 14652, "SubAvatarSlots value array tag == 14652");
    check(reader.u32() == 2L, "SubAvatarSlots value count == 2");
    check((int) reader.u32() == 2 && (int) reader.u32() == 5, "SubAvatarSlots elements");

    // AvatarSetVisualEffectInfos
    check(reader.u16() == 33066, "AvatarSetVisualEffectInfos tag == 33066");
    check(reader.u16() == 14652, "AvatarSetVisualEffectInfos array tag == 14652");
    check(reader.u32() == 0L, "AvatarSetVisualEffectInfos count == 0");
    check(reader.remaining() == 0, "0xA68F must have zero trailing bytes");
  }

  private static void verifyResolveColorsChannelCap() {
    Map<Integer, List<Float>> palette =
        Map.of(
            0, List.of(1.0f, 1.0f, 1.0f, 1.0f),
            1, List.of(0.25f, 0.5f, 0.75f, 1.0f),
            2, List.of(1.0f, 0.0f, 0.5f, 1.0f));

    List<RgbaColor> normal =
        L015AppearanceBroadcastCodec.resolveColors(palette, Map.of(0, 1, 2, 2));
    check(normal.size() == 3, "normal channels 0..2 produce 3 entries");
    check(Float.compare(normal.get(0).r(), 0.25f) == 0, "normal channel 0 color");
    check(Float.compare(normal.get(1).r(), 1.0f) == 0, "normal channel 1 default color");
    check(Float.compare(normal.get(2).b(), 0.5f) == 0, "normal channel 2 color");

    List<RgbaColor> hugeOnly =
        L015AppearanceBroadcastCodec.resolveColors(palette, Map.of(100000, 1, -1, 2));
    check(hugeOnly.isEmpty(), "out-of-range channel 100000 and negative channel -1 return empty");
    check(
        hugeOnly.size() <= L015AppearanceBroadcastCodec.MAX_DYE_CHANNELS,
        "huge channel result never exceeds MAX_DYE_CHANNELS");

    List<RgbaColor> mixed =
        L015AppearanceBroadcastCodec.resolveColors(
            palette, Map.of(-3, 2, 0, 1, 100000, 2, L015AppearanceBroadcastCodec.MAX_DYE_CHANNELS, 2));
    check(mixed.size() == 1, "mixed valid and out-of-range channels keep only valid range");
    check(Float.compare(mixed.get(0).r(), 0.25f) == 0, "valid channel 0 preserved");

    List<RgbaColor> atBoundary =
        L015AppearanceBroadcastCodec.resolveColors(
            palette, Map.of(L015AppearanceBroadcastCodec.MAX_DYE_CHANNELS - 1, 2));
    check(
        atBoundary.size() == L015AppearanceBroadcastCodec.MAX_DYE_CHANNELS,
        "max valid channel index allocates exactly MAX_DYE_CHANNELS entries");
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

  private static void verifySafeAoiNeighborFilterIsolation() {
    SessionManager manager = new SessionManager();
    SpatialAoiGrid.Scenes scenes = new SpatialAoiGrid.Scenes();

    Session actor =
        makeSession(
            manager, "actor", 101, 11, Stage.GAME, true, "Town_A", "Sec_1", new float[] {0, 0, 0});
    Session nearPeer =
        makeSession(
            manager, "near", 102, 12, Stage.GAME, true, "Town_A", "Sec_1", new float[] {100, 0, 0});
    Session farPeer =
        makeSession(
            manager, "far", 103, 13, Stage.GAME, true, "Town_A", "Sec_1", new float[] {600, 0, 0});
    Session diffStage =
        makeSession(
            manager,
            "stageB",
            104,
            14,
            Stage.GAME,
            true,
            "Town_B",
            "Sec_1",
            new float[] {10, 0, 0});
    Session diffSector =
        makeSession(
            manager,
            "sec2",
            105,
            15,
            Stage.GAME,
            true,
            "Town_A",
            "Sec_2",
            new float[] {10, 0, 0});
    Session unpositioned =
        makeSession(manager, "nopos", 106, 16, Stage.GAME, true, "Town_A", "Sec_1", null);
    Session closedPeer =
        makeSession(
            manager,
            "closed",
            107,
            17,
            Stage.GAME,
            true,
            "Town_A",
            "Sec_1",
            new float[] {20, 0, 0});

    try {
      scenes.update(actor);
      scenes.update(nearPeer);
      scenes.update(farPeer);
      scenes.update(diffStage);
      scenes.update(diffSector);
      scenes.update(unpositioned);
      scenes.update(closedPeer);
      closedPeer.channel().close();

      List<Session> neighbors = L015SafeAoiNeighborFilter.findNeighbors(scenes, actor, manager);
      check(
          neighbors.size() == 1 && neighbors.contains(nearPeer),
          "only active same-stage same-sector nearby peer should be returned");
      check(!neighbors.contains(actor), "actor must never be in its own neighbors");
      check(!neighbors.contains(farPeer), "far peer > 3x3 cells excluded");
      check(!neighbors.contains(diffStage), "different currentStage excluded");
      check(!neighbors.contains(diffSector), "different combatSector excluded");
      check(!neighbors.contains(unpositioned), "unpositioned peer excluded");
      check(!neighbors.contains(closedPeer), "closed channel excluded");

      // Prove pre-guard blocks SpatialAoiGrid.Scenes.candidates full-server fallback when non-village
      actor.villageEntry(false);
      check(
          scenes.candidates(actor, manager).size() > 1,
          "raw SpatialAoiGrid.candidates falls back to Stage.GAME sessions");
      check(
          L015SafeAoiNeighborFilter.findNeighbors(scenes, actor, manager).isEmpty(),
          "non-village actor must return empty list and never fallback");

      // Prove pre-guard blocks fallback when scenePosition is null
      actor.villageEntry(true);
      actor.scenePosition(null);
      check(
          scenes.candidates(actor, manager).size() > 1,
          "raw SpatialAoiGrid.candidates falls back when scenePosition is null");
      check(
          L015SafeAoiNeighborFilter.findNeighbors(scenes, actor, manager).isEmpty(),
          "null scenePosition actor must return empty list and never fallback");

      // Prove pre-guard blocks blank currentStage
      actor.scenePosition(new float[] {0, 0, 0});
      actor.currentStage("   ");
      check(
          L015SafeAoiNeighborFilter.findNeighbors(scenes, actor, manager).isEmpty(),
          "blank currentStage actor must return empty list");
    } finally {
      closeSessions(actor, nearPeer, farPeer, diffStage, diffSector, unpositioned, closedPeer);
    }
  }

  private static void verifyEndToEndCoordination() throws Exception {
    Path tmpDir = Files.createTempDirectory("jfzr-l015-aoi-");
    String prevDb = System.getProperty("jfzr.db.path");
    String prevRes = System.getProperty("jfzr.resource.root");
    String prevResCamel = System.getProperty("jfzr.resourceRoot");
    String prevFrameMode = System.getProperty("jfzr.frame.mode");
    try {
      Path dbPath = tmpDir.resolve("l015_test.db");
      Path resourceRoot = Path.of("resource-minimal").toAbsolutePath().normalize();
      if (!Files.isDirectory(resourceRoot)) {
        resourceRoot = Path.of("/app/kritika_zero/resource-minimal");
      }
      System.setProperty("jfzr.db.path", dbPath.toString());
      System.setProperty("jfzr.resource.root", resourceRoot.toString());
      System.setProperty("jfzr.resourceRoot", resourceRoot.toString());
      System.setProperty("jfzr.frame.mode", "framed");

      ServerConfig config = ServerConfig.load();
      try (var database = new org.jfzr.data.Database(config.databasePath(), config.soloBalance())) {
        seedStandaloneSchema(database, resourceRoot.toString());
        var view = org.jfzr.protocol.WaveSpawner.prepareResourceRoot(resourceRoot.toString());
        var ctor =
            GameContext.class.getDeclaredConstructor(
                ServerConfig.class,
                org.jfzr.data.Database.class,
                org.jfzr.protocol.WaveSpawner.View.class);
        ctor.setAccessible(true);
        try (GameContext ctx = ctor.newInstance(config, database, view)) {
          CharacterDao.Character hero = seedHeroWithWardrobe(ctx);
          runCoordinationScenarios(ctx, hero);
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

  private static void seedStandaloneSchema(org.jfzr.data.Database database, String resourceRoot)
      throws Exception {
    database.applySchema();
    try (Connection conn = database.open();
        Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE IF NOT EXISTS fatigue_rule(id INTEGER PRIMARY KEY,"
              + " base_max INTEGER NOT NULL DEFAULT 70,"
              + " membership_max INTEGER NOT NULL DEFAULT 30,"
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
          "CREATE TABLE IF NOT EXISTS guild_rule(key TEXT PRIMARY KEY, value TEXT)");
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
    }
  }

  private static CharacterDao.Character seedHeroWithWardrobe(GameContext ctx) throws Exception {
    var account = ctx.accounts().findOrCreate("l015_acc", "pw");
    var hero = ctx.characters().create(account.id(), 0, "L015Hero", 1);

    try (Connection conn = ctx.database().open();
        Statement st = conn.createStatement()) {
      st.execute(
          "INSERT OR IGNORE INTO ItemInfo(row_id, Id, Grade, Dyeable, EquipInfo_EquipPart,"
              + " EquipInfo_PetInfoId, EquipInfo_EquipmentSetInfo)"
              + " VALUES(99001, 'AV_TEST_HEAD_01', 'RARE', 'true', 'HEAD', '', '')");
      st.execute(
          "INSERT INTO character_inventory(id, character_id, slot_key, slot_index, item_serial,"
              + " item_serial_hi, item_id, item_row_id, grade, durability, stack_count, equipped,"
              + " enhance_level, tab) VALUES(5001, "
              + hero.id()
              + ", 4, 0, 12345, 0, 'AV_TEST_HEAD_01', 99001, 'RARE', 100.0, 1, 1, 3, 4)");
      st.execute(
          "INSERT INTO p3_worn(character_id, tab, slot, instance, visible)"
              + " VALUES("
              + hero.id()
              + ", 1, 1, 5001, 1)");
      st.execute(
          "INSERT INTO p4_avatar_visibility(character_id, tab, slot, visible)"
              + " VALUES("
              + hero.id()
              + ", 1, 1, 0)");
      st.execute("INSERT INTO p3_dye(instance, channel, color) VALUES(5001, 0, 1)");
    }
    return hero;
  }

  private static void runCoordinationScenarios(GameContext ctx, CharacterDao.Character hero) {
    SpatialAoiGrid.Scenes scenes = new SpatialAoiGrid.Scenes();
    Session actor =
        makeSession(
            ctx.sessions(),
            "e2e-actor",
            Math.toIntExact(hero.id()),
            777,
            Stage.GAME,
            true,
            "Village_Main",
            "Plaza_1",
            new float[] {0f, 0f, 0f});
    actor.account("l015_acc");
    actor.accountId(hero.accountId());
    actor.sceneIdentity(
        new RoleBusinessFrames.Scene(
            777, 1, 1, "PLAYER", 0f, 0f, 0f, 0f, 0f, 1f, 1f, 1f, 1f, 1, true, true));

    Session nearPeer =
        makeSession(
            ctx.sessions(),
            "e2e-near",
            2002,
            778,
            Stage.GAME,
            true,
            "Village_Main",
            "Plaza_1",
            new float[] {100f, 0f, 0f});
    Session farPeer =
        makeSession(
            ctx.sessions(),
            "e2e-far",
            2003,
            779,
            Stage.GAME,
            true,
            "Village_Main",
            "Plaza_1",
            new float[] {600f, 0f, 0f});
    Session otherStagePeer =
        makeSession(
            ctx.sessions(),
            "e2e-stage2",
            2004,
            780,
            Stage.GAME,
            true,
            "Village_Other",
            "Plaza_1",
            new float[] {10f, 0f, 0f});
    Session otherSectorPeer =
        makeSession(
            ctx.sessions(),
            "e2e-sec2",
            2005,
            781,
            Stage.GAME,
            true,
            "Village_Main",
            "Plaza_2",
            new float[] {10f, 0f, 0f});

    try {
      scenes.update(actor);
      scenes.update(nearPeer);
      scenes.update(farPeer);
      scenes.update(otherStagePeer);
      scenes.update(otherSectorPeer);

      // 1) 0x3F91 visibility broadcast
      int visCount = L015AppearanceBroadcastCoordinator_PR1028.broadcastVisibility(ctx, scenes, actor);
      check(visCount == 1, "broadcastVisibility should deliver to 1 nearby peer");

      List<Packet> actorVisFrames = drainPackets(actor);
      List<Packet> nearVisFrames = drainPackets(nearPeer);
      check(actorVisFrames.isEmpty(), "actor must not receive its own 0x58AE");
      check(nearVisFrames.size() == 1, "nearPeer must receive 1 0x58AE");
      check(nearVisFrames.get(0).opcode() == 22702, "nearPeer frame opcode == 0x58AE");
      PacketReader visReader = new PacketReader(nearVisFrames.get(0).body());
      check("L015Hero".equals(readWstr(visReader)), "0x58AE PlayerId == L015Hero");
      check((int) visReader.u32() == 777, "0x58AE Serial must use actorSerial 777");
      check(drainPackets(farPeer).isEmpty(), "farPeer gets 0 visibility packets");
      check(drainPackets(otherStagePeer).isEmpty(), "otherStagePeer gets 0 visibility packets");
      check(drainPackets(otherSectorPeer).isEmpty(), "otherSectorPeer gets 0 visibility packets");

      // 2) 0xB566 dye / equipment broadcast
      int eqCount = L015AppearanceBroadcastCoordinator_PR1028.broadcastEquipment(ctx, scenes, actor);
      check(eqCount == 1, "broadcastEquipment should deliver to 1 nearby peer");

      check(drainPackets(actor).isEmpty(), "actor must not receive its own 0xA68F");
      List<Packet> nearEqFrames = drainPackets(nearPeer);
      check(nearEqFrames.size() == 1, "nearPeer must receive 1 0xA68F");
      check(nearEqFrames.get(0).opcode() == 42639, "nearPeer frame opcode == 0xA68F");
      verifyReceivedEquipmentFrame(nearEqFrames.get(0), "L015Hero", 777, "AV_TEST_HEAD_01");
      check(drainPackets(farPeer).isEmpty(), "farPeer gets 0 equipment packets");
      check(drainPackets(otherStagePeer).isEmpty(), "otherStagePeer gets 0 equipment packets");
      check(drainPackets(otherSectorPeer).isEmpty(), "otherSectorPeer gets 0 equipment packets");

      // 3) 0x951F quick-slot equip: self WearSync.publish + neighbor 0xA68F
      int quickCount = L015AppearanceBroadcastCoordinator_PR1028.onQuickSlotEquipped(ctx, scenes, actor);
      check(quickCount == 1, "onQuickSlotEquipped should notify 1 nearby peer");

      List<Packet> actorQuickFrames = drainPackets(actor);
      List<Integer> actorOpcodes = actorQuickFrames.stream().map(Packet::opcode).toList();
      check(actorOpcodes.contains(56648), "actor receives WearSync 56648");
      check(actorOpcodes.contains(48117), "actor receives WearSync 48117");
      check(actorOpcodes.contains(16326), "actor receives WearSync 16326");
      check(!actorOpcodes.contains(42639), "actor must NOT receive its own 0xA68F");

      List<Packet> nearQuickFrames = drainPackets(nearPeer);
      check(nearQuickFrames.size() == 1 && nearQuickFrames.get(0).opcode() == 42639,
          "nearPeer receives only 0xA68F on quick-slot equip");
      check(drainPackets(farPeer).isEmpty(), "farPeer gets 0 quick-slot packets");

      // 4) Peer-write exception isolation: throwing peer must not block healthy peer delivery
      Session faultyPeer =
          makeSession(
              ctx.sessions(),
              "e2e-faulty",
              2006,
              782,
              Stage.GAME,
              true,
              "Village_Main",
              "Plaza_1",
              new float[] {50f, 0f, 0f});
      ((EmbeddedChannel) faultyPeer.channel())
          .pipeline()
          .addFirst(
              new ChannelOutboundHandlerAdapter() {
                @Override
                public void write(
                    ChannelHandlerContext chCtx, Object msg, ChannelPromise promise) {
                  throw new IllegalStateException("simulated peer write failure");
                }
              });
      scenes.update(faultyPeer);
      try {
        int isolatedCount =
            L015AppearanceBroadcastCoordinator_PR1028.broadcastVisibility(ctx, scenes, actor);
        check(isolatedCount >= 1, "broadcastVisibility completes when a peer pipeline throws");
        check(drainPackets(faultyPeer).isEmpty(), "faulty peer receives 0 outbound frames");
        List<Packet> healthyFrames = drainPackets(nearPeer);
        check(
            healthyFrames.size() == 1 && healthyFrames.get(0).opcode() == 22702,
            "healthy nearPeer still receives 0x58AE despite faulty peer exception");
      } finally {
        scenes.forget(faultyPeer);
        closeSessions(faultyPeer);
      }

      // 5) Non-village guard: zero broadcast
      actor.villageEntry(false);
      check(
          L015AppearanceBroadcastCoordinator_PR1028.broadcastVisibility(ctx, scenes, actor) == 0,
          "non-village actor broadcasts 0 visibility frames");
      check(
          L015AppearanceBroadcastCoordinator_PR1028.broadcastEquipment(ctx, scenes, actor) == 0,
          "non-village actor broadcasts 0 equipment frames");
      check(drainPackets(nearPeer).isEmpty(), "nearPeer gets 0 packets when actor left village");
    } finally {
      closeSessions(actor, nearPeer, farPeer, otherStagePeer, otherSectorPeer);
    }
  }

  private static void verifyReceivedEquipmentFrame(
      Packet packet, String expectedPlayer, int expectedSerial, String expectedAvatarItem) {
    PacketReader reader = new PacketReader(packet.body());
    check(expectedPlayer.equals(readWstr(reader)), "0xA68F PlayerId matches");
    check((int) reader.u32() == expectedSerial, "0xA68F Serial matches actorSerial");
    check(reader.u16() == 17592 && reader.u16() == 52878, "EquipRenderInfo header");
    int count = (int) reader.u32();
    check(count >= 1, "EquipRenderInfo contains at least the worn avatar");

    boolean foundAvatar = false;
    for (int i = 0; i < count; i++) {
      check(reader.u16() == OpcodeHash.hash16("item_first_" + i), "item_first_" + i);
      check(reader.u16() == OpcodeHash.hash16("pair"), "pair tag");
      int tab = reader.u16();
      int slot = reader.u16();
      check(reader.u16() == OpcodeHash.hash16("item_second_" + i), "item_second_" + i);
      check(reader.u16() == OpcodeHash.hash16("Apple::RenderItem"), "RenderItem tag");
      String itemId = readWstr(reader);
      if (!itemId.isEmpty()) {
        readWstr(reader); // OptionId
        int enhance = (int) reader.u32();
        readF32(reader); // Durability
        int visible = reader.u8();
        reader.u8(); // IsBroken
        readWstr(reader); // GradeId
        readWstr(reader); // GivenName
        check(reader.u16() == OpcodeHash.hash16("ChannelColors"), "ChannelColors tag");
        check(reader.u16() == 14652, "ChannelColors array tag");
        int colorCount = (int) reader.u32();
        for (int c = 0; c < colorCount; c++) {
          readF32(reader);
          readF32(reader);
          readF32(reader);
          readF32(reader);
        }
        readWstr(reader); // PetInfoId
        reader.u32(); // PetExp
        if (tab == 1 && slot == 1 && expectedAvatarItem.equals(itemId)) {
          foundAvatar = true;
          check(enhance == 3, "avatar enhance level == 3");
          check(visible == 0, "avatar visibility reflects p4_avatar_visibility=0");
          check(colorCount == 1, "avatar dye channel color count == 1");
        }
      }
    }
    check(foundAvatar, "dyed avatar item must be present in 0xA68F EquipRenderInfo");
    check(reader.u16() == 24827 && reader.u16() == 52878, "SubAvatarSlots header");
    check(reader.u32() == 0L, "SubAvatarSlots empty");
    check(reader.u16() == 33066 && reader.u16() == 14652, "AvatarSetVisualEffectInfos header");
    check(reader.u32() == 0L, "AvatarSetVisualEffectInfos empty");
    check(reader.remaining() == 0, "0xA68F frame has 0 trailing bytes");
  }

  private static List<Packet> drainPackets(Session session) {
    EmbeddedChannel channel = (EmbeddedChannel) session.channel();
    channel.runPendingTasks();
    List<Packet> packets = new ArrayList<>();
    Object msg;
    while ((msg = channel.readOutbound()) != null) {
      if (msg instanceof ByteBuf buf) {
        try {
          byte[] raw = new byte[buf.readableBytes()];
          buf.readBytes(raw);
          int offset = 0;
          while (offset + FrameCodec.HEADER_LEN <= raw.length) {
            int totalLen = (raw[offset] & 0xFF) | ((raw[offset + 1] & 0xFF) << 8);
            int opcode = (raw[offset + 4] & 0xFF) | ((raw[offset + 5] & 0xFF) << 8);
            byte[] body = new byte[totalLen - FrameCodec.HEADER_LEN];
            System.arraycopy(raw, offset + FrameCodec.HEADER_LEN, body, 0, body.length);
            packets.add(new Packet(opcode, body));
            offset += totalLen;
          }
        } finally {
          buf.release();
        }
      }
    }
    return packets;
  }

  private static void closeSessions(Session... sessions) {
    for (Session session : sessions) {
      if (session != null && session.channel() instanceof EmbeddedChannel embedded) {
        embedded.finishAndReleaseAll();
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
    if (!Files.exists(root)) {
      return;
    }
    try (Stream<Path> walk = Files.walk(root)) {
      walk.sorted(Comparator.reverseOrder()).forEach(path -> {
        try {
          Files.deleteIfExists(path);
        } catch (IOException ignored) {
          // best-effort temp cleanup
        }
      });
    }
  }
}
