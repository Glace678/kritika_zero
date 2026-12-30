/* 【模块职责】定向回归验证 0xDEDD/0x5C9F 原始配置持久化、0x0F7C 疲劳活动窗口只读开关及 0x6008/0x1E9B 事务发奖与回滚。
 * 【上游入口与下游输出】使用独立临时 SQLite 库调用 P12WaveRouter 与 P12EventSessionService，校验字节还原、库存变更与原子回滚。
 * 【线程模型与不变量】测试绝不触碰真实存档库；每次用例验证 batchEngine.errors()==0 并在结束时清理临时文件。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改会话偏好、活动窗口或活动发奖台账后运行本类 main。
 */

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.SessionValuesDao;
import org.jfzr.feature.P12EventConfigStore;
import org.jfzr.feature.P12EventSessionService;
import org.jfzr.feature.P12SessionPreferenceStore;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.progression.social.EventRewardLedger;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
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

  private static Map<String, Object> dispatchAndDecode(
      Database db, Session session, int opcode, byte[] body) {
    List<Packet> sink = new ArrayList<>();
    boolean handled = P12WaveRouter.dispatch(db, session, new Packet(opcode, body), sink::add);
    check(handled, "route must be handled for 0x" + Integer.toHexString(opcode));
    check(sink.size() == 1, "expected 1 reply for 0x" + Integer.toHexString(opcode));
    return P12BinaryWireCodec.decodeReply(P12BinaryWireCodec.route(opcode), sink.get(0).body());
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
    exec(db, "CREATE TABLE IF NOT EXISTS account(id INTEGER PRIMARY KEY)");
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
          RoleListBuilder.wstr(""),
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
        "0xC85B empty/short/malformed/oversized packets must preserve existing menu");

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
        "INSERT INTO ItemInfo VALUES(5, '"
            + EventRewardLedger.DEFAULT_REWARD_ITEM
            + "', 'CONSUME_TAB', 99, 5, 'MIDDLE', 0.0)");
  }

  private static void testEventRewardsFullDb(Database db) throws Exception {
    seedFullInventorySchema(db);
    Session alice = makeSession(101, "Alice");
    P12WaveStateDao dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));

    // 0x6008 LuckyDraw: whitelisted eventId, server-fixed step=1 granted atomically.
    byte[] drawReq = new PacketWriter().bytes(RoleListBuilder.wstr("record")).u32(3).toByteArray();
    Map<String, Object> drawReply =
        dispatchAndDecode(db, alice, P12EventSessionService.OP_EVENT_LUCKY_DRAW, drawReq);
    check(((Number) drawReply.get("Result")).intValue() == 0, "0x6008 grant Result=0");
    check("record".equals(drawReply.get("EventId")), "0x6008 EventId preserved");
    check(dao.loadEventProgress(101, "lucky_draw:record") == 1, "0x6008 fixed progress=1");
    check(
        queryLong(
                db,
                "SELECT COALESCE(SUM(stack_count),0) FROM character_inventory "
                    + "WHERE character_id=101 AND item_id='"
                    + EventRewardLedger.DEFAULT_REWARD_ITEM
                    + "'")
            == 1,
        "0x6008 real inventory granted 1 item");
    check(
        queryLong(
                db,
                "SELECT count(*) FROM p12_event_reward_ledger "
                    + "WHERE character_id=101 AND grant_status='GRANTED' AND reward_qty=1")
            == 1,
        "0x6008 GRANTED ledger row recorded");

    // 0x6008 same-day duplicate rejected cleanly.
    Map<String, Object> dupReply =
        dispatchAndDecode(db, alice, P12EventSessionService.OP_EVENT_LUCKY_DRAW, drawReq);
    check(((Number) dupReply.get("Result")).intValue() != 0, "0x6008 duplicate rejected");
    check(dao.loadEventProgress(101, "lucky_draw:record") == 1, "0x6008 duplicate kept progress=1");

    // 0x6008 rollback when RewardInventory.Full (char 103 already at MaxPossessionLimit 5).
    Session fullChar = makeSession(103, "Charlie");
    exec(
        db,
        "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,"
            + "item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,tab,"
            + "option_choice) VALUES(103,1,0,9001,0,'"
            + EventRewardLedger.DEFAULT_REWARD_ITEM
            + "',5,'MIDDLE',0.0,5,0,1,'')");
    Map<String, Object> fullReply =
        dispatchAndDecode(db, fullChar, P12EventSessionService.OP_EVENT_LUCKY_DRAW, drawReq);
    check(((Number) fullReply.get("Result")).intValue() != 0, "0x6008 full inventory rejected");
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
    Map<String, Object> overflowReply =
        dispatchAndDecode(db, alice, P12EventSessionService.OP_EVENT_LUCKY_DRAW, overflow);
    check(((Number) overflowReply.get("Result")).intValue() != 0, "0x6008 overflow rejected");
    check(dao.loadEventProgress(101, "lucky_draw:record") == 1, "0x6008 overflow kept progress=1");

    // 0x1E9B PresentReady: grant server-fixed 1 item to recipient 102.
    byte[] present2 = new PacketWriter().u64(102L).u32(2).toByteArray();
    Map<String, Object> presentReply =
        dispatchAndDecode(db, alice, P12EventSessionService.OP_EVENT_PRESENT_READY, present2);
    check(((Number) presentReply.get("Result")).intValue() == 0, "0x1E9B grant Result=0");
    check(
        ((Number) presentReply.get("TargetOidPlayer")).longValue() == 102L
            && ((Number) presentReply.get("ReceiveCount")).intValue() == 2,
        "0x1E9B TargetOidPlayer and ReceiveCount preserved");
    check(dao.loadEventProgress(101, "event_present_ready") == 1, "0x1E9B fixed progress=1");
    check(
        queryLong(
                db,
                "SELECT COALESCE(SUM(stack_count),0) FROM character_inventory WHERE character_id=102")
            == 1,
        "0x1E9B recipient 102 received 1 item");

    // 0x1E9B rollback when recipient 103 exceeds MaxPossessionLimit (5 + 1 > 5).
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

    byte[] draw3 = new PacketWriter().bytes(RoleListBuilder.wstr("record")).u32(3).toByteArray();
    Map<String, Object> drawReply =
        dispatchAndDecode(db, actor, P12EventSessionService.OP_EVENT_LUCKY_DRAW, draw3);
    check(((Number) drawReply.get("Result")).intValue() == 0, "minimal 0x6008 Result=0");
    check("record".equals(drawReply.get("EventId")), "minimal 0x6008 EventId");
    check(dao.loadEventProgress(301, "lucky_draw:record") == 1, "minimal 0x6008 fixed progress=1");
    check(
        EventRewardLedger.STATUS_LEDGER_ONLY.equals(
            queryString(
                db,
                "SELECT grant_status FROM p12_event_reward_ledger "
                    + "WHERE character_id=301 AND event_key='lucky_draw:record'")),
        "minimal 0x6008 degrades to LEDGER_ONLY");

    byte[] present = new PacketWriter().u64(556677L).u32(3).toByteArray();
    Map<String, Object> presentReply =
        dispatchAndDecode(db, actor, P12EventSessionService.OP_EVENT_PRESENT_READY, present);
    check(((Number) presentReply.get("Result")).intValue() == 0, "minimal 0x1E9B Result=0");
    check(
        ((Number) presentReply.get("TargetOidPlayer")).longValue() == 556677L
            && ((Number) presentReply.get("ReceiveCount")).intValue() == 3,
        "minimal 0x1E9B TargetOidPlayer=556677 & ReceiveCount=3");
    check(dao.loadEventProgress(301, "event_present_ready") == 1, "minimal 0x1E9B fixed progress=1");
    check(
        EventRewardLedger.STATUS_LEDGER_ONLY.equals(
            queryString(
                db,
                "SELECT grant_status FROM p12_event_reward_ledger "
                    + "WHERE character_id=301 AND event_key='event_present_ready'")),
        "minimal 0x1E9B degrades to LEDGER_ONLY");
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
    try (Database fullDb = new Database(fullDbPath.toString());
        Database minDb = new Database(minDbPath.toString())) {
      try {
        testSessionPreferenceRawPayloads(fullDb);
        testSessionPreferencesReadbackAndAnonymitySync(fullDb);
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
    }
    System.out.println("{\"p12SessionPrefsAndMiscEventAssertions\":" + CHECKS.get() + ",\"status\":\"PASS\"}");
  }
}
