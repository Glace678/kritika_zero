/* 【模块职责】定向回归验证 0xDEDD/0x5C9F 原始配置持久化、0x0F7C 疲劳活动窗口只读开关及 0x6008/0x1E9B 事务发奖与回滚。
 * 【上游入口与下游输出】使用独立临时 SQLite 库调用 P12WaveRouter 与 P12EventSessionService，校验字节还原、库存变更与原子回滚。
 * 【线程模型与不变量】测试绝不触碰真实存档库；每次用例验证 batchEngine.errors()==0 并在结束时清理临时文件。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改会话偏好、活动窗口或活动发奖台账后运行本类 main。
 */

import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.SessionValuesDao;
import org.jfzr.feature.P12ConfiguredEventService;
import org.jfzr.feature.P12EventConfigStore;
import org.jfzr.feature.P12EventSessionService;
import org.jfzr.feature.P12SessionPreferenceStore;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleCreatedProjection;
import org.jfzr.protocol.RoleDynamicNativeCodec;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.protocol.RolePartialNativeCodec;
import org.jfzr.protocol.RoleProtocolDefaults;
import org.jfzr.session.Session;

public final class P12SessionPrefsAndMiscEventRegression {
  private static final AtomicInteger CHECKS = new AtomicInteger();

  private P12SessionPrefsAndMiscEventRegression() {}

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAIL: " + message);
    }
    CHECKS.incrementAndGet();
  }

  private static void exec(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static long queryLong(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery(sql)) {
      check(rs.next(), "query returned no rows: " + sql);
      return rs.getLong(1);
    }
  }

  private static String queryString(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery(sql)) {
      check(rs.next(), "query returned no rows: " + sql);
      return rs.getString(1);
    }
  }

  private static Session makeSession(int charId, String account) {
    Session session = new Session("p12-pref-test-" + charId, null, null);
    session.characterId(charId);
    session.account(account);
    session.accountId(charId + 1000L);
    session.playerSerial(charId + 5000);
    return session;
  }

  private static Packet dispatchRaw(Database db, Session session, int opcode, byte[] body) {
    List<Packet> sink = new ArrayList<>();
    boolean handled = P12WaveRouter.dispatch(db, session, new Packet(opcode, body), sink::add);
    check(handled, "route must be handled for 0x" + Integer.toHexString(opcode));
    check(sink.size() == 1, "expected 1 reply for 0x" + Integer.toHexString(opcode));
    return sink.get(0);
  }

  private static Map<String, Object> dispatchAndDecode(
      Database db, Session session, int opcode, byte[] body) {
    return P12BinaryWireCodec.decodeReply(
        P12BinaryWireCodec.route(opcode), dispatchRaw(db, session, opcode, body).body());
  }

  private record LuckyDrawWireReply(int result, String eventId, List<Integer> rewardIndexes) {}

  private static LuckyDrawWireReply dispatchLuckyDraw(Database db, Session session, byte[] body) {
    Packet reply = dispatchRaw(db, session, P12EventSessionService.OP_EVENT_LUCKY_DRAW, body);
    PacketReader reader = new PacketReader(reply.body());
    int result = (int) reader.u32();
    int codeUnits = reader.u16();
    byte[] rawStr = reader.bytes(codeUnits * 2);
    String eventId = new String(rawStr, 0, Math.max(0, rawStr.length - 2), StandardCharsets.UTF_16LE);
    reader.u16();
    check(reader.u16() == P12BinaryWireCodec.ARRAY_TYPE_TAG, "0x6008 RewardIndexes array type");
    int count = (int) reader.u32();
    List<Integer> indexes = new ArrayList<>(count);
    for (int i = 0; i < count; i++) {
      indexes.add((int) reader.u32());
    }
    check(reader.remaining() == 0, "0x6008 unread bytes=" + reader.remaining());
    return new LuckyDrawWireReply(result, eventId, List.copyOf(indexes));
  }

  private static void testSessionPreferenceRawPayloads(Database db) throws Exception {
    Session actor = makeSession(201, "PrefHero");
    byte[] hudPayload = new byte[] {0x01, 0x00, (byte) 0xFF, 0x42, 0x7F, (byte) 0x80, 0x10, 0x20};
    byte[] optPayload =
        new PacketWriter()
            .u32(1)
            .bytes(RoleListBuilder.wstr("Audio=80;Camera=1.25"))
            .u8(0xAA)
            .toByteArray();

    List<Packet> sink = new ArrayList<>();
    check(
        P12WaveRouter.dispatch(
            db, actor, new Packet(P12EventSessionService.OP_UPDATE_CUSTOM_HUD_OFFSET, hudPayload), sink::add),
        "0xDEDD dispatched");
    check(
        P12WaveRouter.dispatch(
            db, actor, new Packet(P12EventSessionService.OP_UPDATE_PLAYER_OPTION, optPayload), sink::add),
        "0x5C9F dispatched");
    P12WaveRouter.flushBatchEngine(db);

    // Simulate relogin with a fresh DAO instance.
    P12WaveStateDao freshDao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
    byte[] loadedHud = P12EventSessionService.loadCustomHudOffset(freshDao, 201);
    byte[] loadedOpt = P12EventSessionService.loadPlayerOption(freshDao, 201);
    check(Arrays.equals(hudPayload, loadedHud), "0xDEDD raw bytes restored losslessly after relogin");
    check(Arrays.equals(optPayload, loadedOpt), "0x5C9F raw bytes restored losslessly after relogin");
    check(
        !"SAVED".equals(freshDao.getPreference(201, "session_pref_dedd", "")),
        "0xDEDD must not store placeholder SAVED");
    check(
        !"SAVED".equals(freshDao.getPreference(201, "session_pref_5c9f", "")),
        "0x5C9F must not store placeholder SAVED");

    // Empty packets must not overwrite valid saved payloads and must not throw.
    P12WaveRouter.dispatch(
        db, actor, new Packet(P12EventSessionService.OP_UPDATE_CUSTOM_HUD_OFFSET, new byte[0]), sink::add);
    P12WaveRouter.dispatch(
        db, actor, new Packet(P12EventSessionService.OP_UPDATE_PLAYER_OPTION, new byte[0]), sink::add);
    P12WaveRouter.flushBatchEngine(db);
    check(
        Arrays.equals(hudPayload, P12EventSessionService.loadCustomHudOffset(freshDao, 201)),
        "empty 0xDEDD must preserve existing HUD payload");
    check(
        Arrays.equals(optPayload, P12EventSessionService.loadPlayerOption(freshDao, 201)),
        "empty 0x5C9F must preserve existing option payload");

    // Legacy "SAVED" placeholder must degrade safely to empty bytes.
    freshDao.putPreference(202, "session_pref_dedd", "SAVED");
    check(
        P12EventSessionService.loadCustomHudOffset(freshDao, 202).length == 0,
        "legacy SAVED placeholder returns empty array safely");

    // Oversized payloads (> 65_536 bytes) must be rejected without overwriting valid data.
    byte[] oversized = new byte[P12SessionPreferenceStore.MAX_RAW_PAYLOAD_BYTES + 1];
    Arrays.fill(oversized, (byte) 0x5A);
    check(
        !P12SessionPreferenceStore.saveRawPayload(
            freshDao, 201, P12EventSessionService.OP_UPDATE_CUSTOM_HUD_OFFSET, oversized),
        "saveRawPayload rejects oversized 0xDEDD payload");
    P12WaveRouter.dispatch(
        db, actor, new Packet(P12EventSessionService.OP_UPDATE_CUSTOM_HUD_OFFSET, oversized), sink::add);
    P12WaveRouter.dispatch(
        db, actor, new Packet(P12EventSessionService.OP_UPDATE_PLAYER_OPTION, oversized), sink::add);
    P12WaveRouter.flushBatchEngine(db);
    check(
        Arrays.equals(hudPayload, P12EventSessionService.loadCustomHudOffset(freshDao, 201)),
        "oversized 0xDEDD must preserve existing HUD payload");
    check(
        Arrays.equals(optPayload, P12EventSessionService.loadPlayerOption(freshDao, 201)),
        "oversized 0x5C9F must preserve existing option payload");

    // Corrupted oversized Base64 in DB must degrade safely on loadRawPayload.
    freshDao.putPreference(
        203, "session_pref_dedd", "b64:" + Base64.getEncoder().encodeToString(oversized));
    check(
        P12EventSessionService.loadCustomHudOffset(freshDao, 203).length == 0,
        "oversized stored Base64 degrades safely to empty array");
  }

  private static void testSessionPreferencesReadbackAndAnonymitySync(Database db) throws Exception {
    exec(db, "CREATE TABLE IF NOT EXISTS account(id INTEGER PRIMARY KEY, login TEXT)");
    exec(
        db,
        "CREATE TABLE IF NOT EXISTS account_login_profile("
            + "account_id INTEGER PRIMARY KEY REFERENCES account(id), "
            + "is_anonymity INTEGER NOT NULL DEFAULT 0)");
    Session actor = makeSession(201, "PrefHero");
    exec(db, "INSERT OR IGNORE INTO account(id) VALUES(" + actor.accountId() + ")");
    exec(
        db,
        "INSERT OR IGNORE INTO account_login_profile(account_id, is_anonymity) VALUES("
            + actor.accountId()
            + ", 0)");

    P12WaveStateDao freshDao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
    SessionValuesDao sessionDao = new SessionValuesDao(db);
    List<Packet> sink = new ArrayList<>();

    // 0xC85B CustomCutMenu: default empty, valid round-trip, empty/malformed/oversized non-overwrite.
    check(
        P12EventSessionService.loadCustomCutMenu(freshDao, 209).isEmpty(),
        "unconfigured custom_cut_menu defaults to empty string");
    String validMenu = "Slot1=SkillA;Slot2=SkillB";
    check(
        P12WaveRouter.dispatch(
            db,
            actor,
            new Packet(
                P12EventSessionService.OP_UPDATE_CUSTOM_CUT_MENU, RoleListBuilder.wstr(validMenu)),
            sink::add),
        "0xC85B valid menu dispatched");
    P12WaveRouter.flushBatchEngine(db);
    check(
        validMenu.equals(P12EventSessionService.loadCustomCutMenu(freshDao, 201)),
        "0xC85B valid menu read back losslessly");

    byte[] oversizedMenu =
        RoleListBuilder.wstr("X".repeat(P12EventSessionService.MAX_CUSTOM_CUT_MENU_CHARS + 1));
    byte[][] badMenuPackets =
        new byte[][] {
          new byte[0],
          new byte[] {0x01, 0x02},
          new byte[] {0x20, 0x00, 0x41, 0x00},
          new byte[] {0x00, 0x00, 0x00, 0x00},
          new byte[] {0x01, 0x00, 0x41, 0x00},
          new byte[] {0x01, 0x00, 0x00, 0x00, 0x01},
          oversizedMenu
        };
    for (byte[] badMenu : badMenuPackets) {
      P12WaveRouter.dispatch(
          db,
          actor,
          new Packet(P12EventSessionService.OP_UPDATE_CUSTOM_CUT_MENU, badMenu),
          sink::add);
    }
    P12WaveRouter.flushBatchEngine(db);
    check(
        validMenu.equals(P12EventSessionService.loadCustomCutMenu(freshDao, 201)),
        "0xC85B short/malformed/unterminated/oversized packets must preserve existing menu");

    // Valid empty wide string RoleListBuilder.wstr("") clears custom_cut_menu and omits 0xE9D9.
    check(
        P12WaveRouter.dispatch(
            db,
            actor,
            new Packet(P12EventSessionService.OP_UPDATE_CUSTOM_CUT_MENU, RoleListBuilder.wstr("")),
            sink::add),
        "0xC85B empty wide string clear dispatched");
    P12WaveRouter.flushBatchEngine(db);
    check(
        P12EventSessionService.loadCustomCutMenu(freshDao, 201).isEmpty(),
        "0xC85B valid empty wide string clears custom_cut_menu");
    List<Packet> clearedEntryPackets =
        P12EventSessionService.buildEntryPreferencePackets(freshDao, 201, "PrefHero");
    check(
        clearedEntryPackets.stream()
            .noneMatch(p -> p.opcode() == P12EventSessionService.S2C_SYNC_CUSTOM_CUT_MENU),
        "cleared custom_cut_menu must not emit 0xE9D9 on relogin");

    // 0x4D1E AllowDisplayPlayerInfo: default true, false/true round-trip, short packet ignored.
    check(
        P12EventSessionService.loadAllowDisplayPlayerInfo(freshDao, 209),
        "unconfigured allow_display_info defaults to true");
    byte[] disallowBody = new byte[9];
    disallowBody[8] = 0;
    P12WaveRouter.dispatch(
        db, actor, new Packet(P12EventSessionService.OP_SET_ALLOW_DISPLAY_INFO, disallowBody), sink::add);
    P12WaveRouter.flushBatchEngine(db);
    check(
        !P12EventSessionService.loadAllowDisplayPlayerInfo(freshDao, 201),
        "0x4D1E false persisted and read back");

    byte[] shortAllowBody = new byte[] {1, 1, 1, 1, 1, 1, 1, 1};
    P12WaveRouter.dispatch(
        db, actor, new Packet(P12EventSessionService.OP_SET_ALLOW_DISPLAY_INFO, shortAllowBody), sink::add);
    P12WaveRouter.flushBatchEngine(db);
    check(
        !P12EventSessionService.loadAllowDisplayPlayerInfo(freshDao, 201),
        "short 0x4D1E packet must not overwrite existing allow_display_info");

    byte[] allowBody = new byte[9];
    allowBody[8] = 1;
    P12WaveRouter.dispatch(
        db, actor, new Packet(P12EventSessionService.OP_SET_ALLOW_DISPLAY_INFO, allowBody), sink::add);
    P12WaveRouter.flushBatchEngine(db);
    check(
        P12EventSessionService.loadAllowDisplayPlayerInfo(freshDao, 201),
        "0x4D1E true persisted and read back");

    // 0x7637 AnonymityState: syncs account_login_profile.is_anonymity + role preference.
    check(
        !P12EventSessionService.loadAnonymityState(sessionDao, freshDao, actor.accountId(), 201),
        "initial anonymity state is false");
    P12WaveRouter.dispatch(
        db, actor, new Packet(P12EventSessionService.OP_SET_ANONYMITY_STATE, new byte[] {1}), sink::add);
    P12WaveRouter.flushBatchEngine(db);
    check(
        queryLong(
                db,
                "SELECT is_anonymity FROM account_login_profile WHERE account_id="
                    + actor.accountId())
            == 1L,
        "0x7637 true synced to account_login_profile.is_anonymity=1");
    check(
        Optional.of(true).equals(sessionDao.readAnonymityState(actor.accountId())),
        "SessionValuesDao.readAnonymityState returns true");
    check(
        P12EventSessionService.loadAnonymityState(sessionDao, freshDao, actor.accountId(), 201),
        "loadAnonymityState returns true after relogin");
    check(
        "true".equals(freshDao.getPreference(201, "anonymity_state", "")),
        "0x7637 true also persisted in role preferences");

    // Empty 0x7637 must preserve existing anonymity state.
    P12WaveRouter.dispatch(
        db, actor, new Packet(P12EventSessionService.OP_SET_ANONYMITY_STATE, new byte[0]), sink::add);
    P12WaveRouter.flushBatchEngine(db);
    check(
        P12EventSessionService.loadAnonymityState(sessionDao, freshDao, actor.accountId(), 201),
        "empty 0x7637 preserves anonymity state");

    // Toggle back to false and verify sync.
    P12WaveRouter.dispatch(
        db, actor, new Packet(P12EventSessionService.OP_SET_ANONYMITY_STATE, new byte[] {0}), sink::add);
    P12WaveRouter.flushBatchEngine(db);
    check(
        queryLong(
                db,
                "SELECT is_anonymity FROM account_login_profile WHERE account_id="
                    + actor.accountId())
            == 0L,
        "0x7637 false synced to account_login_profile.is_anonymity=0");
    check(
        Optional.of(false).equals(sessionDao.readAnonymityState(actor.accountId())),
        "SessionValuesDao.readAnonymityState returns false");
    check(
        !P12EventSessionService.loadAnonymityState(sessionDao, freshDao, actor.accountId(), 201),
        "loadAnonymityState returns false after toggle");
  }

  private static void testAnonymityMinimalDbFallback(Database minDb) throws Exception {
    Session actor = makeSession(301, "MinimalHero");
    P12WaveStateDao dao = new P12WaveStateDao(minDb, P12WaveRouter.batchEngineFor(minDb));
    SessionValuesDao sessionDao = new SessionValuesDao(minDb);
    List<Packet> sink = new ArrayList<>();

    check(
        !sessionDao.updateAnonymityState(actor.accountId(), true),
        "minimal DB without account_login_profile degrades updateAnonymityState to false");
    check(
        sessionDao.readAnonymityState(actor.accountId()).isEmpty(),
        "minimal DB without account_login_profile degrades readAnonymityState to empty");
    P12WaveRouter.dispatch(
        minDb, actor, new Packet(P12EventSessionService.OP_SET_ANONYMITY_STATE, new byte[] {1}), sink::add);
    P12WaveRouter.flushBatchEngine(minDb);
    check(
        P12EventSessionService.loadAnonymityState(sessionDao, dao, actor.accountId(), 301),
        "minimal DB loadAnonymityState falls back to role preference");
  }

  private static void testAllFivePreferencesReloginRestoration(Database db, Database cleanDb)
      throws Exception {
    // 0) Fresh DB read-only guarantee: reading all 5 prefs must not create p12_player_preferences.
    P12WaveStateDao cleanDao = new P12WaveStateDao(cleanDb);
    check(
        P12EventSessionService.loadAllowDisplayPlayerInfo(cleanDao, 999),
        "cleanDb default allowDisplayPlayerInfo=true");
    check(
        !P12EventSessionService.loadAnonymityState(cleanDao, 999),
        "cleanDb default anonymityState=false");
    check(
        P12EventSessionService.loadCustomCutMenu(cleanDao, 999).isEmpty(),
        "cleanDb default customCutMenu empty");
    check(
        P12EventSessionService.loadCustomHudOffset(cleanDao, 999).length == 0,
        "cleanDb default customHudOffset empty");
    check(
        P12EventSessionService.loadPlayerOption(cleanDao, 999).length == 0,
        "cleanDb default playerOption empty");
    check(
        P12EventSessionService.buildEntryPreferencePackets(cleanDao, 999, "CleanHero").isEmpty(),
        "cleanDb emits zero entry preference S2C packets");
    check(
        queryLong(
                cleanDb,
                "SELECT count(*) FROM sqlite_schema WHERE type='table' AND name='p12_player_preferences'")
            == 0,
        "read-only preference loads must not create p12_player_preferences");

    // 1) 64 KiB upper bound guard in P12SessionPreferenceStore.
    P12WaveStateDao dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
    byte[] maxAllowed = new byte[P12SessionPreferenceStore.MAX_PAYLOAD_BYTES];
    Arrays.fill(maxAllowed, (byte) 0x5A);
    byte[] oversized = new byte[P12SessionPreferenceStore.MAX_PAYLOAD_BYTES + 1];
    Arrays.fill(oversized, (byte) 0x3C);
    check(
        P12SessionPreferenceStore.saveRawPayload(
            dao, 250, P12EventSessionService.OP_UPDATE_PLAYER_OPTION, maxAllowed),
        "65536-byte payload accepted");
    check(
        !P12SessionPreferenceStore.saveRawPayload(
            dao, 250, P12EventSessionService.OP_UPDATE_PLAYER_OPTION, oversized),
        "65537-byte oversized payload rejected");
    check(
        Arrays.equals(maxAllowed, P12EventSessionService.loadPlayerOption(dao, 250)),
        "oversized rejection preserves previously saved 64KiB payload");

    // 2) Seed account + account_login_profile for 0x7637 anonymity sync verification.
    exec(db, "CREATE TABLE IF NOT EXISTS account(id INTEGER PRIMARY KEY, login TEXT)");
    exec(
        db,
        "CREATE TABLE IF NOT EXISTS account_login_profile("
            + "account_id INTEGER PRIMARY KEY, is_anonymity INTEGER NOT NULL DEFAULT 0)");
    Session hero = makeSession(260, "ReloginHero");
    long heroAccountId = hero.accountId();
    exec(db, "INSERT OR IGNORE INTO account(id, login) VALUES(" + heroAccountId + ", 'ReloginHero')");
    exec(
        db,
        "INSERT OR IGNORE INTO account_login_profile(account_id, is_anonymity) VALUES("
            + heroAccountId
            + ", 0)");

    // Write all 5 preferences via P12WaveRouter.
    List<Packet> sink = new ArrayList<>();
    byte[] allowOff = new byte[9];
    allowOff[8] = 0;
    check(
        P12WaveRouter.dispatch(
            db, hero, new Packet(P12EventSessionService.OP_SET_ALLOW_DISPLAY_INFO, allowOff), sink::add),
        "0x4D1E allow=false dispatched");

    check(
        P12WaveRouter.dispatch(
            db, hero, new Packet(P12EventSessionService.OP_SET_ANONYMITY_STATE, new byte[] {1}), sink::add),
        "0x7637 anonymity=true dispatched");

    byte[] cutMenuBody = RoleListBuilder.wstr("CutMenu_A|Slot1=SkillA");
    check(
        P12WaveRouter.dispatch(
            db, hero, new Packet(P12EventSessionService.OP_UPDATE_CUSTOM_CUT_MENU, cutMenuBody), sink::add),
        "0xC85B custom_cut_menu dispatched");
    // Empty and malformed 0xC85B must NOT overwrite existing saved menu.
    P12WaveRouter.dispatch(
        db, hero, new Packet(P12EventSessionService.OP_UPDATE_CUSTOM_CUT_MENU, new byte[0]), sink::add);
    P12WaveRouter.dispatch(
        db,
        hero,
        new Packet(P12EventSessionService.OP_UPDATE_CUSTOM_CUT_MENU, new byte[] {0x01, 0x00}),
        sink::add);

    byte[] hudRawValue = new byte[] {0x11, 0x22, 0x33, 0x44, 0x55, 0x66, 0x77, 0x08};
    byte[] structuredHudPayload =
        new PacketWriter()
            .u16(OpcodeHash.hash16("CustomHudOffsets"))
            .u16(52878)
            .u32(1)
            .bytes(RoleListBuilder.wstr("MiniMap"))
            .u16(OpcodeHash.hash16("item_second_0"))
            .u16(OpcodeHash.hash16("Apple::CustomHudOffset"))
            .bytes(hudRawValue)
            .toByteArray();
    check(
        P12WaveRouter.dispatch(
            db,
            hero,
            new Packet(P12EventSessionService.OP_UPDATE_CUSTOM_HUD_OFFSET, structuredHudPayload),
            sink::add),
        "0xDEDD structured HUD offset dispatched");

    byte[] optionBytes = new byte[] {0x78, (byte) 0x9C, 0x01, 0x02, 0x03, (byte) 0xFF, 0x41, 0x42};
    check(
        P12WaveRouter.dispatch(
            db, hero, new Packet(P12EventSessionService.OP_UPDATE_PLAYER_OPTION, optionBytes), sink::add),
        "0x5C9F player option dispatched");
    P12WaveRouter.flushBatchEngine(db);

    // Simulate relogin with fresh DAO instances and verify all 5 preferences restore accurately.
    P12WaveStateDao freshDao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
    SessionValuesDao sessionValuesDao = new SessionValuesDao(db);

    // (1) 0x4D1E -> RoleProtocolDefaults.dynamic + RoleDynamicNativeCodec round-trip.
    check(
        !P12EventSessionService.loadAllowDisplayPlayerInfo(freshDao, 260),
        "0x4D1E restored allowDisplayPlayerInfo=false");
    Map<String, Object> dynamicMap = RoleProtocolDefaults.dynamic(freshDao, 260);
    check(
        Long.valueOf(0L).equals(dynamicMap.get("IsAllowDisplayPlayerInfo")),
        "RoleProtocolDefaults.dynamic populates IsAllowDisplayPlayerInfo=0L");
    byte[] encodedDynamic =
        RoleDynamicNativeCodec.encode(
            Map.of("AccountId", "ReloginHero", "PlayerId", "ReloginHero", "DynamicInfo", dynamicMap));
    @SuppressWarnings("unchecked")
    Map<String, Object> decodedDynamicInfo =
        (Map<String, Object>) RoleDynamicNativeCodec.decode(encodedDynamic).values().get("DynamicInfo");
    check(
        Long.valueOf(0L).equals(decodedDynamicInfo.get("IsAllowDisplayPlayerInfo")),
        "RoleDynamicNativeCodec round-trips IsAllowDisplayPlayerInfo=0L");

    // (2) 0x7637 -> character preference + account_login_profile.is_anonymity synced.
    check(
        P12EventSessionService.loadAnonymityState(freshDao, 260),
        "0x7637 restored anonymity_state=true");
    check(
        sessionValuesDao.isAnonymity(heroAccountId),
        "0x7637 synced account_login_profile.is_anonymity=1");
    check(
        queryLong(
                db,
                "SELECT is_anonymity FROM account_login_profile WHERE account_id=" + heroAccountId)
            == 1L,
        "account_login_profile.is_anonymity persisted as 1");
    // Toggle anonymity back to false and verify sync.
    P12WaveRouter.dispatch(
        db, hero, new Packet(P12EventSessionService.OP_SET_ANONYMITY_STATE, new byte[] {0}), sink::add);
    P12WaveRouter.flushBatchEngine(db);
    check(
        !P12EventSessionService.loadAnonymityState(freshDao, 260)
            && !sessionValuesDao.isAnonymity(heroAccountId),
        "0x7637 toggle back to false synced to account_login_profile");

    // (3) 0xDEDD -> RoleCreatedProjection.decodeCustomHudOffsets + RolePartialNativeCodec(8568).
    List<Map<String, Object>> hudEntries =
        RoleCreatedProjection.decodeCustomHudOffsets(
            P12EventSessionService.loadCustomHudOffset(freshDao, 260));
    check(hudEntries.size() == 1, "0xDEDD decoded 1 CustomHudOffsets entry");
    check("MiniMap".equals(hudEntries.get(0).get("Key")), "0xDEDD Key=MiniMap restored");
    check(
        Arrays.equals(hudRawValue, (byte[]) hudEntries.get(0).get("RawValue")),
        "0xDEDD RawValue restored losslessly");
    byte[] partialHudBytes =
        RolePartialNativeCodec.encode(
            8568,
            Map.of(
                "AccountId",
                "ReloginHero",
                "PlayerId",
                "ReloginHero",
                "CustomHudOffsets",
                hudEntries,
                "Tolerances",
                List.of(),
                "ToleranceMaterials",
                List.of()));
    check(partialHudBytes.length > structuredHudPayload.length, "8568 encoded non-empty CustomHudOffsets");

    // (4) & (5) Entry S2C 0xB554 PlayerOption + 0xE9D9 SyncCustomCutMenuInfo.
    check(
        "CutMenu_A|Slot1=SkillA".equals(P12EventSessionService.loadCustomCutMenu(freshDao, 260)),
        "0xC85B preserved menu against empty/malformed overwrite");
    List<Packet> entryPackets =
        P12EventSessionService.buildEntryPreferencePackets(freshDao, 260, "ReloginHero");
    check(entryPackets.size() == 2, "entry push emits both 0xB554 and 0xE9D9");
    check(
        entryPackets.get(0).opcode() == P12EventSessionService.S2C_PLAYER_OPTION,
        "first entry packet is 0xB554 PlayerOption");
    check(
        entryPackets.get(1).opcode() == P12EventSessionService.S2C_SYNC_CUSTOM_CUT_MENU,
        "second entry packet is 0xE9D9 SyncCustomCutMenuInfo");

    Map<String, Object> decodedOpt =
        P12BinaryWireCodec.decodeS2c(
            P12EventSessionService.S2C_PLAYER_OPTION, entryPackets.get(0).body());
    check(((Number) decodedOpt.get("OidPlayer")).longValue() == 260L, "0xB554 OidPlayer=260");
    check("ReloginHero".equals(decodedOpt.get("PlayerId")), "0xB554 PlayerId=ReloginHero");
    check(((Number) decodedOpt.get("Result")).intValue() == 0, "0xB554 Result=0");
    byte[] decodedOptBytes =
        ((String) decodedOpt.get("CompressedOption")).getBytes(StandardCharsets.ISO_8859_1);
    check(
        Arrays.equals(optionBytes, decodedOptBytes),
        "0xB554 CompressedOption round-trips raw bytes losslessly");

    Map<String, Object> decodedCut =
        P12BinaryWireCodec.decodeS2c(
            P12EventSessionService.S2C_SYNC_CUSTOM_CUT_MENU, entryPackets.get(1).body());
    check(
        "CutMenu_A|Slot1=SkillA".equals(decodedCut.get("CustomCutMenu")),
        "0xE9D9 CustomCutMenu restored accurately");

    // Legacy "SAVED" placeholder degradation across all 5 preferences.
    freshDao.putPreference(261, "allow_display_info", "SAVED");
    freshDao.putPreference(261, "anonymity_state", "SAVED");
    freshDao.putPreference(261, "custom_cut_menu", "SAVED");
    freshDao.putPreference(261, "session_pref_dedd", "SAVED");
    freshDao.putPreference(261, "session_pref_5c9f", "SAVED");
    check(
        Long.valueOf(1L).equals(RoleProtocolDefaults.dynamic(freshDao, 261).get("IsAllowDisplayPlayerInfo")),
        "SAVED allow_display_info degrades to 1L");
    check(
        !P12EventSessionService.loadAnonymityState(freshDao, 261),
        "SAVED anonymity_state degrades to false");
    check(
        P12EventSessionService.loadCustomCutMenu(freshDao, 261).isEmpty(),
        "SAVED custom_cut_menu degrades to empty string");
    check(
        RoleCreatedProjection.decodeCustomHudOffsets(
                P12EventSessionService.loadCustomHudOffset(freshDao, 261))
            .isEmpty(),
        "SAVED CustomHudOffsets degrades to List.of()");
    check(
        P12EventSessionService.buildEntryPreferencePackets(freshDao, 261, "LegacyHero").isEmpty(),
        "SAVED preferences emit zero entry S2C packets");
    // Unparseable opaque bytes in 0xDEDD also degrade safely to List.of().
    check(
        RoleCreatedProjection.decodeCustomHudOffsets(
                P12EventSessionService.loadCustomHudOffset(freshDao, 201))
            .isEmpty(),
        "arbitrary non-framed 0xDEDD bytes degrade safely to List.of()");
  }

  private static void testPlayerOptionNarrowStringUnwrap(Database db) throws Exception {
    P12WaveStateDao freshDao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
    List<Packet> sink = new ArrayList<>();

    byte[] pureOpt = new byte[] {0x78, (byte) 0x9C, 0x11, 0x22, 0x33, (byte) 0xFE, 0x55};
    byte[] wrappedOpt =
        new PacketWriter().u16(pureOpt.length + 1).bytes(pureOpt).u8(0).toByteArray();

    // 1) Framed narrow-string 0x5C9F unwraps once and round-trips through 0xB554 without double framing.
    Session hero = makeSession(270, "OptUnwrapHero");
    check(
        P12WaveRouter.dispatch(
            db, hero, new Packet(P12EventSessionService.OP_UPDATE_PLAYER_OPTION, wrappedOpt), sink::add),
        "wrapped 0x5C9F dispatched");
    P12WaveRouter.flushBatchEngine(db);
    check(
        Arrays.equals(pureOpt, P12EventSessionService.loadPlayerOption(freshDao, 270)),
        "wrapped 0x5C9F stored unwrapped pure option bytes");
    List<Packet> entryPackets =
        P12EventSessionService.buildEntryPreferencePackets(freshDao, 270, "OptUnwrapHero");
    check(entryPackets.size() == 1, "0x5C9F-only hero emits 1 entry packet");
    Map<String, Object> decoded =
        P12BinaryWireCodec.decodeS2c(
            P12EventSessionService.S2C_PLAYER_OPTION, entryPackets.get(0).body());
    byte[] decodedOptBytes =
        ((String) decoded.get("CompressedOption")).getBytes(StandardCharsets.ISO_8859_1);
    check(
        Arrays.equals(pureOpt, decodedOptBytes),
        "0xB554 CompressedOption matches pure option bytes with single narrow-string layer");

    // Empty narrow string (u16(1) + u8(0)) and oversized wrapped payload must preserve saved options.
    P12WaveRouter.dispatch(
        db,
        hero,
        new Packet(P12EventSessionService.OP_UPDATE_PLAYER_OPTION, new byte[] {0x01, 0x00, 0x00}),
        sink::add);
    byte[] oversizedWrapped = new byte[P12SessionPreferenceStore.MAX_RAW_PAYLOAD_BYTES + 1];
    oversizedWrapped[0] = (byte) 0xFF;
    oversizedWrapped[1] = (byte) 0xFF;
    oversizedWrapped[oversizedWrapped.length - 1] = 0;
    P12WaveRouter.dispatch(
        db,
        hero,
        new Packet(P12EventSessionService.OP_UPDATE_PLAYER_OPTION, oversizedWrapped),
        sink::add);
    P12WaveRouter.flushBatchEngine(db);
    check(
        Arrays.equals(pureOpt, P12EventSessionService.loadPlayerOption(freshDao, 270)),
        "empty narrow string and oversized wrapped 0x5C9F preserve existing option bytes");

    // 2) Legacy DB record already holding a wrapped narrow string still normalizes on 0xB554 build.
    check(
        P12SessionPreferenceStore.saveRawPayload(
            freshDao, 271, P12EventSessionService.OP_UPDATE_PLAYER_OPTION, wrappedOpt),
        "seeded legacy wrapped 0x5C9F record");
    List<Packet> legacyWrappedPackets =
        P12EventSessionService.buildEntryPreferencePackets(freshDao, 271, "LegacyWrappedHero");
    check(legacyWrappedPackets.size() == 1, "legacy wrapped record emits 0xB554");
    Map<String, Object> legacyDecoded =
        P12BinaryWireCodec.decodeS2c(
            P12EventSessionService.S2C_PLAYER_OPTION, legacyWrappedPackets.get(0).body());
    check(
        Arrays.equals(
            pureOpt,
            ((String) legacyDecoded.get("CompressedOption")).getBytes(StandardCharsets.ISO_8859_1)),
        "legacy wrapped DB record normalizes to single-layer 0xB554");

    // 3) Legacy raw bare bytes without narrow-string header remain backward compatible.
    Session rawHero = makeSession(272, "LegacyRawHero");
    P12WaveRouter.dispatch(
        db, rawHero, new Packet(P12EventSessionService.OP_UPDATE_PLAYER_OPTION, pureOpt), sink::add);
    P12WaveRouter.flushBatchEngine(db);
    List<Packet> rawPackets =
        P12EventSessionService.buildEntryPreferencePackets(freshDao, 272, "LegacyRawHero");
    check(rawPackets.size() == 1, "legacy bare 0x5C9F emits 0xB554");
    Map<String, Object> rawDecoded =
        P12BinaryWireCodec.decodeS2c(
            P12EventSessionService.S2C_PLAYER_OPTION, rawPackets.get(0).body());
    check(
        Arrays.equals(
            pureOpt,
            ((String) rawDecoded.get("CompressedOption")).getBytes(StandardCharsets.ISO_8859_1)),
        "legacy bare 0x5C9F remains backward compatible");
  }

  private static void testEntryPreferenceNulDegradationAndIsolation(Database db) throws Exception {
    P12WaveStateDao freshDao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
    List<Packet> sink = new ArrayList<>();

    // 1) Embedded NUL in session_pref_5c9f: lossless load preserved, 0xB554 skipped, 0xE9D9 still emitted.
    Session nulHero = makeSession(273, "NulOptHero");
    byte[] nulOptionBytes = new byte[] {0x78, (byte) 0x9C, 0x01, 0x00, 0x41, 0x42};
    String validMenu = "CutMenu_NulOpt|Slot1=SkillZ";
    check(
        P12WaveRouter.dispatch(
            db, nulHero, new Packet(P12EventSessionService.OP_UPDATE_PLAYER_OPTION, nulOptionBytes), sink::add),
        "0x5C9F with embedded NUL dispatched");
    check(
        P12WaveRouter.dispatch(
            db,
            nulHero,
            new Packet(P12EventSessionService.OP_UPDATE_CUSTOM_CUT_MENU, RoleListBuilder.wstr(validMenu)),
            sink::add),
        "0xC85B valid menu for NUL-option hero dispatched");
    P12WaveRouter.flushBatchEngine(db);
    check(
        Arrays.equals(nulOptionBytes, P12EventSessionService.loadPlayerOption(freshDao, 273)),
        "0x5C9F with embedded NUL still reads back losslessly");

    List<Packet> nulEntryPackets =
        P12EventSessionService.buildEntryPreferencePackets(freshDao, 273, "NulOptHero");
    check(nulEntryPackets.size() == 1, "embedded NUL 0x5C9F skips 0xB554 and emits only 0xE9D9");
    check(
        nulEntryPackets.get(0).opcode() == P12EventSessionService.S2C_SYNC_CUSTOM_CUT_MENU,
        "remaining entry packet is 0xE9D9 SyncCustomCutMenuInfo");
    Map<String, Object> decodedNulHeroMenu =
        P12BinaryWireCodec.decodeS2c(
            P12EventSessionService.S2C_SYNC_CUSTOM_CUT_MENU, nulEntryPackets.get(0).body());
    check(
        validMenu.equals(decodedNulHeroMenu.get("CustomCutMenu")),
        "0xE9D9 CustomCutMenu unaffected when 0xB554 skipped due to embedded NUL");

    // 2) Valid non-NUL 0x5C9F emits decodable 0xB554 alongside 0xE9D9.
    Session cleanHero = makeSession(274, "CleanOptHero");
    byte[] cleanOptionBytes = "Audio=75;Camera=1.10".getBytes(StandardCharsets.ISO_8859_1);
    check(
        P12WaveRouter.dispatch(
            db,
            cleanHero,
            new Packet(P12EventSessionService.OP_UPDATE_PLAYER_OPTION, cleanOptionBytes),
            sink::add),
        "valid non-NUL 0x5C9F dispatched");
    check(
        P12WaveRouter.dispatch(
            db,
            cleanHero,
            new Packet(
                P12EventSessionService.OP_UPDATE_CUSTOM_CUT_MENU,
                RoleListBuilder.wstr("CutMenu_Clean|Slot2=SkillY")),
            sink::add),
        "valid 0xC85B for clean hero dispatched");
    P12WaveRouter.flushBatchEngine(db);

    List<Packet> cleanEntryPackets =
        P12EventSessionService.buildEntryPreferencePackets(freshDao, 274, "CleanOptHero");
    check(cleanEntryPackets.size() == 2, "clean 0x5C9F and 0xC85B emit both 0xB554 and 0xE9D9");
    Map<String, Object> decodedCleanOpt =
        P12BinaryWireCodec.decodeS2c(
            P12EventSessionService.S2C_PLAYER_OPTION, cleanEntryPackets.get(0).body());
    check(((Number) decodedCleanOpt.get("Result")).intValue() == 0, "clean 0xB554 Result=0");
    check(
        "Audio=75;Camera=1.10".equals(decodedCleanOpt.get("CompressedOption")),
        "clean 0xB554 CompressedOption decoded accurately");

    // 3) Invalid playerName (embedded NUL) fails 0xB554 encodeS2c locally without blocking 0xE9D9.
    List<Packet> badNamePackets =
        P12EventSessionService.buildEntryPreferencePackets(freshDao, 274, "Bad\0Name");
    check(badNamePackets.size() == 1, "invalid playerName skips 0xB554 without blocking 0xE9D9");
    check(
        badNamePackets.get(0).opcode() == P12EventSessionService.S2C_SYNC_CUSTOM_CUT_MENU,
        "0xE9D9 still emitted when 0xB554 playerName is invalid");

    // 4) Corrupted custom_cut_menu in DB (embedded NUL) fails 0xE9D9 encodeS2c locally without blocking 0xB554.
    freshDao.putPreference(274, "custom_cut_menu", "Bad\0Menu");
    P12WaveRouter.flushBatchEngine(db);
    List<Packet> badMenuPackets =
        P12EventSessionService.buildEntryPreferencePackets(freshDao, 274, "CleanOptHero");
    check(badMenuPackets.size() == 1, "invalid custom_cut_menu skips 0xE9D9 without blocking 0xB554");
    check(
        badMenuPackets.get(0).opcode() == P12EventSessionService.S2C_PLAYER_OPTION,
        "0xB554 still emitted when 0xE9D9 custom_cut_menu is invalid");
  }

  private static void testSessionLifecycleAndTelemetryRoutes(Database db, Database cleanDb)
      throws Exception {
    P12EventSessionService.clearHeartbeatStateForTest();
    try {
      // Read-only queries on clean DB must return defaults and never create p12_player_preferences.
      P12WaveStateDao cleanDao = new P12WaveStateDao(cleanDb);
      check(!P12EventSessionService.loadNewbieExpired(cleanDao, 998), "cleanDb newbieExpired=false");
      check(!P12EventSessionService.loadOtpLoggedOn(cleanDao, 998), "cleanDb otpLoggedOn=false");
      check(P12EventSessionService.loadOtpLoggedOnAtMs(cleanDao, 998) == 0L, "cleanDb otpAtMs=0");
      check(
          P12EventSessionService.loadAccessedPlayerCount(cleanDao, 998) == 0L,
          "cleanDb accessedPlayerCount=0");
      check(
          P12EventSessionService.loadAccessedPlayerCountReports(cleanDao, 998) == 0,
          "cleanDb accessedPlayerCountReports=0");
      check(
          P12EventSessionService.loadUsageInfoRequestCount(cleanDao, 998) == 0,
          "cleanDb usageInfoRequests=0");
      check(
          P12EventSessionService.loadUsageInfoLastBytes(cleanDao, 998) == 0,
          "cleanDb usageInfoLastBytes=0");
      check(
          P12EventSessionService.loadUsageInfoLastAtMs(cleanDao, 998) == 0L,
          "cleanDb usageInfoLastAtMs=0");
      check(
          queryLong(
                  cleanDb,
                  "SELECT count(*) FROM sqlite_schema WHERE type='table' AND name='p12_player_preferences'")
              == 0,
          "read-only lifecycle queries must not create p12_player_preferences");

      Session hero = makeSession(280, "SessionRouteHero");
      P12WaveStateDao freshDao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
      List<Packet> sink = new ArrayList<>();

      // 0x0A45 Alive: in-memory heartbeat tracking with payload length guard.
      check(P12EventSessionService.aliveHeartbeatCount(280) == 0L, "initial alive count=0");
      check(P12EventSessionService.lastAliveTimestampMs(280) == 0L, "initial alive ts=0");
      check(
          P12WaveRouter.dispatch(
              db, hero, new Packet(P12EventSessionService.OP_ALIVE, new byte[0]), sink::add),
          "0x0A45 empty dispatched");
      check(sink.isEmpty(), "0x0A45 stateful_ack emits no reply");
      check(P12EventSessionService.aliveHeartbeatCount(280) == 1L, "0x0A45 count=1");
      check(P12EventSessionService.lastAliveTimestampMs(280) > 0L, "0x0A45 timestamp recorded");
      check(
          P12WaveRouter.dispatch(
              db, hero, new Packet(P12EventSessionService.OP_ALIVE, new byte[8]), sink::add),
          "0x0A45 8-byte payload dispatched");
      check(P12EventSessionService.aliveHeartbeatCount(280) == 2L, "0x0A45 count=2");
      P12WaveRouter.dispatch(
          db,
          hero,
          new Packet(
              P12EventSessionService.OP_ALIVE,
              new byte[P12EventSessionService.MAX_ALIVE_PAYLOAD_BYTES + 1]),
          sink::add);
      check(
          P12EventSessionService.aliveHeartbeatCount(280) == 2L,
          "oversized 0x0A45 rejected without incrementing count");

      // 0x7411 OnNewbieExpired: persists newbie_expired=true and rejects oversized payload.
      P12WaveRouter.dispatch(
          db,
          hero,
          new Packet(
              P12EventSessionService.OP_ON_NEWBIE_EXPIRED,
              new byte[P12EventSessionService.MAX_SESSION_SIGNAL_PAYLOAD_BYTES + 1]),
          sink::add);
      P12WaveRouter.flushBatchEngine(db);
      check(
          !P12EventSessionService.loadNewbieExpired(freshDao, 280),
          "oversized 0x7411 rejected without persisting newbie_expired");
      check(
          P12WaveRouter.dispatch(
              db,
              hero,
              new Packet(P12EventSessionService.OP_ON_NEWBIE_EXPIRED, new byte[0]),
              sink::add),
          "0x7411 dispatched");
      P12WaveRouter.flushBatchEngine(db);
      check(sink.isEmpty(), "0x7411 stateful_ack emits no reply");
      check(
          P12EventSessionService.loadNewbieExpired(freshDao, 280),
          "0x7411 persisted newbie_expired=true");

      // 0xADFC LogOTPOn: persists otp_logged_on + timestamp and rejects oversized payload.
      P12WaveRouter.dispatch(
          db,
          hero,
          new Packet(
              P12EventSessionService.OP_LOG_OTP_ON,
              new byte[P12EventSessionService.MAX_SESSION_SIGNAL_PAYLOAD_BYTES + 1]),
          sink::add);
      P12WaveRouter.flushBatchEngine(db);
      check(
          !P12EventSessionService.loadOtpLoggedOn(freshDao, 280)
              && P12EventSessionService.loadOtpLoggedOnAtMs(freshDao, 280) == 0L,
          "oversized 0xADFC rejected without persisting OTP audit state");
      check(
          P12WaveRouter.dispatch(
              db, hero, new Packet(P12EventSessionService.OP_LOG_OTP_ON, new byte[] {1}), sink::add),
          "0xADFC dispatched");
      P12WaveRouter.flushBatchEngine(db);
      check(sink.isEmpty(), "0xADFC stateful_ack emits no reply");
      check(
          P12EventSessionService.loadOtpLoggedOn(freshDao, 280)
              && P12EventSessionService.loadOtpLoggedOnAtMs(freshDao, 280) > 0L,
          "0xADFC persisted otp_logged_on=true and positive timestamp");

      // 0xE98A AccessedPlayerCount: rejects truncated/oversized and records u32 count + report count.
      P12WaveRouter.dispatch(
          db,
          hero,
          new Packet(P12EventSessionService.OP_ACCESSED_PLAYER_COUNT, new byte[] {0x01, 0x02}),
          sink::add);
      P12WaveRouter.dispatch(
          db,
          hero,
          new Packet(
              P12EventSessionService.OP_ACCESSED_PLAYER_COUNT,
              new byte[P12EventSessionService.MAX_SESSION_TELEMETRY_PAYLOAD_BYTES + 1]),
          sink::add);
      P12WaveRouter.flushBatchEngine(db);
      check(
          P12EventSessionService.loadAccessedPlayerCountReports(freshDao, 280) == 0,
          "truncated/oversized 0xE98A rejected");
      check(
          P12WaveRouter.dispatch(
              db,
              hero,
              new Packet(
                  P12EventSessionService.OP_ACCESSED_PLAYER_COUNT,
                  new PacketWriter().u32(42).toByteArray()),
              sink::add),
          "0xE98A u32(42) dispatched");
      P12WaveRouter.flushBatchEngine(db);
      check(sink.isEmpty(), "0xE98A stateful_ack emits no reply");
      check(
          P12EventSessionService.loadAccessedPlayerCount(freshDao, 280) == 42L
              && P12EventSessionService.loadAccessedPlayerCountReports(freshDao, 280) == 1,
          "0xE98A recorded reportedCount=42 and reports=1");

      // 0xF4EF RequestUsageInfo: rejects oversized and records request count, last bytes, timestamp.
      P12WaveRouter.dispatch(
          db,
          hero,
          new Packet(
              P12EventSessionService.OP_REQUEST_USAGE_INFO,
              new byte[P12EventSessionService.MAX_SESSION_TELEMETRY_PAYLOAD_BYTES + 1]),
          sink::add);
      P12WaveRouter.flushBatchEngine(db);
      check(
          P12EventSessionService.loadUsageInfoRequestCount(freshDao, 280) == 0,
          "oversized 0xF4EF rejected");
      check(
          P12WaveRouter.dispatch(
              db,
              hero,
              new Packet(P12EventSessionService.OP_REQUEST_USAGE_INFO, new byte[12]),
              sink::add),
          "0xF4EF 12-byte payload dispatched");
      P12WaveRouter.flushBatchEngine(db);
      check(sink.isEmpty(), "0xF4EF stateful_ack emits no reply");
      check(
          P12EventSessionService.loadUsageInfoRequestCount(freshDao, 280) == 1
              && P12EventSessionService.loadUsageInfoLastBytes(freshDao, 280) == 12
              && P12EventSessionService.loadUsageInfoLastAtMs(freshDao, 280) > 0L,
          "0xF4EF recorded usage_info request count, byte length, and timestamp");
    } finally {
      P12EventSessionService.clearHeartbeatStateForTest();
    }
  }

  private static void testFatigueEventWindow(Database db) throws Exception {
    Session actor = makeSession(201, "PrefHero");
    P12WaveStateDao dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));

    // Unconfigured default: inactive, strictly read-only.
    Map<String, Object> defaultReply =
        dispatchAndDecode(db, actor, P12EventSessionService.OP_EVENT_FATIGUE, new byte[0]);
    check(((Number) defaultReply.get("Result")).intValue() == 0, "0x0F7C default Result=0");
    check(Boolean.FALSE.equals(defaultReply.get("IsActive")), "0x0F7C unconfigured IsActive=false");
    check(
        dao.loadEventProgress(201, "fatigue_event_checks") == 0,
        "0x0F7C must not write fatigue_event_checks counter");
    check(
        queryLong(db, "SELECT count(*) FROM sqlite_schema WHERE type='table' AND name='p12_event_config'") == 0,
        "0x0F7C read-only query must not create p12_event_config table");

    long now = System.currentTimeMillis();
    // Active window -> true.
    P12EventConfigStore.configureWindow(
        dao, P12EventConfigStore.EVENT_KEY_FATIGUE, true, now - 60_000L, now + 60_000L);
    Map<String, Object> activeReply =
        dispatchAndDecode(db, actor, P12EventSessionService.OP_EVENT_FATIGUE, new byte[0]);
    check(Boolean.TRUE.equals(activeReply.get("IsActive")), "0x0F7C active window IsActive=true");

    // Disabled flag -> false.
    P12EventConfigStore.configureWindow(
        dao, P12EventConfigStore.EVENT_KEY_FATIGUE, false, now - 60_000L, now + 60_000L);
    Map<String, Object> disabledReply =
        dispatchAndDecode(db, actor, P12EventSessionService.OP_EVENT_FATIGUE, new byte[0]);
    check(Boolean.FALSE.equals(disabledReply.get("IsActive")), "0x0F7C disabled IsActive=false");

    // Expired window -> false.
    P12EventConfigStore.configureWindow(
        dao, P12EventConfigStore.EVENT_KEY_FATIGUE, true, now - 120_000L, now - 60_000L);
    Map<String, Object> expiredReply =
        dispatchAndDecode(db, actor, P12EventSessionService.OP_EVENT_FATIGUE, new byte[0]);
    check(Boolean.FALSE.equals(expiredReply.get("IsActive")), "0x0F7C expired window IsActive=false");

    // Future window -> false.
    P12EventConfigStore.configureWindow(
        dao, P12EventConfigStore.EVENT_KEY_FATIGUE, true, now + 60_000L, now + 120_000L);
    Map<String, Object> futureReply =
        dispatchAndDecode(db, actor, P12EventSessionService.OP_EVENT_FATIGUE, new byte[0]);
    check(Boolean.FALSE.equals(futureReply.get("IsActive")), "0x0F7C future window IsActive=false");

    check(
        dao.loadEventProgress(201, "fatigue_event_checks") == 0,
        "0x0F7C never increments fatigue_event_checks");
  }

  private static void seedFullInventorySchema(Database db) throws Exception {
    exec(db, "CREATE TABLE game_character(id INTEGER PRIMARY KEY, level INT, gold INT)");
    exec(db, "CREATE TABLE character_inventory_expansion(character_id INT, paid_expand_level INT)");
    exec(
        db,
        "CREATE TABLE InventoryExtendLevelInfo(ExpandLevel INT, SlotSize INT, CashInventoryNumber INT, src_file TEXT)");
    exec(db, "CREATE TABLE inventory_tab_map(code TEXT, tab_value INT, scope TEXT)");
    exec(
        db,
        "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, InventoryTab TEXT, "
            + "MaxStackCount INT, MaxPossessionLimit INT, Grade TEXT, EquipInfo_MaxDurability REAL)");
    exec(
        db,
        "CREATE TABLE character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INT, "
            + "slot_key INT, slot_index INT, item_serial INT, item_serial_hi INT, item_id TEXT, "
            + "item_row_id INT, grade TEXT, durability REAL, stack_count INT, equipped INT, tab INT, "
            + "option_choice TEXT, UNIQUE(character_id, tab, slot_index))");
    exec(db, "INSERT INTO game_character VALUES(101, 40, 10000), (102, 35, 5000), (103, 30, 5000)");
    exec(db, "INSERT INTO InventoryExtendLevelInfo VALUES(1, 32, 0, 'GeneralInfo_CN.xml')");
    exec(db, "INSERT INTO inventory_tab_map VALUES('CONSUME_TAB', 1, 'ROLE')");
    // MaxPossessionLimit = 5 lets us deterministically trigger RewardInventory.Full to prove atomic rollback.
    exec(
        db,
        "INSERT INTO ItemInfo VALUES(5, 'Event_Bind_EnhanceStone', 'CONSUME_TAB', 99, 5, 'MIDDLE', 0.0)");
  }

  private static void testEventRewardsFullDb(Database db) throws Exception {
    seedFullInventorySchema(db);
    Session alice = makeSession(101, "Alice");
    P12WaveStateDao dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
    long now = System.currentTimeMillis();
    P12EventConfigStore.configureWindow(dao, "lucky_draw:record", true, now - 60_000L, now + 60_000L);
    P12EventConfigStore.configureWindow(
        dao, P12ConfiguredEventService.PRESENT_READY_EVENT_KEY, true, now - 60_000L, now + 60_000L);

    // 0x6008 LuckyDraw: configured eventId draws up to daily limit (3) atomically.
    byte[] drawReq = new PacketWriter().bytes(RoleListBuilder.wstr("record")).u32(3).toByteArray();
    LuckyDrawWireReply drawReply = dispatchLuckyDraw(db, alice, drawReq);
    check(drawReply.result() == 0, "0x6008 grant Result=0");
    check("record".equals(drawReply.eventId()), "0x6008 EventId preserved");
    check(drawReply.rewardIndexes().size() == 3, "0x6008 RewardIndexes size=3");
    check(dao.loadEventProgress(101, "lucky_draw:record") == 3, "0x6008 progress=3");
    check(
        queryLong(
                db,
                "SELECT COALESCE(SUM(stack_count),0) FROM character_inventory "
                    + "WHERE character_id=101 AND item_id='Event_Bind_EnhanceStone'")
            == 3,
        "0x6008 real inventory granted 3 items");
    check(
        queryLong(
                db,
                "SELECT count(*) FROM p12_event_reward_ledger "
                    + "WHERE character_id=101 AND grant_status='GRANTED' AND reward_qty=3")
            == 1,
        "0x6008 GRANTED ledger row recorded");

    // 0x6008 exhausted same-day quota rejected cleanly.
    LuckyDrawWireReply dupReply = dispatchLuckyDraw(db, alice, drawReq);
    check(dupReply.result() != 0 && dupReply.rewardIndexes().isEmpty(), "0x6008 exhausted rejected");
    check(dao.loadEventProgress(101, "lucky_draw:record") == 3, "0x6008 exhausted kept progress=3");

    // 0x6008 rollback when RewardInventory.Full (char 103 already at MaxPossessionLimit 5).
    Session fullChar = makeSession(103, "Charlie");
    exec(
        db,
        "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,"
            + "item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,tab,"
            + "option_choice) VALUES(103,1,0,9001,0,'Event_Bind_EnhanceStone',5,'MIDDLE',0.0,5,0,1,'')");
    LuckyDrawWireReply fullReply = dispatchLuckyDraw(db, fullChar, drawReq);
    check(fullReply.result() != 0, "0x6008 full inventory rejected");
    check(
        dao.loadEventProgress(103, "lucky_draw:record") == 0,
        "0x6008 rollback kept progress at 0");
    check(
        queryLong(db, "SELECT count(*) FROM p12_event_reward_ledger WHERE character_id=103") == 0,
        "0x6008 rollback did not leave orphan ledger row");
    check(
        queryLong(
                db,
                "SELECT COALESCE(SUM(stack_count),0) FROM character_inventory WHERE character_id=103")
            == 5,
        "0x6008 rollback kept inventory at 5");

    // 0x6008 integer overflow rejection keeps state unchanged.
    byte[] overflow =
        new PacketWriter()
            .bytes(RoleListBuilder.wstr("record"))
            .u32(Integer.MAX_VALUE)
            .toByteArray();
    LuckyDrawWireReply overflowReply = dispatchLuckyDraw(db, alice, overflow);
    check(overflowReply.result() != 0, "0x6008 overflow rejected");
    check(dao.loadEventProgress(101, "lucky_draw:record") == 3, "0x6008 overflow kept progress=3");

    // 0x1E9B PresentReady: grant requested 2 items (within daily/tier cap 3) to recipient 102.
    byte[] present2 = new PacketWriter().u64(102L).u32(2).toByteArray();
    Map<String, Object> presentReply =
        dispatchAndDecode(db, alice, P12EventSessionService.OP_EVENT_PRESENT_READY, present2);
    check(((Number) presentReply.get("Result")).intValue() == 0, "0x1E9B grant Result=0");
    check(
        ((Number) presentReply.get("TargetOidPlayer")).longValue() == 102L
            && ((Number) presentReply.get("ReceiveCount")).intValue() == 2,
        "0x1E9B TargetOidPlayer and ReceiveCount preserved");
    check(dao.loadEventProgress(101, "event_present_ready") == 2, "0x1E9B progress=2");
    check(
        queryLong(
                db,
                "SELECT COALESCE(SUM(stack_count),0) FROM character_inventory WHERE character_id=102")
            == 2,
        "0x1E9B recipient 102 received 2 items");

    // 0x1E9B rollback when recipient 103 exceeds MaxPossessionLimit (5 + 2 > 5).
    Session bob = makeSession(102, "Bob");
    byte[] presentToFull = new PacketWriter().u64(103L).u32(2).toByteArray();
    Map<String, Object> presentFullReply =
        dispatchAndDecode(db, bob, P12EventSessionService.OP_EVENT_PRESENT_READY, presentToFull);
    check(((Number) presentFullReply.get("Result")).intValue() != 0, "0x1E9B full rejected");
    check(dao.loadEventProgress(102, "event_present_ready") == 0, "0x1E9B rollback kept progress=0");
    check(
        queryLong(
                db,
                "SELECT COALESCE(SUM(stack_count),0) FROM character_inventory WHERE character_id=103")
            == 5,
        "0x1E9B rollback kept recipient inventory=5");
  }

  private static void testEventRewardsMinimalDbDegradation(Database db) throws Exception {
    Session actor = makeSession(301, "MinimalHero");
    P12WaveStateDao dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
    long now = System.currentTimeMillis();
    P12EventConfigStore.configureWindow(dao, "lucky_draw:record", true, now - 60_000L, now + 60_000L);
    P12EventConfigStore.configureWindow(
        dao, P12ConfiguredEventService.PRESENT_READY_EVENT_KEY, true, now - 60_000L, now + 60_000L);

    // Minimal DB without stock inventory tables must fail closed on 0x6008 (no silent LEDGER_ONLY).
    byte[] draw3 = new PacketWriter().bytes(RoleListBuilder.wstr("record")).u32(3).toByteArray();
    LuckyDrawWireReply drawReply = dispatchLuckyDraw(db, actor, draw3);
    check(drawReply.result() != 0 && drawReply.rewardIndexes().isEmpty(), "minimal 0x6008 fails closed");
    check(dao.loadEventProgress(301, "lucky_draw:record") == 0, "minimal 0x6008 progress stays 0");
    check(
        queryLong(
                db,
                "SELECT count(*) FROM p12_event_reward_ledger "
                    + "WHERE character_id=301 AND event_key='lucky_draw:record'")
            == 0,
        "minimal 0x6008 writes no LEDGER_ONLY row");

    byte[] present = new PacketWriter().u64(556677L).u32(3).toByteArray();
    Map<String, Object> presentReply =
        dispatchAndDecode(db, actor, P12EventSessionService.OP_EVENT_PRESENT_READY, present);
    check(((Number) presentReply.get("Result")).intValue() != 0, "minimal 0x1E9B fails closed");
    check(dao.loadEventProgress(301, "event_present_ready") == 0, "minimal 0x1E9B progress stays 0");
    check(
        queryLong(
                db,
                "SELECT count(*) FROM p12_event_reward_ledger "
                    + "WHERE character_id=301 AND event_key='event_present_ready'")
            == 0,
        "minimal 0x1E9B writes no CODEC_ONLY row");
  }

  private static void testSessionBoundaryAndEventEnvelopes(Database db) throws Exception {
    P12WaveStateDao dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
    Session victim = makeSession(201, "PrefHero");
    byte[] beforeHud = P12EventSessionService.loadCustomHudOffset(dao, 201);
    check(beforeHud.length > 0, "victim 201 has baseline HUD payload");

    // 1. Unselected character (characterId = 0) rejected on character-scoped writes;
    //    unauthenticated session (characterId = 0, accountId = 0, blank account) rejected on account-level 2nd pwd.
    Session noActor = makeSession(0, "NoActor");
    List<Packet> noActorSink = new ArrayList<>();
    P12WaveRouter.dispatch(
        db,
        noActor,
        new Packet(
            P12EventSessionService.OP_UPDATE_CUSTOM_HUD_OFFSET, new byte[] {0x77, 0x66, 0x55}),
        noActorSink::add);
    Session unboundSession = new Session("p12-unbound", null, null);
    unboundSession.characterId(0);
    unboundSession.accountId(0L);
    unboundSession.account("");
    List<Packet> unboundSink = new ArrayList<>();
    check(
        !P12WaveRouter.dispatch(
            db,
            unboundSession,
            new Packet(P12EventSessionService.OP_CREATE_SECOND_PWD, RoleListBuilder.wstr("111111")),
            unboundSink::add),
        "unbound characterId=0 create pwd blocked by P12WaveRouter");
    check(unboundSink.isEmpty(), "unbound characterId=0 create pwd emits no router reply");
    Map<String, Object> noActorCreate = new LinkedHashMap<>();
    P12EventSessionService.handleWave5(
        dao,
        0,
        unboundSession,
        "SessionSystem",
        new Packet(P12EventSessionService.OP_CREATE_SECOND_PWD, RoleListBuilder.wstr("111111")),
        noActorCreate);
    check(((Number) noActorCreate.get("Result")).intValue() == 1, "unbound characterId=0 create pwd rejected");
    check(
        dao.getPreference(0, "second_pwd_hash", "").isEmpty(),
        "characterId=0 must not write second_pwd_hash");

    // 2. Cross-character SessionSystem write rejected with zero mutation on target 201.
    Session attacker = makeSession(299, "Attacker");
    Map<String, Object> crossHudOverrides = new LinkedHashMap<>();
    P12EventSessionService.handleWave5(
        dao,
        201,
        attacker,
        "SessionSystem",
        new Packet(
            P12EventSessionService.OP_UPDATE_CUSTOM_HUD_OFFSET, new byte[] {0x09, 0x08, 0x07}),
        crossHudOverrides);
    check(
        Integer.valueOf(1).equals(crossHudOverrides.get("Result")),
        "cross-character 0xDEDD rejected");
    P12WaveRouter.flushBatchEngine(db);
    check(
        Arrays.equals(beforeHud, P12EventSessionService.loadCustomHudOffset(dao, 201)),
        "cross-character 0xDEDD left target 201 HUD untouched");

    Map<String, Object> crossPwdOverrides = new LinkedHashMap<>();
    P12EventSessionService.handleWave5(
        dao,
        201,
        attacker,
        "SessionSystem",
        new Packet(P12EventSessionService.OP_CREATE_SECOND_PWD, RoleListBuilder.wstr("888888")),
        crossPwdOverrides);
    check(
        Integer.valueOf(1).equals(crossPwdOverrides.get("Result")),
        "cross-character 0x22E7 rejected");
    check(
        dao.getPreference(201, "second_pwd_hash", "").isEmpty(),
        "cross-character 0x22E7 left target 201 second_pwd_hash untouched");

    // 3. All 12 previously bypassed EventSystem opcodes rejected on unauthenticated live Channel.
    int[] previouslyBypassedOpcodes = {
      P12EventSessionService.OP_BINGO_DATA,
      P12EventSessionService.OP_EVENT_BINGO_USE,
      P12EventSessionService.OP_EVENT_RESET_BOARD,
      P12EventSessionService.OP_EVENT_BINGO_STACK_REWARD,
      P12EventSessionService.OP_EVENT_GACHA_GET,
      P12EventSessionService.OP_EVENT_GACHA_PICK,
      P12EventSessionService.OP_EVENT_GACHA_RESET,
      P12EventSessionService.OP_EVENT_PAPER_AIRPLANE,
      P12EventSessionService.OP_EVENT_KEYPUSH_START,
      P12EventSessionService.OP_EVENT_KEYPUSH_REWARD,
      P12EventSessionService.OP_EVENT_BUILDING,
      P12EventSessionService.OP_EVENT_FATIGUE
    };
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session unauthLive = new Session("live-unauth-201", channel, null);
      unauthLive.characterId(201);
      unauthLive.account("");
      for (int op : previouslyBypassedOpcodes) {
        Map<String, Object> overrides = new LinkedHashMap<>();
        P12EventSessionService.handleWave5(
            dao, 201, unauthLive, "EventSystem", new Packet(op, new byte[0]), overrides);
        check(
            Integer.valueOf(1).equals(overrides.get("Result")),
            "unauthenticated live EventSystem 0x" + Integer.toHexString(op) + " rejected");
      }
      // Also verify SessionSystem over unauthenticated live Channel is rejected.
      Map<String, Object> unauthSessOverrides = new LinkedHashMap<>();
      P12EventSessionService.handleWave5(
          dao,
          201,
          unauthLive,
          "SessionSystem",
          new Packet(P12EventSessionService.OP_VALIDATE_CAPTCHA, RoleListBuilder.wstr("ANY")),
          unauthSessOverrides);
      check(
          Integer.valueOf(1).equals(unauthSessOverrides.get("Result")),
          "unauthenticated live SessionSystem 0xABA7 rejected");
      check(
          !"true".equals(dao.getPreference(201, "captcha_validated", "")),
          "unauthenticated live 0xABA7 must not mark captcha_validated");
    } finally {
      channel.finishAndReleaseAll();
    }
    check(victim.characterId() == 201, "victim session unchanged");
  }

  private static void testCaptchaFailClosed(Database db) {
    Session actor = makeSession(401, "CaptchaHero");
    P12WaveStateDao dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));

    // Without server-issued challenge, validation must fail closed without creating state.
    Map<String, Object> noChallenge =
        dispatchAndDecode(
            db, actor, P12EventSessionService.OP_VALIDATE_CAPTCHA, RoleListBuilder.wstr("ANY123"));
    check(((Number) noChallenge.get("Result")).intValue() == 1, "0xABA7 without challenge Result=1");
    check(((Number) noChallenge.get("FailCount")).intValue() == 0, "0xABA7 without challenge FailCount=0");
    check(
        !"true".equals(dao.getPreference(401, "captcha_validated", "")),
        "0xABA7 without challenge must not set captcha_validated=true");

    // Issue challenge; wrong answer and empty answer must fail, increment FailCount, and rotate key.
    P12EventSessionService.issueCaptchaChallenge(dao, 401, "K7M2P9");
    Map<String, Object> wrongReply =
        dispatchAndDecode(
            db, actor, P12EventSessionService.OP_VALIDATE_CAPTCHA, RoleListBuilder.wstr("WRONG1"));
    check(((Number) wrongReply.get("Result")).intValue() == 1, "0xABA7 wrong answer Result=1");
    check(((Number) wrongReply.get("FailCount")).intValue() == 1, "0xABA7 wrong answer FailCount=1");
    check(
        !String.valueOf(wrongReply.get("NewCaptchaKey")).isEmpty(),
        "0xABA7 wrong answer rotates NewCaptchaKey");
    check(
        !"true".equals(dao.getPreference(401, "captcha_validated", "")),
        "0xABA7 wrong answer must not set captcha_validated=true");

    Map<String, Object> emptyReply =
        dispatchAndDecode(
            db, actor, P12EventSessionService.OP_VALIDATE_CAPTCHA, new byte[0]);
    check(((Number) emptyReply.get("Result")).intValue() == 1, "0xABA7 empty answer Result=1");
    check(((Number) emptyReply.get("FailCount")).intValue() == 2, "0xABA7 empty answer FailCount=2");
    String rotatedKey = String.valueOf(emptyReply.get("NewCaptchaKey"));
    check(!rotatedKey.isEmpty(), "0xABA7 empty answer rotates NewCaptchaKey");

    // Correct rotated answer succeeds, resets FailCount, and consumes the one-time challenge.
    Map<String, Object> okReply =
        dispatchAndDecode(
            db, actor, P12EventSessionService.OP_VALIDATE_CAPTCHA, RoleListBuilder.wstr(rotatedKey));
    check(((Number) okReply.get("Result")).intValue() == 0, "0xABA7 valid answer Result=0");
    check(((Number) okReply.get("FailCount")).intValue() == 0, "0xABA7 valid answer FailCount=0");
    check(
        "true".equals(dao.getPreference(401, "captcha_validated", "")),
        "0xABA7 valid answer sets captcha_validated=true");

    // Replaying the same answer must be rejected because the challenge was consumed.
    Map<String, Object> replayReply =
        dispatchAndDecode(
            db, actor, P12EventSessionService.OP_VALIDATE_CAPTCHA, RoleListBuilder.wstr(rotatedKey));
    check(((Number) replayReply.get("Result")).intValue() == 1, "0xABA7 replay rejected Result=1");
    check(((Number) replayReply.get("FailCount")).intValue() == 0, "0xABA7 replay FailCount=0");
  }

  private static void testSecondPasswordFailClosed(Database db) throws Exception {
    Session actor = makeSession(402, "SecondPwdHero");
    long accountId = actor.accountId();

    // Unset second password must fail closed on AUTH / DELETE / CHANGE.
    Map<String, Object> authUnset =
        dispatchAndDecode(
            db, actor, P12EventSessionService.OP_AUTH_SECOND_PWD, RoleListBuilder.wstr("123456"));
    check(((Number) authUnset.get("Result")).intValue() == 1, "unset AUTH Result=1");
    check(((Number) authUnset.get("AuthState")).intValue() == 0, "unset AUTH AuthState=0");

    Map<String, Object> delUnset =
        dispatchAndDecode(
            db, actor, P12EventSessionService.OP_DELETE_SECOND_PWD, RoleListBuilder.wstr("123456"));
    check(((Number) delUnset.get("Result")).intValue() == 1, "unset DELETE Result=1");

    byte[] changeBody =
        new PacketWriter()
            .bytes(RoleListBuilder.wstr("123456"))
            .bytes(RoleListBuilder.wstr("654321"))
            .toByteArray();
    Map<String, Object> changeUnset =
        dispatchAndDecode(db, actor, P12EventSessionService.OP_CHANGE_SECOND_PWD, changeBody);
    check(((Number) changeUnset.get("Result")).intValue() == 1, "unset CHANGE Result=1");
    check(
        new SessionValuesDao(db).secondPasswordState(accountId)
            == SessionValuesDao.SECOND_PASSWORD_STATE_NOT_CONFIGURED,
        "unset CHANGE must not configure account secondary password");

    // Empty creation rejected; valid creation succeeds; duplicate creation cannot overwrite.
    Map<String, Object> createEmpty =
        dispatchAndDecode(db, actor, P12EventSessionService.OP_CREATE_SECOND_PWD, new byte[0]);
    check(((Number) createEmpty.get("Result")).intValue() == 1, "empty CREATE Result=1");

    Map<String, Object> createOk =
        dispatchAndDecode(
            db, actor, P12EventSessionService.OP_CREATE_SECOND_PWD, RoleListBuilder.wstr("246810"));
    check(((Number) createOk.get("Result")).intValue() == 0, "valid CREATE Result=0");
    String originalHash =
        queryString(
            db,
            "SELECT password_hash FROM account_secondary_password_state WHERE account_id="
                + accountId);
    check(!originalHash.isEmpty(), "valid CREATE persisted account_secondary_password_state hash");

    Map<String, Object> createDup =
        dispatchAndDecode(
            db, actor, P12EventSessionService.OP_CREATE_SECOND_PWD, RoleListBuilder.wstr("999999"));
    check(((Number) createDup.get("Result")).intValue() == 1, "duplicate CREATE Result=1");
    check(
        originalHash.equals(
            queryString(
                db,
                "SELECT password_hash FROM account_secondary_password_state WHERE account_id="
                    + accountId)),
        "duplicate CREATE preserved original password_hash");

    // Deleting via reset (0x3B22) without a pending matured reset must fail closed and preserve hash.
    Map<String, Object> delResetBeforeReq =
        dispatchAndDecode(
            db, actor, P12EventSessionService.OP_DELETE_SECOND_PWD_RESET, new byte[0]);
    check(
        Boolean.FALSE.equals(delResetBeforeReq.get("IsSuccess")),
        "0x3B22 without reset request IsSuccess=false");
    check(
        ((Number) delResetBeforeReq.get("OldSecondPasswordState")).intValue()
            == SessionValuesDao.SECOND_PASSWORD_STATE_CONFIGURED,
        "0x3B22 reports OldSecondPasswordState=CONFIGURED when hash exists");
    check(
        originalHash.equals(
            queryString(
                db,
                "SELECT password_hash FROM account_secondary_password_state WHERE account_id="
                    + accountId)),
        "0x3B22 without reset request preserved password_hash");

    // Requesting reset (0x6995) starts cooldown without clearing hash; immediate 0x3B22 fails closed.
    Map<String, Object> resetReq =
        dispatchAndDecode(db, actor, P12EventSessionService.OP_RESET_SECOND_PWD, new byte[0]);
    check(Boolean.TRUE.equals(resetReq.get("IsSuccess")), "0x6995 schedules reset IsSuccess=true");
    check(
        ((Number) resetReq.get("ResetDateTime")).longValue() > 0L,
        "0x6995 returns positive ResetDateTime");
    Map<String, Object> delResetEarly =
        dispatchAndDecode(
            db, actor, P12EventSessionService.OP_DELETE_SECOND_PWD_RESET, new byte[0]);
    check(
        Boolean.FALSE.equals(delResetEarly.get("IsSuccess")),
        "0x3B22 before cooldown expiry fails closed");
    check(
        originalHash.equals(
            queryString(
                db,
                "SELECT password_hash FROM account_secondary_password_state WHERE account_id="
                    + accountId)),
        "0x3B22 before cooldown expiry preserved password_hash");

    // Once cooldown expires, 0x3B22 clears password once and subsequent replay fails closed.
    exec(
        db,
        "UPDATE account_secondary_password_state SET reset_effective_at_ms="
            + (System.currentTimeMillis() - 1_000L)
            + " WHERE account_id="
            + accountId);
    Map<String, Object> delResetOk =
        dispatchAndDecode(
            db, actor, P12EventSessionService.OP_DELETE_SECOND_PWD_RESET, new byte[0]);
    check(Boolean.TRUE.equals(delResetOk.get("IsSuccess")), "0x3B22 after cooldown IsSuccess=true");
    check(
        queryString(
                db,
                "SELECT password_hash FROM account_secondary_password_state WHERE account_id="
                    + accountId)
            .isEmpty(),
        "0x3B22 after cooldown cleared password_hash");

    Map<String, Object> resetReplay =
        dispatchAndDecode(db, actor, P12EventSessionService.OP_RESET_SECOND_PWD, new byte[0]);
    check(
        Boolean.FALSE.equals(resetReplay.get("IsSuccess")),
        "0x6995 after password cleared IsSuccess=false");
  }

  private static void deleteTempDb(Path dir, Path dbPath) throws Exception {
    Files.deleteIfExists(dbPath);
    Files.deleteIfExists(Path.of(dbPath + "-wal"));
    Files.deleteIfExists(Path.of(dbPath + "-shm"));
    Files.deleteIfExists(dir);
  }

  public static void main(String[] args) throws Exception {
    Path fullDir = Files.createTempDirectory("p12-prefs-full-");
    Path fullDbPath = fullDir.resolve("full.db");
    Path minDir = Files.createTempDirectory("p12-prefs-min-");
    Path minDbPath = minDir.resolve("minimal.db");
    Path cleanDir = Files.createTempDirectory("p12-prefs-clean-");
    Path cleanDbPath = cleanDir.resolve("clean.db");
    try (Database fullDb = new Database(fullDbPath.toString());
        Database minDb = new Database(minDbPath.toString());
        Database cleanDb = new Database(cleanDbPath.toString())) {
      try {
        testSessionPreferenceRawPayloads(fullDb);
        testSessionPreferencesReadbackAndAnonymitySync(fullDb);
        testAllFivePreferencesReloginRestoration(fullDb, cleanDb);
        testPlayerOptionNarrowStringUnwrap(fullDb);
        testEntryPreferenceNulDegradationAndIsolation(fullDb);
        testSessionLifecycleAndTelemetryRoutes(fullDb, cleanDb);
        testSessionBoundaryAndEventEnvelopes(fullDb);
        testCaptchaFailClosed(fullDb);
        testSecondPasswordFailClosed(fullDb);
        testFatigueEventWindow(fullDb);
        testEventRewardsFullDb(fullDb);
        P12WaveRouter.flushBatchEngine(fullDb);
        check(
            P12WaveRouter.batchEngineFor(fullDb).errors() == 0L,
            "fullDb batchEngine errors()==0");

        testEventRewardsMinimalDbDegradation(minDb);
        testAnonymityMinimalDbFallback(minDb);
        P12WaveRouter.flushBatchEngine(minDb);
        check(
            P12WaveRouter.batchEngineFor(minDb).errors() == 0L,
            "minDb batchEngine errors()==0");
      } finally {
        P12WaveRouter.shutdownBatchEngine(fullDb);
        P12WaveRouter.shutdownBatchEngine(minDb);
      }
    } finally {
      deleteTempDb(fullDir, fullDbPath);
      deleteTempDb(minDir, minDbPath);
      deleteTempDb(cleanDir, cleanDbPath);
    }
    System.out.println("{\"p12SessionPrefsAndMiscEventAssertions\":" + CHECKS.get() + ",\"status\":\"PASS\"}");
  }
}
