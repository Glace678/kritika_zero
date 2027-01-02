/* 【模块职责】端到端回归验证 0xDEDD 多面板 CustomHudOffsets 落库、重登 8568/1230 原始载荷无损透传与畸形载荷降级。
 * 【上游入口与下游输出】驱动 P12WaveRouter(0xDEDD)、RoleCreatedProjection、RoleBusinessFrames(8568/1230) 与 RolePartialNativeCodec。
 * 【线程模型与不变量】主线程在隔离临时 SQLite 库中顺序执行，收尾关闭 Database 与批引擎，断言失败立即抛错。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更 CustomHudOffsetsCodec、RoleCreatedProjection 或 RolePlayerInfoNativeCodec 后运行本回归。
 */

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.lang.reflect.Constructor;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.EquipmentMigration;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.P12EventSessionService;
import org.jfzr.feature.P12SessionPreferenceStore;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.NativeWireCodec;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleBusinessFrames;
import org.jfzr.protocol.RoleCreatedProjection;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.protocol.RolePartialNativeCodec;
import org.jfzr.session.Session;

public final class CustomHudOffsetsPassthroughRegression {
  private static final int MAP_TYPE_TAG = 52878;
  private static final int TAG_CUSTOM_HUD_OFFSETS = OpcodeHash.hash16("CustomHudOffsets");
  private static final int TAG_TOLERANCES = OpcodeHash.hash16("Tolerances");
  private static final int TAG_TOLERANCE_MATERIALS = OpcodeHash.hash16("ToleranceMaterials");
  private static final int VALUE_TYPE_TAG = OpcodeHash.hash16("Apple::CustomHudOffset");
  private static int assertions;

  private CustomHudOffsetsPassthroughRegression() {}

  private static void check(boolean condition, String label) {
    assertions++;
    if (!condition) {
      throw new AssertionError("CustomHudOffsetsPassthroughRegression failed: " + label);
    }
  }

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("custom-hud-offsets-regression-");
    setupMinimalResourceRoot(tempDir.resolve("resources"));
    Database db = openFullGameDb(tempDir.resolve("hud.db"));
    try (GameContext ctx = createTestContext(db)) {
      RoleBusinessFrames frames = new RoleBusinessFrames(ctx);
      testMultiPanelEndToEndRoundTrip(db, ctx, frames);
      testSinglePanelAndBareCompatibility();
      testMalformedPayloadsDegradeSafelyAndWarn(db, ctx, frames);
      testCodecRejectsMalformedDirectRawMapPayload();
    } finally {
      P12WaveRouter.shutdownBatchEngine(db);
    }
    System.out.println(
        "CustomHudOffsetsPassthroughRegression PASS (" + assertions + " assertions)");
  }

  private static void testMultiPanelEndToEndRoundTrip(
      Database db, GameContext ctx, RoleBusinessFrames frames) throws Exception {
    int[] panelCounts = {1, 2, 4, 5};
    for (int idx = 0; idx < panelCounts.length; idx++) {
      int count = panelCounts[idx];
      int charId = 300 + count;
      String charName = "HudHero" + count;
      seedFreshCharacter(db, charId, idx, charName);
      byte[] expectedMapBytes = buildFramedHudOffsetsMap(count);

      Session session = makeSession(charId, charName);
      List<Packet> sink = new ArrayList<>();
      check(
          P12WaveRouter.dispatch(
              db,
              session,
              new Packet(P12EventSessionService.OP_UPDATE_CUSTOM_HUD_OFFSET, expectedMapBytes),
              sink::add),
          "0xDEDD dispatched for count=" + count);
      P12WaveRouter.flushBatchEngine(db);

      // Verify fresh DAO readback matches raw bytes
      P12WaveStateDao freshDao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
      byte[] persisted = P12EventSessionService.loadCustomHudOffset(freshDao, charId);
      check(
          Arrays.equals(expectedMapBytes, persisted),
          "persisted 0xDEDD bytes lossless for count=" + count);

      // Verify RoleBusinessFrames(8568) encodes exact AccountId + PlayerId + CustomHudOffsets + empty maps
      CharacterDao.Character character = ctx.characters().findById(charId);
      RoleBusinessFrames.Snapshot snap = frames.snapshot("HudAcc", character, true);
      Packet pkt8568 = frames.byOpcode(snap, 8568);
      check(pkt8568.opcode() == 8568, "8568 opcode matches for count=" + count);

      byte[] expected8568Body =
          new PacketWriter()
              .bytes(RoleListBuilder.wstr("HudAcc"))
              .bytes(RoleListBuilder.wstr(charName))
              .bytes(expectedMapBytes)
              .u16(TAG_TOLERANCES)
              .u16(MAP_TYPE_TAG)
              .u32(0)
              .u16(TAG_TOLERANCE_MATERIALS)
              .u16(MAP_TYPE_TAG)
              .u32(0)
              .toByteArray();
      check(
          Arrays.equals(expected8568Body, pkt8568.body()),
          "8568 body restores exact CustomHudOffsets wire bytes for count=" + count);

      // Verify RoleCreatedProjection(1230) also contains the exact CustomHudOffsets wire bytes
      Packet pkt1230 = frames.created(snap);
      check(pkt1230.opcode() == 1230, "1230 opcode matches for count=" + count);
      check(
          indexOfSubarray(pkt1230.body(), expectedMapBytes) >= 0,
          "1230 CreatePlayer body embeds exact CustomHudOffsets wire bytes for count=" + count);
    }
  }

  private static void testSinglePanelAndBareCompatibility() {
    byte[] singleVal = new byte[] {0x11, 0x22, 0x33, 0x44, 0x55, 0x66, 0x77, 0x08};
    byte[] framedSingle =
        new PacketWriter()
            .u16(TAG_CUSTOM_HUD_OFFSETS)
            .u16(MAP_TYPE_TAG)
            .u32(1)
            .bytes(RoleListBuilder.wstr("MiniMap"))
            .u16(OpcodeHash.hash16("item_second_0"))
            .u16(VALUE_TYPE_TAG)
            .bytes(singleVal)
            .toByteArray();
    List<Map<String, Object>> decodedSingle = RoleCreatedProjection.decodeCustomHudOffsets(framedSingle);
    check(decodedSingle.size() == 1, "framed single entry decoded size=1");
    check("MiniMap".equals(decodedSingle.get(0).get("Key")), "framed single Key=MiniMap");
    check(
        Arrays.equals(singleVal, (byte[]) decodedSingle.get(0).get("RawValue")),
        "framed single RawValue lossless");

    byte[] bareSingle =
        new PacketWriter()
            .bytes(RoleListBuilder.wstr("ChatBox"))
            .u16(OpcodeHash.hash16("item_second_0"))
            .u16(VALUE_TYPE_TAG)
            .bytes(singleVal)
            .toByteArray();
    List<Map<String, Object>> decodedBare = RoleCreatedProjection.decodeCustomHudOffsets(bareSingle);
    check(decodedBare.size() == 1, "bare single entry decoded size=1");
    check("ChatBox".equals(decodedBare.get(0).get("Key")), "bare single Key=ChatBox");
    check(
        Arrays.equals(singleVal, (byte[]) decodedBare.get(0).get("RawValue")),
        "bare single RawValue lossless");

    byte[] emptyMap =
        new PacketWriter().u16(TAG_CUSTOM_HUD_OFFSETS).u16(MAP_TYPE_TAG).u32(0).toByteArray();
    check(RoleCreatedProjection.decodeCustomHudOffsets(emptyMap).isEmpty(), "empty map -> List.of()");
    check(RoleCreatedProjection.decodeCustomHudOffsets(new byte[0]).isEmpty(), "empty bytes -> List.of()");
    check(RoleCreatedProjection.decodeCustomHudOffsets(null).isEmpty(), "null -> List.of()");
  }

  private static void testMalformedPayloadsDegradeSafelyAndWarn(
      Database db, GameContext ctx, RoleBusinessFrames frames) throws Exception {
    // 1. Wrong type tag (14652 instead of 52878)
    byte[] wrongTypeTag =
        new PacketWriter()
            .u16(TAG_CUSTOM_HUD_OFFSETS)
            .u16(14652)
            .u32(2)
            .bytes(RoleListBuilder.wstr("MiniMap"))
            .u16(OpcodeHash.hash16("item_second_0"))
            .u16(VALUE_TYPE_TAG)
            .bytes(new byte[] {1, 2, 3, 4})
            .toByteArray();
    check(
        RoleCreatedProjection.decodeCustomHudOffsets(wrongTypeTag).isEmpty(),
        "wrong type tag degrades to List.of()");

    // 2. Count exceeds cap (65 and 0xFFFFFFFF)
    byte[] count65 =
        new PacketWriter()
            .u16(TAG_CUSTOM_HUD_OFFSETS)
            .u16(MAP_TYPE_TAG)
            .u32(65)
            .bytes(new byte[65 * 12])
            .toByteArray();
    check(
        RoleCreatedProjection.decodeCustomHudOffsets(count65).isEmpty(),
        "count=65 exceeds max and degrades to List.of()");

    byte[] countMaxU32 =
        new PacketWriter()
            .u16(TAG_CUSTOM_HUD_OFFSETS)
            .u16(MAP_TYPE_TAG)
            .u32(0xFFFFFFFFL)
            .bytes(new byte[32])
            .toByteArray();
    check(
        RoleCreatedProjection.decodeCustomHudOffsets(countMaxU32).isEmpty(),
        "count=0xFFFFFFFF degrades to List.of()");

    // 3. Empty map with trailing garbage
    byte[] emptyWithTrailing =
        new PacketWriter()
            .u16(TAG_CUSTOM_HUD_OFFSETS)
            .u16(MAP_TYPE_TAG)
            .u32(0)
            .u8(0x7F)
            .toByteArray();
    check(
        RoleCreatedProjection.decodeCustomHudOffsets(emptyWithTrailing).isEmpty(),
        "count=0 with trailing byte degrades to List.of()");

    // 4. Oversized payload (> 65536 bytes)
    byte[] oversized = new byte[P12SessionPreferenceStore.MAX_RAW_PAYLOAD_BYTES + 1];
    oversized[0] = (byte) (TAG_CUSTOM_HUD_OFFSETS & 0xFF);
    oversized[1] = (byte) ((TAG_CUSTOM_HUD_OFFSETS >>> 8) & 0xFF);
    oversized[2] = (byte) (MAP_TYPE_TAG & 0xFF);
    oversized[3] = (byte) ((MAP_TYPE_TAG >>> 8) & 0xFF);
    oversized[4] = 2;
    check(
        RoleCreatedProjection.decodeCustomHudOffsets(oversized).isEmpty(),
        "oversized payload degrades to List.of()");

    // 5. Truncated header (< 8 bytes)
    check(
        RoleCreatedProjection.decodeCustomHudOffsets(new byte[] {0x5B, 0x10, (byte) 0x8E}).isEmpty(),
        "truncated header degrades to List.of()");

    // 6. Truncated multi-entry payload (declares count=4, only contains 2 entries)
    byte[] twoEntryMap = buildFramedHudOffsetsMap(2);
    byte[] truncated4 = Arrays.copyOf(twoEntryMap, twoEntryMap.length);
    truncated4[4] = 4;
    check(
        RoleCreatedProjection.decodeCustomHudOffsets(truncated4).isEmpty(),
        "count=4 with only 2 entries degrades to List.of()");

    // 7. Truncated last entry (0 bytes after item_second_1 + Apple::CustomHudOffset)
    byte[] truncatedLastVal =
        new PacketWriter()
            .u16(TAG_CUSTOM_HUD_OFFSETS)
            .u16(MAP_TYPE_TAG)
            .u32(2)
            .bytes(RoleListBuilder.wstr("MiniMap"))
            .u16(OpcodeHash.hash16("item_second_0"))
            .u16(VALUE_TYPE_TAG)
            .bytes(new byte[] {1, 2, 3, 4})
            .bytes(RoleListBuilder.wstr("SkillBar"))
            .u16(OpcodeHash.hash16("item_second_1"))
            .u16(VALUE_TYPE_TAG)
            .toByteArray();
    check(
        RoleCreatedProjection.decodeCustomHudOffsets(truncatedLastVal).isEmpty(),
        "truncated last entry value degrades to List.of()");

    // 8. Arbitrary non-framed bytes persisted in DB -> 8568 safely emits empty map & logs WARN with characterId
    int badCharId = 399;
    seedFreshCharacter(db, badCharId, 9, "CorruptHudHero");
    P12WaveStateDao dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
    check(
        P12SessionPreferenceStore.saveRawPayload(
            dao, badCharId, P12EventSessionService.OP_UPDATE_CUSTOM_HUD_OFFSET, truncated4),
        "seeded malformed persisted 0xDEDD payload");
    P12WaveRouter.flushBatchEngine(db);

    RoleBusinessFrames.Snapshot badSnap =
        frames.snapshot("HudAcc", ctx.characters().findById(badCharId), true);
    PrintStream origOut = System.out;
    PrintStream origErr = System.err;
    ByteArrayOutputStream captured = new ByteArrayOutputStream();
    PrintStream tee = new PrintStream(captured, true, StandardCharsets.UTF_8);
    Packet bad8568;
    try {
      System.setOut(tee);
      System.setErr(tee);
      bad8568 = frames.byOpcode(badSnap, 8568);
    } finally {
      System.setOut(origOut);
      System.setErr(origErr);
    }
    String logOutput = captured.toString(StandardCharsets.UTF_8);
    check(
        logOutput.contains("WARN") && logOutput.contains("characterId=" + badCharId),
        "malformed persisted payload emits WARN log with characterId=" + badCharId);

    NativeWireCodec.Decoded decodedBad = RolePartialNativeCodec.decode(8568, bad8568.body());
    @SuppressWarnings("unchecked")
    List<Object> badHudList = (List<Object>) decodedBad.values().get("CustomHudOffsets");
    check(badHudList.isEmpty(), "malformed persisted payload degrades 8568 to empty CustomHudOffsets");
  }

  private static void testCodecRejectsMalformedDirectRawMapPayload() {
    byte[] badMap = new byte[] {0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07, 0x08, 0x09};
    boolean threw = false;
    try {
      RolePartialNativeCodec.encode(
          8568,
          Map.of(
              "AccountId",
              "HudAcc",
              "PlayerId",
              "HudHero",
              "CustomHudOffsets",
              List.of(Map.of("RawMapPayload", badMap)),
              "Tolerances",
              List.of(),
              "ToleranceMaterials",
              List.of()));
    } catch (IllegalArgumentException expected) {
      threw = true;
    }
    check(threw, "RolePartialNativeCodec rejects malformed RawMapPayload bytes");
  }

  private static byte[] buildFramedHudOffsetsMap(int count) {
    PacketWriter writer =
        new PacketWriter().u16(TAG_CUSTOM_HUD_OFFSETS).u16(MAP_TYPE_TAG).u32(count);
    for (int i = 0; i < count; i++) {
      writer.bytes(RoleListBuilder.wstr("HudPanel_" + i));
      writer.u16(OpcodeHash.hash16("item_second_" + i));
      writer.u16(VALUE_TYPE_TAG);
      byte[] value = new byte[12];
      for (int b = 0; b < value.length; b++) {
        value[b] = (byte) ((i + 1) * 16 + b + 1);
      }
      writer.bytes(value);
    }
    return writer.toByteArray();
  }

  private static int indexOfSubarray(byte[] haystack, byte[] needle) {
    for (int i = 0; i <= haystack.length - needle.length; i++) {
      if (Arrays.equals(haystack, i, i + needle.length, needle, 0, needle.length)) {
        return i;
      }
    }
    return -1;
  }

  private static Session makeSession(int characterId, String name) {
    Session session = new Session("hud-" + characterId, null, null);
    session.characterId(characterId);
    session.playerSerial(characterId * 100);
    session.account("HudAcc");
    return session;
  }

  private static void seedFreshCharacter(Database db, int charId, int slotIndex, String name)
      throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(
          "INSERT OR REPLACE INTO game_character(id, account_id, slot_index, name, class_id, level, gold)"
              + " VALUES("
              + charId
              + ", 10, "
              + slotIndex
              + ", '"
              + name
              + "', 1, 1, 0)");
      st.execute(
          "INSERT OR REPLACE INTO character_fatigue VALUES(" + charId + ", '2026-01-01', 0, 0)");
      st.execute("INSERT OR REPLACE INTO character_progression VALUES(" + charId + ", 0)");
    }
  }

  private static void setupMinimalResourceRoot(Path testRes) throws Exception {
    Path realRes = Path.of("resource-minimal").toAbsolutePath();
    Path formulaDir = testRes.resolve("Common/Script/Formula");
    Files.createDirectories(formulaDir);
    try (var stream = Files.list(realRes.resolve("Common/Script/Formula"))) {
      for (Path p : stream.toList()) {
        if (Files.isRegularFile(p)) {
          Files.copy(
              p,
              formulaDir.resolve(p.getFileName()),
              java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        }
      }
    }
    Path dbResDir = testRes.resolve("Common/Database");
    Files.createDirectories(dbResDir.resolve("Item"));
    Files.writeString(
        dbResDir.resolve("Item/AvatarDyeColorInfo.xml"),
        "<Root><AvatarDyeColorInfo><ColorInfoList>"
            + "<item><key value=\"0\"/><value value=\"(1.0,1.0,1.0,1.0)\"/></item>"
            + "</ColorInfoList></AvatarDyeColorInfo></Root>");
    Files.writeString(
        dbResDir.resolve("GuildInfo.xml"),
        "<Root><GuildInfo>"
            + "<MaxLevel value=\"1\"/>"
            + "<ConnectionGainGuildXp value=\"1\"/>"
            + "<SpentFatigueGainGuildXp value=\"1\"/>"
            + "<SpGainPerLevelUp value=\"1\"/>"
            + "<XpTable><item value=\"0\"/></XpTable>"
            + "<Skills><item><Id value=\"GUILD_PASSIVE_0\"/></item></Skills>"
            + "</GuildInfo></Root>");
    System.setProperty("jfzr.resourceRoot", testRes.toString());
  }

  private static GameContext createTestContext(Database db) throws Exception {
    Constructor<GameContext> ctor =
        GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
    ctor.setAccessible(true);
    return ctor.newInstance(ServerConfig.load(), db);
  }

  private static Database openFullGameDb(Path dbPath) throws Exception {
    Properties props = new Properties();
    props.setProperty("solo.balance.enabled", "true");
    Database db = new Database(dbPath.toString(), SoloBalance.from(props));
    db.applySchema();
    EquipmentMigration.apply(db);
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      if (!org.jfzr.economy.TradeModels.columnExists(conn, "character_inventory", "expire_time")) {
        st.execute("ALTER TABLE character_inventory ADD COLUMN expire_time TEXT DEFAULT ''");
      }
      for (String colDef :
          List.of(
              "gender INTEGER DEFAULT 0",
              "revive_stone INTEGER DEFAULT 0",
              "revive_stone_daily INTEGER DEFAULT 0",
              "revive_stone_pccafe INTEGER DEFAULT 0",
              "daily_time TEXT DEFAULT ''")) {
        String colName = colDef.split(" ")[0];
        if (!org.jfzr.economy.TradeModels.columnExists(conn, "game_character", colName)) {
          st.execute("ALTER TABLE game_character ADD COLUMN " + colDef);
        }
      }
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_fatigue(character_id INTEGER PRIMARY KEY,"
              + " business_day TEXT NOT NULL, base_spent INTEGER NOT NULL DEFAULT 0,"
              + " membership_spent INTEGER NOT NULL DEFAULT 0)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS fatigue_rule(id INTEGER PRIMARY KEY CHECK(id=1),"
              + " base_max INTEGER NOT NULL DEFAULT 70, source TEXT NOT NULL DEFAULT 'test')");
      st.execute("INSERT OR REPLACE INTO fatigue_rule VALUES(1, 70, 'test')");
      st.execute(
          "CREATE TABLE IF NOT EXISTS vip_fatigue_rule(vip_step TEXT NOT NULL, step_level INTEGER"
              + " NOT NULL, bonus INTEGER NOT NULL DEFAULT 0, source TEXT NOT NULL DEFAULT 'test',"
              + " PRIMARY KEY(vip_step, step_level))");
      st.execute(
          "INSERT OR REPLACE INTO vip_fatigue_rule VALUES('NONE',0,0,'test'),('BRONZE',1,20,'test')");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_inventory_expansion("
              + "character_id INTEGER PRIMARY KEY, paid_expand_level INTEGER DEFAULT 0)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS InventoryExtendLevelInfo("
              + "ExpandLevel INTEGER, SlotSize INTEGER, CashInventoryNumber INTEGER, src_file TEXT)");
      st.execute(
          "INSERT OR REPLACE INTO InventoryExtendLevelInfo VALUES(1, 48, 0, 'GeneralInfo_CN.xml')");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_progression("
              + "character_id INTEGER PRIMARY KEY, skill_points INTEGER DEFAULT 0)");
      if (!org.jfzr.economy.TradeModels.columnExists(conn, "character_progress", "tutorial_end_at")) {
        st.execute("ALTER TABLE character_progress ADD COLUMN tutorial_end_at TEXT DEFAULT ''");
      }
      st.execute(
          "CREATE TABLE IF NOT EXISTS guild_rule(key TEXT PRIMARY KEY, value TEXT NOT NULL, source TEXT NOT NULL DEFAULT '')");
      st.execute(
          "INSERT OR REPLACE INTO guild_rule(key, value) VALUES"
              + "('novice_leave_level', '50'),"
              + "('novice_join_level', '1'),"
              + "('novice_id', 'novice_guild'),"
              + "('novice_name', 'Novice')");
      st.execute(
          "CREATE TABLE IF NOT EXISTS game_guild(id INTEGER PRIMARY KEY AUTOINCREMENT,guild_id"
              + " TEXT NOT NULL UNIQUE,promotion TEXT NOT NULL DEFAULT '',master_character_id"
              + " INTEGER,level INTEGER NOT NULL DEFAULT 1,capacity INTEGER NOT NULL,novice"
              + " INTEGER NOT NULL DEFAULT 0,hidden INTEGER NOT NULL DEFAULT 0,notice_title TEXT"
              + " NOT NULL DEFAULT '',notice_content TEXT NOT NULL DEFAULT '',notice_writer TEXT"
              + " NOT NULL DEFAULT '',notice_time INTEGER NOT NULL DEFAULT 0,created_at TEXT NOT"
              + " NULL DEFAULT CURRENT_TIMESTAMP)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS guild_member(character_id INTEGER PRIMARY KEY,guild_id"
              + " INTEGER NOT NULL,grade TEXT NOT NULL,memo TEXT NOT NULL DEFAULT '',title TEXT"
              + " NOT NULL DEFAULT '',contribution INTEGER NOT NULL DEFAULT 0,coin INTEGER NOT"
              + " NULL DEFAULT 0,joined_at INTEGER NOT NULL)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_novice_guild(character_id INTEGER PRIMARY"
              + " KEY,state TEXT NOT NULL CHECK(state IN ('JOINED','LEAVED')),updated_at INTEGER"
              + " NOT NULL)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS guild_application(guild_id INTEGER NOT NULL,character_id"
              + " INTEGER NOT NULL,memo TEXT NOT NULL DEFAULT '',created_at INTEGER NOT"
              + " NULL,PRIMARY KEY(guild_id,character_id))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS guild_invitation(guild_id INTEGER NOT NULL,character_id"
              + " INTEGER NOT NULL,inviter_id INTEGER NOT NULL,created_at INTEGER NOT"
              + " NULL,PRIMARY KEY(guild_id,character_id))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS Skill("
              + "row_id INTEGER PRIMARY KEY, Id TEXT, IsCatalapisSkill TEXT DEFAULT 'false',"
              + " OwnerClassType TEXT DEFAULT '', UsableClassTypeList TEXT DEFAULT '',"
              + " SkillDetailInfo_MinLevelToLearn INTEGER DEFAULT 99)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS equipment_slot_map("
              + "slot TEXT, equip_tab TEXT, tab_index INTEGER NOT NULL, slot_index INTEGER NOT NULL,"
              + " inventory_tab TEXT, enabled INTEGER NOT NULL DEFAULT 1,"
              + " required_unlock TEXT DEFAULT '', PRIMARY KEY(tab_index, slot_index))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS inventory_tab_map("
              + "tab_value INTEGER PRIMARY KEY, scope TEXT NOT NULL, code TEXT NOT NULL,"
              + " name_cn TEXT NOT NULL, evidence TEXT)");
      st.execute(
          "INSERT OR REPLACE INTO inventory_tab_map VALUES"
              + "(0,'ROLE','EQUIPMENT_TAB','Equip','test'),"
              + "(4,'AVATAR','AVATAR_TAB','Avatar','test')");
      st.execute(
          "CREATE TABLE IF NOT EXISTS p3_worn("
              + "character_id INTEGER NOT NULL, tab INTEGER NOT NULL, slot INTEGER NOT NULL,"
              + " instance INTEGER NOT NULL UNIQUE, visible INTEGER NOT NULL DEFAULT 1,"
              + " PRIMARY KEY(character_id, tab, slot))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS p3_dye("
              + "instance INTEGER NOT NULL, channel INTEGER NOT NULL, color INTEGER NOT NULL,"
              + " PRIMARY KEY(instance, channel))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS p3_status_revision("
              + "character_id INTEGER PRIMARY KEY, revision INTEGER NOT NULL)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS p3_guild_rule("
              + "id INTEGER PRIMARY KEY CHECK(id=1), fatigue INTEGER NOT NULL,"
              + " sp INTEGER NOT NULL, skill TEXT NOT NULL)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS p3_guild_level("
              + "level INTEGER PRIMARY KEY, threshold INTEGER NOT NULL UNIQUE)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS p3_guild_skill("
              + "gid INTEGER NOT NULL, skill TEXT NOT NULL, level INTEGER NOT NULL,"
              + " expire_at INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(gid, skill))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS DefaultStatusData("
              + "row_id INTEGER PRIMARY KEY, Key TEXT, StatusType TEXT, Range TEXT)");
      st.execute(
          "INSERT OR REPLACE INTO DefaultStatusData VALUES"
              + "(1,'AttackPower','Float',''),"
              + "(2,'CriticalRating','Float',''),"
              + "(3,'Strength','Float',''),"
              + "(4,'MaxHp','Float',''),"
              + "(5,'Defense','Float','')");
      st.execute(
          "CREATE TABLE IF NOT EXISTS account_vip("
              + "account_id INTEGER PRIMARY KEY, vip_point INTEGER DEFAULT 0, membership_expire TEXT)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS vip_level_rule("
              + "level INTEGER PRIMARY KEY, min_point INTEGER, tier TEXT, sub INTEGER)");
      st.execute(
          "INSERT OR REPLACE INTO vip_level_rule VALUES(0,0,'NONE',0),(1,100,'BRONZE',1)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS vip_effect_status("
              + "vip_step TEXT, step_level INTEGER, status_key TEXT, status_value REAL)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS p4_avatar_visibility("
              + "character_id INTEGER, tab INTEGER, slot INTEGER, visible INTEGER,"
              + " PRIMARY KEY(character_id, tab, slot))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS p4_hidden_equipment("
              + "character_id INTEGER, selector INTEGER, hidden INTEGER,"
              + " PRIMARY KEY(character_id, selector))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS tutorial_progress_marker("
              + "tutorial_id TEXT PRIMARY KEY, enabled INTEGER DEFAULT 0)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_tutorial_state("
              + "character_id INTEGER, tutorial_id TEXT, PRIMARY KEY(character_id, tutorial_id))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS ui_tutorial_notice_policy("
              + "tutorial_id TEXT PRIMARY KEY, suppress_notice INTEGER DEFAULT 0)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS stage_combat_power_setting("
              + "key TEXT PRIMARY KEY, value REAL NOT NULL)");
      st.execute(
          "INSERT OR REPLACE INTO stage_combat_power_setting VALUES"
              + "('percent',100.0),('primary_step',20.0),('primary_linear',0.0005),"
              + "('primary_step_bonus',0.03),('attack_factor',1.0),"
              + "('critical_BaseProbability',1.0),('critical_DeltaPerValueDiff',1.0),"
              + "('critical_Min',0.0),('critical_Max',6.0)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS stage_combat_power_critical_requirement("
              + "level INTEGER PRIMARY KEY, required_rating REAL NOT NULL)");
      st.execute(
          "INSERT OR REPLACE INTO stage_combat_power_critical_requirement VALUES(60, 1800.0)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS Quest("
              + "row_id INTEGER PRIMARY KEY, Id TEXT, Category TEXT, src_file TEXT)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_quest("
              + "character_id INTEGER, quest_id TEXT, state TEXT, on_notice INTEGER DEFAULT 0,"
              + " notice_order INTEGER, PRIMARY KEY(character_id, quest_id))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS quest_rule_definition("
              + "quest_id TEXT PRIMARY KEY, category TEXT DEFAULT '')");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_quest_history("
              + "character_id INTEGER, quest_id TEXT, completed_at TEXT, submitted_at TEXT,"
              + " archived_at TEXT, completed_count INTEGER DEFAULT 1,"
              + " PRIMARY KEY(character_id, quest_id))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_item_quick_slot("
              + "character_id INTEGER NOT NULL, skill_tab INTEGER NOT NULL DEFAULT 0,"
              + " slot INTEGER NOT NULL, item_id TEXT NOT NULL,"
              + " PRIMARY KEY(character_id, skill_tab, slot))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_quick_slot_state("
              + "character_id INTEGER PRIMARY KEY, initialized INTEGER NOT NULL DEFAULT 1,"
              + " manually_changed INTEGER NOT NULL DEFAULT 0)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS role_protocol_inventory_group("
              + "tab_index INTEGER PRIMARY KEY, slot_count INTEGER NOT NULL DEFAULT 0)");
      for (int t = 0; t < 13; t++) {
        st.execute("INSERT OR REPLACE INTO role_protocol_inventory_group VALUES(" + t + ", 0)");
      }
      st.execute(
          "CREATE TABLE IF NOT EXISTS p4_selected_title("
              + "character_id INTEGER NOT NULL, slot INTEGER NOT NULL, title_id TEXT NOT NULL,"
              + " oid INTEGER NOT NULL, PRIMARY KEY(character_id, slot))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_quest_title("
              + "character_id INTEGER NOT NULL, oid INTEGER NOT NULL, title_id TEXT NOT NULL,"
              + " PRIMARY KEY(character_id, title_id))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS quest_title_definition("
              + "title_id TEXT PRIMARY KEY, definition_xml TEXT)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_quest_permanent_stat("
              + "character_id INTEGER, status_key TEXT, value REAL)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS ClassInfo("
              + "row_id INTEGER PRIMARY KEY, Id TEXT, ClassType TEXT,"
              + " ActionListId TEXT, StageDefaultActionId TEXT, VillageDefaultActionId TEXT,"
              + " DefaultCustomizing_SelectedSkinColorIndex INTEGER DEFAULT 0,"
              + " BaseStatusId TEXT DEFAULT '', DefaultQuest TEXT DEFAULT '')");
      st.execute(
          "INSERT OR REPLACE INTO ClassInfo VALUES"
              + "(1,'WARRIOR','1','WarriorAction','Idle','VillageIdle',0,'','')");
      st.execute(
          "CREATE TABLE IF NOT EXISTS ItemInfo("
              + "row_id INTEGER PRIMARY KEY, Id TEXT, InventoryTab TEXT, EquipInfo_EquipPart TEXT,"
              + " ItemLevel TEXT DEFAULT '1', EquipInfo_MaxDurability REAL DEFAULT 100.0,"
              + " EquipInfo_Identified TEXT DEFAULT 'true', EquipInfo_Status_key TEXT,"
              + " EquipInfo_Status_value TEXT, EquipInfo_SpecificIdentifyTableId TEXT DEFAULT '',"
              + " Grade TEXT DEFAULT 'RARE', MaxStackCount INTEGER DEFAULT 1,"
              + " MaxPossessionLimit INTEGER DEFAULT 0, src_file TEXT DEFAULT '',"
              + " EquipInfo_BaseStatusId TEXT DEFAULT '',"
              + " EquipInfo_PetInfoId TEXT DEFAULT '',"
              + " EquipInfo_EquipmentSetInfoId TEXT DEFAULT '')");
      st.execute("INSERT OR REPLACE INTO account(id, login, password_hash) VALUES(10, 'HudAcc', '')");
    }
    org.jfzr.data.RoleProtocolMigration.apply(db, System.getProperty("jfzr.resourceRoot"));
    return db;
  }
}
